package com.local.ktv

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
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
        // 证书材料: 由 certs/make-cert.sh 用 openssl 生成。
        // 不用 PKCS12 —— JDK17 keytool 产的 p12 用 HmacPBESHA256 保护,
        // Android 的 BouncyCastle 会抛 InvalidKeyException: No installed provider supports this key。
        private const val KEY_DER_ASSET = "mic_key.der"     // PKCS#8, 未加密
        private const val CERT_DER_ASSET = "mic_cert.der"   // X.509 DER
        // 旧版残留的 PKCS12(有就兜底用, 没有也无所谓)
        private const val KEYSTORE_ASSET = "mic.p12"
        private const val KEYSTORE_PASS = "maidongmic"
        private const val MAX_FRAME_BYTES = 16 * 1024
        private const val MAX_LINE_BYTES = 8 * 1024
        private val PORT_RANGE = 8788..8798

        /** 原生话筒端(MicClientActivity)用的裸 TCP 端口, 与 HTTPS 端口分开。 */
        private val PCM_PORT_RANGE = 8790..8799
        private const val PCM_MAGIC = "MDM1"
        private const val PCM_CHUNK_BYTES = 640      // 20ms @16k/mono/PCM16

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
    private var pcmServer: ServerSocket? = null
    @Volatile private var pcmBoundPort = -1

    val isRunning: Boolean get() = running
    fun port(): Int = boundPort
    fun error(): String? = lastError
    fun clients(): Int = clientCount
    fun setVolumePercent(v: Int) = playback.setVolumePercent(v)

    /** 手机该访问的地址; [ip] 传当前局域网 IP(现取, 换网自动跟着变)。 */
    fun url(ip: String?): String? =
        if (running && boundPort > 0 && !ip.isNullOrBlank()) "https://$ip:$boundPort/mic" else null

    fun pcmPort(): Int = pcmBoundPort

    /** 原生话筒端(App)要填的 "IP:端口"。 */
    fun pcmAddress(ip: String?): String? =
        if (running && pcmBoundPort > 0 && !ip.isNullOrBlank()) "$ip:$pcmBoundPort" else null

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

        // 裸 TCP 通道: 给原生话筒端用, 没有 TLS/WS 开销(局域网内)。
        for (port in PCM_PORT_RANGE) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(port), 16)
                pcmServer = s
                pcmBoundPort = port
                break
            } catch (e: Exception) {
                // 端口被占, 换下一个
            }
        }
        if (pcmServer == null) {
            Log.w(TAG, "原生话筒端口 8790–8799 均被占用, 只有网页版可用")
        } else {
            pool.execute {
                while (running) {
                    val socket = try {
                        pcmServer?.accept() ?: break
                    } catch (e: Exception) {
                        break
                    }
                    pool.execute { handlePcmClient(socket) }
                }
            }
            Log.i(TAG, "原生话筒端已就绪: 端口 $pcmBoundPort")
        }
        return true
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        boundPort = -1
        runCatching { pcmServer?.close() }
        pcmServer = null
        pcmBoundPort = -1
        clientCount = 0
        pool.shutdownNow()
        playback.stop()
    }

    // ── TLS ────────────────────────────────────────────────────────────────

    private fun createSslContext(): SSLContext? {
        val kmf = loadKeyMaterial()
        if (kmf == null) return null
        return runCatching {
            // 老设备(API 19/20)默认不启用 TLS1.2, 显式指定
            val protocol = if (android.os.Build.VERSION.SDK_INT >= 21) "TLS" else "TLSv1.2"
            SSLContext.getInstance(protocol).apply { init(kmf.keyManagers, null, null) }
        }.getOrElse {
            lastError = "TLS 初始化失败: ${it.message}"
            Log.e(TAG, "SSLContext 初始化失败", it)
            null
        }
    }

    /**
     * 装配密钥材料: 读 assets 里的 DER 私钥 + DER 证书, 在内存里拼一个空的 PKCS12 KeyStore 装进去。
     * 全程不解析 PKCS12 的 MAC —— 这正是老 Android 解不开 keytool 新格式 p12 的原因。
     */
    private fun loadKeyMaterial(): KeyManagerFactory? {
        val cert: java.security.cert.Certificate? = runCatching {
            context.assets.open(CERT_DER_ASSET).use {
                java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it)
            }
        }.getOrElse { e ->
            Log.w(TAG, "读不到 assets/$CERT_DER_ASSET: ${e.message}")
            null
        }
        val privateKey: java.security.PrivateKey? = runCatching {
            context.assets.open(KEY_DER_ASSET).use {
                java.security.KeyFactory.getInstance("RSA")
                    .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(it.readBytes()))
            }
        }.getOrElse { e ->
            Log.w(TAG, "读不到 assets/$KEY_DER_ASSET: ${e.message}")
            null
        }

        if (cert != null && privateKey != null) {
            // 空口令和占位口令各试一次: 个别机型的 PKCS12 实现不接受空口令
            for (pass in listOf(charArrayOf(), KEYSTORE_PASS.toCharArray())) {
                val kmf = runCatching {
                    val keyStore = KeyStore.getInstance("PKCS12")
                    keyStore.load(null, null)
                    keyStore.setKeyEntry("mic", privateKey, pass, arrayOf(cert))
                    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                        init(keyStore, pass)
                    }
                }.getOrElse { e ->
                    Log.w(TAG, "PKCS12 内存装配失败: ${e.message}")
                    null
                }
                if (kmf != null) return kmf
            }
            lastError = "证书装配失败(该机型 PKCS12 不可用)"
            Log.e(TAG, "证书装配失败")
        }

        // 兜底: 老版本打进去的 PKCS12(在本机用 openssl 生成的那种是能读的)
        return runCatching {
            val keyStore = KeyStore.getInstance("PKCS12")
            context.assets.open(KEYSTORE_ASSET).use { keyStore.load(it, KEYSTORE_PASS.toCharArray()) }
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, KEYSTORE_PASS.toCharArray())
            }
        }.getOrElse { e ->
            lastError = "证书加载失败: assets/$KEY_DER_ASSET 未打包? (${e.message})"
            Log.e(TAG, "证书加载失败", e)
            null
        }
    }

    // ── 连接处理 ────────────────────────────────────────────────────────────

    // ── 原生话筒端(裸 TCP PCM) ────────────────────────────────────────────

    /**
     * 原生话筒端连接: 先 4 字节魔数 "MDM1", 服务端回 "OK\n", 之后全是裸 PCM。
     * 只接受私有网段对端(局域网), 避免把这个端口暴露到公网。
     */
    private fun handlePcmClient(socket: Socket) {
        val host = socket.inetAddress?.hostAddress ?: "?"
        if (!isPrivateIpv4(host)) {
            Log.w(TAG, "拒绝非局域网话筒端: $host")
            runCatching { socket.close() }
            return
        }
        runCatching { socket.tcpNoDelay = true }
        runCatching { socket.soTimeout = 30_000 }
        val input: InputStream
        try {
            input = BufferedInputStream(socket.getInputStream())
            val magic = ByteArray(PCM_MAGIC.length)
            if (!readFully(input, magic, 0, magic.size)) return
            if (String(magic, Charsets.US_ASCII) != PCM_MAGIC) {
                Log.w(TAG, "话筒端握手不匹配: $host")
                return
            }
            socket.getOutputStream().apply {
                write("OK\n".toByteArray(Charsets.US_ASCII))
                flush()
            }
            clientCount++
            lastError = null
            playback.start()
            Log.i(TAG, "原生话筒端已接入: $host")

            val buf = ByteArray(PCM_CHUNK_BYTES)
            while (running) {
                var read = 0
                while (read < buf.size) {
                    val n = input.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                if (read <= 0) break
                playback.push(if (read == buf.size) buf.copyOf() else buf.copyOf(read))
            }
        } catch (e: IOException) {
            Log.w(TAG, "话筒端断开: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "话筒端异常: ${e.message}")
        } finally {
            clientCount--
            if (clientCount <= 0) {
                clientCount = 0
                playback.stop()
            }
            runCatching { socket.close() }
        }
    }

    private fun readFully(input: InputStream, dst: ByteArray, offset: Int, length: Int): Boolean {
        var done = 0
        while (done < length) {
            val n = input.read(dst, offset + done, length - done)
            if (n < 0) return false
            done += n
        }
        return true
    }

    /** 只认 10/8、172.16/12、192.168/16 这类局域网地址。 */
    private fun isPrivateIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return host == "127.0.0.1"
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return when {
            a == 10 -> true
            a == 172 && b in 16..31 -> true
            a == 192 && b == 168 -> true
            a == 127 -> true
            else -> false
        }
    }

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
