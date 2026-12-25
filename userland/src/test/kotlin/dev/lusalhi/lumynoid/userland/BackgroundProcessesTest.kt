package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.BackgroundProcess
import dev.lusalhi.lumynoid.core.ProcessStatus
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.StopReason
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BackgroundProcessesTest {
    @get:Rule val files = TemporaryFolder()

    /** A process the test drives by hand: it prints, exits, and records the control byte and the kill it receives. */
    private class FakeProcess : DetachedProcess {
        private val chunks = LinkedBlockingQueue<ByteArray>()
        private val exit = CompletableFuture<Int>()
        val terminated = AtomicInteger()
        val killed = AtomicInteger()

        /** What a SIGTERM does to the process; the default ignores it, like a program that traps the signal. */
        @Volatile var onTerminate: (FakeProcess) -> Unit = {}

        override val output: InputStream = object : InputStream() {
            private var current = ByteArray(0)
            private var position = 0
            private var eof = false

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (eof) return -1
                if (position >= current.size) {
                    current = chunks.take()
                    position = 0
                    if (current === END) {
                        eof = true
                        return -1
                    }
                }
                val count = minOf(length, current.size - position)
                System.arraycopy(current, position, buffer, offset, count)
                position += count
                return count
            }
        }

        fun print(text: String) = chunks.put(text.encodeToByteArray())
        fun print(bytes: ByteArray) = chunks.put(bytes)

        fun finish(code: Int) {
            if (exit.complete(code)) chunks.put(END)
        }

        override fun waitFor(): Int = exit.get()
        override fun terminate() {
            terminated.incrementAndGet()
            onTerminate(this)
        }

        override fun kill() {
            killed.incrementAndGet()
            finish(137)
        }

        companion object {
            val END = ByteArray(0)
        }
    }

    private class Launched(val process: FakeProcess, val argv: List<String>, val cwd: String, val root: Path, val binds: Map<String, String>, val environment: Map<String, String>)

    private val launched = mutableListOf<Launched>()
    private var script: (Int) -> FakeProcess = { FakeProcess() }
    private val guest = BackgroundGuest { argv, cwd, root, binds, environment ->
        val process = synchronized(launched) { script(launched.size) }
        synchronized(launched) { launched += Launched(process, argv, cwd, root, binds, environment) }
        process
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun stopScope() {
        launched.forEach { it.process.finish(0) }
        scope.cancel()
    }

    private val spec = RootfsSpec(
        "debian-trixie-minbase-20261121-r1",
        "lumynoid-rootfs-debian-trixie-minbase-20261121-r1-arm64.tar.gz",
        31_598_273L,
        "9abe69af1d07826ba8c6b9c9dcd6e380eaf7926891b37117f10026778faf1407",
    )
    private val base: Path get() = files.root.toPath()
    private val workspaces: Path get() = base.resolve("workspaces")
    private val environmentDirectory: Path get() = base.resolve("package-env")
    private val root: Path get() = environmentDirectory.resolve("root")
    private val workspaceFiles: Path get() = workspaces.resolve("workspace-a")
    private val logRoot: Path get() = base.resolve("scratch/process-logs")
    private val processTemp: Path get() = base.resolve("scratch/process-tmp")
    private val processSkills: Path get() = base.resolve("scratch/process-skills")

    private fun registry(graceMillis: Long = 150, capacity: Int = ProcessLog.CAPACITY, maxRunning: Int = BackgroundProcesses.MAX_RUNNING) =
        BackgroundProcesses(logRoot, scope, graceMillis = graceMillis, logCapacity = capacity, maxRunning = maxRunning)

    private fun plans(
        registry: BackgroundProcesses,
        skills: SkillWorkingCopies? = null,
        redact: (String) -> String = { it },
    ): PackagePlans = PackagePlans(
        WorkspaceDirectories(workspaces, base.resolve("package-plans"), base.resolve("chat-workspaces")),
        environmentDirectory,
        GlibcEnvironment(
            RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))),
            "https://example.invalid/x",
        ),
        { _, _, _, _, _ -> error("apt must not run") },
        redact,
        background = BackgroundProcessSupport(
            registry, guest, ShellTempFolders(processTemp), skills, firstOutputWaitMillis = 400, quietMillis = 60,
        ),
    )

    private fun installRoot() {
        Files.createDirectories(root.resolve("tmp"))
        Files.write(root.resolve(PackagePlans.ROOT_MARKER), "${spec.version} ${spec.sha256}\n".encodeToByteArray())
        Files.createDirectories(workspaceFiles)
    }

    private fun context(conversation: String = "chat-a", task: String = "task") =
        ToolContext(task, conversation, WorkspaceScope.Project("workspace-a", "project-a"))

    private fun tool(plans: PackagePlans, name: String, context: ToolContext = context()): Tool =
        plans.tools(context).single { it.name == name }

    private fun start(plans: PackagePlans, command: String = "npm run dev", port: Int? = null, cwd: String? = null, context: ToolContext = context()): ToolOutcome {
        val arguments = buildJsonObject {
            put("command", command)
            if (port != null) put("port", port)
            if (cwd != null) put("cwd", cwd)
        }
        return runBlocking { tool(plans, "shell_process_start", context).execute(arguments, context) }
    }

    private fun logs(plans: PackagePlans, id: String, offset: Long? = null, context: ToolContext = context()): ToolOutcome {
        val arguments = buildJsonObject {
            put("processId", id)
            if (offset != null) put("offset", offset)
        }
        return runBlocking { tool(plans, "shell_process_logs", context).execute(arguments, context) }
    }

    private fun stopTool(plans: PackagePlans, id: String, context: ToolContext = context()): ToolOutcome =
        runBlocking { tool(plans, "shell_process_stop", context).execute(buildJsonObject { put("processId", id) }, context) }

    private fun list(plans: PackagePlans, context: ToolContext = context()): ToolOutcome =
        runBlocking { tool(plans, "shell_process_list", context).execute(JsonObject(emptyMap()), context) }

    private fun idOf(outcome: ToolOutcome): String = Regex("\\[process ([^ \\]]+) ").find(outcome.output)!!.groupValues[1]

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(10)
        }
    }

    private fun statusOf(registry: BackgroundProcesses, id: String): ProcessStatus =
        registry.processes.value.single { it.processId == id }.status

    private fun printing(text: String) = { _: Int -> FakeProcess().also { it.print(text) } }

    // --- start

    @Test
    fun startRunsBashInTheSharedRootWithItsOwnTmpAndReturnsTheIdAndFirstOutput() {
        installRoot()
        val skill = SkillWorkingCopiesTest.artifact("fixture", "scripts/hello.py" to "print('hi')\n")
        val copies = SkillWorkingCopies(processSkills, SkillWorkingCopiesTest.port(skill))
        script = printing("VITE ready at http://127.0.0.1:5173/\n")
        val registry = registry()
        val outcome = start(plans(registry, copies), "npm run dev", port = 5173)

        assertEquals(outcome.output, true, outcome.succeeded)
        val id = idOf(outcome)
        assertTrue(outcome.output, outcome.output.startsWith("[process $id RUNNING]"))
        assertTrue(outcome.output, "VITE ready at http://127.0.0.1:5173/" in outcome.output)
        assertTrue(outcome.output, "5173" in outcome.output)
        assertEquals("npm run dev", outcome.target)
        assertNull(outcome.exitCode)

        val call = launched.single()
        assertEquals(ShellUser.ARGV_PREFIX + "npm run dev", call.argv)
        assertEquals("/workspace", call.cwd)
        assertEquals(root, call.root)
        // The same user, HOME and shared root as shell_exec.
        assertEquals(ShellUser.ENVIRONMENT, call.environment)
        assertTrue(Files.exists(root.resolve(SHELL_ROOT_STAMP)))
        assertEquals(
            mapOf(
                workspaceFiles.toString() to "/workspace",
                files.root.toPath().resolve("shell-home").toString() to "/home/lumynoid",
                processSkills.resolve(id).toString() to "/skills",
                processTemp.resolve(id).toString() to "/tmp",
            ),
            call.binds,
        )
        assertTrue(Files.exists(processSkills.resolve("$id/fixture/scripts/hello.py")))
        val entry = registry.processes.value.single()
        assertEquals(ProcessStatus.Running, entry.status)
        assertEquals(5173, entry.port)
        assertEquals("chat-a", entry.conversationId)
        assertEquals(WorkspaceScope.Project("workspace-a", "project-a"), entry.scope)
        assertEquals("npm run dev", entry.command)
        assertEquals("/workspace", entry.cwd)
    }

    @Test
    fun aWorkingFolderInsideTheWorkspaceIsTheGuestDirectory() {
        installRoot()
        Files.createDirectories(workspaceFiles.resolve("web"))
        val registry = registry()
        script = printing("x")
        start(plans(registry), cwd = "web")
        assertEquals("/workspace/web", launched.single().cwd)
        start(plans(registry), cwd = "/workspace/web")
        assertEquals(listOf("/workspace/web", "/workspace/web"), launched.map { it.cwd })
        val missing = start(plans(registry), cwd = "nope")
        assertEquals(false, missing.succeeded)
        assertTrue(missing.output, "Nothing was started" in missing.output)
        assertEquals(2, launched.size)
    }

    @Test
    fun anEarlyExitReturnsTheExitCodeAndTheWholeLogAndKeepsTheEntryAndItsLog() {
        installRoot()
        script = { FakeProcess().also { it.print("Error: port in use\n"); it.finish(2) } }
        val registry = registry()
        val outcome = start(plans(registry))
        assertEquals(false, outcome.succeeded)
        assertEquals(2, outcome.exitCode)
        val id = idOf(outcome)
        assertTrue(outcome.output, outcome.output.startsWith("[process $id EXITED(2)]"))
        assertTrue(outcome.output, "Error: port in use" in outcome.output)
        assertEquals(ProcessStatus.Exited(2), statusOf(registry, id))
        // The log stays readable; the process's /tmp is gone.
        assertTrue(logs(plans(registry), id).output.contains("Error: port in use"))
        assertFalse(Files.exists(processTemp.resolve(id)))
        // A clean early exit is a success.
        script = { FakeProcess().also { it.print("done\n"); it.finish(0) } }
        val clean = start(plans(registry))
        assertEquals(true, clean.succeeded)
        assertEquals(0, clean.exitCode)
    }

    @Test
    fun theSixthStartIsRefusedWithTheLimitAndNothingIsStartedOrKept() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        repeat(5) { assertEquals(true, start(plans, "server $it").succeeded) }
        val sixth = start(plans, "server 5")
        assertEquals(false, sixth.succeeded)
        assertTrue(sixth.output, "5" in sixth.output && "limit" in sixth.output)
        assertEquals(5, launched.size)
        assertEquals(5, registry.processes.value.size)
        // Its slot, its /tmp and its skill copy were never made.
        assertEquals(5, Files.list(processTemp).use { it.count() }.toInt())
        // Only RUNNING counts: after one ends there is room again.
        launched.first().process.finish(0)
        await("the first to end") { registry.processes.value.any { it.status is ProcessStatus.Exited } }
        assertEquals(true, start(plans, "server 6").succeeded)
        assertEquals(6, launched.size)
    }

    @Test
    fun aPortAlreadyDeclaredByARunningProcessIsRefusedBeforeLaunchAndIsFreeAgainWhenThatProcessEnds() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        assertEquals(true, start(plans, port = 5173).succeeded)
        val taken = start(plans, "other", port = 5173)
        assertEquals(false, taken.succeeded)
        assertTrue(taken.output, "5173" in taken.output)
        assertEquals(1, launched.size)
        assertEquals(true, start(plans, "other", port = 3000).succeeded)
        assertEquals(true, start(plans, "no port").succeeded)
        // Another chat is refused as well: the port is global.
        assertEquals(false, start(plans, "x", port = 3000, context = context("chat-b")).succeeded)
        launched.first().process.finish(1)
        await("the first to end") { registry.processes.value.first().status != ProcessStatus.Running }
        assertEquals(true, start(plans, "again", port = 5173).succeeded)
    }

    @Test
    fun theLimitIsReservedAtomicallyUnderConcurrentStarts() {
        installRoot()
        val registry = registry(maxRunning = 3)
        val plans = plans(registry)
        val results = runBlocking {
            (1..8).map { index -> async(Dispatchers.Default) { start(plans, "server $index") } }.awaitAll()
        }
        assertEquals(3, results.count { it.succeeded == true })
        assertEquals(3, launched.size)
        assertEquals(3, registry.processes.value.count { it.status is ProcessStatus.Running })
    }

    @Test
    fun aPortIsReservedAtomicallyUnderConcurrentStartsAndEachPortHasOneWinner() {
        installRoot()
        val registry = registry(maxRunning = 10)
        val plans = plans(registry)
        val results = runBlocking {
            (1..8).map { index -> async(Dispatchers.Default) { start(plans, "server $index", port = 4000 + index % 2) } }.awaitAll()
        }
        assertEquals(2, results.count { it.succeeded == true })
        assertEquals(2, launched.size)
        assertEquals(setOf(4000, 4001), registry.processes.value.map { it.port }.toSet())
    }

    @Test
    fun aStopAllDuringAStartThatHoldsAReservationEndsTheProcessWhenItLaunches() {
        installRoot()
        val registry = registry()
        val reservation = (registry.reserve("chat-a", null) as Reserved.Ok).reservation
        runBlocking { registry.stopAll(StopReason.USER) }
        // The start was still waiting (for the environment lock or the skill copy); now it launches.
        val process = FakeProcess().also { p -> p.onTerminate = { it.finish(143) } }
        val entry = registry.launch(reservation, WorkspaceScope.Project("workspace-a", "project-a"), "npm run dev", "/workspace", {}) { process }
        await("the late process to stop") { entry.status !is ProcessStatus.Running }
        assertEquals(ProcessStatus.Stopped(StopReason.USER), entry.status)
        assertEquals(1, process.terminated.get())
        assertTrue(registry.processes.value.none { it.status is ProcessStatus.Running })
        // A reservation of another conversation is untouched by stopFor.
        val other = (registry.reserve("chat-b", null) as Reserved.Ok).reservation
        runBlocking { registry.stopFor("chat-a", StopReason.CHAT_DELETED) }
        val kept = FakeProcess()
        val running = registry.launch(other, WorkspaceScope.Project("workspace-a", "project-a"), "x", "/workspace", {}) { kept }
        assertEquals(ProcessStatus.Running, running.status)
        kept.finish(0)
    }

    @Test
    fun withoutTheEnvironmentOrTheBaseNothingIsStartedAndNoSlotOrFolderIsLeft() {
        val registry = registry()
        val plans = plans(registry)
        Files.createDirectories(workspaceFiles)
        val missing = start(plans)
        assertEquals(false, missing.succeeded)
        assertEquals(ShellExecTool.SETUP_REQUIRED, missing.output)
        // A root without a valid marker is neither used nor replaced.
        Files.createDirectories(root)
        val damaged = start(plans)
        assertEquals(false, damaged.succeeded)
        assertEquals(ShellExecTool.DAMAGED, damaged.output)
        assertTrue(launched.isEmpty())
        assertTrue(registry.processes.value.isEmpty())
        assertFalse(Files.exists(logRoot) && Files.list(logRoot).use { it.count() } > 0)
        if (Files.exists(processTemp)) assertEquals(0, Files.list(processTemp).use { it.count() })
        // The slots were given back: five starts still work once the root exists.
        Files.write(root.resolve(PackagePlans.ROOT_MARKER), "${spec.version} ${spec.sha256}\n".encodeToByteArray())
        repeat(5) { assertEquals(true, start(plans, "s$it").succeeded) }
    }

    @Test
    fun aGuestThatCannotStartLeavesNoSlotFolderOrLog() {
        installRoot()
        val registry = registry()
        val failing = BackgroundGuest { _, _, _, _, _ -> throw java.io.IOException("no proot") }
        val plans = PackagePlans(
            WorkspaceDirectories(workspaces, base.resolve("package-plans"), base.resolve("chat-workspaces")),
            environmentDirectory,
            GlibcEnvironment(
                RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))),
                "https://example.invalid/x",
            ),
            { _, _, _, _, _ -> error("apt must not run") },
            background = BackgroundProcessSupport(registry, failing, ShellTempFolders(processTemp)),
        )
        val outcome = start(plans)
        assertEquals(outcome.output, false, outcome.succeeded)
        assertTrue(outcome.output, "No process was started" in outcome.output)
        assertTrue(registry.processes.value.isEmpty())
        assertEquals(0, Files.list(processTemp).use { it.count() })
        assertEquals(0, Files.list(logRoot).use { it.count() })
        assertTrue(registry.reserve("chat-a", null) is Reserved.Ok)
    }

    @Test
    fun cancellingTheCallBeforeItsResultKillsTheProcessAndLeavesNoEntryFolderOrLog() {
        installRoot()
        script = { FakeProcess() }
        val registry = registry()
        val plans = plans(registry)
        val slow = BackgroundProcessSupport(registry, guest, ShellTempFolders(processTemp), null, firstOutputWaitMillis = 30_000, quietMillis = 60)
        val slowPlans = PackagePlans(
            WorkspaceDirectories(workspaces, base.resolve("package-plans"), base.resolve("chat-workspaces")),
            environmentDirectory,
            GlibcEnvironment(
                RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))),
                "https://example.invalid/x",
            ),
            { _, _, _, _, _ -> error("apt must not run") },
            background = slow,
        )
        val context = context()
        val start = tool(slowPlans, "shell_process_start", context)
        runBlocking {
            val job = launch(Dispatchers.Default) { start.execute(buildJsonObject { put("command", "npm run dev") }, context) }
            withTimeout(10_000) { while (launched.isEmpty() || registry.processes.value.isEmpty()) delay(10) }
            job.cancelAndJoin()
        }
        val process = launched.single().process
        assertEquals(1, process.killed.get())
        assertTrue(registry.processes.value.isEmpty())
        assertEquals(0, Files.list(processTemp).use { it.count() })
        assertEquals(0, Files.list(logRoot).use { it.count() })
        // Its slot is free again, and the shared environment lock was released.
        assertTrue(registry.reserve("chat-a", null) is Reserved.Ok)
        assertEquals(true, start(plans).succeeded)
    }

    @Test
    fun theEnvironmentLockIsHeldOnlyWhileTheProcessIsResolvedAndLaunched() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        script = { FakeProcess().also { it.print("up\n") } }
        assertEquals(true, start(plans).succeeded)
        // The process is running, and the lock is free: an install or a shell command can take it.
        val got = runBlocking { withTimeout(2_000) { plans.withShellRoot { it is ShellRoot.Ready } } }
        assertTrue(got)
        assertEquals(ProcessStatus.Running, registry.processes.value.single().status)
    }

    // --- the turn ends

    @Test
    fun aProcessKeepsRunningAndItsLogKeepsGrowingAfterTheCallEndsAndNothingTouchesItWhenTheTaskIsReleased() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        script = printing("first\n")
        val outcome = start(plans)
        val id = idOf(outcome)
        val process = launched.single().process
        process.print("second\n")
        await("the second line") { logs(plans, id).output.contains("second") }
        assertEquals(ProcessStatus.Running, statusOf(registry, id))
        assertEquals(0, process.terminated.get())
        assertEquals(0, process.killed.get())
        assertTrue(Files.isDirectory(processTemp.resolve(id)))
    }

    @Test
    fun releasingATasksSessionsLeavesADetachedProcessRunning() {
        val sh = Path.of("/bin/sh")
        assumeTrue(Files.isExecutable(sh) && Files.isExecutable(Path.of("/bin/cat")))
        // A supervisor that only runs the program: `cat` echoes what the control pipe carries and ends at its EOF.
        val supervisor = files.root.toPath().resolve("supervisor.sh")
        Files.writeString(supervisor, "#!/bin/sh\nexec \"\$@\"\n")
        Files.setPosixFilePermissions(supervisor, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        val processes = UserlandProcesses(supervisor)
        val cwd = Files.createDirectories(files.root.toPath().resolve("cwd"))
        val environment = mapOf("PATH" to "/usr/bin:/bin")
        var afterExit = 0
        val detached = processes.startDetached(listOf("/bin/cat"), cwd, environment) { afterExit++ }
        val session = processes.start("task", listOf("/bin/cat"), cwd, environment)
        runBlocking { processes.release("task") }

        // The task's own session is gone; the detached process still echoes the byte it is sent.
        detached.terminate()
        assertEquals(1, detached.output.read())
        assertEquals(0, afterExit)
        detached.kill()
        assertEquals(-1, detached.output.read())
        assertEquals(0, detached.waitFor())
        assertEquals(1, afterExit)
        runBlocking { session.close() }
    }

    // --- stop

    @Test
    fun stopSendsSigtermAndTheProcessEndsAsStoppedByTheAgentWithoutAKill() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        script = { FakeProcess().also { p -> p.print("up\n"); p.onTerminate = { it.finish(143) } } }
        val id = idOf(start(plans))
        val result = stopTool(plans, id)
        assertEquals(true, result.succeeded)
        assertTrue(result.output, "STOPPED(AGENT)" in result.output)
        assertEquals(ProcessStatus.Stopped(StopReason.AGENT), statusOf(registry, id))
        val process = launched.single().process
        assertEquals(1, process.terminated.get())
        assertEquals(0, process.killed.get())
        assertFalse(Files.exists(processTemp.resolve(id)))
        // The output of a stopped process stays readable.
        assertTrue(logs(plans, id).output.contains("up"))
    }

    @Test
    fun aProcessThatIgnoresSigtermIsKilledAfterTheGracePeriod() {
        installRoot()
        val registry = registry(graceMillis = 200)
        val plans = plans(registry)
        script = printing("up\n")
        val id = idOf(start(plans))
        val begun = System.nanoTime()
        stopTool(plans, id)
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begun)
        assertTrue("killed after the grace period, took $elapsedMillis ms", elapsedMillis >= 190)
        val process = launched.single().process
        assertEquals(1, process.terminated.get())
        assertEquals(1, process.killed.get())
        assertEquals(ProcessStatus.Stopped(StopReason.AGENT), statusOf(registry, id))
    }

    @Test
    fun stoppingAnEndedProcessIsASuccessThatSendsNothingAndTwoStopsAtOnceShareOneCycleAndTheFirstReasonStands() {
        installRoot()
        val registry = registry(graceMillis = 200)
        val plans = plans(registry)
        script = { FakeProcess().also { p -> p.print("up\n"); p.onTerminate = { it.finish(143) } } }
        val id = idOf(start(plans))
        runBlocking {
            val first = async(Dispatchers.Default) { registry.stop(id, StopReason.USER) }
            val second = async(Dispatchers.Default) { registry.stop(id, StopReason.CHAT_DELETED) }
            listOf(first, second).awaitAll()
        }
        assertEquals(1, launched.single().process.terminated.get())
        val reason = (statusOf(registry, id) as ProcessStatus.Stopped).reason
        assertTrue(reason == StopReason.USER || reason == StopReason.CHAT_DELETED)
        val again = stopTool(plans, id)
        assertEquals(true, again.succeeded)
        assertEquals(1, launched.single().process.terminated.get())
        assertEquals(ProcessStatus.Stopped(reason), statusOf(registry, id))
        // A process that exited on its own is left alone as well.
        script = { FakeProcess().also { it.finish(0) } }
        val exited = idOf(start(plans))
        assertEquals(true, stopTool(plans, exited).succeeded)
        assertEquals(ProcessStatus.Exited(0), statusOf(registry, exited))
        assertEquals(0, launched.last().process.terminated.get())
    }

    @Test
    fun stopAllEndsEveryRunningProcessAsStoppedByTheUserAndSpendsTheGraceOnce() {
        installRoot()
        val registry = registry(graceMillis = 400)
        val plans = plans(registry)
        script = printing("up\n")
        repeat(3) { start(plans, "server $it") }
        val begun = System.nanoTime()
        runBlocking { registry.stopAll(StopReason.USER) }
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begun)
        assertTrue("took $elapsedMillis ms", elapsedMillis < 1_000)
        assertEquals(List(3) { ProcessStatus.Stopped(StopReason.USER) }, registry.processes.value.map { it.status })
        assertTrue(launched.all { it.process.killed.get() == 1 })
        // Nothing is running any more, so another stopAll does nothing.
        runBlocking { registry.stopAll(StopReason.USER) }
        assertTrue(launched.all { it.process.terminated.get() == 1 })
    }

    @Test
    fun stopForEndsOnlyThatConversationsProcesses() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        script = { FakeProcess().also { p -> p.print("up\n"); p.onTerminate = { it.finish(143) } } }
        start(plans, "a", context = context("chat-a"))
        start(plans, "b", context = context("chat-b"))
        runBlocking { registry.stopFor("chat-a", StopReason.CHAT_DELETED) }
        val byChat = registry.processes.value.associate { it.conversationId to it.status }
        assertEquals(ProcessStatus.Stopped(StopReason.CHAT_DELETED), byChat["chat-a"])
        assertEquals(ProcessStatus.Running, byChat["chat-b"])
    }

    @Test
    fun aSignalDeathNobodyAskedForIsKilledBySystemAndAnyOtherEndIsExited() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        script = { FakeProcess().also { it.print("up\n") } }
        val killed = idOf(start(plans, "a"))
        val failed = idOf(start(plans, "b"))
        launched[0].process.finish(137)
        launched[1].process.finish(1)
        await("both to end") { registry.processes.value.none { it.status is ProcessStatus.Running } }
        assertEquals(ProcessStatus.Stopped(StopReason.KILLED_BY_SYSTEM), statusOf(registry, killed))
        assertEquals(ProcessStatus.Exited(1), statusOf(registry, failed))
    }

    // --- visibility

    @Test
    fun aChatSeesOnlyItsOwnProcessesAndAnotherChatsIdIsNoSuchProcess() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        script = printing("secret\n")
        val id = idOf(start(plans, "mine", context = context("chat-a")))
        val other = context("chat-b")
        for (outcome in listOf(logs(plans, id, context = other), stopTool(plans, id, other))) {
            assertEquals(false, outcome.succeeded)
            assertEquals("No such background process in this chat.", outcome.output)
        }
        assertEquals("No background processes in this chat.", list(plans, other).output)
        assertEquals(ProcessStatus.Running, statusOf(registry, id))
        val own = list(plans, context("chat-a"))
        assertTrue(own.output, own.output.startsWith("$id RUNNING"))
        assertTrue(own.output, "mine" in own.output)
        assertEquals(false, logs(plans, "unknown").succeeded)
    }

    // --- logs

    @Test
    fun readingFromOffsetZeroAfterThreeMiBStartsAtDroppedBeforeAndNeverExceeds32KiB() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        script = { FakeProcess() }
        val id = idOf(start(plans))
        val process = launched.single().process
        val total = 3 * 1024 * 1024
        // Byte n is 'a' + n % 26, so the text says which offset it starts at.
        val data = ByteArray(total) { ('a'.code + it % 26).toByte() }
        for (start in 0 until total step 64 * 1024) process.print(data.copyOfRange(start, minOf(total, start + 64 * 1024)))
        await("the whole output") { registry.find("chat-a", id)!!.log.size == total.toLong() }

        val dropped = (total - ProcessLog.CAPACITY).toLong()
        val result = logs(plans, id, offset = 0)
        val header = result.output.lineSequence().first()
        assertTrue(header, "droppedBefore=$dropped" in header)
        val text = result.output.substringAfter('\n')
        assertEquals(ProcessLog.READ_LIMIT, text.length)
        assertEquals(('a'.code + (dropped % 26).toInt()).toChar(), text[0])
        assertTrue(header, "nextOffset=${dropped + ProcessLog.READ_LIMIT}" in header)
        // Reading on from nextOffset continues without a gap.
        val next = logs(plans, id, offset = dropped + ProcessLog.READ_LIMIT).output.substringAfter('\n')
        assertEquals(('a'.code + ((dropped + ProcessLog.READ_LIMIT) % 26).toInt()).toChar(), next[0])
        // No offset: the last 32 KiB.
        val tail = logs(plans, id)
        assertTrue(tail.output.lineSequence().first(), "nextOffset=$total" in tail.output.lineSequence().first())
        assertEquals(ProcessLog.READ_LIMIT, tail.output.substringAfter('\n').length)
        // Past the end: nothing, at the end.
        val beyond = logs(plans, id, offset = total + 100L)
        assertEquals("[process $id RUNNING] nextOffset=$total droppedBefore=$dropped", beyond.output)
    }

    @Test
    fun logOffsetsNeverSplitAUtf8CharacterAndReadingOnReproducesTheText() {
        val log = ProcessLog(files.root.toPath().resolve("utf8.log"), capacity = 1024)
        val text = "aé€😀b".repeat(60)
        val bytes = text.encodeToByteArray()
        log.append(bytes, 0, bytes.size)
        // Reading in small windows from the start reproduces the text exactly: a window that would end inside a character stops before it.
        val out = StringBuilder()
        var offset = 0L
        while (offset < bytes.size) {
            val chunk = log.read(offset, 7)
            assertEquals(offset, chunk.start)
            val piece = chunk.bytes.decodeToString()
            assertFalse(piece, '�' in piece)
            out.append(piece)
            assertTrue("progress at $offset", chunk.next > offset)
            offset = chunk.next
        }
        assertEquals(text, out.toString())
        // An offset inside a character moves on to the next whole one; the end offset still counts the bytes returned.
        val inside = log.read(2, 7)
        assertEquals(3L, inside.start)
        assertFalse('�' in inside.bytes.decodeToString())
        assertEquals(inside.start + inside.bytes.size, inside.next)
        log.delete()
    }

    @Test
    fun aRingLogKeepsTheLastCapacityBytesAcrossWrapsAndOversizedWrites() {
        val log = ProcessLog(files.root.toPath().resolve("ring.log"), capacity = 100)
        fun bytes(from: Int, count: Int) = ByteArray(count) { ('a'.code + (from + it) % 26).toByte() }
        var written = 0
        for (size in listOf(30, 50, 40, 7, 250, 3, 99, 1)) {
            val chunk = bytes(written, size)
            log.append(chunk, 0, size)
            written += size
            val dropped = maxOf(0, written - 100).toLong()
            val all = log.read(0, 1000)
            assertEquals(dropped, all.droppedBefore)
            assertEquals(dropped, all.start)
            assertEquals(written.toLong(), all.next)
            assertEquals(bytes(dropped.toInt(), written - dropped.toInt()).decodeToString(), all.bytes.decodeToString())
            assertEquals(written.toLong(), log.size)
        }
        // The last bytes without an offset: the window is cut from the end.
        assertEquals(bytes(written - 10, 10).decodeToString(), log.read(null, 10).bytes.decodeToString())
        // After the writer closes, the data is still readable and further writes are dropped.
        log.closeWriter()
        log.append(byteArrayOf(1), 0, 1)
        assertEquals(written.toLong(), log.size)
        assertEquals(written.toLong(), log.read(0, 1000).next)
        log.delete()
        assertFalse(Files.exists(files.root.toPath().resolve("ring.log")))
    }

    @Test
    fun logTextHasHostPathsRedactedAndNextOffsetCountsTheRawBytes() {
        installRoot()
        val registry = registry()
        val secret = "/data/user/0/dev.example/files/secret"
        val plans = plans(registry, redact = { it.replace(secret, "<host-path>") })
        script = printing("open $secret failed\n")
        val outcome = start(plans)
        val id = idOf(outcome)
        assertFalse(outcome.output, secret in outcome.output)
        assertTrue(outcome.output, "open <host-path> failed" in outcome.output)
        val raw = "open $secret failed\n".encodeToByteArray().size
        assertTrue(outcome.output, "nextOffset=$raw" in outcome.output)
        val read = logs(plans, id)
        assertFalse(read.output, secret in read.output)
        assertTrue(read.output, "nextOffset=$raw" in read.output)
    }

    // --- tools, risk and cards

    @Test
    fun theFourToolsHaveStrictSchemasRisksAndCardsAndMalformedRequestsAreDenied() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        val names = plans.tools(context()).map { it.name }
        for (name in listOf("shell_process_start", "shell_process_logs", "shell_process_list", "shell_process_stop")) assertTrue(name, name in names)
        // Scheduled tasks get none of the four.
        assertTrue(plans.tools(context(), interactive = false).none { it.name.startsWith("shell_process_") })

        val start = tool(plans, "shell_process_start")
        fun risk(vararg pairs: Pair<String, Any>) = start.assess(buildJsonObject {
            for ((key, value) in pairs) when (value) {
                is Int -> put(key, value)
                else -> put(key, value as String)
            }
        })
        assertEquals(RiskAssessment.DESTRUCTIVE, risk("command" to "npm run dev"))
        assertEquals(RiskAssessment.DESTRUCTIVE, risk("command" to "x", "port" to 65535, "cwd" to "web"))
        for (bad in listOf(
            arrayOf("command" to ""), arrayOf("command" to "x", "port" to 0), arrayOf("command" to "x", "port" to 65536),
            arrayOf("command" to "x", "port" to "80"), arrayOf("command" to "x", "extra" to "y"), arrayOf("command" to "x", "cwd" to "../up"),
            arrayOf("command" to "a\u0000b"), arrayOf<Pair<String, Any>>(),
        )) assertEquals(bad.toList().toString(), RiskAssessment.DENIED, risk(*bad))
        assertEquals(RiskAssessment.DENIED, start.assess(buildJsonObject { put("command", JsonPrimitive(7)) }))

        val card = start.describe(buildJsonObject { put("command", "npm run dev"); put("port", 5173); put("cwd", "web") })
        assertEquals("shell_process_start", card.key)
        assertEquals("npm run dev", card.args.getValue("command").content)
        assertEquals("/workspace/web", card.args.getValue("directory").content)
        assertEquals("5173", card.args.getValue("port").content)
        assertEquals("project-a", card.args.getValue("project").content)
        assertEquals(setOf("command", "project"), start.describe(buildJsonObject { put("command", "x") }).args.keys - "directory")
        val chat = ToolContext("t", "chat-1", WorkspaceScope.ChatScratch("chat-1"))
        assertEquals("chat", tool(plans, "shell_process_start", chat).describe(buildJsonObject { put("command", "x") }).args.getValue("workspace").content)

        val logs = tool(plans, "shell_process_logs")
        assertEquals(RiskAssessment.READ_ONLY, logs.assess(buildJsonObject { put("processId", "p") }))
        assertEquals(RiskAssessment.READ_ONLY, logs.assess(buildJsonObject { put("processId", "p"); put("offset", 5) }))
        assertEquals(RiskAssessment.DENIED, logs.assess(buildJsonObject { put("processId", "p"); put("offset", -1) }))
        assertEquals(RiskAssessment.DENIED, logs.assess(buildJsonObject { put("processId", "p"); put("limit", 5) }))
        assertEquals("shell_process_logs", logs.describe(buildJsonObject { put("processId", "p"); put("offset", 5) }).key)
        assertEquals("5", logs.describe(buildJsonObject { put("processId", "p"); put("offset", 5) }).args.getValue("offset").content)
        val list = tool(plans, "shell_process_list")
        assertEquals(RiskAssessment.READ_ONLY, list.assess(JsonObject(emptyMap())))
        assertEquals(RiskAssessment.DENIED, list.assess(buildJsonObject { put("x", 1) }))
        val stop = tool(plans, "shell_process_stop")
        assertEquals(RiskAssessment.LOCAL_WRITE, stop.assess(buildJsonObject { put("processId", "p") }))
        assertEquals(RiskAssessment.DENIED, stop.assess(JsonObject(emptyMap())))
        assertEquals("p", stop.describe(buildJsonObject { put("processId", "p") }).args.getValue("processId").content)
        // The command stays in the foreground, and servers listen on loopback.
        assertTrue(start.description.contains("127.0.0.1"))
        assertTrue(start.description.contains("foreground"))
        assertTrue(start.description.contains("no interactive terminal"))
        for (tool in listOf(start, logs, list, stop)) assertEquals("object", tool.inputSchema.getValue("type").let { (it as JsonPrimitive).content })
        for (tool in listOf(start, logs, list, stop)) assertEquals(JsonPrimitive(false), tool.inputSchema.getValue("additionalProperties"))
    }

    @Test
    fun aRejectedRequestReservesNothing() {
        installRoot()
        val registry = registry(maxRunning = 1)
        val plans = plans(registry)
        val outcome = runBlocking {
            tool(plans, "shell_process_start").execute(buildJsonObject { put("command", ""); put("port", 99999) }, context())
        }
        assertEquals(false, outcome.succeeded)
        assertTrue(registry.processes.value.isEmpty())
        assertTrue(registry.reserve("chat-a", null) is Reserved.Ok)
    }

    // --- sweep

    @Test
    fun theStartSweepDeletesProcessCopiesAndLogsAPreviousAppProcessLeft() {
        val scratch = base.resolve("scratch")
        for (name in listOf("process-tmp/p1/x", "process-skills/p1/s", "process-logs/p1.log", "tmp/task/x", "skills/task/s")) {
            Files.createDirectories(scratch.resolve(name).parent)
            Files.write(scratch.resolve(name), byteArrayOf(1))
        }
        val runtime = UserlandRuntime(
            base.resolve("native"), workspaces, scratch,
            GlibcEnvironment(
                RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))),
                "https://example.invalid/x",
            ),
            UserlandProcesses(Path.of("/nonexistent")),
            SkillWorkingCopiesTest.port(),
            scope,
        )
        runtime.sweepScratch()
        for (name in listOf("process-tmp", "process-skills", "process-logs", "tmp", "skills")) assertFalse(name, Files.exists(scratch.resolve(name)))
        assertTrue(runtime.backgroundProcesses.processes.value.isEmpty())
    }

    @Test
    fun theRegistrySnapshotListsProcessesInStartOrderAndAStoppedEntryKeepsItsFields() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        script = { FakeProcess().also { p -> p.print("up\n"); p.onTerminate = { it.finish(143) } } }
        val first = idOf(start(plans, "one", port = 1))
        val second = idOf(start(plans, "two"))
        assertEquals(listOf(first, second), registry.processes.value.map(BackgroundProcess::processId))
        runBlocking { registry.stop(first, StopReason.USER) }
        val stopped = registry.processes.value.first()
        assertEquals(ProcessStatus.Stopped(StopReason.USER), stopped.status)
        assertEquals("one", stopped.command)
        assertEquals(1, stopped.port)
        assertTrue(stopped.startedAtMillis > 0)
    }

    // --- block, forget, log tail (11.3)

    @Test
    fun aBlockedConversationIsRefusedForTheModelAndOnlyThatConversation() {
        installRoot()
        val registry = registry()
        registry.blockStarts("chat-a")
        val refused = registry.reserve("chat-a", null) as Reserved.Refused
        assertEquals("This chat is being deleted. Nothing was started.", refused.message)
        assertTrue(registry.reserve("chat-b", null) is Reserved.Ok)

        script = printing("x")
        val outcome = start(plans(registry), "npm run dev")
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "being deleted" in outcome.output)
        assertTrue(launched.isEmpty())
        assertTrue(registry.processes.value.isEmpty())

        registry.unblockStarts("chat-a")
        assertTrue(registry.reserve("chat-a", null) is Reserved.Ok)
    }

    @Test
    fun forgetDropsTheEndedEntriesAndLogsOfOneConversationAndKeepsRunningOnes() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        script = { FakeProcess().also { p -> p.print("up\n"); p.onTerminate = { it.finish(143) } } }
        val gone = idOf(start(plans, "gone"))
        val running = idOf(start(plans, "running"))
        val other = idOf(start(plans, "other", context = context("chat-b")))
        runBlocking { registry.stop(gone, StopReason.USER); registry.stop(other, StopReason.USER) }
        assertTrue(Files.exists(logRoot.resolve("$gone.log")))

        runBlocking { registry.forget("chat-a") }

        assertEquals(listOf(running, other), registry.processes.value.map(BackgroundProcess::processId))
        assertFalse(Files.exists(logRoot.resolve("$gone.log")))
        assertTrue(Files.exists(logRoot.resolve("$other.log")))
        assertEquals(ProcessStatus.Running, statusOf(registry, running))
        assertNull(runBlocking { registry.logTail("chat-a", gone) })
    }

    @Test
    fun logTailChecksOwnershipTakesTheLastEightKibAndNeverSplitsACharacter() {
        installRoot()
        val registry = registry()
        val plans = plans(registry)
        val noise = "a".repeat(20_000)
        // The tail begins inside a three-byte character: 8191 bytes of it fit before the window, so the window starts mid-character.
        val text = noise + "界".repeat(3000)
        script = { FakeProcess().also { it.print(text) } }
        val id = idOf(start(plans, "x"))
        await("the log") { registry.logTailBlocking("chat-a", id).length > 100 }

        val tail = registry.logTailBlocking("chat-a", id)
        assertTrue(tail.encodeToByteArray().size <= 8 * 1024)
        assertTrue(tail.isNotEmpty())
        assertFalse(tail.contains('\uFFFD'))
        assertTrue(tail.all { it == '界' })
        // Another conversation's process is not visible here, nor is an unknown one.
        assertNull(runBlocking { registry.logTail("chat-b", id) })
        assertNull(runBlocking { registry.logTail("chat-a", "nope") })
    }

    @Test
    fun logTailRedactsWhatTheRedactFunctionHides() {
        installRoot()
        val registry = BackgroundProcesses(logRoot, scope, graceMillis = 150, redact = { it.replace("/data/secret", "<host>") })
        val plans = plans(registry)
        script = printing("listening on /data/secret/app\n")
        val id = idOf(start(plans, "x"))
        await("the log") { registry.logTailBlocking("chat-a", id).isNotEmpty() }
        assertEquals("listening on <host>/app\n", registry.logTailBlocking("chat-a", id))
    }

    private fun BackgroundProcesses.logTailBlocking(conversationId: String, processId: String): String =
        runBlocking { logTail(conversationId, processId) }.orEmpty()
}
