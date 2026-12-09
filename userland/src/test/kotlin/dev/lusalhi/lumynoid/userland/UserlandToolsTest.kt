package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolTask
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
    private val url = "https://github.com/lusalhi/lumynoid/releases/download/v0.6.0/${spec.asset}"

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

    private val context = ToolContext("task", "chat", "workspace", "project")
    private fun tools() = runtime().tools(ToolTask(context, TaskRequest(Origin.User, "chat", "hello")))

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
}
