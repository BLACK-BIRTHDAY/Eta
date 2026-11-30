package io.github.mangi.eta.agent.imagegen

import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.format.AgentTraceFormatter
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.RootRequirement
import io.github.mangi.eta.agent.videogen.VideoGenToolCatalog
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.GeminiVideoConfig
import io.github.mangi.eta.data.model.GflowMcpConfig
import io.github.mangi.eta.data.model.ImageGenBackend
import io.github.mangi.eta.data.model.ImageGenCredentials
import io.github.mangi.eta.data.model.ImageGenModelPresets
import io.github.mangi.eta.data.model.ImageGenResolution
import io.github.mangi.eta.data.model.ImageGenSettings
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.model.McpTransportType
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.VideoGenAspectRatio
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenModelPresets
import io.github.mangi.eta.data.model.VideoGenResolution
import io.github.mangi.eta.data.model.VideoGenSettings
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GflowImageGenSettingsTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val gflowServer = McpServerSetting(
        id = "mcp-gflow-1",
        name = "Local GFLOW",
        url = "http://192.168.1.83:8000/mcp",
        transportType = McpTransportType.HTTP,
        tools = listOf(
            McpToolDefinition(name = "gflow_generate_image", inputSchemaJson = "{}"),
            McpToolDefinition(name = "gflow_generate_video", inputSchemaJson = "{}"),
        ),
    )

    private val otherServer = McpServerSetting(
        id = "mcp-other-2",
        name = "Other Server",
        url = "https://other.example.com/mcp",
        transportType = McpTransportType.HTTP,
    )

    @Test
    fun gflowExplicitLinkedMcpServerBindsUrlAndTokenStrictly() {
        val settings = ImageGenSettings(
            enabled = true,
            backend = ImageGenBackend.GFLOW_MCP,
            gflowMcp = GflowMcpConfig(
                linkedMcpServerId = gflowServer.id,
                endpointUrl = "http://127.0.0.1:9999/mcp",
                profile = "work",
                maxCredits = 500,
                imageModel = "nano-pro",
                videoModel = "veo-lite",
            ),
        )
        val creds = ImageGenCredentials(gflowMcpBearerToken = "standalone-secret")
        val resolvedImg = ImageGenSettingsRepository.resolveRuntimeConfigPure(
            settings = settings,
            credentials = creds,
            allProviders = emptyList(),
            mcpServers = listOf(otherServer, gflowServer),
            mcpBearerTokens = mapOf(gflowServer.id to "linked-secret"),
        )
        assertEquals(ImageGenBackend.GFLOW_MCP, resolvedImg.backend)
        assertEquals("http://192.168.1.83:8000/mcp", resolvedImg.baseUrl)
        assertEquals("linked-secret", resolvedImg.apiKey)
        assertEquals("nano-pro", resolvedImg.model)
        assertEquals("work", resolvedImg.gflowProfile)
        assertEquals(500, resolvedImg.gflowMaxCredits)
        assertEquals(gflowServer.id, resolvedImg.gflowLinkedServerId)
        assertTrue(resolvedImg.isReady)

        val resolvedVid = ImageGenSettingsRepository.resolveVideoGenRuntimeConfigPure(
            videoSettings = VideoGenSettings(enabled = true),
            imageSettings = settings,
            credentials = creds,
            mcpServers = listOf(otherServer, gflowServer),
            mcpBearerTokens = mapOf(gflowServer.id to "linked-secret"),
        )
        assertEquals("http://192.168.1.83:8000/mcp", resolvedVid.endpointUrl)
        assertEquals("linked-secret", resolvedVid.bearerToken)
        assertEquals("veo-lite", resolvedVid.model)
        assertEquals(500, resolvedVid.maxCredits)
        assertTrue(resolvedVid.isReady)
    }

    @Test
    fun gflowStandaloneModeAndAutoMatchAndDeletedLinkSafety() {
        // 1. 显式独立模式忽略 MCP 服务器列表，即使没有 Bearer Token（本机 loopback）也视为 isReady。
        val standalone = ImageGenSettingsRepository.resolveRuntimeConfigPure(
            settings = ImageGenSettings(
                enabled = true,
                backend = ImageGenBackend.GFLOW_MCP,
                gflowMcp = GflowMcpConfig(
                    linkedMcpServerId = ImageGenSettings.STANDALONE_LINK_ID,
                    endpointUrl = "http://127.0.0.1:8000/mcp",
                ),
            ),
            credentials = ImageGenCredentials(),
            allProviders = emptyList(),
            mcpServers = listOf(gflowServer),
            mcpBearerTokens = mapOf(gflowServer.id to "linked-secret"),
        )
        assertEquals("http://127.0.0.1:8000/mcp", standalone.baseUrl)
        assertEquals("", standalone.apiKey)
        assertNull(standalone.gflowLinkedServerId)
        assertTrue(standalone.isReady)

        // 2. linkedMcpServerId 与独立 URL 均为空时自动匹配带 GFLOW 工具的 HTTP MCP 服务器。
        val autoMatched = ImageGenSettingsRepository.resolveRuntimeConfigPure(
            settings = ImageGenSettings(
                enabled = true,
                backend = ImageGenBackend.GFLOW_MCP,
                gflowMcp = GflowMcpConfig(),
            ),
            credentials = ImageGenCredentials(),
            allProviders = emptyList(),
            mcpServers = listOf(otherServer, gflowServer),
            mcpBearerTokens = mapOf(gflowServer.id to "linked-secret"),
        )
        assertEquals(gflowServer.url, autoMatched.baseUrl)
        assertEquals("linked-secret", autoMatched.apiKey)
        assertEquals(gflowServer.id, autoMatched.gflowLinkedServerId)

        // 3. 显式关联的服务器已删除时，失败关闭，不回退到独立 Token 跨主机发送。
        val missingLink = ImageGenSettingsRepository.resolveRuntimeConfigPure(
            settings = ImageGenSettings(
                enabled = true,
                backend = ImageGenBackend.GFLOW_MCP,
                gflowMcp = GflowMcpConfig(
                    linkedMcpServerId = "deleted-server-id",
                    endpointUrl = "http://192.168.1.99:8000/mcp",
                ),
            ),
            credentials = ImageGenCredentials(gflowMcpBearerToken = "standalone-secret"),
            allProviders = emptyList(),
            mcpServers = listOf(otherServer),
            mcpBearerTokens = emptyMap(),
        )
        assertEquals("", missingLink.baseUrl)
        assertEquals("", missingLink.apiKey)
        assertFalse(missingLink.isReady)
    }

    @Test
    fun presetsCapabilitiesAndMaxCreditsClamping() {
        assertEquals(listOf("nano2", "nano-pro", "nano2-lite"), ImageGenModelPresets.forBackend(ImageGenBackend.GFLOW_MCP).map { it.id })
        val gflowNano2 = ImageGenModelCapability.resolve(ImageGenBackend.GFLOW_MCP, "nano2")
        assertEquals(10, gflowNano2.maxReferenceImages)
        assertEquals(
            listOf(ImageGenResolution.R_1K, ImageGenResolution.R_2K, ImageGenResolution.R_4K),
            gflowNano2.supportedResolutions,
        )
        assertEquals(3, ImageGenModelCapability.resolve(ImageGenBackend.GFLOW_MCP, "nano2-lite").maxReferenceImages)

        val videoPresets = VideoGenModelPresets.forBackend(VideoGenBackend.GFLOW_MCP)
        assertEquals(listOf("omni-1.2", "veo-lite", "veo-lite-lp"), videoPresets.map { it.id })
        val omni = VideoGenModelPresets.resolveCapability(VideoGenBackend.GFLOW_MCP, "omni-1.2")
        assertEquals(7, omni.maxReferenceImages)
        assertTrue(omni.supportsEdit)
        assertEquals(15, omni.clampDuration(20))
        assertTrue(omni.sendsNativeResolutionParam)
        assertEquals(VideoGenResolution.P1080, omni.clampResolution(VideoGenResolution.P1080))
        assertEquals(VideoGenResolution.P4K, omni.clampResolution(VideoGenResolution.P4K))
        assertEquals(VideoGenResolution.P720, omni.nativeGenerateResolution(VideoGenResolution.P4K))
        assertTrue(omni.requiresAutoUpscale(VideoGenResolution.P1080))
        assertTrue(omni.requiresAutoUpscale(VideoGenResolution.P4K))
        assertFalse(omni.requiresAutoUpscale(VideoGenResolution.P720))
        val veo = VideoGenModelPresets.resolveCapability(VideoGenBackend.GFLOW_MCP, "veo-lite")
        assertEquals(listOf(4, 6, 8), veo.supportedDurations)
        assertEquals(6, veo.clampDuration(5))
        assertEquals(VideoGenResolution.P720, veo.clampResolution(VideoGenResolution.P360))
        assertFalse(veo.sendsNativeResolutionParam)
        assertTrue(veo.requiresAutoUpscale(VideoGenResolution.P1080))
        assertEquals(VideoGenResolution.P720, veo.nativeGenerateResolution(VideoGenResolution.P1080))

        // maxCredits 越界会被安全钳位到 0..100000。
        val clamped = ImageGenSettingsRepository.resolveVideoGenRuntimeConfigPure(
            videoSettings = VideoGenSettings(
                enabled = true,
                defaultAspectRatio = VideoGenAspectRatio.PORTRAIT_9_16,
                defaultDurationSec = 8,
                defaultResolution = VideoGenResolution.P360,
            ),
            imageSettings = ImageGenSettings(
                gflowMcp = GflowMcpConfig(
                    linkedMcpServerId = ImageGenSettings.STANDALONE_LINK_ID,
                    endpointUrl = "http://127.0.0.1:8000/mcp",
                    maxCredits = 999_999,
                ),
            ),
            credentials = ImageGenCredentials(),
        )
        assertEquals(GflowMcpConfig.MAX_CREDITS_LIMIT, clamped.maxCredits)
        assertEquals(VideoGenAspectRatio.PORTRAIT_9_16, clamped.defaultAspectRatio)
    }

    @Test
    fun legacyGeneratedImageRecordAndPayloadDeserializeBackwardCompatibly() {
        val legacyRecordJson =
            """{"id":"img_old","filePath":"/tmp/a.png","mimeType":"image/png","width":512,"height":512,"bytes":1234,"prompt":"cat","model":"nano2","backend":"gemini","createdAt":1000}"""
        val record = json.decodeFromString<GeneratedImageRecord>(legacyRecordJson)
        assertEquals("img_old", record.id)
        assertNull(record.remoteMediaId)
        assertNull(record.remoteProjectId)
        assertNull(record.remotePath)

        val legacyPayloadJson =
            """{"version":1,"prompt":"cat","aspectRatio":"1:1","resolution":"1K","model":"nano2","backend":"gemini","requestedCount":1,"referenceCount":0,"images":[]}"""
        val decoded = GeneratedImageActivityPayload.decode(legacyPayloadJson)
        assertEquals("generate", decoded?.action)
        assertNull(decoded?.charged)
        assertNull(decoded?.remediationHint)

        val upscaleInitial = GeneratedImageActivityPayload.initialFromArguments(
            """{"action":"upscale","image_id":"img_1","scale":"4k","prompt":"upscale cat"}""",
        )
        assertEquals("upscale", upscaleInitial?.action)
        assertEquals("4K", upscaleInitial?.resolution)
    }

    @Test
    fun runtimeWiringRequirementsCodecAndTraceFormatterSupportGenerateVideo() {
        assertEquals(RootRequirement.NONE, AgentToolRequirements.rootRequirement(VideoGenToolCatalog.TOOL_NAME))

        val withoutVideo = AgentRuntimeRunExecutor.buildRunTools(
            mcpTools = JSONArray(),
            subagentAllowed = false,
            includeHistoryTool = false,
            includeCharacterMemoryTools = false,
            includeImageGenTool = false,
            includeVideoGenTool = false,
        )
        assertEquals(0, withoutVideo.length())

        val withVideo = AgentRuntimeRunExecutor.buildRunTools(
            mcpTools = JSONArray(),
            subagentAllowed = false,
            includeHistoryTool = false,
            includeCharacterMemoryTools = false,
            includeImageGenTool = true,
            includeVideoGenTool = true,
        )
        assertEquals(2, withVideo.length())
        val names = (0 until withVideo.length()).map {
            withVideo.getJSONObject(it).getJSONObject("function").getString("name")
        }
        assertTrue(ImageGenToolCatalog.TOOL_NAME in names)
        assertTrue(VideoGenToolCatalog.TOOL_NAME in names)

        // AgentConversationCodec 必须对 generate_video 的 data URL 与本地路径做脱敏。
        val messages = JSONArray().put(
            JSONObject()
                .put("role", "assistant")
                .put("content", "")
                .put(
                    "tool_calls",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "call_v1")
                            .put("type", "function")
                            .put(
                                "function",
                                JSONObject()
                                    .put("name", "generate_video")
                                    .put(
                                        "arguments",
                                        JSONObject()
                                            .put("action", "generate")
                                            .put("prompt", "ocean waves")
                                            .put("initial_frame", "/data/user/0/io.github.mangi.eta/files/private.png")
                                            .put("end_frame", "data:image/png;base64,AAAA")
                                            .put("source_video", "file:///storage/emulated/0/Movies/secret.mp4")
                                            .put("clips", JSONArray().put("/storage/emulated/0/a.mp4").put("vid_123"))
                                            .toString(),
                                    ),
                            ),
                    ),
                ),
        )
        val transcript = AgentConversationCodec.transcript(messages, startIndex = 0)
        val savedArgs = JSONArray(transcript[0].toolCallsJson)
            .getJSONObject(0)
            .getJSONObject("function")
            .getString("arguments")
        assertFalse(savedArgs.contains("private.png"))
        assertFalse(savedArgs.contains("AAAA"))
        assertFalse(savedArgs.contains("secret.mp4"))
        assertFalse(savedArgs.contains("/storage/emulated/0/a.mp4"))
        assertTrue(savedArgs.contains("vid_123"))

        // TraceFormatter 覆盖 generate_video 与 generate_image upscale 摘要。
        val formatter = AgentTraceFormatter()
        val chainCall = AgentModelClient.ToolCall(
            id = "c1",
            name = VideoGenToolCatalog.TOOL_NAME,
            argumentsJson = """{"action":"chain","prompts":["scene 1","scene 2","scene 3"]}""",
        )
        assertTrue(formatter.summarizeArguments(chainCall).contains("3"))
        assertTrue(formatter.displayCommand(chainCall)?.contains("\"action\":\"chain\"") == true)
        val chainRes = AgentModelClient.ToolResult(
            content = """{"ok":true,"action":"chain","count":1,"completed_links":3,"total_links":3}""",
        )
        assertTrue(formatter.summarizeResult(VideoGenToolCatalog.TOOL_NAME, chainRes).contains("3/3"))

        val upscaleImgCall = AgentModelClient.ToolCall(
            id = "c2",
            name = ImageGenToolCatalog.TOOL_NAME,
            argumentsJson = """{"action":"upscale","image_id":"latest_generated_image","scale":"2k","prompt":"upscale"}""",
        )
        assertTrue(formatter.summarizeArguments(upscaleImgCall).contains("2K"))
    }

    @Test
    fun geminiVideoSettingsResolutionPresetsProviderLinkingAndToolSchemaWork() {
        // 分辨率与枚举解析兼容 360p / 720p / 1080p / 4k / 4K / 2160p
        assertEquals(VideoGenResolution.P360, VideoGenResolution.fromWireValue("360p"))
        assertEquals(VideoGenResolution.P720, VideoGenResolution.fromWireValue("720"))
        assertEquals(VideoGenResolution.P1080, VideoGenResolution.fromWireValue("1080p"))
        assertEquals(VideoGenResolution.P4K, VideoGenResolution.fromWireValue("4K"))
        assertEquals(VideoGenResolution.P4K, VideoGenResolution.fromWireValue("2160p"))
        assertEquals(VideoGenBackend.GEMINI, VideoGenBackend.fromWireValue("gemini"))

        // Gemini 预设与自定义模型能力解析
        val geminiPresets = VideoGenModelPresets.forBackend(VideoGenBackend.GEMINI)
        assertEquals(
            listOf(
                "gemini-omni-1.2-flash",
                "gemini-omni-1.1-flash",
                "veo-3.1-generate-preview",
                "veo-3.1-fast-generate-preview",
            ),
            geminiPresets.map { it.id },
        )
        val omniSearch = VideoGenModelPresets.resolveCapability(VideoGenBackend.GEMINI, "gemini-omni-1.2-flash-search")
        assertTrue(omniSearch.supportsEdit)
        assertTrue(omniSearch.supportsExtend)
        assertFalse(omniSearch.supportsEndFrame)
        assertFalse(omniSearch.supportsChain)
        assertFalse(omniSearch.supportsUpscale)
        assertFalse(omniSearch.supportsAssemble)
        assertEquals(7, omniSearch.maxReferenceImages)
        assertEquals(15, omniSearch.clampDuration(20))

        val veo = VideoGenModelPresets.resolveCapability(VideoGenBackend.GEMINI, "veo-3.1-generate-preview")
        assertTrue(veo.supportsEndFrame)
        assertFalse(veo.supportsEdit)
        assertFalse(veo.supportsExtend)
        assertEquals(3, veo.maxReferenceImages)
        assertEquals(listOf(4, 6, 8), veo.supportedDurations)
        assertEquals(VideoGenResolution.P720, veo.clampResolution(VideoGenResolution.P360))

        // 旧版 VideoGenSettings JSON 反序列化向后兼容
        val legacyVideoSettings = json.decodeFromString<VideoGenSettings>(
            """{"enabled":true,"backend":"GFLOW_MCP","defaultDurationSec":6}""",
        )
        assertEquals(GeminiVideoConfig.DEFAULT_MODEL, legacyVideoSettings.gemini.model)

        // 自动提取可关联 Gemini 服务商中的视频模型
        val aistudioProvider = GeminiProviderSetting(
            id = "prov-aistudio",
            name = "My AIStudio2API",
            baseUrl = "https://proxy.example.com/v1beta",
            apiKey = "proxy-key-1",
            endpointMode = GeminiEndpointMode.GENERATE_CONTENT,
            customHeaders = listOf(CustomHeader("X-Env", "prod")),
            models = listOf(
                Model(id = "m1", modelId = "gemini-3.8-flash", displayName = "Gemini 3.8 Flash"),
                Model(id = "m2", modelId = "gemini-omni-1.2-flash", displayName = "Omni 1.2 (Proxy)"),
                Model(id = "m3", modelId = "veo-3.1-generate-preview", displayName = "Veo 3.1 Preview"),
            ),
        )
        val otherProvider = OpenAiCompatibleProviderSetting(
            id = "prov-openai",
            name = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            apiKey = "sk-1",
        )
        val linkables = ImageGenSettingsRepository.listLinkableGeminiVideoProvidersPure(
            listOf(otherProvider, aistudioProvider),
        )
        assertEquals(1, linkables.size)
        assertEquals("prov-aistudio", linkables[0].id)
        assertEquals(listOf("gemini-omni-1.2-flash", "veo-3.1-generate-preview"), linkables[0].videoModels.map { it.id })
        assertEquals("Omni 1.2 (Proxy)", linkables[0].videoModels[0].label)

        // 自动关联解析
        val autoResolved = ImageGenSettingsRepository.resolveVideoGenRuntimeConfigPure(
            videoSettings = VideoGenSettings(
                enabled = true,
                backend = VideoGenBackend.GEMINI,
                defaultResolution = VideoGenResolution.P1080,
                gemini = GeminiVideoConfig(model = "gemini-omni-1.2-flash"),
            ),
            imageSettings = ImageGenSettings(),
            credentials = ImageGenCredentials(),
            allProviders = listOf(otherProvider, aistudioProvider),
        )
        assertTrue(autoResolved.isReady)
        assertEquals("https://proxy.example.com/v1beta", autoResolved.endpointUrl)
        assertEquals("proxy-key-1", autoResolved.apiKey)
        assertEquals("prov-aistudio", autoResolved.linkedProviderId)
        assertEquals("My AIStudio2API", autoResolved.linkedProviderName)
        assertEquals(1, autoResolved.customHeaders.size)

        // 独立模式与已删除关联安全失败关闭
        val standalone = ImageGenSettingsRepository.resolveVideoGenRuntimeConfigPure(
            videoSettings = VideoGenSettings(
                enabled = true,
                backend = VideoGenBackend.GEMINI,
                gemini = GeminiVideoConfig(
                    linkedProviderId = ImageGenSettings.STANDALONE_LINK_ID,
                    baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                    model = "veo-3.1-generate-preview",
                ),
            ),
            imageSettings = ImageGenSettings(),
            credentials = ImageGenCredentials(geminiVideoApiKey = "AIza-standalone"),
            allProviders = listOf(aistudioProvider),
        )
        assertTrue(standalone.isReady)
        assertEquals("AIza-standalone", standalone.apiKey)
        assertNull(standalone.linkedProviderId)
        assertTrue(standalone.customHeaders.isEmpty())

        val deletedLink = ImageGenSettingsRepository.resolveVideoGenRuntimeConfigPure(
            videoSettings = VideoGenSettings(
                enabled = true,
                backend = VideoGenBackend.GEMINI,
                gemini = GeminiVideoConfig(linkedProviderId = "missing-prov-id"),
            ),
            imageSettings = ImageGenSettings(),
            credentials = ImageGenCredentials(geminiVideoApiKey = "AIza-standalone"),
            allProviders = listOf(aistudioProvider),
        )
        assertFalse(deletedLink.isReady)
        assertEquals("", deletedLink.apiKey)

        // Gemini 后端注入的 generate_video schema 仅暴露 generate/edit/extend + count + 4 档分辨率
        val geminiTools = AgentRuntimeRunExecutor.buildRunTools(
            mcpTools = JSONArray(),
            subagentAllowed = false,
            includeHistoryTool = false,
            includeCharacterMemoryTools = false,
            includeVideoGenTool = true,
            videoGenBackend = VideoGenBackend.GEMINI,
        )
        assertEquals(1, geminiTools.length())
        val props = geminiTools.getJSONObject(0)
            .getJSONObject("function")
            .getJSONObject("parameters")
            .getJSONObject("properties")
        val actions = props.getJSONObject("action").getJSONArray("enum")
        assertEquals(listOf("generate", "edit", "extend"), (0 until actions.length()).map { actions.getString(it) })
        assertTrue(props.has("count"))
        val resEnum = props.getJSONObject("resolution").getJSONArray("enum")
        assertEquals(listOf("360p", "720p", "1080p", "4k"), (0 until resEnum.length()).map { resEnum.getString(it) })
        assertFalse(props.has("clips"))
        assertFalse(props.has("scale"))
    }
}
