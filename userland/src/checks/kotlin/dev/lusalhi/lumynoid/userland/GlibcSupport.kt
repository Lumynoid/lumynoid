package dev.lusalhi.lumynoid.userland

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Loopback HTTP proxy for apt inside the guest. It lets the glibc checks count connections and altered archives, and serve altered
 * `.deb` bytes from a source apt otherwise trusts. Only the Debian CDN is reachable, and the upstream hop uses HTTPS.
 */
internal class AptProxy : AutoCloseable {
    enum class Mode { PASS, TAMPER_DEB, STALL_DEB }

    @Volatile var mode = Mode.PASS
    val connections = AtomicInteger()
    val requests = AtomicInteger()
    /** `.deb` responses served with a flipped bit. */
    val tamperedDebs = AtomicInteger()
    @Volatile var stalled = CountDownLatch(1)

    // An IPv4 literal: the guest dials 127.0.0.1, and getLoopbackAddress() may answer ::1 on Android.
    private val server = ServerSocket(0, 50, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    private val clients = CopyOnWriteArrayList<Socket>()
    private val executor = Executors.newCachedThreadPool { task -> Thread(task, "apt-proxy").apply { isDaemon = true } }
    @Volatile private var closed = false

    val url: String get() = "http://127.0.0.1:${server.localPort}/"

    init {
        executor.execute {
            while (!closed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                connections.incrementAndGet()
                clients += client
                executor.execute { client.use { serve(it) } }
            }
        }
    }

    fun reset(mode: Mode) {
        this.mode = mode
        connections.set(0)
        requests.set(0)
        tamperedDebs.set(0)
        stalled = CountDownLatch(1)
    }

    private fun serve(client: Socket) {
        try {
            val input = client.getInputStream().buffered()
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val (method, target) = lines[0].split(' ').let { it[0] to it.getOrElse(1) { "" } }
            val output = client.getOutputStream()
            val uri = runCatching { java.net.URI(target) }.getOrNull()
            if (method != "GET" || uri == null || uri.scheme != "http" || uri.host !in ALLOWED_HOSTS) {
                output.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray())
                return
            }
            requests.incrementAndGet()
            val upstream = URL("https", uri.host, uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")).openConnection() as HttpURLConnection
            upstream.instanceFollowRedirects = false
            upstream.connectTimeout = 30_000
            upstream.readTimeout = 120_000
            upstream.setRequestProperty("Accept-Encoding", "identity")
            for (line in lines.drop(1)) {
                val separator = line.indexOf(':')
                if (separator <= 0) continue
                val name = line.substring(0, separator)
                if (name.lowercase() in FORWARDED) upstream.setRequestProperty(name, line.substring(separator + 1).trim())
            }
            val code = upstream.responseCode
            val body = if (code >= 400) upstream.errorStream else upstream.inputStream
            val isDeb = uri.rawPath.endsWith(".deb")
            if (isDeb && mode == Mode.STALL_DEB) {
                stalled.countDown()
                // Hold the download open until the checks close the proxy or apt gives up.
                while (!closed && !client.isClosed) Thread.sleep(50)
                return
            }
            output.write("HTTP/1.1 $code ${upstream.responseMessage.orEmpty()}\r\n".toByteArray())
            for ((name, values) in upstream.headerFields) {
                if (name == null || name.lowercase() in DROPPED) continue
                values.forEach { output.write("$name: $it\r\n".toByteArray()) }
            }
            output.write("Connection: close\r\n\r\n".toByteArray())
            if (body != null) copy(body, output, tamper = isDeb && mode == Mode.TAMPER_DEB)
            output.flush()
        } catch (_: IOException) {
            // The guest closed the connection, typically after cancellation.
        } catch (_: InterruptedException) {
        }
    }

    private fun copy(source: InputStream, target: OutputStream, tamper: Boolean) {
        val buffer = ByteArray(64 * 1024)
        var first = tamper
        source.use {
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                // Flip one bit: same length, wrong digest.
                if (first) {
                    buffer[count / 2] = (buffer[count / 2].toInt() xor 1).toByte()
                    tamperedDebs.incrementAndGet()
                }
                first = false
                target.write(buffer, 0, count)
            }
        }
    }

    private fun readHead(input: InputStream): String? {
        val head = StringBuilder()
        while (head.length < 16 * 1024) {
            val next = input.read()
            if (next < 0) return null
            head.append(next.toChar())
            if (head.endsWith("\r\n\r\n")) return head.toString().removeSuffix("\r\n\r\n")
        }
        return null
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        clients.forEach { runCatching { it.close() } }
        executor.shutdownNow()
        executor.awaitTermination(2, TimeUnit.SECONDS)
    }

    private companion object {
        val ALLOWED_HOSTS = setOf("deb.debian.org")
        val FORWARDED = setOf("range", "if-range", "if-modified-since", "user-agent")
        val DROPPED = setOf("transfer-encoding", "connection", "keep-alive", "content-encoding")
    }
}

/** Reads the PT_INTERP program header from a 64-bit little-endian ELF file. Null for a static or non-ELF file. */
internal fun elfInterpreter(file: Path): String? {
    val header = Files.newByteChannel(file).use { channel ->
        val bytes = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        channel.read(bytes)
        bytes.flip()
        if (bytes.remaining() < 64 || bytes.getInt(0) != 0x464c457f || bytes.get(4).toInt() != 2) return null
        Triple(bytes.getLong(0x20), bytes.getShort(0x36).toInt() and 0xffff, bytes.getShort(0x38).toInt() and 0xffff)
    }
    val (offset, size, count) = header
    Files.newByteChannel(file).use { channel ->
        for (index in 0 until count) {
            val entry = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            channel.position(offset + index.toLong() * size)
            channel.read(entry)
            entry.flip()
            if (entry.getInt(0) != 3) continue // PT_INTERP
            val name = ByteBuffer.allocate(entry.getLong(32).toInt())
            channel.position(entry.getLong(8))
            channel.read(name)
            return String(name.array()).trimEnd('\u0000')
        }
    }
    return null
}

/** Total size in bytes of the regular files under a tree, without following links. */
internal fun treeSize(root: Path): Long = Files.walk(root).use { paths ->
    paths.filter { Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }.mapToLong { Files.size(it) }.sum()
}
