package me.rerere.rikkihub.ui.pages.translator

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.ViewModelStore
import androidx.paging.PagingSource
import androidx.paging.PagingState
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.CliModelInfo
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.ai.LongTextProgress
import me.rerere.rikkihub.data.ai.LongTextTask
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.cli.withCatalog
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.TranslationHistoryDAO
import me.rerere.rikkihub.data.db.entity.TranslationHistoryEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.TranslationHistoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TranslatorVMTest {

    private lateinit var mainExecutor: ExecutorService
    private lateinit var mainDispatcher: ExecutorCoroutineDispatcher

    @Before
    fun setUp() {
        mainExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "translator-vm-test-main").apply { isDaemon = true }
        }
        mainDispatcher = mainExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        mainDispatcher.close()
        mainExecutor.shutdownNow()
    }

    private suspend fun <T> onMain(block: suspend () -> T): T = withContext(mainDispatcher) { block() }

    private class InterceptingDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        @Volatile
        var interceptor: (suspend (proceed: suspend () -> Preferences) -> Preferences)? = null

        override val data: Flow<Preferences> get() = delegate.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val hook = interceptor
            return if (hook == null) {
                delegate.updateData(transform)
            } else {
                hook { delegate.updateData(transform) }
            }
        }
    }

    private class GatedSerialDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        private val lock = Any()
        private var paused = false
        private val pending = ArrayDeque<Pair<CoroutineContext, Runnable>>()
        private var onEnqueue: (() -> Unit)? = null
        val dispatchCount = AtomicInteger(0)

        fun pause(onNextEnqueue: (() -> Unit)? = null) {
            synchronized(lock) {
                paused = true
                onEnqueue = onNextEnqueue
            }
        }

        fun release() {
            synchronized(lock) {
                paused = false
                onEnqueue = null
                while (pending.isNotEmpty()) {
                    val (ctx, block) = pending.removeFirst()
                    delegate.dispatch(ctx, block)
                }
            }
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val notify: (() -> Unit)?
            synchronized(lock) {
                dispatchCount.incrementAndGet()
                if (paused) {
                    pending.addLast(context to block)
                    notify = onEnqueue
                    onEnqueue = null
                } else {
                    delegate.dispatch(context, block)
                    return
                }
            }
            notify?.invoke()
        }
    }

    private class SlowStreamRun {
        val firstFrame = CompletableDeferred<Unit>()
        val releaseStream = CompletableDeferred<Unit>()
        val streamFinished = CompletableDeferred<Unit>()
        val streamCancelled = AtomicBoolean(false)
    }

    private class InMemoryTranslationHistoryDAO : TranslationHistoryDAO {
        private val entries = mutableListOf<TranslationHistoryEntity>()

        fun snapshot(): List<TranslationHistoryEntity> = synchronized(entries) { entries.toList() }

        override fun pagingAll(): PagingSource<Int, TranslationHistoryEntity> =
            object : PagingSource<Int, TranslationHistoryEntity>() {
                override fun getRefreshKey(state: PagingState<Int, TranslationHistoryEntity>): Int? = null
                override suspend fun load(params: LoadParams<Int>): LoadResult<Int, TranslationHistoryEntity> =
                    LoadResult.Page(snapshot(), prevKey = null, nextKey = null)
            }

        override suspend fun page(offset: Int, limit: Int): List<TranslationHistoryEntity> =
            synchronized(entries) { entries.drop(offset).take(limit) }

        override suspend fun count(): Int = synchronized(entries) { entries.size }

        override suspend fun insert(entity: TranslationHistoryEntity) {
            synchronized(entries) { entries.add(0, entity) }
        }

        override suspend fun deleteById(id: String): Int =
            synchronized(entries) { if (entries.removeAll { it.id == id }) 1 else 0 }

        override suspend fun deleteAll() {
            synchronized(entries) { entries.clear() }
        }

        override suspend fun trimTo(keep: Int) {
            synchronized(entries) {
                while (entries.size > keep) {
                    entries.removeAt(entries.lastIndex)
                }
            }
        }
    }

    private inner class Fixture(
        val root: File,
        val draftDir: File,
        val store: SettingsStore,
        val dataStore: InterceptingDataStore,
        val dao: InMemoryTranslationHistoryDAO,
        val historyRepository: TranslationHistoryRepository,
        val appScope: CoroutineScope,
        val disk: GatedSerialDispatcher,
        val draftStore: TranslatorDraftStore,
        val modelId: Uuid,
    ) {
        private val vmStore = ViewModelStore()
        private var vmSeq = 0

        @Suppress("RestrictedApi")
        suspend fun createVm(
            runner: TranslationRunner,
            draftStore: TranslatorDraftStore? = this.draftStore,
            awaitSettingsReady: Boolean = true,
        ): TranslatorVM {
            val vm = onMain {
                TranslatorVM(
                    settingsStore = store,
                    translationRunner = runner,
                    historyRepository = historyRepository,
                    draftStore = draftStore,
                ).also { vmStore.put("vm-${vmSeq++}", it) }
            }
            if (awaitSettingsReady) {
                withTimeout(5_000) {
                    vm.settings.first { !it.init }
                }
            }
            return vm
        }

        @Suppress("RestrictedApi")
        suspend fun createUnmanagedVm(
            runner: TranslationRunner,
            draftStore: TranslatorDraftStore? = this.draftStore,
        ): Pair<TranslatorVM, ViewModelStore> {
            val owner = ViewModelStore()
            val vm = onMain {
                TranslatorVM(
                    settingsStore = store,
                    translationRunner = runner,
                    historyRepository = historyRepository,
                    draftStore = draftStore,
                ).also { owner.put("vm", it) }
            }
            return vm to owner
        }

        suspend fun awaitDiskAndMain() {
            withTimeout(5_000) {
                withContext(disk) {}
                onMain {}
            }
        }

        suspend fun clearTrackedVms() {
            onMain { vmStore.clear() }
        }
    }

    private suspend fun withFixture(
        initialLanguage: String = "zh-CN",
        block: suspend (Fixture) -> Unit,
    ) {
        val root = Files.createTempDirectory("translator-vm-test-").toFile()
        val dataStoreJob = SupervisorJob()
        val dataStoreScope = CoroutineScope(dataStoreJob + Dispatchers.IO)
        val appJob = SupervisorJob()
        val appScope = CoroutineScope(appJob + Dispatchers.IO)
        val disk = GatedSerialDispatcher(Dispatchers.IO.limitedParallelism(1))
        val realDataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(root, "settings.preferences_pb") },
        )
        val dataStore = InterceptingDataStore(realDataStore)
        val runtime = MutationRuntime(File(root, "mutation"), File(root, "restore.marker"))
        val store = SettingsStore.forTesting(dataStore, runtime, dataStoreScope)
        val modelId = Uuid.random()
        val dao = InMemoryTranslationHistoryDAO()
        val historyRepository = TranslationHistoryRepository(dao)
        val draftDir = File(root, TranslatorDraftStore.DIR_NAME)
        val draftStore = TranslatorDraftStore(draftDir, appScope, disk)
        val fixture = Fixture(
            root = root,
            draftDir = draftDir,
            store = store,
            dataStore = dataStore,
            dao = dao,
            historyRepository = historyRepository,
            appScope = appScope,
            disk = disk,
            draftStore = draftStore,
            modelId = modelId,
        )
        try {
            store.update {
                it.copy(
                    translateModeId = modelId,
                    translateTargetLanguage = initialLanguage,
                )
            }
            withTimeout(5_000) {
                store.settingsFlow.first {
                    !it.init &&
                        it.translateModeId == modelId &&
                        it.translateTargetLanguage == initialLanguage
                }
            }
            block(fixture)
        } finally {
            dataStore.interceptor = null
            disk.release()
            fixture.clearTrackedVms()
            appJob.cancelAndJoin()
            dataStoreJob.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    private fun simpleRunner(
        f: Fixture,
        streamCalls: AtomicInteger = AtomicInteger(0),
        stream: (Settings, String, Locale) -> Flow<String> = { _, source, _ -> flowOf("译:$source") },
    ): TranslationRunner = TranslationRunner(
        readSettings = { f.store.settingsFlow.first { !it.init } },
        streamTranslation = { settings, source, locale ->
            streamCalls.incrementAndGet()
            stream(settings, source, locale)
        },
        recordHistory = { source, translated, lang, model ->
            f.historyRepository.add(source, translated, lang, model)
        },
    )

    private fun historyEntry(
        id: String,
        source: String,
        translated: String,
        targetLanguage: String,
        modelId: Uuid,
        createAt: Long = 1_000L,
    ) = TranslationHistoryEntity(
        id = id,
        sourceText = source,
        translatedText = translated,
        targetLanguage = targetLanguage,
        modelId = modelId.toString(),
        createAt = createAt,
    )

    private suspend fun awaitTargetLanguage(
        vm: TranslatorVM,
        store: SettingsStore,
        expectedTag: String,
    ) {
        val expectedLocale = Locale.forLanguageTag(expectedTag)
        withTimeout(5_000) {
            store.settingsFlow.first { !it.init && it.translateTargetLanguage == expectedTag }
            vm.settings.first { !it.init && it.translateTargetLanguage == expectedTag }
            vm.targetLanguage.first { it == expectedLocale }
        }
    }

    private suspend fun awaitTranslationIdle(vm: TranslatorVM) {
        withTimeout(5_000) {
            vm.translating.first { !it }
            onMain {}
        }
    }

    @Test
    fun u1_restoreHistoryAndUndoWorksForUnsavedDraftAndSavedHistoryEntry() = runBlocking<Unit> {
        withFixture(initialLanguage = "zh-CN") { f ->
            val streamCalls = AtomicInteger(0)
            val runner = simpleRunner(f, streamCalls)
            val entryZh = historyEntry("h-zh", "已在历史的中文原文", "已有译文A", "zh-CN", f.modelId, 100L)
            val entryEn = historyEntry("h-en", "Hello from history", "来自历史的你好", "en", f.modelId, 200L)
            val entryFr = historyEntry("h-fr", "Bonjour le monde", "你好世界", "fr", f.modelId, 300L)
            val available = listOf(entryZh, entryEn, entryFr)

            // ① 新稿 A（zh-CN）点英语历史 B -> 弹确认 -> 确认 -> 撤销
            val vm1 = f.createVm(runner, draftStore = null)
            // 先填入 entryZh 获取原译文归属，再改写成未保存在历史的新稿 A（此时 isPreviousResult == true）
            assertTrue(onMain { vm1.requestRestoreHistory(entryZh, available) })
            onMain { vm1.updateInputText("新稿 A") }
            assertTrue(onMain { vm1.isPreviousResult("新稿 A", vm1.settings.value) })
            assertNull(vm1.undoBanner.value)

            val appliedNewDraft = onMain { vm1.requestRestoreHistory(entryEn, available) }
            assertFalse(appliedNewDraft)
            assertEquals(PendingReplaceAction.History(entryEn, "新稿 A"), vm1.pendingReplacement.value)
            assertFalse(vm1.pendingReplacement.value!!.isClear)
            assertEquals("新稿 A", vm1.inputText.value)
            assertNull(vm1.undoBanner.value)

            val confirmed = onMain { vm1.confirmPendingReplacement() }
            assertEquals(PendingReplaceAction.History(entryEn, "新稿 A"), confirmed)
            assertNull(vm1.pendingReplacement.value)
            assertEquals(entryEn.sourceText, vm1.inputText.value)
            assertEquals(entryEn.translatedText, vm1.translatedText.value)
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm1.undoBanner.value)
            awaitTargetLanguage(vm1, f.store, "en")
            assertFalse(onMain { vm1.isPreviousResult(vm1.inputText.value, vm1.settings.value) })

            onMain { vm1.undoReplacement() }
            awaitTargetLanguage(vm1, f.store, "zh-CN")
            assertEquals("新稿 A", vm1.inputText.value)
            assertEquals(entryZh.translatedText, vm1.translatedText.value)
            assertTrue(onMain { vm1.isPreviousResult("新稿 A", vm1.settings.value) })
            assertNull(vm1.undoBanner.value)
            assertEquals(0, streamCalls.get())
            assertEquals(0, f.dao.count())

            // ② 原文已在已加载历史里点另一历史 -> 不弹确认直接替换 -> 同样出 REPLACED 并完整还原
            val vm2 = f.createVm(runner, draftStore = null)
            assertTrue(onMain { vm2.requestRestoreHistory(entryZh, available) })
            assertNull(vm2.undoBanner.value)
            assertFalse(onMain { vm2.isPreviousResult(entryZh.sourceText, vm2.settings.value) })

            val appliedExisting = onMain { vm2.requestRestoreHistory(entryFr, available) }
            assertTrue(appliedExisting)
            assertNull(vm2.pendingReplacement.value)
            assertEquals(entryFr.sourceText, vm2.inputText.value)
            assertEquals(entryFr.translatedText, vm2.translatedText.value)
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm2.undoBanner.value)
            awaitTargetLanguage(vm2, f.store, "fr")

            onMain { vm2.undoReplacement() }
            awaitTargetLanguage(vm2, f.store, "zh-CN")
            assertEquals(entryZh.sourceText, vm2.inputText.value)
            assertEquals(entryZh.translatedText, vm2.translatedText.value)
            assertFalse(onMain { vm2.isPreviousResult(entryZh.sourceText, vm2.settings.value) })
            assertNull(vm2.undoBanner.value)
            assertEquals(0, streamCalls.get())
            assertEquals(0, f.dao.count())
        }
    }

    @Test
    fun u2_emptyOrSameSourceHistorySelectionDoesNotConfirmOrShowUndoBanner() = runBlocking<Unit> {
        withFixture(initialLanguage = "zh-CN") { f ->
            val vm = f.createVm(simpleRunner(f), draftStore = null)
            val entry1 = historyEntry("h-1", "Same source", "旧译文", "zh-CN", f.modelId, 100L)
            val entry2 = historyEntry("h-2", "Same source", "刷新后的译文", "en", f.modelId, 200L)

            // 空框点历史：直接填入，不出撤销条
            assertTrue(onMain { vm.requestRestoreHistory(entry1, emptyList()) })
            assertNull(vm.pendingReplacement.value)
            assertNull(vm.undoBanner.value)
            assertEquals(entry1.sourceText, vm.inputText.value)
            assertEquals(entry1.translatedText, vm.translatedText.value)

            // 同文点历史（即便不在 availableHistory 中）：不弹确认、不出撤销条、正常刷新译文与目标语言
            assertTrue(onMain { vm.requestRestoreHistory(entry2, emptyList()) })
            assertNull(vm.pendingReplacement.value)
            assertNull(vm.undoBanner.value)
            assertEquals(entry2.translatedText, vm.translatedText.value)
            awaitTargetLanguage(vm, f.store, "en")

            // 纯空白框点历史：同样不弹确认、不出撤销条
            onMain { vm.updateInputText("   \n\t ") }
            assertTrue(onMain { vm.requestRestoreHistory(entry1, emptyList()) })
            assertNull(vm.pendingReplacement.value)
            assertNull(vm.undoBanner.value)
            awaitTargetLanguage(vm, f.store, "zh-CN")
        }
    }

    @Test
    fun u3_useResultAsInputAndPasteSupportConfirmUndoWithoutRetranslateOrLanguageChange() = runBlocking<Unit> {
        withFixture(initialLanguage = "zh-CN") { f ->
            val streamCalls = AtomicInteger(0)
            val vm = f.createVm(simpleRunner(f, streamCalls), draftStore = null)

            // 先完成一次真实翻译，建立非 previous 的 resultOrigin
            onMain {
                vm.updateInputText("原始句")
                vm.translate()
            }
            awaitTranslationIdle(vm)
            assertEquals("译:原始句", vm.translatedText.value)
            assertEquals(1, streamCalls.get())
            assertEquals(1, f.dao.count())
            assertFalse(onMain { vm.isPreviousResult("原始句", vm.settings.value) })

            val settingsWrites = AtomicInteger(0)
            f.dataStore.interceptor = { proceed ->
                settingsWrites.incrementAndGet()
                proceed()
            }

            // 1. 「用作输入」-> 确认 -> 撤销
            onMain { vm.requestUseResultAsInput("译:原始句", emptyList()) }
            assertEquals(PendingReplaceAction.UseResult("译:原始句", "原始句"), vm.pendingReplacement.value)
            assertFalse(vm.pendingReplacement.value!!.isClear)

            val confirmedUse = onMain { vm.confirmPendingReplacement() }
            assertEquals(PendingReplaceAction.UseResult("译:原始句", "原始句"), confirmedUse)
            assertEquals("译:原始句", vm.inputText.value)
            assertEquals("", vm.translatedText.value)
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm.undoBanner.value)

            onMain { vm.undoReplacement() }
            assertEquals("原始句", vm.inputText.value)
            assertEquals("译:原始句", vm.translatedText.value)
            assertFalse(onMain { vm.isPreviousResult("原始句", vm.settings.value) })
            assertNull(vm.undoBanner.value)
            assertEquals(1, streamCalls.get())
            assertEquals(1, f.dao.count())
            assertEquals(0, settingsWrites.get())
            assertEquals("zh-CN", f.store.settingsSnapshot().translateTargetLanguage)

            // 2. 空剪贴板粘贴为 no-op
            onMain { vm.requestPaste("", emptyList()) }
            assertNull(vm.pendingReplacement.value)
            assertNull(vm.undoBanner.value)
            assertEquals("原始句", vm.inputText.value)
            assertEquals("译:原始句", vm.translatedText.value)

            // 3. 「粘贴」（在原稿与译文匹配时）-> 确认 -> 撤销恢复非 previous 归属
            onMain { vm.requestPaste("剪贴板文本", emptyList()) }
            assertEquals(PendingReplaceAction.Paste("剪贴板文本", "原始句"), vm.pendingReplacement.value)
            assertFalse(vm.pendingReplacement.value!!.isClear)

            val confirmedPaste = onMain { vm.confirmPendingReplacement() }
            assertEquals(PendingReplaceAction.Paste("剪贴板文本", "原始句"), confirmedPaste)
            assertEquals("剪贴板文本", vm.inputText.value)
            assertEquals("译:原始句", vm.translatedText.value)
            assertTrue(onMain { vm.isPreviousResult("剪贴板文本", vm.settings.value) })
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm.undoBanner.value)

            onMain { vm.undoReplacement() }
            assertEquals("原始句", vm.inputText.value)
            assertEquals("译:原始句", vm.translatedText.value)
            assertFalse(onMain { vm.isPreviousResult("原始句", vm.settings.value) })
            assertNull(vm.undoBanner.value)

            // 4. 修改后（isPreviousResult == true）再「粘贴」-> 确认 -> 撤销恢复原稿与 previous 归属
            onMain { vm.updateInputText("手改后的稿件") }
            assertTrue(onMain { vm.isPreviousResult("手改后的稿件", vm.settings.value) })
            onMain { vm.requestPaste("第二次粘贴", emptyList()) }
            assertEquals(PendingReplaceAction.Paste("第二次粘贴", "手改后的稿件"), vm.pendingReplacement.value)
            onMain { vm.confirmPendingReplacement() }
            assertEquals("第二次粘贴", vm.inputText.value)
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm.undoBanner.value)

            onMain { vm.undoReplacement() }
            assertEquals("手改后的稿件", vm.inputText.value)
            assertEquals("译:原始句", vm.translatedText.value)
            assertTrue(onMain { vm.isPreviousResult("手改后的稿件", vm.settings.value) })
            assertNull(vm.undoBanner.value)
            assertEquals(1, streamCalls.get())
            assertEquals(1, f.dao.count())
            assertEquals(0, settingsWrites.get())
            assertEquals("zh-CN", f.store.settingsSnapshot().translateTargetLanguage)
        }
    }

    @Test
    fun u4_clearInputUsesClearActionDeletesDiskDraftAndUndoRestoresDraftToDisk() = runBlocking<Unit> {
        withFixture(initialLanguage = "zh-CN") { f ->
            val vm = f.createVm(simpleRunner(f))
            onMain {
                vm.updateInputText("草稿 A")
                vm.translate()
            }
            awaitTranslationIdle(vm)
            assertEquals("译:草稿 A", vm.translatedText.value)
            onMain { vm.flushDraft() }
            f.awaitDiskAndMain()
            assertEquals("草稿 A", f.draftStore.load())
            assertTrue(File(f.draftDir, "source.txt").isFile)

            onMain { vm.requestClearInput(emptyList()) }
            val action = vm.pendingReplacement.value
            assertNotNull(action)
            assertTrue(action is PendingReplaceAction.Clear)
            assertTrue(action!!.isClear)
            assertEquals("草稿 A", action.expectedInput)
            assertEquals("草稿 A", vm.inputText.value)

            val confirmed = onMain { vm.confirmPendingReplacement() }
            assertEquals(PendingReplaceAction.Clear("草稿 A"), confirmed)
            assertNull(vm.pendingReplacement.value)
            assertEquals("", vm.inputText.value)
            assertEquals("译:草稿 A", vm.translatedText.value)
            assertTrue(onMain { vm.isPreviousResult("", vm.settings.value) })
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.CLEARED), vm.undoBanner.value)

            f.awaitDiskAndMain()
            assertNull(f.draftStore.load())
            assertFalse(File(f.draftDir, "source.txt").exists())
            assertFalse(f.draftDir.exists())

            onMain { vm.undoReplacement() }
            assertEquals("草稿 A", vm.inputText.value)
            assertEquals("译:草稿 A", vm.translatedText.value)
            assertFalse(onMain { vm.isPreviousResult("草稿 A", vm.settings.value) })
            assertNull(vm.undoBanner.value)

            f.awaitDiskAndMain()
            assertEquals("草稿 A", f.draftStore.load())
            assertTrue(File(f.draftDir, "source.txt").isFile)
        }
    }

    @Test
    fun u5_editingOrTranslatingDismissesUndoBannerWhileUnchangedCallbackIsIgnored() = runBlocking<Unit> {
        withFixture(initialLanguage = "zh-CN") { f ->
            val translateStarted = CompletableDeferred<Unit>()
            val translateGate = CompletableDeferred<Unit>()
            val runner = simpleRunner(f) { _, source, _ ->
                flow {
                    translateStarted.complete(Unit)
                    emit("流式:$source")
                    translateGate.await()
                    emit("完成:$source")
                }
            }
            val vm = f.createVm(runner)

            onMain { vm.updateInputText("原稿") }
            onMain { vm.requestPaste("替换后的文", emptyList()) }
            onMain { vm.confirmPendingReplacement() }
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm.undoBanner.value)
            f.awaitDiskAndMain()

            // ① 传入与当前输入框完全相同的文本：不收起撤销条、不触发额外写盘
            val dispatchesBefore = f.disk.dispatchCount.get()
            onMain { vm.updateInputText("替换后的文") }
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm.undoBanner.value)
            delay(450L)
            onMain {}
            assertEquals(dispatchesBefore, f.disk.dispatchCount.get())

            // ② 真正改字：立刻收起撤销条，之后 undoReplacement() 为 no-op 绝不覆盖新稿
            onMain { vm.updateInputText("新打的字") }
            assertNull(vm.undoBanner.value)
            onMain { vm.undoReplacement() }
            assertEquals("新打的字", vm.inputText.value)
            assertNull(vm.undoBanner.value)

            // ③ 替换后发起新翻译：立刻收起撤销条（不等流完成）
            onMain { vm.requestPaste("待翻新文", emptyList()) }
            onMain { vm.confirmPendingReplacement() }
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm.undoBanner.value)

            onMain { vm.translate() }
            assertNull(vm.undoBanner.value)
            withTimeout(5_000) { translateStarted.await() }
            assertTrue(vm.translating.value)
            assertNull(vm.undoBanner.value)

            translateGate.complete(Unit)
            awaitTranslationIdle(vm)
            assertEquals("完成:待翻新文", vm.translatedText.value)

            onMain { vm.undoReplacement() }
            assertEquals("待翻新文", vm.inputText.value)
        }
    }

    @Test
    fun u6_manualLanguageSwitchKeepsUndoBannerAndSingleChannelCancelsInFlightSync() = runBlocking<Unit> {
        withFixture(initialLanguage = "zh-CN") { f ->
            val runner = simpleRunner(f)
            val entryZh = historyEntry("h-zh", "中文历史", "中文历史译文", "zh-CN", f.modelId, 100L)
            val entryEn = historyEntry("h-en", "English history", "英语历史译文", "en", f.modelId, 200L)

            // ① 替换（zh-CN -> en）后手动切换为 ja 保留撤销条；再撤销时保留用户手选的 ja
            val vm1 = f.createVm(runner, draftStore = null)
            onMain { vm1.updateInputText("我的中文原稿") }
            onMain { vm1.requestRestoreHistory(entryEn, emptyList()) }
            onMain { vm1.confirmPendingReplacement() }
            awaitTargetLanguage(vm1, f.store, "en")
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm1.undoBanner.value)

            onMain { vm1.updateTargetLanguage(Locale.JAPANESE) }
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm1.undoBanner.value)
            awaitTargetLanguage(vm1, f.store, Locale.JAPANESE.toLanguageTag())

            val writesOnUndo = AtomicInteger(0)
            f.dataStore.interceptor = { proceed ->
                writesOnUndo.incrementAndGet()
                proceed()
            }
            onMain { vm1.undoReplacement() }
            onMain {}
            assertEquals("我的中文原稿", vm1.inputText.value)
            assertEquals("", vm1.translatedText.value)
            assertNull(vm1.undoBanner.value)
            assertEquals(0, writesOnUndo.get())
            assertEquals(Locale.JAPANESE.toLanguageTag(), f.store.settingsSnapshot().translateTargetLanguage)
            assertEquals(Locale.JAPANESE, vm1.targetLanguage.value)
            f.dataStore.interceptor = null

            // 重置基线到 zh-CN
            f.store.update { it.copy(translateTargetLanguage = "zh-CN") }
            awaitTargetLanguage(vm1, f.store, "zh-CN")

            // ② zh-CN -> 历史 B(en) -> 历史 C(zh-CN)：en 写盘挂起门闩期间立刻点 C，取消在途 en 写入并持久化 zh-CN
            val vm2 = f.createVm(runner, draftStore = null)
            val calls2 = AtomicInteger(0)
            val enEntered2 = CompletableDeferred<Unit>()
            val enCancelled2 = AtomicBoolean(false)
            val enGate2 = CompletableDeferred<Unit>()
            val zhCommitted2 = CompletableDeferred<Unit>()
            f.dataStore.interceptor = { proceed ->
                when (calls2.incrementAndGet()) {
                    1 -> {
                        enEntered2.complete(Unit)
                        try {
                            enGate2.await()
                        } catch (e: CancellationException) {
                            enCancelled2.set(true)
                            throw e
                        }
                        proceed()
                    }
                    else -> proceed().also { zhCommitted2.complete(Unit) }
                }
            }

            onMain { vm2.restoreHistory(entryEn) }
            withTimeout(5_000) { enEntered2.await() }

            onMain { vm2.restoreHistory(entryZh) }
            withTimeout(5_000) { zhCommitted2.await() }
            enGate2.complete(Unit)
            onMain {}

            assertTrue("In-flight en write should be cancelled by cancelAndJoin", enCancelled2.get())
            assertEquals(2, calls2.get())
            assertEquals(entryZh.sourceText, vm2.inputText.value)
            assertEquals("zh-CN", f.store.settingsSnapshot().translateTargetLanguage)
            awaitTargetLanguage(vm2, f.store, "zh-CN")
            f.dataStore.interceptor = null

            // ③ 点历史 B(en) 后在写盘挂起门闩期间立刻撤销 -> 取消在途 en 写入，最终持久化 zh-CN 不反盖
            val vm3 = f.createVm(runner, draftStore = null)
            onMain { vm3.updateInputText("待恢复草稿") }
            val calls3 = AtomicInteger(0)
            val enEntered3 = CompletableDeferred<Unit>()
            val enCancelled3 = AtomicBoolean(false)
            val enGate3 = CompletableDeferred<Unit>()
            val zhCommitted3 = CompletableDeferred<Unit>()
            f.dataStore.interceptor = { proceed ->
                when (calls3.incrementAndGet()) {
                    1 -> {
                        enEntered3.complete(Unit)
                        try {
                            enGate3.await()
                        } catch (e: CancellationException) {
                            enCancelled3.set(true)
                            throw e
                        }
                        proceed()
                    }
                    else -> proceed().also { zhCommitted3.complete(Unit) }
                }
            }

            onMain { vm3.restoreHistory(entryEn) }
            withTimeout(5_000) { enEntered3.await() }

            onMain { vm3.undoReplacement() }
            withTimeout(5_000) { zhCommitted3.await() }
            enGate3.complete(Unit)
            onMain {}

            assertTrue("In-flight en write should be cancelled on immediate undo", enCancelled3.get())
            assertEquals(2, calls3.get())
            assertEquals("待恢复草稿", vm3.inputText.value)
            assertNull(vm3.undoBanner.value)
            assertEquals("zh-CN", f.store.settingsSnapshot().translateTargetLanguage)
            awaitTargetLanguage(vm3, f.store, "zh-CN")
        }
    }

    @Test
    fun u7_pasteAndClearCancelInFlightTranslationWhileTypingKeepsItAndUndoNeverRevivesActiveLongText() = runBlocking<Unit> {
        withFixture(initialLanguage = "zh-CN") { f ->
            val activeRun = AtomicReference(SlowStreamRun())
            val slowRunner = simpleRunner(f) { _, _, _ ->
                val run = activeRun.get()
                flow {
                    try {
                        emit("第一帧译文")
                        run.firstFrame.complete(Unit)
                        run.releaseStream.await()
                        emit("迟到的后续帧")
                    } catch (e: CancellationException) {
                        run.streamCancelled.set(true)
                        throw e
                    } finally {
                        run.streamFinished.complete(Unit)
                    }
                }
            }

            // ①a 翻译进行中点「粘贴」停旧任务，旧流后续帧不回写、不写历史
            val pasteRun = activeRun.get()
            val vm = f.createVm(slowRunner, draftStore = null)
            onMain {
                vm.updateInputText("旧原文")
                vm.translate()
            }
            withTimeout(5_000) {
                pasteRun.firstFrame.await()
                vm.translatedText.first { it == "第一帧译文" }
            }
            assertTrue(vm.translating.value)

            onMain { vm.requestPaste("新粘贴文本", emptyList()) }
            onMain { vm.confirmPendingReplacement() }
            assertFalse(vm.translating.value)
            assertEquals("新粘贴文本", vm.inputText.value)
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm.undoBanner.value)

            pasteRun.releaseStream.complete(Unit)
            withTimeout(5_000) { pasteRun.streamFinished.await() }
            onMain {}
            assertTrue(pasteRun.streamCancelled.get())
            assertFalse(vm.translating.value)
            assertEquals("第一帧译文", vm.translatedText.value)
            assertEquals(0, f.dao.count())

            // ①b 翻译进行中点「清空」停旧任务，旧流后续帧不回写、不写历史
            val clearRun = SlowStreamRun().also { activeRun.set(it) }
            onMain {
                vm.updateInputText("待清空原文")
                vm.translate()
            }
            withTimeout(5_000) {
                clearRun.firstFrame.await()
                vm.translatedText.first { it == "第一帧译文" }
            }
            assertTrue(vm.translating.value)

            onMain { vm.requestClearInput(emptyList()) }
            assertTrue(vm.pendingReplacement.value!!.isClear)
            onMain { vm.confirmPendingReplacement() }
            assertFalse(vm.translating.value)
            assertEquals("", vm.inputText.value)
            assertEquals(ReplaceUndoBanner(ReplaceUndoKind.CLEARED), vm.undoBanner.value)

            clearRun.releaseStream.complete(Unit)
            withTimeout(5_000) { clearRun.streamFinished.await() }
            onMain {}
            assertTrue(clearRun.streamCancelled.get())
            assertFalse(vm.translating.value)
            assertEquals("第一帧译文", vm.translatedText.value)
            assertEquals(0, f.dao.count())

            // ①c 手动打字 updateInputText 不取消进行中任务
            val typingRun = SlowStreamRun().also { activeRun.set(it) }
            onMain {
                vm.updateInputText("翻译中原稿")
                vm.translate()
            }
            withTimeout(5_000) {
                typingRun.firstFrame.await()
                vm.translatedText.first { it == "第一帧译文" }
            }
            assertTrue(vm.translating.value)

            onMain { vm.updateInputText("中途手打改字") }
            assertTrue(vm.translating.value)

            typingRun.releaseStream.complete(Unit)
            withTimeout(5_000) { typingRun.streamFinished.await() }
            awaitTranslationIdle(vm)
            assertFalse(typingRun.streamCancelled.get())
            assertEquals("迟到的后续帧", vm.translatedText.value)
            assertTrue(onMain { vm.isPreviousResult("中途手打改字", vm.settings.value) })
            assertEquals(1, f.dao.count())
            assertEquals("翻译中原稿", f.dao.snapshot().first().sourceText)

            // ② CLI 长文翻译进行中（_translating == true 且 longText != null 且已有 progress）触发替换后再撤销 -> longText == null
            val cliProvider = ProviderSetting.AntigravityCli(
                hostId = "linux",
                sourceRevision = "rev-u7",
            ).withCatalog(mapOf("local-cli" to ("Local CLI" to CliModelInfo())))
            val cliModel = cliProvider.models.single()
            f.store.update { current ->
                current.copy(
                    providers = current.providers.filterNot { it is ProviderSetting.AntigravityCli } + cliProvider,
                    translateModeId = cliModel.id,
                    translateTargetLanguage = "zh-CN",
                )
            }
            withTimeout(5_000) {
                f.store.settingsFlow.first { !it.init && it.translateModeId == cliModel.id }
            }

            val cliProgressEmitted = CompletableDeferred<Unit>()
            val cliGate = CompletableDeferred<Unit>()
            val cliFinished = CompletableDeferred<Unit>()
            val cliRunner = TranslationRunner(
                readSettings = { f.store.settingsFlow.first { !it.init } },
                streamTranslationWithPrivacy = { _, _, _, _, task: LongTextTask? ->
                    flow {
                        try {
                            task?.onProgress?.invoke(
                                LongTextProgress(
                                    taskId = task.taskId,
                                    stage = "翻译",
                                    current = 1,
                                    total = 3,
                                    completedText = "第一段已完成",
                                ),
                            )
                            emit("第一段已完成")
                            cliProgressEmitted.complete(Unit)
                            cliGate.await()
                            emit("三段全部完成")
                        } finally {
                            cliFinished.complete(Unit)
                        }
                    }
                },
                recordHistory = { source, translated, lang, model ->
                    f.historyRepository.add(source, translated, lang, model)
                },
            )

            val cliVm = f.createVm(cliRunner, draftStore = null)
            withTimeout(5_000) {
                cliVm.settings.first { !it.init && it.translateModeId == cliModel.id }
            }
            onMain {
                cliVm.updateInputText("超长 CLI 待翻译文本")
                cliVm.translate()
            }
            withTimeout(5_000) { cliProgressEmitted.await() }
            onMain {
                assertTrue(cliVm.translating.value)
                assertNotNull(cliVm.longText)
                assertNotNull(cliVm.longText!!.progress)
            }

            onMain { cliVm.requestPaste("打断长文的新文本", emptyList()) }
            onMain { cliVm.confirmPendingReplacement() }
            cliGate.complete(Unit)
            withTimeout(5_000) { cliFinished.await() }
            onMain {
                assertFalse(cliVm.translating.value)
                assertNull(cliVm.longText)
                assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), cliVm.undoBanner.value)
            }

            onMain { cliVm.undoReplacement() }
            onMain {
                assertEquals("超长 CLI 待翻译文本", cliVm.inputText.value)
                assertNull(cliVm.longText)
                assertFalse(cliVm.translating.value)
                assertNull(cliVm.undoBanner.value)
            }
        }
    }

    @Test
    fun u8_draftPersistenceSurvivesReentryRetriesFailedWriteHandlesColdStartRaceAndInstantExit() = runBlocking<Unit> {
        withFixture(initialLanguage = "zh-CN") { f ->
            val runner = simpleRunner(f)

            // ① 离页重进保留：输入并 flushDraft() -> 销毁 VM1 -> 新建 VM2 自动恢复原文且无旧译文无撤销条
            val (vm1, owner1) = f.createUnmanagedVm(runner)
            withTimeout(5_000) { vm1.settings.first { !it.init } }
            onMain {
                vm1.updateInputText("先翻译一段")
                vm1.translate()
            }
            awaitTranslationIdle(vm1)
            assertEquals("译:先翻译一段", vm1.translatedText.value)
            onMain {
                vm1.updateInputText("离页前留下的草稿")
                vm1.flushDraft()
                owner1.clear()
            }
            f.awaitDiskAndMain()
            assertEquals("离页前留下的草稿", f.draftStore.load())

            val vm2 = f.createVm(runner)
            withTimeout(5_000) {
                vm2.inputText.first { it == "离页前留下的草稿" }
            }
            assertEquals("离页前留下的草稿", vm2.inputText.value)
            assertEquals("", vm2.translatedText.value)
            assertNull(vm2.undoBanner.value)
            assertFalse(onMain { vm2.isPreviousResult(vm2.inputText.value, vm2.settings.value) })

            // ② 写盘失败保持 hasDirtyDraft 为真，恢复可写后再次 flushDraft() 成功落盘
            val retryDir = File(f.root, "retry-draft").apply { writeText("blocker") }
            val retryStore = TranslatorDraftStore(retryDir, f.appScope, f.disk)
            val retryVm = f.createVm(runner, draftStore = retryStore)

            onMain {
                retryVm.updateInputText("失败后应保脏重试")
                retryVm.flushDraft()
            }
            f.awaitDiskAndMain()
            assertNull(retryStore.load())
            assertTrue(retryDir.isFile)

            // 解除不可写障碍后，不再重复调用 updateInputText，直接 flushDraft() 必须成功落盘
            assertTrue(retryDir.delete())
            onMain { retryVm.flushDraft() }
            f.awaitDiskAndMain()
            assertEquals("失败后应保脏重试", retryStore.load())

            // ③ 冷启竞态：VM 读盘挂起期间抢先 updateInputText("抢先")，放行读盘后丢弃迟到读盘保留 "抢先"
            val raceDir = File(f.root, "cold-race-draft")
            val raceStore = TranslatorDraftStore(raceDir, f.appScope, f.disk)
            raceStore.saveAsync("磁盘旧草稿").join()
            assertEquals("磁盘旧草稿", raceStore.load())

            val raceLoadEnqueued = CompletableDeferred<Unit>()
            f.disk.pause { raceLoadEnqueued.complete(Unit) }
            val raceVm = f.createVm(runner, draftStore = raceStore, awaitSettingsReady = false)
            withTimeout(5_000) { raceLoadEnqueued.await() }

            onMain { raceVm.updateInputText("抢先") }
            f.disk.release()
            f.awaitDiskAndMain()
            assertEquals("抢先", onMain { raceVm.inputText.value })

            onMain { raceVm.flushDraft() }
            f.awaitDiskAndMain()
            assertEquals("抢先", raceStore.load())

            // ④ 秒退零误删：磁盘已有旧草稿，VM3 读盘返回前立刻 flushDraft() 并销毁，磁盘旧草稿完好无损
            val exitDir = File(f.root, "instant-exit-draft")
            val exitStore = TranslatorDraftStore(exitDir, f.appScope, f.disk)
            exitStore.saveAsync("磁盘原有重要草稿").join()
            assertEquals("磁盘原有重要草稿", exitStore.load())

            val exitLoadEnqueued = CompletableDeferred<Unit>()
            f.disk.pause { exitLoadEnqueued.complete(Unit) }
            val (vm3, owner3) = f.createUnmanagedVm(runner, draftStore = exitStore)
            withTimeout(5_000) { exitLoadEnqueued.await() }

            onMain {
                assertEquals("", vm3.inputText.value)
                vm3.flushDraft()
                owner3.clear()
            }
            f.disk.release()
            f.awaitDiskAndMain()
            assertEquals("磁盘原有重要草稿", exitStore.load())
        }
    }

    @Test
    fun u9_undoAndHistoryTargetLanguageIoExceptionsDoNotCrashOrLeakPendingLanguageTag() = runBlocking<Unit> {
        withFixture(initialLanguage = "zh-CN") { f ->
            val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
                uncaught.add(throwable)
            }
            try {
                val runner = simpleRunner(f)
                val entryZh = historyEntry("h-zh", "中文原句", "中文译文", "zh-CN", f.modelId, 100L)
                val entryEn = historyEntry("h-en", "English line", "英文译文", "en", f.modelId, 200L)
                val vm = f.createVm(runner, draftStore = null)

                // 先建立原稿与归属（isPreviousResult == true）
                assertTrue(onMain { vm.requestRestoreHistory(entryZh, listOf(entryZh, entryEn)) })
                onMain { vm.updateInputText("本地未存草稿") }
                assertTrue(onMain { vm.isPreviousResult("本地未存草稿", vm.settings.value) })

                // --- 场景 A：updateData 同步抛 IOException ---
                val syncThrowSeen = AtomicReference(CompletableDeferred<Unit>())
                f.dataStore.interceptor = {
                    syncThrowSeen.get().complete(Unit)
                    throw IOException("sync ENOSPC")
                }

                // 点历史切换 en 失败不崩溃，本地状态正常替换
                onMain { vm.restoreHistory(entryEn) }
                withTimeout(5_000) { syncThrowSeen.get().await() }
                onMain {}
                assertEquals(entryEn.sourceText, vm.inputText.value)
                assertEquals(entryEn.translatedText, vm.translatedText.value)
                assertEquals(ReplaceUndoBanner(ReplaceUndoKind.REPLACED), vm.undoBanner.value)
                assertEquals("zh-CN", f.store.settingsSnapshot().translateTargetLanguage)

                // 撤销回写 zh-CN 同样同步抛 IOException 不崩溃，本地原文/译文/归属全部恢复
                syncThrowSeen.set(CompletableDeferred())
                onMain { vm.undoReplacement() }
                withTimeout(5_000) { syncThrowSeen.get().await() }
                onMain {}
                assertEquals("本地未存草稿", vm.inputText.value)
                assertEquals(entryZh.translatedText, vm.translatedText.value)
                assertTrue(onMain { vm.isPreviousResult("本地未存草稿", vm.settings.value) })
                assertNull(vm.undoBanner.value)

                // 解除故障后再次切 en 必须真正写盘（证明 pendingTargetLanguageTag 未滞留在 en）
                f.dataStore.interceptor = null
                onMain { vm.restoreHistory(entryEn) }
                awaitTargetLanguage(vm, f.store, "en")

                // --- 场景 B：updateData 异步抛 IOException（专测撤销回写 zh-CN 失败不滞留 pendingTargetLanguageTag） ---
                // 此时持久化目标语言为 en；且 snapshot.previousTargetLanguageTag == "zh-CN"
                val asyncIo = Dispatchers.IO.limitedParallelism(1)
                val asyncEntered = AtomicReference(CompletableDeferred<Unit>())
                val asyncRelease = AtomicReference(CompletableDeferred<Unit>())
                f.dataStore.interceptor = {
                    withContext(asyncIo) {
                        asyncEntered.get().complete(Unit)
                        asyncRelease.get().await()
                        throw IOException("async EIO")
                    }
                }

                onMain { vm.undoReplacement() }
                withTimeout(5_000) { asyncEntered.get().await() }
                asyncRelease.get().complete(Unit)
                withTimeout(5_000) {
                    withContext(asyncIo) {}
                    onMain {}
                }

                assertEquals("本地未存草稿", vm.inputText.value)
                assertEquals(entryZh.translatedText, vm.translatedText.value)
                assertTrue(onMain { vm.isPreviousResult("本地未存草稿", vm.settings.value) })
                assertNull(vm.undoBanner.value)
                assertEquals("en", f.store.settingsSnapshot().translateTargetLanguage)

                // 解除故障后点 zh-CN 历史：若 pendingTargetLanguageTag 仍滞留 "zh-CN"，restoreHistory 会误判已一致而跳过写盘
                f.dataStore.interceptor = null
                onMain { vm.restoreHistory(entryZh) }
                awaitTargetLanguage(vm, f.store, "zh-CN")
                assertEquals("zh-CN", f.store.settingsSnapshot().translateTargetLanguage)

                assertTrue("Expected no uncaught coroutine exceptions, got: $uncaught", uncaught.isEmpty())
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            }
        }
    }
}
