package dev.lusalhi.lumynoid.core

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    /** Process-owned bindings keyed by skill ID. A binding never falls back to the worker for another revision. */
    val financialSkills: Map<String, FinancialSkillPolicy> get() = emptyMap()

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
    fun requireUnexpired() = requireSkillApprovalUnexpired(approvalExpiresAt, elapsedMillis)
}

class SkillApprovalExpiredException internal constructor() : Exception()

internal class SkillApprovalChangedException : Exception()

internal fun requireSkillApprovalUnexpired(expiresAt: Long, elapsedMillis: () -> Long) {
    if (elapsedMillis() >= expiresAt) throw SkillApprovalExpiredException()
}

internal class SkillRunTool(
    artifacts: List<SkillArtifact>,
    private val catalog: SkillCatalog,
    private val runtime: CliSkillRuntime,
    private val context: ToolContext,
    private val input: SkillInput?,
    private val elapsedMillis: () -> Long,
) : Tool {
    private val installed = artifacts.associateBy(SkillArtifact::id)
    private val financialSkills = runtime.financialSkills
    private var successfulPreviews: MutableMap<SkillArtifact, MutableSet<FinancialSkillAction>>? = null

    override val name = "skill_run"
    override val description = "Run the declared entrypoint of an installed CLI skill with exact arguments. " +
        "Use publicInternet only if requested. A file selected by the user is read-only. Each run requires approval." +
        if (financialSkills.isEmpty()) "" else
            " For an app-managed financial skill use [\"contract-call\", \"preview\" or \"execute\", asset, amount, " +
                "destination, network] with publicInternet false. Wait for a successful preview before requesting execute."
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

    override fun assess(args: JsonObject): RiskAssessment = when (val selection = decode(args)) {
        is Selection.Cli -> RiskAssessment.EGRESS
        is Selection.Financial -> when (selection.command.operation) {
            FinancialSkillOperation.PREVIEW -> RiskAssessment.EGRESS
            FinancialSkillOperation.EXECUTE ->
                if (successfulPreviews?.get(selection.artifact)?.contains(selection.command.action) == true) {
                    RiskAssessment.FINANCIAL
                } else RiskAssessment.DENIED
        }
        null -> RiskAssessment.DENIED
    }

    override fun describe(args: JsonObject): UiText {
        val selection = decode(args) ?: return UiText(name)
        val artifact = selection.artifact
        val cli = checkNotNull(artifact.cli)
        val key = when (selection) {
            is Selection.Cli -> name
            is Selection.Financial -> when (selection.command.operation) {
                FinancialSkillOperation.PREVIEW -> "skill_financial_preview"
                FinancialSkillOperation.EXECUTE -> "skill_financial_execute"
            }
        }
        return UiText(key, buildMap {
            put("skill", JsonPrimitive(artifact.id))
            put("skillVersion", JsonPrimitive(artifact.version))
            put("skillSha256", JsonPrimitive(artifact.sha256))
            put("skillArchiveSha256", JsonPrimitive(cli.sha256))
            when (selection) {
                is Selection.Cli -> {
                    val command = JsonArray(listOf(JsonPrimitive("node"), JsonPrimitive(cli.entrypoint)) + selection.arguments)
                    put("skillCommand", JsonPrimitive(command.toString()))
                    put("skillInternet", JsonPrimitive(selection.internet))
                    input?.let {
                        put("skillInput", JsonPrimitive(it.name))
                        put("skillInputSha256", JsonPrimitive(it.sha256))
                    }
                }
                is Selection.Financial -> with(selection.command.action) {
                    put("financialAsset", JsonPrimitive(asset))
                    put("financialAmount", JsonPrimitive(amount))
                    put("financialDestination", JsonPrimitive(destination))
                    put("financialNetwork", JsonPrimitive(network))
                }
            }
        })
    }

    override suspend fun execute(args: JsonObject, context: ToolContext): ToolOutcome =
        error("The actual approval deadline is required to run a CLI skill")

    suspend fun hasActiveRevision(args: JsonObject): Boolean =
        decode(args)?.let { hasActiveRevision(it.artifact) } == true

    private suspend fun hasActiveRevision(artifact: SkillArtifact): Boolean {
        val current = catalog.active().firstOrNull { it.id == artifact.id } ?: return false
        return current.version == artifact.version && current.sha256 == artifact.sha256 &&
            current.cli?.sha256 == checkNotNull(artifact.cli).sha256
    }

    suspend fun executeApproved(args: JsonObject, context: ToolContext, approvalDeadline: Long): ToolOutcome {
        check(context == this.context)
        val selection = decode(args) ?: throw SkillApprovalChangedException()
        val artifact = selection.artifact
        val cli = checkNotNull(artifact.cli)
        if (!hasActiveRevision(artifact)) throw SkillApprovalChangedException()
        val outcome = when (selection) {
            is Selection.Cli -> {
                val invocation = CliSkillInvocation(cli, selection.arguments.map(JsonPrimitive::content), input,
                    selection.internet, approvalDeadline, elapsedMillis)
                invocation.requireUnexpired()
                runtime.run(invocation)
            }
            is Selection.Financial -> dispatchFinancial(selection, approvalDeadline)
        }
        return outcome.copy(target = artifact.id)
    }

    private suspend fun dispatchFinancial(selection: Selection.Financial, deadline: Long): ToolOutcome {
        val command = selection.command
        val action = command.action
        val isPreview = command.operation == FinancialSkillOperation.PREVIEW
        val call = FinancialSkillCall(command.operation, action, deadline, elapsedMillis)
        currentCoroutineContext().ensureActive()
        call.requireUnexpired()
        // The retained Tool belongs to one task. Consume before dispatch, even if the result is lost.
        val hadPreview = successfulPreviews?.get(selection.artifact)?.remove(action) == true
        if (!isPreview && !hadPreview) throw SkillApprovalChangedException()
        val outcome = selection.policy.dispatch(call)
        if (isPreview && outcome.succeeded == true) {
            val previews = successfulPreviews ?: HashMap<SkillArtifact, MutableSet<FinancialSkillAction>>()
                .also { successfulPreviews = it }
            previews.getOrPut(selection.artifact) { HashSet() }.add(action)
        }
        return outcome
    }

    private sealed interface Selection {
        val artifact: SkillArtifact

        class Cli(
            override val artifact: SkillArtifact,
            val arguments: List<JsonPrimitive>,
            val internet: Boolean,
        ) : Selection

        class Financial(
            override val artifact: SkillArtifact,
            val policy: FinancialSkillPolicy,
            val command: FinancialCommand,
        ) : Selection
    }

    private fun decode(args: JsonObject): Selection? {
        if (args.size != 3) return null
        val id = (args["skill"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val artifact = installed[id] ?: return null
        val internet = (args["publicInternet"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: return null
        val argv = args["args"] as? JsonArray ?: return null
        val financial = financialSkills[id]
        if (financial != null) {
            if (internet || artifact.cli?.sha256 != financial.archiveSha256) return null
            val command = FinancialCommand.parse(argv) ?: return null
            return Selection.Financial(artifact, financial, command)
        }
        if (FinancialCommand.isReserved(argv)) return null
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
        return Selection.Cli(artifact, strings, internet)
    }

    private companion object {
        const val MAX_ARGS = 16
        const val MAX_ARG_CHARS = 1024
    }
}

private fun Char.isVisible(): Boolean = !isISOControl() && Character.getType(this) != Character.FORMAT.toInt()
