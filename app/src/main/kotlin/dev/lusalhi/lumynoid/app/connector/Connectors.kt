package dev.lusalhi.lumynoid.app.connector

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** What the Connectors screen shows of the connection the user is making. [id] and [name] are the connector's. */
internal data class ConnectState(val id: String, val name: String, val phase: Phase, val problem: ConnectProblem? = null, val detail: String? = null) {
    enum class Phase {
        /** Talking to the service. */
        WORKING,

        /** The browser is open; the user signs in there. */
        IN_BROWSER,
        CONNECTED,
        FAILED,
    }

    val busy: Boolean get() = phase == Phase.WORKING
}

/** The connector needs the user: its sign-in is over or does not reach far enough. */
internal class SignInNeededException(val connector: Connector) : IOException()

/**
 * Connects services, keeps their sign-ins fresh and calls their tools (AD-38). Only this class sees a token. The runner's gate has
 * already decided when [call] is reached; it checks nothing about permission again, except that the connector is still there and on.
 */
internal class Connectors(
    private val store: ConnectorStore,
    http: ConnectorHttp,
    appVersion: String,
    /** Outlives the screen: a sign-in goes on while the browser is in front. */
    private val scope: CoroutineScope,
    /** What the browser shows after a sign-in. */
    private val returnPage: () -> String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val signInMillis: Long = SIGN_IN_LIFETIME_MILLIS,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val client = McpClient(http, appVersion)
    private val signIn = ConnectorSignIn(http, now)

    /** One connection is made at a time, and none is made while the browser's answer is handled. */
    private val connecting = Mutex()

    /** The sign-in that waits for the browser. Starting another ends it. */
    @Volatile private var waiting: Job? = null
    private val _signingIn = MutableStateFlow(false)

    /** True while a sign-in waits for the browser or handles its answer, so the app has to stay alive in the background. */
    val signingIn: StateFlow<Boolean> = _signingIn.asStateFlow()
    private val tokenLocks = ConcurrentHashMap<String, Mutex>()

    private val _state = MutableStateFlow<ConnectState?>(null)
    val state: StateFlow<ConnectState?> = _state.asStateFlow()

    /** Null until [load]. */
    val list: StateFlow<List<Connector>?> get() = store.connectors

    suspend fun load(): List<Connector> = withContext(io) { store.current() }

    fun current(): List<Connector> = store.current()

    fun find(id: String): Connector? = store.find(id)

    /** Forgets how the last connection went, once the user has seen it, and gives up a sign-in that still waits. */
    fun clearState() {
        if (_state.value?.busy == true) return
        waiting?.cancel()
        _state.value = null
    }

    /**
     * Connects [draft]. Returns the page to open when the user has to sign in, and null when the connector is ready or it failed;
     * [state] says which.
     */
    suspend fun connect(draft: ConnectorDraft): String? = making(draft) {
        waiting?.cancelAndJoin()
        client.forget(draft.id)
        if (draft.token != null) {
            save(draft, ConnectorSecret(draft.token))
            return@making null
        }
        var challenge: String? = null
        try {
            val tools = client.listTools(McpServer(draft.id, draft.url, null, null))
            if (!draft.signInFirst && draft.clientId == null) {
                add(draft, ConnectorAuth.NONE, tools)
                return@making null
            }
        } catch (e: McpException) {
            if (e.reason != McpException.Reason.SIGN_IN) throw e
            challenge = e.challenge
        }
        val server = signIn.discover(draft.url, challenge)
        val back = SignInReturn.open(returnPage(), exact = draft.clientId != null)
        val pending = try {
            signIn.begin(server, signIn.client(draft, server, back.redirectUri), back.redirectUri)
        } catch (e: Throwable) {
            back.close()
            throw e
        }
        _state.value = ConnectState(draft.id, draft.name, ConnectState.Phase.IN_BROWSER)
        _signingIn.value = true
        // Undispatched: it has begun, and so closes the address, however soon it is cancelled.
        waiting = scope.launch(io, CoroutineStart.UNDISPATCHED) {
            try {
                back.use { finish(draft, pending, it) }
            } finally {
                _signingIn.value = false
            }
        }
        signIn.pageOf(pending)
    }

    /** Waits for the browser to come [back] and ends the sign-in with its answer. */
    private suspend fun finish(draft: ConnectorDraft, pending: PendingSignIn, back: SignInReturn) {
        val redirect = withTimeoutOrNull(signInMillis) { back.answer(pending.state) }
        making(draft) {
            if (redirect == null) throw SignInException(ConnectProblem.SIGN_IN_OVER)
            save(draft, signIn.exchange(signIn.codeFrom(redirect, pending), pending))
            null
        }
    }

    /** The page could not be opened. */
    fun browserMissing() {
        waiting?.cancel()
        _state.value = _state.value?.copy(phase = ConnectState.Phase.FAILED, problem = ConnectProblem.NO_BROWSER)
    }

    /** The draft to sign in to [connector] again: its permissions stay, and so does the user's own app. */
    suspend fun draftOf(connector: Connector): ConnectorDraft = withContext(io) {
        val own = store.secret(connector.id)?.client?.takeIf { it.own }
        ConnectorDraft(
            connector.id, connector.name, connector.url, connector.permissions, signInFirst = true,
            clientId = own?.id, clientSecret = own?.secret,
        )
    }

    suspend fun setEnabled(id: String, enabled: Boolean): Boolean = change(id) { it.copy(enabled = enabled) }

    suspend fun setAccess(id: String, group: ConnectorGroup, access: ConnectorAccess): Boolean =
        change(id) { it.copy(permissions = it.permissions.with(group, access)) }

    /** Removes the connector and its sign-in from the phone, then tells the service. False when the phone could not store that. */
    suspend fun disconnect(id: String): Boolean = withContext(io + NonCancellable) {
        // A sign-in to it that still waits, or ends just now, must not bring it back.
        if (_state.value?.id == id) {
            connecting.withLock {
                waiting?.cancelAndJoin()
                _state.value = null
            }
        }
        val secret = store.secret(id)
        try {
            remove(id, secret)
        } catch (_: IOException) {
            return@withContext false
        }
        client.forget(id)
        if (secret != null) {
            try {
                withTimeoutOrNull(REVOKE_MILLIS) { signIn.revoke(secret) }
            } catch (_: IOException) {
                // The phone has forgotten the sign-in already.
            }
        }
        true
    }

    /** Removes the connector and its [secret], or neither: one that stays needs its sign-in for the next try. */
    private suspend fun remove(id: String, secret: ConnectorSecret?) {
        store.deleteSecret(id)
        try {
            store.update { list -> list.filter { it.id != id } }
        } catch (e: IOException) {
            secret?.let { store.putSecret(id, it) }
            throw e
        }
    }

    /** The connector with its tools as the service offers them now, unless they were read a moment ago. */
    suspend fun refreshed(id: String, maxAgeMillis: Long = TOOLS_AGE_MILLIS): Connector? = withContext(io) {
        val connector = store.find(id) ?: return@withContext null
        val age = now() - connector.toolsAt
        if (connector.tools.isNotEmpty() && age in 0 until maxAgeMillis) return@withContext connector
        val listed = signedIn(connector) { token -> client.listTools(McpServer(id, connector.url, connector.protocol, token)) }
        store.update { list ->
            list.map { if (it.id == id) it.copy(tools = listed.tools, toolsAt = now(), protocol = listed.protocol) else it }
        }
        store.find(id)
    }

    /** Calls [tool] and returns its `result`. */
    suspend fun call(connector: Connector, tool: ConnectorTool, arguments: JsonObject): JsonObject = withContext(io) {
        signedIn(connector) { token -> client.callTool(McpServer(connector.id, connector.url, connector.protocol, token), tool, arguments) }
    }

    /**
     * Runs [request] with a valid token. A 401 means the service did not carry the request out, so it is sent once more with a new
     * token; when there is none, the connector is marked and the user has to sign in.
     */
    private suspend fun <T> signedIn(connector: Connector, request: suspend (token: String?) -> T): T {
        val token = if (connector.auth == ConnectorAuth.NONE) null else tokenFor(connector, refused = null)
        try {
            return request(token)
        } catch (e: McpException) {
            when (e.reason) {
                McpException.Reason.SCOPE -> needSignIn(connector)
                McpException.Reason.SIGN_IN -> if (connector.auth != ConnectorAuth.OAUTH) needSignIn(connector)
                else -> throw e
            }
        }
        val next = tokenFor(connector, refused = token)
        return try {
            request(next)
        } catch (e: McpException) {
            if (e.reason == McpException.Reason.SIGN_IN || e.reason == McpException.Reason.SCOPE) needSignIn(connector)
            throw e
        }
    }

    /** The connector's token, renewed when it is about to end or when the service [refused] it. */
    private suspend fun tokenFor(connector: Connector, refused: String?): String =
        tokenLocks.getOrPut(connector.id) { Mutex() }.withLock {
            val secret = store.secret(connector.id) ?: needSignIn(connector)
            val ending = secret.expiresAt?.let { it - now() < RENEW_BEFORE_MILLIS } ?: false
            if (secret.accessToken != refused && !ending) return@withLock secret.accessToken
            if (secret.refreshToken == null) {
                // Without a way to renew it, a token is tried until the service refuses it.
                if (secret.accessToken == refused) needSignIn(connector)
                return@withLock secret.accessToken
            }
            // A service that renews by rotation ends the old token at once, so the new one must not get lost with a Stop.
            withContext(NonCancellable) {
                val renewed = signIn.refresh(secret) ?: needSignIn(connector)
                if (store.find(connector.id) != null) store.putSecret(connector.id, renewed)
                renewed.accessToken
            }
        }

    private fun needSignIn(connector: Connector): Nothing {
        try {
            store.update { list -> list.map { if (it.id == connector.id) it.copy(needsSignIn = true) else it } }
        } catch (_: IOException) {
            // The next call finds the same.
        }
        throw SignInNeededException(connector)
    }

    private suspend fun save(draft: ConnectorDraft, secret: ConnectorSecret) {
        client.forget(draft.id)
        val tools = client.listTools(McpServer(draft.id, draft.url, null, secret.accessToken))
        store.putSecret(draft.id, secret)
        add(draft, if (secret.server == null) ConnectorAuth.TOKEN else ConnectorAuth.OAUTH, tools)
    }

    private fun add(draft: ConnectorDraft, auth: ConnectorAuth, listed: McpToolList) {
        store.update { list ->
            val before = list.firstOrNull { it.id == draft.id }
            val connector = Connector(
                id = draft.id, name = draft.name, url = draft.url, auth = auth,
                permissions = before?.permissions ?: draft.permissions,
                enabled = before?.enabled ?: true, tools = listed.tools, toolsAt = now(), protocol = listed.protocol,
            )
            if (before == null) list + connector else list.map { if (it.id == draft.id) connector else it }
        }
    }

    private suspend fun change(id: String, change: (Connector) -> Connector): Boolean = withContext(io) {
        try {
            store.update { list -> list.map { if (it.id == id) change(it) else it } }
            true
        } catch (_: IOException) {
            false
        }
    }

    /** Runs one step of making a connection and turns what goes wrong into a state the screen can show. */
    private suspend fun making(draft: ConnectorDraft, step: suspend () -> String?): String? = connecting.withLock {
        val id = draft.id
        val name = draft.name
        _state.value = ConnectState(id, name, ConnectState.Phase.WORKING)
        fun failed(problem: ConnectProblem, detail: String? = null): String? {
            _state.value = ConnectState(id, name, ConnectState.Phase.FAILED, problem, detail?.let(::oneLine))
            return null
        }
        try {
            withContext(io) { step() }.also {
                if (it == null) _state.value = ConnectState(id, name, ConnectState.Phase.CONNECTED)
            }
        } catch (e: CancellationException) {
            _state.value = null
            throw e
        } catch (e: SignInException) {
            failed(e.problem, e.detail)
        } catch (e: McpException) {
            when (e.reason) {
                McpException.Reason.SIGN_IN ->
                    failed(if (draft.token != null) ConnectProblem.BAD_TOKEN else ConnectProblem.SIGN_IN_FAILED, e.detail)
                McpException.Reason.SCOPE -> failed(ConnectProblem.SIGN_IN_FAILED, e.detail)
                McpException.Reason.UNAVAILABLE -> failed(ConnectProblem.OFFLINE, e.detail)
                else -> failed(ConnectProblem.NOT_A_SERVER, e.detail)
            }
        } catch (_: ConnectorStoreException) {
            failed(ConnectProblem.NOT_SAVED)
        } catch (_: IOException) {
            failed(ConnectProblem.OFFLINE)
        } catch (e: IllegalArgumentException) {
            // An address or a header the HTTP client does not take.
            failed(ConnectProblem.NOT_A_SERVER, e.message)
        }
    }

    private companion object {
        const val SIGN_IN_LIFETIME_MILLIS = 10 * 60 * 1000L
        const val RENEW_BEFORE_MILLIS = 60 * 1000L
        const val TOOLS_AGE_MILLIS = 10 * 60 * 1000L
        const val REVOKE_MILLIS = 10_000L
    }
}
