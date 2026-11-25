package io.github.mangi.eta.data.provider

import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ReasoningEffort

/** 仅明确确认的模型启用原生能力，不能由 generateContent 目录能力推断工具混用。 */
internal object GeminiModelCapabilities {
    private val MODERN_GEMINI_REGEX = Regex("""^gemini-(?:[3-9]|\d{2,})(?:[.-].*|$)""", RegexOption.IGNORE_CASE)

    private data class Capabilities(
        val reasoning: ModelReasoningCapabilities,
        val hostedSearch: Boolean,
    )

    private val lowToHigh = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH)
    private val lowToXHigh = lowToHigh + ReasoningEffort.XHIGH
    private val minimalToHigh = listOf(ReasoningEffort.MINIMAL) + lowToHigh
    private val gemini4ModelId = Regex("gemini-4-[a-z0-9][a-z0-9.-]*")
    val configurableEfforts: List<ReasoningEffort> = minimalToHigh + ReasoningEffort.XHIGH
    private val knownModels = mapOf(
        "gemini-4-neon" to capabilities(lowToXHigh, ReasoningEffort.HIGH, hostedSearch = true),
        "gemini-4-hydrogen" to capabilities(lowToXHigh, ReasoningEffort.HIGH, hostedSearch = true),
        "gemini-4-carbon" to capabilities(lowToHigh, ReasoningEffort.MEDIUM, hostedSearch = true),
        "gemini-4-argon" to capabilities(lowToHigh, ReasoningEffort.MEDIUM, hostedSearch = true),
        "gemini-3.8-flash" to capabilities(lowToHigh, ReasoningEffort.MEDIUM, hostedSearch = true),
        "gemini-3.6-flash" to capabilities(minimalToHigh, ReasoningEffort.MEDIUM, hostedSearch = true),
        "gemini-3.5-flash-lite" to capabilities(minimalToHigh, ReasoningEffort.MINIMAL, hostedSearch = true),
        "gemini-3.1-pro-preview" to capabilities(lowToHigh, ReasoningEffort.HIGH, hostedSearch = true),
        "gemini-3-flash-preview" to capabilities(minimalToHigh, ReasoningEffort.HIGH, hostedSearch = true),
        "gemini-3-pro-preview" to capabilities(
            listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH), ReasoningEffort.HIGH, hostedSearch = true,
        ),
        "gemini-nano-banana-2.1" to capabilities(
            listOf(ReasoningEffort.MINIMAL, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
            ReasoningEffort.MEDIUM,
            hostedSearch = false,
        ),
        "gemini-3.1-flash-lite-image" to capabilities(
            listOf(ReasoningEffort.MINIMAL, ReasoningEffort.HIGH),
            ReasoningEffort.MINIMAL,
            hostedSearch = false,
        ),
        "gemini-3.1-flash-image" to capabilities(
            listOf(ReasoningEffort.MINIMAL, ReasoningEffort.HIGH),
            ReasoningEffort.MINIMAL,
            hostedSearch = false,
        ),
    )

    fun reasoningCapabilities(modelId: String): ModelReasoningCapabilities? = knownModels[normalize(modelId)]?.reasoning

    fun resolveReasoning(model: Model): ModelReasoningCapabilities = when (model.reasoningOverride) {
        false -> ModelReasoningCapabilities()
        true -> model.reasoningCapabilitiesOverride ?: ModelReasoningCapabilities()
        null -> if (model.reasoning == false) ModelReasoningCapabilities() else {
            model.reasoningCapabilities ?: requestReasoningCapabilities(model.modelId)
        }
    }

    fun resolveVertexReasoning(model: Model): ModelReasoningCapabilities {
        val documented = requestReasoningCapabilities(model.modelId)
        val allowed = when (model.reasoningOverride) {
            false -> emptyList()
            true -> documented.supportedEfforts.filter { it in model.reasoningCapabilitiesOverride?.supportedEfforts.orEmpty() }
            null -> return documented
        }
        return documented.copy(supportedEfforts = allowed, defaultEffort = documented.defaultEffort?.takeIf { it in allowed })
    }

    // 未知模型只使用服务端默认值；不据此推断支持思考或必须思考。
    fun requestReasoningCapabilities(modelId: String): ModelReasoningCapabilities =
        reasoningCapabilities(modelId) ?: ModelReasoningCapabilities()

    fun isImageGenerationModel(modelId: String): Boolean {
        val normalized = normalize(modelId)
        return normalized.contains("image") || normalized.contains("nano-banana")
    }

    fun isVideoGenerationModel(modelId: String): Boolean {
        val normalized = normalize(modelId)
        return normalized.contains("gemini-omni") ||
            normalized.contains("omni-flash") ||
            normalized.contains("veo")
    }

    fun isMediaGenerationModel(modelId: String): Boolean =
        isImageGenerationModel(modelId) || isVideoGenerationModel(modelId)

    fun supportsHostedSearch(modelId: String): Boolean {
        val normalized = normalize(modelId)
        if (isMediaGenerationModel(normalized) || isNonSearchSpecializedModel(normalized)) return false
        return knownModels[normalized]?.hostedSearch == true || isModernGemini(normalized)
    }

    fun isModernGemini(modelId: String): Boolean {
        val normalized = normalize(modelId).substringAfterLast('/')
        return MODERN_GEMINI_REGEX.matches(normalized) || normalized.contains("gemini-3") || normalized.contains("gemini-4")
    }

    fun isGemini4(modelId: String): Boolean = gemini4ModelId.matches(normalize(modelId))

    fun normalize(modelId: String): String = modelId.trim().lowercase()
        .removePrefix("publishers/google/models/").removePrefix("models/")

    private fun isNonSearchSpecializedModel(normalizedModelId: String): Boolean =
        normalizedModelId.contains("-tts") ||
            normalizedModelId.contains("-live") ||
            normalizedModelId.contains("embedding")

    private fun capabilities(
        efforts: List<ReasoningEffort>,
        default: ReasoningEffort,
        hostedSearch: Boolean = false,
    ) = Capabilities(
        reasoning = ModelReasoningCapabilities(
            supportedEfforts = efforts,
            defaultEffort = default,
            defaultEnabled = true,
            mandatory = true,
        ),
        hostedSearch = hostedSearch,
    )
}
