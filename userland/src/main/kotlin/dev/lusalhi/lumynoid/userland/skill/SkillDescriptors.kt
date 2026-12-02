package dev.lusalhi.lumynoid.userland.skill

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class SkillWorkerFailure(message: String) : IOException(message)

internal class SkillDescriptors : Closeable {
    private val owned = ArrayList<ParcelFileDescriptor>()

    fun own(descriptor: ParcelFileDescriptor): ParcelFileDescriptor = descriptor.also { owned += it }

    fun pipe(): Array<ParcelFileDescriptor> = ParcelFileDescriptor.createPipe().also { pair -> pair.forEach { own(it) } }

    fun stage(cache: File, source: InputStream?, limit: Int, label: String, invocation: CoroutineContext): ParcelFileDescriptor {
        invocation.ensureActive()
        val path = File.createTempFile("skill-", ".snapshot", cache)
        var linked = true
        try {
            FileOutputStream(path).use { writer ->
                val reader = own(ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY))
                // No path survives staging, and the writer is closed before returning the reader.
                linked = !path.delete()
                if (linked) throw SkillWorkerFailure("Could not unlink a skill staging file")
                if (source != null) {
                    val buffer = ByteArray(BUFFER_SIZE)
                    var copied = 0
                    while (true) {
                        invocation.ensureActive()
                        val count = source.read(buffer)
                        if (count < 0) break
                        if (count == 0) throw SkillWorkerFailure("Could not read $label")
                        if (count > limit - copied) throw SkillWorkerFailure("$label exceeds ${limit / 1024} KiB")
                        writer.write(buffer, 0, count)
                        copied += count
                    }
                }
                return reader
            }
        } finally {
            if (linked) path.delete()
        }
    }

    override fun close() {
        for (index in owned.indices.reversed()) owned[index].closeQuietly()
    }
}

internal fun ParcelFileDescriptor.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
        // The descriptor is no longer owned even if close reported an error.
    }
}

/** Only the app ends are nonblocking, so a stuck worker cannot strand an app I/O coroutine. */
internal class SkillPipe(descriptor: ParcelFileDescriptor) {
    private val fd = descriptor.fileDescriptor
    private val poll = StructPollfd().also { it.fd = fd }
    private val pollSet = arrayOf(poll)

    init {
        val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
        Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
    }

    suspend fun read(buffer: ByteArray): Int = io(OsConstants.POLLIN) { Os.read(fd, buffer, 0, buffer.size) }

    suspend fun write(buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            offset += io(OsConstants.POLLOUT) { Os.write(fd, buffer, offset, buffer.size - offset) }
        }
    }

    private suspend inline fun io(events: Int, operation: () -> Int): Int {
        val context = currentCoroutineContext()
        poll.events = events.toShort()
        while (true) {
            context.ensureActive()
            try {
                if (Os.poll(pollSet, POLL_MS) != 0) return operation()
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.EAGAIN && error.errno != OsConstants.EINTR) throw error
            }
        }
    }
}

internal suspend fun captureSkillOutput(pipe: SkillPipe): String {
    val retained = ByteArray(MAX_OUTPUT)
    val buffer = ByteArray(BUFFER_SIZE)
    var size = 0
    var truncated = false
    while (true) {
        val count = pipe.read(buffer)
        if (count == 0) break
        val keep = minOf(count, retained.size - size)
        if (keep != 0) buffer.copyInto(retained, size, 0, keep)
        size += keep
        truncated = truncated || keep < count
    }
    val output = String(retained, 0, size, Charsets.UTF_8)
    return if (truncated) "$output\n[Skill output truncated]" else output
}

internal suspend fun relaySkillRequests(request: SkillPipe, reply: SkillPipe, broker: (suspend (String) -> String)?) {
    val frame = ByteArray(MAX_FRAME - 1)
    val buffer = ByteArray(BUFFER_SIZE)
    val decoder = Charsets.UTF_8.newDecoder()
    var size = 0
    var count = 0
    while (true) {
        val received = request.read(buffer)
        if (received == 0) {
            if (size != 0) throw SkillWorkerFailure("Incomplete skill broker request frame")
            return
        }
        var start = 0
        for (index in 0 until received) {
            if (buffer[index] != LF) continue
            size = appendFrame(frame, size, buffer, start, index)
            if (++count > MAX_EXCHANGES) throw SkillWorkerFailure("Skill broker exceeded $MAX_EXCHANGES requests")
            if (broker == null) {
                reply.write(OFFLINE_DENIAL_FRAME)
            } else {
                val message = try {
                    decoder.decode(ByteBuffer.wrap(frame, 0, size)).toString()
                } catch (_: CharacterCodingException) {
                    null
                }
                if (message == null) {
                    reply.write(INVALID_UTF8_FRAME)
                } else {
                    currentCoroutineContext().ensureActive()
                    val response = try {
                        broker(message)
                    } catch (_: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        throw SkillWorkerFailure("Skill broker cancelled a request")
                    }
                    reply.writeResponse(response)
                }
            }
            size = 0
            start = index + 1
        }
        size = appendFrame(frame, size, buffer, start, received)
    }
}

private suspend fun SkillPipe.writeResponse(response: String) {
    val encoded = if (response.length < MAX_FRAME && '\n' !in response && '\r' !in response) {
        response.toByteArray(Charsets.UTF_8)
    } else null
    if (encoded == null || encoded.isEmpty() || encoded.size >= MAX_FRAME) {
        write(INVALID_REPLY_FRAME)
    } else {
        write(encoded)
        write(LINE_END)
    }
}

private fun appendFrame(frame: ByteArray, size: Int, buffer: ByteArray, start: Int, end: Int): Int {
    val length = end - start
    if (length > frame.size - size) throw SkillWorkerFailure("Skill broker request exceeds 64 KiB")
    if (length != 0) buffer.copyInto(frame, size, start, end)
    return size + length
}

private const val BUFFER_SIZE = 8192
private const val MAX_OUTPUT = 32 * 1024
private const val MAX_FRAME = 64 * 1024
private const val MAX_EXCHANGES = 64
private const val POLL_MS = 50
private const val LF: Byte = 10
private val LINE_END = byteArrayOf(LF)
private val OFFLINE_DENIAL_FRAME = "{\"ok\":false,\"error\":\"Network is unavailable during offline skill installation\"}\n".toByteArray()
private val INVALID_UTF8_FRAME = "{\"ok\":false,\"error\":\"Invalid UTF-8 skill broker request\"}\n".toByteArray()
private val INVALID_REPLY_FRAME = "{\"ok\":false,\"error\":\"Invalid or oversized skill broker response\"}\n".toByteArray()
