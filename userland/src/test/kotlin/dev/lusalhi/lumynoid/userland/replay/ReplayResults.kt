package dev.lusalhi.lumynoid.userland.replay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * One JSON file per finished attempt: `<folder>/<provider>/<task>#<repeat>.json`, keyed by commit (in the folder's own name and in
 * the row), provider, task and repeat. A file is written whole and moved into place, so a stopped run never leaves half a row.
 * `replay.py compare` reads these files; a count nobody reported is `null` there, never 0.
 */
internal class ReplayResults(private val folder: Path) {
    fun file(provider: String, task: String, repeat: Int): Path = folder.resolve(provider).resolve("$task#$repeat.json")

    fun read(provider: String, task: String, repeat: Int): ReplayRow? {
        val file = file(provider, task, repeat)
        if (!Files.isRegularFile(file)) return null
        return try {
            fromJson(Json.parseToJsonElement(Files.readAllBytes(file).decodeToString()) as? JsonObject ?: return null)
        } catch (_: Exception) {
            null
        }
    }

    fun write(row: ReplayRow) {
        val file = file(row.provider, row.task, row.repeat)
        Files.createDirectories(file.parent)
        val temporary = file.resolveSibling(file.fileName.toString() + ".part")
        Files.write(temporary, (toJson(row).toString() + "\n").encodeToByteArray())
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            Files.deleteIfExists(temporary)
            throw e
        }
        removeOtherVersions(row)
    }

    /** Rows of this provider and task that were made from another version of the task or model are stale: they are never mixed in. */
    private fun removeOtherVersions(row: ReplayRow) {
        val prefix = row.task + "#"
        val files = Files.list(file(row.provider, row.task, row.repeat).parent).use { it.toList() }
        for (other in files) {
            val name = other.fileName.toString()
            if (!name.startsWith(prefix) || !name.endsWith(".json")) continue
            val repeat = name.removePrefix(prefix).removeSuffix(".json").toIntOrNull() ?: continue
            if (repeat == row.repeat) continue
            val kept = read(row.provider, row.task, repeat)
            if (kept == null || kept.digest != row.digest) Files.deleteIfExists(other)
        }
    }

    companion object {
        private fun number(value: Int?): JsonElement = if (value == null) JsonNull else JsonPrimitive(value)

        fun toJson(row: ReplayRow): JsonObject = buildJsonObject {
            put("commit", row.commit)
            put("provider", row.provider)
            put("task", row.task)
            put("repeat", row.repeat)
            put("status", row.status.wire)
            put("reason", row.reason?.let(::JsonPrimitive) ?: JsonNull)
            put("failedChecks", JsonArray(row.failedChecks.map(::JsonPrimitive)))
            put("calls", row.usage.calls)
            put("inputTokens", number(row.usage.inputTokens))
            put("inputMissing", row.usage.inputMissing)
            put("outputTokens", number(row.usage.outputTokens))
            put("outputMissing", row.usage.outputMissing)
            put("cacheReadTokens", number(row.usage.cacheReadTokens))
            put("budgetReached", row.budgetReached)
            put("webSearches", row.webSearches)
            put("webUnmatched", row.webUnmatched)
            put("elapsedMillis", row.elapsedMillis)
            put("digest", row.digest)
        }

        fun fromJson(json: JsonObject): ReplayRow? {
            fun text(key: String) = (json[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun int(key: String) = (json[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            val status = text("status")?.let(ReplayStatus::of) ?: return null
            return ReplayRow(
                commit = text("commit") ?: return null,
                provider = text("provider") ?: return null,
                task = text("task") ?: return null,
                repeat = int("repeat") ?: return null,
                status = status,
                reason = text("reason"),
                failedChecks = (json["failedChecks"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty(),
                usage = UsageTotals(
                    calls = int("calls") ?: return null,
                    inputTokens = int("inputTokens"),
                    inputMissing = int("inputMissing") ?: 0,
                    outputTokens = int("outputTokens"),
                    outputMissing = int("outputMissing") ?: 0,
                    cacheReadTokens = int("cacheReadTokens"),
                ),
                budgetReached = (json["budgetReached"] as? JsonPrimitive)?.booleanOrNull ?: false,
                webSearches = int("webSearches") ?: 0,
                webUnmatched = int("webUnmatched") ?: 0,
                elapsedMillis = (json["elapsedMillis"] as? JsonPrimitive)?.longOrNull ?: 0L,
                digest = text("digest") ?: return null,
            )
        }
    }
}
