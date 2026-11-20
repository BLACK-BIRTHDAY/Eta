package io.github.mangi.eta.agent.model

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.displayApiKeySummary
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GeminiVertexRotationTest {

    private data class RecordedInferenceRequest(
        val pathAndQuery: String,
        val projectHeader: String?,
        val authHeader: String?,
    )

    @Before
    fun setUp() {
        VertexAiServiceAccountAuth.clearCacheForTests()
        VertexCredentialRotation.clearStateForTests()
    }

    @After
    fun tearDown() {
        VertexAiServiceAccountAuth.clearCacheForTests()
        VertexCredentialRotation.clearStateForTests()
    }

    @Test
    fun rotatesAfterThreeConsecutive429sEvenWithQuotaExceededBodyAndPersistsActivePointer() {
        val inferenceCalls = AtomicInteger(0)
        val recordedRequests = CopyOnWriteArrayList<RecordedInferenceRequest>()

        withVertexTestServer(
            onInference = { exchange, recorded ->
                recordedRequests.add(recorded)
                val n = inferenceCalls.incrementAndGet()
                when {
                    n <= 3 -> respondJson(
                        exchange,
                        429,
                        """{"error":{"code":429,"message":"Quota exceeded for quota metric 'Requests'","status":"RESOURCE_EXHAUSTED"}}""",
                    )
                    n == 4 -> respondSse(exchange, "来自 proj-b 的回复")
                    else -> respondSse(exchange, "第二次直接命中 proj-b")
                }
            },
        ) { baseUrl ->
            val saA = makeSaJson(projectId = "proj-a", clientEmail = "sa-a@proj-a.iam.gserviceaccount.com", privateKeyId = "kid-a", tokenUri = "$baseUrl/token-a")
            val saB = makeSaJson(projectId = "proj-b", clientEmail = "sa-b@proj-b.iam.gserviceaccount.com", privateKeyId = "kid-b", tokenUri = "$baseUrl/token-b")
            val poolJson = JSONArray().put(JSONObject(saA)).put(JSONObject(saB)).toString()
            val request = buildVertexRequest(baseUrl = baseUrl, apiKey = poolJson, providerId = "prov-vertex-rot")

            val delays = mutableListOf<Long>()
            val response1 = GeminiGenerateContentProvider.completeWithWait(
                request = request,
                runController = AgentRunController(),
                waitDelay = delays::add,
                onEvent = {},
            )

            assertEquals("来自 proj-b 的回复", response1.assistantMessage.getString("content"))
            assertEquals(listOf(2_000L, 4_000L), delays)
            assertEquals(4, recordedRequests.size)
            for (i in 0..2) {
                assertEquals(
                    "/v1/projects/proj-a/locations/global/publishers/google/models/gemini-3.8-flash-tiered:streamGenerateContent?alt=sse",
                    recordedRequests[i].pathAndQuery,
                )
                assertEquals("proj-a", recordedRequests[i].projectHeader)
                assertEquals("Bearer ya29.token-a", recordedRequests[i].authHeader)
            }
            assertEquals(
                "/v1/projects/proj-b/locations/global/publishers/google/models/gemini-3.8-flash-tiered:streamGenerateContent?alt=sse",
                recordedRequests[3].pathAndQuery,
            )
            assertEquals("proj-b", recordedRequests[3].projectHeader)
            assertEquals("Bearer ya29.token-b", recordedRequests[3].authHeader)

            // 下一次请求应直接从内存活跃指针 proj-b 开始，无需再经过 proj-a
            val response2 = GeminiGenerateContentProvider.completeWithWait(
                request = request,
                runController = AgentRunController(),
                waitDelay = { error("不应退避") },
                onEvent = {},
            )
            assertEquals("第二次直接命中 proj-b", response2.assistantMessage.getString("content"))
            assertEquals(5, recordedRequests.size)
            assertEquals(
                "/v1/projects/proj-b/locations/global/publishers/google/models/gemini-3.8-flash-tiered:streamGenerateContent?alt=sse",
                recordedRequests[4].pathAndQuery,
            )
            assertEquals("proj-b", recordedRequests[4].projectHeader)
            assertEquals("Bearer ya29.token-b", recordedRequests[4].authHeader)
        }
    }

    @Test
    fun two429sFollowedBy200DoesNotRotateAndResetsPerRequestCounter() {
        val inferenceCalls = AtomicInteger(0)
        val recordedRequests = CopyOnWriteArrayList<RecordedInferenceRequest>()

        withVertexTestServer(
            onInference = { exchange, recorded ->
                recordedRequests.add(recorded)
                val n = inferenceCalls.incrementAndGet()
                if (n == 3 || n == 6) {
                    respondSse(exchange, "第 ${n / 3} 次成功")
                } else {
                    respondJson(
                        exchange,
                        429,
                        """{"error":{"code":429,"message":"Rate limited","status":"RESOURCE_EXHAUSTED"}}""",
                    )
                }
            },
        ) { baseUrl ->
            val saA = makeSaJson(projectId = "proj-a", clientEmail = "sa-a@proj-a.iam.gserviceaccount.com", privateKeyId = "kid-a", tokenUri = "$baseUrl/token-a")
            val saB = makeSaJson(projectId = "proj-b", clientEmail = "sa-b@proj-b.iam.gserviceaccount.com", privateKeyId = "kid-b", tokenUri = "$baseUrl/token-b")
            val poolJson = JSONArray().put(JSONObject(saA)).put(JSONObject(saB)).toString()
            val request = buildVertexRequest(baseUrl = baseUrl, apiKey = poolJson, providerId = "prov-vertex-reset")

            val delays1 = mutableListOf<Long>()
            val resp1 = GeminiGenerateContentProvider.completeWithWait(
                request = request,
                runController = AgentRunController(),
                waitDelay = delays1::add,
                onEvent = {},
            )
            assertEquals("第 1 次成功", resp1.assistantMessage.getString("content"))
            assertEquals(listOf(2_000L, 4_000L), delays1)

            val delays2 = mutableListOf<Long>()
            val resp2 = GeminiGenerateContentProvider.completeWithWait(
                request = request,
                runController = AgentRunController(),
                waitDelay = delays2::add,
                onEvent = {},
            )
            assertEquals("第 2 次成功", resp2.assistantMessage.getString("content"))
            assertEquals(listOf(2_000L, 4_000L), delays2)

            assertEquals(6, recordedRequests.size)
            assertTrue(recordedRequests.all { it.projectHeader == "proj-a" })
            assertTrue(recordedRequests.all { it.authHeader == "Bearer ya29.token-a" })
        }
    }

    @Test
    fun fullPoolExhaustionFailsWithNonRetryable429AndDoesNotAmplifyInAgentModelRetry() {
        val recordedRequests = CopyOnWriteArrayList<RecordedInferenceRequest>()

        withVertexTestServer(
            onInference = { exchange, recorded ->
                recordedRequests.add(recorded)
                respondJson(
                    exchange,
                    429,
                    """{"error":{"code":429,"message":"Quota exceeded","status":"RESOURCE_EXHAUSTED"}}""",
                )
            },
        ) { baseUrl ->
            val saA = makeSaJson(projectId = "proj-a", clientEmail = "sa-a@proj-a.iam.gserviceaccount.com", privateKeyId = "kid-a", tokenUri = "$baseUrl/token-a")
            val saB = makeSaJson(projectId = "proj-b", clientEmail = "sa-b@proj-b.iam.gserviceaccount.com", privateKeyId = "kid-b", tokenUri = "$baseUrl/token-b")
            val poolJson = JSONArray().put(JSONObject(saA)).put(JSONObject(saB)).toString()
            val request = buildVertexRequest(baseUrl = baseUrl, apiKey = poolJson, providerId = "prov-vertex-exhaust")

            val innerDelays = mutableListOf<Long>()
            val outerDelays = mutableListOf<Long>()
            val retry = AgentModelRetry { _, delay -> outerDelays.add(delay) }
            val client = object : AgentProviderClient {
                override val id = GeminiGenerateContentProvider.id
                override val capabilities = GeminiGenerateContentProvider.capabilities
                override fun complete(
                    request: ProviderRequest,
                    runController: AgentRunController,
                    onEvent: (ProviderEvent) -> Unit,
                ): ProviderResponse = GeminiGenerateContentProvider.completeWithWait(
                    request = request,
                    runController = runController,
                    waitDelay = innerDelays::add,
                    onEvent = onEvent,
                )
            }

            val failure = assertThrows(AgentModelFailure::class.java) {
                retry.complete(
                    initialRound = 1,
                    request = request,
                    provider = client,
                    controller = AgentRunController(),
                    onEvent = {},
                    onProviderEvent = { _, _ -> },
                    discardAttemptReasoning = {},
                )
            }

            assertEquals("HTTP_429", failure.code)
            assertFalse(failure.retryable)
            assertTrue(failure.message.orEmpty().contains("2 个 Vertex AI 服务账号凭据"))
            // 仅尝试每个凭据各 3 次（共 6 次），外层 AgentModelRetry 不放大重试
            assertEquals(6, recordedRequests.size)
            assertTrue(outerDelays.isEmpty())
            assertEquals(listOf(2_000L, 4_000L, 2_000L, 4_000L), innerDelays)
            assertEquals(
                listOf("proj-a", "proj-a", "proj-a", "proj-b", "proj-b", "proj-b"),
                recordedRequests.map { it.projectHeader },
            )
        }
    }

    @Test
    fun singleCredentialPoolPreservesAgentModelRetryBehaviorOnHttp429() {
        val inferenceCalls = AtomicInteger(0)
        val recordedRequests = CopyOnWriteArrayList<RecordedInferenceRequest>()

        withVertexTestServer(
            onInference = { exchange, recorded ->
                recordedRequests.add(recorded)
                val n = inferenceCalls.incrementAndGet()
                if (n <= 2) {
                    respondJson(
                        exchange,
                        429,
                        """{"error":{"code":429,"message":"Too many requests, please slow down","status":"RESOURCE_EXHAUSTED"}}""",
                    )
                } else {
                    respondSse(exchange, "单凭据外层重试成功")
                }
            },
        ) { baseUrl ->
            val saA = makeSaJson(projectId = "proj-a", clientEmail = "sa-a@proj-a.iam.gserviceaccount.com", privateKeyId = "kid-a", tokenUri = "$baseUrl/token-a")
            val request = buildVertexRequest(baseUrl = baseUrl, apiKey = saA, providerId = "prov-vertex-single")

            val innerDelays = mutableListOf<Long>()
            val outerDelays = mutableListOf<Long>()
            val retry = AgentModelRetry { _, delay -> outerDelays.add(delay) }
            val client = object : AgentProviderClient {
                override val id = GeminiGenerateContentProvider.id
                override val capabilities = GeminiGenerateContentProvider.capabilities
                override fun complete(
                    request: ProviderRequest,
                    runController: AgentRunController,
                    onEvent: (ProviderEvent) -> Unit,
                ): ProviderResponse = GeminiGenerateContentProvider.completeWithWait(
                    request = request,
                    runController = runController,
                    waitDelay = innerDelays::add,
                    onEvent = onEvent,
                )
            }

            val result = retry.complete(
                initialRound = 1,
                request = request,
                provider = client,
                controller = AgentRunController(),
                onEvent = {},
                onProviderEvent = { _, _ -> },
                discardAttemptReasoning = {},
            )

            assertEquals(3, result.round)
            assertEquals("单凭据外层重试成功", result.response.assistantMessage.getString("content"))
            assertTrue(innerDelays.isEmpty())
            assertEquals(listOf(2_000L, 4_000L), outerDelays)
            assertEquals(3, recordedRequests.size)
        }
    }

    @Test
    fun non429ErrorPropagatesImmediatelyWithoutRotating() {
        val recordedRequests = CopyOnWriteArrayList<RecordedInferenceRequest>()

        withVertexTestServer(
            onInference = { exchange, recorded ->
                recordedRequests.add(recorded)
                respondJson(
                    exchange,
                    500,
                    """{"error":{"code":500,"message":"Internal server error","status":"INTERNAL"}}""",
                )
            },
        ) { baseUrl ->
            val saA = makeSaJson(projectId = "proj-a", clientEmail = "sa-a@proj-a.iam.gserviceaccount.com", privateKeyId = "kid-a", tokenUri = "$baseUrl/token-a")
            val saB = makeSaJson(projectId = "proj-b", clientEmail = "sa-b@proj-b.iam.gserviceaccount.com", privateKeyId = "kid-b", tokenUri = "$baseUrl/token-b")
            val poolJson = JSONArray().put(JSONObject(saA)).put(JSONObject(saB)).toString()
            val request = buildVertexRequest(baseUrl = baseUrl, apiKey = poolJson, providerId = "prov-vertex-500")

            val delays = mutableListOf<Long>()
            val failure = assertThrows(AgentModelFailure::class.java) {
                GeminiGenerateContentProvider.completeWithWait(
                    request = request,
                    runController = AgentRunController(),
                    waitDelay = delays::add,
                    onEvent = {},
                )
            }

            assertEquals("HTTP_500", failure.code)
            assertTrue(failure.retryable)
            assertTrue(delays.isEmpty())
            assertEquals(1, recordedRequests.size)
            assertEquals("proj-a", recordedRequests[0].projectHeader)

            val pool = VertexAiServiceAccountAuth.parseServiceAccountPool(poolJson)
            val poolKey = VertexCredentialRotation.poolKey("prov-vertex-500", pool)
            assertEquals("proj-a", VertexCredentialRotation.resolveActiveEntry(poolKey, pool).credentials.projectId)
        }
    }

    @Test
    fun displayApiKeySummaryFormatsSinglePoolArrayAndRegularApiKey() {
        val base = GeminiProviderSetting(id = "g1", name = "Gemini")

        assertEquals("未填写", base.copy(apiKey = "   ").displayApiKeySummary)
        assertEquals("AIza************7890", base.copy(apiKey = "AIzaSyTest1234567890").displayApiKeySummary)
        assertEquals("****", base.copy(apiKey = "1234").displayApiKeySummary)

        val singleObj = JSONObject()
            .put("client_email", "sa-a@proj-a.iam.gserviceaccount.com")
            .put("project_id", "proj-a")
            .toString()
        assertEquals("sa-a@proj-a.iam.gserviceaccount.com (proj-a)", base.copy(apiKey = singleObj).displayApiKeySummary)

        val singleObjNoProject = JSONObject()
            .put("client_email", "sa-a@proj-a.iam.gserviceaccount.com")
            .toString()
        assertEquals("sa-a@proj-a.iam.gserviceaccount.com", base.copy(apiKey = singleObjNoProject).displayApiKeySummary)

        val singleArray = JSONArray().put(JSONObject(singleObj)).toString()
        assertEquals("sa-a@proj-a.iam.gserviceaccount.com (proj-a)", base.copy(apiKey = singleArray).displayApiKeySummary)

        val objB = JSONObject()
            .put("client_email", "sa-b@proj-b.iam.gserviceaccount.com")
            .put("project_id", "proj-b")
        val twoArray = JSONArray().put(JSONObject(singleObj)).put(objB).toString()
        assertEquals("sa-a@proj-a.iam.gserviceaccount.com 等 2 个凭据", base.copy(apiKey = twoArray).displayApiKeySummary)

        val blankEmailArray = JSONArray()
            .put(JSONObject().put("project_id", "proj-a"))
            .put(objB)
            .toString()
        assertEquals("Vertex AI 凭据池（2 个）", base.copy(apiKey = blankEmailArray).displayApiKeySummary)
    }

    private fun buildVertexRequest(
        baseUrl: String,
        apiKey: String,
        providerId: String,
    ): ProviderRequest = ProviderRequest(
        config = AgentModelClient.ModelConfig(
            providerId = providerId,
            providerSourceType = "gemini",
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = "gemini-3.8-flash-tiered",
            systemPrompt = "",
            thinkingEnabled = false,
        ),
        messages = JSONArray().put(JSONObject().put("role", "user").put("content", "你好")),
        tools = JSONArray(),
    )

    private fun makeSaJson(
        projectId: String,
        clientEmail: String,
        privateKeyId: String,
        tokenUri: String,
    ): String = JSONObject()
        .put("type", "service_account")
        .put("project_id", projectId)
        .put("private_key_id", privateKeyId)
        .put("private_key", TEST_PKCS8_PEM)
        .put("client_email", clientEmail)
        .put("token_uri", tokenUri)
        .toString()

    private fun withVertexTestServer(
        onInference: (HttpExchange, RecordedInferenceRequest) -> Unit,
        block: (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress(0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor

        server.createContext("/token-a") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            respondJson(exchange, 200, """{"access_token":"ya29.token-a","expires_in":3600}""")
        }
        server.createContext("/token-b") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            respondJson(exchange, 200, """{"access_token":"ya29.token-b","expires_in":3600}""")
        }
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val query = exchange.requestURI.query?.let { "?$it" }.orEmpty()
            val recorded = RecordedInferenceRequest(
                pathAndQuery = "${exchange.requestURI.path}$query",
                projectHeader = exchange.requestHeaders.getFirst("x-goog-user-project"),
                authHeader = exchange.requestHeaders.getFirst("Authorization"),
            )
            onInference(exchange, recorded)
        }

        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun respondJson(exchange: HttpExchange, status: Int, jsonBody: String) {
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun respondSse(exchange: HttpExchange, text: String) {
        val sse = ("data: " + JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject()
                    .put("content", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text))))
                    .put("finishReason", "STOP")
            )
        ).toString() + "\n\ndata: [DONE]\n\n").toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.use { it.write(sse) }
    }

    private companion object {
        val TEST_PKCS8_PEM: String by lazy {
            val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            buildString {
                append("-----BEGIN PRIVATE KEY-----\n")
                append(Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keyPair.private.encoded))
                append("\n-----END PRIVATE KEY-----\n")
            }
        }
    }
}
