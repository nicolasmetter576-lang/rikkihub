package me.rerere.rikkihub.data.distill

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.ui.pages.distill.ForgeRecordCopy
import me.rerere.rikkihub.ui.pages.distill.ForgeWorkCopyStore
import me.rerere.rikkihub.ui.pages.distill.HydrationState
import me.rerere.rikkihub.ui.pages.distill.WorkCopy
import me.rerere.rikkihub.ui.pages.distill.computeRequiredForgeStepIds
import me.rerere.rikkihub.ui.pages.distill.evaluateForgeHydrationGate
import me.rerere.rikkihub.ui.pages.distill.recordKey
import me.rerere.rikkihub.ui.pages.distill.resolveActiveAnalysis
import me.rerere.rikkihub.ui.pages.distill.resolveActiveResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ForgeWorkCopyAndSelectionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ---- D5: ForgeWorkCopyStore coalescing, flushThrough, index error surfacing, migrateKey ----

    @Test
    fun workCopyStoreCoalescesRapidEditsForcesMaxWaitAndFlushThroughBypassesDelay() = runBlocking {
        val dir = File(tempFolder.root, "work-copy-coalesce")
        val envelopeWrites = AtomicInteger(0)
        val indexWrites = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = ForgeWorkCopyStore(
                rootDir = dir,
                ioScope = scope,
                debounceMs = 150L,
                maxWaitMs = 500L,
                atomicWriter = { file, bytes ->
                    if (file.name == "unsaved-index.json") indexWrites.incrementAndGet()
                    else envelopeWrites.incrementAndGet()
                    file.parentFile?.mkdirs()
                    file.writeBytes(bytes)
                },
                atomicReader = { it.readBytes() },
                atomicDeleter = { it.delete() },
            )

            // Seed a session-keyed record so rapid edits coalesce under the 150ms trailing debounce.
            val base = ForgeRecordCopy(
                restoreGeneration = "gen-1",
                method = "heart",
                draftUuid = "d-1",
                sessionId = "s-1",
                pendingDraft = ForgeDraft(intent = "v1"),
                editSeq = 1L,
            )
            assertTrue(store.flushRecord(base).isSuccess)
            val writesAfterSeed = envelopeWrites.get()
            assertEquals(1, writesAfterSeed)

            // Burst 10 rapid edits within 40ms -> must coalesce to far fewer than 10 writes!
            for (i in 2L..11L) {
                store.enqueueSave(base.copy(pendingDraft = ForgeDraft(intent = "v$i"), editSeq = i))
                delay(4L)
            }
            // Wait past trailing 150ms debounce for coalesced commit.
            delay(260L)
            val writesAfterBurst = envelopeWrites.get() - writesAfterSeed
            assertTrue("Rapid burst should coalesce (writes=$writesAfterBurst)", writesAfterBurst in 1..2)
            val loadedAfterBurst = store.loadBySession("gen-1", "heart", "s-1")
            assertEquals("v11", loadedAfterBurst?.pendingDraft?.intent)
            assertEquals(11L, loadedAfterBurst?.editSeq)

            // Explicit flushThrough bypasses debounce immediately and persists seq 12.
            val seq12 = base.copy(pendingDraft = ForgeDraft(intent = "v12-flushed"), editSeq = 12L)
            store.enqueueSave(seq12)
            val flushRes = store.flushThrough(seq12.recordKey(), 12L, fallbackCopy = seq12)
            assertTrue(flushRes.isSuccess)
            val diskCopy = store.loadBySession("gen-1", "heart", "s-1")
            assertEquals("v12-flushed", diskCopy?.pendingDraft?.intent)
            assertEquals(12L, diskCopy?.editSeq)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun workCopyStoreIndexWriteFailureDoesNotSwallowErrorAndRecoversOnRetry() = runBlocking {
        val dir = File(tempFolder.root, "work-copy-index-err")
        val failIndex = AtomicBoolean(true)
        val reportedError = AtomicReference<Throwable?>(null)
        val errorLatch = CompletableDeferred<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = ForgeWorkCopyStore(
                rootDir = dir,
                ioScope = scope,
                debounceMs = 10L,
                maxWaitMs = 50L,
                atomicWriter = { file, bytes ->
                    if (file.name == "unsaved-index.json" && failIndex.get()) {
                        throw IOException("disk full on index")
                    }
                    file.parentFile?.mkdirs()
                    file.writeBytes(bytes)
                },
                atomicReader = { it.readBytes() },
                atomicDeleter = { it.delete() },
            )

            val unsaved = ForgeRecordCopy(
                restoreGeneration = "gen-1",
                method = "condense",
                draftUuid = "draft-fail-idx",
                sessionId = null,
                pendingDraft = ForgeDraft(intent = "不能丢失的草稿"),
                editSeq = 1L,
            )

            // Enqueue must NOT silently swallow the index write failure — must surface via onError!
            store.enqueueSave(unsaved, immediate = true) { err ->
                reportedError.set(err)
                errorLatch.complete(err)
            }
            val surfaced = withTimeout(2_000L) { errorLatch.await() }
            assertTrue(surfaced is IOException)
            assertNotNull(reportedError.get())

            // Direct flushRecord also returns Failure while index write is broken.
            assertTrue(store.flushRecord(unsaved).isFailure)

            // Once disk recovers, retry succeeds and index + copy are readable.
            failIndex.set(false)
            assertTrue(store.flushRecord(unsaved).isSuccess)
            val restored = store.loadLatestUnsaved("gen-1", "condense")
            assertEquals("draft-fail-idx", restored?.draftUuid)
            assertEquals("不能丢失的草稿", restored?.pendingDraft?.intent)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun workCopyStoreMigrateKeyRetiresOldKeyAndLoadLatestUnsavedRecoversFromMissingIndex() = runBlocking {
        val dir = File(tempFolder.root, "work-copy-migrate")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = ForgeWorkCopyStore(
                rootDir = dir,
                ioScope = scope,
                debounceMs = 0L,
                maxWaitMs = 0L,
                atomicWriter = { file, bytes ->
                    file.parentFile?.mkdirs()
                    file.writeBytes(bytes)
                },
                atomicReader = { it.readBytes() },
                atomicDeleter = { it.delete() },
            )

            val oldDraft = ForgeRecordCopy(
                restoreGeneration = "gen-1",
                method = "branch",
                draftUuid = "draft-old",
                sessionId = null,
                pendingDraft = ForgeDraft(direction = "冷峻"),
                editSeq = 3L,
            )
            assertTrue(store.flushRecord(oldDraft).isSuccess)

            // Delete unsaved-index.json to verify scan-and-repair fallback on startup.
            val indexFile = File(dir, "unsaved-index.json")
            assertTrue(indexFile.delete())
            val recovered = store.loadLatestUnsaved("gen-1", "branch")
            assertNotNull("Missing index must recover from valid envelope scan", recovered)
            assertEquals("draft-old", recovered?.draftUuid)
            assertTrue("Recovered scan should repair index file", indexFile.exists())

            // Migrate draftUuid -> sessionId: new key written first, old key retired & deleted.
            val migrated = oldDraft.copy(sessionId = "sess-99", editSeq = 4L)
            assertTrue(store.migrateKey(oldDraft, migrated).isSuccess)

            // Late write targeting the retired old key must NOT resurrect the deleted unsaved draft.
            store.enqueueSave(oldDraft.copy(editSeq = 99L), immediate = true)
            delay(80L)
            assertNull("Retired key must never resurrect as unsaved draft", store.loadLatestUnsaved("gen-1", "branch"))
            val liveSession = store.loadBySession("gen-1", "branch", "sess-99")
            assertEquals("sess-99", liveSession?.sessionId)
            assertEquals("冷峻", liveSession?.pendingDraft?.direction)
        } finally {
            scope.cancel()
        }
    }

    // ---- D8: ForgePermitPool single-layer concurrency (R-Beta S-4) & StepMeta LRU (C-2) ----

    @Test
    fun forgePermitPoolSingleLayerEnforcesLimitsWithoutNestedSemaphoreDeadlock() = runBlocking {
        val pool = ForgePermitPool(maxApiConcurrency = 4, maxCliConcurrency = 2)
        val activeTotal = AtomicInteger(0)
        val activeCli = AtomicInteger(0)
        val peakTotal = AtomicInteger(0)
        val peakCli = AtomicInteger(0)
        val completed = AtomicInteger(0)

        // Launch 8 mixed API + CLI jobs (exceeding both 4 total and 2 CLI limits).
        // Each acquires withGlobalPermit ONCE and runs executePrepared-style work inside without re-entering.
        withTimeout(5_000L) {
            val jobs = (0 until 8).map { idx ->
                val isCli = idx % 2 == 0 // 4 CLI + 4 API
                async(Dispatchers.Default) {
                    pool.withGlobalPermit(isCli) {
                        val curTotal = activeTotal.incrementAndGet()
                        peakTotal.accumulateAndGet(curTotal, ::maxOf)
                        if (isCli) {
                            val curCli = activeCli.incrementAndGet()
                            peakCli.accumulateAndGet(curCli, ::maxOf)
                        }
                        try {
                            delay(25L)
                            completed.incrementAndGet()
                        } finally {
                            if (isCli) activeCli.decrementAndGet()
                            activeTotal.decrementAndGet()
                        }
                    }
                }
            }
            jobs.awaitAll()
        }

        assertEquals("All 8 steps must complete without deadlock", 8, completed.get())
        assertTrue("Total concurrency must never exceed 4 (peak=${peakTotal.get()})", peakTotal.get() <= 4)
        assertTrue("CLI concurrency must never exceed 2 (peak=${peakCli.get()})", peakCli.get() <= 2)
    }

    @Test
    fun forgeStepMetaLruCacheEvictsLeastRecentlyUsedWithoutFullWipe() {
        val cache = ForgeStepMetaLruCache<String>(maxSize = 3)
        cache.put("s1|in1|out1", "m1")
        cache.put("s2|in2|out2", "m2")
        cache.put("s3|in3|out3", "m3")

        // Access s1 so s2 becomes the least-recently-used entry.
        assertEquals("m1", cache.get("s1|in1|out1"))

        // Adding s4 must evict ONLY s2, preserving s1, s3, s4 (no full-map wipe!).
        cache.put("s4|in4|out4", "m4")
        assertEquals(3, cache.size())
        assertNull("LRU entry s2 must be evicted", cache.get("s2|in2|out2"))
        assertEquals("m1", cache.get("s1|in1|out1"))
        assertEquals("m3", cache.get("s3|in3|out3"))
        assertEquals("m4", cache.get("s4|in4|out4"))

        cache.clear()
        assertEquals(0, cache.size())
    }

    // ---- D8: DistillSelectionService 32-shard hash & indexed interval subtraction equivalence ----

    @Test
    fun selectionShardIndexIsDeterministicAndIsolatesIndependentStylesAcross32Shards() {
        assertEquals(32, SELECTION_SHARD_COUNT)
        val seenShards = HashSet<Int>()
        for (i in 0 until 200) {
            val id = "style-uuid-$i"
            val idx1 = selectionShardIndex(id)
            val idx2 = selectionShardIndex(id)
            assertEquals("Shard index must be deterministic", idx1, idx2)
            assertTrue("Shard index out of bounds: $idx1", idx1 in 0 until SELECTION_SHARD_COUNT)
            seenShards.add(idx1)
        }
        assertTrue("Expected broad shard spread across 32 shards, got ${seenShards.size}", seenShards.size >= 24)
        // Edge case: string whose hashCode is Int.MIN_VALUE ("polygenelubricants") must stay in 0..31!
        val minHashIdx = selectionShardIndex("polygenelubricants")
        assertTrue("Int.MIN_VALUE hashCode must map safely into 0..31, got $minHashIdx", minHashIdx in 0 until SELECTION_SHARD_COUNT)
    }

    @Test
    fun selectionRangeIndexAndIngestSearchHitsMatchBruteForceOracleAcrossAllRules() {
        val sections = listOf(
            DistillMaterialSection("第一章", "", 1, 0, 500, 100, false, true),
            DistillMaterialSection("第二章", "", 1, 500, 1_000, 100, false, true),
        )
        val source = DistillSelectionFrozenSource(
            materialId = "mat-1",
            revision = 1L,
            title = "测试书",
            textFile = "11111111-1111-1111-1111-111111111111.text",
            charLength = 1_000,
            sections = sections,
            blockIds = listOf("blk-a"),
            allowed = listOf(DistillTextRange(0, 450), DistillTextRange(550, 950)),
        )
        val exclusions = listOf(
            DistillSelectionExclusion("mat-1", DistillTextRange(200, 220), DistillSelectionExclusionOrigin.INITIAL),
            DistillSelectionExclusion("mat-1", DistillTextRange(700, 740), DistillSelectionExclusionOrigin.MANUAL),
        )
        val segments = (0 until 20).map { i ->
            DistillSelectionSegmentRef(segId = i + 1, start = i * 50, end = (i + 1) * 50, sectionIndex = if (i < 10) 0 else 1)
        }
        val hits = listOf(
            SelectorHitSpec(1, 2, "开篇", "理由1"),            // [0, 100) — partly covered by pre-approved [0, 60)
            SelectorHitSpec(1, 1, "完全覆盖", "附加理由"),      // [0, 50) — fully covered by APPROVED -> enriches reason only
            SelectorHitSpec(4, 6, "跨排除区", "理由跨"),        // [150, 300) — splits around exclusion [200, 220)
            SelectorHitSpec(9, 13, "跨未选区", "理由未选"),     // [400, 650) — splits around unselected gap [450, 550)
            SelectorHitSpec(14, 16, "跨后排除", "理由后"),      // [650, 800) — splits around [700, 740)
            SelectorHitSpec(17, 17, "相接合并1", "理由接1"),    // [800, 850)
            SelectorHitSpec(18, 18, "相接合并2", "理由接2"),    // [850, 900) — touches [800, 850) -> merges into one!
        )

        val preExisting = listOf(
            DistillSelectionCandidate(
                id = "c1",
                materialId = "mat-1",
                materialTitle = "测试书",
                blockId = "blk-a",
                sectionIndex = 0,
                sectionTitle = "第一章",
                range = DistillTextRange(0, 60),
                charLength = 60,
                description = "既有已批准",
                reasons = listOf("初选"),
                origin = DistillSelectionCandidateOrigin.SEARCH,
                status = DistillSelectionCandidateStatus.APPROVED,
                roundIndex = 1,
            ),
            // A PENDING_REVIEW candidate overlapping [60, 100) must NEVER suppress new sampling!
            DistillSelectionCandidate(
                id = "c2",
                materialId = "mat-1",
                materialTitle = "测试书",
                blockId = "blk-a",
                sectionIndex = 0,
                sectionTitle = "第一章",
                range = DistillTextRange(60, 100),
                charLength = 40,
                description = "待审候选",
                reasons = listOf("待审"),
                origin = DistillSelectionCandidateOrigin.SEARCH,
                status = DistillSelectionCandidateStatus.PENDING_REVIEW,
                roundIndex = 1,
            ),
            // Unrelated material candidate must never interfere.
            DistillSelectionCandidate(
                id = "c3",
                materialId = "mat-other",
                materialTitle = "他书",
                blockId = "blk-a",
                sectionIndex = 0,
                sectionTitle = "一",
                range = DistillTextRange(0, 1_000),
                charLength = 1_000,
                description = "别书",
                reasons = listOf("别书"),
                origin = DistillSelectionCandidateOrigin.SEARCH,
                status = DistillSelectionCandidateStatus.APPROVED,
                roundIndex = 1,
            ),
        )

        val modes = listOf(
            Triple(DistillSelectionReviewMode.AUTO, false, false),
            Triple(DistillSelectionReviewMode.FIRST_ONLY, false, false),
            Triple(DistillSelectionReviewMode.FIRST_ONLY, true, false),
            Triple(DistillSelectionReviewMode.FIRST_ONLY, false, true),
            Triple(DistillSelectionReviewMode.EVERY_TIME, false, false),
        )

        for ((reviewMode, initialDone, requestedByDistill) in modes) {
            val cp = DistillSelectionCheckpoint(
                workId = "w-1",
                styleId = "s-1",
                targetStyleRevision = 1L,
                restoreGeneration = "gen-1",
                reviewMode = reviewMode,
                materialMode = DistillSelectionService.MODE_ASSIGNED,
                initialReviewCompleted = initialDone,
                nextCandidateNumber = 4,
                sources = listOf(source),
                frozenJobParams = DistillSelectionFrozenJobParams(
                    expectedBlocks = listOf(DistillExpectedBlock(blockId = "blk-a", title = "文风", shortIndex = 1)),
                ),
                searchRounds = listOf(
                    DistillSelectionSearchRound(
                        roundIndex = 2,
                        origin = DistillSelectionCandidateOrigin.SEARCH,
                        blockId = "blk-a",
                        query = "测试",
                        requestedByDistill = requestedByDistill,
                    ),
                ),
                candidates = preExisting,
                exclusions = exclusions,
            )

            // 1. Unauthorized blockId must be rejected cleanly with 0 hits.
            val (unauthCp, unauthCount) = ingestSelectionSearchHits(
                checkpoint = cp,
                source = source,
                blockId = "blk-unauthorized",
                roundIndex = 2,
                origin = DistillSelectionCandidateOrigin.SEARCH,
                hits = hits,
                segments = segments,
            )
            assertEquals(0, unauthCount)
            assertEquals(cp, unauthCp)

            // 2. Authorized blockId must match brute-force reference oracle 100% identically!
            val indexedResult = ingestSelectionSearchHits(
                checkpoint = cp,
                source = source,
                blockId = "blk-a",
                roundIndex = 2,
                origin = DistillSelectionCandidateOrigin.SEARCH,
                hits = hits,
                segments = segments,
            )
            val oracleResult = bruteForceIngestOracle(
                checkpoint = cp,
                source = source,
                blockId = "blk-a",
                roundIndex = 2,
                origin = DistillSelectionCandidateOrigin.SEARCH,
                hits = hits,
                segments = segments,
            )
            assertEquals("Indexed ingestSearchHits diverged from oracle for $reviewMode/$initialDone/$requestedByDistill", oracleResult, indexedResult)
        }

        // Verify SelectionRangeIndex binary-search subtraction directly.
        val rangeIndex = SelectionRangeIndex(listOf(DistillTextRange(10, 20), DistillTextRange(30, 40)))
        assertEquals(
            listOf(DistillTextRange(5, 10), DistillTextRange(20, 30)),
            rangeIndex.subtract(DistillTextRange(5, 35)),
        )
        rangeIndex.add(DistillTextRange(20, 30))
        assertEquals(listOf(DistillTextRange(10, 40)), rangeIndex.snapshot())
        assertTrue(rangeIndex.subtract(DistillTextRange(12, 38)).isEmpty())
    }

    // ---- S-2: ForgeWorkbench HydrationState hard gate (no stale fallback, disable write/outbound) ----

    @Test
    fun forgeWorkbenchHydrationGateBlocksUnloadedLoadingFailedWithoutStaleFallback() {
        val styleOk = ForgeStyle(
            name = "成稿",
            blocks = listOf(DistillBlock(id = "b1", title = "定位", content = "冷峻克制")),
        )
        val okResultAssessment = ForgeAssessment(readableBlockIds = listOf("b1"), canSave = true, canUseStyle = true)
        val okAnalysisAssessment = ForgeAssessment(usableItemIds = listOf("i1"), canUseAnalysis = true)

        // Two compose steps: older R1 is LOADED, newer R2 is still UNLOADED/LOADING/FAILED (output == null).
        val oldResult = ForgeStep(
            id = "r1",
            runId = "run-1",
            unitKey = "compose",
            attempt = 1,
            kind = "compose",
            status = "done",
            baseRevision = 1L,
            seq = 10L,
            output = ForgeOutput(text = "旧稿", style = styleOk),
            assessment = okResultAssessment,
        )
        val newerUnloadedResult = ForgeStep(
            id = "r2",
            runId = "run-2",
            unitKey = "compose",
            attempt = 1,
            kind = "compose",
            status = "done",
            baseRevision = 1L,
            seq = 20L,
            output = null,
        )
        val steps = listOf(oldResult, newerUnloadedResult)
        val draft = ForgeDraft()

        // For UNLOADED, LOADING, and FAILED, resolveActiveResult MUST return null (never silently fall back to r1!).
        for (incompleteState in listOf(HydrationState.UNLOADED, HydrationState.LOADING, HydrationState.FAILED)) {
            val states = mapOf("r1" to HydrationState.LOADED, "r2" to incompleteState)
            assertNull(
                "Must NEVER fall back to older r1 when newer r2 is $incompleteState",
                steps.resolveActiveResult(draft, states),
            )
            val gate = evaluateForgeHydrationGate("heart", draft, steps, states)
            assertTrue("Hard gate must block actions when required r2 is $incompleteState", gate.isBlocked)
            assertEquals(incompleteState == HydrationState.FAILED, gate.hasFailure)
        }

        // Blend cross-run closure: analyze_blend references extract_prose from an earlier run.
        val proseStep = ForgeStep(
            id = "p1",
            runId = "run-old",
            unitKey = "extract_prose:0:b0",
            attempt = 1,
            kind = "extract_prose",
            status = "done",
            baseRevision = 1L,
            seq = 5L,
            output = null,
        )
        val oldAnalysis = ForgeStep(
            id = "a1",
            runId = "run-a1",
            unitKey = "analyze_blend",
            attempt = 1,
            kind = "analyze_blend",
            status = "done",
            baseRevision = 1L,
            seq = 12L,
            output = ForgeOutput(text = "旧分析"),
            assessment = okAnalysisAssessment,
        )
        val newerAnalysis = ForgeStep(
            id = "a2",
            runId = "run-a2",
            unitKey = "analyze_blend",
            attempt = 1,
            kind = "analyze_blend",
            status = "done",
            baseRevision = 1L,
            seq = 25L,
            proseStepIds = listOf("p1"),
            output = null,
        )
        val blendSteps = listOf(proseStep, oldAnalysis, newerAnalysis)
        val requiredBlend = computeRequiredForgeStepIds("blend", draft, blendSteps)
        assertTrue("Blend required closure must include newer analysis a2", "a2" in requiredBlend)
        assertTrue("Blend required closure must transitively include cross-run prose step p1", "p1" in requiredBlend)

        // Newer analysis LOADING -> resolveActiveAnalysis must NOT fall back to a1!
        val loadingStates = mapOf(
            "p1" to HydrationState.LOADED,
            "a1" to HydrationState.LOADED,
            "a2" to HydrationState.LOADING,
        )
        assertNull(
            "Must NEVER fall back to old analysis a1 while a2 is LOADING",
            blendSteps.resolveActiveAnalysis(draft, setOf("analyze_blend"), loadingStates),
        )
        assertTrue(evaluateForgeHydrationGate("blend", draft, blendSteps, loadingStates).isBlocked)

        // Even once a2 is LOADED, if its referenced cross-run prose step p1 FAILED -> gate stays BLOCKED!
        val loadedA2 = newerAnalysis.copy(output = ForgeOutput(text = "新分析"), assessment = okAnalysisAssessment)
        val blendStepsLoadedA2 = listOf(proseStep, oldAnalysis, loadedA2)
        val failedProseStates = mapOf(
            "p1" to HydrationState.FAILED,
            "a1" to HydrationState.LOADED,
            "a2" to HydrationState.LOADED,
        )
        val failedGate = evaluateForgeHydrationGate("blend", draft, blendStepsLoadedA2, failedProseStates)
        assertTrue("Missing cross-run prose dependency must keep gate blocked", failedGate.isBlocked)
        assertTrue(failedGate.hasFailure)

        // Once both p1 and a2 are LOADED -> gate unblocks and active analysis resolves to a2!
        val allLoadedStates = mapOf(
            "p1" to HydrationState.LOADED,
            "a1" to HydrationState.LOADED,
            "a2" to HydrationState.LOADED,
        )
        val readyGate = evaluateForgeHydrationGate("blend", draft, blendStepsLoadedA2, allLoadedStates)
        assertFalse("Gate must unblock when full dependency closure is LOADED", readyGate.isBlocked)
        assertEquals("a2", blendStepsLoadedA2.resolveActiveAnalysis(draft, setOf("analyze_blend"), allLoadedStates)?.id)
    }

    // ---- Brute-force reference oracle matching original DistillSelectionService.ingestSearchHits ----

    private fun bruteForceIngestOracle(
        checkpoint: DistillSelectionCheckpoint,
        source: DistillSelectionFrozenSource,
        blockId: String?,
        roundIndex: Int,
        origin: DistillSelectionCandidateOrigin,
        hits: List<SelectorHitSpec>,
        segments: List<DistillSelectionSegmentRef>,
    ): Pair<DistillSelectionCheckpoint, Int> {
        if (!isSelectionPurposeAuthorized(checkpoint, source, blockId)) return checkpoint to 0
        val segById = segments.associateBy { it.segId }
        val candidates = checkpoint.candidates.toMutableList()
        var nextNum = checkpoint.nextCandidateNumber
        var newHitCount = 0

        val round = checkpoint.searchRounds.firstOrNull { it.roundIndex == roundIndex }
        val needsReview = when (checkpoint.reviewMode) {
            DistillSelectionReviewMode.AUTO -> false
            DistillSelectionReviewMode.FIRST_ONLY ->
                !checkpoint.initialReviewCompleted && round?.requestedByDistill != true
            DistillSelectionReviewMode.EVERY_TIME -> true
        }
        val targetStatus = if (needsReview) DistillSelectionCandidateStatus.PENDING_REVIEW else DistillSelectionCandidateStatus.APPROVED

        fun mergeMeta(existing: DistillSelectionCandidate, desc: String, reason: String): DistillSelectionCandidate {
            val nextReasons = buildList {
                addAll(existing.reasons)
                if (reason.isNotBlank() && reason !in existing.reasons) add(reason)
            }
            val nextDesc = when {
                existing.description.isBlank() -> desc
                desc.isBlank() || desc in existing.description -> existing.description
                else -> "${existing.description} / $desc"
            }
            return existing.copy(description = nextDesc, reasons = nextReasons)
        }

        for (hit in hits) {
            val firstSeg = segById[hit.first] ?: continue
            val lastSeg = segById[hit.last] ?: continue
            val rawSpan = DistillTextRange(firstSeg.start, lastSeg.end)
            val authorizedParts = DistillSelectionProtocol.clampToAuthorized(listOf(rawSpan), source, checkpoint.exclusions)
            if (authorizedParts.isEmpty()) continue

            for (part in authorizedParts) {
                val approvedRanges = DistillSelectionProtocol.normalizeUnion(
                    candidates.filter {
                        it.status == DistillSelectionCandidateStatus.APPROVED &&
                            it.materialId == source.materialId &&
                            it.blockId == blockId
                    }.map { it.range },
                )
                val uncovered = DistillMaterialService.subtractRanges(listOf(part), approvedRanges)
                if (uncovered.isEmpty()) {
                    for (i in candidates.indices) {
                        val existing = candidates[i]
                        if (existing.status == DistillSelectionCandidateStatus.APPROVED &&
                            existing.materialId == source.materialId &&
                            existing.blockId == blockId &&
                            DistillSelectionProtocol.overlaps(existing.range, part)
                        ) {
                            candidates[i] = mergeMeta(existing, hit.description, hit.reason)
                        }
                    }
                    continue
                }

                for (newRange in uncovered) {
                    val overlappingIndices = candidates.indices.filter { idx ->
                        val c = candidates[idx]
                        c.materialId == source.materialId &&
                            c.blockId == blockId &&
                            c.status == targetStatus &&
                            DistillSelectionProtocol.touchesOrOverlaps(c.range, newRange)
                    }
                    val merged = if (overlappingIndices.isEmpty()) {
                        false
                    } else {
                        val minStart = minOf(newRange.start, overlappingIndices.minOf { candidates[it].range.start })
                        val maxEnd = maxOf(newRange.end, overlappingIndices.maxOf { candidates[it].range.end })
                        val mergedSpan = DistillTextRange(minStart, maxEnd)
                        val checked = DistillSelectionProtocol.clampToAuthorized(listOf(mergedSpan), source, checkpoint.exclusions)
                        if (checked.size != 1 || checked.single() != mergedSpan) {
                            false
                        } else {
                            var acc = candidates[overlappingIndices.first()]
                            for (idx in overlappingIndices.drop(1)) {
                                val other = candidates[idx]
                                acc = mergeMeta(acc, other.description, other.reasons.joinToString("；"))
                                    .copy(isFocus = acc.isFocus || other.isFocus)
                            }
                            acc = mergeMeta(acc, hit.description, hit.reason)
                            val (secIdx, secTitle) = DistillSelectionProtocol.sectionForOffset(source.sections, mergedSpan.start)
                            candidates[overlappingIndices.first()] = acc.copy(
                                range = mergedSpan,
                                charLength = mergedSpan.length,
                                sectionIndex = secIdx,
                                sectionTitle = secTitle,
                            )
                            for (idx in overlappingIndices.drop(1).asReversed()) candidates.removeAt(idx)
                            true
                        }
                    }
                    if (!merged) {
                        val (secIdx, secTitle) = DistillSelectionProtocol.sectionForOffset(source.sections, newRange.start)
                        candidates.add(
                            DistillSelectionCandidate(
                                id = "c${nextNum++}",
                                materialId = source.materialId,
                                materialTitle = source.title,
                                blockId = blockId,
                                sectionIndex = secIdx,
                                sectionTitle = secTitle,
                                range = newRange,
                                charLength = newRange.length,
                                description = hit.description,
                                reasons = listOfNotNull(hit.reason.takeIf { it.isNotBlank() }),
                                origin = origin,
                                status = targetStatus,
                                isFocus = false,
                                roundIndex = roundIndex,
                            ),
                        )
                    }
                    newHitCount++
                }
            }
        }
        return checkpoint.copy(candidates = candidates, nextCandidateNumber = nextNum) to newHitCount
    }
}
