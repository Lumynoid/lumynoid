package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.CliSkillPackage
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64

/** One private, atomically published record per skill ID. Readers never see staging files. */
internal class InstalledSkillStore(
    private val root: File,
    private val beforeSyncDirectory: (Path) -> Unit = {},
    private val beforePublish: (Path) -> Unit = {},
) : SkillCatalog {
    override suspend fun install(artifact: SkillArtifact): Unit = withContext(Dispatchers.IO) {
        val directory = Files.createDirectories(root.toPath().toAbsolutePath())
        // Make the catalog's own entry durable before replacing any active record.
        directory.parent?.let(::syncDirectory)
        val temporary = Files.createTempFile(directory, ".skill-", ".part")
        try {
            val record = buildJsonObject {
                put("id", artifact.id)
                put("version", artifact.version)
                put("sha256", artifact.sha256)
                artifact.installSource?.let { source ->
                    put("installApproval", buildJsonObject {
                        put("source", source)
                        artifact.localDocumentName?.let { put("localDocumentName", it) }
                        put("offlineCommands", JsonArray(artifact.approvedOfflineCommands.map { command ->
                            JsonArray(command.map(::JsonPrimitive))
                        }))
                    })
                }
                val cli = artifact.cli
                if (cli == null) {
                    put("document", artifact.document)
                } else {
                    put("cli", buildJsonObject {
                        put("sha256", cli.sha256)
                        put("archive", Base64.getEncoder().encodeToString(cli.openArchive().use { it.readBytes() }))
                    })
                }
            }
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(record.toString().encodeToByteArray())
                output.fd.sync()
            }
            synchronized(publishLock) {
                publish(temporary, directory.resolve("${artifact.id}.json"))
            }
        } finally {
            runCatching { Files.deleteIfExists(temporary) }
        }
    }

    private fun publish(staged: Path, active: Path) {
        // Android's app sandbox denies hard links. Sync a rollback copy before replacing the active record.
        val backup = staged.resolveSibling("${staged.fileName}.rollback")
        var keepBackup = false
        try {
            val hasBackup = try {
                Files.copy(active, backup, NOFOLLOW_LINKS)
                true
            } catch (_: NoSuchFileException) {
                false
            }
            if (hasBackup && Files.readAttributes(backup, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) {
                FileChannel.open(backup, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
            }
            beforePublish(staged)
            Files.move(staged, active, ATOMIC_MOVE, REPLACE_EXISTING)
            try {
                syncDirectory(active.parent)
            } catch (publicationError: IOException) {
                try {
                    if (hasBackup) Files.move(backup, active, ATOMIC_MOVE, REPLACE_EXISTING)
                    else Files.delete(active)
                    syncDirectory(active.parent)
                } catch (rollbackError: IOException) {
                    keepBackup = true
                    throw IOException("Could not restore the prior catalog state at $active", publicationError)
                        .apply { addSuppressed(rollbackError) }
                }
                throw publicationError
            }
        } finally {
            // Cleanup is not part of the commit. Retain any backup still available after a failed rollback.
            if (!keepBackup) runCatching { Files.deleteIfExists(backup) }
        }
    }

    private fun syncDirectory(directory: Path) {
        beforeSyncDirectory(directory)
        FileChannel.open(directory, READ).use { it.force(true) }
    }

    override suspend fun active(): List<SkillArtifact> = withContext(Dispatchers.IO) {
        synchronized(publishLock) { readActive() }
    }

    private fun readActive(): List<SkillArtifact> {
        val directory = root.toPath()
        val attributes = try {
            Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return emptyList()
        }
        if (!attributes.isDirectory) throw NotDirectoryException(directory.toString())
        return try {
            Files.newDirectoryStream(directory, "*.json").use { records ->
                records.mapNotNullTo(mutableListOf()) { record ->
                    val entry = Files.readAttributes(record, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (entry.isRegularFile) readRecord(record) else null
                }.apply { sortBy { it.id } }
            }
        } catch (e: DirectoryIteratorException) {
            throw IOException("Could not iterate the catalog at $directory", e)
        }
    }

    private fun readRecord(file: Path): SkillArtifact? {
        val bytes = Files.newInputStream(file, READ, NOFOLLOW_LINKS).use { it.readBytes() }
        return try {
            val record = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                ?: return null
            val id = record.string("id") ?: return null
            if (id != file.fileName.toString().removeSuffix(".json")) return null
            val version = record.string("version") ?: return null
            val artifact = if ("cli" in record) {
                if ("document" in record) return null
                val cli = record["cli"] as? JsonObject ?: return null
                val archiveSha256 = cli.string("sha256") ?: return null
                val archive = cli.string("archive") ?: return null
                if (archive.length > MAX_ENCODED_ARCHIVE_CHARS) return null
                SkillArtifact.fromNpmArchive(Base64.getDecoder().decode(archive)).takeIf {
                    it.cli?.sha256 == archiveSha256
                } ?: return null
            } else {
                SkillArtifact.fromDocument(record.string("document") ?: return null)
            }
            if (artifact.id != id || artifact.version != version || artifact.sha256 != record.string("sha256")) return null
            if ("installApproval" !in record) return artifact
            val approval = record["installApproval"] as? JsonObject ?: return null
            val source = approval.string("source") ?: return null
            val name = approval.string("localDocumentName")
            val commands = approval["offlineCommands"] as? JsonArray ?: return null
            // Match the recorded grant to the verified archive, not whatever an older record might now propose.
            if (commands.isEmpty()) artifact.withInstallApproval(source, emptyList(), name)
            else {
                val proposed = artifact.cli?.proposedOfflineCommands ?: return null
                if (commands != JsonArray(proposed.map { JsonArray(it.map(::JsonPrimitive)) })) return null
                artifact.withInstallApproval(source, proposed, name)
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private companion object {
        const val MAX_ENCODED_ARCHIVE_CHARS = (CliSkillPackage.MAX_ARCHIVE_BYTES + 2) / 3 * 4

        // Store instances in this process must not read or replace a record mid-publication.
        val publishLock = Any()
    }
}
