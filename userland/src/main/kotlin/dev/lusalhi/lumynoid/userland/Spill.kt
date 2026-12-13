package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.SpillPort
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Large tool outputs as files in `.lumynoid/output/<conversationId>/` of a workspace (AD-31). It works without the Linux runtime.
 * A program can change the workspace, so every folder on the way must be a real one: through a link nothing is written or deleted.
 */
internal class Spill(
    private val directories: WorkspaceDirectories,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SpillPort {
    override suspend fun write(scope: WorkspaceScope, conversationId: String, callId: String, text: String): String? {
        if (!CodingWorkspace.isValidId(conversationId) || !CodingWorkspace.isValidId(callId)) return null
        val name = "$callId.txt"
        return withContext(io) {
            WorkspaceWriteLock.mutex.withLock {
                try {
                    val folder = directories.outputs(scope, conversationId)
                    directories.operations.publishNew(folder, name, text.encodeToByteArray()) {}
                    "$WORKSPACE_GUEST/${WorkspaceDirectories.PREFIX_ROOT}/${WorkspaceDirectories.OUTPUT_DIRECTORY}/$conversationId/$name"
                } catch (_: IOException) {
                    null
                } catch (_: CodingReject) {
                    null
                } catch (_: IllegalArgumentException) {
                    null // The workspace itself is not a valid folder.
                }
            }
        }
    }

    override suspend fun delete(scope: WorkspaceScope, conversationId: String) {
        if (!CodingWorkspace.isValidId(conversationId)) return
        withContext(io) {
            WorkspaceWriteLock.mutex.withLock {
                directories.existingOutputs(scope, conversationId)?.let(::forceDeleteTree)
            }
        }
    }
}
