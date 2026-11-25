package io.github.mangi.eta.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File

@Database(
    entities = [
        AgentTextChunkEntity::class,
        ConversationEntity::class,
        ConversationContextCheckpointEntity::class,
        ConversationMessageEntity::class,
        ConversationStateEntity::class,
        ProviderEntity::class,
        ProviderModelEntity::class,
        RuntimeResultEntity::class,
        RuntimeArchiveRunEntity::class,
        RuntimeArchiveEventEntity::class,
        RuntimeInFlightRunEntity::class,
        RuntimeInFlightEventEntity::class,
        SkillRegistryEntity::class,
        McpServerEntity::class,
        CharacterEntity::class,
        UserPersonaEntity::class,
        ScheduledTaskEntity::class,
        ScheduledTaskRunEntity::class,
    ],
    version = 30,
    exportSchema = false,
)
internal abstract class EtaDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun providerDao(): ProviderDao
    abstract fun runtimeRunDao(): RuntimeRunDao
    abstract fun skillDao(): SkillDao
    abstract fun mcpServerDao(): McpServerDao
    abstract fun characterDao(): CharacterDao
    abstract fun scheduledTaskDao(): ScheduledTaskDao

    companion object {
        private const val DATABASE_NAME = "eta.db"

        @Volatile
        private var instance: EtaDatabase? = null

        fun get(context: Context): EtaDatabase =
            instance ?: synchronized(this) {
                val appContext = context.applicationContext
                instance ?: run {
                    healPreV343Version26IfNeeded(appContext)
                    Room.databaseBuilder(
                        appContext,
                        EtaDatabase::class.java,
                        DATABASE_NAME,
                    )
                        .addMigrations(
                            MIGRATION_6_7,
                            MIGRATION_7_8,
                            MIGRATION_8_9,
                            MIGRATION_9_10,
                            MIGRATION_10_11,
                            MIGRATION_11_12,
                            MIGRATION_12_13,
                            MIGRATION_13_14,
                            MIGRATION_14_15,
                            MIGRATION_15_16,
                            MIGRATION_16_17,
                            MIGRATION_17_18,
                            MIGRATION_18_19,
                            MIGRATION_19_20,
                            MIGRATION_20_21,
                            MIGRATION_21_22,
                            MIGRATION_22_23,
                            MIGRATION_23_24,
                            MIGRATION_24_25,
                            MIGRATION_25_26,
                            MIGRATION_26_27,
                            MIGRATION_27_28,
                            MIGRATION_28_29,
                            MIGRATION_29_30,
                        )
                        .addCallback(object : Callback() {
                            override fun onCreate(db: SupportSQLiteDatabase) { createTextChunkCleanup(db) }
                            override fun onOpen(db: SupportSQLiteDatabase) { createTextChunkCleanup(db) }
                        })
                        .fallbackToDestructiveMigration(dropAllTables = true)
                        .build()
                        .also { instance = it }
                }
            }

        @VisibleForTesting
        internal fun closeForTests() {
            synchronized(this) {
                instance?.close()
                instance = null
            }
        }

        internal fun healPreV343Version26IfNeeded(
            context: Context,
            dbName: String = DATABASE_NAME,
        ) {
            val dbFile = context.getDatabasePath(dbName)
            if (!dbFile.exists()) return
            runCatching {
                val hasWal = File("${dbFile.path}-wal").exists()
                val openFlags = SQLiteDatabase.OPEN_READWRITE or
                    if (hasWal) SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING else 0
                val openParams = SQLiteDatabase.OpenParams.Builder()
                    .addOpenFlags(openFlags)
                    .build()
                SQLiteDatabase.openDatabase(dbFile, openParams).use { db ->
                    if (db.version != 26) return@use
                    val messageCols = tableColumns(db, "conversation_messages")
                    val modelCols = tableColumns(db, "provider_models")
                    val mcpCols = tableColumns(db, "mcp_servers")
                    val conversationCols = tableColumns(db, "conversations")
                    val providerCols = tableColumns(db, "model_providers")

                    val needsHealing =
                        (messageCols.isNotEmpty() && (
                            "cache_write_tokens" !in messageCols ||
                                "compaction_archive_id" !in messageCols
                            )) ||
                            ("max_output_tokens" in modelCols) ||
                            (mcpCols.isNotEmpty() && "transport_type" !in mcpCols) ||
                            (conversationCols.isNotEmpty() && "is_pinned" !in conversationCols) ||
                            (providerCols.isNotEmpty() && "auth_mode" !in providerCols)

                    if (needsHealing) {
                        db.version = 25
                    }
                }
            }.onFailure { error ->
                Log.w("EtaDatabase", "Pre-open v26 schema check failed", error)
            }
        }

        private fun tableColumns(db: SQLiteDatabase, table: String): Set<String> {
            val cols = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (nameIndex != -1) {
                        cols += cursor.getString(nameIndex).lowercase()
                    }
                }
            }
            return cols
        }

        internal val MIGRATION_19_20 = Migration(19, 20) { database ->
            database.execSQL("ALTER TABLE conversation_context_checkpoints ADD COLUMN journal_json TEXT NOT NULL DEFAULT ''")
            database.execSQL("ALTER TABLE runtime_inflight_runs ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'")
            database.execSQL("CREATE TABLE IF NOT EXISTS agent_text_chunks (" +
                "owner_table TEXT NOT NULL, owner_id TEXT NOT NULL, field TEXT NOT NULL, " +
                "chunk_index INTEGER NOT NULL, content TEXT NOT NULL, " +
                "PRIMARY KEY(owner_table, owner_id, field, chunk_index))")
            database.execSQL("UPDATE conversation_context_checkpoints SET journal_json = history_json")
            HistoryPayloadMigration.migrate(database)
            createTextChunkCleanup(database)
        }

        internal val MIGRATION_20_21 = Migration(20, 21) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN roleplay_json TEXT NOT NULL DEFAULT ''")
            database.execSQL("ALTER TABLE conversations ADD COLUMN revisions_json TEXT NOT NULL DEFAULT ''")
            listOf("runtime_results", "runtime_archive_runs", "runtime_inflight_runs").forEach { table ->
                database.execSQL("ALTER TABLE $table ADD COLUMN rewrite_target_message_id TEXT")
            }
            database.execSQL("CREATE TABLE IF NOT EXISTS roleplay_characters (" +
                "id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, card_json TEXT NOT NULL, " +
                "avatar_path TEXT, archived INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
            database.execSQL("CREATE TABLE IF NOT EXISTS roleplay_user_persona (" +
                "id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, description TEXT NOT NULL)")
            createTextChunkCleanup(database)
        }

        internal val MIGRATION_21_22 = Migration(21, 22) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN model_id TEXT")
        }

        internal val MIGRATION_22_23 = Migration(22, 23) { database ->
            addColumnIfMissing(database, "model_providers", "auth_mode", "TEXT NOT NULL DEFAULT 'api_key'")
            addColumnIfMissing(database, "mcp_servers", "transport_type", "TEXT NOT NULL DEFAULT 'http'")
            addColumnIfMissing(database, "mcp_servers", "command", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(database, "mcp_servers", "args_json", "TEXT NOT NULL DEFAULT '[]'")
            addColumnIfMissing(database, "mcp_servers", "stdio_environment", "TEXT NOT NULL DEFAULT 'linux'")
            addColumnIfMissing(database, "mcp_servers", "cwd", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(database, "mcp_servers", "has_env_vars", "INTEGER NOT NULL DEFAULT 0")
        }

        internal val MIGRATION_23_24 = Migration(23, 24) { database ->
            addColumnIfMissing(database, "conversations", "is_pinned", "INTEGER NOT NULL DEFAULT 0")
        }

        internal val MIGRATION_24_25 = Migration(24, 25) { database ->
            addColumnIfMissing(database, "conversation_messages", "step_count", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "llm_ms", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "tool_ms", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "ttft_ms", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "ttft_steps", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "decode_ms", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "decode_tokens", "INTEGER")
        }

        internal val MIGRATION_25_26 = Migration(25, 26) { database ->
            addColumnIfMissing(database, "conversations", "is_pinned", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(database, "conversation_messages", "step_count", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "llm_ms", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "tool_ms", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "ttft_ms", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "ttft_steps", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "decode_ms", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "decode_tokens", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "cache_write_tokens", "INTEGER")
            addColumnIfMissing(database, "conversation_messages", "compaction_archive_id", "TEXT")

            addColumnIfMissing(database, "mcp_servers", "transport_type", "TEXT NOT NULL DEFAULT 'http'")
            addColumnIfMissing(database, "mcp_servers", "command", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(database, "mcp_servers", "args_json", "TEXT NOT NULL DEFAULT '[]'")
            addColumnIfMissing(database, "mcp_servers", "stdio_environment", "TEXT NOT NULL DEFAULT 'linux'")
            addColumnIfMissing(database, "mcp_servers", "cwd", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(database, "mcp_servers", "has_env_vars", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(database, "model_providers", "auth_mode", "TEXT NOT NULL DEFAULT 'api_key'")

            dropColumnIfPresent(database, "provider_models", "max_output_tokens")
        }

        private fun hasColumn(
            database: SupportSQLiteDatabase,
            table: String,
            column: String,
        ): Boolean =
            database.query("PRAGMA table_info($table)").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                var found = false
                while (cursor.moveToNext()) {
                    if (nameIndex != -1 && cursor.getString(nameIndex).equals(column, ignoreCase = true)) {
                        found = true
                        break
                    }
                }
                found
            }

        private fun addColumnIfMissing(
            database: SupportSQLiteDatabase,
            table: String,
            column: String,
            definitionSql: String,
        ) {
            if (!hasColumn(database, table, column)) {
                database.execSQL("ALTER TABLE $table ADD COLUMN $column $definitionSql")
            }
        }

        private fun dropColumnIfPresent(
            database: SupportSQLiteDatabase,
            table: String,
            column: String,
        ) {
            if (hasColumn(database, table, column)) {
                database.execSQL("ALTER TABLE $table DROP COLUMN $column")
            }
        }

        internal val MIGRATION_26_27 = Migration(26, 27) { database ->
            addColumnIfMissing(database, "mcp_servers", "transport_type", "TEXT NOT NULL DEFAULT 'http'")
            addColumnIfMissing(database, "mcp_servers", "command", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(database, "mcp_servers", "args_json", "TEXT NOT NULL DEFAULT '[]'")
            addColumnIfMissing(database, "mcp_servers", "stdio_environment", "TEXT NOT NULL DEFAULT 'linux'")
            addColumnIfMissing(database, "mcp_servers", "cwd", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(database, "mcp_servers", "has_env_vars", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(database, "mcp_servers", "tools_truncation_reason", "TEXT")
        }

        internal val MIGRATION_27_28 = Migration(27, 28) { database ->
            addColumnIfMissing(database, "model_providers", "vertex_project", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(database, "model_providers", "vertex_location", "TEXT NOT NULL DEFAULT 'global'")
        }

        internal val MIGRATION_28_29 = Migration(28, 29) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS scheduled_tasks (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "name TEXT NOT NULL, " +
                    "prompt TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, " +
                    "trigger_kind TEXT NOT NULL, " +
                    "schedule_json TEXT NOT NULL, " +
                    "misfire_policy TEXT NOT NULL, " +
                    "misfire_window_minutes INTEGER NOT NULL, " +
                    "quiet_hours_json TEXT NOT NULL, " +
                    "delivery_mode TEXT NOT NULL, " +
                    "session_mode TEXT NOT NULL, " +
                    "dedicated_conversation_key TEXT, " +
                    "model_id TEXT, " +
                    "reasoning_effort TEXT, " +
                    "capabilities_json TEXT NOT NULL, " +
                    "timeout_seconds INTEGER NOT NULL, " +
                    "memo TEXT NOT NULL, " +
                    "memo_updated_at INTEGER NOT NULL, " +
                    "next_run_at INTEGER, " +
                    "last_run_at INTEGER, " +
                    "last_status TEXT, " +
                    "last_summary TEXT NOT NULL, " +
                    "consecutive_failures INTEGER NOT NULL, " +
                    "auto_disabled_reason TEXT, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_tasks_enabled_next_run_at " +
                    "ON scheduled_tasks (enabled, next_run_at)"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS scheduled_task_runs (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "task_id TEXT NOT NULL, " +
                    "trigger_source TEXT NOT NULL, " +
                    "scheduled_for_at INTEGER, " +
                    "started_at INTEGER NOT NULL, " +
                    "finished_at INTEGER, " +
                    "status TEXT NOT NULL, " +
                    "summary TEXT NOT NULL, " +
                    "notified INTEGER NOT NULL, " +
                    "archive_conversation_key TEXT, " +
                    "model_label TEXT NOT NULL, " +
                    "FOREIGN KEY(task_id) REFERENCES scheduled_tasks(id) ON DELETE CASCADE)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_task_id_started_at " +
                    "ON scheduled_task_runs (task_id, started_at)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_status " +
                    "ON scheduled_task_runs (status)"
            )
        }

        internal val MIGRATION_29_30 = Migration(29, 30) { database ->
            addColumnIfMissing(database, "scheduled_tasks", "show_running_notification", "INTEGER NOT NULL DEFAULT 0")
        }

        private fun createTextChunkCleanup(database: androidx.sqlite.db.SupportSQLiteDatabase) {
            mapOf("runtime_results" to "run_id", "runtime_archive_runs" to "archive_run_id",
                "runtime_inflight_runs" to "run_id", "conversation_context_checkpoints" to "conversation_id",
                "conversation_messages" to "id", "conversations" to "id",
                "mcp_servers" to "id")
                .plus(if (database.version >= 21 || database.query(
                    "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'roleplay_characters'"
                ).use { it.moveToFirst() }) mapOf("roleplay_characters" to "id", "roleplay_user_persona" to "id") else emptyMap())
                .forEach { (table, key) ->
                    database.execSQL("CREATE TRIGGER IF NOT EXISTS ${table}_text_cleanup AFTER DELETE ON $table " +
                        "BEGIN DELETE FROM agent_text_chunks WHERE owner_table = '$table' AND owner_id = OLD.$key; END")
                }
        }

        internal val MIGRATION_18_19 = Migration(18, 19) { database ->
            listOf("runtime_results", "runtime_archive_runs", "runtime_inflight_runs").forEach { table ->
                database.execSQL("ALTER TABLE $table ADD COLUMN context_snapshot_json TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE $table ADD COLUMN operation TEXT NOT NULL DEFAULT 'chat'")
            }
        }

        internal val MIGRATION_6_7 = Migration(6, 7) { database ->
            database.execSQL(
                "ALTER TABLE runtime_results ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'"
            )
            database.execSQL(
                "ALTER TABLE runtime_archive_runs ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_16_17 = Migration(16, 17) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS mcp_servers (" +
                    "id TEXT NOT NULL, " +
                    "name TEXT NOT NULL, " +
                    "url TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, " +
                    "protocol_mode TEXT NOT NULL, " +
                    "authorization_type TEXT NOT NULL, " +
                    "tools_json TEXT NOT NULL, " +
                    "enabled_tool_names_json TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "sort_order INTEGER NOT NULL, " +
                    "last_refreshed_at INTEGER, " +
                    "last_protocol_version TEXT, " +
                    "PRIMARY KEY(id))"
            )
        }

        internal val MIGRATION_17_18 = Migration(17, 18) { database ->
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN tools_expire_at INTEGER")
        }

        internal val MIGRATION_7_8 = Migration(7, 8) { database ->
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN " +
                    "applied_runtime_run_ids_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_8_9 = Migration(8, 9) { database ->
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN source TEXT NOT NULL DEFAULT 'manual'"
            )
            database.execSQL(
                "UPDATE provider_models SET source = 'catalog' WHERE is_built_in = 1"
            )
            // 旧版“添加自定义模型”会在打开编辑框时提前落下一条空记录。
            database.execSQL("DELETE FROM provider_models WHERE TRIM(model_id) = ''")
            // 只清理由旧版“新建对话”产生、且用户从未真正使用或命名过的占位记录。
            database.execSQL(
                "DELETE FROM conversations " +
                    "WHERE title = '新对话' " +
                    "AND TRIM(history_json) = '[]' " +
                    "AND TRIM(applied_runtime_run_ids_json) = '[]' " +
                    "AND NOT EXISTS (" +
                    "SELECT 1 FROM conversation_messages " +
                    "WHERE conversation_messages.conversation_id = conversations.id)"
            )
            database.execSQL(
                "DELETE FROM conversation_state WHERE selected_conversation_id NOT IN " +
                    "(SELECT id FROM conversations)"
            )
        }

        internal val MIGRATION_9_10 = Migration(9, 10) { database ->
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN " +
                    "reasoning_effort TEXT NOT NULL DEFAULT 'default'"
            )
            database.execSQL(
                "UPDATE conversations SET reasoning_effort = " +
                    "CASE WHEN thinking_enabled = 1 THEN 'default' ELSE 'off' END"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN " +
                    "reasoning_capabilities_json TEXT NOT NULL DEFAULT 'null'"
            )
        }

        internal val MIGRATION_10_11 = Migration(10, 11) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS conversation_context_checkpoints (" +
                    "conversation_id TEXT NOT NULL, " +
                    "history_json TEXT NOT NULL, " +
                    "PRIMARY KEY(conversation_id), " +
                    "FOREIGN KEY(conversation_id) REFERENCES conversations(id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            database.execSQL(
                "INSERT INTO conversation_context_checkpoints (conversation_id, history_json) " +
                    "SELECT id, history_json FROM conversations"
            )
            // SQL 内搬移完整正文；后续分块迁移负责行大小，不能因旧字段过大丢弃历史。
            database.execSQL("UPDATE conversations SET history_json = '[]'")
        }

        internal val MIGRATION_11_12 = Migration(11, 12) { database ->
            database.execSQL(
                "ALTER TABLE conversation_messages ADD COLUMN " +
                    "is_edited INTEGER NOT NULL DEFAULT 0"
            )
        }

        internal val MIGRATION_12_13 = Migration(12, 13) { database ->
            database.execSQL(
                "ALTER TABLE model_providers ADD COLUMN " +
                    "hosted_web_search_enabled INTEGER NOT NULL DEFAULT 0"
            )
        }

        internal val MIGRATION_13_14 = Migration(13, 14) { database ->
            database.execSQL(
                "ALTER TABLE runtime_archive_runs ADD COLUMN " +
                    "user_image_previews_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_14_15 = Migration(14, 15) { database ->
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN context_window_override INTEGER"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN reasoning_override INTEGER"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN " +
                    "reasoning_capabilities_override_json TEXT NOT NULL DEFAULT 'null'"
            )
        }

        internal val MIGRATION_15_16 = Migration(15, 16) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS runtime_inflight_runs (" +
                    "run_id TEXT NOT NULL, " +
                    "owner_instance_id TEXT NOT NULL, " +
                    "handoff_id TEXT NOT NULL, " +
                    "handoff_source TEXT NOT NULL, " +
                    "handoff_payload TEXT NOT NULL, " +
                    "dismiss_entry_surface INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(run_id))"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS runtime_inflight_events (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "run_id TEXT NOT NULL, " +
                    "sort_index INTEGER NOT NULL, " +
                    "event_json TEXT NOT NULL, " +
                    "FOREIGN KEY(run_id) REFERENCES runtime_inflight_runs(run_id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_runtime_inflight_events_run_id " +
                    "ON runtime_inflight_events(run_id)"
            )
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS " +
                    "index_runtime_inflight_events_run_id_sort_index " +
                    "ON runtime_inflight_events(run_id, sort_index)"
            )
        }
    }
}
