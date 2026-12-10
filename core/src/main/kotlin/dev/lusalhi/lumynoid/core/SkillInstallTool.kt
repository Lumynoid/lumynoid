package dev.lusalhi.lumynoid.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The runner-owned `skill_install` (AD-21), built per task over the conversation's stored plan: a provider can never supply it.
 * It is `PERSISTENT` only while [conversationId]'s plan holds the requested digest; anything else, including another
 * conversation's digest, is `DENIED`. The card is read from the stored plan on every call, so a plan that changes after
 * approval no longer matches the approved card. The Skills screen's install runs the same card and commit.
 */
internal class SkillInstallTool(private val plans: SkillPlanPort, private val conversationId: String) : Tool {
    override val name = NAME
    override val description =
        "Ask the user to approve installing the skill that skill_install_plan checked in this chat. Pass the \"plan\" digest " +
            "it returned. The user sees the source, revision and files on a card; nothing is installed without approval, " +
            "and nothing in the skill runs at install."
    override val inputSchema = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("plan", buildJsonObject {
                put("type", "string")
                put("pattern", "^[0-9a-f]{64}$")
            })
        })
        put("required", buildJsonArray { add(JsonPrimitive("plan")) })
        put("additionalProperties", false)
    }

    override fun assess(args: JsonObject): RiskAssessment {
        val digest = digest(args) ?: return RiskAssessment.DENIED
        return if (current()?.digest == digest) RiskAssessment.PERSISTENT else RiskAssessment.DENIED
    }

    override fun describe(args: JsonObject): UiText {
        val digest = digest(args)
        val plan = current()?.takeIf { digest != null && it.digest == digest }
            ?: return UiText(NAME, digest?.let { mapOf("plan" to JsonPrimitive(it)) }.orEmpty())
        return installDescription(plan)
    }

    /** Throws [SkillPlanChangedException] when the plan no longer holds the digest; the runner then records APPROVAL_CHANGED. */
    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome {
        val digest = digest(args) ?: return ToolOutcome("Invalid skill_install request.", succeeded = false)
        check(context.conversationId == conversationId) { "A plan belongs to its own conversation" }
        // Once a change begins, finish it even if Stop arrives during the commit.
        return withContext(NonCancellable) {
            val skill = current()?.takeIf { it.digest == digest }?.skill ?: throw SkillPlanChangedException()
            val installed = try {
                plans.installPlan(conversationId, digest)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withContext ToolOutcome("Skill installation failed. Nothing was installed.", target = skill, succeeded = false)
            }
            when (installed) {
                SkillPlanInstall.PLAN_CHANGED -> throw SkillPlanChangedException()
                SkillPlanInstall.INSTALLED -> ToolOutcome(
                    "Skill $skill installed. Read its SKILL.md with skill_read before you use it.",
                    target = skill, succeeded = true,
                )
            }
        }
    }

    private fun current(): SkillInstallPlan? = try {
        plans.plan(conversationId)
    } catch (_: Exception) {
        null
    }

    private fun digest(args: JsonObject): String? {
        if (args.keys != setOf("plan")) return null
        val value = (args["plan"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return value.takeIf(digestPattern::matches)
    }

    companion object {
        const val NAME = "skill_install"

        /** The card lists at most this many paths; the full count and the digest still cover every file. */
        const val MAX_CARD_FILES = 200
        private val digestPattern = Regex("[0-9a-f]{64}")

        fun isDigest(value: String): Boolean = digestPattern.matches(value)

        /** The one install card (AD-21): it binds the manifest digest, so a folder with other content is another card. */
        fun installDescription(plan: SkillInstallPlan): UiText = UiText(NAME, buildMap {
            val manifest = plan.manifest
            put("skill", JsonPrimitive(plan.skill))
            plan.version?.let { put("skillVersion", JsonPrimitive(it)) }
            put("source", JsonPrimitive(plan.source))
            plan.localDocumentName?.let { put("skillSourceDocument", JsonPrimitive(it)) }
            plan.commit?.let { put("skillCommit", JsonPrimitive(it)) }
            plan.packageName?.let { put("package", JsonPrimitive(it)) }
            plan.plugin?.let { origin ->
                put("skillPlugin", JsonPrimitive(origin.plugin))
                put("skillMarketplace", JsonPrimitive(origin.marketplace))
                // Stable tokens; the app shows each with its own label.
                if (origin.skippedParts.isNotEmpty()) {
                    put("skillSkippedParts", JsonPrimitive(origin.skippedParts.joinToString(",") { it.token }))
                }
            }
            put("skillRevision", JsonPrimitive(manifest.digest))
            put("skillFileCount", JsonPrimitive(manifest.entries.size))
            put("skillTotalBytes", JsonPrimitive(manifest.totalBytes))
            put("skillFiles", JsonPrimitive(manifest.entries.take(MAX_CARD_FILES).joinToString("\n") { it.path }))
        })
    }
}
