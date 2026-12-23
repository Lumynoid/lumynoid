package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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

/**
 * How the glibc (Debian stable arm64) rootfs is launched: apt and dpkg need fake root, /proc and an sbin PATH.
 *
 * [ENVIRONMENT] is the one base map every glibc guest run starts from (package tools, `shell_exec` and background processes).
 * It sets `UV_THREADPOOL_SIZE=1` so Node runs with a single libuv worker. PRoot's `--link2symlink` keeps a faked hard link's
 * count in the data file's name, so an `unlink` renames that file; npm's cache runs `unlink(src)` and `chmod(dest)` on two
 * libuv threads at once, the `chmod` (already resolved to the old name) fails with ENOENT and npm's fallback `rename` fails
 * too. One worker serializes them. A command's own `UV_THREADPOOL_SIZE=<n> node ...` still wins.
 */
internal object GlibcGuest {
    val PROOT_OPTIONS = listOf("-0", "--link2symlink")
    val BINDS = mapOf("/proc" to "/proc", "/dev/urandom" to "/dev/urandom", "/dev/zero" to "/dev/zero")
    val ENVIRONMENT = mapOf(
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "HOME" to "/root",
        "LANG" to "C",
        "DEBIAN_FRONTEND" to "noninteractive",
        "UV_THREADPOOL_SIZE" to "1",
    )
}

/** The glibc rootfs installer and the release URL its archive is downloaded from after the owner approves. */
internal class GlibcEnvironment(val installer: RootfsInstaller, val releaseUrl: String) {
    val spec: RootfsSpec get() = installer.spec
}

/**
 * Runs one command in the glibc guest with the given apt state binds. [root] is the host directory used as the guest root;
 * null means the shared base rootfs.
 */
internal fun interface AptGuest {
    suspend fun run(context: ToolContext, argv: List<String>, binds: Map<String, String>, root: Path?, timeoutMillis: Long): ProcessResult
}

/** What [PackagePlans.withShellRoot] hands to a shell command. */
internal sealed interface ShellRoot {
    /** The shared package environment's `root`, ready for the command. */
    class Ready(val root: Path) : ShellRoot

    /** There is no base rootfs to create the environment from: the model must call `shell_runtime_setup`. */
    data object SetupRequired : ShellRoot

    /** `root` exists without a valid marker; it is neither used nor replaced. */
    data object Damaged : ShellRoot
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
 *
 * A Debian plan ([ecosystem] deb) holds the `.deb` files apt will download. A pip or npm plan holds its [location] and the
 * full resolution: each wheel or tarball with its version, address and hash, and for npm the package list and lockfile
 * `npm ci` installs from. Nothing is resolved again at install.
 */
internal class PackagePlan(
    /** The project, or the plain chat, whose task made the plan; only a task of the same scope may install it. */
    val scope: WorkspaceScope,
    val environmentVersion: String,
    val environmentSha256: String,
    /**
     * The target's combined state ([environmentStateOf]): dpkg status, global pip records and the global npm lockfile. The plan
     * is only valid for exactly this state, so a global install or removal of any ecosystem makes it stale.
     */
    val stateSha256: String,
    requested: List<String>,
    packages: List<PlannedPackage>,
    val ecosystem: Ecosystem = Ecosystem.DEB,
    /** pip and npm only. */
    val location: PackageLocation? = null,
    /** pip only: the wheels. An npm plan's packages come from [npmLockfile]. */
    resolved: List<ResolvedPackage> = emptyList(),
    /** npm only: the app-managed package list and the lockfile `npm ci` installs from. */
    val npmManifest: String? = null,
    val npmLockfile: String? = null,
    /** npm workspace plans only: the digest of the prefix's package list and lockfile when planned ([npmPrefixState]). */
    val prefixStateSha256: String? = null,
    registries: PackageRegistries = PackageRegistries.DEFAULT,
) {
    val requested: List<String> = requested.distinct().sorted()
    val packages: List<PlannedPackage> = packages.sortedBy { it.name }

    /** The parsed npm lockfile; null for other ecosystems. */
    val npmLock: NpmLock? = npmLockfile?.let { NpmLock.parse(it, registries) }

    /** pip wheels or npm tarballs; empty for Debian. */
    val resolved: List<ResolvedPackage> = npmLock?.resolved ?: resolved.sortedBy { it.name }

    /** The requested pip or npm packages, parsed; empty for Debian. */
    val specs: List<LanguageSpec> = if (ecosystem == Ecosystem.DEB) emptyList() else this.requested.map {
        requireNotNull(LanguageSpec.parse(ecosystem, it)) { "Invalid package request" }
    }

    init {
        require(WorkspaceDirectories.isValid(scope, needProject = true)) { "Invalid plan identity" }
        require(PlannedPackage.SHA256.matches(environmentSha256) && ENVIRONMENT_VERSION.matches(environmentVersion)) { "Invalid environment" }
        require(PlannedPackage.SHA256.matches(stateSha256)) { "Invalid environment state" }
        require(this.requested.isNotEmpty() && this.requested.size <= PackagePlans.MAX_REQUEST)
        when (ecosystem) {
            Ecosystem.DEB -> {
                require(this.requested.all(PackagePlans.PACKAGE_NAME::matches))
                require(this.packages.isNotEmpty() && this.packages.size <= PackagePlans.MAX_PLAN_PACKAGES)
                require(this.packages.map { it.name }.toSet().size == this.packages.size) { "Duplicate package" }
                require(location == null && resolved.isEmpty() && npmManifest == null && npmLockfile == null && prefixStateSha256 == null)
            }
            Ecosystem.PIP, Ecosystem.NPM -> {
                require(location != null && this.packages.isEmpty()) { "A pip or npm plan needs a location" }
                require(specs.map { it.key }.toSet().size == specs.size) { "Duplicate package" }
                require(this.resolved.isNotEmpty()) { "Nothing to install" }
                require(this.resolved.all { it.validFor(ecosystem, registries) }) { "Package source is not allowed" }
                require(this.resolved.map { it.name }.toSet().size == this.resolved.size) { "Duplicate package" }
                if (ecosystem == Ecosystem.PIP) {
                    require(this.resolved.size <= PackagePlans.MAX_PLAN_PACKAGES)
                    require(npmManifest == null && npmLockfile == null && prefixStateSha256 == null)
                } else {
                    require(resolved.isEmpty() && npmManifest != null) { "An npm plan needs its package list and lockfile" }
                    require(npmManifestDependencies(npmManifest) == checkNotNull(npmLock).rootDependencies) { "The package list does not match the lockfile" }
                    require(specs.all { npmLock.rootDependencies[it.name] != null }) { "A requested package is not in the lockfile" }
                    require((location == PackageLocation.WORKSPACE) == (prefixStateSha256 != null))
                    require(prefixStateSha256 == null || PlannedPackage.SHA256.matches(prefixStateSha256))
                }
            }
        }
    }

    /** The Debian download size, or the sum of the pip/npm artifact sizes when every one is known; otherwise null. */
    val downloadBytes: Long?
        get() = if (ecosystem == Ecosystem.DEB) packages.sumOf { it.size }
        else resolved.takeIf { all -> all.all { it.size != null } }?.sumOf { checkNotNull(it.size) }

    val source: String get() = packages.mapNotNull { PackagePlans.sourceOf(it.url) }.distinct().sorted().joinToString(", ")

    /** The hosts the pip or npm artifacts come from, from the stored resolution. */
    val registry: String get() = resolved.mapNotNull { PackageRegistries.hostOf(it.url) }.distinct().sorted().joinToString(", ")

    private val canonical: String = buildString {
        append("lumynoid-package-plan-v4\n")
        append("ecosystem=").append(ecosystem.wire).append('\n')
        location?.let { append("location=").append(it.wire).append('\n') }
        append("environment=").append(environmentVersion).append(' ').append(environmentSha256).append('\n')
        append("state=").append(stateSha256).append('\n')
        prefixStateSha256?.let { append("prefix-state=").append(it).append('\n') }
        append(planScopeLines(scope))
        append("requested=").append(this@PackagePlan.requested.joinToString(",")).append('\n')
        for (p in this@PackagePlan.packages) {
            append("package=").append(p.name).append(' ').append(p.version).append(' ').append(p.architecture).append(' ')
                .append(p.size).append(' ').append(p.sha256).append(' ').append(p.url).append('\n')
        }
        for (p in this@PackagePlan.resolved) {
            append("resolved=").append(p.name).append(' ').append(p.version).append(' ').append(p.hash).append(' ')
                .append(p.size ?: "-").append(' ').append(p.url).append('\n')
        }
        npmManifest?.let { append("npm-manifest=").append(sha256Hex(it.encodeToByteArray())).append('\n') }
        npmLockfile?.let { append("npm-lockfile=").append(sha256Hex(it.encodeToByteArray())).append('\n') }
    }

    val digest: String = sha256Hex(canonical.encodeToByteArray())

    fun toJson(): String = buildJsonObject {
        put("format", FORMAT)
        put("digest", digest)
        put("ecosystem", ecosystem.wire)
        location?.let { put("location", it.wire) }
        put("scope", planScopeJson(scope))
        put("environmentVersion", environmentVersion)
        put("environmentSha256", environmentSha256)
        put("stateSha256", stateSha256)
        prefixStateSha256?.let { put("prefixStateSha256", it) }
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
        if (ecosystem == Ecosystem.PIP) {
            put("resolved", buildJsonArray {
                for (p in resolved) add(buildJsonObject {
                    put("name", p.name)
                    put("version", p.version)
                    put("url", p.url)
                    put("hash", p.hash)
                    p.size?.let { put("size", it) }
                })
            })
        }
        npmManifest?.let { put("npmManifest", it) }
        npmLockfile?.let { put("npmLockfile", it) }
    }.toString()

    companion object {
        /**
         * 4 since 6.18: the ecosystem, the pip/npm location and resolution, and the combined state. Format 3 (6.17) and older
         * files are refused: plan again.
         */
        private const val FORMAT = 4
        val ENVIRONMENT_VERSION = Regex("[a-z0-9.\\-]+")

        /** Parses a stored plan and recomputes its digest; any malformed or altered file throws. */
        fun fromJson(text: String, registries: PackageRegistries = PackageRegistries.DEFAULT): PackagePlan {
            val root = Json.parseToJsonElement(text).jsonObject
            require(root.getValue("format").jsonPrimitive.long == FORMAT.toLong()) { "Unsupported plan format" }
            fun optional(key: String) = root[key]?.jsonPrimitive?.content
            val ecosystem = requireNotNull(Ecosystem.of(root.getValue("ecosystem").jsonPrimitive.content)) { "Unknown ecosystem" }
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
                ecosystem,
                optional("location")?.let { requireNotNull(PackageLocation.of(it)) { "Unknown location" } },
                root["resolved"]?.jsonArray.orEmpty().map {
                    val p = it.jsonObject
                    ResolvedPackage(
                        p.getValue("name").jsonPrimitive.content, p.getValue("version").jsonPrimitive.content,
                        p.getValue("url").jsonPrimitive.content, p.getValue("hash").jsonPrimitive.content, p["size"]?.jsonPrimitive?.long,
                    )
                },
                optional("npmManifest"),
                optional("npmLockfile"),
                optional("prefixStateSha256"),
                registries,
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
 * Package tools for project chats and plain chats (AD-27, AD-28). There is one package environment for the whole app: `root` in
 * [environmentDirectory], a copy of the glibc base rootfs made at the first install, with its `root.old`, `.stage-*` and apt state
 * beside it. A plan resolves a request against it. A Debian install, and a global pip or npm install, applies exactly that plan
 * through a staging copy that replaces `root` by a rename swap through `root.old`; a workspace pip or npm install changes only
 * the workspace's own prefix. A removal plan and a removal work the same way on the staging copy: `dpkg --purge` for Debian, `pip uninstall` for
 * global pip, and deleting the planned paths for global npm. Plans stay per scope in [directories]: `package-plans/<workspaceId>`
 * for a project, `chat-workspaces/<conversationId>/plans` for a plain chat. Tool instances are built per task so that [assess]
 * and [describe], which see only arguments, are bound to the task's scope.
 */
internal class PackagePlans(
    /** Each scope's plan folder (only its pending `plan.json` and `remove-plan.json`) and, for the shell tools, its workspace. */
    private val directories: WorkspaceDirectories,
    /** `package-env`: the shared package environment. */
    private val environmentDirectory: Path,
    private val environment: GlibcEnvironment,
    private val guest: AptGuest,
    private val redact: (String) -> String = { it },
    /** Starts commands from the shared `root` for [ShellExecTool]; null leaves the shell tool out. */
    private val shellGuest: ShellGuest? = null,
    /** Free bytes on the volume holding a path; a removal first checks that its staging copy fits. */
    private val usableSpace: (Path) -> Long = ::freeSpaceOf,
    /** Per-task skill copies bound at /skills for [ShellExecTool] only; null binds no /skills. */
    private val skillCopies: SkillWorkingCopies? = null,
    /** Where pip and npm resolutions may point (PyPI and the npm registry); only a test replaces it. */
    private val registries: PackageRegistries = PackageRegistries.DEFAULT,
    /** Runs pip and npm for plans, installs and removals; null refuses pip and npm requests. */
    languageGuest: ShellGuest? = shellGuest,
    /** The per-task `/tmp` of [ShellExecTool]; null leaves the root's own. */
    private val shellTemp: ShellTempFolders? = null,
    /** The background process registry and its guest for the `shell_process_*` tools; null leaves them out. */
    private val background: BackgroundProcessSupport? = null,
    /** The one HOME of `shell_exec` and background processes, next to the environment and shared like it. */
    private val shellHome: ShellHome = ShellHome(environmentDirectory.resolveSibling(ShellHome.DIRECTORY)),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * Guards everything that reads or changes the shared environment: plans, install, removal, shell commands, background process
     * starts and the [installedRoot] queries. A workspace pip or npm install holds it too, as a shell command does, though it
     * changes no part of the environment.
     */
    private val lock = Mutex()

    private val language = languageGuest?.let { LanguageOperations(it, registries, redact) }

    /**
     * The package tools of a project chat or of a plain chat, which works in its own scratch workspace (AD-27); empty without a
     * valid scope (a pending legacy chat). [interactive] is false for scheduled tasks, which get `shell_exec` (the runner
     * asks for each command unless the owner let that schedule run them, AD-34) but never the background process or removal tools.
     */
    fun tools(context: ToolContext, interactive: Boolean = true): List<Tool> {
        val scope = context.scope?.takeIf { WorkspaceDirectories.isValid(it, needProject = true) } ?: return emptyList()
        // The base rootfs a first plan needs comes from shell_runtime_setup ([SETUP_REQUIRED]); there is no second setup tool.
        val tools = listOf(PlanTool(scope), InstallTool(scope))
        val shell = shellGuest?.let { ShellExecTool(scope, this, directories, it, shellHome, redact, skillCopies, shellTemp, io) }
        if (!interactive) return tools + listOfNotNull(shell)
        val removal = listOf(RemovePlanTool(scope), RemoveTool(scope))
        val processes = background?.let { BackgroundProcessTools.create(scope, this, directories, it, shellHome, redact, io) }.orEmpty()
        return tools + removal + listOfNotNull(shell) + processes
    }

    /**
     * Test query: the shared installed root, or null when nothing is installed yet. It never creates the environment, unlike
     * [withShellRoot]. Runs under the environment lock, so it waits for an install in progress and first repairs an
     * interrupted rename.
     */
    internal suspend fun installedRoot(): Path? = withInstalledRoot { it }

    /**
     * Test query: runs [block] with the shared installed root (null when nothing is installed) while holding the environment
     * lock that installs and plans also take, so a test can observe the lock or the root without creating the environment.
     * Production code runs programs through [withShellRoot]. An interrupted swap is repaired first.
     */
    internal suspend fun <T> withInstalledRoot(block: suspend (Path?) -> T): T = lock.withLock {
        val root = withContext(io) {
            val directory = existingEnvironmentDirectory() ?: return@withContext null
            recover(directory)
            directory.resolve(ROOT_DIR).takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) && readMarker(it) != null }
        }
        block(root)
    }

    /**
     * Runs [block] with the root a shell command runs in, under the environment lock for as long as [block] takes, so an
     * install or removal waits for the command (AD-28, AD-29). An interrupted swap is repaired first. When the shared
     * environment does not exist yet, it is created from a copy of the base rootfs, as the first install does (copy, marker,
     * base package list, atomic commit); the base rootfs itself is never a root. Never call [withInstalledRoot] or
     * [installedRoot] inside [block]: the lock is not reentrant. A failure to create the environment throws [IOException]
     * with the lock released and [block] not run.
     */
    suspend fun <T> withShellRoot(block: suspend (ShellRoot) -> T): T = lock.withLock {
        block(withContext(io) { shellRoot().also { if (it is ShellRoot.Ready) prepareShellRoot(it.root) } })
    }

    private suspend fun shellRoot(): ShellRoot {
        val existing = existingEnvironmentDirectory()
        if (existing != null) {
            recover(existing)
            sharedTargetOf(existing)?.let { return ShellRoot.Ready(it.rootfs) }
            // A root without a valid marker is never replaced: it may hold what the owner installed.
            if (environmentRootOf(existing) != null) return ShellRoot.Damaged
        }
        val base = environment.installer.locate() ?: return ShellRoot.SetupRequired
        val directory = environmentDirectory()
        recover(directory)
        val stage = Files.createTempDirectory(directory, STAGE_PREFIX)
        try {
            copyRootfsTree(base, stage)
            val names = readStatus(stage)?.let(::parseDpkgStatus)?.keys ?: throw IOException("The base system has no readable dpkg status.")
            retargetLinks(stage, stage.toString(), directory.resolve(ROOT_DIR).toString())
            writeMarker(stage, environment.spec.version, environment.spec.sha256)
            writeNameList(stage, ROOT_BASE, names)
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { commit(directory, stage) }
        } finally {
            withContext(NonCancellable + io) { runCatching { forceDeleteTree(stage) } }
        }
        val created = sharedTargetOf(directory) ?: throw IOException("The new package environment is unreadable.")
        return ShellRoot.Ready(created.rootfs)
    }

    /** Copies the environment an install or a removal changes: writable, and without the stamp, so [prepareShellRoot] runs on the result. */
    private suspend fun copyToStage(source: Path, stage: Path) {
        copyRootfsTree(source, stage, writableFolders = true)
        Files.deleteIfExists(stage.resolve(SHELL_ROOT_STAMP))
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
        val parts = readSmall(root.resolve(ROOT_MARKER), 512L)?.decodeToString()?.trim()?.split(' ') ?: return null
        if (parts.size != 2 || !PackagePlan.ENVIRONMENT_VERSION.matches(parts[0]) || !PlannedPackage.SHA256.matches(parts[1])) return null
        return parts[0] to parts[1]
    }

    /** Whether the shared environment's dpkg status lists pip's or npm's Debian package as installed. Read-only. */
    private fun runtimeInstalled(ecosystem: Ecosystem): Boolean {
        val target = sharedTargetOf(existingEnvironmentDirectory()) ?: return false
        val entries = readStatus(target.rootfs)?.let(::parseDpkgStatus) ?: return false
        return entries[if (ecosystem == Ecosystem.PIP) PIP_RUNTIME else NPM_RUNTIME]?.installed == true
    }

    private fun readStatus(rootfs: Path): ByteArray? = readSmall(rootfs.resolve("var/lib/dpkg/status"), STATUS_LIMIT)

    /** The combined state a plan binds ([environmentStateOf]); null without a readable dpkg status. */
    private fun stateOf(rootfs: Path): String? = environmentStateOf(rootfs, STATUS_LIMIT)

    private fun writeMarker(root: Path, version: String, sha256: String) {
        // The copied marker keeps its mode, which a program may have made read-only.
        Files.deleteIfExists(root.resolve(ROOT_MARKER))
        Files.write(root.resolve(ROOT_MARKER), "$version $sha256\n".encodeToByteArray())
    }

    /** What the owner asked to install ([ROOT_REQUESTED]), in every ecosystem; lines that are not packages are skipped. */
    private fun readRequested(root: Path): Set<RequestedPackage> =
        readSmall(root.resolve(ROOT_REQUESTED), LIST_LIMIT)?.decodeToString()?.lines()?.mapNotNull(RequestedPackage::parse)?.toSet().orEmpty()

    /** The names of [ecosystem] the owner asked to install. */
    private fun readRequestedNames(root: Path, ecosystem: Ecosystem): Set<String> =
        readRequested(root).filter { it.ecosystem == ecosystem }.map { it.name }.toSet()

    /** Takes the [removed] names of [ecosystem] off the requested list. */
    private fun dropRequested(root: Path, ecosystem: Ecosystem, removed: Set<String>) =
        writeRequested(root, readRequested(root).filter { it.ecosystem != ecosystem || it.name !in removed })

    private fun writeRequested(root: Path, entries: Collection<RequestedPackage>) = writeNameList(root, ROOT_REQUESTED, entries.map { it.line }.distinct())

    /**
     * The packages of the base system: the root's [ROOT_BASE] list, or the installed packages of the located base rootfs when
     * that list is missing, empty or malformed. Null when neither can be read; a removal then refuses, it never assumes that
     * nothing is protected.
     */
    private fun protectedBase(root: Path): Set<String>? {
        val listed = readSmall(root.resolve(ROOT_BASE), LIST_LIMIT)?.decodeToString()?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }
        if (!listed.isNullOrEmpty() && listed.all(PACKAGE_NAME::matches)) return listed.toSet()
        val base = environment.installer.locate() ?: return null
        return readStatus(base)?.let(::parseDpkgStatus)?.filterValues { it.installed }?.keys?.takeIf { it.isNotEmpty() }
    }

    private fun writeNameList(root: Path, file: String, names: Collection<String>) {
        Files.deleteIfExists(root.resolve(file))
        Files.write(root.resolve(file), names.sorted().joinToString("") { "$it\n" }.encodeToByteArray())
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
        readSmall(directory.resolve(APT_LISTS_OWNER), 128L)?.decodeToString()?.trim()?.takeIf(PlannedPackage.SHA256::matches)

    private inner class PlanTool(private val scope: WorkspaceScope) : Tool {
        override val name = "shell_package_plan"
        override val workspaceNeed = WorkspaceNeed.ANY
        override val description =
            "Resolve packages and their dependencies into a plan, after the owner approves contacting the package source. Nothing " +
                "is downloaded or installed. Then call shell_package_install with the plan digest. ecosystem \"deb\" (the default) " +
                "plans Debian arm64 (glibc) packages for the package environment that all chats and projects share; give no location. " +
                "ecosystem \"pip\" (PyPI wheels; name or name==version) or \"npm\" (npm registry; name or name@version) needs a " +
                "location: \"workspace\" installs into this project's or this chat's workspace only (/workspace/.lumynoid/pip or " +
                "/workspace/.lumynoid/npm), \"global\" into /usr/local for all chats and projects. Ask the owner which location they " +
                "want, or follow what they already said in this chat. pip needs the Debian package python3-pip and npm needs npm: " +
                "plan and install that deb first. Only exact versions are accepted: no ranges, tags, URLs, paths, extras or markers."
        override val inputSchema = PLAN_SCHEMA

        override fun deniedText(args: JsonObject): String? = locationProblem(args)

        override fun assess(args: JsonObject): RiskAssessment {
            val request = planRequest(args) ?: return RiskAssessment.DENIED
            // Without pip or npm in the environment the plan fails before contacting anything, so no card is shown.
            if (request.ecosystem != Ecosystem.DEB && !runtimeInstalled(request.ecosystem)) return RiskAssessment.READ_ONLY
            return RiskAssessment.EGRESS
        }

        override fun describe(args: JsonObject): UiText {
            val request = planRequest(args)
            val target = targetOf()
            val environment = JsonPrimitive(
                environmentText(target?.environmentVersion ?: environment.spec.version, target?.environmentSha256 ?: environment.spec.sha256),
            )
            if (request == null || request.ecosystem == Ecosystem.DEB) {
                return UiText(
                    "package_plan", mapOf(
                        "packages" to JsonPrimitive(request?.names.orEmpty().joinToString(", ")),
                        "source" to JsonPrimitive(SOURCES.joinToString(", ")),
                        "environment" to environment,
                    ),
                )
            }
            return UiText(
                CARD_PLAN_REGISTRY, mapOf(
                    "packages" to JsonPrimitive(request.names.joinToString(", ")),
                    "ecosystem" to JsonPrimitive(request.ecosystem.wire),
                    "location" to JsonPrimitive(locationCardValue(scope, checkNotNull(request.location))),
                    "registry" to JsonPrimitive(registries.label(request.ecosystem)),
                    "environment" to environment,
                ),
            )
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            val request = planRequest(args) ?: return failure("Invalid package request.")
            return lock.withLock {
                withContext(io) {
                    try {
                        if (request.ecosystem == Ecosystem.DEB) plan(context, request.names) else planLanguage(context, request)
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
            val state = stateOf(target.rootfs) ?: return failure(ENVIRONMENT_DAMAGED)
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
                PackagePlan(scope, target.environmentVersion, target.environmentSha256, state, requested, resolved.packages)
            } catch (_: IllegalArgumentException) {
                return failure("The resolved plan is not valid. No plan was saved.")
            }
            // Only this plan's install may reuse these lists; another plan's install fetches its own first. Written before the
            // plan, so a failed write never leaves a saved plan behind.
            write(directory.resolve(APT_LISTS_OWNER), "${plan.digest}\n")
            write(planDirectory.resolve(PLAN_FILE), plan.toJson())
            return ToolOutcome(summary(plan, target, resolved.alreadyInstalled), target = plan.digest, succeeded = true)
        }

        /**
         * Resolves a pip or npm request in the shared environment with its own runtime, without installing anything. The
         * runtime is a Debian package the owner installs first; it is never added here.
         */
        private suspend fun planLanguage(context: ToolContext, request: PackageRequest): ToolOutcome {
            val location = checkNotNull(request.location)
            val existing = existingEnvironmentDirectory()
            if (existing != null) recover(existing)
            val target = existing?.let(::sharedTargetOf)
            if (target == null && environmentRootOf(existing) != null) return failure(ENVIRONMENT_DAMAGED)
            val runtime = if (request.ecosystem == Ecosystem.PIP) PIP_RUNTIME else NPM_RUNTIME
            val entries = target?.let { readStatus(it.rootfs) }?.let(::parseDpkgStatus)
            if (target == null || entries == null || entries[runtime]?.installed != true) {
                if (target != null && entries == null) return failure(ENVIRONMENT_DAMAGED)
                return failure(runtimeMissing(request.ecosystem))
            }
            val operations = language ?: return failure("pip and npm packages are not available here. Nothing was contacted.")
            val state = stateOf(target.rootfs) ?: return failure(ENVIRONMENT_DAMAGED)
            val directory = checkNotNull(existing)
            val planDirectory = directories.plans(scope)
            // A new request supersedes this scope's previous plan, even if this one fails.
            Files.deleteIfExists(planDirectory.resolve(PLAN_FILE))
            val scratch = Files.createTempDirectory(directory, STAGE_PREFIX)
            try {
                when (request.ecosystem) {
                    Ecosystem.PIP -> {
                        val resolved = when (val result = operations.resolvePip(context, target.rootfs, scratch, request.specs, location)) {
                            is LanguageResolution.Rejected -> return failure("${result.reason} No plan was saved.")
                            is LanguageResolution.Resolved -> result
                        }
                        val plan = try {
                            PackagePlan(
                                scope, target.environmentVersion, target.environmentSha256, state, request.names, emptyList(),
                                Ecosystem.PIP, location, resolved.packages, registries = registries,
                            )
                        } catch (_: IllegalArgumentException) {
                            return failure("The resolved plan is not valid. No plan was saved.")
                        }
                        return save(plan, planDirectory, target, resolved.alreadyInstalled)
                    }
                    else -> {
                        val (manifest, lockfile) = npmFilesOf(target.rootfs, location)
                        val prefixState = if (location == PackageLocation.WORKSPACE) npmPrefixState(manifest, lockfile) else null
                        val resolved = when (val result = operations.resolveNpm(context, target.rootfs, scratch, request.specs, manifest, lockfile)) {
                            is LanguageOperations.NpmPlan.Rejected -> return failure("${result.reason} No plan was saved.")
                            is LanguageOperations.NpmPlan.Resolved -> result
                        }
                        val plan = try {
                            PackagePlan(
                                scope, target.environmentVersion, target.environmentSha256, state, request.names, emptyList(),
                                Ecosystem.NPM, location, npmManifest = resolved.manifest, npmLockfile = resolved.lockfile,
                                prefixStateSha256 = prefixState, registries = registries,
                            )
                        } catch (e: IllegalArgumentException) {
                            return failure("${e.message ?: "The resolved plan is not valid."} No plan was saved.")
                        }
                        return save(plan, planDirectory, target, emptyList())
                    }
                }
            } finally {
                withContext(NonCancellable + io) { runCatching { forceDeleteTree(scratch) } }
            }
        }

        private fun save(plan: PackagePlan, planDirectory: Path, target: Target, already: List<String>): ToolOutcome {
            val json = plan.toJson()
            if (json.length > PLAN_FILE_LIMIT) {
                return failure("The plan is too large to store (over ${PLAN_FILE_LIMIT / MIB} MB). Request fewer packages. No plan was saved.")
            }
            write(planDirectory.resolve(PLAN_FILE), json)
            return ToolOutcome(summary(plan, target, already), target = plan.digest, succeeded = true)
        }

        /** The location's current npm package list and lockfile, read without following links; null when absent. */
        private fun npmFilesOf(root: Path, location: PackageLocation): Pair<String?, String?> {
            val project = when (location) {
                PackageLocation.GLOBAL -> safeChild(root, GLOBAL_NPM_DIR)
                PackageLocation.WORKSPACE -> directories.existingPrefix(scope, Ecosystem.NPM)
            }
            return npmFilesIn(project)
        }

        private fun summary(plan: PackagePlan, target: Target, already: List<String>) = buildString {
            append("Package plan ").append(plan.digest).append('\n')
            append("Environment: ").append(environmentText(target.environmentVersion, target.environmentSha256)).append('\n')
            if (plan.ecosystem == Ecosystem.DEB) {
                append("Source: ").append(plan.source).append('\n')
            } else {
                append("Ecosystem: ").append(plan.ecosystem.wire).append('\n')
                append("Location: ").append(locationText(plan)).append('\n')
                append("Registry: ").append(plan.registry).append('\n')
            }
            append("Requested:\n").append(requestedLines(plan)).append('\n')
            append("Dependencies:\n").append(dependencyLines(plan)).append('\n')
            if (already.isNotEmpty()) append("Already installed: ").append(already.joinToString(", ")).append('\n')
            if (plan.ecosystem != Ecosystem.DEB) append("Resolved packages: ").append(plan.resolved.size).append('\n')
            plan.downloadBytes?.let { append("Download size: ").append(it).append(" bytes\n") }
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
                "install them: Debian packages and global pip/npm packages in the Linux package environment that all chats and " +
                "projects share, workspace pip/npm packages in this project's or this chat's workspace only. Fails without changing " +
                "anything if the packages differ from the plan or the installed packages changed since it was made."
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
            if (plan.ecosystem == Ecosystem.DEB) {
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
            val location = checkNotNull(plan.location)
            return UiText(
                if (location == PackageLocation.GLOBAL) "package_install" else CARD_INSTALL_WORKSPACE,
                buildMap {
                    put("plan", JsonPrimitive(plan.digest))
                    put("ecosystem", JsonPrimitive(plan.ecosystem.wire))
                    put("location", JsonPrimitive(locationCardValue(plan.scope, location)))
                    put("packages", JsonPrimitive(requestedLines(plan)))
                    put("dependencies", JsonPrimitive(dependencyLines(plan)))
                    put("resolvedCount", JsonPrimitive(plan.resolved.size))
                    put("registry", JsonPrimitive(plan.registry))
                    plan.downloadBytes?.let { put("sizeBytes", JsonPrimitive(it)) }
                    put("environment", JsonPrimitive(environmentText(plan.environmentVersion, plan.environmentSha256)))
                },
            )
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome = lock.withLock {
            withContext(io) {
                currentPlan(args) ?: return@withContext failure(STALE_PLAN)
                try {
                    val directory = environmentDirectory()
                    recover(directory)
                    val plan = currentPlan(args) ?: return@withContext failure(STALE_PLAN)
                    when {
                        plan.ecosystem == Ecosystem.DEB -> install(plan, directory, context)
                        plan.location == PackageLocation.GLOBAL -> installGlobal(plan, directory, context)
                        else -> installWorkspace(plan, directory, context)
                    }
                } catch (e: IOException) {
                    failure("Installation could not be completed: ${tail(e.message.orEmpty())}. The installed packages are unchanged.")
                }
            }
        }

        /**
         * The stored plan when it is exactly the approved digest for this task's scope. A plan of another chat or project, or a
         * format-3 file from before 6.18, is never accepted: plan again.
         */
        private fun storedPlan(args: JsonObject): PackagePlan? {
            val digest = digestArg(args) ?: return null
            val plan = loadPlan(scope) ?: return null
            if (plan.digest != digest || plan.scope != scope) return null
            return plan
        }

        /**
         * [storedPlan] when the environment and its combined state (Debian, global pip and global npm) are still the ones it was
         * made against, and for an npm workspace plan, the prefix's package list too. Any global install or removal, from any
         * chat or project, makes every other pending plan stale. Call only under the lock.
         */
        private fun currentPlan(args: JsonObject): PackagePlan? {
            val plan = storedPlan(args) ?: return null
            val target = targetOf() ?: return null
            if (plan.ecosystem != Ecosystem.DEB && target.fromBase) return null
            if (plan.environmentVersion != target.environmentVersion || plan.environmentSha256 != target.environmentSha256) return null
            if (plan.stateSha256 != stateOf(target.rootfs)) return null
            if (plan.prefixStateSha256 != null) {
                val (manifest, lockfile) = npmFilesIn(directories.existingPrefix(scope, Ecosystem.NPM))
                if (plan.prefixStateSha256 != npmPrefixState(manifest, lockfile)) return null
            }
            return plan
        }

        private suspend fun install(plan: PackagePlan, directory: Path, context: ToolContext): ToolOutcome {
            val source = targetOf(directory) ?: return failure(ENVIRONMENT_DAMAGED)
            val stage = Files.createTempDirectory(directory, STAGE_PREFIX)
            try {
                copyToStage(source.rootfs, stage)
                if (stateOf(stage) != plan.stateSha256) {
                    throw MutationFailure("The installed packages changed while the environment was copied. Request a new plan.")
                }
                val staged = readStatus(stage) ?: throw MutationFailure("The copied environment has no dpkg status.")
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
                // What the owner asked for is never removed as an orphan later; the base list protects the base system. The
                // pip and npm entries stay as they are.
                writeRequested(
                    stage,
                    readRequested(stage).filter { it.ecosystem != Ecosystem.DEB || it.name in after } +
                        plan.requested.filter { it in after }.map { RequestedPackage(Ecosystem.DEB, it) },
                )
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
                withContext(NonCancellable + io) {
                    runCatching { forceDeleteTree(stage) }
                    runCatching { forceDeleteTree(directory.resolve(APT_DIR)) }
                }
            }
        }

        /**
         * A global pip or npm install: a mutation of the shared environment, staged, guarded and committed like a Debian one.
         * The staging copy may change only under `/usr/local`; any other change, dpkg's status included, refuses the install.
         */
        private suspend fun installGlobal(plan: PackagePlan, directory: Path, context: ToolContext): ToolOutcome {
            val operations = language ?: return failure("pip and npm packages are not available here. The installed packages are unchanged.")
            val source = sharedTargetOf(directory) ?: return failure(STALE_PLAN)
            val stage = Files.createTempDirectory(directory, STAGE_PREFIX)
            val scratch = Files.createTempDirectory(directory, STAGE_PREFIX)
            try {
                copyToStage(source.rootfs, stage)
                if (stateOf(stage) != plan.stateSha256) {
                    throw MutationFailure("The installed packages changed while the environment was copied. Request a new plan.")
                }
                val status = readStatus(stage) ?: throw MutationFailure("The copied environment has no dpkg status.")
                val outside = outsideLocalSnapshot(stage)
                val problem = when (plan.ecosystem) {
                    Ecosystem.PIP -> operations.installPip(context, stage, scratch, plan.resolved, intoTarget = false)
                    else -> {
                        val project = realDirectories(stage, GLOBAL_NPM_DIR)
                        // A shrinkwrap would win over the approved lockfile in `npm ci`.
                        deleteEntry(project.resolve(NPM_SHRINKWRAP))
                        writeNpmProject(project, checkNotNull(plan.npmManifest), checkNotNull(plan.npmLockfile))
                        operations.installNpm(context, stage, scratch, GLOBAL_NPM_GUEST, workspace = null)
                    }
                }
                problem?.let { throw MutationFailure(it) }
                outsideLocalChange(outside, outsideLocalSnapshot(stage))?.let {
                    throw MutationFailure("The install changed files outside /usr/local ($it), so it was refused.")
                }
                if (!readStatus(stage).contentEquals(status)) throw MutationFailure("The install changed the Debian package state, so it was refused.")
                verifyLanguageInstall(plan, stage)
                if (plan.ecosystem == Ecosystem.NPM) linkGlobalNpmBins(stage)
                retargetLinks(stage, stage.toString(), directory.resolve(ROOT_DIR).toString())
                writeMarker(stage, plan.environmentVersion, plan.environmentSha256)
                writeRequested(stage, readRequested(stage) + plan.specs.map { RequestedPackage(plan.ecosystem, it.key) })

                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) { commit(directory, stage) }
                return ToolOutcome(
                    buildString {
                        append("Installed ").append(plan.resolved.size).append(' ').append(plan.ecosystem.wire)
                        append(" package(s) in /usr/local of the shared package environment (plan ").append(plan.digest)
                        append("). Every chat and project can use them.\n")
                        plan.resolved.forEach { append(it.name).append(' ').append(it.version).append('\n') }
                    }.trim(),
                    target = plan.digest, succeeded = true,
                )
            } catch (e: MutationFailure) {
                return failure("${e.message} The installed packages are unchanged.")
            } finally {
                withContext(NonCancellable + io) {
                    runCatching { forceDeleteTree(stage) }
                    runCatching { forceDeleteTree(scratch) }
                }
            }
        }

        /**
         * A workspace pip or npm install: into the scope's prefix, with the shared environment's runtime. It changes no part of
         * the environment, so nothing is staged and no other plan goes stale; it holds the environment lock as a run does.
         */
        private suspend fun installWorkspace(plan: PackagePlan, directory: Path, context: ToolContext): ToolOutcome {
            val operations = language ?: return failure("pip and npm packages are not available here. Nothing was installed.")
            val root = sharedTargetOf(directory)?.rootfs ?: return failure(STALE_PLAN)
            val workspace = directories.files(scope)
            val prefix = directories.prefix(scope, plan.ecosystem)
            val scratch = Files.createTempDirectory(directory, STAGE_PREFIX)
            try {
                when (plan.ecosystem) {
                    Ecosystem.PIP -> {
                        operations.installPip(context, root, scratch, plan.resolved, intoTarget = true)?.let {
                            return failure("$it The workspace's pip packages are unchanged; plan again to retry.")
                        }
                        mergePipTarget(scratch.resolve(PIP_TARGET_DIR), prefix)
                        removeStaleDistInfo(prefix, plan.resolved)
                    }
                    else -> {
                        val (manifest, lockfile) = npmFilesIn(prefix)
                        // A shrinkwrap would win over the approved lockfile in `npm ci`.
                        deleteEntry(prefix.resolve(NPM_SHRINKWRAP))
                        writeNpmProject(prefix, checkNotNull(plan.npmManifest), checkNotNull(plan.npmLockfile))
                        operations.installNpm(context, root, scratch, NPM_PREFIX_GUEST, workspace)?.let {
                            // Best effort: the package list and lockfile go back, so a new plan starts from what was there.
                            restore(prefix.resolve("package.json"), manifest)
                            restore(prefix.resolve("package-lock.json"), lockfile)
                            return failure("$it The workspace's npm packages may be incomplete; plan again to retry.")
                        }
                    }
                }
                try {
                    verifyLanguageInstall(plan, root, prefix)
                } catch (e: MutationFailure) {
                    return failure("${e.message} Plan again to retry.")
                }
                return ToolOutcome(
                    buildString {
                        append("Installed ").append(plan.resolved.size).append(' ').append(plan.ecosystem.wire).append(" package(s) in ")
                        append(if (plan.scope is WorkspaceScope.Project) "this project's" else "this chat's")
                        append(" workspace at ").append(if (plan.ecosystem == Ecosystem.PIP) PIP_PREFIX_GUEST else NPM_PREFIX_GUEST)
                        append(" (plan ").append(plan.digest).append("). Commands run with shell_exec find them first.\n")
                        plan.resolved.forEach { append(it.name).append(' ').append(it.version).append('\n') }
                    }.trim(),
                    target = plan.digest, succeeded = true,
                )
            } finally {
                withContext(NonCancellable + io) { runCatching { forceDeleteTree(scratch) } }
            }
        }

        /** Checks the installed versions against the plan: pip's dist-info folders, or every package of the npm lockfile. */
        private fun verifyLanguageInstall(plan: PackagePlan, root: Path, prefix: Path? = null) {
            val problem = when (plan.ecosystem) {
                Ecosystem.PIP -> pipInstallMismatch(prefix?.let(::listOf) ?: globalPipSites(root), plan.resolved)
                else -> npmInstallMismatch(prefix ?: root.resolve(GLOBAL_NPM_DIR), checkNotNull(plan.npmLock))
            }
            problem?.let { throw MutationFailure("The installed packages differ from the plan: $it") }
        }

        private fun restore(file: Path, text: String?) {
            runCatching { if (text == null) Files.deleteIfExists(file) else replaceFile(file, text) }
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
            "Work out what removing installed packages from the package environment that all chats and projects share would do: the " +
                "requested packages, the packages that depend on them or were only needed by them, and the space freed. Nothing " +
                "is removed. ecosystem \"deb\" (the default) removes Debian packages and refuses the Debian base system; \"pip\" " +
                "or \"npm\" removes global packages from /usr/local (names only; workspace packages go with their project or chat, " +
                "and Debian packages are never touched). Refuses packages that are not installed. Then call shell_package_remove " +
                "with the plan digest."
        override val inputSchema = REMOVE_SCHEMA

        override fun assess(args: JsonObject) = if (removalRequest(args) == null) RiskAssessment.DENIED else RiskAssessment.READ_ONLY

        override fun describe(args: JsonObject): UiText {
            val request = removalRequest(args)
            return UiText("package_remove_plan", buildMap {
                put("packages", JsonPrimitive(request?.names.orEmpty().joinToString(", ")))
                if (request != null && request.ecosystem != Ecosystem.DEB) {
                    put("ecosystem", JsonPrimitive(request.ecosystem.wire))
                    put("location", JsonPrimitive(PACKAGE_LOCATION_GLOBAL))
                }
            })
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            val request = removalRequest(args) ?: return failure("Invalid package request.")
            return lock.withLock {
                withContext(io) {
                    try {
                        plan(request)
                    } catch (_: IOException) {
                        failure("Could not read the installed packages. No plan was saved.")
                    }
                }
            }
        }

        private fun plan(request: PackageRequest): ToolOutcome {
            // A new request supersedes this scope's previous removal plan, even if it is refused. Nothing is created
            // for a refusal, and the install plan is never touched.
            directories.existingPlans(scope)?.let { Files.deleteIfExists(it.resolve(REMOVE_PLAN_FILE)) }
            val directory = existingEnvironmentDirectory() ?: return failure(NO_PACKAGES)
            recover(directory)
            if (environmentRootOf(directory) == null) return failure(NO_PACKAGES)
            val target = sharedTargetOf(directory) ?: return failure(ENVIRONMENT_DAMAGED)
            val status = readStatus(target.rootfs) ?: return failure(ENVIRONMENT_DAMAGED)
            val entries = parseDpkgStatus(status) ?: return failure(ENVIRONMENT_DAMAGED)
            val state = stateOf(target.rootfs) ?: return failure(ENVIRONMENT_DAMAGED)
            val requested = request.names
            val resolved = when (request.ecosystem) {
                Ecosystem.DEB -> resolveRemoval(requested, entries, protectedBase(target.rootfs), readRequestedNames(target.rootfs, Ecosystem.DEB))
                Ecosystem.PIP -> if (entries[PIP_RUNTIME]?.installed != true) {
                    RemovalResolution.Rejected("Removing pip packages needs the Debian package $PIP_RUNTIME, which is not installed.")
                } else {
                    resolvePipRemoval(requested, globalPipDists(target.rootfs), readRequestedNames(target.rootfs, Ecosystem.PIP))
                }
                Ecosystem.NPM -> {
                    val lockfile = globalNpmLockfile(target.rootfs)
                    if (lockfile == null) {
                        RemovalResolution.Rejected("No npm packages are installed for all chats and projects.")
                    } else {
                        try {
                            when (val npm = resolveNpmRemoval(requested, NpmLock.parse(lockfile, registries))) {
                                is NpmRemovalResolution.Rejected -> RemovalResolution.Rejected(npm.reason)
                                is NpmRemovalResolution.Resolved -> RemovalResolution.Resolved(
                                    npm.requested, npm.alsoRemoved,
                                    npm.removedPaths.sumOf { safeChild(target.rootfs.resolve(GLOBAL_NPM_DIR), it)?.let(::treeSize) ?: 0L },
                                )
                            }
                        } catch (e: IllegalArgumentException) {
                            RemovalResolution.Rejected("The global npm lockfile cannot be read: ${e.message}")
                        }
                    }
                }
            }
            val removal = when (resolved) {
                is RemovalResolution.Rejected -> return failure("${resolved.reason} No plan was saved, and nothing was removed.")
                is RemovalResolution.Resolved -> resolved
            }
            val orphans = if (request.ecosystem == Ecosystem.DEB) interpreterOrphans(target.rootfs, removal) else emptyList()
            val plan = try {
                RemovalPlan(
                    scope, target.environmentVersion, target.environmentSha256, state,
                    removal.requested, removal.alsoRemoved, removal.freedBytes, request.ecosystem, orphans,
                )
            } catch (_: IllegalArgumentException) {
                return failure("The removal plan is not valid. No plan was saved, and nothing was removed.")
            }
            write(directories.plans(scope).resolve(REMOVE_PLAN_FILE), plan.toJson())
            return ToolOutcome(
                buildString {
                    append("Removal plan ").append(plan.digest).append('\n')
                    append("Environment: ").append(environmentText(plan.environmentVersion, plan.environmentSha256)).append('\n')
                    if (plan.ecosystem != Ecosystem.DEB) append("Ecosystem: ").append(plan.ecosystem.wire).append(" (global, /usr/local)\n")
                    append("Remove:\n").append(plan.requestedLines).append('\n')
                    append("Also removed:\n").append(plan.alsoRemovedLines).append('\n')
                    if (plan.interpreterOrphans.isNotEmpty()) {
                        append("Global pip/npm packages that lose their interpreter (they stay installed but cannot run):\n")
                            .append(plan.interpreterOrphans.joinToString("\n")).append('\n')
                    }
                    append("Space freed (estimate): ").append(plan.freedBytes).append(" bytes\n")
                    append("Nothing was removed. To ask the owner to approve and remove exactly these packages from every chat and project, ")
                        .append("call shell_package_remove with plan \"").append(plan.digest).append("\".")
                },
                target = plan.digest, succeeded = true,
            )
        }

        /** The global pip packages when `python3` goes, and the global npm packages when `nodejs` goes. */
        private fun interpreterOrphans(root: Path, removal: RemovalResolution.Resolved): List<String> {
            val removed = (removal.requested + removal.alsoRemoved).map { it.name }.toSet()
            return buildList {
                if (PYTHON_INTERPRETER in removed) {
                    globalPipDists(root).forEach { add("pip:${it.name} ${it.version}") }
                }
                if (NODE_INTERPRETER in removed) {
                    val lockfile = globalNpmLockfile(root)
                    val lock = lockfile?.let { runCatching { NpmLock.parse(it, registries) }.getOrNull() }
                    lock?.entries?.values?.forEach { add("npm:${it.display} ${it.version}") }
                }
            }.distinct()
        }
    }

    private inner class RemoveTool(private val scope: WorkspaceScope) : Tool {
        override val name = "shell_package_remove"
        override val workspaceNeed = WorkspaceNeed.ANY
        override val description =
            "Ask the owner to approve a saved removal plan by its digest (from shell_package_remove_plan), then remove exactly those " +
                "packages from the Linux package environment that all chats and projects share, so no chat or project can use them any " +
                "more. Fails without changing the environment if the installed packages changed since the plan was made."
        override val inputSchema = PLAN_DIGEST_SCHEMA

        /** Depends only on the stored plan's identity, so another chat's or project's install does not void a waiting card. */
        override fun assess(args: JsonObject) = if (storedPlan(args) == null) RiskAssessment.DENIED else RiskAssessment.DESTRUCTIVE

        /** Every field comes from the stored plan: the card shows exactly the set that is purged. */
        override fun describe(args: JsonObject): UiText {
            val plan = storedPlan(args)
                ?: return UiText("package_remove", mapOf("plan" to JsonPrimitive(digestArg(args).orEmpty())))
            return UiText(
                "package_remove", buildMap {
                    put("plan", JsonPrimitive(plan.digest))
                    if (plan.ecosystem != Ecosystem.DEB) {
                        put("ecosystem", JsonPrimitive(plan.ecosystem.wire))
                        put("location", JsonPrimitive(PACKAGE_LOCATION_GLOBAL))
                    }
                    put("packages", JsonPrimitive(plan.requestedLines))
                    put("alsoRemoved", JsonPrimitive(plan.alsoRemovedLines))
                    if (plan.interpreterOrphans.isNotEmpty()) put("interpreterOrphans", JsonPrimitive(plan.interpreterOrphans.joinToString("\n")))
                    put("freedBytes", JsonPrimitive(plan.freedBytes))
                    put("environment", JsonPrimitive(environmentText(plan.environmentVersion, plan.environmentSha256)))
                },
            )
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome = lock.withLock {
            withContext(io) {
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

        /** [storedPlan] when the shared root still has the environment and combined state it was made against. Only under the lock. */
        private fun currentPlan(args: JsonObject, directory: Path?): RemovalPlan? {
            val plan = storedPlan(args) ?: return null
            val target = sharedTargetOf(directory) ?: return null
            if (plan.environmentVersion != target.environmentVersion || plan.environmentSha256 != target.environmentSha256) return null
            if (plan.stateSha256 != stateOf(target.rootfs)) return null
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
            val scratch = if (plan.ecosystem == Ecosystem.PIP) Files.createTempDirectory(directory, STAGE_PREFIX) else null
            try {
                copyToStage(root, stage)
                if (stateOf(stage) != plan.stateSha256) {
                    throw MutationFailure("The installed packages changed while the environment was copied. Request a new plan.")
                }
                when (plan.ecosystem) {
                    Ecosystem.DEB -> purge(plan, stage, context)
                    Ecosystem.PIP -> uninstallPip(plan, stage, checkNotNull(scratch), context)
                    Ecosystem.NPM -> pruneNpm(plan, stage)
                }
                retargetLinks(stage, stage.toString(), root.toString())
                writeMarker(stage, plan.environmentVersion, plan.environmentSha256)

                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) { commit(directory, stage) }
                return ToolOutcome(
                    buildString {
                        append("Removed ").append(set.size).append(' ')
                        if (plan.ecosystem != Ecosystem.DEB) append(plan.ecosystem.wire).append(' ')
                        append("package(s) from the shared package environment (plan ").append(plan.digest)
                        append("). The result matches the plan, and no chat or project can use them any more.\n")
                        (plan.requested + plan.alsoRemoved).sortedBy { it.name }.forEach { append(it).append('\n') }
                    }.trim(),
                    target = plan.digest, succeeded = true,
                )
            } catch (e: MutationFailure) {
                return failure("${e.message} The installed packages are unchanged.")
            } finally {
                // Best effort, as for an install: a leftover stage is removed by the next `recover`.
                withContext(NonCancellable + io) {
                    runCatching { forceDeleteTree(stage) }
                    scratch?.let { runCatching { forceDeleteTree(it) } }
                }
            }
        }

        private suspend fun purge(plan: RemovalPlan, stage: Path, context: ToolContext) {
            val set = plan.names
            val staged = readStatus(stage) ?: throw MutationFailure("The copied environment has no dpkg status.")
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
            writeRequested(stage, readRequested(stage).filter { it.ecosystem != Ecosystem.DEB || it.name in after })
        }

        /** `pip uninstall` in the staging copy, guarded like a global install: only `/usr/local` may change. */
        private suspend fun uninstallPip(plan: RemovalPlan, stage: Path, scratch: Path, context: ToolContext) {
            val operations = language ?: throw MutationFailure("pip packages cannot be removed here.")
            val status = readStatus(stage) ?: throw MutationFailure("The copied environment has no dpkg status.")
            val before = globalPipDists(stage).map { it.name to it.version }.toSet()
            val outside = outsideLocalSnapshot(stage)
            operations.uninstallPip(context, stage, scratch, plan.names)?.let { throw MutationFailure(it) }
            outsideLocalChange(outside, outsideLocalSnapshot(stage))?.let {
                throw MutationFailure("The removal changed files outside /usr/local ($it), so it was refused.")
            }
            if (!readStatus(stage).contentEquals(status)) throw MutationFailure("The removal changed the Debian package state, so it was refused.")
            val after = globalPipDists(stage).map { it.name to it.version }.toSet()
            val expected = before.filter { it.first !in plan.names }.toSet()
            if (after != expected) throw MutationFailure("The pip result differs from the plan.")
            val removed = plan.names.toSet()
            dropRequested(stage, Ecosystem.PIP, removed)
        }

        /** Deletes the planned paths of the global npm tree on the host: nothing is resolved or downloaded again. */
        private fun pruneNpm(plan: RemovalPlan, stage: Path) {
            val project = safeChild(stage, GLOBAL_NPM_DIR) ?: throw MutationFailure("The global npm packages are missing.")
            val lockfile = npmFilesIn(project).second ?: throw MutationFailure("The global npm lockfile is missing.")
            val lock = try {
                NpmLock.parse(lockfile, registries)
            } catch (e: IllegalArgumentException) {
                throw MutationFailure("The global npm lockfile cannot be read: ${e.message}")
            }
            val removal = when (val result = resolveNpmRemoval(plan.requested.map { it.name }, lock)) {
                is NpmRemovalResolution.Rejected -> throw MutationFailure(result.reason)
                is NpmRemovalResolution.Resolved -> result
            }
            if (removal.removedPaths.map { it.removePrefix("node_modules/") }.sorted() != plan.names) {
                throw MutationFailure("The npm packages to remove differ from the plan.")
            }
            pruneNpmTree(project, removal.removedPaths)
            writeNpmProject(project, removal.manifest, removal.lockfile)
            linkGlobalNpmBins(stage)
            val removed = plan.requested.map { it.name }.toSet()
            dropRequested(stage, Ecosystem.NPM, removed)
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

    /** A checked package request: Debian names, or pip/npm specs with their location ([names] sorted, no duplicates). */
    private class PackageRequest(val ecosystem: Ecosystem, val location: PackageLocation?, val names: List<String>) {
        val specs: List<LanguageSpec> get() = names.map { checkNotNull(LanguageSpec.parse(ecosystem, it)) }
    }

    /**
     * The plan tool's request, or null when it is malformed: `packages` (1 to [MAX_REQUEST] names of the ecosystem), an
     * optional `ecosystem` (deb by default), and a `location` that pip and npm need. Debian packages are always shared, so
     * for them `global` is ignored and `workspace` refused.
     */
    private fun planRequest(args: JsonObject): PackageRequest? {
        if (!PLAN_KEYS.containsAll(args.keys)) return null
        val ecosystem = args["ecosystem"]?.let { it.stringOrNull()?.let(Ecosystem::of) ?: return null } ?: Ecosystem.DEB
        if (locationProblem(args) != null) return null
        val location = args["location"]?.stringOrNull()?.let(PackageLocation::of)?.takeIf { ecosystem != Ecosystem.DEB }
        val texts = packageTexts(args["packages"]) ?: return null
        if (ecosystem == Ecosystem.DEB) {
            if (texts.any { !PACKAGE_NAME.matches(it) }) return null
        } else {
            val specs = texts.map { LanguageSpec.parse(ecosystem, it) ?: return null }
            // One version per package: `requests` and `requests==2.0` in one request are refused.
            if (specs.map { it.key }.toSet().size != specs.size) return null
        }
        return PackageRequest(ecosystem, location, texts)
    }

    /** Why a plan's location was refused, for the model, so it does not repeat the same call; null for any other problem. */
    private fun locationProblem(args: JsonObject): String? {
        if (!PLAN_KEYS.containsAll(args.keys)) return null
        val ecosystem = args["ecosystem"]?.let { it.stringOrNull()?.let(Ecosystem::of) ?: return null } ?: Ecosystem.DEB
        val location = args["location"]?.let { it.stringOrNull()?.let(PackageLocation::of) ?: return LOCATION_UNKNOWN }
        return when {
            ecosystem == Ecosystem.DEB && location == PackageLocation.WORKSPACE -> LOCATION_DEB
            ecosystem != Ecosystem.DEB && location == null -> LOCATION_MISSING
            else -> null
        }
    }

    /**
     * The removal plan tool's request: `packages` names (no versions), an optional `ecosystem`, and for pip and npm an optional
     * `location` that may only be `global`, since workspace packages are never removed one by one.
     */
    private fun removalRequest(args: JsonObject): PackageRequest? {
        if (!PLAN_KEYS.containsAll(args.keys)) return null
        val ecosystem = args["ecosystem"]?.let { it.stringOrNull()?.let(Ecosystem::of) ?: return null } ?: Ecosystem.DEB
        args["location"]?.let { if (it.stringOrNull() != PackageLocation.GLOBAL.wire) return null }
        val names = packageTexts(args["packages"])?.map { LanguageNames.removalName(ecosystem, it) ?: return null } ?: return null
        return PackageRequest(ecosystem, if (ecosystem == Ecosystem.DEB) null else PackageLocation.GLOBAL, names.distinct().sorted())
    }

    private fun packageTexts(element: JsonElement?): List<String>? {
        val array = element as? JsonArray ?: return null
        if (array.isEmpty() || array.size > MAX_REQUEST) return null
        return array.map { it.stringOrNull() ?: return null }.distinct().sorted()
    }

    /** Null for a missing, unreadable, malformed, altered or older-format plan. Never creates anything. */
    private fun loadPlan(scope: WorkspaceScope): PackagePlan? = loadStored(scope, PLAN_FILE) { PackagePlan.fromJson(it, registries) }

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
        /** Large enough for an npm plan, which carries its package list and lockfile. */
        private const val PLAN_FILE_LIMIT = 8L shl 20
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

        private val PLAN_KEYS = setOf("packages", "ecosystem", "location")

        /** The request of the plan and removal plan tools: only `packages` is required; each item is checked per ecosystem in code. */
        private fun requestSchema(locations: List<String>, packagesText: String) = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("packages", buildJsonObject {
                    put("type", "array")
                    put("minItems", 1)
                    put("maxItems", MAX_REQUEST)
                    put("description", packagesText)
                    put("items", buildJsonObject {
                        put("type", "string")
                        put("minLength", 1)
                        put("maxLength", 300)
                    })
                })
                put("ecosystem", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(Ecosystem.entries.map { JsonPrimitive(it.wire) }))
                })
                put("location", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(locations.map(::JsonPrimitive)))
                    put("description", "pip and npm only. Debian packages are always shared by all chats and projects: leave it out.")
                })
            })
            put("additionalProperties", false)
            put("required", JsonArray(listOf(JsonPrimitive("packages"))))
        }

        private const val LOCATION_DEB = "Debian packages always go into the package environment that all chats and projects " +
            "share, so they have no workspace location. Call shell_package_plan again without location."
        private const val LOCATION_MISSING = "pip and npm packages need a location: \"workspace\" (this project or chat only) or " +
            "\"global\" (all chats and projects). Ask the owner which one, then call shell_package_plan again with it."
        private const val LOCATION_UNKNOWN = "location must be \"workspace\" or \"global\". Leave it out for Debian packages."

        private val PLAN_SCHEMA = requestSchema(
            PackageLocation.entries.map { it.wire },
            "deb: Debian names. pip: name or name==version. npm: name, @scope/name, or either with @version.",
        )
        private val REMOVE_SCHEMA = requestSchema(listOf(PackageLocation.GLOBAL.wire), "Package names without versions.")

        /** Card keys of pip and npm plans and of workspace installs; a global pip/npm install uses `package_install`. */
        const val CARD_PLAN_REGISTRY = PACKAGE_CARD_PLAN_REGISTRY
        const val CARD_INSTALL_WORKSPACE = PACKAGE_CARD_INSTALL_WORKSPACE

        /** The Debian packages that bring pip and npm; a pip or npm plan needs them installed and never adds them. */
        const val PIP_RUNTIME = "python3-pip"
        const val NPM_SHRINKWRAP = "npm-shrinkwrap.json"
        const val NPM_RUNTIME = "npm"

        /** Removing these Debian packages leaves the global pip or npm packages without their interpreter. */
        const val PYTHON_INTERPRETER = "python3"
        const val NODE_INTERPRETER = "nodejs"

        fun runtimeMissing(ecosystem: Ecosystem): String {
            val runtime = if (ecosystem == Ecosystem.PIP) PIP_RUNTIME else NPM_RUNTIME
            return "${ecosystem.wire} packages need the Debian package $runtime, which is not installed in the package environment. " +
                "Plan deb $runtime first (shell_package_plan with ecosystem \"deb\"), install it, then plan this again. " +
                "Nothing was contacted, and no plan was saved."
        }

        /** The plan's location in words, for the model. */
        fun locationText(plan: PackagePlan): String = when (plan.location) {
            PackageLocation.GLOBAL -> "all chats and projects (/usr/local)"
            PackageLocation.WORKSPACE -> (if (plan.scope is WorkspaceScope.Project) "this project's workspace (" else "this chat's workspace (") +
                (if (plan.ecosystem == Ecosystem.PIP) PIP_PREFIX_GUEST else NPM_PREFIX_GUEST) + ")"
            null -> "the shared package environment"
        }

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

        fun requestedLines(plan: PackagePlan): String {
            if (plan.ecosystem != Ecosystem.DEB) {
                return plan.specs.joinToString("\n") { spec ->
                    plan.resolved.firstOrNull { it.name == spec.key }?.toString() ?: "${spec.text} (already installed)"
                }
            }
            return plan.requested.joinToString("\n") { name ->
                plan.packages.firstOrNull { it.name == name }?.let { "${it.name} ${it.version}" } ?: "$name (not downloaded)"
            }
        }

        fun dependencyLines(plan: PackagePlan): String {
            if (plan.ecosystem != Ecosystem.DEB) {
                val keys = plan.specs.map { it.key }.toSet()
                return plan.resolved.filter { it.name !in keys }.joinToString("\n").ifEmpty { "none" }
            }
            return plan.packages.filter { it.name !in plan.requested }.joinToString("\n") { "${it.name} ${it.version}" }.ifEmpty { "none" }
        }
    }
}
