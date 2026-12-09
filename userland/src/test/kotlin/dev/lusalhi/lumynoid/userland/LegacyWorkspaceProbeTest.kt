package dev.lusalhi.lumynoid.userland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/** Since 9.11 only `workspaces/<id>` decides whether a legacy chat becomes a project; `coding-installs` is never read. */
class LegacyWorkspaceProbeTest {
    @get:Rule val files = TemporaryFolder()

    private val workspaceRoot get() = files.root.toPath().resolve("workspaces")
    private val installRoot get() = files.root.toPath().resolve("coding-installs")

    @Test
    fun missingAndOnlyEmptyDirectoriesAreNotDataAndCreateNothing() {
        assertEquals(false, UserlandRuntime.legacyWorkspaceHasData(workspaceRoot, "plain"))
        assertFalse(Files.exists(workspaceRoot))
        Files.createDirectories(workspaceRoot.resolve("plain/nested/empty"))
        assertEquals(false, UserlandRuntime.legacyWorkspaceHasData(workspaceRoot, "plain"))
        assertFalse(Files.exists(installRoot))
    }

    @Test
    fun aFileChatIsFoundAndAPackageOnlyChatIsNotWithoutChangingStorage() {
        val file = workspaceRoot.resolve("file-chat/notes.txt")
        val module = installRoot.resolve("package-chat").resolve(BUNDLE_DIGEST)
        Files.createDirectories(file.parent)
        Files.createDirectories(workspaceRoot.resolve("package-chat"))
        Files.createDirectories(module)
        Files.writeString(file, "legacy notes")
        Files.writeString(module.resolve("index.js"), "legacy package")

        assertEquals(true, UserlandRuntime.legacyWorkspaceHasData(workspaceRoot, "file-chat"))
        // A chat that only ever had an npm install becomes a plain chat.
        assertEquals(false, UserlandRuntime.legacyWorkspaceHasData(workspaceRoot, "package-chat"))
        assertEquals(false, UserlandRuntime.legacyWorkspaceHasData(workspaceRoot, "other-chat"))
        assertEquals(0L, Files.list(workspaceRoot.resolve("package-chat")).use { it.count() })
        assertFalse(Files.exists(installRoot.resolve("file-chat")))
        assertEquals("legacy notes", Files.readString(file))
        assertEquals("legacy package", Files.readString(module.resolve("index.js")))
    }

    @Test
    fun aWorkspaceFolderNamedLikeAnInstallStageIsStillUserData() {
        val workspace = Files.createDirectories(workspaceRoot.resolve("chat/.install-user-dir"))
        Files.writeString(workspace.resolve("notes.txt"), "user file")
        assertEquals(true, UserlandRuntime.legacyWorkspaceHasData(workspaceRoot, "chat"))
    }

    @Test
    fun aReadFailureIsNotAbsence() {
        // A workspace entry that is not a directory, or a workspace root that is a link, cannot be classified.
        Files.createDirectories(workspaceRoot)
        Files.writeString(workspaceRoot.resolve("flat"), "not a directory")
        assertNull(UserlandRuntime.legacyWorkspaceHasData(workspaceRoot, "flat"))
        assertNull(UserlandRuntime.legacyWorkspaceHasData(workspaceRoot, "../workspaces/chat"))

        val real = Files.createDirectories(files.root.toPath().resolve("real/chat"))
        Files.writeString(real.resolve("notes.txt"), "kept")
        val linkedRoot = files.root.toPath().resolve("linked-workspaces")
        Files.createSymbolicLink(linkedRoot, real.parent)
        assertNull(UserlandRuntime.legacyWorkspaceHasData(linkedRoot, "chat"))
        assertTrue(Files.isSymbolicLink(linkedRoot))
        assertEquals("kept", Files.readString(real.resolve("notes.txt")))
    }

    private companion object {
        const val BUNDLE_DIGEST = "f41a1abafd7139e78a62e2f43d83e0bfc7e43534a1044503ca0e801a9a67a293"
    }
}
