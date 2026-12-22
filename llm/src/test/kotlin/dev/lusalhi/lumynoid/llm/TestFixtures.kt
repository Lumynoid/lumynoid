package dev.lusalhi.lumynoid.llm

import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.ApprovalDecision
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ConversationWorkspace
import dev.lusalhi.lumynoid.core.EventRepository
import dev.lusalhi.lumynoid.core.IdGenerator
import dev.lusalhi.lumynoid.core.LlmMessage
import dev.lusalhi.lumynoid.core.LlmPort
import dev.lusalhi.lumynoid.core.LlmRequest
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.ModelRef
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.ProviderConfigStore
import dev.lusalhi.lumynoid.core.ProviderDraft
import dev.lusalhi.lumynoid.core.ProviderKind
import dev.lusalhi.lumynoid.core.RiskAssessment
import dev.lusalhi.lumynoid.core.Role
import dev.lusalhi.lumynoid.core.SecretPort
import dev.lusalhi.lumynoid.core.SecretRef
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskKind
import dev.lusalhi.lumynoid.core.TaskRequest
import dev.lusalhi.lumynoid.core.TaskRunner
import dev.lusalhi.lumynoid.core.Tool
import dev.lusalhi.lumynoid.core.ToolContext
import dev.lusalhi.lumynoid.core.ToolOutcome
import dev.lusalhi.lumynoid.core.ToolProvider
import dev.lusalhi.lumynoid.core.ToolRegistry
import dev.lusalhi.lumynoid.core.UiText
import dev.lusalhi.lumynoid.core.UnfinishedTask
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val SECRET = "sk-test-SECRET-123"

internal const val TEST_URL = "https://example.test/api/v1/"
internal const val TEST_MODEL = "some/model"
internal val request = LlmRequest(listOf(LlmMessage(Role.USER, "hi")))

internal class MemoryStore : ProviderConfigStore, SecretPort {
    val configs = linkedMapOf<String, ProviderConfig>()
    val modelRows = mutableListOf<ModelProfile>()
    private val rejectedTools = mutableSetOf<Pair<String, String>>()
    private val rejectedImages = mutableSetOf<Pair<String, String>>()
    var activeModel: ActiveModel? = null
    val secrets = mutableMapOf<String, String>()
    override suspend fun providers() = configs.values.toList()
    override suspend fun provider(id: String) = configs[id]
    override suspend fun save(config: ProviderConfig) { configs[config.id] = config }
    override suspend fun models(providerId: String) = modelRows.filter { it.providerId == providerId }
    override suspend fun model(providerId: String, modelId: String) =
        modelRows.firstOrNull { it.providerId == providerId && it.modelId == modelId }

    override suspend fun saveModel(model: ModelProfile) {
        val previous = model(model.providerId, model.modelId)
        if (previous != null) modelRows.remove(previous)
        modelRows += model.mergeMetadata(previous)
    }

    override suspend fun updateModelMetadata(model: ModelProfile) {
        val index = modelRows.indexOfFirst { it.providerId == model.providerId && it.modelId == model.modelId }
        if (index >= 0) modelRows[index] = model.mergeMetadata(modelRows[index])
    }

    override suspend fun rejectTools(providerId: String, modelId: String) {
        if (model(providerId, modelId) == null) return
        rejectedTools += providerId to modelId
        updateModelMetadata(ModelProfile(providerId, modelId, supportsTools = false))
    }

    override suspend fun rejectImages(providerId: String, modelId: String) {
        if (model(providerId, modelId) == null) return
        rejectedImages += providerId to modelId
        updateModelMetadata(ModelProfile(providerId, modelId, supportsImages = false))
    }

    override suspend fun clearModelMetadata(providerId: String) {
        rejectedTools.removeAll { it.first == providerId }
        rejectedImages.removeAll { it.first == providerId }
        modelRows.replaceAll {
            if (it.providerId == providerId) ModelProfile(it.providerId, it.modelId, manualContextLimit = it.manualContextLimit) else it
        }
    }

    override suspend fun learnContextLimit(providerId: String, modelId: String, limit: Int) {
        val index = modelRows.indexOfFirst { it.providerId == providerId && it.modelId == modelId }
        if (index < 0 || modelRows[index].manualContextLimit != null) return
        val learned = modelRows[index].learnedContextLimit
        modelRows[index] = modelRows[index].copy(learnedContextLimit = if (learned == null || learned > limit) limit else learned)
    }

    override suspend fun setManualContextLimit(providerId: String, modelId: String, limit: Int?) {
        val index = modelRows.indexOfFirst { it.providerId == providerId && it.modelId == modelId }
        if (index < 0) return
        val row = modelRows[index]
        modelRows[index] = row.copy(
            manualContextLimit = limit,
            learnedContextLimit = if (limit == null) null else row.learnedContextLimit,
        )
    }

    private fun ModelProfile.mergeMetadata(previous: ModelProfile?) = copy(
        supportsTools = if ((providerId to modelId) in rejectedTools) false else supportsTools ?: previous?.supportsTools,
        supportsImages = if ((providerId to modelId) in rejectedImages) false else supportsImages ?: previous?.supportsImages,
        contextLimit = contextLimit ?: previous?.contextLimit,
        maxOutputTokens = maxOutputTokens ?: previous?.maxOutputTokens,
        learnedContextLimit = learnedContextLimit ?: previous?.learnedContextLimit,
        manualContextLimit = manualContextLimit ?: previous?.manualContextLimit,
    )
    override suspend fun active() = activeModel
    override suspend fun setActive(active: ActiveModel) { activeModel = active }
    override suspend fun setBackups(backups: List<BackupModel>) {
        val selected = backups.withIndex().associateBy { it.value.providerId }
        configs.replaceAll { id, provider ->
            val backup = selected[id]
            provider.copy(backupRank = backup?.index, backupModelId = backup?.value?.modelId)
        }
    }
    override suspend fun put(ref: SecretRef, secret: String) { secrets[ref.value] = secret }
    override suspend fun get(ref: SecretRef) = secrets[ref.value]

    /** Make the next [deleteProvider] throw, as a failed Room transaction would. */
    var failDeleteProvider = false
    val deletedSecrets = mutableListOf<String>()

    override suspend fun delete(ref: SecretRef) {
        deletedSecrets += ref.value
        secrets.remove(ref.value)
    }

    override suspend fun deleteProvider(id: String, replacement: ActiveModel?) {
        if (failDeleteProvider) throw java.io.IOException("row delete failed")
        modelRows.removeAll { it.providerId == id }
        configs.remove(id)
        if (activeModel?.providerId == id) activeModel = replacement
    }
}

internal class CountingIds : IdGenerator {
    private var n = 0
    override fun next() = "p${++n}"
}

internal fun draft(
    url: String = "https://x.test/v1",
    key: String = SECRET,
    model: String = "m",
    id: String? = null,
    makeActive: Boolean = false,
    presetId: String? = null,
    name: String = "",
    kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE,
) = ProviderDraft(id, presetId, name, url, key, model, makeActive, kind)

internal fun sse(vararg lines: String) = lines.joinToString("\n\n", postfix = "\n\n")

internal fun adaptersFor(engine: MockEngine) = ProviderAdapters(HttpClient(engine))

internal suspend fun MockEngine.requestJson(index: Int): JsonObject =
    wireJson.parseToJsonElement(requestHistory[index].body.toByteArray().decodeToString()).jsonObject

internal class ToolRunnerFixture(scope: CoroutineScope, llm: LlmPort, private val declineRead: Boolean = false) {
    private val events = MutableStateFlow<List<TaskEvent>>(emptyList())
    private val repository = object : EventRepository {
        override suspend fun createTask(taskId: String, request: TaskRequest, at: Long, workspaceId: String?, maxLlmCalls: Int?, kind: TaskKind?, model: ModelRef?): Boolean = true
        override suspend fun append(conversationId: String, event: TaskEvent) {
            events.value += event
        }
        override fun observe(conversationId: String) = events
        override suspend fun history(conversationId: String) = events.value
        override suspend fun unfinishedTasks() = emptyList<UnfinishedTask>()
    }

    val tools: List<Tool> = listOf(
        FixtureTool(
            "web_lookup",
            "Look up a fixture",
            """{"type":"object","properties":{"key":{"type":"string"}},"required":["key"]}""",
        ) { args -> "fixture:${args.getValue("key").jsonPrimitive.content}" },
        FixtureTool(
            "web_read",
            "Read a fixture",
            """{"type":"object","properties":{"limit":{"type":"integer"}},"required":["limit"]}""",
            if (declineRead) RiskAssessment.DESTRUCTIVE else RiskAssessment.READ_ONLY,
        ) { "" },
    )
    private val runner = TaskRunner(
        llm, repository, scope, ids = CountingIds(), tools = ToolRegistry(listOf(ToolProvider { tools })),
        resolveWorkspace = { ConversationWorkspace.Plain },
    )

    suspend fun run(input: String): List<TaskEvent> {
        val id = runner.submit(TaskRequest(Origin.User, "conversation", input))
        if (declineRead) {
            val pending = runner.pendingApprovals.first { it.isNotEmpty() }.values.single()
            check(runner.resolve(pending.event.approval.id, ApprovalDecision.DENY))
        }
        return events.first { log -> log.any { it.taskId == id && !it.needsRecovery } }.filter { it.taskId == id }
    }

    private class FixtureTool(
        override val name: String,
        override val description: String,
        schema: String,
        private val risk: RiskAssessment = RiskAssessment.READ_ONLY,
        private val output: (JsonObject) -> String,
    ) : Tool {
        override val inputSchema = wireJson.parseToJsonElement(schema).jsonObject
        override fun assess(args: JsonObject) = risk
        override fun describe(args: JsonObject) = UiText("fixture")
        override suspend fun execute(args: JsonObject, context: ToolContext) = ToolOutcome(output(args))
    }
}

internal fun admin(store: MemoryStore, engine: MockEngine = MockEngine { respond("never") }): ProviderAdmin {
    val adapters = adaptersFor(engine)
    return ProviderAdmin(adapters, store, store, LlmRouter(adapters, store, store), CountingIds())
}

internal val okStream = sse("""data: {"choices":[{"delta":{"content":"ok"}}]}""", "data: [DONE]")

internal val anthropicStream = "event: message_start\n" +
    """data: {"type":"message_start","message":{"usage":{"input_tokens":3}}}""" + "\n\n" +
    "event: content_block_delta\n" +
    """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hey"}}""" + "\n\n" +
    "event: message_stop\n" + """data: {"type":"message_stop"}""" + "\n\n"

/**
 * Serves [body] as an event stream that is cut off: the connection closes before the declared length is sent, so the client's
 * read fails with an IOException. Runs [block] with the base URL of that server.
 */
internal suspend fun <T> withDroppedConnection(body: String, block: suspend (baseUrl: String) -> T): T {
    val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
        try {
            exchange.requestBody.readBytes()
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 1_000_000)
            exchange.responseBody.write(body.encodeToByteArray())
            exchange.responseBody.flush()
            // Closing at once can reset the connection before the client has read what was sent.
            Thread.sleep(300)
        } finally {
            runCatching { exchange.close() }
        }
    }
    server.start()
    try {
        return block("http://127.0.0.1:${server.address.port}/v1")
    } finally {
        server.stop(0)
    }
}

/** The blocks by provider ID, for tests that use one model of each provider. */
internal val RouterState.providerBlocks: Map<String, ProviderBlock> get() = blocks.mapKeys { it.key.providerId }
