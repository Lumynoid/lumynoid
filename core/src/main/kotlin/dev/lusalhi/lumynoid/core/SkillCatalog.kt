package dev.lusalhi.lumynoid.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.InputStream
import java.nio.charset.CharacterCodingException

/**
 * A whole Agent Skills folder presented for installation (AD-21): the checked [folder], the `SKILL.md` front matter (`name`
 * as [id], optional [description] and `metadata.version`), the npm package name when it came from npm, and where it came from.
 * The approval card binds [digest]; nothing in the folder runs at install time.
 */
class SkillArtifact private constructor(
    val id: String,
    val description: String?,
    val version: String?,
    val folder: SkillFolder,
    val packageName: String? = null,
    val installSource: String? = null,
    val localDocumentName: String? = null,
) {
    val digest: String get() = folder.digest
    val manifest: SkillManifest get() = folder.manifest

    /** Bind an installation decision to this immutable folder and the place it came from. */
    fun withInstallApproval(source: String, localDocumentName: String? = null): SkillArtifact {
        require(isValidSource(source)) { "Invalid skill install source" }
        val name = localDocumentName?.takeIf { source == LOCAL_SOURCE && it.isSkillDocumentName() }
        return SkillArtifact(id, description, version, folder, packageName, source, name)
    }

    companion object {
        /** Skills installed from the app's own bundle before 6.13; kept so their records and cards still read. */
        const val BUNDLED_SOURCE = "bundled"
        const val LOCAL_SOURCE = "local-document"
        const val MAX_DESCRIPTION_CHARS = 1_024
        const val MAX_SOURCE_CHARS = 2_048

        /** Local, bundled, or an HTTPS address of at most [MAX_SOURCE_CHARS] without whitespace or control characters. */
        fun isValidSource(source: String): Boolean = source == LOCAL_SOURCE || source == BUNDLED_SOURCE ||
            (source.startsWith("https://") && source.length <= MAX_SOURCE_CHARS &&
                source.none { it.isWhitespace() || it.isISOControl() })

        /**
         * Reads a zip, `.skill` or npm archive: one the user picked, or one downloaded from a link. The result is bound to
         * [LOCAL_SOURCE]; a caller with another source, such as a download, binds its own with [withInstallApproval].
         * [fileName] is the picked file's display name, shown on the card; null for a download or a migrated record. Throws
         * [SkillArchiveRejected] with a readable reason before any card exists.
         */
        fun fromArchive(bytes: ByteArray, fileName: String?): SkillArtifact {
            val archive = SkillArchiveReader.read(bytes)
            val packageName = if (archive.format == SkillArchiveFormat.NPM) npmPackageName(archive.folder) else null
            return fromFolder(archive.folder, packageName).withInstallApproval(LOCAL_SOURCE, fileName)
        }

        /** A folder that already passed the archive checks: a staged plan, a migrated pre-6.13 record or a repository folder. */
        fun fromFolder(folder: SkillFolder, packageName: String? = null): SkillArtifact {
            val document = checkNotNull(folder.file(SkillFolder.SKILL_DOCUMENT)).open().use { it.readBytes() }
            val front = SkillFrontMatter.parse(document)
            return SkillArtifact(front.name, front.description, front.version, folder, packageName)
        }

        private fun npmPackageName(folder: SkillFolder): String {
            val file = folder.file("package.json") ?: reject(SkillArchiveRejection.INVALID_PACKAGE_JSON, "Missing package.json")
            val manifest = try {
                Json.parseToJsonElement(file.open().use { it.readBytes() }.decodeToString(throwOnInvalidSequence = true))
                    as? JsonObject
            } catch (_: SerializationException) {
                null
            } catch (_: CharacterCodingException) {
                null
            }
            val name = (manifest?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (name == null || name.length > 214 || !npmName.matches(name)) reject(SkillArchiveRejection.INVALID_PACKAGE_JSON)
            return name
        }

        private const val NPM_COMPONENT = "[a-z0-9][a-z0-9._-]*"
        private val npmName = Regex("(?:@$NPM_COMPONENT/)?$NPM_COMPONENT")
    }
}

/** The fields Lumynoid reads from `SKILL.md`. Unknown keys such as `license` or `allowed-tools` are ignored. */
class SkillFrontMatter private constructor(val name: String, val description: String?, val version: String?) {
    companion object {
        private val kebab = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")

        /** A skill name or ID: lowercase words joined by single hyphens, at most 64 characters. */
        fun isValidName(id: String): Boolean = id.length <= 64 && kebab.matches(id)

        private val versionPattern = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")

        /**
         * Parses the YAML front matter subset skills use: top-level `key: value` lines with plain, single- or double-quoted
         * and `|`/`>` block scalars, plus one nested level for `metadata`. A missing or invalid `name`, an over-long
         * `description` or front matter that cannot be read rejects the folder as [SkillArchiveRejection.INVALID_SKILL_MD].
         */
        fun parse(document: ByteArray): SkillFrontMatter {
            val text = try {
                document.decodeToString(throwOnInvalidSequence = true).removePrefix("﻿")
            } catch (_: CharacterCodingException) {
                invalid("SKILL.md is not UTF-8")
            }
            val lines = text.split('\n').map { it.removeSuffix("\r") }
            if (lines.firstOrNull()?.trimEnd() != "---") invalid("Missing front matter")
            val end = (1 until lines.size).firstOrNull { lines[it].trimEnd() == "---" || lines[it].trimEnd() == "..." }
                ?: invalid("Unclosed front matter")
            val fields = YamlBlock(lines.subList(1, end)).mapping()
            val name = (fields["name"] as? Yaml.Scalar)?.text?.trim()
            if (name == null || !isValidName(name)) invalid("Invalid name")
            val description = when (val value = fields["description"]) {
                null -> null
                is Yaml.Scalar -> value.text.trim().ifEmpty { null }
                is Yaml.Nested -> invalid("Invalid description")
            }
            if (description != null && description.length > SkillArtifact.MAX_DESCRIPTION_CHARS) invalid("Description too long")
            // Only `metadata.version` is read; nested values of other keys (lists, maps) are never parsed.
            val metadata = try {
                (fields["metadata"] as? Yaml.Nested)?.let { YamlBlock(it.lines).mapping() }
            } catch (_: SkillArchiveRejected) {
                null
            }
            val version = (metadata?.get("version") as? Yaml.Scalar)?.text?.trim()?.takeIf { versionPattern.matches(it) }
            return SkillFrontMatter(name, description, version)
        }

        private fun invalid(detail: String): Nothing = reject(SkillArchiveRejection.INVALID_SKILL_MD, detail)
    }

    private sealed interface Yaml {
        class Scalar(val text: String) : Yaml

        /** Indented lines under a key, already dedented; parsed only for the keys Lumynoid reads. */
        class Nested(val lines: List<String>) : Yaml
    }

    /** Lines of one mapping level, already stripped of the parent's indentation. */
    private class YamlBlock(private val lines: List<String>) {
        fun mapping(): Map<String, Yaml> {
            val fields = LinkedHashMap<String, Yaml>()
            var index = 0
            while (index < lines.size) {
                val line = lines[index]
                if (line.isBlank() || line.trimStart().startsWith("#")) {
                    index++
                    continue
                }
                if (line[0] == ' ' || line[0] == '\t') invalid("Unexpected indentation")
                val match = keyLine.matchEntire(line) ?: invalid("Not a key: value line")
                val key = match.groupValues[1]
                val rest = match.groupValues[2].trim()
                index++
                val start = index
                while (index < lines.size && (lines[index].isBlank() || lines[index][0] == ' ' || lines[index][0] == '\t')) index++
                val nested = lines.subList(start, index)
                if (fields.put(key, value(rest, nested)) != null) invalid("Duplicate key $key")
            }
            return fields
        }

        private fun value(rest: String, nested: List<String>): Yaml {
            val content = nested.dropLastWhile { it.isBlank() }
            return when {
                rest.isEmpty() || rest.startsWith("#") ->
                    if (content.isEmpty()) Yaml.Scalar("") else Yaml.Nested(dedent(content))
                rest[0] == '|' || rest[0] == '>' -> {
                    val body = dedent(content)
                    Yaml.Scalar(if (rest[0] == '|') body.joinToString("\n") else fold(body))
                }
                rest[0] == '"' -> Yaml.Scalar(doubleQuoted(fold(listOf(rest) + content.map { it.trim() })))
                rest[0] == '\'' -> Yaml.Scalar(singleQuoted(fold(listOf(rest) + content.map { it.trim() })))
                else -> Yaml.Scalar(fold(listOf(stripComment(rest)) + content.map { stripComment(it.trim()) }))
            }
        }

        private fun dedent(content: List<String>): List<String> {
            // An empty block (`description: |` with no lines under it) has nothing to dedent.
            val indent = content.filter { it.isNotBlank() }.minOfOrNull { line -> line.takeWhile { it == ' ' || it == '\t' }.length } ?: 0
            return content.map { if (it.isBlank()) "" else it.substring(indent) }
        }

        /** YAML folding: single line breaks become spaces, blank lines become line breaks. */
        private fun fold(lines: List<String>): String = buildString {
            var pendingBreaks = 0
            for (line in lines) {
                if (line.isBlank()) {
                    pendingBreaks++
                    continue
                }
                if (isNotEmpty()) append(if (pendingBreaks > 0) "\n".repeat(pendingBreaks) else " ")
                pendingBreaks = 0
                append(line)
            }
        }

        private fun stripComment(text: String): String {
            val at = text.indexOf(" #")
            return (if (at >= 0) text.substring(0, at) else text).trimEnd()
        }

        private fun doubleQuoted(text: String): String {
            val out = StringBuilder()
            var index = 1
            while (index < text.length) {
                val char = text[index++]
                when (char) {
                    '"' -> {
                        if (stripComment(text.substring(index)).isNotBlank()) invalid("Text after a quoted value")
                        return out.toString()
                    }
                    '\\' -> {
                        if (index >= text.length) break
                        when (val escape = text[index++]) {
                            'n' -> out.append('\n')
                            't' -> out.append('\t')
                            '"', '\\', '/', ' ' -> out.append(escape)
                            'u' -> {
                                if (index + 4 > text.length) invalid("Bad escape")
                                out.append(text.substring(index, index + 4).toIntOrNull(16)?.toChar() ?: invalid("Bad escape"))
                                index += 4
                            }
                            else -> invalid("Bad escape")
                        }
                    }
                    else -> out.append(char)
                }
            }
            invalid("Unclosed quoted value")
        }

        private fun singleQuoted(text: String): String {
            val out = StringBuilder()
            var index = 1
            while (index < text.length) {
                val char = text[index++]
                if (char != '\'') {
                    out.append(char)
                } else if (index < text.length && text[index] == '\'') {
                    out.append('\'')
                    index++
                } else {
                    if (stripComment(text.substring(index)).isNotBlank()) invalid("Text after a quoted value")
                    return out.toString()
                }
            }
            invalid("Unclosed quoted value")
        }

        private companion object {
            val keyLine = Regex("([A-Za-z0-9_][A-Za-z0-9_.-]*)[ \t]*:(?:[ \t]+(.*)|)")
        }
    }
}

/** An installed, active revision as the catalog lists it, without its file contents. */
class InstalledSkill(
    val id: String,
    val description: String?,
    val version: String?,
    val manifest: SkillManifest,
    val packageName: String? = null,
    val installSource: String? = null,
    val localDocumentName: String? = null,
) {
    val digest: String get() = manifest.digest
}

/** The outcome of reading one file of an installed skill's immutable copy. */
sealed interface SkillFileRead {
    class Found(val bytes: ByteArray) : SkillFileRead
    data object SkillNotInstalled : SkillFileRead
    data object NotListed : SkillFileRead

    /** The stored bytes no longer match the approved manifest. */
    data object Corrupt : SkillFileRead
}

/** The skill owner's catalog (AD-5, AD-21): approved revisions stored as immutable copies with their manifests. */
interface SkillCatalog {
    /** Publish the complete approved folder as the active revision for its ID. */
    suspend fun install(artifact: SkillArtifact)

    /** Active, integrity-checked revisions in ascending skill ID order. */
    suspend fun active(): List<InstalledSkill>

    /** Remove the skill's record and immutable copy. Removing a skill that is not installed does nothing. */
    suspend fun remove(id: String)

    /** One file of the active revision, after checking it against the manifest. */
    suspend fun read(id: String, path: String): SkillFileRead
}

/**
 * One conversation's stored install plan (AD-21): the checked folder that `skill_install_plan` or the Skills screen staged,
 * with the concrete source it came from. The `skill_install` card is built from this record alone, and an install publishes
 * exactly [digest] from the staged files.
 */
class SkillInstallPlan(
    val conversationId: String,
    val skill: String,
    val version: String?,
    val packageName: String?,
    /** [SkillArtifact.LOCAL_SOURCE] or the HTTPS source; a GitHub folder is pinned to [commit] in its URL. */
    val source: String,
    val localDocumentName: String?,
    /** The GitHub commit SHA the folder was read at; null for archives. */
    val commit: String?,
    val manifest: SkillManifest,
    /** The Claude marketplace plugin the folder was picked from (6.15); null for any other locator. */
    val plugin: SkillPluginOrigin? = null,
) {
    val digest: String get() = manifest.digest

    companion object {
        private val commitPattern = Regex("[0-9a-f]{40}")

        fun isCommit(value: String): Boolean = commitPattern.matches(value)
    }
}

/** The plugin parts a marketplace install never installs or runs (6.15): only the skill folder is installed. */
enum class SkillPluginPart(val token: String) {
    COMMANDS("commands"),
    AGENTS("agents"),
    HOOKS("hooks"),
    MCP_SERVERS("mcp_servers"),
    LSP_SERVERS("lsp_servers"),
    OUTPUT_STYLES("output_styles"),
    ;

    companion object {
        fun ofToken(token: String): SkillPluginPart? = entries.firstOrNull { it.token == token }
    }
}

/**
 * Where a marketplace skill came from (AD-21, 6.15): the marketplace's and the plugin's names, which are the author's data,
 * and the parts of that plugin that are not installed, in [SkillPluginPart] order. Names are bounded and free of control
 * characters; anything else is refused.
 */
class SkillPluginOrigin(val marketplace: String, val plugin: String, skippedParts: Collection<SkillPluginPart>) {
    val skippedParts: List<SkillPluginPart> = SkillPluginPart.entries.filter { it in skippedParts }

    init {
        require(isValidName(marketplace) && isValidName(plugin)) { "Invalid plugin origin" }
    }

    override fun equals(other: Any?) = other is SkillPluginOrigin &&
        other.marketplace == marketplace && other.plugin == plugin && other.skippedParts == skippedParts

    override fun hashCode() = (marketplace.hashCode() * 31 + plugin.hashCode()) * 31 + skippedParts.hashCode()

    override fun toString() = "SkillPluginOrigin($marketplace, $plugin, $skippedParts)"

    companion object {
        const val MAX_NAME_CHARS = 128

        fun isValidName(name: String): Boolean =
            name.length in 1..MAX_NAME_CHARS && name.isNotBlank() && name.none { it.isISOControl() } && name.hasVisibleScalars()
    }
}

/** What [SkillPlanPort.installPlan] did. */
enum class SkillPlanInstall {
    INSTALLED,

    /** The plan is gone or no longer holds the approved digest, so nothing was installed (AD-21). */
    PLAN_CHANGED,
}

/** Thrown by the `skill_install` tool to the runner, never across a port: the runner records APPROVAL_CHANGED. */
class SkillPlanChangedException : Exception("The stored skill plan changed")

/**
 * The skill owner's install plans (AD-5, AD-21): at most one per conversation, and a new plan replaces the old one. Only the
 * conversation that staged a plan can install it.
 */
interface SkillPlanPort {
    /**
     * Stores [artifact] as [conversationId]'s plan, bound to [source] and, for a GitHub folder, [commit]; [plugin] records the
     * marketplace plugin it was picked from.
     */
    suspend fun stage(
        conversationId: String,
        artifact: SkillArtifact,
        source: String,
        commit: String? = null,
        plugin: SkillPluginOrigin? = null,
    ): SkillInstallPlan

    /** The conversation's current plan, read from storage on every call; null when there is none or it cannot be read. */
    fun plan(conversationId: String): SkillInstallPlan?

    /**
     * Publishes the conversation's plan into the catalog after checking every staged file against its manifest, then drops
     * the plan. Returns [SkillPlanInstall.PLAN_CHANGED], installing nothing, when the plan is gone or no longer holds [digest].
     */
    suspend fun installPlan(conversationId: String, digest: String): SkillPlanInstall

    /** Removes the conversation's plan, if any; part of deleting the conversation. */
    suspend fun deletePlan(conversationId: String)

    /** Lists the plans first, then removes those whose conversation [liveConversationIds] does not hold. Best effort. */
    suspend fun sweepPlans(liveConversationIds: suspend () -> Set<String>)
}

/** One installed skill's immutable copy, for building per-task working copies in `:userland` (AD-21). */
class SkillFolderSnapshot(val id: String, val manifest: SkillManifest, private val opener: (String) -> InputStream) {
    /** Opens a file listed in [manifest]; the caller checks size and hash while it copies. */
    fun open(path: String): InputStream = opener(path)
}

/** Read access to the installed folders, implemented by the skill owner. Never bound into PRoot directly. */
fun interface SkillFolderPort {
    suspend fun installed(): List<SkillFolderSnapshot>
}

internal fun String.isSkillDocumentName(): Boolean =
    length in 1..160 && '/' !in this && '\\' !in this && hasVisibleScalars()

private fun String.hasVisibleScalars(): Boolean {
    var index = 0
    while (index < length) {
        val codePoint = codePointAt(index)
        if (codePoint in 0xD800..0xDFFF || Character.isISOControl(codePoint) ||
            Character.getType(codePoint) == Character.FORMAT.toInt()
        ) return false
        index += Character.charCount(codePoint)
    }
    return true
}
