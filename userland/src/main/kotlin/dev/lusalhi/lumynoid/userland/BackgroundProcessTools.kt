package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.BackgroundProcess
import dev.lusalhi.lumynoid.core.ProcessStatus
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.StopReason
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.Path

/** The `shell_process_*` approval and activity cards' keys. Stored in events, so they never change. */
const val SHELL_PROCESS_START_CARD = "shell_process_start"
const val SHELL_PROCESS_LOGS_CARD = "shell_process_logs"
const val SHELL_PROCESS_LIST_CARD = "shell_process_list"
const val SHELL_PROCESS_STOP_CARD = "shell_process_stop"

/**
 * What the four background process tools need beyond the package environment: the registry, the way to start a guest, and
 * the per-process `/skills` and `/tmp` roots, which are separate from the per-task ones so releasing a task never reaches them.
 */
internal class BackgroundProcessSupport(
    val registry: BackgroundProcesses,
    val guest: BackgroundGuest,
    val temp: ShellTempFolders,
    /** Rebuilds a process's own skill working copy for `/skills`; null when no skill store is wired. */
    val skillCopies: SkillWorkingCopies? = null,
    /** How long a start waits for the process to exit or print before it answers. */
    val firstOutputWaitMillis: Long = FIRST_OUTPUT_WAIT_MILLIS,
    /** Output counts as complete for the answer once nothing new arrived for this long. */
    val quietMillis: Long = QUIET_MILLIS,
) {
    companion object {
        const val FIRST_OUTPUT_WAIT_MILLIS = 2_000L
        const val QUIET_MILLIS = 300L
    }
}

internal object BackgroundProcessTools {
    /** The four tools for [scope]; every one sees only the processes of the conversation of the task that calls it. */
    fun create(
        scope: WorkspaceScope,
        plans: PackagePlans,
        directories: WorkspaceDirectories,
        support: BackgroundProcessSupport,
        redact: (String) -> String,
    ): List<Tool> = listOf(
        ProcessStartTool(scope, plans, directories, support, redact),
        ProcessLogsTool(support.registry, redact),
        ProcessListTool(support.registry),
        ProcessStopTool(support.registry),
    )
}

private fun statusText(status: ProcessStatus): String = when (status) {
    ProcessStatus.Running -> "RUNNING"
    is ProcessStatus.Exited -> "EXITED(${status.code})"
    is ProcessStatus.Stopped -> "STOPPED(${status.reason})"
}

private fun strictSchema(properties: JsonObject, required: List<String> = emptyList()) = buildJsonObject {
    put("type", "object")
    put("properties", properties)
    put("additionalProperties", false)
    if (required.isNotEmpty()) put("required", JsonArray(required.map(::JsonPrimitive)))
}

/** [element] as an integer in [range] (a JSON number, never a string), or null. */
private fun integerIn(element: JsonElement?, range: LongRange): Long? {
    val primitive = element as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.content.toLongOrNull()?.takeIf { it in range }
}

private fun processFailure(message: String, target: String? = null) = ToolOutcome(message, target = target, succeeded = false)

/** The longest process id a request may carry. */
private const val ID_LIMIT = 128

/** One process id that this conversation does not own is "no such process": a process of another chat is never confirmed. */
private const val NO_SUCH_PROCESS = "No such background process in this chat."

/** `shell_process_start`: one bash command line that keeps running after the call and after the turn (AD-29). */
internal class ProcessStartTool(
    private val scope: WorkspaceScope,
    private val plans: PackagePlans,
    private val directories: WorkspaceDirectories,
    private val support: BackgroundProcessSupport,
    private val redact: (String) -> String,
) : Tool {
    override val name = SHELL_PROCESS_START_CARD
    override val workspaceNeed = WorkspaceNeed.ANY
    override val description =
        "Start a bash command line that keeps running in the background after this call and after this turn, such as a dev " +
            "server or a file watcher. It runs like shell_exec (the installed Linux packages, this task's workspace at /workspace, " +
            "the installed skills' folders at /skills/<name>), but with its own private /tmp. The command must stay in the " +
            "foreground: do not use &, nohup or daemonizing, because whatever is left when the main command exits is killed. " +
            "Servers must listen on 127.0.0.1. Optional port (1-65535) declares the port it listens on; nothing checks it, and " +
            "a port that another running process declared is refused. At most ${BackgroundProcesses.MAX_RUNNING} processes run " +
            "at once. The call returns the process id and the first output. Read more with shell_process_logs, list with " +
            "shell_process_list and end it with shell_process_stop. Every call needs the owner's approval."
    override val inputSchema = strictSchema(
        buildJsonObject {
            put("command", buildJsonObject {
                put("type", "string")
                put("minLength", 1)
                put("maxLength", ShellExecTool.COMMAND_BYTES)
            })
            put("cwd", buildJsonObject {
                put("type", "string")
                put("maxLength", ShellExecTool.CWD_LIMIT)
            })
            put("port", buildJsonObject {
                put("type", "integer")
                put("minimum", 1)
                put("maximum", MAX_PORT)
            })
        },
        listOf("command"),
    )

    private class Request(val command: String, val cwd: String?, val port: Int?)

    /** Null for a request whose form is broken: wrong types, unknown keys, an empty or oversized text, a NUL or a bad port. */
    private fun parse(args: JsonObject): Request? {
        if (!KEYS.containsAll(args.keys)) return null
        val command = boundedText(args["command"], ShellExecTool.COMMAND_BYTES)?.takeIf { it.isNotEmpty() } ?: return null
        val cwd = if (args["cwd"] == null) null else boundedText(args["cwd"], ShellExecTool.CWD_LIMIT) ?: return null
        if (cwd != null && cwd != "." && CodingWorkspace.pathComponents(cwd) == null) return null
        val port = if (args["port"] == null) null else integerIn(args["port"], 1L..MAX_PORT.toLong())?.toInt() ?: return null
        return Request(command, cwd, port)
    }

    override fun assess(args: JsonObject) = if (parse(args) == null) RiskAssessment.DENIED else RiskAssessment.DESTRUCTIVE

    override fun describe(args: JsonObject): UiText {
        val request = parse(args)
        return UiText(SHELL_PROCESS_START_CARD, buildMap {
            put("command", JsonPrimitive(request?.command.orEmpty()))
            if (request != null) {
                put("directory", JsonPrimitive(guestWorkingDirectory(request.cwd)))
                request.port?.let { put("port", JsonPrimitive(it.toString())) }
            }
            when (scope) {
                is WorkspaceScope.Project -> put("project", JsonPrimitive(scope.projectId))
                is WorkspaceScope.ChatScratch -> put("workspace", JsonPrimitive(RUN_CARD_CHAT_WORKSPACE))
            }
        })
    }

    private fun failure(message: String, request: Request? = null) =
        processFailure(message, request?.command?.take(ShellExecTool.TARGET_LIMIT))

    private sealed interface Launch {
        class Refused(val message: String) : Launch
        data object Started : Launch
    }

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        val request = parse(args) ?: return failure("Invalid command request.")
        workingFolderProblem(directories, scope, request.cwd)?.let { return failure(it, request) }
        val registry = support.registry
        val reservation = when (val reserved = registry.reserve(context.conversationId, request.port)) {
            is Reserved.Refused -> return failure(reserved.message, request)
            is Reserved.Ok -> reserved.reservation
        }
        val processId = reservation.processId
        var entry: BackgroundProcesses.Entry? = null
        var kept = false
        try {
            val binds = withContext(Dispatchers.IO) { prepareBinds(processId) }
            // The lock covers resolving the root and launching, nothing else: the wait for output happens after it.
            val launch = plans.withShellRoot { shell ->
                when (shell) {
                    ShellRoot.SetupRequired -> Launch.Refused(ShellExecTool.SETUP_REQUIRED)
                    ShellRoot.Damaged -> Launch.Refused(ShellExecTool.DAMAGED)
                    is ShellRoot.Ready -> withContext(Dispatchers.IO) {
                        // Assigned here, so a cancellation that arrives as this block returns still finds the process to kill.
                        entry = launch(request, reservation, shell.root, binds)
                        Launch.Started
                    }
                }
            }
            if (launch is Launch.Refused) return failure(launch.message, request)
            val started = checkNotNull(entry)
            awaitFirstOutput(started)
            val outcome = outcomeOf(started, request)
            kept = true
            return outcome
        } catch (_: IOException) {
            // The log, the copies or the process itself could not be prepared; nothing is left running (see finally).
            return failure(ShellExecTool.NOT_RUN + " No process was started.", request)
        } finally {
            if (!kept) {
                // Cancelled or failed before the answer: the process dies with the call and leaves no entry (AD-29).
                withContext(NonCancellable) {
                    val started = entry
                    if (started != null) {
                        support.registry.discard(started)
                    } else {
                        support.registry.release(reservation)
                        cleanupRoots(processId)
                    }
                }
            }
        }
    }

    /** The workspace, the process's own skill copy and its own `/tmp`: separate from every task's, deleted when the process ends. */
    private suspend fun prepareBinds(processId: String): Map<String, String> {
        // HOME is in the workspace, which the guest can write, and must exist before bash starts.
        directories.home(scope)
        return buildMap {
            put(directories.files(scope).toString(), WORKSPACE_GUEST)
            support.skillCopies?.let { put(it.prepare(processId).toString(), ShellExecTool.SKILLS_GUEST) }
            put(support.temp.prepare(processId).toString(), ShellExecTool.TMP_GUEST)
        }
    }

    private fun launch(request: Request, reservation: Reservation, root: Path, binds: Map<String, String>): BackgroundProcesses.Entry {
        val environment = ShellExecTool.runEnvironment(root) + ("HOME" to ShellExecTool.HOME_GUEST)
        val cwd = guestWorkingDirectory(request.cwd)
        return support.registry.launch(
            reservation, scope, request.command, cwd,
            cleanup = { cleanupRoots(reservation.processId) },
        ) {
            support.guest.start(ShellExecTool.ARGV_PREFIX + request.command, cwd, root, binds, environment) {}
        }
    }

    private fun cleanupRoots(processId: String) {
        runCatching { support.skillCopies?.release(processId) }
        runCatching { support.temp.release(processId) }
    }

    /** Waits until the process exits or prints and then goes quiet, at most [BackgroundProcessSupport.firstOutputWaitMillis]. */
    private suspend fun awaitFirstOutput(entry: BackgroundProcesses.Entry) {
        val deadline = System.nanoTime() + support.firstOutputWaitMillis * 1_000_000
        val quiet = support.quietMillis * 1_000_000
        var lastSize = -1L
        var lastChange = System.nanoTime()
        while (entry.status is ProcessStatus.Running) {
            val now = System.nanoTime()
            val size = entry.log.size
            if (size != lastSize) {
                lastSize = size
                lastChange = now
            }
            if (now >= deadline || (size > 0 && now - lastChange >= quiet)) return
            delay(POLL_MILLIS)
        }
    }

    private fun outcomeOf(entry: BackgroundProcesses.Entry, request: Request): ToolOutcome {
        val process = entry.snapshot()
        val chunk = entry.log.read(0, ProcessLog.READ_LIMIT)
        val text = redact(chunk.bytes.decodeToString())
        val status = process.status
        val header = buildString {
            append("[process ${process.processId} ${statusText(status)}]")
            if (status == ProcessStatus.Running) append(" Started in the background; it keeps running after this turn.")
            if (process.port != null) append(" Declared port ${process.port}.")
            append(" nextOffset=${chunk.next}")
        }
        return ToolOutcome(
            if (text.isEmpty()) header else "$header\n$text",
            target = request.command.take(ShellExecTool.TARGET_LIMIT),
            exitCode = (status as? ProcessStatus.Exited)?.code,
            succeeded = status == ProcessStatus.Running || status == ProcessStatus.Exited(0),
        )
    }

    private companion object {
        const val MAX_PORT = 65535
        const val POLL_MILLIS = 25L
        val KEYS = setOf("command", "cwd", "port")
    }
}

/** `shell_process_logs`: a window of a process's output. Offsets are absolute byte counts since the process started. */
internal class ProcessLogsTool(
    private val registry: BackgroundProcesses,
    private val redact: (String) -> String,
) : Tool {
    override val name = SHELL_PROCESS_LOGS_CARD
    override val workspaceNeed = WorkspaceNeed.ANY
    override val description =
        "Read the output (stdout and stderr together) of a background process of this chat, at most 32 KiB per call. Without " +
            "offset it returns the last 32 KiB. Otherwise offset is a byte offset since the process started: pass the " +
            "nextOffset of the previous call to read on. Only the last 1 MiB of output is kept; droppedBefore is the first " +
            "offset still available."
    override val inputSchema = strictSchema(
        buildJsonObject {
            put("processId", buildJsonObject {
                put("type", "string")
                put("minLength", 1)
                put("maxLength", ID_LIMIT)
            })
            put("offset", buildJsonObject {
                put("type", "integer")
                put("minimum", 0)
            })
        },
        listOf("processId"),
    )

    private class Request(val processId: String, val offset: Long?)

    private fun parse(args: JsonObject): Request? {
        if (!KEYS.containsAll(args.keys)) return null
        val id = boundedText(args["processId"], ID_LIMIT)?.takeIf { it.isNotEmpty() } ?: return null
        val offset = if (args["offset"] == null) null else integerIn(args["offset"], 0L..Long.MAX_VALUE) ?: return null
        return Request(id, offset)
    }

    override fun assess(args: JsonObject) = if (parse(args) == null) RiskAssessment.DENIED else RiskAssessment.READ_ONLY

    override fun describe(args: JsonObject): UiText {
        val request = parse(args)
        return UiText(SHELL_PROCESS_LOGS_CARD, buildMap {
            put("processId", JsonPrimitive(request?.processId.orEmpty()))
            request?.offset?.let { put("offset", JsonPrimitive(it.toString())) }
        })
    }

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        val request = parse(args) ?: return processFailure("Invalid process request.")
        val entry = registry.find(context.conversationId, request.processId) ?: return processFailure(NO_SUCH_PROCESS, request.processId)
        val chunk = withContext(Dispatchers.IO) { entry.log.read(request.offset, ProcessLog.READ_LIMIT) }
        val text = redact(chunk.bytes.decodeToString())
        val header = "[process ${entry.processId} ${statusText(entry.status)}] " +
            "nextOffset=${chunk.next} droppedBefore=${chunk.droppedBefore}"
        return ToolOutcome(if (text.isEmpty()) header else "$header\n$text", target = entry.processId, succeeded = true)
    }

    private companion object {
        val KEYS = setOf("processId", "offset")
    }
}

/** `shell_process_list`: this chat's background processes, running and ended. */
internal class ProcessListTool(private val registry: BackgroundProcesses) : Tool {
    override val name = SHELL_PROCESS_LIST_CARD
    override val workspaceNeed = WorkspaceNeed.ANY
    override val description =
        "List the background processes of this chat with their id, status (RUNNING, EXITED with the exit code, or STOPPED), " +
            "declared port and command. Ended processes stay listed, with their logs, until the app restarts."
    override val inputSchema = strictSchema(JsonObject(emptyMap()))

    override fun assess(args: JsonObject) = if (args.isEmpty()) RiskAssessment.READ_ONLY else RiskAssessment.DENIED

    override fun describe(args: JsonObject) = UiText(SHELL_PROCESS_LIST_CARD)

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        if (args.isNotEmpty()) return processFailure("Invalid process request.")
        val processes = registry.listFor(context.conversationId)
        if (processes.isEmpty()) return ToolOutcome("No background processes in this chat.", succeeded = true)
        return ToolOutcome(processes.joinToString("\n") { line(it) }, succeeded = true)
    }

    private fun line(process: BackgroundProcess): String {
        val command = process.command.replace(Regex("\\s+"), " ").take(COMMAND_PREVIEW)
        val port = process.port?.let { " port=$it" }.orEmpty()
        return "${process.processId} ${statusText(process.status)}$port $command"
    }

    private companion object {
        const val COMMAND_PREVIEW = 120
    }
}

/** `shell_process_stop`: SIGTERM to the process group, SIGKILL after five seconds; a process that already ended is left alone. */
internal class ProcessStopTool(private val registry: BackgroundProcesses) : Tool {
    override val name = SHELL_PROCESS_STOP_CARD
    override val workspaceNeed = WorkspaceNeed.ANY
    override val description =
        "Stop a background process of this chat: it gets SIGTERM and, if it is still alive after 5 seconds, SIGKILL, together " +
            "with everything it started. Stopping a process that already ended does nothing. The output stays readable."
    override val inputSchema = strictSchema(
        buildJsonObject {
            put("processId", buildJsonObject {
                put("type", "string")
                put("minLength", 1)
                put("maxLength", ID_LIMIT)
            })
        },
        listOf("processId"),
    )

    private fun processId(args: JsonObject): String? {
        if (args.keys != setOf("processId")) return null
        return boundedText(args["processId"], ID_LIMIT)?.takeIf { it.isNotEmpty() }
    }

    override fun assess(args: JsonObject) = if (processId(args) == null) RiskAssessment.DENIED else RiskAssessment.LOCAL_WRITE

    override fun describe(args: JsonObject) = UiText(SHELL_PROCESS_STOP_CARD, mapOf("processId" to JsonPrimitive(processId(args).orEmpty())))

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        val id = processId(args) ?: return processFailure("Invalid process request.")
        val entry = registry.find(context.conversationId, id) ?: return processFailure(NO_SUCH_PROCESS, id)
        val wasRunning = entry.status is ProcessStatus.Running
        registry.stopEntry(entry, StopReason.AGENT)
        val text = if (wasRunning) {
            "[process $id ${statusText(entry.status)}] The process was stopped."
        } else {
            "[process $id ${statusText(entry.status)}] The process had already ended; nothing to stop."
        }
        return ToolOutcome(text, target = id, succeeded = true)
    }
}
