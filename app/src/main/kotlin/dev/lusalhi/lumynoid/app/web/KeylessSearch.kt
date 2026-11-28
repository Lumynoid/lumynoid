package dev.lusalhi.lumynoid.app.web

import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicInteger

internal const val WEB_SEARCH_RESULT_LIMIT = 4

internal enum class WebSearchChoice(val label: String, val endpoint: String? = null) {
    AUTOMATIC("Automatic (no API key)"),
    EXA("Exa", "https://mcp.exa.ai/mcp?tools=web_search_advanced_exa"),
    PARALLEL("Parallel", "https://mcp.parallel.ai/mcp"),
    FIRECRAWL("Firecrawl", "https://api.firecrawl.dev/v2/search"),
    KEENABLE("Keenable", "https://api.keenable.ai/v1/search/public"),
    TAVILY("Tavily", "https://api.tavily.com/search"),
    DUCKDUCKGO("DuckDuckGo HTML"),
    ;

    val usesMcp: Boolean get() = this == EXA || this == PARALLEL
}

internal fun interface KeylessSearchTransport {
    /** Exactly one credential-free POST to the selected provider's fixed HTTPS endpoint. */
    suspend fun postKeyless(choice: WebSearchChoice, body: JsonObject): WebResponse
}

internal class WebSearchSettingsSnapshot(val config: WebSearchConfig, val primaryRevision: Long = 0) {
    fun withConfig(updated: WebSearchConfig) = WebSearchSettingsSnapshot(
        updated, if (updated.primary == config.primary) primaryRevision else primaryRevision + 1,
    )
}

internal class WebSearchRoute(
    val primary: WebSearchBackend,
    val backupAt: (Int) -> WebSearchBackend? = { null },
    val stillSelected: () -> Boolean = { true },
)

internal fun configuredWebSearchRoutes(
    settings: () -> WebSearchSettingsSnapshot,
    transport: PublicWebTransport,
    braveKey: suspend () -> String?,
): () -> WebSearchRoute {
    val backups = configuredWebSearchBackends({ settings().config }, transport, braveKey)
    val duckDuckGo = DuckDuckGoSearch(transport)
    val keyless = WebSearchChoice.entries.filter { it.endpoint != null }.associateWith { KeylessSearch(it, transport) }
    val ring = listOf(WebSearchChoice.EXA, WebSearchChoice.PARALLEL, WebSearchChoice.FIRECRAWL, WebSearchChoice.KEENABLE)
        .map(keyless::getValue)
    val cursor = AtomicInteger()
    return {
        val current = settings()
        val selected = current.config.primary
        val revision = current.primaryRevision
        val stillSelected = { settings().primaryRevision == revision }
        if (selected == WebSearchChoice.AUTOMATIC) {
            val start = Math.floorMod(cursor.getAndIncrement(), ring.size)
            // Pin this task's order so a later chat cannot change an already displayed destination.
            val backupAt: (Int) -> WebSearchBackend? = { slot ->
                if (slot < ring.lastIndex) ring[(start + slot + 1) % ring.size]
                else backups(slot - ring.lastIndex)
            }
            WebSearchRoute(ring[start], backupAt, stillSelected)
        } else {
            val primary = if (selected == WebSearchChoice.DUCKDUCKGO) duckDuckGo else keyless.getValue(selected)
            WebSearchRoute(primary, backups, stillSelected)
        }
    }
}

private class KeylessSearch(
    private val choice: WebSearchChoice,
    private val transport: KeylessSearchTransport,
) : WebSearchBackend {
    override val destination = "${choice.label} — ${checkNotNull(choice.endpoint)}"

    override suspend fun searchApproved(query: String, requireConfigured: () -> Unit): List<SearchResult> {
        requireConfigured()
        return if (choice.usesMcp) searchKeylessMcp(choice, query, transport)
        else searchKeylessRest(choice, query, transport)
    }
}
