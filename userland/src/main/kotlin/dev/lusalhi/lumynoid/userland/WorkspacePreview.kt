package dev.lusalhi.lumynoid.userland

import android.content.Context
import dev.lusalhi.lumynoid.core.WorkspaceScope
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

/** Why a file cannot leave the workspace; nothing has been written to the destination yet. */
enum class ExportRejection {
    /** Missing, not a regular file, a link, hard-linked, or in a workspace that is gone. */
    UNAVAILABLE,
    TOO_BIG,
}

/** How [WorkspacePreview.copyTo] ended, when the destination did not fail. */
sealed interface ExportCopy {
    /** The whole file went out; [bytes] is its size. */
    class Copied(val bytes: Long) : ExportCopy

    /** The file was refused before the first byte went out. */
    class Refused(val reason: ExportRejection) : ExportCopy

    /** The copy started and did not end: the file changed, so what was written is incomplete. */
    data object Interrupted : ExportCopy
}

/**
 * Read-only access to one existing workspace for the offline artifact preview: a project's, or a plain chat's own scratch
 * workspace (AD-18, AD-27). The caller resolves [scope] from the conversation's stored membership, never from a caller-supplied
 * ID. Nothing is created: a missing workspace (a plain chat that never used a tool, or a deleted one) or file is simply
 * unavailable. Every read reuses the coding tools' workspace validation — component-wise resolution without following links,
 * single-linked regular files only, and the same bounded read — so preview cannot widen the coding file boundary. Rejections
 * are data-only nulls; no host path or file content is disclosed.
 *
 * [read] is synchronous and must run on an I/O or WebView interception thread, never the main thread.
 */
class WorkspacePreview internal constructor(
    private val directories: WorkspaceDirectories,
    private val scope: WorkspaceScope,
) {
    constructor(context: Context, scope: WorkspaceScope) : this(UserlandRuntime.workspaceDirectories(context), scope)

    init {
        require(WorkspaceDirectories.isValid(scope)) { "Invalid workspace ID" }
    }

    /** The size of one workspace-relative file under the same checks as [read] but without its size limit; null when it is unavailable. */
    fun size(relativePath: String): Long? = try {
        regularFile(relativePath)?.let { Files.size(it) }
    } catch (_: IOException) {
        null
    }

    /**
     * Streams one workspace-relative file to [out], at most [limit] bytes. Only a regular file without other hard links leaves
     * the workspace, and no link is followed (AD-18, AD-33). Returns [ExportCopy.Refused] before the first byte,
     * [ExportCopy.Interrupted] when the file changes during the copy, and throws the [IOException] of [out] when writing fails.
     * Blocking: never call it on the main thread.
     */
    fun copyTo(relativePath: String, limit: Long, out: OutputStream): ExportCopy {
        val path = regularFile(relativePath) ?: return ExportCopy.Refused(ExportRejection.UNAVAILABLE)
        val channel = try {
            Files.newByteChannel(path, READ, NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return ExportCopy.Refused(ExportRejection.UNAVAILABLE)
        }
        channel.use {
            val size = it.size()
            if (size > limit) return ExportCopy.Refused(ExportRejection.TOO_BIG)
            val buffer = ByteBuffer.allocate(COPY_BUFFER)
            var copied = 0L
            while (true) {
                buffer.clear()
                val read = it.read(buffer)
                if (read < 0) break
                copied += read
                if (copied > size) return ExportCopy.Interrupted
                out.write(buffer.array(), 0, read)
            }
            if (copied != size || it.size() != size) return ExportCopy.Interrupted
            return ExportCopy.Copied(copied)
        }
    }

    private fun regularFile(relativePath: String): Path? {
        val components = CodingWorkspace.pathComponents(relativePath) ?: return null
        return try {
            val directory = directories.existingFiles(scope) ?: return null
            directories.operations.regularFile(directory, components)
        } catch (_: CodingReject) {
            null
        } catch (_: IOException) {
            null
        }
    }

    /** The current bytes of one workspace-relative file, or null when it is unavailable or rejected. */
    fun read(relativePath: String): ByteArray? = try {
        regularFile(relativePath)?.let(directories.operations::readBounded)
    } catch (_: CodingReject) {
        null
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val COPY_BUFFER = 64 * 1024
    }
}
