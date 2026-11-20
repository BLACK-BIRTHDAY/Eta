package io.github.mangi.eta.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.json.JSONArray
import org.json.JSONObject

internal object ProviderTypes {
    const val OPENAI_COMPATIBLE = "openai_compatible"
    const val ANTHROPIC = "anthropic"
    const val GEMINI = "gemini"
    const val CUSTOM = "custom"
}

internal object OpenAiEndpointMode {
    const val CHAT_COMPLETIONS = "chat_completions"
    const val RESPONSES = "responses"
}

internal object GeminiEndpointMode {
    const val GENERATE_CONTENT = "generate_content"
    const val INTERACTIONS = "interactions"
}

internal object ProviderAuthModes {
    const val API_KEY = "api_key"
    const val OPENAI_CHATGPT = "openai_chatgpt"
    const val XAI_GROK = "xai_grok"

    fun isOAuth(mode: String): Boolean = mode == OPENAI_CHATGPT || mode == XAI_GROK
}

internal object ProviderSourceTypes {
    const val CUSTOM = "custom"
    const val OPENAI = "openai"
    const val XAI = "xai"
    const val ANTHROPIC = "anthropic"
    const val GEMINI = "gemini"
    const val BAILIAN = "bailian"
    const val DEEPSEEK = "deepseek"
    const val MOONSHOT = "moonshot"
    const val MIMO = "mimo"
    const val MINIMAX = "minimax"
    const val STEPFUN = "stepfun"
    const val SILICONFLOW = "siliconflow"
    const val OPENROUTER = "openrouter"
}

@Serializable
sealed interface ProviderSetting {
    val id: String
    val name: String
    val baseUrl: String
    val sourceType: String
    val apiKey: String
    val authMode: String
    val isEnabled: Boolean
    val isBuiltIn: Boolean
    val sortOrder: Int
    val systemPrompt: String?
    val models: List<Model>
    val customHeaders: List<CustomHeader>
    val customBody: List<CustomBody>
    val createdAt: Long
    val hostedWebSearchEnabled: Boolean
        get() = false
}

@Serializable
@SerialName(ProviderTypes.OPENAI_COMPATIBLE)
data class OpenAiCompatibleProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val sourceType: String = ProviderSourceTypes.CUSTOM,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    val endpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
    override val hostedWebSearchEnabled: Boolean = false,
    override val authMode: String = ProviderAuthModes.API_KEY,
) : ProviderSetting

@Serializable
@SerialName(ProviderTypes.ANTHROPIC)
data class AnthropicProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val sourceType: String = ProviderSourceTypes.CUSTOM,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    val anthropicVersion: String = DEFAULT_ANTHROPIC_VERSION,
    override val authMode: String = ProviderAuthModes.API_KEY,
) : ProviderSetting {
    companion object {
        const val DEFAULT_ANTHROPIC_VERSION = "2023-06-01"
    }
}

@Serializable
@SerialName(ProviderTypes.GEMINI)
data class GeminiProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String = DEFAULT_BASE_URL,
    override val sourceType: String = ProviderSourceTypes.GEMINI,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    val endpointMode: String = GeminiEndpointMode.GENERATE_CONTENT,
    override val hostedWebSearchEnabled: Boolean = false,
    override val authMode: String = ProviderAuthModes.API_KEY,
) : ProviderSetting {
    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
    }
}

@Serializable
@SerialName(ProviderTypes.CUSTOM)
data class CustomProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val sourceType: String = ProviderSourceTypes.CUSTOM,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    val endpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
    override val hostedWebSearchEnabled: Boolean = false,
    override val authMode: String = ProviderAuthModes.API_KEY,
) : ProviderSetting

internal val ProviderSetting.runtimeProviderType: String
    get() = when (this) {
        is AnthropicProviderSetting -> ProviderTypes.ANTHROPIC
        is GeminiProviderSetting -> ProviderTypes.GEMINI
        is OpenAiCompatibleProviderSetting,
        is CustomProviderSetting -> ProviderTypes.OPENAI_COMPATIBLE
    }

internal val ProviderSetting.typeLabel: String
    get() = when (this) {
        is AnthropicProviderSetting -> "Anthropic Messages"
        is GeminiProviderSetting -> if (endpointMode == GeminiEndpointMode.INTERACTIONS) "Gemini Interactions" else "Google Gemini"
        is OpenAiCompatibleProviderSetting -> "OpenAI-compatible"
        is CustomProviderSetting -> "Custom OpenAI-compatible"
    }

internal val ProviderSetting.displayApiKeySummary: String
    get() {
        val trimmed = apiKey.trim()
        if (trimmed.isBlank()) return "未填写"
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            runCatching { JSONObject(trimmed) }.getOrNull()?.let { obj ->
                formatSingleServiceAccountSummary(obj)?.let { return it }
            }
        }
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            val objects = runCatching { JSONArray(trimmed) }.getOrNull()?.let { array ->
                (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            }.orEmpty()
            if (objects.size == 1) {
                formatSingleServiceAccountSummary(objects.single())?.let { return it }
            } else if (objects.size > 1) {
                val count = objects.size
                val firstEmail = objects.first().optString("client_email").trim()
                return if (firstEmail.isNotBlank()) {
                    "$firstEmail 等 $count 个凭据"
                } else {
                    "Vertex AI 凭据池（$count 个）"
                }
            }
        }
        return if (trimmed.length <= 8) {
            "*".repeat(trimmed.length)
        } else {
            "${trimmed.take(4)}${"*".repeat(trimmed.length - 8)}${trimmed.takeLast(4)}"
        }
    }

private fun formatSingleServiceAccountSummary(obj: JSONObject): String? {
    val email = obj.optString("client_email").trim()
    if (email.isBlank()) return null
    val project = obj.optString("project_id").trim()
    return if (project.isNotBlank()) "$email ($project)" else email
}

internal fun ProviderSetting.withModels(models: List<Model>): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(models = models)
        is AnthropicProviderSetting -> copy(models = models)
        is GeminiProviderSetting -> copy(models = models)
        is CustomProviderSetting -> copy(models = models)
    }

internal fun ProviderSetting.withSortOrder(sortOrder: Int): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(sortOrder = sortOrder)
        is AnthropicProviderSetting -> copy(sortOrder = sortOrder)
        is GeminiProviderSetting -> copy(sortOrder = sortOrder)
        is CustomProviderSetting -> copy(sortOrder = sortOrder)
    }

internal fun ProviderSetting.withId(id: String): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(id = id)
        is AnthropicProviderSetting -> copy(id = id)
        is GeminiProviderSetting -> copy(id = id)
        is CustomProviderSetting -> copy(id = id)
    }

internal fun ProviderSetting.withApiKey(apiKey: String): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(apiKey = apiKey)
        is AnthropicProviderSetting -> copy(apiKey = apiKey)
        is GeminiProviderSetting -> copy(apiKey = apiKey)
        is CustomProviderSetting -> copy(apiKey = apiKey)
    }

internal data class ProviderModel(val provider: ProviderSetting, val model: Model)

/** 服务商与模型都启用时才视为可用；会话绑定、选择器与发送共用这一判定。 */
internal fun List<ProviderSetting>.enabledModel(modelId: String?): ProviderModel? {
    modelId ?: return null
    for (provider in this) {
        if (!provider.isEnabled) continue
        provider.models.firstOrNull { it.id == modelId && it.isEnabled }?.let { return ProviderModel(provider, it) }
    }
    return null
}

internal fun ProviderSetting.selectedOrFirstModel(modelId: String?): Model? =
    models.firstOrNull { it.id == modelId && it.isEnabled }
        ?: models.filter { it.isEnabled }.minByOrNull { it.sortOrder }
