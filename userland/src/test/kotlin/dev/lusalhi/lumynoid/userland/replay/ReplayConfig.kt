package dev.lusalhi.lumynoid.userland.replay

import dev.lusalhi.lumynoid.core.ProviderKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** One provider to replay against. The key comes from the environment, never from a file. */
internal class ReplayProvider(
    val id: String,
    val name: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val model: String,
    val apiKey: String,
) {
    /**
     * What identifies a row's inputs: the task, and which model answered it. A changed model, base URL or kind under the same
     * provider id must not keep the old model's rows. The key is never part of it.
     */
    fun digest(task: ReplayTask): String {
        val text = listOf(task.digest, kind.name, baseUrl, model).joinToString("\n")
        return java.security.MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/** The settings of one replay run, read from the environment the script sets (README: "Run"). */
internal class ReplayRunConfig(
    val resultsDirectory: Path,
    val tasksDirectory: Path,
    val providersFile: Path,
    /** Labels the rows; the script sets the commit's full SHA. */
    val commit: String,
    val repeat: Int,
    val only: Set<String>?,
    val image: String,
    val retryErrors: Boolean,
) {
    companion object {
        const val DEFAULT_IMAGE = "lumynoid-replay:trixie"
        const val RESULTS = "LUMYNOID_REPLAY_DIR"
        const val TASKS = "LUMYNOID_REPLAY_TASKS"
        const val PROVIDERS = "LUMYNOID_REPLAY_PROVIDERS"
        const val COMMIT = "LUMYNOID_REPLAY_COMMIT"
        const val REPEAT = "LUMYNOID_REPLAY_REPEAT"
        const val ONLY = "LUMYNOID_REPLAY_ONLY"
        const val IMAGE = "LUMYNOID_REPLAY_IMAGE"
        const val RETRY_ERRORS = "LUMYNOID_REPLAY_RETRY_ERRORS"

        /** Null when [RESULTS] is not set: then no replay is wanted and nothing starts. */
        fun fromEnvironment(env: (String) -> String?): ReplayRunConfig? {
            val results = env(RESULTS)?.takeIf { it.isNotBlank() } ?: return null
            fun required(name: String) = env(name)?.takeIf { it.isNotBlank() } ?: throw ReplayConfigException("$name is not set")
            val repeat = env(REPEAT)?.takeIf { it.isNotBlank() }?.let {
                it.toIntOrNull()?.takeIf { n -> n in 1..20 } ?: throw ReplayConfigException("$REPEAT must be a number from 1 to 20")
            } ?: 1
            return ReplayRunConfig(
                resultsDirectory = Path.of(results),
                tasksDirectory = Path.of(required(TASKS)),
                providersFile = Path.of(required(PROVIDERS)),
                commit = env(COMMIT)?.takeIf { it.isNotBlank() } ?: "unknown",
                repeat = repeat,
                only = env(ONLY)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()?.takeIf { it.isNotEmpty() },
                image = env(IMAGE)?.takeIf { it.isNotBlank() } ?: DEFAULT_IMAGE,
                retryErrors = env(RETRY_ERRORS) == "1",
            )
        }
    }
}

internal object ReplayProviders {
    private val ID = Regex("[a-z0-9][a-z0-9-]{0,63}")
    private val KEYS = setOf("id", "name", "kind", "baseUrl", "model", "apiKeyEnv")

    /**
     * Reads the providers file: `{"providers": [{"id", "name"?, "kind"?, "baseUrl", "model", "apiKeyEnv"}]}`. The key is the
     * value of the environment variable `apiKeyEnv`; a provider on localhost may leave it out and gets a placeholder key.
     * Problems are collected and thrown together.
     */
    fun load(file: Path, env: (String) -> String?): List<ReplayProvider> {
        val text = try {
            Files.readAllBytes(file).decodeToString()
        } catch (e: IOException) {
            throw ReplayConfigException("$file: cannot be read (${e.message})")
        }
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            throw ReplayConfigException("$file: is not valid JSON (${e.message?.lineSequence()?.firstOrNull()})")
        } ?: throw ReplayConfigException("$file: must be a JSON object with a \"providers\" list")
        root.keys.firstOrNull { it != "providers" }?.let { throw ReplayConfigException("$file: unknown key \"$it\"") }
        val list = root["providers"] as? JsonArray ?: throw ReplayConfigException("$file: \"providers\" must be a list")
        val problems = ArrayList<String>()
        val providers = ArrayList<ReplayProvider>()
        list.forEachIndexed { index, element ->
            val where = "$file: provider ${index + 1}"
            val obj = element as? JsonObject
            if (obj == null) {
                problems += "$where must be an object"
                return@forEachIndexed
            }
            fun text(key: String): String? = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
            obj.keys.firstOrNull { it !in KEYS }?.let { problems += "$where: unknown key \"$it\"" }
            val id = text("id")
            val baseUrl = text("baseUrl")
            val model = text("model")
            when {
                id == null || !ID.matches(id) -> problems += "$where: \"id\" must be lower-case letters, digits and hyphens"
                providers.any { it.id == id } -> problems += "$where: id \"$id\" is used twice"
                baseUrl == null || hostOf(baseUrl) == null -> problems += "$where: \"baseUrl\" must be an http or https URL"
                model == null -> problems += "$where: \"model\" is required"
                else -> {
                    val kind = when (val value = text("kind")) {
                        null, "openai_compatible" -> ProviderKind.OPENAI_COMPATIBLE
                        "anthropic" -> ProviderKind.ANTHROPIC
                        else -> {
                            problems += "$where: \"kind\" must be \"openai_compatible\" or \"anthropic\", not \"$value\""
                            return@forEachIndexed
                        }
                    }
                    val keyName = text("apiKeyEnv")
                    val key = if (keyName != null) {
                        env(keyName)?.takeIf { it.isNotBlank() }
                    } else if (isLocalHost(hostOf(baseUrl).orEmpty())) {
                        "local-replay-key"
                    } else {
                        null
                    }
                    if (key == null) {
                        problems += if (keyName == null) "$where: \"apiKeyEnv\" is required for a provider that is not on localhost"
                        else "$where: the environment variable $keyName is not set"
                    } else {
                        providers += ReplayProvider(id, text("name") ?: id, kind, baseUrl.trimEnd('/'), model, key)
                    }
                }
            }
        }
        if (list.isEmpty()) problems += "$file: \"providers\" is empty"
        if (problems.isNotEmpty()) throw ReplayConfigException(problems.joinToString("\n"))
        return providers
    }

    private fun hostOf(url: String): String? = try {
        URI(url).takeIf { it.scheme == "http" || it.scheme == "https" }?.host
    } catch (_: Exception) {
        null
    }

    fun isLocalHost(host: String): Boolean = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
}

internal object ReplayFolders {
    /**
     * Results hold what a model answered about the owner's own kind of work; they never go into a repository. The folder is
     * refused when it, or any folder above it, is a git working tree.
     */
    fun requireOutsideRepository(directory: Path) {
        var current: Path? = directory.toAbsolutePath().normalize().let { absolute ->
            // Resolve links of the part that exists, so a link into the repository does not hide it.
            var existing: Path? = absolute
            while (existing != null && !Files.exists(existing)) existing = existing.parent
            if (existing == null) absolute else existing.toRealPath().resolve(existing.relativize(absolute).toString()).normalize()
        }
        while (current != null) {
            if (Files.exists(current.resolve(".git"))) {
                throw ReplayConfigException("$directory is inside a git repository ($current); results must go to a folder outside it")
            }
            current = current.parent
        }
    }
}
