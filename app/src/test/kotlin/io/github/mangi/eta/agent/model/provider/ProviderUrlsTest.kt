package io.github.mangi.eta.agent.model.provider

import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderUrlsTest {
    @Test
    fun appendsProviderSpecificPathsToRootBaseUrl() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            ProviderUrls.openAiChatCompletionsUrl("https://api.openai.com/v1/")
        )
        assertEquals(
            "https://api.openai.com/v1/models",
            ProviderUrls.openAiModelsUrl("https://api.openai.com/v1")
        )
        assertEquals(
            "https://api.openai.com/v1/responses",
            ProviderUrls.openAiResponsesUrl("https://api.openai.com/v1/")
        )
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            ProviderUrls.anthropicMessagesUrl("https://api.anthropic.com/")
        )
        assertEquals(
            "https://api.anthropic.com/v1/models",
            ProviderUrls.anthropicModelsUrl("https://api.anthropic.com")
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/interactions",
            ProviderUrls.geminiInteractionsUrl(" https://generativelanguage.googleapis.com/v1beta/ "),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/interactions",
            ProviderUrls.geminiInteractionsUrl("https://generativelanguage.googleapis.com"),
        )
        assertEquals(
            "https://proxy.example/v1/interactions",
            ProviderUrls.geminiInteractionsUrl("https://proxy.example/v1/"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/interactions/v1_abc",
            ProviderUrls.geminiInteractionGetUrl("https://generativelanguage.googleapis.com", "interactions/v1_abc"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/interactions/v1_abc/cancel",
            ProviderUrls.geminiInteractionCancelUrl("https://generativelanguage.googleapis.com/v1beta/", "v1_abc"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/files/file-1",
            ProviderUrls.geminiFileUrl("https://generativelanguage.googleapis.com", "files/file-1"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/files/file-1:download?alt=media",
            ProviderUrls.geminiFileDownloadUrl("https://generativelanguage.googleapis.com/v1beta", "file-1"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:streamGenerateContent?alt=sse",
            ProviderUrls.geminiStreamGenerateContentUrl("https://generativelanguage.googleapis.com", "models/gemini-4-hydrogen"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:streamGenerateContent?alt=sse",
            ProviderUrls.geminiStreamGenerateContentUrl("https://generativelanguage.googleapis.com/v1beta/", "gemini-4-hydrogen"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash",
            ProviderUrls.geminiInteractionModelUrl("https://generativelanguage.googleapis.com", "models/gemini-3.8-flash"),
        )
        assertEquals(
            "https://antigravity-manager.example.run.app/v1beta/models",
            ProviderUrls.geminiModelsUrl("https://antigravity-manager.example.run.app"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models",
            ProviderUrls.geminiModelsUrl("https://generativelanguage.googleapis.com"),
        )
        assertEquals(
            "https://proxy.invalid/google/v1beta/models",
            ProviderUrls.geminiModelsUrl("https://proxy.invalid/google/v1beta/"),
        )
    }
}
