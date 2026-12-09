package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.WorkspaceScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The pure parts of package removal (AD-28): the status parser, the resolver, the result check and the stored plan. */
class PackageRemovalTest {
    private fun entry(
        version: String = "1.0",
        depends: String = "",
        preDepends: String = "",
        provides: String = "",
        size: Long = 10,
        essential: Boolean = false,
        priority: String = "optional",
        status: String = INSTALLED_STATUS,
    ) = parseDpkgStatus(
        buildString {
            append("Package: p\nStatus: $status\nPriority: $priority\nArchitecture: arm64\nVersion: $version\nInstalled-Size: $size\n")
            if (essential) append("Essential: yes\n")
            if (depends.isNotEmpty()) append("Depends: $depends\n")
            if (preDepends.isNotEmpty()) append("Pre-Depends: $preDepends\n")
            if (provides.isNotEmpty()) append("Provides: $provides\n")
        }.encodeToByteArray(),
    )!!.getValue("p")

    /** A small Debian: the base system plus what the owner installed. */
    private val base = mapOf(
        "libc6" to entry("2.41-12", priority = "required"),
        "bash" to entry("5.2.37-2", essential = true, preDepends = "libc6 (>= 2.36)"),
        "coreutils" to entry("9.7-3", essential = true, preDepends = "libc6"),
        "zlib1g" to entry("1:1.3.dfsg-3", depends = "libc6"),
    )
    private val baseNames = base.keys

    private fun resolved(
        requested: List<String>,
        installed: Map<String, DpkgEntry>,
        requestedList: Set<String> = emptySet(),
        protected: Set<String>? = baseNames,
    ) = resolveRemoval(requested, base + installed, protected, requestedList) as RemovalResolution.Resolved

    private fun rejected(requested: List<String>, installed: Map<String, DpkgEntry> = emptyMap(), protected: Set<String>? = baseNames) =
        (resolveRemoval(requested, base + installed, protected, emptySet()) as RemovalResolution.Rejected).reason

    private val RemovalResolution.Resolved.all get() = (requested + alsoRemoved).map { it.name }.toSet()
    private val RemovalResolution.Resolved.also get() = alsoRemoved.map { it.name }.toSet()

    private val jq = mapOf(
        "jq" to entry("1.7.1-6", depends = "libjq1 (= 1.7.1-6), libc6 (>= 2.34)", size = 100),
        "libjq1" to entry("1.7.1-6", depends = "libonig5 (>= 6.9.1), libc6", size = 400),
        "libonig5" to entry("6.9.9-1+b1", depends = "libc6 (>= 2.17)", size = 600),
    )

    // --- parser

    @Test
    fun parsesDependencyFieldsWithoutVersionsOrQualifiers() {
        val parsed = parseDpkgStatus(
            ("Package: a\nStatus: install ok installed\nPriority: required\nEssential: yes\nInstalled-Size: 1234\n" +
                "Architecture: arm64\nVersion: 1:2.0-1\nPre-Depends: libc6 (>= 2.36), dpkg:any\n" +
                "Depends: mawk | gawk (>= 5) | awk, python3:any (<< 3.14), libx [arm64]\nProvides: awk (= 1), editor\n" +
                "Description: x\n Depends: not-a-field\n\n").encodeToByteArray(),
        )!!.getValue("a")
        assertEquals(listOf(listOf("libc6"), listOf("dpkg")), parsed.preDepends)
        assertEquals(listOf(listOf("mawk", "gawk", "awk"), listOf("python3"), listOf("libx")), parsed.depends)
        assertEquals(listOf("awk", "editor"), parsed.provides)
        assertEquals(1234L, parsed.installedSize)
        assertTrue(parsed.essential)
        assertEquals("required", parsed.priority)
        assertEquals(parsed.preDepends + parsed.depends, parsed.clauses)
    }

    @Test
    fun aNotInstalledStanzaIsAbsentEvenWithoutAVersion() {
        val text = "Package: gone\nStatus: purge ok not-installed\nPriority: optional\n\n" +
            "Package: kept\nStatus: install ok installed\nArchitecture: arm64\nVersion: 1\n\n" +
            "Package: also-gone\nStatus: install ok not-installed\nArchitecture: arm64\n\n"
        assertEquals(setOf("kept"), parseDpkgStatus(text.encodeToByteArray())!!.keys)
        // An installed stanza still needs every field, and a name still appears only once.
        assertNull(parseDpkgStatus("Package: a\nStatus: install ok installed\nArchitecture: arm64\n\n".encodeToByteArray()))
        assertNull(parseDpkgStatus((text + "Package: kept\nStatus: install ok installed\nArchitecture: arm64\nVersion: 2\n").encodeToByteArray()))
        // A not-installed stanza does not count as a duplicate of an installed one.
        assertEquals(
            setOf("kept"),
            parseDpkgStatus((text + "Package: kept\nStatus: purge ok not-installed\n").encodeToByteArray())!!.keys,
        )
    }

    // --- resolver

    @Test
    fun removingAPackageTakesItsOwnDependenciesAndEstimatesTheSpace() {
        val result = resolved(listOf("jq"), jq, requestedList = setOf("jq"))
        assertEquals(listOf(RemovedPackage("jq", "1.7.1-6")), result.requested)
        assertEquals(listOf(RemovedPackage("libjq1", "1.7.1-6"), RemovedPackage("libonig5", "6.9.9-1+b1")), result.alsoRemoved)
        assertEquals((100L + 400 + 600) * 1024, result.freedBytes)
    }

    @Test
    fun aDependencyAnotherPackageStillNeedsStays() {
        val installed = jq + ("foo" to entry(depends = "libonig5"))
        assertEquals(setOf("libjq1"), resolved(listOf("jq"), installed, requestedList = setOf("jq", "foo")).also)
        // The other package keeps it whether or not the owner asked for it by name.
        assertEquals(setOf("libjq1"), resolved(listOf("jq"), installed, requestedList = setOf("jq")).also)
    }

    @Test
    fun aPackageTheOwnerAskedForIsNeverAnOrphan() {
        assertEquals(setOf("libjq1"), resolved(listOf("jq"), jq, requestedList = setOf("jq", "libonig5")).also)
    }

    @Test
    fun reverseDependentsAreRemovedWithWhatTheyNeed() {
        val installed = mapOf("nodejs" to entry("20.19.2"), "npm" to entry("9.2.0", depends = "nodejs (>= 18)"))
        assertEquals(setOf("npm"), resolved(listOf("nodejs"), installed).also)
        // A dependent of a dependent goes too.
        val chained = installed + ("node-tool" to entry(depends = "npm"))
        assertEquals(setOf("npm", "node-tool"), resolved(listOf("nodejs"), chained).also)
    }

    @Test
    fun alternativesMatchByNameAndKeepWhateverMightBeNeeded() {
        val installed = mapOf(
            "app" to entry(depends = "mawk | gawk"),
            "mawk" to entry(),
            "gawk" to entry(),
        )
        // Another alternative still satisfies app, so app stays.
        assertEquals(emptySet<String>(), resolved(listOf("gawk"), installed, requestedList = setOf("app")).also)
        // With both alternatives gone, app goes.
        assertEquals(setOf("app"), resolved(listOf("gawk", "mawk"), installed).also)
        // Removing app: both alternatives are in its closure and nothing else needs them.
        assertEquals(setOf("mawk", "gawk"), resolved(listOf("app"), installed).also)
        // A package that stays and names either alternative keeps both.
        val shared = installed + ("other" to entry(depends = "gawk | mawk"))
        assertEquals(emptySet<String>(), resolved(listOf("app"), shared, requestedList = setOf("other")).also)
    }

    @Test
    fun providesSatisfyADependencyByName() {
        val installed = mapOf(
            "script" to entry(depends = "awk"),
            "mawk" to entry(provides = "awk"),
        )
        assertEquals(setOf("script"), resolved(listOf("mawk"), installed).also)
        // Another provider keeps the dependent.
        val twoProviders = installed + ("gawk" to entry(provides = "awk (= 5.2)"))
        assertEquals(emptySet<String>(), resolved(listOf("mawk"), twoProviders, requestedList = setOf("script", "gawk")).also)
        // The provider is an orphan of the dependent it served.
        assertEquals(setOf("mawk"), resolved(listOf("script"), installed).also)
    }

    @Test
    fun preDependsCountLikeDepends() {
        val installed = mapOf("yy" to entry(preDepends = "zz"), "zz" to entry())
        assertEquals(setOf("yy"), resolved(listOf("zz"), installed).also)
        assertEquals(setOf("zz"), resolved(listOf("yy"), installed).also)
    }

    @Test
    fun aDependencyCycleOnlyTheRemovedSetReachedGoesWithIt() {
        val installed = mapOf(
            "app" to entry(depends = "libp"),
            "libp" to entry(depends = "libq"),
            "libq" to entry(depends = "libp"),
        )
        assertEquals(setOf("libp", "libq"), resolved(listOf("app"), installed).also)
        // When the owner asked for libp, it stays, and libq stays because libp needs it.
        assertEquals(emptySet<String>(), resolved(listOf("app"), installed, requestedList = setOf("libp")).also)
    }

    @Test
    fun aClauseThatWasAlreadyUnsatisfiedPullsNothingIn() {
        val installed = jq + ("broken" to entry(depends = "not-installed-anywhere"))
        assertEquals(setOf("libjq1", "libonig5"), resolved(listOf("jq"), installed, requestedList = setOf("broken")).also)
    }

    @Test
    fun protectedPackagesAreNeverRemoved() {
        // Base list, Essential: yes and Priority: required are protected; orphans never include them.
        assertTrue(rejected(listOf("zlib1g")).contains("base system"))
        assertTrue(rejected(listOf("coreutils")).contains("base system"))
        assertTrue(rejected(listOf("libc6")).contains("base system"))
        val extra = mapOf("tool" to entry(essential = true), "lib" to entry(priority = "required"))
        assertTrue(rejected(listOf("tool"), extra).contains("tool"))
        assertTrue(rejected(listOf("lib"), extra).contains("lib"))
        // jq's dependencies include libc6, which stays.
        assertTrue("libc6" !in resolved(listOf("jq"), jq).all)
    }

    @Test
    fun aRemovalThatWouldForceAProtectedPackageOutIsRefused() {
        val installed = mapOf("libuser" to entry())
        val withDependent = base + ("zlib1g" to entry(depends = "libc6, libuser")) + installed
        val result = resolveRemoval(listOf("libuser"), withDependent, baseNames, emptySet())
        val reason = (result as RemovalResolution.Rejected).reason
        assertTrue(reason, "zlib1g" in reason && "base system" in reason)
    }

    @Test
    fun missingOrUnknownPackagesAndAnUnknownBaseAreRefused() {
        assertTrue(rejected(listOf("zzz")).contains("not installed"))
        // A package left with only its configuration files is not installed.
        assertTrue(rejected(listOf("old"), mapOf("old" to entry(status = "deinstall ok config-files"))).contains("not installed"))
        // Without a base list nothing is assumed unprotected: every removal is refused.
        val reason = rejected(listOf("jq"), jq, protected = null)
        assertTrue(reason, "base system" in reason)
    }

    // --- result check

    @Test
    fun theDpkgResultMustBeExactlyBeforeWithoutTheSet() {
        val before = base + jq
        val set = setOf("jq", "libjq1", "libonig5")
        assertNull(removalMismatch(before, set, base))
        assertNotEquals(null, removalMismatch(before, set, base + ("libonig5" to jq.getValue("libonig5"))))
        assertNotEquals(null, removalMismatch(before, set, base - "zlib1g"))
        assertNotEquals(null, removalMismatch(before, set, base + ("new" to entry())))
        assertNotEquals(null, removalMismatch(before, set, base + ("bash" to entry("9"))))
        assertNotEquals(null, removalMismatch(before, set, base + ("zlib1g" to entry("1:1.3.dfsg-3", status = "install ok half-configured"))))
    }

    // --- stored plan

    @Test
    fun theRemovalDigestCoversEveryBoundField() {
        val sha = "a".repeat(64)
        fun plan(
            scope: WorkspaceScope = WorkspaceScope.Project("w", "p"), state: String = sha,
            requested: List<RemovedPackage> = listOf(RemovedPackage("jq", "1.7")),
            also: List<RemovedPackage> = listOf(RemovedPackage("libjq1", "1.7")), freed: Long = 10,
        ) = RemovalPlan(scope, "debian-x", "b".repeat(64), state, requested, also, freed)
        val base = plan()
        assertEquals(base.digest, RemovalPlan.fromJson(base.toJson()).digest)
        assertEquals(listOf("jq", "libjq1"), base.names)
        assertEquals("jq 1.7", base.requestedLines)
        assertEquals("libjq1 1.7", base.alsoRemovedLines)
        assertEquals("none", plan(also = emptyList()).alsoRemovedLines)
        val chatPlan = plan(scope = WorkspaceScope.ChatScratch("w"))
        assertEquals(WorkspaceScope.ChatScratch("w"), RemovalPlan.fromJson(chatPlan.toJson()).scope)
        for (changed in listOf(
            plan(scope = WorkspaceScope.Project("w", "q")), chatPlan, plan(scope = WorkspaceScope.ChatScratch("x")), plan(state = "c".repeat(64)), plan(requested = listOf(RemovedPackage("jq", "1.8"))),
            plan(also = emptyList()), plan(freed = 11),
        )) assertNotEquals(base.digest, changed.digest)
        for (tampered in listOf(
            base.toJson().replace("\"freedBytes\":10", "\"freedBytes\":9"), base.toJson().replace("libjq1", "libjq2"),
            chatPlan.toJson().replace("\"conversationId\":\"w\"", "\"conversationId\":\"x\""),
            // A removal plan from before 6.17 (format 1) is refused: plan again.
            base.toJson().replace("\"format\":2", "\"format\":1"),
        )) {
            try {
                RemovalPlan.fromJson(tampered)
                fail("An altered plan was accepted")
            } catch (_: IllegalArgumentException) {
            }
        }
        // A package cannot be both requested and also removed, and a name that reads as an option is refused.
        for (bad in listOf<() -> Unit>(
            { plan(also = listOf(RemovedPackage("jq", "1.7"))) },
            { RemovedPackage("-oFoo", "1") },
        )) {
            try {
                bad()
                fail("An invalid plan was accepted")
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}
