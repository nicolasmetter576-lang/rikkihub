package me.rerere.rikkihub.ui.pages.setting

import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BuiltInToolsSupportTest {
    private fun assertMatrix(
        provider: ProviderSetting?,
        search: BuiltInToolSupport,
        urlContext: BuiltInToolSupport,
        imageGeneration: BuiltInToolSupport,
        modelType: ModelType = ModelType.CHAT,
    ) {
        assertEquals("Search", search, builtInToolSupport(BuiltInTools.Search, provider, modelType))
        assertEquals("UrlContext", urlContext, builtInToolSupport(BuiltInTools.UrlContext, provider, modelType))
        assertEquals(
            "ImageGeneration",
            imageGeneration,
            builtInToolSupport(BuiltInTools.ImageGeneration, provider, modelType),
        )
    }

    @Test
    fun `covers all provider protocols and non-chat models`() {
        // 1. Google Gemini generateContent / Vertex
        assertMatrix(
            provider = ProviderSetting.Google(useInteractionsApi = false),
            search = BuiltInToolSupport.SUPPORTED,
            urlContext = BuiltInToolSupport.SUPPORTED,
            imageGeneration = BuiltInToolSupport.GOOGLE_IMAGE,
        )
        // 2. Google Interactions API
        assertMatrix(
            provider = ProviderSetting.Google(useInteractionsApi = true),
            search = BuiltInToolSupport.SUPPORTED,
            urlContext = BuiltInToolSupport.SUPPORTED,
            imageGeneration = BuiltInToolSupport.GOOGLE_IMAGE,
        )
        // 3. OpenAI Responses API
        assertMatrix(
            provider = ProviderSetting.OpenAI(useResponseApi = true),
            search = BuiltInToolSupport.SUPPORTED,
            urlContext = BuiltInToolSupport.IGNORED,
            imageGeneration = BuiltInToolSupport.SUPPORTED,
        )
        // 4. OpenAI Chat Completions API
        assertMatrix(
            provider = ProviderSetting.OpenAI(useResponseApi = false),
            search = BuiltInToolSupport.IGNORED,
            urlContext = BuiltInToolSupport.IGNORED,
            imageGeneration = BuiltInToolSupport.IGNORED,
        )
        // 5. Codex OAuth
        assertMatrix(
            provider = ProviderSetting.Codex(),
            search = BuiltInToolSupport.SUPPORTED,
            urlContext = BuiltInToolSupport.IGNORED,
            imageGeneration = BuiltInToolSupport.SUPPORTED,
        )
        // 6. ChatGPT (SIWC)
        assertMatrix(
            provider = ProviderSetting.Siwc(),
            search = BuiltInToolSupport.SUPPORTED,
            urlContext = BuiltInToolSupport.IGNORED,
            imageGeneration = BuiltInToolSupport.IGNORED,
        )
        // 7. Claude Messages
        assertMatrix(
            provider = ProviderSetting.Claude(),
            search = BuiltInToolSupport.SUPPORTED,
            urlContext = BuiltInToolSupport.IGNORED,
            imageGeneration = BuiltInToolSupport.IGNORED,
        )
        // 8. Devin
        assertMatrix(
            provider = ProviderSetting.Devin(),
            search = BuiltInToolSupport.IGNORED,
            urlContext = BuiltInToolSupport.IGNORED,
            imageGeneration = BuiltInToolSupport.IGNORED,
        )
        // 9. Antigravity cloud OAuth
        assertMatrix(
            provider = ProviderSetting.Antigravity(),
            search = BuiltInToolSupport.ANTIGRAVITY,
            urlContext = BuiltInToolSupport.ANTIGRAVITY,
            imageGeneration = BuiltInToolSupport.IGNORED,
        )
        // 10. Antigravity local CLI
        assertMatrix(
            provider = ProviderSetting.AntigravityCli(),
            search = BuiltInToolSupport.IGNORED,
            urlContext = BuiltInToolSupport.IGNORED,
            imageGeneration = BuiltInToolSupport.IGNORED,
        )
        // 11. Unknown / null provider remains neutral without restriction hints
        assertMatrix(
            provider = null,
            search = BuiltInToolSupport.NEUTRAL,
            urlContext = BuiltInToolSupport.NEUTRAL,
            imageGeneration = BuiltInToolSupport.NEUTRAL,
        )
        // 12. Non-chat models always mark all built-in chat tools ignored
        assertMatrix(
            provider = ProviderSetting.Google(),
            search = BuiltInToolSupport.IGNORED,
            urlContext = BuiltInToolSupport.IGNORED,
            imageGeneration = BuiltInToolSupport.IGNORED,
            modelType = ModelType.IMAGE,
        )
        assertMatrix(
            provider = ProviderSetting.Codex(),
            search = BuiltInToolSupport.IGNORED,
            urlContext = BuiltInToolSupport.IGNORED,
            imageGeneration = BuiltInToolSupport.IGNORED,
            modelType = ModelType.EMBEDDING,
        )
    }

    @Test
    fun `maps support states to expected string resources`() {
        assertNull(BuiltInToolSupport.SUPPORTED.hintRes())
        assertNull(BuiltInToolSupport.NEUTRAL.hintRes())
        assertEquals(R.string.setting_builtin_ignored, BuiltInToolSupport.IGNORED.hintRes())
        assertEquals(R.string.setting_builtin_google_image, BuiltInToolSupport.GOOGLE_IMAGE.hintRes())
        assertEquals(R.string.setting_builtin_antigravity, BuiltInToolSupport.ANTIGRAVITY.hintRes())
    }
}
