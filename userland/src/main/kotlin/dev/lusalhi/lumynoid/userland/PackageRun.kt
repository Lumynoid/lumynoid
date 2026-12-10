package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
 * The run card's `workspace` value in a plain chat: the program works in this chat's own scratch workspace (AD-27). A project
 * chat's card carries `project` instead. Stored in events, so it never changes.
 */
const val RUN_CARD_CHAT_WORKSPACE = "chat"

/**
 * Runs one program in the glibc guest whose root is [root] (the shared installed package environment or its staging copy),
 * with [binds] (host path to guest path: the task's workspace at /workspace and, when skills are installed, their working copy
 * at /skills), [cwd] as the working folder and [environment] over the guest's base environment. Cancelling the caller stops the
 * whole process tree.
 */
internal fun interface PackageRunGuest {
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
 * `shell_package_run`: one program from the installed packages that every chat and project shares (AD-28), with this task's
 * workspace at /workspace: the project's, or a plain chat's own scratch workspace (AD-27). The model supplies a program, separate arguments, optional stdin, a working folder and a time limit;
 * none of it is ever parsed as a shell command line by the app. Every call needs its own approval card that shows all of it.
 */
internal class PackageRunTool(
    private val scope: WorkspaceScope,
    private val plans: PackagePlans,
    private val directories: WorkspaceDirectories,
    private val guest: PackageRunGuest,
    private val redact: (String) -> String,
    /** Rebuilds this task's skill working copy for `/skills`; null when no skill store is wired. */
    private val skills: SkillWorkingCopies? = null,
) : Tool {
    override val name = "shell_package_run"
    override val workspaceNeed = WorkspaceNeed.ANY
    override val description =
        "Run one program from the installed Linux packages, which all chats and projects share (see shell_package_install), with " +
            "this task's workspace (the project's, or this chat's own) at /workspace and the installed skills' folders at /skills/<name> (a fresh copy for each run). Give the program as a name or path, each argument as a separate array item, optional stdin text and an " +
            "optional working folder inside the workspace. Text is never parsed as a shell command line, and inline shell " +
            "commands (sh -c) are refused: write a script file to the workspace and run it instead. Every call needs the owner's " +
            "approval. Returns the output (the middle of long output is cut) and the exit code."
    override val inputSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("program", buildJsonObject {
                put("type", "string")
                put("pattern", "^[A-Za-z0-9._+/-]{1,$PROGRAM_LIMIT}$")
            })
            put("args", buildJsonObject {
                put("type", "array")
                put("maxItems", MAX_ARGS)
                put("items", buildJsonObject {
                    put("type", "string")
                    put("maxLength", ARG_BYTES)
                })
            })
            put("stdin", buildJsonObject {
                put("type", "string")
                put("maxLength", STDIN_BYTES)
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
        put("required", JsonArray(listOf(JsonPrimitive("program"))))
    }

    private class Request(
        val program: String,
        val args: List<String>,
        val stdin: String,
        val cwd: String?,
        val timeoutSeconds: Int,
    )

    /** Null for a request whose form is broken: wrong types, unknown keys or a size over its limit. Values are checked later. */
    private fun parse(args: JsonObject): Request? {
        if (!KEYS.containsAll(args.keys)) return null
        val program = text(args["program"], PROGRAM_LIMIT) ?: return null
        val argList = when (val element = args["args"]) {
            null -> emptyList()
            is JsonArray -> {
                if (element.size > MAX_ARGS) return null
                element.map { text(it, ARG_BYTES) ?: return null }
            }
            else -> return null
        }
        val stdin = if (args["stdin"] == null) "" else text(args["stdin"], STDIN_BYTES) ?: return null
        val cwd = if (args["cwd"] == null) null else text(args["cwd"], CWD_LIMIT) ?: return null
        val timeout = when (val element = args["timeoutSeconds"]) {
            null -> DEFAULT_TIMEOUT_SECONDS
            is JsonPrimitive -> if (element.isString) return null else element.content.toIntOrNull() ?: return null
            else -> return null
        }
        if (timeout !in 1..MAX_TIMEOUT_SECONDS) return null
        return Request(program, argList, stdin, cwd, timeout)
    }

    private fun text(element: JsonElement?, maxBytes: Int): String? {
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString || primitive.content.length > maxBytes) return null
        return primitive.content.takeIf { it.encodeToByteArray().size <= maxBytes }
    }

    /** The reason a well-formed request is refused, or null. Pure: nothing is started or touched. */
    private fun refusal(request: Request): String? {
        val strings = request.args + request.program + request.stdin + request.cwd.orEmpty()
        if (strings.any { '\u0000' in it }) return "The program, its arguments, stdin and folder cannot contain NUL characters."
        if (!PROGRAM.matches(request.program) || request.program.startsWith("-")) {
            return "The program must be a name or path of letters, digits and . _ + - / that does not start with '-'."
        }
        if (inlineShell(request.program, request.args)) {
            return "Running a shell with inline commands or from stdin is not allowed. Write a script file to the workspace and " +
                "run it as the first argument."
        }
        val cwd = request.cwd
        if (cwd != null && cwd != "." && CodingWorkspace.pathComponents(cwd) == null) {
            return "The working folder must be a relative path inside the workspace without '..'. Omit it for the workspace root."
        }
        return null
    }

    private fun guestDirectory(request: Request): String =
        if (request.cwd == null || request.cwd == ".") WORKSPACE_GUEST else "$WORKSPACE_GUEST/${request.cwd}"

    override fun assess(args: JsonObject) = if (parse(args) == null) RiskAssessment.DENIED else RiskAssessment.DESTRUCTIVE

    override fun describe(args: JsonObject): UiText {
        val request = parse(args)
        return UiText("package_run", buildMap {
            put("program", JsonPrimitive(request?.program.orEmpty()))
            if (request != null) {
                put("arguments", JsonPrimitive(JsonArray(request.args.map(::JsonPrimitive)).toString()))
                if (request.stdin.isNotEmpty()) put("stdin", JsonPrimitive(request.stdin))
                put("directory", JsonPrimitive(guestDirectory(request)))
                put("timeout", JsonPrimitive(request.timeoutSeconds.toString()))
            }
            // Which workspace the program can change: the project, or this chat's own scratch.
            when (scope) {
                is WorkspaceScope.Project -> put("project", JsonPrimitive(scope.projectId))
                is WorkspaceScope.ChatScratch -> put("workspace", JsonPrimitive(RUN_CARD_CHAT_WORKSPACE))
            }
        })
    }

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        val request = parse(args) ?: return failure("Invalid package run request.")
        refusal(request)?.let { return failure(it) }
        return plans.withInstalledRoot { root ->
            if (root == null) return@withInstalledRoot failure(NO_ROOT)
            withContext(Dispatchers.IO) {
                try {
                    run(request, root, context)
                } catch (_: IOException) {
                    failure("Could not prepare the program run. Nothing was started.")
                }
            }
        }
    }

    private fun failure(message: String, request: Request? = null) =
        ToolOutcome(message, target = request?.program, succeeded = false)

    private suspend fun run(request: Request, root: Path, context: ToolContext): ToolOutcome {
        directoryProblem(request)?.let { return failure(it) }
        val tmp = root.resolve("tmp")
        if (!Files.isDirectory(tmp, NOFOLLOW_LINKS)) return failure("The package environment has no /tmp. Nothing was started.")
        var stdinFile: Path? = null
        try {
            val argv = if (request.stdin.isEmpty()) {
                listOf(request.program) + request.args
            } else {
                // A fixed app-owned wrapper redirects a file written by the app into the program; the model's text is only data.
                val file = Files.createTempFile(tmp, STDIN_PREFIX, "")
                stdinFile = file
                Files.write(file, request.stdin.encodeToByteArray())
                listOf("/bin/sh", "-c", STDIN_WRAPPER, "/tmp/${file.fileName}", request.program) + request.args
            }
            // The skill folders are copied fresh for every run (AD-21); package plans, installs and removals never get /skills.
            val binds = buildMap {
                put(directories.files(scope).toString(), WORKSPACE_GUEST)
                skills?.let { put(it.prepare(context.taskId).toString(), SKILLS_GUEST) }
            }
            val result = guest.run(context, argv, guestDirectory(request), root, binds, runEnvironment(root), request.timeoutSeconds * 1_000L)
            return map(request, result)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { stdinFile?.let { runCatching { Files.deleteIfExists(it) } } }
        }
    }

    /** The working folder must already exist as a real directory path inside the workspace; links are never followed. */
    private fun directoryProblem(request: Request): String? {
        val cwd = request.cwd?.takeIf { it != "." } ?: return null
        var current = directories.files(scope)
        for (component in CodingWorkspace.pathComponents(cwd).orEmpty()) {
            current = current.resolve(component)
            if (!Files.isDirectory(current, NOFOLLOW_LINKS)) return "The working folder does not exist in the workspace. Nothing was started."
        }
        return null
    }

    private fun map(request: Request, result: ProcessResult): ToolOutcome = when (result) {
        ProcessResult.Deadline -> failure(
            "The program exceeded its time limit of ${request.timeoutSeconds} seconds and was stopped with all its child processes.",
            request,
        )
        is ProcessResult.Exited -> {
            val output = redact(result.output)
            // A program run directly that PRoot cannot find or start exits with 1 and "proot error: '<name>' not found" (or "is not
            // executable"); behind the stdin wrapper the shell returns 127 or 126. A program can return these itself, so "may".
            val note = if (result.code != 0 && (result.code == 126 || result.code == 127 || LAUNCH_FAILURE.containsMatchIn(output))) {
                "[exit ${result.code}: the program may not exist or may not be executable in the installed packages. " +
                    "Install it with shell_package_plan and shell_package_install.]"
            } else {
                null
            }
            // The exit status is in the text itself: the model reads only the output.
            val body = "[exit code ${result.code}]\n" + output
            ToolOutcome(
                if (note == null) body else if (output.isEmpty()) "$body$note" else "$body\n$note",
                target = request.program,
                exitCode = result.code,
                succeeded = result.code == 0,
            )
        }
    }

    companion object {
        const val MAX_ARGS = 64
        const val ARG_BYTES = 4 * 1024
        const val STDIN_BYTES = 8 * 1024
        const val MAX_TIMEOUT_SECONDS = 900
        const val DEFAULT_TIMEOUT_SECONDS = 120
        private const val PROGRAM_LIMIT = 255
        private const val CWD_LIMIT = 1024
        const val SKILLS_GUEST = "/skills"
        private const val STDIN_PREFIX = ".lumynoid-stdin-"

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

        /** `$0` is the stdin file and `$@` the program and its arguments, passed on without interpolation. */
        const val STDIN_WRAPPER = "exec \"\$@\" < \"\$0\""

        /** Head and tail of the output a run returns. */
        val OUTPUT_LIMIT = OutputLimit(32 * 1024, 16 * 1024)

        const val NO_ROOT =
            "No packages are installed yet. Use shell_package_plan and shell_package_install first. Nothing was started."

        /** PRoot's own messages when it cannot find or start the first program (`which` in path.c, `launch_process`). */
        private val LAUNCH_FAILURE = Regex("error: '[^']*' (?:not found \\(root = |is not executable|is not a regular file)|fatal error: see `")

        private val KEYS = setOf("program", "args", "stdin", "cwd", "timeoutSeconds")
        private val PROGRAM = Regex("[A-Za-z0-9._+/-]{1,$PROGRAM_LIMIT}")
        private val SHELLS = setOf("sh", "bash", "dash", "ash", "zsh", "ksh", "mksh", "csh", "tcsh", "fish", "rbash")

        /**
         * True when [program] is a shell that would take commands from an option (`-c`), from stdin (`-s`, no script) or from
         * standard input without a script file. The first argument that is not an option is the script file.
         *
         * This steers the model to script files; it is not a boundary and not complete. Other forms get through (`env sh -c`,
         * `python3 -c`, `bash --rcfile file` with stdin). The control is the owner's card, which shows each call in full. Do
         * not add bypasses here one by one.
         */
        fun inlineShell(program: String, args: List<String>): Boolean {
            if (program.substringAfterLast('/') !in SHELLS) return false
            var index = 0
            while (index < args.size) {
                val arg = args[index]
                if (arg == "--") {
                    index++
                    break
                }
                if (arg == "-" || arg == "+") return true
                if (arg.isEmpty() || (arg[0] != '-' && arg[0] != '+')) break
                index++
                if (arg.startsWith("--")) continue
                val flags = arg.drop(1)
                if (flags.any { it == 'c' || it == 's' }) return true
                // `-o name` and `-O name` take the next argument as their value.
                if (flags.last() == 'o' || flags.last() == 'O') index++
            }
            return index >= args.size
        }
    }
}
