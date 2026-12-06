package dev.lusalhi.lumynoid.core

import java.security.MessageDigest

/** The exact instruction document and optional offline npm package presented for installation. */
class SkillArtifact private constructor(
    val id: String,
    val version: String,
    val document: String,
    val sha256: String,
    val instructions: String,
    val cli: CliSkillPackage? = null,
    val installSource: String? = null,
    val localDocumentName: String? = null,
    val approvedOfflineCommands: List<List<String>> = emptyList(),
) {
    /** Bind an installation decision to this immutable archive, never to a future proposal. */
    fun withInstallApproval(
        source: String,
        commands: List<List<String>>,
        localDocumentName: String? = null,
    ): SkillArtifact {
        val validSource = when {
            cli == null -> source == BUNDLED_SOURCE
            source == LOCAL_SOURCE -> true
            else -> source.startsWith("https://") && source.length <= 2_048 &&
                source.none { it.isWhitespace() || it.isISOControl() }
        }
        require(validSource) { "Invalid skill install source" }
        val proposed = cli?.proposedOfflineCommands.orEmpty()
        require(commands.isEmpty() || commands == proposed) { "Approval does not match the archive" }
        val name = localDocumentName?.takeIf { source == LOCAL_SOURCE && it.isSkillDocumentName() }
        return SkillArtifact(id, version, document, sha256, instructions, cli, source, name,
            if (commands.isEmpty()) emptyList() else proposed)
    }

    companion object {
        const val BUNDLED_SOURCE = "bundled"
        const val LOCAL_SOURCE = "local-document"

        private const val MAX_INSTRUCTION_CHARS = 4_096

        private val nameLine = Regex("(?m)^name: ([a-z0-9]+(?:-[a-z0-9]+)*)\\r?$")
        private val versionLine = Regex("(?m)^metadata:\\r?\\n  version: ([A-Za-z0-9][A-Za-z0-9._+-]{0,63})\\r?$")
        private val frontMatterBoundary = Regex("(?m)^---\\r?\\n")

        fun fromNpmArchive(bytes: ByteArray): SkillArtifact {
            val (skill, cli) = CliSkillPackage.parse(bytes)
            return SkillArtifact(skill.id, skill.version, skill.document, skill.sha256, skill.instructions, cli)
        }

        /** Reads the bundled subset: a plain name and metadata.version in the document's front matter. */
        fun fromDocument(document: String): SkillArtifact {
            val opening = requireNotNull(frontMatterBoundary.find(document)?.takeIf { it.range.first == 0 }) {
                "Missing skill front matter"
            }
            val closing = requireNotNull(frontMatterBoundary.find(document, opening.range.last + 1)) {
                "Unclosed skill front matter"
            }
            val header = document.substring(opening.range.last + 1, closing.range.first)
            val id = requireNotNull(nameLine.findAll(header).singleOrNull()?.groupValues?.get(1))
            require(id.length <= 64) { "Invalid skill ID" }
            val version = requireNotNull(versionLine.findAll(header).singleOrNull()?.groupValues?.get(1))
            val bodyStart = closing.range.last + 1
            require(bodyStart < document.length) { "Missing skill instructions" }
            require(document.length - bodyStart <= MAX_INSTRUCTION_CHARS) {
                "Skill instructions exceed $MAX_INSTRUCTION_CHARS UTF-16 code units"
            }
            val instructions = document.substring(bodyStart)
            require(instructions.isNotBlank()) { "Missing skill instructions" }
            val sha256 = MessageDigest.getInstance("SHA-256")
                .digest(document.encodeToByteArray(throwOnInvalidSequence = true)).toHexString()
            return SkillArtifact(id, version, document, sha256, instructions)
        }
    }
}

interface SkillCatalog {
    /** Publish the complete approved artifact as the active revision for its ID. */
    suspend fun install(artifact: SkillArtifact)

    /** Read active, integrity-checked revisions in ascending skill ID order. */
    suspend fun active(): List<SkillArtifact>
}
