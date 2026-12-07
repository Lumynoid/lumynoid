package dev.lusalhi.lumynoid.userland

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

/** Streams [file] through SHA-256, so a package archive never has to fit in memory. */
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

/** A tool input schema that requires every listed property and allows no others. */
internal fun strictObjectSchema(properties: JsonObject): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", properties)
    put("additionalProperties", false)
    put("required", JsonArray(properties.keys.map { JsonPrimitive(it) }))
}
