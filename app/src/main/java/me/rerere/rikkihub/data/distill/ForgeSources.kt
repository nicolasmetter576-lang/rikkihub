package me.rerere.rikkihub.data.distill

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.utils.JsonInstant

/**
 * Resolves Forge input sources, templates, and verifiable authorized evidence passages while
 * strictly enforcing reading-scope authorization (active materials, chapter selection, exclusions,
 * ordinary sampling, AI-selection read ∩ final intersection, revision checks, job provenance, and
 * physical file availability).
 */
internal class ForgeSources(
    private val repository: DistillRepository,
    private val database: AppDatabase,
    private val templateLoader: DistillTemplateLoader,
    private val materialStore: DistillMaterialStore,
) {
    private val dao: DistillDao get() = database.distillDao()

    @Serializable
    private data class JobBasisProjection(
        val materialMode: String = DistillSelectionService.MODE_COMBINED,
        val selectionWorkId: String? = null,
        val scopeMode: DistillExtractScopeMode = DistillExtractScopeMode.FULL,
        val selection: DistillTextSelection? = null,
        val sourceId: String? = null,
        val sourceVersion: Long = 0L,
        val sourceSha256: String = "",
    )

    private data class MaterialEvidencePlan(
        val sourceIndex: Int,
        val materialId: String,
        val title: String,
        val textFile: String?,
        val sections: List<DistillMaterialSection>,
        val blockId: String,
        val ranges: List<DistillTextRange>,
        val unavailableCode: String? = null,
        val unavailableStatus: Int = 404,
    )

    private data class JobMaterialRangesOutcome(
        val blockId: String,
        val ranges: List<DistillTextRange>,
        val unavailableCode: String? = null,
        val unavailableStatus: Int = 404,
    )

    private data class PastedJobSource(
        val text: String,
        val range: DistillTextRange,
        val label: String,
        val revision: Long,
        val sourceId: String?,
    )

    /**
     * Resolves [source] into a [ForgeStyle] snapshot:
     * - For `kind == "style"`: keeps the complete main draft (including unselected and disabled
     *   blocks with original order, formatting, and metadata) in [ForgeStyle.blocks], while
     *   [ForgeStyle.rendered] contains ONLY the authorized enabled/selected blocks and verified
     *   [ForgeSource.ranges] spans.
     * - For non-style kinds (`prose`, `prompt`, `text`): returns a single local block with
     *   `block.id == kind`, containing ONLY the authorized text.
     */
    suspend fun resolve(source: ForgeSource): ForgeStyle = withContext(Dispatchers.IO) {
        val kind = normalizeKind(source)
        when (kind) {
            KIND_STYLE -> resolveStyleSource(source)
            KIND_PROSE, KIND_PROMPT, KIND_TEXT -> resolveNonStyleSource(kind, source)
            else -> throw ForgeFailure(ERR_INVALID_SOURCE_KIND, 400)
        }
    }

    /** Resolves a built-in or active user [DistillTemplate] by [id], defaulting to config/brief. */
    suspend fun template(id: String?): DistillTemplate = repository.withReadSnapshot {
        resolveTemplateInTx(id)
    }

    /**
     * Extracts verifiable, actually-authorized source passages for [source] (e.g. `find_evidence`).
     * Never returns unselected chapters, excluded spans, inactive materials, unsampled text, unread
     * AI-selection candidates, or current live text when no verified extraction job source exists.
     */
    suspend fun evidence(source: ForgeSource): List<ForgeEvidence> = withContext(Dispatchers.IO) {
        val kind = normalizeKind(source)
        when (kind) {
            KIND_STYLE -> collectStyleEvidence(source)
            KIND_PROSE, KIND_PROMPT, KIND_TEXT -> collectNonStyleEvidence(kind, source)
            else -> throw ForgeFailure(ERR_INVALID_SOURCE_KIND, 400)
        }
    }

    // ---- Style source resolution ----

    private suspend fun resolveStyleSource(source: ForgeSource): ForgeStyle {
        val requestedVersionId = source.versionId?.trim()?.takeIf { it.isNotEmpty() }
        val requestedCandidateId = source.candidateId?.trim()?.takeIf { it.isNotEmpty() }
        if (requestedVersionId != null && requestedCandidateId != null) {
            throw ForgeFailure(ERR_INVALID_SOURCE, 400)
        }

        return repository.withReadSnapshot {
            val defaultFormat = DistillEntityCodec.decodeConfigEntity(
                dao.getConfig(DistillRepository.DEFAULT_CONFIG_KEY),
            ).defaultOutputFormat

            val styleId = resolveStyleIdInTx(
                explicitStyleId = source.styleId.trim(),
                versionId = requestedVersionId,
                candidateId = requestedCandidateId,
            )
            val styleRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null }
                ?: throw ForgeFailure(DistillErrorCodes.STYLE_NOT_FOUND, 404)

            if (requestedVersionId == null && requestedCandidateId == null &&
                source.revision > 0L && styleRow.revision != source.revision
            ) {
                throw ForgeFailure(DistillErrorCodes.STYLE_REVISION_CONFLICT, 409)
            }

            val liveBlocks = loadStyleBlocksInTx(styleRow.id)
            val styleTemplateSnapshot = loadTemplateBlobInTx(styleRow.templateSnapshotBlobId)
            val styleFormat = DistillEntityCodec.decodeOutputFormat(styleRow.outputFormatJson)

            val resolvedName: String
            val fullBlocks: List<DistillBlock>
            val resolvedTemplate: DistillTemplate
            val resolvedFormat: DistillOutputFormat
            val resolvedVersionId: String?
            val resolvedRevision: Long
            var versionRow: DistillVersionEntity? = null
            var candidateRow: DistillCandidateEntity? = null

            when {
                requestedVersionId != null -> {
                    val verRow = dao.getVersion(requestedVersionId)?.takeIf { it.styleId == styleRow.id }
                        ?: throw ForgeFailure(ERR_VERSION_NOT_FOUND, 404)
                    val snap = DistillEntityCodec.decodeVersionSnapshotJson(
                        DistillChunkCodec.readBlob(dao, verRow.payloadBlobId),
                    ) ?: throw ForgeFailure(ERR_VERSION_NOT_FOUND, 404)
                    versionRow = verRow
                    fullBlocks = snap.blocks.sortedBy { it.orderIndex }
                    resolvedName = source.name.trim().ifEmpty { snap.name.ifBlank { styleRow.name } }
                    resolvedFormat = snap.outputFormat
                        ?: snap.templateSnapshot?.outputFormat
                        ?: styleFormat
                        ?: styleTemplateSnapshot?.outputFormat
                        ?: defaultFormat
                    resolvedTemplate = snap.templateSnapshot
                        ?: styleTemplateSnapshot?.takeIf { it.id == (snap.templateId ?: styleRow.templateId) }
                        ?: resolveTemplateInTx(snap.templateId ?: styleRow.templateId)
                    resolvedVersionId = verRow.id
                    resolvedRevision = styleRow.revision
                }

                requestedCandidateId != null -> {
                    val candRow = dao.getCandidate(requestedCandidateId)?.takeIf { it.styleId == styleRow.id }
                        ?: throw ForgeFailure(DistillAdjustmentErrorCodes.CANDIDATE_NOT_FOUND, 404)
                    val candidate = loadCandidateInTx(candRow)
                    if (candidate.status == DistillCandidateStatus.DISCARDED) {
                        throw ForgeFailure(DistillAdjustmentErrorCodes.CANDIDATE_NOT_FOUND, 404)
                    }
                    if (source.revision > 0L &&
                        candidate.revision != source.revision &&
                        styleRow.revision != source.revision
                    ) {
                        throw ForgeFailure(DistillAdjustmentErrorCodes.CANDIDATE_REVISION_CONFLICT, 409)
                    }
                    candidateRow = candRow
                    fullBlocks = overlayCandidateBlocks(candidate, liveBlocks)
                    resolvedName = source.name.trim().ifEmpty { styleRow.name }
                    resolvedFormat = candidate.baseOutputFormat
                        ?: styleFormat
                        ?: candidate.templateSnapshot?.outputFormat
                        ?: styleTemplateSnapshot?.outputFormat
                        ?: defaultFormat
                    resolvedTemplate = candidate.templateSnapshot
                        ?: styleTemplateSnapshot
                        ?: resolveTemplateInTx(styleRow.templateId)
                    resolvedVersionId = null
                    resolvedRevision = candidate.revision
                }

                else -> {
                    fullBlocks = liveBlocks
                    resolvedName = source.name.trim().ifEmpty { styleRow.name }
                    resolvedFormat = styleFormat
                        ?: styleTemplateSnapshot?.outputFormat
                        ?: defaultFormat
                    resolvedTemplate = styleTemplateSnapshot
                        ?: resolveTemplateInTx(styleRow.templateId)
                    resolvedVersionId = null
                    resolvedRevision = styleRow.revision
                }
            }

            source.jobId?.trim()?.takeIf { it.isNotEmpty() }?.let { explicitJobId ->
                validateExplicitJobLinkInTx(
                    styleId = styleRow.id,
                    explicitJobId = explicitJobId,
                    versionRow = versionRow,
                    candidateRow = candidateRow,
                    requireUsableStatus = false,
                )
            }

            val blocksById = fullBlocks.associateBy { it.id }
            val selectedIds = source.blockIds?.let { requested ->
                if (requested.isEmpty()) throw ForgeFailure(DistillErrorCodes.NO_TARGET_BLOCKS, 400)
                for (id in requested) {
                    if (id !in blocksById) throw ForgeFailure(ERR_BLOCK_NOT_FOUND, 404)
                }
                requested.toSet()
            }

            val enabledSelected = fullBlocks.filter { block ->
                block.enabled && (selectedIds == null || block.id in selectedIds)
            }
            val enabledById = enabledSelected.associateBy { it.id }
            val validatedRanges = if (source.ranges.isNotEmpty()) {
                for (span in source.ranges) {
                    if (span.blockId !in blocksById) throw ForgeFailure(ERR_BLOCK_NOT_FOUND, 404)
                    if (span.blockId !in enabledById) throw ForgeFailure(ERR_RANGE_UNAUTHORIZED, 400)
                }
                validateStyleRanges(enabledById, source.ranges)
            } else {
                emptyMap()
            }

            val authorizedInputs: List<DistillFormatBlockInput> = if (source.ranges.isEmpty()) {
                enabledSelected.map { it.toFormatInput() }
            } else {
                enabledSelected.mapNotNull { block ->
                    val spans = validatedRanges[block.id] ?: return@mapNotNull null
                    val sliced = spans.joinToString("\n\n") { block.content.substring(it.start, it.end) }
                    block.copy(content = sliced).toFormatInput()
                }
            }

            val rendered = DistillFormatRenderer.renderAssistantPreview(
                blocks = authorizedInputs,
                outputFormat = resolvedFormat,
                includeDisabled = false,
                includeEmpty = false,
            ).combinedText

            ForgeStyle(
                name = resolvedName,
                blocks = fullBlocks,
                template = resolvedTemplate,
                format = resolvedFormat,
                styleId = styleRow.id,
                versionId = resolvedVersionId,
                revision = resolvedRevision,
                rendered = rendered,
            )
        }
    }

    // ---- Non-style source resolution (prose / prompt / text) ----

    private suspend fun resolveNonStyleSource(kind: String, source: ForgeSource): ForgeStyle {
        val materialId = source.materialId?.trim()?.takeIf { it.isNotEmpty() }
        if (materialId != null) {
            return resolveDbMaterialSource(kind, source, materialId)
        }

        if (source.text.isNotEmpty()) {
            if (source.text.isBlank()) throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
            val effectiveText = if (source.ranges.isNotEmpty()) {
                val normalized = validateTextRanges(source.text, source.ranges)
                normalized.joinToString("\n\n") { source.text.substring(it.start, it.end) }
            } else {
                source.text
            }
            if (effectiveText.isBlank()) throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
            val title = source.name.trim().ifEmpty { defaultLocalBlockTitle(kind) }
            // Keep source.text in the local block so downstream span-offset validators
            // (ForgeReviewSupport / ForgeCreation) resolve source.ranges accurately;
            // rendered strictly carries only the authorized sliced text.
            return buildLocalForgeStyle(
                kind = kind,
                title = title,
                content = source.text,
                rendered = effectiveText,
                revision = source.revision,
            )
        }

        val styleId = source.styleId.trim()
        val jobId = source.jobId?.trim()?.takeIf { it.isNotEmpty() }
        if (kind == KIND_PROSE && styleId.isNotEmpty() && jobId != null) {
            return resolvePastedJobProse(kind, source, styleId, jobId)
        }

        throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
    }

    private suspend fun resolveDbMaterialSource(
        kind: String,
        source: ForgeSource,
        materialId: String,
    ): ForgeStyle {
        val jobId = source.jobId?.trim()?.takeIf { it.isNotEmpty() }
        val (title, revision, textFile, rangesToRead) = repository.withReadSnapshot {
            val material = loadActiveDbMaterialForReadInTx(
                materialId = materialId,
                expectedStyleId = source.styleId.trim(),
                expectedRevision = source.revision,
                jobId = jobId,
            )
            val authorized = computeAuthorizedRangesForMaterialInTx(
                material = material,
                jobId = jobId,
                targetBlockIds = source.blockIds?.toSet().orEmpty(),
            )
            if (authorized.isEmpty()) throw ForgeFailure(DistillErrorCodes.EMPTY_SELECTION, 400)

            val finalRanges = if (source.ranges.isNotEmpty()) {
                val requested = validateAndNormalizeFileRanges(material.textFile, material.charLength, source.ranges)
                if (DistillMaterialService.subtractRanges(requested, authorized).isNotEmpty()) {
                    throw ForgeFailure(ERR_RANGE_UNAUTHORIZED, 400)
                }
                DistillMaterialService.intersectRanges(requested, authorized)
            } else {
                authorized
            }
            if (finalRanges.isEmpty()) throw ForgeFailure(DistillErrorCodes.EMPTY_SELECTION, 400)

            Quad(
                source.name.trim().ifEmpty { material.title.ifBlank { defaultLocalBlockTitle(kind) } },
                material.revision,
                material.textFile,
                finalRanges,
            )
        }

        if (source.ranges.isNotEmpty()) {
            verifyFileSpanQuotes(textFile, source.ranges)
        }
        val slices = materialStore.readText(textFile, rangesToRead)
            ?: throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
        for (i in rangesToRead.indices) {
            if (slices[i].length != rangesToRead[i].length) {
                throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
            }
        }
        val joined = slices.joinToString("\n\n") { it.trim('\n') }
        if (joined.isBlank()) throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
        return buildLocalForgeStyle(kind, title, joined, revision)
    }

    private suspend fun resolvePastedJobProse(
        kind: String,
        source: ForgeSource,
        styleId: String,
        jobId: String,
    ): ForgeStyle = repository.withReadSnapshot {
        val styleRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null }
            ?: throw ForgeFailure(DistillErrorCodes.STYLE_NOT_FOUND, 404)
        val job = validateExplicitJobLinkInTx(
            styleId = styleRow.id,
            explicitJobId = jobId,
            versionRow = null,
            candidateRow = null,
            requireUsableStatus = true,
        )
        if (dao.listJobSources(job.id).isNotEmpty() || job.sourceBlobId.isNullOrBlank()) {
            throw ForgeFailure(ERR_JOB_SOURCE_NOT_FOUND, 404)
        }
        val jobBasis = loadJobBasisInTx(job.id)
        val pasted = loadJobPastedSourceInTx(styleRow, job, jobBasis, source.revision)
            ?: throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)

        val effectiveRanges = if (source.ranges.isNotEmpty()) {
            val requested = validateTextRanges(pasted.text, source.ranges)
            if (DistillMaterialService.subtractRanges(requested, listOf(pasted.range)).isNotEmpty()) {
                throw ForgeFailure(ERR_RANGE_UNAUTHORIZED, 400)
            }
            DistillMaterialService.intersectRanges(requested, listOf(pasted.range))
        } else {
            listOf(pasted.range)
        }
        val text = effectiveRanges.joinToString("\n\n") { pasted.text.substring(it.start, it.end) }
        if (text.isBlank()) throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
        val title = source.name.trim().ifEmpty { pasted.label.ifBlank { defaultLocalBlockTitle(kind) } }
        buildLocalForgeStyle(kind, title, text, pasted.revision)
    }

    // ---- Verifiable authorized evidence extraction ----

    private suspend fun collectNonStyleEvidence(
        kind: String,
        source: ForgeSource,
    ): List<ForgeEvidence> {
        val materialId = source.materialId?.trim()?.takeIf { it.isNotEmpty() }
        val targetBlockId = source.blockIds?.singleOrNull()?.takeIf { it.isNotBlank() } ?: kind
        if (materialId != null) {
            val jobId = source.jobId?.trim()?.takeIf { it.isNotEmpty() }
            val plan = repository.withReadSnapshot {
                val material = loadActiveDbMaterialForReadInTx(
                    materialId = materialId,
                    expectedStyleId = source.styleId.trim(),
                    expectedRevision = source.revision,
                    jobId = jobId,
                )
                val sections = dao.listMaterialSections(material.id).map { it.section }
                val authorized = computeAuthorizedRangesForMaterialInTx(
                    material = material,
                    jobId = jobId,
                    targetBlockIds = source.blockIds?.toSet().orEmpty(),
                )
                val finalRanges = if (source.ranges.isNotEmpty()) {
                    val requested = validateAndNormalizeFileRanges(material.textFile, material.charLength, source.ranges)
                    if (DistillMaterialService.subtractRanges(requested, authorized).isNotEmpty()) {
                        throw ForgeFailure(ERR_RANGE_UNAUTHORIZED, 400)
                    }
                    DistillMaterialService.intersectRanges(requested, authorized)
                } else {
                    authorized
                }
                if (finalRanges.isEmpty()) {
                    throw ForgeFailure(DistillErrorCodes.EMPTY_SELECTION, 400)
                }
                MaterialEvidencePlan(
                    sourceIndex = 1,
                    materialId = material.id,
                    title = material.title,
                    textFile = material.textFile,
                    sections = sections,
                    blockId = targetBlockId,
                    ranges = finalRanges,
                )
            }
            return materializeEvidencePlans(
                plans = listOf(plan),
                requestedSpansByMaterial = if (source.ranges.isEmpty()) emptyMap() else mapOf(materialId to source.ranges),
            )
        }

        if (source.text.isNotBlank()) {
            val ranges = if (source.ranges.isNotEmpty()) {
                validateTextRanges(source.text, source.ranges)
            } else {
                listOf(DistillTextRange(0, source.text.length))
            }
            val title = source.name.trim().ifEmpty { defaultLocalBlockTitle(kind) }
            val segments = sliceTextToEvidenceSegments(
                text = source.text,
                ranges = ranges,
                sourceIndex = 1,
                blockId = targetBlockId,
                sampleLabel = title,
            )
            if (segments.isEmpty()) throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
            return segments
        }

        val styleId = source.styleId.trim()
        val jobId = source.jobId?.trim()?.takeIf { it.isNotEmpty() }
        if (kind == KIND_PROSE && styleId.isNotEmpty() && jobId != null) {
            val pastedPlan = repository.withReadSnapshot {
                val styleRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null }
                    ?: throw ForgeFailure(DistillErrorCodes.STYLE_NOT_FOUND, 404)
                val job = validateExplicitJobLinkInTx(
                    styleId = styleRow.id,
                    explicitJobId = jobId,
                    versionRow = null,
                    candidateRow = null,
                    requireUsableStatus = true,
                )
                if (dao.listJobSources(job.id).isNotEmpty() || job.sourceBlobId.isNullOrBlank()) {
                    throw ForgeFailure(ERR_JOB_SOURCE_NOT_FOUND, 404)
                }
                val jobBasis = loadJobBasisInTx(job.id)
                val pasted = loadJobPastedSourceInTx(styleRow, job, jobBasis, source.revision)
                    ?: throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
                val effectiveRanges = if (source.ranges.isNotEmpty()) {
                    val requested = validateTextRanges(pasted.text, source.ranges)
                    if (DistillMaterialService.subtractRanges(requested, listOf(pasted.range)).isNotEmpty()) {
                        throw ForgeFailure(ERR_RANGE_UNAUTHORIZED, 400)
                    }
                    DistillMaterialService.intersectRanges(requested, listOf(pasted.range))
                } else {
                    listOf(pasted.range)
                }
                StyleEvidenceTxPlan.Pasted(
                    text = pasted.text,
                    ranges = effectiveRanges,
                    blockId = targetBlockId,
                    title = source.name.trim().ifEmpty { pasted.label.ifBlank { styleRow.name } },
                )
            }
            val segments = sliceTextToEvidenceSegments(
                text = pastedPlan.text,
                ranges = pastedPlan.ranges,
                sourceIndex = 1,
                blockId = pastedPlan.blockId,
                sampleLabel = pastedPlan.title,
            )
            if (segments.isEmpty()) throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
            return segments
        }

        throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
    }

    private suspend fun collectStyleEvidence(source: ForgeSource): List<ForgeEvidence> {
        val explicitVersionId = source.versionId?.trim()?.takeIf { it.isNotEmpty() }
        val explicitCandidateId = source.candidateId?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitVersionId != null && explicitCandidateId != null) {
            throw ForgeFailure(ERR_INVALID_SOURCE, 400)
        }
        val explicitJobId = source.jobId?.trim()?.takeIf { it.isNotEmpty() }
        val explicitMaterialId = source.materialId?.trim()?.takeIf { it.isNotEmpty() }

        val result = repository.withReadSnapshot {
            val styleId = resolveStyleIdInTx(
                explicitStyleId = source.styleId.trim(),
                versionId = explicitVersionId,
                candidateId = explicitCandidateId,
            )
            val styleRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null }
                ?: throw ForgeFailure(DistillErrorCodes.STYLE_NOT_FOUND, 404)

            val versionRow: DistillVersionEntity?
            val candidateRow: DistillCandidateEntity?
            val styleBlockIds: Set<String>
            when {
                explicitVersionId != null -> {
                    val ver = dao.getVersion(explicitVersionId)?.takeIf { it.styleId == styleRow.id }
                        ?: throw ForgeFailure(ERR_VERSION_NOT_FOUND, 404)
                    val snap = DistillEntityCodec.decodeVersionSnapshotJson(
                        DistillChunkCodec.readBlob(dao, ver.payloadBlobId),
                    ) ?: throw ForgeFailure(ERR_VERSION_NOT_FOUND, 404)
                    versionRow = ver
                    candidateRow = null
                    styleBlockIds = snap.blocks.mapTo(HashSet()) { it.id }
                }

                explicitCandidateId != null -> {
                    val candRow = dao.getCandidate(explicitCandidateId)?.takeIf { it.styleId == styleRow.id }
                        ?: throw ForgeFailure(DistillAdjustmentErrorCodes.CANDIDATE_NOT_FOUND, 404)
                    val candidate = loadCandidateInTx(candRow)
                    if (candidate.status == DistillCandidateStatus.DISCARDED) {
                        throw ForgeFailure(DistillAdjustmentErrorCodes.CANDIDATE_NOT_FOUND, 404)
                    }
                    if (source.revision > 0L &&
                        candidate.revision != source.revision &&
                        styleRow.revision != source.revision
                    ) {
                        throw ForgeFailure(DistillAdjustmentErrorCodes.CANDIDATE_REVISION_CONFLICT, 409)
                    }
                    versionRow = null
                    candidateRow = candRow
                    val liveBlocks = loadStyleBlocksInTx(styleRow.id)
                    styleBlockIds = overlayCandidateBlocks(candidate, liveBlocks).mapTo(HashSet()) { it.id }
                }

                else -> {
                    if (explicitJobId == null && source.revision > 0L && styleRow.revision != source.revision) {
                        throw ForgeFailure(DistillErrorCodes.STYLE_REVISION_CONFLICT, 409)
                    }
                    versionRow = null
                    candidateRow = null
                    styleBlockIds = dao.listBlocks(styleRow.id).mapTo(HashSet()) { it.id }
                }
            }

            val explicitBlockIds = source.blockIds?.let { requested ->
                if (requested.isEmpty()) throw ForgeFailure(DistillErrorCodes.NO_TARGET_BLOCKS, 400)
                for (id in requested) {
                    if (id !in styleBlockIds) throw ForgeFailure(ERR_BLOCK_NOT_FOUND, 404)
                }
                requested.toSet()
            }
            // On kind == "style", ForgeSpan entries whose blockId is a style block identify which
            // style rules the user selected (NOT book file offsets); spans whose blockId is a
            // materialId explicitly narrow that material's UTF-16 reading range.
            val styleSpanBlockIds = source.ranges
                .mapNotNull { span -> span.blockId.takeIf { it in styleBlockIds } }
                .toSet()
            val materialSpansById = source.ranges
                .filter { it.blockId !in styleBlockIds }
                .groupBy { it.blockId }
            val targetBlockIds = explicitBlockIds ?: styleSpanBlockIds

            val job: DistillJobEntity = when {
                explicitJobId != null -> validateExplicitJobLinkInTx(
                    styleId = styleRow.id,
                    explicitJobId = explicitJobId,
                    versionRow = versionRow,
                    candidateRow = candidateRow,
                    requireUsableStatus = true,
                )

                versionRow != null -> {
                    val linkedJobId = versionRow.sourceJobId?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
                    dao.getJob(linkedJobId)
                        ?.takeIf { it.styleId == styleRow.id && isUsableJobStatus(it) }
                        ?: throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
                }

                candidateRow != null -> {
                    val linkedJobId = candidateRow.jobId?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
                    dao.getJob(linkedJobId)
                        ?.takeIf { it.styleId == styleRow.id && isUsableJobStatus(it) }
                        ?: throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
                }

                else -> findLatestUsableJobInTx(styleRow.id)
                    ?: throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
            }

            val jobBasis = loadJobBasisInTx(job.id)
            val jobSources = dao.listJobSources(job.id)
            val jobBatches = dao.listBatches(job.id)

            when {
                jobSources.isNotEmpty() -> {
                    val jobSourcesById = jobSources.associateBy { it.materialId }
                    val candidateMaterialIds = if (explicitMaterialId != null) {
                        if (explicitMaterialId !in jobSourcesById) {
                            throw ForgeFailure(ERR_JOB_SOURCE_NOT_FOUND, 404)
                        }
                        listOf(explicitMaterialId)
                    } else {
                        val isAssigned = jobBasis?.materialMode == DistillSelectionService.MODE_ASSIGNED
                        jobSources.filter { js ->
                            if (targetBlockIds.isEmpty()) {
                                true
                            } else {
                                val assigned = DistillEntityCodec.decodeStringList(js.blockIdsJson)
                                val perBlock = DistillEntityCodec.decodeBlockRangesMap(js.blockRangesJson)
                                when {
                                    isAssigned -> assigned.any { it in targetBlockIds }
                                    perBlock.isNotEmpty() -> perBlock.keys.any { it in targetBlockIds }
                                    assigned.isNotEmpty() -> assigned.any { it in targetBlockIds }
                                    else -> true
                                }
                            }
                        }.map { it.materialId }
                    }

                    if (candidateMaterialIds.isEmpty()) {
                        return@withReadSnapshot StyleEvidenceTxPlan.Empty(
                            ForgeFailure(DistillErrorCodes.EMPTY_SELECTION, 400),
                        )
                    }

                    val candidateMaterialIdSet = candidateMaterialIds.toSet()
                    for (spanTargetId in materialSpansById.keys) {
                        if (spanTargetId !in candidateMaterialIdSet) {
                            throw ForgeFailure(ERR_BLOCK_NOT_FOUND, 404)
                        }
                    }

                    val selectionWorkId = jobBasis?.selectionWorkId?.trim()?.takeIf { it.isNotEmpty() }
                    val selectionCheckpoint = selectionWorkId?.let { loadConfirmedSelectionInTx(it, styleRow.id) }

                    val plans = candidateMaterialIds.mapIndexed { idx, matId ->
                        planStyleMaterialEvidenceInTx(
                            sourceIndex = idx + 1,
                            materialId = matId,
                            styleId = styleRow.id,
                            job = job,
                            jobSource = jobSourcesById.getValue(matId),
                            jobBasis = jobBasis,
                            jobBatches = jobBatches,
                            selectionWorkId = selectionWorkId,
                            selectionCheckpoint = selectionCheckpoint,
                            targetBlockIds = targetBlockIds,
                            requestedSpans = materialSpansById[matId].orEmpty(),
                        )
                    }
                    StyleEvidenceTxPlan.Materials(plans, materialSpansById)
                }

                !job.sourceBlobId.isNullOrBlank() -> {
                    if (explicitMaterialId != null) {
                        throw ForgeFailure(ERR_JOB_SOURCE_NOT_FOUND, 404)
                    }
                    val pasted = loadJobPastedSourceInTx(styleRow, job, jobBasis, expectedRevision = 0L)
                        ?: return@withReadSnapshot StyleEvidenceTxPlan.Empty(
                            ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404),
                        )
                    val allowedTargets = buildSet {
                        add(KIND_PROSE)
                        add(KIND_TEXT)
                        pasted.sourceId?.takeIf { it.isNotBlank() }?.let(::add)
                    }
                    for (spanTargetId in materialSpansById.keys) {
                        if (spanTargetId !in allowedTargets) {
                            throw ForgeFailure(ERR_BLOCK_NOT_FOUND, 404)
                        }
                    }
                    val pastedSpans = materialSpansById.values.flatten()
                    val effectiveRanges = if (pastedSpans.isNotEmpty()) {
                        val requested = validateTextRanges(pasted.text, pastedSpans)
                        if (DistillMaterialService.subtractRanges(requested, listOf(pasted.range)).isNotEmpty()) {
                            throw ForgeFailure(ERR_RANGE_UNAUTHORIZED, 400)
                        }
                        DistillMaterialService.intersectRanges(requested, listOf(pasted.range))
                    } else {
                        listOf(pasted.range)
                    }
                    val blockId = targetBlockIds.singleOrNull() ?: KIND_PROSE
                    StyleEvidenceTxPlan.Pasted(
                        text = pasted.text,
                        ranges = effectiveRanges,
                        blockId = blockId,
                        title = pasted.label.ifBlank { styleRow.name },
                    )
                }

                else -> StyleEvidenceTxPlan.Empty(ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404))
            }
        }

        return when (result) {
            is StyleEvidenceTxPlan.Empty -> throw result.failure
            is StyleEvidenceTxPlan.Pasted -> {
                val items = sliceTextToEvidenceSegments(
                    text = result.text,
                    ranges = result.ranges,
                    sourceIndex = 1,
                    blockId = result.blockId,
                    sampleLabel = result.title,
                )
                if (items.isEmpty()) throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
                items
            }
            is StyleEvidenceTxPlan.Materials -> materializeEvidencePlans(
                plans = result.plans,
                requestedSpansByMaterial = result.spansByMaterial,
            )
        }
    }

    private sealed interface StyleEvidenceTxPlan {
        data class Materials(
            val plans: List<MaterialEvidencePlan>,
            val spansByMaterial: Map<String, List<ForgeSpan>>,
        ) : StyleEvidenceTxPlan

        data class Pasted(
            val text: String,
            val ranges: List<DistillTextRange>,
            val blockId: String,
            val title: String,
        ) : StyleEvidenceTxPlan

        data class Empty(val failure: ForgeFailure) : StyleEvidenceTxPlan
    }

    private suspend fun planStyleMaterialEvidenceInTx(
        sourceIndex: Int,
        materialId: String,
        styleId: String,
        job: DistillJobEntity,
        jobSource: DistillJobSourceEntity,
        jobBasis: JobBasisProjection?,
        jobBatches: List<DistillBatchEntity>,
        selectionWorkId: String?,
        selectionCheckpoint: DistillSelectionCheckpoint?,
        targetBlockIds: Set<String>,
        requestedSpans: List<ForgeSpan>,
    ): MaterialEvidencePlan {
        val live = dao.getMaterial(materialId)?.takeIf { it.styleId == styleId }
        if (live == null) {
            return MaterialEvidencePlan(
                sourceIndex = sourceIndex,
                materialId = materialId,
                title = dao.getDeletedMaterial(materialId)?.title ?: jobSource.title,
                textFile = null,
                sections = emptyList(),
                blockId = materialId,
                ranges = emptyList(),
                unavailableCode = DistillAdjustmentErrorCodes.SOURCE_DELETED,
                unavailableStatus = 404,
            )
        }

        val liveSections = dao.listMaterialSections(live.id).map { it.section }
        if (live.rangesNeedReview) {
            return unavailablePlan(sourceIndex, live, liveSections, DistillErrorCodes.RANGES_NEED_REVIEW, 409)
        }
        if (jobSource.materialRevision != live.revision || jobSource.textFile != live.textFile || !live.active) {
            return unavailablePlan(sourceIndex, live, liveSections, DistillErrorCodes.SOURCE_MISMATCH, 409)
        }
        if (!isMaterialFileReadable(live.textFile, live.charLength)) {
            return unavailablePlan(sourceIndex, live, liveSections, DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
        }

        val outcome = resolveJobMaterialRangesInTx(
            material = live,
            sections = liveSections,
            job = job,
            jobSource = jobSource,
            jobBasis = jobBasis,
            jobBatches = jobBatches,
            selectionWorkId = selectionWorkId,
            selectionCheckpoint = selectionCheckpoint,
            targetBlockIds = targetBlockIds,
        )
        if (outcome.unavailableCode != null) {
            return unavailablePlan(sourceIndex, live, liveSections, outcome.unavailableCode, outcome.unavailableStatus)
        }

        val finalRanges = if (requestedSpans.isNotEmpty()) {
            val requested = validateAndNormalizeFileRanges(live.textFile, live.charLength, requestedSpans)
            if (DistillMaterialService.subtractRanges(requested, outcome.ranges).isNotEmpty()) {
                throw ForgeFailure(ERR_RANGE_UNAUTHORIZED, 400)
            }
            DistillMaterialService.intersectRanges(requested, outcome.ranges)
        } else {
            outcome.ranges
        }
        if (finalRanges.isEmpty()) {
            return unavailablePlan(sourceIndex, live, liveSections, DistillErrorCodes.EMPTY_SELECTION, 400)
        }

        return MaterialEvidencePlan(
            sourceIndex = sourceIndex,
            materialId = live.id,
            title = live.title,
            textFile = live.textFile,
            sections = liveSections,
            blockId = outcome.blockId,
            ranges = finalRanges,
        )
    }

    private fun unavailablePlan(
        sourceIndex: Int,
        material: DistillMaterialEntity,
        sections: List<DistillMaterialSection>,
        code: String,
        status: Int,
    ): MaterialEvidencePlan = MaterialEvidencePlan(
        sourceIndex = sourceIndex,
        materialId = material.id,
        title = material.title,
        textFile = material.textFile,
        sections = sections,
        blockId = material.id,
        ranges = emptyList(),
        unavailableCode = code,
        unavailableStatus = status,
    )

    private fun materializeEvidencePlans(
        plans: List<MaterialEvidencePlan>,
        requestedSpansByMaterial: Map<String, List<ForgeSpan>>,
    ): List<ForgeEvidence> {
        val output = ArrayList<ForgeEvidence>()
        var firstFailure: ForgeFailure? = null

        fun recordFailure(code: String, status: Int, requiredByExplicitSpan: Boolean) {
            val failure = ForgeFailure(code, status)
            if (requiredByExplicitSpan) throw failure
            if (firstFailure == null) firstFailure = failure
        }

        for (plan in plans) {
            val matSpans = requestedSpansByMaterial[plan.materialId].orEmpty()
            if (plan.unavailableCode != null) {
                recordFailure(plan.unavailableCode, plan.unavailableStatus, matSpans.isNotEmpty())
                continue
            }

            val textFile = plan.textFile
            if (textFile.isNullOrBlank() || materialStore.resolve(textFile) == null) {
                recordFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404, matSpans.isNotEmpty())
                continue
            }

            if (matSpans.isNotEmpty()) {
                verifyFileSpanQuotes(textFile, matSpans)
            }

            output.addAll(
                readEvidenceSegmentsFromFile(
                    textFile = textFile,
                    sourceIndex = plan.sourceIndex,
                    blockId = plan.blockId,
                    title = plan.title,
                    sections = plan.sections,
                    ranges = plan.ranges,
                ),
            )
        }

        if (output.isNotEmpty()) return output
        throw firstFailure ?: ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
    }

    // ---- Authorization & range helpers ----

    private suspend fun loadActiveDbMaterialForReadInTx(
        materialId: String,
        expectedStyleId: String,
        expectedRevision: Long,
        jobId: String?,
    ): DistillMaterialEntity {
        val material = dao.getMaterial(materialId) ?: run {
            val code = if (dao.getDeletedMaterial(materialId) != null) {
                DistillAdjustmentErrorCodes.SOURCE_DELETED
            } else {
                ERR_MATERIAL_NOT_FOUND
            }
            throw ForgeFailure(code, 404)
        }
        if (dao.getStyle(material.styleId)?.takeIf { it.deletedAt == null } == null) {
            throw ForgeFailure(DistillAdjustmentErrorCodes.SOURCE_DELETED, 404)
        }
        if (expectedStyleId.isNotEmpty() && material.styleId != expectedStyleId) {
            throw ForgeFailure(ERR_MATERIAL_STYLE_MISMATCH, 400)
        }
        if (expectedRevision > 0L && material.revision != expectedRevision) {
            throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
        }
        if (material.rangesNeedReview) {
            throw ForgeFailure(DistillErrorCodes.RANGES_NEED_REVIEW, 409)
        }
        if (jobId == null && !material.active) {
            throw ForgeFailure(DistillErrorCodes.EMPTY_SELECTION, 400)
        }
        if (!isMaterialFileReadable(material.textFile, material.charLength)) {
            throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
        }
        return material
    }

    private suspend fun computeAuthorizedRangesForMaterialInTx(
        material: DistillMaterialEntity,
        jobId: String?,
        targetBlockIds: Set<String>,
    ): List<DistillTextRange> {
        val sections = dao.listMaterialSections(material.id).map { it.section }
        if (jobId != null) {
            val job = validateExplicitJobLinkInTx(
                styleId = material.styleId,
                explicitJobId = jobId,
                versionRow = null,
                candidateRow = null,
                requireUsableStatus = true,
            )
            val jobSource = dao.getJobSource(job.id, material.id)
                ?: throw ForgeFailure(ERR_JOB_SOURCE_NOT_FOUND, 404)
            if (jobSource.materialRevision != material.revision ||
                jobSource.textFile != material.textFile ||
                !material.active
            ) {
                throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
            }
            val basis = loadJobBasisInTx(job.id)
            val batches = dao.listBatches(job.id)
            val selectionWorkId = basis?.selectionWorkId?.trim()?.takeIf { it.isNotEmpty() }
            val selectionCheckpoint = selectionWorkId?.let { loadConfirmedSelectionInTx(it, material.styleId) }
            val outcome = resolveJobMaterialRangesInTx(
                material = material,
                sections = sections,
                job = job,
                jobSource = jobSource,
                jobBasis = basis,
                jobBatches = batches,
                selectionWorkId = selectionWorkId,
                selectionCheckpoint = selectionCheckpoint,
                targetBlockIds = targetBlockIds,
            )
            if (outcome.unavailableCode != null) {
                throw ForgeFailure(outcome.unavailableCode, outcome.unavailableStatus)
            }
            return outcome.ranges
        }

        val excluded = DistillEntityCodec.decodeTextRanges(material.excludedJson)
        val sampling = DistillEntityCodec.decodeSampling(material.samplingJson)
        val allowed = DistillMaterialService.allowedRangesOnFile(
            store = materialStore,
            textFile = material.textFile,
            sections = sections,
            excluded = excluded,
            charLength = material.charLength,
        )
        if (allowed.isEmpty()) return emptyList()
        return DistillMaterialService.effectiveRangesOnFile(
            store = materialStore,
            textFile = material.textFile,
            allowed = allowed,
            sampling = sampling,
            charLength = material.charLength,
        )
    }

    private fun resolveJobMaterialRangesInTx(
        material: DistillMaterialEntity,
        sections: List<DistillMaterialSection>,
        job: DistillJobEntity,
        jobSource: DistillJobSourceEntity,
        jobBasis: JobBasisProjection?,
        jobBatches: List<DistillBatchEntity>,
        selectionWorkId: String?,
        selectionCheckpoint: DistillSelectionCheckpoint?,
        targetBlockIds: Set<String>,
    ): JobMaterialRangesOutcome {
        val liveExcluded = DistillEntityCodec.decodeTextRanges(material.excludedJson)
        val liveSampling = DistillEntityCodec.decodeSampling(material.samplingJson)
        val liveAllowed = DistillMaterialService.allowedRangesOnFile(
            store = materialStore,
            textFile = material.textFile,
            sections = sections,
            excluded = liveExcluded,
            charLength = material.charLength,
        )
        val defaultBlockId = targetBlockIds.singleOrNull()
            ?: DistillEntityCodec.decodeStringList(jobSource.blockIdsJson).singleOrNull()
            ?: material.id
        if (liveAllowed.isEmpty()) {
            return JobMaterialRangesOutcome(defaultBlockId, emptyList())
        }

        val jobBlockMap = DistillEntityCodec.decodeBlockRangesMap(jobSource.blockRangesJson)
        val perBlockPairs: List<Pair<String, List<DistillTextRange>>>

        if (selectionWorkId != null) {
            if (selectionCheckpoint == null) {
                return JobMaterialRangesOutcome(
                    blockId = defaultBlockId,
                    ranges = emptyList(),
                    unavailableCode = DistillErrorCodes.SELECTION_WORK_INVALID,
                    unavailableStatus = 409,
                )
            }
            val frozen = selectionCheckpoint.sources.firstOrNull { it.materialId == material.id }
                ?: return JobMaterialRangesOutcome(
                    blockId = defaultBlockId,
                    ranges = emptyList(),
                    unavailableCode = DistillErrorCodes.SELECTION_WORK_INVALID,
                    unavailableStatus = 409,
                )
            if (frozen.revision != material.revision || frozen.textFile != material.textFile) {
                return JobMaterialRangesOutcome(
                    blockId = defaultBlockId,
                    ranges = emptyList(),
                    unavailableCode = DistillErrorCodes.SOURCE_MISMATCH,
                    unavailableStatus = 409,
                )
            }
            val aiBlockRanges = computeAiSelectionIntersection(
                checkpoint = selectionCheckpoint,
                frozen = frozen,
                targetBlockIds = targetBlockIds,
                jobBlockIds = jobBlockMap.keys,
                fallbackBlockId = defaultBlockId,
            )
            // AI selection uses its own authorization and never mixes with ordinary sampling.
            val jobBound = computeJobMaterialBound(
                job = job,
                jobSource = jobSource,
                jobBatches = jobBatches,
                materialId = material.id,
                textFile = material.textFile,
                applyJobSampling = false,
            )
            perBlockPairs = aiBlockRanges.mapNotNull { (bid, ranges) ->
                var clipped = DistillMaterialService.intersectRanges(ranges, liveAllowed)
                clipped = DistillMaterialService.intersectRanges(clipped, jobBound)
                if (jobBlockMap.isNotEmpty()) {
                    val perBlockBound = jobBlockMap[bid] ?: return@mapNotNull null
                    clipped = DistillMaterialService.intersectRanges(clipped, perBlockBound)
                }
                if (clipped.isEmpty()) null else bid to clipped
            }
        } else {
            val isAssigned = jobBasis?.materialMode == DistillSelectionService.MODE_ASSIGNED
            val assignedIds = DistillEntityCodec.decodeStringList(jobSource.blockIdsJson)
            if (isAssigned && targetBlockIds.isNotEmpty() && assignedIds.none { it in targetBlockIds }) {
                perBlockPairs = emptyList()
            } else {
                val jobBound = computeJobMaterialBound(
                    job = job,
                    jobSource = jobSource,
                    jobBatches = jobBatches,
                    materialId = material.id,
                    textFile = material.textFile,
                    applyJobSampling = true,
                )
                val rawPairs: List<Pair<String, List<DistillTextRange>>> = if (jobBlockMap.isNotEmpty()) {
                    val entries = if (targetBlockIds.isEmpty()) {
                        jobBlockMap.entries.toList()
                    } else {
                        jobBlockMap.entries.filter { it.key in targetBlockIds }
                    }
                    entries.map { it.key to it.value }
                } else {
                    listOf(defaultBlockId to jobBound)
                }
                perBlockPairs = rawPairs.mapNotNull { (bid, raw) ->
                    var clipped = DistillMaterialService.intersectRanges(raw, liveAllowed)
                    clipped = DistillMaterialService.intersectRanges(clipped, jobBound)
                    if (normalizeSamplingMode(liveSampling.mode) != DistillSampling.MODE_FULL) {
                        clipped = DistillMaterialService.intersectRanges(clipped, liveSampling.ranges)
                    }
                    if (clipped.isEmpty()) null else bid to clipped
                }
            }
        }

        val unionRanges = DistillMaterialService.normalizeRanges(perBlockPairs.flatMap { it.second })
        val resolvedBlockId = perBlockPairs.singleOrNull()?.first ?: defaultBlockId
        return JobMaterialRangesOutcome(resolvedBlockId, unionRanges)
    }

    /**
     * Computes the strict intersection of actual AI-selection reading records (`readRecords`,
     * excluding `UNREAD`) and confirmed `finalRanges`, scrubbed against [frozen] `allowed` and all
     * work exclusions, preserving per-block boundaries in both assigned and combined modes.
     */
    private fun computeAiSelectionIntersection(
        checkpoint: DistillSelectionCheckpoint,
        frozen: DistillSelectionFrozenSource,
        targetBlockIds: Set<String>,
        jobBlockIds: Set<String>,
        fallbackBlockId: String,
    ): List<Pair<String, List<DistillTextRange>>> {
        val materialId = frozen.materialId
        val isAssigned = checkpoint.materialMode == DistillSelectionService.MODE_ASSIGNED
        val expectedBlockIds = checkpoint.frozenJobParams.expectedBlocks.mapTo(LinkedHashSet()) { it.blockId }

        if (isAssigned) {
            val assignedSet = (if (expectedBlockIds.isEmpty()) frozen.blockIds else frozen.blockIds.filter { it in expectedBlockIds })
                .toCollection(LinkedHashSet())
            if (assignedSet.isEmpty()) return emptyList()
            val blocksToCheck = if (targetBlockIds.isEmpty()) assignedSet else assignedSet.intersect(targetBlockIds)
            val result = ArrayList<Pair<String, List<DistillTextRange>>>(blocksToCheck.size)
            for (bid in blocksToCheck) {
                val finalRaw = checkpoint.finalRanges
                    .filter { it.materialId == materialId && it.blockId == bid }
                    .flatMap { it.ranges }
                val readRaw = checkpoint.readRecords
                    .filter {
                        it.materialId == materialId &&
                            it.blockId == bid &&
                            it.verification != DistillSelectionReadVerification.UNREAD
                    }
                    .flatMap { it.ranges }
                val finalClamped = DistillSelectionProtocol.clampToAuthorized(finalRaw, frozen, checkpoint.exclusions)
                val readClamped = DistillSelectionProtocol.clampToAuthorized(readRaw, frozen, checkpoint.exclusions)
                val intersected = DistillMaterialService.intersectRanges(readClamped, finalClamped)
                if (intersected.isNotEmpty()) {
                    result.add(bid to intersected)
                }
            }
            return result
        }

        // Combined mode: entries with blockId == null apply to all blocks; specific blockIds apply
        // only to their own block, preventing read records of one block from intersecting another.
        val candidateBlockIds = LinkedHashSet<String>().apply {
            if (targetBlockIds.isNotEmpty()) {
                addAll(targetBlockIds)
            } else {
                addAll(jobBlockIds)
                addAll(expectedBlockIds)
                checkpoint.finalRanges
                    .filter { it.materialId == materialId }
                    .mapNotNullTo(this) { it.blockId }
            }
        }

        if (candidateBlockIds.isNotEmpty()) {
            val result = ArrayList<Pair<String, List<DistillTextRange>>>(candidateBlockIds.size)
            for (bid in candidateBlockIds) {
                val finalRaw = checkpoint.finalRanges
                    .filter { it.materialId == materialId && (it.blockId == null || it.blockId == bid) }
                    .flatMap { it.ranges }
                val readRaw = checkpoint.readRecords
                    .filter {
                        it.materialId == materialId &&
                            it.verification != DistillSelectionReadVerification.UNREAD &&
                            (it.blockId == null || it.blockId == bid)
                    }
                    .flatMap { it.ranges }
                val finalClamped = DistillSelectionProtocol.clampToAuthorized(finalRaw, frozen, checkpoint.exclusions)
                val readClamped = DistillSelectionProtocol.clampToAuthorized(readRaw, frozen, checkpoint.exclusions)
                val intersected = DistillMaterialService.intersectRanges(readClamped, finalClamped)
                if (intersected.isNotEmpty()) {
                    result.add(bid to intersected)
                }
            }
            return result
        }

        val finalRaw = checkpoint.finalRanges
            .filter { it.materialId == materialId && it.blockId == null }
            .flatMap { it.ranges }
        val readRaw = checkpoint.readRecords
            .filter {
                it.materialId == materialId &&
                    it.blockId == null &&
                    it.verification != DistillSelectionReadVerification.UNREAD
            }
            .flatMap { it.ranges }
        val finalClamped = DistillSelectionProtocol.clampToAuthorized(finalRaw, frozen, checkpoint.exclusions)
        val readClamped = DistillSelectionProtocol.clampToAuthorized(readRaw, frozen, checkpoint.exclusions)
        val intersected = DistillMaterialService.intersectRanges(readClamped, finalClamped)
        return if (intersected.isEmpty()) emptyList() else listOf(fallbackBlockId to intersected)
    }

    private fun computeJobMaterialBound(
        job: DistillJobEntity,
        jobSource: DistillJobSourceEntity,
        jobBatches: List<DistillBatchEntity>,
        materialId: String,
        textFile: String,
        applyJobSampling: Boolean,
    ): List<DistillTextRange> {
        val ranges = DistillEntityCodec.decodeTextRanges(jobSource.rangesJson)
        val allowed = DistillEntityCodec.decodeTextRanges(jobSource.allowedRangesJson)
        var bound = if (allowed.isNotEmpty()) {
            DistillMaterialService.intersectRanges(ranges, allowed)
        } else {
            DistillMaterialService.normalizeRanges(ranges)
        }
        if (applyJobSampling) {
            val jobSampling = DistillEntityCodec.decodeSampling(jobSource.samplingJson)
            if (normalizeSamplingMode(jobSampling.mode) != DistillSampling.MODE_FULL) {
                bound = DistillMaterialService.intersectRanges(bound, jobSampling.ranges)
            }
        }
        val doneBatches = completedBatchRangesForMaterial(job, jobBatches, materialId, textFile)
        if (doneBatches != null) {
            bound = DistillMaterialService.intersectRanges(bound, doneBatches)
        }
        return bound
    }

    /**
     * Returns the union of completed (`DONE`) level-0 batch ranges for [materialId], `null` when
     * a confirmed single-shot job had no level-0 batches for this material, or an empty list when
     * an uncompleted single-shot job has no confirmed reading.
     */
    private fun completedBatchRangesForMaterial(
        job: DistillJobEntity,
        batches: List<DistillBatchEntity>,
        materialId: String,
        textFile: String,
    ): List<DistillTextRange>? {
        val level0 = batches.filter { batch ->
            if (batch.level != 0) return@filter false
            val parsed = DistillBatchPromptKey.parse(batch.promptKey)
            parsed.materialId == materialId || (parsed.materialId == null && batch.textFile == textFile)
        }
        if (level0.isEmpty()) {
            return if (isUsableJobStatus(job)) null else emptyList()
        }
        val doneRanges = level0
            .filter { it.batchStatus == DistillBatchStatus.DONE }
            .flatMap { it.toPlan().ranges }
        return DistillMaterialService.normalizeRanges(doneRanges)
    }

    // ---- File & text slicing with strict UTF-16 anchor fidelity ----

    private fun readEvidenceSegmentsFromFile(
        textFile: String,
        sourceIndex: Int,
        blockId: String,
        title: String,
        sections: List<DistillMaterialSection>,
        ranges: List<DistillTextRange>,
    ): List<ForgeEvidence> {
        val result = ArrayList<ForgeEvidence>()
        val clippedSlices: List<Pair<DistillTextRange, String>> = if (sections.isNotEmpty()) {
            DistillBatching.clipSectionsToRanges(sections, ranges).map { sec ->
                DistillTextRange(sec.start, sec.end) to DistillBatching.label(sec)
            }
        } else {
            ranges.map { it to "" }
        }

        for ((sliceRange, chapterLabel) in clippedSlices) {
            var cursor = sliceRange.start
            while (cursor < sliceRange.end) {
                val rawWindowEnd = minOf(cursor + FILE_READ_WINDOW_CHARS, sliceRange.end)
                val windowEnd = if (rawWindowEnd < sliceRange.end) {
                    val snapped = materialStore.snapSurrogateOffset(textFile, rawWindowEnd, biasForward = false)
                    if (snapped > cursor) snapped else rawWindowEnd
                } else {
                    rawWindowEnd
                }
                val windowText = materialStore.readText(textFile, listOf(DistillTextRange(cursor, windowEnd)))
                    ?.singleOrNull()
                    ?: throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
                if (windowText.length != windowEnd - cursor) {
                    throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
                }
                val sampleLabel = formatSourceHint(title, chapterLabel)
                appendTextSegments(
                    target = result,
                    text = windowText,
                    baseOffset = cursor,
                    sourceIndex = sourceIndex,
                    blockId = blockId,
                    sampleLabel = sampleLabel,
                )
                cursor = windowEnd
            }
        }
        return result
    }

    private fun sliceTextToEvidenceSegments(
        text: String,
        ranges: List<DistillTextRange>,
        sourceIndex: Int,
        blockId: String,
        sampleLabel: String,
    ): List<ForgeEvidence> {
        val result = ArrayList<ForgeEvidence>()
        for (range in DistillMaterialService.normalizeRanges(ranges)) {
            val s = range.start.coerceIn(0, text.length)
            val e = range.end.coerceIn(s, text.length)
            if (e <= s) continue
            appendTextSegments(
                target = result,
                text = text.substring(s, e),
                baseOffset = s,
                sourceIndex = sourceIndex,
                blockId = blockId,
                sampleLabel = sampleLabel,
            )
        }
        return result
    }

    private fun appendTextSegments(
        target: MutableList<ForgeEvidence>,
        text: String,
        baseOffset: Int,
        sourceIndex: Int,
        blockId: String,
        sampleLabel: String,
    ) {
        if (text.isBlank()) return
        var offset = 0
        while (offset < text.length) {
            val remaining = text.length - offset
            val end = if (remaining <= EVIDENCE_SEGMENT_MAX_CHARS) {
                text.length
            } else {
                findCleanSplitOffset(text, offset, offset + EVIDENCE_SEGMENT_MAX_CHARS)
            }
            val piece = text.substring(offset, end)
            if (piece.isNotBlank()) {
                target.add(
                    ForgeEvidence(
                        source = sourceIndex,
                        blockId = blockId,
                        quote = piece,
                        start = baseOffset + offset,
                        end = baseOffset + end,
                        sample = sampleLabel,
                    ),
                )
            }
            offset = end
        }
    }

    private fun findCleanSplitOffset(text: String, start: Int, maxEnd: Int): Int {
        val limit = DistillEditing.snapSurrogateOffset(text, maxEnd.coerceIn(start, text.length), biasForward = false)
        if (limit <= start) return minOf(start + 2, text.length)
        val minCut = start + ((limit - start) / 2)
        // Prefer paragraph boundary, then sentence boundary, then snapped limit.
        val paraIdx = text.lastIndexOf('\n', limit - 1)
        if (paraIdx >= minCut) return paraIdx + 1
        for (i in (limit - 1) downTo minCut) {
            if (text[i] in SENTENCE_ENDS) {
                return DistillEditing.snapSurrogateOffset(text, i + 1, biasForward = true)
                    .coerceAtMost(text.length)
            }
        }
        return limit
    }

    // ---- Validation helpers ----

    private fun isMaterialFileReadable(textFile: String, expectedCharLength: Int): Boolean {
        val file = materialStore.resolve(textFile) ?: return false
        if (expectedCharLength <= 0) return true
        return file.length() >= expectedCharLength.toLong() * Char.SIZE_BYTES
    }

    private fun validateStyleRanges(
        blocksById: Map<String, DistillBlock>,
        spans: List<ForgeSpan>,
    ): Map<String, List<DistillTextRange>> {
        val grouped = LinkedHashMap<String, MutableList<DistillTextRange>>()
        for (span in spans) {
            val block = blocksById[span.blockId] ?: throw ForgeFailure(ERR_RANGE_UNAUTHORIZED, 400)
            validateSpanAgainstText(block.content, span)
            grouped.getOrPut(block.id) { ArrayList() }.add(DistillTextRange(span.start, span.end))
        }
        return grouped.mapValues { (_, list) -> DistillMaterialService.normalizeRanges(list) }
    }

    private fun validateTextRanges(text: String, spans: List<ForgeSpan>): List<DistillTextRange> {
        val raw = ArrayList<DistillTextRange>(spans.size)
        for (span in spans) {
            validateSpanAgainstText(text, span)
            raw.add(DistillTextRange(span.start, span.end))
        }
        return DistillMaterialService.normalizeRanges(raw)
    }

    private fun validateSpanAgainstText(text: String, span: ForgeSpan) {
        if (span.start < 0 || span.end <= span.start || span.end > text.length) {
            throw ForgeFailure(ERR_INVALID_RANGE, 400)
        }
        if (isSurrogateSplit(text, span.start) || isSurrogateSplit(text, span.end)) {
            throw ForgeFailure(ERR_INVALID_RANGE, 400)
        }
        if (span.quote.isNotEmpty() && text.substring(span.start, span.end) != span.quote) {
            throw ForgeFailure(ERR_RANGE_MISMATCH, 409)
        }
    }

    private fun validateAndNormalizeFileRanges(
        textFile: String,
        charLength: Int,
        spans: List<ForgeSpan>,
    ): List<DistillTextRange> {
        if (!isMaterialFileReadable(textFile, charLength)) {
            throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
        }
        val raw = ArrayList<DistillTextRange>(spans.size)
        for (span in spans) {
            if (span.start < 0 || span.end <= span.start || span.end > charLength) {
                throw ForgeFailure(ERR_INVALID_RANGE, 400)
            }
            raw.add(DistillTextRange(span.start, span.end))
        }
        materialStore.withSurrogateSnapper(textFile) { snap ->
            for (range in raw) {
                if (snap(range.start, false) != range.start || snap(range.end, false) != range.end) {
                    throw ForgeFailure(ERR_INVALID_RANGE, 400)
                }
            }
        }
        return DistillMaterialService.normalizeRanges(raw)
    }

    private fun verifyFileSpanQuotes(textFile: String, spans: List<ForgeSpan>) {
        val quoted = spans.filter { it.quote.isNotEmpty() }
        if (quoted.isEmpty()) return
        val actual = materialStore.readText(textFile, quoted.map { DistillTextRange(it.start, it.end) })
            ?: throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
        for (i in quoted.indices) {
            if (actual[i] != quoted[i].quote) {
                throw ForgeFailure(ERR_RANGE_MISMATCH, 409)
            }
        }
    }

    private fun isSurrogateSplit(text: CharSequence, offset: Int): Boolean =
        offset in 1 until text.length &&
            text[offset - 1].isHighSurrogate() &&
            text[offset].isLowSurrogate()

    // ---- Database snapshot loading helpers ----

    private suspend fun resolveTemplateInTx(id: String?): DistillTemplate {
        val config = DistillEntityCodec.decodeConfigEntity(dao.getConfig(DistillRepository.DEFAULT_CONFIG_KEY))
        val requestedId = id?.trim()?.takeIf { it.isNotEmpty() }
            ?: config.defaultTemplateId.takeIf { it.isNotBlank() }
        val builtIns = templateLoader.loadBuiltIns()
        val resolved = when {
            requestedId == null -> builtIns.brief
            builtIns.findById(requestedId) != null -> builtIns.findById(requestedId)!!
            else -> {
                val userRow = dao.getUserTemplate(requestedId)?.takeIf { it.deletedAt == null }
                val userTemplate = userRow?.let { loadTemplateBlobInTx(it.payloadBlobId) }
                userTemplate ?: builtIns.brief
            }
        }
        return if (resolved.builtIn) resolved.copy(outputFormat = config.defaultOutputFormat) else resolved
    }

    private suspend fun resolveStyleIdInTx(
        explicitStyleId: String,
        versionId: String?,
        candidateId: String?,
    ): String {
        if (explicitStyleId.isNotEmpty()) return explicitStyleId
        if (versionId != null) {
            return dao.getVersion(versionId)?.styleId
                ?: throw ForgeFailure(ERR_VERSION_NOT_FOUND, 404)
        }
        if (candidateId != null) {
            return dao.getCandidate(candidateId)?.styleId
                ?: throw ForgeFailure(DistillAdjustmentErrorCodes.CANDIDATE_NOT_FOUND, 404)
        }
        throw ForgeFailure(DistillErrorCodes.STYLE_NOT_FOUND, 404)
    }

    private suspend fun validateExplicitJobLinkInTx(
        styleId: String,
        explicitJobId: String,
        versionRow: DistillVersionEntity?,
        candidateRow: DistillCandidateEntity?,
        requireUsableStatus: Boolean,
    ): DistillJobEntity {
        val job = dao.getJob(explicitJobId) ?: throw ForgeFailure(DistillErrorCodes.JOB_NOT_FOUND, 404)
        if (job.styleId != styleId) throw ForgeFailure(ERR_JOB_STYLE_MISMATCH, 400)
        if (versionRow != null) {
            val linked = versionRow.sourceJobId?.trim()?.takeIf { it.isNotEmpty() }
            if (linked != null && linked != job.id) {
                throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
            }
            if (linked == null && job.createdAt > versionRow.createdAt) {
                throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
            }
        }
        if (candidateRow != null) {
            val linked = candidateRow.jobId?.trim()?.takeIf { it.isNotEmpty() }
            if (linked != null && linked != job.id) {
                throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
            }
            if (linked == null && job.createdAt > candidateRow.createdAt) {
                throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
            }
        }
        if (requireUsableStatus && !isUsableJobStatus(job)) {
            throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
        }
        return job
    }

    private suspend fun loadStyleBlocksInTx(styleId: String): List<DistillBlock> =
        dao.listBlocks(styleId).map { row ->
            DistillBlock(
                id = row.id,
                key = row.blockKey,
                title = row.title,
                content = DistillChunkCodec.readBlob(dao, row.contentBlobId),
                enabled = row.enabled,
                orderIndex = row.orderIndex,
                formatOverride = DistillEntityCodec.decodeBlockFormatOverride(row.formatOverrideJson),
                origin = DistillEntityCodec.decodeBlockOrigin(row.originJson),
                revision = row.revision,
                updatedAt = row.updatedAt,
            )
        }

    private suspend fun loadTemplateBlobInTx(blobId: String?): DistillTemplate? {
        if (blobId.isNullOrBlank()) return null
        return DistillEntityCodec.decodeTemplateJson(DistillChunkCodec.readBlob(dao, blobId))
    }

    private suspend fun loadCandidateInTx(entity: DistillCandidateEntity): DistillCandidate {
        val rawText = DistillChunkCodec.readBlob(dao, entity.rawTextBlobId)
        val payload = DistillEntityCodec.decodeCandidatePayloadJson(
            DistillChunkCodec.readBlob(dao, entity.payloadBlobId),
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

    private fun overlayCandidateBlocks(
        candidate: DistillCandidate,
        liveBlocks: List<DistillBlock>,
    ): List<DistillBlock> {
        val baseBlocks = candidate.baseBlocks.ifEmpty { liveBlocks }
        val activeItems = candidate.items.filter { !it.discarded }
        val itemByTargetId = LinkedHashMap<String, DistillCandidateBlockItem>()
        for (item in activeItems) {
            val targetId = item.targetBlockId ?: continue
            val prev = itemByTargetId[targetId]
            if (prev == null || (prev.matchKind != DistillCandidateMatchKind.MATCHED &&
                    item.matchKind == DistillCandidateMatchKind.MATCHED)
            ) {
                itemByTargetId[targetId] = item
            }
        }
        val baseIds = baseBlocks.mapTo(HashSet()) { it.id }
        val merged = baseBlocks.mapIndexed { idx, base ->
            val matched = itemByTargetId[base.id]
            base.copy(
                content = matched?.content ?: base.content,
                orderIndex = idx,
            )
        }.toMutableList()
        for (item in activeItems) {
            if (item.targetBlockId != null && item.targetBlockId in baseIds) continue
            merged.add(
                DistillBlock(
                    id = item.targetBlockId ?: item.itemId,
                    key = item.key,
                    title = item.heading.ifBlank { item.key?.let(DistillBlockKey::defaultTitle).orEmpty() },
                    content = item.content,
                    enabled = true,
                    orderIndex = merged.size,
                    revision = 1L,
                ),
            )
        }
        return merged
    }

    private fun isUsableJobStatus(job: DistillJobEntity): Boolean {
        val status = DistillEntityCodec.parseJobStatus(job.status)
        return status == DistillJobStatus.COMPLETED || status == DistillJobStatus.PARTIAL
    }

    private suspend fun findLatestUsableJobInTx(styleId: String): DistillJobEntity? =
        dao.listJobsForStyle(styleId).firstOrNull(::isUsableJobStatus)

    private suspend fun loadJobBasisInTx(jobId: String): JobBasisProjection? {
        val op = dao.getOperation(distillJobBasisOperationId(jobId)) ?: return null
        if (op.domain != DISTILL_OP_DOMAIN_JOB || op.payloadBlobId.isBlank()) return null
        val raw = DistillChunkCodec.readBlob(dao, op.payloadBlobId)
        if (raw.isBlank()) return null
        return runCatching { JsonInstant.decodeFromString<JobBasisProjection>(raw) }.getOrNull()
    }

    private suspend fun loadConfirmedSelectionInTx(
        workId: String,
        styleId: String,
    ): DistillSelectionCheckpoint? {
        val row = dao.getWork(workId) ?: return null
        if (row.kind != DistillWorkKind.SELECTION || row.styleId != styleId) return null
        val raw = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
        if (raw.isBlank()) return null
        val checkpoint = runCatching {
            JsonInstant.decodeFromString<DistillSelectionCheckpoint>(raw)
        }.getOrNull() ?: return null
        if (checkpoint.workId != workId || checkpoint.styleId != styleId) return null
        if (!checkpoint.status.isConfirmedReadyForDistill) return null
        return checkpoint
    }

    /**
     * Reads strictly from a pure-pasted job's frozen [DistillJobEntity.sourceBlobId].
     * Never falls back to live `DistillSource` or full text when selection metadata is missing or corrupt.
     */
    private suspend fun loadJobPastedSourceInTx(
        styleRow: DistillStyleEntity,
        job: DistillJobEntity,
        jobBasis: JobBasisProjection?,
        expectedRevision: Long,
    ): PastedJobSource? {
        val blobId = job.sourceBlobId?.takeIf { it.isNotBlank() } ?: return null
        val text = DistillChunkCodec.readBlob(dao, blobId)
        if (text.isBlank()) return null

        val sourceVersion = job.sourceVersion.takeIf { it > 0L } ?: jobBasis?.sourceVersion ?: 0L
        if (expectedRevision > 0L && sourceVersion > 0L && sourceVersion != expectedRevision) {
            throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
        }
        if (jobBasis != null &&
            jobBasis.sourceSha256.isNotBlank() &&
            DistillEntityCodec.sha256Hex(text) != jobBasis.sourceSha256
        ) {
            throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
        }

        val decodedSel = jobBasis?.selection?.normalized()
            ?: DistillEntityCodec.decodeSelection(job.selectionJson)?.normalized()
        if (!job.selectionJson.isNullOrBlank() && decodedSel == null) {
            throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
        }
        val isSelectionScope = (jobBasis?.scopeMode == DistillExtractScopeMode.SELECTION) || decodedSel != null
        val range = if (isSelectionScope) {
            val sel = decodedSel ?: throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
            val expectedSourceId = job.sourceId?.takeIf { it.isNotBlank() } ?: jobBasis?.sourceId
            if (sel.sourceId.isNotBlank() && !expectedSourceId.isNullOrBlank() && sel.sourceId != expectedSourceId) {
                throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
            }
            if (sel.sourceVersion > 0L && sourceVersion > 0L && sel.sourceVersion != sourceVersion) {
                throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
            }
            if (sel.startOffset < 0 || sel.endOffset <= sel.startOffset || sel.endOffset > text.length) {
                throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
            }
            val start = DistillEditing.snapSurrogateOffset(text, sel.startOffset, biasForward = false)
            val end = DistillEditing.snapSurrogateOffset(text, sel.endOffset, biasForward = true)
            if (end <= start) throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 409)
            DistillTextRange(start, end)
        } else {
            DistillTextRange(0, text.length)
        }

        return PastedJobSource(
            text = text,
            range = range,
            label = styleRow.name,
            revision = sourceVersion,
            sourceId = job.sourceId?.takeIf { it.isNotBlank() } ?: jobBasis?.sourceId,
        )
    }

    // ---- Small pure helpers ----

    private fun normalizeKind(source: ForgeSource): String {
        val raw = source.kind.trim().lowercase()
        if (raw.isNotEmpty()) return raw
        return if (source.styleId.isNotBlank() || !source.versionId.isNullOrBlank() || !source.candidateId.isNullOrBlank()) {
            KIND_STYLE
        } else {
            ""
        }
    }

    private fun normalizeSamplingMode(mode: String?): String =
        mode?.trim()?.lowercase()?.ifEmpty { DistillSampling.MODE_FULL } ?: DistillSampling.MODE_FULL

    private fun defaultLocalBlockTitle(kind: String): String = when (kind) {
        KIND_PROSE -> "正文"
        KIND_PROMPT -> "提示词"
        KIND_TEXT -> "文本"
        else -> kind
    }

    private fun buildLocalForgeStyle(
        kind: String,
        title: String,
        content: String,
        revision: Long,
        rendered: String = content,
    ): ForgeStyle = ForgeStyle(
        name = title,
        blocks = listOf(
            DistillBlock(
                id = kind,
                key = null,
                title = title,
                content = content,
                enabled = true,
                orderIndex = 0,
            ),
        ),
        template = null,
        format = DistillOutputFormat(),
        styleId = null,
        versionId = null,
        revision = revision,
        rendered = rendered,
    )

    private fun formatSourceHint(title: String, detail: String): String {
        val wrapped = if (title.isNotBlank()) "《$title》" else ""
        return when {
            wrapped.isNotBlank() && detail.isNotBlank() -> "$wrapped · $detail"
            wrapped.isNotBlank() -> wrapped
            else -> detail
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    companion object {
        const val KIND_STYLE = "style"
        const val KIND_PROSE = "prose"
        const val KIND_PROMPT = "prompt"
        const val KIND_TEXT = "text"

        const val ERR_INVALID_SOURCE_KIND = "forge_invalid_source_kind"
        const val ERR_INVALID_SOURCE = "forge_invalid_source"
        const val ERR_VERSION_NOT_FOUND = "forge_version_not_found"
        const val ERR_BLOCK_NOT_FOUND = "forge_block_not_found"
        const val ERR_MATERIAL_NOT_FOUND = "forge_material_not_found"
        const val ERR_MATERIAL_STYLE_MISMATCH = "forge_material_style_mismatch"
        const val ERR_JOB_STYLE_MISMATCH = "forge_job_style_mismatch"
        const val ERR_JOB_SOURCE_NOT_FOUND = "forge_job_source_not_found"
        const val ERR_INVALID_RANGE = "forge_invalid_range"
        const val ERR_RANGE_UNAUTHORIZED = "forge_range_unauthorized"
        const val ERR_RANGE_MISMATCH = "forge_range_mismatch"

        private const val EVIDENCE_SEGMENT_MAX_CHARS = 4_000
        private const val FILE_READ_WINDOW_CHARS = 65_536
        private val SENTENCE_ENDS = "。！？!?…”」』.".toCharArray()
    }
}
