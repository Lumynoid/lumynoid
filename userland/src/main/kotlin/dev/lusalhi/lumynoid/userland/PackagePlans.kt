package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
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
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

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
 * The canonical result of resolving a request against verified repository metadata. The digest covers everything the
 * owner approves, so any change to the request, the packages, the environment or the project produces a different plan.
 */
internal class PackagePlan(
    val workspaceId: String,
    val projectId: String,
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
        require(CodingWorkspace.isValidId(workspaceId) && CodingWorkspace.isValidId(projectId)) { "Invalid plan identity" }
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
        append("lumynoid-package-plan-v2\n")
        append("environment=").append(environmentVersion).append(' ').append(environmentSha256).append('\n')
        append("state=").append(stateSha256).append('\n')
        append("project=").append(projectId).append('\n')
        append("workspace=").append(workspaceId).append('\n')
        append("requested=").append(this@PackagePlan.requested.joinToString(",")).append('\n')
        for (p in this@PackagePlan.packages) {
            append("package=").append(p.name).append(' ').append(p.version).append(' ').append(p.architecture).append(' ')
                .append(p.size).append(' ').append(p.sha256).append(' ').append(p.url).append('\n')
        }
    }

    val digest: String = MessageDigest.getInstance("SHA-256").digest(canonical.encodeToByteArray()).toHexString()

    fun toJson(): String = buildJsonObject {
        put("format", FORMAT)
        put("digest", digest)
        put("workspaceId", workspaceId)
        put("projectId", projectId)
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
        private const val FORMAT = 2
        val ENVIRONMENT_VERSION = Regex("[a-z0-9.\\-]+")

        /** Parses a stored plan and recomputes its digest; any malformed or altered file throws. */
        fun fromJson(text: String): PackagePlan {
            val root = Json.parseToJsonElement(text).jsonObject
            require(root.getValue("format").jsonPrimitive.long == FORMAT.toLong()) { "Unsupported plan format" }
            val plan = PackagePlan(
                root.getValue("workspaceId").jsonPrimitive.content,
                root.getValue("projectId").jsonPrimitive.content,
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

/** One stanza of dpkg's status file. [status] is the whole `Status:` value, for example `install ok installed`. */
internal data class DpkgEntry(val version: String, val architecture: String, val status: String)

/** Parses dpkg's `status` file; null when a stanza lacks a field or a package appears twice. */
internal fun parseDpkgStatus(bytes: ByteArray): Map<String, DpkgEntry>? {
    val entries = linkedMapOf<String, DpkgEntry>()
    var name: String? = null
    var version: String? = null
    var architecture: String? = null
    var status: String? = null
    var open = false
    fun flush(): Boolean {
        if (!open) return true
        val n = name
        val v = version
        val a = architecture
        val s = status
        name = null
        version = null
        architecture = null
        status = null
        open = false
        if (n == null || v == null || a == null || s == null) return false
        return entries.put(n, DpkgEntry(v, a, s)) == null
    }
    for (line in bytes.decodeToString().lineSequence()) {
        if (line.isBlank()) {
            if (!flush()) return null
            continue
        }
        if (line[0] == ' ' || line[0] == '\t') continue
        open = true
        when {
            line.startsWith("Package: ") -> name = line.removePrefix("Package: ").trim()
            line.startsWith("Version: ") -> version = line.removePrefix("Version: ").trim()
            line.startsWith("Architecture: ") -> architecture = line.removePrefix("Architecture: ").trim()
            line.startsWith("Status: ") -> status = line.removePrefix("Status: ").trim()
        }
    }
    return if (flush()) entries else null
}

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
 * Package tools for project chats. 9.2 resolves a request into a plan; 9.3 installs exactly that plan into the project's own
 * copy of the glibc rootfs (`root`), through a staging copy that replaces `root` by a single rename. Tool instances are
 * built per task so that [assess] and [describe], which see only arguments, are bound to the task's project.
 */
internal class PackagePlans(
    private val storage: Path,
    private val environment: GlibcEnvironment,
    private val guest: AptGuest,
    private val redact: (String) -> String = { it },
    /** Starts programs from a project's `root` for [PackageRunTool]; null leaves the run tool out. */
    private val runGuest: PackageRunGuest? = null,
    /** The project's workspace files, for validating the run tool's working folder. */
    private val files: CodingWorkspace? = null,
) {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val workspaces = CodingWorkspace(storage)

    /**
     * Empty outside project chats: plain chats never see package tools. [allowRun] is false for scheduled tasks, which
     * can never run an installed program because every run needs a fresh approval.
     */
    fun tools(context: ToolContext, allowRun: Boolean = true): List<Tool> {
        val workspaceId = context.workspaceId ?: return emptyList()
        val projectId = context.projectId ?: return emptyList()
        if (!CodingWorkspace.isValidId(workspaceId) || !CodingWorkspace.isValidId(projectId)) return emptyList()
        val tools = listOf(SetupTool(), PlanTool(workspaceId, projectId), InstallTool(workspaceId, projectId))
        val guest = runGuest
        val workspaceFiles = files
        if (!allowRun || guest == null || workspaceFiles == null) return tools
        return tools + PackageRunTool(workspaceId, projectId, this, workspaceFiles, guest, redact)
    }

    /**
     * The project's installed root for 9.4 (guest execution), or null when it has none. Runs under the workspace lock, so it
     * waits for an install in progress and first repairs an interrupted rename.
     */
    suspend fun installedRoot(workspaceId: String): Path? = lock(workspaceId).withLock {
        withContext(Dispatchers.IO) {
            val directory = workspaces.existingDirectory(workspaceId) ?: return@withContext null
            recover(directory)
            directory.resolve(ROOT_DIR).takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) && readMarker(it) != null }
        }
    }

    /**
     * Runs [block] with the project's installed root (null when it has none) while holding the workspace lock that installs
     * and plans also take, so a program never runs in a root that is being swapped and an install waits for the program.
     * An interrupted swap is repaired first.
     */
    suspend fun <T> withInstalledRoot(workspaceId: String, block: suspend (Path?) -> T): T = lock(workspaceId).withLock {
        val root = withContext(Dispatchers.IO) {
            val directory = workspaces.existingDirectory(workspaceId) ?: return@withContext null
            recover(directory)
            directory.resolve(ROOT_DIR).takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) && readMarker(it) != null }
        }
        block(root)
    }

    private fun lock(workspaceId: String) = locks.computeIfAbsent(workspaceId) { Mutex() }

    private fun failure(message: String) = ToolOutcome(message, succeeded = false)

    private fun tail(output: String) = redact(output).trim().takeLast(1_200)

    private fun schema(properties: JsonObject) = buildJsonObject {
        put("type", "object")
        put("properties", properties)
        put("additionalProperties", false)
        put("required", JsonArray(properties.keys.map(::JsonPrimitive)))
    }

    // --- target environment: the project's own root when it has one, otherwise the shared base rootfs

    /** The rootfs a plan is made against and an install copies from, plus the environment it descends from. */
    private class Target(val rootfs: Path, val environmentVersion: String, val environmentSha256: String)

    /** The project root as it is right now, read-only: `root`, or `root.old` while a rename was interrupted. */
    private fun projectRootOf(directory: Path?): Path? {
        if (directory == null) return null
        return listOf(ROOT_DIR, ROOT_OLD_DIR).map(directory::resolve).firstOrNull { Files.isDirectory(it, NOFOLLOW_LINKS) }
    }

    /** Null when there is no usable environment. Never creates or repairs anything. */
    private fun targetOf(directory: Path?): Target? {
        val projectRoot = projectRootOf(directory)
        if (projectRoot != null) {
            val (version, sha256) = readMarker(projectRoot) ?: return null
            return Target(projectRoot, version, sha256)
        }
        val base = environment.installer.locate() ?: return null
        return Target(base, environment.spec.version, environment.spec.sha256)
    }

    private fun readMarker(root: Path): Pair<String, String>? {
        val file = root.resolve(ROOT_MARKER)
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > 512) return null
        val parts = Files.readAllBytes(file).decodeToString().trim().split(' ')
        if (parts.size != 2 || !PackagePlan.ENVIRONMENT_VERSION.matches(parts[0]) || !PlannedPackage.SHA256.matches(parts[1])) return null
        return parts[0] to parts[1]
    }

    private fun readStatus(rootfs: Path): ByteArray? {
        val file = rootfs.resolve("var/lib/dpkg/status")
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > STATUS_LIMIT) return null
        return Files.readAllBytes(file)
    }

    /**
     * Repairs what a crash or kill can leave behind; only call under the workspace lock. A lone `root.old` is the last good
     * environment of an interrupted swap and comes back; a `root.old` next to `root` is a finished swap's leftover.
     */
    private fun recover(directory: Path) {
        Files.newDirectoryStream(directory, "$STAGE_PREFIX*").use { it.toList() }.forEach(::forceDeleteTree)
        val root = directory.resolve(ROOT_DIR)
        val old = directory.resolve(ROOT_OLD_DIR)
        if (!Files.exists(old, NOFOLLOW_LINKS)) return
        if (Files.exists(root, NOFOLLOW_LINKS)) forceDeleteTree(old) else Files.move(old, root, ATOMIC_MOVE)
    }

    /** Creates the per-project apt state, bound over the guest's apt directories, with an empty archive cache. */
    private fun prepareApt(directory: Path): Map<String, String> {
        val apt = ensureDirectory(directory, "apt")
        val lists = ensureDirectory(apt, "lists")
        ensureDirectory(lists, "partial")
        val cache = ensureDirectory(apt, "cache")
        // --print-uris lists only archives that are not cached, and an install must see only its own downloads.
        forceDeleteTree(cache.resolve("archives"))
        ensureDirectory(ensureDirectory(cache, "archives"), "partial")
        return mapOf(lists.toString() to "/var/lib/apt/lists", cache.toString() to "/var/cache/apt")
    }

    private inner class SetupTool : Tool {
        override val name = "shell_glibc_setup"
        override val requiresWorkspace = true
        override val description =
            "Download the Debian arm64 glibc package environment with owner approval. Use only when a package tool says setup is required."
        override val inputSchema = schema(JsonObject(emptyMap()))

        override fun assess(args: JsonObject) = if (args.isEmpty()) RiskAssessment.EGRESS else RiskAssessment.DENIED

        override fun describe(args: JsonObject) = UiText(
            "glibc_setup", mapOf(
                "version" to JsonPrimitive(environment.spec.version),
                "source" to JsonPrimitive(environment.releaseUrl),
                "sizeBytes" to JsonPrimitive(environment.spec.size),
            ),
        )

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            require(args.isEmpty())
            environment.installer.install(context.taskId)
            return ToolOutcome("Installed ${environment.spec.version}.", target = environment.spec.version, succeeded = true)
        }
    }

    private inner class PlanTool(private val workspaceId: String, private val projectId: String) : Tool {
        override val name = "shell_package_plan"
        override val requiresWorkspace = true
        override val description =
            "Resolve Debian arm64 (glibc) packages and their dependencies into a plan for this project, after the owner approves " +
                "contacting the Debian repository. Nothing is downloaded or installed. Then call shell_package_install with the plan digest."
        override val inputSchema = schema(buildJsonObject {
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

        override fun assess(args: JsonObject) = if (names(args) == null) RiskAssessment.DENIED else RiskAssessment.EGRESS

        override fun describe(args: JsonObject): UiText {
            val target = targetOf(workspaces.existingDirectory(workspaceId))
            return UiText(
                "package_plan", mapOf(
                    "packages" to JsonPrimitive(names(args).orEmpty().joinToString(", ")),
                    "source" to JsonPrimitive(SOURCES.joinToString(", ")),
                    "environment" to JsonPrimitive(
                        environmentText(target?.environmentVersion ?: environment.spec.version, target?.environmentSha256 ?: environment.spec.sha256),
                    ),
                    "project" to JsonPrimitive(projectId),
                ),
            )
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            val requested = names(args) ?: return failure("Invalid package request.")
            return lock(workspaceId).withLock {
                withContext(Dispatchers.IO) {
                    try {
                        plan(context, requested)
                    } catch (_: UserlandSetupRequired) {
                        failure(SETUP_REQUIRED)
                    } catch (_: IOException) {
                        failure("Could not prepare the package state for this project.")
                    }
                }
            }
        }

        private suspend fun plan(context: ToolContext, requested: List<String>): ToolOutcome {
            val existing = workspaces.existingDirectory(workspaceId)
            if (targetOf(existing) == null) return failure(if (projectRootOf(existing) != null) ENVIRONMENT_DAMAGED else SETUP_REQUIRED)
            val directory = workspaces.directory(workspaceId)
            recover(directory)
            val target = targetOf(directory) ?: return failure(ENVIRONMENT_DAMAGED)
            val status = readStatus(target.rootfs) ?: return failure(ENVIRONMENT_DAMAGED)
            // A new request supersedes the previous plan, even if this one fails.
            Files.deleteIfExists(directory.resolve(PLAN_FILE))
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
                    workspaceId, projectId, target.environmentVersion, target.environmentSha256, sha256Hex(status), requested, resolved.packages,
                )
            } catch (_: IllegalArgumentException) {
                return failure("The resolved plan is not valid. No plan was saved.")
            }
            write(directory.resolve(PLAN_FILE), plan.toJson())
            return ToolOutcome(summary(plan, target, resolved.alreadyInstalled), target = plan.digest, succeeded = true)
        }

        private fun summary(plan: PackagePlan, target: Target, already: List<String>) = buildString {
            append("Package plan ").append(plan.digest).append('\n')
            append("Environment: ").append(environmentText(target.environmentVersion, target.environmentSha256)).append('\n')
            append("Project: ").append(plan.projectId).append('\n')
            append("Source: ").append(plan.source).append('\n')
            append("Requested:\n").append(requestedLines(plan)).append('\n')
            append("Dependencies:\n").append(dependencyLines(plan)).append('\n')
            if (already.isNotEmpty()) append("Already installed: ").append(already.joinToString(", ")).append('\n')
            append("Download size: ").append(plan.downloadBytes).append(" bytes\n")
            append("Nothing was downloaded or installed. To ask the owner to approve and install this exact plan, call shell_package_install ")
                .append("with plan \"").append(plan.digest).append("\".")
        }
    }

    private class InstallFailure(message: String) : Exception(message)

    private inner class InstallTool(private val workspaceId: String, private val projectId: String) : Tool {
        override val name = "shell_package_install"
        override val requiresWorkspace = true
        override val description =
            "Ask the owner to approve a saved package plan by its digest, then download exactly those packages, verify them, and " +
                "install them in this project's own Linux environment. Other projects are not affected. Fails without changing " +
                "the project if anything differs from the plan."
        override val inputSchema = schema(buildJsonObject {
            put("plan", buildJsonObject {
                put("type", "string")
                put("pattern", "^[0-9a-f]{64}$")
            })
        })

        override fun assess(args: JsonObject) = if (currentPlan(args) == null) RiskAssessment.DENIED else RiskAssessment.PERSISTENT

        /** Reads the stored plan on every call, so a changed plan, project or environment changes the card and voids the approval. */
        override fun describe(args: JsonObject): UiText {
            val plan = currentPlan(args)
                ?: return UiText("package_install", mapOf("plan" to JsonPrimitive(digestArg(args).orEmpty())))
            return UiText(
                "package_install", mapOf(
                    "plan" to JsonPrimitive(plan.digest),
                    "packages" to JsonPrimitive(requestedLines(plan)),
                    "dependencies" to JsonPrimitive(dependencyLines(plan)),
                    "source" to JsonPrimitive(plan.source),
                    "environment" to JsonPrimitive(environmentText(plan.environmentVersion, plan.environmentSha256)),
                    "project" to JsonPrimitive(plan.projectId),
                    "sizeBytes" to JsonPrimitive(plan.downloadBytes),
                ),
            )
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome = lock(workspaceId).withLock {
            withContext(Dispatchers.IO) {
                val stale = "The plan is missing or no longer valid for this project's current packages. Request a new plan."
                currentPlan(args) ?: return@withContext failure(stale)
                try {
                    val directory = workspaces.directory(workspaceId)
                    recover(directory)
                    val plan = currentPlan(args) ?: return@withContext failure(stale)
                    install(plan, directory, context)
                } catch (e: IOException) {
                    failure("Installation could not be completed: ${tail(e.message.orEmpty())}. The project's packages are unchanged.")
                }
            }
        }

        private fun digestArg(args: JsonObject): String? {
            if (args.size != 1) return null
            val value = args["plan"] as? JsonPrimitive ?: return null
            return value.content.takeIf { value.isString && PlannedPackage.SHA256.matches(it) }
        }

        /**
         * The stored plan when it is exactly the approved digest, this task's project and workspace, and the environment and
         * installed-package state it was made against.
         */
        private fun currentPlan(args: JsonObject): PackagePlan? {
            val digest = digestArg(args) ?: return null
            val plan = loadPlan(workspaceId) ?: return null
            if (plan.digest != digest || plan.projectId != projectId || plan.workspaceId != workspaceId) return null
            val target = targetOf(workspaces.existingDirectory(workspaceId)) ?: return null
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
                val staged = readStatus(stage) ?: throw InstallFailure("The copied environment has no dpkg status.")
                if (sha256Hex(staged) != plan.stateSha256) {
                    throw InstallFailure("The project's packages changed while the environment was copied. Request a new plan.")
                }
                val before = parseDpkgStatus(staged) ?: throw InstallFailure("The installed package list of this project could not be read.")

                val binds = prepareApt(directory)
                val archives = directory.resolve("apt/cache/archives")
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

                val after = readStatus(stage)?.let(::parseDpkgStatus) ?: throw InstallFailure("The installed package list could not be read after installing.")
                dpkgMismatch(before, plan, after)?.let { throw InstallFailure("The dpkg result differs from the plan: $it") }
                // PRoot's link2symlink records faked hard links as symlinks with the absolute host path of the rootfs they
                // were made in; point them at the place the staging copy is about to take.
                retargetLinks(stage, stage.toString(), directory.resolve(ROOT_DIR).toString())
                Files.write(stage.resolve(ROOT_MARKER), "${plan.environmentVersion} ${plan.environmentSha256}\n".encodeToByteArray())

                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) { commit(directory, stage) }
                return ToolOutcome(
                    buildString {
                        append("Installed ").append(plan.packages.size).append(" package(s) in project ").append(plan.projectId)
                        append(" (plan ").append(plan.digest).append("). The dpkg result matches the plan.\n")
                        plan.packages.forEach { append(it.name).append(' ').append(it.version).append('\n') }
                    }.trim(),
                    target = plan.digest, succeeded = true,
                )
            } catch (e: InstallFailure) {
                return failure("${e.message} The project's packages are unchanged.")
            } finally {
                // Best effort: a failure here must not hide the real result (a committed install is not "unchanged").
                // Leftovers are removed by `recover` and `prepareApt`.
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { forceDeleteTree(stage) }
                    runCatching { forceDeleteTree(directory.resolve("apt")) }
                }
            }
        }

        private suspend fun runApt(context: ToolContext, stage: Path, binds: Map<String, String>, apt: List<String>, timeout: Long, step: String) {
            when (val result = guest.run(context, listOf("/usr/bin/apt-get", "-q") + apt, binds, stage, timeout)) {
                ProcessResult.Deadline -> throw InstallFailure("$step exceeded its deadline.")
                is ProcessResult.Exited -> if (result.code != 0) throw InstallFailure("$step failed (exit ${result.code}). ${tail(result.output)}")
            }
        }

        private fun hasLists(directory: Path): Boolean = Files.list(directory.resolve("apt/lists")).use { entries ->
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
                        throw InstallFailure("An incomplete download was left behind.")
                    }
                    return@forEach
                }
                val planned = expected[name] ?: throw InstallFailure("Apt downloaded a file that is not in the plan.")
                if (!Files.isRegularFile(entry, NOFOLLOW_LINKS) || Files.size(entry) != planned.size) {
                    throw InstallFailure("${planned.name} does not have the planned size.")
                }
                if (sha256Hex(entry) != planned.sha256) throw InstallFailure("${planned.name} does not match the planned SHA-256.")
                seen += name
            }
            val missing = expected.keys - seen
            if (missing.isNotEmpty()) throw InstallFailure("The planned package ${expected.getValue(missing.sorted().first()).name} was not downloaded.")
        }

        /** Makes the staged environment the project's `root`; the old one stays restorable until the new one is in place. */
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
            // `root` is complete. The old tree is removed by the next `recover`, so no cancellable work follows the swap.
        }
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

    /** Null for a missing, unreadable, malformed or altered plan. Never creates anything. */
    private fun loadPlan(workspaceId: String): PackagePlan? = try {
        val file = workspaces.existingDirectory(workspaceId)?.resolve(PLAN_FILE)
        if (file == null || !Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > PLAN_FILE_LIMIT) null
        else PackagePlan.fromJson(Files.readAllBytes(file).decodeToString())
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

        /** The project's own copy of the glibc rootfs, and the previous one while it is being replaced. */
        const val ROOT_DIR = "root"
        const val ROOT_OLD_DIR = "root.old"
        const val STAGE_PREFIX = ".stage-"

        /** Inside a project root: `<environment version> <environment sha256>` of the base rootfs it descends from. */
        const val ROOT_MARKER = ".lumynoid-package-root"
        private const val PLAN_FILE_LIMIT = 1L shl 20
        private const val STATUS_LIMIT = 64L shl 20
        private const val UPDATE_TIMEOUT_MILLIS = 10 * 60_000L
        private const val PRINT_URIS_TIMEOUT_MILLIS = 5 * 60_000L
        private const val DOWNLOAD_TIMEOUT_MILLIS = 30 * 60_000L
        private const val INSTALL_TIMEOUT_MILLIS = 30 * 60_000L

        /** Keeps apt's auto-installed marks in the per-project cache bind, not in the root a plan is made against. */
        val APT_STATE_OPTIONS = listOf("-o", "Dir::State::extended_states=/var/cache/apt/extended_states")

        val PACKAGE_NAME = Regex("[a-z0-9][a-z0-9+.\\-]{1,62}")
        const val SETUP_REQUIRED =
            "The Linux glibc package environment is not set up. Call shell_glibc_setup, then request the plan again. Nothing was contacted."
        const val ENVIRONMENT_DAMAGED =
            "The package environment of this project is damaged or incomplete. Nothing was contacted or changed."

        /** The repositories the rootfs trusts (Signed-By the Debian archive keyring). Plans may only point here. */
        val SOURCES = listOf("http://deb.debian.org/debian", "http://deb.debian.org/debian-security")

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

internal fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

internal fun sha256Hex(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().toHexString()
}
