package me.rerere.rikkihub.data.files

import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.db.entity.AttachmentRetentionEntity
import me.rerere.rikkihub.web.routes.StorageProtectionEvaluator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class AttachmentRetentionSweeperTest {
    private fun entry(path: String) = AttachmentRetentionEntity(path, "", "file:///x/$path", "released", 0, 10)

    @Test fun deletesOnlyUnreferencedAndRevivesReferencedAndKeepsUncertain() = runBlocking {
        val entries = listOf("upload/free.png", "upload/msg.png", "upload/avatar.png", "upload/leased.png", "upload/err.png")
            .map(::entry)
        val released = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val sweeper = AttachmentRetentionSweeper(
            expired = { entries },
            release = { released += it },
            evaluator = StorageProtectionEvaluator(
                dbHasReference = { _, rel -> if (rel == "upload/err.png") error("db down") else rel == "upload/msg.png" },
                sessionRefUrls = { emptySet() },
                settingsRefUrls = { setOf("file:///data/user/0/x/files/upload/avatar.png") },
            ),
            leaseExpiry = { if (it == "upload/leased.png") Long.MAX_VALUE else null },
            canonicalUrl = { "file:///data/user/0/x/files/$it" },
            createdAt = { 0L },
            deleteFile = { path, stillFree -> stillFree() && deleted.add(path) },
            nowMillis = { 100_000_000L },
        )
        val result = sweeper.sweep()
        assertEquals(listOf("upload/free.png"), deleted)
        assertEquals(setOf("upload/free.png", "upload/msg.png", "upload/avatar.png"), released.toSet())
        assertEquals(AttachmentRetentionSweeper.Result(deleted = 1, revived = 2, kept = 2), result)
    }

    @Test fun failedDeleteKeepsTheEntry() = runBlocking {
        val released = mutableListOf<String>()
        val sweeper = AttachmentRetentionSweeper(
            expired = { listOf(entry("upload/a.png")) },
            release = { released += it },
            evaluator = StorageProtectionEvaluator({ _, _ -> false }, { emptySet() }, { emptySet() }),
            leaseExpiry = { null }, canonicalUrl = { "file:///f/$it" }, createdAt = { 0L },
            deleteFile = { _, _ -> false }, nowMillis = { 100_000_000L },
        )
        assertEquals(1, sweeper.sweep().kept)
        assertEquals(emptyList<String>(), released)
    }

    @Test fun batchCollectorScansOnceAndSkipsWhenNoExpiredEntries() = runBlocking {
        val batchCalls = AtomicInteger(0)
        val emptySweeper = AttachmentRetentionSweeper(
            expired = { emptyList() },
            release = {},
            evaluator = StorageProtectionEvaluator(
                dbHasReference = { _, _ -> false },
                sessionRefUrls = { emptySet() },
                settingsRefUrls = { emptySet() },
                dbCollectReferencedUploadPaths = { batchCalls.incrementAndGet(); emptySet() },
            ),
            leaseExpiry = { null }, canonicalUrl = { "file:///f/$it" }, createdAt = { 0L },
            deleteFile = { _, _ -> true }, nowMillis = { 100_000_000L },
        )
        assertEquals(AttachmentRetentionSweeper.Result(deleted = 0, revived = 0, kept = 0), emptySweeper.sweep())
        assertEquals(0, batchCalls.get())

        val released = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val entries = listOf("upload/free1.png", "upload/free2.png", "upload/in_db.png", "upload/in_font.ttf").map(::entry)
        val sweeper = AttachmentRetentionSweeper(
            expired = { entries },
            release = { released += it },
            evaluator = StorageProtectionEvaluator(
                dbHasReference = { _, _ -> error("must not call per-item dbHasReference when batch collector succeeds") },
                sessionRefUrls = { emptySet() },
                settingsRefUrls = { setOf("upload/in_font.ttf") },
                dbCollectReferencedUploadPaths = {
                    batchCalls.incrementAndGet()
                    setOf("upload/in_db.png")
                },
            ),
            leaseExpiry = { null },
            canonicalUrl = { "file:///data/user/0/x/files/$it" },
            createdAt = { 0L },
            deleteFile = { path, stillFree -> stillFree() && deleted.add(path) },
            nowMillis = { 100_000_000L },
        )
        val result = sweeper.sweep()
        assertEquals(1, batchCalls.get())
        assertEquals(listOf("upload/free1.png", "upload/free2.png"), deleted)
        assertEquals(setOf("upload/free1.png", "upload/free2.png", "upload/in_db.png", "upload/in_font.ttf"), released.toSet())
        assertEquals(AttachmentRetentionSweeper.Result(deleted = 2, revived = 2, kept = 0), result)
    }

    @Test fun batchCollectorErrorFailsClosedAndKeepsAllEntries() = runBlocking {
        val deleted = mutableListOf<String>()
        val released = mutableListOf<String>()
        val sweeper = AttachmentRetentionSweeper(
            expired = { listOf(entry("upload/a.png"), entry("upload/b.png")) },
            release = { released += it },
            evaluator = StorageProtectionEvaluator(
                dbHasReference = { _, _ -> false },
                sessionRefUrls = { emptySet() },
                settingsRefUrls = { emptySet() },
                dbCollectReferencedUploadPaths = { throw IllegalStateException("sqlite corrupt") },
            ),
            leaseExpiry = { null }, canonicalUrl = { "file:///f/$it" }, createdAt = { 0L },
            deleteFile = { path, stillFree -> stillFree() && deleted.add(path) }, nowMillis = { 100_000_000L },
        )
        val result = sweeper.sweep()
        assertEquals(AttachmentRetentionSweeper.Result(deleted = 0, revived = 0, kept = 2), result)
        assertTrue(deleted.isEmpty())
        assertTrue(released.isEmpty())
    }

    @Test fun restoreGenerationChangeMidSweepRechecksAndRevivesRestoredAttachment() = runBlocking {
        var gen = 1L
        val deleted = mutableListOf<String>()
        val released = mutableListOf<String>()
        val sweeper = AttachmentRetentionSweeper(
            expired = { listOf(entry("upload/first.png"), entry("upload/restored.png")) },
            release = { released += it },
            evaluator = StorageProtectionEvaluator(
                dbHasReference = { _, rel -> rel == "upload/restored.png" },
                sessionRefUrls = { emptySet() },
                settingsRefUrls = { emptySet() },
                dbCollectReferencedUploadPaths = { emptySet() },
                restoreGeneration = { gen },
            ),
            leaseExpiry = { null }, canonicalUrl = { "file:///f/$it" }, createdAt = { 0L },
            deleteFile = { path, _ ->
                deleted += path
                // 删完第一张后，用户恰好恢复了引用 restored.png 的会话
                gen = 2L
                true
            },
            nowMillis = { 100_000_000L },
        )
        val result = sweeper.sweep()
        assertEquals(listOf("upload/first.png"), deleted)
        assertEquals(setOf("upload/first.png", "upload/restored.png"), released.toSet())
        assertEquals(AttachmentRetentionSweeper.Result(deleted = 1, revived = 1, kept = 0), result)
    }

    @Test fun referenceAddedAfterTheBatchSnapshotBlocksTheDelete() = runBlocking {
        val settingsRefs = mutableSetOf<String>()
        val deleted = mutableListOf<String>()
        val sweeper = AttachmentRetentionSweeper(
            expired = { listOf(entry("upload/avatar.png")) },
            release = { error("must not release: the next sweep revives it") },
            evaluator = StorageProtectionEvaluator(
                dbHasReference = { _, _ -> false },
                sessionRefUrls = { emptySet() },
                settingsRefUrls = { settingsRefs.toSet() },
                dbCollectReferencedUploadPaths = { emptySet() },
            ),
            leaseExpiry = { null },
            canonicalUrl = { "file:///data/user/0/x/files/$it" },
            // Runs after the batch snapshot: the user picks the file as an avatar mid-sweep.
            createdAt = { settingsRefs += it; 0L },
            deleteFile = { path, stillFree -> stillFree() && deleted.add(path) },
            nowMillis = { 100_000_000L },
        )
        val result = sweeper.sweep()
        assertTrue("deleted a file that settings now reference: $deleted", deleted.isEmpty())
        assertEquals(AttachmentRetentionSweeper.Result(deleted = 0, revived = 0, kept = 1), result)
    }
}
