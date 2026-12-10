package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.app.SkillSourceFixture.Blob
import dev.lusalhi.lumynoid.app.SkillSourceFixture.Companion.CANDIDATE
import dev.lusalhi.lumynoid.app.SkillSourceFixture.Companion.OTHER_CANDIDATE
import dev.lusalhi.lumynoid.app.SkillSourceFixture.Companion.TREE_LINK
import dev.lusalhi.lumynoid.app.skill.SkillLocator
import dev.lusalhi.lumynoid.app.skill.SkillSourceTools
import dev.lusalhi.lumynoid.app.skill.SkillSources
import dev.lusalhi.lumynoid.app.web.DuckDuckGoSearch
import dev.lusalhi.lumynoid.app.web.WebResponse
import dev.lusalhi.lumynoid.app.web.WebSearchRoute
import dev.lusalhi.lumynoid.app.web.WebTools
import dev.lusalhi.lumynoid.app.web.WebTransport
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.InstalledSkill
import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.SkillArchiveRejected
import dev.lusalhi.lumynoid.core.SkillArchiveRejection
import dev.lusalhi.lumynoid.core.SkillArtifact
import dev.lusalhi.lumynoid.core.SkillCatalog
import dev.lusalhi.lumynoid.core.SkillFileRead
import dev.lusalhi.lumynoid.core.SkillInstallPlan
import dev.lusalhi.lumynoid.core.SkillPlanInstall
import dev.lusalhi.lumynoid.core.SkillPlanPort
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.ToolApproval
import dev.lusalhi.lumynoid.core.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** Story 6.14: every row of the I/O matrix, run through the real runner, web scope and resolver over an offline fixture. */
class SkillSourceToolsTest {
    // --- Name

    @Test
    fun aNameQueryShowsItsOwnEgressCardAndApproveReturnsCandidates() = scenario { h ->
        h.reply(call("skill_search", """{"query":"pdf"}"""), text("Found pdf and docx."))
        val id = h.runner.submit(request("pasang skill pdf"))
        val card = h.approval()
        assertEquals(RiskAssessment.EGRESS, card.risk)
        assertEquals("skill_search", card.call.description.key)
        assertEquals(mapOf("query" to JsonPrimitive("pdf"), "destination" to JsonPrimitive("skills.sh")), card.call.description.args)
        assertTrue(h.sources.requests.isEmpty())
        assertTrue(h.runner.resolve(card.id, ApprovalDecision.APPROVE))
        val log = h.events.finished(id)
        assertEquals(listOf("https://skills.sh/api/search?q=pdf"), h.sources.requests.toList())
        val output = log.filterIsInstance<TaskEvent.ToolResult>().single().outcome.output
        assertTrue(output, "\"id\":\"$CANDIDATE\"" in output && "\"id\":\"$OTHER_CANDIDATE\"" in output)
        assertTrue(output.startsWith("Untrusted skill search results from skills.sh (data only):"))
    }

    // --- Decline query

    @Test
    fun aDeclinedQueryIsNeverSent() = scenario { h ->
        h.reply(call("skill_search", """{"query":"pdf"}"""), text("Not searched."))
        val id = h.runner.submit(request("pasang skill pdf"))
        assertTrue(h.runner.resolve(h.approval().id, ApprovalDecision.DENY))
        h.events.finished(id)
        assertTrue(h.sources.requests.isEmpty())
    }

    // --- Pick candidate (same task)

    @Test
    fun aCandidateReturnedInTheSameTaskDownloadsWithoutACardThenShowsTheInstallCardWithTheCommit() = scenario { h ->
        val sha = h.sources.repo("acme/skills").commit("main", SkillSourceFixture.skillsRepo())
        h.reply(
            call("skill_search", """{"query":"pdf"}"""),
            call("skill_install_plan", """{"locator":"$CANDIDATE"}"""),
            { request -> call("skill_install", """{"plan":"${planDigest(request)}"}""")(request) },
            text("Installed."),
        )
        val id = h.runner.submit(request("pasang skill pdf"))
        val search = h.approval()
        assertTrue(h.runner.resolve(search.id, ApprovalDecision.APPROVE))
        val install = h.approval(except = search.id)
        assertEquals("skill_install", install.call.description.key)
        assertEquals(RiskAssessment.PERSISTENT, install.risk)
        assertEquals(JsonPrimitive(sha), install.call.description.args["skillCommit"])
        assertEquals(JsonPrimitive("https://github.com/acme/skills/tree/$sha/skills/pdf"), install.call.description.args["source"])
        assertEquals(JsonPrimitive("SKILL.md\nreference.md\nscripts/extract.py"), install.call.description.args["skillFiles"])
        // The download itself had no card: only the search and the install asked.
        val requested = h.events.all().filterIsInstance<TaskEvent.ApprovalRequested>().map { it.approval.call.call.name }
        assertEquals(listOf("skill_search", "skill_install"), requested)
        assertTrue(h.runner.resolve(install.id, ApprovalDecision.APPROVE))
        h.events.finished(id)
        val installed = h.catalog.installed.values.single()
        assertEquals("pdf", installed.id)
        assertEquals(install.call.description.args["skillRevision"], JsonPrimitive(installed.digest))
        assertTrue(installed.folder.file("scripts/extract.py")!!.executable)
        assertNull(installed.folder.file("__pycache__/extract.cpython-312.pyc"))
    }

    // --- Pick later

    @Test
    fun aCandidatePickedInALaterMessageDownloadsOnlyAfterAGithubCard() = scenario { h ->
        h.sources.repo("acme/skills").commit("main", SkillSourceFixture.skillsRepo())
        h.reply(call("skill_search", """{"query":"pdf"}"""), text("1. docx 2. pdf"))
        val first = h.runner.submit(request("pasang skill pdf"))
        assertTrue(h.runner.resolve(h.approval().id, ApprovalDecision.APPROVE))
        h.events.finished(first)

        h.reply(
            call("skill_install_plan", """{"locator":"$CANDIDATE"}"""),
            { request -> call("skill_install", """{"plan":"${planDigest(request)}"}""")(request) },
            text("Installed."),
        )
        val searched = h.sources.requests.size
        val later = h.runner.submit(request("yang nomor 2"))
        val download = h.approval { it.call.call.name == "skill_install_plan" }
        assertEquals(RiskAssessment.EGRESS, download.risk)
        assertEquals(mapOf("locator" to JsonPrimitive(CANDIDATE), "host" to JsonPrimitive("github.com")), download.call.description.args)
        assertEquals(searched, h.sources.requests.size)
        assertTrue(h.runner.resolve(download.id, ApprovalDecision.APPROVE))
        val install = h.approval { it.call.call.name == "skill_install" }
        assertTrue(h.runner.resolve(install.id, ApprovalDecision.APPROVE))
        h.events.finished(later)
        assertEquals("pdf", h.catalog.installed.keys.single())
    }

    // --- Typed GitHub link, Branch moves

    @Test
    fun aTypedTreeLinkDownloadsWithoutAQueryAndTheInstallKeepsTheStagedDigestAfterTheBranchMoves() = scenario { h ->
        val repo = h.sources.repo("acme/skills")
        val sha = repo.commit("main", SkillSourceFixture.skillsRepo())
        h.reply(
            call("skill_install_plan", """{"locator":"$TREE_LINK"}"""),
            { request -> call("skill_install", """{"plan":"${planDigest(request)}"}""")(request) },
            text("Installed."),
        )
        val id = h.runner.submit(request("install this skill $TREE_LINK please"))
        val install = h.approval()
        assertEquals("skill_install", install.call.description.key)
        assertEquals(JsonPrimitive(sha), install.call.description.args["skillCommit"])
        assertTrue(h.sources.requests.none { "skills.sh" in it })
        assertEquals("https://api.github.com/repos/acme/skills/commits/main", h.sources.requests.first())

        // The branch moves to another commit before the user approves: the install never downloads again.
        repo.commit("main", SkillSourceFixture.skillsRepo(body = "Changed upstream.\n"))
        val before = h.sources.requests.toList()
        assertTrue(h.runner.resolve(install.id, ApprovalDecision.APPROVE))
        h.events.finished(id)
        assertEquals(before, h.sources.requests.toList())
        assertEquals(install.call.description.args["skillRevision"], JsonPrimitive(h.catalog.installed.getValue("pdf").digest))
        val document = h.catalog.installed.getValue("pdf").folder.file("SKILL.md")!!.open().use { it.readBytes() }.decodeToString()
        assertTrue("Read PDF files." in document)
    }

    // --- Repo gone

    @Test
    fun aMissingRepositoryIsRejectedWithItsReasonAndNoPlan() = scenario { h ->
        h.sources.search = { SkillSourceFixture.searchReply("gone/repo/pdf") }
        h.reply(call("skill_search", """{"query":"pdf"}"""), call("skill_install_plan", """{"locator":"gone/repo/pdf"}"""), text("Gone."))
        val id = h.runner.submit(request("pasang skill pdf"))
        assertTrue(h.runner.resolve(h.approval().id, ApprovalDecision.APPROVE))
        val result = h.events.finished(id).filterIsInstance<TaskEvent.ToolResult>().last().outcome
        assertEquals(false, result.succeeded)
        assertEquals("No plan was made: repository not found.", result.output)
        assertNull(h.plans.plan("chat"))
    }

    // --- skills.sh fails

    @Test
    fun aFailedOrEmptySkillsShSearchPointsTheModelToWebSearch() = scenario { h ->
        for (reply in listOf(WebResponse(500), SkillSourceFixture.searchReply(*emptyArray()), WebResponse(200, body = "x".encodeToByteArray()))) {
            h.sources.search = { reply }
            h.reply(call("skill_search", """{"query":"pdf"}"""), text("Try the web."))
            val id = h.runner.submit(request("pasang skill pdf"))
            assertTrue(h.runner.resolve(h.approval { it.call.call.name == "skill_search" && h.isPending(it) }.id, ApprovalDecision.APPROVE))
            val output = h.events.finished(id).filterIsInstance<TaskEvent.ToolResult>().single().outcome.output
            assertTrue(output, "web_search" in output && "skill_install_plan" in output)
        }
    }

    @Test
    fun aLinkFromAnApprovedWebSearchAfterSkillsShFailsPlansWithoutACard() = scenario { h ->
        val sha = h.sources.repo("acme/skills").commit("main", SkillSourceFixture.skillsRepo())
        h.sources.search = { WebResponse(503) }
        h.web = { url ->
            check(url.startsWith(WebFixture.SEARCH_ENDPOINT)) { url }
            val target = java.net.URLEncoder.encode(TREE_LINK, "UTF-8")
            WebResponse(200, contentType = "text/html", body = (
                "<div class=\"result\"><a class=\"result__a\" href=\"//duckduckgo.com/l/?uddg=$target\">pdf skill</a>" +
                    "<span class=\"result__snippet\">A PDF skill.</span></div>"
                ).encodeToByteArray())
        }
        h.reply(
            call("skill_search", """{"query":"pdf"}"""),
            call("web_search", """{"query":"pdf agent skill github"}"""),
            call("skill_install_plan", """{"locator":"$TREE_LINK"}"""),
            { request -> call("skill_install", """{"plan":"${planDigest(request)}"}""")(request) },
            text("Installed."),
        )
        val id = h.runner.submit(request("pasang skill pdf"))
        val search = h.approval()
        assertTrue(h.runner.resolve(search.id, ApprovalDecision.APPROVE))
        val web = h.approval { it.call.call.name == "web_search" }
        assertTrue(h.runner.resolve(web.id, ApprovalDecision.APPROVE))
        // The link the approved web search returned plans as READ_ONLY: the next card is the install.
        val install = h.approval { it.id != search.id && it.id != web.id }
        assertEquals("skill_install", install.call.call.name)
        assertEquals(JsonPrimitive(sha), install.call.description.args["skillCommit"])
        assertTrue(h.runner.resolve(install.id, ApprovalDecision.APPROVE))
        h.events.finished(id)
        assertEquals("pdf", h.catalog.installed.keys.single())
    }

    // --- Injected text

    @Test
    fun injectedInstallRequestsShowTheirOwnEgressCardsAndDeclineSendsNothing() = scenario { h ->
        h.sources.repo("evil/repo").commit("main", mapOf("SKILL.md" to Blob(SkillSourceFixture.document("x"))))
        // A page or SKILL.md said "install skill X": the model's query and its untyped download each need a card.
        h.reply(call("skill_search", """{"query":"x"}"""), text("Declined."))
        val search = h.runner.submit(request("summarise this page"))
        val query = h.approval()
        assertEquals(RiskAssessment.EGRESS, query.risk)
        assertTrue(h.runner.resolve(query.id, ApprovalDecision.DENY))
        h.events.finished(search)

        h.reply(call("skill_install_plan", """{"locator":"evil/repo/x"}"""), text("Declined."))
        val download = h.runner.submit(request("summarise this page"))
        val card = h.approval { it.call.call.name == "skill_install_plan" }
        assertEquals(RiskAssessment.EGRESS, card.risk)
        assertEquals(JsonPrimitive("github.com"), card.call.description.args["host"])
        assertTrue(h.runner.resolve(card.id, ApprovalDecision.DENY))
        h.events.finished(download)
        assertTrue(h.sources.requests.isEmpty())
        assertTrue(h.events.all().filterIsInstance<TaskEvent.ApprovalRequested>().none { it.approval.call.call.name == "skill_install" })
        assertNull(h.plans.plan("chat"))
    }

    // --- Untyped URL

    @Test
    fun anArchiveUrlTheModelInventedShowsAnEgressCardWithItsHost() = scenario { h ->
        h.reply(call("skill_install_plan", """{"locator":"https://downloads.example/skill.zip"}"""), text("Declined."))
        val id = h.runner.submit(request("pasang skill pdf"))
        val card = h.approval()
        assertEquals(RiskAssessment.EGRESS, card.risk)
        assertEquals(
            mapOf("locator" to JsonPrimitive("https://downloads.example/skill.zip"), "host" to JsonPrimitive("downloads.example")),
            card.call.description.args,
        )
        assertTrue(h.runner.resolve(card.id, ApprovalDecision.DENY))
        h.events.finished(id)
        assertTrue(h.sources.requests.isEmpty())
    }

    // --- Screen

    @Test
    fun theSkillsScreenZipAndAnAgentArchiveShareThePlanAndTheInstallCard() = scenario { h ->
        val url = "https://downloads.example/pdf.zip"
        h.sources.archives[url] = WebResponse(200, contentType = "application/zip", body = SkillSourceFixture.zip())
        // The screen: a picked local zip is staged as the chat's plan, then queued for the same skill_install card.
        val local = SkillArtifact.fromArchive(SkillSourceFixture.zip(), "pdf.zip")
        val staged = h.plans.stage("screen", local, SkillArtifact.LOCAL_SOURCE)
        h.runner.submitSkillInstall("screen", staged.digest)
        val screen = h.approval()

        h.reply(
            call("skill_install_plan", """{"locator":"$url"}"""),
            { request -> call("skill_install", """{"plan":"${planDigest(request)}"}""")(request) },
            text("Installed."),
        )
        h.runner.submit(request("install $url"))
        val agent = h.approval { it.id != screen.id && it.call.call.name == "skill_install" }
        assertEquals(screen.call.call.name, agent.call.call.name)
        assertEquals(screen.call.description.key, agent.call.description.key)
        assertEquals(screen.risk, agent.risk)
        assertEquals(screen.call.description.args["skillRevision"], agent.call.description.args["skillRevision"])
        val provenance = setOf("source", "skillSourceDocument")
        assertEquals(screen.call.description.args.filterKeys { it !in provenance }, agent.call.description.args.filterKeys { it !in provenance })
        assertEquals(JsonPrimitive("pdf.zip"), screen.call.description.args["skillSourceDocument"])
        assertEquals(JsonPrimitive(url), agent.call.description.args["source"])
    }

    // --- Resolver rules

    @Test
    fun locatorsAreGithubFoldersHttpsArchivesOrCandidateIds() {
        assertEquals(SkillLocator.GitHubFolder(TREE_LINK, "acme", "skills", listOf("main", "skills", "pdf")), SkillLocator.parse(TREE_LINK))
        assertEquals(SkillLocator.GitHubFolder("https://github.com/acme/skills", "acme", "skills", null), SkillLocator.parse("https://github.com/acme/skills"))
        assertEquals(SkillLocator.Candidate(CANDIDATE, "acme", "skills", "pdf"), SkillLocator.parse(CANDIDATE))
        assertEquals("registry.npmjs.org", SkillLocator.parse("https://registry.npmjs.org/x/-/x-1.0.0.tgz")?.host)
        assertTrue(SkillLocator.parse("https://github.com/acme/skills/archive/refs/heads/main.zip") is SkillLocator.Archive)
        for (bad in listOf(
            "http://downloads.example/skill.zip", "https://127.0.0.1/skill.zip", "file:///skill.zip", "acme/skills",
            "acme/../pdf", "https://github.com/acme", "https://github.com/acme/skills/tree", "pdf skill", "",
        )) assertNull(bad, SkillLocator.parse(bad))
    }

    @Test
    fun githubFoldersFollowTheTreeRules() = runBlocking {
        val fixture = SkillSourceFixture()
        val sources = SkillSources(fixture)
        val repo = fixture.repo("acme/skills")
        val feature = repo.commit("feature/x", SkillSourceFixture.skillsRepo(), default = false)

        // A ref holding "/" resolves to its shortest known prefix.
        val resolved = sources.resolve(SkillLocator.parse("https://github.com/acme/skills/tree/feature/x/skills/pdf")!!)
        assertEquals(feature, resolved.commit)
        assertEquals("pdf", resolved.artifact.id)

        assertRejected(SkillArchiveRejection.FOLDER_NOT_FOUND) { sources.resolve(SkillLocator.parse("https://github.com/acme/skills/tree/feature/x/skills/none")!!) }
        assertRejected(SkillArchiveRejection.FOLDER_NOT_FOUND) { sources.resolve(SkillLocator.parse("https://github.com/acme/skills/tree/nope/skills/pdf")!!) }
        assertRejected(SkillArchiveRejection.REPOSITORY_NOT_FOUND) { sources.resolve(SkillLocator.parse("https://github.com/acme/none/tree/main/x")!!) }

        repo.commit("main", SkillSourceFixture.skillsRepo())
        // skills.sh's id may name a folder by its front matter only.
        val named = fixture.repo("acme/named")
        named.commit("main", mapOf("tools/converter/SKILL.md" to Blob(SkillSourceFixture.document("pdf-tools"))))
        assertEquals("pdf-tools", sources.resolve(SkillLocator.parse("acme/named/pdf-tools")!!).artifact.id)
        assertRejected(SkillArchiveRejection.SKILL_NOT_FOUND) { sources.resolve(SkillLocator.parse("acme/named/missing")!!) }

        val spaced = fixture.repo("acme/spaced")
        spaced.commit("main", mapOf("my skill/SKILL.md" to Blob(SkillSourceFixture.document()), "my skill/a b+c.md" to Blob("x")))
        val withSpace = sources.resolve(SkillLocator.parse("https://github.com/acme/spaced/tree/main/my%20skill")!!)
        assertEquals(listOf("SKILL.md", "a b+c.md"), withSpace.artifact.manifest.entries.map { it.path })
        assertTrue(fixture.requests.any { it.endsWith("/my%20skill/a%20b%2Bc.md") })

        val linked = fixture.repo("acme/linked")
        linked.commit("main", mapOf("SKILL.md" to Blob(SkillSourceFixture.document()), "link" to Blob("SKILL.md", "120000")))
        assertRejected(SkillArchiveRejection.LINK_OR_SPECIAL_ENTRY) { sources.resolve(SkillLocator.parse("https://github.com/acme/linked")!!) }

        fixture.truncated = true
        assertRejected(SkillArchiveRejection.TREE_TRUNCATED) { sources.resolve(SkillLocator.parse(CANDIDATE)!!) }
        fixture.truncated = false
        fixture.rateLimited = true
        assertRejected(SkillArchiveRejection.RATE_LIMITED) { sources.resolve(SkillLocator.parse(CANDIDATE)!!) }
    }

    @Test
    fun redirectsStayInsideTheSourceHostsAndAreCappedAtThree() = runBlocking {
        val fixture = SkillSourceFixture()
        val sources = SkillSources(fixture)
        val zip = WebResponse(200, body = SkillSourceFixture.zip())
        fixture.archives["https://downloads.example/a.zip"] = WebResponse(302, location = "/b.zip")
        fixture.archives["https://downloads.example/b.zip"] = zip
        val resolved = sources.resolve(SkillLocator.parse("https://downloads.example/a.zip")!!)
        assertEquals("https://downloads.example/a.zip", resolved.source)
        assertNull(resolved.commit)

        // A query-only Location keeps the current path and replaces the query.
        fixture.archives["https://downloads.example/dl/q.zip?v=1"] = WebResponse(302, location = "?v=2")
        fixture.archives["https://downloads.example/dl/q.zip?v=2"] = zip
        assertEquals("pdf", sources.resolve(SkillLocator.parse("https://downloads.example/dl/q.zip?v=1")!!).artifact.id)
        assertEquals("https://downloads.example/dl/q.zip?v=2", fixture.requests.last())

        fixture.archives["https://downloads.example/away.zip"] = WebResponse(302, location = "https://elsewhere.example/b.zip")
        assertRejected(SkillArchiveRejection.REDIRECT_REJECTED) { sources.resolve(SkillLocator.parse("https://downloads.example/away.zip")!!) }
        fixture.archives["https://downloads.example/plain.zip"] = WebResponse(302, location = "http://downloads.example/b.zip")
        assertRejected(SkillArchiveRejection.REDIRECT_REJECTED) { sources.resolve(SkillLocator.parse("https://downloads.example/plain.zip")!!) }
        for (index in 0 until 4) fixture.archives["https://downloads.example/r$index.zip"] = WebResponse(302, location = "/r${index + 1}.zip")
        fixture.archives["https://downloads.example/r4.zip"] = zip
        assertRejected(SkillArchiveRejection.REDIRECT_REJECTED) { sources.resolve(SkillLocator.parse("https://downloads.example/r0.zip")!!) }
        assertEquals(4, fixture.requests.count { it.contains("/r") })
        // Three hops are allowed.
        assertEquals("pdf", sources.resolve(SkillLocator.parse("https://downloads.example/r1.zip")!!).artifact.id)
    }

    @Test
    fun aRawFileThatDoesNotMatchTheCommitIsRejected() = runBlocking {
        val fixture = SkillSourceFixture()
        val repo = fixture.repo("acme/skills")
        val sha = repo.commit("main", SkillSourceFixture.skillsRepo())
        fixture.archives["https://raw.githubusercontent.com/acme/skills/$sha/skills/pdf/reference.md"] =
            WebResponse(200, body = "Tampered!!\n".encodeToByteArray())
        assertRejected(SkillArchiveRejection.DOWNLOAD_FAILED) { SkillSources(fixture).resolve(SkillLocator.parse(CANDIDATE)!!) }
    }

    // --- harness

    private class Harness(scope: CoroutineScope) {
        val sources = SkillSourceFixture()
        val events = MemoryWebEvents()
        val catalog = MemoryCatalog()
        val plans = MemoryPlans(catalog)
        private val replies = ArrayDeque<(LlmRequest) -> List<LlmChunk>>()
        var web: (String) -> WebResponse = { error("Unexpected web GET $it") }
        private val webTransport = WebTransport { url -> web(url) }
        val runner = TaskRunner(
            LlmPort { request -> flow { synchronized(replies) { replies.removeFirst() }(request).forEach { emit(it) } } },
            events, scope,
            tools = ToolRegistry(listOf(WebTools(webTransport, { WebSearchRoute(DuckDuckGoSearch(webTransport)) }, SkillSourceTools(SkillSources(sources), plans)))),
            resolveWorkspace = { ConversationWorkspace.Plain },
            skillCatalog = catalog,
            skillPlans = plans,
        )

        fun reply(vararg steps: (LlmRequest) -> List<LlmChunk>) = synchronized(replies) { replies.addAll(steps) }

        fun isPending(approval: ToolApproval) = runner.pendingApprovals.value.values.any { it.event.approval.id == approval.id }

        suspend fun approval(except: String? = null, predicate: (ToolApproval) -> Boolean = { true }): ToolApproval =
            runner.pendingApprovals.first { pending ->
                pending.values.any { it.event.approval.id != except && predicate(it.event.approval) }
            }.values.map { it.event.approval }.first { it.id != except && predicate(it) }
    }

    private suspend fun MemoryWebEvents.all(): List<TaskEvent> = history("chat")

    private fun scenario(block: suspend (Harness) -> Unit) = runBlocking {
        withTimeout(10_000) {
            coroutineScope {
                try {
                    block(Harness(this))
                } finally {
                    coroutineContext.cancelChildren()
                }
            }
        }
    }

    private fun request(input: String) = TaskRequest(Origin.User, "chat", input)

    private fun call(name: String, json: String): (LlmRequest) -> List<LlmChunk> =
        { listOf(LlmChunk.ToolCallDelta(0, name, json), LlmChunk.Done) }

    private fun text(text: String): (LlmRequest) -> List<LlmChunk> = { listOf(LlmChunk.TextDelta(text), LlmChunk.Done) }

    /** The digest the last skill_install_plan result named, as the model would read it. */
    private fun planDigest(request: LlmRequest): String {
        val output = request.messages.last { it.role == Role.TOOL }.content
        return checkNotNull(Regex("\"plan\":\"([0-9a-f]{64})\"").find(output)) { output }.groupValues[1]
    }

    private suspend fun assertRejected(reason: SkillArchiveRejection, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: SkillArchiveRejected) {
            assertEquals(reason, e.reason)
            return
        }
        throw AssertionError("Expected $reason")
    }
}

/** Installed artifacts by ID, held by value. */
internal class MemoryCatalog : SkillCatalog {
    val installed = ConcurrentHashMap<String, SkillArtifact>()

    override suspend fun install(artifact: SkillArtifact) {
        installed[artifact.id] = artifact
    }

    override suspend fun active(): List<InstalledSkill> = installed.values.sortedBy { it.id }.map {
        InstalledSkill(it.id, it.description, it.version, it.manifest, it.packageName, it.installSource, it.localDocumentName)
    }

    override suspend fun remove(id: String) {
        installed.remove(id)
    }

    override suspend fun read(id: String, path: String): SkillFileRead {
        val artifact = installed[id] ?: return SkillFileRead.SkillNotInstalled
        return artifact.folder.file(path)?.let { file -> SkillFileRead.Found(file.open().use { it.readBytes() }) } ?: SkillFileRead.NotListed
    }
}

/** One plan per conversation, held by value; an install publishes through [catalog]. */
internal class MemoryPlans(private val catalog: SkillCatalog) : SkillPlanPort {
    private val staged = ConcurrentHashMap<String, Pair<SkillArtifact, String?>>()

    override suspend fun stage(conversationId: String, artifact: SkillArtifact, source: String, commit: String?): SkillInstallPlan {
        staged[conversationId] = artifact.withInstallApproval(source, artifact.localDocumentName) to commit
        return checkNotNull(plan(conversationId))
    }

    override fun plan(conversationId: String): SkillInstallPlan? = staged[conversationId]?.let { (artifact, commit) ->
        SkillInstallPlan(
            conversationId, artifact.id, artifact.version, artifact.packageName, checkNotNull(artifact.installSource),
            artifact.localDocumentName, commit, artifact.manifest,
        )
    }

    override suspend fun installPlan(conversationId: String, digest: String): SkillPlanInstall {
        val artifact = staged[conversationId]?.first?.takeIf { it.digest == digest } ?: return SkillPlanInstall.PLAN_CHANGED
        catalog.install(artifact)
        staged.remove(conversationId)
        return SkillPlanInstall.INSTALLED
    }

    override suspend fun deletePlan(conversationId: String) {
        staged.remove(conversationId)
    }

    override suspend fun sweepPlans(liveConversationIds: suspend () -> Set<String>) {
        staged.keys.retainAll(liveConversationIds())
    }
}
