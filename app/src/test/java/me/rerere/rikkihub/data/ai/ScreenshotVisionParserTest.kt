package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenshotVisionParserTest {

    @Test
    fun `clean JSON streaming yields incremental progress and final complete result`() {
        assertNull(ScreenshotVisionParser.parseStreaming("{\"empty\":false"))
        assertEquals(
            ScreenshotVisionProgress(sourceText = "Hel", translatedText = ""),
            ScreenshotVisionParser.parseStreaming("{\"empty\":false,\"source\":\"Hel"),
        )
        assertEquals(
            ScreenshotVisionProgress(sourceText = "Hello", translatedText = "你"),
            ScreenshotVisionParser.parseStreaming("{\"empty\":false,\"source\":\"Hello\",\"translation\":\"你"),
        )

        val finalJson = "{\"empty\":false,\"source\":\"Hello\",\"translation\":\"你好\"}"
        assertEquals(
            ScreenshotVisionParsed.Complete(sourceText = "Hello", translatedText = "你好"),
            ScreenshotVisionParser.parseFinal(finalJson, finishReason = "stop"),
        )
    }

    @Test
    fun `JSON wrapped in markdown fences parses both streaming and final`() {
        val streaming = "```json\n{\"empty\":false,\"source\":\"Good morning\",\"translation\":\"早"
        assertEquals(
            ScreenshotVisionProgress(sourceText = "Good morning", translatedText = "早"),
            ScreenshotVisionParser.parseStreaming(streaming),
        )

        val fenced = "```json\n{\"empty\":false,\"source\":\"Good morning\",\"translation\":\"早上好\"}\n```"
        assertEquals(
            ScreenshotVisionParsed.Complete(sourceText = "Good morning", translatedText = "早上好"),
            ScreenshotVisionParser.parseFinal(fenced, finishReason = "stop"),
        )
    }

    @Test
    fun `JSON containing literal tags, escaped quotes, newlines, and unicode escapes parses unambiguously`() {
        val partialUnicode = "{\"empty\":false,\"source\":\"Hi\\u4f"
        assertEquals(
            ScreenshotVisionProgress(sourceText = "Hi", translatedText = ""),
            ScreenshotVisionParser.parseStreaming(partialUnicode),
        )

        val payload = """{"empty":false,"source":"Use <source> & </translation>\nSay \"hi\"","translation":"使用 <source> 和 </translation>\n说 \"嗨\""}"""
        assertEquals(
            ScreenshotVisionParsed.Complete(
                sourceText = "Use <source> & </translation>\nSay \"hi\"",
                translatedText = "使用 <source> 和 </translation>\n说 \"嗨\"",
            ),
            ScreenshotVisionParser.parseFinal(payload, finishReason = "end_turn"),
        )
    }

    @Test
    fun `top level empty JSON and empty tag return EmptyScreen`() {
        assertNull(ScreenshotVisionParser.parseStreaming("{\"empty\":true"))
        assertEquals(
            ScreenshotVisionParsed.EmptyScreen,
            ScreenshotVisionParser.parseFinal("{\"empty\":true,\"source\":\"\",\"translation\":\"\"}", "stop"),
        )
        assertEquals(
            ScreenshotVisionParsed.EmptyScreen,
            ScreenshotVisionParser.parseFinal("{\"empty\":true}", "stop"),
        )
        assertEquals(
            ScreenshotVisionParsed.EmptyScreen,
            ScreenshotVisionParser.parseFinal("{\"empty\":false,\"source\":\"\",\"translation\":\"\"}", "stop"),
        )
        assertEquals(
            ScreenshotVisionParsed.EmptyScreen,
            ScreenshotVisionParser.parseFinal("<empty/>", "stop"),
        )
        assertEquals(
            ScreenshotVisionParsed.EmptyScreen,
            ScreenshotVisionParser.parseFinal("```\n<empty />\n```", "stop"),
        )
    }

    @Test
    fun `length finishReason with truncated JSON or unclosed tag returns Truncated instead of Complete`() {
        val truncatedJson = "{\"empty\":false,\"source\":\"Long article\",\"translation\":\"长文"
        val jsonResult = ScreenshotVisionParser.parseFinal(truncatedJson, finishReason = "length")
        assertEquals(
            ScreenshotVisionParsed.Truncated(partialSource = "Long article", partialTranslation = "长文"),
            jsonResult,
        )

        val truncatedMaxTokens = ScreenshotVisionParser.parseFinal(truncatedJson, finishReason = "MAX_TOKENS")
        assertTrue(truncatedMaxTokens is ScreenshotVisionParsed.Truncated)

        val unclosedTag = "<source>Hello</source>\n<translation>你好世"
        val tagResult = ScreenshotVisionParser.parseFinal(unclosedTag, finishReason = "length")
        assertEquals(
            ScreenshotVisionParsed.Truncated(partialSource = "Hello", partialTranslation = "你好世"),
            tagResult,
        )

        val truncatedPlain = "一段被截断的纯文本译文"
        assertEquals(
            ScreenshotVisionParsed.Truncated(partialSource = "", partialTranslation = truncatedPlain),
            ScreenshotVisionParser.parseFinal(truncatedPlain, finishReason = "length"),
        )
    }

    @Test
    fun `fallback source and translation XML tags parse cleanly in streaming and final`() {
        assertEquals(
            ScreenshotVisionProgress(sourceText = "Hello", translatedText = ""),
            ScreenshotVisionParser.parseStreaming("<source>Hello</so"),
        )
        assertEquals(
            ScreenshotVisionProgress(sourceText = "Hello", translatedText = "你好"),
            ScreenshotVisionParser.parseStreaming("<source>Hello</source>\n<translation>你好</tr"),
        )
        assertEquals(
            ScreenshotVisionParsed.Complete(sourceText = "Hello", translatedText = "你好"),
            ScreenshotVisionParser.parseFinal("<source>Hello</source>\n<translation>你好</translation>", "stop"),
        )
    }

    @Test
    fun `translation-only non-truncated fallback returns Complete with empty source`() {
        assertEquals(
            ScreenshotVisionParsed.Complete(sourceText = "", translatedText = "你好，世界"),
            ScreenshotVisionParser.parseFinal("你好，世界", finishReason = "stop"),
        )
        assertEquals(
            ScreenshotVisionParsed.Complete(sourceText = "", translatedText = "你好，世界"),
            ScreenshotVisionParser.parseFinal("<translation>你好，世界</translation>", finishReason = "stop"),
        )
        assertEquals(
            ScreenshotVisionParsed.Complete(sourceText = "", translatedText = "你好，世界"),
            ScreenshotVisionParser.parseFinal("{\"empty\":false,\"source\":\"\",\"translation\":\"你好，世界\"}", "stop"),
        )
    }

    @Test
    fun `only replies without a usable translation return ProtocolError`() {
        val blank = ScreenshotVisionParser.parseFinal("   ", finishReason = "stop")
        assertEquals(ScreenshotVisionParsed.ProtocolError(3), blank)

        listOf("I'm sorry, I can't help you with that.", "抱歉，我无法查看这张图片内容。", "[菜单] 设置").forEach { text ->
            assertEquals(
                ScreenshotVisionParsed.Complete(sourceText = "", translatedText = text),
                ScreenshotVisionParser.parseFinal(text, finishReason = "stop"),
            )
        }
        val array = """[{"text":"a"}]"""
        assertEquals(
            ScreenshotVisionParsed.ProtocolError(array.length),
            ScreenshotVisionParser.parseFinal(array, finishReason = "stop"),
        )

        val brokenJson = "{\"empty\":false,\"source\":\"SECRET_PAYLOAD"
        val brokenJsonParsed = ScreenshotVisionParser.parseFinal(brokenJson, finishReason = "stop")
        assertEquals(ScreenshotVisionParsed.ProtocolError(brokenJson.length), brokenJsonParsed)
        assertFalse(brokenJsonParsed.toString().contains("SECRET_PAYLOAD"))

        assertEquals(
            ScreenshotVisionParsed.Truncated("Hello", "你好"),
            ScreenshotVisionParser.parseFinal("<source>Hello</source><translation>你好", finishReason = "stop"),
        )
        assertEquals(
            ScreenshotVisionParsed.Truncated("Hello", "你好"),
            ScreenshotVisionParser.parseFinal("""{"empty":false,"source":"Hello","translation":"你好""", finishReason = "stop"),
        )
        assertEquals(
            ScreenshotVisionParsed.Truncated("Hello", "你好"),
            ScreenshotVisionParser.parseFinal("{\"empty\":false,\"source\":\"Hello\",\"translation\":\"你好\"", finishReason = "stop"),
        )
        assertEquals(
            ScreenshotVisionParsed.Complete("Hello", "你好"),
            ScreenshotVisionParser.parseFinal("""{"empty":"no","source":"Hello","translation":"你好"} Done.""", finishReason = "stop"),
        )
        val sourceOnly = "<source>Hello</source>"
        assertEquals(
            ScreenshotVisionParsed.ProtocolError(sourceOnly.length),
            ScreenshotVisionParser.parseFinal(sourceOnly, finishReason = "stop"),
        )

        val unknownJson = "{\"error\":\"bad request\"}"
        assertEquals(
            ScreenshotVisionParsed.ProtocolError(unknownJson.length),
            ScreenshotVisionParser.parseFinal(unknownJson, finishReason = "stop"),
        )

        val filtered = ScreenshotVisionParser.parseFinal("{\"empty\":false,\"source\":\"a\",\"translation\":\"b\"}", "content_filter")
        assertTrue(filtered is ScreenshotVisionParsed.ProtocolError)

        val garbage = "... ??? ---"
        assertEquals(
            ScreenshotVisionParsed.ProtocolError(garbage.length),
            ScreenshotVisionParser.parseFinal(garbage, finishReason = "stop"),
        )
    }

    @Test
    fun `supportsScreenshotVision and resolveScreenshotVisionModel respect saved selections regardless of list visibility and enforce modalities`() {
        val visionModel = Model(
            modelId = "gpt-4o",
            displayName = "GPT-4o",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            outputModalities = listOf(Modality.TEXT),
        )
        val imageOnlyOutputModel = visionModel.copy(
            id = Uuid.random(),
            outputModalities = listOf(Modality.IMAGE),
        )
        val qwenMtModel = visionModel.copy(
            id = Uuid.random(),
            modelId = "qwen-mt-plus",
        )
        val disabledOverwriteModel = visionModel.copy(
            id = Uuid.random(),
            providerOverwrite = ProviderSetting.OpenAI(enabled = false),
        )

        val enabledProvider = ProviderSetting.OpenAI(
            enabled = true,
            models = listOf(visionModel, imageOnlyOutputModel, qwenMtModel, disabledOverwriteModel),
        )
        val disabledOwnerModel = visionModel.copy(id = Uuid.random())
        val disabledProvider = ProviderSetting.OpenAI(
            enabled = false,
            models = listOf(disabledOwnerModel),
        )

        assertTrue(visionModel.supportsScreenshotVision(enabledProvider))
        assertFalse(imageOnlyOutputModel.supportsScreenshotVision(enabledProvider))
        assertFalse(qwenMtModel.supportsScreenshotVision(enabledProvider))
        assertTrue(visionModel.supportsScreenshotVision(disabledProvider))

        val validSettings = Settings(
            init = false,
            translateModeId = imageOnlyOutputModel.id,
            translateVisionModelId = visionModel.id,
            providers = listOf(enabledProvider, disabledProvider),
        )
        val (resolvedModel, resolvedProvider) = TranslationHandler.resolveScreenshotVisionModel(validSettings)
        assertEquals(visionModel.id, resolvedModel.id)
        assertEquals(enabledProvider.id, resolvedProvider.id)

        val fallbackSettings = validSettings.copy(
            translateModeId = visionModel.id,
            translateVisionModelId = null,
        )
        assertEquals(visionModel.id, TranslationHandler.resolveScreenshotVisionModel(fallbackSettings).first.id)

        for (saved in listOf(disabledOverwriteModel, disabledOwnerModel)) {
            assertEquals(saved.id, TranslationHandler.resolveScreenshotVisionModel(validSettings.copy(translateVisionModelId = saved.id)).first.id)
        }
        for (badId in listOf(imageOnlyOutputModel.id, qwenMtModel.id)) {
            val badSettings = validSettings.copy(translateVisionModelId = badId)
            val err = runCatching { TranslationHandler.resolveScreenshotVisionModel(badSettings) }.exceptionOrNull()
            assertTrue("Expected VisionModelUnsupportedException for $badId", err is VisionModelUnsupportedException)
        }
    }

    @Test
    fun `runner translateScreenshotImage records effective vision model id and skips history for translation-only or empty`() = runTest {
        val translateModelId = Uuid.random()
        val visionModelId = Uuid.random()
        val recorded = mutableListOf<Triple<String, String, Uuid>>()

        fun runnerFor(event: ScreenshotVisionStreamEvent.Completed) = TranslationRunner(
            readSettings = {
                Settings(
                    init = false,
                    translateModeId = translateModelId,
                    translateVisionModelId = visionModelId,
                    translateTargetLanguage = "zh-CN",
                )
            },
            streamTranslation = { _, _, _ -> flowOf() },
            recordHistory = { src, dst, _, modelId -> recorded += Triple(src, dst, modelId) },
            streamVisionTranslation = { _, _, _ ->
                flowOf(
                    ScreenshotVisionStreamEvent.Partial(ScreenshotVisionProgress("Hi", "嗨")),
                    event,
                )
            },
        )

        val updates = mutableListOf<ScreenshotVisionProgress>()
        val completeOutcome = runnerFor(
            ScreenshotVisionStreamEvent.Completed(
                ScreenshotVisionParsed.Complete("Hello", "你好"),
                visionModelId,
            )
        ).translateScreenshotImage(
            imageDataUri = "data:image/jpeg;base64,AA==",
            targetLanguage = Locale.SIMPLIFIED_CHINESE,
            onStreamUpdate = updates::add,
        )
        assertTrue(completeOutcome is ScreenshotVisionOutcome.Translated)
        assertEquals(listOf(ScreenshotVisionProgress("Hi", "嗨")), updates)
        assertEquals(listOf(Triple("Hello", "你好", visionModelId)), recorded)

        // Translation-only skips history
        recorded.clear()
        val translationOnly = runnerFor(
            ScreenshotVisionStreamEvent.Completed(
                ScreenshotVisionParsed.Complete("", "仅译文"),
                visionModelId,
            )
        ).translateScreenshotImage(
            imageDataUri = "data:image/jpeg;base64,AA==",
            onStreamUpdate = {},
        )
        assertTrue(translationOnly is ScreenshotVisionOutcome.Translated)
        assertEquals("仅译文", (translationOnly as ScreenshotVisionOutcome.Translated).translatedText)
        assertTrue(recorded.isEmpty())

        // EmptyScreen skips history
        val emptyOutcome = runnerFor(
            ScreenshotVisionStreamEvent.Completed(ScreenshotVisionParsed.EmptyScreen, visionModelId)
        ).translateScreenshotImage(
            imageDataUri = "data:image/jpeg;base64,AA==",
            onStreamUpdate = {},
        )
        assertEquals(ScreenshotVisionOutcome.EmptyScreen, emptyOutcome)
        assertTrue(recorded.isEmpty())

        // A partial translation is shown as incomplete and skips history
        val partial = runnerFor(
            ScreenshotVisionStreamEvent.Completed(ScreenshotVisionParsed.Truncated("Hello", "你"), visionModelId)
        ).translateScreenshotImage(imageDataUri = "data:image/jpeg;base64,AA==", onStreamUpdate = {})
        assertEquals("你", (partial as ScreenshotVisionOutcome.Translated).translatedText)
        assertTrue(partial.incomplete)
        assertTrue(recorded.isEmpty())

        // Truncated without any translation throws ScreenshotVisionTruncatedException and skips history
        val truncatedErr = runCatching {
            runnerFor(
                ScreenshotVisionStreamEvent.Completed(
                    ScreenshotVisionParsed.Truncated("Hello", ""),
                    visionModelId,
                )
            ).translateScreenshotImage(
                imageDataUri = "data:image/jpeg;base64,AA==",
                onStreamUpdate = {},
            )
        }.exceptionOrNull()
        assertTrue(truncatedErr is ScreenshotVisionTruncatedException)
        assertTrue(recorded.isEmpty())

        // ProtocolError throws ScreenshotVisionProtocolException and skips history
        val protocolErr = runCatching {
            runnerFor(
                ScreenshotVisionStreamEvent.Completed(
                    ScreenshotVisionParsed.ProtocolError(42),
                    visionModelId,
                )
            ).translateScreenshotImage(
                imageDataUri = "data:image/jpeg;base64,AA==",
                onStreamUpdate = {},
            )
        }.exceptionOrNull()
        assertTrue(protocolErr is ScreenshotVisionProtocolException)
        assertTrue(recorded.isEmpty())
    }
}
