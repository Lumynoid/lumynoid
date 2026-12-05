package dev.lusalhi.lumynoid.app

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import dev.lusalhi.lumynoid.app.skill.AndroidCliSkillRuntime
import dev.lusalhi.lumynoid.app.skill.SkillDownloads
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ApprovalResolution
import dev.lusalhi.lumynoid.core.CliSkillInvocation
import dev.lusalhi.lumynoid.core.CliSkillPackage
import dev.lusalhi.lumynoid.core.CliSkillRuntime
import dev.lusalhi.lumynoid.core.FailureReason
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.SkillAccountRead
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillInput
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.data.LumynoidData
import dev.lusalhi.lumynoid.userland.UserlandRuntime
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val INSTALL = "skill_install"
private const val PAIR = "skill_account_pair"
private const val RUN = "skill_run"
private const val DENY_PROMPT = "Skenario uji: tolak eksekusi skill."
private const val APPROVE_PROMPT = "Skenario uji: setujui eksekusi skill."
private const val NETWORK_MARKER = "two HTTPS origins and WSS verified"
private const val OFFLINE_PROMPT = "Skenario uji: jalankan perintah luring"
private const val ACCOUNT_PROMPT = "Skenario uji: baca akun "
private const val GATE_TIMEOUT_MS = 20_000L
private const val WORKER_TIMEOUT_MS = 90_000L
private const val OTHER_SKILL = "second-runtime-fixture"
private const val SESSION_TIMEOUT_MS = 15 * 60 * 1_000L

internal suspend fun checkSkillApproval(context: Context, fixture: ByteArray): String = withContext(Dispatchers.IO) {
    val artifact = SkillArtifact.fromNpmArchive(fixture)
    val archiveSha256 = checkNotNull(artifact.cli).sha256
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "skill-approval-").toFile()
    try {
        val isolated = SkillApprovalContext(context.applicationContext, root)
        val model = SkillApprovalModel()
        val sessionTimeOffset = AtomicLong()
        val account = SkillAccountFixture(artifact) { SystemClock.elapsedRealtime() + sessionTimeOffset.get() }
        val runtime = ObservedSkillRuntime(AndroidCliSkillRuntime(isolated, accounts = account.sessions))
        lateinit var runner: TaskRunner
        LumynoidData(
            isolated,
            deleteWhenIdle = { id, delete -> runner.deleteWhenIdle(id, delete) },
            withLifecycle = { action -> runner.withConversationLifecycle(action) },
            deleteWorkspace = { id -> UserlandRuntime.deleteWorkspace(isolated, id) },
        ).use { data ->
            val runnerJob = Job()
            try {
                runner = TaskRunner(
                    model, data.events, CoroutineScope(runnerJob + Dispatchers.Default),
                    elapsedMillis = SystemClock::elapsedRealtime,
                    maxLlmCalls = { 2 },
                    resolveWorkspace = data.conversations::workspace,
                    instructionsForWorkspace = data.projects::instructionsForWorkspace,
                    skillCatalog = data.skills,
                    cliSkillRuntime = runtime,
                )
                val conversationId = approvalWait(GATE_TIMEOUT_MS, "menyiapkan percakapan uji") {
                    data.conversations.create("Uji persetujuan skill").id
                }
                SkillApprovalTrace(data, runner, conversationId)
                    .verify(artifact, archiveSha256, isolated.filesDir, runtime, model, account, fixture) {
                        sessionTimeOffset.addAndGet(SESSION_TIMEOUT_MS)
                    }
            } finally {
                withContext(NonCancellable) { runnerJob.cancelAndJoin() }
            }
        }
        "Persetujuan disimulasikan: penolakan tidak memasang atau menjalankan skill. " +
            "Arsip SHA-256 $archiveSha256 terpasang tanpa postinstall; akses HTTPS/WSS per panggilan tetap terpisah. " +
            "Perintah luring dan dua pembacaan akun uji dipakai ulang; respons gagal juga tidak membocorkan token. " +
            "Skill lain, operasi atau tujuan berbeda, sesi kedaluwarsa atau dicabut, dan revisi pengganti ditolak. " +
            "Arsip lokal dan HTTPS yang sama diuji."
    } finally {
        check(root.deleteRecursively()) { "Penyimpanan sementara uji tidak terhapus." }
    }
}

private class SkillApprovalTrace(
    private val data: LumynoidData,
    private val runner: TaskRunner,
    private val conversationId: String,
) {
    suspend fun verify(
        artifact: SkillArtifact,
        archiveSha256: String,
        filesDir: File,
        runtime: ObservedSkillRuntime,
        model: SkillApprovalModel,
        account: SkillAccountFixture,
        fixture: ByteArray,
        expireAccount: () -> Unit,
    ) {
        val declinedInstall = requestInstall(artifact, archiveSha256)
        check(runtime.installs.get() == 0 && data.skills.active().isEmpty()) { "Skill dipasang sebelum izin." }
        val deniedInstallEvents = decide(declinedInstall, ApprovalDecision.DENY)
        check((deniedInstallEvents.last() as? TaskEvent.TaskFailed)?.reason == FailureReason.APPROVAL_DENIED &&
            deniedInstallEvents.none { it is TaskEvent.ToolResult }
        ) { "Penolakan instalasi tidak tercatat dengan benar." }
        val record = filesDir.toPath().resolve("installed-skills/${artifact.id}.json")
        check(runtime.installs.get() == 0 && data.skills.active().isEmpty() && Files.notExists(record)) {
            "Instalasi yang ditolak tetap dijalankan atau tersimpan."
        }

        val approvedInstall = requestInstall(artifact, archiveSha256)
        val installEvents = decide(approvedInstall, ApprovalDecision.APPROVE, WORKER_TIMEOUT_MS, "Instalasi lokal")
        val installResult = installEvents.resultFor(approvedInstall, "Instalasi lokal")
        // The fixture's postinstall exits 71 if npm runs it; successful verification must skip it.
        check(runtime.installs.get() == 1 && installResult.modelCallId == null &&
            installResult.outcome.succeeded == true && installEvents.last() is TaskEvent.TaskFinished
        ) { "Instalasi tanpa postinstall gagal: ${installResult.outcome.output}" }
        verifyInstalled(artifact, SkillArtifact.LOCAL_SOURCE, "Instalasi lokal")

        val input = SkillInput.snapshot("selected.txt", SkillRuntimeFixture.INPUT.encodeToByteArray())
        val declinedRun = requestRun(DENY_PROMPT, input, archiveSha256)
        check(runtime.runs.get() == 0) { "Skill dijalankan sebelum izin." }
        val deniedRunEvents = decide(declinedRun, ApprovalDecision.DENY)
        check(runtime.runs.get() == 0 && deniedRunEvents.none { it is TaskEvent.ToolResult } &&
            deniedRunEvents.last() is TaskEvent.TaskFinished
        ) { "Eksekusi yang ditolak dijalankan atau tanggapan penolakannya gagal." }

        repeat(2) { runWithoutCard("$OFFLINE_PROMPT lokal $it", SkillRuntimeFixture.OFFLINE_MARKER) }

        // Send only the example archive, after verifying the local approval and execution path.
        val archiveUrl = "https://httpbingo.org/base64/" + Base64.getUrlEncoder().encodeToString(fixture)
        val remote = SkillDownloads().proposal(archiveUrl)
        check(remote.artifact.cli?.sha256 == archiveSha256) { "Arsip HTTPS berbeda dari fixture lokal." }
        val fromUrl = requestInstall(remote.artifact, archiveSha256, remote.source)
        approveInstall(fromUrl, "Instalasi HTTPS")
        verifyInstalled(remote.artifact, remote.source, "Instalasi HTTPS")
        repeat(2) { runWithoutCard("$OFFLINE_PROMPT HTTPS $it", SkillRuntimeFixture.OFFLINE_MARKER) }

        check(account.requests.isEmpty()) { "Permintaan akun terkirim sebelum pairing." }
        pairAccount(artifact, account)

        val workerRunsBeforeAccount = runtime.runs.get()
        runWithoutCard(accountPrompt(SkillAccountRead.STATUS.command), """{"active":true}""")
        runWithoutCard(accountPrompt(SkillAccountRead.ACCESS.command), """{"allowed":false}""")
        runWithoutCard(accountPrompt(SkillAccountRead.STATUS.command), "The account read did not complete.", succeeded = false)
        check(runtime.runs.get() == workerRunsBeforeAccount) { "Pembacaan akun masuk ke worker CLI." }
        val expectedRequests = listOf("/status", "/access", "/status")
        check(account.requests.map { it.url.encodedPath } == expectedRequests) {
            "Urutan atau tujuan pembacaan akun uji tidak cocok."
        }

        data.skills.install(SkillArtifact.fromNpmArchive(SkillRuntimeFixture.archive(OTHER_SKILL)))
        rejectAccountRead(accountPrompt(SkillAccountRead.STATUS.command, skillId = OTHER_SKILL))
        rejectAccountRead(accountPrompt(SkillAccountRead.STATUS.command, "https://other.example/"))
        rejectAccountRead(accountPrompt("upload"))
        rejectAccountRead(accountPrompt("delete"))

        // Run the public worker while the unrelated authenticated lane has an active session.
        val approvedRun = requestRun(APPROVE_PROMPT, input, archiveSha256)
        check(approvedRun.taskId != declinedRun.taskId && approvedRun.approval.id != declinedRun.approval.id &&
            approvedRun.approval.call.call.id != declinedRun.approval.call.call.id &&
            runtime.runs.get() == workerRunsBeforeAccount
        ) { "Eksekusi baru tidak menunggu persetujuan tersendiri." }
        val runEvents = decide(approvedRun, ApprovalDecision.APPROVE, WORKER_TIMEOUT_MS, "Eksekusi CLI publik")
        val result = runEvents.resultFor(approvedRun, "Eksekusi CLI publik")
        check(runtime.runs.get() == workerRunsBeforeAccount + 1 &&
            result.outcome.succeeded == true && result.outcome.exitCode == 0 &&
            result.outcome.target == artifact.id && NETWORK_MARKER in result.outcome.output
        ) { "Skill tidak memverifikasi input dan jaringan uji: ${result.outcome.output}" }
        check(result.modelCallId == result.callId && model.returnedCallId.get() == result.callId &&
            runEvents.last() is TaskEvent.TaskFinished
        ) { "Hasil eksekusi tidak kembali tepat sekali dengan ID panggilan yang disetujui." }
        check(account.requests.size == expectedRequests.size) { "CLI publik mencapai layanan akun uji." }

        val status = accountPrompt(SkillAccountRead.STATUS.command)
        expireAccount()
        rejectAccountRead(status)
        pairAccount(artifact, account)
        account.sessions.revoke(artifact.id)
        rejectAccountRead(status)
        pairAccount(artifact, account)
        val replacement = SkillArtifact.fromNpmArchive(SkillRuntimeFixture.archive(version = "1.0.1"))
        val changed = requestInstall(replacement, checkNotNull(replacement.cli).sha256)
        approveInstall(changed, "Pemasangan revisi pengganti")
        verifyInstalled(replacement, SkillArtifact.LOCAL_SOURCE, "Pemasangan revisi pengganti")
        rejectAccountRead(status)
        check(account.requests.size == expectedRequests.size && runtime.runs.get() == workerRunsBeforeAccount + 1) {
            "Sesi yang kedaluwarsa, dicabut, atau diganti mencoba mengakses akun atau worker."
        }
        check(data.events.history(conversationId).none { SkillAccountFixture.MARKER in it.toString() }) {
            "Token akun uji muncul di log."
        }
    }

    private suspend fun pairAccount(artifact: SkillArtifact, account: SkillAccountFixture) {
        val pairing = request(PAIR, RiskAssessment.PERSISTENT) {
            runner.submitSkillPair(conversationId, account.sessions.proposal(artifact.id, SkillAccountFixture.MARKER))
        }
        val reads = pairing.approval.call.description.args.getValue("skillAccountReads").content
        check(account.policy.destinations.all { (read, url) -> "${read.command}: GET $url" in reads }) {
            "Kartu pairing tidak menampilkan operasi dan tujuan yang diizinkan."
        }
        val result = decide(pairing, ApprovalDecision.APPROVE, phase = "Pairing akun").resultFor(pairing, "Pairing akun")
        check(result.outcome.succeeded == true &&
            account.sessions.hasSession(account.policy, SkillAccountRead.STATUS)
        ) { "Pairing disetujui tetapi sesi akun uji tidak aktif." }
    }

    private suspend fun rejectAccountRead(prompt: String) {
        val history = taskHistory(runner.submit(TaskRequest(Origin.User, conversationId, prompt)), prompt)
        check((history.last() as? TaskEvent.TaskFailed)?.reason == FailureReason.TOOL_DENIED &&
            history.none { it is TaskEvent.ToolResult }
        ) { "Akses di luar izin akun tidak ditolak: $prompt" }
    }

    private suspend fun runWithoutCard(prompt: String, output: String, succeeded: Boolean = true) {
        val task = runner.submit(TaskRequest(Origin.User, conversationId, prompt))
        val history = taskHistory(task, prompt)
        val terminal = history.last()
        check(terminal is TaskEvent.TaskFinished) {
            val failure = (terminal as? TaskEvent.TaskFailed)?.reason ?: terminal.javaClass.simpleName
            "$prompt: tugas tidak selesai ($failure)."
        }
        val result = checkNotNull(history.filterIsInstance<TaskEvent.ToolResult>().singleOrNull()) {
            "$prompt: tidak ada tepat satu hasil."
        }.outcome
        check(result.succeeded == succeeded && output in result.output) {
            "$prompt: hasil tidak sesuai (sukses=${result.succeeded}, kode keluar=${result.exitCode})."
        }
    }

    private suspend fun taskHistory(task: String, phase: String): List<TaskEvent> =
        approvalWait(WORKER_TIMEOUT_MS, phase) {
            val events = data.events.observe(conversationId).first { history ->
                history.any { it.taskId == task && (it is TaskEvent.ApprovalRequested || !it.needsRecovery) }
            }.filter { it.taskId == task }
            check(events.none { it is TaskEvent.ApprovalRequested }) { "$phase: izin tambahan diminta." }
            events
        }

    private suspend fun approveInstall(pending: TaskEvent.ApprovalRequested, phase: String) {
        val events = decide(pending, ApprovalDecision.APPROVE, WORKER_TIMEOUT_MS, phase)
        val terminal = events.last()
        check(terminal is TaskEvent.TaskFinished) {
            val failure = (terminal as? TaskEvent.TaskFailed)?.reason ?: terminal.javaClass.simpleName
            "$phase gagal setelah persetujuan ($failure)."
        }
        check(events.resultFor(pending, phase).outcome.succeeded == true) { "$phase: instalasi tidak berhasil." }
    }

    private suspend fun verifyInstalled(artifact: SkillArtifact, source: String, phase: String) {
        val installed = data.skills.active().singleOrNull { it.id == artifact.id }
        check(installed != null && installed.version == artifact.version && installed.sha256 == artifact.sha256 &&
            installed.cli?.sha256 == checkNotNull(artifact.cli).sha256 && installed.installSource == source &&
            installed.approvedOfflineCommands == listOf(listOf("offline-check"))
        ) { "$phase: revisi, sumber, atau izin yang disetujui tidak tersimpan." }
    }

    private suspend fun requestInstall(
        artifact: SkillArtifact,
        archiveSha256: String,
        source: String = SkillArtifact.LOCAL_SOURCE,
    ): TaskEvent.ApprovalRequested = request(INSTALL, RiskAssessment.PERSISTENT) {
        runner.submitSkillInstall(conversationId, artifact, source)
    }.also {
        val fields = it.approval.call.description.args
        check(fields["skillArchiveSha256"] == JsonPrimitive(archiveSha256) &&
            fields["source"] == JsonPrimitive(source) && fields["skillOfflineCommands"] == JsonPrimitive("""[["offline-check"]]""")
        ) { "Kartu instalasi tidak cocok dengan arsip, sumber, atau izin uji." }
    }

    private suspend fun requestRun(
        prompt: String,
        input: SkillInput,
        archiveSha256: String,
    ): TaskEvent.ApprovalRequested = request(RUN, RiskAssessment.EGRESS) {
        runner.submit(TaskRequest(Origin.User, conversationId, prompt), input)
    }.also {
        val fields = it.approval.call.description.args
        check(fields["skillArchiveSha256"] == JsonPrimitive(archiveSha256) &&
            fields["skillInternet"] == JsonPrimitive(true) && fields["skillInput"] == JsonPrimitive(input.name) &&
            fields["skillInputSha256"] == JsonPrimitive(input.sha256)
        ) { "Permintaan eksekusi tidak cocok dengan revisi, input, atau izin internet uji." }
    }

    private suspend fun request(
        tool: String,
        risk: RiskAssessment,
        submit: suspend () -> String,
    ): TaskEvent.ApprovalRequested = approvalWait(GATE_TIMEOUT_MS, "menunggu permintaan $tool") {
        val taskId = submit()
        val pending = runner.pendingApprovals.mapNotNull { approvals ->
            approvals.values.singleOrNull { it.conversationId == conversationId && it.event.taskId == taskId }?.event
        }.first()
        val saved = data.events.history(conversationId).filter { it.taskId == taskId }
        val request = saved.filterIsInstance<TaskEvent.ToolCallRequested>().single()
        check(saved.last() == pending && saved.none { it is TaskEvent.ToolResult || it is TaskEvent.ApprovalResolved } &&
            request.calls.single() == pending.approval.call && request.auditOnly == (tool != RUN) &&
            pending.approval.call.call.name == tool && pending.approval.risk == risk
        ) { "Permintaan $tool yang tertunda tidak cocok dengan riwayat." }
        pending
    }

    // Simulate the app owner's choice at the production gate, not a tap on the production UI.
    private suspend fun decide(
        pending: TaskEvent.ApprovalRequested,
        decision: ApprovalDecision,
        timeout: Long = GATE_TIMEOUT_MS,
        phase: String = pending.approval.call.call.name,
    ): List<TaskEvent> = approvalWait(timeout, "menunggu $decision untuk $phase") {
        check(runner.resolve(pending.approval.id, decision)) { "$phase: keputusan $decision ditolak oleh runner." }
        runner.pendingConversations.first { it != null && conversationId !in it }
        val events = data.events.history(conversationId).filter { it.taskId == pending.taskId }
        val resolution = checkNotNull(events.filterIsInstance<TaskEvent.ApprovalResolved>().singleOrNull()) {
            "$phase: tidak ada tepat satu resolusi untuk $decision."
        }
        val expected = if (decision == ApprovalDecision.APPROVE) ApprovalResolution.APPROVED else ApprovalResolution.DENIED
        check(resolution.approvalId == pending.approval.id && resolution.callId == pending.approval.call.call.id &&
            resolution.decision == expected && pending in events && events.indexOf(resolution) > events.indexOf(pending) &&
            !events.last().needsRecovery
        ) { "$phase: resolusi persetujuan tidak cocok atau tugas belum selesai." }
        events
    }
}

private fun List<TaskEvent>.resultFor(pending: TaskEvent.ApprovalRequested, phase: String): TaskEvent.ToolResult {
    val result = filterIsInstance<TaskEvent.ToolResult>().singleOrNull()
    val resolution = filterIsInstance<TaskEvent.ApprovalResolved>().single()
    check(result != null && result.callId == pending.approval.call.call.id && indexOf(result) > indexOf(resolution)) {
        "$phase: tidak ada tepat satu hasil setelah persetujuan."
    }
    return result
}

private fun accountPrompt(vararg args: String, skillId: String = SkillRuntimeFixture.ID): String =
    "$ACCOUNT_PROMPT$skillId ${args.joinToString(" ")}"

private class SkillApprovalModel : LlmPort {
    val returnedCallId = AtomicReference<String>()
    private val arguments = buildJsonObject {
        put("skill", SkillRuntimeFixture.ID)
        put("args", JsonArray(listOf("network", SkillRuntimeFixture.ECHO, "public", "selected").map(::JsonPrimitive)))
        put("publicInternet", true)
    }.toString()

    override fun stream(request: LlmRequest): Flow<LlmChunk> {
        check(request.messages.none { message ->
            SkillRuntimeFixture.INPUT in message.content || message.toolCalls.any { SkillRuntimeFixture.INPUT in it.argsJson }
        }) { "Isi input terpilih sampai ke model uji." }
        check(SkillAccountFixture.MARKER !in request.toString()) { "Token akun sampai ke model." }
        val userIndex = request.messages.indexOfLast { it.role == Role.USER }
        val prompt = request.messages[userIndex].content
        val args = when {
            prompt.startsWith(OFFLINE_PROMPT) -> """{"skill":"${SkillRuntimeFixture.ID}","args":["offline-check"],"publicInternet":false}"""
            prompt.startsWith(ACCOUNT_PROMPT) -> {
                val invocation = prompt.removePrefix(ACCOUNT_PROMPT).split(' ')
                buildJsonObject {
                    put("skill", invocation.first())
                    put("args", JsonArray((listOf("account") + invocation.drop(1)).map(::JsonPrimitive)))
                    put("publicInternet", false)
                }.toString()
            }
            prompt == DENY_PROMPT || prompt == APPROVE_PROMPT -> arguments
            else -> error("Permintaan model bukan dari skenario uji.")
        }
        if (request.messages.last().role == Role.USER) {
            check(request.tools.any { it.name == RUN } && !request.requireCompleteText)
            return flowOf(LlmChunk.ToolCallDelta(0, RUN, args), LlmChunk.Done)
        }
        val turn = request.messages.drop(userIndex + 1)
        val result = turn.filter { it.role == Role.TOOL }.single()
        val call = turn.flatMap { it.toolCalls }.single()
        check(request.messages.last() == result && call.name == RUN && result.toolCallId == call.id)
        if (prompt.startsWith(OFFLINE_PROMPT) || prompt.startsWith(ACCOUNT_PROMPT)) {
            return flowOf(LlmChunk.TextDelta("Tugas uji selesai."), LlmChunk.Done)
        }
        val reply = if (prompt == DENY_PROMPT) {
            // The runner supplies a synthetic refusal to the model without storing an execution result.
            check(request.requireCompleteText && request.tools.isEmpty() && "not executed" in result.content)
            "Skill tidak dijalankan."
        } else {
            check(!request.requireCompleteText && NETWORK_MARKER in result.content)
            check(returnedCallId.compareAndSet(null, call.id))
            "Eksekusi skill uji selesai."
        }
        return flowOf(LlmChunk.TextDelta(reply), LlmChunk.Done)
    }
}

/** Counts dispatch even if the runner fails to record a result; the real runtime handles every invocation. */
private class ObservedSkillRuntime(private val runtime: AndroidCliSkillRuntime) : CliSkillRuntime by runtime {
    val installs = AtomicInteger()
    val runs = AtomicInteger()

    override suspend fun verifyInstall(packageRevision: CliSkillPackage) {
        installs.incrementAndGet()
        runtime.verifyInstall(packageRevision)
    }

    override suspend fun run(invocation: CliSkillInvocation): ToolOutcome {
        check(invocation.args.none { SkillAccountFixture.MARKER in it }) { "Token akun sampai ke worker." }
        runs.incrementAndGet()
        return runtime.run(invocation)
    }
}

private class SkillApprovalContext(base: Context, root: File) : ContextWrapper(base) {
    private val files = Files.createDirectory(root.resolve("files").toPath()).toFile()
    private val cache = Files.createDirectory(root.resolve("cache").toPath()).toFile()
    private val databases = Files.createDirectory(root.resolve("databases").toPath()).toFile()

    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = files
    override fun getCacheDir(): File = cache
    override fun getDatabasePath(name: String): File = File(databases, name)
}

private suspend fun <T : Any> approvalWait(timeout: Long, phase: String, block: suspend () -> T): T =
    withTimeoutOrNull(timeout) { block() } ?: error("Waktu tunggu habis: $phase.")
