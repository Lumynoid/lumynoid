package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.MemoryFile
import dev.lusalhi.lumynoid.core.MemoryFileState
import dev.lusalhi.lumynoid.core.MemoryRefusal
import dev.lusalhi.lumynoid.core.MemoryWrite
import dev.lusalhi.lumynoid.core.ProjectMemory
import dev.lusalhi.lumynoid.core.ProjectMemoryLimits
import dev.lusalhi.lumynoid.core.ProjectMemoryPort
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * `MEMORY.md` and `PROGRESS.md` in a project's workspace (AD-35). It works without the Linux runtime. A program can change the
 * workspace, so a link, a folder or a file with more than one hard link is never read as a note and never written through.
 *
 * [workspaceOf] maps a project to its workspace ID, and gives null for a project that is missing or being deleted. A write asks it
 * under [WorkspaceWriteLock], which deleting the workspace takes too: so the write comes before the deletion and goes with the
 * workspace, or comes after it and is refused.
 */
internal class ProjectMemoryFiles(
    private val directories: WorkspaceDirectories,
    private val workspaceOf: suspend (projectId: String) -> String?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ProjectMemoryPort {
    private val workspace = directories.operations

    override suspend fun read(projectId: String): ProjectMemory? = withContext(io) {
        val scope = scopeOf(projectId) ?: return@withContext null
        val directory = try {
            directories.existingFiles(scope)
        } catch (_: IOException) {
            null
        }
        if (directory == null) {
            ProjectMemory(MemoryFileState.Absent, MemoryFileState.Absent)
        } else {
            ProjectMemory(stateOf(directory, MemoryFile.MEMORY), stateOf(directory, MemoryFile.PROGRESS))
        }
    }

    override suspend fun write(projectId: String, file: MemoryFile, content: String?, expectedSha256: String?): MemoryWrite {
        val bytes = if (content == null) null else {
            try {
                content.encodeToByteArray(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                return MemoryWrite.Refused(MemoryRefusal.NOT_UTF8)
            }
        }
        if (bytes != null && bytes.size > ProjectMemoryLimits.NOTE_BYTES) return MemoryWrite.Refused(MemoryRefusal.CONTENT_TOO_BIG)
        return withContext(io) {
            WorkspaceWriteLock.mutex.withLock {
                try {
                    // Inside the lock, so the project is still active when the file is written (AD-27).
                    val scope = scopeOf(projectId) ?: return@withLock MemoryWrite.Refused(MemoryRefusal.PROJECT_UNAVAILABLE)
                    // Only a write makes the folder; a delete never recreates a workspace.
                    val directory = if (bytes != null) directories.files(scope) else directories.existingFiles(scope)
                    val current = if (directory == null) MemoryFileState.Absent else stateOf(directory, file)
                    when (current) {
                        is MemoryFileState.Unusable -> return@withLock MemoryWrite.Refused(current.reason)
                        is MemoryFileState.TooLarge -> return@withLock MemoryWrite.Refused(MemoryRefusal.FILE_TOO_LARGE)
                        MemoryFileState.Absent -> if (expectedSha256 != null) return@withLock MemoryWrite.Changed(current)
                        is MemoryFileState.Present ->
                            if (expectedSha256 == null || !current.sha256.equals(expectedSha256, ignoreCase = true)) {
                                return@withLock MemoryWrite.Changed(current)
                            }
                    }
                    val before = (current as? MemoryFileState.Present)?.text
                    val path = directory?.resolve(file.fileName)
                    if (bytes == null) {
                        if (path != null && current is MemoryFileState.Present) Files.delete(path)
                        MemoryWrite.Written(before, null)
                    } else {
                        val target = checkNotNull(path)
                        if (current is MemoryFileState.Present) {
                            workspace.replaceExisting(target, bytes) {}
                        } else {
                            workspace.publishNew(checkNotNull(directory), file.fileName, bytes) {}
                        }
                        MemoryWrite.Written(before, sha256Hex(bytes))
                    }
                } catch (_: IOException) {
                    MemoryWrite.Refused(MemoryRefusal.FAILED)
                } catch (_: CodingReject) {
                    MemoryWrite.Refused(MemoryRefusal.FAILED)
                } catch (_: IllegalArgumentException) {
                    MemoryWrite.Refused(MemoryRefusal.FAILED) // The workspace itself is not a valid folder.
                }
            }
        }
    }

    private suspend fun scopeOf(projectId: String): WorkspaceScope? {
        val workspaceId = workspaceOf(projectId) ?: return null
        return if (CodingWorkspace.isValidId(workspaceId)) WorkspaceScope.Project(workspaceId, projectId) else null
    }

    /** What the note file in [directory] is. Never follows a link, never creates anything. */
    private fun stateOf(directory: Path, file: MemoryFile): MemoryFileState {
        val path = directory.resolve(file.fileName)
        try {
            val attributes = try {
                Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return MemoryFileState.Absent
            }
            if (!attributes.isRegularFile) return MemoryFileState.Unusable(MemoryRefusal.NOT_REGULAR)
            if ((Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) as Number).toInt() != 1) {
                return MemoryFileState.Unusable(MemoryRefusal.NOT_REGULAR)
            }
            val size = attributes.size()
            if (size > CODING_FILE_LIMIT) {
                val part = workspace.readPart(path, 0, ProjectMemoryLimits.NOTE_BYTES, MAX_CONTINUATION)
                val head = part.bytes.copyOf(completeUtf8Length(part.bytes, part.bytes.size))
                return try {
                    MemoryFileState.TooLarge(part.size, head.decodeToString(throwOnInvalidSequence = true))
                } catch (_: CharacterCodingException) {
                    MemoryFileState.Unusable(MemoryRefusal.NOT_UTF8)
                }
            }
            val bytes = workspace.readBounded(path)
            return try {
                MemoryFileState.Present(bytes.decodeToString(throwOnInvalidSequence = true), bytes.size.toLong(), sha256Hex(bytes))
            } catch (_: CharacterCodingException) {
                MemoryFileState.Unusable(MemoryRefusal.NOT_UTF8, sha256Hex(bytes))
            }
        } catch (_: IOException) {
            return MemoryFileState.Unusable(MemoryRefusal.UNREADABLE)
        } catch (_: CodingReject) {
            return MemoryFileState.Unusable(MemoryRefusal.UNREADABLE)
        }
    }

    private companion object {
        /** The most bytes of a UTF-8 character after its first. */
        const val MAX_CONTINUATION = 3
    }
}
