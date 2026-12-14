package dev.lusalhi.lumynoid.userland

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path

/** Keeps the first [headBytes] and last [tailBytes] of a program's output; the middle is dropped but still read. */
internal data class OutputLimit(val headBytes: Int, val tailBytes: Int) {
    init {
        require(headBytes >= 0 && tailBytes >= 0)
    }
}

/**
 * Reads [input] to EOF so the writer never blocks on a full pipe, keeping only the head and tail of what it wrote. When bytes
 * were dropped, a marker line with their count sits between the two parts, and neither part ends inside a UTF-8 character.
 */
internal fun readLimited(input: InputStream, limit: OutputLimit): String {
    val head = ByteArray(limit.headBytes)
    var headLength = 0
    val ring = ByteArray(limit.tailBytes)
    var ringLength = 0
    var ringNext = 0
    var total = 0L
    val buffer = ByteArray(8 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        var offset = 0
        if (headLength < head.size) {
            offset = minOf(count, head.size - headLength)
            System.arraycopy(buffer, 0, head, headLength, offset)
            headLength += offset
        }
        if (ring.isEmpty()) continue
        for (index in offset until count) {
            ring[ringNext] = buffer[index]
            ringNext = (ringNext + 1) % ring.size
            if (ringLength < ring.size) ringLength++
        }
    }
    val omitted = total - headLength - ringLength
    val tailStart = (ringNext - ringLength + ring.size) % maxOf(ring.size, 1)
    val tail = ByteArray(ringLength) { ring[(tailStart + it) % ring.size] }
    // Decode once when nothing was dropped, so a character split across the head/tail boundary stays whole.
    if (omitted == 0L) return (head.copyOf(headLength) + tail).decodeToString()
    // A cut inside a character drops the whole character, so the count covers it too.
    val headEnd = completeUtf8Length(head, headLength)
    var tailBegin = 0
    while (tailBegin < minOf(3, tail.size) && tail[tailBegin].isUtf8Continuation()) tailBegin++
    val dropped = omitted + (headLength - headEnd) + tailBegin
    return head.decodeToString(0, headEnd) + "\n[... $dropped bytes of output omitted ...]\n" + tail.decodeToString(tailBegin)
}

internal fun Byte.isUtf8Continuation() = toInt() and 0xC0 == 0x80

/** The most bytes of a UTF-8 character after its first. */
internal const val MAX_CONTINUATION = 3

/** [length], less a final character of [bytes] that is cut off before its last byte. */
internal fun completeUtf8Length(bytes: ByteArray, length: Int): Int {
    var lead = length - 1
    while (lead >= 0 && length - lead < 4 && bytes[lead].isUtf8Continuation()) lead--
    if (lead < 0) return length
    val first = bytes[lead].toInt() and 0xFF
    // Bytes that never start a character (binary output) count as one and stay for the decoder.
    val size = when (first) {
        in 0xC2..0xDF -> 2
        in 0xE0..0xEF -> 3
        in 0xF0..0xF4 -> 4
        else -> 1
    }
    return if (lead + size > length) lead else length
}

internal sealed interface ProcessResult {
    data class Exited(val code: Int, val output: String) : ProcessResult
    data object Deadline : ProcessResult
}

/**
 * A process under its own supervisor that no task owns (AD-29): the app keeps its handle, drains [output] and stops it. It is
 * not in the per-task map, so releasing a task never touches it. It still dies with the app: the supervisor reads the control
 * pipe, and the pipe closes when the app does.
 */
internal interface DetachedProcess {
    /** stdout and stderr together. Read it for the whole life of the process, or the process blocks on a full pipe. */
    val output: InputStream

    /** Blocks until the supervisor has killed and reaped everything and returns its exit code (128 + signal for a signal death). */
    fun waitFor(): Int

    /** Asks the supervisor to send SIGTERM to the process group; it keeps watching. A process that already ended is ignored. */
    fun terminate()

    /** Ends the supervisor's watch: it kills the whole group with SIGKILL, reaps it and exits. Blocks until then. */
    fun kill()
}

internal class UserlandProcesses(
    private val supervisor: Path,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val active = mutableMapOf<String, MutableSet<Session>>()

    inner class Session internal constructor(
        private val taskId: String,
        private val process: Process,
        private val afterExit: () -> Unit,
    ) {
        private var closed = false

        /** [outputLimit] null keeps all output; otherwise only its head and tail, with the rest still read until EOF. */
        suspend fun await(timeoutMillis: Long, outputLimit: OutputLimit? = null): ProcessResult = coroutineScope {
            val output = async(io) {
                process.inputStream.use { stream ->
                    if (outputLimit == null) stream.bufferedReader().readText() else readLimited(stream, outputLimit)
                }
            }
            try {
                val code = withTimeoutOrNull(timeoutMillis) {
                    while (process.isAlive) delay(25)
                    process.exitValue()
                }
                if (code == null) return@coroutineScope ProcessResult.Deadline
                ProcessResult.Exited(code, output.await())
            } finally {
                close()
            }
        }

        suspend fun close() = withContext(NonCancellable + io) {
            synchronized(this@Session) {
                if (closed) return@synchronized
                runCatching { process.outputStream.close() }
                // The supervisor exits only after killing and reaping its children.
                process.waitFor()
                try {
                    afterExit()
                } finally {
                    closed = true
                    synchronized(active) {
                        active[taskId]?.let { sessions ->
                            sessions.remove(this@Session)
                            if (sessions.isEmpty()) active.remove(taskId)
                        }
                    }
                }
            }
        }
    }

    fun start(
        taskId: String,
        argv: List<String>,
        directory: Path,
        environment: Map<String, String>,
        afterExit: () -> Unit = {},
    ): Session = synchronized(active) {
        val process = ProcessBuilder(listOf(supervisor.toString()) + argv)
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .apply {
                environment().clear()
                environment().putAll(environment)
            }
            .start()
        Session(taskId, process, afterExit).also { active.getOrPut(taskId, ::mutableSetOf).add(it) }
    }

    /** Starts [argv] under a supervisor that belongs to no task; [afterExit] runs once, after the supervisor has exited. */
    fun startDetached(
        argv: List<String>,
        directory: Path,
        environment: Map<String, String>,
        afterExit: () -> Unit,
    ): DetachedProcess {
        val process = ProcessBuilder(listOf(supervisor.toString()) + argv)
            .directory(directory.toFile())
            .redirectErrorStream(true)
            .apply {
                environment().clear()
                environment().putAll(environment)
            }
            .start()
        return object : DetachedProcess {
            private var finished = false

            override val output: InputStream get() = process.inputStream

            override fun waitFor(): Int {
                val code = process.waitFor()
                finish()
                return code
            }

            override fun terminate() {
                try {
                    process.outputStream.run {
                        write(1)
                        flush()
                    }
                } catch (_: IOException) {
                    // The supervisor already exited.
                }
            }

            override fun kill() {
                runCatching { process.outputStream.close() }
                // The supervisor exits only after killing and reaping its children.
                process.waitFor()
                finish()
            }

            private fun finish() {
                synchronized(this) {
                    if (finished) return
                    finished = true
                }
                afterExit()
            }
        }
    }

    suspend fun run(
        taskId: String,
        argv: List<String>,
        directory: Path,
        environment: Map<String, String>,
        timeoutMillis: Long,
    ): ProcessResult = start(taskId, argv, directory, environment).await(timeoutMillis)

    suspend fun release(taskId: String) {
        val sessions = synchronized(active) { active[taskId]?.toList().orEmpty() }
        var failure: Exception? = null
        for (session in sessions) {
            try {
                session.close()
            } catch (e: Exception) {
                if (failure == null) failure = e
                else if (failure !== e) failure.addSuppressed(e)
            }
        }
        failure?.let { throw it }
    }
}
