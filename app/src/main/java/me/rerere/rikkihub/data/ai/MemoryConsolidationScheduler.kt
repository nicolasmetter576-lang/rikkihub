package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.MemoryConflictStrategy
import me.rerere.rikkihub.data.repository.MemoryMigrationOutcome
import me.rerere.rikkihub.data.repository.MemoryMigrationResult
import me.rerere.rikkihub.data.repository.MemoryRepository
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/** 一个对话里还没整理进记忆库 [memoryId] 的轮数 */
data class PendingMemoryConversation(
    val conversationId: Uuid,
    val memoryId: String,
    val turns: Int,
    /**
     * 助手是否开着自动整理；关着时只记下待整理的轮数，等用户手动整理。
     * 是记下时的设置，改了开关要等下次查到这个对话才更新
     */
    val automatic: Boolean = true,
    val assistantId: Uuid = Uuid.NIL,
)

/** 一次整理的结果 */
data class MemoryConsolidationRun(
    val memoryId: String,
    val finishedAt: Long,
    /** 是否顺带清理了整个记忆库 */
    val fullReview: Boolean,
    val changedPaths: List<String> = emptyList(),
    val deletedPaths: List<String> = emptyList(),
    /** [changedPaths] 里各个文件在界面上显示的标题 */
    val titles: Map<String, String> = emptyMap(),
    /** 整理进度推进了的对话；为空说明这次没有推进任何对话 */
    val advancedConversations: Set<Uuid> = emptySet(),
    /** 这次整理花了多久，由调度器填 */
    val duration: Duration = Duration.ZERO,
    val error: String? = null,
) {
    val hasChanges: Boolean get() = changedPaths.isNotEmpty() || deletedPaths.isNotEmpty()
}

/** 手动整理分了几批时合成一次结果：后一批的改动覆盖前一批，失败时保留失败信息 */
internal operator fun MemoryConsolidationRun.plus(next: MemoryConsolidationRun): MemoryConsolidationRun {
    val deleted = (deletedPaths - next.changedPaths.toSet() + next.deletedPaths).distinct()
    return next.copy(
        fullReview = fullReview || next.fullReview,
        changedPaths = (changedPaths + next.changedPaths).distinct() - next.deletedPaths.toSet(),
        deletedPaths = deleted,
        titles = (titles + next.titles) - deleted.toSet(),
        advancedConversations = advancedConversations + next.advancedConversations,
        duration = duration + next.duration,
    )
}

data class MemoryConsolidationStatus(
    val pendingTurns: Int = 0,
    val running: Boolean = false,
    val lastRun: MemoryConsolidationRun? = null,
)

/** 调度器依赖的整理能力，由 [MemoryConsolidator] 实现 */
interface MemoryConsolidationWorker {
    /** 将 DB46 → DB47 迁移留下的哨兵进度行按最新设置对账，常规情况下无开销 */
    suspend fun reconcileLegacyMarks() = Unit

    /** [conversation] 里还没整理的轮次；助手没开记忆或没有新的轮次时返回 null，没开自动整理也照样返回 */
    suspend fun pendingOf(conversation: Conversation): PendingMemoryConversation?

    /** 可能有对话没整理完的记忆库。只按更新时间粗筛，不保证真有新的轮次 */
    suspend fun memoryIdsWithUpdates(): List<String>

    /**
     * 从数据库里找出记忆库 [memoryId] 下还有轮次没整理的对话。
     * 开着和关了自动整理的助手各自最多返回一次整理能处理的数量
     */
    suspend fun findPending(memoryId: String): List<PendingMemoryConversation>

    /** 指定起始时间与数量上限查找待整理对话，用于手动回溯补整理 */
    suspend fun findPending(
        memoryId: String,
        sinceMs: Long,
        limit: Int,
    ): List<PendingMemoryConversation> = findPending(memoryId)

    /** 粗略统计 [sinceMs] 之后仍未整理进 [memoryId] 的候选对话数（不读消息正文） */
    suspend fun countPendingConversations(memoryId: String, sinceMs: Long): Int = 0

    /** 将 [assistantId] 私有库的整理进度同步复制到全局库 */
    suspend fun copyMarksToGlobal(assistantId: Uuid) = Unit

    /** 把 [conversation] 现有的内容都算作整理过，只有之后新增的轮次才会被整理 */
    suspend fun markConsolidated(conversation: Conversation)

    /**
     * 整理 [conversationIds] 里新增的轮次，[fullReview] 时再把整个记忆库清理一遍。
     * 没有可做的事时返回 null，失败时抛出。
     */
    suspend fun consolidate(
        memoryId: String,
        conversationIds: Set<Uuid>,
        fullReview: Boolean,
    ): MemoryConsolidationRun?
}

/** 整理期间让进程不被系统冻结或回收；拿不到时返回的句柄什么都不做，整理照常进行 */
fun interface MemoryDreamKeepAlive {
    fun acquire(): AutoCloseable
}

/**
 * 决定什么时候整理记忆：对话空闲一段时间后、攒够轮数时、用户离开对话或切走应用时，或者用户手动触发。
 * 助手关了自动整理、或做梦设置里关了自动做梦时，对话只在用户手动触发时整理。
 * 空闲时长、轮数和各个触发时机都来自 [config]，每次用到时读最新值。
 *
 * 整理以记忆库为单位，一次覆盖这个记忆库下所有有新内容的对话；同一个记忆库同一时间只跑一次。
 */
class MemoryConsolidationScheduler(
    private val scope: CoroutineScope,
    private val worker: MemoryConsolidationWorker,
    private val keepAlive: MemoryDreamKeepAlive = MemoryDreamKeepAlive { AutoCloseable {} },
    // 应用是否有界面在前台
    private val isAppVisible: () -> Boolean = { true },
    private val config: () -> MemoryDreamConfig = { MemoryDreamConfig() },
) {
    private data class PendingSlot(
        val item: PendingMemoryConversation,
        val revision: Long,
    )

    private class SingleCloseHold(private val delegate: AutoCloseable) : AutoCloseable {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) delegate.close()
        }
    }

    private val lock = Any()
    private val seqCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val pendingRevisionCounter = java.util.concurrent.atomic.AtomicLong(0L)

    // memoryId -> (conversationId -> 待整理的对话及其版本号)
    private val pending = mutableMapOf<String, MutableMap<Uuid, PendingSlot>>()
    private val timers = mutableMapOf<String, Job>()
    private val activeJobs = mutableMapOf<String, Job>()
    private val cancelSeq = mutableMapOf<String, Long>()
    private val runLocks = mutableMapOf<String, Mutex>()
    private var backgroundFlushJob: Job? = null

    // 上次整理失败、之后还没有新轮次的记忆库
    private val failed = mutableSetOf<String>()

    private val status = MutableStateFlow<Map<String, MemoryConsolidationStatus>>(emptyMap())

    fun statusOf(memoryId: String): Flow<MemoryConsolidationStatus> =
        status.map { it[memoryId] ?: MemoryConsolidationStatus() }.distinctUntilChanged()

    fun isRunning(memoryId: String): Boolean = status.value[memoryId]?.running == true

    fun isAnyRunning(): Boolean = status.value.values.any { it.running }

    /** 一轮对话结束：空闲一段时间后整理，攒够轮数就不再等 */
    fun onTurnFinished(conversation: Conversation, allowAutoHold: Boolean = true) {
        val eventSeq = seqCounter.incrementAndGet()
        // 应用不在前台时，聊天生成的前台服务一释放进程就可能被冻结，空闲计时走不完。
        // 所以趁它还在先把保活占住，一直占到这次整理结束；关了自动做梦或助手未开自动整理就不用占
        val hold = if (!allowAutoHold || isAppVisible() || !config().autoDream) {
            null
        } else {
            SingleCloseHold(keepAlive.acquire())
        }
        val handedOver = java.util.concurrent.atomic.AtomicBoolean(false)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val item = worker.pendingOf(conversation) ?: return@launch
                markPending(item)
                val cfg = config()
                if (!item.automatic || !cfg.autoDream) return@launch
                val cancelledSinceEvent = synchronized(lock) { (cancelSeq[item.memoryId] ?: 0L) > eventSeq }
                if (cancelledSinceEvent) return@launch
                if (item.turns >= cfg.effectiveMaxPendingTurns) {
                    if (launchAutoRun(item.memoryId, expectedCancelSeq = eventSeq, handoffHold = hold)) {
                        handedOver.set(true)
                    }
                } else {
                    if (restartTimer(item.memoryId, hold, expectedSeq = eventSeq)) {
                        handedOver.set(true)
                    }
                }
            } finally {
                if (!handedOver.get()) hold?.close()
            }
        }
        if (hold != null) {
            job.invokeOnCompletion {
                if (!handedOver.get()) hold.close()
            }
        }
        job.start()
    }

    /** 与分支一起落库。传创建时的 [fork]，复制的轮次由原对话负责整理。 */
    suspend fun onConversationForked(fork: Conversation) {
        worker.markConsolidated(fork)
    }

    /** 应用被切到后台：短防抖过滤瞬时切应用/弹窗，确认为持续退后台后立即开始整理（落在系统 15s FGS 宽限期内） */
    fun onAppHidden() {
        if (!config().let { it.autoDream && it.dreamOnBackground }) return
        val eventSeq = seqCounter.incrementAndGet()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delay(BACKGROUND_DEBOUNCE_MS)
            val self = currentCoroutineContext().job
            synchronized(lock) { if (backgroundFlushJob === self) backgroundFlushJob = null }
            if (!config().let { it.autoDream && it.dreamOnBackground }) return@launch
            val targets = synchronized(lock) {
                pending.filterValues { it.hasAutomaticSlots() }.keys.toList()
            }
            targets.forEach { memoryId ->
                launchAutoRun(memoryId, expectedCancelSeq = eventSeq)
            }
        }
        val old = synchronized(lock) {
            backgroundFlushJob.also { backgroundFlushJob = job }
        }
        old?.cancel()
        job.start()
    }

    /** 应用回到前台：取消尚未到期的退后台瞬时防抖 */
    fun onAppShown() {
        synchronized(lock) { backgroundFlushJob?.also { backgroundFlushJob = null } }?.cancel()
    }

    /** 用户离开了对话，不会马上再有新消息，不用等到空闲 */
    fun onConversationLeft(conversationId: Uuid) {
        if (!config().let { it.autoDream && it.dreamOnLeave }) return
        val eventSeq = seqCounter.incrementAndGet()
        val memoryId = synchronized(lock) {
            pending.entries.firstOrNull { it.value[conversationId]?.item?.automatic == true }?.key
        } ?: return
        launchAutoRun(memoryId, expectedCancelSeq = eventSeq)
    }

    /**
     * 应用启动时补上进程被杀前没来得及整理的对话。
     * 关了启动时补整理也照样查一遍，记忆页才显示得出待整理的轮数，只是不排定时器
     */
    suspend fun resumePending() {
        worker.reconcileLegacyMarks()
        // 每个记忆库各查各的：一起查再截断的话，对话少的记忆库会被对话多的挤掉
        worker.memoryIdsWithUpdates().forEach { memoryId ->
            val automatic = mergePending(memoryId, worker.findPending(memoryId))
            if (automatic && config().let { it.autoDream && it.catchUpOnStartup }) restartTimer(memoryId)
        }
    }

    /**
     * 助手切换「全局记忆」开关后同步更新内存待整理状态：
     * - 从旧记忆库移除该助手的过期缓存；
     * - 扫描新记忆库刷新待整理轮数供界面展示，但不立即启动自动计时器（避免误触开关烧 Token）。
     */
    fun onAssistantMemoryScopeChanged(assistantId: Uuid, oldMemoryId: String, newMemoryId: String) {
        if (oldMemoryId == newMemoryId) return
        synchronized(lock) {
            val filtered = pending[oldMemoryId].orEmpty()
                .filterValues { it.item.assistantId != assistantId }
                .toMutableMap()
            pending[oldMemoryId] = filtered
            publishPendingTurnsLocked(oldMemoryId)
        }
        scope.launch {
            runCatching {
                mergePending(newMemoryId, worker.findPending(newMemoryId))
            }
        }
    }

    /** 迁移私有记忆到全局后，按用户勾选同步该助手已整理的进度水位并刷新全局待整理轮数 */
    suspend fun syncMarksToGlobal(assistantId: Uuid) {
        worker.copyMarksToGlobal(assistantId)
        val refreshed = worker.findPending(MemoryRepository.GLOBAL_MEMORY_ID)
        synchronized(lock) {
            val map = pending.getOrPut(MemoryRepository.GLOBAL_MEMORY_ID) { mutableMapOf() }
            map.entries.removeAll { it.value.item.assistantId == assistantId }
            refreshed.forEach { item ->
                map[item.conversationId] = PendingSlot(item, pendingRevisionCounter.incrementAndGet())
            }
            publishPendingTurnsLocked(MemoryRepository.GLOBAL_MEMORY_ID)
        }
    }

    suspend fun countBackfillCandidates(memoryId: String, sinceMs: Long): Int =
        worker.countPendingConversations(memoryId, sinceMs)

    /** 停止 [memoryId] 正在进行的做梦或回溯整理，未完成批次不会推进进度 */
    fun cancel(memoryId: String) {
        val (oldTimer, oldActive) = synchronized(lock) {
            cancelSeq[memoryId] = seqCounter.incrementAndGet()
            timers.remove(memoryId) to activeJobs[memoryId]
        }
        oldTimer?.cancel()
        oldActive?.cancel()
    }

    /** 用户手动整理整个记忆库：先处理所有待整理的对话，再把记忆库清理一遍 */
    fun organize(memoryId: String) {
        var oldTimer: Job? = null
        val job = synchronized(lock) {
            if (isSlotBusyLocked(memoryId) || status.value[memoryId]?.running == true) return
            val runSeq = cancelSeq[memoryId] ?: 0L
            oldTimer = timers.remove(memoryId)
            updateStatus(memoryId) { it.copy(running = true) }
            scope.launch(start = CoroutineStart.LAZY) {
                // 进程重启后内存里的待整理列表可能是空的，把数据库里的也算上
                mergePending(memoryId, worker.findPending(memoryId))
                run(memoryId, manual = true, expectedCancelSeq = runSeq)
            }.also { created ->
                activeJobs[memoryId] = created
                created.invokeOnCompletion {
                    synchronized(lock) {
                        if (activeJobs[memoryId] === created) {
                            activeJobs.remove(memoryId)
                            updateStatus(memoryId) { it.copy(running = false) }
                        }
                    }
                }
            }
        }
        oldTimer?.cancel()
        job.start()
    }

    /**
     * 有界回溯补整理：扫描 [sinceMs] 之后最多 [maxConversations] 个未整理进 [memoryId] 的对话，
     * 仅整理这批对话（不做全库删除清理），可随时经 [cancel] 停止。
     */
    fun backfill(
        memoryId: String,
        sinceMs: Long,
        maxConversations: Int = MAX_BACKFILL_CONVERSATIONS,
    ) {
        var oldTimer: Job? = null
        val job = synchronized(lock) {
            if (isSlotBusyLocked(memoryId) || status.value[memoryId]?.running == true) return
            val runSeq = cancelSeq[memoryId] ?: 0L
            oldTimer = timers.remove(memoryId)
            updateStatus(memoryId) { it.copy(running = true) }
            scope.launch(start = CoroutineStart.LAZY) {
                val candidates = worker.findPending(memoryId, sinceMs = sinceMs, limit = maxConversations)
                    .take(maxConversations)
                if (candidates.isNotEmpty()) {
                    mergePending(memoryId, candidates)
                }
                runBackfill(
                    memoryId = memoryId,
                    initialCandidates = candidates,
                    sinceMs = sinceMs,
                    maxConversations = maxConversations,
                    expectedCancelSeq = runSeq,
                )
            }.also { created ->
                activeJobs[memoryId] = created
                created.invokeOnCompletion {
                    synchronized(lock) {
                        if (activeJobs[memoryId] === created) {
                            activeJobs.remove(memoryId)
                            updateStatus(memoryId) { it.copy(running = false) }
                        }
                    }
                }
            }
        }
        oldTimer?.cancel()
        job.start()
    }

    private fun launchAutoRun(
        memoryId: String,
        expectedCancelSeq: Long,
        handoffHold: SingleCloseHold? = null,
    ): Boolean {
        var oldTimer: Job? = null
        val job = synchronized(lock) {
            if ((cancelSeq[memoryId] ?: 0L) > expectedCancelSeq) return false
            if (!config().autoDream) return false
            if (memoryId in failed) return false
            if (pendingOfLocked(memoryId, manual = false).isEmpty()) return false
            if (isSlotBusyLocked(memoryId) || status.value[memoryId]?.running == true) return false

            val runSeq = cancelSeq[memoryId] ?: 0L
            oldTimer = timers.remove(memoryId)
            updateStatus(memoryId) { it.copy(running = true) }
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    run(memoryId, manual = false, expectedCancelSeq = runSeq)
                } finally {
                    handoffHold?.close()
                }
            }.also { created ->
                activeJobs[memoryId] = created
                created.invokeOnCompletion {
                    handoffHold?.close()
                    synchronized(lock) {
                        if (activeJobs[memoryId] === created) {
                            activeJobs.remove(memoryId)
                            updateStatus(memoryId) { it.copy(running = false) }
                        }
                    }
                }
            }
        }
        oldTimer?.cancel()
        job.start()
        return true
    }

    private suspend fun runBackfill(
        memoryId: String,
        initialCandidates: List<PendingMemoryConversation>,
        sinceMs: Long,
        maxConversations: Int,
        expectedCancelSeq: Long,
    ): MemoryConsolidationRun? = synchronized(lock) { runLocks.getOrPut(memoryId) { Mutex() } }.withLock {
        if (initialCandidates.isEmpty()) {
            updateStatus(memoryId) { it.copy(running = false) }
            return null
        }
        updateStatus(memoryId) { it.copy(running = true) }
        var run: MemoryConsolidationRun? = null
        var hadError = false
        var madeProgress = false
        val hold = keepAlive.acquire()
        try {
            val remainingTurns = initialCandidates.associate { it.conversationId to it.turns }.toMutableMap()
            while (remainingTurns.isNotEmpty()) {
                val batchIds = remainingTurns.keys.toSet()
                val beforeRevisions = synchronized(lock) {
                    batchIds.associateWith { pending[memoryId]?.get(it)?.revision }
                }
                val pass = runOnce(memoryId, batchIds, fullReview = false, beforeRevisions = beforeRevisions)
                if (pass != null) run = run?.let { it + pass } ?: pass
                if (pass?.error != null) {
                    hadError = true
                    break
                }
                val advanced = pass?.advancedConversations.orEmpty()
                if (advanced.isEmpty()) break
                madeProgress = true

                // Reconcile advanced conversations against the same bounded backfill window so partially-advanced
                // multi-batch conversations (e.g. 20 turns -> 8 remaining) stay tracked in pending & pendingTurns.
                val refreshedById = worker.findPending(memoryId, sinceMs = sinceMs, limit = maxConversations)
                    .associateBy { it.conversationId }
                synchronized(lock) {
                    val map = pending.getOrPut(memoryId) { mutableMapOf() }
                    for (id in advanced) {
                        val latest = refreshedById[id]
                        val prevTurns = remainingTurns[id]
                        if (latest != null) {
                            val currentSlot = map[id]
                            if (currentSlot == null || currentSlot.revision == beforeRevisions[id]) {
                                map[id] = PendingSlot(latest, pendingRevisionCounter.incrementAndGet())
                            }
                            if (prevTurns != null && latest.turns < prevTurns) {
                                remainingTurns[id] = latest.turns
                            } else {
                                remainingTurns.remove(id)
                            }
                        } else {
                            if (map[id]?.revision == beforeRevisions[id]) {
                                map.remove(id)
                            }
                            remainingTurns.remove(id)
                        }
                    }
                    publishPendingTurnsLocked(memoryId)
                }
            }
            val automaticLeft = mergePending(memoryId, worker.findPending(memoryId))
            val notCancelled = synchronized(lock) { (cancelSeq[memoryId] ?: 0L) == expectedCancelSeq }
            if (notCancelled && !hadError && madeProgress && automaticLeft && config().autoDream) {
                restartTimer(memoryId, expectedSeq = expectedCancelSeq)
            }
        } finally {
            hold.close()
            updateStatus(memoryId) { it.copy(running = false, lastRun = run ?: it.lastRun) }
        }
        run
    }

    /**
     * 整理这个记忆库下所有待整理的对话。
     *
     * [manual] 时先顺带清理整个记忆库，关了自动整理的助手的对话也算上；一次处理不完就接着整理，直到处理完。
     * 自动整理一次只处理一批，剩下的交给定时器。
     */
    private suspend fun run(
        memoryId: String,
        manual: Boolean,
        expectedCancelSeq: Long,
    ): MemoryConsolidationRun? = synchronized(lock) { runLocks.getOrPut(memoryId) { Mutex() } }.withLock {
        // 设置里关了自动做梦：已经排上的定时器和触发都不再整理，待整理的内容留给手动
        if (!manual && !config().autoDream) return null
        // 失败后不自动重试，免得模型一直出错时每次切走应用、离开对话都再调用一遍；
        // 待整理的内容留着，等下一轮对话结束或用户手动触发
        if (!manual && synchronized(lock) { memoryId in failed }) return null
        if (!manual && pendingOf(memoryId, manual).isEmpty()) return null

        updateStatus(memoryId) { it.copy(running = true) }
        var run: MemoryConsolidationRun? = null
        val hold = keepAlive.acquire()
        try {
            var fullReview = manual
            while (true) {
                val (batchIds, beforeRevisions) = synchronized(lock) {
                    val eligible = pendingOfLocked(memoryId, manual)
                    eligible.keys.toSet() to eligible.mapValues { it.value.revision }
                }
                val pass = runOnce(memoryId, batchIds, fullReview, beforeRevisions)
                if (pass != null) run = run?.let { it + pass } ?: pass
                if (pass?.error != null) break
                // 有对话可能因为超出长度预算或单对话轮数上限被留到下一次，从数据库里再找一遍
                val automaticLeft = mergePending(memoryId, worker.findPending(memoryId))
                // 一批没推进任何对话（进度写不进数据库）就停下，否则同一批会一直被交给模型
                val advanced = pass?.advancedConversations.orEmpty().isNotEmpty()
                if (!manual || !advanced || pendingOf(memoryId, manual).isEmpty()) {
                    val shouldReschedule = synchronized(lock) {
                        val stillValid = (cancelSeq[memoryId] ?: 0L) == expectedCancelSeq
                        val hasLatestAuto = automaticLeft || pending[memoryId].orEmpty().hasAutomaticSlots()
                        stillValid && hasLatestAuto && memoryId !in failed && config().autoDream && (advanced || pass == null)
                    }
                    if (shouldReschedule) restartTimer(memoryId, expectedSeq = expectedCancelSeq)
                    break
                }
                fullReview = false
            }
        } finally {
            hold.close()
            updateStatus(memoryId) { it.copy(running = false, lastRun = run ?: it.lastRun) }
        }
        run
    }

    // 整理一批，失败时记下来并返回带 error 的结果；仅移除实际推进且期间无新轮次的对话，保留未处理对话
    private suspend fun runOnce(
        memoryId: String,
        ids: Set<Uuid>,
        fullReview: Boolean,
        beforeRevisions: Map<Uuid, Long?>,
    ): MemoryConsolidationRun? {
        val started = TimeSource.Monotonic.markNow()
        val result = try {
            worker.consolidate(memoryId, ids, fullReview)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MemoryConsolidationRun(
                memoryId = memoryId,
                finishedAt = System.currentTimeMillis(),
                fullReview = fullReview,
                error = e.message ?: e.toString(),
            )
        }?.copy(duration = started.elapsedNow())
        synchronized(lock) {
            if (result?.error != null) {
                failed += memoryId
            } else {
                failed -= memoryId
                val map = pending[memoryId]
                if (map != null) {
                    val candidatesToRemove = if (result == null) ids else result.advancedConversations
                    for (id in candidatesToRemove) {
                        if (map[id]?.revision == beforeRevisions[id]) {
                            map.remove(id)
                        }
                    }
                }
                publishPendingTurnsLocked(memoryId)
            }
        }
        return result
    }

    private fun isSlotBusyLocked(memoryId: String): Boolean =
        activeJobs[memoryId]?.let { !it.isCompleted } == true

    private fun pendingOfLocked(memoryId: String, manual: Boolean): Map<Uuid, PendingSlot> =
        pending[memoryId].orEmpty().filterValues { manual || it.item.automatic }

    private fun pendingOf(memoryId: String, manual: Boolean): Map<Uuid, PendingMemoryConversation> =
        synchronized(lock) { pendingOfLocked(memoryId, manual).mapValues { it.value.item } }

    // [hold] 交给定时器管：占到整理结束，定时器被取消或被新的顶掉时放开
    private fun restartTimer(
        memoryId: String,
        hold: SingleCloseHold? = null,
        expectedSeq: Long? = null,
    ): Boolean {
        val idleDelay = config().idleDelay
        val scheduledSeq = synchronized(lock) {
            val currentCancel = cancelSeq[memoryId] ?: 0L
            if (expectedSeq != null && currentCancel > expectedSeq) return false
            currentCancel
        }
        val handedToRun = java.util.concurrent.atomic.AtomicBoolean(false)
        val timer = scope.launch(start = CoroutineStart.LAZY) {
            delay(idleDelay)
            // 整理开始时会取消还在等的定时器，先校验自身身份并摘出来，免得被自己取消或晚于 cancel 触发
            val self = currentCoroutineContext().job
            val valid = synchronized(lock) {
                if (timers[memoryId] !== self) {
                    false
                } else {
                    timers.remove(memoryId)
                    (cancelSeq[memoryId] ?: 0L) == scheduledSeq
                }
            }
            if (valid && launchAutoRun(memoryId, expectedCancelSeq = scheduledSeq, handoffHold = hold)) {
                handedToRun.set(true)
            }
        }
        if (hold != null) {
            timer.invokeOnCompletion {
                if (!handedToRun.get()) hold.close()
            }
        }
        val previous = synchronized(lock) {
            if (expectedSeq != null && (cancelSeq[memoryId] ?: 0L) > expectedSeq) {
                return false
            }
            timers.put(memoryId, timer)
        }
        previous?.cancel()
        timer.start()
        return true
    }

    private fun markPending(item: PendingMemoryConversation) {
        synchronized(lock) {
            failed -= item.memoryId
            val map = pending.getOrPut(item.memoryId) { mutableMapOf() }
            map[item.conversationId] = PendingSlot(item, pendingRevisionCounter.incrementAndGet())
            publishPendingTurnsLocked(item.memoryId)
        }
    }

    /**
     * 把 [items] 并进待整理列表，返回这个记忆库现在是否有要自动整理的对话。
     *
     * 不能整个换掉：[items] 是从数据库查出来的，查询期间结束的轮次不在里面，换掉会把它们刚记下的待整理弄丢。
     */
    private fun mergePending(memoryId: String, items: List<PendingMemoryConversation>): Boolean {
        return synchronized(lock) {
            val map = pending.getOrPut(memoryId) { mutableMapOf() }
            items.forEach { item ->
                map[item.conversationId] = PendingSlot(item, pendingRevisionCounter.incrementAndGet())
            }
            publishPendingTurnsLocked(memoryId)
            map.hasAutomaticSlots()
        }
    }

    private fun publishPendingTurnsLocked(memoryId: String) {
        val total = pending[memoryId]?.values?.sumOf { it.item.turns } ?: 0
        updateStatus(memoryId) { it.copy(pendingTurns = total) }
    }

    private fun Map<Uuid, PendingSlot>.hasAutomaticSlots() = values.any { it.item.automatic }

    private fun updateStatus(memoryId: String, transform: (MemoryConsolidationStatus) -> MemoryConsolidationStatus) {
        status.update { it + (memoryId to transform(it[memoryId] ?: MemoryConsolidationStatus())) }
    }

    companion object {
        internal const val BACKGROUND_DEBOUNCE_MS = 5_000L
    }
}

/** 把助手的独立记忆复制到全局。只有真正执行了才同步整理进度，停下核对时不同步 */
suspend fun migrateMemoryToGlobal(
    repository: MemoryRepository,
    scheduler: MemoryConsolidationScheduler?,
    assistantId: Uuid,
    strategy: MemoryConflictStrategy,
    syncMarks: Boolean,
    seen: Map<String, String>?,
): MemoryMigrationOutcome {
    val outcome = repository.migrateFiles(
        fromMemoryId = assistantId.toString(),
        toMemoryId = MemoryRepository.GLOBAL_MEMORY_ID,
        strategy = strategy,
        seen = seen,
    )
    if (syncMarks && outcome is MemoryMigrationResult) scheduler?.syncMarksToGlobal(assistantId)
    return outcome
}
