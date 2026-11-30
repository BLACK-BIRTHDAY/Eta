package io.github.mangi.eta.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.imagegen.ImageGenRuntimeConfig
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.videogen.GflowMcpConnection
import io.github.mangi.eta.agent.videogen.GflowMcpMediaClient
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.CustomProviderSetting
import io.github.mangi.eta.data.model.DoubaoImageConfig
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.GeminiImageConfig
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.GeminiVideoConfig
import io.github.mangi.eta.data.model.GflowMcpConfig
import io.github.mangi.eta.data.model.ImageGenBackend
import io.github.mangi.eta.data.model.ImageGenCredentials
import io.github.mangi.eta.data.model.ImageGenSettings
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpTransportType
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.OpenAiImageConfig
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.QwenImageConfig
import io.github.mangi.eta.data.model.SiliconFlowImageConfig
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenModelPreset
import io.github.mangi.eta.data.model.VideoGenModelPresets
import io.github.mangi.eta.data.model.VideoGenRuntimeConfig
import io.github.mangi.eta.data.model.VideoGenSettings
import io.github.mangi.eta.data.model.XaiImageConfig
import io.github.mangi.eta.data.provider.BuiltinProviders
import io.github.mangi.eta.data.provider.GeminiModelCapabilities
import io.github.mangi.eta.data.provider.ProviderSourceRegistry
import java.net.InetAddress
import java.net.URI
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

internal class ImageGenCredentialsUnavailable : IllegalStateException(
    AppStrings.get(
        R.string.imagegen_error_credentials_unavailable,
        "AI 生图凭据暂时不可用，请重新填写并保存",
    ),
)

internal data class LinkedImageProviderOption(
    val id: String,
    val name: String,
    val hasApiKey: Boolean,
    val baseUrl: String,
)

internal data class LinkedMcpServerOption(
    val id: String,
    val name: String,
    val url: String,
    val hasBearerToken: Boolean,
    val enabled: Boolean,
)

internal data class LinkableGeminiVideoProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val endpointMode: String,
    val hasApiKey: Boolean,
    val videoModels: List<VideoGenModelPreset> = emptyList(),
)

internal data class GflowConnectionTestResult(
    val ok: Boolean,
    val authenticated: Boolean,
    val profile: String = "",
    val userEmail: String? = null,
    val credits: Int? = null,
    val endpointUrl: String = "",
    val message: String = "",
    val remediationHint: String? = null,
)

internal object ImageGenSettingsRepository {
    private const val PREFS_NAME = "eta_image_gen_secrets"
    private const val KEY_CREDENTIALS = "credentials"
    private const val KEYSTORE_ALIAS = "eta_image_gen_credentials_v1"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun settingsFlow(): Flow<ImageGenSettings> = SettingsDataStore.imageGenSettingsFlow()

    suspend fun settings(): ImageGenSettings = SettingsDataStore.imageGenSettings()

    suspend fun save(settings: ImageGenSettings) = SettingsDataStore.setImageGenSettings(settings)

    fun videoGenSettingsFlow(): Flow<VideoGenSettings> = SettingsDataStore.videoGenSettingsFlow()

    suspend fun loadVideoGenSettings(): VideoGenSettings = SettingsDataStore.videoGenSettings()

    suspend fun saveVideoGenSettings(settings: VideoGenSettings) = SettingsDataStore.setVideoGenSettings(settings)

    suspend fun credentials(context: Context): ImageGenCredentials = withContext(Dispatchers.IO) {
        val encoded = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CREDENTIALS, null) ?: return@withContext ImageGenCredentials()
        try {
            val bytes = Base64.getDecoder().decode(encoded)
            require(bytes.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes, 0, 12))
            json.decodeFromString<ImageGenCredentials>(
                cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8),
            )
        } catch (_: Exception) {
            throw ImageGenCredentialsUnavailable()
        }
    }

    suspend fun saveCredentials(context: Context, credentials: ImageGenCredentials) = withContext(Dispatchers.IO) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.iv + cipher.doFinal(json.encodeToString(credentials).toByteArray(Charsets.UTF_8))
        check(
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CREDENTIALS, Base64.getEncoder().encodeToString(encrypted))
                .commit(),
        ) {
            AppStrings.get(R.string.imagegen_error_credentials_save_failed, "AI 生图凭据保存失败")
        }
    }

    /** 返回可用于指定生图渠道一键复用的模型服务商列表（过滤掉不支持 API Key 的 OAuth 账号）。 */
    suspend fun availableLinkedProviders(backend: ImageGenBackend): List<LinkedImageProviderOption> =
        withContext(Dispatchers.IO) {
            runCatching {
                ProviderRepository.allProviders()
                    .filter { provider ->
                        if (ProviderAuthModes.isOAuth(provider.authMode)) return@filter false
                        when (backend) {
                            ImageGenBackend.GEMINI -> provider is GeminiProviderSetting
                            ImageGenBackend.OPENAI_COMPATIBLE ->
                                provider is OpenAiCompatibleProviderSetting || provider is CustomProviderSetting
                            ImageGenBackend.XAI ->
                                ProviderSourceRegistry.resolve(provider) == ProviderSourceTypes.XAI ||
                                    provider.baseUrl.contains("api.x.ai", ignoreCase = true)
                            ImageGenBackend.QWEN ->
                                ProviderSourceRegistry.resolve(provider) == ProviderSourceTypes.BAILIAN ||
                                    provider.baseUrl.contains("dashscope", ignoreCase = true) ||
                                    provider.baseUrl.contains("maas.aliyuncs.com", ignoreCase = true)
                            ImageGenBackend.DOUBAO ->
                                (provider is OpenAiCompatibleProviderSetting || provider is CustomProviderSetting) &&
                                    (provider.baseUrl.contains("volces.com", ignoreCase = true) ||
                                        provider.name.contains("火山", ignoreCase = true) ||
                                        provider.name.contains("豆包", ignoreCase = true))
                            ImageGenBackend.SILICONFLOW ->
                                ProviderSourceRegistry.resolve(provider) == ProviderSourceTypes.SILICONFLOW ||
                                    provider.baseUrl.contains("siliconflow", ignoreCase = true)
                            ImageGenBackend.GFLOW_MCP -> false
                        }
                    }
                    .map { provider ->
                        LinkedImageProviderOption(
                            id = provider.id,
                            name = provider.name,
                            hasApiKey = provider.apiKey.isNotBlank(),
                            baseUrl = provider.baseUrl.trim(),
                        )
                    }
            }.getOrDefault(emptyList())
        }

    /** 列出可用于 GFLOW MCP 一键关联的 HTTP MCP 服务器（过滤 STDIO 与空地址）。 */
    suspend fun listLinkableMcpServers(): List<LinkedMcpServerOption> = withContext(Dispatchers.IO) {
        runCatching {
            McpServerRepository.servers()
                .filter { it.transportType == McpTransportType.HTTP && it.url.isNotBlank() }
                .map { server ->
                    val token = runCatching { McpServerRepository.bearerToken(server.id) }.getOrNull()
                    LinkedMcpServerOption(
                        id = server.id,
                        name = server.name,
                        url = server.url.trim(),
                        hasBearerToken = !token.isNullOrBlank(),
                        enabled = server.enabled,
                    )
                }
        }.getOrDefault(emptyList())
    }

    /** 列出可用于 Google Gemini 视频后端一键关联的非 OAuth Gemini 服务商，并自动提取其已拉取/配置的视频模型。 */
    suspend fun listLinkableGeminiVideoProviders(): List<LinkableGeminiVideoProvider> =
        withContext(Dispatchers.IO) {
            runCatching {
                listLinkableGeminiVideoProvidersPure(ProviderRepository.allProviders())
            }.getOrDefault(emptyList())
        }

    internal fun listLinkableGeminiVideoProvidersPure(
        allProviders: List<ProviderSetting>,
    ): List<LinkableGeminiVideoProvider> = allProviders
        .filterIsInstance<GeminiProviderSetting>()
        .filterNot { ProviderAuthModes.isOAuth(it.authMode) }
        .map { provider ->
            val seen = LinkedHashSet<String>()
            val videoModels = provider.models.mapNotNull { model ->
                val rawId = model.modelId.trim()
                if (rawId.isEmpty() || !GeminiModelCapabilities.isVideoGenerationModel(rawId)) return@mapNotNull null
                if (!seen.add(rawId.lowercase())) return@mapNotNull null
                val baseCap = VideoGenModelPresets.resolveCapability(VideoGenBackend.GEMINI, rawId)
                val label = model.displayName.trim().ifEmpty { baseCap.label }
                baseCap.copy(id = rawId, label = label)
            }
            LinkableGeminiVideoProvider(
                id = provider.id,
                name = provider.name,
                baseUrl = provider.baseUrl.trim(),
                endpointMode = GeminiEndpointMode.normalize(provider.endpointMode),
                hasApiKey = provider.apiKey.isNotBlank(),
                videoModels = videoModels,
            )
        }

    suspend fun resolveRuntimeConfig(
        context: Context,
        settingsOverride: ImageGenSettings? = null,
        credentialsOverride: ImageGenCredentials? = null,
    ): ImageGenRuntimeConfig = withContext(Dispatchers.IO) {
        val settings = settingsOverride ?: runCatching { settings() }.getOrDefault(ImageGenSettings())
        val credentials = credentialsOverride ?: runCatching { credentials(context) }.getOrDefault(ImageGenCredentials())
        val allProviders = runCatching { ProviderRepository.allProviders() }.getOrDefault(emptyList())
        val (mcpServers, mcpTokens) = loadMcpServersAndTokens(context)
        resolveRuntimeConfigPure(settings, credentials, allProviders, mcpServers, mcpTokens)
    }

    suspend fun resolveVideoGenRuntimeConfig(
        context: Context,
        videoSettingsOverride: VideoGenSettings? = null,
        imageSettingsOverride: ImageGenSettings? = null,
        credentialsOverride: ImageGenCredentials? = null,
    ): VideoGenRuntimeConfig = withContext(Dispatchers.IO) {
        val videoSettings = videoSettingsOverride ?: runCatching { loadVideoGenSettings() }.getOrDefault(VideoGenSettings())
        val imageSettings = imageSettingsOverride ?: runCatching { settings() }.getOrDefault(ImageGenSettings())
        val credentials = credentialsOverride ?: runCatching { credentials(context) }.getOrDefault(ImageGenCredentials())
        val allProviders = runCatching { ProviderRepository.allProviders() }.getOrDefault(emptyList())
        val (mcpServers, mcpTokens) = loadMcpServersAndTokens(context)
        resolveVideoGenRuntimeConfigPure(videoSettings, imageSettings, credentials, mcpServers, mcpTokens, allProviders)
    }

    suspend fun testGflowConnectionAndCredits(
        context: Context,
        imageSettingsOverride: ImageGenSettings? = null,
        credentialsOverride: ImageGenCredentials? = null,
        runController: AgentRunController? = null,
    ): GflowConnectionTestResult = withContext(Dispatchers.IO) {
        val resolved = resolveVideoGenRuntimeConfig(
            context = context,
            videoSettingsOverride = VideoGenSettings(enabled = true),
            imageSettingsOverride = imageSettingsOverride,
            credentialsOverride = credentialsOverride,
        )
        validateEndpointUrl(resolved.endpointUrl)?.let { err ->
            return@withContext GflowConnectionTestResult(
                ok = false,
                authenticated = false,
                profile = resolved.profile,
                endpointUrl = resolved.endpointUrl,
                message = err,
            )
        }
        GflowMcpMediaClient.probeAuthAndCredits(
            connection = GflowMcpConnection(
                endpointUrl = resolved.endpointUrl,
                bearerToken = resolved.bearerToken,
                profile = resolved.profile,
                maxCredits = resolved.maxCredits,
            ),
            runController = runController,
        )
    }

    private suspend fun loadMcpServersAndTokens(context: Context): Pair<List<McpServerSetting>, Map<String, String>> {
        val servers = runCatching { McpServerRepository.servers() }.getOrDefault(emptyList())
        if (servers.isEmpty()) return emptyList<McpServerSetting>() to emptyMap()
        val secretStore = runCatching { McpSecretStore(context.applicationContext) }.getOrNull()
        val tokens = buildMap {
            servers.forEach { server ->
                val token = runCatching {
                    secretStore?.bearerToken(server.id) ?: McpServerRepository.bearerToken(server.id)
                }.getOrNull()
                if (!token.isNullOrBlank()) {
                    put(server.id, token.trim())
                }
            }
        }
        return servers to tokens
    }

    /**
     * 凭据与目标地址必须绑定同一连接配置，避免 A 服务商的 Key/Header 误发给 B 主机：
     * - 独立模式（选了「独立填写」或填入了非空独立 API Key）完全使用独立配置的地址与地域，不继承任何关联服务商的地址和 Header；
     * - 关联模式完全使用所选关联服务商的 API Key、Base URL、CustomHeaders 及平台字段。
     */
    internal fun resolveRuntimeConfigPure(
        settings: ImageGenSettings,
        credentials: ImageGenCredentials,
        allProviders: List<ProviderSetting>,
        mcpServers: List<McpServerSetting> = emptyList(),
        mcpBearerTokens: Map<String, String> = emptyMap(),
    ): ImageGenRuntimeConfig = when (settings.backend) {
        ImageGenBackend.GEMINI -> resolveGemini(settings, credentials, allProviders)
        ImageGenBackend.OPENAI_COMPATIBLE -> resolveOpenAi(settings, credentials, allProviders)
        ImageGenBackend.XAI -> resolveXai(settings, credentials, allProviders)
        ImageGenBackend.DOUBAO -> resolveDoubao(settings, credentials, allProviders)
        ImageGenBackend.QWEN -> resolveQwen(settings, credentials, allProviders)
        ImageGenBackend.SILICONFLOW -> resolveSiliconFlow(settings, credentials, allProviders)
        ImageGenBackend.GFLOW_MCP -> resolveGflowImage(settings, credentials, mcpServers, mcpBearerTokens)
    }

    internal fun resolveVideoGenRuntimeConfigPure(
        videoSettings: VideoGenSettings,
        imageSettings: ImageGenSettings,
        credentials: ImageGenCredentials,
        mcpServers: List<McpServerSetting> = emptyList(),
        mcpBearerTokens: Map<String, String> = emptyMap(),
        allProviders: List<ProviderSetting> = emptyList(),
    ): VideoGenRuntimeConfig = when (videoSettings.backend) {
        VideoGenBackend.GFLOW_MCP -> resolveGflowVideo(videoSettings, imageSettings, credentials, mcpServers, mcpBearerTokens)
        VideoGenBackend.GEMINI -> resolveGeminiVideo(videoSettings, credentials, allProviders)
    }

    private fun resolveGflowVideo(
        videoSettings: VideoGenSettings,
        imageSettings: ImageGenSettings,
        credentials: ImageGenCredentials,
        mcpServers: List<McpServerSetting>,
        mcpBearerTokens: Map<String, String>,
    ): VideoGenRuntimeConfig {
        val cfg = imageSettings.gflowMcp
        val endpoint = resolveGflowEndpoint(cfg, credentials, mcpServers, mcpBearerTokens)
        return VideoGenRuntimeConfig(
            enabled = videoSettings.enabled,
            backend = VideoGenBackend.GFLOW_MCP,
            model = cfg.videoModel.trim().ifEmpty { GflowMcpConfig.DEFAULT_VIDEO_MODEL },
            endpointUrl = endpoint.endpointUrl,
            bearerToken = endpoint.bearerToken,
            profile = cfg.profile.trim(),
            maxCredits = cfg.maxCredits.coerceIn(0, GflowMcpConfig.MAX_CREDITS_LIMIT),
            defaultAspectRatio = videoSettings.defaultAspectRatio,
            defaultDurationSec = videoSettings.defaultDurationSec,
            defaultResolution = videoSettings.defaultResolution,
            linkedMcpServerId = endpoint.linkedServer?.id,
            linkedMcpServerName = endpoint.linkedServer?.name,
        )
    }

    private fun resolveGeminiVideo(
        videoSettings: VideoGenSettings,
        credentials: ImageGenCredentials,
        allProviders: List<ProviderSetting>,
    ): VideoGenRuntimeConfig {
        val cfg = videoSettings.gemini
        val standaloneKey = credentials.geminiVideoApiKey.trim()
        val standaloneUrl = cfg.baseUrl.trim()
        val linkId = cfg.linkedProviderId.trim()
        val model = cfg.model.trim().ifEmpty { GeminiVideoConfig.DEFAULT_MODEL }

        if (linkId == ImageGenSettings.STANDALONE_LINK_ID) {
            return VideoGenRuntimeConfig(
                enabled = videoSettings.enabled,
                backend = VideoGenBackend.GEMINI,
                model = model,
                endpointUrl = standaloneUrl.ifEmpty { GeminiProviderSetting.DEFAULT_BASE_URL },
                apiKey = standaloneKey,
                geminiEndpointMode = GeminiEndpointMode.normalize(cfg.endpointMode),
                defaultAspectRatio = videoSettings.defaultAspectRatio,
                defaultDurationSec = videoSettings.defaultDurationSec,
                defaultResolution = videoSettings.defaultResolution,
            )
        }

        val geminiProviders = allProviders
            .filterIsInstance<GeminiProviderSetting>()
            .filterNot { ProviderAuthModes.isOAuth(it.authMode) }

        if (linkId.isNotEmpty()) {
            val explicit = geminiProviders.firstOrNull { it.id == linkId }
            return if (explicit != null) {
                VideoGenRuntimeConfig(
                    enabled = videoSettings.enabled,
                    backend = VideoGenBackend.GEMINI,
                    model = model,
                    endpointUrl = explicit.baseUrl.trim().ifEmpty { GeminiProviderSetting.DEFAULT_BASE_URL },
                    apiKey = explicit.apiKey.trim(),
                    customHeaders = explicit.customHeaders,
                    geminiEndpointMode = GeminiEndpointMode.normalize(explicit.endpointMode),
                    defaultAspectRatio = videoSettings.defaultAspectRatio,
                    defaultDurationSec = videoSettings.defaultDurationSec,
                    defaultResolution = videoSettings.defaultResolution,
                    linkedProviderId = explicit.id,
                    linkedProviderName = explicit.name,
                )
            } else {
                // 显式关联的服务商已被删除时，失败关闭，不静默回退到独立 Key 跨主机发送。
                VideoGenRuntimeConfig(
                    enabled = videoSettings.enabled,
                    backend = VideoGenBackend.GEMINI,
                    model = model,
                    endpointUrl = "",
                    apiKey = "",
                    geminiEndpointMode = GeminiEndpointMode.normalize(cfg.endpointMode),
                    defaultAspectRatio = videoSettings.defaultAspectRatio,
                    defaultDurationSec = videoSettings.defaultDurationSec,
                    defaultResolution = videoSettings.defaultResolution,
                )
            }
        }

        if (standaloneKey.isNotEmpty()) {
            return VideoGenRuntimeConfig(
                enabled = videoSettings.enabled,
                backend = VideoGenBackend.GEMINI,
                model = model,
                endpointUrl = standaloneUrl.ifEmpty { GeminiProviderSetting.DEFAULT_BASE_URL },
                apiKey = standaloneKey,
                geminiEndpointMode = GeminiEndpointMode.normalize(cfg.endpointMode),
                defaultAspectRatio = videoSettings.defaultAspectRatio,
                defaultDurationSec = videoSettings.defaultDurationSec,
                defaultResolution = videoSettings.defaultResolution,
            )
        }

        val autoMatched = geminiProviders.firstOrNull {
            it.id == BuiltinProviders.GEMINI_ID && it.apiKey.isNotBlank()
        } ?: geminiProviders.firstOrNull { it.apiKey.isNotBlank() }

        return if (autoMatched != null) {
            VideoGenRuntimeConfig(
                enabled = videoSettings.enabled,
                backend = VideoGenBackend.GEMINI,
                model = model,
                endpointUrl = autoMatched.baseUrl.trim().ifEmpty { GeminiProviderSetting.DEFAULT_BASE_URL },
                apiKey = autoMatched.apiKey.trim(),
                customHeaders = autoMatched.customHeaders,
                geminiEndpointMode = GeminiEndpointMode.normalize(autoMatched.endpointMode),
                defaultAspectRatio = videoSettings.defaultAspectRatio,
                defaultDurationSec = videoSettings.defaultDurationSec,
                defaultResolution = videoSettings.defaultResolution,
                linkedProviderId = autoMatched.id,
                linkedProviderName = autoMatched.name,
            )
        } else {
            VideoGenRuntimeConfig(
                enabled = videoSettings.enabled,
                backend = VideoGenBackend.GEMINI,
                model = model,
                endpointUrl = standaloneUrl.ifEmpty { GeminiProviderSetting.DEFAULT_BASE_URL },
                apiKey = "",
                geminiEndpointMode = GeminiEndpointMode.normalize(cfg.endpointMode),
                defaultAspectRatio = videoSettings.defaultAspectRatio,
                defaultDurationSec = videoSettings.defaultDurationSec,
                defaultResolution = videoSettings.defaultResolution,
            )
        }
    }

    private data class ResolvedGflowEndpoint(
        val endpointUrl: String,
        val bearerToken: String,
        val linkedServer: McpServerSetting?,
    )

    private fun resolveGflowEndpoint(
        cfg: GflowMcpConfig,
        credentials: ImageGenCredentials,
        mcpServers: List<McpServerSetting>,
        mcpBearerTokens: Map<String, String>,
    ): ResolvedGflowEndpoint {
        val standaloneUrl = cfg.endpointUrl.trim()
        val standaloneToken = credentials.gflowMcpBearerToken.trim()
        val linkId = cfg.linkedMcpServerId.trim()
        if (linkId == ImageGenSettings.STANDALONE_LINK_ID) {
            return ResolvedGflowEndpoint(standaloneUrl, standaloneToken, null)
        }
        val httpServers = mcpServers.filter { it.transportType == McpTransportType.HTTP && it.url.isNotBlank() }
        if (linkId.isNotEmpty()) {
            val explicit = httpServers.firstOrNull { it.id == linkId }
            return if (explicit != null) {
                ResolvedGflowEndpoint(
                    endpointUrl = explicit.url.trim(),
                    bearerToken = mcpBearerTokens[explicit.id].orEmpty().trim(),
                    linkedServer = explicit,
                )
            } else {
                // 显式关联的服务器已被删除时，不静默回退到独立 Token 跨主机发送。
                ResolvedGflowEndpoint("", "", null)
            }
        }
        if (standaloneUrl.isNotEmpty() || standaloneToken.isNotEmpty()) {
            return ResolvedGflowEndpoint(standaloneUrl, standaloneToken, null)
        }
        val autoMatched = httpServers.firstOrNull { server ->
            server.tools.any { it.name == "gflow_generate_image" || it.name == "gflow_generate_video" }
        } ?: httpServers.firstOrNull { server ->
            server.name.contains("gflow", ignoreCase = true) ||
                server.url.contains("gflow", ignoreCase = true)
        }
        return if (autoMatched != null) {
            ResolvedGflowEndpoint(
                endpointUrl = autoMatched.url.trim(),
                bearerToken = mcpBearerTokens[autoMatched.id].orEmpty().trim(),
                linkedServer = autoMatched,
            )
        } else {
            ResolvedGflowEndpoint("", "", null)
        }
    }

    private fun resolveGflowImage(
        settings: ImageGenSettings,
        credentials: ImageGenCredentials,
        mcpServers: List<McpServerSetting>,
        mcpBearerTokens: Map<String, String>,
    ): ImageGenRuntimeConfig {
        val cfg = settings.gflowMcp
        val endpoint = resolveGflowEndpoint(cfg, credentials, mcpServers, mcpBearerTokens)
        return ImageGenRuntimeConfig(
            enabled = settings.enabled,
            backend = ImageGenBackend.GFLOW_MCP,
            model = cfg.imageModel.trim().ifEmpty { GflowMcpConfig.DEFAULT_IMAGE_MODEL },
            baseUrl = endpoint.endpointUrl,
            apiKey = endpoint.bearerToken,
            defaultAspectRatio = settings.defaultAspectRatio,
            defaultResolution = settings.defaultResolution,
            gflowProfile = cfg.profile.trim(),
            gflowMaxCredits = cfg.maxCredits.coerceIn(0, GflowMcpConfig.MAX_CREDITS_LIMIT),
            gflowLinkedServerId = endpoint.linkedServer?.id,
            gflowLinkedServerName = endpoint.linkedServer?.name,
        )
    }

    private fun resolveGemini(
        settings: ImageGenSettings,
        credentials: ImageGenCredentials,
        allProviders: List<ProviderSetting>,
    ): ImageGenRuntimeConfig {
        val cfg = settings.gemini
        val standaloneKey = credentials.geminiApiKey.trim()
        val useStandalone = cfg.linkedProviderId.trim() == ImageGenSettings.STANDALONE_LINK_ID || standaloneKey.isNotEmpty()
        val linked = if (useStandalone) null else {
            findLinkedProvider(cfg.linkedProviderId, allProviders) { providers ->
                providers.filterIsInstance<GeminiProviderSetting>().firstOrNull {
                    it.id == BuiltinProviders.GEMINI_ID && it.apiKey.isNotBlank()
                } ?: providers.filterIsInstance<GeminiProviderSetting>().firstOrNull { it.apiKey.isNotBlank() }
            } as? GeminiProviderSetting
        }

        val endpointMode = if (linked != null) {
            GeminiEndpointMode.normalize(linked.endpointMode)
        } else {
            GeminiEndpointMode.normalize(cfg.endpointMode)
        }
        val defaultUrl = if (endpointMode == GeminiEndpointMode.VERTEX_AI) {
            GeminiProviderSetting.DEFAULT_VERTEX_BASE_URL
        } else {
            GeminiProviderSetting.DEFAULT_BASE_URL
        }
        val baseUrl = if (linked != null) {
            linked.baseUrl.trim().ifEmpty { defaultUrl }
        } else {
            cfg.baseUrl.trim().ifEmpty { defaultUrl }
        }
        return ImageGenRuntimeConfig(
            enabled = settings.enabled,
            backend = ImageGenBackend.GEMINI,
            model = cfg.model.trim().ifEmpty { GeminiImageConfig.DEFAULT_MODEL },
            baseUrl = baseUrl,
            apiKey = if (linked != null) linked.apiKey.trim() else standaloneKey,
            defaultAspectRatio = settings.defaultAspectRatio,
            defaultResolution = settings.defaultResolution,
            customHeaders = linked?.customHeaders.orEmpty(),
            geminiEndpointMode = endpointMode,
            vertexProject = if (linked != null) linked.vertexProject.trim() else cfg.vertexProject.trim(),
            vertexLocation = if (linked != null) {
                linked.vertexLocation.trim().ifEmpty { GeminiProviderSetting.DEFAULT_VERTEX_LOCATION }
            } else {
                cfg.vertexLocation.trim().ifEmpty { GeminiProviderSetting.DEFAULT_VERTEX_LOCATION }
            },
        )
    }

    private fun resolveOpenAi(
        settings: ImageGenSettings,
        credentials: ImageGenCredentials,
        allProviders: List<ProviderSetting>,
    ): ImageGenRuntimeConfig {
        val cfg = settings.openAi
        val standaloneKey = credentials.openAiApiKey.trim()
        val useStandalone = cfg.linkedProviderId.trim() == ImageGenSettings.STANDALONE_LINK_ID || standaloneKey.isNotEmpty()
        val linked = if (useStandalone) null else {
            findLinkedProvider(cfg.linkedProviderId, allProviders) { providers ->
                providers.firstOrNull {
                    it.id == BuiltinProviders.OPENAI_ID &&
                        !ProviderAuthModes.isOAuth(it.authMode) &&
                        it.apiKey.isNotBlank()
                } ?: providers.firstOrNull {
                    ProviderSourceRegistry.resolve(it) == ProviderSourceTypes.OPENAI &&
                        !ProviderAuthModes.isOAuth(it.authMode) &&
                        it.apiKey.isNotBlank()
                }
            }
        }
        val baseUrl = if (linked != null) {
            linked.baseUrl.trim().ifEmpty { OpenAiImageConfig.DEFAULT_BASE_URL }
        } else {
            cfg.baseUrl.trim().ifEmpty { OpenAiImageConfig.DEFAULT_BASE_URL }
        }
        return ImageGenRuntimeConfig(
            enabled = settings.enabled,
            backend = ImageGenBackend.OPENAI_COMPATIBLE,
            model = cfg.model.trim().ifEmpty { OpenAiImageConfig.DEFAULT_MODEL },
            baseUrl = baseUrl,
            apiKey = if (linked != null) linked.apiKey.trim() else standaloneKey,
            defaultAspectRatio = settings.defaultAspectRatio,
            defaultResolution = settings.defaultResolution,
            customHeaders = linked?.customHeaders.orEmpty(),
            openAiQuality = cfg.quality.trim().ifEmpty { "auto" },
        )
    }

    private fun resolveXai(
        settings: ImageGenSettings,
        credentials: ImageGenCredentials,
        allProviders: List<ProviderSetting>,
    ): ImageGenRuntimeConfig {
        val cfg = settings.xai
        val standaloneKey = credentials.xaiApiKey.trim()
        val useStandalone = cfg.linkedProviderId.trim() == ImageGenSettings.STANDALONE_LINK_ID || standaloneKey.isNotEmpty()
        val linked = if (useStandalone) null else {
            findLinkedProvider(cfg.linkedProviderId, allProviders) { providers ->
                providers.firstOrNull {
                    it.id == BuiltinProviders.XAI_ID &&
                        !ProviderAuthModes.isOAuth(it.authMode) &&
                        it.apiKey.isNotBlank()
                } ?: providers.firstOrNull {
                    ProviderSourceRegistry.resolve(it) == ProviderSourceTypes.XAI &&
                        !ProviderAuthModes.isOAuth(it.authMode) &&
                        it.apiKey.isNotBlank()
                }
            }
        }
        val baseUrl = if (linked != null) {
            linked.baseUrl.trim().ifEmpty { XaiImageConfig.DEFAULT_BASE_URL }
        } else {
            cfg.baseUrl.trim().ifEmpty { XaiImageConfig.DEFAULT_BASE_URL }
        }
        return ImageGenRuntimeConfig(
            enabled = settings.enabled,
            backend = ImageGenBackend.XAI,
            model = cfg.model.trim().ifEmpty { XaiImageConfig.DEFAULT_MODEL },
            baseUrl = baseUrl,
            apiKey = if (linked != null) linked.apiKey.trim() else standaloneKey,
            defaultAspectRatio = settings.defaultAspectRatio,
            defaultResolution = settings.defaultResolution,
            customHeaders = linked?.customHeaders.orEmpty(),
        )
    }

    private fun resolveDoubao(
        settings: ImageGenSettings,
        credentials: ImageGenCredentials,
        allProviders: List<ProviderSetting>,
    ): ImageGenRuntimeConfig {
        val cfg = settings.doubao
        val standaloneKey = credentials.doubaoApiKey.trim()
        val useStandalone = cfg.linkedProviderId.trim() == ImageGenSettings.STANDALONE_LINK_ID || standaloneKey.isNotEmpty()
        val linked = if (useStandalone) null else findLinkedProvider(cfg.linkedProviderId, allProviders) { null }
        val baseUrl = if (linked != null) {
            linked.baseUrl.trim().ifEmpty { DoubaoImageConfig.DEFAULT_BASE_URL }
        } else {
            cfg.baseUrl.trim().ifEmpty { DoubaoImageConfig.DEFAULT_BASE_URL }
        }
        return ImageGenRuntimeConfig(
            enabled = settings.enabled,
            backend = ImageGenBackend.DOUBAO,
            model = cfg.model.trim().ifEmpty { DoubaoImageConfig.DEFAULT_MODEL },
            baseUrl = baseUrl,
            apiKey = if (linked != null) linked.apiKey.trim() else standaloneKey,
            defaultAspectRatio = settings.defaultAspectRatio,
            defaultResolution = settings.defaultResolution,
            customHeaders = linked?.customHeaders.orEmpty(),
            watermark = cfg.watermark,
        )
    }

    private fun resolveQwen(
        settings: ImageGenSettings,
        credentials: ImageGenCredentials,
        allProviders: List<ProviderSetting>,
    ): ImageGenRuntimeConfig {
        val cfg = settings.qwen
        val standaloneKey = credentials.qwenApiKey.trim()
        val useStandalone = cfg.linkedProviderId.trim() == ImageGenSettings.STANDALONE_LINK_ID || standaloneKey.isNotEmpty()
        val linked = if (useStandalone) null else {
            findLinkedProvider(cfg.linkedProviderId, allProviders) { providers ->
                providers.firstOrNull {
                    it.id == BuiltinProviders.BAILIAN_ID && it.apiKey.isNotBlank()
                } ?: providers.firstOrNull {
                    ProviderSourceRegistry.resolve(it) == ProviderSourceTypes.BAILIAN && it.apiKey.isNotBlank()
                }
            }
        }
        // 独立模式按用户所选地域与自定义域名决定地址，绝不继承关联北京服务商地址。
        val baseUrl = if (linked != null) {
            normalizeDashScopeEndpoint(linked.baseUrl, cfg.defaultEndpoint())
        } else {
            normalizeDashScopeEndpoint(cfg.baseUrl, cfg.defaultEndpoint())
        }
        return ImageGenRuntimeConfig(
            enabled = settings.enabled,
            backend = ImageGenBackend.QWEN,
            model = cfg.model.trim().ifEmpty { QwenImageConfig.DEFAULT_MODEL },
            baseUrl = baseUrl,
            apiKey = if (linked != null) linked.apiKey.trim() else standaloneKey,
            defaultAspectRatio = settings.defaultAspectRatio,
            defaultResolution = settings.defaultResolution,
            customHeaders = linked?.customHeaders.orEmpty(),
            watermark = cfg.watermark,
            promptExtend = cfg.promptExtend,
        )
    }

    private fun resolveSiliconFlow(
        settings: ImageGenSettings,
        credentials: ImageGenCredentials,
        allProviders: List<ProviderSetting>,
    ): ImageGenRuntimeConfig {
        val cfg = settings.siliconFlow
        val standaloneKey = credentials.siliconFlowApiKey.trim()
        val useStandalone = cfg.linkedProviderId.trim() == ImageGenSettings.STANDALONE_LINK_ID || standaloneKey.isNotEmpty()
        val linked = if (useStandalone) null else {
            findLinkedProvider(cfg.linkedProviderId, allProviders) { providers ->
                providers.firstOrNull {
                    it.id == BuiltinProviders.SILICONFLOW_ID && it.apiKey.isNotBlank()
                } ?: providers.firstOrNull {
                    ProviderSourceRegistry.resolve(it) == ProviderSourceTypes.SILICONFLOW && it.apiKey.isNotBlank()
                }
            }
        }
        val baseUrl = if (linked != null) {
            linked.baseUrl.trim().ifEmpty { SiliconFlowImageConfig.DEFAULT_BASE_URL }
        } else {
            cfg.baseUrl.trim().ifEmpty { SiliconFlowImageConfig.DEFAULT_BASE_URL }
        }
        return ImageGenRuntimeConfig(
            enabled = settings.enabled,
            backend = ImageGenBackend.SILICONFLOW,
            model = cfg.model.trim().ifEmpty { SiliconFlowImageConfig.DEFAULT_MODEL },
            baseUrl = baseUrl,
            apiKey = if (linked != null) linked.apiKey.trim() else standaloneKey,
            defaultAspectRatio = settings.defaultAspectRatio,
            defaultResolution = settings.defaultResolution,
            customHeaders = linked?.customHeaders.orEmpty(),
        )
    }

    private fun findLinkedProvider(
        linkedProviderId: String,
        allProviders: List<ProviderSetting>,
        autoMatch: (List<ProviderSetting>) -> ProviderSetting?,
    ): ProviderSetting? {
        val trimmed = linkedProviderId.trim()
        if (trimmed == ImageGenSettings.STANDALONE_LINK_ID) return null
        if (trimmed.isNotEmpty()) {
            return allProviders.firstOrNull {
                it.id == trimmed && !ProviderAuthModes.isOAuth(it.authMode)
            }
        }
        return autoMatch(allProviders)
    }

    /** 校验带凭据的接口地址：公网必须使用 HTTPS，仅本机与局域网私网允许 HTTP。 */
    internal fun validateEndpointUrl(baseUrl: String): String? {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) {
            return AppStrings.get(R.string.imagegen_error_url_empty, "接口地址不能为空")
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return AppStrings.get(R.string.imagegen_error_url_invalid, "接口地址格式无效")
        val scheme = uri.scheme?.lowercase()
            ?: return AppStrings.get(R.string.imagegen_error_url_missing_scheme, "接口地址缺少协议头（https://）")
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() }
            ?: return AppStrings.get(R.string.imagegen_error_url_missing_host, "接口地址缺少有效主机名")
        if (scheme == "https") return null
        if (scheme == "http" && isLocalOrPrivateHost(host)) return null
        return AppStrings.get(
            R.string.imagegen_error_url_https_required,
            "携带 API Key 的公网接口必须使用 HTTPS 协议",
        )
    }

    private fun isLocalOrPrivateHost(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.endsWith(".local")) return true
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
    }

    /** 将阿里百炼 OpenAI 兼容端点规范化为 DashScope 原生接口根域名，保留用户专属业务空间域名。 */
    internal fun normalizeDashScopeEndpoint(raw: String, fallback: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return fallback.trimEnd('/')
        val withoutCompat = trimmed
            .removeSuffix("/compatible-mode/v1")
            .removeSuffix("/compatible-mode")
            .removeSuffix("/api/v1/services/aigc/multimodal-generation/generation")
            .removeSuffix("/api/v1")
            .trimEnd('/')
        return withoutCompat.ifEmpty { fallback.trimEnd('/') }
    }

    @Synchronized
    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }
}
