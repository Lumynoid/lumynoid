package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolTask
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The app bundles no Node, npm or built-in script (AD-28): the tool list a project chat gets, and what is left of setup and probe. */
class UserlandToolsTest {
    @get:Rule val files = TemporaryFolder()

    private val base: Path get() = files.root.toPath()
    private val spec = RootfsSpec(
        "debian-trixie-minbase-20261121-r1",
        "lumynoid-rootfs-debian-trixie-minbase-20261121-r1-arm64.tar.gz",
        31_598_273L,
        "9abe69af1d07826ba8c6b9c9dcd6e380eaf7926891b37117f10026778faf1407",
    )
    private val url = "https://github.com/Lumynoid/lumynoid/releases/download/v0.6.0/${spec.asset}"

    private fun runtime() = UserlandRuntime(
        base.resolve("native"),
        base.resolve("workspaces"),
        base.resolve("scratch"),
        GlibcEnvironment(
            RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { error("no download") }, UserlandProcesses(Path.of("/nonexistent"))),
            url,
        ),
        UserlandProcesses(Path.of("/nonexistent")),
    )

    private val context = ToolContext("task", "chat", WorkspaceScope.Project("workspace", "project"))
    private fun tools(context: ToolContext = this.context, origin: Origin = Origin.User) =
        runtime().tools(ToolTask(context, TaskRequest(origin, context.conversationId, "hello")))

    private fun chat(id: String) = ToolContext("task-$id", id, WorkspaceScope.ChatScratch(id))
    private val chats: Path get() = base.resolve("chat-workspaces")

    /** The names the core registry offers: it hides a tool whose [WorkspaceNeed] the task's scope does not meet. */
    private fun registry(context: ToolContext, origin: Origin = Origin.User) = tools(context, origin).filter {
        when (it.workspaceNeed) {
            WorkspaceNeed.NONE -> true
            WorkspaceNeed.PROJECT -> context.scope is WorkspaceScope.Project
            WorkspaceNeed.ANY -> context.scope != null
        }
    }.map { it.name }

    @Test
    fun aProjectChatGetsNoNpmScriptOrSecondSetupToolAndKeepsTheFileTools() {
        val names = tools().map { it.name }
        assertFalse(names.toString(), "shell_npm_install" in names)
        assertFalse(names.toString(), "shell_run_script" in names)
        // One setup tool: shell_runtime_setup also prepares what the package tools need (9.12).
        assertFalse(names.toString(), "shell_glibc_setup" in names)
        assertEquals(1, names.count { it.endsWith("_setup") })
        for (name in listOf(
            "shell_runtime_setup", "shell_runtime_probe", "shell_read_file", "shell_create_file", "shell_replace_file",
            "shell_package_plan", "shell_package_install",
        )) {
            assertTrue(name, name in names)
        }
    }

    @Test
    fun theProbeOffersOnlyTheWorkspaceListingAndDeniesTheOldVersionCheck() {
        val probe = tools().single { it.name == "shell_runtime_probe" }
        val operation = probe.inputSchema.getValue("properties").jsonObject.getValue("operation").jsonObject
        assertEquals(JsonArray(listOf(JsonPrimitive("list_workspace"))), operation["enum"])
        assertEquals(RiskAssessment.READ_ONLY, probe.assess(buildJsonObject { put("operation", "list_workspace") }))
        assertEquals(RiskAssessment.DENIED, probe.assess(buildJsonObject { put("operation", "versions") }))
        assertFalse(probe.description.contains("Node"))
    }

    @Test
    fun withoutTheBaseRootfsTheListingAsksForSetupAndStartsNothing() {
        val outcome = runBlocking { runtime().operate(RuntimeOperation.LIST_WORKSPACE, context) }
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "shell_runtime_setup" in outcome.output)
        assertFalse(Files.exists(base.resolve("scratch")))
    }

    @Test
    fun setupCoversOnlyTheDebianBaseRootfs() {
        val setup = tools().single { it.name == "shell_runtime_setup" }
        assertFalse(setup.description.contains("Node"))
        assertEquals(RiskAssessment.EGRESS, setup.assess(JsonObject(emptyMap())))
        val card = setup.describe(JsonObject(emptyMap()))
        assertEquals("runtime_setup", card.key)
        assertEquals(spec.version, card.args.getValue("version").content)
        assertEquals(url, card.args.getValue("source").content)
        assertEquals(spec.size.toString(), card.args.getValue("sizeBytes").content)
    }

    // --- setup failures (data only, no throw)

    private val archive = "rootfs archive bytes".repeat(1_000).encodeToByteArray()
    private val archiveSpec = RootfsSpec(spec.version, spec.asset, archive.size.toLong(), sha256Hex(archive))

    private fun setupRuntime(source: RootfsSource, extractor: RootfsExtractor = RootfsExtractor { _, _, _, _ -> }) = UserlandRuntime(
        base.resolve("native"), base.resolve("workspaces"), base.resolve("scratch"),
        GlibcEnvironment(
            RootfsInstaller(base.resolve("userland-glibc"), archiveSpec, source, UserlandProcesses(Path.of("/nonexistent")), extractor),
            url,
        ),
        UserlandProcesses(Path.of("/nonexistent")),
    )

    private fun runSetup(runtime: UserlandRuntime) = runBlocking {
        runtime.tools(ToolTask(context, TaskRequest(Origin.User, context.conversationId, "hello")))
            .single { it.name == "shell_runtime_setup" }
            .execute(JsonObject(emptyMap()), context)
    }

    private fun serving(bytes: ByteArray) = RootfsSource { write -> write(bytes, bytes.size) }

    @Test
    fun everyKindOfSetupFailureIsAFailedOutcomeWithNoPathAndNothingInstalled() {
        val altered = archive.copyOf().also { it[0] = it[0].inc() }
        val unpack = RootfsExtractor { _, _, _, _ -> throw IOException("tar failed in ${base.resolve("secret")}") }
        val cases = listOf(
            "http" to setupRuntime(RootfsSource { throw IOException("Rootfs download returned HTTP 404") }),
            "network" to setupRuntime(RootfsSource { throw java.net.UnknownHostException("github.com in ${base.resolve("secret")}") }),
            "size" to setupRuntime(serving(archive + byteArrayOf(1))),
            "checksum" to setupRuntime(serving(altered)),
            "extraction" to setupRuntime(serving(archive), unpack),
        )
        for ((name, runtime) in cases) {
            val outcome = runSetup(runtime)
            assertEquals(name, false, outcome.succeeded)
            assertTrue("$name: ${outcome.output}", outcome.output.endsWith("Nothing was installed. Try again later."))
            assertFalse("$name: ${outcome.output}", outcome.output.contains(base.toString()))
            assertFalse("$name: ${outcome.output}", outcome.output.contains("secret"))
            assertFalse("$name: ${outcome.output}", outcome.output.contains("HTTP 404") || outcome.output.contains("github.com"))
            assertFalse(name, Files.exists(base.resolve("userland-glibc").resolve(spec.version)))
        }
        assertTrue(runSetup(cases[0].second).output.contains("download"))
        assertTrue(runSetup(cases[3].second).output.contains("checksum"))
        assertTrue(runSetup(cases[4].second).output.contains("unpacked"))
    }

    @Test
    fun aSuccessfulSetupStillSucceeds() {
        val outcome = runSetup(setupRuntime(serving(archive)))
        assertEquals(true, outcome.succeeded)
        assertEquals("Installed ${spec.version}.", outcome.output)
    }

    @Test
    fun aCancelledSetupPropagatesTheCancellation() {
        val runtime = setupRuntime(RootfsSource { throw CancellationException("cancelled") })
        assertThrows(CancellationException::class.java) { runSetup(runtime) }
    }

    @Test
    fun aCancelledTransferThatSurfacesAsAnIOExceptionStillEndsCancelled() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val runtime = setupRuntime(RootfsSource {
            started.complete(Unit)
            try {
                kotlinx.coroutines.awaitCancellation()
            } catch (_: CancellationException) {
                throw IOException("Canceled")
            }
        })
        val setup = runtime.tools(ToolTask(context, TaskRequest(Origin.User, context.conversationId, "hello")))
            .single { it.name == "shell_runtime_setup" }
        var outcome: dev.lusalhi.lumynoid.core.ToolOutcome? = null
        val job = async { outcome = setup.execute(JsonObject(emptyMap()), context) }
        started.await()
        job.cancel()
        assertThrows(CancellationException::class.java) { runBlocking { job.await() } }
        assertTrue(job.isCancelled)
        assertEquals(null, outcome)
    }

    // --- plain chats (AD-27)

    @Test
    fun aPlainChatGetsSetupProbeTheFileToolsAndTheFivePackageTools() {
        val expected = listOf(
            "shell_runtime_setup", "shell_runtime_probe", "shell_read_file", "shell_create_file", "shell_replace_file",
            "shell_show_file",
            "shell_package_plan", "shell_package_install", "shell_package_remove_plan", "shell_package_remove", "shell_exec",
            "shell_process_start", "shell_process_logs", "shell_process_list", "shell_process_stop",
        )
        assertEquals(expected, registry(chat("chat-a")))
        assertEquals(expected, registry(context))
        // A scheduled run from a plain chat plans and installs only, in its result conversation's scratch.
        assertEquals(
            expected - setOf(
                "shell_package_remove_plan", "shell_package_remove", "shell_exec",
                "shell_process_start", "shell_process_logs", "shell_process_list", "shell_process_stop",
            ),
            registry(chat("result-chat"), Origin.Scheduled("schedule")),
        )
        // A chat whose scope is unresolved (pending legacy adoption) gets none of them.
        assertEquals(emptyList<String>(), registry(ToolContext("task", "pending")))
        assertFalse(Files.exists(chats))
    }

    @Test
    fun fileToolsWriteToTheChatsOwnScratchAndNoOtherChatOrProjectSeesIt() {
        val a = chat("chat-a")
        val b = chat("chat-b")
        fun tool(name: String, context: ToolContext) = tools(context).single { it.name == name }
        val create = buildJsonObject {
            put("path", "a.txt")
            put("content", "only A")
        }
        // Assessing and describing the card creates nothing.
        assertEquals(RiskAssessment.LOCAL_WRITE, tool("shell_create_file", a).assess(create))
        tool("shell_create_file", a).describe(create)
        assertFalse(Files.exists(chats))

        val created = runBlocking { tool("shell_create_file", a).execute(create, a) }
        assertEquals(true, created.succeeded)
        assertEquals("a.txt", created.artifacts.single().path)
        assertEquals("only A", Files.readAllBytes(chats.resolve("chat-a/workspace/a.txt")).decodeToString())
        // The plan folder is made only when a plan is saved, and nothing went to the project roots.
        assertEquals(setOf("workspace"), Files.list(chats.resolve("chat-a")).use { s -> s.map { it.fileName.toString() }.toList().toSet() })
        assertFalse(Files.exists(base.resolve("workspaces/chat-a")))
        assertFalse(Files.exists(base.resolve("package-plans")))

        val read = buildJsonObject { put("path", "a.txt") }
        for (other in listOf(b, context)) {
            val outcome = runBlocking { tool("shell_read_file", other).execute(read, other) }
            assertEquals(other.toString(), false, outcome.succeeded)
            assertEquals("File not found.", outcome.output)
        }
        assertTrue(runBlocking { tool("shell_read_file", a).execute(read, a) }.output.contains("only A"))
    }

    @Test
    fun previewReadsOnlyAnExistingScratchOfThatChatAndNeverCreatesOne() {
        val a = chat("chat-a")
        val directories = UserlandRuntime.workspaceDirectories(base.resolve("workspaces"))
        val preview = WorkspacePreview(directories, WorkspaceScope.ChatScratch("chat-a"))
        assertEquals(null, preview.read("notes.md"))
        assertFalse(Files.exists(chats))

        val create = buildJsonObject {
            put("path", "notes.md")
            put("content", "# Notes")
        }
        runBlocking { tools(a).single { it.name == "shell_create_file" }.execute(create, a) }
        assertEquals("# Notes", preview.read("notes.md")?.decodeToString())
        assertEquals(null, WorkspacePreview(directories, WorkspaceScope.ChatScratch("chat-b")).read("notes.md"))
        assertEquals(null, WorkspacePreview(directories, WorkspaceScope.Project("chat-a")).read("notes.md"))
        assertFalse(Files.exists(chats.resolve("chat-b")))
        assertThrows(IllegalArgumentException::class.java) { WorkspacePreview(directories, WorkspaceScope.ChatScratch("../chat-a")) }

        // Deleting the chat deletes its scratch: the file card's preview is unavailable.
        runBlocking { UserlandRuntime.chatWorkspaces(base.resolve("workspaces")).delete("chat-a") }
        assertFalse(Files.exists(chats.resolve("chat-a")))
        assertEquals(null, preview.read("notes.md"))
    }

    @Test
    fun deletingAChatRemovesItsWholeTreeAndNothingShared() {
        val port = UserlandRuntime.chatWorkspaces(base.resolve("workspaces"))
        val tree = Files.createDirectories(chats.resolve("chat-a"))
        Files.createDirectories(tree.resolve("workspace/sub"))
        Files.write(tree.resolve("workspace/sub/x"), byteArrayOf(1))
        Files.createDirectories(tree.resolve("plans"))
        Files.write(tree.resolve("plans/plan.json"), byteArrayOf(2))
        val locked = tree.resolve("workspace/sub")
        Files.setPosixFilePermissions(locked, emptySet())
        val shared = Files.createDirectories(base.resolve("package-env/root/usr/bin"))
        Files.write(shared.resolve("jq"), byteArrayOf(3))
        Files.createDirectories(chats.resolve("chat-b/workspace"))

        runBlocking { port.delete("chat-a") }
        assertFalse(Files.exists(tree))
        assertTrue(Files.exists(chats.resolve("chat-b/workspace")))
        assertTrue(Files.exists(shared.resolve("jq")))
        // Retry-safe: a missing tree and an ID that never named a tree are no-ops.
        runBlocking { port.delete("chat-a") }
        runBlocking { port.delete("../chat-b") }
        assertTrue(Files.exists(chats.resolve("chat-b/workspace")))
        // A tree that cannot be removed fails the delete, so the chat's row is kept for a retry.
        Files.write(chats.resolve("chat-c"), byteArrayOf(4))
        assertThrows(java.io.IOException::class.java) { runBlocking { port.delete("chat-c") } }
    }

    @Test
    fun theSweepListsFirstThenDeletesOnlyTreesWithoutALiveConversation() {
        val port = UserlandRuntime.chatWorkspaces(base.resolve("workspaces"))
        // Nothing to sweep: the live IDs are never read.
        runBlocking { port.sweep { error("not read without trees") } }
        for (id in listOf("orphan", "live")) Files.createDirectories(chats.resolve("$id/workspace"))
        Files.write(chats.resolve("not-a-tree"), byteArrayOf(1))
        Files.createDirectories(chats.resolve(".hidden"))
        runBlocking {
            port.sweep {
                // A chat created after the listing, with its new tree, is never swept.
                Files.createDirectories(chats.resolve("created-meanwhile/workspace"))
                setOf("live")
            }
        }
        assertFalse(Files.exists(chats.resolve("orphan")))
        assertTrue(Files.exists(chats.resolve("live/workspace")))
        assertTrue(Files.exists(chats.resolve("created-meanwhile/workspace")))
        assertTrue(Files.exists(chats.resolve(".hidden")))
    }
}
