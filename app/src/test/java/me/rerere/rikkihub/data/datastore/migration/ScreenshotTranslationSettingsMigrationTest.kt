package me.rerere.rikkihub.data.datastore.migration

import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.assistive.AssistiveActionRef
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.assistive.AssistiveBallExportBundle
import me.rerere.rikkihub.data.assistive.AssistiveBuiltInAction
import me.rerere.rikkihub.data.assistive.AssistiveGestureBindings
import me.rerere.rikkihub.data.assistive.AssistiveProfile
import me.rerere.rikkihub.data.datastore.ScreenshotOcrMode
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.settingsCollections
import me.rerere.rikkihub.data.datastore.settingsObjects
import me.rerere.rikkihub.ui.components.ai.reorderFavoriteModelsById
import me.rerere.rikkihub.ui.components.ai.selectableFor
import me.rerere.rikkihub.ui.pages.setting.isScreenshotVisionModelSelectable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ScreenshotTranslationSettingsMigrationTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun oldSettingsJsonWithoutScreenshotFieldsDefaultsSafely() {
        val decoded = json.decodeFromString<Settings>("{}")
        assertEquals(ScreenshotOcrMode.VISION_MODEL, decoded.screenshotOcrMode)
        assertNull(decoded.translateVisionModelId)
    }

    @Test
    fun screenshotOcrModeFromStorageHandlesKnownAndUnknownValues() {
        assertEquals(ScreenshotOcrMode.VISION_MODEL, ScreenshotOcrMode.fromStorage("vision_model"))
        assertEquals(ScreenshotOcrMode.OFFLINE_PADDLE, ScreenshotOcrMode.fromStorage("offline_paddle"))
        assertEquals(ScreenshotOcrMode.OFFLINE_PADDLE, ScreenshotOcrMode.fromStorage("OFFLINE_PADDLE"))
        assertEquals(ScreenshotOcrMode.VISION_MODEL, ScreenshotOcrMode.fromStorage("unknown_future_mode"))
        assertEquals(ScreenshotOcrMode.VISION_MODEL, ScreenshotOcrMode.fromStorage(null))
    }

    @Test
    fun ledgerUsesNonNullSentinelForClearedVisionModelAndTracksModelSlots() {
        val visionId = Uuid.random()
        val cleared = Settings(translateVisionModelId = null)
        val bound = Settings(translateVisionModelId = visionId)

        assertEquals("FOLLOW_TRANSLATE", settingsObjects(cleared)["setting:translateVisionModelId"])
        assertEquals(visionId.toString(), settingsObjects(bound)["setting:translateVisionModelId"])
        assertTrue(visionId in settingsCollections(bound).getValue("defaults.modelSlots"))
        assertFalse(visionId in settingsCollections(cleared).getValue("defaults.modelSlots"))
    }

    @Test
    fun screenshotVisionModelFilterRequiresChatImageInputTextOutputAndNonQwenMt() {
        val visionChat = Model(
            id = Uuid.random(),
            modelId = "gpt-4o",
            displayName = "GPT-4o",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            outputModalities = listOf(Modality.TEXT),
        )
        val textOnly = Model(
            id = Uuid.random(),
            modelId = "deepseek-chat",
            displayName = "DeepSeek",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT),
            outputModalities = listOf(Modality.TEXT),
        )
        val imageOutOnly = Model(
            id = Uuid.random(),
            modelId = "img-only",
            displayName = "Image Out Only",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.IMAGE),
            outputModalities = listOf(Modality.IMAGE),
        )
        val qwenMt = Model(
            id = Uuid.random(),
            modelId = "qwen-mt-turbo",
            displayName = "Qwen MT",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            outputModalities = listOf(Modality.TEXT),
        )
        val provider = ProviderSetting.OpenAI(
            enabled = true,
            name = "Test",
            apiKey = "k",
            baseUrl = "https://example.com/v1",
            models = listOf(visionChat, textOnly, imageOutOnly, qwenMt),
        )
        val allProviders = listOf(provider)
        assertTrue(isScreenshotVisionModelSelectable(visionChat, provider, allProviders))
        assertFalse(isScreenshotVisionModelSelectable(textOnly, provider, allProviders))
        assertFalse(isScreenshotVisionModelSelectable(imageOutOnly, provider, allProviders))
        assertFalse(isScreenshotVisionModelSelectable(qwenMt, provider, allProviders))

        val selected = allProviders.selectableFor(ModelType.CHAT) { m, p ->
            isScreenshotVisionModelSelectable(m, p, allProviders)
        }
        assertEquals(1, selected.size)
    }

    @Test
    fun reorderFavoriteModelsByIdMovesOnlyTargetIdsWithoutShiftingFilteredSiblings() {
        val a = Uuid.random()
        val hidden = Uuid.random()
        val b = Uuid.random()
        val c = Uuid.random()
        val initial = listOf(a, hidden, b, c)

        val moved = reorderFavoriteModelsById(initial, fromId = a, toId = b)
        assertEquals(listOf(hidden, b, a, c), moved)

        val missing = reorderFavoriteModelsById(initial, fromId = a, toId = Uuid.random())
        assertEquals(initial, missing)
    }

    @Test
    fun assistiveBallExportBundleRoundTripsScreenshotTranslateAction() {
        val config = AssistiveBallConfig(
            externalProfile = AssistiveProfile(
                gestures = AssistiveGestureBindings(
                    doubleTap = AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.SCREENSHOT_TRANSLATE),
                ),
            ),
        )
        val encoded = AssistiveBallExportBundle.encode(config)
        val result = AssistiveBallExportBundle.decode(encoded)
        assertEquals(
            AssistiveActionRef.BuiltIn(AssistiveBuiltInAction.SCREENSHOT_TRANSLATE),
            result.config.externalProfile.gestures.doubleTap,
        )
    }
}
