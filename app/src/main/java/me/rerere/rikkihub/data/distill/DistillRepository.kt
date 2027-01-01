package me.rerere.rikkihub.data.distill

import androidx.room.withTransaction
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.mutation.MutationConflictException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import kotlin.uuid.Uuid

/**
 * Single authoritative persistence repository for the Distill domain shared by mobile Compose,
 * Ktor Web routes, job orchestration, cover lifecycle, and assistant merge services.
 *
 * Concurrency & snapshot invariants:
 * - Every multi-table read or blob-backed read runs inside a single Room WAL transaction
 *   ([withReadSnapshot]) so entity rows and their referenced `distill_text_chunk` rows always come
 *   from the same consistent SQLite snapshot (immune to concurrent edits deleting old chunks).
 * - Config is unified under single key [DEFAULT_CONFIG_KEY] (`"default"`), modified field-by-field
 *   inside a transaction, and bumps `revision` at most once per mutation.
 * - Style, template, version, and candidate mutations carry `operationId` receipts scoped by
 *   `restoreGeneration` so retries replay the original result and restored backups never replay
 *   stale pre-restore writes.
 */
class DistillRepository(
    private val database: AppDatabase,
    private val dao: DistillDao = database.distillDao(),
    private val restoreGeneration: () -> String = { "" },
    private val clock: () -> Long = System::currentTimeMillis,
    private val settingsStore: SettingsStore? = null,
) {
    private val unreadableGenerationScope: String = "!unreadable:${Uuid.random()}"

    // ---- Reusable transactional snapshot & chunk primitives ----

    /**
     * Strict read of storage restore generation (`""` ONLY on initial install when no generation
     * file exists; throws on actual file read or format errors).
     */
    fun currentRestoreGeneration(): String = restoreGeneration()

    /**
     * Distinguishes initial install (`""`), healthy post-restore (`<uuid>`), and actual read/parse
     * error (`null`, never conflated with `""`).
     */
    fun readRestoreGenerationOrNull(): String? = try {
        restoreGeneration()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Throwable) {
        null
    }

    /**
     * Scopes local Room operation receipts so actual generation read errors never match
     * initial-install (`""`) or prior-restore UUID receipts and never block unrelated normal draft
     * reads, writes, or same-process retries.
     */
    private fun resolveOperationGeneration(): String =
        readRestoreGenerationOrNull() ?: unreadableGenerationScope

    private suspend fun operationInGeneration(key: String, generation: String): DistillOperationEntity? {
        val receipt = dao.getOperation(key) ?: return null
        require(receipt.restoreGeneration == generation) { "Storage restored. Refresh before retrying." }
        return receipt
    }

    private suspend fun persistOperationInTx(
        existingOp: DistillOperationEntity?,
        nextOp: DistillOperationEntity,
        gen: String,
    ) {
        if (gen == unreadableGenerationScope &&
            existingOp != null &&
            existingOp.restoreGeneration != unreadableGenerationScope
        ) {
            if (nextOp.payloadBlobId.isNotBlank() && nextOp.payloadBlobId != existingOp.payloadBlobId) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, nextOp.payloadBlobId)
            }
            return
        }
        val oldOpBlob = existingOp?.payloadBlobId
        dao.upsertOperation(nextOp)
        if (!oldOpBlob.isNullOrBlank() && oldOpBlob != nextOp.payloadBlobId) {
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldOpBlob)
        }
    }

    /** Execute a consistent read snapshot inside a single Room WAL transaction on IO. */
    suspend fun <T> withReadSnapshot(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        database.withTransaction { block() }
    }

    /** Read a full chunked text blob inside a consistent read snapshot. */
    suspend fun readBlob(blobId: String?): String = withReadSnapshot {
        DistillChunkCodec.readBlob(dao, blobId)
    }

    /** Read a UTF-16 half-open `[startOffset, endOffset)` slice of a chunked text blob. */
    suspend fun readBlobSlice(blobId: String?, startOffset: Int, endOffset: Int): String =
        withReadSnapshot {
            DistillChunkCodec.readBlobSlice(dao, blobId, startOffset, endOffset)
        }

    /** Reusable inside an existing Room transaction (caller owns transaction boundary). */
    suspend fun writeBlobInTransaction(text: String): String = DistillChunkCodec.writeBlob(dao, text)

    /** Reusable inside an existing Room transaction (caller owns transaction boundary). */
    suspend fun readBlobInTransaction(blobId: String?): String = DistillChunkCodec.readBlob(dao, blobId)

    /** Reusable inside an existing Room transaction (caller owns transaction boundary). */
    suspend fun readBlobSliceInTransaction(blobId: String?, startOffset: Int, endOffset: Int): String =
        DistillChunkCodec.readBlobSlice(dao, blobId, startOffset, endOffset)

    /** Reusable inside an existing Room transaction (caller owns transaction boundary). */
    suspend fun deleteBlobIfUnreferencedInTransaction(blobId: String?) =
        DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)

    // ---- Backup, live-data & cover references (for E) ----

    suspend fun hasLiveData(): Boolean = withContext(Dispatchers.IO) { dao.hasLiveData() }

    suspend fun countActiveStyles(): Int = withContext(Dispatchers.IO) { dao.countActiveStyles() }

    suspend fun countUserTemplates(): Int = withContext(Dispatchers.IO) { dao.countUserTemplates() }

    suspend fun referencedCoverIds(): Set<String> = withContext(Dispatchers.IO) {
        dao.allReferencedCoverIds().toSet()
    }

    // ---- Config (single canonical key "default", field-level compare & merge, single revision bump) ----

    fun observeConfig(): Flow<DistillConfig> = dao.observeConfig(DEFAULT_CONFIG_KEY).map { entity ->
        DistillEntityCodec.decodeConfigEntity(entity)
    }

    suspend fun getConfig(): DistillConfig = withContext(Dispatchers.IO) {
        DistillEntityCodec.decodeConfigEntity(dao.getConfig(DEFAULT_CONFIG_KEY))
    }

    /**
     * Merge only explicitly specified fields of [patch] onto the latest persisted config inside a
     * single transaction. Unchanged writes return current config without bumping revision.
     */
    suspend fun patchConfig(patch: DistillConfigPatch): DistillConfig = updateConfig { current ->
        DistillEntityCodec.applyConfigPatch(current, patch)
    }

    /**
     * Compare-and-update [DistillConfig] under the single canonical `"default"` key inside ONE
     * Room transaction:
     * - Re-reads the latest `"default"` row;
     * - Compares ONLY the fields explicitly present in [patch] against [base] (distinguishing
     *   explicit clear vs omitted via [DistillConfigPatch.updateDefaultModel] and
     *   [DistillConfigPatch.updateLastMergeAssistantId]);
     * - Concurrent writes to different fields both survive; same-field conflicts are NOT
     *   overwritten unless listed in [forceOverwriteFields], returning `(base, current, proposed)`;
     * - Bumps `revision` at most once when at least one business field actually changes.
     */
    suspend fun updateConfig(
        base: DistillConfig,
        patch: DistillConfigPatch,
        forceOverwriteFields: Set<String> = emptySet(),
    ): DistillConfigUpdateResult = withContext(Dispatchers.IO) {
        val now = clock()
        database.withTransaction {
            val existingEntity = dao.getConfig(DEFAULT_CONFIG_KEY)
            val current = DistillEntityCodec.decodeConfigEntity(existingEntity)
            val baseRevision = existingEntity?.let { maxOf(it.revision, current.revision) } ?: current.revision

            val appliedFields = ArrayList<String>()
            val conflicts = ArrayList<DistillFieldConflict>()

            var applyTemplateId: String? = null
            var applyOutputFormat: DistillOutputFormat? = null
            var applyUpdateDefaultModel = false
            var applyDefaultModel: DistillModelSelection? = null
            var applyUpdateLastMergeAssistantId = false
            var applyLastMergeAssistantId: String? = null
            var applyMobileLibraryColumns: Int? = null
            var applyWebLibraryColumns: Int? = null

            fun <T> compareField(
                fieldName: String,
                currentVal: T,
                baseVal: T,
                proposedVal: T,
                encode: (T) -> String,
                onApply: (T) -> Unit,
            ) {
                if (currentVal == proposedVal) return
                if (currentVal == baseVal || fieldName in forceOverwriteFields) {
                    onApply(proposedVal)
                    appliedFields.add(fieldName)
                } else {
                    conflicts.add(
                        DistillFieldConflict(
                            field = fieldName,
                            baseJson = encode(baseVal),
                            currentJson = encode(currentVal),
                            proposedJson = encode(proposedVal),
                        )
                    )
                }
            }

            patch.defaultTemplateId?.takeIf { it.isNotBlank() }?.let { nextTemplateId ->
                compareField(
                    fieldName = "defaultTemplateId",
                    currentVal = current.defaultTemplateId,
                    baseVal = base.defaultTemplateId,
                    proposedVal = nextTemplateId,
                    encode = { JsonInstant.encodeToString(it) },
                ) { applyTemplateId = it }
            }
            patch.defaultOutputFormat?.let { nextFormat ->
                compareField(
                    fieldName = "defaultOutputFormat",
                    currentVal = current.defaultOutputFormat,
                    baseVal = base.defaultOutputFormat,
                    proposedVal = nextFormat,
                    encode = { JsonInstant.encodeToString(it) },
                ) { applyOutputFormat = it }
            }
            if (patch.updateDefaultModel) {
                compareField(
                    fieldName = "defaultModel",
                    currentVal = current.defaultModel,
                    baseVal = base.defaultModel,
                    proposedVal = patch.defaultModel,
                    encode = { JsonInstant.encodeToString(it) },
                ) {
                    applyUpdateDefaultModel = true
                    applyDefaultModel = it
                }
            }
            if (patch.updateLastMergeAssistantId) {
                val curTarget = current.lastMergeAssistantId?.takeIf { it.isNotBlank() }
                val baseTarget = base.lastMergeAssistantId?.takeIf { it.isNotBlank() }
                val nextTarget = patch.lastMergeAssistantId?.takeIf { it.isNotBlank() }
                compareField(
                    fieldName = "lastMergeAssistantId",
                    currentVal = curTarget,
                    baseVal = baseTarget,
                    proposedVal = nextTarget,
                    encode = { JsonInstant.encodeToString(it) },
                ) {
                    applyUpdateLastMergeAssistantId = true
                    applyLastMergeAssistantId = it
                }
            }
            patch.mobileLibraryColumns?.let { rawCols ->
                compareField(
                    fieldName = "mobileLibraryColumns",
                    currentVal = current.mobileLibraryColumns.coerceIn(1, 2),
                    baseVal = base.mobileLibraryColumns.coerceIn(1, 2),
                    proposedVal = rawCols.coerceIn(1, 2),
                    encode = { JsonInstant.encodeToString(it) },
                ) { applyMobileLibraryColumns = it }
            }
            patch.webLibraryColumns?.let { rawCols ->
                compareField(
                    fieldName = "webLibraryColumns",
                    currentVal = current.webLibraryColumns.coerceIn(1, 2),
                    baseVal = base.webLibraryColumns.coerceIn(1, 2),
                    proposedVal = rawCols.coerceIn(1, 2),
                    encode = { JsonInstant.encodeToString(it) },
                ) { applyWebLibraryColumns = it }
            }

            val effectivePatch = DistillConfigPatch(
                defaultTemplateId = applyTemplateId,
                defaultOutputFormat = applyOutputFormat,
                updateDefaultModel = applyUpdateDefaultModel,
                defaultModel = applyDefaultModel,
                updateLastMergeAssistantId = applyUpdateLastMergeAssistantId,
                lastMergeAssistantId = applyLastMergeAssistantId,
                mobileLibraryColumns = applyMobileLibraryColumns,
                webLibraryColumns = applyWebLibraryColumns,
            )
            val candidate = DistillEntityCodec.applyConfigPatch(current, effectivePatch)
            val finalConfig = if (appliedFields.isNotEmpty() && !DistillEntityCodec.configBusinessEquals(current, candidate)) {
                val next = candidate.copy(
                    revision = baseRevision + 1L,
                    updatedAt = now,
                )
                dao.upsertConfig(
                    DistillConfigEntity(
                        configKey = DEFAULT_CONFIG_KEY,
                        revision = next.revision,
                        payloadJson = JsonInstant.encodeToString(next),
                        updatedAt = now,
                    )
                )
                next
            } else {
                current.copy(revision = baseRevision)
            }

            if (conflicts.isEmpty()) {
                DistillConfigUpdateResult.Applied(
                    config = finalConfig,
                    appliedFields = appliedFields,
                )
            } else {
                DistillConfigUpdateResult.PartialConflict(
                    config = finalConfig,
                    appliedFields = appliedFields,
                    conflicts = conflicts,
                )
            }
        }
    }

    /**
     * Transactional read-modify-write for [DistillConfig] under [DEFAULT_CONFIG_KEY].
     * Compares business fields (ignoring `revision`/`updatedAt`) and guarantees `revision`
     * increments at most once per call even if [transform] also adjusts `revision`.
     */
    suspend fun updateConfig(transform: (DistillConfig) -> DistillConfig): DistillConfig =
        withContext(Dispatchers.IO) {
            val now = clock()
            database.withTransaction {
                val existingEntity = dao.getConfig(DEFAULT_CONFIG_KEY)
                val current = DistillEntityCodec.decodeConfigEntity(existingEntity)
                val baseRevision = existingEntity?.let { maxOf(it.revision, current.revision) } ?: current.revision
                val candidate = transform(current).let {
                    it.copy(
                        defaultTemplateId = it.defaultTemplateId.ifBlank { current.defaultTemplateId },
                        mobileLibraryColumns = it.mobileLibraryColumns.coerceIn(1, 2),
                        webLibraryColumns = it.webLibraryColumns.coerceIn(1, 2),
                    )
                }
                if (DistillEntityCodec.configBusinessEquals(current, candidate)) {
                    return@withTransaction current.copy(revision = baseRevision)
                }
                val next = candidate.copy(
                    revision = baseRevision + 1L,
                    updatedAt = now,
                )
                dao.upsertConfig(
                    DistillConfigEntity(
                        configKey = DEFAULT_CONFIG_KEY,
                        revision = next.revision,
                        payloadJson = JsonInstant.encodeToString(next),
                        updatedAt = now,
                    )
                )
                next
            }
        }

    // ---- Library, search & tags ----

    fun observeAttentionJobs(): Flow<List<DistillJobBrief>> =
        dao.observeAttentionJobs().map { rows ->
            val effective = if (rows.any { it.isResolvableAttentionJob() }) {
                withReadSnapshot { dao.listEffectiveAttentionJobsInTx() }
            } else {
                rows
            }
            effective.map(DistillEntityCodec::entityToJobBrief)
        }

    suspend fun listAttentionJobs(): List<DistillJobBrief> = withReadSnapshot {
        dao.listEffectiveAttentionJobsInTx().map(DistillEntityCodec::entityToJobBrief)
    }

    fun observeLibrary(query: DistillLibraryQuery = DistillLibraryQuery()): Flow<List<DistillStyleSummary>> =
        combine(
            dao.observeActiveStyles(),
            dao.observeAttentionJobs(),
        ) { styles, jobs ->
            val effectiveJobs = if (jobs.any { it.isResolvableAttentionJob() }) {
                withReadSnapshot { dao.listEffectiveAttentionJobsInTx() }
            } else {
                jobs
            }
            val jobByStyle = latestJobBriefByStyle(effectiveJobs)
            val matchedIds = if (query.searchQuery.isNotBlank()) {
                searchActiveStyleIds(query.searchQuery)
            } else null
            filterAndSortLibrary(
                styles = styles.map { DistillEntityCodec.entityToStyleSummary(it, jobByStyle[it.id]) },
                query = query,
                searchMatchedIds = matchedIds,
            )
        }

    suspend fun listLibrary(query: DistillLibraryQuery = DistillLibraryQuery()): List<DistillStyleSummary> =
        withReadSnapshot {
            val styles = dao.listActiveStyles()
            val jobByStyle = latestJobBriefByStyle(dao.listEffectiveAttentionJobsInTx())
            val matchedIds = if (query.searchQuery.isNotBlank()) {
                searchActiveStyleIdsLocked(query.searchQuery, styles)
            } else null
            filterAndSortLibrary(
                styles = styles.map { DistillEntityCodec.entityToStyleSummary(it, jobByStyle[it.id]) },
                query = query,
                searchMatchedIds = matchedIds,
            )
        }

    suspend fun searchActiveStyleIds(rawQuery: String): Set<String> = withReadSnapshot {
        searchActiveStyleIdsLocked(rawQuery, dao.listActiveStyles())
    }

    fun observeAllTags(): Flow<List<String>> = dao.observeActiveStyles().map { styles ->
        collectSortedTags(styles)
    }

    suspend fun listAllTags(): List<String> = withContext(Dispatchers.IO) {
        collectSortedTags(dao.listActiveStyles())
    }

    // ---- Consistent transactional snapshot reads for style / blocks / source / version / template / candidate / job ----

    private data class StyleDetailProjection(
        val restoreGeneration: String,
        val style: DistillStyleEntity,
        val blocks: List<DistillBlockEntity>,
        val latestSource: DistillSourceEntity?,
        val pendingCandidates: Int,
        val versionCount: Int,
        val activeJob: DistillJobBrief?,
    )

    fun observeStyleDetail(
        styleId: String,
        includeSourceText: Boolean = true,
    ): Flow<DistillStyleDetail?> = flow {
        var hasEmitted = false
        var lastEmitted: DistillStyleDetail? = null
        var lastProjection: StyleDetailProjection? = null
        var cachedGeneration: String? = null
        val blobCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
            var totalChars: Int = 0

            fun getCached(blobId: String): String? = super.get(blobId)

            fun putCached(blobId: String, value: String) {
                if (value.length > MAX_STYLE_DETAIL_CACHED_SINGLE_BLOB_CHARS) return
                val previous = super.put(blobId, value)
                if (previous != null) {
                    totalChars -= previous.length
                }
                totalChars += value.length
                val iterator = entries.iterator()
                while (iterator.hasNext() &&
                    (size > MAX_STYLE_DETAIL_CACHED_BLOBS || totalChars > MAX_STYLE_DETAIL_CACHED_TOTAL_CHARS)
                ) {
                    val eldest = iterator.next()
                    if (eldest.key == blobId) continue
                    totalChars -= eldest.value.length
                    iterator.remove()
                }
            }

            fun clearAll() {
                clear()
                totalChars = 0
            }
        }

        // Listen strictly to the 7 authoritative style-detail tables; NEVER distill_job_preview or distill_text_chunk.
        database.invalidationTracker.createFlow(
            "distill_style",
            "distill_block",
            "distill_source",
            "distill_version",
            "distill_job",
            "distill_candidate",
            "distill_operation",
        ).conflate().collect {
            val outcome = withReadSnapshot {
                val row = dao.getStyle(styleId)
                if (row == null || row.deletedAt != null) {
                    return@withReadSnapshot Pair<StyleDetailProjection?, DistillStyleDetail?>(null, null)
                }
                val gen = resolveOperationGeneration()
                val blocks = dao.listBlocks(styleId)
                val latestSource = dao.getLatestSourceForStyle(styleId)
                val pendingCandidates = dao.countPendingCandidates(styleId)
                val versionCount = dao.countVersions(styleId)
                val activeJob = resolveActiveJobBriefLocked(row)
                val projection = StyleDetailProjection(
                    restoreGeneration = gen,
                    style = row,
                    blocks = blocks,
                    latestSource = latestSource,
                    pendingCandidates = pendingCandidates,
                    versionCount = versionCount,
                    activeJob = activeJob,
                )
                if (hasEmitted && projection == lastProjection) {
                    return@withReadSnapshot null
                }
                if (cachedGeneration != gen) {
                    blobCache.clearAll()
                    cachedGeneration = gen
                }
                val detail = buildStyleDetailLocked(
                    entity = row,
                    includeSourceText = includeSourceText,
                    overrideActiveJob = activeJob,
                    readBlob = { blobId ->
                        if (blobId.isNullOrBlank()) {
                            ""
                        } else {
                            blobCache.getCached(blobId) ?: DistillChunkCodec.readBlob(dao, blobId).also { text ->
                                blobCache.putCached(blobId, text)
                            }
                        }
                    },
                    preloadedBlocks = blocks,
                    preloadedSource = latestSource,
                    hasPreloadedSource = true,
                    preloadedPendingCandidates = pendingCandidates,
                    preloadedVersionCount = versionCount,
                )
                Pair<StyleDetailProjection?, DistillStyleDetail?>(projection, detail)
            }
            if (outcome != null) {
                val (projection, detail) = outcome
                if (projection == null) {
                    lastProjection = null
                    blobCache.clearAll()
                } else {
                    lastProjection = projection
                }
                if (!hasEmitted || detail != lastEmitted) {
                    hasEmitted = true
                    lastEmitted = detail
                    emit(detail)
                }
            }
        }
    }

    suspend fun styleExists(styleId: String): Boolean = withContext(Dispatchers.IO) {
        val row = dao.getStyle(styleId) ?: return@withContext false
        row.deletedAt == null
    }

    suspend fun getStyleDetail(
        styleId: String,
        includeSourceText: Boolean = true,
        activeJob: DistillJobBrief? = null,
    ): DistillStyleDetail? = withReadSnapshot {
        val row = dao.getStyle(styleId) ?: return@withReadSnapshot null
        if (row.deletedAt != null) return@withReadSnapshot null
        buildStyleDetailLocked(row, includeSourceText = includeSourceText, overrideActiveJob = activeJob)
    }

    suspend fun getStyleBlocks(styleId: String): List<DistillBlock> = withReadSnapshot {
        dao.listBlocks(styleId).map { loadBlockLocked(it) }
    }

    suspend fun getSource(sourceId: String): DistillSource? = withReadSnapshot {
        val entity = dao.getSource(sourceId) ?: return@withReadSnapshot null
        loadSourceLocked(entity, includeContent = true)
    }

    suspend fun getSourceSlice(sourceId: String, selection: DistillTextSelection): String? =
        withReadSnapshot {
            val entity = dao.getSource(sourceId) ?: return@withReadSnapshot null
            if (selection.sourceId != entity.id || selection.sourceVersion != entity.version) return@withReadSnapshot null
            val norm = selection.normalized()
            DistillChunkCodec.readBlobSlice(dao, entity.contentBlobId, norm.startOffset, norm.endOffset)
        }

    // ---- Style CRUD ----

    suspend fun createStyle(request: DistillCreateStyleRequest): DistillStyleDetail =
        withContext(Dispatchers.IO) {
            val now = clock()
            val gen = resolveOperationGeneration()
            val opKey = "$DISTILL_OP_STYLE_CREATE:${request.operationId}"
            database.withTransaction {
                createStyleInTx(
                    request = request,
                    opKey = opKey,
                    opDomain = DISTILL_OP_STYLE_CREATE,
                    gen = gen,
                    now = now,
                )
            }
        }

    internal suspend fun importStyleFile(
        request: DistillStyleImport,
        fingerprint: String,
        coverId: String?,
    ): String = database.withTransaction {
        val generation = resolveOperationGeneration()
        val domain = "style_import"
        val opKey = "$domain:${request.operationId}"
        operationInGeneration(opKey, generation)?.let { receipt ->
            require(receipt.fingerprint == fingerprint)
            return@withTransaction receipt.targetId
        }
        val now = clock()
        val file = request.preview.document
        val blocks = file.blocks.mapIndexed { index, item ->
            DistillBlock(
                title = item.title,
                key = item.key?.takeIf(DistillBlockKey::isBuiltIn),
                content = item.content,
                enabled = item.enabled,
                orderIndex = index,
                formatOverride = item.formatOverride,
            )
        }
        val styleId = if (request.targetId == null) {
            createStyleInTx(
                request = DistillCreateStyleRequest(
                    name = file.name,
                    summary = file.summary,
                    sourceMeta = file.sourceMeta,
                    tags = file.tags,
                    coverId = coverId,
                    blocks = blocks,
                    outputFormat = if (request.preview.textOnly) null else file.outputFormat,
                ),
                opKey = opKey,
                opDomain = domain,
                gen = generation,
                now = now,
            ).id
        } else {
            val row = dao.getStyle(request.targetId)
            if (row == null || row.deletedAt != null || row.revision != request.baseRevision) {
                throw DistillStyleFiles.StaleStyle()
            }
            val style = buildStyleDetailLocked(row, includeSourceText = false)
            insertVersionLocked(
                detail = style, name = "", kind = DistillVersionKind.BEFORE_RESTORE,
                isFinalized = false, finalizedBlockIds = null, sourceJobId = null, renderedOverride = null, now = now,
            )
            // Only unambiguous semantic matches retain local block identity and material assignments.
            val oldByKey = style.blocks.groupBy { it.key }
            val incomingCounts = blocks.groupingBy { it.key }.eachCount()
            val patches = blocks.map { block ->
                val original = block.key?.takeIf { incomingCounts[it] == 1 }?.let { oldByKey[it]?.singleOrNull() }
                if (original == null) {
                    DistillBlockPatch(block.id, DistillBlockPatchAction.ADD, newBlock = block)
                } else {
                    DistillBlockPatch(
                        blockId = original.id,
                        action = DistillBlockPatchAction.UPDATE,
                        title = DistillFieldChange(original.title, block.title),
                        content = DistillFieldChange(original.content, block.content),
                        enabled = DistillFieldChange(original.enabled, block.enabled),
                        formatOverride = if (request.preview.textOnly) null else DistillFieldChange(original.formatOverride, block.formatOverride),
                    )
                }
            }
            val order = patches.map { it.blockId }
            val validIds = order.toSet()
            val removed = style.blocks.filterNot { it.id in validIds }
            val metadata = DistillMetadataPatch(
                outputFormat = if (request.preview.textOnly) null else DistillFieldChange(style.outputFormat, file.outputFormat),
                selectedBlockIds = DistillFieldChange(style.selectedBlockIds, style.selectedBlockIds?.filter { it in validIds }),
            )
            val update = DistillStyleUpdateRequest(
                operationId = Uuid.random().toString(),
                styleId = style.id,
                baseRevision = style.revision,
                metadataPatch = if (request.preview.textOnly) metadata else metadata.copy(
                    name = DistillFieldChange(style.name, file.name),
                    summary = DistillFieldChange(style.summary, file.summary),
                    tags = DistillFieldChange(style.tags, file.tags),
                    sourceMeta = DistillFieldChange(style.sourceMeta, file.sourceMeta),
                    coverId = DistillFieldChange(style.coverId, coverId),
                ),
                blockPatches = removed.map { DistillBlockPatch(it.id, DistillBlockPatchAction.DELETE) } + patches,
                blockOrderChange = DistillFieldChange(style.blocks.map { it.id }, order),
            )
            check(updateStyleInTx(update, checkCoverRevision = false, now = now, gen = generation) is DistillStyleUpdateResult.Applied)
            style.id
        }
        if (!request.preview.textOnly && file.samples.isNotEmpty()) {
            importStyleSamplesInTx(
                styleId = styleId,
                samples = file.samples,
                isNewStyle = request.targetId == null,
            )
        }
        dao.upsertOperation(
            DistillOperationEntity(
                operationId = opKey, domain = domain, targetId = styleId, restoreGeneration = generation,
                fingerprint = fingerprint, status = DistillOperationStatus.APPLIED.name, createdAt = now, updatedAt = now,
            ),
        )
        styleId
    }

    private suspend fun importStyleSamplesInTx(
        styleId: String,
        samples: List<DistillStyleFile.Sample>,
        isNewStyle: Boolean,
    ) {
        if (samples.isEmpty()) return
        if (isNewStyle) {
            var defaultAssigned = false
            samples.forEachIndexed { index, item ->
                require(item.text.isNotBlank())
                val isDefault = item.isDefault && !defaultAssigned
                if (isDefault) defaultAssigned = true
                val sampleId = Uuid.random().toString()
                val model = DistillReadingSample(
                    id = sampleId,
                    styleId = styleId,
                    title = item.title,
                    text = item.text,
                    orderIndex = index,
                    isDefault = isDefault,
                    deleted = false,
                    revision = 1L,
                )
                val blobId = DistillChunkCodec.writeBlob(
                    dao,
                    JsonInstant.encodeBuffered(DistillReadingSample.serializer(), model),
                )
                dao.putSample(
                    DistillReadingSampleEntity(
                        id = sampleId,
                        styleId = styleId,
                        bodyBlobId = blobId,
                        orderIndex = index,
                        isDefault = isDefault,
                        revision = 1L,
                        deleted = false,
                    ),
                )
            }
            return
        }

        val existingRows = dao.samples(styleId)
        val existingActiveRows = existingRows.filterNot { it.deleted }
        val seen = HashSet<Pair<String, String>>(existingActiveRows.size + samples.size)
        for (row in existingActiveRows) {
            val existing = JsonInstant.decodeFromString<DistillReadingSample>(
                DistillChunkCodec.readBlob(dao, row.bodyBlobId),
            )
            seen.add(existing.title to existing.text)
        }
        var defaultAssigned = existingActiveRows.any { it.isDefault }
        var nextOrder = (existingRows.maxOfOrNull { it.orderIndex } ?: -1) + 1
        for (item in samples) {
            require(item.text.isNotBlank())
            if (!seen.add(item.title to item.text)) continue
            val isDefault = item.isDefault && !defaultAssigned
            if (isDefault) defaultAssigned = true
            val sampleId = Uuid.random().toString()
            val model = DistillReadingSample(
                id = sampleId,
                styleId = styleId,
                title = item.title,
                text = item.text,
                orderIndex = nextOrder,
                isDefault = isDefault,
                deleted = false,
                revision = 1L,
            )
            val blobId = DistillChunkCodec.writeBlob(
                dao,
                JsonInstant.encodeBuffered(DistillReadingSample.serializer(), model),
            )
            dao.putSample(
                DistillReadingSampleEntity(
                    id = sampleId,
                    styleId = styleId,
                    bodyBlobId = blobId,
                    orderIndex = nextOrder,
                    isDefault = isDefault,
                    revision = 1L,
                    deleted = false,
                ),
            )
            nextOrder++
        }
    }

    private suspend fun createStyleInTx(
        request: DistillCreateStyleRequest,
        opKey: String,
        opDomain: String,
        gen: String,
        now: Long,
        furnaceId: String? = null,
    ): DistillStyleDetail {
        val existingOp = operationInGeneration(opKey, gen)
        if (existingOp != null &&
            existingOp.restoreGeneration == gen &&
            existingOp.status == DistillOperationStatus.APPLIED.name &&
            (request.styleId.isBlank() || existingOp.targetId == request.styleId)
        ) {
            val existing = dao.getStyle(existingOp.targetId)
            if (existing != null) {
                return buildStyleDetailLocked(existing, includeSourceText = true)
            }
        }

        // Preserve explicit draft identity (styleId = draftId) without silently overwriting or
        // splitting a single draft into a random duplicate ID.
        val styleId = if (request.styleId.isNotBlank()) {
            val collision = dao.getStyle(request.styleId)
            if (collision != null) {
                throw DistillStyleAlreadyExistsException(
                    styleId = request.styleId,
                    deleted = collision.deletedAt != null,
                )
            }
            request.styleId
        } else {
            Uuid.random().toString()
        }

        val usedBlockIds = HashSet<String>(request.blocks.size)
        val normalizedBlocks = request.blocks.mapIndexed { idx, block ->
            val uniqueId = block.id.takeIf { it.isNotBlank() && usedBlockIds.add(it) }
                ?: Uuid.random().toString().also(usedBlockIds::add)
            block.copy(
                id = uniqueId,
                orderIndex = idx,
                revision = block.revision.coerceAtLeast(1L),
                updatedAt = if (block.updatedAt > 0L) block.updatedAt else now,
            )
        }

        val templateBlockMap = request.templateSnapshot?.let { snap ->
            DistillEntityCodec.resolveTemplateToStyleBlockMap(snap, normalizedBlocks)
        }.orEmpty()
        val effectiveTemplateSnapshot = request.templateSnapshot?.let { snap ->
            DistillEntityCodec.rebindTemplateBlockIds(snap, templateBlockMap)
        }
        val effectiveSelectedBlockIds = DistillEntityCodec.remapSelectedBlockIds(
            selectedBlockIds = request.selectedBlockIds,
            idMap = templateBlockMap,
            blocks = normalizedBlocks,
        )

        val blockEntities = normalizedBlocks.map { block ->
            val blobId = DistillChunkCodec.writeBlob(dao, block.content)
            DistillBlockEntity(
                id = block.id,
                styleId = styleId,
                blockKey = block.key,
                title = block.title,
                enabled = block.enabled,
                orderIndex = block.orderIndex,
                contentBlobId = blobId,
                contentLength = block.content.length,
                contentPreview = DistillEntityCodec.makeBlockPreview(block.content),
                formatOverrideJson = block.formatOverride?.let { JsonInstant.encodeToString(it) },
                originJson = block.origin?.let { JsonInstant.encodeToString(it) },
                revision = block.revision,
                updatedAt = block.updatedAt,
            )
        }
        val blockSummaries = normalizedBlocks.map(DistillEntityCodec::toBlockSummary)
        val effectiveSummary = DistillEntityCodec.computeEffectiveSummary(request.summary, blockSummaries)

        val hasSourceRecord = request.sourceText.isNotEmpty() || request.sourceTitle.isNotEmpty()
        val sourceId = if (hasSourceRecord) Uuid.random().toString() else null
        val sourceEntity = if (sourceId != null) {
            val sourceBlobId = DistillChunkCodec.writeBlob(dao, request.sourceText)
            DistillSourceEntity(
                id = sourceId,
                styleId = styleId,
                version = 1L,
                title = request.sourceTitle,
                contentBlobId = sourceBlobId,
                charLength = request.sourceText.length,
                sha256 = DistillEntityCodec.sha256Hex(request.sourceText),
                createdAt = now,
                updatedAt = now,
            )
        } else null

        val adjustedSelection = request.selection?.let { sel ->
            if (sourceId != null) sel.copy(sourceId = sourceId, sourceVersion = 1L) else sel
        }

        val templateSnapshotBlobId = effectiveTemplateSnapshot?.let {
            DistillChunkCodec.writeBlob(dao, DistillEntityCodec.encodeTemplateJson(it))
        }
        val supplementBlobId = request.supplementText.takeIf { it.isNotEmpty() }?.let {
            DistillChunkCodec.writeBlob(dao, it)
        }
        val manualOrder = if (furnaceId != null) 0L else (dao.maxManualOrder() ?: 0L) + DISTILL_MANUAL_ORDER_STEP
        val hasContent = normalizedBlocks.any { it.content.isNotBlank() }

        val styleEntity = DistillStyleEntity(
            id = styleId,
            revision = 1L,
            name = request.name,
            summary = request.summary,
            effectiveSummary = effectiveSummary,
            blockSummariesJson = DistillEntityCodec.encodeBlockSummaries(blockSummaries),
            sourceMetaJson = JsonInstant.encodeToString(request.sourceMeta),
            tagsJson = JsonInstant.encodeToString(request.tags),
            favorite = request.favorite,
            manualOrder = manualOrder,
            coverId = request.coverId,
            currentSourceId = sourceId,
            currentSourceVersion = if (sourceId != null) 1L else 0L,
            hasSourceText = request.sourceText.isNotBlank(),
            hasStyleContent = hasContent,
            selectionJson = adjustedSelection?.let { JsonInstant.encodeToString(it) },
            templateId = request.templateId.ifBlank { DistillTemplate.BUILTIN_BRIEF_ID },
            templateSnapshotBlobId = templateSnapshotBlobId,
            outputFormatJson = request.outputFormat?.let { JsonInstant.encodeToString(it) },
            supplementBlobId = supplementBlobId,
            modelConfigJson = request.modelConfig?.let { JsonInstant.encodeToString(it) },
            selectedBlockIdsJson = effectiveSelectedBlockIds?.let { JsonInstant.encodeToString(it) },
            extractScopeMode = request.extractScopeMode.name,
            extractTargetMode = request.extractTargetMode.name,
            finalizedVersionId = null,
            finalizedBlockVersionsJson = "{}",
            hasUnfinalizedChanges = hasContent,
            activeJobId = null,
            activeJobAttempt = 0,
            deletedAt = null,
            createdAt = now,
            updatedAt = now,
            unfiled = furnaceId != null,
            furnaceId = furnaceId,
        )

        dao.insertStyle(styleEntity)
        if (blockEntities.isNotEmpty()) dao.upsertBlocks(blockEntities)
        if (sourceEntity != null) dao.upsertSource(sourceEntity)
        persistOperationInTx(
            existingOp = existingOp,
            nextOp = DistillOperationEntity(
                operationId = opKey,
                domain = opDomain,
                targetId = styleId,
                restoreGeneration = gen,
                status = DistillOperationStatus.APPLIED.name,
                createdAt = now,
                updatedAt = now,
            ),
            gen = gen,
        )
        return buildStyleDetailLocked(styleEntity, includeSourceText = true)
    }

    /**
     * Compare-and-update a style inside a single transaction.
     * - Replays with the same [DistillStyleUpdateRequest.operationId] under the same restore
     *   generation return the exact saved original result (`replayed = true`).
     * - Unrelated metadata fields, blocks, and source edits merge cleanly even if `revision` moved.
     * - Conflicting items are NEVER overwritten; only conflicting items are returned with their
     *   `(base, current, proposed)` values while all non-conflicting edits commit.
     */
    suspend fun updateStyle(request: DistillStyleUpdateRequest): DistillStyleUpdateResult =
        updateStyle(request, checkCoverRevision = false)

    private suspend fun updateStyle(
        request: DistillStyleUpdateRequest,
        checkCoverRevision: Boolean,
    ): DistillStyleUpdateResult =
        withContext(Dispatchers.IO) {
            val now = clock()
            val gen = resolveOperationGeneration()
            database.withTransaction {
                updateStyleInTx(request, checkCoverRevision, now, gen)
            }
        }

    private suspend fun updateStyleInTx(
        request: DistillStyleUpdateRequest,
        checkCoverRevision: Boolean,
        now: Long,
        gen: String,
    ): DistillStyleUpdateResult {
        val opKey = "$DISTILL_OP_STYLE_UPDATE:${request.operationId}"
                val existingOp = operationInGeneration(opKey, gen)
                if (existingOp != null &&
                    existingOp.restoreGeneration == gen &&
                    existingOp.targetId == request.styleId &&
                    existingOp.payloadBlobId.isNotBlank()
                ) {
                    val savedRaw = DistillChunkCodec.readBlob(dao, existingOp.payloadBlobId)
                    val saved = runCatching {
                        val expandedJson = DistillReceiptPayloadCodec.decode(savedRaw)
                        JsonInstant.decodeFromString<DistillStyleUpdateResult>(expandedJson)
                    }.getOrNull()
                    if (saved != null) {
                        return markUpdateReplayed(saved)
                    }
                }

                val styleRow = dao.getStyle(request.styleId)
                if (styleRow == null || styleRow.deletedAt != null) {
                    return DistillStyleUpdateResult.NotFound(
                        styleId = request.styleId,
                        deleted = styleRow?.deletedAt != null,
                    )
                }

                val currentBlockEntities = dao.listBlocks(request.styleId)
                val currentBlocksById = LinkedHashMap<String, DistillBlock>(currentBlockEntities.size)
                val oldBlobIdsByBlock = HashMap<String, String>(currentBlockEntities.size)
                val blockOrder = ArrayList<String>(currentBlockEntities.size)
                for (entity in currentBlockEntities) {
                    val block = loadBlockLocked(entity)
                    currentBlocksById[block.id] = block
                    oldBlobIdsByBlock[block.id] = entity.contentBlobId
                    blockOrder.add(block.id)
                }

                val latestSourceEntity = dao.getLatestSourceForStyle(request.styleId)
                val currentSource = latestSourceEntity?.let { loadSourceLocked(it, includeContent = true) }

                val appliedFields = ArrayList<String>()
                val appliedBlockIds = LinkedHashSet<String>()
                val fieldConflicts = ArrayList<DistillFieldConflict>()
                val blockConflicts = ArrayList<DistillBlockConflict>()
                val sourceConflicts = ArrayList<DistillSourceConflict>()
                val obsoleteBlobs = ArrayList<String>()

                var nextName = styleRow.name
                var nextSummary = styleRow.summary
                var nextSourceMeta = DistillEntityCodec.decodeSourceMeta(styleRow.sourceMetaJson)
                var nextTags = DistillEntityCodec.decodeStringList(styleRow.tagsJson)
                var nextFavorite = styleRow.favorite
                var nextManualOrder = styleRow.manualOrder
                var nextCoverId = styleRow.coverId
                var nextTemplateId = styleRow.templateId
                var nextTemplateSnapshot = if (request.metadataPatch?.templateSnapshot != null) {
                    loadTemplateBlobLocked(styleRow.templateSnapshotBlobId)
                } else null
                var templateSnapshotChanged = false
                var nextOutputFormat = DistillEntityCodec.decodeOutputFormat(styleRow.outputFormatJson)
                var nextSupplementText = if (request.metadataPatch?.supplementText != null) {
                    DistillChunkCodec.readBlob(dao, styleRow.supplementBlobId)
                } else ""
                var supplementChanged = false
                var nextModelConfig = DistillEntityCodec.decodeModelSelection(styleRow.modelConfigJson)
                var nextSelectedBlockIds = DistillEntityCodec.decodeNullableStringList(styleRow.selectedBlockIdsJson)
                var nextScopeMode = DistillEntityCodec.parseScopeMode(styleRow.extractScopeMode)
                var nextTargetMode = DistillEntityCodec.parseTargetMode(styleRow.extractTargetMode)
                var nextSelection = DistillEntityCodec.decodeSelection(styleRow.selectionJson)

                fun <T> applyField(
                    fieldName: String,
                    current: T,
                    change: DistillFieldChange<T>?,
                    encode: (T) -> String,
                    onApply: (T) -> Unit,
                ) {
                    if (change == null) return
                    if (current == change.next) return
                    val forced = fieldName in request.forceOverwriteFields
                    if (current == change.base || forced) {
                        onApply(change.next)
                        appliedFields.add(fieldName)
                    } else {
                        fieldConflicts.add(
                            DistillFieldConflict(
                                field = fieldName,
                                baseJson = encode(change.base),
                                currentJson = encode(current),
                                proposedJson = encode(change.next),
                            )
                        )
                    }
                }

                request.metadataPatch?.let { patch ->
                    applyField("name", nextName, patch.name, { JsonInstant.encodeToString(it) }) { nextName = it }
                    applyField("summary", nextSummary, patch.summary, { JsonInstant.encodeToString(it) }) { nextSummary = it }
                    applyField("sourceMeta", nextSourceMeta, patch.sourceMeta, { JsonInstant.encodeToString(it) }) { nextSourceMeta = it }
                    applyField("tags", nextTags, patch.tags, { JsonInstant.encodeToString(it) }) { nextTags = it }
                    applyField("favorite", nextFavorite, patch.favorite, { JsonInstant.encodeToString(it) }) { nextFavorite = it }
                    applyField("manualOrder", nextManualOrder, patch.manualOrder, { JsonInstant.encodeToString(it) }) { nextManualOrder = it }
                    if (checkCoverRevision && styleRow.revision != request.baseRevision && patch.coverId != null) {
                        fieldConflicts.add(DistillFieldConflict(
                            "coverId", "null", JsonInstant.encodeToString(nextCoverId),
                            JsonInstant.encodeToString(patch.coverId.next),
                        ))
                    } else {
                        applyField("coverId", nextCoverId, patch.coverId, { JsonInstant.encodeToString(it) }) { nextCoverId = it }
                    }
                    applyField("templateId", nextTemplateId, patch.templateId, { JsonInstant.encodeToString(it) }) { nextTemplateId = it }
                    applyField("templateSnapshot", nextTemplateSnapshot, patch.templateSnapshot, { JsonInstant.encodeToString(it) }) {
                        nextTemplateSnapshot = it
                        templateSnapshotChanged = true
                    }
                    applyField("outputFormat", nextOutputFormat, patch.outputFormat, { JsonInstant.encodeToString(it) }) { nextOutputFormat = it }
                    applyField("supplementText", nextSupplementText, patch.supplementText, { JsonInstant.encodeToString(it) }) {
                        nextSupplementText = it
                        supplementChanged = true
                    }
                    applyField("modelConfig", nextModelConfig, patch.modelConfig, { JsonInstant.encodeToString(it) }) { nextModelConfig = it }
                    applyField("selectedBlockIds", nextSelectedBlockIds, patch.selectedBlockIds, { JsonInstant.encodeToString(it) }) { nextSelectedBlockIds = it }
                    applyField("extractScopeMode", nextScopeMode, patch.extractScopeMode, { JsonInstant.encodeToString(it) }) { nextScopeMode = it }
                    applyField("extractTargetMode", nextTargetMode, patch.extractTargetMode, { JsonInstant.encodeToString(it) }) { nextTargetMode = it }
                }

                var blocksMutated = false
                val deletedBlockIds = HashSet<String>()
                val mutatedBlockIds = HashSet<String>()

                for (patch in request.blockPatches) {
                    val forced = patch.blockId in request.forceOverwriteBlockIds
                    when (patch.action) {
                        DistillBlockPatchAction.ADD -> {
                            val toAdd = patch.newBlock?.copy(
                                id = patch.blockId.ifBlank { patch.newBlock.id.ifBlank { Uuid.random().toString() } },
                                updatedAt = now,
                            ) ?: continue
                            val existing = currentBlocksById[toAdd.id]
                            if (existing != null) {
                                if (existing.content == toAdd.content &&
                                    existing.title == toAdd.title &&
                                    existing.enabled == toAdd.enabled &&
                                    existing.formatOverride == toAdd.formatOverride
                                ) {
                                    continue
                                }
                                if (!forced) {
                                    blockConflicts.add(
                                        DistillBlockConflict(
                                            blockId = toAdd.id,
                                            kind = DistillBlockConflictKind.ALREADY_EXISTS,
                                            currentBlock = existing,
                                            proposedBlock = toAdd,
                                        )
                                    )
                                    continue
                                }
                            }
                            currentBlocksById[toAdd.id] = toAdd
                            if (toAdd.id !in blockOrder) {
                                val anchorIdx = patch.insertAfterBlockId?.let { blockOrder.indexOf(it) } ?: -1
                                if (anchorIdx >= 0) {
                                    blockOrder.add(anchorIdx + 1, toAdd.id)
                                } else {
                                    blockOrder.add(toAdd.id)
                                }
                            }
                            mutatedBlockIds.add(toAdd.id)
                            appliedBlockIds.add(toAdd.id)
                            blocksMutated = true
                        }

                        DistillBlockPatchAction.DELETE -> {
                            val current = currentBlocksById[patch.blockId] ?: continue
                            val modified = (patch.baseContent != null && current.content != patch.baseContent) ||
                                (patch.baseTitle != null && current.title != patch.baseTitle)
                            if (modified && !forced) {
                                blockConflicts.add(
                                    DistillBlockConflict(
                                        blockId = patch.blockId,
                                        kind = DistillBlockConflictKind.MODIFIED_BEFORE_DELETE,
                                        baseBlock = current.copy(
                                            title = patch.baseTitle ?: current.title,
                                            content = patch.baseContent ?: current.content,
                                        ),
                                        currentBlock = current,
                                    )
                                )
                            } else {
                                currentBlocksById.remove(patch.blockId)
                                blockOrder.remove(patch.blockId)
                                deletedBlockIds.add(patch.blockId)
                                oldBlobIdsByBlock[patch.blockId]?.takeIf { it.isNotBlank() }?.let(obsoleteBlobs::add)
                                appliedBlockIds.add(patch.blockId)
                                blocksMutated = true
                            }
                        }

                        DistillBlockPatchAction.UPDATE -> {
                            val current = currentBlocksById[patch.blockId]
                            if (current == null) {
                                val proposed = DistillBlock(
                                    id = patch.blockId,
                                    key = patch.key?.next,
                                    title = patch.title?.next ?: "",
                                    content = patch.content?.next ?: "",
                                    enabled = patch.enabled?.next ?: true,
                                    formatOverride = patch.formatOverride?.next,
                                    updatedAt = now,
                                )
                                if (forced) {
                                    currentBlocksById[patch.blockId] = proposed
                                    blockOrder.add(patch.blockId)
                                    mutatedBlockIds.add(patch.blockId)
                                    appliedBlockIds.add(patch.blockId)
                                    blocksMutated = true
                                } else {
                                    blockConflicts.add(
                                        DistillBlockConflict(
                                            blockId = patch.blockId,
                                            kind = DistillBlockConflictKind.DELETED_REMOTELY,
                                            proposedBlock = proposed,
                                        )
                                    )
                                }
                                continue
                            }

                            var nextTitle = current.title
                            var nextEnabled = current.enabled
                            var nextContent = current.content
                            var nextFormatOverride = current.formatOverride
                            var nextKey = current.key
                            val conflictedSubFields = ArrayList<String>()
                            var thisBlockChanged = false

                            patch.title?.let { ch ->
                                if (current.title != ch.next) {
                                    if (current.title == ch.base || forced) {
                                        nextTitle = ch.next
                                        thisBlockChanged = true
                                    } else {
                                        conflictedSubFields.add("title")
                                    }
                                }
                            }
                            patch.enabled?.let { ch ->
                                if (current.enabled != ch.next) {
                                    if (current.enabled == ch.base || forced) {
                                        nextEnabled = ch.next
                                        thisBlockChanged = true
                                    } else {
                                        conflictedSubFields.add("enabled")
                                    }
                                }
                            }
                            patch.content?.let { ch ->
                                if (current.content != ch.next) {
                                    if (current.content == ch.base || forced) {
                                        nextContent = ch.next
                                        thisBlockChanged = true
                                    } else {
                                        conflictedSubFields.add("content")
                                    }
                                }
                            }
                            patch.formatOverride?.let { ch ->
                                if (current.formatOverride != ch.next) {
                                    if (current.formatOverride == ch.base || forced) {
                                        nextFormatOverride = ch.next
                                        thisBlockChanged = true
                                    } else {
                                        conflictedSubFields.add("formatOverride")
                                    }
                                }
                            }
                            patch.key?.let { ch ->
                                if (current.key != ch.next) {
                                    if (current.key == ch.base || forced) {
                                        nextKey = ch.next
                                        thisBlockChanged = true
                                    } else {
                                        conflictedSubFields.add("key")
                                    }
                                }
                            }

                            if (conflictedSubFields.isNotEmpty()) {
                                blockConflicts.add(
                                    DistillBlockConflict(
                                        blockId = patch.blockId,
                                        kind = DistillBlockConflictKind.FIELD_CONFLICT,
                                        conflictedFields = conflictedSubFields,
                                        baseBlock = current.copy(
                                            title = patch.title?.base ?: current.title,
                                            enabled = patch.enabled?.base ?: current.enabled,
                                            content = patch.content?.base ?: current.content,
                                            formatOverride = patch.formatOverride?.base ?: current.formatOverride,
                                            key = patch.key?.base ?: current.key,
                                        ),
                                        currentBlock = current,
                                        proposedBlock = current.copy(
                                            title = patch.title?.next ?: nextTitle,
                                            enabled = patch.enabled?.next ?: nextEnabled,
                                            content = patch.content?.next ?: nextContent,
                                            formatOverride = patch.formatOverride?.next ?: nextFormatOverride,
                                            key = patch.key?.next ?: nextKey,
                                        ),
                                    )
                                )
                            }
                            if (thisBlockChanged) {
                                currentBlocksById[patch.blockId] = current.copy(
                                    title = nextTitle,
                                    enabled = nextEnabled,
                                    content = nextContent,
                                    formatOverride = nextFormatOverride,
                                    key = nextKey,
                                    revision = current.revision + 1L,
                                    updatedAt = now,
                                )
                                mutatedBlockIds.add(patch.blockId)
                                appliedBlockIds.add(patch.blockId)
                                blocksMutated = true
                            }
                        }
                    }
                }

                // Block order compare-and-update: compare relative order of known base blocks while
                // keeping any concurrently added blocks rather than dropping them.
                request.blockOrderChange?.let { orderChange ->
                    val baseSet = orderChange.base.toSet()
                    val currentKnown = blockOrder.filter { it in baseSet && it in currentBlocksById }
                    val baseKnown = orderChange.base.filter { it in currentBlocksById }
                    val desired = orderChange.next.filter { it in currentBlocksById }
                    val extras = blockOrder.filter { it !in desired && it in currentBlocksById }
                    val mergedOrder = desired + extras
                    if (mergedOrder != blockOrder) {
                        val forced = "blockOrder" in request.forceOverwriteFields
                        if (currentKnown == baseKnown || forced) {
                            blockOrder.clear()
                            blockOrder.addAll(mergedOrder)
                            appliedFields.add("blockOrder")
                            blocksMutated = true
                        } else {
                            fieldConflicts.add(
                                DistillFieldConflict(
                                    field = "blockOrder",
                                    baseJson = JsonInstant.encodeToString(orderChange.base),
                                    currentJson = JsonInstant.encodeToString(blockOrder.toList()),
                                    proposedJson = JsonInstant.encodeToString(orderChange.next),
                                )
                            )
                        }
                    }
                }

                // Source patch
                var sourceEntityToWrite: DistillSourceEntity? = null
                var nextSourceId = styleRow.currentSourceId
                var nextSourceVersion = styleRow.currentSourceVersion
                var nextHasSourceText = styleRow.hasSourceText
                request.sourcePatch?.let { sp ->
                    val curTitle = currentSource?.title.orEmpty()
                    val curContent = currentSource?.content.orEmpty()
                    var newTitle = curTitle
                    var newContent = curContent
                    var sourceContentOrTitleChanged = false

                    sp.title?.let { ch ->
                        if (curTitle != ch.next) {
                            val forced = "source.title" in request.forceOverwriteFields ||
                                "source" in request.forceOverwriteFields
                            if (curTitle == ch.base || forced) {
                                newTitle = ch.next
                                sourceContentOrTitleChanged = true
                                appliedFields.add("source.title")
                            } else {
                                sourceConflicts.add(
                                    DistillSourceConflict(
                                        field = "source.title",
                                        baseValue = ch.base,
                                        currentValue = curTitle,
                                        proposedValue = ch.next,
                                    )
                                )
                            }
                        }
                    }
                    sp.content?.let { ch ->
                        if (curContent != ch.next) {
                            val forced = "source.content" in request.forceOverwriteFields ||
                                "source" in request.forceOverwriteFields
                            if (curContent == ch.base || forced) {
                                newContent = ch.next
                                sourceContentOrTitleChanged = true
                                appliedFields.add("source.content")
                            } else {
                                sourceConflicts.add(
                                    DistillSourceConflict(
                                        field = "source.content",
                                        baseValue = ch.base,
                                        currentValue = curContent,
                                        proposedValue = ch.next,
                                    )
                                )
                            }
                        }
                    }
                    var selectionApplied = false
                    sp.selection?.let { ch ->
                        if (nextSelection != ch.next) {
                            val forced = "source.selection" in request.forceOverwriteFields ||
                                "selection" in request.forceOverwriteFields ||
                                "source" in request.forceOverwriteFields
                            val validSelection = ch.next?.let { selection ->
                                val version = currentSource?.version ?: 0L
                                val expected = if (newContent != curContent) version + 1L else version
                                (currentSource == null || selection.sourceId == currentSource.id) &&
                                    selection.sourceVersion == expected && selection.minOffset >= 0 &&
                                    selection.maxOffset <= newContent.length && !selection.isEmpty &&
                                    sp.content?.next?.let { it == newContent } != false
                            } ?: true
                            if (validSelection && (nextSelection == ch.base || forced)) {
                                nextSelection = ch.next
                                selectionApplied = true
                                appliedFields.add("selection")
                            } else {
                                sourceConflicts.add(
                                    DistillSourceConflict(
                                        field = "selection",
                                        baseValue = ch.base?.let { JsonInstant.encodeToString(it) },
                                        currentValue = nextSelection?.let { JsonInstant.encodeToString(it) },
                                        proposedValue = ch.next?.let { JsonInstant.encodeToString(it) },
                                    )
                                )
                            }
                        }
                    }

                    if (sourceContentOrTitleChanged) {
                        val sid = currentSource?.id ?: sp.sourceId ?: Uuid.random().toString()
                        val sver = (currentSource?.version ?: 0L) + 1L
                        val oldBlob = latestSourceEntity?.contentBlobId
                        val newBlob = DistillChunkCodec.writeBlob(dao, newContent)
                        if (!oldBlob.isNullOrBlank() && oldBlob != newBlob) {
                            obsoleteBlobs.add(oldBlob)
                        }
                        sourceEntityToWrite = DistillSourceEntity(
                            id = sid,
                            styleId = request.styleId,
                            version = sver,
                            title = newTitle,
                            contentBlobId = newBlob,
                            charLength = newContent.length,
                            sha256 = DistillEntityCodec.sha256Hex(newContent),
                            createdAt = currentSource?.createdAt ?: now,
                            updatedAt = now,
                        )
                        nextSourceId = sid
                        nextSourceVersion = sver
                        nextHasSourceText = newContent.isNotBlank()
                        if (selectionApplied || newContent == curContent) {
                            nextSelection = nextSelection?.copy(sourceId = sid, sourceVersion = sver)
                        } else {
                            nextSelection = null
                        }
                    }
                }

                val anythingApplied = appliedFields.isNotEmpty() || appliedBlockIds.isNotEmpty()
                if (anythingApplied) {
                    val orderedBlocks = blockOrder.mapIndexedNotNull { idx, id ->
                        currentBlocksById[id]?.copy(orderIndex = idx)
                    }
                    if (blocksMutated) {
                        for (delId in deletedBlockIds) {
                            dao.deleteBlock(delId)
                        }
                        val entitiesToUpsert = orderedBlocks.map { block ->
                            val existingBlob = oldBlobIdsByBlock[block.id]
                            val blobId = if (block.id in mutatedBlockIds || existingBlob == null) {
                                if (!existingBlob.isNullOrBlank()) obsoleteBlobs.add(existingBlob)
                                DistillChunkCodec.writeBlob(dao, block.content)
                            } else {
                                existingBlob
                            }
                            DistillBlockEntity(
                                id = block.id,
                                styleId = request.styleId,
                                blockKey = block.key,
                                title = block.title,
                                enabled = block.enabled,
                                orderIndex = block.orderIndex,
                                contentBlobId = blobId,
                                contentLength = block.content.length,
                                contentPreview = DistillEntityCodec.makeBlockPreview(block.content),
                                formatOverrideJson = block.formatOverride?.let { JsonInstant.encodeToString(it) },
                                originJson = block.origin?.let { JsonInstant.encodeToString(it) },
                                revision = block.revision,
                                updatedAt = block.updatedAt,
                            )
                        }
                        if (entitiesToUpsert.isNotEmpty()) dao.upsertBlocks(entitiesToUpsert)
                    }

                    sourceEntityToWrite?.let { dao.upsertSource(it) }

                    val nextTemplateSnapshotBlobId = if (templateSnapshotChanged) {
                        styleRow.templateSnapshotBlobId?.takeIf { it.isNotBlank() }?.let(obsoleteBlobs::add)
                        nextTemplateSnapshot?.let {
                            DistillChunkCodec.writeBlob(dao, DistillEntityCodec.encodeTemplateJson(it))
                        }
                    } else {
                        styleRow.templateSnapshotBlobId
                    }
                    val nextSupplementBlobId = if (supplementChanged) {
                        styleRow.supplementBlobId?.takeIf { it.isNotBlank() }?.let(obsoleteBlobs::add)
                        nextSupplementText.takeIf { it.isNotEmpty() }?.let { DistillChunkCodec.writeBlob(dao, it) }
                    } else {
                        styleRow.supplementBlobId
                    }

                    val summaries = orderedBlocks.map(DistillEntityCodec::toBlockSummary)
                    val effectiveSummary = DistillEntityCodec.computeEffectiveSummary(nextSummary, summaries)
                    val contentAffected = blocksMutated || "outputFormat" in appliedFields
                    val nextHasUnfinalized = if (!contentAffected) {
                        styleRow.hasUnfinalizedChanges
                    } else {
                        val finalizedMap = DistillEntityCodec.decodeStringMap(styleRow.finalizedBlockVersionsJson)
                        if (styleRow.finalizedVersionId == null && finalizedMap.isEmpty()) {
                            orderedBlocks.any { it.content.isNotBlank() }
                        } else if ("outputFormat" in appliedFields) {
                            true
                        } else {
                            computeHasUnfinalizedChangesLocked(orderedBlocks, finalizedMap, nextOutputFormat)
                        }
                    }

                    dao.updateStyle(
                        styleRow.copy(
                            revision = styleRow.revision + 1L,
                            name = nextName,
                            summary = nextSummary,
                            effectiveSummary = effectiveSummary,
                            blockSummariesJson = DistillEntityCodec.encodeBlockSummaries(summaries),
                            sourceMetaJson = JsonInstant.encodeToString(nextSourceMeta),
                            tagsJson = JsonInstant.encodeToString(nextTags),
                            favorite = nextFavorite,
                            manualOrder = nextManualOrder,
                            coverId = nextCoverId,
                            currentSourceId = nextSourceId,
                            currentSourceVersion = nextSourceVersion,
                            hasSourceText = nextHasSourceText,
                            hasStyleContent = orderedBlocks.any { it.content.isNotBlank() },
                            selectionJson = nextSelection?.let { JsonInstant.encodeToString(it) },
                            templateId = nextTemplateId,
                            templateSnapshotBlobId = nextTemplateSnapshotBlobId,
                            outputFormatJson = nextOutputFormat?.let { JsonInstant.encodeToString(it) },
                            supplementBlobId = nextSupplementBlobId,
                            modelConfigJson = nextModelConfig?.let { JsonInstant.encodeToString(it) },
                            selectedBlockIdsJson = nextSelectedBlockIds?.let { JsonInstant.encodeToString(it) },
                            extractScopeMode = nextScopeMode.name,
                            extractTargetMode = nextTargetMode.name,
                            hasUnfinalizedChanges = nextHasUnfinalized,
                            updatedAt = now,
                        )
                    )

                    for (blobId in obsoleteBlobs.distinct()) {
                        DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)
                    }
                }

                val updatedRow = dao.getStyle(request.styleId) ?: styleRow
                val knownBlobs = HashMap<String, String>(oldBlobIdsByBlock.size + 4)
                for ((blockId, blobId) in oldBlobIdsByBlock) {
                    if (blobId.isNotBlank()) {
                        currentBlocksById[blockId]?.let { knownBlobs[blobId] = it.content }
                    }
                }
                if (latestSourceEntity != null && latestSourceEntity.contentBlobId.isNotBlank() && currentSource != null) {
                    knownBlobs[latestSourceEntity.contentBlobId] = currentSource.content
                }
                val detail = buildStyleDetailLocked(
                    entity = updatedRow,
                    includeSourceText = true,
                    readBlob = { blobId ->
                        if (blobId.isNullOrBlank()) ""
                        else knownBlobs[blobId] ?: DistillChunkCodec.readBlob(dao, blobId)
                    },
                )
                val hasConflicts = fieldConflicts.isNotEmpty() ||
                    blockConflicts.isNotEmpty() ||
                    sourceConflicts.isNotEmpty()

                val result: DistillStyleUpdateResult = if (!hasConflicts) {
                    DistillStyleUpdateResult.Applied(
                        style = detail,
                        appliedFields = appliedFields,
                        appliedBlockIds = appliedBlockIds.toList(),
                    )
                } else {
                    DistillStyleUpdateResult.PartialConflict(
                        style = detail,
                        appliedFields = appliedFields,
                        appliedBlockIds = appliedBlockIds.toList(),
                        fieldConflicts = fieldConflicts,
                        blockConflicts = blockConflicts,
                        sourceConflicts = sourceConflicts,
                    )
                }

                val rawResultJson = JsonInstant.encodeToString(DistillStyleUpdateResult.serializer(), result)
                val resultBlobId = DistillChunkCodec.writeBlob(
                    dao,
                    DistillReceiptPayloadCodec.encode(rawResultJson),
                )
                persistOperationInTx(
                    existingOp = existingOp,
                    nextOp = DistillOperationEntity(
                        operationId = opKey,
                        domain = DISTILL_OP_STYLE_UPDATE,
                        targetId = request.styleId,
                        restoreGeneration = gen,
                        status = if (hasConflicts) {
                            DistillOperationStatus.CONFLICT.name
                        } else {
                            DistillOperationStatus.APPLIED.name
                        },
                        payloadBlobId = resultBlobId,
                        createdAt = now,
                        updatedAt = now,
                    ),
                    gen = gen,
                )
                return result
    }

    suspend fun toggleFavorite(styleId: String): Boolean? = withContext(Dispatchers.IO) {
        val now = clock()
        database.withTransaction {
            val row = dao.getStyle(styleId)?.takeIf { it.deletedAt == null } ?: return@withTransaction null
            val next = !row.favorite
            dao.updateStyle(
                row.copy(
                    favorite = next,
                    revision = row.revision + 1L,
                    updatedAt = now,
                )
            )
            next
        }
    }

    suspend fun updateStyleCover(
        styleId: String,
        coverId: String?,
        baseRevision: Long? = null,
        operationId: String = Uuid.random().toString(),
    ): DistillStyleUpdateResult = updateStyle(
        DistillStyleUpdateRequest(
            operationId = operationId,
            styleId = styleId,
            baseRevision = baseRevision ?: 0L,
            metadataPatch = DistillMetadataPatch(coverId = DistillFieldChange(base = null, next = coverId)),
            forceOverwriteFields = setOf("coverId"),
        ),
        checkCoverRevision = baseRevision != null,
    )

    suspend fun softDeleteStyle(
        styleId: String,
        operationId: String = Uuid.random().toString(),
        impactFingerprint: String? = null,
        resolutions: Map<String, DistillPublicationPreview.Resolution> = emptyMap(),
    ): DistillDeleteResult = publish(
        styleId, operationId, DISTILL_OP_STYLE_DELETE, impactFingerprint, resolutions,
        prepare = { row, _ ->
            DistillPublication(
                styleId, operationId, DISTILL_OP_STYLE_DELETE,
                row.finalizedVersionId, DistillEntityCodec.decodeStringMap(row.finalizedBlockVersionsJson), null, emptyMap(),
            )
        },
        result = { receipt, _ ->
            decodeDeleteReceipt(DistillChunkCodec.readBlob(dao, receipt.payloadBlobId)).result
        },
    ) ?: DistillDeleteResult(styleId, false)

    suspend fun restoreSoftDeletedStyle(
        styleId: String,
        operationId: String = Uuid.random().toString(),
        deleteOperationId: String? = null,
    ): DistillStyleDetail? = withContext(Dispatchers.IO) {
        distillPublicationMutex.withLock {
            reconcilePublicationsLocked(styleId)
            val now = clock()
            val gen = resolveOperationGeneration()
            val opKey = "$DISTILL_OP_STYLE_RESTORE:$operationId"
            var detachedToRestore: Pair<String, List<DistillPublication.EntryChange>>? = null
            var restoredFinalizedVersionId: String? = null
            var restoredFinalizedBlockVersions: Map<String, String> = emptyMap()
            val restoredDetail = database.withTransaction {
                val existingOp = operationInGeneration(opKey, gen)
                val row = dao.getStyle(styleId) ?: return@withTransaction null
                if (existingOp != null) {
                    if (existingOp.targetId != styleId || row.deletedAt != null) return@withTransaction null
                    return@withTransaction buildStyleDetailLocked(row, includeSourceText = true)
                }
                if (row.deletedAt != null) {
                    dao.restoreSoftDeletedStyle(styleId, updatedAt = now)
                    val deleteOp = deleteOperationId?.takeIf { it.isNotBlank() }?.let { id ->
                        dao.getOperation("$DISTILL_OP_STYLE_DELETE:$id")
                    } ?: dao.listOperations(DISTILL_OP_STYLE_DELETE, styleId, limit = 5)
                        .firstOrNull { it.restoreGeneration == gen && it.status == DistillOperationStatus.APPLIED.name }
                    if (deleteOp != null &&
                        deleteOp.targetId == styleId &&
                        deleteOp.restoreGeneration == gen &&
                        deleteOp.payloadBlobId.isNotBlank()
                    ) {
                        val decoded = runCatching {
                            decodeDeleteReceipt(DistillChunkCodec.readBlob(dao, deleteOp.payloadBlobId))
                        }.getOrNull()
                        if (decoded != null && decoded.detachedLinks.isNotEmpty()) {
                            detachedToRestore = decoded.settingsRestoreGeneration to decoded.detachedLinks
                        }
                    }
                }
                persistOperationInTx(
                    existingOp = existingOp,
                    nextOp = DistillOperationEntity(
                        operationId = opKey,
                        domain = DISTILL_OP_STYLE_RESTORE,
                        targetId = styleId,
                        restoreGeneration = gen,
                        status = DistillOperationStatus.APPLIED.name,
                        createdAt = now,
                        updatedAt = now,
                    ),
                    gen = gen,
                )
                val restored = dao.getStyle(styleId) ?: return@withTransaction null
                restoredFinalizedVersionId = restored.finalizedVersionId
                restoredFinalizedBlockVersions = DistillEntityCodec.decodeStringMap(restored.finalizedBlockVersionsJson)
                buildStyleDetailLocked(restored, includeSourceText = true)
            } ?: return@withLock null

            val store = settingsStore
            val (expectedSettingsGen, links) = detachedToRestore ?: return@withLock restoredDetail
            if (store != null && links.isNotEmpty()) {
                val snapshot = store.readDistillSettingsSnapshot()
                if (snapshot.settingsRestoreGeneration == expectedSettingsGen && currentRestoreGeneration() == gen) {
                    val byAssistant = links.groupBy { it.assistantId }
                    runCatching {
                        store.mutateForDistill(
                            operationId = DistillMergePlanner.ledgerOperationId(
                                DISTILL_OP_STYLE_RESTORE, opKey, gen, snapshot.settingsRestoreGeneration,
                            ),
                            requestFingerprint = DistillEntityCodec.sha256Hex(opKey),
                            expectedSettingsEpoch = snapshot.settingsEpoch,
                            expectedSettingsRestoreGeneration = snapshot.settingsRestoreGeneration,
                        ) { current ->
                            val updatedAssistants = current.assistants.map { assistant ->
                                val candidates = byAssistant[assistant.id.toString()] ?: return@map assistant
                                val nextSources = assistant.distillEntrySources.toMutableMap()
                                var changed = false
                                for (change in candidates) {
                                    val blockId = change.source.blockId ?: continue
                                    val expectedVersion = restoredFinalizedBlockVersions[blockId]
                                        ?: restoredFinalizedVersionId.takeIf { restoredFinalizedBlockVersions.isEmpty() }
                                    if (expectedVersion == null || expectedVersion != change.source.styleVersionId) continue
                                    val entry = assistant.promptPreset.prompts.singleOrNull { it.identifier == change.entryId }
                                        ?: continue
                                    if (entry.content.orEmpty() != change.preview.before) continue
                                    if (nextSources[change.entryId] != change.updatedSource) continue
                                    nextSources[change.entryId] = change.source
                                    changed = true
                                }
                                if (changed) assistant.copy(distillEntrySources = nextSources) else assistant
                            }
                            if (updatedAssistants == current.assistants) current
                            else current.copy(assistants = updatedAssistants)
                        }
                    }.onFailure {
                        if (it is CancellationException) throw it
                    }
                }
            }
            restoredDetail
        }
    }

    suspend fun purgeExpiredSoftDeletedStyles(olderThanMs: Long): Int = withContext(Dispatchers.IO) {
        database.withTransaction {
            val expired = dao.listExpiredSoftDeletedStyles(olderThanMs)
            purgeStylesInTx(expired)
            expired.size
        }
    }

    private suspend fun purgeStylesInTx(styles: List<DistillStyleEntity>) {
        val blobsToCheck = ArrayList<String>()
        for (style in styles) {
            style.templateSnapshotBlobId?.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            style.supplementBlobId?.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            dao.listBlocks(style.id).forEach { b ->
                b.contentBlobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            }
            dao.listSourcesForStyle(style.id).forEach { s ->
                s.contentBlobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            }
            dao.listMaterialPreRefineBlobsForStyle(style.id).forEach { blobId ->
                blobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            }
            dao.listVersions(style.id).forEach { v ->
                v.payloadBlobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            }
            dao.listJobsForStyle(style.id).forEach { j ->
                j.sourceBlobId?.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
                j.templateSnapshotBlobId?.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
                j.streamingPreviewBlobId?.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
                j.outputBlobId?.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
                dao.listBatches(j.id).forEach { b ->
                    b.outputBlobId?.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
                }
            }
            dao.listJobPreviewBlobIdsForStyle(style.id).forEach { blobId ->
                blobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            }
            dao.listJobSourceSectionBlobsForStyle(style.id).forEach { blobId ->
                blobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            }
            dao.listWork(style.id).forEach { w ->
                w.payloadBlobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            }
            dao.listCandidates(style.id).forEach { c ->
                c.rawTextBlobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
                c.payloadBlobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            }
            dao.listDraftRecoveriesForStyle(style.id).forEach { d ->
                d.payloadBlobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
            }
            while (true) {
                val styleUpdateOps = dao.listOperations(DISTILL_OP_STYLE_UPDATE, style.id, 500)
                if (styleUpdateOps.isEmpty()) break
                for (op in styleUpdateOps) {
                    op.payloadBlobId.takeIf { it.isNotBlank() }?.let(blobsToCheck::add)
                    dao.deleteOperation(op.operationId)
                }
            }
            blobsToCheck.addAll(dao.blobsForStyle(style.id))
            dao.deleteDraftRecoveriesForStyle(style.id)
            dao.hardDeleteStyle(style.id)
        }
        for (blob in blobsToCheck.distinct()) {
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, blob)
        }
    }

    // ---- Furnace runs ----

    /** 建一份未入库的文风，承接一炉的成品。 */
    internal suspend fun createFurnaceStyleInTx(
        furnaceId: String,
        runId: String,
        request: DistillCreateStyleRequest,
    ): DistillStyleDetail = createStyleInTx(
        request = request,
        opKey = "$DISTILL_OP_STYLE_CREATE:$runId",
        opDomain = DISTILL_OP_STYLE_CREATE,
        gen = resolveOperationGeneration(),
        now = clock(),
        furnaceId = furnaceId,
    )

    /** 返回未能写入的类块 id，用户改过的文字不会被覆盖。稿子已删时返回 null。 */
    internal suspend fun writeFurnaceBlocksInTx(
        styleId: String,
        operationId: String,
        patches: List<DistillBlockPatch>,
    ): Set<String>? {
        val request = DistillStyleUpdateRequest(
            operationId = operationId, styleId = styleId, baseRevision = 0L, blockPatches = patches,
        )
        return when (val result = updateStyleInTx(request, checkCoverRevision = false, now = clock(), gen = resolveOperationGeneration())) {
            is DistillStyleUpdateResult.Applied -> emptySet()
            is DistillStyleUpdateResult.PartialConflict -> result.blockConflicts.mapTo(HashSet()) { it.blockId }
            is DistillStyleUpdateResult.NotFound -> null
        }
    }

    /** 存下出炉原文，[outputs] 以类块 id 为键，覆盖用户在出炉途中的改动。 */
    internal suspend fun saveFurnaceVersionInTx(styleId: String, outputs: Map<String, String>) {
        val row = dao.getStyle(styleId)?.takeIf { it.deletedAt == null } ?: return
        val detail = buildStyleDetailLocked(row, includeSourceText = false)
        insertVersionLocked(
            detail = detail.copy(blocks = detail.blocks.map { it.copy(content = outputs[it.id] ?: it.content) }),
            name = "", kind = DistillVersionKind.INITIAL_EXTRACT, isFinalized = false, finalizedBlockIds = null,
            sourceJobId = null, renderedOverride = null, now = clock(),
        )
    }

    /** 把一炉存入文风库。已入库时原样返回。 */
    internal suspend fun fileFurnaceStyle(styleId: String, name: String): DistillStyleDetail? =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val row = dao.getStyle(styleId)?.takeIf { it.deletedAt == null } ?: return@withTransaction null
                val filed = if (!row.unfiled) row else row.copy(
                    name = name.trim().ifEmpty { row.name },
                    manualOrder = (dao.maxManualOrder() ?: 0L) + DISTILL_MANUAL_ORDER_STEP,
                    unfiled = false,
                    revision = row.revision + 1L,
                    updatedAt = clock(),
                ).also { dao.updateStyle(it) }
                buildStyleDetailLocked(filed, includeSourceText = true)
            }
        }

    /**
     * Save a forge result [style] as an independent library style inside the caller's existing
     * Room transaction. Rebuilds style and block IDs, rebinds template snapshots, preserves block
     * format overrides and disabled/untouched blocks, records block provenance without mutating
     * any mother style, and never copies temporary process materials or assistant bindings.
     */
    internal suspend fun saveForgeStyleInTx(style: ForgeStyle, name: String): String {
        if (style.blocks.isEmpty()) throw ForgeFailure("forge_empty_style", 400)
        val now = clock()
        val gen = resolveOperationGeneration()
        val opId = Uuid.random().toString()
        val opKey = "$DISTILL_OP_STYLE_CREATE:forge:$opId"

        val motherStyleId = style.styleId?.trim()?.takeIf { it.isNotEmpty() }
        val motherRow = motherStyleId?.let { dao.getStyle(it)?.takeIf { row -> row.deletedAt == null } }
        val motherBlocksById = motherRow?.let { row -> dao.listBlocks(row.id).associateBy { it.id } }.orEmpty()
        val motherName = motherRow?.name?.takeIf { it.isNotBlank() } ?: style.name.trim()
        val baseTemplate = style.template
            ?: motherRow?.templateSnapshotBlobId?.let { loadTemplateBlobLocked(it) }

        val blockIdMap = LinkedHashMap<String, String>(style.blocks.size)
        val templateBlockIds = baseTemplate?.blocks?.mapTo(HashSet()) { it.id }.orEmpty()
        val freshBlocks = style.blocks.mapIndexed { idx, block ->
            val newId = Uuid.random().toString()
            if (block.id.isNotBlank() && block.id !in blockIdMap) blockIdMap[block.id] = newId
            val origin = when {
                motherStyleId != null && block.id in motherBlocksById -> {
                    DistillBlockOrigin(
                        templateBlockId = block.origin?.templateBlockId
                            ?: block.id.takeIf { it in templateBlockIds },
                        sourceStyleId = motherStyleId,
                        sourceStyleName = motherName,
                        sourceBlockId = block.id,
                    )
                }
                block.origin?.sourceStyleId != null -> block.origin
                motherStyleId != null && motherRow == null && block.id.isNotBlank() -> {
                    DistillBlockOrigin(
                        templateBlockId = block.origin?.templateBlockId
                            ?: block.id.takeIf { it in templateBlockIds },
                        sourceStyleId = motherStyleId,
                        sourceStyleName = motherName,
                        sourceBlockId = block.id,
                    )
                }
                block.origin != null -> block.origin
                block.id in templateBlockIds -> DistillBlockOrigin(templateBlockId = block.id)
                else -> null
            }
            block.copy(
                id = newId,
                key = block.key?.takeIf(DistillBlockKey::isBuiltIn),
                orderIndex = idx,
                formatOverride = block.formatOverride?.takeUnless { it.isEmpty },
                origin = origin,
                revision = 1L,
                updatedAt = now,
            )
        }

        val reboundTemplate = baseTemplate?.let { snap ->
            val tplToOld = DistillEntityCodec.resolveTemplateToStyleBlockMap(snap, style.blocks)
            val uniqueOriginTplIds = style.blocks
                .mapNotNull { b -> b.origin?.templateBlockId?.takeIf { it.isNotBlank() }?.let { it to b.id } }
                .groupBy({ it.first }, { it.second })
                .filterValues { it.distinct().size == 1 }
                .mapValues { it.value.first() }
            val combinedMap = LinkedHashMap<String, String>(
                blockIdMap.size + tplToOld.size + uniqueOriginTplIds.size,
            ).apply {
                for ((tplId, oldBlockId) in uniqueOriginTplIds) {
                    blockIdMap[oldBlockId]?.let { put(tplId, it) }
                }
                for ((tplId, oldBlockId) in tplToOld) {
                    blockIdMap[oldBlockId]?.let { put(tplId, it) }
                }
                putAll(blockIdMap)
            }
            DistillEntityCodec.rebindTemplateBlockIds(snap, combinedMap)
        }
        val templateId = baseTemplate?.id?.takeIf { it.isNotBlank() }
            ?: motherRow?.templateId?.takeIf { it.isNotBlank() }
            ?: DistillEntityCodec.decodeConfigEntity(dao.getConfig(DEFAULT_CONFIG_KEY))
                .defaultTemplateId.ifBlank { DistillTemplate.BUILTIN_BRIEF_ID }

        val resolvedName = name.trim().ifEmpty { style.name.trim() }
        val created = createStyleInTx(
            request = DistillCreateStyleRequest(
                operationId = opId,
                styleId = "",
                name = resolvedName,
                blocks = freshBlocks,
                templateId = templateId,
                templateSnapshot = reboundTemplate,
                outputFormat = style.format,
            ),
            opKey = opKey,
            opDomain = DISTILL_OP_STYLE_CREATE,
            gen = gen,
            now = now,
        )
        return created.id
    }

    /** 只清理放弃的炉、丹方和未入库的稿，不碰文风库里删除的文风。 */
    suspend fun purgeFurnaceTrash(olderThanMs: Long) = withContext(Dispatchers.IO) {
        database.withTransaction {
            purgeStylesInTx(dao.listExpiredUnfiledStyles(olderThanMs))
            for (row in dao.listExpiredRecipes(olderThanMs)) {
                dao.deleteRecipe(row.id)
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
            }
        }
    }

    suspend fun duplicateStyle(
        styleId: String,
        newName: String? = null,
        operationId: String = Uuid.random().toString(),
        copyName: ((String) -> String)? = null,
    ): DistillStyleDetail? = withContext(Dispatchers.IO) {
        val now = clock()
        val gen = resolveOperationGeneration()
        val opKey = "$DISTILL_OP_STYLE_DUPLICATE:$operationId"
        database.withTransaction {
            val existingOp = operationInGeneration(opKey, gen)
            if (existingOp != null &&
                existingOp.restoreGeneration == gen &&
                existingOp.status == DistillOperationStatus.APPLIED.name
            ) {
                val existing = dao.getStyle(existingOp.targetId)
                if (existing != null) {
                    return@withTransaction buildStyleDetailLocked(existing, includeSourceText = true)
                }
            }
            val sourceRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null }
                ?: return@withTransaction null
            val source = buildStyleDetailLocked(sourceRow, includeSourceText = true)
            val resolvedName = newName?.takeIf { it.isNotBlank() }
                ?: copyName?.invoke(source.name)
                ?: source.name
            val blockIdMap = LinkedHashMap<String, String>(source.blocks.size)
            val copiedBlocks = source.blocks.mapIndexed { idx, block ->
                val newId = Uuid.random().toString()
                blockIdMap[block.id] = newId
                block.copy(
                    id = newId,
                    orderIndex = idx,
                    origin = DistillBlockOrigin(
                        sourceStyleId = source.id,
                        sourceStyleName = source.name,
                        sourceBlockId = block.id,
                    ),
                    revision = 1L,
                    updatedAt = now,
                )
            }
            val templateBlockMap = source.templateSnapshot?.let { snap ->
                DistillEntityCodec.resolveTemplateToStyleBlockMap(snap, source.blocks)
            }.orEmpty()
            val materialBlockIdMap = LinkedHashMap<String, String>(blockIdMap.size + templateBlockMap.size).apply {
                for ((tplId, oldBlockId) in templateBlockMap) {
                    blockIdMap[oldBlockId]?.let { put(tplId, it) }
                }
                putAll(blockIdMap)
            }
            val reboundSnapshot = source.templateSnapshot?.let {
                DistillEntityCodec.rebindTemplateBlockIds(it, blockIdMap)
            }
            createStyleInTx(
                request = DistillCreateStyleRequest(
                    operationId = operationId,
                    styleId = "",
                    name = resolvedName,
                    summary = source.summary,
                    sourceMeta = source.sourceMeta,
                    tags = source.tags,
                    favorite = false,
                    coverId = source.coverId,
                    blocks = copiedBlocks,
                    sourceTitle = source.source?.title.orEmpty(),
                    sourceText = source.source?.content.orEmpty(),
                    templateId = source.templateId,
                    templateSnapshot = reboundSnapshot,
                    outputFormat = source.outputFormat,
                    supplementText = source.supplementText,
                    modelConfig = source.modelConfig,
                    extractScopeMode = DistillExtractScopeMode.FULL,
                    extractTargetMode = DistillExtractTargetMode.FULL,
                ),
                opKey = opKey,
                opDomain = DISTILL_OP_STYLE_DUPLICATE,
                gen = gen,
                now = now,
            ).also { created ->
                copyMaterialsInTx(
                    fromStyleId = styleId,
                    toStyleId = created.id,
                    blockIdMap = materialBlockIdMap,
                    copiedBlocks = created.blocks,
                    now = now,
                )
            }
        }
    }

    /**
     * Copies active/inactive materials to a duplicated style inside the creation transaction.
     *
     * Immutable `.text` and `.orig` files are shared by reference (subsequent edits publish new
     * immutable files), while pre-refine undo pointers are cleared so the fresh revision-1 copy
     * retains the current text and proofreading state without attaching to the source refine
     * session. Assigned block IDs are remapped through [blockIdMap] while preserving unknown IDs.
     */
    private suspend fun copyMaterialsInTx(
        fromStyleId: String,
        toStyleId: String,
        blockIdMap: Map<String, String>,
        copiedBlocks: List<DistillBlock>,
        now: Long,
    ) {
        for (material in dao.listMaterials(fromStyleId)) {
            val copyId = Uuid.random().toString()
            dao.insertMaterial(
                material.copy(
                    id = copyId,
                    styleId = toStyleId,
                    revision = 1L,
                    deletedAt = null,
                    createdAt = now,
                    updatedAt = now,
                    blockIdsJson = remapMaterialBlockIdsJson(material.blockIdsJson, blockIdMap, copiedBlocks),
                    preRefineTextFile = null,
                    preRefineBlobId = null,
                )
            )
            val sections = dao.listMaterialSections(material.id)
            if (sections.isNotEmpty()) {
                dao.insertMaterialSections(sections.map { it.copy(materialId = copyId) })
            }
            val pages = dao.listMaterialPages(material.id)
            if (pages.isNotEmpty()) {
                dao.upsertMaterialPages(
                    pages.map { page ->
                        val isRecognizing = page.status == DistillMaterialPageStatus.RECOGNIZING
                        page.copy(
                            materialId = copyId,
                            status = if (isRecognizing) DistillMaterialPageStatus.PENDING else page.status,
                            errorMessage = if (isRecognizing) null else page.errorMessage,
                            revision = 1L,
                            updatedAt = now,
                        )
                    }
                )
            }
        }
    }

    private fun remapMaterialBlockIdsJson(
        rawBlockIdsJson: String,
        blockIdMap: Map<String, String>,
        copiedBlocks: List<DistillBlock>,
    ): String {
        if (rawBlockIdsJson.isBlank()) return "[]"
        val decoded = DistillEntityCodec.decodeNullableStringList(rawBlockIdsJson)
            ?: return rawBlockIdsJson
        if (decoded.isEmpty()) return "[]"
        val remapped = DistillEntityCodec.remapSelectedBlockIds(
            selectedBlockIds = decoded,
            idMap = blockIdMap,
            blocks = copiedBlocks,
        ).orEmpty()
        return JsonInstant.encodeToString(remapped)
    }

    suspend fun combineStyles(
        name: String,
        selections: List<DistillCombineBlockSelection>,
        operationId: String = Uuid.random().toString(),
    ): DistillStyleDetail? = withContext(Dispatchers.IO) {
        if (selections.isEmpty()) return@withContext null
        val now = clock()
        val gen = resolveOperationGeneration()
        val opKey = "$DISTILL_OP_STYLE_COMBINE:$operationId"
        database.withTransaction {
            val existingOp = operationInGeneration(opKey, gen)
            if (existingOp != null &&
                existingOp.restoreGeneration == gen &&
                existingOp.status == DistillOperationStatus.APPLIED.name
            ) {
                val existing = dao.getStyle(existingOp.targetId)
                if (existing != null) {
                    return@withTransaction buildStyleDetailLocked(existing, includeSourceText = true)
                }
            }

            val styleCache = HashMap<String, DistillStyleEntity>()
            val collectedBlocks = ArrayList<DistillBlock>(selections.size)
            val combinedTags = LinkedHashSet<String>()
            val combinedMeta = LinkedHashSet<DistillSourceAttribution>()
            for (sel in selections) {
                val styleRow = styleCache.getOrPut(sel.sourceStyleId) {
                    dao.getStyle(sel.sourceStyleId) ?: continue
                }
                if (styleRow.deletedAt != null) continue
                val blockRow = dao.getBlock(sel.sourceBlockId)?.takeIf { it.styleId == styleRow.id } ?: continue
                val content = DistillChunkCodec.readBlob(dao, blockRow.contentBlobId)
                DistillEntityCodec.decodeStringList(styleRow.tagsJson).forEach(combinedTags::add)
                DistillEntityCodec.decodeSourceMeta(styleRow.sourceMetaJson).forEach(combinedMeta::add)
                collectedBlocks.add(
                    DistillBlock(
                        id = Uuid.random().toString(),
                        key = blockRow.blockKey,
                        title = blockRow.title,
                        content = content,
                        enabled = blockRow.enabled,
                        orderIndex = collectedBlocks.size,
                        formatOverride = DistillEntityCodec.decodeBlockFormatOverride(blockRow.formatOverrideJson),
                        origin = DistillBlockOrigin(
                            sourceStyleId = styleRow.id,
                            sourceStyleName = styleRow.name,
                            sourceBlockId = blockRow.id,
                        ),
                        revision = 1L,
                        updatedAt = now,
                    )
                )
            }
            if (collectedBlocks.isEmpty()) return@withTransaction null

            createStyleInTx(
                request = DistillCreateStyleRequest(
                    operationId = operationId,
                    styleId = "",
                    name = name.trim(),
                    sourceMeta = combinedMeta.toList(),
                    tags = combinedTags.toList(),
                    blocks = collectedBlocks,
                ),
                opKey = opKey,
                opDomain = DISTILL_OP_STYLE_COMBINE,
                gen = gen,
                now = now,
            )
        }
    }

    suspend fun reorderStyles(
        orderedIds: List<String>,
        operationId: String = Uuid.random().toString(),
    ) = withContext(Dispatchers.IO) {
        if (orderedIds.isEmpty()) return@withContext
        val now = clock()
        val gen = resolveOperationGeneration()
        val opKey = "$DISTILL_OP_STYLE_REORDER:$operationId"
        database.withTransaction {
            val existingOp = operationInGeneration(opKey, gen)
            if (existingOp != null && existingOp.restoreGeneration == gen) return@withTransaction
            orderedIds.forEachIndexed { idx, id ->
                dao.updateManualOrder(id, (idx.toLong() + 1L) * DISTILL_MANUAL_ORDER_STEP)
            }
            persistOperationInTx(
                existingOp = existingOp,
                nextOp = DistillOperationEntity(
                    operationId = opKey,
                    domain = DISTILL_OP_STYLE_REORDER,
                    targetId = "library",
                    restoreGeneration = gen,
                    status = DistillOperationStatus.APPLIED.name,
                    createdAt = now,
                    updatedAt = now,
                ),
                gen = gen,
            )
        }
    }

    // ---- Versions & Finalization ----

    fun observeVersions(styleId: String): Flow<List<DistillVersionSummary>> =
        dao.observeVersions(styleId).map { rows -> rows.map(DistillEntityCodec::entityToVersionSummary) }

    suspend fun listVersions(styleId: String): List<DistillVersionSummary> = withContext(Dispatchers.IO) {
        dao.listVersions(styleId).map(DistillEntityCodec::entityToVersionSummary)
    }

    suspend fun getVersionDetail(versionId: String): DistillVersionDetail? = withReadSnapshot {
        getVersionDetailLocked(versionId)
    }

    private suspend fun getVersionDetailLocked(versionId: String): DistillVersionDetail? {
        val row = dao.getVersion(versionId) ?: return null
        val raw = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
        val snapshot = DistillEntityCodec.decodeVersionSnapshotJson(raw) ?: return null
        return DistillVersionDetail(
            summary = DistillEntityCodec.entityToVersionSummary(row),
            snapshot = snapshot,
        )
    }

    suspend fun createVersion(
        styleId: String,
        name: String = "",
        kind: DistillVersionKind = DistillVersionKind.MANUAL,
        sourceJobId: String? = null,
        renderedBlockTexts: Map<String, String>? = null,
        operationId: String = Uuid.random().toString(),
        baseRevision: Long? = null,
    ): DistillVersionDetail? = withContext(Dispatchers.IO) {
        val now = clock()
        val gen = resolveOperationGeneration()
        val opKey = "$DISTILL_OP_VERSION_CREATE:$operationId"
        database.withTransaction {
            val existingOp = operationInGeneration(opKey, gen)
            if (existingOp != null && existingOp.restoreGeneration == gen && existingOp.targetId.isNotBlank()) {
                val row = dao.getVersion(existingOp.targetId)
                if (row != null) {
                    val snap = DistillEntityCodec.decodeVersionSnapshotJson(
                        DistillChunkCodec.readBlob(dao, row.payloadBlobId)
                    )
                    if (snap != null) {
                        return@withTransaction DistillVersionDetail(
                            summary = DistillEntityCodec.entityToVersionSummary(row),
                            snapshot = snap,
                        )
                    }
                }
            }

            val styleRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null }
                ?: return@withTransaction null
            val detail = buildStyleDetailLocked(styleRow, includeSourceText = false)
            if (baseRevision != null && styleRow.revision != baseRevision) {
                throw DistillRevisionConflictException(
                    styleId = styleId,
                    operation = DISTILL_OP_VERSION_CREATE,
                    expectedRevision = baseRevision,
                    currentRevision = styleRow.revision,
                    currentStyle = buildStyleDetailLocked(styleRow, includeSourceText = true),
                )
            }
            val (entity, snapshot) = insertVersionLocked(
                detail = detail,
                name = name.trim(),
                kind = kind,
                isFinalized = kind == DistillVersionKind.FINALIZED,
                finalizedBlockIds = null,
                sourceJobId = sourceJobId,
                renderedOverride = renderedBlockTexts,
                now = now,
            )
            persistOperationInTx(
                existingOp = existingOp,
                nextOp = DistillOperationEntity(
                    operationId = opKey,
                    domain = DISTILL_OP_VERSION_CREATE,
                    targetId = entity.id,
                    restoreGeneration = gen,
                    status = DistillOperationStatus.APPLIED.name,
                    createdAt = now,
                    updatedAt = now,
                ),
                gen = gen,
            )
            DistillVersionDetail(DistillEntityCodec.entityToVersionSummary(entity), snapshot)
        }
    }

    private suspend fun <T> publish(
        styleId: String,
        operationId: String,
        domain: String,
        impactFingerprint: String?,
        resolutions: Map<String, DistillPublicationPreview.Resolution> = emptyMap(),
        prepare: suspend (DistillStyleEntity, String) -> DistillPublication?,
        result: suspend (DistillOperationEntity, Boolean) -> T?,
    ): T? = withContext(Dispatchers.IO) {
        distillPublicationMutex.withLock {
            reconcilePublicationsLocked(styleId)
            val gen = resolveOperationGeneration()
            val settings = settingsStore?.readDistillSettingsSnapshot()
            var pending: DistillPublication? = null
            var pendingCommitFp = ""
            val local = database.withTransaction {
                val existing = operationInGeneration("$domain:$operationId", gen)
                if (existing != null) {
                    require(existing.targetId == styleId) { "Operation belongs to another style" }
                    if (existing.fingerprint.isNotEmpty() && impactFingerprint != null) {
                        require(existing.fingerprint == impactFingerprint) { "Publication preview changed" }
                    }
                    return@withTransaction result(existing, true)
                }
                val row = dao.getStyle(styleId)?.takeIf { it.deletedAt == null } ?: return@withTransaction null
                val draft = prepare(row, gen) ?: return@withTransaction null
                val plan = if (settings == null) draft else draft.planChanges(settings.settings, resolutions) { versionId ->
                    checkNotNull(getVersionDetailLocked(versionId)?.takeIf { it.summary.styleId == styleId }?.snapshot)
                }
                if (plan.changes.isEmpty()) {
                    return@withTransaction result(
                        finishPublicationLocked(plan, gen, "", settings?.settingsRestoreGeneration.orEmpty()),
                        false,
                    )
                }
                val impact = plan.preview()
                if (impact.fingerprint != impactFingerprint) throw DistillPublicationRequired(impact)
                check(gen == currentRestoreGeneration())
                val priorPending = dao.getOperation(plan.pendingKey)
                check(priorPending == null || priorPending.status != DistillOperationStatus.CONFLICT.name) {
                    "Pending publication conflict requires review"
                }
                val commitFp = plan.commitFingerprint()
                val now = clock()
                val oldBlob = priorPending?.payloadBlobId
                val nextBlob = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(plan))
                dao.upsertOperation(
                    DistillOperationEntity(
                        operationId = plan.pendingKey, domain = DISTILL_PUBLISH, targetId = styleId,
                        restoreGeneration = gen, settingsRestoreGeneration = checkNotNull(settings).settingsRestoreGeneration,
                        fingerprint = commitFp, status = DistillOperationStatus.PENDING.name,
                        payloadBlobId = nextBlob,
                        createdAt = now, updatedAt = now,
                    )
                )
                if (!oldBlob.isNullOrBlank() && oldBlob != nextBlob) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldBlob)
                }
                pending = plan
                pendingCommitFp = commitFp
                null
            }
            val plan = pending ?: return@withLock local
            val snapshot = checkNotNull(settings)
            val previewFp = checkNotNull(impactFingerprint)
            val ledgerId = DistillMergePlanner.ledgerOperationId(
                DISTILL_PUBLISH, plan.operationKey, gen, snapshot.settingsRestoreGeneration,
            )
            check(gen == currentRestoreGeneration())
            try {
                checkNotNull(settingsStore).mutateForDistill(
                    operationId = ledgerId,
                    requestFingerprint = pendingCommitFp,
                    expectedSettingsEpoch = snapshot.settingsEpoch,
                    expectedSettingsRestoreGeneration = snapshot.settingsRestoreGeneration,
                    block = plan::apply,
                )
            } catch (aborted: DistillPublicationAborted) {
                // Settings edit threw before committing; remove the PENDING record and surface a fresh preview.
                clearPendingPublicationLocked(plan.pendingKey)
                val freshSettings = checkNotNull(settingsStore).readDistillSettingsSnapshot().settings
                val freshPreview = database.withTransaction {
                    val freshRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null } ?: return@withTransaction null
                    val freshDraft = prepare(freshRow, gen) ?: return@withTransaction null
                    freshDraft.planChanges(freshSettings, resolutions) { versionId ->
                        checkNotNull(getVersionDetailLocked(versionId)?.takeIf { it.summary.styleId == styleId }?.snapshot)
                    }.takeIf { it.changes.isNotEmpty() }?.preview()
                }
                if (freshPreview != null) throw DistillPublicationRequired(freshPreview)
                throw aborted
            } catch (conflict: MutationConflictException) {
                val checkSnap = checkNotNull(settingsStore).readDistillSettingsSnapshot(ledgerId)
                if (checkSnap.receipt == null) {
                    clearPendingPublicationLocked(plan.pendingKey)
                }
                throw conflict
            }
            database.withTransaction {
                check(currentRestoreGeneration() == gen)
                result(finishPublicationLocked(plan, gen, previewFp, snapshot.settingsRestoreGeneration), false)
            }
        }
    }

    private suspend fun clearPendingPublicationLocked(pendingKey: String) {
        database.withTransaction {
            dao.getOperation(pendingKey)?.let {
                dao.deleteOperation(it.operationId)
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, it.payloadBlobId)
            }
        }
    }

    suspend fun reconcilePublications() = withContext(Dispatchers.IO) {
        distillPublicationMutex.withLock { reconcilePublicationsLocked(null) }
    }

    /** Caller must already hold [distillPublicationMutex]. */
    internal suspend fun reconcilePublicationsUnderLock() = reconcilePublicationsLocked(null)

    suspend fun listPublicationConflicts(styleId: String? = null): List<DistillPublicationConflict> =
        withContext(Dispatchers.IO) {
            distillPublicationMutex.withLock {
                reconcilePublicationsLocked(styleId)
                val rows = database.withTransaction {
                    dao.conflictPublications(styleId).mapNotNull { row ->
                        val plan = runCatching {
                            JsonInstant.decodeFromString<DistillPublication>(
                                DistillChunkCodec.readBlob(dao, row.payloadBlobId)
                            )
                        }.getOrNull() ?: return@mapNotNull null
                        row to plan
                    }
                }
                if (rows.isEmpty()) return@withLock emptyList()
                val liveSettings = settingsStore?.readDistillSettingsSnapshot()?.settings
                rows.map { (row, plan) ->
                    DistillPublicationConflict(
                        operationId = row.operationId,
                        styleId = plan.styleId,
                        domain = plan.domain,
                        createdAt = row.createdAt,
                        items = plan.changes.map { change ->
                            val assistant = liveSettings?.assistants?.firstOrNull { it.id.toString() == change.assistantId }
                            val entry = assistant?.promptPreset?.prompts?.singleOrNull { it.identifier == change.entryId }
                            val liveSource = assistant?.distillEntrySources?.get(change.entryId)
                            DistillPublicationConflict.Item(
                                assistantId = change.assistantId,
                                assistantName = assistant?.name ?: change.preview.assistantName,
                                entryId = change.entryId,
                                entryName = entry?.name ?: change.preview.entryName,
                                currentContent = entry?.content,
                                currentFollowing = liveSource?.followFinalized == true,
                                plannedBefore = change.preview.before,
                                plannedAfter = change.preview.after,
                                resolution = change.resolution,
                            )
                        },
                    )
                }
            }
        }

    suspend fun dismissPublicationConflict(operationId: String): Boolean = withContext(Dispatchers.IO) {
        distillPublicationMutex.withLock {
            database.withTransaction {
                val row = dao.getOperation(operationId)
                    ?.takeIf { it.domain == DISTILL_PUBLISH && it.status == DistillOperationStatus.CONFLICT.name }
                    ?: return@withTransaction false
                dao.deleteOperation(row.operationId)
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                true
            }
        }
    }

    private suspend fun reconcilePublicationsLocked(styleId: String?) {
        val store = settingsStore ?: return
        for (row in dao.pendingPublications(styleId)) {
            val plan = database.withTransaction {
                runCatching {
                    JsonInstant.decodeFromString<DistillPublication>(DistillChunkCodec.readBlob(dao, row.payloadBlobId))
                }.getOrNull()
            }
            if (plan == null) {
                database.withTransaction {
                    dao.upsertOperation(row.copy(status = DistillOperationStatus.CONFLICT.name, updatedAt = clock()))
                }
                continue
            }
            val ledgerId = DistillMergePlanner.ledgerOperationId(
                DISTILL_PUBLISH, plan.operationKey, row.restoreGeneration, row.settingsRestoreGeneration,
            )
            val snapshot = store.readDistillSettingsSnapshot(ledgerId)
            val sameGeneration = readRestoreGenerationOrNull() == row.restoreGeneration &&
                snapshot.settingsRestoreGeneration == row.settingsRestoreGeneration
            val applied = sameGeneration && (snapshot.receipt?.requestFingerprint == row.fingerprint ||
                (plan.changes.isNotEmpty() && plan.changes.all { change ->
                    isPublicationChangeProvablyApplied(snapshot.settings, change)
                }))
            val provablyNotApplied = sameGeneration && snapshot.receipt == null &&
                plan.changes.isNotEmpty() &&
                plan.changes.all { change -> isPublicationChangeProvablyUnapplied(snapshot.settings, change) }
            database.withTransaction {
                if (applied) {
                    val alreadyDone = dao.getOperation(plan.operationKey)
                    if (alreadyDone != null && alreadyDone.restoreGeneration == row.restoreGeneration) {
                        dao.deleteOperation(row.operationId)
                        DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                    } else {
                        val styleRow = dao.getStyle(plan.styleId)
                        val pointersMatch = styleRow != null &&
                            styleRow.deletedAt == null &&
                            styleRow.finalizedVersionId == plan.previousVersion &&
                            DistillEntityCodec.decodeStringMap(styleRow.finalizedBlockVersionsJson) == plan.previousBlocks
                        if (pointersMatch) {
                            finishPublicationLocked(
                                plan = plan,
                                generation = row.restoreGeneration,
                                fingerprint = plan.preview().fingerprint,
                                settingsRestoreGeneration = row.settingsRestoreGeneration,
                            )
                        } else {
                            dao.upsertOperation(row.copy(status = DistillOperationStatus.CONFLICT.name, updatedAt = clock()))
                        }
                    }
                } else if (provablyNotApplied) {
                    dao.deleteOperation(row.operationId)
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                } else {
                    // Evidence insufficient (detached-only action, mixed outcome, or generation changed).
                    // Never repeat a settings write on recovery.
                    dao.upsertOperation(row.copy(status = DistillOperationStatus.CONFLICT.name, updatedAt = clock()))
                }
            }
        }
    }

    private fun isPublicationChangeProvablyApplied(
        settings: me.rerere.rikkihub.data.datastore.Settings,
        change: DistillPublication.EntryChange,
    ): Boolean {
        val assistant = settings.assistants.firstOrNull { it.id.toString() == change.assistantId } ?: return false
        if (change.resolution == DistillPublicationPreview.Resolution.KEEP_BOTH) {
            val copyId = change.copyEntryId ?: return false
            val copySource = change.copySource ?: return false
            return assistant.distillEntrySources[change.entryId] == change.updatedSource &&
                assistant.distillEntrySources[copyId] == copySource &&
                assistant.promptPreset.prompts.any { it.identifier == copyId && it.content == change.preview.incoming }
        }
        return change.versionId != null && change.preview.after != null &&
            assistant.distillEntrySources[change.entryId] == change.updatedSource &&
            assistant.promptPreset.prompts.any { it.identifier == change.entryId && it.content == change.preview.after }
    }

    private fun isPublicationChangeProvablyUnapplied(
        settings: me.rerere.rikkihub.data.datastore.Settings,
        change: DistillPublication.EntryChange,
    ): Boolean {
        val assistant = settings.assistants.firstOrNull { it.id.toString() == change.assistantId } ?: return false
        val entry = assistant.promptPreset.prompts.singleOrNull { it.identifier == change.entryId } ?: return false
        if (entry.content.orEmpty() != change.preview.before) return false
        if (assistant.distillEntrySources[change.entryId] != change.source) return false
        if (change.copyEntryId != null && assistant.promptPreset.prompts.any { it.identifier == change.copyEntryId }) {
            return false
        }
        return true
    }

    private suspend fun finishPublicationLocked(
        plan: DistillPublication,
        generation: String,
        fingerprint: String,
        settingsRestoreGeneration: String = "",
    ): DistillOperationEntity {
        val now = clock()
        val row = checkNotNull(dao.getStyle(plan.styleId))
        check(row.deletedAt == null && row.finalizedVersionId == plan.previousVersion &&
            DistillEntityCodec.decodeStringMap(row.finalizedBlockVersionsJson) == plan.previousBlocks)
        val payload = if (plan.domain == DISTILL_OP_STYLE_DELETE) {
            val changed = dao.softDeleteStyle(plan.styleId, deletedAt = now, updatedAt = now) > 0
            val deleteResult = DistillDeleteResult(
                plan.styleId, changed, now.takeIf { changed }, if (changed) plan.operationId else "",
            )
            JsonInstant.encodeToString(
                DistillDeleteReceiptPayload(
                    result = deleteResult,
                    detachedLinks = if (changed) plan.changes else emptyList(),
                    settingsRestoreGeneration = settingsRestoreGeneration,
                )
            )
        } else {
            val saved = if (plan.snapshot != null) {
                val id = checkNotNull(plan.versionId)
                insertSnapshotLocked(
                    plan.styleId, id, plan.versionName, DistillVersionKind.FINALIZED, true, plan.selectedIds,
                    null, now, plan.snapshot,
                )
                JsonInstant.encodeToString(DistillFinalizeReceiptPayload(id, plan.previousVersion, plan.previousBlocks))
            } else ""
            val detail = buildStyleDetailLocked(row, includeSourceText = false)
            val format = detail.outputFormat ?: detail.templateSnapshot?.outputFormat
                ?: DistillEntityCodec.decodeConfigEntity(dao.getConfig(DEFAULT_CONFIG_KEY)).defaultOutputFormat
            val effectiveFinalizedMap = if (plan.nextBlocks.isEmpty() && plan.nextVersion != null) {
                detail.blocks.associate { it.id to plan.nextVersion }
            } else {
                plan.nextBlocks
            }
            val dirty = computeHasUnfinalizedChangesLocked(detail.blocks, effectiveFinalizedMap, format)
            dao.updateStyle(
                row.copy(
                    revision = row.revision + 1L,
                    finalizedVersionId = plan.nextVersion,
                    finalizedBlockVersionsJson = JsonInstant.encodeToString(plan.nextBlocks),
                    hasUnfinalizedChanges = dirty,
                    updatedAt = now,
                )
            )
            plan.consumedOperationId?.let { id ->
                dao.getOperation(id)?.let { previous ->
                    dao.upsertOperation(previous.copy(status = DistillOperationStatus.SUPERSEDED.name, updatedAt = now))
                }
            }
            saved
        }
        val op = DistillOperationEntity(
            operationId = plan.operationKey, domain = plan.domain, targetId = plan.styleId,
            restoreGeneration = generation, status = DistillOperationStatus.APPLIED.name, fingerprint = fingerprint,
            payloadBlobId = if (payload.isEmpty()) "" else DistillChunkCodec.writeBlob(dao, payload),
            createdAt = now, updatedAt = now,
        )
        dao.upsertOperation(op)
        dao.getOperation(plan.pendingKey)?.let {
            dao.deleteOperation(it.operationId)
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, it.payloadBlobId)
        }
        return op
    }

    suspend fun finalizeStyle(
        styleId: String,
        blockIds: List<String>? = null,
        name: String = "",
        renderedBlockTexts: Map<String, String>? = null,
        operationId: String = Uuid.random().toString(),
        baseRevision: Long? = null,
        baseBlockRevisions: Map<String, Long>? = null,
        impactFingerprint: String? = null,
        resolutions: Map<String, DistillPublicationPreview.Resolution> = emptyMap(),
    ): DistillFinalizeResult = publish(
        styleId, operationId, DISTILL_OP_STYLE_FINALIZE, impactFingerprint, resolutions,
        prepare = { styleRow, _ ->
            if (styleRow.unfiled) return@publish null
            val detail = buildStyleDetailLocked(styleRow, includeSourceText = false)
            val requestedBlockIds = blockIds?.filter { it.isNotBlank() }?.distinct()
            val normalizedBlockIds = requestedBlockIds?.filter { id -> detail.blocks.any { it.id == id } }
            if (!requestedBlockIds.isNullOrEmpty() && normalizedBlockIds.isNullOrEmpty()) {
                return@publish null
            }
            val isPerBlock = !normalizedBlockIds.isNullOrEmpty()
            if (baseRevision != null && styleRow.revision != baseRevision) {
                val conflictedBlocks = if (isPerBlock && baseBlockRevisions != null) {
                    val currentById = detail.blocks.associateBy { it.id }
                    normalizedBlockIds!!.filter { id ->
                        val cur = currentById[id]
                        cur == null || baseBlockRevisions[id] != cur.revision
                    }
                } else {
                    normalizedBlockIds ?: detail.blocks.map { it.id }
                }
                if (conflictedBlocks.isNotEmpty() || !isPerBlock || baseBlockRevisions == null) {
                    throw DistillRevisionConflictException(
                        styleId = styleId,
                        operation = DISTILL_OP_STYLE_FINALIZE,
                        expectedRevision = baseRevision,
                        currentRevision = styleRow.revision,
                        currentStyle = buildStyleDetailLocked(styleRow, includeSourceText = true),
                        conflictedBlockIds = conflictedBlocks,
                    )
                }
            }
            val id = Uuid.random().toString()
            val previous = detail.finalizedBlockVersions
            val selected = normalizedBlockIds?.takeIf { it.isNotEmpty() }
            val nextBlocks = if (selected == null) {
                detail.blocks.associate { it.id to id }
            } else {
                val prior = if (previous.isEmpty() && detail.finalizedVersionId != null) {
                    getVersionDetailLocked(detail.finalizedVersionId)?.snapshot?.blocks.orEmpty()
                        .associate { it.id to detail.finalizedVersionId }
                } else previous
                prior + selected.associateWith { id }
            }
            DistillPublication(
                styleId, operationId, DISTILL_OP_STYLE_FINALIZE,
                detail.finalizedVersionId, previous, if (isPerBlock) detail.finalizedVersionId else id, nextBlocks,
                versionId = id, versionName = name.trim(), selectedIds = selected,
                snapshot = versionSnapshotLocked(detail, renderedBlockTexts),
            )
        },
        result = { receipt, replayed ->
            val saved = JsonInstant.decodeFromString<DistillFinalizeReceiptPayload>(
                DistillChunkCodec.readBlob(dao, receipt.payloadBlobId)
            )
            val style = dao.getStyle(styleId)?.takeIf { it.deletedAt == null } ?: return@publish null
            val version = getVersionDetailLocked(saved.versionId) ?: return@publish null
            DistillFinalizeResult.Finalized(
                buildStyleDetailLocked(style, includeSourceText = true), version,
                saved.previousFinalizedVersionId, saved.previousFinalizedBlockVersions, replayed,
            )
        },
    ) ?: DistillFinalizeResult.NotFound(styleId)

    suspend fun undoFinalizeStyle(
        styleId: String,
        previousFinalizedVersionId: String? = null,
        previousFinalizedBlockVersions: Map<String, String>? = null,
        clearFinalization: Boolean = false,
        operationId: String = Uuid.random().toString(),
        baseRevision: Long? = null,
        expectedFinalizedVersionId: String? = null,
        expectedFinalizedBlockVersions: Map<String, String>? = null,
        impactFingerprint: String? = null,
        resolutions: Map<String, DistillPublicationPreview.Resolution> = emptyMap(),
    ): DistillStyleDetail? = publish(
        styleId, operationId, DISTILL_OP_STYLE_UNDO_FINALIZE, impactFingerprint, resolutions,
        prepare = { styleRow, gen ->
            val currentBlockVersions = DistillEntityCodec.decodeStringMap(styleRow.finalizedBlockVersionsJson)
            if (baseRevision != null && styleRow.revision != baseRevision) {
                val hasExplicitFinalizeBasis = expectedFinalizedVersionId != null || expectedFinalizedBlockVersions != null
                val finalizeStateUnchanged = hasExplicitFinalizeBasis &&
                    styleRow.finalizedVersionId == expectedFinalizedVersionId &&
                    (expectedFinalizedBlockVersions == null || currentBlockVersions == expectedFinalizedBlockVersions)
                if (!finalizeStateUnchanged) {
                    throw DistillRevisionConflictException(
                        styleId = styleId,
                        operation = DISTILL_OP_STYLE_UNDO_FINALIZE,
                        expectedRevision = baseRevision,
                        currentRevision = styleRow.revision,
                        currentStyle = buildStyleDetailLocked(styleRow, includeSourceText = true),
                    )
                }
            }

            val resolvedPrevVersionId: String?
            val resolvedPrevBlockVersions: Map<String, String>
            var consumedFinalizeOp: DistillOperationEntity? = null

            if (clearFinalization) {
                resolvedPrevVersionId = null
                resolvedPrevBlockVersions = emptyMap()
            } else {
                val recentFinalize = dao.listOperations(DISTILL_OP_STYLE_FINALIZE, styleId, limit = 10)
                    .firstOrNull {
                        it.restoreGeneration == gen &&
                            it.status == DistillOperationStatus.APPLIED.name &&
                            it.payloadBlobId.isNotBlank()
                    }
                val parsed = recentFinalize?.let { op ->
                    runCatching {
                        JsonInstant.decodeFromString<DistillFinalizeReceiptPayload>(
                            DistillChunkCodec.readBlob(dao, op.payloadBlobId)
                        )
                    }.getOrNull()
                }
                if (parsed != null &&
                    (parsed.versionId == styleRow.finalizedVersionId || parsed.versionId in currentBlockVersions.values) &&
                    (previousFinalizedBlockVersions == null ||
                        (parsed.previousFinalizedBlockVersions == previousFinalizedBlockVersions &&
                            parsed.previousFinalizedVersionId == previousFinalizedVersionId))
                ) {
                    consumedFinalizeOp = recentFinalize
                    resolvedPrevVersionId = parsed.previousFinalizedVersionId
                    resolvedPrevBlockVersions = parsed.previousFinalizedBlockVersions
                } else {
                    throw DistillRevisionConflictException(
                        styleId, DISTILL_OP_STYLE_UNDO_FINALIZE, baseRevision ?: styleRow.revision,
                        styleRow.revision, buildStyleDetailLocked(styleRow, includeSourceText = true),
                    )
                }
            }

            DistillPublication(
                styleId, operationId, DISTILL_OP_STYLE_UNDO_FINALIZE,
                styleRow.finalizedVersionId, currentBlockVersions, resolvedPrevVersionId, resolvedPrevBlockVersions,
                consumedOperationId = consumedFinalizeOp?.operationId,
            )
        },
        result = { _, _ ->
            dao.getStyle(styleId)?.takeIf { it.deletedAt == null }?.let { buildStyleDetailLocked(it, true) }
        },
    )

    suspend fun unfinalizeStyle(
        styleId: String,
        operationId: String = Uuid.random().toString(),
        baseRevision: Long? = null,
        expectedFinalizedVersionId: String? = null,
        expectedFinalizedBlockVersions: Map<String, String>? = null,
        impactFingerprint: String? = null,
        resolutions: Map<String, DistillPublicationPreview.Resolution> = emptyMap(),
    ): DistillStyleDetail? = undoFinalizeStyle(
        styleId = styleId,
        impactFingerprint = impactFingerprint,
        resolutions = resolutions,
        previousFinalizedVersionId = null,
        clearFinalization = true,
        operationId = operationId,
        baseRevision = baseRevision,
        expectedFinalizedVersionId = expectedFinalizedVersionId,
        expectedFinalizedBlockVersions = expectedFinalizedBlockVersions,
    )

    suspend fun restoreVersion(
        styleId: String,
        versionId: String,
        blockIds: List<String>? = null,
        operationId: String = Uuid.random().toString(),
        baseRevision: Long? = null,
        baseBlockRevisions: Map<String, Long>? = null,
    ): DistillRestoreResult = withContext(Dispatchers.IO) {
        val now = clock()
        val gen = resolveOperationGeneration()
        val opKey = "$DISTILL_OP_VERSION_RESTORE:$operationId"
        database.withTransaction {
            val existingOp = operationInGeneration(opKey, gen)
            if (existingOp != null &&
                existingOp.restoreGeneration == gen &&
                existingOp.payloadBlobId.isNotBlank()
            ) {
                val saved = runCatching {
                    JsonInstant.decodeFromString<DistillRestoreResult>(
                        DistillChunkCodec.readBlob(dao, existingOp.payloadBlobId)
                    )
                }.getOrNull()
                if (saved is DistillRestoreResult.Restored) {
                    val freshStyle = dao.getStyle(styleId)?.takeIf { it.deletedAt == null }
                        ?.let { buildStyleDetailLocked(it, includeSourceText = true) }
                        ?: saved.style
                    return@withTransaction saved.copy(style = freshStyle, replayed = true)
                }
            }

            val styleRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null }
                ?: return@withTransaction DistillRestoreResult.NotFound(styleId, versionId)
            val versionRow = dao.getVersion(versionId)?.takeIf { it.styleId == styleId }
                ?: return@withTransaction DistillRestoreResult.NotFound(styleId, versionId)
            val snapshot = DistillEntityCodec.decodeVersionSnapshotJson(
                DistillChunkCodec.readBlob(dao, versionRow.payloadBlobId)
            ) ?: return@withTransaction DistillRestoreResult.NotFound(styleId, versionId)

            val requestedBlockIds = blockIds?.filter { it.isNotBlank() }?.distinct()
            val snapshotById = snapshot.blocks.associateBy { it.id }
            if (!requestedBlockIds.isNullOrEmpty() && requestedBlockIds.none { it in snapshotById }) {
                return@withTransaction DistillRestoreResult.NotFound(styleId, versionId)
            }

            val currentDetail = buildStyleDetailLocked(styleRow, includeSourceText = false)
            if (baseRevision != null && styleRow.revision != baseRevision) {
                val isPartialRestore = !requestedBlockIds.isNullOrEmpty()
                val conflictedBlocks = if (isPartialRestore && baseBlockRevisions != null) {
                    val snapKeyCounts = snapshot.blocks.mapNotNull { it.key?.takeIf(String::isNotBlank) }
                        .groupingBy { it }.eachCount()
                    val curKeyCounts = currentDetail.blocks.mapNotNull { it.key?.takeIf(String::isNotBlank) }
                        .groupingBy { it }.eachCount()
                    val conflicts = ArrayList<String>()
                    for (reqId in requestedBlockIds!!) {
                        val snapBlock = snapshotById[reqId] ?: continue
                        val target = currentDetail.blocks.firstOrNull { it.id == reqId }
                            ?: snapBlock.key
                                ?.takeIf { it.isNotBlank() && snapKeyCounts[it] == 1 && curKeyCounts[it] == 1 }
                                ?.let { k -> currentDetail.blocks.firstOrNull { it.key == k } }
                        if (target != null && baseBlockRevisions[target.id] != target.revision) {
                            conflicts.add(target.id)
                        }
                    }
                    conflicts
                } else {
                    requestedBlockIds ?: currentDetail.blocks.map { it.id }
                }
                if (conflictedBlocks.isNotEmpty() || !isPartialRestore || baseBlockRevisions == null) {
                    throw DistillRevisionConflictException(
                        styleId = styleId,
                        operation = DISTILL_OP_VERSION_RESTORE,
                        expectedRevision = baseRevision,
                        currentRevision = styleRow.revision,
                        currentStyle = buildStyleDetailLocked(styleRow, includeSourceText = true),
                        conflictedBlockIds = conflictedBlocks,
                    )
                }
            }

            val (backupEntity, _) = insertVersionLocked(
                detail = currentDetail,
                name = "",
                kind = DistillVersionKind.BEFORE_RESTORE,
                isFinalized = false,
                finalizedBlockIds = null,
                sourceJobId = null,
                renderedOverride = null,
                now = now,
            )

            val existingBlockEntities = dao.listBlocks(styleId)
            val oldBlobByBlockId = existingBlockEntities.associate { it.id to it.contentBlobId }
            val obsoleteBlobs = ArrayList<String>()
            val restoredBlockIds = ArrayList<String>()
            val rewrittenBlockIds = HashSet<String>()

            val nextBlocks: List<DistillBlock> = if (requestedBlockIds.isNullOrEmpty()) {
                existingBlockEntities.mapNotNullTo(obsoleteBlobs) { it.contentBlobId.takeIf(String::isNotBlank) }
                snapshot.blocks.mapIndexed { idx, block ->
                    restoredBlockIds.add(block.id)
                    rewrittenBlockIds.add(block.id)
                    block.copy(orderIndex = idx, revision = block.revision + 1L, updatedAt = now)
                }
            } else {
                val snapKeyCounts = snapshot.blocks.mapNotNull { it.key?.takeIf(String::isNotBlank) }
                    .groupingBy { it }.eachCount()
                val curKeyCounts = currentDetail.blocks.mapNotNull { it.key?.takeIf(String::isNotBlank) }
                    .groupingBy { it }.eachCount()
                val mutable = currentDetail.blocks.toMutableList()
                for (reqId in requestedBlockIds) {
                    val snapBlock = snapshotById[reqId] ?: continue
                    val idx = mutable.indexOfFirst { it.id == reqId }
                        .takeIf { it >= 0 }
                        ?: snapBlock.key
                            ?.takeIf { it.isNotBlank() && snapKeyCounts[it] == 1 && curKeyCounts[it] == 1 }
                            ?.let { k -> mutable.indexOfFirst { it.key == k } }
                            ?.takeIf { it >= 0 }
                    if (idx != null) {
                        val existing = mutable[idx]
                        oldBlobByBlockId[existing.id]?.takeIf { it.isNotBlank() }?.let(obsoleteBlobs::add)
                        mutable[idx] = snapBlock.copy(
                            id = existing.id,
                            orderIndex = idx,
                            revision = existing.revision + 1L,
                            updatedAt = now,
                        )
                        restoredBlockIds.add(existing.id)
                        rewrittenBlockIds.add(existing.id)
                    } else {
                        mutable.add(snapBlock.copy(orderIndex = mutable.size, revision = 1L, updatedAt = now))
                        restoredBlockIds.add(snapBlock.id)
                        rewrittenBlockIds.add(snapBlock.id)
                    }
                }
                mutable.mapIndexed { idx, block -> block.copy(orderIndex = idx) }
            }

            if (requestedBlockIds.isNullOrEmpty()) {
                dao.deleteBlocksForStyle(styleId)
            }
            val newEntities = nextBlocks.map { block ->
                val existingBlob = oldBlobByBlockId[block.id]
                val blobId = if (block.id in rewrittenBlockIds || existingBlob == null) {
                    DistillChunkCodec.writeBlob(dao, block.content)
                } else {
                    existingBlob
                }
                DistillBlockEntity(
                    id = block.id,
                    styleId = styleId,
                    blockKey = block.key,
                    title = block.title,
                    enabled = block.enabled,
                    orderIndex = block.orderIndex,
                    contentBlobId = blobId,
                    contentLength = block.content.length,
                    contentPreview = DistillEntityCodec.makeBlockPreview(block.content),
                    formatOverrideJson = block.formatOverride?.let { JsonInstant.encodeToString(it) },
                    originJson = block.origin?.let { JsonInstant.encodeToString(it) },
                    revision = block.revision,
                    updatedAt = block.updatedAt,
                )
            }
            if (newEntities.isNotEmpty()) dao.upsertBlocks(newEntities)

            val summaries = nextBlocks.map(DistillEntityCodec::toBlockSummary)
            val nextSummary = if (requestedBlockIds.isNullOrEmpty()) snapshot.summary else styleRow.summary
            val entire = requestedBlockIds.isNullOrEmpty()
            val nextName = if (entire) snapshot.name else styleRow.name
            val templateBlob = if (entire) {
                styleRow.templateSnapshotBlobId?.let(obsoleteBlobs::add)
                snapshot.templateSnapshot?.let {
                    DistillChunkCodec.writeBlob(dao, DistillEntityCodec.encodeTemplateJson(it))
                }
            } else styleRow.templateSnapshotBlobId
            val nextEffective = DistillEntityCodec.computeEffectiveSummary(nextSummary, summaries)

            dao.updateStyle(
                styleRow.copy(
                    revision = styleRow.revision + 1L,
                    name = nextName,
                    summary = nextSummary,
                    effectiveSummary = nextEffective,
                    outputFormatJson = if (entire) snapshot.outputFormat?.let { JsonInstant.encodeToString(it) } else styleRow.outputFormatJson,
                    templateSnapshotBlobId = templateBlob,
                    templateId = if (entire) snapshot.templateId ?: DistillTemplate.BUILTIN_BRIEF_ID else styleRow.templateId,
                    tagsJson = if (entire) JsonInstant.encodeToString(snapshot.tags) else styleRow.tagsJson,
                    sourceMetaJson = if (entire) JsonInstant.encodeToString(snapshot.sourceMeta) else styleRow.sourceMetaJson,
                    coverId = if (entire) snapshot.coverId else styleRow.coverId,
                    blockSummariesJson = DistillEntityCodec.encodeBlockSummaries(summaries),
                    hasStyleContent = nextBlocks.any { it.content.isNotBlank() },
                    hasUnfinalizedChanges = true,
                    updatedAt = now,
                )
            )
            for (blob in obsoleteBlobs.distinct()) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, blob)
            }

            val updated = buildStyleDetailLocked(dao.getStyle(styleId) ?: styleRow, includeSourceText = true)
            val result = DistillRestoreResult.Restored(
                style = updated,
                backupVersionId = backupEntity.id,
                restoredBlockIds = restoredBlockIds,
            )
            val resultBlob = DistillChunkCodec.writeBlob(
                dao,
                JsonInstant.encodeToString(DistillRestoreResult.serializer(), result),
            )
            persistOperationInTx(
                existingOp = existingOp,
                nextOp = DistillOperationEntity(
                    operationId = opKey,
                    domain = DISTILL_OP_VERSION_RESTORE,
                    targetId = styleId,
                    restoreGeneration = gen,
                    status = DistillOperationStatus.APPLIED.name,
                    payloadBlobId = resultBlob,
                    createdAt = now,
                    updatedAt = now,
                ),
                gen = gen,
            )
            result
        }
    }

    suspend fun duplicateFromVersion(
        styleId: String,
        versionId: String,
        newName: String? = null,
        operationId: String = Uuid.random().toString(),
        copyName: ((String) -> String)? = null,
    ): DistillStyleDetail? = withContext(Dispatchers.IO) {
        val now = clock()
        val gen = resolveOperationGeneration()
        val opKey = "$DISTILL_OP_STYLE_DUPLICATE:ver:$operationId"
        database.withTransaction {
            val existingOp = operationInGeneration(opKey, gen)
            if (existingOp != null &&
                existingOp.restoreGeneration == gen &&
                existingOp.status == DistillOperationStatus.APPLIED.name
            ) {
                val existing = dao.getStyle(existingOp.targetId)
                if (existing != null) {
                    return@withTransaction buildStyleDetailLocked(existing, includeSourceText = true)
                }
            }
            val versionRow = dao.getVersion(versionId)?.takeIf { it.styleId == styleId }
                ?: return@withTransaction null
            val snap = DistillEntityCodec.decodeVersionSnapshotJson(
                DistillChunkCodec.readBlob(dao, versionRow.payloadBlobId)
            ) ?: return@withTransaction null
            val resolvedName = newName?.takeIf { it.isNotBlank() }
                ?: copyName?.invoke(snap.name)
                ?: snap.name
            val blockIdMap = LinkedHashMap<String, String>(snap.blocks.size)
            val copiedBlocks = snap.blocks.mapIndexed { idx, block ->
                val newId = Uuid.random().toString()
                blockIdMap[block.id] = newId
                block.copy(
                    id = newId,
                    orderIndex = idx,
                    origin = DistillBlockOrigin(
                        sourceStyleId = styleId,
                        sourceStyleName = snap.name,
                        sourceBlockId = block.id,
                    ),
                    revision = 1L,
                    updatedAt = now,
                )
            }
            val reboundSnapshot = snap.templateSnapshot?.let {
                DistillEntityCodec.rebindTemplateBlockIds(it, blockIdMap)
            }
            createStyleInTx(
                request = DistillCreateStyleRequest(
                    operationId = operationId,
                    styleId = "",
                    name = resolvedName,
                    summary = snap.summary,
                    sourceMeta = snap.sourceMeta,
                    tags = snap.tags,
                    coverId = snap.coverId,
                    blocks = copiedBlocks,
                    templateId = snap.templateId ?: DistillTemplate.BUILTIN_BRIEF_ID,
                    templateSnapshot = reboundSnapshot,
                    outputFormat = snap.outputFormat,
                ),
                opKey = opKey,
                opDomain = DISTILL_OP_STYLE_DUPLICATE,
                gen = gen,
                now = now,
            )
        }
    }

    // ---- Candidates ----

    fun observeCandidates(styleId: String): Flow<List<DistillCandidate>> =
        dao.observeCandidates(styleId).map { listCandidates(styleId) }

    suspend fun listCandidates(styleId: String): List<DistillCandidate> = withReadSnapshot {
        dao.listCandidates(styleId).map { loadCandidateLocked(it) }
    }

    suspend fun getCandidate(candidateId: String): DistillCandidate? = withReadSnapshot {
        val row = dao.getCandidate(candidateId) ?: return@withReadSnapshot null
        loadCandidateLocked(row)
    }

    suspend fun saveCandidate(candidate: DistillCandidate): DistillCandidate = withContext(Dispatchers.IO) {
        val now = clock()
        database.withTransaction {
            val prev = dao.getCandidate(candidate.id)
            val prevRevision = prev?.payloadBlobId
                ?.takeIf { it.isNotBlank() }
                ?.let { DistillEntityCodec.decodeCandidatePayloadJson(DistillChunkCodec.readBlob(dao, it)).revision }
            val nextRevision = if (prevRevision != null) {
                maxOf(prevRevision + 1L, candidate.revision)
            } else {
                candidate.revision.coerceAtLeast(1L)
            }
            val rawBlob = DistillChunkCodec.writeBlob(dao, candidate.rawText)
            val payload = DistillCandidatePayload(
                items = candidate.items,
                missingBlockIds = candidate.missingBlockIds,
                templateSnapshot = candidate.templateSnapshot,
                baseBlocks = candidate.baseBlocks,
                baseOutputFormat = candidate.baseOutputFormat,
                revision = nextRevision,
                scopeMode = candidate.scopeMode,
                adjustmentMeta = candidate.adjustmentMeta,
            )
            val payloadBlob = DistillChunkCodec.writeBlob(
                dao,
                DistillEntityCodec.encodeCandidatePayloadJson(payload),
            )
            val entity = DistillCandidateEntity(
                id = candidate.id.ifBlank { Uuid.random().toString() },
                styleId = candidate.styleId,
                jobId = candidate.jobId,
                attempt = candidate.attempt,
                baseStyleRevision = candidate.baseStyleRevision,
                status = candidate.status.name,
                isCompleteOutput = candidate.isCompleteOutput,
                rawTextBlobId = rawBlob,
                payloadBlobId = payloadBlob,
                createdAt = prev?.createdAt ?: (if (candidate.createdAt > 0L) candidate.createdAt else now),
                updatedAt = now,
            )
            dao.upsertCandidate(entity)
            if (prev != null) {
                if (prev.rawTextBlobId.isNotBlank() && prev.rawTextBlobId != rawBlob) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, prev.rawTextBlobId)
                }
                if (prev.payloadBlobId.isNotBlank() && prev.payloadBlobId != payloadBlob) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, prev.payloadBlobId)
                }
            }
            candidate.copy(
                id = entity.id,
                revision = nextRevision,
                createdAt = entity.createdAt,
                updatedAt = now,
            )
        }
    }

    suspend fun updateCandidateItem(
        styleId: String,
        candidateId: String,
        itemId: String,
        targetBlockId: String? = null,
        updateTargetBlockId: Boolean = false,
        content: String? = null,
        discarded: Boolean? = null,
        expectedCandidateRevision: Long? = null,
        spanEdits: List<DistillCandidateTextSpanEdit>? = null,
        expandToWholeBlock: Boolean = false,
    ): DistillCandidate? = withContext(Dispatchers.IO) {
        val now = clock()
        database.withTransaction {
            val row = dao.getCandidate(candidateId)?.takeIf { it.styleId == styleId }
                ?: return@withTransaction null
            val current = loadCandidateLocked(row)
            if (expectedCandidateRevision != null && current.revision != expectedCandidateRevision) {
                throw DistillCandidateConflictException(
                    styleId = styleId,
                    candidateId = candidateId,
                    errorCode = DistillAdjustmentErrorCodes.CANDIDATE_REVISION_CONFLICT,
                    currentCandidate = current,
                    expectedRevision = expectedCandidateRevision,
                    currentRevision = current.revision,
                )
            }
            var foundItem = false
            val nextItems = current.items.map { item ->
                if (item.itemId != itemId) return@map item
                foundItem = true
                val isSelectionScoped = item.spanEdits.isNotEmpty() && !item.expandedToWholeBlock
                if (isSelectionScoped && !expandToWholeBlock && spanEdits == null && content != null) {
                    throw DistillCandidateConflictException(
                        styleId = styleId,
                        candidateId = candidateId,
                        errorCode = DistillAdjustmentErrorCodes.SELECTION_EXPAND_REQUIRED,
                        currentCandidate = current,
                        expectedRevision = current.revision,
                        currentRevision = current.revision,
                    )
                }
                val nextExpanded = item.expandedToWholeBlock || expandToWholeBlock
                val nextSpanEdits = when {
                    expandToWholeBlock -> item.spanEdits
                    spanEdits != null -> spanEdits
                    else -> item.spanEdits
                }
                val computedContent = when {
                    expandToWholeBlock -> content ?: item.content
                    spanEdits != null && !nextExpanded -> {
                        val base = item.baseContent
                            ?: item.targetBlockId?.let { tid -> current.baseBlocks.firstOrNull { it.id == tid }?.content }
                            ?: ""
                        val activeSpans = spanEdits.filter { !it.discarded }
                        DistillAdjustmentEngine.applySpanEditsDescending(base, activeSpans)
                            ?: throw IllegalArgumentException("Overlapping or out-of-bounds span edits")
                    }
                    else -> content ?: item.content
                }
                val ensuredBaseContent = if (expandToWholeBlock && item.baseContent == null) {
                    item.targetBlockId?.let { tid -> current.baseBlocks.firstOrNull { it.id == tid }?.content }
                        ?: item.baseContent
                } else {
                    item.baseContent
                }
                item.copy(
                    targetBlockId = if (updateTargetBlockId) targetBlockId else item.targetBlockId,
                    content = computedContent,
                    baseContent = ensuredBaseContent,
                    discarded = discarded ?: item.discarded,
                    spanEdits = nextSpanEdits,
                    expandedToWholeBlock = nextExpanded,
                )
            }
            if (!foundItem) return@withTransaction current
            val nextRevision = current.revision + 1L
            val allResolved = nextItems.isNotEmpty() && nextItems.all { it.adopted || it.discarded }
            val nextStatus = when {
                allResolved && nextItems.any { it.adopted } -> DistillCandidateStatus.ADOPTED
                allResolved -> DistillCandidateStatus.DISCARDED
                else -> current.status
            }
            val nextPayload = DistillCandidatePayload(
                items = nextItems,
                missingBlockIds = current.missingBlockIds,
                templateSnapshot = current.templateSnapshot,
                baseBlocks = current.baseBlocks,
                baseOutputFormat = current.baseOutputFormat,
                revision = nextRevision,
                scopeMode = current.scopeMode,
                adjustmentMeta = current.adjustmentMeta,
            )
            val newPayloadBlob = DistillChunkCodec.writeBlob(
                dao,
                DistillEntityCodec.encodeCandidatePayloadJson(nextPayload),
            )
            dao.upsertCandidate(
                row.copy(
                    status = nextStatus.name,
                    payloadBlobId = newPayloadBlob,
                    updatedAt = now,
                ),
            )
            if (row.payloadBlobId.isNotBlank() && row.payloadBlobId != newPayloadBlob) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
            }
            current.copy(
                status = nextStatus,
                items = nextItems,
                revision = nextRevision,
                updatedAt = now,
            )
        }
    }

    suspend fun adoptCandidate(request: DistillAdoptCandidateRequest): DistillAdoptResult =
        withContext(Dispatchers.IO) {
            val now = clock()
            val gen = resolveOperationGeneration()
            val opKey = "$DISTILL_OP_CANDIDATE_ADOPT:${request.operationId}"
            val requestFingerprint = computeAdoptRequestFingerprint(request)
            database.withTransaction {
                val existingOp = operationInGeneration(opKey, gen)
                if (existingOp != null &&
                    existingOp.restoreGeneration == gen &&
                    existingOp.domain == DISTILL_OP_CANDIDATE_ADOPT &&
                    existingOp.targetId == request.styleId &&
                    existingOp.payloadBlobId.isNotBlank()
                ) {
                    if (existingOp.fingerprint.isNotBlank() && existingOp.fingerprint != requestFingerprint) {
                        val currentCand = dao.getCandidate(request.candidateId)
                            ?.takeIf { it.styleId == request.styleId }
                            ?.let { loadCandidateLocked(it) }
                        throw DistillCandidateConflictException(
                            styleId = request.styleId,
                            candidateId = request.candidateId,
                            errorCode = DistillErrorCodes.OPERATION_CONFLICT,
                            currentCandidate = currentCand,
                            expectedRevision = request.expectedCandidateRevision,
                            currentRevision = currentCand?.revision,
                        )
                    }
                    val saved = runCatching {
                        JsonInstant.decodeFromString<DistillAdoptResult>(
                            DistillChunkCodec.readBlob(dao, existingOp.payloadBlobId)
                        )
                    }.getOrNull()
                    if (saved != null) {
                        return@withTransaction markAdoptReplayed(saved)
                    }
                } else if (existingOp != null &&
                    existingOp.restoreGeneration == gen &&
                    existingOp.fingerprint.isNotBlank() &&
                    existingOp.fingerprint != requestFingerprint
                ) {
                    val currentCand = dao.getCandidate(request.candidateId)
                        ?.takeIf { it.styleId == request.styleId }
                        ?.let { loadCandidateLocked(it) }
                    throw DistillCandidateConflictException(
                        styleId = request.styleId,
                        candidateId = request.candidateId,
                        errorCode = DistillErrorCodes.OPERATION_CONFLICT,
                        currentCandidate = currentCand,
                        expectedRevision = request.expectedCandidateRevision,
                        currentRevision = currentCand?.revision,
                    )
                }

                val styleRow = dao.getStyle(request.styleId)?.takeIf { it.deletedAt == null }
                    ?: return@withTransaction DistillAdoptResult.NotFound(request.styleId, request.candidateId)
                val candRow = dao.getCandidate(request.candidateId)?.takeIf { it.styleId == request.styleId }
                    ?: return@withTransaction DistillAdoptResult.NotFound(request.styleId, request.candidateId)
                val candidate = loadCandidateLocked(candRow)
                if (request.expectedCandidateRevision != null &&
                    candidate.revision != request.expectedCandidateRevision
                ) {
                    throw DistillCandidateConflictException(
                        styleId = request.styleId,
                        candidateId = request.candidateId,
                        errorCode = DistillAdjustmentErrorCodes.CANDIDATE_REVISION_CONFLICT,
                        currentCandidate = candidate,
                        expectedRevision = request.expectedCandidateRevision,
                        currentRevision = candidate.revision,
                    )
                }
                val currentDetail = buildStyleDetailLocked(styleRow, includeSourceText = false)
                val blocks = currentDetail.blocks.toMutableList()
                val itemsById = candidate.items.associateBy { it.itemId }

                val conflicts = ArrayList<DistillAdoptConflict>()
                val plannedApplies = ArrayList<Triple<DistillAdoptItemSelection, DistillCandidateBlockItem, DistillAdjustmentEngine.AdoptEvaluation.Apply>>()

                for (sel in request.selections) {
                    val item = itemsById[sel.itemId] ?: continue
                    val targetId = sel.targetBlockId ?: item.targetBlockId
                    val currentBlock = if (!sel.createNewBlock && targetId != null) {
                        blocks.firstOrNull { it.id == targetId }
                    } else {
                        null
                    }
                    val forced = sel.itemId in request.forceOverwriteItemIds
                    when (
                        val eval = DistillAdjustmentEngine.evaluateItemAdoption(
                            selection = sel,
                            item = item,
                            candidate = candidate,
                            currentBlock = currentBlock,
                            forced = forced,
                        )
                    ) {
                        is DistillAdjustmentEngine.AdoptEvaluation.Apply -> {
                            plannedApplies.add(Triple(sel, item, eval))
                        }
                        is DistillAdjustmentEngine.AdoptEvaluation.Conflict -> {
                            conflicts.add(eval.conflict)
                        }
                    }
                }

                var backupVersionId: String? = null
                val adoptedItemIds = ArrayList<String>()
                val appliedSpanIdsByItem = HashMap<String, Set<String>>()

                if (plannedApplies.isNotEmpty()) {
                    val hasActualBlockMutation = plannedApplies.any { (_, _, eval) -> !eval.alreadySatisfied }
                    if (hasActualBlockMutation &&
                        request.createBackupVersion &&
                        currentDetail.blocks.any { it.content.isNotBlank() }
                    ) {
                        val (backupEntity, _) = insertVersionLocked(
                            detail = currentDetail,
                            name = "",
                            kind = DistillVersionKind.BEFORE_ADOPT,
                            isFinalized = false,
                            finalizedBlockIds = null,
                            sourceJobId = candidate.jobId,
                            renderedOverride = null,
                            now = now,
                        )
                        backupVersionId = backupEntity.id
                    }

                    val oldBlockBlobs = dao.listBlocks(request.styleId).associate { it.id to it.contentBlobId }
                    val obsoleteBlobs = ArrayList<String>()
                    val modifiedBlockIds = HashSet<String>()

                    for ((sel, item, eval) in plannedApplies) {
                        val titleToWrite = sel.overrideTitle?.takeIf { it.isNotBlank() }
                            ?: item.heading.ifBlank { item.key?.let(DistillBlockKey::defaultTitle) ?: "" }
                        val targetId = sel.targetBlockId ?: item.targetBlockId
                        val existingIdx = if (!eval.createNewBlock && targetId != null) {
                            blocks.indexOfFirst { it.id == targetId }
                        } else {
                            -1
                        }

                        if (!eval.alreadySatisfied) {
                            if (existingIdx >= 0) {
                                val existing = blocks[existingIdx]
                                blocks[existingIdx] = existing.copy(
                                    content = eval.contentToWrite,
                                    title = sel.overrideTitle?.takeIf { it.isNotBlank() } ?: existing.title,
                                    revision = existing.revision + 1L,
                                    updatedAt = now,
                                )
                                modifiedBlockIds.add(existing.id)
                            } else {
                                val newId = Uuid.random().toString()
                                blocks.add(
                                    DistillBlock(
                                        id = newId,
                                        key = if (sel.createNewBlock) null else item.key,
                                        origin = if (sel.createNewBlock || targetId == null) null
                                            else DistillBlockOrigin(templateBlockId = targetId),
                                        title = titleToWrite,
                                        content = eval.contentToWrite,
                                        enabled = true,
                                        orderIndex = blocks.size,
                                        revision = 1L,
                                        updatedAt = now,
                                    )
                                )
                                modifiedBlockIds.add(newId)
                            }
                        }
                        adoptedItemIds.add(sel.itemId)
                        if (eval.appliedSpanEditIds.isNotEmpty()) {
                            appliedSpanIdsByItem[sel.itemId] = eval.appliedSpanEditIds
                        }
                    }

                    if (modifiedBlockIds.isNotEmpty()) {
                        val normalizedBlocks = blocks.mapIndexed { idx, b -> b.copy(orderIndex = idx) }
                        val entities = normalizedBlocks.map { block ->
                            val prevBlob = oldBlockBlobs[block.id]
                            val blobId = if (block.id in modifiedBlockIds || prevBlob == null) {
                                if (!prevBlob.isNullOrBlank()) obsoleteBlobs.add(prevBlob)
                                DistillChunkCodec.writeBlob(dao, block.content)
                            } else {
                                prevBlob
                            }
                            DistillBlockEntity(
                                id = block.id,
                                styleId = request.styleId,
                                blockKey = block.key,
                                title = block.title,
                                enabled = block.enabled,
                                orderIndex = block.orderIndex,
                                contentBlobId = blobId,
                                contentLength = block.content.length,
                                contentPreview = DistillEntityCodec.makeBlockPreview(block.content),
                                formatOverrideJson = block.formatOverride?.let { JsonInstant.encodeToString(it) },
                                originJson = block.origin?.let { JsonInstant.encodeToString(it) },
                                revision = block.revision,
                                updatedAt = block.updatedAt,
                            )
                        }
                        dao.upsertBlocks(entities)

                        val summaries = normalizedBlocks.map(DistillEntityCodec::toBlockSummary)
                        val effectiveSummary = DistillEntityCodec.computeEffectiveSummary(styleRow.summary, summaries)
                        dao.updateStyle(
                            styleRow.copy(
                                revision = styleRow.revision + 1L,
                                effectiveSummary = effectiveSummary,
                                blockSummariesJson = DistillEntityCodec.encodeBlockSummaries(summaries),
                                hasStyleContent = normalizedBlocks.any { it.content.isNotBlank() },
                                hasUnfinalizedChanges = true,
                                updatedAt = now,
                            )
                        )
                    }

                    val adoptedSet = adoptedItemIds.toSet()
                    val nextItems = candidate.items.map { item ->
                        if (item.itemId !in adoptedSet) {
                            item
                        } else {
                            val appliedSpans = appliedSpanIdsByItem[item.itemId].orEmpty()
                            val nextSpans = if (appliedSpans.isEmpty()) {
                                item.spanEdits
                            } else {
                                item.spanEdits.map { span ->
                                    if (span.editId in appliedSpans) span.copy(applied = true) else span
                                }
                            }
                            item.copy(adopted = true, spanEdits = nextSpans)
                        }
                    }
                    val allResolved = nextItems.all { it.adopted || it.discarded }
                    val nextStatus = if (allResolved) {
                        DistillCandidateStatus.ADOPTED
                    } else {
                        DistillCandidateStatus.PARTIALLY_ADOPTED
                    }
                    val nextRevision = candidate.revision + 1L
                    val nextPayload = DistillCandidatePayload(
                        items = nextItems,
                        missingBlockIds = candidate.missingBlockIds,
                        templateSnapshot = candidate.templateSnapshot,
                        baseBlocks = candidate.baseBlocks,
                        baseOutputFormat = candidate.baseOutputFormat,
                        revision = nextRevision,
                        scopeMode = candidate.scopeMode,
                        adjustmentMeta = candidate.adjustmentMeta,
                    )
                    val newPayloadBlob = DistillChunkCodec.writeBlob(
                        dao,
                        DistillEntityCodec.encodeCandidatePayloadJson(nextPayload),
                    )
                    if (candRow.payloadBlobId.isNotBlank() && candRow.payloadBlobId != newPayloadBlob) {
                        obsoleteBlobs.add(candRow.payloadBlobId)
                    }
                    dao.upsertCandidate(
                        candRow.copy(
                            status = nextStatus.name,
                            payloadBlobId = newPayloadBlob,
                            updatedAt = now,
                        )
                    )
                    for (blob in obsoleteBlobs.distinct()) {
                        DistillChunkCodec.deleteBlobIfUnreferenced(dao, blob)
                    }
                }

                val updatedDetail = buildStyleDetailLocked(dao.getStyle(request.styleId) ?: styleRow, includeSourceText = true)
                val updatedCand = dao.getCandidate(request.candidateId)?.let { loadCandidateLocked(it) } ?: candidate
                val result: DistillAdoptResult = if (conflicts.isEmpty()) {
                    DistillAdoptResult.Adopted(
                        style = updatedDetail,
                        candidate = updatedCand,
                        backupVersionId = backupVersionId,
                        adoptedItemIds = adoptedItemIds,
                    )
                } else {
                    DistillAdoptResult.PartialConflict(
                        style = updatedDetail,
                        candidate = updatedCand,
                        backupVersionId = backupVersionId,
                        adoptedItemIds = adoptedItemIds,
                        conflicts = conflicts,
                    )
                }
                val resultBlob = DistillChunkCodec.writeBlob(
                    dao,
                    JsonInstant.encodeToString(DistillAdoptResult.serializer(), result),
                )
                persistOperationInTx(
                    existingOp = existingOp,
                    nextOp = DistillOperationEntity(
                        operationId = opKey,
                        domain = DISTILL_OP_CANDIDATE_ADOPT,
                        targetId = request.styleId,
                        restoreGeneration = gen,
                        fingerprint = requestFingerprint,
                        status = if (conflicts.isEmpty()) {
                            DistillOperationStatus.APPLIED.name
                        } else {
                            DistillOperationStatus.CONFLICT.name
                        },
                        payloadBlobId = resultBlob,
                        createdAt = now,
                        updatedAt = now,
                    ),
                    gen = gen,
                )
                result
            }
        }

    private fun computeAdoptRequestFingerprint(request: DistillAdoptCandidateRequest): String {
        val canonical = buildString {
            append(request.styleId).append('\u0000')
            append(request.candidateId).append('\u0000')
            append(request.expectedCandidateRevision?.toString().orEmpty()).append('\u0000')
            append(request.createBackupVersion).append('\u0000')
            append(request.forceOverwriteItemIds.sorted().joinToString(",")).append('\u0000')
            for (sel in request.selections) {
                append(sel.itemId).append('|')
                append(sel.targetBlockId.orEmpty()).append('|')
                append(sel.createNewBlock).append('|')
                append(sel.overrideTitle.orEmpty()).append('|')
                append(sel.overrideContent ?: "<null>").append('|')
                append(sel.expectedCurrentContent ?: "<null>").append('|')
                append(sel.expectedCurrentBlockRevision?.toString().orEmpty()).append('|')
                if (sel.overrideSpanEdits != null) {
                    append(JsonInstant.encodeToString(sel.overrideSpanEdits))
                }
                append('\n')
            }
        }
        return DistillEntityCodec.sha256Hex(canonical)
    }

    suspend fun discardCandidate(styleId: String, candidateId: String): Boolean = withContext(Dispatchers.IO) {
        val now = clock()
        database.withTransaction {
            val row = dao.getCandidate(candidateId)?.takeIf { it.styleId == styleId }
                ?: return@withTransaction false
            dao.upsertCandidate(row.copy(status = DistillCandidateStatus.DISCARDED.name, updatedAt = now))
            true
        }
    }

    suspend fun saveCandidateAsNewStyle(
        styleId: String,
        candidateId: String,
        itemIds: Set<String>? = null,
        newName: String? = null,
        operationId: String = Uuid.random().toString(),
        expectedCandidateRevision: Long? = null,
        overrideContents: Map<String, String> = emptyMap(),
        includeBaseBlocks: Boolean = false,
    ): DistillStyleDetail? = withContext(Dispatchers.IO) {
        val now = clock()
        val gen = resolveOperationGeneration()
        val opKey = "$DISTILL_OP_STYLE_CREATE:cand:$operationId"
        database.withTransaction {
            val existingOp = operationInGeneration(opKey, gen)
            if (existingOp != null &&
                existingOp.restoreGeneration == gen &&
                existingOp.status == DistillOperationStatus.APPLIED.name
            ) {
                val existing = dao.getStyle(existingOp.targetId)
                if (existing != null) {
                    return@withTransaction buildStyleDetailLocked(existing, includeSourceText = true)
                }
            }
            val styleRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null }
                ?: return@withTransaction null
            val candRow = dao.getCandidate(candidateId)?.takeIf { it.styleId == styleId }
                ?: return@withTransaction null
            val style = buildStyleDetailLocked(styleRow, includeSourceText = false)
            val candidate = loadCandidateLocked(candRow)
            if (expectedCandidateRevision != null && candidate.revision != expectedCandidateRevision) {
                throw DistillCandidateConflictException(
                    styleId = styleId,
                    candidateId = candidateId,
                    errorCode = DistillAdjustmentErrorCodes.CANDIDATE_REVISION_CONFLICT,
                    currentCandidate = candidate,
                    expectedRevision = expectedCandidateRevision,
                    currentRevision = candidate.revision,
                )
            }
            val selectedItems = candidate.items.filter { item ->
                !item.discarded && (itemIds == null || item.itemId in itemIds)
            }
            if (selectedItems.isEmpty() && !includeBaseBlocks) return@withTransaction null
            val blockIdMap = LinkedHashMap<String, String>()
            val baseBlocksSource = candidate.baseBlocks.ifEmpty { style.blocks }
            val blocks: List<DistillBlock> = if (includeBaseBlocks && baseBlocksSource.isNotEmpty()) {
                val itemByTargetId = LinkedHashMap<String, DistillCandidateBlockItem>()
                for (item in selectedItems) {
                    val targetId = item.targetBlockId ?: continue
                    val prev = itemByTargetId[targetId]
                    if (prev == null || (prev.matchKind != DistillCandidateMatchKind.MATCHED &&
                            item.matchKind == DistillCandidateMatchKind.MATCHED)
                    ) {
                        itemByTargetId[targetId] = item
                    }
                }
                val merged = baseBlocksSource.mapIndexed { idx, baseBlock ->
                    val matched = itemByTargetId[baseBlock.id]
                    val newId = Uuid.random().toString()
                    blockIdMap[baseBlock.id] = newId
                    val content = matched?.let { overrideContents[it.itemId] ?: it.content } ?: baseBlock.content
                    baseBlock.copy(
                        id = newId,
                        content = content,
                        orderIndex = idx,
                        origin = DistillBlockOrigin(
                            sourceStyleId = style.id,
                            sourceStyleName = style.name,
                            sourceBlockId = baseBlock.id,
                        ),
                        revision = 1L,
                        updatedAt = now,
                    )
                }.toMutableList()
                for (item in selectedItems) {
                    if (item.targetBlockId != null && baseBlocksSource.any { it.id == item.targetBlockId }) continue
                    val newId = Uuid.random().toString()
                    merged.add(
                        DistillBlock(
                            id = newId,
                            key = item.key,
                            title = item.heading.ifBlank { item.key?.let(DistillBlockKey::defaultTitle) ?: "" },
                            content = overrideContents[item.itemId] ?: item.content,
                            enabled = true,
                            orderIndex = merged.size,
                            origin = DistillBlockOrigin(
                                sourceStyleId = style.id,
                                sourceStyleName = style.name,
                                sourceBlockId = item.targetBlockId,
                            ),
                            revision = 1L,
                            updatedAt = now,
                        ),
                    )
                }
                merged
            } else {
                selectedItems.mapIndexed { idx, item ->
                    val targetBlock = item.targetBlockId?.let { tid -> baseBlocksSource.firstOrNull { it.id == tid } }
                    val newId = Uuid.random().toString()
                    if (targetBlock != null) blockIdMap[targetBlock.id] = newId
                    DistillBlock(
                        id = newId,
                        key = targetBlock?.key ?: item.key,
                        title = targetBlock?.title ?: item.heading.ifBlank { item.key?.let(DistillBlockKey::defaultTitle) ?: "" },
                        content = overrideContents[item.itemId] ?: item.content,
                        enabled = true,
                        orderIndex = idx,
                        formatOverride = targetBlock?.formatOverride,
                        origin = DistillBlockOrigin(
                            sourceStyleId = style.id,
                            sourceStyleName = style.name,
                            sourceBlockId = targetBlock?.id,
                        ),
                        revision = 1L,
                        updatedAt = now,
                    )
                }
            }
            if (blocks.isEmpty()) return@withTransaction null
            val baseTemplateSnap = candidate.templateSnapshot ?: style.templateSnapshot
            val reboundSnapshot = baseTemplateSnap?.let { snap ->
                if (includeBaseBlocks) {
                    val tplToOld = DistillEntityCodec.resolveTemplateToStyleBlockMap(snap, baseBlocksSource)
                    val combinedMap = LinkedHashMap<String, String>(blockIdMap.size + tplToOld.size).apply {
                        for ((tplId, oldBlockId) in tplToOld) {
                            blockIdMap[oldBlockId]?.let { put(tplId, it) }
                        }
                        putAll(blockIdMap)
                    }
                    DistillEntityCodec.rebindTemplateBlockIds(snap, combinedMap)
                } else {
                    DistillEntityCodec.rebindTemplateBlockIds(snap, blockIdMap)
                }
            }
            createStyleInTx(
                request = DistillCreateStyleRequest(
                    operationId = operationId,
                    styleId = "",
                    name = newName?.takeIf { it.isNotBlank() } ?: style.name,
                    summary = style.summary,
                    sourceMeta = style.sourceMeta,
                    tags = style.tags,
                    coverId = style.coverId,
                    blocks = blocks,
                    templateId = style.templateId,
                    templateSnapshot = reboundSnapshot,
                    outputFormat = candidate.baseOutputFormat ?: style.outputFormat,
                ),
                opKey = opKey,
                opDomain = DISTILL_OP_STYLE_CREATE,
                gen = gen,
                now = now,
            )
        }
    }

    // ---- User Templates (built-in baselines read-only; edits/deletes never touch existing styles/versions/jobs) ----

    fun observeUserTemplates(): Flow<List<DistillTemplate>> =
        dao.observeUserTemplates().map { listUserTemplates() }

    suspend fun listUserTemplates(): List<DistillTemplate> = withReadSnapshot {
        dao.listUserTemplates().mapNotNull { row -> loadUserTemplateLocked(row) }
    }

    suspend fun getUserTemplate(templateId: String): DistillTemplate? = withReadSnapshot {
        val row = dao.getUserTemplate(templateId)?.takeIf { it.deletedAt == null }
            ?: return@withReadSnapshot null
        loadUserTemplateLocked(row)
    }

    suspend fun saveUserTemplate(request: DistillTemplateSaveRequest): DistillTemplateSaveResult =
        withContext(Dispatchers.IO) {
            val tpl = request.template
            if (isBuiltInTemplateId(tpl.id) || tpl.builtIn) {
                return@withContext DistillTemplateSaveResult.BuiltInReadOnly(tpl.id)
            }
            val now = clock()
            val gen = resolveOperationGeneration()
            val opKey = "$DISTILL_OP_TEMPLATE_SAVE:${request.operationId}"
            database.withTransaction {
                val existingOp = operationInGeneration(opKey, gen)
                if (existingOp != null &&
                    existingOp.restoreGeneration == gen &&
                    existingOp.payloadBlobId.isNotBlank()
                ) {
                    val saved = runCatching {
                        JsonInstant.decodeFromString<DistillTemplateSaveResult>(
                            DistillChunkCodec.readBlob(dao, existingOp.payloadBlobId)
                        )
                    }.getOrNull()
                    if (saved != null) return@withTransaction markTemplateSaveReplayed(saved)
                }

                val existingRow = dao.getUserTemplate(tpl.id)
                val existingTemplate = existingRow?.takeIf { it.deletedAt == null }?.let { loadUserTemplateLocked(it) }
                if (existingTemplate != null &&
                    !request.forceOverwrite &&
                    request.baseRevision != null &&
                    existingTemplate.revision != request.baseRevision
                ) {
                    val conflict = DistillTemplateSaveResult.Conflict(
                        baseTemplate = request.baseTemplate,
                        currentTemplate = existingTemplate,
                        proposedTemplate = tpl,
                    )
                    val blob = DistillChunkCodec.writeBlob(
                        dao,
                        JsonInstant.encodeToString(DistillTemplateSaveResult.serializer(), conflict),
                    )
                    persistOperationInTx(
                        existingOp = existingOp,
                        nextOp = DistillOperationEntity(
                            operationId = opKey,
                            domain = DISTILL_OP_TEMPLATE_SAVE,
                            targetId = tpl.id,
                            restoreGeneration = gen,
                            status = DistillOperationStatus.CONFLICT.name,
                            payloadBlobId = blob,
                            createdAt = now,
                            updatedAt = now,
                        ),
                        gen = gen,
                    )
                    return@withTransaction conflict
                }

                val nextRevision = (existingRow?.revision ?: 0L) + 1L
                val savedTemplate = tpl.copy(
                    id = tpl.id.ifBlank { Uuid.random().toString() },
                    builtIn = false,
                    revision = nextRevision,
                    createdAt = existingRow?.createdAt ?: (if (tpl.createdAt > 0L) tpl.createdAt else now),
                    updatedAt = now,
                )
                val newBlob = DistillChunkCodec.writeBlob(dao, DistillEntityCodec.encodeTemplateJson(savedTemplate))
                val oldBlob = existingRow?.payloadBlobId
                dao.upsertUserTemplate(
                    DistillTemplateEntity(
                        id = savedTemplate.id,
                        name = savedTemplate.name,
                        tier = savedTemplate.tier.name,
                        baseBuiltInId = savedTemplate.baseBuiltInId,
                        revision = nextRevision,
                        payloadBlobId = newBlob,
                        deletedAt = null,
                        createdAt = savedTemplate.createdAt,
                        updatedAt = now,
                    )
                )
                if (!oldBlob.isNullOrBlank() && oldBlob != newBlob) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldBlob)
                }
                val result = DistillTemplateSaveResult.Saved(template = savedTemplate)
                val resultBlob = DistillChunkCodec.writeBlob(
                    dao,
                    JsonInstant.encodeToString(DistillTemplateSaveResult.serializer(), result),
                )
                persistOperationInTx(
                    existingOp = existingOp,
                    nextOp = DistillOperationEntity(
                        operationId = opKey,
                        domain = DISTILL_OP_TEMPLATE_SAVE,
                        targetId = savedTemplate.id,
                        restoreGeneration = gen,
                        status = DistillOperationStatus.APPLIED.name,
                        payloadBlobId = resultBlob,
                        createdAt = now,
                        updatedAt = now,
                    ),
                    gen = gen,
                )
                result
            }
        }

    suspend fun restoreUserTemplateFromBaseline(
        templateId: String,
        baseline: DistillTemplate,
        operationId: String = Uuid.random().toString(),
    ): DistillTemplateSaveResult = withContext(Dispatchers.IO) {
        if (isBuiltInTemplateId(templateId)) {
            return@withContext DistillTemplateSaveResult.BuiltInReadOnly(templateId)
        }
        val now = clock()
        val gen = resolveOperationGeneration()
        val opKey = "$DISTILL_OP_TEMPLATE_SAVE:$operationId"
        database.withTransaction {
            val existingOp = operationInGeneration(opKey, gen)
            if (existingOp != null &&
                existingOp.restoreGeneration == gen &&
                existingOp.payloadBlobId.isNotBlank()
            ) {
                val saved = runCatching {
                    JsonInstant.decodeFromString<DistillTemplateSaveResult>(
                        DistillChunkCodec.readBlob(dao, existingOp.payloadBlobId)
                    )
                }.getOrNull()
                if (saved != null) return@withTransaction markTemplateSaveReplayed(saved)
            }

            val existingRow = dao.getUserTemplate(templateId)
            val current = existingRow?.takeIf { it.deletedAt == null }?.let { loadUserTemplateLocked(it) }
            val nextRevision = (existingRow?.revision ?: 0L) + 1L
            val restoredTemplate = if (current != null) {
                current.restoreFrom(baseline, preserveMetadata = true, nowMs = now).copy(
                    id = templateId,
                    builtIn = false,
                    revision = nextRevision,
                    createdAt = existingRow.createdAt,
                    updatedAt = now,
                )
            } else {
                baseline.duplicateAsUserTemplate(
                    newName = existingRow?.name?.takeIf { it.isNotBlank() } ?: baseline.name,
                    newId = templateId,
                    nowMs = now,
                ).copy(
                    revision = nextRevision,
                    createdAt = existingRow?.createdAt ?: now,
                    updatedAt = now,
                )
            }

            val newBlob = DistillChunkCodec.writeBlob(dao, DistillEntityCodec.encodeTemplateJson(restoredTemplate))
            val oldBlob = existingRow?.payloadBlobId
            dao.upsertUserTemplate(
                DistillTemplateEntity(
                    id = restoredTemplate.id,
                    name = restoredTemplate.name,
                    tier = restoredTemplate.tier.name,
                    baseBuiltInId = restoredTemplate.baseBuiltInId,
                    revision = nextRevision,
                    payloadBlobId = newBlob,
                    deletedAt = null,
                    createdAt = restoredTemplate.createdAt,
                    updatedAt = now,
                )
            )
            if (!oldBlob.isNullOrBlank() && oldBlob != newBlob) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldBlob)
            }

            val result = DistillTemplateSaveResult.Saved(template = restoredTemplate)
            val resultBlob = DistillChunkCodec.writeBlob(
                dao,
                JsonInstant.encodeToString(DistillTemplateSaveResult.serializer(), result),
            )
            persistOperationInTx(
                existingOp = existingOp,
                nextOp = DistillOperationEntity(
                    operationId = opKey,
                    domain = DISTILL_OP_TEMPLATE_SAVE,
                    targetId = restoredTemplate.id,
                    restoreGeneration = gen,
                    status = DistillOperationStatus.APPLIED.name,
                    payloadBlobId = resultBlob,
                    createdAt = now,
                    updatedAt = now,
                ),
                gen = gen,
            )
            result
        }
    }

    suspend fun softDeleteUserTemplate(templateId: String): Boolean = withContext(Dispatchers.IO) {
        if (isBuiltInTemplateId(templateId)) return@withContext false
        val now = clock()
        dao.softDeleteUserTemplate(templateId, deletedAt = now, updatedAt = now) > 0
    }

    suspend fun restoreSoftDeletedUserTemplate(templateId: String): DistillTemplate? =
        withContext(Dispatchers.IO) {
            if (isBuiltInTemplateId(templateId)) return@withContext null
            val now = clock()
            database.withTransaction {
                dao.restoreSoftDeletedUserTemplate(templateId, updatedAt = now)
                val row = dao.getUserTemplate(templateId)?.takeIf { it.deletedAt == null }
                    ?: return@withTransaction null
                loadUserTemplateLocked(row)
            }
        }

    // ---- Jobs & Operations Read Queries (C owns job execution/recovery; D1 owns merge/undo receipts) ----

    fun observeJob(
        jobId: String,
        includeStreamingPreview: Boolean = true,
        includeOutputText: Boolean = true,
    ): Flow<DistillJob?> = combine(
        dao.observeJob(jobId),
        dao.observeJobPreview(jobId),
    ) { row, preview ->
        Pair(row, preview)
    }.distinctUntilChanged().map { (row, _) ->
        if (row == null) null else getJob(jobId, includeStreamingPreview, includeOutputText)
    }.distinctUntilChanged()

    suspend fun getJob(
        jobId: String,
        includeStreamingPreview: Boolean = true,
        includeOutputText: Boolean = true,
    ): DistillJob? = withReadSnapshot {
        val row = dao.getJob(jobId) ?: return@withReadSnapshot null
        loadJobLocked(row, includeStreamingPreview, includeOutputText)
    }

    suspend fun listJobsForStyle(styleId: String): List<DistillJobBrief> = withContext(Dispatchers.IO) {
        dao.listJobsForStyle(styleId).map(DistillEntityCodec::entityToJobBrief)
    }

    suspend fun getOperationRecord(operationId: String): DistillOperationRecord? = withReadSnapshot {
        val row = dao.getOperation(operationId) ?: return@withReadSnapshot null
        loadOperationRecordLocked(row)
    }

    suspend fun listOperationRecords(
        domain: String,
        targetId: String? = null,
        limit: Int = 50,
    ): List<DistillOperationRecord> = withReadSnapshot {
        dao.listOperations(domain, targetId, limit).map { loadOperationRecordLocked(it) }
    }

    // ---- Draft recovery ----

    suspend fun getDraftRecovery(styleId: String, clientKey: String): DistillDraftRecovery? =
        withReadSnapshot {
            val row = dao.getDraftRecovery(styleId, clientKey) ?: return@withReadSnapshot null
            val payload = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
            if (payload.isBlank()) return@withReadSnapshot null
            DistillDraftRecovery(
                styleId = row.styleId,
                clientKey = row.clientKey,
                baseRevision = row.baseRevision,
                pendingOperationId = row.pendingOperationId,
                draftPayloadJson = payload,
                updatedAt = row.updatedAt,
            )
        }

    suspend fun listDraftRecoveries(clientKey: String? = null): List<DistillDraftRecovery> =
        withReadSnapshot {
            dao.listDraftRecoveries(clientKey).mapNotNull { row ->
                val payload = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
                if (payload.isBlank()) null else DistillDraftRecovery(
                    styleId = row.styleId,
                    clientKey = row.clientKey,
                    baseRevision = row.baseRevision,
                    pendingOperationId = row.pendingOperationId,
                    draftPayloadJson = payload,
                    updatedAt = row.updatedAt,
                )
            }
        }

    suspend fun saveDraftRecovery(draft: DistillDraftRecovery) = withContext(Dispatchers.IO) {
        val now = clock()
        database.withTransaction {
            val prev = dao.getDraftRecovery(draft.styleId, draft.clientKey)
            val blobId = DistillChunkCodec.writeBlob(dao, draft.draftPayloadJson)
            dao.upsertDraftRecovery(
                DistillDraftRecoveryEntity(
                    styleId = draft.styleId,
                    clientKey = draft.clientKey,
                    baseRevision = draft.baseRevision,
                    pendingOperationId = draft.pendingOperationId,
                    payloadBlobId = blobId,
                    updatedAt = now,
                )
            )
            if (prev != null && prev.payloadBlobId.isNotBlank() && prev.payloadBlobId != blobId) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, prev.payloadBlobId)
            }
        }
    }

    suspend fun clearDraftRecovery(styleId: String, clientKey: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val prev = dao.getDraftRecovery(styleId, clientKey) ?: return@withTransaction
            dao.deleteDraftRecovery(styleId, clientKey)
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, prev.payloadBlobId)
        }
    }

    // ---- Private transactional loaders & helpers ----

    private suspend fun buildStyleDetailLocked(
        entity: DistillStyleEntity,
        includeSourceText: Boolean,
        overrideActiveJob: DistillJobBrief? = null,
        readBlob: suspend (String?) -> String = { DistillChunkCodec.readBlob(dao, it) },
        preloadedBlocks: List<DistillBlockEntity>? = null,
        preloadedSource: DistillSourceEntity? = null,
        hasPreloadedSource: Boolean = false,
        preloadedPendingCandidates: Int? = null,
        preloadedVersionCount: Int? = null,
    ): DistillStyleDetail {
        val blockRows = preloadedBlocks ?: dao.listBlocks(entity.id)
        val blocks = blockRows.map { loadBlockLocked(it, readBlob) }
        val sourceRow = if (hasPreloadedSource) preloadedSource else dao.getLatestSourceForStyle(entity.id)
        val source = sourceRow?.let {
            loadSourceLocked(it, includeContent = includeSourceText, readBlob = readBlob)
        }
        val templateSnapshot = loadTemplateBlobLocked(entity.templateSnapshotBlobId, readBlob)
        val supplement = readBlob(entity.supplementBlobId)
        val pendingCandidates = preloadedPendingCandidates ?: dao.countPendingCandidates(entity.id)
        val versionCount = preloadedVersionCount ?: dao.countVersions(entity.id)
        val activeJob = overrideActiveJob ?: resolveActiveJobBriefLocked(entity)
        val summaries = blocks.map(DistillEntityCodec::toBlockSummary)
        val effective = entity.effectiveSummary.takeIf { it.isNotBlank() }
            ?: DistillEntityCodec.computeEffectiveSummary(entity.summary, summaries)
        return DistillStyleDetail(
            id = entity.id,
            revision = entity.revision,
            name = entity.name,
            summary = entity.summary,
            effectiveSummary = effective,
            sourceMeta = DistillEntityCodec.decodeSourceMeta(entity.sourceMetaJson),
            tags = DistillEntityCodec.decodeStringList(entity.tagsJson),
            favorite = entity.favorite,
            manualOrder = entity.manualOrder,
            coverId = entity.coverId,
            blocks = blocks,
            source = source,
            selection = DistillEntityCodec.decodeSelection(entity.selectionJson),
            templateId = entity.templateId,
            templateSnapshot = templateSnapshot,
            outputFormat = DistillEntityCodec.decodeOutputFormat(entity.outputFormatJson),
            supplementText = supplement,
            modelConfig = DistillEntityCodec.decodeModelSelection(entity.modelConfigJson),
            selectedBlockIds = DistillEntityCodec.decodeNullableStringList(entity.selectedBlockIdsJson),
            extractScopeMode = DistillEntityCodec.parseScopeMode(entity.extractScopeMode),
            extractTargetMode = DistillEntityCodec.parseTargetMode(entity.extractTargetMode),
            finalizedVersionId = entity.finalizedVersionId,
            finalizedBlockVersions = DistillEntityCodec.decodeStringMap(entity.finalizedBlockVersionsJson),
            hasUnfinalizedChanges = entity.hasUnfinalizedChanges,
            activeJob = activeJob,
            pendingCandidateCount = pendingCandidates,
            versionCount = versionCount,
            deletedAt = entity.deletedAt,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
            unfiled = entity.unfiled,
        )
    }

    private suspend fun resolveActiveJobBriefLocked(entity: DistillStyleEntity): DistillJobBrief? {
        val attention = dao.listEffectiveAttentionJobsForStyleInTx(entity.id)
        val job = entity.activeJobId?.let { activeId ->
            attention.firstOrNull { it.id == activeId }
        } ?: attention.firstOrNull()
            ?: return null
        return DistillEntityCodec.entityToJobBrief(job)
    }

    private suspend fun loadBlockLocked(
        entity: DistillBlockEntity,
        readBlob: suspend (String?) -> String = { DistillChunkCodec.readBlob(dao, it) },
    ): DistillBlock = DistillBlock(
        id = entity.id,
        key = entity.blockKey,
        title = entity.title,
        content = readBlob(entity.contentBlobId),
        enabled = entity.enabled,
        orderIndex = entity.orderIndex,
        formatOverride = DistillEntityCodec.decodeBlockFormatOverride(entity.formatOverrideJson),
        origin = DistillEntityCodec.decodeBlockOrigin(entity.originJson),
        revision = entity.revision,
        updatedAt = entity.updatedAt,
    )

    private suspend fun loadSourceLocked(
        entity: DistillSourceEntity,
        includeContent: Boolean,
        readBlob: suspend (String?) -> String = { DistillChunkCodec.readBlob(dao, it) },
    ): DistillSource = DistillSource(
        id = entity.id,
        styleId = entity.styleId,
        version = entity.version,
        title = entity.title,
        content = if (includeContent) readBlob(entity.contentBlobId) else "",
        charLength = entity.charLength,
        sha256 = entity.sha256,
        createdAt = entity.createdAt,
        updatedAt = entity.updatedAt,
    )

    private suspend fun loadCandidateLocked(entity: DistillCandidateEntity): DistillCandidate {
        val rawText = DistillChunkCodec.readBlob(dao, entity.rawTextBlobId)
        val payload = DistillEntityCodec.decodeCandidatePayloadJson(
            DistillChunkCodec.readBlob(dao, entity.payloadBlobId)
        )
        return DistillCandidate(
            id = entity.id,
            styleId = entity.styleId,
            jobId = entity.jobId,
            attempt = entity.attempt,
            baseStyleRevision = entity.baseStyleRevision,
            status = DistillEntityCodec.parseCandidateStatus(entity.status),
            isCompleteOutput = entity.isCompleteOutput,
            rawText = rawText,
            items = payload.items,
            missingBlockIds = payload.missingBlockIds,
            templateSnapshot = payload.templateSnapshot,
            baseBlocks = payload.baseBlocks,
            baseOutputFormat = payload.baseOutputFormat,
            revision = payload.revision.coerceAtLeast(1L),
            scopeMode = payload.scopeMode,
            adjustmentMeta = payload.adjustmentMeta,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
        )
    }

    private suspend fun loadUserTemplateLocked(row: DistillTemplateEntity): DistillTemplate? {
        val raw = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
        return DistillEntityCodec.decodeTemplateJson(raw)?.copy(
            id = row.id,
            name = row.name,
            builtIn = false,
            baseBuiltInId = row.baseBuiltInId,
            revision = row.revision,
            createdAt = row.createdAt,
            updatedAt = row.updatedAt,
        )
    }

    private suspend fun loadTemplateBlobLocked(
        blobId: String?,
        readBlob: suspend (String?) -> String = { DistillChunkCodec.readBlob(dao, it) },
    ): DistillTemplate? {
        if (blobId.isNullOrBlank()) return null
        return DistillEntityCodec.decodeTemplateJson(readBlob(blobId))
    }

    private suspend fun loadJobLocked(
        entity: DistillJobEntity,
        includeStreamingPreview: Boolean,
        includeOutputText: Boolean,
    ): DistillJob {
        val previewRow = dao.getJobPreview(entity.id)
        val resolvedPreview = DistillJobPreviewMerge.resolve(entity, previewRow)
        val preview = if (includeStreamingPreview && resolvedPreview.previewBlobId != null) {
            DistillChunkCodec.readBlob(dao, resolvedPreview.previewBlobId)
        } else null
        val output = if (includeOutputText && !entity.outputBlobId.isNullOrBlank()) {
            DistillChunkCodec.readBlob(dao, entity.outputBlobId)
        } else null
        return DistillJob(
            id = entity.id,
            styleId = entity.styleId,
            operationId = entity.operationId,
            attempt = entity.attempt,
            seq = resolvedPreview.seq,
            processToken = entity.processToken,
            restoreGeneration = entity.restoreGeneration,
            status = DistillEntityCodec.parseJobStatus(entity.status),
            pauseRequested = entity.pauseRequested,
            stopRequested = entity.stopRequested,
            targetStyleRevision = entity.targetStyleRevision,
            isFirstExtract = entity.isFirstExtract,
            sourceId = entity.sourceId,
            sourceVersion = entity.sourceVersion,
            sourceBlobId = entity.sourceBlobId,
            selection = DistillEntityCodec.decodeSelection(entity.selectionJson),
            templateId = entity.templateId,
            templateSnapshot = loadTemplateBlobLocked(entity.templateSnapshotBlobId),
            expectedBlocks = DistillEntityCodec.decodeExpectedBlocks(entity.expectedBlocksJson),
            modelConfig = DistillEntityCodec.decodeModelSelection(entity.modelConfigJson)
                ?: DistillModelSelection(),
            hasStreamingPreview = resolvedPreview.hasStreamingPreview,
            hasOutputText = !entity.outputBlobId.isNullOrBlank(),
            streamingPreviewText = preview,
            outputText = output,
            candidateId = entity.candidateId,
            inputReceiptStatus = DistillEntityCodec.parseReceiptStatus(entity.inputReceiptStatus),
            inputTotalBytes = entity.inputTotalBytes,
            inputRetainedBytes = entity.inputRetainedBytes,
            finishReasonRaw = entity.finishReasonRaw,
            stopReason = entity.stopReason,
            outputConfirmed = entity.outputConfirmed,
            usage = DistillEntityCodec.decodeJobUsage(resolvedPreview.usageJson),
            errorCode = entity.errorCode,
            errorHttpStatus = entity.errorHttpStatus,
            appliedToStyle = entity.appliedToStyle,
            createdAt = entity.createdAt,
            updatedAt = resolvedPreview.updatedAt,
            finishedAt = entity.finishedAt,
            batches = DistillEntityCodec.loadBatches(dao, entity),
        )
    }

    private suspend fun loadOperationRecordLocked(row: DistillOperationEntity): DistillOperationRecord {
        val rawPayload = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
        val payloadJson = if (row.domain == DISTILL_OP_STYLE_UPDATE && rawPayload.startsWith(DistillReceiptPayloadCodec.GZIP_PREFIX)) {
            runCatching { DistillReceiptPayloadCodec.decode(rawPayload) }.getOrDefault(rawPayload)
        } else {
            rawPayload
        }
        return DistillOperationRecord(
            operationId = row.operationId,
            domain = row.domain,
            targetId = row.targetId,
            restoreGeneration = row.restoreGeneration,
            settingsRestoreGeneration = row.settingsRestoreGeneration,
            fingerprint = row.fingerprint,
            status = DistillEntityCodec.parseOperationStatus(row.status),
            payloadJson = payloadJson,
            createdAt = row.createdAt,
            updatedAt = row.updatedAt,
        )
    }

    private suspend fun insertVersionLocked(
        detail: DistillStyleDetail,
        name: String,
        kind: DistillVersionKind,
        isFinalized: Boolean,
        finalizedBlockIds: List<String>?,
        sourceJobId: String?,
        renderedOverride: Map<String, String>?,
        now: Long,
    ): Pair<DistillVersionEntity, DistillVersionSnapshot> {
        val snapshot = versionSnapshotLocked(detail, renderedOverride)
        val entity = insertSnapshotLocked(
            detail.id, Uuid.random().toString(), name, kind, isFinalized, finalizedBlockIds, sourceJobId, now, snapshot,
        )
        return entity to snapshot
    }

    private suspend fun versionSnapshotLocked(
        detail: DistillStyleDetail,
        renderedOverride: Map<String, String>?,
    ): DistillVersionSnapshot {
        val outputFormat = detail.outputFormat
            ?: detail.templateSnapshot?.outputFormat
            ?: DistillEntityCodec.decodeConfigEntity(dao.getConfig(DEFAULT_CONFIG_KEY)).defaultOutputFormat
        val renderedTexts = renderedOverride ?: run {
            val activeRendered = DistillFormatRenderer.renderAssistantPreview(
                blocks = detail.blocks.map { it.toFormatInput() },
                outputFormat = outputFormat,
                isSample = false,
                includeDisabled = false,
                includeEmpty = false,
            ).entries.associate { it.blockId to it.renderedContent }
            buildMap(detail.blocks.size) {
                detail.blocks.forEachIndexed { idx, block ->
                    val active = activeRendered[block.id]
                    if (active != null) {
                        put(block.id, active)
                    } else if (block.content.isNotBlank()) {
                        put(
                            block.id,
                            DistillFormatRenderer.renderBlock(
                                input = block.toFormatInput(),
                                baseFormat = outputFormat,
                                displayIndex = idx + 1,
                            ),
                        )
                    }
                }
            }
        }

        return DistillVersionSnapshot(
            name = detail.name,
            summary = detail.summary,
            sourceMeta = detail.sourceMeta,
            tags = detail.tags,
            coverId = detail.coverId,
            blocks = detail.blocks,
            renderedBlockTexts = renderedTexts,
            templateId = detail.templateId,
            templateSnapshot = detail.templateSnapshot,
            outputFormat = outputFormat,
            sourceId = detail.source?.id,
            sourceVersion = detail.source?.version ?: 0L,
        )
    }

    private suspend fun insertSnapshotLocked(
        styleId: String,
        versionId: String,
        name: String,
        kind: DistillVersionKind,
        isFinalized: Boolean,
        finalizedBlockIds: List<String>?,
        sourceJobId: String?,
        now: Long,
        snapshot: DistillVersionSnapshot,
    ): DistillVersionEntity {
        val nextNum = (dao.maxVersionNumber(styleId) ?: 0) + 1
        val payloadBlobId = DistillChunkCodec.writeBlob(
            dao,
            DistillEntityCodec.encodeVersionSnapshotJson(snapshot),
        )
        val entity = DistillVersionEntity(
            id = versionId,
            styleId = styleId,
            versionNumber = nextNum,
            name = name,
            kind = kind.name,
            isFinalized = isFinalized,
            finalizedBlockIdsJson = finalizedBlockIds?.let { JsonInstant.encodeToString(it) },
            coverId = snapshot.coverId,
            sourceJobId = sourceJobId,
            payloadBlobId = payloadBlobId,
            createdAt = now,
        )
        dao.insertVersion(entity)
        return entity
    }

    private suspend fun computeHasUnfinalizedChangesLocked(
        currentBlocks: List<DistillBlock>,
        finalizedBlockVersions: Map<String, String>,
        outputFormat: DistillOutputFormat?,
    ): Boolean {
        val snapshotCache = HashMap<String, DistillVersionSnapshot?>()
        suspend fun loadSnapshot(verId: String): DistillVersionSnapshot? =
            snapshotCache.getOrPut(verId) {
                dao.getVersion(verId)?.let { row ->
                    DistillEntityCodec.decodeVersionSnapshotJson(
                        DistillChunkCodec.readBlob(dao, row.payloadBlobId)
                    )
                }
            }

        val currentById = currentBlocks.associateBy { it.id }
        for (block in currentBlocks) {
            if (block.content.isBlank()) continue
            val verId = finalizedBlockVersions[block.id] ?: return true
            val snapshot = loadSnapshot(verId) ?: return true
            val snapBlock = snapshot.blocks.firstOrNull { it.id == block.id } ?: return true
            if (snapshot.outputFormat != outputFormat || snapBlock.orderIndex != block.orderIndex ||
                snapBlock.content != block.content ||
                snapBlock.title != block.title ||
                snapBlock.enabled != block.enabled ||
                snapBlock.formatOverride != block.formatOverride
            ) {
                return true
            }
        }
        for ((blockId, verId) in finalizedBlockVersions) {
            val snapshot = loadSnapshot(verId) ?: return true
            val snapBlock = snapshot.blocks.firstOrNull { it.id == blockId } ?: continue
            if (snapBlock.content.isBlank()) continue
            val cur = currentById[blockId] ?: return true
            if (cur.content != snapBlock.content ||
                cur.title != snapBlock.title ||
                cur.enabled != snapBlock.enabled ||
                cur.formatOverride != snapBlock.formatOverride
            ) {
                return true
            }
        }
        return false
    }

    private suspend fun searchActiveStyleIdsLocked(
        rawQuery: String,
        activeStyles: List<DistillStyleEntity>,
    ): Set<String> {
        val needle = rawQuery.trim()
        if (needle.isEmpty()) return emptySet()
        val matched = LinkedHashSet<String>(dao.searchActiveStyleIds(needle))
        val lowerNeedle = needle.lowercase()

        for (style in activeStyles) {
            if (style.id in matched) continue
            val tags = DistillEntityCodec.decodeStringList(style.tagsJson)
            val blocks = DistillEntityCodec.decodeBlockSummaries(style.blockSummariesJson)
            val hit = style.name.lowercase().contains(lowerNeedle) ||
                style.summary.lowercase().contains(lowerNeedle) ||
                style.effectiveSummary.lowercase().contains(lowerNeedle) ||
                DistillEntityCodec.decodeSourceMeta(style.sourceMetaJson).any {
                    it.workTitle.lowercase().contains(lowerNeedle) || it.author.lowercase().contains(lowerNeedle)
                } ||
                tags.any { it.lowercase().contains(lowerNeedle) } ||
                blocks.any {
                    it.title.lowercase().contains(lowerNeedle) ||
                        it.preview.lowercase().contains(lowerNeedle)
                }
            if (hit) {
                matched.add(style.id)
            }
        }

        // Check multi-chunk blocks for matches straddling 32K chunk boundaries.
        val largeBlocks = dao.listLargeActiveBlocks(DISTILL_CHUNK_MAX_CHARS - 2)
        for (block in largeBlocks) {
            if (block.styleId in matched) continue
            if (DistillChunkCodec.containsAcrossChunks(dao, block.contentBlobId, lowerNeedle)) {
                matched.add(block.styleId)
            }
        }
        return matched
    }

    private fun latestJobBriefByStyle(jobs: List<DistillJobEntity>): Map<String, DistillJobBrief> {
        val map = LinkedHashMap<String, DistillJobBrief>()
        for (job in jobs) {
            if (job.styleId !in map) {
                map[job.styleId] = DistillEntityCodec.entityToJobBrief(job)
            }
        }
        return map
    }

    private fun filterAndSortLibrary(
        styles: List<DistillStyleSummary>,
        query: DistillLibraryQuery,
        searchMatchedIds: Set<String>?,
    ): List<DistillStyleSummary> {
        val filtered = styles.filter { style ->
            if (query.favoriteOnly && !style.favorite) return@filter false
            if (!query.tag.isNullOrBlank() && query.tag !in style.tags) return@filter false
            if (searchMatchedIds != null && style.id !in searchMatchedIds) return@filter false
            if (!query.blockKeyFilter.isNullOrBlank()) {
                val hasKey = style.blocks.any { it.key == query.blockKeyFilter && it.hasContent }
                if (!hasKey) return@filter false
            }
            if (!query.blockTitleFilter.isNullOrBlank()) {
                val hasTitle = style.blocks.any { it.title == query.blockTitleFilter && it.hasContent }
                if (!hasTitle) return@filter false
            }
            true
        }
        return when (query.sortBy) {
            DistillLibrarySort.RECENTLY_UPDATED -> filtered.sortedByDescending { it.updatedAt }
            DistillLibrarySort.MANUAL_ORDER -> filtered.sortedWith(
                compareBy<DistillStyleSummary> { it.manualOrder }.thenByDescending { it.updatedAt }
            )
            DistillLibrarySort.CREATED_DESC -> filtered.sortedByDescending { it.createdAt }
            DistillLibrarySort.NAME_ASC -> filtered.sortedWith(
                compareBy<DistillStyleSummary> { it.name.lowercase() }.thenByDescending { it.updatedAt }
            )
        }
    }

    private fun collectSortedTags(styles: List<DistillStyleEntity>): List<String> {
        val tags = LinkedHashSet<String>()
        for (style in styles) {
            for (tag in DistillEntityCodec.decodeStringList(style.tagsJson)) {
                if (tag.isNotBlank()) tags.add(tag)
            }
        }
        return tags.sorted()
    }

    private fun isBuiltInTemplateId(id: String): Boolean =
        DistillTemplate.isBuiltInId(id)

    private fun markUpdateReplayed(result: DistillStyleUpdateResult): DistillStyleUpdateResult =
        when (result) {
            is DistillStyleUpdateResult.Applied -> result.copy(replayed = true)
            is DistillStyleUpdateResult.PartialConflict -> result.copy(replayed = true)
            is DistillStyleUpdateResult.NotFound -> result
        }

    private fun markAdoptReplayed(result: DistillAdoptResult): DistillAdoptResult =
        when (result) {
            is DistillAdoptResult.Adopted -> result.copy(replayed = true)
            is DistillAdoptResult.PartialConflict -> result.copy(replayed = true)
            is DistillAdoptResult.NotFound -> result
        }

    private fun markTemplateSaveReplayed(result: DistillTemplateSaveResult): DistillTemplateSaveResult =
        when (result) {
            is DistillTemplateSaveResult.Saved -> result.copy(replayed = true)
            is DistillTemplateSaveResult.Conflict -> result.copy(replayed = true)
            is DistillTemplateSaveResult.BuiltInReadOnly -> result
        }

    @Serializable
    private data class DistillFinalizeReceiptPayload(
        val versionId: String,
        val previousFinalizedVersionId: String? = null,
        val previousFinalizedBlockVersions: Map<String, String> = emptyMap(),
    )

    @Serializable
    private data class DistillDeleteReceiptPayload(
        val result: DistillDeleteResult,
        val detachedLinks: List<DistillPublication.EntryChange> = emptyList(),
        val settingsRestoreGeneration: String = "",
    )

    private fun decodeDeleteReceipt(raw: String): DistillDeleteReceiptPayload =
        runCatching { JsonInstant.decodeFromString<DistillDeleteReceiptPayload>(raw) }
            .getOrElse { DistillDeleteReceiptPayload(JsonInstant.decodeFromString<DistillDeleteResult>(raw)) }

    companion object {
        const val DEFAULT_CONFIG_KEY = DISTILL_DEFAULT_CONFIG_KEY
        private const val MAX_STYLE_DETAIL_CACHED_BLOBS = 128
        private const val MAX_STYLE_DETAIL_CACHED_SINGLE_BLOB_CHARS = 2_097_152
        private const val MAX_STYLE_DETAIL_CACHED_TOTAL_CHARS = 4_194_304
    }
}

/**
 * Shared identity-verified merge helper for [DistillJobEntity] + [DistillJobPreviewEntity].
 *
 * When a `distill_job_preview` row matches `(job_id, attempt, restore_generation, process_token)`,
 * it is authoritative over the legacy `distill_job.streaming_preview_blob_id` column — including
 * when `preview_blob_id == ""` (explicit clear on reset, never falling back to legacy text).
 */
internal object DistillJobPreviewMerge {
    data class ResolvedPreviewState(
        val previewBlobId: String?,
        val hasStreamingPreview: Boolean,
        val seq: Long,
        val usageJson: String,
        val updatedAt: Long,
        val fromPreviewTable: Boolean,
    )

    fun matchesIdentity(entity: DistillJobEntity, preview: DistillJobPreviewEntity): Boolean =
        preview.jobId == entity.id &&
            preview.attempt == entity.attempt &&
            preview.restoreGeneration == entity.restoreGeneration &&
            preview.processToken == entity.processToken

    fun resolve(entity: DistillJobEntity, preview: DistillJobPreviewEntity?): ResolvedPreviewState {
        if (preview != null && matchesIdentity(entity, preview)) {
            val previewBlobId = preview.previewBlobId.ifBlank { null }
            val mergedSeq = maxOf(entity.seq, preview.seq)
            val mergedUsageJson = if (
                preview.seq >= entity.seq &&
                preview.usageJson.isNotBlank() &&
                (preview.usageJson != "{}" || entity.usageJson.isBlank() || entity.usageJson == "{}")
            ) {
                preview.usageJson
            } else {
                entity.usageJson
            }
            return ResolvedPreviewState(
                previewBlobId = previewBlobId,
                hasStreamingPreview = previewBlobId != null,
                seq = mergedSeq,
                usageJson = mergedUsageJson,
                updatedAt = maxOf(entity.updatedAt, preview.updatedAt),
                fromPreviewTable = true,
            )
        }
        val legacyBlobId = entity.streamingPreviewBlobId?.takeIf { it.isNotBlank() }
        return ResolvedPreviewState(
            previewBlobId = legacyBlobId,
            hasStreamingPreview = legacyBlobId != null,
            seq = entity.seq,
            usageJson = entity.usageJson,
            updatedAt = entity.updatedAt,
            fromPreviewTable = false,
        )
    }

    fun mergeEntityWithPreviewToBrief(
        entity: DistillJobEntity,
        preview: DistillJobPreviewEntity?,
        live: DistillJob? = null,
    ): DistillJobBrief {
        val resolved = resolve(entity, preview)
        val dbBrief = DistillEntityCodec.entityToJobBrief(entity).copy(
            seq = resolved.seq,
            updatedAt = resolved.updatedAt,
        )
        return if (live != null && live.attempt == dbBrief.attempt && live.seq >= dbBrief.seq) {
            live.toBrief()
        } else {
            dbBrief
        }
    }
}

/**
 * Lossless GZIP+Base64 codec for `style_update` operation receipt payloads with full backward
 * compatibility for legacy plaintext JSON (v1) receipts.
 */
internal object DistillReceiptPayloadCodec {
    internal const val GZIP_PREFIX = "gz1:"

    fun encode(json: String): String {
        if (json.isEmpty()) return ""
        val rawBytes = json.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(minOf(rawBytes.size, 8_192))
        GZIPOutputStream(out).use { gzip ->
            gzip.write(rawBytes)
        }
        return GZIP_PREFIX + Base64.getEncoder().encodeToString(out.toByteArray())
    }

    fun decode(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(GZIP_PREFIX)) {
            return stored
        }
        val compressed = Base64.getDecoder().decode(stored.substring(GZIP_PREFIX.length))
        return GZIPInputStream(ByteArrayInputStream(compressed)).use { gzip ->
            gzip.readBytes().toString(Charsets.UTF_8)
        }
    }
}
