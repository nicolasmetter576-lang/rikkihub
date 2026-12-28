package me.rerere.rikkihub.data.distill

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.serializer
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.service.DistillForegroundService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

private const val TAG = "DistillFurnace"
private const val OPERATION_DOMAIN = "distill_furnace"
private const val STREAM_INTERVAL_MS = 350L

/** 这几种错误换一组也一样会失败，后面还没发出的组不再发送。 */
private val FATAL_ERRORS = setOf(
    DistillErrorCodes.AUTH_FAILED,
    DistillErrorCodes.SPEND_LIMIT_REACHED,
    DistillErrorCodes.CLI_AUTH_REQUIRED,
    DistillErrorCodes.CLI_ENV_UNBOUND,
)

private val RETRYABLE_GROUPS = setOf(
    DistillFurnaceGroupStatus.FAILED,
    DistillFurnaceGroupStatus.STOPPED,
    DistillFurnaceGroupStatus.PARTIAL,
    DistillFurnaceGroupStatus.UNCONFIRMED,
)

/** 一炉的冻结记录。开炉之后等待、重试和冷启动都只读这里，不再读来源、模板和默认设置。 */
@Serializable
private data class FurnaceCheckpoint(
    val fingerprint: String,
    val furnaceId: String,
    val ordinal: Int,
    val recipe: DistillFurnaceRecipe,
    val preview: List<DistillFurnaceTargetPreview>,
    /** 类块 id 到稿子里 block id。 */
    val blockIds: Map<String, String>,
    val requests: Map<String, DistillFurnaceRequest>,
    val groups: List<DistillFurnaceGroup>,
    val model: DistillModelSelection? = null,
    val versionSaved: Boolean = false,
    val createdAt: Long,
) {
    val errorCode: String?
        get() = groups.firstOrNull { it.status == DistillFurnaceGroupStatus.UNCONFIRMED }?.errorCode
            ?: groups.firstNotNullOfOrNull { it.errorCode }

    fun withGroup(group: DistillFurnaceGroup) = copy(groups = groups.map { if (it.id == group.id) group else it })

    /** 已经发出的请求结果未知，还没发出的只算停止。 */
    fun interrupt(code: String, received: Map<String, String> = emptyMap()) = copy(groups = groups.map { group ->
        when (group.status) {
            DistillFurnaceGroupStatus.QUEUED -> group.copy(status = DistillFurnaceGroupStatus.STOPPED, errorCode = code)
            DistillFurnaceGroupStatus.RUNNING -> group.copy(
                status = DistillFurnaceGroupStatus.UNCONFIRMED,
                errorCode = code,
                unassignedText = received[group.id].orEmpty(),
            )
            else -> group
        }
    })
}

/** 炼丹炉与丹方：投料、开炉、再炼、入库，以及丹方的保存与载入。 */
class DistillFurnaceService(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val database: AppDatabase,
    private val repository: DistillRepository,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val templateLoader: DistillTemplateLoader,
    private val restoreGenerationProvider: () -> String = { distillStorageRestoreGeneration(context) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val foregroundKeepAlive: (workId: String, acquire: Boolean) -> Unit = { workId, acquire ->
        if (acquire) DistillForegroundService.acquire(context, "furnace:$workId")
        else DistillForegroundService.release(context, "furnace:$workId")
    },
) {
    private val dao: DistillDao get() = database.distillDao()
    private val processToken = Uuid.random().toString()
    private val runs = ConcurrentHashMap<String, ActiveRun>()
    private val briefs = ConcurrentHashMap<String, RunBrief>()
    private val streamTick = MutableStateFlow(0L)
    private val reconcileMutex = Mutex()

    @Volatile
    private var reconciledGeneration: String? = null

    private class ActiveRun {
        val id: String = Uuid.random().toString()
        val captures = ConcurrentHashMap<String, DistillAttemptCapture>()
        val texts = ConcurrentHashMap<String, String>()
        val seq = AtomicLong(0L)

        @Volatile
        var job: Job? = null

        fun received(): Map<String, String> = captures.mapValues { it.value.visibleText }
    }

    /** 列表只需要这几项，按不可变的正文编号缓存，免得每次刷新都解码整份记录。 */
    private data class RunBrief(
        val ordinal: Int,
        val groupsDone: Int,
        val groupsTotal: Int,
        val errorCode: String?,
        val createdAt: Long,
    )

    @Serializable
    private data class RowSummary(val itemTitles: List<String> = emptyList(), val followCount: Int = 0)

    private data class FinalizedBlock(val block: DistillBlock, val version: DistillVersionSummary)

    private fun fail(code: String): Nothing = throw DistillFurnaceFailure(code)

    private suspend fun <T> tx(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        if (reconciledGeneration != restoreGenerationProvider()) reconcile()
        database.withTransaction { block() }
    }

    // ---- 炉与投料 ----

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeCurrentFurnace(): Flow<DistillFurnace?> =
        dao.observeLatestRecipe(DistillRecipeEntity.KIND_FURNACE)
            .map { row -> row?.takeIf { it.deletedAt == null }?.id }
            .distinctUntilChanged()
            .flatMapLatest { id -> if (id == null) flowOf(null) else observeFurnace(id) }

    fun observeFurnace(furnaceId: String): Flow<DistillFurnace?> =
        combine(dao.observeRecipe(furnaceId), dao.observeFurnaceWork(furnaceId)) { _, _ -> }
            .conflate()
            .map { tx { activeRow(furnaceId, DistillRecipeEntity.KIND_FURNACE)?.let { toFurnace(it) } } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    suspend fun listFurnaces(): List<DistillRecipeSummary> = tx {
        dao.listRecipes(DistillRecipeEntity.KIND_FURNACE).map { toRecipeSummary(it) }
    }

    /** 网页取当前炉用，没有炉时为 null。 */
    suspend fun currentFurnace(): DistillFurnace? = tx {
        currentRow()?.let { toFurnace(it) }
    }

    /** 最近动过的一炉；刚清空的炉不退回更早的那炉。 */
    private suspend fun currentRow(): DistillRecipeEntity? =
        dao.latestRecipe(DistillRecipeEntity.KIND_FURNACE)?.takeIf { it.deletedAt == null }

    suspend fun getFurnace(furnaceId: String): DistillFurnace = tx { toFurnace(requireFurnace(furnaceId)) }

    suspend fun createEmptyFurnace(): DistillFurnace = tx {
        val saved = putRecipe(newRow(DistillRecipeEntity.KIND_FURNACE), defaultRecipe())
        toFurnace(saved)
    }

    suspend fun addItems(request: DistillFurnaceAdd): DistillFurnaceAdded = tx {
        val fingerprint = fingerprint(request)
        replay("add", request.operationId, fingerprint)?.let { receipt ->
            return@tx DistillFurnaceAdded(
                furnace = toFurnace(requireFurnace(receipt.targetId)),
                itemIds = JsonInstant.decodeFromString<List<String>>(DistillChunkCodec.readBlob(dao, receipt.payloadBlobId)),
            )
        }
        val row = request.furnaceId?.let { requireFurnace(it) }
            ?: if (request.newFurnace) null else currentRow()
        val base = row?.let { readRecipe(it) } ?: defaultRecipe()
        val (items, targets) = DistillFurnaceEngine.classify(request.inputs.map { buildItem(it) }, base.targets)
        if (items.isEmpty()) fail("furnace_empty")
        val saved = putRecipe(
            row ?: newRow(DistillRecipeEntity.KIND_FURNACE),
            base.copy(items = base.items + items, targets = targets),
        )
        val ids = items.map { it.id }
        remember("add", request.operationId, saved.id, fingerprint, JsonInstant.encodeToString(ids))
        DistillFurnaceAdded(toFurnace(saved), ids)
    }

    /** 供撤销投料，不查修订号。 */
    suspend fun removeItems(furnaceId: String, itemIds: List<String>): DistillFurnace =
        editFurnace(furnaceId, null) { recipe ->
            val removed = itemIds.toSet()
            recipe.copy(items = recipe.items.filterNot { it.id in removed })
        }

    suspend fun saveFurnace(furnaceId: String, baseRevision: Long, recipe: DistillFurnaceRecipe): DistillFurnace =
        editFurnace(furnaceId, baseRevision) { recipe }

    suspend fun setFollow(furnaceId: String, baseRevision: Long, itemId: String, follow: Boolean): DistillFurnace =
        editFurnace(furnaceId, baseRevision) { recipe ->
            val next = recipe.copy(items = recipe.items.map { item ->
                if (item.id != itemId) return@map item
                if (follow && !hasFinalized(item)) fail("not_finalized")
                item.copy(follow = follow)
            })
            if (follow) followSources(next).recipe else next
        }

    suspend fun setTemplate(furnaceId: String, baseRevision: Long, templateId: String): DistillFurnace =
        editFurnace(furnaceId, baseRevision) { recipe ->
            val template = resolveTemplate(templateId)
            DistillFurnaceEngine.retarget(recipe, template)
                .copy(templateId = template.id, outputFormat = outputFormatOf(template))
        }

    suspend fun discardFurnace(furnaceId: String): Boolean {
        tx { dao.listFurnaceWork(furnaceId).filter { it.isActiveRun() }.map { it.id } }.forEach { stop(it) }
        return tx {
            val row = activeRow(furnaceId, DistillRecipeEntity.KIND_FURNACE) ?: return@tx false
            val now = clock()
            for (work in dao.listFurnaceWork(furnaceId)) {
                if (dao.getStyle(work.styleId)?.unfiled == true) dao.softDeleteStyle(work.styleId, now, now)
            }
            dao.putRecipe(row.copy(deletedAt = now, updatedAt = now))
            true
        }
    }

    suspend fun restoreFurnace(furnaceId: String): DistillFurnace = tx {
        val row = dao.getRecipe(furnaceId)?.takeIf { it.kind == DistillRecipeEntity.KIND_FURNACE }
            ?: fail("furnace_not_found")
        if (row.deletedAt == null) return@tx toFurnace(row)
        val now = clock()
        // 只恢复随炉一起放弃的几炉，之前单独放弃的不动。
        for (work in dao.listFurnaceWork(furnaceId)) {
            val style = dao.getStyle(work.styleId) ?: continue
            if (style.unfiled && style.deletedAt == row.deletedAt) dao.restoreSoftDeletedStyle(style.id, now)
        }
        val restored = row.copy(deletedAt = null, updatedAt = now)
        dao.putRecipe(restored)
        toFurnace(restored)
    }

    private suspend fun editFurnace(
        furnaceId: String,
        baseRevision: Long?,
        transform: suspend (DistillFurnaceRecipe) -> DistillFurnaceRecipe,
    ): DistillFurnace = tx {
        val row = requireFurnace(furnaceId)
        if (baseRevision != null && baseRevision != row.revision) fail("furnace_revision_conflict")
        toFurnace(putRecipe(row, transform(readRecipe(row))))
    }

    private suspend fun buildItem(input: DistillFurnaceInput): DistillFurnaceItem = when (input.kind) {
        DistillFurnaceItemKind.STYLE -> {
            val style = requireStyle(input.styleId)
            val parts = dao.listBlocks(style.id).filter { it.enabled }.mapNotNull { row ->
                partOf(row, readBlob(row.contentBlobId)).takeIf { it.text.isNotBlank() }
            }
            if (parts.isEmpty()) fail("furnace_empty")
            DistillFurnaceItem(
                kind = input.kind, title = input.title.ifBlank { style.name }, parts = parts,
                origin = DistillFurnaceOrigin(style.id, style.name),
            )
        }
        DistillFurnaceItemKind.BLOCK -> {
            val (style, block) = requireBlock(input)
            val part = partOf(block, readBlob(block.contentBlobId))
            if (part.text.isBlank()) fail("furnace_empty")
            DistillFurnaceItem(
                kind = input.kind, title = input.title.ifBlank { style.name }.ifBlank { block.title }, parts = listOf(part),
                origin = DistillFurnaceOrigin(style.id, style.name, block.id),
            )
        }
        DistillFurnaceItemKind.EXCERPT -> {
            val (style, block) = requireBlock(input)
            val text = readBlob(block.contentBlobId)
            val start = input.start ?: fail("excerpt_changed")
            val end = input.end ?: fail("excerpt_changed")
            val quote = input.quote ?: fail("excerpt_changed")
            if (start !in 0..end || end > text.length || text.substring(start, end) != quote) fail("excerpt_changed")
            if (quote.isBlank()) fail("furnace_empty")
            DistillFurnaceItem(
                kind = input.kind, title = input.title.ifBlank { style.name }.ifBlank { block.title }, parts = listOf(partOf(block, quote)),
                origin = DistillFurnaceOrigin(style.id, style.name, block.id, start = start, end = end),
            )
        }
        DistillFurnaceItemKind.TEXT -> {
            val parts = input.parts.filter { it.text.isNotBlank() }.map { part ->
                DistillFurnacePart(key = part.key?.takeIf(DistillBlockKey::isBuiltIn), title = part.title, text = part.text)
            }
            if (parts.isEmpty()) fail("furnace_empty")
            DistillFurnaceItem(kind = input.kind, title = input.title, parts = parts)
        }
    }

    private fun partOf(block: DistillBlockEntity, text: String) =
        DistillFurnacePart(sourceBlockId = block.id, key = block.blockKey, title = block.title, text = text)

    private suspend fun requireStyle(styleId: String?): DistillStyleEntity =
        styleId?.let { dao.getStyle(it) }?.takeIf { it.deletedAt == null } ?: fail(DistillErrorCodes.STYLE_NOT_FOUND)

    private suspend fun requireBlock(input: DistillFurnaceInput): Pair<DistillStyleEntity, DistillBlockEntity> {
        val style = requireStyle(input.styleId)
        val block = input.blockId?.let { dao.getBlock(it) }?.takeIf { it.styleId == style.id }
            ?: fail(DistillErrorCodes.STYLE_NOT_FOUND)
        return style to block
    }

    // ---- 跟随定稿 ----

    suspend fun resolve(recipe: DistillFurnaceRecipe): DistillFurnaceResolved = tx { followSources(recipe) }

    /** 跟随项取来源的最新定稿。取不到时保留现有副本并说明原因，不回写。 */
    private suspend fun followSources(recipe: DistillFurnaceRecipe): DistillFurnaceResolved {
        val notices = LinkedHashSet<DistillFurnaceNotice>()
        var targets = recipe.targets
        val items = recipe.items.map { item ->
            if (!item.follow) return@map item
            val (refreshed, added) = refresh(item, notices)
            // 只给新增的类块归类，用户改过的归属和未归类保持原样。
            val (classified, nextTargets) = DistillFurnaceEngine.classify(listOf(refreshed.copy(parts = added)), targets)
            targets = nextTargets
            refreshed.copy(parts = refreshed.parts + classified.single().parts)
        }
        return DistillFurnaceResolved(
            DistillFurnaceEngine.normalize(recipe.copy(items = items, targets = targets)), notices.toList(),
        )
    }

    private suspend fun refresh(
        item: DistillFurnaceItem,
        notices: MutableSet<DistillFurnaceNotice>,
    ): Pair<DistillFurnaceItem, List<DistillFurnacePart>> {
        fun notice(kind: DistillFurnaceNoticeKind, lockId: String? = null) {
            notices.add(DistillFurnaceNotice(item.id, kind, lockId))
        }
        val origin = item.origin ?: return item to emptyList()
        val style = dao.getStyle(origin.styleId)?.takeIf { it.deletedAt == null && !it.unfiled }
        if (style == null) {
            notice(DistillFurnaceNoticeKind.SOURCE_DELETED)
            return item to emptyList()
        }
        val whole = item.kind == DistillFurnaceItemKind.STYLE
        val finalized = finalizedBlocks(style, origin.blockId.takeUnless { whole })
        if (finalized == null) {
            notice(DistillFurnaceNoticeKind.NOT_FINALIZED)
            return item to emptyList()
        }
        val usable = finalized.filter { it.block.content.isNotBlank() && (!whole || it.block.enabled) }
        val current = usable.associateBy { it.block.id }
        var changed = false
        val parts = item.parts.map { part ->
            val source = current[part.sourceBlockId]
            when {
                source == null -> part.also { notice(DistillFurnaceNoticeKind.BLOCK_MISSING) }
                source.block.content == part.text -> part
                else -> {
                    val (moved, lost) = DistillFurnaceEngine.relocate(part, source.block.content)
                    lost.forEach { notice(DistillFurnaceNoticeKind.LOCK_LOST, it) }
                    if (moved != null) changed = true
                    moved?.copy(title = source.block.title) ?: part
                }
            }
        }
        val known = item.parts.mapTo(HashSet()) { it.sourceBlockId }
        // 上次取稿之后没有再定稿、材料里也没有的类块，是用户自己移掉的。
        val seenVersion = origin.versionId?.let { dao.getVersion(it) }?.versionNumber ?: 0
        val added: List<DistillFurnacePart> = if (!whole) emptyList() else usable
            .filter { it.block.id !in known && it.version.versionNumber > seenVersion }
            .map { DistillFurnacePart(sourceBlockId = it.block.id, key = it.block.key, title = it.block.title, text = it.block.content) }
        if (changed || added.isNotEmpty()) notice(DistillFurnaceNoticeKind.UPDATED)
        val latest = usable.maxByOrNull { it.version.versionNumber }?.version?.id ?: origin.versionId
        return item.copy(parts = parts, origin = origin.copy(styleName = style.name, versionId = latest)) to added
    }

    /** 没有定稿时为 null。类块各自定稿时取各自的版本。 */
    private suspend fun finalizedBlocks(style: DistillStyleEntity, blockId: String?): List<FinalizedBlock>? {
        val versions = DistillEntityCodec.decodeStringMap(style.finalizedBlockVersionsJson)
        val fallback = style.finalizedVersionId
        val details = HashMap<String, DistillVersionDetail>()
        suspend fun detail(id: String): DistillVersionDetail? =
            details[id] ?: repository.getVersionDetail(id)?.also { details[id] = it }

        val ids = when {
            blockId != null -> listOf(blockId)
            versions.isNotEmpty() -> versions.keys.toList()
            fallback != null -> detail(fallback)?.snapshot?.blocks.orEmpty().map { it.id }
            else -> return null
        }
        if (blockId != null && versions[blockId] == null && fallback == null) return null
        val order = dao.listBlocks(style.id).withIndex().associate { (index, row) -> row.id to index }
        return ids.sortedBy { order[it] ?: Int.MAX_VALUE }.mapNotNull { id ->
            val source = (versions[id] ?: fallback)?.let { detail(it) } ?: return@mapNotNull null
            source.snapshot.blocks.firstOrNull { it.id == id }?.let { FinalizedBlock(it, source.summary) }
        }
    }

    private suspend fun hasFinalized(item: DistillFurnaceItem): Boolean {
        val origin = item.origin?.takeIf { DistillFurnaceEngine.canFollow(item.kind) } ?: return false
        val style = dao.getStyle(origin.styleId)?.takeIf { it.deletedAt == null && !it.unfiled } ?: return false
        return !finalizedBlocks(style, origin.blockId.takeIf { item.kind == DistillFurnaceItemKind.BLOCK }).isNullOrEmpty()
    }

    // ---- 开炉 ----

    suspend fun preview(furnaceId: String): DistillFurnacePreview = tx {
        val row = requireFurnace(furnaceId)
        val resolved = followSources(readRecipe(row))
        val plan = DistillFurnaceEngine.plan(resolved.recipe)
        val model = resolveModel(resolved.recipe.model)
        DistillFurnacePreview(
            furnaceId = row.id,
            revision = row.revision,
            requestCount = plan.requestCount,
            targets = plan.targets.map { it.preview() },
            unassigned = plan.unassignedShares,
            notices = resolved.notices + plan.notices,
            model = when (model) {
                is DistillModelResolution.Ready -> model.target.selectionSnapshot
                is DistillModelResolution.Unavailable -> model.selectionSnapshot
            },
            modelErrorCode = (model as? DistillModelResolution.Unavailable)?.errorCode?.takeIf { plan.requestCount > 0 },
            blockingCode = plan.blockingCode,
        )
    }

    /** 记录提交后必须接着发出，页面此时关闭也不能中断，否则这一炉会一直停在进行中。 */
    suspend fun start(request: DistillFurnaceStart): DistillFurnaceRun = withContext(NonCancellable) {
        if (request.operationId.isBlank()) fail(DistillErrorCodes.OPERATION_CONFLICT)
        val runId = "furnace:${request.operationId}"
        val fingerprint = fingerprint(request)
        val generation = restoreGenerationProvider()
        var target: DistillResolvedTarget? = null
        val run = tx {
            dao.getWork(runId)?.let { existing ->
                if (existing.restoreGeneration != generation) fail(DistillErrorCodes.RESTORE_GENERATION_CHANGED)
                if (readCheckpoint(existing).fingerprint != fingerprint) fail(DistillErrorCodes.OPERATION_CONFLICT)
                return@tx toRun(existing)
            }
            if (generation != restoreGenerationProvider()) fail(DistillErrorCodes.RESTORE_GENERATION_CHANGED)
            val furnace = requireFurnace(request.furnaceId)
            requireIdle(furnace.id)
            val plan = DistillFurnaceEngine.plan(freezeRecipe(furnace, request))
            plan.blockingCode?.let { fail(it) }
            if (plan.requestCount > 0) target = requireModel(plan.recipe.model)
            toRun(createRun(runId, furnace, plan, target?.selectionSnapshot, fingerprint, generation))
        }
        target?.let { resolved ->
            launchRun(runId, run.groups.filter { it.status == DistillFurnaceGroupStatus.QUEUED }.map { it.id }, resolved)
        }
        run
    }

    /** 沿用某一炉的材料时直接用它冻结的投料，否则取当前炉并把跟随项的新副本写回。 */
    private suspend fun freezeRecipe(furnace: DistillRecipeEntity, request: DistillFurnaceStart): DistillFurnaceRecipe {
        if (request.fromRunId != null) {
            val previous = readCheckpoint(requireRun(request.fromRunId))
            if (previous.furnaceId != furnace.id) fail("run_not_found")
            // 换过模板的炉类块 id 可能对不上，悄悄丢掉锁定会让模型重写它。
            if (request.outputLocks.any { lock -> previous.recipe.targets.none { it.id == lock.targetId } }) {
                fail("lock_choice_invalid")
            }
            return DistillFurnaceEngine.normalize(previous.recipe.copy(outputLocks = request.outputLocks))
        }
        if (request.baseRevision != furnace.revision) fail("furnace_revision_conflict")
        val current = readRecipe(furnace)
        val resolved = DistillFurnaceEngine.normalize(followSources(current).recipe)
        if (resolved != current) putRecipe(furnace, resolved, touch = false)
        return resolved
    }

    private suspend fun requireIdle(furnaceId: String) {
        if (dao.listFurnaceWork(furnaceId).any { it.isActiveRun() }) fail("furnace_busy")
    }

    private suspend fun createRun(
        runId: String,
        furnace: DistillRecipeEntity,
        plan: DistillFurnaceEngine.Plan,
        model: DistillModelSelection?,
        fingerprint: String,
        generation: String,
    ): DistillWorkEntity {
        val now = clock()
        val recipe = plan.recipe
        val written = plan.targets.filter { it.action != DistillFurnaceAction.EMPTY }.map { it.target }
        val blockIds = written.associate { it.id to Uuid.random().toString() }
        val sources = recipe.items.mapNotNull { it.origin?.styleId }.distinct()
            .mapNotNull { id -> dao.getStyle(id)?.takeIf { it.deletedAt == null } }
        val style = repository.createFurnaceStyleInTx(
            furnaceId = furnace.id,
            runId = runId,
            request = DistillCreateStyleRequest(
                name = furnace.name,
                sourceMeta = sources.flatMap { DistillEntityCodec.decodeSourceMeta(it.sourceMetaJson) }.distinct(),
                tags = sources.flatMap { DistillEntityCodec.decodeStringList(it.tagsJson) }.distinct(),
                blocks = written.map { target ->
                    DistillBlock(
                        id = blockIds.getValue(target.id), key = target.key, title = target.title,
                        formatOverride = target.formatOverride,
                    )
                },
                templateId = recipe.templateId.orEmpty(),
                outputFormat = recipe.outputFormat,
                modelConfig = recipe.model,
            ),
        )
        val word = if (plan.requestCount > 0) DistillFurnaceEngine.chooseWord(recipe) else ""
        val requests = LinkedHashMap<String, DistillFurnaceRequest>()
        val groups = plan.groups.mapIndexed { index, members ->
            val id = "g${index + 1}"
            val group = DistillFurnaceGroup(id, members.map { it.target.id }, DistillFurnaceGroupStatus.DONE)
            when (members.first().action) {
                DistillFurnaceAction.GENERATE -> {
                    requests[id] = DistillFurnaceEngine.request(plan, members, word)
                    group.copy(status = DistillFurnaceGroupStatus.QUEUED)
                }
                DistillFurnaceAction.CONFLICT -> group.copy(status = DistillFurnaceGroupStatus.CONFLICT)
                DistillFurnaceAction.LOCKED -> placeTexts(
                    style.id, runId, group, members.single().target, blockIds, members.single().locks.map { it.text },
                    DistillFurnaceAction.LOCKED,
                )
                DistillFurnaceAction.REUSE, DistillFurnaceAction.EMPTY -> placeTexts(
                    style.id, runId, group, members.single().target, blockIds,
                    members.single().members.map(DistillFurnaceEngine::joinedText), DistillFurnaceAction.REUSE,
                )
            }
        }
        val ordinals = dao.listFurnaceWork(furnace.id).mapNotNull { brief(it)?.ordinal }
        return saveRun(
            DistillWorkEntity(
                id = runId, styleId = style.id, kind = DistillWorkKind.FURNACE,
                status = DistillFurnaceRunStatus.QUEUED.wireValue, seq = 0L, updatedAt = now, restoreGeneration = generation,
            ),
            FurnaceCheckpoint(
                fingerprint = fingerprint, furnaceId = furnace.id, ordinal = (ordinals.maxOrNull() ?: 0) + 1,
                recipe = recipe, preview = plan.targets.map { it.preview() }, blockIds = blockIds,
                requests = requests, groups = groups, model = model, createdAt = now,
            ),
        )
    }

    /** 不经模型直接写入原字。多于一份时，后面的接在原块之后，成为同名的块。 */
    private suspend fun placeTexts(
        styleId: String,
        runId: String,
        group: DistillFurnaceGroup,
        target: DistillFurnaceTarget,
        blockIds: Map<String, String>,
        texts: List<String>,
        source: DistillFurnaceAction,
    ): DistillFurnaceGroup {
        val ids = listOf(blockIds.getValue(target.id)) + List(texts.size - 1) { Uuid.random().toString() }
        val patches = texts.mapIndexed { index, text ->
            if (index == 0) fillPatch(ids[0], text)
            else DistillBlockPatch(
                blockId = ids[index], action = DistillBlockPatchAction.ADD, insertAfterBlockId = ids[index - 1],
                newBlock = DistillBlock(
                    id = ids[index], key = target.key, title = target.title, content = text,
                    formatOverride = target.formatOverride,
                ),
            )
        }
        val rejected = repository.writeFurnaceBlocksInTx(styleId, "$runId:${group.id}:${group.attempt}", patches)
        val outputs = texts.mapIndexed { index, text ->
            DistillFurnaceOutput(
                targetId = target.id, blockId = ids[index], title = target.title, text = text, source = source,
                applied = rejected != null && ids[index] !in rejected,
            )
        }
        val complete = outputs.all { it.applied }
        return group.copy(
            status = if (complete) DistillFurnaceGroupStatus.DONE else DistillFurnaceGroupStatus.PARTIAL,
            outputs = outputs,
            errorCode = when {
                complete -> null
                rejected == null -> DistillErrorCodes.STYLE_NOT_FOUND
                else -> DistillErrorCodes.STYLE_REVISION_CONFLICT
            },
        )
    }

    /** 只填空块。用户已经动过的块基准对不上，会被拒绝，手改因此保留。 */
    private fun fillPatch(blockId: String, text: String) = DistillBlockPatch(
        blockId = blockId, action = DistillBlockPatchAction.UPDATE, content = DistillFieldChange(base = "", next = text),
    )

    private suspend fun resolveModel(selection: DistillModelSelection?): DistillModelResolution =
        DistillGeneration.resolveTarget(
            settings = settingsStore.settingsFlow.value,
            requestSelection = selection,
            configDefaultSelection = repository.getConfig().defaultModel,
        )

    private suspend fun requireModel(selection: DistillModelSelection?): DistillResolvedTarget =
        when (val resolution = resolveModel(selection)) {
            is DistillModelResolution.Ready -> resolution.target
            is DistillModelResolution.Unavailable -> fail(resolution.errorCode)
        }

    // ---- 执行 ----

    private fun launchRun(runId: String, groupIds: List<String>, target: DistillResolvedTarget) {
        val run = ActiveRun()
        runs[runId] = run
        val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            foregroundKeepAlive(run.id, true)
            try {
                val permits = Semaphore(if (target.transport == DistillTransportMode.AGY_STREAM) 2 else 4)
                val fatal = AtomicReference<String?>()
                coroutineScope {
                    for (groupId in groupIds) launch {
                        permits.withPermit { runGroup(run, runId, groupId, target, fatal) }
                    }
                }
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) { abandon(run, runId, DistillErrorCodes.PROCESS_INTERRUPTED) }
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "Furnace run failed unexpectedly: ${error.javaClass.simpleName}")
                abandon(run, runId, DistillErrorCodes.UNKNOWN_ERROR)
            } finally {
                foregroundKeepAlive(run.id, false)
            }
        }
        run.job = job
        job.invokeOnCompletion {
            runs.remove(runId, run)
            streamTick.update { it + 1L }
        }
        job.start()
    }

    /** 停止后又重试时，旧的执行不能再碰新的一次。 */
    private suspend fun abandon(run: ActiveRun, runId: String, code: String) = database.withTransaction {
        if (runs[runId] !== run) return@withTransaction
        val row = ownedRun(runId) ?: return@withTransaction
        saveRun(row, readCheckpoint(row).interrupt(code, run.received()))
    }

    private suspend fun runGroup(
        run: ActiveRun,
        runId: String,
        groupId: String,
        target: DistillResolvedTarget,
        fatal: AtomicReference<String?>,
    ) {
        val (request, attempt) = claimGroup(run, runId, groupId, fatal.get()) ?: return
        val message = UIMessage.user(request.user)
        val outcome = withContext(GenerationTrace(withoutPings = true, sendOnce = true)) {
            DistillGeneration.executeMessages(
                target = target.independentRequest(),
                assembled = DistillGeneration.MessageInput(
                    messages = listOf(UIMessage.system(request.system), message),
                    sourceMessageId = message.id,
                    sourceText = request.user,
                ),
                providerManager = providerManager,
                usageRecorder = usageRecorder,
                capture = DistillAttemptCapture().also { run.captures[groupId] = it },
                callbacks = streamCallbacks(run, groupId),
            )
        }
        if (outcome.errorCode in FATAL_ERRORS) fatal.compareAndSet(null, outcome.errorCode)
        finishGroup(run, runId, groupId, attempt, outcome)
        run.texts.remove(groupId)
        run.captures.remove(groupId)
        streamTick.update { it + 1L }
    }

    private suspend fun claimGroup(
        run: ActiveRun,
        runId: String,
        groupId: String,
        fatal: String?,
    ): Pair<DistillFurnaceRequest, Int>? = database.withTransaction {
        if (runs[runId] !== run) return@withTransaction null
        val row = ownedRun(runId) ?: return@withTransaction null
        val checkpoint = readCheckpoint(row)
        val group = checkpoint.groups.first { it.id == groupId }
        if (group.status != DistillFurnaceGroupStatus.QUEUED) return@withTransaction null
        if (fatal != null) {
            saveRun(row, checkpoint.withGroup(group.copy(status = DistillFurnaceGroupStatus.FAILED, errorCode = fatal)))
            return@withTransaction null
        }
        saveRun(row, checkpoint.withGroup(group.copy(status = DistillFurnaceGroupStatus.RUNNING)))
        checkpoint.requests.getValue(groupId) to group.attempt
    }

    private fun streamCallbacks(run: ActiveRun, groupId: String) = object : DistillStreamCallbacks {
        private var lastNotified = 0L

        override suspend fun onTextDelta(fullText: String, usage: DistillJobUsage) {
            val now = clock()
            if (now - lastNotified < STREAM_INTERVAL_MS) return
            lastNotified = now
            show(fullText)
        }

        override suspend fun onReset(usage: DistillJobUsage) {
            lastNotified = 0L
            show("")
        }

        private fun show(text: String) {
            run.texts[groupId] = text
            run.seq.updateAndGet { maxOf(it + 1L, clock()) }
            streamTick.update { it + 1L }
        }
    }

    /** 组结果与写稿在同一个事务里，停止或重试之后迟到的结果不再落盘。 */
    private suspend fun finishGroup(
        run: ActiveRun,
        runId: String,
        groupId: String,
        attempt: Int,
        outcome: DistillGenerationOutcome,
    ) = database.withTransaction {
        if (runs[runId] !== run) return@withTransaction
        val row = ownedRun(runId) ?: return@withTransaction
        val checkpoint = readCheckpoint(row)
        val group = checkpoint.groups.first { it.id == groupId }
        if (group.status != DistillFurnaceGroupStatus.RUNNING || group.attempt != attempt) return@withTransaction
        saveRun(row, checkpoint.withGroup(settle(row, checkpoint, group, outcome)))
    }

    private suspend fun settle(
        row: DistillWorkEntity,
        checkpoint: FurnaceCheckpoint,
        group: DistillFurnaceGroup,
        outcome: DistillGenerationOutcome,
    ): DistillFurnaceGroup {
        val request = checkpoint.requests.getValue(group.id)
        val reading = outcome.visibleText.takeIf { it.isNotBlank() }?.let { DistillFurnaceEngine.read(request, it) }
        // 重试只补没写进去的块，已写入的不覆盖。
        val applied = group.outputs.filter { it.applied }.associateBy { it.targetId }
        val fresh = reading?.blocks.orEmpty().filter { it.targetId !in applied }.associateBy { it.targetId }
        val writable: List<DistillFurnaceReading.Block> = if (outcome.canAutoApplyFirstExtract) fresh.values.filter { it.usable } else emptyList()
        val rejected: Set<String>? = if (writable.isEmpty()) emptySet() else repository.writeFurnaceBlocksInTx(
            row.styleId, "${row.id}:${group.id}:${group.attempt}",
            writable.map { fillPatch(checkpoint.blockIds.getValue(it.targetId), it.text) },
        )
        val written = writable.map { it.targetId }
            .filterTo(HashSet()) { rejected != null && checkpoint.blockIds.getValue(it) !in rejected }
        val outputs = request.expected.mapNotNull { expected ->
            val id = expected.blockId
            applied[id] ?: fresh[id]?.let { block ->
                DistillFurnaceOutput(
                    targetId = id, blockId = checkpoint.blockIds.getValue(id), title = expected.title, text = block.text,
                    source = DistillFurnaceAction.GENERATE, applied = id in written, issues = block.issues,
                )
            } ?: group.outputs.firstOrNull { it.targetId == id }
        }
        val complete = outputs.size == request.expected.size && outputs.all { it.applied }
        val missing = request.expected.any { it.blockId !in applied && it.blockId !in fresh }
        return group.copy(
            status = when {
                complete -> DistillFurnaceGroupStatus.DONE
                outcome.status == DistillJobStatus.NEEDS_VERIFICATION ||
                    outcome.errorCode == DistillErrorCodes.UNCONFIRMED_RESULT -> DistillFurnaceGroupStatus.UNCONFIRMED
                outcome.canAutoApplyFirstExtract && fresh.isNotEmpty() -> DistillFurnaceGroupStatus.PARTIAL
                else -> DistillFurnaceGroupStatus.FAILED
            },
            outputs = outputs,
            unassignedText = reading?.unassignedText.orEmpty(),
            usage = if (group.usage == DistillJobUsage()) outcome.usage else group.usage + outcome.usage,
            receipt = outcome.receipt.status,
            errorCode = outcome.errorCode ?: when {
                complete -> null
                outcome.receipt.status == DistillReceiptStatus.ZERO -> DistillErrorCodes.INPUT_ZERO
                outcome.receipt.status == DistillReceiptStatus.PARTIAL -> DistillErrorCodes.INPUT_PARTIAL
                !outcome.canAutoApplyFirstExtract || missing -> DistillErrorCodes.OUTPUT_INCOMPLETE
                rejected == null -> DistillErrorCodes.STYLE_NOT_FOUND
                rejected.isNotEmpty() -> DistillErrorCodes.STYLE_REVISION_CONFLICT
                else -> null
            },
            errorHttpStatus = outcome.errorHttpStatus,
            canRetryNonStream = outcome.canRetryNonStream,
        )
    }

    // ---- 停止、重试与逐块处理 ----

    suspend fun stop(runId: String): DistillFurnaceRun {
        val active = runs[runId]
        val stopped = tx {
            val row = requireRun(runId)
            if (!row.isActiveRun()) return@tx toRun(row)
            toRun(saveRun(row, readCheckpoint(row).interrupt(DistillErrorCodes.STOPPED_BY_USER, active?.received().orEmpty())))
        }
        active?.job?.cancel()
        return stopped
    }

    suspend fun retry(request: DistillFurnaceRetry): DistillFurnaceRun = withContext(NonCancellable) {
        val runId = request.runId
        val generation = restoreGenerationProvider()
        val (run, groupIds, target) = tx {
            val row = requireRun(runId)
            val checkpoint = readCheckpoint(row)
            requireStyle(row.styleId)
            requireIdle(checkpoint.furnaceId)
            val retryable = checkpoint.groups.filter { it.status in RETRYABLE_GROUPS && it.id in checkpoint.requests }
            val chosen = request.groupIds?.let { ids -> retryable.filter { it.id in ids } } ?: retryable
            if (chosen.isEmpty() || (request.groupIds != null && chosen.size != request.groupIds.distinct().size)) {
                fail("run_not_retryable")
            }
            if (!request.confirmResend && chosen.any { it.status == DistillFurnaceGroupStatus.UNCONFIRMED }) {
                fail(DistillErrorCodes.UNCONFIRMED_RESULT)
            }
            val model = request.streamOverride?.let { stream ->
                (checkpoint.model ?: DistillModelSelection()).copy(streamOverride = stream)
            } ?: checkpoint.model
            val target = requireModel(model)
            val ids = chosen.map { it.id }
            // 编号须加 1，写稿的操作号随之更换，否则会命中旧回执而不写。
            val next = checkpoint.copy(groups = checkpoint.groups.map { group ->
                if (group.id !in ids) group else group.copy(
                    status = DistillFurnaceGroupStatus.QUEUED, attempt = group.attempt + 1,
                    unassignedText = "", errorCode = null, errorHttpStatus = null, canRetryNonStream = false,
                )
            })
            Triple(toRun(saveRun(row.copy(restoreGeneration = generation), next)), ids, target)
        }
        launchRun(runId, groupIds, target)
        run
    }

    suspend fun resolveConflict(
        runId: String,
        targetId: String,
        keepLockId: String?,
        keepAll: Boolean,
    ): DistillFurnaceRun = tx {
        val row = requireRun(runId)
        requireStyle(row.styleId)
        val checkpoint = readCheckpoint(row)
        val group = checkpoint.groups.firstOrNull {
            it.status == DistillFurnaceGroupStatus.CONFLICT && targetId in it.targetIds
        } ?: fail("lock_choice_invalid")
        val locks = DistillFurnaceEngine.wholeLocks(checkpoint.recipe, targetId)
            .filter { keepAll || it.id == keepLockId }
        if (locks.isEmpty()) fail("lock_choice_invalid")
        // 选择记进这一炉的投料，沿用同批材料再炼时不必重选。
        val recipe = checkpoint.recipe.copy(targets = checkpoint.recipe.targets.map { target ->
            if (target.id != targetId) target
            else target.copy(keepLockId = keepLockId.takeUnless { keepAll }, keepAllLocks = keepAll)
        })
        val settled = placeTexts(
            row.styleId, runId, group, recipe.targets.first { it.id == targetId }, checkpoint.blockIds,
            locks.map { it.text }, DistillFurnaceAction.LOCKED,
        )
        toRun(saveRun(row, checkpoint.withGroup(settled).copy(
            recipe = recipe, preview = DistillFurnaceEngine.plan(recipe).targets.map { it.preview() },
        )))
    }

    suspend fun applyOutput(runId: String, targetId: String, text: String, expectedCurrent: String): DistillFurnaceRun = tx {
        val row = requireRun(runId)
        val checkpoint = readCheckpoint(row)
        val group = checkpoint.groups.firstOrNull { targetId in it.targetIds } ?: fail("run_has_no_output")
        if (group.status.isActive) fail("furnace_busy")
        val candidates = group.outputs.filter { it.targetId == targetId }
        val output = candidates.firstOrNull { !it.applied } ?: candidates.firstOrNull() ?: fail("run_has_no_output")
        val rejected = repository.writeFurnaceBlocksInTx(
            row.styleId, Uuid.random().toString(),
            listOf(DistillBlockPatch(
                blockId = output.blockId, action = DistillBlockPatchAction.UPDATE,
                content = DistillFieldChange(base = expectedCurrent, next = text),
            )),
        ) ?: fail(DistillErrorCodes.STYLE_NOT_FOUND)
        if (rejected.isNotEmpty()) fail(DistillErrorCodes.STYLE_REVISION_CONFLICT)
        val outputs = group.outputs.map { if (it === output) it.copy(applied = true) else it }
        val complete = outputs.all { it.applied } && group.targetIds.all { id -> outputs.any { it.targetId == id } }
        toRun(saveRun(row, checkpoint.withGroup(
            if (!complete) group.copy(outputs = outputs)
            else group.copy(outputs = outputs, status = DistillFurnaceGroupStatus.DONE, errorCode = null, errorHttpStatus = null),
        )))
    }

    suspend fun getRun(runId: String): DistillFurnaceRun = tx { toRun(requireRun(runId)) }

    fun observeRun(runId: String): Flow<DistillFurnaceRun?> =
        combine(dao.observeWork(runId).distinctUntilChanged(), streamTick) { _, _ -> }
            .conflate()
            .map { tx { dao.getWork(runId)?.takeIf { it.kind == DistillWorkKind.FURNACE }?.let { toRun(it) } } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    // ---- 再炼与去处 ----

    suspend fun lockOutput(furnaceId: String, baseRevision: Long, runId: String, targetId: String): DistillFurnace =
        editFurnace(furnaceId, baseRevision) { recipe ->
            val row = requireRun(runId)
            val checkpoint = readCheckpoint(row)
            val source = checkpoint.recipe.targets.firstOrNull { it.id == targetId } ?: fail("run_has_no_output")
            val blockIds = listOfNotNull(checkpoint.blockIds[targetId]) +
                checkpoint.groups.flatMap { it.outputs }.filter { it.targetId == targetId }.map { it.blockId }
            val text = blockIds.distinct().mapNotNull { dao.getBlock(it) }
                .filter { it.styleId == row.styleId }.map { readBlob(it.contentBlobId) }
                .filter { it.isNotBlank() }.joinToString("\n\n")
            if (text.isEmpty()) fail("run_has_no_output")
            val target = recipe.targets.firstOrNull { it.id == targetId }
                ?: DistillFurnaceEngine.findTarget(recipe.targets, source.key, source.title)
            recipe.copy(
                targets = if (target == null) recipe.targets + source.copy(keepLockId = null, keepAllLocks = false) else recipe.targets,
                outputLocks = recipe.outputLocks.filterNot { it.runId == runId && it.targetId == (target ?: source).id } +
                    DistillFurnaceOutputLock(targetId = (target ?: source).id, runId = runId, text = text),
            )
        }

    suspend fun loadRun(furnaceId: String, baseRevision: Long, runId: String): DistillFurnace =
        editFurnace(furnaceId, baseRevision) { readCheckpoint(requireRun(runId)).recipe }

    suspend fun fileRun(runId: String, name: String): DistillStyleDetail = tx {
        val row = requireRun(runId)
        val style = repository.fileFurnaceStyle(row.styleId, name) ?: fail(DistillErrorCodes.STYLE_NOT_FOUND)
        dao.upsertWork(row.copy(seq = nextSeq(row)))
        style
    }

    /** 已入库的不在这里删除，返回 false。 */
    suspend fun discardRun(runId: String): Boolean {
        val filed = tx { dao.getStyle(requireRun(runId).styleId)?.unfiled != true }
        if (filed) return false
        stop(runId)
        return tx {
            val row = requireRun(runId)
            if (dao.getStyle(row.styleId)?.unfiled != true) return@tx false
            val now = clock()
            (dao.softDeleteStyle(row.styleId, now, now) > 0).also { dao.upsertWork(row.copy(seq = nextSeq(row))) }
        }
    }

    suspend fun restoreRun(runId: String): DistillFurnaceRun = tx {
        val row = requireRun(runId)
        if (dao.getStyle(row.styleId)?.unfiled == true) dao.restoreSoftDeletedStyle(row.styleId, clock())
        val next = row.copy(seq = nextSeq(row))
        dao.upsertWork(next)
        toRun(next)
    }

    // ---- 丹方 ----

    fun observeRecipes(): Flow<List<DistillRecipeSummary>> =
        dao.observeRecipes(DistillRecipeEntity.KIND_RECIPE)
            .map { rows -> rows.map(::toRecipeSummary) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    suspend fun listRecipes(): List<DistillRecipeSummary> = tx {
        dao.listRecipes(DistillRecipeEntity.KIND_RECIPE).map { toRecipeSummary(it) }
    }

    suspend fun getRecipe(id: String): DistillRecipeDetail = tx { toRecipeDetail(requireRecipe(id)) }

    suspend fun saveRecipe(request: DistillRecipeSave): DistillRecipeDetail = tx {
        val fingerprint = fingerprint(request)
        replay("recipe", request.operationId, fingerprint)?.let { return@tx toRecipeDetail(requireRecipe(it.targetId)) }
        val furnace = requireFurnace(request.furnaceId)
        val row = request.recipeId?.let { requireRecipe(it) }
        if (row != null && row.revision != request.baseRevision) fail("recipe_revision_conflict")
        val saved = putRecipe(
            (row ?: newRow(DistillRecipeEntity.KIND_RECIPE)).copy(name = request.name.trim()), readRecipe(furnace),
        )
        dao.putRecipe(furnace.copy(recipeId = saved.id, name = saved.name))
        remember("recipe", request.operationId, saved.id, fingerprint)
        toRecipeDetail(saved)
    }

    suspend fun renameRecipe(id: String, baseRevision: Long, name: String): DistillRecipeDetail = tx {
        val row = requireRecipe(id)
        if (row.revision != baseRevision) fail("recipe_revision_conflict")
        val renamed = row.copy(name = name.trim(), revision = row.revision + 1L, updatedAt = clock())
        dao.putRecipe(renamed)
        toRecipeDetail(renamed)
    }

    suspend fun duplicateRecipe(id: String, name: String, operationId: String): DistillRecipeDetail = tx {
        val fingerprint = fingerprint(listOf(id, name))
        replay("recipe", operationId, fingerprint)?.let { return@tx toRecipeDetail(requireRecipe(it.targetId)) }
        val copy = putRecipe(
            newRow(DistillRecipeEntity.KIND_RECIPE).copy(name = name.trim()), readRecipe(requireRecipe(id)),
        )
        remember("recipe", operationId, copy.id, fingerprint)
        toRecipeDetail(copy)
    }

    suspend fun deleteRecipe(id: String): Boolean = tx {
        val row = activeRow(id, DistillRecipeEntity.KIND_RECIPE) ?: return@tx false
        val now = clock()
        dao.putRecipe(row.copy(deletedAt = now, updatedAt = now))
        true
    }

    suspend fun restoreRecipe(id: String): DistillRecipeDetail = tx {
        val row = dao.getRecipe(id)?.takeIf { it.kind == DistillRecipeEntity.KIND_RECIPE } ?: fail("recipe_not_found")
        val restored = if (row.deletedAt == null) row else row.copy(deletedAt = null, updatedAt = clock())
        dao.putRecipe(restored)
        toRecipeDetail(restored)
    }

    /** 总是新建一炉。跟随项的新副本写回丹方，不升修订号。 */
    suspend fun loadRecipe(id: String): DistillFurnaceLoaded = tx {
        val row = requireRecipe(id)
        val saved = readRecipe(row)
        val resolved = followSources(saved)
        if (resolved.recipe != saved) putRecipe(row, resolved.recipe, touch = false)
        val furnace = putRecipe(
            newRow(DistillRecipeEntity.KIND_FURNACE).copy(name = row.name, recipeId = row.id), resolved.recipe,
        )
        DistillFurnaceLoaded(toFurnace(furnace), resolved.notices)
    }

    /** 重放时内容编号会重新生成，所以只按操作号认定同一次导入。 */
    internal suspend fun importRecipe(name: String, recipe: DistillFurnaceRecipe, operationId: String): DistillRecipeDetail = tx {
        replay("recipe-import", operationId, "")?.let { return@tx toRecipeDetail(requireRecipe(it.targetId)) }
        val saved = putRecipe(newRow(DistillRecipeEntity.KIND_RECIPE).copy(name = name.trim()), recipe)
        remember("recipe-import", operationId, saved.id, "")
        toRecipeDetail(saved)
    }

    // ---- 启动核对 ----

    suspend fun reconcile() = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            val generation = restoreGenerationProvider()
            if (reconciledGeneration == generation) return@withLock
            database.withTransaction {
                val now = clock()
                for (row in dao.listAllWorkByKind(DistillWorkKind.FURNACE)) {
                    if (row.isActiveRun() && (row.processToken != processToken || row.restoreGeneration != generation)) {
                        freezeInTx(dao, row, now)
                    }
                }
            }
            reconciledGeneration = generation
        }
    }

    // ---- 读写记录 ----

    private suspend fun readBlob(blobId: String): String = DistillChunkCodec.readBlob(dao, blobId)

    private suspend fun activeRow(id: String, kind: String): DistillRecipeEntity? =
        dao.getRecipe(id)?.takeIf { it.kind == kind && it.deletedAt == null }

    private suspend fun requireFurnace(id: String): DistillRecipeEntity =
        activeRow(id, DistillRecipeEntity.KIND_FURNACE) ?: fail("furnace_not_found")

    private suspend fun requireRecipe(id: String): DistillRecipeEntity =
        activeRow(id, DistillRecipeEntity.KIND_RECIPE) ?: fail("recipe_not_found")

    private suspend fun requireRun(id: String): DistillWorkEntity =
        dao.getWork(id)?.takeIf { it.kind == DistillWorkKind.FURNACE } ?: fail("run_not_found")

    /** 只认本进程、本次恢复之后发起的执行。 */
    private suspend fun ownedRun(id: String): DistillWorkEntity? = dao.getWork(id)?.takeIf {
        it.kind == DistillWorkKind.FURNACE && it.processToken == processToken &&
            it.restoreGeneration == restoreGenerationProvider()
    }

    private suspend fun readRecipe(row: DistillRecipeEntity): DistillFurnaceRecipe =
        JsonInstant.decodeFromString(readBlob(row.payloadBlobId))

    private fun newRow(kind: String): DistillRecipeEntity {
        val now = clock()
        return DistillRecipeEntity(id = Uuid.random().toString(), kind = kind, revision = 0L, createdAt = now, updatedAt = now)
    }

    private suspend fun putRecipe(
        row: DistillRecipeEntity,
        recipe: DistillFurnaceRecipe,
        touch: Boolean = true,
    ): DistillRecipeEntity {
        val normalized = DistillFurnaceEngine.normalize(recipe)
        val next = row.copy(
            revision = if (touch) row.revision + 1L else row.revision,
            summaryJson = JsonInstant.encodeToString(
                RowSummary(normalized.items.map { it.title }, normalized.items.count { it.follow }),
            ),
            payloadBlobId = DistillChunkCodec.writeBlob(
                dao, JsonInstant.encodeBuffered(DistillFurnaceRecipe.serializer(), normalized),
            ),
            updatedAt = if (touch) clock() else row.updatedAt,
        )
        dao.putRecipe(next)
        DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
        return next
    }

    private suspend fun defaultRecipe(): DistillFurnaceRecipe {
        val template = resolveTemplate(repository.getConfig().defaultTemplateId)
        return DistillFurnaceRecipe(
            targets = DistillFurnaceEngine.targetsOf(template),
            templateId = template.id,
            outputFormat = outputFormatOf(template),
        )
    }

    private suspend fun resolveTemplate(id: String): DistillTemplate =
        templateLoader.resolveTemplate(id, repository.listUserTemplates())

    /** 内置模板不带格式，用用户的默认格式。 */
    private suspend fun outputFormatOf(template: DistillTemplate): DistillOutputFormat =
        if (template.builtIn) repository.getConfig().defaultOutputFormat else template.outputFormat

    private suspend fun readCheckpoint(row: DistillWorkEntity): FurnaceCheckpoint =
        decodeCheckpoint(dao, row) ?: fail("run_not_found")

    private fun nextSeq(row: DistillWorkEntity): Long =
        maxOf(row.seq + 1L, (runs[row.id]?.seq?.get() ?: 0L) + 1L, clock())

    /** 序号以时间为底，流式更新、落盘和重启之后都只增不减，客户端据此丢弃旧结果。 */
    private suspend fun saveRun(row: DistillWorkEntity, checkpoint: FurnaceCheckpoint): DistillWorkEntity {
        val status = DistillFurnaceEngine.runStatus(checkpoint.groups)
        val firstComplete = status == DistillFurnaceRunStatus.COMPLETED && !checkpoint.versionSaved
        if (firstComplete) {
            val texts = checkpoint.groups.flatMap { it.outputs }
                .filter { output -> output.applied && output.issues.all { it.problem == DistillFurnaceLockProblem.MOVED } }
                .associate { it.blockId to it.text }
            repository.saveFurnaceVersionInTx(row.styleId, texts)
        }
        val next = row.copy(
            status = status.wireValue,
            seq = nextSeq(row),
            payloadBlobId = DistillChunkCodec.writeBlob(
                dao,
                JsonInstant.encodeBuffered(
                    FurnaceCheckpoint.serializer(),
                    checkpoint.copy(versionSaved = checkpoint.versionSaved || firstComplete),
                ),
            ),
            updatedAt = clock(),
            processToken = if (status.isActive) processToken else "",
        )
        dao.upsertWork(next)
        DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
        briefs.remove(row.payloadBlobId)
        return next
    }

    private suspend fun brief(row: DistillWorkEntity): RunBrief? =
        briefs[row.payloadBlobId] ?: decodeCheckpoint(dao, row)?.let { checkpoint ->
            RunBrief(
                ordinal = checkpoint.ordinal,
                groupsDone = checkpoint.groups.count { it.status == DistillFurnaceGroupStatus.DONE },
                groupsTotal = checkpoint.groups.size,
                errorCode = checkpoint.errorCode,
                createdAt = checkpoint.createdAt,
            )
        }?.also { briefs[row.payloadBlobId] = it }

    private suspend fun toSummary(row: DistillWorkEntity, furnaceId: String): DistillFurnaceRunSummary? {
        val brief = brief(row) ?: return null
        val style = dao.getStyle(row.styleId) ?: return null
        return DistillFurnaceRunSummary(
            runId = row.id, furnaceId = furnaceId, styleId = row.styleId, ordinal = brief.ordinal,
            status = DistillFurnaceRunStatus.fromWire(row.status),
            seq = maxOf(row.seq, runs[row.id]?.seq?.get() ?: 0L),
            filed = !style.unfiled, styleDeleted = style.deletedAt != null, name = style.name,
            groupsDone = brief.groupsDone, groupsTotal = brief.groupsTotal, errorCode = brief.errorCode,
            createdAt = brief.createdAt, updatedAt = row.updatedAt,
        )
    }

    private suspend fun toRun(row: DistillWorkEntity): DistillFurnaceRun {
        val checkpoint = readCheckpoint(row)
        return DistillFurnaceRun(
            summary = toSummary(row, checkpoint.furnaceId) ?: fail("run_not_found"),
            recipe = checkpoint.recipe,
            preview = checkpoint.preview,
            groups = checkpoint.groups,
            streaming = if (row.isActiveRun()) runs[row.id]?.texts?.toMap().orEmpty() else emptyMap(),
        )
    }

    private suspend fun toFurnace(row: DistillRecipeEntity): DistillFurnace = DistillFurnace(
        id = row.id,
        revision = row.revision,
        recipeId = row.recipeId,
        name = row.name,
        recipe = readRecipe(row),
        // 放弃的不列出，入库后又从文风库删除的仍列出，文字取自炉记录。
        runs = dao.listFurnaceWork(row.id).mapNotNull { toSummary(it, row.id) }
            .filter { it.filed || !it.styleDeleted }.sortedByDescending { it.ordinal },
        updatedAt = row.updatedAt,
    )

    private fun toRecipeSummary(row: DistillRecipeEntity): DistillRecipeSummary {
        val summary = JsonInstant.decodeFromString<RowSummary>(row.summaryJson)
        return DistillRecipeSummary(row.id, row.revision, row.name, summary.itemTitles, summary.followCount, row.updatedAt)
    }

    private suspend fun toRecipeDetail(row: DistillRecipeEntity) =
        DistillRecipeDetail(row.id, row.revision, row.name, readRecipe(row), row.updatedAt)

    private inline fun <reified T> fingerprint(value: T): String =
        DistillEntityCodec.sha256Hex(JsonInstant.encodeBuffered(serializer<T>(), value))

    private suspend fun replay(action: String, operationId: String, fingerprint: String): DistillOperationEntity? {
        if (operationId.isBlank()) fail(DistillErrorCodes.OPERATION_CONFLICT)
        val receipt = dao.getOperation("$OPERATION_DOMAIN:$action:$operationId") ?: return null
        if (receipt.restoreGeneration != restoreGenerationProvider()) fail(DistillErrorCodes.RESTORE_GENERATION_CHANGED)
        if (receipt.fingerprint != fingerprint) fail(DistillErrorCodes.OPERATION_CONFLICT)
        return receipt
    }

    private suspend fun remember(
        action: String,
        operationId: String,
        targetId: String,
        fingerprint: String,
        payload: String = "",
    ) {
        val now = clock()
        dao.upsertOperation(DistillOperationEntity(
            operationId = "$OPERATION_DOMAIN:$action:$operationId", domain = OPERATION_DOMAIN, targetId = targetId,
            restoreGeneration = restoreGenerationProvider(), fingerprint = fingerprint,
            status = DistillOperationStatus.APPLIED.name, payloadBlobId = DistillChunkCodec.writeBlob(dao, payload),
            createdAt = now, updatedAt = now,
        ))
    }

    companion object {
        private fun DistillWorkEntity.isActiveRun(): Boolean = DistillFurnaceRunStatus.fromWire(status).isActive

        private suspend fun decodeCheckpoint(dao: DistillDao, row: DistillWorkEntity): FurnaceCheckpoint? =
            DistillChunkCodec.readBlob(dao, row.payloadBlobId).takeIf { it.isNotBlank() }?.let { raw ->
                runCatching { JsonInstant.decodeFromString<FurnaceCheckpoint>(raw) }.getOrNull()
            }

        /** 备份副本与启动核对共用：没有进程在跑的一炉不能再显示运行中，也不自动重发。 */
        internal suspend fun freezeInTx(dao: DistillDao, row: DistillWorkEntity, now: Long) {
            if (!row.isActiveRun()) {
                if (row.processToken.isNotEmpty()) dao.upsertWork(row.copy(processToken = ""))
                return
            }
            val checkpoint = decodeCheckpoint(dao, row)?.interrupt(DistillErrorCodes.PROCESS_INTERRUPTED)
            val status = checkpoint?.let { DistillFurnaceEngine.runStatus(it.groups) }
                ?: DistillFurnaceRunStatus.NEEDS_VERIFICATION
            val blobId = checkpoint?.let {
                DistillChunkCodec.writeBlob(dao, JsonInstant.encodeBuffered(FurnaceCheckpoint.serializer(), it))
            } ?: row.payloadBlobId
            dao.upsertWork(row.copy(
                status = status.wireValue, seq = maxOf(row.seq + 1L, now), payloadBlobId = blobId,
                updatedAt = now, processToken = "",
            ))
            if (blobId != row.payloadBlobId) DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
        }
    }
}
