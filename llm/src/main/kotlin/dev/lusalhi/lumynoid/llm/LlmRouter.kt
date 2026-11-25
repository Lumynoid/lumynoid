package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.ProviderConfigStore
import dev.lusalhi.lumynoid.core.ProviderSwitch
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.SecretPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

data class ProviderBlock(
    val reason: ProviderSwitchReason,
    /** Null means blocked until the configuration changes or the process restarts. */
    val retryAtElapsedMillis: Long? = null,
)

/** Cooldown entries carry their deadline; the router removes expired entries when next considering them. */
data class RouterState(val blocks: Map<String, ProviderBlock> = emptyMap())

/** Each reply starts at the active choice, with explicitly enabled backups available in saved order. */
class LlmRouter(
    private val adapters: ProviderAdapters,
    private val configs: ProviderConfigStore,
    private val secrets: SecretPort,
    private val elapsedMillis: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) : LlmPort {

    private class Candidate(val provider: ProviderConfig, val modelId: String, val generation: Any)
    private class Route(val candidates: List<Candidate>, val primaryEligibility: Eligibility)

    private sealed interface Eligibility {
        class Ready(val key: String) : Eligibility
        class Blocked(val reason: ProviderSwitchReason) : Eligibility
    }

    // Admin writes and candidate preparation share this lock. Never hold it across HTTP or Flow emission.
    internal val configurationLock = Mutex()
    private val generations = mutableMapOf<String, Any>()
    private val mutableState = MutableStateFlow(RouterState())
    val state: StateFlow<RouterState> = mutableState.asStateFlow()

    /** Called under [configurationLock]. Attempts already in flight can no longer mark this provider. */
    internal fun invalidate(providerId: String) {
        generations.remove(providerId)
        clearBlock(providerId)
    }

    override fun stream(request: LlmRequest): Flow<LlmChunk> = flow {
        val route = configurationLock.withLock { route() }
        if (route == null) {
            emit(LlmChunk.Failed(LlmError.RouteExhausted))
            return@flow
        }

        val primary = route.candidates.first()
        var primaryReason: ProviderSwitchReason? = null
        var attempts = 0
        for (candidate in route.candidates) {
            val provider = candidate.provider
            val eligibility = if (candidate === primary) route.primaryEligibility else configurationLock.withLock {
                // A backup disabled or changed while an earlier response streamed waits for the next reply.
                if (generations[provider.id] === candidate.generation) eligibility(provider) else null
            }
            val ready = when (eligibility) {
                null -> continue
                is Eligibility.Blocked -> {
                    if (candidate === primary) primaryReason = eligibility.reason
                    continue
                }
                is Eligibility.Ready -> eligibility
            }
            if (attempts >= request.maxAttempts) {
                emit(LlmChunk.Failed(LlmError.BudgetExhausted))
                return@flow
            }
            attempts++
            var announceAttempt = true

            var sawDelta = false
            var retryBlock: ProviderBlock? = null
            adapters.forKind(provider.kind).stream(provider.baseUrl, candidate.modelId, ready.key, request).collect { chunk ->
                if (announceAttempt) {
                    announceAttempt = false
                    val switch = if (candidate === primary) null else
                        ProviderSwitch(primary.provider.activityName(), provider.activityName(), checkNotNull(primaryReason))
                    emit(LlmChunk.Routed(provider.id, candidate.modelId, switch))
                }
                when (chunk) {
                    is LlmChunk.TextDelta, is LlmChunk.ToolCallDelta -> {
                        sawDelta = true
                        emit(chunk)
                    }
                    is LlmChunk.Failed -> {
                        if (!sawDelta) retryBlock = chunk.error.toBlock()
                        if (retryBlock == null) emit(chunk)
                    }
                    else -> emit(chunk)
                }
            }
            val block = retryBlock ?: return@flow
            configurationLock.withLock {
                if (generations[provider.id] === candidate.generation) setBlock(provider.id, block)
            }
            if (candidate === primary) primaryReason = block.reason
        }
        emit(LlmChunk.Failed(LlmError.RouteExhausted))
    }

    private suspend fun route(): Route? {
        val active = configs.active() ?: return null
        val providers = configs.providers()
        val primary = providers.firstOrNull { it.id == active.providerId } ?: return null
        val candidates = buildList {
            add(candidate(primary, active.modelId))
            providers.orderedBackups().forEach { provider ->
                if (provider.id != primary.id) add(candidate(provider, checkNotNull(provider.backupModelId)))
            }
        }
        return Route(candidates, eligibility(primary))
    }

    private fun candidate(provider: ProviderConfig, modelId: String) =
        Candidate(provider, modelId, generations.getOrPut(provider.id, ::Any))

    private suspend fun eligibility(provider: ProviderConfig): Eligibility {
        mutableState.value.blocks[provider.id]?.let { block ->
            val retryAt = block.retryAtElapsedMillis
            if (retryAt == null || elapsedMillis() < retryAt) return Eligibility.Blocked(block.reason)
            clearBlock(provider.id)
        }
        val key = secrets.get(provider.apiKey)
        if (!key.isNullOrBlank()) return Eligibility.Ready(key)
        val reason = ProviderSwitchReason.AUTH_FAILED
        setBlock(provider.id, ProviderBlock(reason))
        return Eligibility.Blocked(reason)
    }

    private fun setBlock(providerId: String, block: ProviderBlock) {
        mutableState.value = RouterState(mutableState.value.blocks + (providerId to block))
    }

    private fun clearBlock(providerId: String) {
        val blocks = mutableState.value.blocks
        if (providerId in blocks) mutableState.value = RouterState(blocks - providerId)
    }

    private fun LlmError.toBlock(): ProviderBlock? = when (this) {
        is LlmError.RateLimited -> {
            val delay = (retryAfterMillis ?: DEFAULT_COOLDOWN_MILLIS).coerceAtLeast(0)
            ProviderBlock(ProviderSwitchReason.RATE_LIMITED, elapsedMillis().coerceAtMost(Long.MAX_VALUE - delay) + delay)
        }
        LlmError.QuotaExhausted -> ProviderBlock(ProviderSwitchReason.QUOTA_EXHAUSTED)
        LlmError.AuthFailed -> ProviderBlock(ProviderSwitchReason.AUTH_FAILED)
        else -> null
    }

    private companion object {
        const val DEFAULT_COOLDOWN_MILLIS = 60_000L
    }
}

/** Older versions used the raw endpoint authority as the default name, including any userinfo. */
private fun ProviderConfig.activityName(): String =
    if (name == baseUrl.legacyProviderName()) providerReference(id) else name

internal fun String.legacyProviderName(): String = substringAfter("://").substringBefore('/')

internal fun providerReference(id: String): String = "Provider ${toolCallWireId("", id).take(12)}"

internal fun List<ProviderConfig>.orderedBackups(): List<ProviderConfig> =
    filterTo(ArrayList()) { it.backupRank != null && it.backupModelId != null }.apply { sortBy { it.backupRank } }
