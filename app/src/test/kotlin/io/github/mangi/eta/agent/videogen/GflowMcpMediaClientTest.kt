package io.github.mangi.eta.agent.videogen

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.imagegen.ImageGenInputImage
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.ImageGenAspectRatio
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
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
class GflowMcpMediaClientTest {

    private val samplePngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )

    private val sampleMp4Bytes = byteArrayOf(
        0x00, 0x00, 0x00, 0x18,
        'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte(),
        0x00, 0x00, 0x00, 0x00,
    )

    @Test
    fun sep2663AsyncImageGenUploadsRefPollsToCompletionAndDownloadsBytes() {
        val uploadedFilename = AtomicReference<String>()
        val authHeaders = CopyOnWriteArrayList<String>()
        val toolCallArgs = AtomicReference<JSONObject>()
        val pollCount = AtomicInteger(0)

        val server = startServer { exchange ->
            authHeaders += exchange.requestHeaders.getFirst("Authorization").orEmpty()
            val path = exchange.requestURI.path
            when {
                path == "/media/upload" -> {
                    uploadedFilename.set(exchange.requestHeaders.getFirst("X-Filename"))
                    val uploaded = exchange.requestBody.readBytes()
                    assertArrayEquals(samplePngBytes, uploaded)
                    exchange.respondJson(
                        200,
                        JSONObject()
                            .put("path", "D:\\AI\\gflow-cli\\output\\_eta_uploads\\u1.png")
                            .put("rel_path", "_eta_uploads/u1.png")
                            .put("bytes", uploaded.size)
                            .put("mime_type", "image/png"),
                    )
                }
                path == "/media/files/images/2026-11-26/img1.png" -> {
                    exchange.respondBytes(200, "image/png", samplePngBytes)
                }
                path == "/mcp" && exchange.requestMethod == "DELETE" -> {
                    exchange.respondText(200, "text/plain", "")
                }
                path == "/mcp" -> {
                    val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    val method = body.getString("method")
                    val id = body.optLong("id", 0L)
                    when (method) {
                        "initialize" -> exchange.respondSse(
                            JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                "result",
                                JSONObject()
                                    .put("protocolVersion", "2025-11-25")
                                    .put("capabilities", JSONObject())
                                    .put("serverInfo", JSONObject().put("name", "gflow").put("version", "1")),
                            ),
                            sessionId = "sess-1",
                        )
                        "notifications/initialized" -> exchange.respondText(202, "text/plain", "")
                        "tools/call" -> {
                            val params = body.getJSONObject("params")
                            assertEquals("gflow_generate_image", params.getString("name"))
                            val args = params.getJSONObject("arguments")
                            toolCallArgs.set(args)
                            assertFalse(args.getBoolean("wait"))
                            val pending = JSONObject().put("status", "pending").put("task_id", "task-img-1")
                            exchange.respondSse(mcpToolSuccessEnvelope(id, pending))
                        }
                        "tasks/get" -> {
                            assertEquals("task-img-1", body.getJSONObject("params").getString("taskId"))
                            if (pollCount.getAndIncrement() == 0) {
                                exchange.respondSse(
                                    JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                        "result",
                                        JSONObject().put("taskId", "task-img-1").put("status", "working"),
                                    ),
                                )
                            } else {
                                val done = JSONObject()
                                    .put("status", "completed")
                                    .put("task_id", "task-img-1")
                                    .put("flow_media_id", "flow-med-1")
                                    .put("flow_project_id", "flow-proj-1")
                                    .put("files", JSONArray().put("D:\\AI\\gflow-cli\\output\\images\\2026-11-26\\img1.png"))
                                    .put("media_paths", JSONArray().put("images/2026-11-26/img1.png"))
                                exchange.respondSse(
                                    JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                        "result",
                                        JSONObject()
                                            .put("taskId", "task-img-1")
                                            .put("status", "completed")
                                            .put("result", mcpCallToolResult(done, isError = false)),
                                    ),
                                )
                            }
                        }
                        else -> exchange.respondText(404, "text/plain", "unknown")
                    }
                }
                else -> exchange.respondText(404, "text/plain", "not found")
            }
        }

        try {
            val conn = GflowMcpConnection(
                endpointUrl = server.mcpUrl(),
                bearerToken = "tok-123",
                profile = "default",
            )
            val outputs = GflowMcpMediaClient.generateImage(
                connection = conn,
                prompt = "cyberpunk cat",
                model = "nano2",
                aspectRatio = ImageGenAspectRatio.RATIO_16_9,
                count = 1,
                referenceImages = listOf(ImageGenInputImage(samplePngBytes, "image/png", 100, 100)),
                pollIntervalMs = 5L,
            )
            assertEquals(1, outputs.size)
            assertArrayEquals(samplePngBytes, outputs[0].bytes)
            assertEquals("image/png", outputs[0].mimeType)
            assertEquals("flow-med-1", outputs[0].remoteMediaId)
            assertEquals("flow-proj-1", outputs[0].remoteProjectId)
            assertEquals("D:\\AI\\gflow-cli\\output\\images\\2026-11-26\\img1.png", outputs[0].remotePath)
            assertTrue(uploadedFilename.get().endsWith(".png"))
            assertEquals(
                "D:\\AI\\gflow-cli\\output\\_eta_uploads\\u1.png",
                toolCallArgs.get().getJSONArray("reference_images").getString(0),
            )
            assertTrue(authHeaders.all { it == "Bearer tok-123" })
            assertEquals(2, pollCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cancelInFlightSep2663TaskSendsTasksCancelImmediately() {
        val pollingStarted = CountDownLatch(1)
        val cancelReceived = CountDownLatch(1)
        val cancelledTaskId = AtomicReference<String>()

        val server = startServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respondText(200, "text/plain", "")
                return@startServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            val method = body.getString("method")
            val id = body.optLong("id", 0L)
            when (method) {
                "initialize" -> exchange.respondSse(
                    JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                        "result",
                        JSONObject()
                            .put("protocolVersion", "2025-11-25")
                            .put("capabilities", JSONObject())
                            .put("serverInfo", JSONObject().put("name", "gflow").put("version", "1")),
                    ),
                    sessionId = "sess-cancel",
                )
                "notifications/initialized" -> exchange.respondText(202, "text/plain", "")
                "tools/call" -> {
                    val pending = JSONObject().put("status", "pending").put("task_id", "task-vid-cancel")
                    exchange.respondSse(mcpToolSuccessEnvelope(id, pending))
                }
                "tasks/get" -> {
                    pollingStarted.countDown()
                    exchange.respondSse(
                        JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                            "result",
                            JSONObject()
                                .put("taskId", "task-vid-cancel")
                                .put("status", "working"),
                        ),
                    )
                }
                "tasks/cancel" -> {
                    cancelledTaskId.set(body.getJSONObject("params").getString("taskId"))
                    cancelReceived.countDown()
                    exchange.respondSse(
                        JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject()),
                    )
                }
                else -> exchange.respondText(404, "text/plain", "")
            }
        }

        val controller = AgentRunController()
        val tempDir = Files.createTempDirectory("gflow-cancel-test").toFile()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Throwable?> {
                runCatching {
                    GflowMcpMediaClient.generateVideo(
                        connection = GflowMcpConnection(endpointUrl = server.mcpUrl()),
                        params = GflowVideoGenerateParams(prompt = "long video"),
                        tempFileFactory = { File(tempDir, "tmp.mp4") },
                        runController = controller,
                        pollIntervalMs = 2_000L,
                    )
                }.exceptionOrNull()
            }
            assertTrue("poll should start", pollingStarted.await(3, TimeUnit.SECONDS))
            controller.cancel()
            val error = future.get(5, TimeUnit.SECONDS)
            assertTrue("Expected AgentRunCancelledException, got $error", error is AgentRunCancelledException)
            assertTrue("tasks/cancel should be invoked", cancelReceived.await(3, TimeUnit.SECONDS))
            assertEquals("task-vid-cancel", cancelledTaskId.get())
        } finally {
            executor.shutdownNow()
            tempDir.deleteRecursively()
            server.stop(0)
        }
    }

    @Test
    fun zeroRetryOnToolTimeoutAndRfc9457ErrorExtraction() {
        val toolCallAttempts = AtomicInteger(0)
        val server = startServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respondText(200, "text/plain", "")
                return@startServer
            }
            val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            val method = body.getString("method")
            val id = body.optLong("id", 0L)
            when (method) {
                "initialize" -> exchange.respondSse(
                    JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                        "result",
                        JSONObject().put("protocolVersion", "2025-11-25").put("capabilities", JSONObject()),
                    ),
                    sessionId = "sess-err",
                )
                "notifications/initialized" -> exchange.respondText(202, "text/plain", "")
                "tools/call" -> {
                    val attempt = toolCallAttempts.incrementAndGet()
                    val toolName = body.getJSONObject("params").getString("name")
                    if (toolName == "gflow_upscale_video") {
                        // 模拟超时：休眠超过短读超时客户端，验证绝不重试。
                        Thread.sleep(600)
                        exchange.respondText(200, "application/json", "{}")
                    } else if (attempt == 1) {
                        // RFC 9457 CreditCapExceededError
                        val errPayload = JSONObject()
                            .put("status", "failed")
                            .put(
                                "error",
                                JSONObject()
                                    .put("type", "https://gflow.dev/errors/credit-cap-exceeded")
                                    .put("title", "Credit Cap Exceeded")
                                    .put("status", 422)
                                    .put("detail", "Quoted 120 credits exceeds cap 50")
                                    .put("charged", "no")
                                    .put("remediation_hint", "Raise max_credits in settings or choose shorter duration"),
                            )
                        exchange.respondSse(
                            JSONObject().put("jsonrpc", "2.0").put("id", id)
                                .put("result", mcpCallToolResult(errPayload, isError = true)),
                        )
                    } else {
                        exchange.respondText(500, "text/plain", "boom")
                    }
                }
            }
        }

        val tempDir = Files.createTempDirectory("gflow-err-test").toFile()
        try {
            val conn = GflowMcpConnection(endpointUrl = server.mcpUrl(), maxCredits = 50)
            // 1. RFC 9457 错误提取（charged + remediationHint），且只调用一次。
            val capErr = runCatching {
                GflowMcpMediaClient.generateVideo(
                    connection = conn,
                    params = GflowVideoGenerateParams(prompt = "expensive clip"),
                    tempFileFactory = { File(tempDir, "cap.mp4") },
                    pollIntervalMs = 5L,
                )
            }.exceptionOrNull() as? GflowMcpException
            assertNotNull(capErr)
            assertEquals("no", capErr!!.charged)
            assertEquals("Raise max_credits in settings or choose shorter duration", capErr.remediationHint)
            assertTrue(capErr.message.contains("120"))
            assertEquals(1, toolCallAttempts.get())

            // 2. 同步超分超时，严格 0 重试且返回 charged="maybe"（4K）或 "no"（1080p）。
            val shortTimeoutClient = OkHttpClient.Builder()
                .readTimeout(200, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build()
            val timeoutErr = runCatching {
                GflowMcpMediaClient.upscaleVideo(
                    connection = conn,
                    mediaId = "11111111-1111-1111-1111-111111111111",
                    scale = "4k",
                    tempFileFactory = { File(tempDir, "up.mp4") },
                    mcpHttpClient = shortTimeoutClient,
                )
            }.exceptionOrNull() as? GflowMcpException
            assertNotNull(timeoutErr)
            assertEquals("GFLOW_TIMEOUT", timeoutErr!!.code)
            assertEquals("maybe", timeoutErr.charged)
            assertEquals(2, toolCallAttempts.get()) // 共 1 次 generate + 1 次 upscale，严格无重试
        } finally {
            tempDir.deleteRecursively()
            server.stop(0)
        }
    }

    @Test
    fun chainVideoAssembleUpscaleAndProbeAuthCredits() {
        val assembleOutFile = AtomicReference<String>()
        val server = startServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respondText(200, "text/plain", "")
                return@startServer
            }
            val path = exchange.requestURI.path
            when {
                path.startsWith("/media/files/") -> {
                    if (path.endsWith(".png")) {
                        exchange.respondBytes(200, "image/png", samplePngBytes)
                    } else {
                        exchange.respondBytes(200, "video/mp4", sampleMp4Bytes)
                    }
                }
                path == "/mcp" -> {
                    val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    val method = body.getString("method")
                    val id = body.optLong("id", 0L)
                    when (method) {
                        "initialize" -> exchange.respondSse(
                            JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                "result",
                                JSONObject().put("protocolVersion", "2025-11-25").put("capabilities", JSONObject()),
                            ),
                            sessionId = "sess-ops",
                        )
                        "notifications/initialized" -> exchange.respondText(202, "text/plain", "")
                        "tools/call" -> {
                            val params = body.getJSONObject("params")
                            val name = params.getString("name")
                            val args = params.getJSONObject("arguments")
                            when (name) {
                                "gflow_auth_status" -> exchange.respondSse(
                                    mcpToolSuccessEnvelope(
                                        id,
                                        JSONObject()
                                            .put("status", "authenticated")
                                            .put("profile", "myprofile")
                                            .put("user_email", "u@example.com"),
                                    ),
                                )
                                "gflow_get_credits" -> exchange.respondSse(
                                    mcpToolSuccessEnvelope(
                                        id,
                                        JSONObject()
                                            .put("status", "ok")
                                            .put("profile", "myprofile")
                                            .put("credits", 780),
                                    ),
                                )
                                "gflow_upscale_image" -> exchange.respondSse(
                                    mcpToolSuccessEnvelope(
                                        id,
                                        JSONObject()
                                            .put("status", "ok")
                                            .put("media_id", args.getString("media_id"))
                                            .put("project_id", "proj-1")
                                            .put("path", "D:\\AI\\gflow-cli\\output\\images\\up.png")
                                            .put("media_paths", JSONArray().put("images/up.png")),
                                    ),
                                )
                                "gflow_video_assemble" -> {
                                    assembleOutFile.set(args.getString("out_file"))
                                    exchange.respondSse(
                                        mcpToolSuccessEnvelope(
                                            id,
                                            JSONObject()
                                                .put("status", "succeeded")
                                                .put("output_file", "D:\\AI\\gflow-cli\\output\\${args.getString("out_file")}")
                                                .put("media_paths", JSONArray().put(args.getString("out_file"))),
                                        ),
                                    )
                                }
                                "gflow_chain_video" -> exchange.respondSse(
                                    mcpToolSuccessEnvelope(
                                        id,
                                        JSONObject().put("status", "pending").put("task_id", "task-chain-1"),
                                    ),
                                )
                                else -> exchange.respondText(404, "text/plain", "unknown $name")
                            }
                        }
                        "tasks/get" -> {
                            val chainDone = JSONObject()
                                .put("status", "completed")
                                .put("task_id", "task-chain-1")
                                .put("flow_project_id", "proj-chain")
                                .put("flow_media_id", "clip-2-id")
                                .put("assembled_file", "D:\\AI\\gflow-cli\\output\\videos\\chain_full.mp4")
                                .put("assembled_media_path", "videos/chain_full.mp4")
                                .put("media_paths", JSONArray().put("videos/chain_full.mp4").put("videos/c1.mp4"))
                                .put("completed_links", 2)
                                .put("total_links", 2)
                                .put("credits_spent", 40)
                            exchange.respondSse(
                                JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                    "result",
                                    JSONObject()
                                        .put("taskId", "task-chain-1")
                                        .put("status", "completed")
                                        .put("result", mcpCallToolResult(chainDone, isError = false)),
                                ),
                            )
                        }
                    }
                }
            }
        }

        val tempDir = Files.createTempDirectory("gflow-ops-test").toFile()
        try {
            val conn = GflowMcpConnection(endpointUrl = server.mcpUrl(), bearerToken = "t")

            val probe = GflowMcpMediaClient.probeAuthAndCredits(conn)
            assertTrue(probe.ok)
            assertTrue(probe.authenticated)
            assertEquals("myprofile", probe.profile)
            assertEquals("u@example.com", probe.userEmail)
            assertEquals(780, probe.credits)

            val upscaledImg = GflowMcpMediaClient.upscaleImage(conn, mediaId = "med-img-1", scale = "2k")
            assertArrayEquals(samplePngBytes, upscaledImg.bytes)
            assertEquals("proj-1", upscaledImg.remoteProjectId)

            val assembled = GflowMcpMediaClient.assembleVideo(
                connection = conn,
                clips = listOf("clip-1", "clip-2"),
                outFile = "../unsafe/evil.mp4",
                tempFileFactory = { File(tempDir, "asm.mp4") },
            )
            assertEquals(1, assembled.videos.size)
            assertArrayEquals(sampleMp4Bytes, assembled.videos[0].tempFile.readBytes())
            assertFalse(assembleOutFile.get().contains(".."))
            assertTrue(assembleOutFile.get().endsWith(".mp4"))

            val chained = GflowMcpMediaClient.chainVideo(
                connection = conn,
                params = GflowVideoChainParams(prompts = listOf("shot 1", "shot 2"), assemble = true),
                tempFileFactory = { File(tempDir, "chain.mp4") },
                pollIntervalMs = 5L,
            )
            assertEquals(1, chained.videos.size)
            assertEquals(2, chained.completedLinks)
            assertEquals(2, chained.totalLinks)
            assertEquals(40, chained.creditsSpent)
            assertEquals("clip-2-id", chained.videos[0].remoteMediaId)
            assertArrayEquals(sampleMp4Bytes, chained.videos[0].tempFile.readBytes())
        } finally {
            tempDir.deleteRecursively()
            server.stop(0)
        }
    }

    @Test
    fun mediaUrlDerivationAndPathTraversalGuard() {
        assertEquals("http://192.168.1.83:8000", GflowMcpMediaClient.deriveMediaBaseUrl("http://192.168.1.83:8000/mcp"))
        assertEquals("http://192.168.1.83:8000", GflowMcpMediaClient.deriveMediaBaseUrl("http://192.168.1.83:8000/sse/"))
        val valid = GflowMcpMediaClient.buildMediaFileUrl("http://192.168.1.83:8000/mcp", "videos/2026-11-26/clip.mp4")
        assertEquals("http://192.168.1.83:8000/media/files/videos/2026-11-26/clip.mp4", valid.toString())

        for (bad in listOf("../secret.txt", "/etc/passwd", "C:\\Windows\\win.ini", "videos/../../etc/hosts", "")) {
            val err = runCatching {
                GflowMcpMediaClient.buildMediaFileUrl("http://192.168.1.83:8000/mcp", bad)
            }.exceptionOrNull()
            assertTrue("Expected traversal rejection for '$bad'", err is GflowMcpException)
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

    private fun HttpServer.mcpUrl(): String = "http://127.0.0.1:${address.port}/mcp"

    private fun mcpCallToolResult(payload: JSONObject, isError: Boolean): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())))
        .put("structuredContent", payload)
        .put("isError", isError)

    private fun mcpToolSuccessEnvelope(id: Long, payload: JSONObject): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("result", mcpCallToolResult(payload, isError = false))

    private fun HttpExchange.respondSse(json: JSONObject, sessionId: String? = null) {
        responseHeaders.set("Content-Type", "text/event-stream")
        sessionId?.let { responseHeaders.set("Mcp-Session-Id", it) }
        val data = "event: message\ndata: ${json}\n\n".toByteArray(Charsets.UTF_8)
        sendResponseHeaders(200, data.size.toLong())
        responseBody.use { it.write(data) }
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
