package io.github.mangi.eta.agent.videogen

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.imagegen.ImageGenInputImage
import io.github.mangi.eta.agent.model.provider.ProviderUrls
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.CustomHeader
import java.io.File
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GeminiVideoClientTest {

    private lateinit var tempDir: File

    private val samplePng = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private val sampleMp4 = byteArrayOf(
        0x00, 0x00, 0x00, 0x18,
        'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte(),
        0x00, 0x00, 0x00, 0x00,
    )

    private val sampleMp4B64 = Base64.getEncoder().encodeToString(sampleMp4)

    @Before
    fun setUp() {
        tempDir = File(System.getProperty("java.io.tmpdir"), "gemini_video_client_test_${System.nanoTime()}").apply {
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun providerUrlsAndAuthHeaderRulesMatchOfficialAndProxyEndpoints() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-nano-banana-2.1:generateContent",
            ProviderUrls.geminiGenerateContentUrl("https://generativelanguage.googleapis.com", "models/gemini-nano-banana-2.1"),
        )
        assertEquals(
            "https://proxy.example.com/v1beta/models/gemini-omni-1.2-flash:predictLongRunning",
            ProviderUrls.geminiPredictLongRunningUrl("https://proxy.example.com/v1beta/", "gemini-omni-1.2-flash"),
        )
        assertEquals(
            "https://proxy.example.com/v1beta/operations/op1~op2",
            ProviderUrls.geminiOperationUrl("https://proxy.example.com", "operations/op1~op2"),
        )
        assertEquals(
            "https://proxy.example.com/v1beta/operations/op99",
            ProviderUrls.geminiOperationUrl("https://proxy.example.com/v1beta", "op99"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/veo-3.1-generate-preview/operations/op-veo",
            ProviderUrls.geminiOperationUrl(
                "https://generativelanguage.googleapis.com/v1beta",
                "models/veo-3.1-generate-preview/operations/op-veo",
            ),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/upload/v1beta/files",
            ProviderUrls.geminiFileUploadUrl("https://generativelanguage.googleapis.com/v1beta/"),
        )
        assertEquals(
            "https://proxy.example.com/google/upload/v1beta/files",
            ProviderUrls.geminiFileUploadUrl("https://proxy.example.com/google/v1/"),
        )

        // 官方主机只发 x-goog-api-key，不发 Authorization: Bearer。
        val officialUrl = "https://generativelanguage.googleapis.com/v1beta/models/veo-3.1-generate-preview:predictLongRunning".toHttpUrl()
        val officialReq = GeminiVideoClient.applyGeminiAuthHeaders(
            builder = Request.Builder().url(officialUrl),
            url = officialUrl,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            apiKey = "AIza-official-key",
            customHeaders = listOf(CustomHeader("X-Custom", "1"), CustomHeader("Authorization", "evil")),
        ).build()
        assertEquals("AIza-official-key", officialReq.header("x-goog-api-key"))
        assertNull(officialReq.header("Authorization"))
        assertEquals("1", officialReq.header("X-Custom"))

        // 非官方代理主机同时发 x-goog-api-key 与 Authorization: Bearer。
        val proxyUrl = "https://relay.example.com/v1beta/models/gemini-omni-1.2-flash:predictLongRunning".toHttpUrl()
        val proxyReq = GeminiVideoClient.applyGeminiAuthHeaders(
            builder = Request.Builder().url(proxyUrl),
            url = proxyUrl,
            baseUrl = "https://relay.example.com/v1beta",
            apiKey = "relay-secret",
            customHeaders = listOf(CustomHeader("X-Tenant", "demo")),
        ).build()
        assertEquals("relay-secret", proxyReq.header("x-goog-api-key"))
        assertEquals("Bearer relay-secret", proxyReq.header("Authorization"))
        assertEquals("demo", proxyReq.header("X-Tenant"))
    }

    @Test
    fun downloadAndUploadUrlResolutionHandlesFilesRelativeOfficialAndLoopbackRewrite() {
        val proxyBase = "https://ai.example.com/gw/v1beta"
        assertEquals(
            "https://ai.example.com/gw/v1beta/files/abc123:download?alt=media",
            GeminiVideoClient.resolveDownloadUrl("files/abc123", proxyBase).toString(),
        )
        assertEquals(
            "https://ai.example.com/gw/v1beta/files/abc123:download?alt=media",
            GeminiVideoClient.resolveDownloadUrl("/v1beta/files/abc123:download?alt=media", proxyBase).toString(),
        )
        // aistudio2api 返回的官方文件 URI 在代理模式下重写回代理地址。
        assertEquals(
            "https://ai.example.com/gw/v1beta/files/drive99:download?alt=media",
            GeminiVideoClient.resolveDownloadUrl(
                "https://generativelanguage.googleapis.com/v1beta/files/drive99",
                proxyBase,
            ).toString(),
        )
        // 反向代理场景下后端返回 127.0.0.1，自动重写为外部 proxyBase 源与路径前缀。
        assertEquals(
            "https://ai.example.com/gw/v1beta/files/local1:download?alt=media",
            GeminiVideoClient.resolveDownloadUrl(
                "http://127.0.0.1:8080/v1beta/files/local1:download?alt=media",
                proxyBase,
            ).toString(),
        )
        assertEquals(
            "https://ai.example.com/gw/upload/v1beta/files?upload_id=u1&upload_protocol=resumable",
            GeminiVideoClient.resolveUploadSessionUrl(
                "http://127.0.0.1:8080/upload/v1beta/files?upload_id=u1&upload_protocol=resumable",
                proxyBase,
            ).toString(),
        )
        assertEquals("files/local1", GeminiVideoClient.extractRemoteFileId("http://127.0.0.1:8080/v1beta/files/local1:download?alt=media"))
        assertNull(GeminiVideoClient.extractRemoteFileId("https://cdn.example.com/video.mp4"))
    }

    @Test
    fun generateVideoPredictLongRunningPollsAndDownloadsMultipleSamples() {
        val pollCount = AtomicInteger(0)
        val capturedSubmitBody = AtomicReference<JSONObject>()
        val capturedAuthHeaders = CopyOnWriteArrayList<Pair<String?, String?>>()

        val server = startServer { exchange ->
            val path = exchange.requestURI.path
            capturedAuthHeaders += exchange.requestHeaders.getFirst("x-goog-api-key") to exchange.requestHeaders.getFirst("Authorization")
            when {
                exchange.requestMethod == "POST" && path == "/v1beta/models/gemini-omni-1.2-flash:predictLongRunning" -> {
                    val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    capturedSubmitBody.set(body)
                    exchange.respondJson(200, JSONObject().put("name", "operations/op1~op2"))
                }
                exchange.requestMethod == "GET" && path == "/v1beta/operations/op1~op2" -> {
                    if (pollCount.incrementAndGet() == 1) {
                        exchange.respondJson(200, JSONObject().put("name", "operations/op1~op2").put("done", false))
                    } else {
                        val origin = "http://127.0.0.1:${exchange.localAddress.port}"
                        val doneJson = JSONObject()
                            .put("name", "operations/op1~op2")
                            .put("done", true)
                            .put(
                                "response",
                                JSONObject().put(
                                    "generateVideoResponse",
                                    JSONObject().put(
                                        "generatedSamples",
                                        JSONArray()
                                            .put(
                                                JSONObject().put(
                                                    "video",
                                                    JSONObject()
                                                        .put("uri", "$origin/v1beta/files/vidfile1:download?alt=media")
                                                        .put("mimeType", "video/mp4"),
                                                ),
                                            )
                                            .put(
                                                JSONObject().put(
                                                    "video",
                                                    JSONObject()
                                                        .put("uri", "files/vidfile2")
                                                        .put("mimeType", "video/mp4"),
                                                ),
                                            ),
                                    ),
                                ),
                            )
                        exchange.respondJson(200, doneJson)
                    }
                }
                exchange.requestMethod == "GET" && path == "/v1beta/files/vidfile1:download" -> {
                    exchange.respondBytes(200, "video/mp4", sampleMp4)
                }
                exchange.requestMethod == "GET" && path == "/v1beta/files/vidfile2:download" -> {
                    exchange.respondBytes(200, "video/mp4", sampleMp4 + byteArrayOf(1, 2, 3, 4))
                }
                else -> exchange.respondText(404, "text/plain", "not found: $path")
            }
        }

        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val videos = GeminiVideoClient.generateVideo(
                connection = GeminiVideoConnection(baseUrl = baseUrl, apiKey = "proxy-key"),
                params = GeminiVideoGenerateParams(
                    model = "gemini-omni-1.2-flash",
                    prompt = "sunrise over alpine lake",
                    aspectRatio = "16:9",
                    durationSeconds = 8,
                    resolution = "1080p",
                    count = 2,
                    startFrame = ImageGenInputImage(samplePng, "image/png"),
                    referenceImages = listOf(ImageGenInputImage(samplePng, "image/png")),
                ),
                tempFileFactory = { File(tempDir, "gen_${System.nanoTime()}.tmp") },
                runController = AgentRunController(),
                pollIntervalMs = 5L,
            )

            assertEquals(2, videos.size)
            assertEquals("files/vidfile1", videos[0].remoteMediaId)
            assertEquals("files/vidfile2", videos[1].remoteMediaId)
            assertEquals("video/mp4", videos[0].mimeType)
            assertArrayEquals(sampleMp4, videos[0].tempFile.readBytes())
            assertEquals(sampleMp4.size + 4L, videos[1].bytes)
            assertEquals(2, pollCount.get())

            val submitted = capturedSubmitBody.get()
            assertNotNull(submitted)
            val inst = submitted.getJSONArray("instances").getJSONObject(0)
            assertEquals("sunrise over alpine lake", inst.getString("prompt"))
            assertTrue(inst.getJSONObject("image").has("inlineData"))
            assertEquals(1, inst.getJSONArray("referenceImages").length())
            val params = submitted.getJSONObject("parameters")
            assertEquals(2, params.getInt("numberOfVideos"))
            assertEquals("16:9", params.getString("aspectRatio"))
            assertEquals(8, params.getInt("durationSeconds"))
            assertEquals("1080p", params.getString("resolution"))

            assertTrue(capturedAuthHeaders.all { it.first == "proxy-key" && it.second == "Bearer proxy-key" })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun generateVideoRejectsEndFrameOnOmniAndSupportsVeoModelScopedOperationsAndLroErrors() {
        val err = runCatching {
            GeminiVideoClient.generateVideo(
                connection = GeminiVideoConnection(baseUrl = "http://127.0.0.1:9999", apiKey = "k"),
                params = GeminiVideoGenerateParams(
                    model = "gemini-omni-1.2-flash",
                    prompt = "test",
                    endFrame = ImageGenInputImage(samplePng, "image/png"),
                ),
                tempFileFactory = { File(tempDir, "unused.tmp") },
            )
        }.exceptionOrNull() as? GeminiVideoException
        assertNotNull(err)
        assertEquals("END_FRAME_UNSUPPORTED", err!!.code)

        // Veo 支持 lastFrame 与 models/.../operations/... 路径，且正确解析 LRO error。
        val capturedLastFrame = AtomicReference<Boolean>(false)
        val server = startServer { exchange ->
            val path = exchange.requestURI.path
            when {
                exchange.requestMethod == "POST" && path == "/v1beta/models/veo-3.1-generate-preview:predictLongRunning" -> {
                    val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    capturedLastFrame.set(body.getJSONArray("instances").getJSONObject(0).has("lastFrame"))
                    exchange.respondJson(
                        200,
                        JSONObject().put("name", "models/veo-3.1-generate-preview/operations/op-err-1"),
                    )
                }
                exchange.requestMethod == "GET" && path == "/v1beta/models/veo-3.1-generate-preview/operations/op-err-1" -> {
                    exchange.respondJson(
                        200,
                        JSONObject()
                            .put("name", "models/veo-3.1-generate-preview/operations/op-err-1")
                            .put("done", true)
                            .put(
                                "error",
                                JSONObject()
                                    .put("code", 8)
                                    .put("status", "RESOURCE_EXHAUSTED")
                                    .put("message", "Quota exceeded for Bearer secret-token-123456"),
                            ),
                    )
                }
                else -> exchange.respondText(404, "text/plain", "not found")
            }
        }
        try {
            val lroErr = runCatching {
                GeminiVideoClient.generateVideo(
                    connection = GeminiVideoConnection(
                        baseUrl = "http://127.0.0.1:${server.address.port}",
                        apiKey = "veo-key",
                    ),
                    params = GeminiVideoGenerateParams(
                        model = "veo-3.1-generate-preview",
                        prompt = "transition from day to night",
                        startFrame = ImageGenInputImage(samplePng, "image/png"),
                        endFrame = ImageGenInputImage(samplePng, "image/png"),
                    ),
                    tempFileFactory = { File(tempDir, "veo.tmp") },
                    pollIntervalMs = 5L,
                )
            }.exceptionOrNull() as? GeminiVideoException
            assertTrue(capturedLastFrame.get())
            assertNotNull(lroErr)
            assertEquals("GEMINI_VIDEO_RESOURCE_EXHAUSTED", lroErr!!.code)
            assertTrue(lroErr.message.contains("RESOURCE_EXHAUSTED"))
            assertFalse(lroErr.message.contains("secret-token-123456"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun editAndExtendHandleResumableUploadSseFileDataJsonInlineDataAndExpiredIdFallback() {
        val uploadStarts = AtomicInteger(0)
        val uploadFinalizes = AtomicInteger(0)
        val capturedGenBodies = CopyOnWriteArrayList<JSONObject>()
        val sourceFile = File(tempDir, "source.mp4").apply { writeBytes(sampleMp4) }

        val server = startServer { exchange ->
            val path = exchange.requestURI.path
            val query = exchange.requestURI.query.orEmpty()
            when {
                exchange.requestMethod == "POST" && path == "/upload/v1beta/files" && !query.contains("upload_id=") -> {
                    uploadStarts.incrementAndGet()
                    assertEquals("resumable", exchange.requestHeaders.getFirst("X-Goog-Upload-Protocol"))
                    assertEquals("start", exchange.requestHeaders.getFirst("X-Goog-Upload-Command"))
                    val origin = "http://127.0.0.1:${exchange.localAddress.port}"
                    exchange.responseHeaders.set("X-Goog-Upload-URL", "$origin/upload/v1beta/files?upload_id=sess1&upload_protocol=resumable")
                    exchange.responseHeaders.set("X-Goog-Upload-Status", "active")
                    exchange.sendResponseHeaders(200, -1L)
                    exchange.close()
                }
                exchange.requestMethod == "POST" && path == "/upload/v1beta/files" && query.contains("upload_id=sess1") -> {
                    uploadFinalizes.incrementAndGet()
                    assertEquals("upload, finalize", exchange.requestHeaders.getFirst("X-Goog-Upload-Command"))
                    val uploadedBytes = exchange.requestBody.use { it.readBytes() }
                    assertArrayEquals(sampleMp4, uploadedBytes)
                    exchange.respondJson(
                        200,
                        JSONObject().put(
                            "file",
                            JSONObject()
                                .put("name", "files/uploaded99")
                                .put("uri", "https://generativelanguage.googleapis.com/v1beta/files/uploaded99")
                                .put("mimeType", "video/mp4")
                                .put("state", "ACTIVE"),
                        ),
                    )
                }
                exchange.requestMethod == "POST" && path == "/v1beta/models/gemini-omni-1.2-flash:streamGenerateContent" -> {
                    val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    capturedGenBodies += body
                    val parts = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
                    val fileUri = parts.getJSONObject(0).getJSONObject("fileData").getString("fileUri")
                    if (fileUri.contains("expired404")) {
                        exchange.respondJson(
                            404,
                            JSONObject().put("error", JSONObject().put("status", "NOT_FOUND").put("message", "file expired")),
                        )
                        return@startServer
                    }
                    val task = body.getJSONObject("generationConfig").getJSONObject("videoConfig").getString("task")
                    if (task == "extend") {
                        // SSE 流式响应，包含 fileData（aistudio2api 风格 URI，需要重写回本服务下载）
                        val chunk1 = JSONObject().put(
                            "candidates",
                            JSONArray().put(
                                JSONObject().put(
                                    "content",
                                    JSONObject().put(
                                        "parts",
                                        JSONArray().put(JSONObject().put("thought", true).put("text", "planning")),
                                    ),
                                ),
                            ),
                        )
                        val chunk2 = JSONObject().put(
                            "candidates",
                            JSONArray().put(
                                JSONObject().put(
                                    "content",
                                    JSONObject().put(
                                        "parts",
                                        JSONArray().put(
                                            JSONObject().put(
                                                "fileData",
                                                JSONObject()
                                                    .put("mimeType", "video/mp4")
                                                    .put("fileUri", "https://generativelanguage.googleapis.com/v1beta/files/extout1"),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        )
                        val sse = "data: $chunk1\n\ndata: $chunk2\n\n".toByteArray(Charsets.UTF_8)
                        exchange.responseHeaders.set("Content-Type", "text/event-stream")
                        exchange.sendResponseHeaders(200, sse.size.toLong())
                        exchange.responseBody.use { it.write(sse) }
                    } else {
                        // 普通 JSON 响应，包含 inlineData Base64 MP4
                        val resp = JSONObject().put(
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
                                                    .put("mimeType", "video/mp4")
                                                    .put("data", sampleMp4B64),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        )
                        exchange.respondJson(200, resp)
                    }
                }
                exchange.requestMethod == "GET" && path == "/v1beta/files/extout1:download" -> {
                    exchange.respondBytes(200, "video/mp4", sampleMp4)
                }
                else -> exchange.respondText(404, "text/plain", "not found: $path")
            }
        }

        try {
            val conn = GeminiVideoConnection(
                baseUrl = "http://127.0.0.1:${server.address.port}/v1beta",
                apiKey = "k-edit",
            )

            // 1. extend：无 remoteMediaId -> 先 resumable 上传，再 SSE 返回 fileData 并流式下载
            val extended = GeminiVideoClient.editOrExtendVideo(
                connection = conn,
                params = GeminiVideoEditOrExtendParams(
                    action = "extend",
                    model = "gemini-omni-1.2-flash",
                    prompt = "camera pans up to starry sky",
                    sourceLocalFile = sourceFile,
                    aspectRatio = "16:9",
                    durationSeconds = 8,
                    resolution = "1080p",
                ),
                tempFileFactory = { File(tempDir, "ext_${System.nanoTime()}.tmp") },
                pollIntervalMs = 5L,
            )
            assertEquals(1, extended.size)
            assertEquals("files/extout1", extended[0].remoteMediaId)
            assertArrayEquals(sampleMp4, extended[0].tempFile.readBytes())
            assertEquals(1, uploadStarts.get())
            assertEquals(1, uploadFinalizes.get())
            val extBody = capturedGenBodies[0]
            assertEquals("extend", extBody.getJSONObject("generationConfig").getJSONObject("videoConfig").getString("task"))
            val extFmt = extBody.getJSONObject("generationConfig").getJSONObject("responseFormat").getJSONObject("video")
            assertEquals("16:9", extFmt.getString("aspectRatio"))
            assertEquals("8s", extFmt.getString("duration"))
            assertEquals("1080p", extFmt.getString("resolution"))

            // 2. edit 命中有效 remoteMediaId -> 0 上传，且未传格式参数时省略 responseFormat，解析 JSON inlineData
            val editedCached = GeminiVideoClient.editOrExtendVideo(
                connection = conn,
                params = GeminiVideoEditOrExtendParams(
                    action = "edit",
                    model = "gemini-omni-1.2-flash",
                    prompt = "make it golden hour",
                    sourceLocalFile = sourceFile,
                    sourceRemoteFileId = "files/extout1",
                ),
                tempFileFactory = { File(tempDir, "edit1_${System.nanoTime()}.tmp") },
                pollIntervalMs = 5L,
            )
            assertEquals(1, editedCached.size)
            assertArrayEquals(sampleMp4, editedCached[0].tempFile.readBytes())
            assertEquals(1, uploadStarts.get())
            val editBody = capturedGenBodies[1]
            assertEquals("edit", editBody.getJSONObject("generationConfig").getJSONObject("videoConfig").getString("task"))
            assertFalse(editBody.getJSONObject("generationConfig").has("responseFormat"))

            // 3. edit 遇到过期的 remoteMediaId (404) -> 自动回退重新上传本地文件并成功
            val editedFallback = GeminiVideoClient.editOrExtendVideo(
                connection = conn,
                params = GeminiVideoEditOrExtendParams(
                    action = "edit",
                    model = "gemini-omni-1.2-flash",
                    prompt = "add rain",
                    sourceLocalFile = sourceFile,
                    sourceRemoteFileId = "files/expired404",
                ),
                tempFileFactory = { File(tempDir, "edit2_${System.nanoTime()}.tmp") },
                pollIntervalMs = 5L,
            )
            assertEquals(1, editedFallback.size)
            assertEquals(2, uploadStarts.get())
            assertEquals(2, uploadFinalizes.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun downloadStripsAuthOnCrossOriginRedirect() {
        val cdnAuthSeen = AtomicReference<String?>(null)
        val cdnServer = startServer { exchange ->
            cdnAuthSeen.set(exchange.requestHeaders.getFirst("x-goog-api-key") ?: exchange.requestHeaders.getFirst("Authorization"))
            exchange.respondBytes(200, "video/mp4", sampleMp4)
        }
        val apiServer = startServer { exchange ->
            exchange.responseHeaders.set("Location", "http://127.0.0.1:${cdnServer.address.port}/signed.mp4")
            exchange.sendResponseHeaders(302, -1L)
            exchange.close()
        }
        try {
            val outFile = File(tempDir, "redir.tmp")
            val downloaded = GeminiVideoClient.downloadVideoToFile(
                connection = GeminiVideoConnection(
                    baseUrl = "http://127.0.0.1:${apiServer.address.port}",
                    apiKey = "super-secret-key",
                ),
                rawUri = "files/vid9",
                tempFile = outFile,
                runController = AgentRunController(),
            )
            assertEquals("files/vid9", downloaded.remoteMediaId)
            assertArrayEquals(sampleMp4, downloaded.tempFile.readBytes())
            assertNull("Cross-origin redirect must not forward API key", cdnAuthSeen.get())
        } finally {
            apiServer.stop(0)
            cdnServer.stop(0)
        }
    }

    private fun startServer(handler: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            try {
                handler(exchange)
            } catch (t: Throwable) {
                runCatching { exchange.respondText(500, "text/plain", t.message.orEmpty()) }
            }
        }
        server.start()
        return server
    }

    private fun HttpExchange.respondJson(code: Int, json: JSONObject) {
        respondText(code, "application/json", json.toString())
    }

    private fun HttpExchange.respondText(code: Int, contentType: String, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        responseHeaders.set("Content-Type", contentType)
        sendResponseHeaders(code, if (bytes.isEmpty()) -1L else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.use { it.write(bytes) } else responseBody.close()
    }

    private fun HttpExchange.respondBytes(code: Int, contentType: String, bytes: ByteArray) {
        responseHeaders.set("Content-Type", contentType)
        sendResponseHeaders(code, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
