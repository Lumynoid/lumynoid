package dev.lusalhi.lumynoid.userland

import dev.lusalhi.lumynoid.core.WorkspaceScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * One stanza of dpkg's status file. [status] is the whole `Status:` value, for example `install ok installed`. Dependency
 * clauses hold the names of their alternatives only: version constraints and architecture qualifiers are dropped.
 */
internal data class DpkgEntry(
    val version: String,
    val architecture: String,
    val status: String,
    val depends: List<List<String>> = emptyList(),
    val preDepends: List<List<String>> = emptyList(),
    val provides: List<String> = emptyList(),
    /** `Installed-Size`, in KiB; 0 when absent or unreadable (it is only an estimate). */
    val installedSize: Long = 0,
    val essential: Boolean = false,
    val priority: String = "",
) {
    val installed: Boolean get() = status == INSTALLED_STATUS

    /** Every `Pre-Depends` and `Depends` clause; each clause is satisfied by any one of its alternatives. */
    val clauses: List<List<String>> get() = preDepends + depends
}

internal const val INSTALLED_STATUS = "install ok installed"

/**
 * Parses dpkg's `status` file; null when an installed stanza lacks a field or a package appears twice. A stanza whose status
 * ends in `not-installed` is absent, even without a `Version`.
 */
internal fun parseDpkgStatus(bytes: ByteArray): Map<String, DpkgEntry>? {
    val entries = linkedMapOf<String, DpkgEntry>()
    var fields = mutableMapOf<String, String>()
    var open = false
    fun flush(): Boolean {
        if (!open) return true
        val f = fields
        fields = mutableMapOf()
        open = false
        val status = f["Status"]
        if (status != null && status.endsWith("not-installed")) return true
        val name = f["Package"]
        val version = f["Version"]
        val architecture = f["Architecture"]
        if (name == null || version == null || architecture == null || status == null) return false
        val entry = DpkgEntry(
            version, architecture, status,
            depends = dependencyClauses(f["Depends"].orEmpty()),
            preDepends = dependencyClauses(f["Pre-Depends"].orEmpty()),
            provides = dependencyClauses(f["Provides"].orEmpty()).flatten(),
            installedSize = f["Installed-Size"]?.toLongOrNull()?.takeIf { it >= 0 } ?: 0,
            essential = f["Essential"] == "yes",
            priority = f["Priority"].orEmpty(),
        )
        return entries.put(name, entry) == null
    }
    for (line in bytes.decodeToString().lineSequence()) {
        if (line.isBlank()) {
            if (!flush()) return null
            continue
        }
        if (line[0] == ' ' || line[0] == '\t') continue
        open = true
        val colon = line.indexOf(':')
        if (colon > 0) fields[line.substring(0, colon)] = line.substring(colon + 1).trim()
    }
    return if (flush()) entries else null
}

/** `a (>= 1), b:any | c` as `[[a], [b, c]]`. */
private fun dependencyClauses(field: String): List<List<String>> = field.split(',').mapNotNull { clause ->
    clause.split('|')
        .map { alternative -> alternative.trim().takeWhile { !it.isWhitespace() && it != '(' && it != '[' && it != '<' }.substringBefore(':') }
        .filter { it.isNotEmpty() }
        .takeIf { it.isNotEmpty() }
}

/** A package a removal purges. For npm, [name] is its lockfile path without the leading `node_modules/`. */
internal data class RemovedPackage(val name: String, val version: String, val ecosystem: Ecosystem = Ecosystem.DEB) {
    init {
        when (ecosystem) {
            Ecosystem.DEB -> {
                require(PackagePlans.PACKAGE_NAME.matches(name)) { "Invalid package name" }
                require(PlannedPackage.VERSION.matches(version)) { "Invalid package version" }
            }
            Ecosystem.PIP -> require(LanguageNames.PIP_NORMALIZED.matches(name) && LanguageNames.PIP_VERSION.matches(version)) { "Invalid pip package" }
            Ecosystem.NPM -> require(LanguageNames.NPM_PATH.matches(name) && LanguageNames.NPM_VERSION.matches(version)) { "Invalid npm package" }
        }
    }

    override fun toString() = "$name $version"
}

/**
 * A removal the owner approves: the requested packages and everything removed with them, bound to the environment state
 * the set was computed from. The same set is saved, shown on the card and purged. The digest covers all of it, and its
 * prefix differs from [PackagePlan]'s, so an install digest never names a removal. A pip or npm removal always removes from
 * `/usr/local` in the shared environment: workspace packages go with their project or chat.
 */
internal class RemovalPlan(
    /** The project, or the plain chat, whose task made the plan; only a task of the same scope may remove with it. */
    val scope: WorkspaceScope,
    val environmentVersion: String,
    val environmentSha256: String,
    /** The shared root's combined state ([environmentStateOf]) when the set was computed. */
    val stateSha256: String,
    requested: List<RemovedPackage>,
    alsoRemoved: List<RemovedPackage>,
    /** Sum of `Installed-Size` × 1024 (Debian) or of the installed file sizes (pip, npm) over the whole set: an estimate. */
    val freedBytes: Long,
    val ecosystem: Ecosystem = Ecosystem.DEB,
    /** Debian only: `pip:<name> <version>` and `npm:<name> <version>` lines of global packages that lose `python3` or `nodejs`. */
    interpreterOrphans: List<String> = emptyList(),
) {
    val requested: List<RemovedPackage> = requested.sortedBy { it.name }
    val alsoRemoved: List<RemovedPackage> = alsoRemoved.sortedBy { it.name }
    val interpreterOrphans: List<String> = interpreterOrphans.sorted()

    init {
        require(WorkspaceDirectories.isValid(scope, needProject = true)) { "Invalid plan identity" }
        require(PlannedPackage.SHA256.matches(environmentSha256) && PackagePlan.ENVIRONMENT_VERSION.matches(environmentVersion)) { "Invalid environment" }
        require(PlannedPackage.SHA256.matches(stateSha256)) { "Invalid environment state" }
        require(this.requested.isNotEmpty() && this.requested.size <= PackagePlans.MAX_REQUEST)
        require(this.requested.size + this.alsoRemoved.size <= maxOf(PackagePlans.MAX_PLAN_PACKAGES, NpmLock.MAX_ENTRIES))
        require((this.requested + this.alsoRemoved).all { it.ecosystem == ecosystem }) { "Mixed ecosystems" }
        require(names.toSet().size == names.size) { "Duplicate package" }
        require(freedBytes >= 0) { "Invalid size" }
        require(ecosystem == Ecosystem.DEB || this.interpreterOrphans.isEmpty()) { "Only a Debian removal orphans an interpreter's packages" }
        require(this.interpreterOrphans.all { ORPHAN_LINE.matches(it) }) { "Invalid orphan line" }
    }

    /** Every package the removal purges, sorted (npm: lockfile paths without the leading `node_modules/`). */
    val names: List<String> get() = (requested + alsoRemoved).map { it.name }.sorted()

    private val canonical: String = buildString {
        append("lumynoid-package-remove-plan-v3\n")
        append("ecosystem=").append(ecosystem.wire).append('\n')
        append("environment=").append(environmentVersion).append(' ').append(environmentSha256).append('\n')
        append("state=").append(stateSha256).append('\n')
        append(planScopeLines(scope))
        for (p in this@RemovalPlan.requested) append("requested=").append(p.name).append(' ').append(p.version).append('\n')
        for (p in this@RemovalPlan.alsoRemoved) append("also=").append(p.name).append(' ').append(p.version).append('\n')
        for (line in this@RemovalPlan.interpreterOrphans) append("orphan=").append(line).append('\n')
        append("freed=").append(freedBytes).append('\n')
    }

    val digest: String = sha256Hex(canonical.encodeToByteArray())

    /** "name version" lines of the requested packages. */
    val requestedLines: String get() = requested.joinToString("\n")

    /** "name version" lines of the packages removed with them, or "none". */
    val alsoRemovedLines: String get() = alsoRemoved.joinToString("\n").ifEmpty { "none" }

    fun toJson(): String = buildJsonObject {
        put("format", FORMAT)
        put("digest", digest)
        put("ecosystem", ecosystem.wire)
        put("scope", planScopeJson(scope))
        put("environmentVersion", environmentVersion)
        put("environmentSha256", environmentSha256)
        put("stateSha256", stateSha256)
        put("requested", packagesJson(requested))
        put("alsoRemoved", packagesJson(alsoRemoved))
        put("interpreterOrphans", buildJsonArray { interpreterOrphans.forEach { add(JsonPrimitive(it)) } })
        put("freedBytes", freedBytes)
    }.toString()

    companion object {
        /**
         * 3 since 6.18: the ecosystem, pip and npm packages, and the global packages a Debian removal leaves without their
         * interpreter. Format 2 (6.17) and older files are refused: plan again.
         */
        private const val FORMAT = 3
        private val ORPHAN_LINE = Regex("(?:pip|npm):\\S+ \\S+")

        private fun packagesJson(packages: List<RemovedPackage>) = buildJsonArray {
            for (p in packages) add(buildJsonObject {
                put("name", p.name)
                put("version", p.version)
            })
        }

        private fun packagesOf(array: JsonArray, ecosystem: Ecosystem) = array.map {
            val p = it.jsonObject
            RemovedPackage(p.getValue("name").jsonPrimitive.content, p.getValue("version").jsonPrimitive.content, ecosystem)
        }

        /** Parses a stored removal plan and recomputes its digest; any malformed or altered file throws. */
        fun fromJson(text: String): RemovalPlan {
            val root = Json.parseToJsonElement(text).jsonObject
            require(root.getValue("format").jsonPrimitive.long == FORMAT.toLong()) { "Unsupported plan format" }
            val ecosystem = requireNotNull(Ecosystem.of(root.getValue("ecosystem").jsonPrimitive.content)) { "Unknown ecosystem" }
            val plan = RemovalPlan(
                planScopeOf(root.getValue("scope").jsonObject),
                root.getValue("environmentVersion").jsonPrimitive.content,
                root.getValue("environmentSha256").jsonPrimitive.content,
                root.getValue("stateSha256").jsonPrimitive.content,
                packagesOf(root.getValue("requested").jsonArray, ecosystem),
                packagesOf(root.getValue("alsoRemoved").jsonArray, ecosystem),
                root.getValue("freedBytes").jsonPrimitive.long,
                ecosystem,
                root.getValue("interpreterOrphans").jsonArray.map { it.jsonPrimitive.content },
            )
            require(root.getValue("digest").jsonPrimitive.content == plan.digest) { "Plan digest mismatch" }
            return plan
        }
    }
}

internal sealed interface RemovalResolution {
    data class Resolved(val requested: List<RemovedPackage>, val alsoRemoved: List<RemovedPackage>, val freedBytes: Long) : RemovalResolution
    data class Rejected(val reason: String) : RemovalResolution
}

/**
 * The packages removing [requested] purges, computed from the installed [entries]. Pure, so it is unit tested.
 *
 * - The requested packages, which must be installed and not protected.
 * - Installed packages left with a `Depends`/`Pre-Depends` clause that only removed packages satisfied, repeated until
 *   nothing changes. A protected one refuses the whole request.
 * - Orphans: packages in the dependency closure of that set that are not protected, not in [requestedList] (what the
 *   owner asked to install) and not matched by any clause of a package that stays.
 *
 * Alternatives and `Provides` match by name and version constraints are ignored, so a package is kept whenever it might be
 * needed. [protectedBase] is the base system's package names; null means it is unknown and refuses every removal. `Essential:
 * yes` and `Priority: required` packages are protected too.
 */
internal fun resolveRemoval(
    requested: List<String>,
    entries: Map<String, DpkgEntry>,
    protectedBase: Set<String>?,
    requestedList: Set<String>,
): RemovalResolution {
    val installed = entries.filterValues { it.installed }
    val base = protectedBase
        ?: return RemovalResolution.Rejected("The app cannot tell which packages belong to the Debian base system, so it removes nothing.")
    val protected = base + installed.filterValues { it.essential || it.priority == "required" }.keys
    val asked = requested.distinct().sorted()
    for (name in asked) {
        if (name !in installed) return RemovalResolution.Rejected("$name is not installed in the shared package environment.")
        if (name in protected) return RemovalResolution.Rejected("$name is part of the Debian base system and cannot be removed.")
    }

    // Who satisfies a dependency name: the package of that name and every package that provides it.
    val satisfiers = mutableMapOf<String, MutableSet<String>>()
    for ((name, entry) in installed) {
        satisfiers.getOrPut(name, ::mutableSetOf) += name
        for (virtual in entry.provides) satisfiers.getOrPut(virtual, ::mutableSetOf) += name
    }
    fun satisfiersOf(clause: List<String>): Set<String> = clause.flatMapTo(mutableSetOf()) { satisfiers[it].orEmpty() }

    // Reverse dependents: a clause that had an installed satisfier and now has only removed ones.
    val removed = asked.toMutableSet()
    do {
        var changed = false
        for ((name, entry) in installed) {
            if (name in removed) continue
            val broken = entry.clauses.any { clause -> satisfiersOf(clause).let { it.isNotEmpty() && removed.containsAll(it) } }
            if (!broken) continue
            if (name in protected) {
                return RemovalResolution.Rejected(
                    "Removing ${asked.joinToString(", ")} would also remove $name, which is part of the Debian base system.",
                )
            }
            removed += name
            changed = true
        }
    } while (changed)

    // Orphans, as the greatest fixed point: start from every candidate in the closure, then keep any one that a package
    // which stays still matches. A dependency cycle that only the removed set reached goes with it.
    val closure = mutableSetOf<String>()
    val queue = ArrayDeque(removed)
    while (queue.isNotEmpty()) {
        for (clause in installed.getValue(queue.removeFirst()).clauses) {
            for (dependency in satisfiersOf(clause)) {
                if (dependency !in removed && closure.add(dependency)) queue += dependency
            }
        }
    }
    val orphans = (closure - protected - requestedList).toMutableSet()
    do {
        val staying = installed.keys - removed - orphans
        val needed = staying.flatMapTo(mutableSetOf()) { name -> installed.getValue(name).clauses.flatMap(::satisfiersOf) }
    } while (orphans.removeAll(needed))
    removed += orphans

    if (removed.size > PackagePlans.MAX_PLAN_PACKAGES) return RemovalResolution.Rejected("The removal would take too many packages with it.")
    fun entryOf(name: String) = try {
        RemovedPackage(name, installed.getValue(name).version)
    } catch (_: IllegalArgumentException) {
        null
    }
    val also = (removed - asked.toSet()).sorted().map { entryOf(it) ?: return RemovalResolution.Rejected("$it has a name or version this app cannot record.") }
    val mine = asked.map { entryOf(it) ?: return RemovalResolution.Rejected("$it has a name or version this app cannot record.") }
    return RemovalResolution.Resolved(mine, also, removed.sumOf { installed.getValue(it).installedSize } * 1024)
}

/**
 * Null when [after] is exactly [before] without [set] and every remaining entry is fully installed and unchanged;
 * otherwise the reason it is not.
 */
internal fun removalMismatch(before: Map<String, DpkgEntry>, set: Set<String>, after: Map<String, DpkgEntry>): String? {
    after.entries.firstOrNull { !it.value.installed }?.let { return "dpkg left ${it.key} in state '${it.value.status}'." }
    val left = set.filter { it in after }.sorted()
    if (left.isNotEmpty()) return "dpkg did not remove ${left.take(4).joinToString(", ")}."
    val expected = before.keys - set
    val missing = (expected - after.keys).sorted()
    if (missing.isNotEmpty()) return "dpkg removed packages that are not in the plan: ${missing.take(4).joinToString(", ")}."
    val extra = (after.keys - expected).sorted()
    if (extra.isNotEmpty()) return "dpkg result has packages that were not installed before: ${extra.take(4).joinToString(", ")}."
    for (name in expected.sorted()) {
        val was = before.getValue(name)
        val now = after.getValue(name)
        if (now.version != was.version || now.architecture != was.architecture || now.status != was.status) {
            return "dpkg changed $name, which is not in the plan."
        }
    }
    return null
}
