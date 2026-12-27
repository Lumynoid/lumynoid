package dev.lusalhi.lumynoid.app.connector

import androidx.annotation.StringRes
import dev.lusalhi.lumynoid.app.R
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.net.URI

/** What the user lets the agent do with one [ConnectorGroup] of a connector (AD-38). */
@Serializable
internal enum class ConnectorAccess {
    /** Runs without a card. */
    @SerialName("allow") ALLOW,

    /** Every call shows a card. */
    @SerialName("ask") ASK,

    /** Never runs. */
    @SerialName("block") BLOCK,
}

/** What a tool does to the user's data at the service, from the tool's own annotations. */
@Serializable
internal enum class ConnectorGroup {
    @SerialName("read") READ,
    @SerialName("change") CHANGE,
    @SerialName("delete") DELETE,
}

@Serializable
internal data class ConnectorPermissions(
    val read: ConnectorAccess = ConnectorAccess.ASK,
    val change: ConnectorAccess = ConnectorAccess.ASK,
    val delete: ConnectorAccess = ConnectorAccess.ASK,
) {
    fun of(group: ConnectorGroup): ConnectorAccess = when (group) {
        ConnectorGroup.READ -> read
        ConnectorGroup.CHANGE -> change
        ConnectorGroup.DELETE -> delete
    }

    fun with(group: ConnectorGroup, access: ConnectorAccess): ConnectorPermissions = when (group) {
        ConnectorGroup.READ -> copy(read = access)
        ConnectorGroup.CHANGE -> copy(change = access)
        ConnectorGroup.DELETE -> copy(delete = access)
    }
}

/** One tool a service offers. [title] is what the user sees, [name] what the service and the model use. */
@Serializable
internal data class ConnectorTool(
    val name: String,
    val title: String,
    val description: String,
    val inputSchema: JsonObject,
    val group: ConnectorGroup,
)

/** How a connector proves who the user is. The secret itself is never here, only in the secret store (AD-15). */
@Serializable
internal enum class ConnectorAuth {
    @SerialName("none") NONE,
    @SerialName("token") TOKEN,
    @SerialName("oauth") OAUTH,
}

/** A service the user connected (AD-38). [id] is what the model passes as `connector` and part of the secret's name. */
@Serializable
internal data class Connector(
    val id: String,
    val name: String,
    val url: String,
    val auth: ConnectorAuth,
    val permissions: ConnectorPermissions,
    val enabled: Boolean = true,
    val tools: List<ConnectorTool> = emptyList(),
    val toolsAt: Long = 0,
    /** The protocol version the server answered with last, so a call does not have to find it out again. */
    val protocol: String? = null,
    /** The service refused the stored sign-in; nothing runs until the user signs in again. */
    val needsSignIn: Boolean = false,
) {
    fun access(tool: ConnectorTool): ConnectorAccess = permissions.of(tool.group)

    /** The entry of the app's own list this came from; null for a link the user pasted. */
    val service: ConnectorService? get() = ConnectorService.entries.firstOrNull { it.id == id && it.url == url }
}

/**
 * The services the Connectors screen offers. All of them register an app by themselves when it signs in, except those with
 * [needsToken], where the user pastes a token of their own account.
 */
internal enum class ConnectorService(
    val id: String,
    val label: String,
    @param:StringRes val summary: Int,
    val url: String,
    val needsToken: Boolean = false,
) {
    NOTION("notion", "Notion", R.string.connector_notion, "https://mcp.notion.com/mcp"),
    LINEAR("linear", "Linear", R.string.connector_linear, "https://mcp.linear.app/mcp"),
    TODOIST("todoist", "Todoist", R.string.connector_todoist, "https://ai.todoist.net/mcp"),
    DROPBOX("dropbox", "Dropbox", R.string.connector_dropbox, "https://mcp.dropbox.com/mcp"),
    CANVA("canva", "Canva", R.string.connector_canva, "https://mcp.canva.com/mcp"),
    CLICKUP("clickup", "ClickUp", R.string.connector_clickup, "https://mcp.clickup.com/mcp"),
    AIRTABLE("airtable", "Airtable", R.string.connector_airtable, "https://mcp.airtable.com/mcp"),
    ATLASSIAN("atlassian", "Atlassian", R.string.connector_atlassian, "https://mcp.atlassian.com/v1/mcp"),
    ZAPIER("zapier", "Zapier", R.string.connector_zapier, "https://mcp.zapier.com/api/v1/connect", needsToken = true),
    ;

    /** Reading is what the user connected the service for; anything that changes data asks first. */
    val permissions: ConnectorPermissions get() = ConnectorPermissions(read = ConnectorAccess.ALLOW)
}

/** What the user wants to connect: a service of the list, or a link of their own with what its form took. */
internal data class ConnectorDraft(
    val id: String,
    val name: String,
    val url: String,
    val permissions: ConnectorPermissions,
    /** False for a pasted link, which may need no sign-in at all. */
    val signInFirst: Boolean,
    val token: String? = null,
    val clientId: String? = null,
    val clientSecret: String? = null,
) {
    override fun toString(): String = "ConnectorDraft($id)"
}

internal fun ConnectorService.draft(): ConnectorDraft = ConnectorDraft(id, label, url, permissions, signInFirst = true)

/**
 * The draft of the form: a link of the user's own, or a listed [service] that needs a token. Null when [link] cannot be used. A link
 * that is connected already keeps its connector, so it is not there twice.
 */
internal fun customDraft(
    link: String,
    name: String,
    token: String,
    clientId: String,
    clientSecret: String,
    connectors: List<Connector>,
    service: ConnectorService? = null,
): ConnectorDraft? {
    val url = connectorLinkOrNull(link) ?: return null
    val same = connectors.firstOrNull { it.url == url }
    val shown = service?.label ?: oneLine(name).ifEmpty { same?.name ?: nameFromLink(url) }
    val taken = connectors.map { it.id } + ConnectorService.entries.map { it.id }
    val id = service?.id ?: same?.id ?: freeId(shown, taken)
    return ConnectorDraft(
        id = id, name = shown, url = url,
        permissions = same?.permissions ?: service?.permissions ?: ConnectorPermissions(),
        signInFirst = false,
        // Pasted text often brings a line break or the word before the token.
        token = token.trim().replace(BEARER_WORD, "").ifEmpty { null },
        clientId = clientId.trim().ifEmpty { null },
        clientSecret = clientSecret.trim().ifEmpty { null },
    )
}

/** "mcp.deepwiki.com" as "deepwiki.com": the host says honestly whose server it is, unlike the name a server gives itself. */
internal fun nameFromLink(url: String): String = runCatching { URI(url).host.lowercase() }.getOrDefault(url).removePrefix("www.").removePrefix("mcp.")

private fun freeId(name: String, taken: List<String>): String {
    val base = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(MAX_ID_CHARS).trimEnd('-').ifEmpty { "connector" }
    return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in taken }
}

private const val MAX_ID_CHARS = 40
private val BEARER_WORD = Regex("^bearer\\s+", RegexOption.IGNORE_CASE)
