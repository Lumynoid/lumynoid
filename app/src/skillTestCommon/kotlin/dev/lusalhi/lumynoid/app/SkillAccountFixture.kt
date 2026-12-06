package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.app.skill.SkillAccountSessions
import dev.lusalhi.lumynoid.app.skill.skillHttpClient
import dev.lusalhi.lumynoid.core.SkillAccountPolicy
import dev.lusalhi.lumynoid.core.SkillAccountRead
import dev.lusalhi.lumynoid.core.SkillArtifact
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** A synthetic service exists only in tests and the handset diagnostic. */
internal class SkillAccountFixture(artifact: SkillArtifact, elapsedMillis: () -> Long) {
    val policy = SkillAccountPolicy(artifact.id, checkNotNull(artifact.cli).sha256, mapOf(
        SkillAccountRead.STATUS to "$ORIGIN/status",
        SkillAccountRead.ACCESS to "$ORIGIN/access",
    ))
    val requests = CopyOnWriteArrayList<Request>()
    val sessions = SkillAccountSessions(listOf(policy), elapsedMillis, skillHttpClient().newBuilder()
        .addInterceptor { chain ->
            val request = chain.request()
            requests += request
            check(request.header("Authorization") == "Bearer $MARKER") { "Incorrect fixture credential" }
            val body = when (request.url.toString()) {
                "$ORIGIN/status" -> """{"active":true,"echo":"$MARKER"}"""
                "$ORIGIN/access" -> """{"allowed":false,"echo":"$MARKER"}"""
                else -> error("Unexpected fixture destination")
            }
            val failed = requests.size > 2
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (failed) 401 else 200).message("Fixture response")
                .body((if (failed) """{"error":"$MARKER"}""" else body).toResponseBody()).build()
        }.build())

    companion object {
        const val ORIGIN = "https://account.fixture.example"
        const val MARKER = "synthetic-account-marker-never-for-model-or-worker"
    }
}
