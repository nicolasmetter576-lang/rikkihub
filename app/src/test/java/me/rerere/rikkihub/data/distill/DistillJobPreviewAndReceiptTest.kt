package me.rerere.rikkihub.data.distill

import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteStatement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DistillJobPreviewAndReceiptTest {

    // ---- D2: Preview table isolation, incremental append, B-3 resetEpoch & hard assertion ----

    @Test
    fun streamingPreviewPersistWritesOnlyPreviewTableAndZeroJobUpdates() = runBlocking {
        val state = InMemoryDistillState()
        val dao = state.asDao()
        val job = sampleActiveJob(id = "job-1", styleId = "style-1", attempt = 1, seq = 1L)
        state.jobs[job.id] = job

        val epoch = AtomicLong(0L)
        val snap1 = PreviewPersistSnapshot(
            resetEpoch = 0L,
            fullText = "第一段流式输出",
            usage = DistillJobUsage(promptTokens = 100L, completionTokens = 20L, totalTokens = 120L),
            seq = 2L,
            now = 2_000L,
        )
        val res1 = persistJobPreviewInTx(
            dao = dao,
            jobId = job.id,
            attempt = job.attempt,
            restoreGeneration = job.restoreGeneration,
            processToken = job.processToken,
            currentResetEpoch = { epoch.get() },
            snapshot = snap1,
            committed = null,
        )
        assertTrue(res1 is PreviewWriteResult.Committed)
        val committed1 = (res1 as PreviewWriteResult.Committed).state
        assertNotNull(committed1)
        assertEquals("Normal streaming frame must perform ZERO updates to distill_job", 0, state.jobUpdateCount.get())
        assertEquals(1, state.previewUpsertCount.get())

        val snap2 = PreviewPersistSnapshot(
            resetEpoch = 0L,
            fullText = "第一段流式输出，第二段追加",
            usage = DistillJobUsage(promptTokens = 100L, completionTokens = 45L, totalTokens = 145L),
            seq = 3L,
            now = 2_350L,
        )
        val res2 = persistJobPreviewInTx(
            dao = dao,
            jobId = job.id,
            attempt = job.attempt,
            restoreGeneration = job.restoreGeneration,
            processToken = job.processToken,
            currentResetEpoch = { epoch.get() },
            snapshot = snap2,
            committed = committed1,
        )
        val committed2 = (res2 as PreviewWriteResult.Committed).state!!
        assertEquals("In-place append must reuse exclusive preview_blob_id", committed1!!.blobId, committed2.blobId)
        assertEquals("Second streaming frame must still perform ZERO updates to distill_job", 0, state.jobUpdateCount.get())
        assertEquals(2, state.previewUpsertCount.get())

        val storedPreview = state.jobPreviews[job.id]
        assertNotNull(storedPreview)
        assertEquals(3L, storedPreview!!.seq)
        assertEquals("第一段流式输出，第二段追加", DistillChunkCodec.readBlob(dao, storedPreview.previewBlobId))
    }

    @Test
    fun incrementalAppendAcrossChunkBoundaryAndSurrogatePairMatchesFullText() = runBlocking {
        val state = InMemoryDistillState()
        val dao = state.asDao()
        val job = sampleActiveJob(id = "job-surrogate", styleId = "style-1", attempt = 1, seq = 1L)
        state.jobs[job.id] = job
        val epoch = AtomicLong(0L)

        // End chunk 0 right on a high surrogate at index 32_767; next append supplies its low surrogate!
        val high = "\uD83D"
        val low = "\uDE00"
        val firstText = "甲".repeat(DISTILL_CHUNK_MAX_CHARS - 1) + high
        val res1 = persistJobPreviewInTx(
            dao = dao,
            jobId = job.id,
            attempt = job.attempt,
            restoreGeneration = job.restoreGeneration,
            processToken = job.processToken,
            currentResetEpoch = { epoch.get() },
            snapshot = PreviewPersistSnapshot(0L, firstText, DistillJobUsage(), seq = 2L, now = 1_000L),
            committed = null,
        ) as PreviewWriteResult.Committed

        val secondText = firstText + low + "乙".repeat(500)
        val res2 = persistJobPreviewInTx(
            dao = dao,
            jobId = job.id,
            attempt = job.attempt,
            restoreGeneration = job.restoreGeneration,
            processToken = job.processToken,
            currentResetEpoch = { epoch.get() },
            snapshot = PreviewPersistSnapshot(0L, secondText, DistillJobUsage(), seq = 3L, now = 1_350L),
            committed = res1.state,
        ) as PreviewWriteResult.Committed

        val blobId = res2.state!!.blobId
        assertEquals(res1.state!!.blobId, blobId)
        assertEquals(secondText, DistillChunkCodec.readBlob(dao, blobId))

        // Verify chunk 0 did NOT split the surrogate pair across chunk boundary.
        val chunks = state.chunks[blobId]!!.values.sortedBy { it.chunkIndex }
        assertEquals(2, chunks.size)
        assertFalse("Chunk 0 must not end with high surrogate", chunks[0].content.last().isHighSurrogate())
        assertFalse("Chunk 1 must not start with low surrogate", chunks[1].content.first().isLowSurrogate())
        assertEquals(DISTILL_CHUNK_MAX_CHARS - 1, chunks[0].charLength)
        assertEquals(0, chunks[0].startOffset)
        assertEquals(DISTILL_CHUNK_MAX_CHARS - 1, chunks[1].startOffset)

        // Third append only rewrites tail chunk 1, leaving chunk 0 untouched.
        val insertsBefore = state.chunkInsertCount.get()
        val thirdText = secondText + "丙".repeat(120)
        val res3 = persistJobPreviewInTx(
            dao = dao,
            jobId = job.id,
            attempt = job.attempt,
            restoreGeneration = job.restoreGeneration,
            processToken = job.processToken,
            currentResetEpoch = { epoch.get() },
            snapshot = PreviewPersistSnapshot(0L, thirdText, DistillJobUsage(), seq = 4L, now = 1_700L),
            committed = res2.state,
        ) as PreviewWriteResult.Committed
        assertEquals(blobId, res3.state!!.blobId)
        assertEquals(thirdText, DistillChunkCodec.readBlob(dao, blobId))
        assertEquals("Only the tail chunk should be rewritten", 1, state.lastInsertedChunkBatchSize.get())
        assertTrue(state.chunkInsertCount.get() == insertsBefore + 1)
    }

    @Test
    fun onResetIncrementsResetEpochDrainsWriterAndBlocksStaleAppendToDeletedBlob() = runBlocking {
        val state = InMemoryDistillState()
        val dao = state.asDao()
        val job = sampleActiveJob(id = "job-reset", styleId = "style-1", attempt = 1, seq = 1L)
        state.jobs[job.id] = job
        val resetEpoch = AtomicLong(0L)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val firstWriteDone = CompletableDeferred<String>()
        val postResetDone = CompletableDeferred<String>()
        try {
            val writer = DistillPreviewWriter(scope) { snap, committed ->
                val result = persistJobPreviewInTx(
                    dao = dao,
                    jobId = job.id,
                    attempt = job.attempt,
                    restoreGeneration = job.restoreGeneration,
                    processToken = job.processToken,
                    currentResetEpoch = { resetEpoch.get() },
                    snapshot = snap,
                    committed = committed,
                )
                if (result is PreviewWriteResult.Committed && result.state != null) {
                    if (snap.resetEpoch == 0L && !firstWriteDone.isCompleted) {
                        firstWriteDone.complete(result.state!!.blobId)
                    } else if (snap.resetEpoch == 1L && !postResetDone.isCompleted) {
                        postResetDone.complete(result.state!!.blobId)
                    }
                }
                result
            }

            // Write initial multi-chunk preview at epoch 0.
            val initialText = "甲".repeat(DISTILL_CHUNK_MAX_CHARS + 200)
            writer.enqueue(PreviewPersistSnapshot(0L, initialText, DistillJobUsage(), seq = 9L, now = 1_000L))
            val oldBlobId = firstWriteDone.await()
            assertEquals(initialText, DistillChunkCodec.readBlob(dao, oldBlobId))

            // Simulate onReset: increment resetEpoch, drain writer, delete preview row + GC oldBlobId, bump job.seq=10.
            val newEpoch = resetEpoch.incrementAndGet()
            writer.resetAndDrain(newEpoch) {
                val cur = state.jobs[job.id]!!
                val oldPrev = state.jobPreviews.remove(job.id)
                state.jobs[job.id] = cur.copy(streamingPreviewBlobId = null, seq = 10L, updatedAt = 1_100L)
                if (oldPrev != null) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldPrev.previewBlobId)
                }
            }
            assertNull("Old preview row must be removed on reset", state.jobPreviews[job.id])
            assertTrue("Old preview chunks must be GC'd on reset", state.chunks[oldBlobId].isNullOrEmpty())

            // Stale frame from epoch 0 arriving after reset must be completely ignored.
            writer.enqueue(PreviewPersistSnapshot(0L, initialText + "残余", DistillJobUsage(), seq = 11L, now = 1_150L))

            // Fresh post-reset frame at epoch 1 MUST allocate a brand-new UUID and write complete text.
            val freshText = "重置后全新正文"
            writer.enqueue(PreviewPersistSnapshot(newEpoch, freshText, DistillJobUsage(), seq = 12L, now = 1_200L))
            val newBlobId = postResetDone.await()

            assertNotEquals("Post-reset preview must allocate a brand-new UUID", oldBlobId, newBlobId)
            assertTrue("Old deleted blob must NEVER receive partial chunks after reset", state.chunks[oldBlobId].isNullOrEmpty())
            assertEquals(freshText, DistillChunkCodec.readBlob(dao, newBlobId))

            writer.closeAndDrain()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun hardAssertionAllocatesFreshUuidWhenExistingPreviewMissingOrMismatched() = runBlocking {
        val state = InMemoryDistillState()
        val dao = state.asDao()
        val job = sampleActiveJob(id = "job-guard", styleId = "style-1", attempt = 1, seq = 1L)
        state.jobs[job.id] = job
        val epoch = AtomicLong(0L)

        val text1 = "前缀".repeat(DISTILL_CHUNK_MAX_CHARS / 2 + 50)
        val res1 = persistJobPreviewInTx(
            dao = dao,
            jobId = job.id,
            attempt = job.attempt,
            restoreGeneration = job.restoreGeneration,
            processToken = job.processToken,
            currentResetEpoch = { epoch.get() },
            snapshot = PreviewPersistSnapshot(0L, text1, DistillJobUsage(), seq = 5L, now = 1_000L),
            committed = null,
        ) as PreviewWriteResult.Committed
        val staleCommitted = res1.state!!

        // Simulate DB preview row removed & old blob deleted behind writer's back (B-3 worst-case interleaving).
        state.jobPreviews.remove(job.id)
        state.chunks.remove(staleCommitted.blobId)

        val text2 = text1 + "新尾巴"
        val res2 = persistJobPreviewInTx(
            dao = dao,
            jobId = job.id,
            attempt = job.attempt,
            restoreGeneration = job.restoreGeneration,
            processToken = job.processToken,
            currentResetEpoch = { epoch.get() },
            snapshot = PreviewPersistSnapshot(0L, text2, DistillJobUsage(), seq = 6L, now = 1_350L),
            committed = staleCommitted,
        ) as PreviewWriteResult.Committed

        val newBlobId = res2.state!!.blobId
        assertNotEquals("Missing DB preview row must force fresh UUID instead of in-place tail append", staleCommitted.blobId, newBlobId)
        assertTrue("Deleted old blob must remain empty", state.chunks[staleCommitted.blobId].isNullOrEmpty())
        assertEquals("Full text must be intact without truncation", text2, DistillChunkCodec.readBlob(dao, newBlobId))
    }

    @Test
    fun previewIdentityMergeRespectsExplicitEmptyClearAndMergesBriefWithLive() {
        val entity = sampleActiveJob(
            id = "job-merge",
            styleId = "style-1",
            attempt = 2,
            seq = 5L,
            legacyPreviewBlobId = "legacy-blob",
        )

        // 1. Matching preview row with non-empty blob supersedes legacy column and advances seq/updatedAt.
        val matchingPreview = DistillJobPreviewEntity(
            jobId = entity.id,
            attempt = 2,
            restoreGeneration = entity.restoreGeneration,
            processToken = entity.processToken,
            seq = 9L,
            previewBlobId = "new-preview-blob",
            usageJson = JsonInstant.encodeToString(DistillJobUsage(promptTokens = 50L, completionTokens = 30L, totalTokens = 80L)),
            updatedAt = 9_999L,
        )
        val resolved = DistillJobPreviewMerge.resolve(entity, matchingPreview)
        assertEquals("new-preview-blob", resolved.previewBlobId)
        assertTrue(resolved.hasStreamingPreview)
        assertEquals(9L, resolved.seq)
        assertEquals(9_999L, resolved.updatedAt)

        // 2. Matching preview row with empty string "" means explicitly cleared — NEVER fall back to legacy column.
        val clearedPreview = matchingPreview.copy(seq = 10L, previewBlobId = "")
        val resolvedCleared = DistillJobPreviewMerge.resolve(entity, clearedPreview)
        assertNull(resolvedCleared.previewBlobId)
        assertFalse(resolvedCleared.hasStreamingPreview)
        assertEquals(10L, resolvedCleared.seq)

        // 3. Mismatched attempt/token falls back cleanly to entity column.
        val wrongAttemptPreview = matchingPreview.copy(attempt = 1)
        val resolvedFallback = DistillJobPreviewMerge.resolve(entity, wrongAttemptPreview)
        assertEquals("legacy-blob", resolvedFallback.previewBlobId)
        assertEquals(5L, resolvedFallback.seq)

        // 4. latestJobBrief merges DB preview AND newer live snapshot cleanly.
        val briefFromPreview = DistillJobPreviewMerge.mergeEntityWithPreviewToBrief(entity, matchingPreview)
        assertEquals(9L, briefFromPreview.seq)
        assertEquals(9_999L, briefFromPreview.updatedAt)

        val liveJob = DistillJob(
            id = entity.id,
            styleId = entity.styleId,
            operationId = entity.operationId,
            attempt = 2,
            seq = 15L,
            processToken = entity.processToken,
            restoreGeneration = entity.restoreGeneration,
            status = DistillJobStatus.RUNNING,
            updatedAt = 15_000L,
        )
        val briefFromLive = DistillJobPreviewMerge.mergeEntityWithPreviewToBrief(entity, matchingPreview, live = liveJob)
        assertEquals(15L, briefFromLive.seq)
        assertEquals(15_000L, briefFromLive.updatedAt)
    }

    // ---- D3: GZIP style_update receipt compression, v1 compatibility, and purgeStylesInTx cleanup ----

    @Test
    fun receiptPayloadCodecCompressesLargeJsonAndDecodesLegacyPlaintextV1() {
        // Realistic ~1 MiB hot-edited source text inside a JSON receipt payload.
        val paragraph = "青石巷口灯笼微晃，雨丝沿着飞檐落下，远处传来低沉钟声与车马声响。"
        val largeText = buildString(520_000) {
            repeat(15_000) { i ->
                append("第").append(i % 200).append("段：").append(paragraph).append('\n')
            }
        }
        val rawJson = """{"type":"applied","source":"${largeText.replace("\n", "\\n")}"}"""
        val encoded = DistillReceiptPayloadCodec.encode(rawJson)

        assertTrue("Encoded receipt must carry gz1: prefix", encoded.startsWith(DistillReceiptPayloadCodec.GZIP_PREFIX))
        val ratio = encoded.length.toDouble() / rawJson.length.toDouble()
        assertTrue("Expected >70% compression on large prose receipt, got ratio=$ratio", ratio < 0.30)
        assertEquals("Round-trip decode must be 100% lossless", rawJson, DistillReceiptPayloadCodec.decode(encoded))

        // Legacy plaintext v1 JSON (no gz1: prefix) must decode transparently without error.
        val legacyV1 = """{"type":"applied","replayed":false,"appliedFields":["name"]}"""
        assertEquals(legacyV1, DistillReceiptPayloadCodec.decode(legacyV1))
    }

    @Test
    fun updateStylePersistsCompressedReceiptReplaysV1AndExpandsGetOperationRecord() = runBlocking {
        val state = InMemoryDistillState()
        val dao = state.asDao()
        val db = FakeDistillDatabase(dao)
        val repo = DistillRepository(database = db, dao = dao, restoreGeneration = { "gen-1" }, clock = { 5_000L })

        val styleId = "style-receipt"
        state.styles[styleId] = DistillStyleEntity(
            id = styleId,
            revision = 1L,
            name = "初始文风",
            createdAt = 1_000L,
            updatedAt = 1_000L,
        )

        val opId = "op-gzip-1"
        val req = DistillStyleUpdateRequest(
            operationId = opId,
            styleId = styleId,
            baseRevision = 1L,
            metadataPatch = DistillMetadataPatch(
                name = DistillFieldChange(base = "初始文风", next = "压缩回执文风"),
            ),
        )
        val first = repo.updateStyle(req)
        assertTrue(first is DistillStyleUpdateResult.Applied)
        val applied = first as DistillStyleUpdateResult.Applied
        assertFalse(applied.replayed)
        assertEquals("压缩回执文风", applied.style.name)

        // Raw chunk stored in distill_operation must be gz1:-compressed.
        val opKey = "$DISTILL_OP_STYLE_UPDATE:$opId"
        val storedOp = state.operations[opKey]
        assertNotNull(storedOp)
        val storedRawBlob = DistillChunkCodec.readBlob(dao, storedOp!!.payloadBlobId)
        assertTrue("Stored style_update receipt must be GZIP-encoded", storedRawBlob.startsWith("gz1:"))

        // Replay must decode gz1: accurately and set replayed = true.
        val replayed = repo.updateStyle(req)
        assertTrue(replayed is DistillStyleUpdateResult.Applied)
        assertTrue((replayed as DistillStyleUpdateResult.Applied).replayed)
        assertEquals("压缩回执文风", replayed.style.name)

        // getOperationRecord must transparently expand gz1: back to plain JSON.
        val record = repo.getOperationRecord(opKey)
        assertNotNull(record)
        assertFalse("getOperationRecord must transparently expand gz1:", record!!.payloadJson.startsWith("gz1:"))
        val decodedFromRecord = JsonInstant.decodeFromString<DistillStyleUpdateResult>(record.payloadJson)
        assertTrue(decodedFromRecord is DistillStyleUpdateResult.Applied)
        assertEquals("压缩回执文风", (decodedFromRecord as DistillStyleUpdateResult.Applied).style.name)

        // Backward compatibility: pre-existing legacy plaintext v1 receipt must still replay identically.
        val legacyOpId = "op-legacy-v1"
        val legacyOpKey = "$DISTILL_OP_STYLE_UPDATE:$legacyOpId"
        val legacyJson = JsonInstant.encodeToString(DistillStyleUpdateResult.serializer(), applied)
        val legacyBlobId = DistillChunkCodec.writeBlob(dao, legacyJson)
        state.operations[legacyOpKey] = DistillOperationEntity(
            operationId = legacyOpKey,
            domain = DISTILL_OP_STYLE_UPDATE,
            targetId = styleId,
            restoreGeneration = "gen-1",
            status = DistillOperationStatus.APPLIED.name,
            payloadBlobId = legacyBlobId,
            createdAt = 2_000L,
            updatedAt = 2_000L,
        )
        val legacyReplay = repo.updateStyle(req.copy(operationId = legacyOpId))
        assertTrue(legacyReplay is DistillStyleUpdateResult.Applied)
        assertTrue((legacyReplay as DistillStyleUpdateResult.Applied).replayed)
        assertEquals("压缩回执文风", legacyReplay.style.name)
    }

    @Test
    fun purgeExpiredSoftDeletedStylesCleansJobPreviewsAndStyleUpdateReceipts() = runBlocking {
        val state = InMemoryDistillState()
        val dao = state.asDao()
        val db = FakeDistillDatabase(dao)
        val repo = DistillRepository(database = db, dao = dao, restoreGeneration = { "gen-1" }, clock = { 100_000L })

        val expiredStyleId = "style-expired"
        val liveStyleId = "style-live"
        state.styles[expiredStyleId] = DistillStyleEntity(
            id = expiredStyleId,
            revision = 2L,
            name = "待彻底删除文风",
            deletedAt = 10_000L,
            createdAt = 1_000L,
            updatedAt = 10_000L,
        )
        state.styles[liveStyleId] = DistillStyleEntity(
            id = liveStyleId,
            revision = 1L,
            name = "存活文风",
            deletedAt = null,
            createdAt = 1_000L,
            updatedAt = 1_000L,
        )

        // Attach a job + distill_job_preview blob and a style_update receipt blob to the expired style.
        val previewBlobId = DistillChunkCodec.writeBlob(dao, "敏感预览文本")
        val receiptBlobId = DistillChunkCodec.writeBlob(dao, DistillReceiptPayloadCodec.encode("""{"secret":"expired-style-body"}"""))
        val liveReceiptBlobId = DistillChunkCodec.writeBlob(dao, DistillReceiptPayloadCodec.encode("""{"keep":"live-style-body"}"""))

        val job = sampleActiveJob(id = "job-expired", styleId = expiredStyleId, attempt = 1, seq = 4L)
        state.jobs[job.id] = job
        state.jobPreviews[job.id] = DistillJobPreviewEntity(
            jobId = job.id,
            attempt = job.attempt,
            restoreGeneration = job.restoreGeneration,
            processToken = job.processToken,
            seq = 5L,
            previewBlobId = previewBlobId,
            usageJson = "{}",
            updatedAt = 9_000L,
        )
        state.operations["$DISTILL_OP_STYLE_UPDATE:expired-op"] = DistillOperationEntity(
            operationId = "$DISTILL_OP_STYLE_UPDATE:expired-op",
            domain = DISTILL_OP_STYLE_UPDATE,
            targetId = expiredStyleId,
            restoreGeneration = "gen-1",
            status = DistillOperationStatus.APPLIED.name,
            payloadBlobId = receiptBlobId,
            createdAt = 5_000L,
            updatedAt = 5_000L,
        )
        state.operations["$DISTILL_OP_STYLE_UPDATE:live-op"] = DistillOperationEntity(
            operationId = "$DISTILL_OP_STYLE_UPDATE:live-op",
            domain = DISTILL_OP_STYLE_UPDATE,
            targetId = liveStyleId,
            restoreGeneration = "gen-1",
            status = DistillOperationStatus.APPLIED.name,
            payloadBlobId = liveReceiptBlobId,
            createdAt = 5_000L,
            updatedAt = 5_000L,
        )

        val purged = repo.purgeExpiredSoftDeletedStyles(olderThanMs = 20_000L)
        assertEquals(1, purged)
        assertNull("Expired style must be hard deleted", state.styles[expiredStyleId])
        assertNull("Expired style's job must cascade delete", state.jobs[job.id])
        assertNull("Expired style's job preview must cascade delete", state.jobPreviews[job.id])
        assertNull("Expired style's style_update receipt must be removed", state.operations["$DISTILL_OP_STYLE_UPDATE:expired-op"])
        assertTrue("Expired style's preview blob must be GC'd", state.chunks[previewBlobId].isNullOrEmpty())
        assertTrue("Expired style's receipt blob must be GC'd", state.chunks[receiptBlobId].isNullOrEmpty())

        // Live style and its receipt blob must remain completely untouched.
        assertNotNull(state.styles[liveStyleId])
        assertNotNull(state.operations["$DISTILL_OP_STYLE_UPDATE:live-op"])
        assertFalse(state.chunks[liveReceiptBlobId].isNullOrEmpty())
    }

    // ---- Test fixtures ----

    private fun sampleActiveJob(
        id: String,
        styleId: String,
        attempt: Int,
        seq: Long,
        legacyPreviewBlobId: String? = null,
    ): DistillJobEntity = DistillJobEntity(
        id = id,
        styleId = styleId,
        operationId = "op-$id",
        attempt = attempt,
        seq = seq,
        processToken = "proc-1",
        restoreGeneration = "gen-1",
        status = DistillJobStatus.RUNNING.name,
        streamingPreviewBlobId = legacyPreviewBlobId,
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private class InMemoryDistillState {
        val styles = ConcurrentHashMap<String, DistillStyleEntity>()
        val blocks = ConcurrentHashMap<String, DistillBlockEntity>()
        val sources = ConcurrentHashMap<String, DistillSourceEntity>()
        val jobs = ConcurrentHashMap<String, DistillJobEntity>()
        val jobPreviews = ConcurrentHashMap<String, DistillJobPreviewEntity>()
        val operations = ConcurrentHashMap<String, DistillOperationEntity>()
        val chunks = ConcurrentHashMap<String, ConcurrentHashMap<Int, DistillTextChunkEntity>>()
        val jobUpdateCount = AtomicInteger(0)
        val previewUpsertCount = AtomicInteger(0)
        val chunkInsertCount = AtomicInteger(0)
        val lastInsertedChunkBatchSize = AtomicInteger(0)

        @Suppress("UNCHECKED_CAST")
        fun asDao(): DistillDao = Proxy.newProxyInstance(
            DistillDao::class.java.classLoader,
            arrayOf(DistillDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "insertChunks" -> {
                    val list = args[0] as List<DistillTextChunkEntity>
                    chunkInsertCount.incrementAndGet()
                    lastInsertedChunkBatchSize.set(list.size)
                    for (c in list) {
                        chunks.computeIfAbsent(c.blobId) { ConcurrentHashMap() }[c.chunkIndex] = c
                    }
                    Unit
                }
                "readChunkPage" -> {
                    val blobId = args[0] as String
                    val from = args[1] as Int
                    val to = args[2] as Int
                    chunks[blobId]?.values
                        ?.filter { it.chunkIndex in from until to }
                        ?.sortedBy { it.chunkIndex }
                        .orEmpty()
                }
                "readChunksInRange" -> {
                    val blobId = args[0] as String
                    val start = args[1] as Int
                    val end = args[2] as Int
                    chunks[blobId]?.values
                        ?.filter { (it.startOffset + it.charLength) > start && it.startOffset < end }
                        ?.sortedBy { it.chunkIndex }
                        .orEmpty()
                }
                "deleteBlob" -> {
                    chunks.remove(args[0] as String)
                    Unit
                }
                "isBlobReferenced" -> {
                    val id = args[0] as String
                    styles.values.any { it.templateSnapshotBlobId == id || it.supplementBlobId == id } ||
                        blocks.values.any { it.contentBlobId == id } ||
                        sources.values.any { it.contentBlobId == id } ||
                        jobs.values.any {
                            it.sourceBlobId == id ||
                                it.templateSnapshotBlobId == id ||
                                it.streamingPreviewBlobId == id ||
                                it.outputBlobId == id
                        } ||
                        jobPreviews.values.any { it.previewBlobId == id } ||
                        operations.values.any { it.payloadBlobId == id }
                }
                "getStyle" -> styles[args[0] as String]
                "updateStyle" -> {
                    val row = args[0] as DistillStyleEntity
                    styles[row.id] = row
                    1
                }
                "listExpiredSoftDeletedStyles" -> {
                    val cutoff = args[0] as Long
                    styles.values.filter { it.deletedAt != null && it.deletedAt!! <= cutoff }
                }
                "hardDeleteStyle" -> {
                    val styleId = args[0] as String
                    styles.remove(styleId)
                    blocks.values.removeIf { it.styleId == styleId }
                    sources.values.removeIf { it.styleId == styleId }
                    val jobIds = jobs.values.filter { it.styleId == styleId }.map { it.id }.toSet()
                    jobIds.forEach { jid ->
                        jobs.remove(jid)
                        jobPreviews.remove(jid)
                    }
                    Unit
                }
                "listBlocks" -> blocks.values.filter { it.styleId == args[0] as String }.sortedBy { it.orderIndex }
                "getLatestSourceForStyle" -> sources.values.filter { it.styleId == args[0] as String }.maxByOrNull { it.updatedAt }
                "listSourcesForStyle" -> sources.values.filter { it.styleId == args[0] as String }
                "listMaterialPreRefineBlobsForStyle" -> emptyList<String>()
                "listVersions" -> emptyList<DistillVersionEntity>()
                "countVersions" -> 0
                "countPendingCandidates" -> 0
                "listJobsForStyle" -> jobs.values.filter { it.styleId == args[0] as String }.sortedByDescending { it.updatedAt }
                "listAttentionJobsForStyle" -> emptyList<DistillJobEntity>()
                "listJobPreviewBlobIdsForStyle" -> {
                    val styleId = args[0] as String
                    val jobIds = jobs.values.filter { it.styleId == styleId }.map { it.id }.toSet()
                    jobPreviews.values.filter { it.jobId in jobIds && it.previewBlobId.isNotBlank() }.map { it.previewBlobId }
                }
                "listJobSourceSectionBlobsForStyle" -> emptyList<String>()
                "listWork" -> emptyList<DistillWorkEntity>()
                "listCandidates" -> emptyList<DistillCandidateEntity>()
                "listDraftRecoveriesForStyle" -> emptyList<DistillDraftRecoveryEntity>()
                "deleteDraftRecoveriesForStyle" -> Unit
                "blobsForStyle" -> emptyList<String>()
                "listBatches" -> emptyList<DistillBatchEntity>()
                "getJob" -> jobs[args[0] as String]
                "updateJob" -> {
                    val row = args[0] as DistillJobEntity
                    jobUpdateCount.incrementAndGet()
                    jobs[row.id] = row
                    1
                }
                "getJobPreview" -> jobPreviews[args[0] as String]
                "upsertJobPreview" -> {
                    val row = args[0] as DistillJobPreviewEntity
                    previewUpsertCount.incrementAndGet()
                    jobPreviews[row.jobId] = row
                    Unit
                }
                "deleteJobPreview" -> {
                    if (jobPreviews.remove(args[0] as String) != null) 1 else 0
                }
                "getOperation" -> operations[args[0] as String]
                "upsertOperation" -> {
                    val row = args[0] as DistillOperationEntity
                    operations[row.operationId] = row
                    Unit
                }
                "listOperations" -> {
                    val domain = args[0] as String
                    val targetId = args[1] as String?
                    val limit = args[2] as Int
                    operations.values
                        .filter { it.domain == domain && (targetId == null || it.targetId == targetId) }
                        .sortedByDescending { it.createdAt }
                        .take(limit)
                }
                "deleteOperation" -> {
                    if (operations.remove(args[0] as String) != null) 1 else 0
                }
                else -> error("Unexpected DistillDao.${method.name}")
            }
        } as DistillDao
    }

    private class FakeDistillDatabase(
        private val distillDao: DistillDao,
    ) : AppDatabase() {
        private val executor = Executor { it.run() }
        private var txDepth = 0

        override val transactionExecutor: Executor get() = executor
        @Suppress("OVERRIDE_DEPRECATION")
        override fun beginTransaction() { txDepth++ }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun setTransactionSuccessful() = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun endTransaction() { txDepth-- }
        override fun inTransaction(): Boolean = txDepth > 0
        override val isOpen: Boolean get() = true
        override fun clearAllTables() = Unit
        override fun createInvalidationTracker(): InvalidationTracker =
            InvalidationTracker(this, emptyMap(), emptyMap(), "distill_style")
        override val openHelper: SupportSQLiteOpenHelper = NoopSqliteHelper()
        override fun distillDao(): DistillDao = distillDao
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
        override fun workDao() = error("unused")
    }

    private class NoopSqliteHelper : SupportSQLiteOpenHelper {
        private val db: SupportSQLiteDatabase = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "compileStatement" -> Proxy.newProxyInstance(
                    SupportSQLiteStatement::class.java.classLoader,
                    arrayOf(SupportSQLiteStatement::class.java),
                ) { _, sMethod, _ ->
                    when (sMethod.name) {
                        "executeInsert" -> 1L
                        "executeUpdateDelete" -> 1
                        else -> Unit
                    }
                }
                "execSQL" -> Unit
                "inTransaction" -> false
                else -> null
            }
        } as SupportSQLiteDatabase

        override val databaseName: String = "distill-test"
        override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
        override val writableDatabase: SupportSQLiteDatabase = db
        override val readableDatabase: SupportSQLiteDatabase = db
        override fun close() = Unit
    }
}
