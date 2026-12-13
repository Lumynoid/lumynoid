package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.SkillFolderPort
import dev.lusalhi.lumynoid.core.SkillFolderSnapshot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

/**
 * Writable copies of the installed skills, bound at `/skills` for `shell_exec` (one per task) and for background processes (one
 * per process, under a root of its own) only (AD-21). Each copy is rebuilt from the skill owner's immutable folders as real
 * files (never links), so a program can change its copy but never the approved revision, and the next run, the next task and
 * `skill_read` see the original. A copy lives at `<root>/<id>/<skill id>/`, where the id is the task's or the process's, until
 * the task's userland is released or the process has ended; leftovers are swept when the runtime is created.
 */
internal class SkillWorkingCopies(
    private val root: Path,
    private val skills: SkillFolderPort,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * Rebuilds the copy of [taskId] (a task id, or a background process id) from the immutable folders and returns the directory to bind at `/skills`. A skill whose file
     * no longer matches its manifest is left out rather than copied.
     */
    suspend fun prepare(taskId: String): Path {
        val snapshots = skills.installed()
        return withContext(io) {
            val directory = taskDirectory(taskId)
            forceDeleteTree(directory)
            Files.createDirectories(directory)
            for (snapshot in snapshots) {
                val skill = directory.resolve(snapshot.id)
                try {
                    copy(snapshot, skill)
                } catch (_: IOException) {
                    forceDeleteTree(skill)
                }
            }
            directory
        }
    }

    /** Deletes the copy of [taskId] (a task or process id); nothing a program wrote there survives. */
    fun release(taskId: String) = forceDeleteTree(taskDirectory(taskId))

    /** Deletes every copy, for example after the process died while a task held one. */
    fun sweep() = forceDeleteTree(root)

    private fun taskDirectory(taskId: String): Path {
        require(CodingWorkspace.isValidId(taskId)) { "Invalid task id" }
        return root.resolve(taskId)
    }

    private fun copy(snapshot: SkillFolderSnapshot, skill: Path) {
        val buffer = ByteArray(64 * 1024)
        for (entry in snapshot.manifest.entries) {
            val target = skill.resolve(entry.path)
            Files.createDirectories(target.parent)
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            snapshot.open(entry.path).use { input ->
                Files.newOutputStream(target, CREATE_NEW, WRITE).use { output ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        if (size > entry.size) throw IOException("${entry.path} is larger than its manifest entry")
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            if (size != entry.size || digest.digest().toHexString() != entry.sha256) {
                throw IOException("${entry.path} does not match its manifest entry")
            }
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(if (entry.executable) "rwxr-xr-x" else "rw-r--r--"))
        }
    }
}
