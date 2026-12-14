package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.TruncationHint
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * The shell cards' `workspace` value in a plain chat: the command works in this chat's own scratch workspace (AD-27). A project
 * chat's card carries `project` instead. Stored in events, so it never changes.
 */
const val CARD_CHAT_WORKSPACE = "chat"

/** The `shell_exec` approval card's key. Stored in events, so it never changes. */
const val SHELL_EXEC_CARD = "shell_exec"

/** Shared by shell_exec and shell_process_start: the supervisor gives the guest /dev/null as stdin and pipes for output. */
internal const val NO_TERMINAL_NOTE =
    "This tool provides no interactive terminal: stdin defaults to /dev/null (pipes and input redirections inside the " +
        "command still work) and output is captured, not sent to a TTY. Use the program's documented non-interactive, " +
        "headless or no-pager options when it would otherwise wait for input or show a menu. "

/**
 * Runs one program in the glibc guest whose root is [root] (the shared installed package environment or its staging copy),
 * with [binds] (host path to guest path, chosen by the caller: for `shell_exec` the task's workspace at /workspace, the skills'
 * working copy at /skills and the task's own /tmp; pip and npm bind their own folders), [cwd] as the working folder and
 * [environment] over the guest's base environment. Cancelling the caller stops the whole process tree.
 */
internal fun interface ShellGuest {
    suspend fun run(
        context: ToolContext,
        argv: List<String>,
        cwd: String,
        root: Path,
        binds: Map<String, String>,
        environment: Map<String, String>,
        timeoutMillis: Long,
    ): ProcessResult
}

/**
 * `/tmp` folders for shell commands: `<root>/<id>/`, in the cache and never inside the package environment, so a command cannot
 * fill the shared root with scratch files (AD-29). The id is a task's, for `shell_exec`, or a background process's own, under
 * a root of its own. A folder lives until its task's userland is released or its process has ended; leftovers are swept when
 * the runtime is created.
 */
internal class ShellTempFolders(private val root: Path) {
    /** The folder of [id], created on first use; every command of a task sees the same one. */
    fun prepare(id: String): Path {
        require(CodingWorkspace.isValidId(id)) { "Invalid task id" }
        return Files.createDirectories(root.resolve(id))
    }

    fun release(id: String) {
        require(CodingWorkspace.isValidId(id)) { "Invalid task id" }
        forceDeleteTree(root.resolve(id))
    }

    /** Deletes every folder, for example after the process died while a task held one. */
    fun sweep() = forceDeleteTree(root)
}

/** [element] as text when it is a string of at most [maxBytes] UTF-8 bytes without a NUL character; otherwise null. */
internal fun boundedText(element: JsonElement?, maxBytes: Int): String? {
    val primitive = element as? JsonPrimitive ?: return null
    if (!primitive.isString || primitive.content.length > maxBytes || '\u0000' in primitive.content) return null
    return primitive.content.takeIf { it.encodeToByteArray().size <= maxBytes }
}

/** [element] as an integer in [range] (a JSON number, never a string), or null. */
internal fun integerIn(element: JsonElement?, range: LongRange): Long? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.content.toLongOrNull()?.takeIf { it in range }
}

/** The `command` and optional `cwd` of a shell request; the folder is workspace-relative, or "." for the workspace itself. */
internal data class CommandAndFolder(val command: String, val cwd: String?)

/** The `command` and `cwd` arguments of a shell request, or null when their form is broken (the other keys are checked by the caller). */
internal fun commandAndFolder(args: JsonObject): CommandAndFolder? {
    val command = boundedText(args["command"], ShellExecTool.COMMAND_BYTES)?.takeIf { it.isNotEmpty() } ?: return null
    val cwd = args["cwd"]?.let { CodingWorkspace.relativePath(boundedText(it, ShellExecTool.CWD_LIMIT) ?: return null) }
    // A folder that can never be valid is a broken request: no card is shown for it. Existence is checked at run time.
    if (cwd != null && cwd != "." && CodingWorkspace.pathComponents(cwd) == null) return null
    return CommandAndFolder(command, cwd)
}

/** What a tool reports as the target of a command: its first [ShellExecTool.TARGET_LIMIT] characters. */
internal fun commandTarget(command: String): String = command.take(ShellExecTool.TARGET_LIMIT)

/** Which workspace a shell command can change: the project, or this chat's own scratch. */
internal fun MutableMap<String, JsonPrimitive>.putWorkspace(scope: WorkspaceScope) {
    when (scope) {
        is WorkspaceScope.Project -> put("project", JsonPrimitive(scope.projectId))
        is WorkspaceScope.ChatScratch -> put("workspace", JsonPrimitive(CARD_CHAT_WORKSPACE))
    }
}

/** The guest path of a command's working folder: `/workspace`, or the workspace-relative [cwd] below it. */
internal fun guestWorkingDirectory(cwd: String?): String =
    if (cwd == null || cwd == ".") WORKSPACE_GUEST else "$WORKSPACE_GUEST/$cwd"

/** The working folder must already exist as a real directory path inside the workspace; links are never followed. */
internal fun workingFolderProblem(directories: WorkspaceDirectories, scope: WorkspaceScope, cwd: String?): String? {
    val relative = cwd?.takeIf { it != "." } ?: return null
    var current = directories.files(scope)
    for (component in CodingWorkspace.pathComponents(relative).orEmpty()) {
        current = current.resolve(component)
        if (!Files.isDirectory(current, NOFOLLOW_LINKS)) return "The working folder does not exist in the workspace. Nothing was started."
    }
    return null
}

/**
 * `shell_exec`: one bash command line (`bash --noprofile --norc -c <command>`) in the packages that every chat and project
 * share (AD-28, AD-29), with this task's workspace at /workspace: the project's, or a plain chat's own scratch workspace
 * (AD-27). The command text is never parsed or filtered by the app: the control is the approval card, which shows it in full, or
 * the owner's own permission for the chat, the project or the schedule (AD-7, C8).
 */
internal class ShellExecTool(
    private val scope: WorkspaceScope,
    private val plans: PackagePlans,
    private val directories: WorkspaceDirectories,
    private val guest: ShellGuest,
    private val redact: (String) -> String,
    /** Rebuilds this task's skill working copy for `/skills`; null when no skill store is wired. */
    private val skillCopies: SkillWorkingCopies? = null,
    /** The task's `/tmp`; null leaves the root's own `/tmp` in place (only tests that do not look at it). */
    private val temp: ShellTempFolders? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : Tool {
    override val name = SHELL_EXEC_CARD
    override val workspaceNeed = WorkspaceNeed.ANY
    override val description =
        "Run a bash command line (pipes, &&, redirects, scripts) in the installed Linux packages, which all chats and projects " +
            "share (see shell_package_install), with this task's workspace (the project's, or this chat's own) at /workspace and " +
            "the installed skills' folders at /skills/<name> (a fresh copy for each call). Optional cwd is a folder inside the " +
            "workspace. The command waits for the end and returns the exit code and the output. Of a long " +
            "output you get the start and the end, and the path of a file with all of it (the middle of output over 1 MiB is cut). " +
            "/tmp is private to this task and may be emptied between calls: keep files you need in /workspace. Scripts and servers you start must listen on 127.0.0.1. " +
            NO_TERMINAL_NOTE + "The owner approves each call on a card, unless the owner already allowed commands here."
    override val inputSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("command", buildJsonObject {
                put("type", "string")
                put("minLength", 1)
                put("maxLength", COMMAND_BYTES)
            })
            put("cwd", buildJsonObject {
                put("type", "string")
                put("maxLength", CWD_LIMIT)
            })
            put("timeoutSeconds", buildJsonObject {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", MAX_TIMEOUT_SECONDS)
            })
        })
        put("additionalProperties", false)
        put("required", JsonArray(listOf(JsonPrimitive("command"))))
    }

    private class Request(val command: String, val cwd: String?, val timeoutSeconds: Int)

    /** Null for a request whose form is broken: wrong types, unknown keys, an empty or oversized text or a NUL character. */
    private fun parse(args: JsonObject): Request? {
        if (!KEYS.containsAll(args.keys)) return null
        val (command, cwd) = commandAndFolder(args) ?: return null
        val timeout = if (args["timeoutSeconds"] == null) {
            DEFAULT_TIMEOUT_SECONDS
        } else {
            integerIn(args["timeoutSeconds"], 1L..MAX_TIMEOUT_SECONDS)?.toInt() ?: return null
        }
        return Request(command, cwd, timeout)
    }

    override fun assess(args: JsonObject) = if (parse(args) == null) RiskAssessment.DENIED else RiskAssessment.DESTRUCTIVE

    override fun describe(args: JsonObject): UiText {
        val request = parse(args)
        return UiText(SHELL_EXEC_CARD, buildMap {
            put("command", JsonPrimitive(request?.command.orEmpty()))
            if (request != null) {
                put("directory", JsonPrimitive(guestWorkingDirectory(request.cwd)))
                put("timeout", JsonPrimitive(request.timeoutSeconds.toString()))
            }
            putWorkspace(scope)
        })
    }

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        val request = parse(args) ?: return failure("Invalid command request.")
        return try {
            plans.withShellRoot { shell ->
                when (shell) {
                    ShellRoot.SetupRequired -> failure(SETUP_REQUIRED, request)
                    ShellRoot.Damaged -> failure(DAMAGED, request)
                    is ShellRoot.Ready -> withContext(io) { run(request, shell.root, context) }
                }
            }
        } catch (_: IOException) {
            // The environment could not be created from the base rootfs, or the run could not be prepared; nothing started,
            // and the lock is already released. A failure after the start is RESULT_LOST, handled in run.
            failure(NOT_RUN, request)
        }
    }

    private fun failure(message: String, request: Request? = null) =
        ToolOutcome(message, target = request?.let { commandTarget(it.command) }, succeeded = false)

    private suspend fun run(request: Request, root: Path, context: ToolContext): ToolOutcome {
        workingFolderProblem(directories, scope, request.cwd)?.let { return failure(it, request) }
        // HOME is in the workspace, which the guest can write, and must exist before bash starts.
        directories.home(scope)
        // The skill folders are copied fresh for every call (AD-21); package plans, installs and removals never get /skills.
        val binds = buildMap {
            put(directories.files(scope).toString(), WORKSPACE_GUEST)
            skillCopies?.let { put(it.prepare(context.taskId).toString(), SKILLS_GUEST) }
            temp?.let { put(it.prepare(context.taskId).toString(), TMP_GUEST) }
        }
        val environment = guestEnvironment(root)
        // From here the command may have run: a failure reading its result must not say that nothing was run.
        val result = try {
            guest.run(context, ARGV_PREFIX + request.command, guestWorkingDirectory(request.cwd), root, binds, environment, request.timeoutSeconds * 1_000L)
        } catch (_: IOException) {
            return failure(RESULT_LOST, request)
        }
        return map(request, result)
    }

    private fun map(request: Request, result: ProcessResult): ToolOutcome = when (result) {
        ProcessResult.Deadline -> failure(
            "The command exceeded its time limit of ${request.timeoutSeconds} seconds and was stopped with all its child processes.",
            request,
        )
        // The exit status is in the text itself: the model reads only the output.
        is ProcessResult.Exited -> {
            val output = redact(result.output)
            // bash returns 127 for a command it cannot find and 126 for one it cannot execute. A command can return these itself, so "may".
            val note = if (result.code == 126 || result.code == 127) {
                "[exit ${result.code}: the command may not exist or may not be executable in the installed packages. " +
                    "Install it with shell_package_plan and shell_package_install.]"
            } else {
                null
            }
            val body = "[exit code ${result.code}]\n" + output
            ToolOutcome(
                if (note == null) body else if (output.isEmpty()) "$body$note" else "$body\n$note",
                target = commandTarget(request.command),
                exitCode = result.code,
                truncationHint = TruncationHint.TEXT,
                succeeded = result.code == 0,
            )
        }
    }

    companion object {
        const val COMMAND_BYTES = 16 * 1024
        const val MAX_TIMEOUT_SECONDS = 900
        const val DEFAULT_TIMEOUT_SECONDS = 120
        internal const val CWD_LIMIT = 1024
        internal const val TARGET_LIMIT = 200
        const val SKILLS_GUEST = "/skills"
        const val TMP_GUEST = "/tmp"
        const val HOME_GUEST = "$WORKSPACE_GUEST/${WorkspaceDirectories.PREFIX_ROOT}/${WorkspaceDirectories.HOME_DIRECTORY}"

        /** bash without the profile and rc files, so what the app sets in the environment is not overwritten (AD-29). */
        internal val ARGV_PREFIX = listOf("/bin/bash", "--noprofile", "--norc", "-c")

        /**
         * What every run sees over the guest's base environment (AD-28): the workspace's pip and npm prefixes first, then the
         * shared environment's `/usr/local`, in PATH, PYTHONPATH and NODE_PATH, so a package in both places is taken from the
         * workspace. Node's `import` finds the same NODE_PATH folders through [ESM_NODE_OPTIONS]. A bare `pip install` or
         * `npm install -g` from a run goes to the workspace prefix. `PIP_BREAK_SYSTEM_PACKAGES` is never set.
         */
        fun runEnvironment(root: Path): Map<String, String> = mapOf(
            "PATH" to listOf(
                "$PIP_PREFIX_GUEST/bin", "$NPM_PREFIX_GUEST/node_modules/.bin", "$NPM_PREFIX_GUEST/bin",
                GlibcGuest.ENVIRONMENT.getValue("PATH"),
            ).joinToString(":"),
            "PYTHONPATH" to (listOf(PIP_PREFIX_GUEST) + globalPipGuestSites(root)).joinToString(":"),
            "NODE_PATH" to listOf(
                "$NPM_PREFIX_GUEST/node_modules", "$NPM_PREFIX_GUEST/lib/node_modules", "$GLOBAL_NPM_GUEST/node_modules",
            ).joinToString(":"),
            "NODE_OPTIONS" to ESM_NODE_OPTIONS,
            "PIP_TARGET" to PIP_PREFIX_GUEST,
            "NPM_CONFIG_PREFIX" to NPM_PREFIX_GUEST,
        )

        /** [runEnvironment] with HOME in the workspace, as every shell command and background process sees it. */
        fun guestEnvironment(root: Path): Map<String, String> = runEnvironment(root) + ("HOME" to HOME_GUEST)

        /** Head and tail of the output a run returns: 1 MiB in all (AD-29). What of it reaches the model is decided later (AD-31). */
        val OUTPUT_LIMIT = OutputLimit(512 * 1024, 512 * 1024)

        const val SETUP_REQUIRED =
            "The Debian base Linux runtime is not set up. Call shell_runtime_setup, then run the command again. Nothing was run."
        const val DAMAGED = "The package environment is damaged or incomplete. Nothing was run."
        const val NOT_RUN = "Could not prepare the command run. Nothing was run."
        const val RESULT_LOST =
            "The command may have run, but its result could not be read. Check the workspace before running it again."

        private val KEYS = setOf("command", "cwd", "timeoutSeconds")
    }
}
