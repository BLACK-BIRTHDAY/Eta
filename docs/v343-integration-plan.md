# Upstream v3.4.3 Integration Implementation Plan

## Spec & Global Constraints

**Authority Spec:** `docs/adr/0006-v343-db-v26-realignment-and-compaction-cache-reuse.md` and `GLOSSARY.md`.

### Global Constraints
1. **Room Schema Re-Alignment at `version = 26` (`EtaDatabase`)**:
   - `@Database(..., version = 26, exportSchema = false)` MUST remain at `26` (identical to upstream `v3.4.3`).
   - Before `Room.databaseBuilder(...).build()` opens an existing `eta.db` file on disk, run a lightweight SQLite pre-open check (`healPreV343Version26IfNeeded(context)`): if `eta.db` exists and its `PRAGMA user_version` is `26`, inspect `PRAGMA table_info(conversation_messages)` and `PRAGMA table_info(provider_models)`. If `cache_write_tokens` or `compaction_archive_id` is missing on `conversation_messages`, OR `max_output_tokens` is still present on `provider_models`, rewind `PRAGMA user_version = 25` so Room executes `MIGRATION_25_26` cleanly and writes Room's canonical v26 `identity_hash` into `room_master_table` with zero hardcoded hash strings and zero data loss.
   - `MIGRATION_25_26` MUST be idempotent across all upgrade paths (from upstream v25, from pre-v3.4.1 local v25, and from rewound pre-v3.4.3 local v26):
     - Ensure `conversations.is_pinned`, `conversation_messages.{step_count, llm_ms, tool_ms, ttft_ms, ttft_steps, decode_ms, decode_tokens, cache_write_tokens, compaction_archive_id}`, `mcp_servers.{transport_type, command, args_json, stdio_environment, cwd, has_env_vars}`, and `model_providers.auth_mode` via `addColumnIfMissing`.
     - Drop `provider_models.max_output_tokens` if present (`dropColumnIfPresent(database, "provider_models", "max_output_tokens")` executing `ALTER TABLE provider_models DROP COLUMN max_output_tokens`).
     - In `MIGRATION_23_24` (or `22..25` historical chain), stop adding `max_output_tokens` (align `22->23`, `23->24`, `24->25` idempotently using `addColumnIfMissing` so upgrading from any v6..v25 never creates `max_output_tokens` or fails on duplicate columns).
2. **Complete Retirement of `maxOutputTokens`**:
   - Remove `maxOutputTokens` / `effectiveMaxOutputTokens` / `KEY_MAX_OUTPUT_TOKENS` / `provider_max_output_tokens_*` strings from `Model`, `ProviderModelEntity`, `ModelRepository`, `RemoteModelReconciliation`, `ProviderModelsTab`, `AgentModelClient.ModelConfig`, `RuntimeConfigRepository`, `AgentRuntimeWire`, `GeminiGenerateContentProvider`, `AnthropicMessagesProvider`, `GeminiInteractionsRequest`, `OpenAiChatCompletionsProvider`, `ResponsesRequestBuilder`, resource strings, and tests. No backward-compatibility shim or test for legacy backup `maxOutputTokens` is needed.
3. **Native `GeminiGenerateContentProvider` Compaction Cache Reuse & Purpose Alignment**:
   - Use `request.effectiveConfig` and `request.effectiveTools` inside `GeminiGenerateContentProvider.complete(...)` and pass `request.purpose` to `buildRequestJson(...)` (keeping default parameter `purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT` and `@JvmOverloads` if needed so existing test callers compile).
   - When `purpose == ProviderRequestPurpose.COMPACTION`:
     - Filter `customBody` keys excluding `COMPACTION_PROTECTED_FIELDS = setOf("contents", "systemInstruction", "system_instruction", "tools", "toolConfig", "tool_config")`.
     - Do NOT attach `google_search` tool during `COMPACTION`.
     - If `tools` (`request.effectiveTools`) converts to non-empty `functionDeclarations`, attach `tools` (to preserve Gemini implicit prefix cache) AND set `toolConfig.functionCallingConfig.mode = "NONE"`. If `tools` is empty, omit `tools` and `toolConfig`.
   - When `!purpose.allowsTools` (e.g. `TITLE_GENERATION`, `REPLY_REWRITE`, `TRANSCRIPT_REFINE`), omit `tools` and `toolConfig` completely.
4. **Full-Metadata Inline IPC Parity (`AgentRuntimeWire`)**:
   - Both `<= 32KB` inline history and `> 32KB` pipe history (`KEY_HISTORY_FD`) in `AgentRuntimeWire` MUST preserve every `AgentModelClient.ConversationMessage` field identically (including `messageId`, `thoughtSignature`, `contextSummary`, `compactedUserTurns`, `summaryThroughUserTurn`, `compactionArchiveId`), e.g. by encoding inline `<= 32KB` transcripts via `AgentConversationCodec` JSON or full field serialization in `messagesToBundleList` / `requestFromBundle`.
5. **Local Fork Feature Preservation**:
   - Preserve local generated image & video persistence/migration in `AgentConversationStore`, unified `ChatImageViewer` / `MarkdownContent`, `EtaLiveUpdateManager` Fluid Cloud hooks in `AgentRuntimeService` and `EtaAssistantOverlayService`, Xposed hooks (`PowerHooks`, `CircleToSearchInvoker`, `ColorDirectHooks`), STDIO MCP, Skill Editor & GitHub Skill Origin, Subagent 100-step guardrail (`SubagentExecutor`), and Backup v4 extensions (`skills`, `mcpServers`, `webTools`, `speech`, `subagent`) plus nullable `conversationTitle: ConversationTitleSettings? = null` and `assistantOverlay: AssistantOverlaySettings? = null`.
6. **Build Toolchain**:
   - Run Gradle with `JAVA_HOME="D:/Program Files/jdk-25"`. Run ONLY targeted `--tests` per task/wave; never run the full test suite inside a task.

---

## Task 1: Merge Upstream `v3.4.3`, Retire `maxOutputTokens` Across Core/UI, and Preserve Fork Hooks

### Goal
Merge git tag `v3.4.3` into `integrate/v3.4.3`, resolve all merge conflicts cleanly, retire `maxOutputTokens` across model/provider/UI/string files, and preserve all local fork hooks (`EtaLiveUpdateManager`, `AgentConversationStore` media migration, `SubagentExecutor` step guardrail, README/build config).

### Files Owned
- Merge of `v3.4.3` across repository, specifically resolving and updating:
  - `app/build.gradle.kts` (bump `versionCode = 2026111301`, `versionName = "3.4.3"`, keep release debug-keystore fallback)
  - `app/src/main/kotlin/io/github/mangi/eta/data/model/Model.kt`
  - `app/src/main/kotlin/io/github/mangi/eta/data/db/ProviderEntities.kt`
  - `app/src/main/kotlin/io/github/mangi/eta/data/repository/ModelRepository.kt`
  - `app/src/main/kotlin/io/github/mangi/eta/data/repository/RemoteModelReconciliation.kt`
  - `app/src/main/kotlin/io/github/mangi/eta/data/repository/RuntimeConfigRepository.kt`
  - `app/src/main/kotlin/io/github/mangi/eta/agent/model/AgentModelClient.kt`
  - `app/src/main/kotlin/io/github/mangi/eta/agent/model/AnthropicMessagesProvider.kt` (adopt upstream `v3.4.3` verbatim — `maxOutputTokens` retired)
  - `app/src/main/kotlin/io/github/mangi/eta/agent/model/GeminiInteractionsRequest.kt` (adopt upstream `v3.4.3` verbatim — `maxOutputTokens` retired)
  - `app/src/main/kotlin/io/github/mangi/eta/agent/model/OpenAiChatCompletionsProvider.kt` (adopt upstream `v3.4.3` verbatim — `maxOutputTokens` retired)
  - `app/src/main/kotlin/io/github/mangi/eta/agent/model/ResponsesRequestBuilder.kt` (adopt upstream `v3.4.3` verbatim — `maxOutputTokens` retired)
  - `app/src/main/kotlin/io/github/mangi/eta/ui/pages/providers/ProviderModelsTab.kt` (remove `maxOutputTokensPresets`, `formatMaxOutputTokensPreset`, `maxOutputTokensInputError`, and COUI/Miuix `maxOutputTokens` input blocks; restore `ImeAction.Done` on context window field; keep `nativeGemini` reasoning UI)
  - `app/src/main/res/values/strings.xml`, `app/src/main/res/values-b+zh+Hans/strings.xml`, `app/src/main/res/values-b+zh+Hant/strings.xml` (keep upstream v3.4.3 strings + local strings, remove `provider_max_output_tokens_*`)
  - `app/src/main/kotlin/io/github/mangi/eta/agent/voice/EtaAssistantOverlayService.kt` (adopt upstream v3.4.3 overlay refactor while keeping `EtaLiveUpdateManager.setAssistantOverlayVisible(true/false)` in `showWindow`, `removeWindow`, `onDestroy`)
  - `app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeService.kt` (keep `EtaLiveUpdateManager` + `RuntimeConfigRepository.assistantOverlayRuntimeConfig()`)
  - `app/src/main/kotlin/io/github/mangi/eta/ui/app/AgentConversationStore.kt` (keep `GeneratedImageStore.migrateInlineDataUrlsToFiles(content)` alongside upstream `cacheWriteTokens` & `compactionArchiveId` persistence)
  - Tests touched by `maxOutputTokens` or merge conflicts:
    - `app/src/test/kotlin/io/github/mangi/eta/agent/model/AnthropicMessagesProviderTest.kt`
    - `app/src/test/kotlin/io/github/mangi/eta/agent/model/GeminiInteractionsTest.kt`
    - `app/src/test/kotlin/io/github/mangi/eta/agent/model/OpenAiChatCompletionsProviderTest.kt`
    - `app/src/test/kotlin/io/github/mangi/eta/agent/model/OpenAiResponsesProviderTest.kt`
    - `app/src/test/kotlin/io/github/mangi/eta/agent/subagent/SubagentTest.kt`
    - `app/src/test/kotlin/io/github/mangi/eta/data/repository/GeminiProviderConfigurationTest.kt`
    - `app/src/test/kotlin/io/github/mangi/eta/data/repository/ModelRepositoryTest.kt`
    - `app/src/test/kotlin/io/github/mangi/eta/data/repository/ProviderRepositoryTest.kt`
    - `app/src/test/kotlin/io/github/mangi/eta/data/repository/RuntimeConfigRepositoryTest.kt`
    - `app/src/test/kotlin/io/github/mangi/eta/ui/pages/providers/ProviderComponentsTest.kt`
    - `app/src/test/kotlin/io/github/mangi/eta/ui/app/LocaleResourcesTest.kt`
  - Commit `GLOSSARY.md` and `docs/adr/0006-v343-db-v26-realignment-and-compaction-cache-reuse.md` alongside or right before the merge commit.

### Requirements & Verification
1. Stage and commit `GLOSSARY.md` and `docs/adr/0006-v343-db-v26-realignment-and-compaction-cache-reuse.md` first (`docs(adr,glossary): add ADR 0006 and v3.4.3 domain terms`), then run `git merge --no-commit v3.4.3`.
2. Resolve all conflicts and strip `maxOutputTokens` from `Model`, `ProviderModelEntity`, `ModelRepository`, `RemoteModelReconciliation`, `RuntimeConfigRepository`, `AgentModelClient`, `ProviderModelsTab`, `AnthropicMessagesProvider`, `GeminiInteractionsRequest`, `OpenAiChatCompletionsProvider`, `ResponsesRequestBuilder`, and `strings.xml` locales (note: leave `EtaDatabase.kt` + `EtaDatabaseMigrationTest.kt`, `GeminiGenerateContentProvider.kt` + `GeminiGenerateContentProviderTest.kt`, `AgentRuntimeWire.kt` + `AgentRuntimeWireTest.kt`, and `EtaBackup*` minimal-compile-compatible so Tasks 2–5 can implement their full dedicated logic cleanly—specifically remove `KEY_MAX_OUTPUT_TOKENS` / `maxOutputTokens` references in `AgentRuntimeWire.kt`, `GeminiGenerateContentProvider.kt`, `EtaDatabase.kt` and their tests so the project compiles cleanly right at Task 1!).
3. Verify compilation and targeted tests:
   `JAVA_HOME="D:/Program Files/jdk-25" ./gradlew testDebugUnitTest --tests "io.github.mangi.eta.agent.model.AnthropicMessagesProviderTest" --tests "io.github.mangi.eta.agent.model.GeminiInteractionsTest" --tests "io.github.mangi.eta.agent.model.OpenAiChatCompletionsProviderTest" --tests "io.github.mangi.eta.agent.model.OpenAiResponsesProviderTest" --tests "io.github.mangi.eta.agent.subagent.SubagentTest" --tests "io.github.mangi.eta.data.repository.RuntimeConfigRepositoryTest" --tests "io.github.mangi.eta.data.repository.ModelRepositoryTest" --tests "io.github.mangi.eta.ui.app.LocaleResourcesTest"`

---

## Task 2: In-Place Room Database `version = 26` Pre-Open Healing & Idempotent Migration

### Goal
Keep `@Database(version = 26)` aligned with upstream `v3.4.3` while healing existing local v26 databases in-place without data loss or hardcoded identity hashes, and verify all migration paths with Robolectric SQLite tests (TDD).

### Files Owned
- `app/src/main/kotlin/io/github/mangi/eta/data/db/EtaDatabase.kt`
- `app/src/test/kotlin/io/github/mangi/eta/data/db/EtaDatabaseMigrationTest.kt`

### Requirements
1. Keep `@Database(..., version = 26, exportSchema = false)` in `EtaDatabase.kt`.
2. Implement `internal fun healPreV343Version26IfNeeded(context: Context, dbName: String = "eta.db")` called inside `EtaDatabase.get(context)` right before `Room.databaseBuilder(...).build()`:
   - Locate `val dbFile = context.getDatabasePath(dbName)`; if `!dbFile.exists()` return immediately.
   - Open `SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)` in a `.use { db -> ... }` block:
     - Read `val version = db.version` (`PRAGMA user_version`).
     - Only when `version == 26`: inspect columns of `conversation_messages`, `provider_models`, `mcp_servers`, `conversations`, `model_providers`.
     - If `conversation_messages` is missing `cache_write_tokens` or `compaction_archive_id`, OR `provider_models` still has `max_output_tokens`, OR `mcp_servers` is missing `transport_type`: set `db.version = 25` (`PRAGMA user_version = 25`).
3. Make migrations `22->23`, `23->24`, `24->25`, and `25->26` completely idempotent across both upstream and fork histories:
   - `MIGRATION_22_23`: `addColumnIfMissing` for `model_providers.auth_mode` and `mcp_servers.{transport_type, command, args_json, stdio_environment, cwd, has_env_vars}`.
   - `MIGRATION_23_24`: `addColumnIfMissing` for `conversations.is_pinned`.
   - `MIGRATION_24_25`: `addColumnIfMissing` for `conversation_messages.{step_count, llm_ms, tool_ms, ttft_ms, ttft_steps, decode_ms, decode_tokens}`.
   - `MIGRATION_25_26`: `addColumnIfMissing` for all of the above (`conversations.is_pinned`, `conversation_messages.{step_count, llm_ms, tool_ms, ttft_ms, ttft_steps, decode_ms, decode_tokens, cache_write_tokens, compaction_archive_id}`, `mcp_servers.{transport_type, command, args_json, stdio_environment, cwd, has_env_vars}`, `model_providers.auth_mode`), PLUS `dropColumnIfPresent(database, "provider_models", "max_output_tokens")` executing `ALTER TABLE provider_models DROP COLUMN max_output_tokens`.
4. **TDD Tests in `EtaDatabaseMigrationTest.kt`**:
   - Test 1: Upgrading from pre-v3.4.3 **local v26** (`user_version = 26` with `provider_models.max_output_tokens`, `mcp_servers` STDIO columns, telemetry columns, old `room_master_table` identity_hash, and WITHOUT `cache_write_tokens` / `compaction_archive_id`) via `EtaDatabase.get(context)` preserves existing conversations, messages, providers, models, and MCP servers, drops `max_output_tokens`, adds `cache_write_tokens` and `compaction_archive_id`, and passes Room's full schema validation without triggering destructive fallback!
   - Test 2: Upgrading from **upstream v25** (`user_version = 25`) adds `cache_write_tokens`, `compaction_archive_id`, and `mcp_servers` STDIO columns cleanly.
   - Test 3: Upgrading from **v6 -> v26** preserves data end-to-end.
   - Test 4: Re-opening an already-healed v3.4.3 `version = 26` database does NOT rewind `user_version` (`healPreV343Version26IfNeeded` is a fast no-op).

---

## Task 3: Native `GeminiGenerateContentProvider` Alignment with `ProviderRequestPurpose` & Prefix-Preserving Compaction

### Goal
Align `GeminiGenerateContentProvider` with upstream `v3.4.3`'s `ProviderRequestPurpose` contract (`effectiveConfig`, `effectiveTools`, `COMPACTION` prefix-cache reuse with `functionCallingConfig.mode = "NONE"`, `google_search` suppression during compaction, reserved `customBody` filtering, and tool-free `TITLE_GENERATION` / `REPLY_REWRITE` / `TRANSCRIPT_REFINE`).

### Files Owned
- `app/src/main/kotlin/io/github/mangi/eta/agent/model/GeminiGenerateContentProvider.kt`
- `app/src/test/kotlin/io/github/mangi/eta/agent/model/GeminiGenerateContentProviderTest.kt`

### Requirements
1. In `GeminiGenerateContentProvider.complete(...)`:
   - Use `val config = request.effectiveConfig` and `val effectiveTools = request.effectiveTools`.
   - Use `AgentHttpClient.modelClient(request.purpose)` (matching upstream providers' timeout profile per purpose, e.g. shorter timeout for title generation / compaction as configured in `AgentHttpClient`) instead of raw `AgentHttpClient.client` if `AgentHttpClient.modelClient` exists in `v3.4.3`.
   - Pass `purpose = request.purpose` into `buildRequestJson(...)`.
2. In `GeminiGenerateContentProvider.buildRequestJson(...)`:
   - Add parameter `purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT` (keep default value and `@JvmOverloads` if needed).
   - Define `private val COMPACTION_PROTECTED_FIELDS = setOf("contents", "systemInstruction", "system_instruction", "tools", "toolConfig", "tool_config")`.
   - When `!isImageGenerationModel`:
     - If `!purpose.allowsTools && purpose != ProviderRequestPurpose.COMPACTION` (note: check how `ProviderRequestPurpose.allowsTools` is defined in `AgentProvider.kt` — for `COMPACTION`, `effectiveTools` contains main tools; for `TITLE_GENERATION` / `REPLY_REWRITE` / `TRANSCRIPT_REFINE`, `allowsTools` is false and `effectiveTools` is empty):
       - Specifically:
         - When `purpose == ProviderRequestPurpose.COMPACTION`:
           - Convert `tools`: if non-empty `functionDeclarations` exist, put `tools` into `root` AND put `toolConfig = JSONObject().put("functionCallingConfig", JSONObject().put("mode", "NONE"))` so Gemini reuses the prompt/tool prefix cache while strictly forbidding function calls! Do NOT add `google_search` during `COMPACTION`. If `tools` is empty, omit both `tools` and `toolConfig`.
         - When `purpose == ProviderRequestPurpose.CHAT`:
           - Keep existing `convertTools(tools)`, `google_search` grounding injection, and `functionCallingConfig.mode = "AUTO"` (`includeServerSideToolInvocations = true` when official Google + `google_search`).
         - For all other purposes (`TITLE_GENERATION`, `REPLY_REWRITE`, `TRANSCRIPT_REFINE`):
           - Omit `tools`, `google_search`, and `toolConfig` completely; also do NOT prepend `TOOL_EXECUTION_PROTOCOL` to system prompt when `tools.length() == 0 && !config.hostedWebSearchEnabled` (or when `purpose != ProviderRequestPurpose.CHAT`) so `TITLE_GENERATION` isn't polluted by agent execution instructions!
   - When merging `customBody`: if `purpose == ProviderRequestPurpose.COMPACTION`, filter out keys in `COMPACTION_PROTECTED_FIELDS` before `RequestBodyMerge.mergeCustomBody`.
3. **TDD Tests in `GeminiGenerateContentProviderTest.kt`**:
   - `COMPACTION` with non-empty tools preserves `tools[0].functionDeclarations`, sets `toolConfig.functionCallingConfig.mode == "NONE"`, omits `google_search` even if `hostedWebSearchEnabled == true`, and strips `COMPACTION_PROTECTED_FIELDS` from `customBody`.
   - `COMPACTION` with empty tools omits both `tools` and `toolConfig`.
   - `TITLE_GENERATION` omits `tools`, `google_search`, `toolConfig`, and does not inject `TOOL_EXECUTION_PROTOCOL` into `systemInstruction`.

---

## Task 4: Full-Metadata Inline IPC Parity in `AgentRuntimeWire`

### Goal
Eliminate the metadata loss between `<= 32KB` inline IPC and `> 32KB` zero-copy pipe IPC (`KEY_HISTORY_FD`) in `AgentRuntimeWire` so `compactionArchiveId`, `thoughtSignature`, `messageId`, `contextSummary`, `compactedUserTurns`, and `summaryThroughUserTurn` survive identically across all history sizes.

### Files Owned
- `app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeWire.kt`
- `app/src/test/kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeWireTest.kt`

### Requirements
1. Inspect `AgentRuntimeWire.prepareHistory`, `PreparedHistory`, `requestBundle`, and `requestFromBundle`:
   - Currently, when `jsonBytes.size <= 32 * 1024`, `prepareHistory` converts `ipcMessages` via `messagesToBundleList(ipcMessages)` which only writes 6 strings (`role`, `content`, `content_json`, `tool_call_id`, `reasoning_content`, `tool_calls_json`), dropping `messageId`, `thoughtSignature`, `contextSummary`, `compactedUserTurns`, `summaryThroughUserTurn`, and `compactionArchiveId`!
   - Fix `PreparedHistory` / `messagesToBundleList` / `requestBundle` / `requestFromBundle` so `<= 32KB` prepared inline history preserves 100% of `ConversationMessage` fields (for example: carry `inlineHistoryJson: String?` in `PreparedHistory` written to `"history_json"` directly as an inline Bundle string when `<= 32KB`, and/or populate all fields in `messagesToBundleList` & `KEY_HISTORY` fallback decoding). Ensure Binder budget checks (`requireStartRequestWithinBinderBudget`) still pass cleanly.
2. **TDD Tests in `AgentRuntimeWireTest.kt`**:
   - Test round-tripping a `<= 32KB` `RunRequest` via `prepareHistory` + `toBundle` + `incomingRunRequestFromBundle(...).materializeText()` containing messages with `messageId`, `thoughtSignature`, `contextSummary = true`, `compactedUserTurns = 4`, `summaryThroughUserTurn = 4`, and `compactionArchiveId = "fold-1"` — assert every field matches identically.
   - Test round-tripping a `> 32KB` `RunRequest` via `prepareHistory` (`KEY_HISTORY_FD` pipe) with the same metadata fields — assert every field matches identically.

---

## Task 5: Backup v4 Extension for `ConversationTitleSettings` and `AssistantOverlaySettings`

### Goal
Extend local `EtaBackupDocument` (keeping `SCHEMA_VERSION = 4`) to export, validate, and restore `conversationTitle: ConversationTitleSettings? = null` and `assistantOverlay: AssistantOverlaySettings? = null` alongside existing local backup fields (`skills`, `mcpServers`, `webTools`, `speech` including new `mimoAsr`/`mimoTts`, `subagent`).

### Files Owned
- `app/src/main/kotlin/io/github/mangi/eta/data/repository/EtaBackupRepository.kt`
- `app/src/main/kotlin/io/github/mangi/eta/data/repository/EtaBackupValidation.kt`
- `app/src/test/kotlin/io/github/mangi/eta/data/repository/EtaBackupRepositoryTest.kt`

### Requirements
1. In `EtaBackupDocument` (`EtaBackupRepository.kt`):
   - Keep `SCHEMA_VERSION = 4` and all existing local fields (`skills`, `mcpServers`, `webTools`, `speech`, `subagent`).
   - Add `val conversationTitle: ConversationTitleSettings? = null` and `val assistantOverlay: AssistantOverlaySettings? = null`.
2. On `export(...)`:
   - Snapshot `SettingsDataStore.conversationTitleSettings()` and `SettingsDataStore.assistantOverlaySettings()` and write `"conversationTitle"` and `"assistantOverlay"` with `ConversationTitleSettings.serializer().nullable` and `AssistantOverlaySettings.serializer().nullable`.
3. In `EtaBackupValidation.kt`:
   - Validate `document.conversationTitle` and `document.assistantOverlay` if non-null (e.g., if `reasoningEffort` is non-blank, ensure `ReasoningEffort.fromWireValue(it) != null`, or `modelId` length sanity matching `subagent` validation; note that `modelId` can point to an imported model or be null, and `RuntimeConfigRepository` gracefully falls back if a model was later deleted, so do not reject valid backups whose optional `modelId` is null or non-blank).
4. On `import(...)` (`restore_settings` phase):
   - When `document.conversationTitle != null`, call `SettingsDataStore.setConversationTitleSettings(it)`.
   - When `document.assistantOverlay != null`, call `SettingsDataStore.setAssistantOverlaySettings(it)`.
   - Keep `RuntimeConfigRepository.syncToRemotePreferences(...)` after restoring settings.
5. **TDD Tests in `EtaBackupRepositoryTest.kt`**:
   - Test exporting and importing a backup round-trips `ConversationTitleSettings` (non-default `enabled = false`, `modelId`, `reasoningEffort`), `AssistantOverlaySettings` (non-default `modelId`, `reasoningEffort`), and `SpeechSettings` with `AsrProvider.MIMO` / `TtsProvider.MIMO` (`mimoAsr`, `mimoTts`).
