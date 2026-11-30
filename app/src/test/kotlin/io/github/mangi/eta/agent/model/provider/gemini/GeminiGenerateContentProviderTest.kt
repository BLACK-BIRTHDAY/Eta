package io.github.mangi.eta.agent.model.provider.gemini

import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.SignedToolContext
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.ProviderClientFactory
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.CustomBody
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.ReasoningEffort
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiGenerateContentProviderTest {

    @Test
    fun providerClientFactoryDispatchesDualProtocolCorrectly() {
        val baseConfig = AgentModelClient.ModelConfig(
            providerType = ProviderTypes.GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "test-api-key",
            model = "gemini-3.8-flash",
            systemPrompt = "",
        )

        // 1. Default AI_STUDIO routes to GeminiInteractionsProvider
        val clientDefault = ProviderClientFactory.getClient(baseConfig)
        assertEquals(GeminiInteractionsProvider, clientDefault)

        // 2. Explicit GENERATE_CONTENT routes to GeminiGenerateContentProvider
        val clientGenContent = ProviderClientFactory.getClient(
            baseConfig.copy(geminiEndpointMode = GeminiEndpointMode.GENERATE_CONTENT)
        )
        assertEquals(GeminiGenerateContentProvider, clientGenContent)

        // 3. Explicit INTERACTIONS / AI_STUDIO mode routes to GeminiInteractionsProvider
        val clientInteractions = ProviderClientFactory.getClient(
            baseConfig.copy(geminiEndpointMode = GeminiEndpointMode.INTERACTIONS)
        )
        assertEquals(GeminiInteractionsProvider, clientInteractions)

        // 4. Explicit VERTEX_AI mode routes to VertexGenerateContentProvider
        val clientVertex = ProviderClientFactory.getClient(
            baseConfig.copy(geminiEndpointMode = GeminiEndpointMode.VERTEX_AI)
        )
        assertEquals(VertexGenerateContentProvider, clientVertex)
    }

    @Test
    fun streamingParsesGroundingMetadataIntoSearchSuggestionsAndCitations() {
        val groundingChunk = JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject()
                    .put(
                        "content",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put("text", "Google 是一家跨国科技公司。")
                            )
                        )
                    )
                    .put(
                        "groundingMetadata",
                        JSONObject()
                            .put("webSearchQueries", JSONArray().put("Google 简介"))
                            .put(
                                "searchEntryPoint",
                                JSONObject().put("renderedContent", "<style>.chip{}</style><div>搜索建议</div>")
                            )
                            .put(
                                "groundingChunks",
                                JSONArray().put(
                                    JSONObject().put(
                                        "web",
                                        JSONObject()
                                            .put("uri", "https://www.google.com")
                                            .put("title", "Google 官网")
                                    )
                                )
                            )
                            .put(
                                "groundingSupports",
                                JSONArray().put(
                                    JSONObject()
                                        .put("groundingChunkIndices", JSONArray().put(0))
                                        .put(
                                            "segment",
                                            JSONObject()
                                                .put("startIndex", 0)
                                                .put("endIndex", 6)
                                        )
                                )
                            )
                    )
                    .put("finishReason", "STOP")
            )
        )

        val events = mutableListOf<ProviderEvent>()
        withSseServer(
            writeBody = { output ->
                output.write("data: $groundingChunk\n\n".toByteArray())
                output.write("data: [DONE]\n\n".toByteArray())
                output.flush()
            }
        ) { baseUrl ->
            val request = ProviderRequest(
                config = AgentModelClient.ModelConfig(
                    providerSourceType = "gemini",
                    baseUrl = baseUrl,
                    apiKey = "test-key",
                    model = "gemini-3.8-flash",
                    systemPrompt = "",
                    hostedWebSearchEnabled = true,
                ),
                messages = JSONArray().put(JSONObject().put("role", "user").put("content", "介绍 Google")),
                tools = JSONArray()
            )

            val response = GeminiGenerateContentProvider.complete(request, AgentRunController(), events::add)
            val assistant = response.assistantMessage

            // 1. SearchSuggestions event is emitted
            val suggestions = events.filterIsInstance<ProviderEvent.SearchSuggestions>()
            assertEquals(1, suggestions.size)
            assertEquals("<style>.chip{}</style><div>搜索建议</div>", suggestions[0].html)

            // 2. Pending suggestions attached to assistant
            val pending = GeminiEphemeralState.pendingSuggestions(assistant)
            assertEquals(1, pending.length())
            assertEquals("<style>.chip{}</style><div>搜索建议</div>", pending.getString(0))

            // 3. Citations formatted into assistant content
            val content = assistant.getString("content")
            assertTrue("content should include citation link: $content", content.contains("[[1]](<https://www.google.com>)"))
        }
    }

    @Test
    fun streamingCapturesThoughtSignatureAcrossChunksAndAttachesToToolCall() {
        val testSig = "EpoGCpcGAXLI2nxRealCryptographicSignatureFromGoogle"
        withSseServer(
            writeBody = { output ->
                // Chunk 1: 思考流及签名
                output.write(
                    geminiSseChunk(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject()
                                        .put("thought", true)
                                        .put("text", "正在深度权衡...")
                                        .put("thoughtSignature", testSig)
                                )
                            )
                        )
                    ).toByteArray()
                )
                output.flush()

                // Chunk 2: 意图简报普通文本（无签名）
                output.write(
                    geminiSseChunk(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put("text", "正在为您检索相关信息...")
                                )
                            )
                        )
                    ).toByteArray()
                )
                output.flush()

                // Chunk 3: 工具调用（自身 chunk 无签名）
                output.write(
                    geminiSseChunk(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "functionCall",
                                        JSONObject()
                                            .put("name", "skills_read")
                                            .put("args", JSONObject().put("skillId", "agent-reach"))
                                    )
                                )
                            )
                        ),
                        finishReason = "STOP"
                    ).toByteArray()
                )
                output.flush()
                output.write("data: [DONE]\n\n".toByteArray())
            }
        ) { baseUrl ->
            val request = providerRequest(baseUrl)
            val response = GeminiGenerateContentProvider.complete(request, AgentRunController()) {}
            val assistant = response.assistantMessage

            // 验证顶层与 tool_call 均成功捕获跨 chunk 传递的真实签名
            assertEquals(testSig, assistant.optString("thoughtSignature"))
            val toolCalls = assistant.getJSONArray("tool_calls")
            assertEquals(1, toolCalls.length())
            val firstCall = toolCalls.getJSONObject(0)
            assertEquals(testSig, firstCall.optString("thoughtSignature"))
            assertEquals("skills_read", firstCall.getJSONObject("function").getString("name"))
        }
    }

    @Test
    fun convertAssistantContentPutsSignatureOnAnchorAndDoesNotUseFakeSentinel() {
        val testSig = "EpoGCpcGAXLI2nxRealCryptographicSignatureFromGoogle"
        val message = JSONObject()
            .put("role", "assistant")
            .put("content", "正在为您检索相关信息...")
            .put("reasoning", "内部权衡过程")
            .put("thoughtSignature", testSig)
            .put(
                "tool_calls",
                JSONArray().put(
                    JSONObject()
                        .put("id", "call_123")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "skills_read")
                                .put("arguments", "{\"skillId\":\"agent-reach\"}")
                        )
                        .put("thoughtSignature", testSig)
                )
            )

        val parts = GeminiGenerateContentProvider.convertAssistantContent(
            message = message,
            sessionFallbackSig = null,
            isOfficialGoogle = false,
        )

        // 验证第三方代理网关 parts 结构：
        // 1. 思考块：thought=true, text="内部权衡过程", 无签名（对齐官方）
        // 2. 权威锚点：首个非思考 Part 为 functionCall，且 thoughtSignature=testSig
        // 3. 动作意图文本块：text="正在为您检索相关信息..."
        assertEquals(3, parts.length())

        val thoughtPart = parts.getJSONObject(0)
        assertTrue(thoughtPart.optBoolean("thought"))
        assertEquals("内部权衡过程", thoughtPart.getString("text"))
        assertFalse(thoughtPart.has("thoughtSignature"))

        val fnPart = parts.getJSONObject(1)
        assertTrue(fnPart.has("functionCall"))
        assertEquals(testSig, fnPart.getString("thoughtSignature"))

        val textPart = parts.getJSONObject(2)
        assertEquals("正在为您检索相关信息...", textPart.getString("text"))
        assertFalse(textPart.has("thoughtSignature"))

        // 验证绝不包含任何 skip_thought_signature_validator
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            assertFalse(p.optString("thoughtSignature") == "skip_thought_signature_validator")
            assertFalse(p.optString("thought_signature") == "skip_thought_signature_validator")
        }
    }

    @Test
    fun convertAssistantContentWithoutSignatureNeverInjectsBlockedSentinel() {
        val message = JSONObject()
            .put("role", "assistant")
            .put("content", "简单回答")
            .put(
                "tool_calls",
                JSONArray().put(
                    JSONObject()
                        .put("id", "call_456")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "get_current_context")
                                .put("arguments", "{}")
                        )
                )
            )

        val parts = GeminiGenerateContentProvider.convertAssistantContent(
            message = message,
            sessionFallbackSig = null,
            isOfficialGoogle = false,
        )

        assertEquals(2, parts.length())
        val fnPart = parts.getJSONObject(0)
        assertFalse(fnPart.has("thoughtSignature"))
        assertFalse(fnPart.has("thought_signature"))
    }

    @Test
    fun multiTurnToolCallingInheritsSessionSignatureWhenSubsequentRoundHasNoSignature() {
        val sessionSig = "EpoGCpcGAXLI2nxSessionLevelCryptographicSignature"
        // 模拟第 2 轮工具调用消息（自身没有 thoughtSignature）
        val round2Message = JSONObject()
            .put("role", "assistant")
            .put(
                "tool_calls",
                JSONArray().put(
                    JSONObject()
                        .put("id", "call_789")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", "skills_read_resource")
                                .put("arguments", "{\"relativePath\":\"references/dev.md\"}")
                        )
                )
            )

        val parts = GeminiGenerateContentProvider.convertAssistantContent(
            message = round2Message,
            sessionFallbackSig = sessionSig,
            isOfficialGoogle = false,
        )

        assertEquals(1, parts.length())
        val fnPart = parts.getJSONObject(0)
        assertTrue(fnPart.has("functionCall"))
        assertEquals("skills_read_resource", fnPart.getJSONObject("functionCall").getString("name"))
        // 关键：无缝继承前序轮次的有效签名，杜绝 400
        assertEquals(sessionSig, fnPart.getString("thoughtSignature"))
    }

    @Test
    fun buildRequestJsonProjectsAndPreservesCombinatorToolSchemas() {
        val tools = JSONArray("""[
            {
                "type": "function",
                "function": {
                    "name": "fetch_url",
                    "description": "Fetch URL content",
                    "parameters": {
                        "type": "object",
                        "properties": {
                            "url": { "type": "string" },
                            "document_id": { "type": "string" },
                            "offset_chars": { "type": "integer" }
                        },
                        "oneOf": [
                            { "required": ["url"] },
                            { "required": ["document_id"] }
                        ]
                    }
                }
            }
        ]""")

        val baseConfig = AgentModelClient.ModelConfig(
            providerSourceType = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "test-key",
            model = "gemini-3.8-flash",
            systemPrompt = "",
        )

        val request = GeminiGenerateContentProvider.buildRequestJson(
            config = baseConfig,
            tools = tools,
        )

        val toolsArr = request.getJSONArray("tools")
        val fnDecls = toolsArr.getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals(1, fnDecls.length())
        val params = fnDecls.getJSONObject(0).getJSONObject("parameters")
        assertTrue("parameters should contain projected oneOf", params.has("oneOf"))
        val oneOf = params.getJSONArray("oneOf")
        assertEquals(2, oneOf.length())
        // GeminiToolSchema.project should have copied "url" property definition into branch 0
        val branch0 = oneOf.getJSONObject(0)
        assertTrue(branch0.has("properties"))
        assertEquals("string", branch0.getJSONObject("properties").getJSONObject("url").getString("type"))
        assertEquals("url", branch0.getJSONArray("required").getString(0))
        // And "document_id" into branch 1
        val branch1 = oneOf.getJSONObject(1)
        assertTrue(branch1.has("properties"))
        assertEquals("string", branch1.getJSONObject("properties").getJSONObject("document_id").getString("type"))
    }

    @Test
    fun buildRequestJsonIncludesGoogleSearchOnlyWhenUsesHostedWebSearchIsTrue() {
        val baseConfig = AgentModelClient.ModelConfig(
            providerType = ProviderTypes.GEMINI,
            providerSourceType = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "test-key",
            model = "gemini-3.8-flash",
            systemPrompt = "",
            hostedWebSearchEnabled = true,
            supportsSearchSuggestions = true,
        )

        val requestWithoutTools = GeminiGenerateContentProvider.buildRequestJson(
            config = baseConfig,
            tools = JSONArray(),
        )
        val toolsArr = requestWithoutTools.getJSONArray("tools")
        assertEquals(1, toolsArr.length())
        assertTrue(toolsArr.getJSONObject(0).has("google_search"))

        // When function tools are also present on official Google, both functionDeclarations and google_search are included
        val tools = JSONArray("""[
            {
                "type": "function",
                "function": {
                    "name": "test_tool",
                    "parameters": { "type": "object" }
                }
            }
        ]""")
        val requestWithTools = GeminiGenerateContentProvider.buildRequestJson(
            config = baseConfig,
            tools = tools,
        )
        val toolsArr2 = requestWithTools.getJSONArray("tools")
        assertEquals(2, toolsArr2.length())
        assertTrue(toolsArr2.getJSONObject(0).has("functionDeclarations"))
        assertTrue(toolsArr2.getJSONObject(1).has("google_search"))
        val toolConfig = requestWithTools.getJSONObject("toolConfig")
        assertTrue(toolConfig.getBoolean("includeServerSideToolInvocations"))

        // Subagent config (supportsSearchSuggestions = false) on modern Gemini 4 still has usesHostedWebSearch = true
        val subagentConfig = baseConfig.copy(
            model = "gemini-4-hydrogen",
            supportsSearchSuggestions = false,
        )
        assertTrue(subagentConfig.usesHostedWebSearch)
        val subagentRequest = GeminiGenerateContentProvider.buildRequestJson(
            config = subagentConfig,
            tools = tools,
        )
        assertEquals(2, subagentRequest.getJSONArray("tools").length())
        assertTrue(subagentRequest.getJSONArray("tools").getJSONObject(1).has("google_search"))
        assertTrue(subagentRequest.getJSONObject("toolConfig").getBoolean("includeServerSideToolInvocations"))

        // When usesHostedWebSearch == false (hostedWebSearchEnabled = false): never injects google_search
        val disabledConfig = baseConfig.copy(hostedWebSearchEnabled = false)
        assertFalse(disabledConfig.usesHostedWebSearch)
        val disabledRequest = GeminiGenerateContentProvider.buildRequestJson(
            config = disabledConfig,
            tools = tools,
        )
        assertEquals(1, disabledRequest.getJSONArray("tools").length())
        assertFalse(disabledRequest.getJSONArray("tools").getJSONObject(0).has("google_search"))
        assertFalse(disabledRequest.getJSONObject("toolConfig").has("includeServerSideToolInvocations"))

        // When usesHostedWebSearch == false (unsupported legacy model even if hostedWebSearchEnabled = true): never injects google_search
        val legacyUnsupportedConfig = baseConfig.copy(model = "gemini-2.5-pro")
        assertFalse(legacyUnsupportedConfig.usesHostedWebSearch)
        val legacyRequest = GeminiGenerateContentProvider.buildRequestJson(
            config = legacyUnsupportedConfig,
            tools = tools,
        )
        assertEquals(1, legacyRequest.getJSONArray("tools").length())
        assertFalse(legacyRequest.getJSONArray("tools").getJSONObject(0).has("google_search"))
        assertFalse(legacyRequest.getJSONObject("toolConfig").has("includeServerSideToolInvocations"))
    }

    @Test
    fun proxyGatewayOmitsGoogleSearchWhenFunctionDeclarationsPresent() {
        val proxyConfig = AgentModelClient.ModelConfig(
            providerType = ProviderTypes.GEMINI,
            providerSourceType = "gemini",
            baseUrl = "https://proxy.example/v1beta",
            apiKey = "test-key",
            model = "gemini-3.8-flash",
            systemPrompt = "",
            hostedWebSearchEnabled = true,
        )

        // 1. Without function tools: google_search is included
        val requestWithoutTools = GeminiGenerateContentProvider.buildRequestJson(
            config = proxyConfig,
            tools = JSONArray(),
        )
        val toolsArr1 = requestWithoutTools.getJSONArray("tools")
        assertEquals(1, toolsArr1.length())
        assertTrue(toolsArr1.getJSONObject(0).has("google_search"))
        assertFalse(requestWithoutTools.has("toolConfig"))

        // 2. With function tools: google_search is omitted on proxy gateway to prevent HTTP 400
        val tools = JSONArray("""[
            {
                "type": "function",
                "function": {
                    "name": "test_tool",
                    "parameters": { "type": "object" }
                }
            }
        ]""")
        val requestWithTools = GeminiGenerateContentProvider.buildRequestJson(
            config = proxyConfig,
            tools = tools,
        )
        val toolsArr2 = requestWithTools.getJSONArray("tools")
        assertEquals(1, toolsArr2.length())
        assertTrue(toolsArr2.getJSONObject(0).has("functionDeclarations"))
        assertFalse(toolsArr2.getJSONObject(0).has("google_search"))
        val toolConfig = requestWithTools.getJSONObject("toolConfig")
        assertFalse(toolConfig.has("includeServerSideToolInvocations"))

        // 3. hostedWebSearchEnabled = false omits google_search even without tools
        val requestDisabled = GeminiGenerateContentProvider.buildRequestJson(
            config = proxyConfig.copy(hostedWebSearchEnabled = false),
            tools = JSONArray(),
        )
        assertFalse(requestDisabled.has("tools"))
    }

    @Test
    fun signedToolContextDetectsPendingResponseForGenerateContent() {
        val testSig = "EpoGCpcGAXLI2nxRealCryptographicSignatureFromGoogle"
        val assistant = JSONObject()
            .put("role", "assistant")
            .put("content", "意图说明")
            .put("thoughtSignature", testSig)
            .put(
                "tool_calls",
                JSONArray().put(
                    JSONObject()
                        .put("id", "call_1")
                        .put("type", "function")
                        .put("function", JSONObject().put("name", "fn1").put("arguments", "{}"))
                        .put("thoughtSignature", testSig)
                )
            )
        val messages = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "查资料"))
            .put(assistant)

        assertTrue(SignedToolContext.hasPendingResponse(messages))

        messages.put(JSONObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "工具结果"))
        assertTrue(SignedToolContext.hasPendingResponse(messages))

        messages.put(JSONObject().put("role", "assistant").put("content", "已完成"))
        assertFalse(SignedToolContext.hasPendingResponse(messages))
    }

    @Test
    fun completeFailsImmediatelyOnHttp400WithZeroRetries() {
        val errorBodies = listOf(
            """{"error":{"code":400,"message":"Invalid thought_signature provided.","status":"INVALID_ARGUMENT"}}""",
            """{"error":{"code":400,"message":"Please enable tool_config.include_server_side_tool_invocations to use Built-in tools with Function calling.","status":"INVALID_ARGUMENT"}}""",
        )

        for (errorBody in errorBodies) {
            var attempts = 0
            withHttpExchangeServer(
                handler = { exchange ->
                    attempts++
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(400, errorBody.toByteArray().size.toLong())
                    exchange.responseBody.use { it.write(errorBody.toByteArray()) }
                }
            ) { baseUrl ->
                val request = ProviderRequest(
                    config = AgentModelClient.ModelConfig(
                        providerType = ProviderTypes.GEMINI,
                        providerSourceType = "gemini",
                        baseUrl = baseUrl,
                        apiKey = "test-key",
                        model = "gemini-4-hydrogen",
                        systemPrompt = "",
                        hostedWebSearchEnabled = true,
                    ),
                    messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hello")),
                    tools = JSONArray("""[{"type":"function","function":{"name":"fetch_url","parameters":{"type":"object"}}}]"""),
                )
                val failure = runCatching {
                    GeminiGenerateContentProvider.complete(request, AgentRunController()) {}
                }.exceptionOrNull()
                assertTrue("Expected AgentModelFailure, got $failure", failure is AgentModelFailure)
                val modelFailure = failure as AgentModelFailure
                assertEquals("HTTP_400", modelFailure.code)
                assertFalse(modelFailure.retryable)
                assertEquals("HTTP 400 must never retry", 1, attempts)
            }
        }
    }

    @Test
    fun sameRunVerbatimPartsCaptureAndReplayPreservesServerSideToolsOrderAndSignatures() {
        val tcSig = "AY89a1ServerSideToolCallSignature"
        val fcSig = "EpoGCpcGAXLI2nxClientFunctionCallSignature"
        withSseServer(
            writeBody = { output ->
                // Chunk 1 & 2: Coalescable thought deltas
                output.write(
                    geminiSseChunk(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("thought", true).put("text", "需要搜索并"))
                            )
                        )
                    ).toByteArray()
                )
                output.write(
                    geminiSseChunk(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("thought", true).put("text", "抓取网页。"))
                            )
                        )
                    ).toByteArray()
                )
                // Chunk 3 & 4: Coalescable preamble text deltas
                output.write(
                    geminiSseChunk(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", "正在为您检索"))
                            )
                        )
                    ).toByteArray()
                )
                output.write(
                    geminiSseChunk(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", "相关信息..."))
                            )
                        )
                    ).toByteArray()
                )
                // Chunk 5: Server-side toolCall + toolResponse + client-side functionCall with id & per-part signatures
                output.write(
                    geminiSseChunk(
                        JSONObject()
                            .put(
                                "content",
                                JSONObject().put(
                                    "parts",
                                    JSONArray()
                                        .put(
                                            JSONObject()
                                                .put(
                                                    "toolCall",
                                                    JSONObject()
                                                        .put("id", "tc_search_1")
                                                        .put("toolType", "GOOGLE_SEARCH_WEB")
                                                        .put("args", JSONObject().put("queries", JSONArray().put("ETA wiki")))
                                                )
                                                .put("thoughtSignature", tcSig)
                                        )
                                        .put(
                                            JSONObject().put(
                                                "toolResponse",
                                                JSONObject()
                                                    .put("id", "tc_search_1")
                                                    .put("toolType", "GOOGLE_SEARCH_WEB")
                                                    .put("response", JSONObject().put("results", JSONArray().put("hit")))
                                            )
                                        )
                                        .put(
                                            JSONObject()
                                                .put(
                                                    "functionCall",
                                                    JSONObject()
                                                        .put("id", "fc_fetch_1")
                                                        .put("name", "fetch_url")
                                                        .put("args", JSONObject().put("url", "https://ja.wikipedia.org/wiki/Test"))
                                                )
                                                .put("thoughtSignature", fcSig)
                                        )
                                )
                            )
                            .put(
                                "groundingMetadata",
                                JSONObject().put(
                                    "groundingChunks",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "web",
                                            JSONObject().put("uri", "https://example.com").put("title", "Example")
                                        )
                                    )
                                )
                            ),
                        finishReason = "STOP",
                    ).toByteArray()
                )
                output.write("data: [DONE]\n\n".toByteArray())
                output.flush()
            }
        ) { baseUrl ->
            val turn1Response = GeminiGenerateContentProvider.complete(
                ProviderRequest(
                    config = AgentModelClient.ModelConfig(
                        providerType = ProviderTypes.GEMINI,
                        baseUrl = baseUrl,
                        apiKey = "test-key",
                        model = "gemini-4-hydrogen",
                        systemPrompt = "",
                        thinkingEnabled = true,
                        hostedWebSearchEnabled = true,
                    ),
                    messages = JSONArray().put(JSONObject().put("role", "user").put("content", "查资料")),
                    tools = JSONArray(),
                ),
                AgentRunController(),
            ) {}

            val assistantRaw = turn1Response.assistantMessage
            val parsedCalls = AgentConversationCodec.parseToolCalls(assistantRaw)
            assertEquals(1, parsedCalls.size)
            assertEquals("fc_fetch_1", parsedCalls[0].id)
            assertEquals("fetch_url", parsedCalls[0].name)

            // Copy via AgentConversationCodec.assistantHistoryMessage (verifies GeminiEphemeralState.copyAssistantState)
            val historyAssistant = AgentConversationCodec.assistantHistoryMessage(assistantRaw, parsedCalls)
            assertTrue(GeminiEphemeralState.contentParts(historyAssistant) != null)
            assertFalse(GeminiEphemeralState.withoutState(historyAssistant).has("_eta_gemini_content_parts"))

            val messages = JSONArray()
                .put(JSONObject().put("role", "user").put("content", "查资料"))
                .put(historyAssistant)
            assertTrue(GeminiEphemeralState.hasPendingToolResponse(messages))

            messages.put(
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", "fc_fetch_1")
                    .put("content", """{"ok":true,"body":"wiki"}""")
            )

            // Replay against official Google endpoint -> exact verbatim parts preserved in original order
            val officialPayload = GeminiGenerateContentProvider.buildRequestJson(
                config = AgentModelClient.ModelConfig(
                    providerType = ProviderTypes.GEMINI,
                    baseUrl = "https://generativelanguage.googleapis.com",
                    apiKey = "test-key",
                    model = "gemini-4-hydrogen",
                    systemPrompt = "",
                    thinkingEnabled = true,
                    hostedWebSearchEnabled = true,
                ),
                messages = messages,
                tools = JSONArray("""[{"type":"function","function":{"name":"fetch_url","parameters":{"type":"object"}}}]"""),
            )

            val contents = officialPayload.getJSONArray("contents")
            assertEquals(3, contents.length())
            val modelParts = contents.getJSONObject(1).getJSONArray("parts")
            assertEquals(5, modelParts.length())

            // 0: coalesced thought
            assertTrue(modelParts.getJSONObject(0).getBoolean("thought"))
            assertEquals("需要搜索并抓取网页。", modelParts.getJSONObject(0).getString("text"))
            // 1: coalesced unmutated text (NOT reordered after functionCall and NOT polluted by citations)
            assertEquals("正在为您检索相关信息...", modelParts.getJSONObject(1).getString("text"))
            assertFalse(modelParts.getJSONObject(1).has("thought"))
            // 2: verbatim server-side toolCall with its exact AY89a1 signature intact
            assertEquals("tc_search_1", modelParts.getJSONObject(2).getJSONObject("toolCall").getString("id"))
            assertEquals("GOOGLE_SEARCH_WEB", modelParts.getJSONObject(2).getJSONObject("toolCall").getString("toolType"))
            assertEquals(tcSig, modelParts.getJSONObject(2).getString("thoughtSignature"))
            // 3: verbatim server-side toolResponse
            assertEquals("tc_search_1", modelParts.getJSONObject(3).getJSONObject("toolResponse").getString("id"))
            // 4: verbatim client-side functionCall with id and its exact signature
            val replayedFn = modelParts.getJSONObject(4).getJSONObject("functionCall")
            assertEquals("fc_fetch_1", replayedFn.getString("id"))
            assertEquals("fetch_url", replayedFn.getString("name"))
            assertEquals(fcSig, modelParts.getJSONObject(4).getString("thoughtSignature"))

            // Matching functionResponse preserves server call id
            val userToolParts = contents.getJSONObject(2).getJSONArray("parts")
            val fnResp = userToolParts.getJSONObject(0).getJSONObject("functionResponse")
            assertEquals("fetch_url", fnResp.getString("name"))
            assertEquals("fc_fetch_1", fnResp.getString("id"))
        }
    }

    @Test
    fun streamingNeverPoisonsCurrentTurnToolCallWithPriorTurnStaleSignature() {
        val staleSigFromPriorTurn = "EpoGCpcGAXLI2nxStalePriorTurnSignature"
        val priorMessages = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "第一轮问题"))
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "正在调用工具...")
                    .put("thoughtSignature", staleSigFromPriorTurn)
                    .put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "call_prev")
                                .put("type", "function")
                                .put("function", JSONObject().put("name", "search").put("arguments", "{}"))
                                .put("thoughtSignature", staleSigFromPriorTurn)
                        )
                    )
            )
            .put(JSONObject().put("role", "tool").put("tool_call_id", "call_prev").put("content", """{"ok":true}"""))

        // Case 1: Current turn emits functionCall with NO signature at all -> must NOT inherit prior turn's stale signature
        withSseServer(
            writeBody = { output ->
                output.write(
                    geminiSseChunk(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "functionCall",
                                        JSONObject()
                                            .put("name", "fetch_url")
                                            .put("args", JSONObject().put("url", "https://example.com"))
                                    )
                                )
                            )
                        ),
                        finishReason = "STOP",
                    ).toByteArray()
                )
                output.write("data: [DONE]\n\n".toByteArray())
                output.flush()
            }
        ) { baseUrl ->
            val request = ProviderRequest(
                config = AgentModelClient.ModelConfig(
                    providerType = ProviderTypes.GEMINI,
                    baseUrl = baseUrl,
                    apiKey = "test-key",
                    model = "gemini-4-hydrogen",
                    systemPrompt = "",
                    thinkingEnabled = true,
                ),
                messages = priorMessages,
                tools = JSONArray(),
            )
            val assistant = GeminiGenerateContentProvider.complete(request, AgentRunController()) {}.assistantMessage
            assertFalse("Current turn must NOT inherit prior turn's stale signature", assistant.has("thoughtSignature"))
            val tc = assistant.getJSONArray("tool_calls").getJSONObject(0)
            assertFalse("Current turn tool_call must NOT be poisoned with stale signature", tc.has("thoughtSignature"))
            val rawParts = GeminiEphemeralState.contentParts(assistant)!!
            assertFalse(rawParts.getJSONObject(0).has("thoughtSignature"))
        }

        // Case 2: Current turn emits functionCall alongside a fresh sibling signature in the same chunk -> picks fresh signature, never stale
        val freshSig = "EpoGCpcGAXLI2nxFreshCurrentTurnSignature"
        withSseServer(
            writeBody = { output ->
                output.write(
                    geminiSseChunk(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray()
                                    .put(
                                        JSONObject().put(
                                            "functionCall",
                                            JSONObject()
                                                .put("name", "fetch_url")
                                                .put("args", JSONObject().put("url", "https://example.com"))
                                        )
                                    )
                                    .put(JSONObject().put("text", "").put("thoughtSignature", freshSig))
                            )
                        ),
                        finishReason = "STOP",
                    ).toByteArray()
                )
                output.write("data: [DONE]\n\n".toByteArray())
                output.flush()
            }
        ) { baseUrl ->
            val request = ProviderRequest(
                config = AgentModelClient.ModelConfig(
                    providerType = ProviderTypes.GEMINI,
                    baseUrl = baseUrl,
                    apiKey = "test-key",
                    model = "gemini-4-hydrogen",
                    systemPrompt = "",
                    thinkingEnabled = true,
                ),
                messages = priorMessages,
                tools = JSONArray(),
            )
            val assistant = GeminiGenerateContentProvider.complete(request, AgentRunController()) {}.assistantMessage
            assertEquals(freshSig, assistant.optString("thoughtSignature"))
            assertEquals(freshSig, assistant.getJSONArray("tool_calls").getJSONObject(0).optString("thoughtSignature"))
        }
    }

    @Test
    fun toolResultObservationImageAttachesDirectlyWithoutFakeModelTurn() {
        val pngBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
        val baseMessages = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "看看当前屏幕"))
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "正在截屏...")
                    .put("thoughtSignature", "EpoGC_SCREEN_SIG")
                    .put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "call_screen")
                                .put("type", "function")
                                .put("function", JSONObject().put("name", "screen_capture").put("arguments", "{}"))
                                .put("thoughtSignature", "EpoGC_SCREEN_SIG")
                        )
                    )
            )
            .put(
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", "call_screen")
                    .put("content", """{"ok":true}""")
            )
        val observationMessages = JSONArray(baseMessages.toString()).put(
            JSONObject()
                .put("role", "user")
                .put("_eta_observation", true)
                .put(
                    "content",
                    JSONArray()
                        .put(JSONObject().put("type", "text").put("text", "Latest observation image(s) returned by tool(s): screen_capture."))
                        .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/png;base64,$pngBase64")))
                )
        )

        val config = AgentModelClient.ModelConfig(
            providerType = ProviderTypes.GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "test-key",
            model = "gemini-4-hydrogen",
            systemPrompt = "",
            thinkingEnabled = true,
        )
        val payload = GeminiGenerateContentProvider.buildRequestJson(config = config, messages = observationMessages)
        val contents = payload.getJSONArray("contents")

        // Exactly 3 turns: [user, model, user(functionResponse + text + inlineData)] — ZERO fake model turn!
        assertEquals(3, contents.length())
        assertEquals("user", contents.getJSONObject(0).getString("role"))
        assertEquals("model", contents.getJSONObject(1).getString("role"))
        assertEquals("user", contents.getJSONObject(2).getString("role"))

        val mergedParts = contents.getJSONObject(2).getJSONArray("parts")
        assertEquals(3, mergedParts.length())
        assertTrue(mergedParts.getJSONObject(0).has("functionResponse"))
        assertEquals("Latest observation image(s) returned by tool(s): screen_capture.", mergedParts.getJSONObject(1).getString("text"))
        assertEquals("image/png", mergedParts.getJSONObject(2).getJSONObject("inlineData").getString("mimeType"))
        assertEquals(pngBase64, mergedParts.getJSONObject(2).getJSONObject("inlineData").getString("data"))

        // Contrast: genuine non-observation user follow-up after interrupted tool turn STILL inserts bridge model turn
        val interruptedFollowUp = JSONArray(baseMessages.toString()).put(
            JSONObject().put("role", "user").put("content", "继续")
        )
        val bridgedPayload = GeminiGenerateContentProvider.buildRequestJson(config = config, messages = interruptedFollowUp)
        val bridgedContents = bridgedPayload.getJSONArray("contents")
        assertEquals(5, bridgedContents.length())
        assertEquals("model", bridgedContents.getJSONObject(3).getString("role"))
        assertEquals("user", bridgedContents.getJSONObject(4).getString("role"))
        assertEquals("继续", bridgedContents.getJSONObject(4).getJSONArray("parts").getJSONObject(0).getString("text"))
    }

    @Test
    fun modernGeminiUsesThinkingLevelAcrossAllEndpointsAndLegacyUsesBudget() {
        val proxyBaseConfig = AgentModelClient.ModelConfig(
            providerSourceType = "gemini",
            baseUrl = "https://antigravity.example/v1beta",
            apiKey = "test-key",
            model = "gemini-3.8-flash",
            systemPrompt = "",
            thinkingEnabled = true,
        )

        // 1. Modern Gemini (gemini-3.8-flash / gemini-4-hydrogen) on proxy gateway:
        val modernCases = listOf(
            ReasoningEffort.DEFAULT to null,
            ReasoningEffort.MINIMAL to "MINIMAL",
            ReasoningEffort.LOW to "LOW",
            ReasoningEffort.MEDIUM to "MEDIUM",
            ReasoningEffort.HIGH to "HIGH",
            ReasoningEffort.XHIGH to "XHIGH",
            ReasoningEffort.MAX to "HIGH",
        )
        for ((effort, expectedLevel) in modernCases) {
            val req = GeminiGenerateContentProvider.buildRequestJson(
                config = proxyBaseConfig.copy(reasoningEffort = effort),
            )
            val thinking = req.getJSONObject("generationConfig").getJSONObject("thinkingConfig")
            assertTrue(thinking.getBoolean("includeThoughts"))
            if (expectedLevel != null) {
                assertEquals(expectedLevel, thinking.getString("thinkingLevel"))
            } else {
                assertFalse(thinking.has("thinkingLevel"))
            }
            assertFalse(thinking.has("thinkingBudget"))
        }

        // OFF (thinkingEnabled=false): includeThoughts=false, no thinkingLevel, no thinkingBudget
        val offReq = GeminiGenerateContentProvider.buildRequestJson(
            config = proxyBaseConfig.copy(
                thinkingEnabled = false,
                reasoningEffort = ReasoningEffort.OFF,
            ),
        )
        val offThinking = offReq.getJSONObject("generationConfig").getJSONObject("thinkingConfig")
        assertFalse(offThinking.getBoolean("includeThoughts"))
        assertFalse(offThinking.has("thinkingLevel"))
        assertFalse(offThinking.has("thinkingBudget"))

        // 2. Legacy Gemini (gemini-2.5-pro):
        val legacyBaseConfig = proxyBaseConfig.copy(model = "gemini-2.5-pro")

        // HIGH: includeThoughts=true, thinkingBudget=16384, no thinkingLevel
        val legacyHighReq = GeminiGenerateContentProvider.buildRequestJson(
            config = legacyBaseConfig.copy(reasoningEffort = ReasoningEffort.HIGH),
        )
        val legacyHighThinking = legacyHighReq.getJSONObject("generationConfig").getJSONObject("thinkingConfig")
        assertTrue(legacyHighThinking.getBoolean("includeThoughts"))
        assertEquals(16384, legacyHighThinking.getInt("thinkingBudget"))
        assertFalse(legacyHighThinking.has("thinkingLevel"))

        // OFF (thinkingEnabled=false): includeThoughts=false, thinkingBudget=0, no thinkingLevel
        val legacyOffReq = GeminiGenerateContentProvider.buildRequestJson(
            config = legacyBaseConfig.copy(
                thinkingEnabled = false,
                reasoningEffort = ReasoningEffort.OFF,
            ),
        )
        val legacyOffThinking = legacyOffReq.getJSONObject("generationConfig").getJSONObject("thinkingConfig")
        assertFalse(legacyOffThinking.getBoolean("includeThoughts"))
        assertEquals(0, legacyOffThinking.getInt("thinkingBudget"))
        assertFalse(legacyOffThinking.has("thinkingLevel"))
    }

    private fun withHttpExchangeServer(
        handler: (com.sun.net.httpserver.HttpExchange) -> Unit,
        block: (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress(0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/") { exchange ->
            handler(exchange)
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun geminiSseChunk(candidate0: JSONObject, finishReason: String? = null): String {
        val c = JSONObject(candidate0.toString())
        if (finishReason != null) c.put("finishReason", finishReason)
        val root = JSONObject().put("candidates", JSONArray().put(c))
        return "data: $root\n\n"
    }

    private fun withSseServer(
        writeBody: (OutputStream) -> Unit,
        block: (String) -> Unit
    ) {
        val server = HttpServer.create(InetSocketAddress(0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use(writeBody)
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun streamingPersistsInlineDataImageToFileUriInsteadOfBase64InContent() {
        val pngBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
        val inlineChunk = JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject().put(
                    "content",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(
                            JSONObject().put(
                                "inlineData",
                                JSONObject()
                                    .put("mimeType", "image/png")
                                    .put("data", pngBase64)
                            )
                        )
                    )
                ).put("finishReason", "STOP")
            )
        )

        withSseServer(
            writeBody = { output ->
                output.write("data: $inlineChunk\n\n".toByteArray())
                output.write("data: [DONE]\n\n".toByteArray())
                output.flush()
            }
        ) { baseUrl ->
            val request = ProviderRequest(
                config = AgentModelClient.ModelConfig(
                    providerSourceType = "gemini",
                    baseUrl = baseUrl,
                    apiKey = "test-key",
                    model = "imagen-3.0-generate-002",
                    systemPrompt = "",
                ),
                messages = JSONArray().put(JSONObject().put("role", "user").put("content", "生成图片")),
                tools = JSONArray()
            )

            val response = GeminiGenerateContentProvider.complete(request, AgentRunController()) {}
            val assistant = response.assistantMessage
            val content = assistant.optString("content")

            assertTrue("Content should contain markdown image with file URI: $content", content.contains("![Generated Image](file:"))
            assertFalse("Content must NOT contain raw base64 data: $content", content.contains(pngBase64))

            val fileUriStr = Regex("""!\[Generated Image]\((file:[^)]+)\)""").find(content)?.groupValues?.get(1)
            assertTrue("Should match file URI", fileUriStr != null)
            val file = File(URI(fileUriStr!!))
            assertTrue("Persisted image file should exist", file.exists())
            assertTrue("Persisted image file should not be empty", file.length() > 0)
        }
    }

    @Test
    fun oversizedThoughtSignatureIsDroppedDuringStreaming() {
        val oversizedSig = "A".repeat(70_000)
        val chunk = JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject().put(
                    "thoughtSignature", oversizedSig
                ).put(
                    "content",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(
                            JSONObject()
                                .put("thought", true)
                                .put("text", "正在思考...")
                                .put("thoughtSignature", oversizedSig)
                        ).put(
                            JSONObject().put("text", "回答完毕")
                        )
                    )
                ).put("finishReason", "STOP")
            )
        )

        withSseServer(
            writeBody = { output ->
                output.write("data: $chunk\n\n".toByteArray())
                output.write("data: [DONE]\n\n".toByteArray())
                output.flush()
            }
        ) { baseUrl ->
            val request = ProviderRequest(
                config = AgentModelClient.ModelConfig(
                    providerSourceType = "gemini",
                    baseUrl = baseUrl,
                    apiKey = "test-key",
                    model = "gemini-3.8-flash",
                    systemPrompt = "",
                ),
                messages = JSONArray().put(JSONObject().put("role", "user").put("content", "测试超长签名")),
                tools = JSONArray()
            )

            val response = GeminiGenerateContentProvider.complete(request, AgentRunController()) {}
            val assistant = response.assistantMessage

            assertFalse("Oversized thoughtSignature should be dropped from assistant", assistant.has("thoughtSignature"))
            assertFalse("Oversized thought_signature should be dropped from assistant", assistant.has("thought_signature"))
        }
    }

    @Test
    fun mediaGenerationModelsOmitToolsAndThinkingAndPersistImageAndVideoInlineData() {
        val tools = JSONArray("""[
            {
                "type": "function",
                "function": {
                    "name": "search",
                    "parameters": { "type": "object" }
                }
            }
        ]""")

        val imageConfig = AgentModelClient.ModelConfig(
            providerType = ProviderTypes.GEMINI,
            providerSourceType = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "test-key",
            model = "imagen-3.0-generate-002",
            systemPrompt = "",
            thinkingEnabled = true,
            hostedWebSearchEnabled = true,
        )

        val request = GeminiGenerateContentProvider.buildRequestJson(
            config = imageConfig,
            tools = tools,
        )

        assertFalse("Image generation model must NOT attach tools", request.has("tools"))
        assertFalse("Image generation model must NOT attach toolConfig", request.has("toolConfig"))
        val imageGenConfig = request.getJSONObject("generationConfig")
        assertFalse(imageGenConfig.has("thinkingConfig"))
        assertEquals("image/png", imageGenConfig.getJSONObject("imageConfig").getString("outputMimeType"))
        assertEquals("1:1", imageGenConfig.getJSONObject("imageConfig").getString("aspectRatio"))

        // nano-banana image model
        val nanoBananaConfig = imageConfig.copy(model = "gemini-nano-banana-2.1")
        val nanoRequest = GeminiGenerateContentProvider.buildRequestJson(
            config = nanoBananaConfig,
            tools = tools,
        )
        assertFalse("nano-banana model must NOT attach tools", nanoRequest.has("tools"))
        assertFalse("nano-banana model must NOT attach toolConfig", nanoRequest.has("toolConfig"))
        assertFalse(nanoRequest.getJSONObject("generationConfig").has("thinkingConfig"))
        assertEquals("image/png", nanoRequest.getJSONObject("generationConfig").getJSONObject("imageConfig").getString("outputMimeType"))

        // gemini-omni video model (third-party gateway / GenerateContent)
        val omniConfig = imageConfig.copy(
            baseUrl = "https://proxy.example/v1beta",
            model = "gemini-omni-1.2-flash",
        )
        val omniRequest = GeminiGenerateContentProvider.buildRequestJson(
            config = omniConfig,
            tools = tools,
        )
        assertFalse("gemini-omni model must NOT attach tools", omniRequest.has("tools"))
        assertFalse("gemini-omni model must NOT attach toolConfig", omniRequest.has("toolConfig"))
        assertFalse("gemini-omni model must NOT attach thinkingConfig", omniRequest.getJSONObject("generationConfig").has("thinkingConfig"))
        assertFalse("gemini-omni video model must NOT attach imageConfig", omniRequest.getJSONObject("generationConfig").has("imageConfig"))

        // Streaming inlineData video/mp4 persists as Generated Video and does NOT retain huge base64 blob in contentParts
        val mp4Bytes = byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0x00, 0x00, 0x02, 0x00)
        val mp4Base64 = java.util.Base64.getEncoder().encodeToString(mp4Bytes)
        val videoSig = "EpoGC_VIDEO_PART_SIG"
        val videoChunk = JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject()
                    .put(
                        "content",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(
                                JSONObject()
                                    .put("inlineData", JSONObject().put("mimeType", "video/mp4").put("data", mp4Base64))
                                    .put("thoughtSignature", videoSig)
                            )
                        )
                    )
                    .put("finishReason", "STOP")
            )
        )
        withSseServer(
            writeBody = { output ->
                output.write("data: $videoChunk\n\n".toByteArray())
                output.write("data: [DONE]\n\n".toByteArray())
                output.flush()
            }
        ) { baseUrl ->
            val resp = GeminiGenerateContentProvider.complete(
                ProviderRequest(
                    config = omniConfig.copy(baseUrl = baseUrl),
                    messages = JSONArray().put(JSONObject().put("role", "user").put("content", "生成一段视频")),
                    tools = JSONArray(),
                ),
                AgentRunController(),
            ) {}
            val content = resp.assistantMessage.optString("content")
            assertTrue("Content should contain Generated Video file URI: $content", content.contains("![Generated Video](file:"))
            assertFalse("Content must NOT contain raw video base64", content.contains(mp4Base64))

            val fileUriStr = Regex("""!\[Generated Video]\((file:[^)]+)\)""").find(content)?.groupValues?.get(1)
            assertTrue("Should match video file URI", fileUriStr != null)
            val file = File(URI(fileUriStr!!))
            assertTrue("Persisted video file should exist", file.exists())
            assertTrue("Persisted video file should have .mp4 extension", file.name.endsWith(".mp4"))

            val rawParts = GeminiEphemeralState.contentParts(resp.assistantMessage)!!
            assertEquals(1, rawParts.length())
            assertFalse("rawParts must NOT store inlineData blob", rawParts.getJSONObject(0).has("inlineData"))
            assertEquals(videoSig, rawParts.getJSONObject(0).getString("thoughtSignature"))
            assertEquals("[Generated Video]", rawParts.getJSONObject(0).getString("text"))
        }
    }

    @Test
    fun multiTurnConvertAssistantContentSanitizesMarkdownImagesForContext() {
        val message = JSONObject()
            .put("role", "assistant")
            .put(
                "content",
                "这是生成的结果：\n\n![Generated Image](file:///data/user/0/io.github.mangi.eta/files/generated_images/img-123.png)\n\n" +
                    "历史图片：![Old Chart](data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==)"
            )

        val parts = GeminiGenerateContentProvider.convertAssistantContent(
            message = message,
        )

        assertEquals(1, parts.length())
        val textPart = parts.getJSONObject(0)
        val text = textPart.getString("text")

        assertTrue("Should contain [Generated Image]: $text", text.contains("[Generated Image]"))
        assertTrue("Should contain [Generated Image: Old Chart]: $text", text.contains("[Generated Image: Old Chart]"))
        assertFalse("Must NOT contain file: URI: $text", text.contains("file:"))
        assertFalse("Must NOT contain data:image/ URI: $text", text.contains("data:image/"))
        assertFalse("Must NOT contain base64: $text", text.contains("base64"))
    }

    @Test
    fun compactionWithToolsPreservesFunctionDeclarationsSetsModeNoneOmitsGoogleSearchAndProtectsCustomBody() {
        val tools = JSONArray("""[
            {
                "type": "function",
                "function": {
                    "name": "lookup",
                    "description": "Lookup info",
                    "parameters": { "type": "object", "properties": { "q": { "type": "string" } } }
                }
            }
        ]""")
        val systemMessages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "主对话系统提示"))
            .put(JSONObject().put("role", "user").put("content", "第一轮问题"))
        val config = AgentModelClient.ModelConfig(
            providerType = ProviderTypes.GEMINI,
            providerSourceType = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "test-key",
            model = "gemini-3.8-flash",
            systemPrompt = "",
            thinkingEnabled = true,
            hostedWebSearchEnabled = true,
            customBody = listOf(
                CustomBody("contents", JsonPrimitive("BAD_CONTENTS")),
                CustomBody("systemInstruction", JsonPrimitive("BAD_SYSTEM_INSTRUCTION")),
                CustomBody("system_instruction", JsonPrimitive("BAD_SYSTEM_INSTRUCTION_SNAKE")),
                CustomBody("tools", JsonPrimitive("BAD_TOOLS")),
                CustomBody("toolConfig", JsonPrimitive("BAD_TOOL_CONFIG")),
                CustomBody("tool_config", JsonPrimitive("BAD_TOOL_CONFIG_SNAKE")),
                CustomBody("temperature", JsonPrimitive(0.2)),
            ),
        )

        val chatRequest = GeminiGenerateContentProvider.buildRequestJson(
            config = config.copy(customBody = emptyList()),
            messages = systemMessages,
            tools = tools,
            purpose = ProviderRequestPurpose.CHAT,
        )
        val compactionRequest = GeminiGenerateContentProvider.buildRequestJson(
            config = config,
            messages = systemMessages,
            tools = tools,
            purpose = ProviderRequestPurpose.COMPACTION,
        )

        val toolsArr = compactionRequest.getJSONArray("tools")
        assertEquals(1, toolsArr.length())
        assertTrue(toolsArr.getJSONObject(0).has("functionDeclarations"))
        assertFalse(toolsArr.getJSONObject(0).has("google_search"))
        for (i in 0 until toolsArr.length()) {
            assertFalse("toolsArr[$i] must not contain google_search", toolsArr.getJSONObject(i).has("google_search"))
        }
        assertEquals("lookup", toolsArr.getJSONObject(0).getJSONArray("functionDeclarations").getJSONObject(0).getString("name"))

        // Prefix-cache compatibility: systemInstruction and functionDeclarations match CHAT byte-for-byte
        assertEquals(
            "主对话系统提示",
            chatRequest.getJSONObject("systemInstruction")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text"),
        )
        assertEquals(
            chatRequest.getJSONObject("systemInstruction").toString(),
            compactionRequest.getJSONObject("systemInstruction").toString(),
        )
        assertEquals(
            chatRequest.getJSONArray("tools").getJSONObject(0).toString(),
            toolsArr.getJSONObject(0).toString(),
        )

        val toolConfig = compactionRequest.getJSONObject("toolConfig")
        assertEquals("NONE", toolConfig.getJSONObject("functionCallingConfig").getString("mode"))
        assertFalse(toolConfig.has("includeServerSideToolInvocations"))

        // Protected compaction fields are stripped from customBody while safe fields remain
        assertEquals(0.2, compactionRequest.getDouble("temperature"), 0.0001)
        assertFalse(compactionRequest.toString().contains("BAD_CONTENTS"))
        assertFalse(compactionRequest.toString().contains("BAD_SYSTEM_INSTRUCTION"))
        assertFalse(compactionRequest.toString().contains("BAD_TOOLS"))
        assertFalse(compactionRequest.toString().contains("BAD_TOOL_CONFIG"))
        assertFalse(compactionRequest.has("system_instruction"))
        assertFalse(compactionRequest.has("tool_config"))
    }

    @Test
    fun compactionWithEmptyToolsOmitsBothToolsAndToolConfig() {
        val config = AgentModelClient.ModelConfig(
            providerType = ProviderTypes.GEMINI,
            providerSourceType = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "test-key",
            model = "gemini-3.8-flash",
            systemPrompt = "",
            hostedWebSearchEnabled = true,
        )

        val compactionRequest = GeminiGenerateContentProvider.buildRequestJson(
            config = config,
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", "总结对话")),
            tools = JSONArray(),
            purpose = ProviderRequestPurpose.COMPACTION,
        )

        assertFalse(compactionRequest.has("tools"))
        assertFalse(compactionRequest.has("toolConfig"))
    }

    @Test
    fun nonChatPurposesOmitToolsGoogleSearchToolConfigAndToolExecutionProtocol() {
        val tools = JSONArray("""[
            {
                "type": "function",
                "function": {
                    "name": "lookup",
                    "parameters": { "type": "object" }
                }
            }
        ]""")
        val config = AgentModelClient.ModelConfig(
            providerType = ProviderTypes.GEMINI,
            providerSourceType = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "test-key",
            model = "gemini-3.8-flash",
            systemPrompt = "",
            thinkingEnabled = true,
            hostedWebSearchEnabled = true,
        )
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "自定义系统指令"))
            .put(JSONObject().put("role", "user").put("content", "生成标题"))

        for (purpose in listOf(
            ProviderRequestPurpose.TITLE_GENERATION,
            ProviderRequestPurpose.REPLY_REWRITE,
            ProviderRequestPurpose.TRANSCRIPT_REFINE,
        )) {
            val payload = GeminiGenerateContentProvider.buildRequestJson(
                config = config,
                messages = messages,
                tools = tools,
                purpose = purpose,
            )
            assertFalse("$purpose must omit tools", payload.has("tools"))
            assertFalse("$purpose must omit toolConfig", payload.has("toolConfig"))
            val systemText = payload.getJSONObject("systemInstruction")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
            assertEquals("自定义系统指令", systemText)
            assertFalse("$purpose must not inject Execution & Output Protocol", systemText.contains("Execution & Output Protocol"))
        }
    }

    @Test
    fun chatAndCompactionPassThroughOnlyCallerSystemInstructionsWithoutInjectedProtocol() {
        val config = AgentModelClient.ModelConfig(
            providerType = ProviderTypes.GEMINI,
            providerSourceType = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "test-key",
            model = "gemini-3.8-flash",
            systemPrompt = "",
            thinkingEnabled = true,
        )
        val tools = JSONArray("""[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}]""")

        for (purpose in listOf(ProviderRequestPurpose.CHAT, ProviderRequestPurpose.COMPACTION)) {
            val withSystem = GeminiGenerateContentProvider.buildRequestJson(
                config = config,
                messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", "上游原生系统提示"))
                    .put(JSONObject().put("role", "user").put("content", "执行任务")),
                tools = tools,
                purpose = purpose,
            )
            val systemText = withSystem.getJSONObject("systemInstruction")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
            assertEquals("上游原生系统提示", systemText)
            assertFalse("$purpose must not inject Execution & Output Protocol", systemText.contains("Execution & Output Protocol"))

            val withoutSystem = GeminiGenerateContentProvider.buildRequestJson(
                config = config,
                messages = JSONArray().put(JSONObject().put("role", "user").put("content", "执行任务")),
                tools = tools,
                purpose = purpose,
            )
            assertFalse("$purpose without system messages must omit systemInstruction", withoutSystem.has("systemInstruction"))
        }
    }

    @Test
    fun completeAppliesEffectiveConfigAndEffectiveToolsForTitleGenerationAndCompaction() {
        val capturedPayloads = mutableListOf<JSONObject>()
        withHttpExchangeServer(
            handler = { exchange ->
                capturedPayloads += JSONObject(exchange.requestBody.bufferedReader().readText())
                val sseResponse = geminiSseChunk(
                    JSONObject().put(
                        "content",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "结果"))),
                    ),
                    finishReason = "STOP",
                ) + "data: [DONE]\n\n"
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { it.write(sseResponse.toByteArray()) }
            }
        ) { baseUrl ->
            val tools = JSONArray("""[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}]""")
            val config = AgentModelClient.ModelConfig(
                providerType = ProviderTypes.GEMINI,
                providerSourceType = "gemini",
                baseUrl = baseUrl,
                apiKey = "test-key",
                model = "gemini-3.8-flash",
                systemPrompt = "",
                thinkingEnabled = true,
                hostedWebSearchEnabled = true,
                customBody = listOf(
                    CustomBody("tools", JsonPrimitive("BAD_TOOLS")),
                    CustomBody("temperature", JsonPrimitive(0.3)),
                ),
            )

            // 1. TITLE_GENERATION via complete(): effectiveConfig strips customBody/hostedWebSearch, effectiveTools is empty
            GeminiGenerateContentProvider.complete(
                ProviderRequest(
                    config = config,
                    messages = JSONArray()
                        .put(JSONObject().put("role", "system").put("content", "标题系统提示"))
                        .put(JSONObject().put("role", "user").put("content", "用户首问")),
                    tools = tools,
                    purpose = ProviderRequestPurpose.TITLE_GENERATION,
                ),
                AgentRunController(),
            ) {}

            val titlePayload = capturedPayloads[0]
            assertFalse(titlePayload.has("tools"))
            assertFalse(titlePayload.has("toolConfig"))
            assertFalse(titlePayload.has("temperature"))
            val titleSystem = titlePayload.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
            assertEquals("标题系统提示", titleSystem)

            // 2. COMPACTION via complete(): keeps effectiveTools + mode=NONE, strips protected customBody, keeps temperature
            GeminiGenerateContentProvider.complete(
                ProviderRequest(
                    config = config,
                    messages = JSONArray()
                        .put(JSONObject().put("role", "system").put("content", "主系统提示"))
                        .put(JSONObject().put("role", "user").put("content", "压缩历史")),
                    tools = tools,
                    purpose = ProviderRequestPurpose.COMPACTION,
                ),
                AgentRunController(),
            ) {}

            val compactionPayload = capturedPayloads[1]
            assertEquals(1, compactionPayload.getJSONArray("tools").length())
            assertTrue(compactionPayload.getJSONArray("tools").getJSONObject(0).has("functionDeclarations"))
            assertEquals("NONE", compactionPayload.getJSONObject("toolConfig").getJSONObject("functionCallingConfig").getString("mode"))
            assertEquals(0.3, compactionPayload.getDouble("temperature"), 0.0001)
            val compactionSystem = compactionPayload.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
            assertEquals("主系统提示", compactionSystem)
            assertFalse(compactionSystem.contains("Execution & Output Protocol"))
        }
    }

    @Test
    fun streamingNeverStealsServerSideToolCallSignatureForParallelFunctionCallAndProxyReplaysVerbatimParts() {
        val searchToolCallSig = "EqwbCqkbCAISServerSideGoogleSearchSignature"
        withSseServer(
            writeBody = { output ->
                output.write(
                    geminiSseChunk(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put(
                                                "toolCall",
                                                JSONObject()
                                                    .put("id", "tc_search_parallel_1")
                                                    .put("toolType", "GOOGLE_SEARCH_WEB")
                                                    .put("args", JSONObject().put("queries", JSONArray().put("国航 日本 0570")))
                                            )
                                            .put("thoughtSignature", searchToolCallSig)
                                    )
                                    .put(
                                        JSONObject().put(
                                            "functionCall",
                                            JSONObject()
                                                .put("id", "call_xhs_1")
                                                .put("name", "mcp_xhs_search")
                                                .put("args", JSONObject().put("keyword", "国航 日本 客服"))
                                        )
                                    )
                                    .put(
                                        JSONObject().put(
                                            "toolResponse",
                                            JSONObject()
                                                .put("id", "tc_search_parallel_1")
                                                .put("toolType", "GOOGLE_SEARCH_WEB")
                                                .put("response", JSONObject().put("results", JSONArray()))
                                        )
                                    )
                            )
                        ),
                        finishReason = "STOP",
                    ).toByteArray()
                )
                output.write("data: [DONE]\n\n".toByteArray())
                output.flush()
            }
        ) { baseUrl ->
            val response = GeminiGenerateContentProvider.complete(
                ProviderRequest(
                    config = AgentModelClient.ModelConfig(
                        providerType = ProviderTypes.GEMINI,
                        baseUrl = baseUrl,
                        apiKey = "test-key",
                        model = "gemini-4-neon-search",
                        systemPrompt = "",
                        thinkingEnabled = true,
                        hostedWebSearchEnabled = true,
                    ),
                    messages = JSONArray().put(JSONObject().put("role", "user").put("content", "查国航电话")),
                    tools = JSONArray(),
                ),
                AgentRunController(),
            ) {}

            val assistant = response.assistantMessage
            // Server-side toolCall signature must NEVER be stolen onto client functionCall or durable assistant thoughtSignature
            assertFalse(assistant.has("thoughtSignature"))
            val calls = assistant.getJSONArray("tool_calls")
            assertEquals(1, calls.length())
            assertFalse(calls.getJSONObject(0).has("thoughtSignature"))
            assertFalse(calls.getJSONObject(0).has("thought_signature"))

            // Same-run replay on a third-party proxy (non-official Google URL) MUST preserve verbatim parts
            val messages = JSONArray()
                .put(JSONObject().put("role", "user").put("content", "查国航电话").also(GeminiEphemeralState::markRunStart))
                .put(AgentConversationCodec.assistantHistoryMessage(assistant, AgentConversationCodec.parseToolCalls(assistant)))
                .put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", "call_xhs_1")
                        .put("content", """{"ok":true}""")
                )

            val proxyPayload = GeminiGenerateContentProvider.buildRequestJson(
                config = AgentModelClient.ModelConfig(
                    providerType = ProviderTypes.GEMINI,
                    baseUrl = "https://aistudio2api.example.run.app/",
                    apiKey = "test-key",
                    model = "gemini-4-neon-search",
                    systemPrompt = "",
                    thinkingEnabled = true,
                    hostedWebSearchEnabled = true,
                ),
                messages = messages,
                tools = JSONArray("""[{"type":"function","function":{"name":"mcp_xhs_search","parameters":{"type":"object"}}}]"""),
            )

            val modelParts = proxyPayload.getJSONArray("contents").getJSONObject(1).getJSONArray("parts")
            assertEquals(3, modelParts.length())
            assertEquals("tc_search_parallel_1", modelParts.getJSONObject(0).getJSONObject("toolCall").getString("id"))
            assertEquals(searchToolCallSig, modelParts.getJSONObject(0).getString("thoughtSignature"))
            assertEquals("mcp_xhs_search", modelParts.getJSONObject(1).getJSONObject("functionCall").getString("name"))
            assertFalse(modelParts.getJSONObject(1).has("thoughtSignature"))
            assertEquals("tc_search_parallel_1", modelParts.getJSONObject(2).getJSONObject("toolResponse").getString("id"))
        }
    }

    @Test
    fun crossRunDbHistoryBeforeRunStartFlattensStaleToolCallsAndPreservesPriorUserImages() {
        val staleSearchSig = "EqwbCqkbCAISStolenSearchSignatureFromPriorRun"
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "系统指令"))
            .put(
                JSONObject()
                    .put("role", "user")
                    .put(
                        "content",
                        JSONArray()
                            .put(JSONObject().put("type", "text").put("text", "国航日本电话0570收费，有替代吗"))
                            .put(
                                JSONObject()
                                    .put("type", "image_url")
                                    .put("image_url", JSONObject().put("url", "data:image/png;base64,iVBORw0KGgo="))
                            )
                    )
            )
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "正在为您查询...")
                    .put("thoughtSignature", staleSearchSig)
                    .put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "call_old_xhs")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "mcp_xhs_search")
                                        .put("arguments", """{"redacted":true}""")
                                )
                                .put("thoughtSignature", staleSearchSig)
                        )
                    )
            )
            .put(
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", "call_old_xhs")
                    .put("content", "[敏感工具参数与原始结果仅供当前回合使用，未写入持久会话]")
            )
            .put(JSONObject().put("role", "assistant").put("content", "直接打 +86-10-59281588 最省心。"))
            .put(
                JSONObject()
                    .put("role", "user")
                    .put("content", "加上0037-692能打折，怎么拨号")
                    .also(GeminiEphemeralState::markRunStart)
            )

        val payload = GeminiGenerateContentProvider.buildRequestJson(
            config = AgentModelClient.ModelConfig(
                providerType = ProviderTypes.GEMINI,
                baseUrl = "https://aistudio2api.example.run.app/",
                apiKey = "test-key",
                model = "gemini-4-neon-search",
                systemPrompt = "",
                thinkingEnabled = true,
                hostedWebSearchEnabled = true,
            ),
            messages = messages,
            tools = JSONArray("""[{"type":"function","function":{"name":"mcp_xhs_search","parameters":{"type":"object"}}}]"""),
            fallbackSignature = staleSearchSig,
        )

        val contents = payload.getJSONArray("contents")
        // Prior run turns are flattened into text history + preserved image + current user turn -> single user turn, zero stale functionCall!
        assertEquals(1, contents.length())
        assertEquals("user", contents.getJSONObject(0).getString("role"))
        val parts = contents.getJSONObject(0).getJSONArray("parts")
        assertEquals(3, parts.length())
        val historyText = parts.getJSONObject(0).getString("text")
        assertTrue(historyText.contains("历史对话文本记录"))
        assertTrue(historyText.contains("国航日本电话0570收费"))
        assertTrue(historyText.contains("mcp_xhs_search"))
        assertTrue(historyText.contains("+86-10-59281588"))
        assertFalse("Stale signature must not leak into history text", historyText.contains(staleSearchSig))
        assertEquals("image/png", parts.getJSONObject(1).getJSONObject("inlineData").getString("mimeType"))
        assertEquals("加上0037-692能打折，怎么拨号", parts.getJSONObject(2).getString("text"))
        // Ensure zero functionCall or thoughtSignature anywhere in contents
        val contentsRaw = contents.toString()
        assertFalse(contentsRaw.contains("functionCall"))
        assertFalse(contentsRaw.contains("functionResponse"))
        assertFalse(contentsRaw.contains(staleSearchSig))
    }

    private fun providerRequest(baseUrl: String): ProviderRequest =
        ProviderRequest(
            config = AgentModelClient.ModelConfig(
                providerSourceType = "gemini",
                baseUrl = baseUrl,
                apiKey = "test-key",
                model = "gemini-3.8-flash-tiered",
                systemPrompt = "",
                thinkingEnabled = true,
                reasoningEffort = io.github.mangi.eta.data.model.ReasoningEffort.DEFAULT,
            ),
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", "测试")),
            tools = JSONArray()
        )
}
