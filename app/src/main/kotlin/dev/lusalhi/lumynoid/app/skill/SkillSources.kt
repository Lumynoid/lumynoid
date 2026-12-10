package dev.lusalhi.lumynoid.app.skill

import dev.lusalhi.lumynoid.app.web.ResponseTooLargeException
import dev.lusalhi.lumynoid.app.web.SkillTransport
import dev.lusalhi.lumynoid.app.web.WebResponse
import dev.lusalhi.lumynoid.app.web.webUri
import dev.lusalhi.lumynoid.core.SkillArchiveRejected
import dev.lusalhi.lumynoid.core.SkillArchiveRejection
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillFolder
import dev.lusalhi.lumynoid.core.SkillFolderBuilder
import dev.lusalhi.lumynoid.core.SkillFrontMatter
import dev.lusalhi.lumynoid.core.SkillPluginOrigin
import dev.lusalhi.lumynoid.core.SkillPluginPart
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest

/** Where a skill comes from (AD-21). [text] is the exact locator the tool was given; [host] is what its card shows. */
internal sealed interface SkillLocator {
    val text: String
    val host: String

    /** A GitHub repository root ([treePath] null) or a `/tree/<ref>/<path>` link, whose segments are in [treePath]. */
    data class GitHubFolder(override val text: String, val owner: String, val repo: String, val treePath: List<String>?) :
        SkillLocator {
        override val host get() = GITHUB
    }

    /** An HTTPS zip, `.skill` or npm tarball. */
    data class Archive(override val text: String, override val host: String) : SkillLocator

    /** A skills.sh result `<owner>/<repo>/<skillId>`: a folder of that GitHub repository at its default branch. */
    data class Candidate(override val text: String, val owner: String, val repo: String, val skillId: String) : SkillLocator {
        override val host get() = GITHUB
    }

    /**
     * A skill that `skill_marketplace` listed (6.15): `marketplace:<owner>/<repo>@<commit>/<plugin>/<skill>`, the skill folder
     * named [skill] in [plugin] of the Claude marketplace in that repository at that commit.
     */
    data class MarketplaceSkill(
        override val text: String,
        val owner: String,
        val repo: String,
        val commit: String,
        val plugin: String,
        val skill: String,
    ) : SkillLocator {
        override val host get() = GITHUB
    }

    companion object {
        const val GITHUB = "github.com"
        const val MARKETPLACE_PREFIX = "marketplace:"
        private val owner = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})")
        private val repo = Regex("[A-Za-z0-9._-]{1,100}")
        private val skillId = Regex("[A-Za-z0-9._:-]{1,128}")
        private val candidate = Regex("(${owner.pattern})/(${repo.pattern})/(${skillId.pattern})")
        private val marketplaceSkill = Regex("${MARKETPLACE_PREFIX}(${owner.pattern})/(${repo.pattern})@([0-9a-f]{40})/([^/]+)/([^/]+)")

        fun isOwner(value: String) = owner.matches(value)

        fun isRepo(value: String) = repo.matches(value) && isRealName(value)

        /** The id `skill_marketplace` lists for [skill] of [plugin] in the marketplace at [owner]/[repo]@[commit]. */
        fun marketplaceId(owner: String, repo: String, commit: String, plugin: String, skill: String) =
            "$MARKETPLACE_PREFIX$owner/$repo@$commit/$plugin/$skill"

        /** A marketplace locator: a GitHub repository link, or a `/tree/<ref>` link with no folder path. */
        fun parseMarketplace(locator: String): GitHubFolder? = parse(locator) as? GitHubFolder

        fun parse(locator: String): SkillLocator? {
            if (locator.isEmpty() || locator.length > SkillArtifact.MAX_SOURCE_CHARS) return null
            if (locator.any { it.isWhitespace() || it.isISOControl() }) return null
            marketplaceSkill.matchEntire(locator)?.let { match ->
                val (owner, repo, commit, plugin, skill) = match.destructured
                if (!isRealName(repo) || !ClaudeMarketplace.isPluginName(plugin) || !ClaudeMarketplace.isSkillName(skill)) return null
                return MarketplaceSkill(locator, owner, repo, commit, plugin, skill)
            }
            if (locator.startsWith(MARKETPLACE_PREFIX)) return null
            candidate.matchEntire(locator)?.let { match ->
                val (owner, repo, skill) = match.destructured
                if (!isRealName(repo) || !isRealName(skill)) return null
                return Candidate(locator, owner, repo, skill)
            }
            if (!locator.startsWith("https://")) return null
            val uri = webUri(locator) ?: return null
            val host = uri.host.lowercase()
            if (host != GITHUB && host != "www.$GITHUB") return Archive(locator, host)
            val segments = (uri.path ?: return null).split('/').filter { it.isNotEmpty() }
            if (segments.size < 2) return null
            val owner = segments[0]
            val repo = segments[1].removeSuffix(".git")
            if (!this.owner.matches(owner) || !this.repo.matches(repo) || !isRealName(repo)) return null
            return when {
                segments.size == 2 -> GitHubFolder(locator, owner, repo, null)
                segments[2] == "tree" -> {
                    val tree = segments.drop(3)
                    if (tree.isEmpty() || tree.any { !isRealName(it) }) null else GitHubFolder(locator, owner, repo, tree)
                }
                // Release assets and archive links are downloads like any other archive URL.
                else -> Archive(locator, host)
            }
        }

        private fun isRealName(segment: String) = segment != "." && segment != ".."
    }
}

/**
 * A checked skill folder and the concrete source a plan binds: an HTTPS address, the commit for a GitHub folder, and the
 * marketplace plugin it was picked from.
 */
internal class ResolvedSkill(
    val artifact: SkillArtifact,
    val source: String,
    val commit: String?,
    val plugin: SkillPluginOrigin? = null,
)

/** One listed skill of a marketplace plugin: the id `skill_install_plan` takes, and its front matter when it could be read. */
internal class MarketplaceSkillListing(val id: String, val folder: String, val name: String?, val description: String?)

/** One plugin of a marketplace listing: its skills, or [reason] (or [failure]) when it offers none. */
internal class MarketplacePluginListing(
    val name: String,
    val source: String?,
    val skills: List<MarketplaceSkillListing>,
    val skipped: List<SkillPluginPart>,
    val notes: List<String>,
    val reason: String? = null,
    val failure: SkillArchiveRejection? = null,
)

/** What `skill_marketplace` read: the marketplace's name, the commit it was read at, and its plugins in file order. */
internal class MarketplaceListing(
    val name: String,
    val commit: String,
    val plugins: List<MarketplacePluginListing>,
    val notes: List<String>,
)

/** One skills.sh result, already shaped as a [SkillLocator.Candidate] id. */
internal data class SkillCandidate(val id: String, val name: String?, val installs: Long?)

/** What a skills.sh query returned: a list (possibly empty), or a failure the model should route around. */
internal sealed interface SkillSearchResult {
    data class Found(val candidates: List<SkillCandidate>) : SkillSearchResult
    data class Failed(val reason: String) : SkillSearchResult
}

/**
 * The skill source resolver (AD-21): GitHub folders pinned to a commit, HTTPS archives, and skills.sh as a resolver onto GitHub.
 * Nothing it downloads runs; every folder passes the same [SkillFolder] limits and clutter rules as a local archive. Redirects
 * are followed by hand, at most [MAX_REDIRECTS], only within the source's own host set, and each hop is checked again.
 *
 * GitHub calls are anonymous: one for the commit, one for the recursive tree, then one raw fetch per file by commit SHA, each
 * checked against the tree's size and blob hash. skills.sh's search API is undocumented; the assumed response is
 * `{"skills":[{"source":"<owner>/<repo>","skillId":"…","name":"…","installs":N}]}`, and entries that do not fit are skipped.
 */
internal class SkillSources(private val transport: SkillTransport) {
    suspend fun search(query: String): SkillSearchResult {
        val url = "$SKILLS_SH_SEARCH?q=" + URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val response = try {
            fetch(url, setOf(SKILLS_SH), MAX_JSON_BYTES)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SkillArchiveRejected) {
            return SkillSearchResult.Failed(if (e.reason == SkillArchiveRejection.REDIRECT_REJECTED) "redirect refused" else "request failed")
        } catch (_: IOException) {
            return SkillSearchResult.Failed("response too large")
        }
        if (response.status != 200) return SkillSearchResult.Failed("HTTP ${response.status}")
        val skills = (json(response.body) as? JsonObject)?.get("skills") as? JsonArray
            ?: return SkillSearchResult.Failed("unreadable response")
        val candidates = ArrayList<SkillCandidate>()
        val seen = HashSet<String>()
        for (element in skills) {
            val entry = element as? JsonObject ?: continue
            val source = entry.string("source") ?: continue
            val skillId = entry.string("skillId") ?: continue
            val id = "$source/$skillId"
            if (SkillLocator.parse(id) !is SkillLocator.Candidate || !seen.add(id)) continue
            val installs = (entry["installs"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
            candidates += SkillCandidate(id, entry.string("name")?.bounded(MAX_NAME_CHARS), installs)
            if (candidates.size == MAX_RESULTS) break
        }
        return SkillSearchResult.Found(candidates)
    }

    /** Downloads and checks the folder [locator] names. Throws [SkillArchiveRejected] with a reason; no plan exists then. */
    suspend fun resolve(locator: SkillLocator): ResolvedSkill = when (locator) {
        is SkillLocator.Archive -> {
            val response = try {
                fetch(locator.text, hostSet(locator.host), SkillFolder.MAX_ARCHIVE_BYTES.toLong())
            } catch (_: ResponseTooLargeException) {
                rejected(SkillArchiveRejection.ARCHIVE_TOO_LARGE)
            }
            ensureComplete(response)
            if (response.status != 200) rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "HTTP ${response.status}")
            val artifact = SkillArtifact.fromArchive(response.body, null)
            ResolvedSkill(artifact.withInstallApproval(locator.text), locator.text, null)
        }
        is SkillLocator.GitHubFolder -> {
            val repo = GitHubRepo(locator.owner, locator.repo)
            val (commit, path) = if (locator.treePath == null) {
                (repo.commit("HEAD") ?: rejected(SkillArchiveRejection.FOLDER_NOT_FOUND)) to emptyList()
            } else {
                repo.commitAndPath(locator.treePath)
            }
            val tree = repo.tree(commit)
            if (path.isNotEmpty() && tree.entries.none { it.type == "tree" && it.path == path.joinToString("/") }) {
                rejected(SkillArchiveRejection.FOLDER_NOT_FOUND)
            }
            repo.folder(commit, tree, path.joinToString("/"))
        }
        is SkillLocator.Candidate -> {
            val repo = GitHubRepo(locator.owner, locator.repo)
            val commit = repo.commit("HEAD") ?: rejected(SkillArchiveRejection.REPOSITORY_NOT_FOUND)
            val tree = repo.tree(commit)
            repo.folder(commit, tree, repo.findSkill(commit, tree, locator.skillId))
        }
        is SkillLocator.MarketplaceSkill -> {
            // The id holds the commit: re-read marketplace.json there and derive the plugin's skill set again.
            val repo = GitHubRepo(locator.owner, locator.repo)
            val marketplace = readMarketplace(repo, locator.commit, repo.tree(locator.commit))
            val entry = marketplace.entries.firstOrNull { it.name == locator.plugin } ?: rejected(SkillArchiveRejection.PLUGIN_NOT_FOUND)
            val plugin = pluginContents(marketplace, entry, Session())
            val skill = plugin.skills?.skills?.firstOrNull { it.name == locator.skill } ?: rejected(SkillArchiveRejection.SKILL_NOT_FOUND)
            val root = checkNotNull(plugin.root)
            val resolved = root.repo.folder(root.commit, root.tree, skill.folder)
            ResolvedSkill(
                resolved.artifact, resolved.source, resolved.commit,
                SkillPluginOrigin(marketplace.name, entry.name, plugin.skills.skipped),
            )
        }
    }

    /**
     * Lists the skills of the Claude marketplace at [locator] (6.15): `marketplace.json` read at the commit the link resolves
     * to, then, per plugin (only [plugin] when given), the skill folders Claude Code would load (AD-21). A plugin in another
     * repository costs a commit and a tree call, so at most [MAX_EXTERNAL_REPOSITORIES] other repositories are read per call;
     * the rest are listed without skills. Throws [SkillArchiveRejected] when there is no list at all.
     */
    suspend fun marketplace(locator: SkillLocator.GitHubFolder, plugin: String?): MarketplaceListing {
        val repo = GitHubRepo(locator.owner, locator.repo)
        val commit = repo.commit(locator.treePath?.joinToString("/") ?: "HEAD") ?: rejected(SkillArchiveRejection.FOLDER_NOT_FOUND)
        val marketplace = readMarketplace(repo, commit, repo.tree(commit))
        val entries = if (plugin == null) {
            marketplace.entries
        } else {
            listOf(marketplace.entries.firstOrNull { it.name == plugin } ?: rejected(SkillArchiveRejection.PLUGIN_NOT_FOUND))
        }
        val session = Session()
        var listed = 0
        val plugins = entries.map { entry ->
            val source = ClaudeMarketplace.source(entry.json, marketplace.pluginRoot)
            if (listed >= MAX_LISTED_SKILLS) {
                return@map MarketplacePluginListing(
                    entry.name, describe(source), emptyList(), emptyList(), emptyList(),
                    reason = "not read: the listing stops at $MAX_LISTED_SKILLS skills; call again with plugin=${entry.name}",
                )
            }
            if (source is PluginSource.External && plugin == null && !session.mayRead(source)) {
                return@map MarketplacePluginListing(
                    entry.name, describe(source), emptyList(), emptyList(), emptyList(),
                    reason = "not read: too many other repositories in one call; call again with plugin=${entry.name}",
                )
            }
            val contents = try {
                pluginContents(marketplace, entry, session)
            } catch (e: SkillArchiveRejected) {
                // Another repository's failure is this plugin's reason; the rest of the list still stands.
                return@map MarketplacePluginListing(entry.name, describe(source), emptyList(), emptyList(), emptyList(), failure = e.reason)
            }
            val root = contents.root
            val found = contents.skills
            if (root == null || found == null) {
                return@map MarketplacePluginListing(entry.name, describe(source), emptyList(), emptyList(), emptyList(), contents.reason)
            }
            val skills = ArrayList<MarketplaceSkillListing>()
            for (skill in found.skills) {
                if (listed == MAX_LISTED_SKILLS) break
                listed++
                val front = frontMatter(root, skill.folder)
                val id = SkillLocator.marketplaceId(locator.owner, locator.repo, commit, entry.name, skill.name)
                skills += MarketplaceSkillListing(id, skill.folder, front?.name, front?.description?.bounded(MAX_LISTED_DESCRIPTION_CHARS))
            }
            val notes = found.notes + listOfNotNull(
                "only ${skills.size} of ${found.skills.size} skills are listed; install another one from a direct GitHub folder link"
                    .takeIf { skills.size < found.skills.size },
            )
            MarketplacePluginListing(entry.name, describe(source, root), skills, found.skipped, notes, found.reason)
        }
        return MarketplaceListing(marketplace.name, commit, plugins, marketplace.notes)
    }

    /** One plugin entry of `marketplace.json`, with a name that can stand in an id. */
    private class MarketplaceEntry(val name: String, val json: JsonObject)

    private class Marketplace(
        val repo: GitHubRepo,
        val commit: String,
        val tree: GitTree,
        val name: String,
        val pluginRoot: String?,
        val entries: List<MarketplaceEntry>,
        val notes: List<String>,
    )

    /** A plugin's root folder in its repository at the commit it was read at. */
    private class PluginRoot(val repo: GitHubRepo, val commit: String, val tree: GitTree, val path: String)

    /** A plugin's skill set ([skills] and [root]), or only [reason] when its source or manifest cannot give one. */
    private class PluginContents(val root: PluginRoot?, val skills: PluginSkills?, val reason: String?)

    /** Commits and trees already read in one call, and the other repositories it has read. */
    private class Session {
        val commits = HashMap<String, String>()
        val trees = HashMap<String, GitTree>()
        private val external = LinkedHashSet<String>()

        /** Owner and repository names are case-insensitive on GitHub; refs are not. */
        fun key(source: PluginSource.External) = "${source.owner}/${source.repo}".lowercase() + "@${source.commit ?: source.ref}"

        /** True when [source]'s repository was read already, or fewer than the cap were. */
        fun mayRead(source: PluginSource.External): Boolean =
            key(source) in external || external.size < MAX_EXTERNAL_REPOSITORIES

        fun reading(source: PluginSource.External) {
            external += key(source)
        }
    }

    /** `marketplace.json` at [commit], checked against its tree blob; a missing, unreadable or plugin-less file rejects. */
    private suspend fun readMarketplace(repo: GitHubRepo, commit: String, tree: GitTree): Marketplace {
        val blob = tree.blob(ClaudeMarketplace.MARKETPLACE_PATH) ?: rejected(SkillArchiveRejection.MARKETPLACE_NOT_FOUND)
        if ((blob.size ?: Long.MAX_VALUE) > MAX_JSON_BYTES) rejected(SkillArchiveRejection.MARKETPLACE_INVALID, "too large")
        val root = json(repo.raw(commit, blob, MAX_JSON_BYTES)) as? JsonObject ?: rejected(SkillArchiveRejection.MARKETPLACE_INVALID)
        val plugins = root["plugins"] as? JsonArray ?: rejected(SkillArchiveRejection.MARKETPLACE_INVALID, "no plugins array")
        val notes = ArrayList<String>()
        val entries = ArrayList<MarketplaceEntry>()
        var unnamed = 0
        var duplicates = 0
        for (element in plugins) {
            val entry = element as? JsonObject
            val name = entry?.string("name")?.takeIf(ClaudeMarketplace::isPluginName)
            when {
                entry == null || name == null -> unnamed++
                entries.any { it.name == name } -> duplicates++
                else -> entries += MarketplaceEntry(name, entry)
            }
        }
        if (unnamed > 0) notes += "$unnamed plugin entries were ignored: no name that can be used in an id"
        if (duplicates > 0) notes += "$duplicates plugin entries were ignored: the same name appears earlier"
        val name = root.string("name")?.takeIf(SkillPluginOrigin::isValidName)
            ?: "${repo.owner}/${repo.repo}".take(SkillPluginOrigin.MAX_NAME_CHARS)
        return Marketplace(repo, commit, tree, name, ClaudeMarketplace.pluginRoot(root), entries, notes)
    }

    /**
     * The one discovery path the listing and planning share: the plugin's root in its repository, its optional
     * `.claude-plugin/plugin.json`, then [ClaudeMarketplace.skills]. Another repository's failure throws.
     */
    private suspend fun pluginContents(marketplace: Marketplace, entry: MarketplaceEntry, session: Session): PluginContents {
        val source = ClaudeMarketplace.source(entry.json, marketplace.pluginRoot)
        val root = when (source) {
            is PluginSource.Unsupported -> return PluginContents(null, null, source.reason)
            is PluginSource.Local -> PluginRoot(marketplace.repo, marketplace.commit, marketplace.tree, source.path)
            is PluginSource.External -> {
                session.reading(source)
                val repo = GitHubRepo(source.owner, source.repo)
                val commit = source.commit ?: session.commits.getOrPut(session.key(source)) {
                    repo.commit(source.ref) ?: rejected(SkillArchiveRejection.FOLDER_NOT_FOUND)
                }
                val tree = session.trees.getOrPut("${source.owner}/${source.repo}@$commit".lowercase()) { repo.tree(commit) }
                PluginRoot(repo, commit, tree, source.path)
            }
        }
        if (!root.tree.isFolder(root.path)) return PluginContents(null, null, ClaudeMarketplace.FOLDER_MISSING)
        val manifestBlob = root.tree.blob(ClaudeMarketplace.join(root.path, ClaudeMarketplace.PLUGIN_MANIFEST))
        val manifest = manifestBlob?.let { blob ->
            val bytes = if ((blob.size ?: Long.MAX_VALUE) > MAX_JSON_BYTES) null else root.repo.raw(root.commit, blob, MAX_JSON_BYTES)
            bytes?.let { json(it) } as? JsonObject ?: return PluginContents(null, null, "plugin.json is not valid")
        }
        val skills = ClaudeMarketplace.skills(
            root.tree, root.path, entry.json, manifest,
            marketplaceRoot = source is PluginSource.Local && source.marketplaceRoot,
            rootName = root.repo.repo,
        )
        return PluginContents(root, skills, skills.reason)
    }

    /** The front matter of [folder]'s `SKILL.md`, for the listing; null when it cannot be read. */
    private suspend fun frontMatter(root: PluginRoot, folder: String): SkillFrontMatter? {
        val blob = root.tree.blob(ClaudeMarketplace.join(folder, SKILL_MD)) ?: return null
        if ((blob.size ?: Long.MAX_VALUE) > MAX_PROBE_BYTES) return null
        return try {
            SkillFrontMatter.parse(root.repo.raw(root.commit, blob, MAX_PROBE_BYTES))
        } catch (_: SkillArchiveRejected) {
            // The listing only shows what could be read; planning checks the folder in full.
            null
        }
    }

    /** Where a plugin was read: a folder of the marketplace, or another repository (at the commit read, once it was). */
    private fun describe(source: PluginSource, root: PluginRoot? = null): String? = when (source) {
        is PluginSource.Local -> "./${source.path}"
        is PluginSource.External -> if (root == null) {
            "github.com/${source.owner}/${source.repo}"
        } else {
            "https://$GITHUB_HOST/${source.owner}/${source.repo}/tree/${root.commit}" + (if (source.path.isEmpty()) "" else "/${source.path}")
        }
        is PluginSource.Unsupported -> null
    }

    private inner class GitHubRepo(val owner: String, val repo: String) {
        /** The commit SHA of [ref]; null when GitHub knows no such ref. A missing repository is a rejection. */
        suspend fun commit(ref: String): String? {
            val path = ref.split('/').joinToString("/") { encodeSegment(it) }
            val response = api("https://$API/repos/$owner/$repo/commits/$path")
            return when (response.status) {
                200 -> ((json(response.body) as? JsonObject)?.string("sha"))?.takeIf { it.matches(SHA) }
                    ?: rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "unreadable commit")
                404 -> rejected(SkillArchiveRejection.REPOSITORY_NOT_FOUND)
                409, 422 -> null
                else -> unexpected(response)
            }
        }

        /**
         * A `/tree/` link's ref may hold `/`. The shortest prefix of [segments] that GitHub knows as a ref wins, trying at most
         * [MAX_REF_SEGMENTS]; the rest is the folder path.
         */
        suspend fun commitAndPath(segments: List<String>): Pair<String, List<String>> {
            for (count in 1..minOf(segments.size, MAX_REF_SEGMENTS)) {
                val commit = commit(segments.take(count).joinToString("/")) ?: continue
                return commit to segments.drop(count)
            }
            rejected(SkillArchiveRejection.FOLDER_NOT_FOUND)
        }

        suspend fun tree(commit: String): GitTree {
            val response = try {
                api("https://$API/repos/$owner/$repo/git/trees/$commit?recursive=1")
            } catch (_: ResponseTooLargeException) {
                rejected(SkillArchiveRejection.TREE_TRUNCATED)
            }
            if (response.status == 404) rejected(SkillArchiveRejection.REPOSITORY_NOT_FOUND)
            if (response.status != 200) unexpected(response)
            val root = json(response.body) as? JsonObject ?: rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "unreadable tree")
            if ((root["truncated"] as? JsonPrimitive)?.content == "true") rejected(SkillArchiveRejection.TREE_TRUNCATED)
            val entries = (root["tree"] as? JsonArray ?: rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "unreadable tree")).map {
                val entry = it as? JsonObject ?: rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "unreadable tree")
                GitTreeEntry(
                    entry.string("path") ?: rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "unreadable tree"),
                    entry.string("mode").orEmpty(),
                    entry.string("type").orEmpty(),
                    entry.string("sha").orEmpty(),
                    (entry["size"] as? JsonPrimitive)?.takeIf { size -> !size.isString }?.content?.toLongOrNull(),
                )
            }
            return GitTree(entries)
        }

        /**
         * The folder of [skillId]: the one named [skillId] that holds `SKILL.md` (the shallowest, then the first by path), else
         * the first `SKILL.md`, shallowest first, whose front matter `name` is [skillId]. At most [MAX_NAME_PROBES] are read.
         */
        suspend fun findSkill(commit: String, tree: GitTree, skillId: String): String {
            val documents = tree.entries.filter { it.type == "blob" && (it.path == SKILL_MD || it.path.endsWith("/$SKILL_MD")) }
                .map { it.path.removeSuffix(SKILL_MD).removeSuffix("/") }
                .filter { folder -> folder.split('/').none { it in DROPPED } }
                .sortedWith(compareBy<String>({ if (it.isEmpty()) 0 else it.count { char -> char == '/' } + 1 }, { it }))
            documents.firstOrNull { it.substringAfterLast('/') == skillId && it.isNotEmpty() }?.let { return it }
            for (folder in documents.take(MAX_NAME_PROBES)) {
                val path = if (folder.isEmpty()) SKILL_MD else "$folder/$SKILL_MD"
                val entry = tree.entries.first { it.path == path }
                if ((entry.size ?: Long.MAX_VALUE) > MAX_PROBE_BYTES) continue
                val document = raw(commit, entry, MAX_PROBE_BYTES)
                val name = try {
                    SkillFrontMatter.parse(document).name
                } catch (_: SkillArchiveRejected) {
                    continue
                }
                if (name == skillId) return folder
            }
            rejected(SkillArchiveRejection.SKILL_NOT_FOUND)
        }

        /** Reads [folder] ("" for the repository root) at [commit] into a checked artifact. */
        suspend fun folder(commit: String, tree: GitTree, folder: String): ResolvedSkill {
            val prefix = if (folder.isEmpty()) "" else "$folder/"
            val builder = SkillFolderBuilder()
            val files = ArrayList<Pair<String, GitTreeEntry>>()
            var declared = 0L
            for (entry in tree.entries) {
                if (!entry.path.startsWith(prefix) || entry.path == folder) continue
                val relative = entry.path.removePrefix(prefix)
                when {
                    entry.type == "tree" -> builder.accept(relative, directory = true)?.let(builder::addDirectory)
                    // Links and submodules are refused, as in an archive, even inside dropped folders.
                    entry.type != "blob" || entry.mode !in FILE_MODES -> rejected(SkillArchiveRejection.LINK_OR_SPECIAL_ENTRY, relative)
                    else -> {
                        val accepted = builder.accept(relative, directory = false) ?: continue
                        val size = entry.size ?: rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "unknown size")
                        if (size > SkillFolder.MAX_FILE_BYTES) rejected(SkillArchiveRejection.FILE_TOO_LARGE, relative)
                        declared += size
                        if (declared > SkillFolder.MAX_FOLDER_BYTES) rejected(SkillArchiveRejection.FOLDER_TOO_LARGE)
                        files += accepted to entry
                        if (files.size > SkillFolder.MAX_FILES) rejected(SkillArchiveRejection.TOO_MANY_FILES)
                    }
                }
            }
            // Fail before any download when no SKILL.md sits where the folder rules look for it.
            val paths = files.mapTo(HashSet()) { it.first }
            if (SKILL_MD !in paths && paths.map { it.substringBefore('/') }.toSet().singleOrNull()?.let { "$it/$SKILL_MD" } !in paths) {
                rejected(SkillArchiveRejection.MISSING_SKILL_MD)
            }
            for ((path, entry) in files) {
                builder.addFile(path, raw(commit, entry, builder.nextFileLimit.toLong()), entry.mode == EXECUTABLE)
            }
            val source = "https://$GITHUB_HOST/$owner/$repo/tree/$commit" +
                (if (folder.isEmpty()) "" else "/" + folder.split('/').joinToString("/") { encodeSegment(it) })
            val artifact = SkillArtifact.fromFolder(builder.build()).withInstallApproval(source)
            return ResolvedSkill(artifact, source, commit)
        }

        /** One file by commit SHA, checked against the tree's size and git blob hash. */
        suspend fun raw(commit: String, entry: GitTreeEntry, limit: Long): ByteArray {
            val size = entry.size ?: rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "unknown size")
            if (size > limit) rejected(SkillArchiveRejection.FILE_TOO_LARGE, entry.path)
            val path = entry.path.split('/').joinToString("/") { encodeSegment(it) }
            val response = try {
                fetch("https://$RAW/$owner/$repo/$commit/$path", GITHUB_HOSTS, size)
            } catch (_: ResponseTooLargeException) {
                rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "file changed size")
            }
            ensureComplete(response)
            if (response.status != 200) rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "HTTP ${response.status} for ${entry.path}")
            val bytes = response.body
            if (bytes.size.toLong() != size || gitBlobSha(bytes) != entry.sha) {
                rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "${entry.path} does not match the commit")
            }
            return bytes
        }

        private suspend fun api(url: String): WebResponse {
            val response = fetch(url, GITHUB_HOSTS, MAX_TREE_BYTES)
            ensureComplete(response)
            return response
        }

        private fun unexpected(response: WebResponse): Nothing {
            val limited = response.status == 429 || (response.status == 403 && response.rateLimitRemaining?.trim() == "0")
            if (limited) rejected(SkillArchiveRejection.RATE_LIMITED)
            rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "HTTP ${response.status}")
        }
    }

    /** GET [url], following at most [MAX_REDIRECTS] redirects inside [hosts], each re-checked as a public HTTPS address. */
    private suspend fun fetch(url: String, hosts: Set<String>, maxBytes: Long): WebResponse {
        var current = url
        var redirects = 0
        while (true) {
            val response = try {
                transport.getBytes(current, maxBytes)
            } catch (e: ResponseTooLargeException) {
                throw e
            } catch (e: IOException) {
                rejected(SkillArchiveRejection.DOWNLOAD_FAILED, e.message)
            }
            if (!response.redirects) return response
            if (++redirects > MAX_REDIRECTS) rejected(SkillArchiveRejection.REDIRECT_REJECTED, "too many redirects")
            val next = response.location?.let { redirectTarget(current, it) }
                ?: rejected(SkillArchiveRejection.REDIRECT_REJECTED, "no valid Location")
            val uri = webUri(next)
            if (uri == null || !next.startsWith("https://") || uri.host.lowercase() !in hosts) {
                rejected(SkillArchiveRejection.REDIRECT_REJECTED, next)
            }
            current = next
        }
    }

    private fun ensureComplete(response: WebResponse) {
        if (response.status == 206 || response.contentRange != null || response.hasUnsupportedEncoding) {
            rejected(SkillArchiveRejection.DOWNLOAD_FAILED, "partial or encoded response")
        }
    }

    companion object {
        const val SKILLS_SH = "skills.sh"
        const val SKILLS_SH_SEARCH = "https://skills.sh/api/search"
        const val MAX_RESULTS = 10
        const val MAX_REDIRECTS = 3
        private const val API = "api.github.com"
        private const val RAW = "raw.githubusercontent.com"
        private const val GITHUB_HOST = SkillLocator.GITHUB
        private const val SKILL_MD = SkillFolder.SKILL_DOCUMENT
        private const val EXECUTABLE = "100755"
        private const val MAX_REF_SEGMENTS = 4
        private const val MAX_NAME_PROBES = 100
        private const val MAX_PROBE_BYTES = 1024L * 1024
        private const val MAX_JSON_BYTES = 1L * 1024 * 1024
        private const val MAX_TREE_BYTES = 8L * 1024 * 1024
        private const val MAX_NAME_CHARS = 120
        const val MAX_LISTED_SKILLS = 200
        const val MAX_EXTERNAL_REPOSITORIES = 8
        private const val MAX_LISTED_DESCRIPTION_CHARS = 300
        private val SHA = Regex("[0-9a-f]{40}")
        private val FILE_MODES = GitTree.PLAIN_FILE_MODES
        private val DROPPED = setOf("__pycache__", "node_modules", "__MACOSX")

        /** GitHub's own hosts: a GitHub source may redirect only among them. */
        val GITHUB_HOSTS = setOf(
            GITHUB_HOST, API, RAW, "codeload.github.com", "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
        )

        /** The hosts an archive at [host] may redirect within. */
        fun hostSet(host: String): Set<String> = when (host) {
            in GITHUB_HOSTS, "www.$GITHUB_HOST" -> GITHUB_HOSTS + "www.$GITHUB_HOST"
            else -> setOf(host)
        }

        private fun encodeSegment(segment: String): String =
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

        private fun gitBlobSha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-1").run {
            update("blob ${bytes.size}\u0000".encodeToByteArray())
            update(bytes)
            digest().toHexString()
        }

        private fun redirectTarget(from: String, location: String): String? = try {
            when {
                location.isBlank() -> null
                // URI.resolve treats a query-only reference as a sibling path; HTTP keeps the current path.
                location.startsWith('?') -> URI(from.substringBefore('#').substringBefore('?') + location).toString()
                else -> URI(from).resolve(URI(location)).toString()
            }
        } catch (_: URISyntaxException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun json(bytes: ByteArray) = try {
            Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (_: SerializationException) {
            null
        } catch (_: CharacterCodingException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun String.bounded(limit: Int): String =
            take(limit).map { if (it.isISOControl()) ' ' else it }.joinToString("")

        private fun rejected(reason: SkillArchiveRejection, detail: String? = null): Nothing =
            throw SkillArchiveRejected(reason, detail)
    }
}
