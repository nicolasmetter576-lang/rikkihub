package me.rerere.rikkihub.ui.pages.distill

import me.rerere.rikkihub.data.distill.DistillMergeAdjacentContext
import me.rerere.rikkihub.data.distill.DistillMergeApplyRequest
import me.rerere.rikkihub.data.distill.DistillMergeApplyResult
import me.rerere.rikkihub.data.distill.DistillMergeConflictResolution
import me.rerere.rikkihub.data.distill.DistillMergeDefaults
import me.rerere.rikkihub.data.distill.DistillMergeItemAction
import me.rerere.rikkihub.data.distill.DistillMergeItemChoice
import me.rerere.rikkihub.data.distill.DistillMergePreview
import me.rerere.rikkihub.data.distill.DistillMergePreviewItem
import me.rerere.rikkihub.data.distill.DistillMergePreviewRequest
import me.rerere.rikkihub.data.distill.DistillMergeSourceSpec
import me.rerere.rikkihub.data.distill.DistillMergeTargetMode
import me.rerere.rikkihub.data.distill.DistillMergeTargetSpec
import me.rerere.rikkihub.data.distill.DistillMergeUndoRequest
import me.rerere.rikkihub.data.distill.DistillMergeUndoResult
import me.rerere.rikkihub.data.distill.DistillMergeVersionMode
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.model.Assistant

/** Lightweight version/finalization snapshot for a source style used to detect stale previews. */
internal data class DistillMergeSourceSnapshot(
    val styleId: String,
    val revision: Long?,
    val finalizedVersionId: String?,
    val finalizedBlockVersions: Map<String, String>,
)

/**
 * Canonical input identity for a merge preview request.
 * Any change to target, version, insertion position, or effective source inputs produces a
 * different identity and immediately invalidates any prior server-issued commit credential.
 */
internal data class DistillMergePreviewIdentity(
    val sources: List<DistillMergeSourceSpec>,
    val sourceSnapshots: List<DistillMergeSourceSnapshot>,
    val targetMode: DistillMergeTargetMode,
    val targetAssistantId: String?,
    val insertBeforeIdentifier: String?,
) {
    /** Verifies that a server-returned preview actually belongs to this requested target/source/position identity. */
    fun matchesPreview(preview: DistillMergePreview): Boolean {
        if (preview.operationId.isBlank()) return false
        if (preview.targetMode != targetMode) return false
        when (targetMode) {
            DistillMergeTargetMode.EXISTING -> {
                val expectedId = targetAssistantId ?: return false
                if (!preview.targetAssistantId.equals(expectedId, ignoreCase = true)) return false
                if (insertBeforeIdentifier != null) {
                    val requestedSlotExists = preview.adjacent.layoutSlots.any {
                        it.identifier == insertBeforeIdentifier
                    }
                    if (requestedSlotExists && preview.adjacent.insertBeforeIdentifier != insertBeforeIdentifier) {
                        return false
                    }
                }
            }
            DistillMergeTargetMode.CREATE_NEW -> {
                if (preview.targetAssistantId.isBlank()) return false
            }
        }
        if (sources.isEmpty() || preview.items.isEmpty()) return false
        val specsByStyle = sources.groupBy { it.styleId }
        return preview.items.all { item ->
            val matchingSpecs = specsByStyle[item.styleId] ?: return@all false
            matchingSpecs.any { spec ->
                spec.versionMode == item.sourceVersionMode &&
                    (spec.versionMode != DistillMergeVersionMode.SPECIFIC_VERSION ||
                        spec.versionId == null ||
                        spec.versionId == item.sourceVersionId) &&
                    (spec.blockIds == null || item.blockId in spec.blockIds)
            }
        }
    }
}

/**
 * Server-verified commit credential bound to one preview request sequence and input identity.
 * Detached synchronously whenever inputs change or a request fails/conflicts/expires.
 */
internal data class BoundMergePreview(
    val requestSeq: Long,
    val identity: DistillMergePreviewIdentity,
    val preview: DistillMergePreview,
)

/** Read-only rendered draft text retained for inspection/copying without any commit credential. */
internal data class DistillMergeRetainedItem(
    val itemKey: String,
    val label: String,
    val renderedContent: String,
    val selected: Boolean,
)

/** Baseline action/content recorded from the last verified preview on the same target assistant. */
internal data class MergePreviewItemBaseline(
    val action: DistillMergeItemAction,
    val currentAssistantContent: String?,
)

/**
 * Pure UI state for the mobile independent merge flow (`MergeSheet`).
 * Keeps commit credentials strictly isolated in [boundPreview] (verified by sequence number and
 * [DistillMergePreviewIdentity]), while preserving user selections and read-only [retainedDraftItems]
 * across preview failures, conflicts, expirations, and in-place retries.
 */
internal data class DistillMergeSheetState(
    val targetMode: DistillMergeTargetMode,
    val selectedAssistantId: String?,
    val newAssistantName: String,
    val newAssistantNameDirty: Boolean = false,
    val newAssistantIdentityPrompt: String = DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY,
    val newAssistantIdentityDirty: Boolean = false,
    val versionMode: DistillMergeVersionMode,
    val insertBeforeIdentifier: String? = null,
    val orderedItemKeys: List<String> = emptyList(),
    val itemChoices: Map<String, DistillMergeItemChoice> = emptyMap(),
    val followByKey: Map<String, Boolean> = emptyMap(),
    val replaceByKey: Map<String, String> = emptyMap(),
    val itemBaselines: Map<String, MergePreviewItemBaseline> = emptyMap(),
    val activePreviewSeq: Long = 0L,
    val boundPreview: BoundMergePreview? = null,
    val retainedAdjacent: DistillMergeAdjacentContext? = null,
    val retainedDraftItems: List<DistillMergeRetainedItem> = emptyList(),
    val loadingPreview: Boolean = true,
    val previewError: String? = null,
    val applying: Boolean = false,
    val activeApplyOperationId: String? = null,
    val applyResult: DistillMergeApplyResult? = null,
    val undoing: Boolean = false,
    val activeUndoMergeOperationId: String? = null,
    val undoResult: DistillMergeUndoResult? = null,
    val undoError: String? = null,
) {
    fun currentPreviewIdentity(
        baseSources: List<DistillMergeSourceSpec>,
        sourceSnapshots: List<DistillMergeSourceSnapshot>,
    ): DistillMergePreviewIdentity = DistillMergePreviewIdentity(
        sources = resolvedPreviewSources(baseSources, versionMode),
        sourceSnapshots = sourceSnapshots,
        targetMode = targetMode,
        targetAssistantId = if (targetMode == DistillMergeTargetMode.EXISTING) {
            canonicalAssistantId(selectedAssistantId)
        } else {
            null
        },
        insertBeforeIdentifier = if (targetMode == DistillMergeTargetMode.EXISTING) {
            insertBeforeIdentifier
        } else {
            null
        },
    )

    /** Returns the bound preview ONLY if it matches the latest sequence AND current input identity. */
    fun verifiedPreview(identity: DistillMergePreviewIdentity): DistillMergePreview? {
        val bound = boundPreview ?: return null
        if (bound.requestSeq != activePreviewSeq) return null
        if (bound.identity != identity) return null
        if (!identity.matchesPreview(bound.preview)) return null
        return bound.preview
    }

    fun effectiveItems(identity: DistillMergePreviewIdentity): List<DistillMergePreviewItem> {
        val currentPreview = verifiedPreview(identity) ?: return emptyList()
        return applyLocalChoices(currentPreview, itemChoices, orderedItemKeys)
    }

    fun follows(item: DistillMergePreviewItem): Boolean =
        item.sourceVersionMode == DistillMergeVersionMode.FINALIZED &&
            (followByKey[item.itemKey] ?: (item.existingEntryId == null || item.followFinalized))

    fun allFollowFinalized(identity: DistillMergePreviewIdentity): Boolean {
        val finalizedItems = effectiveItems(identity).filter {
            it.sourceVersionMode == DistillMergeVersionMode.FINALIZED
        }
        if (finalizedItems.isEmpty()) return followByKey.values.all { it }
        return finalizedItems.all { follows(it) }
    }

    fun withFollowAll(
        identity: DistillMergePreviewIdentity,
        enabled: Boolean,
    ): DistillMergeSheetState {
        val finalizedItems = effectiveItems(identity).filter {
            it.sourceVersionMode == DistillMergeVersionMode.FINALIZED
        }
        if (finalizedItems.isEmpty()) return this
        val updates = finalizedItems.associate { it.itemKey to enabled }
        return copy(followByKey = followByKey + updates)
    }

    fun selectedCount(identity: DistillMergePreviewIdentity): Int =
        effectiveItems(identity).count { it.selected }

    fun hasUnresolvedConflicts(identity: DistillMergePreviewIdentity): Boolean =
        effectiveItems(identity).any { item ->
            item.selected &&
                item.action == DistillMergeItemAction.CONFLICT_MANUAL_EDIT &&
                item.resolution == null
        }

    fun canSubmit(identity: DistillMergePreviewIdentity): Boolean {
        val currentPreview = verifiedPreview(identity) ?: return false
        if (loadingPreview || applying || undoing || applyResult != null || previewError != null) return false
        val items = applyLocalChoices(currentPreview, itemChoices, orderedItemKeys)
        val anySelected = items.any { it.selected }
        val unresolved = items.any { item ->
            item.selected &&
                item.action == DistillMergeItemAction.CONFLICT_MANUAL_EDIT &&
                item.resolution == null
        }
        return anySelected && !unresolved
    }

    fun showStyleNameOnCards(identity: DistillMergePreviewIdentity): Boolean =
        effectiveItems(identity).mapTo(HashSet()) { it.styleId }.size > 1

    /**
     * Builds a fresh preview request without reusing any previous `operationId`.
     * Local item choices are merged client-side after verifying the server's latest action/content,
     * so stale selections can never auto-resurrect a deleted entry or skip a new conflict.
     */
    fun buildPreviewRequest(
        baseSources: List<DistillMergeSourceSpec>,
    ): DistillMergePreviewRequest {
        val sources = resolvedPreviewSources(baseSources, versionMode)
        val target = when (targetMode) {
            DistillMergeTargetMode.EXISTING -> DistillMergeTargetSpec(
                mode = DistillMergeTargetMode.EXISTING,
                assistantId = selectedAssistantId,
            )
            DistillMergeTargetMode.CREATE_NEW -> DistillMergeTargetSpec(
                mode = DistillMergeTargetMode.CREATE_NEW,
                newAssistantName = newAssistantName.takeIf { it.isNotBlank() },
                newAssistantIdentityPrompt = newAssistantIdentityPrompt,
            )
        }
        return DistillMergePreviewRequest(
            sources = sources,
            target = target,
            insertBeforeIdentifier = if (targetMode == DistillMergeTargetMode.EXISTING) {
                insertBeforeIdentifier
            } else {
                null
            },
            orderedItemKeys = orderedItemKeys.takeIf { it.isNotEmpty() },
            itemChoices = emptyList(),
            baseOperationId = null,
        )
    }

    /**
     * Builds an apply request bound strictly to the verified preview for [identity].
     * Returns null whenever the commit credential is absent, loading, failed, or mismatched.
     */
    fun buildApplyRequest(identity: DistillMergePreviewIdentity): DistillMergeApplyRequest? {
        if (!canSubmit(identity)) return null
        val currentPreview = verifiedPreview(identity) ?: return null
        val items = applyLocalChoices(currentPreview, itemChoices, orderedItemKeys)
        return DistillMergeApplyRequest(
            operationId = currentPreview.operationId,
            newAssistantName = if (currentPreview.targetMode == DistillMergeTargetMode.CREATE_NEW) {
                newAssistantName.trim().ifEmpty { currentPreview.targetAssistantName }
            } else {
                null
            },
            newAssistantIdentityPrompt = if (currentPreview.targetMode == DistillMergeTargetMode.CREATE_NEW) {
                newAssistantIdentityPrompt
            } else {
                null
            },
            insertBeforeIdentifier = if (currentPreview.targetMode == DistillMergeTargetMode.EXISTING) {
                currentPreview.adjacent.insertBeforeIdentifier
            } else {
                null
            },
            orderedItemKeys = items.map { it.itemKey },
            itemChoices = items.map { item ->
                DistillMergeItemChoice(
                    itemKey = item.itemKey,
                    selected = item.selected,
                    resolution = item.resolution,
                    literalText = item.literalText,
                    followFinalized = follows(item),
                    replaceEntryId = replaceByKey[item.itemKey],
                )
            },
        )
    }

    fun buildUndoRequest(): DistillMergeUndoRequest? {
        val result = applyResult ?: return null
        if (!result.canUndo) return null
        return DistillMergeUndoRequest(
            mergeOperationId = result.operationId,
            undoOperationId = result.undoOperationId,
        )
    }

    fun withTargetModeSelected(
        nextMode: DistillMergeTargetMode,
        fallbackAssistantId: String?,
        nextSeq: Long,
    ): DistillMergeSheetState = copy(
        targetMode = nextMode,
        selectedAssistantId = fallbackAssistantId,
        insertBeforeIdentifier = null,
        itemChoices = emptyMap(),
        followByKey = emptyMap(),
        replaceByKey = emptyMap(),
        itemBaselines = emptyMap(),
        activePreviewSeq = nextSeq,
        boundPreview = null,
        retainedAdjacent = null,
        loadingPreview = nextMode == DistillMergeTargetMode.CREATE_NEW || fallbackAssistantId != null,
        previewError = null,
        applyResult = null,
        undoResult = null,
        undoError = null,
    )

    fun withAssistantSelected(
        nextAssistantId: String?,
        nextSeq: Long,
    ): DistillMergeSheetState = copy(
        selectedAssistantId = nextAssistantId,
        insertBeforeIdentifier = null,
        itemChoices = emptyMap(),
        followByKey = emptyMap(),
        replaceByKey = emptyMap(),
        itemBaselines = emptyMap(),
        activePreviewSeq = nextSeq,
        boundPreview = null,
        retainedAdjacent = null,
        loadingPreview = nextAssistantId != null,
        previewError = null,
        applyResult = null,
        undoResult = null,
        undoError = null,
    )

    fun withVersionModeSelected(
        nextVersionMode: DistillMergeVersionMode,
        nextSeq: Long,
    ): DistillMergeSheetState = copy(
        versionMode = nextVersionMode,
        activePreviewSeq = nextSeq,
        boundPreview = null,
        loadingPreview = true,
        previewError = null,
        applyResult = null,
        undoResult = null,
        undoError = null,
    )

    fun withInsertBeforeSelected(
        anchor: String?,
        nextSeq: Long,
    ): DistillMergeSheetState = copy(
        insertBeforeIdentifier = anchor,
        activePreviewSeq = nextSeq,
        boundPreview = null,
        loadingPreview = true,
        previewError = null,
        applyResult = null,
        undoResult = null,
        undoError = null,
    )

    fun withFreshPreviewRequested(nextSeq: Long): DistillMergeSheetState = copy(
        activePreviewSeq = nextSeq,
        boundPreview = null,
        loadingPreview = targetMode == DistillMergeTargetMode.CREATE_NEW || selectedAssistantId != null,
        previewError = null,
        applyResult = null,
        undoResult = null,
        undoError = null,
    )

    fun withPreviewStarted(requestSeq: Long): DistillMergeSheetState = copy(
        activePreviewSeq = requestSeq,
        boundPreview = null,
        loadingPreview = true,
        previewError = null,
    )

    fun withNoTargetAssistant(requestSeq: Long): DistillMergeSheetState {
        if (requestSeq != activePreviewSeq) return this
        return copy(
            boundPreview = null,
            retainedAdjacent = null,
            loadingPreview = false,
            previewError = null,
        )
    }

    fun withPreviewFailed(
        requestSeq: Long,
        errorMessage: String,
    ): DistillMergeSheetState {
        if (requestSeq != activePreviewSeq) return this
        return copy(
            boundPreview = null,
            loadingPreview = false,
            previewError = errorMessage,
        )
    }

    fun withPreviewLoaded(
        requestSeq: Long,
        identity: DistillMergePreviewIdentity,
        next: DistillMergePreview,
    ): DistillMergeSheetState {
        if (requestSeq != activePreviewSeq) return this
        if (!identity.matchesPreview(next)) return this

        val nextKeys = next.items.map { it.itemKey }
        val validKeySet = nextKeys.toHashSet()
        val mergedOrder = buildList(nextKeys.size) {
            val seen = HashSet<String>(nextKeys.size)
            for (key in orderedItemKeys) {
                if (key in validKeySet && seen.add(key)) add(key)
            }
            for (key in nextKeys) {
                if (seen.add(key)) add(key)
            }
        }

        // Preserve still-valid local choices without resurrecting newly deleted items or skipping new edits.
        val mergedChoices = buildMap {
            for (item in next.items) {
                val prev = itemChoices[item.itemKey] ?: continue
                val prevBaseline = itemBaselines[item.itemKey]
                when (item.action) {
                    DistillMergeItemAction.CONFLICT_MANUAL_EDIT -> {
                        val sameConflictContent =
                            prevBaseline?.action == DistillMergeItemAction.CONFLICT_MANUAL_EDIT &&
                                prevBaseline.currentAssistantContent == item.currentAssistantContent
                        val resolution = if (sameConflictContent) {
                            prev.resolution?.takeIf { it != DistillMergeConflictResolution.RE_ADD }
                                ?: item.resolution
                        } else {
                            item.resolution
                        }
                        put(
                            item.itemKey,
                            DistillMergeItemChoice(
                                itemKey = item.itemKey,
                                selected = prev.selected ?: item.selected,
                                resolution = resolution,
                                literalText = prev.literalText ?: item.literalText,
                            ),
                        )
                    }
                    DistillMergeItemAction.PREVIOUSLY_DELETED -> {
                        val explicitlyReAdded =
                            prevBaseline?.action == DistillMergeItemAction.PREVIOUSLY_DELETED &&
                                prev.resolution == DistillMergeConflictResolution.RE_ADD &&
                                prev.selected != false
                        put(
                            item.itemKey,
                            DistillMergeItemChoice(
                                itemKey = item.itemKey,
                                selected = explicitlyReAdded,
                                resolution = if (explicitlyReAdded) DistillMergeConflictResolution.RE_ADD else null,
                                literalText = prev.literalText ?: item.literalText,
                            ),
                        )
                    }
                    else -> {
                        put(
                            item.itemKey,
                            DistillMergeItemChoice(
                                itemKey = item.itemKey,
                                selected = prev.selected ?: item.selected,
                                resolution = null,
                                literalText = prev.literalText ?: item.literalText,
                            ),
                        )
                    }
                }
            }
        }

        val nextBaselines = next.items.associate { item ->
            item.itemKey to MergePreviewItemBaseline(
                action = item.action,
                currentAssistantContent = item.currentAssistantContent,
            )
        }
        val effective = applyLocalChoices(next, mergedChoices, mergedOrder)

        val nextItemsByKey = next.items.associateBy { it.itemKey }
        val replaceableSlotIds = next.adjacent.layoutSlots
            .filter { it.replaceableContent != null }
            .mapTo(HashSet()) { it.identifier }
        val preservedFollow = followByKey.filterKeys { key ->
            nextItemsByKey[key]?.sourceVersionMode == DistillMergeVersionMode.FINALIZED
        }
        val preservedReplace = replaceByKey.filter { (key, slotId) ->
            nextItemsByKey[key]?.action == DistillMergeItemAction.ADD_NEW && slotId in replaceableSlotIds
        }

        return copy(
            boundPreview = BoundMergePreview(
                requestSeq = requestSeq,
                identity = identity,
                preview = next,
            ),
            retainedAdjacent = if (next.targetMode == DistillMergeTargetMode.EXISTING) next.adjacent else null,
            retainedDraftItems = effective.toRetainedDraftItems(),
            loadingPreview = false,
            previewError = null,
            orderedItemKeys = mergedOrder,
            itemChoices = mergedChoices,
            followByKey = preservedFollow,
            replaceByKey = preservedReplace,
            itemBaselines = nextBaselines,
            newAssistantName = if (newAssistantNameDirty || next.targetMode != DistillMergeTargetMode.CREATE_NEW) {
                newAssistantName
            } else {
                next.targetAssistantName
            },
            newAssistantIdentityPrompt = if (newAssistantIdentityDirty || next.targetMode != DistillMergeTargetMode.CREATE_NEW) {
                newAssistantIdentityPrompt
            } else {
                next.newAssistantIdentityPrompt ?: DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY
            },
        )
    }

    fun withApplyStarted(operationId: String): DistillMergeSheetState = copy(
        applying = true,
        activeApplyOperationId = operationId,
        previewError = null,
        applyResult = null,
        undoResult = null,
        undoError = null,
    )

    fun withApplyCompleted(
        operationId: String,
        result: DistillMergeApplyResult,
    ): DistillMergeSheetState {
        if (activeApplyOperationId != operationId) return this
        val nextRetained = result.retainedPreview?.items?.toRetainedDraftItems()
            ?: retainedDraftItems
        return copy(
            applying = false,
            activeApplyOperationId = null,
            boundPreview = null,
            retainedDraftItems = nextRetained,
            applyResult = result,
            undoResult = null,
            undoError = null,
        )
    }

    fun withApplyFailed(
        operationId: String,
        errorMessage: String,
    ): DistillMergeSheetState {
        if (activeApplyOperationId != operationId) return this
        return copy(
            applying = false,
            activeApplyOperationId = null,
            boundPreview = null,
            previewError = errorMessage,
        )
    }

    fun withUndoStarted(mergeOperationId: String): DistillMergeSheetState = copy(
        undoing = true,
        activeUndoMergeOperationId = mergeOperationId,
        undoError = null,
    )

    fun withUndoCompleted(
        mergeOperationId: String,
        result: DistillMergeUndoResult,
    ): DistillMergeSheetState {
        if (activeUndoMergeOperationId != mergeOperationId || applyResult?.operationId != mergeOperationId) {
            return this
        }
        val nextRetained = result.retainedPreview?.items?.toRetainedDraftItems()
            ?: retainedDraftItems
        return copy(
            undoing = false,
            activeUndoMergeOperationId = null,
            retainedDraftItems = nextRetained,
            undoResult = result,
            undoError = null,
        )
    }

    fun withUndoFailed(
        mergeOperationId: String,
        errorMessage: String,
    ): DistillMergeSheetState {
        if (activeUndoMergeOperationId != mergeOperationId || applyResult?.operationId != mergeOperationId) {
            return this
        }
        return copy(
            undoing = false,
            activeUndoMergeOperationId = null,
            undoError = errorMessage,
        )
    }

    fun toggleItemSelected(
        identity: DistillMergePreviewIdentity,
        itemKey: String,
        selected: Boolean,
    ): DistillMergeSheetState {
        val currentPreview = verifiedPreview(identity) ?: return this
        val item = applyLocalChoices(currentPreview, itemChoices, orderedItemKeys)
            .firstOrNull { it.itemKey == itemKey } ?: return this
        val existing = itemChoices[itemKey]
        val nextChoice = when (item.action) {
            DistillMergeItemAction.PREVIOUSLY_DELETED -> DistillMergeItemChoice(
                itemKey = itemKey,
                selected = selected,
                resolution = if (selected) DistillMergeConflictResolution.RE_ADD else null,
                literalText = existing?.literalText ?: item.literalText,
            )
            DistillMergeItemAction.CONFLICT_MANUAL_EDIT -> DistillMergeItemChoice(
                itemKey = itemKey,
                selected = selected,
                resolution = existing?.resolution ?: item.resolution,
                literalText = existing?.literalText ?: item.literalText,
            )
            else -> DistillMergeItemChoice(
                itemKey = itemKey,
                selected = selected,
                resolution = null,
                literalText = existing?.literalText ?: item.literalText,
            )
        }
        val nextChoices = itemChoices + (itemKey to nextChoice)
        return copy(
            itemChoices = nextChoices,
            retainedDraftItems = applyLocalChoices(currentPreview, nextChoices, orderedItemKeys).toRetainedDraftItems(),
        )
    }

    fun selectConflictResolution(
        identity: DistillMergePreviewIdentity,
        itemKey: String,
        resolution: DistillMergeConflictResolution,
    ): DistillMergeSheetState {
        val currentPreview = verifiedPreview(identity) ?: return this
        val item = applyLocalChoices(currentPreview, itemChoices, orderedItemKeys)
            .firstOrNull { it.itemKey == itemKey } ?: return this
        val existing = itemChoices[itemKey]
        val nextChoice = DistillMergeItemChoice(
            itemKey = itemKey,
            selected = true,
            resolution = resolution,
            literalText = existing?.literalText ?: item.literalText,
        )
        val nextChoices = itemChoices + (itemKey to nextChoice)
        return copy(
            itemChoices = nextChoices,
            retainedDraftItems = applyLocalChoices(currentPreview, nextChoices, orderedItemKeys).toRetainedDraftItems(),
        )
    }

    fun toggleItemLiteral(
        identity: DistillMergePreviewIdentity,
        itemKey: String,
        literal: Boolean,
    ): DistillMergeSheetState {
        val currentPreview = verifiedPreview(identity) ?: return this
        val item = applyLocalChoices(currentPreview, itemChoices, orderedItemKeys)
            .firstOrNull { it.itemKey == itemKey } ?: return this
        val existing = itemChoices[itemKey]
        val nextChoice = DistillMergeItemChoice(
            itemKey = itemKey,
            selected = existing?.selected ?: item.selected,
            resolution = existing?.resolution ?: item.resolution,
            literalText = literal,
        )
        return copy(itemChoices = itemChoices + (itemKey to nextChoice))
    }

    fun moveItem(
        identity: DistillMergePreviewIdentity,
        itemKey: String,
        delta: Int,
    ): DistillMergeSheetState {
        val currentPreview = verifiedPreview(identity) ?: return this
        val currentOrder = applyLocalChoices(currentPreview, itemChoices, orderedItemKeys)
            .map { it.itemKey }
            .toMutableList()
        val from = currentOrder.indexOf(itemKey)
        if (from < 0) return this
        val to = (from + delta).coerceIn(0, currentOrder.lastIndex)
        if (to == from) return this
        currentOrder.add(to, currentOrder.removeAt(from))
        return copy(
            orderedItemKeys = currentOrder,
            retainedDraftItems = applyLocalChoices(currentPreview, itemChoices, currentOrder).toRetainedDraftItems(),
        )
    }

    /**
     * Resets item selection to active non-empty defaults; explicitly deleted tombstones
     * (`defaultSelected == false`) are NEVER auto-resurrected.
     */
    fun selectActiveDefaults(identity: DistillMergePreviewIdentity): DistillMergeSheetState {
        val currentPreview = verifiedPreview(identity) ?: return this
        val items = applyLocalChoices(currentPreview, itemChoices, orderedItemKeys)
        if (items.isEmpty()) return this
        val nextChoices = LinkedHashMap<String, DistillMergeItemChoice>(items.size)
        for (item in items) {
            val existing = itemChoices[item.itemKey]
            val selected = item.defaultSelected
            nextChoices[item.itemKey] = DistillMergeItemChoice(
                itemKey = item.itemKey,
                selected = selected,
                resolution = if (item.action == DistillMergeItemAction.PREVIOUSLY_DELETED) {
                    null
                } else {
                    existing?.resolution ?: item.resolution
                },
                literalText = existing?.literalText ?: item.literalText,
            )
        }
        return copy(
            itemChoices = nextChoices,
            retainedDraftItems = applyLocalChoices(currentPreview, nextChoices, orderedItemKeys).toRetainedDraftItems(),
        )
    }
}

internal fun canonicalAssistantId(id: String?): String? =
    id?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

internal fun resolvedPreviewSources(
    baseSources: List<DistillMergeSourceSpec>,
    versionMode: DistillMergeVersionMode,
): List<DistillMergeSourceSpec> = baseSources.map { spec ->
    if (spec.versionMode == DistillMergeVersionMode.SPECIFIC_VERSION && spec.versionId != null) {
        spec
    } else {
        spec.copy(versionMode = versionMode, versionId = null)
    }
}

internal fun buildMergeSourceSnapshots(
    baseSources: List<DistillMergeSourceSpec>,
    styles: List<DistillStyleSummary>,
    activeStyleDetail: DistillStyleDetail?,
): List<DistillMergeSourceSnapshot> {
    if (baseSources.isEmpty()) return emptyList()
    val stylesById = styles.associateBy { it.id }
    val seen = HashSet<String>(baseSources.size)
    return baseSources.mapNotNull { spec ->
        if (!seen.add(spec.styleId)) return@mapNotNull null
        val summary = stylesById[spec.styleId]
        val detail = activeStyleDetail?.takeIf { it.id == spec.styleId }
        if (detail != null && (summary == null || detail.revision >= summary.revision)) {
            DistillMergeSourceSnapshot(
                styleId = spec.styleId,
                revision = detail.revision,
                finalizedVersionId = detail.finalizedVersionId,
                finalizedBlockVersions = detail.finalizedBlockVersions,
            )
        } else {
            DistillMergeSourceSnapshot(
                styleId = spec.styleId,
                revision = summary?.revision,
                finalizedVersionId = summary?.finalizedVersionId,
                finalizedBlockVersions = summary?.finalizedBlockVersions.orEmpty(),
            )
        }
    }
}

private fun applyLocalChoices(
    preview: DistillMergePreview,
    itemChoices: Map<String, DistillMergeItemChoice>,
    orderedItemKeys: List<String>,
): List<DistillMergePreviewItem> {
    val updated = preview.items.map { item ->
        val choice = itemChoices[item.itemKey] ?: return@map item
        when (item.action) {
            DistillMergeItemAction.PREVIOUSLY_DELETED -> {
                val wantsReAdd = choice.resolution == DistillMergeConflictResolution.RE_ADD &&
                    choice.selected != false
                item.copy(
                    selected = wantsReAdd,
                    resolution = if (wantsReAdd) DistillMergeConflictResolution.RE_ADD else null,
                    literalText = choice.literalText ?: item.literalText,
                )
            }
            DistillMergeItemAction.CONFLICT_MANUAL_EDIT -> item.copy(
                selected = choice.selected ?: item.selected,
                resolution = choice.resolution ?: item.resolution,
                literalText = choice.literalText ?: item.literalText,
            )
            else -> item.copy(
                selected = choice.selected ?: item.selected,
                literalText = choice.literalText ?: item.literalText,
            )
        }
    }
    if (orderedItemKeys.isEmpty()) return updated
    val byKey = updated.associateBy { it.itemKey }
    val seen = HashSet<String>(updated.size)
    val reordered = ArrayList<DistillMergePreviewItem>(updated.size)
    for (key in orderedItemKeys) {
        val item = byKey[key]
        if (item != null && seen.add(key)) reordered += item
    }
    for (item in updated) {
        if (seen.add(item.itemKey)) reordered += item
    }
    return reordered
}

internal fun List<DistillMergePreviewItem>.toRetainedDraftItems(): List<DistillMergeRetainedItem> =
    map { item ->
        DistillMergeRetainedItem(
            itemKey = item.itemKey,
            label = item.entryName.ifBlank { item.blockTitle },
            renderedContent = item.renderedContent,
            selected = item.selected,
        )
    }

internal fun isMachineErrorCode(raw: String): Boolean =
    raw.isNotEmpty() && raw.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }

internal fun selectableMergeAssistants(
    allAssistants: List<Assistant>,
    rememberedTargetId: String?,
): List<Assistant> {
    val enabled = allAssistants.filter { it.enabled }
    val remembered = rememberedTargetId?.let { id ->
        allAssistants.firstOrNull { it.id.toString().equals(id, ignoreCase = true) }
    }
    return if (remembered != null && enabled.none { it.id == remembered.id }) {
        listOf(remembered) + enabled
    } else {
        enabled
    }
}

internal fun initialMergeSheetState(
    request: DistillMergeRequest,
    uiState: DistillUiState,
    assistants: List<Assistant>,
    currentAssistantId: String?,
): DistillMergeSheetState {
    val preferredTargetId = request.targetAssistantId
        ?: uiState.rememberedTargetAssistantId
        ?: uiState.config.lastMergeAssistantId
        ?: currentAssistantId
    val matchedAssistant = preferredTargetId?.let { id ->
        assistants.firstOrNull { it.id.toString().equals(id, ignoreCase = true) }
    } ?: assistants.firstOrNull()

    val initialMode = if (matchedAssistant != null) {
        DistillMergeTargetMode.EXISTING
    } else {
        DistillMergeTargetMode.CREATE_NEW
    }

    val firstStyleId = request.selectedBlocks.firstOrNull()?.styleId ?: request.sourceStyleId
    val firstStyleName = firstStyleId?.let { id ->
        uiState.activeStyleDetail?.takeIf { it.id == id }?.name?.takeIf { it.isNotBlank() }
            ?: uiState.styles.firstOrNull { it.id == id }?.name
    }?.trim()?.takeIf { it.isNotEmpty() }
        ?: DistillMergeDefaults.DEFAULT_ASSISTANT_NAME

    val hasFinalized = mergeSourcesHaveFinalizedVersion(
        request = request,
        styles = uiState.styles,
        activeStyleDetail = uiState.activeStyleDetail,
    )
    val initialVersionMode = if (hasFinalized) {
        DistillMergeVersionMode.FINALIZED
    } else {
        DistillMergeVersionMode.CURRENT
    }

    return DistillMergeSheetState(
        targetMode = initialMode,
        selectedAssistantId = matchedAssistant?.id?.toString(),
        newAssistantName = firstStyleName,
        versionMode = initialVersionMode,
    )
}

internal fun mergeSourcesCanFinalizeFirst(request: DistillMergeRequest): Boolean {
    val specs = request.toMergeSourceSpecs()
    return specs.isNotEmpty() && specs.none {
        it.versionMode == DistillMergeVersionMode.SPECIFIC_VERSION && !it.versionId.isNullOrBlank()
    }
}

internal fun mergeSourcesHaveFinalizedVersion(
    request: DistillMergeRequest,
    styles: List<DistillStyleSummary>,
    activeStyleDetail: DistillStyleDetail? = null,
): Boolean {
    val specs = request.toMergeSourceSpecs()
    if (specs.isEmpty()) return false
    val stylesById = styles.associateBy { it.id }
    return specs.all { spec ->
        val summary = stylesById[spec.styleId]
        val detail = activeStyleDetail?.takeIf { it.id == spec.styleId }
        val finalizedVersionId = if (detail != null && (summary == null || detail.revision >= summary.revision)) {
            detail.finalizedVersionId
        } else {
            summary?.finalizedVersionId
        }
        val finalizedBlockVersions = if (detail != null && (summary == null || detail.revision >= summary.revision)) {
            detail.finalizedBlockVersions
        } else {
            summary?.finalizedBlockVersions.orEmpty()
        }
        when {
            !finalizedVersionId.isNullOrBlank() -> true
            spec.blockIds != null -> spec.blockIds.any { it in finalizedBlockVersions }
            else -> finalizedBlockVersions.isNotEmpty()
        }
    }
}
