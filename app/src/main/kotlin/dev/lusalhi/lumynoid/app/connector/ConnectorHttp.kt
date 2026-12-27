package dev.lusalhi.lumynoid.app.connector

import dev.lusalhi.lumynoid.app.web.isEventStream
import dev.lusalhi.lumynoid.app.web.publicWebClient
import dev.lusalhi.lumynoid.app.web.webUri
import dev.lusalhi.lumynoid.core.parseToolArguments
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import okio.utf8Size
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1")

/** True for a server on this phone. Only such a link may use plain HTTP, as with a local model server. */
internal fun isLocalConnector(url: String): Boolean =
    runCatching { URI(url).let { it.scheme.equals("http", true) && it.host?.lowercase() in LOOPBACK_HOSTS } }.getOrDefault(false)

/**
 * [url] when a connector may call it: HTTPS to a public host, or, for a connector whose own link is on this phone ([local]), also
 * plain HTTP to the phone itself. A public server can never send the app to an address on the phone or in the home network.
 */
internal fun connectorUri(url: String, local: Boolean): URI? {
    if (local && isLocalConnector(url)) {
        return URI(url).takeIf { it.rawUserInfo == null && it.rawFragment == null && (it.port == -1 || it.port in 1..65535) }
    }
    return webUri(url)?.takeIf { it.scheme.equals("https", true) && it.rawFragment == null }
}

/** The link of a custom connector as it is stored, or null when it is not one the app may call. */
internal fun connectorLinkOrNull(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
    val link = if ("://" in trimmed) trimmed else "https://$trimmed"
    return link.takeIf { connectorUri(it, isLocalConnector(it)) != null }
}

internal class ConnectorRequest(
    val url: String,
    /** The connector's own link is on this phone, see [connectorUri]. */
    val local: Boolean,
    val headers: Map<String, String> = emptyMap(),
    /** Null is a GET. */
    val body: String? = null,
    val contentType: String = JSON,
    /** The JSON-RPC id to wait for when the answer is an event stream. */
    val replyId: Long? = null,
) {
    companion object {
        const val JSON = "application/json"
        const val FORM = "application/x-www-form-urlencoded"
    }
}

/** [json] is the answer's JSON object, whatever the status; null when it had none. */
internal class ConnectorReply(val status: Int, val json: JsonObject?, private val header: (String) -> String?) {
    val ok: Boolean get() = status in 200..299
    fun header(name: String): String? = header.invoke(name)
}

/**
 * HTTP for connectors: no redirects, no cookies, public addresses only (see [connectorUri]), and an upper limit on what is read.
 * A cancelled task closes its connection, which is how the protocol cancels a call.
 */
internal class ConnectorHttp(dns: Dns? = null) {
    private val publicClient: OkHttpClient = (if (dns == null) publicWebClient() else publicWebClient(dns)).forConnectors()

    private val localClient: OkHttpClient by lazy {
        publicWebClient { host ->
            if (host.lowercase() !in LOOPBACK_HOSTS) throw UnknownHostException("Not an address on this phone.")
            listOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
        }.forConnectors()
    }

    private fun OkHttpClient.forConnectors(): OkHttpClient = newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    suspend fun send(request: ConnectorRequest): ConnectorReply {
        if (connectorUri(request.url, request.local) == null) throw UnknownHostException("Not an address a connector may call.")
        val builder = Request.Builder().url(request.url).header("Accept", ConnectorRequest.JSON).header("User-Agent", "Lumynoid")
        for ((name, value) in request.headers) builder.header(name, value)
        // From bytes, so OkHttp adds no charset to the content type.
        request.body?.let { builder.post(it.toByteArray().toRequestBody(request.contentType.toMediaType())) }
        val client = if (isLocalConnector(request.url)) localClient else publicClient
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(builder.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) {
                    val reply = try {
                        response.use { it.read(request.replyId, call) }
                    } catch (e: IOException) {
                        continuation.resumeWithException(e)
                        return
                    }
                    continuation.resume(reply)
                }
            })
        }
    }

    private fun Response.read(replyId: Long?, call: Call): ConnectorReply {
        val type = header("Content-Type")
        val json = if (replyId != null && isEventStream(type)) {
            // The reply is complete, so the stream is not drained.
            body.source().readRpcReply(replyId).also { call.cancel() }
        } else {
            val source = body.source()
            if (source.request(MAX_BYTES + 1)) throw IOException("The answer is too large.")
            jsonObjectOrNull(source.readUtf8())
        }
        val all = headers
        return ConnectorReply(code, json) { name -> all.values(name).takeIf { it.isNotEmpty() }?.joinToString(", ") }
    }

    companion object {
        const val MAX_BYTES = 4L * 1024 * 1024
        private const val CALL_TIMEOUT_SECONDS = 120L
    }
}

/**
 * The JSON-RPC answer to [id] from an event stream. Comments, other messages and requests of the server are skipped: the app
 * declares no capability that would let a server ask for something.
 */
internal fun BufferedSource.readRpcReply(id: Long, maxBytes: Long = ConnectorHttp.MAX_BYTES): JsonObject {
    var remaining = maxBytes
    val data = StringBuilder()
    fun answer(): JsonObject? = if (data.isEmpty()) null else jsonObjectOrNull(data.toString())?.takeIf { it.answers(id) }
    while (true) {
        val line = try {
            readUtf8LineStrict(remaining)
        } catch (_: EOFException) {
            return answer() ?: throw IOException("The stream ended without an answer.")
        }
        remaining -= line.utf8Size() + 1
        if (remaining <= 0) throw IOException("The answer is too large.")
        val text = line.removePrefix("\uFEFF")
        if (text.isEmpty()) {
            answer()?.let { return it }
            data.setLength(0)
        } else if (text.startsWith("data:")) {
            if (data.isNotEmpty()) data.append('\n')
            data.append(text.removePrefix("data:").removePrefix(" "))
        }
    }
}

/** An answer has a result or an error. An error may come without the id when the server could not read the request. */
private fun JsonObject.answers(id: Long): Boolean {
    if ("method" in this) return false
    val given = this["id"]
    val matches = (given as? JsonPrimitive)?.content == id.toString()
    return ("result" in this && matches) || ("error" in this && (matches || given == null || given == JsonNull))
}

/** Strict JSON with an object at the root. Nesting is limited, because everything after this walks the tree. */
internal fun jsonObjectOrNull(text: String): JsonObject? = if (nestedTooDeep(text)) null else parseToolArguments(text)

private fun nestedTooDeep(text: String): Boolean {
    var depth = 0
    var quoted = false
    var index = 0
    while (index < text.length) {
        when (text[index]) {
            '\\' -> if (quoted) index++
            '"' -> quoted = !quoted
            '{', '[' -> if (!quoted && ++depth > MAX_DEPTH) return true
            '}', ']' -> if (!quoted) depth--
        }
        index++
    }
    return false
}

private const val MAX_DEPTH = 64
