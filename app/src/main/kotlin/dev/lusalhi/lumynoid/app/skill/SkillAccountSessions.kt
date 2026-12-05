package dev.lusalhi.lumynoid.app.skill

import dev.lusalhi.lumynoid.core.SkillAccountPairing
import dev.lusalhi.lumynoid.core.SkillAccountPolicy
import dev.lusalhi.lumynoid.core.SkillAccountRead
import dev.lusalhi.lumynoid.core.SkillAccounts
import dev.lusalhi.lumynoid.core.parseToolArguments
import java.io.IOException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/** Process-local, app-owned access. No account adapter or credential is passed to the worker. */
internal class SkillAccountSessions(
    policies: List<SkillAccountPolicy>,
    private val elapsedMillis: () -> Long,
    http: OkHttpClient? = null,
) : SkillAccounts {
    private class Registration(val policy: SkillAccountPolicy) {
        val destinations = policy.destinations.mapValues { (_, raw) ->
            requireNotNull(publicSkillUrl(raw)?.takeIf { it.query == null && it.toString() == raw })
        }
        var generation = Any()
        var session: Session? = null
    }

    private class Session(val credential: String, val expiresAt: Long) {
        val calls = HashSet<Call>()
    }

    private fun interface DispatchCheck { fun allowed(): Boolean }

    private val byId = policies.associate { it.skillId to Registration(it) }
    override val registrations: Map<String, SkillAccountPolicy> =
        java.util.Collections.unmodifiableMap(byId.mapValues { (_, registration) -> registration.policy })
    private val lock = Any()
    private val client by lazy {
        (http ?: skillHttpClient()).newBuilder().addNetworkInterceptor { chain ->
            val request = chain.request()
            if (request.tag(DispatchCheck::class.java)?.allowed() != true) throw IOException("Account session unavailable")
            chain.proceed(request)
        }.build()
    }

    fun proposal(skillId: String, credential: String): SkillAccountPairing {
        val registration = checkNotNull(byId[skillId])
        require(credential.length in 1..2_048 && credential.all { it in '!'..'~' }) { "Invalid credential" }
        val generation = synchronized(lock) { registration.generation }
        return SkillAccountPairing(registration.policy) {
            synchronized(lock) {
                if (generation !== registration.generation) false
                else {
                    registration.invalidate()
                    registration.session = Session(credential, elapsedMillis() + SESSION_LIFETIME_MS)
                    true
                }
            }
        }
    }

    override fun hasSession(policy: SkillAccountPolicy, read: SkillAccountRead): Boolean = synchronized(lock) {
        val registration = registration(policy) ?: return@synchronized false
        read in registration.destinations && registration.activeSession() != null
    }

    override fun revoke(skillId: String) {
        synchronized(lock) { byId[skillId]?.invalidate() }
    }

    override suspend fun read(policy: SkillAccountPolicy, read: SkillAccountRead): Boolean? {
        val registration = registration(policy) ?: return null
        val destination = registration.destinations[read] ?: return null
        val transport = client
        var usedSession: Session? = null
        var dispatched: Call? = null
        try {
            val flag = skillResponse({ callback ->
                synchronized(lock) {
                    val session = registration.activeSession() ?: return@synchronized null
                    usedSession = session
                    val request = Request.Builder().url(destination)
                        .header("Accept", "application/json")
                        .header("Authorization", "Bearer ${session.credential}")
                        .tag(DispatchCheck::class.java, DispatchCheck {
                            synchronized(lock) { registration.activeSession() === session }
                        }).build()
                    transport.newCall(request).also { call ->
                        dispatched = call
                        session.calls.add(call)
                        call.enqueue(callback)
                    }
                }
            }) { response ->
                if (response.code != 200) null else {
                    val body = response.boundedSkillBody(MAX_ACCOUNT_BODY)?.decodeToString(throwOnInvalidSequence = true)
                    val value = body?.let(::parseToolArguments)?.get(read.resultField) as? JsonPrimitive
                    value?.takeUnless { it.isString }?.booleanOrNull
                }
            }
            return synchronized(lock) { flag.takeIf { usedSession === registration.activeSession() } }
        } finally {
            synchronized(lock) { dispatched?.let { usedSession?.calls?.remove(it) } }
        }
    }

    private fun registration(policy: SkillAccountPolicy): Registration? =
        byId[policy.skillId]?.takeIf { it.policy === policy }

    private fun Registration.activeSession(): Session? {
        val current = session ?: return null
        if (elapsedMillis() < current.expiresAt) return current
        session = null
        current.calls.forEach(Call::cancel)
        return null
    }

    private fun Registration.invalidate() {
        generation = Any()
        val previous = session
        session = null
        previous?.calls?.forEach(Call::cancel)
    }
}

private const val SESSION_LIFETIME_MS = 15 * 60 * 1_000L
private const val MAX_ACCOUNT_BODY = 16 * 1024L
