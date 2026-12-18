package dev.lusalhi.lumynoid.core

/** What "Connect and start" on the first-run form came to. */
sealed interface ConnectOutcome {
    /** The connection works and the provider is saved. */
    data object Started : ConnectOutcome

    /** The test failed; nothing was saved. */
    data class TestFailed(val error: LlmError) : ConnectOutcome

    /** URL, key or model is missing, so nothing was sent or saved. */
    data object Incomplete : ConnectOutcome
}

/**
 * Tests [draft] and saves it only when the test passes, so a first run never ends with a provider that does not answer.
 * "Save anyway" is a plain [ProviderAdminPort.save].
 */
suspend fun connectAndSave(admin: ProviderAdminPort, draft: ProviderDraft): ConnectOutcome =
    when (val test = admin.testConnection(draft)) {
        ConnectionTestResult.Success -> when (admin.save(draft)) {
            ProviderSaveResult.SAVED -> ConnectOutcome.Started
            ProviderSaveResult.INCOMPLETE -> ConnectOutcome.Incomplete
        }
        is ConnectionTestResult.Failure -> ConnectOutcome.TestFailed(test.error)
        ConnectionTestResult.Incomplete -> ConnectOutcome.Incomplete
    }

/**
 * The chat choice once [providerId] is deleted. Unchanged unless it is on that provider; then the first backup of another
 * provider, else the newest other provider with a saved model and its newest model, else null (nothing left to chat with).
 * The admin and the confirm sheet both use this, so they never disagree.
 */
fun ProviderOverview.activeAfterDeleting(providerId: String): ActiveModel? {
    if (active?.providerId != providerId) return active
    backups.firstOrNull { it.providerId != providerId }?.let { return ActiveModel(it.providerId, it.modelId) }
    val next = providers.lastOrNull { it.id != providerId && it.models.isNotEmpty() } ?: return null
    return ActiveModel(next.id, next.models.last())
}
