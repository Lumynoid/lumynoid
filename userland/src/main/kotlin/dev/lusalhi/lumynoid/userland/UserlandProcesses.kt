package dev.lusalhi.lumynoid.userland

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
 * were dropped, a marker line with their count sits between the two parts.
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
    val marker = if (omitted > 0) "\n[... $omitted bytes of output omitted ...]\n" else ""
    // Decode once when nothing was dropped, so a character split across the head/tail boundary stays whole.
    if (omitted == 0L) return (head.copyOf(headLength) + tail).decodeToString()
    return head.decodeToString(0, headLength) + marker + tail.decodeToString()
}

internal sealed interface ProcessResult {
    data class Exited(val code: Int, val output: String) : ProcessResult
    data object Deadline : ProcessResult
}

internal class UserlandProcesses(private val supervisor: Path) {
    private val active = mutableMapOf<String, MutableSet<Session>>()

    inner class Session internal constructor(
        private val taskId: String,
        private val process: Process,
        private val afterExit: () -> Unit,
    ) {
        private var closed = false

        /** [outputLimit] null keeps all output; otherwise only its head and tail, with the rest still read until EOF. */
        suspend fun await(timeoutMillis: Long, outputLimit: OutputLimit? = null): ProcessResult = coroutineScope {
            val output = async(Dispatchers.IO) {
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

        suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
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
