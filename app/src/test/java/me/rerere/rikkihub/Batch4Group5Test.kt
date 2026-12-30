package me.rerere.rikkihub

import android.app.Application
import android.content.ContextWrapper
import androidx.navigation3.runtime.NavKey
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationManager
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.AttachmentRetentionDAO
import me.rerere.rikkihub.data.db.dao.CharacterDAO
import me.rerere.rikkihub.data.db.dao.ConversationDAO
import me.rerere.rikkihub.data.db.dao.FavoriteDAO
import me.rerere.rikkihub.data.db.dao.FolderDAO
import me.rerere.rikkihub.data.db.dao.GenMediaDAO
import me.rerere.rikkihub.data.db.dao.ManagedFileDAO
import me.rerere.rikkihub.data.db.dao.MediaCreationDAO
import me.rerere.rikkihub.data.db.dao.MemoryConsolidationDAO
import me.rerere.rikkihub.data.db.dao.MemoryDAO
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.db.dao.NoteDAO
import me.rerere.rikkihub.data.db.dao.OperationReceiptDAO
import me.rerere.rikkihub.data.db.dao.SubagentPresetLibraryDAO
import me.rerere.rikkihub.data.db.dao.TranslationHistoryDAO
import me.rerere.rikkihub.data.db.dao.BoardDAO
import me.rerere.rikkihub.data.db.dao.BoardStewardDAO
import me.rerere.rikkihub.data.db.dao.LanSyncDAO
import me.rerere.rikkihub.data.db.dao.UsageRecordDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceDeviceMountDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO
import me.rerere.rikkihub.data.db.entity.MediaCreationRecordEntity
import me.rerere.rikkihub.data.model.MediaCreationAsset
import me.rerere.rikkihub.data.model.MediaCreationAssetType
import me.rerere.rikkihub.data.model.MediaCreationParams
import me.rerere.rikkihub.data.remote.RemoteFileStore
import me.rerere.rikkihub.data.repository.MediaCreationRepository
import me.rerere.rikkihub.service.MediaCreationService
import me.rerere.rikkihub.service.MediaCreationSubmission
import me.rerere.rikkihub.utils.JsonInstant
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.coroutines.Continuation
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class Batch4Group5Test {

    @Before
    fun setUpMain() {
        Dispatchers.setMain(Dispatchers.Default)
    }

    @After
    fun tearDownMain() {
        Dispatchers.resetMain()
    }

    // ---- 补-18: RouteActivity 外部 Intent 校验与恢复导航栈净化 ----

    @Test
    fun parseConversationAndMediaDestinationsRejectInvalidUuidsAndCanonicalizeValidOnes() {
        val valid = Uuid.random()
        val upper = valid.toString().uppercase()

        assertEquals(Screen.Chat(valid.toString()), parseConversationDestination(upper))
        assertNull(parseConversationDestination(null))
        assertNull(parseConversationDestination(""))
        assertNull(parseConversationDestination("   "))
        assertNull(parseConversationDestination("not-a-uuid"))
        assertNull(parseConversationDestination("12345"))

        assertEquals(Screen.MediaCreation(valid.toString()), parseMediaCreationDestination(upper))
        assertNull(parseMediaCreationDestination(null))
        assertNull(parseMediaCreationDestination("bad-session-id"))
    }

    @Test
    fun sanitizeRestoredNavBackStackRemovesCorruptEntriesAndDowngradesInvalidOptionalIds() {
        val chatId = Uuid.random()
        val nodeId = Uuid.random()
        val mediaId = Uuid.random()
        val fallback = Screen.Chat(Uuid.random().toString())

        val stack = mutableListOf<NavKey>(
            Screen.Chat(id = "corrupt-chat-id"),
            Screen.MediaCreation(id = "corrupt-media-id"),
            Screen.Chat(
                id = chatId.toString().uppercase(),
                nodeId = "not-a-node-uuid",
                characterId = "not-a-char-uuid",
            ),
            Screen.Chat(
                id = chatId.toString(),
                nodeId = nodeId.toString().uppercase(),
                characterId = null,
            ),
            Screen.MediaCreation(id = mediaId.toString().uppercase()),
            Screen.History,
        )

        sanitizeRestoredNavBackStack(stack) { fallback }

        assertEquals(4, stack.size)
        val firstChat = stack[0] as Screen.Chat
        assertEquals(chatId.toString(), firstChat.id)
        assertNull(firstChat.nodeId)
        assertNull(firstChat.characterId)

        val secondChat = stack[1] as Screen.Chat
        assertEquals(nodeId.toString(), secondChat.nodeId)

        val media = stack[2] as Screen.MediaCreation
        assertEquals(mediaId.toString(), media.id)
        assertEquals(Screen.History, stack[3])

        // 全部项都损坏时回退至合法起始页
        val allBad = mutableListOf<NavKey>(Screen.Chat("bad"), Screen.MediaCreation("bad"))
        sanitizeRestoredNavBackStack(allBad) { fallback }
        assertEquals(listOf<NavKey>(fallback), allBad)
    }

    // ---- 2-5: MediaCreationService 应用级草稿提交保护、延迟清理与删除会话协调 ----

    @Test
    fun cancelledSubmitKeepsDraftProtectedUntilBackgroundSubmitEndsThenRunsDeferredCleanup() = runBlocking {
        val root = Files.createTempDirectory("media-creation-b4g5-").toFile()
        val appScope = AppScope()
        try {
            val enteredInsert = CompletableDeferred<Unit>()
            val releaseInsert = CompletableDeferred<Unit>()
            val service = createService(root, appScope, onGetNode = {
                enteredInsert.complete(Unit)
                releaseInsert.await()
                throw IllegalStateException("stop-before-foreground-job")
            })
            val sessionId = Uuid.random()
            val draftFile = createDraftFile(root, sessionId, "clip.png", "draft-bytes")
            val draftRelPath = draftFile.relativeTo(root).path

            val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val callerJob = callerScope.launch {
                runCatching { service.submit(sampleSubmission(sessionId, draftRelPath)) }
            }
            withTimeout(5_000) { enteredInsert.await() }

            // 页面离开取消调用方协程：后台提交仍持有应用级保护，清理与重新加载均不得误删草稿
            callerJob.cancelAndJoin()
            callerScope.cancel()
            assertTrue(draftRelPath in service.submittingDraftPathsForTesting(sessionId))

            service.cleanupRemovedDraftFiles(sessionId, setOf(draftRelPath))
            service.pruneUnusedDraftFiles(sessionId, keepPaths = emptySet())
            delay(150)
            assertTrue("Draft file must survive cleanup while background submit is active", draftFile.isFile)

            // 后台提交收尾后，之前挂起的延迟清理自动删除不再被任何 VM 选用的草稿文件
            releaseInsert.complete(Unit)
            withTimeout(5_000) {
                while (draftFile.exists() || service.submittingDraftPathsForTesting(sessionId).isNotEmpty()) {
                    delay(20)
                }
            }
            assertFalse("Deferred cleanup should delete removed draft after submit completes", draftFile.exists())
            assertTrue(service.submittingDraftPathsForTesting(sessionId).isEmpty())
        } finally {
            appScope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun reopenedVmReSelectingSameDraftFilePreventsDeferredCleanupFromDeletingIt() = runBlocking {
        val root = Files.createTempDirectory("media-creation-b4g5-reopen-").toFile()
        val appScope = AppScope()
        try {
            val enteredInsert = CompletableDeferred<Unit>()
            val releaseInsert = CompletableDeferred<Unit>()
            val service = createService(root, appScope, onGetNode = {
                enteredInsert.complete(Unit)
                releaseInsert.await()
                throw IllegalStateException("stop-before-foreground-job")
            })
            val sessionId = Uuid.random()
            val draftFile = createDraftFile(root, sessionId, "reused.png", "reused-bytes")
            val draftRelPath = draftFile.relativeTo(root).path

            val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val callerJob = callerScope.launch {
                runCatching { service.submit(sampleSubmission(sessionId, draftRelPath)) }
            }
            withTimeout(5_000) { enteredInsert.await() }

            // 旧 VM 移除并触发清理（挂入待清理队列），随后离开页面
            service.cleanupRemovedDraftFiles(sessionId, setOf(draftRelPath))
            callerJob.cancelAndJoin()
            callerScope.cancel()
            delay(100)
            assertTrue(draftFile.isFile)

            // 新 VM 重开并重新选中同名草稿文件
            val newVmToken = Uuid.random()
            service.updateActiveDraftPaths(sessionId, newVmToken, setOf(draftRelPath))

            // 后台提交完成触发待清理复核：新 VM 仍在用，绝不能删
            releaseInsert.complete(Unit)
            withTimeout(5_000) {
                while (service.submittingDraftPathsForTesting(sessionId).isNotEmpty()) {
                    delay(20)
                }
            }
            delay(150)
            assertTrue("Re-selected draft file must be preserved by active VM protection", draftFile.isFile)
            service.clearActiveDraftPaths(newVmToken)
        } finally {
            appScope.cancel()
            root.deleteRecursively()
        }
    }

    @Test
    fun deleteSessionCancelsPreparingSubmitBeforeDeletingSessionFiles() = runBlocking {
        val root = Files.createTempDirectory("media-creation-b4g5-del-").toFile()
        val appScope = AppScope()
        try {
            val enteredInsert = CompletableDeferred<Unit>()
            val cancelledDuringInsert = CompletableDeferred<Boolean>()
            var sessionDeletedInDao = false
            val service = createService(
                root = root,
                appScope = appScope,
                onGetNode = {
                    enteredInsert.complete(Unit)
                    try {
                        CompletableDeferred<Unit>().await()
                    } catch (e: CancellationException) {
                        cancelledDuringInsert.complete(true)
                        throw e
                    }
                },
                onDeleteSession = { sessionDeletedInDao = true },
            )
            val sessionId = Uuid.random()
            val draftFile = createDraftFile(root, sessionId, "pending.png", "pending-bytes")
            val draftRelPath = draftFile.relativeTo(root).path

            val submitJob = appScope.launch {
                runCatching { service.submit(sampleSubmission(sessionId, draftRelPath)) }
            }
            withTimeout(5_000) { enteredInsert.await() }

            withTimeout(5_000) { service.deleteSession(sessionId) }
            assertTrue("deleteSession must cancel in-flight preparing submit first", withTimeout(5_000) { cancelledDuringInsert.await() })
            assertTrue(sessionDeletedInDao)
            assertFalse("Session draft directory should be removed", draftFile.exists())
            assertTrue(service.submittingDraftPathsForTesting(sessionId).isEmpty())
            submitJob.join()
        } finally {
            appScope.cancel()
            root.deleteRecursively()
        }
    }

    // ---- 换媒体模型留素材：当前模型用不上的素材不写进记录，也就不会上传或发送 ----

    @Test
    fun submitRecordsOnlyWhatAPlainImageModelAccepts() = runBlocking {
        val root = Files.createTempDirectory("media-creation-switch-").toFile()
        val appScope = AppScope()
        try {
            val inserted = CompletableDeferred<MediaCreationRecordEntity>()
            val service = createService(root, appScope, onGetNode = {}, onInsertRecord = {
                inserted.complete(it)
                throw IllegalStateException("stop-before-foreground-job")
            })
            val sessionId = Uuid.random()
            fun draft(name: String) = createDraftFile(root, sessionId, name, name).relativeTo(root).path
            val submission = sampleSubmission(sessionId, draft("reference.png")).let { base ->
                base.copy(
                    assets = listOf(
                        MediaCreationAsset(draft("clip.mp4"), MediaCreationAssetType.VIDEO),
                        MediaCreationAsset(draft("first.png"), role = ImageRole.FIRST_FRAME),
                    ) + base.assets,
                )
            }

            runCatching { service.submit(submission) }
            val record = withTimeout(5_000) { inserted.await() }

            val inputs = JsonInstant.decodeFromString<List<MediaCreationAsset>>(record.inputs)
            assertEquals(listOf("in_0.png", "in_1.png"), inputs.map { it.path.substringAfterLast('/') })
            assertEquals(List(2) { ImageRole.REFERENCE }, inputs.map { it.role })
            assertEquals(List(2) { MediaCreationAssetType.IMAGE }, inputs.map { it.type })
        } finally {
            appScope.cancel()
            root.deleteRecursively()
        }
    }

    private fun createDraftFile(root: File, sessionId: Uuid, name: String, text: String): File {
        val dir = File(root, "media_creation/$sessionId/draft").apply { mkdirs() }
        return File(dir, name).apply { writeText(text) }
    }

    private fun sampleSubmission(sessionId: Uuid, draftRelPath: String): MediaCreationSubmission {
        val provider = MediaGenerationProviderSetting.OpenAI(
            name = "OpenAI",
            apiKey = "sk-test",
            models = listOf(MediaGenerationModel(modelId = "gpt-image-1", kind = MediaKind.IMAGE)),
        )
        return MediaCreationSubmission(
            sessionId = sessionId,
            provider = provider,
            model = provider.models.first(),
            prompt = "test",
            params = MediaCreationParams(),
            assets = listOf(MediaCreationAsset(path = draftRelPath, type = MediaCreationAssetType.IMAGE)),
        )
    }

    private fun createService(
        root: File,
        appScope: AppScope,
        onGetNode: suspend () -> Unit,
        onDeleteSession: () -> Unit = {},
        onInsertRecord: (MediaCreationRecordEntity) -> Unit = {},
    ): MediaCreationService {
        val app = object : Application() {
            override fun getFilesDir(): File = root
            override fun getApplicationContext() = this
        }
        val dao = Proxy.newProxyInstance(
            MediaCreationDAO::class.java.classLoader,
            arrayOf(MediaCreationDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getNode" -> invokeSuspend(args!!.last() as Continuation<Any?>) {
                    onGetNode()
                    null
                }
                "insertRecord" -> onInsertRecord(args!!.first() as MediaCreationRecordEntity)
                "getRecordsOfSession" -> emptyList<Any>()
                "deleteSession" -> {
                    onDeleteSession()
                    Unit
                }
                else -> null
            }
        } as MediaCreationDAO
        val db = FakeAppDatabase(dao)
        val repository = MediaCreationRepository(
            context = object : ContextWrapper(app) {
                override fun getFilesDir(): File = root
            },
            database = db,
            dao = dao,
            json = JsonInstant,
        )
        return MediaCreationService(
            context = app,
            appScope = appScope,
            settingsStore = allocate(SettingsStore::class.java),
            repository = repository,
            manager = allocate(MediaGenerationManager::class.java),
            remoteFileStore = allocate(RemoteFileStore::class.java),
            okHttpClient = OkHttpClient(),
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun invokeSuspend(cont: Continuation<Any?>, block: suspend () -> Any?): Any? {
        val fn = block as (Continuation<Any?>) -> Any?
        return fn(cont)
    }

    private inner class FakeAppDatabase(private val mediaDao: MediaCreationDAO) : AppDatabase() {
        private val direct = Executor { it.run() }
        override fun clearAllTables() = Unit
        override fun createInvalidationTracker(): InvalidationTracker =
            InvalidationTracker(this, emptyMap(), emptyMap(), "media_creation_session")
        override val transactionExecutor: Executor get() = direct
        override fun beginTransaction() = Unit
        override fun setTransactionSuccessful() = Unit
        override fun endTransaction() = Unit
        override fun inTransaction(): Boolean = false
        override val openHelper: SupportSQLiteOpenHelper get() = unusedProxy()
        override fun conversationDao(): ConversationDAO = unusedProxy()
        override fun memoryDao(): MemoryDAO = unusedProxy()
        override fun memoryConsolidationDao(): MemoryConsolidationDAO = unusedProxy()
        override fun genMediaDao(): GenMediaDAO = unusedProxy()
        override fun messageNodeDao(): MessageNodeDAO = unusedProxy()
        override fun managedFileDao(): ManagedFileDAO = unusedProxy()
        override fun favoriteDao(): FavoriteDAO = unusedProxy()
        override fun workspaceDao(): WorkspaceDAO = unusedProxy()
        override fun workspaceDeviceMountDao(): WorkspaceDeviceMountDAO = unusedProxy()
        override fun workspaceRemoteConfigDao(): WorkspaceRemoteConfigDAO = unusedProxy()
        override fun workspaceSandboxConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceSandboxConfigDAO = unusedProxy()
        override fun subagentPresetLibraryDao(): SubagentPresetLibraryDAO = unusedProxy()
        override fun folderDao(): FolderDAO = unusedProxy()
        override fun operationReceiptDao(): OperationReceiptDAO = unusedProxy()
        override fun attachmentRetentionDao(): AttachmentRetentionDAO = unusedProxy()
        override fun translationHistoryDao(): TranslationHistoryDAO = unusedProxy()
        override fun mediaCreationDao(): MediaCreationDAO = mediaDao
        override fun characterDao(): CharacterDAO = unusedProxy()
        override fun usageRecordDao(): UsageRecordDAO = unusedProxy()
        override fun lanSyncDao(): LanSyncDAO = unusedProxy()
        override fun boardDao(): BoardDAO = unusedProxy()
        override fun codexDialogDao(): me.rerere.rikkihub.data.codex.CodexDialogDao = error("unused")
        override fun boardStewardDao(): BoardStewardDAO = unusedProxy()
        override fun workDao() = error("unused")
        override fun distillDao() = error("unused")
        override fun noteDao(): NoteDAO = unusedProxy()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocate(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
    }

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> unusedProxy(): T = Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java),
    ) { _, method, _ -> error("Unexpected call to ${T::class.simpleName}.${method.name}") } as T
}
