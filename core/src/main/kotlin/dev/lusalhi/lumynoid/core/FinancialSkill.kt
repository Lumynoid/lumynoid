package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** App-owned operations for one exact, installed archive. Untrusted workers never receive this policy. */
class FinancialSkillPolicy(
    val archiveSha256: String,
    internal val dispatch: suspend (FinancialSkillCall) -> ToolOutcome,
)

enum class FinancialSkillOperation { PREVIEW, EXECUTE }

@ConsistentCopyVisibility
data class FinancialSkillAction internal constructor(
    val asset: String,
    val amount: String,
    val destination: String,
    val network: String,
)

/** Authorized by the runner, never deserialized from a model reply or an audit event. */
class FinancialSkillCall internal constructor(
    val operation: FinancialSkillOperation,
    val action: FinancialSkillAction,
    private val expiresAt: Long,
    private val elapsedMillis: () -> Long,
) {
    /** Check immediately before sending the single request, including after any suspending preparation. */
    fun requireUnexpired() = requireSkillApprovalUnexpired(expiresAt, elapsedMillis)
}

internal class FinancialCommand(val operation: FinancialSkillOperation, val action: FinancialSkillAction) {
    companion object {
        private val family = JsonPrimitive("contract-call")
        private val decimal = Regex("""(?:0|[1-9][0-9]*)(?:\.[0-9]+)?""")

        fun isReserved(args: JsonArray): Boolean = args.firstOrNull() == family

        fun parse(args: JsonArray): FinancialCommand? {
            if (args.size != 6 || !isReserved(args)) return null
            val operation = when (args.string(1)) {
                "preview" -> FinancialSkillOperation.PREVIEW
                "execute" -> FinancialSkillOperation.EXECUTE
                else -> return null
            }
            val asset = args.field(2, 64) ?: return null
            val amount = args.field(3, 40)?.takeIf { decimal.matches(it) && it.any { char -> char in '1'..'9' } }
                ?: return null
            val destination = args.field(4, 160) ?: return null
            val network = args.field(5, 64) ?: return null
            // Keep the original decimal spelling and argument bytes; do not normalize between the two operations.
            return FinancialCommand(operation, FinancialSkillAction(asset, amount, destination, network))
        }

        private fun JsonArray.field(index: Int, max: Int): String? =
            string(index)?.takeIf { it.length in 1..max && it.all { char -> char in '!'..'~' } }

        private fun JsonArray.string(index: Int): String? =
            (get(index) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
