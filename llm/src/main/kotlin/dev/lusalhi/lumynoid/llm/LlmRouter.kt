package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ContextAssembler
import dev.lusalhi.lumynoid.core.ContextRequest
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.ProviderConfigStore
import dev.lusalhi.lumynoid.core.ProviderSwitch
import dev.lusalhi.lumynoid.core.ProviderSwitchReason
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.ToolChoice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.TimeUnit

data class ProviderBlock(
    val reason: ProviderSwitchReason,
    /** Null means blocked until the configuration changes or the process restarts. */
    val retryAtElapsedMillis: Long? = null,
)

data class RouterState(
    val blocks: Map<String, ProviderBlock> = emptyMap(),
    val quota: Map<String, ProviderQuota> = emptyMap(),
) {
    /** An expired cooldown does not need a new chat request to disappear from settings. */
    fun activeBlock(providerId: String, nowElapsedMillis: Long): ProviderBlock? =
        blocks[providerId]?.takeIf { it.isActiveAt(nowElapsedMillis) }
            ?: quota[providerId]?.checkBlock?.takeIf { it.isActiveAt(nowElapsedMillis) }

    private fun ProviderBlock.isActiveAt(now: Long): Boolean =
        retryAtElapsedMillis == null || now < retryAtElapsedMillis
}

/** Each reply starts at the active choice, with explicitly enabled backups available in saved order. */
class LlmRouter(
    private val adapters: ProviderAdapters,
    private val configs: ProviderConfigStore,
    private val secrets: SecretPort,
    private val elapsedMillis: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) : LlmPort {

    private class Candidate(
        val provider: ProviderConfig,
        val modelId: String,
        val generation: Any,
        val connectionRevision: Any?,
    )

    private sealed interface Eligibility {
        class Ready(val key: String) : Eligibility
        class Blocked(val reason: ProviderSwitchReason) : Eligibility
    }

    // Admin writes and candidate preparation share this lock. Never hold it across HTTP or Flow emission.
    internal val configurationLock = Mutex()
    private val generations = mutableMapOf<String, Any>()
    private val connectionRevisions = mutableMapOf<String, Any>()
    private val mutableState = MutableStateFlow(RouterState())
    val state: StateFlow<RouterState> = mutableState.asStateFlow()

    /** Called under [configurationLock]. Revokes the route and its in-flight provider-wide blocks. */
    internal fun invalidate(providerId: String) {
        generations.remove(providerId)
        clearBlock(providerId)
    }

    internal fun connectionRevision(providerId: String?): Any? =
        if (providerId == null) null else connectionRevisions[providerId]

    /** Called under [configurationLock] only after a connection changes, not for selection or name edits. */
    internal fun invalidateConnection(providerId: String) {
        connectionRevisions[providerId] = Any()
        generations.remove(providerId)
        val current = mutableState.value
        if (providerId in current.blocks || providerId in current.quota) {
            mutableState.value = current.copy(blocks = current.blocks - providerId, quota = current.quota - providerId)
        }
    }

    /** Called by ProviderAdmin under [configurationLock] after verifying the connection revision. */
    internal fun recordQuotaCheck(providerId: String, result: QuotaCheck) {
        when (result) {
            is QuotaCheck.Reported -> updateQuota(providerId) { it.copy(credits = result.credits, checkBlock = null) }
            is QuotaCheck.Failed -> result.error.toBlock()?.let { block ->
                updateQuota(providerId) { it.copy(checkBlock = block) }
            }
        }
    }

    private suspend fun recordRateLimits(candidate: Candidate, limits: List<RateLimitQuota>) {
        val providerId = candidate.provider.id
        configurationLock.withLock {
            if (connectionRevision(providerId) === candidate.connectionRevision) {
                updateQuota(providerId) { it.copy(rateLimits = limits) }
            }
        }
    }

    private inline fun updateQuota(providerId: String, change: (ProviderQuota) -> ProviderQuota) {
        val current = mutableState.value
        val old = current.quota[providerId] ?: EMPTY_QUOTA
        val updated = change(old)
        if (updated != old) {
            val quota = if (updated == EMPTY_QUOTA) current.quota - providerId else current.quota + (providerId to updated)
            mutableState.value = current.copy(quota = quota)
        }
    }

    /** How a reply's request is sent: as asked, for a model without tools, or after a provider refused `tool_choice` (AD-26). */
    private enum class Form { NORMAL, TEXT_ONLY, CHOICE_REFUSED }

    override fun stream(request: LlmRequest): Flow<LlmChunk> =
        streamRoute(
            request.tools.isNotEmpty(), request.toolChoice == ToolChoice.NONE, request.maxAttempts, budgeted = false,
        ) { _, form ->
            when (form) {
                Form.NORMAL -> request
                Form.TEXT_ONLY -> request.asTranscript(requireCompleteText = true)
                Form.CHOICE_REFUSED -> request.asTranscript(requireCompleteText = request.requireCompleteText)
            }
        }

    override fun stream(request: ContextRequest): Flow<LlmChunk> =
        streamRoute(
            request.tools.isNotEmpty(), request.toolChoice == ToolChoice.NONE, request.maxAttempts, budgeted = true,
        ) { contextLimit, form ->
            val input = when (form) {
                Form.NORMAL -> request
                Form.TEXT_ONLY -> request.copy(tools = emptyList(), requireCompleteText = true, toolChoice = ToolChoice.AUTO)
                Form.CHOICE_REFUSED -> request.copy(tools = emptyList(), toolChoice = ToolChoice.AUTO)
            }
            input.fit(contextLimit, transcript = if (form == Form.NORMAL) null else LlmMessage::asToolTranscript)
        }

    private fun streamRoute(
        requestOffersTools: Boolean,
        requestForbidsCalls: Boolean,
        maxAttempts: Int,
        budgeted: Boolean,
        fit: (Int, Form) -> LlmRequest?,
    ): Flow<LlmChunk> = flow {
        val selection = configurationLock.withLock {
            val candidates = routeCandidates() ?: return@withLock null
            val contextLimit = if (budgeted) candidates.minOf { candidate ->
                configs.model(candidate.provider.id, candidate.modelId)?.contextLimit?.takeIf { it > 0 }
                    ?: ContextAssembler.DEFAULT_CONTEXT_LIMIT
            } else ContextAssembler.DEFAULT_CONTEXT_LIMIT
            Route(candidates, contextLimit)
        }
        if (selection == null) {
            emit(LlmChunk.Failed(LlmError.RouteExhausted))
            return@flow
        }
        val (candidates, contextLimit) = selection

        val primary = candidates.first()
        var sentRequest: LlmRequest? = null
        var textOnlyFallback = false
        var attempts = 0
        while (true) {
            val offersTools = !textOnlyFallback && requestOffersTools
            var primaryReason: ProviderSwitchReason? = null
            var sawUnsupported = false
            var sawPotentialSupport = false
            for (candidate in candidates) {
                val provider = candidate.provider
                val eligibility = configurationLock.withLock { eligibility(candidate, offersTools) }
                val ready = when (eligibility) {
                    null -> continue
                    is Eligibility.Blocked -> {
                        if (candidate === primary) primaryReason = eligibility.reason
                        if (eligibility.reason == ProviderSwitchReason.TOOLS_UNSUPPORTED) sawUnsupported = true
                        else sawPotentialSupport = true
                        continue
                    }
                    is Eligibility.Ready -> eligibility
                }
                var form = if (textOnlyFallback) Form.TEXT_ONLY else Form.NORMAL
                var retryReason: ProviderSwitchReason? = null
                // The same model gets the transcript form straight after a provider refused `tool_choice`, as its next attempt.
                while (true) {
                    if (attempts >= maxAttempts) {
                        emit(LlmChunk.Failed(LlmError.BudgetExhausted))
                        return@flow
                    }
                    val fitted = (
                        if (form == Form.CHOICE_REFUSED) {
                            fit(contextLimit, form)
                        } else {
                            sentRequest ?: fit(contextLimit, form)?.also { sentRequest = it }
                        }
                    ) ?: run {
                        emit(LlmChunk.Failed(LlmError.ContextLimitExceeded))
                        return@flow
                    }
                    attempts++
                    // The attempt is announced before its request goes out, so a cancel while waiting for the first byte still
                    // leaves the runner knowing a request was made.
                    emit(
                        LlmChunk.Routed(
                            provider.id, candidate.modelId,
                            primaryReason?.let { ProviderSwitch(primary.provider.activityName(), provider.activityName(), it) },
                            textOnlyFallback,
                        ),
                    )
                    var sawDelta = false
                    var choiceRefused = false
                    retryReason = null
                    val choiceSent = requestForbidsCalls && form == Form.NORMAL
                    val toolsSent = offersTools && form != Form.CHOICE_REFUSED
                    adapters.forKind(provider.kind)
                        .stream(provider.baseUrl, candidate.modelId, ready.key, fitted) { limits ->
                            recordRateLimits(candidate, limits)
                        }.collect { chunk ->
                            when (chunk) {
                                is LlmChunk.TextDelta, is LlmChunk.ToolCallDelta -> {
                                    sawDelta = true
                                    emit(chunk)
                                }
                                is LlmChunk.Failed -> {
                                    // Not a verdict on the model's tools or the provider: only the request form changes.
                                    if (choiceSent && !sawDelta && chunk.error == LlmError.ToolChoiceUnsupported) {
                                        choiceRefused = true
                                    } else {
                                        retryReason = handleFailure(candidate, chunk.error, toolsSent, sawDelta)
                                        if (retryReason == null) emit(chunk)
                                    }
                                }
                                else -> emit(chunk)
                            }
                        }
                    if (!choiceRefused) break
                    form = Form.CHOICE_REFUSED
                }
                val reason = retryReason ?: return@flow
                if (candidate === primary) primaryReason = reason
                if (reason == ProviderSwitchReason.TOOLS_UNSUPPORTED) sawUnsupported = true
                else sawPotentialSupport = true
            }
            if (!offersTools || !sawUnsupported || sawPotentialSupport) {
                emit(LlmChunk.Failed(LlmError.RouteExhausted))
                return@flow
            }
            textOnlyFallback = true
            sentRequest = null
        }
    }

    private data class Route(val candidates: List<Candidate>, val contextLimit: Int)

    private suspend fun routeCandidates(): List<Candidate>? {
        val active = configs.active() ?: return null
        val providers = configs.providers()
        val primary = providers.firstOrNull { it.id == active.providerId } ?: return null
        return buildList {
            add(candidate(primary, active.modelId))
            providers.orderedBackups().forEach { provider ->
                if (provider.id != primary.id) add(candidate(provider, checkNotNull(provider.backupModelId)))
            }
        }
    }

    private fun candidate(provider: ProviderConfig, modelId: String) =
        Candidate(provider, modelId, generations.getOrPut(provider.id, ::Any), connectionRevision(provider.id))

    private suspend fun eligibility(candidate: Candidate, offersTools: Boolean): Eligibility? {
        val provider = candidate.provider
        // A backup disabled or changed while an earlier response streamed waits for the next reply.
        if (generations[provider.id] !== candidate.generation) return null
        if (offersTools && configs.model(provider.id, candidate.modelId)?.supportsTools == false) {
            return Eligibility.Blocked(ProviderSwitchReason.TOOLS_UNSUPPORTED)
        }
        return eligibility(provider)
    }

    private suspend fun handleFailure(
        candidate: Candidate,
        error: LlmError,
        offersTools: Boolean,
        sawDelta: Boolean,
    ): ProviderSwitchReason? {
        val providerId = candidate.provider.id
        if (offersTools && error == LlmError.ToolsUnsupported) {
            configurationLock.withLock {
                if (connectionRevision(providerId) === candidate.connectionRevision) {
                    configs.rejectTools(providerId, candidate.modelId)
                }
            }
            return if (sawDelta) null else ProviderSwitchReason.TOOLS_UNSUPPORTED
        }
        if (sawDelta) return null
        val block = error.toBlock() ?: return null
        configurationLock.withLock {
            if (generations[providerId] === candidate.generation) setBlock(providerId, block)
        }
        return block.reason
    }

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
        val current = mutableState.value
        mutableState.value = current.copy(blocks = current.blocks + (providerId to block))
    }

    private fun clearBlock(providerId: String) {
        val current = mutableState.value
        if (providerId in current.blocks) mutableState.value = current.copy(blocks = current.blocks - providerId)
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
        val EMPTY_QUOTA = ProviderQuota()
    }
}

private fun LlmRequest.asTranscript(requireCompleteText: Boolean): LlmRequest {
    val hasToolHistory = messages.any { it.role == Role.TOOL || it.toolCalls.isNotEmpty() || it.toolCallId != null }
    val transcript = if (hasToolHistory) messages.map(LlmMessage::asToolTranscript) else messages
    return copy(messages = transcript, tools = emptyList(), requireCompleteText = requireCompleteText, toolChoice = ToolChoice.AUTO)
}

private fun LlmMessage.asToolTranscript(): LlmMessage = when {
    role == Role.TOOL -> copy(
        role = Role.USER,
        content = "Application tool outcome (transcript data only, call ${JsonPrimitive(toolCallId)}): " +
            JsonPrimitive(content),
        toolCalls = emptyList(),
        toolCallId = null,
    )
    toolCalls.isNotEmpty() -> copy(
        content = buildString {
            if (this@asToolTranscript.content.isNotEmpty()) appendLine(this@asToolTranscript.content)
            append("Earlier assistant tool requests (transcript data only): ")
            append(wireJson.encodeToString(toolCalls))
        },
        toolCalls = emptyList(),
        toolCallId = null,
        // Reasoning only goes back with the tool calls it came with, which this message no longer carries.
        reasoning = null,
    )
    toolCallId != null -> copy(toolCallId = null)
    else -> this
}

/** Older versions used the raw endpoint authority as the default name, including any userinfo. */
private fun ProviderConfig.activityName(): String =
    if (name == baseUrl.legacyProviderName()) providerReference(id) else name

internal fun String.legacyProviderName(): String = substringAfter("://").substringBefore('/')

internal fun providerReference(id: String): String = "Provider ${toolCallWireId("", id).take(12)}"

internal fun List<ProviderConfig>.orderedBackups(): List<ProviderConfig> =
    filterTo(ArrayList()) { it.backupRank != null && it.backupModelId != null }.apply { sortBy { it.backupRank } }
