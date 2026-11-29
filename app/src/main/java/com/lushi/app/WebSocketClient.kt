package com.lushi.app

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class WebSocketClient(
    private val url: String,
    private val listener: Listener,
    private val headers: Map<String, String> = emptyMap()
) {
    interface Listener {
        fun onOpen()
        fun onMessage(text: String)
        fun onClosed(reason: String)
        fun onError(reason: String)
    }

    private val random = SecureRandom()
    private val sendLock = Any()
    private val finished = AtomicBoolean(false)

    @Volatile
    private var socket: SSLSocket? = null

    @Volatile
    private var input: InputStream? = null

    @Volatile
    private var output: OutputStream? = null

    @Volatile
    private var open = false

    fun connect() {
        Thread({
            try {
                runConnection()
            } catch (t: Throwable) {
                fail(t)
            }
        }, "lushi-ws").apply { isDaemon = true }.start()
    }

    private fun runConnection() {
        val uri = URI(url)
        val host = uri.host ?: throw IOException("Invalid websocket url")
        val port = if (uri.port == -1) 443 else uri.port

        val raw = java.net.Socket()
        raw.tcpNoDelay = true
        raw.connect(InetSocketAddress(host, port), 15000)
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
        socket = ssl
        val params = ssl.sslParameters
        params.serverNames = listOf(SNIHostName(host))
        params.endpointIdentificationAlgorithm = "HTTPS"
        ssl.sslParameters = params
        ssl.soTimeout = HANDSHAKE_TIMEOUT_MS
        try {
            ssl.startHandshake()
        } catch (e: SocketTimeoutException) {
            throw IOException("TLS handshake timed out", e)
        }
        input = ssl.inputStream
        output = ssl.outputStream

        val keyBytes = ByteArray(16)
        random.nextBytes(keyBytes)
        val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") +
            (uri.rawQuery?.let { "?$it" } ?: "")
        val request = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(host).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(key).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            headers.forEach { (name, value) ->
                require(name.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+"))) {
                    "Invalid WebSocket header name"
                }
                require('\r' !in value && '\n' !in value) {
                    "Invalid WebSocket header value"
                }
                append(name).append(": ").append(value).append("\r\n")
            }
            append("\r\n")
        }
        output?.write(request.toByteArray(Charsets.UTF_8))
        output?.flush()

        val response = try {
            readHttpResponse(input!!)
        } catch (e: SocketTimeoutException) {
            throw IOException("WebSocket HTTP handshake timed out", e)
        }
        val responseLines = response.split("\r\n")
        val statusLine = responseLines.firstOrNull().orEmpty()
        if (!Regex("^HTTP/1\\.[01] 101(?: .*)?$").matches(statusLine)) {
            throw IOException("Handshake rejected: $statusLine")
        }

        val responseHeaders = responseLines.drop(1).filter { it.isNotBlank() }
        val acceptHeaders = responseHeaders.filter {
            it.substringBefore(":").equals("Sec-WebSocket-Accept", ignoreCase = true)
        }
        if (acceptHeaders.size != 1) {
            throw IOException("Missing or duplicate websocket accept header")
        }

        val upgrade = responseHeaders
            .filter { it.substringBefore(":").equals("Upgrade", ignoreCase = true) }
            .flatMap { it.substringAfter(":", "").split(",") }
            .any { it.trim().equals("websocket", ignoreCase = true) }

        val connectionUpgrade = responseHeaders
            .filter { it.substringBefore(":").equals("Connection", ignoreCase = true) }
            .flatMap { it.substringAfter(":", "").split(",") }
            .any { it.trim().equals("upgrade", ignoreCase = true) }

        if (!upgrade || !connectionUpgrade) {
            throw IOException("Invalid websocket upgrade headers")
        }

        val expected = Base64.encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((key + WS_GUID).toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP
        )
        val accept = acceptHeaders.single().substringAfter(":", "").trim()
        if (accept != expected) {
            throw IOException("Invalid websocket accept key")
        }

        if (finished.get()) {
            closeQuietly()
            return
        }
        ssl.soTimeout = 0
        open = true
        listener.onOpen()
        readLoop()
        finish("Connection closed")
    }

    private fun readHttpResponse(stream: InputStream): String {
        val out = ByteArrayOutputStream()
        val pattern = byteArrayOf(13, 10, 13, 10)
        var match = 0
        while (true) {
            val b = stream.read()
            if (b < 0) throw EOFException("Closed during handshake")
            out.write(b)
            val v = b.toByte()
            match = if (v == pattern[match]) {
                match + 1
            } else if (v == pattern[0]) {
                1
            } else {
                0
            }
            if (match == 4) break
            if (out.size() > 32768) throw IOException("Handshake response too large")
        }
        return out.toString("UTF-8")
    }

    private fun readLoop() {
        var fragmentedOpcode = -1
        val fragments = ByteArrayOutputStream()
        while (open) {
            val first = readByte()
            if (first and 0x70 != 0) throw IOException("Unsupported frame extension")
            val fin = first and 0x80 != 0
            val opcode = first and 0x0F
            if (opcode !in setOf(0x0, 0x1, 0x2, 0x8, 0x9, 0xA)) {
                throw IOException("Unsupported websocket opcode")
            }

            val controlFrame = opcode >= 0x8
            if (controlFrame && !fin) throw IOException("Fragmented control frame")

            val second = readByte()
            val masked = second and 0x80 != 0
            if (masked) throw IOException("Server frames must not be masked")

            var length = (second and 0x7F).toLong()
            if (length == 126L) {
                length = ((readByte() shl 8) or readByte()).toLong()
                if (length < 126L) throw IOException("Non-canonical frame length")
            } else if (length == 127L) {
                val firstLengthByte = readByte()
                if (firstLengthByte and 0x80 != 0) {
                    throw IOException("Invalid 64-bit frame length")
                }
                length = firstLengthByte.toLong()
                repeat(7) { length = (length shl 8) or readByte().toLong() }
                if (length < 65536L) throw IOException("Non-canonical frame length")
            }

            if (controlFrame && length > 125L) {
                throw IOException("Control frame too large")
            }
            if (length > MAX_MESSAGE) throw IOException("Frame too large")

            if (opcode == 0x0 && fragmentedOpcode == -1) {
                throw IOException("Unexpected continuation")
            }
            if ((opcode == 0x1 || opcode == 0x2) && fragmentedOpcode != -1) {
                throw IOException("New data frame during fragmented message")
            }

            val payload = readExact(length.toInt())
            when (opcode) {
                0x0 -> {
                    if (fragmentedOpcode == -1) throw IOException("Unexpected continuation")
                    fragments.write(payload)
                    if (fragments.size() > MAX_MESSAGE) throw IOException("Message too large")
                    if (fin) {
                        deliver(fragmentedOpcode, fragments.toByteArray())
                        fragmentedOpcode = -1
                        fragments.reset()
                    }
                }
                0x1, 0x2 -> {
                    if (fin) {
                        deliver(opcode, payload)
                    } else {
                        fragmentedOpcode = opcode
                        fragments.reset()
                        fragments.write(payload)
                    }
                }
                0x8 -> {
                    finish(closeReason(payload))
                    return
                }
                0x9 -> sendFrame(0xA, payload)
                0xA -> Unit
            }
        }
    }

    private fun deliver(opcode: Int, payload: ByteArray) {
        if (opcode == 0x1 || opcode == 0x2) {
            listener.onMessage(String(payload, Charsets.UTF_8))
        }
    }

    private fun closeReason(payload: ByteArray): String {
        if (payload.size <= 2) return "Gemini closed the session"
        val reason = String(payload, 2, payload.size - 2, Charsets.UTF_8).trim()
        return reason.ifEmpty { "Gemini closed the session" }
    }

    fun sendText(text: String) {
        if (!open) return
        try {
            sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
        } catch (t: Throwable) {
            fail(t)
        }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        synchronized(sendLock) {
            val out = output ?: throw IOException("Not connected")
            val header = ByteArrayOutputStream()
            header.write(0x80 or opcode)
            when {
                payload.size < 126 -> header.write(0x80 or payload.size)
                payload.size <= 0xFFFF -> {
                    header.write(0x80 or 126)
                    header.write((payload.size shr 8) and 0xFF)
                    header.write(payload.size and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    val size = payload.size.toLong()
                    for (i in 7 downTo 0) {
                        header.write(((size shr (8 * i)) and 0xFF).toInt())
                    }
                }
            }
            val mask = ByteArray(4)
            random.nextBytes(mask)
            header.write(mask)
            val framed = ByteArray(payload.size)
            for (i in payload.indices) {
                framed[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            out.write(header.toByteArray())
            out.write(framed)
            out.flush()
        }
    }

    private fun readByte(): Int {
        val b = input?.read() ?: throw IOException("Not connected")
        if (b < 0) throw EOFException("Socket closed")
        return b
    }

    private fun readExact(count: Int): ByteArray {
        val data = ByteArray(count)
        var offset = 0
        val stream = input ?: throw IOException("Not connected")
        while (offset < count) {
            val read = stream.read(data, offset, count - offset)
            if (read < 0) throw EOFException("Socket closed")
            offset += read
        }
        return data
    }

    private fun fail(t: Throwable) {
        if (!finished.compareAndSet(false, true)) return
        open = false
        closeQuietly()
        listener.onError(t.message ?: "Connection error")
    }

    private fun finish(reason: String) {
        if (!finished.compareAndSet(false, true)) return
        open = false
        closeQuietly()
        listener.onClosed(reason)
    }

    fun disconnect() {
        if (!finished.compareAndSet(false, true)) {
            closeQuietly()
            return
        }
        open = false
        try {
            sendFrame(0x8, byteArrayOf(3, 0xE8.toByte(), 0, 0))
        } catch (_: Throwable) {
        }
        closeQuietly()
    }

    private fun closeQuietly() {
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_MESSAGE = 16 * 1024 * 1024
        private const val HANDSHAKE_TIMEOUT_MS = 15000
    }
}
