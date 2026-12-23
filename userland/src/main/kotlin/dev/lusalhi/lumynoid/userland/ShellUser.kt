package dev.lusalhi.lumynoid.userland

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE

/*
 * Who `shell_exec` and background processes run as (AD-28, AD-29): one ordinary user of one computer, the same in every chat and
 * project, as a person is on their own laptop.
 *
 * - The user is not root, and the shared root is not writable for it ([prepareShellRoot]). Every package manager then
 *   does by itself what it does on a laptop: an install without `-g` stays in the folder it runs in, and `npm install -g`,
 *   `yarn global add`, `pnpm add -g`, `uv tool install`, `cargo install` and the like go under HOME. As (fake) root they chose
 *   the system folders of the shared root instead, past the install card, the staging copy and the rollback.
 * - HOME is one folder on the host for all chats and projects ([ShellHome]), so what is installed there is there everywhere.
 * - The user's own `~/.profile` and `~/.bashrc` are read before each command ([ARGV_PREFIX]), so an installer that adds a PATH line
 *   there works, and a person or an agent can change any default.
 *
 * The app sets no package manager variables: a variable beats every config file and reaches every child process, so
 * `npm config set prefix` would do nothing and a virtual environment's pip would install outside it.
 */
internal object ShellUser {
    const val NAME = "lumynoid"
    const val ID = 1000
    const val HOME_GUEST = "/home/$NAME"

    /** Like [GlibcGuest.PROOT_OPTIONS] without fake root. Files the app owns look like this user's own. */
    val PROOT_OPTIONS = listOf("-i", "$ID:$ID", "--link2symlink")

    /** The folders a run finds programs in, before the user's profile adds its own: this workspace's, the user's, the system's. */
    private val PATH = listOf(
        "$PIP_PREFIX_GUEST/bin", "$NPM_PREFIX_GUEST/node_modules/.bin", "$NPM_PREFIX_GUEST/bin", "$HOME_GUEST/.local/bin",
        GlibcGuest.ENVIRONMENT.getValue("PATH"),
    ).joinToString(":")

    /**
     * What every run sees over the guest's base environment. NODE_PATH lets Node find what `shell_package_install` put in the
     * workspace and in the shared environment, which are no project's `node_modules`; [ESM_NODE_OPTIONS] does the same for
     * `import`. Python finds the workspace's packages through [WORKSPACE_PTH].
     */
    val ENVIRONMENT: Map<String, String> = mapOf(
        "HOME" to HOME_GUEST,
        "USER" to NAME,
        "LOGNAME" to NAME,
        "SHELL" to "/bin/bash",
        "PATH" to PATH,
        "NODE_PATH" to listOf(
            "$NPM_PREFIX_GUEST/node_modules", "$NPM_PREFIX_GUEST/lib/node_modules", "$HOME_GUEST/.local/lib/node_modules",
            "$GLOBAL_NPM_GUEST/node_modules",
        ).joinToString(":"),
        "NODE_OPTIONS" to ESM_NODE_OPTIONS,
    )

    /** How long the user's profile may take before a command runs without it. */
    private const val PROFILE_SECONDS = 10

    /**
     * Reads the user's profile, then becomes `bash --noprofile --norc -c <command>` with what the profile exported and the
     * functions it defined (nvm is one).
     *
     * One broken line must not break every later command of every chat, so the profile runs in a bash of its own, like the editors
     * that take a login shell's environment do: it can print, fail, call `exit`, wait for input or hang without touching the
     * command. That bash is interactive (`-i`), as in a terminal, because many a `~/.bashrc` stops early in any other, and
     * `setsid` keeps it off a terminal the app itself may have. Its output is dropped, after [PROFILE_SECONDS] it is killed with a
     * note on stderr, and the folders of the usual PATH stay reachable whatever it sets. Without a profile nothing of this runs.
     */
    private val PROFILE_LOADER = """
        if [ -r ~/.bash_profile ] || [ -r ~/.bash_login ] || [ -r ~/.profile ] || [ -r ~/.bashrc ]; then
          if d=${'$'}(/usr/bin/mktemp -d 2> /dev/null); then
            { /usr/bin/setsid /usr/bin/timeout -s KILL $PROFILE_SECONDS /bin/bash --noprofile --norc -i -c '
              __lumynoid_dump() {
                set +eu
                /usr/bin/env -0 > "${'$'}1/env"
                unset -f __lumynoid_dump
                { echo "unset BASH_ENV; /usr/bin/rm -rf \"${'$'}1\""; shopt -p extglob; declare -f; } > "${'$'}1/functions"
              }
              trap "__lumynoid_dump \"${'$'}1\"" EXIT
              for f in ~/.bash_profile ~/.bash_login ~/.profile; do
                [ -r "${'$'}f" ] && { . "${'$'}f"; break; }
              done
              [ -r ~/.bashrc ] && . ~/.bashrc
            ' profile "${'$'}d" < /dev/null; } > /dev/null 2>&1
            s=${'$'}?
            if [ -r "${'$'}d/functions" ]; then
              p=${'$'}PATH
              while IFS= read -r -d '' v; do
                case ${'$'}{v%%=*} in
                  '' | [0-9]* | *[!A-Za-z0-9_]* | BASH_ENV | ENV | BASHOPTS | SHELLOPTS | PWD | OLDPWD | SHLVL | _) ;;
                  *) export "${'$'}v" ;;
                esac
              done 2> /dev/null < "${'$'}d/env"
              IFS=:
              for v in ${'$'}p; do
                case ":${'$'}PATH:" in *":${'$'}v:"*) ;; *) PATH=${'$'}{PATH:+${'$'}PATH:}${'$'}v ;; esac
              done
              unset IFS
              export PATH BASH_ENV="${'$'}d/functions"
            else
              /usr/bin/rm -rf "${'$'}d"
              [ ${'$'}s = 137 ] && echo "[~/.profile or ~/.bashrc took over $PROFILE_SECONDS seconds and was skipped]" >&2
            fi
          fi
        fi
        exec /bin/bash --noprofile --norc -c "${'$'}1"
    """.trimIndent()

    /** The command line follows as the last argument; error messages and exit codes are those of `bash -c <command>`. */
    val ARGV_PREFIX = listOf("/bin/bash", "--noprofile", "--norc", "-c", PROFILE_LOADER, "bash")
}

/**
 * The one HOME of every shell command and background process, `files/shell-home/`, outside every workspace, so deleting a chat or a
 * project leaves it. Its real path is what the guest gets: link2symlink records absolute host paths.
 */
internal class ShellHome(private val directory: Path) {
    /**
     * The folder, created on first use with the `~/.local` folders of a first global install: PATH names `bin`, and Debian's npm 9
     * stops `npx` with ENOENT (exit 254) while `lib` is missing. The rest belongs to the user: a link or a file in their place stays.
     */
    fun prepare(): Path {
        if (!Files.exists(directory, NOFOLLOW_LINKS)) Files.createDirectories(directory)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw IOException("The shell's home is not a folder")
        val home = directory.toRealPath()
        if (':' in home.toString()) throw IOException("Invalid shell home path")
        makeOwnerAccessible(home)
        val local = home.resolve(".local")
        if (createFolder(local)) for (name in listOf("bin", "lib")) createFolder(local.resolve(name))
        return home
    }

    /** Whether [folder] is a real folder now; the guest may have left its parent without write access. */
    private fun createFolder(folder: Path): Boolean = try {
        Files.createDirectory(folder)
        true
    } catch (_: IOException) {
        Files.isDirectory(folder, NOFOLLOW_LINKS)
    }

    companion object {
        const val DIRECTORY = "shell-home"
    }
}

// --- the shared root as this user sees it

/** Says that [prepareShellRoot] finished on this root. A staging copy drops it, so the next command prepares what an install made. */
internal const val SHELL_ROOT_STAMP = ".lumynoid-shell-user"
private const val SHELL_ROOT_VERSION = "1\n"

/** What was read-only for its owner before [prepareShellRoot] made the rest so: one path a line, relative to the root. */
internal const val SHELL_ROOT_READ_ONLY = ".lumynoid-shell-read-only"

/**
 * npm's default `prefix`: where `npm install -g` puts packages, and the folder yarn links its global programs into. Debian's npm
 * would use /usr/local, and any other npm started with Debian's Node /usr. `~/.npmrc` and `npm config set prefix` win over it, and
 * a Node from nvm reads neither file.
 */
internal const val NPM_DEFAULTS = "prefix=${ShellUser.HOME_GUEST}/.local\n"
internal val NPM_DEFAULTS_FILES = listOf("etc/npmrc", "usr/etc/npmrc")

/**
 * Lets a bare `pip install` work outside a virtual environment: Debian's pip refuses it, to protect the system's own packages. This
 * user cannot write those, so pip installs under `~/.local`.
 */
internal const val PIP_DEFAULTS = "[global]\nbreak-system-packages = true\n"
internal const val PIP_DEFAULTS_FILE = "etc/pip.conf"

/** The file that lets Debian's Python find the workspace's packages. A virtual environment does not read it. */
internal const val WORKSPACE_PTH = "lumynoid-workspace.pth"

/**
 * [WORKSPACE_PTH] for the site folder [site]: adds the workspace's pip folder with its own `.pth` files and moves it before `~/.local`
 * and /usr/local, so a package installed for this workspace wins over the one for every chat. One line, because Python runs each
 * `import` line of a `.pth` file on its own.
 */
internal fun workspacePth(site: String): String =
    "import os, site, sys; a = list(sys.path); site.addsitedir('$PIP_PREFIX_GUEST'); " +
        "b = sys.path[len(a):] if os.path.isdir('$PIP_PREFIX_GUEST') else []; " +
        "i = min([len(a), *map(a.index, filter(a.__contains__, (site.USER_SITE, '$site')))]); sys.path[:] = a[:i] + b + a[i:]\n"

/**
 * Gets the shared [root] ready for [ShellUser] once after every change to it: the user's passwd and group lines, the mount point of
 * HOME, the pip and npm defaults, and then nothing in it writable for its owner, except what everybody may write such as /var/tmp.
 * Call it under the environment lock. An install or a removal undoes the last part in its copy ([copyPreparedRoot]).
 *
 * So the system looks to a package manager as it does to any ordinary user. This is no security boundary: the app's Linux user owns
 * the files and PRoot cannot mount read-only, so a command can still take the permission back.
 */
internal fun prepareShellRoot(root: Path) {
    if (readSmall(root.resolve(SHELL_ROOT_STAMP), 64L)?.decodeToString() == SHELL_ROOT_VERSION) return
    addAccount(root, "etc/passwd", "${ShellUser.NAME}:x:${ShellUser.ID}:${ShellUser.ID}:Lumynoid:${ShellUser.HOME_GUEST}:/bin/bash")
    addAccount(root, "etc/group", "${ShellUser.NAME}:x:${ShellUser.ID}:")
    folderIn(root, ShellUser.HOME_GUEST.removePrefix("/"))
    NPM_DEFAULTS_FILES.forEach { writeDefault(root, it, NPM_DEFAULTS) }
    writeDefault(root, PIP_DEFAULTS_FILE, PIP_DEFAULTS)
    for (python in debianPythons(root)) {
        val site = "usr/local/lib/$python/dist-packages"
        writeDefault(root, "$site/$WORKSPACE_PTH", workspacePth("/$site"))
    }
    // Written before the first permission goes, so a run cut short in between still knows what was read-only from the start.
    val readOnly = root.resolve(SHELL_ROOT_READ_ONLY)
    if (!Files.exists(readOnly, NOFOLLOW_LINKS)) {
        val paths = ArrayList<String>()
        visitOwned(root) { path, mode -> if (OWNER_WRITE !in mode) paths += root.relativize(path).toString() }
        withOwnerAccess(root, OWNER_WRITE) { Files.write(readOnly, paths.joinToString("") { "$it\n" }.encodeToByteArray()) }
    }
    entriesOf(root).forEach { entry -> visitOwned(entry, ::takeOwnerWrite) }
    withOwnerAccess(root, OWNER_WRITE) { Files.write(root.resolve(SHELL_ROOT_STAMP), SHELL_ROOT_VERSION.encodeToByteArray()) }
    takeOwnerWrite(root, Files.getPosixFilePermissions(root, NOFOLLOW_LINKS))
}

/** [copyRootfsTree] for an install or a removal: the copy has the permissions [prepareShellRoot] took, and is not prepared itself. */
internal suspend fun copyPreparedRoot(source: Path, target: Path) {
    val readOnly = readSmall(source.resolve(SHELL_ROOT_READ_ONLY), 16L shl 20)?.decodeToString()?.lines()?.filterTo(HashSet()) { it.isNotEmpty() }
    copyRootfsTree(source, target) { path, mode ->
        if (readOnly == null || source.relativize(path).toString() in readOnly) mode else mode + OWNER_WRITE
    }
    for (file in listOf(SHELL_ROOT_STAMP, SHELL_ROOT_READ_ONLY)) Files.deleteIfExists(target.resolve(file))
}

/** Adds [line] to an account file unless its name or its id is taken: a user the owner made before stays what it is. */
private fun addAccount(root: Path, file: String, line: String) {
    val path = root.resolve(file)
    if (!Files.isDirectory(path.parent, NOFOLLOW_LINKS)) return
    val text = readSmall(path, 1L shl 20)?.decodeToString() ?: return
    val (name, _, id) = line.split(':')
    val taken = text.lines().map { it.split(':') }.any { it[0] == name || it.getOrNull(2) == id }
    if (taken) return
    val separator = if (text.isEmpty() || text.endsWith("\n")) "" else "\n"
    withOwnerAccess(path, OWNER_WRITE) { Files.write(path, "$separator$line\n".encodeToByteArray(), APPEND, NOFOLLOW_LINKS) }
}

/** Writes a default the first time only: what the owner or a package put there stays, and a link is never followed. */
private fun writeDefault(root: Path, file: String, text: String) {
    val folder = folderIn(root, file.substringBeforeLast('/')) ?: return
    val path = folder.resolve(file.substringAfterLast('/'))
    if (Files.exists(path, NOFOLLOW_LINKS)) return
    withOwnerAccess(folder, OWNER_WRITE) { Files.write(path, text.encodeToByteArray(), CREATE_NEW, WRITE) }
}

/** The folder [relative] in [root], with missing folders created; null when a link or a file is in the way. */
private fun folderIn(root: Path, relative: String): Path? {
    var current = root
    for (name in relative.split('/')) {
        val next = current.resolve(name)
        if (!Files.exists(next, NOFOLLOW_LINKS)) {
            try {
                withOwnerAccess(current, OWNER_WRITE, OWNER_EXECUTE) { Files.createDirectory(next) }
            } catch (_: FileAlreadyExistsException) {
                return null
            }
        }
        if (!Files.isDirectory(next, NOFOLLOW_LINKS)) return null
        current = next
    }
    return current
}

/** Calls [visit] with [path] and everything in it that has a mode of its own (folders after what they hold, never links). */
private fun visitOwned(path: Path, visit: (Path, Set<PosixFilePermission>) -> Unit) {
    val attributes = Files.readAttributes(path, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
    if (attributes.isDirectory) {
        withOwnerAccess(path, OWNER_READ, OWNER_EXECUTE) { entriesOf(path).forEach { visitOwned(it, visit) } }
    } else if (!attributes.isRegularFile) {
        return
    }
    visit(path, attributes.permissions())
}

private fun takeOwnerWrite(path: Path, mode: Set<PosixFilePermission>) {
    if (OWNER_WRITE in mode && OTHERS_WRITE !in mode) Files.setPosixFilePermissions(path, mode - OWNER_WRITE)
}

/** The folder names of Debian's Pythons in [root], such as `python3.13`; empty while no Python is installed. */
internal fun debianPythons(root: Path): List<String> {
    val lib = safeChild(root, "usr/lib") ?: return emptyList()
    return entriesOf(lib).filter { PYTHON_VERSION.matches(it.fileName.toString()) && Files.isDirectory(it, NOFOLLOW_LINKS) }
        .map { it.fileName.toString() }.sorted()
}

private val PYTHON_VERSION = Regex("python3\\.[0-9]+")
