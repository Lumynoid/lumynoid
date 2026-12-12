package dev.lusalhi.lumynoid.app

import dev.lusalhi.lumynoid.app.SkillSourceFixture.Blob
import dev.lusalhi.lumynoid.app.SkillSourceFixture.Companion.CANDIDATE
import dev.lusalhi.lumynoid.app.SkillSourceFixture.Companion.MARKETPLACE_LINK
import dev.lusalhi.lumynoid.app.SkillSourceFixture.Companion.MARKETPLACE_NAME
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
import dev.lusalhi.lumynoid.core.SkillPluginOrigin
import dev.lusalhi.lumynoid.core.SkillPluginPart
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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

    // --- 6.15 Claude marketplace: Two plugins

    @Test
    fun aTypedMarketplaceLinkListsBothPluginsWithTheirSkillsAndIdsWithoutACard() = scenario { h ->
        val (market, beta) = h.marketplace()
        h.reply(call("skill_marketplace", """{"locator":"$MARKETPLACE_LINK"}"""), text("Listed."))
        val id = h.runner.submit(request("what skills are in $MARKETPLACE_LINK ?"))
        val log = h.events.finished(id)
        assertTrue(log.none { it is TaskEvent.ApprovalRequested })
        val result = log.filterIsInstance<TaskEvent.ToolResult>().single().outcome
        assertEquals(true, result.succeeded)
        val listing = listing(result.output)
        assertEquals(MARKETPLACE_NAME, listing.string("marketplace"))
        assertEquals(market, listing.string("commit"))
        val (alpha, betaPlugin) = listing.plugins()
        assertEquals("alpha", alpha.string("plugin"))
        assertEquals("./plugins/a", alpha.string("source"))
        assertEquals(
            listOf("marketplace:acme/market@$market/alpha/csv", "marketplace:acme/market@$market/alpha/pdf"),
            alpha.skillIds(),
        )
        assertEquals(listOf("commands"), alpha.strings("notInstalled"))
        assertEquals("beta", betaPlugin.string("plugin"))
        assertEquals("https://github.com/acme/beta-plugin/tree/$beta", betaPlugin.string("source"))
        assertEquals(listOf("marketplace:acme/market@$market/beta/docx"), betaPlugin.skillIds())
        assertEquals(listOf("agents", "hooks", "mcp_servers"), betaPlugin.strings("notInstalled"))
        val docx = (betaPlugin["skills"] as JsonArray).single() as JsonObject
        assertEquals("docx", docx.string("name"))
        assertEquals("Work with PDF files.", docx.string("description"))
        assertTrue(result.output.startsWith("Untrusted Claude marketplace listing"))
    }

    // --- Pick and install (same task); AC 1 and AC 2

    @Test
    fun aSkillPickedFromTheListingInTheSameTaskPlansWithoutACardAndInstallsTheSameDigestAsADirectTreeLink() = scenario { h ->
        val (market, beta) = h.marketplace()
        val pick = "marketplace:acme/market@$market/beta/docx"
        h.reply(
            call("skill_marketplace", """{"locator":"$MARKETPLACE_LINK"}"""),
            call("skill_install_plan", """{"locator":"$pick"}"""),
            { request -> call("skill_install", """{"plan":"${planDigest(request)}"}""")(request) },
            text("Installed."),
        )
        val id = h.runner.submit(request("pasang skill docx dari $MARKETPLACE_LINK"))
        val install = h.approval()
        // AC 2: no card before the install card.
        assertEquals("skill_install", install.call.call.name)
        val args = install.call.description.args
        assertEquals(JsonPrimitive("https://github.com/acme/beta-plugin/tree/$beta/skills/docx"), args["source"])
        assertEquals(JsonPrimitive(beta), args["skillCommit"])
        assertEquals(JsonPrimitive("beta"), args["skillPlugin"])
        assertEquals(JsonPrimitive(MARKETPLACE_NAME), args["skillMarketplace"])
        assertEquals(JsonPrimitive("agents,hooks,mcp_servers"), args["skillSkippedParts"])
        assertTrue(h.runner.resolve(install.id, ApprovalDecision.APPROVE))
        val log = h.events.finished(id)
        assertEquals(listOf("skill_install"), log.filterIsInstance<TaskEvent.ApprovalRequested>().map { it.approval.call.call.name })
        val installed = h.catalog.installed.getValue("docx")
        assertEquals(args["skillRevision"], JsonPrimitive(installed.digest))
        assertTrue(installed.folder.file("scripts/convert.py")!!.executable)

        // AC 1: a direct tree link to the same folder and commit gives the same manifest digest and source.
        val direct = SkillSources(h.sources).resolve(SkillLocator.parse("https://github.com/acme/beta-plugin/tree/$beta/skills/docx")!!)
        assertEquals(direct.artifact.digest, installed.digest)
        assertEquals(direct.source, installed.installSource)
        assertNull(direct.plugin)
    }

    @Test
    fun aMarketplaceIdPlansAPluginOfTheSameRepositoryAtTheIdsCommitWithOneTreeCall() = runBlocking {
        val fixture = SkillSourceFixture()
        val market = fixture.repo("acme/market").commit("main", SkillSourceFixture.marketplaceRepo())
        val resolved = SkillSources(fixture).resolve(SkillLocator.parse("marketplace:acme/market@$market/alpha/pdf")!!)
        assertEquals("https://github.com/acme/market/tree/$market/plugins/a/skills/pdf", resolved.source)
        assertEquals(market, resolved.commit)
        assertEquals(SkillPluginOrigin(MARKETPLACE_NAME, "alpha", listOf(SkillPluginPart.COMMANDS)), resolved.plugin)
        assertEquals(listOf("SKILL.md", "reference.md"), resolved.artifact.manifest.entries.map { it.path })
        // No commit call: the id holds the commit.
        assertEquals(listOf("https://api.github.com/repos/acme/market/git/trees/$market?recursive=1"), fixture.requests.filter { "api.github.com" in it })
    }

    // --- Root plugin

    @Test
    fun aRootPluginWithAnExplicitSkillsListOffersExactlyThoseSkills() = runBlocking {
        val fixture = SkillSourceFixture()
        fixture.repo("acme/root").commit("main", mapOf(
            ".claude-plugin/marketplace.json" to Blob(SkillSourceFixture.marketplaceJson(
                """[{"name":"document-skills","source":"./","strict":false,"skills":["./skills/x"]}]""",
            )),
            "skills/x/SKILL.md" to Blob(SkillSourceFixture.document("x")),
            "skills/y/SKILL.md" to Blob(SkillSourceFixture.document("y")),
            "SKILL.md" to Blob(SkillSourceFixture.document("root")),
        ))
        val listing = marketplace(fixture, "https://github.com/acme/root")
        val plugin = listing.plugins.single()
        assertEquals(listOf("x"), plugin.skills.map { it.folder.substringAfterLast('/') })
        assertEquals("./", plugin.source)
        assertTrue(plugin.skipped.isEmpty())
        // A tree link with no folder names the ref.
        val pinned = marketplace(fixture, "https://github.com/acme/root/tree/main")
        assertEquals(listing.commit, pinned.commit)
    }

    // --- Broken JSON, No marketplace

    @Test
    fun aBrokenOrMissingMarketplaceIsRejectedWithItsReasonAndNoList() = scenario { h ->
        h.sources.repo("acme/broken").commit("main", SkillSourceFixture.marketplaceRepo(marketplace = "{\"plugins\": ["))
        h.sources.repo("acme/noplugins").commit("main", SkillSourceFixture.marketplaceRepo(marketplace = """{"name":"x","plugins":{}}"""))
        h.sources.repo("acme/skills").commit("main", SkillSourceFixture.skillsRepo())
        for ((link, reason) in listOf(
            "https://github.com/acme/broken" to "marketplace.json is not valid",
            "https://github.com/acme/noplugins" to "marketplace.json is not valid",
            "https://github.com/acme/skills" to "no Claude marketplace in this repository",
        )) {
            h.reply(call("skill_marketplace", """{"locator":"$link"}"""), text("No list."))
            val id = h.runner.submit(request("list $link"))
            val result = h.events.finished(id).filterIsInstance<TaskEvent.ToolResult>().single().outcome
            assertEquals(false, result.succeeded)
            assertEquals("No list was made: $reason.", result.output)
        }
        assertRejected(SkillArchiveRejection.MARKETPLACE_INVALID) { marketplace(h.sources, "https://github.com/acme/broken") }
        assertRejected(SkillArchiveRejection.MARKETPLACE_NOT_FOUND) { marketplace(h.sources, "https://github.com/acme/skills") }
    }

    // --- No skills, Unsupported, Escaping path, plus the other entry rules

    @Test
    fun pluginsWithoutUsableSkillsAreListedWithTheirReason() = runBlocking {
        val fixture = SkillSourceFixture()
        val sha = fixture.repo("acme/market").commit("main", SkillSourceFixture.marketplaceRepo(SkillSourceFixture.marketplaceJson("""[
            {"name":"cmds","source":"./plugins/cmds"},
            {"name":"npm","source":{"source":"npm","package":"@acme/plugin"}},
            {"name":"url","source":{"source":"url","url":"https://gitlab.com/acme/plugin.git"}},
            {"name":"gitlab","source":{"source":"git-subdir","url":"https://gitlab.com/acme/mono.git","path":"x"}},
            {"name":"up","source":"../outside"},
            {"name":"escape","source":"./plugins/escape","skills":["../x","skills/y","./skills/z"]},
            {"name":"conflict","source":"./plugins/conflict","strict":false,"commands":["./c.md"]},
            {"name":"missing","source":"./plugins/none"}
        ]""")) + mapOf(
            "plugins/cmds/commands/go.md" to Blob("Go.\n"),
            "plugins/escape/skills/z/SKILL.md" to Blob(SkillSourceFixture.document("z")),
            "plugins/conflict/.claude-plugin/plugin.json" to Blob("""{"name":"conflict"}"""),
            "plugins/conflict/skills/k/SKILL.md" to Blob(SkillSourceFixture.document("k")),
        ))
        val plugins = marketplace(fixture, MARKETPLACE_LINK).plugins.associateBy { it.name }
        assertEquals("no skills", plugins.getValue("cmds").reason)
        assertEquals(listOf(SkillPluginPart.COMMANDS), plugins.getValue("cmds").skipped)
        for (name in listOf("npm", "url", "gitlab")) assertEquals(name, "source not supported", plugins.getValue(name).reason)
        assertEquals("the source path leaves the repository", plugins.getValue("up").reason)
        val escape = plugins.getValue("escape")
        assertEquals(listOf("plugins/escape/skills/z"), escape.skills.map { it.folder })
        assertTrue(escape.notes.toString(), escape.notes.any { "\"../x\"" in it && "leaves the plugin folder" in it })
        assertTrue(escape.notes.toString(), escape.notes.any { "\"skills/y\"" in it && "must start with ./" in it })
        assertEquals("conflicting manifests", plugins.getValue("conflict").reason)
        assertTrue(plugins.getValue("conflict").skills.isEmpty())
        assertEquals("the plugin folder is not in the repository", plugins.getValue("missing").reason)
        // None of these makes a plan: their skills are outside every skill set.
        assertRejected(SkillArchiveRejection.SKILL_NOT_FOUND) {
            SkillSources(fixture).resolve(SkillLocator.parse("marketplace:acme/market@$sha/conflict/k")!!)
        }
        assertRejected(SkillArchiveRejection.SKILL_NOT_FOUND) {
            SkillSources(fixture).resolve(SkillLocator.parse("marketplace:acme/market@$sha/npm/x")!!)
        }
    }

    @Test
    fun pluginRootBareNamesGitSubdirSourcesAndPluginJsonSkillsAsStringOrArrayAreRead() = runBlocking {
        val fixture = SkillSourceFixture()
        val mono = fixture.repo("acme/mono").commit("v2", mapOf(
            "tools/plug/.claude-plugin/plugin.json" to Blob("""{"name":"plug","skills":"./extra","outputStyles":"./styles"}"""),
            "tools/plug/extra/one/SKILL.md" to Blob(SkillSourceFixture.document("one")),
            "tools/plug/skills/two/SKILL.md" to Blob(SkillSourceFixture.document("two")),
            "tools/plug/.lsp.json" to Blob("{}"),
        ), default = false)
        fixture.repo("acme/mono").commit("main", mapOf("README.md" to Blob("x")))
        fixture.repo("acme/market").commit("main", SkillSourceFixture.marketplaceRepo(
            """{"name":"m","metadata":{"pluginRoot":"./plugins"},"plugins":[
                {"name":"bare","source":"a"},
                {"name":"listed","source":"./plugins/listed"},
                {"name":"sub","source":{"source":"git-subdir","url":"git@github.com:acme/mono.git","path":"tools/plug","ref":"v2"}},
                {"name":"rooted","source":"./plugins/rooted"},
                {"name":"dupes","source":"./plugins/dupes","skills":["./more"]}
            ]}""",
        ) + mapOf(
            "plugins/listed/.claude-plugin/plugin.json" to Blob("""{"name":"listed","skills":["./a","./b/solo"]}"""),
            "plugins/listed/a/first/SKILL.md" to Blob(SkillSourceFixture.document("first")),
            "plugins/listed/b/solo/SKILL.md" to Blob(SkillSourceFixture.document("solo")),
            "plugins/rooted/SKILL.md" to Blob(SkillSourceFixture.document("rooted")),
            "plugins/dupes/skills/same/SKILL.md" to Blob(SkillSourceFixture.document("same")),
            "plugins/dupes/more/same/SKILL.md" to Blob(SkillSourceFixture.document("same")),
        ))
        val plugins = marketplace(fixture, MARKETPLACE_LINK).plugins.associateBy { it.name }
        assertEquals(listOf("pdf", "csv").sorted(), plugins.getValue("bare").skills.map { it.folder.substringAfterLast('/') })
        assertEquals("./plugins/a", plugins.getValue("bare").source)
        assertEquals(listOf("plugins/listed/a/first", "plugins/listed/b/solo"), plugins.getValue("listed").skills.map { it.folder })
        val sub = plugins.getValue("sub")
        assertEquals("https://github.com/acme/mono/tree/$mono/tools/plug", sub.source)
        assertEquals(listOf("tools/plug/extra/one", "tools/plug/skills/two"), sub.skills.map { it.folder })
        assertEquals(listOf(SkillPluginPart.LSP_SERVERS, SkillPluginPart.OUTPUT_STYLES), sub.skipped)
        assertEquals(listOf("plugins/rooted"), plugins.getValue("rooted").skills.map { it.folder })
        val dupes = plugins.getValue("dupes")
        assertEquals(listOf("plugins/dupes/more/same"), dupes.skills.map { it.folder })
        assertTrue(dupes.notes.toString(), dupes.notes.any { "plugins/dupes/skills/same" in it && "same folder name" in it })

        val resolved = SkillSources(fixture).resolve(SkillLocator.parse(plugins.getValue("sub").skills.first().id)!!)
        assertEquals("https://github.com/acme/mono/tree/$mono/tools/plug/extra/one", resolved.source)
        assertEquals("one", resolved.artifact.id)
    }

    @Test
    fun theDefaultSkillsFolderOffersOnlyItsChildrenLinksAreNotSkillsAndALongFallbackNameStillPlans() = runBlocking {
        val fixture = SkillSourceFixture()
        // 39 + 100 characters: the "<owner>/<repo>" fallback is longer than a plugin origin name may be.
        val owner = "o".repeat(39)
        val repo = "r".repeat(100)
        val sha = fixture.repo("$owner/$repo").commit("main", mapOf(
            ".claude-plugin/marketplace.json" to Blob("""{"plugins":[{"name":"p","source":"./plug"}]}"""),
            "plug/skills/SKILL.md" to Blob(SkillSourceFixture.document("folder")),
            "plug/skills/real/SKILL.md" to Blob(SkillSourceFixture.document("real")),
            "plug/skills/linked/SKILL.md" to Blob("../real/SKILL.md", "120000"),
        ))
        val listing = marketplace(fixture, "https://github.com/$owner/$repo")
        assertEquals("$owner/$repo".take(SkillPluginOrigin.MAX_NAME_CHARS), listing.name)
        assertEquals(listOf("plug/skills/real"), listing.plugins.single().skills.map { it.folder })

        val resolved = SkillSources(fixture).resolve(SkillLocator.parse("marketplace:$owner/$repo@$sha/p/real")!!)
        assertEquals("real", resolved.artifact.id)
        assertEquals(listing.name, resolved.plugin?.marketplace)
    }

    @Test
    fun atMostEightOtherRepositoriesAreReadPerCallAndTheRestCanBeAskedForByName() = runBlocking {
        val fixture = SkillSourceFixture()
        val entries = (1..10).joinToString(",") { """{"name":"p$it","source":{"source":"github","repo":"acme/plugin-$it"}}""" }
        fixture.repo("acme/market").commit("main", SkillSourceFixture.marketplaceRepo(SkillSourceFixture.marketplaceJson("[$entries]")))
        for (index in 1..10) {
            fixture.repo("acme/plugin-$index").commit("main", mapOf("skills/s$index/SKILL.md" to Blob(SkillSourceFixture.document("s$index"))))
        }
        val plugins = marketplace(fixture, MARKETPLACE_LINK).plugins
        assertEquals((1..8).map { "s$it" }, plugins.take(8).map { it.skills.single().folder.substringAfterLast('/') })
        for (plugin in plugins.drop(8)) {
            assertTrue(plugin.skills.isEmpty())
            assertEquals("not read: too many other repositories in one call; call again with plugin=${plugin.name}", plugin.reason)
        }
        assertTrue(fixture.requests.none { "acme/plugin-9" in it || "acme/plugin-10" in it })
        val one = marketplace(fixture, MARKETPLACE_LINK, "p10").plugins.single()
        assertEquals("p10", one.name)
        assertEquals(listOf("skills/s10"), one.skills.map { it.folder })
        assertRejected(SkillArchiveRejection.PLUGIN_NOT_FOUND) { marketplace(fixture, MARKETPLACE_LINK, "nope") }
    }

    @Test
    fun anotherRepositorysFailureIsThatPluginsReasonAndTheListStillStands() = runBlocking {
        val fixture = SkillSourceFixture()
        fixture.repo("acme/market").commit("main", SkillSourceFixture.marketplaceRepo())
        val plugins = marketplace(fixture, MARKETPLACE_LINK).plugins
        assertEquals(listOf("alpha", "beta"), plugins.map { it.name })
        assertEquals(2, plugins[0].skills.size)
        assertEquals(SkillArchiveRejection.REPOSITORY_NOT_FOUND, plugins[1].failure)
    }

    // --- Untyped link

    @Test
    fun aMarketplaceLinkTheModelInventedShowsAnEgressCardWithItsHostAndDeclineSendsNothing() = scenario { h ->
        h.marketplace()
        h.reply(call("skill_marketplace", """{"locator":"$MARKETPLACE_LINK","plugin":"beta"}"""), text("Declined."))
        val id = h.runner.submit(request("find me a docx skill"))
        val card = h.approval()
        assertEquals(RiskAssessment.EGRESS, card.risk)
        assertEquals("skill_marketplace", card.call.description.key)
        assertEquals(
            mapOf("locator" to JsonPrimitive(MARKETPLACE_LINK), "host" to JsonPrimitive("github.com"), "plugin" to JsonPrimitive("beta")),
            card.call.description.args,
        )
        assertTrue(h.runner.resolve(card.id, ApprovalDecision.DENY))
        h.events.finished(id)
        assertTrue(h.sources.requests.isEmpty())
    }

    // --- Later pick

    @Test
    fun aMarketplaceSkillPickedInALaterMessagePlansOnlyAfterAGithubCard() = scenario { h ->
        val (market, _) = h.marketplace()
        h.reply(call("skill_marketplace", """{"locator":"$MARKETPLACE_LINK"}"""), text("alpha: csv, pdf; beta: docx"))
        h.events.finished(h.runner.submit(request("list $MARKETPLACE_LINK")))
        val pick = "marketplace:acme/market@$market/alpha/pdf"
        h.reply(
            call("skill_install_plan", """{"locator":"$pick"}"""),
            { request -> call("skill_install", """{"plan":"${planDigest(request)}"}""")(request) },
            text("Installed."),
        )
        val listed = h.sources.requests.size
        val later = h.runner.submit(request("yang pdf"))
        val download = h.approval { it.call.call.name == "skill_install_plan" }
        assertEquals(RiskAssessment.EGRESS, download.risk)
        assertEquals(mapOf("locator" to JsonPrimitive(pick), "host" to JsonPrimitive("github.com")), download.call.description.args)
        assertEquals(listed, h.sources.requests.size)
        assertTrue(h.runner.resolve(download.id, ApprovalDecision.APPROVE))
        val install = h.approval { it.call.call.name == "skill_install" }
        assertEquals(JsonPrimitive("alpha"), install.call.description.args["skillPlugin"])
        assertEquals(JsonPrimitive("commands"), install.call.description.args["skillSkippedParts"])
        assertTrue(h.runner.resolve(install.id, ApprovalDecision.APPROVE))
        h.events.finished(later)
        assertEquals("pdf", h.catalog.installed.keys.single())
    }

    // --- Forged id

    @Test
    fun aForgedIdNamingAFolderOutsideThePluginsSkillSetIsRejected() = scenario { h ->
        val (market, _) = h.marketplace()
        val forged = "marketplace:acme/market@$market/alpha/secret"
        h.reply(call("skill_install_plan", """{"locator":"$forged"}"""), text("No."))
        val id = h.runner.submit(request("install $forged"))
        // An id is not a link the user typed: its download asks first.
        val card = h.approval()
        assertEquals(RiskAssessment.EGRESS, card.risk)
        assertTrue(h.runner.resolve(card.id, ApprovalDecision.APPROVE))
        val result = h.events.finished(id).filterIsInstance<TaskEvent.ToolResult>().single().outcome
        assertEquals("No plan was made: no folder of the repository holds that skill.", result.output)
        assertNull(h.plans.plan("chat"))
        // The folder exists in the repository; it is outside alpha's skill set.
        assertTrue(h.sources.requests.none { "plugins/c/skills/secret" in it })
        assertRejected(SkillArchiveRejection.PLUGIN_NOT_FOUND) {
            SkillSources(h.sources).resolve(SkillLocator.parse("marketplace:acme/market@$market/gamma/pdf")!!)
        }
    }

    @Test
    fun marketplaceIdsAndLocatorsParseStrictly() {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        assertEquals(
            SkillLocator.MarketplaceSkill("marketplace:acme/market@$sha/alpha/pdf", "acme", "market", sha, "alpha", "pdf"),
            SkillLocator.parse("marketplace:acme/market@$sha/alpha/pdf"),
        )
        for (bad in listOf(
            "marketplace:acme/market@main/alpha/pdf", "marketplace:acme/market@$sha/alpha", "marketplace:acme/market@$sha/al pha/pdf",
            "marketplace:acme/market@$sha/alpha/..", "marketplace:acme/market@$sha/alpha/pdf/x", "marketplace:acme/market/alpha/pdf",
        )) assertNull(bad, SkillLocator.parse(bad))
        assertEquals(SkillLocator.GitHubFolder(MARKETPLACE_LINK, "acme", "market", null), SkillLocator.parseMarketplace(MARKETPLACE_LINK))
        assertNull(SkillLocator.parseMarketplace("https://downloads.example/market.zip"))
        assertNull(SkillLocator.parseMarketplace("acme/market/pdf"))
    }

    private suspend fun marketplace(fixture: SkillSourceFixture, link: String, plugin: String? = null) =
        SkillSources(fixture).marketplace(SkillLocator.parseMarketplace(link)!!, plugin)

    private fun listing(output: String): JsonObject =
        Json.parseToJsonElement(output.lines()[1]) as JsonObject

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.content

    private fun JsonObject.strings(key: String) = (get(key) as? JsonArray)?.map { (it as JsonPrimitive).content }

    private fun JsonObject.plugins() = (get("plugins") as JsonArray).map { it as JsonObject }

    private fun JsonObject.skillIds() = (get("skills") as JsonArray).map { (it as JsonObject).string("id") }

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

        /** The `acme/market` marketplace and plugin beta's own repository; returns both commits. */
        fun marketplace(): Pair<String, String> =
            sources.repo("acme/market").commit("main", SkillSourceFixture.marketplaceRepo()) to
                sources.repo("acme/beta-plugin").commit("main", SkillSourceFixture.betaPluginRepo())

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
        { listOf(LlmChunk.ToolCallDelta(0, name, json), LlmChunk.Done()) }

    private fun text(text: String): (LlmRequest) -> List<LlmChunk> = { listOf(LlmChunk.TextDelta(text), LlmChunk.Done()) }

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
    private class Staged(val artifact: SkillArtifact, val commit: String?, val plugin: SkillPluginOrigin?)

    private val staged = ConcurrentHashMap<String, Staged>()

    override suspend fun stage(
        conversationId: String,
        artifact: SkillArtifact,
        source: String,
        commit: String?,
        plugin: SkillPluginOrigin?,
    ): SkillInstallPlan {
        staged[conversationId] = Staged(artifact.withInstallApproval(source, artifact.localDocumentName), commit, plugin)
        return checkNotNull(plan(conversationId))
    }

    override fun plan(conversationId: String): SkillInstallPlan? = staged[conversationId]?.let { entry ->
        val artifact = entry.artifact
        SkillInstallPlan(
            conversationId, artifact.id, artifact.version, artifact.packageName, checkNotNull(artifact.installSource),
            artifact.localDocumentName, entry.commit, artifact.manifest, entry.plugin,
        )
    }

    override suspend fun installPlan(conversationId: String, digest: String): SkillPlanInstall {
        val artifact = staged[conversationId]?.artifact?.takeIf { it.digest == digest } ?: return SkillPlanInstall.PLAN_CHANGED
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
