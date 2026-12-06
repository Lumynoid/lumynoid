package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class PackagePlansTest {
    @get:Rule val files = TemporaryFolder()

    private val spec = RootfsSpec(
        "debian-trixie-minbase-20261121-r1",
        "lumynoid-rootfs-debian-trixie-minbase-20261121-r1-arm64.tar.gz",
        31_598_273L,
        "9abe69af1d07826ba8c6b9c9dcd6e380eaf7926891b37117f10026778faf1407",
    )
    private val sha = "a".repeat(64)
    private val EXTENDED_STATES = "Dir::State::extended_states=/var/cache/apt/extended_states"
    private val calls = mutableListOf<List<String>>()
    private val bindsSeen = mutableListOf<Map<String, String>>()
    private var updateResult: ProcessResult = ProcessResult.Exited(0, "Reading package lists...\n")
    private var installResult: ProcessResult = ProcessResult.Exited(0, printUris("python3" to "3.13.5-1", "libpython3.13-stdlib" to "3.13.5-2", "tzdata" to "2025b-4+deb13u1"))

    private val storage: Path get() = files.root.toPath().resolve("package-plans")
    private val rootfsDirectory: Path get() = files.root.toPath().resolve("userland-glibc")

    private fun installer() = RootfsInstaller(rootfsDirectory, spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent")))

    private fun installRootfs() {
        val installed = Files.createDirectories(rootfsDirectory.resolve(spec.version))
        Files.writeString(installed.resolve(".lumynoid-rootfs-sha256"), spec.sha256)
    }

    private fun plans(): PackagePlans = PackagePlans(
        storage,
        GlibcEnvironment(installer(), "https://example.invalid/${spec.asset}"),
        { _, argv, binds, _ ->
            calls += argv
            bindsSeen += binds
            if ("update" in argv) updateResult else installResult
        },
    )

    private fun context(project: String? = "project-a", workspace: String? = "workspace-a") =
        ToolContext("task", "conversation", workspace, project)

    private fun tool(plans: PackagePlans, name: String, context: ToolContext = context()): Tool =
        plans.tools(context).single { it.name == name }

    private fun packagesArgs(vararg names: String) = buildJsonObject { put("packages", JsonArray(names.map(::JsonPrimitive))) }
    private fun planArgs(digest: String) = buildJsonObject { put("plan", digest) }

    private fun printUris(vararg packages: Pair<String, String>, arch: String = "arm64") = packages.joinToString("\n") { (name, version) ->
        // As in real apt output: the local file name has the epoch, the pool URL does not.
        val file = "${name}_${version.replace(":", "%3a")}_$arch.deb"
        val pool = "${name}_${version.substringAfter(':').replace("+", "%2b").replace("~", "%7e")}_$arch.deb"
        "'http://deb.debian.org/debian/pool/main/${name.first()}/$name/$pool' $file 1000 SHA256:$sha"
    } + "\n"

    private fun <T> run(block: suspend () -> T): T = runBlocking { block() }

    private fun plan(plans: PackagePlans, vararg names: String): ToolOutcome =
        run { tool(plans, "shell_package_plan").execute(packagesArgs(*names.ifEmpty { arrayOf("python3") }), context()) }

    // --- parser

    @Test
    fun parsesUrisIncludingEpochsAndArchitectureIndependentDependencies() {
        val output = "Reading package lists...\n" + printUris("python3" to "3.13.5-1", "tzdata" to "1:2025b-4") +
            printUris("media-types" to "13.0.0", arch = "all")
        val result = resolveAptInstall(listOf("python3"), 0, output) as AptResolution.Resolved
        assertEquals(listOf("python3", "tzdata", "media-types"), result.packages.map { it.name })
        assertEquals("1:2025b-4", result.packages[1].version)
        assertEquals("all", result.packages[2].architecture)
        assertEquals(sha, result.packages[0].sha256)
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
    fun toolsAreOnlyOfferedInProjectChats() {
        val plans = plans()
        assertEquals(emptyList<Tool>(), plans.tools(context(project = null)))
        assertEquals(emptyList<Tool>(), plans.tools(context(workspace = null)))
        assertEquals(emptyList<Tool>(), plans.tools(context(project = "bad project")))
        assertEquals(
            listOf("shell_glibc_setup", "shell_package_plan", "shell_package_approve"),
            plans.tools(context()).map { it.name },
        )
        assertFalse(Files.exists(storage))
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
        assertEquals("jq, python3", card.args.getValue("packages").content)
        assertEquals("project-a", card.args.getValue("project").content)
        assertTrue(card.args.getValue("environment").content.contains(spec.sha256))
        assertEquals("http://deb.debian.org/debian, http://deb.debian.org/debian-security", card.args.getValue("source").content)
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(storage))
    }

    @Test
    fun missingEnvironmentRefusesWithSetupMessageAndContactsNothing() {
        val outcome = plan(plans())
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "shell_glibc_setup" in outcome.output)
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(storage))
    }

    @Test
    fun setupToolIsAnEgressCardForTheGlibcAsset() {
        val setup = tool(plans(), "shell_glibc_setup")
        assertEquals(RiskAssessment.EGRESS, setup.assess(JsonObject(emptyMap())))
        assertEquals(RiskAssessment.DENIED, setup.assess(packagesArgs("jq")))
        val card = setup.describe(JsonObject(emptyMap()))
        assertEquals("glibc_setup", card.key)
        assertEquals("https://example.invalid/${spec.asset}", card.args.getValue("source").content)
        assertEquals(spec.size, (card.args.getValue("sizeBytes") as JsonPrimitive).content.toLong())
    }

    // --- planning

    @Test
    fun validPlanRunsUpdateThenPrintUrisWithPerProjectAptStateAndStoresNothingElse() {
        installRootfs()
        val plans = plans()
        val outcome = plan(plans, "python3", "tzdata")
        assertEquals(outcome.output, true, outcome.succeeded)
        assertEquals(
            listOf("/usr/bin/apt-get", "-q", "-o", EXTENDED_STATES, "update", "--error-on=any"), calls[0],
        )
        assertEquals(
            listOf(
                "/usr/bin/apt-get", "-q", "-o", EXTENDED_STATES, "-o", "Acquire::ForceHash=SHA256",
                "install", "-y", "--no-install-recommends", "--no-remove", "--print-uris", "python3", "tzdata",
            ), calls[1],
        )
        val directory = storage.resolve("workspace-a")
        assertEquals(
            mapOf(
                directory.resolve("apt/lists").toString() to "/var/lib/apt/lists",
                directory.resolve("apt/cache").toString() to "/var/cache/apt",
            ),
            bindsSeen[0],
        )
        assertTrue(Files.isDirectory(directory.resolve("apt/lists/partial")))
        assertTrue(Files.isRegularFile(directory.resolve("plan.json")))
        assertFalse(Files.exists(directory.resolve("approval.json")))
        assertTrue(outcome.output, "libpython3.13-stdlib 3.13.5-2" in outcome.output && "python3 3.13.5-1" in outcome.output)
        assertTrue(outcome.output, "Nothing was downloaded or installed" in outcome.output)
        // The rootfs itself is never written by planning.
        assertEquals(listOf(spec.version), Files.list(rootfsDirectory).use { it.map { p -> p.fileName.toString() }.toList() })
    }

    @Test
    fun failedPlansStoreNothingAndClearThePreviousPlan() {
        installRootfs()
        val plans = plans()
        assertEquals(true, plan(plans).succeeded)
        val plan = storage.resolve("workspace-a/plan.json")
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
        assertFalse(Files.exists(storage.resolve("workspace-a/plan.json")))
    }

    // --- approval binding

    @Test
    fun approvalCardShowsVersionsSourceEnvironmentProjectAndDependenciesAndRecordsOnly() {
        installRootfs()
        val plans = plans()
        val digest = plan(plans, "python3").target!!
        val approve = tool(plans, "shell_package_approve")
        val args = planArgs(digest)
        assertEquals(RiskAssessment.PERSISTENT, approve.assess(args))
        val card = approve.describe(args)
        assertEquals("package_approve", card.key)
        assertEquals(digest, card.args.getValue("plan").content)
        assertEquals("python3 3.13.5-1", card.args.getValue("packages").content)
        assertEquals("libpython3.13-stdlib 3.13.5-2\ntzdata 2025b-4+deb13u1", card.args.getValue("dependencies").content)
        assertEquals("http://deb.debian.org/debian", card.args.getValue("source").content)
        assertEquals("${spec.version} (sha256 ${spec.sha256})", card.args.getValue("environment").content)
        assertEquals("project-a", card.args.getValue("project").content)
        assertEquals("3000", card.args.getValue("sizeBytes").content)

        val before = calls.size
        val outcome = run { approve.execute(args, context()) }
        assertEquals(outcome.output, true, outcome.succeeded)
        assertTrue(outcome.output, "not available yet" in outcome.output && "nothing was downloaded or installed" in outcome.output)
        assertEquals("no guest command runs on approval", before, calls.size)
        val approval = Files.readString(storage.resolve("workspace-a/approval.json"))
        assertTrue(approval, digest in approval && "project-a" in approval && spec.sha256 in approval)
    }

    @Test
    fun changedPlanVoidsTheOldDigestAndChangesTheCard() {
        installRootfs()
        val plans = plans()
        val first = plan(plans, "python3").target!!
        val approve = tool(plans, "shell_package_approve")
        val cardBefore = approve.describe(planArgs(first))

        installResult = ProcessResult.Exited(0, printUris("python3" to "3.13.5-9", "tzdata" to "2025b-4+deb13u1"))
        val second = plan(plans, "python3").target!!
        assertNotEquals(first, second)
        assertEquals(RiskAssessment.DENIED, approve.assess(planArgs(first)))
        assertNotEquals(cardBefore, approve.describe(planArgs(first)))
        assertEquals(RiskAssessment.PERSISTENT, approve.assess(planArgs(second)))
        val denied = run { approve.execute(planArgs(first), context()) }
        assertEquals(false, denied.succeeded)
        assertFalse(Files.exists(storage.resolve("workspace-a/approval.json")))
    }

    @Test
    fun changedEnvironmentVoidsApproval() {
        installRootfs()
        val plans = plans()
        val digest = plan(plans).target!!
        val approve = tool(plans, "shell_package_approve")
        val cardBefore = approve.describe(planArgs(digest))
        assertEquals(RiskAssessment.PERSISTENT, approve.assess(planArgs(digest)))

        Files.writeString(rootfsDirectory.resolve(spec.version).resolve(".lumynoid-rootfs-sha256"), "b".repeat(64))
        assertEquals(RiskAssessment.DENIED, approve.assess(planArgs(digest)))
        assertNotEquals(cardBefore, approve.describe(planArgs(digest)))
        assertEquals(false, run { approve.execute(planArgs(digest), context()) }.succeeded)
        assertFalse(Files.exists(storage.resolve("workspace-a/approval.json")))
    }

    @Test
    fun planCannotBeApprovedFromAnotherProjectOrWorkspace() {
        installRootfs()
        val plans = plans()
        val digest = plan(plans).target!!
        for (other in listOf(context(project = "project-b"), context(workspace = "workspace-b"))) {
            val approve = tool(plans, "shell_package_approve", other)
            assertEquals(RiskAssessment.DENIED, approve.assess(planArgs(digest)))
            assertEquals(false, run { approve.execute(planArgs(digest), other) }.succeeded)
        }
        assertFalse(Files.exists(storage.resolve("workspace-b")))
    }

    @Test
    fun tamperedOrMalformedStoredPlansAreDenied() {
        installRootfs()
        val plans = plans()
        val digest = plan(plans).target!!
        val approve = tool(plans, "shell_package_approve")
        val file = storage.resolve("workspace-a/plan.json")
        val original = Files.readString(file)

        Files.writeString(file, original.replace("3.13.5-1", "3.13.5-6"))
        assertEquals(RiskAssessment.DENIED, approve.assess(planArgs(digest)))
        Files.writeString(file, "{")
        assertEquals(RiskAssessment.DENIED, approve.assess(planArgs(digest)))
        assertEquals("package_approve", approve.describe(planArgs(digest)).key)
        Files.delete(file)
        assertEquals(RiskAssessment.DENIED, approve.assess(planArgs(digest)))
        Files.writeString(file, original)
        assertEquals(RiskAssessment.PERSISTENT, approve.assess(planArgs(digest)))
        for (bad in listOf(planArgs("zz"), planArgs(digest.uppercase()), JsonObject(emptyMap()), packagesArgs("jq"))) {
            assertEquals(bad.toString(), RiskAssessment.DENIED, approve.assess(bad))
        }
    }

    @Test
    fun planDigestCoversRequestEnvironmentProjectAndPackages() {
        fun pkg(version: String = "1.0") = PlannedPackage("jq", version, "arm64", "http://deb.debian.org/debian/pool/main/j/jq/jq_${version}_arm64.deb", 10, sha)
        fun plan(project: String = "p", env: String = spec.sha256, requested: List<String> = listOf("jq"), pkg: PlannedPackage = pkg()) =
            PackagePlan("w", project, spec.version, env, requested, listOf(pkg))
        val base = plan().digest
        assertEquals(base, plan().digest)
        assertEquals(base, PackagePlan.fromJson(plan().toJson()).digest)
        for (changed in listOf(plan(project = "q"), plan(env = "c".repeat(64)), plan(requested = listOf("jq", "xx")), plan(pkg = pkg("2.0")))) {
            assertNotEquals(base, changed.digest)
        }
        try {
            PackagePlan.fromJson(plan().toJson().replace("\"size\":10", "\"size\":11"))
            fail("An altered plan was accepted")
        } catch (_: IllegalArgumentException) {
        }
        assertNull(PackagePlans.sourceOf("http://deb.debian.org/debian/../etc/x.deb"))
    }
}
