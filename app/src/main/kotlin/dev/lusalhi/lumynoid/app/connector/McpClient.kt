package dev.lusalhi.lumynoid.app.connector

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Why a server did not answer a request with a result. */
internal class McpException(
    val reason: Reason,
    /** What the server said, for the model; never shown as the app's own words. */
    val detail: String? = null,
    /** The `WWW-Authenticate` header of a refused sign-in. */
    val challenge: String? = null,
    /** For [Reason.VERSION]: the protocol versions the server named. */
    val supported: List<String> = emptyList(),
    val status: Int? = null,
) : IOException(detail ?: reason.name) {
    /** The server may have done what was asked before the answer went wrong, so the call must not be repeated blindly. */
    val mayHaveRun: Boolean get() = reason == Reason.UNREADABLE || (status ?: 0) >= 500

    enum class Reason {
        /** 401: no sign-in, or one that is not valid any more. */
        SIGN_IN,

        /** 403 for a sign-in that does not reach far enough. */
        SCOPE,

        /** Another 4xx, or a redirect. */
        REFUSED,

        /** The server is busy or broken. */
        UNAVAILABLE,

        /** The server answered with a protocol error, such as unknown arguments. */
        ERROR,

        /** The server answered with something that is no answer. */
        UNREADABLE,

        /** Server and app share no protocol version. */
        VERSION,
    }
}

/** The server a request goes to. [key] tells sessions apart; [token] is the bearer token, if the connector has one. */
internal class McpServer(val key: String, val url: String, val protocol: String?, val token: String?) {
    val local: Boolean = isLocalConnector(url)
}

internal class McpToolList(val protocol: String, val tools: List<ConnectorTool>)

/**
 * The Model Context Protocol over HTTP, as far as a connector needs it: list the tools and call one. It speaks the version without
 * sessions ([MODERN]) and falls back to the ones that start with `initialize`, because many servers know only those.
 */
internal class McpClient(private val http: ConnectorHttp, private val appVersion: String) {
    private class Session(val version: String, val id: String?)

    private val sessions = ConcurrentHashMap<String, Session>()
    private val ids = AtomicLong()

    fun forget(key: String) {
        sessions.remove(key)
    }

    /** The server's tools, and the protocol version it speaks. Finds the version out when it is not known or has changed. */
    suspend fun listTools(server: McpServer): McpToolList {
        val knownLegacy = server.protocol != null && server.protocol != MODERN
        return try {
            if (knownLegacy) listLegacy(server) else listModern(server)
        } catch (e: McpException) {
            if (!e.maybeOtherVersion()) throw e
            if (knownLegacy) listModern(server) else listLegacy(server)
        }
    }

    /** Calls one tool. Returns the `result` object; a tool's own failure is in it as `isError`. */
    suspend fun callTool(server: McpServer, tool: ConnectorTool, arguments: JsonObject): JsonObject {
        val params = buildJsonObject {
            put("name", tool.name)
            put("arguments", arguments)
        }
        return if (server.protocol == MODERN) {
            val headers = mapOf("Mcp-Name" to headerValue(tool.name)) + argumentHeaders(tool.inputSchema, arguments).orEmpty()
            modern(server, "tools/call", params, headers)
        } else {
            legacy(server, "tools/call", params)
        }
    }

    private suspend fun listModern(server: McpServer): McpToolList =
        McpToolList(MODERN, allPages { modern(server, "tools/list", it) }.filter { argumentHeaders(it.inputSchema, JsonObject(emptyMap())) != null })

    private suspend fun listLegacy(server: McpServer): McpToolList {
        val tools = allPages { legacy(server, "tools/list", it) }
        return McpToolList(sessions[server.key]?.version ?: LEGACY.first(), tools)
    }

    private suspend fun allPages(page: suspend (JsonObject) -> JsonObject): List<ConnectorTool> {
        val tools = LinkedHashMap<String, ConnectorTool>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val result = page(buildJsonObject { cursor?.let { put("cursor", it) } })
            for (tool in result["tools"] as? JsonArray ?: throw unreadable()) {
                (tool as? JsonObject)?.let(::toolOrNull)?.let { tools.putIfAbsent(it.name, it) }
                if (tools.size == MAX_TOOLS) return tools.values.toList()
            }
            cursor = result["nextCursor"].text() ?: return tools.values.toList()
        }
        return tools.values.toList()
    }

    private suspend fun modern(
        server: McpServer,
        method: String,
        params: JsonObject,
        extraHeaders: Map<String, String> = emptyMap(),
    ): JsonObject {
        val meta = buildJsonObject {
            put("io.modelcontextprotocol/protocolVersion", MODERN)
            put("io.modelcontextprotocol/clientCapabilities", JsonObject(emptyMap()))
            put("io.modelcontextprotocol/clientInfo", clientInfo())
        }
        val headers = mapOf("MCP-Protocol-Version" to MODERN, "Mcp-Method" to method) + extraHeaders
        val result = request(server, method, JsonObject(params + ("_meta" to meta)), headers).result()
        // The app declares no capability a server could ask with, so a server that asks anyway cannot be answered.
        if ((result["resultType"].text() ?: "complete") != "complete") {
            throw McpException(McpException.Reason.ERROR, "The service asked for more input, which this app cannot give.")
        }
        return result
    }

    /**
     * One request of a session. A 404 says that the server has dropped the session and did not carry the request out, so it is sent once
     * more in a new one. Some servers answer 400 then, which can mean anything: only the next request starts a new session.
     */
    private suspend fun legacy(server: McpServer, method: String, params: JsonObject): JsonObject {
        val existing = sessions[server.key]
        val session = existing ?: startSession(server)
        return try {
            request(server, method, params, session.headers()).result()
        } catch (e: McpException) {
            if (existing?.id == null || (e.status != 404 && e.status != 400)) throw e
            sessions.remove(server.key, existing)
            if (e.status != 404) throw e
            request(server, method, params, startSession(server).headers()).result()
        }
    }

    private suspend fun startSession(server: McpServer): Session {
        val params = buildJsonObject {
            put("protocolVersion", LEGACY.first())
            put("capabilities", JsonObject(emptyMap()))
            put("clientInfo", clientInfo())
        }
        val reply = request(server, "initialize", params, emptyMap())
        val version = reply.result()["protocolVersion"].text()
        if (version !in LEGACY) throw McpException(McpException.Reason.VERSION, supported = listOfNotNull(version))
        val session = Session(checkNotNull(version), reply.header("Mcp-Session-Id")?.takeIf { id -> id.all { it.code in 0x21..0x7e } })
        send(server, message("notifications/initialized", null, null), session.headers(), replyId = null)
        sessions[server.key] = session
        return session
    }

    private fun Session.headers(): Map<String, String> = buildMap {
        put("MCP-Protocol-Version", version)
        id?.let { put("Mcp-Session-Id", it) }
    }

    private suspend fun request(server: McpServer, method: String, params: JsonObject, headers: Map<String, String>): ConnectorReply {
        val id = ids.incrementAndGet()
        return send(server, message(method, params, id), headers, id)
    }

    private fun message(method: String, params: JsonObject?, id: Long?): String = buildJsonObject {
        put("jsonrpc", "2.0")
        id?.let { put("id", it) }
        put("method", method)
        params?.let { put("params", it) }
    }.toString()

    private suspend fun send(server: McpServer, body: String, headers: Map<String, String>, replyId: Long?): ConnectorReply {
        val all = buildMap {
            put("Accept", "application/json, text/event-stream")
            server.token?.let { put("Authorization", "Bearer $it") }
            putAll(headers)
        }
        val reply = http.send(ConnectorRequest(server.url, server.local, all, body, replyId = replyId))
        val error = reply.json?.get("error") as? JsonObject
        val code = (error?.get("code") as? JsonPrimitive)?.content?.toIntOrNull()
        val said = error?.get("message").text()?.take(MAX_ERROR_CHARS)
        when {
            code in VERSION_ERRORS -> {
                val supported = ((error?.get("data") as? JsonObject)?.get("supported") as? JsonArray)?.mapNotNull { it.text() }
                throw McpException(McpException.Reason.VERSION, said, supported = supported.orEmpty())
            }
            reply.status == 401 -> throw McpException(McpException.Reason.SIGN_IN, said, reply.header("WWW-Authenticate"))
            reply.status == 403 && reply.header("WWW-Authenticate")?.contains("insufficient_scope") == true ->
                throw McpException(McpException.Reason.SCOPE, said, reply.header("WWW-Authenticate"))
            reply.status == 429 || reply.status >= 500 ->
                throw McpException(McpException.Reason.UNAVAILABLE, said ?: "HTTP ${reply.status}", status = reply.status)
            reply.ok && error != null -> throw McpException(McpException.Reason.ERROR, said ?: "Error $code")
            !reply.ok -> throw McpException(McpException.Reason.REFUSED, said ?: "HTTP ${reply.status}", status = reply.status)
        }
        return reply
    }

    private fun ConnectorReply.result(): JsonObject = json?.get("result") as? JsonObject ?: throw unreadable()

    private fun unreadable() = McpException(McpException.Reason.UNREADABLE, "The answer was not one this app can read.")

    private fun clientInfo(): JsonObject = buildJsonObject {
        put("name", "Lumynoid")
        put("version", appVersion)
    }

    /**
     * True when a server that refused a request may understand the other kind. A server that only knows the older versions answers a
     * request without a session in many ways, so everything but a sign-in, a busy server and a clear version answer counts.
     */
    private fun McpException.maybeOtherVersion(): Boolean = when (reason) {
        McpException.Reason.REFUSED, McpException.Reason.ERROR, McpException.Reason.UNREADABLE -> true
        McpException.Reason.VERSION -> supported.isEmpty() || supported.any { it == MODERN || it in LEGACY }
        McpException.Reason.UNAVAILABLE -> status == 500
        McpException.Reason.SIGN_IN, McpException.Reason.SCOPE -> false
    }

    companion object {
        const val MODERN = "2026-07-28"
        val LEGACY = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
        private val VERSION_ERRORS = setOf(-32020, -32021, -32022)
        private const val MAX_PAGES = 20
        private const val MAX_TOOLS = 300
        private const val MAX_ERROR_CHARS = 1000
    }
}

/** A tool as the server describes it, or null when its name or schema cannot be used. */
internal fun toolOrNull(json: JsonObject): ConnectorTool? {
    val name = json["name"].text()?.takeIf { it.length in 1..128 && it.none { char -> char.isWhitespace() || isHidden(char.code) } } ?: return null
    val schema = json["inputSchema"] as? JsonObject ?: JsonObject(emptyMap())
    val annotations = json["annotations"] as? JsonObject
    fun hint(key: String): Boolean? = (annotations?.get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()
    return ConnectorTool(
        name = name,
        title = oneLine(json["title"].text() ?: annotations?.get("title").text() ?: "").ifEmpty { titleFromName(name) },
        description = json["description"].text().orEmpty().take(MAX_DESCRIPTION_CHARS),
        inputSchema = schema,
        group = when {
            hint("readOnlyHint") == true -> ConnectorGroup.READ
            // A change is destructive unless the server says otherwise, but most servers say nothing: only a clear yes is a deletion.
            hint("destructiveHint") == true -> ConnectorGroup.DELETE
            else -> ConnectorGroup.CHANGE
        },
    )
}

/** "create_issue" as "Create issue", for a tool without a title. */
internal fun titleFromName(name: String): String =
    oneLine(name.replace(Regex("[-_./]+"), " ").replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), " ")).lowercase().replaceFirstChar { it.uppercase() }
        .ifEmpty { name }

/** Text of a service as one short line, without characters that show nothing or reorder what is shown. */
internal fun oneLine(text: String): String {
    val visible = buildString {
        for (char in text) {
            when {
                char.isWhitespace() -> append(' ')
                !isHidden(char.code) -> append(char)
            }
        }
    }
    return visible.trim().replace(Regex(" {2,}"), " ").take(MAX_TITLE_CHARS).trimEnd()
}

private fun isHidden(code: Int): Boolean = when (Character.getType(code)) {
    Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> true
    else -> false
}

private const val MAX_TITLE_CHARS = 80
private const val MAX_DESCRIPTION_CHARS = 8000

/** The text of a JSON string; null for anything else. */
internal fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The `Mcp-Param-*` headers of a call: a server can ask for some arguments in the headers too, with `x-mcp-header` in the schema.
 * Null when the schema asks for one in a way the protocol does not allow; such a tool is not offered.
 */
internal fun argumentHeaders(schema: JsonObject, arguments: JsonObject): Map<String, String>? {
    val headers = LinkedHashMap<String, String>()
    val names = HashSet<String>()
    fun walk(schema: JsonObject, arguments: JsonObject?): Boolean {
        for ((key, value) in schema["properties"] as? JsonObject ?: return true) {
            val property = value as? JsonObject ?: continue
            val given = arguments?.get(key)
            property["x-mcp-header"]?.let { wanted ->
                val name = wanted.text() ?: return false
                if (!HEADER_NAME.matches(name) || !names.add(name.lowercase())) return false
                if (property["type"].text() !in HEADER_TYPES) return false
                (given as? JsonPrimitive)?.takeIf { it != JsonNull }?.let { headers["Mcp-Param-$name"] = headerValue(it.content) }
            }
            if (!walk(property, given as? JsonObject)) return false
        }
        return true
    }
    return if (walk(schema, arguments)) headers else null
}

/** [value] as a header may carry it: plain ASCII as it is, everything else in the protocol's Base64 form. */
internal fun headerValue(value: String): String {
    val plain = value.isNotEmpty() && value.all { it.code in 0x20..0x7e } && value.trim() == value && !value.startsWith("=?base64?")
    return if (plain) value else "=?base64?${Base64.getEncoder().encodeToString(value.toByteArray())}?="
}

private val HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,64}")
private val HEADER_TYPES = setOf("string", "integer", "boolean")
