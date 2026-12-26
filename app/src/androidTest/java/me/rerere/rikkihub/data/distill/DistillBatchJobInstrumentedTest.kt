package me.rerere.rikkihub.data.distill

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.DEFAULT_MODEL_CONTEXT_LENGTH
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.withTestCleanup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/** Exercises batched book distillation through the real DistillJobService against a scripted local HTTP server. */
@RunWith(AndroidJUnit4::class)
class DistillBatchJobInstrumentedTest {
    private val koin get() = GlobalContext.get()
    private val materials get() = koin.get<DistillMaterialService>()
    private val materialStore get() = koin.get<DistillMaterialStore>()
    private val jobs get() = koin.get<DistillJobService>()
    private val repository get() = koin.get<DistillRepository>()
    private val database get() = koin.get<AppDatabase>()

    @Test
    fun fitsInOneRequestSendsOnceAndOverflowAutoBatchesEachChapterOnce() = runBlocking {
        // Part 1: fits in one request -> sent once with no batches.
        withBook(bookText = SHORT_3_CHAPTER_BOOK, contextLength = 32_000) { style, book, model, server ->
            val job = runJob(style, book, model, DistillBatchOptions(mode = DistillBatchMode.AUTO))

            assertEquals(DistillJobStatus.COMPLETED, job.status)
            assertTrue("Fitting book must not create batches", job.batches.isEmpty())
            assertEquals(1, server.requests.size)
            val sent = server.requests.single()
            assertTrue(sent.contains("短章甲独有"))
            assertTrue(sent.contains("短章乙独有"))
            assertTrue(sent.contains("短章丙独有"))
        }

        // Part 2: exceeds small context window -> AUTO splits into batches, each selected chapter appears once,
        // unselected chapter never leaves the device, and the final request sends notes rather than raw text.
        val chapterMarkers = listOf("长章甲独有标记", "长章乙独有标记", "长章丙未选标记", "长章丁独有标记", "长章戊独有标记")
        val longBook = buildBook(chapterMarkers, bodyRepeats = 24)
        val noteIndex = AtomicInteger(0)
        withBook(
            bookText = longBook,
            contextLength = 6_000,
            handler = { _, body ->
                if (body.contains("# 文风观察")) {
                    ServerReply.Ok("## 1. 行文\n\n观察笔记_${noteIndex.getAndIncrement()}。")
                } else {
                    ServerReply.Ok("## 1. 行文\n\n最终成品短句。")
                }
            },
        ) { style, book, model, server ->
            assertEquals(5, book.sections.size)
            val selected = edit(book, DistillMaterialEdit.Select(listOf(0, 1, 3, 4)))

            val job = runJob(style, selected, model, DistillBatchOptions(mode = DistillBatchMode.AUTO))

            assertEquals(DistillJobStatus.COMPLETED, job.status)
            val level0 = job.batches.filter { it.level == 0 }
            assertTrue("Overflowing book must be split into multiple batches, got ${level0.size}", level0.size >= 2)
            assertTrue(level0.all { it.status == DistillBatchStatus.DONE })
            assertEquals(level0.size + 1, server.requests.size)

            val observationRequests = server.requests.dropLast(1)
            val finalRequest = server.requests.last()
            assertTrue(observationRequests.all { it.contains("# 文风观察") })

            for (marker in listOf("长章甲独有标记", "长章乙独有标记", "长章丁独有标记", "长章戊独有标记")) {
                assertEquals(
                    "Selected chapter '$marker' must appear in exactly one observation request",
                    1,
                    observationRequests.count { it.contains(marker) },
                )
                assertFalse(
                    "Final synthesis request must not contain raw chapter text '$marker'",
                    finalRequest.contains(marker),
                )
            }
            assertTrue(
                "Unselected chapter must never appear in any request",
                server.requests.none { it.contains("长章丙未选标记") },
            )
            for (i in 0 until level0.size) {
                assertTrue("Final request must contain observation $i", finalRequest.contains("观察笔记_$i"))
            }
            assertTrue(finalRequest.contains("文风观察"))
            assertFalse(finalRequest.contains("待分析的小说原文"))
        }
    }

    @Test
    fun unknownWindowSendsWholeThenSplitsOnContextLengthRefusal() = runBlocking {
        // >= 8,000 chars total so DistillBatching.split (min 4,000 chars per side) can halve it.
        val markers = listOf("未知窗甲章标记", "未知窗乙章标记", "未知窗丙章标记", "未知窗丁章标记")
        val bookText = buildBook(markers, bodyRepeats = 65)
        assertTrue("Book must be at least 8,000 chars to allow halving", bookText.length >= DistillBatching.MIN_SPLIT_CHARS * 2)

        val noteIndex = AtomicInteger(0)
        withBook(
            bookText = bookText,
            modelId = "distill-unknown-window-model",
            contextLength = DEFAULT_MODEL_CONTEXT_LENGTH,
            handler = { index, body ->
                when {
                    index == 0 -> ServerReply.ContextLengthExceeded()
                    body.contains("# 文风观察") -> ServerReply.Ok("## 1. 行文\n\n拆批观察_${noteIndex.getAndIncrement()}。")
                    else -> ServerReply.Ok("## 1. 行文\n\n归纳成品。")
                }
            },
        ) { style, book, model, server ->
            val job = runJob(style, book, model, DistillBatchOptions(mode = DistillBatchMode.AUTO))

            assertEquals(DistillJobStatus.COMPLETED, job.status)
            assertTrue("First request must try sending the whole book", markers.all { server.requests[0].contains(it) })
            assertTrue("Refused whole request must split into at least 2 batches", job.batches.size >= 2)
            assertTrue(job.batches.all { it.status == DistillBatchStatus.DONE })
            assertEquals(1 + job.batches.size + 1, server.requests.size)
            assertEquals(
                "Each half must name only the chapters it holds",
                job.batches.size,
                job.batches.map { it.firstTitle to it.lastTitle }.distinct().size,
            )

            val obsRequests = server.requests.subList(1, server.requests.lastIndex)
            assertTrue(obsRequests.all { it.contains("# 文风观察") })
            assertTrue("Each halved batch must be smaller than the whole book", obsRequests.none { req -> markers.all { req.contains(it) } })
            for (marker in markers) {
                assertEquals("Chapter '$marker' must appear once across split batches", 1, obsRequests.count { it.contains(marker) })
            }
            val finalReq = server.requests.last()
            assertTrue(finalReq.contains("拆批观察_0"))
            assertTrue(finalReq.contains("拆批观察_1"))
            assertTrue(markers.none { finalReq.contains(it) })
        }
    }

    @Test
    fun singleModeDoesNotSplitOnContextLengthRefusal() = runBlocking {
        val markers = listOf("单批甲章标记", "单批乙章标记", "单批丙章标记", "单批丁章标记")
        val bookText = buildBook(markers, bodyRepeats = 65)
        withBook(
            bookText = bookText,
            modelId = "distill-unknown-single-model",
            contextLength = DEFAULT_MODEL_CONTEXT_LENGTH,
            handler = { _, _ -> ServerReply.ContextLengthExceeded() },
        ) { style, book, model, server ->
            val job = runJob(style, book, model, DistillBatchOptions(mode = DistillBatchMode.SINGLE))

            assertEquals(DistillJobStatus.FAILED, job.status)
            assertEquals(DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED, job.errorCode)
            assertEquals("SINGLE mode must not retry or split after refusal", 1, server.requests.size)
            assertTrue(job.batches.isEmpty())
        }
    }

    @Test
    fun manualModeBatchesByChaptersPerBatch() = runBlocking {
        val markers = listOf("手动甲章", "手动乙章", "手动丙章", "手动丁章", "手动戊章")
        val bookText = buildBook(markers, bodyRepeats = 2)
        val noteIndex = AtomicInteger(0)
        withBook(
            bookText = bookText,
            contextLength = 32_000,
            handler = { _, body ->
                if (body.contains("# 文风观察")) {
                    ServerReply.Ok("## 1. 行文\n\n手动观察_${noteIndex.getAndIncrement()}。")
                } else {
                    ServerReply.Ok("## 1. 行文\n\n手动成品。")
                }
            },
        ) { style, book, model, server ->
            val job = runJob(
                style,
                book,
                model,
                DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 2),
            )

            assertEquals(DistillJobStatus.COMPLETED, job.status)
            assertEquals(3, job.batches.size)
            assertTrue(job.batches.all { it.level == 0 && it.status == DistillBatchStatus.DONE })
            assertEquals(4, server.requests.size)

            assertTrue(server.requests[0].contains("手动甲章") && server.requests[0].contains("手动乙章"))
            assertFalse(server.requests[0].contains("手动丙章"))
            assertTrue(server.requests[1].contains("手动丙章") && server.requests[1].contains("手动丁章"))
            assertFalse(server.requests[1].contains("手动戊章"))
            assertTrue(server.requests[2].contains("手动戊章"))
            assertFalse(server.requests[2].contains("手动丁章"))
            assertTrue(server.requests[3].contains("手动观察_0") && server.requests[3].contains("手动观察_2"))
            assertTrue(markers.none { server.requests[3].contains(it) })
        }
    }

    @Test
    fun batchHttp500FailsJobAndRetrySendsOnlyUnfinishedBatches() = runBlocking {
        val markers = listOf("五百甲章", "五百乙章", "五百丙章")
        val bookText = buildBook(markers, bodyRepeats = 2)
        val phase = AtomicReference("fail_second")
        withBook(
            bookText = bookText,
            contextLength = 32_000,
            handler = { index, body ->
                when {
                    phase.get() == "fail_second" && index == 1 ->
                        ServerReply.HttpError(500, "Internal Server Error", """{"error":{"message":"boom"}}""")
                    body.contains("# 文风观察") ->
                        ServerReply.Ok("## 1. 行文\n\n观察序号_$index。")
                    else ->
                        ServerReply.Ok("## 1. 行文\n\n重试后成品。")
                }
            },
        ) { style, book, model, server ->
            val job1 = runJob(
                style,
                book,
                model,
                DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 1),
            )

            assertEquals(DistillJobStatus.FAILED, job1.status)
            assertEquals(2, server.requests.size)
            assertEquals(3, job1.batches.size)
            assertEquals(DistillBatchStatus.DONE, job1.batches[0].status)
            assertEquals(DistillBatchStatus.FAILED, job1.batches[1].status)
            assertEquals(DistillBatchStatus.PENDING, job1.batches[2].status)

            phase.set("succeed")
            val retried = jobs.retry(DistillRetryJobParams(jobId = job1.id))
            assertTrue("Retry must be accepted: $retried", retried is DistillJobStartResult.Accepted)
            val job2 = awaitJob((retried as DistillJobStartResult.Accepted).job.id)

            assertEquals(DistillJobStatus.COMPLETED, job2.status)
            assertTrue(job2.batches.all { it.status == DistillBatchStatus.DONE })
            val retryRequests = server.requests.drop(2)
            assertEquals("Retry must send only batch 1, batch 2, and final synthesis", 3, retryRequests.size)
            assertTrue("Finished chapter 0 must not be sent again on retry", retryRequests.none { it.contains("五百甲章") })
            assertTrue(retryRequests[0].contains("五百乙章"))
            assertTrue(retryRequests[1].contains("五百丙章"))
            assertTrue("Carried-over observation from batch 0 must feed final synthesis", retryRequests[2].contains("观察序号_0"))
        }
    }

    @Test
    fun disconnectMidStreamMarksBatchUnconfirmedAndRequiresConfirmationToResend() = runBlocking {
        val markers = listOf("断流甲章", "断流乙章", "断流丙章")
        val bookText = buildBook(markers, bodyRepeats = 2)
        val shouldDisconnect = AtomicReference(true)
        withBook(
            bookText = bookText,
            contextLength = 32_000,
            handler = { index, body ->
                when {
                    shouldDisconnect.get() && index == 1 ->
                        ServerReply.DisconnectMidStream("部分观察文本")
                    body.contains("# 文风观察") ->
                        ServerReply.Ok("## 1. 行文\n\n断流观察_$index。")
                    else ->
                        ServerReply.Ok("## 1. 行文\n\n断流恢复成品。")
                }
            },
        ) { style, book, model, server ->
            val job1 = runJob(
                style,
                book,
                model,
                DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 1),
                streamOverride = true,
            )

            assertEquals(DistillJobStatus.NEEDS_VERIFICATION, job1.status)
            assertEquals(2, server.requests.size)
            assertEquals(DistillBatchStatus.DONE, job1.batches[0].status)
            assertEquals(DistillBatchStatus.UNCONFIRMED, job1.batches[1].status)
            assertEquals(DistillBatchStatus.PENDING, job1.batches[2].status)

            val rejected = jobs.retry(DistillRetryJobParams(jobId = job1.id))
            assertTrue("Retry without confirmation must be rejected: $rejected", rejected is DistillJobStartResult.Rejected)
            assertEquals(DistillErrorCodes.BATCH_UNCONFIRMED, (rejected as DistillJobStartResult.Rejected).errorCode)
            assertEquals("Rejected retry must not send any request", 2, server.requests.size)

            shouldDisconnect.set(false)
            val confirmed = jobs.retry(DistillRetryJobParams(jobId = job1.id, resendUnconfirmed = true))
            assertTrue("Confirmed retry must be accepted: $confirmed", confirmed is DistillJobStartResult.Accepted)
            val job2 = awaitJob((confirmed as DistillJobStartResult.Accepted).job.id)

            assertEquals(DistillJobStatus.COMPLETED, job2.status)
            val retryRequests = server.requests.drop(2)
            assertEquals(3, retryRequests.size)
            assertTrue("Finished chapter 0 must not be resent", retryRequests.none { it.contains("断流甲章") })
            assertTrue(retryRequests[0].contains("断流乙章"))
            assertTrue(retryRequests[1].contains("断流丙章"))
            assertTrue(retryRequests[2].contains("断流观察_0"))
        }
    }

    @Test
    fun disconnectAfterRequestSentWithoutResponseMarksBatchUnconfirmed() = runBlocking {
        // Per design doc: once a request has left the device and the connection drops before any reply,
        // the server may already have billed it; retry without resendUnconfirmed must reject with BATCH_UNCONFIRMED.
        val markers = listOf("直断甲章", "直断乙章", "直断丙章")
        val bookText = buildBook(markers, bodyRepeats = 2)
        val shouldDisconnect = AtomicReference(true)
        withBook(
            bookText = bookText,
            contextLength = 32_000,
            handler = { index, body ->
                when {
                    shouldDisconnect.get() && index == 1 ->
                        ServerReply.DisconnectImmediately()
                    body.contains("# 文风观察") ->
                        ServerReply.Ok("## 1. 行文\n\n直断观察_$index。")
                    else ->
                        ServerReply.Ok("## 1. 行文\n\n直断恢复成品。")
                }
            },
        ) { style, book, model, server ->
            val job1 = runJob(
                style,
                book,
                model,
                DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 1),
                streamOverride = true,
            )

            assertEquals(DistillBatchStatus.DONE, job1.batches[0].status)
            assertEquals(
                "Batch whose TCP connection dropped after the request was received must be UNCONFIRMED",
                DistillBatchStatus.UNCONFIRMED,
                job1.batches[1].status,
            )
            assertEquals(DistillJobStatus.NEEDS_VERIFICATION, job1.status)

            val rejected = jobs.retry(DistillRetryJobParams(jobId = job1.id))
            assertTrue("Retry without confirmation must be rejected: $rejected", rejected is DistillJobStartResult.Rejected)
            assertEquals(DistillErrorCodes.BATCH_UNCONFIRMED, (rejected as DistillJobStartResult.Rejected).errorCode)
            assertEquals("Rejected retry must not send any request", 2, server.requests.size)

            shouldDisconnect.set(false)
            val confirmed = jobs.retry(DistillRetryJobParams(jobId = job1.id, resendUnconfirmed = true))
            assertTrue(confirmed is DistillJobStartResult.Accepted)
            val job2 = awaitJob((confirmed as DistillJobStartResult.Accepted).job.id)
            assertEquals(DistillJobStatus.COMPLETED, job2.status)
        }
    }

    @Test
    fun useFinishedBatchesProducesPartialResultWithoutAutoApplyingToStyle() = runBlocking {
        val markers = listOf("半成甲章", "半成乙章", "半成丙章")
        val bookText = buildBook(markers, bodyRepeats = 2)
        val phase = AtomicReference("fail_second")
        withBook(
            bookText = bookText,
            contextLength = 32_000,
            handler = { index, body ->
                when {
                    phase.get() == "fail_second" && index == 1 ->
                        ServerReply.HttpError(500, "Internal Server Error", """{"error":{"message":"fail"}}""")
                    body.contains("# 文风观察") ->
                        ServerReply.Ok("## 1. 行文\n\n已完成批零的独特观察。")
                    else ->
                        ServerReply.Ok("## 1. 行文\n\n部分完成成品。")
                }
            },
        ) { style, book, model, server ->
            val job1 = runJob(
                style,
                book,
                model,
                DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 1),
            )
            assertEquals(DistillJobStatus.FAILED, job1.status)
            assertEquals(2, server.requests.size)

            phase.set("finish")
            val started = jobs.retry(DistillRetryJobParams(jobId = job1.id, useFinishedBatches = true))
            assertTrue("useFinishedBatches retry must be accepted: $started", started is DistillJobStartResult.Accepted)
            val job2 = awaitJob((started as DistillJobStartResult.Accepted).job.id)

            assertEquals(DistillJobStatus.PARTIAL, job2.status)
            assertFalse("Partial batch result must not auto-apply to the style", job2.appliedToStyle)
            assertNotNull("Partial batch result must still be kept in a candidate", job2.candidateId)

            val newRequests = server.requests.drop(2)
            assertEquals("useFinishedBatches must send only the final synthesis request", 1, newRequests.size)
            assertTrue(newRequests.single().contains("已完成批零的独特观察"))
            assertFalse(newRequests.single().contains("半成乙章"))
            assertFalse(newRequests.single().contains("半成丙章"))

            val styleAfter = repository.getStyleDetail(style.id)!!
            assertTrue(
                "Style blocks must remain empty when a partial batch job finishes on first extract",
                styleAfter.blocks.all { it.content.isBlank() },
            )
        }
    }

    @Test
    fun pauseFinishesCurrentBatchThenPausesAndResumeSendsOnlyRemaining() = runBlocking {
        val markers = listOf("暂停甲章", "暂停乙章", "暂停丙章")
        val bookText = buildBook(markers, bodyRepeats = 2)
        val batch0Arrived = CountDownLatch(1)
        val releaseBatch0 = CountDownLatch(1)
        try {
            withBook(
                bookText = bookText,
                contextLength = 32_000,
                handler = { index, body ->
                    when {
                        index == 0 -> ServerReply.Ok(
                            content = "## 1. 行文\n\n暂停前批零观察。",
                            beforeSend = {
                                batch0Arrived.countDown()
                                releaseBatch0.await(15, TimeUnit.SECONDS)
                            },
                        )
                        body.contains("# 文风观察") -> ServerReply.Ok("## 1. 行文\n\n续跑观察_$index。")
                        else -> ServerReply.Ok("## 1. 行文\n\n续跑成品。")
                    }
                },
            ) { style, book, model, server ->
                val accepted = jobs.start(
                    params(style, book, model, DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 1)),
                )
                assertTrue(accepted is DistillJobStartResult.Accepted)
                val jobId = (accepted as DistillJobStartResult.Accepted).job.id

                assertTrue("Batch 0 never reached server", batch0Arrived.await(15, TimeUnit.SECONDS))
                val pauseResult = jobs.pause(jobId)
                assertTrue(pauseResult is DistillJobControlResult.Updated)
                releaseBatch0.countDown()

                val paused = awaitJob(jobId)
                assertEquals(DistillJobStatus.PAUSED, paused.status)
                assertEquals("Pause must stop before dispatching batch 1", 1, server.requests.size)
                assertEquals(DistillBatchStatus.DONE, paused.batches[0].status)
                assertEquals(DistillBatchStatus.PENDING, paused.batches[1].status)
                assertEquals(DistillBatchStatus.PENDING, paused.batches[2].status)

                val resumed = jobs.retry(DistillRetryJobParams(jobId = paused.id))
                assertTrue(resumed is DistillJobStartResult.Accepted)
                val completed = awaitJob((resumed as DistillJobStartResult.Accepted).job.id)

                assertEquals(DistillJobStatus.COMPLETED, completed.status)
                val afterResume = server.requests.drop(1)
                assertEquals("Resume must send only batch 1, batch 2, and final synthesis", 3, afterResume.size)
                assertTrue(afterResume.none { it.contains("暂停甲章") })
                assertTrue(afterResume[0].contains("暂停乙章"))
                assertTrue(afterResume[1].contains("暂停丙章"))
                assertTrue(afterResume[2].contains("暂停前批零观察"))
            }
        } finally {
            releaseBatch0.countDown()
        }
    }

    @Test
    fun stopMarksInFlightBatchUnconfirmedAndKeepsFinishedBatches() = runBlocking {
        val markers = listOf("停止甲章", "停止乙章", "停止丙章")
        val bookText = buildBook(markers, bodyRepeats = 2)
        val batch1Arrived = CountDownLatch(1)
        val releaseBatch1 = CountDownLatch(1)
        try {
            withBook(
                bookText = bookText,
                contextLength = 32_000,
                handler = { index, body ->
                    when {
                        index == 0 -> ServerReply.Ok("## 1. 行文\n\n停止前批零观察。")
                        index == 1 -> ServerReply.Ok(
                            content = "## 1. 行文\n\n不会被收到的观察。",
                            beforeSend = {
                                batch1Arrived.countDown()
                                releaseBatch1.await(15, TimeUnit.SECONDS)
                            },
                        )
                        body.contains("# 文风观察") -> ServerReply.Ok("## 1. 行文\n\n补跑观察_$index。")
                        else -> ServerReply.Ok("## 1. 行文\n\n成品。")
                    }
                },
            ) { style, book, model, server ->
                val accepted = jobs.start(
                    params(style, book, model, DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 1)),
                )
                assertTrue(accepted is DistillJobStartResult.Accepted)
                val jobId = (accepted as DistillJobStartResult.Accepted).job.id

                assertTrue("Batch 1 never reached server", batch1Arrived.await(15, TimeUnit.SECONDS))
                val stopResult = jobs.stop(jobId)
                assertTrue(stopResult is DistillJobControlResult.Updated)

                val stopped = awaitJob(jobId)
                assertEquals(DistillJobStatus.STOPPED, stopped.status)
                assertEquals(3, stopped.batches.size)
                assertEquals(DistillBatchStatus.DONE, stopped.batches[0].status)
                assertEquals(DistillBatchStatus.UNCONFIRMED, stopped.batches[1].status)
                assertEquals(DistillBatchStatus.PENDING, stopped.batches[2].status)

                val blocked = jobs.retry(DistillRetryJobParams(jobId = stopped.id))
                assertTrue(blocked is DistillJobStartResult.Rejected)
                assertEquals(DistillErrorCodes.BATCH_UNCONFIRMED, (blocked as DistillJobStartResult.Rejected).errorCode)
                assertEquals(2, server.requests.size)
            }
        } finally {
            releaseBatch1.countDown()
        }
    }

    @Test
    fun changingSelectionReusesCoveredBatchesAndInvalidatesDeselectedBatch() = runBlocking {
        val markers = listOf("复用甲章", "复用乙章", "复用丙章", "复用丁章")
        val bookText = buildBook(markers, bodyRepeats = 2)
        withBook(
            bookText = bookText,
            contextLength = 32_000,
            handler = { index, body ->
                when {
                    body.contains("# 文风观察") && body.contains("复用甲章") ->
                        ServerReply.Ok("## 1. 行文\n\n观察_甲乙整批。")
                    body.contains("# 文风观察") && body.contains("复用丁章") ->
                        ServerReply.Ok("## 1. 行文\n\n观察_丙丁作废批。")
                    body.contains("# 文风观察") && body.contains("复用丙章") ->
                        ServerReply.Ok("## 1. 行文\n\n观察_仅丙重读批。")
                    else ->
                        ServerReply.Ok("## 1. 行文\n\n成品_$index。")
                }
            },
        ) { style, book, model, server ->
            val opts = DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 2)
            // Run 1: batch 0 = [ch0, ch1], batch 1 = [ch2, ch3].
            val job1 = runJob(style, book, model, opts)
            assertEquals(DistillJobStatus.COMPLETED, job1.status)
            assertEquals(3, server.requests.size)

            // Uncheck ch3 -> [ch0, ch1] is still fully covered and must be reused; [ch2, ch3] is invalidated -> re-read ch2 only.
            val narrowed = edit(book, DistillMaterialEdit.Select(listOf(0, 1, 2)))
            val job2 = runJob(style, narrowed, model, opts)
            assertEquals(DistillJobStatus.COMPLETED, job2.status)

            val run2Requests = server.requests.drop(3)
            assertEquals("Run 2 must send only 1 re-read batch for ch2 plus final synthesis", 2, run2Requests.size)
            assertTrue(run2Requests[0].contains("# 文风观察"))
            assertTrue(run2Requests[0].contains("复用丙章"))
            assertFalse("Reused ch0 must not be re-read", run2Requests[0].contains("复用甲章"))
            assertFalse("Reused ch1 must not be re-read", run2Requests[0].contains("复用乙章"))
            assertFalse("Deselected ch3 must not be sent", run2Requests[0].contains("复用丁章"))

            assertTrue("Final request must reuse observation from [ch0, ch1]", run2Requests[1].contains("观察_甲乙整批"))
            assertTrue("Final request must use fresh observation for ch2", run2Requests[1].contains("观察_仅丙重读批"))
            assertFalse("Invalidated batch [ch2, ch3] observation must not be reused", run2Requests[1].contains("观察_丙丁作废批"))
        }
    }

    @Test
    fun longObservationsAreCondensedBeforeFinalSynthesis() = runBlocking {
        val markers = listOf("合并甲章", "合并乙章", "合并丙章", "合并丁章")
        val bookText = buildBook(markers, bodyRepeats = 2)
        // Each observation is ~850 Chinese chars (~1,000+ tokens), so 4 observations exceed noteTokens (~2,000 for 6k window).
        val longObsPadding = "句式简短克制，多以景物收尾，不直接点破人物心绪，对话保留口语停顿与省略。".repeat(24)
        val obsIndex = AtomicInteger(0)
        val condenseIndex = AtomicInteger(0)
        withBook(
            bookText = bookText,
            contextLength = 6_000,
            handler = { _, body ->
                when {
                    body.contains("# 文风观察") ->
                        ServerReply.Ok("## 1. 行文\n\n批观察_${obsIndex.getAndIncrement()}：$longObsPadding")
                    body.contains("# 合并文风观察") ->
                        ServerReply.Ok("## 1. 行文\n\n合并观察_${condenseIndex.getAndIncrement()}。")
                    else ->
                        ServerReply.Ok("## 1. 行文\n\n合并后成品。")
                }
            },
        ) { style, book, model, server ->
            val job = runJob(
                style,
                book,
                model,
                DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 1),
            )

            assertEquals(DistillJobStatus.COMPLETED, job.status)
            val level0 = job.batches.filter { it.level == 0 }
            val levelHigher = job.batches.filter { it.level >= 1 }
            assertEquals(4, level0.size)
            assertTrue("Long observations must trigger level >= 1 condense batches", levelHigher.size >= 2)
            assertTrue(job.batches.all { it.status == DistillBatchStatus.DONE })

            val condenseRequests = server.requests.filter { it.contains("# 合并文风观察") }
            assertEquals(levelHigher.size, condenseRequests.size)
            assertTrue(condenseRequests.any { it.contains("批观察_0") })
            assertTrue(condenseRequests.any { it.contains("批观察_3") })

            val finalRequest = server.requests.last()
            assertTrue(finalRequest.contains("合并观察_0"))
            assertTrue(finalRequest.contains("合并观察_1"))
            assertTrue("Final request must not send raw chapters", markers.none { finalRequest.contains(it) })
        }
    }

    @Test
    fun batchedJobSkipsChunkStorageAndProtectsUnfinishedMaterialFileFromSweep() = runBlocking {
        val markers = listOf("不入库独特甲段", "不入库独特乙段", "不入库独特丙段")
        val bookText = buildBook(markers, bodyRepeats = 2)
        val phase = AtomicReference("fail_second")
        withBook(
            bookText = bookText,
            contextLength = 32_000,
            handler = { index, body ->
                when {
                    phase.get() == "fail_second" && index == 1 ->
                        ServerReply.HttpError(500, "Internal Server Error", """{"error":{"message":"fail"}}""")
                    body.contains("# 文风观察") ->
                        ServerReply.Ok("## 1. 行文\n\n抽象观察_$index。")
                    else ->
                        ServerReply.Ok("## 1. 行文\n\n最终成品。")
                }
            },
        ) { style, book, model, server ->
            val textFile = database.distillDao().getMaterial(book.id)!!.textFile

            val job1 = runJob(
                style,
                book,
                model,
                DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 1),
            )
            assertEquals(DistillJobStatus.FAILED, job1.status)
            assertNull("Batched job must leave sourceBlobId null", job1.sourceBlobId)

            for (marker in markers) {
                val hits = database.openHelper.readableDatabase.query(
                    "SELECT COUNT(*) FROM distill_text_chunk WHERE content LIKE ?",
                    arrayOf("%$marker%"),
                ).use { c ->
                    c.moveToFirst()
                    c.getInt(0)
                }
                assertEquals("Batched job must not write raw book text '$marker' into distill_text_chunk", 0, hits)
            }

            // Delete the material and sweep: text file must survive because unfinished batches still reference it.
            assertTrue(materials.remove(book.id))
            materials.cleanUp(canSweepNow = { true })
            assertNotNull(
                "Material text file referenced by unfinished batches must not be swept",
                materialStore.resolve(textFile),
            )

            // Retrying must still be able to read the remaining chapters from the protected file.
            phase.set("succeed")
            val retried = jobs.retry(DistillRetryJobParams(jobId = job1.id))
            assertTrue(retried is DistillJobStartResult.Accepted)
            val job2 = awaitJob((retried as DistillJobStartResult.Accepted).job.id)
            assertEquals(DistillJobStatus.COMPLETED, job2.status)
            assertEquals(5, server.requests.size)
        }
    }

    @Test
    fun usageSumsBatchesAndRetryDoesNotDoubleCountPreviousAttempt() = runBlocking {
        val markers = listOf("用量甲章", "用量乙章", "用量丙章")
        val bookText = buildBook(markers, bodyRepeats = 2)
        val phase = AtomicReference("fail_second")
        withBook(
            bookText = bookText,
            contextLength = 32_000,
            handler = { index, _ ->
                when (index) {
                    0 -> ServerReply.Ok("## 1. 行文\n\n观察零。", promptTokens = 100, completionTokens = 20, totalTokens = 120)
                    1 -> if (phase.get() == "fail_second") {
                        ServerReply.HttpError(500, "Internal Server Error", """{"error":{"message":"fail"}}""")
                    } else {
                        ServerReply.Ok("## 1. 行文\n\n观察一。", promptTokens = 200, completionTokens = 30, totalTokens = 230)
                    }
                    2 -> ServerReply.Ok("## 1. 行文\n\n观察一。", promptTokens = 200, completionTokens = 30, totalTokens = 230)
                    3 -> ServerReply.Ok("## 1. 行文\n\n观察二。", promptTokens = 300, completionTokens = 40, totalTokens = 340)
                    else -> ServerReply.Ok("## 1. 行文\n\n用量成品。", promptTokens = 400, completionTokens = 50, totalTokens = 450)
                }
            },
        ) { style, book, model, _ ->
            val job1 = runJob(
                style,
                book,
                model,
                DistillBatchOptions(mode = DistillBatchMode.MANUAL, chaptersPerBatch = 1),
            )
            assertEquals(DistillJobStatus.FAILED, job1.status)
            assertEquals(100L, job1.usage.promptTokens)
            assertEquals(20L, job1.usage.completionTokens)
            assertEquals(120L, job1.usage.totalTokens)

            phase.set("succeed")
            val retried = jobs.retry(DistillRetryJobParams(jobId = job1.id))
            assertTrue(retried is DistillJobStartResult.Accepted)
            val job2 = awaitJob((retried as DistillJobStartResult.Accepted).job.id)

            assertEquals(DistillJobStatus.COMPLETED, job2.status)
            // Retry executed batch 1 (200/30/230), batch 2 (300/40/340), and final synthesis (400/50/450);
            // batch 0 (100/20/120) belonged to job1 and must NOT be added again.
            assertEquals(900L, job2.usage.promptTokens)
            assertEquals(120L, job2.usage.completionTokens)
            assertEquals(1020L, job2.usage.totalTokens)
            assertEquals(DistillUsageState.COMPLETE, job2.usage.state)
        }
    }

    // ---- Helpers ----

    private suspend fun edit(book: DistillMaterial, edit: DistillMaterialEdit): DistillMaterial =
        (materials.edit(book.id, book.revision, edit) as DistillMaterialResult.Updated).material

    private fun params(
        style: DistillStyleDetail,
        book: DistillMaterial,
        model: Model,
        batchOptions: DistillBatchOptions = DistillBatchOptions(),
        streamOverride: Boolean? = null,
    ) = DistillStartJobParams(
        styleId = style.id,
        modelOverride = DistillModelSelection(modelId = model.id.toString(), streamOverride = streamOverride),
        sourceId = book.id,
        sourceVersion = book.revision,
        batchOptions = batchOptions,
    )

    private suspend fun runJob(
        style: DistillStyleDetail,
        book: DistillMaterial,
        model: Model,
        batchOptions: DistillBatchOptions = DistillBatchOptions(),
        streamOverride: Boolean? = null,
    ): DistillJob {
        val started = jobs.start(params(style, book, model, batchOptions, streamOverride))
        assertTrue("Job was not accepted: $started", started is DistillJobStartResult.Accepted)
        return awaitJob((started as DistillJobStartResult.Accepted).job.id)
    }

    private suspend fun awaitJob(jobId: String): DistillJob = withTimeout(30_000) {
        jobs.observeJob(jobId).first { it != null && !it.status.isActive }!!
    }

    private suspend fun withBook(
        bookText: String,
        modelId: String = "distill-batch-test",
        contextLength: Int = 32_000,
        handler: (index: Int, body: String) -> ServerReply = { _, _ -> ServerReply.Ok("## 1. 行文\n\n短句。") },
        block: suspend (DistillStyleDetail, DistillMaterial, Model, ScriptedServer) -> Unit,
    ) {
        val settings = koin.get<SettingsStore>()
        val server = ScriptedServer(modelId, handler)
        val model = Model(modelId = modelId, displayName = "Batch test", contextLength = contextLength)
        val provider = ProviderSetting.OpenAI(
            name = "Distill batch test",
            apiKey = "test",
            baseUrl = "http://127.0.0.1:${server.port}/v1",
            models = listOf(model),
        )
        val style = repository.createStyle(DistillCreateStyleRequest(name = "分批测试文风"))
        val ownedFiles = CopyOnWriteArrayList<String>()

        withTestCleanup(
            {
                jobs.listJobsForStyle(style.id)
                    .filter { it.status.isActive }
                    .forEach { jobs.stop(it.id) }
            },
            { server.close() },
            { database.distillDao().hardDeleteStyle(style.id) },
            { ownedFiles.forEach { materialStore.resolve(it)?.delete() } },
            { settings.update { s -> s.copy(providers = s.providers.filterNot { it.id == provider.id }) } },
        ) {
            settings.update { s -> s.copy(providers = s.providers + provider) }
            withTimeout(10_000) { settings.settingsFlow.first { s -> s.providers.any { it.id == provider.id } } }
            val book = materials.import(style.id, Uuid.random().toString(), "测试长书.txt", bookText.byteInputStream())
            assertNotNull(book)
            database.distillDao().getMaterial(book!!.id)?.let { row ->
                ownedFiles.add(row.textFile)
                row.originalFile?.let(ownedFiles::add)
            }
            block(style, book, model, server)
        }
    }

    private sealed interface ServerReply {
        data class Ok(
            val content: String,
            val promptTokens: Int = 10,
            val completionTokens: Int = 5,
            val totalTokens: Int = promptTokens + completionTokens,
            val delayMs: Long = 0L,
            val beforeSend: (() -> Unit)? = null,
        ) : ServerReply

        data class HttpError(
            val status: Int,
            val statusText: String,
            val jsonBody: String,
        ) : ServerReply

        data class ContextLengthExceeded(
            val message: String = "This model's maximum context length is 4096 tokens (context_length_exceeded).",
        ) : ServerReply

        /** Sends SSE 200 OK headers and one text delta, then closes the connection without finish_reason. */
        data class DisconnectMidStream(val partialContent: String) : ServerReply

        /** Reads the full request, then closes the socket immediately with no HTTP response. */
        data class DisconnectImmediately(val beforeClose: (() -> Unit)? = null) : ServerReply
    }

    /** Programmable local OpenAI-compatible HTTP server recording every decoded POST request body. */
    private class ScriptedServer(
        private val modelId: String,
        private val handler: (index: Int, body: String) -> ServerReply,
    ) : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        private val counter = AtomicInteger(0)
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { client.use(::handle) } }
                }
            }
        }

        override fun close() {
            runCatching { socket.close() }
        }

        private fun handle(client: Socket) {
            val input = client.getInputStream().buffered()
            while (serve(input, client.getOutputStream())) Unit
        }

        /** Successful answers keep the connection open like real gateways do, so later requests reuse it. */
        private fun serve(input: InputStream, out: OutputStream): Boolean {
            val headers = ArrayList<String>()
            while (true) {
                val line = StringBuilder()
                while (true) {
                    val b = input.read()
                    if (b < 0) return false
                    if (b == '\n'.code) break
                    if (b != '\r'.code) line.append(b.toChar())
                }
                if (line.isEmpty()) break
                headers.add(line.toString())
            }
            val length = headers.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toInt() ?: 0
            val bytes = ByteArray(length)
            if (length > 0) DataInputStream(input).readFully(bytes)
            val body = bytes.toString(Charsets.UTF_8)
            val index = counter.getAndIncrement()
            requests.add(body)

            val streaming = Regex("\"stream\"\\s*:\\s*true").containsMatchIn(body)
            val head = "\"id\":\"req-$index\",\"created\":1,\"model\":\"${jsonEscape(modelId)}\""

            val reply = handler(index, body)
            when (reply) {
                is ServerReply.Ok -> {
                    reply.beforeSend?.invoke()
                    if (reply.delayMs > 0) Thread.sleep(reply.delayMs)
                    val escaped = jsonEscape(reply.content)
                    val message = "\"role\":\"assistant\",\"content\":\"$escaped\""
                    val usage = "\"usage\":{\"prompt_tokens\":${reply.promptTokens}," +
                        "\"completion_tokens\":${reply.completionTokens}," +
                        "\"total_tokens\":${reply.totalTokens}}"
                    val payload = if (streaming) {
                        "data: {$head,\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{$message},\"finish_reason\":null}]}\n\n" +
                            "data: {$head,\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],$usage}\n\n" +
                            "data: [DONE]\n\n"
                    } else {
                        "{$head,\"object\":\"chat.completion\",\"choices\":[{\"index\":0,\"message\":{$message},\"finish_reason\":\"stop\"}],$usage}"
                    }.toByteArray(Charsets.UTF_8)
                    val contentType = if (streaming) "text/event-stream" else "application/json"
                    out.write(
                        "HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nContent-Length: ${payload.size}\r\n\r\n"
                            .toByteArray(Charsets.US_ASCII),
                    )
                    out.write(payload)
                    out.flush()
                }

                is ServerReply.HttpError -> {
                    val payload = reply.jsonBody.toByteArray(Charsets.UTF_8)
                    out.write(
                        "HTTP/1.1 ${reply.status} ${reply.statusText}\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.US_ASCII),
                    )
                    out.write(payload)
                    out.flush()
                }

                is ServerReply.ContextLengthExceeded -> {
                    val json = """{"error":{"message":"${jsonEscape(reply.message)}","type":"invalid_request_error","code":"context_length_exceeded"}}"""
                    val payload = json.toByteArray(Charsets.UTF_8)
                    out.write(
                        "HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.US_ASCII),
                    )
                    out.write(payload)
                    out.flush()
                }

                is ServerReply.DisconnectMidStream -> {
                    val escaped = jsonEscape(reply.partialContent)
                    val payload = ("data: {$head,\"object\":\"chat.completion.chunk\"," +
                        "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"$escaped\"},\"finish_reason\":null}]}\n\n")
                        .toByteArray(Charsets.UTF_8)
                    out.write(
                        "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.US_ASCII),
                    )
                    out.write(payload)
                    out.flush()
                }

                is ServerReply.DisconnectImmediately -> {
                    reply.beforeClose?.invoke()
                }
            }
            return reply is ServerReply.Ok
        }
    }

    private companion object {
        val CHAPTER_NUMS = listOf("一", "二", "三", "四", "五", "六", "七", "八")
        const val FILLER_LINE = "檐下滴水不停，长街灯火微明，石桥尽头风声渐起，行人缓步走过青石巷口。"

        val SHORT_3_CHAPTER_BOOK = """
            第一章 雨夜
            短章甲独有，檐下滴水不停。

            第二章 归途
            短章乙独有，灯笼一盏盏灭了。

            第三章 天明
            短章丙独有，晨光洒在石桥上。
        """.trimIndent()

        fun buildBook(markers: List<String>, bodyRepeats: Int): String = markers.mapIndexed { idx, marker ->
            val heading = "第${CHAPTER_NUMS[idx]}章 篇${idx + 1}"
            val body = buildString {
                append(marker)
                append("。")
                repeat(bodyRepeats) {
                    append('\n')
                    append(FILLER_LINE)
                }
            }
            "$heading\n$body"
        }.joinToString("\n\n")

        fun jsonEscape(value: String): String = buildString(value.length + 16) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
    }
}
