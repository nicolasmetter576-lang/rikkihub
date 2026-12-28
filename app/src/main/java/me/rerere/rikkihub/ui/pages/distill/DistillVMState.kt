package me.rerere.rikkihub.ui.pages.distill

import androidx.annotation.StringRes
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillBlockConflict
import me.rerere.rikkihub.data.distill.DistillBlockKey
import me.rerere.rikkihub.data.distill.DistillBlockSelection
import me.rerere.rikkihub.data.distill.DistillBlockSummary
import me.rerere.rikkihub.data.distill.DistillCombineBlockSelection
import me.rerere.rikkihub.data.distill.DistillConfig
import me.rerere.rikkihub.data.distill.DistillCreateStyleRequest
import me.rerere.rikkihub.data.distill.DistillFieldConflict
import me.rerere.rikkihub.data.distill.DistillFurnaceInput
import me.rerere.rikkihub.data.distill.DistillFurnaceItemKind
import me.rerere.rikkihub.data.distill.DistillJobBrief
import me.rerere.rikkihub.data.distill.DistillLibrarySort
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialRef
import me.rerere.rikkihub.data.distill.DistillMergeSourceSpec
import me.rerere.rikkihub.data.distill.DistillMergeVersionMode
import me.rerere.rikkihub.data.distill.DistillSourceAttribution
import me.rerere.rikkihub.data.distill.DistillSourceConflict
import me.rerere.rikkihub.data.distill.DistillStartJobParams
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeSpan
import kotlin.uuid.Uuid

internal const val FORGE_METHOD_HEART = "heart"
internal const val FORGE_DRAFT_FLUSHER_KEY = "__forge_shell__"
internal val FORGE_METHODS: List<String> = listOf(
    "extract",
    "blend",
    "condense",
    "generalize",
    "heart",
    "branch",
    "feedback",
    "compare",
    "temper",
)

internal fun normalizeForgeMethod(method: String?): String =
    method?.lowercase()?.takeIf { it in FORGE_METHODS } ?: FORGE_METHOD_HEART

/** Material handed off from the style editor or library into the nine-method Forge shell. */
data class ForgeIncomingMaterial(
    val source: ForgeSource,
    val label: String = source.name,
    val suggestedMethod: String? = null,
    val nonce: Long = System.nanoTime(),
)

/** Active workspace sub-tab inside a single style editing page. */
enum class DistillWorkspaceTab(val routeKey: String) {
    SOURCE("source"),
    STYLE("style"),
    ;

    companion object {
        fun fromRoute(value: String?): DistillWorkspaceTab? = when (value?.lowercase()) {
            "source" -> SOURCE
            "style", "editor" -> STYLE
            else -> null
        }
    }
}

/** Library layout mode remembered locally per device. */
enum class DistillLibraryLayout(val columns: Int) {
    SINGLE(1),
    MASONRY(2),
    ;

    companion object {
        fun fromColumns(columns: Int): DistillLibraryLayout =
            if (columns >= 2) MASONRY else SINGLE
    }
}

/**
 * Which content slice the library cards and reader show.
 * Custom blocks are identified by immutable [blockId], never inferred from [title].
 */
sealed interface DistillBrowseView {
    data object Summary : DistillBrowseView
    data class BuiltInBlock(val key: String) : DistillBrowseView
    data class CustomBlock(val blockId: String, val title: String) : DistillBrowseView
}

/**
 * One selected block in the cross-filter multi-select checklist.
 * Preserves per-source identity so two styles with identically titled blocks remain separate items.
 */
data class DistillSelectedBlock(
    val styleId: String,
    val styleName: String,
    val blockId: String,
    val blockKey: String?,
    val blockTitle: String,
) {
    val selectionKey: String
        get() = "$styleId::$blockId"

    fun toCombineSelection(): DistillCombineBlockSelection =
        DistillCombineBlockSelection(
            sourceStyleId = styleId,
            sourceBlockId = blockId,
        )
}

/**
 * Handoff payload into G4's assistant merge flow.
 * Shared across library card menu, library multi-select, workspace style tab, and assistant prompt layout.
 */
data class DistillMergeRequest(
    val sourceStyleId: String? = null,
    val selectedBlocks: List<DistillSelectedBlock> = emptyList(),
    val targetAssistantId: String? = null,
    val targetEntryId: String? = null,
    val preferFinalVersion: Boolean = false,
) {
    /**
     * Converts this handoff request into D1's [DistillMergeSourceSpec] list, preserving
     * multi-style selection order and keeping identically named sources distinct.
     */
    fun toMergeSourceSpecs(): List<DistillMergeSourceSpec> {
        val versionMode = if (preferFinalVersion) {
            DistillMergeVersionMode.FINALIZED
        } else {
            DistillMergeVersionMode.CURRENT
        }
        if (selectedBlocks.isNotEmpty()) {
            val grouped = LinkedHashMap<String, MutableList<String>>()
            for (item in selectedBlocks) {
                grouped.getOrPut(item.styleId) { mutableListOf() }.add(item.blockId)
            }
            return grouped.map { (styleId, blockIds) ->
                DistillMergeSourceSpec(
                    styleId = styleId,
                    versionMode = versionMode,
                    blockIds = blockIds.distinct(),
                )
            }
        }
        val id = sourceStyleId ?: return emptyList()
        return listOf(
            DistillMergeSourceSpec(
                styleId = id,
                versionMode = versionMode,
                blockIds = null,
            )
        )
    }
}

/** Active or needs-verification job banner shown in the library and linked back into G2. */
data class DistillActiveJobItem(
    val brief: DistillJobBrief,
    val styleName: String,
)

/** Visible list anchor saved across single/masonry layout switches and reader open/close. */
data class DistillScrollAnchor(
    val styleId: String,
    val offsetPx: Int = 0,
)

/** Editable draft inside the metadata & vertical cover sheet. */
data class DistillMetadataDraft(
    val styleId: String,
    val revision: Long,
    val originalName: String,
    val originalSummary: String,
    val originalSourceMeta: List<DistillSourceAttribution> = emptyList(),
    val originalSourceWork: String,
    val originalAuthor: String,
    val originalTags: List<String>,
    val originalCoverId: String?,
    val name: String,
    val summary: String,
    val sourceWork: String,
    val author: String,
    val tagsInput: String,
    val coverId: String?,
    val saving: Boolean = false,
    val uploadingCover: Boolean = false,
    val pendingOperationId: String? = null,
    val conflicts: List<DistillFieldConflict> = emptyList(),
    val latestStyle: DistillStyleDetail? = null,
) {
    val hasConflicts: Boolean get() = conflicts.isNotEmpty()
    val conflictedFieldNames: Set<String> get() = conflicts.mapTo(HashSet()) { it.field }
}

/** Concrete conflict retained when concurrent first-time draft creation on the same [draftId] collides. */
data class DistillCreateConflict(
    val draftId: String,
    val request: DistillCreateStyleRequest,
    val latestStyle: DistillStyleDetail,
    val appliedFields: List<String> = emptyList(),
    val appliedBlockIds: List<String> = emptyList(),
    val fieldConflicts: List<DistillFieldConflict> = emptyList(),
    val blockConflicts: List<DistillBlockConflict> = emptyList(),
    val sourceConflicts: List<DistillSourceConflict> = emptyList(),
    val resolving: Boolean = false,
) {
    val hasAnyConflict: Boolean
        get() = fieldConflicts.isNotEmpty() || blockConflicts.isNotEmpty() || sourceConflicts.isNotEmpty()
}

/** Top-level destination inside the unified Distill route. */
sealed interface DistillRouteView {
    data object Loading : DistillRouteView
    data class Forge(
        val method: String = FORGE_METHOD_HEART,
        val sessionId: String? = null,
    ) : DistillRouteView
    data object Library : DistillRouteView
    data class Workspace(
        val styleId: String?,
        val tab: DistillWorkspaceTab,
        val draftId: String = styleId ?: Uuid.random().toString(),
        val focusBlockIds: Set<String> = emptySet(),
        val jobId: String? = null,
    ) : DistillRouteView
}

/** Shared state observed by G1 (library/shell) and downstream G2 (source/template/job), G3 (editor/version), G4 (merge). */
data class DistillUiState(
    val loaded: Boolean = false,
    val route: DistillRouteView = DistillRouteView.Loading,
    val draftId: String = "",
    val styles: List<DistillStyleSummary> = emptyList(),
    val filteredStyles: List<DistillStyleSummary> = emptyList(),
    val activeStyleDetail: DistillStyleDetail? = null,
    val availableTags: List<String> = emptyList(),
    val availableCustomBlocks: List<DistillBrowseView.CustomBlock> = emptyList(),
    val templates: List<DistillTemplate> = emptyList(),
    val config: DistillConfig = DistillConfig(),
    val activeJobs: List<DistillActiveJobItem> = emptyList(),
    val layout: DistillLibraryLayout = DistillLibraryLayout.SINGLE,
    val sort: DistillLibrarySort = DistillLibrarySort.RECENTLY_UPDATED,
    val searchOpen: Boolean = false,
    val searchQuery: String = "",
    val favoriteOnly: Boolean = false,
    val selectedTag: String? = null,
    val browseView: DistillBrowseView = DistillBrowseView.Summary,
    val expandedCardIds: Set<String> = emptySet(),
    val multiSelectActive: Boolean = false,
    val selectedBlocks: List<DistillSelectedBlock> = emptyList(),
    val readerStyleId: String? = null,
    val readerExpanded: Boolean = false,
    val readerFullStyle: Boolean = false,
    val metadataDraft: DistillMetadataDraft? = null,
    val createConflict: DistillCreateConflict? = null,
    val mergeRequest: DistillMergeRequest? = null,
    val rememberedTargetAssistantId: String? = null,
    val rememberedTargetEntryId: String? = null,
    val scrollAnchor: DistillScrollAnchor? = null,
    val preReaderAnchor: DistillScrollAnchor? = null,
    val pendingForgeMaterial: ForgeIncomingMaterial? = null,
    val returnToForgeFromLibrary: Boolean = false,
    val returnToForgeFromWorkspace: Boolean = false,
    val hasForgeReturn: Boolean = false,
    val extractDraftId: String = "",
    val extractStyleId: String? = null,
    val extractJobId: String? = null,
    val extractStyleDetail: DistillStyleDetail? = null,
) {
    val activeStyleSummary: DistillStyleSummary?
        get() = (route as? DistillRouteView.Workspace)?.styleId?.let { id ->
            styles.firstOrNull { it.id == id }
        }

    val hasActiveFilters: Boolean
        get() = searchQuery.isNotBlank() ||
            favoriteOnly ||
            selectedTag != null ||
            browseView != DistillBrowseView.Summary
}

/** One-shot UI feedback emitted by [DistillVM]. */
sealed interface DistillUiEvent {
    data class Message(
        val text: String,
        val isError: Boolean = false,
        val undoLabel: String? = null,
        val onUndo: (() -> Unit)? = null,
    ) : DistillUiEvent

    data class ScrollLibraryTo(
        val styleId: String,
        val offsetPx: Int = 0,
    ) : DistillUiEvent
}

@StringRes
internal fun distillBuiltInBlockLabelRes(key: String?): Int? = when (key) {
    DistillBlockKey.POSITIONING -> R.string.distill_block_positioning
    DistillBlockKey.EXAMPLES -> R.string.distill_block_examples
    DistillBlockKey.NARRATION -> R.string.distill_block_narration
    DistillBlockKey.PROSE -> R.string.distill_block_prose
    DistillBlockKey.DESCRIPTION -> R.string.distill_block_description
    DistillBlockKey.DIALOGUE -> R.string.distill_block_dialogue
    DistillBlockKey.FORMAT -> R.string.distill_block_format
    else -> null
}

internal fun DistillStyleSummary.matchingBlock(view: DistillBrowseView): DistillBlockSummary? = when (view) {
    DistillBrowseView.Summary -> null
    is DistillBrowseView.BuiltInBlock -> blocks.firstOrNull { it.key == view.key }
    is DistillBrowseView.CustomBlock -> blocks.firstOrNull { it.id == view.blockId }
}

/**
 * Text shown on the library card for [view].
 * When [view] is [DistillBrowseView.Summary] and [summary] is blank, uses [effectiveSummary]
 * (Positioning, then first non-empty block).
 */
internal fun DistillStyleSummary.cardTextFor(view: DistillBrowseView): String? = when (view) {
    DistillBrowseView.Summary -> {
        effectiveSummary.takeIf { it.isNotBlank() }
            ?: summary.takeIf { it.isNotBlank() }
            ?: blocks.firstOrNull { it.key == DistillBlockKey.POSITIONING && it.preview.isNotBlank() }?.preview
            ?: blocks.firstOrNull { it.preview.isNotBlank() }?.preview
    }
    is DistillBrowseView.BuiltInBlock -> {
        blocks.firstOrNull { it.key == view.key && it.hasContent }?.preview?.takeIf { it.isNotBlank() }
    }
    is DistillBrowseView.CustomBlock -> {
        blocks.firstOrNull { it.id == view.blockId && it.hasContent }?.preview?.takeIf { it.isNotBlank() }
    }
}

internal fun DistillStyleSummary.matchesBrowseView(view: DistillBrowseView): Boolean = when (view) {
    DistillBrowseView.Summary -> true
    is DistillBrowseView.BuiltInBlock -> blocks.any { it.key == view.key && it.hasContent }
    is DistillBrowseView.CustomBlock -> blocks.any { it.id == view.blockId && it.hasContent }
}

internal fun DistillStyleSummary.toSelectedBlocks(
    fallbackStyleName: String,
    blockIds: Set<String>? = null,
): List<DistillSelectedBlock> {
    val label = name.ifBlank { fallbackStyleName }
    val candidates = if (blockIds != null) {
        blocks.filter { it.id in blockIds }
    } else {
        blocks.filter { it.enabled && it.hasContent }.ifEmpty { blocks.filter { it.hasContent } }
    }
    return candidates.map { block ->
        DistillSelectedBlock(
            styleId = id,
            styleName = label,
            blockId = block.id,
            blockKey = block.key,
            blockTitle = block.title,
        )
    }
}

internal fun DistillBlock.toReadableLabel(fallback: String): String =
    title.ifBlank { fallback }

internal fun parseDistillTagsInput(raw: String): List<String> =
    raw.split(',', '，', '、', '\n', '\r')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

/** 转为 Markdown 与 AI 精修弹窗的初始功能区。 */
enum class DistillMarkdownRefineMode {
    EXPORT,
    REFINE,
}

/** 启用多份材料时的处理方式。 */
enum class DistillMultiMaterialMode(val wireValue: String) {
    COMBINED("combined"),
    SEPARATE("separate"),
    ASSIGNED("assigned"),
}

/**
 * AI 选材启动前，宿主刷盘确认后的冻结上下文。
 * 由 `onFlushBeforeStart()` 返回；若校验失败或存在未解冲突返回 null，选材界面不启动任务。
 */
data class DistillAiSelectionStartContext(
    val styleId: String,
    val styleRevision: Long,
    val materials: List<DistillMaterial>,
    val materialRefs: List<DistillMaterialRef>,
    val materialMode: String,
    val targetBlocks: List<DistillTemplateBlock>,
    val startJobParams: DistillStartJobParams,
)

internal data class DistillPdfProofreadRequest(
    val materialId: String,
    val initialPage: Int? = null,
)

internal data class DistillMarkdownRefineRequest(
    val materialId: String,
    val initialMode: DistillMarkdownRefineMode = DistillMarkdownRefineMode.EXPORT,
)

internal data class DistillAiSelectionRequest(
    val initialWorkId: String? = null,
)

internal data class DistillSeparateRunItem(
    val materialId: String,
    val materialRevision: Long,
    val title: String,
    val createdStyleId: String? = null,
    val jobId: String? = null,
    val errorCode: String? = null,
) {
    val succeeded: Boolean get() = createdStyleId != null && jobId != null && errorCode == null
}

internal data class DistillSeparateRunSummary(
    val parentOperationId: String,
    val selectionWorkId: String? = null,
    val items: List<DistillSeparateRunItem>,
) {
    val succeededCount: Int get() = items.count { it.succeeded }
    val failedItems: List<DistillSeparateRunItem> get() = items.filterNot { it.succeeded }
}

/**
 * Converts cross-style multi-select items into furnace inputs:
 * when every enabled non-empty block of a multi-block style is selected, emits one [DistillFurnaceItemKind.STYLE];
 * otherwise emits individual [DistillFurnaceItemKind.BLOCK] inputs.
 */
internal fun buildFurnaceInputsFromSelectedBlocks(
    selectedBlocks: List<DistillSelectedBlock>,
    styles: List<DistillStyleSummary>,
): List<DistillFurnaceInput> {
    if (selectedBlocks.isEmpty()) return emptyList()
    val styleById = styles.associateBy { it.id }
    val grouped = LinkedHashMap<String, MutableList<String>>()
    for (item in selectedBlocks) {
        grouped.getOrPut(item.styleId) { mutableListOf() }.add(item.blockId)
    }
    val result = ArrayList<DistillFurnaceInput>()
    for ((styleId, blockIds) in grouped) {
        val uniqueIds = blockIds.distinct()
        val style = styleById[styleId]
        val availableIds = style?.blocks
            ?.filter { it.enabled && it.hasContent }
            ?.map { it.id }
            ?.toSet()
            .orEmpty()
        if (availableIds.size > 1 && uniqueIds.toSet() == availableIds) {
            result.add(DistillFurnaceInput(kind = DistillFurnaceItemKind.STYLE, styleId = styleId))
        } else {
            for (blockId in uniqueIds) {
                result.add(
                    DistillFurnaceInput(
                        kind = DistillFurnaceItemKind.BLOCK,
                        styleId = styleId,
                        blockId = blockId,
                    ),
                )
            }
        }
    }
    return result
}

/**
 * Converts a single- or multi-block editor selection into verified [DistillFurnaceItemKind.EXCERPT]
 * inputs against the persisted [blocks].
 */
internal fun buildFurnaceInputsFromBlockSelection(
    styleId: String,
    blocks: List<DistillBlock>,
    selection: DistillBlockSelection,
): List<DistillFurnaceInput> {
    if (selection.isCollapsed || blocks.isEmpty()) return emptyList()
    val anchorIdx = blocks.indexOfFirst { it.id == selection.anchor.blockId }
    val focusIdx = blocks.indexOfFirst { it.id == selection.focus.blockId }
    if (anchorIdx < 0 || focusIdx < 0) return emptyList()

    val (startIdx, startOff, endIdx, endOff) = when {
        anchorIdx < focusIdx -> listOf(anchorIdx, selection.anchor.offset, focusIdx, selection.focus.offset)
        anchorIdx > focusIdx -> listOf(focusIdx, selection.focus.offset, anchorIdx, selection.anchor.offset)
        selection.anchor.offset <= selection.focus.offset ->
            listOf(anchorIdx, selection.anchor.offset, focusIdx, selection.focus.offset)
        else -> listOf(focusIdx, selection.focus.offset, anchorIdx, selection.anchor.offset)
    }

    val inputs = ArrayList<DistillFurnaceInput>()
    for (i in startIdx..endIdx) {
        val block = blocks[i]
        val text = block.content
        if (text.isEmpty()) continue
        val rawStart = (if (i == startIdx) startOff else 0).coerceIn(0, text.length)
        val rawEnd = (if (i == endIdx) endOff else text.length).coerceIn(rawStart, text.length)
        if (rawStart >= rawEnd) continue
        val rawSlice = text.substring(rawStart, rawEnd)
        val trimmed = rawSlice.trim()
        if (trimmed.isEmpty()) continue
        val lead = rawSlice.indexOf(trimmed)
        val s = rawStart + lead
        val e = s + trimmed.length
        if (s in 0 until e && e <= text.length && text.substring(s, e) == trimmed) {
            inputs.add(
                DistillFurnaceInput(
                    kind = DistillFurnaceItemKind.EXCERPT,
                    styleId = styleId,
                    blockId = block.id,
                    start = s,
                    end = e,
                    quote = trimmed,
                ),
            )
        }
    }
    return inputs
}

/**
 * Converts a single- or multi-block editor selection into verified [ForgeSpan] ranges
 * against the persisted [blocks], plus the ordered distinct block IDs touched.
 */
internal fun buildForgeSpansFromBlockSelection(
    blocks: List<DistillBlock>,
    selection: DistillBlockSelection,
): Pair<List<String>, List<ForgeSpan>> {
    if (selection.isCollapsed || blocks.isEmpty()) return emptyList<String>() to emptyList()
    val anchorIdx = blocks.indexOfFirst { it.id == selection.anchor.blockId }
    val focusIdx = blocks.indexOfFirst { it.id == selection.focus.blockId }
    if (anchorIdx < 0 || focusIdx < 0) return emptyList<String>() to emptyList()

    val (startIdx, startOff, endIdx, endOff) = when {
        anchorIdx < focusIdx -> listOf(anchorIdx, selection.anchor.offset, focusIdx, selection.focus.offset)
        anchorIdx > focusIdx -> listOf(focusIdx, selection.focus.offset, anchorIdx, selection.anchor.offset)
        selection.anchor.offset <= selection.focus.offset ->
            listOf(anchorIdx, selection.anchor.offset, focusIdx, selection.focus.offset)
        else -> listOf(focusIdx, selection.focus.offset, anchorIdx, selection.anchor.offset)
    }

    val blockIds = ArrayList<String>()
    val spans = ArrayList<ForgeSpan>()
    for (i in startIdx..endIdx) {
        val block = blocks[i]
        val text = block.content
        if (text.isEmpty()) continue
        val rawStart = (if (i == startIdx) startOff else 0).coerceIn(0, text.length)
        val rawEnd = (if (i == endIdx) endOff else text.length).coerceIn(rawStart, text.length)
        if (rawStart >= rawEnd) continue
        val rawSlice = text.substring(rawStart, rawEnd)
        val trimmed = rawSlice.trim()
        if (trimmed.isEmpty()) continue
        val lead = rawSlice.indexOf(trimmed)
        val s = rawStart + lead
        val e = s + trimmed.length
        if (s in 0 until e && e <= text.length && text.substring(s, e) == trimmed) {
            if (block.id !in blockIds) blockIds.add(block.id)
            spans.add(
                ForgeSpan(
                    blockId = block.id,
                    start = s,
                    end = e,
                    quote = trimmed,
                    kind = "keep",
                ),
            )
        }
    }
    return blockIds to spans
}
