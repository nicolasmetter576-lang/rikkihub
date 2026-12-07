package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.rikkihub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class MemoryConsolidationSchedulerTest {
    private val memoryId = "memory"
    private val chat = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
    private val otherChat = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())

    private class Call(val conversationIds: Set<Uuid>, val fullReview: Boolean)

    /** 扮演数据库和模型：[pending] 是还没整理的轮数，整理成功后清掉 */
    private inner class FakeWorker : MemoryConsolidationWorker {
        val pending = mutableMapOf<Uuid, Int>()

        // 不在这里的对话都属于 memoryId
        val memoryIdOf = mutableMapOf<Uuid, String>()
        val assistantIdOf = mutableMapOf<Uuid, Uuid>()

        // 助手关了自动整理的对话
        val manual = mutableSetOf<Uuid>()
        val calls = mutableListOf<Call>()
        val copiedMarksToGlobal = mutableListOf<Uuid>()
        var failure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null
        var onCall: (suspend (Int) -> Unit)? = null

        // 查完数据库、结果还没返回时停在这里
        var scanGate: CompletableDeferred<Unit>? = null

        // 一次最多整理这么多个对话，模拟长度预算
        var perRun = Int.MAX_VALUE

        // 每个对话一次最多整理这么多轮，模拟每个对话的轮数上限
        var turnsPerRun = Int.MAX_VALUE

        // 进度写不进去：整理完对话还是待整理
        var stuck = false

        private fun item(id: Uuid, turns: Int) =
            PendingMemoryConversation(
                conversationId = id,
                memoryId = memoryIdOf[id] ?: memoryId,
                turns = turns,
                automatic = id !in manual,
                assistantId = assistantIdOf[id] ?: Uuid.NIL,
            )

        override suspend fun pendingOf(conversation: Conversation) =
            pending[conversation.id]?.let { item(conversation.id, it) }

        override suspend fun memoryIdsWithUpdates() =
            pending.map { (id, turns) -> item(id, turns).memoryId }.distinct()

        override suspend fun findPending(memoryId: String): List<PendingMemoryConversation> {
            val found = pending.map { (id, turns) -> item(id, turns) }.filter { it.memoryId == memoryId }
            scanGate?.await()
            return found
        }

        override suspend fun findPending(memoryId: String, sinceMs: Long, limit: Int): List<PendingMemoryConversation> =
            findPending(memoryId).take(limit)

        override suspend fun copyMarksToGlobal(assistantId: Uuid) {
            copiedMarksToGlobal += assistantId
        }

        override suspend fun markConsolidated(conversation: Conversation) {
            pending.remove(conversation.id)
        }

        override suspend fun consolidate(
            memoryId: String,
            conversationIds: Set<Uuid>,
            fullReview: Boolean,
        ): MemoryConsolidationRun? {
            calls += Call(conversationIds, fullReview)
            onCall?.invoke(calls.size)
            gate?.await()
            failure?.let { throw it }
            val batch = conversationIds.take(perRun)
            if (batch.isEmpty() && !fullReview) return null
            if (!stuck) {
                batch.forEach { id ->
                    val left = pending.getValue(id) - turnsPerRun
                    if (left > 0) pending[id] = left else pending.remove(id)
                }
            }
            return MemoryConsolidationRun(
                memoryId = memoryId,
                finishedAt = 0,
                fullReview = fullReview,
                changedPaths = listOf("/profile.md"),
                advancedConversations = if (stuck) emptySet() else batch.toSet(),
            )
        }
    }

    private val worker = FakeWorker()
    private var appVisible = true
    private var activeHolds = 0
    private var totalHolds = 0
    private var dreamConfig = MemoryDreamConfig(idleMinutes = 2, maxPendingTurns = 3)

    private fun TestScope.scheduler() = MemoryConsolidationScheduler(
        scope = backgroundScope,
        worker = worker,
        keepAlive = {
            activeHolds++
            totalHolds++
            AutoCloseable { activeHolds-- }
        },
        isAppVisible = { appVisible },
        config = { dreamConfig },
    )

    private fun MemoryConsolidationScheduler.finishTurn(conversation: Conversation, pendingTurns: Int) {
        worker.pending[conversation.id] = pendingTurns
        onTurnFinished(conversation)
    }

    @Test
    fun `turns in quick succession are consolidated once, after the chat goes idle`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 1)
        advanceTimeBy(1.minutes)
        scheduler.finishTurn(chat, pendingTurns = 2)
        advanceTimeBy(2.minutes - 1.seconds)
        assertTrue(worker.calls.isEmpty())
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)

        advanceTimeBy(2.seconds)

        assertEquals(listOf(setOf(chat.id)), worker.calls.map { it.conversationIds })
        assertFalse(worker.calls.single().fullReview)
        assertEquals(0, scheduler.statusOf(memoryId).first().pendingTurns)
    }

    @Test
    fun `reaching the turn limit consolidates without waiting`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 3)
        runCurrent()

        assertEquals(1, worker.calls.size)
    }

    @Test
    fun `leaving a conversation consolidates without waiting`() = runTest {
        val scheduler = scheduler()

        scheduler.onConversationLeft(otherChat.id)
        scheduler.finishTurn(chat, pendingTurns = 1)
        runCurrent()
        assertTrue(worker.calls.isEmpty())

        scheduler.onConversationLeft(chat.id)
        runCurrent()

        assertEquals(1, worker.calls.size)
        // 已经整理过，原来的定时器不该再触发一次
        advanceTimeBy(5.minutes)
        assertEquals(1, worker.calls.size)
    }

    @Test
    fun `the process is kept alive for as long as a run lasts`() = runTest {
        val scheduler = scheduler()
        worker.gate = CompletableDeferred()

        scheduler.finishTurn(chat, pendingTurns = 3)
        runCurrent()
        assertEquals(1, activeHolds)

        worker.gate!!.complete(Unit)
        runCurrent()
        assertEquals(0, activeHolds)
    }

    @Test
    fun `hiding the app consolidates pending turns after short debounce and cancels on quick return`() = runTest {
        val scheduler = scheduler()

        scheduler.onAppHidden()
        scheduler.finishTurn(chat, pendingTurns = 1)
        runCurrent()
        assertTrue(worker.calls.isEmpty())

        // Transient background switch (< 5s) followed by returning to foreground does not trigger run
        scheduler.onAppHidden()
        advanceTimeBy(3.seconds)
        scheduler.onAppShown()
        advanceTimeBy(5.seconds)
        assertTrue(worker.calls.isEmpty())

        // Sustained background switch (>= 5s) consolidates within Android 12+ FGS grace window
        scheduler.onAppHidden()
        advanceTimeBy(5.seconds + 100.milliseconds)

        assertEquals(1, worker.calls.size)
        assertEquals(0, activeHolds)
    }

    @Test
    fun `manual-only assistant turn in background does not acquire keepAlive hold`() = runTest {
        val scheduler = scheduler()
        appVisible = false
        worker.manual += chat.id

        worker.pending[chat.id] = 1
        scheduler.onTurnFinished(chat, allowAutoHold = false)
        runCurrent()

        assertEquals(0, totalHolds)
        assertEquals(1, scheduler.statusOf(memoryId).first().pendingTurns)
    }

    @Test
    fun `a turn that finishes while the app is hidden keeps the process alive until it is consolidated`() = runTest {
        val scheduler = scheduler()
        appVisible = false
        worker.gate = CompletableDeferred()

        scheduler.finishTurn(chat, pendingTurns = 1)
        // 还没查出有没有待整理的内容就先占住保活
        assertEquals(1, activeHolds)
        advanceTimeBy(2.minutes - 1.seconds)
        // 和在前台时一样等空闲，等的时候一直占着
        assertTrue(worker.calls.isEmpty())
        assertEquals(1, activeHolds)

        advanceTimeBy(2.seconds)
        assertEquals(1, worker.calls.size)
        assertTrue(activeHolds > 0)

        worker.gate!!.complete(Unit)
        runCurrent()
        assertEquals(0, activeHolds)
    }

    @Test
    fun `turns that finish in quick succession while the app is hidden are consolidated once`() = runTest {
        val scheduler = scheduler()
        appVisible = false

        scheduler.finishTurn(chat, pendingTurns = 1)
        advanceTimeBy(1.minutes)
        scheduler.finishTurn(chat, pendingTurns = 2)
        runCurrent()
        // 前一次的保活随被顶掉的定时器放开，中间没有断过
        assertEquals(1, activeHolds)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(1, worker.calls.size)
        assertEquals(0, activeHolds)
    }

    @Test
    fun `reaching the turn limit while the app is hidden consolidates without waiting`() = runTest {
        val scheduler = scheduler()
        appVisible = false

        scheduler.finishTurn(chat, pendingTurns = 3)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertEquals(0, activeHolds)
    }

    @Test
    fun `nothing is held once a hidden turn turns out to have nothing new`() = runTest {
        val scheduler = scheduler()
        appVisible = false

        scheduler.onTurnFinished(chat)
        runCurrent()

        assertTrue(worker.calls.isEmpty())
        assertEquals(1, totalHolds)
        assertEquals(0, activeHolds)
    }

    @Test
    fun `one run covers every pending conversation of the store`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 1)
        scheduler.finishTurn(otherChat, pendingTurns = 1)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(listOf(setOf(chat.id, otherChat.id)), worker.calls.map { it.conversationIds })
    }

    @Test
    fun `a failed run is reported, keeps the turns pending and is not retried on its own`() = runTest {
        val scheduler = scheduler()
        worker.failure = IllegalStateException("model unavailable")

        scheduler.finishTurn(chat, pendingTurns = 3)
        advanceTimeBy(10.minutes)

        assertEquals(1, worker.calls.size)
        val status = scheduler.statusOf(memoryId).first()
        assertEquals("model unavailable", status.lastRun?.error)
        assertEquals(3, status.pendingTurns)
        assertFalse(status.running)

        // 切走应用、离开对话也不会再试
        scheduler.onAppHidden()
        scheduler.onConversationLeft(chat.id)
        advanceTimeBy(6.seconds)
        assertEquals(1, worker.calls.size)

        // 下一轮对话结束时连同之前的一起重试
        worker.failure = null
        scheduler.finishTurn(chat, pendingTurns = 4)
        runCurrent()
        assertEquals(2, worker.calls.size)
        assertNull(scheduler.statusOf(memoryId).first().lastRun?.error)
    }

    @Test
    fun `turns that finish during a run are consolidated in a later run`() = runTest {
        val scheduler = scheduler()
        worker.gate = CompletableDeferred()

        scheduler.finishTurn(chat, pendingTurns = 3)
        runCurrent()
        assertTrue(scheduler.statusOf(memoryId).first().running)

        worker.pending[otherChat.id] = 1
        worker.gate!!.complete(Unit)
        runCurrent()
        assertFalse(scheduler.statusOf(memoryId).first().running)
        assertEquals(1, scheduler.statusOf(memoryId).first().pendingTurns)

        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(listOf(setOf(chat.id), setOf(otherChat.id)), worker.calls.map { it.conversationIds })
    }

    @Test
    fun `a turn that finishes while the store is being rescanned is not lost`() = runTest {
        val scheduler = scheduler()
        worker.scanGate = CompletableDeferred()

        scheduler.finishTurn(chat, pendingTurns = 3)
        runCurrent()
        // 整理完了，正在重新查数据库；这时另一个对话的一轮结束了，查询结果里没有它
        assertEquals(1, worker.calls.size)
        scheduler.finishTurn(otherChat, pendingTurns = 1)
        runCurrent()

        worker.scanGate!!.complete(Unit)
        runCurrent()
        assertEquals(1, scheduler.statusOf(memoryId).first().pendingTurns)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(listOf(setOf(chat.id), setOf(otherChat.id)), worker.calls.map { it.conversationIds })
    }

    @Test
    fun `tapping organize again while it is starting does not queue a second review`() = runTest {
        val scheduler = scheduler()
        worker.scanGate = CompletableDeferred()

        scheduler.organize(memoryId)
        runCurrent()
        assertTrue(scheduler.statusOf(memoryId).first().running)
        scheduler.organize(memoryId)

        worker.scanGate!!.complete(Unit)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertFalse(scheduler.statusOf(memoryId).first().running)
    }

    @Test
    fun `organizing the store reviews it even when no conversation is pending`() = runTest {
        val scheduler = scheduler()

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertTrue(worker.calls.single().fullReview)
        assertTrue(worker.calls.single().conversationIds.isEmpty())
    }

    @Test
    fun `pending conversations found at startup are consolidated after the idle delay`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 2

        scheduler.resumePending()
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(listOf(setOf(chat.id)), worker.calls.map { it.conversationIds })
    }

    @Test
    fun `startup resumes every memory store that has pending conversations`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 2
        worker.pending[otherChat.id] = 1
        worker.memoryIdOf[otherChat.id] = "other memory"

        scheduler.resumePending()
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)
        assertEquals(1, scheduler.statusOf("other memory").first().pendingTurns)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(setOf(setOf(chat.id), setOf(otherChat.id)), worker.calls.map { it.conversationIds }.toSet())
    }

    @Test
    fun `turns of an assistant without auto consolidation wait for a manual run`() = runTest {
        val scheduler = scheduler()
        worker.manual += chat.id

        scheduler.finishTurn(chat, pendingTurns = 3)
        runCurrent()
        scheduler.onConversationLeft(chat.id)
        scheduler.onAppHidden()
        advanceTimeBy(10.minutes)
        assertTrue(worker.calls.isEmpty())
        assertEquals(3, scheduler.statusOf(memoryId).first().pendingTurns)

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(listOf(setOf(chat.id)), worker.calls.map { it.conversationIds })
        assertTrue(worker.calls.single().fullReview)
    }

    @Test
    fun `an automatic run of a shared store leaves out conversations without auto consolidation`() = runTest {
        val scheduler = scheduler()
        worker.manual += otherChat.id

        scheduler.finishTurn(otherChat, pendingTurns = 1)
        scheduler.finishTurn(chat, pendingTurns = 1)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(listOf(setOf(chat.id)), worker.calls.map { it.conversationIds })
        assertEquals(1, scheduler.statusOf(memoryId).first().pendingTurns)
        // 整理完重新查数据库时找到的也只是它，不会再排一次自动整理
        advanceTimeBy(10.minutes)
        assertEquals(1, worker.calls.size)
    }

    @Test
    fun `startup does not schedule stores whose pending conversations are all manual`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 2
        worker.manual += chat.id

        scheduler.resumePending()
        advanceTimeBy(10.minutes)

        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)
        assertTrue(worker.calls.isEmpty())
    }

    @Test
    fun `organizing keeps going until every pending conversation is consolidated`() = runTest {
        val scheduler = scheduler()
        val third = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        listOf(chat, otherChat, third).forEach {
            worker.pending[it.id] = 1
            worker.manual += it.id
        }
        worker.perRun = 1

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(3, worker.calls.size)
        // 只有第一批顺带清理整个记忆库
        assertEquals(listOf(true, false, false), worker.calls.map { it.fullReview })
        val status = scheduler.statusOf(memoryId).first()
        assertEquals(0, status.pendingTurns)
        assertFalse(status.running)
        // 之后也不会再自动整理
        advanceTimeBy(10.minutes)
        assertEquals(3, worker.calls.size)
    }

    @Test
    fun `organizing a long backlog keeps going for as long as it makes progress`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 241
        worker.manual += chat.id
        worker.turnsPerRun = 12

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(21, worker.calls.size)
        assertEquals(0, scheduler.statusOf(memoryId).first().pendingTurns)
    }

    @Test
    fun `organizing stops once a batch makes no progress`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 1
        worker.pending[otherChat.id] = 1
        worker.manual += chat.id
        worker.stuck = true

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertFalse(scheduler.statusOf(memoryId).first().running)
    }

    @Test
    fun `a failed batch stops organizing`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 1
        worker.pending[otherChat.id] = 1
        worker.perRun = 1
        worker.failure = IllegalStateException("model unavailable")

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertEquals("model unavailable", scheduler.statusOf(memoryId).first().lastRun?.error)
    }

    @Test
    fun `with automatic dreaming off turns only wait for a manual run`() = runTest {
        dreamConfig = dreamConfig.copy(autoDream = false)
        val scheduler = scheduler()
        appVisible = false

        scheduler.finishTurn(chat, pendingTurns = 5)
        runCurrent()
        scheduler.onConversationLeft(chat.id)
        scheduler.onAppHidden()
        advanceTimeBy(10.minutes)

        assertTrue(worker.calls.isEmpty())
        // 应用在后台也不必为一次不会发生的整理占着进程
        assertEquals(0, totalHolds)
        assertEquals(5, scheduler.statusOf(memoryId).first().pendingTurns)

        scheduler.organize(memoryId)
        runCurrent()
        assertEquals(listOf(setOf(chat.id)), worker.calls.map { it.conversationIds })
    }

    @Test
    fun `turning automatic dreaming off stops a timer that is already waiting`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 1)
        runCurrent()
        dreamConfig = dreamConfig.copy(autoDream = false)
        advanceTimeBy(5.minutes)

        assertTrue(worker.calls.isEmpty())
        assertEquals(1, scheduler.statusOf(memoryId).first().pendingTurns)
    }

    @Test
    fun `the idle delay and the turn limit come from the latest settings`() = runTest {
        dreamConfig = dreamConfig.copy(idleMinutes = 5, maxPendingTurns = 10)
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 3)
        advanceTimeBy(5.minutes - 1.seconds)
        assertTrue(worker.calls.isEmpty())
        advanceTimeBy(2.seconds)
        assertEquals(1, worker.calls.size)

        dreamConfig = dreamConfig.copy(maxPendingTurns = 2)
        scheduler.finishTurn(otherChat, pendingTurns = 2)
        runCurrent()
        assertEquals(2, worker.calls.size)
    }

    @Test
    fun `leaving a chat and hiding the app can be turned off separately`() = runTest {
        dreamConfig = dreamConfig.copy(dreamOnLeave = false, dreamOnBackground = false)
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 1)
        runCurrent()
        scheduler.onConversationLeft(chat.id)
        scheduler.onAppHidden()
        advanceTimeBy(6.seconds)
        assertTrue(worker.calls.isEmpty())

        // 空闲计时照常
        advanceTimeBy(2.minutes)
        assertEquals(1, worker.calls.size)
    }

    @Test
    fun `startup counts pending turns without scheduling when catching up is off`() = runTest {
        dreamConfig = dreamConfig.copy(catchUpOnStartup = false)
        worker.pending[chat.id] = 2
        val scheduler = scheduler()

        scheduler.resumePending()
        advanceTimeBy(10.minutes)

        assertTrue(worker.calls.isEmpty())
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)
    }

    @Test
    fun `switching assistant memory scope updates pending counts without starting an automatic timer`() = runTest {
        val scheduler = scheduler()
        worker.assistantIdOf[chat.id] = chat.assistantId
        scheduler.finishTurn(chat, pendingTurns = 2)
        runCurrent()
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)

        // Move chat to __global__
        worker.memoryIdOf[chat.id] = "__global__"
        scheduler.onAssistantMemoryScopeChanged(chat.assistantId, memoryId, "__global__")
        runCurrent()

        assertEquals(0, scheduler.statusOf(memoryId).first().pendingTurns)
        assertEquals(2, scheduler.statusOf("__global__").first().pendingTurns)
        // Waiting past idleDelay must NOT auto-run __global__ purely from toggling the switch
        advanceTimeBy(10.minutes)
        assertTrue(worker.calls.isEmpty())
    }

    @Test
    fun `cancelling a running dream stops it cleanly without marking failure`() = runTest {
        val scheduler = scheduler()
        worker.gate = CompletableDeferred()
        worker.pending[chat.id] = 2

        scheduler.organize(memoryId)
        runCurrent()
        assertTrue(scheduler.statusOf(memoryId).first().running)
        assertEquals(1, activeHolds)

        scheduler.cancel(memoryId)
        runCurrent()

        val status = scheduler.statusOf(memoryId).first()
        assertFalse(status.running)
        assertNull(status.lastRun?.error)
        assertEquals(0, activeHolds)
        assertEquals(2, worker.pending[chat.id])
    }

    @Test
    fun `backfill consolidates at most the requested cap without full review`() = runTest {
        val scheduler = scheduler()
        val third = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        listOf(chat, otherChat, third).forEach { worker.pending[it.id] = 1 }
        worker.perRun = 1

        scheduler.backfill(memoryId, sinceMs = 0L, maxConversations = 2)
        runCurrent()

        assertEquals(2, worker.calls.size)
        assertTrue(worker.calls.none { it.fullReview })
        assertFalse(scheduler.statusOf(memoryId).first().running)
    }

    @Test
    fun `syncMarksToGlobal delegates to worker and refreshes global pending count`() = runTest {
        val scheduler = scheduler()
        val aId = chat.assistantId
        worker.assistantIdOf[chat.id] = aId
        worker.memoryIdOf[chat.id] = "__global__"
        scheduler.finishTurn(chat, pendingTurns = 2)
        runCurrent()
        assertEquals(2, scheduler.statusOf("__global__").first().pendingTurns)

        // Simulate worker copyMarks clearing pending for this assistant
        worker.pending.remove(chat.id)
        scheduler.syncMarksToGlobal(aId)

        assertEquals(listOf(aId), worker.copiedMarksToGlobal)
        assertEquals(0, scheduler.statusOf("__global__").first().pendingTurns)
    }

    @Test
    fun `补-10 cancelling active run must not allow queued automatic run to restart uncancelably`() = runTest {
        val scheduler = scheduler()
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        worker.onCall = { callNumber ->
            if (callNumber == 1) firstGate.await() else secondGate.await()
        }

        // Start job1 (auto run triggered by reaching turn threshold).
        scheduler.finishTurn(chat, pendingTurns = 3)
        runCurrent()
        assertEquals(1, worker.calls.size)
        assertTrue(scheduler.statusOf(memoryId).first().running)

        // While job1 is active, trigger a second automatic run (e.g. another conversation hits threshold).
        scheduler.finishTurn(otherChat, pendingTurns = 3)
        runCurrent()
        assertEquals(1, worker.calls.size)

        // User taps Stop -> cancel(memoryId).
        scheduler.cancel(memoryId)
        runCurrent()

        // No second LLM consolidation must launch after cancel, and scheduler must stay idle.
        assertEquals("Queued auto-run launched a new consolidation after cancel()", 1, worker.calls.size)
        assertFalse("Scheduler must be idle after cancel()", scheduler.statusOf(memoryId).first().running)
        assertEquals("Keep-alive hold leaked after cancel()", 0, activeHolds)
    }

    @Test
    fun `补-17 cancelling backfill between batches must preserve unconsolidated memory pending and update pendingTurns`() = runTest {
        val scheduler = scheduler()
        val third = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        scheduler.finishTurn(chat, pendingTurns = 1)
        scheduler.finishTurn(otherChat, pendingTurns = 1)
        scheduler.finishTurn(third, pendingTurns = 1)
        runCurrent()
        assertEquals(3, scheduler.statusOf(memoryId).first().pendingTurns)

        worker.perRun = 1
        val secondBatchGate = CompletableDeferred<Unit>()
        worker.onCall = { callNumber ->
            if (callNumber == 2) secondBatchGate.await()
        }

        scheduler.backfill(memoryId, sinceMs = 0L, maxConversations = 3)
        runCurrent()
        // Batch 1 finished (1 conversation advanced), batch 2 is now suspended on gate.
        assertEquals(2, worker.calls.size)

        // Cancel backfill while batch 2 is running.
        scheduler.cancel(memoryId)
        runCurrent()

        // pendingTurns must reflect remaining 2 conversations, not stale 3.
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)

        // Remaining conversations must still be present in memory pending so leaving triggers auto-consolidation.
        worker.onCall = null
        worker.perRun = Int.MAX_VALUE
        scheduler.onConversationLeft(otherChat.id)
        runCurrent()
        assertEquals(
            "Unconsolidated conversations were wiped from memory pending during cancelled backfill",
            3,
            worker.calls.size,
        )
        assertEquals(setOf(otherChat.id, third.id), worker.calls.last().conversationIds)
    }

    @Test
    fun `补-10 cancel invalidates earlier in-flight onTurnFinished trigger while allowing new turns after cancel`() = runTest {
        val scheduler = scheduler()
        val pendingGate = CompletableDeferred<Unit>()
        val gatedWorker = object : MemoryConsolidationWorker by worker {
            override suspend fun pendingOf(conversation: Conversation): PendingMemoryConversation? {
                if (conversation.id == chat.id) pendingGate.await()
                return worker.pendingOf(conversation)
            }
        }
        val gatedScheduler = MemoryConsolidationScheduler(
            scope = backgroundScope,
            worker = gatedWorker,
            isAppVisible = { appVisible },
            config = { dreamConfig },
        )

        worker.pending[chat.id] = 3
        gatedScheduler.onTurnFinished(chat)
        runCurrent()
        // User taps cancel while onTurnFinished's pendingOf() lookup is still in flight.
        gatedScheduler.cancel(memoryId)
        pendingGate.complete(Unit)
        runCurrent()

        // Pending count is still recorded, but the pre-cancel trigger must NOT launch consolidation.
        assertEquals(0, worker.calls.size)
        assertEquals(3, gatedScheduler.statusOf(memoryId).first().pendingTurns)

        // A genuinely new turn AFTER cancel must trigger consolidation normally.
        worker.pending[otherChat.id] = 3
        gatedScheduler.onTurnFinished(otherChat)
        runCurrent()
        assertEquals(1, worker.calls.size)
        assertEquals(0, gatedScheduler.statusOf(memoryId).first().pendingTurns)
    }

    @Test
    fun `补-17 cancelling backfill mid-conversation preserves remaining turns of a partially advanced conversation`() = runTest {
        dreamConfig = dreamConfig.copy(autoDream = false)
        val scheduler = scheduler()
        scheduler.finishTurn(chat, pendingTurns = 20)
        runCurrent()
        assertEquals(20, scheduler.statusOf(memoryId).first().pendingTurns)

        worker.turnsPerRun = 12
        val secondBatchGate = CompletableDeferred<Unit>()
        worker.onCall = { callNumber ->
            if (callNumber == 2) secondBatchGate.await()
        }

        scheduler.backfill(memoryId, sinceMs = 0L, maxConversations = 5)
        runCurrent()
        assertEquals(2, worker.calls.size)

        scheduler.cancel(memoryId)
        runCurrent()

        // 20 - 12 = 8 turns must still be tracked in pendingTurns and memory pending.
        assertEquals(8, scheduler.statusOf(memoryId).first().pendingTurns)
        dreamConfig = dreamConfig.copy(autoDream = true)
        worker.onCall = null
        worker.turnsPerRun = Int.MAX_VALUE
        scheduler.onConversationLeft(chat.id)
        runCurrent()
        assertEquals(3, worker.calls.size)
        assertEquals(0, scheduler.statusOf(memoryId).first().pendingTurns)
    }
}
