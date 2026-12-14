package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.ChatWorkspacePort
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes

/** Maximum size of a workspace file the coding tools write, or read as a whole. Larger files are read in parts. */
internal const val CODING_FILE_LIMIT = 256 * 1024

/**
 * The one lock of every write the app makes into a workspace on its own (the file tools, the attachments, the files of large
 * outputs, the project notes) and of deleting a project's workspace, so a name checked free is still free when it is taken. It
 * cannot hold back a program a command started.
 */
internal object WorkspaceWriteLock {
    val mutex = Mutex()
}

/** The [bytes] from [start] of a file that has [size] bytes in all; [sha256] is the whole file's, for one of at most [CODING_FILE_LIMIT]. */
internal class FilePart(val bytes: ByteArray, val start: Long, val size: Long, val sha256: String?)

/** An expected, data-only rejection. The message is safe to show: it never carries host paths or file contents. */
internal class CodingReject(message: String) : Exception(message)

/**
 * The app-private workspace root and the only host-side file operations on it. Every path is resolved
 * component by component without following links, and every check and write runs under the caller's
 * serialized lock so the validated path is still the path that is written.
 */
internal class CodingWorkspace(private val root: Path) {

    /** The private directory for one workspace ID, created on first use. Same identity rules as the runtime mount. */
    fun directory(id: String): Path {
        require(isValidId(id)) { "Invalid workspace ID" }
        Files.createDirectories(root)
        require(Files.isDirectory(root, NOFOLLOW_LINKS)) { "Invalid workspace root" }
        val workspace = root.toRealPath().resolve(id)
        try {
            Files.createDirectory(workspace)
        } catch (_: FileAlreadyExistsException) {
            require(Files.isDirectory(workspace, NOFOLLOW_LINKS)) { "Invalid workspace directory" }
        }
        require(':' !in workspace.toString()) { "Invalid workspace mount path" }
        return workspace
    }

    /** The same workspace checks as [directory] without creating anything; null when the workspace is absent or invalid. */
    fun existingDirectory(id: String): Path? {
        if (!isValidId(id)) return null
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return null
        val workspace = root.toRealPath().resolve(id)
        if (!Files.isDirectory(workspace, NOFOLLOW_LINKS)) return null
        if (':' in workspace.toString()) return null
        return workspace
    }

    /** Resolves the parent directories of a file path; existing ones must be real directories, missing ones are created only when [create]. */
    fun parentDirectory(workspace: Path, components: List<String>, create: Boolean): Path {
        var current = workspace
        // Resolve each parent only after the preceding component has been checked.
        for (index in 0 until components.lastIndex) {
            val next = current.resolve(components[index])
            if (Files.exists(next, NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(next, NOFOLLOW_LINKS)) throw CodingReject("Path component is not a directory.")
            } else if (create) {
                Files.createDirectory(next)
            } else {
                throw CodingReject("Directory not found.")
            }
            current = next
        }
        return current
    }

    /** An existing single-linked regular file; symlinks, directories, special files and multiply linked files are rejected. */
    fun regularFile(workspace: Path, components: List<String>): Path {
        val path = parentDirectory(workspace, components, create = false).resolve(components.last())
        if (!Files.exists(path, NOFOLLOW_LINKS)) throw CodingReject("File not found.")
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw CodingReject("Not a regular file.")
        val links = Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) as Number
        if (links.toInt() != 1) throw CodingReject("File has multiple hard links.")
        return path
    }

    fun readBounded(path: Path): ByteArray = Files.newByteChannel(path, READ, NOFOLLOW_LINKS).use { channel ->
        val size = channel.size()
        if (size > CODING_FILE_LIMIT) throw CodingReject("File exceeds the size limit.")
        val bytes = channel.readExactly(size.toInt())
        if (channel.size() != size) throw CodingReject("File changed during read.")
        bytes
    }

    /**
     * The [count] bytes of a file of any size from [offset], with up to [margin] more on both sides, less what is outside the file.
     * The hash of a small file is that of the very bytes the part is taken from, so it can never vouch for content nobody read.
     */
    fun readPart(path: Path, offset: Long, count: Int, margin: Int): FilePart = Files.newByteChannel(path, READ, NOFOLLOW_LINKS).use { channel ->
        val size = channel.size()
        if (offset > size) throw CodingReject("The offset is past the end of the file, which has $size bytes.")
        val start = (offset - margin).coerceAtLeast(0L)
        val end = (offset + count + margin).coerceAtMost(size)
        if (size <= CODING_FILE_LIMIT) {
            val whole = channel.readExactly(size.toInt())
            if (channel.size() != size) throw CodingReject("File changed during read.")
            FilePart(whole.copyOfRange(start.toInt(), end.toInt()), start, size, sha256Hex(whole))
        } else {
            channel.position(start)
            FilePart(channel.readExactly((end - start).toInt()), start, size, sha256 = null)
        }
    }

    private fun SeekableByteChannel.readExactly(count: Int): ByteArray {
        val bytes = ByteArray(count)
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) {
            if (read(buffer) < 0) throw CodingReject("File changed during read.")
        }
        return bytes
    }

    fun publishNew(parent: Path, name: String, bytes: ByteArray, beforeCommit: () -> Unit) =
        publish(parent.resolve(name), bytes, newOnly = true, beforeCommit)

    fun replaceExisting(path: Path, bytes: ByteArray, beforeCommit: () -> Unit) =
        publish(path, bytes, newOnly = false, beforeCommit)

    private fun publish(path: Path, bytes: ByteArray, newOnly: Boolean, beforeCommit: () -> Unit) {
        val stage = Files.createTempFile(path.parent, ".coding-", ".tmp")
        try {
            Files.write(stage, bytes)
            // The caller holds the only workspace write lock through the check and rename.
            // Android may deny hard links even within an app's own workspace.
            if (newOnly && !Files.notExists(path, NOFOLLOW_LINKS)) {
                throw CodingReject("Destination already exists or is inaccessible.")
            }
            beforeCommit()
            Files.move(stage, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(stage)
        }
    }

    companion object {
        private val WORKSPACE_ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")

        /** The same identity rules as [directory], checked without creating anything. */
        fun isValidId(id: String): Boolean = WORKSPACE_ID.matches(id)

        /**
         * The workspace-relative form of a path a model wrote: commands see the workspace at [WORKSPACE_GUEST], so models name
         * files by that path too. The workspace itself becomes ".". Any other path is returned as it is. This checks nothing:
         * [pathComponents] still decides whether the result is safe.
         */
        fun relativePath(path: String): String =
            if (path == WORKSPACE_GUEST || path == "$WORKSPACE_GUEST/") "." else path.removePrefix("$WORKSPACE_GUEST/")

        /** Splits a safe workspace-relative path into components, or null for absolute, traversal, empty or NUL-bearing paths. */
        fun pathComponents(path: String): List<String>? {
            if (path.isEmpty() || path.startsWith("/") || '\u0000' in path) return null
            val components = path.split('/')
            if (components.any { it.isEmpty() || it == "." || it == ".." }) return null
            return components
        }
    }
}

/** Absence is distinct from an unreadable or invalid root. Never follow links or create a path. */
internal fun legacyRootHasData(root: Path, id: String): Boolean {
    if (!directoryExists(root)) return false
    val directory = root.resolve(id)
    if (!directoryExists(directory)) return false

    var found = false
    Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            found = true
            return FileVisitResult.TERMINATE
        }
    })
    return found
}

private fun directoryExists(path: Path): Boolean {
    val attrs = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return false
    }
    if (!attrs.isDirectory) throw IOException("Invalid legacy workspace directory")
    return true
}

/** Deletes one idle workspace-owned tree. A missing tree needs no cleanup. */
internal fun deleteWorkspaceTree(root: Path, id: String) {
    require(CodingWorkspace.isValidId(id)) { "Invalid workspace ID" }
    if (Files.notExists(root, NOFOLLOW_LINKS)) return
    if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw IOException("Invalid workspace storage root")
    val directory = root.resolve(id)
    if (Files.notExists(directory, NOFOLLOW_LINKS)) return
    if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw IOException("Workspace entry is not a directory")
    // A package root holds a rootfs copy whose directories may have modes the owner cannot list or empty.
    forceDeleteTree(directory)
}

/**
 * The host directories of a [WorkspaceScope] (AD-27), the only place a scope becomes a path.
 *
 * - A project has `workspaces/<workspaceId>` (bound at /workspace) and `package-plans/<workspaceId>` (its package plans).
 * - A plain chat has one tree `chat-workspaces/<conversationId>/` holding `workspace/` (bound at /workspace) and `plans/`, which is
 *   never bound, so a program cannot forge a plan. The tree is a separate root: legacy adoption scans `workspaces/`, and adopted
 *   projects use a conversation ID as their workspace ID in `package-plans/`.
 *
 * [files] and [plans] create what is missing; [existingFiles] and [existingPlans] never create anything, so an assessment, a card
 * or a preview never makes a scratch workspace.
 */
internal class WorkspaceDirectories(projectWorkspaces: Path, projectPlans: Path, chatWorkspaces: Path) {
    private val projects = CodingWorkspace(projectWorkspaces)
    private val projectPlanStorage = CodingWorkspace(projectPlans)
    private val chats = CodingWorkspace(chatWorkspaces)

    /** The component-wise path checks and bounded reads and writes; they work inside any folder this class returns. */
    val operations: CodingWorkspace get() = projects

    /** The scope's workspace folder, created on first use. */
    fun files(scope: WorkspaceScope): Path = when (scope) {
        is WorkspaceScope.Project -> projects.directory(scope.workspaceId)
        is WorkspaceScope.ChatScratch -> child(chats.directory(scope.conversationId), CHAT_FILES)
    }

    /** The scope's workspace folder when it exists and is valid; null otherwise. */
    fun existingFiles(scope: WorkspaceScope): Path? = when (scope) {
        is WorkspaceScope.Project -> projects.existingDirectory(scope.workspaceId)
        is WorkspaceScope.ChatScratch -> chats.existingDirectory(scope.conversationId)?.let { existingChild(it, CHAT_FILES) }
    }

    /** The scope's package plan folder, created on first use. */
    fun plans(scope: WorkspaceScope): Path = when (scope) {
        is WorkspaceScope.Project -> projectPlanStorage.directory(scope.workspaceId)
        is WorkspaceScope.ChatScratch -> child(chats.directory(scope.conversationId), CHAT_PLANS)
    }

    /** The scope's package plan folder when it exists and is valid; null otherwise. */
    fun existingPlans(scope: WorkspaceScope): Path? = when (scope) {
        is WorkspaceScope.Project -> projectPlanStorage.existingDirectory(scope.workspaceId)
        is WorkspaceScope.ChatScratch -> chats.existingDirectory(scope.conversationId)?.let { existingChild(it, CHAT_PLANS) }
    }

    /**
     * The workspace prefix pip or npm installs into (`.lumynoid/pip` or `.lumynoid/npm` in the scope's workspace, AD-28),
     * created on first use. A program can change the workspace, so every component must be a real folder, never a link.
     */
    fun prefix(scope: WorkspaceScope, ecosystem: Ecosystem): Path {
        require(ecosystem != Ecosystem.DEB) { "Debian packages have no workspace prefix" }
        return realChild(realChild(files(scope), PREFIX_ROOT), ecosystem.wire)
    }

    /** [prefix] when it exists as real folders; null otherwise. Never creates anything. */
    fun existingPrefix(scope: WorkspaceScope, ecosystem: Ecosystem): Path? {
        if (ecosystem == Ecosystem.DEB) return null
        return existingFiles(scope)?.let { existingChild(it, PREFIX_ROOT) }?.let { existingChild(it, ecosystem.wire) }
    }

    /**
     * The `HOME` of shell commands (`.lumynoid/home` in the scope's workspace, AD-29), created on first use with the same
     * real-folder rule as [prefix]: a program can change the workspace, so a link is never followed.
     */
    fun home(scope: WorkspaceScope): Path = realChild(realChild(files(scope), PREFIX_ROOT), HOME_DIRECTORY)

    /** The folder of one chat's large outputs (`.lumynoid/output/<conversationId>`, AD-31), created on first use like [home]. */
    fun outputs(scope: WorkspaceScope, conversationId: String): Path =
        realChild(realChild(realChild(files(scope), PREFIX_ROOT), OUTPUT_DIRECTORY), conversationId)

    /**
     * [outputs] when it exists as real folders; null when it is absent or a link or a file is in the way. A program can take the
     * owner's access to the app-made folders away, so that is given back first. Throws when a folder cannot be looked into: what it
     * holds must not pass for absent.
     */
    fun existingOutputs(scope: WorkspaceScope, conversationId: String): Path? {
        var current = existingFiles(scope) ?: return null
        for (name in listOf(PREFIX_ROOT, OUTPUT_DIRECTORY, conversationId)) {
            current = current.resolve(name)
            val attributes = try {
                Files.readAttributes(current, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return null
            }
            if (!attributes.isDirectory) return null
            makeOwnerAccessible(current)
        }
        return current
    }

    private fun realChild(parent: Path, name: String): Path {
        val directory = parent.resolve(name)
        try {
            Files.createDirectory(directory)
        } catch (_: FileAlreadyExistsException) {
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw IOException("The workspace's $PREFIX_ROOT/$name is not a folder")
        }
        return directory
    }

    private fun child(parent: Path, name: String): Path {
        val directory = parent.resolve(name)
        try {
            Files.createDirectory(directory)
        } catch (_: FileAlreadyExistsException) {
            require(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "Invalid workspace directory" }
        }
        return directory
    }

    private fun existingChild(parent: Path, name: String): Path? =
        parent.resolve(name).takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) }

    companion object {
        /** Inside a chat's tree: the folder bound at /workspace, and the never-bound package plan folder. */
        const val CHAT_FILES = "workspace"
        const val CHAT_PLANS = "plans"

        /** Inside a workspace: the app-made folder holding the pip and npm prefixes. */
        const val PREFIX_ROOT = ".lumynoid"

        /** Inside [PREFIX_ROOT]: the shell commands' `HOME`. */
        const val HOME_DIRECTORY = "home"

        /** Inside [PREFIX_ROOT]: the large tool outputs, one folder per chat. */
        const val OUTPUT_DIRECTORY = "output"

        /** True when the scope's IDs can name a folder; a project scope also needs its project for plans and runs. */
        fun isValid(scope: WorkspaceScope?, needProject: Boolean = false): Boolean = when (scope) {
            is WorkspaceScope.Project -> CodingWorkspace.isValidId(scope.workspaceId) &&
                (scope.projectId?.let(CodingWorkspace::isValidId) ?: !needProject)
            is WorkspaceScope.ChatScratch -> CodingWorkspace.isValidId(scope.conversationId)
            null -> false
        }
    }
}

/**
 * The plain chats' scratch trees under [root] (`files/chat-workspaces`, never the cache). Deleting a tree never touches the
 * shared package environment (AD-28).
 */
internal class ChatWorkspaces(
    private val root: Path,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ChatWorkspacePort {
    override suspend fun delete(conversationId: String) = withContext(io) {
        // No tool ever made a tree for an ID that cannot name a folder.
        if (CodingWorkspace.isValidId(conversationId)) deleteWorkspaceTree(root, conversationId)
    }

    override suspend fun sweep(liveConversationIds: suspend () -> Set<String>) {
        // List first: a chat created after this listing is not in it, so its new tree is never swept.
        val listed = withContext(io) {
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return@withContext emptyList()
            Files.newDirectoryStream(root).use { entries -> entries.map { it.fileName.toString() } }
                .filter(CodingWorkspace::isValidId)
        }
        if (listed.isEmpty()) return
        val live = liveConversationIds()
        withContext(io) {
            for (id in listed) {
                if (id !in live) runCatching { deleteWorkspaceTree(root, id) }
            }
        }
    }
}
