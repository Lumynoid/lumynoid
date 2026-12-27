package dev.lusalhi.lumynoid.data

import androidx.room3.Room
import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import dev.lusalhi.lumynoid.core.ActiveModel
import dev.lusalhi.lumynoid.core.BackupModel
import dev.lusalhi.lumynoid.core.ContextLimitSource
import dev.lusalhi.lumynoid.core.ModelProfile
import dev.lusalhi.lumynoid.core.Origin
import dev.lusalhi.lumynoid.core.ProviderConfig
import dev.lusalhi.lumynoid.core.SecretRef
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskEventJson
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/** AD-19: every version bump has an explicit Migration, proved on the exported schema by [MigrationTestHelper]. */
class MigrationTest {

    private val databasePath = Files.createTempDirectory("migration").resolve("migration.db")

    // The helper is itself a JUnit rule; its database file lives in a throw-away directory of its own.
    @get:Rule
    val helper = MigrationTestHelper(
        schemaDirectoryPath = Path.of("schemas"),
        databasePath = databasePath,
        driver = BundledSQLiteDriver(),
        databaseClass = LumynoidDatabase::class,
        databaseFactory = { LumynoidDatabase_Impl() },
    )

    private fun SQLiteConnection.rows(sql: String): List<List<String?>> = prepare(sql).use { st ->
        buildList {
            while (st.step()) add((0 until st.getColumnCount()).map { if (st.isNull(it)) null else st.getText(it) })
        }
    }

    @Test
    fun theStoryOneProviderSurvivesAsAProviderItsModelAndTheActiveChoice() = runTest {
        helper.createDatabase(1).use { v1 ->
            v1.execSQL(
                "INSERT INTO provider_config (id, base_url, model, secret_ref) " +
                    "VALUES ('p1', 'https://openrouter.ai/api/v1', 'openai/gpt-4o-mini', 'provider_key_p1')",
            )
        }

        val v2 = helper.runMigrationsAndValidate(2, listOf(MIGRATION_1_2))

        assertEquals(
            listOf(listOf<String?>("p1", "Provider", null, "https://openrouter.ai/api/v1", "provider_key_p1")),
            v2.rows("SELECT id, name, preset_id, base_url, secret_ref FROM provider_config"),
        )
        assertEquals(
            listOf(listOf<String?>("p1", "openai/gpt-4o-mini", null)),
            v2.rows("SELECT provider_id, model_id, supports_tools FROM model_profile"),
        )
        assertEquals(
            listOf(listOf<String?>("1", "p1", "openai/gpt-4o-mini")),
            v2.rows("SELECT id, provider_id, model_id FROM active_model"),
        )
        assertFalse(v2.rows("SELECT name FROM pragma_table_info('provider_config')").flatten().contains("model"))
    }

    @Test
    fun aV1DatabaseWithoutAProviderMigratesToEmptyProviderTables() = runTest {
        helper.createDatabase(1).close()

        val v2 = helper.runMigrationsAndValidate(2, listOf(MIGRATION_1_2))

        assertEquals(emptyList(), v2.rows("SELECT * FROM provider_config"))
        assertEquals(emptyList(), v2.rows("SELECT * FROM active_model"))
    }

    @Test
    fun v2ProvidersBecomeOpenAiCompatibleAndKeepTheirActiveModel() = runTest {
        helper.createDatabase(2).use { v2 ->
            v2.execSQL(
                "INSERT INTO provider_config (id, name, preset_id, base_url, secret_ref) VALUES " +
                    "('p1', 'OpenRouter', 'openrouter', 'https://openrouter.ai/api/v1', 'k1'), " +
                    "('p2', 'Mine', NULL, 'https://my.host/v1', 'k2')",
            )
            v2.execSQL("INSERT INTO model_profile (provider_id, model_id, supports_tools) VALUES ('p2', 'm', NULL)")
            v2.execSQL("INSERT INTO active_model (id, provider_id, model_id) VALUES (1, 'p2', 'm')")
        }

        val v3 = helper.runMigrationsAndValidate(3, listOf(MIGRATION_2_3))

        assertEquals(
            listOf(
                listOf<String?>("p1", "OpenRouter", "openrouter", "https://openrouter.ai/api/v1", "k1", "openai_compatible"),
                listOf<String?>("p2", "Mine", null, "https://my.host/v1", "k2", "openai_compatible"),
            ),
            v3.rows("SELECT id, name, preset_id, base_url, secret_ref, kind FROM provider_config ORDER BY id"),
        )
        assertEquals(listOf(listOf<String?>("p2", "m")), v3.rows("SELECT provider_id, model_id FROM model_profile"))
        assertEquals(listOf(listOf<String?>("1", "p2", "m")), v3.rows("SELECT id, provider_id, model_id FROM active_model"))
    }

    @Test
    fun theWholeChainFromV1ReachesV3() = runTest {
        helper.createDatabase(1).use { v1 ->
            v1.execSQL(
                "INSERT INTO provider_config (id, base_url, model, secret_ref) VALUES ('p1', 'https://x.test/v1', 'm', 'k1')",
            )
        }

        val v3 = helper.runMigrationsAndValidate(3, listOf(MIGRATION_1_2, MIGRATION_2_3))

        assertEquals(listOf(listOf<String?>("p1", "openai_compatible")), v3.rows("SELECT id, kind FROM provider_config"))
        assertEquals(listOf(listOf<String?>("p1", "m")), v3.rows("SELECT provider_id, model_id FROM active_model"))
    }

    @Test
    fun v3ConversationsAreTitledFromTheirFirstUserMessageAndEventsAreUntouched() = runTest {
        val first = TaskEventJson.encode(TaskEvent.UserMessage("e1", "t1", 5L, Origin.User, "\n  Plan   my trip\nto Bali"))
        val reply = TaskEventJson.encode(TaskEvent.AssistantMessage("e2", "t1", 6L, "sure"))
        val second = TaskEventJson.encode(TaskEvent.UserMessage("e3", "t2", 7L, Origin.User, "later"))
        helper.createDatabase(3).use { v3 ->
            v3.execSQL("INSERT INTO conversation (id, created_at) VALUES ('c1', 1), ('c2', 2)")
            v3.execSQL("INSERT INTO task_event (seq, id, task_id, conversation_id, at, payload) VALUES (1, 'e1', 't1', 'c1', 5, '${first.replace("'", "''")}')")
            v3.execSQL("INSERT INTO task_event (seq, id, task_id, conversation_id, at, payload) VALUES (2, 'e2', 't1', 'c1', 6, '${reply.replace("'", "''")}')")
            v3.execSQL("INSERT INTO task_event (seq, id, task_id, conversation_id, at, payload) VALUES (3, 'e3', 't2', 'c1', 7, '${second.replace("'", "''")}')")
        }

        val v4 = helper.runMigrationsAndValidate(4, listOf(MIGRATION_3_4))

        assertEquals(
            listOf(listOf<String?>("c1", "Plan my trip"), listOf<String?>("c2", "")),
            v4.rows("SELECT id, title FROM conversation ORDER BY id"),
        )
        assertEquals(listOf("e1", "e2", "e3"), v4.rows("SELECT id FROM task_event ORDER BY seq").flatten())
    }

    @Test
    fun v4ProjectMigrationKeepsTasksEventsAndChatIdsWithoutInventingMembership() = runTest {
        helper.createDatabase(4).use { v4 ->
            v4.execSQL("INSERT INTO conversation (id, created_at, title) VALUES ('c', 1, 'Old chat')")
            v4.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at) VALUES ('t', 'c', 'legacy', 'user', 2)")
            v4.execSQL("INSERT INTO task_event (seq, id, task_id, conversation_id, at, payload) VALUES (7, 'e', 't', 'c', 3, 'untouched')")
        }

        val v5 = helper.runMigrationsAndValidate(5, listOf(MIGRATION_4_5))
        assertEquals(listOf(listOf("c", "Old chat", null)), v5.rows("SELECT id, title, project_id FROM conversation"))
        assertEquals(listOf(listOf("t", "c", "legacy")), v5.rows("SELECT id, conversation_id, workspace_id FROM task"))
        assertEquals(listOf(listOf("7", "e", "t", "c", "untouched")), v5.rows("SELECT seq, id, task_id, conversation_id, payload FROM task_event"))
        assertEquals(emptyList(), v5.rows("SELECT id FROM project"))

        v5.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at) VALUES ('plain', 'c', NULL, 'user', 4)")
        assertEquals(listOf(listOf<String?>(null)), v5.rows("SELECT workspace_id FROM task WHERE id = 'plain'"))
    }

    @Test
    fun v6ProjectsGainAnInactiveDeletionFlagAndKeepTheirData() = runTest {
        helper.createDatabase(6).use { v6 ->
            v6.execSQL("INSERT INTO project (id, name, workspace_id, instructions) VALUES ('p', 'Saved project', 'scope', 'Saved instructions')")
            v6.execSQL(
                "INSERT INTO conversation (id, created_at, title, project_id, legacy_workspace_pending) " +
                    "VALUES ('member', 1, 'Member', 'p', 0), ('plain', 2, 'Plain', NULL, 1)",
            )
            v6.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at) VALUES ('t', 'member', 'scope', 'user', 3)")
        }

        val v7 = helper.runMigrationsAndValidate(7, listOf(MIGRATION_6_7))

        assertEquals(
            listOf(listOf("p", "Saved project", "scope", "Saved instructions", "0")),
            v7.rows("SELECT id, name, workspace_id, instructions, deleting FROM project"),
        )
        assertEquals(
            listOf(listOf("member", "p", "0"), listOf("plain", null, "1")),
            v7.rows("SELECT id, project_id, legacy_workspace_pending FROM conversation ORDER BY id"),
        )
        assertEquals(listOf(listOf("t", "member", "scope")), v7.rows("SELECT id, conversation_id, workspace_id FROM task"))

        // Projects created after the upgrade start active as well.
        v7.execSQL("INSERT INTO project (id, name, workspace_id, instructions) VALUES ('q', 'Fresh', 'fresh', '')")
        assertEquals(listOf(listOf("q", "0")), v7.rows("SELECT id, deleting FROM project WHERE id = 'q'"))
    }

    @Test
    fun v7TasksKeepNullRunKeyAndGainScheduledTaskTable() = runTest {
        helper.createDatabase(7).use { v7 ->
            v7.execSQL("INSERT INTO project (id, name, workspace_id, instructions, deleting) VALUES ('p1', 'Proj', 'ws1', '', 0)")
            v7.execSQL(
                "INSERT INTO conversation (id, created_at, title, project_id, legacy_workspace_pending) " +
                    "VALUES ('c1', 10, 'Chat 1', NULL, 0), ('c2', 20, 'Chat 2', 'p1', 0)",
            )
            v7.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at) VALUES ('t1', 'c1', NULL, '{\"type\":\"user\"}', 11)")
            v7.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at) VALUES ('t2', 'c2', 'ws1', '{\"type\":\"user\"}', 21)")
        }

        val v8 = helper.runMigrationsAndValidate(8, listOf(MIGRATION_7_8))

        assertEquals(
            listOf(
                listOf<String?>("t1", "c1", null, null),
                listOf<String?>("t2", "c2", "ws1", null),
            ),
            v8.rows("SELECT id, conversation_id, workspace_id, run_key FROM task ORDER BY id"),
        )
        // Multiple NULL run_keys are allowed; duplicate non-null run_keys are rejected by index_task_run_key.
        v8.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at, run_key) VALUES ('t3', 'c1', NULL, '{\"type\":\"user\"}', 30, NULL)")
        v8.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at, run_key) VALUES ('t4', 'c1', NULL, '{\"type\":\"scheduled\",\"scheduleId\":\"s1\"}', 40, 's1:1000')")
        assertFailsWith<Exception> {
            v8.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at, run_key) VALUES ('t5', 'c1', NULL, '{\"type\":\"scheduled\",\"scheduleId\":\"s1\"}', 41, 's1:1000')")
        }
        v8.execSQL(
            "INSERT INTO scheduled_task (id, prompt, schedule_json, conversation_id, project_id, enabled, next_fire_at_millis, created_at) " +
                "VALUES ('s1', 'Check status', '{\"type\":\"once\",\"triggerAtMillis\":1000,\"zoneId\":\"UTC\"}', 'c1', NULL, 1, 1000, 10)",
        )
        assertEquals(
            listOf(listOf<String?>("s1", "Check status", "c1", null, "1", "1000")),
            v8.rows("SELECT id, prompt, conversation_id, project_id, enabled, next_fire_at_millis FROM scheduled_task"),
        )
    }

    @Test
    fun v8SchedulesKeepTheirStateAndTaskRunKeys() = runTest {
        val scheduleJson = """{"type":"once","triggerAtMillis":1000,"zoneId":"UTC"}"""
        helper.createDatabase(8).use { v8 ->
            v8.execSQL("INSERT INTO project (id, name, workspace_id, instructions) VALUES ('p', 'Project', 'scope', 'Keep these')")
            v8.execSQL("INSERT INTO conversation (id, created_at, title, project_id) VALUES ('chat', 1, 'Scheduled chat', 'p')")
            v8.execSQL(
                "INSERT INTO scheduled_task (id, prompt, schedule_json, conversation_id, project_id, enabled, created_at) " +
                    "VALUES ('s', 'Check status', '$scheduleJson', 'chat', 'p', 0, 2)",
            )
            v8.execSQL(
                "INSERT INTO task (id, conversation_id, workspace_id, origin, created_at, run_key) " +
                    "VALUES ('t', 'chat', 'scope', '{\"type\":\"scheduled\",\"scheduleId\":\"s\"}', 1000, 's:1000')",
            )
        }

        helper.runMigrationsAndValidate(9, listOf(MIGRATION_8_9)).use { v9 ->
            assertEquals(
                listOf(listOf("s", "Check status", scheduleJson, "chat", "p", "0", null, "2")),
                v9.rows("SELECT id, prompt, schedule_json, conversation_id, project_id, enabled, next_fire_at_millis, created_at FROM scheduled_task"),
            )
            assertEquals(
                listOf(listOf("t", "chat", "scope", "s:1000")),
                v9.rows("SELECT id, conversation_id, workspace_id, run_key FROM task"),
            )
            assertEquals(
                listOf(listOf("chat", "Scheduled chat", "p", "Keep these")),
                v9.rows("SELECT c.id, c.title, p.id, p.instructions FROM conversation c JOIN project p ON p.id = c.project_id"),
            )
        }
    }

    @Test
    fun v7KeepsThePrimaryModelsAndChatWithBackupsOffAndContextLimitsUnknown() = runTest {
        helper.createDatabase(7).use { v7 ->
            v7.execSQL(
                "INSERT INTO provider_config (id, name, preset_id, base_url, secret_ref, kind) VALUES " +
                    "('primary', 'Primary', NULL, 'https://one.test/v1', 'k1', 'openai_compatible'), " +
                    "('backup', 'Backup', 'anthropic', 'https://two.test/v1', 'k2', 'anthropic')",
            )
            v7.execSQL(
                "INSERT INTO model_profile (provider_id, model_id, supports_tools) VALUES " +
                    "('primary', 'm1', 1), ('backup', 'm2', 0), ('backup', 'm3', NULL)",
            )
            v7.execSQL("INSERT INTO active_model (id, provider_id, model_id) VALUES (1, 'primary', 'm1')")
            v7.execSQL("INSERT INTO conversation (id, created_at, title) VALUES ('chat', 1, 'Saved chat')")
            v7.execSQL("INSERT INTO task (id, conversation_id, origin, created_at) VALUES ('t', 'chat', 'user', 2)")
        }

        helper.runMigrationsAndValidate(9, listOf(MIGRATION_7_8, MIGRATION_8_9)).use { v9 ->
            assertEquals(
                listOf(
                    listOf("backup", "Backup", "anthropic", "https://two.test/v1", "k2", "anthropic", null, null),
                    listOf("primary", "Primary", null, "https://one.test/v1", "k1", "openai_compatible", null, null),
                ),
                v9.rows(
                    "SELECT id, name, preset_id, base_url, secret_ref, kind, backup_rank, backup_model_id " +
                        "FROM provider_config ORDER BY id",
                ),
            )
            assertEquals(
                listOf(listOf("m1", "1", null), listOf("m2", "0", null), listOf("m3", null, null)),
                v9.rows("SELECT model_id, supports_tools, context_limit FROM model_profile ORDER BY model_id"),
            )
            assertEquals(listOf(listOf("primary", "m1")), v9.rows("SELECT provider_id, model_id FROM active_model WHERE id = 1"))
            assertEquals(listOf(listOf("chat", "1", "Saved chat")), v9.rows("SELECT id, created_at, title FROM conversation"))
            assertEquals(listOf(listOf("t", "chat", null)), v9.rows("SELECT id, conversation_id, run_key FROM task"))
        }
    }

    @Test
    fun backupEditsAreAtomicAndNormalSavesKeepBackupChoicesAndLearnedMetadata() = runTest {
        fun open() = Room.databaseBuilder<LumynoidDatabase>(databasePath.toString()) { LumynoidDatabase_Impl() }
            .setDriver(BundledSQLiteDriver())
            .build()

        val a = ProviderConfig("a", "One", null, "https://one.test/v1", SecretRef("k1"))
        val b = ProviderConfig("b", "Two", null, "https://two.test/v1", SecretRef("k2"))
        val aModel = ModelProfile("a", "m1", supportsTools = true, contextLimit = 8_192)
        val active = ActiveModel("a", "m1")
        val aBackup = BackupModel("a", "m2")
        val bBackup = BackupModel("b", "m3")

        suspend fun RoomProviderConfigStore.backupRows() = providers()
            .filter { it.backupRank != null || it.backupModelId != null }
            .sortedBy { it.backupRank }
            .map { Triple(it.id, it.backupRank, it.backupModelId) }

        val first = open()
        try {
            val store = RoomProviderConfigStore(first.dao())
            store.save(a)
            store.save(b)
            store.saveModel(aModel)
            store.saveModel(ModelProfile("a", "m2"))
            store.saveModel(ModelProfile("b", "m3"))
            store.saveModel(ModelProfile("b", "m4"))
            store.setActive(active)
            assertEquals(emptyList(), store.backupRows())

            store.setBackups(listOf(aBackup, bBackup))
            store.setBackups(listOf(bBackup, aBackup))
            assertEquals(listOf(Triple("b", 0, "m3"), Triple("a", 1, "m2")), store.backupRows())
            assertFailsWith<IllegalStateException> {
                store.setBackups(listOf(aBackup, BackupModel("missing", "unknown")))
            }
            assertEquals(listOf(Triple("b", 0, "m3"), Triple("a", 1, "m2")), store.backupRows())

            store.save(a.copy(name = "Renamed", apiKey = SecretRef("new_ref")))
            assertEquals(listOf(Triple("b", 0, "m3"), Triple("a", 1, "m2")), store.backupRows())
            store.updateModelMetadata(ModelProfile("a", "m1", supportsTools = false))
            assertEquals(aModel.copy(supportsTools = false), store.model("a", "m1"))
            store.updateModelMetadata(aModel)
            assertEquals(aModel, store.model("a", "m1"))
            store.rejectTools("a", "m1")
            val learned = aModel.copy(supportsTools = false, contextLimit = 16_384)
            store.updateModelMetadata(learned.copy(supportsTools = true))
            store.updateModelMetadata(ModelProfile("a", "m1"))
            store.updateModelMetadata(ModelProfile("a", "unselected", supportsTools = true, contextLimit = 4096))
            assertEquals(listOf(learned, ModelProfile("a", "m2")), store.models("a"))
            assertEquals(null, store.model("a", "unselected"))
            store.saveModel(ModelProfile("a", "m1", supportsTools = true))
            store.updateModelMetadata(ModelProfile("a", "m2", contextLimit = 4096))
            assertEquals(listOf(ModelProfile("a", "m2", contextLimit = 4096), learned), store.models("a"))
            store.setBackups(listOf(bBackup.copy(modelId = "m4"), aBackup))
            assertEquals(listOf(Triple("b", 0, "m4"), Triple("a", 1, "m2")), store.backupRows())
            store.setBackups(listOf(aBackup))
        } finally {
            first.close()
        }

        val reopened = open()
        try {
            val store = RoomProviderConfigStore(reopened.dao())
            assertEquals(listOf(Triple("a", 0, "m2")), store.backupRows())
            assertEquals(active, store.active())
            val edited = assertNotNull(store.provider("a"))
            assertEquals("Renamed", edited.name)
            assertEquals(SecretRef("new_ref"), edited.apiKey)
            val learned = aModel.copy(supportsTools = false, contextLimit = 16_384)
            assertEquals(learned, store.model("a", "m1"))
            assertEquals(listOf(ModelProfile("a", "m2", contextLimit = 4096), learned), store.models("a"))
            store.clearModelMetadata("a")
            assertEquals(listOf(ModelProfile("a", "m2"), ModelProfile("a", "m1")), store.models("a"))
            store.setBackups(emptyList())
            assertEquals(emptyList(), store.backupRows())
            assertEquals(active, store.active())
        } finally {
            reopened.close()
        }
    }

    @Test
    fun v10KeepsEveryStoredContextLimitAsTheCatalogValueWithNothingLearnedOrSet() = runTest {
        helper.createDatabase(9).use { v9 ->
            v9.execSQL(
                "INSERT INTO provider_config (id, name, preset_id, base_url, secret_ref, kind) VALUES " +
                    "('p', 'Provider', NULL, 'https://one.test/v1', 'k', 'openai_compatible')",
            )
            v9.execSQL(
                "INSERT INTO model_profile (provider_id, model_id, supports_tools, context_limit) VALUES " +
                    "('p', 'small', 1, 8192), ('p', 'unknown', NULL, NULL), ('p', 'big', 0, 1000000)",
            )
        }

        helper.runMigrationsAndValidate(10, listOf(MIGRATION_9_10)).use { v10 ->
            assertEquals(
                listOf(
                    listOf("big", "0", "1000000", null, null),
                    listOf("small", "1", "8192", null, null),
                    listOf("unknown", null, null, null, null),
                ),
                v10.rows(
                    "SELECT model_id, supports_tools, context_limit, learned_context_limit, manual_context_limit " +
                        "FROM model_profile ORDER BY model_id",
                ),
            )
        }
    }

    @Test
    fun v11AddsAnEmptyRuleTableAndKeepsProjectsAndChats() = runTest {
        helper.createDatabase(10).use { v10 ->
            v10.execSQL("INSERT INTO project (id, name, workspace_id, instructions, deleting) VALUES ('p1', 'One', 'w1', 'rules', 0)")
            v10.execSQL("INSERT INTO conversation (id, created_at, title, project_id, legacy_workspace_pending) VALUES ('c1', 1, 'Chat', 'p1', 0)")
        }

        helper.runMigrationsAndValidate(11, listOf(MIGRATION_10_11)).use { v11 ->
            assertEquals(listOf(listOf<String?>("p1", "One", "w1", "rules", "0")), v11.rows("SELECT id, name, workspace_id, instructions, deleting FROM project"))
            assertEquals(listOf(listOf<String?>("c1", "p1")), v11.rows("SELECT id, project_id FROM conversation"))
            assertEquals(emptyList(), v11.rows("SELECT * FROM project_tool_rule"))
            // The key is project and rule key: a second row for one pair is refused.
            v11.execSQL("INSERT INTO project_tool_rule (project_id, rule_key, effect, created_at) VALUES ('p1', 'shell', 'allow', 5)")
            assertFailsWith<Exception> {
                v11.execSQL("INSERT INTO project_tool_rule (project_id, rule_key, effect, created_at) VALUES ('p1', 'shell', 'block', 6)")
            }
        }
    }

    @Test
    fun v12AddsTheCallLimitAndKindOfTasksAndKeepsEveryOldTaskWithoutThem() = runTest {
        helper.createDatabase(11).use { v11 ->
            v11.execSQL("INSERT INTO conversation (id, created_at, title, project_id, legacy_workspace_pending) VALUES ('c1', 1, 'Chat', NULL, 0)")
            v11.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at, run_key) VALUES ('t1', 'c1', 'w1', '{\"type\":\"user\"}', 5, 'k1')")
        }

        helper.runMigrationsAndValidate(12, listOf(MIGRATION_11_12)).use { v12 ->
            // An old task has no limit and no kind, so a restart still ends it as interrupted (AD-22).
            assertEquals(
                listOf(listOf<String?>("t1", "c1", "w1", "5", "k1", null, null)),
                v12.rows("SELECT id, conversation_id, workspace_id, created_at, run_key, max_llm_calls, kind FROM task"),
            )
            v12.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at, max_llm_calls, kind) VALUES ('t2', 'c1', NULL, 'user', 6, 256, 'conversation')")
            assertEquals(
                listOf(listOf<String?>("t2", "256", "conversation")),
                v12.rows("SELECT id, max_llm_calls, kind FROM task WHERE id = 't2'"),
            )
        }
    }

    @Test
    fun v13AddsImageSupportAndEveryOldModelIsNotKnownYet() = runTest {
        helper.createDatabase(12).use { v12 ->
            v12.execSQL("INSERT INTO model_profile (provider_id, model_id, supports_tools, context_limit) VALUES ('p', 'm', 1, 8192)")
        }

        helper.runMigrationsAndValidate(13, listOf(MIGRATION_12_13)).use { v13 ->
            assertEquals(
                listOf(listOf<String?>("m", "1", "8192", null)),
                v13.rows("SELECT model_id, supports_tools, context_limit, supports_images FROM model_profile"),
            )
            v13.execSQL("UPDATE model_profile SET supports_images = 0 WHERE model_id = 'm'")
            assertEquals(listOf(listOf<String?>("0")), v13.rows("SELECT supports_images FROM model_profile"))
        }
    }

    @Test
    fun v14AddsTheCatalogOutputLimitAndEveryOldModelIsNotKnownYet() = runTest {
        helper.createDatabase(13).use { v13 ->
            v13.execSQL("INSERT INTO model_profile (provider_id, model_id, supports_tools, context_limit) VALUES ('p', 'm', 1, 8192)")
        }

        helper.runMigrationsAndValidate(14, listOf(MIGRATION_13_14)).use { v14 ->
            assertEquals(
                listOf(listOf<String?>("m", "8192", null)),
                v14.rows("SELECT model_id, context_limit, max_output_tokens FROM model_profile"),
            )
            v14.execSQL("UPDATE model_profile SET max_output_tokens = 64000 WHERE model_id = 'm'")
            assertEquals(listOf(listOf<String?>("64000")), v14.rows("SELECT max_output_tokens FROM model_profile"))
        }
    }

    @Test
    fun v15AddsTheGoalsOfProjectsAndKeepsEveryProjectAndChat() = runTest {
        helper.createDatabase(14).use { v14 ->
            v14.execSQL("INSERT INTO project (id, name, workspace_id, instructions, deleting) VALUES ('p1', 'App', 'p1', '', 0)")
            v14.execSQL("INSERT INTO conversation (id, created_at, title, project_id, legacy_workspace_pending) VALUES ('c1', 1, 'T', 'p1', 0)")
        }

        helper.runMigrationsAndValidate(15, listOf(MIGRATION_14_15)).use { v15 ->
            assertEquals(listOf(listOf<String?>("0")), v15.rows("SELECT COUNT(*) FROM project_goal"))
            assertEquals(listOf(listOf<String?>("p1", "App")), v15.rows("SELECT id, name FROM project"))
            assertEquals(listOf(listOf<String?>("c1", "p1")), v15.rows("SELECT id, project_id FROM conversation"))
            v15.execSQL(
                "INSERT INTO project_goal (id, project_id, conversation_id, text, status, round, count_from_round, cause, reason, created_at) " +
                    "VALUES ('g1', 'p1', 'c1', 'Build it', 'active', 0, 1, NULL, NULL, 5)",
            )
            assertEquals(
                listOf(listOf<String?>("g1", "active", "0", "1", null)),
                v15.rows("SELECT id, status, round, count_from_round, cause FROM project_goal"),
            )
        }
    }

    @Test
    fun v16GivesNoStoredScheduleTheShellPermissionAndKeepsItsRunThatWaits() = runTest {
        val origin = """{"type":"scheduled","scheduleId":"s"}"""
        helper.createDatabase(15).use { v15 ->
            v15.execSQL("INSERT INTO conversation (id, created_at, title, project_id, legacy_workspace_pending) VALUES ('c1', 1, 'T', NULL, 0)")
            v15.execSQL(
                "INSERT INTO scheduled_task (id, prompt, schedule_json, conversation_id, project_id, enabled, next_fire_at_millis, created_at) " +
                    "VALUES ('s', 'Check', '{}', 'c1', NULL, 1, 9, 2)",
            )
            v15.execSQL("INSERT INTO task (id, conversation_id, origin, created_at, run_key) VALUES ('t', 'c1', '$origin', 3, 's:1')")
        }

        helper.runMigrationsAndValidate(16, listOf(MIGRATION_15_16)).use { v16 ->
            assertEquals(
                listOf(listOf<String?>("s", "Check", "{}", "c1", null, "1", "9", "2", "0")),
                v16.rows(
                    "SELECT id, prompt, schedule_json, conversation_id, project_id, enabled, next_fire_at_millis, created_at, allow_shell " +
                        "FROM scheduled_task",
                ),
            )
            assertEquals(listOf(listOf<String?>("t", origin, "s:1")), v16.rows("SELECT id, origin, run_key FROM task"))
        }
    }

    @Test
    fun v17AddsAPickedModelPerChatAndTaskWithoutChangingOldOnes() = runTest {
        helper.createDatabase(16).use { v16 ->
            v16.execSQL("INSERT INTO conversation (id, created_at, title, project_id, legacy_workspace_pending) VALUES ('c1', 1, 'T', NULL, 0)")
            v16.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at, max_llm_calls, kind) VALUES ('t1', 'c1', NULL, 'user', 6, 256, 'conversation')")
        }

        helper.runMigrationsAndValidate(17, listOf(MIGRATION_16_17)).use { v17 ->
            assertEquals(
                listOf(listOf<String?>("c1", "T", null, null)),
                v17.rows("SELECT id, title, model_provider_id, model_id FROM conversation"),
            )
            v17.execSQL("UPDATE conversation SET model_provider_id = 'p1', model_id = 'm1' WHERE id = 'c1'")
            assertEquals(
                listOf(listOf<String?>("p1", "m1")),
                v17.rows("SELECT model_provider_id, model_id FROM conversation WHERE id = 'c1'"),
            )
            // A task that waited for approval before the update follows the default, as it did.
            assertEquals(
                listOf(listOf<String?>("t1", "256", "conversation", null, null)),
                v17.rows("SELECT id, max_llm_calls, kind, model_provider_id, model_id FROM task"),
            )
        }
    }

    @Test
    fun v18KeepsEveryGoalInItsOrderAndLetsAPlainChatHaveOne() = runTest {
        fun insert(id: String, project: String, chat: String, status: String) =
            "INSERT INTO project_goal (id, project_id, conversation_id, text, status, round, count_from_round, cause, reason, created_at) " +
                "VALUES ('$id', $project, '$chat', 'Goal $id', '$status', 4, 2, 'agent_report', 'Why $id', 5)"
        helper.createDatabase(17).use { v17 ->
            v17.execSQL(insert("z", "'p1'", "c1", "done"))
            v17.execSQL(insert("a", "'p1'", "c1", "paused"))
            v17.execSQL("DELETE FROM project_goal WHERE id = 'z'")
            v17.execSQL(insert("m", "'p1'", "c2", "done"))
            v17.execSQL(insert("b", "'p1'", "c1", "active"))
        }

        helper.runMigrationsAndValidate(18, listOf(MIGRATION_17_18)).use { v18 ->
            // The newest goal is read by rowid, so the order is part of what must survive.
            assertEquals(
                listOf(
                    listOf<String?>("a", "p1", "c1", "Goal a", "paused", "4", "2", "agent_report", "Why a", "5"),
                    listOf<String?>("m", "p1", "c2", "Goal m", "done", "4", "2", "agent_report", "Why m", "5"),
                    listOf<String?>("b", "p1", "c1", "Goal b", "active", "4", "2", "agent_report", "Why b", "5"),
                ),
                v18.rows(
                    "SELECT id, project_id, conversation_id, text, status, round, count_from_round, cause, reason, created_at " +
                        "FROM project_goal ORDER BY rowid",
                ),
            )
            v18.execSQL(insert("plain", "NULL", "c3", "active"))
            assertEquals(listOf(listOf<String?>("plain")), v18.rows("SELECT id FROM project_goal WHERE project_id IS NULL"))
            assertEquals(emptyList(), v18.rows("SELECT name FROM sqlite_master WHERE name LIKE '%goal_old%'"))
        }
    }

    @Test
    fun theCatalogOutputLimitSurvivesASaveAndACatalogWithNoWordAndNotANewConnection() = runTest {
        val db = Room.databaseBuilder<LumynoidDatabase>(databasePath.toString()) { LumynoidDatabase_Impl() }
            .setDriver(BundledSQLiteDriver())
            .build()
        try {
            val store = RoomProviderConfigStore(db.dao())
            store.save(ProviderConfig("a", "One", null, "https://one.test/v1", SecretRef("k1")))
            store.saveModel(ModelProfile("a", "m1"))
            assertEquals(null, store.model("a", "m1")?.maxOutputTokens)

            store.updateModelMetadata(ModelProfile("a", "m1", maxOutputTokens = 64_000))
            assertEquals(64_000, store.model("a", "m1")?.maxOutputTokens)
            store.updateModelMetadata(ModelProfile("a", "m1", contextLimit = 5_000))
            store.saveModel(ModelProfile("a", "m1"))
            assertEquals(64_000, store.model("a", "m1")?.maxOutputTokens)
            // A later catalog replaces it.
            store.updateModelMetadata(ModelProfile("a", "m1", maxOutputTokens = 32_000))
            assertEquals(32_000, store.model("a", "m1")?.maxOutputTokens)

            store.clearModelMetadata("a")
            assertEquals(null, store.model("a", "m1")?.maxOutputTokens)
        } finally {
            db.close()
        }
    }

    @Test
    fun aLearnedRefusalOfImagesSurvivesCatalogRefreshesAndSavesButNotANewConnection() = runTest {
        fun open() = Room.databaseBuilder<LumynoidDatabase>(databasePath.toString()) { LumynoidDatabase_Impl() }
            .setDriver(BundledSQLiteDriver())
            .build()
        val db = open()
        try {
            val store = RoomProviderConfigStore(db.dao())
            store.save(ProviderConfig("a", "One", null, "https://one.test/v1", SecretRef("k1")))
            store.saveModel(ModelProfile("a", "m1"))
            store.saveModel(ModelProfile("a", "m2"))
            assertEquals(null, store.model("a", "m1")?.supportsImages)

            // A catalog's word is kept; a later catalog replaces it.
            store.updateModelMetadata(ModelProfile("a", "m1", supportsImages = false))
            assertEquals(false, store.model("a", "m1")?.supportsImages)
            store.updateModelMetadata(ModelProfile("a", "m1", supportsImages = true))
            assertEquals(true, store.model("a", "m1")?.supportsImages)

            // A refusal is not undone by a catalog that says yes, by a save, or by a catalog with no word.
            store.rejectImages("a", "m1")
            store.updateModelMetadata(ModelProfile("a", "m1", supportsImages = true))
            store.saveModel(ModelProfile("a", "m1", supportsImages = true))
            store.updateModelMetadata(ModelProfile("a", "m1", contextLimit = 5_000))
            assertEquals(false, store.model("a", "m1")?.supportsImages)
            assertEquals(5_000, store.model("a", "m1")?.contextLimit)
            // Another model of the provider is untouched.
            assertEquals(null, store.model("a", "m2")?.supportsImages)

            // A new connection forgets it, and the models' choice stays.
            store.clearModelMetadata("a")
            assertEquals(null, store.model("a", "m1")?.supportsImages)
            assertEquals(setOf("m1", "m2"), store.models("a").map { it.modelId }.toSet())
        } finally {
            db.close()
        }
    }

    @Test
    fun theChainFromV9ReachesV12WithItsDataIntact() = runTest {
        helper.createDatabase(9).use { v9 ->
            v9.execSQL("INSERT INTO model_profile (provider_id, model_id, supports_tools, context_limit) VALUES ('p', 'm', 1, 8192)")
            v9.execSQL("INSERT INTO project (id, name, workspace_id, instructions, deleting) VALUES ('p1', 'One', 'w1', '', 0)")
            v9.execSQL("INSERT INTO conversation (id, created_at, title, project_id, legacy_workspace_pending) VALUES ('c1', 1, 'Chat', 'p1', 0)")
            v9.execSQL("INSERT INTO task (id, conversation_id, workspace_id, origin, created_at) VALUES ('t1', 'c1', 'w1', 'user', 5)")
        }

        helper.runMigrationsAndValidate(12, listOf(MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12)).use { v12 ->
            assertEquals(listOf(listOf<String?>("m", "8192", null, null)), v12.rows("SELECT model_id, context_limit, learned_context_limit, manual_context_limit FROM model_profile"))
            assertEquals(emptyList(), v12.rows("SELECT * FROM project_tool_rule"))
            assertEquals(
                listOf(listOf<String?>("t1", "c1", "w1", null, null)),
                v12.rows("SELECT id, conversation_id, workspace_id, max_llm_calls, kind FROM task"),
            )
        }
    }

    @Test
    fun theChainFromV9ReachesV11WithItsDataIntact() = runTest {
        helper.createDatabase(9).use { v9 ->
            v9.execSQL(
                "INSERT INTO provider_config (id, name, preset_id, base_url, secret_ref, kind) VALUES " +
                    "('p', 'Provider', NULL, 'https://one.test/v1', 'k', 'openai_compatible')",
            )
            v9.execSQL("INSERT INTO model_profile (provider_id, model_id, supports_tools, context_limit) VALUES ('p', 'm', 1, 8192)")
            v9.execSQL("INSERT INTO project (id, name, workspace_id, instructions, deleting) VALUES ('p1', 'One', 'w1', '', 0)")
        }

        helper.runMigrationsAndValidate(11, listOf(MIGRATION_9_10, MIGRATION_10_11)).use { v11 ->
            assertEquals(listOf(listOf<String?>("m", "8192", null, null)), v11.rows("SELECT model_id, context_limit, learned_context_limit, manual_context_limit FROM model_profile"))
            assertEquals(listOf(listOf<String?>("p1")), v11.rows("SELECT id FROM project"))
            assertEquals(emptyList(), v11.rows("SELECT * FROM project_tool_rule"))
        }
    }

    @Test
    fun contextLimitsFollowTheRulesOfAD30AndSurviveARestart() = runTest {
        fun open() = Room.databaseBuilder<LumynoidDatabase>(databasePath.toString()) { LumynoidDatabase_Impl() }
            .setDriver(BundledSQLiteDriver())
            .build()
        val provider = ProviderConfig("a", "One", null, "https://one.test/v1", SecretRef("k1"))

        val first = open()
        try {
            val store = RoomProviderConfigStore(first.dao())
            store.save(provider)
            store.saveModel(ModelProfile("a", "m1", contextLimit = 64_000))
            store.saveModel(ModelProfile("a", "m2"))

            // A learned limit only goes down.
            store.learnContextLimit("a", "m1", 16_000)
            store.learnContextLimit("a", "m1", 20_000)
            assertEquals(16_000, store.model("a", "m1")?.learnedContextLimit)
            store.learnContextLimit("a", "m1", 8_000)
            assertEquals(8_000, store.model("a", "m1")?.learnedContextLimit)
            // A catalog refresh and a normal save keep it, and both new columns are carried through the merge.
            store.updateModelMetadata(ModelProfile("a", "m1", contextLimit = 128_000))
            store.saveModel(ModelProfile("a", "m1"))
            assertEquals(ModelProfile("a", "m1", contextLimit = 128_000, learnedContextLimit = 8_000), store.model("a", "m1"))
            assertEquals(ContextLimitSource.LEARNED, store.model("a", "m1")?.contextWindow?.source)

            // The user's limit is never changed by learning.
            store.setManualContextLimit("a", "m1", 50_000)
            store.learnContextLimit("a", "m1", 4_000)
            store.saveModel(ModelProfile("a", "m1", contextLimit = 70_000))
            assertEquals(
                ModelProfile("a", "m1", contextLimit = 70_000, learnedContextLimit = 8_000, manualContextLimit = 50_000),
                store.model("a", "m1"),
            )
            // Clearing it drops the learned limit too: the model is back on its catalog limit.
            store.setManualContextLimit("a", "m1", null)
            assertEquals(ModelProfile("a", "m1", contextLimit = 70_000), store.model("a", "m1"))

            store.learnContextLimit("a", "m2", 9_000)
            store.setManualContextLimit("a", "m2", 12_000)
            store.learnContextLimit("a", "m1", 6_000)
        } finally {
            first.close()
        }

        val reopened = open()
        try {
            val store = RoomProviderConfigStore(reopened.dao())
            assertEquals(ModelProfile("a", "m2", learnedContextLimit = 9_000, manualContextLimit = 12_000), store.model("a", "m2"))
            // Changing the connection drops what was learned about the old one, but never the user's limit.
            store.clearModelMetadata("a")
            assertEquals(ModelProfile("a", "m1"), store.model("a", "m1"))
            assertEquals(ModelProfile("a", "m2", manualContextLimit = 12_000), store.model("a", "m2"))
        } finally {
            reopened.close()
        }
    }
}
