package dev.lusalhi.lumynoid.userland

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.ToolTask
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.ToolProvider
import dev.lusalhi.lumynoid.core.ToolSessionRelease
import dev.lusalhi.lumynoid.core.UiText
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths

enum class RuntimeOperation(internal val wireName: String, internal val argv: List<String>, internal val cwd: String) {
    VERSIONS("versions", listOf("/bin/sh", "-c", "${NodeRuntime.NODE} --version && ${NodeRuntime.NODE} ${NodeRuntime.NPM_CLI} --version"), "/"),
    LIST_WORKSPACE("list_workspace", listOf("/bin/ls", "-1a", "/workspace"), "/workspace"),
}

internal class UserlandSetupRequired : IOException("Linux runtime setup is required. Call shell_runtime_setup, then retry.")

/**
 * App-owned operations for the Linux runtime. Commands and mounts are selected in code. Every guest runs on the shared Debian
 * glibc base rootfs ([glibc]); the built-in operations add the pinned Node tree ([node]) as an explicit bind.
 */
class UserlandRuntime internal constructor(
    private val nativeLibraries: Path,
    private val workspaceRoot: Path,
    private val scratchRoot: Path,
    private val glibc: GlibcEnvironment,
    private val node: NodeRuntime,
    private val processes: UserlandProcesses,
    private val assets: AssetManager,
) : ToolProvider, ToolSessionRelease {
    private val codingWorkspace = CodingWorkspace(workspaceRoot)
    private val codingRuntime = CodingRuntime(
        this, codingWorkspace, assets, installRoot(workspaceRoot), scratchRoot,
    )
    private val codingTools = CodingTools(codingWorkspace, codingRuntime)

    /** Package tools for project chats, all on the one shared package environment (AD-28). */
    private val packagePlans = PackagePlans(
        packageRoot(workspaceRoot), packageEnvironment(workspaceRoot), glibc,
        { context, argv, binds, root, timeoutMillis -> startGlibcGuest(context, argv, binds, root).await(timeoutMillis) },
        ::redactHostPaths,
        // The shared installed root with the task's workspace at /workspace; only a bounded part of the output is kept.
        { context, argv, cwd, root, timeoutMillis ->
            val workspace = codingWorkspace.directory(checkNotNull(context.workspaceId)).toString()
            startGlibcGuest(context, argv, mapOf(workspace to "/workspace"), root, cwd)
                .await(timeoutMillis, PackageRunTool.OUTPUT_LIMIT)
        },
        codingWorkspace,
    )

    override fun tools(task: ToolTask): List<Tool> =
        listOf(setupTool, probeTool) + codingTools.tools() +
            packagePlans.tools(task.context, interactive = task.request.origin !is Origin.Scheduled)

    override suspend fun release(context: ToolContext) = processes.release(context.taskId)

    internal suspend fun deleteWorkspace(id: String) = deleteWorkspace(workspaceRoot, id)

    suspend fun operate(operation: RuntimeOperation, context: ToolContext): ToolOutcome = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val session = try {
            val workspace = codingWorkspace.directory(checkNotNull(context.workspaceId)).toString()
            // Only the listing needs the project files; the version probe sees nothing but the base rootfs and Node.
            val binds = if (operation == RuntimeOperation.LIST_WORKSPACE) mapOf(workspace to "/workspace") else emptyMap()
            startBuiltInGuest(context, operation.argv, operation.cwd, binds, emptyMap())
        } catch (e: UserlandSetupRequired) {
            return@withContext ToolOutcome(e.message.orEmpty(), target = operation.wireName, succeeded = false)
        }
        when (val result = session.await(30_000)) {
            ProcessResult.Deadline -> ToolOutcome("Runtime operation exceeded its deadline.", target = operation.wireName, succeeded = false)
            is ProcessResult.Exited -> ToolOutcome(
                redactHostPaths(result.output), target = operation.wireName, exitCode = result.code, succeeded = result.code == 0,
            )
        }
    }

    /**
     * Built-in operation guest (Epic 2): the shared base rootfs, the pinned Node tree at [NodeRuntime.GUEST_ROOT] and the
     * listed binds only. HOME and TMPDIR point at an empty per-session folder, so neither node nor npm writes to the base
     * rootfs, which the shared package environment is copied from. Throws [UserlandSetupRequired] until the base rootfs and
     * Node are both installed.
     */
    internal fun startBuiltInGuest(
        context: ToolContext,
        argv: List<String>,
        cwd: String,
        binds: Map<String, String>,
        environment: Map<String, String>,
    ): UserlandProcesses.Session {
        val nodeRoot = node.locate() ?: throw UserlandSetupRequired()
        return launchGuest(
            context, argv, cwd, NodeRuntime.guestBinds(nodeRoot, binds), NodeRuntime.guestEnvironment(environment),
            GlibcGuest.PROOT_OPTIONS, privateHome = true,
        )
    }

    /**
     * Guest with the active workspace at /workspace plus extra PRoot options, binds and environment.
     * Spike 9.1 uses it for a distro rootfs whose package manager needs fake root and its own PATH.
     */
    internal fun startWorkspaceGuest(
        context: ToolContext,
        argv: List<String>,
        cwd: String,
        prootOptions: List<String>,
        binds: Map<String, String>,
        environment: Map<String, String>,
    ): UserlandProcesses.Session = launchGuest(
        context, argv, cwd,
        mapOf(codingWorkspace.directory(checkNotNull(context.workspaceId)).toString() to "/workspace") + binds,
        environment, prootOptions,
    )

    /**
     * Guest on the glibc (Debian) rootfs with only the listed binds; the project workspace is not mounted. [root] is the
     * shared package environment's copy of that rootfs (or its staging copy); null uses the base rootfs. [cwd] is a guest path.
     */
    internal fun startGlibcGuest(
        context: ToolContext,
        argv: List<String>,
        binds: Map<String, String>,
        root: Path? = null,
        cwd: String = "/",
    ): UserlandProcesses.Session = launchGuest(
        context, argv, cwd, binds + GlibcGuest.BINDS, GlibcGuest.ENVIRONMENT, GlibcGuest.PROOT_OPTIONS, root,
    )

    private fun launchGuest(
        context: ToolContext,
        argv: List<String>,
        cwd: String,
        binds: Map<String, String>,
        environment: Map<String, String>,
        prootOptions: List<String> = emptyList(),
        root: Path? = null,
        privateHome: Boolean = false,
    ): UserlandProcesses.Session {
        require(binds.keys.none { ':' in it }) { "Invalid guest bind path" }
        // An explicit root never falls back to the shared base rootfs.
        val installed = if (root != null) {
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw IOException("The package environment is missing")
            root
        } else {
            glibc.installer.locate()?.also { if (privateHome) NodeRuntime.prepareBindPoints(it) } ?: throw UserlandSetupRequired()
        }
        val scratch = Files.createTempDirectory(Files.createDirectories(scratchRoot), "proot-")
        try {
            // Deleted with the scratch folder when the guest exits.
            val home = if (privateHome) mapOf(Files.createDirectory(scratch.resolve("home")).toString() to NodeRuntime.GUEST_HOME) else emptyMap()
            return processes.start(
                context.taskId,
                listOf(
                    nativeLibraries.resolve("libproot.so").toString(),
                    "--kill-on-exit", "-r", installed.toString(),
                ) + prootOptions + (binds + home).flatMap { (host, guest) -> listOf("-b", "$host:$guest") } +
                    listOf("-b", "/dev/null:/dev/null", "-w", cwd) + argv,
                scratch,
                mapOf(
                    "PATH" to "/usr/bin:/bin",
                    "HOME" to "/tmp",
                    "LANG" to "C",
                    "NPM_CONFIG_USERCONFIG" to "/dev/null",
                    "NPM_CONFIG_GLOBALCONFIG" to "/etc/npmrc",
                    "PROOT_LOADER" to nativeLibraries.resolve("libproot_loader.so").toString(),
                    "PROOT_TMP_DIR" to scratch.toString(),
                ) + environment,
                afterExit = { deleteTree(scratch) },
            )
        } catch (e: Exception) {
            deleteTree(scratch)
            throw e
        }
    }

    /** Keep recorded guest output data-only: proot diagnostics may echo host mount paths. */
    internal fun redactHostPaths(text: String): String {
        return redactRoots(
            text,
            listOfNotNull(
                nativeLibraries, workspaceRoot, scratchRoot, glibc.installer.locate(), node.locate(),
                packageRoot(workspaceRoot), packageEnvironment(workspaceRoot),
            ),
        )
    }

    private val setupTool = object : Tool {
        override val name = "shell_runtime_setup"
        override val requiresWorkspace = true
        override val description = "Install the pinned Linux runtime (Debian base and Node) with user approval. Use only when setup is required."
        override val inputSchema = strictObjectSchema(JsonObject(emptyMap()))

        override fun assess(args: JsonObject) = if (args.isEmpty()) RiskAssessment.EGRESS else RiskAssessment.DENIED

        /** What the approval covers: the downloads still missing, or both when nothing is missing. */
        private fun pending(): List<Pair<RootfsInstaller, String>> {
            val parts = listOf(glibc.installer to glibc.releaseUrl, node.installer to node.sourceUrl)
            return parts.filter { (installer, _) -> installer.locate() == null }.ifEmpty { parts }
        }

        override fun describe(args: JsonObject) = pending().let { parts ->
            UiText(
                "runtime_setup", mapOf(
                    "version" to JsonPrimitive(parts.joinToString(", ") { (installer, _) -> installer.spec.version }),
                    "source" to JsonPrimitive(parts.joinToString("\n") { (_, url) -> url }),
                    "sizeBytes" to JsonPrimitive(parts.sumOf { (installer, _) -> installer.spec.size }),
                ),
            )
        }

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            require(args.isEmpty())
            val installed = listOf(glibc.installer, node.installer).map { installer ->
                installer.install(context.taskId)
                installer.spec.version
            }
            return ToolOutcome("Installed ${installed.joinToString(", ")}.", target = installed.first(), succeeded = true)
        }
    }

    private val probeTool = object : Tool {
        override val name = "shell_runtime_probe"
        override val requiresWorkspace = true
        override val description = "Report installed Node and npm versions or list files in the active workspace."
        override val inputSchema = strictObjectSchema(buildJsonObject {
            put("operation", buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(RuntimeOperation.entries.map { JsonPrimitive(it.wireName) }))
            })
        })

        override fun assess(args: JsonObject) =
            if (operation(args) == null) RiskAssessment.DENIED else RiskAssessment.READ_ONLY

        override fun describe(args: JsonObject) = UiText(
            "runtime_probe", mapOf("operation" to JsonPrimitive(operation(args)?.wireName.orEmpty())),
        )

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome =
            operate(requireNotNull(operation(args)) { "Unknown runtime operation" }, context)

        private fun operation(args: JsonObject): RuntimeOperation? {
            val value = args["operation"] as? JsonPrimitive ?: return null
            if (args.size != 1 || !value.isString) return null
            return RuntimeOperation.entries.firstOrNull { it.wireName == value.content }
        }
    }

    companion object {
        private val RELEASE_TAG = Regex("v[0-9]+\\.[0-9]+\\.[0-9]+(?:[-.][A-Za-z0-9.-]+)?")

        fun create(context: Context, http: HttpClient): UserlandRuntime? {
            if ("arm64-v8a" !in Build.SUPPORTED_64_BIT_ABIS) return null
            val nativeLibraries = Paths.get(context.applicationInfo.nativeLibraryDir)
            val supervisor = nativeLibraries.resolve("libuserland_supervisor.so")
            if (!Files.isExecutable(supervisor)) return null

            val releaseTag = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            check(RELEASE_TAG.matches(releaseTag)) { "Invalid runtime release tag" }
            val glibcSpec = RootfsSpec.load(context.assets, RootfsSpec.GLIBC_PROPERTIES)
            val glibcUrl = "https://github.com/lusalhi/lumynoid/releases/download/$releaseTag/${glibcSpec.asset}"
            val (nodeSpec, nodeUrl) = NodeRuntime.load(context.assets)
            val processes = UserlandProcesses(supervisor)
            val files = context.filesDir.toPath()
            // One installer per directory: each clears abandoned `.install-*` stages in the directory it owns.
            val glibcInstaller = RootfsInstaller(files.resolve("userland-glibc"), glibcSpec, ReleaseRootfsSource(http, glibcUrl), processes)
            val nodeInstaller = RootfsInstaller(
                files.resolve("userland-node"), nodeSpec, ReleaseRootfsSource(http, nodeUrl), processes,
                singleTopFolder = true, extractTimeoutMillis = 180_000,
            )
            return UserlandRuntime(
                nativeLibraries,
                workspaceRoot(context),
                context.cacheDir.toPath().resolve("userland"),
                GlibcEnvironment(glibcInstaller, glibcUrl),
                NodeRuntime(nodeInstaller, nodeUrl),
                processes,
                context.assets,
            )
        }

        internal fun workspaceRoot(context: Context): Path = context.filesDir.toPath().resolve("workspaces")

        private fun installRoot(workspaceRoot: Path): Path = workspaceRoot.resolveSibling("coding-installs")

        /** Per-workspace package plans, keyed by workspace ID like the other roots. Never holds a package root since 9.9. */
        private fun packageRoot(workspaceRoot: Path): Path = workspaceRoot.resolveSibling(LEGACY_PACKAGE_PLANS_DIRECTORY)

        /** The one package environment every project uses (AD-28). Deleting a project never touches it. */
        private fun packageEnvironment(workspaceRoot: Path): Path = workspaceRoot.resolveSibling("package-env")

        /** Deletes the retired pre-Debian rootfs folder left by an older version; a failure is retried at the next start. */
        suspend fun removeLegacyRootfs(context: Context) =
            withContext(Dispatchers.IO) { removeLegacyRootfs(context.filesDir.toPath()) }

        /**
         * Deletes the per-project package roots and apt state an older version kept under `package-plans/<id>/`; plans stay.
         * Nothing is moved into the shared environment. A failure is retried at the next start.
         */
        suspend fun removeLegacyPackageRoots(context: Context) =
            withContext(Dispatchers.IO) { removeLegacyPackageRoots(context.filesDir.toPath()) }

        /** Read-only upgrade probe. Null means the chat cannot safely be classified yet. */
        suspend fun legacyWorkspaceHasData(context: Context, id: String): Boolean? =
            withContext(Dispatchers.IO) { legacyWorkspaceHasData(workspaceRoot(context), id) }

        internal fun legacyWorkspaceHasData(workspaces: Path, id: String): Boolean? {
            if (!CodingWorkspace.isValidId(id)) return null
            return try {
                val files = legacyRootHasData(workspaces, id)
                val installs = legacyRootHasData(installRoot(workspaces), id, CodingRuntime.INSTALL_STAGE_PREFIX)
                files || installs
            } catch (_: IOException) {
                null
            }
        }

        /**
         * Removes one idle workspace, its bundled-package install and its package plan without starting the runtime. The shared
         * package environment is kept: other projects use it.
         */
        suspend fun deleteWorkspace(context: Context, id: String) = deleteWorkspace(workspaceRoot(context), id)

        internal suspend fun deleteWorkspace(workspaces: Path, id: String) = withContext(Dispatchers.IO) {
            deleteWorkspaceTree(workspaces, id)
            deleteWorkspaceTree(installRoot(workspaces), id)
            deleteWorkspaceTree(packageRoot(workspaces), id)
        }
    }
}

/** Replaces each root and its `toRealPath()` form (PRoot prints resolved paths such as /data/data/... for /data/user/0/...). */
internal fun redactRoots(text: String, roots: List<Path>): String {
    val forms = roots.flatMap { root ->
        listOfNotNull(root.toString(), runCatching { root.toRealPath().toString() }.getOrNull())
    }.distinct().sortedByDescending { it.length }
    var result = text
    for (form in forms) result = result.replace(form, "<host-path>")
    return result
}
