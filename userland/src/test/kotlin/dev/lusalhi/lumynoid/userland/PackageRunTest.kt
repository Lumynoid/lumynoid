package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class PackageRunTest {
    @get:Rule val files = TemporaryFolder()

    private class Call(
        val argv: List<String>, val cwd: String, val root: Path, val timeoutMillis: Long, val workspaceId: String?,
        val binds: Map<String, String>, val environment: Map<String, String> = emptyMap(),
    )

    private val spec = RootfsSpec(
        "debian-trixie-minbase-20261121-r1",
        "lumynoid-rootfs-debian-trixie-minbase-20261121-r1-arm64.tar.gz",
        31_598_273L,
        "9abe69af1d07826ba8c6b9c9dcd6e380eaf7926891b37117f10026778faf1407",
    )
    private val calls = mutableListOf<Call>()
    private var handler: suspend (Call) -> ProcessResult = { ProcessResult.Exited(0, "ok\n") }
    private var redact: (String) -> String = { it }

    private val storage: Path get() = files.root.toPath().resolve("package-plans")
    private val workspaces: Path get() = files.root.toPath().resolve("workspaces")
    /** The one shared package environment (AD-28). */
    private val environmentDirectory: Path get() = files.root.toPath().resolve("package-env")
    private val root: Path get() = environmentDirectory.resolve("root")
    private val workspaceFiles: Path get() = workspaces.resolve("workspace-a")

    private val chats: Path get() = files.root.toPath().resolve("chat-workspaces")

    private fun plans(withRun: Boolean = true, skillCopies: SkillWorkingCopies? = null): PackagePlans = PackagePlans(
        WorkspaceDirectories(workspaces, storage, chats),
        environmentDirectory,
        GlibcEnvironment(RootfsInstaller(files.root.toPath().resolve("userland-glibc"), spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))), "https://example.invalid/x"),
        { _, _, _, _, _ -> error("apt must not run") },
        { redact(it) },
        if (withRun) PackageRunGuest { context, argv, cwd, root, binds, environment, timeout ->
            val call = Call(argv, cwd, root, timeout, context.workspaceId, binds, environment)
            calls += call
            handler(call)
        } else null,
        skillCopies = skillCopies,
    )

    /** The shared environment has a root with the marker an install writes, and the workspace files folder exists. */
    private fun installRoot() {
        Files.createDirectories(root.resolve("tmp"))
        Files.write(root.resolve(PackagePlans.ROOT_MARKER), "${spec.version} ${spec.sha256}\n".encodeToByteArray())
        Files.createDirectories(workspaceFiles)
    }

    private fun context(project: String? = "project-a", workspace: String? = "workspace-a") =
        ToolContext("task", "conversation", workspace?.let { WorkspaceScope.Project(it, project) })

    private fun contextB() = context(project = "project-b", workspace = "workspace-b")

    private fun chatContext(conversation: String = "chat-a") =
        ToolContext("task", conversation, WorkspaceScope.ChatScratch(conversation))

    private fun tool(plans: PackagePlans, context: ToolContext = context()): Tool =
        plans.tools(context).single { it.name == "shell_package_run" }

    private fun args(
        program: String = "python3",
        args: List<String>? = listOf("job.py"),
        stdin: String? = null,
        cwd: String? = null,
        timeout: Int? = null,
    ) = buildJsonObject {
        put("program", program)
        if (args != null) put("args", JsonArray(args.map(::JsonPrimitive)))
        if (stdin != null) put("stdin", stdin)
        if (cwd != null) put("cwd", cwd)
        if (timeout != null) put("timeoutSeconds", timeout)
    }

    private fun run(plans: PackagePlans, arguments: JsonObject): ToolOutcome =
        runBlocking { tool(plans).execute(arguments, context()) }

    private fun names(directory: Path): Set<String> = Files.list(directory).use { it.map { p -> p.fileName.toString() }.toList().toSet() }

    /** The host file a guest `/tmp/<name>` path stands for. */
    private fun stdinFileOf(call: Call): Path = call.root.resolve("tmp").resolve(call.argv[3].removePrefix("/tmp/"))

    // --- success and failure results

    @Test
    fun runsTheProgramFromTheSharedRootInTheWorkspaceAndReturnsOutputAndExitCode() {
        installRoot()
        handler = { ProcessResult.Exited(0, "hello\n") }
        val outcome = run(plans(), args(program = "python3", args = listOf("job.py", "--n", "3"), timeout = 30))

        assertEquals("[exit code 0]\nhello\n", outcome.output)
        assertEquals(0, outcome.exitCode)
        assertEquals(true, outcome.succeeded)
        assertEquals("python3", outcome.target)
        assertNull(outcome.truncationHint)
        val call = calls.single()
        assertEquals(listOf("python3", "job.py", "--n", "3"), call.argv)
        assertEquals("/workspace", call.cwd)
        assertEquals(root, call.root)
        assertEquals(30_000L, call.timeoutMillis)
        assertEquals("workspace-a", call.workspaceId)
        // Without a skill store only the workspace is bound.
        assertEquals(mapOf(workspaceFiles.toString() to "/workspace"), call.binds)
    }

    @Test
    fun installedSkillsAreBoundAtSkillsAsAFreshCopyForEachRun() {
        installRoot()
        val skill = SkillWorkingCopiesTest.artifact("fixture", "scripts/hello.py" to "print('hi')\n")
        val copies = SkillWorkingCopies(files.root.toPath().resolve("skill-copies"), SkillWorkingCopiesTest.port(skill))
        var seen = ""
        handler = { call ->
            val host = Path.of(call.binds.entries.single { it.value == "/skills" }.key)
            seen = Files.readString(host.resolve("fixture/scripts/hello.py"))
            // A script changes its copy; the next run starts from the approved files again.
            Files.writeString(host.resolve("fixture/scripts/hello.py"), "changed")
            ProcessResult.Exited(0, "hi\n")
        }
        val plans = plans(skillCopies = copies)
        run(plans, args(program = "python3", args = listOf("/skills/fixture/scripts/hello.py")))
        assertEquals("print('hi')\n", seen)
        seen = ""
        run(plans, args(program = "python3", args = listOf("/skills/fixture/scripts/hello.py")))
        assertEquals("print('hi')\n", seen)
        assertEquals(
            mapOf(workspaceFiles.toString() to "/workspace", files.root.toPath().resolve("skill-copies/task").toString() to "/skills"),
            calls.last().binds,
        )
        copies.release("task")
        assertFalse(Files.exists(files.root.toPath().resolve("skill-copies/task")))
    }

    @Test
    fun anotherProjectRunsFromTheSameSharedRootWithItsOwnWorkspace() {
        installRoot()
        Files.createDirectories(workspaces.resolve("workspace-b/src"))
        val plans = plans()
        assertEquals(true, runBlocking { tool(plans).execute(args(), context()) }.succeeded)
        val outcome = runBlocking { tool(plans, contextB()).execute(args(cwd = "src"), contextB()) }
        assertEquals(outcome.output, true, outcome.succeeded)
        assertEquals(listOf(root, root), calls.map { it.root })
        // `/workspace` stays the task's own project: the guest binds the workspace of the calling task.
        assertEquals(listOf("workspace-a", "workspace-b"), calls.map { it.workspaceId })
        assertEquals("/workspace/src", calls.last().cwd)
        // The working folder is checked against the calling project's workspace, not another one.
        assertEquals(false, runBlocking { tool(plans).execute(args(cwd = "src"), context()) }.succeeded)
        assertEquals(2, calls.size)
        assertFalse(Files.exists(storage))
    }

    @Test
    fun defaultTimeoutIsTwoMinutesAndAnArgumentFreeProgramRuns() {
        installRoot()
        run(plans(), args(program = "/usr/bin/git", args = null))
        assertEquals(listOf("/usr/bin/git"), calls.single().argv)
        assertEquals(120_000L, calls.single().timeoutMillis)
    }

    @Test
    fun aNonZeroExitFailsTheResultButKeepsTheOutput() {
        installRoot()
        handler = { ProcessResult.Exited(3, "Traceback...\n") }
        val outcome = run(plans(), args())
        assertEquals(false, outcome.succeeded)
        assertEquals(3, outcome.exitCode)
        assertEquals("[exit code 3]\nTraceback...\n", outcome.output)
    }

    @Test
    fun aProgramThatCannotBeFoundExplainsItWhetherRunDirectlyOrThroughTheStdinWrapper() {
        installRoot()
        // Direct launch: PRoot itself fails its guest PATH lookup and exits 1 with this message (path.c `which`).
        handler = {
            ProcessResult.Exited(
                1,
                "proot error: 'ffmpeg' not found (root = /host/root, cwd = /workspace, \$PATH=/usr/local/sbin:/usr/bin)\n" +
                    "fatal error: see `libproot.so --help`.\n",
            )
        }
        val direct = run(plans(), args(program = "ffmpeg", args = null))
        assertEquals(false, direct.succeeded)
        assertEquals(1, direct.exitCode)
        assertTrue(direct.output, "not found (root" in direct.output && "shell_package_install" in direct.output)

        handler = { ProcessResult.Exited(1, "proot error: './tool' is not executable\nfatal error: see `libproot.so --help`.\n") }
        assertTrue("shell_package_install" in run(plans(), args(program = "./tool", args = null)).output)

        // Behind the wrapper the shell reports 127 for a missing program and 126 for one it cannot execute.
        for (code in listOf(126, 127)) {
            handler = { ProcessResult.Exited(code, "sh: 1: exec: ffmpeg: not found\n") }
            val wrapped = run(plans(), args(program = "ffmpeg", args = null, stdin = "x"))
            assertEquals(code, wrapped.exitCode)
            assertTrue(wrapped.output, "not found" in wrapped.output && "shell_package_install" in wrapped.output)
        }

        // An ordinary failure, or output that merely mentions "not found", gets no note.
        handler = { ProcessResult.Exited(2, "file x not found\n") }
        assertEquals("[exit code 2]\nfile x not found\n", run(plans(), args()).output)
    }

    @Test
    fun outputHostPathsAreRedacted() {
        installRoot()
        redact = { it.replace(root.toString(), "<host-path>") }
        handler = { ProcessResult.Exited(0, "ran in $root/tmp\n") }
        assertEquals("[exit code 0]\nran in <host-path>/tmp\n", run(plans(), args()).output)
    }

    // --- stdin wrapper

    @Test
    fun stdinGoesThroughTheAppWrapperAndTheTemporaryFileIsRemoved() {
        installRoot()
        var written: String? = null
        handler = { call ->
            written = Files.readString(stdinFileOf(call))
            ProcessResult.Exited(0, "done\n")
        }
        val text = "echo \$HOME; rm -rf /\n\"quoted\" 'single' `tick`\n"
        val outcome = run(plans(), args(program = "/bin/sh", args = listOf("job.sh", "a b", "\$(x)"), stdin = text))

        assertEquals(true, outcome.succeeded)
        val call = calls.single()
        assertEquals(listOf("/bin/sh", "-c", PackageRunTool.STDIN_WRAPPER), call.argv.take(3))
        assertEquals("exec \"\$@\" < \"\$0\"", call.argv[2])
        assertTrue(call.argv[3].startsWith("/tmp/.lumynoid-stdin-"))
        // The model's text is data in a file and the program's own arguments follow untouched.
        assertEquals(listOf("/bin/sh", "job.sh", "a b", "\$(x)"), call.argv.drop(4))
        assertEquals(text, written)
        assertEquals(emptySet<String>(), names(root.resolve("tmp")))
    }

    @Test
    fun withoutStdinTheProgramIsCalledDirectlyAndNoFileIsWritten() {
        installRoot()
        run(plans(), args(stdin = null))
        assertEquals("python3", calls.single().argv.first())
        assertEquals(emptySet<String>(), names(root.resolve("tmp")))
    }

    // --- no root

    @Test
    fun withNoPackagesInstalledYetNothingStarts() {
        val outcome = run(plans(), args())
        assertEquals(false, outcome.succeeded)
        assertEquals(PackageRunTool.NO_ROOT, outcome.output)
        assertTrue(outcome.output, outcome.output.startsWith("No packages are installed yet") && "shell_package_plan" in outcome.output)
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(environmentDirectory))
        // No fallback to the shared base rootfs: even an installed base is not used.
        Files.createDirectories(files.root.toPath().resolve("userland-glibc").resolve(spec.version))
        assertEquals(false, run(plans(), args()).succeeded)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aRootWithoutItsMarkerIsNotUsed() {
        installRoot()
        Files.delete(root.resolve(PackagePlans.ROOT_MARKER))
        assertEquals(false, run(plans(), args()).succeeded)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aRootWithAnUnreadableMarkerIsRefusedInsteadOfThrowing() {
        installRoot()
        val marker = root.resolve(PackagePlans.ROOT_MARKER)
        Files.setPosixFilePermissions(marker, PosixFilePermissions.fromString("---------"))
        assumeFalse("modes do not restrict this user", Files.isReadable(marker))
        val outcome = run(plans(), args())
        assertEquals(false, outcome.succeeded)
        assertTrue(calls.isEmpty())
        val planTool = plans().tools(context()).single { it.name == "shell_package_plan" }
        planTool.describe(buildJsonObject { put("packages", JsonArray(listOf(JsonPrimitive("jq")))) })
    }

    @Test
    fun anInterruptedSwapIsRepairedBeforeTheProgramRuns() {
        installRoot()
        Files.move(root, environmentDirectory.resolve("root.old"))
        val outcome = run(plans(), args())
        assertEquals(true, outcome.succeeded)
        assertEquals(root, calls.single().root)
        assertFalse(Files.exists(environmentDirectory.resolve("root.old")))
    }

    // --- time limit and Stop

    @Test
    fun theTimeLimitFailsTheCallRemovesStdinAndReleasesTheLock() {
        installRoot()
        handler = { ProcessResult.Deadline }
        val plans = plans()
        val outcome = run(plans, args(stdin = "x", timeout = 5))
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "time limit of 5 seconds" in outcome.output)
        assertNull(outcome.exitCode)
        assertEquals(emptySet<String>(), names(root.resolve("tmp")))

        handler = { ProcessResult.Exited(0, "again\n") }
        assertEquals("[exit code 0]\nagain\n", run(plans, args()).output)
    }

    @Test
    fun stopCancelsTheGuestRemovesStdinAndReleasesTheLock() {
        installRoot()
        val started = CompletableDeferred<Call>()
        val stopped = CompletableDeferred<Unit>()
        handler = { call ->
            started.complete(call)
            try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }
        val plans = plans()
        runBlocking {
            val job = launch(Dispatchers.Default) { tool(plans).execute(args(stdin = "input"), context()) }
            val call = started.await()
            assertTrue(Files.exists(stdinFileOf(call)))
            job.cancelAndJoin()
            withTimeout(5_000) { stopped.await() }
            assertFalse(Files.exists(stdinFileOf(call)))
        }
        assertEquals(emptySet<String>(), names(root.resolve("tmp")))

        handler = { ProcessResult.Exited(0, "after stop\n") }
        assertEquals("[exit code 0]\nafter stop\n", run(plans, args()).output)
        assertEquals(true, runBlocking { withTimeout(5_000) { plans.withInstalledRoot { it != null } } })
    }

    // --- one environment lock with installation, across projects

    @Test
    fun aRunWaitsForTheEnvironmentLockAndAnInstallWaitsForTheRun() {
        installRoot()
        Files.createDirectories(workspaces.resolve("workspace-b"))
        val plans = plans()
        runBlocking {
            // An install (or plan) from any project holding the environment lock: a run in another project waits until it lets go.
            val release = CompletableDeferred<Unit>()
            val holding = CompletableDeferred<Unit>()
            val installer = launch(Dispatchers.Default) {
                plans.withInstalledRoot {
                    holding.complete(Unit)
                    release.await()
                }
            }
            holding.await()
            val running = launch(Dispatchers.Default) { tool(plans, contextB()).execute(args(), contextB()) }
            delay(150)
            assertTrue(calls.isEmpty())
            release.complete(Unit)
            running.join()
            installer.join()
            assertEquals(1, calls.size)

            // A run holding the lock: the install side waits until the program has ended.
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            handler = {
                started.complete(Unit)
                finish.await()
                ProcessResult.Exited(0, "")
            }
            val longRun = launch(Dispatchers.Default) { tool(plans).execute(args(), context()) }
            started.await()
            var entered = false
            val waiting = launch(Dispatchers.Default) { plans.withInstalledRoot { entered = true } }
            delay(150)
            assertFalse(entered)
            finish.complete(Unit)
            longRun.join()
            waiting.join()
            assertTrue(entered)
        }
    }

    // --- validation

    @Test
    fun valuesTheContractForbidsAreRefusedWithAReasonAndStartNothing() {
        installRoot()
        Files.createDirectories(workspaceFiles.resolve("src"))
        Files.write(workspaceFiles.resolve("file.txt"), byteArrayOf(1))
        Files.createSymbolicLink(workspaceFiles.resolve("link"), workspaceFiles.resolve("src"))
        val refused = listOf(
            args(program = "-x"),
            args(program = ""),
            args(program = "py thon"),
            args(program = "py\$thon"),
            args(program = "python3\n"),
            args(args = listOf("a\u0000b")),
            args(program = "py\u0000"),
            args(stdin = "a\u0000b"),
            args(cwd = "a\u0000b"),
            args(program = "/bin/sh", args = listOf("-c", "echo hi")),
            args(program = "bash", args = listOf("-lc", "echo hi")),
            args(program = "/usr/bin/dash", args = listOf("-ec", "echo hi")),
            args(program = "sh", args = listOf("-s")),
            args(program = "sh", args = emptyList()),
            args(program = "sh", args = null, stdin = "echo hi"),
            args(program = "sh", args = listOf("-")),
            args(program = "bash", args = listOf("-o", "errexit")),
            args(program = "bash", args = listOf("-eo")),
            args(cwd = "../outside"),
            args(cwd = "/etc"),
            args(cwd = "src//x"),
            args(cwd = "src/.."),
            args(cwd = ""),
            args(cwd = "missing"),
            args(cwd = "file.txt"),
            args(cwd = "link"),
        )
        val plans = plans()
        for (request in refused) {
            val tool = tool(plans)
            assertEquals(request.toString(), RiskAssessment.DESTRUCTIVE, tool.assess(request))
            val outcome = runBlocking { tool.execute(request, context()) }
            assertEquals(request.toString(), false, outcome.succeeded)
            assertTrue(request.toString(), outcome.output.isNotEmpty())
        }
        assertTrue(calls.isEmpty())
        assertEquals(emptySet<String>(), names(root.resolve("tmp")))
    }

    @Test
    fun scriptsAndOtherInterpretersAreAllowed() {
        installRoot()
        Files.createDirectories(workspaceFiles.resolve("src"))
        val allowed = listOf(
            args(program = "/bin/sh", args = listOf("job.sh"), stdin = "input"),
            args(program = "bash", args = listOf("-e", "job.sh", "-c")),
            args(program = "bash", args = listOf("-eo", "pipefail", "job.sh")),
            args(program = "sh", args = listOf("--", "job.sh")),
            args(program = "python3", args = listOf("-c", "print(1)")),
            args(program = "./hello", args = null, cwd = "src"),
            args(program = "node", args = listOf("-e", "1")),
            args(program = "git+x/y_z.1", args = null),
        )
        for (request in allowed) {
            assertEquals(request.toString(), true, run(plans(), request).succeeded)
        }
        assertEquals(allowed.size, calls.size)
        assertEquals("/workspace/src", calls[5].cwd)
    }

    @Test
    fun aWorkingFolderInsideTheWorkspaceIsPassedAsAGuestPath() {
        installRoot()
        Files.createDirectories(workspaceFiles.resolve("a/b"))
        run(plans(), args(cwd = "a/b"))
        run(plans(), args(cwd = "."))
        assertEquals(listOf("/workspace/a/b", "/workspace"), calls.map { it.cwd })
    }

    @Test
    fun brokenFormsAreDeniedAndStartNothing() {
        installRoot()
        val tool = tool(plans())
        val longArg = "x".repeat(PackageRunTool.ARG_BYTES + 1)
        val denied = listOf(
            buildJsonObject { },
            buildJsonObject { put("args", JsonArray(emptyList())) },
            buildJsonObject { put("program", 5) },
            buildJsonObject { put("program", "a".repeat(256)) },
            buildJsonObject { put("program", "ls"); put("extra", "x") },
            buildJsonObject { put("program", "ls"); put("env", "A=B") },
            buildJsonObject { put("program", "ls"); put("args", "a b") },
            buildJsonObject { put("program", "ls"); put("args", JsonArray(listOf(JsonPrimitive(1)))) },
            buildJsonObject { put("program", "ls"); put("args", JsonArray(List(PackageRunTool.MAX_ARGS + 1) { JsonPrimitive("a") })) },
            buildJsonObject { put("program", "ls"); put("args", JsonArray(listOf(JsonPrimitive(longArg)))) },
            buildJsonObject { put("program", "ls"); put("args", JsonArray(listOf(JsonPrimitive("é".repeat(PackageRunTool.ARG_BYTES / 2 + 1))))) },
            buildJsonObject { put("program", "ls"); put("stdin", "x".repeat(PackageRunTool.STDIN_BYTES + 1)) },
            buildJsonObject { put("program", "ls"); put("stdin", 5) },
            buildJsonObject { put("program", "ls"); put("cwd", 5) },
            buildJsonObject { put("program", "ls"); put("timeoutSeconds", 0) },
            buildJsonObject { put("program", "ls"); put("timeoutSeconds", PackageRunTool.MAX_TIMEOUT_SECONDS + 1) },
            buildJsonObject { put("program", "ls"); put("timeoutSeconds", "10") },
            buildJsonObject { put("program", "ls"); put("timeoutSeconds", 1.5) },
        )
        for (request in denied) assertEquals(request.toString(), RiskAssessment.DENIED, tool.assess(request))
        assertEquals(RiskAssessment.DESTRUCTIVE, tool.assess(args(timeout = 900)))
        assertEquals(RiskAssessment.DESTRUCTIVE, tool.assess(args(args = List(PackageRunTool.MAX_ARGS) { "a" }, stdin = "x".repeat(PackageRunTool.STDIN_BYTES))))
        val outcome = runBlocking { tool.execute(denied[4], context()) }
        assertEquals(false, outcome.succeeded)
        assertTrue(calls.isEmpty())
    }

    // --- the approval card

    @Test
    fun theCardShowsProgramEveryArgumentStdinFolderAndTimeLimitInFull() {
        installRoot()
        val stdin = "line one\nline two with \"quotes\"\n"
        val card = tool(plans()).describe(
            args(program = "/bin/sh", args = listOf("job.sh", "two words", "a\"b"), stdin = stdin, cwd = "src", timeout = 45),
        )
        assertEquals("package_run", card.key)
        assertEquals("/bin/sh", card.args.getValue("program").content)
        // Arguments are shown as an escaped list so spaces and quotes cannot blur where one argument ends.
        assertEquals("[\"job.sh\",\"two words\",\"a\\\"b\"]", card.args.getValue("arguments").content)
        assertEquals(stdin, card.args.getValue("stdin").content)
        assertEquals("/workspace/src", card.args.getValue("directory").content)
        assertEquals("45", card.args.getValue("timeout").content)
        // The run card keeps its project: /workspace is still the project's own.
        assertEquals("project-a", card.args.getValue("project").content)

        val plain = tool(plans()).describe(args(args = null))
        assertEquals("[]", plain.args.getValue("arguments").content)
        assertEquals("/workspace", plain.args.getValue("directory").content)
        assertEquals("120", plain.args.getValue("timeout").content)
        assertFalse("stdin" in plain.args)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun cardAndAssessmentChangeWithTheArguments() {
        installRoot()
        val tool = tool(plans())
        assertTrue(tool.describe(args(args = listOf("a"))) != tool.describe(args(args = listOf("b"))))
        assertTrue(tool.describe(args(timeout = 10)) != tool.describe(args(timeout = 11)))
    }

    // --- tool visibility

    @Test
    fun theRunToolIsOfferedInProjectChatsAndPlainChatsThatMayRunPrograms() {
        val plans = plans()
        for (context in listOf(context(), chatContext())) {
            assertEquals(
                listOf(
                    "shell_package_plan", "shell_package_install", "shell_package_remove_plan", "shell_package_remove",
                    "shell_package_run",
                ),
                plans.tools(context).map { it.name },
            )
            // Scheduled tasks get neither the run tool nor the removal tools.
            assertEquals(
                listOf("shell_package_plan", "shell_package_install"),
                plans.tools(context, interactive = false).map { it.name },
            )
            assertEquals(WorkspaceNeed.ANY, plans.tools(context).last().workspaceNeed)
        }
        assertEquals(emptyList<Tool>(), plans.tools(context(project = null)))
        assertEquals(emptyList<Tool>(), plans.tools(context(workspace = null)))
        assertEquals(
            listOf("shell_package_plan", "shell_package_install", "shell_package_remove_plan", "shell_package_remove"),
            plans(withRun = false).tools(context()).map { it.name },
        )
    }

    // --- plain chats (AD-27)

    @Test
    fun aPlainChatRunsInItsOwnScratchAndTheCardSaysSo() {
        installRoot()
        val chat = chatContext("chat-a")
        val tool = tool(plans(), chat)
        val arguments = args(program = "python3", args = listOf("/skills/fixture/scripts/hello.py"))
        // A card that is shown and declined (assess, describe) creates no scratch.
        assertEquals(RiskAssessment.DESTRUCTIVE, tool.assess(arguments))
        val card = tool.describe(arguments)
        assertEquals(RUN_CARD_CHAT_WORKSPACE, card.args.getValue("workspace").content)
        assertFalse("project" in card.args)
        assertFalse(Files.exists(chats))

        handler = { call ->
            // What a script writing /workspace/out.txt leaves in the bound folder.
            Files.write(Path.of(call.binds.entries.single { it.value == "/workspace" }.key).resolve("out.txt"), "hi".encodeToByteArray())
            ProcessResult.Exited(0, "hi\n")
        }
        val outcome = runBlocking { tool.execute(arguments, chat) }
        assertEquals(true, outcome.succeeded)
        val scratch = chats.resolve("chat-a").resolve("workspace")
        assertEquals(mapOf(scratch.toRealPath().toString() to "/workspace"), calls.single().binds)
        assertEquals("/workspace", calls.single().cwd)
        assertEquals(root, calls.single().root)
        assertEquals("hi", Files.readAllBytes(scratch.resolve("out.txt")).decodeToString())
        // The plan folder beside it is never bound, and no project folder is made for the chat.
        assertEquals(setOf("workspace"), names(chats.resolve("chat-a")))
        assertEquals(setOf("workspace-a"), names(workspaces))
    }

    @Test
    fun chatsAndProjectsNeverShareAWorkspaceFolder() {
        installRoot()
        val plans = plans()
        for (context in listOf(chatContext("chat-a"), chatContext("chat-b"), context())) {
            runBlocking { tool(plans, context).execute(args(), context) }
        }
        val bound = calls.map { call -> call.binds.entries.single { it.value == "/workspace" }.key }
        assertEquals(3, bound.toSet().size)
        assertEquals(chats.resolve("chat-b").resolve("workspace").toRealPath().toString(), bound[1])
        assertEquals(workspaceFiles.toRealPath().toString(), bound[2])
        // A project card keeps its project field exactly as before.
        assertEquals("project-a", tool(plans).describe(args()).args.getValue("project").content)
        assertFalse("workspace" in tool(plans).describe(args()).args)
    }

    // --- bounded output

    @Test
    fun largeOutputKeepsTheHeadAndTheTailWithAMarker() {
        val limit = PackageRunTool.OUTPUT_LIMIT
        val total = 1_000_000
        val bytes = ByteArray(total) { ('a' + (it / 1000) % 26).code.toByte() }
        val text = readLimited(ByteArrayInputStream(bytes), limit)

        val omitted = total - limit.headBytes - limit.tailBytes
        val marker = "\n[... $omitted bytes of output omitted ...]\n"
        assertEquals(limit.headBytes + marker.length + limit.tailBytes, text.length)
        assertEquals(bytes.decodeToString(0, limit.headBytes), text.substring(0, limit.headBytes))
        assertEquals(marker, text.substring(limit.headBytes, limit.headBytes + marker.length))
        assertEquals(bytes.decodeToString(total - limit.tailBytes, total), text.substring(text.length - limit.tailBytes))
    }

    @Test
    fun outputWithinTheLimitIsReturnedWholeAndTheBoundaryIsExact() {
        val limit = OutputLimit(10, 5)
        assertEquals("", readLimited(ByteArrayInputStream(ByteArray(0)), limit))
        assertEquals("short", readLimited(ByteArrayInputStream("short".encodeToByteArray()), limit))
        assertEquals("0123456789abcde", readLimited(ByteArrayInputStream("0123456789abcde".encodeToByteArray()), limit))
        assertEquals(
            "0123456789\n[... 1 bytes of output omitted ...]\nbcdef",
            readLimited(ByteArrayInputStream("0123456789abcdef".encodeToByteArray()), limit),
        )
        assertEquals(
            "0123\n[... 7 bytes of output omitted ...]\n",
            readLimited(ByteArrayInputStream("0123456789a".encodeToByteArray()), OutputLimit(4, 0)),
        )
    }

    @Test
    fun aSessionReadsABigOutputToTheEndWithoutBlockingTheChild() {
        val processes = UserlandProcesses(Path.of("/nonexistent"))
        // 5 MB written as fast as the pipe allows: a reader that stopped at the limit would stall the child forever.
        val process = ProcessBuilder("sh", "-c", "head -c 5000000 /dev/zero | tr '\\0' 'x'; echo END")
            .redirectErrorStream(true).start()
        val session = processes.Session("task", process) {}
        val result = runBlocking { withTimeout(30_000) { session.await(30_000, PackageRunTool.OUTPUT_LIMIT) } } as ProcessResult.Exited
        assertEquals(0, result.code)
        assertTrue(result.output.endsWith("xEND\n") || result.output.endsWith("END\n"))
        assertTrue(result.output, "bytes of output omitted" in result.output)
        assertTrue(result.output.length < 50_000)
    }

    @Test
    fun aMultibyteCharacterAcrossTheHeadTailBoundaryStaysWholeWhenNothingIsOmitted() {
        val limit = OutputLimit(10, 10)
        // "é" is two bytes and straddles the head/tail boundary (bytes 9 and 10).
        val text = "a".repeat(9) + "é" + "b".repeat(9)
        assertEquals(text, readLimited(ByteArrayInputStream(text.encodeToByteArray()), limit))
        val big = OutputLimit(PackageRunTool.OUTPUT_LIMIT.headBytes, PackageRunTool.OUTPUT_LIMIT.tailBytes)
        val wide = "x".repeat(big.headBytes - 1) + "é" + "y".repeat(100)
        assertEquals(wide, readLimited(ByteArrayInputStream(wide.encodeToByteArray()), big))
    }

    @Test
    fun cutOutputNeverSplitsACharacter() {
        fun cut(text: String) = readLimited(ByteArrayInputStream(text.encodeToByteArray()), OutputLimit(4, 4))
        // Both cuts fall inside a two-byte "é": the whole character is omitted, and counted as omitted.
        assertEquals("abc\n[... 9 bytes of output omitted ...]\nbcd", cut("abcébbbbbébcd"))
        // A four-byte character that does not fit goes whole; one that ends exactly at the cut stays.
        assertEquals("ab\n[... 8 bytes of output omitted ...]\nwxyz", cut("ab😀0000wxyz"))
        assertEquals("abé\n[... 3 bytes of output omitted ...]\néyz", cut("abé000éyz"))
    }

    @Test
    fun redactionAlsoReplacesTheResolvedFormOfARoot() {
        val real = Files.createDirectories(files.root.toPath().resolve("real/data"))
        val link = files.root.toPath().resolve("link")
        Files.createSymbolicLink(link, files.root.toPath().resolve("real"))
        val configured = link.resolve("data")
        val resolved = configured.toRealPath()
        assertTrue(resolved != configured)
        val text = "root = $resolved/x and $configured/y and ${files.root.toPath().resolve("missing")}"
        val redacted = redactRoots(text, listOf(configured, files.root.toPath().resolve("missing")))
        assertEquals("root = <host-path>/x and <host-path>/y and <host-path>", redacted)
        assertTrue(Files.exists(real))
    }
}
