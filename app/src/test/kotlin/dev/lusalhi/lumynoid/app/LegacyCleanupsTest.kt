package dev.lusalhi.lumynoid.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LegacyCleanupsTest {
    @Test
    fun aFailingStepIsLoggedUnderItsTagAndTheOthersStillRunInOrder() = runBlocking {
        val ran = mutableListOf<String>()
        val warned = mutableListOf<Pair<String, Exception>>()
        val failure = IOException("busy")
        runLegacyCleanups(
            listOf(
                "LegacyRootfsCleanup" to { ran += "rootfs" },
                "LegacyPackageRootCleanup" to {
                    ran += "package-roots"
                    throw failure
                },
                "LegacyNodeCleanup" to { ran += "node" },
            ),
        ) { tag, e -> warned += tag to e }
        assertEquals(listOf("rootfs", "package-roots", "node"), ran)
        assertEquals(listOf("LegacyPackageRootCleanup" to failure), warned)
    }

    @Test
    fun cancellationIsNotSwallowed() = runBlocking {
        val ran = mutableListOf<String>()
        val warned = mutableListOf<String>()
        val thrown = runCatching {
            runLegacyCleanups(
                listOf(
                    "LegacyRootfsCleanup" to { throw CancellationException("stopped") },
                    "LegacyNodeCleanup" to { ran += "node" },
                ),
            ) { tag, _ -> warned += tag }
        }.exceptionOrNull()
        assertTrue(thrown.toString(), thrown is CancellationException)
        assertEquals(emptyList<String>(), ran)
        assertEquals(emptyList<String>(), warned)
    }
}
