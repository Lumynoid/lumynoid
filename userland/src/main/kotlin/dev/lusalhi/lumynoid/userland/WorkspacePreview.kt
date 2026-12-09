package dev.lusalhi.lumynoid.userland

import android.content.Context
import dev.lusalhi.lumynoid.core.WorkspaceScope
import java.io.IOException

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

    /** The current bytes of one workspace-relative file, or null when it is unavailable or rejected. */
    fun read(relativePath: String): ByteArray? {
        val components = CodingWorkspace.pathComponents(relativePath) ?: return null
        return try {
            val directory = directories.existingFiles(scope) ?: return null
            val files = directories.operations
            files.readBounded(files.regularFile(directory, components))
        } catch (_: CodingReject) {
            null
        } catch (_: IOException) {
            null
        }
    }
}
