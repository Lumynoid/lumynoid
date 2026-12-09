package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes

/** How the glibc (Debian stable arm64) rootfs is launched: apt and dpkg need fake root, /proc and an sbin PATH. */
internal object GlibcGuest {
    val PROOT_OPTIONS = listOf("-0", "--link2symlink")
    val BINDS = mapOf("/proc" to "/proc", "/dev/urandom" to "/dev/urandom", "/dev/zero" to "/dev/zero")
    val ENVIRONMENT = mapOf(
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "HOME" to "/root",
        "LANG" to "C",
        "DEBIAN_FRONTEND" to "noninteractive",
    )
}

/** The glibc rootfs installer and the release URL its archive is downloaded from after the owner approves. */
internal class GlibcEnvironment(val installer: RootfsInstaller, val releaseUrl: String) {
    val spec: RootfsSpec get() = installer.spec

    /** The pinned rootfs digest when that exact rootfs is installed, otherwise null. */
    fun installedDigest(): String? = if (installer.locate() != null) spec.sha256 else null
}

/**
 * Runs one command in the glibc guest with the given apt state binds. [root] is the host directory used as the guest root;
 * null means the shared base rootfs.
 */
internal fun interface AptGuest {
    suspend fun run(context: ToolContext, argv: List<String>, binds: Map<String, String>, root: Path?, timeoutMillis: Long): ProcessResult
}

internal data class PlannedPackage(
    val name: String,
    val version: String,
    val architecture: String,
    val url: String,
    val size: Long,
    val sha256: String,
) {
    init {
        require(PackagePlans.PACKAGE_NAME.matches(name)) { "Invalid package name" }
        require(VERSION.matches(version)) { "Invalid package version" }
        require(architecture == "arm64" || architecture == "all") { "Package is not arm64" }
        require(size >= 0) { "Invalid package size" }
        require(SHA256.matches(sha256)) { "Invalid package digest" }
        require(PackagePlans.sourceOf(url) != null) { "Package source is not allowed" }
    }

    companion object {
        val VERSION = Regex("[0-9][A-Za-z0-9.+~:\\-]{0,127}")
        val SHA256 = Regex("[0-9a-f]{64}")
    }
}

/**
 * The identity lines a plan's canonical text carries for its scope (AD-27): `project=` and `workspace=` for a project, `chat=`
 * for a plain chat's scratch. A project and a chat never produce the same lines, even when an adopted project's workspace ID
 * equals a conversation ID.
 */
internal fun planScopeLines(scope: WorkspaceScope): String = when (scope) {
    is WorkspaceScope.Project -> "project=${scope.projectId}\nworkspace=${scope.workspaceId}\n"
    is WorkspaceScope.ChatScratch -> "chat=${scope.conversationId}\n"
}

internal fun planScopeJson(scope: WorkspaceScope): JsonObject = buildJsonObject {
    when (scope) {
        is WorkspaceScope.Project -> {
            put("type", "project")
            put("projectId", scope.projectId)
            put("workspaceId", scope.workspaceId)
        }
        is WorkspaceScope.ChatScratch -> {
            put("type", "chat")
            put("conversationId", scope.conversationId)
        }
    }
}

/** Parses [planScopeJson]; anything else throws. */
internal fun planScopeOf(json: JsonObject): WorkspaceScope = when (json.getValue("type").jsonPrimitive.content) {
    "project" -> WorkspaceScope.Project(
        json.getValue("workspaceId").jsonPrimitive.content, json.getValue("projectId").jsonPrimitive.content,
    )
    "chat" -> WorkspaceScope.ChatScratch(json.getValue("conversationId").jsonPrimitive.content)
    else -> throw IllegalArgumentException("Unknown plan scope")
}

/**
 * The canonical result of resolving a request against verified repository metadata. The digest covers everything the
 * owner approves, so any change to the request, the packages, the environment or the scope (project or chat) produces a
 * different plan.
 */
internal class PackagePlan(
    /** The project, or the plain chat, whose task made the plan; only a task of the same scope may install it. */
    val scope: WorkspaceScope,
    val environmentVersion: String,
    val environmentSha256: String,
    /** SHA-256 of the target's `var/lib/dpkg/status`: the plan is only valid for exactly this installed state. */
    val stateSha256: String,
    requested: List<String>,
    packages: List<PlannedPackage>,
) {
    val requested: List<String> = requested.distinct().sorted()
    val packages: List<PlannedPackage> = packages.sortedBy { it.name }

    init {
        require(WorkspaceDirectories.isValid(scope, needProject = true)) { "Invalid plan identity" }
        require(PlannedPackage.SHA256.matches(environmentSha256) && ENVIRONMENT_VERSION.matches(environmentVersion)) { "Invalid environment" }
        require(PlannedPackage.SHA256.matches(stateSha256)) { "Invalid environment state" }
        require(this.requested.isNotEmpty() && this.requested.size <= PackagePlans.MAX_REQUEST)
        require(this.requested.all(PackagePlans.PACKAGE_NAME::matches))
        require(this.packages.isNotEmpty() && this.packages.size <= PackagePlans.MAX_PLAN_PACKAGES)
        require(this.packages.map { it.name }.toSet().size == this.packages.size) { "Duplicate package" }
    }

    val downloadBytes: Long get() = packages.sumOf { it.size }

    val source: String get() = packages.mapNotNull { PackagePlans.sourceOf(it.url) }.distinct().sorted().joinToString(", ")

    private val canonical: String = buildString {
        append("lumynoid-package-plan-v3\n")
        append("environment=").append(environmentVersion).append(' ').append(environmentSha256).append('\n')
        append("state=").append(stateSha256).append('\n')
        append(planScopeLines(scope))
        append("requested=").append(this@PackagePlan.requested.joinToString(",")).append('\n')
        for (p in this@PackagePlan.packages) {
            append("package=").append(p.name).append(' ').append(p.version).append(' ').append(p.architecture).append(' ')
                .append(p.size).append(' ').append(p.sha256).append(' ').append(p.url).append('\n')
        }
    }

    val digest: String = sha256Hex(canonical.encodeToByteArray())

    fun toJson(): String = buildJsonObject {
        put("format", FORMAT)
        put("digest", digest)
        put("scope", planScopeJson(scope))
        put("environmentVersion", environmentVersion)
        put("environmentSha256", environmentSha256)
        put("stateSha256", stateSha256)
        put("requested", buildJsonArray { requested.forEach { add(JsonPrimitive(it)) } })
        put("packages", buildJsonArray {
            for (p in packages) add(buildJsonObject {
                put("name", p.name)
                put("version", p.version)
                put("architecture", p.architecture)
                put("url", p.url)
                put("size", p.size)
                put("sha256", p.sha256)
            })
        })
    }.toString()

    companion object {
        /** 3 since 6.17: the scope replaced the project and workspace IDs. A format-2 file is refused: plan again. */
        private const val FORMAT = 3
        val ENVIRONMENT_VERSION = Regex("[a-z0-9.\\-]+")

        /** Parses a stored plan and recomputes its digest; any malformed or altered file throws. */
        fun fromJson(text: String): PackagePlan {
            val root = Json.parseToJsonElement(text).jsonObject
            require(root.getValue("format").jsonPrimitive.long == FORMAT.toLong()) { "Unsupported plan format" }
            val plan = PackagePlan(
                planScopeOf(root.getValue("scope").jsonObject),
                root.getValue("environmentVersion").jsonPrimitive.content,
                root.getValue("environmentSha256").jsonPrimitive.content,
                root.getValue("stateSha256").jsonPrimitive.content,
                root.getValue("requested").jsonArray.map { it.jsonPrimitive.content },
                root.getValue("packages").jsonArray.map {
                    val p = it.jsonObject
                    PlannedPackage(
                        p.getValue("name").jsonPrimitive.content, p.getValue("version").jsonPrimitive.content,
                        p.getValue("architecture").jsonPrimitive.content, p.getValue("url").jsonPrimitive.content,
                        p.getValue("size").jsonPrimitive.long, p.getValue("sha256").jsonPrimitive.content,
                    )
                },
            )
            require(root.getValue("digest").jsonPrimitive.content == plan.digest) { "Plan digest mismatch" }
            return plan
        }
    }
}

internal sealed interface AptResolution {
    /** [alreadyInstalled] are requested names apt reported as already at the newest version. */
    data class Resolved(val packages: List<PlannedPackage>, val alreadyInstalled: List<String>) : AptResolution
    data class Rejected(val reason: String) : AptResolution
}

/** Turns `apt-get install --print-uris` output into planned packages, or a clear reason. Pure, so it is unit tested. */
internal fun resolveAptInstall(requested: List<String>, exitCode: Int, output: String): AptResolution {
    val lines = output.lines().map { it.trim() }
    if (exitCode != 0) {
        val errors = lines.filter { it.startsWith("E:") }.take(4).joinToString(" ") { it.take(200) }
        val missing = errors.contains("Unable to locate package") || errors.contains("no installation candidate") ||
            errors.contains("is not available") || errors.contains("Couldn't find any package")
        return AptResolution.Rejected(
            (if (missing) "A requested package was not found or has no arm64 candidate in Debian stable. " else "apt could not plan the request. ") +
                errors.ifEmpty { "apt-get exited with code $exitCode." },
        )
    }
    val packages = mutableListOf<PlannedPackage>()
    for (line in lines) {
        if (!line.startsWith("'")) continue
        val match = URI_LINE.matchEntire(line)
            ?: return AptResolution.Rejected("apt printed a download line this app cannot verify.")
        val (uri, file, size, sha256) = match.destructured
        val parts = file.removeSuffix(".deb").split('_')
        if (!file.endsWith(".deb") || parts.size != 3) return AptResolution.Rejected("apt printed an unexpected package file name.")
        val (name, encodedVersion, architecture) = parts
        if (architecture != "arm64" && architecture != "all") {
            return AptResolution.Rejected("$name is built for $architecture, not arm64.")
        }
        // The local file name carries the epoch (`1%3a2.0-1`); the pool file name in the URL never does.
        val poolFile = "${name}_${encodedVersion.replace(EPOCH, "")}_$architecture.deb"
        // apt percent-encodes the URL (`+` as %2b, `~` as %7e) but not the local file name.
        val decodedPath = try {
            URI(uri).path
        } catch (_: Exception) {
            return AptResolution.Rejected("apt printed an invalid download address.")
        }
        if (!decodedPath.endsWith("/$poolFile")) return AptResolution.Rejected("apt printed a download address that does not match $file.")
        packages += try {
            PlannedPackage(name, encodedVersion.replace("%3a", ":", ignoreCase = true), architecture, uri, size.toLong(), sha256)
        } catch (_: IllegalArgumentException) {
            return AptResolution.Rejected("$name has a version, size, digest or source that is not allowed.")
        }
    }
    if (packages.map { it.name }.toSet().size != packages.size) return AptResolution.Rejected("apt listed a package twice.")
    if (packages.size > PackagePlans.MAX_PLAN_PACKAGES) return AptResolution.Rejected("The request needs too many packages.")
    val already = requested.filter { name -> lines.any { it.startsWith("$name is already the newest version") } }
    // apt honors globs, regexes and trailing +/-: a name that is not itself resolved may stand for other packages.
    val unmatched = requested.filter { name -> name !in already && packages.none { it.name == name } }
    if (unmatched.isNotEmpty()) {
        return AptResolution.Rejected("apt did not resolve ${unmatched.joinToString(", ")} to a package of that exact name.")
    }
    if (packages.isEmpty()) {
        return AptResolution.Rejected(
            if (already.isNotEmpty()) "Already installed at the newest version: ${already.joinToString(", ")}. Nothing to plan."
            else "apt resolved the request to no packages to download.",
        )
    }
    return AptResolution.Resolved(packages, already)
}

private val EPOCH = Regex("^[0-9]+%3a", RegexOption.IGNORE_CASE)
private val URI_LINE = Regex("'([^']+)' (\\S+) (\\d+) SHA256:([0-9a-f]{64})")

/**
 * Null when [after] is exactly [before] plus the planned packages (a planned package replaces any installed version),
 * and every entry is fully installed; otherwise the reason it is not.
 */
internal fun dpkgMismatch(before: Map<String, DpkgEntry>, plan: PackagePlan, after: Map<String, DpkgEntry>): String? {
    after.entries.firstOrNull { it.value.status != "install ok installed" }
        ?.let { return "dpkg left ${it.key} in state '${it.value.status}'." }
    val plannedNames = plan.packages.map { it.name }.toSet()
    val expected = before.mapValues { it.value.version }.toMutableMap()
    for (p in plan.packages) expected[p.name] = p.version
    val missing = (expected.keys - after.keys).sorted()
    if (missing.isNotEmpty()) return "dpkg result is missing ${missing.take(4).joinToString(", ")}."
    val extra = (after.keys - expected.keys).sorted()
    if (extra.isNotEmpty()) return "dpkg installed packages that are not in the plan: ${extra.take(4).joinToString(", ")}."
    for ((name, version) in expected) {
        val actual = after.getValue(name).version
        if (actual != version) return "dpkg has $name $actual instead of $version."
    }
    for (p in plan.packages) {
        if (after.getValue(p.name).architecture != p.architecture) return "dpkg has ${p.name} for another architecture than planned."
    }
    for ((name, entry) in before) {
        if (name !in plannedNames && after.getValue(name).architecture != entry.architecture) {
            return "dpkg changed the architecture of $name, which is not in the plan."
        }
    }
    return null
}

/**
 * Package tools for project chats and plain chats (AD-27, AD-28). There is one package environment for the whole app: `root` in [environmentDirectory],
 * a copy of the glibc base rootfs made at the first install, with its `root.old`, `.stage-*` and apt state beside it. A plan
 * resolves a request against it; an install applies exactly that plan through a staging copy that replaces `root` by a single
 * rename. A removal plan and a removal work the same way, with `dpkg --purge` on the staging copy. Plans stay per scope in
 * [directories]: `package-plans/<workspaceId>` for a project, `chat-workspaces/<conversationId>/plans` for a plain chat. Tool
 * instances are built per task so that [assess] and [describe], which see only arguments, are bound to the task's scope.
 */
internal class PackagePlans(
    /** Each scope's plan folder (only its pending `plan.json` and `remove-plan.json`) and, for the run tool, its workspace. */
    private val directories: WorkspaceDirectories,
    /** `package-env`: the shared package environment. */
    private val environmentDirectory: Path,
    private val environment: GlibcEnvironment,
    private val guest: AptGuest,
    private val redact: (String) -> String = { it },
    /** Starts programs from the shared `root` for [PackageRunTool]; null leaves the run tool out. */
    private val runGuest: PackageRunGuest? = null,
    /** Free bytes on the volume holding a path; a removal first checks that its staging copy fits. */
    private val usableSpace: (Path) -> Long = ::freeSpaceOf,
    /** Per-task skill copies bound at /skills for [PackageRunTool] only; null binds no /skills. */
    private val skillCopies: SkillWorkingCopies? = null,
) {
    /** Guards everything that reads or changes the shared environment: plans, install, removal, run and [installedRoot]. */
    private val lock = Mutex()

    /**
     * The package tools of a project chat or of a plain chat, which works in its own scratch workspace (AD-27); empty without a
     * valid scope (a pending legacy chat). [interactive] is false for scheduled tasks, which never get the run or removal tools:
     * each run and each removal needs the owner in the chat.
     */
    fun tools(context: ToolContext, interactive: Boolean = true): List<Tool> {
        val scope = context.scope?.takeIf { WorkspaceDirectories.isValid(it, needProject = true) } ?: return emptyList()
        // The base rootfs a first plan needs comes from shell_runtime_setup ([SETUP_REQUIRED]); there is no second setup tool.
        val tools = listOf(PlanTool(scope), InstallTool(scope))
        if (!interactive) return tools
        val removal = listOf(RemovePlanTool(scope), RemoveTool(scope))
        val guest = runGuest ?: return tools + removal
        return tools + removal + PackageRunTool(scope, this, directories, guest, redact, skillCopies)
    }

    /**
     * The shared installed root, or null when nothing is installed yet. Runs under the environment lock, so it waits for an
     * install in progress and first repairs an interrupted rename.
     */
    suspend fun installedRoot(): Path? = withInstalledRoot { it }

    /**
     * Runs [block] with the shared installed root (null when nothing is installed) while holding the environment lock that
     * installs and plans also take, so a program never runs in a root that is being swapped and an install waits for the
     * program. An interrupted swap is repaired first.
     */
    suspend fun <T> withInstalledRoot(block: suspend (Path?) -> T): T = lock.withLock {
        val root = withContext(Dispatchers.IO) {
            val directory = existingEnvironmentDirectory() ?: return@withContext null
            recover(directory)
            directory.resolve(ROOT_DIR).takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) && readMarker(it) != null }
        }
        block(root)
    }

    private fun failure(message: String) = ToolOutcome(message, succeeded = false)

    private fun tail(output: String) = redact(output).trim().takeLast(1_200)

    // --- target environment: the shared root once something is installed, otherwise the base rootfs

    /**
     * The rootfs a plan is made against and an install copies from, plus the environment it descends from. [fromBase] is true
     * for the base rootfs itself, before anything is installed.
     */
    private class Target(val rootfs: Path, val environmentVersion: String, val environmentSha256: String, val fromBase: Boolean)

    /**
     * The shared environment directory, created on first use. It must be a real directory, never a link, and its real path
     * is what the guest gets as its root: link2symlink records absolute host paths, so every caller must use this one form.
     */
    private fun environmentDirectory(): Path {
        if (!Files.exists(environmentDirectory, NOFOLLOW_LINKS)) Files.createDirectories(environmentDirectory)
        return existingEnvironmentDirectory() ?: throw IOException("Invalid package environment directory")
    }

    /** The same checks as [environmentDirectory] without creating anything; null when it is absent or invalid. */
    private fun existingEnvironmentDirectory(): Path? {
        if (!Files.isDirectory(environmentDirectory, NOFOLLOW_LINKS)) return null
        return environmentDirectory.toRealPath().takeIf { ':' !in it.toString() }
    }

    /** The shared root as it is right now, read-only: `root`, or `root.old` while a rename was interrupted. */
    private fun environmentRootOf(directory: Path?): Path? {
        if (directory == null) return null
        return listOf(ROOT_DIR, ROOT_OLD_DIR).map(directory::resolve).firstOrNull { Files.isDirectory(it, NOFOLLOW_LINKS) }
    }

    /** Null when there is no usable environment. Never creates or repairs anything. */
    private fun targetOf(directory: Path? = existingEnvironmentDirectory()): Target? {
        if (environmentRootOf(directory) != null) return sharedTargetOf(directory)
        val base = environment.installer.locate() ?: return null
        return Target(base, environment.spec.version, environment.spec.sha256, fromBase = true)
    }

    /** The shared root as a target, never the base rootfs; null when nothing is installed or the root has no valid marker. */
    private fun sharedTargetOf(directory: Path?): Target? {
        val sharedRoot = environmentRootOf(directory) ?: return null
        val (version, sha256) = readMarker(sharedRoot) ?: return null
        return Target(sharedRoot, version, sha256, fromBase = false)
    }

    private fun readMarker(root: Path): Pair<String, String>? {
        val parts = readSmallFile(root.resolve(ROOT_MARKER), 512L)?.decodeToString()?.trim()?.split(' ') ?: return null
        if (parts.size != 2 || !PackagePlan.ENVIRONMENT_VERSION.matches(parts[0]) || !PlannedPackage.SHA256.matches(parts[1])) return null
        return parts[0] to parts[1]
    }

    private fun readStatus(rootfs: Path): ByteArray? = readSmallFile(rootfs.resolve("var/lib/dpkg/status"), STATUS_LIMIT)

    private fun writeMarker(root: Path, version: String, sha256: String) {
        // The copied marker keeps its mode, which a program may have made read-only.
        Files.deleteIfExists(root.resolve(ROOT_MARKER))
        Files.write(root.resolve(ROOT_MARKER), "$version $sha256\n".encodeToByteArray())
    }

    /** The names the owner asked to install ([ROOT_REQUESTED]); lines that are not package names are skipped. */
    private fun readRequestedList(root: Path): Set<String> =
        readSmallFile(root.resolve(ROOT_REQUESTED), LIST_LIMIT)?.decodeToString()?.lines()?.map { it.trim() }
            ?.filter(PACKAGE_NAME::matches)?.toSet().orEmpty()

    /**
     * The packages of the base system: the root's [ROOT_BASE] list, or the installed packages of the located base rootfs when
     * that list is missing, empty or malformed. Null when neither can be read; a removal then refuses, it never assumes that
     * nothing is protected.
     */
    private fun protectedBase(root: Path): Set<String>? {
        val listed = readSmallFile(root.resolve(ROOT_BASE), LIST_LIMIT)?.decodeToString()?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }
        if (!listed.isNullOrEmpty() && listed.all(PACKAGE_NAME::matches)) return listed.toSet()
        val base = environment.installer.locate() ?: return null
        return readStatus(base)?.let(::parseDpkgStatus)?.filterValues { it.installed }?.keys?.takeIf { it.isNotEmpty() }
    }

    private fun writeNameList(root: Path, file: String, names: Collection<String>) {
        Files.deleteIfExists(root.resolve(file))
        Files.write(root.resolve(file), names.sorted().joinToString("") { "$it\n" }.encodeToByteArray())
    }

    /** Null for anything but a readable regular file within [limit]: a program in the root can change its own files. */
    private fun readSmallFile(file: Path, limit: Long): ByteArray? = try {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > limit) null else Files.readAllBytes(file)
    } catch (_: IOException) {
        null
    }

    /**
     * Repairs what a crash or kill can leave behind; only call under the environment lock. A lone `root.old` is the last good
     * environment of an interrupted swap and comes back; a `root.old` next to `root` is a finished swap's leftover.
     */
    private fun recover(directory: Path) {
        Files.newDirectoryStream(directory, "$STAGE_PREFIX*").use { it.toList() }.forEach(::forceDeleteTree)
        val root = directory.resolve(ROOT_DIR)
        val old = directory.resolve(ROOT_OLD_DIR)
        if (!Files.exists(old, NOFOLLOW_LINKS)) return
        if (Files.exists(root, NOFOLLOW_LINKS)) forceDeleteTree(old) else Files.move(old, root, ATOMIC_MOVE)
    }

    /** Creates the shared apt state, bound over the guest's apt directories, with an empty archive cache. */
    private fun prepareApt(directory: Path): Map<String, String> {
        val apt = ensureDirectory(directory, APT_DIR)
        val lists = ensureDirectory(apt, "lists")
        ensureDirectory(lists, "partial")
        val cache = ensureDirectory(apt, "cache")
        // --print-uris lists only archives that are not cached, and an install must see only its own downloads.
        forceDeleteTree(cache.resolve("archives"))
        ensureDirectory(ensureDirectory(cache, "archives"), "partial")
        return mapOf(lists.toString() to "/var/lib/apt/lists", cache.toString() to "/var/cache/apt")
    }

    /** The plan digest that owns the apt lists, or null when no plan does (missing, unreadable or malformed owner file). */
    private fun listsOwner(directory: Path): String? =
        readSmallFile(directory.resolve(APT_LISTS_OWNER), 128L)?.decodeToString()?.trim()?.takeIf(PlannedPackage.SHA256::matches)

    private inner class PlanTool(private val scope: WorkspaceScope) : Tool {
        override val name = "shell_package_plan"
        override val workspaceNeed = WorkspaceNeed.ANY
        override val description =
            "Resolve Debian arm64 (glibc) packages and their dependencies into a plan against the package environment that all " +
                "chats and projects share, after the owner approves contacting the Debian repository. Nothing is downloaded or installed. " +
                "Then call shell_package_install with the plan digest."
        override val inputSchema = PACKAGES_SCHEMA

        override fun assess(args: JsonObject) = if (names(args) == null) RiskAssessment.DENIED else RiskAssessment.EGRESS

        override fun describe(args: JsonObject): UiText {
            val target = targetOf()
            return UiText(
                "package_plan", mapOf(
                    "packages" to JsonPrimitive(names(args).orEmpty().joinToString(", ")),
                    "source" to JsonPrimitive(SOURCES.joinToString(", ")),
                    "environment" to JsonPrimitive(
                        environmentText(target?.environmentVersion ?: environment.spec.version, target?.environmentSha256 ?: environment.spec.sha256),
                    ),
                ),
            )
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            val requested = names(args) ?: return failure("Invalid package request.")
            return lock.withLock {
                withContext(Dispatchers.IO) {
                    try {
                        plan(context, requested)
                    } catch (_: UserlandSetupRequired) {
                        failure(SETUP_REQUIRED)
                    } catch (_: IOException) {
                        failure("Could not prepare the package state.")
                    }
                }
            }
        }

        private suspend fun plan(context: ToolContext, requested: List<String>): ToolOutcome {
            val existing = existingEnvironmentDirectory()
            if (targetOf(existing) == null) return failure(if (environmentRootOf(existing) != null) ENVIRONMENT_DAMAGED else SETUP_REQUIRED)
            val directory = environmentDirectory()
            recover(directory)
            val target = targetOf(directory) ?: return failure(ENVIRONMENT_DAMAGED)
            val status = readStatus(target.rootfs) ?: return failure(ENVIRONMENT_DAMAGED)
            // A new request supersedes this scope's previous plan, even if this one fails. Other chats and projects keep theirs.
            val planDirectory = directories.plans(scope)
            Files.deleteIfExists(planDirectory.resolve(PLAN_FILE))
            // The lists this plan refreshes belong to no plan until it is saved.
            forceDeleteTree(directory.resolve(APT_LISTS_OWNER))
            val binds = prepareApt(directory)

            val update = guest.run(
                context, listOf("/usr/bin/apt-get", "-q") + APT_STATE_OPTIONS + listOf("update", "--error-on=any"),
                binds, target.rootfs, UPDATE_TIMEOUT_MILLIS,
            )
            when (update) {
                ProcessResult.Deadline -> return failure("Fetching package metadata exceeded its deadline.")
                is ProcessResult.Exited -> if (update.code != 0) {
                    return failure("Could not fetch verified package metadata (exit ${update.code}). ${tail(update.output)}")
                }
            }
            val install = guest.run(
                context,
                listOf("/usr/bin/apt-get", "-q") + APT_STATE_OPTIONS + listOf("-o", "Acquire::ForceHash=SHA256") +
                    listOf("install", "-y", "--no-install-recommends", "--no-remove", "--print-uris") + requested,
                binds, target.rootfs, PRINT_URIS_TIMEOUT_MILLIS,
            )
            val printed = when (install) {
                ProcessResult.Deadline -> return failure("Resolving the package plan exceeded its deadline.")
                is ProcessResult.Exited -> install
            }
            val resolved = when (val result = resolveAptInstall(requested, printed.code, redact(printed.output))) {
                is AptResolution.Rejected -> return failure("${result.reason} No plan was saved.")
                is AptResolution.Resolved -> result
            }
            val plan = try {
                PackagePlan(
                    scope, target.environmentVersion, target.environmentSha256, sha256Hex(status), requested, resolved.packages,
                )
            } catch (_: IllegalArgumentException) {
                return failure("The resolved plan is not valid. No plan was saved.")
            }
            // Only this plan's install may reuse these lists; another plan's install fetches its own first. Written before the
            // plan, so a failed write never leaves a saved plan behind.
            write(directory.resolve(APT_LISTS_OWNER), "${plan.digest}\n")
            write(planDirectory.resolve(PLAN_FILE), plan.toJson())
            return ToolOutcome(summary(plan, target, resolved.alreadyInstalled), target = plan.digest, succeeded = true)
        }

        private fun summary(plan: PackagePlan, target: Target, already: List<String>) = buildString {
            append("Package plan ").append(plan.digest).append('\n')
            append("Environment: ").append(environmentText(target.environmentVersion, target.environmentSha256)).append('\n')
            append("Source: ").append(plan.source).append('\n')
            append("Requested:\n").append(requestedLines(plan)).append('\n')
            append("Dependencies:\n").append(dependencyLines(plan)).append('\n')
            if (already.isNotEmpty()) append("Already installed: ").append(already.joinToString(", ")).append('\n')
            append("Download size: ").append(plan.downloadBytes).append(" bytes\n")
            append("Nothing was downloaded or installed. To ask the owner to approve and install this exact plan, call shell_package_install ")
                .append("with plan \"").append(plan.digest).append("\".")
        }
    }

    /** A failed install or removal step; the caller reports it with "The installed packages are unchanged." */
    private class MutationFailure(message: String) : Exception(message)

    private inner class InstallTool(private val scope: WorkspaceScope) : Tool {
        override val name = "shell_package_install"
        override val workspaceNeed = WorkspaceNeed.ANY
        override val description =
            "Ask the owner to approve a saved package plan by its digest, then download exactly those packages, verify them, and " +
                "install them in the Linux package environment that all chats and projects share, so every chat and project can run " +
                "them. Fails without changing the environment if anything differs from the plan or the installed packages changed since it was made."
        override val inputSchema = PLAN_DIGEST_SCHEMA

        /**
         * Depends only on the stored plan's identity, never on the live environment: an install from another chat or project while
         * this card waits must not void the approval, so that [execute] can refuse the plan with [STALE_PLAN] instead.
         */
        override fun assess(args: JsonObject) = if (storedPlan(args) == null) RiskAssessment.DENIED else RiskAssessment.PERSISTENT

        /** Reads the stored plan on every call, so a changed plan changes the card and voids the approval. Every field comes from the plan. */
        override fun describe(args: JsonObject): UiText {
            val plan = storedPlan(args)
                ?: return UiText("package_install", mapOf("plan" to JsonPrimitive(digestArg(args).orEmpty())))
            return UiText(
                "package_install", mapOf(
                    "plan" to JsonPrimitive(plan.digest),
                    "packages" to JsonPrimitive(requestedLines(plan)),
                    "dependencies" to JsonPrimitive(dependencyLines(plan)),
                    "source" to JsonPrimitive(plan.source),
                    "environment" to JsonPrimitive(environmentText(plan.environmentVersion, plan.environmentSha256)),
                    "sizeBytes" to JsonPrimitive(plan.downloadBytes),
                ),
            )
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome = lock.withLock {
            withContext(Dispatchers.IO) {
                currentPlan(args) ?: return@withContext failure(STALE_PLAN)
                try {
                    val directory = environmentDirectory()
                    recover(directory)
                    val plan = currentPlan(args) ?: return@withContext failure(STALE_PLAN)
                    install(plan, directory, context)
                } catch (e: IOException) {
                    failure("Installation could not be completed: ${tail(e.message.orEmpty())}. The installed packages are unchanged.")
                }
            }
        }

        /**
         * The stored plan when it is exactly the approved digest for this task's scope. A plan of another chat or project, or a
         * format-2 file from before 6.17, is never accepted: plan again.
         */
        private fun storedPlan(args: JsonObject): PackagePlan? {
            val digest = digestArg(args) ?: return null
            val plan = loadPlan(scope) ?: return null
            if (plan.digest != digest || plan.scope != scope) return null
            return plan
        }

        /**
         * [storedPlan] when the environment and installed-package state are still the ones it was made against. An install
         * from any chat or project changes that state, so it makes every other pending plan stale. Call only under the lock.
         */
        private fun currentPlan(args: JsonObject): PackagePlan? {
            val plan = storedPlan(args) ?: return null
            val target = targetOf() ?: return null
            if (plan.environmentVersion != target.environmentVersion || plan.environmentSha256 != target.environmentSha256) return null
            val status = readStatus(target.rootfs) ?: return null
            if (plan.stateSha256 != sha256Hex(status)) return null
            return plan
        }

        private suspend fun install(plan: PackagePlan, directory: Path, context: ToolContext): ToolOutcome {
            val source = targetOf(directory) ?: return failure(ENVIRONMENT_DAMAGED)
            val stage = Files.createTempDirectory(directory, STAGE_PREFIX)
            try {
                copyRootfsTree(source.rootfs, stage)
                val staged = readStatus(stage) ?: throw MutationFailure("The copied environment has no dpkg status.")
                if (sha256Hex(staged) != plan.stateSha256) {
                    throw MutationFailure("The installed packages changed while the environment was copied. Request a new plan.")
                }
                val before = parseDpkgStatus(staged) ?: throw MutationFailure("The installed package list could not be read.")

                // Lists are reused only when this plan fetched them: another project's plan may have refreshed them since,
                // and the pinned versions may be gone from the newer index. Foreign or unowned lists are fetched again.
                if (listsOwner(directory) != plan.digest) {
                    forceDeleteTree(directory.resolve("$APT_DIR/lists"))
                    forceDeleteTree(directory.resolve(APT_LISTS_OWNER))
                }
                val binds = prepareApt(directory)
                val archives = directory.resolve("$APT_DIR/cache/archives")
                val pins = plan.packages.map { "${it.name}=${it.version}" }
                // Apt lists are removed after every attempt, so a retry fetches (signed) metadata again before it downloads.
                if (!hasLists(directory)) runApt(context, stage, binds, listOf("update", "--error-on=any"), UPDATE_TIMEOUT_MILLIS, "Fetching package metadata")
                runApt(
                    context, stage, binds,
                    listOf("install", "--download-only", "-y", "--no-install-recommends", "--no-remove") + pins,
                    DOWNLOAD_TIMEOUT_MILLIS, "Downloading the planned packages",
                )
                verifyArchives(plan, archives)
                runApt(
                    context, stage, binds,
                    listOf("install", "--no-download", "-y", "--no-install-recommends", "--no-remove") + pins,
                    INSTALL_TIMEOUT_MILLIS, "Installing the planned packages",
                )

                val after = readStatus(stage)?.let(::parseDpkgStatus) ?: throw MutationFailure("The installed package list could not be read after installing.")
                dpkgMismatch(before, plan, after)?.let { throw MutationFailure("The dpkg result differs from the plan: $it") }
                // PRoot's link2symlink records faked hard links as symlinks with the absolute host path of the rootfs they
                // were made in; point them at the place the staging copy is about to take.
                retargetLinks(stage, stage.toString(), directory.resolve(ROOT_DIR).toString())
                writeMarker(stage, plan.environmentVersion, plan.environmentSha256)
                // What the owner asked for is never removed as an orphan later; the base list protects the base system.
                writeNameList(stage, ROOT_REQUESTED, (readRequestedList(stage) + plan.requested).filter { it in after })
                if (source.fromBase) writeNameList(stage, ROOT_BASE, before.keys)

                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) { commit(directory, stage) }
                return ToolOutcome(
                    buildString {
                        append("Installed ").append(plan.packages.size).append(" package(s) in the shared package environment")
                        append(" (plan ").append(plan.digest).append("). The dpkg result matches the plan, and every chat and project can run them.\n")
                        plan.packages.forEach { append(it.name).append(' ').append(it.version).append('\n') }
                    }.trim(),
                    target = plan.digest, succeeded = true,
                )
            } catch (e: MutationFailure) {
                return failure("${e.message} The installed packages are unchanged.")
            } finally {
                // Best effort: a failure here must not hide the real result (a committed install is not "unchanged").
                // Leftovers are removed by `recover` and `prepareApt`. The lists owner goes with the lists under APT_DIR.
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { forceDeleteTree(stage) }
                    runCatching { forceDeleteTree(directory.resolve(APT_DIR)) }
                }
            }
        }

        private suspend fun runApt(context: ToolContext, stage: Path, binds: Map<String, String>, apt: List<String>, timeout: Long, step: String) {
            when (val result = guest.run(context, listOf("/usr/bin/apt-get", "-q") + apt, binds, stage, timeout)) {
                ProcessResult.Deadline -> throw MutationFailure("$step exceeded its deadline.")
                is ProcessResult.Exited -> if (result.code != 0) throw MutationFailure("$step failed (exit ${result.code}). ${tail(result.output)}")
            }
        }

        private fun hasLists(directory: Path): Boolean = Files.list(directory.resolve("$APT_DIR/lists")).use { entries ->
            entries.anyMatch { it.fileName.toString().let { name -> name != "partial" && name != "lock" } }
        }

        /** The download folder holds exactly the planned `.deb` files, each with the planned size and SHA-256. */
        private fun verifyArchives(plan: PackagePlan, archives: Path) {
            val expected = plan.packages.associateBy { archiveName(it) }
            val seen = mutableSetOf<String>()
            Files.newDirectoryStream(archives).use { it.toList() }.forEach { entry ->
                val name = entry.fileName.toString()
                if (name == "lock" && Files.isRegularFile(entry, NOFOLLOW_LINKS)) return@forEach
                if (name == "partial") {
                    if (!Files.isDirectory(entry, NOFOLLOW_LINKS) || Files.list(entry).use { it.findAny().isPresent }) {
                        throw MutationFailure("An incomplete download was left behind.")
                    }
                    return@forEach
                }
                val planned = expected[name] ?: throw MutationFailure("Apt downloaded a file that is not in the plan.")
                if (!Files.isRegularFile(entry, NOFOLLOW_LINKS) || Files.size(entry) != planned.size) {
                    throw MutationFailure("${planned.name} does not have the planned size.")
                }
                if (sha256Hex(entry) != planned.sha256) throw MutationFailure("${planned.name} does not match the planned SHA-256.")
                seen += name
            }
            val missing = expected.keys - seen
            if (missing.isNotEmpty()) throw MutationFailure("The planned package ${expected.getValue(missing.sorted().first()).name} was not downloaded.")
        }
    }

    private inner class RemovePlanTool(private val scope: WorkspaceScope) : Tool {
        override val name = "shell_package_remove_plan"
        override val workspaceNeed = WorkspaceNeed.ANY
        override val description =
            "Work out what removing installed Debian packages from the package environment that all chats and projects share would do: the " +
                "requested packages, the packages that depend on them or were only needed by them, and the space freed. Nothing " +
                "is removed. Refuses packages that are not installed or belong to the Debian base system. Then call " +
                "shell_package_remove with the plan digest."
        override val inputSchema = PACKAGES_SCHEMA

        override fun assess(args: JsonObject) = if (names(args) == null) RiskAssessment.DENIED else RiskAssessment.READ_ONLY

        override fun describe(args: JsonObject) =
            UiText("package_remove_plan", mapOf("packages" to JsonPrimitive(names(args).orEmpty().joinToString(", "))))

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            val requested = names(args) ?: return failure("Invalid package request.")
            return lock.withLock {
                withContext(Dispatchers.IO) {
                    try {
                        plan(requested)
                    } catch (_: IOException) {
                        failure("Could not read the installed packages. No plan was saved.")
                    }
                }
            }
        }

        private fun plan(requested: List<String>): ToolOutcome {
            // A new request supersedes this scope's previous removal plan, even if it is refused. Nothing is created
            // for a refusal, and the install plan is never touched.
            directories.existingPlans(scope)?.let { Files.deleteIfExists(it.resolve(REMOVE_PLAN_FILE)) }
            val directory = existingEnvironmentDirectory() ?: return failure(NO_PACKAGES)
            recover(directory)
            if (environmentRootOf(directory) == null) return failure(NO_PACKAGES)
            val target = sharedTargetOf(directory) ?: return failure(ENVIRONMENT_DAMAGED)
            val status = readStatus(target.rootfs) ?: return failure(ENVIRONMENT_DAMAGED)
            val entries = parseDpkgStatus(status) ?: return failure(ENVIRONMENT_DAMAGED)
            val resolved = when (
                val result = resolveRemoval(requested, entries, protectedBase(target.rootfs), readRequestedList(target.rootfs))
            ) {
                is RemovalResolution.Rejected -> return failure("${result.reason} No plan was saved, and nothing was removed.")
                is RemovalResolution.Resolved -> result
            }
            val plan = try {
                RemovalPlan(
                    scope, target.environmentVersion, target.environmentSha256, sha256Hex(status),
                    resolved.requested, resolved.alsoRemoved, resolved.freedBytes,
                )
            } catch (_: IllegalArgumentException) {
                return failure("The removal plan is not valid. No plan was saved, and nothing was removed.")
            }
            write(directories.plans(scope).resolve(REMOVE_PLAN_FILE), plan.toJson())
            return ToolOutcome(
                buildString {
                    append("Removal plan ").append(plan.digest).append('\n')
                    append("Environment: ").append(environmentText(plan.environmentVersion, plan.environmentSha256)).append('\n')
                    append("Remove:\n").append(plan.requestedLines).append('\n')
                    append("Also removed:\n").append(plan.alsoRemovedLines).append('\n')
                    append("Space freed (estimate): ").append(plan.freedBytes).append(" bytes\n")
                    append("Nothing was removed. To ask the owner to approve and remove exactly these packages from every chat and project, ")
                        .append("call shell_package_remove with plan \"").append(plan.digest).append("\".")
                },
                target = plan.digest, succeeded = true,
            )
        }
    }

    private inner class RemoveTool(private val scope: WorkspaceScope) : Tool {
        override val name = "shell_package_remove"
        override val workspaceNeed = WorkspaceNeed.ANY
        override val description =
            "Ask the owner to approve a saved removal plan by its digest (from shell_package_remove_plan), then purge exactly those " +
                "packages from the Linux package environment that all chats and projects share, so no chat or project can run them any " +
                "more. Fails without changing the environment if the installed packages changed since the plan was made."
        override val inputSchema = PLAN_DIGEST_SCHEMA

        /** Depends only on the stored plan's identity, so another chat's or project's install does not void a waiting card. */
        override fun assess(args: JsonObject) = if (storedPlan(args) == null) RiskAssessment.DENIED else RiskAssessment.DESTRUCTIVE

        /** Every field comes from the stored plan: the card shows exactly the set that is purged. */
        override fun describe(args: JsonObject): UiText {
            val plan = storedPlan(args)
                ?: return UiText("package_remove", mapOf("plan" to JsonPrimitive(digestArg(args).orEmpty())))
            return UiText(
                "package_remove", mapOf(
                    "plan" to JsonPrimitive(plan.digest),
                    "packages" to JsonPrimitive(plan.requestedLines),
                    "alsoRemoved" to JsonPrimitive(plan.alsoRemovedLines),
                    "freedBytes" to JsonPrimitive(plan.freedBytes),
                    "environment" to JsonPrimitive(environmentText(plan.environmentVersion, plan.environmentSha256)),
                ),
            )
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome = lock.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val directory = existingEnvironmentDirectory() ?: return@withContext failure(STALE_PLAN)
                    recover(directory)
                    val plan = currentPlan(args, directory) ?: return@withContext failure(STALE_PLAN)
                    remove(plan, directory, context)
                } catch (e: IOException) {
                    failure("The removal could not be completed: ${tail(e.message.orEmpty())}. The installed packages are unchanged.")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RuntimeException) {
                    // Nothing throws after the swap, so an unexpected error still means `root` is untouched. Report it instead
                    // of ending the task without a result.
                    failure("The removal could not be completed (${e.javaClass.simpleName}: ${tail(e.message.orEmpty())}). The installed packages are unchanged.")
                }
            }
        }

        private fun storedPlan(args: JsonObject): RemovalPlan? {
            val digest = digestArg(args) ?: return null
            val plan = loadRemovePlan(scope) ?: return null
            if (plan.digest != digest || plan.scope != scope) return null
            return plan
        }

        /** [storedPlan] when the shared root still has the environment and dpkg state it was made against. Only under the lock. */
        private fun currentPlan(args: JsonObject, directory: Path?): RemovalPlan? {
            val plan = storedPlan(args) ?: return null
            val target = sharedTargetOf(directory) ?: return null
            if (plan.environmentVersion != target.environmentVersion || plan.environmentSha256 != target.environmentSha256) return null
            val status = readStatus(target.rootfs) ?: return null
            if (plan.stateSha256 != sha256Hex(status)) return null
            return plan
        }

        private suspend fun remove(plan: RemovalPlan, directory: Path, context: ToolContext): ToolOutcome {
            val root = directory.resolve(ROOT_DIR)
            val needed = treeSize(root)
            if (usableSpace(directory) < needed) {
                return failure(
                    "Removing packages first copies the shared package environment, which needs about ${(needed + MIB - 1) / MIB} MB free. " +
                        "Free some space and try again. The installed packages are unchanged.",
                )
            }
            val set = plan.names
            val stage = Files.createTempDirectory(directory, STAGE_PREFIX)
            try {
                copyRootfsTree(root, stage)
                val staged = readStatus(stage) ?: throw MutationFailure("The copied environment has no dpkg status.")
                if (sha256Hex(staged) != plan.stateSha256) {
                    throw MutationFailure("The installed packages changed while the environment was copied. Request a new plan.")
                }
                val before = parseDpkgStatus(staged) ?: throw MutationFailure("The installed package list could not be read.")
                // Package names start with a letter or digit, so none of them reads as a dpkg option.
                when (val result = guest.run(context, listOf("/usr/bin/dpkg", "--purge") + set, emptyMap(), stage, REMOVE_TIMEOUT_MILLIS)) {
                    ProcessResult.Deadline -> throw MutationFailure("Removing the packages exceeded its deadline.")
                    is ProcessResult.Exited -> if (result.code != 0) {
                        throw MutationFailure("dpkg could not remove the packages (exit ${result.code}). ${tail(result.output)}")
                    }
                }
                val after = readStatus(stage)?.let(::parseDpkgStatus)
                    ?: throw MutationFailure("The installed package list could not be read after removing.")
                removalMismatch(before, set.toSet(), after)?.let { throw MutationFailure("The dpkg result differs from the plan: $it") }
                retargetLinks(stage, stage.toString(), root.toString())
                writeMarker(stage, plan.environmentVersion, plan.environmentSha256)
                writeNameList(stage, ROOT_REQUESTED, readRequestedList(stage).filter { it in after })

                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) { commit(directory, stage) }
                return ToolOutcome(
                    buildString {
                        append("Removed ").append(set.size).append(" package(s) from the shared package environment (plan ")
                        append(plan.digest).append("). The dpkg result matches the plan, and no chat or project can run them any more.\n")
                        (plan.requested + plan.alsoRemoved).sortedBy { it.name }.forEach { append(it).append('\n') }
                    }.trim(),
                    target = plan.digest, succeeded = true,
                )
            } catch (e: MutationFailure) {
                return failure("${e.message} The installed packages are unchanged.")
            } finally {
                // Best effort, as for an install: a leftover stage is removed by the next `recover`.
                withContext(NonCancellable + Dispatchers.IO) { runCatching { forceDeleteTree(stage) } }
            }
        }
    }

    /** Makes the staged environment the shared `root`; the old one stays restorable until the new one is in place. */
    private fun commit(directory: Path, stage: Path) {
        val root = directory.resolve(ROOT_DIR)
        val old = directory.resolve(ROOT_OLD_DIR)
        if (!Files.exists(root, NOFOLLOW_LINKS)) {
            Files.move(stage, root, ATOMIC_MOVE)
            return
        }
        forceDeleteTree(old)
        Files.move(root, old, ATOMIC_MOVE)
        try {
            Files.move(stage, root, ATOMIC_MOVE)
        } catch (e: IOException) {
            Files.move(old, root, ATOMIC_MOVE)
            throw e
        }
        // `root` is complete. Free the old tree now (callers run this under NonCancellable), so a removal frees its space at
        // once; best effort, because a leftover is removed by the next `recover`.
        runCatching { forceDeleteTree(old) }
    }

    /** The bytes of the regular files under [root], for the free-space check. Entries that cannot be read are skipped. */
    private fun treeSize(root: Path): Long {
        var total = 0L
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) total += attrs.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult = FileVisitResult.CONTINUE
        })
        return total
    }

    private fun digestArg(args: JsonObject): String? {
        if (args.size != 1) return null
        val value = args["plan"] as? JsonPrimitive ?: return null
        return value.content.takeIf { value.isString && PlannedPackage.SHA256.matches(it) }
    }

    private fun environmentText(version: String, sha256: String) = "$version (sha256 $sha256)"

    private fun names(args: JsonObject): List<String>? {
        if (args.size != 1) return null
        val array = args["packages"] as? JsonArray ?: return null
        if (array.isEmpty() || array.size > MAX_REQUEST) return null
        val names = array.map { element ->
            val primitive = element as? JsonPrimitive ?: return null
            if (!primitive.isString) return null
            primitive.content
        }
        if (names.any { !PACKAGE_NAME.matches(it) }) return null
        return names.distinct().sorted()
    }

    /** Null for a missing, unreadable, malformed, altered or older-format plan. Never creates anything. */
    private fun loadPlan(scope: WorkspaceScope): PackagePlan? = loadStored(scope, PLAN_FILE, PackagePlan::fromJson)

    /** The same as [loadPlan] for the scope's removal plan, which is independent of its install plan. */
    private fun loadRemovePlan(scope: WorkspaceScope): RemovalPlan? = loadStored(scope, REMOVE_PLAN_FILE, RemovalPlan::fromJson)

    private fun <T> loadStored(scope: WorkspaceScope, name: String, parse: (String) -> T): T? = try {
        val file = directories.existingPlans(scope)?.resolve(name)
        if (file == null || !Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > PLAN_FILE_LIMIT) null
        else parse(Files.readAllBytes(file).decodeToString())
    } catch (_: Exception) {
        null
    }

    private fun ensureDirectory(parent: Path, name: String): Path {
        val directory = parent.resolve(name)
        if (!Files.exists(directory, NOFOLLOW_LINKS)) Files.createDirectory(directory)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw IOException("Invalid package state directory")
        return directory
    }

    private fun write(path: Path, text: String) {
        val stage = Files.createTempFile(path.parent, ".package-", ".tmp")
        try {
            Files.write(stage, text.encodeToByteArray())
            Files.move(stage, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(stage)
        }
    }

    internal companion object {
        const val MAX_REQUEST = 8
        const val MAX_PLAN_PACKAGES = 400
        const val PLAN_FILE = "plan.json"

        /** The shared copy of the glibc rootfs, and the previous one while it is being replaced. */
        const val ROOT_DIR = "root"
        const val ROOT_OLD_DIR = "root.old"
        const val STAGE_PREFIX = ".stage-"

        /** Apt lists and download cache, bound over the guest's apt directories while planning and installing. */
        const val APT_DIR = "apt"

        /** Beside the apt lists: the digest of the saved plan whose `shell_package_plan` fetched them. */
        const val APT_LISTS_OWNER = "$APT_DIR/lists-owner"

        /** Inside the shared root: `<environment version> <environment sha256>` of the base rootfs it descends from. */
        const val ROOT_MARKER = ".lumynoid-package-root"

        /** Inside the shared root: the names the owner asked to install, one per line. They are never removed as orphans. */
        const val ROOT_REQUESTED = ".lumynoid-requested"

        /** Inside the shared root: the base rootfs's package names, written by the first install. They can never be removed. */
        const val ROOT_BASE = ".lumynoid-base-packages"

        /** A scope's pending removal plan, beside and independent of its install plan [PLAN_FILE]. */
        const val REMOVE_PLAN_FILE = "remove-plan.json"
        private const val PLAN_FILE_LIMIT = 1L shl 20
        private const val STATUS_LIMIT = 64L shl 20
        private const val LIST_LIMIT = 1L shl 20
        private const val REMOVE_TIMEOUT_MILLIS = 15 * 60_000L
        private const val MIB = 1L shl 20
        private const val UPDATE_TIMEOUT_MILLIS = 10 * 60_000L
        private const val PRINT_URIS_TIMEOUT_MILLIS = 5 * 60_000L
        private const val DOWNLOAD_TIMEOUT_MILLIS = 30 * 60_000L
        private const val INSTALL_TIMEOUT_MILLIS = 30 * 60_000L

        /** Keeps apt's auto-installed marks in the apt cache bind, not in the root a plan is made against. */
        val APT_STATE_OPTIONS = listOf("-o", "Dir::State::extended_states=/var/cache/apt/extended_states")

        /** `{ packages: [name, …] }`, the request of the install and removal plan tools. */
        private val PACKAGES_SCHEMA = strictObjectSchema(buildJsonObject {
            put("packages", buildJsonObject {
                put("type", "array")
                put("minItems", 1)
                put("maxItems", MAX_REQUEST)
                put("items", buildJsonObject {
                    put("type", "string")
                    put("pattern", "^[a-z0-9][a-z0-9+.-]+$")
                })
            })
        })

        /** `{ plan: <sha256> }`, the request of the install and removal tools. */
        private val PLAN_DIGEST_SCHEMA = strictObjectSchema(buildJsonObject {
            put("plan", buildJsonObject {
                put("type", "string")
                put("pattern", "^[0-9a-f]{64}$")
            })
        })

        val PACKAGE_NAME = Regex("[a-z0-9][a-z0-9+.\\-]{1,62}")
        const val SETUP_REQUIRED =
            "The Debian base Linux runtime is not set up. Call shell_runtime_setup, then request the plan again. Nothing was contacted."
        const val ENVIRONMENT_DAMAGED =
            "The package environment is damaged or incomplete. Nothing was contacted or changed."
        const val NO_PACKAGES =
            "No packages are installed in the shared package environment yet, so there is nothing to remove. No plan was saved."
        const val STALE_PLAN =
            "The plan is missing or no longer matches the installed packages; they may have changed since it was made, for " +
                "example by an install from another chat or project. Request a new plan. Nothing was downloaded or changed."

        /** The repositories the rootfs trusts (Signed-By the Debian archive keyring). Plans may only point here. */
        val SOURCES = listOf("http://deb.debian.org/debian", "http://deb.debian.org/debian-security")

        /**
         * Free bytes for the app on the volume holding [path]. `File.getUsableSpace` uses statvfs, which every Android version
         * supports; NIO's `FileStore` needs mount-table lookups that Android does not provide.
         */
        fun freeSpaceOf(path: Path): Long = path.toFile().usableSpace

        /** The file name apt stores a download under: the version's epoch colon is percent-encoded. */
        fun archiveName(p: PlannedPackage) = "${p.name}_${p.version.replace(":", "%3a")}_${p.architecture}.deb"

        /** The repository root a package URL belongs to, or null when the URL is not an allowed `.deb` address. */
        fun sourceOf(url: String): String? {
            val uri = try {
                URI(url)
            } catch (_: Exception) {
                return null
            }
            if (uri.scheme != "http" || uri.host != "deb.debian.org" || uri.rawQuery != null || uri.rawFragment != null) return null
            if (uri.rawUserInfo != null || uri.port != -1) return null
            val root = SOURCES.firstOrNull { uri.rawPath.startsWith("${URI(it).rawPath}/") } ?: return null
            return root.takeIf { uri.rawPath.endsWith(".deb") && !uri.rawPath.contains("..") }
        }

        fun requestedLines(plan: PackagePlan): String = plan.requested.joinToString("\n") { name ->
            plan.packages.firstOrNull { it.name == name }?.let { "${it.name} ${it.version}" } ?: "$name (not downloaded)"
        }

        fun dependencyLines(plan: PackagePlan): String =
            plan.packages.filter { it.name !in plan.requested }.joinToString("\n") { "${it.name} ${it.version}" }.ifEmpty { "none" }
    }
}
