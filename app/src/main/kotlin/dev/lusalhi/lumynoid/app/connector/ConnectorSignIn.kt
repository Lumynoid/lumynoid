package dev.lusalhi.lumynoid.app.connector

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Where a service signs people in, from its own metadata. */
@Serializable
internal data class SignInServer(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val registrationEndpoint: String? = null,
    val revocationEndpoint: String? = null,
    /** The redirect must name the issuer, which tells a mixed-up answer of another server apart. */
    val issuerInRedirect: Boolean = false,
    /** What the token is for; null when the service does not say. */
    val resource: String? = null,
    val scope: String? = null,
    val authMethods: List<String> = emptyList(),
)

/** The app as the service knows it: registered by itself, or an app of the user's [own]. */
@Serializable
internal data class SignInClient(
    val id: String,
    val secret: String? = null,
    val authMethod: String = NO_SECRET,
    val own: Boolean = false,
) {
    override fun toString(): String = "SignInClient"

    companion object {
        const val NO_SECRET = "none"
        const val SECRET_POST = "client_secret_post"
        const val SECRET_BASIC = "client_secret_basic"
    }
}

/** The secret of one connector, as the secret store keeps it: a token the user pasted, or a sign-in that can be refreshed. */
@Serializable
internal data class ConnectorSecret(
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAt: Long? = null,
    val server: SignInServer? = null,
    val client: SignInClient? = null,
) {
    override fun toString(): String = "ConnectorSecret"
}

/** A sign-in that waits for the browser. */
internal class PendingSignIn(
    val server: SignInServer,
    val client: SignInClient,
    val state: String,
    val verifier: String,
    val redirectUri: String,
)

internal class SignInException(val problem: ConnectProblem, val detail: String? = null) : IOException(detail ?: problem.name)

/** Why a service could not be connected, for the user. */
internal enum class ConnectProblem {
    /** No connection, or no such address. */
    OFFLINE,

    /** The link is not a server this app can use. */
    NOT_A_SERVER,

    /** The service lets only apps in that it knows. */
    APP_NOT_ACCEPTED,

    /** The user said no on the service's page. */
    DECLINED,

    /** The token the user pasted is not valid. */
    BAD_TOKEN,

    /** Anything else went wrong with the sign-in. */
    SIGN_IN_FAILED,

    /** Nobody signed in for a long time. */
    SIGN_IN_OVER,

    /** The phone has no browser. */
    NO_BROWSER,

    /** The phone could not store the connector. */
    NOT_SAVED,
}

/**
 * OAuth 2.1 for connectors: find the service's sign-in, register the app, send the user to the browser with PKCE, and trade the
 * code for tokens. Each address comes from the service, so every request goes through [ConnectorHttp]'s address check.
 */
internal class ConnectorSignIn(
    private val http: ConnectorHttp,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val random = SecureRandom()

    /** Finds out where [url] signs people in; [challenge] is the header of its 401, if it sent one. */
    suspend fun discover(url: String, challenge: String?): SignInServer {
        val local = isLocalConnector(url)
        val resource = resourceMetadata(url, local, challenge)
        val issuer = when (resource) {
            null -> origin(url)
            else -> (resource["authorization_servers"] as? JsonArray)?.firstNotNullOfOrNull { it.text() } ?: origin(url)
        }
        if (connectorUri(issuer, local) == null) throw SignInException(ConnectProblem.SIGN_IN_FAILED, "Unusable sign-in addresses")
        val server = serverMetadata(issuer, local) ?: throw SignInException(ConnectProblem.NOT_A_SERVER, "No sign-in found")
        val authorize = server["authorization_endpoint"].text()?.takeIf { connectorUri(it, local) != null }
        val token = server["token_endpoint"].text()?.takeIf { connectorUri(it, local) != null }
        if (authorize == null || token == null) throw SignInException(ConnectProblem.SIGN_IN_FAILED, "Unusable sign-in addresses")
        if ("S256" !in server["code_challenge_methods_supported"].texts()) {
            throw SignInException(ConnectProblem.SIGN_IN_FAILED, "The service has no protected sign-in (PKCE)")
        }
        val scopes = challengeValue(challenge, "scope")?.split(' ')?.filter { it.isNotEmpty() } ?: resource?.get("scopes_supported").texts()
        val offline = OFFLINE_SCOPE.takeIf { it in server["scopes_supported"].texts() && it !in scopes }
        return SignInServer(
            issuer = checkNotNull(server["issuer"].text()),
            authorizationEndpoint = authorize,
            tokenEndpoint = token,
            registrationEndpoint = server["registration_endpoint"].text()?.takeIf { connectorUri(it, local) != null },
            revocationEndpoint = server["revocation_endpoint"].text()?.takeIf { connectorUri(it, local) != null },
            issuerInRedirect = (server["authorization_response_iss_parameter_supported"] as? JsonPrimitive)?.content == "true",
            resource = resource?.get("resource").text(),
            scope = (scopes + listOfNotNull(offline)).joinToString(" ").ifEmpty { null },
            authMethods = server["token_endpoint_auth_methods_supported"].texts(),
        )
    }

    /** Registers the app with [redirectUri], or takes the user's own app when the draft names one. */
    suspend fun client(draft: ConnectorDraft, server: SignInServer, redirectUri: String): SignInClient {
        if (draft.clientId != null) {
            val method = if (draft.clientSecret == null) SignInClient.NO_SECRET else secretMethod(server)
            return SignInClient(draft.clientId, draft.clientSecret, method, own = true)
        }
        val wanted = if (SignInClient.NO_SECRET in server.authMethods) SignInClient.NO_SECRET else secretMethod(server)
        val endpoint = server.registrationEndpoint ?: throw SignInException(ConnectProblem.APP_NOT_ACCEPTED, "The service registers no apps")
        val body = buildJsonObject {
            put("client_name", "Lumynoid")
            put("application_type", "native")
            putJsonArray("redirect_uris") { add(redirectUri) }
            putJsonArray("grant_types") { add("authorization_code"); add("refresh_token") }
            putJsonArray("response_types") { add("code") }
            put("token_endpoint_auth_method", wanted)
            server.scope?.let { put("scope", it) }
        }
        val reply = http.send(ConnectorRequest(endpoint, isLocalConnector(endpoint), body = body.toString()))
        val id = reply.json?.get("client_id").text()
        if (!reply.ok || id == null) {
            if (reply.status == 429 || reply.status >= 500) throw SignInException(ConnectProblem.SIGN_IN_FAILED, reply.problem())
            throw SignInException(ConnectProblem.APP_NOT_ACCEPTED, reply.problem())
        }
        val secret = reply.json?.get("client_secret").text()
        val method = reply.json?.get("token_endpoint_auth_method").text() ?: wanted
        return SignInClient(id, secret, if (secret == null) SignInClient.NO_SECRET else method)
    }

    fun begin(server: SignInServer, client: SignInClient, redirectUri: String): PendingSignIn =
        PendingSignIn(server, client, state = randomText(), verifier = randomText(), redirectUri = redirectUri)

    /** The page the browser opens. */
    fun pageOf(pending: PendingSignIn): String {
        val challenge = MessageDigest.getInstance("SHA-256").digest(pending.verifier.toByteArray(Charsets.US_ASCII))
        val query = formOf(
            "response_type" to "code",
            "client_id" to pending.client.id,
            "redirect_uri" to pending.redirectUri,
            "state" to pending.state,
            "code_challenge" to url64(challenge),
            "code_challenge_method" to "S256",
            "scope" to pending.server.scope,
            "resource" to pending.server.resource,
            // Some services give a token that can be renewed only when the user is asked for it again.
            "prompt" to "consent".takeIf { pending.server.scope?.split(' ')?.contains(OFFLINE_SCOPE) == true },
        )
        val endpoint = pending.server.authorizationEndpoint
        return endpoint + (if ('?' in endpoint) "&" else "?") + query
    }

    /** The code the browser came back with for [pending]. */
    fun codeFrom(redirect: String, pending: PendingSignIn): String {
        val answer = queryOf(redirect)
        check(answer["state"] == pending.state) { "The answer belongs to another sign-in" }
        val issuer = answer["iss"]
        val foreign = if (issuer == null) pending.server.issuerInRedirect else issuer != pending.server.issuer
        if (foreign) {
            throw SignInException(ConnectProblem.SIGN_IN_FAILED, "The answer came from another service")
        }
        answer["error"]?.let { error ->
            val said = answer["error_description"]?.let(::oneLine)
            // "access_denied" tells the user nothing the message of the app does not say.
            if (error == "access_denied") throw SignInException(ConnectProblem.DECLINED, said)
            throw SignInException(ConnectProblem.SIGN_IN_FAILED, said ?: oneLine(error))
        }
        return answer["code"]?.takeIf { it.isNotEmpty() } ?: throw SignInException(ConnectProblem.SIGN_IN_FAILED, "No code in the answer")
    }

    suspend fun exchange(code: String, pending: PendingSignIn): ConnectorSecret = tokens(
        pending.server, pending.client, previousRefreshToken = null,
        "grant_type" to "authorization_code",
        "code" to code,
        "redirect_uri" to pending.redirectUri,
        "code_verifier" to pending.verifier,
    )

    /** New tokens for [secret]; null when the service ended the sign-in, so only the user can start a new one. */
    suspend fun refresh(secret: ConnectorSecret): ConnectorSecret? {
        val server = secret.server ?: return null
        val client = secret.client ?: return null
        val refreshToken = secret.refreshToken ?: return null
        return try {
            tokens(server, client, refreshToken, "grant_type" to "refresh_token", "refresh_token" to refreshToken)
        } catch (e: SignInException) {
            if (e.detail in ENDED_SIGN_IN) null else throw e
        }
    }

    /** Tells the service that the sign-in is over. The app forgets its tokens whether or not this arrives. */
    suspend fun revoke(secret: ConnectorSecret) {
        val endpoint = secret.server?.revocationEndpoint ?: return
        val client = secret.client ?: return
        val token = secret.refreshToken ?: secret.accessToken
        val hint = if (secret.refreshToken != null) "refresh_token" else "access_token"
        form(endpoint, client, listOf("token" to token, "token_type_hint" to hint))
    }

    private suspend fun tokens(
        server: SignInServer,
        client: SignInClient,
        previousRefreshToken: String?,
        vararg fields: Pair<String, String?>,
    ): ConnectorSecret {
        val reply = form(server.tokenEndpoint, client, fields.toList() + ("resource" to server.resource))
        val json = reply.json
        val token = json?.get("access_token").text()
        // The code of an error decides what happens next, so it goes first and alone.
        if (!reply.ok || token == null) throw SignInException(ConnectProblem.SIGN_IN_FAILED, json?.get("error").text() ?: reply.problem())
        if (!isSendableToken(token) || !json?.get("token_type").text().equals("Bearer", ignoreCase = true)) {
            throw SignInException(ConnectProblem.SIGN_IN_FAILED, "A token this app cannot use")
        }
        val seconds = (json?.get("expires_in") as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong()?.takeIf { it > 0 }
        return ConnectorSecret(
            accessToken = token,
            refreshToken = json?.get("refresh_token").text() ?: previousRefreshToken,
            expiresAt = seconds?.let { now() + it.coerceAtMost(MAX_LIFETIME_SECONDS) * 1000 },
            server = server,
            client = client,
        )
    }

    private suspend fun form(endpoint: String, client: SignInClient, fields: List<Pair<String, String?>>): ConnectorReply {
        val basic = client.secret != null && client.authMethod == SignInClient.SECRET_BASIC
        val headers = if (basic) {
            val pair = "${encode(client.id)}:${encode(client.secret.orEmpty())}"
            mapOf("Authorization" to "Basic ${Base64.getEncoder().encodeToString(pair.toByteArray())}")
        } else {
            emptyMap()
        }
        val identity = if (basic) emptyList() else listOf("client_id" to client.id, "client_secret" to client.secret)
        val body = formOf(*(fields + identity).toTypedArray())
        return http.send(ConnectorRequest(endpoint, isLocalConnector(endpoint), headers, body, ConnectorRequest.FORM))
    }

    private suspend fun resourceMetadata(url: String, local: Boolean, challenge: String?): JsonObject? {
        val candidates = listOfNotNull(challengeValue(challenge, "resource_metadata")) + wellKnown(url, "oauth-protected-resource")
        for (candidate in candidates.distinct()) {
            val metadata = document(candidate, local) ?: continue
            val resource = metadata["resource"].text() ?: continue
            if (!covers(resource, url)) throw SignInException(ConnectProblem.SIGN_IN_FAILED, "The sign-in is for another service")
            return metadata
        }
        return null
    }

    private suspend fun serverMetadata(issuer: String, local: Boolean): JsonObject? {
        val candidates = wellKnown(issuer, "oauth-authorization-server").take(1) + wellKnown(issuer, "openid-configuration").take(1) +
            "${issuer.trimEnd('/')}/.well-known/openid-configuration"
        return candidates.distinct().firstNotNullOfOrNull { candidate ->
            // A document that names another issuer is not this one's.
            document(candidate, local)?.takeIf { it["issuer"].text()?.trimEnd('/') == issuer.trimEnd('/') }
        }
    }

    private suspend fun document(url: String, local: Boolean): JsonObject? {
        if (connectorUri(url, local) == null) return null
        return http.send(ConnectorRequest(url, local)).takeIf { it.ok }?.json
    }

    private fun secretMethod(server: SignInServer): String =
        if (SignInClient.SECRET_POST in server.authMethods) SignInClient.SECRET_POST else SignInClient.SECRET_BASIC

    private fun ConnectorReply.problem(): String =
        oneLine(json?.get("error_description").text() ?: json?.get("error").text() ?: "HTTP $status")

    private fun randomText(): String = url64(ByteArray(32).also(random::nextBytes))

    private companion object {
        const val OFFLINE_SCOPE = "offline_access"
        const val MAX_LIFETIME_SECONDS = 10L * 365 * 24 * 60 * 60
        val ENDED_SIGN_IN = setOf("invalid_grant", "invalid_client", "unauthorized_client")
    }
}

/** A token goes into a header as it is, so it can only be visible ASCII. */
internal fun isSendableToken(token: String): Boolean = token.isNotEmpty() && token.all { it.code in 0x21..0x7e }

/** The value of [name] in a `WWW-Authenticate` header. */
internal fun challengeValue(challenge: String?, name: String): String? =
    challenge?.let { Regex("""(?:^|[\s,])${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|([^\s,"]+))""").find(it) }
        ?.let { match -> match.groupValues[1].ifEmpty { match.groupValues[2] } }?.ifEmpty { null }

/** The well-known addresses of [url]'s [name] document: for its path first, then for the whole host. */
internal fun wellKnown(url: String, name: String): List<String> {
    val path = runCatching { URI(url).rawPath }.getOrNull().orEmpty().trimEnd('/')
    return listOf("${origin(url)}/.well-known/$name$path", "${origin(url)}/.well-known/$name").distinct()
}

internal fun origin(url: String): String {
    val uri = URI(url)
    val port = uri.port.takeIf { it != -1 && it != defaultPort(uri) }
    return "${uri.scheme.lowercase()}://${uri.host.lowercase()}${port?.let { ":$it" }.orEmpty()}"
}

private fun defaultPort(uri: URI): Int = if (uri.scheme.equals("https", true)) 443 else 80

/** True when a token for [resource] is one for [url]: the same host, and the same path or one above it. */
internal fun covers(resource: String, url: String): Boolean = try {
    val above = URI(resource).rawPath.orEmpty().trimEnd('/')
    val path = URI(url).rawPath.orEmpty().trimEnd('/')
    origin(resource) == origin(url) && (path == above || path.startsWith("$above/"))
} catch (_: Exception) {
    false
}

private fun JsonElement?.texts(): List<String> = (this as? JsonArray)?.mapNotNull { it.text() }.orEmpty()

private fun url64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun encode(text: String): String = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

private fun formOf(vararg fields: Pair<String, String?>): String =
    fields.mapNotNull { (key, value) -> value?.let { "${encode(key)}=${encode(it)}" } }.joinToString("&")

/** The query of a redirect. A name that comes twice counts as not there, so nothing can be hidden behind the first one. */
internal fun queryOf(url: String): Map<String, String> = url.substringBefore('#').substringAfter('?', "").split('&')
    .filter { '=' in it }
    .mapNotNull { part -> runCatching { URLDecoder.decode(part.substringBefore('='), "UTF-8") to URLDecoder.decode(part.substringAfter('='), "UTF-8") }.getOrNull() }
    .groupBy({ it.first }, { it.second })
    .mapNotNull { (key, values) -> values.singleOrNull()?.let { key to it } }.toMap()
