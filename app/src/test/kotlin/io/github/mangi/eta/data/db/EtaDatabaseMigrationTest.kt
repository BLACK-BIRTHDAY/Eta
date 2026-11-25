package io.github.mangi.eta.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import io.github.mangi.eta.data.model.ModelSource
import io.github.mangi.eta.data.model.ProviderAuthModes
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EtaDatabaseMigrationTest {
    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
    }

    @After
    fun tearDown() {
        EtaDatabase.closeForTests()
    }

    @Test
    fun healingPreV343LocalVersion26PreservesDataAndRevalidatesSchema() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.deleteDatabase("eta.db")
        createPreV343LocalVersion26Database(context, "eta.db")

        val database = EtaDatabase.get(context)
        try {
            val conversations = runBlocking(Dispatchers.IO) {
                database.conversationDao().conversations()
            }
            val messages = runBlocking(Dispatchers.IO) {
                database.conversationDao().messages()
            }
            val providers = runBlocking(Dispatchers.IO) {
                database.providerDao().providers()
            }
            val mcpServers = runBlocking(Dispatchers.IO) {
                database.mcpServerDao().servers()
            }

            assertEquals(listOf("conv-local-26"), conversations.map { it.id })
            assertEquals("本地 v26 对话", conversations.single().title)
            assertEquals(true, conversations.single().isPinned)

            assertEquals(listOf("msg-local-26"), messages.map { it.id })
            assertEquals("保留本地消息", messages.single().content)
            assertEquals(3, messages.single().stepCount)
            assertEquals(420L, messages.single().llmMs)
            assertNull(messages.single().cacheWriteTokens)
            assertNull(messages.single().compactionArchiveId)

            assertEquals(listOf("prov-local-26"), providers.map { it.provider.id })
            assertEquals(ProviderAuthModes.OPENAI_CHATGPT, providers.single().provider.authMode)
            assertEquals(listOf("model-local-26"), providers.single().models.map { it.id })

            assertEquals(listOf("mcp-local-26"), mcpServers.map { it.id })
            assertEquals("stdio", mcpServers.single().transportType)
            assertEquals("npx", mcpServers.single().command)

            val db = database.openHelper.readableDatabase
            assertEquals(30, db.version)
            assertFalse(tableColumns(db, "provider_models").contains("max_output_tokens"))
            assertTrue(tableColumns(db, "conversation_messages").contains("cache_write_tokens"))
            assertTrue(tableColumns(db, "conversation_messages").contains("compaction_archive_id"))
            assertTrue(tableColumns(db, "mcp_servers").contains("tools_truncation_reason"))
            assertTrue(tableColumns(db, "model_providers").containsAll(listOf("vertex_project", "vertex_location")))
            assertTrue(tableColumns(db, "scheduled_tasks").contains("show_running_notification"))

            val masterHash = db.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
                check(cursor.moveToFirst())
                cursor.getString(0)
            }
            assertFalse(masterHash == "legacy-pre-v343-stale-hash")
        } finally {
            EtaDatabase.closeForTests()
            context.deleteDatabase("eta.db")
        }
    }

    @Test
    fun healingPreV343WalVersion26PreservesUncheckpointedRowsAndRevalidatesSchema() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.deleteDatabase("eta.db")
        val dbFile = context.getDatabasePath("eta.db")
        dbFile.parentFile?.mkdirs()

        // Create pre-v3.4.3 v26 database explicitly in WAL mode and keep uncheckpointed rows in -wal
        val walOpenParams = SQLiteDatabase.OpenParams.Builder()
            .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
            .build()
        val rawDb = SQLiteDatabase.openDatabase(dbFile, walOpenParams)
        rawDb.rawQuery("PRAGMA journal_mode", null).use { cursor ->
            check(cursor.moveToFirst())
            assertEquals("wal", cursor.getString(0).lowercase())
        }
        rawDb.beginTransaction()
        try {
            PRE_V343_LOCAL_V26_SCHEMA.forEach(rawDb::execSQL)
            rawDb.version = 26
            rawDb.setTransactionSuccessful()
        } finally {
            rawDb.endTransaction()
        }
        // Flush schema to main db, disable auto-checkpoint, then insert all data rows into -wal only
        rawDb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        rawDb.rawQuery("PRAGMA wal_autocheckpoint = 0", null).use { it.moveToFirst() }
        rawDb.beginTransaction()
        try {
            insertPreV343Fixtures { sql -> rawDb.execSQL(sql) }
            rawDb.setTransactionSuccessful()
        } finally {
            rawDb.endTransaction()
        }
        val walFile = File("${dbFile.path}-wal")
        assertTrue("WAL file should exist and hold uncheckpointed rows", walFile.exists() && walFile.length() > 0L)

        // Snapshot db + -wal (+ -shm if present) while rawDb is still open (uncheckpointed),
        // then close rawDb cleanly and restore the uncheckpointed snapshot to simulate an app restart
        // where pre-v3.4.3 -wal frames remain on disk when EtaDatabase.get(context) runs.
        val dbBytes = dbFile.readBytes()
        val walBytes = walFile.readBytes()
        val shmFile = File("${dbFile.path}-shm")
        val shmBytes = if (shmFile.exists()) shmFile.readBytes() else null
        rawDb.close()
        dbFile.writeBytes(dbBytes)
        walFile.writeBytes(walBytes)
        if (shmBytes != null) shmFile.writeBytes(shmBytes)
        assertTrue("WAL file should exist on disk before healing", walFile.exists() && walFile.length() > 0L)

        val database = EtaDatabase.get(context)
        try {
            val conversations = runBlocking(Dispatchers.IO) {
                database.conversationDao().conversations()
            }
            val messages = runBlocking(Dispatchers.IO) {
                database.conversationDao().messages()
            }
            val providers = runBlocking(Dispatchers.IO) {
                database.providerDao().providers()
            }
            val mcpServers = runBlocking(Dispatchers.IO) {
                database.mcpServerDao().servers()
            }

            assertEquals(listOf("conv-local-26"), conversations.map { it.id })
            assertEquals("本地 v26 对话", conversations.single().title)
            assertEquals(true, conversations.single().isPinned)

            assertEquals(listOf("msg-local-26"), messages.map { it.id })
            assertEquals("保留本地消息", messages.single().content)
            assertEquals(3, messages.single().stepCount)
            assertEquals(420L, messages.single().llmMs)
            assertNull(messages.single().cacheWriteTokens)
            assertNull(messages.single().compactionArchiveId)

            assertEquals(listOf("prov-local-26"), providers.map { it.provider.id })
            assertEquals(ProviderAuthModes.OPENAI_CHATGPT, providers.single().provider.authMode)
            assertEquals(listOf("model-local-26"), providers.single().models.map { it.id })

            assertEquals(listOf("mcp-local-26"), mcpServers.map { it.id })
            assertEquals("stdio", mcpServers.single().transportType)
            assertEquals("npx", mcpServers.single().command)

            val db = database.openHelper.readableDatabase
            assertEquals(30, db.version)
            assertFalse(tableColumns(db, "provider_models").contains("max_output_tokens"))
            assertTrue(tableColumns(db, "conversation_messages").contains("cache_write_tokens"))
            assertTrue(tableColumns(db, "conversation_messages").contains("compaction_archive_id"))
            assertTrue(tableColumns(db, "mcp_servers").contains("tools_truncation_reason"))
            assertTrue(tableColumns(db, "model_providers").containsAll(listOf("vertex_project", "vertex_location")))
            assertTrue(tableColumns(db, "scheduled_tasks").contains("show_running_notification"))

            val masterHash = db.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use { cursor ->
                check(cursor.moveToFirst())
                cursor.getString(0)
            }
            assertFalse(masterHash == "legacy-pre-v343-stale-hash")
        } finally {
            EtaDatabase.closeForTests()
            context.deleteDatabase("eta.db")
        }
    }

    @Test
    fun healingHelperIsNoOpForAlreadyUpgradedV343Version26() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.deleteDatabase("eta.db")

        val initialDb = EtaDatabase.get(context)
        val initialHash = try {
            runBlocking(Dispatchers.IO) {
                initialDb.conversationDao().insertConversations(
                    listOf(
                        ConversationEntity(
                            id = "conv-v343",
                            title = "已升级对话",
                            thinkingEnabled = false,
                            createdAt = 10L,
                            updatedAt = 20L,
                        )
                    )
                )
            }
            initialDb.openHelper.readableDatabase
                .query("SELECT identity_hash FROM room_master_table WHERE id = 42")
                .use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getString(0)
                }
        } finally {
            EtaDatabase.closeForTests()
        }

        EtaDatabase.healPreV343Version26IfNeeded(context, "eta.db")

        SQLiteDatabase.openDatabase(
            context.getDatabasePath("eta.db").path,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use { rawDb ->
            assertEquals(30, rawDb.version)
        }

        val reopenedDb = EtaDatabase.get(context)
        try {
            val conversations = runBlocking(Dispatchers.IO) {
                reopenedDb.conversationDao().conversations()
            }
            assertEquals(listOf("conv-v343"), conversations.map { it.id })
            val reopenedHash = reopenedDb.openHelper.readableDatabase
                .query("SELECT identity_hash FROM room_master_table WHERE id = 42")
                .use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getString(0)
                }
            assertEquals(initialHash, reopenedHash)
        } finally {
            EtaDatabase.closeForTests()
            context.deleteDatabase("eta.db")
        }
    }

    @Test
    fun migration6To26PreservesDataAndMovesCompleteConversationContext() {
        val context = RuntimeEnvironment.getApplication() as Context
        val databaseName = "migration-${UUID.randomUUID()}.db"
        createVersion6Database(context, databaseName)

        val migration16To17WithMcpData = Migration(16, 17) { database ->
            EtaDatabase.MIGRATION_16_17.migrate(database)
            database.execSQL(
                "INSERT INTO mcp_servers (id, name, url, enabled, protocol_mode, " +
                    "authorization_type, tools_json, enabled_tool_names_json, created_at, " +
                    "sort_order, last_refreshed_at, last_protocol_version) VALUES " +
                    "('mcp-1', 'MCP', 'http://127.0.0.1:8787/mcp', 1, 'auto', 'none', " +
                    "'[]', '[]', 1, 0, 2, '2026-07-28')"
            )
        }

        val database = Room.databaseBuilder(context, EtaDatabase::class.java, databaseName)
            .addMigrations(
                EtaDatabase.MIGRATION_6_7,
                EtaDatabase.MIGRATION_7_8,
                EtaDatabase.MIGRATION_8_9,
                EtaDatabase.MIGRATION_9_10,
                EtaDatabase.MIGRATION_10_11,
                EtaDatabase.MIGRATION_11_12,
                EtaDatabase.MIGRATION_12_13,
                EtaDatabase.MIGRATION_13_14,
                EtaDatabase.MIGRATION_14_15,
                EtaDatabase.MIGRATION_15_16,
                migration16To17WithMcpData,
                EtaDatabase.MIGRATION_17_18,
                EtaDatabase.MIGRATION_18_19,
                EtaDatabase.MIGRATION_19_20,
                EtaDatabase.MIGRATION_20_21,
                EtaDatabase.MIGRATION_21_22,
                EtaDatabase.MIGRATION_22_23,
                EtaDatabase.MIGRATION_23_24,
                EtaDatabase.MIGRATION_24_25,
                EtaDatabase.MIGRATION_25_26,
                EtaDatabase.MIGRATION_26_27,
                EtaDatabase.MIGRATION_27_28,
                EtaDatabase.MIGRATION_28_29,
                EtaDatabase.MIGRATION_29_30,
            )
            .build()
        try {
            val result = runBlocking(Dispatchers.IO) {
                database.runtimeRunDao().runtimeResults().single()
            }
            assertEquals("", result.contextSnapshotJson)
            assertEquals("chat", result.operation)
            val archive = runBlocking(Dispatchers.IO) {
                database.runtimeRunDao().archivedRuns().single().run
            }
            val conversations = runBlocking(Dispatchers.IO) {
                database.conversationDao().conversations()
            }
            val retainedCheckpoint = runBlocking(Dispatchers.IO) {
                database.conversationDao().contextCheckpoint("conv-1")
            }
            val oversizedCheckpoint = runBlocking(Dispatchers.IO) {
                database.conversationDao().contextCheckpoint("conv-oversized")
            }
            val clearedLegacyHistory = database.openHelper.readableDatabase
                .query("SELECT history_json FROM conversations WHERE id = 'conv-oversized'")
                .use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getString(0)
                }
            val provider = runBlocking(Dispatchers.IO) {
                database.providerDao().providerById("provider-1")!!.toDomain()
            }
            val migratedMessage = runBlocking(Dispatchers.IO) {
                database.conversationDao().messages().single()
            }
            val inFlightRuns = runBlocking(Dispatchers.IO) {
                database.runtimeRunDao().inFlightRuns()
            }
            val mcpServers = runBlocking(Dispatchers.IO) {
                database.mcpServerDao().servers()
            }

            assertEquals("保留的结果", result.content)
            assertEquals("[]", result.transcriptJson)
            assertEquals("保留的归档", archive.content)
            assertEquals("[]", archive.transcriptJson)
            assertEquals("[]", archive.userImagePreviewsJson)
            assertEquals(
                setOf("conv-1", "conv-enabled", "conv-custom-empty", "conv-oversized"),
                conversations.mapTo(mutableSetOf()) { it.id },
            )
            assertEquals(
                "[{\"role\":\"user\",\"content\":\"保留上下文\"}]",
                retainedCheckpoint?.historyJson,
            )
            assertEquals("[\"${"x".repeat(140_000)}\"]", oversizedCheckpoint?.historyJson)
            assertEquals(oversizedCheckpoint?.historyJson, oversizedCheckpoint?.journalJson)
            assertEquals("[]", clearedLegacyHistory)
            assertEquals("[]", conversations.first { it.id == "conv-1" }.appliedRuntimeRunIdsJson)
            assertEquals("", conversations.first { it.id == "conv-1" }.roleplayJson)
            assertEquals("", conversations.first { it.id == "conv-1" }.revisionsJson)
            assertEquals(emptyList<CharacterEntity>(), runBlocking(Dispatchers.IO) { database.characterDao().characters() })
            assertEquals("off", conversations.first { it.id == "conv-1" }.reasoningEffort)
            assertEquals(null, conversations.first { it.id == "conv-1" }.modelId)
            assertEquals(false, conversations.first { it.id == "conv-1" }.isPinned)
            assertEquals("default", conversations.first { it.id == "conv-enabled" }.reasoningEffort)
            assertEquals(null, runBlocking(Dispatchers.IO) { database.conversationDao().state() })
            assertEquals(listOf("built-in", "manual"), provider.models.map { it.modelId })
            assertEquals(false, provider.hostedWebSearchEnabled)
            assertEquals(ProviderAuthModes.API_KEY, provider.authMode)
            assertEquals("fixture-existing-api-key", provider.apiKey)
            assertEquals(false, migratedMessage.isEdited)
            assertEquals(null, migratedMessage.stepCount)
            assertEquals(null, migratedMessage.llmMs)
            assertEquals(null, migratedMessage.toolMs)
            assertEquals(null, migratedMessage.ttftMs)
            assertEquals(null, migratedMessage.ttftSteps)
            assertEquals(null, migratedMessage.decodeMs)
            assertEquals(null, migratedMessage.decodeTokens)
            assertEquals(emptyList<RuntimeInFlightRunWithEvents>(), inFlightRuns)
            assertEquals(listOf("mcp-1"), mcpServers.map { it.id })
            assertEquals(null, mcpServers.single().toolsExpireAt)
            assertEquals("http", mcpServers.single().transportType)
            assertEquals("", mcpServers.single().command)
            assertEquals("[]", mcpServers.single().argsJson)
            assertEquals("linux", mcpServers.single().stdioEnvironment)
            assertEquals(false, mcpServers.single().hasEnvVars)
            assertEquals(null, mcpServers.single().toolsTruncationReason)

            // 验证超大 MCP 工具目录通过分块表存储与恢复，且删除服务器后触发器自动清理分块。
            val hugeToolsJson = "[\"${"x".repeat(40_000)}\"]"
            runBlocking(Dispatchers.IO) {
                database.mcpServerDao().insert(
                    mcpServers.single().copy(
                        id = "mcp-oversized",
                        toolsJson = hugeToolsJson,
                        toolsTruncationReason = "tool_limit",
                    ),
                )
                val restored = database.mcpServerDao().serverById("mcp-oversized")!!
                assertEquals(hugeToolsJson, restored.toolsJson)
                assertEquals("tool_limit", restored.toolsTruncationReason)
                assertEquals(1, database.mcpServerDao().delete("mcp-oversized"))
                assertEquals(
                    0,
                    database.mcpServerDao().textChunks("mcp_servers", "mcp-oversized", "tools", 10, 0).size,
                )

                // 验证 replaceAll 通过分块写入并能在再次替换时自动清理旧分块。
                database.mcpServerDao().replaceAll(
                    listOf(
                        mcpServers.single().copy(
                            id = "mcp-replace-oversized",
                            toolsJson = hugeToolsJson,
                            toolsTruncationReason = "size_limit",
                        ),
                    ),
                )
                val replaced = database.mcpServerDao().serverById("mcp-replace-oversized")!!
                assertEquals(hugeToolsJson, replaced.toolsJson)
                assertTrue(
                    database.mcpServerDao().textChunks("mcp_servers", "mcp-replace-oversized", "tools", 10, 0).isNotEmpty(),
                )
                database.mcpServerDao().replaceAll(emptyList())
                assertEquals(
                    0,
                    database.mcpServerDao().textChunks("mcp_servers", "mcp-replace-oversized", "tools", 10, 0).size,
                )
            }
            assertEquals(null, provider.models.first().contextWindowOverride)
            assertEquals(null, provider.models.first().reasoningOverride)
            assertEquals(null, provider.models.first().reasoningCapabilitiesOverride)
            assertEquals(
                listOf(ModelSource.CATALOG, ModelSource.MANUAL),
                provider.models.map { it.source },
            )
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun migration25To26AddsPinnedAndTelemetryColumnsIdempotently() {
        val context = RuntimeEnvironment.getApplication() as Context
        val databaseName = "migration-25-26-${UUID.randomUUID()}.db"
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(databaseName)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(25) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE conversations (" +
                                "id TEXT NOT NULL PRIMARY KEY, " +
                                "title TEXT NOT NULL, " +
                                "thinking_enabled INTEGER NOT NULL DEFAULT 0, " +
                                "history_json TEXT NOT NULL DEFAULT '[]', " +
                                "created_at INTEGER NOT NULL, " +
                                "updated_at INTEGER NOT NULL, " +
                                "applied_runtime_run_ids_json TEXT NOT NULL DEFAULT '[]', " +
                                "reasoning_effort TEXT NOT NULL DEFAULT 'default', " +
                                "roleplay_json TEXT NOT NULL DEFAULT '', " +
                                "revisions_json TEXT NOT NULL DEFAULT '', " +
                                "model_id TEXT)"
                        )
                        db.execSQL(
                            "CREATE TABLE conversation_messages (" +
                                "id TEXT NOT NULL PRIMARY KEY, " +
                                "conversation_id TEXT NOT NULL, " +
                                "sort_index INTEGER NOT NULL, " +
                                "type TEXT NOT NULL, " +
                                "content TEXT NOT NULL, " +
                                "images_json TEXT NOT NULL DEFAULT '[]', " +
                                "is_edited INTEGER NOT NULL DEFAULT 0, " +
                                "render_markdown INTEGER, " +
                                "context_tokens INTEGER, " +
                                "input_tokens INTEGER, " +
                                "output_tokens INTEGER, " +
                                "reasoning_tokens INTEGER, " +
                                "cached_tokens INTEGER, " +
                                "elapsed_seconds INTEGER, " +
                                "tool_name TEXT, " +
                                "tool_status TEXT, " +
                                "arguments_summary TEXT, " +
                                "result_summary TEXT, " +
                                "image_count INTEGER NOT NULL DEFAULT 0, " +
                                "tools_json TEXT NOT NULL DEFAULT '[]')"
                        )
                        db.execSQL(
                            "CREATE TABLE mcp_servers (" +
                                "id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, url TEXT NOT NULL, " +
                                "enabled INTEGER NOT NULL, protocol_mode TEXT NOT NULL, authorization_type TEXT NOT NULL, " +
                                "tools_json TEXT NOT NULL, enabled_tool_names_json TEXT NOT NULL, created_at INTEGER NOT NULL, " +
                                "sort_order INTEGER NOT NULL, last_refreshed_at INTEGER, last_protocol_version TEXT, " +
                                "tools_expire_at INTEGER)"
                        )
                        db.execSQL(
                            "CREATE TABLE provider_models (" +
                                "id TEXT NOT NULL PRIMARY KEY, provider_id TEXT NOT NULL, model_id TEXT NOT NULL, " +
                                "display_name TEXT NOT NULL, is_enabled INTEGER NOT NULL, is_built_in INTEGER NOT NULL, " +
                                "sort_order INTEGER NOT NULL, owned_by TEXT, context_window INTEGER, " +
                                "input_modalities_json TEXT NOT NULL, output_modalities_json TEXT NOT NULL, " +
                                "attachment INTEGER, tool_call INTEGER, reasoning INTEGER, structured_output INTEGER, " +
                                "supports_temperature INTEGER, custom_headers_json TEXT NOT NULL, custom_body_json TEXT NOT NULL, " +
                                "created_at INTEGER NOT NULL, source TEXT NOT NULL DEFAULT 'manual', " +
                                "reasoning_capabilities_json TEXT NOT NULL DEFAULT 'null', context_window_override INTEGER, " +
                                "reasoning_override INTEGER, reasoning_capabilities_override_json TEXT NOT NULL DEFAULT 'null')"
                        )
                        db.execSQL(
                            "CREATE TABLE model_providers (" +
                                "id TEXT NOT NULL PRIMARY KEY, type TEXT NOT NULL, name TEXT NOT NULL, " +
                                "base_url TEXT NOT NULL, api_key TEXT NOT NULL, is_enabled INTEGER NOT NULL, " +
                                "is_built_in INTEGER NOT NULL, sort_order INTEGER NOT NULL, system_prompt TEXT, " +
                                "custom_headers_json TEXT NOT NULL, custom_body_json TEXT NOT NULL, created_at INTEGER NOT NULL, " +
                                "endpoint_mode TEXT NOT NULL, anthropic_version TEXT NOT NULL, hosted_web_search_enabled INTEGER NOT NULL DEFAULT 0)"
                        )
                        db.execSQL(
                            "INSERT INTO conversations (id, title, created_at, updated_at) " +
                                "VALUES ('c-1', '测试对话', 100, 100)"
                        )
                        db.execSQL(
                            "INSERT INTO conversation_messages (id, conversation_id, sort_index, type, content) " +
                                "VALUES ('m-1', 'c-1', 0, 'user', 'hello')"
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }
            )
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(configuration)
        val db = helper.writableDatabase

        EtaDatabase.MIGRATION_25_26.migrate(db)

        db.query("SELECT is_pinned FROM conversations WHERE id = 'c-1'").use { cursor ->
            check(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }

        db.query("SELECT step_count, llm_ms, tool_ms, ttft_ms, ttft_steps, decode_ms, decode_tokens, cache_write_tokens, compaction_archive_id FROM conversation_messages WHERE id = 'm-1'").use { cursor ->
            check(cursor.moveToFirst())
            assertEquals(true, cursor.isNull(0))
            assertEquals(true, cursor.isNull(1))
            assertEquals(true, cursor.isNull(2))
            assertEquals(true, cursor.isNull(3))
            assertEquals(true, cursor.isNull(4))
            assertEquals(true, cursor.isNull(5))
            assertEquals(true, cursor.isNull(6))
            assertEquals(true, cursor.isNull(7))
            assertEquals(true, cursor.isNull(8))
        }

        db.query("PRAGMA table_info(mcp_servers)").use { cursor ->
            val cols = mutableSetOf<String>()
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                cols += cursor.getString(nameIdx)
            }
            assertEquals(true, cols.contains("transport_type"))
            assertEquals(true, cols.contains("command"))
            assertEquals(true, cols.contains("args_json"))
            assertEquals(true, cols.contains("stdio_environment"))
            assertEquals(true, cols.contains("cwd"))
            assertEquals(true, cols.contains("has_env_vars"))
        }

        db.query("PRAGMA table_info(model_providers)").use { cursor ->
            val cols = mutableSetOf<String>()
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                cols += cursor.getString(nameIdx)
            }
            assertEquals(true, cols.contains("auth_mode"))
        }

        EtaDatabase.MIGRATION_25_26.migrate(db)

        helper.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun stockUpstreamVersion26MigratesToVersion30AddingStdioAndV4Columns() {
        val context = RuntimeEnvironment.getApplication() as Context
        val databaseName = "stock-26-30.db"
        context.deleteDatabase(databaseName)
        createCustomVersion26Database(context, databaseName, includeStdioColumns = false)

        val database = Room.databaseBuilder(context, EtaDatabase::class.java, databaseName)
            .addMigrations(
                EtaDatabase.MIGRATION_26_27,
                EtaDatabase.MIGRATION_27_28,
                EtaDatabase.MIGRATION_28_29,
                EtaDatabase.MIGRATION_29_30,
            )
            .build()
        try {
            val mcpServers = runBlocking(Dispatchers.IO) { database.mcpServerDao().servers() }
            val providers = runBlocking(Dispatchers.IO) { database.providerDao().providers() }
            val conversations = runBlocking(Dispatchers.IO) { database.conversationDao().conversations() }

            assertEquals(listOf("conv-v26"), conversations.map { it.id })
            assertEquals(listOf("prov-v26"), providers.map { it.provider.id })
            assertEquals("", providers.single().provider.vertexProject)
            assertEquals("global", providers.single().provider.vertexLocation)

            assertEquals(listOf("mcp-stock-26"), mcpServers.map { it.id })
            val server = mcpServers.single()
            assertEquals("http", server.transportType)
            assertEquals("", server.command)
            assertEquals("[]", server.argsJson)
            assertEquals("linux", server.stdioEnvironment)
            assertEquals("", server.cwd)
            assertFalse(server.hasEnvVars)
            assertNull(server.toolsTruncationReason)

            val db = database.openHelper.readableDatabase
            assertEquals(30, db.version)
            assertTrue(tableColumns(db, "scheduled_tasks").contains("show_running_notification"))
            assertTrue(tableColumns(db, "scheduled_task_runs").contains("task_id"))
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun healthyForkVersion26BypassesHealingAndMigratesToVersion30() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.deleteDatabase("eta.db")
        createCustomVersion26Database(context, "eta.db", includeStdioColumns = true)

        EtaDatabase.healPreV343Version26IfNeeded(context, "eta.db")
        SQLiteDatabase.openDatabase(
            context.getDatabasePath("eta.db").path,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use { rawDb ->
            assertEquals(26, rawDb.version)
        }

        val database = EtaDatabase.get(context)
        try {
            val mcpServers = runBlocking(Dispatchers.IO) { database.mcpServerDao().servers() }
            val providers = runBlocking(Dispatchers.IO) { database.providerDao().providers() }
            val conversations = runBlocking(Dispatchers.IO) { database.conversationDao().conversations() }

            assertEquals(listOf("conv-v26"), conversations.map { it.id })
            assertEquals(listOf("prov-v26"), providers.map { it.provider.id })
            assertEquals("", providers.single().provider.vertexProject)
            assertEquals("global", providers.single().provider.vertexLocation)

            assertEquals(listOf("mcp-fork-26"), mcpServers.map { it.id })
            val server = mcpServers.single()
            assertEquals("stdio", server.transportType)
            assertEquals("uvx", server.command)
            assertEquals("""["server"]""", server.argsJson)
            assertEquals("linux", server.stdioEnvironment)
            assertEquals("/work", server.cwd)
            assertTrue(server.hasEnvVars)
            assertNull(server.toolsTruncationReason)

            val db = database.openHelper.readableDatabase
            assertEquals(30, db.version)
            assertTrue(tableColumns(db, "mcp_servers").contains("tools_truncation_reason"))
            assertTrue(tableColumns(db, "model_providers").containsAll(listOf("vertex_project", "vertex_location")))
            assertTrue(tableColumns(db, "scheduled_tasks").contains("show_running_notification"))
        } finally {
            EtaDatabase.closeForTests()
            context.deleteDatabase("eta.db")
        }
    }

    private fun createCustomVersion26Database(
        context: Context,
        databaseName: String,
        includeStdioColumns: Boolean,
    ) {
        val schema = PRE_V343_LOCAL_V26_SCHEMA.map { sql ->
            when {
                sql.startsWith("CREATE TABLE conversation_messages ") -> sql.replace(
                    ", PRIMARY KEY(id), FOREIGN KEY(conversation_id)",
                    ", cache_write_tokens INTEGER, compaction_archive_id TEXT, PRIMARY KEY(id), FOREIGN KEY(conversation_id)",
                )
                sql.startsWith("CREATE TABLE provider_models ") -> sql.replace(
                    "max_output_tokens INTEGER, ",
                    "",
                )
                !includeStdioColumns && sql.startsWith("CREATE TABLE mcp_servers ") -> sql.replace(
                    ", transport_type TEXT NOT NULL DEFAULT 'http', command TEXT NOT NULL DEFAULT '', " +
                        "args_json TEXT NOT NULL DEFAULT '[]', stdio_environment TEXT NOT NULL DEFAULT 'linux', " +
                        "cwd TEXT NOT NULL DEFAULT '', has_env_vars INTEGER NOT NULL DEFAULT 0",
                    "",
                )
                else -> sql
            }
        }
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(databaseName)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(26) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        schema.forEach(db::execSQL)
                        db.execSQL(
                            "INSERT INTO conversations " +
                                "(id, title, thinking_enabled, reasoning_effort, history_json, " +
                                "applied_runtime_run_ids_json, roleplay_json, revisions_json, " +
                                "created_at, updated_at, model_id, is_pinned) " +
                                "VALUES ('conv-v26', 'v26 对话', 0, 'default', '[]', '[]', '', '', 100, 200, NULL, 0)"
                        )
                        db.execSQL(
                            "INSERT INTO model_providers " +
                                "(id, type, name, base_url, api_key, is_enabled, is_built_in, sort_order, " +
                                "system_prompt, custom_headers_json, custom_body_json, created_at, endpoint_mode, " +
                                "hosted_web_search_enabled, anthropic_version, auth_mode) " +
                                "VALUES ('prov-v26', 'gemini', 'Gemini', 'https://generativelanguage.googleapis.com/v1beta', '', 1, 1, 0, " +
                                "NULL, '[]', '[]', 1, 'ai_studio', 0, '2023-06-01', 'api_key')"
                        )
                        if (includeStdioColumns) {
                            db.execSQL(
                                "INSERT INTO mcp_servers " +
                                    "(id, name, url, enabled, protocol_mode, authorization_type, tools_json, " +
                                    "enabled_tool_names_json, created_at, sort_order, last_refreshed_at, " +
                                    "last_protocol_version, tools_expire_at, transport_type, command, args_json, " +
                                    "stdio_environment, cwd, has_env_vars) " +
                                    "VALUES ('mcp-fork-26', 'Fork MCP', '', 1, 'auto', 'none', '[]', '[]', " +
                                    "1, 0, NULL, NULL, NULL, 'stdio', 'uvx', '[\"server\"]', 'linux', '/work', 1)"
                            )
                        } else {
                            db.execSQL(
                                "INSERT INTO mcp_servers " +
                                    "(id, name, url, enabled, protocol_mode, authorization_type, tools_json, " +
                                    "enabled_tool_names_json, created_at, sort_order, last_refreshed_at, " +
                                    "last_protocol_version, tools_expire_at) " +
                                    "VALUES ('mcp-stock-26', 'Stock MCP', 'https://example.com/mcp', 1, 'auto', 'none', '[]', '[]', " +
                                    "1, 0, NULL, NULL, NULL)"
                            )
                        }
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }
            )
            .build()

        FrameworkSQLiteOpenHelperFactory()
            .create(configuration)
            .also { helper ->
                helper.writableDatabase
                helper.close()
            }
    }

    private fun createPreV343LocalVersion26Database(
        context: Context,
        databaseName: String,
    ) {
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(databaseName)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(26) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        PRE_V343_LOCAL_V26_SCHEMA.forEach(db::execSQL)
                        insertPreV343Fixtures(db::execSQL)
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }
            )
            .build()

        FrameworkSQLiteOpenHelperFactory()
            .create(configuration)
            .also { helper ->
                helper.writableDatabase
                helper.close()
            }
    }

    private fun insertPreV343Fixtures(execSql: (String) -> Unit) {
        execSql(
            "INSERT INTO conversations " +
                "(id, title, thinking_enabled, reasoning_effort, history_json, " +
                "applied_runtime_run_ids_json, roleplay_json, revisions_json, " +
                "created_at, updated_at, model_id, is_pinned) " +
                "VALUES ('conv-local-26', '本地 v26 对话', 0, 'default', '[]', '[]', '', '', 100, 200, NULL, 1)"
        )
        execSql(
            "INSERT INTO conversation_messages " +
                "(id, conversation_id, sort_index, type, content, images_json, is_edited, " +
                "step_count, llm_ms, image_count, tools_json) " +
                "VALUES ('msg-local-26', 'conv-local-26', 0, 'assistant', '保留本地消息', '[]', 0, 3, 420, 0, '[]')"
        )
        execSql(
            "INSERT INTO model_providers " +
                "(id, type, name, base_url, api_key, is_enabled, is_built_in, sort_order, " +
                "system_prompt, custom_headers_json, custom_body_json, created_at, endpoint_mode, " +
                "hosted_web_search_enabled, anthropic_version, auth_mode) " +
                "VALUES ('prov-local-26', 'openai_compatible', 'Codex', 'https://api.openai.com/v1', '', 1, 0, 0, " +
                "NULL, '[]', '[]', 1, 'responses', 0, '2023-06-01', '${ProviderAuthModes.OPENAI_CHATGPT}')"
        )
        execSql(
            "INSERT INTO provider_models " +
                "(id, provider_id, model_id, display_name, is_enabled, is_built_in, sort_order, " +
                "owned_by, context_window, context_window_override, max_output_tokens, " +
                "input_modalities_json, output_modalities_json, attachment, tool_call, reasoning, " +
                "reasoning_capabilities_json, reasoning_override, reasoning_capabilities_override_json, " +
                "structured_output, supports_temperature, custom_headers_json, custom_body_json, source, created_at) " +
                "VALUES ('model-local-26', 'prov-local-26', 'gpt-5', 'GPT-5', 1, 0, 0, " +
                "NULL, 128000, NULL, 16384, '[\"text\"]', '[\"text\"]', NULL, 1, 1, " +
                "'null', NULL, 'null', NULL, NULL, '[]', '[]', 'manual', 1)"
        )
        execSql(
            "INSERT INTO mcp_servers " +
                "(id, name, url, enabled, protocol_mode, authorization_type, tools_json, " +
                "enabled_tool_names_json, created_at, sort_order, last_refreshed_at, " +
                "last_protocol_version, tools_expire_at, transport_type, command, args_json, " +
                "stdio_environment, cwd, has_env_vars) " +
                "VALUES ('mcp-local-26', 'Local MCP', '', 1, 'auto', 'none', '[]', '[]', " +
                "1, 0, NULL, NULL, NULL, 'stdio', 'npx', '[\"-y\",\"server\"]', 'linux', '/tmp', 0)"
        )
    }

    private fun tableColumns(db: SupportSQLiteDatabase, table: String): Set<String> =
        db.query("PRAGMA table_info($table)").use { cursor ->
            val cols = mutableSetOf<String>()
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIdx != -1) {
                    cols += cursor.getString(nameIdx).lowercase()
                }
            }
            cols
        }

    private fun createVersion6Database(
        context: Context,
        databaseName: String,
    ) {
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(databaseName)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(6) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        VERSION_6_SCHEMA.forEach(db::execSQL)
                        db.execSQL(
                            "INSERT INTO conversations " +
                                "(id, title, thinking_enabled, history_json, created_at, updated_at) " +
                                "VALUES ('conv-enabled', '启用推理', 1, '[]', 4, 4)"
                        )
                        db.execSQL(
                            "INSERT INTO conversations " +
                                "(id, title, thinking_enabled, history_json, created_at, updated_at) " +
                                "VALUES ('conv-1', '保留的对话', 0, " +
                                "'[{\"role\":\"user\",\"content\":\"保留上下文\"}]', 1, 1)"
                        )
                        db.execSQL(
                            "INSERT INTO conversations " +
                                "(id, title, thinking_enabled, history_json, created_at, updated_at) " +
                                "VALUES ('conv-bug-empty', '新对话', 0, '[]', 2, 2)"
                        )
                        db.execSQL(
                            "INSERT INTO conversations " +
                                "(id, title, thinking_enabled, history_json, created_at, updated_at) " +
                                "VALUES ('conv-custom-empty', '用户命名', 0, '[]', 3, 3)"
                        )
                        db.execSQL(
                            "INSERT INTO conversations " +
                                "(id, title, thinking_enabled, history_json, created_at, updated_at) " +
                                "VALUES (?, ?, ?, ?, ?, ?)",
                            arrayOf<Any>(
                                "conv-oversized",
                                "超长上下文",
                                0,
                                "[\"${"x".repeat(140_000)}\"]",
                                5,
                                5,
                            ),
                        )
                        db.execSQL(
                            "INSERT INTO conversation_state (id, selected_conversation_id) " +
                                "VALUES ('main', 'conv-bug-empty')"
                        )
                        db.execSQL(
                            "INSERT INTO conversation_messages " +
                                "(id, conversation_id, sort_index, type, content, images_json, " +
                                "image_count, tools_json) VALUES " +
                                "('message-1', 'conv-1', 0, 'user', '旧消息', '[]', 0, '[]')"
                        )
                        db.execSQL(
                            "INSERT INTO model_providers " +
                                "(id, type, name, base_url, api_key, is_enabled, is_built_in, sort_order, " +
                                "system_prompt, custom_headers_json, custom_body_json, created_at, endpoint_mode, anthropic_version) " +
                                "VALUES ('provider-1', 'openai_compatible', 'Provider', 'https://example.com/v1', 'fixture-existing-api-key', 1, 0, 0, " +
                                "NULL, '[]', '[]', 1, 'chat_completions', '2023-06-01')"
                        )
                        db.execSQL(providerModelInsert("built-in-id", "built-in", 1, 0))
                        db.execSQL(providerModelInsert("manual-id", "manual", 0, 1))
                        db.execSQL(providerModelInsert("blank-id", "", 0, 2))
                        db.execSQL(
                            "INSERT INTO runtime_results " +
                                "(run_id, handoff_id, handoff_source, handoff_payload, " +
                                "dismiss_entry_surface, ok, content, error, reasoning_content, created_at) " +
                                "VALUES ('run-1', 'handoff-1', 'test', '{}', 0, 1, '保留的结果', NULL, '', 1)"
                        )
                        db.execSQL(
                            "INSERT INTO runtime_archive_runs " +
                                "(archive_run_id, run_id, handoff_id, handoff_source, handoff_payload, " +
                                "dismiss_entry_surface, ok, content, error, reasoning_content, created_at) " +
                                "VALUES ('archive-1', 'run-1', 'handoff-1', 'test', '{}', 0, 1, " +
                                "'保留的归档', NULL, '', 1)"
                        )
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                }
            )
            .build()
        FrameworkSQLiteOpenHelperFactory()
            .create(configuration)
            .also { helper ->
                helper.writableDatabase
                helper.close()
            }
    }

    private companion object {
        fun providerModelInsert(id: String, modelId: String, builtIn: Int, sortOrder: Int): String =
            "INSERT INTO provider_models " +
                "(id, provider_id, model_id, display_name, is_enabled, is_built_in, sort_order, owned_by, " +
                "context_window, input_modalities_json, output_modalities_json, attachment, tool_call, reasoning, " +
                "structured_output, supports_temperature, custom_headers_json, custom_body_json, created_at) " +
                "VALUES ('$id', 'provider-1', '$modelId', 'Model', 1, $builtIn, $sortOrder, NULL, NULL, " +
                "'[\"text\"]', '[\"text\"]', NULL, NULL, NULL, NULL, NULL, '[]', '[]', 1)"

        val VERSION_6_SCHEMA = listOf(
            "CREATE TABLE conversations (id TEXT NOT NULL, title TEXT NOT NULL, thinking_enabled INTEGER NOT NULL, history_json TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(id))",
            "CREATE TABLE conversation_messages (id TEXT NOT NULL, conversation_id TEXT NOT NULL, sort_index INTEGER NOT NULL, type TEXT NOT NULL, content TEXT NOT NULL, images_json TEXT NOT NULL, render_markdown INTEGER, context_tokens INTEGER, input_tokens INTEGER, output_tokens INTEGER, reasoning_tokens INTEGER, cached_tokens INTEGER, elapsed_seconds INTEGER, tool_name TEXT, tool_status TEXT, arguments_summary TEXT, result_summary TEXT, image_count INTEGER NOT NULL, tools_json TEXT NOT NULL, PRIMARY KEY(id), FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "CREATE INDEX index_conversation_messages_conversation_id ON conversation_messages(conversation_id)",
            "CREATE UNIQUE INDEX index_conversation_messages_conversation_id_sort_index ON conversation_messages(conversation_id, sort_index)",
            "CREATE TABLE conversation_state (id TEXT NOT NULL, selected_conversation_id TEXT NOT NULL, PRIMARY KEY(id))",
            "CREATE TABLE model_providers (id TEXT NOT NULL, type TEXT NOT NULL, name TEXT NOT NULL, base_url TEXT NOT NULL, api_key TEXT NOT NULL, is_enabled INTEGER NOT NULL, is_built_in INTEGER NOT NULL, sort_order INTEGER NOT NULL, system_prompt TEXT, custom_headers_json TEXT NOT NULL, custom_body_json TEXT NOT NULL, created_at INTEGER NOT NULL, endpoint_mode TEXT NOT NULL, anthropic_version TEXT NOT NULL, PRIMARY KEY(id))",
            "CREATE TABLE provider_models (id TEXT NOT NULL, provider_id TEXT NOT NULL, model_id TEXT NOT NULL, display_name TEXT NOT NULL, is_enabled INTEGER NOT NULL, is_built_in INTEGER NOT NULL, sort_order INTEGER NOT NULL, owned_by TEXT, context_window INTEGER, input_modalities_json TEXT NOT NULL, output_modalities_json TEXT NOT NULL, attachment INTEGER, tool_call INTEGER, reasoning INTEGER, structured_output INTEGER, supports_temperature INTEGER, custom_headers_json TEXT NOT NULL, custom_body_json TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(id), FOREIGN KEY(provider_id) REFERENCES model_providers(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "CREATE INDEX index_provider_models_provider_id ON provider_models(provider_id)",
            "CREATE INDEX index_provider_models_provider_id_sort_order ON provider_models(provider_id, sort_order)",
            "CREATE TABLE runtime_results (run_id TEXT NOT NULL, handoff_id TEXT NOT NULL, handoff_source TEXT NOT NULL, handoff_payload TEXT NOT NULL, dismiss_entry_surface INTEGER NOT NULL, ok INTEGER NOT NULL, content TEXT NOT NULL, error TEXT, reasoning_content TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(run_id))",
            "CREATE TABLE runtime_archive_runs (archive_run_id TEXT NOT NULL, run_id TEXT NOT NULL, handoff_id TEXT NOT NULL, handoff_source TEXT NOT NULL, handoff_payload TEXT NOT NULL, dismiss_entry_surface INTEGER NOT NULL, ok INTEGER NOT NULL, content TEXT NOT NULL, error TEXT, reasoning_content TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(archive_run_id))",
            "CREATE TABLE runtime_archive_events (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, archive_run_id TEXT NOT NULL, sort_index INTEGER NOT NULL, event_json TEXT NOT NULL, FOREIGN KEY(archive_run_id) REFERENCES runtime_archive_runs(archive_run_id) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "CREATE INDEX index_runtime_archive_events_archive_run_id ON runtime_archive_events(archive_run_id)",
            "CREATE UNIQUE INDEX index_runtime_archive_events_archive_run_id_sort_index ON runtime_archive_events(archive_run_id, sort_index)",
            "CREATE TABLE skill_registry (skill_id TEXT NOT NULL, enabled INTEGER NOT NULL, source TEXT NOT NULL, install_state TEXT NOT NULL, PRIMARY KEY(skill_id))",
            "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)",
            "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, 'bd87dd0053b011246cba304c35316f07')",
        )

        val PRE_V343_LOCAL_V26_SCHEMA = listOf(
            "CREATE TABLE agent_text_chunks (owner_table TEXT NOT NULL, owner_id TEXT NOT NULL, field TEXT NOT NULL, chunk_index INTEGER NOT NULL, content TEXT NOT NULL, PRIMARY KEY(owner_table, owner_id, field, chunk_index))",
            "CREATE TABLE conversations (id TEXT NOT NULL, title TEXT NOT NULL, thinking_enabled INTEGER NOT NULL, reasoning_effort TEXT NOT NULL DEFAULT 'default', history_json TEXT NOT NULL, applied_runtime_run_ids_json TEXT NOT NULL, roleplay_json TEXT NOT NULL DEFAULT '', revisions_json TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, model_id TEXT, is_pinned INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(id))",
            "CREATE TABLE conversation_context_checkpoints (conversation_id TEXT NOT NULL, history_json TEXT NOT NULL, journal_json TEXT NOT NULL DEFAULT '', PRIMARY KEY(conversation_id), FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "CREATE TABLE conversation_messages (id TEXT NOT NULL, conversation_id TEXT NOT NULL, sort_index INTEGER NOT NULL, type TEXT NOT NULL, content TEXT NOT NULL, images_json TEXT NOT NULL, is_edited INTEGER NOT NULL DEFAULT 0, render_markdown INTEGER, context_tokens INTEGER, input_tokens INTEGER, output_tokens INTEGER, reasoning_tokens INTEGER, cached_tokens INTEGER, step_count INTEGER, llm_ms INTEGER, tool_ms INTEGER, ttft_ms INTEGER, ttft_steps INTEGER, decode_ms INTEGER, decode_tokens INTEGER, elapsed_seconds INTEGER, tool_name TEXT, tool_status TEXT, arguments_summary TEXT, result_summary TEXT, image_count INTEGER NOT NULL, tools_json TEXT NOT NULL, PRIMARY KEY(id), FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "CREATE INDEX index_conversation_messages_conversation_id ON conversation_messages(conversation_id)",
            "CREATE UNIQUE INDEX index_conversation_messages_conversation_id_sort_index ON conversation_messages(conversation_id, sort_index)",
            "CREATE TABLE conversation_state (id TEXT NOT NULL, selected_conversation_id TEXT NOT NULL, PRIMARY KEY(id))",
            "CREATE TABLE model_providers (id TEXT NOT NULL, type TEXT NOT NULL, name TEXT NOT NULL, base_url TEXT NOT NULL, api_key TEXT NOT NULL, is_enabled INTEGER NOT NULL, is_built_in INTEGER NOT NULL, sort_order INTEGER NOT NULL, system_prompt TEXT, custom_headers_json TEXT NOT NULL, custom_body_json TEXT NOT NULL, created_at INTEGER NOT NULL, endpoint_mode TEXT NOT NULL, hosted_web_search_enabled INTEGER NOT NULL DEFAULT 0, anthropic_version TEXT NOT NULL, auth_mode TEXT NOT NULL DEFAULT 'api_key', PRIMARY KEY(id))",
            "CREATE TABLE provider_models (id TEXT NOT NULL, provider_id TEXT NOT NULL, model_id TEXT NOT NULL, display_name TEXT NOT NULL, is_enabled INTEGER NOT NULL, is_built_in INTEGER NOT NULL, sort_order INTEGER NOT NULL, owned_by TEXT, context_window INTEGER, context_window_override INTEGER, max_output_tokens INTEGER, input_modalities_json TEXT NOT NULL, output_modalities_json TEXT NOT NULL, attachment INTEGER, tool_call INTEGER, reasoning INTEGER, reasoning_capabilities_json TEXT NOT NULL DEFAULT 'null', reasoning_override INTEGER, reasoning_capabilities_override_json TEXT NOT NULL DEFAULT 'null', structured_output INTEGER, supports_temperature INTEGER, custom_headers_json TEXT NOT NULL, custom_body_json TEXT NOT NULL, source TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(id), FOREIGN KEY(provider_id) REFERENCES model_providers(id) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "CREATE INDEX index_provider_models_provider_id ON provider_models(provider_id)",
            "CREATE INDEX index_provider_models_provider_id_sort_order ON provider_models(provider_id, sort_order)",
            "CREATE TABLE runtime_results (run_id TEXT NOT NULL, handoff_id TEXT NOT NULL, handoff_source TEXT NOT NULL, handoff_payload TEXT NOT NULL, dismiss_entry_surface INTEGER NOT NULL, ok INTEGER NOT NULL, content TEXT NOT NULL, error TEXT, reasoning_content TEXT NOT NULL, transcript_json TEXT NOT NULL, context_snapshot_json TEXT NOT NULL DEFAULT '', operation TEXT NOT NULL DEFAULT 'chat', rewrite_target_message_id TEXT, created_at INTEGER NOT NULL, PRIMARY KEY(run_id))",
            "CREATE TABLE runtime_archive_runs (archive_run_id TEXT NOT NULL, run_id TEXT NOT NULL, handoff_id TEXT NOT NULL, handoff_source TEXT NOT NULL, handoff_payload TEXT NOT NULL, dismiss_entry_surface INTEGER NOT NULL, ok INTEGER NOT NULL, content TEXT NOT NULL, error TEXT, reasoning_content TEXT NOT NULL, transcript_json TEXT NOT NULL, context_snapshot_json TEXT NOT NULL DEFAULT '', operation TEXT NOT NULL DEFAULT 'chat', rewrite_target_message_id TEXT, user_image_previews_json TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(archive_run_id))",
            "CREATE TABLE runtime_archive_events (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, archive_run_id TEXT NOT NULL, sort_index INTEGER NOT NULL, event_json TEXT NOT NULL, FOREIGN KEY(archive_run_id) REFERENCES runtime_archive_runs(archive_run_id) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "CREATE INDEX index_runtime_archive_events_archive_run_id ON runtime_archive_events(archive_run_id)",
            "CREATE UNIQUE INDEX index_runtime_archive_events_archive_run_id_sort_index ON runtime_archive_events(archive_run_id, sort_index)",
            "CREATE TABLE runtime_inflight_runs (transcript_json TEXT NOT NULL DEFAULT '[]', run_id TEXT NOT NULL, owner_instance_id TEXT NOT NULL, context_snapshot_json TEXT NOT NULL DEFAULT '', operation TEXT NOT NULL DEFAULT 'chat', rewrite_target_message_id TEXT, handoff_id TEXT NOT NULL, handoff_source TEXT NOT NULL, handoff_payload TEXT NOT NULL, dismiss_entry_surface INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(run_id))",
            "CREATE TABLE runtime_inflight_events (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, run_id TEXT NOT NULL, sort_index INTEGER NOT NULL, event_json TEXT NOT NULL, FOREIGN KEY(run_id) REFERENCES runtime_inflight_runs(run_id) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "CREATE INDEX index_runtime_inflight_events_run_id ON runtime_inflight_events(run_id)",
            "CREATE UNIQUE INDEX index_runtime_inflight_events_run_id_sort_index ON runtime_inflight_events(run_id, sort_index)",
            "CREATE TABLE skill_registry (skill_id TEXT NOT NULL, enabled INTEGER NOT NULL, source TEXT NOT NULL, install_state TEXT NOT NULL, PRIMARY KEY(skill_id))",
            "CREATE TABLE mcp_servers (id TEXT NOT NULL, name TEXT NOT NULL, url TEXT NOT NULL, enabled INTEGER NOT NULL, protocol_mode TEXT NOT NULL, authorization_type TEXT NOT NULL, tools_json TEXT NOT NULL, enabled_tool_names_json TEXT NOT NULL, created_at INTEGER NOT NULL, sort_order INTEGER NOT NULL, last_refreshed_at INTEGER, last_protocol_version TEXT, tools_expire_at INTEGER, transport_type TEXT NOT NULL DEFAULT 'http', command TEXT NOT NULL DEFAULT '', args_json TEXT NOT NULL DEFAULT '[]', stdio_environment TEXT NOT NULL DEFAULT 'linux', cwd TEXT NOT NULL DEFAULT '', has_env_vars INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(id))",
            "CREATE TABLE roleplay_characters (id TEXT NOT NULL, name TEXT NOT NULL, card_json TEXT NOT NULL, avatar_path TEXT, archived INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(id))",
            "CREATE TABLE roleplay_user_persona (id TEXT NOT NULL, name TEXT NOT NULL, description TEXT NOT NULL, PRIMARY KEY(id))",
            "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)",
            "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, 'legacy-pre-v343-stale-hash')",
        )
    }
}
