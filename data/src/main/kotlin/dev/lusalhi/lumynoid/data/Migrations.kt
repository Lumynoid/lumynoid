package dev.lusalhi.lumynoid.data

import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.sqlite.execSQL
import dev.lusalhi.lumynoid.core.ConversationTitle
import dev.lusalhi.lumynoid.core.TaskEvent
import dev.lusalhi.lumynoid.core.TaskEventJson

/**
 * v1 kept one `provider_config` row with its model. v2 keeps providers, their models and the active
 * choice apart: the old row becomes a provider named "Provider", its model a `model_profile` row, and
 * both become the active model, so a user who upgrades keeps chatting with what they had.
 */
internal val MIGRATION_1_2 = Migration(1, 2) { connection ->
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `provider_config_new` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, " +
            "`preset_id` TEXT, `base_url` TEXT NOT NULL, `secret_ref` TEXT NOT NULL, PRIMARY KEY(`id`))",
    )
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `model_profile` (`provider_id` TEXT NOT NULL, `model_id` TEXT NOT NULL, " +
            "`supports_tools` INTEGER, PRIMARY KEY(`provider_id`, `model_id`))",
    )
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `active_model` (`id` INTEGER NOT NULL, `provider_id` TEXT NOT NULL, " +
            "`model_id` TEXT NOT NULL, PRIMARY KEY(`id`))",
    )
    connection.execSQL(
        "INSERT INTO provider_config_new (id, name, preset_id, base_url, secret_ref) " +
            "SELECT id, 'Provider', NULL, base_url, secret_ref FROM provider_config",
    )
    connection.execSQL("INSERT INTO model_profile (provider_id, model_id, supports_tools) SELECT id, model, NULL FROM provider_config")
    connection.execSQL("INSERT INTO active_model (id, provider_id, model_id) SELECT 1, id, model FROM provider_config LIMIT 1")
    connection.execSQL("DROP TABLE provider_config")
    connection.execSQL("ALTER TABLE provider_config_new RENAME TO provider_config")
}

/** v3 records which wire format a provider speaks; every provider saved so far is OpenAI-compatible. */
internal val MIGRATION_2_3 = Migration(2, 3) { connection ->
    connection.execSQL("ALTER TABLE provider_config ADD COLUMN `kind` TEXT NOT NULL DEFAULT 'openai_compatible'")
}

/**
 * v4 adds a conversation title. Existing conversations are titled from their first user message,
 * decoded in Kotlin so the rule is the same [ConversationTitle] the app uses; events are untouched.
 */
internal val MIGRATION_3_4 = Migration(3, 4) { connection ->
    connection.execSQL("ALTER TABLE conversation ADD COLUMN `title` TEXT NOT NULL DEFAULT ''")
    val titles = linkedMapOf<String, String>()
    connection.prepare("SELECT conversation_id, payload FROM task_event ORDER BY seq").use { st ->
        while (st.step()) {
            val conversationId = st.getText(0)
            if (conversationId in titles) continue
            val event = runCatching { TaskEventJson.decode(st.getText(1)) }.getOrNull()
            if (event is TaskEvent.UserMessage) titles[conversationId] = ConversationTitle.from(event.text)
        }
    }
    for ((id, title) in titles) {
        connection.prepare("UPDATE conversation SET title = ? WHERE id = ?").use { st ->
            st.bindText(1, title)
            st.bindText(2, id)
            st.step()
        }
    }
}

/** Project membership starts empty; historical task workspace IDs are kept verbatim. */
internal val MIGRATION_4_5 = Migration(4, 5) { connection ->
    connection.execSQL(
        "CREATE TABLE `project` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, " +
            "`workspace_id` TEXT NOT NULL, `instructions` TEXT NOT NULL, PRIMARY KEY(`id`))",
    )
    connection.execSQL("CREATE UNIQUE INDEX `index_project_workspace_id` ON `project` (`workspace_id`)")
    connection.execSQL("ALTER TABLE `conversation` ADD COLUMN `project_id` TEXT REFERENCES `project`(`id`)")
    connection.execSQL("CREATE INDEX `index_conversation_project_id` ON `conversation` (`project_id`)")
    connection.execSQL(
        "CREATE TABLE `task_v5` (`id` TEXT NOT NULL, `conversation_id` TEXT NOT NULL, " +
            "`workspace_id` TEXT, `origin` TEXT NOT NULL, `created_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
    )
    connection.execSQL(
        "INSERT INTO `task_v5` (`id`, `conversation_id`, `workspace_id`, `origin`, `created_at`) " +
            "SELECT `id`, `conversation_id`, `workspace_id`, `origin`, `created_at` FROM `task`",
    )
    connection.execSQL("DROP TABLE `task`")
    connection.execSQL("ALTER TABLE `task_v5` RENAME TO `task`")
}

/** Existing chats without membership need a read-only filesystem decision before they can acquire scope. */
internal val MIGRATION_5_6 = Migration(5, 6) { connection ->
    connection.execSQL("ALTER TABLE `conversation` ADD COLUMN `legacy_workspace_pending` INTEGER NOT NULL DEFAULT 0")
    connection.execSQL("UPDATE `conversation` SET `legacy_workspace_pending` = 1 WHERE `project_id` IS NULL")
}

internal val MIGRATION_6_7 = Migration(6, 7) { connection ->
    connection.execSQL("ALTER TABLE `project` ADD COLUMN `deleting` INTEGER NOT NULL DEFAULT 0")
}

/** v8 adds durable `task.run_key` deduplication and the `scheduled_task` table (AD-16, AD-19). */
internal val MIGRATION_7_8 = Migration(7, 8) { connection ->
    connection.execSQL("ALTER TABLE `task` ADD COLUMN `run_key` TEXT")
    connection.execSQL("CREATE UNIQUE INDEX `index_task_run_key` ON `task` (`run_key`)")
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `scheduled_task` (" +
            "`id` TEXT NOT NULL, " +
            "`prompt` TEXT NOT NULL, " +
            "`schedule_json` TEXT NOT NULL, " +
            "`conversation_id` TEXT NOT NULL, " +
            "`project_id` TEXT, " +
            "`enabled` INTEGER NOT NULL DEFAULT 1, " +
            "`next_fire_at_millis` INTEGER, " +
            "`created_at` INTEGER NOT NULL, " +
            "PRIMARY KEY(`id`), " +
            "FOREIGN KEY(`conversation_id`) REFERENCES `conversation`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION , " +
            "FOREIGN KEY(`project_id`) REFERENCES `project`(`id`) ON UPDATE NO ACTION ON DELETE NO ACTION )",
    )
    connection.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_scheduled_task_conversation_id` ON `scheduled_task` (`conversation_id`)",
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_scheduled_task_project_id` ON `scheduled_task` (`project_id`)",
    )
}

/** Backups require explicit selection; existing models have no known context limit. */
internal val MIGRATION_8_9 = Migration(8, 9) { connection ->
    connection.execSQL("ALTER TABLE `provider_config` ADD COLUMN `backup_rank` INTEGER")
    connection.execSQL("ALTER TABLE `provider_config` ADD COLUMN `backup_model_id` TEXT")
    connection.execSQL("ALTER TABLE `model_profile` ADD COLUMN `context_limit` INTEGER")
}

/**
 * v10 keeps what a provider's refusal showed and what the user set apart from the catalog limit (AD-30). A limit saved so far
 * came from a model list, so it stays in `context_limit` as the catalog value.
 */
internal val MIGRATION_9_10 = Migration(9, 10) { connection ->
    connection.execSQL("ALTER TABLE `model_profile` ADD COLUMN `learned_context_limit` INTEGER")
    connection.execSQL("ALTER TABLE `model_profile` ADD COLUMN `manual_context_limit` INTEGER")
}

/** v11 adds the tool rules of projects (AD-32). No project has a rule yet, so every key asks. */
internal val MIGRATION_10_11 = Migration(10, 11) { connection ->
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `project_tool_rule` (`project_id` TEXT NOT NULL, `rule_key` TEXT NOT NULL, " +
            "`effect` TEXT NOT NULL, `created_at` INTEGER NOT NULL, PRIMARY KEY(`project_id`, `rule_key`))",
    )
}

/**
 * v12 stores the call limit and the kind of each task, so a task that waits for approval can be rebuilt after a restart (AD-22).
 * A task from before has neither, and a restart still ends it as interrupted.
 */
internal val MIGRATION_11_12 = Migration(11, 12) { connection ->
    connection.execSQL("ALTER TABLE `task` ADD COLUMN `max_llm_calls` INTEGER")
    connection.execSQL("ALTER TABLE `task` ADD COLUMN `kind` TEXT")
}

/** v13 records whether a model takes images (AD-33). No model has been asked yet, so every row is not known. */
internal val MIGRATION_12_13 = Migration(12, 13) { connection ->
    connection.execSQL("ALTER TABLE `model_profile` ADD COLUMN `supports_images` INTEGER")
}

/** v14 records the most output a model's catalog says a reply may have (AD-30). No catalog has been read for it yet, so every row is not known. */
internal val MIGRATION_13_14 = Migration(13, 14) { connection ->
    connection.execSQL("ALTER TABLE `model_profile` ADD COLUMN `max_output_tokens` INTEGER")
}

/** v15 adds the goals of projects (AD-35). No project has a goal yet. */
internal val MIGRATION_14_15 = Migration(14, 15) { connection ->
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `project_goal` (`id` TEXT NOT NULL, `project_id` TEXT NOT NULL, `conversation_id` TEXT NOT NULL, " +
            "`text` TEXT NOT NULL, `status` TEXT NOT NULL, `round` INTEGER NOT NULL, `count_from_round` INTEGER NOT NULL, " +
            "`cause` TEXT, `reason` TEXT, `created_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
    )
    connection.execSQL("CREATE INDEX IF NOT EXISTS `index_project_goal_project_id` ON `project_goal` (`project_id`)")
    connection.execSQL("CREATE INDEX IF NOT EXISTS `index_project_goal_conversation_id` ON `project_goal` (`conversation_id`)")
}

/** v16 adds the shell permission of schedules (AD-34). No stored schedule has it: only the user turns it on. */
internal val MIGRATION_15_16 = Migration(15, 16) { connection ->
    connection.execSQL("ALTER TABLE `scheduled_task` ADD COLUMN `allow_shell` INTEGER NOT NULL DEFAULT 0")
}

/**
 * v17 stores a model pick per chat, and in each task the pick it was admitted with, so a task that waits for approval keeps its
 * model after a restart (AD-22). Chats and tasks from before have none and follow the app-wide default.
 */
internal val MIGRATION_16_17 = Migration(16, 17) { connection ->
    connection.execSQL("ALTER TABLE `conversation` ADD COLUMN `model_provider_id` TEXT")
    connection.execSQL("ALTER TABLE `conversation` ADD COLUMN `model_id` TEXT")
    connection.execSQL("ALTER TABLE `task` ADD COLUMN `model_provider_id` TEXT")
    connection.execSQL("ALTER TABLE `task` ADD COLUMN `model_id` TEXT")
}

/** v18 lets a goal belong to a chat without a project (AD-35). SQLite cannot drop NOT NULL, so the table is rebuilt in the same order. */
internal val MIGRATION_17_18 = Migration(17, 18) { connection ->
    connection.execSQL("ALTER TABLE `project_goal` RENAME TO `project_goal_old`")
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `project_goal` (`id` TEXT NOT NULL, `project_id` TEXT, `conversation_id` TEXT NOT NULL, " +
            "`text` TEXT NOT NULL, `status` TEXT NOT NULL, `round` INTEGER NOT NULL, `count_from_round` INTEGER NOT NULL, " +
            "`cause` TEXT, `reason` TEXT, `created_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
    )
    // The newest goal is the one with the highest rowid, so the rows go over in that order.
    connection.execSQL(
        "INSERT INTO `project_goal` (`id`, `project_id`, `conversation_id`, `text`, `status`, `round`, `count_from_round`, `cause`, `reason`, `created_at`) " +
            "SELECT `id`, `project_id`, `conversation_id`, `text`, `status`, `round`, `count_from_round`, `cause`, `reason`, `created_at` " +
            "FROM `project_goal_old` ORDER BY rowid",
    )
    // The old table takes its indexes with it, which frees their names.
    connection.execSQL("DROP TABLE `project_goal_old`")
    connection.execSQL("CREATE INDEX IF NOT EXISTS `index_project_goal_project_id` ON `project_goal` (`project_id`)")
    connection.execSQL("CREATE INDEX IF NOT EXISTS `index_project_goal_conversation_id` ON `project_goal` (`conversation_id`)")
}

/**
 * Opens the database with a rollback journal that Room pairs with `synchronous = FULL`, not with its default WAL and
 * `synchronous = NORMAL`. After a power loss WAL with NORMAL can lose a committed `ApprovalResolved` while the approved command
 * already ran; the log would then end at the unanswered request, the card would come back, and the command could run twice.
 * Every commit is on disk before the call it allows starts, so an approved call runs at most once (AD-22).
 */
internal fun RoomDatabase.Builder<LumynoidDatabase>.withDurableCommits(): RoomDatabase.Builder<LumynoidDatabase> =
    setJournalMode(RoomDatabase.JournalMode.TRUNCATE)

internal fun RoomDatabase.Builder<LumynoidDatabase>.withLumynoidMigrations(): RoomDatabase.Builder<LumynoidDatabase> =
    addMigrations(
        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
        MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11,
        MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16,
        MIGRATION_16_17, MIGRATION_17_18,
    )
