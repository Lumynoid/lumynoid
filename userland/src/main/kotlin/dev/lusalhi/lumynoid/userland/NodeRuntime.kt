package dev.lusalhi.lumynoid.userland

import android.content.res.AssetManager
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Properties

/**
 * The pinned Node.js release behind the built-in operations (Epic 2). The official glibc arm64 tarball is downloaded once into
 * its own app folder and bound into the guest at [GUEST_ROOT]; it is never part of the shared base rootfs, so a project's
 * package root, which is a copy of that rootfs, does not carry it. npm is the one inside the tarball.
 */
internal class NodeRuntime(val installer: RootfsInstaller, val sourceUrl: String) {
    val spec: RootfsSpec get() = installer.spec

    /** The installed Node tree on the host, or null until it is downloaded and verified. */
    fun locate(): Path? = installer.locate()

    companion object {
        const val PROPERTIES = "lumynoid-userland-node.properties"

        /** Where the Node tree appears inside a built-in guest. */
        const val GUEST_ROOT = "/opt/lumynoid/node"
        const val NODE = "$GUEST_ROOT/bin/node"

        /** npm runs through node by path: the `bin/npm` symlink starts with `#!/usr/bin/env node`, which needs a PATH entry. */
        const val NPM_CLI = "$GUEST_ROOT/lib/node_modules/npm/bin/npm-cli.js"

        /** An empty per-session folder, so a built-in guest never writes to the shared base rootfs. */
        const val GUEST_HOME = "/lumynoid/home"

        /** Host-to-guest binds of a built-in guest: the caller's binds, the Node tree and the base rootfs's device and /proc binds. */
        fun guestBinds(nodeRoot: Path, binds: Map<String, String>): Map<String, String> =
            binds + (nodeRoot.toString() to GUEST_ROOT) + GlibcGuest.BINDS

        /** The base glibc environment with Node on PATH and HOME and TMPDIR in the per-session [GUEST_HOME]; [overrides] win. */
        fun guestEnvironment(overrides: Map<String, String>): Map<String, String> =
            GlibcGuest.ENVIRONMENT + mapOf(
                "PATH" to "$GUEST_ROOT/bin:${GlibcGuest.ENVIRONMENT.getValue("PATH")}",
                "HOME" to GUEST_HOME,
                "TMPDIR" to GUEST_HOME,
                "NPM_CONFIG_UPDATE_NOTIFIER" to "false",
            ) + overrides

        /**
         * Makes the guest folders a built-in guest binds over ([GUEST_ROOT], [GUEST_HOME]) exist in the base [rootfs], as empty
         * directories of at least mode 755, before PRoot starts. PRoot creates a missing bind point with mode 0 and removes it
         * on a clean exit only; a guest killed on a timeout would leave a mode-000 folder that later breaks copying the base
         * rootfs into a project root. Idempotent; never follows a link and touches nothing but these two paths.
         */
        fun prepareBindPoints(rootfs: Path) {
            for (guestPath in listOf(GUEST_ROOT, GUEST_HOME)) {
                var directory = rootfs
                for (name in guestPath.trim('/').split('/')) {
                    directory = directory.resolve(name)
                    try {
                        Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(BIND_POINT_MODE))
                    } catch (_: FileAlreadyExistsException) {
                    }
                    if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw IOException("The runtime environment is damaged")
                    val permissions = Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS)
                    if (!permissions.containsAll(BIND_POINT_MODE)) {
                        // Top-down, so a repaired folder can be entered before its child is looked at.
                        Files.setPosixFilePermissions(directory, permissions + BIND_POINT_MODE)
                    }
                }
            }
        }

        private val BIND_POINT_MODE = PosixFilePermissions.fromString("rwxr-xr-x")

        /** Reads the pinned spec and its download URL, which must be the `nodejs.org` address of that exact tarball. */
        fun load(assets: AssetManager): Pair<RootfsSpec, String> {
            val values = Properties()
            assets.open(PROPERTIES).use(values::load)
            return parse(values)
        }

        fun parse(values: Properties): Pair<RootfsSpec, String> {
            val spec = RootfsSpec.from(values)
            val url = checkNotNull(values.getProperty("url")) { "The Node download URL is missing" }
            require(url == "https://nodejs.org/dist/v${spec.version}/${spec.asset}") { "Unexpected Node download URL" }
            return spec to url
        }
    }
}
