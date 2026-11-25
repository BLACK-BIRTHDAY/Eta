package io.github.mangi.eta.data.repository.catalog

import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.auth.ProviderCredentialBinding
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.provider.GeminiModelCapabilities
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiModelCatalogHttpTest {
    @Test
    fun remoteThinkingFlagTakesPrecedenceOverLocalKnowledge() {
        val models = GeminiModelCatalog.parsePage("""{"models":[
            {"name":"models/gemini-4-carbon","thinking":false},
            {"name":"models/gemini-future","thinking":true}]}""").models
        assertEquals(false, models.first().reasoning)
        assertNull(models.first().reasoningCapabilities)
        assertEquals(true, models.last().reasoning)
        assertNull(models.last().reasoningCapabilities)
    }

    @Test
    fun carbonCatalogEntryIncludesDocumentedThinkingCapabilities() {
        val model = GeminiModelCatalog.parsePage("""{"models":[{"name":"models/gemini-4-carbon",
            "displayName":"Gemini 4 Carbon","supportedGenerationMethods":["generateContent"]}]}""")
            .models.single()
        assertTrue(model.supportsReasoning)
        assertEquals(listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
            requireNotNull(model.reasoningCapabilities).supportedEfforts)
        assertEquals(ReasoningEffort.MEDIUM, model.reasoningCapabilities.defaultEffort)
    }

    @Test
    fun neonAndHydrogenCatalogEntriesIncludeXHighThinkingCapabilities() {
        val models = GeminiModelCatalog.parsePage("""{"models":[
            {"name":"models/gemini-4-neon","displayName":"Gemini 4 Neon","supportedGenerationMethods":["generateContent"]},
            {"name":"models/gemini-4-hydrogen","displayName":"Gemini 4 Hydrogen","supportedGenerationMethods":["generateContent"]}]}""")
            .models
        assertEquals(listOf("gemini-4-neon", "gemini-4-hydrogen"), models.map { it.modelId })
        for (model in models) {
            assertTrue(model.supportsReasoning)
            val capabilities = requireNotNull(model.reasoningCapabilities)
            assertEquals(
                listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH, ReasoningEffort.XHIGH),
                capabilities.supportedEfforts,
            )
            assertEquals(ReasoningEffort.HIGH, capabilities.defaultEffort)
        }
    }

    @Test
    fun vertexModeProbesTheSelectedModelAndReports404WithoutRetry() = runBlocking {
        val requestedPaths = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requestedPaths += exchange.requestURI.rawPath
            if (requestedPaths.size == 1) {
                val body = """{"error":{"code":404,"message":"Publisher Model `projects/11223344/locations/asia-southeast1/publishers/google/models/gemini-4-carbon` was not found"}}"""
                    .toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(404, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } else {
                val body = """{"totalTokens":2}""".toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            val vertexProvider = GeminiProviderSetting(
                id = "vertex",
                name = "Vertex AI",
                baseUrl = "http://127.0.0.1:${server.address.port}/v1beta1",
                apiKey = "AQ.fixture-key",
                endpointMode = GeminiEndpointMode.VERTEX_AI,
                models = listOf(
                    Model(id = "h", modelId = "gemini-4-hydrogen", displayName = "Gemini 4 Hydrogen"),
                    Model(id = "c", modelId = "gemini-4-carbon", displayName = "Gemini 4 Carbon"),
                ),
            )
            val fetchFailure = RemoteModelFetcher.fetchCatalog(vertexProvider, OkHttpClient(), noOAuth).exceptionOrNull()
            assertTrue(fetchFailure?.message.orEmpty().contains("Vertex AI"))
            assertTrue(requestedPaths.isEmpty())

            val client = OkHttpClient()
            val failed = RemoteModelFetcher.testVertexConnection(vertexProvider, client, preferredModelId = "c")
            assertEquals("HTTP_404", (failed.exceptionOrNull() as AgentModelFailure).code)
            val path = "/v1beta1/publishers/google/models/gemini-4-carbon:countTokens"
            assertEquals(listOf(path), requestedPaths)
            val probe = RemoteModelFetcher.testVertexConnection(vertexProvider, client, preferredModelId = "c").getOrThrow()
            assertEquals("gemini-4-carbon", probe)
            assertEquals(listOf(path, path), requestedPaths)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun paginatesWithNativeAuthenticationNormalizesNamesAndDoesNotInferUnknownCapabilities() = runBlocking {
        withServer(listOf(
            """{"models":[{"name":"models/gemini-3.8-flash","displayName":"Flash","inputTokenLimit":1048576,
                 "supportedGenerationMethods":["generateContent"]}],"nextPageToken":"page-2"}""",
            """{"models":[{"name":"models/gemini-future","displayName":"未来模型","supportedGenerationMethods":["generateContent"]},
                 {"name":"models/gemini-3.8-flash","displayName":"重复"},
                 {"name":"models/gemini-embedding","supportedGenerationMethods":["embedContent"]}]}""",
        )) { url, requests ->
            val provider = provider(url).copy(customHeaders = listOf(CustomHeader("x-goog-api-key", "replacement-must-not-apply")))
            val result = RemoteModelFetcher.fetchCatalog(provider, OkHttpClient(), noOAuth).getOrThrow()
            assertEquals(listOf("gemini-3.8-flash", "gemini-future"), result.models.map { it.modelId })
            assertTrue(requests.all { it.key == "fixture-key" && it.authorization == null && !it.query.contains("key=") })
            assertEquals("pageSize=1000", requests[0].query)
            assertEquals("pageSize=1000&pageToken=page-2", requests[1].query)
            val known = result.models.first()
            assertEquals(1_048_576, known.effectiveContextWindow)
            assertEquals(ReasoningEffort.MEDIUM, known.reasoningCapabilities!!.defaultEffort)
            assertTrue(known.supportsVision && known.supportsTools)
            val unknown = result.models.last()
            assertNull(unknown.toolCall)
            assertNull(unknown.reasoningCapabilities)
            assertFalse(GeminiModelCapabilities.supportsHostedSearch(unknown.modelId))
            assertNull(result.accountBinding)
        }
    }

    @Test
    fun repeatedPaginationTokenFailsWithoutReturningAPartialCatalog() = runBlocking {
        val body = """{"models":[{"name":"models/gemini-3.8-flash"}],"nextPageToken":"same"}"""
        withServer(listOf(body, body)) { url, requests ->
            val result = RemoteModelFetcher.fetchCatalog(provider(url), OkHttpClient(), noOAuth)
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()!!.message!!.contains("重复分页令牌"))
            assertEquals(2, requests.size)
        }
    }

    @Test
    fun catalogBudgetAppliesAcrossPages() = runBlocking {
        val padding = "x".repeat(2_200_000)
        withServer(listOf(
            """{"models":[],"padding":"$padding","nextPageToken":"next"}""",
            """{"models":[],"padding":"$padding"}""",
        )) { url, requests ->
            val result = RemoteModelFetcher.fetchCatalog(provider(url), OkHttpClient(), noOAuth)
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()!!.message!!.contains("大小限制"))
            assertEquals(2, requests.size)
        }
    }

    @Test
    fun malformedCatalogPagesFailInsteadOfSilentlyDroppingModels() {
        for (body in listOf("{}", "{", """{"models":[{}]}""", """{"models":[],"nextPageToken":17}""",
            """{"error":{"message":"fixture"},"models":[]}""")) {
            assertTrue(runCatching { GeminiModelCatalog.parsePage(body) }.isFailure)
        }
    }

    @Test
    fun rootProxyWithoutV1BetaRequestsV1BetaModelsAndParsesMediaModels() = runBlocking {
        withServer(listOf(
            """{"models":[
                {"name":"models/gemini-3.1-flash-image","displayName":"Flash Image",
                 "supportedGenerationMethods":["generateImages"]},
                {"name":"models/gemini-omni-1.2-flash","displayName":"Gemini Omni 1.2 Flash",
                 "supportedGenerationMethods":["predictLongRunning"]},
                {"name":"models/gemini-4-hydrogen","displayName":"Gemini 4 Hydrogen",
                 "supportedGenerationMethods":["interactions"]}
            ]}""",
        )) { url, requests ->
            val provider = provider(url)
            val result = RemoteModelFetcher.fetchCatalog(provider, OkHttpClient(), noOAuth).getOrThrow()
            assertEquals("/v1beta/models", requests.single().path)
            val imageModel = result.models.single { it.modelId == "gemini-3.1-flash-image" }
            assertEquals(listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY), imageModel.outputModalities)
            assertTrue(imageModel.outputModalities.contains(Model.IMAGE_MODALITY))
            assertEquals(true, imageModel.reasoning)
            assertEquals(
                listOf(ReasoningEffort.MINIMAL, ReasoningEffort.HIGH),
                requireNotNull(imageModel.reasoningCapabilities).supportedEfforts,
            )

            val videoModel = result.models.single { it.modelId == "gemini-omni-1.2-flash" }
            assertEquals(listOf("video"), videoModel.outputModalities)
            assertEquals(false, videoModel.toolCall)
            assertEquals(false, videoModel.reasoning)
            assertNull(videoModel.reasoningCapabilities)

            val hydrogen = result.models.single { it.modelId == "gemini-4-hydrogen" }
            assertEquals(
                listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH, ReasoningEffort.XHIGH),
                requireNotNull(hydrogen.reasoningCapabilities).supportedEfforts,
            )
        }
        val parsedImage = GeminiModelCatalog.parsePage("""{"models":[
            {"name":"models/nano-banana-pro","displayName":"Nano Banana","thinking":true},
            {"name":"models/gemini-nano-banana-2.1","displayName":"Nano Banana 2.1"}]}""").models
        val unconfirmed = parsedImage.first { it.modelId == "nano-banana-pro" }
        assertEquals(false, unconfirmed.reasoning)
        assertNull(unconfirmed.reasoningCapabilities)
        assertEquals(listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY), unconfirmed.outputModalities)

        val banana21 = parsedImage.first { it.modelId == "gemini-nano-banana-2.1" }
        assertEquals(true, banana21.reasoning)
        assertEquals(
            listOf(ReasoningEffort.MINIMAL, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
            requireNotNull(banana21.reasoningCapabilities).supportedEfforts,
        )
    }

    @Test
    fun cancellingDuringResponseBodyReadStopsPagination() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val count = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val handler = com.sun.net.httpserver.HttpHandler { exchange ->
            count.incrementAndGet()
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write('{'.code)
            exchange.responseBody.flush()
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            exchange.close()
        }
        server.createContext("/v1beta/models", handler)
        server.createContext("/models", handler)
        server.start()
        try {
            val operation = launch {
                RemoteModelFetcher.fetchCatalog(provider("http://127.0.0.1:${server.address.port}"), OkHttpClient(), noOAuth)
                error("取消后不应成功返回目录")
            }
            assertTrue(withContext(Dispatchers.IO) { started.await(3, TimeUnit.SECONDS) })
            withTimeout(3_000) { operation.cancelAndJoin() }
            assertTrue(operation.isCancelled)
            assertEquals(1, count.get())
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    private data class SeenRequest(
        val query: String,
        val key: String?,
        val authorization: String?,
        val path: String = "",
    )

    private suspend fun withServer(bodies: List<String>, block: suspend (String, List<SeenRequest>) -> Unit) {
        val requests = Collections.synchronizedList(mutableListOf<SeenRequest>())
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val handler = com.sun.net.httpserver.HttpHandler { exchange ->
            requests += SeenRequest(
                query = exchange.requestURI.rawQuery.orEmpty(),
                key = exchange.requestHeaders.getFirst("x-goog-api-key"),
                authorization = exchange.requestHeaders.getFirst("Authorization"),
                path = exchange.requestURI.path,
            )
            val bytes = bodies[calls.getAndIncrement().coerceAtMost(bodies.lastIndex)].toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.createContext("/v1beta/models", handler)
        server.createContext("/models", handler)
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}", requests)
        } finally {
            server.stop(0)
        }
    }

    private fun provider(baseUrl: String) = GeminiProviderSetting(
        id = "fixture-gemini", name = "Gemini", baseUrl = baseUrl, apiKey = "fixture-key",
    )

    private val noOAuth = object : RemoteModelFetcher.Credentials {
        override fun binding(providerId: String, authMode: String): ProviderCredentialBinding = error("不应读取 OAuth 账号")
        override fun isCurrent(binding: ProviderCredentialBinding): Boolean = error("不应读取 OAuth 账号")
        override fun accessToken(providerId: String, authMode: String, controller: AgentRunController, rejected: String?): String =
            error("不应读取 OAuth 令牌")
    }
}
