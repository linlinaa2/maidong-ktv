package com.local.ktv

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 手机话筒端(原生采集)。
 *
 * 手机麦克风 → AudioRecord(16kHz/单声道/PCM16) → 10ms 一块 → TCP → 电视 MicBridgeServer → 扬声器。
 *
 * 为什么比浏览器页面快:
 * - 没有 WebRTC 采集缓冲(浏览器那 20–40ms 拿不到);
 * - 没有 ScriptProcessor 分块(11ms);
 * - 裸 TCP + TCP_NODELAY, 没有 TLS/WebSocket 握手与帧头开销。
 *
 * 协议: 连上先发 4 字节 "MDM1", 电视回 "OK\n", 之后全是裸 PCM(小端 16bit 单声道 16kHz)。
 * 只连局域网, 电视端会校验对端是不是私有 IP。
 */
class MicClientActivity : Activity() {

    companion object {
        private const val TAG = "KtvMicClient"
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 160          // 10ms 一块: 块越大延迟越大
        private const val DEFAULT_PORT = 8790
        private const val REQ_PERM = 0x51
        private const val PREFS = "maidong_mic_client"
        private const val KEY_ADDR = "tv_addr"
        private const val KEY_GAIN = "gain"

        private const val BG = 0xFF0E1014.toInt()
        private const val FG = 0xFFE8EAED.toInt()
        private const val DIM = 0xFF9AA0A6.toInt()
        private const val ACCENT = 0xFF4ADE80.toInt()
        private const val WARN = 0xFFF59E0B.toInt()
        private const val ERR = 0xFFF87171.toInt()
    }

    private lateinit var addrInput: EditText
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var gainBar: SeekBar
    private lateinit var gainText: TextView
    private lateinit var meter: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var statText: TextView

    @Volatile private var running = false
    @Volatile private var gain = 3f
    @Volatile private var level = 0
    @Volatile private var frames = 0L
    @Volatile private var lastError: String? = null

    private var record: AudioRecord? = null
    private var socket: Socket? = null
    private var worker: Thread? = null
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    /** 申请完权限后要接着连的地址。 */
    private var pendingAddr: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        val saved = prefs.getString(KEY_ADDR, "") ?: ""
        if (saved.isNotBlank()) addrInput.setText(saved)
        val g = prefs.getInt(KEY_GAIN, 3)
        gainBar.progress = (g - 1).coerceIn(0, 7)
        gain = g.toFloat()
        gainText.text = g.toString() + "×"
        ui.post(tick)
    }

    // ── 界面(全代码搭, 不引 layout 资源) ───────────────────────────────────

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(20), dp(28), dp(20), dp(20))
        }

        root.addView(TextView(this).apply {
            text = "麦动话筒"
            textSize = 26f
            setTextColor(FG)
        })
        root.addView(TextView(this).apply {
            text = "手机原生采集 → 电视扬声器 · 比网页版再快 30–50ms"
            textSize = 13f
            setTextColor(DIM)
            setPadding(0, dp(6), 0, dp(18))
        })

        root.addView(TextView(this).apply {
            text = "电视端 IP:端口(电视上「手机话筒」弹窗里有)"
            textSize = 14f
            setTextColor(DIM)
        })
        addrInput = EditText(this).apply {
            hint = "192.168.1.23:$DEFAULT_PORT"
            textSize = 18f
            setTextColor(FG)
            setHintTextColor(0xFF6B7280.toInt())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        root.addView(addrInput)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        startBtn = Button(this).apply {
            text = "开始当话筒"
            textSize = 18f
            setOnClickListener { onStartClicked() }
        }
        stopBtn = Button(this).apply {
            text = "停止"
            textSize = 18f
            isEnabled = false
            setOnClickListener { stopClient("已停止") }
        }
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        lp.rightMargin = dp(6)
        row.addView(startBtn, lp)
        val lp2 = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        lp2.leftMargin = dp(6)
        row.addView(stopBtn, lp2)
        root.addView(row)

        meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            setPadding(0, dp(16), 0, 0)
        }
        root.addView(meter)

        statusText = TextView(this).apply {
            text = "未连接"
            textSize = 15f
            setTextColor(DIM)
            setPadding(0, dp(10), 0, 0)
        }
        root.addView(statusText)

        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(18), 0, 0)
            addView(TextView(context).apply {
                text = "话筒增益"
                textSize = 14f
                setTextColor(DIM)
            })
            gainText = TextView(context).apply {
                text = "3×"
                textSize = 14f
                setTextColor(ACCENT)
                gravity = Gravity.END
                setPadding(0, 0, dp(10), 0)
            }
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                gravity = Gravity.END
                addView(gainText)
            })
        })

        gainBar = SeekBar(this).apply {
            max = 7
            progress = 2
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    gain = (p + 1).toFloat()
                    gainText.text = (p + 1).toString() + "×"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    prefs.edit().putInt(KEY_GAIN, (sb?.progress ?: 2) + 1).apply()
                }
            })
        }
        root.addView(gainBar)

        statText = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(DIM)
            setPadding(0, dp(10), 0, 0)
        }
        root.addView(statText)

        root.addView(TextView(this).apply {
            text = "提示\n· 手机和电视必须在同一个 Wi-Fi(5GHz 更快)\n· 演唱时屏幕不熄, 退出这个界面就断开\n· 声音小: 先把电视端音量给满, 再往上推增益(电平条满了会失真)\n· 点歌/播放仍在电视上进行"
            textSize = 12f
            setTextColor(DIM)
            setPadding(0, dp(24), 0, 0)
        })

        setContentView(root)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ── 流程 ──────────────────────────────────────────────────────────────

    private fun onStartClicked() {
        val raw = addrInput.text.toString().trim()
        if (raw.isBlank()) {
            say("先填电视的 IP:端口(电视上弹窗里有)", ERR)
            return
        }
        pendingAddr = raw
        if (!ensurePermission()) return
        startClient(raw)
    }

    private fun ensurePermission(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_PERM)
        return false
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != REQ_PERM) return
        val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        val addr = pendingAddr
        if (ok && addr != null) startClient(addr) else say("没给麦克风权限, 当不了话筒", ERR)
    }

    private fun startClient(raw: String) {
        if (running) return
        val host: String
        val port: Int
        val idx = raw.lastIndexOf(':')
        if (idx > 0) {
            host = raw.substring(0, idx).trim()
            port = raw.substring(idx + 1).trim().toIntOrNull() ?: DEFAULT_PORT
        } else {
            host = raw
            port = DEFAULT_PORT
        }
        prefs.edit().putString(KEY_ADDR, raw).apply()
        startBtn.isEnabled = false
        stopBtn.isEnabled = true
        say("正在连 $host:$port …", DIM)
        frames = 0
        lastError = null
        worker = Thread({ runClient(host, port) }, "mic-client").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun runClient(host: String, port: Int) {
        var s: Socket? = null
        var r: AudioRecord? = null
        try {
            s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 4000)
            val out = s.getOutputStream()
            out.write("MDM1".toByteArray(Charsets.US_ASCII))
            out.flush()
            val input = s.getInputStream()
            val ack = ByteArray(3)
            var got = 0
            while (got < ack.size) {
                val n = input.read(ack, got, ack.size - got)
                if (n <= 0) break
                got += n
            }
            if (got < ack.size) throw IOException("电视没有回应握手")
            socket = s
            running = true
            say("已连上电视, 正在采集…", ACCENT)

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufBytes = if (minBuf > 0) maxOf(minBuf, CHUNK_SAMPLES * 2 * 4) else CHUNK_SAMPLES * 2 * 4
            @Suppress("DEPRECATION")
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes,
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("麦克风打不开(可能被别的应用占着)")
            record = rec
            r = rec
            rec.startRecording()

            val buf = ByteArray(CHUNK_SAMPLES * 2)
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                var peak = 0
                var i = 0
                while (i + 1 < n) {
                    var v = (((buf[i + 1].toInt() and 0xFF) shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
                    v = (v * gain).toInt()
                    if (v > 32767) v = 32767
                    if (v < -32768) v = -32768
                    val abs = if (v < 0) -v else v
                    if (abs > peak) peak = abs
                    buf[i] = (v and 0xFF).toByte()
                    buf[i + 1] = ((v ushr 8) and 0xFF).toByte()
                    i += 2
                }
                level = peak * 100 / 32768
                out.write(buf, 0, n)
                out.flush()
                frames++
            }
        } catch (e: Throwable) {
            lastError = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "话筒端断开: $lastError")
            say("断开: $lastError", ERR)
        } finally {
            running = false
            runCatching { r?.stop() }
            runCatching { r?.release() }
            record = null
            runCatching { s?.close() }
            socket = null
            ui.post {
                startBtn.isEnabled = true
                stopBtn.isEnabled = false
                meter.progress = 0
            }
        }
    }

    private fun stopClient(reason: String) {
        running = false
        runCatching { record?.stop() }
        runCatching { socket?.close() }
        say(reason, DIM)
        startBtn.isEnabled = true
        stopBtn.isEnabled = false
    }

    override fun onPause() {
        super.onPause()
        if (running) stopClient("界面切走了, 话筒已停")
    }

    override fun onDestroy() {
        running = false
        runCatching { record?.stop() }
        runCatching { socket?.close() }
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** 工作线程也会调, 统一切到主线程改界面。 */
    private fun say(text: String, color: Int) {
        ui.post {
            statusText.text = text
            statusText.setTextColor(color)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            meter.progress = level.coerceIn(0, 100)
            statText.text = if (running) {
                "已发 " + frames + " 块 · 每块 10ms · 增益 " + gain.toInt() + "×"
            } else {
                if (lastError == null) "" else "上次断开原因: " + lastError
            }
            ui.postDelayed(this, 300)
        }
    }
}
