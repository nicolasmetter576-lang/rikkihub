package me.rerere.rikkihub.data.distill

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.document.book.BookFormat
import me.rerere.document.book.BookIssueKind
import me.rerere.document.book.BookPageKind
import me.rerere.document.book.BookReader
import me.rerere.document.book.BookSection
import me.rerere.document.book.BookSectionKind
import me.rerere.document.book.BookText
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tavern.token.TokenCounter
import java.io.File
import java.io.InputStream
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.uuid.Uuid

/** The text and metadata a job sends for an active material, tied to the revision it was read from. */
data class DistillMaterialSource(
    val materialId: String,
    val revision: Long,
    val title: String,
    /** Null when the text file is gone, or when loaded as metadata-only by [DistillMaterialService.activeSources]. */
    val text: String?,
    /** True when part of the book was left out. */
    val isExcerpt: Boolean,
    val textFile: String,
    val sections: List<DistillMaterialSection>,
    /** Effective UTF-16 ranges for this run (after chapter selection, exclusions, and sampling). */
    val ranges: List<DistillTextRange> = emptyList(),
    /** Assigned target block IDs; in assigned mode, empty means unassigned (not sent). */
    val blockIds: List<String> = emptyList(),
    /** Allowed UTF-16 ranges (selected chapters minus user exclusions). */
    val allowed: List<DistillTextRange> = emptyList(),
    /** Sampling configuration persisted on this material. */
    val sampling: DistillSampling = DistillSampling(),
    /** True when prior manual ranges or exclusions could not be accurately remapped and need user confirmation before sending. */
    val rangesNeedReview: Boolean = false,
)

@Serializable
private data class DistillMaterialPageRecoverySnapshot(
    val pageNumber: Int,
    val status: String,
    val lowConfidenceLinesJson: String = "[]",
    val startOffset: Int = -1,
    val endOffset: Int = -1,
    val errorMessage: String? = null,
    val revision: Long = 1L,
    val updatedAt: Long = 0L,
    /** Populated only when unanchored or differing from `preRefineTextFile[startOffset..endOffset)`. */
    val overrideText: String? = null,
)

@Serializable
private data class DistillMaterialPagePostRefineState(
    val pageNumber: Int,
    val status: String,
    val startOffset: Int = -1,
    val endOffset: Int = -1,
    val revision: Long = 1L,
    val updatedAt: Long = 0L,
)

/** Snapshot persisted into `distill_text_chunk` before AI refine so original state can be restored atomically. */
@Serializable
private data class DistillMaterialRecoverySnapshot(
    val textFile: String,
    val charLength: Int,
    val sections: List<DistillMaterialSection>,
    val sampling: DistillSampling,
    val excluded: List<DistillTextRange>,
    val issues: List<DistillMaterialIssue>,
    val refinedTextFile: String,
    val refinedRevision: Long,
    val refineSessionId: String? = null,
    val savedAt: Long,
    val pages: List<DistillMaterialPageRecoverySnapshot> = emptyList(),
    val refinedPages: List<DistillMaterialPagePostRefineState> = emptyList(),
    val hasPageSnapshot: Boolean = false,
)

private class TransactionAbortedException : RuntimeException()

/** Imports books and keeps their contents, selection, sampling, pages and files consistent for phone and web. */
class DistillMaterialService(
    private val database: AppDatabase,
    private val store: DistillMaterialStore,
    private val importDirectory: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao: DistillDao get() = database.distillDao()

    /** Every section change also updates its material row, so watching the rows is enough. */
    fun observe(styleId: String): Flow<List<DistillMaterial>> = dao.observeMaterials(styleId)
        .map { list(styleId) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    suspend fun list(styleId: String): List<DistillMaterial> = withContext(Dispatchers.IO) {
        database.withTransaction { dao.listMaterials(styleId).map { load(it) } }
    }

    suspend fun get(materialId: String): DistillMaterial? = withContext(Dispatchers.IO) {
        database.withTransaction { dao.getMaterial(materialId)?.let { load(it) } }
    }

    /**
     * Reads [input] and adds it as an active material of the style.
     * When [append] is false (default), existing active materials are deactivated to preserve single-book semantics;
     * when [append] is true, existing active materials remain active.
     * [materialId] is chosen by the caller, so repeating an import returns the first result.
     *
     * @throws me.rerere.document.book.BookReadException when the file cannot be used
     * @return null when the style does not exist
     */
    suspend fun import(
        styleId: String,
        materialId: String,
        fileName: String,
        input: InputStream,
        append: Boolean = false,
    ): DistillMaterial? = withContext(Dispatchers.IO) {
        Uuid.parse(materialId)
        dao.getMaterial(materialId)?.let { existing ->
            require(existing.styleId == styleId) { "Material belongs to another style" }
            return@withContext load(existing)
        }
        importDirectory.mkdirs()
        val upload = File.createTempFile("material-", ".tmp", importDirectory)
        try {
            upload.outputStream().use { output -> copy(input, output) }
            val book = BookReader.read(upload, fileName)
            currentCoroutineContext().ensureActive()
            val sections = toSections(book)
            val keepOriginal = book.keepOriginal
            val charset = if (book.format == BookFormat.PDF) null else book.charset
            store.exclusive {
                val textFile = store.publishText(book.text)
                val originalFile = if (keepOriginal) store.publishOriginal(upload) else null
                var committed = false
                try {
                    database.withTransaction {
                        if (dao.getStyle(styleId)?.takeIf { it.deletedAt == null } == null) return@withTransaction null
                        dao.getMaterial(materialId)?.let { existing ->
                            require(existing.styleId == styleId) { "Material belongs to another style" }
                            return@withTransaction load(existing)
                        }
                        val now = clock()
                        if (!append) dao.deactivateMaterials(styleId, now)
                        val entity = DistillMaterialEntity(
                            id = materialId,
                            styleId = styleId,
                            title = book.title,
                            author = book.author,
                            fileName = fileName,
                            format = book.format.name.lowercase(),
                            charset = charset,
                            textFile = textFile,
                            originalFile = originalFile,
                            charLength = book.text.length,
                            orderIndex = dao.nextMaterialOrder(styleId),
                            issuesJson = encodeIssues(book),
                            createdAt = now,
                            updatedAt = now,
                        )
                        dao.insertMaterial(entity)
                        writeSections(materialId, sections)
                        val pages = toMaterialPages(materialId, book, now)
                        if (pages.isNotEmpty()) {
                            dao.upsertMaterialPages(pages)
                        }
                        committed = true
                        load(entity)
                    }
                } finally {
                    if (!committed) {
                        store.deleteUncommitted(textFile)
                        store.deleteUncommitted(originalFile)
                    }
                }
            }
        } finally {
            upload.delete()
        }
    }

    /**
     * Atomically imports a pre-parsed material (such as a PDF with scan pages and binary `.orig` file,
     * including a pure scanned PDF whose initial [text] is empty).
     * Repeating with the same [materialId] returns the existing material.
     */
    suspend fun importPrepared(
        styleId: String,
        materialId: String,
        title: String,
        author: String = "",
        fileName: String,
        format: String,
        text: String,
        sections: List<DistillMaterialSection>,
        issues: List<DistillMaterialIssue> = emptyList(),
        charset: String? = null,
        originalSource: File? = null,
        pages: List<DistillMaterialPageEntity> = emptyList(),
        append: Boolean = false,
    ): DistillMaterial? = withContext(Dispatchers.IO) {
        Uuid.parse(materialId)
        dao.getMaterial(materialId)?.let { existing ->
            require(existing.styleId == styleId) { "Material belongs to another style" }
            return@withContext load(existing)
        }
        val normalizedSections = validateAndDescribeSections(text, sections)
        val normalizedFormat = format.lowercase()
        val normalizedCharset = if (normalizedFormat == "pdf") null else charset
        val cleanTitle = title.trim().ifEmpty { fileName.substringAfterLast('/').substringBeforeLast('.').ifEmpty { fileName } }
        store.exclusive {
            val textFile = store.publishText(text)
            val originalFile = originalSource?.let { store.publishOriginal(it) }
            var committed = false
            try {
                database.withTransaction {
                    if (dao.getStyle(styleId)?.takeIf { it.deletedAt == null } == null) return@withTransaction null
                    dao.getMaterial(materialId)?.let { existing ->
                        require(existing.styleId == styleId) { "Material belongs to another style" }
                        return@withTransaction load(existing)
                    }
                    val now = clock()
                    if (!append) dao.deactivateMaterials(styleId, now)
                    val entity = DistillMaterialEntity(
                        id = materialId,
                        styleId = styleId,
                        title = cleanTitle,
                        author = author.trim(),
                        fileName = fileName,
                        format = normalizedFormat,
                        charset = normalizedCharset,
                        textFile = textFile,
                        originalFile = originalFile,
                        charLength = text.length,
                        orderIndex = dao.nextMaterialOrder(styleId),
                        issuesJson = JsonInstant.encodeToString(issues),
                        createdAt = now,
                        updatedAt = now,
                    )
                    dao.insertMaterial(entity)
                    writeSections(materialId, normalizedSections)
                    val normalizedPages = normalizePreparedPages(materialId, text, pages, now)
                    if (normalizedPages.isNotEmpty()) {
                        dao.upsertMaterialPages(normalizedPages)
                    }
                    committed = true
                    load(entity)
                }
            } finally {
                if (!committed) {
                    store.deleteUncommitted(textFile)
                    store.deleteUncommitted(originalFile)
                }
            }
        }
    }

    /**
     * Stores verbatim pasted text as a named material without modifying any character.
     * Repeating with the same [materialId] returns the existing material.
     * Defaults to appending alongside existing active materials (`append = true`).
     */
    suspend fun paste(
        styleId: String,
        materialId: String,
        title: String,
        text: String,
        append: Boolean = true,
    ): DistillMaterial? = withContext(Dispatchers.IO) {
        Uuid.parse(materialId)
        require(text.isNotBlank()) { "Pasted text is empty" }
        dao.getMaterial(materialId)?.let { existing ->
            require(existing.styleId == styleId) { "Material belongs to another style" }
            return@withContext load(existing)
        }
        val cleanTitle = title.trim().ifEmpty { DEFAULT_PASTED_TITLE }
        val sections = buildPlainSections(text, cleanTitle)
        store.exclusive {
            val textFile = store.publishText(text)
            var committed = false
            try {
                database.withTransaction {
                    if (dao.getStyle(styleId)?.takeIf { it.deletedAt == null } == null) return@withTransaction null
                    dao.getMaterial(materialId)?.let { existing ->
                        require(existing.styleId == styleId) { "Material belongs to another style" }
                        return@withTransaction load(existing)
                    }
                    val now = clock()
                    if (!append) dao.deactivateMaterials(styleId, now)
                    val entity = DistillMaterialEntity(
                        id = materialId,
                        styleId = styleId,
                        title = cleanTitle,
                        author = "",
                        fileName = "$cleanTitle.txt",
                        format = "text",
                        charset = null,
                        textFile = textFile,
                        originalFile = null,
                        charLength = text.length,
                        active = true,
                        orderIndex = dao.nextMaterialOrder(styleId),
                        issuesJson = "[]",
                        createdAt = now,
                        updatedAt = now,
                    )
                    dao.insertMaterial(entity)
                    writeSections(materialId, sections)
                    committed = true
                    load(entity)
                }
            } finally {
                if (!committed) store.deleteUncommitted(textFile)
            }
        }
    }

    suspend fun edit(materialId: String, baseRevision: Long, edit: DistillMaterialEdit): DistillMaterialResult =
        withContext(Dispatchers.IO) {
            changing(materialId, baseRevision) { row, now, _ ->
                val sections = dao.listMaterialSections(materialId).map { it.section }
                val excluded = decodeExcluded(row.excludedJson)
                val sampling = decodeSampling(row.samplingJson)
                when (edit) {
                    is DistillMaterialEdit.Rename -> row.copy(title = edit.title.trim().ifEmpty { row.title })
                    is DistillMaterialEdit.Select -> {
                        val chosen = edit.sections.toSet()
                        val nextSections = sections.mapIndexed { index, it -> it.copy(selected = index in chosen) }
                        writeSections(materialId, nextSections)
                        val oldAllowed = allowedRangesOnFile(row.textFile, sections, excluded, row.charLength)
                        val newAllowed = allowedRangesOnFile(row.textFile, nextSections, excluded, row.charLength)
                        val nextSampling = reconcileSamplingOnAllowedChange(
                            textFile = row.textFile,
                            sampling = sampling,
                            oldAllowed = oldAllowed,
                            newAllowed = newAllowed,
                            charLength = row.charLength,
                        )
                        row.copy(samplingJson = JsonInstant.encodeToString(nextSampling))
                    }
                    is DistillMaterialEdit.RenameSection -> {
                        writeSections(
                            materialId,
                            sections.mapIndexed { index, it ->
                                if (index == edit.section) it.copy(title = edit.title.trim()) else it
                            },
                        )
                        row
                    }
                    is DistillMaterialEdit.Split -> {
                        val index = sections.indexOfFirst { edit.offset > it.start && edit.offset < it.end }
                        require(index >= 0) { "Split position is not inside a section" }
                        val old = sections[index]
                        val text = requireNotNull(read(row, old.start, old.end)) { "Material text is unavailable" }
                        val cut = DistillEditing.snapSurrogateOffset(text, edit.offset - old.start)
                        require(cut in 1 until text.length) { "Split position is not inside a section" }
                        val parts = listOf(
                            describe(text.substring(0, cut), old.copy(end = old.start + cut)),
                            describe(
                                text.substring(cut),
                                old.copy(title = edit.title.trim(), start = old.start + cut, startPage = null),
                            ),
                        )
                        writeSections(materialId, sections.take(index) + parts + sections.drop(index + 1))
                        row
                    }
                    is DistillMaterialEdit.MergeUp -> {
                        require(edit.section in 1..sections.lastIndex) { "Section cannot be merged" }
                        val first = sections[edit.section - 1]
                        val second = sections[edit.section]
                        val merged = first.copy(
                            end = second.end,
                            tokens = first.tokens + second.tokens,
                            preview = first.preview.ifEmpty { second.preview },
                            supplement = first.supplement && second.supplement,
                            // Text the user left out must not come back through a merge.
                            selected = first.selected && second.selected,
                        )
                        val nextSections = sections.take(edit.section - 1) + merged + sections.drop(edit.section + 1)
                        writeSections(materialId, nextSections)
                        val oldAllowed = allowedRangesOnFile(row.textFile, sections, excluded, row.charLength)
                        val newAllowed = allowedRangesOnFile(row.textFile, nextSections, excluded, row.charLength)
                        val nextSampling = reconcileSamplingOnAllowedChange(
                            textFile = row.textFile,
                            sampling = sampling,
                            oldAllowed = oldAllowed,
                            newAllowed = newAllowed,
                            charLength = row.charLength,
                        )
                        row.copy(samplingJson = JsonInstant.encodeToString(nextSampling))
                    }
                    is DistillMaterialEdit.Active -> row.copy(active = edit.active)
                    is DistillMaterialEdit.Move -> {
                        val siblings = dao.listMaterials(row.styleId)
                        val withoutSelf = siblings.filter { it.id != row.id }
                        val target = edit.orderIndex.coerceIn(0, withoutSelf.size)
                        val reordered = ArrayList<DistillMaterialEntity>(siblings.size).apply {
                            addAll(withoutSelf.take(target))
                            add(row)
                            addAll(withoutSelf.drop(target))
                        }
                        reordered.forEachIndexed { index, item ->
                            if (item.id != row.id && item.orderIndex != index) {
                                dao.updateMaterialOrder(item.id, index, now)
                            }
                        }
                        row.copy(orderIndex = target)
                    }
                    is DistillMaterialEdit.Blocks -> {
                        val normalized = edit.blockIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                        row.copy(blockIdsJson = JsonInstant.encodeToString(normalized))
                    }
                    is DistillMaterialEdit.Sampling -> {
                        val allowed = allowedRangesOnFile(row.textFile, sections, excluded, row.charLength)
                        val nextSampling = applySamplingEdit(
                            textFile = row.textFile,
                            requested = edit.sampling,
                            allowed = allowed,
                            charLength = row.charLength,
                        )
                        row.copy(samplingJson = JsonInstant.encodeToString(nextSampling))
                    }
                    is DistillMaterialEdit.Exclude -> {
                        val nextExcluded = snapExcludedOnFile(row.textFile, edit.ranges, row.charLength)
                        val newAllowed = allowedRangesOnFile(row.textFile, sections, nextExcluded, row.charLength)
                        val nextSampling = if (sampling.mode != DistillSampling.MODE_FULL && sampling.ranges.isNotEmpty()) {
                            sampling.copy(ranges = snapAndIntersectOnFile(row.textFile, sampling.ranges, newAllowed, row.charLength))
                        } else {
                            sampling
                        }
                        row.copy(
                            excludedJson = JsonInstant.encodeToString(nextExcluded),
                            samplingJson = JsonInstant.encodeToString(nextSampling),
                        )
                    }
                    DistillMaterialEdit.ConfirmRanges -> {
                        val nextExcluded = snapExcludedOnFile(row.textFile, excluded, row.charLength)
                        val newAllowed = allowedRangesOnFile(row.textFile, sections, nextExcluded, row.charLength)
                        val nextSampling = if (sampling.mode != DistillSampling.MODE_FULL && sampling.ranges.isNotEmpty()) {
                            sampling.copy(ranges = snapAndIntersectOnFile(row.textFile, sampling.ranges, newAllowed, row.charLength))
                        } else {
                            sampling
                        }
                        row.copy(
                            excludedJson = JsonInstant.encodeToString(nextExcluded),
                            samplingJson = JsonInstant.encodeToString(nextSampling),
                            rangesNeedReview = false,
                        )
                    }
                }
            }
        }

    /** Decodes the original file again. Contents and selection start over, because every position may move. */
    suspend fun changeCharset(materialId: String, baseRevision: Long, charset: String): DistillMaterialResult =
        withContext(Dispatchers.IO) {
            require(charset in BookReader.CHARSETS) { "Unsupported charset" }
            val row = dao.getMaterial(materialId) ?: return@withContext DistillMaterialResult.NotFound
            if (row.charset == null) return@withContext DistillMaterialResult.NotFound
            val original = store.resolve(row.originalFile) ?: return@withContext DistillMaterialResult.NotFound
            val book = BookReader.read(original, row.fileName, charset)
            val sections = toSections(book)
            store.exclusive {
                val textFile = store.publishText(book.text)
                var committed = false
                try {
                    changing(materialId, baseRevision) { current, _, cleanupBlobs ->
                        writeSections(materialId, sections)
                        val oldSampling = decodeSampling(current.samplingJson)
                        val oldExcluded = decodeExcluded(current.excludedJson)
                        val (nextExcluded, nextSampling, nextNeedsReview) = reconcileRangesWithoutEditMap(
                            oldExcluded = oldExcluded,
                            oldSampling = oldSampling,
                            newText = book.text,
                            newSections = sections,
                            priorNeedsReview = current.rangesNeedReview,
                        )
                        val oldBackupBlobId = current.preRefineBlobId
                        if (!oldBackupBlobId.isNullOrBlank()) {
                            cleanupBlobs.add(oldBackupBlobId)
                        }
                        committed = true
                        current.copy(
                            charset = book.charset,
                            textFile = textFile,
                            charLength = book.text.length,
                            issuesJson = encodeIssues(book),
                            samplingJson = JsonInstant.encodeToString(nextSampling),
                            excludedJson = JsonInstant.encodeToString(nextExcluded),
                            preRefineTextFile = null,
                            preRefineBlobId = null,
                            rangesNeedReview = nextNeedsReview,
                        )
                    }
                } finally {
                    if (!committed) store.deleteUncommitted(textFile)
                }
            }
        }

    /**
     * Publishes a replacement immutable text file, rebuilds section previews/tokens, updates revision,
     * and reconciles exclusions and sampling ranges atomically.
     *
     * Used by OCR proofreading and AI refine. Callers must supply cleaned contiguous [sections]
     * matching [text]. Passing [replacements] shifts untouched exclusions/samples accurately and drops
     * overlapping spans; omitting [replacements] clears stale manual ranges/exclusions and sets
     * `rangesNeedReview` so old offsets are never applied blindly to new text.
     *
     * When [savePreRefineBackup] is true, the pre-refine text file, sections, sampling, exclusions,
     * and issues are preserved separately from `originalFile` so [restorePreRefine] can restore them.
     * Passing the same [refineSessionId] across incremental item accepts keeps the session's original
     * pre-refine baseline intact.
     */
    suspend fun replaceText(
        materialId: String,
        baseRevision: Long,
        text: String,
        sections: List<DistillMaterialSection>,
        replacements: List<DistillTextReplacement> = emptyList(),
        savePreRefineBackup: Boolean = false,
        refineSessionId: String? = null,
        issues: List<DistillMaterialIssue>? = null,
    ): DistillMaterialResult = requireNotNull(
        replaceTextInternal(
            materialId = materialId,
            baseRevision = baseRevision,
            text = text,
            sections = sections,
            replacements = replacements,
            savePreRefineBackup = savePreRefineBackup,
            refineSessionId = refineSessionId,
            issues = issues,
            onUpdatedInTx = null,
        ),
    )

    /**
     * Atomically applies [replaceText] and invokes [onUpdatedInTx] inside the same Room transaction
     * under `store.exclusive`. Returning `false` from [onUpdatedInTx] rolls back the entire
     * transaction, deletes the unpublished text file, and returns `null`.
     */
    internal suspend fun replaceTextWithTransaction(
        materialId: String,
        baseRevision: Long,
        text: String,
        sections: List<DistillMaterialSection>,
        replacements: List<DistillTextReplacement> = emptyList(),
        savePreRefineBackup: Boolean = false,
        refineSessionId: String? = null,
        issues: List<DistillMaterialIssue>? = null,
        onUpdatedInTx: suspend (material: DistillMaterial, textFile: String) -> Boolean,
    ): DistillMaterialResult? = replaceTextInternal(
        materialId = materialId,
        baseRevision = baseRevision,
        text = text,
        sections = sections,
        replacements = replacements,
        savePreRefineBackup = savePreRefineBackup,
        refineSessionId = refineSessionId,
        issues = issues,
        onUpdatedInTx = onUpdatedInTx,
    )

    private suspend fun replaceTextInternal(
        materialId: String,
        baseRevision: Long,
        text: String,
        sections: List<DistillMaterialSection>,
        replacements: List<DistillTextReplacement>,
        savePreRefineBackup: Boolean,
        refineSessionId: String?,
        issues: List<DistillMaterialIssue>?,
        onUpdatedInTx: (suspend (material: DistillMaterial, textFile: String) -> Boolean)?,
    ): DistillMaterialResult? = withContext(Dispatchers.IO) {
        val rebuiltSections = validateAndDescribeSections(text, sections)
        val sortedReplacements = validateReplacements(replacements)
        store.exclusive {
            val newTextFile = store.publishText(text)
            var committed = false
            try {
                database.withTransaction {
                    val row = dao.getMaterial(materialId) ?: return@withTransaction DistillMaterialResult.NotFound
                    if (row.revision != baseRevision) {
                        return@withTransaction DistillMaterialResult.Conflict(load(row))
                    }
                    val now = clock()
                    val nextRevision = row.revision + 1
                    val oldSections = dao.listMaterialSections(materialId).map { it.section }
                    val oldPages = dao.listMaterialPages(materialId)
                    val oldSampling = decodeSampling(row.samplingJson)
                    val oldExcluded = decodeExcluded(row.excludedJson)
                    val oldIssues = decodeIssues(row.issuesJson)

                    val (nextExcluded, nextSampling, nextNeedsReview) = reconcileRangesOnRewrite(
                        oldExcluded = oldExcluded,
                        oldSampling = oldSampling,
                        newText = text,
                        newSections = rebuiltSections,
                        replacements = sortedReplacements,
                        priorNeedsReview = row.rangesNeedReview,
                    )

                    val nextIssues = issues ?: recomputeTextIssues(text, rebuiltSections, oldIssues)
                    val remappedPages = remapMaterialPagesOnRewrite(
                        oldTextFile = row.textFile,
                        oldCharLength = row.charLength,
                        oldPages = oldPages,
                        newText = text,
                        replacements = sortedReplacements,
                    )

                    var nextPreRefineTextFile = row.preRefineTextFile
                    var nextPreRefineBlobId = row.preRefineBlobId
                    var obsoleteBlobId: String? = null
                    if (savePreRefineBackup) {
                        val existingSnapshot = row.preRefineBlobId?.let {
                            decodeRecoverySnapshot(DistillChunkCodec.readBlob(dao, it))
                        }
                        val reuseBaseline = existingSnapshot != null &&
                            !refineSessionId.isNullOrBlank() &&
                            existingSnapshot.refineSessionId == refineSessionId &&
                            row.textFile == existingSnapshot.refinedTextFile &&
                            row.revision == existingSnapshot.refinedRevision &&
                            !row.preRefineTextFile.isNullOrBlank()
                        val snapshot = if (reuseBaseline) {
                            val nextRefinedPages = if (existingSnapshot.hasPageSnapshot) {
                                mergePostRefinePageStates(
                                    oldPages = oldPages,
                                    remappedPages = remappedPages,
                                    previousRefined = existingSnapshot.refinedPages,
                                )
                            } else {
                                emptyList()
                            }
                            existingSnapshot.copy(
                                sections = existingSnapshot.sections.stripPreviewsForSnapshot(),
                                refinedTextFile = newTextFile,
                                refinedRevision = nextRevision,
                                savedAt = now,
                                refinedPages = nextRefinedPages,
                                hasPageSnapshot = existingSnapshot.hasPageSnapshot || oldPages.isEmpty(),
                            )
                        } else {
                            DistillMaterialRecoverySnapshot(
                                textFile = row.textFile,
                                charLength = row.charLength,
                                sections = oldSections.stripPreviewsForSnapshot(),
                                sampling = oldSampling,
                                excluded = oldExcluded,
                                issues = oldIssues,
                                refinedTextFile = newTextFile,
                                refinedRevision = nextRevision,
                                refineSessionId = refineSessionId,
                                savedAt = now,
                                pages = capturePageRecoverySnapshots(row.textFile, row.charLength, oldPages),
                                refinedPages = remappedPages.map(::toPostRefinePageState),
                                hasPageSnapshot = true,
                            )
                        }
                        obsoleteBlobId = row.preRefineBlobId
                        nextPreRefineTextFile = snapshot.textFile
                        nextPreRefineBlobId = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(snapshot))
                    }

                    writeSections(materialId, rebuiltSections)
                    if (remappedPages != oldPages) {
                        dao.upsertMaterialPages(remappedPages)
                    }
                    val nextRow = row.copy(
                        revision = nextRevision,
                        textFile = newTextFile,
                        charLength = text.length,
                        issuesJson = JsonInstant.encodeToString(nextIssues),
                        samplingJson = JsonInstant.encodeToString(nextSampling),
                        excludedJson = JsonInstant.encodeToString(nextExcluded),
                        preRefineTextFile = nextPreRefineTextFile,
                        preRefineBlobId = nextPreRefineBlobId,
                        rangesNeedReview = nextNeedsReview,
                        updatedAt = now,
                    )
                    dao.updateMaterial(nextRow)
                    if (!obsoleteBlobId.isNullOrBlank() && obsoleteBlobId != nextPreRefineBlobId) {
                        DistillChunkCodec.deleteBlobIfUnreferenced(dao, obsoleteBlobId)
                    }
                    val updatedMaterial = load(nextRow)
                    if (onUpdatedInTx != null && !onUpdatedInTx(updatedMaterial, newTextFile)) {
                        throw TransactionAbortedException()
                    }
                    committed = true
                    DistillMaterialResult.Updated(updatedMaterial)
                }
            } catch (_: TransactionAbortedException) {
                null
            } finally {
                if (!committed) store.deleteUncommitted(newTextFile)
            }
        }
    }

    /**
     * Restores the material's text, sections, sampling, exclusions, issues, and PDF page anchors/states
     * to the snapshot captured prior to AI refine. Never reads `originalFile`.
     *
     * If any post-refine edit (text replacement, section rename/split/merge, exclusions, sampling,
     * or PDF page OCR/proofreading) occurred, returns [DistillMaterialRestoreResult.Conflict] with
     * `hasSubsequentEdits = true` unless [force] is true. When [force] is true, subsequent manual
     * PDF proofreading (`status == "corrected"`) is merged back into the restored text in the same
     * transaction along with synchronized page anchors, sections, exclusions, sampling, and issues;
     * if any preserved page cannot be reliably located in the pre-refine snapshot, both the current
     * material and the recovery backup are kept intact and [DistillMaterialRestoreResult.Conflict]
     * (`hasSubsequentEdits = true`) is returned.
     *
     * When [expectedRefineSessionId] is provided, refuses to restore any snapshot belonging to a
     * different refine session (even when [force] is true), returning [DistillMaterialRestoreResult.NoBackup].
     */
    suspend fun restorePreRefine(
        materialId: String,
        baseRevision: Long,
        force: Boolean = false,
        expectedRefineSessionId: String? = null,
    ): DistillMaterialRestoreResult = requireNotNull(
        restorePreRefineInternal(
            materialId = materialId,
            baseRevision = baseRevision,
            force = force,
            expectedRefineSessionId = expectedRefineSessionId,
            onRestoredInTx = null,
        ),
    )

    /**
     * Atomically applies [restorePreRefine] and invokes [onRestoredInTx] inside the same Room
     * transaction under `store.exclusive`. Returning `false` from [onRestoredInTx] rolls back the
     * entire restore transaction and returns `null`.
     */
    internal suspend fun restorePreRefineWithTransaction(
        materialId: String,
        baseRevision: Long,
        force: Boolean = false,
        expectedRefineSessionId: String? = null,
        onRestoredInTx: suspend (material: DistillMaterial, textFile: String) -> Boolean,
    ): DistillMaterialRestoreResult? = restorePreRefineInternal(
        materialId = materialId,
        baseRevision = baseRevision,
        force = force,
        expectedRefineSessionId = expectedRefineSessionId,
        onRestoredInTx = onRestoredInTx,
    )

    /** True when [materialId] currently holds a usable pre-refine snapshot owned by [refineSessionId]. */
    internal suspend fun hasPreRefineBackupForSession(
        materialId: String,
        refineSessionId: String,
    ): Boolean = withContext(Dispatchers.IO) {
        if (refineSessionId.isBlank()) return@withContext false
        val row = dao.getMaterial(materialId) ?: return@withContext false
        val backupFile = row.preRefineTextFile?.takeIf { it.isNotBlank() } ?: return@withContext false
        val backupBlobId = row.preRefineBlobId?.takeIf { it.isNotBlank() } ?: return@withContext false
        if (store.resolve(backupFile) == null) return@withContext false
        val snapshot = decodeRecoverySnapshot(DistillChunkCodec.readBlob(dao, backupBlobId))
            ?: return@withContext false
        snapshot.refineSessionId == refineSessionId
    }

    private data class RestorePageEditSpan(
        val pageNumber: Int,
        val oldStart: Int,
        val oldEnd: Int,
        val newStart: Int,
        val newEnd: Int,
    )

    private data class RestoreMergedContent(
        val text: String,
        val sections: List<DistillMaterialSection>,
        val pages: List<DistillMaterialPageEntity>,
        val excluded: List<DistillTextRange>,
        val sampling: DistillSampling,
        val issues: List<DistillMaterialIssue>,
        val rangesNeedReview: Boolean,
    )

    private sealed interface RestorePagePlan {
        data class DirectSnapshot(
            val preservedByPage: Map<Int, DistillMaterialPageEntity>,
        ) : RestorePagePlan

        data class MergeWithCorrected(
            val snapshotPagesSorted: List<DistillMaterialPageRecoverySnapshot>,
            val anchoredSnaps: List<DistillMaterialPageRecoverySnapshot>,
            val preservedByPage: Map<Int, DistillMaterialPageEntity>,
            val differingPageNumbers: Set<Int>,
        ) : RestorePagePlan

        data object UnlocatableConflict : RestorePagePlan

        data object BackupUnavailable : RestorePagePlan
    }

    private suspend fun restorePreRefineInternal(
        materialId: String,
        baseRevision: Long,
        force: Boolean,
        expectedRefineSessionId: String?,
        onRestoredInTx: (suspend (material: DistillMaterial, textFile: String) -> Boolean)?,
    ): DistillMaterialRestoreResult? = withContext(Dispatchers.IO) {
        store.exclusive {
            var publishedTextFile: String? = null
            var committed = false
            try {
                val result = database.withTransaction {
                    val row = dao.getMaterial(materialId) ?: return@withTransaction DistillMaterialRestoreResult.NotFound
                    val backupFile = row.preRefineTextFile?.takeIf { it.isNotBlank() }
                    val backupBlobId = row.preRefineBlobId?.takeIf { it.isNotBlank() }
                    val snapshot = backupBlobId?.let { decodeRecoverySnapshot(DistillChunkCodec.readBlob(dao, it)) }

                    // An invalidated/superseded refine session must never take another session's snapshot, even with force.
                    if (!expectedRefineSessionId.isNullOrBlank()) {
                        if (backupFile == null || backupBlobId == null || snapshot == null ||
                            snapshot.refineSessionId != expectedRefineSessionId
                        ) {
                            return@withTransaction DistillMaterialRestoreResult.NoBackup
                        }
                    }

                    if (row.revision != baseRevision) {
                        return@withTransaction DistillMaterialRestoreResult.Conflict(load(row), hasSubsequentEdits = false)
                    }
                    if (backupFile == null || backupBlobId == null || snapshot == null) {
                        return@withTransaction DistillMaterialRestoreResult.NoBackup
                    }
                    val backupResolved = store.resolve(backupFile)
                        ?: return@withTransaction DistillMaterialRestoreResult.BackupFileMissing

                    val currentPages = dao.listMaterialPages(materialId)
                    val textChangedSinceRefine = row.textFile != snapshot.refinedTextFile
                    val revisionChangedSinceRefine = row.revision != snapshot.refinedRevision
                    val pagesChangedSinceRefine = if (snapshot.hasPageSnapshot) {
                        havePagesChangedSinceRefine(currentPages, snapshot.refinedPages)
                    } else {
                        dao.hasMaterialPagesUpdatedAfter(materialId, snapshot.savedAt)
                    }
                    val hasSubsequentEdits = textChangedSinceRefine || revisionChangedSinceRefine || pagesChangedSinceRefine
                    if (hasSubsequentEdits && !force) {
                        return@withTransaction DistillMaterialRestoreResult.Conflict(load(row), hasSubsequentEdits = true)
                    }

                    val now = clock()
                    val restoredRow: DistillMaterialEntity
                    val finalTextFile: String
                    if (snapshot.hasPageSnapshot) {
                        when (
                            val pagePlan = planSnapshotPageRestore(
                                backupFile = backupFile,
                                backupFileBytes = backupResolved.length(),
                                snapshot = snapshot,
                                currentPages = currentPages,
                            )
                        ) {
                            RestorePagePlan.UnlocatableConflict -> {
                                return@withTransaction DistillMaterialRestoreResult.Conflict(load(row), hasSubsequentEdits = true)
                            }
                            RestorePagePlan.BackupUnavailable -> {
                                return@withTransaction DistillMaterialRestoreResult.BackupFileMissing
                            }
                            is RestorePagePlan.DirectSnapshot -> {
                                writeSections(
                                    materialId,
                                    hydrateSnapshotSections(backupFile, snapshot.charLength, snapshot.sections),
                                )
                                restoreMaterialPagesFromSnapshot(
                                    materialId = materialId,
                                    backupFile = backupFile,
                                    snapshot = snapshot,
                                    currentPages = currentPages,
                                    preservedByPage = pagePlan.preservedByPage,
                                )
                                finalTextFile = backupFile
                                restoredRow = row.copy(
                                    revision = row.revision + 1,
                                    textFile = backupFile,
                                    charLength = snapshot.charLength,
                                    issuesJson = JsonInstant.encodeToString(snapshot.issues),
                                    samplingJson = JsonInstant.encodeToString(snapshot.sampling),
                                    excludedJson = JsonInstant.encodeToString(snapshot.excluded),
                                    preRefineTextFile = null,
                                    preRefineBlobId = null,
                                    rangesNeedReview = false,
                                    updatedAt = now,
                                )
                            }
                            is RestorePagePlan.MergeWithCorrected -> {
                                val merged = buildMergedRestoreContent(
                                    materialId = materialId,
                                    backupFile = backupFile,
                                    snapshot = snapshot,
                                    currentPages = currentPages,
                                    plan = pagePlan,
                                ) ?: return@withTransaction DistillMaterialRestoreResult.BackupFileMissing
                                val mergedTextFile = store.publishText(merged.text)
                                publishedTextFile = mergedTextFile
                                finalTextFile = mergedTextFile
                                writeSections(materialId, merged.sections)
                                persistRestoredPages(materialId, currentPages, merged.pages)
                                restoredRow = row.copy(
                                    revision = row.revision + 1,
                                    textFile = mergedTextFile,
                                    charLength = merged.text.length,
                                    issuesJson = JsonInstant.encodeToString(merged.issues),
                                    samplingJson = JsonInstant.encodeToString(merged.sampling),
                                    excludedJson = JsonInstant.encodeToString(merged.excluded),
                                    preRefineTextFile = null,
                                    preRefineBlobId = null,
                                    rangesNeedReview = merged.rangesNeedReview,
                                    updatedAt = now,
                                )
                            }
                        }
                    } else {
                        if (hasSubsequentEdits && hasUnlocatableLegacyCorrectedPages(
                                backupFile = backupFile,
                                backupFileBytes = backupResolved.length(),
                                snapshot = snapshot,
                                currentPages = currentPages,
                                textChangedSinceRefine = textChangedSinceRefine,
                            )
                        ) {
                            return@withTransaction DistillMaterialRestoreResult.Conflict(load(row), hasSubsequentEdits = true)
                        }
                        writeSections(
                            materialId,
                            hydrateSnapshotSections(backupFile, snapshot.charLength, snapshot.sections),
                        )
                        if (currentPages.isNotEmpty()) {
                            reconcileLegacyPagesOnRestore(
                                backupFile = backupFile,
                                backupCharLength = snapshot.charLength,
                                currentPages = currentPages,
                            )
                        }
                        finalTextFile = backupFile
                        restoredRow = row.copy(
                            revision = row.revision + 1,
                            textFile = backupFile,
                            charLength = snapshot.charLength,
                            issuesJson = JsonInstant.encodeToString(snapshot.issues),
                            samplingJson = JsonInstant.encodeToString(snapshot.sampling),
                            excludedJson = JsonInstant.encodeToString(snapshot.excluded),
                            preRefineTextFile = null,
                            preRefineBlobId = null,
                            rangesNeedReview = false,
                            updatedAt = now,
                        )
                    }

                    dao.updateMaterial(restoredRow)
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, backupBlobId)
                    val restoredMaterial = load(restoredRow)
                    if (onRestoredInTx != null && !onRestoredInTx(restoredMaterial, finalTextFile)) {
                        throw TransactionAbortedException()
                    }
                    DistillMaterialRestoreResult.Restored(restoredMaterial)
                }
                if (result is DistillMaterialRestoreResult.Restored) {
                    committed = true
                }
                result
            } catch (_: TransactionAbortedException) {
                null
            } finally {
                if (!committed) store.deleteUncommitted(publishedTextFile)
            }
        }
    }

    private fun toPostRefinePageState(page: DistillMaterialPageEntity): DistillMaterialPagePostRefineState =
        DistillMaterialPagePostRefineState(
            pageNumber = page.pageNumber,
            status = page.status,
            startOffset = page.startOffset,
            endOffset = page.endOffset,
            revision = page.revision,
            updatedAt = page.updatedAt,
        )

    private fun havePagesChangedSinceRefine(
        currentPages: List<DistillMaterialPageEntity>,
        refinedPages: List<DistillMaterialPagePostRefineState>,
    ): Boolean {
        if (currentPages.size != refinedPages.size) return true
        val expectedByPage = refinedPages.associateBy { it.pageNumber }
        return currentPages.any { cur ->
            val exp = expectedByPage[cur.pageNumber] ?: return@any true
            cur.status != exp.status ||
                cur.startOffset != exp.startOffset ||
                cur.endOffset != exp.endOffset ||
                cur.revision != exp.revision ||
                cur.updatedAt != exp.updatedAt
        }
    }

    private fun mergePostRefinePageStates(
        oldPages: List<DistillMaterialPageEntity>,
        remappedPages: List<DistillMaterialPageEntity>,
        previousRefined: List<DistillMaterialPagePostRefineState>,
    ): List<DistillMaterialPagePostRefineState> {
        val oldByPage = oldPages.associateBy { it.pageNumber }
        val prevRefByPage = previousRefined.associateBy { it.pageNumber }
        return remappedPages.map { remapped ->
            val old = oldByPage[remapped.pageNumber]
            val prev = prevRefByPage[remapped.pageNumber]
            val modifiedExternally = old != null && prev != null && (
                old.status != prev.status ||
                    old.revision != prev.revision ||
                    old.updatedAt != prev.updatedAt
                )
            if (modifiedExternally) prev else toPostRefinePageState(remapped)
        }
    }

    /** Captures pre-refine page metadata without duplicating anchored page text already stored in [textFile]. */
    private fun capturePageRecoverySnapshots(
        textFile: String,
        charLength: Int,
        pages: List<DistillMaterialPageEntity>,
    ): List<DistillMaterialPageRecoverySnapshot> {
        if (pages.isEmpty()) return emptyList()
        return pages.map { page ->
            val anchored = page.startOffset in 0..charLength && page.endOffset in page.startOffset..charLength
            val overrideText = when {
                !anchored -> page.text
                page.startOffset == page.endOffset -> page.text.takeIf { it.isNotEmpty() }
                else -> {
                    val slice = store.readText(textFile, listOf(DistillTextRange(page.startOffset, page.endOffset)))?.single()
                    if (slice == page.text) null else page.text
                }
            }
            DistillMaterialPageRecoverySnapshot(
                pageNumber = page.pageNumber,
                status = page.status,
                lowConfidenceLinesJson = page.lowConfidenceLinesJson,
                startOffset = page.startOffset,
                endOffset = page.endOffset,
                errorMessage = page.errorMessage,
                revision = page.revision,
                updatedAt = page.updatedAt,
                overrideText = overrideText,
            )
        }
    }

    private fun planSnapshotPageRestore(
        backupFile: String,
        backupFileBytes: Long,
        snapshot: DistillMaterialRecoverySnapshot,
        currentPages: List<DistillMaterialPageEntity>,
    ): RestorePagePlan {
        val snapshotPagesSorted = snapshot.pages.sortedBy { it.pageNumber }
        val snapshotPageNumbers = snapshotPagesSorted.mapTo(HashSet()) { it.pageNumber }
        val currentByPage = currentPages.associateBy { it.pageNumber }
        val refinedByPage = snapshot.refinedPages.associateBy { it.pageNumber }

        // A subsequently proofread CORRECTED page absent from the pre-refine snapshot has no reliable anchor in backupFile.
        if (currentPages.any { it.pageNumber !in snapshotPageNumbers && it.status == DistillMaterialPageStatus.CORRECTED }) {
            return RestorePagePlan.UnlocatableConflict
        }

        val preservedPairs = ArrayList<Pair<DistillMaterialPageRecoverySnapshot, DistillMaterialPageEntity>>()
        for (preSnap in snapshotPagesSorted) {
            val cur = currentByPage[preSnap.pageNumber] ?: continue
            val postRef = refinedByPage[preSnap.pageNumber]
            val subsequentlyProofread = cur.status == DistillMaterialPageStatus.CORRECTED &&
                (postRef == null ||
                    cur.revision != postRef.revision ||
                    cur.updatedAt != postRef.updatedAt ||
                    cur.status != postRef.status)
            if (subsequentlyProofread) {
                preservedPairs.add(preSnap to cur)
            }
        }
        if (preservedPairs.isEmpty()) {
            return RestorePagePlan.DirectSnapshot(emptyMap())
        }

        if (backupFileBytes != snapshot.charLength.toLong() * Char.SIZE_BYTES ||
            snapshotPagesSorted.size != snapshotPageNumbers.size
        ) {
            return RestorePagePlan.UnlocatableConflict
        }

        val preservedByPage = preservedPairs.associate { (preSnap, cur) -> preSnap.pageNumber to cur }
        val anchoredSnaps = ArrayList<DistillMaterialPageRecoverySnapshot>(snapshotPagesSorted.size)
        var lastAnchoredEnd = 0
        for (preSnap in snapshotPagesSorted) {
            val isPreserved = preSnap.pageNumber in preservedByPage
            val validBounds = preSnap.startOffset in 0..snapshot.charLength &&
                preSnap.endOffset in preSnap.startOffset..snapshot.charLength
            if (isPreserved) {
                if (!validBounds || preSnap.startOffset < lastAnchoredEnd) {
                    return RestorePagePlan.UnlocatableConflict
                }
                anchoredSnaps.add(preSnap)
                lastAnchoredEnd = preSnap.endOffset
            } else if (validBounds) {
                if (preSnap.startOffset < lastAnchoredEnd) {
                    return RestorePagePlan.UnlocatableConflict
                }
                anchoredSnaps.add(preSnap)
                lastAnchoredEnd = preSnap.endOffset
            } else if (preSnap.startOffset >= 0 || preSnap.endOffset >= 0) {
                return RestorePagePlan.UnlocatableConflict
            }
        }

        val surrogateAligned = store.withSurrogateSnapper(backupFile) { snap ->
            preservedPairs.all { (preSnap, _) ->
                snap(preSnap.startOffset, false) == preSnap.startOffset &&
                    snap(preSnap.endOffset, false) == preSnap.endOffset
            }
        }
        if (!surrogateAligned) {
            return RestorePagePlan.UnlocatableConflict
        }

        // Read only the preserved pages' slices from backupFile to avoid copying the full book when text already matches.
        val backupSlices = store.readText(
            backupFile,
            preservedPairs.map { (preSnap, _) -> DistillTextRange(preSnap.startOffset, preSnap.endOffset) },
        ) ?: return RestorePagePlan.BackupUnavailable

        val differingPageNumbers = HashSet<Int>(preservedPairs.size)
        for (index in preservedPairs.indices) {
            val (preSnap, cur) = preservedPairs[index]
            if (backupSlices[index] != cur.text) {
                differingPageNumbers.add(preSnap.pageNumber)
            }
        }
        if (differingPageNumbers.isEmpty()) {
            return RestorePagePlan.DirectSnapshot(preservedByPage)
        }

        return RestorePagePlan.MergeWithCorrected(
            snapshotPagesSorted = snapshotPagesSorted,
            anchoredSnaps = anchoredSnaps,
            preservedByPage = preservedByPage,
            differingPageNumbers = differingPageNumbers,
        )
    }

    private fun buildMergedRestoreContent(
        materialId: String,
        backupFile: String,
        snapshot: DistillMaterialRecoverySnapshot,
        currentPages: List<DistillMaterialPageEntity>,
        plan: RestorePagePlan.MergeWithCorrected,
    ): RestoreMergedContent? {
        val backupText = if (snapshot.charLength == 0) {
            ""
        } else {
            store.readText(backupFile, listOf(DistillTextRange(0, snapshot.charLength)))?.single()
                ?: return null
        }
        if (backupText.length != snapshot.charLength) return null

        val anchoredSnaps = plan.anchoredSnaps
        val preservedByPage = plan.preservedByPage
        val differingPageNumbers = plan.differingPageNumbers

        val sb = StringBuilder(backupText.length + differingPageNumbers.size * 512)
        val oldAnchorByPage = LinkedHashMap<Int, Pair<Int, Int>>(anchoredSnaps.size)
        for (preSnap in anchoredSnaps) {
            oldAnchorByPage[preSnap.pageNumber] = preSnap.startOffset to preSnap.endOffset
        }
        val newAnchorByPage = LinkedHashMap<Int, Pair<Int, Int>>(anchoredSnaps.size)
        val edits = ArrayList<RestorePageEditSpan>(differingPageNumbers.size)
        var oldCursor = 0

        fun hasSubsequentNonEmptyAtSameAnchor(index: Int, anchor: Int): Boolean {
            for (j in index + 1 until anchoredSnaps.size) {
                val next = anchoredSnaps[j]
                if (next.startOffset > anchor) return false
                if (next.pageNumber in differingPageNumbers) {
                    if (preservedByPage.getValue(next.pageNumber).text.isNotEmpty()) return true
                } else if (next.endOffset > next.startOffset) {
                    return true
                }
            }
            return false
        }

        for (i in anchoredSnaps.indices) {
            val preSnap = anchoredSnaps[i]
            val aStart = preSnap.startOffset
            val aEnd = preSnap.endOffset

            if (aStart > oldCursor) {
                sb.append(backupText, oldCursor, aStart)
                oldCursor = aStart
            }

            if (preSnap.pageNumber !in differingPageNumbers) {
                val newStart = sb.length
                if (aEnd > oldCursor) {
                    sb.append(backupText, oldCursor, aEnd)
                    oldCursor = aEnd
                }
                newAnchorByPage[preSnap.pageNumber] = newStart to sb.length
                continue
            }

            val desired = preservedByPage.getValue(preSnap.pageNumber).text
            var editOldStart = oldCursor
            var editOldEnd = maxOf(oldCursor, aEnd)
            var editNewStart = sb.length

            if (desired.isNotEmpty()) {
                val zeroLengthAnchor = aStart == aEnd
                if (zeroLengthAnchor && sb.isNotEmpty() && sb[sb.length - 1] != '\n') {
                    sb.append("\n\n")
                }
                val pageNewStart = sb.length
                sb.append(desired)
                val pageNewEnd = sb.length
                newAnchorByPage[preSnap.pageNumber] = pageNewStart to pageNewEnd
                oldCursor = editOldEnd

                if (zeroLengthAnchor &&
                    !hasSubsequentNonEmptyAtSameAnchor(i, editOldEnd) &&
                    oldCursor < backupText.length &&
                    backupText[oldCursor] != '\n'
                ) {
                    val singleNewlineBefore = editNewStart > 0 &&
                        sb[editNewStart - 1] == '\n' &&
                        (editNewStart < 2 || sb[editNewStart - 2] != '\n')
                    sb.append(if (singleNewlineBefore) "\n" else "\n\n")
                }
            } else {
                // Emptying a non-empty page: collapse dangling separator without crossing neighbor anchors.
                oldCursor = editOldEnd
                val maxConsumeEnd = if (i + 1 < anchoredSnaps.size) anchoredSnaps[i + 1].startOffset else backupText.length
                if (sb.isEmpty()) {
                    var consumed = 0
                    while (oldCursor < maxConsumeEnd && backupText[oldCursor] == '\n' && consumed < 2) {
                        oldCursor++
                        consumed++
                    }
                    editOldEnd = oldCursor
                } else if (oldCursor < maxConsumeEnd && sb[sb.length - 1] == '\n') {
                    var consumed = 0
                    while (oldCursor < maxConsumeEnd && backupText[oldCursor] == '\n' && consumed < 2) {
                        oldCursor++
                        consumed++
                    }
                    editOldEnd = oldCursor
                } else if (oldCursor == backupText.length) {
                    val minAllowedStart = maxOf(
                        edits.lastOrNull()?.oldEnd ?: 0,
                        if (i > 0) anchoredSnaps[i - 1].endOffset else 0,
                    )
                    var trimmed = 0
                    while (editOldStart > minAllowedStart &&
                        sb.isNotEmpty() &&
                        sb[sb.length - 1] == '\n' &&
                        backupText[editOldStart - 1] == '\n' &&
                        trimmed < 2
                    ) {
                        editOldStart--
                        editNewStart--
                        sb.setLength(sb.length - 1)
                        trimmed++
                    }
                }
                newAnchorByPage[preSnap.pageNumber] = sb.length to sb.length
            }

            edits.add(
                RestorePageEditSpan(
                    pageNumber = preSnap.pageNumber,
                    oldStart = editOldStart,
                    oldEnd = editOldEnd,
                    newStart = editNewStart,
                    newEnd = sb.length,
                ),
            )
        }

        if (oldCursor < backupText.length) {
            sb.append(backupText, oldCursor, backupText.length)
        }

        val mergedText = sb.toString()
        val mergedReplacements = mergeRestoreEditReplacements(edits)
        val mergedSections = remapSectionsForRestoreMerge(
            oldText = backupText,
            newText = mergedText,
            oldSections = snapshot.sections,
            edits = edits,
            anchoredSnaps = anchoredSnaps,
            oldAnchorByPage = oldAnchorByPage,
            newAnchorByPage = newAnchorByPage,
        )
        val (nextExcluded, nextSampling, nextNeedsReview) = reconcileRangesOnRewrite(
            oldExcluded = snapshot.excluded,
            oldSampling = snapshot.sampling,
            newText = mergedText,
            newSections = mergedSections,
            replacements = mergedReplacements,
            priorNeedsReview = false,
        )
        val nextIssues = recomputeTextIssues(mergedText, mergedSections, snapshot.issues)

        val currentByPage = currentPages.associateBy { it.pageNumber }
        val restoredPages = ArrayList<DistillMaterialPageEntity>(plan.snapshotPagesSorted.size)
        for (preSnap in plan.snapshotPagesSorted) {
            val preserved = preservedByPage[preSnap.pageNumber]
            if (preserved != null) {
                val anchor = newAnchorByPage.getValue(preSnap.pageNumber)
                restoredPages.add(
                    preserved.copy(
                        startOffset = anchor.first,
                        endOffset = anchor.second,
                        revision = maxOf(preserved.revision, preSnap.revision) + 1L,
                    ),
                )
            } else {
                val anchor = newAnchorByPage[preSnap.pageNumber]
                val nextStart = anchor?.first ?: preSnap.startOffset
                val nextEnd = anchor?.second ?: preSnap.endOffset
                val restoredText = preSnap.overrideText ?: if (
                    preSnap.startOffset >= 0 &&
                    preSnap.endOffset > preSnap.startOffset &&
                    preSnap.endOffset <= backupText.length
                ) {
                    backupText.substring(preSnap.startOffset, preSnap.endOffset)
                } else {
                    ""
                }
                val cur = currentByPage[preSnap.pageNumber]
                val nextRevision = if (cur != null) {
                    if (cur.status == preSnap.status &&
                        cur.text == restoredText &&
                        cur.lowConfidenceLinesJson == preSnap.lowConfidenceLinesJson &&
                        cur.startOffset == nextStart &&
                        cur.endOffset == nextEnd &&
                        cur.errorMessage == preSnap.errorMessage
                    ) {
                        cur.revision
                    } else {
                        maxOf(cur.revision, preSnap.revision) + 1L
                    }
                } else {
                    preSnap.revision
                }
                restoredPages.add(
                    DistillMaterialPageEntity(
                        materialId = materialId,
                        pageNumber = preSnap.pageNumber,
                        status = preSnap.status,
                        text = restoredText,
                        lowConfidenceLinesJson = preSnap.lowConfidenceLinesJson,
                        startOffset = nextStart,
                        endOffset = nextEnd,
                        errorMessage = preSnap.errorMessage,
                        revision = nextRevision,
                        updatedAt = preSnap.updatedAt,
                    ),
                )
            }
        }

        return RestoreMergedContent(
            text = mergedText,
            sections = mergedSections,
            pages = restoredPages,
            excluded = nextExcluded,
            sampling = nextSampling,
            issues = nextIssues,
            rangesNeedReview = nextNeedsReview,
        )
    }

    private fun mergeRestoreEditReplacements(edits: List<RestorePageEditSpan>): List<DistillTextReplacement> {
        if (edits.isEmpty()) return emptyList()
        val merged = ArrayList<DistillTextReplacement>(edits.size)
        for (edit in edits) {
            val newLen = edit.newEnd - edit.newStart
            val last = merged.lastOrNull()
            if (last != null && last.end == edit.oldStart) {
                merged[merged.lastIndex] = DistillTextReplacement(
                    start = last.start,
                    end = edit.oldEnd,
                    newLength = last.newLength + newLen,
                )
            } else {
                merged.add(DistillTextReplacement(edit.oldStart, edit.oldEnd, newLen))
            }
        }
        return merged
    }

    private fun remapSectionsForRestoreMerge(
        oldText: String,
        newText: String,
        oldSections: List<DistillMaterialSection>,
        edits: List<RestorePageEditSpan>,
        anchoredSnaps: List<DistillMaterialPageRecoverySnapshot>,
        oldAnchorByPage: Map<Int, Pair<Int, Int>>,
        newAnchorByPage: Map<Int, Pair<Int, Int>>,
    ): List<DistillMaterialSection> {
        if (newText.isEmpty()) {
            return oldSections.map { it.copy(start = 0, end = 0, preview = "", tokens = 0) }
        }
        if (oldSections.isEmpty()) {
            val tokens = TokenEstimate(newText)
            return listOf(
                describe(
                    text = newText,
                    section = DistillMaterialSection(
                        title = "",
                        preview = "",
                        level = 1,
                        start = 0,
                        end = newText.length,
                        tokens = 0,
                        supplement = false,
                        selected = true,
                    ),
                    tokens = tokens.count(0, newText.length),
                ),
            )
        }

        fun mapBoundary(pos: Int, startPage: Int?): Int {
            var delta = 0
            for (edit in edits) {
                if (edit.oldEnd < pos) {
                    delta += (edit.newEnd - edit.newStart) - (edit.oldEnd - edit.oldStart)
                } else if (edit.oldStart > pos) {
                    break
                } else if (edit.oldStart == edit.oldEnd && edit.oldStart == pos) {
                    if (startPage != null && edit.pageNumber >= startPage) {
                        return newAnchorByPage[edit.pageNumber]?.first ?: (pos + delta).coerceIn(0, newText.length)
                    }
                    delta += (edit.newEnd - edit.newStart)
                } else if (pos == edit.oldStart) {
                    return edit.newStart
                } else if (pos == edit.oldEnd) {
                    delta += (edit.newEnd - edit.newStart) - (edit.oldEnd - edit.oldStart)
                } else {
                    return mapLocalOffsetInsideReplacement(
                        pos = pos,
                        oldStart = edit.oldStart,
                        oldSlice = oldText.substring(edit.oldStart, edit.oldEnd),
                        newStart = edit.newStart,
                        newSlice = newText.substring(edit.newStart, edit.newEnd),
                    )
                }
            }
            return (pos + delta).coerceIn(0, newText.length)
        }

        fun mapSectionStart(sec: DistillMaterialSection): Int {
            val pos = sec.start.coerceIn(0, oldText.length)
            val sp = sec.startPage?.takeIf { it > 0 }
            if (sp != null) {
                val oldAnchor = oldAnchorByPage[sp]
                val newAnchor = newAnchorByPage[sp]
                if (oldAnchor != null && newAnchor != null) {
                    if (pos == oldAnchor.first || sec.start == sec.end) {
                        return newAnchor.first
                    }
                } else {
                    val firstGe = anchoredSnaps.firstOrNull { p ->
                        p.pageNumber >= sp && (p.startOffset == pos || (sec.start == sec.end && oldText.isEmpty()))
                    }
                    if (firstGe != null) {
                        newAnchorByPage[firstGe.pageNumber]?.let { return it.first }
                    }
                }
            }
            return mapBoundary(pos, sp)
        }

        val newStarts = IntArray(oldSections.size)
        newStarts[0] = 0
        for (index in 1 until oldSections.size) {
            val rawStart = mapSectionStart(oldSections[index])
            newStarts[index] = DistillEditing.snapSurrogateOffset(
                newText,
                rawStart.coerceIn(newStarts[index - 1], newText.length),
            )
        }

        val contiguous = ArrayList<DistillMaterialSection>(oldSections.size)
        for (index in oldSections.indices) {
            val start = newStarts[index]
            val end = if (index == oldSections.lastIndex) newText.length else newStarts[index + 1]
            contiguous.add(oldSections[index].copy(start = start, end = end))
        }
        val tokens = TokenEstimate(newText)
        return contiguous.mapIndexed { index, sec ->
            val oldSec = oldSections[index]
            val touched = (sec.end - sec.start) != (oldSec.end - oldSec.start) ||
                edits.any { edit ->
                    (sec.end > edit.newStart && sec.start < edit.newEnd) ||
                        (oldSec.end > edit.oldStart && oldSec.start < edit.oldEnd)
                }
            if (touched) {
                if (sec.start == sec.end) {
                    sec.copy(preview = "", tokens = 0)
                } else {
                    describe(
                        text = newText.substring(sec.start, sec.end),
                        section = sec,
                        tokens = tokens.count(sec.start, sec.end),
                    )
                }
            } else if (sec.preview.isEmpty() && sec.end > sec.start) {
                describe(
                    text = newText.substring(sec.start, sec.end),
                    section = sec,
                    tokens = sec.tokens,
                )
            } else {
                sec
            }
        }
    }

    private fun hydrateSnapshotSections(
        backupFile: String,
        charLength: Int,
        sections: List<DistillMaterialSection>,
    ): List<DistillMaterialSection> {
        if (charLength <= 0 || sections.isEmpty()) return sections
        val indices = ArrayList<Int>()
        val ranges = ArrayList<DistillTextRange>()
        for (index in sections.indices) {
            val sec = sections[index]
            if (sec.preview.isEmpty() && sec.start in 0 until sec.end && sec.end <= charLength) {
                val readEnd = minOf(
                    sec.end.toLong(),
                    sec.start.toLong() + sec.title.length + PREVIEW_CHARS + 512L,
                ).toInt()
                indices.add(index)
                ranges.add(DistillTextRange(sec.start, readEnd))
            }
        }
        if (ranges.isEmpty()) return sections
        val slices = store.readText(backupFile, ranges) ?: return sections
        if (slices.size != indices.size) return sections
        val hydrated = sections.toMutableList()
        for (i in indices.indices) {
            val idx = indices[i]
            val sec = hydrated[idx]
            val rawSlice = slices[i]
            val safeSlice = if (ranges[i].end < sec.end && rawSlice.isNotEmpty() && rawSlice.last().isHighSurrogate()) {
                rawSlice.dropLast(1)
            } else {
                rawSlice
            }
            hydrated[idx] = describe(text = safeSlice, section = sec, tokens = sec.tokens)
        }
        return hydrated
    }

    private fun hasUnlocatableLegacyCorrectedPages(
        backupFile: String,
        backupFileBytes: Long,
        snapshot: DistillMaterialRecoverySnapshot,
        currentPages: List<DistillMaterialPageEntity>,
        textChangedSinceRefine: Boolean,
    ): Boolean {
        val subsequentCorrected = currentPages.filter { page ->
            page.status == DistillMaterialPageStatus.CORRECTED &&
                (page.updatedAt > snapshot.savedAt || (textChangedSinceRefine && page.updatedAt >= snapshot.savedAt))
        }
        if (subsequentCorrected.isEmpty()) return false
        if (backupFileBytes != snapshot.charLength.toLong() * Char.SIZE_BYTES) return true
        for (page in subsequentCorrected) {
            if (page.startOffset !in 0..snapshot.charLength || page.endOffset !in page.startOffset..snapshot.charLength) {
                return true
            }
            val slice = if (page.endOffset > page.startOffset) {
                store.readText(backupFile, listOf(DistillTextRange(page.startOffset, page.endOffset)))?.single()
            } else {
                ""
            }
            if (slice != page.text) return true
        }
        return false
    }

    private suspend fun restoreMaterialPagesFromSnapshot(
        materialId: String,
        backupFile: String,
        snapshot: DistillMaterialRecoverySnapshot,
        currentPages: List<DistillMaterialPageEntity>,
        preservedByPage: Map<Int, DistillMaterialPageEntity>,
    ) {
        val currentByPage = currentPages.associateBy { it.pageNumber }
        val restoredPages = ArrayList<DistillMaterialPageEntity>(snapshot.pages.size)

        val sliceIndices = ArrayList<Int>()
        val sliceRanges = ArrayList<DistillTextRange>()
        for (index in snapshot.pages.indices) {
            val preSnap = snapshot.pages[index]
            if (preSnap.pageNumber !in preservedByPage &&
                preSnap.overrideText == null &&
                preSnap.startOffset >= 0 &&
                preSnap.endOffset > preSnap.startOffset &&
                preSnap.endOffset <= snapshot.charLength
            ) {
                sliceIndices.add(index)
                sliceRanges.add(DistillTextRange(preSnap.startOffset, preSnap.endOffset))
            }
        }
        val sliceByIndex = if (sliceRanges.isNotEmpty()) {
            val slices = store.readText(backupFile, sliceRanges).orEmpty()
            HashMap<Int, String>(sliceIndices.size).apply {
                for (i in sliceIndices.indices) {
                    put(sliceIndices[i], slices.getOrElse(i) { "" })
                }
            }
        } else {
            emptyMap()
        }

        for (index in snapshot.pages.indices) {
            val preSnap = snapshot.pages[index]
            val preserved = preservedByPage[preSnap.pageNumber]
            if (preserved != null) {
                restoredPages.add(
                    preserved.copy(
                        startOffset = preSnap.startOffset,
                        endOffset = preSnap.endOffset,
                        revision = maxOf(preserved.revision, preSnap.revision) + 1L,
                    ),
                )
            } else {
                val restoredText = preSnap.overrideText ?: sliceByIndex[index].orEmpty()
                val cur = currentByPage[preSnap.pageNumber]
                val nextRevision = if (cur != null) {
                    if (cur.status == preSnap.status &&
                        cur.text == restoredText &&
                        cur.lowConfidenceLinesJson == preSnap.lowConfidenceLinesJson &&
                        cur.startOffset == preSnap.startOffset &&
                        cur.endOffset == preSnap.endOffset &&
                        cur.errorMessage == preSnap.errorMessage
                    ) {
                        cur.revision
                    } else {
                        maxOf(cur.revision, preSnap.revision) + 1L
                    }
                } else {
                    preSnap.revision
                }
                restoredPages.add(
                    DistillMaterialPageEntity(
                        materialId = materialId,
                        pageNumber = preSnap.pageNumber,
                        status = preSnap.status,
                        text = restoredText,
                        lowConfidenceLinesJson = preSnap.lowConfidenceLinesJson,
                        startOffset = preSnap.startOffset,
                        endOffset = preSnap.endOffset,
                        errorMessage = preSnap.errorMessage,
                        revision = nextRevision,
                        updatedAt = preSnap.updatedAt,
                    ),
                )
            }
        }

        persistRestoredPages(materialId, currentPages, restoredPages)
    }

    private suspend fun persistRestoredPages(
        materialId: String,
        currentPages: List<DistillMaterialPageEntity>,
        restoredPages: List<DistillMaterialPageEntity>,
    ) {
        val removedAny = currentPages.any { cur -> restoredPages.none { it.pageNumber == cur.pageNumber } }
        if (removedAny) {
            dao.deleteMaterialPages(materialId)
            if (restoredPages.isNotEmpty()) {
                dao.upsertMaterialPages(restoredPages)
            }
        } else if (restoredPages != currentPages) {
            dao.upsertMaterialPages(restoredPages)
        }
    }

    private suspend fun reconcileLegacyPagesOnRestore(
        backupFile: String,
        backupCharLength: Int,
        currentPages: List<DistillMaterialPageEntity>,
    ) {
        val updated = currentPages.map { page ->
            if (page.startOffset < 0 || page.endOffset < 0) {
                page
            } else if (page.startOffset in 0..backupCharLength && page.endOffset in page.startOffset..backupCharLength) {
                val slice = if (page.endOffset > page.startOffset) {
                    store.readText(backupFile, listOf(DistillTextRange(page.startOffset, page.endOffset)))?.single()
                } else {
                    ""
                }
                if (slice == page.text) page else page.copy(startOffset = -1, endOffset = -1)
            } else {
                page.copy(startOffset = -1, endOffset = -1)
            }
        }
        if (updated != currentPages) {
            dao.upsertMaterialPages(updated)
        }
    }

    /**
     * Remaps `distill_material_page` anchors and syncs page text / low-confidence line indices across
     * [replacements] without reading the full old text file. Preserves unapplied OCR text and stays
     * compatible with `DistillPdfService` rebuilds.
     */
    private fun remapMaterialPagesOnRewrite(
        oldTextFile: String,
        oldCharLength: Int,
        oldPages: List<DistillMaterialPageEntity>,
        newText: String,
        replacements: List<DistillTextReplacement>,
    ): List<DistillMaterialPageEntity> {
        if (oldPages.isEmpty()) return emptyList()
        if (replacements.isEmpty()) {
            return oldPages.map { page ->
                if (page.startOffset < 0 || page.endOffset < 0) {
                    page
                } else if (page.startOffset in 0..newText.length &&
                    page.endOffset in page.startOffset..newText.length &&
                    newText.substring(page.startOffset, page.endOffset) == page.text
                ) {
                    page
                } else {
                    page.copy(startOffset = -1, endOffset = -1)
                }
            }
        }

        val editNewStarts = IntArray(replacements.size)
        var cumulativeDelta = 0
        for (i in replacements.indices) {
            val edit = replacements[i]
            editNewStarts[i] = edit.start + cumulativeDelta
            cumulativeDelta += edit.newLength - (edit.end - edit.start)
        }

        fun mapOffset(pos: Int): Int {
            var shifted = pos
            for (edit in replacements) {
                val delta = edit.newLength - (edit.end - edit.start)
                when {
                    edit.end <= pos -> shifted += delta
                    edit.start < pos -> {
                        val inside = pos - edit.start
                        shifted = (shifted - inside) + minOf(inside, edit.newLength)
                        break
                    }
                    else -> break
                }
            }
            return shifted.coerceIn(0, newText.length)
        }

        fun mapEmptyAnchor(pos: Int): Int {
            var shifted = pos
            for (edit in replacements) {
                val delta = edit.newLength - (edit.end - edit.start)
                when {
                    edit.end < pos || (edit.end == pos && edit.start < edit.end) -> shifted += delta
                    edit.start < pos && edit.end > pos -> {
                        val inside = pos - edit.start
                        shifted = (shifted - inside) + minOf(inside, edit.newLength)
                        break
                    }
                    else -> break
                }
            }
            return shifted.coerceIn(0, newText.length)
        }

        var lastNewEnd = 0
        return oldPages.map { page ->
            val pStart = page.startOffset
            val pEnd = page.endOffset
            val anchored = pStart in 0..oldCharLength && pEnd in pStart..oldCharLength
            if (!anchored) return@map page

            if (pStart == pEnd) {
                val touchIdx = replacements.indexOfFirst { it.start <= pStart && it.end >= pStart && it.newLength > 0 }
                if (touchIdx >= 0 &&
                    page.text.isNotEmpty() &&
                    (page.status == DistillMaterialPageStatus.RECOGNIZED ||
                        page.status == DistillMaterialPageStatus.CORRECTED)
                ) {
                    val editStart = editNewStarts[touchIdx]
                    val editEnd = (editStart + replacements[touchIdx].newLength).coerceIn(editStart, newText.length)
                    val searchFrom = maxOf(lastNewEnd, editStart)
                    val found = if (editEnd - searchFrom >= page.text.length) {
                        val idx = newText.indexOf(page.text, searchFrom)
                        if (idx >= searchFrom && idx + page.text.length <= editEnd) idx else -1
                    } else {
                        -1
                    }
                    if (found >= 0) {
                        val newEnd = found + page.text.length
                        lastNewEnd = newEnd
                        return@map page.copy(startOffset = found, endOffset = newEnd)
                    }
                }
                val mapped = DistillEditing.snapSurrogateOffset(
                    newText,
                    mapEmptyAnchor(pStart).coerceIn(lastNewEnd, newText.length),
                ).coerceIn(lastNewEnd, newText.length)
                lastNewEnd = mapped
                return@map if (mapped == pStart) page else page.copy(startOffset = mapped, endOffset = mapped)
            }

            var firstOverlapIdx = -1
            var lastOverlapIdx = -1
            for (i in replacements.indices) {
                val edit = replacements[i]
                val overlaps = if (edit.start == edit.end) {
                    edit.start > pStart && edit.start < pEnd
                } else {
                    edit.start < pEnd && edit.end > pStart
                }
                if (overlaps) {
                    if (firstOverlapIdx < 0) firstOverlapIdx = i
                    lastOverlapIdx = i
                }
            }

            if (firstOverlapIdx < 0) {
                val rawStart = mapOffset(pStart).coerceIn(lastNewEnd, newText.length)
                val rawEnd = mapOffset(pEnd).coerceIn(rawStart, newText.length)
                val newStart = DistillEditing.snapSurrogateOffset(newText, rawStart).coerceIn(lastNewEnd, newText.length)
                val newEnd = DistillEditing.snapSurrogateOffset(newText, rawEnd).coerceIn(newStart, newText.length)
                lastNewEnd = newEnd
                return@map if (newStart == pStart && newEnd == pEnd) {
                    page
                } else {
                    page.copy(startOffset = newStart, endOffset = newEnd)
                }
            }

            // One or more edits overlap [pStart, pEnd): inspect ONLY this single page slice in the old file.
            val oldSlice = store.readText(oldTextFile, listOf(DistillTextRange(pStart, pEnd)))?.single()
            if (oldSlice != null && oldSlice == page.text) {
                val rawStart = mapOffset(pStart).coerceIn(lastNewEnd, newText.length)
                val rawEnd = mapOffset(pEnd).coerceIn(rawStart, newText.length)
                val newStart = DistillEditing.snapSurrogateOffset(newText, rawStart).coerceIn(lastNewEnd, newText.length)
                val newEnd = DistillEditing.snapSurrogateOffset(newText, rawEnd).coerceIn(newStart, newText.length)
                lastNewEnd = newEnd
                val newPageText = newText.substring(newStart, newEnd)
                val nextLowLinesJson = remapLowConfidenceLinesJson(
                    oldLowLinesJson = page.lowConfidenceLinesJson,
                    oldPageStart = pStart,
                    oldPageText = page.text,
                    newPageStart = newStart,
                    newPageText = newPageText,
                    replacements = replacements,
                    mapOffset = ::mapOffset,
                )
                return@map page.copy(
                    text = newPageText,
                    lowConfidenceLinesJson = nextLowLinesJson,
                    startOffset = newStart,
                    endOffset = newEnd,
                    revision = if (newPageText != page.text) page.revision + 1L else page.revision,
                )
            }

            // Page had unapplied OCR/skipped text (e.g. during PDF rebuild): locate exact page text inside
            // the overlapping edit span if present, preserving `page.text` without clobbering it.
            val editWindowStart = editNewStarts[firstOverlapIdx]
            val editWindowEnd = (editNewStarts[lastOverlapIdx] + replacements[lastOverlapIdx].newLength)
                .coerceIn(editWindowStart, newText.length)
            if (page.text.isNotEmpty() &&
                (page.status == DistillMaterialPageStatus.RECOGNIZED ||
                    page.status == DistillMaterialPageStatus.CORRECTED)
            ) {
                val searchFrom = maxOf(lastNewEnd, editWindowStart)
                val found = if (editWindowEnd - searchFrom >= page.text.length) {
                    val idx = newText.indexOf(page.text, searchFrom)
                    if (idx >= searchFrom && idx + page.text.length <= editWindowEnd) idx else -1
                } else {
                    -1
                }
                if (found >= 0) {
                    val newEnd = found + page.text.length
                    lastNewEnd = newEnd
                    return@map page.copy(startOffset = found, endOffset = newEnd)
                }
            }

            val rawStart = mapOffset(pStart).coerceIn(lastNewEnd, newText.length)
            val rawEnd = mapOffset(pEnd).coerceIn(rawStart, newText.length)
            val newStart = DistillEditing.snapSurrogateOffset(newText, rawStart).coerceIn(lastNewEnd, newText.length)
            val newEnd = DistillEditing.snapSurrogateOffset(newText, rawEnd).coerceIn(newStart, newText.length)
            lastNewEnd = newEnd
            page.copy(startOffset = newStart, endOffset = newEnd)
        }
    }

    private fun remapLowConfidenceLinesJson(
        oldLowLinesJson: String,
        oldPageStart: Int,
        oldPageText: String,
        newPageStart: Int,
        newPageText: String,
        replacements: List<DistillTextReplacement>,
        mapOffset: (Int) -> Int,
    ): String {
        if (oldLowLinesJson == "[]" || oldLowLinesJson.isBlank()) return "[]"
        val oldLines = runCatching { JsonInstant.decodeFromString<List<Int>>(oldLowLinesJson) }.getOrNull()
            ?: return "[]"
        if (oldLines.isEmpty() || newPageText.isEmpty()) return "[]"

        val oldLineStarts = buildLineStarts(oldPageText)
        val newLineStarts = buildLineStarts(newPageText)
        val mapped = LinkedHashSet<Int>(oldLines.size)
        for (lineIdx in oldLines) {
            if (lineIdx !in oldLineStarts.indices) continue
            val gStart = oldPageStart + oldLineStarts[lineIdx]
            val gEnd = oldPageStart + if (lineIdx + 1 < oldLineStarts.size) {
                oldLineStarts[lineIdx + 1] - 1
            } else {
                oldPageText.length
            }
            val deletedWholeLine = replacements.any { edit ->
                edit.start <= gStart && edit.end >= gEnd && edit.newLength == 0 && gEnd > gStart
            }
            if (deletedWholeLine) continue

            val relStart = (mapOffset(gStart) - newPageStart).coerceIn(0, newPageText.length)
            val relEnd = (mapOffset(gEnd) - newPageStart).coerceIn(relStart, newPageText.length)
            val firstLine = findLineIndex(newLineStarts, relStart)
            val lastLine = findLineIndex(newLineStarts, (relEnd - 1).coerceAtLeast(relStart))
            for (idx in firstLine..lastLine) mapped.add(idx)
        }
        return if (mapped.isEmpty()) "[]" else JsonInstant.encodeToString(mapped.sorted())
    }

    private fun buildLineStarts(text: String): IntArray {
        val starts = ArrayList<Int>(16)
        starts.add(0)
        var idx = text.indexOf('\n')
        while (idx >= 0) {
            starts.add(idx + 1)
            idx = text.indexOf('\n', idx + 1)
        }
        return IntArray(starts.size) { starts[it] }
    }

    private fun findLineIndex(lineStarts: IntArray, offset: Int): Int {
        var lo = 0
        var hi = lineStarts.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lineStarts[mid] <= offset) {
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return (lo - 1).coerceIn(0, lineStarts.lastIndex)
    }

    // ---- PDF scan pages & OCR / manual proofreading ----

    fun observePages(materialId: String): Flow<List<DistillMaterialPage>> = dao.observeMaterialPages(materialId)
        .map { rows -> rows.map(::toMaterialPage) }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    suspend fun listPages(materialId: String): List<DistillMaterialPage> = withContext(Dispatchers.IO) {
        dao.listMaterialPages(materialId).map(::toMaterialPage)
    }

    suspend fun getPage(materialId: String, pageNumber: Int): DistillMaterialPage? = withContext(Dispatchers.IO) {
        dao.getMaterialPage(materialId, pageNumber)?.let(::toMaterialPage)
    }

    /** Resolves the private `.orig` file for PDF page rendering/OCR or raw text re-decoding; null when missing. */
    suspend fun originalFile(materialId: String): File? = withContext(Dispatchers.IO) {
        dao.getMaterial(materialId)?.originalFile?.let { store.resolve(it) }
    }

    /**
     * Updates a scan page's OCR progress status (`pending`, `recognizing`, `failed`, `skipped`).
     * Never overwrites a page already in `corrected` status with an automated OCR state.
     */
    suspend fun updatePageOcrStatus(
        materialId: String,
        pageNumber: Int,
        status: String,
        errorMessage: String? = null,
    ): DistillMaterialPage? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val current = dao.getMaterialPage(materialId, pageNumber) ?: return@withTransaction null
            if (current.status == DistillMaterialPageStatus.CORRECTED &&
                status != DistillMaterialPageStatus.CORRECTED
            ) {
                return@withTransaction toMaterialPage(current)
            }
            val now = clock()
            val updated = current.copy(
                status = status,
                errorMessage = errorMessage,
                updatedAt = now,
            )
            dao.upsertMaterialPage(updated)
            toMaterialPage(updated)
        }
    }

    /**
     * Persists an OCR recognition result or manual proofreading edit for [pageNumber].
     *
     * - Protects manually proofread pages (`status == "corrected"`) from being overwritten by late OCR results.
     * - Checks optimistic concurrency against [baseRevision] and optional [expectedPageRevision].
     * - When the page has a valid anchor `[startOffset, endOffset)` inside the current material text file,
     *   atomically replaces only that page span, publishes a new immutable `.text` file, shifts subsequent
     *   page anchors, sections, exclusions, and sampling ranges, and bumps material revision.
     * - When the page is unanchored (`startOffset < 0`), persists only the page row so the caller can
     *   reassemble via [replaceText].
     */
    suspend fun savePageResult(
        materialId: String,
        baseRevision: Long?,
        pageNumber: Int,
        text: String,
        lowConfidenceLines: List<Int> = emptyList(),
        isManualCorrection: Boolean,
        expectedPageRevision: Long? = null,
    ): DistillMaterialPageWriteResult = withContext(Dispatchers.IO) {
        val cleanLowLines = lowConfidenceLines.filter { it >= 0 }.distinct().sorted()
        store.exclusive {
            val preRow = dao.getMaterial(materialId) ?: return@exclusive DistillMaterialPageWriteResult.NotFound
            val prePage = dao.getMaterialPage(materialId, pageNumber)
                ?: return@exclusive DistillMaterialPageWriteResult.NotFound
            val anchored = prePage.startOffset in 0..preRow.charLength &&
                prePage.endOffset in prePage.startOffset..preRow.charLength
            val previousText: String? = if (anchored) {
                if (preRow.charLength <= 0) {
                    ""
                } else {
                    store.readText(preRow.textFile, listOf(DistillTextRange(0, preRow.charLength)))?.single()
                        ?: return@exclusive DistillMaterialPageWriteResult.TextUnavailable
                }
            } else {
                null
            }
            val assembled: String? = previousText?.let { currentText ->
                buildString(currentText.length - (prePage.endOffset - prePage.startOffset) + text.length) {
                    append(currentText, 0, prePage.startOffset)
                    append(text)
                    append(currentText, prePage.endOffset, currentText.length)
                }
            }
            val newTextFile = assembled?.let { store.publishText(it) }
            var committed = false
            try {
                database.withTransaction {
                    val row = dao.getMaterial(materialId) ?: return@withTransaction DistillMaterialPageWriteResult.NotFound
                    val currentPage = dao.getMaterialPage(materialId, pageNumber)
                        ?: return@withTransaction DistillMaterialPageWriteResult.NotFound
                    if (baseRevision != null && row.revision != baseRevision) {
                        return@withTransaction DistillMaterialPageWriteResult.Conflict(load(row), toMaterialPage(currentPage))
                    }
                    if (!isManualCorrection && currentPage.status == DistillMaterialPageStatus.CORRECTED) {
                        return@withTransaction DistillMaterialPageWriteResult.ProtectedByManualCorrection(
                            load(row),
                            toMaterialPage(currentPage),
                        )
                    }
                    if (expectedPageRevision != null && currentPage.revision != expectedPageRevision) {
                        return@withTransaction DistillMaterialPageWriteResult.Conflict(load(row), toMaterialPage(currentPage))
                    }
                    // Verify nothing moved the text file or anchor while publishing outside the tx.
                    if (anchored && (row.textFile != preRow.textFile ||
                            currentPage.startOffset != prePage.startOffset ||
                            currentPage.endOffset != prePage.endOffset)
                    ) {
                        return@withTransaction DistillMaterialPageWriteResult.Conflict(load(row), toMaterialPage(currentPage))
                    }

                    val now = clock()
                    val nextStatus = if (isManualCorrection) {
                        DistillMaterialPageStatus.CORRECTED
                    } else {
                        DistillMaterialPageStatus.RECOGNIZED
                    }

                    if (!anchored || assembled == null || newTextFile == null) {
                        val updatedPage = currentPage.copy(
                            status = nextStatus,
                            text = text,
                            lowConfidenceLinesJson = JsonInstant.encodeToString(cleanLowLines),
                            errorMessage = null,
                            revision = currentPage.revision + 1,
                            updatedAt = now,
                        )
                        dao.upsertMaterialPage(updatedPage)
                        committed = true
                        return@withTransaction DistillMaterialPageWriteResult.Updated(load(row), toMaterialPage(updatedPage))
                    }

                    val pStart = currentPage.startOffset
                    val pEnd = currentPage.endOffset
                    val delta = text.length - (pEnd - pStart)

                    // Update this page and shift all subsequent anchored pages.
                    val allPages = dao.listMaterialPages(materialId)
                    val updatedPage = currentPage.copy(
                        status = nextStatus,
                        text = text,
                        lowConfidenceLinesJson = JsonInstant.encodeToString(cleanLowLines),
                        startOffset = pStart,
                        endOffset = pStart + text.length,
                        errorMessage = null,
                        revision = currentPage.revision + 1,
                        updatedAt = now,
                    )
                    val shiftedPages = allPages.map { other ->
                        when {
                            other.pageNumber == pageNumber -> updatedPage
                            other.pageNumber > pageNumber && other.startOffset >= pEnd -> other.copy(
                                startOffset = other.startOffset + delta,
                                endOffset = other.endOffset + delta,
                            )
                            else -> other
                        }
                    }
                    dao.upsertMaterialPages(shiftedPages)

                    // Shift sections preserving titles, selections, levels, supplements, and PDF page anchors.
                    val oldSections = dao.listMaterialSections(materialId).map { it.section }
                    val shiftedSections = shiftSectionsForPageReplacement(
                        sections = oldSections,
                        oldText = previousText.orEmpty(),
                        newText = assembled,
                        pageNumber = pageNumber,
                        pStart = pStart,
                        pEnd = pEnd,
                        newPageLength = text.length,
                        oldPages = allPages,
                        newPages = shiftedPages,
                    )
                    writeSections(materialId, shiftedSections)

                    // Reconcile exclusions and sampling ranges using the exact page replacement.
                    val oldSampling = decodeSampling(row.samplingJson)
                    val oldExcluded = decodeExcluded(row.excludedJson)
                    val (nextExcluded, nextSampling, nextNeedsReview) = reconcileRangesOnRewrite(
                        oldExcluded = oldExcluded,
                        oldSampling = oldSampling,
                        newText = assembled,
                        newSections = shiftedSections,
                        replacements = listOf(DistillTextReplacement(pStart, pEnd, text.length)),
                        priorNeedsReview = row.rangesNeedReview,
                    )
                    val nextIssues = recomputeTextIssues(assembled, shiftedSections, decodeIssues(row.issuesJson))

                    val nextRow = row.copy(
                        revision = row.revision + 1,
                        textFile = newTextFile,
                        charLength = assembled.length,
                        issuesJson = JsonInstant.encodeToString(nextIssues),
                        samplingJson = JsonInstant.encodeToString(nextSampling),
                        excludedJson = JsonInstant.encodeToString(nextExcluded),
                        rangesNeedReview = nextNeedsReview,
                        updatedAt = now,
                    )
                    dao.updateMaterial(nextRow)
                    committed = true
                    DistillMaterialPageWriteResult.Updated(load(nextRow), toMaterialPage(updatedPage))
                }
            } finally {
                if (!committed) store.deleteUncommitted(newTextFile)
            }
        }
    }

    /** Makes one material the source of the style, or returns to the pasted text when null. */
    suspend fun activate(styleId: String, materialId: String?): List<DistillMaterial> = withContext(Dispatchers.IO) {
        database.withTransaction {
            val now = clock()
            dao.deactivateMaterials(styleId, now)
            if (materialId != null) dao.activateMaterial(styleId, materialId, now)
            dao.listMaterials(styleId).map { load(it) }
        }
    }

    /** Hides a material; [restore] brings it back until the next app start sweeps it away. */
    suspend fun remove(materialId: String): Boolean = withContext(Dispatchers.IO) {
        dao.setMaterialDeleted(materialId, clock(), clock()) > 0
    }

    /**
     * Restores a soft-deleted material.
     *
     * When [keepOtherActive] is false (default), restoring a material that was active preserves
     * legacy single-book exclusivity by deactivating sibling active materials first.
     * When [keepOtherActive] is true, only this material is restored and sibling active states,
     * inactive state, and ordering remain untouched.
     */
    suspend fun restore(
        materialId: String,
        keepOtherActive: Boolean = false,
    ): DistillMaterial? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val row = dao.getDeletedMaterial(materialId) ?: return@withTransaction null
            val now = clock()
            if (!keepOtherActive && row.active) dao.deactivateMaterials(row.styleId, now)
            dao.setMaterialDeleted(materialId, null, now)
            dao.getMaterial(materialId)?.let { load(it) }
        }
    }

    /** Text of `[start, end)`, or null when the material or its file is gone. */
    suspend fun readText(materialId: String, start: Int, end: Int): String? = withContext(Dispatchers.IO) {
        dao.getMaterial(materialId)?.let { read(it, start, end) }
    }

    suspend fun search(materialId: String, query: String): DistillMaterialMatches? = withContext(Dispatchers.IO) {
        val snapshot = database.withTransaction {
            val row = dao.getMaterial(materialId) ?: return@withTransaction null
            val sections = dao.listMaterialSections(materialId).map { it.section }
            row to sections
        } ?: return@withContext null
        val (row, sections) = snapshot
        searchSlidingWindow(
            store = store,
            textFile = row.textFile,
            charLength = row.charLength,
            sections = sections,
            query = query,
            windowChars = SEARCH_WINDOW_CHARS,
            maxMatches = MAX_MATCHES,
            snippetBefore = SNIPPET_BEFORE,
            snippetAfter = SNIPPET_AFTER,
        )
    }

    /** Selected text of the first active material, or null when the style uses its pasted text. */
    suspend fun activeSource(styleId: String): DistillMaterialSource? = withContext(Dispatchers.IO) {
        val meta = database.withTransaction {
            dao.getActiveMaterial(styleId)?.let { buildSourceMetadata(it) }
        } ?: return@withContext null
        val texts = store.readText(meta.textFile, meta.ranges)
        meta.copy(text = texts?.joinToString("\n\n") { it.trim('\n') })
    }

    /**
     * Ordered metadata for all active materials of [styleId].
     *
     * Does NOT load full book text into memory (`text` is always `null`); callers must read needed
     * ranges on demand via `store.readText(source.textFile, ranges)` and check for `null` to detect
     * missing files.
     */
    suspend fun activeSources(styleId: String): List<DistillMaterialSource> = withContext(Dispatchers.IO) {
        database.withTransaction {
            dao.listActiveMaterials(styleId).map { buildSourceMetadata(it) }
        }
    }

    /** Metadata-only source snapshot for one non-deleted material (`text` is always `null`). */
    suspend fun source(materialId: String): DistillMaterialSource? = withContext(Dispatchers.IO) {
        database.withTransaction {
            dao.getMaterial(materialId)?.let { buildSourceMetadata(it) }
        }
    }

    /** Runs once at start: forgets materials removed in an earlier run and deletes unreferenced files and blobs. */
    suspend fun cleanUp(canSweepNow: () -> Boolean) = withContext(Dispatchers.IO) {
        importDirectory.listFiles().orEmpty()
            .filter { it.lastModified() < clock() - STALE_IMPORT_MILLIS }
            .forEach { it.delete() }
        if (canSweepNow()) {
            database.withTransaction {
                val recoveryBlobs = dao.listDeletedMaterialRecoveryBlobs()
                dao.purgeDeletedMaterials()
                for (blobId in recoveryBlobs) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)
                }
            }
        }
        store.sweep({ dao.allReferencedMaterialFiles() }, canSweepNow)
    }

    private suspend fun buildSourceMetadata(row: DistillMaterialEntity): DistillMaterialSource {
        val sections = dao.listMaterialSections(row.id).map { it.section }
        val excluded = decodeExcluded(row.excludedJson)
        val sampling = decodeSampling(row.samplingJson)
        val blockIds = decodeStringList(row.blockIdsJson)
        val selected = selectedRanges(sections)
        // Withhold sendable ranges until pending range review is explicitly confirmed.
        val allowed = if (row.rangesNeedReview) {
            emptyList()
        } else {
            allowedRangesOnFile(row.textFile, sections, excluded, row.charLength)
        }
        val effective = if (row.rangesNeedReview) {
            emptyList()
        } else {
            effectiveRangesOnFile(row.textFile, allowed, sampling, row.charLength)
        }
        val hasSkippedBodySection = sections.any { !it.selected && !it.supplement && it.end > it.start }
        val isExcerpt = row.rangesNeedReview || hasSkippedBodySection || allowed != selected || effective != allowed
        return DistillMaterialSource(
            materialId = row.id,
            revision = row.revision,
            title = row.title,
            text = null,
            isExcerpt = isExcerpt,
            textFile = row.textFile,
            sections = sections,
            ranges = effective,
            blockIds = blockIds,
            allowed = allowed,
            sampling = sampling,
            rangesNeedReview = row.rangesNeedReview,
        )
    }

    private suspend fun changing(
        materialId: String,
        baseRevision: Long,
        change: suspend (DistillMaterialEntity, Long, MutableList<String>) -> DistillMaterialEntity,
    ): DistillMaterialResult = database.withTransaction {
        val cleanupBlobs = ArrayList<String>()
        val row = dao.getMaterial(materialId) ?: return@withTransaction DistillMaterialResult.NotFound
        if (row.revision != baseRevision) return@withTransaction DistillMaterialResult.Conflict(load(row))
        val now = clock()
        val next = change(row, now, cleanupBlobs).copy(revision = row.revision + 1, updatedAt = now)
        dao.updateMaterial(next)
        for (blobId in cleanupBlobs) {
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)
        }
        DistillMaterialResult.Updated(load(next))
    }

    private suspend fun writeSections(materialId: String, sections: List<DistillMaterialSection>) {
        dao.deleteMaterialSections(materialId)
        dao.insertMaterialSections(
            sections.mapIndexed { index, section -> DistillMaterialSectionEntity(materialId, index, section) },
        )
    }

    private suspend fun load(row: DistillMaterialEntity): DistillMaterial {
        val sections = dao.listMaterialSections(row.id).map { it.section }
        val starts = sections.mapTo(HashSet()) { it.start }
        val originalPresent = store.resolve(row.originalFile) != null
        val preRefinePresent = !row.preRefineTextFile.isNullOrBlank() &&
            !row.preRefineBlobId.isNullOrBlank() &&
            store.resolve(row.preRefineTextFile) != null
        val pendingScanPages = dao.countPendingMaterialPages(row.id)
        return DistillMaterial(
            id = row.id,
            styleId = row.styleId,
            revision = row.revision,
            title = row.title,
            author = row.author,
            fileName = row.fileName,
            format = row.format,
            charset = row.charset,
            charsetChoices = if (row.charset != null && originalPresent) BookReader.CHARSETS else emptyList(),
            charLength = row.charLength,
            active = row.active,
            textAvailable = store.resolve(row.textFile) != null,
            sections = sections,
            issues = decodeIssues(row.issuesJson)
                // An empty section that was merged away is no longer a problem.
                .filter { it.kind != DistillMaterialIssueKind.EMPTY_SECTION || it.offset in starts },
            createdAt = row.createdAt,
            updatedAt = row.updatedAt,
            blockIds = decodeStringList(row.blockIdsJson),
            sampling = decodeSampling(row.samplingJson),
            excluded = decodeExcluded(row.excludedJson),
            orderIndex = row.orderIndex,
            originalAvailable = originalPresent,
            preRefineAvailable = preRefinePresent,
            rangesNeedReview = row.rangesNeedReview,
            pendingScanPages = pendingScanPages,
        )
    }

    private fun read(row: DistillMaterialEntity, start: Int, end: Int): String? =
        store.readText(row.textFile, listOf(DistillTextRange(start, end)))?.single()

    private fun toSections(book: BookText): List<DistillMaterialSection> {
        val tokens = TokenEstimate(book.text)
        return book.sections.map { section -> toSection(book, section, tokens) }
    }

    /**
     * Maps PDF pages requiring OCR or proofreading (`NEEDS_OCR`, `MIXED`, `GARBLED`) to initial
     * `distill_material_page` rows with monotonic UTF-16 anchors. Clean `TEXT` and `BLANK` pages are
     * omitted so they are never redundantly OCR'd; non-empty `MIXED` / partially-readable `GARBLED`
     * pages carry their extracted slice so proofreading and rebuild never lose existing text.
     */
    private fun toMaterialPages(
        materialId: String,
        book: BookText,
        now: Long,
    ): List<DistillMaterialPageEntity> {
        if (book.format != BookFormat.PDF || book.pages.isEmpty()) return emptyList()
        val textLength = book.text.length
        var lastEnd = 0
        return book.pages
            .asSequence()
            .filter { it.needsOcr && it.pageNumber > 0 }
            .sortedBy { it.pageNumber }
            .distinctBy { it.pageNumber }
            .map { page ->
                val rawStart = page.start.coerceIn(lastEnd, textLength)
                val rawEnd = page.end.coerceIn(rawStart, textLength)
                val start = DistillEditing.snapSurrogateOffset(book.text, rawStart).coerceIn(lastEnd, textLength)
                val end = if (rawEnd == rawStart) {
                    start
                } else {
                    DistillEditing.snapSurrogateOffset(book.text, rawEnd).coerceIn(start, textLength)
                }
                lastEnd = end
                val initialText = if (end > start) book.text.substring(start, end) else ""
                val lowConfidenceLines = if (page.kind == BookPageKind.GARBLED && initialText.isNotEmpty()) {
                    initialText.split('\n').mapIndexedNotNull { index, line ->
                        if ('\uFFFD' in line) index else null
                    }
                } else {
                    emptyList()
                }
                DistillMaterialPageEntity(
                    materialId = materialId,
                    pageNumber = page.pageNumber,
                    status = DistillMaterialPageStatus.PENDING,
                    text = initialText,
                    lowConfidenceLinesJson = if (lowConfidenceLines.isEmpty()) {
                        "[]"
                    } else {
                        JsonInstant.encodeToString(lowConfidenceLines)
                    },
                    startOffset = start,
                    endOffset = end,
                    updatedAt = now,
                )
            }
            .toList()
    }

    private fun normalizePreparedPages(
        materialId: String,
        text: String,
        pages: List<DistillMaterialPageEntity>,
        now: Long,
    ): List<DistillMaterialPageEntity> {
        if (pages.isEmpty()) return emptyList()
        val textLength = text.length
        var lastEnd = 0
        return pages
            .asSequence()
            .filter { it.pageNumber > 0 }
            .sortedBy { it.pageNumber }
            .distinctBy { it.pageNumber }
            .map { page ->
                val updatedAt = if (page.updatedAt > 0L) page.updatedAt else now
                if (page.startOffset < 0 || page.endOffset < 0) {
                    page.copy(
                        materialId = materialId,
                        startOffset = -1,
                        endOffset = -1,
                        updatedAt = updatedAt,
                    )
                } else {
                    val rawStart = page.startOffset.coerceIn(lastEnd, textLength)
                    val rawEnd = page.endOffset.coerceIn(rawStart, textLength)
                    val start = DistillEditing.snapSurrogateOffset(text, rawStart).coerceIn(lastEnd, textLength)
                    val end = if (rawEnd == rawStart) {
                        start
                    } else {
                        DistillEditing.snapSurrogateOffset(text, rawEnd).coerceIn(start, textLength)
                    }
                    lastEnd = end
                    val pageText = if (page.text.isEmpty() && end > start && page.status != DistillMaterialPageStatus.SKIPPED) {
                        text.substring(start, end)
                    } else {
                        page.text
                    }
                    page.copy(
                        materialId = materialId,
                        text = pageText,
                        startOffset = start,
                        endOffset = end,
                        updatedAt = updatedAt,
                    )
                }
            }
            .toList()
    }

    private fun toSection(book: BookText, section: BookSection, tokens: TokenEstimate): DistillMaterialSection {
        val supplement = section.kind == BookSectionKind.SUPPLEMENT
        return describe(
            text = book.text.substring(section.start, section.end),
            section = DistillMaterialSection(
                title = section.title,
                preview = "",
                level = section.level,
                start = section.start,
                end = section.end,
                tokens = 0,
                supplement = supplement,
                selected = !supplement,
                startPage = section.startPage?.takeIf { it > 0 },
            ),
            tokens = tokens.count(section.start, section.end),
        )
    }

    private fun buildPlainSections(text: String, title: String): List<DistillMaterialSection> {
        val tokens = TokenEstimate(text)
        if (text.length <= PLAIN_SEGMENT_CHARS * 2) {
            return listOf(
                describe(
                    text = text,
                    section = DistillMaterialSection(
                        title = title,
                        preview = "",
                        level = 1,
                        start = 0,
                        end = text.length,
                        tokens = 0,
                        supplement = false,
                        selected = true,
                    ),
                    tokens = tokens.count(0, text.length),
                ),
            )
        }
        val sections = ArrayList<DistillMaterialSection>()
        var start = 0
        var part = 1
        while (text.length - start > PLAIN_SEGMENT_CHARS * 2) {
            val newline = text.indexOf('\n', start + PLAIN_SEGMENT_CHARS)
            val rawEnd = if (newline < 0 || newline >= start + PLAIN_SEGMENT_CHARS * 2) {
                start + PLAIN_SEGMENT_CHARS
            } else {
                newline + 1
            }
            val end = DistillEditing.snapSurrogateOffset(text, rawEnd).coerceAtLeast(start + 1)
            sections.add(
                describe(
                    text = text.substring(start, end),
                    section = DistillMaterialSection(
                        title = if (part == 1) title else "",
                        preview = "",
                        level = 1,
                        start = start,
                        end = end,
                        tokens = 0,
                        supplement = false,
                        selected = true,
                    ),
                    tokens = tokens.count(start, end),
                ),
            )
            start = end
            part++
        }
        sections.add(
            describe(
                text = text.substring(start, text.length),
                section = DistillMaterialSection(
                    title = "",
                    preview = "",
                    level = 1,
                    start = start,
                    end = text.length,
                    tokens = 0,
                    supplement = false,
                    selected = true,
                ),
                tokens = tokens.count(start, text.length),
            ),
        )
        return sections
    }

    private fun validateAndDescribeSections(
        text: String,
        sections: List<DistillMaterialSection>,
    ): List<DistillMaterialSection> {
        if (text.isEmpty()) {
            require(sections.all { it.start == 0 && it.end == 0 }) { "Empty text cannot have non-empty section ranges" }
            return sections.map { it.copy(preview = "", tokens = 0, startPage = it.startPage?.takeIf { p -> p > 0 }) }
        }
        require(sections.isNotEmpty()) { "Non-empty text must have at least one section" }
        require(sections.first().start == 0) { "First section must start at 0" }
        require(sections.last().end == text.length) { "Last section must end at text length" }
        var prevEnd = 0
        for (section in sections) {
            require(section.start == prevEnd && section.end >= section.start && section.end <= text.length) {
                "Sections must be contiguous and within [0, ${text.length}]"
            }
            prevEnd = section.end
        }
        val tokens = TokenEstimate(text)
        return sections.map { section ->
            describe(
                text = text.substring(section.start, section.end),
                section = section.copy(startPage = section.startPage?.takeIf { p -> p > 0 }),
                tokens = tokens.count(section.start, section.end),
            )
        }
    }

    private fun shiftSectionsForPageReplacement(
        sections: List<DistillMaterialSection>,
        oldText: String,
        newText: String,
        pageNumber: Int,
        pStart: Int,
        pEnd: Int,
        newPageLength: Int,
        oldPages: List<DistillMaterialPageEntity>,
        newPages: List<DistillMaterialPageEntity>,
    ): List<DistillMaterialSection> {
        if (newText.isEmpty()) {
            return sections.map { it.copy(start = 0, end = 0, preview = "", tokens = 0) }
        }
        if (sections.isEmpty()) {
            val tokens = TokenEstimate(newText)
            return listOf(
                describe(
                    text = newText,
                    section = DistillMaterialSection(
                        title = "",
                        preview = "",
                        level = 1,
                        start = 0,
                        end = newText.length,
                        tokens = 0,
                        supplement = false,
                        selected = true,
                    ),
                    tokens = tokens.count(0, newText.length),
                ),
            )
        }
        val delta = newPageLength - (pEnd - pStart)
        val oldAnchoredPages = oldPages
            .filter { it.startOffset in 0..oldText.length && it.endOffset in it.startOffset..oldText.length }
            .sortedBy { it.pageNumber }
        val oldAnchorByPage = oldAnchoredPages.associate { it.pageNumber to (it.startOffset to it.endOffset) }
        val newAnchorByPage = newPages
            .filter { it.startOffset in 0..newText.length && it.endOffset in it.startOffset..newText.length }
            .associate { it.pageNumber to (it.startOffset to it.endOffset) }

        fun mapBoundary(pos: Int, startPage: Int?): Int = when {
            pStart == pEnd -> when {
                pos < pStart -> pos
                pos > pStart -> pos + delta
                startPage != null && pageNumber >= startPage -> pStart
                else -> pStart + delta
            }
            pos <= pStart -> pos
            pos >= pEnd -> pos + delta
            else -> mapLocalOffsetInsideReplacement(
                pos = pos,
                oldStart = pStart,
                oldSlice = oldText.substring(pStart, pEnd),
                newStart = pStart,
                newSlice = newText.substring(pStart, pStart + newPageLength),
            )
        }.coerceIn(0, newText.length)

        fun mapSectionStart(sec: DistillMaterialSection): Int {
            val pos = sec.start.coerceIn(0, oldText.length)
            val sp = sec.startPage?.takeIf { it > 0 }
            if (sp != null) {
                val oldAnchor = oldAnchorByPage[sp]
                val newAnchor = newAnchorByPage[sp]
                if (oldAnchor != null && newAnchor != null) {
                    if (pos == oldAnchor.first || sec.start == sec.end) {
                        return newAnchor.first
                    }
                } else {
                    val firstGe = oldAnchoredPages.firstOrNull { p ->
                        p.pageNumber >= sp && (p.startOffset == pos || (sec.start == sec.end && oldText.isEmpty()))
                    }
                    if (firstGe != null) {
                        newAnchorByPage[firstGe.pageNumber]?.let { return it.first }
                    }
                }
            }
            return mapBoundary(pos, sp)
        }

        val newStarts = IntArray(sections.size)
        newStarts[0] = 0
        for (index in 1 until sections.size) {
            val rawStart = mapSectionStart(sections[index])
            newStarts[index] = DistillEditing.snapSurrogateOffset(
                newText,
                rawStart.coerceIn(newStarts[index - 1], newText.length),
            )
        }

        val contiguous = ArrayList<DistillMaterialSection>(sections.size)
        for (index in sections.indices) {
            val start = newStarts[index]
            val end = if (index == sections.lastIndex) newText.length else newStarts[index + 1]
            contiguous.add(sections[index].copy(start = start, end = end))
        }
        val tokens = TokenEstimate(newText)
        return contiguous.mapIndexed { index, sec ->
            val oldSec = sections[index]
            val touched = (sec.end > pStart && sec.start < pStart + newPageLength) ||
                (oldSec.end > pStart && oldSec.start < pEnd) ||
                (sec.end - sec.start) != (oldSec.end - oldSec.start)
            if (touched) {
                if (sec.start == sec.end) {
                    sec.copy(preview = "", tokens = 0)
                } else {
                    describe(
                        text = newText.substring(sec.start, sec.end),
                        section = sec,
                        tokens = tokens.count(sec.start, sec.end),
                    )
                }
            } else {
                sec
            }
        }
    }

    private fun mapLocalOffsetInsideReplacement(
        pos: Int,
        oldStart: Int,
        oldSlice: String,
        newStart: Int,
        newSlice: String,
    ): Int {
        val local = (pos - oldStart).coerceIn(0, oldSlice.length)
        val minLen = minOf(oldSlice.length, newSlice.length)
        var prefix = 0
        while (prefix < minLen && oldSlice[prefix] == newSlice[prefix]) prefix++
        if (local <= prefix) return newStart + local

        var suffix = 0
        val maxSuffix = minLen - prefix
        while (suffix < maxSuffix &&
            oldSlice[oldSlice.length - 1 - suffix] == newSlice[newSlice.length - 1 - suffix]
        ) {
            suffix++
        }
        val oldSuffixStart = oldSlice.length - suffix
        val newSuffixStart = newSlice.length - suffix
        if (local >= oldSuffixStart) {
            return (newStart + newSlice.length - (oldSlice.length - local)).coerceIn(newStart, newStart + newSlice.length)
        }

        val oldMiddle = (oldSuffixStart - prefix).coerceAtLeast(1)
        val newMiddle = (newSuffixStart - prefix).coerceAtLeast(0)
        val mappedLocal = prefix + ((local - prefix).toDouble() / oldMiddle.toDouble() * newMiddle).roundToInt()
        return (newStart + mappedLocal).coerceIn(newStart, newStart + newSlice.length)
    }

    private fun describe(
        text: String,
        section: DistillMaterialSection,
        tokens: Int = TokenCounter.count(text),
    ): DistillMaterialSection {
        val body = text.trimStart().removePrefix(section.title).trimStart()
        val firstLine = body.substringBefore('\n')
        return section.copy(
            preview = firstLine.substring(0, DistillEditing.snapSurrogateOffset(firstLine, minOf(firstLine.length, PREVIEW_CHARS))),
            tokens = tokens,
        )
    }

    // ---- Sampling & range reconciliation ----

    private fun allowedRangesOnFile(
        textFile: String,
        sections: List<DistillMaterialSection>,
        excluded: List<DistillTextRange>,
        charLength: Int,
    ): List<DistillTextRange> = Companion.allowedRangesOnFile(store, textFile, sections, excluded, charLength)

    private fun allowedRangesInMemory(
        sections: List<DistillMaterialSection>,
        excluded: List<DistillTextRange>,
        text: String,
    ): List<DistillTextRange> {
        val selected = selectedRanges(sections)
        if (selected.isEmpty() || text.isEmpty()) return emptyList()
        val snap: (Int, Boolean) -> Int = { offset, biasForward ->
            DistillEditing.snapSurrogateOffset(text, offset, biasForward)
        }
        val snappedSelected = snapIncludedRanges(selected, text.length, snap)
        val snappedExcluded = snapExcludedRanges(excluded, text.length, snap)
        return subtractRanges(snappedSelected, snappedExcluded)
    }

    private fun effectiveRangesOnFile(
        textFile: String,
        allowed: List<DistillTextRange>,
        sampling: DistillSampling,
        charLength: Int,
    ): List<DistillTextRange> = Companion.effectiveRangesOnFile(store, textFile, allowed, sampling, charLength)

    private fun applySamplingEdit(
        textFile: String,
        requested: DistillSampling,
        allowed: List<DistillTextRange>,
        charLength: Int,
    ): DistillSampling {
        require(requested.mode in DistillSampling.MODES) { "Unsupported sampling mode: ${requested.mode}" }
        val count = requested.count.coerceIn(1, MAX_SAMPLE_COUNT)
        val length = requested.length.coerceIn(1, MAX_SAMPLE_LENGTH)
        val ranges = when (requested.mode) {
            DistillSampling.MODE_FULL -> emptyList()
            DistillSampling.MODE_MANUAL,
            DistillSampling.MODE_UNIFORM,
            DistillSampling.MODE_RANDOM,
            -> if (requested.ranges.isEmpty()) {
                emptyList()
            } else {
                snapAndIntersectOnFile(textFile, requested.ranges, allowed, charLength)
            }
            else -> error("Unsupported sampling mode: ${requested.mode}")
        }
        return DistillSampling(
            mode = requested.mode,
            count = count,
            length = length,
            seed = requested.seed,
            ranges = ranges,
        )
    }

    private fun reconcileSamplingOnAllowedChange(
        textFile: String,
        sampling: DistillSampling,
        oldAllowed: List<DistillTextRange>,
        newAllowed: List<DistillTextRange>,
        charLength: Int,
    ): DistillSampling {
        if (oldAllowed == newAllowed) return sampling
        return when (sampling.mode) {
            DistillSampling.MODE_FULL -> sampling
            DistillSampling.MODE_MANUAL,
            DistillSampling.MODE_UNIFORM,
            DistillSampling.MODE_RANDOM,
            -> {
                // Only clip to newAllowed; never silently refill removed samples or fall back to full text.
                if (sampling.ranges.isEmpty()) {
                    sampling
                } else {
                    sampling.copy(ranges = snapAndIntersectOnFile(textFile, sampling.ranges, newAllowed, charLength))
                }
            }
            else -> sampling
        }
    }

    private fun reconcileRangesWithoutEditMap(
        oldExcluded: List<DistillTextRange>,
        oldSampling: DistillSampling,
        newText: String,
        newSections: List<DistillMaterialSection>,
        priorNeedsReview: Boolean,
    ): Triple<List<DistillTextRange>, DistillSampling, Boolean> {
        val hadExcluded = oldExcluded.isNotEmpty()
        val hadManual = oldSampling.mode == DistillSampling.MODE_MANUAL && oldSampling.ranges.isNotEmpty()
        val nextNeedsReview = priorNeedsReview || hadExcluded || hadManual
        // Never silently drop exclusions when offsets cannot be mapped; keep outward-snapped clamped ranges and require review.
        val nextExcluded = clampAndSnapExcludedInMemory(oldExcluded, newText)
        val newAllowed = allowedRangesInMemory(newSections, nextExcluded, newText)
        val nextSampling = when (oldSampling.mode) {
            DistillSampling.MODE_FULL, DistillSampling.MODE_MANUAL ->
                oldSampling.copy(ranges = emptyList())
            DistillSampling.MODE_UNIFORM, DistillSampling.MODE_RANDOM ->
                if (nextNeedsReview) {
                    // Never blindly resample over unverified/stale exclusion offsets.
                    oldSampling.copy(ranges = emptyList())
                } else if (oldSampling.ranges.isNotEmpty()) {
                    oldSampling.copy(
                        ranges = generateSamplingRangesInMemory(
                            text = newText,
                            allowed = newAllowed,
                            mode = oldSampling.mode,
                            count = oldSampling.count,
                            length = oldSampling.length,
                            seed = oldSampling.seed,
                        ),
                    )
                } else {
                    oldSampling
                }
            else -> DistillSampling()
        }
        return Triple(nextExcluded, nextSampling, nextNeedsReview)
    }

    private fun reconcileRangesOnRewrite(
        oldExcluded: List<DistillTextRange>,
        oldSampling: DistillSampling,
        newText: String,
        newSections: List<DistillMaterialSection>,
        replacements: List<DistillTextReplacement>,
        priorNeedsReview: Boolean,
    ): Triple<List<DistillTextRange>, DistillSampling, Boolean> {
        if (replacements.isEmpty()) {
            return reconcileRangesWithoutEditMap(
                oldExcluded = oldExcluded,
                oldSampling = oldSampling,
                newText = newText,
                newSections = newSections,
                priorNeedsReview = priorNeedsReview,
            )
        }

        val (mappedExcluded, excludedTouched) = remapExcludedConservative(oldExcluded, replacements, newText)
        val newAllowed = allowedRangesInMemory(newSections, mappedExcluded, newText)
        var manualTouched = false
        val nextSampling = when (oldSampling.mode) {
            DistillSampling.MODE_FULL -> oldSampling.copy(ranges = emptyList())
            DistillSampling.MODE_MANUAL -> {
                val (mappedRanges, overlapped) = remapRanges(oldSampling.ranges, replacements, newText)
                manualTouched = overlapped
                oldSampling.copy(ranges = intersectRanges(mappedRanges, newAllowed))
            }
            DistillSampling.MODE_UNIFORM,
            DistillSampling.MODE_RANDOM,
            -> {
                val (mappedRanges, _) = remapRanges(oldSampling.ranges, replacements, newText)
                oldSampling.copy(ranges = intersectRanges(mappedRanges, newAllowed))
            }
            else -> DistillSampling()
        }
        return Triple(mappedExcluded, nextSampling, priorNeedsReview || excludedTouched || manualTouched)
    }

    private fun generateSamplingRangesInMemory(
        text: String,
        allowed: List<DistillTextRange>,
        mode: String,
        count: Int,
        length: Int,
        seed: Long,
    ): List<DistillTextRange> = generateSamplingRanges(
        allowed = allowed,
        mode = mode,
        count = count.coerceIn(1, MAX_SAMPLE_COUNT),
        length = length.coerceIn(1, MAX_SAMPLE_LENGTH),
        seed = seed,
        snapOffset = { offset, biasForward ->
            DistillEditing.snapSurrogateOffset(text, offset.coerceIn(0, text.length), biasForward)
        },
    )

    private fun snapExcludedOnFile(
        textFile: String,
        ranges: List<DistillTextRange>,
        charLength: Int,
    ): List<DistillTextRange> {
        if (ranges.isEmpty() || charLength <= 0) return emptyList()
        return store.withSurrogateSnapper(textFile) { snap ->
            snapExcludedRanges(ranges, charLength, snap)
        }
    }

    private fun snapAndIntersectOnFile(
        textFile: String,
        ranges: List<DistillTextRange>,
        allowed: List<DistillTextRange>,
        charLength: Int,
    ): List<DistillTextRange> = Companion.snapAndIntersectOnFile(store, textFile, ranges, allowed, charLength)

    private fun validateReplacements(replacements: List<DistillTextReplacement>): List<DistillTextReplacement> {
        if (replacements.isEmpty()) return emptyList()
        val sorted = replacements.sortedWith(compareBy<DistillTextReplacement>({ it.start }, { it.end }))
        var prevEnd = 0
        for (edit in sorted) {
            require(edit.start >= 0 && edit.end >= edit.start && edit.newLength >= 0) {
                "Invalid text replacement: $edit"
            }
            require(edit.start >= prevEnd) { "Text replacements must not overlap" }
            prevEnd = edit.end
        }
        return sorted
    }

    private fun clampAndSnapExcludedInMemory(ranges: List<DistillTextRange>, text: String): List<DistillTextRange> {
        if (ranges.isEmpty() || text.isEmpty()) return emptyList()
        return snapExcludedRanges(ranges, text.length) { offset, biasForward ->
            DistillEditing.snapSurrogateOffset(text, offset, biasForward)
        }
    }

    /**
     * Conservatively remaps user exclusions across [replacements] so an edit inside or touching an
     * excluded region never punches an un-excluded hole into it.
     */
    private fun remapExcludedConservative(
        ranges: List<DistillTextRange>,
        replacements: List<DistillTextReplacement>,
        newText: String,
    ): Pair<List<DistillTextRange>, Boolean> {
        val normalized = normalizeRanges(ranges)
        if (normalized.isEmpty() || replacements.isEmpty()) return normalized to false
        var touched = false
        val mapped = ArrayList<DistillTextRange>(normalized.size)
        for (range in normalized) {
            var startShift = 0
            var endShift = 0
            var mappedStart = range.start
            var mappedEnd = range.end
            for (edit in replacements) {
                val delta = edit.newLength - (edit.end - edit.start)
                if (edit.end <= range.start) {
                    startShift += delta
                    endShift += delta
                } else if (edit.start >= range.end) {
                    break
                } else {
                    touched = true
                    if (edit.start < range.start) {
                        // Edit straddles the left boundary: include replacement from edit.start conservatively.
                        mappedStart = minOf(mappedStart, edit.start)
                    }
                    if (edit.end > range.end) {
                        // Edit straddles the right boundary: extend to cover the replacement conservatively.
                        mappedEnd = maxOf(mappedEnd, edit.end)
                    }
                    endShift += delta
                }
            }
            val rawStart = (mappedStart + startShift).coerceIn(0, newText.length)
            val rawEnd = (mappedEnd + endShift).coerceIn(0, newText.length)
            if (rawEnd > rawStart) {
                val newStart = DistillEditing.snapSurrogateOffset(newText, rawStart, biasForward = false)
                val newEnd = DistillEditing.snapSurrogateOffset(newText, rawEnd, biasForward = true)
                if (newEnd > newStart) mapped.add(DistillTextRange(newStart, newEnd))
            }
        }
        return normalizeRanges(mapped) to touched
    }

    /**
     * Shifts untouched spans of [ranges] across [replacements] and drops portions overlapping any
     * replacement (per spec: accurately mappable spans follow the original characters; overlaps are removed).
     */
    private fun remapRanges(
        ranges: List<DistillTextRange>,
        replacements: List<DistillTextReplacement>,
        newText: String,
    ): Pair<List<DistillTextRange>, Boolean> {
        val normalized = normalizeRanges(ranges)
        if (normalized.isEmpty() || replacements.isEmpty()) return normalized to false
        var hadOverlap = false
        val mapped = ArrayList<DistillTextRange>(normalized.size)
        for (range in normalized) {
            // Split/subtract around every replacement: deletions/replacements remove overlap; pure insertions split cleanly.
            var pieces = listOf(range)
            for (edit in replacements) {
                if (edit.end < range.start || edit.start > range.end) continue
                val nextPieces = ArrayList<DistillTextRange>(pieces.size + 1)
                for (piece in pieces) {
                    if (edit.start == edit.end) {
                        if (edit.start > piece.start && edit.start < piece.end) {
                            hadOverlap = true
                            nextPieces.add(DistillTextRange(piece.start, edit.start))
                            nextPieces.add(DistillTextRange(edit.start, piece.end))
                        } else {
                            nextPieces.add(piece)
                        }
                    } else if (edit.end <= piece.start || edit.start >= piece.end) {
                        nextPieces.add(piece)
                    } else {
                        hadOverlap = true
                        if (edit.start > piece.start) nextPieces.add(DistillTextRange(piece.start, edit.start))
                        if (edit.end < piece.end) nextPieces.add(DistillTextRange(edit.end, piece.end))
                    }
                }
                pieces = nextPieces
            }
            for (piece in pieces) {
                var shift = 0
                for (edit in replacements) {
                    if (edit.end <= piece.start) {
                        shift += edit.newLength - (edit.end - edit.start)
                    } else {
                        break
                    }
                }
                val rawStart = (piece.start + shift).coerceIn(0, newText.length)
                val rawEnd = (piece.end + shift).coerceIn(0, newText.length)
                if (rawEnd > rawStart) {
                    val newStart = DistillEditing.snapSurrogateOffset(newText, rawStart, biasForward = true)
                    val newEnd = DistillEditing.snapSurrogateOffset(newText, rawEnd, biasForward = false)
                    if (newEnd > newStart) mapped.add(DistillTextRange(newStart, newEnd))
                }
            }
        }
        return normalizeRanges(mapped) to hadOverlap
    }

    private fun recomputeTextIssues(
        text: String,
        sections: List<DistillMaterialSection>,
        priorIssues: List<DistillMaterialIssue>,
    ): List<DistillMaterialIssue> {
        val preserved = priorIssues.filter {
            it.kind == DistillMaterialIssueKind.MISSING_FILE || it.kind == DistillMaterialIssueKind.UNREADABLE
        }
        val found = ArrayList<DistillMaterialIssue>(preserved)
        var nextGarbled = text.indexOf('\uFFFD')
        sections.forEachIndexed { index, section ->
            val hasChild = sections.getOrNull(index + 1)?.let { it.level > section.level } == true
            if (!hasChild && isSectionBodyBlank(text, section)) {
                found.add(DistillMaterialIssue(DistillMaterialIssueKind.EMPTY_SECTION, section.start, section.title))
            }
            if (nextGarbled in section.start until section.end) {
                val count = (nextGarbled until section.end).count { text[it] == '\uFFFD' }
                found.add(DistillMaterialIssue(DistillMaterialIssueKind.GARBLED, nextGarbled, section.title, count))
                nextGarbled = text.indexOf('\uFFFD', section.end)
            }
        }
        return found.sortedBy { it.offset }
    }

    private fun isSectionBodyBlank(text: String, section: DistillMaterialSection): Boolean {
        var titleEnd = section.start
        if (section.title.isNotEmpty() && section.start < section.end) {
            val newline = text.indexOf('\n', section.start).let { if (it < 0 || it > section.end) section.end else it }
            val firstLine = text.substring(section.start, newline).replace(WHITESPACE_REGEX, "")
            val normTitle = section.title.replace(WHITESPACE_REGEX, "")
            if (firstLine == normTitle) titleEnd = newline
        }
        return (titleEnd until section.end).all { text[it].isWhitespace() }
    }

    /** Exact for short texts. Counting a whole long novel takes a phone many seconds, so there evenly spread samples set the rate. */
    private class TokenEstimate(private val text: String) {
        private val rate: Double? = if (text.length <= SAMPLED_CHARS) {
            null
        } else {
            val step = text.length / SAMPLES
            val starts = (0 until SAMPLES).map { it * step }
            val tokens = starts.sumOf { TokenCounter.count(text.substring(it, it + SAMPLE_CHARS)) }
            tokens / starts.sumOf { weight(it, it + SAMPLE_CHARS) }
        }

        fun count(start: Int, end: Int): Int =
            if (rate == null) TokenCounter.count(text.substring(start, end)) else (weight(start, end) * rate).roundToInt()

        private fun weight(start: Int, end: Int): Double {
            var wide = 0
            for (index in start until end) if (text[index].code >= 0x2E80) wide++
            return wide + (end - start - wide) * NARROW_CHAR_WEIGHT
        }

        private companion object {
            const val SAMPLES = 100
            const val SAMPLE_CHARS = 1_000
            const val SAMPLED_CHARS = SAMPLES * SAMPLE_CHARS
            const val NARROW_CHAR_WEIGHT = 0.25
        }
    }

    private fun encodeIssues(book: BookText): String = JsonInstant.encodeToString(
        book.issues.map { issue ->
            DistillMaterialIssue(
                kind = when (issue.kind) {
                    BookIssueKind.MISSING_FILE -> DistillMaterialIssueKind.MISSING_FILE
                    BookIssueKind.UNREADABLE -> DistillMaterialIssueKind.UNREADABLE
                    BookIssueKind.EMPTY_SECTION -> DistillMaterialIssueKind.EMPTY_SECTION
                    BookIssueKind.GARBLED -> DistillMaterialIssueKind.GARBLED
                },
                offset = issue.offset,
                detail = issue.detail,
                count = issue.count,
            )
        },
    )

    private fun decodeIssues(raw: String): List<DistillMaterialIssue> =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<DistillMaterialIssue>>(it) }.getOrNull()
        }.orEmpty()

    private fun decodeStringList(raw: String): List<String> =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<String>>(it) }.getOrNull()
        }.orEmpty()

    private fun decodeSampling(raw: String): DistillSampling =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillSampling>(it) }.getOrNull()
        } ?: DistillSampling()

    private fun decodeExcluded(raw: String): List<DistillTextRange> =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<DistillTextRange>>(it) }.getOrNull()
        }.orEmpty()

    private fun decodeRecoverySnapshot(raw: String): DistillMaterialRecoverySnapshot? =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillMaterialRecoverySnapshot>(it) }.getOrNull()
        }

    private fun toMaterialPage(row: DistillMaterialPageEntity): DistillMaterialPage = DistillMaterialPage(
        materialId = row.materialId,
        pageNumber = row.pageNumber,
        status = row.status,
        text = row.text,
        lowConfidenceLines = runCatching {
            JsonInstant.decodeFromString<List<Int>>(row.lowConfidenceLinesJson)
        }.getOrDefault(emptyList()),
        startOffset = row.startOffset,
        endOffset = row.endOffset,
        errorMessage = row.errorMessage,
        revision = row.revision,
        updatedAt = row.updatedAt,
    )

    private suspend fun copy(input: InputStream, output: java.io.OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
        }
    }

    companion object {
        private const val MAX_MATCHES = 200
        private const val SEARCH_WINDOW_CHARS = 131_072 // 256 KiB of UTF-16LE code units
        private const val STALE_IMPORT_MILLIS = 60L * 60 * 1000
        private const val SNIPPET_BEFORE = 20
        private const val SNIPPET_AFTER = 60

        /**
         * Sequential sliding-window search over a UTF-16LE material file, byte-for-byte equivalent
         * to whole-book `indexOf(ignoreCase = true)` while bounding peak memory to ~256 KiB.
         *
         * Each window reads `[max(0, searchStart - snippetBefore - 1), min(totalLen, winEnd + query.length - 1 + snippetAfter + 1)]`
         * aligned to surrogate-pair boundaries on both ends so matches straddling window seams and
         * snippets ending/starting near surrogate pairs match the full-book oracle identically.
         */
        internal fun searchSlidingWindow(
            store: DistillMaterialStore,
            textFile: String,
            charLength: Int,
            sections: List<DistillMaterialSection>,
            query: String,
            windowChars: Int = SEARCH_WINDOW_CHARS,
            maxMatches: Int = MAX_MATCHES,
            snippetBefore: Int = SNIPPET_BEFORE,
            snippetAfter: Int = SNIPPET_AFTER,
        ): DistillMaterialMatches? {
            require(windowChars > 0) { "windowChars must be positive" }
            return store.withOpenTextFile(textFile) { fileChars, snap, readSlice ->
                val totalLen = minOf(charLength.coerceAtLeast(0), fileChars)
                if (totalLen <= 0 || sections.isEmpty() || query.isBlank() || query.length > totalLen) {
                    return@withOpenTextFile DistillMaterialMatches(emptyList(), truncated = false)
                }

                val matches = ArrayList<DistillMaterialMatch>()
                var section = 0
                var nextAllowed = 0
                var winStart = 0

                while (winStart < totalLen) {
                    val winEnd = minOf(totalLen.toLong(), winStart.toLong() + windowChars.toLong()).toInt()
                    val searchStart = maxOf(winStart, nextAllowed)
                    if (searchStart >= winEnd) {
                        winStart = winEnd
                        continue
                    }

                    // Include 1 extra code unit on each side before surrogate-aligning so
                    // DistillEditing.snapSurrogateOffset sees the exact neighbor chars of rawFrom/rawTo.
                    val rawReadStart = maxOf(0, searchStart - snippetBefore - 1)
                    val rawReadEnd = minOf(
                        totalLen.toLong(),
                        (winEnd - 1).toLong() + query.length.toLong() + snippetAfter.toLong() + 1L,
                    ).toInt()
                    val readStart = snap(rawReadStart, false).coerceIn(0, searchStart)
                    val readEnd = snap(rawReadEnd, true).coerceIn(readStart, totalLen)
                    val window = readSlice(readStart, readEnd)

                    var localFrom = searchStart - readStart
                    while (localFrom <= window.length - query.length) {
                        val localAt = window.indexOf(query, startIndex = localFrom, ignoreCase = true)
                        if (localAt < 0) break
                        val globalAt = readStart + localAt
                        if (globalAt >= winEnd) break
                        if (matches.size >= maxMatches) {
                            return@withOpenTextFile DistillMaterialMatches(matches, truncated = true)
                        }
                        while (section < sections.lastIndex && globalAt >= sections[section].end) section++
                        val globalEnd = globalAt + query.length
                        val rawFromGlobal = maxOf(0, globalAt - snippetBefore)
                        val rawToGlobal = minOf(totalLen, globalEnd + snippetAfter)
                        val snappedFromLocal = DistillEditing.snapSurrogateOffset(window, rawFromGlobal - readStart)
                        val snappedToLocal = DistillEditing.snapSurrogateOffset(window, rawToGlobal - readStart)
                        val snappedFromGlobal = readStart + snappedFromLocal
                        matches.add(
                            DistillMaterialMatch(
                                section = section,
                                start = globalAt,
                                end = globalEnd,
                                snippet = window.substring(snappedFromLocal, snappedToLocal),
                                snippetStart = globalAt - snappedFromGlobal,
                            ),
                        )
                        nextAllowed = globalEnd
                        if (nextAllowed >= winEnd) break
                        localFrom = nextAllowed - readStart
                    }
                    winStart = winEnd
                }
                DistillMaterialMatches(matches, truncated = false)
            }
        }
        private const val PREVIEW_CHARS = 40
        private const val PLAIN_SEGMENT_CHARS = 10_000
        private const val MAX_SAMPLE_COUNT = 500
        private const val MAX_SAMPLE_LENGTH = 500_000
        private const val RANDOM_NON_OVERLAP_ATTEMPTS = 8
        private const val DEFAULT_PASTED_TITLE = "粘贴原文"
        private val WHITESPACE_REGEX = Regex("""[\s\u00A0　]+""")

        /** Neighbouring selected sections form one range, so their original spacing survives. */
        internal fun selectedRanges(sections: List<DistillMaterialSection>): List<DistillTextRange> {
            val ranges = ArrayList<DistillTextRange>()
            for (section in sections) {
                if (!section.selected || section.start == section.end) continue
                val last = ranges.lastOrNull()
                if (last != null && last.end == section.start) {
                    ranges[ranges.lastIndex] = DistillTextRange(last.start, section.end)
                } else {
                    ranges.add(DistillTextRange(section.start, section.end))
                }
            }
            return ranges
        }

        /** Returns ordered, non-overlapping, non-empty ranges by normalizing and merging touching/overlapping spans. */
        fun normalizeRanges(ranges: List<DistillTextRange>): List<DistillTextRange> {
            if (ranges.isEmpty()) return emptyList()
            val valid = ranges.mapNotNull { r ->
                val s = minOf(r.start, r.end).coerceAtLeast(0)
                val e = maxOf(r.start, r.end).coerceAtLeast(0)
                if (e > s) DistillTextRange(s, e) else null
            }
            if (valid.isEmpty()) return emptyList()
            val sorted = valid.sortedWith(compareBy<DistillTextRange> { it.start }.thenBy { it.end })
            val merged = ArrayList<DistillTextRange>(sorted.size)
            for (range in sorted) {
                val last = merged.lastOrNull()
                if (last != null && range.start <= last.end) {
                    merged[merged.lastIndex] = DistillTextRange(last.start, maxOf(last.end, range.end))
                } else {
                    merged.add(range)
                }
            }
            return merged
        }

        /**
         * Intersection of [ranges] and [allowed]. Result is strictly ordered, non-overlapping, and non-empty,
         * never bridging across excluded or unselected gaps.
         */
        fun intersectRanges(
            ranges: List<DistillTextRange>,
            allowed: List<DistillTextRange>,
        ): List<DistillTextRange> {
            val left = normalizeRanges(ranges)
            val right = normalizeRanges(allowed)
            if (left.isEmpty() || right.isEmpty()) return emptyList()
            val result = ArrayList<DistillTextRange>()
            var i = 0
            var j = 0
            while (i < left.size && j < right.size) {
                val a = left[i]
                val b = right[j]
                val start = maxOf(a.start, b.start)
                val end = minOf(a.end, b.end)
                if (start < end) {
                    result.add(DistillTextRange(start, end))
                }
                if (a.end <= b.end) i++ else j++
            }
            return result
        }

        /**
         * Removes [excluded] from [ranges]. Result is strictly ordered, non-overlapping, and non-empty,
         * without bridging exclusion gaps.
         */
        fun subtractRanges(
            ranges: List<DistillTextRange>,
            excluded: List<DistillTextRange>,
        ): List<DistillTextRange> {
            val base = normalizeRanges(ranges)
            if (base.isEmpty()) return emptyList()
            val cuts = normalizeRanges(excluded)
            if (cuts.isEmpty()) return base
            val result = ArrayList<DistillTextRange>(base.size)
            var j = 0
            for (range in base) {
                var cursor = range.start
                while (j < cuts.size && cuts[j].end <= cursor) j++
                while (j < cuts.size && cuts[j].start < range.end) {
                    val cut = cuts[j]
                    if (cut.start > cursor) {
                        result.add(DistillTextRange(cursor, cut.start))
                    }
                    cursor = maxOf(cursor, cut.end)
                    if (cursor >= range.end) break
                    if (cut.end <= range.end) j++ else break
                }
                if (cursor < range.end) {
                    result.add(DistillTextRange(cursor, range.end))
                }
            }
            return result
        }

        internal fun allowedRangesOnFile(
            store: DistillMaterialStore,
            textFile: String,
            sections: List<DistillMaterialSection>,
            excluded: List<DistillTextRange>,
            charLength: Int,
        ): List<DistillTextRange> {
            val selected = selectedRanges(sections)
            if (selected.isEmpty() || charLength <= 0) return emptyList()
            return store.withSurrogateSnapper(textFile) { snap ->
                val snappedSelected = snapIncludedRanges(selected, charLength, snap)
                val snappedExcluded = snapExcludedRanges(excluded, charLength, snap)
                subtractRanges(snappedSelected, snappedExcluded)
            }
        }

        internal fun effectiveRangesOnFile(
            store: DistillMaterialStore,
            textFile: String,
            allowed: List<DistillTextRange>,
            sampling: DistillSampling,
            charLength: Int,
        ): List<DistillTextRange> = when (sampling.mode.trim().lowercase().ifEmpty { DistillSampling.MODE_FULL }) {
            DistillSampling.MODE_FULL -> allowed
            DistillSampling.MODE_UNIFORM,
            DistillSampling.MODE_RANDOM,
            DistillSampling.MODE_MANUAL,
            -> snapAndIntersectOnFile(store, textFile, sampling.ranges, allowed, charLength)
            else -> allowed
        }

        private fun snapIncludedRanges(
            ranges: List<DistillTextRange>,
            charLength: Int,
            snapOffset: (offset: Int, biasForward: Boolean) -> Int,
        ): List<DistillTextRange> {
            val clamped = clampRanges(ranges, charLength)
            if (clamped.isEmpty()) return emptyList()
            return normalizeRanges(
                clamped.mapNotNull { range ->
                    val s = snapOffset(range.start, true).coerceIn(0, charLength)
                    val e = snapOffset(range.end, false).coerceIn(0, charLength)
                    if (e > s) DistillTextRange(s, e) else null
                },
            )
        }

        private fun snapExcludedRanges(
            ranges: List<DistillTextRange>,
            charLength: Int,
            snapOffset: (offset: Int, biasForward: Boolean) -> Int,
        ): List<DistillTextRange> {
            val clamped = clampRanges(ranges, charLength)
            if (clamped.isEmpty()) return emptyList()
            return normalizeRanges(
                clamped.mapNotNull { range ->
                    val s = snapOffset(range.start, false).coerceIn(0, charLength)
                    val e = snapOffset(range.end, true).coerceIn(0, charLength)
                    if (e > s) DistillTextRange(s, e) else null
                },
            )
        }

        private fun snapAndIntersectOnFile(
            store: DistillMaterialStore,
            textFile: String,
            ranges: List<DistillTextRange>,
            allowed: List<DistillTextRange>,
            charLength: Int,
        ): List<DistillTextRange> {
            if (ranges.isEmpty() || allowed.isEmpty() || charLength <= 0) return emptyList()
            return store.withSurrogateSnapper(textFile) { snap ->
                val snappedRanges = snapIncludedRanges(ranges, charLength, snap)
                val snappedAllowed = snapIncludedRanges(allowed, charLength, snap)
                intersectRanges(snappedRanges, snappedAllowed)
            }
        }

        private fun clampRanges(ranges: List<DistillTextRange>, maxLength: Int): List<DistillTextRange> {
            if (ranges.isEmpty() || maxLength <= 0) return emptyList()
            return normalizeRanges(
                ranges.mapNotNull { r ->
                    val s = minOf(r.start, r.end).coerceIn(0, maxLength)
                    val e = maxOf(r.start, r.end).coerceIn(s, maxLength)
                    if (e > s) DistillTextRange(s, e) else null
                },
            )
        }

        /**
         * Maps [allowed] into a contiguous virtual coordinate space `[0, total)`, draws uniform or
         * deterministic-seeded random windows, projects each window back onto real coordinates (splitting
         * cleanly across unselected/excluded gaps), snaps surrogate boundaries, and deduplicates overlaps.
         */
        private fun generateSamplingRanges(
            allowed: List<DistillTextRange>,
            mode: String,
            count: Int,
            length: Int,
            seed: Long,
            snapOffset: (offset: Int, biasForward: Boolean) -> Int,
        ): List<DistillTextRange> {
            val snappedAllowed = normalizeRanges(
                normalizeRanges(allowed).mapNotNull { seg ->
                    val s = snapOffset(seg.start, true).coerceIn(seg.start, seg.end)
                    val e = snapOffset(seg.end, false).coerceIn(seg.start, seg.end)
                    if (e > s) DistillTextRange(s, e) else null
                },
            )
            val total = snappedAllowed.sumOf { it.length }
            if (total <= 0 || count <= 0 || length <= 0) return emptyList()
            if (length >= total) return snappedAllowed

            val virtualWindows = when (mode) {
                DistillSampling.MODE_UNIFORM -> {
                    val step = total.toDouble() / count
                    (0 until count).map { i ->
                        val center = ((i + 0.5) * step).toLong()
                        var vStart = (center - length / 2L).coerceIn(0L, (total - 1).toLong()).toInt()
                        val vEnd = (vStart.toLong() + length).coerceAtMost(total.toLong()).toInt()
                        if (vEnd - vStart < length) vStart = (vEnd - length).coerceAtLeast(0)
                        DistillTextRange(vStart, vEnd)
                    }
                }
                DistillSampling.MODE_RANDOM -> {
                    val rng = Random(seed)
                    val maxStart = total - length
                    val preferDisjoint = count.toLong() * length.toLong() * 2L <= total.toLong()
                    val picked = ArrayList<DistillTextRange>(count)
                    repeat(count) {
                        var chosen: DistillTextRange? = null
                        val attempts = if (preferDisjoint) RANDOM_NON_OVERLAP_ATTEMPTS else 1
                        for (attempt in 0 until attempts) {
                            val vStart = rng.nextInt(0, maxStart + 1)
                            val candidate = DistillTextRange(vStart, vStart + length)
                            chosen = candidate
                            if (!preferDisjoint || picked.none { it.start < candidate.end && candidate.start < it.end }) {
                                break
                            }
                        }
                        chosen?.let { picked.add(it) }
                    }
                    picked
                }
                else -> return snappedAllowed
            }

            val mergedVirtual = normalizeRanges(virtualWindows)
            val projected = ArrayList<DistillTextRange>(mergedVirtual.size)
            for (win in mergedVirtual) {
                var acc = 0
                for (seg in snappedAllowed) {
                    val segVStart = acc
                    val segVEnd = acc + seg.length
                    val ovStart = maxOf(win.start, segVStart)
                    val ovEnd = minOf(win.end, segVEnd)
                    if (ovStart < ovEnd) {
                        val rawStart = seg.start + (ovStart - segVStart)
                        val rawEnd = seg.start + (ovEnd - segVStart)
                        val snappedStart = snapOffset(rawStart, true).coerceIn(seg.start, seg.end)
                        val snappedEnd = snapOffset(rawEnd, false).coerceIn(seg.start, seg.end)
                        if (snappedEnd > snappedStart) {
                            projected.add(DistillTextRange(snappedStart, snappedEnd))
                        }
                    }
                    acc = segVEnd
                    if (acc >= win.end) break
                }
            }
            return intersectRanges(projected, snappedAllowed)
        }
    }
}
