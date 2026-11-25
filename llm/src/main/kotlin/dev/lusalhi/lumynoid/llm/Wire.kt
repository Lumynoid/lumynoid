package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.CatalogModel
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ProviderKind
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.IOException
import java.security.MessageDigest
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Base64
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** One wire format (AD-11): how to stream an answer and how to list models. Failures are typed, never thrown. */
interface WireAdapter {
    fun stream(baseUrl: String, model: String, apiKey: String, request: LlmRequest): Flow<LlmChunk>

    suspend fun models(baseUrl: String, apiKey: String): ModelListResult
}

/** The adapter for each [ProviderKind], sharing one HTTP client. */
class ProviderAdapters(client: HttpClient) {
    private val openAi = OpenAiCompatibleAdapter(client)
    private val anthropic = AnthropicAdapter(client)

    fun forKind(kind: ProviderKind): WireAdapter = when (kind) {
        ProviderKind.OPENAI_COMPATIBLE -> openAi
        ProviderKind.ANTHROPIC -> anthropic
    }
}

internal val wireJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

/** A JSON string literal; numbers, booleans, null, arrays and objects are not coerced. */
internal fun JsonElement?.wireStringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** HTTP statuses both wire formats report the same way. */
internal fun HttpResponse.toLlmError(): LlmError = when (status) {
    HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden -> LlmError.AuthFailed
    HttpStatusCode.PaymentRequired -> LlmError.QuotaExhausted
    HttpStatusCode.TooManyRequests ->
        LlmError.RateLimited(retryAfterMillis(headers[HttpHeaders.RetryAfter], System.currentTimeMillis()))
    else -> LlmError.Server
}

private val imfFixdate = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
    .withResolverStyle(ResolverStyle.STRICT)
    .withZone(ZoneOffset.UTC)
private val rfc850Date = Regex("[A-Za-z]+, [0-9]{2}-[A-Za-z]{3}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} GMT")
private val asctimeDate = Regex("[A-Za-z]{3} [A-Za-z]{3} (?:[0-9]{2}| [0-9]) [0-9]{2}:[0-9]{2}:[0-9]{2} [0-9]{4}")

internal fun retryAfterMillis(value: String?, nowMillis: Long): Long? {
    val field = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (field.all { it in '0'..'9' }) {
        val seconds = field.toLongOrNull() ?: return Long.MAX_VALUE
        return if (seconds > Long.MAX_VALUE / 1000) Long.MAX_VALUE else seconds * 1000
    }
    val until = try {
        Instant.from(imfFixdate.parse(field)).toEpochMilli()
    } catch (_: DateTimeParseException) {
        obsoleteHttpDateMillis(field, nowMillis)
    } ?: return null
    return (until - nowMillis).coerceAtLeast(0)
}

/** HTTP recipients also accept the older RFC 850 and asctime date spellings. */
private fun obsoleteHttpDateMillis(field: String, nowMillis: Long): Long? {
    val rfc850 = rfc850Date.matches(field)
    val pattern = when {
        rfc850 -> "EEEE, dd-MMM-yy HH:mm:ss 'GMT'"
        asctimeDate.matches(field) -> "EEE MMM d HH:mm:ss yyyy"
        else -> return null
    }
    val utc = TimeZone.getTimeZone("GMT")
    val parser = SimpleDateFormat(pattern, Locale.US).apply {
        timeZone = utc
        isLenient = false
        if (rfc850) {
            // Interpret a two-digit year appearing more than 50 years in the future as a past year.
            set2DigitYearStart(Calendar.getInstance(utc, Locale.US).apply {
                timeInMillis = nowMillis
                add(Calendar.YEAR, -50)
            }.time)
        }
    }
    val at = ParsePosition(0)
    return parser.parse(field, at)?.takeIf { at.index == field.length }?.time
}

/** `[baseUrl]` without a trailing slash, followed by [path]. */
internal fun joinUrl(baseUrl: String, path: String): String = baseUrl.trimEnd('/') + path

/** A short, provider-safe ID derived from the runner's durable ID. */
internal fun toolCallWireId(prefix: String, localId: String): String {
    val hash = MessageDigest.getInstance("SHA-256").digest(localId.encodeToByteArray())
    val suffix = Base64.getUrlEncoder().withoutPadding().encodeToString(hash).take(32)
    return prefix + suffix
}

/**
 * POSTs the JSON [body] to [url] and hands a successful response to [readStream]. A failed status, an IO
 * error or any other exception (a decode error inside [readStream] included) becomes a typed
 * [LlmChunk.Failed]. Cancellation and an exception thrown by the downstream collector propagate unchanged.
 * Call it inside the adapter's `flow`.
 */
internal suspend fun FlowCollector<LlmChunk>.streamPost(
    client: HttpClient,
    url: String,
    body: String,
    offersTools: Boolean,
    auth: HttpRequestBuilder.() -> Unit,
    readStream: suspend FlowCollector<LlmChunk>.(HttpResponse) -> Unit,
) {
    // An exception thrown by the downstream collector must pass through untouched: emitting again after it would break
    // Flow's exception transparency and hide the real error.
    var downstream: Throwable? = null
    val guarded = FlowCollector<LlmChunk> { chunk ->
        try {
            emit(chunk)
        } catch (t: Throwable) {
            downstream = t
            throw t
        }
    }
    try {
        client.preparePost(url) {
            auth()
            accept(ContentType.Text.EventStream)
            val json = body.encodeToByteArray()
            // OkHttp treats Ktor's channel body as one-shot: no automatic replay of this paid POST.
            setBody(object : OutgoingContent.ReadChannelContent() {
                override val contentType = ContentType.Application.Json
                override val contentLength = json.size.toLong()
                override fun readFrom() = ByteReadChannel(json)
            })
        }.execute { response ->
            if (!response.status.isSuccess()) {
                val error = if (offersTools && response.isToolRejection()) LlmError.ToolsUnsupported else response.toLlmError()
                guarded.emit(LlmChunk.Failed(error))
            } else {
                guarded.readStream(response)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e === downstream) throw e
        emit(LlmChunk.Failed(if (e is IOException) LlmError.Network else LlmError.Server))
    }
}

/**
 * Reads the server-sent `data:` payloads of [response] one by one, skipping `event:` names, blank
 * separators and comments. [onData] returns false to stop reading.
 */
internal suspend inline fun HttpResponse.readDataLines(onData: (String) -> Boolean) {
    val channel: ByteReadChannel = bodyAsChannel()
    while (true) {
        val line = channel.readLine() ?: break
        if (!line.startsWith("data:")) continue
        if (!onData(line.removePrefix("data:").trim())) break
    }
}

@Serializable
private class ModelList(val data: List<ModelEntry> = emptyList())

@Serializable
private class ModelEntry(
    val id: String,
    @SerialName("supported_parameters") val supportedParameters: JsonElement? = null,
    @SerialName("context_length") val contextLength: JsonElement? = null,
) {
    fun toCatalogModel(readOpenRouterMetadata: Boolean): CatalogModel {
        if (!readOpenRouterMetadata) return CatalogModel(id)
        val supportsTools = (supportedParameters as? JsonArray)?.any { it.wireStringOrNull() == "tools" }
        val contextLimit = (contextLength as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }
        return CatalogModel(id, supportsTools, contextLimit)
    }
}

private class CatalogEntries(override val entries: List<CatalogModel>) : ModelListResult.Models

/**
 * `GET [url]` with the caller's auth headers. Any failure, an unreadable body or an empty list is
 * [ModelListResult.Unavailable] so the caller can fall back to typing the model.
 */
internal suspend fun HttpClient.listModelCatalog(
    url: String,
    readOpenRouterMetadata: Boolean = false,
    auth: HttpRequestBuilder.() -> Unit,
): ModelListResult = try {
    val response = get(url) {
        auth()
        accept(ContentType.Application.Json)
    }
    if (!response.status.isSuccess()) {
        ModelListResult.Unavailable(response.toLlmError())
    } else {
        val data = wireJson.decodeFromString(ModelList.serializer(), response.bodyAsText()).data
        val entries = data.distinctBy { it.id }.map { it.toCatalogModel(readOpenRouterMetadata) }
        if (entries.isEmpty()) ModelListResult.Unavailable(null) else CatalogEntries(entries)
    }
} catch (e: CancellationException) {
    throw e
} catch (e: IOException) {
    ModelListResult.Unavailable(LlmError.Network)
} catch (e: Exception) {
    ModelListResult.Unavailable(LlmError.Server)
}
