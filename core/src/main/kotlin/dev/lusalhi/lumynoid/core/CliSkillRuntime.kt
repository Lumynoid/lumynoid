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
            require(name.isSkillDocumentName())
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
    val accounts: SkillAccounts? get() = null

    suspend fun verifyInstall(packageRevision: CliSkillPackage)
    suspend fun run(invocation: CliSkillInvocation): ToolOutcome
}

class CliSkillInvocation internal constructor(
    val packageRevision: CliSkillPackage,
    val args: List<String>,
    val input: SkillInput?,
    val publicInternet: Boolean,
    private val approvalExpiresAt: Long?,
    private val elapsedMillis: () -> Long,
) {
    fun requireUnexpired() {
        approvalExpiresAt?.let { requireSkillApprovalUnexpired(it, elapsedMillis) }
    }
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
    private val accounts = runtime.accounts
    private var successfulPreviews: MutableMap<SkillArtifact, MutableSet<FinancialSkillAction>>? = null

    override val name = "skill_run"
    override val description = "Run the declared entrypoint of an installed CLI skill with exact arguments. " +
        "Use publicInternet only if requested. A file selected by the user is read-only. " +
        "Only commands approved during installation can run offline without another approval." +
        (if (financialSkills.isEmpty()) "" else
            " For an app-managed financial skill use [\"contract-call\", \"preview\" or \"execute\", asset, amount, " +
                "destination, network] with publicInternet false. Wait for a successful preview before requesting execute.") +
        (if (accounts?.registrations.isNullOrEmpty()) "" else
            " Paired account reads use [\"account\", \"status\" or \"access\"] with publicInternet false.")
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
                put("maxItems", MAX_SKILL_ARGS)
                put("items", buildJsonObject { put("type", "string"); put("maxLength", MAX_SKILL_ARG_CHARS) })
            })
            put("publicInternet", buildJsonObject { put("type", "boolean") })
        })
    }

    override fun assess(args: JsonObject): RiskAssessment = when (val selection = decode(args)) {
        is Selection.Cli -> if (selection.reusable) RiskAssessment.READ_ONLY else RiskAssessment.EGRESS
        is Selection.Account -> if (accounts?.hasSession(selection.policy, selection.read) == true) {
            RiskAssessment.READ_ONLY
        } else RiskAssessment.DENIED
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
            is Selection.Account -> "skill_account_read"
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
                    val command = JsonArray((listOf("node", cli.entrypoint) + selection.arguments).map(::JsonPrimitive))
                    put("skillCommand", JsonPrimitive(command.toString()))
                    put("skillInternet", JsonPrimitive(selection.internet))
                    input?.let {
                        put("skillInput", JsonPrimitive(it.name))
                        put("skillInputSha256", JsonPrimitive(it.sha256))
                    }
                }
                is Selection.Account -> {
                    put("operation", JsonPrimitive(selection.read.command))
                    put("destination", JsonPrimitive(checkNotNull(selection.policy.destinations[selection.read])))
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
        executeWithApproval(args, context, approvalDeadline = null)

    suspend fun hasActiveRevision(args: JsonObject): Boolean =
        decode(args)?.let { activeRevision(it.artifact) } != null

    private suspend fun activeRevision(artifact: SkillArtifact): SkillArtifact? =
        catalog.active().firstOrNull {
            it.id == artifact.id && it.version == artifact.version && it.sha256 == artifact.sha256 &&
                it.cli?.sha256 == checkNotNull(artifact.cli).sha256
        }

    suspend fun executeWithApproval(args: JsonObject, context: ToolContext, approvalDeadline: Long?): ToolOutcome {
        check(context == this.context)
        val selection = decode(args) ?: throw SkillApprovalChangedException()
        val artifact = selection.artifact
        val cli = checkNotNull(artifact.cli)
        val active = activeRevision(artifact) ?: throw SkillApprovalChangedException()
        val outcome = when (selection) {
            is Selection.Cli -> {
                if (approvalDeadline == null && (!selection.reusable || selection.arguments !in active.approvedOfflineCommands)) {
                    throw SkillApprovalChangedException()
                }
                val invocation = CliSkillInvocation(cli, selection.arguments, input, selection.internet,
                    approvalDeadline, elapsedMillis)
                invocation.requireUnexpired()
                runtime.run(invocation)
            }
            is Selection.Account -> {
                val access = accounts ?: throw SkillApprovalChangedException()
                if (!access.hasSession(selection.policy, selection.read)) throw SkillApprovalChangedException()
                val value = access.read(selection.policy, selection.read)
                if (value == null) ToolOutcome("The account read did not complete.", succeeded = false)
                else ToolOutcome(
                    buildJsonObject { put(selection.read.resultField, value) }.toString(),
                    succeeded = true,
                )
            }
            is Selection.Financial -> dispatchFinancial(selection, checkNotNull(approvalDeadline))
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
            val arguments: List<String>,
            val internet: Boolean,
            val reusable: Boolean,
        ) : Selection

        class Account(
            override val artifact: SkillArtifact,
            val policy: SkillAccountPolicy,
            val read: SkillAccountRead,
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
        if (isAccountCommand(argv)) {
            val policy = accounts?.registrations?.get(id) ?: return null
            if (internet || input != null || artifact.cli?.sha256 != policy.archiveSha256) return null
            val read = argv.accountRead()?.takeIf { it in policy.destinations } ?: return null
            return Selection.Account(artifact, policy, read)
        }
        val strings = argv.skillArguments() ?: return null
        return Selection.Cli(artifact, strings, internet, !internet && input == null && strings in artifact.approvedOfflineCommands)
    }
}

private const val MAX_SKILL_ARGS = 16
private const val MAX_SKILL_ARG_CHARS = 1024

internal fun JsonArray.skillArguments(): List<String>? {
    if (size > MAX_SKILL_ARGS) return null
    val strings = ArrayList<String>(size)
    var chars = 0
    for (value in this) {
        val arg = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (arg.length > MAX_SKILL_ARG_CHARS - chars || !arg.hasVisibleScalars()) return null
        chars += arg.length
        strings.add(arg)
    }
    return strings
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
