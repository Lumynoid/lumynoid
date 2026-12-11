package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.BackgroundProcess
import dev.lusalhi.lumynoid.core.BackgroundProcessPort
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.ProcessStatus
import dev.lusalhi.lumynoid.core.StopReason
import dev.lusalhi.lumynoid.core.UuidV7
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * Starts the process of a background command: [argv] (the whole PRoot command line is built by the runtime) in the guest
 * whose root is [root], with [binds], [environment] and the guest folder [cwd]. [afterExit] runs once when the supervisor has
 * exited. A guest keeps its own scratch folder; it never belongs to a task.
 */
internal fun interface BackgroundGuest {
    fun start(
        argv: List<String>,
        cwd: String,
        root: Path,
        binds: Map<String, String>,
        environment: Map<String, String>,
        afterExit: () -> Unit,
    ): DetachedProcess
}

/** The outcome of asking for a slot to start a process. */
internal sealed interface Reserved {
    class Ok(val reservation: Reservation) : Reserved

    /** Nothing was started; [message] says why, for the model. */
    class Refused(val message: String) : Reserved
}

/** A slot (and a declared port) held for a process that is being started. Counts toward the limit until launched or released. */
internal class Reservation(val processId: String, val conversationId: String, val port: Int?) {
    /** Set under the registry lock by a stop that arrived before the process launched; the first reason wins. */
    var stopReason: StopReason? = null
}

/**
 * The in-memory registry of background processes (AD-29). Each process runs as its own supervised PRoot session that no task
 * owns: releasing a task, `AWAITING_APPROVAL` and task cancellation never reach it. It ends by itself, by a stop request, or
 * when the app process dies (the supervisor's control pipe closes). Stopped entries and their logs stay until the app process
 * ends; only the `/tmp` and `/skills` copies are deleted when a process ends.
 *
 * At most [maxRunning] processes run at once for the whole app; the limit and a declared port are checked and reserved
 * atomically by [reserve].
 */
internal class BackgroundProcesses(
    private val logRoot: Path,
    /** Runs one watcher and one output drain per process, on blocking calls. */
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ids: IdGenerator = UuidV7,
    /** How long SIGTERM gets before the supervisor is told to SIGKILL the group. */
    private val graceMillis: Long = STOP_GRACE_MILLIS,
    private val logCapacity: Int = ProcessLog.CAPACITY,
    private val maxRunning: Int = MAX_RUNNING,
    /** Applied to a log tail before the UI sees it, so host paths never reach the screen. */
    private val redact: (String) -> String = { it },
) : BackgroundProcessPort {
    /** One process the registry knows. [status] changes only under the registry lock. */
    internal class Entry(
        val processId: String,
        val conversationId: String,
        val scope: WorkspaceScope,
        val command: String,
        val cwd: String,
        val port: Int?,
        val startedAtMillis: Long,
        val process: DetachedProcess,
        val log: ProcessLog,
        val cleanup: () -> Unit,
    ) {
        @Volatile var status: ProcessStatus = ProcessStatus.Running
        val stopReason = AtomicReference<StopReason?>(null)

        /** Set when the entry was thrown away (the task was cancelled before it got its result): it never shows up again. */
        @Volatile var dropped = false

        /** Completes once the process is reaped, its output is read to the end and the status is final. */
        val ended = CompletableDeferred<Unit>()
        var stopping: Deferred<Unit>? = null

        fun snapshot() = BackgroundProcess(processId, conversationId, scope, command, cwd, port, startedAtMillis, status)
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val reservations = LinkedHashMap<String, Reservation>()

    /** Conversations being deleted: [reserve] refuses them. Under [lock]. The delete paths lift it when they end (an app exit also clears it). */
    private val blocked = HashSet<String>()
    private val state = MutableStateFlow<List<BackgroundProcess>>(emptyList())

    override val processes: StateFlow<List<BackgroundProcess>> = state.asStateFlow()

    /**
     * Takes a slot for a process of [conversationId], or says why not: the limit counts RUNNING processes and slots being
     * started, and a [port] already declared by one of them is refused. Release the slot with [release] if nothing starts.
     */
    fun reserve(conversationId: String, port: Int?): Reserved = synchronized(lock) {
        if (conversationId in blocked) return Reserved.Refused("This chat is being deleted. Nothing was started.")
        val running = entries.values.count { it.status is ProcessStatus.Running } + reservations.size
        if (running >= maxRunning) {
            return Reserved.Refused(
                "Too many background processes: $maxRunning are already running (the limit for the whole app). " +
                    "Stop one with shell_process_stop first. Nothing was started.",
            )
        }
        if (port != null) {
            val taken = entries.values.any { it.status is ProcessStatus.Running && it.port == port } ||
                reservations.values.any { it.port == port }
            if (taken) {
                return Reserved.Refused(
                    "Port $port is already declared by another running background process. Choose another port or stop that process. Nothing was started.",
                )
            }
        }
        val reservation = Reservation(ids.next(), conversationId, port)
        reservations[reservation.processId] = reservation
        Reserved.Ok(reservation)
    }

    /** Gives back a slot that did not lead to a process. Harmless after [launch]. */
    fun release(reservation: Reservation) {
        synchronized(lock) { reservations.remove(reservation.processId) }
    }

    /**
     * Starts the process for [reservation] with [start] and makes it a RUNNING entry in the same step that frees the slot.
     * [cleanup] deletes the process's own `/tmp` and `/skills` copies; it runs when the process has ended. A failure to start
     * frees the slot and runs [cleanup] before it is thrown.
     */
    fun launch(
        reservation: Reservation,
        scope: WorkspaceScope,
        command: String,
        cwd: String,
        cleanup: () -> Unit,
        start: () -> DetachedProcess,
    ): Entry {
        var log: ProcessLog? = null
        val entry = try {
            Files.createDirectories(logRoot)
            log = ProcessLog(logRoot.resolve("${reservation.processId}.log"), logCapacity)
            Entry(
                reservation.processId, reservation.conversationId, scope, command, cwd, reservation.port,
                clock(), start(), log, cleanup,
            )
        } catch (e: Throwable) {
            log?.delete()
            release(reservation)
            runCatching(cleanup)
            throw e
        }
        val stopRequested = synchronized(lock) {
            reservations.remove(reservation.processId)
            entries[entry.processId] = entry
            publish()
            reservation.stopReason
        }
        val drain = this.scope.launch(Dispatchers.IO) { drain(entry) }
        this.scope.launch(Dispatchers.IO) { watch(entry, drain) }
        // A stop that came while this process was still being started applies to it: same SIGTERM, then SIGKILL, cycle.
        if (stopRequested != null) this.scope.launch { stopEntry(entry, stopRequested) }
        return entry
    }

    private fun drain(entry: Entry) {
        val buffer = ByteArray(8 * 1024)
        try {
            val input = entry.process.output
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                entry.log.append(buffer, 0, count)
            }
        } catch (_: IOException) {
            // The stream was closed under the reader, or broke; what was read stays in the log.
        }
    }

    /** Waits for the supervisor to reap the tree, reads the rest of the output, then makes the status final. */
    private suspend fun watch(entry: Entry, drain: Job) {
        try {
            val code = entry.process.waitFor()
            // The group is gone, so the pipe closes soon; a straggler holding it open must not keep the entry RUNNING.
            if (withTimeoutOrNull(DRAIN_WAIT_MILLIS) { drain.join() } == null) runCatching { entry.process.output.close() }
            entry.log.closeWriter()
            runCatching(entry.cleanup)
            synchronized(lock) {
                if (entry.dropped) return@synchronized
                val reason = entry.stopReason.get()
                entry.status = when {
                    reason != null -> ProcessStatus.Stopped(reason)
                    code >= SIGNAL_EXIT_BASE -> ProcessStatus.Stopped(StopReason.KILLED_BY_SYSTEM)
                    else -> ProcessStatus.Exited(code)
                }
                publish()
            }
            if (entry.dropped) entry.log.delete()
        } finally {
            entry.ended.complete(Unit)
        }
    }

    /**
     * Throws away a process whose start the caller gives up (the task was cancelled before it got the result): kills it, and
     * leaves no entry and no log. It never shows up in [processes] again.
     */
    suspend fun discard(entry: Entry) = withContext(NonCancellable + Dispatchers.IO) {
        synchronized(lock) {
            entry.dropped = true
            entries.remove(entry.processId)
            publish()
        }
        entry.process.kill()
        entry.ended.await()
        entry.log.delete()
    }

    fun find(conversationId: String, processId: String): Entry? = synchronized(lock) {
        entries[processId]?.takeIf { it.conversationId == conversationId }
    }

    fun listFor(conversationId: String): List<BackgroundProcess> = synchronized(lock) {
        entries.values.filter { it.conversationId == conversationId }.map { it.snapshot() }
    }

    override fun blockStarts(conversationId: String) {
        synchronized(lock) { blocked.add(conversationId) }
    }

    override fun unblockStarts(conversationId: String) {
        synchronized(lock) { blocked.remove(conversationId) }
    }

    override suspend fun forget(conversationId: String) {
        val gone = synchronized(lock) {
            val ended = entries.values.filter { it.conversationId == conversationId && it.status !is ProcessStatus.Running }
            ended.forEach { entries.remove(it.processId) }
            if (ended.isNotEmpty()) publish()
            ended
        }
        if (gone.isEmpty()) return
        withContext(NonCancellable + Dispatchers.IO) { gone.forEach { it.log.delete() } }
    }

    override suspend fun logTail(conversationId: String, processId: String): String? {
        val entry = find(conversationId, processId) ?: return null
        return withContext(Dispatchers.IO) {
            try {
                redact(entry.log.read(null, LOG_TAIL_BYTES).bytes.decodeToString())
            } catch (_: IOException) {
                // A poll can race forget deleting the file.
                null
            }
        }
    }

    override suspend fun stop(processId: String, reason: StopReason) {
        val entry = synchronized(lock) {
            reservations[processId]?.let { if (it.stopReason == null) it.stopReason = reason }
            entries[processId]
        } ?: return
        stopEntry(entry, reason)
    }

    override suspend fun stopAll(reason: StopReason) = stopMatching(reason) { true }

    override suspend fun stopFor(conversationId: String, reason: StopReason) =
        stopMatching(reason) { it == conversationId }

    private suspend fun stopMatching(reason: StopReason, matches: (conversationId: String) -> Boolean) {
        val running = synchronized(lock) {
            // A start that holds a slot but has not launched yet is stopped as soon as it launches.
            reservations.values.filter { matches(it.conversationId) && it.stopReason == null }.forEach { it.stopReason = reason }
            entries.values.filter { it.status is ProcessStatus.Running && matches(it.conversationId) }
        }
        // Together, so the grace period is spent once and not once per process.
        coroutineScope { running.map { async { stopEntry(it, reason) } }.awaitAll() }
    }

    /**
     * SIGTERM to the process group, SIGKILL after the grace period. One cycle runs per process: a second stop waits for it and
     * the first reason stands. A process that already ended is left alone.
     */
    suspend fun stopEntry(entry: Entry, reason: StopReason) = withContext(NonCancellable) {
        val cycle = synchronized(lock) {
            if (entry.status !is ProcessStatus.Running) return@synchronized null
            entry.stopReason.compareAndSet(null, reason)
            entry.stopping ?: scope.async(Dispatchers.IO) { terminateThenKill(entry) }.also { entry.stopping = it }
        }
        cycle?.await()
        Unit
    }

    private suspend fun terminateThenKill(entry: Entry) {
        entry.process.terminate()
        if (withTimeoutOrNull(graceMillis) { entry.ended.await() } == null) {
            entry.process.kill()
            entry.ended.await()
        }
    }

    private fun publish() {
        state.value = entries.values.map { it.snapshot() }
    }

    companion object {
        const val MAX_RUNNING = 5
        const val STOP_GRACE_MILLIS = 5_000L
        private const val DRAIN_WAIT_MILLIS = 2_000L

        /** How much of a process's output the UI shows. */
        const val LOG_TAIL_BYTES = 8 * 1024

        /** The supervisor reports a signal death as 128 plus the signal. */
        private const val SIGNAL_EXIT_BASE = 128
    }
}
