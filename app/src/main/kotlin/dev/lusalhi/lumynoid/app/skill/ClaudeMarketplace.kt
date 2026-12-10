package dev.lusalhi.lumynoid.app.skill

import dev.lusalhi.lumynoid.core.SkillFolder
import dev.lusalhi.lumynoid.core.SkillPluginPart
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One entry of a GitHub recursive tree. */
internal class GitTreeEntry(val path: String, val mode: String, val type: String, val sha: String, val size: Long?)

/** A repository's whole file list at one commit, as GitHub's recursive tree gives it. */
internal class GitTree(val entries: List<GitTreeEntry>) {
    private val byPath = entries.associateBy { it.path }

    /** A plain file at [path]; links, submodules and folders are not files here. */
    fun blob(path: String): GitTreeEntry? = byPath[path]?.takeIf(::isPlainFile)

    /** True for the repository root ("") and for every folder the tree lists. */
    fun isFolder(path: String): Boolean = path.isEmpty() || byPath[path]?.type == "tree"

    /** The child folders of [folder] that hold `SKILL.md` directly, sorted by name; cache and OS folders are left out. */
    fun skillChildren(folder: String): List<String> {
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        val suffix = "/${SkillFolder.SKILL_DOCUMENT}"
        return entries.asSequence()
            .filter { isPlainFile(it) && it.path.startsWith(prefix) }
            .map { it.path.removePrefix(prefix) }
            // "<child>/SKILL.md" only: a SKILL.md directly in [folder] is not a child.
            .filter { it.endsWith(suffix) }
            .map { it.removeSuffix(suffix) }
            .filter { it.isNotEmpty() && '/' !in it && it !in ClaudeMarketplace.DROPPED }
            .sorted()
            .map { prefix + it }
            .toList()
    }

    companion object {
        /** The git modes of a plain file; any other entry is a link, a submodule or a folder. */
        val PLAIN_FILE_MODES = setOf("100644", "100664", "100755")

        fun isPlainFile(entry: GitTreeEntry) = entry.type == "blob" && entry.mode in PLAIN_FILE_MODES
    }
}

/** Where a marketplace entry's plugin lives (AD-21, 6.15). */
internal sealed interface PluginSource {
    /** A folder of the marketplace's own repository, read at the marketplace commit. [path] "" is the repository root. */
    data class Local(val path: String, val marketplaceRoot: Boolean) : PluginSource

    /** A folder of another GitHub repository: pinned to [commit] when the entry gives a SHA, else resolved from [ref]. */
    data class External(val owner: String, val repo: String, val commit: String?, val ref: String, val path: String) :
        PluginSource

    data class Unsupported(val reason: String) : PluginSource
}

/** One skill folder of a plugin: the folder's name, which a marketplace id names, and its path in the plugin's repository. */
internal data class PluginSkill(val name: String, val folder: String)

/** What one plugin offers: its skills, the parts that are never installed, why paths were ignored, or why it has none. */
internal class PluginSkills(
    val skills: List<PluginSkill>,
    val skipped: List<SkillPluginPart>,
    val notes: List<String>,
    val reason: String?,
)

/**
 * The Claude Code plugin marketplace rules this app follows (AD-21, 6.15): which plugin sources it can read, and which skill
 * folders Claude Code would load for one entry. Everything here reads author data only; nothing is run or installed. The
 * rules are pure, so the listing and planning derive the same skill set from the same files.
 */
internal object ClaudeMarketplace {
    const val MARKETPLACE_PATH = ".claude-plugin/marketplace.json"
    const val PLUGIN_MANIFEST = ".claude-plugin/plugin.json"
    const val NO_SKILLS = "no skills"
    const val UNSUPPORTED = "source not supported"
    const val CONFLICTING = "conflicting manifests"
    const val LEAVES_REPOSITORY = "the source path leaves the repository"
    const val FOLDER_MISSING = "the plugin folder is not in the repository"
    const val MAX_NOTES = 20
    private const val MAX_QUOTED_CHARS = 120
    private const val MAX_REF_CHARS = 255

    val DROPPED = setOf("__pycache__", "node_modules", "__MACOSX")
    private const val SKILLS = "skills"
    private val COMPONENT_KEYS = listOf("commands", "agents", SKILLS, "hooks", "mcpServers", "lspServers", "outputStyles")
    private val SHA = Regex("[0-9a-f]{40}")
    private val pluginName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

    /** How a part is found: its manifest or entry key, and its default folder or file. */
    private class PartRule(val part: SkillPluginPart, val key: String, val path: String, val folder: Boolean)

    private val PART_RULES = listOf(
        PartRule(SkillPluginPart.COMMANDS, "commands", "commands", folder = true),
        PartRule(SkillPluginPart.AGENTS, "agents", "agents", folder = true),
        PartRule(SkillPluginPart.HOOKS, "hooks", "hooks/hooks.json", folder = false),
        PartRule(SkillPluginPart.MCP_SERVERS, "mcpServers", ".mcp.json", folder = false),
        PartRule(SkillPluginPart.LSP_SERVERS, "lspServers", ".lsp.json", folder = false),
        PartRule(SkillPluginPart.OUTPUT_STYLES, "outputStyles", "output-styles", folder = true),
    )

    /** A plugin name that can stand in a marketplace id. */
    fun isPluginName(name: String) = pluginName.matches(name)

    /** A skill folder name that can stand in a marketplace id: one path segment without spaces or control characters. */
    fun isSkillName(name: String) = name.length in 1..128 && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it.isWhitespace() || it.isISOControl() }

    /** `metadata.pluginRoot` as a repository path, or null when it is absent or leaves the repository. */
    fun pluginRoot(marketplace: JsonObject): String? {
        val value = ((marketplace["metadata"] as? JsonObject)?.get("pluginRoot") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return null
        return (relative(if (value == "." || value.startsWith("./")) value else "./$value") as? RelativePath.Inside)?.path
    }

    /** The source of one marketplace entry. */
    fun source(entry: JsonObject, pluginRoot: String?): PluginSource = when (val value = entry["source"]) {
        is JsonPrimitive -> if (value.isString) local(value.content, pluginRoot) else PluginSource.Unsupported(UNSUPPORTED)
        is JsonObject -> when (value.text("source")) {
            "github" -> {
                val repository = value.text("repo")?.let(::githubRepository)
                pinned(value) { commit, ref ->
                    repository?.let { (owner, repo) -> PluginSource.External(owner, repo, commit, ref, "") }
                }
            }
            "git-subdir" -> {
                val repository = value.text("url")?.let(::githubRepository)
                val path = value.text("path")?.let { relative(if (it == "." || it.startsWith("./")) it else "./$it") }
                when {
                    path is RelativePath.Escapes -> PluginSource.Unsupported(LEAVES_REPOSITORY)
                    path !is RelativePath.Inside || repository == null -> PluginSource.Unsupported(UNSUPPORTED)
                    else -> pinned(value) { commit, ref -> PluginSource.External(repository.first, repository.second, commit, ref, path.path) }
                }
            }
            else -> PluginSource.Unsupported(UNSUPPORTED)
        }
        else -> PluginSource.Unsupported(UNSUPPORTED)
    }

    /**
     * The skill folders Claude Code would load for [entry], whose plugin root is [root] in [tree] (AD-21). A plugin sourced
     * from the marketplace root that lists `skills` gets exactly those paths. Any other gets `skills/` plus the `skills`
     * paths of [manifest] and of [entry]; a `SKILL.md` at the plugin root counts only when there is no `skills/` folder and
     * no `skills` key. Each path is a folder of `<name>/SKILL.md` folders, or one folder holding `SKILL.md`. [rootName] names
     * a skill whose folder is the repository root.
     */
    fun skills(
        tree: GitTree,
        root: String,
        entry: JsonObject,
        manifest: JsonObject?,
        marketplaceRoot: Boolean,
        rootName: String,
    ): PluginSkills {
        val skipped = PART_RULES.filter { rule ->
            val path = join(root, rule.path)
            rule.key in entry || manifest?.containsKey(rule.key) == true ||
                (if (rule.folder) tree.isFolder(path) else tree.blob(path) != null)
        }.map { it.part }
        val notes = ArrayList<String>()
        val strict = (entry["strict"] as? JsonPrimitive)?.takeIf { !it.isString }?.content != "false"
        if (!strict && manifest != null && COMPONENT_KEYS.any { it in entry }) return PluginSkills(emptyList(), skipped, notes, CONFLICTING)

        val folders = ArrayList<String>()
        fun addFolder(folder: String, label: String, quiet: Boolean = false) {
            if (tree.blob(join(folder, SkillFolder.SKILL_DOCUMENT)) != null) {
                folders += folder
            } else if (tree.isFolder(folder)) {
                val children = tree.skillChildren(folder)
                if (children.isEmpty() && !quiet) notes += "${quote(label)} holds no skill folders"
                folders += children
            } else if (!quiet) {
                notes += "${quote(label)} was not found"
            }
        }
        fun addPaths(value: JsonElement?) {
            for (path in paths(value, notes)) {
                when (val resolved = relative(path)) {
                    is RelativePath.Inside -> addFolder(join(root, resolved.path), path)
                    RelativePath.Escapes -> notes += "${quote(path)} was ignored: it leaves the plugin folder"
                    RelativePath.NotRelative -> notes += "${quote(path)} was ignored: a path must start with ./"
                }
            }
        }

        if (marketplaceRoot && SKILLS in entry) {
            addPaths(entry[SKILLS])
        } else {
            val defaultFolder = join(root, SKILLS)
            val hasDefault = tree.isFolder(defaultFolder)
            // The default layout is skills/<name>/SKILL.md only; a skills/SKILL.md does not make skills/ a skill.
            if (hasDefault) folders += tree.skillChildren(defaultFolder)
            addPaths(manifest?.get(SKILLS))
            addPaths(entry[SKILLS])
            val declared = manifest?.containsKey(SKILLS) == true || SKILLS in entry
            if (!hasDefault && !declared && tree.blob(join(root, SkillFolder.SKILL_DOCUMENT)) != null) folders += root
        }

        val skills = ArrayList<PluginSkill>()
        for (folder in folders.distinct().sorted()) {
            if (folder.split('/').any { it in DROPPED }) continue
            val name = if (folder.isEmpty()) rootName else folder.substringAfterLast('/')
            val first = skills.firstOrNull { it.name == name }
            when {
                !isSkillName(name) -> notes += "${quote(folder)} was ignored: its folder name cannot be used in an id"
                first != null -> notes += "${quote(folder)} was ignored: ${quote(first.folder)} has the same folder name"
                else -> skills += PluginSkill(name, folder)
            }
        }
        return PluginSkills(skills, skipped, notes.take(MAX_NOTES), if (skills.isEmpty()) NO_SKILLS else null)
    }

    /** "a/b" from "./a/b", "./a/b/" or "." (""). */
    sealed interface RelativePath {
        data class Inside(val path: String) : RelativePath
        data object Escapes : RelativePath
        data object NotRelative : RelativePath
    }

    fun relative(value: String): RelativePath {
        if (value == "." || value == "./") return RelativePath.Inside("")
        val segments = value.split('/')
        if (segments.any { it == ".." }) return RelativePath.Escapes
        if (!value.startsWith("./")) return RelativePath.NotRelative
        val inner = value.removePrefix("./").removeSuffix("/").split('/')
        if (inner.any { it.isEmpty() || it == "." || '\\' in it || it.any(Char::isISOControl) }) return RelativePath.NotRelative
        return RelativePath.Inside(inner.joinToString("/"))
    }

    fun join(root: String, path: String): String = when {
        root.isEmpty() -> path
        path.isEmpty() -> root
        else -> "$root/$path"
    }

    /** `owner/repo`, `https://github.com/o/r`, `https://github.com/o/r.git` or `git@github.com:o/r.git`; null otherwise. */
    fun githubRepository(url: String): Pair<String, String>? {
        val rest = when {
            url.startsWith("https://github.com/") -> url.removePrefix("https://github.com/")
            url.startsWith("git@github.com:") -> url.removePrefix("git@github.com:")
            ':' in url || url.startsWith("/") -> return null
            else -> url
        }.removeSuffix("/").removeSuffix(".git")
        val parts = rest.split('/')
        if (parts.size != 2 || !SkillLocator.isOwner(parts[0]) || !SkillLocator.isRepo(parts[1])) return null
        return parts[0] to parts[1]
    }

    private fun local(value: String, pluginRoot: String?): PluginSource {
        val resolved = when {
            value == "." || value.startsWith("./") -> relative(value)
            pluginRoot != null && ':' !in value && !value.startsWith("/") && !value.startsWith(".") ->
                when (val inner = relative("./$value")) {
                    is RelativePath.Inside -> RelativePath.Inside(join(pluginRoot, inner.path))
                    else -> inner
                }
            value.split('/').any { it == ".." } -> RelativePath.Escapes
            else -> RelativePath.NotRelative
        }
        return when (resolved) {
            is RelativePath.Inside -> PluginSource.Local(resolved.path, marketplaceRoot = resolved.path.isEmpty())
            RelativePath.Escapes -> PluginSource.Unsupported(LEAVES_REPOSITORY)
            RelativePath.NotRelative -> PluginSource.Unsupported(UNSUPPORTED)
        }
    }

    /** `sha` when it is a full commit SHA, else `ref`, else the default branch; a malformed pin is not supported. */
    private fun pinned(value: JsonObject, build: (String?, String) -> PluginSource?): PluginSource {
        val sha = value["sha"]?.let { (it as? JsonPrimitive)?.takeIf { pin -> pin.isString && SHA.matches(pin.content) }?.content }
        val ref = value["ref"]?.let {
            (it as? JsonPrimitive)?.takeIf { pin -> pin.isString }?.content
                ?.takeIf { pin -> pin.length in 1..MAX_REF_CHARS && pin.none { char -> char.isWhitespace() || char.isISOControl() } }
        }
        if (("sha" in value && sha == null) || ("ref" in value && ref == null)) return PluginSource.Unsupported(UNSUPPORTED)
        return build(sha, ref ?: "HEAD") ?: PluginSource.Unsupported(UNSUPPORTED)
    }

    /** The paths of a `skills` value: one string or an array of strings. Anything else is noted and ignored. */
    private fun paths(value: JsonElement?, notes: MutableList<String>): List<String> {
        val items = when (value) {
            null -> return emptyList()
            is JsonArray -> value.toList()
            else -> listOf(value)
        }
        val paths = items.mapNotNull { (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content }
        if (paths.size != items.size) notes += "a skills value that is not a path was ignored"
        return paths
    }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Author text quoted in a note: bounded, without control characters. */
    private fun quote(text: String): String {
        val shown = if (text.isEmpty()) "." else text
        return "\"" + shown.take(MAX_QUOTED_CHARS).map { if (it.isISOControl()) ' ' else it }.joinToString("") + "\""
    }
}
