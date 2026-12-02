package dev.lusalhi.lumynoid.app.skill

import dev.lusalhi.lumynoid.app.web.PublicDns
import dev.lusalhi.lumynoid.app.web.isPublicAddress
import dev.lusalhi.lumynoid.app.web.publicWebClient
import dev.lusalhi.lumynoid.app.web.webUri
import dev.lusalhi.lumynoid.core.parseToolArguments
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume

internal sealed interface SkillEgressPolicy {
    data object Offline : SkillEgressPolicy
    data object Public : SkillEgressPolicy

    /** This lane receives only named, app-owned requests. A worker supplies neither the URL nor credentials. */
    class Authenticated(operations: Map<String, Operation>) : SkillEgressPolicy {
        private val rules = operations.toMap()
        fun operation(name: String): Operation? = rules[name]
    }

    data class Operation(val url: String, val headers: Headers)
}

/** A fresh, non-transferable broker attached to one isolated worker after runner approval. */
internal class SkillEgress(
    private val policy: SkillEgressPolicy,
    private val resolver: Dns = Dns.SYSTEM,
    http: OkHttpClient? = null,
) : AutoCloseable {
    private val lock = Any()
    private val client by lazy { http ?: skillHttpClient(resolver) }
    private var closed = false
    private var call: Call? = null
    private var socket: SkillWebSocket? = null

    suspend fun exchange(line: String): String {
        if (synchronized(lock) { closed } || policy == SkillEgressPolicy.Offline) return failure("No network grant")
        val request = parseToolArguments(line) ?: return failure("Invalid network request")
        val op = request.string("op") ?: return failure("Invalid network request")
        return when (val scope = policy) {
            SkillEgressPolicy.Offline -> failure("No network grant")
            SkillEgressPolicy.Public -> when (op) {
                "get" -> request.onlyString("url")?.let { get(it) } ?: failure("Invalid HTTPS request")
                "wss-open" -> request.onlyString("url")?.let { open(it) } ?: failure("Invalid WebSocket URL")
                "wss-send" -> request.onlyString("text")?.let { text ->
                    webSocket { send(text); success() }
                } ?: failure("Invalid WebSocket message")
                "wss-receive" -> if (request.size == 1) webSocket {
                    val text = receive()
                    success { put("text", text) }
                } else failure("Invalid network request")
                "wss-close" -> if (request.size == 1) {
                    closeSocket()
                    success()
                } else failure("Invalid network request")
                else -> failure("Operation is outside the public grant")
            }
            is SkillEgressPolicy.Authenticated -> {
                val rule = request.onlyString("name")?.takeIf { op == "operation" }?.let(scope::operation)
                    ?: return failure("Operation is outside authenticated policy")
                get(rule.url, rule.headers)
            }
        }
    }

    private suspend fun get(raw: String, headers: Headers? = null): String {
        val url = publicSkillUrl(raw) ?: return failure("HTTPS destination is not public")
        val request = Request.Builder().url(url).apply { if (headers != null) headers(headers) }.build()
        val operation = client.newCall(request)
        synchronized(lock) {
            if (closed || call != null) return failure("Network grant is unavailable")
            call = operation
        }
        return try {
            operation.readBounded()
        } finally {
            synchronized(lock) { if (call === operation) call = null }
        }
    }

    private suspend fun open(raw: String): String {
        val url = publicSkillUrl(raw, websocket = true) ?: return failure("WebSocket destination is not public")
        val connection = synchronized(lock) {
            if (closed || socket != null) return failure("WebSocket grant is unavailable")
            SkillWebSocket().also { socket = it }
        }
        return webSocket(connection) { connect(url, resolver); success() }
    }

    private suspend fun webSocket(
        connection: SkillWebSocket? = synchronized(lock) { socket },
        action: suspend SkillWebSocket.() -> String,
    ): String {
        if (connection == null) return failure("No WebSocket is open")
        return try {
            connection.action()
        } catch (_: IOException) {
            closeSocket()
            failure("WebSocket exchange failed")
        } catch (_: IllegalArgumentException) {
            closeSocket()
            failure("Invalid WebSocket text")
        }
    }

    private fun closeSocket() {
        val owned = synchronized(lock) { socket.also { socket = null } }
        owned?.let { runCatching { it.close() } }
    }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            call.also { call = null }
        }
        active?.cancel()
        closeSocket()
    }
}

internal fun publicSkillUrl(raw: String, websocket: Boolean = false): HttpUrl? {
    if (raw.length > 2_048 || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
    val expected = if (websocket) "wss://" else "https://"
    if (!raw.startsWith(expected)) return null
    val candidate = if (websocket) "https://${raw.removePrefix(expected)}" else raw
    val uri = webUri(candidate) ?: return null
    if (uri.rawFragment != null) return null
    val url = candidate.toHttpUrlOrNull() ?: return null
    val host = url.host.trimEnd('.')
    if (host.endsWith(".localhost") || host.endsWith(".local") || host.none { it == '.' || it == ':' }) return null
    return url
}

internal fun skillHttpClient(dns: Dns = Dns.SYSTEM): OkHttpClient =
    publicWebClient(skillDns(dns)).newBuilder()
        .socketFactory(PublicSkillSockets)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .build()

internal fun skillDns(
    upstream: Dns,
    locallyAssigned: (InetAddress) -> Boolean = ::isLocallyAssigned,
): Dns {
    val public = PublicDns(upstream)
    return Dns { hostname ->
        public.lookup(hostname).also { addresses ->
            if (addresses.any(locallyAssigned)) throw UnknownHostException("The host resolves to this device")
        }
    }
}

private fun isLocallyAssigned(address: InetAddress): Boolean = NetworkInterface.getByInetAddress(address) != null

internal object PublicSkillSockets : SocketFactory() {
    override fun createSocket(): Socket = object : Socket(Proxy.NO_PROXY) {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val address = (endpoint as? InetSocketAddress)?.address
            if (address == null || !isPublicAddress(address) || isLocallyAssigned(address)) {
                throw IOException("Socket destination is not public")
            }
            super.connect(endpoint, timeout)
        }
    }

    override fun createSocket(host: String, port: Int): Socket = unsupported()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()
    private fun unsupported(): Nothing = throw IOException("Expected a verified socket route")
}

private suspend fun Call.readBounded(): String = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    if (!continuation.isActive) return@suspendCancellableCoroutine
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { continuation.resume(failure("HTTPS request failed")) }

        override fun onResponse(call: Call, response: Response) {
            response.use {
                if (!continuation.isActive) return
                val reply = try {
                    val source = it.body.source()
                    if (source.request(HTTP_BODY_LIMIT + 1)) failure("HTTPS response exceeds the size limit")
                    else {
                        val content = Base64.getEncoder().encodeToString(source.readByteArray())
                        success { put("status", it.code); put("bodyBase64", content) }
                    }
                } catch (_: IOException) {
                    failure("HTTPS response failed")
                }
                continuation.resume(reply)
            }
        }
    })
}

private const val HTTP_BODY_LIMIT = 24 * 1024L
private fun JsonObject.string(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.onlyString(key: String): String? = if (size == 2) string(key) else null
private fun success(fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): String =
    buildJsonObject { put("ok", true); fields() }.toString()
private fun failure(message: String): String = buildJsonObject { put("ok", false); put("error", message) }.toString()
