package dev.lusalhi.lumynoid.app

import android.content.Context
import dev.lusalhi.lumynoid.app.skill.SkillEgress
import dev.lusalhi.lumynoid.app.skill.SkillEgressPolicy
import dev.lusalhi.lumynoid.userland.skill.IsolatedSkillWorker
import dev.lusalhi.lumynoid.userland.skill.SkillWorkerResult
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

private const val ENTRYPOINT = "index.cjs"
private const val PROTECTED_MARKER = "protected-marker"
private const val NO_GRANT = """{"ok":false,"error":"No network grant"}"""
private const val READY_TIMEOUT_MS = 30_000L
private const val HOLD_TIMEOUT_MS = 1_000L
private val READY_URL = Regex("https://fixture\\.invalid/[1-9][0-9]*")

internal suspend fun checkSkillIsolation(context: Context, fixture: ByteArray): String = withContext(Dispatchers.IO) {
    val worker = IsolatedSkillWorker(context)
    worker.install(fixture.inputStream(), SkillRuntimeFixture.ID, ENTRYPOINT).requireExit("Instalasi paket uji", 0)

    val directory = Files.createTempDirectory(context.filesDir.toPath(), "skill-controls-").toFile()
    try {
        val controls = listOf("private", "workspace", "other-workspace", "skill-data", "credential").map { name ->
            directory.resolve(name).apply { writeText(PROTECTED_MARKER) }
        }
        val paths = controls.map { it.absolutePath }
        for ((mode, exitCode) in listOf("finish" to 0, "failure" to 17, "cancel" to null, "timeout" to null)) {
            val ready = CompletableDeferred<Unit>()
            val grant = SkillEgress(SkillEgressPolicy.Public)
            grant.use {
                suspend fun run(mode: String): SkillWorkerResult = worker.run(
                    fixture.inputStream(), SkillRuntimeFixture.ID, ENTRYPOINT,
                    listOf(mode, SkillRuntimeFixture.ECHO) + paths,
                    SkillRuntimeFixture.INPUT.byteInputStream(),
                    broker = { line ->
                        val request = JSONObject(line)
                        // This signal follows the fixture's isolation checks and successful WSS open.
                        if (request.optString("op") == "get" && READY_URL.matches(request.optString("url"))) {
                            ready.complete(Unit)
                            NO_GRANT
                        } else {
                            grant.exchange(line)
                        }
                    },
                )

                if (exitCode != null) {
                    val result = run(mode)
                    result.requireExit(mode, exitCode)
                    check(ready.isCompleted && "isolated input and sockets verified" in result.output) {
                        "$mode: penanda pemeriksaan isolasi atau kesiapan WSS tidak diterima."
                    }
                } else {
                    coroutineScope {
                        val invocation = async { run("hold") }
                        try {
                            val reachedReady = withTimeoutOrNull(READY_TIMEOUT_MS) {
                                select {
                                    ready.onAwait { true }
                                    invocation.onAwait { error("$mode: worker berhenti sebelum siap (kode ${it.exitCode}).") }
                                }
                            }
                            check(reachedReady == true && invocation.isActive) { "$mode: worker tidak aktif setelah WSS dibuka." }
                            if (mode == "timeout") {
                                val result = withTimeoutOrNull(HOLD_TIMEOUT_MS) { invocation.await() }
                                check(result == null) { "timeout: worker berhenti sebelum tenggat (kode ${result?.exitCode})." }
                            }
                        } finally {
                            invocation.cancelAndJoin()
                        }
                        check(invocation.isCancelled) { "$mode: pembatalan pemanggilan worker tidak teramati." }
                    }
                }
            }
            check(grant.exchange("""{"op":"wss-send","text":"after invocation"}""") == NO_GRANT) {
                "$mode: broker tidak menolak pengiriman setelah pemanggilan berakhir."
            }
            check(controls.all { it.readText() == PROTECTED_MARKER }) { "$mode: penanda berkas sintetis berubah." }
        }
        "Salinan input tetap utuh; akses berkas sintetis dan soket loopback langsung ditolak. " +
            "Setelah WSS dibuka, pemanggilan kembali saat selesai/gagal, atau dibatalkan dan ditunggu saat batal/tenggat; broker menolak kirim ulang."
    } finally {
        directory.deleteRecursively()
    }
}

internal suspend fun checkSkillEgress(context: Context, fixture: ByteArray): String {
    val worker = IsolatedSkillWorker(context)
    for ((label, policy) in listOf(
        "Luring awal" to SkillEgressPolicy.Offline,
        "Izin publik" to SkillEgressPolicy.Public,
        "Luring baru" to SkillEgressPolicy.Offline,
    )) {
        val public = policy == SkillEgressPolicy.Public
        val result = SkillEgress(policy).use { grant ->
            worker.run(
                fixture.inputStream(), SkillRuntimeFixture.ID, ENTRYPOINT,
                listOf("network", SkillRuntimeFixture.ECHO, if (public) "public" else "offline"),
                input = null,
                broker = grant::exchange,
            )
        }
        result.requireExit(label, 0)
        val marker = if (public) "two HTTPS origins and WSS verified" else "offline network denied"
        check(marker in result.output) { "$label: penanda hasil jaringan tidak diterima." }
    }
    return "Luring awal dan luring baru menolak HTTPS/WSS. Dengan izin publik, dua host HTTPS dan gema WSS berhasil; " +
        "rute loopback dan operasi yang memerlukan izin autentikasi ditolak."
}

private fun SkillWorkerResult.requireExit(scenario: String, expected: Int) {
    check(exitCode == expected) { "$scenario: kode keluar $exitCode, semestinya $expected." }
}
