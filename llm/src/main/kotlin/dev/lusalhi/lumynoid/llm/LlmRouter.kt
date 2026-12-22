package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ActiveLimits
import dev.lusalhi.lumynoid.core.ContextBudget
import dev.lusalhi.lumynoid.core.ContextLimit
import dev.lusalhi.lumynoid.core.ContextLimitSource
import dev.lusalhi.lumynoid.core.ContextRequest
import dev.lusalhi.lumynoid.core.ImageMode
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmError
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ModelRef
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
    /** Null means no known end: it holds until the configuration changes or the process restarts, and only while there is a backup. */
    val retryAtElapsedMillis: Long? = null,
)

data class RouterState(
    /** A refusal counts for the model that got it: the provider may still answer with its other models. */
    val blocks: Map<ModelRef, ProviderBlock> = emptyMap(),
    val quota: Map<String, ProviderQuota> = emptyMap(),
) {
    /**
     * Why [modelId] of [providerId] is not asked now, or else what the provider's quota check found. An expired cooldown does not need
     * a new chat request to disappear from settings.
     */
    fun activeBlock(providerId: String, modelId: String?, nowElapsedMillis: Long): ProviderBlock? =
        modelId?.let { blocks[ModelRef(providerId, it)] }?.takeIf { it.isActiveAt(nowElapsedMillis) }
            ?: quota[providerId]?.checkBlock?.takeIf { it.isActiveAt(nowElapsedMillis) }

    /** The models of [providerId] other than [modelId] that are not asked now. */
    fun otherActiveBlocks(providerId: String, modelId: String?, nowElapsedMillis: Long): Map<ModelRef, ProviderBlock> =
        blocks.filter { (ref, block) ->
            ref.providerId == providerId && ref.modelId != modelId && block.isActiveAt(nowElapsedMillis)
        }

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
        /** [model] is the saved model as it was when the candidate was prepared; its limits are what the request is fitted to. */
        class Ready(val key: String, val model: ModelProfile?) : Eligibility
        class Blocked(val reason: ProviderSwitchReason) : Eligibility
    }

    // Admin writes and candidate preparation share this lock. Never hold it across HTTP or Flow emission.
    internal val configurationLock = Mutex()
    private val generations = mutableMapOf<String, Any>()
    private val connectionRevisions = mutableMapOf<String, Any>()
    private val mutableState = MutableStateFlow(RouterState())
    val state: StateFlow<RouterState> = mutableState.asStateFlow()

    /** Called under [configurationLock]. Revokes the route and the blocks of all its models, in-flight ones too. */
    internal fun invalidate(providerId: String) {
        generations.remove(providerId)
        val current = mutableState.value
        mutableState.value = current.copy(blocks = current.blocks.withoutProvider(providerId))
    }

    internal fun connectionRevision(providerId: String?): Any? =
        if (providerId == null) null else connectionRevisions[providerId]

    /** Called under [configurationLock] only after a connection changes, not for selection or name edits. */
    internal fun invalidateConnection(providerId: String) {
        connectionRevisions[providerId] = Any()
        generations.remove(providerId)
        val current = mutableState.value
        mutableState.value = current.copy(blocks = current.blocks.withoutProvider(providerId), quota = current.quota - providerId)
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

    /** The model the next reply goes to first, and its window; compaction is sized by it and not by a backup (AD-30, AD-31). */
    override suspend fun limits(): ActiveLimits = limits(null)

    override suspend fun limits(target: ModelRef?): ActiveLimits {
        return configurationLock.withLock {
            val primary = primaryChoice(target) ?: return@withLock super.limits()
            ActiveLimits(ModelRef(primary.first.id, primary.second), limitOf(configs.model(primary.first.id, primary.second), null))
        }
    }

    override fun stream(request: LlmRequest): Flow<LlmChunk> =
        streamRoute(
            request.tools.isNotEmpty(), request.toolChoice == ToolChoice.NONE, request.maxAttempts, budgeted = false,
            taskLimits = emptyMap(), taskImages = emptyMap(),
        ) { _, form, images ->
            val shown = request.withImages(images)
            when (form) {
                Form.NORMAL -> shown
                Form.TEXT_ONLY -> shown.asTranscript(requireCompleteText = true)
                Form.CHOICE_REFUSED -> shown.asTranscript(requireCompleteText = request.requireCompleteText)
            }
        }

    override fun stream(request: ContextRequest): Flow<LlmChunk> =
        streamRoute(
            request.tools.isNotEmpty(), request.toolChoice == ToolChoice.NONE, request.maxAttempts, budgeted = true,
            taskLimits = request.taskLimits, taskImages = request.taskImages, target = request.target,
        ) { contextLimit, form, images ->
            val input = when (form) {
                Form.NORMAL -> request
                // A summary that was cut off is kept with a note, so it does not need the complete text a task's answer does (AD-31).
                Form.TEXT_ONLY -> request.copy(
                    tools = emptyList(), requireCompleteText = request.requireCompleteText || request.mayDropTurns, toolChoice = ToolChoice.AUTO,
                )
                Form.CHOICE_REFUSED -> request.copy(tools = emptyList(), toolChoice = ToolChoice.AUTO)
            }
            input.fit(contextLimit, images, transcript = if (form == Form.NORMAL) null else LlmMessage::asToolTranscript)
        }

    /**
     * Each candidate gets a request fitted to its own limit (AD-30). A candidate whose limit the task does not fit is skipped like a
     * blocked one. A refusal as too long is answered once per reply, by the same model with a smaller limit; it never blocks a
     * provider and never moves the reply to another.
     */
    private fun streamRoute(
        requestOffersTools: Boolean,
        requestForbidsCalls: Boolean,
        maxAttempts: Int,
        budgeted: Boolean,
        taskLimits: Map<ModelRef, Int>,
        taskImages: Map<ModelRef, ImageMode>,
        target: ModelRef? = null,
        fit: (Int, Form, ImageMode) -> LlmRequest?,
    ): Flow<LlmChunk> = flow {
        val candidates = configurationLock.withLock { routeCandidates(target) }
        if (candidates == null) {
            emit(LlmChunk.Failed(LlmError.RouteExhausted()))
            return@flow
        }
        // What a refusal showed too big for a model during this reply, on top of what the task already knew.
        val taskSizes = HashMap(taskLimits)
        var overflowRetried = false
        // What a refusal showed about the images of a model, on top of what the task already knew. It holds for that model only, so a
        // model without images never takes them away from the next one (AD-12, AD-33).
        val shownImages = HashMap(taskImages)

        val primary = candidates.first()
        var textOnlyFallback = false
        var attempts = 0
        while (true) {
            val offersTools = !textOnlyFallback && requestOffersTools
            var primaryReason: ProviderSwitchReason? = null
            var sawUnsupported = false
            var sawPotentialSupport = false
            var sawTooSmall = false
            candidates@ for (candidate in candidates) {
                val provider = candidate.provider
                val eligibility = configurationLock.withLock { eligibility(candidate, offersTools, hasBackup = candidates.size > 1) }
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
                val ref = ModelRef(provider.id, candidate.modelId)
                var limit = limitOf(ready.model, taskSizes[ref])
                // Pictures are a third input of the request, not a reason to skip a candidate: this model gets what it can take.
                var imageMode = (if (ready.model?.supportsImages == false) ImageMode.NONE else ImageMode.ALL)
                    .limitedBy(shownImages[ref] ?: ImageMode.ALL)
                var form = if (textOnlyFallback) Form.TEXT_ONLY else Form.NORMAL
                var retryReason: ProviderSwitchReason? = null
                var tried = false
                var retryRequest: LlmRequest? = null
                // The same model gets the transcript form straight after a provider refused `tool_choice`, as its next attempt.
                while (true) {
                    if (attempts >= maxAttempts) {
                        emit(LlmChunk.Failed(LlmError.BudgetExhausted))
                        return@flow
                    }
                    val fitted = retryRequest?.also { retryRequest = null } ?: fit(limit, form, imageMode) ?: run {
                        if (tried) {
                            emit(LlmChunk.Failed(LlmError.ContextLimitExceeded))
                            return@flow
                        }
                        // This model's limit is too small for the task: it is skipped, and the next one gets its own request.
                        if (candidate === primary) primaryReason = ProviderSwitchReason.CONTEXT_LIMIT
                        sawTooSmall = true
                        sawPotentialSupport = true
                        continue@candidates
                    }
                    tried = true
                    attempts++
                    // The attempt is announced before its request goes out, so a cancel while waiting for the first byte still
                    // leaves the runner knowing a request was made.
                    emit(
                        LlmChunk.Routed(
                            provider.id, candidate.modelId,
                            primaryReason?.let { ProviderSwitch(primary.provider.activityName(), provider.activityName(), it) },
                            textOnlyFallback, fitted.currentImagesLeftOut,
                        ),
                    )
                    var sawDelta = false
                    var choiceRefused = false
                    var overflow: LlmError.ContextOverflow? = null
                    var imageRefusal: LlmError? = null
                    val carriedImages = fitted.messages.sumOf { it.images.size }
                    retryReason = null
                    val choiceSent = requestForbidsCalls && form == Form.NORMAL
                    val toolsSent = offersTools && form != Form.CHOICE_REFUSED
                    // A request the assembler sized asks for the output the model's catalog allows, within what the window leaves (AD-30).
                    val sent = if (fitted.estimatedTokens > 0) {
                        fitted.copy(
                            maxOutputTokens = ContextBudget.outputLimit(ready.model?.maxOutputTokens, limit, fitted.estimatedTokens)
                                .coerceAtMost(fitted.maxOutputTokens ?: Int.MAX_VALUE),
                        )
                    } else {
                        fitted
                    }
                    adapters.forKind(provider.kind)
                        .stream(provider.baseUrl, candidate.modelId, ready.key, sent) { limits ->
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
                                    } else if (chunk.error is LlmError.ContextOverflow) {
                                        // Not a verdict on the provider either: what it says about the limit is used below.
                                        overflow = chunk.error as LlmError.ContextOverflow
                                    } else if (!sawDelta && carriedImages > 0 && chunk.error.isImageRefusal()) {
                                        // Not a verdict on the provider: the same model is asked again with fewer images, below.
                                        imageRefusal = chunk.error
                                    } else {
                                        // A refusal of images that cannot be answered is a failure of the provider like any other.
                                        val error = if (chunk.error.isImageRefusal()) LlmError.Server else chunk.error
                                        retryReason = handleFailure(candidate, error, toolsSent, sawDelta)
                                        if (retryReason == null) emit(if (error === chunk.error) chunk else LlmChunk.Failed(error))
                                    }
                                }
                                else -> emit(chunk)
                            }
                        }
                    val refused = overflow
                    if (refused != null) {
                        val canRetry = budgeted && !sawDelta && !overflowRetried
                        val adjustment = adjustAfterOverflow(
                            candidate, ready.model, limit, fitted.estimatedTokens, refused.limitTokens, canRetry, taskSizes,
                        )
                        adjustment?.learned?.forEach { emit(it) }
                        // The retry is always smaller than the request that was refused; when it cannot be, it is not sent.
                        val smaller = adjustment?.takeIf { canRetry }?.let { fit(it.limit, form, imageMode) }
                            ?.takeIf { it.estimatedTokens < fitted.estimatedTokens }
                        if (adjustment == null || smaller == null) {
                            // The provider's refusal ends the reply: its number goes on, not the error of a request never built.
                            emit(LlmChunk.Failed(refused))
                            return@flow
                        }
                        overflowRetried = true
                        limit = adjustment.limit
                        retryRequest = smaller
                        continue
                    }
                    val imagesRefused = imageRefusal
                    if (imagesRefused != null) {
                        // Count or size: the newest image alone, then none. Anything else: none. Each try is a call of its own (AD-33).
                        val next = if (imagesRefused is LlmError.ImagesRejected && imagesRefused.countOrSize &&
                            imageMode == ImageMode.ALL && carriedImages > 1
                        ) {
                            ImageMode.NEWEST
                        } else {
                            ImageMode.NONE
                        }
                        // Only a text with a known source says that a model takes no images, and only that is saved.
                        if (imagesRefused == LlmError.ImagesUnsupported) rejectImages(candidate)
                        shownImages.merge(ref, next, ImageMode::limitedBy)
                        imageMode = imageMode.limitedBy(next)
                        emit(LlmChunk.ImagesLimited(provider.id, candidate.modelId, next))
                        continue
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
                val error = if (sawTooSmall && attempts == 0) {
                    // No model fitted the task and none was tried: the task is too large, not the route exhausted.
                    LlmError.ContextLimitExceeded
                } else {
                    LlmError.RouteExhausted(primaryReason.takeIf { candidates.size == 1 })
                }
                emit(LlmChunk.Failed(error))
                return@flow
            }
            textOnlyFallback = true
        }
    }

    /**
     * What the context limit becomes after [ref]'s provider refused a request as too long (AD-30), and what is saved of it.
     *
     * With S the smallest limit the refused request fits: a number below the limit in use becomes the limit when the request is
     * larger than it allows; otherwise the limit is half of the smaller of the limit and S, never under
     * [OVERFLOW_FLOOR]. A number below the limit is stored as the learned limit, unless the user set one: that is never changed,
     * and the number then only holds for this task. Half is stored only when the refusal names no number and the model's limit was
     * not known. Null when nothing changes: the limit cannot go lower, or there is nothing to learn.
     */
    private suspend fun adjustAfterOverflow(
        candidate: Candidate,
        snapshot: ModelProfile?,
        limit: Int,
        estimatedTokens: Int,
        number: Int?,
        retryAllowed: Boolean,
        taskSizes: MutableMap<ModelRef, Int>,
    ): Adjustment? {
        val ref = ModelRef(candidate.provider.id, candidate.modelId)
        val manual = snapshot?.manualContextLimit
        val limitWasKnown = (snapshot?.contextWindow?.source ?: ContextLimitSource.DEFAULT) != ContextLimitSource.DEFAULT ||
            ref in taskSizes
        val lowerNumber = number?.takeIf { it < limit }
        val canRefit = retryAllowed && estimatedTokens > 0
        val smallestFit = if (estimatedTokens > 0) ContextBudget.smallestWindowFor(estimatedTokens) else limit
        val half = maxOf(OVERFLOW_FLOOR, minOf(limit, smallestFit) / 2).takeIf { canRefit && it < limit }

        val retryLimit = if (canRefit && lowerNumber != null && smallestFit > lowerNumber) lowerNumber else half
        val learn = lowerNumber ?: half.takeIf { number == null && !limitWasKnown }
        if (retryLimit == null && learn == null) return null
        val storable = learn?.takeIf { manual == null }
        val saved = storable != null && configurationLock.withLock {
            if (connectionRevision(ref.providerId) !== candidate.connectionRevision) return@withLock false
            // A user's limit set, changed or removed while the request was out is never touched, and nothing is saved then.
            val now = configs.model(ref.providerId, ref.modelId) ?: return@withLock false
            if (now.manualContextLimit != snapshot?.manualContextLimit) return@withLock false
            configs.learnContextLimit(ref.providerId, ref.modelId, storable)
            true
        }
        if (retryLimit != null) taskSizes.merge(ref, retryLimit, ::minOf)
        // A number the request already fits and the smaller size the retry uses are two facts: each is told on its own.
        val learned = buildList {
            if (learn != null) {
                val userLimit = manual.takeIf { lowerNumber != null }
                add(LlmChunk.LimitLearned(ref.providerId, ref.modelId, learn, saved, userLimit))
            }
            if (retryLimit != null && retryLimit != learn) {
                add(LlmChunk.LimitLearned(ref.providerId, ref.modelId, retryLimit, saved = false))
            }
        }
        return Adjustment(retryLimit ?: limit, learned)
    }

    /** Saves that a model takes no images, unless the connection changed while the request was out (AD-33). */
    private suspend fun rejectImages(candidate: Candidate) =
        ifConnectionUnchanged(candidate) { configs.rejectImages(candidate.provider.id, candidate.modelId) }

    /** Runs [save] unless the candidate's connection changed while its request was out. */
    private suspend fun ifConnectionUnchanged(candidate: Candidate, save: suspend () -> Unit) {
        configurationLock.withLock {
            if (connectionRevision(candidate.provider.id) === candidate.connectionRevision) save()
        }
    }

    /** [limit] is what the retry is fitted to: the new limit, or the unchanged one when only a number was learned. */
    private class Adjustment(val limit: Int, val learned: List<LlmChunk.LimitLearned>)

    /** The limit of a request to [model]: its own, lowered by a size this task found too big. */
    private fun limitOf(model: ModelProfile?, taskSize: Int?): Int {
        val own = (model?.contextWindow ?: ContextLimit.of(null, null, null)).tokens
        return if (taskSize == null) own else minOf(own, taskSize)
    }

    /** The conversation's pick while it is still saved, otherwise the app-wide active model. */
    private suspend fun primaryChoice(target: ModelRef?): Pair<ProviderConfig, String>? {
        val providers = configs.providers()
        if (target != null) {
            val provider = providers.firstOrNull { it.id == target.providerId }
            if (provider != null && configs.model(target.providerId, target.modelId) != null) {
                return provider to target.modelId
            }
        }
        val active = configs.active() ?: return null
        val provider = providers.firstOrNull { it.id == active.providerId } ?: return null
        return provider to active.modelId
    }

    private suspend fun routeCandidates(target: ModelRef?): List<Candidate>? {
        val primary = primaryChoice(target) ?: return null
        val providers = configs.providers()
        return buildList {
            add(candidate(primary.first, primary.second))
            providers.orderedBackups().forEach { provider ->
                if (provider.id != primary.first.id) add(candidate(provider, checkNotNull(provider.backupModelId)))
            }
        }
    }

    private fun candidate(provider: ProviderConfig, modelId: String) =
        Candidate(provider, modelId, generations.getOrPut(provider.id, ::Any), connectionRevision(provider.id))

    private suspend fun eligibility(candidate: Candidate, offersTools: Boolean, hasBackup: Boolean): Eligibility? {
        val provider = candidate.provider
        // A backup disabled or changed while an earlier response streamed waits for the next reply.
        if (generations[provider.id] !== candidate.generation) return null
        val model = configs.model(provider.id, candidate.modelId)
        if (offersTools && model?.supportsTools == false) {
            return Eligibility.Blocked(ProviderSwitchReason.TOOLS_UNSUPPORTED)
        }
        val ref = ModelRef(provider.id, candidate.modelId)
        mutableState.value.blocks[ref]?.let { block ->
            val retryAt = block.retryAtElapsedMillis
            // Without an end time only asking again shows that the credit or the key is fine now. With a backup, that would cost
            // every reply a refused request first.
            val holds = if (retryAt == null) hasBackup else elapsedMillis() < retryAt
            if (holds) return Eligibility.Blocked(block.reason)
            clearBlock(ref)
        }
        val key = secrets.get(provider.apiKey)
        if (!key.isNullOrBlank()) return Eligibility.Ready(key, model)
        val reason = ProviderSwitchReason.AUTH_FAILED
        setBlock(ref, ProviderBlock(reason))
        return Eligibility.Blocked(reason)
    }

    private suspend fun handleFailure(
        candidate: Candidate,
        error: LlmError,
        offersTools: Boolean,
        sawDelta: Boolean,
    ): ProviderSwitchReason? {
        val providerId = candidate.provider.id
        if (offersTools && error == LlmError.ToolsUnsupported) {
            ifConnectionUnchanged(candidate) { configs.rejectTools(providerId, candidate.modelId) }
            return if (sawDelta) null else ProviderSwitchReason.TOOLS_UNSUPPORTED
        }
        if (sawDelta) return null
        val block = error.toBlock() ?: return null
        configurationLock.withLock {
            if (generations[providerId] === candidate.generation) setBlock(ModelRef(providerId, candidate.modelId), block)
        }
        return block.reason
    }

    private fun setBlock(ref: ModelRef, block: ProviderBlock) {
        val current = mutableState.value
        mutableState.value = current.copy(blocks = current.blocks + (ref to block))
    }

    private fun clearBlock(ref: ModelRef) {
        val current = mutableState.value
        mutableState.value = current.copy(blocks = current.blocks - ref)
    }

    private fun Map<ModelRef, ProviderBlock>.withoutProvider(providerId: String) = filterKeys { it.providerId != providerId }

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

        /** After a refusal without a usable number, half the request is not taken below this (AD-30). */
        const val OVERFLOW_FLOOR = 8_192
        val EMPTY_QUOTA = ProviderQuota()
    }
}

private fun LlmError.isImageRefusal() = this == LlmError.ImagesUnsupported || this is LlmError.ImagesRejected

/** A request that was not assembled has its images cut the same way: the newest only, or none. */
private fun LlmRequest.withImages(mode: ImageMode): LlmRequest {
    if (mode == ImageMode.ALL || messages.none { it.images.isNotEmpty() }) return this
    var keep = if (mode == ImageMode.NEWEST) 1 else 0
    val cut = messages.asReversed().map { message ->
        if (message.images.isEmpty()) return@map message
        val kept = message.images.takeLast(keep)
        keep -= kept.size
        message.copy(images = kept)
    }.asReversed()
    return copy(messages = cut)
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
