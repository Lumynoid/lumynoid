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
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The pinned rootfs download: verify-then-publish, failed and cancelled transfers, abandoned stages and a tampered marker. */
class RootfsInstallerTest {
    @get:Rule val files = TemporaryFolder()

    private val base: Path get() = files.root.toPath()
    private val archive = "rootfs archive bytes".repeat(10_000).encodeToByteArray()
    private val spec = RootfsSpec(
        "debian-trixie-minbase-20261121-r1",
        "lumynoid-rootfs-debian-trixie-minbase-20261121-r1-arm64.tar.gz",
        archive.size.toLong(),
        sha256Hex(archive),
    )
    private val directory: Path get() = base.resolve("userland-glibc")

    /** Unpacks nothing: it writes the tree a real unpack of the archive would leave. */
    private val extractor = RootfsExtractor { _, _, into, _ ->
        Files.createDirectories(into.resolve("usr/bin"))
        Files.write(into.resolve("usr/bin/cat"), "cat".encodeToByteArray())
    }

    private fun installer(source: RootfsSource, extract: RootfsExtractor = extractor) = RootfsInstaller(
        directory, spec, source, UserlandProcesses(Path.of("/nonexistent")), extractor = extract,
    )

    private fun serving(bytes: ByteArray) = RootfsSource { write -> bytes.asList().chunked(4096).forEach { write(it.toByteArray(), it.size) } }

    private fun install(installer: RootfsInstaller) = runBlocking { installer.install("task") }

    private fun published(): List<String> = directory.toFile().list()?.sorted().orEmpty()

    @Test
    fun aVerifiedArchiveIsPublishedWithItsMarkerAndFound() {
        val installer = installer(serving(archive))
        assertNull(installer.locate())
        val installed = install(installer)
        assertEquals(directory.resolve(spec.version), installed)
        assertEquals(installed, installer.locate())
        assertEquals("cat", Files.readString(installed.resolve("usr/bin/cat")))
        assertEquals(spec.sha256, Files.readString(installed.resolve(".lumynoid-rootfs-sha256")))
        assertEquals(listOf(spec.version), published())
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

        assertNotNull(install(installer(serving(archive))))
        assertEquals(listOf(spec.version), published())
    }

    @Test
    fun aCancelledDownloadLeavesNoFolderAndARetryWorks() {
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
        assertNotNull(install(installer(serving(archive))))
    }

    @Test
    fun aStageAbandonedByACrashIsClearedByTheNextInstall() {
        Files.createDirectories(directory.resolve(".install-abandoned/rootfs"))
        Files.write(directory.resolve(".install-abandoned/partial"), "half".encodeToByteArray())
        install(installer(serving(archive)))
        assertEquals(listOf(spec.version), published())
    }

    @Test
    fun aTamperedMarkerMeansNotInstalled() {
        val installer = installer(serving(archive))
        val installed = install(installer)
        Files.writeString(installed.resolve(".lumynoid-rootfs-sha256"), "0".repeat(64))
        assertNull(installer.locate())
    }
}
