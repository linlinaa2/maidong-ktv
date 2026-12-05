package com.local.ktv

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 手机话筒回声播放器。
 *
 * 手机网页把 16kHz / 单声道 / PCM16 的语音帧经 WebSocket 推过来, 这里用 [AudioTrack]
 * 直接写进 STREAM_MUSIC —— Android 会把所有 STREAM_MUSIC 的 AudioTrack 自动混音,
 * 所以 IJK 的伴奏不需要改一行代码, 手机人声自然叠在伴奏上。
 *
 * 低延迟约定:
 * - 队列深度压到 8 帧(每帧约 32ms, 即 ~250ms 上限); 满了丢最旧的, 宁可断一下也不拖后。
 * - AudioTrack 缓冲区取 minBufferSize*4(约 2 个 writing burst), 不额外加大。
 */
class MicPlayback(private val sampleRate: Int = 16_000) {

    companion object {
        private const val TAG = "MicPlayback"
        private const val QUEUE_CAPACITY = 8
    }

    private val queue = LinkedBlockingQueue<ByteArray>(QUEUE_CAPACITY)

    @Volatile private var running = false
    @Volatile private var volumePercent = 70
    @Volatile private var droppedFrames = 0L
    @Volatile private var playedFrames = 0L
    private var track: AudioTrack? = null
    private var thread: Thread? = null

    val isRunning: Boolean get() = running
    val dropped: Long get() = droppedFrames
    val played: Long get() = playedFrames

    @Synchronized
    @Suppress("DEPRECATION")
    fun start() {
        if (running) return
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferBytes = if (minBuf > 0) minBuf * 4 else sampleRate * 2
        val t = try {
            AudioTrack(
                AudioManager.STREAM_MUSIC,
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
                AudioTrack.MODE_STREAM,
            )
        } catch (e: Throwable) {
            Log.w(TAG, "AudioTrack 创建失败: ${e.message}")
            return
        }
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { t.release() }
            Log.w(TAG, "AudioTrack 未初始化(sampleRate=$sampleRate),本机可能不支持")
            return
        }
        track = t
        applyVolume(t)
        queue.clear()
        droppedFrames = 0
        playedFrames = 0
        running = true
        thread = Thread({ writeLoop(t) }, "mic-playback").also {
            it.isDaemon = true
            it.start()
        }
        Log.i(TAG, "话筒播放通道已打开: ${sampleRate}Hz/mono/16bit")
    }

    /** 网页推来的 PCM 帧(16bit LE 小端, 单声道)。 */
    fun push(pcm: ByteArray) {
        if (!running || pcm.isEmpty()) return
        if (!queue.offer(pcm)) {
            // 队列满 = 网络抖动或设备卡顿, 丢最旧的一帧保低延迟。
            queue.poll()
            droppedFrames++
            queue.offer(pcm)
        }
    }

    fun setVolumePercent(v: Int) {
        volumePercent = v.coerceIn(0, 100)
        val t = track ?: return
        applyVolume(t)
    }

    /** API 19/20 上没有 AudioTrack.setVolume(API 21+), 用 setStereoVolume 兜住。 */
    @Suppress("DEPRECATION")
    private fun applyVolume(t: AudioTrack) {
        val v = volumePercent / 100f
        runCatching {
            if (Build.VERSION.SDK_INT >= 21) t.setVolume(v) else t.setStereoVolume(v, v)
        }
    }

    @Synchronized
    fun stop() {
        running = false
        val t = track
        track = null
        thread?.interrupt()
        thread = null
        queue.clear()
        if (t != null) {
            runCatching { t.pause() }
            runCatching { t.flush() }
            runCatching { t.stop() }
            runCatching { t.release() }
        }
        Log.i(TAG, "话筒播放通道已关闭(播放=$playedFrames 丢帧=$droppedFrames)")
    }

    private fun writeLoop(t: AudioTrack) {
        runCatching { t.play() }
        while (running) {
            val chunk = try {
                queue.poll(500, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                null
            } ?: continue
            var offset = 0
            while (running && offset < chunk.size) {
                val n = try {
                    t.write(chunk, offset, chunk.size - offset)
                } catch (e: Throwable) {
                    -1
                }
                if (n <= 0) break
                offset += n
            }
            if (offset > 0) playedFrames++
        }
    }
}
