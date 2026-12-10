package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.SkillFolderPort
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.WorkspaceNeed
import dev.lusalhi.lumynoid.core.WorkspaceScope
import dev.lusalhi.lumynoid.userland.ShellExecTool.Companion.SKILLS_GUEST
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private typealias Handler = suspend (Path, List<String>) -> ProcessResult

private fun handler(block: Handler): Handler = block

class PackagePlansTest {
    @get:Rule val files = TemporaryFolder()

    private class Call(val argv: List<String>, val binds: Map<String, String>, val root: Path?)

    private val spec = RootfsSpec(
        "debian-trixie-minbase-20261121-r1",
        "lumynoid-rootfs-debian-trixie-minbase-20261121-r1-arm64.tar.gz",
        31_598_273L,
        "9abe69af1d07826ba8c6b9c9dcd6e380eaf7926891b37117f10026778faf1407",
    )
    private val sha = "a".repeat(64)
    private val EXTENDED_STATES = "Dir::State::extended_states=/var/cache/apt/extended_states"
    private val calls = mutableListOf<Call>()
    private var updateResult: ProcessResult = ProcessResult.Exited(0, "Reading package lists...\n")
    private var installResult: ProcessResult = ProcessResult.Exited(0, printUris("python3" to "3.13.5-1", "libpython3.13-stdlib" to "3.13.5-2", "tzdata" to "2025b-4+deb13u1"))
    private var downloadHandler: Handler = { archives, pins -> downloadAll(archives, pins) }
    private var installHandler: Handler = { root, pins -> installAll(root, pins) }
    private var purgeHandler: Handler = { root, names -> purgeAll(root, names) }
    private var freeBytes = Long.MAX_VALUE
    private var spaceFailure: RuntimeException? = null

    private val storage: Path get() = files.root.toPath().resolve("package-plans")
    /** Plain chats' scratch trees (AD-27): `<conversationId>/workspace` and `<conversationId>/plans`. */
    private val chats: Path get() = files.root.toPath().resolve("chat-workspaces")
    private val workspaceA: Path get() = storage.resolve("workspace-a")
    private val workspaceB: Path get() = storage.resolve("workspace-b")
    /** The one shared package environment (AD-28): `root`, `root.old`, `.stage-*` and `apt`. */
    private val env: Path get() = files.root.toPath().resolve("package-env")
    private val sharedRoot: Path get() = env.resolve("root")
    private val rootfsDirectory: Path get() = files.root.toPath().resolve("userland-glibc")
    private val base: Path get() = rootfsDirectory.resolve(spec.version)

    private fun installer() = RootfsInstaller(rootfsDirectory, spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent")))

    private fun content(name: String, version: String) = "deb $name $version".encodeToByteArray()
    private fun shaOf(bytes: ByteArray) = sha256Hex(bytes)

    private fun stanza(
        name: String,
        version: String,
        depends: String? = null,
        size: Long = 0,
        essential: Boolean = false,
        priority: String = "optional",
    ) = buildString {
        append("Package: $name\nStatus: install ok installed\nPriority: $priority\n")
        if (essential) append("Essential: yes\n")
        if (size > 0) append("Installed-Size: $size\n")
        append("Architecture: arm64\nVersion: $version\n")
        if (depends != null) append("Depends: $depends\n")
        append("Description: x\n continued\n\n")
    }

    private fun writeStatus(root: Path, packages: Map<String, String>) =
        writeStanzas(root, packages.map { (name, version) -> stanza(name, version) })

    private fun statusOf(root: Path): Map<String, String> =
        parseDpkgStatus(Files.readAllBytes(root.resolve("var/lib/dpkg/status")))!!.mapValues { it.value.version }

    private fun installRootfs() {
        val installed = Files.createDirectories(base)
        Files.write(installed.resolve(".lumynoid-rootfs-sha256"), spec.sha256.encodeToByteArray())
        writeStatus(installed, mapOf("bash" to "5.2.37-2", "libc6" to "2.41-12"))
    }

    /** Default fake download: apt stores each pinned package under its `name_version_arch.deb` name (epoch colon as %3a). */
    private fun downloadAll(archives: Path, pins: List<String>): ProcessResult {
        for (pin in pins) {
            val (name, version) = pin.split('=', limit = 2)
            Files.write(archives.resolve("${name}_${version.replace(":", "%3a")}_arm64.deb"), content(name, version))
        }
        return ProcessResult.Exited(0, "")
    }

    /** The status file's stanzas by package name, as written, so a fake dpkg keeps fields it does not change. */
    private fun stanzas(root: Path): LinkedHashMap<String, String> {
        val result = linkedMapOf<String, String>()
        for (block in Files.readAllBytes(root.resolve("var/lib/dpkg/status")).decodeToString().split("\n\n")) {
            if (block.isBlank()) continue
            result[block.lines().first { it.startsWith("Package: ") }.removePrefix("Package: ")] = block.trim('\n') + "\n\n"
        }
        return result
    }

    private fun writeStanzas(root: Path, stanzas: Collection<String>) {
        val status = root.resolve("var/lib/dpkg/status")
        Files.createDirectories(status.parent)
        Files.write(status, stanzas.joinToString("").encodeToByteArray())
    }

    /** Default fake dpkg: adds the pinned packages to the status file of the root it runs in. */
    private fun installAll(root: Path, pins: List<String>): ProcessResult {
        val packages = stanzas(root)
        for (pin in pins) {
            val (name, version) = pin.split('=', limit = 2)
            packages[name] = stanza(name, version)
            Files.createDirectories(root.resolve("usr/share/doc"))
            Files.write(root.resolve("usr/share/doc/$name"), content(name, version))
        }
        writeStanzas(root, packages.values)
        return ProcessResult.Exited(0, "")
    }

    /** Default fake `dpkg --purge`: drops the named stanzas and each package's program and documentation. */
    private fun purgeAll(root: Path, names: List<String>): ProcessResult {
        val packages = stanzas(root)
        for (name in names) {
            packages.remove(name)
            Files.deleteIfExists(root.resolve("usr/bin/$name"))
            Files.deleteIfExists(root.resolve("usr/share/doc/$name"))
        }
        writeStanzas(root, packages.values)
        return ProcessResult.Exited(0, "")
    }

    private fun plans(): PackagePlans = PackagePlans(
        WorkspaceDirectories(files.root.toPath().resolve("workspaces"), storage, chats),
        env,
        GlibcEnvironment(installer(), "https://example.invalid/${spec.asset}"),
        { _, argv, binds, root, _ ->
            // Package plans, installs and removals never see the skills (AD-21).
            check(SKILLS_GUEST !in binds.values) { "apt must not see /skills" }
            calls += Call(argv, binds, root)
            fun bound(guest: String) = Path.of(binds.entries.first { it.value == guest }.key)
            val pins = argv.dropWhile { it != "--no-remove" }.drop(1)
            when {
                argv.first() == "/usr/bin/dpkg" -> purgeHandler(checkNotNull(root), argv.drop(2))
                "update" in argv -> updateResult.also {
                    if (it is ProcessResult.Exited && it.code == 0) {
                        Files.write(bound("/var/lib/apt/lists").resolve("deb.debian.org_debian_dists_trixie_main_binary-arm64_Packages"), byteArrayOf(1))
                    }
                }
                "--print-uris" in argv -> installResult
                "--download-only" in argv -> downloadHandler(bound("/var/cache/apt").resolve("archives"), pins)
                "--no-download" in argv -> installHandler(checkNotNull(root), pins)
                else -> error("Unexpected apt command $argv")
            }
        },
        usableSpace = { spaceFailure?.let { throw it }; freeBytes },
        // A skill store is wired, so a leak of /skills into a plan, install or removal would show; only the run tool may ask.
        skillCopies = SkillWorkingCopies(files.root.toPath().resolve("skill-copies"), SkillFolderPort { error("only shell_exec copies skills") }),
    )

    private fun context(project: String? = "project-a", workspace: String? = "workspace-a") =
        ToolContext("task", "conversation", workspace?.let { WorkspaceScope.Project(it, project) })

    private fun contextB() = context(project = "project-b", workspace = "workspace-b")

    /** A plain chat's task: its own scratch workspace (AD-27). */
    private fun chat(conversation: String = "chat-a") = ToolContext("task", conversation, WorkspaceScope.ChatScratch(conversation))
    private fun chatPlans(conversation: String = "chat-a"): Path = chats.resolve(conversation).resolve("plans")

    private fun tool(plans: PackagePlans, name: String, context: ToolContext = context()): Tool =
        plans.tools(context).single { it.name == name }

    private fun packagesArgs(vararg names: String) = buildJsonObject { put("packages", JsonArray(names.map(::JsonPrimitive))) }
    private fun planArgs(digest: String) = buildJsonObject { put("plan", digest) }

    private fun printUris(vararg packages: Pair<String, String>, arch: String = "arm64") = packages.joinToString("") { (name, version) ->
        // As in real apt output: the local file name has the epoch, the pool URL does not.
        val file = "${name}_${version.replace(":", "%3a")}_$arch.deb"
        val pool = "${name}_${version.substringAfter(':').replace("+", "%2b").replace("~", "%7e")}_$arch.deb"
        val bytes = content(name, version)
        "'http://deb.debian.org/debian/pool/main/${name.first()}/$name/$pool' $file ${bytes.size} SHA256:${shaOf(bytes)}\n"
    }

    private fun <T> run(block: suspend () -> T): T = runBlocking { block() }

    private fun plan(plans: PackagePlans, vararg names: String, context: ToolContext = context()): ToolOutcome =
        run { tool(plans, "shell_package_plan", context).execute(packagesArgs(*names.ifEmpty { arrayOf("python3") }), context) }

    private fun installPlan(plans: PackagePlans, digest: String, context: ToolContext = context()): ToolOutcome =
        run { tool(plans, "shell_package_install", context).execute(planArgs(digest), context) }

    private fun names(directory: Path): Set<String> = Files.list(directory).use { it.map { p -> p.fileName.toString() }.toList().toSet() }

    private fun aptCalls(vararg marker: String) = calls.filter { call -> marker.all { it in call.argv } }

    // --- parser

    @Test
    fun parsesUrisIncludingEpochsAndArchitectureIndependentDependencies() {
        val output = "Reading package lists...\n" + printUris("python3" to "3.13.5-1", "tzdata" to "1:2025b-4") +
            printUris("media-types" to "13.0.0", arch = "all")
        val result = resolveAptInstall(listOf("python3"), 0, output) as AptResolution.Resolved
        assertEquals(listOf("python3", "tzdata", "media-types"), result.packages.map { it.name })
        assertEquals("1:2025b-4", result.packages[1].version)
        assertEquals("all", result.packages[2].architecture)
        assertEquals(shaOf(content("python3", "3.13.5-1")), result.packages[0].sha256)
    }

    @Test
    fun epochPackagesResolveAndAMismatchedPoolFileIsRejected() {
        val result = resolveAptInstall(listOf("git"), 0, printUris("git" to "1:2.47.2-0.2")) as AptResolution.Resolved
        assertEquals("1:2.47.2-0.2", result.packages.single().version)
        assertEquals("http://deb.debian.org/debian/pool/main/g/git/git_2.47.2-0.2_arm64.deb", result.packages.single().url)
        val otherVersion = "'http://deb.debian.org/debian/pool/main/g/git/git_9.9-1_arm64.deb' git_1%3a2.47.2-0.2_arm64.deb 10 SHA256:$sha"
        assertTrue(resolveAptInstall(listOf("git"), 0, otherVersion) is AptResolution.Rejected)
        val otherName = "'http://deb.debian.org/debian/pool/main/g/git/gitk_2.47.2-0.2_arm64.deb' git_1%3a2.47.2-0.2_arm64.deb 10 SHA256:$sha"
        assertTrue(resolveAptInstall(listOf("git"), 0, otherName) is AptResolution.Rejected)
    }

    @Test
    fun realAptLinesWithEncodedPlusAndTildeResolve() {
        val output = "'http://deb.debian.org/debian/pool/main/libo/libonig/libonig5_6.9.9-1%2bb1_arm64.deb' " +
            "libonig5_6.9.9-1+b1_arm64.deb 180512 SHA256:137e708575c0622d347815d19cb471a107546b16e9602805ee27afad7bba107f\n" +
            "'http://deb.debian.org/debian/pool/main/g/golang-defaults/golang-go_1.24%7e2_arm64.deb' " +
            "golang-go_2%3a1.24~2_arm64.deb 44336 SHA256:0e7ddd9562c6f5d2be6b448533a9221d5a2dc38e6e2321cf561df2f390da3454\n"
        val result = resolveAptInstall(listOf("golang-go", "libonig5"), 0, output) as AptResolution.Resolved
        assertEquals(listOf("2:1.24~2", "6.9.9-1+b1"), result.packages.sortedBy { it.name }.map { it.version })
        assertTrue(result.packages.any { it.url.endsWith("libonig5_6.9.9-1%2bb1_arm64.deb") })
    }

    @Test
    fun requestedNameThatResolvedToOtherPackagesIsRejected() {
        val output = printUris("python3" to "3.13.5-1", "tzdata" to "2025b-4")
        val result = resolveAptInstall(listOf("python3", "py*"), 0, output)
        assertTrue((result as AptResolution.Rejected).reason.contains("py*"))
        assertTrue(resolveAptInstall(listOf("tzdata", "python3-"), 0, output) is AptResolution.Rejected)
        assertTrue(resolveAptInstall(listOf("python3", "tzdata"), 0, output) is AptResolution.Resolved)
    }

    @Test
    fun missingPackageIsRejectedWithAReasonFromApt() {
        val result = resolveAptInstall(listOf("nope"), 100, "Reading package lists...\nE: Unable to locate package nope\n")
        val reason = (result as AptResolution.Rejected).reason
        assertTrue(reason, "not found" in reason && "Unable to locate package nope" in reason)
    }

    @Test
    fun nonArm64AndUntrustedSourcesAreRejected() {
        assertTrue(resolveAptInstall(listOf("x"), 0, printUris("x" to "1.0", arch = "amd64")) is AptResolution.Rejected)
        val foreign = "'http://evil.example/debian/pool/x_1.0_arm64.deb' x_1.0_arm64.deb 10 SHA256:$sha"
        assertTrue(resolveAptInstall(listOf("x"), 0, foreign) is AptResolution.Rejected)
        val https = "'https://deb.debian.org/debian/pool/x_1.0_arm64.deb' x_1.0_arm64.deb 10 SHA256:$sha"
        assertTrue(resolveAptInstall(listOf("x"), 0, https) is AptResolution.Rejected)
        val md5 = "'http://deb.debian.org/debian/pool/x_1.0_arm64.deb' x_1.0_arm64.deb 10 MD5Sum:" + "b".repeat(32)
        assertTrue(resolveAptInstall(listOf("x"), 0, md5) is AptResolution.Rejected)
        val mismatch = "'http://deb.debian.org/debian/pool/y_1.0_arm64.deb' x_1.0_arm64.deb 10 SHA256:$sha"
        assertTrue(resolveAptInstall(listOf("x"), 0, mismatch) is AptResolution.Rejected)
    }

    @Test
    fun everythingAlreadyInstalledProducesNoPlan() {
        val result = resolveAptInstall(listOf("bash"), 0, "bash is already the newest version (5.2.37-2).\n")
        val reason = (result as AptResolution.Rejected).reason
        assertTrue(reason, "bash" in reason)
        assertTrue(resolveAptInstall(listOf("bash"), 0, "") is AptResolution.Rejected)
    }

    // --- tool visibility

    @Test
    fun toolsAreOfferedInProjectChatsAndPlainChatsButNeverWithoutAValidScope() {
        val plans = plans()
        assertEquals(emptyList<Tool>(), plans.tools(context(project = null)))
        assertEquals(emptyList<Tool>(), plans.tools(context(workspace = null)))
        assertEquals(emptyList<Tool>(), plans.tools(context(project = "bad project")))
        assertEquals(emptyList<Tool>(), plans.tools(chat("bad chat")))
        for (context in listOf(context(), chat())) {
            assertEquals(
                listOf("shell_package_plan", "shell_package_install", "shell_package_remove_plan", "shell_package_remove"),
                plans.tools(context).map { it.name },
            )
            assertEquals(
                listOf("shell_package_plan", "shell_package_install"),
                plans.tools(context, interactive = false).map { it.name },
            )
            assertTrue(plans.tools(context).all { it.workspaceNeed == WorkspaceNeed.ANY })
        }
        assertFalse(Files.exists(storage))
        assertFalse(Files.exists(env))
        assertFalse(Files.exists(chats))
    }

    @Test
    fun aPlainChatPlansAndInstallsInTheSharedEnvironmentWithItsPlanInItsOwnScratch() {
        installRootfs()
        val plans = plans()
        // Assessing and describing (what a declined card does) create no scratch.
        val planTool = tool(plans, "shell_package_plan", chat())
        assertEquals(RiskAssessment.EGRESS, planTool.assess(packagesArgs("jq")))
        planTool.describe(packagesArgs("jq"))
        assertFalse(Files.exists(chats))

        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        val digest = planned(plans, "jq", context = chat())
        assertEquals(setOf("plan.json"), names(chatPlans()))
        assertFalse(Files.exists(storage))
        // The same install card as in a project: nothing names the chat.
        val install = tool(plans, "shell_package_install", chat())
        assertEquals(RiskAssessment.PERSISTENT, install.assess(planArgs(digest)))
        assertEquals(
            setOf("plan", "packages", "dependencies", "source", "environment", "sizeBytes"),
            install.describe(planArgs(digest)).args.keys,
        )
        assertEquals(true, installPlan(plans, digest, chat()).succeeded)
        assertTrue("jq" in statusOf(sharedRoot))
        // The chat's tree holds only its plans so far: its workspace folder is made when a tool needs it.
        assertEquals(setOf("plans"), names(chats.resolve("chat-a")))

        // A project plans against the root the chat's install changed.
        installResult = ProcessResult.Exited(0, printUris("python3" to "3.13.5-1"))
        planned(plans, "python3")
        assertEquals(sharedRoot, calls.last().root)
    }

    // --- request validation, decline and egress

    @Test
    fun invalidRequestsAreDeniedAndNeverTouchStorage() {
        val plan = tool(plans(), "shell_package_plan")
        for (bad in listOf(
            packagesArgs(), packagesArgs("-oAPT::Foo=1"), packagesArgs("a"), packagesArgs("Python3"), packagesArgs("python3:amd64"),
            packagesArgs(*Array(9) { "pkg$it" }), packagesArgs("foo bar"), buildJsonObject { put("packages", "python3") },
            buildJsonObject { put("packages", JsonArray(listOf(JsonPrimitive(3)))) }, JsonObject(emptyMap()),
        )) assertEquals(bad.toString(), RiskAssessment.DENIED, plan.assess(bad))
        assertEquals(RiskAssessment.EGRESS, plan.assess(packagesArgs("python3", "jq", "python3")))
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(storage))
        assertFalse(Files.exists(env))
    }

    @Test
    fun declinedEgressCardCreatesNoStateAndRunsNothing() {
        installRootfs()
        val plan = tool(plans(), "shell_package_plan")
        val args = packagesArgs("python3", "jq")
        // A declined card means the runner only calls assess and describe.
        assertEquals(RiskAssessment.EGRESS, plan.assess(args))
        val card = plan.describe(args)
        assertEquals("package_plan", card.key)
        // 6.18 left the Debian card's fields as they were in 6.17.
        assertEquals(setOf("packages", "source", "environment"), card.args.keys)
        assertEquals("jq, python3", card.args.getValue("packages").content)
        // The environment is shared by every project, so the card names no project.
        assertFalse("project" in card.args)
        assertTrue(card.args.getValue("environment").content.contains(spec.sha256))
        assertEquals("http://deb.debian.org/debian, http://deb.debian.org/debian-security", card.args.getValue("source").content)
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(storage))
        assertFalse(Files.exists(env))
    }

    @Test
    fun missingEnvironmentRefusesWithSetupMessageAndContactsNothing() {
        val outcome = plan(plans())
        assertEquals(false, outcome.succeeded)
        // The one setup tool is shell_runtime_setup (9.12).
        assertTrue(outcome.output, "shell_runtime_setup" in outcome.output)
        assertFalse(outcome.output, "shell_glibc_setup" in outcome.output)
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(storage))
        assertFalse(Files.exists(env))
    }

    // --- planning

    @Test
    fun validPlanRunsUpdateThenPrintUrisAgainstTheBaseRootfsWithSharedAptState() {
        installRootfs()
        val baseStatus = Files.readAllBytes(base.resolve("var/lib/dpkg/status"))
        val outcome = plan(plans(), "python3", "tzdata")
        assertEquals(outcome.output, true, outcome.succeeded)
        assertEquals(listOf("/usr/bin/apt-get", "-q", "-o", EXTENDED_STATES, "update", "--error-on=any"), calls[0].argv)
        assertEquals(
            listOf(
                "/usr/bin/apt-get", "-q", "-o", EXTENDED_STATES, "-o", "Acquire::ForceHash=SHA256",
                "install", "-y", "--no-install-recommends", "--no-remove", "--print-uris", "python3", "tzdata",
            ), calls[1].argv,
        )
        assertEquals(listOf(base, base), calls.map { it.root })
        assertEquals(
            mapOf(
                env.resolve("apt/lists").toString() to "/var/lib/apt/lists",
                env.resolve("apt/cache").toString() to "/var/cache/apt",
            ),
            calls[0].binds,
        )
        assertTrue(Files.isDirectory(env.resolve("apt/lists/partial")))
        // The plan is the workspace's own; the apt state belongs to the shared environment.
        assertEquals(setOf("plan.json"), names(workspaceA))
        assertEquals(setOf("apt"), names(env))
        assertTrue(outcome.output, "libpython3.13-stdlib 3.13.5-2" in outcome.output && "python3 3.13.5-1" in outcome.output)
        assertTrue(outcome.output, "Nothing was downloaded or installed" in outcome.output && "shell_package_install" in outcome.output)
        // The rootfs itself is never written by planning.
        assertEquals(listOf(spec.version), Files.list(rootfsDirectory).use { it.map { p -> p.fileName.toString() }.toList() })
        assertArrayEquals(baseStatus, Files.readAllBytes(base.resolve("var/lib/dpkg/status")))
    }

    @Test
    fun planBindsTheDpkgStateOfItsTarget() {
        installRootfs()
        val plans = plans()
        plan(plans)
        val stored = PackagePlan.fromJson(Files.readAllBytes(workspaceA.resolve("plan.json")).decodeToString())
        // Since 6.18 the state is one digest over dpkg's status and the global pip and npm records (none here).
        assertEquals(environmentStateOf(base), stored.stateSha256)
        assertEquals(Ecosystem.DEB, stored.ecosystem)
        val status = base.resolve("var/lib/dpkg/status")
        Files.write(status, Files.readAllBytes(status) + "\n".encodeToByteArray())
        assertNotEquals(environmentStateOf(base), stored.stateSha256)
    }

    @Test
    fun failedPlansStoreNothingAndClearThePreviousPlan() {
        installRootfs()
        val plans = plans()
        assertEquals(true, plan(plans).succeeded)
        val plan = workspaceA.resolve("plan.json")
        assertTrue(Files.exists(plan))

        installResult = ProcessResult.Exited(100, "E: Unable to locate package nope\n")
        val missing = plan(plans, "nope")
        assertEquals(false, missing.succeeded)
        assertTrue(missing.output, "No plan was saved" in missing.output)
        assertFalse(Files.exists(plan))

        updateResult = ProcessResult.Exited(100, "E: Failed to fetch http://deb.debian.org/...\n")
        assertEquals(false, plan(plans).succeeded)
        assertFalse(Files.exists(plan))
        updateResult = ProcessResult.Deadline
        assertEquals(false, plan(plans).succeeded)
        assertFalse(Files.exists(plan))
    }

    @Test
    fun nonArm64ResolutionStoresNoPlan() {
        installRootfs()
        installResult = ProcessResult.Exited(0, printUris("foo" to "1.0", arch = "amd64"))
        val outcome = plan(plans(), "foo")
        assertEquals(false, outcome.succeeded)
        assertFalse(Files.exists(workspaceA.resolve("plan.json")))
    }

    @Test
    fun planClearsArchivesLeftByEarlierAttempts() {
        installRootfs()
        val archives = env.resolve("apt/cache/archives")
        Files.createDirectories(archives.resolve("partial"))
        Files.write(archives.resolve("stale_1_arm64.deb"), byteArrayOf(1))
        plan(plans())
        assertEquals(setOf("partial"), names(archives))
    }

    @Test
    fun aDamagedSharedRootRefusesWithoutContactingAnything() {
        installRootfs()
        Files.createDirectories(sharedRoot.resolve("var/lib/dpkg"))
        val outcome = plan(plans())
        assertEquals(false, outcome.succeeded)
        assertEquals(PackagePlans.ENVIRONMENT_DAMAGED, outcome.output)
        assertTrue(calls.isEmpty())
    }

    // --- installation

    private fun planned(plans: PackagePlans, vararg names: String, context: ToolContext = context()): String {
        val outcome = plan(plans, *names, context = context)
        assertEquals(outcome.output, true, outcome.succeeded)
        return outcome.target!!
    }

    @Test
    fun aShellRootMadeFromTheBaseKeepsAPlanMadeBeforeItValidAndTheInstallCopiesIt() {
        installRootfs()
        // PRoot's link2symlink leaves absolute links to the host path of the rootfs they were made in.
        Files.createDirectories(base.resolve("bin"))
        Files.createSymbolicLink(base.resolve("sh-link"), base.resolve("bin"))
        val baseStatus = Files.readAllBytes(base.resolve("var/lib/dpkg/status"))
        val plans = plans()
        val digest = planned(plans, "python3")

        val ready = run { plans.withShellRoot { it } } as ShellRoot.Ready
        assertEquals(sharedRoot.toRealPath(), ready.root)
        assertEquals("${spec.version} ${spec.sha256}\n", Files.readString(sharedRoot.resolve(PackagePlans.ROOT_MARKER)))
        assertEquals(listOf("bash", "libc6"), Files.readAllLines(sharedRoot.resolve(PackagePlans.ROOT_BASE)))
        assertArrayEquals(baseStatus, Files.readAllBytes(sharedRoot.resolve("var/lib/dpkg/status")))
        assertEquals(sharedRoot.toRealPath().resolve("bin"), Files.readSymbolicLink(sharedRoot.resolve("sh-link")))
        // The base rootfs is untouched, and nothing else is left in the environment folder.
        assertArrayEquals(baseStatus, Files.readAllBytes(base.resolve("var/lib/dpkg/status")))
        assertEquals(base.resolve("bin"), Files.readSymbolicLink(base.resolve("sh-link")))
        assertEquals(setOf("root", "apt"), names(env))
        // The same root again, not a second copy.
        assertEquals(ready.root, (run { plans.withShellRoot { it } } as ShellRoot.Ready).root)

        // The plan was made against the base; the environment made from it has the same version, digest and package state.
        val installed = installPlan(plans, digest)
        assertEquals(installed.output, true, installed.succeeded)
        assertEquals("3.13.5-1", statusOf(sharedRoot).getValue("python3"))
        assertEquals(listOf("bash", "libc6"), Files.readAllLines(sharedRoot.resolve(PackagePlans.ROOT_BASE)))
    }

    @Test
    fun aShellRootWithoutABaseRootfsNeedsSetupAndADamagedRootIsNeverReplaced() {
        val plans = plans()
        assertEquals(ShellRoot.SetupRequired, run { plans.withShellRoot { it } })
        assertFalse(Files.exists(env))

        installRootfs()
        Files.createDirectories(sharedRoot.resolve("usr"))
        assertEquals(ShellRoot.Damaged, run { plans.withShellRoot { it } })
        assertTrue(Files.isDirectory(sharedRoot.resolve("usr")))
        assertEquals(setOf("root"), names(env))
    }

    @Test
    fun aFailedShellRootCreationLeavesNoStageAndReleasesTheLock() {
        installRootfs()
        Files.delete(base.resolve("var/lib/dpkg/status"))
        val plans = plans()
        try {
            run { plans.withShellRoot { error("must not run") } }
            fail("A base without dpkg status was accepted")
        } catch (_: java.io.IOException) {
        }
        assertEquals(emptySet<String>(), names(env))
        // The lock is free again.
        assertEquals(null, run { plans.withInstalledRoot { it } })
    }

    @Test
    fun installCardShowsVersionsSourceEnvironmentAndDependenciesButNoProject() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        val install = tool(plans, "shell_package_install")
        val args = planArgs(digest)
        assertEquals(RiskAssessment.PERSISTENT, install.assess(args))
        val card = install.describe(args)
        assertEquals("package_install", card.key)
        assertEquals(digest, card.args.getValue("plan").content)
        assertEquals("python3 3.13.5-1", card.args.getValue("packages").content)
        assertEquals("libpython3.13-stdlib 3.13.5-2\ntzdata 2025b-4+deb13u1", card.args.getValue("dependencies").content)
        assertEquals("http://deb.debian.org/debian", card.args.getValue("source").content)
        assertEquals("${spec.version} (sha256 ${spec.sha256})", card.args.getValue("environment").content)
        assertFalse("project" in card.args)
        val total = listOf("python3" to "3.13.5-1", "libpython3.13-stdlib" to "3.13.5-2", "tzdata" to "2025b-4+deb13u1").sumOf { content(it.first, it.second).size }
        assertEquals(total.toString(), card.args.getValue("sizeBytes").content)
    }

    @Test
    fun declinedCardDownloadsAndChangesNothing() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        val before = calls.size
        // A declined card means the runner only calls assess and describe.
        val install = tool(plans, "shell_package_install")
        assertEquals(RiskAssessment.PERSISTENT, install.assess(planArgs(digest)))
        install.describe(planArgs(digest))
        assertEquals(before, calls.size)
        assertEquals(setOf("plan.json"), names(workspaceA))
        assertEquals(setOf("apt"), names(env))
    }

    @Test
    fun installSwapsTheVerifiedStagingCopyIntoTheSharedRootAndAnotherProjectPlansAgainstIt() {
        installRootfs()
        val baseStatus = Files.readAllBytes(base.resolve("var/lib/dpkg/status"))
        val plans = plans()
        val digest = planned(plans, "python3")
        val outcome = installPlan(plans, digest)
        assertEquals(outcome.output, true, outcome.succeeded)
        assertEquals(digest, outcome.target)
        assertTrue(outcome.output, "python3 3.13.5-1" in outcome.output && "libpython3.13-stdlib 3.13.5-2" in outcome.output)
        assertTrue(outcome.output, "shared package environment" in outcome.output && "project-a" !in outcome.output)

        assertEquals(
            mapOf(
                "bash" to "5.2.37-2", "libc6" to "2.41-12", "python3" to "3.13.5-1",
                "libpython3.13-stdlib" to "3.13.5-2", "tzdata" to "2025b-4+deb13u1",
            ),
            statusOf(sharedRoot),
        )
        assertTrue(Files.exists(sharedRoot.resolve("usr/share/doc/python3")))
        assertEquals("${spec.version} ${spec.sha256}\n", Files.readAllBytes(sharedRoot.resolve(".lumynoid-package-root")).decodeToString())
        // No staging, backup, apt lists or archives remain; the workspace keeps only its plan, and no root is ever made there.
        assertEquals(setOf("root"), names(env))
        assertEquals(setOf("plan.json"), names(workspaceA))

        val pins = listOf("libpython3.13-stdlib=3.13.5-2", "python3=3.13.5-1", "tzdata=2025b-4+deb13u1")
        val download = aptCalls("--download-only").single()
        assertEquals(
            listOf("/usr/bin/apt-get", "-q", "install", "--download-only", "-y", "--no-install-recommends", "--no-remove") + pins, download.argv,
        )
        val installCall = aptCalls("--no-download").single()
        assertEquals(
            listOf("/usr/bin/apt-get", "-q", "install", "--no-download", "-y", "--no-install-recommends", "--no-remove") + pins, installCall.argv,
        )
        // Both ran in one staging directory beside the shared `root`, never in the base rootfs, and metadata was reused from planning.
        assertEquals(download.root, installCall.root)
        assertEquals(env, download.root!!.parent)
        assertTrue(download.root!!.fileName.toString().startsWith(".stage-"))
        assertTrue(aptCalls("update").size == 1)

        // The base rootfs is untouched, and another project now plans against the shared root, not the base.
        assertArrayEquals(baseStatus, Files.readAllBytes(base.resolve("var/lib/dpkg/status")))
        assertFalse(Files.exists(base.resolve("usr/share/doc/python3")))
        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        val other = planned(plans, "jq", context = contextB())
        assertEquals(sharedRoot, calls.last().root)
        val stored = PackagePlan.fromJson(Files.readAllBytes(workspaceB.resolve("plan.json")).decodeToString())
        assertEquals(environmentStateOf(sharedRoot), stored.stateSha256)
        assertEquals(setOf("plan.json"), names(workspaceB))

        // B's install keeps A's packages: one environment, one copy of the base rootfs.
        assertEquals(true, installPlan(plans, other, contextB()).succeeded)
        assertEquals(setOf("bash", "libc6", "python3", "libpython3.13-stdlib", "tzdata", "jq"), statusOf(sharedRoot).keys)
        assertEquals(setOf("workspace-a", "workspace-b"), names(storage))
        assertEquals(setOf("plan.json"), names(workspaceA))
        assertEquals(setOf("plan.json"), names(workspaceB))
    }

    @Test
    fun aPendingPlanIsUnchangedWhenAnotherProjectPlans() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        val install = tool(plans, "shell_package_install")
        val file = workspaceA.resolve("plan.json")
        val bytes = Files.readAllBytes(file)
        val card = install.describe(planArgs(digest))

        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        val other = planned(plans, "jq", context = contextB())
        assertNotEquals(digest, other)

        assertArrayEquals(bytes, Files.readAllBytes(file))
        assertEquals(card, install.describe(planArgs(digest)))
        assertEquals(RiskAssessment.PERSISTENT, install.assess(planArgs(digest)))
        // Both plans are pending at once, each in its own workspace.
        assertEquals(RiskAssessment.PERSISTENT, tool(plans, "shell_package_install", contextB()).assess(planArgs(other)))
        assertEquals(true, installPlan(plans, digest).succeeded)
    }

    // --- apt lists ownership (9.12)

    private val listsOwner: Path get() = env.resolve("apt/lists-owner")

    /** The calls of the install run in its staging copy, in order. */
    private fun stageCalls() = calls.filter { it.root?.fileName?.toString()?.startsWith(".stage-") == true }

    @Test
    fun aSuccessfulPlanOwnsTheAptListsAndAFailedOneLeavesThemUnowned() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        assertEquals("$digest\n", Files.readAllBytes(listsOwner).decodeToString())
        assertEquals(setOf("cache", "lists", "lists-owner"), names(env.resolve("apt")))

        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        val other = planned(plans, "jq", context = contextB())
        assertEquals("$other\n", Files.readAllBytes(listsOwner).decodeToString())

        installResult = ProcessResult.Exited(100, "E: Unable to locate package nope\n")
        assertEquals(false, plan(plans, "nope").succeeded)
        assertFalse(Files.exists(listsOwner))
    }

    @Test
    fun anInstallReusesTheListsItsOwnPlanFetched() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        assertEquals(true, installPlan(plans, digest).succeeded)
        assertEquals(1, aptCalls("update").size)
        assertTrue(stageCalls().none { "update" in it.argv })
        // The owner goes with the lists after the attempt.
        assertEquals(setOf("root"), names(env))
    }

    @Test
    fun anInstallFetchesFreshListsWhenAnotherProjectPlannedSince() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        planned(plans, "jq", context = contextB())
        val lists = env.resolve("apt/lists")
        val foreign = lists.resolve("only-in-b")
        Files.write(foreign, byteArrayOf(2))

        var seenAtDownload: Set<String>? = null
        downloadHandler = { archives, pins ->
            seenAtDownload = names(lists)
            downloadAll(archives, pins)
        }
        val outcome = installPlan(plans, digest)
        assertEquals(outcome.output, true, outcome.succeeded)
        val steps = stageCalls().map { call -> listOf("update", "--download-only", "--no-download").first { it in call.argv } }
        assertEquals(listOf("update", "--download-only", "--no-download"), steps)
        // B's lists were deleted before the update, so the download saw only the lists A's install fetched.
        assertFalse(seenAtDownload.toString(), "only-in-b" in seenAtDownload!!)
        assertEquals(setOf("root"), names(env))
    }

    @Test
    fun aFailedFreshListsFetchFailsTheInstallAsBeforeAndChangesNothing() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        planned(plans, "jq", context = contextB())

        updateResult = ProcessResult.Exited(100, "E: Failed to fetch http://deb.debian.org/...\n")
        val outcome = installPlan(plans, digest)
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "Fetching package metadata failed" in outcome.output)
        assertTrue(outcome.output, "The installed packages are unchanged." in outcome.output)
        assertTrue(aptCalls("--download-only").isEmpty())
        assertEquals(emptySet<String>(), names(env))
        assertFalse(Files.exists(sharedRoot))
    }

    @Test
    fun listsWithoutAnOwnerAreFetchedAgainBeforeDownloading() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        Files.delete(listsOwner)
        assertTrue(Files.list(env.resolve("apt/lists")).use { it.count() } > 1)

        val outcome = installPlan(plans, digest)
        assertEquals(outcome.output, true, outcome.succeeded)
        assertEquals(listOf("update", "--download-only", "--no-download"),
            stageCalls().map { call -> listOf("update", "--download-only", "--no-download").first { it in call.argv } })
    }

    @Test
    fun aPlanMadeBeforeAnotherProjectsInstallIsRefusedAsStaleAndChangesNothing() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        val install = tool(plans, "shell_package_install")
        val cardBefore = install.describe(planArgs(digest))

        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        assertEquals(true, installPlan(plans, planned(plans, "jq", context = contextB()), contextB()).succeeded)
        val status = Files.readAllBytes(sharedRoot.resolve("var/lib/dpkg/status"))
        val before = calls.size

        // A's waiting card is not voided by B's install, so the approval resumes and the install explains it is stale.
        assertEquals(RiskAssessment.PERSISTENT, install.assess(planArgs(digest)))
        assertEquals(cardBefore, install.describe(planArgs(digest)))
        val outcome = installPlan(plans, digest)
        assertEquals(false, outcome.succeeded)
        assertEquals(PackagePlans.STALE_PLAN, outcome.output)
        assertTrue(outcome.output, "no longer matches the installed packages" in outcome.output && "new plan" in outcome.output)
        assertEquals(before, calls.size)
        assertArrayEquals(status, Files.readAllBytes(sharedRoot.resolve("var/lib/dpkg/status")))
        assertEquals(setOf("root"), names(env))

        // A new plan from A is made against the shared root and installs on top of B's package.
        installResult = ProcessResult.Exited(0, printUris("python3" to "3.13.5-1"))
        assertEquals(true, installPlan(plans, planned(plans, "python3")).succeeded)
        assertEquals(setOf("bash", "libc6", "jq", "python3"), statusOf(sharedRoot).keys)
    }

    @Test
    fun aConsumedPlanCannotBeInstalledAgain() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        assertEquals(true, installPlan(plans, digest).succeeded)
        val before = calls.size
        // The card depends only on the stored plan; the install itself finds the plan stale and changes nothing.
        val again = installPlan(plans, digest)
        assertEquals(false, again.succeeded)
        assertEquals(PackagePlans.STALE_PLAN, again.output)
        assertEquals(before, calls.size)
    }

    @Test
    fun aReadOnlyRootMarkerDoesNotBlockTheNextInstall() {
        installRootfs()
        val plans = plans()
        assertEquals(true, installPlan(plans, planned(plans, "python3")).succeeded)
        val marker = sharedRoot.resolve(".lumynoid-package-root")
        Files.setPosixFilePermissions(marker, PosixFilePermissions.fromString("r--------"))

        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6", "libjq1" to "1.7.1-6"))
        val outcome = installPlan(plans, planned(plans, "jq"))
        assertEquals(outcome.output, true, outcome.succeeded)
    }

    @Test
    fun secondInstallPlansAgainstRootAndKeepsEarlierPackages() {
        installRootfs()
        val plans = plans()
        val first = planned(plans, "python3")
        assertEquals(true, installPlan(plans, first).succeeded)
        val root = sharedRoot

        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6", "libjq1" to "1.7.1-6"))
        val second = planned(plans, "jq")
        assertNotEquals(first, second)
        val planCalls = aptCalls("--print-uris")
        assertEquals(root, planCalls.last().root)
        assertEquals(root, aptCalls("update").last().root)
        val stored = PackagePlan.fromJson(Files.readAllBytes(workspaceA.resolve("plan.json")).decodeToString())
        assertEquals(environmentStateOf(root), stored.stateSha256)
        assertEquals(spec.sha256, stored.environmentSha256)

        val outcome = installPlan(plans, second)
        assertEquals(outcome.output, true, outcome.succeeded)
        assertEquals(
            setOf("bash", "libc6", "python3", "libpython3.13-stdlib", "tzdata", "jq", "libjq1"), statusOf(root).keys,
        )
        // The swap frees the previous root at once.
        assertEquals(setOf("root"), names(env))
        assertEquals(setOf("plan.json"), names(workspaceA))
        // The staging copy was made from `root`, so the earlier install's files came along.
        assertTrue(Files.exists(root.resolve("usr/share/doc/python3")) && Files.exists(root.resolve("usr/share/doc/jq")))
    }

    @Test
    fun anUpgradeOfAnInstalledPackageIsPartOfTheExpectedResult() {
        installRootfs()
        val plans = plans()
        installResult = ProcessResult.Exited(0, printUris("libc6" to "2.41-13", "python3" to "3.13.5-1"))
        val outcome = installPlan(plans, planned(plans, "python3"))
        assertEquals(outcome.output, true, outcome.succeeded)
        assertEquals("2.41-13", statusOf(sharedRoot).getValue("libc6"))
    }

    @Test
    fun downloadFailureKeepsRootAndTheSamePlanCanBeRetried() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        downloadHandler = { _, _ -> ProcessResult.Exited(100, "E: Failed to fetch http://deb.debian.org/debian/pool/x.deb  Connection failed\n") }
        val failed = installPlan(plans, digest)
        assertEquals(false, failed.succeeded)
        assertTrue(failed.output, "Downloading" in failed.output && "Connection failed" in failed.output)
        assertTrue(aptCalls("--no-download").isEmpty())
        assertTrue(failed.output, "The installed packages are unchanged." in failed.output)
        assertEquals(setOf("plan.json"), names(workspaceA))
        assertEquals(emptySet<String>(), names(env))
        assertEquals(RiskAssessment.PERSISTENT, tool(plans, "shell_package_install").assess(planArgs(digest)))

        downloadHandler = { archives, pins -> downloadAll(archives, pins) }
        val retried = installPlan(plans, digest)
        assertEquals(retried.output, true, retried.succeeded)
        // The failed attempt removed the apt lists, so the retry fetched signed metadata again.
        assertEquals(2, aptCalls("update").size)
        assertEquals(setOf("plan.json"), names(workspaceA))
        assertEquals(setOf("root"), names(env))
    }

    @Test
    fun aDownloadThatDiffersFromThePlanIsNeverInstalled() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        val tamperers: List<Pair<String, Handler>> = listOf(
            "SHA-256" to handler { archives, pins ->
                downloadAll(archives, pins)
                val file = archives.resolve("python3_3.13.5-1_arm64.deb")
                Files.write(file, content("python3", "3.13.5-X"))
                ProcessResult.Exited(0, "")
            },
            "size" to handler { archives, pins ->
                downloadAll(archives, pins)
                Files.write(archives.resolve("tzdata_2025b-4+deb13u1_arm64.deb"), byteArrayOf(1, 2, 3))
                ProcessResult.Exited(0, "")
            },
            "not in the plan" to handler { archives, pins ->
                downloadAll(archives, pins)
                Files.write(archives.resolve("extra_1_arm64.deb"), byteArrayOf(1))
                ProcessResult.Exited(0, "")
            },
            "was not downloaded" to handler { archives, pins ->
                downloadAll(archives, pins)
                Files.delete(archives.resolve("tzdata_2025b-4+deb13u1_arm64.deb"))
                ProcessResult.Exited(0, "")
            },
            "incomplete download" to handler { archives, pins ->
                downloadAll(archives, pins)
                Files.write(archives.resolve("partial/python3.part"), byteArrayOf(1))
                ProcessResult.Exited(0, "")
            },
        )
        for ((reason, tamper) in tamperers) {
            downloadHandler = tamper
            val outcome = installPlan(plans, digest)
            assertEquals(reason, false, outcome.succeeded)
            assertTrue("$reason: ${outcome.output}", reason in outcome.output)
            assertTrue(aptCalls("--no-download").isEmpty())
            assertEquals(reason, setOf("plan.json"), names(workspaceA))
            assertEquals(reason, emptySet<String>(), names(env))
        }
    }

    @Test
    fun aDpkgResultThatDiffersFromThePlanLeavesRootUntouched() {
        installRootfs()
        val plans = plans()
        assertEquals(true, installPlan(plans, planned(plans, "python3")).succeeded)
        val root = sharedRoot
        val rootStatus = Files.readAllBytes(root.resolve("var/lib/dpkg/status"))

        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        // The plan comes from another project: a failed install leaves the shared root as every project had it.
        val digest = planned(plans, "jq", context = contextB())
        val variants: List<Pair<String, Handler>> = listOf(
            "not in the plan" to handler { r, pins -> installAll(r, pins); writeStatus(r, statusOf(r) + ("evil" to "1")); ProcessResult.Exited(0, "") },
            "instead of" to handler { r, pins -> installAll(r, pins); writeStatus(r, statusOf(r) + ("jq" to "9.9")); ProcessResult.Exited(0, "") },
            "missing" to handler { r, pins -> installAll(r, pins); writeStatus(r, statusOf(r) - "bash"); ProcessResult.Exited(0, "") },
            "state" to handler { r, pins ->
                installAll(r, pins)
                val text = Files.readAllBytes(r.resolve("var/lib/dpkg/status")).decodeToString().replace("Status: install ok installed", "Status: install ok unpacked")
                Files.write(r.resolve("var/lib/dpkg/status"), text.encodeToByteArray())
                ProcessResult.Exited(0, "")
            },
            "exit 100" to handler { _, _ -> ProcessResult.Exited(100, "E: Sub-process /usr/bin/dpkg returned an error code (1)\n") },
            "deadline" to handler { _, _ -> ProcessResult.Deadline },
        )
        for ((reason, variant) in variants) {
            installHandler = variant
            val outcome = installPlan(plans, digest, contextB())
            assertEquals(reason, false, outcome.succeeded)
            assertTrue("$reason: ${outcome.output}", reason in outcome.output || "differs" in outcome.output)
            assertEquals(reason, setOf("root"), names(env))
            assertArrayEquals(reason, rootStatus, Files.readAllBytes(root.resolve("var/lib/dpkg/status")))
            assertFalse(reason, Files.exists(root.resolve("usr/share/doc/jq")))
        }
    }

    @Test
    fun fakedHardLinksKeepPointingIntoTheRootThroughStagingRenameAndCopy() {
        installRootfs()
        val plans = plans()
        val root = sharedRoot
        // What PRoot's link2symlink leaves after dpkg: a symlink to the absolute host path of the rootfs it ran in.
        installHandler = handler { r, pins ->
            installAll(r, pins)
            Files.createSymbolicLink(r.resolve("usr/share/doc/link"), r.resolve("usr/share/doc/python3"))
            ProcessResult.Exited(0, "")
        }
        assertEquals(true, installPlan(plans, planned(plans, "python3")).succeeded)
        val link = root.resolve("usr/share/doc/link")
        assertEquals(root.resolve("usr/share/doc/python3"), Files.readSymbolicLink(link))
        assertTrue(Files.exists(link))

        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        installHandler = handler { r, pins ->
            // The staging copy of `root` is self-contained while the guest runs on it.
            assertEquals(r.resolve("usr/share/doc/python3"), Files.readSymbolicLink(r.resolve("usr/share/doc/link")))
            installAll(r, pins)
        }
        assertEquals(true, installPlan(plans, planned(plans, "jq")).succeeded)
        assertEquals(root.resolve("usr/share/doc/python3"), Files.readSymbolicLink(link))
        assertTrue(Files.exists(link))
        // The swap frees the previous root at once.
        assertEquals(setOf("root"), names(env))
    }

    @Test
    fun stopDuringDpkgDiscardsStagingKeepsRootAndReleasesTheLock() {
        installRootfs()
        val plans = plans()
        assertEquals(true, installPlan(plans, planned(plans, "python3")).succeeded)
        val root = sharedRoot
        val rootStatus = Files.readAllBytes(root.resolve("var/lib/dpkg/status"))

        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        val digest = planned(plans, "jq")
        val started = CompletableDeferred<Path>()
        installHandler = { r, _ ->
            started.complete(r)
            awaitCancellation()
        }
        runBlocking {
            val job = launch(Dispatchers.Default) { tool(plans, "shell_package_install").execute(planArgs(digest), context()) }
            val stage = started.await()
            assertTrue(Files.isDirectory(stage))
            job.cancelAndJoin()
            assertFalse(Files.exists(stage))
        }
        assertEquals(setOf("root"), names(env))
        assertArrayEquals(rootStatus, Files.readAllBytes(root.resolve("var/lib/dpkg/status")))

        installHandler = { r, pins -> installAll(r, pins) }
        assertEquals(true, installPlan(plans, digest).succeeded)
        assertTrue(statusOf(root).containsKey("jq"))
    }

    @Test
    fun stopDuringDownloadLeavesNoStagingAndNoRoot() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        val started = CompletableDeferred<Unit>()
        downloadHandler = { _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        runBlocking {
            val job = launch(Dispatchers.Default) { tool(plans, "shell_package_install").execute(planArgs(digest), context()) }
            started.await()
            job.cancelAndJoin()
        }
        assertEquals(setOf("plan.json"), names(workspaceA))
        assertEquals(emptySet<String>(), names(env))
    }

    @Test
    fun aStalePlanTakesNoAction() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        val install = tool(plans, "shell_package_install")
        val cardBefore = install.describe(planArgs(digest))
        val before = calls.size

        writeStatus(base, mapOf("bash" to "5.2.37-2", "libc6" to "2.41-12", "curl" to "8.14.1-2"))
        assertEquals(RiskAssessment.PERSISTENT, install.assess(planArgs(digest)))
        assertEquals(cardBefore, install.describe(planArgs(digest)))
        val outcome = installPlan(plans, digest)
        assertEquals(false, outcome.succeeded)
        assertEquals(PackagePlans.STALE_PLAN, outcome.output)
        assertEquals(before, calls.size)
        assertEquals(setOf("plan.json"), names(workspaceA))
        assertEquals(setOf("apt"), names(env))
    }

    @Test
    fun aChangedEnvironmentMakesThePlanStaleAtInstall() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans)
        val install = tool(plans, "shell_package_install")
        val cardBefore = install.describe(planArgs(digest))
        assertEquals(RiskAssessment.PERSISTENT, install.assess(planArgs(digest)))

        Files.write(base.resolve(".lumynoid-rootfs-sha256"), "b".repeat(64).encodeToByteArray())
        // The card shows the environment the plan was made against; the install compares it with the live one.
        assertEquals(cardBefore, install.describe(planArgs(digest)))
        val outcome = installPlan(plans, digest)
        assertEquals(false, outcome.succeeded)
        assertEquals(PackagePlans.STALE_PLAN, outcome.output)
        assertTrue(aptCalls("--download-only").isEmpty())
    }

    @Test
    fun planCannotBeInstalledFromAnotherProjectOrWorkspace() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans)
        for (other in listOf(context(project = "project-b"), context(workspace = "workspace-b"), chat())) {
            val install = tool(plans, "shell_package_install", other)
            assertEquals(RiskAssessment.DENIED, install.assess(planArgs(digest)))
            assertEquals(false, installPlan(plans, digest, other).succeeded)
        }
        assertFalse(Files.exists(storage.resolve("workspace-b")))
        assertTrue(aptCalls("--download-only").isEmpty())
    }

    @Test
    fun aPlanIsBoundToItsScopeEvenWhenItsFileIsCopiedIntoAnotherScope() {
        installRootfs()
        val plans = plans()
        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        val digest = planned(plans, "jq", context = chat("chat-a"))
        val text = Files.readAllBytes(chatPlans("chat-a").resolve("plan.json"))
        // Chat B, a project, and an adopted project whose workspace ID is chat A's conversation ID.
        val adopted = context(project = "project-x", workspace = "chat-a")
        val targets = listOf(chat("chat-b") to chatPlans("chat-b"), context() to workspaceA, adopted to storage.resolve("chat-a"))
        for ((other, directory) in targets) {
            Files.createDirectories(directory)
            Files.write(directory.resolve("plan.json"), text)
            val install = tool(plans, "shell_package_install", other)
            assertEquals(RiskAssessment.DENIED, install.assess(planArgs(digest)))
            val outcome = installPlan(plans, digest, other)
            assertEquals(false, outcome.succeeded)
            assertEquals(PackagePlans.STALE_PLAN, outcome.output)
        }
        // And a project's plan copied into a chat's plan folder.
        installResult = ProcessResult.Exited(0, printUris("python3" to "3.13.5-1"))
        val projectDigest = planned(plans, "python3")
        Files.write(chatPlans("chat-b").resolve("plan.json"), Files.readAllBytes(workspaceA.resolve("plan.json")))
        assertEquals(RiskAssessment.DENIED, tool(plans, "shell_package_install", chat("chat-b")).assess(planArgs(projectDigest)))
        assertTrue(aptCalls("--download-only").isEmpty())
        assertFalse(Files.exists(sharedRoot))
        // Each scope still installs its own plan.
        assertEquals(RiskAssessment.PERSISTENT, tool(plans, "shell_package_install", chat("chat-a")).assess(planArgs(digest)))
    }

    @Test
    fun aFormatTwoPlanFromBeforeTheUpdateIsRefusedWithoutACrashAndNothingChanges() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans)
        val file = workspaceA.resolve("plan.json")
        // What a version before 6.17 wrote: format 2 with the project and workspace IDs at the top level.
        val stored = Json.parseToJsonElement(Files.readAllBytes(file).decodeToString()).jsonObject
        val scope = stored.getValue("scope").jsonObject
        val old = JsonObject(
            stored.filterKeys { it != "scope" } + mapOf(
                "format" to JsonPrimitive(2),
                "workspaceId" to scope.getValue("workspaceId"),
                "projectId" to scope.getValue("projectId"),
            ),
        )
        Files.write(file, old.toString().encodeToByteArray())
        val install = tool(plans, "shell_package_install")
        assertEquals(RiskAssessment.DENIED, install.assess(planArgs(digest)))
        assertEquals("package_install", install.describe(planArgs(digest)).key)
        val outcome = installPlan(plans, digest)
        assertEquals(false, outcome.succeeded)
        assertEquals(PackagePlans.STALE_PLAN, outcome.output)
        assertTrue("Request a new plan" in outcome.output)
        assertTrue(aptCalls("--download-only").isEmpty())
        assertFalse(Files.exists(sharedRoot))
    }

    @Test
    fun tamperedOrMalformedStoredPlansAreDenied() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans)
        val install = tool(plans, "shell_package_install")
        val file = workspaceA.resolve("plan.json")
        val original = Files.readAllBytes(file).decodeToString()

        Files.write(file, original.replace("3.13.5-1", "3.13.5-6").encodeToByteArray())
        assertEquals(RiskAssessment.DENIED, install.assess(planArgs(digest)))
        Files.write(file, "{".encodeToByteArray())
        assertEquals(RiskAssessment.DENIED, install.assess(planArgs(digest)))
        assertEquals("package_install", install.describe(planArgs(digest)).key)
        // A format-3 plan from 6.17 is refused: plan again.
        Files.write(file, original.replace("\"format\":4", "\"format\":3").encodeToByteArray())
        assertEquals(RiskAssessment.DENIED, install.assess(planArgs(digest)))
        Files.delete(file)
        assertEquals(RiskAssessment.DENIED, install.assess(planArgs(digest)))
        Files.write(file, original.encodeToByteArray())
        assertEquals(RiskAssessment.PERSISTENT, install.assess(planArgs(digest)))
        for (bad in listOf(planArgs("zz"), planArgs(digest.uppercase()), JsonObject(emptyMap()), packagesArgs("jq"))) {
            assertEquals(bad.toString(), RiskAssessment.DENIED, install.assess(bad))
        }
    }

    // --- root and root.old recovery

    private fun installedEnvironment(plans: PackagePlans): Path {
        assertEquals(true, installPlan(plans, planned(plans, "python3")).succeeded)
        return sharedRoot
    }

    @Test
    fun anInterruptedSwapIsSeenReadOnlyAndRepairedUnderTheLock() {
        installRootfs()
        val plans = plans()
        val root = installedEnvironment(plans)
        val old = Files.move(root, env.resolve("root.old"))
        val leftover = Files.createDirectories(env.resolve(".stage-leftover/usr"))
        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))

        // Cards read the interrupted state without changing it.
        plans.tools(context()).single { it.name == "shell_package_plan" }.describe(packagesArgs("jq"))
        assertTrue(Files.exists(old) && !Files.exists(root) && Files.exists(leftover))

        // Planning from another project repairs the shared environment the same way.
        planned(plans, "jq", context = contextB())
        assertTrue(Files.isDirectory(root))
        assertEquals(setOf("root", "apt"), names(env))
        assertEquals(root, aptCalls("--print-uris").last().root)
        assertTrue(statusOf(root).containsKey("python3"))
    }

    @Test
    fun aFinishedSwapsLeftoverBackupIsRemoved() {
        installRootfs()
        val plans = plans()
        val root = installedEnvironment(plans)
        Files.createDirectories(env.resolve("root.old/usr"))
        assertEquals(root, run { plans.installedRoot() })
        assertFalse(Files.exists(env.resolve("root.old")))
        assertTrue(statusOf(root).containsKey("python3"))
    }

    @Test
    fun installedRootIsNullWithoutAnInstall() {
        installRootfs()
        val plans = plans()
        assertNull(run { plans.installedRoot() })
        assertFalse(Files.exists(env))
        planned(plans)
        assertNull(run { plans.installedRoot() })
    }

    @Test
    fun theSharedRootKeepsItsEnvironmentMarkerAcrossABaseUpdate() {
        installRootfs()
        val plans = plans()
        val root = installedEnvironment(plans)
        val marker = "${spec.version} ${spec.sha256}\n"
        // A newer base environment is not installed (or differs): the shared root still plans and installs on its own.
        Files.write(base.resolve(".lumynoid-rootfs-sha256"), "c".repeat(64).encodeToByteArray())
        assertEquals(root, run { plans.installedRoot() })
        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6"))
        val digest = planned(plans, "jq", context = contextB())
        val card = tool(plans, "shell_package_install", contextB()).describe(planArgs(digest))
        assertEquals("${spec.version} (sha256 ${spec.sha256})", card.args.getValue("environment").content)
        assertEquals(true, installPlan(plans, digest, contextB()).succeeded)
        assertTrue(statusOf(root).containsKey("jq"))
        assertEquals(marker, Files.readAllBytes(root.resolve(".lumynoid-package-root")).decodeToString())
    }

    // --- removal

    private val baseStanzas = listOf(
        stanza("bash", "5.2.37-2", essential = true, priority = "required"),
        stanza("libc6", "2.41-12", priority = "required"),
        stanza("coreutils", "9.7-3", essential = true, priority = "required"),
        stanza("zlib1g", "1:1.3.dfsg-3", depends = "libc6"),
    )
    private val baseList = listOf("bash", "coreutils", "libc6", "zlib1g")
    private val jqStanzas = listOf(
        stanza("jq", "1.7.1-6", depends = "libjq1 (= 1.7.1-6), libc6 (>= 2.34)", size = 100),
        stanza("libjq1", "1.7.1-6", depends = "libonig5 (>= 6.9.1), libc6", size = 400),
        stanza("libonig5", "6.9.9-1+b1", depends = "libc6 (>= 2.17)", size = 600),
    )

    /**
     * What earlier installs leave: the base rootfs, and the shared root with its marker, base and requested lists, the given
     * packages, and a program for each package that is not part of the base.
     */
    private fun sharedEnvironment(stanzas: List<String>, requested: List<String>, base: List<String>? = baseList) {
        installRootfs()
        Files.createDirectories(sharedRoot.resolve("tmp"))
        Files.write(sharedRoot.resolve(PackagePlans.ROOT_MARKER), "${spec.version} ${spec.sha256}\n".encodeToByteArray())
        writeStanzas(sharedRoot, baseStanzas + stanzas)
        if (base != null) Files.write(sharedRoot.resolve(PackagePlans.ROOT_BASE), base.joinToString("") { "$it\n" }.encodeToByteArray())
        Files.write(sharedRoot.resolve(PackagePlans.ROOT_REQUESTED), requested.joinToString("") { "$it\n" }.encodeToByteArray())
        Files.createDirectories(sharedRoot.resolve("usr/bin"))
        for (name in stanzas(sharedRoot).keys - baseList.toSet()) Files.write(sharedRoot.resolve("usr/bin/$name"), name.encodeToByteArray())
    }

    private fun removePlan(plans: PackagePlans, vararg names: String, context: ToolContext = context()): ToolOutcome =
        run { tool(plans, "shell_package_remove_plan", context).execute(packagesArgs(*names), context) }

    private fun removalPlanned(plans: PackagePlans, vararg names: String, context: ToolContext = context()): String {
        val outcome = removePlan(plans, *names, context = context)
        assertEquals(outcome.output, true, outcome.succeeded)
        return outcome.target!!
    }

    private fun remove(plans: PackagePlans, digest: String, context: ToolContext = context()): ToolOutcome =
        run { tool(plans, "shell_package_remove", context).execute(planArgs(digest), context) }

    private fun dpkgCalls() = calls.filter { it.argv.first() == "/usr/bin/dpkg" }

    private fun listed(root: Path, file: String): List<String> =
        Files.readAllBytes(root.resolve(file)).decodeToString().lines().filter { it.isNotEmpty() }

    /** Every entry under [root] with its bytes or link target, to prove a failed removal left `root` byte-identical. */
    private fun snapshot(root: Path): Map<String, String> = Files.walk(root).use { paths ->
        paths.toList().associate { path ->
            val key = root.relativize(path).toString()
            key to when {
                Files.isSymbolicLink(path) -> "link:" + Files.readSymbolicLink(path)
                Files.isDirectory(path) -> "dir"
                else -> "file:" + shaOf(Files.readAllBytes(path))
            }
        }
    }

    @Test
    fun theRemovalPlanTheCardAndThePurgeAreOneSet() {
        sharedEnvironment(jqStanzas, requested = listOf("jq"))
        val plans = plans()
        val planTool = tool(plans, "shell_package_remove_plan")
        assertEquals(RiskAssessment.READ_ONLY, planTool.assess(packagesArgs("jq")))
        assertEquals("package_remove_plan", planTool.describe(packagesArgs("jq")).key)
        assertEquals(setOf("packages"), planTool.describe(packagesArgs("jq")).args.keys)
        assertEquals("jq", planTool.describe(packagesArgs("jq")).args.getValue("packages").content)

        val outcome = removePlan(plans, "jq")
        assertEquals(outcome.output, true, outcome.succeeded)
        val digest = outcome.target!!
        assertTrue(outcome.output, "jq 1.7.1-6" in outcome.output && "libjq1 1.7.1-6\nlibonig5 6.9.9-1+b1" in outcome.output)
        assertTrue(outcome.output, "Nothing was removed" in outcome.output && "shell_package_remove" in outcome.output)
        // The removal plan sits beside (never in place of) the install plan, and nothing ran.
        assertEquals(setOf("remove-plan.json"), names(workspaceA))
        assertTrue(calls.isEmpty())

        val removeTool = tool(plans, "shell_package_remove")
        assertEquals(RiskAssessment.DESTRUCTIVE, removeTool.assess(planArgs(digest)))
        val card = removeTool.describe(planArgs(digest))
        assertEquals("package_remove", card.key)
        assertEquals(digest, card.args.getValue("plan").content)
        assertEquals("jq 1.7.1-6", card.args.getValue("packages").content)
        assertEquals("libjq1 1.7.1-6\nlibonig5 6.9.9-1+b1", card.args.getValue("alsoRemoved").content)
        assertEquals(((100L + 400 + 600) * 1024).toString(), card.args.getValue("freedBytes").content)
        assertEquals("${spec.version} (sha256 ${spec.sha256})", card.args.getValue("environment").content)
        assertFalse("project" in card.args)

        val removed = remove(plans, digest)
        assertEquals(removed.output, true, removed.succeeded)
        assertEquals(digest, removed.target)
        assertTrue(removed.output, "Removed 3 package(s)" in removed.output && "libonig5 6.9.9-1+b1" in removed.output)
        // dpkg purged exactly the card's packages plus alsoRemoved, with no binds, in a staging copy beside the root.
        val purge = dpkgCalls().single()
        assertEquals(listOf("/usr/bin/dpkg", "--purge", "jq", "libjq1", "libonig5"), purge.argv)
        assertEquals(emptyMap<String, String>(), purge.binds)
        assertEquals(env, purge.root!!.parent)
        assertTrue(purge.root!!.fileName.toString().startsWith(".stage-"))

        assertEquals(baseList.toSet(), statusOf(sharedRoot).keys)
        assertFalse(Files.exists(sharedRoot.resolve("usr/bin/jq")))
        assertEquals(emptyList<String>(), listed(sharedRoot, PackagePlans.ROOT_REQUESTED))
        assertEquals(baseList, listed(sharedRoot, PackagePlans.ROOT_BASE))
        assertEquals("${spec.version} ${spec.sha256}\n", Files.readAllBytes(sharedRoot.resolve(PackagePlans.ROOT_MARKER)).decodeToString())
        // The old environment is freed right after the swap, so the space is free at once.
        assertEquals(setOf("root"), names(env))
        // The plan is consumed: the same digest is now stale and changes nothing.
        assertEquals(PackagePlans.STALE_PLAN, remove(plans, digest).output)
        assertEquals(1, dpkgCalls().size)
    }

    @Test
    fun aDependencyAnotherPackageNeedsStaysWithThatPackage() {
        sharedEnvironment(jqStanzas + stanza("foo", "2.0", depends = "libonig5"), requested = listOf("foo", "jq"))
        val plans = plans()
        val digest = removalPlanned(plans, "jq")
        assertEquals("libjq1 1.7.1-6", tool(plans, "shell_package_remove").describe(planArgs(digest)).args.getValue("alsoRemoved").content)
        assertEquals(true, remove(plans, digest).succeeded)
        assertEquals(baseList.toSet() + setOf("foo", "libonig5"), statusOf(sharedRoot).keys)
        assertTrue(Files.exists(sharedRoot.resolve("usr/bin/foo")))
        assertFalse(Files.exists(sharedRoot.resolve("usr/bin/jq")))
        assertEquals(listOf("foo"), listed(sharedRoot, PackagePlans.ROOT_REQUESTED))
    }

    @Test
    fun aReverseDependentIsShownAndRemovedWithIt() {
        sharedEnvironment(
            listOf(stanza("nodejs", "20.19.2", size = 50_000), stanza("npm", "9.2.0", depends = "nodejs (>= 18)", size = 9_000)),
            requested = listOf("npm"),
        )
        val plans = plans()
        val digest = removalPlanned(plans, "nodejs")
        val card = tool(plans, "shell_package_remove").describe(planArgs(digest))
        assertEquals("nodejs 20.19.2", card.args.getValue("packages").content)
        assertEquals("npm 9.2.0", card.args.getValue("alsoRemoved").content)
        assertEquals(true, remove(plans, digest).succeeded)
        assertEquals(listOf("/usr/bin/dpkg", "--purge", "nodejs", "npm"), dpkgCalls().single().argv)
        assertEquals(baseList.toSet(), statusOf(sharedRoot).keys)
    }

    @Test
    fun aDeniedRemovalCardChangesNothing() {
        sharedEnvironment(jqStanzas, requested = listOf("jq"))
        val plans = plans()
        val digest = removalPlanned(plans, "jq")
        val before = snapshot(sharedRoot)
        // A declined card means the runner only calls assess and describe.
        val removeTool = tool(plans, "shell_package_remove")
        assertEquals(RiskAssessment.DESTRUCTIVE, removeTool.assess(planArgs(digest)))
        removeTool.describe(planArgs(digest))
        assertTrue(calls.isEmpty())
        assertEquals(before, snapshot(sharedRoot))
        assertEquals(setOf("root"), names(env))
    }

    @Test
    fun refusedRemovalsSaveNoPlanAndChangeNothing() {
        // Nothing installed yet: no environment folder and no workspace folder are made.
        installRootfs()
        val none = removePlan(plans(), "jq")
        assertEquals(false, none.succeeded)
        assertEquals(PackagePlans.NO_PACKAGES, none.output)
        assertFalse(Files.exists(storage))
        assertFalse(Files.exists(env))

        sharedEnvironment(jqStanzas, requested = listOf("jq"))
        val plans = plans()
        val before = snapshot(sharedRoot)
        // A pending install plan is independent of removal plans; an earlier removal plan is superseded by a refused one.
        assertEquals(true, plan(plans, "python3").succeeded)
        val installPlan = Files.readAllBytes(workspaceA.resolve("plan.json"))
        removalPlanned(plans, "jq")
        for ((name, reason) in listOf(
            "zzz" to "not installed", "coreutils" to "base system", "zlib1g" to "base system", "libc6" to "base system",
        )) {
            val outcome = removePlan(plans, name)
            assertEquals(name, false, outcome.succeeded)
            assertTrue("$name: ${outcome.output}", reason in outcome.output && "No plan was saved" in outcome.output)
            assertEquals(name, setOf("plan.json"), names(workspaceA))
        }
        assertArrayEquals(installPlan, Files.readAllBytes(workspaceA.resolve("plan.json")))
        assertTrue(dpkgCalls().isEmpty())
        assertEquals(before, snapshot(sharedRoot))
    }

    @Test
    fun withoutABaseListTheBaseRootfsIsProtectedAndWithoutEitherNothingIsRemoved() {
        sharedEnvironment(jqStanzas, requested = listOf("jq"), base = null)
        writeStatus(base, mapOf("bash" to "5.2.37-2", "libc6" to "2.41-12", "zlib1g" to "1:1.3.dfsg-3"))
        val plans = plans()
        // The base rootfs's packages stand in for the missing list: zlib1g is neither essential nor required.
        assertTrue(removePlan(plans, "zlib1g").output.contains("base system"))
        removalPlanned(plans, "jq")
        // An empty or malformed list is not trusted either.
        for (list in listOf("", "-oFoo\n")) {
            Files.write(sharedRoot.resolve(PackagePlans.ROOT_BASE), list.encodeToByteArray())
            assertTrue(list, removePlan(plans, "zlib1g").output.contains("base system"))
        }

        // Without the base rootfs as well, every removal is refused: nothing is assumed unprotected.
        Files.delete(base.resolve(".lumynoid-rootfs-sha256"))
        val outcome = removePlan(plans, "jq")
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "cannot tell" in outcome.output)
        assertFalse(Files.exists(workspaceA.resolve("remove-plan.json")))
    }

    @Test
    fun anInstallFromAnotherProjectMakesAWaitingRemovalStale() {
        sharedEnvironment(jqStanzas, requested = listOf("jq"))
        val plans = plans()
        val digest = removalPlanned(plans, "jq")
        val removeTool = tool(plans, "shell_package_remove")
        val card = removeTool.describe(planArgs(digest))

        installResult = ProcessResult.Exited(0, printUris("python3" to "3.13.5-1"))
        assertEquals(true, installPlan(plans, planned(plans, "python3", context = contextB()), contextB()).succeeded)
        // B's install does not void A's waiting card, and the approved removal explains that it is stale.
        assertEquals(RiskAssessment.DESTRUCTIVE, removeTool.assess(planArgs(digest)))
        assertEquals(card, removeTool.describe(planArgs(digest)))
        val outcome = remove(plans, digest)
        assertEquals(false, outcome.succeeded)
        assertEquals(PackagePlans.STALE_PLAN, outcome.output)
        assertTrue(dpkgCalls().isEmpty())
        assertTrue(statusOf(sharedRoot).keys.containsAll(setOf("jq", "libjq1", "libonig5", "python3")))
    }

    @Test
    fun aRemovalMakesEveryPendingInstallAndRemovalPlanStale() {
        sharedEnvironment(jqStanzas + stanza("foo", "2.0"), requested = listOf("foo", "jq"))
        val plans = plans()
        installResult = ProcessResult.Exited(0, printUris("python3" to "3.13.5-1"))
        val install = planned(plans, "python3")
        val otherRemoval = removalPlanned(plans, "foo", context = contextB())
        assertEquals(true, remove(plans, removalPlanned(plans, "jq")).succeeded)

        val installOutcome = installPlan(plans, install)
        assertEquals(PackagePlans.STALE_PLAN, installOutcome.output)
        assertTrue(aptCalls("--download-only").isEmpty())
        assertEquals(PackagePlans.STALE_PLAN, remove(plans, otherRemoval, contextB()).output)
        assertEquals(1, dpkgCalls().size)
        assertTrue("foo" in statusOf(sharedRoot))
    }

    @Test
    fun lowSpaceRefusesTheRemovalBeforeCopying() {
        sharedEnvironment(jqStanzas, requested = listOf("jq"))
        val plans = plans()
        val digest = removalPlanned(plans, "jq")
        val before = snapshot(sharedRoot)
        freeBytes = 10
        val outcome = remove(plans, digest)
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "needs about 1 MB free" in outcome.output && "The installed packages are unchanged." in outcome.output)
        assertTrue(dpkgCalls().isEmpty())
        assertEquals(before, snapshot(sharedRoot))
        assertEquals(setOf("root"), names(env))
        // With room again, the same approved plan still applies.
        freeBytes = Long.MAX_VALUE
        assertEquals(true, remove(plans, digest).succeeded)
    }

    @Test
    fun anUnexpectedErrorBeforeTheSwapIsReportedAndChangesNothing() {
        sharedEnvironment(jqStanzas, requested = listOf("jq"))
        val plans = plans()
        val digest = removalPlanned(plans, "jq")
        val before = snapshot(sharedRoot)
        spaceFailure = UnsupportedOperationException("no file store")
        val outcome = remove(plans, digest)
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "UnsupportedOperationException" in outcome.output && "The installed packages are unchanged." in outcome.output)
        assertTrue(dpkgCalls().isEmpty())
        assertEquals(before, snapshot(sharedRoot))
        spaceFailure = null
        assertEquals(true, remove(plans, digest).succeeded)
    }

    @Test
    fun theRealFreeSpaceProbeReadsTheVolume() {
        assertTrue(PackagePlans.freeSpaceOf(files.root.toPath()) > 0)
    }

    @Test
    fun aFailedDeadlinedOrMismatchedPurgeLeavesRootByteIdentical() {
        sharedEnvironment(jqStanzas + stanza("foo", "2.0"), requested = listOf("foo", "jq"))
        val plans = plans()
        val digest = removalPlanned(plans, "jq")
        val before = snapshot(sharedRoot)
        val variants: List<Pair<String, Handler>> = listOf(
            "exit 1" to handler { _, _ -> ProcessResult.Exited(1, "dpkg: error processing package jq (--purge)\n") },
            "deadline" to handler { _, _ -> ProcessResult.Deadline },
            "did not remove" to handler { r, names -> purgeAll(r, names - "libonig5") },
            "not in the plan" to handler { r, names -> purgeAll(r, names + "foo") },
            "state" to handler { r, names ->
                purgeAll(r, names)
                val status = r.resolve("var/lib/dpkg/status")
                Files.write(status, Files.readAllBytes(status).decodeToString().replace("Package: foo\nStatus: install ok installed", "Package: foo\nStatus: install ok half-configured").encodeToByteArray())
                ProcessResult.Exited(0, "")
            },
        )
        for ((reason, variant) in variants) {
            purgeHandler = variant
            val outcome = remove(plans, digest)
            assertEquals(reason, false, outcome.succeeded)
            assertTrue("$reason: ${outcome.output}", reason in outcome.output && "The installed packages are unchanged." in outcome.output)
            assertEquals(reason, setOf("root"), names(env))
            assertEquals(reason, before, snapshot(sharedRoot))
        }
        assertEquals(variants.size, dpkgCalls().size)
    }

    @Test
    fun stopDuringThePurgeDiscardsTheStageAndKeepsRoot() {
        sharedEnvironment(jqStanzas, requested = listOf("jq"))
        val plans = plans()
        val digest = removalPlanned(plans, "jq")
        val before = snapshot(sharedRoot)
        val started = CompletableDeferred<Path>()
        purgeHandler = { r, _ ->
            started.complete(r)
            awaitCancellation()
        }
        runBlocking {
            val job = launch(Dispatchers.Default) { tool(plans, "shell_package_remove").execute(planArgs(digest), context()) }
            val stage = started.await()
            assertTrue(Files.isDirectory(stage))
            job.cancelAndJoin()
            assertFalse(Files.exists(stage))
        }
        assertEquals(setOf("root"), names(env))
        assertEquals(before, snapshot(sharedRoot))

        // The lock was released: the same plan still applies.
        purgeHandler = { r, names -> purgeAll(r, names) }
        assertEquals(true, remove(plans, digest).succeeded)
    }

    @Test
    fun removalPlansAreBoundToTheirProjectAndCannotBeAltered() {
        sharedEnvironment(jqStanzas, requested = listOf("jq"))
        val plans = plans()
        val digest = removalPlanned(plans, "jq")
        for (other in listOf(context(project = "project-b"), context(workspace = "workspace-b"), chat())) {
            assertEquals(RiskAssessment.DENIED, tool(plans, "shell_package_remove", other).assess(planArgs(digest)))
            assertEquals(false, remove(plans, digest, other).succeeded)
        }
        // A removal plan copied into a chat's plan folder is still the project's.
        Files.createDirectories(chatPlans())
        Files.write(chatPlans().resolve("remove-plan.json"), Files.readAllBytes(workspaceA.resolve("remove-plan.json")))
        assertEquals(RiskAssessment.DENIED, tool(plans, "shell_package_remove", chat()).assess(planArgs(digest)))
        assertEquals(PackagePlans.STALE_PLAN, remove(plans, digest, chat()).output)
        // A removal digest is never an install plan, and the plan tool's argument form is checked like the install plan's.
        assertEquals(RiskAssessment.DENIED, tool(plans, "shell_package_install").assess(planArgs(digest)))
        assertEquals(RiskAssessment.DENIED, tool(plans, "shell_package_remove_plan").assess(packagesArgs("-oFoo")))
        val removeTool = tool(plans, "shell_package_remove")
        val file = workspaceA.resolve("remove-plan.json")
        val original = Files.readAllBytes(file).decodeToString()
        Files.write(file, original.replace("libonig5", "libonig6").encodeToByteArray())
        assertEquals(RiskAssessment.DENIED, removeTool.assess(planArgs(digest)))
        assertEquals("package_remove", removeTool.describe(planArgs(digest)).key)
        Files.write(file, original.encodeToByteArray())
        assertEquals(RiskAssessment.DESTRUCTIVE, removeTool.assess(planArgs(digest)))
        assertTrue(dpkgCalls().isEmpty())
    }

    @Test
    fun installsRecordTheRequestedNamesAndTheFirstOneTheBaseList() {
        installRootfs()
        val plans = plans()
        assertEquals(true, installPlan(plans, planned(plans, "python3")).succeeded)
        // The first install is made from the base rootfs, so its packages are the base list.
        assertEquals(listOf("bash", "libc6"), listed(sharedRoot, PackagePlans.ROOT_BASE))
        assertEquals(listOf("python3"), listed(sharedRoot, PackagePlans.ROOT_REQUESTED))

        // A name that is no longer installed is dropped; a later install keeps the base list as it was.
        Files.write(sharedRoot.resolve(PackagePlans.ROOT_REQUESTED), "gone\npython3\n".encodeToByteArray())
        installResult = ProcessResult.Exited(0, printUris("jq" to "1.7.1-6", "libjq1" to "1.7.1-6"))
        assertEquals(true, installPlan(plans, planned(plans, "jq", context = contextB()), contextB()).succeeded)
        assertEquals(listOf("jq", "python3"), listed(sharedRoot, PackagePlans.ROOT_REQUESTED))
        assertEquals(listOf("bash", "libc6"), listed(sharedRoot, PackagePlans.ROOT_BASE))
    }

    // --- units

    @Test
    fun parsesDpkgStatusAndRejectsMalformedOrDuplicateStanzas() {
        val text = "Package: a\nStatus: install ok installed\nArchitecture: all\nVersion: 1:2.0-1\nDescription: x\n y\n\n" +
            "Package: b\nStatus: deinstall ok config-files\nArchitecture: arm64\nVersion: 3\n"
        val parsed = parseDpkgStatus(text.encodeToByteArray())!!
        assertEquals(DpkgEntry("1:2.0-1", "all", "install ok installed"), parsed["a"])
        assertEquals("deinstall ok config-files", parsed.getValue("b").status)
        assertNull(parseDpkgStatus("Package: a\nVersion: 1\n\n".encodeToByteArray()))
        assertNull(parseDpkgStatus((text + "\nPackage: a\nStatus: install ok installed\nArchitecture: all\nVersion: 1\n").encodeToByteArray()))
    }

    @Test
    fun dpkgResultMustBeExactlyBeforePlusPlan() {
        fun entry(version: String, status: String = "install ok installed", arch: String = "arm64") = DpkgEntry(version, arch, status)
        val pkg = PlannedPackage("jq", "1.7", "arm64", "http://deb.debian.org/debian/pool/main/j/jq/jq_1.7_arm64.deb", 10, sha)
        val plan = PackagePlan(WorkspaceScope.Project("w", "p"), spec.version, spec.sha256, sha, listOf("jq"), listOf(pkg))
        val before = mapOf("bash" to entry("5"))
        assertNull(dpkgMismatch(before, plan, mapOf("bash" to entry("5"), "jq" to entry("1.7"))))
        assertNotEquals(null, dpkgMismatch(before, plan, mapOf("bash" to entry("5"))))
        assertNotEquals(null, dpkgMismatch(before, plan, mapOf("bash" to entry("6"), "jq" to entry("1.7"))))
        assertNotEquals(null, dpkgMismatch(before, plan, mapOf("bash" to entry("5"), "jq" to entry("1.7", arch = "all"))))
        assertNotEquals(null, dpkgMismatch(before, plan, mapOf("bash" to entry("5"), "jq" to entry("1.7"), "x" to entry("1"))))
        assertNotEquals(null, dpkgMismatch(before, plan, mapOf("bash" to entry("5"), "jq" to entry("1.7", "install ok half-configured"))))
        // An installed package outside the plan must not change architecture either.
        assertNotEquals(null, dpkgMismatch(before, plan, mapOf("bash" to entry("5", arch = "all"), "jq" to entry("1.7"))))
    }

    @Test
    fun copyKeepsLinksModesAndContentAndForceDeleteHandlesLockedDirectories() {
        val source = files.newFolder("source").toPath()
        Files.createDirectories(source.resolve("usr/bin"))
        Files.createDirectories(source.resolve("locked"))
        Files.write(source.resolve("usr/bin/tool"), byteArrayOf(1, 2, 3))
        Files.write(source.resolve("usr/bin/data"), byteArrayOf(9))
        Files.write(source.resolve("locked/file"), byteArrayOf(4))
        Files.createSymbolicLink(source.resolve("bin"), Path.of("usr/bin"))
        Files.createSymbolicLink(source.resolve("usr/bin/.l2s.tool.0001"), Path.of("/guest/absolute/path"))
        Files.createSymbolicLink(source.resolve("usr/bin/.l2s.tool0001"), source.resolve("usr/bin/.l2s.tool0001.0002"))
        Files.createSymbolicLink(source.resolve("other"), Path.of("$source-other/x"))
        Files.setPosixFilePermissions(source.resolve("usr/bin/tool"), PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.setPosixFilePermissions(source.resolve("usr/bin/data"), PosixFilePermissions.fromString("r--r-----"))
        Files.setPosixFilePermissions(source.resolve("locked"), PosixFilePermissions.fromString("r-xr-xr-x"))
        val target = Files.createDirectory(files.root.toPath().resolve("copy"))
        try {
            run { copyRootfsTree(source, target) }
            assertEquals(Path.of("usr/bin"), Files.readSymbolicLink(target.resolve("bin")))
            assertEquals(Path.of("/guest/absolute/path"), Files.readSymbolicLink(target.resolve("usr/bin/.l2s.tool.0001")))
            assertArrayEquals(byteArrayOf(1, 2, 3), Files.readAllBytes(target.resolve("usr/bin/tool")))
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(target.resolve("usr/bin/tool"))))
            assertEquals("r--r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(target.resolve("usr/bin/data"))))
            assertEquals("r-xr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(target.resolve("locked"))))
            // link2symlink links name the host path of the rootfs they were made in: the copy points into itself.
            assertEquals(target.resolve("usr/bin/.l2s.tool0001.0002"), Files.readSymbolicLink(target.resolve("usr/bin/.l2s.tool0001")))
            assertEquals(Path.of("/guest/absolute/path"), Files.readSymbolicLink(target.resolve("usr/bin/.l2s.tool.0001")))
            assertEquals(Path.of("$source-other/x"), Files.readSymbolicLink(target.resolve("other")))
            retargetLinks(target, target.toString(), "/final/root")
            assertEquals(Path.of("/final/root/usr/bin/.l2s.tool0001.0002"), Files.readSymbolicLink(target.resolve("usr/bin/.l2s.tool0001")))
            assertEquals(Path.of("usr/bin"), Files.readSymbolicLink(target.resolve("bin")))
        } finally {
            forceDeleteTree(source)
            forceDeleteTree(target)
        }
        assertFalse(Files.exists(source) || Files.exists(target))
    }

    @Test
    fun copyAndRetargetPassEntriesTheOwnerCannotOpenAndKeepTheirModes() {
        val source = files.newFolder("closed-source").toPath()
        val closed = Files.createDirectory(source.resolve("closed"))
        Files.write(closed.resolve("file"), byteArrayOf(4))
        Files.createSymbolicLink(closed.resolve("link"), closed.resolve("file"))
        val secret = Files.write(source.resolve("secret"), byteArrayOf(5))
        val none = PosixFilePermissions.fromString("---------")
        Files.setPosixFilePermissions(closed, none)
        Files.setPosixFilePermissions(secret, none)
        val target = Files.createDirectory(files.root.toPath().resolve("closed-copy"))
        try {
            run { copyRootfsTree(source, target) }
            retargetLinks(target, target.toString(), "/final/root")
            for (path in listOf(closed, secret, target.resolve("closed"), target.resolve("secret"))) {
                assertEquals(path.toString(), none, Files.getPosixFilePermissions(path))
            }
            makeOwnerAccessible(target.resolve("closed"))
            makeOwnerAccessible(target.resolve("secret"))
            assertEquals(Path.of("/final/root/closed/file"), Files.readSymbolicLink(target.resolve("closed/link")))
            assertArrayEquals(byteArrayOf(4), Files.readAllBytes(target.resolve("closed/file")))
            assertArrayEquals(byteArrayOf(5), Files.readAllBytes(target.resolve("secret")))
        } finally {
            forceDeleteTree(source)
            forceDeleteTree(target)
        }
    }

    @Test
    fun anUnreadableDpkgStatusRefusesTheInstallInsteadOfThrowing() {
        installRootfs()
        val plans = plans()
        val digest = planned(plans, "python3")
        val status = base.resolve("var/lib/dpkg/status")
        Files.setPosixFilePermissions(status, PosixFilePermissions.fromString("---------"))
        assumeFalse("modes do not restrict this user", Files.isReadable(status))
        try {
            val install = tool(plans, "shell_package_install")
            install.assess(planArgs(digest))
            install.describe(planArgs(digest))
            assertEquals(false, installPlan(plans, digest).succeeded)
        } finally {
            Files.setPosixFilePermissions(status, PosixFilePermissions.fromString("rw-------"))
        }
    }

    @Test
    fun planDigestCoversRequestEnvironmentStateScopeAndPackages() {
        fun pkg(version: String = "1.0") = PlannedPackage("jq", version, "arm64", "http://deb.debian.org/debian/pool/main/j/jq/jq_${version}_arm64.deb", 10, sha)
        fun plan(
            scope: WorkspaceScope = WorkspaceScope.Project("w", "p"), env: String = spec.sha256, state: String = "d".repeat(64),
            requested: List<String> = listOf("jq"), pkg: PlannedPackage = pkg(),
        ) = PackagePlan(scope, spec.version, env, state, requested, listOf(pkg))
        val base = plan().digest
        assertEquals(base, plan().digest)
        assertEquals(base, PackagePlan.fromJson(plan().toJson()).digest)
        val chatPlan = plan(scope = WorkspaceScope.ChatScratch("w"))
        assertEquals(chatPlan.digest, PackagePlan.fromJson(chatPlan.toJson()).digest)
        assertEquals(WorkspaceScope.ChatScratch("w"), PackagePlan.fromJson(chatPlan.toJson()).scope)
        for (changed in listOf(
            plan(scope = WorkspaceScope.Project("w", "q")), plan(scope = WorkspaceScope.Project("v", "p")), chatPlan,
            plan(scope = WorkspaceScope.ChatScratch("x")), plan(env = "c".repeat(64)), plan(state = "e".repeat(64)),
            plan(requested = listOf("jq", "xx")), plan(pkg = pkg("2.0")),
        )) {
            assertNotEquals(base, changed.digest)
        }
        // A plan needs a whole scope: a project without its project, or an ID that cannot name a folder, is not one.
        for (bad in listOf(WorkspaceScope.Project("w"), WorkspaceScope.ChatScratch("bad chat"), WorkspaceScope.Project("w", "../p"))) {
            try {
                plan(scope = bad)
                fail("An invalid scope was accepted")
            } catch (_: IllegalArgumentException) {
            }
        }
        for (altered in listOf(
            plan().toJson().replace("\"size\":10", "\"size\":11"),
            // Moving a plan to another scope changes its digest.
            chatPlan.toJson().replace("\"conversationId\":\"w\"", "\"conversationId\":\"x\""),
            plan().toJson().replace("\"type\":\"project\"", "\"type\":\"chat\""),
        )) {
            try {
                PackagePlan.fromJson(altered)
                fail("An altered plan was accepted")
            } catch (_: IllegalArgumentException) {
            } catch (_: NoSuchElementException) {
            }
        }
        assertNull(PackagePlans.sourceOf("http://deb.debian.org/debian/../etc/x.deb"))
    }
}
