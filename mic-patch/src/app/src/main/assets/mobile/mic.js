/*
 * 手机话筒 · 前端
 *
 * 采集链路: getUserMedia → AudioContext → ScriptProcessor(1024) → 线性插值重采样到 16kHz
 *          → Int16LE → WebSocket 二进制帧(每帧约 21ms) → 电视端 MicBridgeServer → AudioTrack
 *
 * 为什么不发 Opus: 浏览器不暴露裸 Opus 编码器(MediaRecorder 是封装流, 拆包不值当)。
 * 局域网 16kHz/16bit 单声道 = 32KB/s, 5GHz Wi-Fi 完全吃得下, PCM 还能省掉编解码延迟。
 */
(function () {
  'use strict';

  var $ = function (id) { return document.getElementById(id); };
  var statusBox = $('status'), statusText = $('statusText'), meter = $('meter');
  var startBtn = $('start'), stopBtn = $('stop');
  var volEl = $('vol'), aecEl = $('aec'), nsEl = $('ns');
  var gainEl = $('gain'), gainVal = $('gainVal');
  var gainValue = 3;   // 数字增益倍数: 手机麦克风原始电平普遍偏低, 靠这个补
  var stSent = $('stSent'), stDrop = $('stDrop'), stLoss = $('stLoss');

  var TARGET_RATE = 16000;
  var PROCESSOR_SIZE = 512;       // 48k 下约 10.7ms 一块(1024 会白加 20ms 延迟)
  var BUFFERED_LIMIT = 48000;     // WS 未发字节上限, 超过就丢帧(≈1.5s)

  var ws = null, ctx = null, stream = null, node = null, source = null;
  var running = false;
  var sent = 0, dropped = 0;
  var level = 0, wakeLock = null, clipAt = 0;
  var rsPos = 0, rsLast = 0;

  function storePref(k, v) {
    try { localStorage.setItem('maidongMic.' + k, v); } catch (e) {}
  }
  function loadPref(k) {
    try { return localStorage.getItem('maidongMic.' + k); } catch (e) { return null; }
  }

  function setStatus(text, kind) {
    statusText.textContent = text;
    statusBox.className = 'status' + (kind ? ' ' + kind : '');
  }

  function wsUrl() {
    var scheme = location.protocol === 'https:' ? 'wss://' : 'ws://';
    return scheme + location.host + '/ws';
  }

  function sendJson(obj) {
    if (ws && ws.readyState === 1) {
      try { ws.send(JSON.stringify(obj)); } catch (e) { /* ignore */ }
    }
  }

  function updateStats() {
    // 增益读数在削顶时变红, 提示把增益调小
    try { gainVal.style.color = (Date.now() - clipAt < 1500) ? 'var(--warn)' : ''; } catch (e) {}
    var total = sent + dropped;
    stSent.textContent = sent;
    stDrop.textContent = dropped;
    stLoss.textContent = total > 0 ? Math.round(dropped * 100 / total) + '%' : '0%';
  }

  function connect() {
    return new Promise(function (resolve, reject) {
      var socket;
      try { socket = new WebSocket(wsUrl()); } catch (e) { reject(e); return; }
      socket.binaryType = 'arraybuffer';
      var settled = false;
      var timer = setTimeout(function () {
        if (!settled) { settled = true; try { socket.close(); } catch (e) {} reject(new Error('连接超时')); }
      }, 6000);

      socket.onopen = function () {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        ws = socket;
        resolve();
      };
      socket.onerror = function () {
        if (!settled) { settled = true; clearTimeout(timer); reject(new Error('无法连接电视')); }
      };
      socket.onclose = function () {
        if (ws === socket) {
          ws = null;
          if (running) { stop('与电视断开连接'); }
        }
      };
    });
  }

  /* 线性插值重采样: ctx.sampleRate → 16kHz, 跨块保留小数位置。 */
  function resampleToInt16(input) {
    var step = ctx.sampleRate / TARGET_RATE;
    var count = 0;
    var pos = rsPos;
    var out = new Int16Array(Math.ceil(input.length / step) + 2);
    while (pos < input.length) {
      var i0 = Math.floor(pos);
      var frac = pos - i0;
      var a = i0 < 0 ? rsLast : input[i0];
      var b = i0 + 1 < input.length ? input[i0 + 1] : a;
      var v = a + (b - a) * frac;
      if (v > 1) v = 1; else if (v < -1) v = -1;
      out[count++] = v < 0 ? v * 0x8000 : v * 0x7fff;
      pos += step;
    }
    rsPos = pos - input.length;
    rsLast = input.length > 0 ? input[input.length - 1] : rsLast;
    return out.subarray(0, count);
  }

  function onAudio(ev) {
    var data = ev.inputBuffer.getChannelData(0);

    // 电平: 取块内峰值, 做一点平滑, 只用于界面反馈
    var peak = 0;
    for (var i = 0; i < data.length; i++) {
      var abs = data[i] < 0 ? -data[i] : data[i];
      if (abs > peak) peak = abs;
    }
    level = level * 0.75 + peak * 0.25;
    meter.style.width = Math.min(100, Math.round(level * 140)) + '%';

    if (!ws || ws.readyState !== 1) return;
    var pcm = resampleToInt16(data);
    if (!pcm.length) return;
    if (gainValue !== 1) {
      // 数字增益 + 硬限幅(超过满量程就削顶, 避免回绕成爆音)
      var clipped = false;
      for (var k = 0; k < pcm.length; k++) {
        var g = pcm[k] * gainValue;
        if (g > 32767 || g < -32768) { clipped = true; g = g > 32767 ? 32767 : -32768; }
        pcm[k] = g;
      }
      if (clipped) { clipAt = Date.now(); }
    }
    if (ws.bufferedAmount > BUFFERED_LIMIT) { dropped++; updateStats(); return; }
    try {
      ws.send(pcm.buffer.slice(pcm.byteOffset, pcm.byteOffset + pcm.byteLength));
      sent++;
      if ((sent + dropped) % 20 === 0) updateStats();
    } catch (e) {
      dropped++;
      updateStats();
    }
  }

  async function start() {
    if (running) return;
    startBtn.disabled = true;
    setStatus('正在连接电视…');

    try {
      await connect();
    } catch (e) {
      setStatus('连接电视失败：' + (e && e.message ? e.message : e) + '（确认电视切到本页二维码那条地址）', 'err');
      startBtn.disabled = false;
      return;
    }

    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      setStatus('这个浏览器不给网页麦克风权限：请用 Chrome / Edge 打开，并确认是 https 地址', 'err');
      try { ws.close(); } catch (e) {}
      startBtn.disabled = false;
      return;
    }

    try {
      stream = await navigator.mediaDevices.getUserMedia({
        audio: {
          channelCount: 1,
          echoCancellation: aecEl.checked,
          noiseSuppression: nsEl.checked,
          autoGainControl: false
        },
        video: false
      });
    } catch (e) {
      var name = e && e.name ? e.name : '';
      var hint = name === 'NotAllowedError'
        ? '麦克风被拒绝：点地址栏左边的锁/警告图标，把麦克风改成「允许」'
        : (name === 'NotFoundError' ? '没找到麦克风' : '取麦克风失败：' + name);
      setStatus(hint, 'err');
      try { ws.close(); } catch (err) {}
      startBtn.disabled = false;
      return;
    }

    try {
      var Ctor = window.AudioContext || window.webkitAudioContext;
      ctx = new Ctor();
      if (ctx.state === 'suspended') { await ctx.resume(); }
    } catch (e) {
      setStatus('音频引擎启动失败：' + (e && e.message ? e.message : e), 'err');
      cleanupAudio();
      try { ws.close(); } catch (err) {}
      startBtn.disabled = false;
      return;
    }

    source = ctx.createMediaStreamSource(stream);
    node = ctx.createScriptProcessor(PROCESSOR_SIZE, 1, 1);
    node.onaudioprocess = onAudio;
    source.connect(node);
    node.connect(ctx.destination); // 必须挂到 destination 才会被驱动; 该节点不输出声音

    running = true;
    sent = 0; dropped = 0; rsPos = 0; rsLast = 0;
    updateStats();
    sendJson({ cmd: 'volume', value: parseInt(volEl.value, 10) || 100 });
    setStatus('正在当话筒 · ' + Math.round(ctx.sampleRate) + 'Hz → 16kHz', 'on');
    startBtn.disabled = true;
    stopBtn.disabled = false;

    if (navigator.wakeLock && navigator.wakeLock.request) {
      try { wakeLock = await navigator.wakeLock.request('screen'); } catch (e) { wakeLock = null; }
    }
  }

  function cleanupAudio() {
    if (node) { try { node.disconnect(); } catch (e) {} node.onaudioprocess = null; node = null; }
    if (source) { try { source.disconnect(); } catch (e) {} source = null; }
    if (ctx) { try { ctx.close(); } catch (e) {} ctx = null; }
    if (stream) {
      stream.getTracks().forEach(function (t) { try { t.stop(); } catch (e) {} });
      stream = null;
    }
    level = 0;
    meter.style.width = '0%';
  }

  function stop(reason) {
    if (!running && !ws) return;
    running = false;
    cleanupAudio();
    if (ws) {
      sendJson({ cmd: 'stop' });
      try { ws.close(); } catch (e) {}
      ws = null;
    }
    if (wakeLock) { try { wakeLock.release(); } catch (e) {} wakeLock = null; }
    startBtn.disabled = false;
    stopBtn.disabled = true;
    setStatus(reason ? '已停止：' + reason : '已停止');
  }

  startBtn.addEventListener('click', start);
  stopBtn.addEventListener('click', function () { stop(''); });

  volEl.addEventListener('input', function () {
    sendJson({ cmd: 'volume', value: parseInt(volEl.value, 10) || 0 });
  });

  gainEl.addEventListener('input', function () {
    var g = parseFloat(gainEl.value);
    if (!(g > 0)) g = 1;
    gainValue = g;
    gainVal.textContent = g + '×';
  });
  gainEl.addEventListener('change', function () {
    storePref('micGain', gainEl.value);
  });
  volEl.addEventListener('change', function () { storePref('micVol', volEl.value); });

  // 记住上次的音量和增益(默认 100 / 3×)
  var savedGain = loadPref('micGain');
  if (savedGain) { gainEl.value = savedGain; gainEl.dispatchEvent(new Event('input')); }
  var savedVol = loadPref('micVol');
  if (savedVol !== null && savedVol !== '') {
    volEl.value = savedVol;
  }

  // 页面切后台/锁屏时浏览器会掐掉麦克风, 回来时提示重开
  document.addEventListener('visibilitychange', function () {
    if (document.hidden && running) { stop('页面切到后台'); }
  });
  window.addEventListener('pagehide', function () { if (running) stop('页面关闭'); });
})();
