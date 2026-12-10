package dev.lusalhi.lumynoid.app.web

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun interface WebTransport {
    /** One GET, without following redirects. */
    suspend fun get(url: String): WebResponse
}

internal fun interface WebJsonTransport {
    /** One HTTPS GET; a subscription key is supported only for the fixed Brave endpoint. */
    suspend fun getJson(url: String, braveKey: String?): WebResponse
}

/** Raw downloads for skill sources (AD-21): the same public-address, no-cookie and no-redirect rules as [WebTransport]. */
internal fun interface SkillTransport {
    /** One HTTPS GET of raw bytes, without following redirects. A 2xx body over [maxBytes] throws [ResponseTooLargeException]. */
    suspend fun getBytes(url: String, maxBytes: Long): WebResponse
}

/** A 2xx body was larger than the caller's limit; nothing of it is returned. */
internal class ResponseTooLargeException(message: String) : IOException(message)

internal data class WebResponse(
    val status: Int,
    val location: String? = null,
    val contentType: String? = null,
    val body: ByteArray = byteArrayOf(),
    val contentRange: String? = null,
    val contentEncodings: List<String> = emptyList(),
    val mcpReply: JsonObject? = null,
    /** GitHub's `x-ratelimit-remaining`, so a used-up anonymous limit has its own reason. */
    val rateLimitRemaining: String? = null,
) {
    val redirects: Boolean get() = when (status) {
        301, 302, 303, 307, 308 -> true
        else -> false
    }

    val hasUnsupportedEncoding: Boolean
        get() = contentEncodings.hasUnsupportedEncoding()
}

internal class PublicWebTransport(private val client: OkHttpClient = publicWebClient()) :
    WebTransport, WebJsonTransport, KeylessSearchTransport, SkillTransport {
    override suspend fun get(url: String): WebResponse {
        val destination = webUri(url)?.let { url.toHttpUrlOrNull() }
            ?: throw IOException("Not a public HTTP(S) URL.")
        val request = Request.Builder().url(destination)
            .header("Accept", "text/html, application/xhtml+xml").build()
        return execute(request, ::isHtml, "HTML response exceeds 2 MiB.")
    }

    override suspend fun getBytes(url: String, maxBytes: Long): WebResponse {
        val destination = webUri(url)?.takeIf { it.scheme.equals("https", ignoreCase = true) }?.let { url.toHttpUrlOrNull() }
            ?: throw IOException("Not a public HTTPS URL.")
        // Identity keeps the bytes exactly as served, so the size cap and any hash cover what the server sent.
        val request = Request.Builder().url(destination)
            .header("Accept", "*/*")
            .header("Accept-Encoding", "identity")
            .header("User-Agent", "Lumynoid")
            .build()
        return execute(request, { true }, "Download exceeds the size limit.", maxBytes = maxBytes)
    }

    override suspend fun getJson(url: String, braveKey: String?): WebResponse {
        val endpoint = url.substringBefore('?')
        val allowed = if (braveKey == null) {
            searxEndpointOrNull(endpoint) != null
        } else {
            endpoint == BRAVE_SEARCH_ENDPOINT && isSendableBraveKey(braveKey)
        }
        val destination = if (allowed) url.toHttpUrlOrNull()?.takeIf { it.fragment == null } else null
        if (destination == null) throw IOException("Invalid JSON search request.")
        val request = Request.Builder().url(destination).header("Accept", "application/json")
        if (braveKey != null) request.header("X-Subscription-Token", braveKey)
        return execute(request.build(), ::isJson, "JSON response exceeds 2 MiB.")
    }

    override suspend fun postKeyless(choice: WebSearchChoice, body: JsonObject): WebResponse {
        val request = Request.Builder().url(checkNotNull(choice.endpoint))
            .header("Accept", if (choice.usesMcp) "application/json, text/event-stream" else "application/json")
            .header("User-Agent", "Lumynoid")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
        when (choice) {
            WebSearchChoice.KEENABLE -> request.header("X-Keenable-Title", "Lumynoid")
            WebSearchChoice.TAVILY -> request.header("X-Tavily-Access-Mode", "keyless")
            else -> Unit
        }
        return execute(request.build(), ::isJson, "Search response exceeds 2 MiB.", readMcpStream = choice.usesMcp)
    }

    private suspend fun execute(
        request: Request,
        accepts: (String?) -> Boolean,
        oversizedMessage: String,
        readMcpStream: Boolean = false,
        maxBytes: Long = MAX_BODY_BYTES,
    ): WebResponse = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        val webResponse = it.toWebResponse(accepts, oversizedMessage, readMcpStream, maxBytes)
                        // The RPC reply is complete. Cancel before close can try to drain an open HTTP stream.
                        if (webResponse.mcpReply != null) call.cancel()
                        webResponse
                    }
                } catch (e: IOException) {
                    continuation.resumeWithException(e)
                    return
                }
                continuation.resume(result)
            }
        })
    }
}

internal fun publicWebClient(dns: Dns = PublicDns(Dns.SYSTEM)): OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .proxy(Proxy.NO_PROXY)
    .cookieJar(CookieJar.NO_COOKIES)
    .protocols(listOf(Protocol.HTTP_1_1))
    .callTimeout(30, TimeUnit.SECONDS)
    .dns(dns)
    .addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        // OkHttp can follow up a 503 with Retry-After: 0 even when connection retries are off.
        if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
    }
    .build()

private fun Response.toWebResponse(
    accepts: (String?) -> Boolean,
    oversizedMessage: String,
    readMcpStream: Boolean,
    maxBytes: Long,
): WebResponse {
    val location = header("Location")
    val contentType = header("Content-Type")
    val contentRange = header("Content-Range")
    val encodings = headers("Content-Encoding")
    if (code == 200 && readMcpStream && isEventStream(contentType)) {
        if (contentRange != null || encodings.hasUnsupportedEncoding()) invalidResponse()
        val reply = body.source().readMcpReply()
        return WebResponse(code, location, contentType, contentEncodings = encodings, mcpReply = reply)
    }
    val bytes = if (code in 200..299 && accepts(contentType)) {
        if (body.contentLength() > maxBytes) throw ResponseTooLargeException(oversizedMessage)
        val source = body.source()
        // OkHttp's transparent gzip decoder sits before this source, so the cap is on decoded bytes.
        if (source.request(maxBytes + 1)) throw ResponseTooLargeException(oversizedMessage)
        source.readByteArray(source.buffer.size)
    } else byteArrayOf()
    return WebResponse(code, location, contentType, bytes, contentRange, encodings, rateLimitRemaining = header("x-ratelimit-remaining"))
}

internal const val MAX_BODY_BYTES = 2L * 1024 * 1024
private val JSON_MEDIA_TYPE = "application/json".toMediaType()

private fun List<String>.hasUnsupportedEncoding(): Boolean = any { !it.equals("identity", ignoreCase = true) }

internal fun isHtml(contentType: String?): Boolean = when (contentType?.substringBefore(';')?.trim()?.lowercase()) {
    "text/html", "application/xhtml+xml" -> true
    else -> false
}

internal fun isJson(contentType: String?): Boolean =
    contentType?.substringBefore(';')?.trim().equals("application/json", ignoreCase = true)

internal fun isEventStream(contentType: String?): Boolean =
    contentType?.substringBefore(';')?.trim().equals("text/event-stream", ignoreCase = true)

/** Validate the original spelling, but never normalize it into a reusable task grant. */
internal fun webUri(url: String): URI? {
    val uri = try {
        URI(url)
    } catch (_: java.net.URISyntaxException) {
        return null
    }
    if (!uri.scheme.equals("https", true) && !uri.scheme.equals("http", true)) return null
    val host = uri.host ?: return null
    if (uri.rawUserInfo != null || (uri.port != -1 && uri.port !in 1..65535)) return null
    val literal = host.removeSurrounding("[", "]")
    val address = when {
        ':' in literal -> {
            if ('%' in literal) return null
            try {
                InetAddress.getByName(literal) // URI has already validated the IPv6 literal.
            } catch (_: UnknownHostException) {
                return null
            }
        }
        literal.all { it in '0'..'9' || it == '.' } -> {
            val parts = literal.split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for ((index, part) in parts.withIndex()) {
                val octet = part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
                if (part != octet.toString()) return null
                bytes[index] = octet.toByte()
            }
            InetAddress.getByAddress(bytes)
        }
        else -> null
    }
    if (address != null && !isPublicAddress(address)) return null
    return uri
}

/** The checked results are the exact addresses returned to the socket routing layer. */
internal class PublicDns(private val upstream: Dns) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = upstream.lookup(hostname)
        if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
            throw UnknownHostException("The host did not resolve exclusively to public addresses.")
        }
        return addresses
    }
}

internal fun isPublicAddress(address: InetAddress): Boolean {
    val bytes = address.address
    fun octet(index: Int) = bytes[index].toInt() and 0xff
    val a = octet(0)
    val b = octet(1)
    val c = octet(2)
    if (bytes.size == 4) {
        return when {
            a == 0 || a == 10 || a == 127 || a >= 224 -> false
            a == 100 && b in 64..127 -> false
            a == 169 && b == 254 -> false
            a == 172 && b in 16..31 -> false
            a == 192 && (b == 168 || (b == 0 && c in 0..2) || (b == 88 && c == 99)) -> false
            a == 198 && (b in 18..19 || (b == 51 && c == 100)) -> false
            a == 203 && b == 0 && c == 113 -> false
            else -> true
        }
    }
    // Global unicast only, excluding special-use, transition and documentation blocks.
    return a in 0x20..0x3f &&
        !(a == 0x20 && b == 1 && (c < 2 || (c == 0x0d && octet(3) == 0xb8))) &&
        !(a == 0x20 && b == 2) && !(a == 0x3f && b == 0xff && c < 0x10)
}
