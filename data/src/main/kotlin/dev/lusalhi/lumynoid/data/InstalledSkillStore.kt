package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** One private, atomically published record per skill ID. Readers never see staging files. */
internal class InstalledSkillStore(private val root: File) : SkillCatalog {
    override suspend fun install(artifact: SkillArtifact): Unit = withContext(Dispatchers.IO) {
        val directory = Files.createDirectories(root.toPath())
        val temporary = Files.createTempFile(directory, ".skill-", ".part")
        try {
            val record = buildJsonObject {
                put("id", artifact.id)
                put("version", artifact.version)
                put("sha256", artifact.sha256)
                put("document", artifact.document)
            }
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(record.toString().encodeToByteArray())
                output.fd.sync()
            }
            Files.move(temporary, directory.resolve("${artifact.id}.json"), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(temporary) }
            throw e
        }
    }

    override suspend fun active(): List<SkillArtifact> = withContext(Dispatchers.IO) {
        val directory = root.toPath()
        if (Files.notExists(directory)) return@withContext emptyList()
        Files.newDirectoryStream(directory, "*.json").use { records ->
            records.asSequence()
                .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .mapNotNull { readRecord(it.toFile()) }
                .toMutableList().apply { sortBy { it.id } }
        }
    }

    private fun readRecord(file: File): SkillArtifact? {
        val bytes = file.readBytes()
        return try {
            val record = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                ?: return null
            val id = record.string("id") ?: return null
            if (id != file.nameWithoutExtension) return null
            val version = record.string("version") ?: return null
            val document = record.string("document") ?: return null
            SkillArtifact.fromDocument(document).takeIf {
                it.id == id && it.version == version && it.sha256 == record.string("sha256")
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
