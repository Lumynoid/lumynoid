package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.Attachment
import dev.lusalhi.lumynoid.core.AttachmentFailure
import dev.lusalhi.lumynoid.core.AttachmentException
import dev.lusalhi.lumynoid.core.AttachmentLimits
import dev.lusalhi.lumynoid.core.AttachmentPort
import dev.lusalhi.lumynoid.core.MediaTypes
import dev.lusalhi.lumynoid.core.PlacedAttachment
import dev.lusalhi.lumynoid.core.StagedAttachment
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes

/**
 * One safe file name out of whatever a picker called a file (AD-33). The result is a single path segment of at most
 * [MAX_BYTES] UTF-8 bytes, also with a `-2`, `-3` suffix, that keeps a short extension.
 */
internal class AttachmentName private constructor(private val stem: String, private val extension: String) {
    /** The name for the [attempt]th try: the clean name first, then `-2`, `-3` before the extension. */
    fun candidate(attempt: Int): String {
        require(attempt >= 1)
        val suffix = if (attempt == 1) "" else "-$attempt"
        return clip(stem, MAX_BYTES - utf8Bytes(extension) - utf8Bytes(suffix)) + suffix + extension
    }

    companion object {
        const val MAX_BYTES = 255
        const val FALLBACK = "attachment"
        private const val MAX_EXTENSION_BYTES = 32

        fun of(raw: String?): AttachmentName {
            val last = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\')
            val kept = StringBuilder()
            last.codePoints().forEach { point ->
                if (Character.getType(point).toByte() !in dropped) kept.appendCodePoint(point)
            }
            val clean = kept.toString().trim().trimStart('.').trim().ifEmpty { FALLBACK }
            val dot = clean.lastIndexOf('.')
            if (dot > 0 && dot < clean.lastIndex && utf8Bytes(clean.substring(dot)) <= MAX_EXTENSION_BYTES) {
                return AttachmentName(clean.substring(0, dot), clean.substring(dot))
            }
            return AttachmentName(clean, "")
        }

        private val dropped = setOf(
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            Character.PRIVATE_USE, Character.SURROGATE, Character.UNASSIGNED,
        )

        private fun utf8Bytes(text: String): Int = text.toByteArray(Charsets.UTF_8).size

        /** The longest start of [text] within [limit] UTF-8 bytes that does not cut a character. */
        private fun clip(text: String, limit: Int): String {
            var bytes = 0
            var end = 0
            while (end < text.length) {
                val point = text.codePointAt(end)
                val size = utf8Bytes(String(Character.toChars(point)))
                if (bytes + size > limit) break
                bytes += size
                end += Character.charCount(point)
            }
            return text.substring(0, end)
        }
    }
}

/**
 * Moves staged files into `attachments/` of a workspace and back (AD-33). It works without the Linux runtime. A target is made
 * with an exclusive create that never follows a link, and the staged file is renamed over that empty file, so nothing that
 * exists is replaced even while a program writes in the same workspace; `attachments` itself must be a real folder.
 */
internal class Attachments(
    private val directories: WorkspaceDirectories,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AttachmentPort {
    override suspend fun place(scope: WorkspaceScope, files: List<StagedAttachment>): List<PlacedAttachment> =
        withContext(NonCancellable + io) {
            WorkspaceWriteLock.mutex.withLock { placeLocked(scope, files) }
        }

    override suspend fun giveBack(scope: WorkspaceScope, placed: List<PlacedAttachment>) {
        withContext(NonCancellable + io) {
            WorkspaceWriteLock.mutex.withLock { giveBackLocked(scope, placed) }
        }
    }

    private fun placeLocked(scope: WorkspaceScope, files: List<StagedAttachment>): List<PlacedAttachment> {
        if (files.size > AttachmentLimits.MAX_FILES) throw AttachmentException(AttachmentFailure.TOO_MANY, "Too many files.")
        val sizes = files.map(::stagedSize)
        val folder = attachmentsFolder(scope)
        val done = ArrayList<Pair<PlacedAttachment, Path>>()
        try {
            files.forEachIndexed { index, staged ->
                val (target, name) = reserve(folder, staged.name)
                try {
                    Files.move(Paths.get(staged.location), target, ATOMIC_MOVE)
                } catch (e: IOException) {
                    discardEmpty(target)
                    throw e
                }
                val mediaType = MediaTypes.forName(name).takeIf { it != MediaTypes.UNKNOWN } ?: MediaTypes.clean(staged.mediaType)
                val attachment = Attachment("${AttachmentLimits.FOLDER}/$name", mediaType, sizes[index])
                done += PlacedAttachment(attachment, staged) to target
            }
        } catch (e: Exception) {
            for ((placed, target) in done.asReversed()) putBack(target, placed.staged)
            if (e is AttachmentException) throw e
            throw AttachmentException(AttachmentFailure.FAILED, "The files could not be attached.")
        }
        return done.map { it.first }
    }

    /** The size of a staged file, which must be a regular file of the app's own staging folder within the limit. */
    private fun stagedSize(staged: StagedAttachment): Long {
        val attributes = try {
            Files.readAttributes(Paths.get(staged.location), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: IOException) {
            throw AttachmentException(AttachmentFailure.UNREADABLE, "A picked file could not be read.")
        }
        if (!attributes.isRegularFile) throw AttachmentException(AttachmentFailure.UNREADABLE, "A picked file could not be read.")
        if (attributes.size() > AttachmentLimits.MAX_FILE_BYTES) throw AttachmentException(AttachmentFailure.TOO_BIG, "A file is too big.")
        return attributes.size()
    }

    /** `attachments` of the scope's workspace, made if missing; a link or a file in its place is refused before anything is written. */
    private fun attachmentsFolder(scope: WorkspaceScope): Path {
        val folder = try {
            directories.files(scope).resolve(AttachmentLimits.FOLDER)
        } catch (_: IOException) {
            throw AttachmentException(AttachmentFailure.FAILED, "The workspace is not available.")
        } catch (_: IllegalArgumentException) {
            throw AttachmentException(AttachmentFailure.FAILED, "The workspace is not available.")
        }
        try {
            Files.createDirectory(folder)
        } catch (_: FileAlreadyExistsException) {
            if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) {
                throw AttachmentException(AttachmentFailure.NOT_A_FOLDER, "The attachments path is not a folder.")
            }
        } catch (_: IOException) {
            throw AttachmentException(AttachmentFailure.FAILED, "The attachments folder could not be made.")
        }
        return folder
    }

    /** Takes the first free name by an exclusive create that never follows a link; the empty file is the target the rename covers. */
    private fun reserve(folder: Path, pickedName: String): Pair<Path, String> {
        val name = AttachmentName.of(pickedName)
        for (attempt in 1..MAX_ATTEMPTS) {
            val candidate = name.candidate(attempt)
            val target = folder.resolve(candidate)
            try {
                Files.newByteChannel(target, CREATE_NEW, WRITE, NOFOLLOW_LINKS).close()
                return target to candidate
            } catch (_: FileAlreadyExistsException) {
                continue
            } catch (_: IOException) {
                throw AttachmentException(AttachmentFailure.FAILED, "The files could not be attached.")
            }
        }
        throw AttachmentException(AttachmentFailure.FAILED, "Too many files of the same name.")
    }

    /** Removes the empty file [reserve] made, but never anything else that took its place. */
    private fun discardEmpty(target: Path) {
        try {
            val attributes = Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (attributes.isRegularFile && attributes.size() == 0L) Files.deleteIfExists(target)
        } catch (_: IOException) {
            // Nothing more can be done for it.
        }
    }

    /** Returns one placed file to its staged location; when that fails the file is deleted, so none is left in the workspace. */
    private fun putBack(target: Path, staged: StagedAttachment) {
        try {
            val attributes = Files.readAttributes(target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile) return
            try {
                Files.move(target, Paths.get(staged.location), ATOMIC_MOVE)
            } catch (_: IOException) {
                Files.deleteIfExists(target)
            }
        } catch (_: IOException) {
            // Already gone.
        }
    }

    private fun giveBackLocked(scope: WorkspaceScope, placed: List<PlacedAttachment>) {
        val folder = try {
            directories.existingFiles(scope)?.resolve(AttachmentLimits.FOLDER)
        } catch (_: IOException) {
            null
        } ?: return
        if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) return
        for (file in placed) putBack(folder.resolve(file.attachment.name), file.staged)
    }

    private companion object {
        const val MAX_ATTEMPTS = 1_000
    }
}
