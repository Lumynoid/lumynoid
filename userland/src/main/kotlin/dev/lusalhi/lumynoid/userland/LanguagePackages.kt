package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * pip and npm packages (story 6.18, AD-28). A package is identified by its ecosystem and name. Debian packages go to the shared
 * environment; pip and npm packages go either to the scope's workspace prefix or to `/usr/local` in the shared environment.
 * Everything here is pure or reads only files the caller names, so it is unit tested without a guest.
 */
internal enum class Ecosystem(val wire: String) {
    DEB("deb"), PIP("pip"), NPM("npm");

    companion object {
        fun of(wire: String): Ecosystem? = entries.firstOrNull { it.wire == wire }
    }
}

/** Where a pip or npm plan installs: the scope's workspace prefix, or `/usr/local` in the shared environment. */
internal enum class PackageLocation(val wire: String) {
    WORKSPACE("workspace"), GLOBAL("global");

    companion object {
        fun of(wire: String): PackageLocation? = entries.firstOrNull { it.wire == wire }
    }
}

/** The `location` value of a pip/npm card, stored in events, so these never change. The app shows the matching sentence. */
/** The card key of a pip or npm plan, which contacts PyPI or the npm registry instead of Debian. */
const val PACKAGE_CARD_PLAN_REGISTRY = "package_plan_registry"

/** The card key of an install into a project's or chat's workspace; a global install keeps `package_install`. */
const val PACKAGE_CARD_INSTALL_WORKSPACE = "package_install_workspace"

const val PACKAGE_LOCATION_GLOBAL = "global"
const val PACKAGE_LOCATION_PROJECT = "project_workspace"
const val PACKAGE_LOCATION_CHAT = "chat_workspace"

internal fun locationCardValue(scope: WorkspaceScope, location: PackageLocation): String = when (location) {
    PackageLocation.GLOBAL -> PACKAGE_LOCATION_GLOBAL
    PackageLocation.WORKSPACE -> when (scope) {
        is WorkspaceScope.Project -> PACKAGE_LOCATION_PROJECT
        is WorkspaceScope.ChatScratch -> PACKAGE_LOCATION_CHAT
    }
}

/** One requested pip or npm package: a name and an optional exact version. Never a range, tag, URL, path, extra or marker. */
internal data class LanguageSpec(val ecosystem: Ecosystem, val name: String, val version: String?) {
    /** The identity of the package: PEP 503 normalized for pip, the name itself for npm. */
    val key: String get() = if (ecosystem == Ecosystem.PIP) LanguageNames.pipNormalize(name) else name

    /** The form the package manager takes on its command line. */
    val text: String get() = when {
        version == null -> name
        ecosystem == Ecosystem.PIP -> "$name==$version"
        else -> "$name@$version"
    }

    companion object {
        fun parse(ecosystem: Ecosystem, text: String): LanguageSpec? = when (ecosystem) {
            Ecosystem.DEB -> null
            Ecosystem.PIP -> LanguageNames.PIP_SPEC.matchEntire(text)?.let { match ->
                LanguageSpec(Ecosystem.PIP, match.groupValues[1], match.groupValues[2].ifEmpty { null })
            }
            Ecosystem.NPM -> LanguageNames.NPM_SPEC.matchEntire(text)?.let { match ->
                val name = match.groupValues[1]
                if (name.length > LanguageNames.NPM_NAME_LIMIT) null else LanguageSpec(Ecosystem.NPM, name, match.groupValues[2].ifEmpty { null })
            }
        }
    }
}

internal object LanguageNames {
    private const val PIP_NAME = "[A-Za-z0-9](?:[A-Za-z0-9._-]{0,98}[A-Za-z0-9])?"
    const val PIP_VERSION_TEXT = "[0-9][0-9A-Za-z.!+_-]{0,63}"
    val PIP_SPEC = Regex("($PIP_NAME)(?:==($PIP_VERSION_TEXT))?")
    val PIP_VERSION = Regex(PIP_VERSION_TEXT)

    /** A PEP 503 normalized name: lower case, runs of `-`, `_` and `.` as one `-`. */
    val PIP_NORMALIZED = Regex("[a-z0-9](?:[a-z0-9-]{0,98}[a-z0-9])?")
    private val PIP_SEPARATORS = Regex("[-_.]+")
    fun pipNormalize(name: String): String = name.lowercase().replace(PIP_SEPARATORS, "-")

    const val NPM_NAME_LIMIT = 214
    private const val NPM_SEGMENT = "[a-z0-9][a-z0-9._~-]{0,213}"
    const val NPM_NAME_TEXT = "(?:@$NPM_SEGMENT/)?$NPM_SEGMENT"
    const val NPM_VERSION_TEXT = "[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?"
    val NPM_NAME = Regex(NPM_NAME_TEXT)
    val NPM_SPEC = Regex("($NPM_NAME_TEXT)(?:@($NPM_VERSION_TEXT))?")
    val NPM_VERSION = Regex(NPM_VERSION_TEXT)

    /** A lockfile path without its leading `node_modules/`: `cowsay`, `@scope/x`, `yargs/node_modules/string-width`. */
    val NPM_PATH = Regex("$NPM_NAME_TEXT(?:/node_modules/$NPM_NAME_TEXT)*")

    /** The package name at the end of an npm lockfile path (with or without its leading `node_modules/`). */
    fun npmNameOf(path: String): String = path.substringAfterLast("node_modules/")

    /** The name of a removal request: a bare name, normalized for pip. Null when it is not a valid name. */
    fun removalName(ecosystem: Ecosystem, text: String): String? = when (ecosystem) {
        Ecosystem.DEB -> text.takeIf(PackagePlans.PACKAGE_NAME::matches)
        Ecosystem.PIP -> LanguageSpec.parse(Ecosystem.PIP, text)?.takeIf { it.version == null }?.key
        Ecosystem.NPM -> LanguageSpec.parse(Ecosystem.NPM, text)?.takeIf { it.version == null }?.name
    }
}

/**
 * The registries pip and npm resolutions may point at: PyPI and the npm registry, nothing else. A test may replace them with a
 * local server, as the apt checks do with their proxy; the product never does.
 */
internal data class PackageRegistries(
    /** The pip `--index-url`. */
    val pipIndex: String = "https://pypi.org/simple",
    /** `scheme://host[:port]` origins a wheel URL may use. */
    val pipOrigins: Set<String> = setOf("https://files.pythonhosted.org", "https://pypi.org"),
    /** The npm `--registry`, with its trailing slash; every tarball URL starts with it. */
    val npmRegistry: String = "https://registry.npmjs.org/",
) {
    /** The hosts the card names for each ecosystem before anything is resolved. */
    fun label(ecosystem: Ecosystem): String = when (ecosystem) {
        Ecosystem.DEB -> PackagePlans.SOURCES.joinToString(", ")
        Ecosystem.PIP -> (listOf(pipIndex) + pipOrigins.sorted()).mapNotNull(::hostOf).distinct().joinToString(", ")
        Ecosystem.NPM -> hostOf(npmRegistry).orEmpty()
    }

    /** A wheel download address: an allowed origin, a `.whl` path, and nothing that could redirect or hide a part. */
    fun pipAllowed(url: String): Boolean {
        val uri = plainUri(url) ?: return false
        return originOf(uri) in pipOrigins && uri.rawPath.endsWith(".whl") && !uri.rawPath.contains("..")
    }

    /** A tarball of [packageName] in the npm registry: `<registry><name>/-/<file>.tgz`. */
    fun npmAllowed(url: String, packageName: String): Boolean {
        val uri = plainUri(url) ?: return false
        val registry = plainUri(npmRegistry) ?: return false
        if (originOf(uri) != originOf(registry)) return false
        val path = uri.rawPath
        val prefix = registry.rawPath.ifEmpty { "/" } + packageName + "/-/"
        return path.startsWith(prefix) && path.endsWith(".tgz") && !path.contains("..") && '/' !in path.removePrefix(prefix)
    }

    companion object {
        val DEFAULT = PackageRegistries()

        private fun plainUri(url: String): URI? {
            val uri = try {
                URI(url)
            } catch (_: Exception) {
                return null
            }
            if (uri.scheme != "https" && uri.scheme != "http") return null
            if (uri.rawQuery != null || uri.rawFragment != null || uri.rawUserInfo != null || uri.host == null) return null
            return uri
        }

        private fun originOf(uri: URI): String = "${uri.scheme}://${uri.host}" + if (uri.port == -1) "" else ":${uri.port}"

        fun hostOf(url: String): String? = plainUri(url)?.host
    }
}

/**
 * A pip wheel or npm tarball of a plan. [name] is the PEP 503 name for pip, and the lockfile path without its leading
 * `node_modules/` for npm (a package may appear more than once in an npm tree). [hash] is the wheel's SHA-256 in hex, or the
 * tarball's `sha512-` integrity. [size] is null when the registry's answer does not say.
 */
internal data class ResolvedPackage(val name: String, val version: String, val url: String, val hash: String, val size: Long?) {
    fun validFor(ecosystem: Ecosystem, registries: PackageRegistries): Boolean = when (ecosystem) {
        Ecosystem.DEB -> false
        Ecosystem.PIP -> LanguageNames.PIP_NORMALIZED.matches(name) && LanguageNames.PIP_VERSION.matches(version) &&
            PlannedPackage.SHA256.matches(hash) && registries.pipAllowed(url)
        Ecosystem.NPM -> LanguageNames.NPM_PATH.matches(name) && LanguageNames.NPM_VERSION.matches(version) &&
            NPM_INTEGRITY.matches(hash) && registries.npmAllowed(url, LanguageNames.npmNameOf(name))
    } && (size == null || size >= 0)

    override fun toString() = "$name $version"

    companion object {
        val NPM_INTEGRITY = Regex("sha512-[A-Za-z0-9+/]{86}==")
    }
}

internal sealed interface LanguageResolution {
    /** [alreadyInstalled] are requested names the environment already satisfies (pip, global only). */
    data class Resolved(val packages: List<ResolvedPackage>, val alreadyInstalled: List<String>) : LanguageResolution
    data class Rejected(val reason: String) : LanguageResolution
}

/**
 * Turns pip's `install --dry-run --report` JSON into planned wheels, or a clear reason. Every artifact must be a wheel from an
 * allowed origin with a SHA-256; direct, VCS and local requirements are refused. Pure, so it is unit tested.
 */
internal fun resolvePipReport(requested: List<LanguageSpec>, report: String, registries: PackageRegistries): LanguageResolution {
    val root = try {
        Json.parseToJsonElement(report) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: return LanguageResolution.Rejected("pip wrote a report this app cannot read.")
    val install = root["install"] as? JsonArray ?: return LanguageResolution.Rejected("pip wrote a report without an install list.")
    val packages = mutableListOf<ResolvedPackage>()
    val requestedByPip = mutableSetOf<String>()
    for (element in install) {
        val item = element as? JsonObject ?: return LanguageResolution.Rejected("pip wrote a report this app cannot read.")
        val metadata = item["metadata"] as? JsonObject
        val rawName = metadata?.text("name")
        val version = metadata?.text("version")
        if (rawName == null || version == null) return LanguageResolution.Rejected("pip listed a package without a name or version.")
        val name = LanguageNames.pipNormalize(rawName)
        val download = item["download_info"] as? JsonObject
            ?: return LanguageResolution.Rejected("pip listed $name without a download address.")
        if ((item["is_direct"] as? JsonPrimitive)?.booleanOrNull == true || "vcs_info" in download || "dir_info" in download) {
            return LanguageResolution.Rejected("$name comes from a direct, version-control or local source, which is not allowed.")
        }
        val url = download.text("url") ?: return LanguageResolution.Rejected("pip listed $name without a download address.")
        val archive = download["archive_info"] as? JsonObject
        val sha256 = (archive?.get("hashes") as? JsonObject)?.text("sha256")
            ?: archive?.text("hash")?.takeIf { it.startsWith("sha256=") }?.removePrefix("sha256=")
            ?: return LanguageResolution.Rejected("pip listed $name without a SHA-256.")
        if (!registries.pipAllowed(url)) {
            return LanguageResolution.Rejected("$name resolved to a download outside PyPI (${PackageRegistries.hostOf(url) ?: "an invalid address"}), which is not allowed.")
        }
        val resolved = ResolvedPackage(name, version, url, sha256, null)
        if (!resolved.validFor(Ecosystem.PIP, registries)) return LanguageResolution.Rejected("$name has a name, version or digest this app cannot record.")
        packages += resolved
        if ((item["requested"] as? JsonPrimitive)?.booleanOrNull == true) requestedByPip += name
    }
    if (packages.map { it.name }.toSet().size != packages.size) return LanguageResolution.Rejected("pip listed a package twice.")
    if (packages.size > PackagePlans.MAX_PLAN_PACKAGES) return LanguageResolution.Rejected("The request needs too many packages.")
    val already = mutableListOf<String>()
    for (spec in requested) {
        val planned = packages.firstOrNull { it.name == spec.key }
        when {
            planned == null -> already += spec.text
            spec.key !in requestedByPip -> return LanguageResolution.Rejected("pip did not resolve ${spec.text} as a requested package.")
            spec.version != null && planned.version != spec.version ->
                return LanguageResolution.Rejected("pip resolved ${spec.name} to ${planned.version}, not ${spec.version}.")
        }
    }
    if (packages.isEmpty()) {
        return LanguageResolution.Rejected("Already installed: ${already.joinToString(", ")}. Nothing to plan.")
    }
    return LanguageResolution.Resolved(packages, already)
}

/** The first lines of pip's error that say why it could not resolve, with a plain explanation for a missing wheel. */
internal fun pipFailureReason(output: String): String {
    val missing = Regex("No matching distribution found for ([^\\s]+)").find(output)?.groupValues?.get(1)
    if (missing != null) {
        return "pip found no wheel of $missing for this phone (arm64 Linux) or pure Python. Packages that only ship source code " +
            "are not installed, because building them is not allowed. Check the name and version."
    }
    val errors = output.lines().map { it.trim() }.filter { it.startsWith("ERROR:") }.take(3).joinToString(" ") { it.take(200) }
    return "pip could not plan the request. " + errors.ifEmpty { output.trim().takeLast(400) }
}

/** One package of an npm lockfile (`lockfileVersion` 3). [path] keeps its leading `node_modules/`. */
internal data class NpmLockEntry(
    val path: String,
    val version: String,
    val url: String?,
    val integrity: String?,
    /** The names this package needs: `dependencies`, `optionalDependencies` and `peerDependencies`. */
    val needs: Set<String>,
    val optional: Boolean,
    val inBundle: Boolean,
) {
    val name: String get() = LanguageNames.npmNameOf(path)
    val display: String get() = path.removePrefix("node_modules/")
}

/** A parsed npm lockfile: the root's dependencies and every package, each checked against the registry allowlist. */
internal class NpmLock(val text: String, val rootDependencies: Map<String, String>, val entries: Map<String, NpmLockEntry>, val json: JsonObject) {
    /** What `npm ci` downloads: every entry that is not inside another package's tarball. */
    val resolved: List<ResolvedPackage>
        get() = entries.values.filter { !it.inBundle }.sortedBy { it.path }
            .map { ResolvedPackage(it.display, it.version, checkNotNull(it.url), checkNotNull(it.integrity), null) }

    /** The lockfile path a package named [dependency] needed by the package at [from] resolves to, as Node looks it up. */
    fun lookup(from: String, dependency: String): String? {
        var base = from
        while (true) {
            val candidate = if (base.isEmpty()) "node_modules/$dependency" else "$base/node_modules/$dependency"
            if (candidate in entries) return candidate
            if (base.isEmpty()) return null
            val cut = base.lastIndexOf("/node_modules/")
            base = if (cut < 0) "" else base.substring(0, cut)
        }
    }

    companion object {
        const val MAX_ENTRIES = 2_000

        /** Parses and checks [text]; any entry this app cannot verify throws [IllegalArgumentException] with a reason. */
        fun parse(text: String, registries: PackageRegistries): NpmLock {
            val root = try {
                Json.parseToJsonElement(text).jsonObject
            } catch (_: Exception) {
                throw IllegalArgumentException("npm wrote a lockfile this app cannot read.")
            }
            require((root["lockfileVersion"] as? JsonPrimitive)?.intOrNull == 3) { "npm wrote a lockfile version this app does not support." }
            val packages = root["packages"] as? JsonObject ?: throw IllegalArgumentException("npm wrote a lockfile without packages.")
            require(packages.size <= MAX_ENTRIES + 1) { "The request needs too many packages." }
            val rootEntry = packages[""] as? JsonObject ?: throw IllegalArgumentException("npm wrote a lockfile without its root.")
            val rootDependencies = dependencyMap(rootEntry["dependencies"])
            for ((name, version) in rootDependencies) {
                require(LanguageNames.NPM_NAME.matches(name) && LanguageNames.NPM_VERSION.matches(version)) {
                    "The package list names $name $version, which is not an exact registry version."
                }
            }
            val entries = linkedMapOf<String, NpmLockEntry>()
            for ((path, element) in packages) {
                if (path.isEmpty()) continue
                val entry = element as? JsonObject ?: throw IllegalArgumentException("npm wrote a lockfile this app cannot read.")
                require(path.startsWith("node_modules/") && LanguageNames.NPM_PATH.matches(path.removePrefix("node_modules/"))) {
                    "npm listed a package at $path, which is not a registry package path."
                }
                val name = LanguageNames.npmNameOf(path)
                require((entry["link"] as? JsonPrimitive)?.booleanOrNull != true) { "$name is a link to a local folder, which is not allowed." }
                entry.text("name")?.let { require(it == name) { "$name is an alias for $it, which is not allowed." } }
                val version = entry.text("version") ?: throw IllegalArgumentException("npm listed $name without a version.")
                require(LanguageNames.NPM_VERSION.matches(version)) { "$name has a version this app cannot record." }
                val inBundle = (entry["inBundle"] as? JsonPrimitive)?.booleanOrNull == true
                val url = entry.text("resolved")
                val integrity = entry.text("integrity")
                if (!inBundle) {
                    require(url != null && integrity != null) { "npm listed $name without a download address and integrity." }
                    require(registries.npmAllowed(url, name)) {
                        "$name resolved to a download outside the npm registry (${PackageRegistries.hostOf(url) ?: "an invalid address"}), which is not allowed."
                    }
                    require(ResolvedPackage.NPM_INTEGRITY.matches(integrity)) { "$name has no single sha512 integrity." }
                }
                val needs = listOf("dependencies", "optionalDependencies", "peerDependencies")
                    .flatMap { dependencyMap(entry[it]).keys }.toSet()
                entries[path] = NpmLockEntry(path, version, url, integrity, needs, (entry["optional"] as? JsonPrimitive)?.booleanOrNull == true, inBundle)
            }
            return NpmLock(text, rootDependencies, entries, root)
        }

        private fun dependencyMap(element: JsonElement?): Map<String, String> {
            val map = element as? JsonObject ?: return emptyMap()
            return map.mapValues { (name, value) ->
                (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw IllegalArgumentException("npm listed $name oddly.")
            }
        }
    }
}

/**
 * Checks an npm resolution: the package list (`package.json`) and lockfile `npm install --package-lock-only --save-exact`
 * wrote. Every requested name is a root dependency at an exact version, every package comes from the registry with an
 * integrity, and the root of the lockfile matches the package list. Pure, so it is unit tested.
 */
internal fun resolveNpmLock(
    requested: List<LanguageSpec>,
    manifest: String,
    lockfile: String,
    previousLockfile: String?,
    registries: PackageRegistries,
): LanguageResolution {
    val lock = try {
        NpmLock.parse(lockfile, registries)
    } catch (e: IllegalArgumentException) {
        return LanguageResolution.Rejected(e.message ?: "npm wrote a lockfile this app cannot verify.")
    }
    val dependencies = npmManifestDependencies(manifest)
        ?: return LanguageResolution.Rejected("npm wrote a package list this app cannot read.")
    if (dependencies != lock.rootDependencies) return LanguageResolution.Rejected("npm wrote a lockfile that does not match its package list.")
    for (spec in requested) {
        val pinned = dependencies[spec.name] ?: return LanguageResolution.Rejected("npm did not add ${spec.text} to the package list.")
        if (spec.version != null && pinned != spec.version) return LanguageResolution.Rejected("npm resolved ${spec.name} to $pinned, not ${spec.version}.")
        val top = lock.entries["node_modules/${spec.name}"]
        if (top == null || top.version != pinned) return LanguageResolution.Rejected("npm did not resolve ${spec.text} at the top of the tree.")
    }
    if (previousLockfile != null && previousLockfile == lockfile) {
        return LanguageResolution.Rejected("Already installed: ${requested.joinToString(", ") { it.text }}. Nothing to plan.")
    }
    return LanguageResolution.Resolved(lock.resolved, emptyList())
}

/** The root dependencies of an app-managed `package.json`: every name at an exact version, or null when it is anything else. */
internal fun npmManifestDependencies(manifest: String): Map<String, String>? {
    val root = try {
        Json.parseToJsonElement(manifest) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: return null
    val dependencies = root["dependencies"] ?: return emptyMap()
    val map = dependencies as? JsonObject ?: return null
    return map.mapValues { (name, value) ->
        val version = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (!LanguageNames.NPM_NAME.matches(name) || !LanguageNames.NPM_VERSION.matches(version)) return null
        version
    }
}

/** The app-managed `package.json`: private, no scripts, only exact registry versions. */
internal fun npmManifest(dependencies: Map<String, String>): String = buildJsonObject {
    put("name", "lumynoid-packages")
    put("version", "1.0.0")
    put("private", true)
    put("dependencies", buildJsonObject { dependencies.toSortedMap().forEach { (name, version) -> put(name, version) } })
}.toString()

/** The npm removal: what goes, the lockfile and package list that remain, and the paths deleted from `node_modules`. */
internal sealed interface NpmRemovalResolution {
    data class Resolved(
        val requested: List<RemovedPackage>,
        val alsoRemoved: List<RemovedPackage>,
        /** Lockfile paths, with their leading `node_modules/`. */
        val removedPaths: List<String>,
        val manifest: String,
        val lockfile: String,
    ) : NpmRemovalResolution

    data class Rejected(val reason: String) : NpmRemovalResolution
}

/**
 * Removes root dependencies from the global npm tree: the requested packages and every package no remaining root dependency
 * reaches (Node's lookup, nested `node_modules` first). Pure: nothing is downloaded or resolved again.
 */
internal fun resolveNpmRemoval(requested: List<String>, lock: NpmLock): NpmRemovalResolution {
    val asked = requested.distinct().sorted()
    for (name in asked) {
        if (name !in lock.rootDependencies || "node_modules/$name" !in lock.entries) {
            return NpmRemovalResolution.Rejected("$name is not an npm package installed for all chats and projects.")
        }
    }
    val remaining = lock.rootDependencies - asked.toSet()
    val reached = mutableSetOf<String>()
    val queue = ArrayDeque<String>()
    for (name in remaining.keys) lock.lookup("", name)?.let { if (reached.add(it)) queue += it }
    while (queue.isNotEmpty()) {
        val path = queue.removeFirst()
        for (dependency in lock.entries.getValue(path).needs) {
            lock.lookup(path, dependency)?.let { if (reached.add(it)) queue += it }
        }
    }
    // A requested package that a remaining one still needs would stay on disk, so the removal could never match its plan.
    asked.firstOrNull { "node_modules/$it" in reached }?.let { name ->
        return NpmRemovalResolution.Rejected(
            "$name is needed by another npm package installed for all chats and projects; remove that one too.",
        )
    }
    val removed = lock.entries.keys.filter { it !in reached }
    val top = asked.map { "node_modules/$it" }.toSet()
    fun entryOf(path: String) = lock.entries.getValue(path).let { RemovedPackage(it.display, it.version, Ecosystem.NPM) }
    val packages = buildJsonObject {
        for ((path, value) in (lock.json["packages"] as JsonObject)) {
            if (path in removed) continue
            if (path.isEmpty()) {
                val rootEntry = value.jsonObject
                put("", JsonObject(rootEntry + ("dependencies" to JsonObject(remaining.toSortedMap().mapValues { JsonPrimitive(it.value) }))))
            } else {
                put(path, value)
            }
        }
    }
    val lockfile = Json.encodeToString(JsonObject.serializer(), JsonObject(lock.json + ("packages" to packages)))
    return NpmRemovalResolution.Resolved(
        asked.map { entryOf("node_modules/$it") },
        removed.filter { it !in top }.sorted().map(::entryOf),
        removed.sorted(),
        npmManifest(remaining),
        lockfile,
    )
}

/** An installed pip distribution: its `*.dist-info` folder and what its metadata says. */
internal data class PipDist(val directory: Path, val name: String, val version: String, val requires: Set<String>, val sizeBytes: Long)

/** The `*.dist-info` folders directly in [site], read without following links. Folders whose metadata cannot be read are skipped. */
internal fun readPipDists(site: Path): List<PipDist> {
    if (!Files.isDirectory(site, NOFOLLOW_LINKS)) return emptyList()
    val folders = Files.newDirectoryStream(site).use { stream ->
        stream.filter { it.fileName.toString().endsWith(".dist-info") && Files.isDirectory(it, NOFOLLOW_LINKS) }
    }
    return folders.mapNotNull { folder ->
        val metadata = readSmall(folder.resolve("METADATA"), 4L shl 20)?.decodeToString() ?: return@mapNotNull null
        val headers = metadata.lineSequence().takeWhile { it.isNotEmpty() }.toList()
        fun header(key: String) = headers.firstOrNull { it.startsWith("$key:") }?.substringAfter(':')?.trim()
        val name = header("Name")?.let(LanguageNames::pipNormalize)?.takeIf(LanguageNames.PIP_NORMALIZED::matches) ?: return@mapNotNull null
        val version = header("Version")?.takeIf(LanguageNames.PIP_VERSION::matches) ?: return@mapNotNull null
        val requires = headers.filter { it.startsWith("Requires-Dist:") }.mapNotNull { line ->
            val requirement = line.substringAfter(':').trim()
            // An optional extra's requirement is only installed when the extra is asked for.
            if (Regex("extra\\s*==").containsMatchIn(requirement.substringAfter(';', ""))) return@mapNotNull null
            Regex("^[A-Za-z0-9._-]+").find(requirement)?.value?.let(LanguageNames::pipNormalize)
        }.toSet()
        val size = readSmall(folder.resolve("RECORD"), 16L shl 20)?.decodeToString()?.lineSequence()
            ?.sumOf { it.substringAfterLast(',').trim().toLongOrNull() ?: 0L } ?: 0L
        PipDist(folder, name, version, requires, size)
    }.sortedBy { it.directory.fileName.toString() }
}

/** `usr/local/lib/python3.*\/dist-packages` of a root: where global pip packages live. */
internal fun globalPipSites(root: Path): List<Path> {
    val lib = root.resolve("usr/local/lib")
    if (!Files.isDirectory(lib, NOFOLLOW_LINKS)) return emptyList()
    return Files.newDirectoryStream(lib).use { stream ->
        stream.filter { PYTHON_DIR.matches(it.fileName.toString()) && Files.isDirectory(it, NOFOLLOW_LINKS) }.sorted()
    }.map { it.resolve("dist-packages") }.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
}

/** Every pip distribution installed in [globalPipSites] of [root]. */
internal fun globalPipDists(root: Path): List<PipDist> = globalPipSites(root).flatMap(::readPipDists)

/** The guest paths of [globalPipSites]; a run puts them after the workspace prefix in PYTHONPATH. */
internal fun globalPipGuestSites(root: Path): List<String> = globalPipSites(root).map { "/" + root.relativize(it).toString() }

private val PYTHON_DIR = Regex("python3(?:\\.[0-9]+)?")

/**
 * The global pip packages removing [requested] takes with it, mirroring the Debian removal: packages left with a requirement
 * only removed ones met, then requirements of the removed set that no staying package needs and the owner did not ask for.
 * Requirements match by normalized name; versions and markers other than extras are ignored, so a package is kept whenever it
 * might be needed.
 */
internal fun resolvePipRemoval(requested: List<String>, dists: List<PipDist>, requestedList: Set<String>): RemovalResolution {
    val installed = dists.associateBy { it.name }
    if (installed.size != dists.size) return RemovalResolution.Rejected("Two versions of one pip package are installed; remove nothing until that is fixed.")
    val asked = requested.distinct().sorted()
    for (name in asked) if (name !in installed) return RemovalResolution.Rejected("$name is not a pip package installed for all chats and projects.")
    val removed = asked.toMutableSet()
    do {
        var changed = false
        for ((name, dist) in installed) {
            if (name in removed || dist.requires.none { it in removed }) continue
            removed += name
            changed = true
        }
    } while (changed)
    val closure = mutableSetOf<String>()
    val queue = ArrayDeque(removed)
    while (queue.isNotEmpty()) {
        for (dependency in installed.getValue(queue.removeFirst()).requires) {
            if (dependency in installed && dependency !in removed && closure.add(dependency)) queue += dependency
        }
    }
    val orphans = (closure - requestedList).toMutableSet()
    do {
        val staying = installed.keys - removed - orphans
        val needed = staying.flatMapTo(mutableSetOf()) { installed.getValue(it).requires }
    } while (orphans.removeAll(needed))
    removed += orphans
    if (removed.size > PackagePlans.MAX_PLAN_PACKAGES) return RemovalResolution.Rejected("The removal would take too many packages with it.")
    fun entryOf(name: String) = RemovedPackage(name, installed.getValue(name).version, Ecosystem.PIP)
    return RemovalResolution.Resolved(
        asked.map(::entryOf),
        (removed - asked.toSet()).sorted().map(::entryOf),
        removed.sumOf { installed.getValue(it).sizeBytes },
    )
}

/** The app-managed npm project under `/usr/local` that holds every global npm package, and its bins' link prefix. */
internal const val GLOBAL_NPM_DIR = "usr/local/lib/lumynoid-npm"
internal const val GLOBAL_NPM_GUEST = "/$GLOBAL_NPM_DIR"
private const val NPM_BIN_TARGET = "../lib/lumynoid-npm/node_modules/.bin/"

/** The workspace prefixes, as the guest sees them. The host folders come from [WorkspaceDirectories.prefix]. */
internal const val WORKSPACE_GUEST = "/workspace"
internal const val PIP_PREFIX_GUEST = "$WORKSPACE_GUEST/${WorkspaceDirectories.PREFIX_ROOT}/pip"

/** The fresh folder in an install's scratch that a workspace pip install writes to before it is merged into the prefix. */
internal const val PIP_TARGET_DIR = "target"

/**
 * Moves what pip installed into [target] into the workspace [prefix]: `bin/` file by file, replacing same-named launchers, and
 * every other top-level entry whole, as pip does. Nothing is followed through a link.
 */
internal fun mergePipTarget(target: Path, prefix: Path) {
    if (!Files.isDirectory(target, NOFOLLOW_LINKS)) return
    val entries = Files.newDirectoryStream(target).use { it.toList() }
    for (entry in entries) {
        val name = entry.fileName.toString()
        if (name == "bin" && Files.isDirectory(entry, NOFOLLOW_LINKS)) {
            val bin = realDirectories(prefix, "bin")
            for (launcher in Files.newDirectoryStream(entry).use { it.toList() }) {
                val destination = bin.resolve(launcher.fileName.toString())
                deleteEntry(destination)
                Files.move(launcher, destination, NOFOLLOW_LINKS)
            }
        } else {
            val destination = prefix.resolve(name)
            deleteEntry(destination)
            Files.move(entry, destination, NOFOLLOW_LINKS)
        }
    }
}

internal const val NPM_PREFIX_GUEST = "$WORKSPACE_GUEST/${WorkspaceDirectories.PREFIX_ROOT}/npm"

/**
 * The resolve hook behind [ESM_NODE_OPTIONS]. Node's `import` ignores NODE_PATH, so a bare name it cannot find the usual way
 * (from the importing file's own `node_modules` folders upward) is tried again as if imported from inside each NODE_PATH folder,
 * in order. Other errors, relative paths, URLs and `#` imports are left as they were.
 */
private fun nodePathResolve(async: Boolean): String {
    val (function, wait) = if (async) "async function" to "await " else "function" to ""
    return """$function resolve(specifier, context, next) {
  try { return ${wait}next(specifier, context); } catch (error) {
    if (error?.code !== "ERR_MODULE_NOT_FOUND" || /^[./#]|^[a-z][a-z0-9+.-]*:/i.test(specifier)) throw error;
    for (const folder of (process.env.NODE_PATH || "").split(":").filter(Boolean)) {
      try { return ${wait}next(specifier, { ...context, parentURL: pathToFileURL(folder + "/../_.mjs").href }); } catch {}
    }
    throw error;
  }
}"""
}

/**
 * Loads the NODE_PATH fallback above into every node a run starts: in-thread through `module.registerHooks` where Node has it
 * (22.15 and later, where `module.register` is deprecated), else through `module.register` (Debian trixie's Node 20). It is a
 * data URL, so there is no file a run could change for the next one; the percent-encoding leaves no space or quote for
 * NODE_OPTIONS to split on.
 */
internal val ESM_NODE_OPTIONS: String = "--import=" + javascriptDataUrl(
    """import * as module from "node:module";
import { pathToFileURL } from "node:url";
if (module.registerHooks) module.registerHooks({ resolve: ${nodePathResolve(async = false)} });
else module.register("${javascriptDataUrl("import { pathToFileURL } from \"node:url\";\nexport " + nodePathResolve(async = true))}");
""",
)

private fun javascriptDataUrl(source: String): String = buildString {
    append("data:text/javascript,")
    for (byte in source.encodeToByteArray()) {
        val value = byte.toInt() and 0xff
        val char = value.toChar()
        if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char in "-_.~") append(char) else append('%').append("%02X".format(value))
    }
}

/**
 * The digest a plan binds: dpkg's status, the global pip records (each `*.dist-info` folder in `/usr/local` with its RECORD)
 * and the global npm package list and lockfile, all read from the environment itself. Null without a readable dpkg status.
 */
internal fun environmentStateOf(root: Path, statusLimit: Long = 64L shl 20): String? {
    val status = readSmall(root.resolve("var/lib/dpkg/status"), statusLimit) ?: return null
    val text = buildString {
        append("lumynoid-environment-state-v1\n")
        append("dpkg=").append(sha256Hex(status)).append('\n')
        for (site in globalPipSites(root)) {
            val lines = Files.newDirectoryStream(site).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".dist-info") }.map { folder ->
                    val record = readSmall(folder.resolve("RECORD"), 16L shl 20)?.let(::sha256Hex) ?: "none"
                    "${root.relativize(folder)} $record"
                }
            }.sorted()
            lines.forEach { append("pip=").append(it).append('\n') }
        }
        for (file in listOf("package.json", "package-lock.json")) {
            append("npm=").append(file).append(' ')
                .append(readSmall(root.resolve(GLOBAL_NPM_DIR).resolve(file), 64L shl 20)?.let(::sha256Hex) ?: "none").append('\n')
        }
    }
    return sha256Hex(text.encodeToByteArray())
}

/**
 * Every entry of [root] outside `usr/local`, by relative path: links by target, files by size and modification time,
 * directories by type only (PRoot creates and removes bind points). A global pip or npm mutation must leave this unchanged.
 */
internal fun outsideLocalSnapshot(root: Path): Map<String, String> {
    val result = HashMap<String, String>()
    val local = root.resolve("usr/local")
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            if (dir == local) return FileVisitResult.SKIP_SUBTREE
            result[root.relativize(dir).toString()] = "dir"
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            result[root.relativize(file).toString()] = when {
                attrs.isSymbolicLink -> "link:" + runCatching { Files.readSymbolicLink(file).toString() }.getOrDefault("?")
                attrs.isRegularFile -> "file:${attrs.size()}:${attrs.lastModifiedTime().toMillis()}"
                attrs.isDirectory -> "dir"
                else -> "other"
            }
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
            result[root.relativize(file).toString()] = "unreadable"
            return FileVisitResult.CONTINUE
        }
    })
    return result
}

/** Null when [after] equals [before]; otherwise the first few paths that changed, for the refusal. */
internal fun outsideLocalChange(before: Map<String, String>, after: Map<String, String>): String? {
    val changed = (before.keys + after.keys).filter { before[it] != after[it] }.sorted()
    if (changed.isEmpty()) return null
    return changed.take(4).joinToString(", ") { "/$it" } + if (changed.size > 4) " and ${changed.size - 4} more" else ""
}

/**
 * Null when every planned wheel is installed in [sites] at its planned version, and no other version of a planned package is
 * left there; otherwise the reason.
 */
internal fun pipInstallMismatch(sites: List<Path>, planned: List<ResolvedPackage>): String? {
    val dists = sites.flatMap(::readPipDists)
    for (p in planned) {
        val found = dists.filter { it.name == p.name }
        if (found.none { it.version == p.version }) return "${p.name} ${p.version} is not installed."
        if (found.size != 1) return "${p.name} is installed in more than one version."
    }
    return null
}

/**
 * Deletes `*.dist-info` folders in a `--target` prefix that name a planned package at another version: `pip --target --upgrade`
 * replaces a package's files but leaves the old version's metadata behind.
 */
internal fun removeStaleDistInfo(site: Path, planned: List<ResolvedPackage>) {
    val versions = planned.associate { it.name to it.version }
    for (dist in readPipDists(site)) {
        val version = versions[dist.name] ?: continue
        if (dist.version != version) forceDeleteTree(dist.directory)
    }
}

/**
 * Null when the npm tree under [project] has each planned package at its lockfile version (optional packages for other
 * platforms may be absent); otherwise the reason. The lockfile on disk must still be the planned one.
 */
internal fun npmInstallMismatch(project: Path, lock: NpmLock): String? {
    val onDisk = readSmall(project.resolve("package-lock.json"), 64L shl 20)?.decodeToString()
    if (onDisk != lock.text) return "npm changed the planned lockfile."
    for (entry in lock.entries.values) {
        val manifest = safeChild(project, entry.path)?.resolve("package.json")
        val text = manifest?.let { readSmall(it, 4L shl 20) }?.decodeToString()
        if (text == null) {
            if (entry.optional || entry.inBundle) continue
            return "${entry.display} ${entry.version} is not installed."
        }
        val version = runCatching { (Json.parseToJsonElement(text).jsonObject["version"] as? JsonPrimitive)?.contentOrNull }.getOrNull()
        if (version != entry.version) return "${entry.display} is installed as $version instead of ${entry.version}."
    }
    return null
}

/**
 * Deletes [paths] (lockfile paths) from the npm project [project] without following links, then npm's hidden lockfile and the
 * `.bin` links left dangling. Host-side: removing npm packages never resolves or downloads anything.
 */
internal fun pruneNpmTree(project: Path, paths: List<String>) {
    for (path in paths.sortedByDescending { it.length }) safeChild(project, path)?.let(::forceDeleteTree)
    Files.deleteIfExists(project.resolve("node_modules/.package-lock.json"))
    val modules = project.resolve("node_modules")
    if (!Files.isDirectory(modules, NOFOLLOW_LINKS)) return
    Files.walkFileTree(modules, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            if (attrs.isSymbolicLink && file.parent.fileName.toString() == ".bin") {
                val target = Files.readSymbolicLink(file)
                if (!target.isAbsolute && !Files.exists(file.parent.resolve(target))) Files.delete(file)
            }
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
    })
}

/**
 * Points `/usr/local/bin/<bin>` at each bin of the global npm project's root dependencies, as `npm install -g` would, and drops
 * links this app made for bins that are gone. A name another package already uses in `/usr/local/bin` is left alone.
 */
internal fun linkGlobalNpmBins(root: Path) {
    val project = root.resolve(GLOBAL_NPM_DIR)
    val bin = root.resolve("usr/local/bin")
    if (Files.exists(bin, NOFOLLOW_LINKS) && !Files.isDirectory(bin, NOFOLLOW_LINKS)) throw IOException("/usr/local/bin is not a folder")
    Files.createDirectories(bin)
    Files.newDirectoryStream(bin).use { it.toList() }.forEach { entry ->
        if (Files.isSymbolicLink(entry) && Files.readSymbolicLink(entry).toString().startsWith(NPM_BIN_TARGET)) Files.delete(entry)
    }
    val manifest = readSmall(project.resolve("package.json"), 1L shl 20)?.decodeToString() ?: return
    val dependencies = npmManifestDependencies(manifest) ?: return
    val binDir = project.resolve("node_modules/.bin")
    for (name in dependencies.keys.sorted()) {
        val packageJson = safeChild(project, "node_modules/$name")?.resolve("package.json") ?: continue
        val text = readSmall(packageJson, 4L shl 20)?.decodeToString() ?: continue
        for (command in npmBinNames(name, text)) {
            if (!Files.isSymbolicLink(binDir.resolve(command)) && !Files.isRegularFile(binDir.resolve(command), NOFOLLOW_LINKS)) continue
            val link = bin.resolve(command)
            if (Files.exists(link, NOFOLLOW_LINKS)) continue
            Files.createSymbolicLink(link, link.fileSystem.getPath(NPM_BIN_TARGET + command))
        }
    }
}

/** The command names a package's `bin` field declares: a string means the unscoped package name. */
internal fun npmBinNames(packageName: String, packageJson: String): List<String> {
    val bin = runCatching { Json.parseToJsonElement(packageJson).jsonObject["bin"] }.getOrNull() ?: return emptyList()
    val names = when (bin) {
        is JsonPrimitive -> listOf(packageName.substringAfterLast('/'))
        is JsonObject -> bin.keys.toList()
        else -> emptyList()
    }
    return names.filter(BIN_NAME::matches)
}

private val BIN_NAME = Regex("[A-Za-z0-9_+][A-Za-z0-9._+-]{0,127}")

/** The folder at a lockfile [path] inside [project], each component a real folder; null when any is missing or a link. */
internal fun safeChild(project: Path, path: String): Path? {
    var current = project
    for (component in path.split('/')) {
        if (component.isEmpty() || component == "." || component == "..") return null
        current = current.resolve(component)
        if (!Files.isDirectory(current, NOFOLLOW_LINKS)) return null
    }
    return current
}

/** A regular file within [limit], never through a link; null otherwise. */
internal fun readSmall(file: Path, limit: Long): ByteArray? = try {
    if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > limit) null else Files.readAllBytes(file)
} catch (_: IOException) {
    null
}

/** This element's text when it is a JSON string; null for anything else. */
internal fun JsonElement.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.text(key: String): String? = this[key]?.stringOrNull()

/** The requested list in the shared root: one package per line, `pip:` or `npm:` before pip and npm names, Debian names bare. */
internal data class RequestedPackage(val ecosystem: Ecosystem, val name: String) {
    val line: String get() = if (ecosystem == Ecosystem.DEB) name else "${ecosystem.wire}:$name"

    companion object {
        /** Lines that are not a valid package of their ecosystem are skipped; an untagged line is a Debian package. */
        fun parse(line: String): RequestedPackage? {
            val text = line.trim()
            val tag = text.substringBefore(':', "")
            val ecosystem = if (tag.isEmpty()) Ecosystem.DEB else Ecosystem.of(tag) ?: return null
            val name = if (tag.isEmpty()) text else text.substringAfter(':')
            return LanguageNames.removalName(ecosystem, name)?.takeIf { it == name }?.let { RequestedPackage(ecosystem, it) }
        }
    }
}

/** The package list and lockfile of an npm project folder, read without following links; null halves when absent. */
internal fun npmFilesIn(project: Path?): Pair<String?, String?> {
    if (project == null) return null to null
    return readSmall(project.resolve("package.json"), LanguageOperations.MANIFEST_LIMIT)?.decodeToString() to
        readSmall(project.resolve("package-lock.json"), LanguageOperations.LOCKFILE_LIMIT)?.decodeToString()
}

/** The lockfile of the global npm packages under [root], without following links; null when there is none. */
internal fun globalNpmLockfile(root: Path): String? = npmFilesIn(safeChild(root, GLOBAL_NPM_DIR)).second

/** Writes the package list and lockfile of the npm project [project] as new files; links are replaced, never followed. */
internal fun writeNpmProject(project: Path, manifest: String, lockfile: String) {
    replaceFile(project.resolve("package.json"), manifest)
    replaceFile(project.resolve("package-lock.json"), lockfile)
}

/** What an npm workspace plan binds of its prefix: the package list and lockfile the plan was resolved from. */
internal fun npmPrefixState(manifest: String?, lockfile: String?): String = sha256Hex(
    "lumynoid-npm-prefix-v1\n${manifest?.let { sha256Hex(it.encodeToByteArray()) } ?: "none"}\n${lockfile?.let { sha256Hex(it.encodeToByteArray()) } ?: "none"}\n"
        .encodeToByteArray(),
)

/** Writes [text] as a new regular file at [file]; whatever was there, a link included, is removed first and never followed. */
internal fun replaceFile(file: Path, text: String) {
    deleteEntry(file)
    Files.write(file, text.encodeToByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
}

/** Removes whatever is at [path]: a folder with its contents, or a file or link itself (never what a link points to). */
internal fun deleteEntry(path: Path) {
    if (Files.isDirectory(path, NOFOLLOW_LINKS)) forceDeleteTree(path) else Files.deleteIfExists(path)
}

/** The folder at [relative] under [root], each component created as needed and required to be a real folder, never a link. */
internal fun realDirectories(root: Path, relative: String): Path {
    var current = root
    for (component in relative.split('/')) {
        current = current.resolve(component)
        if (!Files.exists(current, NOFOLLOW_LINKS)) Files.createDirectory(current)
        if (!Files.isDirectory(current, NOFOLLOW_LINKS)) throw IOException("/$relative is not a folder in the environment")
    }
    return current
}
