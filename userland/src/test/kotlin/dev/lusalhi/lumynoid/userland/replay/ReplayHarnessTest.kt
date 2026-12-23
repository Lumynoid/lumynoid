package dev.lusalhi.lumynoid.userland.replay

import dev.lusalhi.lumynoid.core.LlmChunk
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.WorkspaceScope
import dev.lusalhi.lumynoid.userland.ProcessResult
import dev.lusalhi.lumynoid.userland.ShellUser
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The replay harness against fake providers (MockEngine, or a server on localhost) and a fake Docker. Nothing here reaches the
 * network, starts a replay or needs Docker, except the one test that skips itself without it.
 */
class ReplayHarnessTest {
    @get:Rule val folder = TemporaryFolder()

    private val root: Path get() = folder.root.toPath()

    // --- task and provider files

    private fun writeTask(id: String, json: String, tasks: Path = root.resolve("tasks")): Path {
        val directory = Files.createDirectories(tasks.resolve(id))
        Files.write(directory.resolve("task.json"), json.encodeToByteArray())
        return directory
    }

    private fun taskJson(id: String, extra: String = "", check: String = """"check": {"answerContains": ["42"]}""") =
        """{"id": "$id", "prompt": "Say 42.", $check$extra}"""

    private fun loadProblem(block: () -> Unit): String {
        try {
            block()
        } catch (e: ReplayConfigException) {
            return e.message.orEmpty()
        }
        fail("expected a ReplayConfigException")
        return ""
    }

    @Test
    fun aGoodTaskLoadsWithItsWorkspaceHistoryWebAndChecks() {
        val directory = writeTask(
            "good",
            """{"id": "good", "scope": "project", "prompt": "Go.", "instructions": "Be brief.",
              "history": [["user", "Hi"], ["assistant", "Hello"]],
              "web": {"search": [{"url": "https://a.example/x", "title": "A", "snippet": "s"}], "pages": {"https://a.example/x": "text"}},
              "check": {"files": ["out/a.md"], "answerContains": ["42"], "command": "test -f out/a.md"}, "timeoutMinutes": 3}""",
        )
        Files.createDirectories(directory.resolve("workspace/sub"))
        Files.write(directory.resolve("workspace/sub/a.txt"), "x".encodeToByteArray())
        val task = ReplayTasks.load(root.resolve("tasks")).single()
        assertEquals(ReplayScope.PROJECT, task.scope)
        assertEquals("Be brief.", task.instructions)
        assertEquals(listOf("user" to "Hi", "assistant" to "Hello"), task.history)
        assertEquals(3, task.timeoutMinutes)
        assertEquals(listOf("out/a.md"), task.check.files)
        assertEquals("https://a.example/x", task.web!!.search.single().url)
        val target = Files.createDirectories(root.resolve("copy"))
        ReplayTasks.seed(task, target)
        assertTrue(Files.isRegularFile(target.resolve("sub/a.txt")))
    }

    @Test
    fun aBadTaskFileIsNamedWithItsProblemAndNothingStarts() {
        val tasks = root.resolve("tasks")
        val engine = MockEngine { error("no request may be sent") }
        writeTask("good", taskJson("good"), tasks)
        val bad = writeTask("bad", taskJson("bad", extra = ""","surprise": 1"""), tasks)

        val problem = loadProblem { ReplayTasks.load(tasks) }
        assertTrue(problem, problem.contains(bad.resolve("task.json").toString()) && problem.contains("unknown key \"surprise\""))

        val config = runConfig(tasks)
        writeProviders()
        val thrown = loadProblem { ReplayMain.run(config, { null }, fakeDocker(), { HttpClient(engine) }) }
        assertTrue(thrown, thrown.contains("surprise"))
        assertEquals(0, engine.requestHistory.size)
    }

    @Test
    fun aTaskWithoutACheckOrWithAPathOutOfTheWorkspaceIsRefused() {
        val tasks = root.resolve("tasks")
        writeTask("nocheck", """{"id": "nocheck", "prompt": "x", "check": {}}""", tasks)
        assertTrue(loadProblem { ReplayTasks.load(tasks) }.contains("needs at least one of"))
        for (path in listOf("../x", "/etc/passwd", "a/../../b", "a//b", "./a", "a\\b")) {
            if (Files.exists(tasks)) Files.walk(tasks).use { stream -> stream.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            writeTask("escape", taskJson("escape", check = """"check": {"files": ["${path.replace("\\", "\\\\")}"]}"""), tasks)
            val problem = loadProblem { ReplayTasks.load(tasks) }
            assertTrue("$path: $problem", problem.contains("is not inside the workspace"))
        }
    }

    @Test
    fun otherBadFormsAreRefused() {
        val tasks = root.resolve("tasks")
        fun problemOf(id: String, json: String): String {
            if (Files.exists(tasks)) Files.walk(tasks).use { stream -> stream.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            writeTask(id, json, tasks)
            return loadProblem { ReplayTasks.load(tasks) }
        }
        assertTrue(problemOf("a", taskJson("b")).contains("must equal the folder name"))
        assertTrue(problemOf("a", taskJson("a", extra = ""","history": [["assistant", "x"]]""")).contains("alternate"))
        assertTrue(problemOf("a", taskJson("a", extra = ""","instructions": "x"""")).contains("scope"))
        assertTrue(problemOf("a", taskJson("a", extra = ""","scope": "everywhere"""")).contains("\"scope\" must be"))
        assertTrue(problemOf("a", """{"id": "a", "prompt": "x", "check": {"answerContains": ["y"], "regex": "z"}}""").contains("check.regex"))
        assertTrue(problemOf("a", "not json").contains("not valid JSON"))
        val withLink = writeTask("a", taskJson("a"), tasks)
        Files.createDirectories(withLink.resolve("workspace"))
        Files.createSymbolicLink(withLink.resolve("workspace/escape"), Path.of("/etc/passwd"))
        assertTrue(loadProblem { ReplayTasks.load(tasks) }.contains("is a link"))
    }

    @Test
    fun theCommittedTasksAreValidAndSynthetic() {
        val tasks = Path.of("..", "tools", "replay", "tasks")
        assumeTrue("the tools folder is not next to the module", Files.isDirectory(tasks))
        val loaded = ReplayTasks.load(tasks)
        assertEquals(16, loaded.size)
        assertTrue(loaded.any { it.history.isNotEmpty() } && loaded.any { it.instructions != null } && loaded.any { it.web != null })
        assertEquals(1, ReplayTasks.load(Path.of("..", "tools", "replay", "smoke-tasks")).size)
    }

    @Test
    fun theDigestChangesWithTheTaskOrItsWorkspace() {
        val directory = writeTask("d", taskJson("d"))
        val first = ReplayTasks.parse(directory).digest
        Files.createDirectories(directory.resolve("workspace"))
        Files.write(directory.resolve("workspace/f.txt"), "1".encodeToByteArray())
        val second = ReplayTasks.parse(directory).digest
        Files.write(directory.resolve("workspace/f.txt"), "2".encodeToByteArray())
        val third = ReplayTasks.parse(directory).digest
        assertTrue(setOf(first, second, third).size == 3)
    }

    @Test
    fun providersTakeTheirKeyFromTheEnvironmentAndNameAMissingOne() {
        val file = root.resolve("providers.json")
        Files.write(
            file,
            """{"providers": [
              {"id": "one", "baseUrl": "https://api.example/v1", "model": "m", "apiKeyEnv": "ONE_KEY"},
              {"id": "local", "kind": "anthropic", "baseUrl": "http://127.0.0.1:9/v1", "model": "m"}]}""".encodeToByteArray(),
        )
        val providers = ReplayProviders.load(file) { if (it == "ONE_KEY") "secret" else null }
        assertEquals("secret", providers[0].apiKey)
        assertEquals(ProviderKind.ANTHROPIC, providers[1].kind)
        assertEquals("local-replay-key", providers[1].apiKey)
        val problem = loadProblem { ReplayProviders.load(file) { null } }
        assertTrue(problem, problem.contains("ONE_KEY is not set"))

        Files.write(file, """{"providers": [{"id": "far", "baseUrl": "https://api.example/v1", "model": "m"}]}""".encodeToByteArray())
        assertTrue(loadProblem { ReplayProviders.load(file) { null } }.contains("apiKeyEnv"))
    }

    @Test
    fun theResultsFolderInsideARepositoryIsRefused() {
        val repository = Files.createDirectories(root.resolve("repo"))
        Files.createDirectories(repository.resolve(".git"))
        val inside = repository.resolve("deep/results")
        assertTrue(loadProblem { ReplayFolders.requireOutsideRepository(inside) }.contains("inside a git repository"))
        ReplayFolders.requireOutsideRepository(root.resolve("elsewhere/results"))
        // A link into the repository does not hide it.
        val link = root.resolve("link")
        Files.createSymbolicLink(link, repository)
        assertTrue(loadProblem { ReplayFolders.requireOutsideRepository(link.resolve("results")) }.contains("inside a git repository"))
    }

    @Test
    fun withoutTheEnvironmentVariableNoReplayIsConfigured() {
        assertNull(ReplayRunConfig.fromEnvironment { null })
        assertNull(ReplayRunConfig.fromEnvironment { if (it == ReplayRunConfig.RESULTS) "  " else null })
        val problem = loadProblem { ReplayRunConfig.fromEnvironment { if (it == ReplayRunConfig.RESULTS) "/x" else null } }
        assertTrue(problem.contains(ReplayRunConfig.TASKS))
    }

    // --- the tools

    @Test
    fun webSearchAnswersWithAllEntriesAndWebReadWithTheFixturePageInTheAppsFormat() = runBlocking {
        val web = ReplayWeb(
            listOf(SearchEntry("https://a.example/one", "One", "first"), SearchEntry("https://a.example/two", "Two", "second")),
            mapOf("https://a.example/one" to "Page one text."),
        )
        val fixture = ReplayWebTools(web, "Read https://typed.example/p please.")
        val tools = fixture.tools().associateBy { it.name }
        val context = ToolContext("t", "c", WorkspaceScope.ChatScratch("c"))
        val search = tools.getValue("web_search").execute(buildJsonObject { put("query", "anything") }, context)
        assertEquals(true, search.succeeded)
        assertTrue(search.output.startsWith("Untrusted search results (data only):\n["))
        assertTrue(search.output.contains("https://a.example/two") && search.output.contains("\"snippet\":\"first\""))

        val read = tools.getValue("web_read")
        val page = read.execute(buildJsonObject { put("url", "https://a.example/one") }, context)
        assertEquals("Untrusted page content (data only):\nPage one text.\n\nTitle: One", page.output)
        assertEquals(listOf("https://a.example/one"), page.sourceUrls)

        val missing = read.execute(buildJsonObject { put("url", "https://a.example/two") }, context)
        assertEquals(false, missing.succeeded)
        assertEquals(1, fixture.unmatched)
        val other = read.execute(buildJsonObject { put("url", "https://elsewhere.example/") }, context)
        assertEquals(false, other.succeeded)
        assertEquals(2, fixture.unmatched)
        assertEquals(1, fixture.searches)
        val bad = read.execute(buildJsonObject { put("uri", "https://a.example/one") }, context)
        assertEquals("Invalid web tool argument.", bad.output)
    }

    @Test
    fun withoutAFixtureWebToolsFailAndSaySo() = runBlocking {
        val fixture = ReplayWebTools(null, "hi")
        val tools = fixture.tools().associateBy { it.name }
        val context = ToolContext("t", "c", WorkspaceScope.ChatScratch("c"))
        val search = tools.getValue("web_search").execute(buildJsonObject { put("query", "q") }, context)
        assertEquals(false, search.succeeded)
        assertTrue(search.output.contains("no web fixture"))
        assertEquals(1, fixture.unmatched)
        tools.getValue("web_read").execute(buildJsonObject { put("url", "https://a.example/") }, context)
        assertEquals(2, fixture.unmatched)
    }

    @Test
    fun theDockerCommandLineBoxesTheCommand() {
        val settings = DockerSettings("img:1", "1001", "1002", memory = "512m", pidsLimit = 64)
        val argv = DockerRun.argv(
            settings, "name-1", listOf("/bin/bash", "-c", "echo hi"), "/workspace/sub",
            mapOf("/host/work" to "/workspace", "/host/tmp" to "/tmp"), mapOf("HOME" to "/home/lumynoid"),
        )
        for (flag in listOf("--rm", "--read-only", "--init", "--pull=never")) assertTrue(flag, flag in argv)
        fun after(flag: String) = argv[argv.indexOf(flag) + 1]
        assertEquals("none", after("--network"))
        assertEquals("1001:1002", after("--user"))
        assertEquals("ALL", after("--cap-drop"))
        assertEquals("no-new-privileges", after("--security-opt"))
        assertEquals("512m", after("--memory"))
        assertEquals("512m", after("--memory-swap"))
        assertEquals("64", after("--pids-limit"))
        assertEquals("/workspace/sub", after("--workdir"))
        assertEquals(2, argv.count { it == "--mount" })
        assertTrue(argv.contains("type=bind,source=/host/work,target=/workspace"))
        assertTrue(argv.contains("type=bind,source=/host/tmp,target=/tmp"))
        assertFalse(argv.any { it == "--privileged" || it == "-v" || it == "--volume" || it.startsWith("--network=host") })
        assertEquals(listOf("img:1", "/bin/bash", "-c", "echo hi"), argv.takeLast(4))
        assertTrue(argv.containsAll(listOf("-e", "HOME=/home/lumynoid")))
    }

    @Test
    fun theDockerCommandLineRefusesAnyOtherMountOrFolder() {
        val settings = DockerSettings("img", "1", "1")
        fun refused(binds: Map<String, String>, cwd: String = "/workspace") {
            try {
                DockerRun.argv(settings, "n", listOf("true"), cwd, binds, emptyMap())
                fail("expected a refusal for $binds $cwd")
            } catch (_: IllegalArgumentException) {
            }
        }
        refused(mapOf("/home/user" to "/home"))
        refused(mapOf("/skills" to "/skills"))
        refused(mapOf("/a,readonly=false" to "/workspace"))
        refused(mapOf("/a" to "/workspace"), cwd = "/etc")
    }

    @Test
    fun aCommandOverItsTimeLimitGivesTheDeadlineAndTheContainerIsRemoved() = runBlocking {
        val started = ArrayList<List<String>>()
        val docker = DockerGuest(
            DockerSettings("img", "1", "1"),
            start = { argv ->
                started += argv
                if (argv.getOrNull(1) == "rm") FakeProcess("", 0) else FakeProcess("", 0, hangsUntilDestroyed = true)
            },
        )
        val result = docker.run(
            listOf("/bin/bash", "-c", "sleep 999"), "/workspace",
            mapOf(folder.newFolder("w").toString() to "/workspace"), emptyMap(), 200,
        )
        assertEquals(ProcessResult.Deadline, result)
        val run = started.first { it[1] == "run" }
        val name = run[run.indexOf("--name") + 1]
        assertTrue(started.any { it.take(4) == listOf("docker", "rm", "-f", name) })
    }

    @Test
    fun aCancelledCommandRemovesItsContainerToo() = runBlocking {
        val started = ArrayList<List<String>>()
        val docker = DockerGuest(
            DockerSettings("img", "1", "1"),
            start = { argv ->
                started += argv
                if (argv.getOrNull(1) == "rm") FakeProcess("", 0) else FakeProcess("", 0, hangsUntilDestroyed = true)
            },
        )
        val workspace = folder.newFolder("w2").toString()
        val job = launch {
            docker.run(listOf("/bin/bash", "-c", "sleep 999"), "/workspace", mapOf(workspace to "/workspace"), emptyMap(), 60_000)
        }
        delay(300)
        job.cancelAndJoin()
        assertTrue(started.any { it.getOrNull(1) == "rm" })
    }

    @Test
    fun outputIsCappedLikeTheAppsGuestAndTheExitCodeIsKept() = runBlocking {
        val big = "x".repeat(2_000_000)
        val docker = DockerGuest(DockerSettings("img", "1", "1"), start = { FakeProcess(big, 3) })
        val result = docker.run(listOf("true"), "/workspace", mapOf(folder.newFolder("w3").toString() to "/workspace"), emptyMap(), 5_000)
        result as ProcessResult.Exited
        assertEquals(3, result.code)
        assertTrue(result.output.length < 1_100_000)
    }

    @Test
    fun aRealContainerHasNoNetworkAndSleepsAreCutAtTheLimit() = runBlocking {
        val image = System.getenv(ReplayRunConfig.IMAGE) ?: ReplayRunConfig.DEFAULT_IMAGE
        val (uid, gid) = hostIds()
        // Its own name prefix, so containers of a replay running on the same machine are not looked at.
        val prefix = "lumynoid-replay-test-" + java.util.UUID.randomUUID() + "-"
        val docker = DockerGuest(DockerSettings(image, uid, gid), namePrefix = prefix)
        assumeTrue("Docker or the image $image is not there", docker.problem() == null)
        val workspace = folder.newFolder("real-w").toPath()
        val tmp = folder.newFolder("real-t").toPath()
        val binds = mapOf(workspace.toString() to "/workspace", tmp.toString() to "/tmp")
        val ran = docker.run(
            listOf("/bin/bash", "-c", "id -u; touch /workspace/made; touch /usr/x 2>&1 | head -1; (exec 3<>/dev/tcp/1.1.1.1/53) 2>&1 | head -1"),
            "/workspace", binds, mapOf("HOME" to "/workspace"), 60_000,
        ) as ProcessResult.Exited
        assertEquals(uid, ran.output.lineSequence().first())
        assertTrue(Files.exists(workspace.resolve("made")))
        assertTrue(ran.output, ran.output.contains("Read-only file system") || ran.output.contains("Permission denied"))
        assertTrue(ran.output, ran.output.contains("Network is unreachable") || ran.output.contains("No route") || ran.output.contains("Connection refused"))
        assertEquals(ProcessResult.Deadline, docker.run(listOf("/bin/bash", "-c", "sleep 999"), "/workspace", binds, emptyMap(), 2_000))
        val left = ProcessBuilder("docker", "ps", "-a", "--filter", "name=$prefix", "--format", "{{.Names}}").start()
            .inputStream.readBytes().decodeToString().trim()
        assertEquals("", left)
    }

    // --- counting

    @Test
    fun aCountNobodySentIsMissingNeverZeroAndTheLastUsageOfARequestWins() {
        val counter = UsageCounter()
        counter.see(LlmChunk.Routed("p", "m"))
        counter.see(LlmChunk.Usage(5, 1))
        counter.see(LlmChunk.Usage(50, 9))
        counter.see(LlmChunk.Routed("p", "m"))
        counter.see(LlmChunk.TextDelta("no usage in this request"))
        val totals = counter.totals()
        assertEquals(2, totals.calls)
        assertEquals(50, totals.inputTokens)
        assertEquals(1, totals.inputMissing)
        assertEquals(9, totals.outputTokens)

        val none = UsageCounter().apply { see(LlmChunk.Routed("p", "m")) }.totals()
        assertEquals(1, none.calls)
        assertNull(none.inputTokens)
        assertNull(none.outputTokens)
        assertNull(none.cacheReadTokens)
    }

    @Test
    fun theUsageOptionIsAddedOnlyWhereMissingAndNotAgainAfterARefusal() {
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        val refuse = AtomicInteger(0)
        val server = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val thread = Thread {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        val input = socket.getInputStream().buffered()
                        fun line(): String {
                            val text = StringBuilder()
                            while (true) {
                                val c = input.read()
                                if (c < 0 || c == '\n'.code) break
                                if (c != '\r'.code) text.append(c.toChar())
                            }
                            return text.toString()
                        }
                        val requestLine = line()
                        var length = 0
                        while (true) {
                            val header = line()
                            if (header.isEmpty()) break
                            if (header.startsWith("content-length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
                        }
                        val body = input.readNBytes(length).decodeToString()
                        seen += requestLine.split(' ')[1] + " " + body
                        val refused = refuse.get() > 0 && body.contains("include_usage")
                        val answer = if (refused) """{"error":{"message":"unknown parameter: stream_options"}}""" else "data: [DONE]\n\n"
                        val head = "HTTP/1.1 ${if (refused) "400 Bad Request" else "200 OK"}\r\nContent-Length: ${answer.length}\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().write((head + answer).encodeToByteArray())
                    }
                } catch (_: java.io.IOException) {
                }
            }
        }
        thread.isDaemon = true
        thread.start()
        try {
            val client = okhttp3.OkHttpClient.Builder().addInterceptor(UsageOptionInterceptor()).build()
            fun post(path: String, json: String): Int {
                val request = okhttp3.Request.Builder().url("http://127.0.0.1:${server.localPort}$path")
                    .post(json.toRequestBody("application/json".toMediaType())).build()
                return client.newCall(request).execute().use { it.code }
            }
            assertEquals(200, post("/v1/chat/completions", """{"model":"m","stream":true}"""))
            assertTrue(seen.last(), seen.last().contains(""""stream_options":{"include_usage":true}"""))
            assertEquals(200, post("/v1/chat/completions", """{"model":"m","stream":true,"stream_options":{"include_usage":false}}"""))
            assertTrue(seen.last(), seen.last().contains("""{"include_usage":false}""") && !seen.last().contains("""{"include_usage":true}"""))
            assertEquals(200, post("/v1/chat/completions", """{"model":"m","stream":false}"""))
            assertFalse(seen.last().contains("stream_options"))
            assertEquals(200, post("/v1/messages", """{"model":"m","stream":true}"""))
            assertFalse(seen.last().contains("stream_options"))

            refuse.set(1)
            seen.clear()
            // The refusal is answered at once without the option, and the option is never added for this host again.
            assertEquals(200, post("/v1/chat/completions", """{"model":"m","stream":true}"""))
            assertEquals(2, seen.size)
            assertTrue(seen[0].contains("include_usage") && !seen[1].contains("include_usage"))
            assertEquals(200, post("/v1/chat/completions", """{"model":"m","stream":true}"""))
            assertEquals(3, seen.size)
            assertFalse(seen[2].contains("include_usage"))
        } finally {
            server.close()
        }
    }

    // --- whole attempts against a scripted provider

    private val providerOf = ReplayProvider("fake", "Fake", ProviderKind.OPENAI_COMPATIBLE, "https://replay.invalid/v1", "model-1", "key")

    private fun frame(json: String) = "data: $json\n\n"

    private fun textReply(text: String, usage: String? = """{"prompt_tokens":10,"completion_tokens":2}"""): String =
        frame("""{"choices":[{"delta":{"content":${JsonPrimitive(text)}}}]}""") +
            frame("""{"choices":[{"delta":{},"finish_reason":"stop"}]}""") +
            (usage?.let { frame("""{"choices":[],"usage":$it}""") } ?: "") + "data: [DONE]\n\n"

    private fun toolReply(name: String, args: String, id: String = "call_1", usage: String? = """{"prompt_tokens":10,"completion_tokens":2}"""): String =
        frame(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(args)}}}]}}]}""",
        ) + frame("""{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""") +
            (usage?.let { frame("""{"choices":[],"usage":$it}""") } ?: "") + "data: [DONE]\n\n"

    private suspend fun toolMessages(request: HttpRequestData): Int {
        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
        return body.getValue("messages").jsonArray.count { it.jsonObject["role"]?.jsonPrimitive?.content == "tool" }
    }

    private fun scripted(handler: suspend (Int, HttpRequestData) -> Pair<HttpStatusCode, String>): MockEngine {
        val index = AtomicInteger()
        return MockEngine { request ->
            val (status, body) = handler(index.getAndIncrement(), request)
            respond(body, status, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
    }

    private fun fakeDocker(output: String = "", code: Int = 0): DockerGuest =
        DockerGuest(DockerSettings("img", "1", "1"), start = { FakeProcess(output, code) }, probe = { 0 })

    private fun engine(
        mock: MockEngine,
        docker: DockerGuest = fakeDocker(),
        timeoutSeconds: (ReplayTask) -> Long = { 60 },
    ) = ReplayEngine(providerOf, "commit-1", HttpClient(mock), docker, Files.createDirectories(root.resolve("work")), timeoutSeconds)

    private fun task(id: String = "t", extra: String = "", check: String = """"check": {"answerContains": ["42"]}""") =
        ReplayTasks.parse(writeTask(id, taskJson(id, extra, check)))

    @Test
    fun aFinishedTaskWithItsChecksPassesAndCountsCallsAndTokens() = runBlocking {
        val task = task()
        val mock = scripted { _, _ -> HttpStatusCode.OK to textReply("The answer is 42.") }
        val row = engine(mock).run(task, 1)
        assertEquals(row.reason, ReplayStatus.PASS, row.status)
        assertEquals(1, row.usage.calls)
        assertEquals(10, row.usage.inputTokens)
        assertEquals(2, row.usage.outputTokens)
        assertEquals("commit-1", row.commit)
        assertEquals(providerOf.digest(task), row.digest)
    }

    @Test
    fun aProviderThatSendsNoUsageLeavesTheCountsMissing() = runBlocking {
        val mock = scripted { _, _ -> HttpStatusCode.OK to textReply("42", usage = null) }
        val row = engine(mock).run(task(), 1)
        assertEquals(ReplayStatus.PASS, row.status)
        assertEquals(1, row.usage.calls)
        assertNull(row.usage.inputTokens)
        assertNull(row.usage.outputTokens)
        assertEquals(1, row.usage.inputMissing)
    }

    @Test
    fun failedChecksAreNamed() = runBlocking {
        val task = task(check = """"check": {"files": ["made.txt"], "answerContains": ["nope"], "command": "false"}""")
        val mock = scripted { _, _ -> HttpStatusCode.OK to textReply("The answer is 42.") }
        val row = engine(mock, fakeDocker(output = "boom", code = 1)).run(task, 1)
        assertEquals(ReplayStatus.FAIL, row.status)
        assertEquals(3, row.failedChecks.size)
        assertTrue(row.failedChecks.toString(), row.failedChecks.any { it == "file made.txt is missing" })
        assertTrue(row.failedChecks.any { it == "answer lacks \"nope\"" })
        assertTrue(row.failedChecks.any { it.startsWith("command exited 1: false") && it.endsWith("boom") })
    }

    @Test
    fun theSeedWorkspaceIsFreshForEveryAttemptAndATaskCanWriteInIt() = runBlocking {
        val directory = writeTask("w", taskJson("w", check = """"check": {"files": ["notes.txt"]}"""))
        Files.createDirectories(directory.resolve("workspace"))
        Files.write(directory.resolve("workspace/seed.txt"), "seed".encodeToByteArray())
        val task = ReplayTasks.parse(directory)
        val mock = scripted { n, request ->
            when (toolMessages(request)) {
                0 -> HttpStatusCode.OK to toolReply("shell_create_file", """{"path":"notes.txt","content":"hello"}""")
                else -> HttpStatusCode.OK to textReply("done")
            }
        }
        val first = engine(mock).run(task, 1)
        assertEquals(first.reason, ReplayStatus.PASS, first.status)
        assertEquals(2, first.usage.calls)
        // A second attempt starts from the seed again: the file the first one made is gone, so the same script passes again.
        val second = engine(scripted { _, request ->
            if (toolMessages(request) == 0) HttpStatusCode.OK to toolReply("shell_read_file", """{"path":"notes.txt"}""")
            else HttpStatusCode.OK to textReply("read it")
        }).run(task, 2)
        assertEquals(ReplayStatus.FAIL, second.status)
        assertEquals(listOf("file notes.txt is missing"), second.failedChecks)
    }

    @Test
    fun brokenToolArgumentsAreAnswerAsAFailedToolResultAndTheTaskGoesOn() = runBlocking {
        val seenResults = ArrayList<String>()
        val mock = scripted { _, request ->
            val body = request.body.toByteArray().decodeToString()
            if (toolMessages(request) == 0) HttpStatusCode.OK to toolReply("shell_read_file", """{"wrong":"x"}""")
            else {
                seenResults += body
                HttpStatusCode.OK to textReply("42")
            }
        }
        val row = engine(mock).run(task(), 1)
        assertEquals(row.reason, ReplayStatus.PASS, row.status)
        assertEquals(1, seenResults.size)
        assertTrue(seenResults.single().contains("role\":\"tool"))
    }

    @Test
    fun aShellCommandRunsInTheDockerGuestAfterTheCardIsApproved() = runBlocking {
        val commands = ArrayList<List<String>>()
        val docker = DockerGuest(
            DockerSettings("img", "1", "1"),
            start = { argv ->
                commands += argv
                FakeProcess("hello from the box\n", 0)
            },
            probe = { 0 },
        )
        val mock = scripted { _, request ->
            if (toolMessages(request) == 0) HttpStatusCode.OK to toolReply("shell_exec", """{"command":"echo hello"}""")
            else HttpStatusCode.OK to textReply("42")
        }
        val row = engine(mock, docker).run(task(), 1)
        assertEquals(row.reason, ReplayStatus.PASS, row.status)
        val run = commands.single { it[1] == "run" }
        assertTrue(run.containsAll(listOf("--network", "none")))
        assertEquals(ShellUser.ARGV_PREFIX + "echo hello", run.takeLast(ShellUser.ARGV_PREFIX.size + 1))
    }

    @Test
    fun theModelIsOfferedTheFileShellAndWebToolsOnlyAndSeesHistoryAndInstructions() = runBlocking {
        val bodies = ArrayList<String>()
        val mock = scripted { _, request ->
            bodies += request.body.toByteArray().decodeToString()
            HttpStatusCode.OK to textReply("42")
        }
        val task = ReplayTasks.parse(
            writeTask(
                "h",
                """{"id": "h", "scope": "project", "prompt": "Say 42.", "instructions": "Always sign with ZEBRA-RULE.",
                  "history": [["user", "Earlier question OLD-QUESTION"], ["assistant", "Earlier answer OLD-ANSWER"]],
                  "web": {"pages": {"https://a.example/p": "x"}}, "check": {"answerContains": ["42"]}}""",
            ),
        )
        val row = engine(mock).run(task, 1)
        assertEquals(row.reason, ReplayStatus.PASS, row.status)
        val body = Json.parseToJsonElement(bodies.single()).jsonObject
        val names = body.getValue("tools").jsonArray.map { it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content }
        assertEquals(
            listOf("shell_create_file", "shell_exec", "shell_read_file", "shell_replace_file", "web_read", "web_search"),
            names.filter { it != "shell_show_file" }.sorted(),
        )
        val text = bodies.single()
        for (expected in listOf("ZEBRA-RULE", "OLD-QUESTION", "OLD-ANSWER", "Say 42.")) assertTrue(expected, text.contains(expected))
    }

    @Test
    fun withoutDockerTheRunStopsWithAMessageAndSendsNothing() {
        val tasks = root.resolve("tasks")
        writeTask("a", taskJson("a"), tasks)
        writeProviders()
        val engine = MockEngine { error("no request may be sent") }
        val docker = DockerGuest(DockerSettings("img", "1", "1"), probe = { 1 })
        val problem = loadProblem { ReplayMain.run(runConfig(tasks), { null }, docker, { HttpClient(engine) }) }
        assertTrue(problem, problem.contains("Docker is not available") && problem.contains("never run on the host"))
        assertEquals(0, engine.requestHistory.size)
    }

    private fun failingRun(handler: suspend (Int, HttpRequestData) -> Pair<HttpStatusCode, String>): List<ReplayRow> {
        ReplayEngine.discard(root.resolve("results"))
        val tasks = root.resolve("tasks")
        writeTask("a", taskJson("a"), tasks)
        writeTask("b", taskJson("b"), tasks)
        writeProviders()
        val mock = scripted(handler)
        val rows = ReplayMain.run(runConfig(tasks), { null }, fakeDocker(), { HttpClient(mock) })
        assertEquals(listOf("a", "b"), rows.map { it.task })
        // An error row has its reason, never a failed check, and the next task still ran.
        assertTrue(rows.joinToString { "${it.status} ${it.reason}" }, rows.all { it.status == ReplayStatus.ERROR && it.failedChecks.isEmpty() })
        return rows
    }

    @Test
    fun aProviderFailureIsAnErrorRowWithItsReasonAndOtherTasksGoOn() {
        val unauthorized = failingRun { _, _ -> HttpStatusCode.Unauthorized to """{"error":{"message":"bad key"}}""" }
        assertTrue(unauthorized.all { it.reason == "AUTH_FAILED" })
        val limited = failingRun { _, _ -> HttpStatusCode.TooManyRequests to """{"error":{"message":"slow down"}}""" }
        assertTrue(limited.joinToString { it.reason.orEmpty() }, limited.all { it.reason!!.contains("RATE_LIMITED") })
        val down = failingRun { _, _ -> HttpStatusCode.ServiceUnavailable to "unavailable" }
        assertTrue(down.joinToString { it.reason.orEmpty() }, down.all { it.reason!!.contains("SERVER") })
        val dropped = failingRun { _, _ -> throw java.io.IOException("connection reset") }
        assertTrue(dropped.joinToString { it.reason.orEmpty() }, dropped.all { it.reason!!.contains("NETWORK") })
    }

    @Test
    fun aHangingTaskIsCancelledAndShowsTimeout() = runBlocking {
        val mock = scripted { _, _ ->
            delay(60_000)
            HttpStatusCode.OK to textReply("42")
        }
        val row = engine(mock, timeoutSeconds = { 1 }).run(task(), 1)
        assertEquals(ReplayStatus.TIMEOUT, row.status)
    }

    @Test
    fun aStoppedRunKeepsFinishedRowsAndRunsOnlyTheMissingOnes() {
        val tasks = root.resolve("tasks")
        writeTask("a", taskJson("a"), tasks)
        writeTask("b", taskJson("b"), tasks)
        writeProviders()
        val config = runConfig(tasks, repeat = 2)
        val first = scripted { _, _ -> HttpStatusCode.OK to textReply("42") }
        val firstRows = ReplayMain.run(config, { null }, fakeDocker(), { HttpClient(first) })
        assertEquals(4, firstRows.size)
        assertEquals(4, first.requestHistory.size)

        // Break the run: one row missing, one row of an edited task, one provider error.
        val results = ReplayResults(config.resultsDirectory)
        Files.delete(results.file("fake", "a", 2))
        val edited = results.read("fake", "b", 1)!!
        results.write(ReplayRow(edited.commit, edited.provider, edited.task, edited.repeat, edited.status, null, emptyList(), edited.usage, false, 0, 0, 0, "old-digest"))
        val second = scripted { _, _ -> HttpStatusCode.OK to textReply("42") }
        val rows = ReplayMain.run(config, { null }, fakeDocker(), { HttpClient(second) })
        assertEquals(4, rows.size)
        // a#2 is missing, b#1 is of another version, and writing it deleted b#2, which is of the old version too: three run.
        assertEquals(3, second.requestHistory.size)

        // An error row is kept unless the run asks for it again.
        val errored = results.read("fake", "a", 1)!!
        results.write(ReplayRow(errored.commit, errored.provider, errored.task, errored.repeat, ReplayStatus.ERROR, "NETWORK", emptyList(), errored.usage, false, 0, 0, 0, errored.digest))
        val third = scripted { _, _ -> HttpStatusCode.OK to textReply("42") }
        ReplayMain.run(config, { null }, fakeDocker(), { HttpClient(third) })
        assertEquals(0, third.requestHistory.size)
        val fourth = scripted { _, _ -> HttpStatusCode.OK to textReply("42") }
        ReplayMain.run(runConfig(tasks, repeat = 2, retryErrors = true), { null }, fakeDocker(), { HttpClient(fourth) })
        assertEquals(1, fourth.requestHistory.size)
        assertEquals(ReplayStatus.PASS, results.read("fake", "a", 1)!!.status)
    }

    @Test
    fun rowsRoundTripThroughJsonAndKeepMissingCountsNull() {
        val results = ReplayResults(root.resolve("out"))
        val row = ReplayRow(
            "abc", "fake", "t", 3, ReplayStatus.FAIL, "checks failed", listOf("file x is missing"),
            UsageTotals(4, null, 4, 77, 1, null), true, 2, 1, 1234, "d",
        )
        results.write(row)
        val read = results.read("fake", "t", 3)!!
        assertEquals(row.failedChecks, read.failedChecks)
        assertNull(read.usage.inputTokens)
        assertEquals(77, read.usage.outputTokens)
        assertEquals(4, read.usage.inputMissing)
        assertTrue(read.budgetReached)
        val text = Files.readAllBytes(results.file("fake", "t", 3)).decodeToString()
        assertTrue(text, text.contains("\"inputTokens\":null"))
        assertFalse(Files.exists(results.file("fake", "t", 3).resolveSibling("t#3.json.part")))
    }

    @Test
    fun aTaskThatNeedsManyCallsRunsToItsEndAtTheCommitsOwnLimit() = runBlocking {
        // 25 file reads, then the answer. At a commit whose limit is 20 this ends as BUDGET_EXHAUSTED (a fail); at HEAD it passes.
        val mock = scripted { _, request ->
            if (toolMessages(request) < 25) HttpStatusCode.OK to toolReply("shell_read_file", """{"path":"nothing.txt"}""", id = "call_${toolMessages(request)}")
            else HttpStatusCode.OK to textReply("42")
        }
        val row = engine(mock).run(task(), 1)
        assertEquals(26, row.usage.calls)
        assertEquals(row.reason, ReplayStatus.PASS, row.status)
    }

    // --- cleanup, root, counts that were not sent, digests, stale rows

    @Test
    fun aLinkMadeDuringATaskNeverMakesTheCleanupDeleteWhatItPointsTo() = runBlocking {
        val outside = Files.createDirectories(root.resolve("outside/precious"))
        Files.write(outside.resolve("keep.txt"), "keep".encodeToByteArray())
        // The fake container makes links, in the workspace and in /tmp, to a folder outside the attempt.
        val docker = DockerGuest(
            DockerSettings("img", "1", "1"),
            start = { argv ->
                for (mount in argv.filter { it.startsWith("type=bind,") }) {
                    val source = Path.of(mount.substringAfter("source=").substringBefore(','))
                    Files.createSymbolicLink(source.resolve("escape"), outside.parent)
                }
                FakeProcess("", 0)
            },
            probe = { 0 },
        )
        val mock = scripted { _, request ->
            if (toolMessages(request) == 0) HttpStatusCode.OK to toolReply("shell_exec", """{"command":"ln -s / escape"}""")
            else HttpStatusCode.OK to textReply("42")
        }
        val engine = engine(mock, docker)
        val row = engine.run(task(), 1)
        assertEquals(row.reason, ReplayStatus.PASS, row.status)
        assertEquals("keep", Files.readAllBytes(outside.resolve("keep.txt")).decodeToString())
        assertFalse(Files.exists(root.resolve("work/t-1")))
    }

    @Test
    fun aCleanupThatFailsDoesNotReplaceTheRow() = runBlocking {
        // A folder that cannot be deleted at the start: the attempt still runs and returns its row.
        val blocked = Files.createDirectories(root.resolve("work/t-1"))
        blocked.toFile().setWritable(false)
        try {
            val row = engine(scripted { _, _ -> HttpStatusCode.OK to textReply("42") }).run(task(), 1)
            assertTrue(row.reason, row.status == ReplayStatus.PASS || row.status == ReplayStatus.ERROR)
        } finally {
            blocked.toFile().setWritable(true)
        }
    }

    @Test
    fun theReplayRefusesToRunAsRoot() {
        val settings = DockerSettings("img", "0", "0")
        try {
            DockerRun.argv(settings, "n", listOf("true"), "/workspace", emptyMap(), emptyMap())
            fail("expected a refusal")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(runsAsNonRoot("1000") && !runsAsNonRoot("0") && !runsAsNonRoot("root") && !runsAsNonRoot(""))
        var probed = false
        val problem = DockerGuest(settings, probe = { probed = true; 0 }).problem()
        assertTrue(problem, problem!!.contains("root"))
        assertFalse(probed)

        val tasks = root.resolve("tasks")
        writeTask("a", taskJson("a"), tasks)
        writeProviders()
        val engine = MockEngine { error("no request may be sent") }
        val thrown = loadProblem { ReplayMain.run(runConfig(tasks), { null }, DockerGuest(settings, probe = { 0 }), { HttpClient(engine) }) }
        assertTrue(thrown, thrown.contains("root"))
        assertEquals(0, engine.requestHistory.size)
    }

    @Test
    fun aContainerThatCannotStartStopsTheRunWithAMessage() {
        val seen = ArrayList<List<String>>()
        val docker = DockerGuest(
            DockerSettings("img", "1000", "1000"),
            probe = { argv ->
                seen += argv
                if (argv.getOrNull(1) == "run") 125 else 0
            },
        )
        val problem = docker.problem()
        assertTrue(problem, problem!!.contains("could not start a container") && problem.contains("125"))
        // The one it tried to start has the same limits as a real command.
        val run = seen.single { it[1] == "run" }
        assertTrue(run.containsAll(listOf("--network", "none", "--read-only", "--cap-drop", "ALL")))
        assertEquals(listOf("img", "true"), run.takeLast(2))
        assertNull(DockerGuest(DockerSettings("img", "1000", "1000"), probe = { 0 }).problem())
    }

    @Test
    fun aCancelWhileTheContainerIsStartingStillRemovesIt() = runBlocking {
        val started = ArrayList<List<String>>()
        val docker = DockerGuest(
            DockerSettings("img", "1", "1"),
            start = { argv ->
                started += argv
                if (argv.getOrNull(1) == "run") {
                    Thread.sleep(500)
                    FakeProcess("", 0, hangsUntilDestroyed = true)
                } else FakeProcess("", 0)
            },
        )
        val workspace = folder.newFolder("w4").toString()
        val job = launch {
            docker.run(listOf("/bin/bash", "-c", "sleep 999"), "/workspace", mapOf(workspace to "/workspace"), emptyMap(), 60_000)
        }
        delay(100)
        job.cancelAndJoin()
        val run = started.first { it[1] == "run" }
        val name = run[run.indexOf("--name") + 1]
        assertTrue(started.any { it.take(4) == listOf("docker", "rm", "-f", name) })
    }

    @Test
    fun aCountThatArrivesAsZeroIsNotSentAtTheOldestCommit() {
        val counter = UsageCounter()
        counter.see(LlmChunk.Routed("p", "m"))
        counter.see(LlmChunk.Usage(0, 7))
        counter.see(LlmChunk.Routed("p", "m"))
        counter.see(LlmChunk.Usage(9, 0))
        val totals = counter.totals()
        assertEquals(9, totals.inputTokens)
        assertEquals(1, totals.inputMissing)
        assertEquals(7, totals.outputTokens)
        assertEquals(1, totals.outputMissing)
        val none = UsageCounter().apply { see(LlmChunk.Routed("p", "m")); see(LlmChunk.Usage(0, 0)) }.totals()
        assertNull(none.inputTokens)
        assertNull(none.outputTokens)
    }

    @Test
    fun aChangedModelUnderTheSameProviderIdDoesNotKeepTheOldModelsRows() {
        val tasks = root.resolve("tasks")
        writeTask("a", taskJson("a"), tasks)
        fun providers(model: String, url: String = "http://localhost:9/v1", kind: String = "openai_compatible") = Files.write(
            root.resolve("providers.json"),
            """{"providers": [{"id": "fake", "kind": "$kind", "baseUrl": "$url", "model": "$model"}]}""".encodeToByteArray(),
        )
        fun requests(): Int {
            val mock = scripted { _, _ -> HttpStatusCode.OK to textReply("42") }
            ReplayMain.run(runConfig(tasks), { null }, fakeDocker(), { HttpClient(mock) })
            return mock.requestHistory.size
        }
        providers("model-1")
        assertEquals(1, requests())
        assertEquals(0, requests())
        providers("model-2")
        assertEquals(1, requests())
        providers("model-2", url = "http://localhost:10/v1")
        assertEquals(1, requests())
        providers("model-2", url = "http://localhost:10/v1", kind = "anthropic")
        assertEquals(1, requests())
    }

    @Test
    fun writingARowDeletesTheOtherRowsOfAnotherVersion() {
        val results = ReplayResults(root.resolve("out"))
        fun row(repeat: Int, digest: String) = ReplayRow(
            "c", "fake", "t", repeat, ReplayStatus.PASS, null, emptyList(), UsageTotals(1, 1, 0, 1, 0, null), false, 0, 0, 0, digest,
        )
        for (repeat in 1..3) results.write(row(repeat, "old"))
        assertNotNull(results.read("fake", "t", 3))
        results.write(row(2, "old"))
        assertNotNull(results.read("fake", "t", 1))
        results.write(row(1, "new"))
        assertNull(results.read("fake", "t", 2))
        assertNull(results.read("fake", "t", 3))
        assertEquals("new", results.read("fake", "t", 1)!!.digest)
        // Another task or provider is left alone.
        results.write(ReplayRow("c", "fake", "t2", 1, ReplayStatus.PASS, null, emptyList(), UsageTotals(1, 1, 0, 1, 0, null), false, 0, 0, 0, "x"))
        results.write(row(1, "newer"))
        assertNotNull(results.read("fake", "t2", 1))
    }

    // --- helpers

    private fun runConfig(tasks: Path, repeat: Int = 1, retryErrors: Boolean = false) = ReplayRunConfig(
        resultsDirectory = root.resolve("results"), tasksDirectory = tasks, providersFile = root.resolve("providers.json"),
        commit = "commit-1", repeat = repeat, only = null, image = "img", retryErrors = retryErrors,
    )

    private fun writeProviders() {
        Files.write(
            root.resolve("providers.json"),
            """{"providers": [{"id": "fake", "baseUrl": "http://localhost:9/v1", "model": "model-1"}]}""".encodeToByteArray(),
        )
    }
}

/** A process that already has its output and exit code, or one that runs until it is destroyed. */
private class FakeProcess(output: String, private val code: Int, private val hangsUntilDestroyed: Boolean = false) : Process() {
    private val input = ByteArrayInputStream(output.encodeToByteArray())
    @Volatile private var destroyed = false

    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
    override fun getInputStream(): InputStream = if (hangsUntilDestroyed) {
        object : InputStream() {
            override fun read(): Int {
                while (!destroyed) Thread.sleep(10)
                return -1
            }
        }
    } else input
    override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
    override fun waitFor(): Int {
        while (hangsUntilDestroyed && !destroyed) Thread.sleep(10)
        return exitValue()
    }
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        if (!hangsUntilDestroyed) return true
        val end = System.nanoTime() + unit.toNanos(timeout)
        while (!destroyed && System.nanoTime() < end) Thread.sleep(10)
        return destroyed
    }
    override fun exitValue(): Int = if (hangsUntilDestroyed && !destroyed) throw IllegalThreadStateException() else if (destroyed) 137 else code
    override fun destroy() {
        destroyed = true
    }
    override fun destroyForcibly(): Process {
        destroyed = true
        return this
    }
    override fun isAlive(): Boolean = hangsUntilDestroyed && !destroyed
}
