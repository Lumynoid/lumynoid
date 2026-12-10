package dev.lusalhi.lumynoid.data

import dev.lusalhi.lumynoid.core.InstalledSkill
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillCatalog
import dev.lusalhi.lumynoid.core.SkillFile
import dev.lusalhi.lumynoid.core.SkillFileRead
import dev.lusalhi.lumynoid.core.SkillFolder
import dev.lusalhi.lumynoid.core.SkillFolderPort
import dev.lusalhi.lumynoid.core.SkillFolderSnapshot
import dev.lusalhi.lumynoid.core.SkillFrontMatter
import dev.lusalhi.lumynoid.core.SkillInstallPlan
import dev.lusalhi.lumynoid.core.SkillManifest
import dev.lusalhi.lumynoid.core.SkillPlanInstall
import dev.lusalhi.lumynoid.core.SkillPlanPort
import dev.lusalhi.lumynoid.core.SkillPluginOrigin
import dev.lusalhi.lumynoid.core.SkillPluginPart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64

/**
 * The skill owner's store (AD-5, AD-21). Each approved revision is an app-owned immutable copy at
 * `<folders>/<id>/<digest>/`: the skill's files under `files/` and the store's `manifest.json` beside them, so a skill may
 * ship its own `manifest.json`. One record per skill at `<records>/<id>.json`
 * (`{"format":2,"id","digest",…}`) names the active revision. Only install, the one-time migration and remove write here,
 * and the copy is never bound into PRoot: `:userland` builds working copies from [installed].
 *
 * Install stages the folder, syncs it, renames it into place, then atomically swaps the record; the previous revision's
 * folder is deleted after the swap. Records from before 6.13 (`document`, `package` and the older `cli`) are migrated once
 * per process, before the first read, from their stored bytes without any download; a record that cannot be migrated is
 * kept for the next start and is not active. Folders no record references are swept at the same time.
 *
 * Install plans (6.14) live at `<plans>/<conversationId>/`: the checked folder at `<digest>/` (the same `files/` and
 * `manifest.json` layout, written the same way) and `plan.json`, which names that digest and its source and is replaced
 * atomically. Staging a new plan replaces the old one. Plans have their own lock, never held together with the catalog's.
 */
internal class InstalledSkillStore(
    private val records: File,
    private val folders: File,
    private val beforeSyncDirectory: (Path) -> Unit = {},
    private val beforePublish: (Path) -> Unit = {},
    private val plans: File = records.resolveSibling("skill-plans"),
) : SkillCatalog, SkillFolderPort, SkillPlanPort {
    private var ready = false

    override suspend fun install(artifact: SkillArtifact): Unit = io { publishRevision(artifact) }

    override suspend fun active(): List<InstalledSkill> = io { readActive().map { it.skill } }

    override suspend fun remove(id: String): Unit = io {
        if (!isValidId(id)) return@io
        val directory = records.toPath().toAbsolutePath()
        if (Files.deleteIfExists(directory.resolve("$id.json"))) syncDirectory(directory)
        // The skill is removed once its record is gone; a folder left behind is unreferenced and swept at the next start.
        runCatching { deleteTree(folders.toPath().resolve(id)) }
    }

    override suspend fun read(id: String, path: String): SkillFileRead = io {
        if (!isValidId(id)) return@io SkillFileRead.SkillNotInstalled
        val active = readRecord(records.toPath().resolve("$id.json")) ?: return@io SkillFileRead.SkillNotInstalled
        val entry = active.skill.manifest.entry(path) ?: return@io SkillFileRead.NotListed
        val bytes = try {
            readVerified(active.files.resolve(path), entry.size, entry.sha256)
        } catch (_: IOException) {
            null
        }
        if (bytes == null) SkillFileRead.Corrupt else SkillFileRead.Found(bytes)
    }

    override suspend fun installed(): List<SkillFolderSnapshot> = io {
        readActive().map { active ->
            SkillFolderSnapshot(active.skill.id, active.skill.manifest) { path ->
                require(active.skill.manifest.entry(path) != null) { "Not in the manifest" }
                Files.newInputStream(active.files.resolve(path), READ, NOFOLLOW_LINKS)
            }
        }
    }

    // --- install plans

    override suspend fun stage(
        conversationId: String,
        artifact: SkillArtifact,
        source: String,
        commit: String?,
        plugin: SkillPluginOrigin?,
    ): SkillInstallPlan {
        require(isValidConversationId(conversationId)) { "Invalid conversation ID" }
        require(commit == null || SkillInstallPlan.isCommit(commit)) { "Invalid commit" }
        val bound = artifact.withInstallApproval(source, artifact.localDocumentName.takeIf { source == SkillArtifact.LOCAL_SOURCE })
        return withContext(Dispatchers.IO) {
            synchronized(planLock) {
                writePlan(conversationId, bound, commit, plugin)
                checkNotNull(readPlan(conversationId)?.takeIf { it.digest == bound.digest }) { "The staged plan did not read back" }
            }
        }
    }

    override fun plan(conversationId: String): SkillInstallPlan? {
        if (!isValidConversationId(conversationId)) return null
        return synchronized(planLock) { readPlan(conversationId) }
    }

    override suspend fun installPlan(conversationId: String, digest: String): SkillPlanInstall {
        if (!isValidConversationId(conversationId)) return SkillPlanInstall.PLAN_CHANGED
        // Verify under the plan lock, publish under the catalog's: the two locks are never held together.
        val artifact = withContext(Dispatchers.IO) {
            synchronized(planLock) { verifiedPlanArtifact(conversationId, digest) }
        } ?: return SkillPlanInstall.PLAN_CHANGED
        install(artifact)
        withContext(Dispatchers.IO) {
            synchronized(planLock) {
                // Drop the plan once installed, unless a newer one replaced it meanwhile.
                if (readPointer(conversationId)?.string("digest") == digest) runCatching { deleteTree(planDirectory(conversationId)) }
            }
        }
        return SkillPlanInstall.INSTALLED
    }

    override suspend fun deletePlan(conversationId: String): Unit = withContext(Dispatchers.IO) {
        if (!isValidConversationId(conversationId)) return@withContext
        synchronized(planLock) { deleteTree(planDirectory(conversationId)) }
    }

    override suspend fun sweepPlans(liveConversationIds: suspend () -> Set<String>) {
        val listed = withContext(Dispatchers.IO) {
            synchronized(planLock) {
                val root = plans.toPath()
                if (!Files.isDirectory(root, NOFOLLOW_LINKS)) emptyList()
                else Files.newDirectoryStream(root).use { children -> children.map { it.fileName.toString() } }
            }
        }
        if (listed.isEmpty()) return
        val live = liveConversationIds()
        withContext(Dispatchers.IO) {
            synchronized(planLock) {
                for (name in listed) if (name !in live) runCatching { deleteTree(plans.toPath().resolve(name)) }
            }
        }
    }

    private fun planDirectory(conversationId: String): Path = plans.toPath().toAbsolutePath().resolve(conversationId)

    /** Writes the folder beside `plan.json`, swaps `plan.json` to name it, then deletes the previous plan's folder. */
    private fun writePlan(conversationId: String, artifact: SkillArtifact, commit: String?, plugin: SkillPluginOrigin?) {
        val root = Files.createDirectories(plans.toPath().toAbsolutePath())
        root.parent?.let(::syncDirectory)
        val directory = Files.createDirectories(root.resolve(conversationId))
        syncDirectory(root)
        val target = directory.resolve(artifact.digest)
        if (!holdsRevision(target, artifact.manifest)) {
            deleteTree(target)
            writeStaged(directory, artifact.folder, target)
        }
        val pointer = buildJsonObject {
            put("format", PLAN_FORMAT)
            put("conversationId", conversationId)
            put("digest", artifact.digest)
            put("source", checkNotNull(artifact.installSource))
            artifact.localDocumentName?.let { put("localDocumentName", it) }
            commit?.let { put("commit", it) }
            artifact.packageName?.let { put("packageName", it) }
            plugin?.let { origin ->
                put(PLUGIN_KEY, buildJsonObject {
                    put("marketplace", origin.marketplace)
                    put("name", origin.plugin)
                    put("skipped", buildJsonArray { origin.skippedParts.forEach { add(JsonPrimitive(it.token)) } })
                })
            }
        }
        val temporary = Files.createTempFile(directory, ".plan-", ".part")
        try {
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(pointer.toString().encodeToByteArray())
                output.fd.sync()
            }
            publish(temporary, directory.resolve(PLAN))
        } finally {
            runCatching { Files.deleteIfExists(temporary) }
        }
        runCatching {
            Files.newDirectoryStream(directory).use { children ->
                for (child in children) {
                    val name = child.fileName.toString()
                    if (name != PLAN && name != artifact.digest) runCatching { deleteTree(child) }
                }
            }
        }
    }

    private fun readPointer(conversationId: String): JsonObject? {
        val pointer = readJson(planDirectory(conversationId).resolve(PLAN)) ?: return null
        if (pointer.format() != PLAN_FORMAT || pointer.string("conversationId") != conversationId) return null
        return pointer
    }

    /** The plan when `plan.json`, its manifest and its `SKILL.md` agree; null otherwise. Other files are checked at install. */
    private fun readPlan(conversationId: String): SkillInstallPlan? = try {
        val pointer = readPointer(conversationId)
        val digest = pointer?.string("digest")?.takeIf(digestPattern::matches)
        val source = pointer?.string("source")?.takeIf(SkillArtifact::isValidSource)
        val commit = pointer?.get("commit")?.let { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }
        if (pointer == null || digest == null || source == null || (commit != null && !SkillInstallPlan.isCommit(commit))) {
            null
        } else {
            val folder = planDirectory(conversationId).resolve(digest)
            val manifest = readManifest(folder)?.takeIf { it.digest == digest }
            val document = manifest?.entry(SkillFolder.SKILL_DOCUMENT)
            val bytes = document?.let { readVerified(folder.resolve(FILES).resolve(it.path), it.size, it.sha256) }
            if (manifest == null || bytes == null) {
                null
            } else {
                val front = SkillFrontMatter.parse(bytes)
                SkillInstallPlan(
                    conversationId, front.name, front.version, pointer.string("packageName"), source,
                    pointer.string("localDocumentName").takeIf { source == SkillArtifact.LOCAL_SOURCE }, commit, manifest,
                    pluginOrigin(pointer),
                )
            }
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        // Includes a SKILL.md that no longer parses.
        null
    }

    /**
     * The optional `plugin` object of `plan.json` (6.15), read strictly: exactly `marketplace`, `name` and `skipped`, bounded
     * names, known part tokens without repeats. Anything else drops the field and keeps the plan.
     */
    private fun pluginOrigin(pointer: JsonObject): SkillPluginOrigin? {
        val value = pointer[PLUGIN_KEY] as? JsonObject ?: return null
        if (value.keys != setOf("marketplace", "name", "skipped")) return null
        val marketplace = value.string("marketplace") ?: return null
        val name = value.string("name") ?: return null
        val tokens = (value["skipped"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { token -> token.isString }?.content }
            ?: return null
        val parts = tokens.map { token -> token?.let(SkillPluginPart::ofToken) ?: return null }
        if (parts.toSet().size != parts.size) return null
        if (!SkillPluginOrigin.isValidName(marketplace) || !SkillPluginOrigin.isValidName(name)) return null
        return SkillPluginOrigin(marketplace, name, parts)
    }

    /** The plan's whole folder as an artifact after every file matched the manifest; null when the plan is not [digest]. */
    private fun verifiedPlanArtifact(conversationId: String, digest: String): SkillArtifact? {
        val plan = readPlan(conversationId)?.takeIf { it.digest == digest } ?: return null
        val files = planDirectory(conversationId).resolve(digest).resolve(FILES)
        return try {
            val folder = SkillFolder.of(plan.manifest.entries.map { entry ->
                val bytes = readVerified(files.resolve(entry.path), entry.size, entry.sha256) ?: return null
                SkillFile.of(entry.path, bytes, entry.executable)
            })
            SkillArtifact.fromFolder(folder, plan.packageName)
                .withInstallApproval(plan.source, plan.localDocumentName)
                .takeIf { it.digest == digest && it.id == plan.skill }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Every entry point migrates and sweeps first, under the one lock that also guards every write. */
    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) {
        synchronized(publishLock) {
            if (!ready) {
                migrateLegacyRecords()
                sweepUnreferencedFolders()
                ready = true
            }
            block()
        }
    }

    // --- install

    private fun publishRevision(artifact: SkillArtifact, record: JsonObject = recordFor(artifact)) {
        val recordDirectory = Files.createDirectories(records.toPath().toAbsolutePath())
        // Make the catalog's own entries durable before replacing any active record.
        recordDirectory.parent?.let(::syncDirectory)
        val folderRoot = Files.createDirectories(folders.toPath().toAbsolutePath())
        folderRoot.parent?.let(::syncDirectory)
        val skillDirectory = Files.createDirectories(folderRoot.resolve(artifact.id))
        syncDirectory(folderRoot)
        val target = skillDirectory.resolve(artifact.digest)
        val created = !holdsRevision(target, artifact.manifest)
        if (created) {
            deleteTree(target)
            writeStaged(skillDirectory, artifact.folder, target)
        }
        val temporary = Files.createTempFile(recordDirectory, ".skill-", ".part")
        try {
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(record.toString().encodeToByteArray())
                output.fd.sync()
            }
            publish(temporary, recordDirectory.resolve("${artifact.id}.json"))
        } catch (e: Exception) {
            // The record still names the old revision; a folder made for this attempt is not referenced.
            if (created && readRecord(recordDirectory.resolve("${artifact.id}.json"))?.skill?.digest != artifact.digest) {
                runCatching { deleteTree(target) }
            }
            throw e
        } finally {
            runCatching { Files.deleteIfExists(temporary) }
        }
        // The swap committed: earlier revisions of this skill are no longer referenced. Cleanup is best-effort and must not
        // turn a committed install into a failure; the start-time sweep removes anything left.
        runCatching {
            Files.newDirectoryStream(skillDirectory).use { children ->
                for (child in children) if (child.fileName.toString() != artifact.digest) runCatching { deleteTree(child) }
            }
        }
    }

    private fun recordFor(artifact: SkillArtifact) = buildJsonObject {
        put("format", RECORD_FORMAT)
        put("id", artifact.id)
        put("digest", artifact.digest)
        artifact.packageName?.let { put("packageName", it) }
        artifact.installSource?.let { source ->
            put("installApproval", buildJsonObject {
                put("source", source)
                artifact.localDocumentName?.let { put("localDocumentName", it) }
            })
        }
    }

    /** Writes [folder] into a fresh stage beside [target], syncs every file and folder, then renames it into place. */
    private fun writeStaged(skillDirectory: Path, folder: SkillFolder, target: Path) {
        val stage = Files.createTempDirectory(skillDirectory, STAGE_PREFIX)
        try {
            val files = Files.createDirectory(stage.resolve(FILES))
            val directories = mutableSetOf(stage, files)
            for (file in folder.files) {
                val destination = files.resolve(file.path)
                Files.createDirectories(destination.parent)
                var parent = destination.parent
                while (parent != stage) {
                    directories.add(parent)
                    parent = parent.parent
                }
                write(destination) { output -> file.open().use { it.copyTo(output) } }
            }
            write(stage.resolve(MANIFEST)) { it.write(folder.manifest.serialized()) }
            // Children before parents.
            for (directory in directories.sortedByDescending { it.nameCount }) syncDirectory(directory)
            Files.move(stage, target, ATOMIC_MOVE)
            syncDirectory(skillDirectory)
        } catch (e: Exception) {
            runCatching { deleteTree(stage) }
            throw e
        }
    }

    private fun write(path: Path, content: (OutputStream) -> Unit) {
        Files.newOutputStream(path, CREATE_NEW, WRITE).use { output ->
            content(output)
            output.flush()
        }
        FileChannel.open(path, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
    }

    /** True when [target] already holds exactly this revision, so a reinstall of the active digest reuses it. */
    private fun holdsRevision(target: Path, manifest: SkillManifest): Boolean = try {
        if (!Files.isDirectory(target, NOFOLLOW_LINKS)) false
        else readManifest(target)?.digest == manifest.digest &&
            manifest.entries.all { readVerified(target.resolve(FILES).resolve(it.path), it.size, it.sha256) != null }
    } catch (_: IOException) {
        false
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

    // --- reading

    /** An active skill and the folder holding its files (`<digest>/files`). */
    private class Active(val skill: InstalledSkill, val files: Path)

    private fun readActive(): List<Active> = recordFiles().mapNotNull(::readRecord).sortedBy { it.skill.id }

    /** Regular `*.json` files of the record directory; an unreadable directory is an error, not an empty catalog. */
    private fun recordFiles(): List<Path> {
        val directory = records.toPath()
        val attributes = try {
            Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return emptyList()
        }
        if (!attributes.isDirectory) throw NotDirectoryException(directory.toString())
        return try {
            Files.newDirectoryStream(directory, "*.json").use { files ->
                files.filter { Files.readAttributes(it, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile }
            }
        } catch (e: DirectoryIteratorException) {
            throw IOException("Could not iterate the catalog at $directory", e)
        }
    }

    private fun readJson(file: Path): JsonObject? = try {
        val bytes = Files.newInputStream(file, READ, NOFOLLOW_LINKS).use { it.readBounded(MAX_RECORD_BYTES) } ?: return null
        Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
    } catch (_: NoSuchFileException) {
        null
    } catch (_: CharacterCodingException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** A format-2 record whose manifest hashes to its digest and whose SKILL.md matches the manifest; otherwise null. */
    private fun readRecord(file: Path): Active? {
        val record = readJson(file) ?: return null
        if (record.format() != RECORD_FORMAT) return null
        val id = record.string("id")?.takeIf { it == file.fileName.toString().removeSuffix(".json") && isValidId(it) } ?: return null
        val digest = record.string("digest")?.takeIf(digestPattern::matches) ?: return null
        val folder = folders.toPath().resolve(id).resolve(digest)
        return try {
            val manifest = readManifest(folder)?.takeIf { it.digest == digest } ?: return null
            val document = manifest.entry(SkillFolder.SKILL_DOCUMENT) ?: return null
            val files = folder.resolve(FILES)
            val front = SkillFrontMatter.parse(readVerified(files.resolve(document.path), document.size, document.sha256) ?: return null)
            if (front.name != id) return null
            val approval = record["installApproval"] as? JsonObject
            Active(
                InstalledSkill(
                    id, front.description, front.version, manifest,
                    packageName = record.string("packageName"),
                    installSource = approval?.string("source"),
                    localDocumentName = approval?.string("localDocumentName"),
                ),
                files,
            )
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            // Includes a SKILL.md that no longer parses.
            null
        }
    }

    private fun readManifest(folder: Path): SkillManifest? {
        val bytes = Files.newInputStream(folder.resolve(MANIFEST), READ, NOFOLLOW_LINKS).use { it.readBounded(MAX_MANIFEST_BYTES) }
        return bytes?.let(SkillManifest::parse)
    }

    /** The file's bytes when it is a regular file with exactly [size] bytes hashing to [sha256]; null otherwise. */
    private fun readVerified(path: Path, size: Long, sha256: String): ByteArray? {
        if (!Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) return null
        val bytes = Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readBounded(size) } ?: return null
        return bytes.takeIf { it.size.toLong() == size && sha256(it) == sha256 }
    }

    // --- migration from records before 6.13

    private fun migrateLegacyRecords() {
        for (file in recordFiles()) {
            val record = readJson(file) ?: continue
            if ("format" in record) continue
            val artifact = try {
                legacyArtifact(file, record)
            } catch (_: Exception) {
                null
            } ?: continue
            try {
                publishRevision(artifact)
            } catch (_: Exception) {
                // The old record stays in place and is retried at the next start.
            }
        }
    }

    /**
     * The folder a 6.12 or older record stands for, after the checks that store made: the record's ID matches its file name,
     * a `document` hashes to the recorded SHA-256, and a `package` (or pre-6.12 `cli`) archive hashes to its recorded digest
     * and holds that same SKILL.md. Any old command grant is dropped. Null for a record those checks reject.
     */
    private fun legacyArtifact(file: Path, record: JsonObject): SkillArtifact? {
        val id = record.string("id")?.takeIf { it == file.fileName.toString().removeSuffix(".json") && isValidId(it) } ?: return null
        val documentSha256 = record.string("sha256") ?: return null
        val packageKeys = listOf(PACKAGE_KEY, LEGACY_CLI_KEY).filter { it in record }
        val artifact = if (packageKeys.isEmpty()) {
            val document = record.string("document")?.encodeToByteArray(throwOnInvalidSequence = true) ?: return null
            if (sha256(document) != documentSha256) return null
            SkillArtifact.fromFolder(SkillFolder.of(listOf(SkillFile.of(SkillFolder.SKILL_DOCUMENT, document))))
        } else {
            if ("document" in record || packageKeys.size != 1) return null
            val stored = record[packageKeys.single()] as? JsonObject ?: return null
            val encoded = stored.string("archive")?.takeIf { it.length <= MAX_ENCODED_ARCHIVE_CHARS } ?: return null
            val archive = Base64.getDecoder().decode(encoded)
            if (sha256(archive) != stored.string("sha256")) return null
            val parsed = SkillArtifact.fromArchive(archive, null)
            if (parsed.packageName == null || parsed.folder.file(SkillFolder.SKILL_DOCUMENT)?.sha256 != documentSha256) return null
            // Only the record's own install approval is carried over; reading the archive here is not a local selection.
            SkillArtifact.fromFolder(parsed.folder, parsed.packageName)
        }
        if (artifact.id != id) return null
        val approval = record["installApproval"] as? JsonObject ?: return artifact
        val source = approval.string("source") ?: return null
        return artifact.withInstallApproval(source, approval.string("localDocumentName"))
    }

    // --- sweep

    /** Deletes revision folders, stages and skill folders that no format-2 record names. */
    private fun sweepUnreferencedFolders() {
        val root = folders.toPath()
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return
        val referenced = recordFiles().mapNotNull { file ->
            val record = readJson(file) ?: return@mapNotNull null
            if (record.format() != RECORD_FORMAT) return@mapNotNull null
            val id = record.string("id")?.takeIf { it == file.fileName.toString().removeSuffix(".json") } ?: return@mapNotNull null
            id to (record.string("digest") ?: return@mapNotNull null)
        }.toMap()
        val children = Files.newDirectoryStream(root).use { it.toList() }
        for (skill in children) {
            val digest = referenced[skill.fileName.toString()]
            if (digest == null || !Files.isDirectory(skill, NOFOLLOW_LINKS)) {
                runCatching { deleteTree(skill) }
                continue
            }
            val revisions = Files.newDirectoryStream(skill).use { it.toList() }
            for (revision in revisions) if (revision.fileName.toString() != digest) runCatching { deleteTree(revision) }
        }
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.format(): Int? = (get("format") as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()

    private companion object {
        const val RECORD_FORMAT = 2
        const val PLAN_FORMAT = 1
        const val PLAN = "plan.json"
        const val MANIFEST = "manifest.json"
        const val FILES = "files"
        const val STAGE_PREFIX = ".stage-"
        const val PACKAGE_KEY = "package"
        const val PLUGIN_KEY = "plugin"
        const val LEGACY_CLI_KEY = "cli"
        const val MAX_RECORD_BYTES = 4L * 1024 * 1024
        const val MAX_MANIFEST_BYTES = 2L * 1024 * 1024
        const val MAX_ENCODED_ARCHIVE_CHARS = (SkillFolder.MAX_ARCHIVE_BYTES + 2) / 3 * 4

        val digestPattern = Regex("[0-9a-f]{64}")
        private val idPattern = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")

        // Store instances in this process must not read or replace a record mid-publication.
        val publishLock = Any()

        // Guards the plans; never taken while publishLock is held, nor publishLock while this is held.
        val planLock = Any()
        private val conversationIdPattern = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")

        /** A conversation ID is one path segment under the plan root. */
        fun isValidConversationId(id: String) = conversationIdPattern.matches(id)

        fun isValidId(id: String) = id.length <= 64 && idPattern.matches(id)

        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

        /** Reads at most [limit] bytes; null when the stream holds more. */
        fun InputStream.readBounded(limit: Long): ByteArray? {
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = read(buffer)
                if (count < 0) return output.toByteArray()
                output.write(buffer, 0, count)
                if (output.size() > limit) return null
            }
        }

        /** Deletes [root] and everything under it without following links. Missing is fine. */
        fun deleteTree(root: Path) {
            if (!Files.exists(root, NOFOLLOW_LINKS)) return
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}
