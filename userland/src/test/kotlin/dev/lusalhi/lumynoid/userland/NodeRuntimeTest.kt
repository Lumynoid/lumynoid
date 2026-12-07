package dev.lusalhi.lumynoid.userland

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Properties

/** The pinned Node download: its spec, the verify-then-publish install, and what a built-in guest and a package root can see. */
class NodeRuntimeTest {
    @get:Rule val files = TemporaryFolder()

    private val base: Path get() = files.root.toPath()
    private val archive = "node archive bytes".repeat(10_000).encodeToByteArray()
    private val spec = RootfsSpec("22.23.5", "node-v22.23.5-linux-arm64.tar.gz", archive.size.toLong(), sha256Hex(archive))
    private val nodeDirectory: Path get() = base.resolve("userland-node")

    /** Unpacks nothing: it writes the tree a real unpack of the tarball would leave, with its one top-level folder. */
    private val extractor = RootfsExtractor { _, _, into, _ ->
        Files.createDirectories(into.resolve("node-v22.23.5-linux-arm64/bin"))
        Files.write(into.resolve("node-v22.23.5-linux-arm64/bin/node"), "node".encodeToByteArray())
    }

    private fun installer(source: RootfsSource, extract: RootfsExtractor = extractor) = RootfsInstaller(
        nodeDirectory, spec, source, UserlandProcesses(Path.of("/nonexistent")), singleTopFolder = true, extractor = extract,
    )

    private fun serving(bytes: ByteArray) = RootfsSource { write -> bytes.asList().chunked(4096).forEach { write(it.toByteArray(), it.size) } }

    private fun install(installer: RootfsInstaller) = runBlocking { installer.install("task") }

    private fun published(): List<String> = nodeDirectory.toFile().list()?.sorted().orEmpty()

    @Test
    fun theCommittedSpecPinsTheOfficialTarballAndItsDigest() {
        val values = Properties().also { File("src/main/assets/lumynoid-userland-node.properties").inputStream().use(it::load) }
        val (pinned, url) = NodeRuntime.parse(values)
        assertEquals("22.23.5", pinned.version)
        assertEquals("node-v22.23.5-linux-arm64.tar.gz", pinned.asset)
        assertEquals("https://nodejs.org/dist/v22.23.5/node-v22.23.5-linux-arm64.tar.gz", url)
        assertEquals(56_713_682L, pinned.size)
        assertEquals("8bd3dc69eee8f3f226315a80d7d1d4faccf217a4c8fae500168ac2e38f3bdba3", pinned.sha256)
    }

    @Test
    fun aDownloadAddressOtherThanNodejsOrgIsRefused() {
        fun values(url: String) = Properties().apply {
            setProperty("version", "22.23.5")
            setProperty("asset", "node-v22.23.5-linux-arm64.tar.gz")
            setProperty("url", url)
            setProperty("size", "1")
            setProperty("sha256", "0".repeat(64))
        }
        for (url in listOf(
            "https://example.invalid/dist/v22.23.5/node-v22.23.5-linux-arm64.tar.gz",
            "http://nodejs.org/dist/v22.23.5/node-v22.23.5-linux-arm64.tar.gz",
            "https://nodejs.org/dist/v22.23.4/node-v22.23.5-linux-arm64.tar.gz",
        )) {
            try {
                NodeRuntime.parse(values(url))
                fail("Accepted $url")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun aVerifiedArchiveIsPublishedWithItsMarkerAndFound() {
        val installer = installer(serving(archive))
        assertNull(installer.locate())
        val installed = install(installer)
        assertEquals(nodeDirectory.resolve("22.23.5"), installed)
        assertEquals(installed, installer.locate())
        assertEquals("node", Files.readString(installed.resolve("bin/node")))
        assertEquals(spec.sha256, Files.readString(installed.resolve(".lumynoid-rootfs-sha256")))
        assertEquals(listOf("22.23.5"), published())
    }

    @Test
    fun alteredOversizedAndBrokenArchivesPublishNothingAndARetryWorks() {
        val altered = archive.copyOf().also { it[0] = it[0].inc() }
        val oversized = archive + byteArrayOf(1)
        for ((name, bytes) in listOf("altered" to altered, "oversized" to oversized, "short" to archive.copyOf(archive.size - 1))) {
            val installer = installer(serving(bytes))
            try {
                install(installer)
                fail("Installed a $name archive")
            } catch (e: IOException) {
                assertFalse(name, e.message.orEmpty().contains(files.root.path))
            }
            assertNull(name, installer.locate())
            assertEquals(name, emptyList<String>(), published())
        }
        val failing = installer(serving(archive)) { _, _, _, _ -> throw IOException("Rootfs extraction failed") }
        try {
            install(failing)
            fail("Published a tree whose unpack failed")
        } catch (_: IOException) {
        }
        assertEquals(emptyList<String>(), published())

        val retry = installer(serving(archive))
        assertNotNull(install(retry))
        assertEquals(listOf("22.23.5"), published())
    }

    @Test
    fun aCancelledDownloadLeavesNoFolderAndTheDebianRootfsStaysInstalled() {
        val debian = Files.createDirectories(base.resolve("userland-glibc/debian-trixie-minbase-20261121-r1"))
        Files.write(debian.resolve("etc-release"), "debian".encodeToByteArray())
        val before = Files.walk(base.resolve("userland-glibc")).use { it.map(Path::toString).sorted().toList() }

        val started = CompletableDeferred<Unit>()
        val pausing = RootfsSource { write ->
            write(archive, 1024)
            started.complete(Unit)
            awaitCancellation()
        }
        runBlocking {
            val job = async(start = CoroutineStart.UNDISPATCHED) { runCatching { installer(pausing).install("task") } }
            started.await()
            job.cancelAndJoin()
        }
        assertEquals(emptyList<String>(), published())
        assertEquals(before, Files.walk(base.resolve("userland-glibc")).use { it.map(Path::toString).sorted().toList() })
        assertNotNull(install(installer(serving(archive))))
    }

    @Test
    fun anArchiveWithoutExactlyOneTopLevelFolderPublishesNothing() {
        val layouts = mapOf<String, (Path) -> Unit>(
            "two folders" to { into -> Files.createDirectories(into.resolve("a/bin")); Files.createDirectories(into.resolve("b")) },
            "a file beside the folder" to { into -> Files.createDirectories(into.resolve("a")); Files.write(into.resolve("README"), byteArrayOf(1)) },
            "only a file" to { into -> Files.write(into.resolve("node"), byteArrayOf(1)) },
            "a link as the top entry" to { into -> Files.createSymbolicLink(into.resolve("a"), Path.of("/")) },
            "empty" to { _ -> },
        )
        for ((name, layout) in layouts) {
            val installer = installer(serving(archive)) { _, _, into, _ -> layout(into) }
            try {
                install(installer)
                fail("Published an archive with $name")
            } catch (e: IOException) {
                assertFalse(name, e.message.orEmpty().contains(files.root.path))
            }
            assertNull(name, installer.locate())
            assertEquals(name, emptyList<String>(), published())
        }
    }

    @Test
    fun theTopLevelFolderBecomesTheInstallItself() {
        val installed = install(installer(serving(archive)))
        assertEquals("node", Files.readString(installed.resolve("bin/node")))
        assertFalse(Files.exists(installed.resolve("node-v22.23.5-linux-arm64")))
    }

    @Test
    fun bindPointsAreCreatedRepairedAndLeftUnchangedOnTheNextLaunch() {
        val rootfs = Files.createDirectories(base.resolve("userland-glibc/debian"))
        Files.createDirectories(rootfs.resolve("opt"))
        // What a killed PRoot leaves behind: the bind points with mode 000, parents included.
        Files.createDirectories(rootfs.resolve("opt/lumynoid/node"))
        Files.createDirectories(rootfs.resolve("lumynoid"))
        Files.setPosixFilePermissions(rootfs.resolve("opt/lumynoid/node"), emptySet())
        Files.setPosixFilePermissions(rootfs.resolve("opt/lumynoid"), emptySet())
        Files.setPosixFilePermissions(rootfs.resolve("lumynoid"), emptySet())
        try {
            NodeRuntime.prepareBindPoints(rootfs)
            fun state() = Files.walk(rootfs).use { stream ->
                stream.iterator().asSequence().toList().associate {
                    rootfs.relativize(it).toString() to
                        java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(it, NOFOLLOW_LINKS))
                }
            }
            val first = state()
            for (path in listOf("opt/lumynoid/node", "opt/lumynoid", "lumynoid/home", "lumynoid")) {
                assertEquals(path, "rwxr-xr-x", first[path])
                assertTrue(path, Files.isDirectory(rootfs.resolve(path), NOFOLLOW_LINKS))
            }
            for (path in listOf("opt/lumynoid/node", "lumynoid/home")) {
                assertEquals(path, 0L, Files.list(rootfs.resolve(path)).use { it.count() })
            }
            NodeRuntime.prepareBindPoints(rootfs)
            assertEquals(first, state())
        } finally {
            Files.walk(rootfs).use { stream ->
                stream.iterator().asSequence().filter { Files.isDirectory(it, NOFOLLOW_LINKS) }.toList()
            }.forEach { runCatching { Files.setPosixFilePermissions(it, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")) } }
        }
    }

    @Test
    fun aBindPointThatIsALinkIsNeverFollowed() {
        val rootfs = Files.createDirectories(base.resolve("userland-glibc/debian"))
        val elsewhere = Files.createDirectories(base.resolve("elsewhere"))
        Files.createSymbolicLink(rootfs.resolve("opt"), elsewhere)
        try {
            NodeRuntime.prepareBindPoints(rootfs)
            fail("Followed a link")
        } catch (_: IOException) {
        }
        assertEquals(0L, Files.list(elsewhere).use { it.count() })
    }

    @Test
    fun aStageAbandonedByACrashIsClearedByTheNextInstall() {
        Files.createDirectories(nodeDirectory.resolve(".install-abandoned/rootfs"))
        Files.write(nodeDirectory.resolve(".install-abandoned/partial"), "half".encodeToByteArray())
        install(installer(serving(archive)))
        assertEquals(listOf("22.23.5"), published())
    }

    @Test
    fun aTamperedMarkerMeansNotInstalled() {
        val installer = installer(serving(archive))
        val installed = install(installer)
        Files.writeString(installed.resolve(".lumynoid-rootfs-sha256"), "0".repeat(64))
        assertNull(installer.locate())
    }

    @Test
    fun aBuiltInGuestSeesNodeAndTheListedFoldersButNeverTheProjectWorkspace() {
        val node = Path.of("/host/userland-node/22.23.5")
        val stage = Path.of("/host/cache/stage")
        val installed = Path.of("/host/coding-installs/workspace/digest")
        val workspace = "/host/workspaces/workspace"

        val npm = NodeRuntime.guestBinds(node, CodingRuntime.npmBinds(stage))
        assertEquals(mapOf(stage.toString() to "/work", node.toString() to "/opt/lumynoid/node") + GlibcGuest.BINDS, npm)
        val format = NodeRuntime.guestBinds(node, CodingRuntime.formatBinds(installed, stage))
        assertEquals(
            mapOf(installed.toString() to "/coding", stage.toString() to "/io", node.toString() to "/opt/lumynoid/node") + GlibcGuest.BINDS,
            format,
        )
        for (binds in listOf(npm, format)) {
            assertFalse(binds.keys.any { workspace in it })
            assertFalse(binds.values.any { it.startsWith("/workspace") })
        }
        assertEquals(
            listOf("/opt/lumynoid/node/bin/node", "/opt/lumynoid/node/lib/node_modules/npm/bin/npm-cli.js", "install"),
            CodingRuntime.NPM_ARGV.take(3),
        )
        assertEquals("/opt/lumynoid/node/bin/node", CodingRuntime.FORMAT_ARGV.first())
        assertTrue(RuntimeOperation.VERSIONS.argv.last().contains("/opt/lumynoid/node/bin/node --version"))
    }

    @Test
    fun aBuiltInGuestKeepsItsHomeOffTheSharedBaseRootfs() {
        val environment = NodeRuntime.guestEnvironment(mapOf("HOME" to "/work/home", "TMPDIR" to "/work/home"))
        assertEquals("/work/home", environment["HOME"])
        assertEquals("/work/home", environment["TMPDIR"])
        assertTrue(environment.getValue("PATH").startsWith("/opt/lumynoid/node/bin:"))
        val defaults = NodeRuntime.guestEnvironment(emptyMap())
        assertEquals(NodeRuntime.GUEST_HOME, defaults["HOME"])
        assertEquals(NodeRuntime.GUEST_HOME, defaults["TMPDIR"])
        assertEquals("false", defaults["NPM_CONFIG_UPDATE_NOTIFIER"])
        // Package guests never get Node on their PATH.
        assertFalse(GlibcGuest.ENVIRONMENT.getValue("PATH").contains("/opt/lumynoid"))
    }

    @Test
    fun aProjectRootCopiedFromTheBaseRootfsHasNoNodeAndTheSameSize() {
        val debian = Files.createDirectories(base.resolve("userland-glibc/debian-trixie-minbase-20261121-r1"))
        Files.createDirectories(debian.resolve("usr/bin"))
        Files.write(debian.resolve("usr/bin/cat"), "cat".encodeToByteArray())
        Files.createSymbolicLink(debian.resolve("bin"), Path.of("usr/bin"))
        assertFalse(nodeDirectory.toFile().exists())
        install(installer(serving(archive)))
        // A built-in guest leaves only its two empty bind points in the base rootfs.
        NodeRuntime.prepareBindPoints(debian)
        for (path in listOf("opt/lumynoid/node", "lumynoid/home")) {
            assertTrue(path, Files.isDirectory(debian.resolve(path), NOFOLLOW_LINKS))
            assertEquals(path, 0L, Files.list(debian.resolve(path)).use { it.count() })
        }

        val root = Files.createDirectories(base.resolve("package-plans/workspace/root"))
        runBlocking { copyRootfsTree(debian, root) }
        fun entries(directory: Path) = Files.walk(directory).use { stream ->
            stream.toList().associate { directory.relativize(it).toString() to if (Files.isRegularFile(it, NOFOLLOW_LINKS)) Files.size(it) else -1L }
        }
        assertEquals(entries(debian), entries(root))
        // No Node files, only the two empty bind-point folders.
        assertTrue(entries(root).filter { (_, size) -> size >= 0 }.keys.none { it.endsWith("node") || it.contains("opt/lumynoid") })
        assertTrue(Files.list(root.resolve("opt/lumynoid/node")).use { it.count() } == 0L)
    }
}
