package me.rerere.rikkihub.data.ai

import me.rerere.rikkihub.data.datastore.chatEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.metadataAs
import me.rerere.common.android.Logging
import me.rerere.rikkihub.data.ai.prompts.MemoryConsolidationConversation
import me.rerere.rikkihub.data.ai.prompts.buildMemoryConsolidationInput
import me.rerere.rikkihub.data.ai.prompts.buildMemoryConsolidationPrompt
import me.rerere.rikkihub.data.ai.tools.MemoryToolNames
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.applyBuiltinConcurrency
import me.rerere.rikkihub.data.ai.tools.buildMemoryTools
import me.rerere.rikkihub.data.ai.tools.createMemoryConversationTools
import me.rerere.rikkihub.data.ai.tools.acpMemoryWrite
import me.rerere.rikkihub.data.ai.tools.memoryWritePath
import me.rerere.rikkihub.data.ai.tools.resolveBuiltinToolId
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.db.dao.MemoryConsolidationDAO
import me.rerere.rikkihub.data.db.entity.MemoryConsolidationEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MemoryFile
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.service.effectiveHistory
import kotlin.uuid.Uuid

private const val TAG = "MemoryConsolidator"

private const val MAX_CONVERSATIONS_PER_RUN = 8

// 找待整理的对话时最多读这么多个候选：每个都要把消息读出来，刚开启记忆时候选可能有几百个
private const val MAX_SCANNED_CONVERSATIONS = 50
private const val MAX_TURNS_PER_CONVERSATION = 12
private const val MAX_TRANSCRIPT_LENGTH = 60_000
private const val RECENT_CONTEXT_MESSAGES = 6
private const val RECENT_CONTEXT_MESSAGE_LENGTH = 500
private const val USER_MESSAGE_LENGTH = 8000
private const val ASSISTANT_MESSAGE_LENGTH = 2000

// 更早的对话不再补整理：刚开启记忆或导入了一批旧对话时，不该把整段历史都交给模型
internal const val PENDING_WINDOW_MS = 7L * 24 * 60 * 60 * 1000
internal const val MAX_BACKFILL_CONVERSATIONS = 20

/** 跑一次整理用的模型调用，由 [GenerationLoop] 实现；测试里换成假的 */
fun interface MemoryDreamRunner {
    /** 执行到模型不再调用工具或达到步数上限，返回整理过程中的全部消息；失败时抛出 */
    suspend fun run(
        settings: Settings,
        model: Model,
        systemPrompt: String,
        input: String,
        tools: List<Tool>,
        maxSteps: Int,
    ): List<UIMessage>
}

/** 用生成循环跑整理：不带助手自己的提示词、注入、世界书和正则，只带整理提示词和给定的工具 */
fun generationLoopDreamRunner(generationLoop: GenerationLoop) = MemoryDreamRunner { settings, model, systemPrompt, input, tools, maxSteps ->
    val worker = Assistant(
        name = "memory_dream",
        chatModelId = model.id,
        chatCliEffort = when (model.id) {
            settings.memoryDream.modelId -> settings.memoryDream.cliEffort
            settings.fastModelId -> settings.fastCliEffort
            else -> settings.chatEffort()
        },
        promptPreset = AssistantPresets.withSystemPrompt(systemPrompt),
        streamOutput = false,
        reasoningLevel = settings.fastModelReasoningLevel,
    )
    var messages = emptyList<UIMessage>()
    var endReason: GenerationChunk.GenerationEnd.Reason? = null
    generationLoop.generateText(
        settings = settings,
        model = model,
        messages = listOf(UIMessage.user(input)),
        assistant = worker,
        memories = null,
        tools = tools.applyBuiltinConcurrency(settings.toolExecution),
        maxSteps = maxSteps,
        // 整次整理的每一步用同一个会话 ID，服务端才能命中前面几步的缓存
        conversationId = Uuid.random(),
        exposeUpload = false,
        usageTag = UsageTag(UsageSource.MEMORY),
    ).collect { chunk ->
        when (chunk) {
            is GenerationChunk.Messages -> messages = chunk.messages
            is GenerationChunk.GenerationEnd -> endReason = chunk.reason
            is GenerationChunk.StepFinished -> Unit
            is GenerationChunk.ToolBatchCompleted -> chunk.decision.complete(null)
        }
    }
    if (endReason == GenerationChunk.GenerationEnd.Reason.STEP_LIMIT) {
        Logging.log(TAG, "dream stopped after $maxSteps steps")
    }
    messages
}

/**
 * 后台记忆整理：把各个对话里上次整理之后新增的轮次交给一个只带记忆工具和对话查询工具的模型，
 * 由它决定哪些事实值得长期保存。
 *
 * 主对话默认不写记忆，只在用户明确要求时才写；日常的积累都靠这里。
 * 什么时候整理由 [MemoryConsolidationScheduler] 决定，用哪个模型、提示词和步数上限看 [MemoryDreamConfig]。
 */
class MemoryConsolidator(
    private val runner: MemoryDreamRunner,
    private val memoryRepository: MemoryRepository,
    private val conversationRepo: ConversationRepository,
    private val consolidationDao: MemoryConsolidationDAO,
    private val settingsStore: SettingsStore,
) : MemoryConsolidationWorker {

    @Volatile
    private var legacyReconciled = false
    private val reconcileMutex = Mutex()

    private suspend fun settings(): Settings = settingsStore.settingsFlow.first { !it.init }

    override suspend fun reconcileLegacyMarks() = withContext(Dispatchers.IO) {
        ensureLegacyReconciled()
    }

    /**
     * 把 DB46 → DB47 迁移留下的哨兵行（memory_id = ""）按当前设置中各助手真实的 memoryId 一次性回填。
     * 既保证升级前已开启全局记忆的助手不重跑旧对话，也保证旧备份恢复后按恢复出的设置准确归位。
     */
    private suspend fun ensureLegacyReconciled() {
        if (legacyReconciled) return
        reconcileMutex.withLock {
            if (legacyReconciled) return
            val legacyRows = consolidationDao.getLegacyRows()
            if (legacyRows.isNotEmpty()) {
                val assistantMemoryIds = settings().assistants.associate { it.id.toString() to it.memoryId }
                val resolved = legacyRows.map { row ->
                    MemoryConsolidationEntity(
                        conversationId = row.conversationId,
                        memoryId = assistantMemoryIds[row.assistantId] ?: row.assistantId,
                        consolidatedAt = row.consolidatedAt,
                    )
                }
                consolidationDao.reconcileLegacyRows(resolved)
                Logging.log(TAG, "reconciled ${resolved.size} legacy consolidation marks")
            }
            legacyReconciled = true
        }
    }

    override suspend fun pendingOf(conversation: Conversation): PendingMemoryConversation? =
        withContext(Dispatchers.IO) {
            ensureLegacyReconciled()
            val assistant = settings().getAssistantById(conversation.assistantId)
                ?.takeIf { it.enableMemory } ?: return@withContext null
            val memoryId = assistant.memoryId
            val pending = loadPendingTurns(conversation, memoryId)
            if (pending.turns.isEmpty()) {
                null
            } else {
                PendingMemoryConversation(
                    conversationId = conversation.id,
                    memoryId = memoryId,
                    turns = pending.totalTurns,
                    automatic = assistant.autoConsolidateMemory,
                    assistantId = conversation.assistantId,
                )
            }
        }

    override suspend fun memoryIdsWithUpdates(): List<String> = withContext(Dispatchers.IO) {
        ensureLegacyReconciled()
        val assistants = settings().assistants.filter { it.enableMemory }
        if (assistants.isEmpty()) return@withContext emptyList()
        val since = System.currentTimeMillis() - PENDING_WINDOW_MS
        val (globalAssistants, privateAssistants) = assistants.partition { it.useGlobalMemory }
        buildList {
            if (privateAssistants.isNotEmpty()) {
                addAll(
                    consolidationDao.getPrivateAssistantIdsWithUpdatedConversations(
                        assistantIds = privateAssistants.map { it.id.toString() },
                        since = since,
                    )
                )
            }
            if (globalAssistants.isNotEmpty()) {
                val updatedGlobal = consolidationDao.getAssistantIdsWithUpdatedConversations(
                    assistantIds = globalAssistants.map { it.id.toString() },
                    memoryId = MemoryRepository.GLOBAL_MEMORY_ID,
                    since = since,
                )
                if (updatedGlobal.isNotEmpty()) add(MemoryRepository.GLOBAL_MEMORY_ID)
            }
        }.distinct()
    }

    override suspend fun findPending(memoryId: String): List<PendingMemoryConversation> =
        findPending(memoryId, sinceMs = System.currentTimeMillis() - PENDING_WINDOW_MS, limit = MAX_CONVERSATIONS_PER_RUN)

    override suspend fun findPending(
        memoryId: String,
        sinceMs: Long,
        limit: Int,
    ): List<PendingMemoryConversation> = withContext(Dispatchers.IO) {
        ensureLegacyReconciled()
        val assistants = settings().assistants
            .filter { it.enableMemory && it.memoryId == memoryId }
        // 开着和关了自动整理的助手分开找：混在一起截断的话，关了的助手的对话一直不整理、一直排在前面，
        // 会把要自动整理的对话挤掉
        assistants.partition { it.autoConsolidateMemory }.toList()
            .filter { it.isNotEmpty() }
            .flatMap { group -> findPendingOf(group.map { it.id.toString() }, memoryId, sinceMs, limit) }
    }

    override suspend fun countPendingConversations(memoryId: String, sinceMs: Long): Int =
        withContext(Dispatchers.IO) {
            ensureLegacyReconciled()
            val assistantIds = settings().assistants
                .filter { it.enableMemory && it.memoryId == memoryId }
                .map { it.id.toString() }
            if (assistantIds.isEmpty()) return@withContext 0
            consolidationDao.countUpdatedConversations(assistantIds, memoryId, sinceMs)
        }

    override suspend fun copyMarksToGlobal(assistantId: Uuid) = withContext(Dispatchers.IO) {
        ensureLegacyReconciled()
        consolidationDao.copyMarks(assistantId.toString(), MemoryRepository.GLOBAL_MEMORY_ID)
    }

    private suspend fun findPendingOf(
        assistantIds: List<String>,
        memoryId: String,
        sinceMs: Long,
        limit: Int,
    ): List<PendingMemoryConversation> {
        val scanLimit = maxOf(MAX_SCANNED_CONVERSATIONS, limit * 4)
        val candidates = consolidationDao.getUpdatedConversationIds(
            assistantIds = assistantIds,
            memoryId = memoryId,
            since = sinceMs,
            limit = scanLimit,
        )
        return collectPending(candidates, limit = limit) { id ->
            conversationRepo.getConversationById(Uuid.parse(id), seedBaseline = false)?.let { pendingOf(it) }
                ?.takeIf { it.memoryId == memoryId }
        }
    }

    override suspend fun markConsolidated(conversation: Conversation) {
        // 在创建分支的事务内只标记复制来的前缀。重试时不能用当前时间越过后来的新问题。
        val id = conversation.id.toString()
        val mark = conversation.updateAt.toEpochMilli()
        consolidationDao.upsertMax(id, conversation.assistantId.toString(), mark)
        consolidationDao.upsertMax(id, MemoryRepository.GLOBAL_MEMORY_ID, mark)
    }

    override suspend fun consolidate(
        memoryId: String,
        conversationIds: Set<Uuid>,
        fullReview: Boolean,
    ): MemoryConsolidationRun? = withContext(Dispatchers.IO) {
        try {
            ensureLegacyReconciled()
            consolidateStore(memoryId, conversationIds, fullReview)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logging.log(TAG, "consolidate $memoryId: $e")
            throw e
        }
    }

    private suspend fun consolidateStore(
        memoryId: String,
        conversationIds: Set<Uuid>,
        fullReview: Boolean,
    ): MemoryConsolidationRun? {
        val settings = settings()
        val config = settings.memoryDream
        val assistants = settings.assistants.filter { it.enableMemory && it.memoryId == memoryId }
        val files = memoryRepository.getFiles(memoryId)
        val allowStandaloneGlobalReview =
            memoryId == MemoryRepository.GLOBAL_MEMORY_ID && fullReview && files.isNotEmpty()
        if (assistants.isEmpty() && !allowStandaloneGlobalReview) return null
        val assistantIds = assistants.map { it.id }.toSet()

        val batches = if (assistantIds.isEmpty()) {
            emptyList()
        } else {
            conversationIds
                .mapNotNull { id ->
                    val conversation = conversationRepo.getConversationById(id, seedBaseline = false)
                        ?.takeIf { it.assistantId in assistantIds } ?: return@mapNotNull null
                    val dialogue = conversation.memoryDialogue()
                    val pending = loadPendingTurns(conversation, memoryId, dialogue)
                    if (pending.turns.isEmpty()) null else Batch(conversation, dialogue, pending, settings.toolOverrides)
                }
                .sortedByDescending { it.updateAt }
                .withinTranscriptBudget()
        }
        // 没有新的轮次时，只有手动清理且记忆库里有东西才值得调用模型
        if (batches.isEmpty() && (!fullReview || files.isEmpty())) return null

        val assistant = batches.firstOrNull()?.assistantId
            ?.let { id -> assistants.find { it.id == id } }
            ?: assistants.firstOrNull()
            ?: Assistant()
        val model = settings.consolidationModel(assistant) ?: run {
            if (!fullReview) return null
            error("No model available for memory dreaming")
        }
        // 自动整理只增改；删文件只在用户手动要求清理整个记忆库时才允许
        val conversationTools = if (assistantIds.isEmpty()) {
            emptyList()
        } else {
            createMemoryConversationTools(conversationRepo, assistantIds)
        }
        val tools = buildMemoryTools(memoryRepository, memoryId)
            .filter { fullReview || it.name != MemoryToolNames.DELETE } + conversationTools
        val systemPrompt = buildMemoryConsolidationPrompt(
            fullReview = fullReview,
            dreamPrompt = config.effectivePrompt,
            fullReviewPrompt = config.effectiveFullReviewPrompt,
        )
        // 生成中途失败或被用户取消会抛出，走不到后面：进度不推进，下次连同新的轮次一起重试
        val messages = runner.run(
            settings = settings.copy(assistantId = assistant.id),
            model = model,
            systemPrompt = systemPrompt,
            input = buildMemoryConsolidationInput(files = files, conversations = batches.map { it.input }),
            tools = tools,
            maxSteps = config.effectiveMaxSteps,
        )

        val advanced = batches.filter { batch ->
            batch.consolidatedThrough?.let { advance(batch.conversationId, memoryId, it) } == true
        }

        // 整理用的工具没有改名，按默认名认；同时收集 Codemode 脚本内执行过的记忆写路径
        val touched = messages
            .filter { it.role == MessageRole.ASSISTANT }
            .flatMap { it.getTools() }
            .flatMap { tool ->
                val direct = listOfNotNull(tool.memoryWritePath())
                val nested = tool.metadataAs<me.rerere.ai.ui.CodemodeMetadata>()?.memoryWritePaths.orEmpty()
                direct + nested
            }
            .map { MemoryFile.normalizePath(it) ?: it }
            .distinct()
        val remaining = memoryRepository.getFiles(memoryId).associateBy { it.path }
        return MemoryConsolidationRun(
            memoryId = memoryId,
            finishedAt = System.currentTimeMillis(),
            fullReview = fullReview,
            changedPaths = touched.filter { it in remaining },
            deletedPaths = touched.filterNot { it in remaining },
            titles = touched.mapNotNull { path -> remaining[path]?.let { path to it.title } }.toMap(),
            advancedConversations = advanced.map { it.conversationId }.toSet(),
        )
    }

    private fun Conversation.memoryDialogue(): List<UIMessage> =
        effectiveHistory().filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }

    private suspend fun loadPendingTurns(
        conversation: Conversation,
        memoryId: String,
        messages: List<UIMessage> = conversation.memoryDialogue(),
    ): PendingMemoryTurns {
        val consolidatedAt = consolidationDao.getConsolidatedAt(conversation.id.toString(), memoryId)
            // 第一次见到这个对话在该记忆库下的记录：定下从哪里开始整理并记下来，这之后的轮次一轮都不会被跳过
            ?: initialMemoryProgress(messages).also { advance(conversation.id, memoryId, it) }
        val pending = pendingMemoryTurns(
            messages = messages,
            updatedAt = conversation.updateAt.toEpochMilli(),
            consolidatedAt = consolidatedAt,
        )
        // 没有新的轮次（比如只是重新生成了回复）也推进进度，免得每次扫描都把它读出来
        if (pending.turns.isEmpty()) pending.consolidatedThrough?.let { advance(conversation.id, memoryId, it) }
        return pending
    }

    // 返回进度是否写进去了
    private suspend fun advance(conversationId: Uuid, memoryId: String, consolidatedAt: Long): Boolean = try {
        consolidationDao.upsert(MemoryConsolidationEntity(conversationId.toString(), memoryId, consolidatedAt))
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        // 对话在整理期间被删掉时外键约束会拒绝写入
        Logging.log(TAG, "advance $conversationId ($memoryId): $e")
        false
    }
}

private class Batch(
    conversation: Conversation,
    dialogue: List<UIMessage>,
    pending: PendingMemoryTurns,
    toolOverrides: Map<String, ToolOverride>,
) {
    val conversationId = conversation.id
    val assistantId = conversation.assistantId
    val updateAt = conversation.updateAt
    val consolidatedThrough = pending.consolidatedThrough
    val input: MemoryConsolidationConversation

    init {
        val firstPosition = pending.turns.first().position
        val recent = (firstPosition - 1 downTo 0).asSequence()
            .filterNot { dialogue[it].isContextCheckpoint || dialogue[it].isNoticeOnly() }
            .take(RECENT_CONTEXT_MESSAGES)
            .map { IndexedValue(it, dialogue[it]) }
            .toList().asReversed()
        input = MemoryConsolidationConversation(
            id = conversation.id.toString(),
            title = conversation.title,
            recentContext = recent.toMemoryTranscript(RECENT_CONTEXT_MESSAGE_LENGTH, RECENT_CONTEXT_MESSAGE_LENGTH, toolOverrides),
            newTurns = pending.turns
                .flatMap { it.messages }
                .toMemoryTranscript(USER_MESSAGE_LENGTH, ASSISTANT_MESSAGE_LENGTH, toolOverrides),
        )
    }
}

// 超出的对话留在待整理里，这次整理完后会接着处理；至少带上一个，否则永远轮不到
private fun List<Batch>.withinTranscriptBudget(): List<Batch> {
    var length = 0
    return take(MAX_CONVERSATIONS_PER_RUN).filterIndexed { index, batch ->
        length += batch.input.newTurns.length
        index == 0 || length <= MAX_TRANSCRIPT_LENGTH
    }
}

/**
 * 整理要调用工具：做梦设置里选了模型就用它；否则用支持工具的快速模型，快速模型不支持工具时退回助手的对话模型。
 */
internal fun Settings.consolidationModel(assistant: Assistant): Model? {
    val configured = memoryDream.modelId?.let { findModelById(it) }
    val fastModel = findModelById(fastModelId)?.takeIf { ModelAbility.TOOL in it.abilities }
    val chatModel = findModelById(assistant.chatModelId ?: chatModelId)
    return (configured ?: fastModel ?: chatModel)?.copy(tools = emptySet())
}

/**
 * 依次检查 [candidates]，收集前 [limit] 个确实有待整理轮次的。
 *
 * 数量上限要在确认之后才算：候选是按更新时间粗筛的，重新生成过回复、最后一轮没结束的对话都在里面，
 * 先截断再确认的话，排在它们后面真正有新轮次的对话会一直轮不到。
 */
internal suspend fun <T> collectPending(
    candidates: List<T>,
    limit: Int,
    check: suspend (T) -> PendingMemoryConversation?,
): List<PendingMemoryConversation> {
    val found = mutableListOf<PendingMemoryConversation>()
    for (candidate in candidates) {
        if (found.size >= limit) break
        check(candidate)?.let(found::add)
    }
    return found
}

/** 一轮对话：一条用户消息和它之后直到下一条用户消息之前的回复，消息带着在对话里的位置 */
internal class MemoryTurn(val messages: List<IndexedValue<UIMessage>>) {
    val position: Int get() = messages.first().index
    val userMessage: UIMessage get() = messages.first().value

    // 回复还没出来，或者停在等待工具审批上
    val isFinished: Boolean
        get() = messages.last().value.let { last ->
            last.role == MessageRole.ASSISTANT && last.getTools().all { it.isExecuted }
        }
}

internal class PendingMemoryTurns(
    /** 这次要整理的轮次，积压多时只是最早的一批 */
    val turns: List<MemoryTurn>,
    /** 还没整理的总轮数，不小于 [turns] 的数量 */
    val totalTurns: Int,
    /** 整理完 [turns] 后进度应推进到的时间，没有可推进的内容时为 null */
    val consolidatedThrough: Long?,
)

// 按用户消息切成轮；压缩检查点是模型写的摘要，不是用户说的话
private fun memoryTurnsOf(messages: List<UIMessage>): List<MemoryTurn> {
    val indexed = messages.withIndex().filterNot { it.value.isContextCheckpoint || it.value.isNoticeOnly() }
    val starts = indexed.indices.filter { indexed[it].value.role == MessageRole.USER }
    return starts.mapIndexed { i, start ->
        MemoryTurn(indexed.subList(start, starts.getOrElse(i + 1) { indexed.size }))
    }
}

// 只发了图片之类没有文字的轮次没有可提取的内容
private val MemoryTurn.hasUserText: Boolean get() = userMessage.toText().isNotBlank()

/**
 * 第一次跟踪一个对话时的整理进度：只回看最近 [MAX_TURNS_PER_CONVERSATION] 轮。
 *
 * 助手后来才开启记忆，或者对话是导入的，都可能带着很长的历史，不该全部交给模型。
 * 只有这里会略过旧的轮次；进度定下来之后，它后面的内容都会被整理到。
 */
internal fun initialMemoryProgress(
    messages: List<UIMessage>,
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
): Long {
    val first = memoryTurnsOf(messages).filter { it.hasUserText }.takeLast(MAX_TURNS_PER_CONVERSATION).firstOrNull()
        ?: return 0
    return first.userMessage.createdAt.toInstant(timeZone).toEpochMilliseconds() - 1
}

/**
 * 从 [messages]（当前分支上用户和助手的消息）里找出 [consolidatedAt] 之后新增的轮次。
 *
 * 按用户消息的创建时间判断而不是按下标：重新生成不会改用户消息的时间，所以不会重复整理；
 * 编辑用户消息会产生一条新消息，会被当作新的一轮。
 */
internal fun pendingMemoryTurns(
    messages: List<UIMessage>,
    updatedAt: Long,
    consolidatedAt: Long,
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
): PendingMemoryTurns {
    fun UIMessage.time() = createdAt.toInstant(timeZone).toEpochMilliseconds()

    val turns = memoryTurnsOf(messages)
    var pending = turns.filter { it.userMessage.time() > consolidatedAt }
    var consolidatedThrough = maxOf(updatedAt, turns.lastOrNull()?.messages?.last()?.value?.time() ?: 0)
    val last = turns.lastOrNull()
    if (last != null && !last.isFinished) {
        // 最后一轮还没结束：留到下次，进度停在它前面
        pending = pending.filter { it !== last }
        consolidatedThrough = last.userMessage.time() - 1
    }

    pending = pending.filter { it.hasUserText }
    val batch = pending.take(MAX_TURNS_PER_CONVERSATION)
    if (batch.isNotEmpty()) {
        val batchEnd = batch.last().userMessage.time()
        // 积压超过一次能处理的量（比如模型连续失败）时从最早的开始，进度只推进到这一批为止，
        // 剩下的留给下一次；如果直接推进到对话末尾，没交给模型的轮次就再也不会被整理了
        pending.drop(batch.size).firstOrNull { it.userMessage.time() > batchEnd }?.let { next ->
            consolidatedThrough = next.userMessage.time() - 1
        }
        // 交给模型的轮次一定要算整理过。时间相同的轮次靠进度分不开（导入的对话可能整段都是同一个时间），
        // 进度停在它们前面的话就推不动了，同一批会被一遍遍地整理
        consolidatedThrough = maxOf(consolidatedThrough, batchEnd)
    }

    return PendingMemoryTurns(
        turns = batch,
        totalTurns = pending.size,
        consolidatedThrough = consolidatedThrough.takeIf { it > consolidatedAt },
    )
}

/**
 * 转成给整理器看的文本，每条消息带上位置编号，方便它用 conversation_read 读被截断的部分。
 *
 * 主对话里按用户要求改过记忆的地方单独标一行，整理器要以用户的明确修改为准；
 * 主对话的记忆工具可能被改过名，用 [toolOverrides] 认回来，标注里统一写默认名。
 */
internal fun List<IndexedValue<UIMessage>>.toMemoryTranscript(
    userLength: Int,
    assistantLength: Int,
    toolOverrides: Map<String, ToolOverride> = emptyMap(),
): String =
    flatMap { (position, message) ->
        val maxLength = if (message.role == MessageRole.USER) userLength else assistantLength
        val text = message.toText().trim().let { if (it.length > maxLength) it.take(maxLength) + "..." else it }
        val memoryWrites = message.getTools().flatMap { tool ->
            val direct = tool.memoryWritePath(toolOverrides)?.let { path ->
                listOf("[assistant updated memory: ${resolveBuiltinToolId(tool.toolName, toolOverrides)} $path]")
            } ?: tool.acpMemoryWrite()?.let { (toolId, path) ->
                listOf("[assistant updated memory: $toolId $path]")
            }.orEmpty()
            val nested = tool.metadataAs<me.rerere.ai.ui.CodemodeMetadata>()?.memoryWritePaths.orEmpty().map { path ->
                "[assistant updated memory: codemode $path]"
            }
            direct + nested
        }
        listOfNotNull("[${message.role.name} #$position]: $text".takeIf { text.isNotEmpty() }) + memoryWrites
    }.joinToString("\n\n")
