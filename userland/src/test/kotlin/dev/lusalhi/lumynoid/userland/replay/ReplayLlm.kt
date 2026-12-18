package dev.lusalhi.lumynoid.userland.replay

import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.ContextRequest
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.ProviderConfigStore
import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.SecretRef
import dev.lusalhi.lumynoid.core.TaskEvent
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/** What a task cost, as the tool counted it from [LlmChunk.Routed] and [LlmChunk.Usage]; a count nobody sent is null, never 0. */
internal data class UsageTotals(
    /** Provider requests: every `Routed`, so a resend after a refusal counts too. */
    val calls: Int,
    val inputTokens: Int?,
    /** Requests that reported no input count; the total above then covers the others only. */
    val inputMissing: Int,
    val outputTokens: Int?,
    val outputMissing: Int,
    /** Null at a commit that does not report it, or when no request did. */
    val cacheReadTokens: Int?,
)

/** Counts calls and tokens of one task. Within one request the last usage chunk wins; requests are then added up. */
internal class UsageCounter {
    private class Request {
        var input: Int? = null
        var output: Int? = null
        var cacheRead: Int? = null
    }

    private val requests = ArrayList<Request>()

    @Synchronized
    fun see(chunk: LlmChunk) {
        when (chunk) {
            is LlmChunk.Routed -> requests += Request()
            is LlmChunk.Usage -> {
                val request = requests.lastOrNull() ?: Request().also { requests += it }
                // Usage fields were Int at the oldest commit and are Int? now: read as Int? at all of them.
                // At 9e8e85e a count the provider left out arrives as 0 (the field was not nullable), indistinguishable from a
                // reported 0. A request has input, so 0 means not sent; a reply with no output at all is not worth a wrong
                // total, so 0 output counts as not sent too. Later commits send null, and the same rule keeps the commits alike.
                val prompt: Int? = chunk.promptTokens
                val completion: Int? = chunk.completionTokens
                request.input = prompt?.takeIf { it > 0 }
                request.output = completion?.takeIf { it > 0 }
                request.cacheRead = cacheRead(chunk)
            }
            else -> Unit
        }
    }

    @Synchronized
    fun totals(): UsageTotals {
        val input = requests.mapNotNull { it.input }
        val output = requests.mapNotNull { it.output }
        val cached = requests.mapNotNull { it.cacheRead }
        return UsageTotals(
            calls = requests.size,
            inputTokens = if (input.isEmpty()) null else input.sum(),
            inputMissing = requests.size - input.size,
            outputTokens = if (output.isEmpty()) null else output.sum(),
            outputMissing = requests.size - output.size,
            cacheReadTokens = if (cached.isEmpty()) null else cached.sum(),
        )
    }

    // cacheReadTokens does not exist at 9e8e85e, so it is read by name.
    private fun cacheRead(chunk: LlmChunk.Usage): Int? = try {
        chunk.javaClass.getMethod("getCacheReadTokens").invoke(chunk) as? Int
    } catch (_: ReflectiveOperationException) {
        null
    }
}

/**
 * The router's port with every chunk shown to a [UsageCounter]. Both stream overloads are wrapped: the runner uses the context one.
 * Everything else is the router's own, so the port can grow a member and this still builds on an older commit that lacks it.
 */
internal class CountingLlm(private val inner: LlmPort, private val counter: UsageCounter) : LlmPort by inner {
    override fun stream(request: LlmRequest): Flow<LlmChunk> = inner.stream(request).onEach(counter::see)

    override fun stream(request: ContextRequest): Flow<LlmChunk> = inner.stream(request).onEach(counter::see)
}

/**
 * Asks every OpenAI-style streaming request for usage, because 9e8e85e does not. A body that already has `stream_options` is
 * left as it is. A host that refuses the option (a 4xx that names it) is asked again without it, and never gets it again, so a
 * commit's own fallback is not undone. Anthropic bodies are not touched: they always report usage.
 */
internal class UsageOptionInterceptor : Interceptor {
    private val refusing = ConcurrentHashMap.newKeySet<String>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val body = request.body
        val host = request.url.host + ":" + request.url.port
        if (request.method != "POST" || body == null || host in refusing || !request.url.encodedPath.endsWith("/chat/completions")) {
            return chain.proceed(request)
        }
        val text = Buffer().also { body.writeTo(it) }.readUtf8()
        val original = request.newBuilder().post(text.toRequestBody(body.contentType())).build()
        val json = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        }
        if (json == null || json["stream"] != JsonPrimitive(true) || json.containsKey("stream_options")) return chain.proceed(original)
        val withUsage = JsonObject(json + ("stream_options" to buildJsonObject { put("include_usage", true) }))
        val response = chain.proceed(original.newBuilder().post(withUsage.toString().toRequestBody(body.contentType() ?: JSON)).build())
        if (response.code !in 400..499) return response
        val refusal = response.peekBody(8 * 1024).string()
        if (!refusal.contains("stream_options", ignoreCase = true) && !refusal.contains("include_usage", ignoreCase = true)) return response
        refusing += host
        response.close()
        return chain.proceed(original)
    }

    private companion object {
        val JSON = "application/json".toMediaTypeOrNull()
    }
}

/** The client the app uses (same timeouts), plus the usage option. */
internal fun replayHttpClient(): HttpClient = HttpClient(OkHttp) {
    engine { addInterceptor(UsageOptionInterceptor()) }
    install(HttpTimeout) {
        connectTimeoutMillis = 15_000
        socketTimeoutMillis = 60_000
    }
}

internal class ReplaySecrets : SecretPort {
    private val values = ConcurrentHashMap<String, String>()
    override suspend fun put(ref: SecretRef, secret: String) {
        values[ref.value] = secret
    }

    override suspend fun get(ref: SecretRef): String? = values[ref.value]

    override suspend fun delete(ref: SecretRef) {
        values.remove(ref.value)
    }
}

/**
 * The provider store of one run: the one provider, its one model, no backups. Every write is ignored, so nothing a refusal
 * teaches one task reaches the next. A proxy by method name, because the interface gained methods after 9e8e85e.
 */
internal fun replayProviderStore(config: ProviderConfig, model: ModelProfile): ProviderConfigStore =
    Proxy.newProxyInstance(ProviderConfigStore::class.java.classLoader, arrayOf(ProviderConfigStore::class.java)) { proxy, method, args ->
        when (method.name) {
            "providers" -> listOf(config)
            "provider" -> config.takeIf { it.id == args[0] }
            "models" -> if (args[0] == config.id) listOf(model) else emptyList()
            "model" -> model.takeIf { args[0] == config.id && args[1] == model.modelId }
            "active" -> ActiveModel(config.id, model.modelId)
            "toString" -> "ReplayProviderStore(${config.id})"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args[0]
            else -> Unit
        }
    } as ProviderConfigStore

/** The event log of one task attempt, in memory. A proxy by method name: `createTask` gained parameters after 9e8e85e. */
internal class ReplayEvents {
    private val log = ArrayList<TaskEvent>()
    private val changes = MutableStateFlow<List<TaskEvent>>(emptyList())

    @Synchronized
    fun events(): List<TaskEvent> = log.toList()

    @Synchronized
    fun add(event: TaskEvent) {
        log += event
        changes.value = log.toList()
    }

    val repository: EventRepository = Proxy.newProxyInstance(
        EventRepository::class.java.classLoader, arrayOf(EventRepository::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "createTask" -> true
            "append" -> add(args[1] as TaskEvent)
            "observe" -> changes
            "history" -> events()
            "unfinishedTasks" -> emptyList<Any>()
            "toString" -> "ReplayEvents"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args[0]
            else -> Unit
        }
    } as EventRepository

    /** True when the log holds an event whose class has [name] (for events that exist at some commits only). */
    fun has(name: String): Boolean = events().any { it.javaClass.simpleName == name }
}
