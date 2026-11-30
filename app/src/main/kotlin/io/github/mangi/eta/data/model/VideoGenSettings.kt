package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

@Serializable
internal enum class VideoGenBackend(
    val wireValue: String,
    val displayLabel: String,
) {
    GFLOW_MCP("gflow_mcp", "Google Flow (GFLOW MCP)"),
    GEMINI("gemini", "Google Gemini");

    companion object {
        fun fromWireValue(value: String?): VideoGenBackend =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: GFLOW_MCP
    }
}

@Serializable
internal enum class VideoGenAspectRatio(
    val wireValue: String,
    val displayLabel: String,
) {
    LANDSCAPE_16_9("16:9", "16:9 横屏"),
    PORTRAIT_9_16("9:16", "9:16 竖屏");

    companion object {
        fun fromWireValue(value: String?): VideoGenAspectRatio {
            val normalized = value?.trim()?.lowercase() ?: return LANDSCAPE_16_9
            return entries.firstOrNull { it.wireValue == normalized } ?: LANDSCAPE_16_9
        }
    }
}

@Serializable
internal enum class VideoGenResolution(
    val wireValue: String,
    val displayLabel: String,
) {
    P360("360p", "360p 标准"),
    P720("720p", "720p 高清"),
    P1080("1080p", "1080p 超清"),
    P4K("4k", "4K 极清");

    companion object {
        fun fromWireValue(value: String?): VideoGenResolution {
            val normalized = value?.trim()?.lowercase() ?: return P720
            return when (normalized) {
                "360p", "360" -> P360
                "720p", "720" -> P720
                "1080p", "1080" -> P1080
                "4k", "2160p", "2160" -> P4K
                else -> P720
            }
        }
    }
}

internal data class VideoGenModelPreset(
    val id: String,
    val label: String,
    val note: String,
    val supportedDurations: List<Int>,
    val defaultDurationSec: Int,
    val supportedResolutions: List<VideoGenResolution>,
    val maxReferenceImages: Int,
    val supportsEdit: Boolean,
    val supportsExtend: Boolean = true,
    val supportsChain: Boolean = true,
    val supportsEndFrame: Boolean = true,
    val supportsUpscale: Boolean = true,
    val supportsAssemble: Boolean = true,
    val nativeGenerateResolutions: List<VideoGenResolution> = supportedResolutions,
    val sendsNativeResolutionParam: Boolean = nativeGenerateResolutions.size > 1,
) {
    fun clampDuration(requested: Int): Int {
        if (supportedDurations.isEmpty()) return requested.coerceIn(3, 15)
        if (requested in supportedDurations) return requested
        return supportedDurations.minWithOrNull(
            compareBy<Int> { kotlin.math.abs(it - requested) }
                .thenBy { kotlin.math.abs(it - defaultDurationSec) },
        ) ?: defaultDurationSec
    }

    fun clampResolution(requested: VideoGenResolution): VideoGenResolution =
        if (requested in supportedResolutions) requested else supportedResolutions.first()

    fun nativeGenerateResolution(requested: VideoGenResolution): VideoGenResolution {
        val clamped = clampResolution(requested)
        return if (clamped in nativeGenerateResolutions) clamped else nativeGenerateResolutions.first()
    }

    fun requiresAutoUpscale(requested: VideoGenResolution): Boolean {
        val clamped = clampResolution(requested)
        return supportsUpscale && clamped !in nativeGenerateResolutions
    }

    val supportsResolutionParam: Boolean
        get() = supportedResolutions.size > 1
}

internal object VideoGenModelPresets {
    val GFLOW_MCP: List<VideoGenModelPreset> = listOf(
        VideoGenModelPreset(
            id = "omni-1.2",
            label = "Omni 1.2 Flash",
            note = "Google Flow 主力 · 3~15 秒、360p/720p 直出（选 1080p/4K 自动超分）、最多 7 张参考图、支持编辑与串联",
            supportedDurations = (3..15).toList(),
            defaultDurationSec = 5,
            supportedResolutions = listOf(
                VideoGenResolution.P720,
                VideoGenResolution.P1080,
                VideoGenResolution.P4K,
                VideoGenResolution.P360,
            ),
            maxReferenceImages = 7,
            supportsEdit = true,
            nativeGenerateResolutions = listOf(VideoGenResolution.P720, VideoGenResolution.P360),
            sendsNativeResolutionParam = true,
        ),
        VideoGenModelPreset(
            id = "veo-lite",
            label = "Veo 3.1 Lite",
            note = "Google Flow 轻量高速 · 4/6/8 秒、720p 直出（选 1080p/4K 自动尝试超分）、最多 3 张参考图",
            supportedDurations = listOf(4, 6, 8),
            defaultDurationSec = 6,
            supportedResolutions = listOf(
                VideoGenResolution.P720,
                VideoGenResolution.P1080,
                VideoGenResolution.P4K,
            ),
            maxReferenceImages = 3,
            supportsEdit = false,
            nativeGenerateResolutions = listOf(VideoGenResolution.P720),
            sendsNativeResolutionParam = false,
        ),
        VideoGenModelPreset(
            id = "veo-lite-lp",
            label = "Veo 3.1 Lite LP",
            note = "Google Flow 低优先级省额版 · 4/6/8 秒、720p 直出（选 1080p/4K 自动尝试超分）、最多 3 张参考图",
            supportedDurations = listOf(4, 6, 8),
            defaultDurationSec = 6,
            supportedResolutions = listOf(
                VideoGenResolution.P720,
                VideoGenResolution.P1080,
                VideoGenResolution.P4K,
            ),
            maxReferenceImages = 3,
            supportsEdit = false,
            nativeGenerateResolutions = listOf(VideoGenResolution.P720),
            sendsNativeResolutionParam = false,
        ),
    )

    val GEMINI: List<VideoGenModelPreset> = listOf(
        VideoGenModelPreset(
            id = "gemini-omni-1.2-flash",
            label = "Gemini Omni 1.2 Flash",
            note = "Google Gemini 全能视频主力 · 3~15 秒、360p~4K、最多 7 张参考图、支持编辑与续写",
            supportedDurations = (3..15).toList(),
            defaultDurationSec = 5,
            supportedResolutions = listOf(
                VideoGenResolution.P720,
                VideoGenResolution.P1080,
                VideoGenResolution.P4K,
                VideoGenResolution.P360,
            ),
            maxReferenceImages = 7,
            supportsEdit = true,
            supportsExtend = true,
            supportsChain = false,
            supportsEndFrame = false,
            supportsUpscale = false,
            supportsAssemble = false,
        ),
        VideoGenModelPreset(
            id = "gemini-omni-1.1-flash",
            label = "Gemini Omni 1.1 Flash",
            note = "Google Gemini 全能视频 · 3~10 秒、360p~4K、最多 7 张参考图、支持编辑与续写",
            supportedDurations = (3..10).toList(),
            defaultDurationSec = 5,
            supportedResolutions = listOf(
                VideoGenResolution.P720,
                VideoGenResolution.P1080,
                VideoGenResolution.P4K,
                VideoGenResolution.P360,
            ),
            maxReferenceImages = 7,
            supportsEdit = true,
            supportsExtend = true,
            supportsChain = false,
            supportsEndFrame = false,
            supportsUpscale = false,
            supportsAssemble = false,
        ),
        VideoGenModelPreset(
            id = "veo-3.1-generate-preview",
            label = "Veo 3.1",
            note = "Google Veo 3.1 · 4/6/8 秒、720p/1080p/4K、支持首尾帧与最多 3 张参考图",
            supportedDurations = listOf(4, 6, 8),
            defaultDurationSec = 6,
            supportedResolutions = listOf(
                VideoGenResolution.P720,
                VideoGenResolution.P1080,
                VideoGenResolution.P4K,
            ),
            maxReferenceImages = 3,
            supportsEdit = false,
            supportsExtend = false,
            supportsChain = false,
            supportsEndFrame = true,
            supportsUpscale = false,
            supportsAssemble = false,
        ),
        VideoGenModelPreset(
            id = "veo-3.1-fast-generate-preview",
            label = "Veo 3.1 Fast",
            note = "Google Veo 3.1 极速版 · 4/6/8 秒、720p/1080p/4K、支持首尾帧与最多 3 张参考图",
            supportedDurations = listOf(4, 6, 8),
            defaultDurationSec = 6,
            supportedResolutions = listOf(
                VideoGenResolution.P720,
                VideoGenResolution.P1080,
                VideoGenResolution.P4K,
            ),
            maxReferenceImages = 3,
            supportsEdit = false,
            supportsExtend = false,
            supportsChain = false,
            supportsEndFrame = true,
            supportsUpscale = false,
            supportsAssemble = false,
        ),
    )

    fun forBackend(backend: VideoGenBackend): List<VideoGenModelPreset> = when (backend) {
        VideoGenBackend.GFLOW_MCP -> GFLOW_MCP
        VideoGenBackend.GEMINI -> GEMINI
    }

    fun resolveCapability(backend: VideoGenBackend, model: String): VideoGenModelPreset {
        val trimmed = model.trim()
        val normalized = trimmed.lowercase().removePrefix("models/")
        val presets = forBackend(backend)
        presets.firstOrNull { it.id.equals(normalized, ignoreCase = true) }?.let { return it }
        return when (backend) {
            VideoGenBackend.GEMINI -> when {
                normalized.contains("omni") -> {
                    val base = if (normalized.contains("1.1")) GEMINI[1] else GEMINI[0]
                    base.copy(
                        id = trimmed.ifEmpty { GeminiVideoConfig.DEFAULT_MODEL },
                        label = trimmed.ifEmpty { base.label },
                    )
                }
                normalized.contains("veo") -> GEMINI[2].copy(
                    id = trimmed,
                    label = trimmed,
                    note = "Google Gemini Veo 自定义模型",
                )
                else -> VideoGenModelPreset(
                    id = trimmed.ifEmpty { GeminiVideoConfig.DEFAULT_MODEL },
                    label = trimmed.ifEmpty { GeminiVideoConfig.DEFAULT_MODEL },
                    note = "Google Gemini 自定义视频模型",
                    supportedDurations = (3..15).toList(),
                    defaultDurationSec = 5,
                    supportedResolutions = listOf(
                        VideoGenResolution.P720,
                        VideoGenResolution.P1080,
                        VideoGenResolution.P4K,
                        VideoGenResolution.P360,
                    ),
                    maxReferenceImages = 7,
                    supportsEdit = true,
                    supportsExtend = true,
                    supportsChain = false,
                    supportsEndFrame = true,
                    supportsUpscale = false,
                    supportsAssemble = false,
                )
            }
            VideoGenBackend.GFLOW_MCP -> when {
                normalized.contains("omni") -> presets.first().copy(
                    id = trimmed.ifEmpty { GflowMcpConfig.DEFAULT_VIDEO_MODEL },
                    label = trimmed.ifEmpty { "Omni" },
                )
                normalized.contains("veo") -> VideoGenModelPreset(
                    id = trimmed,
                    label = trimmed,
                    note = "Google Flow Veo 自定义模型",
                    supportedDurations = listOf(4, 6, 8),
                    defaultDurationSec = 6,
                    supportedResolutions = listOf(
                        VideoGenResolution.P720,
                        VideoGenResolution.P1080,
                        VideoGenResolution.P4K,
                    ),
                    maxReferenceImages = 3,
                    supportsEdit = false,
                    nativeGenerateResolutions = listOf(VideoGenResolution.P720),
                    sendsNativeResolutionParam = false,
                )
                else -> VideoGenModelPreset(
                    id = trimmed.ifEmpty { GflowMcpConfig.DEFAULT_VIDEO_MODEL },
                    label = trimmed.ifEmpty { GflowMcpConfig.DEFAULT_VIDEO_MODEL },
                    note = "Google Flow 自定义视频模型",
                    supportedDurations = (3..15).toList(),
                    defaultDurationSec = 5,
                    supportedResolutions = listOf(
                        VideoGenResolution.P720,
                        VideoGenResolution.P1080,
                        VideoGenResolution.P4K,
                        VideoGenResolution.P360,
                    ),
                    maxReferenceImages = 7,
                    supportsEdit = true,
                    nativeGenerateResolutions = listOf(VideoGenResolution.P720, VideoGenResolution.P360),
                    sendsNativeResolutionParam = true,
                )
            }
        }
    }
}

@Serializable
internal data class GeminiVideoConfig(
    /** 为空时自动匹配首个非 OAuth 且已填写 API Key 的 Gemini 服务商；显式设为 [ImageGenSettings.STANDALONE_LINK_ID] 表示独立配置。 */
    val linkedProviderId: String = "",
    val model: String = DEFAULT_MODEL,
    val baseUrl: String = "",
    val endpointMode: String = GeminiEndpointMode.GENERATE_CONTENT,
) {
    companion object {
        const val DEFAULT_MODEL = "gemini-omni-1.2-flash"
    }
}

@Serializable
internal data class VideoGenSettings(
    val enabled: Boolean = false,
    val backend: VideoGenBackend = VideoGenBackend.GFLOW_MCP,
    val defaultAspectRatio: VideoGenAspectRatio = VideoGenAspectRatio.LANDSCAPE_16_9,
    val defaultDurationSec: Int = 5,
    val defaultResolution: VideoGenResolution = VideoGenResolution.P720,
    val gemini: GeminiVideoConfig = GeminiVideoConfig(),
)

/** 解析后的只读视频生成运行时配置（支持 GFLOW MCP 与 Google Gemini 双后端）。 */
internal data class VideoGenRuntimeConfig(
    val enabled: Boolean,
    val backend: VideoGenBackend = VideoGenBackend.GFLOW_MCP,
    val model: String = GflowMcpConfig.DEFAULT_VIDEO_MODEL,
    val endpointUrl: String = "",
    val bearerToken: String = "",
    val profile: String = "",
    val maxCredits: Int = GflowMcpConfig.DEFAULT_MAX_CREDITS,
    val defaultAspectRatio: VideoGenAspectRatio = VideoGenAspectRatio.LANDSCAPE_16_9,
    val defaultDurationSec: Int = 5,
    val defaultResolution: VideoGenResolution = VideoGenResolution.P720,
    val linkedMcpServerId: String? = null,
    val linkedMcpServerName: String? = null,
    val apiKey: String = "",
    val customHeaders: List<CustomHeader> = emptyList(),
    val geminiEndpointMode: String = GeminiEndpointMode.GENERATE_CONTENT,
    val linkedProviderId: String? = null,
    val linkedProviderName: String? = null,
) {
    val capability: VideoGenModelPreset
        get() = VideoGenModelPresets.resolveCapability(backend, model)

    val effectiveDefaultDurationSec: Int
        get() = capability.clampDuration(defaultDurationSec)

    val effectiveDefaultResolution: VideoGenResolution
        get() = capability.clampResolution(defaultResolution)

    val isReady: Boolean
        get() = when (backend) {
            VideoGenBackend.GFLOW_MCP -> enabled && endpointUrl.isNotBlank() && model.isNotBlank()
            VideoGenBackend.GEMINI -> enabled && endpointUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()
        }

    override fun toString(): String =
        "VideoGenRuntimeConfig(enabled=$enabled, backend=${backend.wireValue}, model=$model, ready=$isReady)"
}
