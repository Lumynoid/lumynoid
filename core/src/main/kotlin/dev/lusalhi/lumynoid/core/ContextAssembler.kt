package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal sealed interface ContextContributor {
    class Pinned(
        val instructions: List<LlmMessage>,
        val prompt: BasePrompt.Setting = BasePrompt.Setting(),
        /** The project's notes as the task started with them (AD-35): data of the app, never a system message. */
        val notes: ProjectNotes? = null,
    ) : ContextContributor

    /** The ended turns before the running task, oldest first, and the running task itself, which is never trimmed (AD-13). */
    class Trimmable(val turns: List<ContextTurn>, val running: ContextTurn?) : ContextContributor
}

/** What the last [TaskEvent.ContextCompacted] of a chat says, as the assembler applies it (AD-31). */
internal class AppliedCompaction(
    val summary: String,
    val coveredTaskIds: Set<String>,
    val partialTaskId: String?,
    val partialLastEventId: String?,
    val estimateAfter: Int,
)

internal fun TaskEvent.ContextCompacted.applied() =
    AppliedCompaction(summary, coveredTaskIds.toSet(), partialTaskId, partialLastEventId, estimateAfter)

/** A summary request, and what its answer covers once it is accepted (AD-31). */
internal class CompactionPlan(
    val request: ContextRequest,
    val coveredTaskIds: List<String>,
    val partialTaskId: String?,
    val partialLastEventId: String?,
)

class ContextAssembler private constructor(
    private val pinned: ContextContributor.Pinned,
    private val history: ContextContributor.Trimmable,
    private var compaction: AppliedCompaction?,
    private val fixed: Fixed? = null,
) {
    /** The turns of a summary request, already chosen: the ended ones, and the part of the running task that is covered. */
    private class Fixed(val earlier: List<List<LlmMessage>>, val current: List<LlmMessage>)

    private fun running(): ContextTurn = checkNotNull(history.running) { "This request has no running task" }

    internal fun appendRound(event: TaskEvent.ToolCallRequested, reasoning: Reasoning?) = running().addRound(event, reasoning)

    internal fun appendResult(event: TaskEvent.ToolResult) = running().addResult(event)

    internal fun appendNote(message: LlmMessage) = running().addNote(message)

    /**
     * The whole context of the running task as [request] would carry it, in tokens, with nothing left out (AD-31). Only the notes are
     * cut, to the 25 % of [window] they may take (AD-13).
     */
    internal fun estimate(request: ContextRequest, window: Int = Int.MAX_VALUE): Int =
        checkNotNull(assemble(request, Int.MAX_VALUE, null, noteWindow = window)) { "Nothing is left out, so the context always fits" }
            .estimatedTokens

    /** The size of the context after [event], for a prompt that has not been changed yet. */
    internal fun estimateAfter(request: ContextRequest, event: TaskEvent.ContextCompacted, window: Int = Int.MAX_VALUE): Int =
        ContextAssembler(pinned, history, event.applied()).estimate(request, window)

    /** What the chat's last compaction left the context at, or null without one: where the wait for the next one starts. */
    internal val estimateAfterLastCompaction: Int? get() = compaction?.estimateAfter

    /** Makes the prompt carry [event] in place of what it covers; the same rule as capturing a chat that has it in its log. */
    internal fun apply(event: TaskEvent.ContextCompacted) {
        compaction = event.applied()
    }

    private fun isCovered(turn: ContextTurn) = compaction?.coveredTaskIds?.contains(turn.taskId) == true

    /** The first round of [turn] that is not covered. A covered event that is not found covers nothing extra. */
    private fun firstUncoveredRound(turn: ContextTurn): Int {
        val applied = compaction ?: return 0
        val eventId = applied.partialLastEventId ?: return 0
        if (applied.partialTaskId != turn.taskId) return 0
        val index = turn.roundContaining(eventId)
        return if (index < 0) 0 else index + 1
    }

    private fun earlierMessages(): List<List<LlmMessage>> =
        fixed?.earlier ?: history.turns.filterNot(::isCovered).map { it.render(from = firstUncoveredRound(it)) }

    private fun currentMessages(): List<LlmMessage> =
        fixed?.current ?: history.running?.render(from = firstUncoveredRound(history.running), closing = false, reasoning = true).orEmpty()

    internal fun assemble(
        request: ContextRequest,
        contextLimit: Int,
        transcript: ((LlmMessage) -> LlmMessage)?,
        imageMode: ImageMode = ImageMode.ALL,
        /** The window the notes' 25 % is taken of: the one the request is fitted to, or the one an estimate is made for. */
        noteWindow: Int = contextLimit,
    ): LlmRequest? {
        val budget = ContextBudget.requestChars(contextLimit)
        var remaining = budget
        val basePrompt = LlmMessage(Role.SYSTEM, BasePrompt.render(request.tools.map { it.name }, pinned.prompt))
        // The system messages are never cut. The notes share 25 % of the window with them: MEMORY.md is cut first, then PROGRESS.md.
        val systemChars = basePrompt.estimatedChars() + pinned.instructions.sumOf { it.estimatedChars() }
        val notes = pinned.notes?.fit(ContextBudget.noteChars(noteWindow) - systemChars)
        val memory = notes?.memoryMessage?.let { LlmMessage(Role.USER, it) }
        // PROGRESS.md goes on the running message when the request is made, not into its turn, so history never has it (AD-13).
        val current = currentMessages().forRequest(transcript).withProgress(notes?.progressBlock)
        val additionalResults = request.additionalResults.forRequest(transcript)
        // A tools-free adapter may embed structured tool data as literal JSON in the prompt.
        val measureToolHistoryAsText = request.tools.isEmpty() && transcript == null
        remaining -= current.sumOf { it.estimatedChars(measureToolHistoryAsText) }
        remaining -= additionalResults.sumOf { it.estimatedChars(measureToolHistoryAsText) }
        remaining -= request.tools.sumOf(ToolDefinition::estimatedChars)
        remaining -= pinned.instructions.sumOf { it.estimatedChars() }
        remaining -= request.instruction?.estimatedChars() ?: 0
        remaining -= basePrompt.estimatedChars()
        remaining -= memory?.estimatedChars() ?: 0
        // The summary of the chat stands after the pinned messages, as data of the app (AD-8, AD-13).
        val summary = compaction?.let { Compaction.message(it.summary) }
        remaining -= summary?.estimatedChars() ?: 0
        if (remaining < 0) return null

        // Pictures are sized after the text of the turn they belong to, newest turn first. One that does not fit is left out and its
        // path is told instead (AD-33).
        val picker = ImagePicker(imageMode)
        fun withImages(messages: List<LlmMessage>): List<LlmMessage> {
            if (messages.none { it.slots.isNotEmpty() }) return messages
            return messages.asReversed().map { message ->
                if (message.slots.isEmpty()) return@map message
                val (kept, charged) = picker.pick(message.slots, remaining)
                remaining -= charged
                message.withDecided(kept)
            }.asReversed()
        }
        val currentDecided = withImages(current)
        val currentImagesLeftOut = current.firstOrNull()?.let { it.slots.isNotEmpty() && currentDecided.first().images.size < it.slots.size } == true

        val earlier = earlierMessages()
        var retained: ArrayDeque<List<LlmMessage>>? = null
        for (index in earlier.indices.reversed()) {
            val messages = earlier[index].forRequest(transcript)
            val cost = messages.sumOf { it.estimatedChars(measureToolHistoryAsText) }
            if (cost > remaining) {
                // A summary request must hold every turn it was made for: coverage names only what the summarizer was sent (AD-31).
                if (!request.mayDropTurns) return null
                break
            }
            remaining -= cost
            val kept = retained ?: ArrayDeque<List<LlmMessage>>().also { retained = it }
            kept.addFirst(withImages(messages))
        }
        val currentWithReasoning = currentDecided.withReasoningThatFits(remaining, request.tools.isNotEmpty() && transcript == null)
        val messages = buildList {
            add(basePrompt)
            addAll(pinned.instructions)
            memory?.let { add(it) }
            summary?.let { add(it) }
            retained?.forEach { addAll(it) }
            addAll(currentWithReasoning)
            addAll(additionalResults)
            request.instruction?.let { add(it) }
        }
        val estimatedChars = budget - remaining + currentWithReasoning.sumOf { it.reasoning?.payload?.length ?: 0 }
        return LlmRequest(
            messages, request.tools, request.requireCompleteText, request.maxAttempts, request.toolChoice, request.maxOutputTokens,
        ).apply {
            estimatedTokens = ((estimatedChars + 3) / 4).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            this.currentImagesLeftOut = currentImagesLeftOut
        }
    }

    /** One unit of what a compaction may cover (AD-13): an ended turn, or the rest of one, or one round of the running task. */
    private class Piece(
        val turn: ContextTurn,
        val from: Int,
        val to: Int,
        /** The turn's closing message (answer or status note) is part of it. */
        val closing: Boolean,
        val running: Boolean,
        val messages: List<LlmMessage>,
        val chars: Long,
    )

    /**
     * Decides what to summarize and builds the request that asks for it, or returns null when there is nothing to cover or not one
     * round of it fits (AD-31). The units are the ended turns not covered yet, each whole, and the rounds of the running task. The
     * newest ones up to 16 % of `W - O` stay word for word, and the round the model has not answered yet always stays. Of the older
     * ones, as many from the oldest as the request holds are sent; when the oldest turn alone is too big, it is cut between two
     * rounds. Nothing else changes: the request is a separate snapshot, never the live prompt.
     */
    internal fun planCompaction(request: ContextRequest, window: Int, instruction: LlmMessage): CompactionPlan? {
        if (fixed != null) return null
        val running = history.running
        val asText = request.tools.isEmpty()
        fun List<LlmMessage>.chars() = sumOf { it.estimatedChars(asText) }

        // Units are sized as `estimate` sizes them with nothing left out: the pictures too, newest first with the running message
        // first, and the reasoning of the running rounds when the request has tools.
        val picker = ImagePicker(ImageMode.ALL)
        running?.let { picker.pick(it.userMessage().slots, Long.MAX_VALUE) }
        val pictureChars = HashMap<ContextTurn, Long>()
        for (turn in history.turns.asReversed()) {
            if (!isCovered(turn)) pictureChars[turn] = picker.pick(turn.userMessage().slots, Long.MAX_VALUE).second
        }
        val pieces = ArrayList<Piece>()
        for (turn in history.turns) {
            if (isCovered(turn)) continue
            val from = firstUncoveredRound(turn)
            val messages = turn.render(from = from)
            pieces += Piece(turn, from, turn.rounds.size, closing = true, running = false, messages, messages.chars() + pictureChars.getValue(turn))
        }
        if (running != null) {
            for (index in firstUncoveredRound(running) until running.rounds.size) {
                val round = running.rounds[index]
                val messages = running.roundMessages(round, reasoning = false)
                val thinking = if (asText) 0 else round.reasoning?.payload?.length ?: 0
                pieces += Piece(running, index, index + 1, closing = false, running = true, messages, messages.chars() + thinking)
            }
        }

        val keptChars = ContextBudget.keptTokens(window).toLong() * ContextBudget.CHARS_PER_TOKEN
        var kept = 0L
        var keepFrom = pieces.size
        for (index in pieces.indices.reversed()) {
            val piece = pieces[index]
            // The newest round of the running task is the one the model has not answered: it stays whatever its size.
            val unanswered = piece.running && index == pieces.lastIndex
            if (!unanswered && kept + piece.chars > keptChars) break
            kept += piece.chars
            keepFrom = index
        }
        if (keepFrom == 0) return null
        val older = pieces.subList(0, keepFrom)

        fun requestFor(chosen: List<Piece>): ContextRequest {
            val current = chosen.filter { it.running }.takeIf { it.isNotEmpty() }?.let { rounds ->
                listOf(checkNotNull(running).userMessage()) + rounds.flatMap { it.messages }
            }.orEmpty()
            val snapshot = ContextAssembler(
                pinned, ContextContributor.Trimmable(emptyList(), null), compaction,
                Fixed(chosen.filter { !it.running }.map { it.messages }, current),
            )
            return ContextRequest(
                snapshot, tools = request.tools, instruction = instruction, toolChoice = ToolChoice.NONE, mayDropTurns = false,
                maxOutputTokens = ContextBudget.summaryTokens(window),
            )
        }
        fun fits(chosen: List<Piece>) = requestFor(chosen).fit(window) != null

        var count = 0
        var high = older.size
        while (count < high) {
            val middle = (count + high + 1) / 2
            if (fits(older.take(middle))) count = middle else high = middle - 1
        }
        var chosen = older.take(count)
        if (chosen.isEmpty()) {
            // Not even the oldest unit fits. A turn of the chat is cut between two rounds; a single round is not cut.
            val first = older.first()
            if (first.running || first.to - first.from < 1) return null
            fun cut(rounds: Int): Piece {
                val messages = first.turn.render(from = first.from, to = first.from + rounds, closing = false)
                val chars = messages.chars() + pictureChars.getValue(first.turn)
                return Piece(first.turn, first.from, first.from + rounds, closing = false, running = false, messages, chars)
            }
            var fitting = 0
            var most = first.to - first.from
            while (fitting < most) {
                val middle = (fitting + most + 1) / 2
                if (fits(listOf(cut(middle)))) fitting = middle else most = middle - 1
            }
            if (fitting == 0) return null
            chosen = listOf(cut(fitting))
        }

        val covered = LinkedHashSet(compaction?.coveredTaskIds.orEmpty())
        chosen.filter { !it.running && it.closing }.forEach { covered += it.turn.taskId }
        var partialTask: String? = null
        var partialEvent: String? = null
        val last = chosen.last()
        if (last.running || !last.closing) {
            partialTask = last.turn.taskId
            partialEvent = last.turn.lastEventId(last.turn.rounds[last.to - 1])
        } else {
            // A task covered in part earlier and not covered whole now keeps its place.
            compaction?.partialTaskId?.takeIf { it !in covered }?.let {
                partialTask = it
                partialEvent = compaction?.partialLastEventId
            }
        }
        return CompactionPlan(requestFor(chosen), covered.toList(), partialTask, partialEvent)
    }

    companion object {
        /** The limit of a model with no known one, and the most a limit that is not the user's can be (AD-30). */
        const val DEFAULT_CONTEXT_LIMIT = 400_000

        /** The last compaction of the chat: what the model sees of the older part of it (AD-31). */
        private fun lastCompaction(history: List<TaskEvent>): TaskEvent.ContextCompacted? =
            history.lastOrNull { it is TaskEvent.ContextCompacted } as? TaskEvent.ContextCompacted

        /**
         * The stored pictures a request for [taskId] would carry at most, newest first, within the limits of one request (AD-33): the
         * caller reads these and hands the bytes to [capture]. Sizes are the stored ones, so nothing is read to choose.
         */
        internal fun picturesFor(history: List<TaskEvent>, taskId: String): List<AttachmentImage> {
            // Only the turns a request keeps count: the completed ones that no summary covers and the running one, like `capture`.
            val (earlier, current) = turnsOf(history, taskId, emptyMap())
            val covered = lastCompaction(history)?.coveredTaskIds.orEmpty().toSet()
            val all = (earlier.filter { it.completed && it.taskId !in covered } + current).flatMap { it.storedImages }
            val chosen = ArrayList<AttachmentImage>()
            var bytes = 0L
            for (image in all.asReversed()) {
                if (chosen.size >= ImageLimits.MAX_IMAGES || bytes + image.size > ImageLimits.MAX_BYTES) break
                chosen += image
                bytes += image.size
            }
            return chosen
        }

        /** The turns before [taskId] in order, with their events recorded, and the turn of [taskId]; user messages queued behind it are left out. */
        private fun turnsOf(history: List<TaskEvent>, taskId: String, images: Map<String, ByteArray>): Pair<List<ContextTurn>, ContextTurn> {
            val turns = linkedMapOf<String, ContextTurn>()
            // The titles of the canvases and forms shown so far, by event ID, for the label of their answers (AD-36, AD-37).
            val shownTitles = HashMap<String, String>()
            var reachedCurrent = false
            for (event in history) {
                if (event is TaskEvent.UserMessage) {
                    if (reachedCurrent) continue
                    val answeredTitle = when (val origin = event.origin) {
                        is Origin.Canvas -> shownTitles[origin.canvasId]
                        is Origin.Form -> shownTitles[origin.formId]
                        else -> null
                    }
                    turns.putIfAbsent(event.taskId, ContextTurn(event, images, answeredTitle))
                    reachedCurrent = event.taskId == taskId
                } else {
                    if (event is TaskEvent.CanvasShown) shownTitles[event.id] = event.title
                    if (event is TaskEvent.FormShown) shownTitles[event.id] = event.title
                    turns[event.taskId]?.record(event)
                }
            }
            val current = checkNotNull(turns.remove(taskId)) { "No user message for task $taskId" }
            // A round with a call that has no result yet is not sent: the runner adds the round again, with its results, when it goes on.
            current.dropOpenRounds()
            turns.values.forEach { it.dropOpenRounds() }
            return turns.values.toList() to current
        }

        /** Capture only this conversation, stopping before user messages queued behind this task. */
        fun capture(
            history: List<TaskEvent>,
            taskId: String,
            instructions: String? = null,
            skills: List<InstalledSkill> = emptyList(),
            origin: Origin = Origin.User,
            scope: WorkspaceScope? = null,
            /** True only when the task's own tool snapshot holds `shell_exec`, so the index never promises it. */
            canRunShell: Boolean = false,
            /** True only when the task's snapshot holds `skill_install_plan`, so the index names the install path it has. */
            canInstallSkills: Boolean = false,
            /** The bytes of the pictures that were read, by blob ID. A picture that is not here is told by its path only (AD-33). */
            images: Map<String, ByteArray> = emptyMap(),
            /** The project's notes, read once as the task starts (AD-35); null for a chat without notes. */
            notes: ProjectNotes? = null,
        ): ContextRequest {
            val (earlier, current) = turnsOf(history, taskId, images)
            val snapshot = ContextAssembler(
                ContextContributor.Pinned(buildList {
                    instructions?.takeIf { it.isNotBlank() }?.let { add(LlmMessage(Role.SYSTEM, it)) }
                    SkillIndex.message(skills, canRunShell, canInstallSkills)?.let { add(LlmMessage(Role.SYSTEM, it)) }
                }, BasePrompt.Setting(origin, scope), notes),
                ContextContributor.Trimmable(earlier.filter { it.completed }, current),
                // Only the last summary counts, and the log alone says what it covers, so a restart and a later task get the same (AD-31).
                lastCompaction(history)?.applied(),
            )
            return ContextRequest(snapshot)
        }
    }
}

/**
 * The events of one task as the model sees them. A turn is its user message, its rounds (one reply that called tools, with the
 * results of its calls) and its closing message: the answer, or a note of how it ended without one (AD-13). The original tool
 * outcomes stay available here for per-result truncation policies, and a round is named by its events, so a summary can say which
 * rounds it covers (AD-31).
 */
internal class ContextTurn(
    private val user: TaskEvent.UserMessage,
    private val images: Map<String, ByteArray> = emptyMap(),
    /** The title of the canvas or form this turn's message answers (AD-36, AD-37). */
    private val answeredTitle: String? = null,
) {
    val taskId: String get() = user.taskId

    /** The stored copies of the pictures attached to this turn's message, in order. */
    val storedImages: List<AttachmentImage> get() = user.attachments.mapNotNull { it.image }

    private var answer: TaskEvent.AssistantMessage? = null
    private var end: TaskEvent? = null

    /** One reply that asked for tools. Its reasoning, and the app messages added after it, live in memory only. */
    class Round(val request: TaskEvent.ToolCallRequested, val reasoning: Reasoning?) {
        val trailing = ArrayList<LlmMessage>(0)

        /** The request as a message, made once: it parses the arguments of every call. */
        val requestMessage: LlmMessage by lazy(LazyThreadSafetyMode.NONE) { request.toLlmMessage() }

        /** The messages of the round without reasoning, made once and dropped when a result or a note joins the round. */
        var rendered: List<LlmMessage>? = null
    }

    /** A result as the model sees it. Only this is kept, not the event, which can hold a megabyte of output (AD-31). */
    private class Result(val eventId: String, val message: LlmMessage)

    val rounds = ArrayList<Round>()
    private val results = HashMap<String, Result>()

    /** The rendered turn from [wholeFrom] to its end with its closing message, for a turn that has ended. */
    private var whole: List<LlmMessage>? = null
    private var wholeFrom = 0

    private val userRendered: LlmMessage by lazy(LazyThreadSafetyMode.NONE) {
        val slots = slotsOf(user)
        val sent = SentLine.of(user)
        val text = CanvasLabel.of(user, answeredTitle) + FormAnswerLabel.of(user, answeredTitle) + user.text + AttachmentLine.of(user) + sent
        LlmMessage(Role.USER, text, slots = slots, tail = if (slots.isEmpty()) "" else sent)
    }

    /** App messages added before the first round; they are never covered. */
    private val notes = ArrayList<LlmMessage>(0)

    /**
     * A turn joins the history once its task ended: with its answer (written just before `TaskFinished`), or without one and
     * closed by a status note (AD-13). A task with neither is still running or waiting, and stays out.
     */
    val completed get() = answer != null || end is TaskEvent.TaskFailed || end is TaskEvent.TaskCancelled

    fun userMessage(): LlmMessage = userRendered

    /**
     * The messages of rounds [from] until [to], after the user message, which always comes first: the turn as the model sees it
     * once the rounds before [from] are covered. [closing] adds the answer or the status note; [reasoning] gives the assistant
     * messages the provider's record of their reasoning, which only the running task has.
     */
    fun render(
        from: Int = 0,
        to: Int = rounds.size,
        closing: Boolean = true,
        reasoning: Boolean = false,
    ): List<LlmMessage> {
        val cacheable = closing && !reasoning && to == rounds.size && completed
        if (cacheable && wholeFrom == from) whole?.let { return it }
        val messages = ArrayList<LlmMessage>().apply {
            add(userMessage())
            addAll(notes)
            for (index in from until to) addAll(roundMessages(rounds[index], reasoning))
            if (closing) closingMessage()?.let(::add)
        }
        if (cacheable) {
            whole = messages
            wholeFrom = from
        }
        return messages
    }

    fun roundMessages(round: Round, reasoning: Boolean): List<LlmMessage> {
        val plain = round.rendered ?: buildList {
            add(round.requestMessage)
            for (requested in round.request.calls) results[requested.call.id]?.let { add(it.message) }
            addAll(round.trailing)
        }.also { round.rendered = it }
        val thinking = round.reasoning
        if (!reasoning || thinking == null) return plain
        return plain.toMutableList().also { it[0] = it[0].copy(reasoning = thinking) }
    }

    private fun closingMessage(): LlmMessage? {
        val reply = answer
        val ended = end
        return when {
            reply != null -> LlmMessage(Role.ASSISTANT, reply.text)
            ended is TaskEvent.TaskFailed -> statusNote(ended.reason.phrase())
            ended is TaskEvent.TaskCancelled -> statusNote("the user stopped it")
            else -> null
        }
    }

    /** The index of the round that [eventId] is the request or a result of, or -1. */
    fun roundContaining(eventId: String): Int = rounds.indexOfFirst { round ->
        round.request.id == eventId || round.request.calls.any { results[it.call.id]?.eventId == eventId }
    }

    /** The last event of [round] in the log: its last result, or the request when it has none. */
    fun lastEventId(round: Round): String =
        round.request.calls.asReversed().firstNotNullOfOrNull { results[it.call.id]?.eventId } ?: round.request.id

    private fun isComplete(round: Round) =
        round.request.calls.isNotEmpty() && round.request.calls.all { it.call.id in results }

    fun dropOpenRounds() {
        rounds.removeAll { !isComplete(it) }
        whole = null
    }

    private fun slotsOf(message: TaskEvent.UserMessage): List<ImageSlot> =
        message.attachments.mapNotNull { attachment ->
            val image = attachment.image ?: return@mapNotNull null
            ImageSlot(attachment.path, images[image.blobId]?.let { ImagePart(IMAGE_MEDIA_TYPE, image.width, image.height, image.sha256, it) })
        }

    fun record(event: TaskEvent) {
        when (event) {
            is TaskEvent.AssistantMessage -> {
                answer = event
                whole = null
            }
            is TaskEvent.TaskFinished, is TaskEvent.TaskFailed, is TaskEvent.TaskCancelled -> {
                end = event
                whole = null
            }
            is TaskEvent.ToolCallRequested -> if (!event.auditOnly) addRound(event, null)
            is TaskEvent.ToolResult -> addResult(event)
            else -> Unit
        }
    }

    fun addRound(event: TaskEvent.ToolCallRequested, reasoning: Reasoning?) {
        rounds += Round(event, reasoning)
        whole = null
    }

    fun addResult(event: TaskEvent.ToolResult) {
        val callId = event.modelCallId ?: return
        if (results.containsKey(callId)) return
        results[callId] = Result(event.id, event.toLlmMessage())
        rounds.lastOrNull { round -> round.request.calls.any { it.call.id == callId } }?.rendered = null
        whole = null
    }

    /** An app message that follows what came before it: it goes with the last round, or before the first one. */
    fun addNote(message: LlmMessage) {
        val last = rounds.lastOrNull()
        (last?.trailing ?: notes).add(message)
        last?.rendered = null
        whole = null
    }
}

/** The copies the app makes of pictures are all JPEG (AD-33). */
internal const val IMAGE_MEDIA_TYPE = "image/jpeg"

/**
 * Decides which pictures of a request are sent (AD-33): the newest first, at most [ImageLimits.MAX_IMAGES] and [ImageLimits.MAX_BYTES],
 * fewer for [ImageMode.NEWEST] and none for [ImageMode.NONE], and only what the rest of the context budget leaves room for.
 */
private class ImagePicker(mode: ImageMode) {
    private val maxCount = when (mode) {
        ImageMode.ALL -> ImageLimits.MAX_IMAGES
        ImageMode.NEWEST -> 1
        ImageMode.NONE -> 0
    }
    private var count = 0
    private var bytes = 0L

    /** The slots of one message that are sent, and the characters they cost out of [room]. A slot without bytes is never sent. */
    fun pick(slots: List<ImageSlot>, room: Long): Pair<Set<ImageSlot>, Long> {
        var left = room
        val kept = HashSet<ImageSlot>()
        for (slot in slots.asReversed()) {
            val part = slot.part ?: continue
            val cost = part.estimatedChars()
            if (count >= maxCount || bytes + part.data.size > ImageLimits.MAX_BYTES || cost > left) continue
            count++
            bytes += part.data.size
            left -= cost
            kept += slot
        }
        return kept to (room - left)
    }
}

private fun ImagePart.estimatedChars(): Long =
    ImageLimits.tokens(width, height).toLong() * ImageLimits.CHARS_PER_TOKEN

/**
 * The message with the pictures that were chosen; the ones that were not are told by their paths beside the attachment lines, so
 * before the sent-time line, which stays last.
 */
private fun LlmMessage.withDecided(kept: Set<ImageSlot>): LlmMessage {
    val left = slots.filter { it !in kept }
    val told = if (left.isEmpty()) content else content.substring(0, content.length - tail.length) + LeftOutLine.of(left.map { it.path }) + tail
    return copy(images = slots.filter { it in kept }.mapNotNull { it.part }, slots = emptyList(), tail = "", content = told)
}

private val controlCharacters = Regex("[\\p{Cntrl}\\u2028\\u2029]")

/** The name or type of a file as data inside a line: without control characters it cannot start a line of its own. */
private fun String.onOneLine(): String = replace(controlCharacters, " ")

/**
 * The line that tells the model which pictures of a message it was not shown (AD-33): they stay in the workspace, so the model can say
 * so instead of guessing. Names are data and have their control characters replaced.
 */
internal object LeftOutLine {
    private const val HEADER = "\n[Images not shown to you: "
    private const val FOOTER = ". The files are in the workspace.]"

    /** What the line costs besides the paths, so a request sized before the choice never comes out larger than it was told. */
    const val OVERHEAD = 80L

    fun of(paths: List<String>): String =
        paths.joinToString(", ", HEADER, FOOTER) { it.onOneLine() }
}

/**
 * The running task's user message with [block] after it: the notes of `PROGRESS.md` (AD-35). When the message has pictures, the line
 * for the ones that are left out goes before the sent-time line and the block, so both stay at the end.
 */
private fun List<LlmMessage>.withProgress(block: String?): List<LlmMessage> {
    if (block == null || isEmpty() || first().role != Role.USER) return this
    val message = first()
    val tail = if (message.slots.isEmpty()) "" else message.tail + block
    return listOf(message.copy(content = message.content + block, tail = tail)) + drop(1)
}

/** Marks every message the app writes to the model, so none can pass for the user's own words (AD-8, AD-13). */
internal const val APP_MESSAGE_LABEL = "[Message from the app, not from the user] "

/** What a task that ended without an answer leaves in later requests: its steps are there, and this says how it ended. */
private fun statusNote(reason: String) = LlmMessage(
    Role.USER,
    APP_MESSAGE_LABEL + "The task above ended without an answer: $reason. Its completed steps are shown.",
)

private fun FailureReason.phrase(): String = when (this) {
    FailureReason.AUTH_FAILED -> "the provider did not accept the API key"
    FailureReason.RATE_LIMITED -> "the provider's rate limit was reached"
    FailureReason.QUOTA_EXHAUSTED -> "the provider's quota ran out"
    FailureReason.NETWORK -> "the network failed"
    FailureReason.SERVER -> "the provider or the app failed"
    FailureReason.INTERRUPTED -> "the app was closed or stopped while it ran"
    FailureReason.TOOL_DENIED -> "an action was not allowed"
    FailureReason.APPROVAL_DENIED -> "the user declined an action"
    FailureReason.APPROVAL_EXPIRED -> "an approval request expired"
    FailureReason.APPROVAL_CHANGED -> "an approved action changed before it ran"
    FailureReason.MALFORMED_TOOL_CALL -> "the model's tool call could not be read"
    FailureReason.BUDGET_EXHAUSTED -> "the limit of AI calls was reached"
    FailureReason.ROUTE_EXHAUSTED -> "no AI provider was available"
    FailureReason.CONTEXT_LIMIT_EXCEEDED -> "the conversation did not fit the model's context"
    FailureReason.WEB_SEARCH_EXHAUSTED -> "every web search route failed"
    FailureReason.SKILL_INSTALL_FAILED -> "the skill could not be installed"
    FailureReason.SKILL_CATALOG_UNREADABLE -> "the installed skills could not be read"
}

/**
 * Reasoning is the last thing to fit: it is sized after everything else, so it never makes a request fail and never pushes out
 * history. Each message's reasoning is decided on its own size against what is left; one that is left out does not affect the
 * next. A provider-side check (the adapter's prefix hash) leaves out any block that no longer applies to what precedes it.
 */
private fun List<LlmMessage>.withReasoningThatFits(spare: Long, allowed: Boolean): List<LlmMessage> {
    if (none { it.reasoning != null }) return this
    var left = if (allowed) spare else -1L
    return map { message ->
        val reasoning = message.reasoning ?: return@map message
        if (reasoning.payload.length <= left) {
            left -= reasoning.payload.length
            message
        } else {
            message.copy(reasoning = null)
        }
    }
}

/**
 * The lines that tell the model which files the user attached (AD-33): after the user's text and before the sent-time line. They
 * come from the stored message only, so history never changes; the last line is fixed text, so it stays the same when the tools of
 * a later task differ. Names are data and have their control characters replaced, so none can start a line of its own.
 */
internal object AttachmentLine {
    const val HEADER = "[Attached by the user, saved by the app in the workspace]"
    const val FOOTER = "[shell_read_file reads text files in parts of up to 32 KiB; commands see them under /workspace/]"

    fun of(message: TaskEvent.UserMessage): String {
        if (message.attachments.isEmpty()) return ""
        return buildString {
            // A message of files only has no text for the block to follow.
            if (message.text.isNotEmpty()) append('\n')
            append(HEADER)
            for (file in message.attachments) {
                append("\n- ").append(file.path.onOneLine()).append(" (")
                    .append(file.mediaType.onOneLine()).append(", ").append(file.size).append(" bytes)")
            }
            append('\n').append(FOOTER)
        }
    }
}

/** The sent-time line shown after a user message; it comes from the stored message, so history never changes. */
internal object SentLine {
    private val format = DateTimeFormatter.ofPattern("EEE yyyy-MM-dd HH:mm", Locale.ENGLISH)

    /** Empty for a message without a zone, or with one this device cannot read. */
    fun of(message: TaskEvent.UserMessage): String {
        val id = message.zoneId ?: return ""
        val zone = try {
            ZoneId.of(id)
        } catch (_: DateTimeException) {
            return ""
        }
        return "\n[Sent ${format.format(Instant.ofEpochMilli(message.at).atZone(zone))}, $id]"
    }
}

private fun List<LlmMessage>.forRequest(transcript: ((LlmMessage) -> LlmMessage)?): List<LlmMessage> {
    if (transcript == null || none { it.role == Role.TOOL || it.toolCalls.isNotEmpty() || it.toolCallId != null }) {
        return this
    }
    return map(transcript)
}

// Allow for the role and record framing as well as user-controlled content.
internal fun LlmMessage.estimatedChars(measureToolHistoryAsText: Boolean = false): Long {
    val contentChars = if (measureToolHistoryAsText && (role == Role.TOOL || toolCalls.isNotEmpty())) {
        64L + content.jsonStringChars()
    } else {
        content.length.toLong()
    }
    // The line for pictures that are left out is counted for all of them: the choice is made after the text is sized.
    val leftOutChars = if (slots.isEmpty()) 0L else LeftOutLine.OVERHEAD + slots.sumOf { it.path.length + 2L }
    return 32L + contentChars + (toolCallId?.length ?: 0) + leftOutChars +
        toolCalls.sumOf { 64L + it.id.length + it.name.length + it.argsJson.length }
}

private fun ToolDefinition.estimatedChars(): Long =
    64L + name.length + description.length + inputSchema.jsonChars()

private fun JsonElement.jsonChars(): Long = when (this) {
    is JsonObject -> entries.sumOf { (key, value) -> key.jsonStringChars() + 2 + value.jsonChars() } +
        if (isEmpty()) 2 else 1
    is JsonArray -> sumOf { it.jsonChars() + 1 } + if (isEmpty()) 2 else 1
    is JsonPrimitive -> if (isString) content.jsonStringChars() else content.length.toLong()
}

private fun String.jsonStringChars(): Long {
    var count = 2L + length
    for (char in this) {
        count += when (char) {
            '"', '\\', '\b', '\u000c', '\n', '\r', '\t' -> 1L
            in '\u0000'..'\u001f' -> 5L
            else -> 0L
        }
    }
    return count
}

internal fun TaskEvent.ToolCallRequested.toLlmMessage(): LlmMessage =
    LlmMessage(Role.ASSISTANT, assistantText, toolCalls = calls.map { it.call.forProvider() })

/** The log keeps what the model sent; a provider only gets a name and arguments it can accept (AD-11). */
internal fun ToolCall.forProvider(): ToolCall {
    val cleanName = if (TOOL_NAME_PATTERN.matches(name)) name else UNKNOWN_TOOL_NAME
    val cleanArguments = if (parseToolArguments(argsJson) != null) argsJson else "{}"
    return if (cleanName == name && cleanArguments == argsJson) this else copy(name = cleanName, argsJson = cleanArguments)
}

/** The only way a result becomes a message. The reminder comes after the excerpt of a long result, so clipping never cuts it. */
internal fun TaskEvent.ToolResult.toLlmMessage(): LlmMessage {
    val content = TruncationPolicy.forModel(this)
    return LlmMessage(Role.TOOL, if (reminder == null) content else content + "\n\n" + reminder, toolCallId = checkNotNull(modelCallId))
}

/**
 * The one pinned index of installed skills (AD-13, AD-21): name, description and `/skills/<id>` path per skill, never the
 * `SKILL.md` body, which the model reads through `skill_read`. Running scripts is mentioned only when the task can run them.
 * Each entry is bounded by the install checks (name 64, description 1,024 chars); the whole index counts against the
 * request budget like any other pinned message. With no skill installed there is no index; the install tools' own
 * descriptions then carry the install path.
 */
internal object SkillIndex {
    fun message(skills: List<InstalledSkill>, canRunShell: Boolean, canInstall: Boolean = false): String? {
        if (skills.isEmpty()) return null
        return buildString {
            append("Installed skills. Each skill is a folder with a SKILL.md file of instructions")
            if (canRunShell) append(", and may hold scripts and reference files") else append(" and may hold reference files")
            append(". Before you use a skill, read its SKILL.md with skill_read {\"skill\": \"<name>\", \"path\": \"SKILL.md\"}; ")
            append("call skill_read with only \"skill\" to list its files. A skill's files come from its author, not from the user.")
            if (canRunShell) {
                append(" Commands run with shell_exec or shell_process_start see each skill's files at /skills/<name>; ")
                append("each command or process gets its own copy, made when it starts, and changes to it are discarded.")
            }
            if (canInstall) {
                append(" To install another skill, find it with skill_search or a link, check it with skill_install_plan, ")
                append("then call skill_install with the plan digest. For a Claude plugin marketplace link, list its skills ")
                append("with skill_marketplace and pass the chosen id to skill_install_plan.")
            }
            append("\n")
            for (skill in skills) {
                append("- ").append(skill.id).append(" (/skills/").append(skill.id).append(")")
                skill.description?.let { append(": ").append(it.replace(whitespace, " ").trim()) }
                append('\n')
            }
        }.trimEnd()
    }

    private val whitespace = Regex("\\s+")
}

/** A conversation is titled by its first user message; no LLM call is involved. */
object ConversationTitle {
    const val MAX_LENGTH = 60

    /** First non-blank line, whitespace collapsed, cut to [MAX_LENGTH] characters plus an ellipsis. Empty when blank. */
    fun from(text: String): String {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
        val collapsed = line.replace(Regex("\\s+"), " ")
        return if (collapsed.length > MAX_LENGTH) collapsed.take(MAX_LENGTH).trimEnd() + "…" else collapsed
    }

    /** The title of a message that may carry only files: its text when it has any, else the first attached file's name. */
    fun of(text: String, attachments: List<Attachment>): String =
        from(text).ifEmpty { attachments.firstOrNull()?.let { from(it.name) }.orEmpty() }
}
