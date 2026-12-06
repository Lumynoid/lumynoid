package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import kotlinx.coroutines.Dispatchers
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

/** Runs one command in the glibc guest with the given apt state binds. */
internal fun interface AptGuest {
    suspend fun run(context: ToolContext, argv: List<String>, binds: Map<String, String>, timeoutMillis: Long): ProcessResult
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
    requested: List<String>,
    packages: List<PlannedPackage>,
) {
    val requested: List<String> = requested.distinct().sorted()
    val packages: List<PlannedPackage> = packages.sortedBy { it.name }

    init {
        require(CodingWorkspace.isValidId(workspaceId) && CodingWorkspace.isValidId(projectId)) { "Invalid plan identity" }
        require(PlannedPackage.SHA256.matches(environmentSha256) && ENVIRONMENT_VERSION.matches(environmentVersion)) { "Invalid environment" }
        require(this.requested.isNotEmpty() && this.requested.size <= PackagePlans.MAX_REQUEST)
        require(this.requested.all(PackagePlans.PACKAGE_NAME::matches))
        require(this.packages.isNotEmpty() && this.packages.size <= PackagePlans.MAX_PLAN_PACKAGES)
        require(this.packages.map { it.name }.toSet().size == this.packages.size) { "Duplicate package" }
    }

    val downloadBytes: Long get() = packages.sumOf { it.size }

    val source: String get() = packages.mapNotNull { PackagePlans.sourceOf(it.url) }.distinct().sorted().joinToString(", ")

    private val canonical: String = buildString {
        append("lumynoid-package-plan-v1\n")
        append("environment=").append(environmentVersion).append(' ').append(environmentSha256).append('\n')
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
        put("format", 1)
        put("digest", digest)
        put("workspaceId", workspaceId)
        put("projectId", projectId)
        put("environmentVersion", environmentVersion)
        put("environmentSha256", environmentSha256)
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
        private val ENVIRONMENT_VERSION = Regex("[a-z0-9.\\-]+")

        /** Parses a stored plan and recomputes its digest; any malformed or altered file throws. */
        fun fromJson(text: String): PackagePlan {
            val root = Json.parseToJsonElement(text).jsonObject
            val plan = PackagePlan(
                root.getValue("workspaceId").jsonPrimitive.content,
                root.getValue("projectId").jsonPrimitive.content,
                root.getValue("environmentVersion").jsonPrimitive.content,
                root.getValue("environmentSha256").jsonPrimitive.content,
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
 * Package request tools for project chats. They never download a package: 9.2 resolves a request into a plan and records
 * the owner's approval of that exact plan; 9.3 installs. Tool instances are built per task so that [assess] and
 * [describe], which see only arguments, are bound to the task's project.
 */
internal class PackagePlans(
    private val storage: Path,
    private val environment: GlibcEnvironment,
    private val guest: AptGuest,
    private val redact: (String) -> String = { it },
) {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val workspaces = CodingWorkspace(storage)

    /** Empty outside project chats: plain chats never see package tools. */
    fun tools(context: ToolContext): List<Tool> {
        val workspaceId = context.workspaceId ?: return emptyList()
        val projectId = context.projectId ?: return emptyList()
        if (!CodingWorkspace.isValidId(workspaceId) || !CodingWorkspace.isValidId(projectId)) return emptyList()
        return listOf(SetupTool(), PlanTool(workspaceId, projectId), ApproveTool(workspaceId, projectId))
    }

    private fun lock(workspaceId: String) = locks.computeIfAbsent(workspaceId) { Mutex() }

    private fun environmentText() = "${environment.spec.version} (sha256 ${environment.spec.sha256})"

    private fun failure(message: String) = ToolOutcome(message, succeeded = false)

    private fun schema(properties: JsonObject) = buildJsonObject {
        put("type", "object")
        put("properties", properties)
        put("additionalProperties", false)
        put("required", JsonArray(properties.keys.map(::JsonPrimitive)))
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
                "contacting the Debian repository. Nothing is downloaded or installed. Then call shell_package_approve with the plan digest."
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

        override fun describe(args: JsonObject) = UiText(
            "package_plan", mapOf(
                "packages" to JsonPrimitive(names(args).orEmpty().joinToString(", ")),
                "source" to JsonPrimitive(SOURCES.joinToString(", ")),
                "environment" to JsonPrimitive(environmentText()),
                "project" to JsonPrimitive(projectId),
            ),
        )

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
            val digest = environment.installedDigest() ?: return failure(SETUP_REQUIRED)
            val directory = workspaces.directory(workspaceId)
            // A new request supersedes the previous plan and its approval, even if this one fails.
            Files.deleteIfExists(directory.resolve(PLAN_FILE))
            Files.deleteIfExists(directory.resolve(APPROVAL_FILE))
            val apt = ensureDirectory(directory, "apt")
            val lists = ensureDirectory(apt, "lists")
            ensureDirectory(lists, "partial")
            val cache = ensureDirectory(apt, "cache")
            ensureDirectory(ensureDirectory(cache, "archives"), "partial")
            val binds = mapOf(lists.toString() to "/var/lib/apt/lists", cache.toString() to "/var/cache/apt")

            val update = guest.run(context, listOf("/usr/bin/apt-get", "-q") + APT_STATE_OPTIONS + listOf("update", "--error-on=any"), binds, UPDATE_TIMEOUT_MILLIS)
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
                binds, INSTALL_TIMEOUT_MILLIS,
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
                PackagePlan(workspaceId, projectId, environment.spec.version, digest, requested, resolved.packages)
            } catch (_: IllegalArgumentException) {
                return failure("The resolved plan is not valid. No plan was saved.")
            }
            write(directory.resolve(PLAN_FILE), plan.toJson())
            return ToolOutcome(summary(plan, resolved.alreadyInstalled), target = plan.digest, succeeded = true)
        }

        private fun summary(plan: PackagePlan, already: List<String>) = buildString {
            append("Package plan ").append(plan.digest).append('\n')
            append("Environment: ").append(environmentText()).append('\n')
            append("Project: ").append(plan.projectId).append('\n')
            append("Source: ").append(plan.source).append('\n')
            append("Requested:\n").append(requestedLines(plan)).append('\n')
            append("Dependencies:\n").append(dependencyLines(plan)).append('\n')
            if (already.isNotEmpty()) append("Already installed: ").append(already.joinToString(", ")).append('\n')
            append("Download size: ").append(plan.downloadBytes).append(" bytes\n")
            append("Nothing was downloaded or installed. To ask the owner to approve this exact plan, call shell_package_approve ")
                .append("with plan \"").append(plan.digest).append("\".")
        }

        private fun tail(output: String) = redact(output).trim().takeLast(1_200)
    }

    private inner class ApproveTool(private val workspaceId: String, private val projectId: String) : Tool {
        override val name = "shell_package_approve"
        override val requiresWorkspace = true
        override val description =
            "Ask the owner to approve a saved package plan by its digest. Records the approval for this project only; " +
                "installation is not available yet and nothing is downloaded."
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
                ?: return UiText("package_approve", mapOf("plan" to JsonPrimitive(digestArg(args).orEmpty())))
            return UiText(
                "package_approve", mapOf(
                    "plan" to JsonPrimitive(plan.digest),
                    "packages" to JsonPrimitive(requestedLines(plan)),
                    "dependencies" to JsonPrimitive(dependencyLines(plan)),
                    "source" to JsonPrimitive(plan.source),
                    "environment" to JsonPrimitive("${plan.environmentVersion} (sha256 ${plan.environmentSha256})"),
                    "project" to JsonPrimitive(plan.projectId),
                    "sizeBytes" to JsonPrimitive(plan.downloadBytes),
                ),
            )
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome = lock(workspaceId).withLock {
            withContext(Dispatchers.IO) {
                val plan = currentPlan(args) ?: return@withContext failure("The plan is missing or no longer valid. Request a new plan.")
                try {
                    val directory = workspaces.directory(workspaceId)
                    write(directory.resolve(APPROVAL_FILE), buildJsonObject {
                        put("format", 1)
                        put("planDigest", plan.digest)
                        put("environmentSha256", plan.environmentSha256)
                        put("projectId", plan.projectId)
                        put("workspaceId", plan.workspaceId)
                    }.toString())
                } catch (_: IOException) {
                    return@withContext failure("Could not record the approval.")
                }
                ToolOutcome(
                    "Approval recorded for plan ${plan.digest} in project ${plan.projectId}. " +
                        "Package installation is not available yet; nothing was downloaded or installed.",
                    target = plan.digest, succeeded = true,
                )
            }
        }

        private fun digestArg(args: JsonObject): String? {
            if (args.size != 1) return null
            val value = args["plan"] as? JsonPrimitive ?: return null
            return value.content.takeIf { value.isString && PlannedPackage.SHA256.matches(it) }
        }

        /** The stored plan when it is exactly the approved digest, this task's project and workspace, and the installed environment. */
        private fun currentPlan(args: JsonObject): PackagePlan? {
            val digest = digestArg(args) ?: return null
            val plan = loadPlan(workspaceId) ?: return null
            if (plan.digest != digest || plan.projectId != projectId || plan.workspaceId != workspaceId) return null
            if (plan.environmentSha256 != environment.installedDigest()) return null
            return plan
        }
    }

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
        const val APPROVAL_FILE = "approval.json"
        private const val PLAN_FILE_LIMIT = 1L shl 20
        private const val UPDATE_TIMEOUT_MILLIS = 10 * 60_000L
        private const val INSTALL_TIMEOUT_MILLIS = 5 * 60_000L

        /** Keeps apt's auto-installed marks in the per-project cache bind, not in the shared rootfs. */
        val APT_STATE_OPTIONS = listOf("-o", "Dir::State::extended_states=/var/cache/apt/extended_states")

        val PACKAGE_NAME = Regex("[a-z0-9][a-z0-9+.\\-]{1,62}")
        const val SETUP_REQUIRED =
            "The Linux glibc package environment is not set up. Call shell_glibc_setup, then request the plan again. Nothing was contacted."

        /** The repositories the rootfs trusts (Signed-By the Debian archive keyring). Plans may only point here. */
        val SOURCES = listOf("http://deb.debian.org/debian", "http://deb.debian.org/debian-security")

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
