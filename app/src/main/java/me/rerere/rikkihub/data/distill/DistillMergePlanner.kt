package me.rerere.rikkihub.data.distill

import kotlinx.serialization.encodeToString
import me.rerere.rikkihub.utils.JsonInstant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.creator.session.CreatorCanonicalizer
import me.rerere.rikkihub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsOperationReceipt
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.DistillDeletedSource
import me.rerere.rikkihub.data.model.DistillEntrySource
import me.rerere.rikkihub.data.model.defaultDistillInsertBeforeIdentifier
import me.rerere.rikkihub.data.model.distillEntrySource
import me.rerere.rikkihub.data.model.distillSourceKey
import me.rerere.rikkihub.data.model.effectivePromptLayoutEntries
import me.rerere.rikkihub.data.model.findDistillDeletedSource
import me.rerere.rikkihub.data.model.findDistillEntryIdBySource
import me.rerere.rikkihub.data.model.isDistillEntry
import me.rerere.rikkihub.data.model.newPromptTextEntry
import me.rerere.rikkihub.data.model.withEntryAdded
import me.rerere.rikkihub.data.model.withEntryRemoved
import me.rerere.rikkihub.data.model.withEntryUpdated
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.prompt.PromptMarkers
import kotlin.uuid.Uuid

internal object DistillMergePlanner {
    private const val LEDGER_PREFIX = "distill"

    /**
     * Namespaced ledger operation ID isolated by both restore generations so receipts from a
     * prior backup/restore generation can never collide with or replay against current state.
     */
    fun ledgerOperationId(
        kind: String,
        operationId: String,
        dbRestoreGeneration: String,
        settingsRestoreGeneration: String,
    ): String {
        val genHash = sha256Hex("$dbRestoreGeneration|$settingsRestoreGeneration").take(16)
        return "$LEDGER_PREFIX:$kind:$genHash:$operationId"
    }

    fun sha256Hex(text: String): String = DistillEntityCodec.sha256Hex(text)

    private fun sourceDigest(source: DistillEntrySource) = sha256Hex(JsonInstant.encodeToString(source))

    fun itemKey(styleId: String, blockId: String): String = "$styleId:$blockId"

    data class ResolvedSourceBlock(
        val styleId: String,
        val styleName: String,
        val styleRevision: Long,
        val block: DistillBlock,
        val sourceVersionId: String,
        val sourceVersionLabel: String,
        val sourceVersionMode: DistillMergeVersionMode,
        val renderedContent: String,
    )

    /** Render a style's current blocks using the exact same [DistillFormatRenderer] as assistant preview. */
    fun renderCurrentBlocks(
        style: DistillStyleDetail,
        fallbackOutputFormat: DistillOutputFormat,
        requestedBlockIds: List<String>?,
    ): List<ResolvedSourceBlock> {
        val outputFormat = style.outputFormat
            ?: style.templateSnapshot?.outputFormat
            ?: fallbackOutputFormat
        val activePreview = DistillFormatRenderer.renderAssistantPreview(
            blocks = style.blocks.map { it.toFormatInput() },
            outputFormat = outputFormat,
            isSample = false,
            includeDisabled = false,
            includeEmpty = false,
        )
        val renderedByBlockId = activePreview.entries.associate { it.blockId to it.renderedContent }
        val selectedBlocks = selectBlocksInOrder(style.blocks, requestedBlockIds)
        val versionId = "current:${style.revision}"
        val versionLabel = "当前稿"
        return selectedBlocks.mapIndexed { idx, block ->
            val rendered = renderedByBlockId[block.id] ?: if (block.content.isBlank()) {
                ""
            } else {
                DistillFormatRenderer.renderBlock(
                    input = block.toFormatInput(),
                    baseFormat = outputFormat,
                    displayIndex = idx + 1,
                )
            }
            ResolvedSourceBlock(
                styleId = style.id,
                styleName = style.name,
                styleRevision = style.revision,
                block = block,
                sourceVersionId = versionId,
                sourceVersionLabel = versionLabel,
                sourceVersionMode = DistillMergeVersionMode.CURRENT,
                renderedContent = rendered,
            )
        }
    }

    /** Resolve blocks from an immutable [DistillVersionDetail], honoring frozen [DistillVersionSnapshot.renderedBlockTexts]. */
    fun renderVersionBlocks(
        style: DistillStyleDetail,
        version: DistillVersionDetail,
        mode: DistillMergeVersionMode,
        fallbackOutputFormat: DistillOutputFormat,
        requestedBlockIds: List<String>?,
    ): List<ResolvedSourceBlock> {
        val snapshot = version.snapshot
        val outputFormat = snapshot.outputFormat
            ?: snapshot.templateSnapshot?.outputFormat
            ?: style.outputFormat
            ?: style.templateSnapshot?.outputFormat
            ?: fallbackOutputFormat
        val activePreview = DistillFormatRenderer.renderAssistantPreview(
            blocks = snapshot.blocks.map { it.toFormatInput() },
            outputFormat = outputFormat,
            isSample = false,
            includeDisabled = false,
            includeEmpty = false,
        )
        val renderedFallback = activePreview.entries.associate { it.blockId to it.renderedContent }
        val selectedBlocks = selectBlocksInOrder(snapshot.blocks, requestedBlockIds)
        val label = version.summary.name.ifBlank {
            if (version.summary.isFinalized) "定稿 v${version.summary.versionNumber}"
            else "v${version.summary.versionNumber}"
        }
        return selectedBlocks.mapIndexed { idx, block ->
            val frozen = snapshot.renderedBlockTexts[block.id]
            val rendered = frozen ?: renderedFallback[block.id] ?: if (block.content.isBlank()) {
                ""
            } else {
                DistillFormatRenderer.renderBlock(
                    input = block.toFormatInput(),
                    baseFormat = outputFormat,
                    displayIndex = idx + 1,
                )
            }
            ResolvedSourceBlock(
                styleId = style.id,
                styleName = snapshot.name.ifBlank { style.name },
                styleRevision = style.revision,
                block = block,
                sourceVersionId = version.summary.id,
                sourceVersionLabel = label,
                sourceVersionMode = mode,
                renderedContent = rendered,
            )
        }
    }

    private fun selectBlocksInOrder(
        blocks: List<DistillBlock>,
        requestedBlockIds: List<String>?,
    ): List<DistillBlock> {
        if (requestedBlockIds == null) return blocks
        val byId = blocks.associateBy { it.id }
        val seen = HashSet<String>(requestedBlockIds.size)
        return requestedBlockIds.mapNotNull { id ->
            if (seen.add(id)) byId[id] else null
        }
    }

    fun buildLayoutContext(
        assistant: Assistant?,
        requestedInsertBefore: String?,
        newAssistantIdentityPreviewName: String = "Main Prompt",
    ): DistillMergeAdjacentContext {
        if (assistant == null) {
            val mainSlot = DistillMergeLayoutSlot(
                identifier = PromptMarkers.MAIN,
                name = newAssistantIdentityPreviewName,
                isMarker = false,
                enabled = true,
                isDistillEntry = false,
                isChatHistory = false,
            )
            val contextSlot = DistillMergeLayoutSlot(
                identifier = PromptMarkers.RIKKIHUB_CONTEXT,
                name = "rikkihub Context",
                isMarker = true,
                enabled = true,
                isDistillEntry = false,
                isChatHistory = false,
            )
            return DistillMergeAdjacentContext(
                insertBeforeIdentifier = PromptMarkers.PERSONA_DESCRIPTION,
                previousEntry = mainSlot,
                nextEntry = contextSlot,
                layoutSlots = listOf(mainSlot, contextSlot),
            )
        }
        val visible = assistant.effectivePromptLayoutEntries()
        val slots = visible.map { entry ->
            val source = assistant.distillEntrySource(entry.identifier)
            val replaceable = source != null && source.hasProvenance && !isManuallyEdited(entry.content.orEmpty(), source)
            DistillMergeLayoutSlot(
                identifier = entry.identifier,
                name = entry.name?.takeIf { it.isNotBlank() } ?: entry.identifier,
                isMarker = entry.marker == true,
                enabled = entry.enabled,
                isDistillEntry = assistant.isDistillEntry(entry.identifier),
                isChatHistory = entry.identifier == PromptMarkers.CHAT_HISTORY,
                replaceableContent = if (replaceable) entry.content.orEmpty() else null,
                sourceDigest = source?.let(::sourceDigest),
                literalText = source?.literalText,
            )
        }
        val allOrder = assistant.promptPreset.layout().entries
        val validRequested = requestedInsertBefore?.takeIf { id ->
            allOrder.any { it.identifier == id }
        }
        val anchor = validRequested ?: assistant.defaultDistillInsertBeforeIdentifier()
        val insertIndexInVisible = resolveVisibleInsertIndex(visible, allOrder, anchor)
        val prev = slots.getOrNull(insertIndexInVisible - 1)
        val next = slots.getOrNull(insertIndexInVisible)
        return DistillMergeAdjacentContext(
            insertBeforeIdentifier = anchor,
            previousEntry = prev,
            nextEntry = next,
            layoutSlots = slots,
        )
    }

    private fun resolveVisibleInsertIndex(
        visible: List<PromptEntry>,
        fullLayout: List<PromptEntry>,
        anchor: String?,
    ): Int {
        if (anchor == null) return visible.size
        val direct = visible.indexOfFirst { it.identifier == anchor }
        if (direct >= 0) return direct
        val fullIndex = fullLayout.indexOfFirst { it.identifier == anchor }
        if (fullIndex < 0) return visible.size
        val visibleIds = visible.mapTo(HashSet()) { it.identifier }
        return fullLayout.take(fullIndex).count { it.identifier in visibleIds }
    }

    fun buildPreview(
        operationId: String,
        dbRestoreGeneration: String,
        settingsRestoreGeneration: String,
        settingsEpoch: Long,
        targetSpec: DistillMergeTargetSpec,
        existingAssistant: Assistant?,
        resolvedBlocks: List<ResolvedSourceBlock>,
        insertBeforeIdentifier: String?,
        orderedItemKeys: List<String>?,
        itemChoices: List<DistillMergeItemChoice>,
        basePreview: DistillMergePreview?,
        nowMillis: Long,
    ): DistillMergePreview {
        val baseItemsByKey = basePreview?.items?.associateBy { it.itemKey }.orEmpty()
        val choicesByKey = itemChoices.associateBy { it.itemKey }

        // Distinguish duplicate block titles across different styles while keeping single-style names clean.
        val distinctStyles = resolvedBlocks.mapTo(HashSet()) { it.styleId }
        val titleCounts = HashMap<String, Int>()
        if (distinctStyles.size > 1) {
            for (item in resolvedBlocks) {
                titleCounts[item.block.title] = (titleCounts[item.block.title] ?: 0) + 1
            }
        }

        val layoutEntries = existingAssistant?.promptPreset?.layout()?.entries.orEmpty()
        val layoutIndexById = layoutEntries.withIndex().associate { it.value.identifier to it.index }
        val layoutEnabledById = layoutEntries.associate { it.identifier to it.enabled }

        val dedupedBlocks = ArrayList<ResolvedSourceBlock>(resolvedBlocks.size)
        val seenKeys = HashSet<String>(resolvedBlocks.size)
        for (rb in resolvedBlocks) {
            val key = itemKey(rb.styleId, rb.block.id)
            if (seenKeys.add(key)) dedupedBlocks += rb
        }

        val rawItems = dedupedBlocks.map { rb ->
            val key = itemKey(rb.styleId, rb.block.id)
            val baseItem = baseItemsByKey[key]
            val choice = choicesByKey[key]
            val duplicateTitle = distinctStyles.size > 1 && (titleCounts[rb.block.title] ?: 0) > 1
            val entryName = when {
                duplicateTitle && rb.styleName.isNotBlank() && rb.block.title.isNotBlank() ->
                    "${rb.block.title} · ${rb.styleName}"
                rb.block.title.isNotBlank() -> rb.block.title
                rb.styleName.isNotBlank() -> rb.styleName
                else -> "文风"
            }

            if (targetSpec.mode == DistillMergeTargetMode.CREATE_NEW || existingAssistant == null) {
                val defaultSelected = rb.block.enabled && rb.renderedContent.isNotBlank()
                val selected = choice?.selected ?: baseItem?.selected ?: defaultSelected
                val literal = choice?.literalText ?: baseItem?.literalText ?: true
                val plannedId = Uuid.random().toString()
                DistillMergePreviewItem(
                    itemKey = key,
                    styleId = rb.styleId,
                    styleName = rb.styleName,
                    styleRevision = rb.styleRevision,
                    blockId = rb.block.id,
                    blockKey = rb.block.key,
                    blockTitle = rb.block.title,
                    blockEnabled = rb.block.enabled,
                    sourceVersionId = rb.sourceVersionId,
                    sourceVersionLabel = rb.sourceVersionLabel,
                    sourceVersionMode = rb.sourceVersionMode,
                    entryName = entryName,
                    rawBlockContent = rb.block.content,
                    renderedContent = rb.renderedContent,
                    action = DistillMergeItemAction.ADD_NEW,
                    selected = selected,
                    defaultSelected = defaultSelected,
                    resolution = null,
                    literalText = literal,
                    plannedNewEntryId = plannedId,
                )
            } else {
                val existingEntryId = existingAssistant.findDistillEntryIdBySource(rb.styleId, rb.block.id)
                val existingEntry = existingEntryId?.let { id ->
                    existingAssistant.promptPreset.prompts.firstOrNull { it.identifier == id }
                }
                val existingSource = existingEntryId?.let { existingAssistant.distillEntrySource(it) }
                if (existingEntry != null && existingSource != null) {
                    val currentContent = existingEntry.content.orEmpty()
                    val manuallyEdited = isManuallyEdited(currentContent, existingSource)
                    val action = when {
                        manuallyEdited -> DistillMergeItemAction.CONFLICT_MANUAL_EDIT
                        currentContent == rb.renderedContent -> DistillMergeItemAction.UNCHANGED
                        else -> DistillMergeItemAction.UPDATE_EXISTING
                    }
                    val defaultSelected = rb.block.enabled && rb.renderedContent.isNotBlank()
                    val selected = choice?.selected ?: baseItem?.selected ?: defaultSelected
                    val resolution = if (action == DistillMergeItemAction.CONFLICT_MANUAL_EDIT) {
                        choice?.resolution ?: baseItem?.resolution
                    } else {
                        null
                    }
                    val literal = choice?.literalText ?: baseItem?.literalText ?: existingSource.literalText
                    val plannedNewId = if (action == DistillMergeItemAction.CONFLICT_MANUAL_EDIT) {
                        Uuid.random().toString()
                    } else {
                        null
                    }
                    DistillMergePreviewItem(
                        itemKey = key,
                        styleId = rb.styleId,
                        styleName = rb.styleName,
                        styleRevision = rb.styleRevision,
                        blockId = rb.block.id,
                        blockKey = rb.block.key,
                        blockTitle = rb.block.title,
                        blockEnabled = rb.block.enabled,
                        sourceVersionId = rb.sourceVersionId,
                        sourceVersionLabel = rb.sourceVersionLabel,
                        sourceVersionMode = rb.sourceVersionMode,
                        entryName = entryName,
                        rawBlockContent = rb.block.content,
                        renderedContent = rb.renderedContent,
                        action = action,
                        selected = selected,
                        defaultSelected = defaultSelected,
                        resolution = resolution,
                        literalText = literal,
                        plannedNewEntryId = plannedNewId,
                        existingEntryId = existingEntry.identifier,
                        existingEntryName = existingEntry.name,
                        existingEntryEnabled = layoutEnabledById[existingEntry.identifier] ?: existingEntry.enabled,
                        existingEntryOrderIndex = layoutIndexById[existingEntry.identifier],
                        lastWrittenContent = existingSource.lastWrittenContent,
                        existingSourceDigest = sourceDigest(existingSource),
                        followFinalized = existingSource.followFinalized && rb.sourceVersionMode == DistillMergeVersionMode.FINALIZED,
                        currentAssistantContent = currentContent,
                    )
                } else {
                    val deletedRecord = existingAssistant.findDistillDeletedSource(rb.styleId, rb.block.id)
                    if (deletedRecord != null) {
                        // Explicitly deleted entries NEVER auto-resurrect; require explicit user RE_ADD.
                        val explicitResolution = choice?.resolution ?: baseItem?.resolution
                        val reAddChosen = explicitResolution == DistillMergeConflictResolution.RE_ADD
                        val selected = when {
                            reAddChosen && choice?.selected != false -> true
                            choice?.selected == true -> true
                            else -> false
                        }
                        val resolution = if (selected) DistillMergeConflictResolution.RE_ADD else null
                        val literal = choice?.literalText
                            ?: baseItem?.literalText
                            ?: deletedRecord.previousSource?.literalText
                            ?: true
                        val plannedId = Uuid.random().toString()
                        DistillMergePreviewItem(
                            itemKey = key,
                            styleId = rb.styleId,
                            styleName = rb.styleName,
                            styleRevision = rb.styleRevision,
                            blockId = rb.block.id,
                            blockKey = rb.block.key,
                            blockTitle = rb.block.title,
                            blockEnabled = rb.block.enabled,
                            sourceVersionId = rb.sourceVersionId,
                            sourceVersionLabel = rb.sourceVersionLabel,
                            sourceVersionMode = rb.sourceVersionMode,
                            entryName = entryName,
                            rawBlockContent = rb.block.content,
                            renderedContent = rb.renderedContent,
                            action = DistillMergeItemAction.PREVIOUSLY_DELETED,
                            selected = selected,
                            defaultSelected = false,
                            resolution = resolution,
                            literalText = literal,
                            plannedNewEntryId = plannedId,
                            deletedAtMillis = deletedRecord.deletedAtMillis,
                        )
                    } else {
                        val defaultSelected = rb.block.enabled && rb.renderedContent.isNotBlank()
                        val selected = choice?.selected ?: baseItem?.selected ?: defaultSelected
                        val literal = choice?.literalText ?: baseItem?.literalText ?: true
                        val plannedId = Uuid.random().toString()
                        DistillMergePreviewItem(
                            itemKey = key,
                            styleId = rb.styleId,
                            styleName = rb.styleName,
                            styleRevision = rb.styleRevision,
                            blockId = rb.block.id,
                            blockKey = rb.block.key,
                            blockTitle = rb.block.title,
                            blockEnabled = rb.block.enabled,
                            sourceVersionId = rb.sourceVersionId,
                            sourceVersionLabel = rb.sourceVersionLabel,
                            sourceVersionMode = rb.sourceVersionMode,
                            entryName = entryName,
                            rawBlockContent = rb.block.content,
                            renderedContent = rb.renderedContent,
                            action = DistillMergeItemAction.ADD_NEW,
                            selected = selected,
                            defaultSelected = defaultSelected,
                            resolution = null,
                            literalText = literal,
                            plannedNewEntryId = plannedId,
                        )
                    }
                }
            }
        }

        val orderedItems = reorderPreviewItems(rawItems, orderedItemKeys)
        val targetAssistantId = when (targetSpec.mode) {
            DistillMergeTargetMode.CREATE_NEW -> Uuid.random().toString()
            DistillMergeTargetMode.EXISTING -> existingAssistant!!.id.toString()
        }
        val defaultNewName = dedupedBlocks.firstOrNull()?.styleName?.trim()?.takeIf { it.isNotEmpty() }
            ?: DistillMergeDefaults.DEFAULT_ASSISTANT_NAME
        val targetAssistantName = when (targetSpec.mode) {
            DistillMergeTargetMode.CREATE_NEW -> targetSpec.newAssistantName?.takeIf { it.isNotBlank() }
                ?: basePreview?.takeIf { it.targetMode == DistillMergeTargetMode.CREATE_NEW }?.targetAssistantName
                ?: defaultNewName
            DistillMergeTargetMode.EXISTING -> existingAssistant!!.name
        }
        val identityPrompt = if (targetSpec.mode == DistillMergeTargetMode.CREATE_NEW) {
            targetSpec.newAssistantIdentityPrompt
                ?: basePreview?.takeIf { it.targetMode == DistillMergeTargetMode.CREATE_NEW }?.newAssistantIdentityPrompt
                ?: DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY
        } else {
            null
        }
        val adjacent = buildLayoutContext(existingAssistant, insertBeforeIdentifier)
        val hasUnresolvedConflicts = orderedItems.any { item ->
            item.selected &&
                item.action == DistillMergeItemAction.CONFLICT_MANUAL_EDIT &&
                item.resolution == null
        }

        return DistillMergePreview(
            operationId = operationId,
            dbRestoreGeneration = dbRestoreGeneration,
            settingsRestoreGeneration = settingsRestoreGeneration,
            settingsEpoch = settingsEpoch,
            targetMode = targetSpec.mode,
            targetAssistantId = targetAssistantId,
            targetAssistantName = targetAssistantName,
            newAssistantIdentityPrompt = identityPrompt,
            targetTavernMode = existingAssistant?.tavernMode ?: false,
            allowConversationSystemPrompt = existingAssistant?.allowConversationSystemPrompt ?: false,
            adjacent = adjacent,
            items = orderedItems,
            hasUnresolvedConflicts = hasUnresolvedConflicts,
            createdAtMillis = nowMillis,
        )
    }

    /** Overlay client's explicit [applyRequest] choices onto the server-fixed [preview] without accepting raw content. */
    fun resolveEffectivePreviewForApply(
        preview: DistillMergePreview,
        applyRequest: DistillMergeApplyRequest,
    ): DistillMergePreview {
        val choicesByKey = applyRequest.itemChoices.associateBy { it.itemKey }
        val updatedItems = preview.items.map { item ->
            val choice = choicesByKey[item.itemKey] ?: return@map item
            val follow = item.sourceVersionMode == DistillMergeVersionMode.FINALIZED &&
                (choice.followFinalized ?: item.followFinalized)
            if (choice.replaceEntryId != null && (choice.selected ?: item.selected)) {
                val slot = preview.adjacent.layoutSlots.singleOrNull { it.identifier == choice.replaceEntryId }
                require(item.action == DistillMergeItemAction.ADD_NEW && slot?.replaceableContent != null) {
                    "Invalid replacement target"
                }
                return@map item.copy(
                    action = DistillMergeItemAction.UPDATE_EXISTING,
                    selected = true,
                    followFinalized = follow,
                    existingEntryId = slot.identifier,
                    existingEntryName = slot.name,
                    existingEntryEnabled = slot.enabled,
                    existingSourceDigest = slot.sourceDigest,
                    currentAssistantContent = slot.replaceableContent,
                    literalText = choice.literalText ?: slot.literalText ?: true,
                    replacingSource = true,
                    plannedNewEntryId = null,
                )
            }
            when (item.action) {
                DistillMergeItemAction.PREVIOUSLY_DELETED -> {
                    val resolution = choice.resolution ?: item.resolution
                    val wantsReAdd = resolution == DistillMergeConflictResolution.RE_ADD || choice.selected == true
                    val selected = if (choice.selected == false) false else wantsReAdd
                    item.copy(
                        selected = selected,
                        resolution = if (selected) DistillMergeConflictResolution.RE_ADD else null,
                        literalText = choice.literalText ?: item.literalText,
                        followFinalized = follow,
                    )
                }
                DistillMergeItemAction.CONFLICT_MANUAL_EDIT -> {
                    item.copy(
                        selected = choice.selected ?: item.selected,
                        resolution = choice.resolution ?: item.resolution,
                        literalText = choice.literalText ?: item.literalText,
                        followFinalized = follow,
                    )
                }
                else -> {
                    item.copy(
                        selected = choice.selected ?: item.selected,
                        resolution = choice.resolution ?: item.resolution,
                        literalText = choice.literalText ?: item.literalText,
                        followFinalized = follow,
                    )
                }
            }
        }
        val ordered = reorderPreviewItems(updatedItems, applyRequest.orderedItemKeys)
        val finalName = if (preview.targetMode == DistillMergeTargetMode.CREATE_NEW) {
            applyRequest.newAssistantName?.takeIf { it.isNotBlank() } ?: preview.targetAssistantName
        } else {
            preview.targetAssistantName
        }
        val finalIdentity = if (preview.targetMode == DistillMergeTargetMode.CREATE_NEW) {
            applyRequest.newAssistantIdentityPrompt ?: preview.newAssistantIdentityPrompt
                ?: DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY
        } else {
            null
        }
        val finalInsertBefore = applyRequest.insertBeforeIdentifier ?: preview.adjacent.insertBeforeIdentifier
        val hasUnresolvedConflicts = ordered.any { item ->
            item.selected &&
                item.action == DistillMergeItemAction.CONFLICT_MANUAL_EDIT &&
                item.resolution == null
        }
        return preview.copy(
            targetAssistantName = finalName,
            newAssistantIdentityPrompt = finalIdentity,
            adjacent = preview.adjacent.copy(insertBeforeIdentifier = finalInsertBefore),
            items = ordered,
            hasUnresolvedConflicts = hasUnresolvedConflicts,
        )
    }

    private fun reorderPreviewItems(
        items: List<DistillMergePreviewItem>,
        orderedKeys: List<String>?,
    ): List<DistillMergePreviewItem> {
        if (orderedKeys.isNullOrEmpty()) return items
        val byKey = items.associateBy { it.itemKey }
        val seen = HashSet<String>(items.size)
        val result = ArrayList<DistillMergePreviewItem>(items.size)
        for (key in orderedKeys) {
            val item = byKey[key]
            if (item != null && seen.add(key)) result += item
        }
        for (item in items) {
            if (seen.add(item.itemKey)) result += item
        }
        return result
    }

    fun isManuallyEdited(currentContent: String, source: DistillEntrySource): Boolean = when {
        source.lastWrittenContent != null -> currentContent != source.lastWrittenContent
        source.lastWrittenDigest != null -> sha256Hex(currentContent) != source.lastWrittenDigest
        else -> false
    }

    /**
     * Deterministic non-empty request fingerprint binding BOTH restore generations, settingsEpoch,
     * target, source versions, changes, and explicit choices.
     */
    fun computeMergeFingerprint(effectivePreview: DistillMergePreview): String {
        val payload = buildJsonObject {
            put("kind", "distill_merge")
            put("operationId", effectivePreview.operationId)
            put("dbRestoreGeneration", effectivePreview.dbRestoreGeneration)
            put("settingsRestoreGeneration", effectivePreview.settingsRestoreGeneration)
            put("settingsEpoch", effectivePreview.settingsEpoch)
            put("targetMode", effectivePreview.targetMode.name)
            put("targetAssistantId", effectivePreview.targetAssistantId)
            if (effectivePreview.targetMode == DistillMergeTargetMode.CREATE_NEW) {
                put("newAssistantName", effectivePreview.targetAssistantName)
                put("newAssistantIdentityPrompt", effectivePreview.newAssistantIdentityPrompt.orEmpty())
            }
            put("insertBeforeIdentifier", effectivePreview.adjacent.insertBeforeIdentifier?.let(::JsonPrimitive) ?: JsonNull)
            put(
                "items",
                JsonArray(effectivePreview.items.map { item ->
                    buildJsonObject {
                        put("itemKey", item.itemKey)
                        put("styleId", item.styleId)
                        put("blockId", item.blockId)
                        put("sourceVersionId", item.sourceVersionId)
                        put("action", item.action.name)
                        put("selected", item.selected)
                        put("resolution", item.resolution?.name?.let(::JsonPrimitive) ?: JsonNull)
                        put("literalText", item.literalText)
                        if (item.followFinalized) put("followFinalized", true)
                        if (item.replacingSource) put("replaceDigest", item.existingSourceDigest)
                        put("entryName", item.entryName)
                        put("plannedNewEntryId", item.plannedNewEntryId?.let(::JsonPrimitive) ?: JsonNull)
                        put("existingEntryId", item.existingEntryId?.let(::JsonPrimitive) ?: JsonNull)
                        put("renderedDigest", sha256Hex(item.renderedContent))
                    }
                }),
            )
        }
        return CreatorCanonicalizer.canonicalDigest(payload)
    }

    fun computeUndoFingerprint(
        mergeOperationId: String,
        undoOperationId: String,
        dbRestoreGeneration: String,
        settingsRestoreGeneration: String,
        settingsEpoch: Long,
        targetMode: DistillMergeTargetMode,
        targetAssistantId: String,
        appliedItems: List<DistillMergeAppliedItem>,
    ): String {
        val payload = buildJsonObject {
            put("kind", "distill_merge_undo")
            put("mergeOperationId", mergeOperationId)
            put("undoOperationId", undoOperationId)
            put("dbRestoreGeneration", dbRestoreGeneration)
            put("settingsRestoreGeneration", settingsRestoreGeneration)
            put("settingsEpoch", settingsEpoch)
            put("targetMode", targetMode.name)
            put("targetAssistantId", targetAssistantId)
            put(
                "items",
                JsonArray(appliedItems.map { item ->
                    buildJsonObject {
                        put("itemKey", item.itemKey)
                        put("outcome", item.outcome.name)
                        put("entryId", item.entryId?.let(::JsonPrimitive) ?: JsonNull)
                        put("detachedOriginalEntryId", item.detachedOriginalEntryId?.let(::JsonPrimitive) ?: JsonNull)
                        put("contentBeforeDigest", item.contentBefore?.let { JsonPrimitive(sha256Hex(it)) } ?: JsonNull)
                        put("contentAfterDigest", item.contentAfter?.let { JsonPrimitive(sha256Hex(it)) } ?: JsonNull)
                    }
                }),
            )
        }
        return CreatorCanonicalizer.canonicalDigest(payload)
    }

    sealed interface SettingsApplyPlan {
        data class Ready(
            val nextSettings: Settings,
            val appliedItems: List<DistillMergeAppliedItem>,
            val targetAssistantName: String,
            val allowConversationSystemPrompt: Boolean,
            val createdAssistantSnapshot: Assistant?,
            val previousSelectedAssistantId: String,
        ) : SettingsApplyPlan

        data class Conflict(
            val conflicts: List<DistillMergeApplyConflictItem>,
            val message: String,
        ) : SettingsApplyPlan

        data class TargetNotFound(val assistantId: String) : SettingsApplyPlan
    }

    /**
     * Pure Settings transform executed INSIDE [SettingsStore.mutateForDistill]'s write lock.
     * Re-compares every selected item against the latest durable target assistant and preview baseline.
     */
    fun planMergeInSettings(
        currentSettings: Settings,
        effectivePreview: DistillMergePreview,
    ): SettingsApplyPlan {
        val targetUuid = Uuid.parse(effectivePreview.targetAssistantId)
        val conflicts = ArrayList<DistillMergeApplyConflictItem>()

        if (effectivePreview.targetMode == DistillMergeTargetMode.CREATE_NEW) {
            if (currentSettings.assistants.any { it.id == targetUuid } || targetUuid in currentSettings.deletedAssistantIds) {
                return SettingsApplyPlan.Conflict(
                    conflicts = emptyList(),
                    message = "TARGET_ASSISTANT_ID_OCCUPIED",
                )
            }
            val identityPrompt = effectivePreview.newAssistantIdentityPrompt
                ?: DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY
            var assistant = Assistant(
                id = targetUuid,
                name = effectivePreview.targetAssistantName.trim().ifEmpty { DistillMergeDefaults.DEFAULT_ASSISTANT_NAME },
                promptPreset = AssistantPresets.withSystemPrompt(identityPrompt),
            )
            val anchor = assistant.defaultDistillInsertBeforeIdentifier()
            val appliedItems = ArrayList<DistillMergeAppliedItem>(effectivePreview.items.size)

            for (item in effectivePreview.items) {
                if (!item.selected) {
                    appliedItems += skippedItem(item)
                    continue
                }
                val entryId = item.plannedNewEntryId ?: Uuid.random().toString()
                val newEntry = newPromptTextEntry(
                    name = item.entryName,
                    content = item.renderedContent,
                    identifier = entryId,
                    enabled = true,
                )
                val source = DistillEntrySource(
                    styleId = item.styleId,
                    blockId = item.blockId,
                    styleVersionId = item.sourceVersionId,
                    lastWrittenContent = item.renderedContent,
                    lastWrittenDigest = sha256Hex(item.renderedContent),
                    followFinalized = item.followFinalized,
                    literalText = item.literalText,
                )
                assistant = assistant.copy(
                    promptPreset = assistant.promptPreset.withEntryAdded(newEntry, beforeIdentifier = anchor),
                    distillEntrySources = assistant.distillEntrySources + (entryId to source),
                )
                appliedItems += DistillMergeAppliedItem(
                    itemKey = item.itemKey,
                    styleId = item.styleId,
                    blockId = item.blockId,
                    sourceVersionId = item.sourceVersionId,
                    outcome = DistillMergeAppliedItemOutcome.ADDED,
                    entryId = entryId,
                    entryName = item.entryName,
                    contentBefore = null,
                    contentAfter = item.renderedContent,
                    nameBefore = null,
                    nameAfter = item.entryName,
                    enabledBefore = null,
                    enabledAfter = true,
                    orderIndexBefore = null,
                    orderIndexAfter = null, // populated from final layout below
                    sourceBefore = null,
                    sourceAfter = source,
                )
            }

            val finalIndexById = assistant.promptPreset.layout().entries
                .withIndex().associate { it.value.identifier to it.index }
            val finalizedItems = appliedItems.map { item ->
                val id = item.entryId ?: return@map item
                item.copy(orderIndexAfter = finalIndexById[id])
            }
            val nextSettings = currentSettings.copy(assistants = currentSettings.assistants + assistant)
            return SettingsApplyPlan.Ready(
                nextSettings = nextSettings,
                appliedItems = finalizedItems,
                targetAssistantName = assistant.name,
                allowConversationSystemPrompt = assistant.allowConversationSystemPrompt,
                createdAssistantSnapshot = assistant,
                previousSelectedAssistantId = currentSettings.assistantId.toString(),
            )
        }

        // Existing assistant target
        val latest = currentSettings.getAssistantById(targetUuid)
            ?: return SettingsApplyPlan.TargetNotFound(effectivePreview.targetAssistantId)
        val initialLayout = latest.promptPreset.layout().entries
        val initialIndexById = initialLayout.withIndex().associate { it.value.identifier to it.index }
        val initialEnabledById = initialLayout.associate { it.identifier to it.enabled }

        val targets = effectivePreview.items.filter { it.selected }.mapNotNull { it.existingEntryId }
        if (targets.size != targets.toSet().size) {
            return SettingsApplyPlan.Conflict(emptyList(), "DUPLICATE_TARGET_ENTRY")
        }

        // Phase 1: Re-compare every selected item against latest durable state inside the write lock.
        for (item in effectivePreview.items) {
            if (!item.selected) continue
            val liveEntryId = latest.findDistillEntryIdBySource(item.styleId, item.blockId)
            val liveEntry = liveEntryId?.let { id -> latest.promptPreset.prompts.firstOrNull { it.identifier == id } }
            val liveSource = liveEntryId?.let { latest.distillEntrySource(it) }
            val liveDeleted = latest.findDistillDeletedSource(item.styleId, item.blockId)

            when (item.action) {
                DistillMergeItemAction.ADD_NEW -> {
                    val plannedId = item.plannedNewEntryId
                    if (liveEntry != null) {
                        conflicts += DistillMergeApplyConflictItem(
                            itemKey = item.itemKey,
                            styleId = item.styleId,
                            blockId = item.blockId,
                            blockTitle = item.blockTitle,
                            reason = "entry_added_concurrently",
                            lastWrittenContent = liveSource?.lastWrittenContent,
                            previewBaselineContent = null,
                            currentAssistantContent = liveEntry.content.orEmpty(),
                            incomingContent = item.renderedContent,
                            existingEntryId = liveEntry.identifier,
                        )
                    } else if (liveDeleted != null) {
                        conflicts += DistillMergeApplyConflictItem(
                            itemKey = item.itemKey,
                            styleId = item.styleId,
                            blockId = item.blockId,
                            blockTitle = item.blockTitle,
                            reason = "source_deleted_concurrently",
                            lastWrittenContent = liveDeleted.previousSource?.lastWrittenContent,
                            previewBaselineContent = null,
                            currentAssistantContent = null,
                            incomingContent = item.renderedContent,
                        )
                    } else if (plannedId != null && latest.promptPreset.prompts.any { it.identifier == plannedId }) {
                        conflicts += DistillMergeApplyConflictItem(
                            itemKey = item.itemKey,
                            styleId = item.styleId,
                            blockId = item.blockId,
                            blockTitle = item.blockTitle,
                            reason = "planned_entry_id_occupied",
                            previewBaselineContent = null,
                            currentAssistantContent = latest.promptPreset.prompts
                                .firstOrNull { it.identifier == plannedId }?.content,
                            incomingContent = item.renderedContent,
                            existingEntryId = plannedId,
                        )
                    }
                }
                DistillMergeItemAction.PREVIOUSLY_DELETED -> {
                    val plannedId = item.plannedNewEntryId
                    if (item.resolution != DistillMergeConflictResolution.RE_ADD) {
                        conflicts += DistillMergeApplyConflictItem(
                            itemKey = item.itemKey,
                            styleId = item.styleId,
                            blockId = item.blockId,
                            blockTitle = item.blockTitle,
                            reason = "re_add_confirmation_required",
                            incomingContent = item.renderedContent,
                        )
                    } else if (liveEntry != null) {
                        conflicts += DistillMergeApplyConflictItem(
                            itemKey = item.itemKey,
                            styleId = item.styleId,
                            blockId = item.blockId,
                            blockTitle = item.blockTitle,
                            reason = "entry_already_re_added_concurrently",
                            lastWrittenContent = liveSource?.lastWrittenContent,
                            currentAssistantContent = liveEntry.content.orEmpty(),
                            incomingContent = item.renderedContent,
                            existingEntryId = liveEntry.identifier,
                        )
                    } else if (plannedId != null && latest.promptPreset.prompts.any { it.identifier == plannedId }) {
                        conflicts += DistillMergeApplyConflictItem(
                            itemKey = item.itemKey,
                            styleId = item.styleId,
                            blockId = item.blockId,
                            blockTitle = item.blockTitle,
                            reason = "planned_entry_id_occupied",
                            currentAssistantContent = latest.promptPreset.prompts
                                .firstOrNull { it.identifier == plannedId }?.content,
                            incomingContent = item.renderedContent,
                            existingEntryId = plannedId,
                        )
                    }
                }
                DistillMergeItemAction.UPDATE_EXISTING, DistillMergeItemAction.UNCHANGED -> {
                    val expectedId = item.existingEntryId
                    val targetEntry = expectedId?.let { id -> latest.promptPreset.prompts.firstOrNull { it.identifier == id } }
                    val targetSource = expectedId?.let { latest.distillEntrySource(it) }
                    if (targetEntry == null || targetSource == null ||
                        (item.existingSourceDigest != null && item.existingSourceDigest != sourceDigest(targetSource)) ||
                        (if (item.replacingSource) liveEntry != null || liveDeleted != null
                        else targetSource.styleId != item.styleId || targetSource.blockId != item.blockId)
                    ) {
                        conflicts += DistillMergeApplyConflictItem(
                            itemKey = item.itemKey,
                            styleId = item.styleId,
                            blockId = item.blockId,
                            blockTitle = item.blockTitle,
                            reason = "entry_removed_or_detached_since_preview",
                            lastWrittenContent = item.lastWrittenContent,
                            previewBaselineContent = item.currentAssistantContent,
                            currentAssistantContent = targetEntry?.content,
                            incomingContent = item.renderedContent,
                            existingEntryId = expectedId,
                        )
                    } else {
                        val liveContent = targetEntry.content.orEmpty()
                        if (liveContent != item.currentAssistantContent.orEmpty() || isManuallyEdited(liveContent, targetSource)) {
                            conflicts += DistillMergeApplyConflictItem(
                                itemKey = item.itemKey,
                                styleId = item.styleId,
                                blockId = item.blockId,
                                blockTitle = item.blockTitle,
                                reason = "manual_edit_detected_in_lock",
                                lastWrittenContent = targetSource.lastWrittenContent,
                                previewBaselineContent = item.currentAssistantContent,
                                currentAssistantContent = liveContent,
                                incomingContent = item.renderedContent,
                                existingEntryId = targetEntry.identifier,
                            )
                        }
                    }
                }
                DistillMergeItemAction.CONFLICT_MANUAL_EDIT -> {
                    val resolution = item.resolution
                    if (resolution == null || resolution == DistillMergeConflictResolution.RE_ADD) {
                        conflicts += DistillMergeApplyConflictItem(
                            itemKey = item.itemKey,
                            styleId = item.styleId,
                            blockId = item.blockId,
                            blockTitle = item.blockTitle,
                            reason = "conflict_resolution_required",
                            lastWrittenContent = liveSource?.lastWrittenContent ?: item.lastWrittenContent,
                            previewBaselineContent = item.currentAssistantContent,
                            currentAssistantContent = liveEntry?.content ?: item.currentAssistantContent,
                            incomingContent = item.renderedContent,
                            existingEntryId = item.existingEntryId,
                        )
                    } else if (resolution != DistillMergeConflictResolution.KEEP_EXISTING) {
                        val expectedId = item.existingEntryId
                        val targetEntry = expectedId?.let { id -> latest.promptPreset.prompts.firstOrNull { it.identifier == id } }
                        val targetSource = expectedId?.let { latest.distillEntrySource(it) }
                        if (targetEntry == null || targetSource == null ||
                            (item.existingSourceDigest != null && item.existingSourceDigest != sourceDigest(targetSource)) ||
                        (if (item.replacingSource) liveEntry != null || liveDeleted != null
                        else targetSource.styleId != item.styleId || targetSource.blockId != item.blockId)
                        ) {
                            conflicts += DistillMergeApplyConflictItem(
                                itemKey = item.itemKey,
                                styleId = item.styleId,
                                blockId = item.blockId,
                                blockTitle = item.blockTitle,
                                reason = "entry_removed_or_detached_since_preview",
                                lastWrittenContent = item.lastWrittenContent,
                                previewBaselineContent = item.currentAssistantContent,
                                currentAssistantContent = targetEntry?.content,
                                incomingContent = item.renderedContent,
                                existingEntryId = expectedId,
                            )
                        } else if (targetEntry.content.orEmpty() != item.currentAssistantContent.orEmpty()) {
                            conflicts += DistillMergeApplyConflictItem(
                                itemKey = item.itemKey,
                                styleId = item.styleId,
                                blockId = item.blockId,
                                blockTitle = item.blockTitle,
                                reason = "entry_changed_further_since_preview",
                                lastWrittenContent = targetSource.lastWrittenContent,
                                previewBaselineContent = item.currentAssistantContent,
                                currentAssistantContent = targetEntry.content.orEmpty(),
                                incomingContent = item.renderedContent,
                                existingEntryId = targetEntry.identifier,
                            )
                        } else if (resolution == DistillMergeConflictResolution.KEEP_BOTH &&
                            item.plannedNewEntryId != null &&
                            latest.promptPreset.prompts.any { it.identifier == item.plannedNewEntryId }
                        ) {
                            conflicts += DistillMergeApplyConflictItem(
                                itemKey = item.itemKey,
                                styleId = item.styleId,
                                blockId = item.blockId,
                                blockTitle = item.blockTitle,
                                reason = "planned_entry_id_occupied",
                                lastWrittenContent = targetSource.lastWrittenContent,
                                previewBaselineContent = item.currentAssistantContent,
                                currentAssistantContent = latest.promptPreset.prompts
                                    .firstOrNull { it.identifier == item.plannedNewEntryId }?.content,
                                incomingContent = item.renderedContent,
                                existingEntryId = item.plannedNewEntryId,
                            )
                        }
                    }
                }
            }
        }

        if (conflicts.isNotEmpty()) {
            return SettingsApplyPlan.Conflict(conflicts = conflicts, message = "MERGE_CONFLICT_IN_LOCK")
        }

        // Phase 2: Apply all validated changes onto `latest` in one atomic transformation.
        var assistant = latest
        val requestedAnchor = effectivePreview.adjacent.insertBeforeIdentifier?.takeIf { anchorId ->
            assistant.promptPreset.layout().entries.any { it.identifier == anchorId }
        }
        val insertAnchor = requestedAnchor ?: assistant.defaultDistillInsertBeforeIdentifier()
        val appliedItems = ArrayList<DistillMergeAppliedItem>(effectivePreview.items.size)

        for (item in effectivePreview.items) {
            if (!item.selected) {
                appliedItems += skippedItem(item)
                continue
            }
            when (item.action) {
                DistillMergeItemAction.ADD_NEW -> {
                    val entryId = item.plannedNewEntryId ?: Uuid.random().toString()
                    val newEntry = newPromptTextEntry(
                        name = item.entryName,
                        content = item.renderedContent,
                        identifier = entryId,
                        enabled = true,
                    )
                    val newSource = DistillEntrySource(
                        styleId = item.styleId,
                        blockId = item.blockId,
                        styleVersionId = item.sourceVersionId,
                        lastWrittenContent = item.renderedContent,
                        lastWrittenDigest = sha256Hex(item.renderedContent),
                        followFinalized = item.followFinalized,
                        literalText = item.literalText,
                    )
                    assistant = assistant.copy(
                        promptPreset = assistant.promptPreset.withEntryAdded(newEntry, beforeIdentifier = insertAnchor),
                        distillEntrySources = assistant.distillEntrySources + (entryId to newSource),
                    )
                    appliedItems += DistillMergeAppliedItem(
                        itemKey = item.itemKey,
                        styleId = item.styleId,
                        blockId = item.blockId,
                        sourceVersionId = item.sourceVersionId,
                        outcome = DistillMergeAppliedItemOutcome.ADDED,
                        entryId = entryId,
                        entryName = item.entryName,
                        contentBefore = null,
                        contentAfter = item.renderedContent,
                        nameBefore = null,
                        nameAfter = item.entryName,
                        enabledBefore = null,
                        enabledAfter = true,
                        orderIndexBefore = null,
                        orderIndexAfter = null,
                        sourceBefore = null,
                        sourceAfter = newSource,
                    )
                }
                DistillMergeItemAction.PREVIOUSLY_DELETED -> {
                    val entryId = item.plannedNewEntryId ?: Uuid.random().toString()
                    val newEntry = newPromptTextEntry(
                        name = item.entryName,
                        content = item.renderedContent,
                        identifier = entryId,
                        enabled = true,
                    )
                    val newSource = DistillEntrySource(
                        styleId = item.styleId,
                        blockId = item.blockId,
                        styleVersionId = item.sourceVersionId,
                        lastWrittenContent = item.renderedContent,
                        lastWrittenDigest = sha256Hex(item.renderedContent),
                        followFinalized = item.followFinalized,
                        literalText = item.literalText,
                    )
                    val deletedKey = distillSourceKey(item.styleId, item.blockId)
                    val removedDeletedEntry = assistant.distillDeletedSources.entries.firstOrNull { (k, v) ->
                        k == deletedKey || (v.styleId == item.styleId && v.blockId == item.blockId)
                    }
                    val nextDeleted = if (removedDeletedEntry != null) {
                        assistant.distillDeletedSources - removedDeletedEntry.key
                    } else {
                        assistant.distillDeletedSources
                    }
                    assistant = assistant.copy(
                        promptPreset = assistant.promptPreset.withEntryAdded(newEntry, beforeIdentifier = insertAnchor),
                        distillEntrySources = assistant.distillEntrySources + (entryId to newSource),
                        distillDeletedSources = nextDeleted,
                    )
                    appliedItems += DistillMergeAppliedItem(
                        itemKey = item.itemKey,
                        styleId = item.styleId,
                        blockId = item.blockId,
                        sourceVersionId = item.sourceVersionId,
                        outcome = DistillMergeAppliedItemOutcome.RE_ADDED,
                        entryId = entryId,
                        entryName = item.entryName,
                        contentBefore = null,
                        contentAfter = item.renderedContent,
                        nameBefore = null,
                        nameAfter = item.entryName,
                        enabledBefore = null,
                        enabledAfter = true,
                        orderIndexBefore = null,
                        orderIndexAfter = null,
                        sourceBefore = null,
                        sourceAfter = newSource,
                        removedDeletedKey = removedDeletedEntry?.key,
                        removedDeletedSource = removedDeletedEntry?.value,
                    )
                }
                DistillMergeItemAction.UNCHANGED -> {
                    val entryId = item.existingEntryId!!
                    val existing = assistant.promptPreset.prompts.first { it.identifier == entryId }
                    val sourceBefore = assistant.distillEntrySource(entryId)
                    if (sourceBefore != null && (item.literalText != sourceBefore.literalText ||
                        item.followFinalized != sourceBefore.followFinalized ||
                        item.followFinalized && sourceBefore.styleVersionId != item.sourceVersionId)
                    ) {
                        val sourceAfter = sourceBefore.copy(
                            literalText = item.literalText,
                            followFinalized = item.followFinalized,
                            styleVersionId = item.sourceVersionId,
                        )
                        assistant = assistant.copy(
                            distillEntrySources = assistant.distillEntrySources + (entryId to sourceAfter),
                        )
                        appliedItems += DistillMergeAppliedItem(
                            itemKey = item.itemKey,
                            styleId = item.styleId,
                            blockId = item.blockId,
                            sourceVersionId = item.sourceVersionId,
                            outcome = DistillMergeAppliedItemOutcome.UPDATED,
                            entryId = entryId,
                            entryName = existing.name ?: item.entryName,
                            contentBefore = existing.content.orEmpty(),
                            contentAfter = existing.content.orEmpty(),
                            nameBefore = existing.name,
                            nameAfter = existing.name,
                            enabledBefore = initialEnabledById[entryId],
                            enabledAfter = initialEnabledById[entryId],
                            orderIndexBefore = initialIndexById[entryId],
                            orderIndexAfter = null,
                            sourceBefore = sourceBefore,
                            sourceAfter = sourceAfter,
                        )
                    } else {
                        appliedItems += DistillMergeAppliedItem(
                            itemKey = item.itemKey,
                            styleId = item.styleId,
                            blockId = item.blockId,
                            sourceVersionId = item.sourceVersionId,
                            outcome = DistillMergeAppliedItemOutcome.UNCHANGED,
                            entryId = entryId,
                            entryName = existing.name ?: item.entryName,
                            contentBefore = existing.content.orEmpty(),
                            contentAfter = existing.content.orEmpty(),
                            nameBefore = existing.name,
                            nameAfter = existing.name,
                            enabledBefore = initialEnabledById[entryId],
                            enabledAfter = initialEnabledById[entryId],
                            orderIndexBefore = initialIndexById[entryId],
                            orderIndexAfter = null,
                            sourceBefore = sourceBefore,
                            sourceAfter = sourceBefore,
                        )
                    }
                }
                DistillMergeItemAction.UPDATE_EXISTING -> {
                    val entryId = item.existingEntryId!!
                    val existing = assistant.promptPreset.prompts.first { it.identifier == entryId }
                    val sourceBefore = assistant.distillEntrySource(entryId)!!
                    val sourceAfter = sourceBefore.copy(
                        styleId = item.styleId,
                        blockId = item.blockId,
                        styleVersionId = item.sourceVersionId,
                        lastWrittenContent = item.renderedContent,
                        lastWrittenDigest = sha256Hex(item.renderedContent),
                        followFinalized = item.followFinalized,
                        literalText = item.literalText,
                    )
                    assistant = assistant.copy(
                        promptPreset = assistant.promptPreset.withEntryUpdated(entryId) { it.copy(content = item.renderedContent) },
                        distillEntrySources = assistant.distillEntrySources + (entryId to sourceAfter),
                    )
                    appliedItems += DistillMergeAppliedItem(
                        itemKey = item.itemKey,
                        styleId = item.styleId,
                        blockId = item.blockId,
                        sourceVersionId = item.sourceVersionId,
                        outcome = DistillMergeAppliedItemOutcome.UPDATED,
                        entryId = entryId,
                        entryName = existing.name ?: item.entryName,
                        contentBefore = existing.content.orEmpty(),
                        contentAfter = item.renderedContent,
                        nameBefore = existing.name,
                        nameAfter = existing.name,
                        enabledBefore = initialEnabledById[entryId],
                        enabledAfter = initialEnabledById[entryId],
                        orderIndexBefore = initialIndexById[entryId],
                        orderIndexAfter = null,
                        sourceBefore = sourceBefore,
                        sourceAfter = sourceAfter,
                    )
                }
                DistillMergeItemAction.CONFLICT_MANUAL_EDIT -> {
                    val entryId = item.existingEntryId!!
                    val existing = assistant.promptPreset.prompts.first { it.identifier == entryId }
                    val sourceBefore = assistant.distillEntrySource(entryId)!!
                    when (item.resolution!!) {
                        DistillMergeConflictResolution.KEEP_EXISTING -> {
                            appliedItems += DistillMergeAppliedItem(
                                itemKey = item.itemKey,
                                styleId = item.styleId,
                                blockId = item.blockId,
                                sourceVersionId = item.sourceVersionId,
                                outcome = DistillMergeAppliedItemOutcome.KEPT_EXISTING,
                                entryId = entryId,
                                entryName = existing.name ?: item.entryName,
                                contentBefore = existing.content.orEmpty(),
                                contentAfter = existing.content.orEmpty(),
                                nameBefore = existing.name,
                                nameAfter = existing.name,
                                enabledBefore = initialEnabledById[entryId],
                                enabledAfter = initialEnabledById[entryId],
                                orderIndexBefore = initialIndexById[entryId],
                                orderIndexAfter = null,
                                sourceBefore = sourceBefore,
                                sourceAfter = sourceBefore,
                            )
                        }
                        DistillMergeConflictResolution.REPLACE_EXISTING -> {
                            val sourceAfter = sourceBefore.copy(
                                styleVersionId = item.sourceVersionId,
                                lastWrittenContent = item.renderedContent,
                                lastWrittenDigest = sha256Hex(item.renderedContent),
                                followFinalized = item.followFinalized,
                                literalText = item.literalText,
                            )
                            assistant = assistant.copy(
                                promptPreset = assistant.promptPreset.withEntryUpdated(entryId) {
                                    it.copy(content = item.renderedContent)
                                },
                                distillEntrySources = assistant.distillEntrySources + (entryId to sourceAfter),
                            )
                            appliedItems += DistillMergeAppliedItem(
                                itemKey = item.itemKey,
                                styleId = item.styleId,
                                blockId = item.blockId,
                                sourceVersionId = item.sourceVersionId,
                                outcome = DistillMergeAppliedItemOutcome.UPDATED,
                                entryId = entryId,
                                entryName = existing.name ?: item.entryName,
                                contentBefore = existing.content.orEmpty(),
                                contentAfter = item.renderedContent,
                                nameBefore = existing.name,
                                nameAfter = existing.name,
                                enabledBefore = initialEnabledById[entryId],
                                enabledAfter = initialEnabledById[entryId],
                                orderIndexBefore = initialIndexById[entryId],
                                orderIndexAfter = null,
                                sourceBefore = sourceBefore,
                                sourceAfter = sourceAfter,
                            )
                        }
                        DistillMergeConflictResolution.KEEP_BOTH -> {
                            val newEntryId = item.plannedNewEntryId ?: Uuid.random().toString()
                            val newEntry = newPromptTextEntry(
                                name = item.entryName,
                                content = item.renderedContent,
                                identifier = newEntryId,
                                enabled = true,
                            )
                            val detachedSource = sourceBefore.detachedForCopy()
                            val newSource = DistillEntrySource(
                                styleId = item.styleId,
                                blockId = item.blockId,
                                styleVersionId = item.sourceVersionId,
                                lastWrittenContent = item.renderedContent,
                                lastWrittenDigest = sha256Hex(item.renderedContent),
                                followFinalized = item.followFinalized,
                                literalText = item.literalText,
                            )
                            // Insert new copy at insertion anchor (or right after existing if anchor matches).
                            assistant = assistant.copy(
                                promptPreset = assistant.promptPreset.withEntryAdded(newEntry, beforeIdentifier = insertAnchor),
                                distillEntrySources = assistant.distillEntrySources +
                                    (entryId to detachedSource) +
                                    (newEntryId to newSource),
                            )
                            appliedItems += DistillMergeAppliedItem(
                                itemKey = item.itemKey,
                                styleId = item.styleId,
                                blockId = item.blockId,
                                sourceVersionId = item.sourceVersionId,
                                outcome = DistillMergeAppliedItemOutcome.KEPT_BOTH,
                                entryId = newEntryId,
                                entryName = item.entryName,
                                detachedOriginalEntryId = entryId,
                                contentBefore = null,
                                contentAfter = item.renderedContent,
                                nameBefore = null,
                                nameAfter = item.entryName,
                                enabledBefore = null,
                                enabledAfter = true,
                                orderIndexBefore = null,
                                orderIndexAfter = null,
                                sourceBefore = null,
                                sourceAfter = newSource,
                                detachedSourceBefore = sourceBefore,
                                detachedSourceAfter = detachedSource,
                            )
                        }
                        DistillMergeConflictResolution.RE_ADD -> error("Unreachable after validation")
                    }
                }
            }
        }

        val finalLayout = assistant.promptPreset.layout().entries
        val finalIndexById = finalLayout.withIndex().associate { it.value.identifier to it.index }
        val finalEnabledById = finalLayout.associate { it.identifier to it.enabled }
        val finalizedItems = appliedItems.map { item ->
            val id = item.entryId ?: return@map item
            item.copy(
                orderIndexAfter = finalIndexById[id],
                enabledAfter = item.enabledAfter ?: finalEnabledById[id],
            )
        }
        val nextSettings = if (assistant == latest) {
            currentSettings
        } else {
            currentSettings.copy(
                assistants = currentSettings.assistants.map { if (it.id == targetUuid) assistant else it },
            )
        }
        return SettingsApplyPlan.Ready(
            nextSettings = nextSettings,
            appliedItems = finalizedItems,
            targetAssistantName = assistant.name,
            allowConversationSystemPrompt = assistant.allowConversationSystemPrompt,
            createdAssistantSnapshot = null,
            previousSelectedAssistantId = currentSettings.assistantId.toString(),
        )
    }

    private fun skippedItem(item: DistillMergePreviewItem): DistillMergeAppliedItem = DistillMergeAppliedItem(
        itemKey = item.itemKey,
        styleId = item.styleId,
        blockId = item.blockId,
        sourceVersionId = item.sourceVersionId,
        outcome = DistillMergeAppliedItemOutcome.SKIPPED,
        entryId = item.existingEntryId,
        entryName = item.entryName,
    )

    data class MergeLiveCheck(
        val appliedDetected: Boolean,
        val matchedViaReceipt: Boolean,
        val matchedViaStableIds: Boolean,
        val fingerprintMismatch: Boolean,
        val diffs: List<DistillMergeEntryDiff>,
        val targetAssistantName: String,
    )

    /**
     * Strictly verify a merge operation against BOTH the ledger receipt (if present) AND the actual
     * live target assistant entries (content, source metadata, enabled flag, layout position).
     * When the ledger receipt is absent/expired, falls back to stable IDs (`targetAssistantId`,
     * `entryId`, and post-write source markers).
     */
    fun verifyMergeAgainstSettings(
        settings: Settings,
        payload: DistillMergeRecordPayload,
        receipt: SettingsOperationReceipt?,
        expectedSettingsEpoch: Long,
        expectedFingerprint: String,
        allowStableIdMatch: Boolean = true,
        knownAppliedInRoom: Boolean = false,
    ): MergeLiveCheck {
        val targetUuid = Uuid.parseOrNull(payload.preview.targetAssistantId)
        val assistant = targetUuid?.let { settings.getAssistantById(it) }

        val receiptMatched = receipt != null &&
            receipt.epoch == expectedSettingsEpoch &&
            receipt.requestFingerprint == expectedFingerprint
        val fingerprintMismatch = receipt != null &&
            (receipt.epoch != expectedSettingsEpoch || receipt.requestFingerprint != expectedFingerprint)

        if (fingerprintMismatch) {
            return MergeLiveCheck(
                appliedDetected = false,
                matchedViaReceipt = false,
                matchedViaStableIds = false,
                fingerprintMismatch = true,
                diffs = emptyList(),
                targetAssistantName = assistant?.name ?: payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
            )
        }

        val mutatingItems = payload.appliedItems.filter { it.mutatesAssistant() }

        // Stable-ID detection when receipt is missing/evicted or not yet persisted (only for submitted ops).
        val stableIdMatched = if (!allowStableIdMatch) {
            false
        } else when {
            assistant == null -> false
            payload.preview.targetMode == DistillMergeTargetMode.CREATE_NEW -> true
            mutatingItems.isNotEmpty() -> mutatingItems.any { item ->
                val id = item.entryId ?: return@any false
                when (item.outcome) {
                    DistillMergeAppliedItemOutcome.ADDED,
                    DistillMergeAppliedItemOutcome.KEPT_BOTH,
                    DistillMergeAppliedItemOutcome.RE_ADDED,
                    -> assistant.promptPreset.prompts.any { it.identifier == id }
                    DistillMergeAppliedItemOutcome.UPDATED -> {
                        val src = assistant.distillEntrySource(id)
                        src != null && item.sourceAfter != null &&
                            src.styleVersionId == item.sourceAfter.styleVersionId &&
                            src.lastWrittenDigest == item.sourceAfter.lastWrittenDigest
                    }
                    else -> false
                }
            }
            else -> {
                // No committed appliedItems yet (e.g. crash between Settings write and Room update):
                // check plannedNewEntryIds from the preview directly.
                val effective = payload.applyRequest?.let { resolveEffectivePreviewForApply(payload.preview, it) }
                    ?: payload.preview
                effective.items.any { item ->
                    if (!item.selected) return@any false
                    val plannedId = item.plannedNewEntryId
                    when (item.action) {
                        DistillMergeItemAction.ADD_NEW,
                        DistillMergeItemAction.PREVIOUSLY_DELETED,
                        -> plannedId != null && assistant.promptPreset.prompts.any { it.identifier == plannedId }
                        DistillMergeItemAction.CONFLICT_MANUAL_EDIT -> when (item.resolution) {
                            DistillMergeConflictResolution.KEEP_BOTH ->
                                plannedId != null && assistant.promptPreset.prompts.any { it.identifier == plannedId }
                            DistillMergeConflictResolution.REPLACE_EXISTING -> {
                                val src = item.existingEntryId?.let { assistant.distillEntrySource(it) }
                                src != null && src.styleVersionId == item.sourceVersionId &&
                                    src.lastWrittenDigest == sha256Hex(item.renderedContent)
                            }
                            else -> false
                        }
                        DistillMergeItemAction.UPDATE_EXISTING -> {
                            val src = item.existingEntryId?.let { assistant.distillEntrySource(it) }
                            src != null && src.styleVersionId == item.sourceVersionId &&
                                src.lastWrittenDigest == sha256Hex(item.renderedContent)
                        }
                        DistillMergeItemAction.UNCHANGED -> false
                    }
                }
            }
        }

        val appliedDetected = receiptMatched || stableIdMatched
        if (!appliedDetected && !knownAppliedInRoom) {
            return MergeLiveCheck(
                appliedDetected = false,
                matchedViaReceipt = false,
                matchedViaStableIds = false,
                fingerprintMismatch = false,
                diffs = emptyList(),
                targetAssistantName = assistant?.name ?: payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
            )
        }

        val diffs = computePostMergeDiffs(assistant, payload)
        return MergeLiveCheck(
            appliedDetected = appliedDetected || knownAppliedInRoom,
            matchedViaReceipt = receiptMatched,
            matchedViaStableIds = stableIdMatched,
            fingerprintMismatch = false,
            diffs = diffs,
            targetAssistantName = assistant?.name ?: payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
        )
    }

    fun computePostMergeDiffs(
        assistant: Assistant?,
        payload: DistillMergeRecordPayload,
    ): List<DistillMergeEntryDiff> {
        val mutatingItems = payload.appliedItems.filter { it.mutatesAssistant() }
        if (mutatingItems.isEmpty() && payload.applyRequest != null) {
            return computeCrashWindowDiffs(assistant, payload)
        }
        if (assistant == null) {
            if (mutatingItems.isEmpty()) {
                return listOf(
                    DistillMergeEntryDiff(
                        itemKey = payload.preview.targetAssistantId,
                        entryId = payload.preview.targetAssistantId,
                        entryName = payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
                        reason = "target_assistant_deleted",
                        entryExists = false,
                    ),
                )
            }
            return mutatingItems.map { item ->
                DistillMergeEntryDiff(
                    itemKey = item.itemKey,
                    entryId = item.entryId.orEmpty(),
                    entryName = item.entryName,
                    reason = "target_assistant_deleted",
                    expectedContent = item.contentAfter,
                    actualContent = null,
                    expectedEnabled = item.enabledAfter,
                    actualEnabled = null,
                    expectedOrderIndex = item.orderIndexAfter,
                    actualOrderIndex = null,
                    expectedLiteral = item.sourceAfter?.literalText,
                    actualLiteral = null,
                    entryExists = false,
                )
            }
        }

        val layoutEntries = assistant.promptPreset.layout().entries
        val indexById = layoutEntries.withIndex().associate { it.value.identifier to it.index }
        val enabledById = layoutEntries.associate { it.identifier to it.enabled }
        val diffs = ArrayList<DistillMergeEntryDiff>()

        if (payload.preview.targetMode == DistillMergeTargetMode.CREATE_NEW &&
            payload.createdAssistantSnapshot != null &&
            assistant.name != payload.createdAssistantSnapshot.name
        ) {
            diffs += DistillMergeEntryDiff(
                itemKey = "assistant:name",
                entryId = assistant.id.toString(),
                entryName = assistant.name,
                reason = "assistant_renamed",
                expectedContent = payload.createdAssistantSnapshot.name,
                actualContent = assistant.name,
                entryExists = true,
            )
        }

        for (item in mutatingItems) {
            val id = item.entryId ?: continue
            val entry = assistant.promptPreset.prompts.firstOrNull { it.identifier == id }
            if (entry == null) {
                diffs += DistillMergeEntryDiff(
                    itemKey = item.itemKey,
                    entryId = id,
                    entryName = item.entryName,
                    reason = "entry_deleted",
                    expectedContent = item.contentAfter,
                    actualContent = null,
                    expectedEnabled = item.enabledAfter,
                    actualEnabled = null,
                    expectedOrderIndex = item.orderIndexAfter,
                    actualOrderIndex = null,
                    expectedLiteral = item.sourceAfter?.literalText,
                    actualLiteral = null,
                    entryExists = false,
                )
                continue
            }
            val actualContent = entry.content.orEmpty()
            val actualEnabled = enabledById[id] ?: entry.enabled
            val actualOrderIndex = indexById[id]
            val actualSource = assistant.distillEntrySource(id)
            val reasons = ArrayList<String>(4)
            if (item.contentAfter != null && actualContent != item.contentAfter) reasons += "content_changed"
            if (item.enabledAfter != null && actualEnabled != item.enabledAfter) reasons += "enabled_changed"
            if (item.orderIndexAfter != null && actualOrderIndex != item.orderIndexAfter) reasons += "order_changed"
            if (item.sourceAfter != null && actualSource != item.sourceAfter) reasons += "source_or_literal_changed"
            if (reasons.isNotEmpty()) {
                diffs += DistillMergeEntryDiff(
                    itemKey = item.itemKey,
                    entryId = id,
                    entryName = entry.name ?: item.entryName,
                    reason = reasons.joinToString(","),
                    expectedContent = item.contentAfter,
                    actualContent = actualContent,
                    expectedEnabled = item.enabledAfter,
                    actualEnabled = actualEnabled,
                    expectedOrderIndex = item.orderIndexAfter,
                    actualOrderIndex = actualOrderIndex,
                    expectedLiteral = item.sourceAfter?.literalText,
                    actualLiteral = actualSource?.literalText,
                    entryExists = true,
                )
            }
            if (item.outcome == DistillMergeAppliedItemOutcome.KEPT_BOTH && item.detachedOriginalEntryId != null) {
                val origSource = assistant.distillEntrySource(item.detachedOriginalEntryId)
                if (item.detachedSourceAfter != null && origSource != item.detachedSourceAfter) {
                    diffs += DistillMergeEntryDiff(
                        itemKey = "${item.itemKey}:detached",
                        entryId = item.detachedOriginalEntryId,
                        entryName = item.entryName,
                        reason = "detached_original_changed",
                        expectedLiteral = item.detachedSourceAfter.literalText,
                        actualLiteral = origSource?.literalText,
                        entryExists = assistant.promptPreset.prompts.any { it.identifier == item.detachedOriginalEntryId },
                    )
                }
            }
        }
        return diffs
    }

    /**
     * Verifies live assistant entries against the planned [DistillMergeApplyRequest] when a process
     * died between the DataStore commit and finalizing [DistillMergeRecordPayload.appliedItems].
     */
    private fun computeCrashWindowDiffs(
        assistant: Assistant?,
        payload: DistillMergeRecordPayload,
    ): List<DistillMergeEntryDiff> {
        val applyReq = payload.applyRequest ?: return emptyList()
        val effective = resolveEffectivePreviewForApply(payload.preview, applyReq)
        val originalLiteralByKey = payload.preview.items.associate { it.itemKey to it.literalText }
        val originalFollowByKey = payload.preview.items.associate { it.itemKey to it.followFinalized }
        val expectedItems = effective.items.filter { item ->
            item.selected && when (item.action) {
                DistillMergeItemAction.ADD_NEW,
                DistillMergeItemAction.UPDATE_EXISTING,
                DistillMergeItemAction.PREVIOUSLY_DELETED,
                -> true
                DistillMergeItemAction.CONFLICT_MANUAL_EDIT ->
                    item.resolution == DistillMergeConflictResolution.REPLACE_EXISTING ||
                        item.resolution == DistillMergeConflictResolution.KEEP_BOTH
                DistillMergeItemAction.UNCHANGED ->
                    (originalLiteralByKey[item.itemKey] != null &&
                        item.literalText != originalLiteralByKey[item.itemKey]) ||
                        (originalFollowByKey[item.itemKey] != null &&
                            item.followFinalized != originalFollowByKey[item.itemKey])
            }
        }
        if (assistant == null) {
            return expectedItems.map { item ->
                val expectedId = when (item.action) {
                    DistillMergeItemAction.ADD_NEW,
                    DistillMergeItemAction.PREVIOUSLY_DELETED,
                    -> item.plannedNewEntryId.orEmpty()
                    DistillMergeItemAction.CONFLICT_MANUAL_EDIT ->
                        if (item.resolution == DistillMergeConflictResolution.KEEP_BOTH) item.plannedNewEntryId.orEmpty()
                        else item.existingEntryId.orEmpty()
                    else -> item.existingEntryId.orEmpty()
                }
                DistillMergeEntryDiff(
                    itemKey = item.itemKey,
                    entryId = expectedId,
                    entryName = item.entryName,
                    reason = "target_assistant_deleted",
                    expectedContent = item.renderedContent,
                    actualContent = null,
                    expectedLiteral = item.literalText,
                    actualLiteral = null,
                    entryExists = false,
                )
            }
        }
        val diffs = ArrayList<DistillMergeEntryDiff>()
        for (item in expectedItems) {
            val expectedId = when (item.action) {
                DistillMergeItemAction.ADD_NEW,
                DistillMergeItemAction.PREVIOUSLY_DELETED,
                -> item.plannedNewEntryId
                DistillMergeItemAction.CONFLICT_MANUAL_EDIT ->
                    if (item.resolution == DistillMergeConflictResolution.KEEP_BOTH) item.plannedNewEntryId
                    else item.existingEntryId
                else -> item.existingEntryId
            } ?: continue
            val entry = assistant.promptPreset.prompts.firstOrNull { it.identifier == expectedId }
            if (entry == null) {
                diffs += DistillMergeEntryDiff(
                    itemKey = item.itemKey,
                    entryId = expectedId,
                    entryName = item.entryName,
                    reason = "entry_deleted",
                    expectedContent = item.renderedContent,
                    actualContent = null,
                    expectedLiteral = item.literalText,
                    actualLiteral = null,
                    entryExists = false,
                )
                continue
            }
            val actualContent = entry.content.orEmpty()
            val actualSource = assistant.distillEntrySource(expectedId)
            val reasons = ArrayList<String>(2)
            if (actualContent != item.renderedContent) reasons += "content_changed"
            if (actualSource == null ||
                actualSource.styleId != item.styleId ||
                actualSource.blockId != item.blockId ||
                actualSource.styleVersionId != item.sourceVersionId ||
                actualSource.followFinalized != item.followFinalized ||
                actualSource.literalText != item.literalText
            ) {
                reasons += "source_or_literal_changed"
            }
            if (reasons.isNotEmpty()) {
                diffs += DistillMergeEntryDiff(
                    itemKey = item.itemKey,
                    entryId = expectedId,
                    entryName = entry.name ?: item.entryName,
                    reason = reasons.joinToString(","),
                    expectedContent = item.renderedContent,
                    actualContent = actualContent,
                    expectedLiteral = item.literalText,
                    actualLiteral = actualSource?.literalText,
                    entryExists = true,
                )
            }
        }
        return diffs
    }

    data class SettingsUndoPlan(
        val nextSettings: Settings,
        val assistantDeleted: Boolean,
        val assistantKeptBecauseModified: Boolean,
        val items: List<DistillMergeUndoItemResult>,
    )

    /**
     * Selective undo inside [SettingsStore.mutateForDistill]'s write lock:
     * - Only reverts entries still matching their post-merge state.
     * - For [DistillMergeTargetMode.CREATE_NEW], deletes the created assistant ONLY when it still
     *   matches the exact post-merge snapshot; if modified subsequently, keeps the assistant and
     *   selectively reverts only untouched entries.
     */
    fun planUndoInSettings(
        currentSettings: Settings,
        mergePayload: DistillMergeRecordPayload,
    ): SettingsUndoPlan {
        val targetUuid = Uuid.parse(mergePayload.preview.targetAssistantId)
        val currentAssistant = currentSettings.getAssistantById(targetUuid)
        val appliedItems = mergePayload.appliedItems

        if (currentAssistant == null) {
            val results = appliedItems.map { item ->
                if (!item.mutatesAssistant()) {
                    DistillMergeUndoItemResult(
                        itemKey = item.itemKey,
                        entryId = item.entryId,
                        entryName = item.entryName,
                        status = DistillMergeUndoItemStatus.NO_CHANGE,
                    )
                } else {
                    DistillMergeUndoItemResult(
                        itemKey = item.itemKey,
                        entryId = item.entryId,
                        entryName = item.entryName,
                        status = DistillMergeUndoItemStatus.SKIPPED_MISSING,
                        reason = "target_assistant_missing",
                    )
                }
            }
            return SettingsUndoPlan(
                nextSettings = currentSettings,
                assistantDeleted = false,
                assistantKeptBecauseModified = false,
                items = results,
            )
        }

        // Case 1: Newly created assistant — delete whole assistant ONLY if unmodified since creation
        // and removing it leaves at least one assistant.
        if (mergePayload.preview.targetMode == DistillMergeTargetMode.CREATE_NEW) {
            val snapshot = mergePayload.createdAssistantSnapshot
            val remaining = currentSettings.assistants.filterNot { it.id == targetUuid }
            if (snapshot != null && currentAssistant == snapshot && remaining.isNotEmpty()) {
                val restoredSelected = if (currentSettings.assistantId == targetUuid) {
                    val prevSelected = mergePayload.previousSelectedAssistantId?.let { Uuid.parseOrNull(it) }
                    when {
                        prevSelected != null && remaining.any { it.id == prevSelected } -> prevSelected
                        remaining.any { it.id == DEFAULT_ASSISTANT_ID } -> DEFAULT_ASSISTANT_ID
                        else -> remaining.first().id
                    }
                } else {
                    currentSettings.assistantId
                }
                val results = appliedItems.map { item ->
                    DistillMergeUndoItemResult(
                        itemKey = item.itemKey,
                        entryId = item.entryId,
                        entryName = item.entryName,
                        status = if (item.mutatesAssistant()) {
                            DistillMergeUndoItemStatus.REVERTED
                        } else {
                            DistillMergeUndoItemStatus.NO_CHANGE
                        },
                    )
                }
                return SettingsUndoPlan(
                    nextSettings = currentSettings.copy(
                        assistants = remaining,
                        assistantId = restoredSelected,
                    ),
                    assistantDeleted = true,
                    assistantKeptBecauseModified = false,
                    items = results,
                )
            }
            // Assistant was modified after creation: KEEP the assistant and selectively revert untouched entries.
            val (updatedAssistant, results) = revertEntriesSelectively(currentAssistant, appliedItems)
            val nextSettings = if (updatedAssistant == currentAssistant) {
                currentSettings
            } else {
                currentSettings.copy(
                    assistants = currentSettings.assistants.map { if (it.id == targetUuid) updatedAssistant else it },
                )
            }
            return SettingsUndoPlan(
                nextSettings = nextSettings,
                assistantDeleted = false,
                assistantKeptBecauseModified = true,
                items = results,
            )
        }

        // Case 2: Existing assistant — revert only entries still matching post-write state.
        val (updatedAssistant, results) = revertEntriesSelectively(currentAssistant, appliedItems)
        val nextSettings = if (updatedAssistant == currentAssistant) {
            currentSettings
        } else {
            currentSettings.copy(
                assistants = currentSettings.assistants.map { if (it.id == targetUuid) updatedAssistant else it },
            )
        }
        return SettingsUndoPlan(
            nextSettings = nextSettings,
            assistantDeleted = false,
            assistantKeptBecauseModified = false,
            items = results,
        )
    }

    private fun revertEntriesSelectively(
        startAssistant: Assistant,
        appliedItems: List<DistillMergeAppliedItem>,
    ): Pair<Assistant, List<DistillMergeUndoItemResult>> {
        var assistant = startAssistant
        val resultsByKey = LinkedHashMap<String, DistillMergeUndoItemResult>(appliedItems.size)

        for (item in appliedItems.asReversed()) {
            if (!item.mutatesAssistant()) {
                resultsByKey[item.itemKey] = DistillMergeUndoItemResult(
                    itemKey = item.itemKey,
                    entryId = item.entryId,
                    entryName = item.entryName,
                    status = DistillMergeUndoItemStatus.NO_CHANGE,
                )
                continue
            }
            val entryId = item.entryId
            if (entryId == null) {
                resultsByKey[item.itemKey] = DistillMergeUndoItemResult(
                    itemKey = item.itemKey,
                    entryId = null,
                    entryName = item.entryName,
                    status = DistillMergeUndoItemStatus.SKIPPED_MISSING,
                    reason = "missing_entry_id",
                )
                continue
            }
            val entry = assistant.promptPreset.prompts.firstOrNull { it.identifier == entryId }
            val enabledMap = assistant.promptPreset.layout().entries.associate { it.identifier to it.enabled }
            val currentEnabled = enabledMap[entryId] ?: entry?.enabled
            val currentSource = assistant.distillEntrySource(entryId)

            if (entry == null) {
                resultsByKey[item.itemKey] = DistillMergeUndoItemResult(
                    itemKey = item.itemKey,
                    entryId = entryId,
                    entryName = item.entryName,
                    status = DistillMergeUndoItemStatus.SKIPPED_MISSING,
                    reason = "entry_already_removed",
                    diff = DistillMergeEntryDiff(
                        itemKey = item.itemKey,
                        entryId = entryId,
                        entryName = item.entryName,
                        reason = "entry_already_removed",
                        expectedContent = item.contentAfter,
                        actualContent = null,
                        entryExists = false,
                    ),
                )
                continue
            }

            val mismatchReason = entryPostWriteMismatch(entry, currentEnabled, currentSource, item)
            if (mismatchReason != null) {
                resultsByKey[item.itemKey] = DistillMergeUndoItemResult(
                    itemKey = item.itemKey,
                    entryId = entryId,
                    entryName = entry.name ?: item.entryName,
                    status = DistillMergeUndoItemStatus.SKIPPED_MODIFIED,
                    reason = mismatchReason,
                    diff = DistillMergeEntryDiff(
                        itemKey = item.itemKey,
                        entryId = entryId,
                        entryName = entry.name ?: item.entryName,
                        reason = mismatchReason,
                        expectedContent = item.contentAfter,
                        actualContent = entry.content.orEmpty(),
                        expectedEnabled = item.enabledAfter,
                        actualEnabled = currentEnabled,
                        expectedLiteral = item.sourceAfter?.literalText,
                        actualLiteral = currentSource?.literalText,
                        entryExists = true,
                    ),
                )
                continue
            }

            when (item.outcome) {
                DistillMergeAppliedItemOutcome.ADDED -> {
                    assistant = assistant.copy(
                        promptPreset = assistant.promptPreset.withEntryRemoved(entryId),
                        distillEntrySources = assistant.distillEntrySources - entryId,
                    )
                    resultsByKey[item.itemKey] = DistillMergeUndoItemResult(
                        itemKey = item.itemKey,
                        entryId = entryId,
                        entryName = item.entryName,
                        status = DistillMergeUndoItemStatus.REVERTED,
                    )
                }
                DistillMergeAppliedItemOutcome.RE_ADDED -> {
                    val restoredDeleted = if (item.removedDeletedKey != null && item.removedDeletedSource != null) {
                        assistant.distillDeletedSources + (item.removedDeletedKey to item.removedDeletedSource)
                    } else {
                        assistant.distillDeletedSources
                    }
                    assistant = assistant.copy(
                        promptPreset = assistant.promptPreset.withEntryRemoved(entryId),
                        distillEntrySources = assistant.distillEntrySources - entryId,
                        distillDeletedSources = restoredDeleted,
                    )
                    resultsByKey[item.itemKey] = DistillMergeUndoItemResult(
                        itemKey = item.itemKey,
                        entryId = entryId,
                        entryName = item.entryName,
                        status = DistillMergeUndoItemStatus.REVERTED,
                    )
                }
                DistillMergeAppliedItemOutcome.UPDATED -> {
                    val nextSources = if (item.sourceBefore != null) {
                        assistant.distillEntrySources + (entryId to item.sourceBefore)
                    } else {
                        assistant.distillEntrySources - entryId
                    }
                    assistant = assistant.copy(
                        promptPreset = assistant.promptPreset.withEntryUpdated(entryId) {
                            it.copy(content = item.contentBefore.orEmpty())
                        },
                        distillEntrySources = nextSources,
                    )
                    resultsByKey[item.itemKey] = DistillMergeUndoItemResult(
                        itemKey = item.itemKey,
                        entryId = entryId,
                        entryName = entry.name ?: item.entryName,
                        status = DistillMergeUndoItemStatus.REVERTED,
                    )
                }
                DistillMergeAppliedItemOutcome.KEPT_BOTH -> {
                    var nextSources = assistant.distillEntrySources - entryId
                    val origId = item.detachedOriginalEntryId
                    if (origId != null && item.detachedSourceBefore != null) {
                        val origExists = assistant.promptPreset.prompts.any { it.identifier == origId }
                        val origSource = nextSources[origId]
                        if (origExists && origSource == item.detachedSourceAfter) {
                            nextSources = nextSources + (origId to item.detachedSourceBefore)
                        }
                    }
                    assistant = assistant.copy(
                        promptPreset = assistant.promptPreset.withEntryRemoved(entryId),
                        distillEntrySources = nextSources,
                    )
                    resultsByKey[item.itemKey] = DistillMergeUndoItemResult(
                        itemKey = item.itemKey,
                        entryId = entryId,
                        entryName = item.entryName,
                        status = DistillMergeUndoItemStatus.REVERTED,
                    )
                }
                DistillMergeAppliedItemOutcome.KEPT_EXISTING,
                DistillMergeAppliedItemOutcome.UNCHANGED,
                DistillMergeAppliedItemOutcome.SKIPPED,
                -> Unit
            }
        }

        val orderedResults = appliedItems.map { resultsByKey.getValue(it.itemKey) }
        return assistant to orderedResults
    }

    private fun entryPostWriteMismatch(
        entry: PromptEntry,
        currentEnabled: Boolean?,
        currentSource: DistillEntrySource?,
        item: DistillMergeAppliedItem,
    ): String? {
        val reasons = ArrayList<String>(4)
        if (item.contentAfter != null && entry.content.orEmpty() != item.contentAfter) {
            reasons += "content_changed"
        }
        if (item.outcome != DistillMergeAppliedItemOutcome.UPDATED &&
            item.nameAfter != null && entry.name != item.nameAfter
        ) {
            reasons += "name_changed"
        }
        if (item.outcome != DistillMergeAppliedItemOutcome.UPDATED &&
            (entry.role ?: PromptRole.SYSTEM) != PromptRole.SYSTEM
        ) {
            reasons += "role_changed"
        }
        if (item.outcome != DistillMergeAppliedItemOutcome.UPDATED &&
            (entry.injectionPosition ?: 0) != 0
        ) {
            reasons += "placement_changed"
        }
        if (item.enabledAfter != null && currentEnabled != item.enabledAfter) {
            reasons += "enabled_changed"
        }
        if (item.sourceAfter != null && currentSource != item.sourceAfter) {
            reasons += "source_or_literal_changed"
        }
        return if (reasons.isEmpty()) null else reasons.joinToString(",")
    }

    fun computePostUndoDiffs(
        settings: Settings,
        mergePayload: DistillMergeRecordPayload,
        undoPayload: DistillMergeUndoRecordPayload,
    ): List<DistillMergeEntryDiff> {
        val targetUuid = Uuid.parseOrNull(undoPayload.targetAssistantId)
        val assistant = targetUuid?.let { settings.getAssistantById(it) }
        val diffs = ArrayList<DistillMergeEntryDiff>()

        if (undoPayload.assistantDeleted) {
            if (assistant != null) {
                diffs += DistillMergeEntryDiff(
                    itemKey = undoPayload.targetAssistantId,
                    entryId = undoPayload.targetAssistantId,
                    entryName = assistant.name,
                    reason = "deleted_assistant_recreated",
                    entryExists = true,
                )
            }
            return diffs
        }

        val appliedByKey = mergePayload.appliedItems.associateBy { it.itemKey }
        for (itemResult in undoPayload.items) {
            if (itemResult.status != DistillMergeUndoItemStatus.REVERTED) continue
            val applied = appliedByKey[itemResult.itemKey] ?: continue
            val id = applied.entryId ?: continue
            val liveEntry = assistant?.promptPreset?.prompts?.firstOrNull { it.identifier == id }
            when (applied.outcome) {
                DistillMergeAppliedItemOutcome.ADDED,
                DistillMergeAppliedItemOutcome.RE_ADDED,
                DistillMergeAppliedItemOutcome.KEPT_BOTH,
                -> {
                    if (liveEntry != null) {
                        diffs += DistillMergeEntryDiff(
                            itemKey = applied.itemKey,
                            entryId = id,
                            entryName = liveEntry.name ?: applied.entryName,
                            reason = "reverted_entry_reappeared",
                            expectedContent = null,
                            actualContent = liveEntry.content,
                            entryExists = true,
                        )
                    }
                }
                DistillMergeAppliedItemOutcome.UPDATED -> {
                    if (liveEntry == null) {
                        diffs += DistillMergeEntryDiff(
                            itemKey = applied.itemKey,
                            entryId = id,
                            entryName = applied.entryName,
                            reason = "restored_entry_deleted",
                            expectedContent = applied.contentBefore,
                            actualContent = null,
                            entryExists = false,
                        )
                    } else {
                        val liveContent = liveEntry.content.orEmpty()
                        val liveSource = assistant.distillEntrySource(id)
                        if (liveContent != applied.contentBefore.orEmpty() ||
                            (applied.sourceBefore != null && liveSource != applied.sourceBefore)
                        ) {
                            diffs += DistillMergeEntryDiff(
                                itemKey = applied.itemKey,
                                entryId = id,
                                entryName = liveEntry.name ?: applied.entryName,
                                reason = "restored_entry_subsequently_modified",
                                expectedContent = applied.contentBefore,
                                actualContent = liveContent,
                                expectedLiteral = applied.sourceBefore?.literalText,
                                actualLiteral = liveSource?.literalText,
                                entryExists = true,
                            )
                        }
                    }
                }
                else -> Unit
            }
        }
        return diffs
    }

    fun DistillMergeAppliedItem.mutatesAssistant(): Boolean = when (outcome) {
        DistillMergeAppliedItemOutcome.ADDED,
        DistillMergeAppliedItemOutcome.UPDATED,
        DistillMergeAppliedItemOutcome.KEPT_BOTH,
        DistillMergeAppliedItemOutcome.RE_ADDED,
        -> true
        DistillMergeAppliedItemOutcome.KEPT_EXISTING,
        DistillMergeAppliedItemOutcome.UNCHANGED,
        DistillMergeAppliedItemOutcome.SKIPPED,
        -> false
    }
}
