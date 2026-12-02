package dev.lusalhi.lumynoid.core

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One user-selected file, snapshotted before submission. Its URI and bytes are not model inputs. */
class SkillInput private constructor(val name: String, val sha256: String, private val bytes: ByteArray) {
    fun open(): InputStream = ByteArrayInputStream(bytes)

    companion object {
        const val MAX_BYTES = 1024 * 1024

        fun snapshot(name: String, content: ByteArray): SkillInput {
            require(name.length in 1..160 && name.none { it == '/' || it == '\\' || !it.isVisible() })
            require(content.size <= MAX_BYTES)
            val bytes = content.copyOf()
            return SkillInput(name, MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(), bytes)
        }
    }
}

/** Receives only requests admitted by the app-owned installer or the runner's approval gate. */
interface CliSkillRuntime {
    val available: Boolean
    suspend fun verifyInstall(packageRevision: CliSkillPackage)
    suspend fun run(invocation: CliSkillInvocation): ToolOutcome
}

class CliSkillInvocation internal constructor(
    val packageRevision: CliSkillPackage,
    val args: List<String>,
    val input: SkillInput?,
    val publicInternet: Boolean,
    private val approvalExpiresAt: Long,
    private val elapsedMillis: () -> Long,
) {
    fun requireUnexpired() {
        if (elapsedMillis() >= approvalExpiresAt) throw SkillApprovalExpiredException()
    }
}

class SkillApprovalExpiredException internal constructor() : Exception()

internal class SkillRevisionChangedException : Exception()

internal class SkillRunTool(
    artifacts: List<SkillArtifact>,
    private val catalog: SkillCatalog,
    private val runtime: CliSkillRuntime,
    private val context: ToolContext,
    private val input: SkillInput?,
    private val elapsedMillis: () -> Long,
) : Tool {
    private val installed = artifacts.associateBy(SkillArtifact::id)
    override val name = "skill_run"
    override val description = "Run the declared entrypoint of an installed CLI skill with exact arguments. " +
        "Use publicInternet only if requested. A file selected by the user is read-only. Each run requires approval."
    override val inputSchema = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        put("required", JsonArray(listOf("skill", "args", "publicInternet").map(::JsonPrimitive)))
        put("properties", buildJsonObject {
            put("skill", buildJsonObject {
                put("type", "string")
                put("enum", JsonArray(artifacts.map { JsonPrimitive(it.id) }))
            })
            put("args", buildJsonObject {
                put("type", "array")
                put("maxItems", MAX_ARGS)
                put("items", buildJsonObject { put("type", "string"); put("maxLength", MAX_ARG_CHARS) })
            })
            put("publicInternet", buildJsonObject { put("type", "boolean") })
        })
    }

    override fun assess(args: JsonObject): RiskAssessment =
        if (decode(args) == null) RiskAssessment.DENIED else RiskAssessment.EGRESS

    override fun describe(args: JsonObject): UiText {
        val (artifact, argv, internet) = decode(args) ?: return UiText(name)
        val cli = checkNotNull(artifact.cli)
        val command = JsonArray(listOf(JsonPrimitive("node"), JsonPrimitive(cli.entrypoint)) + argv)
        return UiText(name, buildMap {
            put("skill", JsonPrimitive(artifact.id))
            put("skillVersion", JsonPrimitive(artifact.version))
            put("skillSha256", JsonPrimitive(artifact.sha256))
            put("skillArchiveSha256", JsonPrimitive(cli.sha256))
            put("skillCommand", JsonPrimitive(command.toString()))
            put("skillInternet", JsonPrimitive(internet))
            input?.let {
                put("skillInput", JsonPrimitive(it.name))
                put("skillInputSha256", JsonPrimitive(it.sha256))
            }
        })
    }

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome =
        error("The actual approval deadline is required to run a CLI skill")

    suspend fun executeApproved(args: JsonObject, context: ToolContext, approvalDeadline: Long): ToolOutcome {
        check(context == this.context)
        val (artifact, argv, internet) = checkNotNull(decode(args))
        val cli = checkNotNull(artifact.cli)
        val current = catalog.active().firstOrNull { it.id == artifact.id }
        if (current == null || current.version != artifact.version || current.sha256 != artifact.sha256 ||
            current.cli?.sha256 != cli.sha256
        ) {
            throw SkillRevisionChangedException()
        }
        val invocation = CliSkillInvocation(cli, argv.map(JsonPrimitive::content), input, internet, approvalDeadline, elapsedMillis)
        invocation.requireUnexpired()
        return runtime.run(invocation).copy(target = artifact.id)
    }

    private data class Selection(val artifact: SkillArtifact, val arguments: List<JsonPrimitive>, val internet: Boolean)

    private fun decode(args: JsonObject): Selection? {
        if (args.size != 3) return null
        val id = (args["skill"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val artifact = installed[id] ?: return null
        val internet = (args["publicInternet"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: return null
        val argv = args["args"] as? JsonArray ?: return null
        if (argv.size > MAX_ARGS) return null
        val strings = ArrayList<JsonPrimitive>(argv.size)
        var chars = 0
        for (value in argv) {
            val arg = (value as? JsonPrimitive)?.takeIf { it.isString } ?: return null
            if (arg.content.length > MAX_ARG_CHARS || arg.content.any { !it.isVisible() }) return null
            chars += arg.content.length
            if (chars > MAX_ARG_CHARS) return null
            strings.add(arg)
        }
        return Selection(artifact, strings, internet)
    }

    private companion object {
        const val MAX_ARGS = 16
        const val MAX_ARG_CHARS = 1024
    }
}

private fun Char.isVisible(): Boolean = !isISOControl() && Character.getType(this) != Character.FORMAT.toInt()
