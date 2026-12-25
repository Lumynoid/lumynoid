package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolTask
import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/** The one ordinary user of `shell_exec` and background processes: its profile, its HOME and the shared root it cannot write. */
class ShellUserTest {
    @get:Rule val files = TemporaryFolder()

    private val base: Path by lazy { files.root.toPath().toRealPath() }
    private val home: Path by lazy { Files.createDirectories(base.resolve("home")) }
    private val temp: Path by lazy { Files.createDirectories(base.resolve("tmp")) }

    // --- the profile, read by a real bash

    private class Ran(val code: Int, val out: String, val err: String)

    /** Runs [command] exactly as the guest does, with this machine's bash, [home] as HOME and [path] as the app's PATH. */
    private fun shell(command: String, path: String = "/usr/bin:/bin", input: String? = null): Ran {
        assumeTrue("no bash or coreutils on this machine", listOf("/bin/bash", "/usr/bin/timeout", "/usr/bin/mktemp", "/usr/bin/env").all { Files.isExecutable(Path.of(it)) })
        val out = Files.createTempFile(base, "out", "")
        val err = Files.createTempFile(base, "err", "")
        val process = ProcessBuilder(ShellUser.ARGV_PREFIX + command).directory(base.toFile()).apply {
            environment().clear()
            environment().putAll(mapOf("HOME" to home.toString(), "PATH" to path, "TMPDIR" to temp.toString()))
            redirectOutput(out.toFile())
            redirectError(err.toFile())
        }.start()
        process.outputStream.use { stream -> input?.let { stream.write(it.encodeToByteArray()) } }
        assertTrue("the command did not end", process.waitFor(40, TimeUnit.SECONDS))
        return Ran(process.exitValue(), Files.readString(out), Files.readString(err))
    }

    private fun profile(text: String, file: String = ".bashrc") {
        Files.writeString(home.resolve(file), text + "\n")
    }

    private fun leftovers() = temp.toFile().list()?.toList()

    @Test
    fun withoutAProfileACommandRunsAsBashDashCDoes() {
        val ran = shell("cat; echo \"\$0 \$#\"; echo problem >&2; nosuchcommand; exit 7", input = "input\n")
        assertEquals(7, ran.code)
        assertEquals("input\n/bin/bash 0\n", ran.out)
        assertEquals("problem\n/bin/bash: line 1: nosuchcommand: command not found\n", ran.err)
        assertEquals(2, shell("if").code)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun whatTheProfileExportsAndDefinesIsThereForTheCommand() {
        profile("export FROM_PROFILE='two\nlines = ok'; PRIVATE=1; . ~/.bashrc", ".profile")
        profile(
            """
            export TOOL_HOME="${'$'}HOME/.tool"
            export PATH="${'$'}TOOL_HOME/bin:${'$'}PATH"
            tool() { echo "tool ${'$'}1"; }
            shopt -s extglob
            is-letter() { [[ ${'$'}1 == @(a|b) ]] && echo letter; }
            """.trimIndent(),
        )
        val ran = shell("echo \"\$FROM_PROFILE\"; echo \"[\$PRIVATE]\"; tool one; is-letter a; echo \"\$PATH\"; env | grep -c -e BASH_ENV -e BASH_FUNC")
        assertEquals("two\nlines = ok\n[]\ntool one\nletter\n$home/.tool/bin:$home/.tool/bin:/usr/bin:/bin\n0\n", ran.out)
        assertEquals("", ran.err)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun aProfileWithTheUsualGuardForTerminalsIsReadToItsEndAndLeavesNoHistory() {
        // As in Debian's own ~/.bashrc; installers such as nvm's append their lines after it.
        profile("case \$- in\n    *i*) ;;\n      *) return;;\nesac\n[ -z \"\$PS1\" ] && return\nexport KEPT=yes; tool() { echo tool; }")
        val ran = shell("echo \"[\$KEPT]\"; tool; case \$- in *i*) echo interactive;; esac")
        assertEquals("[yes]\ntool\n", ran.out)
        assertEquals("", ran.err)
        assertEquals(listOf(".bashrc"), home.toFile().list()?.toList())
    }

    @Test
    fun onlyTheFirstLoginProfileIsReadAsBashDoes() {
        profile("export WHO=bash_profile", ".bash_profile")
        profile("export WHO=profile", ".profile")
        assertEquals("bash_profile\n", shell("echo \$WHO").out)
    }

    @Test
    fun aProfileThatPrintsReadsInputFailsOrExitsDoesNotTouchTheCommand() {
        val broken = mapOf(
            "echo noise; echo noise >&2; export KEPT=yes" to "yes",
            "cat; read -r line; export KEPT=yes" to "yes",
            "export KEPT=yes; exit 3" to "yes",
            "set -eu; export KEPT=yes; false; export KEPT=no" to "yes",
            "set -eu; export KEPT=yes; echo \$NOT_SET; export KEPT=no" to "yes",
            "export KEPT=yes\nif [ then" to "yes",
            "trap 'echo bye' EXIT; export KEPT=yes" to "",
            "export KEPT=yes; exec false" to "",
            "export PATH=/nowhere KEPT=yes" to "yes",
            "unset PATH; export KEPT=yes" to "yes",
            "export PATH= KEPT=yes" to "yes",
        )
        for ((text, kept) in broken) {
            profile(text)
            val ran = shell("cat; echo \"[\$KEPT]\"; false; ls -d /; exit 5", input = "input\n")
            assertEquals(text, "input\n[$kept]\n/\n", ran.out)
            assertEquals(text, "", ran.err)
            assertEquals(text, 5, ran.code)
            assertEquals(text, emptyList<String>(), leftovers())
        }
    }

    @Test
    fun aProfileWithErrexitStillHandsOverItsFunctions() {
        profile("set -e; tool() { echo tool; }; false; tool() { echo other; }")
        assertEquals("tool\n", shell("tool").out)
    }

    @Test
    fun theFoldersOfTheUsualPathStayReachableWhateverTheProfileSets() {
        profile("export PATH=/opt/tool:/bin")
        assertEquals("/opt/tool:/bin:/app/bin:/usr/bin\n", shell("echo \$PATH", path = "/app/bin:/usr/bin:/bin").out)
        // An empty entry would be the working folder, whose files must not stand in for the system's programs.
        profile("export PATH=")
        assertEquals("/usr/bin:/bin\n", shell("echo \$PATH").out)
    }

    @Test
    fun aProfileThatHangsIsSkippedWithANoteAndTheCommandRuns() {
        profile("export KEPT=yes; sleep 60")
        val started = System.nanoTime()
        val ran = shell("echo \"[\$KEPT]\"")
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 30)
        assertEquals("[]\n", ran.out)
        assertEquals("[~/.profile or ~/.bashrc took over 10 seconds and was skipped]\n", ran.err)
        assertEquals(0, ran.code)
        assertEquals(emptyList<String>(), leftovers())
    }

    // --- HOME

    @Test
    fun theHomeIsMadeOnceWithTheFoldersOfAFirstGlobalInstallAndLinksInItStay() {
        val folder = base.resolve("files/shell-home")
        val shellHome = ShellHome(folder)
        assertEquals(folder, shellHome.prepare())
        // npx in Debian's npm 9 stops with ENOENT (exit 254) without the lib folder of its prefix.
        assertEquals(setOf("bin", "lib"), folder.resolve(".local").toFile().list()?.toSet())

        forceDeleteTree(folder.resolve(".local"))
        val outside = Files.createDirectories(base.resolve("outside"))
        Files.createSymbolicLink(folder.resolve(".local"), outside)
        assertEquals(folder, shellHome.prepare())
        assertTrue(Files.isSymbolicLink(folder.resolve(".local")))
        assertEquals(emptyList<String>(), outside.toFile().list()?.toList())
    }

    @Test
    fun aLinkInPlaceOfTheHomeIsRefusedAndNotFollowed() {
        val outside = Files.createDirectories(base.resolve("outside"))
        Files.createSymbolicLink(base.resolve("shell-home"), outside)
        assertThrows(IOException::class.java) { ShellHome(base.resolve("shell-home")).prepare() }
        assertEquals(emptyList<String>(), outside.toFile().list()?.toList())
    }

    // --- the shared root

    private fun mode(path: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    private fun sharedRoot(): Path {
        val root = Files.createDirectories(base.resolve("root"))
        for (folder in listOf("etc", "usr/bin", "usr/lib/python3", "usr/lib/python3.13", "var/lib/dpkg", "var/tmp", "root")) Files.createDirectories(root.resolve(folder))
        Files.writeString(root.resolve("etc/passwd"), "root:x:0:0:root:/root:/bin/bash\nnobody:x:65534:65534:nobody:/nonexistent:/usr/sbin/nologin\n")
        Files.writeString(root.resolve("etc/group"), "root:x:0:")
        Files.writeString(root.resolve("usr/bin/tool"), "tool")
        Files.writeString(root.resolve("usr/lib/python3.txt"), "")
        Files.setPosixFilePermissions(root.resolve("var/tmp"), PosixFilePermissions.fromString("rwxrwxrwx"))
        Files.setPosixFilePermissions(root.resolve("root"), PosixFilePermissions.fromString("rwx------"))
        Files.createSymbolicLink(root.resolve("bin"), Path.of("usr/bin"))
        return root
    }

    @Test
    fun theSharedRootGetsTheUserAndItsDefaultsAndIsReadOnlyExceptWhereEverybodyMayWrite() {
        val root = sharedRoot()
        prepareShellRoot(root)
        assertTrue(Files.readString(root.resolve("etc/passwd")).endsWith("\nlumynoid:x:1000:1000:Lumynoid:/home/lumynoid:/bin/bash\n"))
        assertEquals("root:x:0:\nlumynoid:x:1000:\n", Files.readString(root.resolve("etc/group")))
        assertTrue(Files.isDirectory(root.resolve("home/lumynoid")))
        for (file in listOf("etc/npmrc", "usr/etc/npmrc")) assertEquals("prefix=/home/lumynoid/.local\n", Files.readString(root.resolve(file)))
        assertEquals("[global]\nbreak-system-packages = true\n", Files.readString(root.resolve("etc/pip.conf")))
        assertEquals(listOf("python3.13"), root.resolve("usr/local/lib").toFile().list()?.toList())
        assertTrue(Files.isRegularFile(root.resolve("usr/local/lib/python3.13/dist-packages/$WORKSPACE_PTH")))

        val writable = Files.walk(root).use { paths ->
            paths.filter { !Files.isSymbolicLink(it) && OWNER_WRITE in Files.getPosixFilePermissions(it) }.toList()
        }
        // The stamp is the app's own and says nothing a command could gain from.
        assertEquals(setOf(root.resolve("var/tmp"), root.resolve(SHELL_ROOT_STAMP)), writable.toSet())
        assertEquals("r-x------", mode(root.resolve("root")))
    }

    @Test
    fun aCopyForAnInstallHasTheModesFromBeforeThePreparationAlsoAfterOneThatWasCutShort() {
        val root = sharedRoot()
        val modes = mapOf(
            "usr/bin/tool" to "rwxr-xr-x", "etc/sudoers" to "r--r-----", "etc/secret" to "---------", "var/closed" to "r-xr-xr-x",
            "var/none" to "---------", "etc" to "rwxr-xr-x", "usr/lib/python3.13" to "rwx------",
        )
        for (file in listOf("etc/sudoers", "etc/secret")) Files.writeString(root.resolve(file), "x")
        for (folder in listOf("var/closed", "var/none")) Files.createDirectory(root.resolve(folder))
        for ((path, mode) in modes) Files.setPosixFilePermissions(root.resolve(path), PosixFilePermissions.fromString(mode))
        prepareShellRoot(root)
        assertEquals("r-xr-xr-x", mode(root.resolve("usr/bin/tool")))
        // A second run after an interruption must not take the modes it finds for the ones from before.
        withOwnerAccess(root, OWNER_WRITE) { Files.delete(root.resolve(SHELL_ROOT_STAMP)) }

        for (stage in listOf("cut-short", "finished")) {
            val copy = Files.createDirectories(base.resolve(stage))
            runBlocking { copyPreparedRoot(root, copy) }
            assertEquals(stage, modes, modes.mapValues { (path, _) -> mode(copy.resolve(path)) })
            assertTrue(stage, OWNER_WRITE in Files.getPosixFilePermissions(copy))
            assertFalse(stage, Files.exists(copy.resolve(SHELL_ROOT_STAMP)) || Files.exists(copy.resolve(SHELL_ROOT_READ_ONLY)))
            prepareShellRoot(root)
        }
    }

    @Test
    fun aPreparedRootIsLeftAloneAndASecondPreparationKeepsWhatIsThere() {
        val root = sharedRoot()
        Files.writeString(root.resolve("etc/npmrc"), "registry=https://example.invalid/\n")
        Files.writeString(root.resolve("etc/passwd"), "root:x:0:0:root:/root:/bin/bash\nowner:x:1000:1000::/home/owner:/bin/bash\n")
        prepareShellRoot(root)
        val accounts = Files.readString(root.resolve("etc/passwd"))
        assertFalse(ShellUser.NAME in accounts)
        assertEquals("registry=https://example.invalid/\n", Files.readString(root.resolve("etc/npmrc")))

        withOwnerAccess(root.resolve("etc"), OWNER_WRITE) { Files.delete(root.resolve("etc/pip.conf")) }
        prepareShellRoot(root)
        assertFalse(Files.exists(root.resolve("etc/pip.conf")))

        // Interrupted before the stamp: everything runs again on folders that are already read-only.
        withOwnerAccess(root, OWNER_WRITE) { Files.delete(root.resolve(SHELL_ROOT_STAMP)) }
        prepareShellRoot(root)
        assertTrue(Files.exists(root.resolve("etc/pip.conf")))
        assertEquals(accounts, Files.readString(root.resolve("etc/passwd")))
        assertEquals("root:x:0:\nlumynoid:x:1000:\n", Files.readString(root.resolve("etc/group")))
        assertFalse(OWNER_WRITE in Files.getPosixFilePermissions(root.resolve("etc")))
        assertFalse(OWNER_WRITE in Files.getPosixFilePermissions(root))
    }

    @Test
    fun linksInTheSharedRootAreNotFollowedWhenItIsPrepared() {
        val root = sharedRoot()
        val outside = Files.createDirectories(base.resolve("outside"))
        Files.writeString(outside.resolve("passwd"), "")
        Files.delete(root.resolve("etc/passwd"))
        Files.createSymbolicLink(root.resolve("etc/passwd"), outside.resolve("passwd"))
        Files.createSymbolicLink(root.resolve("etc/npmrc"), outside.resolve("npmrc"))
        Files.createSymbolicLink(root.resolve("usr/etc"), outside)
        Files.createSymbolicLink(root.resolve("home"), outside)
        prepareShellRoot(root)
        assertEquals(listOf("passwd"), outside.toFile().list()?.toList())
        assertEquals("", Files.readString(outside.resolve("passwd")))
        assertTrue(OWNER_WRITE in Files.getPosixFilePermissions(outside))
    }

    /** Runs a real Python with the user site a run gets, when one is on this machine; skipped otherwise. */
    @Test
    fun debiansPythonPrefersTheWorkspaceToTheHomeAndAVirtualEnvironmentSeesNeither() {
        val python = Path.of("/usr/bin/python3")
        assumeTrue("no Python on this machine", Files.isExecutable(python))
        fun run(program: Path, vararg arguments: String): Pair<Int, String> {
            val process = ProcessBuilder(listOf(program.toString()) + arguments).redirectErrorStream(true).directory(base.toFile()).apply {
                environment().keys.removeAll { it.startsWith("PYTHON") }
                environment()["HOME"] = home.toString()
            }.start()
            val output = process.inputStream.bufferedReader().readText().trim()
            return process.waitFor() to output
        }
        val version = run(python, "-c", "import sys; print('python%d.%d' % sys.version_info[:2])").second
        val user = Files.createDirectories(home.resolve(".local/lib/$version/site-packages"))
        val prefix = base.resolve("pip")
        // This machine has no /workspace and its own site folders are not ours to change, so the file stands in the user site here.
        Files.writeString(user.resolve(WORKSPACE_PTH), workspacePth("/usr/local/lib/$version/dist-packages").replace(PIP_PREFIX_GUEST, prefix.toString()))
        Files.writeString(user.resolve("lumynoid_probe.py"), "WHERE = 'home'\n")
        val probe = "import lumynoid_probe; print(lumynoid_probe.WHERE)"
        assertEquals("without the folder nothing is added", 0 to "home", run(python, "-c", probe))
        assertEquals(0 to "False", run(python, "-c", "import sys; print('$prefix' in sys.path)"))

        Files.createDirectories(prefix)
        Files.writeString(prefix.resolve("lumynoid_probe.py"), "WHERE = 'workspace'\n")
        val project = Files.createDirectories(base.resolve("project/src"))
        Files.writeString(project.resolve("lumynoid_editable.py"), "WHERE = 'project'\n")
        // As `pip install -e` leaves it in the folder.
        Files.writeString(prefix.resolve("__editable__.probe.pth"), "$project\n")
        assertEquals(0 to "workspace", run(python, "-c", probe))
        assertEquals(0 to "project", run(python, "-c", "import lumynoid_editable; print(lumynoid_editable.WHERE)"))
        // The standard library still comes first.
        assertEquals(0 to "True", run(python, "-c", "import os, sys; print(sys.path.index(os.path.dirname(os.__file__)) < sys.path.index('$prefix'))"))

        val (code, output) = run(python, "-m", "venv", "--without-pip", "own")
        assumeTrue("this Python makes no virtual environments: $output", code == 0)
        val own = base.resolve("own/bin/python3")
        val missing = run(own, "-c", probe)
        assertTrue(missing.second, missing.first != 0 && "ModuleNotFoundError" in missing.second)
    }

    // --- the launch

    /** The runtime with a supervisor that only runs the program and a PRoot that prints its arguments. */
    @Test
    fun aShellCommandIsLaunchedAsTheOrdinaryUserAndAPackageToolAsFakeRoot() {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")))
        fun script(path: Path, text: String): Path {
            Files.createDirectories(path.parent)
            Files.writeString(path, text)
            return Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        val spec = RootfsSpec("debian-trixie-minbase-20261121-r1", "rootfs.tar.gz", 1L, "9abe69af1d07826ba8c6b9c9dcd6e380eaf7926891b37117f10026778faf1407")
        val processes = UserlandProcesses(script(base.resolve("supervisor.sh"), "#!/bin/sh\nexec \"\$@\"\n"))
        script(base.resolve("native/libproot.so"), "#!/bin/sh\nfor a in \"\$@\"; do echo \"<\$a>\"; done\necho \"HOME=\$HOME USER=\$USER\"\n")
        val root = Files.createDirectories(base.resolve("package-env/root"))
        Files.writeString(root.resolve(PackagePlans.ROOT_MARKER), "${spec.version} ${spec.sha256}\n")
        val runtime = UserlandRuntime(
            base.resolve("native"), base.resolve("workspaces"), base.resolve("scratch"),
            GlibcEnvironment(RootfsInstaller(base.resolve("userland-glibc"), spec, RootfsSource { error("no download") }, processes), "https://example.invalid/x"),
            processes,
        )
        val context = ToolContext("task", "chat", WorkspaceScope.ChatScratch("chat"))
        val tool = runtime.tools(ToolTask(context, TaskRequest(Origin.User, "chat", "hello"))).single { it.name == "shell_exec" }
        val output = runBlocking { tool.execute(buildJsonObject { put("command", "npm install -g cowsay") }, context) }.output
        assertTrue(output, "<-i>\n<1000:1000>\n<--link2symlink>\n" in output)
        assertFalse(output, "<-0>" in output)
        // The host path of the shared HOME is not shown to the model.
        assertTrue(output, "<<host-path>:/home/lumynoid>" in output)
        assertFalse(output, base.toString() in output)
        assertTrue(output, "HOME=/home/lumynoid USER=lumynoid" in output)
        assertTrue(Files.isDirectory(base.resolve("shell-home/.local/lib")))

        val asRoot = runBlocking { runtime.startGlibcGuest(context, listOf("/usr/bin/dpkg", "-l"), emptyMap(), root).await(30_000) }
        val arguments = (asRoot as ProcessResult.Exited).output
        assertTrue(arguments, "<-0>\n<--link2symlink>\n" in arguments)
        assertFalse(arguments, "<-i>" in arguments)
    }
}
