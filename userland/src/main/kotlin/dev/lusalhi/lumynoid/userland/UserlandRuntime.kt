package dev.lusalhi.lumynoid.userland

import android.app.Application
import android.content.Context
import android.os.Build
import dev.lusalhi.lumynoid.core.BackgroundProcessPort
import dev.lusalhi.lumynoid.core.AttachmentPort
import dev.lusalhi.lumynoid.core.ChatWorkspacePort
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.SkillFolderPort
import dev.lusalhi.lumynoid.core.SpillPort
import dev.lusalhi.lumynoid.core.ToolTask
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.ToolProvider
import dev.lusalhi.lumynoid.core.ToolSessionRelease
import dev.lusalhi.lumynoid.core.ProjectMemoryPort
import dev.lusalhi.lumynoid.core.WorkspaceScope
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths

enum class RuntimeOperation(internal val wireName: String, internal val argv: List<String>, internal val cwd: String) {
    LIST_WORKSPACE("list_workspace", listOf("/bin/ls", "-1a", "/workspace"), "/workspace"),
}

internal class UserlandSetupRequired : IOException("Linux runtime setup is required. Call shell_runtime_setup, then retry.")

/**
 * App-owned operations for the Linux runtime. Commands and mounts are selected in code. Every guest runs on the shared Debian
 * glibc base rootfs ([glibc]) or on the shared package environment copied from it; the app bundles no packages (AD-28).
 */
class UserlandRuntime internal constructor(
    private val nativeLibraries: Path,
    private val workspaceRoot: Path,
    private val scratchRoot: Path,
    private val glibc: GlibcEnvironment,
    private val processes: UserlandProcesses,
    /** The installed skills' immutable folders; null leaves /skills out of shell commands and background processes. */
    skills: SkillFolderPort? = null,
    /** Runs the output drain and exit watcher of every background process. */
    backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ToolProvider, ToolSessionRelease {
    private val directories = workspaceDirectories(workspaceRoot)
    private val codingTools = CodingTools(directories, io)
    private val skillCopies = skills?.let { SkillWorkingCopies(skillCopyRoot(scratchRoot), it, io) }
    private val shellTemp = ShellTempFolders(shellTempRoot(scratchRoot))

    // Background processes keep their own /skills and /tmp under roots of their own, keyed by process id and never by task, so
    // releasing a task cannot reach them (AD-29).
    private val processSkillCopies = skills?.let { SkillWorkingCopies(processSkillRoot(scratchRoot), it, io) }
    private val processTemp = ShellTempFolders(processTempRoot(scratchRoot))
    private val registry = BackgroundProcesses(processLogRoot(scratchRoot), backgroundScope, redact = ::redactHostPaths, io = io)

    /** The registry of background processes the agent started; the app's UI and service read and stop them here (AD-29). */
    val backgroundProcesses: BackgroundProcessPort get() = registry

    /** Package tools for project chats and plain chats, all on the one shared package environment (AD-28). */
    private val packagePlans = PackagePlans(
        directories, packageEnvironment(workspaceRoot), glibc,
        { context, argv, binds, root, timeoutMillis -> startGlibcGuest(context, argv, binds, root).await(timeoutMillis) },
        ::redactHostPaths,
        // A shell command, as the ordinary user: the shared installed root with the binds the shell tool chose (/workspace, HOME, /skills,
        // /tmp); only a bounded part of the output is kept.
        { context, argv, cwd, root, binds, environment, timeoutMillis ->
            startGlibcGuest(context, argv, binds, root, cwd, environment, ShellUser.PROOT_OPTIONS).await(timeoutMillis, ShellExecTool.OUTPUT_LIMIT)
        },
        // pip and npm change a staging copy of the root, so unlike a shell command they need fake root.
        languageGuest = { context, argv, cwd, root, binds, environment, timeoutMillis ->
            startGlibcGuest(context, argv, binds, root, cwd, environment).await(timeoutMillis, ShellExecTool.OUTPUT_LIMIT)
        },
        skillCopies = skillCopies,
        shellTemp = shellTemp,
        background = BackgroundProcessSupport(
            registry,
            { argv, cwd, root, binds, environment ->
                startDetachedGlibcGuest(argv, binds, root, cwd, environment)
            },
            processTemp,
            processSkillCopies,
        ),
        io = io,
    )

    override fun tools(task: ToolTask): List<Tool> =
        listOf(setupTool, probeTool) + codingTools.tools(noteProtection(task)) +
            packagePlans.tools(task.context, interactive = task.request.origin !is Origin.Scheduled)

    /** In a project the two note files are changed only by `memory_update`, or not at all in a scheduled run (AD-35). */
    private fun noteProtection(task: ToolTask): CodingTools.NoteProtection? {
        val scope = task.context.scope as? WorkspaceScope.Project ?: return null
        val agentMayUpdate = task.request.origin !is Origin.Scheduled && scope.projectId != null
        return CodingTools.NoteProtection(
            if (agentMayUpdate) {
                "MEMORY.md and PROGRESS.md are this project's notes, and the file tools cannot change them. " +
                    "Use memory_update to change one."
            } else {
                "MEMORY.md and PROGRESS.md are this project's notes, and they cannot be changed in this task."
            },
        )
    }

    override suspend fun release(context: ToolContext) {
        try {
            processes.release(context.taskId)
        } finally {
            // The processes that could write the copy or the /tmp folder are gone; nothing they changed survives the task (AD-14, AD-21).
            withContext(NonCancellable + io) {
                skillCopies?.let { copies -> runCatching { copies.release(context.taskId) } }
                runCatching { shellTemp.release(context.taskId) }
            }
        }
    }

    /**
     * Deletes skill working copies, shell `/tmp` folders and background process copies and logs a previous app process left
     * behind (its background processes died with it). Called when the runtime is created, before any task.
     */
    internal fun sweepScratch() {
        runCatching { skillCopies?.sweep() }
        runCatching { shellTemp.sweep() }
        runCatching { processSkillCopies?.sweep() }
        runCatching { processTemp.sweep() }
        runCatching { forceDeleteTree(processLogRoot(scratchRoot)) }
    }

    internal suspend fun deleteWorkspace(id: String) = deleteWorkspace(workspaceRoot, id, io)

    suspend fun operate(operation: RuntimeOperation, context: ToolContext): ToolOutcome = withContext(io) {
        currentCoroutineContext().ensureActive()
        val session = try {
            startGlibcGuest(context, operation.argv, mapOf(workspaceBind(context)), cwd = operation.cwd)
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

    /** The task's workspace (a project's, or a plain chat's scratch) on the host, and where the guest sees it. */
    private fun workspaceBind(context: ToolContext): Pair<String, String> =
        directories.files(checkNotNull(context.scope)).toString() to WORKSPACE_GUEST

    /**
     * Guest with the task's workspace (a project's, or a plain chat's scratch) at /workspace plus extra PRoot options, binds and environment.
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
        mapOf(workspaceBind(context)) + binds,
        environment, prootOptions,
    )

    /**
     * Guest on the glibc (Debian) rootfs with only the listed binds; the project workspace is not mounted. [root] is the
     * shared package environment's copy of that rootfs (or its staging copy); null uses the base rootfs, and throws
     * [UserlandSetupRequired] until it is installed. [cwd] is a guest path.
     */
    internal fun startGlibcGuest(
        context: ToolContext,
        argv: List<String>,
        binds: Map<String, String>,
        root: Path? = null,
        cwd: String = "/",
        /** Over [GlibcGuest.ENVIRONMENT]: [ShellUser.ENVIRONMENT] for a shell command, or what pip and npm calls need. */
        environment: Map<String, String> = emptyMap(),
        /** Fake root, or [ShellUser.PROOT_OPTIONS] for a shell command. */
        prootOptions: List<String> = GlibcGuest.PROOT_OPTIONS,
    ): UserlandProcesses.Session = launchGuest(
        context, argv, cwd, binds + GlibcGuest.BINDS, GlibcGuest.ENVIRONMENT + environment, prootOptions, root,
    )

    /**
     * Guest on the glibc rootfs for a background process: a shell command like those of [startGlibcGuest], run as [ShellUser], but
     * under a supervisor that no task owns, so it is never released with a task (AD-29).
     */
    internal fun startDetachedGlibcGuest(
        argv: List<String>,
        binds: Map<String, String>,
        root: Path,
        cwd: String,
        environment: Map<String, String>,
    ): DetachedProcess = launchProot(
        cwd, argv, binds + GlibcGuest.BINDS, GlibcGuest.ENVIRONMENT + environment, ShellUser.PROOT_OPTIONS, root,
    ) { command, directory, env, scratchCleanup ->
        processes.startDetached(command, directory, env, afterExit = scratchCleanup)
    }

    private fun launchGuest(
        context: ToolContext,
        argv: List<String>,
        cwd: String,
        binds: Map<String, String>,
        environment: Map<String, String>,
        prootOptions: List<String> = emptyList(),
        root: Path? = null,
    ): UserlandProcesses.Session = launchProot(cwd, argv, binds, environment, prootOptions, root) { command, directory, env, scratchCleanup ->
        processes.start(context.taskId, command, directory, env, afterExit = scratchCleanup)
    }

    /**
     * Builds the PRoot command line and its scratch folder and hands them to [start] with the cleanup of that folder. The
     * folder is deleted at once if [start] fails.
     */
    private fun <T> launchProot(
        cwd: String,
        argv: List<String>,
        binds: Map<String, String>,
        environment: Map<String, String>,
        prootOptions: List<String>,
        root: Path?,
        start: (command: List<String>, directory: Path, environment: Map<String, String>, scratchCleanup: () -> Unit) -> T,
    ): T {
        require(binds.keys.none { ':' in it }) { "Invalid guest bind path" }
        // An explicit root never falls back to the shared base rootfs.
        val installed = if (root != null) {
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw IOException("The package environment is missing")
            root
        } else {
            glibc.installer.locate() ?: throw UserlandSetupRequired()
        }
        val scratch = Files.createTempDirectory(Files.createDirectories(scratchRoot), "proot-")
        try {
            return start(
                listOf(
                    nativeLibraries.resolve("libproot.so").toString(),
                    "--kill-on-exit", "-r", installed.toString(),
                ) + prootOptions + binds.flatMap { (host, guest) -> listOf("-b", "$host:$guest") } +
                    listOf("-b", "/dev/null:/dev/null", "-w", cwd) + argv,
                scratch,
                mapOf(
                    "PATH" to "/usr/bin:/bin",
                    "HOME" to "/tmp",
                    "LANG" to "C",
                    "PROOT_LOADER" to nativeLibraries.resolve("libproot_loader.so").toString(),
                    "PROOT_TMP_DIR" to scratch.toString(),
                ) + environment,
                { deleteTree(scratch) },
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
                nativeLibraries, workspaceRoot, scratchRoot, glibc.installer.locate(),
                packageRoot(workspaceRoot), packageEnvironment(workspaceRoot), skillCopyRoot(scratchRoot),
                processSkillRoot(scratchRoot), processTempRoot(scratchRoot), processLogRoot(scratchRoot),
                chatWorkspaceRoot(workspaceRoot), shellHome(workspaceRoot),
            ),
        )
    }

    private val setupTool = object : Tool {
        override val name = "shell_runtime_setup"
        override val workspaceNeed = WorkspaceNeed.ANY
        override val description =
            "Install the pinned Debian base Linux runtime with user approval; Linux package plans and installs also need it. " +
                "Use only when a tool says setup is required."
        override val inputSchema = strictObjectSchema(JsonObject(emptyMap()))

        override fun assess(args: JsonObject) = if (args.isEmpty()) RiskAssessment.EGRESS else RiskAssessment.DENIED

        override fun describe(args: JsonObject) = UiText(
            "runtime_setup", mapOf(
                "version" to JsonPrimitive(glibc.spec.version),
                "source" to JsonPrimitive(glibc.releaseUrl),
                "sizeBytes" to JsonPrimitive(glibc.spec.size),
            ),
        )

        override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
            require(args.isEmpty())
            try {
                glibc.installer.install(context.taskId)
            } catch (e: IOException) {
                // A cancelled transfer can surface as a plain IOException; cancellation must still propagate.
                currentCoroutineContext().ensureActive()
                // Data only: the model sees the kind of failure, never a host path or an exception message.
                val what = when ((e as? RootfsInstallException)?.failure) {
                    RootfsFailure.DOWNLOAD -> "The runtime download did not complete."
                    RootfsFailure.VALIDATION -> "The downloaded runtime archive failed its size or checksum check."
                    else -> "The runtime could not be unpacked."
                }
                return ToolOutcome("$what Nothing was installed. Try again later.", succeeded = false)
            }
            return ToolOutcome("Installed ${glibc.spec.version}.", target = glibc.spec.version, succeeded = true)
        }
    }

    private val probeTool = object : Tool {
        override val name = "shell_runtime_probe"
        override val workspaceNeed = WorkspaceNeed.ANY
        override val description = "List the files in the active workspace."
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
        private const val CHAT_WORKSPACES_DIRECTORY = "chat-workspaces"
        private val RELEASE_TAG = Regex("v[0-9]+\\.[0-9]+\\.[0-9]+(?:[-.][A-Za-z0-9.-]+)?")

        fun create(
            context: Context,
            http: HttpClient,
            skills: SkillFolderPort? = null,
            io: CoroutineDispatcher = Dispatchers.IO,
        ): UserlandRuntime? {
            if ("arm64-v8a" !in Build.SUPPORTED_64_BIT_ABIS) return null
            val nativeLibraries = Paths.get(context.applicationInfo.nativeLibraryDir)
            val supervisor = nativeLibraries.resolve("libuserland_supervisor.so")
            if (!Files.isExecutable(supervisor)) return null

            val releaseTag = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            check(RELEASE_TAG.matches(releaseTag)) { "Invalid runtime release tag" }
            val glibcSpec = RootfsSpec.load(context.assets, RootfsSpec.GLIBC_PROPERTIES)
            val glibcUrl = "https://github.com/Lumynoid/lumynoid/releases/download/$releaseTag/${glibcSpec.asset}"
            val processes = UserlandProcesses(supervisor, io)
            val files = context.filesDir.toPath()
            // The installer clears abandoned `.install-*` stages in the directory it owns.
            val glibcInstaller = RootfsInstaller(files.resolve("userland-glibc"), glibcSpec, ReleaseRootfsSource(http, glibcUrl), processes, io = io)
            return UserlandRuntime(
                nativeLibraries,
                workspaceRoot(context),
                context.cacheDir.toPath().resolve("userland"),
                GlibcEnvironment(glibcInstaller, glibcUrl),
                processes,
                skills,
                io = io,
            ).also {
                // Only the main process runs tasks; another process must never delete a live task's copy.
                if (Application.getProcessName() == context.packageName) it.sweepScratch()
            }
        }

        /** `cache/userland/skills/<taskId>/`: per-task skill working copies, disposable like the rest of the cache. */
        private fun skillCopyRoot(scratchRoot: Path): Path = scratchRoot.resolve("skills")

        /** `cache/userland/tmp/<taskId>/`: each task's `/tmp` for shell commands, outside the package environment (AD-29). */
        private fun shellTempRoot(scratchRoot: Path): Path = scratchRoot.resolve("tmp")

        /** `cache/userland/process-skills/<processId>/`: a background process's own `/skills` copy, never keyed by task (AD-29). */
        private fun processSkillRoot(scratchRoot: Path): Path = scratchRoot.resolve("process-skills")

        /** `cache/userland/process-tmp/<processId>/`: a background process's own `/tmp`. */
        private fun processTempRoot(scratchRoot: Path): Path = scratchRoot.resolve("process-tmp")

        /** `cache/userland/process-logs/<processId>.log`: the capped output of each background process. */
        private fun processLogRoot(scratchRoot: Path): Path = scratchRoot.resolve("process-logs")

        internal fun workspaceRoot(context: Context): Path = context.filesDir.toPath().resolve("workspaces")

        /**
         * `files/chat-workspaces/<conversationId>/`: each plain chat's scratch tree (AD-27). Beside `workspaces/`, never inside it
         * (legacy adoption scans that root) nor inside `package-plans/`, and never in the cache.
         */
        private fun chatWorkspaceRoot(workspaceRoot: Path): Path = workspaceRoot.resolveSibling(CHAT_WORKSPACES_DIRECTORY)

        internal fun workspaceDirectories(workspaceRoot: Path) =
            WorkspaceDirectories(workspaceRoot, packageRoot(workspaceRoot), chatWorkspaceRoot(workspaceRoot))

        internal fun workspaceDirectories(context: Context) = workspaceDirectories(workspaceRoot(context))

        /**
         * The plain chats' scratch trees, for deleting a chat and the start sweep. Works without the runtime (any ABI, any
         * process) and never touches the shared package environment.
         */
        fun chatWorkspaces(context: Context, io: CoroutineDispatcher = Dispatchers.IO): ChatWorkspacePort =
            chatWorkspaces(workspaceRoot(context), io)

        internal fun chatWorkspaces(workspaceRoot: Path, io: CoroutineDispatcher = Dispatchers.IO): ChatWorkspacePort =
            ChatWorkspaces(chatWorkspaceRoot(workspaceRoot), io)

        /** Moves staged files into a task's workspace (AD-33). Works without the runtime (any ABI) and never touches packages. */
        fun attachments(context: Context, io: CoroutineDispatcher = Dispatchers.IO): AttachmentPort =
            attachments(workspaceRoot(context), io)

        internal fun attachments(workspaceRoot: Path, io: CoroutineDispatcher = Dispatchers.IO): AttachmentPort =
            Attachments(workspaceDirectories(workspaceRoot), io)

        /** Keeps large tool outputs in a task's workspace (AD-31). Works without the runtime (any ABI) and never touches packages. */
        fun spills(context: Context, io: CoroutineDispatcher = Dispatchers.IO): SpillPort = spills(workspaceRoot(context), io)

        internal fun spills(workspaceRoot: Path, io: CoroutineDispatcher = Dispatchers.IO): SpillPort =
            Spill(workspaceDirectories(workspaceRoot), io)

        /**
         * The notes of projects (AD-35). Works without the runtime (any ABI) and never touches packages. [workspaceOf] gives a
         * project's workspace ID, or null for a project that is missing or being deleted.
         */
        fun projectMemory(
            context: Context,
            workspaceOf: suspend (String) -> String?,
            io: CoroutineDispatcher = Dispatchers.IO,
        ): ProjectMemoryPort = projectMemory(workspaceRoot(context), workspaceOf, io)

        internal fun projectMemory(
            workspaceRoot: Path,
            workspaceOf: suspend (String) -> String?,
            io: CoroutineDispatcher = Dispatchers.IO,
        ): ProjectMemoryPort = ProjectMemoryFiles(workspaceDirectories(workspaceRoot), workspaceOf, io)

        /** Per-workspace package plans, keyed by workspace ID like the other roots. Never holds a package root since 9.9. */
        private fun packageRoot(workspaceRoot: Path): Path = workspaceRoot.resolveSibling(LEGACY_PACKAGE_PLANS_DIRECTORY)

        /** The one package environment every project uses (AD-28). Deleting a project never touches it. */
        private fun packageEnvironment(workspaceRoot: Path): Path = workspaceRoot.resolveSibling("package-env")

        /** The one HOME of shell commands and background processes in every project and chat ([ShellHome]); kept like the environment. */
        private fun shellHome(workspaceRoot: Path): Path = workspaceRoot.resolveSibling(ShellHome.DIRECTORY)

        /** Deletes the retired pre-Debian rootfs folder left by an older version; a failure is retried at the next start. */
        suspend fun removeLegacyRootfs(context: Context, io: CoroutineDispatcher = Dispatchers.IO) =
            withContext(io) { removeLegacyRootfs(context.filesDir.toPath()) }

        /**
         * Deletes the per-project package roots and apt state an older version kept under `package-plans/<id>/`; plans stay.
         * Nothing is moved into the shared environment. A failure is retried at the next start.
         */
        suspend fun removeLegacyPackageRoots(context: Context, io: CoroutineDispatcher = Dispatchers.IO) =
            withContext(io) { removeLegacyPackageRoots(context.filesDir.toPath()) }

        /**
         * Deletes the pinned Node download and the per-project npm installs an older version kept; workspaces stay. A failure
         * is retried at the next start.
         */
        suspend fun removeLegacyNodeAndInstalls(context: Context, io: CoroutineDispatcher = Dispatchers.IO) =
            withContext(io) { removeLegacyNodeAndInstalls(context.filesDir.toPath()) }

        /**
         * Deletes the isolated skill runtime's files an older version left (`files/skill-runtime`, `cache/skill-*.snapshot`);
         * installed skills stay. A failure is retried at the next start.
         */
        suspend fun removeLegacySkillRuntime(files: File, cache: File, io: CoroutineDispatcher = Dispatchers.IO) =
            withContext(io) { removeLegacySkillRuntime(files.toPath(), cache.toPath()) }

        /**
         * Read-only upgrade probe: only `workspaces/<id>` decides whether a legacy chat becomes a project. Null means the chat
         * cannot safely be classified yet.
         */
        suspend fun legacyWorkspaceHasData(context: Context, id: String, io: CoroutineDispatcher = Dispatchers.IO): Boolean? =
            withContext(io) { legacyWorkspaceHasData(workspaceRoot(context), id) }

        internal fun legacyWorkspaceHasData(workspaces: Path, id: String): Boolean? {
            if (!CodingWorkspace.isValidId(id)) return null
            return try {
                legacyRootHasData(workspaces, id)
            } catch (_: IOException) {
                null
            }
        }

        /**
         * Removes one idle workspace and its package plan without starting the runtime. The shared package environment is
         * kept: other projects use it.
         */
        suspend fun deleteWorkspace(context: Context, id: String, io: CoroutineDispatcher = Dispatchers.IO) =
            deleteWorkspace(workspaceRoot(context), id, io)

        internal suspend fun deleteWorkspace(workspaces: Path, id: String, io: CoroutineDispatcher = Dispatchers.IO) = withContext(io) {
            // Under the lock of every write the app makes into a workspace, so a note is written before the deletion or not at all (AD-35).
            WorkspaceWriteLock.mutex.withLock {
                deleteWorkspaceTree(workspaces, id)
                deleteWorkspaceTree(packageRoot(workspaces), id)
            }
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
