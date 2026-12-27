package me.rerere.rikkihub.data.distill

import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import java.security.MessageDigest
import kotlin.uuid.Uuid

internal const val DISTILL_DEFAULT_CONFIG_KEY = "default"
internal const val DISTILL_CHUNK_MAX_CHARS = 32_768
internal const val DISTILL_CHUNK_READ_PAGE_SIZE = 8
internal const val DISTILL_BLOCK_PREVIEW_MAX_CHARS = 240
internal const val DISTILL_MANUAL_ORDER_STEP = 1000L

internal const val DISTILL_OP_STYLE_CREATE = "style_create"
internal const val DISTILL_OP_STYLE_UPDATE = "style_update"
internal const val DISTILL_OP_STYLE_DELETE = "style_delete"
internal const val DISTILL_OP_STYLE_RESTORE = "style_restore"
internal const val DISTILL_OP_STYLE_DUPLICATE = "style_duplicate"
internal const val DISTILL_OP_STYLE_COMBINE = "style_combine"
internal const val DISTILL_OP_STYLE_REORDER = "style_reorder"
internal const val DISTILL_OP_VERSION_CREATE = "version_create"
internal const val DISTILL_OP_VERSION_RESTORE = "version_restore"
internal const val DISTILL_OP_STYLE_FINALIZE = "style_finalize"
internal const val DISTILL_OP_STYLE_UNDO_FINALIZE = "style_undo_finalize"
internal const val DISTILL_OP_CANDIDATE_ADOPT = "candidate_adopt"
internal const val DISTILL_OP_TEMPLATE_SAVE = "template_save"

/**
 * Shared chunked text storage helpers for [DistillRepository].
 *
 * Callers must invoke write/read/delete inside a Room transaction when pairing blob reads or
 * writes with entity rows so references and chunks always belong to the same SQLite snapshot.
 */
internal object DistillChunkCodec {
    suspend fun writeBlob(dao: DistillDao, text: String): String {
        if (text.isEmpty()) return ""
        val blobId = Uuid.random().toString()
        val chunks = ArrayList<DistillTextChunkEntity>((text.length / DISTILL_CHUNK_MAX_CHARS) + 1)
        var offset = 0
        var index = 0
        while (offset < text.length) {
            var end = minOf(offset + DISTILL_CHUNK_MAX_CHARS, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) {
                end -= 1
            }
            if (end <= offset) {
                end = minOf(offset + DISTILL_CHUNK_MAX_CHARS, text.length)
            }
            val piece = text.substring(offset, end)
            chunks.add(
                DistillTextChunkEntity(
                    blobId = blobId,
                    chunkIndex = index,
                    startOffset = offset,
                    charLength = piece.length,
                    content = piece,
                )
            )
            offset = end
            index++
        }
        dao.insertChunks(chunks)
        return blobId
    }

    suspend fun readBlob(dao: DistillDao, blobId: String?): String {
        if (blobId.isNullOrBlank()) return ""
        val builder = StringBuilder()
        var fromIndex = 0
        while (true) {
            val page = dao.readChunkPage(blobId, fromIndex, fromIndex + DISTILL_CHUNK_READ_PAGE_SIZE)
            if (page.isEmpty()) break
            for (chunk in page) {
                builder.append(chunk.content)
            }
            if (page.size < DISTILL_CHUNK_READ_PAGE_SIZE) break
            fromIndex += page.size
        }
        return builder.toString()
    }

    suspend fun readBlobSlice(
        dao: DistillDao,
        blobId: String?,
        startOffset: Int,
        endOffset: Int,
    ): String {
        if (blobId.isNullOrBlank()) return ""
        val start = minOf(startOffset, endOffset).coerceAtLeast(0)
        val end = maxOf(startOffset, endOffset).coerceAtLeast(start)
        if (start == end) return ""
        val builder = StringBuilder(end - start)
        if (end - start <= DISTILL_CHUNK_MAX_CHARS * DISTILL_CHUNK_READ_PAGE_SIZE) {
            val chunks = dao.readChunksInRange(blobId, start, end)
            for (chunk in chunks) {
                val localStart = (start - chunk.startOffset).coerceIn(0, chunk.content.length)
                val localEnd = (end - chunk.startOffset).coerceIn(localStart, chunk.content.length)
                if (localStart < localEnd) {
                    builder.append(chunk.content, localStart, localEnd)
                }
            }
            return builder.toString()
        }
        var fromIndex = start / DISTILL_CHUNK_MAX_CHARS
        var page = dao.readChunkPage(blobId, fromIndex, fromIndex + DISTILL_CHUNK_READ_PAGE_SIZE)
        if (fromIndex > 0 && (page.isEmpty() || page.first().startOffset > start)) {
            fromIndex = 0
            page = dao.readChunkPage(blobId, 0, DISTILL_CHUNK_READ_PAGE_SIZE)
        }
        while (page.isNotEmpty()) {
            for (chunk in page) {
                if (chunk.startOffset >= end) return builder.toString()
                if (chunk.startOffset + chunk.charLength <= start) continue
                val localStart = (start - chunk.startOffset).coerceIn(0, chunk.content.length)
                val localEnd = (end - chunk.startOffset).coerceIn(localStart, chunk.content.length)
                if (localStart < localEnd) {
                    builder.append(chunk.content, localStart, localEnd)
                }
            }
            if (page.size < DISTILL_CHUNK_READ_PAGE_SIZE) break
            fromIndex += page.size
            page = dao.readChunkPage(blobId, fromIndex, fromIndex + DISTILL_CHUNK_READ_PAGE_SIZE)
        }
        return builder.toString()
    }

    suspend fun deleteBlobIfUnreferenced(dao: DistillDao, blobId: String?) {
        if (blobId.isNullOrBlank()) return
        if (!dao.isBlobReferenced(blobId)) {
            dao.deleteBlob(blobId)
        }
    }

    suspend fun containsAcrossChunks(
        dao: DistillDao,
        blobId: String,
        lowerNeedle: String,
    ): Boolean {
        if (blobId.isBlank() || lowerNeedle.isEmpty()) return false
        val overlapLen = (lowerNeedle.length - 1).coerceAtLeast(0)
        var tail = ""
        var fromIndex = 0
        while (true) {
            val page = dao.readChunkPage(blobId, fromIndex, fromIndex + DISTILL_CHUNK_READ_PAGE_SIZE)
            if (page.isEmpty()) return false
            for (chunk in page) {
                val combined = if (tail.isEmpty()) chunk.content else tail + chunk.content
                if (combined.lowercase().contains(lowerNeedle)) return true
                tail = if (overlapLen > 0) combined.takeLast(overlapLen) else ""
            }
            if (page.size < DISTILL_CHUNK_READ_PAGE_SIZE) return false
            fromIndex += page.size
        }
    }
}

internal object DistillEntityCodec {
    fun encodeBlockSummaries(summaries: List<DistillBlockSummary>): String =
        JsonInstant.encodeToString(summaries)

    fun decodeBlockSummaries(raw: String): List<DistillBlockSummary> =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<DistillBlockSummary>>(it) }.getOrNull()
        }.orEmpty()

    fun decodeSourceMeta(raw: String): List<DistillSourceAttribution> =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<DistillSourceAttribution>>(it) }.getOrNull()
        }.orEmpty()

    fun decodeStringList(raw: String): List<String> =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<String>>(it) }.getOrNull()
        }.orEmpty()

    fun decodeNullableStringList(raw: String?): List<String>? =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<String>>(it) }.getOrNull()
        }

    fun decodeStringMap(raw: String): Map<String, String> =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<Map<String, String>>(it) }.getOrNull()
        }.orEmpty()

    fun decodeOutputFormat(raw: String?): DistillOutputFormat? =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillOutputFormat>(it) }.getOrNull()
        }

    fun decodeModelSelection(raw: String?): DistillModelSelection? =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillModelSelection>(it) }.getOrNull()
        }

    fun decodeSelection(raw: String?): DistillTextSelection? =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillTextSelection>(it) }.getOrNull()
        }

    fun decodeBlockFormatOverride(raw: String?): DistillBlockFormatOverride? =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillBlockFormatOverride>(it) }.getOrNull()
        }

    fun decodeBlockOrigin(raw: String?): DistillBlockOrigin? =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillBlockOrigin>(it) }.getOrNull()
        }

    fun decodeConfig(raw: String?): DistillConfig =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillConfig>(it) }.getOrNull()
        } ?: DistillConfig()

    fun decodeExpectedBlocks(raw: String): List<DistillExpectedBlock> =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<DistillExpectedBlock>>(it) }.getOrNull()
        }.orEmpty()

    fun decodeJobUsage(raw: String): DistillJobUsage =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillJobUsage>(it) }.getOrNull()
        } ?: DistillJobUsage()

    fun decodeTextRanges(raw: String?): List<DistillTextRange> =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<DistillTextRange>>(it) }.getOrNull()
        }.orEmpty()

    fun decodeBlockRangesMap(raw: String?): Map<String, List<DistillTextRange>> =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<Map<String, List<DistillTextRange>>>(it) }.getOrNull()
        }.orEmpty()

    fun decodeSampling(raw: String?): DistillSampling =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillSampling>(it) }.getOrNull()
        } ?: DistillSampling()

    fun decodeMaterialSections(raw: String?): List<DistillMaterialSection> =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<DistillMaterialSection>>(it) }.getOrNull()
        }.orEmpty()

    fun decodeMaterialIssues(raw: String?): List<DistillMaterialIssue> =
        raw?.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<DistillMaterialIssue>>(it) }.getOrNull()
        }.orEmpty()

    fun parseScopeMode(raw: String): DistillExtractScopeMode =
        runCatching { DistillExtractScopeMode.valueOf(raw) }.getOrDefault(DistillExtractScopeMode.FULL)

    fun parseTargetMode(raw: String): DistillExtractTargetMode =
        runCatching { DistillExtractTargetMode.valueOf(raw) }.getOrDefault(DistillExtractTargetMode.FULL)

    fun parseJobStatus(raw: String): DistillJobStatus =
        runCatching { DistillJobStatus.valueOf(raw) }.getOrDefault(DistillJobStatus.NEEDS_VERIFICATION)

    fun parseReceiptStatus(raw: String): DistillReceiptStatus =
        runCatching { DistillReceiptStatus.valueOf(raw) }.getOrDefault(DistillReceiptStatus.NOT_APPLICABLE)

    fun parseVersionKind(raw: String): DistillVersionKind =
        runCatching { DistillVersionKind.valueOf(raw) }.getOrDefault(DistillVersionKind.MANUAL)

    fun parseCandidateStatus(raw: String): DistillCandidateStatus =
        runCatching { DistillCandidateStatus.valueOf(raw) }.getOrDefault(DistillCandidateStatus.PENDING)

    fun parseOperationStatus(raw: String): DistillOperationStatus =
        runCatching { DistillOperationStatus.valueOf(raw) }.getOrDefault(DistillOperationStatus.PENDING)

    fun encodeTemplateJson(template: DistillTemplate): String =
        JsonInstant.encodeBuffered(DistillTemplate.serializer(), template)

    fun decodeTemplateJson(raw: String): DistillTemplate? =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillTemplate>(it) }.getOrNull()
        }

    fun encodeVersionSnapshotJson(snapshot: DistillVersionSnapshot): String =
        JsonInstant.encodeBuffered(DistillVersionSnapshot.serializer(), snapshot)

    fun decodeVersionSnapshotJson(raw: String): DistillVersionSnapshot? =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillVersionSnapshot>(it) }.getOrNull()
        }

    fun encodeCandidatePayloadJson(payload: DistillCandidatePayload): String =
        JsonInstant.encodeBuffered(DistillCandidatePayload.serializer(), payload)

    fun decodeCandidatePayloadJson(raw: String): DistillCandidatePayload =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillCandidatePayload>(it) }.getOrNull()
        } ?: DistillCandidatePayload()

    fun makeBlockPreview(content: String): String {
        val trimmed = content.trim()
        if (trimmed.length <= DISTILL_BLOCK_PREVIEW_MAX_CHARS) return trimmed
        var cut = DISTILL_BLOCK_PREVIEW_MAX_CHARS
        if (cut > 0 && cut < trimmed.length && trimmed[cut - 1].isHighSurrogate() && trimmed[cut].isLowSurrogate()) {
            cut -= 1
        }
        return trimmed.substring(0, cut)
    }

    fun toBlockSummary(block: DistillBlock): DistillBlockSummary = DistillBlockSummary(
        id = block.id,
        key = block.key,
        title = block.title,
        enabled = block.enabled,
        orderIndex = block.orderIndex,
        hasContent = block.content.isNotBlank(),
        contentLength = block.content.length,
        preview = makeBlockPreview(block.content),
        origin = block.origin,
        revision = block.revision,
    )

    fun computeEffectiveSummary(
        explicitSummary: String,
        blocks: List<DistillBlockSummary>,
    ): String {
        if (explicitSummary.isNotBlank()) return explicitSummary.trim()
        blocks.firstOrNull { it.key == DistillBlockKey.POSITIONING && it.enabled && it.preview.isNotBlank() }
            ?.let { return it.preview }
        blocks.firstOrNull { it.key == DistillBlockKey.POSITIONING && it.preview.isNotBlank() }
            ?.let { return it.preview }
        blocks.firstOrNull { it.enabled && it.preview.isNotBlank() }
            ?.let { return it.preview }
        blocks.firstOrNull { it.preview.isNotBlank() }
            ?.let { return it.preview }
        return ""
    }

    fun entityToStyleSummary(
        entity: DistillStyleEntity,
        activeJob: DistillJobBrief? = null,
    ): DistillStyleSummary {
        val blockSummaries = decodeBlockSummaries(entity.blockSummariesJson)
        val effective = entity.effectiveSummary.takeIf { it.isNotBlank() }
            ?: computeEffectiveSummary(entity.summary, blockSummaries)
        return DistillStyleSummary(
            id = entity.id,
            revision = entity.revision,
            name = entity.name,
            summary = entity.summary,
            effectiveSummary = effective,
            sourceMeta = decodeSourceMeta(entity.sourceMetaJson),
            tags = decodeStringList(entity.tagsJson),
            favorite = entity.favorite,
            manualOrder = entity.manualOrder,
            coverId = entity.coverId,
            blocks = blockSummaries,
            finalizedVersionId = entity.finalizedVersionId,
            finalizedBlockVersions = decodeStringMap(entity.finalizedBlockVersionsJson),
            hasUnfinalizedChanges = entity.hasUnfinalizedChanges,
            hasSourceText = entity.hasSourceText,
            hasStyleContent = entity.hasStyleContent,
            activeJob = activeJob,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
        )
    }

    fun entityToVersionSummary(entity: DistillVersionEntity): DistillVersionSummary =
        DistillVersionSummary(
            id = entity.id,
            styleId = entity.styleId,
            versionNumber = entity.versionNumber,
            name = entity.name,
            kind = parseVersionKind(entity.kind),
            isFinalized = entity.isFinalized,
            finalizedBlockIds = decodeNullableStringList(entity.finalizedBlockIdsJson),
            coverId = entity.coverId,
            sourceJobId = entity.sourceJobId,
            createdAt = entity.createdAt,
        )

    suspend fun loadBatches(
        dao: DistillDao,
        job: DistillJobEntity,
        groupBlockIdsByGroup: Map<String, List<String>> = emptyMap(),
    ): List<DistillBatch> {
        val active = parseJobStatus(job.status).isActive
        val sourcesById = dao.listJobSources(job.id).associateBy { it.materialId }
        return dao.listBatches(job.id).map { row ->
            val parsedKey = DistillBatchPromptKey.parse(row.promptKey)
            val matId = parsedKey.materialId ?: row.textFile?.let { tf ->
                sourcesById.values.firstOrNull { it.textFile == tf }?.materialId
            }
            val groupId = parsedKey.groupId.takeIf {
                parsedKey.kind != DistillBatchPromptKey.KIND_LEGACY || groupBlockIdsByGroup.isNotEmpty()
            }
            DistillBatch(
                id = row.id,
                level = row.level,
                firstTitle = row.firstTitle,
                lastTitle = row.lastTitle,
                charLength = row.charLength,
                tokens = row.tokens,
                // A request that was under way when its process ended has an unknown result.
                status = row.batchStatus.takeIf { active || it != DistillBatchStatus.RUNNING } ?: DistillBatchStatus.UNCONFIRMED,
                usage = decodeJobUsage(row.usageJson),
                errorCode = row.errorCode,
                materialId = matId,
                materialTitle = matId?.let { sourcesById[it]?.title },
                groupId = groupId,
                blockIds = groupId?.let { groupBlockIdsByGroup[it] }.orEmpty(),
            )
        }
    }

    fun entityToJobBrief(entity: DistillJobEntity): DistillJobBrief = DistillJobBrief(
        jobId = entity.id,
        styleId = entity.styleId,
        attempt = entity.attempt,
        seq = entity.seq,
        status = parseJobStatus(entity.status),
        pauseRequested = entity.pauseRequested,
        stopRequested = entity.stopRequested,
        inputReceiptStatus = parseReceiptStatus(entity.inputReceiptStatus),
        outputConfirmed = entity.outputConfirmed,
        errorCode = entity.errorCode,
        updatedAt = entity.updatedAt,
    )

    fun decodeConfigEntity(entity: DistillConfigEntity?): DistillConfig {
        if (entity == null) return DistillConfig()
        val decoded = decodeConfig(entity.payloadJson)
        val revision = maxOf(entity.revision, decoded.revision)
        val updatedAt = maxOf(entity.updatedAt, decoded.updatedAt)
        return if (revision == decoded.revision && updatedAt == decoded.updatedAt) {
            decoded
        } else {
            decoded.copy(revision = revision, updatedAt = updatedAt)
        }
    }

    fun configBusinessEquals(a: DistillConfig, b: DistillConfig): Boolean =
        a.defaultTemplateId == b.defaultTemplateId &&
            a.defaultOutputFormat == b.defaultOutputFormat &&
            a.defaultModel == b.defaultModel &&
            a.lastMergeAssistantId == b.lastMergeAssistantId &&
            a.mobileLibraryColumns == b.mobileLibraryColumns &&
            a.webLibraryColumns == b.webLibraryColumns &&
            a.habitReference == b.habitReference

    fun applyConfigPatch(current: DistillConfig, patch: DistillConfigPatch): DistillConfig {
        var next = current
        patch.defaultTemplateId?.takeIf { it.isNotBlank() }?.let {
            next = next.copy(defaultTemplateId = it)
        }
        patch.defaultOutputFormat?.let {
            next = next.copy(defaultOutputFormat = it)
        }
        if (patch.updateDefaultModel) {
            next = next.copy(defaultModel = patch.defaultModel)
        }
        if (patch.updateLastMergeAssistantId) {
            next = next.copy(lastMergeAssistantId = patch.lastMergeAssistantId?.takeIf { it.isNotBlank() })
        }
        patch.mobileLibraryColumns?.let {
            next = next.copy(mobileLibraryColumns = it.coerceIn(1, 2))
        }
        patch.webLibraryColumns?.let {
            next = next.copy(webLibraryColumns = it.coerceIn(1, 2))
        }
        return next
    }

    /**
     * Resolve deterministic mapping from template block IDs to style block IDs without ever
     * guessing by title alone. Matches exact block IDs first, then unique built-in semantic keys,
     * and finally exact 1-to-1 positional instantiation (same length + matching `(key, title, enabled)`
     * at every index, e.g. from `distillBlocksFromTemplate`).
     */
    fun resolveTemplateToStyleBlockMap(
        template: DistillTemplate,
        blocks: List<DistillBlock>,
    ): Map<String, String> {
        if (template.blocks.isEmpty() || blocks.isEmpty()) return emptyMap()
        val styleIds = blocks.mapTo(HashSet(blocks.size)) { it.id }
        val result = LinkedHashMap<String, String>(template.blocks.size)

        for (tb in template.blocks) {
            if (tb.id in styleIds) {
                result[tb.id] = tb.id
            }
        }
        if (result.size == template.blocks.size) return result

        // Exact 1-to-1 positional match (when freshly instantiated from template in order).
        if (template.blocks.size == blocks.size) {
            val positionalCompatible = template.blocks.indices.all { i ->
                val tb = template.blocks[i]
                val sb = blocks[i]
                tb.key == sb.key &&
                    tb.title == sb.title &&
                    tb.enabled == sb.enabled &&
                    (result[tb.id] == null || result[tb.id] == sb.id)
            }
            if (positionalCompatible) {
                template.blocks.indices.forEach { i ->
                    result[template.blocks[i].id] = blocks[i].id
                }
                return result
            }
        }

        // Unique non-blank semantic key correspondence (never by title).
        val templateKeyCounts = template.blocks.mapNotNull { it.key?.takeIf(String::isNotBlank) }.groupingBy { it }.eachCount()
        val styleByUniqueKey = blocks
            .filter { !it.key.isNullOrBlank() }
            .groupBy { it.key!! }
            .filterValues { it.size == 1 }
            .mapValues { it.value.first().id }
        for (tb in template.blocks) {
            if (tb.id in result) continue
            val k = tb.key?.takeIf { it.isNotBlank() && templateKeyCounts[it] == 1 } ?: continue
            styleByUniqueKey[k]?.let { result[tb.id] = it }
        }
        return result
    }

    fun rebindTemplateBlockIds(
        template: DistillTemplate,
        idMap: Map<String, String>,
    ): DistillTemplate {
        if (idMap.isEmpty()) return template
        var changed = false
        val rebound = template.blocks.map { block ->
            val mappedId = idMap[block.id]
            if (mappedId != null && mappedId != block.id) {
                changed = true
                block.copy(id = mappedId)
            } else {
                block
            }
        }
        return if (changed) template.copy(blocks = rebound) else template
    }

    fun remapSelectedBlockIds(
        selectedBlockIds: List<String>?,
        idMap: Map<String, String>,
        blocks: List<DistillBlock>,
    ): List<String>? {
        if (selectedBlockIds == null) return null
        val styleIds = blocks.mapTo(HashSet(blocks.size)) { it.id }
        val styleByUniqueKey = blocks
            .filter { !it.key.isNullOrBlank() }
            .groupBy { it.key!! }
            .filterValues { it.size == 1 }
            .mapValues { it.value.first().id }
        return selectedBlockIds.map { raw ->
            when {
                raw in styleIds -> raw
                raw in idMap -> idMap.getValue(raw)
                raw in styleByUniqueKey -> styleByUniqueKey.getValue(raw)
                else -> raw
            }
        }.distinct()
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
