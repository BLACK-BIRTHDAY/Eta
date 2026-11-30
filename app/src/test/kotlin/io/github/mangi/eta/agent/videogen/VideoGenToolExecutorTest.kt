package io.github.mangi.eta.agent.videogen

import android.content.Context
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.VideoGenAspectRatio
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenResolution
import io.github.mangi.eta.data.model.VideoGenRuntimeConfig
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoGenToolExecutorTest {

    private lateinit var context: Context

    private val sampleMp4 = byteArrayOf(
        0x00, 0x00, 0x00, 0x18,
        'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte(),
        0x00, 0x00, 0x00, 0x00,
    )

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        GeneratedVideoStore.clearAll(context)
    }

    @After
    fun tearDown() {
        GeneratedVideoStore.clearAll(context)
    }

    @Test
    fun generateThenUpscaleExtendAssembleReuseRemoteIdsWithoutReupload() {
        val uploadCount = AtomicInteger(0)
        val invokedTools = CopyOnWriteArrayList<Pair<String, JSONObject>>()

        val server = startServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respondText(200, "text/plain", "")
                return@startServer
            }
            val path = exchange.requestURI.path
            when {
                path == "/media/upload" -> {
                    uploadCount.incrementAndGet()
                    exchange.respondJson(
                        200,
                        JSONObject()
                            .put("path", "D:\\AI\\gflow-cli\\output\\_eta_uploads\\up.mp4")
                            .put("rel_path", "_eta_uploads/up.mp4")
                            .put("bytes", 16)
                            .put("mime_type", "video/mp4"),
                    )
                }
                path.startsWith("/media/files/") -> {
                    exchange.respondBytes(200, "video/mp4", sampleMp4)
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
                            sessionId = "sess-exec",
                        )
                        "notifications/initialized" -> exchange.respondText(202, "text/plain", "")
                        "tools/call" -> {
                            val params = body.getJSONObject("params")
                            val name = params.getString("name")
                            val args = params.getJSONObject("arguments")
                            invokedTools += name to args
                            when (name) {
                                "gflow_generate_video", "gflow_extend_video", "gflow_edit_video", "gflow_chain_video" -> {
                                    exchange.respondSse(
                                        mcpToolEnvelope(id, JSONObject().put("status", "pending").put("task_id", "t-$name")),
                                    )
                                }
                                "gflow_upscale_video" -> {
                                    exchange.respondSse(
                                        mcpToolEnvelope(
                                            id,
                                            JSONObject()
                                                .put("status", "ok")
                                                .put("media_id", args.getString("media_id"))
                                                .put("project_id", args.optString("project", "proj-1"))
                                                .put("path", "D:\\AI\\gflow-cli\\output\\videos\\up_1080p.mp4")
                                                .put("media_paths", JSONArray().put("videos/up_1080p.mp4")),
                                        ),
                                    )
                                }
                                "gflow_video_assemble" -> {
                                    exchange.respondSse(
                                        mcpToolEnvelope(
                                            id,
                                            JSONObject()
                                                .put("status", "succeeded")
                                                .put("output_file", "D:\\AI\\gflow-cli\\output\\${args.getString("out_file")}")
                                                .put("media_paths", JSONArray().put(args.getString("out_file"))),
                                        ),
                                    )
                                }
                                else -> exchange.respondText(404, "text/plain", "unknown $name")
                            }
                        }
                        "tasks/get" -> {
                            val tid = body.getJSONObject("params").getString("taskId")
                            val payload = if (tid == "t-gflow_chain_video") {
                                JSONObject()
                                    .put("status", "completed")
                                    .put("flow_media_id", "media-chain-2")
                                    .put("flow_project_id", "proj-1")
                                    .put("assembled_file", "D:\\AI\\gflow-cli\\output\\videos\\chained.mp4")
                                    .put("assembled_media_path", "videos/chained.mp4")
                                    .put("completed_links", 2)
                                    .put("total_links", 2)
                                    .put("credits_spent", 35)
                            } else {
                                JSONObject()
                                    .put("status", "completed")
                                    .put("flow_media_id", "media-$tid")
                                    .put("flow_project_id", "proj-1")
                                    .put("files", JSONArray().put("D:\\AI\\gflow-cli\\output\\videos\\$tid.mp4"))
                                    .put("media_paths", JSONArray().put("videos/$tid.mp4"))
                                    .put("credits_spent", 20)
                            }
                            exchange.respondSse(
                                JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                    "result",
                                    JSONObject()
                                        .put("taskId", tid)
                                        .put("status", "completed")
                                        .put("result", mcpCallToolResult(payload, isError = false)),
                                ),
                            )
                        }
                    }
                }
            }
        }

        try {
            val runtimeConfig = VideoGenRuntimeConfig(
                enabled = true,
                backend = VideoGenBackend.GFLOW_MCP,
                model = "omni-1.2",
                endpointUrl = "http://127.0.0.1:${server.address.port}/mcp",
                bearerToken = "tok",
                maxCredits = 1000,
                defaultAspectRatio = VideoGenAspectRatio.LANDSCAPE_16_9,
                defaultDurationSec = 5,
                defaultResolution = VideoGenResolution.P720,
            )
            val executor = VideoGenToolExecutor(
                context = context,
                conversationId = null,
                sessionKey = "session-1",
                currentTurnUserImages = { emptyList() },
                runController = AgentRunController(),
                configProvider = { runtimeConfig },
                pollIntervalMs = 5L,
            )

            // 1. generate (t2v)
            val genRes = executor.execute(
                AgentModelClient.ToolCall(
                    id = "1",
                    name = VideoGenToolCatalog.TOOL_NAME,
                    argumentsJson = """{"prompt":"a drone flying over misty forest"}""",
                ),
            )
            val genJson = JSONObject(genRes.content)
            assertTrue(genJson.getBoolean("ok"))
            assertEquals("generate", genJson.getString("action"))
            val firstVidId = genJson.getJSONArray("videos").getJSONObject(0).getString("id")
            val genPayload = GeneratedVideoActivityPayload.decode(genRes.command)
            assertNotNull(genPayload)
            assertEquals("completed", genPayload!!.status)
            assertEquals(1, genPayload.videos.size)

            // 2. upscale latest_generated_video -> 复用 remoteMediaId，0 上传
            val upRes = executor.execute(
                AgentModelClient.ToolCall(
                    id = "2",
                    name = VideoGenToolCatalog.TOOL_NAME,
                    argumentsJson = """{"action":"upscale","source_video":"latest_generated_video","scale":"1080p"}""",
                ),
            )
            assertTrue(JSONObject(upRes.content).getBoolean("ok"))
            val upscaleCall = invokedTools.last { it.first == "gflow_upscale_video" }
            assertEquals("media-t-gflow_generate_video", upscaleCall.second.getString("media_id"))
            assertEquals("proj-1", upscaleCall.second.getString("project"))

            // 3. extend by vid_... -> 复用 remoteMediaId，0 上传
            val extRes = executor.execute(
                AgentModelClient.ToolCall(
                    id = "3",
                    name = VideoGenToolCatalog.TOOL_NAME,
                    argumentsJson = """{"action":"extend","source_video":"$firstVidId","prompt":"camera rises into clouds","duration":5}""",
                ),
            )
            val extJson = JSONObject(extRes.content)
            assertTrue(extJson.getBoolean("ok"))
            val secondVidId = extJson.getJSONArray("videos").getJSONObject(0).getString("id")
            val extCall = invokedTools.last { it.first == "gflow_extend_video" }
            assertEquals("media-t-gflow_generate_video", extCall.second.getString("source"))

            // 4. assemble 2 managed videos -> 优先复用 remotePath，0 上传
            val asmRes = executor.execute(
                AgentModelClient.ToolCall(
                    id = "4",
                    name = VideoGenToolCatalog.TOOL_NAME,
                    argumentsJson = """{"action":"assemble","clips":["$firstVidId","$secondVidId"]}""",
                ),
            )
            assertTrue(JSONObject(asmRes.content).getBoolean("ok"))
            val asmCall = invokedTools.last { it.first == "gflow_video_assemble" }
            assertEquals(2, asmCall.second.getJSONArray("clips").length())

            // 5. chain 2 prompts
            val chainRes = executor.execute(
                AgentModelClient.ToolCall(
                    id = "5",
                    name = VideoGenToolCatalog.TOOL_NAME,
                    argumentsJson = """{"action":"chain","prompts":["dawn breaks","birds fly"],"assemble":true}""",
                ),
            )
            val chainJson = JSONObject(chainRes.content)
            assertTrue(chainJson.getBoolean("ok"))
            assertEquals(2, chainJson.getInt("completed_links"))
            assertEquals(35, chainJson.getInt("credits_spent"))

            assertEquals("Managed remote assets should never trigger redundant uploads", 0, uploadCount.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun rejectsForbiddenPrivatePathsDataUrlsAndDisabledConfig() {
        val disabledExecutor = VideoGenToolExecutor(
            context = context,
            conversationId = null,
            sessionKey = "s-sec",
            currentTurnUserImages = { emptyList() },
            runController = AgentRunController(),
            configProvider = { VideoGenRuntimeConfig(enabled = false) },
        )
        val disabledRes = JSONObject(
            disabledExecutor.execute(
                AgentModelClient.ToolCall("1", VideoGenToolCatalog.TOOL_NAME, """{"prompt":"hi"}"""),
            ).content,
        )
        assertFalse(disabledRes.getBoolean("ok"))
        assertEquals("VIDEO_GEN_DISABLED", disabledRes.getString("code"))

        val enabledExecutor = VideoGenToolExecutor(
            context = context,
            conversationId = null,
            sessionKey = "s-sec",
            currentTurnUserImages = { emptyList() },
            runController = AgentRunController(),
            configProvider = {
                VideoGenRuntimeConfig(
                    enabled = true,
                    endpointUrl = "http://127.0.0.1:8000/mcp",
                )
            },
        )
        // data URL 被拒绝
        val dataUrlRes = JSONObject(
            enabledExecutor.execute(
                AgentModelClient.ToolCall(
                    "2",
                    VideoGenToolCatalog.TOOL_NAME,
                    """{"action":"extend","source_video":"data:video/mp4;base64,AAAA","prompt":"more"}""",
                ),
            ).content,
        )
        assertFalse(dataUrlRes.getBoolean("ok"))
        assertEquals("UNSUPPORTED_VIDEO_REFERENCE_FORMAT", dataUrlRes.getString("code"))

        // 应用私有目录文件被拒绝
        val privateFile = File(context.filesDir, "private_leak.mp4").apply { writeBytes(sampleMp4) }
        try {
            val privateRes = JSONObject(
                enabledExecutor.execute(
                    AgentModelClient.ToolCall(
                        "3",
                        VideoGenToolCatalog.TOOL_NAME,
                        JSONObject()
                            .put("action", "extend")
                            .put("source_video", privateFile.absolutePath)
                            .put("prompt", "more")
                            .toString(),
                    ),
                ).content,
            )
            assertFalse(privateRes.getBoolean("ok"))
            assertEquals("VIDEO_PATH_FORBIDDEN", privateRes.getString("code"))
        } finally {
            privateFile.delete()
        }
    }

    @Test
    fun midChainFailurePreservesPartialClipsInPayloadAndFailureJson() {
        val server = startServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respondText(200, "text/plain", "")
                return@startServer
            }
            val path = exchange.requestURI.path
            when {
                path == "/media/files/videos/link1.mp4" -> exchange.respondBytes(200, "video/mp4", sampleMp4)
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
                            sessionId = "sess-partial",
                        )
                        "notifications/initialized" -> exchange.respondText(202, "text/plain", "")
                        "tools/call" -> exchange.respondSse(
                            mcpToolEnvelope(id, JSONObject().put("status", "pending").put("task_id", "t-partial")),
                        )
                        "tasks/get" -> {
                            val partialFail = JSONObject()
                                .put("status", "failed")
                                .put("task_id", "t-partial")
                                .put("flow_project_id", "proj-partial")
                                .put("completed_links", 1)
                                .put("total_links", 3)
                                .put("credits_spent", 20)
                                .put("media_paths", JSONArray().put("videos/link1.mp4"))
                                .put(
                                    "clips",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("index", 0)
                                            .put("prompt", "shot 1")
                                            .put("flow_media_id", "clip-partial-1")
                                            .put("file", "D:\\AI\\gflow-cli\\output\\videos\\link1.mp4")
                                            .put("media_path", "videos/link1.mp4"),
                                    ),
                                )
                                .put(
                                    "error",
                                    JSONObject()
                                        .put("type", "https://gflow.dev/errors/generation-failed")
                                        .put("detail", "Link 2 timed out")
                                        .put("charged", "yes")
                                        .put("remediation_hint", "Reuse completed clip 1 to continue"),
                                )
                            exchange.respondSse(
                                JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                    "result",
                                    JSONObject()
                                        .put("taskId", "t-partial")
                                        .put("status", "completed")
                                        .put("result", mcpCallToolResult(partialFail, isError = true)),
                                ),
                            )
                        }
                    }
                }
            }
        }

        try {
            val executor = VideoGenToolExecutor(
                context = context,
                conversationId = null,
                sessionKey = "session-partial",
                currentTurnUserImages = { emptyList() },
                runController = AgentRunController(),
                configProvider = {
                    VideoGenRuntimeConfig(
                        enabled = true,
                        backend = VideoGenBackend.GFLOW_MCP,
                        model = "omni-1.2",
                        endpointUrl = "http://127.0.0.1:${server.address.port}/mcp",
                    )
                },
                pollIntervalMs = 5L,
            )
            val res = executor.execute(
                AgentModelClient.ToolCall(
                    id = "p1",
                    name = VideoGenToolCatalog.TOOL_NAME,
                    argumentsJson = """{"action":"chain","prompts":["shot 1","shot 2","shot 3"]}""",
                ),
            )
            val resJson = JSONObject(res.content)
            assertFalse(resJson.getBoolean("ok"))
            assertEquals("yes", resJson.getString("charged"))
            assertEquals(1, resJson.getInt("completed_links"))
            assertEquals(3, resJson.getInt("total_links"))
            assertEquals(20, resJson.getInt("credits_spent"))
            val failureVideos = resJson.getJSONArray("videos")
            assertEquals(1, failureVideos.length())
            val savedId = failureVideos.getJSONObject(0).getString("id")

            val payload = GeneratedVideoActivityPayload.decode(res.command)
            assertNotNull(payload)
            assertEquals("failed", payload!!.status)
            assertEquals("shot 1 → shot 2 → shot 3", payload.prompt)
            assertEquals(1, payload.videos.size)
            assertEquals(savedId, payload.videos[0].id)
            assertEquals("clip-partial-1", payload.videos[0].remoteMediaId)
            assertTrue(File(payload.videos[0].filePath).isFile)

            val persisted = GeneratedVideoStore.findById(context, savedId)
            assertNotNull(persisted)
            assertEquals("clip-partial-1", persisted!!.remoteMediaId)
            assertEquals("proj-partial", persisted.remoteProjectId)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun veoR2vDefaultsDurationToEightSecondsWhenOmitted() {
        val capturedArgs = CopyOnWriteArrayList<JSONObject>()
        val pngBytes = java.io.ByteArrayOutputStream().use { out ->
            val img = java.awt.image.BufferedImage(4, 4, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            javax.imageio.ImageIO.write(img, "png", out)
            out.toByteArray()
        }
        val server = startServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respondText(200, "text/plain", "")
                return@startServer
            }
            val path = exchange.requestURI.path
            when {
                path == "/media/upload" -> exchange.respondJson(
                    200,
                    JSONObject()
                        .put("path", "D:\\AI\\gflow-cli\\output\\_eta_uploads\\ref1.png")
                        .put("rel_path", "_eta_uploads/ref1.png")
                        .put("bytes", pngBytes.size)
                        .put("mime_type", "image/png"),
                )
                path.startsWith("/media/files/") -> exchange.respondBytes(200, "video/mp4", sampleMp4)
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
                            sessionId = "sess-veo",
                        )
                        "notifications/initialized" -> exchange.respondText(202, "text/plain", "")
                        "tools/call" -> {
                            capturedArgs += body.getJSONObject("params").getJSONObject("arguments")
                            exchange.respondSse(
                                mcpToolEnvelope(id, JSONObject().put("status", "pending").put("task_id", "t-veo")),
                            )
                        }
                        "tasks/get" -> {
                            val done = JSONObject()
                                .put("status", "completed")
                                .put("flow_media_id", "veo-1")
                                .put("flow_project_id", "proj-1")
                                .put("media_paths", JSONArray().put("videos/veo.mp4"))
                            exchange.respondSse(
                                JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                    "result",
                                    JSONObject()
                                        .put("taskId", "t-veo")
                                        .put("status", "completed")
                                        .put("result", mcpCallToolResult(done, isError = false)),
                                ),
                            )
                        }
                    }
                }
            }
        }

        val savedRef = io.github.mangi.eta.agent.imagegen.GeneratedImageStore.saveGeneratedImage(
            context = context,
            bytes = pngBytes,
            mimeType = "image/png",
            prompt = "ref",
            model = "nano2",
            backend = "gflow_mcp",
        )
        try {
            val executor = VideoGenToolExecutor(
                context = context,
                conversationId = null,
                sessionKey = "session-veo",
                currentTurnUserImages = { emptyList() },
                runController = AgentRunController(),
                configProvider = {
                    VideoGenRuntimeConfig(
                        enabled = true,
                        backend = VideoGenBackend.GFLOW_MCP,
                        model = "veo-lite",
                        endpointUrl = "http://127.0.0.1:${server.address.port}/mcp",
                        defaultDurationSec = 5,
                    )
                },
                pollIntervalMs = 5L,
            )
            val res = executor.execute(
                AgentModelClient.ToolCall(
                    id = "v1",
                    name = VideoGenToolCatalog.TOOL_NAME,
                    argumentsJson = """{"prompt":"character walks","reference_images":["${savedRef.id}"]}""",
                ),
            )
            assertTrue(res.content, JSONObject(res.content).getBoolean("ok"))
            assertEquals(1, capturedArgs.size)
            assertEquals("r2v", capturedArgs[0].getString("mode"))
            assertEquals(8, capturedArgs[0].getInt("duration"))
            assertFalse(capturedArgs[0].has("resolution"))
        } finally {
            io.github.mangi.eta.agent.imagegen.GeneratedImageStore.deleteRecord(context, savedRef.filePath)
            server.stop(0)
        }
    }

    @Test
    fun geminiBackendSupportsGenerateEditExtendAndRejectsUnsupportedActions() {
        val uploadCount = AtomicInteger(0)
        val server = startServer { exchange ->
            val path = exchange.requestURI.path
            val query = exchange.requestURI.query.orEmpty()
            when {
                exchange.requestMethod == "POST" && path == "/v1beta/models/gemini-omni-1.2-flash:predictLongRunning" -> {
                    exchange.respondJson(200, JSONObject().put("name", "operations/op-gem-1"))
                }
                exchange.requestMethod == "GET" && path == "/v1beta/operations/op-gem-1" -> {
                    val origin = "http://127.0.0.1:${exchange.localAddress.port}"
                    exchange.respondJson(
                        200,
                        JSONObject()
                            .put("name", "operations/op-gem-1")
                            .put("done", true)
                            .put(
                                "response",
                                JSONObject().put(
                                    "generateVideoResponse",
                                    JSONObject().put(
                                        "generatedSamples",
                                        JSONArray().put(
                                            JSONObject().put(
                                                "video",
                                                JSONObject()
                                                    .put("uri", "$origin/v1beta/files/gemvid1:download?alt=media")
                                                    .put("mimeType", "video/mp4"),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                    )
                }
                exchange.requestMethod == "POST" && path == "/upload/v1beta/files" -> {
                    uploadCount.incrementAndGet()
                    if (!query.contains("upload_id=")) {
                        val origin = "http://127.0.0.1:${exchange.localAddress.port}"
                        exchange.responseHeaders.set("X-Goog-Upload-URL", "$origin/upload/v1beta/files?upload_id=u1")
                        exchange.sendResponseHeaders(200, -1L)
                        exchange.close()
                    } else {
                        exchange.respondJson(
                            200,
                            JSONObject().put(
                                "file",
                                JSONObject()
                                    .put("name", "files/uploaded1")
                                    .put("uri", "https://generativelanguage.googleapis.com/v1beta/files/uploaded1")
                                    .put("state", "ACTIVE"),
                            ),
                        )
                    }
                }
                exchange.requestMethod == "POST" && path == "/v1beta/models/gemini-omni-1.2-flash:streamGenerateContent" -> {
                    val reqJson = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    val task = reqJson.getJSONObject("generationConfig").getJSONObject("videoConfig").getString("task")
                    val outFileId = if (task == "edit") "gemedit1" else "gemext1"
                    val chunk = JSONObject().put(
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
                                                .put("fileUri", "https://generativelanguage.googleapis.com/v1beta/files/$outFileId"),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    )
                    val sse = "data: $chunk\n\n".toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, sse.size.toLong())
                    exchange.responseBody.use { it.write(sse) }
                }
                exchange.requestMethod == "GET" && path.startsWith("/v1beta/files/") && path.endsWith(":download") -> {
                    exchange.respondBytes(200, "video/mp4", sampleMp4)
                }
                else -> exchange.respondText(404, "text/plain", "not found: $path")
            }
        }

        try {
            val geminiConfig = VideoGenRuntimeConfig(
                enabled = true,
                backend = VideoGenBackend.GEMINI,
                model = "gemini-omni-1.2-flash",
                endpointUrl = "http://127.0.0.1:${server.address.port}",
                apiKey = "gem-api-key",
                defaultAspectRatio = VideoGenAspectRatio.LANDSCAPE_16_9,
                defaultDurationSec = 5,
                defaultResolution = VideoGenResolution.P1080,
            )
            val executor = VideoGenToolExecutor(
                context = context,
                conversationId = null,
                sessionKey = "session-gemini",
                currentTurnUserImages = { emptyList() },
                runController = AgentRunController(),
                configProvider = { geminiConfig },
                pollIntervalMs = 5L,
            )

            // 1. generate
            val genRes = executor.execute(
                AgentModelClient.ToolCall("g1", VideoGenToolCatalog.TOOL_NAME, """{"prompt":"cyberpunk street in rain","resolution":"1080p"}"""),
            )
            val genJson = JSONObject(genRes.content)
            assertTrue(genRes.content, genJson.getBoolean("ok"))
            assertEquals("gemini", genJson.getString("backend"))
            val firstId = genJson.getJSONArray("videos").getJSONObject(0).getString("id")
            val firstRec = GeneratedVideoStore.findById(context, firstId)
            assertNotNull(firstRec)
            assertEquals("gemini", firstRec!!.backend)
            assertEquals("files/gemvid1", firstRec.remoteMediaId)

            // 2. edit latest_generated_video -> 复用 files/gemvid1，0 上传
            val editRes = executor.execute(
                AgentModelClient.ToolCall("g2", VideoGenToolCatalog.TOOL_NAME, """{"action":"edit","source_video":"latest_generated_video","prompt":"add neon reflections"}"""),
            )
            assertTrue(editRes.content, JSONObject(editRes.content).getBoolean("ok"))
            assertEquals(0, uploadCount.get())

            // 3. extend latest_generated_video -> 复用 files/gemedit1，0 上传
            val extendRes = executor.execute(
                AgentModelClient.ToolCall("g3", VideoGenToolCatalog.TOOL_NAME, """{"action":"extend","source_video":"latest_generated_video","prompt":"camera flies upward","duration":6}"""),
            )
            assertTrue(extendRes.content, JSONObject(extendRes.content).getBoolean("ok"))
            assertEquals(0, uploadCount.get())

            // 4. upscale / assemble / chain 在 Gemini 后端返回 UNSUPPORTED_ACTION
            for (unsupported in listOf("upscale", "assemble", "chain")) {
                val res = JSONObject(
                    executor.execute(
                        AgentModelClient.ToolCall("u-$unsupported", VideoGenToolCatalog.TOOL_NAME, """{"action":"$unsupported"}"""),
                    ).content,
                )
                assertFalse(res.getBoolean("ok"))
                assertEquals("UNSUPPORTED_ACTION", res.getString("code"))
            }

            // 5. 缺少 API Key 时明确报错
            val noKeyExecutor = VideoGenToolExecutor(
                context = context,
                conversationId = null,
                sessionKey = "session-gemini-nokey",
                currentTurnUserImages = { emptyList() },
                runController = AgentRunController(),
                configProvider = { geminiConfig.copy(apiKey = "") },
            )
            val noKeyRes = JSONObject(
                noKeyExecutor.execute(
                    AgentModelClient.ToolCall("nk1", VideoGenToolCatalog.TOOL_NAME, """{"prompt":"hello"}"""),
                ).content,
            )
            assertFalse(noKeyRes.getBoolean("ok"))
            assertEquals("VIDEO_GEN_MISSING_API_KEY", noKeyRes.getString("code"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun gflowGenerateWith1080pAnd4kAutoUpscalesAfter720pAndFallsBackGracefullyOnError() {
        val invokedTools = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        var failUpscale = false
        val upscaledMp4 = sampleMp4 + byteArrayOf(0x01, 0x02, 0x03, 0x04)

        val server = startServer { exchange ->
            if (exchange.requestMethod == "DELETE") {
                exchange.respondText(200, "text/plain", "")
                return@startServer
            }
            val path = exchange.requestURI.path
            when {
                path == "/media/files/videos/gen_720p.mp4" -> exchange.respondBytes(200, "video/mp4", sampleMp4)
                path == "/media/files/videos/up_hi.mp4" -> exchange.respondBytes(200, "video/mp4", upscaledMp4)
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
                            sessionId = "sess-auto-up",
                        )
                        "notifications/initialized" -> exchange.respondText(202, "text/plain", "")
                        "tools/call" -> {
                            val params = body.getJSONObject("params")
                            val name = params.getString("name")
                            val args = params.getJSONObject("arguments")
                            invokedTools += name to args
                            when (name) {
                                "gflow_generate_video" -> exchange.respondSse(
                                    mcpToolEnvelope(id, JSONObject().put("status", "pending").put("task_id", "t-gen")),
                                )
                                "gflow_upscale_video" -> {
                                    if (failUpscale) {
                                        val errPayload = JSONObject()
                                            .put("status", "failed")
                                            .put(
                                                "error",
                                                JSONObject()
                                                    .put("title", "UpscaleUnavailableError")
                                                    .put("message", "1080p not listed in menu")
                                                    .put("charged", "no"),
                                            )
                                        exchange.respondSse(
                                            JSONObject().put("jsonrpc", "2.0").put("id", id)
                                                .put("result", mcpCallToolResult(errPayload, isError = true)),
                                        )
                                    } else {
                                        exchange.respondSse(
                                            mcpToolEnvelope(
                                                id,
                                                JSONObject()
                                                    .put("status", "ok")
                                                    .put("media_id", args.getString("media_id"))
                                                    .put("project_id", args.optString("project", "proj-auto"))
                                                    .put("path", "D:\\AI\\gflow-cli\\output\\videos\\up_hi.mp4")
                                                    .put("media_paths", JSONArray().put("videos/up_hi.mp4")),
                                            ),
                                        )
                                    }
                                }
                                else -> exchange.respondText(404, "text/plain", "unknown tool")
                            }
                        }
                        "tasks/get" -> {
                            val resultPayload = JSONObject()
                                .put("status", "completed")
                                .put("flow_media_id", "flow-mid-auto")
                                .put("flow_project_id", "proj-auto")
                                .put("files", JSONArray().put("D:\\AI\\gflow-cli\\output\\videos\\gen_720p.mp4"))
                                .put("media_paths", JSONArray().put("videos/gen_720p.mp4"))
                            exchange.respondSse(
                                JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                    "result",
                                    JSONObject()
                                        .put("status", "completed")
                                        .put("result", mcpCallToolResult(resultPayload, isError = false)),
                                ),
                            )
                        }
                        else -> exchange.respondText(400, "text/plain", "unsupported")
                    }
                }
                else -> exchange.respondText(404, "text/plain", "not found")
            }
        }

        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/mcp"
            val config = VideoGenRuntimeConfig(
                enabled = true,
                backend = VideoGenBackend.GFLOW_MCP,
                model = "omni-1.2",
                endpointUrl = baseUrl,
                bearerToken = "tok",
                defaultResolution = VideoGenResolution.P1080,
            )
            val executor = VideoGenToolExecutor(
                context = context,
                conversationId = null,
                sessionKey = "session-auto-up",
                currentTurnUserImages = { emptyList() },
                runController = AgentRunController(),
                configProvider = { config },
                pollIntervalMs = 5L,
            )

            // 1. 默认 1080p：发给 gflow_generate_video 必须是 720p，完成后自动调 gflow_upscale_video(scale="1080p")
            val okResult = executor.execute(
                AgentModelClient.ToolCall("au-1", VideoGenToolCatalog.TOOL_NAME, """{"prompt":"cyberpunk city"}"""),
            )
            val okJson = JSONObject(okResult.content)
            assertTrue(okResult.content, okJson.getBoolean("ok"))
            assertFalse(okJson.has("upscale_warning"))
            val okPayload = GeneratedVideoActivityPayload.decode(okResult.command)
            assertNotNull(okPayload)
            assertEquals("1080p", okPayload!!.resolution)
            assertEquals(upscaledMp4.size.toLong(), okPayload.videos.first().bytes)
            assertEquals("720p", invokedTools[0].second.getString("resolution"))
            assertEquals("gflow_upscale_video", invokedTools[1].first)
            assertEquals("1080p", invokedTools[1].second.getString("scale"))

            // 2. 显式 4k 但超分报错：优雅保留 720p 原片并附带 upscale_warning
            invokedTools.clear()
            failUpscale = true
            val fallbackResult = executor.execute(
                AgentModelClient.ToolCall(
                    "au-2",
                    VideoGenToolCatalog.TOOL_NAME,
                    """{"prompt":"mountain sunrise","resolution":"4k"}""",
                ),
            )
            val fbJson = JSONObject(fallbackResult.content)
            assertTrue(fallbackResult.content, fbJson.getBoolean("ok"))
            assertTrue(fbJson.optString("upscale_warning").contains("4k"))
            val fbPayload = GeneratedVideoActivityPayload.decode(fallbackResult.command)
            assertNotNull(fbPayload)
            assertEquals("720p", fbPayload!!.resolution)
            assertEquals(sampleMp4.size.toLong(), fbPayload.videos.first().bytes)
            assertEquals("720p", invokedTools[0].second.getString("resolution"))
            assertEquals("gflow_upscale_video", invokedTools[1].first)
            assertEquals("4k", invokedTools[1].second.getString("scale"))
        } finally {
            server.stop(0)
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

    private fun mcpCallToolResult(payload: JSONObject, isError: Boolean): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())))
        .put("structuredContent", payload)
        .put("isError", isError)

    private fun mcpToolEnvelope(id: Long, payload: JSONObject): JSONObject = JSONObject()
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
