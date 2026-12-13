package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.core.AttachmentLimits
import dev.lusalhi.lumynoid.core.MediaTypes
import dev.lusalhi.lumynoid.core.StagedAttachment
import dev.lusalhi.lumynoid.core.StagedImage
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/** A picked file was refused before it was kept. */
internal class StagingRefused(val tooBig: Boolean) : Exception()

/**
 * Where picked files wait before a message is accepted (AD-33): `attachments/<runId>/` in the cache folder, one opaque file
 * name each, so the name the picker gave never becomes a path. Nothing here is a permission or a shared folder. A start sweep
 * deletes the folders of earlier runs and never this run's.
 */
internal class AttachmentStaging(
    private val cacheRoot: File,
    private val runId: String = UUID.randomUUID().toString(),
    /** Makes the copy of a picture that models get; decoding needs Android, so tests bring their own. */
    private val pictures: PictureCopier = ImageCopy,
) {
    private val parent get() = File(cacheRoot, FOLDER)
    private val folder get() = File(parent, runId)

    /**
     * Copies [input] into the staging folder and returns the staged file. It counts the bytes it reads and stops one byte past
     * the limit, because a provider's reported size may be false or missing. A refusal or a failure leaves no partial file.
     * Blocking: never call it on the main thread.
     */
    fun copy(input: InputStream, name: String, declaredType: String?): StagedAttachment {
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw IOException("The staging folder could not be made")
        val file = File(folder, UUID.randomUUID().toString())
        var kept = false
        try {
            var size = 0L
            file.outputStream().use { out ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    size += read
                    if (size > AttachmentLimits.MAX_FILE_BYTES) throw StagingRefused(tooBig = true)
                    out.write(buffer, 0, read)
                }
            }
            val byName = MediaTypes.forName(name)
            val type = if (byName != MediaTypes.UNKNOWN) byName else MediaTypes.clean(declaredType)
            kept = true
            return StagedAttachment(name, type, size, file.absolutePath, pictureOf(file, type))
        } finally {
            if (!kept) file.delete()
        }
    }

    /** The copy a model gets of a picture, or null for a file that is no picture or cannot be decoded: it is then attached as a file only. */
    private fun pictureOf(original: File, mediaType: String): StagedImage? {
        if (!ImageCopy.isPicture(mediaType)) return null
        val target = File(folder, UUID.randomUUID().toString())
        val image = try {
            pictures.copy(original, target)?.takeIf { it.width > 0 && it.height > 0 && it.size > 0 }
        } catch (_: Exception) {
            null
        }
        // A copy that was refused or failed leaves nothing in the cache, whatever the copier wrote before.
        if (image == null) target.delete()
        return image
    }

    /** Deletes one staged file and the copy made of it. A file that is already gone is fine. */
    fun delete(file: StagedAttachment) {
        deleteOwn(File(file.location))
        file.image?.let { deleteOwn(File(it.location)) }
    }

    /** Deletes only the copy a model gets, once the message that holds it was accepted: the original went to the workspace. */
    fun deleteImage(file: StagedAttachment) {
        file.image?.let { deleteOwn(File(it.location)) }
    }

    // Only a file of this run's own folder is ever deleted here.
    private fun deleteOwn(staged: File) {
        if (staged.parentFile?.canonicalFile == folder.canonicalFile) staged.delete()
    }

    /** Deletes the staging folders of earlier runs. */
    fun sweepEarlierRuns() {
        parent.listFiles()?.forEach { if (it.name != runId) it.deleteRecursively() }
    }

    private companion object {
        const val FOLDER = "attachments"
        const val BUFFER = 64 * 1024
    }
}

/**
 * The files of a chip list after [picked] files were offered, keeping the first ones up to the limit of a message (AD-33): the
 * chips already waiting count, and files over the limit are left out. Returns how many of [picked] fit.
 */
internal fun attachmentRoom(waiting: Int, picked: Int): Int =
    (AttachmentLimits.MAX_FILES - waiting).coerceAtLeast(0).coerceAtMost(picked)

/** The waiting files of every composer, keyed by its composer key: a chat has its own, and switching chats shows only that chat's. */
internal typealias ComposerFiles = Map<String, List<StagedAttachment>>

internal fun ComposerFiles.with(key: String, file: StagedAttachment): ComposerFiles = this + (key to this[key].orEmpty() + file)

/** The list without [files]; a composer left with none has no entry. */
internal fun ComposerFiles.without(key: String, files: List<StagedAttachment>): ComposerFiles {
    val waiting = this[key].orEmpty().filter { it !in files }
    return if (waiting.isEmpty()) this - key else this + (key to waiting)
}

/** Deletes what earlier runs left in `cache/export/`: a share folder or a crash report copy, but never what this run made. */
internal fun sweepExports(exportDir: File, runStartedAtMillis: Long) {
    exportDir.listFiles()?.forEach { if (it.lastModified() < runStartedAtMillis) it.deleteRecursively() }
}
