package io.github.mangi.eta.ui.screens.imagegen

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.imagegen.ImageGenModelCapability
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.GflowMcpConfig
import io.github.mangi.eta.data.model.ImageGenAspectRatio
import io.github.mangi.eta.data.model.ImageGenBackend
import io.github.mangi.eta.data.model.ImageGenModelPresets
import io.github.mangi.eta.data.model.ImageGenResolution
import io.github.mangi.eta.data.model.ImageGenSettings
import io.github.mangi.eta.data.model.SpeechRegion
import io.github.mangi.eta.data.model.VideoGenAspectRatio
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenModelPresets
import io.github.mangi.eta.data.repository.GflowConnectionTestResult
import io.github.mangi.eta.ui.components.DecimalDigits
import io.github.mangi.eta.ui.components.GlassSpinnerPreference
import io.github.mangi.eta.ui.components.LocalChatImagePreviewer
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SecureTextField
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.StatusWarning
import io.github.mangi.eta.ui.components.chat.rememberChatImageBitmap
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.rememberDraftTextFieldState
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ImageGenSettingsScreen(
    onBack: () -> Unit,
    onOpenGallery: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { ImageGenSettingsStore(context, scope) }
    val previewer = LocalChatImagePreviewer.current

    LaunchedEffect(Unit) {
        store.refreshGalleryStats()
    }
    DisposableEffect(store) {
        onDispose { store.cancelActiveTest() }
    }

    val settings = store.settings
    val videoSettings = store.videoSettings
    val backend = settings.backend
    var apiKeyVisible by remember(backend) { mutableStateOf(false) }
    var gflowTokenVisible by remember { mutableStateOf(false) }
    var geminiVideoApiKeyVisible by remember { mutableStateOf(false) }
    val backendList = ImageGenBackend.entries
    val ratioList = ImageGenAspectRatio.entries
    val presets = ImageGenModelPresets.forBackend(backend)
    val linkedOptions = store.linkedProviders[backend].orEmpty()
    val resolvedLink = store.resolvedLinkedProvider(backend)

    val currentLinkId = store.currentLinkId(backend)
    val currentApiKey = store.currentApiKey(backend)
    val usingLinkedProvider = backend != ImageGenBackend.GFLOW_MCP &&
        resolvedLink != null && resolvedLink.hasApiKey && currentApiKey.isBlank()

    val linkChoiceIds = remember(linkedOptions, backend) {
        buildList {
            if (backend != ImageGenBackend.DOUBAO) add("")
            linkedOptions.forEach { add(it.id) }
            add(ImageGenSettings.STANDALONE_LINK_ID)
        }
    }
    val linkChoiceLabels = buildList {
        if (backend != ImageGenBackend.DOUBAO) add(stringResource(R.string.imagegen_link_auto_match))
        linkedOptions.forEach { opt ->
            add(
                if (opt.hasApiKey) {
                    opt.name
                } else {
                    stringResource(R.string.imagegen_link_provider_no_key, opt.name)
                },
            )
        }
        add(stringResource(R.string.imagegen_link_standalone))
    }
    val selectedLinkIndex = linkChoiceIds.indexOf(currentLinkId).let { if (it >= 0) it else 0 }

    val onSelectLink: (Int) -> Unit = { idx ->
        val id = linkChoiceIds.getOrElse(idx) { ImageGenSettings.STANDALONE_LINK_ID }
        // 切换回关联服务商时清掉独立 Key 避免覆盖关联状态；切到独立模式保留已填 Key。
        if (id != ImageGenSettings.STANDALONE_LINK_ID) {
            val c = store.credentials
            store.editCredentials(
                when (backend) {
                    ImageGenBackend.GEMINI -> c.copy(geminiApiKey = "")
                    ImageGenBackend.OPENAI_COMPATIBLE -> c.copy(openAiApiKey = "")
                    ImageGenBackend.XAI -> c.copy(xaiApiKey = "")
                    ImageGenBackend.DOUBAO -> c.copy(doubaoApiKey = "")
                    ImageGenBackend.QWEN -> c.copy(qwenApiKey = "")
                    ImageGenBackend.SILICONFLOW -> c.copy(siliconFlowApiKey = "")
                    ImageGenBackend.GFLOW_MCP -> c
                },
            )
        }
        when (backend) {
            ImageGenBackend.GEMINI -> store.edit(settings.copy(gemini = settings.gemini.copy(linkedProviderId = id)))
            ImageGenBackend.OPENAI_COMPATIBLE -> store.edit(settings.copy(openAi = settings.openAi.copy(linkedProviderId = id)))
            ImageGenBackend.XAI -> store.edit(settings.copy(xai = settings.xai.copy(linkedProviderId = id)))
            ImageGenBackend.DOUBAO -> store.edit(settings.copy(doubao = settings.doubao.copy(linkedProviderId = id)))
            ImageGenBackend.QWEN -> store.edit(settings.copy(qwen = settings.qwen.copy(linkedProviderId = id)))
            ImageGenBackend.SILICONFLOW -> store.edit(settings.copy(siliconFlow = settings.siliconFlow.copy(linkedProviderId = id)))
            ImageGenBackend.GFLOW_MCP -> Unit
        }
    }

    val currentModel = when (backend) {
        ImageGenBackend.GEMINI -> settings.gemini.model
        ImageGenBackend.OPENAI_COMPATIBLE -> settings.openAi.model
        ImageGenBackend.XAI -> settings.xai.model
        ImageGenBackend.DOUBAO -> settings.doubao.model
        ImageGenBackend.QWEN -> settings.qwen.model
        ImageGenBackend.SILICONFLOW -> settings.siliconFlow.model
        ImageGenBackend.GFLOW_MCP -> settings.gflowMcp.imageModel
    }
    val effectiveBaseUrlForCapability = when {
        usingLinkedProvider -> resolvedLink.baseUrl
        backend == ImageGenBackend.OPENAI_COMPATIBLE -> settings.openAi.baseUrl
        else -> ""
    }
    val capability = remember(backend, currentModel, effectiveBaseUrlForCapability) {
        ImageGenModelCapability.resolve(backend, currentModel, effectiveBaseUrlForCapability)
    }
    val supportedResolutions = capability.supportedResolutions
    val effectiveResolution = capability.clampResolution(settings.defaultResolution)
    val resolutionOptionLabels = if (capability.resolutionIsQualityTier) {
        supportedResolutions.map { res ->
            when (res) {
                ImageGenResolution.R_1K -> stringResource(R.string.imagegen_quality_standard_auto)
                else -> stringResource(R.string.imagegen_quality_high)
            }
        }
    } else {
        supportedResolutions.map { stringResource(it.displayLabelRes) }
    }

    val onModelChange: (String) -> Unit = { value ->
        val nextCap = ImageGenModelCapability.resolve(backend, value, effectiveBaseUrlForCapability)
        val clampedRes = nextCap.clampResolution(settings.defaultResolution)
        val updated = when (backend) {
            ImageGenBackend.GEMINI -> settings.copy(gemini = settings.gemini.copy(model = value))
            ImageGenBackend.OPENAI_COMPATIBLE -> settings.copy(openAi = settings.openAi.copy(model = value))
            ImageGenBackend.XAI -> settings.copy(xai = settings.xai.copy(model = value))
            ImageGenBackend.DOUBAO -> settings.copy(doubao = settings.doubao.copy(model = value))
            ImageGenBackend.QWEN -> settings.copy(qwen = settings.qwen.copy(model = value))
            ImageGenBackend.SILICONFLOW -> settings.copy(siliconFlow = settings.siliconFlow.copy(model = value))
            ImageGenBackend.GFLOW_MCP -> settings.copy(gflowMcp = settings.gflowMcp.copy(imageModel = value))
        }.copy(defaultResolution = clampedRes)
        store.edit(updated)
    }

    val onApiKeyChange: (String) -> Unit = { value ->
        val c = store.credentials
        store.editCredentials(
            when (backend) {
                ImageGenBackend.GEMINI -> c.copy(geminiApiKey = value)
                ImageGenBackend.OPENAI_COMPATIBLE -> c.copy(openAiApiKey = value)
                ImageGenBackend.XAI -> c.copy(xaiApiKey = value)
                ImageGenBackend.DOUBAO -> c.copy(doubaoApiKey = value)
                ImageGenBackend.QWEN -> c.copy(qwenApiKey = value)
                ImageGenBackend.SILICONFLOW -> c.copy(siliconFlowApiKey = value)
                ImageGenBackend.GFLOW_MCP -> c.copy(gflowMcpBearerToken = value)
            },
        )
    }

    val modelField = key(backend) { rememberDraftTextFieldState(currentModel, onModelChange) }
    val apiKeyField = key(backend) { rememberDraftTextFieldState(currentApiKey, onApiKeyChange) }

    val presetLabels = presets.map { preset ->
        val label = preset.labelRes?.let { stringResource(it) } ?: preset.rawLabel
        "$label (${preset.id})"
    } + stringResource(R.string.imagegen_preset_custom_model)
    val selectedPresetIndex = remember(presets, currentModel) {
        presets.indexOfFirst { it.id == currentModel.trim() }.let { if (it >= 0) it else presets.size }
    }
    val onSelectPreset: (Int) -> Unit = { idx ->
        presets.getOrNull(idx)?.let { onModelChange(it.id) }
    }

    // 视频生成状态与模型能力
    val videoBackend = videoSettings.backend
    val videoBackendList = VideoGenBackend.entries
    val videoAspectList = VideoGenAspectRatio.entries
    val geminiVideoProviders = store.linkableGeminiVideoProviders
    val autoMatchedGeminiVideoProvider = store.autoMatchedGeminiVideoProvider()
    val resolvedGeminiVideoProvider = store.resolvedLinkedGeminiVideoProvider()
    val geminiVideoLinkChoiceIds = remember(geminiVideoProviders) {
        buildList {
            add("")
            geminiVideoProviders.forEach { add(it.id) }
            add(ImageGenSettings.STANDALONE_LINK_ID)
        }
    }
    val geminiVideoLinkChoiceItems = buildList {
        val autoText = if (autoMatchedGeminiVideoProvider != null) {
            stringResource(R.string.videogen_gemini_link_auto_match_found, autoMatchedGeminiVideoProvider.name)
        } else {
            stringResource(R.string.videogen_gemini_link_auto_match)
        }
        val autoSummary = autoMatchedGeminiVideoProvider?.let { provider ->
            val effectiveUrl = provider.baseUrl.ifBlank { GeminiProviderSetting.DEFAULT_BASE_URL }
            val modeLabel = geminiEndpointModeDisplayName(provider.endpointMode)
            "$effectiveUrl · $modeLabel"
        }
        add(DropdownItem(text = autoText, summary = autoSummary))
        geminiVideoProviders.forEach { provider ->
            val effectiveUrl = provider.baseUrl.ifBlank { GeminiProviderSetting.DEFAULT_BASE_URL }
            val modeLabel = geminiEndpointModeDisplayName(provider.endpointMode)
            val keyStatus = stringResource(
                if (provider.hasApiKey) {
                    R.string.videogen_gemini_linked_key_present
                } else {
                    R.string.videogen_gemini_linked_key_absent
                },
            )
            add(
                DropdownItem(
                    text = if (provider.hasApiKey) {
                        provider.name
                    } else {
                        stringResource(R.string.imagegen_link_provider_no_key, provider.name)
                    },
                    summary = "$effectiveUrl · $modeLabel · $keyStatus",
                ),
            )
        }
        add(
            DropdownItem(
                text = stringResource(R.string.videogen_gemini_link_standalone),
                summary = stringResource(R.string.videogen_gemini_link_standalone_summary),
            ),
        )
    }
    val currentGeminiVideoLinkId = videoSettings.gemini.linkedProviderId.trim()
    val effectiveGeminiVideoLinkSelectionId = when {
        currentGeminiVideoLinkId == ImageGenSettings.STANDALONE_LINK_ID -> ImageGenSettings.STANDALONE_LINK_ID
        currentGeminiVideoLinkId.isNotEmpty() && currentGeminiVideoLinkId in geminiVideoLinkChoiceIds -> currentGeminiVideoLinkId
        currentGeminiVideoLinkId.isNotEmpty() -> ImageGenSettings.STANDALONE_LINK_ID
        resolvedGeminiVideoProvider == null && store.credentials.geminiVideoApiKey.isNotBlank() ->
            ImageGenSettings.STANDALONE_LINK_ID
        else -> ""
    }
    val selectedGeminiVideoLinkIndex = geminiVideoLinkChoiceIds
        .indexOf(effectiveGeminiVideoLinkSelectionId)
        .coerceAtLeast(0)
    val onSelectGeminiVideoLink: (Int) -> Unit = { idx ->
        val id = geminiVideoLinkChoiceIds.getOrElse(idx) { ImageGenSettings.STANDALONE_LINK_ID }
        // 切回自动匹配时清掉独立 Key 避免覆盖自动匹配；显式关联或切回独立模式保留独立 Key。
        if (id == "") {
            store.editCredentials(store.credentials.copy(geminiVideoApiKey = ""))
        }
        val targetProvider = when (id) {
            ImageGenSettings.STANDALONE_LINK_ID -> null
            "" -> autoMatchedGeminiVideoProvider
            else -> geminiVideoProviders.firstOrNull { it.id == id }
        }
        val nextModel = resolveGeminiVideoModelForProvider(videoSettings.gemini.model, targetProvider)
        val nextCap = targetProvider?.videoModels
            ?.firstOrNull { it.id.equals(nextModel, ignoreCase = true) }
            ?: VideoGenModelPresets.resolveCapability(VideoGenBackend.GEMINI, nextModel)
        store.editVideo(
            videoSettings.copy(
                gemini = videoSettings.gemini.copy(
                    linkedProviderId = id,
                    model = nextModel,
                ),
                defaultDurationSec = nextCap.clampDuration(videoSettings.defaultDurationSec),
                defaultResolution = nextCap.clampResolution(videoSettings.defaultResolution),
            ),
        )
    }
    val geminiVideoBaseUrlField = rememberDraftTextFieldState(videoSettings.gemini.baseUrl) { url ->
        store.editGeminiVideo {
            it.copy(
                linkedProviderId = if (it.linkedProviderId.isBlank()) ImageGenSettings.STANDALONE_LINK_ID else it.linkedProviderId,
                baseUrl = url,
            )
        }
    }
    val geminiVideoApiKeyField = rememberDraftTextFieldState(store.credentials.geminiVideoApiKey) { key ->
        store.editCredentials(store.credentials.copy(geminiVideoApiKey = key))
        if (key.isNotBlank() && videoSettings.gemini.linkedProviderId.isBlank()) {
            store.editGeminiVideo { it.copy(linkedProviderId = ImageGenSettings.STANDALONE_LINK_ID) }
        }
    }

    val videoPresets = remember(videoBackend, resolvedGeminiVideoProvider) {
        when (videoBackend) {
            VideoGenBackend.GFLOW_MCP -> VideoGenModelPresets.GFLOW_MCP
            VideoGenBackend.GEMINI -> mergeGeminiVideoPresets(resolvedGeminiVideoProvider)
        }
    }
    val currentVideoModel = when (videoBackend) {
        VideoGenBackend.GFLOW_MCP -> settings.gflowMcp.videoModel
        VideoGenBackend.GEMINI -> videoSettings.gemini.model
    }
    val videoCapability = remember(videoBackend, currentVideoModel, videoPresets) {
        val trimmed = currentVideoModel.trim()
        videoPresets.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }
            ?: VideoGenModelPresets.resolveCapability(videoBackend, currentVideoModel)
    }
    val effectiveVideoDuration = videoCapability.clampDuration(videoSettings.defaultDurationSec)
    val effectiveVideoResolution = videoCapability.clampResolution(videoSettings.defaultResolution)
    val onVideoModelChange: (String) -> Unit = { value ->
        val nextCap = VideoGenModelPresets.resolveCapability(videoBackend, value)
        when (videoBackend) {
            VideoGenBackend.GFLOW_MCP -> {
                store.editGflowMcp { it.copy(videoModel = value) }
                store.editVideo(
                    videoSettings.copy(
                        defaultDurationSec = nextCap.clampDuration(videoSettings.defaultDurationSec),
                        defaultResolution = nextCap.clampResolution(videoSettings.defaultResolution),
                    ),
                )
            }
            VideoGenBackend.GEMINI -> {
                store.editVideo(
                    videoSettings.copy(
                        gemini = videoSettings.gemini.copy(model = value),
                        defaultDurationSec = nextCap.clampDuration(videoSettings.defaultDurationSec),
                        defaultResolution = nextCap.clampResolution(videoSettings.defaultResolution),
                    ),
                )
            }
        }
    }
    val videoModelField = key(videoBackend) {
        rememberDraftTextFieldState(currentVideoModel, onVideoModelChange)
    }
    val videoPresetLabels = videoPresets.map { preset ->
        if (preset.label.equals(preset.id, ignoreCase = true)) {
            preset.id
        } else {
            "${preset.label} (${preset.id})"
        }
    } + stringResource(R.string.imagegen_preset_custom_model)
    val selectedVideoPresetIndex = remember(videoPresets, currentVideoModel) {
        val trimmed = currentVideoModel.trim()
        videoPresets.indexOfFirst { it.id.equals(trimmed, ignoreCase = true) }
            .let { if (it >= 0) it else videoPresets.size }
    }
    val onSelectVideoPreset: (Int) -> Unit = { idx ->
        videoPresets.getOrNull(idx)?.let { preset ->
            when (videoBackend) {
                VideoGenBackend.GFLOW_MCP -> {
                    store.editGflowMcp { it.copy(videoModel = preset.id) }
                    store.editVideo(
                        videoSettings.copy(
                            defaultDurationSec = preset.clampDuration(videoSettings.defaultDurationSec),
                            defaultResolution = preset.clampResolution(videoSettings.defaultResolution),
                        ),
                    )
                }
                VideoGenBackend.GEMINI -> {
                    store.editVideo(
                        videoSettings.copy(
                            gemini = videoSettings.gemini.copy(model = preset.id),
                            defaultDurationSec = preset.clampDuration(videoSettings.defaultDurationSec),
                            defaultResolution = preset.clampResolution(videoSettings.defaultResolution),
                        ),
                    )
                }
            }
        }
    }
    val onSelectVideoBackend: (Int) -> Unit = { idx ->
        val nextBackend = videoBackendList[idx]
        when (nextBackend) {
            VideoGenBackend.GFLOW_MCP -> {
                val nextModel = settings.gflowMcp.videoModel.trim().ifEmpty { GflowMcpConfig.DEFAULT_VIDEO_MODEL }
                if (settings.gflowMcp.videoModel.isBlank()) {
                    store.editGflowMcp { it.copy(videoModel = nextModel) }
                }
                val nextCap = VideoGenModelPresets.resolveCapability(VideoGenBackend.GFLOW_MCP, nextModel)
                store.editVideo(
                    videoSettings.copy(
                        backend = VideoGenBackend.GFLOW_MCP,
                        defaultDurationSec = nextCap.clampDuration(videoSettings.defaultDurationSec),
                        defaultResolution = nextCap.clampResolution(videoSettings.defaultResolution),
                    ),
                )
            }
            VideoGenBackend.GEMINI -> {
                val nextModel = resolveGeminiVideoModelForProvider(
                    currentModel = videoSettings.gemini.model,
                    targetProvider = resolvedGeminiVideoProvider,
                )
                val nextCap = resolvedGeminiVideoProvider?.videoModels
                    ?.firstOrNull { it.id.equals(nextModel, ignoreCase = true) }
                    ?: VideoGenModelPresets.resolveCapability(VideoGenBackend.GEMINI, nextModel)
                store.editVideo(
                    videoSettings.copy(
                        backend = VideoGenBackend.GEMINI,
                        gemini = videoSettings.gemini.copy(model = nextModel),
                        defaultDurationSec = nextCap.clampDuration(videoSettings.defaultDurationSec),
                        defaultResolution = nextCap.clampResolution(videoSettings.defaultResolution),
                    ),
                )
            }
        }
    }

    // 共享 GFLOW MCP 连接卡片状态
    val showGflowConnectionCard = backend == ImageGenBackend.GFLOW_MCP ||
        (videoSettings.enabled && videoSettings.backend == VideoGenBackend.GFLOW_MCP)
    val mcpServers = store.linkableMcpServers
    val resolvedMcpServer = store.resolvedLinkedMcpServer()
    val gflowLinkChoiceIds = remember(mcpServers) {
        buildList {
            if (mcpServers.isNotEmpty()) add("")
            mcpServers.forEach { add(it.id) }
            add(ImageGenSettings.STANDALONE_LINK_ID)
        }
    }
    val gflowLinkChoiceLabels = buildList {
        if (mcpServers.isNotEmpty()) add(stringResource(R.string.gflow_link_auto_match))
        mcpServers.forEach { srv ->
            add(
                if (srv.enabled) srv.name
                else stringResource(R.string.gflow_link_server_disabled, srv.name),
            )
        }
        add(stringResource(R.string.gflow_link_standalone))
    }
    val currentGflowLinkId = settings.gflowMcp.linkedMcpServerId.trim()
    val effectiveGflowSelectionId = when {
        currentGflowLinkId == ImageGenSettings.STANDALONE_LINK_ID -> ImageGenSettings.STANDALONE_LINK_ID
        currentGflowLinkId.isNotEmpty() && currentGflowLinkId in gflowLinkChoiceIds -> currentGflowLinkId
        resolvedMcpServer == null && (settings.gflowMcp.endpointUrl.isNotBlank() || store.credentials.gflowMcpBearerToken.isNotBlank()) ->
            ImageGenSettings.STANDALONE_LINK_ID
        mcpServers.isEmpty() -> ImageGenSettings.STANDALONE_LINK_ID
        else -> ""
    }
    val selectedGflowLinkIndex = gflowLinkChoiceIds.indexOf(effectiveGflowSelectionId).coerceAtLeast(0)
    val onSelectGflowLink: (Int) -> Unit = { idx ->
        val id = gflowLinkChoiceIds.getOrElse(idx) { ImageGenSettings.STANDALONE_LINK_ID }
        if (id == "") {
            // 切回自动匹配时清掉独立地址与 Token，让仓库自动匹配已配置的 GFLOW MCP 服务器。
            store.editCredentials(store.credentials.copy(gflowMcpBearerToken = ""))
            store.editGflowMcp { it.copy(linkedMcpServerId = "", endpointUrl = "") }
        } else {
            store.editGflowMcp { it.copy(linkedMcpServerId = id) }
        }
    }
    val gflowEndpointField = rememberDraftTextFieldState(settings.gflowMcp.endpointUrl) { url ->
        store.editGflowMcp {
            it.copy(
                linkedMcpServerId = if (it.linkedMcpServerId.isBlank()) ImageGenSettings.STANDALONE_LINK_ID else it.linkedMcpServerId,
                endpointUrl = url,
            )
        }
    }
    val gflowTokenField = rememberDraftTextFieldState(store.credentials.gflowMcpBearerToken) { token ->
        store.editCredentials(store.credentials.copy(gflowMcpBearerToken = token))
    }
    val gflowProfileField = rememberDraftTextFieldState(settings.gflowMcp.profile) { profile ->
        store.editGflowMcp { it.copy(profile = profile) }
    }
    var maxCreditsDraft by remember(store.loading) {
        mutableStateOf(settings.gflowMcp.maxCredits.toString())
    }
    val gflowMaxCreditsField = key(store.loading) {
        rememberDraftTextFieldState(maxCreditsDraft) { raw ->
            maxCreditsDraft = raw
            val parsed = raw.trim().toIntOrNull()?.coerceIn(0, GflowMcpConfig.MAX_CREDITS_LIMIT) ?: 0
            if (parsed != settings.gflowMcp.maxCredits) {
                store.editGflowMcp { it.copy(maxCredits = parsed) }
            }
        }
    }

    val gallerySummary = if (store.galleryCount > 0) {
        stringResource(
            R.string.media_gallery_summary_counts,
            store.galleryImageCount,
            store.galleryVideoCount,
            formatImageStorageSize(store.galleryBytes),
        )
    } else {
        stringResource(R.string.media_gallery_summary_empty)
    }

    ScaffoldPage(
        title = stringResource(R.string.image_gen_settings_title),
        onBack = onBack,
        modifier = Modifier.imePadding(),
    ) {
        if (store.loading) {
            item(key = "loading") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    InfiniteProgressIndicator()
                }
            }
            return@ScaffoldPage
        }

        item(key = "enable_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(top = 6.dp, bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.imagegen_enable_title),
                    checked = settings.enabled,
                    onCheckedChange = { store.edit(settings.copy(enabled = it)) },
                )
            }
        }

        item(key = "backend_section") {
            SmallTitle(text = stringResource(R.string.imagegen_section_service))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                GlassDropdownPreference(
                    title = stringResource(R.string.imagegen_provider_channel),
                    items = backendList.map { it.displayName() },
                    selectedIndex = backendList.indexOf(backend).coerceAtLeast(0),
                    onSelectedIndexChange = { idx ->
                        val nextBackend = backendList[idx]
                        val nextModel = when (nextBackend) {
                            ImageGenBackend.GEMINI -> settings.gemini.model
                            ImageGenBackend.OPENAI_COMPATIBLE -> settings.openAi.model
                            ImageGenBackend.XAI -> settings.xai.model
                            ImageGenBackend.DOUBAO -> settings.doubao.model
                            ImageGenBackend.QWEN -> settings.qwen.model
                            ImageGenBackend.SILICONFLOW -> settings.siliconFlow.model
                            ImageGenBackend.GFLOW_MCP -> settings.gflowMcp.imageModel
                        }
                        val nextCap = ImageGenModelCapability.resolve(nextBackend, nextModel)
                        store.edit(
                            settings.copy(
                                backend = nextBackend,
                                defaultResolution = nextCap.clampResolution(settings.defaultResolution),
                            ),
                        )
                    },
                    backdrop = currentGlassOverlayBackdrop(),
                )
                if (backend != ImageGenBackend.GFLOW_MCP) {
                    GlassDropdownPreference(
                        title = stringResource(R.string.imagegen_credential_source),
                        items = linkChoiceLabels,
                        selectedIndex = selectedLinkIndex,
                        onSelectedIndexChange = onSelectLink,
                        backdrop = currentGlassOverlayBackdrop(),
                    )
                }
                GlassDropdownPreference(
                    title = stringResource(R.string.imagegen_model_presets),
                    items = presetLabels,
                    selectedIndex = selectedPresetIndex,
                    onSelectedIndexChange = onSelectPreset,
                    backdrop = currentGlassOverlayBackdrop(),
                )
            }
            if (usingLinkedProvider) {
                val linkedGeminiMeta = if (backend == ImageGenBackend.GEMINI) {
                    store.linkableGeminiVideoProviders.firstOrNull { it.id == resolvedLink.id }
                } else {
                    null
                }
                Text(
                    text = if (linkedGeminiMeta != null) {
                        stringResource(
                            R.string.imagegen_linked_gemini_provider_footer,
                            resolvedLink.name,
                            geminiEndpointModeDisplayName(linkedGeminiMeta.endpointMode),
                        )
                    } else {
                        stringResource(R.string.imagegen_linked_provider_footer, resolvedLink.name)
                    },
                    fontSize = 12.sp,
                    color = StatusSuccess,
                    modifier = Modifier
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 12.dp),
                )
            }
            capability.deprecationNotice?.let { notice ->
                Text(
                    text = notice,
                    fontSize = 12.sp,
                    color = StatusWarning,
                    modifier = Modifier
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 12.dp),
                )
            }
        }

        item(key = "connection_section") {
            SmallTitle(text = stringResource(R.string.imagegen_section_connection))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TextField(
                        state = modelField,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(
                            if (backend == ImageGenBackend.DOUBAO) {
                                R.string.imagegen_field_model_or_endpoint_id
                            } else {
                                R.string.imagegen_field_model_id
                            },
                        ),
                    )

                    if (backend != ImageGenBackend.GFLOW_MCP && !usingLinkedProvider) {
                        when (backend) {
                            ImageGenBackend.GEMINI -> {
                                val endpointModes = listOf(
                                    GeminiEndpointMode.AI_STUDIO,
                                    GeminiEndpointMode.GENERATE_CONTENT,
                                    GeminiEndpointMode.VERTEX_AI,
                                )
                                val endpointLabels = endpointModes.map { geminiEndpointModeDisplayName(it) }
                                GlassDropdownPreference(
                                    title = stringResource(R.string.imagegen_gemini_platform),
                                    items = endpointLabels,
                                    selectedIndex = endpointModes.indexOf(
                                        GeminiEndpointMode.normalize(settings.gemini.endpointMode),
                                    ).coerceAtLeast(0),
                                    onSelectedIndexChange = { idx ->
                                        store.edit(settings.copy(gemini = settings.gemini.copy(endpointMode = endpointModes[idx])))
                                    },
                                    backdrop = currentGlassOverlayBackdrop(),
                                )
                                TextField(
                                    state = rememberDraftTextFieldState(settings.gemini.baseUrl) {
                                        store.edit(settings.copy(gemini = settings.gemini.copy(baseUrl = it)))
                                    },
                                    lineLimits = TextFieldLineLimits.SingleLine,
                                    label = stringResource(R.string.imagegen_field_base_url_optional),
                                )
                                if (GeminiEndpointMode.normalize(settings.gemini.endpointMode) == GeminiEndpointMode.VERTEX_AI) {
                                    TextField(
                                        state = rememberDraftTextFieldState(settings.gemini.vertexProject) {
                                            store.edit(settings.copy(gemini = settings.gemini.copy(vertexProject = it)))
                                        },
                                        lineLimits = TextFieldLineLimits.SingleLine,
                                        label = stringResource(R.string.imagegen_field_vertex_project),
                                    )
                                    TextField(
                                        state = rememberDraftTextFieldState(settings.gemini.vertexLocation) {
                                            store.edit(settings.copy(gemini = settings.gemini.copy(vertexLocation = it)))
                                        },
                                        lineLimits = TextFieldLineLimits.SingleLine,
                                        label = stringResource(R.string.imagegen_field_vertex_location_default),
                                    )
                                }
                            }

                            ImageGenBackend.OPENAI_COMPATIBLE -> {
                                TextField(
                                    state = rememberDraftTextFieldState(settings.openAi.baseUrl) {
                                        store.edit(settings.copy(openAi = settings.openAi.copy(baseUrl = it)))
                                    },
                                    lineLimits = TextFieldLineLimits.SingleLine,
                                    label = stringResource(R.string.imagegen_field_openai_base_url),
                                )
                            }

                            ImageGenBackend.XAI -> {
                                TextField(
                                    state = rememberDraftTextFieldState(settings.xai.baseUrl) {
                                        store.edit(settings.copy(xai = settings.xai.copy(baseUrl = it)))
                                    },
                                    lineLimits = TextFieldLineLimits.SingleLine,
                                    label = stringResource(R.string.imagegen_field_xai_base_url),
                                )
                            }

                            ImageGenBackend.DOUBAO -> {
                                TextField(
                                    state = rememberDraftTextFieldState(settings.doubao.baseUrl) {
                                        store.edit(settings.copy(doubao = settings.doubao.copy(baseUrl = it)))
                                    },
                                    lineLimits = TextFieldLineLimits.SingleLine,
                                    label = stringResource(R.string.imagegen_field_doubao_base_url),
                                )
                            }

                            ImageGenBackend.QWEN -> {
                                val regions = listOf(SpeechRegion.BEIJING, SpeechRegion.SINGAPORE)
                                val regionLabels = listOf(
                                    stringResource(R.string.imagegen_qwen_region_beijing),
                                    stringResource(R.string.imagegen_qwen_region_singapore),
                                )
                                GlassDropdownPreference(
                                    title = stringResource(R.string.imagegen_qwen_region),
                                    items = regionLabels,
                                    selectedIndex = regions.indexOf(settings.qwen.region).coerceAtLeast(0),
                                    onSelectedIndexChange = { idx ->
                                        store.edit(settings.copy(qwen = settings.qwen.copy(region = regions[idx])))
                                    },
                                    backdrop = currentGlassOverlayBackdrop(),
                                )
                                TextField(
                                    state = rememberDraftTextFieldState(settings.qwen.baseUrl) {
                                        store.edit(settings.copy(qwen = settings.qwen.copy(baseUrl = it)))
                                    },
                                    lineLimits = TextFieldLineLimits.SingleLine,
                                    label = stringResource(R.string.imagegen_field_qwen_base_url),
                                )
                            }

                            ImageGenBackend.SILICONFLOW -> {
                                TextField(
                                    state = rememberDraftTextFieldState(settings.siliconFlow.baseUrl) {
                                        store.edit(settings.copy(siliconFlow = settings.siliconFlow.copy(baseUrl = it)))
                                    },
                                    lineLimits = TextFieldLineLimits.SingleLine,
                                    label = stringResource(R.string.imagegen_field_siliconflow_base_url),
                                )
                            }

                            ImageGenBackend.GFLOW_MCP -> Unit
                        }

                        SecureTextField(
                            state = apiKeyField,
                            label = stringResource(R.string.imagegen_field_api_key),
                            visible = apiKeyVisible,
                            trailingIcon = {
                                IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                                    Icon(
                                        imageVector = if (apiKeyVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = stringResource(R.string.imagegen_toggle_api_key_visibility),
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }

        item(key = "defaults_section") {
            SmallTitle(text = stringResource(R.string.imagegen_section_defaults))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                GlassDropdownPreference(
                    title = stringResource(R.string.imagegen_default_aspect_ratio),
                    items = ratioList.map { stringResource(it.displayLabelRes) },
                    selectedIndex = ratioList.indexOf(settings.defaultAspectRatio).coerceAtLeast(0),
                    onSelectedIndexChange = { idx ->
                        store.edit(settings.copy(defaultAspectRatio = ratioList[idx]))
                    },
                    backdrop = currentGlassOverlayBackdrop(),
                )
                if (supportedResolutions.size > 1) {
                    GlassDropdownPreference(
                        title = stringResource(
                            if (capability.resolutionIsQualityTier) {
                                R.string.imagegen_default_quality_tier
                            } else {
                                R.string.imagegen_default_resolution
                            },
                        ),
                        items = resolutionOptionLabels,
                        selectedIndex = supportedResolutions.indexOf(effectiveResolution).coerceAtLeast(0),
                        onSelectedIndexChange = { idx ->
                            store.edit(settings.copy(defaultResolution = supportedResolutions[idx]))
                        },
                        backdrop = currentGlassOverlayBackdrop(),
                    )
                }
                if (backend == ImageGenBackend.DOUBAO) {
                    SwitchPreference(
                        title = stringResource(R.string.imagegen_doubao_watermark_title),
                        summary = stringResource(R.string.imagegen_doubao_watermark_summary),
                        checked = settings.doubao.watermark,
                        onCheckedChange = {
                            store.edit(settings.copy(doubao = settings.doubao.copy(watermark = it)))
                        },
                    )
                }
                if (backend == ImageGenBackend.QWEN) {
                    SwitchPreference(
                        title = stringResource(R.string.imagegen_qwen_prompt_extend_title),
                        summary = stringResource(R.string.imagegen_qwen_prompt_extend_summary),
                        checked = settings.qwen.promptExtend,
                        onCheckedChange = {
                            store.edit(settings.copy(qwen = settings.qwen.copy(promptExtend = it)))
                        },
                    )
                    SwitchPreference(
                        title = stringResource(R.string.imagegen_qwen_watermark_title),
                        checked = settings.qwen.watermark,
                        onCheckedChange = {
                            store.edit(settings.copy(qwen = settings.qwen.copy(watermark = it)))
                        },
                    )
                }
            }
        }

        // ── AI 生视频独立配置区 ───────────────────────────────────────────────
        item(key = "video_section") {
            SmallTitle(text = stringResource(R.string.videogen_section_title))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.videogen_enable_title),
                    summary = stringResource(R.string.videogen_enable_summary),
                    checked = videoSettings.enabled,
                    onCheckedChange = { store.editVideo(videoSettings.copy(enabled = it)) },
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.videogen_backend_label),
                    items = videoBackendList.map { it.displayName() },
                    selectedIndex = videoBackendList.indexOf(videoBackend).coerceAtLeast(0),
                    onSelectedIndexChange = onSelectVideoBackend,
                    backdrop = currentGlassOverlayBackdrop(),
                )
                if (videoBackend == VideoGenBackend.GEMINI) {
                    GlassSpinnerPreference(
                        title = stringResource(R.string.videogen_gemini_connection_source),
                        items = geminiVideoLinkChoiceItems,
                        selectedIndex = selectedGeminiVideoLinkIndex,
                        onSelectedIndexChange = onSelectGeminiVideoLink,
                        backdrop = currentGlassOverlayBackdrop(),
                    )
                }
                GlassDropdownPreference(
                    title = stringResource(R.string.videogen_model_presets),
                    items = videoPresetLabels,
                    selectedIndex = selectedVideoPresetIndex,
                    onSelectedIndexChange = onSelectVideoPreset,
                    backdrop = currentGlassOverlayBackdrop(),
                )
            }

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (videoBackend == VideoGenBackend.GEMINI) {
                        if (resolvedGeminiVideoProvider != null) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(MiuixTheme.colorScheme.surfaceContainer)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Link,
                                        contentDescription = null,
                                        tint = MiuixTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.videogen_gemini_linked_provider_title,
                                            resolvedGeminiVideoProvider.name,
                                        ),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MiuixTheme.colorScheme.onSurface,
                                    )
                                }
                                Text(
                                    text = resolvedGeminiVideoProvider.baseUrl.ifBlank {
                                        GeminiProviderSetting.DEFAULT_BASE_URL
                                    },
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                Text(
                                    text = geminiEndpointModeDisplayName(resolvedGeminiVideoProvider.endpointMode),
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                Text(
                                    text = stringResource(
                                        if (resolvedGeminiVideoProvider.hasApiKey) {
                                            R.string.videogen_gemini_linked_key_present
                                        } else {
                                            R.string.videogen_gemini_linked_key_absent
                                        },
                                    ),
                                    fontSize = 12.sp,
                                    color = if (resolvedGeminiVideoProvider.hasApiKey) {
                                        StatusSuccess
                                    } else {
                                        StatusError
                                    },
                                )
                            }
                        } else {
                            TextField(
                                state = geminiVideoBaseUrlField,
                                lineLimits = TextFieldLineLimits.SingleLine,
                                label = stringResource(R.string.videogen_gemini_field_base_url),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            )
                            SecureTextField(
                                state = geminiVideoApiKeyField,
                                label = stringResource(R.string.imagegen_field_api_key),
                                visible = geminiVideoApiKeyVisible,
                                trailingIcon = {
                                    IconButton(onClick = { geminiVideoApiKeyVisible = !geminiVideoApiKeyVisible }) {
                                        Icon(
                                            imageVector = if (geminiVideoApiKeyVisible) {
                                                Icons.Rounded.VisibilityOff
                                            } else {
                                                Icons.Rounded.Visibility
                                            },
                                            contentDescription = stringResource(R.string.imagegen_toggle_api_key_visibility),
                                        )
                                    }
                                },
                            )
                        }
                    }
                    TextField(
                        state = videoModelField,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        label = stringResource(R.string.videogen_field_model_id),
                    )
                    if (videoCapability.note.isNotBlank()) {
                        Text(
                            text = videoCapability.note,
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                GlassDropdownPreference(
                    title = stringResource(R.string.videogen_default_aspect_ratio),
                    items = videoAspectList.map { it.displayName() },
                    selectedIndex = videoAspectList.indexOf(videoSettings.defaultAspectRatio).coerceAtLeast(0),
                    onSelectedIndexChange = { idx ->
                        store.editVideo(videoSettings.copy(defaultAspectRatio = videoAspectList[idx]))
                    },
                    backdrop = currentGlassOverlayBackdrop(),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.videogen_default_duration),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        videoCapability.supportedDurations.forEach { sec ->
                            val selected = sec == effectiveVideoDuration
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) MiuixTheme.colorScheme.primary
                                        else MiuixTheme.colorScheme.surfaceContainer,
                                    )
                                    .clickable {
                                        store.editVideo(videoSettings.copy(defaultDurationSec = sec))
                                    }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.videogen_duration_seconds, sec),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (selected) {
                                        MiuixTheme.colorScheme.onPrimary
                                    } else {
                                        MiuixTheme.colorScheme.onSurface
                                    },
                                )
                            }
                        }
                    }
                }
                if (videoCapability.supportsResolutionParam) {
                    val videoResolutions = videoCapability.supportedResolutions
                    GlassDropdownPreference(
                        title = stringResource(R.string.videogen_default_resolution),
                        items = videoResolutions.map { it.displayName() },
                        selectedIndex = videoResolutions.indexOf(effectiveVideoResolution).coerceAtLeast(0),
                        onSelectedIndexChange = { idx ->
                            store.editVideo(videoSettings.copy(defaultResolution = videoResolutions[idx]))
                        },
                        backdrop = currentGlassOverlayBackdrop(),
                    )
                }
            }
        }

        // ── 共享 GFLOW MCP 连接卡片 ──────────────────────────────────────────
        if (showGflowConnectionCard) {
            item(key = "gflow_connection_section") {
                SmallTitle(text = stringResource(R.string.gflow_section_connection))
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    GlassDropdownPreference(
                        title = stringResource(R.string.gflow_connection_source),
                        items = gflowLinkChoiceLabels,
                        selectedIndex = selectedGflowLinkIndex,
                        onSelectedIndexChange = onSelectGflowLink,
                        backdrop = currentGlassOverlayBackdrop(),
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (resolvedMcpServer != null) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(MiuixTheme.colorScheme.surfaceContainer)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Link,
                                        contentDescription = null,
                                        tint = MiuixTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.gflow_linked_server_title, resolvedMcpServer.name),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MiuixTheme.colorScheme.onSurface,
                                    )
                                }
                                Text(
                                    text = resolvedMcpServer.url,
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                Text(
                                    text = stringResource(
                                        if (resolvedMcpServer.hasBearerToken) {
                                            R.string.gflow_linked_token_present
                                        } else {
                                            R.string.gflow_linked_token_absent
                                        },
                                    ),
                                    fontSize = 12.sp,
                                    color = if (resolvedMcpServer.hasBearerToken) {
                                        StatusSuccess
                                    } else {
                                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                                    },
                                )
                            }
                        } else {
                            TextField(
                                state = gflowEndpointField,
                                lineLimits = TextFieldLineLimits.SingleLine,
                                label = stringResource(R.string.gflow_field_endpoint_url),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            )
                            SecureTextField(
                                state = gflowTokenField,
                                label = stringResource(R.string.gflow_field_bearer_token),
                                visible = gflowTokenVisible,
                                trailingIcon = {
                                    IconButton(onClick = { gflowTokenVisible = !gflowTokenVisible }) {
                                        Icon(
                                            imageVector = if (gflowTokenVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                            contentDescription = stringResource(R.string.imagegen_toggle_api_key_visibility),
                                        )
                                    }
                                },
                            )
                        }

                        TextField(
                            state = gflowProfileField,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            label = stringResource(R.string.gflow_field_profile),
                        )

                        TextField(
                            state = gflowMaxCreditsField,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            label = stringResource(R.string.gflow_field_max_credits),
                            inputTransformation = DecimalDigits,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )

                        TextButton(
                            text = stringResource(
                                if (store.testingGflowConnection) {
                                    R.string.gflow_action_testing_connection
                                } else {
                                    R.string.gflow_action_test_connection
                                },
                            ),
                            onClick = store::testGflowConnection,
                            enabled = !store.testingGflowConnection && !store.testing && !store.saving,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        store.gflowTestResult?.let { result ->
                            GflowConnectionResultBanner(result = result)
                        }
                    }
                }
            }
        }

        item(key = "feedback_and_actions") {
            ImageGenFeedbackBlock(
                store = store,
                onPreviewTestImage = { path -> previewer?.open(listOf(path)) },
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    text = stringResource(
                        if (store.testing) R.string.imagegen_action_testing else R.string.imagegen_action_test,
                    ),
                    onClick = store::testGenerate,
                    enabled = !store.testing && !store.testingGflowConnection && !store.saving,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = stringResource(
                        if (store.saving) R.string.imagegen_action_saving else R.string.imagegen_action_save_config,
                    ),
                    onClick = store::save,
                    enabled = !store.saving && !store.testing && !store.testingGflowConnection,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        item(key = "gallery_section") {
            SmallTitle(text = stringResource(R.string.media_gallery_section_title))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                ArrowPreference(
                    title = stringResource(R.string.media_gallery_open_title),
                    summary = gallerySummary,
                    onClick = onOpenGallery,
                )
            }
        }
    }
}

@Composable
internal fun geminiEndpointModeDisplayName(mode: String): String = stringResource(
    when (GeminiEndpointMode.normalize(mode)) {
        GeminiEndpointMode.VERTEX_AI -> R.string.imagegen_gemini_endpoint_vertex
        GeminiEndpointMode.GENERATE_CONTENT -> R.string.imagegen_gemini_endpoint_generate_content
        else -> R.string.imagegen_gemini_endpoint_ai_studio
    },
)

@Composable
private fun GflowConnectionResultBanner(result: GflowConnectionTestResult) {
    val isReady = result.ok && result.authenticated
    val isWarning = result.ok && !result.authenticated
    val accent = when {
        isReady -> StatusSuccess
        isWarning -> StatusWarning
        else -> StatusError
    }
    val icon = when {
        isReady -> Icons.Rounded.CheckCircle
        isWarning -> Icons.Rounded.WarningAmber
        else -> Icons.Rounded.ErrorOutline
    }
    val titleRes = when {
        isReady -> R.string.gflow_test_connected_title
        isWarning -> R.string.gflow_test_unauthenticated_title
        else -> R.string.gflow_test_failed_title
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = 0.12f))
            .padding(horizontal = 13.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = accent,
            modifier = Modifier
                .padding(top = 1.dp)
                .size(17.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = stringResource(titleRes),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = accent,
            )
            if (isReady) {
                if (result.profile.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.gflow_test_profile_line, result.profile),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                }
                result.userEmail?.takeIf { it.isNotBlank() }?.let { email ->
                    Text(
                        text = stringResource(R.string.gflow_test_email_line, email),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                }
                result.credits?.let { credits ->
                    Text(
                        text = stringResource(R.string.gflow_test_credits_line, credits),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = accent,
                    )
                }
                if (result.endpointUrl.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.gflow_test_endpoint_line, result.endpointUrl),
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            } else {
                if (result.message.isNotBlank()) {
                    Text(
                        text = result.message,
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                }
                if (result.endpointUrl.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.gflow_test_endpoint_line, result.endpointUrl),
                        fontSize = 11.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                result.remediationHint?.takeIf { it.isNotBlank() }?.let { hint ->
                    Text(
                        text = hint,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}

@Composable
private fun ImageGenFeedbackBlock(
    store: ImageGenSettingsStore,
    onPreviewTestImage: (String) -> Unit,
) {
    val error = store.errorMessage
    val status = store.statusMessage
    val previewRecord = store.testPreviewRecord
    if (error == null && status == null && previewRecord == null) return

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!error.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(StatusError.copy(alpha = 0.12f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(text = error, fontSize = 13.sp, color = StatusError)
            }
        }
        if (!status.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(StatusSuccess.copy(alpha = 0.12f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(text = status, fontSize = 13.sp, color = StatusSuccess)
            }
        }
        if (previewRecord != null) {
            val bitmap = rememberChatImageBitmap(previewRecord.filePath, maxDimensionPx = 800)
            val previewCardBg = MiuixTheme.colorScheme.surfaceContainerHigh
            val previewTitleColor = MiuixTheme.colorScheme.onSurface
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(previewCardBg)
                    .clickable { onPreviewTestImage(previewRecord.filePath) }
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MiuixTheme.colorScheme.surfaceContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = stringResource(R.string.imagegen_test_preview_desc),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = MiuixTheme.colorScheme.primary,
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = stringResource(R.string.imagegen_test_preview_title),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = previewTitleColor,
                    )
                    Text(
                        text = "${previewRecord.model} · ${previewRecord.width}×${previewRecord.height}",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}
