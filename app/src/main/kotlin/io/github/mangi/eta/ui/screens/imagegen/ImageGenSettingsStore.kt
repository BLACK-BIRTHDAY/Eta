package io.github.mangi.eta.ui.screens.imagegen

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.imagegen.GeneratedImageRecord
import io.github.mangi.eta.agent.imagegen.GeneratedImageStore
import io.github.mangi.eta.agent.imagegen.ImageGenClient
import io.github.mangi.eta.agent.imagegen.ImageGenException
import io.github.mangi.eta.agent.imagegen.ImageGenRequest
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.videogen.GeneratedVideoStore
import io.github.mangi.eta.data.model.GeminiVideoConfig
import io.github.mangi.eta.data.model.GflowMcpConfig
import io.github.mangi.eta.data.model.ImageGenAspectRatio
import io.github.mangi.eta.data.model.ImageGenBackend
import io.github.mangi.eta.data.model.ImageGenCredentials
import io.github.mangi.eta.data.model.ImageGenSettings
import io.github.mangi.eta.data.model.VideoGenAspectRatio
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenModelPreset
import io.github.mangi.eta.data.model.VideoGenModelPresets
import io.github.mangi.eta.data.model.VideoGenResolution
import io.github.mangi.eta.data.model.VideoGenSettings
import io.github.mangi.eta.data.provider.BuiltinProviders
import io.github.mangi.eta.data.repository.GflowConnectionTestResult
import io.github.mangi.eta.data.repository.ImageGenCredentialsUnavailable
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import io.github.mangi.eta.data.repository.LinkableGeminiVideoProvider
import io.github.mangi.eta.data.repository.LinkedImageProviderOption
import io.github.mangi.eta.data.repository.LinkedMcpServerOption
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ImageGenSettingsStore(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    var settings by mutableStateOf(ImageGenSettings())
        private set
    var videoSettings by mutableStateOf(VideoGenSettings())
        private set
    var credentials by mutableStateOf(ImageGenCredentials())
        private set
    var linkedProviders by mutableStateOf<Map<ImageGenBackend, List<LinkedImageProviderOption>>>(emptyMap())
        private set
    var linkableMcpServers by mutableStateOf<List<LinkedMcpServerOption>>(emptyList())
        private set
    var linkableGeminiVideoProviders by mutableStateOf<List<LinkableGeminiVideoProvider>>(emptyList())
        private set
    var autoMatchedMcpServerId by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var saving by mutableStateOf(false)
        private set
    var testing by mutableStateOf(false)
        private set
    var testingGflowConnection by mutableStateOf(false)
        private set
    var statusMessage by mutableStateOf<String?>(null)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set
    var testPreviewRecord by mutableStateOf<GeneratedImageRecord?>(null)
        private set
    var gflowTestResult by mutableStateOf<GflowConnectionTestResult?>(null)
        private set
    var galleryImageCount by mutableIntStateOf(0)
        private set
    var galleryVideoCount by mutableIntStateOf(0)
        private set
    var galleryCount by mutableIntStateOf(0)
        private set
    var galleryBytes by mutableLongStateOf(0L)
        private set

    private var activeTestController: AgentRunController? = null
    private var activeTestJob: Job? = null

    init {
        reload()
    }

    fun reload() {
        scope.launch {
            loading = true
            errorMessage = null
            try {
                settings = ImageGenSettingsRepository.settings()
                videoSettings = ImageGenSettingsRepository.loadVideoGenSettings()
                credentials = try {
                    ImageGenSettingsRepository.credentials(context)
                } catch (_: ImageGenCredentialsUnavailable) {
                    errorMessage = context.getString(R.string.imagegen_error_decrypt_failed)
                    ImageGenCredentials()
                }
                linkedProviders = ImageGenBackend.entries.associateWith { backend ->
                    ImageGenSettingsRepository.availableLinkedProviders(backend)
                }
                linkableMcpServers = ImageGenSettingsRepository.listLinkableMcpServers()
                linkableGeminiVideoProviders = ImageGenSettingsRepository.listLinkableGeminiVideoProviders()
                autoMatchedMcpServerId = runCatching {
                    ImageGenSettingsRepository.resolveVideoGenRuntimeConfig(
                        context = context,
                        videoSettingsOverride = VideoGenSettings(enabled = true),
                        imageSettingsOverride = settings.copy(
                            gflowMcp = settings.gflowMcp.copy(
                                linkedMcpServerId = "",
                                endpointUrl = "",
                            ),
                        ),
                        credentialsOverride = credentials.copy(gflowMcpBearerToken = ""),
                    ).linkedMcpServerId
                }.getOrNull()
                refreshGalleryStats()
            } finally {
                loading = false
            }
        }
    }

    fun refreshGalleryStats() {
        scope.launch {
            val stats = withContext(Dispatchers.IO) {
                val imgCount = GeneratedImageStore.listRecords(context).size
                val vidCount = GeneratedVideoStore.loadAll(context).size
                val totalBytes = GeneratedImageStore.totalStorageBytes(context) +
                    GeneratedVideoStore.totalStorageBytes(context)
                Triple(imgCount, vidCount, totalBytes)
            }
            galleryImageCount = stats.first
            galleryVideoCount = stats.second
            galleryCount = stats.first + stats.second
            galleryBytes = stats.third
        }
    }

    fun edit(next: ImageGenSettings) {
        val gflowChanged = next.gflowMcp != settings.gflowMcp
        settings = next
        statusMessage = null
        errorMessage = null
        if (gflowChanged) {
            gflowTestResult = null
        }
    }

    fun editVideo(next: VideoGenSettings) {
        videoSettings = next
        statusMessage = null
        errorMessage = null
    }

    fun editGflowMcp(transform: (GflowMcpConfig) -> GflowMcpConfig) {
        edit(settings.copy(gflowMcp = transform(settings.gflowMcp)))
    }

    fun editGeminiVideo(transform: (GeminiVideoConfig) -> GeminiVideoConfig) {
        editVideo(videoSettings.copy(gemini = transform(videoSettings.gemini)))
    }

    fun editCredentials(next: ImageGenCredentials) {
        val gflowTokenChanged = next.gflowMcpBearerToken != credentials.gflowMcpBearerToken
        credentials = next
        statusMessage = null
        errorMessage = null
        if (gflowTokenChanged) {
            gflowTestResult = null
        }
    }

    fun cancelActiveTest() {
        activeTestController?.cancel()
        activeTestController = null
        activeTestJob?.cancel()
        activeTestJob = null
        testing = false
        testingGflowConnection = false
    }

    fun resolvedLinkedProvider(backend: ImageGenBackend): LinkedImageProviderOption? {
        if (backend == ImageGenBackend.GFLOW_MCP) return null
        val options = linkedProviders[backend].orEmpty()
        val standaloneKey = currentApiKey(backend).trim()
        if (standaloneKey.isNotEmpty()) return null
        val selectedId = currentLinkId(backend).trim()
        if (selectedId == ImageGenSettings.STANDALONE_LINK_ID) return null
        if (selectedId.isNotEmpty()) {
            return options.firstOrNull { it.id == selectedId }
        }
        return options.firstOrNull { it.hasApiKey }
    }

    fun resolvedLinkedMcpServer(): LinkedMcpServerOption? {
        val cfg = settings.gflowMcp
        val linkId = cfg.linkedMcpServerId.trim()
        if (linkId == ImageGenSettings.STANDALONE_LINK_ID) return null
        if (linkId.isNotEmpty()) {
            return linkableMcpServers.firstOrNull { it.id == linkId }
        }
        if (cfg.endpointUrl.isNotBlank() || credentials.gflowMcpBearerToken.isNotBlank()) {
            return null
        }
        val autoId = autoMatchedMcpServerId
        if (!autoId.isNullOrBlank()) {
            return linkableMcpServers.firstOrNull { it.id == autoId }
        }
        return linkableMcpServers.firstOrNull { server ->
            server.name.contains("gflow", ignoreCase = true) ||
                server.url.contains("gflow", ignoreCase = true)
        }
    }

    fun autoMatchedGeminiVideoProvider(): LinkableGeminiVideoProvider? =
        linkableGeminiVideoProviders.firstOrNull {
            it.id == BuiltinProviders.GEMINI_ID && it.hasApiKey
        } ?: linkableGeminiVideoProviders.firstOrNull { it.hasApiKey }

    fun resolvedLinkedGeminiVideoProvider(): LinkableGeminiVideoProvider? {
        val linkId = videoSettings.gemini.linkedProviderId.trim()
        if (linkId == ImageGenSettings.STANDALONE_LINK_ID) return null
        if (linkId.isNotEmpty()) {
            return linkableGeminiVideoProviders.firstOrNull { it.id == linkId }
        }
        if (credentials.geminiVideoApiKey.trim().isNotEmpty()) {
            return null
        }
        return autoMatchedGeminiVideoProvider()
    }

    fun currentLinkId(backend: ImageGenBackend): String = when (backend) {
        ImageGenBackend.GEMINI -> settings.gemini.linkedProviderId
        ImageGenBackend.OPENAI_COMPATIBLE -> settings.openAi.linkedProviderId
        ImageGenBackend.XAI -> settings.xai.linkedProviderId
        ImageGenBackend.DOUBAO -> settings.doubao.linkedProviderId
        ImageGenBackend.QWEN -> settings.qwen.linkedProviderId
        ImageGenBackend.SILICONFLOW -> settings.siliconFlow.linkedProviderId
        ImageGenBackend.GFLOW_MCP -> settings.gflowMcp.linkedMcpServerId
    }

    fun currentApiKey(backend: ImageGenBackend): String = when (backend) {
        ImageGenBackend.GEMINI -> credentials.geminiApiKey
        ImageGenBackend.OPENAI_COMPATIBLE -> credentials.openAiApiKey
        ImageGenBackend.XAI -> credentials.xaiApiKey
        ImageGenBackend.DOUBAO -> credentials.doubaoApiKey
        ImageGenBackend.QWEN -> credentials.qwenApiKey
        ImageGenBackend.SILICONFLOW -> credentials.siliconFlowApiKey
        ImageGenBackend.GFLOW_MCP -> credentials.gflowMcpBearerToken
    }

    fun save() {
        if (saving) return
        val draftSettings = settings
        val draftVideoSettings = videoSettings
        val draftCredentials = credentials
        scope.launch {
            saving = true
            statusMessage = null
            errorMessage = null
            try {
                val resolvedImage = ImageGenSettingsRepository.resolveRuntimeConfig(
                    context = context,
                    settingsOverride = draftSettings,
                    credentialsOverride = draftCredentials,
                )
                val resolvedVideo = ImageGenSettingsRepository.resolveVideoGenRuntimeConfig(
                    context = context,
                    videoSettingsOverride = draftVideoSettings,
                    imageSettingsOverride = draftSettings,
                    credentialsOverride = draftCredentials,
                )
                val normalizedSettings = draftSettings.copy(
                    defaultResolution = resolvedImage.effectiveDefaultResolution,
                    gflowMcp = draftSettings.gflowMcp.copy(
                        maxCredits = draftSettings.gflowMcp.maxCredits.coerceIn(0, GflowMcpConfig.MAX_CREDITS_LIMIT),
                    ),
                )
                val normalizedVideoSettings = draftVideoSettings.copy(
                    defaultDurationSec = resolvedVideo.effectiveDefaultDurationSec,
                    defaultResolution = resolvedVideo.effectiveDefaultResolution,
                )
                if (draftSettings.enabled) {
                    if (draftSettings.backend != ImageGenBackend.GFLOW_MCP && resolvedImage.apiKey.isBlank()) {
                        errorMessage = context.getString(R.string.imagegen_error_enable_requires_api_key)
                        return@launch
                    }
                    if (resolvedImage.model.isBlank()) {
                        errorMessage = context.getString(R.string.imagegen_error_model_id_empty)
                        return@launch
                    }
                    if (draftSettings.backend == ImageGenBackend.GFLOW_MCP && resolvedImage.baseUrl.isBlank()) {
                        errorMessage = context.getString(R.string.gflow_error_endpoint_required)
                        return@launch
                    }
                    ImageGenSettingsRepository.validateEndpointUrl(resolvedImage.baseUrl)?.let { err ->
                        errorMessage = err
                        return@launch
                    }
                }
                if (draftVideoSettings.enabled) {
                    if (resolvedVideo.model.isBlank()) {
                        errorMessage = context.getString(R.string.gflow_error_video_model_empty)
                        return@launch
                    }
                    if (resolvedVideo.endpointUrl.isBlank()) {
                        errorMessage = context.getString(
                            if (draftVideoSettings.backend == VideoGenBackend.GEMINI) {
                                R.string.videogen_error_gemini_endpoint_required
                            } else {
                                R.string.gflow_error_endpoint_required
                            },
                        )
                        return@launch
                    }
                    ImageGenSettingsRepository.validateEndpointUrl(resolvedVideo.endpointUrl)?.let { err ->
                        errorMessage = err
                        return@launch
                    }
                    if (draftVideoSettings.backend == VideoGenBackend.GEMINI && resolvedVideo.apiKey.isBlank()) {
                        errorMessage = context.getString(R.string.videogen_error_gemini_requires_api_key)
                        return@launch
                    }
                }
                ImageGenSettingsRepository.saveCredentials(context, draftCredentials)
                ImageGenSettingsRepository.save(normalizedSettings)
                ImageGenSettingsRepository.saveVideoGenSettings(normalizedVideoSettings)
                settings = normalizedSettings
                videoSettings = normalizedVideoSettings
                statusMessage = context.getString(
                    when {
                        normalizedSettings.enabled && normalizedVideoSettings.enabled ->
                            R.string.gflow_status_saved_both
                        normalizedSettings.enabled ->
                            R.string.imagegen_status_saved_enabled
                        normalizedVideoSettings.enabled ->
                            R.string.gflow_status_saved_video_enabled
                        else ->
                            R.string.imagegen_status_saved
                    },
                )
            } catch (throwable: Throwable) {
                errorMessage = throwable.message ?: context.getString(R.string.imagegen_error_save_failed)
            } finally {
                saving = false
            }
        }
    }

    fun testGflowConnection() {
        if (testingGflowConnection || testing || saving) return
        val draftSettings = settings
        val draftCredentials = credentials
        val controller = AgentRunController()
        activeTestController = controller
        activeTestJob = scope.launch {
            testingGflowConnection = true
            gflowTestResult = null
            errorMessage = null
            statusMessage = null
            try {
                val result = ImageGenSettingsRepository.testGflowConnectionAndCredits(
                    context = context,
                    imageSettingsOverride = draftSettings,
                    credentialsOverride = draftCredentials,
                    runController = controller,
                )
                gflowTestResult = result
            } catch (_: AgentRunCancelledException) {
                // 页面离开或主动取消时不报错。
            } catch (_: CancellationException) {
                controller.cancel()
            } catch (throwable: Throwable) {
                gflowTestResult = GflowConnectionTestResult(
                    ok = false,
                    authenticated = false,
                    message = throwable.message ?: context.getString(
                        R.string.imagegen_error_test_failed,
                        throwable.javaClass.simpleName,
                    ),
                )
            } finally {
                if (activeTestController === controller) {
                    activeTestController = null
                }
                testingGflowConnection = false
            }
        }
    }

    fun testGenerate() {
        if (testing || testingGflowConnection) return
        val draftSettings = settings.copy(enabled = true)
        val draftCredentials = credentials
        val controller = AgentRunController()
        activeTestController = controller
        activeTestJob = scope.launch {
            testing = true
            statusMessage = null
            errorMessage = null
            testPreviewRecord = null
            try {
                val resolved = ImageGenSettingsRepository.resolveRuntimeConfig(
                    context = context,
                    settingsOverride = draftSettings,
                    credentialsOverride = draftCredentials,
                )
                if (resolved.backend != ImageGenBackend.GFLOW_MCP && resolved.apiKey.isBlank()) {
                    errorMessage = context.getString(R.string.imagegen_error_test_requires_api_key)
                    return@launch
                }
                if (resolved.backend == ImageGenBackend.GFLOW_MCP && resolved.baseUrl.isBlank()) {
                    errorMessage = context.getString(R.string.gflow_error_endpoint_required)
                    return@launch
                }
                ImageGenSettingsRepository.validateEndpointUrl(resolved.baseUrl)?.let { err ->
                    errorMessage = err
                    return@launch
                }
                val record = withContext(Dispatchers.IO) {
                    val outputs = ImageGenClient.generate(
                        config = resolved,
                        request = ImageGenRequest(
                            prompt = "A cute minimal flat illustration of a happy orange cat wearing a blue scarf, clean white background",
                            aspectRatio = ImageGenAspectRatio.RATIO_1_1,
                            // 使用与聊天一致的有效默认分辨率，避免试画掩盖高分辨率配置不兼容问题。
                            resolution = resolved.effectiveDefaultResolution,
                            count = 1,
                        ),
                        runController = controller,
                    )
                    controller.throwIfCancelled()
                    val first = outputs.first()
                    GeneratedImageStore.saveGeneratedImage(
                        context = context,
                        bytes = first.bytes,
                        mimeType = first.mimeType,
                        prompt = context.getString(R.string.imagegen_test_saved_prompt),
                        model = resolved.model,
                        backend = resolved.backend.wireValue,
                        remoteMediaId = first.remoteMediaId,
                        remoteProjectId = first.remoteProjectId,
                        remotePath = first.remotePath,
                    )
                }
                testPreviewRecord = record
                statusMessage = context.getString(R.string.imagegen_status_test_success, record.width, record.height)
                refreshGalleryStats()
            } catch (_: AgentRunCancelledException) {
                // 页面离开或主动取消时不报错。
            } catch (_: CancellationException) {
                controller.cancel()
            } catch (e: ImageGenException) {
                errorMessage = e.message
            } catch (throwable: Throwable) {
                errorMessage = context.getString(
                    R.string.imagegen_error_test_failed,
                    throwable.javaClass.simpleName,
                )
            } finally {
                if (activeTestController === controller) {
                    activeTestController = null
                }
                testing = false
            }
        }
    }
}

@Composable
internal fun ImageGenBackend.displayName(): String = stringResource(
    when (this) {
        ImageGenBackend.GEMINI -> R.string.imagegen_backend_gemini
        ImageGenBackend.OPENAI_COMPATIBLE -> R.string.imagegen_backend_openai
        ImageGenBackend.XAI -> R.string.imagegen_backend_xai
        ImageGenBackend.DOUBAO -> R.string.imagegen_backend_doubao
        ImageGenBackend.QWEN -> R.string.imagegen_backend_qwen
        ImageGenBackend.SILICONFLOW -> R.string.imagegen_backend_siliconflow
        ImageGenBackend.GFLOW_MCP -> R.string.imagegen_backend_gflow_mcp
    },
)

@Composable
internal fun ImageGenBackend.shortName(): String = stringResource(
    when (this) {
        ImageGenBackend.GEMINI -> R.string.imagegen_backend_short_gemini
        ImageGenBackend.OPENAI_COMPATIBLE -> R.string.imagegen_backend_short_openai
        ImageGenBackend.XAI -> R.string.imagegen_backend_short_xai
        ImageGenBackend.DOUBAO -> R.string.imagegen_backend_short_doubao
        ImageGenBackend.QWEN -> R.string.imagegen_backend_short_qwen
        ImageGenBackend.SILICONFLOW -> R.string.imagegen_backend_short_siliconflow
        ImageGenBackend.GFLOW_MCP -> R.string.imagegen_backend_short_gflow_mcp
    },
)

@Composable
internal fun VideoGenBackend.displayName(): String = stringResource(
    when (this) {
        VideoGenBackend.GFLOW_MCP -> R.string.videogen_backend_gflow_mcp
        VideoGenBackend.GEMINI -> R.string.videogen_backend_gemini
    },
)

@Composable
internal fun VideoGenAspectRatio.displayName(): String = stringResource(
    when (this) {
        VideoGenAspectRatio.LANDSCAPE_16_9 -> R.string.videogen_aspect_ratio_16_9
        VideoGenAspectRatio.PORTRAIT_9_16 -> R.string.videogen_aspect_ratio_9_16
    },
)

@Composable
internal fun VideoGenResolution.displayName(): String = stringResource(
    when (this) {
        VideoGenResolution.P360 -> R.string.videogen_resolution_360p
        VideoGenResolution.P720 -> R.string.videogen_resolution_720p
        VideoGenResolution.P1080 -> R.string.videogen_resolution_1080p
        VideoGenResolution.P4K -> R.string.videogen_resolution_4k
    },
)

internal fun mergeGeminiVideoPresets(
    linkedProvider: LinkableGeminiVideoProvider?,
    builtinPresets: List<VideoGenModelPreset> = VideoGenModelPresets.GEMINI,
): List<VideoGenModelPreset> {
    val seen = LinkedHashSet<String>()
    return buildList {
        linkedProvider?.videoModels.orEmpty().forEach { preset ->
            val key = preset.id.trim().lowercase()
            if (key.isNotEmpty() && seen.add(key)) {
                add(preset)
            }
        }
        builtinPresets.forEach { preset ->
            val key = preset.id.trim().lowercase()
            if (key.isNotEmpty() && seen.add(key)) {
                add(preset)
            }
        }
    }
}

internal fun resolveGeminiVideoModelForProvider(
    currentModel: String,
    targetProvider: LinkableGeminiVideoProvider?,
): String {
    val trimmed = currentModel.trim()
    val discovered = targetProvider?.videoModels.orEmpty()
    if (trimmed.isEmpty()) {
        return discovered.firstOrNull()?.id ?: GeminiVideoConfig.DEFAULT_MODEL
    }
    if (discovered.isNotEmpty()) {
        discovered.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }?.let { return it.id }
        return discovered.first().id
    }
    val isGflowPreset = VideoGenModelPresets.GFLOW_MCP.any { it.id.equals(trimmed, ignoreCase = true) }
    return if (!isGflowPreset) trimmed else GeminiVideoConfig.DEFAULT_MODEL
}

internal fun formatImageStorageSize(bytes: Long): String = when {
    bytes <= 0L -> "0 B"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
