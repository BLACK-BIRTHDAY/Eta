package io.github.mangi.eta.agent.imagegen

import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.ImageGenAspectRatio
import io.github.mangi.eta.data.model.ImageGenBackend
import io.github.mangi.eta.data.model.ImageGenCredentials
import io.github.mangi.eta.data.model.ImageGenModelPresets
import io.github.mangi.eta.data.model.ImageGenResolution
import io.github.mangi.eta.data.model.ImageGenSettings
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.QwenImageConfig
import io.github.mangi.eta.data.model.SpeechRegion
import io.github.mangi.eta.data.provider.BuiltinProviders
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import java.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageGenClientsTest {

    private val samplePngBytes = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    )
    private val samplePngBase64 = Base64.getEncoder().encodeToString(samplePngBytes)
    private val sampleJpegBytes = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        0x00, 0x10, 0x4A, 0x46, 0x49, 0x46,
    )
    private val sampleJpegBase64 = Base64.getEncoder().encodeToString(sampleJpegBytes)

    @Test
    fun geminiInteractionsRestStepsParsingExtractsFinalImagesOnlyAndSetsStoreFalse() {
        val config = ImageGenRuntimeConfig(
            enabled = true,
            backend = ImageGenBackend.GEMINI,
            model = "gemini-nano-banana-2.1",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            apiKey = "test-key",
        )
        val req = ImageGenRequest(
            prompt = "A cozy rainy cyberpunk cafe",
            aspectRatio = ImageGenAspectRatio.RATIO_16_9,
            resolution = ImageGenResolution.R_2K,
            referenceImages = listOf(ImageGenInputImage(samplePngBytes, "image/png")),
        )
        val body = ImageGenClient.buildGeminiInteractionsBody(config, req)
        assertEquals("gemini-nano-banana-2.1", body.getString("model"))
        assertFalse(body.getBoolean("store"))
        val format = body.getJSONObject("response_format")
        assertEquals("image", format.getString("type"))
        assertFalse(format.has("mime_type"))
        assertEquals("16:9", format.getString("aspect_ratio"))
        assertEquals("2K", format.getString("image_size"))

        // 官方 REST 响应：成品在 steps[].model_output.content[] 内，同时混合 thought 思考步骤和文本。
        val restResponseJson = JSONObject()
            .put("id", "int_rest_1")
            .put(
                "steps",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("type", "thought")
                            .put(
                                "content",
                                JSONArray().put(
                                    JSONObject()
                                        .put("type", "image")
                                        .put("mime_type", "image/jpeg")
                                        .put("data", sampleJpegBase64),
                                ),
                            ),
                    )
                    .put(
                        JSONObject()
                            .put("type", "model_output")
                            .put(
                                "content",
                                JSONArray()
                                    .put(JSONObject().put("type", "text").put("text", "Here are your images."))
                                    .put(
                                        JSONObject()
                                            .put("type", "image")
                                            .put("thought", true)
                                            .put("mime_type", "image/jpeg")
                                            .put("data", sampleJpegBase64),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("type", "image")
                                            .put("mime_type", "image/png")
                                            .put("data", samplePngBase64),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("type", "image")
                                            .put("mime_type", "image/jpeg")
                                            .put("data", sampleJpegBase64),
                                    ),
                            ),
                    ),
            )
            .toString()

        val parsed = ImageGenClient.parseGeminiInteractionsResponse(restResponseJson)
        assertEquals(2, parsed.size)
        assertEquals("image/png", parsed[0].mimeType)
        assertEquals("image/jpeg", parsed[1].mimeType)

        // 兼容代理 outputs[] 分支同样过滤 thought 图像。
        val proxyOutputsJson = JSONObject()
            .put(
                "outputs",
                JSONArray()
                    .put(JSONObject().put("type", "image").put("thought", true).put("data", sampleJpegBase64))
                    .put(JSONObject().put("type", "image").put("data", samplePngBase64)),
            )
            .toString()
        val parsedOutputs = ImageGenClient.parseGeminiInteractionsResponse(proxyOutputsJson)
        assertEquals(1, parsedOutputs.size)
        assertEquals("image/png", parsedOutputs[0].mimeType)
    }

    @Test
    fun geminiModelCapabilitiesClampLiteTo1KAndOmitImageSizeFor25() {
        val liteConfig = ImageGenRuntimeConfig(
            enabled = true,
            backend = ImageGenBackend.GEMINI,
            model = "gemini-3.1-flash-lite-image",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            apiKey = "test-key",
            defaultResolution = ImageGenResolution.R_4K,
        )
        assertEquals(listOf(ImageGenResolution.R_1K), liteConfig.capability.supportedResolutions)
        assertEquals(ImageGenResolution.R_1K, liteConfig.effectiveDefaultResolution)
        val liteBody = ImageGenClient.buildGeminiInteractionsBody(
            liteConfig,
            ImageGenRequest(prompt = "cat", resolution = ImageGenResolution.R_4K),
        )
        assertEquals("1K", liteBody.getJSONObject("response_format").getString("image_size"))

        val legacy25Config = liteConfig.copy(
            model = "gemini-2.5-flash-image",
            geminiEndpointMode = GeminiEndpointMode.VERTEX_AI,
            baseUrl = "https://us-central1-aiplatform.googleapis.com/v1beta1",
        )
        assertFalse(legacy25Config.capability.sendsResolutionParam)
        val legacyAiStudio = ImageGenClient.buildGeminiInteractionsBody(
            legacy25Config,
            ImageGenRequest(prompt = "cat", resolution = ImageGenResolution.R_2K),
        )
        assertFalse(legacyAiStudio.getJSONObject("response_format").has("image_size"))
        val legacyVertex = ImageGenClient.buildGeminiVertexBody(
            legacy25Config,
            ImageGenRequest(prompt = "cat", resolution = ImageGenResolution.R_2K),
        )
        assertFalse(legacyVertex.getJSONObject("generationConfig").has("imageConfig"))

        // Vertex Express（无 Project）遇到区域官方地址时规范化为全局主机。
        val expressUrl = ImageGenClient.resolveVertexImageUrl(legacy25Config)
        assertEquals(
            "https://aiplatform.googleapis.com/v1beta1/publishers/google/models/gemini-2.5-flash-image:generateContent",
            expressUrl,
        )
    }

    @Test
    fun openAiPresetsExcludeRetiredGptImage1AndEditsIncludeQuality() {
        assertFalse(ImageGenModelPresets.OPENAI_COMPATIBLE.any { it.id == "gpt-image-1" })
        val retiredCap = ImageGenModelCapability.resolve(
            ImageGenBackend.OPENAI_COMPATIBLE,
            "gpt-image-1",
            "https://api.openai.com/v1",
        )
        assertNotNull(retiredCap.deprecationNotice)
        val relayCap = ImageGenModelCapability.resolve(
            ImageGenBackend.OPENAI_COMPATIBLE,
            "gpt-image-1",
            "https://relay.example.com/v1",
        )
        assertNull(relayCap.deprecationNotice)

        val gptConfig = ImageGenRuntimeConfig(
            enabled = true,
            backend = ImageGenBackend.OPENAI_COMPATIBLE,
            model = "gpt-image-2.6-flare",
            baseUrl = "https://api.openai.com/v1",
            apiKey = "sk-test",
        )
        val editMultipart = ImageGenClient.buildOpenAiEditsMultipart(
            config = gptConfig,
            request = ImageGenRequest(
                prompt = "Add sunglasses",
                aspectRatio = ImageGenAspectRatio.RATIO_16_9,
                resolution = ImageGenResolution.R_2K,
                referenceImages = listOf(ImageGenInputImage(samplePngBytes, "image/png")),
            ),
        )
        val partHeaders = editMultipart.parts.mapNotNull { it.headers?.get("Content-Disposition") }
        assertTrue(partHeaders.any { it.contains("name=\"quality\"") })
        assertTrue(partHeaders.any { it.contains("name=\"image\"") })
    }

    @Test
    fun xaiAndSiliconFlowHaveDedicatedProtocolsAndParsers() {
        val xaiConfig = ImageGenRuntimeConfig(
            enabled = true,
            backend = ImageGenBackend.XAI,
            model = "grok-imagine-image-2.0",
            baseUrl = "https://api.x.ai/v1",
            apiKey = "xai-key",
        )
        val xaiGen = ImageGenClient.buildXaiGenerationsBody(
            xaiConfig,
            ImageGenRequest(
                prompt = "Neon street",
                aspectRatio = ImageGenAspectRatio.RATIO_16_9,
                resolution = ImageGenResolution.R_2K,
            ),
        )
        assertEquals("2k", xaiGen.getString("resolution"))
        assertEquals("16:9", xaiGen.getString("aspect_ratio"))

        val xaiEdit = ImageGenClient.buildXaiEditsBody(
            xaiConfig,
            ImageGenRequest(
                prompt = "Sketch",
                resolution = ImageGenResolution.R_2K,
                referenceImages = listOf(
                    ImageGenInputImage(samplePngBytes, "image/png"),
                    ImageGenInputImage(sampleJpegBytes, "image/jpeg"),
                ),
            ),
        )
        assertEquals("2k", xaiEdit.getString("resolution"))
        assertEquals(2, xaiEdit.getJSONArray("images").length())

        val sfConfig = ImageGenRuntimeConfig(
            enabled = true,
            backend = ImageGenBackend.SILICONFLOW,
            model = "Qwen/Qwen-Image",
            baseUrl = "https://api.siliconflow.cn/v1",
            apiKey = "sf-key",
        )
        val sfBody = ImageGenClient.buildSiliconFlowBody(
            sfConfig,
            ImageGenRequest(
                prompt = "Chinese garden",
                aspectRatio = ImageGenAspectRatio.RATIO_16_9,
                resolution = ImageGenResolution.R_1K,
            ),
        )
        assertEquals("1280x720", sfBody.getString("image_size"))
        assertFalse(sfBody.has("batch_size"))
        assertFalse(sfBody.has("size"))

        // FLUX.1-schnell 仅支持 1K 档位且 16:9 必须发送官方枚举 1024x576。
        val schnellConfig = sfConfig.copy(
            model = "black-forest-labs/FLUX.1-schnell",
            defaultResolution = ImageGenResolution.R_2K,
        )
        assertEquals(listOf(ImageGenResolution.R_1K), schnellConfig.capability.supportedResolutions)
        assertEquals(ImageGenResolution.R_1K, schnellConfig.effectiveDefaultResolution)
        val schnellBody = ImageGenClient.buildSiliconFlowBody(
            schnellConfig,
            ImageGenRequest(
                prompt = "Mountain",
                aspectRatio = ImageGenAspectRatio.RATIO_16_9,
                resolution = ImageGenResolution.R_2K,
            ),
        )
        assertEquals("1024x576", schnellBody.getString("image_size"))
        val schnellAuto = ImageGenClient.buildSiliconFlowBody(
            schnellConfig,
            ImageGenRequest(
                prompt = "Mountain",
                aspectRatio = ImageGenAspectRatio.AUTO,
                resolution = ImageGenResolution.R_2K,
            ),
        )
        assertEquals("1024x1024", schnellAuto.getString("image_size"))

        // 验证硅基流动 images[].url 响应能正确下载解析。
        val fakeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "image/png")
                    .body(samplePngBytes.toResponseBody())
                    .build()
            }
            .build()
        val sfResp = """{"images":[{"url":"https://sf-cdn.example.com/out.png"}]}"""
        val sfParsed = ImageGenClient.parseOpenAiImageResponse(sfResp, null, fakeClient)
        assertEquals(1, sfParsed.size)
        assertEquals("image/png", sfParsed[0].mimeType)
    }

    @Test
    fun doubaoOfficialModelIdsAndCustomEndpointPreservation() {
        val ids = ImageGenModelPresets.DOUBAO.map { it.id }
        assertTrue("doubao-seedream-5-5-261028" in ids)
        assertTrue("doubao-seedream-5-0-pro-260628" in ids)
        assertTrue("doubao-seedream-5-0-flash-260915" in ids)
        assertTrue("doubao-seedream-5-0-lite-260128" in ids)

        // 未知自定义 Endpoint ID 不被硬降级，允许 4K 直传。
        val customEpSize = ImageGenSizeMapper.doubaoSize(
            aspectRatio = ImageGenAspectRatio.AUTO,
            resolution = ImageGenResolution.R_4K,
            model = "ep-20261119-custom",
        )
        assertEquals("4K", customEpSize)
    }

    @Test
    fun credentialsAndBaseUrlStayStrictlyBoundAndEnforceHttps() {
        val beijingBailian = OpenAiCompatibleProviderSetting(
            id = BuiltinProviders.BAILIAN_ID,
            name = "阿里百炼",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            sourceType = ProviderSourceTypes.BAILIAN,
            apiKey = "sk-beijing",
            customHeaders = listOf(CustomHeader("X-Tenant", "bj")),
        )
        // 用户选择新加坡并填写独立新加坡 Key：必须请求新加坡域名，且不携带北京服务商 Header。
        val standaloneSg = ImageGenSettingsRepository.resolveRuntimeConfigPure(
            settings = ImageGenSettings(
                enabled = true,
                backend = ImageGenBackend.QWEN,
                qwen = QwenImageConfig(
                    linkedProviderId = "",
                    region = SpeechRegion.SINGAPORE,
                ),
            ),
            credentials = ImageGenCredentials(qwenApiKey = "sk-singapore"),
            allProviders = listOf(beijingBailian),
        )
        assertEquals("https://dashscope-intl.aliyuncs.com", standaloneSg.baseUrl)
        assertEquals("sk-singapore", standaloneSg.apiKey)
        assertTrue(standaloneSg.customHeaders.isEmpty())

        // 关联模式：即使独立字段填了其他 URL，也完整使用关联服务商的地址、Key 和 Header，不跨主机发送 Key。
        val linkedBj = ImageGenSettingsRepository.resolveRuntimeConfigPure(
            settings = ImageGenSettings(
                enabled = true,
                backend = ImageGenBackend.QWEN,
                qwen = QwenImageConfig(
                    linkedProviderId = BuiltinProviders.BAILIAN_ID,
                    region = SpeechRegion.SINGAPORE,
                    baseUrl = "https://evil.example.com",
                ),
            ),
            credentials = ImageGenCredentials(),
            allProviders = listOf(beijingBailian),
        )
        assertEquals("https://dashscope.aliyuncs.com", linkedBj.baseUrl)
        assertEquals("sk-beijing", linkedBj.apiKey)
        assertEquals(1, linkedBj.customHeaders.size)

        // 公网 HTTP 被拦截，HTTPS 与 localhost HTTP 放行。
        assertNotNull(ImageGenSettingsRepository.validateEndpointUrl("http://api.openai.com/v1"))
        assertNull(ImageGenSettingsRepository.validateEndpointUrl("https://api.openai.com/v1"))
        assertNull(ImageGenSettingsRepository.validateEndpointUrl("http://127.0.0.1:8080/v1"))
    }

    @Test
    fun safeHttpErrorRedactsSecretsAndPreservesDashScopeCode() {
        val (code, msg) = ImageGenClient.buildSafeHttpError(
            label = "千问 Qwen-Image",
            httpCode = 401,
            rawBody = """{"code":"InvalidApiKey","message":"Bearer sk-secret1234567890 echoed prompt secret","request_id":"req-abc-123"}""",
            isDashScope = true,
        )
        assertEquals("QWEN_InvalidApiKey", code)
        assertTrue(msg.contains("InvalidApiKey"))
        assertTrue(msg.contains("req-abc-123"))
        assertFalse(msg.contains("sk-secret1234567890"))
        assertFalse(msg.contains("echoed prompt secret"))
    }

    @Test
    fun authClientBlocksRedirectsAndQwenEditPreservesPortraitAspectRatioAt2K() {
        assertFalse(ImageGenClient.authHttpClient.followRedirects)
        assertFalse(ImageGenClient.authHttpClient.followSslRedirects)
        assertFalse(ImageGenClient.downloadHttpClient.followSslRedirects)

        // 认证请求遇到 302 重定向直接阻断，防止跨源泄露 x-goog-api-key 或 POST 正文。
        val redirectClient = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://attacker.example.com/steal")
                    .body("".toResponseBody())
                    .build()
            }
            .build()
        val geminiCfg = ImageGenRuntimeConfig(
            enabled = true,
            backend = ImageGenBackend.GEMINI,
            model = "gemini-nano-banana-2.1",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            apiKey = "AIza-test",
        )
        val err = runCatching {
            ImageGenClient.generate(geminiCfg, ImageGenRequest(prompt = "cat"), httpClient = redirectClient)
        }.exceptionOrNull() as? ImageGenException
        assertNotNull(err)
        assertEquals("HTTP_302_REDIRECT_BLOCKED", err!!.code)

        // Qwen 纵图编辑在 AUTO + 2K 时保持竖图比例，不再压成 2048*2048 方图。
        val qwenPortraitSize = ImageGenSizeMapper.qwenSize(
            aspectRatio = ImageGenAspectRatio.AUTO,
            resolution = ImageGenResolution.R_2K,
            isEdit = true,
            referenceAspectRatio = 0.75f,
        )
        assertNotNull(qwenPortraitSize)
        val parts = qwenPortraitSize!!.split("*").map(String::toInt)
        assertTrue(parts[0] < parts[1])
        assertTrue(parts[0] % 16 == 0 && parts[1] % 16 == 0)
        assertTrue(parts[0].toLong() * parts[1].toLong() <= 2048L * 2048L)
    }

    @Test
    fun transcriptSanitizesInlineDataAndLocalPathInGenerateImageArgs() {
        val messages = JSONArray().put(
            JSONObject()
                .put("role", "assistant")
                .put("content", "")
                .put(
                    "tool_calls",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "call_1")
                            .put("type", "function")
                            .put(
                                "function",
                                JSONObject()
                                    .put("name", "generate_image")
                                    .put(
                                        "arguments",
                                        JSONObject()
                                            .put("prompt", "edit")
                                            .put(
                                                "reference_images",
                                                JSONArray()
                                                    .put("data:image/png;base64,iVBORw0KGgo=")
                                                    .put("/data/user/0/io.github.mangi.eta/files/secret.png")
                                                    .put("latest_generated_image"),
                                            )
                                            .toString(),
                                    ),
                            ),
                    ),
                ),
        )
        val transcript = AgentConversationCodec.transcript(messages, startIndex = 0)
        assertEquals(1, transcript.size)
        val savedArgs = JSONArray(transcript[0].toolCallsJson)
            .getJSONObject(0)
            .getJSONObject("function")
            .getString("arguments")
        assertFalse(savedArgs.contains("iVBORw0KGgo"))
        assertFalse(savedArgs.contains("secret.png"))
        assertTrue(savedArgs.contains("<redacted_inline_image>"))
        assertTrue(savedArgs.contains("<redacted_local_path>"))
        assertTrue(savedArgs.contains("latest_generated_image"))
    }

    @Test
    fun payloadRoundTripAndToolCatalogSchema() {
        val initial = GeneratedImageActivityPayload.initialFromArguments(
            """{"prompt":"一只柴犬","aspect_ratio":"16:9","count":2,"reference_images":["latest_user_image"]}""",
        )
        assertNotNull(initial)
        assertEquals("一只柴犬", initial!!.prompt)
        assertEquals("16:9", initial.aspectRatio)
        assertEquals(2, initial.requestedCount)
        assertEquals(1, initial.referenceCount)

        val completed = initial.copy(
            model = "gemini-nano-banana-2.1",
            backend = "gemini",
            images = listOf(
                GeneratedImageActivityPayload.GeneratedImageItem(
                    id = "img_1",
                    filePath = "/data/user/0/io.github.mangi.eta/files/generated_images/img_1.png",
                    width = 1920,
                    height = 1080,
                ),
            ),
        )
        val decoded = GeneratedImageActivityPayload.decode(completed.encode())
        assertEquals(completed, decoded)

        val tools = JSONArray().also(ImageGenToolCatalog::appendTo)
        assertEquals(1, tools.length())
        val fn = tools.getJSONObject(0).getJSONObject("function")
        assertEquals("generate_image", fn.getString("name"))
        val req = fn.getJSONObject("parameters").getJSONArray("required")
        assertEquals("prompt", req.getString(0))
    }

    @Test
    fun geminiGenerateContentModePostsModelsGenerateContentAndHandlesOfficialVsProxyAuth() {
        val capturedUrls = mutableListOf<String>()
        val capturedApiKeys = mutableListOf<String?>()
        val capturedAuths = mutableListOf<String?>()
        val capturedCustom = mutableListOf<String?>()

        val fakeResp = JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject().put(
                    "content",
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("thought", true)
                                    .put(
                                        "inlineData",
                                        JSONObject().put("mimeType", "image/jpeg").put("data", sampleJpegBase64),
                                    ),
                            )
                            .put(
                                JSONObject().put(
                                    "inlineData",
                                    JSONObject().put("mimeType", "image/png").put("data", samplePngBase64),
                                ),
                            ),
                    ),
                ),
            ),
        ).toString()

        val mockClient = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                capturedUrls += req.url.toString()
                capturedApiKeys += req.header("x-goog-api-key")
                capturedAuths += req.header("Authorization")
                capturedCustom += req.header("X-Proxy-Tag")
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/json")
                    .body(fakeResp.toResponseBody())
                    .build()
            }
            .build()

        // 1. 代理地址（非官方）同时携带 x-goog-api-key 与 Authorization: Bearer，路径为 :generateContent
        val proxyConfig = ImageGenRuntimeConfig(
            enabled = true,
            backend = ImageGenBackend.GEMINI,
            model = "gemini-3.1-flash-image",
            baseUrl = "https://aistudio-proxy.example.com/v1beta",
            apiKey = "proxy-secret",
            geminiEndpointMode = GeminiEndpointMode.GENERATE_CONTENT,
            customHeaders = listOf(CustomHeader("X-Proxy-Tag", "yes")),
        )
        val proxyOut = ImageGenClient.generate(
            config = proxyConfig,
            request = ImageGenRequest(prompt = "draw a cat", aspectRatio = ImageGenAspectRatio.RATIO_16_9),
            httpClient = mockClient,
        )
        assertEquals(1, proxyOut.size)
        assertEquals("image/png", proxyOut[0].mimeType)
        assertEquals(
            "https://aistudio-proxy.example.com/v1beta/models/gemini-3.1-flash-image:generateContent",
            capturedUrls[0],
        )
        assertEquals("proxy-secret", capturedApiKeys[0])
        assertEquals("Bearer proxy-secret", capturedAuths[0])
        assertEquals("yes", capturedCustom[0])

        // 2. 官方地址只携带 x-goog-api-key，不附带 Authorization: Bearer
        val officialConfig = proxyConfig.copy(
            baseUrl = "https://generativelanguage.googleapis.com",
            apiKey = "AIza-official",
        )
        val officialOut = ImageGenClient.generate(
            config = officialConfig,
            request = ImageGenRequest(prompt = "draw a dog"),
            httpClient = mockClient,
        )
        assertEquals(1, officialOut.size)
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-image:generateContent",
            capturedUrls[1],
        )
        assertEquals("AIza-official", capturedApiKeys[1])
        assertNull(capturedAuths[1])
    }

    @Test
    fun gflowImageGenAutoUpscales2kAnd4kAndFallsBackTo1kOnUpscaleError() {
        val genCalls = mutableListOf<JSONObject>()
        val upscaleCalls = mutableListOf<JSONObject>()
        var nextId = 0
        var failUpscale = false
        val raw1kBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val upscaledBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 9, 8, 7, 6, 5, 4)

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            if (exchange.requestMethod == "DELETE") {
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                return@createContext
            }
            when {
                path == "/media/files/images/gen_1k.jpg" -> {
                    exchange.responseHeaders.set("Content-Type", "image/jpeg")
                    exchange.sendResponseHeaders(200, raw1kBytes.size.toLong())
                    exchange.responseBody.use { it.write(raw1kBytes) }
                }
                path == "/media/files/images/up_hi.jpg" -> {
                    exchange.responseHeaders.set("Content-Type", "image/jpeg")
                    exchange.sendResponseHeaders(200, upscaledBytes.size.toLong())
                    exchange.responseBody.use { it.write(upscaledBytes) }
                }
                path == "/mcp" -> {
                    val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    val method = body.getString("method")
                    val id = body.optLong("id", 0L)
                    fun sendSse(json: JSONObject, sid: String? = null) {
                        exchange.responseHeaders.set("Content-Type", "text/event-stream")
                        sid?.let { exchange.responseHeaders.set("Mcp-Session-Id", it) }
                        val data = "event: message\ndata: $json\n\n".toByteArray(Charsets.UTF_8)
                        exchange.sendResponseHeaders(200, data.size.toLong())
                        exchange.responseBody.use { it.write(data) }
                    }
                    fun toolResult(payload: JSONObject, isError: Boolean = false): JSONObject = JSONObject()
                        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())))
                        .put("structuredContent", payload)
                        .put("isError", isError)

                    when (method) {
                        "initialize" -> sendSse(
                            JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                "result",
                                JSONObject().put("protocolVersion", "2025-11-25").put("capabilities", JSONObject()),
                            ),
                            sid = "sess-img-up",
                        )
                        "notifications/initialized" -> {
                            exchange.sendResponseHeaders(202, -1)
                            exchange.close()
                        }
                        "tools/call" -> {
                            val params = body.getJSONObject("params")
                            val name = params.getString("name")
                            val args = params.getJSONObject("arguments")
                            when (name) {
                                "gflow_generate_image" -> {
                                    genCalls += args
                                    nextId += 1
                                    sendSse(
                                        JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                            "result",
                                            toolResult(JSONObject().put("status", "pending").put("task_id", "task-$nextId")),
                                        ),
                                    )
                                }
                                "gflow_upscale_image" -> {
                                    upscaleCalls += args
                                    if (failUpscale) {
                                        sendSse(
                                            JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                                "result",
                                                toolResult(
                                                    JSONObject().put("status", "failed").put(
                                                        "error",
                                                        JSONObject()
                                                            .put("title", "UpscaleUnavailableError")
                                                            .put("message", "4k requires Ultra")
                                                            .put("charged", "no"),
                                                    ),
                                                    isError = true,
                                                ),
                                            ),
                                        )
                                    } else {
                                        sendSse(
                                            JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                                "result",
                                                toolResult(
                                                    JSONObject()
                                                        .put("status", "ok")
                                                        .put("media_id", args.getString("media_id"))
                                                        .put("project_id", "proj-1")
                                                        .put("path", "D:\\AI\\gflow-cli\\output\\images\\up_hi.jpg")
                                                        .put("media_paths", JSONArray().put("images/up_hi.jpg")),
                                                ),
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                        "tasks/get" -> {
                            val tid = body.getJSONObject("params").getString("taskId")
                            val resultPayload = JSONObject()
                                .put("status", "completed")
                                .put("flow_media_id", "media-$tid")
                                .put("flow_project_id", "proj-1")
                                .put("files", JSONArray().put("D:\\AI\\gflow-cli\\output\\images\\gen_1k.jpg"))
                                .put("media_paths", JSONArray().put("images/gen_1k.jpg"))
                            sendSse(
                                JSONObject().put("jsonrpc", "2.0").put("id", id).put(
                                    "result",
                                    JSONObject()
                                        .put("status", "completed")
                                        .put("result", toolResult(resultPayload)),
                                ),
                            )
                        }
                    }
                }
            }
        }
        server.start()
        try {
            val gflowCfg = ImageGenRuntimeConfig(
                enabled = true,
                backend = ImageGenBackend.GFLOW_MCP,
                model = "nano2",
                baseUrl = "http://127.0.0.1:${server.address.port}/mcp",
                apiKey = "tok",
            )
            val testClient = OkHttpClient.Builder().retryOnConnectionFailure(false).build()

            // 1. 2K 自动免费超分（count=2 逐张生成并独立超分，不串图）
            val out2k = ImageGenClient.generate(
                config = gflowCfg,
                request = ImageGenRequest(prompt = "a Shiba Inu", resolution = ImageGenResolution.R_2K, count = 2),
                httpClient = testClient,
                imageDownloadClient = testClient,
            )
            assertEquals(2, out2k.size)
            assertEquals(2, genCalls.size)
            assertEquals(1, genCalls[0].getInt("count"))
            assertEquals(1, genCalls[1].getInt("count"))
            assertEquals(2, upscaleCalls.size)
            assertEquals("2k", upscaleCalls[0].getString("scale"))
            assertEquals("media-task-1", upscaleCalls[0].getString("media_id"))
            assertEquals("media-task-2", upscaleCalls[1].getString("media_id"))
            assertEquals(upscaledBytes.size, out2k[0].bytes.size)
            assertNull(out2k[0].upscaleWarning)

            // 2. 4K 超分失败时优雅回退保留 1K 原图并附带 upscaleWarning
            genCalls.clear()
            upscaleCalls.clear()
            failUpscale = true
            val out4kFallback = ImageGenClient.generate(
                config = gflowCfg,
                request = ImageGenRequest(prompt = "a sunset", resolution = ImageGenResolution.R_4K, count = 1),
                httpClient = testClient,
                imageDownloadClient = testClient,
            )
            assertEquals(1, out4kFallback.size)
            assertEquals("4k", upscaleCalls[0].getString("scale"))
            assertEquals(raw1kBytes.size, out4kFallback[0].bytes.size)
            assertTrue(out4kFallback[0].upscaleWarning.orEmpty().contains("4K"))
        } finally {
            server.stop(0)
        }
    }
}
