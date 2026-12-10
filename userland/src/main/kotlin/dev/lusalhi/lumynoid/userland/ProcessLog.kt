package dev.lusalhi.lumynoid.userland

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING

/** What [ProcessLog.read] found: [bytes] cover the absolute offsets `[start, next)`; [droppedBefore] is the first offset still kept. */
internal class LogChunk(val bytes: ByteArray, val start: Long, val next: Long, val droppedBefore: Long)

/**
 * One background process's output: stdout and stderr in one file that keeps the last [capacity] bytes (AD-29). The file is a
 * ring: the byte at absolute offset `n` (counted from the process start) sits at `n % capacity`, so a write costs only its own
 * size and the oldest bytes are overwritten once the log is full. Offsets given to [read] and returned from it are absolute.
 */
internal class ProcessLog(private val path: Path, private val capacity: Int = CAPACITY) {
    private var writer: FileChannel? = FileChannel.open(path, CREATE, WRITE, TRUNCATE_EXISTING)
    private var total = 0L

    init {
        require(capacity > 0)
    }

    /** The number of bytes the process has written so far. */
    val size: Long get() = synchronized(this) { total }

    /** Appends [length] bytes of [buffer]; a write after [closeWriter] is dropped. */
    fun append(buffer: ByteArray, offset: Int, length: Int) {
        synchronized(this) {
            val channel = writer ?: return
            // Only the last `capacity` bytes of a larger write can survive.
            val skipped = maxOf(0, length - capacity)
            total += skipped
            var from = offset + skipped
            var remaining = length - skipped
            while (remaining > 0) {
                val position = (total % capacity).toInt()
                val count = minOf(remaining, capacity - position)
                writeFully(channel, ByteBuffer.wrap(buffer, from, count), position.toLong())
                total += count
                from += count
                remaining -= count
            }
        }
    }

    /** Stops writing and releases the file handle; the data stays readable until [delete]. */
    fun closeWriter() = synchronized(this) {
        runCatching { writer?.close() }
        writer = null
    }

    fun delete() {
        closeWriter()
        runCatching { Files.deleteIfExists(path) }
    }

    /**
     * Up to [limit] bytes from absolute [offset], or the last [limit] bytes when it is null. An offset before the first kept
     * byte starts there, and one past the end gives an empty chunk at the end. The chunk never starts or ends inside a UTF-8
     * character: a start inside one moves on past it, and an end inside one stops before it (the rest comes with the next read).
     */
    fun read(offset: Long?, limit: Int): LogChunk = synchronized(this) {
        val available = total
        val dropped = maxOf(0L, total - capacity)
        var from = when {
            offset == null -> maxOf(dropped, available - limit)
            else -> offset.coerceIn(dropped, available)
        }
        val to = minOf(available, from + limit)
        val raw = readRange(from, (to - from).toInt())
        // A start inside a character drops its remaining bytes, so a decoder never sees half of one. The start of the stream is whole.
        var skip = 0
        if (from > 0) while (skip < minOf(3, raw.size) && raw[skip].isUtf8Continuation()) skip++
        val end = completeUtf8Length(raw, raw.size).coerceAtLeast(skip)
        from += skip
        LogChunk(raw.copyOfRange(skip, end), from, from + (end - skip), dropped)
    }

    private fun readRange(from: Long, length: Int): ByteArray {
        val result = ByteArray(length)
        if (length == 0) return result
        FileChannel.open(path, READ).use { channel ->
            var done = 0
            while (done < length) {
                val position = ((from + done) % capacity).toInt()
                val count = minOf(length - done, capacity - position)
                readFully(channel, ByteBuffer.wrap(result, done, count), position.toLong())
                done += count
            }
        }
        return result
    }

    private fun writeFully(channel: FileChannel, buffer: ByteBuffer, position: Long) {
        var at = position
        while (buffer.hasRemaining()) at += channel.write(buffer, at)
    }

    private fun readFully(channel: FileChannel, buffer: ByteBuffer, position: Long) {
        var at = position
        while (buffer.hasRemaining()) {
            val count = channel.read(buffer, at)
            if (count < 0) throw IOException("The process log is shorter than expected")
            at += count
        }
    }

    companion object {
        /** The last 1 MiB of output is kept. */
        const val CAPACITY = 1024 * 1024

        /** The most one `shell_process_logs` call returns. */
        const val READ_LIMIT = 32 * 1024
    }
}
