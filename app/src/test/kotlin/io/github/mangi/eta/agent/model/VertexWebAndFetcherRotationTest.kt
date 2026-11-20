package io.github.mangi.eta.agent.model

import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.web.AgentWebTools
import io.github.mangi.eta.agent.web.ConfigurableWebBackends
import io.github.mangi.eta.agent.web.WebHttpTransport
import io.github.mangi.eta.agent.web.WebRequestException
import io.github.mangi.eta.agent.web.WebToolsRuntimeConfig
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.WebToolBackend
import io.github.mangi.eta.data.provider.OfficialModelCatalog
import io.github.mangi.eta.data.repository.GeminiWebCredentials
import io.github.mangi.eta.data.repository.RemoteModelFetcher
import io.github.mangi.eta.data.repository.VertexRateLimitedException
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class VertexWebAndFetcherRotationTest {

    private data class RecordedRequest(
        val url: String,
        val authorization: String?,
        val userProject: String?,
    )

    private val privateKeyPem: String by lazy {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        buildString {
            append("-----BEGIN PRIVATE KEY-----\n")
            append(Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keyPair.private.encoded))
            append("\n-----END PRIVATE KEY-----\n")
        }
    }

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

    private fun makeSaJson(projectId: String, tokenBaseUrl: String): String =
        JSONObject()
            .put("type", "service_account")
            .put("project_id", projectId)
            .put("private_key_id", "kid-$projectId")
            .put("private_key", privateKeyPem)
            .put("client_email", "sa-$projectId@$projectId.iam.gserviceaccount.com")
            .put("token_uri", "$tokenBaseUrl/token/$projectId")
            .toString()

    private fun makePoolJson(tokenBaseUrl: String, vararg projectIds: String): String =
        JSONArray().apply {
            projectIds.forEach { put(JSONObject(makeSaJson(it, tokenBaseUrl))) }
        }.toString()

    private fun successSseBody(): String =
        "data: " + JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject()
                    .put(
                        "content",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", "Grounded search answer")),
                        ),
                    )
                    .put(
                        "groundingMetadata",
                        JSONObject().put(
                            "groundingChunks",
                            JSONArray().put(
                                JSONObject().put(
                                    "web",
                                    JSONObject()
                                        .put("uri", "https://example.test/vertex-result")
                                        .put("title", "Vertex Grounding Result"),
                                ),
                            ),
                        ),
                    ),
            ),
        ).toString() + "\n\n"

    private fun withLocalServer(
        handler: (path: String, userProject: String?, auth: String?) -> Pair<Int, String>,
        block: (baseUrl: String) -> Unit,
    ) {
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
            exchange.requestBody.readBytes()
            val (code, bodyText) = if (exchange.requestURI.rawPath.startsWith("/token/")) {
                val proj = exchange.requestURI.rawPath.removePrefix("/token/")
                200 to JSONObject()
                    .put("access_token", "tok-$proj")
                    .put("expires_in", 3600)
                    .put("token_type", "Bearer")
                    .toString()
            } else {
                handler(
                    path,
                    exchange.requestHeaders.getFirst("x-goog-user-project"),
                    exchange.requestHeaders.getFirst("Authorization"),
                )
            }
            val bytes = bodyText.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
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
    fun backwardsCompatibleDefaultsForCredentialsAndRuntimeConfig() {
        val creds = GeminiWebCredentials(
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "key",
            model = "gemini-3.8-flash",
            hostedWebSearchEnabled = false,
        )
        assertEquals("", creds.providerId)
        assertEquals("", WebToolsRuntimeConfig().geminiProviderId)
    }

    @Test
    fun searchGeminiRotatesAfterThree429sUpdatesEndpointAndHeaderResetsBackoffAndPersistsPointer() {
        withLocalServer({ _, _, _ -> 404 to "{}" }) { tokenBaseUrl ->
            val poolJson = makePoolJson(tokenBaseUrl, "proj-1", "proj-2")
            val recorded = mutableListOf<RecordedRequest>()
            val callCounter = AtomicInteger(0)
            val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
                val req = chain.request()
                recorded += RecordedRequest(
                    url = req.url.toString(),
                    authorization = req.header("Authorization"),
                    userProject = req.header("x-goog-user-project"),
                )
                val attempt = callCounter.incrementAndGet()
                if (attempt <= 3) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(429)
                        .message("Too Many Requests")
                        .body("""{"error":{"code":429}}""".toResponseBody())
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "text/event-stream")
                        .body(successSseBody().toResponseBody())
                        .build()
                }
            }).build()
            val transport = WebHttpTransport(client)
            val delays = mutableListOf<Long>()

            val firstPage = ConfigurableWebBackends.searchGemini(
                transport = transport,
                baseUrl = "https://aiplatform.googleapis.com/v1/projects/proj-1/locations/global",
                apiKey = poolJson,
                model = "gemini-3.8-flash",
                query = "vertex rotation query",
                maxResults = 5,
                ensureActive = {},
                providerId = "web-prov-rot",
                waitDelay = { delays.add(it) },
            )

            assertEquals(listOf(2_000L, 4_000L), delays)
            assertEquals(4, recorded.size)
            for (i in 0..2) {
                assertTrue(recorded[i].url.contains("/projects/proj-1/"))
                assertEquals("proj-1", recorded[i].userProject)
                assertEquals("Bearer tok-proj-1", recorded[i].authorization)
            }
            assertTrue(recorded[3].url.contains("/projects/proj-2/"))
            assertEquals("proj-2", recorded[3].userProject)
            assertEquals("Bearer tok-proj-2", recorded[3].authorization)
            assertTrue(firstPage.searchUrl.contains("/projects/proj-2/"))
            assertEquals("Vertex Grounding Result", firstPage.results.single().title)

            // 后续请求应直接从已持久化的内存指针 proj-2 发起
            recorded.clear()
            delays.clear()
            val secondPage = ConfigurableWebBackends.searchGemini(
                transport = transport,
                baseUrl = "https://aiplatform.googleapis.com/v1/projects/proj-1/locations/global",
                apiKey = poolJson,
                model = "gemini-3.8-flash",
                query = "follow up query",
                maxResults = 5,
                ensureActive = {},
                providerId = "web-prov-rot",
                waitDelay = { delays.add(it) },
            )
            assertTrue(delays.isEmpty())
            assertEquals(1, recorded.size)
            assertTrue(recorded[0].url.contains("/projects/proj-2/"))
            assertEquals("proj-2", recorded[0].userProject)
            assertEquals("Bearer tok-proj-2", recorded[0].authorization)
            assertTrue(secondPage.searchUrl.contains("/projects/proj-2/"))
        }
    }

    @Test
    fun searchGeminiThrowsSearchRateLimitedOnFullPoolExhaustion() {
        withLocalServer({ _, _, _ -> 404 to "{}" }) { tokenBaseUrl ->
            val poolJson = makePoolJson(tokenBaseUrl, "proj-1", "proj-2")
            val recorded = mutableListOf<RecordedRequest>()
            val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
                val req = chain.request()
                recorded += RecordedRequest(
                    url = req.url.toString(),
                    authorization = req.header("Authorization"),
                    userProject = req.header("x-goog-user-project"),
                )
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(429)
                    .message("Too Many Requests")
                    .body("{}".toResponseBody())
                    .build()
            }).build()
            val transport = WebHttpTransport(client)

            try {
                ConfigurableWebBackends.searchGemini(
                    transport = transport,
                    baseUrl = "https://aiplatform.googleapis.com/v1/projects/proj-1/locations/global",
                    apiKey = poolJson,
                    model = "gemini-3.8-flash",
                    query = "exhausted query",
                    maxResults = 5,
                    ensureActive = {},
                    providerId = "web-prov-exhaust",
                    waitDelay = {},
                )
                fail("Expected WebRequestException")
            } catch (expected: WebRequestException) {
                assertEquals("SEARCH_RATE_LIMITED", expected.code)
                assertEquals(429, expected.status)
            }

            assertEquals(6, recorded.size)
            assertEquals(listOf("proj-1", "proj-1", "proj-1", "proj-2", "proj-2", "proj-2"), recorded.map { it.userProject })
        }
    }

    @Test
    fun fetchVertexGeminiRotatesAfterThree429sAndSwitchesHeaders() {
        val catalog1Calls = AtomicInteger(0)
        val catalogRequests = mutableListOf<RecordedRequest>()

        withLocalServer({ path, userProject, auth ->
            catalogRequests += RecordedRequest(path, auth, userProject)
            if (path == "/catalog1") {
                val n = catalog1Calls.incrementAndGet()
                if (n <= 3) {
                    429 to """{"error":{"code":429}}"""
                } else {
                    200 to JSONObject().put(
                        "models",
                        JSONArray().put(
                            JSONObject()
                                .put("name", "models/gemini-4-argon")
                                .put("displayName", "Gemini 4 Argon")
                                .put("supportedGenerationMethods", JSONArray().put("generateContent")),
                        ),
                    ).toString()
                }
            } else {
                200 to JSONObject().put(
                    "publisherModels",
                    JSONArray().put(
                        JSONObject()
                            .put("name", "publishers/google/models/gemini-3.8-flash")
                            .put("displayName", "Gemini 3.8 Flash"),
                    ),
                ).toString()
            }
        }) { baseUrl ->
            val poolJson = makePoolJson(baseUrl, "proj-1", "proj-2")
            val provider = GeminiProviderSetting(
                id = "fetcher-prov-rot",
                name = "Vertex",
                apiKey = poolJson,
            )
            val delays = mutableListOf<Long>()
            val models = RemoteModelFetcher.fetchVertexGemini(
                provider = provider,
                controller = AgentRunController(),
                client = AgentHttpClient.client,
                catalogUrls = listOf(
                    "$baseUrl/catalog1" to "获取 Gemini 模型失败",
                    "$baseUrl/catalog2" to "获取 Vertex AI 模型失败",
                ),
                waitDelay = { delays.add(it) },
            )

            assertEquals(listOf(2_000L, 4_000L), delays)
            assertEquals(5, catalogRequests.size)
            assertEquals(listOf("proj-1", "proj-1", "proj-1", "proj-2", "proj-2"), catalogRequests.map { it.userProject })
            assertEquals(
                listOf("Bearer tok-proj-1", "Bearer tok-proj-1", "Bearer tok-proj-1", "Bearer tok-proj-2", "Bearer tok-proj-2"),
                catalogRequests.map { it.authorization },
            )
            assertTrue(models.any { it.modelId == "gemini-4-argon" })
            assertTrue(models.any { it.modelId == "gemini-3.8-flash" })
        }
    }

    @Test
    fun fetchVertexGeminiPreservesIam403FallbackToOfficialModelCatalog() {
        val catalogRequests = mutableListOf<RecordedRequest>()
        withLocalServer({ path, userProject, auth ->
            catalogRequests += RecordedRequest(path, auth, userProject)
            403 to """{"error":{"code":403,"message":"IAM denied"}}"""
        }) { baseUrl ->
            val poolJson = makePoolJson(baseUrl, "proj-1", "proj-2")
            val provider = GeminiProviderSetting(
                id = "fetcher-prov-403",
                name = "Vertex",
                apiKey = poolJson,
            )
            val delays = mutableListOf<Long>()
            val models = RemoteModelFetcher.fetchVertexGemini(
                provider = provider,
                controller = AgentRunController(),
                client = AgentHttpClient.client,
                catalogUrls = listOf(
                    "$baseUrl/catalog1" to "获取 Gemini 模型失败",
                    "$baseUrl/catalog2" to "获取 Vertex AI 模型失败",
                ),
                waitDelay = { delays.add(it) },
            )

            assertTrue(delays.isEmpty())
            assertEquals(2, catalogRequests.size)
            assertEquals(listOf("proj-1", "proj-1"), catalogRequests.map { it.userProject })
            val officialIds = OfficialModelCatalog.modelsForProvider(provider).map { it.modelId }.toSet()
            assertTrue(officialIds.isNotEmpty())
            assertTrue(models.map { it.modelId }.containsAll(officialIds))
        }
    }

    @Test
    fun fetchVertexGeminiThrowsWhenAllCredentialsExhaust429s() {
        val catalogRequests = mutableListOf<RecordedRequest>()
        withLocalServer({ path, userProject, auth ->
            catalogRequests += RecordedRequest(path, auth, userProject)
            429 to """{"error":{"code":429}}"""
        }) { baseUrl ->
            val poolJson = makePoolJson(baseUrl, "proj-1", "proj-2")
            val provider = GeminiProviderSetting(
                id = "fetcher-prov-exhaust",
                name = "Vertex",
                apiKey = poolJson,
            )

            try {
                RemoteModelFetcher.fetchVertexGemini(
                    provider = provider,
                    controller = AgentRunController(),
                    client = AgentHttpClient.client,
                    catalogUrls = listOf(
                        "$baseUrl/catalog1" to "获取 Gemini 模型失败",
                        "$baseUrl/catalog2" to "获取 Vertex AI 模型失败",
                    ),
                    waitDelay = {},
                )
                fail("Expected VertexRateLimitedException")
            } catch (_: VertexRateLimitedException) {
                // expected
            }

            assertEquals(12, catalogRequests.size)
        }
    }

    @Test
    fun fetchVertexGeminiAndAgentWebToolsShareActivePointerForSameProviderId() {
        val catalog1Calls = AtomicInteger(0)
        withLocalServer({ path, _, _ ->
            if (path == "/catalog1" && catalog1Calls.incrementAndGet() <= 3) {
                429 to "{}"
            } else {
                200 to JSONObject().put(
                    "models",
                    JSONArray().put(
                        JSONObject()
                            .put("name", "models/gemini-4-argon")
                            .put("supportedGenerationMethods", JSONArray().put("generateContent")),
                    ),
                ).toString()
            }
        }) { baseUrl ->
            val sharedProviderId = "shared-vertex-provider"
            val poolJson = makePoolJson(baseUrl, "proj-1", "proj-2")
            val provider = GeminiProviderSetting(
                id = sharedProviderId,
                name = "Vertex Shared",
                apiKey = poolJson,
            )

            RemoteModelFetcher.fetchVertexGemini(
                provider = provider,
                controller = AgentRunController(),
                client = AgentHttpClient.client,
                catalogUrls = listOf("$baseUrl/catalog1" to "获取 Gemini 模型失败"),
                waitDelay = {},
            )

            val webRequests = mutableListOf<RecordedRequest>()
            val webClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
                val req = chain.request()
                webRequests += RecordedRequest(
                    url = req.url.toString(),
                    authorization = req.header("Authorization"),
                    userProject = req.header("x-goog-user-project"),
                )
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "text/event-stream")
                    .body(successSseBody().toResponseBody())
                    .build()
            }).build()

            val runtimeConfig = WebToolsRuntimeConfig(
                searchBackend = WebToolBackend.GEMINI,
                geminiBaseUrl = "https://aiplatform.googleapis.com/v1/projects/proj-1/locations/global",
                geminiApiKey = poolJson,
                geminiModel = "gemini-3.8-flash",
                geminiProviderId = sharedProviderId,
            )

            AgentWebTools(WebHttpTransport(webClient), runtimeConfig = { runtimeConfig }).use { tools ->
                val result = JSONObject(
                    tools.execute("web_search", JSONObject().put("query", "shared pointer test")),
                )
                assertTrue(result.toString(), result.getBoolean("ok"))
                assertEquals(1, webRequests.size)
                assertTrue(webRequests[0].url.contains("/projects/proj-2/"))
                assertEquals("proj-2", webRequests[0].userProject)
                assertEquals("Bearer tok-proj-2", webRequests[0].authorization)
                assertTrue(result.getString("search_url").contains("/projects/proj-2/"))
            }
        }
    }

    @Test
    fun fetchVertexGeminiPropagatesCancellationImmediatelyWithoutFallback() {
        val controller = AgentRunController()
        val callCount = AtomicInteger(0)

        withLocalServer({ path, _, _ ->
            if (path == "/catalog1") {
                callCount.incrementAndGet()
                controller.cancel()
                500 to "{}"
            } else {
                callCount.incrementAndGet()
                200 to "{}"
            }
        }) { baseUrl ->
            val poolJson = makePoolJson(baseUrl, "proj-1", "proj-2")
            val provider = GeminiProviderSetting(
                id = "fetcher-cancel",
                name = "Vertex Cancel",
                apiKey = poolJson,
            )

            try {
                RemoteModelFetcher.fetchVertexGemini(
                    provider = provider,
                    controller = controller,
                    client = AgentHttpClient.client,
                    catalogUrls = listOf(
                        "$baseUrl/catalog1" to "获取 Gemini 模型失败",
                        "$baseUrl/catalog2" to "获取 Vertex AI 模型失败",
                    ),
                    waitDelay = {},
                )
                fail("Expected AgentRunCancelledException")
            } catch (_: AgentRunCancelledException) {
                // expected
            }
            assertEquals(1, callCount.get())
        }
    }
}
