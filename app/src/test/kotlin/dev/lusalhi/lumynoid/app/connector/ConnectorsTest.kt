package dev.lusalhi.lumynoid.app.connector

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL

/** Connecting services and calling them, against a service on this computer (AD-38). */
class ConnectorsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val services = mutableListOf<FakeService>()
    private val secrets = FakeSecrets()
    private var now = 1_000_000_000_000L
    private val file: File by lazy { File(folder.root, "connectors.json") }

    /** The app's process: stopping it ends whatever still waits. */
    private var process = CoroutineScope(SupervisorJob())

    @After
    fun stop() {
        process.cancel()
        services.forEach { it.close() }
    }

    private fun service(
        modern: Boolean = true, signIn: Boolean = false, stream: Boolean = false, tools: String = FakeService.TOOLS,
    ) = FakeService(modern, signIn, stream, tools).also { services += it }

    /** A new one reads the file again, as after the app was stopped. */
    private fun connectors(signInMillis: Long = 60_000) =
        Connectors(ConnectorStore(file, secrets), ConnectorHttp(), "test", process, { PAGE }, Dispatchers.IO, signInMillis) { now }

    private fun draft(service: FakeService, token: String = "", clientId: String = "") =
        checkNotNull(customDraft(service.url, "Notes", token, clientId, "", emptyList()))

    private suspend fun Connectors.signInTo(service: FakeService): Connector {
        back(service.approve(checkNotNull(connect(draft(service)))))
        return checkNotNull(find("notes"))
    }

    /** The browser opens [redirect]; the status and the page it gets. */
    private suspend fun open(redirect: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val connection = URL(redirect).openConnection() as HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        val status = connection.responseCode
        status to if (status == 200) connection.inputStream.readBytes().decodeToString() else ""
    }

    /** The browser brings the answer, and the app deals with it. */
    private suspend fun Connectors.back(redirect: String) {
        assertEquals(200 to PAGE, open(redirect))
        settled()
    }

    private suspend fun Connectors.settled(): Unit = withTimeout(10_000) {
        state.first { it?.phase == ConnectState.Phase.CONNECTED || it?.phase == ConnectState.Phase.FAILED }
        signingIn.first { !it }
    }

    private suspend fun Connectors.search(connector: Connector = checkNotNull(find("notes"))): JsonObject =
        call(connector, connector.tools.first { it.name == "search" }, jsonOf("query" to "x"))

    private suspend fun failure(action: suspend () -> Unit): IOException? = try {
        action()
        null
    } catch (e: IOException) {
        e
    }

    // ---- The protocol ----

    @Test
    fun anOpenServiceIsConnectedAtOnceAndAsksForEverythingAtFirst() = runBlocking {
        val service = service()
        val connectors = connectors()
        assertNull(connectors.connect(draft(service)))
        assertEquals(ConnectState.Phase.CONNECTED, connectors.state.value?.phase)
        val connector = connectors.current().single()
        assertEquals("notes", connector.id)
        assertEquals(ConnectorAuth.NONE, connector.auth)
        assertEquals(ConnectorPermissions(ConnectorAccess.ASK, ConnectorAccess.ASK, ConnectorAccess.ASK), connector.permissions)
        assertEquals(listOf(ConnectorGroup.READ, ConnectorGroup.CHANGE, ConnectorGroup.DELETE), connector.tools.map { it.group })
        assertEquals(listOf("Search pages", "Create page", "Delete a page"), connector.tools.map { it.title })
        // Another start of the app finds the same.
        assertEquals(connector, connectors().current().single())
    }

    @Test
    fun aCallCarriesWhatTheNewestProtocolAsksForAndNoToken() = runBlocking {
        val service = service()
        val connectors = connectors()
        connectors.connect(draft(service))
        connectors.search()
        val call = service.calls("tools/call").single()
        assertEquals("2026-07-28", call.header("mcp-protocol-version"))
        assertEquals("tools/call", call.header("mcp-method"))
        assertEquals("search", call.header("mcp-name"))
        assertEquals("application/json", call.header("content-type"))
        assertNull(call.header("authorization"))
        val params = call.rpc.getValue("params").jsonObject
        assertEquals(jsonOf("query" to "x"), params["arguments"])
        assertEquals("2026-07-28", params.getValue("_meta").jsonObject["io.modelcontextprotocol/protocolVersion"].text())
        assertTrue(service.calls("initialize").isEmpty())
    }

    @Test
    fun aServiceThatOnlyKnowsSessionsGetsOneAndKeepsIt() = runBlocking {
        val service = service(modern = false, stream = true)
        val connectors = connectors()
        connectors.connect(draft(service))
        assertEquals("2025-06-18", connectors.current().single().protocol)
        connectors.search()
        connectors.search()
        assertEquals(1, service.calls("initialize").size)
        assertEquals(1, service.calls("notifications/initialized").size)
        val calls = service.calls("tools/call")
        assertEquals(2, calls.size)
        assertTrue(calls.all { it.header("mcp-session-id") == "session-0" && it.header("mcp-protocol-version") == "2025-06-18" })
        assertFalse("_meta" in calls.first().rpc.getValue("params").jsonObject)
    }

    @Test
    fun aSessionTheServiceForgotIsStartedAgainAndTheCallRunsOnce() = runBlocking {
        val service = service(modern = false)
        val connectors = connectors()
        connectors.connect(draft(service))
        service.dropSession()
        var ran = 0
        service.onCall = { ran++; """{"content":[{"type":"text","text":"ok"}]}""" }
        assertEquals("ok", resultText(connectors.search()))
        assertEquals(1, ran)
        assertEquals(2, service.calls("initialize").size)
    }

    @Test
    fun aRefusalThatDoesNotClearlyEndTheSessionIsNotFollowedByTheSameCall() = runBlocking {
        val service = service(modern = false)
        val connectors = connectors()
        connectors.connect(draft(service))
        service.dropSession()
        service.droppedStatus = 400
        assertEquals(McpException.Reason.REFUSED, (failure { connectors.search() } as McpException).reason)
        assertEquals(1, service.calls("tools/call").size)
        // The next call starts a new session, so the service works again.
        connectors.search()
        assertEquals(2, service.calls("initialize").size)

        service.callStatus = 403
        assertNotNull(failure { connectors.search() })
        assertEquals(3, service.calls("tools/call").size)
        assertEquals(2, service.calls("initialize").size)
    }

    @Test
    fun anAnswerInAStreamIsLimitedByItsBytesNotItsLetters() {
        val other = "data: {\"x\":\"${"é".repeat(45)}\"}\n\n"
        // 240 bytes, but only 150 letters.
        val stream = other + other + "data: {\"id\":1,\"result\":{}}\n\n"
        assertNotNull(Buffer().writeUtf8(stream).readRpcReply(1, maxBytes = 400))
        assertTrue(runCatching { Buffer().writeUtf8(stream).readRpcReply(1, maxBytes = 200) }.exceptionOrNull() is IOException)
    }

    @Test
    fun aCallThatBrokeIsNeverSentTwice() = runBlocking {
        for (modern in listOf(true, false)) {
            val service = service(modern = modern)
            file.delete()
            val connectors = connectors()
            connectors.connect(draft(service))
            service.onCall = { null }
            assertNotNull(failure { connectors.search() })
            service.onCall = { "{}" }
            service.callStatus = 502
            val broken = failure { connectors.search() } as McpException
            assertTrue(broken.mayHaveRun)
            assertEquals(2, service.calls("tools/call").size)
        }
    }

    @Test
    fun aToolListInPagesIsReadToItsEndAndNothingTwice() = runBlocking {
        val first = """{"tools":[{"name":"a","inputSchema":{}},{"name":"a","inputSchema":{}},{"name":"bad name"},{"noName":1}],"nextCursor":"next"}"""
        val service = service(tools = first)
        val connectors = connectors()
        // The same page comes back for every cursor, so the reader's own limit has to end it.
        connectors.connect(draft(service))
        assertEquals(listOf("a"), connectors.current().single().tools.map { it.name })
        assertEquals(20, service.calls("tools/list").size)
        assertEquals("next", service.calls("tools/list")[1].rpc.getValue("params").jsonObject["cursor"].text())
    }

    @Test
    fun aLinkThatIsNoServerSaysSoAndLeavesNothingBehind() = runBlocking {
        val service = service()
        val connectors = connectors()
        val wrong = checkNotNull(customDraft("${service.origin}/nothing", "", "", "", "", emptyList()))
        assertNull(connectors.connect(wrong))
        assertEquals(ConnectState.Phase.FAILED, connectors.state.value?.phase)
        assertEquals(ConnectProblem.NOT_A_SERVER, connectors.state.value?.problem)
        assertTrue(connectors.current().isEmpty())
        assertFalse(file.exists())
    }

    // ---- Signing in ----

    @Test
    fun signingInRegistersTheAppProtectsTheCodeAndStoresTheTokenOnlyAsASecret() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        val page = checkNotNull(connectors.connect(draft(service)))
        assertEquals(ConnectState.Phase.IN_BROWSER, connectors.state.value?.phase)
        assertTrue(connectors.current().isEmpty())

        val asked = queryOf(page)
        assertTrue(page.startsWith("${service.origin}/authorize?"))
        assertEquals("S256", asked["code_challenge_method"])
        assertEquals("client-1", asked["client_id"])
        assertEquals("read write", asked["scope"])
        assertEquals(service.url, asked["resource"])
        val redirect = asked.getValue("redirect_uri")
        assertTrue(redirect, Regex("http://localhost:\\d+/callback").matches(redirect))
        val registration = Json(service.seen.single { it.path == "/register" }.body)
        assertEquals(strings(redirect), registration["redirect_uris"])
        assertEquals("native", registration["application_type"].text())
        assertEquals("none", registration["token_endpoint_auth_method"].text())

        // The app has to stay alive until the browser is back.
        assertTrue(connectors.signingIn.value)
        connectors.back(service.approve(page))
        assertFalse(connectors.signingIn.value)
        assertEquals(ConnectState.Phase.CONNECTED, connectors.state.value?.phase)
        val connector = connectors.current().single()
        assertEquals(ConnectorAuth.OAUTH, connector.auth)
        connectors.search()
        val token = service.tokens.single()
        assertEquals("Bearer $token", service.calls("tools/call").single().header("authorization"))
        assertFalse(token in file.readText())
        assertFalse("refresh-" in file.readText())
        assertEquals(setOf("connector-notes"), secrets.values.keys)
    }

    @Test
    fun anAnswerThatDoesNotBelongToTheWaitingSignInChangesNothing() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        val page = checkNotNull(connectors.connect(draft(service)))
        val before = connectors.state.value
        val redirect = service.approve(page)
        val address = redirect.substringBefore('?')
        // Twice the same name is no answer either, and nothing but the address itself is there.
        for (wrong in listOf(address, "$address?code=stolen", "$address?code=stolen&state=other", "$redirect&state=other", redirect.replace("/callback", "/"))) {
            assertEquals(wrong, 404, open(wrong).first)
        }
        assertEquals(before, connectors.state.value)
        assertTrue(service.seen.none { it.path == "/token" })
        // Silent connections, as browsers make them ahead of time, do not hold the real one up.
        val port = URL(redirect).port
        val silent = List(3) { Socket("127.0.0.1", port) }
        connectors.back(redirect)
        assertEquals(1, connectors.current().size)
        // It counts only once: the address is gone.
        assertNotNull(failure { open(redirect) })
        assertEquals(1, service.seen.count { it.path == "/token" })
        silent.forEach { it.close() }
    }

    @Test
    fun aNoOnThePageAndAnotherIssuerConnectNothing() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        fun refusal(page: String) = queryOf(page).let { "${it["redirect_uri"]}?error=access_denied&state=${it["state"]}" }

        connectors.back(refusal(checkNotNull(connectors.connect(draft(service)))))
        assertEquals(ConnectProblem.DECLINED, connectors.state.value?.problem)
        assertNull(connectors.state.value?.detail)

        connectors.back(service.approve(checkNotNull(connectors.connect(draft(service))), "&iss=https%3A%2F%2Fevil.example"))
        assertEquals(ConnectProblem.SIGN_IN_FAILED, connectors.state.value?.problem)

        service.extraMetadata = ""","authorization_response_iss_parameter_supported":true"""
        connectors.back(service.approve(checkNotNull(connectors.connect(draft(service)))))
        assertEquals(ConnectProblem.SIGN_IN_FAILED, connectors.state.value?.problem)

        assertTrue(connectors.current().isEmpty())
        assertTrue(secrets.values.isEmpty())
        assertTrue(service.seen.none { it.path == "/token" })
        connectors.back(service.approve(checkNotNull(connectors.connect(draft(service))), "&iss=${service.origin}"))
        assertEquals(1, connectors.current().size)
    }

    @Test
    fun aSignInEndsWhenNobodyComesBackOrTheUserLeavesOrStartsAnother() = runBlocking {
        val service = service(signIn = true)
        val short = connectors(signInMillis = 100)
        val late = service.approve(checkNotNull(short.connect(draft(service))))
        short.settled()
        assertEquals(ConnectProblem.SIGN_IN_OVER, short.state.value?.problem)
        assertNotNull(failure { open(late) })

        val connectors = connectors()
        val left = service.approve(checkNotNull(connectors.connect(draft(service))))
        connectors.clearState()
        withTimeout(5_000) { connectors.signingIn.first { !it } }
        assertNull(connectors.state.value)
        assertNotNull(failure { open(left) })

        val first = service.approve(checkNotNull(connectors.connect(draft(service))))
        val second = service.approve(checkNotNull(connectors.connect(draft(service))))
        // The address may be the same one again, but the first answer does not count any more.
        assertEquals(404, open(first).first)
        connectors.back(second)
        assertEquals(1, connectors.current().size)

        connectors.connect(draft(service))
        connectors.browserMissing()
        withTimeout(5_000) { connectors.signingIn.first { !it } }
        assertEquals(ConnectProblem.NO_BROWSER, connectors.state.value?.problem)
        assertEquals(1, connectors.current().size)
    }

    @Test
    fun aTakenPortIsNoProblemUnlessTheUsersOwnAppNeedsIt() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        ServerSocket().use { taken ->
            taken.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), URL(SignInReturn.OWN_APP_REDIRECT).port))
            connectors.signInTo(service)
            assertNull(connectors.connect(draft(service, clientId = "my-app")))
            assertEquals(ConnectProblem.SIGN_IN_FAILED, connectors.state.value?.problem)
        }
        val page = checkNotNull(connectors.connect(draft(service, clientId = "my-app")))
        assertEquals(SignInReturn.OWN_APP_REDIRECT, queryOf(page)["redirect_uri"])
    }

    @Test
    fun aServiceThatDoesNotTakeTheAppOrCannotProtectTheSignInSaysWhy() = runBlocking {
        suspend fun problem(change: FakeService.() -> Unit): ConnectState? {
            val service = service(signIn = true).apply(change)
            return connectors().also { assertNull(it.connect(draft(service))) }.state.value
        }
        assertEquals(ConnectProblem.APP_NOT_ACCEPTED, problem { registers = false }?.problem)
        val refused = problem { registrationStatus = 400 }
        assertEquals(ConnectProblem.APP_NOT_ACCEPTED, refused?.problem)
        assertEquals("Only known apps", refused?.detail)
        assertEquals(ConnectProblem.SIGN_IN_FAILED, problem { pkceMethods = """["plain"]""" }?.problem)
        // The metadata of another service or another issuer is not this one's.
        assertEquals(ConnectProblem.SIGN_IN_FAILED, problem { resource = "https://other.example/mcp" }?.problem)
        assertEquals(ConnectProblem.NOT_A_SERVER, problem { issuer = "https://other.example" }?.problem)
        for (bad in listOf("nonsense", "", "mailto:a@example.com", "https://", "http://10.0.0.1")) {
            assertEquals(bad, ConnectProblem.SIGN_IN_FAILED, problem { authorizationServer = bad }?.problem)
        }
        assertTrue(secrets.values.isEmpty())
    }

    @Test
    fun anAppOfTheUsersOwnIsUsedInsteadOfRegistering() = runBlocking {
        val service = service(signIn = true).apply { registers = false }
        val connectors = connectors()
        val page = checkNotNull(connectors.connect(draft(service, clientId = "my-app")))
        assertEquals("my-app", queryOf(page)["client_id"])
        connectors.back(service.approve(page))
        assertEquals("my-app", service.seen.single { it.path == "/token" }.form["client_id"])
        // Signing in again uses it too.
        assertEquals("my-app", connectors.draftOf(connectors.current().single()).clientId)
    }

    @Test
    fun anAppOfTheUsersOwnIsKeptAtAServiceThatRegistersAppsToo() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        connectors.back(service.approve(checkNotNull(connectors.connect(draft(service, clientId = "my-app")))))
        assertEquals("my-app", connectors.draftOf(connectors.current().single()).clientId)
        // An app that registered itself does it again, with the address the browser then comes back to.
        connectors.signInTo(service)
        assertNull(connectors.draftOf(connectors.current().single()).clientId)
    }

    @Test
    fun aPastedTokenIsCheckedBeforeItIsStored() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        assertNull(connectors.connect(draft(service, token = "wrong")))
        assertEquals(ConnectProblem.BAD_TOKEN, connectors.state.value?.problem)
        assertTrue(connectors.current().isEmpty() && secrets.values.isEmpty())
        service.tokens += "right"
        connectors.connect(draft(service, token = " Bearer right\n"))
        assertEquals(ConnectorAuth.TOKEN, connectors.current().single().auth)
        service.tokens.clear()
        assertTrue(failure { connectors.search() } is SignInNeededException)
        assertTrue(connectors.current().single().needsSignIn)
        // The form takes another token for the same link and keeps the connector.
        service.tokens += "new"
        connectors.setAccess("notes", ConnectorGroup.READ, ConnectorAccess.ALLOW)
        connectors.connect(checkNotNull(customDraft(service.url, "Notes", "new", "", "", connectors.current())))
        val connector = connectors.current().single()
        assertEquals("notes", connector.id)
        assertEquals(ConnectorAccess.ALLOW, connector.permissions.read)
        assertFalse(connector.needsSignIn)
    }

    @Test
    fun aTokenOfAnUnknownKindIsNotUsed() = runBlocking {
        for (kind in listOf(null, "mac")) {
            val service = service(signIn = true).apply { tokenType = kind }
            val connectors = connectors()
            connectors.back(service.approve(checkNotNull(connectors.connect(draft(service)))))
            assertEquals(ConnectProblem.SIGN_IN_FAILED, connectors.state.value?.problem)
            assertTrue(secrets.values.isEmpty())
        }
    }

    // ---- Keeping the sign-in ----

    @Test
    fun aTokenThatEndsIsRenewedOnceEvenWhenManyCallsNeedIt() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        val connector = connectors.signInTo(service)
        now += 3600 * 1000L
        List(5) { async(Dispatchers.IO) { connectors.search(connector) } }.awaitAll()
        val renewals = service.seen.filter { it.form["grant_type"] == "refresh_token" }
        assertEquals(1, renewals.size)
        assertEquals(service.url, renewals.single().form["resource"])
        // The new refresh token replaced the old one, so the next renewal works too.
        now += 3600 * 1000L
        connectors().search(connector)
        assertEquals(2, service.seen.count { it.form["grant_type"] == "refresh_token" })
    }

    @Test
    fun aRefusedTokenIsRenewedAndTheCallRunsOnce() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        val connector = connectors.signInTo(service)
        service.tokens.clear()
        var ran = 0
        service.onCall = { ran++; "{}" }
        connectors.search(connector)
        assertEquals(1, ran)
        assertFalse(connectors.current().single().needsSignIn)
    }

    @Test
    fun aSignInTheServiceEndedNeedsTheUserButATroubledServiceDoesNot() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        val connector = connectors.signInTo(service)
        service.tokens.clear()
        service.refreshError = "temporarily_unavailable"
        assertTrue(failure { connectors.search(connector) } is SignInException)
        assertFalse(connectors.current().single().needsSignIn)

        service.refreshError = "invalid_grant"
        assertTrue(failure { connectors.search(connector) } is SignInNeededException)
        assertTrue(connectors.current().single().needsSignIn)

        // Signing in again keeps what the user allowed.
        connectors.setAccess("notes", ConnectorGroup.READ, ConnectorAccess.ALLOW)
        connectors.setEnabled("notes", false)
        service.refreshError = null
        connectors.back(service.approve(checkNotNull(connectors.connect(connectors.draftOf(connectors.current().single())))))
        assertFalse(connectors.current().single().needsSignIn)
        assertEquals(ConnectorAccess.ALLOW, connectors.current().single().permissions.read)
        assertFalse(connectors.current().single().enabled)
    }

    @Test
    fun disconnectingForgetsTheSecretAndTellsTheService() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        connectors.signInTo(service)
        val token = service.refreshToken
        assertTrue(connectors.disconnect("notes"))
        assertTrue(connectors.current().isEmpty())
        assertTrue(secrets.values.isEmpty())
        assertTrue(connectors().current().isEmpty())
        assertEquals(token, service.seen.single { it.path == "/revoke" }.form["token"])
    }

    @Test
    fun aSignInThatStillWaitsCannotBringADisconnectedServiceBack() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        connectors.signInTo(service)
        val redirect = service.approve(checkNotNull(connectors.connect(connectors.draftOf(connectors.current().single()))))
        assertTrue(connectors.disconnect("notes"))
        assertNull(connectors.state.value)
        assertFalse(connectors.signingIn.value)
        assertNotNull(failure { open(redirect) })
        assertTrue(connectors.current().isEmpty() && secrets.values.isEmpty())
    }

    @Test
    fun aServiceThatCouldNotBeRemovedKeepsItsSignIn() = runBlocking {
        val service = service(signIn = true)
        val connectors = connectors()
        connectors.signInTo(service)
        // The list is written to this name first.
        val blocked = File(file.path + ".new").also { assertTrue(it.mkdir()) }
        assertFalse(connectors.disconnect("notes"))
        assertEquals(1, connectors.current().size)
        connectors.search()
        assertTrue(blocked.delete())
        assertTrue(connectors.disconnect("notes"))
        assertEquals(1, service.seen.count { it.path == "/revoke" })
    }

    @Test
    fun aPhoneThatCannotStoreTheSecretConnectsNothing() = runBlocking {
        val service = service(signIn = true).apply { tokens += "right" }
        secrets.failPut = true
        val connectors = connectors()
        connectors.connect(draft(service, token = "right"))
        assertEquals(ConnectProblem.NOT_SAVED, connectors.state.value?.problem)
        assertTrue(connectors.current().isEmpty())
    }

    @Test
    fun aBrokenFileIsAnEmptyListAndIsPutAside() {
        file.writeText("{ not json")
        assertTrue(connectors().current().isEmpty())
        assertEquals("{ not json", File(file.path + ".unreadable").readText())
    }

    @Test
    fun aListThatCannotBeReadIsNotWrittenOver() = runBlocking {
        file.writeText("the list")
        file.setReadable(false)
        assumeFalse("Runs as root, who can read everything", file.canRead())
        val connectors = connectors()
        assertTrue(connectors.current().isEmpty())
        connectors.connect(draft(service()))
        assertEquals(ConnectProblem.NOT_SAVED, connectors.state.value?.problem)
        file.setReadable(true)
        assertEquals("the list", file.readText())
    }

    private fun Json(text: String): JsonObject = checkNotNull(jsonObjectOrNull(text))

    private companion object {
        const val PAGE = "<p>You can go back now – é</p>"
    }
}
