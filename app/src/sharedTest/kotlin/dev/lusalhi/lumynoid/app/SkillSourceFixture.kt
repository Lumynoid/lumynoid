package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.app.web.ResponseTooLargeException
import dev.lusalhi.lumynoid.app.web.SkillTransport
import dev.lusalhi.lumynoid.app.web.WebResponse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * An offline GitHub, skills.sh and archive host for skill source tests: anonymous API calls for commits and recursive trees,
 * raw files by commit SHA, and the skills.sh search JSON. Every URL asked for is kept in [requests].
 */
internal class SkillSourceFixture : SkillTransport {
    val requests = CopyOnWriteArrayList<String>()
    val repos = mutableMapOf<String, Repo>()
    val archives = mutableMapOf<String, WebResponse>()
    var search: (String) -> WebResponse = { searchReply() }
    var rateLimited = false
    var truncated = false

    class Blob(val bytes: ByteArray, val mode: String = "100644") {
        constructor(text: String, mode: String = "100644") : this(text.encodeToByteArray(), mode)
    }

    class Repo {
        val refs = mutableMapOf<String, String>()
        val commits = mutableMapOf<String, Map<String, Blob>>()

        /** Points [ref] (and HEAD when [default]) at a new commit holding [files]; returns its SHA. */
        fun commit(ref: String, files: Map<String, Blob>, default: Boolean = true): String {
            val sha = sha1("commit ${commits.size} $ref ${files.keys}".encodeToByteArray())
            commits[sha] = files
            refs[ref] = sha
            if (default) refs["HEAD"] = sha
            return sha
        }
    }

    fun repo(name: String): Repo = repos.getOrPut(name) { Repo() }

    override suspend fun getBytes(url: String, maxBytes: Long): WebResponse {
        val response = respond(url)
        if (response.status in 200..299 && response.body.size > maxBytes) throw ResponseTooLargeException("Too large")
        return response
    }

    /** The fixture's answer to one GET, recorded in [requests]; an interceptor client can serve it on a device. */
    fun respond(url: String): WebResponse {
        requests += url
        return route(url)
    }

    private fun route(url: String): WebResponse {
        archives[url]?.let { return it }
        val uri = URI(url)
        // A path keeps '+' literal, as GitHub does; only %XX escapes decode.
        val segments = uri.rawPath.split('/').filter { it.isNotEmpty() }.map { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
        return when (uri.host) {
            "skills.sh" -> {
                check(uri.path == "/api/search") { url }
                search(URLDecoder.decode(uri.rawQuery.removePrefix("q="), "UTF-8"))
            }
            "api.github.com" -> {
                if (rateLimited) return WebResponse(403, rateLimitRemaining = "0")
                check(segments[0] == "repos") { url }
                val repo = repos["${segments[1]}/${segments[2]}"] ?: return WebResponse(404)
                when (segments[3]) {
                    "commits" -> segments.drop(4).joinToString("/").let { ref -> repo.refs[ref] ?: ref.takeIf { it in repo.commits } }
                        ?.let { json(buildJsonObject { put("sha", it) }.toString()) }
                        ?: WebResponse(422)
                    "git" -> {
                        check(segments[4] == "trees" && uri.rawQuery == "recursive=1") { url }
                        val files = repo.commits[segments[5]] ?: return WebResponse(404)
                        json(tree(files))
                    }
                    else -> error("Unexpected API call $url")
                }
            }
            "raw.githubusercontent.com" -> {
                val files = repos["${segments[0]}/${segments[1]}"]?.commits?.get(segments[2]) ?: return WebResponse(404)
                val blob = files[segments.drop(3).joinToString("/")] ?: return WebResponse(404)
                WebResponse(200, contentType = "text/plain", body = blob.bytes)
            }
            else -> error("Unexpected skill source GET: $url")
        }
    }

    private fun tree(files: Map<String, Blob>): String {
        val folders = files.keys.flatMap { path ->
            path.split('/').dropLast(1).runningReduce { a, b -> "$a/$b" }
        }.toSortedSet()
        val entries = folders.map { buildJsonObject { put("path", it); put("mode", "040000"); put("type", "tree"); put("sha", sha1(it.encodeToByteArray())) } } +
            files.map { (path, blob) ->
                buildJsonObject {
                    put("path", path)
                    put("mode", blob.mode)
                    put("type", if (blob.mode == "160000") "commit" else "blob")
                    put("sha", gitBlobSha(blob.bytes))
                    put("size", blob.bytes.size)
                }
            }
        return buildJsonObject {
            put("sha", "tree")
            put("tree", JsonArray(entries))
            put("truncated", truncated)
        }.toString()
    }

    companion object {
        const val SKILL_ID = "pdf"
        const val CANDIDATE = "acme/skills/pdf"
        const val OTHER_CANDIDATE = "acme/skills/docx"
        const val TREE_LINK = "https://github.com/acme/skills/tree/main/skills/pdf"

        fun document(name: String = SKILL_ID, body: String = "Read PDF files.\n") =
            "---\nname: $name\ndescription: Work with PDF files.\nmetadata:\n  version: 1.0\n---\n$body"

        /** The pdf skill folder at `skills/pdf` of `acme/skills`, beside another skill and some clutter. */
        fun skillsRepo(body: String = "Read PDF files.\n"): Map<String, Blob> = mapOf(
            "README.md" to Blob("Skills\n"),
            "skills/pdf/SKILL.md" to Blob(document(body = body)),
            "skills/pdf/scripts/extract.py" to Blob("print('pdf')\n", "100755"),
            "skills/pdf/reference.md" to Blob("Reference.\n"),
            "skills/pdf/__pycache__/extract.cpython-312.pyc" to Blob("cache"),
            "skills/docx/SKILL.md" to Blob(document("docx")),
        )

        // --- Claude marketplace (6.15)

        const val MARKETPLACE_LINK = "https://github.com/acme/market"
        const val MARKETPLACE_NAME = "acme-market"

        /**
         * `acme/market`: plugin `alpha` in `./plugins/a` (skills `pdf` and `csv`, plus commands) and plugin `beta` from the
         * `acme/beta-plugin` repository ([betaPluginRepo]). `plugins/c/skills/secret` exists but belongs to no plugin.
         */
        fun marketplaceRepo(marketplace: String = marketplaceJson()): Map<String, Blob> = mapOf(
            ".claude-plugin/marketplace.json" to Blob(marketplace),
            "README.md" to Blob("Marketplace\n"),
            "plugins/a/skills/pdf/SKILL.md" to Blob(document("pdf")),
            "plugins/a/skills/pdf/reference.md" to Blob("Reference.\n"),
            "plugins/a/skills/csv/SKILL.md" to Blob(document("csv")),
            "plugins/a/commands/run.md" to Blob("Run something.\n"),
            "plugins/c/skills/secret/SKILL.md" to Blob(document("secret")),
        )

        fun marketplaceJson(plugins: String = """[
            {"name":"alpha","source":"./plugins/a","description":"Alpha tools"},
            {"name":"beta","source":{"source":"github","repo":"acme/beta-plugin"}}
        ]""") = """{"name":"$MARKETPLACE_NAME","owner":{"name":"Acme"},"plugins":$plugins}"""

        /** Plugin `beta`'s own repository: one skill `docx`, plus agents, hooks and an MCP server that are never installed. */
        fun betaPluginRepo(): Map<String, Blob> = mapOf(
            ".claude-plugin/plugin.json" to Blob("""{"name":"beta","description":"Beta"}"""),
            "skills/docx/SKILL.md" to Blob(document("docx", "Write DOCX files.\n")),
            "skills/docx/scripts/convert.py" to Blob("print('docx')\n", "100755"),
            "agents/reviewer.md" to Blob("Review.\n"),
            "hooks/hooks.json" to Blob("{}"),
            ".mcp.json" to Blob("{}"),
        )

        fun searchReply(vararg ids: String = arrayOf(CANDIDATE, OTHER_CANDIDATE)) = json(buildJsonObject {
            put("skills", JsonArray(ids.map { id ->
                buildJsonObject {
                    put("id", id)
                    put("source", id.substringBeforeLast('/'))
                    put("skillId", id.substringAfterLast('/'))
                    put("name", id.substringAfterLast('/'))
                    put("installs", 42)
                }
            }))
        }.toString())

        fun json(text: String) = WebResponse(200, contentType = "application/json", body = text.encodeToByteArray())

        /** A plain zip of `SKILL.md` and a reference file. */
        fun zip(name: String = SKILL_ID): ByteArray {
            val bytes = ByteArrayOutputStream()
            ZipOutputStream(bytes).use { zip ->
                for ((path, text) in listOf("SKILL.md" to document(name), "reference.md" to "Reference.\n")) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(text.encodeToByteArray())
                    zip.closeEntry()
                }
            }
            return bytes.toByteArray()
        }

        fun gitBlobSha(bytes: ByteArray): String = sha1("blob ${bytes.size}\u0000".encodeToByteArray() + bytes)

        private fun sha1(bytes: ByteArray) = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
