package me.rerere.rikkihub.web.routes

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkihub.data.distill.DistillAssistantPreview
import me.rerere.rikkihub.data.distill.DistillBatchOptions
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillBlockRunOverride
import me.rerere.rikkihub.data.distill.DistillCombineBlockSelection
import me.rerere.rikkihub.data.distill.DistillConfig
import me.rerere.rikkihub.data.distill.DistillConfigPatch
import me.rerere.rikkihub.data.distill.DistillExtractScopeMode
import me.rerere.rikkihub.data.distill.DistillExtractTargetMode
import me.rerere.rikkihub.data.distill.DistillFieldConflict
import me.rerere.rikkihub.data.distill.DistillJob
import me.rerere.rikkihub.data.distill.DistillJobBrief
import me.rerere.rikkihub.data.distill.DistillJobSnapshot
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialEdit
import me.rerere.rikkihub.data.distill.DistillMaterialPage
import me.rerere.rikkihub.data.distill.DistillMaterialRef
import me.rerere.rikkihub.data.distill.DistillModelPreview
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillPdfOcrModelStatus
import me.rerere.rikkihub.data.distill.DistillPdfState
import me.rerere.rikkihub.data.distill.DistillRefineWork
import me.rerere.rikkihub.data.distill.DistillSelectionState
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTextSelection
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import kotlin.uuid.Uuid

/**
 * HTTP wrapper DTOs for `/api/distill` routes.
 *
 * All core domain records (`DistillStyleSummary`, `DistillStyleDetail`, `DistillTemplate`,
 * `DistillJob`, `DistillJobSnapshot`, `DistillCandidate`, `DistillConfig`,
 * `DistillVersionSummary/Detail`, `DistillStyleUpdateRequest/Result`, `DistillMerge*`) are
 * serialized directly from `me.rerere.rikkihub.data.distill` as the single mobile/Ktor contract.
 */

@Serializable
data class DistillStylesWebResponse(
    val styles: List<DistillStyleSummary>,
    val activeJobs: List<DistillJobBrief> = emptyList(),
)

@Serializable
data class DistillCombineStylesWebRequest(
    val operationId: String = Uuid.random().toString(),
    val name: String = "",
    val selections: List<DistillCombineBlockSelection>,
)

@Serializable
data class DistillDuplicateStyleWebRequest(
    val operationId: String = Uuid.random().toString(),
    val name: String? = null,
)

@Serializable
data class DistillDeleteStyleWebRequest(
    val operationId: String = Uuid.random().toString(),
    val baseRevision: Long? = null,
    val impactFingerprint: String? = null,
    val resolutions: Map<String, me.rerere.rikkihub.data.distill.DistillPublicationPreview.Resolution> = emptyMap(),
)

@Serializable
data class DistillRestoreStyleWebRequest(
    val operationId: String = Uuid.random().toString(),
    val undoOperationId: String? = null,
)

@Serializable
data class DistillReorderStylesWebRequest(
    val operationId: String = Uuid.random().toString(),
    val orderedIds: List<String>,
)

@Serializable
data class DistillOperationWebRequest(
    val operationId: String = Uuid.random().toString(),
)

@Serializable
data class DistillRemoveCoverWebRequest(
    val operationId: String = Uuid.random().toString(),
    val baseRevision: Long? = null,
)

@Serializable
data class DistillCreateVersionWebRequest(
    val operationId: String = Uuid.random().toString(),
    val baseRevision: Long? = null,
    val name: String? = null,
)

@Serializable
data class DistillRestoreVersionWebRequest(
    val operationId: String = Uuid.random().toString(),
    val baseRevision: Long? = null,
    val blockIds: List<String>? = null,
    val baseBlockRevisions: Map<String, Long>? = null,
)

@Serializable
data class DistillFinalizeWebRequest(
    val operationId: String = Uuid.random().toString(),
    val baseRevision: Long? = null,
    val blockIds: List<String>? = null,
    val name: String? = null,
    val baseBlockRevisions: Map<String, Long>? = null,
    val impactFingerprint: String? = null,
    val resolutions: Map<String, me.rerere.rikkihub.data.distill.DistillPublicationPreview.Resolution> = emptyMap(),
)

@Serializable
data class DistillUndoFinalizeWebRequest(
    val clearFinalization: Boolean = false,
    val operationId: String = Uuid.random().toString(),
    val baseRevision: Long? = null,
    val previousFinalizedVersionId: String? = null,
    val previousFinalizedBlockVersions: Map<String, String>? = null,
    val expectedFinalizedVersionId: String? = null,
    val expectedFinalizedBlockVersions: Map<String, String>? = null,
    val impactFingerprint: String? = null,
    val resolutions: Map<String, me.rerere.rikkihub.data.distill.DistillPublicationPreview.Resolution> = emptyMap(),
)

@Serializable
data class DistillDiscardWebResponse(
    val discarded: Boolean,
)

@Serializable
data class DistillDeleteWebResponse(
    val deleted: Boolean,
)

@Serializable
data class DistillRestoreTemplateWebRequest(
    val operationId: String = Uuid.random().toString(),
    val baselineTemplateId: String? = null,
)

@Serializable
data class DistillPreviewWebRequest(
    val target: String,
    val styleId: String? = null,
    val templateId: String? = null,
    val template: DistillTemplate? = null,
    val sourceText: String? = null,
    val sourceTitle: String? = null,
    val selection: DistillTextSelection? = null,
    val extractScopeMode: DistillExtractScopeMode? = null,
    val extractTargetMode: DistillExtractTargetMode? = null,
    val selectedBlockIds: List<String>? = null,
    val generalPromptOverride: String? = null,
    val outputFormatOverride: DistillOutputFormat? = null,
    val blockOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
    val supplementText: String? = null,
    val blocks: List<DistillBlock>? = null,
    val allowSampleSource: Boolean = true,
    /** The source is part of an imported book. */
    val isExcerpt: Boolean = false,
    /** The source was gathered via reading-scope sampling rather than continuous full text. */
    val isSampled: Boolean = false,
)

@Serializable
data class DistillPreviewWebResponse(
    val target: String,
    val modelPreview: DistillModelPreview? = null,
    val assistantPreview: DistillAssistantPreview? = null,
)

@Serializable
data class DistillMaterialsWebResponse(
    val materials: List<DistillMaterial>,
)

@Serializable
data class DistillPasteMaterialWebRequest(
    val materialId: String,
    val title: String = "",
    val text: String,
    val append: Boolean = true,
)

@Serializable
data class DistillActivateMaterialWebRequest(
    /** Null returns the style to its pasted text. */
    val materialId: String? = null,
)

@Serializable
data class DistillEditMaterialWebRequest(
    val baseRevision: Long,
    val edit: DistillMaterialEdit,
)

@Serializable
data class DistillMaterialCharsetWebRequest(
    val baseRevision: Long,
    val charset: String,
)

@Serializable
data class DistillMaterialTextWebResponse(
    val text: String,
)

@Serializable
data class DistillMaterialConflictWebResponse(
    val error: String,
    val code: Int,
    val errorCode: String,
    val current: DistillMaterial,
)

@Serializable
data class DistillStartJobWebRequest(
    val operationId: String = Uuid.random().toString(),
    val styleId: String = "",
    val baseRevision: Long? = null,
    val sourceId: String? = null,
    val sourceVersion: Long? = null,
    val sourceText: String? = null,
    val selection: DistillTextSelection? = null,
    val extractScopeMode: DistillExtractScopeMode? = null,
    val extractTargetMode: DistillExtractTargetMode? = null,
    val selectedBlockIds: List<String>? = null,
    val templateId: String? = null,
    val templateSnapshot: DistillTemplate? = null,
    val outputFormatOverride: DistillOutputFormat? = null,
    val blockOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
    val supplementText: String? = null,
    val modelConfig: DistillModelSelection? = null,
    val retryOfJobId: String? = null,
    val batchOptions: DistillBatchOptions = DistillBatchOptions(),
    val resendUnconfirmed: Boolean = false,
    val useFinishedBatches: Boolean = false,
    val materials: List<DistillMaterialRef>? = null,
    val materialMode: String = "combined",
    val selectionWorkId: String? = null,
)

@Serializable
data class DistillSeparateJobItemWebResponse(
    val materialId: String? = null,
    val accepted: Boolean,
    val reusedExisting: Boolean = false,
    val snapshot: DistillJobSnapshot? = null,
    val rejection: DistillJobRejectedWebResponse? = null,
)

@Serializable
data class DistillSeparateJobsWebResponse(
    val operationId: String,
    val items: List<DistillSeparateJobItemWebResponse>,
)

@Serializable
data class DistillRefineWorksWebResponse(
    val works: List<DistillRefineWork>,
)

@Serializable
data class DistillRefineActionWebResponse(
    val work: DistillRefineWork,
    val material: DistillMaterial? = null,
    val reusedExisting: Boolean = false,
)

@Serializable
data class DistillRefineRejectedWebResponse(
    val error: String,
    val code: Int,
    val errorCode: String,
    val selectionSnapshot: DistillModelSelection? = null,
    val activeWork: DistillRefineWork? = null,
    val work: DistillRefineWork? = null,
    val currentMaterialRevision: Long? = null,
    val currentMaterial: DistillMaterial? = null,
    val hasSubsequentEdits: Boolean = false,
)

@Serializable
data class DistillSelectionWorksWebResponse(
    val works: List<DistillSelectionState>,
)

@Serializable
data class DistillSelectionControlWebRequest(
    val operationId: String = Uuid.random().toString(),
    val expectedSeq: Long? = null,
)

@Serializable
data class DistillSelectionActionWebResponse(
    val state: DistillSelectionState,
    val reusedExisting: Boolean = false,
)

@Serializable
data class DistillSelectionRejectedWebResponse(
    val error: String,
    val code: Int,
    val errorCode: String,
    val selectorModel: DistillModelSelection? = null,
    val distillModel: DistillModelSelection? = null,
    val activeWorkId: String? = null,
    val currentStyleRevision: Long? = null,
    val currentMaterials: List<DistillMaterialRef> = emptyList(),
    val current: DistillSelectionState? = null,
)

@Serializable
data class DistillPdfStartOcrWebResponse(
    val state: DistillPdfState,
    val started: Boolean,
    val reusedExisting: Boolean = false,
)

@Serializable
data class DistillPdfProofreadWebResponse(
    val material: DistillMaterial,
    val page: DistillMaterialPage,
    val state: DistillPdfState,
    val reusedExisting: Boolean = false,
)

@Serializable
data class DistillPdfRebuildWebResponse(
    val material: DistillMaterial,
    val state: DistillPdfState,
    val appliedPages: Int = 0,
    val changed: Boolean = false,
)

@Serializable
data class DistillPdfAttachOriginalWebResponse(
    val material: DistillMaterial,
    val state: DistillPdfState,
)

@Serializable
data class DistillPdfErrorWebResponse(
    val error: String,
    val code: Int,
    val errorCode: String,
    val state: DistillPdfState? = null,
    val model: DistillPdfOcrModelStatus? = null,
    val currentMaterial: DistillMaterial? = null,
    val currentPage: DistillMaterialPage? = null,
)

@Serializable
data class DistillRetryJobWebRequest(
    val operationId: String = Uuid.random().toString(),
    val jobId: String = "",
    val streamOverride: Boolean? = null,
    val modelOverride: DistillModelSelection? = null,
    val selectionOverride: DistillTextSelection? = null,
    val selectedBlockIds: List<String>? = null,
    val supplementOverride: String? = null,
    val resendUnconfirmed: Boolean = false,
    val useFinishedBatches: Boolean = false,
)

/**
 * Structured error body for rejected job start/retry requests.
 * Preserves the standard `{error, code, errorCode}` envelope alongside server-side version,
 * source, active-job, and model-selection conflict metadata without leaking raw gateway text.
 */
@Serializable
data class DistillJobRejectedWebResponse(
    val error: String,
    val code: Int,
    val errorCode: String,
    val selectionSnapshot: DistillModelSelection? = null,
    val activeJob: DistillJobBrief? = null,
    val currentStyleRevision: Long? = null,
    val currentSourceId: String? = null,
    val currentSourceVersion: Long? = null,
)

/**
 * Structured 409 response for version/finalize/undo/restore revision conflicts.
 * Carries the standard `{error, code, errorCode}` envelope alongside server-side `currentStyle`
 * and `conflictedBlockIds` so clients preserve both sides for comparison and user choice.
 */
@Serializable
data class DistillRevisionConflictWebResponse(
    val error: String,
    val code: Int,
    val errorCode: String,
    val styleId: String,
    val operation: String,
    val expectedRevision: Long,
    val currentRevision: Long,
    val currentStyleRevision: Long = currentRevision,
    val currentStyle: DistillStyleDetail? = null,
    val conflictedBlockIds: List<String> = emptyList(),
)

/**
 * Structured 409 response when a draft `styleId` was already created by another tab or request.
 * Supplies `currentStyle` (when active) so the caller can submit its own unwritten delta via
 * compare-and-update rather than creating a duplicate or assuming its edits were already saved.
 */
@Serializable
data class DistillStyleAlreadyExistsWebResponse(
    val error: String,
    val code: Int,
    val errorCode: String,
    val styleId: String,
    val deleted: Boolean = false,
    val currentStyleRevision: Long? = null,
    val currentStyle: DistillStyleDetail? = null,
)

/**
 * Structured 409 response for `POST /api/distill/config` field-level conflicts.
 * Carries partial-success state (`config`, `appliedFields`) and per-field `(baseJson, currentJson,
 * proposedJson)` conflicts so non-conflicting writes stay committed and both sides remain intact.
 */
@Serializable
data class DistillConfigConflictWebResponse(
    val type: String = "partial_conflict",
    val error: String,
    val code: Int,
    val errorCode: String,
    val config: DistillConfig,
    val appliedFields: List<String> = emptyList(),
    val conflicts: List<DistillFieldConflict> = emptyList(),
)

internal data class ParsedDistillConfigWebRequest(
    val patch: DistillConfigPatch,
    val base: DistillConfig? = null,
    val forceOverwriteFields: Set<String> = emptySet(),
)

/**
 * Parses `POST /api/distill/config` payloads for both baseline-aware `{ ...patch, base }` (or
 * nested `{ patch, base }`) and legacy patch-only `{ ...patch }` callers.
 */
internal fun parseDistillConfigWebRequest(raw: JsonObject): ParsedDistillConfigWebRequest {
    val patchObject = when (val nested = raw["patch"]) {
        null, is JsonNull -> raw
        is JsonObject -> nested
        else -> throw BadRequestException("patch must be an object")
    }
    val patch = parseDistillConfigPatch(patchObject)

    val base: DistillConfig? = when (val elem = raw["base"]) {
        null, is JsonNull -> null
        is JsonObject -> runCatching {
            JsonInstant.decodeFromJsonElement(DistillConfig.serializer(), elem)
        }.getOrElse {
            throw BadRequestException("Invalid base config")
        }
        else -> throw BadRequestException("base must be an object")
    }

    val forceOverwriteFields: Set<String> = when (val elem = raw["forceOverwriteFields"]) {
        null, is JsonNull -> emptySet()
        is JsonArray -> elem.mapTo(LinkedHashSet()) { item ->
            (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw BadRequestException("forceOverwriteFields entries must be strings")
        }
        else -> throw BadRequestException("forceOverwriteFields must be an array")
    }

    return ParsedDistillConfigWebRequest(
        patch = patch,
        base = base,
        forceOverwriteFields = forceOverwriteFields,
    )
}

/** Strip host-internal process and blob storage tokens before serializing a job to the browser. */
internal fun DistillJob.forWeb(): DistillJob = copy(
    processToken = "",
    restoreGeneration = "",
    sourceBlobId = null,
)

/** Strip host-internal job tokens while preserving AGY notices and transport metadata. */
internal fun DistillJobSnapshot.forWeb(): DistillJobSnapshot = copy(
    job = job.forWeb(),
)

/**
 * Presence-aware parser for `POST /api/distill/config`.
 * Translates incoming JSON into [DistillConfigPatch]; transactional field comparison, merging,
 * and the single `revision` increment are owned exclusively by `DistillRepository`.
 */
internal fun parseDistillConfigPatch(patch: JsonObject): DistillConfigPatch {
    var defaultTemplateId: String? = null
    patch["defaultTemplateId"]?.takeIf { it !is JsonNull }?.let { elem ->
        val value = (elem as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw BadRequestException("defaultTemplateId must be a string")
        defaultTemplateId = value.takeIf { it.isNotBlank() }
    }

    var defaultOutputFormat: DistillOutputFormat? = null
    patch["defaultOutputFormat"]?.takeIf { it !is JsonNull }?.let { elem ->
        if (elem !is JsonObject) throw BadRequestException("defaultOutputFormat must be an object")
        defaultOutputFormat = runCatching {
            JsonInstant.decodeFromJsonElement(DistillOutputFormat.serializer(), elem)
        }.getOrElse {
            throw BadRequestException("Invalid defaultOutputFormat")
        }
    }

    val explicitUpdateDefaultModel = patch["updateDefaultModel"]?.takeIf { it !is JsonNull }?.let { elem ->
        (elem as? JsonPrimitive)?.booleanOrNull
            ?: throw BadRequestException("updateDefaultModel must be a boolean")
    }
    val updateDefaultModel = explicitUpdateDefaultModel ?: ("defaultModel" in patch)
    val defaultModel: DistillModelSelection? = if (updateDefaultModel) {
        when (val elem = patch["defaultModel"]) {
            null, is JsonNull -> null
            is JsonObject -> runCatching {
                JsonInstant.decodeFromJsonElement(DistillModelSelection.serializer(), elem)
            }.getOrElse {
                throw BadRequestException("Invalid defaultModel")
            }
            else -> throw BadRequestException("Invalid defaultModel")
        }
    } else {
        null
    }

    val explicitUpdateLastMergeAssistantId =
        patch["updateLastMergeAssistantId"]?.takeIf { it !is JsonNull }?.let { elem ->
            (elem as? JsonPrimitive)?.booleanOrNull
                ?: throw BadRequestException("updateLastMergeAssistantId must be a boolean")
        }
    val updateLastMergeAssistantId =
        explicitUpdateLastMergeAssistantId ?: ("lastMergeAssistantId" in patch)
    val lastMergeAssistantId: String? = if (updateLastMergeAssistantId) {
        when (val elem = patch["lastMergeAssistantId"]) {
            null, is JsonNull -> null
            is JsonPrimitive -> if (elem.isString) {
                elem.content.takeIf { it.isNotBlank() }
            } else {
                throw BadRequestException("Invalid lastMergeAssistantId")
            }
            else -> throw BadRequestException("Invalid lastMergeAssistantId")
        }
    } else {
        null
    }

    var mobileLibraryColumns: Int? = null
    patch["mobileLibraryColumns"]?.takeIf { it !is JsonNull }?.let { elem ->
        val cols = (elem as? JsonPrimitive)?.intOrNull
            ?: throw BadRequestException("mobileLibraryColumns must be an integer")
        mobileLibraryColumns = cols.coerceIn(1, 2)
    }

    var webLibraryColumns: Int? = null
    patch["webLibraryColumns"]?.takeIf { it !is JsonNull }?.let { elem ->
        val cols = (elem as? JsonPrimitive)?.intOrNull
            ?: throw BadRequestException("webLibraryColumns must be an integer")
        webLibraryColumns = cols.coerceIn(1, 2)
    }

    return DistillConfigPatch(
        defaultTemplateId = defaultTemplateId,
        defaultOutputFormat = defaultOutputFormat,
        updateDefaultModel = updateDefaultModel,
        defaultModel = defaultModel,
        updateLastMergeAssistantId = updateLastMergeAssistantId,
        lastMergeAssistantId = lastMergeAssistantId,
        mobileLibraryColumns = mobileLibraryColumns,
        webLibraryColumns = webLibraryColumns,
    )
}

@Serializable
internal data class DistillPublicationWebResponse(
    val preview: me.rerere.rikkihub.data.distill.DistillPublicationPreview,
    val error: String = "Review linked assistant changes",
    val code: Int = 409,
    val errorCode: String = "distill_publication_review",
)

@Serializable
internal data class DistillLinkedBlockWebResponse(
    val styleId: String,
    val styleName: String,
    val revision: Long,
    val blockId: String,
    val title: String,
    val content: String,
)
