package com.local.ktv

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/**
 * 手机话筒桥: HTTPS 页面 + WebSocket 音频上行 —— 把手机变成一支无线麦克风。
 *
 * 为什么要单开一个 HTTPS 服务, 不能塞进 [LocalRemoteServer]:
 * 1. 浏览器只在**安全上下文**里给 `navigator.mediaDevices.getUserMedia`。
 *    `http://192.168.x.x:8765/mobile` 是明文 HTTP, 取麦克风会被直接拒绝,
 *    所以必须走 https(自签证书, 见 assets/mic.p12, 由 certs/make-cert.sh 生成)。
 * 2. Android 没有 `com.sun.net.httpserver`, 官方服务端只能自己开裸 socket —— 与
 *    [LocalRemoteServer] 同样的做法, 这里额外套一层 `SSLServerSocket`。
 * 3. WebSocket 也只做最小实现(握手 + 二进制帧 + ping/pong + close), 不引依赖。
 *
 * 数据流:
 *   手机 Chrome ──getUserMedia──> PCM16@16k ──WS 二进制帧──> 这里 ──> [MicPlayback] ──> AudioTrack(STREAM_MUSIC)
 *   Arrow 的伴奏仍在 IJK 里播, 两条 STREAM_MUSIC 由系统混音, 即「伴奏 + 手机人声」。
 *
 * 端口: 默认 8788(占用时顺延到 8798), 与点歌台的 8765–8775 不冲突。
 * 监听 0.0.0.0: 设备和路由器换 IP / 换网都不用重启服务, 显示地址时现取 [localIp] 即可。
 */
class MicBridgeServer(
    private val context: Context,
    private val playback: MicPlayback = MicPlayback(),
) {

    companion object {
        private const val TAG = "MicBridgeServer"
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val KEYSTORE_ASSET = "mic.p12"
        private const val KEYSTORE_PASS = "maidongmic"
        private const val MAX_FRAME_BYTES = 16 * 1024
        private const val MAX_LINE_BYTES = 8 * 1024
        private val PORT_RANGE = 8788..8798

        private const val OP_TEXT = 0x1
        private const val OP_BINARY = 0x2
        private const val OP_CLOSE = 0x8
        private const val OP_PING = 0x9
        private const val OP_PONG = 0xA
    }

    private var pool = Executors.newCachedThreadPool()
    @Volatile private var running = false
    @Volatile private var boundPort = -1
    @Volatile private var lastError: String? = null
    @Volatile private var clientCount = 0
    private var server: SSLServerSocket? = null

    val isRunning: Boolean get() = running
    fun port(): Int = boundPort
    fun error(): String? = lastError
    fun clients(): Int = clientCount
    fun setVolumePercent(v: Int) = playback.setVolumePercent(v)

    /** 手机该访问的地址; [ip] 传当前局域网 IP(现取, 换网自动跟着变)。 */
    fun url(ip: String?): String? =
        if (running && boundPort > 0 && !ip.isNullOrBlank()) "https://$ip:$boundPort/mic" else null

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        val ssl = createSslContext() ?: return false
        if (pool.isShutdown) pool = Executors.newCachedThreadPool()
        var candidate: SSLServerSocket? = null
        for (port in PORT_RANGE) {
            try {
                val s = ssl.serverSocketFactory.createServerSocket(port, 16) as SSLServerSocket
                s.needClientAuth = false
                candidate = s
                boundPort = port
                break
            } catch (e: Exception) {
                // 端口被占, 换下一个
            }
        }
        if (candidate == null) {
            lastError = "端口 8788–8798 均被占用"
            return false
        }
        server = candidate
        lastError = null
        running = true
        pool.execute {
            try {
                while (running) {
                    val socket = server?.accept() ?: break
                    pool.execute { handleConnection(socket) }
                }
            } catch (e: Exception) {
                if (running) lastError = e.message ?: "手机话筒服务异常"
            } finally {
                running = false
            }
        }
        Log.i(TAG, "手机话筒服务已启动, 端口 $boundPort")
        return true
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        boundPort = -1
        clientCount = 0
        pool.shutdownNow()
        playback.stop()
    }

    // ── TLS ────────────────────────────────────────────────────────────────

    private fun createSslContext(): SSLContext? = runCatching {
        val keyStore = KeyStore.getInstance("PKCS12")
        context.assets.open(KEYSTORE_ASSET).use { keyStore.load(it, KEYSTORE_PASS.toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, KEYSTORE_PASS.toCharArray())
        SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }.getOrElse {
        lastError = "证书加载失败(assets/$KEYSTORE_ASSET 缺失?): ${it.message}"
        Log.e(TAG, "keystore 载入失败", it)
        null
    }

    // ── 连接处理 ────────────────────────────────────────────────────────────

    private fun handleConnection(socket: Socket) {
        try {
            socket.soTimeout = 10_000
            socket.use { client ->
                val input = BufferedInputStream(client.getInputStream())
                val output = client.getOutputStream()
                val requestLine = readAsciiLine(input)
                if (requestLine.isNullOrBlank()) return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeHttp(output, 400, "text/plain; charset=utf-8", "bad request".toByteArray())
                    return
                }
                val target = parts[1]
                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).lowercase(Locale.US)] = line.substring(colon + 1).trim()
                    }
                }
                if (headers["upgrade"]?.lowercase(Locale.US) == "websocket") {
                    serveWebSocket(client, input, output, headers)
                    return
                }
                serveStatic(target.substringBefore('?'), output)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "连接异常: ${e.message}")
        }
    }

    private fun serveStatic(path: String, output: OutputStream) {
        val file = when (path) {
            "/", "/mic", "/mic/", "/mic.html" -> "mobile/mic.html" to "text/html; charset=utf-8"
            "/mic.js" -> "mobile/mic.js" to "application/javascript; charset=utf-8"
            "/mic.crt" -> "mic.crt" to "application/x-x509-ca-cert"
            else -> null
        }
        if (file == null) {
            writeHttp(output, 404, "text/plain; charset=utf-8", "not found".toByteArray())
            return
        }
        val bytes = runCatching { context.assets.open(file.first).use { it.readBytes() } }.getOrNull()
        if (bytes == null) {
            writeHttp(output, 404, "text/plain; charset=utf-8", "asset missing: ${file.first}".toByteArray())
            return
        }
        writeHttp(output, 200, file.second, bytes)
    }

    private fun writeHttp(output: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val head = buildString {
            append("HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        runCatching {
            output.write(head.toByteArray(Charsets.US_ASCII))
            if (body.isNotEmpty()) output.write(body)
            output.flush()
        }
    }

    // ── WebSocket ──────────────────────────────────────────────────────────

    private fun serveWebSocket(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
    ) {
        val key = headers["sec-websocket-key"]
        if (key.isNullOrBlank()) {
            writeHttp(output, 400, "text/plain; charset=utf-8", "missing Sec-WebSocket-Key".toByteArray())
            return
        }
        val accept = Base64.encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((key + WS_GUID).toByteArray(Charsets.US_ASCII)),
            Base64.NO_WRAP,
        )
        val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(handshake.toByteArray(Charsets.US_ASCII))
        output.flush()
        socket.soTimeout = 60_000

        clientCount++
        lastError = null
        playback.start()
        Log.i(TAG, "手机话筒已接入: ${socket.inetAddress?.hostAddress}")

        try {
            while (running) {
                val frame = readFrame(input) ?: break
                when (frame.opcode) {
                    OP_BINARY -> playback.push(frame.payload)
                    OP_TEXT -> handleTextCommand(String(frame.payload, Charsets.UTF_8))
                    OP_PING -> writeFrame(output, OP_PONG, frame.payload)
                    OP_CLOSE -> {
                        writeFrame(output, OP_CLOSE, ByteArray(0))
                        break
                    }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "ws 断开: ${e.message}")
        } finally {
            clientCount--
            if (clientCount <= 0) {
                clientCount = 0
                playback.stop()
            }
        }
    }

    /** 文字帧只做控制: 音量 / 停机。 */
    private fun handleTextCommand(text: String) {
        runCatching {
            val json = JSONObject(text)
            when (json.optString("cmd")) {
                "volume" -> playback.setVolumePercent(json.optInt("value", 70))
                "stop" -> playback.stop()
                "ping" -> {} // 保活, 无需回应
            }
        }
    }

    private class Frame(val opcode: Int, val payload: ByteArray)

    private fun readFrame(input: InputStream): Frame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()
        if (length == 126L) {
            length = ((readByte(input) shl 8) or readByte(input)).toLong()
        } else if (length == 127L) {
            var v = 0L
            repeat(8) { v = (v shl 8) or readByte(input).toLong() }
            length = v
        }
        if (length > MAX_FRAME_BYTES) throw IOException("帧过大: $length")
        val mask = if (masked) readExact(input, 4) else null
        val payload = readExact(input, length.toInt())
        if (mask != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
        }
        return Frame(opcode, payload)
    }

    private fun writeFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        val length = payload.size
        val header = when {
            length < 126 -> byteArrayOf((0x80 or opcode).toByte(), length.toByte())
            length <= 0xFFFF -> byteArrayOf(
                (0x80 or opcode).toByte(), 126.toByte(),
                (length shr 8 and 0xFF).toByte(), (length and 0xFF).toByte(),
            )
            else -> return // 控制帧不会这么大, 服务端不下发大数据
        }
        runCatching {
            output.write(header)
            if (length > 0) output.write(payload)
            output.flush()
        }
    }

    // ── 字节工具 ────────────────────────────────────────────────────────────

    private fun readByte(input: InputStream): Int {
        val v = input.read()
        if (v < 0) throw IOException("连接已断开")
        return v
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(buffer, read, count - read)
            if (n <= 0) throw IOException("连接已断开")
            read += n
        }
        return buffer
    }

    private fun readAsciiLine(input: InputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (builder.isEmpty()) null else builder.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) builder.append(b.toChar())
            if (builder.length > MAX_LINE_BYTES) throw IOException("请求头过长")
        }
        return builder.toString()
    }
}
