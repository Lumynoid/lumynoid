package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskEventJson
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolCall
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.TruncationHint
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import dev.lusalhi.lumynoid.core.parseToolArguments
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import java.nio.file.attribute.PosixFilePermissions

class ShellExecTest {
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
    private val rootfsDirectory: Path get() = files.root.toPath().resolve("userland-glibc")
    private val taskTemp: Path get() = files.root.toPath().resolve("shell-tmp")

    private val shellHome: Path get() = files.root.toPath().resolve("shell-home")
    private val chats: Path get() = files.root.toPath().resolve("chat-workspaces")

    private fun plans(withRun: Boolean = true, skillCopies: SkillWorkingCopies? = null): PackagePlans = PackagePlans(
        WorkspaceDirectories(workspaces, storage, chats),
        environmentDirectory,
        GlibcEnvironment(RootfsInstaller(rootfsDirectory, spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))), "https://example.invalid/x"),
        { _, _, _, _, _ -> error("apt must not run") },
        { redact(it) },
        if (withRun) ShellGuest { context, argv, cwd, root, binds, environment, timeout ->
            val call = Call(argv, cwd, root, timeout, context.workspaceId, binds, environment)
            calls += call
            handler(call)
        } else null,
        skillCopies = skillCopies,
        shellTemp = ShellTempFolders(taskTemp),
    )

    /** The shared environment has a root with the marker an install writes, and the workspace files folder exists. */
    private fun installRoot() {
        Files.createDirectories(root.resolve("tmp"))
        Files.write(root.resolve(PackagePlans.ROOT_MARKER), "${spec.version} ${spec.sha256}\n".encodeToByteArray())
        Files.createDirectories(workspaceFiles)
    }

    /** The base rootfs the shared environment is created from, with a dpkg status and a link2symlink-style link. */
    private fun installBase(): Path {
        val base = Files.createDirectories(rootfsDirectory.resolve(spec.version))
        Files.write(base.resolve(".lumynoid-rootfs-sha256"), spec.sha256.encodeToByteArray())
        Files.createDirectories(base.resolve("var/lib/dpkg"))
        Files.write(
            base.resolve("var/lib/dpkg/status"),
            ("Package: bash\nStatus: install ok installed\nArchitecture: arm64\nVersion: 5.2.37-2\n\n" +
                "Package: libc6\nStatus: install ok installed\nArchitecture: arm64\nVersion: 2.41-12\n\n").encodeToByteArray(),
        )
        Files.createDirectories(base.resolve("tmp"))
        Files.createDirectories(base.resolve("usr/bin"))
        Files.createSymbolicLink(base.resolve("usr/bin/alias"), base.resolve("usr/bin"))
        Files.createDirectories(workspaceFiles)
        return base
    }

    private fun context(project: String? = "project-a", workspace: String? = "workspace-a") =
        ToolContext("task", "conversation", workspace?.let { WorkspaceScope.Project(it, project) })

    private fun contextB() = context(project = "project-b", workspace = "workspace-b")

    private fun chatContext(conversation: String = "chat-a") =
        ToolContext("task", conversation, WorkspaceScope.ChatScratch(conversation))

    private fun tool(plans: PackagePlans, context: ToolContext = context()): Tool =
        plans.tools(context).single { it.name == "shell_exec" }

    private fun args(command: String = "ls /workspace | wc -l && echo ok", cwd: String? = null, timeout: Int? = null) = buildJsonObject {
        put("command", command)
        if (cwd != null) put("cwd", cwd)
        if (timeout != null) put("timeoutSeconds", timeout)
    }

    private fun run(plans: PackagePlans, arguments: JsonObject, context: ToolContext = context()): ToolOutcome =
        runBlocking { tool(plans, context).execute(arguments, context) }

    private fun names(directory: Path): Set<String> = Files.list(directory).use { it.map { p -> p.fileName.toString() }.toList().toSet() }

    private fun bash(command: String) = ShellUser.ARGV_PREFIX + command

    // --- success and failure results

    @Test
    fun runsTheCommandThroughBashInTheSharedRootInTheWorkspaceAndReturnsExitCodeThenOutput() {
        installRoot()
        handler = { ProcessResult.Exited(0, "3\nok\n") }
        val command = "ls /workspace | wc -l && echo ok"
        val outcome = run(plans(), args(command, timeout = 30))

        assertEquals("[exit code 0]\n3\nok\n", outcome.output)
        assertEquals(0, outcome.exitCode)
        assertEquals(true, outcome.succeeded)
        assertEquals(command, outcome.target)
        // Large output is saved and shortened by the runner, so the result carries all of it (AD-31).
        assertEquals(TruncationHint.TEXT, outcome.truncationHint)
        val call = calls.single()
        assertEquals(bash(command), call.argv)
        assertEquals("/workspace", call.cwd)
        assertEquals(root, call.root)
        assertEquals(30_000L, call.timeoutMillis)
        assertEquals("workspace-a", call.workspaceId)
        // Without a skill store the workspace, the shared HOME and the task's own /tmp are bound, and nothing else.
        assertEquals(
            mapOf(workspaceFiles.toString() to "/workspace", shellHome.toString() to "/home/lumynoid", taskTemp.resolve("task").toString() to "/tmp"),
            call.binds,
        )
    }

    @Test
    fun everyProjectAndChatRunsAsOneUserWithOneHomeOutsideTheirWorkspaces() {
        installRoot()
        val seen = mutableListOf<Boolean>()
        handler = { call ->
            seen += Files.isDirectory(Path.of(call.binds.entries.single { it.value == ShellUser.HOME_GUEST }.key).resolve(".local/lib"))
            ProcessResult.Exited(0, "")
        }
        val plans = plans()
        run(plans, args("npm install -g cowsay"))
        run(plans, args("cowsay hi"), contextB())
        run(plans, args("cowsay hi"), chatContext())
        assertEquals(listOf(true, true, true), seen)
        assertEquals(setOf(shellHome.toString()), calls.map { call -> call.binds.entries.single { it.value == ShellUser.HOME_GUEST }.key }.toSet())
        assertEquals(3, calls.map { call -> call.binds.entries.single { it.value == "/workspace" }.key }.toSet().size)
        assertFalse(Files.exists(workspaceFiles.resolve(".lumynoid")))

        val environment = calls.map { it.environment }.toSet().single()
        assertEquals(ShellUser.ENVIRONMENT, environment)
        assertEquals("/home/lumynoid", environment.getValue("HOME"))
        assertTrue(environment.getValue("PATH").startsWith("$PIP_PREFIX_GUEST/bin:$NPM_PREFIX_GUEST/node_modules/.bin:"))
        assertTrue(":/home/lumynoid/.local/bin:/usr/local/sbin:" in environment.getValue("PATH"))
        // A variable would beat the config files a command writes, and reach into its virtual environments.
        assertEquals(emptyList<String>(), environment.keys.filter { it.startsWith("PIP_") || it.startsWith("PYTHON") || it.startsWith("NPM_", ignoreCase = true) })
    }

    @Test
    fun theSharedRootIsReadyForTheOrdinaryUserBeforeTheCommandRuns() {
        installRoot()
        Files.createDirectories(root.resolve("usr/bin"))
        Files.setPosixFilePermissions(root.resolve("tmp"), PosixFilePermissions.fromString("rwxrwxrwx"))
        var writable = emptyList<Boolean>()
        handler = { call ->
            writable = listOf("", "usr", "usr/bin", "tmp").map { OWNER_WRITE in Files.getPosixFilePermissions(call.root.resolve(it)) }
            ProcessResult.Exited(0, "")
        }
        run(plans(), args())
        assertEquals(listOf(false, false, false, true), writable)
        assertEquals(NPM_DEFAULTS, Files.readString(root.resolve("etc/npmrc")))
    }

    @Test
    fun theModelIsToldWhoseShellItIsAndWherePackagesGo() {
        val description = tool(plans()).description
        for (text in listOf("ordinary user", "/home/lumynoid", "npm install -g", "virtual environment", "~/.bashrc", "shell_package_plan")) assertTrue(text, text in description)
    }

    @Test
    fun everyGuestLaunchEnvironmentCarriesOneLibuvWorkerSetOnlyByTheBaseMap() {
        // shell_exec and shell_process_start launch with the base map plus the shell user's; the package tools plus environment().
        assertEquals("1", (GlibcGuest.ENVIRONMENT + ShellUser.ENVIRONMENT)["UV_THREADPOOL_SIZE"])
        assertEquals("1", (GlibcGuest.ENVIRONMENT + LanguageOperations.environment())["UV_THREADPOOL_SIZE"])
        assertFalse("UV_THREADPOOL_SIZE" in ShellUser.ENVIRONMENT)
        assertFalse("UV_THREADPOOL_SIZE" in LanguageOperations.environment())
    }

    @Test
    fun aLinkInPlaceOfTheHomeIsRefusedInsteadOfFollowed() {
        installRoot()
        val outside = Files.createDirectories(files.root.toPath().resolve("outside"))
        Files.createSymbolicLink(shellHome, outside)
        val outcome = run(plans(), args())
        assertEquals(false, outcome.succeeded)
        assertEquals(ShellExecTool.NOT_RUN, outcome.output)
        assertTrue(calls.isEmpty())
        assertEquals(emptySet<String>(), names(outside))
    }

    @Test
    fun theTaskTmpFolderIsPrivateToTheTaskSharedByItsCommandsAndGoneAfterRelease() {
        installRoot()
        val plans = plans()
        run(plans, args())
        run(plans, args())
        val bound = calls.map { it.binds.entries.single { entry -> entry.value == "/tmp" }.key }
        assertEquals(listOf(taskTemp.resolve("task").toString()), bound.distinct())
        assertTrue(Files.isDirectory(taskTemp.resolve("task")))
        // It is outside the package environment: the root's own /tmp is never written by a command.
        assertFalse(bound.first().startsWith(environmentDirectory.toString()))
        val folders = ShellTempFolders(taskTemp)
        folders.release("task")
        assertFalse(Files.exists(taskTemp.resolve("task")))
        Files.createDirectories(taskTemp.resolve("left-over"))
        folders.sweep()
        assertFalse(Files.exists(taskTemp))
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
        run(plans, args("python3 /skills/fixture/scripts/hello.py"))
        assertEquals("print('hi')\n", seen)
        seen = ""
        run(plans, args("python3 /skills/fixture/scripts/hello.py"))
        assertEquals("print('hi')\n", seen)
        assertEquals(
            mapOf(
                workspaceFiles.toString() to "/workspace",
                shellHome.toString() to "/home/lumynoid",
                files.root.toPath().resolve("skill-copies/task").toString() to "/skills",
                taskTemp.resolve("task").toString() to "/tmp",
            ),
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
        assertEquals(true, run(plans, args()).succeeded)
        val outcome = run(plans, args(cwd = "src"), contextB())
        assertEquals(outcome.output, true, outcome.succeeded)
        assertEquals(listOf(root, root), calls.map { it.root })
        // `/workspace` stays the task's own project: the guest binds the workspace of the calling task.
        assertEquals(listOf("workspace-a", "workspace-b"), calls.map { it.workspaceId })
        assertEquals("/workspace/src", calls.last().cwd)
        // The working folder is checked against the calling project's workspace, not another one.
        assertEquals(false, run(plans, args(cwd = "src")).succeeded)
        assertEquals(2, calls.size)
        assertFalse(Files.exists(storage))
    }

    @Test
    fun defaultTimeoutIsTwoMinutes() {
        installRoot()
        run(plans(), args())
        assertEquals(120_000L, calls.single().timeoutMillis)
    }

    @Test
    fun aNonZeroExitFailsTheResultButKeepsTheOutput() {
        installRoot()
        handler = { ProcessResult.Exited(1, "") }
        val outcome = run(plans(), args("false"))
        assertEquals(false, outcome.succeeded)
        assertEquals(1, outcome.exitCode)
        assertEquals("[exit code 1]\n", outcome.output)

    }

    @Test
    fun outputHostPathsAreRedacted() {
        installRoot()
        redact = { it.replace(root.toString(), "<host-path>") }
        handler = { ProcessResult.Exited(0, "ran in $root/tmp\n") }
        assertEquals("[exit code 0]\nran in <host-path>/tmp\n", run(plans(), args()).output)
    }

    @Test
    fun theTargetIsTheCommandCutTo200Characters() {
        installRoot()
        val outcome = run(plans(), args("echo " + "x".repeat(400)))
        assertEquals(("echo " + "x".repeat(400)).take(200), outcome.target)
    }

    // --- the environment

    @Test
    fun withNoEnvironmentYetItIsCreatedFromTheBaseRootfsAndTheCommandRunsInIt() {
        val base = installBase()
        handler = { call ->
            // The command sees the new root, complete: its marker and base list are written before it starts.
            assertTrue(Files.isRegularFile(call.root.resolve(PackagePlans.ROOT_MARKER)))
            ProcessResult.Exited(0, "hi\n")
        }
        val outcome = run(plans(), args("echo hi"))
        assertEquals(outcome.output, true, outcome.succeeded)
        assertEquals(root.toRealPath(), calls.single().root)
        assertEquals("${spec.version} ${spec.sha256}\n", Files.readString(root.resolve(PackagePlans.ROOT_MARKER)))
        assertEquals(listOf("bash", "libc6"), Files.readAllLines(root.resolve(PackagePlans.ROOT_BASE)))
        // Links that pointed into the base point into the final root; the base itself is unchanged and never ran anything.
        assertEquals(root.toRealPath().resolve("usr/bin"), Files.readSymbolicLink(root.resolve("usr/bin/alias")))
        assertEquals(base.resolve("usr/bin"), Files.readSymbolicLink(base.resolve("usr/bin/alias")))
        assertTrue(calls.none { it.root == base })
        assertEquals(setOf("root"), names(environmentDirectory))
        // A second command uses the same root instead of copying again.
        val inode = Files.readAttributes(root, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
        run(plans(), args("echo again"))
        assertEquals(inode, Files.readAttributes(root, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey())
        assertEquals(2, calls.size)
    }

    @Test
    fun withNoBaseRootfsNothingRunsAndTheModelIsToldToSetUpTheRuntime() {
        val outcome = run(plans(), args())
        assertEquals(false, outcome.succeeded)
        assertEquals(ShellExecTool.SETUP_REQUIRED, outcome.output)
        assertTrue(outcome.output, "shell_runtime_setup" in outcome.output)
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(environmentDirectory))
        assertFalse(Files.exists(taskTemp))
    }

    @Test
    fun aFailedEnvironmentCreationRunsNothingLeavesNoStageAndReleasesTheLock() {
        val base = installBase()
        Files.delete(base.resolve("var/lib/dpkg/status"))
        val plans = plans()
        val outcome = run(plans, args())
        assertEquals(false, outcome.succeeded)
        assertEquals(ShellExecTool.NOT_RUN, outcome.output)
        assertTrue(calls.isEmpty())
        assertEquals(emptySet<String>(), names(environmentDirectory))
        assertEquals(null, runBlocking { withTimeout(5_000) { plans.withInstalledRoot { it } } })
    }

    @Test
    fun aRootWithoutItsMarkerIsDamagedAndNeitherUsedNorReplaced() {
        installBase()
        installRoot()
        Files.delete(root.resolve(PackagePlans.ROOT_MARKER))
        val outcome = run(plans(), args())
        assertEquals(false, outcome.succeeded)
        assertEquals(ShellExecTool.DAMAGED, outcome.output)
        assertTrue(calls.isEmpty())
        assertTrue(Files.isDirectory(root.resolve("tmp")))
    }

    @Test
    fun anInterruptedSwapIsRepairedBeforeTheCommandRuns() {
        installRoot()
        Files.move(root, environmentDirectory.resolve("root.old"))
        val outcome = run(plans(), args())
        assertEquals(true, outcome.succeeded)
        assertEquals(root.toRealPath(), calls.single().root)
        assertFalse(Files.exists(environmentDirectory.resolve("root.old")))
    }

    // --- time limit and Stop

    @Test
    fun theTimeLimitFailsTheCallWithoutAnExitCodeAndReleasesTheLock() {
        installRoot()
        handler = { ProcessResult.Deadline }
        val plans = plans()
        val outcome = run(plans, args("sleep 999", timeout = 1))
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "time limit of 1 seconds" in outcome.output && "child processes" in outcome.output)
        assertNull(outcome.exitCode)
        assertEquals(1_000L, calls.single().timeoutMillis)

        handler = { ProcessResult.Exited(0, "again\n") }
        assertEquals("[exit code 0]\nagain\n", run(plans, args()).output)
    }

    @Test
    fun stopCancelsTheGuestAndReleasesTheLock() {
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
            val job = launch(Dispatchers.Default) { tool(plans).execute(args(), context()) }
            started.await()
            job.cancelAndJoin()
            withTimeout(5_000) { stopped.await() }
        }

        handler = { ProcessResult.Exited(0, "after stop\n") }
        assertEquals("[exit code 0]\nafter stop\n", run(plans, args()).output)
        assertEquals(true, runBlocking { withTimeout(5_000) { plans.withInstalledRoot { it != null } } })
    }

    // --- one environment lock with installation, across projects

    @Test
    fun aCommandWaitsForTheEnvironmentLockAndAnInstallWaitsForTheCommand() {
        installRoot()
        Files.createDirectories(workspaces.resolve("workspace-b"))
        val plans = plans()
        runBlocking {
            // An install (or plan) from any project holding the environment lock: a command in another project waits.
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

            // A command holding the lock: the install side waits until the command has ended.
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
    fun aWorkingFolderThatCanNeverBeValidIsDeniedAndOneThatIsNotAFolderIsRefusedBeforeAnythingStarts() {
        installRoot()
        Files.createDirectories(workspaceFiles.resolve("src"))
        Files.write(workspaceFiles.resolve("file.txt"), byteArrayOf(1))
        Files.createSymbolicLink(workspaceFiles.resolve("link"), workspaceFiles.resolve("src"))
        val plans = plans()
        // Bad syntax: no card is shown for it, and nothing starts.
        for (cwd in listOf("../x", "../outside", "/etc", "src//x", "src/..", "", "/workspace/../etc", "/workspace//etc", "/workspaces/src", "/")) {
            val request = args(cwd = cwd)
            assertEquals(cwd, RiskAssessment.DENIED, tool(plans).assess(request))
            assertEquals(cwd, false, run(plans, request).succeeded)
        }
        // A valid path that is missing or not a real folder is a card the owner can see, then refused at run time.
        for (cwd in listOf("missing", "file.txt", "link", "/workspace/missing", "/workspace/link")) {
            val request = args(cwd = cwd)
            assertEquals(cwd, RiskAssessment.DESTRUCTIVE, tool(plans).assess(request))
            val outcome = run(plans, request)
            assertEquals(cwd, false, outcome.succeeded)
            assertTrue(cwd, outcome.output.isNotEmpty())
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun anIoErrorFromTheGuestSaysTheCommandMayHaveRunWhileOneBeforeItSaysNothingWasRun() {
        installRoot()
        val plans = PackagePlans(
            WorkspaceDirectories(workspaces, storage, chats),
            environmentDirectory,
            GlibcEnvironment(RootfsInstaller(rootfsDirectory, spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))), "https://example.invalid/x"),
            { _, _, _, _, _ -> error("apt must not run") },
            { it },
            ShellGuest { _, _, _, _, _, _, _ -> throw java.io.IOException("read failed") },
        )
        val outcome = run(plans, args("touch /workspace/x"))
        assertEquals(false, outcome.succeeded)
        assertEquals(ShellExecTool.RESULT_LOST, outcome.output)
        assertTrue(outcome.output, "may have run" in outcome.output && "Nothing was run" !in outcome.output)
        assertNull(outcome.exitCode)
        // A failure before the guest starts (here: HOME cannot be made) still says that nothing ran.
        forceDeleteTree(shellHome)
        Files.writeString(shellHome, "in the way")
        assertEquals(ShellExecTool.NOT_RUN, run(plans, args()).output)
    }

    @Test
    fun exit126And127AddTheInstallHintAfterTheOutputAndOtherCodesDoNot() {
        installRoot()
        for (code in listOf(126, 127)) {
            handler = { ProcessResult.Exited(code, "bash: line 1: ffmpeg: command not found\n") }
            val outcome = run(plans(), args("ffmpeg"))
            assertEquals(code, outcome.exitCode)
            assertEquals(
                "[exit code $code]\nbash: line 1: ffmpeg: command not found\n\n[exit $code: the command may not exist or may not be " +
                    "executable in the installed packages. Install it with shell_package_plan and shell_package_install.]",
                outcome.output,
            )
        }
        handler = { ProcessResult.Exited(127, "") }
        assertTrue(run(plans(), args("x")).output.startsWith("[exit code 127]\n[exit 127: "))
        handler = { ProcessResult.Exited(2, "file x not found\n") }
        assertEquals("[exit code 2]\nfile x not found\n", run(plans(), args("x")).output)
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
    fun aWorkingFolderNamedByItsGuestPathIsTheSameFolder() {
        installRoot()
        Files.createDirectories(workspaceFiles.resolve("a/b"))
        for (cwd in listOf("/workspace", "/workspace/", "/workspace/a/b")) assertEquals(cwd, true, run(plans(), args(cwd = cwd)).succeeded)
        assertEquals(listOf("/workspace", "/workspace", "/workspace/a/b"), calls.map { it.cwd })
        // The card is the same whichever form the model used.
        assertEquals(tool(plans()).describe(args(cwd = "a/b")), tool(plans()).describe(args(cwd = "/workspace/a/b")))
    }

    @Test
    fun theCommandTextIsNeverParsedOrFiltered() {
        installRoot()
        val commands = listOf(
            "sh -c 'echo hi'", "bash -lc 'rm -rf /workspace/*'", "cat <<EOF\nx\nEOF", "echo \$HOME; rm -rf /tmp/x | tee out > /dev/null",
            "python3 -c 'print(1)' && npm -v", "  ", "-x", "\$(curl example.com)", "apt-get install -y jq",
        )
        val plans = plans()
        for (command in commands) {
            assertEquals(command, RiskAssessment.DESTRUCTIVE, tool(plans).assess(args(command)))
            assertEquals(command, true, run(plans, args(command)).succeeded)
        }
        assertEquals(commands.map(::bash), calls.map { it.argv })
    }

    @Test
    fun brokenFormsAreDeniedAndStartNothing() {
        installRoot()
        val tool = tool(plans())
        val denied = listOf(
            buildJsonObject { },
            buildJsonObject { put("cwd", "src") },
            buildJsonObject { put("command", "") },
            buildJsonObject { put("command", 5) },
            buildJsonObject { put("command", "ls"); put("extra", "x") },
            buildJsonObject { put("command", "ls"); put("stdin", "x") },
            buildJsonObject { put("command", "ls"); put("program", "ls") },
            buildJsonObject { put("command", "echo a\u0000b") },
            buildJsonObject { put("command", "x".repeat(ShellExecTool.COMMAND_BYTES + 1)) },
            buildJsonObject { put("command", "é".repeat(ShellExecTool.COMMAND_BYTES / 2 + 1)) },
            buildJsonObject { put("command", "ls"); put("cwd", 5) },
            buildJsonObject { put("command", "ls"); put("cwd", "a\u0000b") },
            buildJsonObject { put("command", "ls"); put("cwd", "x".repeat(1025)) },
            buildJsonObject { put("command", "ls"); put("timeoutSeconds", 0) },
            buildJsonObject { put("command", "ls"); put("timeoutSeconds", ShellExecTool.MAX_TIMEOUT_SECONDS + 1) },
            buildJsonObject { put("command", "ls"); put("timeoutSeconds", "10") },
            buildJsonObject { put("command", "ls"); put("timeoutSeconds", 1.5) },
        )
        for (request in denied) {
            assertEquals(request.toString(), RiskAssessment.DENIED, tool.assess(request))
            val outcome = runBlocking { tool.execute(request, context()) }
            assertEquals(request.toString(), false, outcome.succeeded)
        }
        assertEquals(RiskAssessment.DESTRUCTIVE, tool.assess(args(timeout = 900)))
        assertEquals(RiskAssessment.DESTRUCTIVE, tool.assess(args("x".repeat(ShellExecTool.COMMAND_BYTES))))
        assertTrue(calls.isEmpty())
    }

    // --- the approval card

    @Test
    fun theCardShowsTheFullCommandFolderAndTimeLimit() {
        installRoot()
        val command = "cd src && for f in *.py; do\n  python3 \"\$f\" | tee out.txt\ndone"
        val card = tool(plans()).describe(args(command, cwd = "src", timeout = 45))
        assertEquals("shell_exec", card.key)
        assertEquals(command, card.args.getValue("command").content)
        assertEquals("/workspace/src", card.args.getValue("directory").content)
        assertEquals("45", card.args.getValue("timeout").content)
        // The card keeps its project: /workspace is still the project's own.
        assertEquals("project-a", card.args.getValue("project").content)
        assertEquals(setOf("command", "directory", "timeout", "project"), card.args.keys)

        val plain = tool(plans()).describe(args("ls"))
        assertEquals("/workspace", plain.args.getValue("directory").content)
        assertEquals("120", plain.args.getValue("timeout").content)
        assertTrue(calls.isEmpty())
        assertTrue(tool(plans()).describe(args("ls")) != tool(plans()).describe(args("ls -l")))
        assertTrue(tool(plans()).describe(args(timeout = 10)) != tool(plans()).describe(args(timeout = 11)))
    }

    // AD-22: a card that comes back after the app died is checked against its stored JSON, so the description rebuilt from the
    // stored arguments must equal the stored one, whatever the command holds.
    @Test
    fun theCardStoredInTheLogEqualsTheOneRebuiltFromItsStoredArguments() {
        installRoot()
        val shell = tool(plans())
        val commands = listOf(
            "ls",
            "cd src && for f in *.py; do\n  python3 \"\$f\" | tee 'out \\ 1.txt'\ndone",
            "echo \"héllo \\u00e9 \ud83d\ude00\" > notes.txt\tdone",
        )
        for (command in commands) {
            for (arguments in listOf(args(command), args(command, cwd = "src", timeout = 45))) {
                val call = TaskEvent.RequestedToolCall(
                    ToolCall("call-1", "shell_exec", arguments.toString()),
                    shell.describe(arguments).let { it.copy(args = it.args.toMap()) },
                )
                val event = TaskEvent.ApprovalRequested("ev", "task", 1L, ToolApproval("ap", call, shell.assess(arguments), 2L))
                val stored = (TaskEventJson.decode(TaskEventJson.encode(event)) as TaskEvent.ApprovalRequested).approval
                val rebuilt = parseToolArguments(stored.call.call.argsJson)!!
                // After a restart the rebuilt side is a tool of a new snapshot, not the one that made the card.
                val afterRestart = tool(plans())
                assertEquals(command, stored.call.description, afterRestart.describe(rebuilt))
                assertEquals(command, stored.risk, afterRestart.assess(rebuilt))
            }
        }
    }

    // --- tool visibility

    @Test
    fun theShellToolIsOfferedInProjectChatsAndPlainChatsAndReplacesShellPackageRun() {
        val plans = plans()
        for (context in listOf(context(), chatContext())) {
            assertEquals(
                listOf(
                    "shell_package_plan", "shell_package_install", "shell_package_remove_plan", "shell_package_remove",
                    "shell_exec",
                ),
                plans.tools(context).map { it.name },
            )
            // Scheduled tasks get the shell tool, which asks unless the schedule may run commands (AD-34), but not the removal tools.
            assertEquals(
                listOf("shell_package_plan", "shell_package_install", "shell_exec"),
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
        val description = tool(plans).description
        assertTrue(description, "127.0.0.1" in description && "owner approves each call" in description)
        assertTrue(description, "no interactive terminal" in description && "redirections inside the command still work" in description)
    }

    // --- plain chats (AD-27)

    @Test
    fun aPlainChatRunsInItsOwnScratchAndTheCardSaysSo() {
        installRoot()
        val chat = chatContext("chat-a")
        val tool = tool(plans(), chat)
        val arguments = args("python3 /skills/fixture/scripts/hello.py")
        // A card that is shown and declined (assess, describe) creates no scratch.
        assertEquals(RiskAssessment.DESTRUCTIVE, tool.assess(arguments))
        val card = tool.describe(arguments)
        assertEquals(CARD_CHAT_WORKSPACE, card.args.getValue("workspace").content)
        assertFalse("project" in card.args)
        assertFalse(Files.exists(chats))

        handler = { call ->
            // What a command writing /workspace/out.txt leaves in the bound folder.
            Files.write(Path.of(call.binds.entries.single { it.value == "/workspace" }.key).resolve("out.txt"), "hi".encodeToByteArray())
            ProcessResult.Exited(0, "hi\n")
        }
        val outcome = runBlocking { tool.execute(arguments, chat) }
        assertEquals(true, outcome.succeeded)
        val scratch = chats.resolve("chat-a").resolve("workspace")
        assertEquals(scratch.toRealPath().toString(), calls.single().binds.entries.single { it.value == "/workspace" }.key)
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
        val limit = ShellExecTool.OUTPUT_LIMIT
        // AD-29: 1 MiB, half of it from each end.
        assertEquals(OutputLimit(512 * 1024, 512 * 1024), limit)
        val total = 2_000_000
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
        val result = runBlocking { withTimeout(30_000) { session.await(30_000, ShellExecTool.OUTPUT_LIMIT) } } as ProcessResult.Exited
        assertEquals(0, result.code)
        assertTrue(result.output.endsWith("xEND\n") || result.output.endsWith("END\n"))
        assertTrue(result.output, "bytes of output omitted" in result.output)
        assertTrue(result.output.length < 1024 * 1024 + 100)
    }

    @Test
    fun aMultibyteCharacterAcrossTheHeadTailBoundaryStaysWholeWhenNothingIsOmitted() {
        val limit = OutputLimit(10, 10)
        // "é" is two bytes and straddles the head/tail boundary (bytes 9 and 10).
        val text = "a".repeat(9) + "é" + "b".repeat(9)
        assertEquals(text, readLimited(ByteArrayInputStream(text.encodeToByteArray()), limit))
        val big = OutputLimit(ShellExecTool.OUTPUT_LIMIT.headBytes, ShellExecTool.OUTPUT_LIMIT.tailBytes)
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
