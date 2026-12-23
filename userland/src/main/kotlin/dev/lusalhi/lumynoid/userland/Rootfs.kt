package dev.lusalhi.lumynoid.userland

import android.content.res.AssetManager
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import java.security.MessageDigest
import java.util.Properties

internal data class RootfsSpec(val version: String, val asset: String, val size: Long, val sha256: String) {
    init {
        require(Regex("[a-z0-9.\\-]+").matches(version))
        require(Regex("[A-Za-z0-9._\\-]+\\.tar\\.gz").matches(asset))
        require(size > 0 && Regex("[0-9a-f]{64}").matches(sha256))
    }

    companion object {
        const val GLIBC_PROPERTIES = "lumynoid-userland-glibc.properties"

        fun load(assets: AssetManager, properties: String = GLIBC_PROPERTIES): RootfsSpec =
            from(Properties().also { values -> assets.open(properties).use(values::load) })

        fun from(values: Properties) = RootfsSpec(
            values.getProperty("version"), values.getProperty("asset"),
            values.getProperty("size").toLong(), values.getProperty("sha256"),
        )
    }
}

/** The stage of a rootfs install that failed, so callers can say what happened without echoing a path or an exception message. */
internal enum class RootfsFailure { DOWNLOAD, VALIDATION, EXTRACTION }

internal class RootfsInstallException(val failure: RootfsFailure, message: String, cause: Throwable? = null) :
    IOException(message, cause)

internal fun interface RootfsSource {
    suspend fun transfer(write: (ByteArray, Int) -> Unit)
}

internal class ReleaseRootfsSource(private val http: HttpClient, private val url: String) : RootfsSource {
    override suspend fun transfer(write: (ByteArray, Int) -> Unit) {
        http.prepareGet(url) { timeout { requestTimeoutMillis = 180_000 } }.execute { response ->
            if (response.status != HttpStatusCode.OK) throw IOException("Rootfs download returned HTTP ${response.status.value}")
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = channel.readAvailable(buffer, 0, buffer.size)
                if (count < 0) break
                write(buffer, count)
            }
        }
    }
}

/** Unpacks a verified archive into [into], an existing empty directory; [workDirectory] is the install stage. */
internal fun interface RootfsExtractor {
    suspend fun extract(taskId: String, archive: Path, into: Path, workDirectory: Path)
}

/**
 * Downloads, verifies and publishes one pinned archive under [directory]/<version>. The archive is checked for size and SHA-256
 * before anything is unpacked, and the unpacked tree replaces the install by a single rename. The unpack itself uses only plain
 * `tar -xzf`, which every Android toybox supports.
 */
internal class RootfsInstaller(
    private val directory: Path,
    val spec: RootfsSpec,
    private val source: RootfsSource,
    private val processes: UserlandProcesses,
    private val extractor: RootfsExtractor = RootfsExtractor { taskId, archive, into, workDirectory ->
        val result = processes.run(
            taskId,
            listOf("/system/bin/toybox", "tar", "-xzf", archive.toString(), "-C", into.toString()),
            workDirectory,
            emptyMap(),
            timeoutMillis = 60_000,
        )
        if (result !is ProcessResult.Exited || result.code != 0) throw IOException("Rootfs extraction failed: $result")
    },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()
    private val installed = directory.resolve(spec.version)
    private val marker = installed.resolve(".lumynoid-rootfs-sha256")

    fun locate(): Path? = installed.takeIf {
        Files.isDirectory(it, NOFOLLOW_LINKS) && Files.isRegularFile(marker, NOFOLLOW_LINKS) &&
            marker.toFile().readText() == spec.sha256
    }

    suspend fun install(taskId: String): Path = mutex.withLock {
        var published = false
        try {
            withContext(io) {
                locate()?.let { return@withContext it }
                Files.createDirectories(directory)
                Files.newDirectoryStream(directory, ".install-*").use { abandoned -> abandoned.forEach(::deleteTree) }
                val stage = Files.createTempDirectory(directory, ".install-")
                try {
                    val archive = stage.resolve(spec.asset)
                    download(archive)
                    val candidate = Files.createDirectory(stage.resolve("rootfs"))
                    try {
                        extractor.extract(taskId, archive, candidate, stage)
                    } catch (e: RootfsInstallException) {
                        throw e
                    } catch (e: IOException) {
                        throw RootfsInstallException(RootfsFailure.EXTRACTION, "Rootfs extraction failed", e)
                    }
                    candidate.resolve(marker.fileName).toFile().writeText(spec.sha256)
                    currentCoroutineContext().ensureActive()
                    deleteTree(installed)
                    currentCoroutineContext().ensureActive()
                    Files.move(candidate, installed, ATOMIC_MOVE)
                    published = true
                    installed
                } finally {
                    deleteTree(stage)
                }
            }
        } catch (e: CancellationException) {
            // withContext can observe cancellation while dispatching a successful commit back to the caller.
            if (published) withContext(NonCancellable + io) { deleteTree(installed) }
            throw e
        }
    }

    private suspend fun download(archive: Path) {
        val job = currentCoroutineContext()
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            Files.newOutputStream(archive).buffered().use { output ->
                source.transfer { bytes, count ->
                    job.ensureActive()
                    size += count
                    if (size > spec.size) {
                        throw RootfsInstallException(RootfsFailure.VALIDATION, "Rootfs archive exceeds its expected size")
                    }
                    digest.update(bytes, 0, count)
                    output.write(bytes, 0, count)
                }
            }
        } catch (e: RootfsInstallException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Network errors are not always IOExceptions (for example an unresolved address), and a full disk or a failed close
            // is also a download that did not complete, so every other failure of the transfer and the file counts.
            throw RootfsInstallException(RootfsFailure.DOWNLOAD, "Rootfs download failed", e)
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (size != spec.size || sha256 != spec.sha256) {
            throw RootfsInstallException(RootfsFailure.VALIDATION, "Rootfs archive failed SHA-256 or size validation")
        }
    }
}

/** Where the app kept its first, now retired, userland rootfs; a retired install may still be there after an update. */
private const val LEGACY_ROOTFS_DIRECTORY = "userland"

/**
 * Deletes the retired rootfs directory `files/userland` and nothing else; a missing directory is a no-op. The first failure
 * throws so the caller can try again on the next start.
 */
internal fun removeLegacyRootfs(files: Path) = forceDeleteTree(files.resolve(LEGACY_ROOTFS_DIRECTORY))

/** Where versions before 9.9 kept one package root per workspace; it now holds only each workspace's pending plan. */
internal const val LEGACY_PACKAGE_PLANS_DIRECTORY = "package-plans"

/**
 * Deletes what versions before 9.9 kept beside each workspace's plan in `files/package-plans/<id>/`: its own package root
 * (`root`, `root.old`, `.stage-*`) and apt state (`apt`). Plans and everything outside `package-plans` stay, and nothing is
 * moved or copied into the shared environment. Links are deleted, never followed. A missing folder is a no-op, so it is safe
 * to run at every start; a failure throws after the other folders were tried, and the next start finishes it.
 */
internal fun removeLegacyPackageRoots(files: Path) {
    val plans = files.resolve(LEGACY_PACKAGE_PLANS_DIRECTORY)
    if (!Files.exists(plans, NOFOLLOW_LINKS)) return
    if (!Files.isDirectory(plans, NOFOLLOW_LINKS)) throw IOException("The package plan folder is not a directory")
    var failure: IOException? = null
    fun record(e: IOException) {
        if (failure == null) failure = e else failure!!.addSuppressed(e)
    }
    for (workspace in entriesOf(plans)) {
        if (!Files.isDirectory(workspace, NOFOLLOW_LINKS)) continue
        val entries = try {
            entriesOf(workspace)
        } catch (e: IOException) {
            record(e)
            continue
        }
        for (entry in entries) {
            val name = entry.fileName.toString()
            if (name != PackagePlans.ROOT_DIR && name != PackagePlans.ROOT_OLD_DIR && name != PackagePlans.APT_DIR &&
                !name.startsWith(PackagePlans.STAGE_PREFIX)
            ) continue
            try {
                forceDeleteTree(entry)
            } catch (e: IOException) {
                record(e)
            }
        }
    }
    failure?.let { throw it }
}

/** Where versions before 9.11 kept the pinned Node download and each workspace's bundled npm install. */
internal val LEGACY_NODE_DIRECTORIES = listOf("userland-node", "coding-installs")

/**
 * Deletes the pinned Node download (`files/userland-node`) and the per-workspace npm installs (`files/coding-installs`) of a
 * version before 9.11, and nothing else: workspaces, the package environment, plans and skill data stay. Links are deleted,
 * never followed, and a missing folder is a no-op. A failure throws after both folders were tried; the next start finishes it.
 */
internal fun removeLegacyNodeAndInstalls(files: Path) {
    var failure: IOException? = null
    for (name in LEGACY_NODE_DIRECTORIES) {
        try {
            forceDeleteTree(files.resolve(name))
        } catch (e: IOException) {
            if (failure == null) failure = e else failure.addSuppressed(e)
        }
    }
    failure?.let { throw it }
}

/** Where versions before 6.12 kept the isolated skill runtime's files; that runtime is gone (AD-14, AD-21). */
internal const val LEGACY_SKILL_RUNTIME_DIRECTORY = "skill-runtime"

/** Matches only the isolated skill worker's staging files, `skill-<random>.snapshot`, in the cache directory. */
private fun isLegacySkillSnapshot(name: String) = name.startsWith("skill-") && name.endsWith(".snapshot")

/**
 * Deletes what the isolated skill runtime of a version before 6.12 left: `files/skill-runtime` and the staging files
 * `cache/skill-*.snapshot`. The installed-skill catalog and every other file stay, links are deleted and never followed, and
 * missing files are a no-op. A failure throws after every entry was tried; the next start finishes it.
 */
internal fun removeLegacySkillRuntime(files: Path, cache: Path) {
    var failure: IOException? = null
    fun record(e: IOException) {
        if (failure == null) failure = e else failure!!.addSuppressed(e)
    }
    val targets = mutableListOf(files.resolve(LEGACY_SKILL_RUNTIME_DIRECTORY))
    try {
        if (Files.isDirectory(cache, NOFOLLOW_LINKS)) {
            entriesOf(cache).filterTo(targets) { isLegacySkillSnapshot(it.fileName.toString()) }
        }
    } catch (e: IOException) {
        record(e)
    }
    for (target in targets) {
        try {
            forceDeleteTree(target)
        } catch (e: IOException) {
            record(e)
        }
    }
    failure?.let { throw it }
}

internal fun deleteTree(root: Path) {
    if (!Files.exists(root, NOFOLLOW_LINKS)) return
    Files.walk(root).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
    }
}

/** Gives the owner access to a directory so it can be listed and emptied; modes the guest set may forbid both. */
internal fun makeOwnerAccessible(directory: Path) {
    try {
        val permissions = Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS).toMutableSet()
        if (permissions.addAll(listOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE))) {
            Files.setPosixFilePermissions(directory, permissions)
        }
    } catch (_: UnsupportedOperationException) {
    } catch (_: IOException) {
    }
}

/**
 * Like [deleteTree], for a rootfs copy whose directories may lack owner access. Each directory is given owner access
 * before its entries are listed (a walker opens it first, too late), files go before their directory, links are
 * deleted and never followed, and the first failure stops the delete so a later call can finish it. A missing [root]
 * is a no-op.
 */
internal fun forceDeleteTree(root: Path) {
    val attrs = try {
        Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return
    }
    if (attrs.isDirectory) {
        makeOwnerAccessible(root)
        entriesOf(root).forEach(::forceDeleteTree)
    }
    Files.delete(root)
}

/**
 * Copies a rootfs into the existing, empty [target] directory. Symlinks are recreated as links (never followed), file and
 * directory modes are preserved, anything else (devices, sockets) fails the copy, and cancellation is checked per entry.
 * An entry the guest left without owner access is opened for the copy and gets its mode back. With [writableFolders] the copy's
 * folders are writable for the owner whatever the source's are, as an install needs after [prepareShellRoot].
 *
 * PRoot's link2symlink records its faked hard links as symlinks whose content is the absolute host path of the rootfs they
 * were made in. A link that points inside [source] is therefore repointed inside [target], so the copy stays self-contained
 * while a guest runs on it; [retargetLinks] moves them again when the copy takes its final place.
 */
internal suspend fun copyRootfsTree(source: Path, target: Path, writableFolders: Boolean = false) {
    val job = currentCoroutineContext()
    val from = source.toString()
    val to = target.toString()
    fun copyEntry(entry: Path, destination: Path) {
        job.ensureActive()
        val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        val mode = when {
            attrs.isSymbolicLink -> {
                Files.createSymbolicLink(destination, movedLink(Files.readSymbolicLink(entry), from, to))
                return
            }
            attrs.isDirectory -> {
                if (entry != source) Files.createDirectory(destination)
                withOwnerAccess(entry, OWNER_READ, OWNER_EXECUTE) {
                    entriesOf(entry).forEach { copyEntry(it, destination.resolve(it.fileName.toString())) }
                }
            }
            attrs.isRegularFile -> withOwnerAccess(entry, OWNER_READ) { Files.copy(entry, destination) }
            else -> throw IOException("The environment contains a file that cannot be copied")
        }
        // Last, so a directory without owner write access does not block its own children.
        Files.setPosixFilePermissions(destination, if (writableFolders && attrs.isDirectory) mode + OWNER_WRITE else mode)
    }
    copyEntry(source, target)
}

/** Runs [block] while the owner has the [needed] permissions on [path], restores its mode and returns that mode. */
internal inline fun withOwnerAccess(path: Path, vararg needed: PosixFilePermission, block: () -> Unit): Set<PosixFilePermission> {
    val mode = Files.getPosixFilePermissions(path, NOFOLLOW_LINKS)
    val widen = !mode.containsAll(needed.asList())
    if (widen) Files.setPosixFilePermissions(path, mode + needed)
    try {
        block()
    } finally {
        if (widen) Files.setPosixFilePermissions(path, mode)
    }
    return mode
}

internal fun entriesOf(directory: Path): List<Path> = try {
    Files.newDirectoryStream(directory).use { it.toList() }
} catch (e: DirectoryIteratorException) {
    // Iterating a DirectoryStream reports I/O errors unchecked; callers handle IOException.
    throw e.cause ?: IOException(e)
}

/** [link] with the host prefix [from] replaced by [to] when it is an absolute address inside [from]; otherwise unchanged. */
private fun movedLink(link: Path, from: String, to: String): Path {
    val text = link.toString()
    return if (link.isAbsolute && text.startsWith("$from/")) link.fileSystem.getPath(to + text.substring(from.length)) else link
}

/** Repoints every symlink under [root] that is an absolute address inside [from] to the same place inside [to]. */
internal fun retargetLinks(root: Path, from: String, to: String) {
    withOwnerAccess(root, OWNER_READ, OWNER_EXECUTE) {
        for (entry in entriesOf(root)) {
            val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (attrs.isDirectory) {
                retargetLinks(entry, from, to)
            } else if (attrs.isSymbolicLink) {
                val link = Files.readSymbolicLink(entry)
                val moved = movedLink(link, from, to)
                if (moved != link) {
                    // Replacing a link writes to its directory, which may be read-only.
                    withOwnerAccess(root, OWNER_WRITE) {
                        Files.delete(entry)
                        Files.createSymbolicLink(entry, moved)
                    }
                }
            }
        }
    }
}
