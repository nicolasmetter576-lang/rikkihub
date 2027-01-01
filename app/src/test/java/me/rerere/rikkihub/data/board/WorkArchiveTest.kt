package me.rerere.rikkihub.data.board

import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.WorkDAO
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.Executors

class WorkArchiveTest {
    private val env = FakeWorkEnv()

    @After
    fun tearDown() {
        env.close()
    }

    @Test
    fun `stage writes version and blocks in one transaction without post-write readback and batched read matches text`(): Unit = runBlocking {
        val archive = WorkArchive(env.database)
        // > 20 blocks (> 640K chars) with multi-byte CJK + emoji surrogate pairs across 32K boundaries.
        val unit = "春风归航山海🌙月明ABC123\n"
        val text = unit.repeat(42_000)

        val staged = archive.stage("c1", "t1", "Long Report", text)
        assertEquals("stage must use a single transaction", 1, env.txBeginCount)
        assertEquals("stage must commit once", 1, env.txCommittedCount)
        assertEquals("stage must not insert blocks one by one", 0, env.dao.singleBlockInsertCalls)
        assertEquals("stage must batch insert all blocks", 1, env.dao.batchBlockInsertCalls)
        assertTrue("version insert must run inside transaction", env.dao.versionInsertedInTx)
        assertTrue("block batch insert must run inside transaction", env.dao.blocksInsertedInTx)
        assertEquals("stage must not perform post-write single block readback", 0, env.dao.singleBlockReadCalls)
        assertEquals("stage must not perform post-write range readback", 0, env.dao.blocksRangeCalls)

        val published = archive.publish(staged, "DOCUMENT")
        val blockCount = env.dao.storedBlockCount(published.sha256)
        assertTrue("expected > 16 blocks to exercise batched pagination, got $blockCount", blockCount > 16)

        val readBack = archive.text(published.id)
        assertEquals(text, readBack)
        assertEquals("read must use blocksRange, never single block query", 0, env.dao.singleBlockReadCalls)
        val expectedBatches = (blockCount + 15) / 16
        assertEquals("read must batch 16 blocks per query", expectedBatches, env.dao.blocksRangeCalls)
    }

    @Test
    fun `stage rejects fingerprint mismatch and rolls back atomically on write failure`(): Unit = runBlocking {
        val archive = WorkArchive(env.database)
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                archive.stage("c1", null, "Bad FP", "hello world", fingerprint = "0".repeat(64) to 11L)
            }
        }
        assertEquals("mismatched fingerprint must fail before opening a transaction", 0, env.txBeginCount)

        env.dao.failNextInsertBlocks = true
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                archive.stage("c1", null, "Disk Full", "payload".repeat(10_000), id = "v-fail")
            }
        }
        assertNull("transaction rollback must remove staged version", env.dao.rawVersion("v-fail"))
        assertEquals("transaction rollback must leave zero blocks", 0, env.dao.totalBlocks())

        // Pre-existing corrupt duplicate block skipped by IGNORE must be detected and rejected on stage().
        val dupText = "duplicate-content-check-🌙"
        val (dupHash, _) = WorkArchive.fingerprint(dupText)
        env.dao.putRawBlock(dupHash, 0, "corrupted-bytes".encodeToByteArray())
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                archive.stage("c1", null, "Corrupt Dup", dupText, id = "v-corrupt-dup")
            }
        }
        assertNull("corrupt duplicate check failure must roll back staged version", env.dao.rawVersion("v-corrupt-dup"))
    }

    @Test
    fun `copyTo uses single pass up to 1 MiB, batches above 1 MiB, and writes zero bytes on corruption`(): Unit = runBlocking {
        val archive = WorkArchive(env.database)

        // Small/medium payload (<= 1 MiB): single pass read + verify before writing output.
        val mediumText = "medium-line-内容-🌙\n".repeat(12_000)
        val medium = archive.publish(archive.stage("c1", null, "Medium", mediumText), "DOCUMENT")
        val mediumBlocks = env.dao.storedBlockCount(medium.sha256)
        env.dao.resetReadCounters()

        val mediumOut = ByteArrayOutputStream()
        archive.copyTo(medium.id, mediumOut)
        assertArrayEquals(mediumText.encodeToByteArray(), mediumOut.toByteArray())
        assertEquals("<= 1 MiB copyTo should perform only one batched read pass", (mediumBlocks + 15) / 16, env.dao.blocksRangeCalls)

        // Corrupt a block -> copyTo must throw and expose 0 bytes.
        val savedBlock = env.dao.getRawBlock(medium.sha256, 0)!!.copyOf()
        env.dao.corruptBlock(medium.sha256, 0)
        val corruptOut = ByteArrayOutputStream()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { archive.copyTo(medium.id, corruptOut) }
        }
        assertEquals("corrupt payload must never write bytes to output", 0, corruptOut.size())

        // Restore block 0 and remove a middle block -> position gap must throw and write 0 bytes.
        env.dao.putRawBlock(medium.sha256, 0, savedBlock)
        if (mediumBlocks > 2) {
            env.dao.removeRawBlock(medium.sha256, 1)
            val gapOut = ByteArrayOutputStream()
            assertThrows(IllegalStateException::class.java) {
                runBlocking { archive.copyTo(medium.id, gapOut) }
            }
            assertEquals("missing middle block must never write bytes to output", 0, gapOut.size())
        }

        // Large payload (> 1 MiB): succeeds validly and writes 0 bytes when final block is corrupted.
        val largeText = "A".repeat(1_200_000)
        val large = archive.publish(archive.stage("c1", null, "Large", largeText), "DOCUMENT")
        val largeBlocks = env.dao.storedBlockCount(large.sha256)
        assertTrue(large.bytes > (1L shl 20))
        val largeOut = ByteArrayOutputStream()
        archive.copyTo(large.id, largeOut)
        assertArrayEquals(largeText.encodeToByteArray(), largeOut.toByteArray())

        env.dao.corruptBlock(large.sha256, largeBlocks - 1)
        val largeCorruptOut = ByteArrayOutputStream()
        assertThrows(IllegalStateException::class.java) {
            runBlocking { archive.copyTo(large.id, largeCorruptOut) }
        }
        assertEquals("corrupt >1 MiB payload must never write bytes to output", 0, largeCorruptOut.size())
    }

    @Test
    fun `empty text stages, reads, and copies cleanly`(): Unit = runBlocking {
        val archive = WorkArchive(env.database)
        val staged = archive.stage("c1", null, "Empty", "")
        assertEquals(0L, staged.bytes)
        assertEquals(1, env.txBeginCount)
        assertEquals(0, env.dao.batchBlockInsertCalls)
        val published = archive.publish(staged, "DOCUMENT")
        assertEquals("", archive.text(published.id))
        val out = ByteArrayOutputStream()
        archive.copyTo(published.id, out)
        assertEquals(0, out.size())
    }

    private class FakeWorkEnv {
        private val txPool = Executors.newSingleThreadExecutor()

        private class TxFrame {
            var depth = 0
            var succeeded = false
            var snapshot: Snapshot? = null
        }

        private data class Snapshot(
            val versions: Map<String, WorkVersion>,
            val blocks: Map<Pair<String, Int>, ByteArray>,
        )

        private val txFrame = ThreadLocal.withInitial { TxFrame() }
        @Volatile var txBeginCount = 0
        @Volatile var txCommittedCount = 0

        val dao = FakeWorkDAO(inTransaction = { txFrame.get().depth > 0 })

        private val dummySqliteDb: SupportSQLiteDatabase = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, _, _ -> null } as SupportSQLiteDatabase

        private val dummyOpenHelper: SupportSQLiteOpenHelper = object : SupportSQLiteOpenHelper {
            override val databaseName: String = "fake-work-archive"
            override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
            override val writableDatabase: SupportSQLiteDatabase = dummySqliteDb
            override val readableDatabase: SupportSQLiteDatabase = dummySqliteDb
            override fun close() = Unit
        }

        val database: AppDatabase = object : AppDatabase() {
            override val transactionExecutor: Executor get() = txPool

            @Suppress("OVERRIDE_DEPRECATION")
            override fun beginTransaction() {
                val frame = txFrame.get()
                if (frame.depth == 0) {
                    txBeginCount++
                    frame.succeeded = false
                    frame.snapshot = dao.takeSnapshot()
                }
                frame.depth++
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun setTransactionSuccessful() {
                val frame = txFrame.get()
                if (frame.depth == 1) {
                    frame.succeeded = true
                }
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun endTransaction() {
                val frame = txFrame.get()
                frame.depth--
                if (frame.depth == 0) {
                    val snap = frame.snapshot
                    frame.snapshot = null
                    if (frame.succeeded) {
                        txCommittedCount++
                    } else if (snap != null) {
                        dao.restoreSnapshot(snap)
                    }
                }
            }

            override fun inTransaction(): Boolean = txFrame.get().depth > 0
            override fun clearAllTables() = Unit
            override fun createInvalidationTracker(): InvalidationTracker =
                InvalidationTracker(this, emptyMap(), emptyMap(), "work_version")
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

        class FakeWorkDAO(private val inTransaction: () -> Boolean) : WorkDAO {
            private val versions = LinkedHashMap<String, WorkVersion>()
            private val blocks = LinkedHashMap<Pair<String, Int>, ByteArray>()

            @Volatile var singleBlockInsertCalls = 0
            @Volatile var batchBlockInsertCalls = 0
            @Volatile var singleBlockReadCalls = 0
            @Volatile var blocksRangeCalls = 0
            @Volatile var versionInsertedInTx = false
            @Volatile var blocksInsertedInTx = false
            @Volatile var failNextInsertBlocks = false

            fun resetReadCounters() {
                singleBlockReadCalls = 0
                blocksRangeCalls = 0
            }

            fun takeSnapshot(): Snapshot = Snapshot(
                versions = LinkedHashMap(versions),
                blocks = blocks.mapValuesTo(LinkedHashMap()) { it.value.copyOf() },
            )

            fun restoreSnapshot(snap: Snapshot) {
                versions.clear()
                versions.putAll(snap.versions)
                blocks.clear()
                snap.blocks.forEach { (k, v) -> blocks[k] = v.copyOf() }
            }

            fun rawVersion(id: String): WorkVersion? = versions[id]
            fun storedBlockCount(sha256: String): Int = blocks.keys.count { it.first == sha256 }
            fun totalBlocks(): Int = blocks.size
            fun getRawBlock(sha256: String, position: Int): ByteArray? = blocks[sha256 to position]
            fun putRawBlock(sha256: String, position: Int, body: ByteArray) { blocks[sha256 to position] = body.copyOf() }
            fun removeRawBlock(sha256: String, position: Int) { blocks.remove(sha256 to position) }
            fun corruptBlock(sha256: String, position: Int) {
                val cur = blocks.getValue(sha256 to position)
                cur[0] = (cur[0].toInt() xor 0xFF).toByte()
            }

            override suspend fun insert(block: WorkBlock) {
                singleBlockInsertCalls++
                blocks.putIfAbsent(block.sha256 to block.position, block.body.copyOf())
            }

            override suspend fun insertBlocks(blocks: List<WorkBlock>): List<Long> {
                batchBlockInsertCalls++
                blocksInsertedInTx = inTransaction()
                if (failNextInsertBlocks) {
                    failNextInsertBlocks = false
                    throw IllegalStateException("simulated disk full")
                }
                return blocks.mapIndexed { idx, b ->
                    val existing = this.blocks.putIfAbsent(b.sha256 to b.position, b.body.copyOf())
                    if (existing == null) (idx + 1).toLong() else -1L
                }
            }

            override suspend fun block(hash: String, position: Int): ByteArray? {
                singleBlockReadCalls++
                return blocks[hash to position]?.copyOf()
            }

            override suspend fun blocksRange(sha256: String, from: Int, to: Int): List<WorkBlock> {
                blocksRangeCalls++
                return blocks.entries
                    .filter { (k, _) -> k.first == sha256 && k.second in from until to }
                    .sortedBy { it.key.second }
                    .map { (k, v) -> WorkBlock(k.first, k.second, v.copyOf()) }
            }

            override suspend fun insert(version: WorkVersion) {
                versionInsertedInTx = inTransaction()
                check(version.id !in versions) { "duplicate version ${version.id}" }
                versions[version.id] = version
            }

            override suspend fun update(version: WorkVersion): Int {
                if (version.id !in versions) return 0
                versions[version.id] = version
                return 1
            }

            override suspend fun storedContents(): List<WorkVersion> =
                versions.values.filter { it.kind != "STAGING" }

            override suspend fun unpublishedBefore(before: Long): List<WorkVersion> =
                versions.values.filter { it.kind == "STAGING" && it.createdAt < before }

            override suspend fun version(id: String): WorkVersion? =
                versions[id]?.takeIf { it.kind != "STAGING" }

            override suspend fun removeVersion(id: String) {
                versions.remove(id)
            }

            override suspend fun release(hash: String) {
                if (versions.values.none { it.sha256 == hash }) {
                    blocks.keys.removeAll { it.first == hash }
                }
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
            override suspend fun get(id: String): WorkTask? = null
            override suspend fun find(conversationId: String, key: String): WorkTask? = null
            override suspend fun insert(task: WorkTask) = Unit
            override suspend fun update(task: WorkTask) = Unit
            override suspend fun deleteTasks(conversationId: String) = Unit
            override suspend fun deleteTask(id: String) = Unit
            override suspend fun insert(attempt: WorkAttempt) = Unit
            override suspend fun update(attempt: WorkAttempt) = Unit
            override suspend fun attempt(id: String, attempt: Int): WorkAttempt? = null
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
            override suspend fun operation(taskId: String, operationId: String): WorkOperation? = null
            override suspend fun receipt(id: String, position: String): WorkOperation? = null
            override suspend fun approvals(conversationId: String, messageId: String): List<WorkOperation> = emptyList()
            override suspend fun operations(id: String): List<WorkOperation> = emptyList()
            override suspend fun insert(operation: WorkOperation) = Unit
            override suspend fun update(operation: WorkOperation) = Unit
            override suspend fun deleteOperation(taskId: String, operationId: String) = Unit
            override fun observeDocument(id: String): Flow<List<WorkVersion>> = emptyFlow()
            override suspend fun latest(documentId: String): Int? =
                versions.values.filter { it.documentId == documentId }.maxOfOrNull { it.version }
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
        }
    }
}
