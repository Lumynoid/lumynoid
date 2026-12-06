package dev.lusalhi.lumynoid.app.skill

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One TLS WebSocket. Bound lengths before reading payloads; request no extensions or subprotocol. */
internal class SkillWebSocket : AutoCloseable {
    private val lock = Any()
    private var closed = false
    private var tcp: Socket? = null
    private var tunnel: SSLSocket? = null
    private lateinit var frames: SkillWebSocketFrames

    suspend fun connect(url: HttpUrl, resolver: Dns) = io {
        val addresses = skillDns(resolver).lookup(url.host)
        val raw = dialSkillRoute(addresses.map { InetSocketAddress(it, url.port) }, ::openSocket)
        raw.soTimeout = 7_000
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val tls = factory.createSocket(raw, url.host, url.port, true) as SSLSocket
        synchronized(lock) {
            if (closed) {
                tls.close()
                throw IOException("WebSocket grant closed")
            }
            tunnel = tls
        }
        tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        tls.startHandshake()
        if (raw.isClosed) throw IOException("WebSocket grant closed")
        val reader = BufferedInputStream(tls.inputStream)
        val writer = BufferedOutputStream(tls.outputStream)
        upgrade(url, reader, writer)
        frames = SkillWebSocketFrames(reader, writer)
    }

    suspend fun send(text: String) = io { frames.sendText(text) }
    suspend fun receive(): String = io { frames.receiveText() }
    override fun close() {
        val (raw, tls) = synchronized(lock) {
            closed = true
            tcp to tunnel
        }
        try {
            raw?.close()
        } finally {
            tls?.close()
        }
    }

    private fun openSocket(): Socket = synchronized(lock) {
        if (closed) throw IOException("WebSocket grant closed")
        PublicSkillSockets.createSocket().also { tcp = it }
    }

    private suspend fun <T> io(action: () -> T): T = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { runCatching { close() } }
            if (continuation.isActive) {
                try {
                    continuation.resume(action())
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
        }
    }

    private fun upgrade(url: HttpUrl, input: InputStream, output: OutputStream) {
        val key = Base64.getEncoder().encodeToString(ByteArray(16).also(random::nextBytes))
        val host = if (':' in url.host) "[${url.host}]" else url.host
        val authority = if (url.port == 443) host else "$host:${url.port}"
        val target = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
        output.write(("GET $target HTTP/1.1\r\nHost: $authority\r\nUpgrade: websocket\r\n" +
            "Connection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: $key\r\n\r\n")
            .toByteArray(Charsets.US_ASCII))
        output.flush()
        var remaining = 8 * 1024
        fun line(): String {
            val text = StringBuilder()
            while (--remaining >= 0) {
                val byte = input.read()
                if (byte == '\r'.code && --remaining >= 0 && input.read() == '\n'.code) return text.toString()
                if (byte < 32 || byte > 126) break
                text.append(byte.toChar())
            }
            throw IOException("Invalid or oversized WebSocket response headers")
        }
        if (!line().matches(Regex("HTTP/1\\.1 101(?: .*)?"))) throw IOException("WebSocket upgrade refused")
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = line()
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) throw IOException("Invalid WebSocket header")
            val name = line.substring(0, colon).lowercase()
            if (!name.matches(Regex("[a-z0-9!#$%&'*+.^_`|~-]+"))) throw IOException("Invalid WebSocket header name")
            headers.merge(name, line.substring(colon + 1).trim(), { a, b -> "$a,$b" })
        }
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
            .digest((key + WS_GUID).toByteArray(Charsets.US_ASCII)))
        if (!headers["upgrade"].equals("websocket", ignoreCase = true) ||
            headers["connection"]?.split(',')?.any { it.trim().equals("upgrade", ignoreCase = true) } != true ||
            headers["sec-websocket-accept"] != accept ||
            "sec-websocket-extensions" in headers || "sec-websocket-protocol" in headers
        ) throw IOException("Invalid WebSocket upgrade")
    }

    private companion object {
        val random = SecureRandom()
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }
}

internal fun dialSkillRoute(routes: List<InetSocketAddress>, openSocket: () -> Socket): Socket {
    val deadline = System.nanoTime() + 7_000_000_000L
    var lastFailure: IOException? = null
    for ((index, route) in routes.withIndex()) {
        val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
        if (remainingMs <= 0) break
        val socket = openSocket()
        try {
            val timeout = if (index == routes.lastIndex) remainingMs else minOf(remainingMs, 2_000)
            socket.connect(route, timeout)
            return socket
        } catch (e: IOException) {
            lastFailure = e
            runCatching { socket.close() }
        }
    }
    throw IOException("Could not connect to the WebSocket destination", lastFailure)
}

/** RFC 6455 text/control frames; the broker never passes compressed or binary messages to a skill. */
internal class SkillWebSocketFrames(private val input: InputStream, private val output: OutputStream) {
    fun sendText(text: String) = writeFrame(1, text.encodeToByteArray(throwOnInvalidSequence = true))

    fun receiveText(): String {
        var text: ByteArrayOutputStream? = null
        repeat(MAX_FRAMES) {
            val first = readByte()
            val second = readByte()
            val final = first and 128 != 0
            val opcode = first and 15
            if (first and 112 != 0 || second and 128 != 0) throw IOException("Invalid WebSocket frame")
            val length = when (val indicator = second and 127) {
                126 -> ((readByte() shl 8) or readByte()).also {
                    if (it < 126) throw IOException("Noncanonical WebSocket frame length")
                }
                127 -> throw IOException("WebSocket frame exceeds limit")
                else -> indicator
            }
            if (opcode >= 8) {
                if (!final || length > 125 || opcode !in 8..10) throw IOException("Invalid WebSocket control")
                val payload = readPayload(length)
                when (opcode) {
                    8 -> {
                        if (length != 1) writeFrame(8, payload)
                        throw EOFException("WebSocket closed")
                    }
                    9 -> writeFrame(10, payload)
                }
                return@repeat
            }
            if (opcode != (if (text == null) 1 else 0) || length > MAX_BYTES - (text?.size() ?: 0)) {
                throw IOException("Unsupported or oversized WebSocket message")
            }
            val chunk = readPayload(length)
            if (final && text == null) return chunk.decodeToString(throwOnInvalidSequence = true)
            val message = text ?: ByteArrayOutputStream().also { text = it }
            message.write(chunk)
            if (final) return message.toByteArray().decodeToString(throwOnInvalidSequence = true)
        }
        throw IOException("Too many WebSocket frames")
    }

    private fun readByte(): Int = input.read().also { if (it < 0) throw EOFException("WebSocket ended") }

    private fun readPayload(length: Int): ByteArray {
        val bytes = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(bytes, read, length - read)
            if (count <= 0) throw EOFException("WebSocket frame ended")
            read += count
        }
        return bytes
    }

    private fun writeFrame(opcode: Int, payload: ByteArray) {
        if (payload.size > MAX_BYTES) throw IOException("WebSocket message exceeds limit")
        val mask = ByteArray(4).also(random::nextBytes)
        output.write(128 or opcode)
        if (payload.size < 126) output.write(128 or payload.size) else {
            output.write(128 or 126)
            output.write(payload.size ushr 8)
            output.write(payload.size and 255)
        }
        output.write(mask)
        for (index in payload.indices) output.write(payload[index].toInt() xor mask[index and 3].toInt())
        output.flush()
    }

    companion object {
        private val random = SecureRandom()
        private const val MAX_FRAMES = 32
        // JSON escaping can expand a byte sixfold; keep complete broker replies inside 64 KiB.
        const val MAX_BYTES = 8 * 1024
    }
}
