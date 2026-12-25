package me.rerere.rikkihub.ui.floating

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.rerere.rikkihub.data.ai.ScreenshotVisionParsed
import me.rerere.rikkihub.data.ai.ScreenshotVisionProgress
import me.rerere.rikkihub.data.ai.ScreenshotVisionStreamEvent
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.TranslationHistoryDAO
import me.rerere.rikkihub.data.db.entity.TranslationHistoryEntity
import me.rerere.rikkihub.data.repository.TranslationHistoryRepository
import me.rerere.rikkihub.ui.pages.translator.TranslatorVM
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class FloatingTranslateSessionTest {

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private data class RecordedHistory(
        val sourceText: String,
        val translatedText: String,
        val targetLanguage: String,
        val modelId: Uuid,
    )

    @Test
    fun `selection slicing handles forward, reversed, collapsed and blank selections`() = runTest(mainDispatcher) {
        val runner = TranslationRunner(
            readSettings = { Settings(init = false) },
            streamTranslation = { _, _, _ -> flowOf("ok") },
            recordHistory = { _, _, _, _ -> },
        )
        val session = FloatingTranslateSession(
            origin = TranslateOrigin.MANUAL,
            initialSource = "Hello   world",
            scope = this,
            runner = lazyOf(runner),
            settings = { Settings(init = false) },
            fallbackErrorMessage = "Unknown error",
        )

        // Collapsed cursor -> null
        assertNull(session.selectedSourceText())
        val rev0 = session.editRevision

        // Moving selection without editing text keeps editRevision unchanged
        session.updateSourceField(TextFieldValue("Hello   world", selection = TextRange(0, 5)))
        assertEquals(rev0, session.editRevision)
        assertEquals("Hello", session.selectedSourceText())

        // Reversed selection (start > end) still extracts the right substring
        session.updateSourceField(TextFieldValue("Hello   world", selection = TextRange(13, 8)))
        assertEquals("world", session.selectedSourceText())

        // Blank-only selection returns null (falls back to full source)
        session.updateSourceField(TextFieldValue("Hello   world", selection = TextRange(5, 8)))
        assertNull(session.selectedSourceText())

        // Editing text increments editRevision; clearComposition strips IME composition while keeping text & selection
        session.updateSourceField(TextFieldValue("Hello world!", selection = TextRange(6, 11), composition = TextRange(0, 5)))
        assertEquals(rev0 + 1, session.editRevision)
        session.clearComposition()
        assertNull(session.sourceField.composition)
        assertEquals("Hello world!", session.sourceField.text)
        assertEquals(TextRange(6, 11), session.sourceField.selection)
    }

    @Test
    fun `replacing an in-flight request cancels old job without writing old history or clobbering new state`() = runTest(mainDispatcher) {
        val model = Uuid.random()
        val firstStarted = CompletableDeferred<Unit>()
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val history = mutableListOf<RecordedHistory>()

        val runner = TranslationRunner(
            readSettings = { Settings(init = false, translateModeId = model, translateTargetLanguage = "zh-CN") },
            streamTranslation = { _, source, _ ->
                flow {
                    if (source == "first") {
                        firstStarted.complete(Unit)
                        emit("old-chunk")
                        firstGate.await()
                        emit("old-final")
                    } else {
                        emit("new-chunk")
                        secondGate.await()
                        emit("new-final")
                    }
                }
            },
            recordHistory = { s, t, lang, m -> history += RecordedHistory(s, t, lang, m) },
        )

        val session = FloatingTranslateSession(
            origin = TranslateOrigin.SELECTION,
            initialSource = "first",
            scope = this,
            runner = lazyOf(runner),
            settings = { Settings(init = false) },
            fallbackErrorMessage = "Unknown error",
        )

        session.translate()
        firstStarted.await()
        advanceUntilIdle()
        assertTrue(session.translating)
        assertEquals("old-chunk", session.translatedText)

        // Start a second request on the same session; first must cancel and never write history
        session.replaceSourceText("second")
        session.translate()
        firstGate.complete(Unit)
        advanceUntilIdle()
        assertTrue(session.translating)
        assertEquals("new-chunk", session.translatedText)

        secondGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(session.translating)
        assertEquals("new-final", session.translatedText)
        assertEquals(listOf(RecordedHistory("second", "new-final", "zh-CN", model)), history)
    }

    @Test
    fun `two independent sessions share runner concurrently and closing one does not cancel the other`() = runTest(mainDispatcher) {
        val model = Uuid.random()
        val panelStarted = CompletableDeferred<Unit>()
        val pageStarted = CompletableDeferred<Unit>()
        val panelGate = CompletableDeferred<Unit>()
        val pageGate = CompletableDeferred<Unit>()
        val history = mutableListOf<RecordedHistory>()

        val runner = TranslationRunner(
            readSettings = { Settings(init = false, translateModeId = model, translateTargetLanguage = "en-US") },
            streamTranslation = { _, source, _ ->
                flow {
                    if (source == "panel-src") {
                        panelStarted.complete(Unit)
                        emit("panel-partial")
                        panelGate.await()
                        emit("panel-done")
                    } else {
                        pageStarted.complete(Unit)
                        emit("page-partial")
                        pageGate.await()
                        emit("page-done")
                    }
                }
            },
            recordHistory = { s, t, lang, m -> history += RecordedHistory(s, t, lang, m) },
        )

        val panelSession = FloatingTranslateSession(
            origin = TranslateOrigin.SELECTION,
            initialSource = "panel-src",
            scope = this,
            runner = lazyOf(runner),
            settings = { Settings(init = false) },
            fallbackErrorMessage = "Unknown error",
        )
        val otherSession = FloatingTranslateSession(
            origin = TranslateOrigin.MANUAL,
            initialSource = "page-src",
            scope = this,
            runner = lazyOf(runner),
            settings = { Settings(init = false) },
            fallbackErrorMessage = "Unknown error",
        )

        panelSession.translate()
        otherSession.translate()
        panelStarted.await()
        pageStarted.await()
        advanceUntilIdle()

        // Closing panel cancels only panelSession
        panelSession.cancel()
        panelGate.complete(Unit)
        pageGate.complete(Unit)
        advanceUntilIdle()

        assertFalse(panelSession.translating)
        assertFalse(otherSession.translating)
        assertEquals("page-done", otherSession.translatedText)
        assertEquals(listOf(RecordedHistory("page-src", "page-done", "en-US", model)), history)
    }

    @Test
    fun `clearSource cancels active translation and clears text and errors`() = runTest(mainDispatcher) {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val runner = TranslationRunner(
            readSettings = { Settings(init = false) },
            streamTranslation = { _, _, _ ->
                flow {
                    started.complete(Unit)
                    emit("streaming...")
                    gate.await()
                    emit("late-chunk")
                }
            },
            recordHistory = { _, _, _, _ -> },
        )
        val session = FloatingTranslateSession(
            origin = TranslateOrigin.MANUAL,
            initialSource = "hello",
            scope = this,
            runner = lazyOf(runner),
            settings = { Settings(init = false) },
            fallbackErrorMessage = "Unknown error",
        )

        session.translate()
        started.await()
        advanceUntilIdle()
        assertEquals("streaming...", session.translatedText)

        session.clearSource()
        gate.complete(Unit)
        advanceUntilIdle()

        assertFalse(session.translating)
        assertEquals("", session.sourceField.text)
        assertEquals("", session.translatedText)
        assertNull(session.errorMessage)
    }

    @Test
    fun `history failure keeps translated result visible and invokes callback, while empty result sets emptyResult`() = runTest(mainDispatcher) {
        val historyFailures = mutableListOf<Throwable>()
        var failHistory = true
        var emitEmpty = false
        val runner = TranslationRunner(
            readSettings = { Settings(init = false, translateTargetLanguage = "ja-JP") },
            streamTranslation = { _, _, _ -> if (emitEmpty) flowOf() else flowOf("こんにちは") },
            recordHistory = { _, _, _, _ -> if (failHistory) throw IOException("db locked") },
        )

        val session = FloatingTranslateSession(
            origin = TranslateOrigin.MANUAL,
            initialSource = "hello",
            scope = this,
            runner = lazyOf(runner),
            settings = { Settings(init = false) },
            fallbackErrorMessage = "Unknown error",
            onHistorySaveFailure = historyFailures::add,
        )

        session.translate(targetLanguage = Locale.JAPANESE)
        advanceUntilIdle()
        assertFalse(session.translating)
        assertEquals("こんにちは", session.translatedText)
        assertNull(session.errorMessage)
        assertFalse(session.emptyResult)
        assertEquals(1, historyFailures.size)

        failHistory = false
        emitEmpty = true
        session.translate()
        advanceUntilIdle()
        assertFalse(session.translating)
        assertEquals("", session.translatedText)
        assertNull(session.errorMessage)
        assertTrue(session.emptyResult)
    }

    @Test
    fun `TranslatorVM and FloatingTranslateSession run concurrently on shared runner without cross-cancellation`() = runTest(mainDispatcher) {
        val dir = Files.createTempDirectory("translator-vm-concurrent").toFile()
        try {
            val modelId = Uuid.random()
            val settingsStore = SettingsStore.forTesting(
                PreferenceDataStoreFactory.create(scope = backgroundScope) { File(dir, "settings.preferences_pb") },
                MutationRuntime(File(dir, "runtime"), File(dir, "restore.marker")),
                backgroundScope,
            )
            settingsStore.update { it.copy(translateModeId = modelId, translateTargetLanguage = "zh-CN") }
            settingsStore.settingsFlow.first { !it.init && it.translateModeId == modelId }

            val fakeDao = InMemoryTranslationHistoryDAO()
            val historyRepo = TranslationHistoryRepository(fakeDao)

            val vmStarted = CompletableDeferred<Unit>()
            val panelStarted = CompletableDeferred<Unit>()
            val vmGate = CompletableDeferred<Unit>()
            val panelGate = CompletableDeferred<Unit>()

            val sharedRunner = TranslationRunner(
                readSettings = { settingsStore.settingsFlow.first { !it.init } },
                streamTranslation = { _, source, _ ->
                    flow {
                        if (source == "from-page") {
                            vmStarted.complete(Unit)
                            emit("页面译文-1")
                            vmGate.await()
                            emit("页面译文-终")
                        } else {
                            panelStarted.complete(Unit)
                            emit("面板译文-1")
                            panelGate.await()
                            emit("面板译文-终")
                        }
                    }
                },
                recordHistory = { s, t, lang, m -> historyRepo.add(s, t, lang, m) },
            )

            val vm = TranslatorVM(settingsStore, sharedRunner, historyRepo)
            val panelSession = FloatingTranslateSession(
                origin = TranslateOrigin.SELECTION,
                initialSource = "from-panel",
                scope = backgroundScope,
                runner = lazyOf(sharedRunner),
                settings = { settingsStore.settingsFlow.value },
                fallbackErrorMessage = "Unknown error",
            )

            vm.updateInputText("from-page")
            vm.translate()
            panelSession.translate()
            vmStarted.await()
            panelStarted.await()
            advanceUntilIdle()

            assertTrue(vm.translating.value)
            assertEquals("页面译文-1", vm.translatedText.value)
            assertTrue(panelSession.translating)
            assertEquals("面板译文-1", panelSession.translatedText)

            // Closing floating panel cancels only panelSession; TranslatorVM keeps running and saves history
            panelSession.cancel()
            panelGate.complete(Unit)
            vmGate.complete(Unit)
            advanceUntilIdle()

            assertFalse(panelSession.translating)
            assertFalse(vm.translating.value)
            assertEquals("页面译文-终", vm.translatedText.value)
            assertEquals(1, fakeDao.entries.size)
            assertEquals("from-page", fakeDao.entries[0].sourceText)
            assertEquals("页面译文-终", fakeDao.entries[0].translatedText)
            assertEquals(modelId.toString(), fakeDao.entries[0].modelId)

            // Also verify history-save failure keeps translatedText and emits to vm.errorFlow
            val failingRunner = TranslationRunner(
                readSettings = { settingsStore.settingsFlow.first { !it.init } },
                streamTranslation = { _, _, _ -> flowOf("保留译文") },
                recordHistory = { _, _, _, _ -> throw IOException("db failed") },
            )
            val vm2 = TranslatorVM(settingsStore, failingRunner, historyRepo)
            val errDeferred = backgroundScope.async { vm2.errorFlow.first() }
            advanceUntilIdle()
            vm2.updateInputText("retry-source")
            vm2.translate()
            advanceUntilIdle()
            assertEquals("保留译文", vm2.translatedText.value)
            assertFalse(vm2.translating.value)
            assertEquals("db failed", errDeferred.await().message)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `result is marked previous once source, language, model or effort differ and unmarked when they match again`() = runTest(mainDispatcher) {
        var current = Settings(init = false, translateTargetLanguage = "zh-CN")
        val runner = TranslationRunner(
            readSettings = { current },
            streamTranslation = { _, _, _ -> flowOf("译文") },
            recordHistory = { _, _, _, _ -> },
        )
        val session = FloatingTranslateSession(
            origin = TranslateOrigin.MANUAL,
            initialSource = "Hello world",
            scope = this,
            runner = lazyOf(runner),
            settings = { current },
            fallbackErrorMessage = "Unknown error",
        )
        assertFalse("nothing translated yet", session.isPreviousResult(current))

        // 只译选段，整段原文没变
        session.updateSourceField(TextFieldValue("Hello world", selection = TextRange(0, 5)))
        session.translate(overrideText = session.selectedSourceText())
        advanceUntilIdle()
        assertEquals("译文", session.translatedText)
        assertFalse("selection only", session.isPreviousResult(current))

        session.updateSourceField(TextFieldValue("Hello there"))
        assertTrue("edited", session.isPreviousResult(current))
        session.updateSourceField(TextFieldValue("Hello world"))
        assertFalse("edited back", session.isPreviousResult(current))
        session.replaceSourceText("pasted")
        assertTrue("pasted", session.isPreviousResult(current))
        session.updateSourceField(TextFieldValue(""))
        assertTrue("source removed by hand", session.isPreviousResult(current))
        session.updateSourceField(TextFieldValue("Hello world"))

        assertTrue("language", session.isPreviousResult(current.copy(translateTargetLanguage = "ja-JP")))
        assertTrue("model", session.isPreviousResult(current.copy(translateModeId = Uuid.random())))
        assertTrue("effort", session.isPreviousResult(current.copy(translateCliEffort = "high")))

        current = current.copy(translateTargetLanguage = "ja-JP")
        session.translate()
        advanceUntilIdle()
        assertFalse("translated again", session.isPreviousResult(current))

        session.clearSource()
        assertFalse("cleared", session.isPreviousResult(current))
    }

    @Test
    fun `screenshot result belongs to the recognized text even when the user edits during recognition`() = runTest(mainDispatcher) {
        val current = Settings(init = false)
        val gate = CompletableDeferred<Unit>()
        val runner = TranslationRunner(
            readSettings = { current },
            streamTranslation = { _, _, _ -> flowOf() },
            recordHistory = { _, _, _, _ -> },
            streamVisionTranslation = { _, _, _ ->
                flow {
                    emit(ScreenshotVisionStreamEvent.Partial(ScreenshotVisionProgress("On", "")))
                    emit(ScreenshotVisionStreamEvent.Partial(ScreenshotVisionProgress("On screen", "屏")))
                    gate.await()
                    emit(ScreenshotVisionStreamEvent.Completed(
                        ScreenshotVisionParsed.Complete("On screen now", "屏幕上"), current.translateModeId,
                    ))
                }
            },
        )
        fun start() = FloatingTranslateSession(
            origin = TranslateOrigin.SCREENSHOT,
            initialSource = "",
            scope = this,
            runner = lazyOf(runner),
            settings = { current },
            fallbackErrorMessage = "Unknown error",
        ).also {
            it.runScreenshotVision("data:", it.editRevision, "", "", "", "", "")
        }
        val untouched = start()
        val edited = start()
        advanceUntilIdle()
        assertEquals("On screen", untouched.sourceField.text)
        assertFalse("streaming", untouched.isPreviousResult(current))

        edited.updateSourceField(TextFieldValue("mine"))
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("On screen now", untouched.sourceField.text)
        assertFalse("finished", untouched.isPreviousResult(current))
        assertEquals("mine", edited.sourceField.text)
        assertEquals("屏幕上", edited.translatedText)
        assertTrue("edited while recognizing", edited.isPreviousResult(current))
    }

    private class InMemoryTranslationHistoryDAO : TranslationHistoryDAO {
        val entries = mutableListOf<TranslationHistoryEntity>()
        override fun pagingAll(): PagingSource<Int, TranslationHistoryEntity> =
            object : PagingSource<Int, TranslationHistoryEntity>() {
                override fun getRefreshKey(state: PagingState<Int, TranslationHistoryEntity>): Int? = null
                override suspend fun load(params: LoadParams<Int>): LoadResult<Int, TranslationHistoryEntity> =
                    LoadResult.Page(entries.toList(), prevKey = null, nextKey = null)
            }
        override suspend fun page(offset: Int, limit: Int) = entries.drop(offset).take(limit)
        override suspend fun count() = entries.size
        override suspend fun insert(entity: TranslationHistoryEntity) { entries.add(0, entity) }
        override suspend fun deleteById(id: String) = if (entries.removeAll { it.id == id }) 1 else 0
        override suspend fun deleteAll() { entries.clear() }
        override suspend fun trimTo(keep: Int) {
            while (entries.size > keep) entries.removeAt(entries.lastIndex)
        }
    }
}
