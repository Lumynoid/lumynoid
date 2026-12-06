package dev.lusalhi.lumynoid.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** The only account commands exposed to the model. No command accepts a caller-supplied destination. */
enum class SkillAccountRead(val command: String, val resultField: String) {
    STATUS("status", "active"),
    ACCESS("access", "allowed"),
}

/** Registered in app code, never loaded from a skill package or from model arguments. */
class SkillAccountPolicy(
    val skillId: String,
    val archiveSha256: String,
    destinations: Map<SkillAccountRead, String>,
) {
    val destinations: Map<SkillAccountRead, String> = java.util.Collections.unmodifiableMap(destinations.toMap())
}

/** The app owns the credential and grants. The runner only sees policy metadata and typed flags. */
interface SkillAccounts {
    val registrations: Map<String, SkillAccountPolicy>
    fun hasSession(policy: SkillAccountPolicy, read: SkillAccountRead): Boolean
    suspend fun read(policy: SkillAccountPolicy, read: SkillAccountRead): Boolean?
    fun revoke(skillId: String)
}

/** An app-issued pairing request. The credential does not appear in the card or its audit events. */
class SkillAccountPairing(val policy: SkillAccountPolicy, internal val activate: () -> Boolean)

private val accountFamily = JsonPrimitive("account")

internal fun isAccountCommand(args: JsonArray): Boolean = args.firstOrNull() == accountFamily

internal fun JsonArray.accountRead(): SkillAccountRead? =
    if (size != 2 || !isAccountCommand(this)) null
    else SkillAccountRead.entries.firstOrNull { this[1] == JsonPrimitive(it.command) }
