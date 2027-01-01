package me.rerere.rikkihub.data.ai.tools

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.data.board.WorkAttempt
import me.rerere.rikkihub.data.board.WorkBlock
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkOperation
import me.rerere.rikkihub.data.board.WorkReference
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.WorkDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.WorkTarget
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceShellStatus
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class WorkspaceDiscoveryPaginationPerfTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var scope: CoroutineScope
    private lateinit var reviewEnv: FakeReviewEnv

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        reviewEnv = FakeReviewEnv()
    }

    @After
    fun tearDown() {
        scope.cancel()
        reviewEnv.close()
    }

    private class CountingRemoteHashBackend(
        private val delegate: LocalWorkspaceBackend,
        @Volatile var remoteHashEnabled: Boolean = true,
    ) : WorkspaceBackend by delegate {
        val readCallsByPath = ConcurrentHashMap<String, AtomicInteger>()
        val sha256CallsByPath = ConcurrentHashMap<String, AtomicInteger>()

        fun readCount(path: String): Int = readCallsByPath[path]?.get() ?: 0
        fun sha256Count(path: String): Int = sha256CallsByPath[path]?.get() ?: 0

        fun resetCounts() {
            readCallsByPath.clear()
            sha256CallsByPath.clear()
        }

        override fun <T> readRootfsFileBounded(
            root: String,
            path: String,
            maxBytes: Long,
            mounts: WorkspaceMountSelection,
            read: (InputStream) -> T,
        ): T {
            readCallsByPath.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
            return delegate.readRootfsFileBounded(root, path, maxBytes, mounts, read)
        }

        override fun rootfsFileSha256OrNull(
            root: String,
            path: String,
            mounts: WorkspaceMountSelection,
        ): String? {
            if (!remoteHashEnabled) return null
            sha256CallsByPath.computeIfAbsent(path) { AtomicInteger(0) }.incrementAndGet()
            val hostFile = delegate.resolveRootfsFile(root, path, mounts) ?: return null
            if (!hostFile.isFile) return null
            return sha256Hex(hostFile.readBytes())
        }
    }

    companion object {
        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private data class DiscoveryHarness(
        val workspace: WorkspaceEntity,
        val filesDir: File,
        val backend: CountingRemoteHashBackend,
        val repository: WorkspaceRepository,
    )

    private fun createHarness(remoteHashEnabled: Boolean = true): DiscoveryHarness {
        val appFiles = tempFolder.newFolder("app-${System.nanoTime()}")
        val workspace = WorkspaceEntity(
            id = "ws-disc",
            name = "discovery-test",
            root = "ws-disc",
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = 1L,
            updatedAt = 1L,
            exposeUpload = false,
            exposeSkills = false,
        )
        val manager = WorkspaceManager(File(appFiles, "workspaces")).apply { ensureWorkspace(workspace.root) }
        val localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), File(appFiles, "native"), null)
        val countingBackend = CountingRemoteHashBackend(localBackend, remoteHashEnabled = remoteHashEnabled)
        val dao = Proxy.newProxyInstance(
            WorkspaceDAO::class.java.classLoader,
            arrayOf(WorkspaceDAO::class.java),
        ) { _, method, args ->
            check(method.name == "getById") { "Unexpected DAO call: ${method.name}" }
            workspace.takeIf { args?.firstOrNull() == it.id }
        } as WorkspaceDAO
        val settings = SettingsStore.forTesting(
            PreferenceDataStoreFactory.create(scope = scope) { File(appFiles, "settings.preferences_pb") },
            MutationRuntime(File(appFiles, "mutation"), File(appFiles, "restore.marker")),
            scope,
        )
        val repository = WorkspaceRepository(dao, countingBackend, settings)
        return DiscoveryHarness(
            workspace = workspace,
            filesDir = manager.filesDir(workspace.root),
            backend = countingBackend,
            repository = repository,
        )
    }

    @Test
    fun `cursor pagination skips full downloads of unchanged earlier files via remote sha256 with identical matches`() = runBlocking {
        val withHash = createHarness(remoteHashEnabled = true)
        val withoutHash = createHarness(remoteHashEnabled = false)

        val names = (1..320).map { "ch_%04d.md".format(it) }
        for (name in names) {
            val content = "prefix-padding-text ".repeat(3) + "刀锋针点 target-$name " + "suffix-pad ".repeat(3)
            File(withHash.filesDir, name).writeText(content)
            File(withoutHash.filesDir, name).writeText(content)
        }

        // Page 1
        val page1Text = withHash.repository.discover(withHash.workspace.id, "/workspace", null, true, "刀锋针点", null)
        val page1 = Json.parseToJsonElement(page1Text).jsonObject
        val cursor1 = page1["nextCursor"]?.jsonPrimitive?.content
        assertNotNull("Expected pagination across 260 files", cursor1)
        val page1Paths = page1.getValue("matches").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content }
        assertTrue(page1Paths.size in 10 until names.size)
        val strictlyEarlierPaths = page1Paths.dropLast(1)

        // Page 2 with remote SHA-256 enabled: unchanged files strictly before cursor must have ZERO readRootfsBounded downloads!
        withHash.backend.resetCounts()
        val page2Text = withHash.repository.discover(withHash.workspace.id, "/workspace", null, true, "刀锋针点", cursor1)
        val page2 = Json.parseToJsonElement(page2Text).jsonObject
        assertFalse("Unchanged files must not trigger recheck", "recheck" in page2)

        for (earlier in strictlyEarlierPaths) {
            assertEquals(
                "Unchanged earlier file $earlier must NOT be re-downloaded on page 2",
                0,
                withHash.backend.readCount(earlier),
            )
            assertEquals(
                "Unchanged earlier file $earlier should be verified once via remote sha256",
                1,
                withHash.backend.sha256Count(earlier),
            )
        }
        // Boundary file at cursor (position == after) must NOT skip scanning via remote hash.
        val boundaryPath = page1Paths.last()
        assertEquals(0, withHash.backend.sha256Count(boundaryPath))
        assertEquals(1, withHash.backend.readCount(boundaryPath))

        // Drain all remaining pages on both remote-hash and fallback harnesses and compare exact matches & offsets!
        suspend fun collectAll(h: DiscoveryHarness): List<Triple<String, Long, String>> {
            val all = mutableListOf<Triple<String, Long, String>>()
            var cursor: String? = null
            do {
                val obj = Json.parseToJsonElement(
                    h.repository.discover(h.workspace.id, "/workspace", null, true, "刀锋针点", cursor),
                ).jsonObject
                for (row in obj.getValue("matches").jsonArray) {
                    val m = row.jsonObject
                    all += Triple(
                        m.getValue("path").jsonPrimitive.content,
                        m.getValue("offset").jsonPrimitive.content.toLong(),
                        m.getValue("text").jsonPrimitive.content,
                    )
                }
                cursor = obj["nextCursor"]?.jsonPrimitive?.content
            } while (cursor != null)
            return all
        }

        val matchesWithHash = collectAll(withHash)
        val matchesWithoutHash = collectAll(withoutHash)
        assertEquals(names.size, matchesWithHash.size)
        assertEquals("Remote-hash fast path must produce 100% identical matches/offsets/snippets", matchesWithoutHash, matchesWithHash)
    }

    @Test
    fun `same-length same-mtime external edit triggers fallback read and recheck modified`() = runBlocking {
        val h = createHarness(remoteHashEnabled = true)
        val names = (1..320).map { "doc_%04d.md".format(it) }
        val pad = "p".repeat(60)
        for (name in names) {
            File(h.filesDir, name).writeText("AAAA 刀锋 needle $pad $name")
        }

        val page1 = Json.parseToJsonElement(
            h.repository.discover(h.workspace.id, "/workspace", null, true, "刀锋", null),
        ).jsonObject
        val cursor1 = page1.getValue("nextCursor").jsonPrimitive.content

        // Modify doc_0001.md with identical byte length and identical mtime!
        val firstFile = File(h.filesDir, "doc_0001.md")
        val oldBytes = firstFile.readBytes()
        val oldMtime = firstFile.lastModified()
        val newBytes = "BBBB 刀锋 needle $pad doc_0001.md".toByteArray(StandardCharsets.UTF_8)
        assertEquals(oldBytes.size, newBytes.size)
        firstFile.writeBytes(newBytes)
        firstFile.setLastModified(oldMtime)

        h.backend.resetCounts()
        val page2 = Json.parseToJsonElement(
            h.repository.discover(h.workspace.id, "/workspace", null, true, "刀锋", cursor1),
        ).jsonObject

        // Remote sha256 mismatches previousDigest -> must fall back to readRootfsBounded and report modified in recheck.
        assertEquals(1, h.backend.sha256Count("/workspace/doc_0001.md"))
        assertEquals(1, h.backend.readCount("/workspace/doc_0001.md"))
        // Unchanged neighbor doc_0002.md still has 0 full downloads.
        assertEquals(0, h.backend.readCount("/workspace/doc_0002.md"))

        val recheck = page2.getValue("recheck").jsonArray.map {
            it.jsonObject.getValue("path").jsonPrimitive.content to it.jsonObject.getValue("reason").jsonPrimitive.content
        }
        assertEquals(listOf("/workspace/doc_0001.md" to "modified"), recheck)
    }

    @Test
    fun `newly added earlier files and binary files are never falsely skipped`() = runBlocking {
        val h = createHarness(remoteHashEnabled = true)
        // Binary file sorted early before regular files.
        File(h.filesDir, "0000_bin.dat").writeBytes("刀锋\u0000binary".toByteArray(StandardCharsets.UTF_8))
        val names = (1..320).map { "ch_%04d.md".format(it) }
        val pad = "q".repeat(60)
        for (name in names) {
            File(h.filesDir, name).writeText("line 刀锋 content $pad $name")
        }

        val page1 = Json.parseToJsonElement(
            h.repository.discover(h.workspace.id, "/workspace", null, true, "刀锋", null),
        ).jsonObject
        assertEquals(1, page1.getValue("unreadable").jsonPrimitive.intOrNull)
        val cursor1 = page1.getValue("nextCursor").jsonPrimitive.content

        // Add a brand new file strictly before cursor, and also turn ch_0002.md into a binary file with same byte length.
        File(h.filesDir, "0001_new.md").writeText("new 刀锋 added")
        val turnedBinary = File(h.filesDir, "ch_0002.md")
        val origLen = turnedBinary.readBytes().size
        turnedBinary.writeBytes(ByteArray(origLen) { idx -> if (idx == 0) 0 else 'x'.code.toByte() })

        h.backend.resetCounts()
        val page2 = Json.parseToJsonElement(
            h.repository.discover(h.workspace.id, "/workspace", null, true, "刀锋", cursor1),
        ).jsonObject

        // 1. Previously binary 0000_bin.dat was stored as "error:Binary file" -> must NOT call remote sha256 and MUST re-read!
        assertEquals(0, h.backend.sha256Count("/workspace/0000_bin.dat"))
        assertEquals(1, h.backend.readCount("/workspace/0000_bin.dat"))

        // 2. Newly added 0001_new.md is not in cursor previous map -> must NOT call remote sha256 and MUST read!
        assertEquals(0, h.backend.sha256Count("/workspace/0001_new.md"))
        assertEquals(1, h.backend.readCount("/workspace/0001_new.md"))

        // 3. ch_0002.md turned binary (hash changed) -> falls back to readRootfsBounded and catches Binary file!
        assertEquals(1, h.backend.sha256Count("/workspace/ch_0002.md"))
        assertEquals(1, h.backend.readCount("/workspace/ch_0002.md"))

        // 4. Unchanged ch_0001.md still skipped with 0 downloads!
        assertEquals(0, h.backend.readCount("/workspace/ch_0001.md"))

        assertEquals(2, page2.getValue("unreadable").jsonPrimitive.intOrNull)
        assertEquals(false, page2.getValue("complete").jsonPrimitive.booleanOrNull)

        val recheckMap = page2.getValue("recheck").jsonArray.associate {
            it.jsonObject.getValue("path").jsonPrimitive.content to it.jsonObject.getValue("reason").jsonPrimitive.content
        }
        assertEquals("added", recheckMap["/workspace/0001_new.md"])
        assertEquals("modified", recheckMap["/workspace/ch_0002.md"])
    }

    @Test
    fun `independent WorkRun checkReviewSource semantics stay 100 percent equivalent on fast-path skip and tamper`() = runBlocking {
        val h = createHarness(remoteHashEnabled = true)
        val names = (1..320).map { "rev_%04d.md".format(it) }
        val pad = "r".repeat(60)
        for (name in names) {
            File(h.filesDir, name).writeText("review 刀锋 payload $pad $name")
        }

        val ledger = WorkLedger(reviewEnv.database)
        val parentTask = WorkTask(
            id = "parent-1",
            conversationId = "conv-1",
            operationKey = "parent-1",
            requestHash = "req-p",
            anchor = "a",
            role = "main",
            label = "main",
            backend = "LOCAL",
            contextKey = "",
            payload = "",
            autoWake = true,
            independent = false,
            parentId = null,
            controlParentId = null,
            inputId = "in-p",
            createdAt = 1L,
            status = WorkStatus.RUNNING,
            attempt = 1,
            lease = "lease-p",
        )
        val reviewTask = parentTask.copy(
            id = "reviewer-1",
            operationKey = "reviewer-1",
            role = "reviewer",
            label = "reviewer",
            independent = true,
            parentId = "parent-1",
            controlParentId = "parent-1",
            attempt = 1,
            lease = "lease-r",
        )
        reviewEnv.dao.putTask(parentTask)
        reviewEnv.dao.putTask(reviewTask)
        reviewEnv.dao.putAttempt(WorkAttempt("parent-1", 1, "lease-p", 1L))
        val workRun = WorkRun(
            ledger = ledger,
            task = reviewTask,
            target = WorkTarget(branch = "b", authorization = "auth", parentAttempt = 1),
            config = CollaborationConfig(),
            events = emptyList(),
            delivery = null,
            resuming = false,
            workspaceId = h.workspace.id,
            current = { true },
        )

        // Page 1 under independent WorkRun pins review source digests.
        val page1 = withContext(workRun) {
            Json.parseToJsonElement(
                h.repository.discover(h.workspace.id, "/workspace", null, true, "刀锋", null),
            ).jsonObject
        }
        val cursor1 = page1.getValue("nextCursor").jsonPrimitive.content
        val pinnedCountAfterPage1 = reviewEnv.dao.reviewReadOperationCount("parent-1")
        assertTrue("Page 1 must pin review_read operations", pinnedCountAfterPage1 > 10)

        // Page 2 with unchanged files: hits fast path (0 downloads for rev_0001.md) AND still checks review source cleanly.
        h.backend.resetCounts()
        reviewEnv.dao.resetOperationLookups()
        val page2Ok = withContext(workRun) {
            Json.parseToJsonElement(
                h.repository.discover(h.workspace.id, "/workspace", null, true, "刀锋", cursor1),
            ).jsonObject
        }
        assertEquals(0, h.backend.readCount("/workspace/rev_0001.md"))
        assertEquals(1, h.backend.sha256Count("/workspace/rev_0001.md"))
        assertEquals(0, page2Ok.getValue("unreadable").jsonPrimitive.intOrNull)
        assertTrue(
            "Fast-path skip must still verify pinned digests via WorkRun.checkReviewSource",
            reviewEnv.dao.operationLookups.get() >= pinnedCountAfterPage1,
        )

        // Now tamper with the pinned review digest for rev_0001.md while keeping file bytes unchanged on disk:
        // proves fast-path skip STILL executes checkReviewSource and catches the review-source mismatch!
        val rev1Digest = sha256Hex(File(h.filesDir, "rev_0001.md").readBytes())
        assertTrue(reviewEnv.dao.tamperPinnedDigest("parent-1", rev1Digest, "0".repeat(64)))

        h.backend.resetCounts()
        val page2Tampered = withContext(workRun) {
            Json.parseToJsonElement(
                h.repository.discover(h.workspace.id, "/workspace", null, true, "刀锋", cursor1),
            ).jsonObject
        }
        assertEquals(
            "Fast-path checkReviewSource failure must be caught without needing a full download",
            0,
            h.backend.readCount("/workspace/rev_0001.md"),
        )
        assertEquals(1, page2Tampered.getValue("unreadable").jsonPrimitive.intOrNull)
        val recheckPaths = page2Tampered.getValue("recheck").jsonArray.map {
            it.jsonObject.getValue("path").jsonPrimitive.content
        }
        assertTrue("/workspace/rev_0001.md" in recheckPaths)
    }

    private class FakeReviewEnv {
        private val txPool = Executors.newSingleThreadExecutor()
        val dao = FakeReviewWorkDAO()

        private val dummySqliteDb: SupportSQLiteDatabase = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, _, _ -> null } as SupportSQLiteDatabase

        private val dummyOpenHelper: SupportSQLiteOpenHelper = object : SupportSQLiteOpenHelper {
            override val databaseName: String = "fake-review-discovery"
            override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
            override val writableDatabase: SupportSQLiteDatabase = dummySqliteDb
            override val readableDatabase: SupportSQLiteDatabase = dummySqliteDb
            override fun close() = Unit
        }

        val database: AppDatabase = object : AppDatabase() {
            override val transactionExecutor: Executor get() = txPool
            @Volatile private var depth = 0

            @Suppress("OVERRIDE_DEPRECATION")
            override fun beginTransaction() { depth++ }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun setTransactionSuccessful() = Unit

            @Suppress("OVERRIDE_DEPRECATION")
            override fun endTransaction() { depth = (depth - 1).coerceAtLeast(0) }

            override fun inTransaction(): Boolean = depth > 0
            override fun clearAllTables() = Unit
            override fun createInvalidationTracker(): InvalidationTracker =
                InvalidationTracker(this, emptyMap(), emptyMap(), "work_operation")
            override val openHelper: SupportSQLiteOpenHelper = dummyOpenHelper
            override fun codexDialogDao(): me.rerere.rikkihub.data.codex.CodexDialogDao = error("unused")
            override fun conversationDao() = error("unused")
            override fun memoryDao() = error("unused")
            override fun memoryConsolidationDao() = error("unused")
            override fun genMediaDao() = error("unused")
            override fun messageNodeDao() = error("unused")
            override fun managedFileDao() = error("unused")
            override fun noteDao() = error("unused")
            override fun favoriteDao() = error("unused")
            override fun workspaceDao() = error("unused")
            override fun workspaceDeviceMountDao() = error("unused")
            override fun workspaceRemoteConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO = error("unused")
            override fun workspaceSandboxConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceSandboxConfigDAO = error("unused")
            override fun subagentPresetLibraryDao() = error("unused")
            override fun folderDao() = error("unused")
            override fun operationReceiptDao() = error("unused")
            override fun attachmentRetentionDao() = error("unused")
            override fun translationHistoryDao() = error("unused")
            override fun mediaCreationDao() = error("unused")
            override fun characterDao() = error("unused")
            override fun usageRecordDao() = error("unused")
            override fun lanSyncDao() = error("unused")
            override fun boardDao() = error("unused")
            override fun boardStewardDao() = error("unused")
            override fun workDao(): WorkDAO = dao
            override fun distillDao() = error("unused")
        }

        fun close() {
            txPool.shutdownNow()
        }
    }

    private class FakeReviewWorkDAO : WorkDAO {
        private val tasks = ConcurrentHashMap<String, WorkTask>()
        private val attempts = ConcurrentHashMap<Pair<String, Int>, WorkAttempt>()
        private val operations = ConcurrentHashMap<Pair<String, String>, WorkOperation>()
        val operationLookups = AtomicInteger(0)

        fun putTask(task: WorkTask) { tasks[task.id] = task }
        fun putAttempt(attempt: WorkAttempt) { attempts[attempt.taskId to attempt.attempt] = attempt }
        fun resetOperationLookups() { operationLookups.set(0) }

        fun reviewReadOperationCount(ownerTaskId: String): Int =
            operations.values.count { it.taskId == ownerTaskId && it.name == "review_read" }

        fun tamperPinnedDigest(ownerTaskId: String, oldDigest: String, newDigest: String): Boolean {
            val match = operations.entries.firstOrNull {
                it.key.first == ownerTaskId && it.value.name == "review_read" && it.value.parametersHash == oldDigest
            } ?: return false
            operations[match.key] = match.value.copy(parametersHash = newDigest)
            return true
        }

        override suspend fun get(id: String): WorkTask? = tasks[id]
        override suspend fun attempt(id: String, attempt: Int): WorkAttempt? = attempts[id to attempt]
        override suspend fun operation(taskId: String, operationId: String): WorkOperation? {
            operationLookups.incrementAndGet()
            return operations[taskId to operationId]
        }
        override suspend fun insert(operation: WorkOperation) {
            operations[operation.taskId to operation.operationId] = operation
        }

        override fun observe(conversationId: String): Flow<List<WorkTask>> = emptyFlow()
        override suspend fun list(conversationId: String): List<WorkTask> = emptyList()
        override fun observeReady(): Flow<List<WorkTask>> = emptyFlow()
        override fun observeOverview(): Flow<List<WorkTask>> = emptyFlow()
        override fun observeRecovery(): Flow<List<WorkTask>> = emptyFlow()
        override suspend fun recovery(): List<WorkTask> = emptyList()
        override suspend fun active(): List<WorkTask> = emptyList()
        override fun observeActive(): Flow<List<WorkTask>> = emptyFlow()
        override fun hasWork(): Flow<Boolean> = emptyFlow()
        override suspend fun unfinished(conversationId: String): List<WorkTask> = emptyList()
        override suspend fun waitingFor(memberId: String): List<WorkTask> = emptyList()
        override suspend fun find(conversationId: String, key: String): WorkTask? = null
        override suspend fun insert(task: WorkTask) { tasks[task.id] = task }
        override suspend fun update(task: WorkTask) { tasks[task.id] = task }
        override suspend fun deleteTasks(conversationId: String) = Unit
        override suspend fun deleteTask(id: String) { tasks.remove(id) }
        override suspend fun insert(attempt: WorkAttempt) { attempts[attempt.taskId to attempt.attempt] = attempt }
        override suspend fun update(attempt: WorkAttempt) { attempts[attempt.taskId to attempt.attempt] = attempt }
        override suspend fun history(id: String, attempt: Int): WorkAttempt? = null
        override suspend fun attempts(id: String): List<WorkAttempt> = emptyList()
        override suspend fun delivery(id: String): WorkDelivery? = null
        override suspend fun deliveries(id: String): List<WorkDelivery> = emptyList()
        override suspend fun openQuestions(id: String): List<WorkDelivery> = emptyList()
        override suspend fun deferrals(): List<WorkOperation> = emptyList()
        override suspend fun unsettledContacts(): List<WorkOperation> = emptyList()
        override suspend fun pending(id: String): List<WorkDelivery> = emptyList()
        override suspend fun inbox(id: String, attempt: Int): List<WorkDelivery> = emptyList()
        override suspend fun insert(delivery: WorkDelivery) = Unit
        override suspend fun update(delivery: WorkDelivery) = Unit
        override suspend fun receipt(id: String, position: String): WorkOperation? = null
        override suspend fun approvals(conversationId: String, messageId: String): List<WorkOperation> = emptyList()
        override suspend fun operations(id: String): List<WorkOperation> = operations.values.filter { it.taskId == id }
        override suspend fun update(operation: WorkOperation) { operations[operation.taskId to operation.operationId] = operation }
        override suspend fun deleteOperation(taskId: String, operationId: String) { operations.remove(taskId to operationId) }
        override suspend fun insert(block: WorkBlock) = Unit
        override suspend fun insertBlocks(blocks: List<WorkBlock>): List<Long> = emptyList()
        override suspend fun block(hash: String, position: Int): ByteArray? = null
        override suspend fun blocksRange(sha256: String, from: Int, to: Int): List<WorkBlock> = emptyList()
        override suspend fun insert(version: WorkVersion) = Unit
        override suspend fun update(version: WorkVersion): Int = 0
        override suspend fun storedContents(): List<WorkVersion> = emptyList()
        override suspend fun unpublishedBefore(before: Long): List<WorkVersion> = emptyList()
        override suspend fun version(id: String): WorkVersion? = null
        override fun observeDocument(id: String): Flow<List<WorkVersion>> = emptyFlow()
        override suspend fun latest(documentId: String): Int? = null
        override suspend fun files(taskId: String): List<WorkVersion> = emptyList()
        override suspend fun documents(conversationId: String?): List<WorkVersion> = emptyList()
        override fun observeDocuments(conversationId: String?): Flow<List<WorkVersion>> = emptyFlow()
        override suspend fun hasDocuments(): Boolean = false
        override suspend fun insert(reference: WorkReference) = Unit
        override suspend fun clearReferences(conversationId: String) = Unit
        override suspend fun ownedVersions(conversationId: String): List<WorkVersion> = emptyList()
        override suspend fun accessible(conversationId: String, id: String): Boolean = false
        override suspend fun referencedVersions(): List<String> = emptyList()
        override suspend fun librarySnapshots(): List<WorkVersion> = emptyList()
        override suspend fun firstRecipient(id: String): String? = null
        override suspend fun removeVersion(id: String) = Unit
        override suspend fun release(hash: String) = Unit
    }
}
