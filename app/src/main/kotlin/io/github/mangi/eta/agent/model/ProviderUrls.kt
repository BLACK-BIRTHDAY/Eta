package io.github.mangi.eta.agent.model

internal object ProviderUrls {
    fun normalizeBaseUrl(baseUrl: String): String =
        baseUrl.trim().trimEnd('/')

    fun openAiChatCompletionsUrl(baseUrl: String): String =
        appendPath(baseUrl, "chat/completions")

    fun openAiResponsesUrl(baseUrl: String): String =
        appendPath(baseUrl, "responses")

    fun openAiModelsUrl(baseUrl: String): String =
        appendPath(baseUrl, "models")

    fun anthropicMessagesUrl(baseUrl: String): String =
        appendPath(baseUrl, "v1/messages")

   fun anthropicModelsUrl(baseUrl: String): String =
       appendPath(baseUrl, "v1/models")

    fun normalizeGeminiApiBase(baseUrl: String): String {
        val normalized = normalizeBaseUrl(baseUrl)
        return if (normalized.endsWith("/v1beta", ignoreCase = true) ||
            normalized.endsWith("/v1", ignoreCase = true)
        ) {
            normalized
        } else {
            appendPath(normalized, "v1beta")
        }
    }

    fun geminiStreamGenerateContentUrl(baseUrl: String, model: String): String {
        val cleanModel = model.trim().removePrefix("models/")
        return appendPath(normalizeGeminiApiBase(baseUrl), "models/$cleanModel:streamGenerateContent?alt=sse")
    }

    fun geminiInteractionsUrl(baseUrl: String): String =
        appendPath(normalizeGeminiApiBase(baseUrl), "interactions")

    fun geminiInteractionGetUrl(baseUrl: String, interactionId: String): String {
        val cleanId = interactionId.trim().removePrefix("/").removePrefix("interactions/")
        return appendPath(normalizeGeminiApiBase(baseUrl), "interactions/$cleanId")
    }

    fun geminiInteractionCancelUrl(baseUrl: String, interactionId: String): String {
        val cleanId = interactionId.trim().removePrefix("/").removePrefix("interactions/")
        return appendPath(normalizeGeminiApiBase(baseUrl), "interactions/$cleanId/cancel")
    }

    fun geminiFileUrl(baseUrl: String, fileId: String): String {
        val cleanId = fileId.trim().removePrefix("/").removePrefix("files/")
        return appendPath(normalizeGeminiApiBase(baseUrl), "files/$cleanId")
    }

    fun geminiFileDownloadUrl(baseUrl: String, fileId: String): String {
        val cleanId = fileId.trim().removePrefix("/").removePrefix("files/")
        return appendPath(normalizeGeminiApiBase(baseUrl), "files/$cleanId:download?alt=media")
    }

    fun geminiInteractionModelUrl(baseUrl: String, model: String): String {
        val cleanModel = model.trim().removePrefix("models/")
        return appendPath(normalizeGeminiApiBase(baseUrl), "models/$cleanModel")
    }

    fun geminiModelsUrl(baseUrl: String): String =
        appendPath(normalizeGeminiApiBase(baseUrl), "models")

    fun geminiModelsUrl(baseUrl: String, apiKey: String): String {
        val base = geminiModelsUrl(baseUrl)
        return if (apiKey.isNotBlank()) "$base?key=$apiKey" else base
    }

    private fun appendPath(baseUrl: String, path: String): String =
        "${normalizeBaseUrl(baseUrl)}/${path.trimStart('/')}"
}
