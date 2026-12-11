package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.ToolContext
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * The pip and npm commands the package tools run in a guest: resolve without installing, install exactly a plan, uninstall.
 * Each call gets a host [scratch] folder bound at `/tmp` with HOME, the npm cache and npm's config files inside it, so nothing
 * of a call is left in the environment and no config file a program wrote in the environment changes what pip or npm does.
 * Only Debian's own runtimes run: `python3 -m pip` (python3-pip) and `npm`.
 */
internal class LanguageOperations(
    private val guest: ShellGuest,
    private val registries: PackageRegistries,
    private val redact: (String) -> String,
) {
    sealed interface NpmPlan {
        data class Resolved(val manifest: String, val lockfile: String, val packages: List<ResolvedPackage>) : NpmPlan
        data class Rejected(val reason: String) : NpmPlan
    }

    /** `pip install --dry-run --report` in [root]. A workspace plan resolves as `--target` does: the whole closure. */
    suspend fun resolvePip(context: ToolContext, root: Path, scratch: Path, specs: List<LanguageSpec>, location: PackageLocation): LanguageResolution {
        prepare(scratch)
        val target = if (location == PackageLocation.WORKSPACE) listOf("--target", "/tmp/target") else emptyList()
        val argv = PIP + listOf("install", "--dry-run", "--quiet", "--report", "/tmp/report.json") + PIP_COMMON + target + specs.map { it.text }
        when (val result = guest.run(context, argv, "/tmp", root, binds(scratch, null), environment(), PLAN_TIMEOUT_MILLIS)) {
            ProcessResult.Deadline -> return LanguageResolution.Rejected("Resolving the pip packages exceeded its deadline.")
            is ProcessResult.Exited -> if (result.code != 0) return LanguageResolution.Rejected(pipFailureReason(redact(result.output)))
        }
        val report = readSmall(scratch.resolve("report.json"), REPORT_LIMIT)?.decodeToString()
            ?: return LanguageResolution.Rejected("pip wrote no report this app can read.")
        return resolvePipReport(specs, report, registries)
    }

    /**
     * `npm install --package-lock-only --save-exact` in a copy of the location's package list ([previousManifest], whose
     * dependencies are kept) and lockfile, so the plan covers everything `npm ci` will install there afterwards.
     */
    suspend fun resolveNpm(
        context: ToolContext,
        root: Path,
        scratch: Path,
        specs: List<LanguageSpec>,
        previousManifest: String?,
        previousLockfile: String?,
    ): NpmPlan {
        prepare(scratch)
        val project = Files.createDirectory(scratch.resolve("project"))
        val kept = previousManifest?.let(::npmManifestDependencies).orEmpty()
        Files.write(project.resolve("package.json"), npmManifest(kept).encodeToByteArray())
        if (previousLockfile != null && kept.isNotEmpty()) Files.write(project.resolve("package-lock.json"), previousLockfile.encodeToByteArray())
        val argv = NPM + listOf("install", "--package-lock-only", "--save-exact") + NPM_COMMON + specs.map { it.text }
        when (val result = guest.run(context, argv, "/tmp/project", root, binds(scratch, null), environment(), PLAN_TIMEOUT_MILLIS)) {
            ProcessResult.Deadline -> return NpmPlan.Rejected("Resolving the npm packages exceeded its deadline.")
            is ProcessResult.Exited -> if (result.code != 0) return NpmPlan.Rejected(npmFailureReason(redact(result.output)))
        }
        val manifest = readSmall(project.resolve("package.json"), MANIFEST_LIMIT)?.decodeToString()
        val lockfile = readSmall(project.resolve("package-lock.json"), LOCKFILE_LIMIT)?.decodeToString()
        if (manifest == null || lockfile == null) return NpmPlan.Rejected("npm wrote no package list or lockfile this app can read.")
        return when (val resolution = resolveNpmLock(specs, manifest, lockfile, previousLockfile, registries)) {
            is LanguageResolution.Rejected -> NpmPlan.Rejected(resolution.reason)
            is LanguageResolution.Resolved -> NpmPlan.Resolved(manifest, lockfile, resolution.packages)
        }
    }

    /**
     * Installs exactly the planned wheels into [root] with `--no-deps --require-hashes`: into `/usr/local` for a global plan,
     * or, when [intoTarget], with `--target` into a fresh folder of [scratch] that the caller merges into the workspace prefix.
     * Null on success, otherwise the reason.
     */
    suspend fun installPip(context: ToolContext, root: Path, scratch: Path, packages: List<ResolvedPackage>, intoTarget: Boolean): String? {
        prepare(scratch)
        // Each line names the approved wheel URL, so pip installs exactly the planned file and never asks the index again.
        Files.write(scratch.resolve("requirements.txt"), packages.joinToString("") { "${it.name} @ ${it.url} --hash=sha256:${it.hash}\n" }.encodeToByteArray())
        // A workspace install goes into a fresh, empty folder in the scratch; the caller merges it into the workspace prefix,
        // because `pip --target --upgrade` would replace whole folders such as `bin/` and drop other packages' launchers.
        val destination = if (intoTarget) listOf("--target", "/tmp/$PIP_TARGET_DIR") else listOf("--break-system-packages")
        val argv = PIP + listOf("install", "--no-deps", "--require-hashes", "--root-user-action=ignore") + PIP_COMMON + destination +
            listOf("-r", "/tmp/requirements.txt")
        return run(context, argv, "/tmp", root, binds(scratch, null), INSTALL_TIMEOUT_MILLIS, "Installing the planned pip packages")
    }

    /** `npm ci` from the lockfile already written in [projectGuest] (a guest path). Null on success, otherwise the reason. */
    suspend fun installNpm(context: ToolContext, root: Path, scratch: Path, projectGuest: String, workspace: Path?): String? {
        prepare(scratch)
        return run(context, NPM + listOf("ci") + NPM_COMMON, projectGuest, root, binds(scratch, workspace), INSTALL_TIMEOUT_MILLIS, "Installing the planned npm packages")
    }

    /** `pip uninstall` of global packages in [root]. Null on success, otherwise the reason. */
    suspend fun uninstallPip(context: ToolContext, root: Path, scratch: Path, names: List<String>): String? {
        prepare(scratch)
        val argv = PIP + listOf("uninstall", "-y", "--no-input", "--disable-pip-version-check", "--break-system-packages") + names
        return run(context, argv, "/tmp", root, binds(scratch, null), REMOVE_TIMEOUT_MILLIS, "Removing the pip packages")
    }

    private suspend fun run(
        context: ToolContext,
        argv: List<String>,
        cwd: String,
        root: Path,
        binds: Map<String, String>,
        timeout: Long,
        step: String,
    ): String? = when (val result = guest.run(context, argv, cwd, root, binds, environment(), timeout)) {
        ProcessResult.Deadline -> "$step exceeded its deadline."
        is ProcessResult.Exited -> if (result.code == 0) null else "$step failed (exit ${result.code}). ${redact(result.output).trim().takeLast(1_200)}"
    }

    private fun binds(scratch: Path, workspace: Path?): Map<String, String> = buildMap {
        workspace?.let { put(it.toString(), WORKSPACE_GUEST) }
        put(scratch.toString(), "/tmp")
    }

    private fun prepare(scratch: Path) {
        val home = scratch.resolve("home")
        if (!Files.isDirectory(home, NOFOLLOW_LINKS)) Files.createDirectory(home)
        for (file in listOf("npmrc-user", "npmrc-global")) {
            if (!Files.isRegularFile(scratch.resolve(file), NOFOLLOW_LINKS)) Files.write(scratch.resolve(file), ByteArray(0))
        }
    }

    private val PIP_COMMON = listOf(
        "--only-binary=:all:", "--no-cache-dir", "--disable-pip-version-check", "--no-input", "--progress-bar", "off",
        "--index-url", registries.pipIndex,
    )
    private val NPM_COMMON = listOf("--ignore-scripts", "--no-audit", "--no-fund", "--registry=${registries.npmRegistry}")

    companion object {
        val PIP = listOf("/usr/bin/python3", "-B", "-m", "pip")
        val NPM = listOf("/usr/bin/npm")
        const val PLAN_TIMEOUT_MILLIS = 10 * 60_000L
        const val INSTALL_TIMEOUT_MILLIS = 30 * 60_000L
        const val REMOVE_TIMEOUT_MILLIS = 15 * 60_000L
        const val REPORT_LIMIT = 16L shl 20
        const val MANIFEST_LIMIT = 1L shl 20
        const val LOCKFILE_LIMIT = 8L shl 20

        /**
         * What every pip and npm call of the package tools runs with: HOME, temporary files, the npm cache and npm's config
         * files in the scratch at /tmp, pip's config files off, and no bytecode written into the environment. The base guest
         * environment adds `UV_THREADPOOL_SIZE=1`, so npm runs with one libuv worker (see [GlibcGuest]). Never
         * `PIP_BREAK_SYSTEM_PACKAGES`: only a global install passes `--break-system-packages` itself.
         */
        fun environment(): Map<String, String> = mapOf(
            "HOME" to "/tmp/home",
            "TMPDIR" to "/tmp",
            "PYTHONDONTWRITEBYTECODE" to "1",
            "PIP_CONFIG_FILE" to "/dev/null",
            "npm_config_cache" to "/tmp/npm-cache",
            "npm_config_userconfig" to "/tmp/npmrc-user",
            "npm_config_globalconfig" to "/tmp/npmrc-global",
            "npm_config_update_notifier" to "false",
        )

        fun npmFailureReason(output: String): String {
            val lines = output.lines().map { it.trim() }
            if (lines.any { it.contains("E404") }) return "npm did not find a requested package or version in the registry. Check the name and version."
            val errors = lines.filter { it.startsWith("npm ERR!") || it.startsWith("npm error") }.take(4).joinToString(" ") { it.take(200) }
            return "npm could not plan the request. " + errors.ifEmpty { output.trim().takeLast(400) }
        }
    }
}
