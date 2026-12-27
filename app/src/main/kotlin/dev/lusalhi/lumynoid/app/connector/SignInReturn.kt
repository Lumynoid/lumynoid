package dev.lusalhi.lumynoid.app.connector

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okio.buffer
import okio.source
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Where the browser brings the answer of a sign-in (AD-38): an address on this phone that exists only while a sign-in waits. Services
 * take `http://localhost` from an app on the user's own device (RFC 8252), while many refuse a link scheme of an app. Any app on the
 * phone can call it, so only a request with the waiting sign-in's own state counts, and the code in it is worth nothing without the
 * verifier the app keeps (PKCE).
 */
internal class SignInReturn private constructor(private val server: ServerSocket, private val page: String) : Closeable {
    private val origin = "http://localhost:${server.localPort}"
    private val connections: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    val redirectUri: String = origin + PATH

    /** Waits for the address the browser was sent to with [state], and answers the browser with the page. Blocks threads: call on I/O. */
    suspend fun answer(state: String): String = coroutineScope {
        val answer = CompletableDeferred<String>()
        launch {
            while (true) {
                // Closing the server ends the wait.
                val socket = try { server.accept() } catch (_: IOException) { break }
                connections += socket
                // Browsers open connections ahead and leave them silent, so one must not hold up the next.
                launch {
                    try {
                        socket.use { serve(it, state) }?.let(answer::complete)
                    } catch (_: IOException) {
                        // The browser went away; it asks again when it still wants something.
                    } finally {
                        connections -= socket
                    }
                }
            }
        }
        try {
            answer.await()
        } finally {
            close()
        }
    }

    private fun serve(socket: Socket, state: String): String? {
        socket.soTimeout = READ_MILLIS
        val source = socket.getInputStream().source().buffer()
        val request = source.readUtf8LineStrict(MAX_LINE_BYTES).split(' ')
        // The rest is read too: a connection closed with unread data can lose the answer on its way.
        var lines = 0
        while (source.readUtf8LineStrict(MAX_LINE_BYTES).isNotEmpty()) if (++lines > MAX_LINES) return null
        val target = request.getOrNull(1).orEmpty()
        val counts = request.first() == "GET" && target.substringBefore('?') == PATH && queryOf(target)["state"] == state
        val body = (if (counts) page else "").toByteArray()
        val head = "HTTP/1.1 ${if (counts) "200 OK" else "404 Not Found"}\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(head.toByteArray())
            write(body)
            flush()
        }
        return if (counts) origin + target else null
    }

    override fun close() {
        server.close()
        for (socket in connections) {
            try {
                socket.close()
            } catch (_: IOException) {
                // It is gone either way.
            }
        }
    }

    companion object {
        private const val PATH = "/callback"
        private const val READ_MILLIS = 5_000
        private const val MAX_LINE_BYTES = 16L * 1024
        private const val MAX_LINES = 100

        /** The usual port. A user who registers an app of their own at a service has to give it the exact address. */
        private const val PORT = 41729
        const val OWN_APP_REDIRECT = "http://localhost:$PORT$PATH"

        /** Opens the address. When something else has the usual port, any other one does, unless it has to be [exact]. */
        fun open(page: String, exact: Boolean): SignInReturn {
            val server = try {
                listen(PORT)
            } catch (e: IOException) {
                if (exact) throw SignInException(ConnectProblem.SIGN_IN_FAILED, "Port $PORT on this phone is in use")
                listen(0)
            }
            return SignInReturn(server, page)
        }

        private fun listen(port: Int): ServerSocket {
            val server = ServerSocket()
            try {
                server.reuseAddress = true
                server.bind(InetSocketAddress(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), port))
            } catch (e: IOException) {
                server.close()
                throw e
            }
            return server
        }
    }
}
