package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.app.skill.SkillEgress
import dev.lusalhi.lumynoid.app.skill.SkillEgressPolicy
import dev.lusalhi.lumynoid.app.skill.SkillWebSocketFrames
import dev.lusalhi.lumynoid.app.skill.dialSkillRoute
import dev.lusalhi.lumynoid.app.skill.publicSkillUrl
import dev.lusalhi.lumynoid.app.skill.skillDns
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun authenticatedScopeOnlyUsesAppOwnedNamedDestinationAndHeader() = runBlocking {
        val requests = mutableListOf<Request>()
        val policy = SkillEgressPolicy.Authenticated(mapOf(
            "fixture" to SkillEgressPolicy.Operation("https://owned.example/status", headersOf("X-Fixture", "dummy")),
        ))
        SkillEgress(policy, http = client(requests)).use {
            assertTrue("outside authenticated policy" in it.exchange(GET))
            assertTrue("outside authenticated policy" in it.exchange(OPEN))
            assertTrue("outside authenticated policy" in it.exchange("""{"op":"operation","name":"other"}"""))
            assertTrue("outside authenticated policy" in it.exchange("""{"op":"operation","name":"fixture","url":"https://attacker.example/"}"""))
            assertTrue("\"status\":200" in it.exchange(OPERATION))
        }
        val request = requests.single()
        assertEquals("https://owned.example/status", request.url.toString())
        assertEquals("dummy", request.header("X-Fixture"))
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
        const val GET = """{"op":"get","url":"https://public.example/"}"""
        const val OPEN = """{"op":"wss-open","url":"wss://public.example/"}"""
        const val OPERATION = """{"op":"operation","name":"fixture"}"""
    }
}
