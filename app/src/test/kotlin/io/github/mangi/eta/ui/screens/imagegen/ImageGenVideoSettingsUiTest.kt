package io.github.mangi.eta.ui.screens.imagegen

import android.content.Context
import android.content.res.Configuration
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.GeminiVideoConfig
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenModelPresets
import io.github.mangi.eta.data.repository.LinkableGeminiVideoProvider
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImageGenVideoSettingsUiTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun mergeGeminiVideoPresetsPutsDiscoveredModelsFirstAndDeduplicatesCaseInsensitively() {
        val discoveredOmni = VideoGenModelPresets.resolveCapability(
            VideoGenBackend.GEMINI,
            "GEMINI-OMNI-1.2-FLASH",
        ).copy(id = "GEMINI-OMNI-1.2-FLASH", label = "AIStudio Omni 1.2")
        val discoveredCustom = VideoGenModelPresets.resolveCapability(
            VideoGenBackend.GEMINI,
            "veo-3.1-custom-preview",
        ).copy(id = "veo-3.1-custom-preview", label = "Veo Custom")
        val provider = LinkableGeminiVideoProvider(
            id = "aistudio",
            name = "AIStudio",
            baseUrl = "https://aistudio.example.com",
            endpointMode = GeminiEndpointMode.GENERATE_CONTENT,
            hasApiKey = true,
            videoModels = listOf(discoveredCustom, discoveredOmni),
        )

        val merged = mergeGeminiVideoPresets(provider)
        assertEquals("veo-3.1-custom-preview", merged[0].id)
        assertEquals("GEMINI-OMNI-1.2-FLASH", merged[1].id)
        assertEquals("AIStudio Omni 1.2", merged[1].label)
        assertEquals(1, merged.count { it.id.equals("gemini-omni-1.2-flash", ignoreCase = true) })
        assertTrue(merged.any { it.id == "veo-3.1-generate-preview" })
        assertEquals(VideoGenModelPresets.GEMINI.size + 1, merged.size)
    }

    @Test
    fun resolveGeminiVideoModelForProviderPrefersDiscoveredOrFallbackDefault() {
        val discoveredVeo = VideoGenModelPresets.resolveCapability(
            VideoGenBackend.GEMINI,
            "veo-3.1-generate-preview",
        )
        val providerWithVeo = LinkableGeminiVideoProvider(
            id = "aistudio",
            name = "AIStudio",
            baseUrl = "https://aistudio.example.com",
            endpointMode = GeminiEndpointMode.GENERATE_CONTENT,
            hasApiKey = true,
            videoModels = listOf(discoveredVeo),
        )

        assertEquals(
            "veo-3.1-generate-preview",
            resolveGeminiVideoModelForProvider("", providerWithVeo),
        )
        assertEquals(
            "veo-3.1-generate-preview",
            resolveGeminiVideoModelForProvider("gemini-omni-1.2-flash", providerWithVeo),
        )
        assertEquals(
            GeminiVideoConfig.DEFAULT_MODEL,
            resolveGeminiVideoModelForProvider("", null),
        )
        assertEquals(
            GeminiVideoConfig.DEFAULT_MODEL,
            resolveGeminiVideoModelForProvider("omni-1.2", null),
        )
        assertEquals(
            "veo-3.1-fast-generate-preview",
            resolveGeminiVideoModelForProvider("veo-3.1-fast-generate-preview", null),
        )
    }

    @Test
    fun videoGeminiAndResolutionStringsExistAcrossAllThreeLocales() {
        assertEquals("Google Gemini", localizedString("en-US", R.string.videogen_backend_gemini))
        assertEquals("Google Gemini", localizedString("zh-CN", R.string.videogen_backend_gemini))
        assertEquals("Google Gemini", localizedString("zh-TW", R.string.videogen_backend_gemini))

        assertEquals("360p Standard", localizedString("en-US", R.string.videogen_resolution_360p))
        assertEquals("720p HD", localizedString("en-US", R.string.videogen_resolution_720p))
        assertEquals("1080p Full HD", localizedString("en-US", R.string.videogen_resolution_1080p))
        assertEquals("4K Ultra HD", localizedString("en-US", R.string.videogen_resolution_4k))

        assertEquals("360p 标准", localizedString("zh-CN", R.string.videogen_resolution_360p))
        assertEquals("720p 高清", localizedString("zh-CN", R.string.videogen_resolution_720p))
        assertEquals("1080p 超清", localizedString("zh-CN", R.string.videogen_resolution_1080p))
        assertEquals("4K 极清", localizedString("zh-CN", R.string.videogen_resolution_4k))

        assertEquals("360p 標準", localizedString("zh-TW", R.string.videogen_resolution_360p))
        assertEquals("720p 高畫質", localizedString("zh-TW", R.string.videogen_resolution_720p))
        assertEquals("1080p 超清", localizedString("zh-TW", R.string.videogen_resolution_1080p))
        assertEquals("4K 極清", localizedString("zh-TW", R.string.videogen_resolution_4k))

        assertEquals(
            "Google AI Studio (GenerateContent API)",
            localizedString("en-US", R.string.imagegen_gemini_endpoint_generate_content),
        )
        assertEquals(
            "Google AI Studio（GenerateContent API）",
            localizedString("zh-CN", R.string.imagegen_gemini_endpoint_generate_content),
        )
        assertEquals(
            "Google AI Studio（GenerateContent API）",
            localizedString("zh-TW", R.string.imagegen_gemini_endpoint_generate_content),
        )

        for (locale in listOf("en-US", "zh-CN", "zh-TW")) {
            assertTrue(localizedString(locale, R.string.videogen_gemini_connection_source).isNotBlank())
            assertTrue(localizedString(locale, R.string.videogen_gemini_link_auto_match).isNotBlank())
            assertTrue(localizedString(locale, R.string.videogen_gemini_link_standalone).isNotBlank())
            assertTrue(localizedString(locale, R.string.videogen_error_gemini_requires_api_key).isNotBlank())
            assertTrue(localizedString(locale, R.string.videogen_error_gemini_endpoint_required).isNotBlank())
            assertTrue(localizedString(locale, R.string.videogen_gemini_field_base_url).contains("generativelanguage.googleapis.com"))
        }
    }

    @Suppress("DEPRECATION")
    private fun localizedString(languageTag: String, resourceId: Int): String {
        val resources = context.resources
        val configuration = Configuration(resources.configuration).apply {
            setLocale(Locale.forLanguageTag(languageTag))
        }
        resources.updateConfiguration(configuration, resources.displayMetrics)
        return resources.getString(resourceId)
    }
}
