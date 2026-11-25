package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.LlmError
import io.ktor.client.HttpClient
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.io.readString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.net.URI

/** Last reported amounts, in USD. Null means that amount was not reported. */
data class OpenRouterCredits(val remaining: Double?, val limit: Double?)

enum class RateLimitUnit { REQUESTS, TOKENS, INPUT_TOKENS, OUTPUT_TOKENS }

data class RateLimitQuota(val unit: RateLimitUnit, val remaining: Long?, val limit: Long?)

data class ProviderQuota(
    val credits: OpenRouterCredits? = null,
    val rateLimits: List<RateLimitQuota> = emptyList(),
    /** A quota-check failure is shown in settings but is not a chat routing block. */
    val checkBlock: ProviderBlock? = null,
)

internal sealed interface QuotaCheck {
    class Reported(val credits: OpenRouterCredits?) : QuotaCheck
    class Failed(val error: LlmError) : QuotaCheck
}

internal fun isOpenRouterEndpoint(baseUrl: String): Boolean {
    val url = runCatching { URI(baseUrl) }.getOrNull() ?: return false
    return url.scheme.equals("https", ignoreCase = true) && url.host.equals("openrouter.ai", ignoreCase = true) &&
        (url.port == -1 || url.port == 443) && url.rawUserInfo == null && url.rawQuery == null &&
        url.rawFragment == null && url.rawPath?.trimEnd('/') == "/api/v1"
}

internal class OpenRouterQuotaClient(shared: HttpClient) {
    // A credential-bearing probe must stay on its approved endpoint, including on redirects.
    private val client by lazy {
        shared.config { followRedirects = false }.also { quotaClient ->
            shared.coroutineContext.job.invokeOnCompletion { quotaClient.close() }
        }
    }

    /** Null means no usable observation; preserve the last reported amounts. */
    suspend fun fetch(apiKey: String): QuotaCheck? = try {
        client.prepareGet("https://openrouter.ai/api/v1/key") {
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            accept(ContentType.Application.Json)
        }.execute { response ->
            if (!response.status.isSuccess()) return@execute QuotaCheck.Failed(response.toLlmError())
            val buffer = response.bodyAsChannel().readBuffer(MAX_QUOTA_BYTES + 1)
            if (buffer.size > MAX_QUOTA_BYTES) return@execute null
            val data = wireJson.decodeFromString<KeyInfo>(buffer.readString()).data
            val remaining = data.remaining.usdOrNull()
            val limit = data.limit.usdOrNull()
            QuotaCheck.Reported(if (remaining == null && limit == null) null else OpenRouterCredits(remaining, limit))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val MAX_QUOTA_BYTES = 65_536L
    }
}

@Serializable
private class KeyInfo(val data: KeyQuota)

@Serializable
private class KeyQuota(
    @SerialName("limit_remaining") val remaining: JsonElement? = null,
    val limit: JsonElement? = null,
)

private fun JsonElement?.usdOrNull(): Double? = (this as? JsonPrimitive)
    ?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() && it >= 0.0 }
