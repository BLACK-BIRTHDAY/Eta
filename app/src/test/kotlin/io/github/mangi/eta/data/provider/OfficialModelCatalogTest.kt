package io.github.mangi.eta.data.provider

import io.github.mangi.eta.data.model.ModelSource
import io.github.mangi.eta.data.model.Model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class OfficialModelCatalogTest {
    @Test
    fun otherCatalogWindowsRemainMetadataUntilTheUserConfiguresAWindow() {
        val model = OfficialModelCatalog.modelsForProvider(BuiltinProviders.providerById(BuiltinProviders.DEEPSEEK_ID)!!).first()
        assertTrue(model.contextWindow!! > 0)
        assertNull(model.effectiveContextWindow)
        assertEquals(64_000, model.copy(contextWindowOverride = 64_000).effectiveContextWindow)
    }

    @Test
    fun openAiPresetsHaveTheDocumentedWindowConfiguredForRuntime() {
        val models = OfficialModelCatalog.modelsForProvider(BuiltinProviders.providerById(BuiltinProviders.OPENAI_ID)!!)
        assertEquals(setOf("gpt-6.1-sol", "gpt-6-luna", "gpt-6-astra"), models.mapTo(mutableSetOf()) { it.modelId })
        models.forEach { model ->
            assertEquals(1_050_000, model.contextWindow)
            assertEquals(1_050_000, model.effectiveContextWindow)
            assertEquals(64_000, model.copy(contextWindowOverride = 64_000).effectiveContextWindow)
        }
    }

    @Test
    fun revisionOnlyOffersNewModelsAndEveryModelIdIsUnique() {
        BuiltinProviders.PROVIDERS.forEach { provider ->
            val models = OfficialModelCatalog.modelsForProvider(provider)
            val added = OfficialModelCatalog.modelsAddedSince(provider, revision = 0)

            assertEquals(models.size, models.map { it.modelId.lowercase() }.toSet().size)
            assertEquals(models.indices.toList(), models.map { it.sortOrder })
            assertTrue(models.all { it.source == ModelSource.CATALOG })
            assertTrue(added.all { addition -> models.any { it.modelId == addition.modelId } })
            assertTrue(OfficialModelCatalog.modelsAddedSince(provider, OfficialModelCatalog.CURRENT_REVISION).isEmpty())
        }
    }

    @Test
    fun newPresetsUseCurrentPlatformIdsAndCapabilities() {
        fun models(providerId: String) = OfficialModelCatalog.modelsForProvider(
            BuiltinProviders.providerById(providerId)!!
        ).associateBy { it.modelId }

        assertEquals(setOf("gpt-6.1-sol", "gpt-6-luna", "gpt-6-astra"), models(BuiltinProviders.OPENAI_ID).keys)
        assertEquals(1_050_000, models(BuiltinProviders.OPENAI_ID).getValue("gpt-6.1-sol").contextWindow)
        assertEquals(1_050_000, models(BuiltinProviders.OPENAI_ID).getValue("gpt-6-astra").contextWindow)
        assertTrue(models(BuiltinProviders.ANTHROPIC_ID).getValue("claude-opus-5-5").supportsTools)
        assertTrue(models(BuiltinProviders.BAILIAN_ID).getValue("qwen3.8-flash").supportsVision)
        assertFalse("video" in models(BuiltinProviders.BAILIAN_ID).getValue("kimi-k3").inputModalities)
        assertTrue(models(BuiltinProviders.DEEPSEEK_ID).getValue("deepseek-flash").supportsVision)
        assertFalse("deepseek-v4-flash" in models(BuiltinProviders.DEEPSEEK_ID))
        assertFalse("kimi-k2.5" in models(BuiltinProviders.KIMI_ID))
        assertTrue("audio" in models(BuiltinProviders.MIMO_ID).getValue("mimo-v2.6-pro").inputModalities)
        assertTrue("video" in models(BuiltinProviders.MINIMAX_ID).getValue("MiniMax-M3").inputModalities)
        assertEquals(1_000_000, models(BuiltinProviders.STEPFUN_ID).getValue("step-5-preview").contextWindow)
    }

    @Test
    fun enrichMergesCuratedGeminiModelsWithFullCapabilitiesAndWindows() {
        val rawModels = listOf(
            Model(id = "m1", modelId = "gemini-3.8-flash", displayName = ""),
            Model(id = "m1-legacy", modelId = "gemini-3.8-flash-tiered", displayName = ""),
            Model(id = "m2", modelId = "gemini-3.1-flash-image", displayName = ""),
            Model(id = "m3", modelId = "gemini-3-pro-image", displayName = ""),
            Model(id = "m4", modelId = "gemini-omni-1.2-flash", displayName = ""),
            Model(id = "m5", modelId = "gemini-4-hydrogen", displayName = ""),
        )
        val enriched = OfficialModelCatalog.enrich(io.github.mangi.eta.data.model.ProviderSourceTypes.GEMINI, rawModels).associateBy { it.modelId }

        val flash = enriched.getValue("gemini-3.8-flash")
        assertEquals(1_048_576, flash.contextWindow)
        assertEquals("Gemini 3.8 Flash", flash.displayName)
        assertTrue(flash.toolCall == true)
        assertTrue(flash.reasoning == true)
        assertTrue(flash.inputModalities.containsAll(listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "audio", "video")))

        val tiered = enriched.getValue("gemini-3.8-flash-tiered")
        assertEquals(1_048_576, tiered.contextWindow)
        assertTrue(tiered.toolCall == true)
        assertFalse(tiered.reasoning == true)
        assertNull(tiered.reasoningCapabilities)
        assertTrue(tiered.inputModalities.containsAll(listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY, "audio", "video")))

        val flashImage = enriched.getValue("gemini-3.1-flash-image")
        assertEquals(128_000, flashImage.contextWindow)
        assertFalse(flashImage.toolCall == true)
        assertTrue(flashImage.reasoning == true)
        assertEquals(
            listOf(io.github.mangi.eta.data.model.ReasoningEffort.MINIMAL, io.github.mangi.eta.data.model.ReasoningEffort.HIGH),
            requireNotNull(flashImage.reasoningCapabilities).supportedEfforts,
        )
        assertEquals(listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY), flashImage.outputModalities)

        val proImage = enriched.getValue("gemini-3-pro-image")
        assertEquals(128_000, proImage.contextWindow)
        assertFalse(proImage.toolCall == true)
        assertFalse(proImage.reasoning == true)
        assertNull(proImage.reasoningCapabilities)
        assertEquals(listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY), proImage.outputModalities)

        val omniVideo = enriched.getValue("gemini-omni-1.2-flash")
        assertEquals(128_000, omniVideo.contextWindow)
        assertFalse(omniVideo.toolCall == true)
        assertFalse(omniVideo.reasoning == true)
        assertNull(omniVideo.reasoningCapabilities)
        assertEquals(listOf("video"), omniVideo.outputModalities)

        val hydrogen = enriched.getValue("gemini-4-hydrogen")
        assertEquals(1_048_576, hydrogen.contextWindow)
        assertTrue(hydrogen.toolCall == true)
        assertTrue(hydrogen.reasoning == true)
        assertEquals(
            listOf(
                io.github.mangi.eta.data.model.ReasoningEffort.LOW,
                io.github.mangi.eta.data.model.ReasoningEffort.MEDIUM,
                io.github.mangi.eta.data.model.ReasoningEffort.HIGH,
                io.github.mangi.eta.data.model.ReasoningEffort.XHIGH,
            ),
            requireNotNull(hydrogen.reasoningCapabilities).supportedEfforts,
        )
    }
}
