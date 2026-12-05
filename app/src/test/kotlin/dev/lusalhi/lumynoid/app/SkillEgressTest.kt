package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.app.skill.SkillAccountSessions
import dev.lusalhi.lumynoid.app.skill.SkillEgress
import dev.lusalhi.lumynoid.app.skill.SkillEgressPolicy
import dev.lusalhi.lumynoid.app.skill.SkillWebSocketFrames
import dev.lusalhi.lumynoid.app.skill.SkillDownloads
import dev.lusalhi.lumynoid.app.skill.UnsupportedSkillArchive
import dev.lusalhi.lumynoid.app.skill.dialSkillRoute
import dev.lusalhi.lumynoid.app.skill.publicSkillUrl
import dev.lusalhi.lumynoid.app.skill.skillDns
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.CliSkillInvocation
import dev.lusalhi.lumynoid.core.CliSkillPackage
import dev.lusalhi.lumynoid.core.CliSkillRuntime
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.SkillAccountPolicy
import dev.lusalhi.lumynoid.core.SkillAccountRead
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillCatalog
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.UnfinishedTask
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillEgressTest {
    @Test fun offlineClosedAndPublicCannotUseAuthenticatedOperations() = runBlocking {
        val requests = mutableListOf<Request>()
        val http = client(requests)
        SkillEgress(SkillEgressPolicy.Offline, http = http).use {
            assertTrue("No network grant" in it.exchange(GET))
            assertTrue("No network grant" in it.exchange(OPEN))
        }
        SkillEgress(SkillEgressPolicy.Public, http = http).use {
            assertTrue("outside the public grant" in it.exchange(OPERATION))
            assertTrue("Invalid HTTPS request" in it.exchange("""{"op":"get","url":"https://public.example/","authorization":"fixture"}"""))
            it.close()
            assertTrue("No network grant" in it.exchange(GET))
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun sessionsReturnOnlyTypedFlagsAndExpireOrRevokeBeforeDispatch() = runBlocking {
        val artifact = SkillArtifact.fromNpmArchive(SkillRuntimeFixture.archive())
        var now = 0L
        val account = SkillAccountFixture(artifact) { now }
        val fixture = PairingFixture(this, artifact, account.sessions) { now }
        val sessions = account.sessions
        val policy = account.policy
        try {
            fixture.pair(ApprovalDecision.DENY)
            assertNull(sessions.read(policy, SkillAccountRead.STATUS))
            fixture.pair(ApprovalDecision.APPROVE, revokeWhilePending = true)
            assertNull(sessions.read(policy, SkillAccountRead.STATUS))
            assertTrue(account.requests.isEmpty())
            fixture.pair(ApprovalDecision.APPROVE)
            assertEquals(true, sessions.read(policy, SkillAccountRead.STATUS))
            assertEquals(false, sessions.read(policy, SkillAccountRead.ACCESS))
            assertNull(sessions.read(policy, SkillAccountRead.STATUS)) // 401 with a secret in its body
            now = ACCOUNT_LIFETIME_MS
            assertFalse(sessions.hasSession(policy, SkillAccountRead.STATUS))
            assertNull(sessions.read(policy, SkillAccountRead.STATUS))
            fixture.pair(ApprovalDecision.APPROVE)
            sessions.revoke(artifact.id)
            assertNull(sessions.read(policy, SkillAccountRead.ACCESS))
            assertEquals(listOf("/status", "/access", "/status"), account.requests.map { it.url.encodedPath })
            assertTrue(fixture.events.value.none { SkillAccountFixture.MARKER in it.toString() })
        } finally {
            fixture.close()
        }
    }

    @Test fun queuedAccountCallThatExpiresBeforeSendingWritesNoRequestBytes() = runBlocking {
        val artifact = SkillArtifact.fromNpmArchive(SkillRuntimeFixture.archive())
        val policy = SkillAccountPolicy(artifact.id, checkNotNull(artifact.cli).sha256,
            mapOf(SkillAccountRead.STATUS to "${SkillAccountFixture.ORIGIN}/status"))
        val now = AtomicLong()
        val preparedWithCredential = AtomicBoolean()
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 2_000
            val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(2, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val request = chain.request()
                    preparedWithCredential.set(request.header("Authorization") == "Bearer ${SkillAccountFixture.MARKER}")
                    now.set(ACCOUNT_LIFETIME_MS)
                    // Only the injected test client diverts the prepared HTTPS request to a socket we own.
                    chain.proceed(request.newBuilder().url("http://127.0.0.1:${server.localPort}/status").build())
                }.build()
            val sessions = SkillAccountSessions(listOf(policy), now::get, http)
            val fixture = PairingFixture(this, artifact, sessions, now::get)
            try {
                fixture.pair(ApprovalDecision.APPROVE)
                assertTrue(sessions.hasSession(policy, SkillAccountRead.STATUS))
                assertNull(sessions.read(policy, SkillAccountRead.STATUS))
                assertTrue("The clock must advance after the request is prepared with the credential", preparedWithCredential.get())
                server.accept().use { connection ->
                    connection.soTimeout = 2_000
                    assertEquals("The guard must close the connection before sending any HTTP bytes", -1, connection.getInputStream().read())
                }
            } finally {
                fixture.close()
            }
        }
    }

    private class PairingFixture(
        scope: CoroutineScope,
        private val artifact: SkillArtifact,
        private val sessions: SkillAccountSessions,
        elapsedMillis: () -> Long,
    ) {
        val events = MutableStateFlow<List<TaskEvent>>(emptyList())
        private val job = Job()
        private val runner = TaskRunner(
            llm = LlmPort { error("Pairing is not a model action") },
            events = object : EventRepository {
                override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?) = Unit
                override suspend fun append(conversationId: String, event: TaskEvent) { events.value += event }
                override fun observe(conversationId: String) = events
                override suspend fun history(conversationId: String) = events.value
                override suspend fun unfinishedTasks() = emptyList<UnfinishedTask>()
            },
            scope = CoroutineScope(scope.coroutineContext + job),
            elapsedMillis = elapsedMillis,
            resolveWorkspace = { ConversationWorkspace.Plain },
            skillCatalog = object : SkillCatalog {
                override suspend fun install(artifact: SkillArtifact) = error("Already installed")
                override suspend fun active() = listOf(artifact)
            },
            cliSkillRuntime = object : CliSkillRuntime {
                override val available = true
                override val accounts = sessions
                override suspend fun verifyInstall(packageRevision: CliSkillPackage) = error("Already installed")
                override suspend fun run(invocation: CliSkillInvocation) = error("Not a worker call")
            },
        )

        suspend fun pair(decision: ApprovalDecision, revokeWhilePending: Boolean = false) {
            val id = runner.submitSkillPair("chat", sessions.proposal(artifact.id, SkillAccountFixture.MARKER))
            withTimeout(5_000) {
                val pending = runner.pendingApprovals.first { it.values.any { value -> value.event.taskId == id } }
                    .values.single { it.event.taskId == id }
                if (revokeWhilePending) sessions.revoke(artifact.id)
                assertTrue(runner.resolve(pending.event.approval.id, decision))
                events.first { history -> history.any { it.taskId == id && (it is TaskEvent.TaskFinished || it is TaskEvent.TaskFailed) } }
            }
        }

        suspend fun close() = job.cancelAndJoin()
    }

    @Test fun downloadsRejectRedirectsOversizedBodiesAndCredentialBearingUrls() = runBlocking {
        val requests = mutableListOf<Request>()
        val url = "https://downloads.example/skill.tgz"
        val invalid = listOf("http://downloads.example/skill.tgz", "https://name:secret@downloads.example/skill.tgz",
            "$url?token=secret", "$url#fragment", "https://127.0.0.1/skill.tgz")
        suspend fun rejected(raw: String, downloads: SkillDownloads) {
            try {
                downloads.proposal(raw)
                throw AssertionError("Unsafe download succeeded")
            } catch (_: IOException) {
                // The proposal must not reach the installer.
            }
        }
        for (bad in invalid) rejected(bad, SkillDownloads(client(requests)))
        assertTrue(requests.isEmpty())
        rejected(url, SkillDownloads(client(requests, status = 302)))
        rejected(url, SkillDownloads(client(requests, length = CliSkillPackage.MAX_ARCHIVE_BYTES + 1)))
        val bytes = SkillRuntimeFixture.archive()
        val downloads = SkillDownloads(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(bytes.toResponseBody()).build()
        }.build())
        val proposal = downloads.proposal(url)
        assertEquals(url, proposal.source)
        assertEquals(SkillArtifact.fromNpmArchive(bytes).cli?.sha256, proposal.artifact.cli?.sha256)
        assertEquals(listOf(url, url, url), requests.map { it.url.toString() })
        assertTrue(requests.all { it.method == "GET" && it.header("Authorization") == null && it.header("Cookie") == null })
    }

    @Test fun downloadsRejectMismatchedSkillMetadataAndUnsupportedDependencies() = runBlocking {
        val packages = mapOf(
            "https://downloads.example/wrong-version.tgz" to SkillRuntimeFixture.archive(manifestVersion = "2.0.0"),
            "https://downloads.example/dependency.tgz" to SkillRuntimeFixture.archive(withDependency = true),
        )
        val installer = SkillDownloads(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(packages.getValue(request.url.toString()).toResponseBody()).build()
        }.build())
        for (url in packages.keys) {
            try {
                installer.proposal(url)
                throw AssertionError("Unsupported archive produced an installation proposal: $url")
            } catch (_: UnsupportedSkillArchive) {
                // Only a supported, immutable archive can reach the approval card.
            }
        }
    }

    @Test fun disallowsAmbiguousAndPrivateRoutesBeforeDnsAndRejectsMixedAnswers() = runBlocking {
        val invalid = listOf(
            "http://example.org/", "https://localhost./", "https://printer.local/", "https://ordinary.localhost./",
            "https://127.0.0.1/", "https://127.1/", "https://0177.0.0.1/", "https://[::ffff:127.0.0.1]/",
            "https://[fd00::1]/", "https://169.254.169.254/", "https://user@example.org/", "https://example.org/#fragment",
            "https://example.org\\@localhost/", "https://example.org:0/",
            "https://printer/", "https://printer./",
        )
        invalid.forEach { assertNull(it, publicSkillUrl(it)) }
        assertNull(publicSkillUrl("wss://10.0.0.1/", websocket = true))
        val dnsLookups = mutableListOf<String>()
        val dns = Dns { host ->
            dnsLookups += host
            listOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)), InetAddress.getLoopbackAddress())
        }
        SkillEgress(SkillEgressPolicy.Public, dns).use {
            assertTrue("not public" in it.exchange("""{"op":"get","url":"https://127.0.0.1/"}"""))
            assertTrue(dnsLookups.isEmpty())
            assertTrue("HTTPS request failed" in it.exchange(GET))
            assertTrue("WebSocket exchange failed" in it.exchange(OPEN))
        }
        assertEquals(listOf("public.example", "public.example"), dnsLookups)
    }

    @Test fun rejectsPublicAddressAssignedToTheDeviceEvenInMixedAnswer() {
        val assigned = InetAddress.getByName("2606:4700:4700::1111")
        val external = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
        val answer = skillDns(Dns { listOf(external, assigned) }, locallyAssigned = { it == assigned })
        assertThrows(UnknownHostException::class.java) { answer.lookup("public.example") }
        assertEquals(listOf(external), skillDns(Dns { listOf(external) }, { false }).lookup("public.example"))
    }

    @Test fun websocketUsesNextValidatedAddressWhenFirstConnectFails() {
        val first = InetSocketAddress(InetAddress.getByName("2606:4700:4700::1111"), 443)
        val second = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)), 443)
        val attempted = mutableListOf<SocketAddress>()
        val refused = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                attempted += endpoint
                throw IOException("Unreachable")
            }
        }
        val accepted = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) { attempted += endpoint }
        }
        val sockets = listOf(refused, accepted).iterator()
        dialSkillRoute(listOf(first, second), sockets::next).use {
            assertTrue(it === accepted)
            assertTrue(refused.isClosed)
            assertEquals(listOf(first, second), attempted)
        }
    }

    @Test fun boundsHttpResponsesAndDoesNotFollowRedirects() = runBlocking {
        val requests = mutableListOf<Request>()
        SkillEgress(SkillEgressPolicy.Public, http = client(requests, 302)).use {
            assertTrue("\"status\":302" in it.exchange(GET))
        }
        assertEquals(1, requests.size)
        SkillEgress(SkillEgressPolicy.Public, http = client(requests, length = 25 * 1024)).use {
            assertTrue("exceeds the size limit" in it.exchange(GET))
        }
    }

    @Test fun combinesFragmentsAndRespondsToPingWithMaskedPong() {
        val input = byteArrayOf(0x01, 2, 97, 98, 0x89.toByte(), 1, 42, 0x80.toByte(), 2, 99, 100)
        val output = ByteArrayOutputStream()
        assertEquals("abcd", SkillWebSocketFrames(ByteArrayInputStream(input), output).receiveText())
        val pong = output.toByteArray()
        assertEquals(0x8a.toByte(), pong[0])
        assertEquals(0x81.toByte(), pong[1])
        assertEquals(42, (pong[2].toInt() xor pong[6].toInt()) and 255)
    }

    @Test fun deniesOversizeLengthBeforeReadingFramePayload() {
        val input = ByteArrayInputStream(byteArrayOf(0x81.toByte(), 126, 32, 1, 42))
        val frames = SkillWebSocketFrames(input, ByteArrayOutputStream())
        assertThrows(IOException::class.java) { frames.receiveText() }
        assertEquals(42, input.read())
    }

    private fun client(requests: MutableList<Request>, status: Int = 200, length: Int = 3): OkHttpClient =
        OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val request = chain.request()
            requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .header("Location", "https://127.0.0.1/").body(ByteArray(length).toResponseBody()).build()
        }.build()

    private companion object {
        const val ACCOUNT_LIFETIME_MS = 15 * 60 * 1_000L
        const val GET = """{"op":"get","url":"https://public.example/"}"""
        const val OPEN = """{"op":"wss-open","url":"wss://public.example/"}"""
        const val OPERATION = """{"op":"operation","name":"fixture"}"""
    }
}
