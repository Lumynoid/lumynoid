package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.CatalogModel
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelListResult
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ToolChoice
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
import io.ktor.http.Headers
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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
    fun stream(
        baseUrl: String,
        model: String,
        apiKey: String,
        request: LlmRequest,
        onRateLimits: (suspend (List<RateLimitQuota>) -> Unit)? = null,
    ): Flow<LlmChunk>

    suspend fun models(baseUrl: String, apiKey: String): ModelListResult
}

/** The adapter for each [ProviderKind], sharing one HTTP client. */
class ProviderAdapters(client: HttpClient) {
    private val openAi = OpenAiCompatibleAdapter(client)
    private val anthropic = AnthropicAdapter(client)

    internal val openRouterQuota = OpenRouterQuotaClient(client)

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

/**
 * The reply may not call a tool (AD-26): the tool list stays in the request and only `tool_choice` says none. `tool_choice` is
 * sent only when the request lists tools, so it is never sent alone.
 */
internal val LlmRequest.forbidsCalls: Boolean get() = tools.isNotEmpty() && toolChoice == ToolChoice.NONE

/** At least one message carries an image: a refusal of the request may be a refusal of its images (AD-33). */
internal val LlmRequest.carriesImages: Boolean get() = messages.any { it.images.isNotEmpty() }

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
 *
 * A 400, 404, 413 or 422 body is read once and offered to [resend] first. When it returns true the request was rejected for a reason
 * the caller can fix by sending a different body: nothing is emitted, and this returns true so the caller sends it again as
 * the same attempt. Otherwise this returns false.
 */
internal suspend fun FlowCollector<LlmChunk>.streamPost(
    client: HttpClient,
    url: String,
    body: String,
    offersTools: Boolean,
    auth: HttpRequestBuilder.() -> Unit,
    kind: ProviderKind,
    onRateLimits: (suspend (List<RateLimitQuota>) -> Unit)?,
    resend: ((status: Int, body: String) -> Boolean)? = null,
    /** The request carries `tool_choice`; a 400 or 422 that names it is [LlmError.ToolChoiceUnsupported], not a verdict on the tools. */
    toolChoiceSent: Boolean = false,
    /** The request carries an image: a refusal that is not one of the others is then a refusal of images (AD-33). */
    imagesSent: Boolean = false,
    readStream: suspend FlowCollector<LlmChunk>.(HttpResponse) -> Unit,
): Boolean {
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
    var resendRequested = false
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
            if (onRateLimits != null) response.headers.rateLimits(kind)?.let { onRateLimits(it) }
            if (!response.status.isSuccess()) {
                val status = response.status.value
                val rejection = response.readRejectionBody(includeUnsupportedMedia = imagesSent)
                // An error of another status is read only for a request with images, which any error whose text names images may refuse.
                val elsewhere = if (imagesSent && status !in REJECTION_STATUSES && status !in AUTH_STATUSES) response.readBoundedBody() else null
                // A refusal for length wins over the other readings of the body, which only look for a word: the request is not
                // sent again in another form, and the tools and the provider are not blamed.
                val overflow = rejection?.takeIf { status in OVERFLOW_STATUSES }
                    ?.let { ContextOverflowClassifier.classify(status, it) }
                if (overflow == null && rejection != null && resend?.invoke(status, rejection) == true) {
                    resendRequested = true
                } else {
                    val refusedChoice = toolChoiceSent && rejection?.mentionsToolChoice() == true &&
                        (status == 400 || status == 422)
                    val error = when {
                        overflow != null -> overflow
                        refusedChoice -> LlmError.ToolChoiceUnsupported
                        offersTools && rejection?.isToolRejectionBody() == true -> LlmError.ToolsUnsupported
                        else -> (if (imagesSent) ImageRefusalClassifier.classify(status, rejection ?: elsewhere) else null)
                            ?: response.toLlmError()
                    }
                    guarded.emit(LlmChunk.Failed(error))
                }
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
    return resendRequested
}

/** The statuses whose bodies are read as a refusal. */
internal val REJECTION_STATUSES = setOf(400, 404, 413, 415, 422)

/** The statuses that are sign-in, quota and rate-limit errors, never read as another kind of refusal. */
internal val AUTH_STATUSES = setOf(401, 402, 403, 429)

/** The statuses providers refuse a request that is too long with. */
private val OVERFLOW_STATUSES = setOf(400, 413, 422)

private class RateLimitHeaders(val unit: RateLimitUnit, val remaining: String, val limit: String)

private val openAiRateLimitHeaders = arrayOf(
    RateLimitHeaders(RateLimitUnit.REQUESTS, "x-ratelimit-remaining-requests", "x-ratelimit-limit-requests"),
    RateLimitHeaders(RateLimitUnit.TOKENS, "x-ratelimit-remaining-tokens", "x-ratelimit-limit-tokens"),
)

private val anthropicRateLimitHeaders = arrayOf(
    RateLimitHeaders(RateLimitUnit.REQUESTS, "anthropic-ratelimit-requests-remaining", "anthropic-ratelimit-requests-limit"),
    RateLimitHeaders(RateLimitUnit.TOKENS, "anthropic-ratelimit-tokens-remaining", "anthropic-ratelimit-tokens-limit"),
    RateLimitHeaders(RateLimitUnit.INPUT_TOKENS, "anthropic-ratelimit-input-tokens-remaining", "anthropic-ratelimit-input-tokens-limit"),
    RateLimitHeaders(RateLimitUnit.OUTPUT_TOKENS, "anthropic-ratelimit-output-tokens-remaining", "anthropic-ratelimit-output-tokens-limit"),
)

private fun Headers.rateLimits(kind: ProviderKind): List<RateLimitQuota>? {
    val fields = when (kind) {
        ProviderKind.OPENAI_COMPATIBLE -> openAiRateLimitHeaders
        ProviderKind.ANTHROPIC -> anthropicRateLimitHeaders
    }
    var observations: ArrayList<RateLimitQuota>? = null
    for (field in fields) {
        val remaining = nonNegativeCount(field.remaining)
        val limit = nonNegativeCount(field.limit)
        if (remaining != null || limit != null) {
            val found = observations ?: ArrayList<RateLimitQuota>(fields.size).also { observations = it }
            found.add(RateLimitQuota(field.unit, remaining, limit))
        }
    }
    return observations
}

private fun Headers.nonNegativeCount(name: String): Long? =
    get(name)?.trim()?.toLongOrNull()?.takeIf { it >= 0 }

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
    /** Groq's name for the window. */
    @SerialName("context_window") val contextWindow: JsonElement? = null,
    /** Anthropic's name for the most input a model takes. */
    @SerialName("max_input_tokens") val maxInputTokens: JsonElement? = null,
    /** OpenRouter's description of what a model takes in and gives back. */
    val architecture: JsonElement? = null,
    /** Anthropic's description of what a model can do. */
    val capabilities: JsonElement? = null,
    /** Anthropic's name for the most output a reply may have. */
    @SerialName("max_tokens") val maxTokens: JsonElement? = null,
) {
    /**
     * Every endpoint's limit is read; tool support and what a model takes in only from OpenRouter, whose list says it, and image support
     * from Anthropic's capabilities.
     */
    fun toCatalogModel(readOpenRouterMetadata: Boolean, readAnthropicMetadata: Boolean): CatalogModel {
        val supportsTools = if (readOpenRouterMetadata) {
            (supportedParameters as? JsonArray)?.any { it.wireStringOrNull() == "tools" }
        } else {
            null
        }
        val contextLimit = sequenceOf(maxInputTokens, contextWindow, contextLength).firstNotNullOfOrNull { it.wholeTokenCount() }
        val supportsImages = when {
            readOpenRouterMetadata -> openRouterImages()
            readAnthropicMetadata -> anthropicImages()
            else -> null
        }
        // Only Anthropic's list says it: other lists use the name for other things, and only its adapter has to send a limit (AD-30).
        val maxOutputTokens = if (readAnthropicMetadata) maxTokens.wholeTokenCount() else null
        return CatalogModel(id, supportsTools, contextLimit, supportsImages, maxOutputTokens)
    }

    /** `architecture.input_modalities`: a model takes images when it lists "image". An absent or empty list says nothing. */
    private fun openRouterImages(): Boolean? {
        val modalities = ((architecture as? JsonObject)?.get("input_modalities") as? JsonArray)?.mapNotNull { it.wireStringOrNull() }
        return modalities?.takeIf { it.isNotEmpty() }?.any { it.equals("image", ignoreCase = true) }
    }

    /** `capabilities.image_input.supported`, or `capabilities.image_input` itself when it is a plain boolean. Only a clear answer counts. */
    private fun anthropicImages(): Boolean? {
        val input = (capabilities as? JsonObject)?.get("image_input")
        val flag = ((input as? JsonObject)?.get("supported") ?: input) as? JsonPrimitive
        return flag?.takeUnless { it.isString }?.booleanOrNull
    }

    /** A positive whole JSON number; a string, a fraction or anything else is no limit. */
    private fun JsonElement?.wholeTokenCount(): Int? =
        (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }
}

private class CatalogEntries(override val entries: List<CatalogModel>) : ModelListResult.Models

/**
 * `GET [url]` with the caller's auth headers. Any failure, an unreadable body or an empty list is
 * [ModelListResult.Unavailable] so the caller can fall back to typing the model.
 */
internal suspend fun HttpClient.listModelCatalog(
    url: String,
    readOpenRouterMetadata: Boolean = false,
    readAnthropicMetadata: Boolean = false,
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
        val entries = data.distinctBy { it.id }.map { it.toCatalogModel(readOpenRouterMetadata, readAnthropicMetadata) }
        if (entries.isEmpty()) ModelListResult.Unavailable(null) else CatalogEntries(entries)
    }
} catch (e: CancellationException) {
    throw e
} catch (e: IOException) {
    ModelListResult.Unavailable(LlmError.Network)
} catch (e: Exception) {
    ModelListResult.Unavailable(LlmError.Server)
}
