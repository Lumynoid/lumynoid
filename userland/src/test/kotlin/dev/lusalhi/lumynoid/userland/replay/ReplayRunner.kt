package dev.lusalhi.lumynoid.userland.replay

import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.CompletedTask
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.SecretRef
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolProvider
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.WorkspaceScope
import dev.lusalhi.lumynoid.llm.LlmRouter
import dev.lusalhi.lumynoid.llm.ProviderAdapters
import dev.lusalhi.lumynoid.userland.CodingTools
import dev.lusalhi.lumynoid.userland.GlibcEnvironment
import dev.lusalhi.lumynoid.userland.PackagePlans
import dev.lusalhi.lumynoid.userland.ProcessResult
import dev.lusalhi.lumynoid.userland.RootfsInstaller
import dev.lusalhi.lumynoid.userland.RootfsSource
import dev.lusalhi.lumynoid.userland.RootfsSpec
import dev.lusalhi.lumynoid.userland.ShellGuest
import dev.lusalhi.lumynoid.userland.ShellHome
import dev.lusalhi.lumynoid.userland.ShellTempFolders
import dev.lusalhi.lumynoid.userland.ShellUser
import dev.lusalhi.lumynoid.userland.UserlandProcesses
import dev.lusalhi.lumynoid.userland.WorkspaceDirectories
import dev.lusalhi.lumynoid.userland.forceDeleteTree
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal enum class ReplayStatus(val wire: String) {
    PASS("pass"),

    /** The task ended, or a check failed, in a way the commit under test is answerable for. */
    FAIL("fail"),

    /** The provider could not answer (auth, rate, quota, network, server, route); no verdict on the commit. */
    ERROR("error"),
    TIMEOUT("timeout"),
    ;

    companion object {
        fun of(wire: String): ReplayStatus? = entries.firstOrNull { it.wire == wire }
    }
}

/** One finished attempt of one task at one commit with one provider. */
internal class ReplayRow(
    val commit: String,
    val provider: String,
    val task: String,
    val repeat: Int,
    val status: ReplayStatus,
    val reason: String?,
    val failedChecks: List<String>,
    val usage: UsageTotals,
    /** The task reached the commit's call limit (a notice at commits that have one). */
    val budgetReached: Boolean,
    val webSearches: Int,
    val webUnmatched: Int,
    val elapsedMillis: Long,
    val digest: String,
)

internal class ReplayEngine(
    private val provider: ReplayProvider,
    private val commit: String,
    private val client: HttpClient,
    private val docker: DockerGuest,
    private val work: Path,
    private val timeoutSeconds: (ReplayTask) -> Long = { it.timeoutMinutes * 60L },
    private val checkTimeoutSeconds: Long = 120,
) {
    /** Replays [task] once, in a fresh workspace copy, with a fresh router, runner and event log. Never throws for a task's own trouble. */
    suspend fun run(task: ReplayTask, repeat: Int): ReplayRow {
        val started = System.nanoTime()
        val attempt = work.resolve("${task.id}-$repeat")
        discard(attempt)
        Files.createDirectories(attempt)
        val counter = UsageCounter()
        val events = ReplayEvents()
        val web = ReplayWebTools(task.web, task.prompt)
        val coroutines = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        // The commits before story 12.3 end the task at the limit without a BudgetReached event; both are the limit.
        var limitHit = false
        fun row(status: ReplayStatus, reason: String? = null, failed: List<String> = emptyList()) = ReplayRow(
            commit, provider.id, task.id, repeat, status, reason, failed, counter.totals(), limitHit || events.has("BudgetReached"),
            web.searches, web.unmatched, (System.nanoTime() - started) / 1_000_000L, provider.digest(task),
        )
        try {
            val directories = WorkspaceDirectories(
                Files.createDirectories(attempt.resolve("projects")), Files.createDirectories(attempt.resolve("plans")),
                Files.createDirectories(attempt.resolve("chats")),
            )
            val workspaceScope: WorkspaceScope = when (task.scope) {
                ReplayScope.PROJECT -> WorkspaceScope.Project(WORKSPACE_ID, PROJECT_ID)
                ReplayScope.CHAT -> WorkspaceScope.ChatScratch(CONVERSATION)
            }
            val files = directories.files(workspaceScope)
            ReplayTasks.seed(task, files)
            val shellTemp = ShellTempFolders(Files.createDirectories(attempt.resolve("shell-tmp")))
            val plans = replayPlans(attempt, directories, shellTemp, docker)

            val secrets = ReplaySecrets()
            secrets.put(SecretRef(provider.id), provider.apiKey)
            val config = ProviderConfig(
                id = provider.id, name = provider.name, presetId = null, baseUrl = provider.baseUrl,
                apiKey = SecretRef(provider.id), kind = provider.kind,
            )
            val router = LlmRouter(ProviderAdapters(client), replayProviderStore(config, ModelProfile(provider.id, provider.model)), secrets)
            val coding = CodingTools(directories)
            val registry = ToolRegistry(listOf(ToolProvider { toolTask ->
                coding.tools() + plans.tools(toolTask.context).filter { it.name == SHELL_EXEC } + web.tools()
            }))
            val completed = CompletableDeferred<CompletedTask>()
            val runner = TaskRunner(
                llm = CountingLlm(router, counter),
                events = events.repository,
                scope = coroutines,
                tools = registry,
                resolveWorkspace = {
                    if (task.scope == ReplayScope.PROJECT) ConversationWorkspace.Project(WORKSPACE_ID, PROJECT_ID) else ConversationWorkspace.Plain
                },
                instructionsForWorkspace = { task.instructions },
                onTaskCompleted = { completed.complete(it) },
            )
            seedHistory(task, events)
            // The owner's part is played by a script: every card is approved. The replay measures the harness, not the owner.
            val answered = ConcurrentHashMap.newKeySet<String>()
            coroutines.launch {
                runner.pendingApprovals.collect { pending ->
                    for (card in pending.values) {
                        val id = card.event.approval.id
                        if (answered.add(id)) launch { runner.resolve(id, ApprovalDecision.APPROVE) }
                    }
                }
            }
            val taskId = runner.submit(TaskRequest(Origin.User, CONVERSATION, task.prompt))
            val done = withTimeoutOrNull(timeoutSeconds(task) * 1_000L) { completed.await() }
            if (done == null) {
                runner.cancel(taskId)
                withTimeoutOrNull(30_000L) { completed.await() }
                return row(ReplayStatus.TIMEOUT, "no end within ${timeoutSeconds(task)} s")
            }
            done.failureReason?.name?.let { reason ->
                if (reason == "BUDGET_EXHAUSTED") limitHit = true
                if (reason !in PROVIDER_REASONS) return row(ReplayStatus.FAIL, "stopped: $reason")
                // Without a backup the failure is the refusal itself; the model's block can still say more.
                val why = router.state.value.blocks.entries.firstOrNull { it.key.providerId == provider.id }?.value?.reason?.name
                return row(ReplayStatus.ERROR, if (why == null || why == reason) reason else "$reason ($why)")
            }
            if (done.cancelled) return row(ReplayStatus.FAIL, "stopped: cancelled")
            if (done.approvalDeclined) return row(ReplayStatus.FAIL, "stopped: approval declined")
            val failed = failedChecks(task, files, done.answerText, attempt)
            return if (failed.isEmpty()) row(ReplayStatus.PASS) else row(ReplayStatus.FAIL, "checks failed", failed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return row(ReplayStatus.ERROR, "harness: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            coroutines.cancel()
            discard(attempt)
        }
    }

    private fun seedHistory(task: ReplayTask, events: ReplayEvents) {
        var at = 1L
        task.history.chunked(2).forEachIndexed { index, (user, assistant) ->
            val taskId = "seed-$index"
            events.add(TaskEvent.UserMessage("$taskId-user", taskId, at++, Origin.User, user.second))
            events.add(TaskEvent.AssistantMessage("$taskId-assistant", taskId, at++, assistant.second))
            // Without its end, the earlier task would count as unfinished.
            events.add(TaskEvent.TaskFinished("$taskId-end", taskId, at++))
        }
    }

    /** Names of the checks that did not hold; empty when all did. */
    private suspend fun failedChecks(task: ReplayTask, files: Path, answer: String?, attempt: Path): List<String> {
        val failed = ArrayList<String>()
        val root = files.toRealPath()
        for (path in task.check.files) {
            val file = files.resolve(path)
            val present = Files.isRegularFile(file) && file.toRealPath().startsWith(root)
            if (!present) failed += "file $path is missing"
        }
        for (fact in task.check.answerContains) {
            if (answer == null || !answer.contains(fact, ignoreCase = true)) failed += "answer lacks \"$fact\""
        }
        task.check.command?.let { command ->
            val tmp = Files.createDirectories(attempt.resolve("check-tmp"))
            // The HOME the task's own commands had, so a check finds what they installed.
            val home = ShellHome(attempt.resolve(ShellHome.DIRECTORY)).prepare()
            val result = docker.run(
                ShellUser.ARGV_PREFIX + command, "/workspace",
                mapOf(files.absolutePath() to "/workspace", home.toString() to ShellUser.HOME_GUEST, tmp.absolutePath() to "/tmp"),
                mapOf("HOME" to ShellUser.HOME_GUEST), checkTimeoutSeconds * 1_000L,
            )
            when (result) {
                ProcessResult.Deadline -> failed += "command timed out: $command"
                is ProcessResult.Exited -> if (result.code != 0) {
                    failed += "command exited ${result.code}: $command" + result.output.trim().takeLast(300).let { if (it.isEmpty()) "" else " | $it" }
                }
            }
        }
        return failed
    }

    companion object {
        /**
         * Deletes a folder a task may have written in, without ever following a link: a link a model made in /workspace or /tmp
         * points anywhere on the host, and `File.deleteRecursively` would delete what it points to. A failure is ignored: it must
         * not replace the row, and the next attempt starts by deleting again.
         */
        fun discard(folder: Path) {
            try {
                forceDeleteTree(folder)
            } catch (_: Exception) {
            }
        }

        const val CONVERSATION = "replay-conversation"
        const val WORKSPACE_ID = "replay-workspace"
        const val PROJECT_ID = "replay-project"
        const val SHELL_EXEC = "shell_exec"

        /** Reasons that say the provider could not answer, not that the commit's harness did badly. Compared by name: the enum grew. */
        val PROVIDER_REASONS = setOf("AUTH_FAILED", "RATE_LIMITED", "QUOTA_EXHAUSTED", "NETWORK", "SERVER", "ROUTE_EXHAUSTED")

        private val SPEC = RootfsSpec(
            "debian-trixie-minbase-20261121-r1",
            "lumynoid-rootfs-debian-trixie-minbase-20261121-r1-arm64.tar.gz",
            31_598_273L,
            "9abe69af1d07826ba8c6b9c9dcd6e380eaf7926891b37117f10026778faf1407",
        )

        /**
         * The real `PackagePlans` over a fake shared root, as ShellExecTest builds it, with commands going to [docker]. Only its
         * `shell_exec` is used. The root is a marker and an empty `/tmp`: the guest's files come from the Docker image.
         */
        fun replayPlans(attempt: Path, directories: WorkspaceDirectories, shellTemp: ShellTempFolders, docker: DockerGuest): PackagePlans {
            val environmentDirectory = attempt.resolve("package-env")
            val root = environmentDirectory.resolve("root")
            Files.createDirectories(root.resolve("tmp"))
            Files.write(root.resolve(PackagePlans.ROOT_MARKER), "${SPEC.version} ${SPEC.sha256}\n".encodeToByteArray())
            return PackagePlans(
                directories,
                environmentDirectory,
                GlibcEnvironment(
                    RootfsInstaller(attempt.resolve("userland-glibc"), SPEC, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))),
                    "https://example.invalid/x",
                ),
                { _, _, _, _, _ -> error("apt must not run") },
                { it },
                ShellGuest { _, argv, cwd, _, binds, environment, timeout -> docker.run(argv, cwd, binds, environment, timeout) },
                shellTemp = shellTemp,
            )
        }
    }
}

/** Runs a whole replay of one commit: every provider, task and repeat that has no row yet. */
internal object ReplayMain {
    fun run(
        config: ReplayRunConfig,
        env: (String) -> String?,
        docker: DockerGuest,
        clientFactory: () -> HttpClient = ::replayHttpClient,
        log: (String) -> Unit = {},
        timeoutSeconds: (ReplayTask) -> Long = { it.timeoutMinutes * 60L },
    ): List<ReplayRow> {
        ReplayFolders.requireOutsideRepository(config.resultsDirectory)
        val tasks = ReplayTasks.load(config.tasksDirectory, config.only)
        val providers = ReplayProviders.load(config.providersFile, env)
        docker.problem()?.let { throw ReplayConfigException(it) }
        val results = ReplayResults(config.resultsDirectory)
        val work = Files.createDirectories(config.resultsDirectory.resolve(".work"))
        val rows = ArrayList<ReplayRow>()
        val client = clientFactory()
        try {
            kotlinx.coroutines.runBlocking {
                for (provider in providers) {
                    val engine = ReplayEngine(provider, config.commit, client, docker, work, timeoutSeconds)
                    for (task in tasks) {
                        for (repeat in 1..config.repeat) {
                            val kept = results.read(provider.id, task.id, repeat)
                            if (kept != null && kept.digest == provider.digest(task) && (kept.status != ReplayStatus.ERROR || !config.retryErrors)) {
                                log("kept   ${provider.id} ${task.id}#$repeat ${kept.status.wire}")
                                rows += kept
                                continue
                            }
                            val row = engine.run(task, repeat)
                            results.write(row)
                            rows += row
                            log(
                                "%-7s %s %s#%d calls=%d in=%s out=%s %s".format(
                                    row.status.wire, provider.id, task.id, repeat, row.usage.calls,
                                    row.usage.inputTokens ?: "?", row.usage.outputTokens ?: "?", row.reason.orEmpty(),
                                ),
                            )
                        }
                    }
                }
            }
        } finally {
            client.close()
            ReplayEngine.discard(work)
        }
        return rows
    }
}
