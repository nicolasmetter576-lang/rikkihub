package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import me.rerere.rikkihub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Locale
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationRunnerTest {

    private data class RecordedHistory(
        val sourceText: String,
        val translatedText: String,
        val targetLanguage: String,
        val modelId: Uuid,
    )

    @Test
    fun `blank input returns null without reading settings or streaming`() = runTest {
        var readCalls = 0
        var streamCalls = 0
        val history = mutableListOf<RecordedHistory>()
        val runner = TranslationRunner(
            readSettings = {
                readCalls++
                Settings(init = false)
            },
            streamTranslation = { _, _, _ ->
                streamCalls++
                flowOf("ignored")
            },
            recordHistory = { s, t, lang, m -> history += RecordedHistory(s, t, lang, m) },
        )

        val result = runner.translate("   ", onStreamUpdate = {})
        assertNull(result)
        assertEquals(0, readCalls)
        assertEquals(0, streamCalls)
        assertTrue(history.isEmpty())
    }

    @Test
    fun `concurrent requests stay isolated and freeze their own settings snapshot`() = runTest {
        val modelA = Uuid.random()
        val modelB = Uuid.random()
        var currentSettings = Settings(init = false, translateModeId = modelA, translateTargetLanguage = "ja-JP")

        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        val startedA = CompletableDeferred<Unit>()
        val startedB = CompletableDeferred<Unit>()
        val history = mutableListOf<RecordedHistory>()

        val runner = TranslationRunner(
            readSettings = { currentSettings },
            streamTranslation = { settings, source, locale ->
                flow {
                    if (source == "alpha") {
                        startedA.complete(Unit)
                        emit("A-part")
                        gateA.await()
                        emit("A-final-${locale.toLanguageTag()}-${settings.translateModeId}")
                    } else {
                        startedB.complete(Unit)
                        emit("B-part")
                        gateB.await()
                        emit("B-final-${locale.toLanguageTag()}-${settings.translateModeId}")
                    }
                }
            },
            recordHistory = { s, t, lang, m -> history += RecordedHistory(s, t, lang, m) },
        )

        val updatesA = mutableListOf<String>()
        val updatesB = mutableListOf<String>()

        val jobA = async { runner.translate("alpha", onStreamUpdate = updatesA::add) }
        startedA.await()

        // Mutate global settings while A is still streaming; B should see the new snapshot, A keeps the old one.
        currentSettings = Settings(init = false, translateModeId = modelB, translateTargetLanguage = "ko-KR")
        val jobB = async { runner.translate("beta", onStreamUpdate = updatesB::add) }
        startedB.await()

        gateB.complete(Unit)
        val resB = jobB.await()
        gateA.complete(Unit)
        val resA = jobA.await()

        assertEquals(listOf("B-part", "B-final-ko-KR-$modelB"), updatesB)
        assertEquals(listOf("A-part", "A-final-ja-JP-$modelA"), updatesA)
        assertEquals("B-final-ko-KR-$modelB", resB?.translatedText)
        assertEquals("A-final-ja-JP-$modelA", resA?.translatedText)
        assertEquals(2, history.size)
        assertEquals(RecordedHistory("beta", "B-final-ko-KR-$modelB", "ko-KR", modelB), history[0])
        assertEquals(RecordedHistory("alpha", "A-final-ja-JP-$modelA", "ja-JP", modelA), history[1])
    }

    @Test
    fun `cancelling one concurrent request writes no history for it while survivor succeeds`() = runTest {
        val model = Uuid.random()
        val startedA = CompletableDeferred<Unit>()
        val startedB = CompletableDeferred<Unit>()
        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        val history = mutableListOf<RecordedHistory>()

        val runner = TranslationRunner(
            readSettings = { Settings(init = false, translateModeId = model, translateTargetLanguage = "zh-CN") },
            streamTranslation = { _, source, _ ->
                flow {
                    if (source == "cancel-me") {
                        startedA.complete(Unit)
                        emit("partial")
                        gateA.await()
                        emit("never-committed")
                    } else {
                        startedB.complete(Unit)
                        emit("keep-1")
                        gateB.await()
                        emit("keep-final")
                    }
                }
            },
            recordHistory = { s, t, lang, m -> history += RecordedHistory(s, t, lang, m) },
        )

        val jobA = async { runner.translate("cancel-me", onStreamUpdate = {}) }
        val jobB = async { runner.translate("keep-me", onStreamUpdate = {}) }
        startedA.await()
        startedB.await()

        jobA.cancelAndJoin()
        gateB.complete(Unit)
        val resB = jobB.await()

        assertEquals("keep-final", resB?.translatedText)
        assertEquals(listOf(RecordedHistory("keep-me", "keep-final", "zh-CN", model)), history)
    }

    @Test
    fun `beforeCommit returning false aborts before history persistence`() = runTest {
        val model = Uuid.random()
        val history = mutableListOf<RecordedHistory>()
        val runner = TranslationRunner(
            readSettings = { Settings(init = false, translateModeId = model, translateTargetLanguage = "en-US") },
            streamTranslation = { _, _, _ -> flowOf("hello") },
            recordHistory = { s, t, lang, m -> history += RecordedHistory(s, t, lang, m) },
        )

        val result = runner.translate(
            sourceText = "你好",
            onStreamUpdate = {},
            beforeCommit = { false },
        )
        assertNull(result)
        assertTrue(history.isEmpty())
    }

    @Test
    fun `history save failure preserves translated text and surfaces error`() = runTest {
        val model = Uuid.random()
        val diskError = IOException("disk full")
        val runner = TranslationRunner(
            readSettings = { Settings(init = false, translateModeId = model, translateTargetLanguage = "en-US") },
            streamTranslation = { _, _, _ -> flowOf("Hel", "Hello") },
            recordHistory = { _, _, _, _ -> throw diskError },
        )

        val updates = mutableListOf<String>()
        val result = runner.translate(
            sourceText = "你好",
            targetLanguage = Locale.ENGLISH,
            onStreamUpdate = updates::add,
        )

        assertNotNull(result)
        assertEquals("Hello", result!!.translatedText)
        assertTrue(result.historySaveError is IOException)
        assertEquals("disk full", result.historySaveError?.message)
        assertEquals(listOf("Hel", "Hello"), updates)
    }

    @Test
    fun `empty stream response completes cleanly without writing blank history`() = runTest {
        val model = Uuid.random()
        val history = mutableListOf<RecordedHistory>()
        val runner = TranslationRunner(
            readSettings = { Settings(init = false, translateModeId = model, translateTargetLanguage = "en-US") },
            streamTranslation = { _, _, _ -> flowOf() },
            recordHistory = { s, t, lang, m -> history += RecordedHistory(s, t, lang, m) },
        )

        val result = runner.translate("你好", onStreamUpdate = {})
        assertNotNull(result)
        assertEquals("", result!!.translatedText)
        assertNull(result.historySaveError)
        assertTrue(history.isEmpty())
    }
}
