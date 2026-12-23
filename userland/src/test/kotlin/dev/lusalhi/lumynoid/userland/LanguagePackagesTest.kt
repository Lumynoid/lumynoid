package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.WorkspaceScope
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
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE

/**
 * Story 6.18: pip and npm packages per workspace or global (AD-28), with a fake guest that does on the host what pip and npm do
 * in PRoot. The pure parsers are tested on their own; the tools cover every row of the story's matrix.
 */
class LanguagePackagesTest {
    @get:Rule val files = TemporaryFolder()

    private val spec = RootfsSpec(
        "debian-trixie-minbase-20261121-r1",
        "lumynoid-rootfs-debian-trixie-minbase-20261121-r1-arm64.tar.gz",
        31_598_273L,
        "9abe69af1d07826ba8c6b9c9dcd6e380eaf7926891b37117f10026778faf1407",
    )
    private val sha = "a".repeat(64)
    private val integrity = "sha512-" + "A".repeat(86) + "=="

    private val base: Path get() = files.root.toPath()
    private val env: Path get() = base.resolve("package-env")
    private val sharedRoot: Path get() = env.resolve("root")
    private val workspaces: Path get() = base.resolve("workspaces")
    private val chats: Path get() = base.resolve("chat-workspaces")
    private val site: Path get() = sharedRoot.resolve("usr/local/lib/python3.13/dist-packages")
    private val globalNpm: Path get() = sharedRoot.resolve(GLOBAL_NPM_DIR)

    private class Call(val argv: List<String>, val cwd: String, val root: Path, val binds: Map<String, String>, val environment: Map<String, String>)

    private val calls = mutableListOf<Call>()

    /** What PyPI answers: name to version and requirements. */
    private val pypi = mutableMapOf(
        "requests" to ("2.32.3" to listOf("urllib3", "idna")),
        "urllib3" to ("2.8.0" to emptyList()),
        "idna" to ("3.10" to emptyList()),
        "six" to ("1.17.0" to emptyList()),
        "pycowsay" to ("0.0.0.2" to emptyList()),
        "pyfiglet" to ("1.0.2" to emptyList()),
    )

    /** What the npm registry answers: name to version, dependencies and bin. */
    private val registry = mutableMapOf(
        "cowsay" to Triple("1.6.0", listOf("get-stdin"), "cowsay"),
        "get-stdin" to Triple("8.0.0", emptyList(), null),
        "is-number" to Triple("7.0.0", emptyList(), null),
    )
    /** Packages whose wheel brings a launcher in `bin/`. */
    private val clis = mapOf("pycowsay" to "pycowsay", "pyfiglet" to "pyfiglet")
    private var wheelHost = "files.pythonhosted.org"
    private var tarballHost = "registry.npmjs.org"
    private var pipResult: ProcessResult? = null
    private var pipWritesOutside = false
    private var pipWritesStatus = false
    private var blockInstall: CompletableDeferred<Unit>? = null

    private fun plans(): PackagePlans = PackagePlans(
        WorkspaceDirectories(workspaces, base.resolve("package-plans"), chats),
        env,
        GlibcEnvironment(RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { }, UserlandProcesses(Path.of("/nonexistent"))), "https://example.invalid/x"),
        { _, argv, _, root, _ -> if (argv.first() == "/usr/bin/dpkg") purge(checkNotNull(root), argv.drop(2)) else error("apt must not run: $argv") },
        { it },
        ShellGuest { _, argv, cwd, root, binds, environment, _ ->
            calls += Call(argv, cwd, root, binds, environment)
            ProcessResult.Exited(0, "ran\n")
        },
        languageGuest = ShellGuest { _, argv, cwd, root, binds, environment, _ ->
            calls += Call(argv, cwd, root, binds, environment)
            fake(argv, cwd, root, binds)
        },
    )

    // --- the fake guest: pip and npm as they behave in a Debian trixie container (story 6.18's probes)

    private fun host(guest: String, root: Path, binds: Map<String, String>): Path {
        val bind = binds.entries.filter { guest == it.value || guest.startsWith(it.value + "/") }.maxByOrNull { it.value.length }
        return if (bind == null) root.resolve(guest.removePrefix("/")) else Path.of(bind.key).resolve(guest.removePrefix(bind.value).removePrefix("/"))
    }

    private suspend fun fake(argv: List<String>, cwd: String, root: Path, binds: Map<String, String>): ProcessResult {
        val tmp = host("/tmp", root, binds)
        if (argv.take(4) == LanguageOperations.PIP) {
            val args = argv.drop(4)
            pipResult?.let { return it }
            return when {
                "--dry-run" in args -> pipDryRun(args, tmp, root)
                args.first() == "install" -> {
                    blockInstall?.let { it.complete(Unit); awaitCancellation() }
                    val target = args.indexOf("--target").takeIf { it >= 0 }?.let { host(args[it + 1], root, binds) }
                    // pip --target installs into a temporary folder, then replaces each top-level entry of the target whole.
                    val destination = if (target == null) root.resolve("usr/local/lib/python3.13/dist-packages") else Files.createTempDirectory(tmp, "pip-")
                    for (line in Files.readAllLines(tmp.resolve("requirements.txt"))) {
                        val name = line.substringBefore(" @ ")
                        val url = line.substringAfter(" @ ").substringBefore(' ')
                        assertTrue(line, url.startsWith("https://") && url.endsWith("-py3-none-any.whl") && " --hash=sha256:" in line)
                        val version = url.substringAfterLast('/').removePrefix("$name-").substringBefore("-py3")
                        writeDist(destination, name, version, pypi[name]?.second.orEmpty())
                        clis[name]?.let { cli ->
                            Files.createDirectories(destination.resolve("bin"))
                            Files.write(destination.resolve("bin").resolve(cli), "#!/usr/bin/python3\n".toByteArray())
                        }
                    }
                    if (target != null) {
                        Files.createDirectories(target)
                        for (entry in Files.newDirectoryStream(destination).use { it.toList() }) {
                            forceDeleteTree(target.resolve(entry.fileName.toString()))
                            Files.move(entry, target.resolve(entry.fileName.toString()))
                        }
                    }
                    if (pipWritesOutside) Files.write(root.resolve("etc-evil"), byteArrayOf(1))
                    if (pipWritesStatus) Files.write(root.resolve("var/lib/dpkg/status"), Files.readAllBytes(root.resolve("var/lib/dpkg/status")) + "\n".toByteArray())
                    ProcessResult.Exited(0, "Successfully installed\n")
                }
                args.first() == "uninstall" -> {
                    val names = args.filter { !it.startsWith("-") && it != "uninstall" }
                    for (dist in globalPipSites(root).flatMap(::readPipDists)) if (dist.name in names) forceDeleteTree(dist.directory)
                    ProcessResult.Exited(0, "Successfully uninstalled\n")
                }
                else -> error("Unexpected pip call $argv")
            }
        }
        if (argv.first() == "/usr/bin/npm") {
            val project = host(cwd, root, binds)
            return when {
                "--package-lock-only" in argv -> npmResolve(argv.filter { !it.startsWith("-") && it != "install" }.drop(1), project)
                argv[1] == "ci" -> {
                    blockInstall?.let { it.complete(Unit); awaitCancellation() }
                    npmCi(project)
                }
                else -> error("Unexpected npm call $argv")
            }
        }
        error("Unexpected guest call $argv")
    }

    private fun pipDryRun(args: List<String>, tmp: Path, root: Path): ProcessResult {
        val requested = args.drop(args.indexOf("--index-url") + 2).filter { !it.startsWith("-") }.let { rest ->
            // `--target /tmp/target` comes before the specs.
            if ("--target" in args) rest.drop(1) else rest
        }
        val installed = if ("--target" in args) emptyMap() else globalPipSites(root).flatMap(::readPipDists).associate { it.name to it.version }
        val install = mutableListOf<JsonObject>()
        val seen = mutableSetOf<String>()
        fun add(name: String, wanted: Boolean) {
            if (!seen.add(name)) return
            val (version, requires) = pypi[name] ?: return
            if (installed[name] == version) return
            install += buildJsonObject {
                put("download_info", buildJsonObject {
                    put("url", "https://$wheelHost/packages/aa/bb/$name-$version-py3-none-any.whl")
                    put("archive_info", buildJsonObject { put("hashes", buildJsonObject { put("sha256", sha256Hex("$name $version".toByteArray())) }) })
                })
                put("is_direct", false)
                put("requested", wanted)
                put("metadata", buildJsonObject { put("name", name); put("version", version) })
            }
            requires.forEach { add(it, false) }
        }
        for (spec in requested) {
            val name = spec.substringBefore("==")
            if (name !in pypi) return ProcessResult.Exited(1, "ERROR: No matching distribution found for $spec\n")
            add(name, true)
        }
        Files.write(tmp.resolve("report.json"), buildJsonObject { put("version", "1"); put("install", JsonArray(install)) }.toString().toByteArray())
        return ProcessResult.Exited(0, "")
    }

    private fun writeDist(site: Path, name: String, version: String, requires: List<String>) {
        val folder = Files.createDirectories(site.resolve("${name.replace('-', '_')}-$version.dist-info"))
        Files.write(folder.resolve("METADATA"), ("Metadata-Version: 2.1\nName: $name\nVersion: $version\n" + requires.joinToString("") { "Requires-Dist: $it>=1\n" } + "Requires-Dist: extra-thing; extra == \"x\"\n\nBody\n").toByteArray())
        Files.write(folder.resolve("RECORD"), "$name/__init__.py,sha256=x,100\n${folder.fileName}/METADATA,,\n".toByteArray())
        Files.createDirectories(site.resolve(name.replace('-', '_')))
        Files.write(site.resolve(name.replace('-', '_')).resolve("__init__.py"), version.toByteArray())
    }

    private fun npmResolve(specs: List<String>, project: Path): ProcessResult {
        val manifest = Json.parseToJsonElement(Files.readString(project.resolve("package.json"))).jsonObject
        val dependencies = (manifest["dependencies"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty().toMutableMap()
        for (spec in specs) {
            val name = spec.substringBeforeLast('@').ifEmpty { spec }
            val (version) = registry[name] ?: return ProcessResult.Exited(1, "npm ERR! code E404\n")
            dependencies[name] = version
        }
        Files.write(project.resolve("package.json"), npmManifest(dependencies).toByteArray())
        Files.write(project.resolve("package-lock.json"), lockfile(dependencies).toByteArray())
        return ProcessResult.Exited(0, "up to date\n")
    }

    /** A lockfile v3 with every dependency hoisted to the top, as npm does when nothing conflicts. */
    private fun lockfile(roots: Map<String, String>): String {
        val all = sortedSetOf<String>()
        fun walk(name: String) {
            if (all.add(name)) registry.getValue(name).second.forEach(::walk)
        }
        roots.keys.forEach(::walk)
        return buildJsonObject {
            put("name", "lumynoid-packages")
            put("lockfileVersion", 3)
            put("requires", true)
            put("packages", buildJsonObject {
                put("", buildJsonObject {
                    put("name", "lumynoid-packages")
                    put("dependencies", buildJsonObject { roots.toSortedMap().forEach { (n, v) -> put(n, v) } })
                })
                for (name in all) {
                    val (version, deps, bin) = registry.getValue(name)
                    put("node_modules/$name", buildJsonObject {
                        put("version", version)
                        put("resolved", "https://$tarballHost/$name/-/$name-$version.tgz")
                        put("integrity", integrity)
                        if (deps.isNotEmpty()) put("dependencies", buildJsonObject { deps.forEach { put(it, "^1") } })
                        if (bin != null) put("bin", buildJsonObject { put(bin, "cli.js") })
                    })
                }
            })
        }.toString()
    }

    private fun npmCi(project: Path): ProcessResult {
        val lock = NpmLock.parse(Files.readString(project.resolve("package-lock.json")), PackageRegistries.DEFAULT)
        forceDeleteTree(project.resolve("node_modules"))
        for (entry in lock.entries.values) {
            val folder = Files.createDirectories(project.resolve(entry.path))
            val bin = registry[entry.name]?.third
            Files.write(folder.resolve("package.json"), buildJsonObject {
                put("name", entry.name)
                put("version", entry.version)
                if (bin != null) put("bin", buildJsonObject { put(bin, "cli.js") })
            }.toString().toByteArray())
            if (bin != null) {
                Files.write(folder.resolve("cli.js"), "#!/usr/bin/env node\n".toByteArray())
                val bins = Files.createDirectories(project.resolve("node_modules/.bin"))
                Files.createSymbolicLink(bins.resolve(bin), Path.of("../${entry.name}/cli.js"))
            }
        }
        Files.write(project.resolve("node_modules/.package-lock.json"), "{}".toByteArray())
        return ProcessResult.Exited(0, "added ${lock.entries.size} packages\n")
    }

    private fun purge(root: Path, names: List<String>): ProcessResult {
        val status = root.resolve("var/lib/dpkg/status")
        val stanzas = Files.readString(status).split("\n\n").filter { it.isNotBlank() }
            .filter { stanza -> stanza.lines().first().removePrefix("Package: ") !in names }
        Files.write(status, stanzas.joinToString("") { it.trim('\n') + "\n\n" }.toByteArray())
        return ProcessResult.Exited(0, "")
    }

    // --- fixture: the shared root with Debian's python3-pip and npm installed

    private fun stanza(name: String, depends: String? = null) =
        "Package: $name\nStatus: install ok installed\nPriority: optional\nArchitecture: arm64\nVersion: 1.0-1\n" +
            (depends?.let { "Depends: $it\n" } ?: "") + "\n"

    private fun installRoot(pip: Boolean = true, npm: Boolean = true) {
        Files.createDirectories(sharedRoot.resolve("tmp"))
        Files.createDirectories(sharedRoot.resolve("var/lib/dpkg"))
        Files.createDirectories(site)
        Files.createDirectories(sharedRoot.resolve("usr/bin"))
        Files.write(sharedRoot.resolve("usr/bin/python3"), "elf".toByteArray())
        Files.write(sharedRoot.resolve(PackagePlans.ROOT_MARKER), "${spec.version} ${spec.sha256}\n".toByteArray())
        Files.write(sharedRoot.resolve(PackagePlans.ROOT_BASE), "bash\n".toByteArray())
        val status = stanza("bash") + stanza("python3") + stanza("nodejs") +
            (if (pip) stanza("python3-pip", "python3") else "") + (if (npm) stanza("npm", "nodejs") else "")
        Files.write(sharedRoot.resolve("var/lib/dpkg/status"), status.toByteArray())
        Files.write(sharedRoot.resolve(PackagePlans.ROOT_REQUESTED), ((if (pip) "python3-pip\n" else "") + (if (npm) "npm\n" else "")).toByteArray())
    }

    private fun project(workspace: String = "workspace-a", project: String = "project-a") =
        ToolContext("task", "conversation", WorkspaceScope.Project(workspace, project))

    private fun chat(conversation: String = "chat-x") = ToolContext("task", conversation, WorkspaceScope.ChatScratch(conversation))

    private fun tool(plans: PackagePlans, name: String, context: ToolContext): Tool = plans.tools(context).single { it.name == name }

    private fun request(vararg names: String, ecosystem: String? = null, location: String? = null) = buildJsonObject {
        put("packages", JsonArray(names.map(::JsonPrimitive)))
        ecosystem?.let { put("ecosystem", it) }
        location?.let { put("location", it) }
    }

    private fun planArgs(digest: String) = buildJsonObject { put("plan", digest) }

    private fun <T> run(block: suspend () -> T): T = runBlocking { block() }

    private fun plan(plans: PackagePlans, context: ToolContext, args: JsonObject): ToolOutcome =
        run { tool(plans, "shell_package_plan", context).execute(args, context) }

    private fun planned(plans: PackagePlans, context: ToolContext, args: JsonObject): String {
        val outcome = plan(plans, context, args)
        assertEquals(outcome.output, true, outcome.succeeded)
        return checkNotNull(outcome.target)
    }

    private fun install(plans: PackagePlans, context: ToolContext, digest: String): ToolOutcome =
        run { tool(plans, "shell_package_install", context).execute(planArgs(digest), context) }

    private fun installed(plans: PackagePlans, context: ToolContext, args: JsonObject): ToolOutcome {
        val outcome = install(plans, context, planned(plans, context, args))
        assertEquals(outcome.output, true, outcome.succeeded)
        return outcome
    }

    private fun removalPlanned(plans: PackagePlans, context: ToolContext, args: JsonObject): String {
        val outcome = run { tool(plans, "shell_package_remove_plan", context).execute(args, context) }
        assertEquals(outcome.output, true, outcome.succeeded)
        return checkNotNull(outcome.target)
    }

    private fun remove(plans: PackagePlans, context: ToolContext, digest: String): ToolOutcome =
        run { tool(plans, "shell_package_remove", context).execute(planArgs(digest), context) }

    private fun pipPrefix(workspace: String) = workspaces.resolve(workspace).resolve(".lumynoid/pip")
    private fun chatPrefix(chat: String, ecosystem: String) = chats.resolve(chat).resolve("workspace/.lumynoid/$ecosystem")

    /** Every entry of a tree with its type and content, for byte-identical comparisons. */
    private fun snapshot(root: Path): Map<String, String> = Files.walk(root).use { paths ->
        paths.iterator().asSequence().toList().associate { path ->
            root.relativize(path).toString() to when {
                Files.isSymbolicLink(path) -> "link:" + Files.readSymbolicLink(path)
                Files.isDirectory(path, NOFOLLOW_LINKS) -> "dir"
                else -> "file:" + sha256Hex(Files.readAllBytes(path))
            }
        }
    }

    // --- pure: requests, parsers and digests

    @Test
    fun requestsAreCheckedPerEcosystemAndOnlyExactPinsAreAccepted() {
        installRoot()
        val plan = tool(plans(), "shell_package_plan", project())
        for (good in listOf(
            request("jq"), request("jq", ecosystem = "deb"), request("jq", ecosystem = "deb", location = "global"),
            request("requests", "Charset_Normalizer==3.4.0", "zope.interface", ecosystem = "pip", location = "workspace"),
            request("cowsay", "@types/node@20.1.0", "is-number@7.0.0", ecosystem = "npm", location = "global"),
        )) assertEquals(good.toString(), RiskAssessment.EGRESS, plan.assess(good))
        for (bad in listOf(
            request("jq", ecosystem = "deb", location = "workspace"), request("requests", ecosystem = "pip"),
            request("requests", ecosystem = "pip", location = "home"), request("x", ecosystem = "gem", location = "global"),
            request("requests>=2", ecosystem = "pip", location = "global"), request("requests[socks]", ecosystem = "pip", location = "global"),
            request("requests; python_version>'3'", ecosystem = "pip", location = "global"),
            request("https://example.com/x.whl", ecosystem = "pip", location = "global"), request("./local", ecosystem = "pip", location = "global"),
            request("requests", "requests==2.0", ecosystem = "pip", location = "global"),
            request("cowsay@^1.6.0", ecosystem = "npm", location = "global"), request("cowsay@latest", ecosystem = "npm", location = "global"),
            request("git+https://github.com/x/y", ecosystem = "npm", location = "global"), request("file:../x", ecosystem = "npm", location = "global"),
            request("alias@npm:cowsay@1.0.0", ecosystem = "npm", location = "global"), request("Cowsay", ecosystem = "npm", location = "global"),
            request("-oFoo", ecosystem = "pip", location = "global"),
            buildJsonObject { put("packages", JsonArray(listOf(JsonPrimitive("jq")))); put("extra", true) },
        )) assertEquals(bad.toString(), RiskAssessment.DENIED, plan.assess(bad))
        val removal = tool(plans(), "shell_package_remove_plan", project())
        assertEquals(RiskAssessment.READ_ONLY, removal.assess(request("requests", ecosystem = "pip", location = "global")))
        assertEquals(RiskAssessment.READ_ONLY, removal.assess(request("cowsay", ecosystem = "npm")))
        assertEquals(RiskAssessment.READ_ONLY, removal.assess(request("jq", location = "global")))
        // Workspace packages go with their project or chat; versions are refused.
        for (bad in listOf(
            request("requests", ecosystem = "pip", location = "workspace"), request("requests==2.0", ecosystem = "pip"),
            request("jq", location = "workspace"),
        )) assertEquals(bad.toString(), RiskAssessment.DENIED, removal.assess(bad))
        // A refused location tells the model what to change, so it does not repeat the same call.
        assertTrue(plan.deniedText(request("jq", location = "workspace"))!!.contains("without location"))
        assertTrue(plan.deniedText(request("requests", ecosystem = "pip"))!!.contains("need a location"))
        assertEquals(null, plan.deniedText(request("Cowsay", ecosystem = "npm", location = "global")))
    }

    @Test
    fun thePipReportBecomesPinnedWheelsAndAnythingUnverifiableIsRefused() {
        fun item(name: String, version: String, requested: Boolean, url: String = "https://files.pythonhosted.org/p/$name-$version-py3-none-any.whl", extra: String = "") =
            """{"download_info":{"url":"$url","archive_info":{"hashes":{"sha256":"$sha"}}$extra},"is_direct":false,"requested":$requested,"metadata":{"name":"$name","version":"$version"}}"""
        fun report(vararg items: String) = """{"version":"1","install":[${items.joinToString(",")}]}"""
        val specs = listOf(LanguageSpec(Ecosystem.PIP, "Requests", "2.32.3"))
        val ok = resolvePipReport(specs, report(item("requests", "2.32.3", true), item("charset_normalizer", "3.5.3", false)), PackageRegistries.DEFAULT)
        val resolved = (ok as LanguageResolution.Resolved).packages
        assertEquals(listOf("requests 2.32.3", "charset-normalizer 3.5.3"), resolved.map { it.toString() })
        assertTrue(resolved.all { it.hash == sha && it.size == null })

        for ((bad, reason) in listOf(
            report(item("requests", "2.32.3", true, url = "https://evil.example/requests-2.32.3-py3-none-any.whl")) to "outside PyPI",
            report(item("requests", "2.32.3", true, url = "https://files.pythonhosted.org/p/requests-2.32.3.tar.gz")) to "outside PyPI",
            report(item("requests", "2.32.3", true, url = "http://files.pythonhosted.org/p/requests-2.32.3-py3-none-any.whl")) to "outside PyPI",
            report(item("requests", "2.32.3", true, extra = ""","vcs_info":{"vcs":"git"}""")) to "version-control",
            report(item("requests", "2.31.0", true)) to "not 2.32.3",
            report(item("requests", "2.32.3", false)) to "requested",
            report(item("requests", "2.32.3", true), item("requests", "2.32.3", true)) to "twice",
            report() to "Nothing to plan",
            "not json" to "cannot read",
        )) {
            val result = resolvePipReport(specs, bad, PackageRegistries.DEFAULT)
            assertTrue(bad, result is LanguageResolution.Rejected && reason in result.reason)
        }
        // A test registry is only what the override names.
        val local = PackageRegistries(pipIndex = "http://127.0.0.1:8080/simple", pipOrigins = setOf("http://127.0.0.1:8080"))
        assertTrue(resolvePipReport(specs, report(item("requests", "2.32.3", true, url = "http://127.0.0.1:8080/w/requests-2.32.3-py3-none-any.whl")), local) is LanguageResolution.Resolved)
        assertTrue(resolvePipReport(specs, report(item("requests", "2.32.3", true)), local) is LanguageResolution.Rejected)
        assertTrue("arm64" in pipFailureReason("ERROR: No matching distribution found for pycrypto\n"))
    }

    @Test
    fun theNpmLockfileIsVerifiedEntryByEntry() {
        val lock = lockfile(mapOf("cowsay" to "1.6.0"))
        val manifest = npmManifest(mapOf("cowsay" to "1.6.0"))
        val specs = listOf(LanguageSpec(Ecosystem.NPM, "cowsay", null))
        val ok = resolveNpmLock(specs, manifest, lock, null, PackageRegistries.DEFAULT) as LanguageResolution.Resolved
        assertEquals(listOf("cowsay 1.6.0", "get-stdin 8.0.0"), ok.packages.map { it.toString() })
        assertTrue(ok.packages.all { it.hash == integrity })

        fun withEntry(edit: (JsonObject) -> JsonObject): String {
            val root = Json.parseToJsonElement(lock).jsonObject
            val packages = root.getValue("packages").jsonObject
            val entry = packages.getValue("node_modules/get-stdin").jsonObject
            return JsonObject(root + ("packages" to JsonObject(packages + ("node_modules/get-stdin" to edit(entry))))).toString()
        }
        for ((bad, reason) in listOf(
            withEntry { JsonObject(it + ("resolved" to JsonPrimitive("https://evil.example/get-stdin/-/get-stdin-8.0.0.tgz"))) } to "outside the npm registry",
            withEntry { JsonObject(it + ("resolved" to JsonPrimitive("git+ssh://git@github.com/x/y.git"))) } to "outside the npm registry",
            withEntry { JsonObject(it + ("resolved" to JsonPrimitive("https://registry.npmjs.org/other/-/other-8.0.0.tgz"))) } to "outside the npm registry",
            withEntry { JsonObject(it - "integrity") } to "integrity",
            withEntry { JsonObject(it + ("integrity" to JsonPrimitive("sha1-abc"))) } to "sha512",
            withEntry { JsonObject(it + ("link" to JsonPrimitive(true))) } to "link",
            withEntry { JsonObject(it + ("name" to JsonPrimitive("other"))) } to "alias",
            lock.replace("\"lockfileVersion\":3", "\"lockfileVersion\":2") to "version",
        )) {
            val result = resolveNpmLock(specs, manifest, bad, null, PackageRegistries.DEFAULT)
            assertTrue(bad, result is LanguageResolution.Rejected && reason in result.reason)
        }
        val mismatch = resolveNpmLock(specs, npmManifest(mapOf("cowsay" to "1.5.0")), lock, null, PackageRegistries.DEFAULT)
        assertTrue(mismatch is LanguageResolution.Rejected)
        val already = resolveNpmLock(specs, manifest, lock, lock, PackageRegistries.DEFAULT)
        assertTrue((already as LanguageResolution.Rejected).reason.startsWith("Already installed"))
        val wrongPin = resolveNpmLock(listOf(LanguageSpec(Ecosystem.NPM, "cowsay", "1.5.0")), manifest, lock, null, PackageRegistries.DEFAULT)
        assertTrue(wrongPin is LanguageResolution.Rejected)
    }

    @Test
    fun npmRemovalFollowsNodeLookupAndKeepsWhatAnotherRootNeeds() {
        registry["yargs"] = Triple("15.4.1", listOf("get-stdin", "string-width"), null)
        registry["string-width"] = Triple("4.2.3", emptyList(), null)
        val lock = NpmLock.parse(lockfile(mapOf("cowsay" to "1.6.0", "yargs" to "15.4.1")), PackageRegistries.DEFAULT)
        val removal = resolveNpmRemoval(listOf("yargs"), lock) as NpmRemovalResolution.Resolved
        assertEquals(listOf("yargs 15.4.1"), removal.requested.map { it.toString() })
        // get-stdin stays: cowsay still needs it.
        assertEquals(listOf("string-width 4.2.3"), removal.alsoRemoved.map { it.toString() })
        assertEquals(listOf("node_modules/string-width", "node_modules/yargs"), removal.removedPaths)
        val after = NpmLock.parse(removal.lockfile, PackageRegistries.DEFAULT)
        assertEquals(mapOf("cowsay" to "1.6.0"), after.rootDependencies)
        assertEquals(setOf("node_modules/cowsay", "node_modules/get-stdin"), after.entries.keys)
        assertEquals(mapOf("cowsay" to "1.6.0"), npmManifestDependencies(removal.manifest))
        assertTrue(resolveNpmRemoval(listOf("get-stdin"), lock) is NpmRemovalResolution.Rejected)
        // A requested root that another root still needs is refused at plan time, not at removal.
        val shared = NpmLock.parse(lockfile(mapOf("cowsay" to "1.6.0", "get-stdin" to "8.0.0")), PackageRegistries.DEFAULT)
        val needed = resolveNpmRemoval(listOf("get-stdin"), shared)
        assertTrue(needed.toString(), needed is NpmRemovalResolution.Rejected && "get-stdin is needed by another npm package" in needed.reason)
        assertTrue(resolveNpmRemoval(listOf("cowsay", "get-stdin"), shared) is NpmRemovalResolution.Resolved)

        // A nested copy belongs to its parent; Node looks in the nearest node_modules first.
        val nested = Json.parseToJsonElement(lockfile(mapOf("cowsay" to "1.6.0"))).jsonObject.let { root ->
            val packages = root.getValue("packages").jsonObject
            JsonObject(root + ("packages" to JsonObject(packages + ("node_modules/cowsay/node_modules/get-stdin" to packages.getValue("node_modules/get-stdin")))))
        }
        val nestedLock = NpmLock.parse(nested.toString(), PackageRegistries.DEFAULT)
        assertEquals("node_modules/cowsay/node_modules/get-stdin", nestedLock.lookup("node_modules/cowsay", "get-stdin"))
        val all = resolveNpmRemoval(listOf("cowsay"), nestedLock) as NpmRemovalResolution.Resolved
        assertEquals(listOf("cowsay/node_modules/get-stdin 8.0.0", "get-stdin 8.0.0"), all.alsoRemoved.map { it.toString() })
    }

    @Test
    fun pipRemovalTakesDependenciesNoRemainingRequestedPackageNeedsAndReverseDependents() {
        val site = Files.createDirectories(base.resolve("site"))
        writeDist(site, "requests", "2.32.3", listOf("urllib3", "idna"))
        writeDist(site, "urllib3", "2.8.0", emptyList())
        writeDist(site, "idna", "3.10", emptyList())
        writeDist(site, "httpx", "0.28.0", listOf("idna"))
        val dists = readPipDists(site)
        assertEquals(setOf("urllib3", "idna"), dists.single { it.name == "requests" }.requires)
        val removal = resolvePipRemoval(listOf("requests"), dists, setOf("requests", "httpx")) as RemovalResolution.Resolved
        // idna stays for httpx; urllib3 goes.
        assertEquals(listOf("urllib3 2.8.0"), removal.alsoRemoved.map { it.toString() })
        assertTrue(removal.freedBytes > 0)
        val reverse = resolvePipRemoval(listOf("idna"), dists, setOf("requests", "httpx")) as RemovalResolution.Resolved
        assertEquals(listOf("httpx", "requests", "urllib3"), reverse.alsoRemoved.map { it.name })
        assertTrue(resolvePipRemoval(listOf("flask"), dists, emptySet()) is RemovalResolution.Rejected)
    }

    @Test
    fun theStateDigestCoversDpkgGlobalPipAndGlobalNpmButNotTheWorkspace() {
        installRoot()
        val first = checkNotNull(environmentStateOf(sharedRoot))
        writeDist(site, "six", "1.17.0", emptyList())
        val withPip = checkNotNull(environmentStateOf(sharedRoot))
        assertNotEquals(first, withPip)
        Files.createDirectories(globalNpm)
        Files.write(globalNpm.resolve("package-lock.json"), "{}".toByteArray())
        assertNotEquals(withPip, environmentStateOf(sharedRoot))
        val withNpm = environmentStateOf(sharedRoot)
        Files.createDirectories(sharedRoot.resolve("tmp/x"))
        assertEquals(withNpm, environmentStateOf(sharedRoot))
        Files.delete(sharedRoot.resolve("var/lib/dpkg/status"))
        assertNull(environmentStateOf(sharedRoot))
    }

    @Test
    fun aLanguagePlanDigestCoversEcosystemLocationResolutionAndLockfile() {
        val scope = WorkspaceScope.Project("w", "p")
        val wheel = ResolvedPackage("six", "1.17.0", "https://files.pythonhosted.org/p/six-1.17.0-py3-none-any.whl", sha, null)
        fun pip(location: PackageLocation = PackageLocation.GLOBAL, packages: List<ResolvedPackage> = listOf(wheel), requested: String = "six") =
            PackagePlan(scope, spec.version, spec.sha256, sha, listOf(requested), emptyList(), Ecosystem.PIP, location, packages)
        val global = pip()
        assertEquals(global.digest, PackagePlan.fromJson(global.toJson()).digest)
        for (changed in listOf(
            pip(PackageLocation.WORKSPACE), pip(packages = listOf(wheel.copy(hash = "b".repeat(64)))), pip(requested = "six==1.17.0"),
            pip(packages = listOf(wheel.copy(version = "1.16.0", url = wheel.url.replace("1.17.0", "1.16.0")))),
        )) assertNotEquals(global.digest, changed.digest)
        val lock = lockfile(mapOf("cowsay" to "1.6.0"))
        fun npm(location: PackageLocation = PackageLocation.GLOBAL, lockText: String = lock, prefix: String? = null) = PackagePlan(
            scope, spec.version, spec.sha256, sha, listOf("cowsay"), emptyList(), Ecosystem.NPM, location,
            npmManifest = npmManifest(mapOf("cowsay" to "1.6.0")), npmLockfile = lockText, prefixStateSha256 = prefix,
        )
        val npm = npm()
        assertEquals(listOf("cowsay 1.6.0", "get-stdin 8.0.0"), npm.resolved.map { it.toString() })
        assertEquals(npm.digest, PackagePlan.fromJson(npm.toJson()).digest)
        assertNotEquals(npm.digest, npm(PackageLocation.WORKSPACE, prefix = sha).digest)
        assertNotEquals(npm.digest, npm(lockText = lock.replace("\"requires\":true", "\"requires\":false")).digest)
        for (bad in listOf<() -> Unit>(
            { pip(packages = listOf(wheel.copy(url = "https://evil.example/six-1.17.0-py3-none-any.whl"))) },
            { PackagePlan(scope, spec.version, spec.sha256, sha, listOf("six"), emptyList(), Ecosystem.PIP, null, listOf(wheel)) },
            { npm(PackageLocation.WORKSPACE) },
            { PackagePlan.fromJson(global.toJson().replace("\"format\":4", "\"format\":3")) },
            { PackagePlan.fromJson(global.toJson().replace("1.17.0", "1.16.0")) },
            { PackagePlan.fromJson(npm.toJson().replace("8.0.0", "8.0.1")) },
        )) {
            try {
                bad()
                fail("An invalid plan was accepted")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    // --- the matrix

    @Test
    fun workspacePipIsOnlyInThatProjectAndADeclinedCardWritesNothing() {
        installRoot()
        val plans = plans()
        val args = request("requests", ecosystem = "pip", location = "workspace")
        val planTool = tool(plans, "shell_package_plan", project())
        // Decline: only assess and describe run. Nothing is contacted or written.
        assertEquals(RiskAssessment.EGRESS, planTool.assess(args))
        val card = planTool.describe(args)
        assertEquals(PackagePlans.CARD_PLAN_REGISTRY, card.key)
        assertEquals(PACKAGE_LOCATION_PROJECT, card.args.getValue("location").content)
        assertEquals("pip", card.args.getValue("ecosystem").content)
        assertEquals("pypi.org, files.pythonhosted.org", card.args.getValue("registry").content)
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(workspaces))
        val stateBefore = environmentStateOf(sharedRoot)

        val digest = planned(plans, project(), args)
        val dryRun = calls.single()
        assertTrue("--target" in dryRun.argv && "--break-system-packages" !in dryRun.argv && "--only-binary=:all:" in dryRun.argv)
        assertEquals(sharedRoot, dryRun.root)
        assertEquals("/tmp", dryRun.binds.values.single())
        assertFalse("PIP_BREAK_SYSTEM_PACKAGES" in dryRun.environment)
        // The install card shows everything from the stored plan.
        val installTool = tool(plans, "shell_package_install", project())
        assertEquals(RiskAssessment.PERSISTENT, installTool.assess(planArgs(digest)))
        val installCard = installTool.describe(planArgs(digest))
        assertEquals(PackagePlans.CARD_INSTALL_WORKSPACE, installCard.key)
        assertEquals("requests 2.32.3", installCard.args.getValue("packages").content)
        assertEquals("idna 3.10\nurllib3 2.8.0", installCard.args.getValue("dependencies").content)
        assertEquals("3", installCard.args.getValue("resolvedCount").content)
        assertEquals("files.pythonhosted.org", installCard.args.getValue("registry").content)
        assertEquals(PACKAGE_LOCATION_PROJECT, installCard.args.getValue("location").content)
        assertFalse("sizeBytes" in installCard.args)
        assertFalse(Files.exists(pipPrefix("workspace-a")))

        val outcome = install(plans, project(), digest)
        assertEquals(outcome.output, true, outcome.succeeded)
        val pipInstall = calls.last()
        assertTrue(pipInstall.argv.containsAll(listOf("--no-deps", "--require-hashes", "--only-binary=:all:", "--target", "/tmp/$PIP_TARGET_DIR")))
        assertFalse("--upgrade" in pipInstall.argv)
        assertFalse("--break-system-packages" in pipInstall.argv)
        // pip writes only to the scratch; the app merges the result into the workspace.
        assertEquals(setOf("/tmp"), pipInstall.binds.values.toSet())
        assertEquals(setOf("idna", "requests", "urllib3"), readPipDists(pipPrefix("workspace-a")).map { it.name }.toSet())
        // Not in project B, nor in the shared environment, whose state is unchanged.
        assertFalse(Files.exists(pipPrefix("workspace-b")))
        assertEquals(emptyList<PipDist>(), readPipDists(site))
        assertEquals(stateBefore, environmentStateOf(sharedRoot))
        assertEquals(listOf("root"), env.toFile().list()?.sorted())
    }

    @Test
    fun twoWorkspacePipInstallsKeepBothLaunchers() {
        installRoot()
        val plans = plans()
        installed(plans, project(), request("pycowsay", ecosystem = "pip", location = "workspace"))
        installed(plans, project(), request("pyfiglet", ecosystem = "pip", location = "workspace"))
        val bin = pipPrefix("workspace-a").resolve("bin")
        assertEquals(listOf("pycowsay", "pyfiglet"), bin.toFile().list()?.sorted())
        assertEquals(setOf("pycowsay", "pyfiglet"), readPipDists(pipPrefix("workspace-a")).map { it.name }.toSet())
    }

    @Test
    fun aWorkspaceReinstallLeavesOnlyThePlannedVersion() {
        installRoot()
        val plans = plans()
        installed(plans, project(), request("six", ecosystem = "pip", location = "workspace"))
        pypi["six"] = "1.16.0" to emptyList()
        installed(plans, project(), request("six==1.16.0", ecosystem = "pip", location = "workspace"))
        assertEquals(listOf("six 1.16.0"), readPipDists(pipPrefix("workspace-a")).map { "${it.name} ${it.version}" })
    }

    @Test
    fun workspaceNpmIsOnlyInThatChatAndBinsAndModulesAreFoundFirst() {
        installRoot()
        val plans = plans()
        val digest = planned(plans, chat(), request("cowsay", ecosystem = "npm", location = "workspace"))
        val card = tool(plans, "shell_package_install", chat()).describe(planArgs(digest))
        assertEquals(PACKAGE_LOCATION_CHAT, card.args.getValue("location").content)
        assertEquals("cowsay 1.6.0", card.args.getValue("packages").content)
        assertTrue(install(plans, chat(), digest).succeeded == true)
        val prefix = chatPrefix("chat-x", "npm")
        assertTrue(Files.isRegularFile(prefix.resolve("node_modules/cowsay/package.json")))
        assertTrue(Files.isSymbolicLink(prefix.resolve("node_modules/.bin/cowsay")))
        assertEquals(mapOf("cowsay" to "1.6.0"), npmManifestDependencies(Files.readString(prefix.resolve("package.json"))))
        val ci = calls.last()
        assertEquals(NPM_PREFIX_GUEST, ci.cwd)
        assertTrue("--ignore-scripts" in ci.argv)
        // Another chat has nothing; the shared environment is unchanged.
        assertFalse(Files.exists(chatPrefix("chat-y", "npm")))
        assertFalse(Files.exists(globalNpm))

        // A second workspace plan keeps the first package: npm ci installs the whole list again. A leftover shrinkwrap, which
        // npm ci would prefer to the approved lockfile, is removed first.
        Files.write(prefix.resolve("npm-shrinkwrap.json"), "{}".toByteArray())
        installed(plans, chat(), request("is-number", ecosystem = "npm", location = "workspace"))
        assertFalse(Files.exists(prefix.resolve("npm-shrinkwrap.json")))
        assertEquals(mapOf("cowsay" to "1.6.0", "is-number" to "7.0.0"), npmManifestDependencies(Files.readString(prefix.resolve("package.json"))))
        assertTrue(Files.isRegularFile(prefix.resolve("node_modules/cowsay/package.json")))

        // A run sees the workspace prefixes before /usr/local.
        val runTool = tool(plans, "shell_exec", chat())
        assertTrue(run { runTool.execute(buildJsonObject { put("command", "cowsay") }, chat()) }.succeeded == true)
        val environment = calls.last().environment
        assertTrue(environment.getValue("PATH").startsWith("$PIP_PREFIX_GUEST/bin:$NPM_PREFIX_GUEST/node_modules/.bin:"))
        assertTrue(environment.getValue("PATH").indexOf(NPM_PREFIX_GUEST) < environment.getValue("PATH").indexOf("/usr/local/bin"))
        assertTrue(environment.getValue("NODE_PATH").startsWith("$NPM_PREFIX_GUEST/node_modules:"))
        assertTrue(environment.getValue("NODE_PATH").endsWith("$GLOBAL_NPM_GUEST/node_modules"))
        assertEquals(ESM_NODE_OPTIONS, environment.getValue("NODE_OPTIONS"))
        assertFalse("PIP_BREAK_SYSTEM_PACKAGES" in environment)
    }

    @Test
    fun aCommandBetweenAPlanAndItsInstallKeepsThePlanAndTheInstallGetsAWritableCopyThatIsPreparedAgain() {
        installRoot()
        Files.createDirectories(sharedRoot.resolve("usr/lib/python3.13"))
        val plans = plans()
        val digest = planned(plans, project(), request("six", ecosystem = "pip", location = "global"))
        val command = tool(plans, "shell_exec", project())
        fun shell() = assertEquals(true, run { command.execute(buildJsonObject { put("command", "pip list") }, project()) }.succeeded)
        fun writable(root: Path) = OWNER_WRITE in Files.getPosixFilePermissions(root.resolve("usr/local/lib/python3.13/dist-packages"))
        shell()
        assertFalse(writable(sharedRoot))

        // The plan from before the command is still current: the shell user's files are no packages.
        assertEquals(true, install(plans, project(), digest).succeeded)
        assertTrue(writable(sharedRoot))
        assertFalse(Files.exists(sharedRoot.resolve(SHELL_ROOT_STAMP)))
        val pip = calls.last { it.argv.take(4) == LanguageOperations.PIP }
        // The app's own pip and npm read none of the shell user's defaults, and never its HOME.
        assertEquals("/dev/null", pip.environment.getValue("PIP_CONFIG_FILE"))
        assertTrue(pip.environment.getValue("npm_config_globalconfig").startsWith("/tmp/"))
        assertTrue(pip.environment.getValue("HOME").startsWith("/tmp/"))
        assertFalse(ShellUser.HOME_GUEST in pip.binds.values)
        planned(plans, project(), request("cowsay", ecosystem = "npm", location = "global"))
        val npm = calls.last { it.argv.first() == LanguageOperations.NPM.first() }
        assertTrue(npm.environment.getValue("npm_config_globalconfig").startsWith("/tmp/"))
        assertTrue(npm.environment.getValue("npm_config_userconfig").startsWith("/tmp/"))
        assertTrue(npm.environment.getValue("HOME").startsWith("/tmp/"))
        assertFalse(ShellUser.HOME_GUEST in npm.binds.values)

        shell()
        assertFalse(writable(sharedRoot))
        assertTrue(Files.isRegularFile(sharedRoot.resolve("usr/local/lib/python3.13/dist-packages/$WORKSPACE_PTH")))
    }

    @Test
    fun aChangedWorkspaceNpmListMakesItsPlanStale() {
        installRoot()
        val plans = plans()
        installed(plans, chat(), request("cowsay", ecosystem = "npm", location = "workspace"))
        val digest = planned(plans, chat(), request("is-number", ecosystem = "npm", location = "workspace"))
        Files.write(chatPrefix("chat-x", "npm").resolve("package.json"), npmManifest(emptyMap()).toByteArray())
        assertEquals(PackagePlans.STALE_PLAN, install(plans, chat(), digest).output)
    }

    @Test
    fun aLinkedPrefixIsRefusedAndNotFollowed() {
        installRoot()
        val plans = plans()
        val digest = planned(plans, project(), request("six", ecosystem = "pip", location = "workspace"))
        val outside = Files.createDirectories(base.resolve("outside"))
        Files.createDirectories(workspaces.resolve("workspace-a"))
        Files.createSymbolicLink(workspaces.resolve("workspace-a/.lumynoid"), outside)
        assertEquals(false, install(plans, project(), digest).succeeded)
        assertEquals(emptyList<String>(), outside.toFile().list()?.toList())
    }

    @Test
    fun globalPipAndNpmAreStagedCommittedAndUsableEverywhereAfterARestart() {
        installRoot()
        val plans = plans()
        val pip = installed(plans, project(), request("requests", ecosystem = "pip", location = "global"))
        assertTrue(pip.output, "usr/local" in pip.output || "/usr/local" in pip.output)
        val pipInstall = calls.last()
        assertTrue("--break-system-packages" in pipInstall.argv && "--target" !in pipInstall.argv)
        assertTrue(pipInstall.root.fileName.toString().startsWith(PackagePlans.STAGE_PREFIX))
        assertFalse("PIP_BREAK_SYSTEM_PACKAGES" in pipInstall.environment)
        assertEquals(setOf("idna", "requests", "urllib3"), readPipDists(site).map { it.name }.toSet())

        val digest = planned(plans, chat(), request("cowsay", ecosystem = "npm", location = "global"))
        val card = tool(plans, "shell_package_install", chat()).describe(planArgs(digest))
        assertEquals("package_install", card.key)
        assertEquals(PACKAGE_LOCATION_GLOBAL, card.args.getValue("location").content)
        assertEquals("registry.npmjs.org", card.args.getValue("registry").content)
        assertTrue(install(plans, chat(), digest).succeeded == true)
        assertEquals(GLOBAL_NPM_GUEST, calls.last().cwd)
        assertTrue(Files.isRegularFile(globalNpm.resolve("node_modules/cowsay/package.json")))
        assertEquals("../lib/lumynoid-npm/node_modules/.bin/cowsay", Files.readSymbolicLink(sharedRoot.resolve("usr/local/bin/cowsay")).toString())
        assertFalse(Files.exists(sharedRoot.resolve("usr/local/bin/get-stdin"), NOFOLLOW_LINKS))
        assertEquals(listOf("root"), env.toFile().list()?.sorted())
        val requested = Files.readAllLines(sharedRoot.resolve(PackagePlans.ROOT_REQUESTED))
        assertEquals(listOf("npm", "npm:cowsay", "pip:requests", "python3-pip"), requested)

        // After a restart every scope runs from the same root, with no plan, install or download.
        calls.clear()
        val restarted = plans()
        for (context in listOf(project("workspace-b", "project-b"), chat("chat-y"))) {
            assertTrue(run { tool(restarted, "shell_exec", context).execute(buildJsonObject { put("command", "cowsay") }, context) }.succeeded == true)
        }
        assertEquals(2, calls.size)
        assertTrue(calls.all { it.root == sharedRoot && it.argv == ShellUser.ARGV_PREFIX + "cowsay" })
        assertEquals(true, calls.all { "$GLOBAL_NPM_GUEST/node_modules" in it.environment.getValue("NODE_PATH") })
    }

    @Test
    fun aGlobalInstallMakesEveryPendingPlanStaleAcrossEcosystemsAndTheReverseHolds() {
        installRoot()
        val plans = plans()
        // A pending Debian plan, made against the same state, cannot be installed after a global npm install.
        val deb = PackagePlan(
            WorkspaceScope.Project("workspace-a", "project-a"), spec.version, spec.sha256, checkNotNull(environmentStateOf(sharedRoot)),
            listOf("jq"), listOf(PlannedPackage("jq", "1.7.1-6", "arm64", "http://deb.debian.org/debian/pool/main/j/jq/jq_1.7.1-6_arm64.deb", 10, sha)),
        )
        Files.createDirectories(base.resolve("package-plans/workspace-a"))
        Files.write(base.resolve("package-plans/workspace-a/plan.json"), deb.toJson().toByteArray())
        val pipPlan = planned(plans, chat(), request("six", ecosystem = "pip", location = "global"))
        installed(plans, project("workspace-b", "project-b"), request("cowsay", ecosystem = "npm", location = "global"))
        val before = snapshot(sharedRoot)
        assertEquals(PackagePlans.STALE_PLAN, install(plans, project(), deb.digest).output)
        assertEquals(PackagePlans.STALE_PLAN, install(plans, chat(), pipPlan).output)
        // A workspace plan made before is stale too: it was resolved against the environment as it was.
        val workspacePlan = planned(plans, chat(), request("six", ecosystem = "pip", location = "workspace"))
        installed(plans, project(), request("is-number", ecosystem = "npm", location = "global"))
        assertEquals(PackagePlans.STALE_PLAN, install(plans, chat(), workspacePlan).output)
        assertNotEquals(before, snapshot(sharedRoot))

        // A Debian change makes a pending pip plan stale as well.
        val pending = planned(plans, chat(), request("six", ecosystem = "pip", location = "global"))
        val status = sharedRoot.resolve("var/lib/dpkg/status")
        Files.write(status, Files.readAllBytes(status) + stanza("jq").toByteArray())
        assertEquals(PackagePlans.STALE_PLAN, install(plans, chat(), pending).output)
        // A workspace install changes nothing a plan binds.
        val global = planned(plans, chat(), request("six", ecosystem = "pip", location = "global"))
        installed(plans, project(), request("idna", ecosystem = "pip", location = "workspace"))
        assertTrue(install(plans, chat(), global).succeeded == true)
    }

    @Test
    fun aGlobalInstallThatWritesOutsideUsrLocalIsRefusedAndTheEnvironmentIsByteIdentical() {
        installRoot()
        val plans = plans()
        val before = snapshot(sharedRoot)
        pipWritesOutside = true
        val outcome = install(plans, project(), planned(plans, project(), request("six", ecosystem = "pip", location = "global")))
        assertEquals(false, outcome.succeeded)
        assertTrue(outcome.output, "outside /usr/local" in outcome.output && "/etc-evil" in outcome.output && "unchanged" in outcome.output)
        assertEquals(before, snapshot(sharedRoot))
        assertEquals(listOf("root"), env.toFile().list()?.sorted())

        pipWritesOutside = false
        pipWritesStatus = true
        val status = install(plans, project(), planned(plans, project(), request("six", ecosystem = "pip", location = "global")))
        assertEquals(false, status.succeeded)
        assertEquals(before, snapshot(sharedRoot))
    }

    @Test
    fun aFailedOrStoppedGlobalInstallKeepsTheOldEnvironmentAndANewPlanRetries() {
        installRoot()
        val plans = plans()
        val before = snapshot(sharedRoot)
        pipResult = ProcessResult.Exited(1, "ERROR: network unreachable\n")
        val digest = run {
            pipResult = null
            planned(plans, project(), request("six", ecosystem = "pip", location = "global"))
        }
        pipResult = ProcessResult.Exited(1, "ERROR: network unreachable\n")
        val failed = install(plans, project(), digest)
        assertEquals(false, failed.succeeded)
        assertTrue(failed.output, "unchanged" in failed.output)
        assertEquals(before, snapshot(sharedRoot))
        pipResult = ProcessResult.Deadline
        assertEquals(false, install(plans, project(), digest).succeeded)
        assertEquals(before, snapshot(sharedRoot))

        pipResult = null
        blockInstall = CompletableDeferred()
        runBlocking {
            // The tool itself runs in the job, so cancelling the job stops the install, as Stop does.
            val job = launch(Dispatchers.IO) { tool(plans, "shell_package_install", project()).execute(planArgs(digest), project()) }
            checkNotNull(blockInstall).await()
            job.cancelAndJoin()
        }
        assertEquals(before, snapshot(sharedRoot))
        assertEquals(listOf("root"), env.toFile().list()?.sorted())
        blockInstall = null
        assertTrue(install(plans, project(), digest).succeeded == true)
    }

    @Test
    fun withoutTheRuntimeThePlanAsksForTheDebianPackageFirstAndContactsNothing() {
        installRoot(pip = false, npm = false)
        val plans = plans()
        // No card: the plan fails before it contacts anything.
        val planTool = tool(plans, "shell_package_plan", project())
        assertEquals(RiskAssessment.READ_ONLY, planTool.assess(request("requests", ecosystem = "pip", location = "global")))
        assertEquals(RiskAssessment.READ_ONLY, planTool.assess(request("cowsay", ecosystem = "npm", location = "workspace")))
        assertEquals(RiskAssessment.EGRESS, planTool.assess(request("jq")))
        val pip = plan(plans, project(), request("requests", ecosystem = "pip", location = "global"))
        assertEquals(false, pip.succeeded)
        assertTrue(pip.output, "plan deb python3-pip first" in pip.output.lowercase().replace("plan deb", "plan deb"))
        val npm = plan(plans, project(), request("cowsay", ecosystem = "npm", location = "workspace"))
        assertTrue(npm.output, "Plan deb npm first" in npm.output)
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(base.resolve("package-plans/workspace-a/plan.json")))
        // Nothing is installed at all yet: the same answer.
        forceDeleteTree(env)
        assertEquals(RiskAssessment.READ_ONLY, planTool.assess(request("requests", ecosystem = "pip", location = "global")))
        assertTrue("python3-pip" in plan(plans, project(), request("requests", ecosystem = "pip", location = "global")).output)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun aResolutionOutsideTheRegistriesFailsThePlanAndSavesNothing() {
        installRoot()
        val plans = plans()
        wheelHost = "evil.example"
        val pip = plan(plans, project(), request("requests", ecosystem = "pip", location = "global"))
        assertEquals(false, pip.succeeded)
        assertTrue(pip.output, "outside PyPI" in pip.output && "No plan was saved" in pip.output)
        tarballHost = "evil.example"
        val npm = plan(plans, chat(), request("cowsay", ecosystem = "npm", location = "global"))
        assertTrue(npm.output, "outside the npm registry" in npm.output)
        assertFalse(Files.exists(base.resolve("package-plans/workspace-a/plan.json")))
        assertFalse(Files.exists(chats.resolve("chat-x/plans/plan.json")))
        val missing = plan(plans, project(), request("nope", ecosystem = "pip", location = "global"))
        assertTrue(missing.output, "no wheel" in missing.output)
    }

    @Test
    fun globalPipRemovalListsItsDependenciesNeverTouchesDebianAndADeclineChangesNothing() {
        installRoot()
        val plans = plans()
        installed(plans, project(), request("requests", ecosystem = "pip", location = "global"))
        installed(plans, project(), request("six", ecosystem = "pip", location = "global"))
        val before = snapshot(sharedRoot)
        val status = Files.readAllBytes(sharedRoot.resolve("var/lib/dpkg/status"))
        val digest = removalPlanned(plans, chat(), request("requests", ecosystem = "pip", location = "global"))
        val removeTool = tool(plans, "shell_package_remove", chat())
        assertEquals(RiskAssessment.DESTRUCTIVE, removeTool.assess(planArgs(digest)))
        val card = removeTool.describe(planArgs(digest))
        assertEquals("pip", card.args.getValue("ecosystem").content)
        assertEquals(PACKAGE_LOCATION_GLOBAL, card.args.getValue("location").content)
        assertEquals("requests 2.32.3", card.args.getValue("packages").content)
        assertEquals("idna 3.10\nurllib3 2.8.0", card.args.getValue("alsoRemoved").content)
        // Declined: nothing changes.
        assertEquals(before, snapshot(sharedRoot))

        val removed = remove(plans, chat(), digest)
        assertEquals(removed.output, true, removed.succeeded)
        assertTrue(calls.last().argv.containsAll(listOf("uninstall", "--break-system-packages", "requests", "urllib3", "idna")))
        assertEquals(listOf("six"), readPipDists(site).map { it.name })
        assertTrue(status.contentEquals(Files.readAllBytes(sharedRoot.resolve("var/lib/dpkg/status"))))
        assertEquals(listOf("npm", "pip:six", "python3-pip"), Files.readAllLines(sharedRoot.resolve(PackagePlans.ROOT_REQUESTED)))
        // A workspace package is never a removal target.
        val missing = run { tool(plans, "shell_package_remove_plan", chat()).execute(request("flask", ecosystem = "pip"), chat()) }
        assertEquals(false, missing.succeeded)
    }

    @Test
    fun globalNpmRemovalPrunesOnTheHostAndDropsItsBinLinks() {
        installRoot()
        val plans = plans()
        installed(plans, project(), request("cowsay", ecosystem = "npm", location = "global"))
        installed(plans, project(), request("is-number", ecosystem = "npm", location = "global"))
        calls.clear()
        val digest = removalPlanned(plans, project(), request("cowsay", ecosystem = "npm"))
        val card = tool(plans, "shell_package_remove", project()).describe(planArgs(digest))
        assertEquals("cowsay 1.6.0", card.args.getValue("packages").content)
        assertEquals("get-stdin 8.0.0", card.args.getValue("alsoRemoved").content)
        assertTrue(remove(plans, project(), digest).succeeded == true)
        // Nothing ran: no registry contact, no reinstall.
        assertTrue(calls.isEmpty())
        assertFalse(Files.exists(globalNpm.resolve("node_modules/cowsay")))
        assertFalse(Files.exists(globalNpm.resolve("node_modules/get-stdin")))
        assertTrue(Files.isRegularFile(globalNpm.resolve("node_modules/is-number/package.json")))
        assertFalse(Files.exists(sharedRoot.resolve("usr/local/bin/cowsay"), NOFOLLOW_LINKS))
        assertFalse(Files.exists(globalNpm.resolve("node_modules/.bin/cowsay"), NOFOLLOW_LINKS))
        assertEquals(mapOf("is-number" to "7.0.0"), npmManifestDependencies(Files.readString(globalNpm.resolve("package.json"))))
        assertEquals(setOf("node_modules/is-number"), NpmLock.parse(Files.readString(globalNpm.resolve("package-lock.json")), PackageRegistries.DEFAULT).entries.keys)
        assertFalse("npm:cowsay" in Files.readAllLines(sharedRoot.resolve(PackagePlans.ROOT_REQUESTED)))
    }

    @Test
    fun aNestedGlobalNpmDependencyIsPlannedAndRemovedWithItsParent() {
        installRoot()
        val plans = plans()
        installed(plans, project(), request("cowsay", ecosystem = "npm", location = "global"))
        // npm nests a second copy under cowsay, as it does when versions conflict.
        val lockFile = globalNpm.resolve("package-lock.json")
        val root = Json.parseToJsonElement(Files.readString(lockFile)).jsonObject
        val packages = root.getValue("packages").jsonObject
        val nested = JsonObject(packages + ("node_modules/cowsay/node_modules/get-stdin" to packages.getValue("node_modules/get-stdin")))
        Files.delete(lockFile)
        Files.write(lockFile, JsonObject(root + ("packages" to nested)).toString().toByteArray())
        Files.createDirectories(globalNpm.resolve("node_modules/cowsay/node_modules/get-stdin"))
        Files.write(globalNpm.resolve("node_modules/cowsay/node_modules/get-stdin/package.json"), "{}".toByteArray())

        val digest = removalPlanned(plans, project(), request("cowsay", ecosystem = "npm"))
        val card = tool(plans, "shell_package_remove", project()).describe(planArgs(digest))
        assertEquals("cowsay/node_modules/get-stdin 8.0.0\nget-stdin 8.0.0", card.args.getValue("alsoRemoved").content)
        val removed = remove(plans, project(), digest)
        assertEquals(removed.output, true, removed.succeeded)
        assertFalse(Files.exists(globalNpm.resolve("node_modules/cowsay")))
        assertEquals(emptyMap<String, String>(), npmManifestDependencies(Files.readString(globalNpm.resolve("package.json"))))
    }

    @Test
    fun aDebianRemovalOfAnInterpreterListsTheGlobalPackagesThatLoseIt() {
        installRoot()
        val plans = plans()
        installed(plans, project(), request("six", ecosystem = "pip", location = "global"))
        installed(plans, project(), request("cowsay", ecosystem = "npm", location = "global"))
        val digest = removalPlanned(plans, project(), request("python3", "nodejs"))
        val card = tool(plans, "shell_package_remove", project()).describe(planArgs(digest))
        assertEquals("nodejs 1.0-1\npython3 1.0-1", card.args.getValue("packages").content)
        assertEquals("npm 1.0-1\npython3-pip 1.0-1", card.args.getValue("alsoRemoved").content)
        // Every global npm package loses node, its dependencies included, as every pip package loses python3.
        assertEquals("npm:cowsay 1.6.0\nnpm:get-stdin 8.0.0\npip:six 1.17.0", card.args.getValue("interpreterOrphans").content)
        assertFalse("ecosystem" in card.args)
        // Removing an unrelated Debian package keeps the 6.17 card.
        val status = sharedRoot.resolve("var/lib/dpkg/status")
        Files.write(status, Files.readAllBytes(status) + stanza("jq").toByteArray())
        Files.write(sharedRoot.resolve(PackagePlans.ROOT_REQUESTED), Files.readAllBytes(sharedRoot.resolve(PackagePlans.ROOT_REQUESTED)) + "jq\n".toByteArray())
        val jq = removalPlanned(plans, project(), request("jq"))
        assertEquals(
            setOf("plan", "packages", "alsoRemoved", "freedBytes", "environment"),
            tool(plans, "shell_package_remove", project()).describe(planArgs(jq)).args.keys,
        )
        assertTrue(remove(plans, project(), jq).succeeded == true)
        // The Debian removal keeps the pip and npm lines of the requested list.
        assertEquals(listOf("npm", "npm:cowsay", "pip:six", "python3-pip"), Files.readAllLines(sharedRoot.resolve(PackagePlans.ROOT_REQUESTED)))
    }

    @Test
    fun anOldFormatPlanIsRefusedWithoutACrash() {
        installRoot()
        val plans = plans()
        val digest = planned(plans, project(), request("six", ecosystem = "pip", location = "global"))
        val file = base.resolve("package-plans/workspace-a/plan.json")
        Files.write(file, Files.readString(file).replace("\"format\":4", "\"format\":3").toByteArray())
        val install = tool(plans, "shell_package_install", project())
        assertEquals(RiskAssessment.DENIED, install.assess(planArgs(digest)))
        assertEquals(PackagePlans.STALE_PLAN, install(plans, project(), digest).output)
    }

    @Test
    fun theSnapshotIgnoresUsrLocalAndSeesEverythingElse() {
        installRoot()
        val before = outsideLocalSnapshot(sharedRoot)
        writeDist(site, "six", "1.17.0", emptyList())
        assertNull(outsideLocalChange(before, outsideLocalSnapshot(sharedRoot)))
        Files.write(sharedRoot.resolve("usr/bin/python3"), "changed!".toByteArray())
        assertEquals("/usr/bin/python3", outsideLocalChange(before, outsideLocalSnapshot(sharedRoot)))
    }

    @Test
    fun theRequestedListKeepsDebianLinesBareAndTagsPipAndNpm() {
        assertEquals(RequestedPackage(Ecosystem.DEB, "jq"), RequestedPackage.parse("jq"))
        assertEquals(RequestedPackage(Ecosystem.PIP, "requests"), RequestedPackage.parse("pip:requests"))
        assertEquals(RequestedPackage(Ecosystem.NPM, "@types/node"), RequestedPackage.parse("npm:@types/node"))
        assertNull(RequestedPackage.parse("gem:rails"))
        assertNull(RequestedPackage.parse("pip:Requests"))
        assertEquals("npm:@types/node", RequestedPackage(Ecosystem.NPM, "@types/node").line)
    }

    @Test
    fun theNodeOptionsAreOneWordForNode() {
        assertTrue(ESM_NODE_OPTIONS.startsWith("--import=data:text/javascript,"))
        assertTrue(ESM_NODE_OPTIONS.none { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' })
    }

    /** Runs the real hook when a Node with `module.register` (20.6 or later) is on this machine; skipped otherwise. */
    @Test
    fun importFindsNodePathPackagesAfterTheImportersOwn() {
        fun hasRegister(node: Path): Boolean {
            val version = ProcessBuilder(node.toString(), "-p", "process.versions.node").start().inputStream.bufferedReader().readText().trim()
            val (major, minor) = version.split('.').map { it.toInt() }
            return major > 20 || (major == 20 && minor >= 6)
        }
        val node = listOf(System.getProperty("user.home") + "/.local/bin/node", "/usr/local/bin/node", "/usr/bin/node")
            .map { Path.of(it) }.firstOrNull { Files.isExecutable(it) && hasRegister(it) }
        assumeTrue("no node 20.6 or later on this machine", node != null)
        val base = files.newFolder("esm").toPath()
        fun pkg(folder: String, name: String, file: String, packageJson: String) {
            val dir = Files.createDirectories(base.resolve(folder).resolve("node_modules").resolve(name))
            Files.writeString(dir.resolve("package.json"), packageJson)
            Files.writeString(dir.resolve("index.js"), file)
        }
        pkg("prefix", "esm-only", "export default 'prefix';", """{"name":"esm-only","type":"module","exports":{"import":"./index.js"}}""")
        pkg("global", "esm-only", "export default 'global';", """{"name":"esm-only","type":"module","exports":{"import":"./index.js"}}""")
        pkg("global", "cjs-one", "module.exports = 'cjs';", """{"name":"cjs-one","main":"index.js"}""")
        pkg("project", "esm-only", "export default 'own';", """{"name":"esm-only","type":"module","exports":{"import":"./index.js"}}""")
        val script = "import a from 'esm-only'; import b from 'cjs-one'; console.log(a + ' ' + b);"
        Files.writeString(base.resolve("main.mjs"), script)
        Files.writeString(base.resolve("project/main.mjs"), script)
        Files.writeString(base.resolve("missing.mjs"), "import 'not-installed';")
        fun run(file: String, options: String = ESM_NODE_OPTIONS): String {
            val process = ProcessBuilder(node.toString(), base.resolve(file).toString()).redirectErrorStream(true).apply {
                environment()["NODE_PATH"] = "${base.resolve("prefix/node_modules")}:${base.resolve("global/node_modules")}"
                environment()["NODE_OPTIONS"] = options
            }.start()
            return process.inputStream.bufferedReader().readText().also { process.waitFor() }.trim()
        }
        val withoutHook = run("main.mjs", options = "")
        assertTrue(withoutHook, "ERR_MODULE_NOT_FOUND" in withoutHook)
        assertEquals("prefix cjs", run("main.mjs"))
        assertEquals("own cjs", run("project/main.mjs"))
        assertTrue("ERR_MODULE_NOT_FOUND" in run("missing.mjs"))
    }
}
