package dev.lusalhi.lumynoid.app.connector

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.SecretRef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** One request as the fake service got it. */
internal class Seen(val method: String, val path: String, val headers: Map<String, String>, val body: String) {
    val rpc: JsonObject by lazy { Json.parseToJsonElement(body).jsonObject }
    val rpcMethod: String? get() = if (path == "/mcp") rpc["method"].text() else null
    val form: Map<String, String> get() = queryOf("x?$body")
    fun header(name: String): String? = headers[name.lowercase()]
}

/**
 * A service on this computer that speaks the protocol the way the real ones do: [modern] or with sessions, open or behind a sign-in
 * with discovery, registration, PKCE and tokens that rotate. Every request is kept in [seen].
 */
internal class FakeService(
    val modern: Boolean = true,
    val signIn: Boolean = false,
    /** Answers with an event stream instead of plain JSON. */
    val stream: Boolean = false,
    var tools: String = TOOLS,
) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    private val pool = Executors.newCachedThreadPool()
    val origin = "http://127.0.0.1:${server.address.port}"
    val url = "$origin/mcp"
    val seen = CopyOnWriteArrayList<Seen>()

    /** What a tool call answers; null leaves the connection without an answer. */
    var onCall: (JsonObject) -> String? = { """{"content":[{"type":"text","text":"done"}],"resultType":"complete"}""" }
    var callStatus = 200

    /** Tokens the service takes now; a pasted one can be put here. */
    val tokens = CopyOnWriteArrayList<String>()
    var refreshToken: String? = null
    var expiresIn: Int? = 3600
    var issuer: String = origin
    var resource: String = url
    var authorizationServer: String = origin
    var tokenType: String? = "bearer"

    /** What a request in a session the service has forgotten gets. */
    var droppedStatus = 404
    var registers = true
    var registrationStatus = 201
    var pkceMethods = """["S256"]"""
    var refreshError: String? = null
    var extraMetadata = ""
    private val challenges = HashMap<String, String>()
    private var issued = 0
    @Volatile private var session = 0

    init {
        server.executor = pool
        server.createContext("/") { exchange -> exchange.use { handle(it) } }
        server.start()
    }

    override fun close() {
        server.stop(0)
        pool.shutdownNow()
    }

    fun calls(method: String): List<Seen> = seen.filter { it.rpcMethod == method }

    /** Forgets the session, as a service does when it restarts. */
    fun dropSession() {
        session++
    }

    /** The user says yes on the page: the redirect the browser would open. */
    fun approve(page: String, extra: String = ""): String {
        val query = queryOf(page)
        val code = "code-${++issued}"
        challenges[code] = query.getValue("code_challenge")
        return "${query.getValue("redirect_uri")}?code=$code&state=${query.getValue("state")}$extra"
    }

    private fun handle(exchange: HttpExchange) {
        val request = Seen(
            exchange.requestMethod, exchange.requestURI.path,
            exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(", ") },
            exchange.requestBody.readBytes().decodeToString(),
        )
        seen += request
        when (request.path) {
            "/mcp" -> if (signIn && request.header("authorization")?.removePrefix("Bearer ") !in tokens) {
                exchange.responseHeaders.add(
                    "WWW-Authenticate", """Bearer error="invalid_token", resource_metadata="$origin/.well-known/oauth-protected-resource/mcp"""",
                )
                exchange.answer(401, """{"error":"invalid_token"}""")
            } else {
                protocol(exchange, request)
            }
            "/.well-known/oauth-protected-resource/mcp" ->
                exchange.answer(200, """{"resource":"$resource","authorization_servers":["$authorizationServer"],"scopes_supported":["read","write"]}""")
            "/.well-known/oauth-authorization-server" -> exchange.answer(
                200,
                """{"issuer":"$issuer","authorization_endpoint":"$origin/authorize","token_endpoint":"$origin/token",""" +
                    (if (registers) """"registration_endpoint":"$origin/register",""" else "") +
                    """"revocation_endpoint":"$origin/revoke","code_challenge_methods_supported":$pkceMethods,""" +
                    """"token_endpoint_auth_methods_supported":["client_secret_basic","none"]$extraMetadata}""",
            )
            "/register" -> exchange.answer(
                registrationStatus,
                if (registrationStatus == 201) """{"client_id":"client-1","token_endpoint_auth_method":"none"}"""
                else """{"error":"invalid_redirect_uri","error_description":"Only known apps"}""",
            )
            "/token" -> token(exchange, request.form)
            "/revoke" -> exchange.answer(200, "{}")
            else -> exchange.answer(404, "")
        }
    }

    private fun token(exchange: HttpExchange, form: Map<String, String>) {
        val good = when (form["grant_type"]) {
            "authorization_code" -> {
                val digest = MessageDigest.getInstance("SHA-256").digest(form["code_verifier"].orEmpty().toByteArray())
                challenges.remove(form["code"]) == Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            }
            "refresh_token" -> form["refresh_token"] == refreshToken && refreshError == null
            else -> false
        }
        if (!good) return exchange.answer(400, """{"error":"${refreshError ?: "invalid_grant"}"}""")
        val number = ++issued
        tokens.clear()
        tokens += "access-$number"
        refreshToken = "refresh-$number"
        exchange.answer(
            200,
            """{"access_token":"access-$number"${tokenType?.let { ""","token_type":"$it"""" }.orEmpty()},"refresh_token":"refresh-$number"${expiresIn?.let { ""","expires_in":$it""" }.orEmpty()}}""",
        )
    }

    private fun protocol(exchange: HttpExchange, request: Seen) {
        val id = request.rpc["id"]?.toString()
        val method = request.rpcMethod
        if (modern) {
            if (request.header("mcp-protocol-version") != "2026-07-28") {
                return exchange.answer(400, """{"jsonrpc":"2.0","id":$id,"error":{"code":-32022,"message":"Unsupported","data":{"supported":["2026-07-28"]}}}""")
            }
        } else {
            if (method == "initialize") {
                exchange.responseHeaders.add("Mcp-Session-Id", "session-$session")
                return exchange.answer(200, """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"x","version":"1"}}}""")
            }
            if (request.header("mcp-session-id") != "session-$session") return exchange.answer(if (request.header("mcp-session-id") == null) 400 else droppedStatus, "")
            if (id == null) return exchange.answer(202, "")
        }
        val result = when (method) {
            "tools/list" -> tools
            "tools/call" -> onCall(request.rpc.getValue("params").jsonObject) ?: return exchange.close()
            else -> "{}"
        }
        val status = if (method == "tools/call") callStatus else 200
        val reply = """{"jsonrpc":"2.0","id":$id,"result":$result}"""
        if (stream) {
            exchange.answer(
                status, ": hello\n\nevent: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":{}}\n\n${reply.lines().joinToString("\n") { "data: $it" }}\n\n",
                "text/event-stream; charset=utf-8",
            )
        } else {
            exchange.answer(status, reply)
        }
    }

    private fun HttpExchange.answer(status: Int, body: String, type: String = "application/json") {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", type)
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }

    companion object {
        const val TOOLS = """{"tools":[
            {"name":"search","title":"Search pages","description":"Find pages.","inputSchema":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]},"annotations":{"readOnlyHint":true}},
            {"name":"create_page","description":"Make a page.","inputSchema":{"type":"object","properties":{"title":{"type":"string"},"tags":{"type":"array"}},"required":["title"]}},
            {"name":"delete_page","title":"Delete a page","description":"Remove a page.","inputSchema":{"type":"object","properties":{"id":{"type":"string"}}},"annotations":{"destructiveHint":true}}
        ],"resultType":"complete"}"""
    }
}

/** Secrets in memory. */
internal class FakeSecrets : SecretPort {
    val values = HashMap<String, String>()
    var failPut = false
    override suspend fun put(ref: SecretRef, secret: String) {
        if (failPut) throw java.security.ProviderException("no key store")
        values[ref.value] = secret
    }
    override suspend fun get(ref: SecretRef): String? = values[ref.value]
    override suspend fun delete(ref: SecretRef) {
        values.remove(ref.value)
    }
}

internal fun jsonOf(vararg pairs: Pair<String, String>) = JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })
internal fun strings(vararg values: String) = JsonArray(values.map { JsonPrimitive(it) })
