package dev.lusalhi.lumynoid.userland.replay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

/*
 * The replay harness (architecture: "Replay harness"). Test source set only: nothing here reaches an APK. The same source runs
 * unchanged at 9e8e85e, 5a721e8 and HEAD, so it uses only the API those commits share. Never name LlmChunk.Done, never read
 * a token count as a non-null Int, never pass maxLlmCalls, zoneId or a context limit to the runner: each commit keeps its own.
 */

/** A problem in a task file, a provider file or the run's set-up. The run does not start; the message names file and problem. */
internal class ReplayConfigException(message: String) : Exception(message)

internal enum class ReplayScope { CHAT, PROJECT }

internal class SearchEntry(val url: String, val title: String, val snippet: String)

internal class ReplayWeb(val search: List<SearchEntry>, val pages: Map<String, String>)

/** What a finished task must satisfy. Every given check must hold, and the task must have finished. */
internal class ReplayCheck(val files: List<String>, val answerContains: List<String>, val command: String?) {
    val isEmpty: Boolean get() = files.isEmpty() && answerContains.isEmpty() && command == null
}

/** A hand-written task: a prompt, an optional history and seed workspace, a web fixture and its checks. */
internal class ReplayTask(
    val id: String,
    val directory: Path,
    val scope: ReplayScope,
    val prompt: String,
    /** Earlier turns as ("user" | "assistant", text); alternates, starts with the user and ends with the assistant. */
    val history: List<Pair<String, String>>,
    val instructions: String?,
    val web: ReplayWeb?,
    val check: ReplayCheck,
    val timeoutMinutes: Int,
    /** The seed workspace folder, or null for an empty one. */
    val workspace: Path?,
    /** Identifies the task's content, so a stored result of an edited task is not taken for the new one. */
    val digest: String,
)

internal object ReplayTasks {
    const val TASK_FILE = "task.json"
    const val WORKSPACE_DIRECTORY = "workspace"
    const val MAX_SEED_BYTES = 8L * 1024 * 1024
    const val MAX_SEED_FILES = 500
    private val ID = Regex("[a-z0-9][a-z0-9-]{0,63}")
    private val TOP_KEYS = setOf("id", "scope", "prompt", "history", "instructions", "web", "check", "timeoutMinutes")
    private val WEB_KEYS = setOf("search", "pages")
    private val SEARCH_KEYS = setOf("url", "title", "snippet")
    private val CHECK_KEYS = setOf("files", "answerContains", "command")

    /**
     * Loads and validates every task under [root]. All problems are collected and thrown together, so one run of a bad folder says
     * everything that is wrong. [only] selects tasks after validation; a name that is no task is a problem too.
     */
    fun load(root: Path, only: Set<String>? = null): List<ReplayTask> {
        if (!Files.isDirectory(root)) throw ReplayConfigException("$root: the task folder does not exist")
        val problems = ArrayList<String>()
        val tasks = ArrayList<ReplayTask>()
        val folders = Files.list(root).use { stream -> stream.filter { Files.isDirectory(it) }.sorted().toList() }
        for (folder in folders) {
            val file = folder.resolve(TASK_FILE)
            if (!Files.isRegularFile(file)) {
                problems += "$folder: no $TASK_FILE"
                continue
            }
            try {
                tasks += parse(folder)
            } catch (e: ReplayConfigException) {
                problems += e.message.orEmpty()
            }
        }
        if (tasks.isEmpty() && problems.isEmpty()) problems += "$root: no task folders"
        if (only != null) {
            for (name in only) if (tasks.none { it.id == name }) problems += "$root: no task named $name"
        }
        if (problems.isNotEmpty()) throw ReplayConfigException(problems.joinToString("\n"))
        return if (only == null) tasks else tasks.filter { it.id in only }
    }

    /** Parses one task folder. [folder]'s name is the task's ID. */
    fun parse(folder: Path): ReplayTask {
        val file = folder.resolve(TASK_FILE)
        val name = file.toString()
        fun bad(problem: String): Nothing = throw ReplayConfigException("$name: $problem")
        val text = try {
            Files.readAllBytes(file).decodeToString()
        } catch (e: IOException) {
            bad("cannot be read (${e.message})")
        }
        val root = try {
            Json.parseToJsonElement(text)
        } catch (e: Exception) {
            bad("is not valid JSON (${e.message?.lineSequence()?.firstOrNull()})")
        } as? JsonObject ?: bad("must be a JSON object")
        root.keys.firstOrNull { it !in TOP_KEYS }?.let { bad("unknown key \"$it\"") }

        val id = string(root["id"], "id", ::bad) ?: bad("\"id\" is required")
        if (!ID.matches(id)) bad("\"id\" must be lower-case letters, digits and hyphens")
        if (id != folder.fileName.toString()) bad("\"id\" must equal the folder name ${folder.fileName}")
        val prompt = string(root["prompt"], "prompt", ::bad)?.takeIf { it.isNotBlank() } ?: bad("\"prompt\" is required")
        val scope = when (val value = string(root["scope"], "scope", ::bad)) {
            null, "chat" -> ReplayScope.CHAT
            "project" -> ReplayScope.PROJECT
            else -> bad("\"scope\" must be \"chat\" or \"project\", not \"$value\"")
        }
        val instructions = string(root["instructions"], "instructions", ::bad)?.takeIf { it.isNotBlank() }
        if (instructions != null && scope != ReplayScope.PROJECT) bad("\"instructions\" need \"scope\": \"project\"")
        val timeout = when (val value = root["timeoutMinutes"]) {
            null -> 10
            is JsonPrimitive -> value.takeIf { !it.isString }?.content?.toIntOrNull()?.takeIf { it in 1..120 }
                ?: bad("\"timeoutMinutes\" must be a whole number from 1 to 120")
            else -> bad("\"timeoutMinutes\" must be a number")
        }
        val history = history(root["history"], ::bad)
        val web = web(root["web"], ::bad)
        val check = check(root["check"], ::bad)
        if (check.isEmpty) bad("\"check\" needs at least one of files, answerContains or command")

        val workspace = folder.resolve(WORKSPACE_DIRECTORY).takeIf { Files.exists(it, NOFOLLOW_LINKS) }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(text.encodeToByteArray())
        if (workspace != null) digestWorkspace(workspace, digest) { bad(it) }
        return ReplayTask(
            id, folder, scope, prompt, history, instructions, web, check, timeout, workspace,
            digest.digest().joinToString("") { "%02x".format(it) },
        )
    }

    private fun string(element: JsonElement?, key: String, bad: (String) -> Nothing): String? {
        if (element == null) return null
        val primitive = element as? JsonPrimitive
        if (primitive == null || !primitive.isString) bad("\"$key\" must be a string")
        if ('\u0000' in primitive.content) bad("\"$key\" must not contain a NUL character")
        return primitive.content
    }

    private fun strings(element: JsonElement?, key: String, bad: (String) -> Nothing): List<String> {
        if (element == null) return emptyList()
        val array = element as? JsonArray ?: bad("\"$key\" must be a list of strings")
        return array.map { string(it, key, bad)?.takeIf(String::isNotEmpty) ?: bad("\"$key\" must not hold an empty text") }
    }

    private fun history(element: JsonElement?, bad: (String) -> Nothing): List<Pair<String, String>> {
        if (element == null) return emptyList()
        val array = element as? JsonArray ?: bad("\"history\" must be a list of [role, text] pairs")
        val turns = array.mapIndexed { index, turn ->
            val pair = turn as? JsonArray
            if (pair == null || pair.size != 2) bad("\"history\" item $index must be [role, text]")
            val role = string(pair[0], "history", bad)
            val text = string(pair[1], "history", bad)?.takeIf { it.isNotBlank() } ?: bad("\"history\" item $index has no text")
            if (role != "user" && role != "assistant") bad("\"history\" item $index: the role must be \"user\" or \"assistant\"")
            role to text
        }
        if (turns.isNotEmpty()) {
            if (turns.size % 2 != 0 || turns.withIndex().any { (i, turn) -> turn.first != if (i % 2 == 0) "user" else "assistant" }) {
                bad("\"history\" must alternate user and assistant, start with the user and end with the assistant")
            }
        }
        return turns
    }

    private fun web(element: JsonElement?, bad: (String) -> Nothing): ReplayWeb? {
        if (element == null) return null
        val obj = element as? JsonObject ?: bad("\"web\" must be an object")
        obj.keys.firstOrNull { it !in WEB_KEYS }?.let { bad("unknown key \"web.$it\"") }
        val search = (obj["search"] as? JsonArray ?: if (obj["search"] == null) JsonArray(emptyList()) else bad("\"web.search\" must be a list"))
            .map { entry ->
                val e = entry as? JsonObject ?: bad("\"web.search\" items must be objects")
                e.keys.firstOrNull { it !in SEARCH_KEYS }?.let { bad("unknown key \"web.search.$it\"") }
                val url = string(e["url"], "web.search.url", bad)?.takeIf { it.isNotBlank() } ?: bad("\"web.search.url\" is required")
                SearchEntry(
                    url,
                    string(e["title"], "web.search.title", bad) ?: bad("\"web.search.title\" is required"),
                    string(e["snippet"], "web.search.snippet", bad).orEmpty(),
                )
            }
        val pagesObject = when (val pages = obj["pages"]) {
            null -> JsonObject(emptyMap())
            is JsonObject -> pages
            else -> bad("\"web.pages\" must be an object of URL to text")
        }
        val pages = LinkedHashMap<String, String>()
        for ((url, text) in pagesObject) pages[url] = string(text, "web.pages", bad)?.takeIf { it.isNotBlank() } ?: bad("\"web.pages\" has no text for $url")
        if (search.isEmpty() && pages.isEmpty()) bad("\"web\" holds neither search results nor pages")
        return ReplayWeb(search, pages)
    }

    private fun check(element: JsonElement?, bad: (String) -> Nothing): ReplayCheck {
        val obj = element as? JsonObject ?: bad("\"check\" is required and must be an object")
        obj.keys.firstOrNull { it !in CHECK_KEYS }?.let { bad("unknown key \"check.$it\"") }
        val files = strings(obj["files"], "check.files", bad)
        for (path in files) if (!isWorkspacePath(path)) bad("\"check.files\" path \"$path\" is not inside the workspace")
        return ReplayCheck(
            files, strings(obj["answerContains"], "check.answerContains", bad),
            string(obj["command"], "check.command", bad)?.takeIf { it.isNotBlank() },
        )
    }

    /** A relative path that stays inside the workspace: no leading slash, no empty, `.` or `..` component, no backslash. */
    fun isWorkspacePath(path: String): Boolean {
        if (path.isEmpty() || path.startsWith("/") || '\\' in path || '\u0000' in path) return false
        return path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    /** Hashes the seed workspace in path order, and refuses a link, a special file, too many files or too many bytes. */
    private fun digestWorkspace(workspace: Path, digest: MessageDigest, bad: (String) -> Nothing) {
        if (!Files.isDirectory(workspace, NOFOLLOW_LINKS)) bad("$WORKSPACE_DIRECTORY must be a folder")
        var files = 0
        var bytes = 0L
        val entries = Files.walk(workspace).use { it.sorted().toList() }
        for (entry in entries) {
            if (entry == workspace) continue
            val relative = workspace.relativize(entry).toString()
            if (Files.isSymbolicLink(entry)) bad("$WORKSPACE_DIRECTORY/$relative is a link; a seed workspace holds no links")
            if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                digest.update("d:$relative\n".encodeToByteArray())
                continue
            }
            if (!Files.isRegularFile(entry, NOFOLLOW_LINKS)) bad("$WORKSPACE_DIRECTORY/$relative is not a regular file")
            files++
            val content = Files.readAllBytes(entry)
            bytes += content.size
            if (files > MAX_SEED_FILES || bytes > MAX_SEED_BYTES) bad("the seed workspace is too big")
            digest.update("f:$relative:${content.size}\n".encodeToByteArray())
            digest.update(content)
        }
    }

    /** Copies the seed workspace into [target], a fresh folder. Regular files and folders only. */
    fun seed(task: ReplayTask, target: Path) {
        val source = task.workspace ?: return
        val entries = Files.walk(source).use { it.sorted().toList() }
        for (entry in entries) {
            val destination = target.resolve(source.relativize(entry).toString())
            if (Files.isDirectory(entry, NOFOLLOW_LINKS)) Files.createDirectories(destination)
            else {
                Files.createDirectories(destination.parent)
                Files.copy(entry, destination, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
            }
        }
    }
}
