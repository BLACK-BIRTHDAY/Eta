package io.github.mangi.eta.agent.subagent

import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.model.AgentLoop
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.model.format.AgentTraceFormatter
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.ReasoningEffort
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SubagentTest {
    @Test
    fun builtinProfilesEnforceReadOnlyAndForbidRecursiveOrGuiTools() {
        val fullCatalog = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceDirectTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            memoryTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true),
        ).also {
            it.put(AgentSubagentToolCatalog.schema())
            it.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "mcp_xhs_search_abcd")
                            .put("description", "MCP tool")
                            .put("parameters", JSONObject()),
                    ),
            )
        }

        SubagentProfile.BUILTIN_PROFILES.forEach { profile ->
            val allowed = profile.filterTools(fullCatalog).toolNames()
            assertFalse("subagent" in allowed)
            assertFalse("observe_screen" in allowed)
            assertFalse("tap_element" in allowed)
            assertFalse("type_text" in allowed)
            assertFalse("browser_use" in allowed)
            assertFalse("memory_write" in allowed)
            assertFalse("present_to_user" in allowed)
            assertTrue("read_file" in allowed)
            assertTrue("glob_files" in allowed)
            assertTrue("grep_files" in allowed)
            assertTrue("web_search" in allowed)
            assertTrue("mcp_xhs_search_abcd" in allowed)
        }

        val exploreTools = SubagentProfile.EXPLORE.filterTools(fullCatalog).toolNames()
        assertFalse("write_file" in exploreTools)
        assertFalse("edit_file" in exploreTools)
        assertFalse("terminal" in exploreTools)

        val planTools = SubagentProfile.PLAN.filterTools(fullCatalog).toolNames()
        assertFalse("write_file" in planTools)
        assertFalse("edit_file" in planTools)
        assertFalse("terminal" in planTools)

        val coderTools = SubagentProfile.CODER.filterTools(fullCatalog).toolNames()
        assertTrue("write_file" in coderTools)
        assertTrue("edit_file" in coderTools)
        assertTrue("terminal" in coderTools)
    }

    @Test
    fun customSubagentProfileCanBeSavedDiscoveredAndFilteredSafely() {
        val tempDir = java.nio.file.Files.createTempDirectory("eta-subagent-test").toFile()
        try {
            val saved = SubagentProfileCatalog.saveCustomProfile(
                name = "bill-analyzer",
                description = "专门检索与汇总个人账单与订单",
                whenToUse = "当用户需要统计账单或查询订单时使用",
                tools = listOf("summarize_bills", "search_personal_orders", "observe_screen", "subagent"),
                prompt = "你是专门负责账单分析的 Subagent。",
                agentsDir = tempDir,
            )
            assertFalse(saved.builtin)
            assertEquals("bill-analyzer", saved.name)
            assertTrue(saved.isToolAllowed("summarize_bills"))
            assertTrue(saved.isToolAllowed("search_personal_orders"))
            assertFalse(saved.isToolAllowed("observe_screen"))
            assertFalse(saved.isToolAllowed("subagent"))
            assertFalse(saved.isToolAllowed("subagent_profile"))
            assertFalse(saved.isToolAllowed("write_file"))

            val all = SubagentProfileCatalog.listAll(tempDir)
            assertTrue(all.any { it.name == "bill-analyzer" && !it.builtin })
            val schemaText = AgentSubagentToolCatalog.schema(all).toString()
            assertTrue(schemaText.contains("bill-analyzer"))

            assertTrue(SubagentProfileCatalog.deleteCustomProfile("bill-analyzer", tempDir))
            assertFalse(SubagentProfileCatalog.listAll(tempDir).any { it.name == "bill-analyzer" })

            // 未保存在磁盘的任意 subagent_type 可直接当场生成临时专职 Subagent 运行，不落盘
            val ephemeral = SubagentProfile.resolve(
                name = "ad-hoc-auditor",
                catalog = SubagentProfileCatalog.listAll(tempDir),
                customRole = "专门核对近三天通知与日程冲突",
                customTools = listOf("search_calendar_events", "recent_notifications", "observe_screen"),
            )
            assertEquals("ad-hoc-auditor", ephemeral.name)
            assertTrue(ephemeral.isToolAllowed("search_calendar_events"))
            assertTrue(ephemeral.isToolAllowed("recent_notifications"))
            assertFalse(ephemeral.isToolAllowed("observe_screen"))
            assertFalse(ephemeral.isToolAllowed("write_file"))
            assertFalse(SubagentProfileCatalog.listAll(tempDir).any { it.name == "ad-hoc-auditor" })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun agentLoopExecutesMultipleSubagentCallsInParallelAndPreservesOrder() {
        val startedLatch = CountDownLatch(2)
        val releaseLatch = CountDownLatch(1)
        val events = mutableListOf<AgentEvent>()

        val provider = object : AgentProviderClient {
            override val id: String = "fake-provider"
            override val capabilities = ProviderCapabilities(
                endpoint = EndpointKind.CHAT_COMPLETIONS,
                streamingText = true,
                streamingToolCalls = true,
                imageInput = false,
                toolResultImages = false,
                strictTools = false,
                parallelToolCalls = true,
            )
            private var callCount = 0
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                callCount += 1
                if (callCount == 1) {
                    val toolCalls = JSONArray()
                        .put(
                            JSONObject()
                                .put("id", "call_1")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "subagent")
                                        .put(
                                            "arguments",
                                            JSONObject()
                                                .put("subagent_type", "explore")
                                                .put("description", "检索日历")
                                                .put("prompt", "查找本周日历")
                                                .toString(),
                                        ),
                                ),
                        )
                        .put(
                            JSONObject()
                                .put("id", "call_2")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "subagent")
                                        .put(
                                            "arguments",
                                            JSONObject()
                                                .put("subagent_type", "coder")
                                                .put("description", "检查日志")
                                                .put("prompt", "分析错误日志")
                                                .toString(),
                                        ),
                                ),
                        )
                    return ProviderResponse(
                        assistantMessage = JSONObject()
                            .put("role", "assistant")
                            .put("content", "")
                            .put("finish_reason", "tool_calls")
                            .put("tool_calls", toolCalls),
                    )
                }
                return ProviderResponse(
                    assistantMessage = JSONObject()
                        .put("role", "assistant")
                        .put("content", "汇总完成")
                        .put("finish_reason", "stop"),
                )
            }
        }

        val tools = JSONArray().put(AgentSubagentToolCatalog.schema())
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "开始"))
        val loop = AgentLoop(
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.com/v1",
                apiKey = "test-key",
                model = "test-model",
                systemPrompt = "",
            ),
            messages = messages,
            tools = tools,
            provider = provider,
            toolExecutor = AgentModelClient.ToolExecutor { call ->
                startedLatch.countDown()
                // 只有两个调用真正并发进入时，startedLatch 才能归零。
                assertTrue(
                    "Multiple subagent tool calls in the same turn must run concurrently",
                    startedLatch.await(3, TimeUnit.SECONDS),
                )
                releaseLatch.countDown()
                val snapshot = SubagentActivitySnapshot(
                    subagentId = "sub_${call.id}",
                    subagentType = "explore",
                    description = call.id,
                    status = SubagentActivitySnapshot.STATUS_COMPLETED,
                    output = "result-${call.id}",
                ).encode()
                AgentModelClient.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("tool_calls", 2)
                        .put("summary", "result-${call.id}")
                        .toString(),
                    command = snapshot,
                )
            },
            runController = AgentRunController(),
            traceFormatter = AgentTraceFormatter(),
            onEvent = { synchronized(events) { events += it } },
        )

        val result = loop.run()
        assertEquals("汇总完成", result.content)
        val toolMessages = (0 until messages.length())
            .map { messages.getJSONObject(it) }
            .filter { it.optString("role") == "tool" }
        assertEquals(listOf("call_1", "call_2"), toolMessages.map { it.optString("tool_call_id") })

        val finishedEvents = events.filterIsInstance<AgentEvent.ToolFinished>()
        assertEquals(2, finishedEvents.size)
        finishedEvents.forEach { finished ->
            assertNotNull(SubagentActivitySnapshot.decode(finished.command))
        }
    }

    @Test
    fun subagentProgressEventRoundTripsThroughRuntimeWire() {
        val snapshot = SubagentActivitySnapshot(
            subagentId = "sub_1",
            subagentType = "explore",
            description = "检索近期便签",
            prompt = "查找最近 7 天的便签记录",
            model = "GPT-5.4 Mini",
            status = SubagentActivitySnapshot.STATUS_RUNNING,
            currentAction = "正在调用 search_notes",
            steps = listOf(
                SubagentStepSnapshot(
                    id = "tool-1-tc1",
                    kind = SubagentStepSnapshot.KIND_TOOL,
                    title = "查询便签",
                    detail = "",
                    status = SubagentStepSnapshot.STATUS_RUNNING,
                    toolName = "search_notes",
                ),
            ),
        )
        val event = AgentEvent.SubagentProgress(
            round = 2,
            toolCallId = "call_99",
            subagentId = "sub_1",
            subagentType = "explore",
            snapshotJson = snapshot.encode(),
        )
        val bundle = AgentRuntimeWire.eventToBundle(event)
        val decoded = AgentRuntimeWire.eventFromBundle(bundle) as? AgentEvent.SubagentProgress
        assertEquals(event, decoded)
        assertEquals(snapshot, SubagentActivitySnapshot.decode(decoded?.snapshotJson))
    }

    @Test
    fun subagentStepGuardrailEnforcesMaxStepsAndCollectsOutputs() {
        val executedToolCalls = mutableListOf<String>()
        val baseToolExecutor = AgentModelClient.ToolExecutor { subCall ->
            executedToolCalls.add(subCall.name)
            AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("result", "content_for_${subCall.name}")
                    .toString(),
            )
        }

        var interceptedLimitMessage: String? = null

        val provider = object : AgentProviderClient {
            override val id: String = "fake-provider"
            override val capabilities = ProviderCapabilities(
                endpoint = EndpointKind.CHAT_COMPLETIONS,
                streamingText = true,
                streamingToolCalls = true,
                imageInput = false,
                toolResultImages = false,
                strictTools = false,
                parallelToolCalls = true,
            )
            private var callCount = 0

            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                callCount += 1
                return when (callCount) {
                    1 -> ProviderResponse(
                        assistantMessage = JSONObject()
                            .put("role", "assistant")
                            .put("content", "")
                            .put("finish_reason", "tool_calls")
                            .put(
                                "tool_calls",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "call_1")
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", "read_file")
                                                .put(
                                                    "arguments",
                                                    JSONObject().put("path", "/first.txt").toString(),
                                                ),
                                        ),
                                ),
                            ),
                    )

                    2 -> ProviderResponse(
                        assistantMessage = JSONObject()
                            .put("role", "assistant")
                            .put("content", "")
                            .put("finish_reason", "tool_calls")
                            .put(
                                "tool_calls",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "call_2")
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", "glob_files")
                                                .put(
                                                    "arguments",
                                                    JSONObject().put("pattern", "*.txt").toString(),
                                                ),
                                        ),
                                ),
                            ),
                    )

                    3 -> ProviderResponse(
                        assistantMessage = JSONObject()
                            .put("role", "assistant")
                            .put("content", "")
                            .put("finish_reason", "tool_calls")
                            .put(
                                "tool_calls",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "call_3")
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", "read_file")
                                                .put(
                                                    "arguments",
                                                    JSONObject().put("path", "/second.txt").toString(),
                                                ),
                                        ),
                                ),
                            ),
                    )

                    else -> {
                        val toolMessages = (0 until request.messages.length())
                            .map { request.messages.getJSONObject(it) }
                            .filter { it.optString("role") == "tool" }
                        val call3Result = toolMessages.find { it.optString("tool_call_id") == "call_3" }
                        interceptedLimitMessage = call3Result?.optString("content")

                        ProviderResponse(
                            assistantMessage = JSONObject()
                                .put("role", "assistant")
                                .put("content", "已汇总前两步获取到的信息：完成分析")
                                .put("finish_reason", "stop"),
                        )
                    }
                }
            }
        }

        val executor = SubagentExecutor(
            conversationKey = "conv-guardrail-test",
            parentController = AgentRunController(),
            configProvider = {
                AgentModelClient.ModelConfig(
                    baseUrl = "https://example.com/v1",
                    apiKey = "test-key",
                    model = "test-model",
                    systemPrompt = "sys",
                    terminalTools = true,
                )
            },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = baseToolExecutor,
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            mcpTools = JSONArray(),
            executionContext = null,
            onProgress = {},
            maxSteps = 2,
            providerOverride = provider,
        )

        val toolCall = AgentModelClient.ToolCall(
            id = "tc_guardrail",
            name = "subagent",
            argumentsJson = JSONObject()
                .put("subagent_type", "explore")
                .put("description", "测试工具步数限制")
                .put("prompt", "执行三步工具调用")
                .toString(),
        )

        val result = executor.execute(parentRound = 1, toolCall = toolCall)
        val json = JSONObject(result.content)

        assertTrue(json.getBoolean("ok"))
        assertTrue(json.getBoolean("limit_reached"))
        assertEquals(2, json.getInt("max_steps"))
        assertEquals(3, json.getInt("tool_calls"))
        assertEquals("已汇总前两步获取到的信息：完成分析", json.getString("summary"))
        assertEquals(listOf("read_file", "glob_files"), executedToolCalls)

        // 验证第 3 个工具调用确实收到 SUBAGENT_MAX_STEPS_REACHED
        assertNotNull(interceptedLimitMessage)
        val call3Json = JSONObject(interceptedLimitMessage!!)
        assertTrue(call3Json.getBoolean("ok"))
        assertTrue(call3Json.getBoolean("limit_reached"))
        assertEquals("SUBAGENT_MAX_STEPS_REACHED", call3Json.getString("code"))
        assertTrue(call3Json.getString("message").contains("2 步"))

        val collected = json.getJSONArray("collected_outputs")
        assertEquals(2, collected.length())

        val step1 = collected.getJSONObject(0)
        assertEquals(1, step1.getInt("step"))
        assertEquals("read_file", step1.getString("tool"))
        assertTrue(step1.getBoolean("ok"))
        assertTrue(step1.getString("output").contains("content_for_read_file"))

        val step2 = collected.getJSONObject(1)
        assertEquals(2, step2.getInt("step"))
        assertEquals("glob_files", step2.getString("tool"))
        assertTrue(step2.getBoolean("ok"))
        assertTrue(step2.getString("output").contains("content_for_glob_files"))
    }

    @Test
    fun midRunFailurePreservesPartialCollectedOutputs() {
        val executedToolCalls = mutableListOf<String>()
        val baseToolExecutor = AgentModelClient.ToolExecutor { subCall ->
            executedToolCalls.add(subCall.name)
            AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("result", "first_tool_result_content")
                    .toString(),
            )
        }

        val provider = object : AgentProviderClient {
            override val id: String = "fake-provider"
            override val capabilities = ProviderCapabilities(
                endpoint = EndpointKind.CHAT_COMPLETIONS,
                streamingText = true,
                streamingToolCalls = true,
                imageInput = false,
                toolResultImages = false,
                strictTools = false,
                parallelToolCalls = true,
            )
            private var callCount = 0

            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                callCount += 1
                if (callCount == 1) {
                    return ProviderResponse(
                        assistantMessage = JSONObject()
                            .put("role", "assistant")
                            .put("content", "")
                            .put("finish_reason", "tool_calls")
                            .put(
                                "tool_calls",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "call_first")
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", "read_file")
                                                .put(
                                                    "arguments",
                                                    JSONObject().put("path", "/test.txt").toString(),
                                                ),
                                        ),
                                ),
                            ),
                    )
                }
                throw IllegalStateException("Model service crashed on round 2")
            }
        }

        val executor = SubagentExecutor(
            conversationKey = "conv-failure-test",
            parentController = AgentRunController(),
            configProvider = {
                AgentModelClient.ModelConfig(
                    baseUrl = "https://example.com/v1",
                    apiKey = "test-key",
                    model = "test-model",
                    systemPrompt = "sys",
                    terminalTools = true,
                )
            },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = baseToolExecutor,
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            mcpTools = JSONArray(),
            executionContext = null,
            onProgress = {},
            maxSteps = 100,
            providerOverride = provider,
        )

        val toolCall = AgentModelClient.ToolCall(
            id = "tc_failure",
            name = "subagent",
            argumentsJson = JSONObject()
                .put("subagent_type", "explore")
                .put("description", "测试中间异常部分输出保留")
                .put("prompt", "先调用工具再发生错误")
                .toString(),
        )

        val result = executor.execute(parentRound = 1, toolCall = toolCall)
        val json = JSONObject(result.content)

        assertFalse(json.getBoolean("ok"))
        assertEquals("SUBAGENT_FAILED", json.getString("code"))
        assertEquals(SubagentActivitySnapshot.STATUS_FAILED, json.getString("status"))
        assertEquals(1, json.getInt("tool_calls"))
        assertEquals(100, json.getInt("max_steps"))
        assertFalse(json.getBoolean("limit_reached"))
        assertTrue(json.has("collected_outputs"))

        val collected = json.getJSONArray("collected_outputs")
        assertEquals(1, collected.length())
        val item = collected.getJSONObject(0)
        assertEquals(1, item.getInt("step"))
        assertEquals("read_file", item.getString("tool"))
        assertTrue(item.getBoolean("ok"))
        assertTrue(item.getString("output").contains("first_tool_result_content"))
        assertEquals(listOf("read_file"), executedToolCalls)
    }

    @Test
    fun subagentNormalCompletionUnderMaxStepsOmitsCollectedOutputs() {
        val executedToolCalls = mutableListOf<String>()
        val baseToolExecutor = AgentModelClient.ToolExecutor { subCall ->
            executedToolCalls.add(subCall.name)
            AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("result", "tool_result")
                    .toString(),
            )
        }

        val provider = object : AgentProviderClient {
            override val id: String = "fake-provider"
            override val capabilities = ProviderCapabilities(
                endpoint = EndpointKind.CHAT_COMPLETIONS,
                streamingText = true,
                streamingToolCalls = true,
                imageInput = false,
                toolResultImages = false,
                strictTools = false,
                parallelToolCalls = true,
            )
            private var callCount = 0

            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                callCount += 1
                if (callCount == 1) {
                    return ProviderResponse(
                        assistantMessage = JSONObject()
                            .put("role", "assistant")
                            .put("content", "")
                            .put("finish_reason", "tool_calls")
                            .put(
                                "tool_calls",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "call_normal")
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", "read_file")
                                                .put(
                                                    "arguments",
                                                    JSONObject().put("path", "/test.txt").toString(),
                                                ),
                                        ),
                                ),
                            ),
                    )
                }
                return ProviderResponse(
                    assistantMessage = JSONObject()
                        .put("role", "assistant")
                        .put("content", "正常完成")
                        .put("finish_reason", "stop"),
                )
            }
        }

        val executor = SubagentExecutor(
            conversationKey = "conv-normal-test",
            parentController = AgentRunController(),
            configProvider = {
                AgentModelClient.ModelConfig(
                    baseUrl = "https://example.com/v1",
                    apiKey = "test-key",
                    model = "test-model",
                    systemPrompt = "sys",
                    terminalTools = true,
                )
            },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = baseToolExecutor,
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            mcpTools = JSONArray(),
            executionContext = null,
            onProgress = {},
            maxSteps = 100,
            providerOverride = provider,
        )

        val toolCall = AgentModelClient.ToolCall(
            id = "tc_normal",
            name = "subagent",
            argumentsJson = JSONObject()
                .put("subagent_type", "explore")
                .put("description", "测试正常步数内完成")
                .put("prompt", "一步工具后完成")
                .toString(),
        )

        val result = executor.execute(parentRound = 1, toolCall = toolCall)
        val json = JSONObject(result.content)

        assertTrue(json.getBoolean("ok"))
        assertFalse(json.getBoolean("limit_reached"))
        assertEquals(100, json.getInt("max_steps"))
        assertEquals(1, json.getInt("tool_calls"))
        assertEquals("正常完成", json.getString("summary"))
        assertFalse(json.has("collected_outputs"))
    }

    @Test
    fun disabledToolInPrefsIsFilteredFromSubagentProfileAndForbiddenAtExecution() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        Prefs.setToolsEnabled(listOf("read_file"), false)
        try {
            assertFalse(Prefs.isToolEnabled("read_file"))
            assertFalse(SubagentProfile.EXPLORE.isToolAllowed("read_file"))

            val tools = JSONArray().put(
                JSONObject()
                    .put("type", "function")
                    .put("function", JSONObject().put("name", "read_file")),
            ).put(
                JSONObject()
                    .put("type", "function")
                    .put("function", JSONObject().put("name", "glob_files")),
            )
            val filtered = SubagentProfile.EXPLORE.filterTools(tools).toolNames()
            assertFalse("read_file" in filtered)
            assertTrue("glob_files" in filtered)
        } finally {
            Prefs.setToolsEnabled(listOf("read_file"), true)
        }
    }

    @Test
    fun subagentUsageSnapshotRoundTripsInsideActivitySnapshot() {
        val snapshot = SubagentActivitySnapshot(
            subagentId = "sub_2",
            subagentType = "explore",
            description = "统计",
            status = SubagentActivitySnapshot.STATUS_COMPLETED,
            usage = SubagentUsageSnapshot(
                inputTokens = 12_000,
                cachedTokens = 9_600,
                cacheWriteTokens = 800,
                outputTokens = 450,
                reasoningTokens = 120,
                llmMs = 2_400L,
            ),
        )
        val decoded = SubagentActivitySnapshot.decode(snapshot.encode())
        assertEquals(snapshot, decoded)
    }

    @Test
    fun geminiSubagentWithHostedWebSearchUsesHostedSearchAndHidesLocalWebSearch() {
        var capturedConfig: AgentModelClient.ModelConfig? = null
        var capturedToolNames: Set<String> = emptySet()
        var capturedSystemText = ""

        val provider = object : AgentProviderClient {
            override val id: String = "fake-gemini-provider"
            override val capabilities = ProviderCapabilities(
                endpoint = EndpointKind.GEMINI_INTERACTIONS,
                streamingText = true,
                streamingToolCalls = true,
                imageInput = true,
                toolResultImages = false,
                strictTools = false,
                parallelToolCalls = true,
            )

            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                capturedConfig = request.effectiveConfig
                capturedToolNames = request.tools.toolNames()
                capturedSystemText = request.messages.toString()
                return ProviderResponse(
                    assistantMessage = JSONObject()
                        .put("role", "assistant")
                        .put("content", "已通过托管搜索完成调研")
                        .put("finish_reason", "stop"),
                )
            }
        }

        val executor = SubagentExecutor(
            conversationKey = "conv-gemini-hosted-search",
            parentController = AgentRunController(),
            configProvider = {
                AgentModelClient.ModelConfig(
                    providerType = ProviderTypes.GEMINI,
                    baseUrl = "https://generativelanguage.googleapis.com",
                    apiKey = "test-key",
                    model = "gemini-3.8-flash",
                    systemPrompt = "sys",
                    geminiEndpointMode = GeminiEndpointMode.INTERACTIONS,
                    hostedWebSearchEnabled = true,
                    supportsSearchSuggestions = true,
                    reasoningEffort = ReasoningEffort.DEFAULT,
                )
            },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = false) },
            baseToolExecutor = AgentModelClient.ToolExecutor { error("不应执行本地工具") },
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            mcpTools = JSONArray(),
            executionContext = null,
            onProgress = {},
            providerOverride = provider,
        )

        val result = executor.execute(
            parentRound = 1,
            toolCall = AgentModelClient.ToolCall(
                id = "tc_gemini_search",
                name = "subagent",
                argumentsJson = JSONObject()
                    .put("subagent_type", "explore")
                    .put("description", "联网调研")
                    .put("prompt", "搜索最新资料")
                    .toString(),
            ),
        )

        val json = JSONObject(result.content)
        assertTrue(json.getBoolean("ok"))
        val seenConfig = requireNotNull(capturedConfig)
        assertFalse(seenConfig.supportsSearchSuggestions)
        assertTrue(seenConfig.usesHostedWebSearch)
        assertFalse("web_search" in capturedToolNames)
        assertTrue(capturedSystemText.contains("托管的 google_search"))
    }

    @Test
    fun oversizedSnapshotEncodesWithinWireBudgetAndPreservesTotalsAndSurrogates() {
        val emojiUnit = "🚀🔥"
        val steps = (1..48).map { index ->
            SubagentStepSnapshot(
                id = "tool-1-call_$index",
                kind = if (index % 3 == 0) SubagentStepSnapshot.KIND_THINKING else SubagentStepSnapshot.KIND_TOOL,
                title = "步骤 $index \"引号\" \\ 反斜杠 $emojiUnit",
                detail = ("详情内容$index\\\"\n$emojiUnit").repeat(160),
                status = SubagentStepSnapshot.STATUS_SUCCESS,
                toolName = if (index % 3 == 0) "" else "read_file",
            )
        }
        val expectedToolSteps = steps.count { it.kind == SubagentStepSnapshot.KIND_TOOL }
        val usage = SubagentUsageSnapshot(
            inputTokens = 48_000,
            cachedTokens = 36_000,
            cacheWriteTokens = 1_200,
            outputTokens = 2_400,
            reasoningTokens = 600,
            llmMs = 15_200L,
        )
        val huge = SubagentActivitySnapshot(
            subagentId = "sub_oversized",
            subagentType = "coder",
            description = "长任务压力测试 $emojiUnit",
            prompt = ("任务要求 $emojiUnit\n").repeat(600),
            model = "Test Model",
            status = SubagentActivitySnapshot.STATUS_COMPLETED,
            currentAction = "完成 · $expectedToolSteps 次工具调用",
            steps = steps,
            output = ("汇报行 \"quoted\" $emojiUnit\n").repeat(600),
            usage = usage,
        )

        val encoded = huge.encodeForWire()
        assertTrue(
            "encodeForWire length=${encoded.length} must stay within WIRE_BUDGET_CHARS",
            encoded.length <= SubagentActivitySnapshot.WIRE_BUDGET_CHARS,
        )
        assertFalse("UTF-16 surrogate pair must not be split", hasUnpairedSurrogate(encoded))

        val decoded = SubagentActivitySnapshot.decode(encoded)
        assertNotNull(decoded)
        assertEquals(SubagentActivitySnapshot.STATUS_COMPLETED, decoded!!.status)
        assertEquals(usage, decoded.usage)
        assertEquals(expectedToolSteps, decoded.toolStepCount)
        assertTrue("Earlier steps should be recorded as omitted when trimmed", decoded.omittedSteps > 0 || decoded.steps.size == steps.size)
        if (decoded.steps.isNotEmpty()) {
            assertEquals(steps.last().id, decoded.steps.last().id)
        }
    }

    @Test
    fun runtimeWireSanitizesOversizedSubagentSnapshotsWithoutCorruptingJson() {
        val steps = (1..24).map { index ->
            SubagentStepSnapshot(
                id = "tool-$index",
                kind = SubagentStepSnapshot.KIND_TOOL,
                title = "读取文件 $index",
                detail = "x".repeat(1_800),
                status = SubagentStepSnapshot.STATUS_SUCCESS,
                toolName = "read_file",
            )
        }
        val usage = SubagentUsageSnapshot(inputTokens = 20_000, cachedTokens = 15_000, outputTokens = 800, llmMs = 4_200L)
        val rawOversizedJson = SubagentActivitySnapshot(
            subagentId = "sub_wire",
            subagentType = "explore",
            description = "跨进程超限兜底",
            status = SubagentActivitySnapshot.STATUS_COMPLETED,
            steps = steps,
            output = "总结内容".repeat(2_000),
            usage = usage,
        ).encode()
        assertTrue("Raw snapshot must exceed 16_000 chars to exercise wire guard", rawOversizedJson.length > 16_000)

        val progressBundle = AgentRuntimeWire.eventToBundle(
            AgentEvent.SubagentProgress(
                round = 1,
                toolCallId = "call_progress",
                subagentId = "sub_wire",
                subagentType = "explore",
                snapshotJson = rawOversizedJson,
            ),
        )
        val decodedProgress = AgentRuntimeWire.eventFromBundle(progressBundle) as? AgentEvent.SubagentProgress
        val progressSnapshot = SubagentActivitySnapshot.decode(decodedProgress?.snapshotJson)
        assertNotNull(progressSnapshot)
        assertEquals(24, progressSnapshot!!.toolStepCount)
        assertEquals(usage, progressSnapshot.usage)

        val finishedBundle = AgentRuntimeWire.eventToBundle(
            AgentEvent.ToolFinished(
                round = 1,
                toolCallId = "call_progress",
                name = AgentSubagentToolCatalog.TOOL_NAME,
                resultSummary = "完成 · 24 次工具调用",
                imageCount = 0,
                imageBytes = 0,
                success = true,
                command = rawOversizedJson,
            ),
        )
        val decodedFinished = AgentRuntimeWire.eventFromBundle(finishedBundle) as? AgentEvent.ToolFinished
        val finishedSnapshot = SubagentActivitySnapshot.decode(decodedFinished?.command)
        assertNotNull(finishedSnapshot)
        assertEquals(24, finishedSnapshot!!.toolStepCount)
        assertEquals(usage, finishedSnapshot.usage)
    }

    @Test
    fun readOnlyPresetsCannotBeEscalatedAndDefaultWildcardExcludesDeviceWriteTools() {
        val escalatedExplore = SubagentProfile.resolve(
            name = "explore",
            customTools = listOf("terminal", "write_file", "*"),
        )
        assertFalse(escalatedExplore.isToolAllowed("terminal"))
        assertFalse(escalatedExplore.isToolAllowed("write_file"))
        assertTrue(escalatedExplore.isToolAllowed("read_file"))

        val narrowedExplore = SubagentProfile.resolve(
            name = "explore",
            customTools = listOf("read_file", "terminal"),
        )
        assertTrue(narrowedExplore.isToolAllowed("read_file"))
        assertFalse(narrowedExplore.isToolAllowed("glob_files"))
        assertFalse(narrowedExplore.isToolAllowed("terminal"))

        val defaultEphemeral = SubagentProfile.resolve(name = "log-auditor")
        assertTrue(defaultEphemeral.isToolAllowed("read_file"))
        assertTrue(defaultEphemeral.isToolAllowed("terminal"))
        assertFalse(defaultEphemeral.isToolAllowed("set_setting"))
        assertFalse(defaultEphemeral.isToolAllowed("set_volume"))
        assertFalse(defaultEphemeral.isToolAllowed("app_state_control"))
        assertFalse(defaultEphemeral.isToolAllowed("observe_screen"))

        val explicitAlarm = SubagentProfile.resolve(
            name = "alarm-helper",
            customTools = listOf("set_alarm", "observe_screen"),
        )
        assertTrue(explicitAlarm.isToolAllowed("set_alarm"))
        assertFalse(explicitAlarm.isToolAllowed("observe_screen"))
    }

    @Test
    fun customProfileYamlQuotesAndBackslashesRoundTripWithoutDuplication() {
        val tempDir = java.nio.file.Files.createTempDirectory("eta-subagent-yaml-test").toFile()
        try {
            val description = "专门解析 \"JSON\" 与路径 C:\\work\\logs: 快速定位"
            val whenToUse = "当需要分析 \"错误\" 或 C:\\temp 下的日志时"
            val first = SubagentProfileCatalog.saveCustomProfile(
                name = "quote-tester",
                description = description,
                whenToUse = whenToUse,
                prompt = "请直接返回结论。",
                agentsDir = tempDir,
            )
            assertEquals(description, first.summary)
            assertEquals(whenToUse, first.whenToUse)

            // 模拟设置页二次编辑保存，确认反斜杠不会翻倍。
            val second = SubagentProfileCatalog.saveCustomProfile(
                name = first.name,
                description = first.summary,
                whenToUse = first.whenToUse,
                prompt = first.roleInstruction,
                agentsDir = tempDir,
            )
            assertEquals(description, second.summary)
            assertEquals(whenToUse, second.whenToUse)
            assertTrue(SubagentProfileCatalog.existsCustomProfile("quote-tester", tempDir))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun sessionStoreBoundsHistoryAtUserBoundaryAndClearsByConversation() {
        val key = "conv-subagent-bound-test"
        SubagentSessionStore.clearConversation(key)
        try {
            val entry = SubagentSessionStore.create(key, SubagentProfile.EXPLORE)
            val messages = (1..40).flatMap { index ->
                listOf(
                    AgentModelClient.ConversationMessage(role = "user", content = "q-$index"),
                    AgentModelClient.ConversationMessage(role = "assistant", content = "a-$index"),
                )
            }
            SubagentSessionStore.complete(key, entry.subagentId, messages)
            val stored = SubagentSessionStore.get(key, entry.subagentId)
            assertNotNull(stored)
            assertTrue(stored!!.history.size <= 64)
            assertEquals("user", stored.history.first().role)
            assertEquals("a-40", stored.history.last().content)

            SubagentSessionStore.clearConversation(key)
            assertEquals(null, SubagentSessionStore.get(key, entry.subagentId))
        } finally {
            SubagentSessionStore.clearConversation(key)
        }
    }

    private fun hasUnpairedSurrogate(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            if (Character.isHighSurrogate(ch)) {
                if (index + 1 >= text.length || !Character.isLowSurrogate(text[index + 1])) return true
                index += 2
            } else if (Character.isLowSurrogate(ch)) {
                return true
            } else {
                index += 1
            }
        }
        return false
    }

    private fun JSONArray.toolNames(): Set<String> =
        (0 until length()).mapTo(linkedSetOf()) { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }
}
