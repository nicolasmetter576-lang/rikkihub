package me.rerere.rikkihub.ui.pages.distill

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.Lock
import me.rerere.hugeicons.stroke.LockOpen
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillBlockKey
import me.rerere.rikkihub.data.distill.DistillCandidate
import me.rerere.rikkihub.data.distill.DistillJobBrief
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialService
import me.rerere.rikkihub.data.distill.DistillMergeDefaults
import me.rerere.rikkihub.data.distill.DistillRepository
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateLoader
import me.rerere.rikkihub.data.distill.DistillTrialService
import me.rerere.rikkihub.data.distill.DistillTrialTask
import me.rerere.rikkihub.data.distill.DistillVersionSummary
import me.rerere.rikkihub.data.distill.ForgeDraft
import me.rerere.rikkihub.data.distill.ForgeSource
import me.rerere.rikkihub.data.distill.ForgeSpan
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import org.koin.compose.koinInject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.uuid.Uuid

private const val LARGE_SOURCE_TEXT_THRESHOLD = 4_000
private const val LARGE_SOURCE_PREVIEW_PAGE_CHARS = 8_000
private const val COLLAPSED_LIST_INITIAL_LIMIT = 6

// ---- Shared frameless visual helpers ----

internal fun forgeInputBlockTitle(
    title: String,
    key: String?,
    fallback: String,
): String = title.trim().ifBlank { key?.let(DistillBlockKey::defaultTitle) ?: fallback }

internal fun forgeInputSelectionTint(colors: ColorScheme): Color {
    val dark = colors.surface.luminance() < 0.5f
    return lerp(colors.surface, colors.primary, if (dark) 0.13f else 0.08f)
}

internal fun forgeInputSegmentSelectedTint(colors: ColorScheme): Color {
    val dark = colors.surface.luminance() < 0.5f
    return if (dark) {
        lerp(colors.surfaceContainerLow, colors.primaryContainer, 0.65f)
    } else {
        lerp(colors.primaryContainer, colors.primary, 0.08f)
    }
}

internal fun forgeInputSegmentSelectedText(colors: ColorScheme): Color {
    val dark = colors.surface.luminance() < 0.5f
    return if (dark) colors.onSurface else lerp(colors.primary, colors.onSurface, 0.35f)
}

private fun formatForgeTimestamp(millis: Long): String {
    if (millis <= 0L) return ""
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}

@Composable
internal fun ForgeInputGroupHeader(
    title: String,
    subtitle: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 14.5.sp,
                lineHeight = 19.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Box(
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(LocalDesign.current.corner))
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = colors.primary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun ForgeInputSettingRow(
    title: String,
    value: String = "",
    badge: String? = null,
    secondaryBadge: String? = null,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    showChevron: Boolean = true,
    expandedState: Boolean? = null,
    showTopDivider: Boolean = true,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val expandDesc = expandedState?.let {
        stringResource(if (it) R.string.forge_work_collapse else R.string.forge_work_expand)
    }
    Column(modifier = modifier.fillMaxWidth()) {
        if (showTopDivider) {
            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .then(
                    if (onClick != null) {
                        Modifier
                            .clickable(role = Role.Button, onClick = onClick)
                            .semantics {
                                if (expandDesc != null) stateDescription = expandDesc
                            }
                    } else {
                        Modifier
                    },
                )
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f, fill = value.isBlank()),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 14.5.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!badge.isNullOrBlank()) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                if (!secondaryBadge.isNullOrBlank()) {
                    Text(
                        text = secondaryBadge,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = colors.primary,
                        maxLines = 1,
                    )
                }
            }
            if (value.isNotBlank()) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                    color = valueColor,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = true),
                )
            }
            if (showChevron && onClick != null) {
                Icon(
                    imageVector = when (expandedState) {
                        true -> HugeIcons.ArrowUp01
                        false -> HugeIcons.ArrowDown01
                        null -> HugeIcons.ArrowRight01
                    },
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
internal fun ForgeInputSegmentedBar(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val selectedBg = forgeInputSegmentSelectedTint(colors)
    val selectedText = forgeInputSegmentSelectedText(colors)
    val amoledBorder = amoledOutlineBorder()

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(32.dp)
            .clip(RoundedCornerShape(corner))
            .background(colors.surfaceContainerHigh)
            .then(if (amoledBorder != null) Modifier.border(amoledBorder, RoundedCornerShape(corner)) else Modifier)
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        labels.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(28.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (selected) selectedBg else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(idx) }
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = if (selected) selectedText else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun ForgeInputChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val shape = RoundedCornerShape(corner)
    val bg = if (selected) forgeInputSegmentSelectedTint(colors) else colors.surfaceContainerHigh
    val fg = if (selected) forgeInputSegmentSelectedText(colors) else colors.onSurface
    val amoledBorder = amoledOutlineBorder()

    Box(
        modifier = modifier
            .heightIn(min = 30.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(shape)
            .background(bg)
            .then(
                if (amoledBorder != null) Modifier.border(amoledBorder, shape)
                else Modifier,
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ForgeInputTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = false,
    minLines: Int = if (singleLine) 1 else 2,
    maxLines: Int = if (singleLine) 1 else 6,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    val shape = RoundedCornerShape(corner)
    var focused by remember { mutableStateOf(false) }
    val amoledBorder = amoledOutlineBorder()

    val borderMod = when {
        focused -> Modifier.border(1.5.dp, colors.primary, shape)
        amoledBorder != null -> Modifier.border(amoledBorder, shape)
        else -> Modifier
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (singleLine) Modifier.heightIn(min = 40.dp)
                else Modifier.heightIn(min = (minLines * 24 + 18).dp, max = 200.dp),
            )
            .clip(shape)
            .background(colors.surfaceContainerHigh)
            .then(borderMod)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (leadingIcon != null) leadingIcon()
            Box(modifier = Modifier.weight(1f)) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 15.sp,
                            lineHeight = 22.sp,
                        ),
                        color = colors.onSurfaceVariant.copy(alpha = 0.85f),
                        maxLines = if (singleLine) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = enabled,
                    singleLine = singleLine,
                    minLines = minLines,
                    maxLines = maxLines,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                        color = colors.onSurface,
                    ),
                    cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.isFocused },
                )
            }
        }
    }
}

// ---- Loaded style metadata ----

internal data class ForgeLoadedStyleData(
    val detail: DistillStyleDetail? = null,
    val versions: List<DistillVersionSummary> = emptyList(),
    val candidates: List<DistillCandidate> = emptyList(),
    val materials: List<DistillMaterial> = emptyList(),
    val jobs: List<DistillJobBrief> = emptyList(),
    val resolvedBlocks: List<DistillBlock> = emptyList(),
    val loading: Boolean = false,
)

@Composable
internal fun rememberForgeStyleData(
    source: ForgeSource?,
    loadExtra: Boolean = false,
): ForgeLoadedStyleData {
    val repository = koinInject<DistillRepository>()
    val materialService = koinInject<DistillMaterialService>()
    var data by remember(source?.styleId, source?.versionId, source?.candidateId, loadExtra) {
        mutableStateOf(ForgeLoadedStyleData(loading = !source?.styleId.isNullOrBlank()))
    }
    LaunchedEffect(source?.styleId, source?.versionId, source?.candidateId, loadExtra) {
        val styleId = source?.styleId.orEmpty()
        if (styleId.isBlank()) {
            data = ForgeLoadedStyleData()
            return@LaunchedEffect
        }
        data = data.copy(loading = true)
        try {
            val detail = runCatching { repository.getStyleDetail(styleId, includeSourceText = false) }.getOrNull()
            val versions = if (loadExtra) runCatching { repository.listVersions(styleId) }.getOrDefault(emptyList()) else emptyList()
            val candidates = if (loadExtra) runCatching { repository.listCandidates(styleId) }.getOrDefault(emptyList()) else emptyList()
            val materials = if (loadExtra) runCatching { materialService.list(styleId) }.getOrDefault(emptyList()) else emptyList()
            val jobs = if (loadExtra) runCatching { repository.listJobsForStyle(styleId) }.getOrDefault(emptyList()) else emptyList()
            val resolvedBlocks = when {
                !source?.versionId.isNullOrBlank() -> {
                    runCatching { repository.getVersionDetail(source!!.versionId!!)?.snapshot?.blocks }.getOrNull()
                        ?: detail?.blocks.orEmpty()
                }

                !source?.candidateId.isNullOrBlank() -> {
                    val cand = runCatching { repository.getCandidate(source!!.candidateId!!) }.getOrNull()
                    if (cand != null && cand.items.isNotEmpty()) {
                        cand.items.mapIndexed { idx, item ->
                            DistillBlock(
                                id = item.targetBlockId ?: item.itemId,
                                key = item.key,
                                title = item.heading,
                                content = item.content,
                                enabled = !item.discarded,
                                orderIndex = idx,
                            )
                        }
                    } else {
                        detail?.blocks.orEmpty()
                    }
                }

                else -> detail?.blocks.orEmpty()
            }
            data = ForgeLoadedStyleData(
                detail = detail,
                versions = versions,
                candidates = candidates,
                materials = materials,
                jobs = jobs,
                resolvedBlocks = resolvedBlocks,
                loading = false,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            data = data.copy(loading = false)
        }
    }
    return data
}

// ---- Material Section ----

private enum class SourceConfigSubPage {
    MAIN,
    SNAPSHOT,
    EXCERPTS,
    LOCKS,
    BOOK_MATERIAL,
    EXTRACT_JOB,
}

private sealed interface ForgeSourcesSheetState {
    data object AddMenu : ForgeSourcesSheetState
    data class StylePicker(val replaceIndex: Int? = null, val fromAddMenu: Boolean = false) : ForgeSourcesSheetState
    data class AddText(val kind: String, val fromAddMenu: Boolean = false) : ForgeSourcesSheetState
    data class ConfigureSource(
        val index: Int,
        val subPage: SourceConfigSubPage = SourceConfigSubPage.MAIN,
    ) : ForgeSourcesSheetState
}

private fun remapEmptyIndexesAfterRemove(current: Set<Int>, removedIndex: Int): Set<Int> =
    current.mapNotNull { idx ->
        when {
            idx == removedIndex -> null
            idx > removedIndex -> idx - 1
            else -> idx
        }
    }.toSet()

private fun remapEmptyIndexesAfterPromote(current: Set<Int>, promotedIndex: Int): Set<Int> =
    current.map { idx ->
        when {
            idx == promotedIndex -> 0
            idx < promotedIndex -> idx + 1
            else -> idx
        }
    }.toSet()

private fun remapEmptyIndexesAfterPrepend(current: Set<Int>, count: Int): Set<Int> =
    current.map { it + count }.toSet()

/**
 * Single- or multi-source material manager used across all style-based methods.
 * Uses a single "加材料" action entry and a single ModalBottomSheet (never stacked)
 * for picking styles, pasting text, or configuring blocks, versions, candidates,
 * extract jobs, locks, excerpts, and imported books.
 */
@Composable
internal fun ForgeSourcesSection(
    title: String,
    sources: List<ForgeSource>,
    styles: List<DistillStyleSummary>,
    allowMultiple: Boolean,
    allowProse: Boolean = false,
    allowPrompt: Boolean = false,
    allowText: Boolean = false,
    allowBookMaterial: Boolean = false,
    showPrimaryBadge: Boolean = false,
    showSourceNumber: Boolean = false,
    showJobPicker: Boolean = false,
    onSourcesChange: (List<ForgeSource>) -> Unit,
    modifier: Modifier = Modifier,
    ui: ForgeWorkUi? = null,
    addLabel: String? = null,
    marks: List<ForgeSpan> = emptyList(),
    allowedMarkKinds: List<String> = emptyList(),
    onMarksChange: ((List<ForgeSpan>) -> Unit)? = null,
    onPrimaryStyleSwapped: ((oldPrimary: ForgeSource?, newPrimary: ForgeSource, reordered: List<ForgeSource>) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val bringIntoView = remember { BringIntoViewRequester() }
    var sheetState by remember { mutableStateOf<ForgeSourcesSheetState?>(null) }
    var localEmptyIndexes by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var pendingBookReplaceIndex by remember { mutableStateOf<Int?>(null) }

    val inputWork = ui?.workFor(null)
    val emptyIndexes = inputWork?.emptySourceIndexes ?: localEmptyIndexes

    fun updateEmptyIndexes(change: (Set<Int>) -> Set<Int>) {
        if (ui != null) {
            ui.updateWork(null) { w -> w.copy(emptySourceIndexes = change(w.emptySourceIndexes)) }
        } else {
            localEmptyIndexes = change(localEmptyIndexes)
        }
    }

    val hasMultipleSourceTypes = allowProse || allowPrompt || allowText

    fun openAddEntry() {
        sheetState = if (hasMultipleSourceTypes) {
            ForgeSourcesSheetState.AddMenu
        } else {
            ForgeSourcesSheetState.StylePicker(replaceIndex = null, fromAddMenu = false)
        }
    }

    // Registered at host level (never inside ModalBottomSheet) so file picker survives sheet dismissal.
    val launchBookPicker = rememberForgeBookPickerLauncher { picked ->
        val replaceIdx = pendingBookReplaceIndex
        pendingBookReplaceIndex = null
        if (replaceIdx != null && replaceIdx in sources.indices) {
            onSourcesChange(sources.mapIndexed { i, src -> if (i == replaceIdx) picked else src })
        } else {
            onSourcesChange(if (allowMultiple) sources + picked else listOf(picked))
        }
    }

    fun applyStyleAdditions(selected: List<DistillStyleSummary>, replaceIndex: Int?) {
        if (selected.isEmpty()) return
        val newSources = selected.map { summary ->
            ForgeSource(
                styleId = summary.id,
                revision = summary.revision,
                kind = "style",
                name = summary.name,
            )
        }
        if (replaceIndex != null && replaceIndex in sources.indices) {
            val oldSrc = sources[replaceIndex]
            val replacement = newSources.first()
            val updated = sources.mapIndexed { idx, item -> if (idx == replaceIndex) replacement else item }
            updateEmptyIndexes { it - replaceIndex }
            if (showPrimaryBadge && replaceIndex == 0 && oldSrc.styleId != replacement.styleId && onPrimaryStyleSwapped != null) {
                onPrimaryStyleSwapped(oldSrc, replacement, updated)
            } else {
                onSourcesChange(updated)
            }
            return
        }
        if (!allowMultiple) {
            val oldPrimary = sources.firstOrNull()
            val replacement = newSources.first()
            updateEmptyIndexes { emptySet() }
            if (showPrimaryBadge && oldPrimary != null && oldPrimary.styleId != replacement.styleId && onPrimaryStyleSwapped != null) {
                onPrimaryStyleSwapped(oldPrimary, replacement, listOf(replacement))
            } else {
                onSourcesChange(listOf(replacement))
            }
            return
        }
        // when adding the first style into a blend combination without a primary style, insert at index 0.
        val missingPrimary = showPrimaryBadge && sources.firstOrNull()?.kind != "style"
        if (missingPrimary) {
            val firstStyle = newSources.first()
            val restStyles = newSources.drop(1)
            val updated = buildList {
                add(firstStyle)
                addAll(sources)
                addAll(restStyles)
            }
            updateEmptyIndexes { remapEmptyIndexesAfterPrepend(it, 1) }
            onSourcesChange(updated)
        } else {
            onSourcesChange(sources + newSources)
        }
    }

    fun promoteToPrimary(index: Int) {
        val target = sources.getOrNull(index) ?: return
        if (target.kind != "style" || index <= 0) return
        val oldPrimary = sources.firstOrNull()
        val reordered = buildList {
            add(target)
            sources.forEachIndexed { idx, item -> if (idx != index) add(item) }
        }
        updateEmptyIndexes { remapEmptyIndexesAfterPromote(it, index) }
        if (onPrimaryStyleSwapped != null) {
            onPrimaryStyleSwapped(oldPrimary, target, reordered)
        } else {
            onSourcesChange(reordered)
        }
    }

    fun removeSourceAt(index: Int) {
        if (index !in sources.indices) return
        val removed = sources[index]
        val remaining = sources.filterIndexed { idx, _ -> idx != index }
        updateEmptyIndexes { remapEmptyIndexesAfterRemove(it, index) }
        if (showPrimaryBadge && index == 0 && removed.kind == "style" && onPrimaryStyleSwapped != null) {
            val nextPrimary = remaining.firstOrNull { it.kind == "style" }
            if (nextPrimary != null && remaining.firstOrNull() == nextPrimary) {
                onPrimaryStyleSwapped(removed, nextPrimary, remaining)
            } else {
                onSourcesChange(remaining)
            }
        } else {
            onSourcesChange(remaining)
        }
    }

    // Consume missingTarget("sources", optionalIndex) from bottom bar clicks.
    LaunchedEffect(ui?.missingTarget) {
        val target = ui?.missingTarget ?: return@LaunchedEffect
        if (target.sectionId != "sources") return@LaunchedEffect
        bringIntoView.bringIntoView()
        val targetIdx = target.itemId?.toIntOrNull()
        if (targetIdx != null && targetIdx in sources.indices) {
            sheetState = ForgeSourcesSheetState.ConfigureSource(targetIdx)
        } else if (showPrimaryBadge && sources.isNotEmpty() && sources.firstOrNull()?.kind != "style") {
            sheetState = ForgeSourcesSheetState.StylePicker(replaceIndex = null, fromAddMenu = false)
        } else {
            openAddEntry()
        }
        ui.consumeTarget()
    }

    val headerActionText = when {
        !addLabel.isNullOrBlank() -> addLabel
        allowMultiple -> stringResource(R.string.forge_work_add_material)
        sources.isEmpty() -> stringResource(R.string.forge_work_pick_style)
        else -> stringResource(R.string.forge_work_replace_material)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .bringIntoViewRequester(bringIntoView),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ForgeInputGroupHeader(
            title = title,
            actionLabel = headerActionText,
            onAction = {
                ui?.onAnchor(ForgeAnchor(sectionId = "sources"))
                if (!allowMultiple && sources.isNotEmpty()) {
                    sheetState = ForgeSourcesSheetState.StylePicker(replaceIndex = 0, fromAddMenu = false)
                } else {
                    openAddEntry()
                }
            },
        )

        if (sources.isEmpty()) {
            val emptyHint = if (styles.isEmpty() && !hasMultipleSourceTypes) {
                stringResource(R.string.forge_work_no_styles_hint)
            } else {
                headerActionText
            }
            ForgeInputSettingRow(
                title = emptyHint,
                showTopDivider = false,
                showChevron = styles.isNotEmpty() || hasMultipleSourceTypes,
                onClick = if (styles.isNotEmpty() || hasMultipleSourceTypes) {
                    { openAddEntry() }
                } else {
                    null
                },
            )
        } else {
            sources.forEachIndexed { index, source ->
                ForgeSourceRowItem(
                    index = index,
                    source = source,
                    styles = styles,
                    isPrimary = showPrimaryBadge && index == 0 && source.kind == "style",
                    isEmptySelection = index in emptyIndexes,
                    showTopDivider = index > 0,
                    onClick = {
                        ui?.onAnchor(ForgeAnchor(sectionId = "sources", blockId = source.styleId.ifBlank { null }))
                        sheetState = ForgeSourcesSheetState.ConfigureSource(index)
                    },
                )
            }
        }

        // Legacy wrong-order or missing primary style helper in Blend
        if (showPrimaryBadge && sources.isNotEmpty() && sources.firstOrNull()?.kind != "style") {
            val firstStyleIdx = sources.indexOfFirst { it.kind == "style" }
            val firstStyleName = firstStyleIdx.takeIf { it >= 0 }
                ?.let { forgeSourceDisplayName(sources[it], styles) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_work_blend_missing_primary),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                    color = colors.error,
                    modifier = Modifier.weight(1f),
                )
                if (firstStyleIdx >= 0 && firstStyleName != null) {
                    ForgeInputChip(
                        label = stringResource(R.string.forge_work_blend_promote_primary, firstStyleName),
                        selected = true,
                        onClick = { promoteToPrimary(firstStyleIdx) },
                    )
                } else if (styles.isNotEmpty()) {
                    ForgeInputChip(
                        label = stringResource(R.string.forge_work_blend_pick_primary),
                        selected = true,
                        onClick = {
                            sheetState = ForgeSourcesSheetState.StylePicker(replaceIndex = null, fromAddMenu = false)
                        },
                    )
                }
            }
        }
    }

    // Single unified ModalBottomSheet (AddMenu / StylePicker / AddText / ConfigureSource)
    sheetState?.let { currentSheet ->
        ForgeSourcesBottomSheet(
            state = currentSheet,
            sources = sources,
            styles = styles,
            allowMultiple = allowMultiple,
            allowProse = allowProse,
            allowPrompt = allowPrompt,
            allowText = allowText,
            allowBookMaterial = allowBookMaterial,
            showPrimaryBadge = showPrimaryBadge,
            showJobPicker = showJobPicker,
            emptyIndexes = emptyIndexes,
            marks = marks,
            allowedMarkKinds = allowedMarkKinds,
            onMarksChange = onMarksChange,
            onNavigate = { next -> sheetState = next },
            onDismiss = { sheetState = null },
            onAddStyles = { picked, replaceIdx ->
                applyStyleAdditions(picked, replaceIdx)
                sheetState = null
            },
            onAddTextSource = { kind, name, body ->
                val created = ForgeSource(kind = kind, name = name.trim(), text = body)
                onSourcesChange(if (allowMultiple) sources + created else listOf(created))
                sheetState = null
            },
            onLaunchBookPicker = { replaceIdx ->
                pendingBookReplaceIndex = replaceIdx
                sheetState = null
                launchBookPicker()
            },
            onUpdateSource = { index, updated ->
                onSourcesChange(sources.mapIndexed { idx, item -> if (idx == index) updated else item })
            },
            onSetEmptyIndex = { index, isEmpty ->
                updateEmptyIndexes { cur -> if (isEmpty) cur + index else cur - index }
            },
            onPromotePrimary = { index ->
                promoteToPrimary(index)
                sheetState = ForgeSourcesSheetState.ConfigureSource(0)
            },
            onRemoveSource = { index ->
                removeSourceAt(index)
                sheetState = null
            },
        )
    }
}

@Composable
private fun ForgeSourceRowItem(
    index: Int,
    source: ForgeSource,
    styles: List<DistillStyleSummary>,
    isPrimary: Boolean,
    isEmptySelection: Boolean,
    showTopDivider: Boolean,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val displayName = forgeSourceDisplayName(source, styles)
    val unnamedBlock = stringResource(R.string.forge_work_unnamed_block)

    val summaryBlocks = remember(styles, source.styleId) {
        styles.firstOrNull { it.id == source.styleId }?.blocks.orEmpty()
    }
    // Load full blocks when viewing a specific historical version/candidate, or if summary blocks are empty.
    val needsSnapshotBlocks = source.kind == "style" &&
        source.styleId.isNotBlank() &&
        (!source.versionId.isNullOrBlank() || !source.candidateId.isNullOrBlank() || summaryBlocks.isEmpty())
    val snapshotData = rememberForgeStyleData(
        source = source.takeIf { needsSnapshotBlocks },
        loadExtra = false,
    )

    val valueText = when {
        isEmptySelection -> stringResource(R.string.forge_work_blocks_empty_short)
        source.kind == "style" -> {
            val snapshotPrefix = when {
                !source.versionId.isNullOrBlank() ->
                    stringResource(R.string.forge_work_snapshot_version) + " · "
                !source.candidateId.isNullOrBlank() ->
                    stringResource(R.string.forge_work_snapshot_candidate) + " · "
                else -> ""
            }
            val blockTitles: List<String> = if (needsSnapshotBlocks && snapshotData.resolvedBlocks.isNotEmpty()) {
                val enabled = snapshotData.resolvedBlocks.filter { it.enabled }
                val selected = if (source.blockIds == null) enabled else enabled.filter { it.id in source.blockIds }
                selected.map { forgeInputBlockTitle(it.title, it.key, unnamedBlock) }
            } else {
                val enabled = summaryBlocks.filter { it.enabled }
                val selected = if (source.blockIds == null) enabled else enabled.filter { it.id in source.blockIds }
                selected.map { forgeInputBlockTitle(it.title, it.key, unnamedBlock) }
            }
            if (blockTitles.isNotEmpty()) {
                snapshotPrefix + blockTitles.joinToString(" ")
            } else if (source.blockIds != null) {
                snapshotPrefix + stringResource(R.string.forge_work_blocks_selected, source.blockIds.size)
            } else {
                snapshotPrefix.trimEnd(' ', '·')
            }
        }
        else -> {
            val kindLabel = when (source.kind) {
                "prose" -> stringResource(R.string.forge_work_kind_prose)
                "prompt" -> stringResource(R.string.forge_work_kind_prompt)
                else -> stringResource(R.string.forge_work_kind_text)
            }
            if (source.text.isNotBlank()) {
                "$kindLabel · ${formatBookChars(context, source.text.length)}"
            } else {
                kindLabel
            }
        }
    }

    val primaryBadge = if (isPrimary) stringResource(R.string.forge_work_primary_badge) else null
    val compareBadge = if (!source.stepId.isNullOrBlank() || source.name.startsWith("来自对炼")) {
        stringResource(R.string.forge_work_from_compare_badge)
    } else {
        null
    }

    ForgeInputSettingRow(
        title = displayName,
        value = valueText,
        badge = primaryBadge,
        secondaryBadge = compareBadge,
        valueColor = if (isEmptySelection) colors.error else colors.onSurfaceVariant,
        showChevron = true,
        showTopDivider = showTopDivider,
        onClick = onClick,
    )
}

@Composable
private fun ForgeSourcesBottomSheet(
    state: ForgeSourcesSheetState,
    sources: List<ForgeSource>,
    styles: List<DistillStyleSummary>,
    allowMultiple: Boolean,
    allowProse: Boolean,
    allowPrompt: Boolean,
    allowText: Boolean,
    allowBookMaterial: Boolean,
    showPrimaryBadge: Boolean,
    showJobPicker: Boolean,
    emptyIndexes: Set<Int>,
    marks: List<ForgeSpan>,
    allowedMarkKinds: List<String>,
    onMarksChange: ((List<ForgeSpan>) -> Unit)?,
    onNavigate: (ForgeSourcesSheetState) -> Unit,
    onDismiss: () -> Unit,
    onAddStyles: (List<DistillStyleSummary>, replaceIndex: Int?) -> Unit,
    onAddTextSource: (kind: String, name: String, body: String) -> Unit,
    onLaunchBookPicker: (replaceIndex: Int?) -> Unit,
    onUpdateSource: (Int, ForgeSource) -> Unit,
    onSetEmptyIndex: (Int, Boolean) -> Unit,
    onPromotePrimary: (Int) -> Unit,
    onRemoveSource: (Int) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 18.dp),
            ) {
                when (state) {
                    ForgeSourcesSheetState.AddMenu -> ForgeAddMaterialMenuContent(
                        allowMultiple = allowMultiple,
                        allowProse = allowProse,
                        allowPrompt = allowPrompt,
                        allowText = allowText,
                        hasStyles = styles.isNotEmpty(),
                        onPickStyle = {
                            onNavigate(ForgeSourcesSheetState.StylePicker(replaceIndex = null, fromAddMenu = true))
                        },
                        onAddProse = {
                            onNavigate(ForgeSourcesSheetState.AddText(kind = "prose", fromAddMenu = true))
                        },
                        onPickBook = { onLaunchBookPicker(null) },
                        onAddPrompt = {
                            onNavigate(ForgeSourcesSheetState.AddText(kind = "prompt", fromAddMenu = true))
                        },
                        onAddText = {
                            onNavigate(ForgeSourcesSheetState.AddText(kind = "text", fromAddMenu = true))
                        },
                    )

                    is ForgeSourcesSheetState.StylePicker -> ForgeStylePickerContent(
                        styles = styles,
                        existingStyleIds = sources.filter { it.kind == "style" }.mapTo(HashSet()) { it.styleId },
                        multiSelect = allowMultiple && state.replaceIndex == null,
                        showBack = state.fromAddMenu,
                        onBack = { onNavigate(ForgeSourcesSheetState.AddMenu) },
                        onConfirm = { picked -> onAddStyles(picked, state.replaceIndex) },
                    )

                    is ForgeSourcesSheetState.AddText -> ForgeAddTextSourceContent(
                        kind = state.kind,
                        showBack = state.fromAddMenu,
                        onBack = { onNavigate(ForgeSourcesSheetState.AddMenu) },
                        onCancel = onDismiss,
                        onConfirm = { name, body -> onAddTextSource(state.kind, name, body) },
                    )

                    is ForgeSourcesSheetState.ConfigureSource -> {
                        val source = sources.getOrNull(state.index)
                        if (source == null) {
                            LaunchedEffect(Unit) { onDismiss() }
                        } else {
                            ForgeSourceConfigContent(
                                source = source,
                                subPage = state.subPage,
                                styles = styles,
                                isEmptySelection = state.index in emptyIndexes,
                                canSetPrimary = allowMultiple && showPrimaryBadge && source.kind == "style" && state.index > 0,
                                allowBookMaterial = allowBookMaterial && source.kind == "style",
                                showJobPicker = showJobPicker && source.kind == "style",
                                allowProseBookReplace = allowProse && source.kind == "prose",
                                marks = marks,
                                allowedMarkKinds = if (onMarksChange != null && (!showPrimaryBadge || state.index == 0)) {
                                    allowedMarkKinds
                                } else {
                                    emptyList()
                                },
                                onMarksChange = onMarksChange,
                                onSubPageChange = { next ->
                                    onNavigate(state.copy(subPage = next))
                                },
                                onUpdate = { updated -> onUpdateSource(state.index, updated) },
                                onSetEmpty = { isEmpty -> onSetEmptyIndex(state.index, isEmpty) },
                                onPromotePrimary = { onPromotePrimary(state.index) },
                                onReplaceStyle = {
                                    onNavigate(
                                        ForgeSourcesSheetState.StylePicker(
                                            replaceIndex = state.index,
                                            fromAddMenu = false,
                                        ),
                                    )
                                },
                                onReimportBook = { onLaunchBookPicker(state.index) },
                                onRemove = { onRemoveSource(state.index) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ForgeSheetHeader(
    title: String,
    showBack: Boolean = false,
    onBack: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (showBack && onBack != null) {
            IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = HugeIcons.ArrowLeft01,
                    contentDescription = stringResource(R.string.forge_work_back),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) trailing()
    }
}

@Composable
private fun ForgeAddMaterialMenuContent(
    allowMultiple: Boolean,
    allowProse: Boolean,
    allowPrompt: Boolean,
    allowText: Boolean,
    hasStyles: Boolean,
    onPickStyle: () -> Unit,
    onAddProse: () -> Unit,
    onPickBook: () -> Unit,
    onAddPrompt: () -> Unit,
    onAddText: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ForgeSheetHeader(title = stringResource(R.string.forge_work_add_material))
    var rowCount = 0
    ForgeInputSettingRow(
        title = stringResource(R.string.forge_work_kind_style),
        value = if (hasStyles) {
            stringResource(
                if (allowMultiple) R.string.forge_work_add_style_desc
                else R.string.forge_work_add_style_single_desc,
            )
        } else {
            stringResource(R.string.forge_work_no_styles_hint)
        },
        valueColor = colors.onSurfaceVariant,
        showTopDivider = rowCount++ > 0,
        showChevron = hasStyles,
        onClick = if (hasStyles) onPickStyle else null,
    )
    if (allowProse) {
        ForgeInputSettingRow(
            title = stringResource(R.string.forge_work_kind_prose),
            value = stringResource(R.string.forge_work_add_prose_desc),
            showTopDivider = rowCount++ > 0,
            onClick = onAddProse,
        )
        ForgeInputSettingRow(
            title = stringResource(R.string.forge_work_add_book),
            value = stringResource(R.string.forge_work_add_book_desc),
            showTopDivider = rowCount++ > 0,
            onClick = onPickBook,
        )
    }
    if (allowPrompt) {
        ForgeInputSettingRow(
            title = stringResource(R.string.forge_work_kind_prompt),
            value = stringResource(R.string.forge_work_add_prompt_desc),
            showTopDivider = rowCount++ > 0,
            onClick = onAddPrompt,
        )
    }
    if (allowText) {
        ForgeInputSettingRow(
            title = stringResource(R.string.forge_work_kind_text),
            value = stringResource(R.string.forge_work_add_text_desc),
            showTopDivider = rowCount++ > 0,
            onClick = onAddText,
        )
    }
}

@Composable
private fun ForgeStylePickerContent(
    styles: List<DistillStyleSummary>,
    existingStyleIds: Set<String>,
    multiSelect: Boolean,
    showBack: Boolean,
    onBack: () -> Unit,
    onConfirm: (List<DistillStyleSummary>) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var query by remember { mutableStateOf("") }
    var selectedIds by remember { mutableStateOf<List<String>>(emptyList()) }

    val filtered = remember(styles, query) {
        val needle = query.trim()
        if (needle.isEmpty()) styles
        else styles.filter { s ->
            s.name.contains(needle, ignoreCase = true) ||
                s.effectiveSummary.contains(needle, ignoreCase = true)
        }
    }

    ForgeSheetHeader(
        title = stringResource(R.string.forge_work_pick_style),
        showBack = showBack,
        onBack = onBack,
    )

    if (styles.size > 4) {
        ForgeInputTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.forge_work_search_styles_hint),
            singleLine = true,
            leadingIcon = {
                Icon(
                    HugeIcons.Search01,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            },
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }

    if (styles.isEmpty()) {
        Text(
            text = stringResource(R.string.forge_work_no_styles_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 20.dp),
        )
        return
    }

    if (filtered.isEmpty()) {
        Text(
            text = stringResource(R.string.forge_work_search_styles_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 20.dp),
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 380.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        filtered.forEachIndexed { idx, summary ->
            val checked = summary.id in selectedIds
            val alreadyIn = summary.id in existingStyleIds
            val name = summary.name.ifBlank { stringResource(R.string.forge_work_unnamed_style) }
            if (idx > 0) {
                HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .background(if (checked) forgeInputSelectionTint(colors) else Color.Transparent)
                    .clickable {
                        if (multiSelect) {
                            selectedIds = if (checked) selectedIds - summary.id else selectedIds + summary.id
                        } else {
                            onConfirm(listOf(summary))
                        }
                    }
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (multiSelect) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 15.sp,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (alreadyIn) {
                            Text(
                                text = stringResource(R.string.forge_work_style_already_added),
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                color = colors.primary,
                            )
                        }
                    }
                    if (summary.effectiveSummary.isNotBlank()) {
                        Text(
                            text = summary.effectiveSummary,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (!multiSelect && alreadyIn) {
                    Icon(
                        HugeIcons.Tick02,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }

    if (multiSelect) {
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = {
                val byId = styles.associateBy { it.id }
                onConfirm(selectedIds.mapNotNull { byId[it] })
            },
            enabled = selectedIds.isNotEmpty(),
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp),
        ) {
            Text(
                text = if (selectedIds.isNotEmpty()) {
                    stringResource(R.string.forge_work_add_selected_count, selectedIds.size)
                } else {
                    stringResource(R.string.forge_work_add)
                },
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun ForgeAddTextSourceContent(
    kind: String,
    showBack: Boolean,
    onBack: () -> Unit,
    onCancel: () -> Unit,
    onConfirm: (name: String, body: String) -> Unit,
) {
    var name by remember(kind) { mutableStateOf("") }
    var text by remember(kind) { mutableStateOf("") }
    val titleRes = when (kind) {
        "prose" -> R.string.forge_work_add_prose
        "prompt" -> R.string.forge_work_add_prompt
        else -> R.string.forge_work_add_text
    }
    val hintRes = when (kind) {
        "prose" -> R.string.forge_work_prose_hint
        "prompt" -> R.string.forge_work_prompt_hint
        else -> R.string.forge_work_text_hint
    }

    ForgeSheetHeader(
        title = stringResource(titleRes),
        showBack = showBack,
        onBack = onBack,
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ForgeInputTextField(
            value = name,
            onValueChange = { name = it },
            placeholder = stringResource(R.string.forge_work_source_name_hint),
            singleLine = true,
        )
        ForgeInputTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = stringResource(hintRes),
            minLines = 4,
            maxLines = 10,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.forge_work_cancel))
            }
            Button(
                onClick = { onConfirm(name, text) },
                enabled = text.isNotBlank(),
                modifier = Modifier.height(40.dp),
            ) {
                Text(stringResource(R.string.forge_work_add))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeSourceConfigContent(
    source: ForgeSource,
    subPage: SourceConfigSubPage,
    styles: List<DistillStyleSummary>,
    isEmptySelection: Boolean,
    canSetPrimary: Boolean,
    allowBookMaterial: Boolean,
    showJobPicker: Boolean,
    allowProseBookReplace: Boolean,
    marks: List<ForgeSpan>,
    allowedMarkKinds: List<String>,
    onMarksChange: ((List<ForgeSpan>) -> Unit)?,
    onSubPageChange: (SourceConfigSubPage) -> Unit,
    onUpdate: (ForgeSource) -> Unit,
    onSetEmpty: (Boolean) -> Unit,
    onPromotePrimary: () -> Unit,
    onReplaceStyle: () -> Unit,
    onReimportBook: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val displayName = forgeSourceDisplayName(source, styles)
    val styleData = rememberForgeStyleData(source.takeIf { it.kind == "style" }, loadExtra = true)
    val unnamedBlock = stringResource(R.string.forge_work_unnamed_block)

    if (source.kind != "style") {
        ForgeNonStyleSourceConfigContent(
            source = source,
            displayName = displayName,
            allowProseBookReplace = allowProseBookReplace,
            onUpdate = onUpdate,
            onReimportBook = onReimportBook,
            onRemove = onRemove,
        )
        return
    }

    when (subPage) {
        SourceConfigSubPage.MAIN -> {
            ForgeSheetHeader(title = displayName)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (styleData.loading) {
                    Text(
                        text = stringResource(R.string.forge_work_loading),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    val blocks = styleData.resolvedBlocks
                    if (blocks.isNotEmpty()) {
                        val enabledIds = remember(blocks) { blocks.filter { it.enabled }.map { it.id } }
                        val enabledSet = remember(enabledIds) { enabledIds.toSet() }
                        val effectiveSelectedIds: Set<String> = when {
                            isEmptySelection -> emptySet()
                            source.blockIds == null -> enabledSet
                            else -> source.blockIds.filterTo(LinkedHashSet()) { it in enabledSet }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            blocks.forEach { block ->
                                val rawTitle = forgeInputBlockTitle(block.title, block.key, unnamedBlock)
                                if (!block.enabled) {
                                    // Disabled blocks must never light up as sent.
                                    ForgeInputChip(
                                        label = stringResource(R.string.forge_work_block_disabled_suffix, rawTitle),
                                        selected = false,
                                        enabled = false,
                                        onClick = {},
                                    )
                                } else {
                                    val isSelected = block.id in effectiveSelectedIds
                                    ForgeInputChip(
                                        label = rawTitle,
                                        selected = isSelected,
                                        onClick = {
                                            val next = if (isSelected) {
                                                effectiveSelectedIds - block.id
                                            } else {
                                                effectiveSelectedIds + block.id
                                            }
                                            if (next.isEmpty()) {
                                                // Keep empty selection in WorkCopy instead of expanding to null or writing invalid emptyList().
                                                onSetEmpty(true)
                                            } else {
                                                onSetEmpty(false)
                                                val ordered = enabledIds.filter { it in next }
                                                onUpdate(source.copy(blockIds = ordered))
                                            }
                                        },
                                    )
                                }
                            }
                            // Explicit "Select all" restores null.
                            if (isEmptySelection || source.blockIds != null) {
                                ForgeInputChip(
                                    label = stringResource(R.string.forge_work_select_all),
                                    selected = false,
                                    onClick = {
                                        onSetEmpty(false)
                                        onUpdate(source.copy(blockIds = null))
                                    },
                                )
                            }
                        }

                        if (isEmptySelection) {
                            Surface(
                                shape = RoundedCornerShape(LocalDesign.current.corner),
                                color = colors.errorContainer.copy(alpha = 0.55f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.forge_work_blocks_empty_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onErrorContainer,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        ForgeInputChip(
                                            label = stringResource(R.string.forge_work_blocks_select_all_enabled),
                                            selected = true,
                                            onClick = {
                                                onSetEmpty(false)
                                                onUpdate(source.copy(blockIds = null))
                                            },
                                        )
                                        ForgeInputChip(
                                            label = stringResource(R.string.forge_work_remove),
                                            selected = false,
                                            onClick = onRemove,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(2.dp))

                    val snapshotLabel = when {
                        !source.versionId.isNullOrBlank() -> {
                            val ver = styleData.versions.firstOrNull { it.id == source.versionId }
                            if (ver != null) {
                                val suffix = if (ver.isFinalized) {
                                    stringResource(R.string.forge_work_version_finalized)
                                } else {
                                    ver.name
                                }
                                stringResource(R.string.forge_work_version_item, ver.versionNumber, suffix).trim()
                            } else {
                                stringResource(R.string.forge_work_snapshot_version)
                            }
                        }
                        !source.candidateId.isNullOrBlank() -> {
                            val cand = styleData.candidates.firstOrNull { it.id == source.candidateId }
                            if (cand != null) {
                                stringResource(R.string.forge_work_candidate_item, cand.attempt)
                            } else {
                                stringResource(R.string.forge_work_snapshot_candidate)
                            }
                        }
                        else -> stringResource(R.string.forge_work_snapshot_current)
                    }

                    Column(modifier = Modifier.fillMaxWidth()) {
                        ForgeInputSettingRow(
                            title = stringResource(R.string.forge_work_which_draft),
                            value = snapshotLabel,
                            showTopDivider = false,
                            onClick = { onSubPageChange(SourceConfigSubPage.SNAPSHOT) },
                        )

                        if (styleData.resolvedBlocks.isNotEmpty()) {
                            ForgeInputSettingRow(
                                title = stringResource(R.string.forge_work_excerpts_row_label),
                                value = if (source.ranges.isEmpty()) {
                                    stringResource(R.string.forge_work_note_none)
                                } else {
                                    stringResource(R.string.forge_work_locks_count_short, source.ranges.size)
                                },
                                onClick = { onSubPageChange(SourceConfigSubPage.EXCERPTS) },
                            )
                        }

                        if (allowedMarkKinds.isNotEmpty() && onMarksChange != null) {
                            ForgeInputSettingRow(
                                title = stringResource(R.string.forge_work_locks_row_label),
                                value = if (marks.isEmpty()) {
                                    stringResource(R.string.forge_work_note_none)
                                } else {
                                    stringResource(R.string.forge_work_locks_count_short, marks.size)
                                },
                                onClick = { onSubPageChange(SourceConfigSubPage.LOCKS) },
                            )
                        }

                        if (allowBookMaterial) {
                            val matName = styleData.materials
                                .firstOrNull { it.id == source.materialId }
                                ?.let { it.title.ifBlank { it.fileName } }
                                ?: stringResource(R.string.forge_work_none)
                            ForgeInputSettingRow(
                                title = stringResource(R.string.forge_work_material_pick),
                                value = matName,
                                onClick = { onSubPageChange(SourceConfigSubPage.BOOK_MATERIAL) },
                            )
                        }

                        if (showJobPicker) {
                            val jobLabel = styleData.jobs
                                .firstOrNull { it.jobId == source.jobId }
                                ?.let { formatForgeJobLabel(context, it) }
                                ?: stringResource(R.string.forge_work_none)
                            ForgeInputSettingRow(
                                title = stringResource(R.string.forge_work_job_pick),
                                value = jobLabel,
                                onClick = { onSubPageChange(SourceConfigSubPage.EXTRACT_JOB) },
                            )
                        }

                        if (canSetPrimary) {
                            ForgeInputSettingRow(
                                title = stringResource(R.string.forge_work_set_primary),
                                onClick = onPromotePrimary,
                            )
                        }

                        ForgeInputSettingRow(
                            title = stringResource(R.string.forge_work_replace_material),
                            onClick = onReplaceStyle,
                        )

                        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 42.dp)
                                .clickable(role = Role.Button, onClick = onRemove)
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(HugeIcons.Delete01, null, tint = colors.error, modifier = Modifier.size(16.dp))
                            Text(
                                text = stringResource(R.string.forge_work_remove),
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp),
                                color = colors.error,
                            )
                        }
                    }
                }
            }
        }

        SourceConfigSubPage.SNAPSHOT -> {
            ForgeSourceSnapshotSubPage(
                source = source,
                styleData = styleData,
                onBack = { onSubPageChange(SourceConfigSubPage.MAIN) },
                onSelect = { updated ->
                    onSetEmpty(false)
                    onUpdate(updated)
                    onSubPageChange(SourceConfigSubPage.MAIN)
                },
            )
        }

        SourceConfigSubPage.EXCERPTS -> {
            ForgeSheetHeader(
                title = stringResource(R.string.forge_work_excerpts_row_label),
                showBack = true,
                onBack = { onSubPageChange(SourceConfigSubPage.MAIN) },
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ForgeSourceSpanPickerContent(
                    blocks = styleData.resolvedBlocks,
                    ranges = source.ranges,
                    onRangesChange = { nextRanges -> onUpdate(source.copy(ranges = nextRanges)) },
                )
            }
        }

        SourceConfigSubPage.LOCKS -> {
            ForgeSheetHeader(
                title = stringResource(R.string.forge_work_locks_title),
                showBack = true,
                onBack = { onSubPageChange(SourceConfigSubPage.MAIN) },
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onMarksChange != null) {
                    ForgeMarksEditorContent(
                        blocks = styleData.resolvedBlocks,
                        marks = marks,
                        allowedKinds = allowedMarkKinds,
                        onMarksChange = onMarksChange,
                    )
                }
            }
        }

        SourceConfigSubPage.BOOK_MATERIAL -> {
            ForgeSheetHeader(
                title = stringResource(R.string.forge_work_material_pick),
                showBack = true,
                onBack = { onSubPageChange(SourceConfigSubPage.MAIN) },
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (styleData.materials.isEmpty()) {
                    Text(
                        text = stringResource(R.string.forge_work_material_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    ForgePickableOptionRow(
                        label = stringResource(R.string.forge_work_none),
                        selected = source.materialId == null,
                        showTopDivider = false,
                        onClick = {
                            onUpdate(source.copy(materialId = null))
                            onSubPageChange(SourceConfigSubPage.MAIN)
                        },
                    )
                    styleData.materials.forEach { mat ->
                        ForgePickableOptionRow(
                            label = mat.title.ifBlank { mat.fileName },
                            selected = source.materialId == mat.id,
                            showTopDivider = true,
                            onClick = {
                                onUpdate(source.copy(materialId = mat.id))
                                onSubPageChange(SourceConfigSubPage.MAIN)
                            },
                        )
                    }
                }
            }
        }

        SourceConfigSubPage.EXTRACT_JOB -> {
            ForgeSourceJobSubPage(
                source = source,
                jobs = styleData.jobs,
                onBack = { onSubPageChange(SourceConfigSubPage.MAIN) },
                onSelect = { jobId ->
                    onUpdate(source.copy(jobId = jobId))
                    onSubPageChange(SourceConfigSubPage.MAIN)
                },
            )
        }
    }
}

@Composable
private fun ForgeSourceSnapshotSubPage(
    source: ForgeSource,
    styleData: ForgeLoadedStyleData,
    onBack: () -> Unit,
    onSelect: (ForgeSource) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var showAllVersions by remember(source.styleId) { mutableStateOf(false) }
    var showAllCandidates by remember(source.styleId) { mutableStateOf(false) }

    ForgeSheetHeader(
        title = stringResource(R.string.forge_work_which_draft),
        showBack = true,
        onBack = onBack,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 440.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        ForgePickableOptionRow(
            label = stringResource(R.string.forge_work_snapshot_current),
            selected = source.versionId == null && source.candidateId == null,
            showTopDivider = false,
            onClick = {
                onSelect(
                    source.copy(
                        revision = styleData.detail?.revision ?: source.revision,
                        versionId = null,
                        candidateId = null,
                    ),
                )
            },
        )

        if (styleData.versions.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.forge_work_snapshot_version),
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            val shownVersions = if (showAllVersions || styleData.versions.size <= COLLAPSED_LIST_INITIAL_LIMIT) {
                styleData.versions
            } else {
                styleData.versions.take(COLLAPSED_LIST_INITIAL_LIMIT)
            }
            shownVersions.forEachIndexed { idx, ver ->
                val suffix = if (ver.isFinalized) {
                    stringResource(R.string.forge_work_version_finalized)
                } else {
                    ver.name
                }
                val label = stringResource(R.string.forge_work_version_item, ver.versionNumber, suffix).trim()
                val timeStr = formatForgeTimestamp(ver.createdAt)
                ForgePickableOptionRow(
                    label = label,
                    subtitle = timeStr.ifBlank { null },
                    selected = source.versionId == ver.id,
                    showTopDivider = idx > 0,
                    onClick = { onSelect(source.copy(versionId = ver.id, candidateId = null)) },
                )
            }
            if (styleData.versions.size > COLLAPSED_LIST_INITIAL_LIMIT) {
                TextButton(
                    onClick = { showAllVersions = !showAllVersions },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (showAllVersions) {
                            stringResource(R.string.forge_work_collapse_items)
                        } else {
                            stringResource(R.string.forge_work_show_all_items, styleData.versions.size)
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }

        if (styleData.candidates.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.forge_work_snapshot_candidate),
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            val shownCandidates = if (showAllCandidates || styleData.candidates.size <= COLLAPSED_LIST_INITIAL_LIMIT) {
                styleData.candidates
            } else {
                styleData.candidates.take(COLLAPSED_LIST_INITIAL_LIMIT)
            }
            shownCandidates.forEachIndexed { idx, cand ->
                val timeStr = formatForgeTimestamp(cand.updatedAt.takeIf { it > 0L } ?: cand.createdAt)
                ForgePickableOptionRow(
                    label = stringResource(R.string.forge_work_candidate_item, cand.attempt),
                    subtitle = timeStr.ifBlank { null },
                    selected = source.candidateId == cand.id,
                    showTopDivider = idx > 0,
                    onClick = { onSelect(source.copy(versionId = null, candidateId = cand.id)) },
                )
            }
            if (styleData.candidates.size > COLLAPSED_LIST_INITIAL_LIMIT) {
                TextButton(
                    onClick = { showAllCandidates = !showAllCandidates },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (showAllCandidates) {
                            stringResource(R.string.forge_work_collapse_items)
                        } else {
                            stringResource(R.string.forge_work_show_all_items, styleData.candidates.size)
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

private fun formatForgeJobLabel(context: android.content.Context, job: DistillJobBrief): String {
    val time = formatForgeTimestamp(job.updatedAt)
    return if (time.isNotBlank()) {
        context.getString(R.string.forge_work_job_item_label, job.attempt, time)
    } else {
        context.getString(R.string.forge_work_job_item_attempt, job.attempt)
    }
}

@Composable
private fun ForgeSourceJobSubPage(
    source: ForgeSource,
    jobs: List<DistillJobBrief>,
    onBack: () -> Unit,
    onSelect: (String?) -> Unit,
) {
    val context = LocalContext.current
    var showAll by remember(source.styleId) { mutableStateOf(false) }

    ForgeSheetHeader(
        title = stringResource(R.string.forge_work_job_pick),
        showBack = true,
        onBack = onBack,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 420.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        ForgePickableOptionRow(
            label = stringResource(R.string.forge_work_none),
            selected = source.jobId == null,
            showTopDivider = false,
            onClick = { onSelect(null) },
        )
        val shown = if (showAll || jobs.size <= COLLAPSED_LIST_INITIAL_LIMIT) {
            jobs
        } else {
            jobs.take(COLLAPSED_LIST_INITIAL_LIMIT)
        }
        shown.forEach { job ->
            ForgePickableOptionRow(
                label = formatForgeJobLabel(context, job),
                selected = source.jobId == job.jobId,
                showTopDivider = true,
                onClick = { onSelect(job.jobId) },
            )
        }
        if (jobs.size > COLLAPSED_LIST_INITIAL_LIMIT) {
            TextButton(
                onClick = { showAll = !showAll },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
            ) {
                Text(
                    text = if (showAll) {
                        stringResource(R.string.forge_work_collapse_items)
                    } else {
                        stringResource(R.string.forge_work_show_all_items, jobs.size)
                    },
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@Composable
private fun ForgePickableOptionRow(
    label: String,
    subtitle: String? = null,
    selected: Boolean,
    showTopDivider: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxWidth()) {
        if (showTopDivider) {
            HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .background(if (selected) forgeInputSelectionTint(colors) else Color.Transparent)
                .clickable(role = Role.RadioButton, onClick = onClick)
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 14.5.sp,
                        lineHeight = 20.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            if (selected) {
                Icon(
                    HugeIcons.Tick02,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun ForgeNonStyleSourceConfigContent(
    source: ForgeSource,
    displayName: String,
    allowProseBookReplace: Boolean,
    onUpdate: (ForgeSource) -> Unit,
    onReimportBook: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val isLargeText = source.text.length > LARGE_SOURCE_TEXT_THRESHOLD
    var pageIndex by remember(source.text.length) { mutableIntStateOf(0) }

    ForgeSheetHeader(title = displayName)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 460.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ForgeInputTextField(
            value = source.name,
            onValueChange = { onUpdate(source.copy(name = it)) },
            placeholder = stringResource(R.string.forge_work_source_name_hint),
            singleLine = true,
        )

        if (isLargeText) {
            // Imported full books are never stuffed into a TextField for character-by-character editing.
            val totalLen = source.text.length
            val pageCount = ((totalLen - 1) / LARGE_SOURCE_PREVIEW_PAGE_CHARS) + 1
            val safePage = pageIndex.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
            val start = safePage * LARGE_SOURCE_PREVIEW_PAGE_CHARS
            val end = minOf(start + LARGE_SOURCE_PREVIEW_PAGE_CHARS, totalLen)
            val slice = remember(source.text, start, end) { source.text.substring(start, end) }

            Text(
                text = stringResource(R.string.forge_work_large_text_notice, formatBookChars(context, totalLen)),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                color = colors.onSurfaceVariant,
            )

            if (pageCount > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    ForgeInputChip(
                        label = stringResource(R.string.forge_book_preview_prev),
                        selected = false,
                        enabled = safePage > 0,
                        onClick = { pageIndex = (safePage - 1).coerceAtLeast(0) },
                    )
                    Text(
                        text = stringResource(R.string.forge_book_preview_segment, safePage + 1, pageCount),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                        color = colors.onSurfaceVariant,
                    )
                    ForgeInputChip(
                        label = stringResource(R.string.forge_book_preview_next),
                        selected = false,
                        enabled = safePage < pageCount - 1,
                        onClick = { pageIndex = (safePage + 1).coerceAtMost(pageCount - 1) },
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(LocalDesign.current.corner),
                color = colors.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 240.dp),
            ) {
                SelectionContainer {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp),
                    ) {
                        Text(
                            text = slice,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontSize = 14.5.sp,
                                lineHeight = 23.sp,
                            ),
                            color = colors.onSurface,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (allowProseBookReplace) {
                    ForgeInputChip(
                        label = stringResource(R.string.forge_work_large_text_reimport),
                        selected = true,
                        onClick = onReimportBook,
                    )
                }
                ForgeInputChip(
                    label = stringResource(R.string.forge_work_large_text_clear),
                    selected = false,
                    onClick = { onUpdate(source.copy(text = "")) },
                )
            }
        } else {
            ForgeInputTextField(
                value = source.text,
                onValueChange = { onUpdate(source.copy(text = it)) },
                placeholder = stringResource(
                    when (source.kind) {
                        "prose" -> R.string.forge_work_prose_hint
                        "prompt" -> R.string.forge_work_prompt_hint
                        else -> R.string.forge_work_text_hint
                    },
                ),
                minLines = 3,
                maxLines = 8,
            )
            if (allowProseBookReplace) {
                ForgeInputChip(
                    label = stringResource(R.string.forge_work_large_text_reimport),
                    selected = false,
                    onClick = onReimportBook,
                )
            }
        }

        HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .clickable(role = Role.Button, onClick = onRemove)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(HugeIcons.Delete01, null, tint = colors.error, modifier = Modifier.size(16.dp))
            Text(
                text = stringResource(R.string.forge_work_remove),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp),
                color = colors.error,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeSourceSpanPickerContent(
    blocks: List<DistillBlock>,
    ranges: List<ForgeSpan>,
    onRangesChange: (List<ForgeSpan>) -> Unit,
) {
    val unnamedBlock = stringResource(R.string.forge_work_unnamed_block)
    var activeBlockId by remember(blocks) { mutableStateOf(blocks.firstOrNull { it.enabled }?.id ?: blocks.firstOrNull()?.id) }
    val activeBlock = blocks.firstOrNull { it.id == activeBlockId } ?: blocks.firstOrNull()
    if (activeBlock == null) return

    if (blocks.size > 1) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            blocks.filter { it.enabled }.forEach { block ->
                ForgeInputChip(
                    label = forgeInputBlockTitle(block.title, block.key, unnamedBlock),
                    selected = block.id == activeBlock.id,
                    onClick = { activeBlockId = block.id },
                )
            }
        }
    }
    ForgeSpanSelectorBox(
        text = activeBlock.content,
        spans = ranges.filter { it.blockId == activeBlock.id },
        actionButtons = { start, end, quote, clearSelection ->
            FilledTonalButton(
                onClick = {
                    val next = ForgeSpan(
                        blockId = activeBlock.id,
                        start = start,
                        end = end,
                        quote = quote,
                        kind = "keep",
                    )
                    onRangesChange(ranges + next)
                    clearSelection()
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.forge_work_add_excerpt_span),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        },
    )
    if (ranges.isNotEmpty()) {
        ForgeSpanChipList(
            spans = ranges,
            onRemove = { idx -> onRangesChange(ranges.filterIndexed { i, _ -> i != idx }) },
        )
    }
}

// ---- Locks & pre-marking section (used across all style-based methods) ----

@Composable
internal fun ForgeMarksSection(
    title: String,
    source: ForgeSource?,
    marks: List<ForgeSpan>,
    allowedKinds: List<String>,
    onMarksChange: (List<ForgeSpan>) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (source == null && marks.isEmpty()) return
    val styleData = rememberForgeStyleData(source?.takeIf { it.kind == "style" }, loadExtra = false)
    var expanded by remember(title) { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxWidth()) {
        ForgeInputSettingRow(
            title = title,
            value = if (marks.isNotEmpty()) {
                stringResource(R.string.forge_work_locks_count_short, marks.size)
            } else {
                stringResource(R.string.forge_work_note_none)
            },
            expandedState = expanded,
            showTopDivider = true,
            onClick = { expanded = !expanded },
        )
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ForgeMarksEditorContent(
                    blocks = styleData.resolvedBlocks,
                    marks = marks,
                    allowedKinds = allowedKinds,
                    onMarksChange = onMarksChange,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeMarksEditorContent(
    blocks: List<DistillBlock>,
    marks: List<ForgeSpan>,
    allowedKinds: List<String>,
    onMarksChange: (List<ForgeSpan>) -> Unit,
) {
    val unnamedBlock = stringResource(R.string.forge_work_unnamed_block)
    var activeBlockId by remember(blocks) { mutableStateOf(blocks.firstOrNull { it.enabled }?.id ?: blocks.firstOrNull()?.id) }
    val activeBlock = blocks.firstOrNull { it.id == activeBlockId } ?: blocks.firstOrNull()

    if (marks.isNotEmpty()) {
        ForgeSpanChipList(
            spans = marks,
            onRemove = { idx -> onMarksChange(marks.filterIndexed { i, _ -> i != idx }) },
        )
    }
    if (activeBlock != null) {
        if (blocks.size > 1) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                blocks.forEach { block ->
                    ForgeInputChip(
                        label = forgeInputBlockTitle(block.title, block.key, unnamedBlock),
                        selected = block.id == activeBlock.id,
                        onClick = { activeBlockId = block.id },
                    )
                }
            }
        }

        if ("lock" in allowedKinds && activeBlock.content.isNotBlank()) {
            val wholeLocked = marks.any {
                it.kind == "lock" && it.blockId == activeBlock.id &&
                    it.start == 0 && it.end == activeBlock.content.length
            }
            val toggleWholeLock: () -> Unit = {
                if (wholeLocked) {
                    onMarksChange(
                        marks.filterNot {
                            it.kind == "lock" && it.blockId == activeBlock.id &&
                                it.start == 0 && it.end == activeBlock.content.length
                        },
                    )
                } else {
                    onMarksChange(
                        marks + ForgeSpan(
                            blockId = activeBlock.id,
                            start = 0,
                            end = activeBlock.content.length,
                            quote = activeBlock.content,
                            kind = "lock",
                        ),
                    )
                }
            }
            if (wholeLocked) {
                FilledTonalButton(
                    onClick = toggleWholeLock,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Icon(HugeIcons.LockOpen, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = stringResource(R.string.forge_work_mark_unlock_block),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            } else {
                OutlinedButton(
                    onClick = toggleWholeLock,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Icon(HugeIcons.Lock, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = stringResource(R.string.forge_work_mark_lock_block),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }

        ForgeSpanSelectorBox(
            text = activeBlock.content,
            spans = marks.filter { it.blockId == activeBlock.id },
            actionButtons = { start, end, quote, clearSelection ->
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    allowedKinds.forEach { kind ->
                        val labelRes = when (kind) {
                            "lock" -> R.string.forge_work_mark_lock
                            "delete" -> R.string.forge_work_mark_delete
                            "keep" -> R.string.forge_work_mark_keep
                            else -> R.string.forge_work_mark_comment
                        }
                        FilledTonalButton(
                            onClick = {
                                onMarksChange(
                                    marks + ForgeSpan(
                                        blockId = activeBlock.id,
                                        start = start,
                                        end = end,
                                        quote = quote,
                                        kind = kind,
                                    ),
                                )
                                clearSelection()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Text(stringResource(labelRes), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            },
        )
    }
}

@Composable
internal fun ForgeSpanSelectorBox(
    text: String,
    spans: List<ForgeSpan>,
    actionButtons: @Composable (start: Int, end: Int, quote: String, clearSelection: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val corner = LocalDesign.current.corner
    var tfv by remember(text) { mutableStateOf(TextFieldValue(text = text, selection = TextRange.Zero)) }
    val lockBg = colors.primaryContainer.copy(alpha = 0.6f)
    val delBg = colors.errorContainer.copy(alpha = 0.6f)
    val keepBg = colors.secondaryContainer.copy(alpha = 0.6f)
    val commentBg = colors.tertiaryContainer.copy(alpha = 0.6f)

    val visualTransformation = remember(text, spans, lockBg, delBg, keepBg, commentBg) {
        VisualTransformation { incoming ->
            if (spans.isEmpty() || incoming.text != text) {
                TransformedText(incoming, OffsetMapping.Identity)
            } else {
                val annotated = buildAnnotatedString {
                    append(incoming.text)
                    spans.forEach { span ->
                        val s = span.start.coerceIn(0, incoming.text.length)
                        val e = span.end.coerceIn(s, incoming.text.length)
                        if (s < e) {
                            val bg = when (span.kind) {
                                "delete" -> delBg
                                "keep" -> keepBg
                                "comment" -> commentBg
                                else -> lockBg
                            }
                            addStyle(SpanStyle(background = bg), s, e)
                        }
                    }
                }
                TransformedText(annotated, OffsetMapping.Identity)
            }
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.forge_work_span_hint),
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
            color = colors.onSurfaceVariant,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp, max = 200.dp)
                .clip(RoundedCornerShape(corner))
                .background(colors.surfaceContainerHigh)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            BasicTextField(
                value = tfv,
                onValueChange = { incoming ->
                    tfv = tfv.copy(selection = incoming.selection)
                },
                readOnly = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 14.5.sp,
                    lineHeight = 23.sp,
                    color = colors.onSurface,
                ),
                cursorBrush = SolidColor(colors.primary),
                visualTransformation = visualTransformation,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (!tfv.selection.collapsed && text.isNotEmpty()) {
            val s = tfv.selection.min.coerceIn(0, text.length)
            val e = tfv.selection.max.coerceIn(s, text.length)
            if (s < e) {
                val quote = text.substring(s, e)
                actionButtons(s, e, quote) {
                    tfv = tfv.copy(selection = TextRange(e))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeSpanChipList(
    spans: List<ForgeSpan>,
    onRemove: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        spans.forEachIndexed { idx, span ->
            val kindLabel = when (span.kind) {
                "lock" -> stringResource(R.string.forge_work_mark_lock)
                "delete" -> stringResource(R.string.forge_work_mark_delete)
                "keep" -> stringResource(R.string.forge_work_mark_keep)
                else -> stringResource(R.string.forge_work_mark_comment)
            }
            val snippet = span.quote.replace('\n', ' ').take(22).let {
                if (span.quote.length > 22) "$it…" else it
            }
            val text = buildString {
                append(kindLabel)
                append(" · ")
                append(snippet)
                if (span.comment.isNotBlank()) {
                    append(" — ")
                    append(span.comment.take(18))
                }
            }
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = when (span.kind) {
                    "delete" -> colors.errorContainer.copy(alpha = 0.65f)
                    "keep" -> colors.secondaryContainer.copy(alpha = 0.7f)
                    "comment" -> colors.surfaceContainerHigh
                    else -> forgeInputSegmentSelectedTint(colors)
                },
            ) {
                Row(
                    modifier = Modifier.padding(start = 8.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .clickable(role = Role.Button) { onRemove(idx) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.forge_work_remove),
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Compact frameless target template picker row (built-in + user templates).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeTemplatePickerRow(
    selectedTemplateId: String?,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val repository = koinInject<DistillRepository>()
    val templateLoader = koinInject<DistillTemplateLoader>()
    var templates by remember { mutableStateOf<List<DistillTemplate>>(emptyList()) }
    var expanded by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        templates = try {
            val userTemplates = runCatching { repository.listUserTemplates() }.getOrDefault(emptyList())
            templateLoader.listAllTemplates(userTemplates)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    val currentName = templates.firstOrNull { it.id == selectedTemplateId }?.name
        ?: stringResource(R.string.forge_work_template_default)

    Column(modifier = modifier.fillMaxWidth()) {
        ForgeInputSettingRow(
            title = stringResource(R.string.forge_work_template_label),
            value = currentName,
            expandedState = expanded,
            showTopDivider = true,
            onClick = { expanded = !expanded },
        )
        if (expanded) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ForgeInputChip(
                    label = stringResource(R.string.forge_work_template_default),
                    selected = selectedTemplateId.isNullOrBlank(),
                    onClick = {
                        onSelect(null)
                        expanded = false
                    },
                )
                templates.forEach { tpl ->
                    ForgeInputChip(
                        label = tpl.name,
                        selected = selectedTemplateId == tpl.id,
                        onClick = {
                            onSelect(tpl.id)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

/**
 * Reusable Trial Task Bank & inline task editor + optional Writing Identity / Assistant picker.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeTaskSection(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
    styleIdForBank: String? = null,
    showIdentityConfig: Boolean = true,
    compactDefault: Boolean = false,
    modifier: Modifier = Modifier,
    ui: ForgeWorkUi? = null,
) {
    val trialService = koinInject<DistillTrialService>()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val bringIntoView = remember { BringIntoViewRequester() }

    var expanded by remember(compactDefault) { mutableStateOf(!compactDefault || draft.tasks.isEmpty()) }
    var bankOpen by remember { mutableStateOf(false) }
    var bankScopeStyle by remember { mutableStateOf(false) }
    var publicTasks by remember { mutableStateOf<List<DistillTrialTask>>(emptyList()) }
    var styleTasks by remember { mutableStateOf<List<DistillTrialTask>>(emptyList()) }
    var editingTask by remember { mutableStateOf<DistillTrialTask?>(null) }

    LaunchedEffect(ui?.missingTarget) {
        val target = ui?.missingTarget ?: return@LaunchedEffect
        if (target.sectionId != "tasks") return@LaunchedEffect
        expanded = true
        if (draft.tasks.isEmpty()) bankOpen = true
        bringIntoView.bringIntoView()
        ui.consumeTarget()
    }

    LaunchedEffect(bankOpen, styleIdForBank) {
        if (!bankOpen) return@LaunchedEffect
        publicTasks = try {
            runCatching { trialService.publicTasks() }.getOrDefault(emptyList()).filterNot { it.deleted }
        } catch (e: CancellationException) {
            throw e
        }
        styleTasks = if (!styleIdForBank.isNullOrBlank()) {
            try {
                runCatching { trialService.library(styleIdForBank).tasks }
                    .getOrDefault(emptyList())
                    .filter { it.styleId == styleIdForBank && !it.deleted }
            } catch (e: CancellationException) {
                throw e
            }
        } else {
            emptyList()
        }
    }

    val summaryValue = when {
        draft.tasks.isEmpty() -> stringResource(R.string.forge_work_task_row_empty)
        draft.tasks.size == 1 -> draft.tasks.first().title.ifBlank {
            draft.tasks.first().prompt.take(18)
        }
        else -> stringResource(R.string.forge_work_tasks_count, draft.tasks.size)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .bringIntoViewRequester(bringIntoView),
    ) {
        if (compactDefault) {
            ForgeInputSettingRow(
                title = stringResource(R.string.forge_work_task_row_label),
                value = summaryValue,
                expandedState = expanded,
                showTopDivider = true,
                onClick = {
                    ui?.onAnchor(ForgeAnchor(sectionId = "tasks"))
                    expanded = !expanded
                },
            )
        } else {
            ForgeInputGroupHeader(
                title = stringResource(R.string.forge_work_tasks_title),
                subtitle = if (draft.tasks.isNotEmpty()) {
                    stringResource(R.string.forge_work_tasks_count, draft.tasks.size)
                } else {
                    null
                },
            )
        }

        if (!compactDefault || expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (draft.tasks.isEmpty()) {
                    Text(
                        text = stringResource(R.string.forge_work_task_empty_hint),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp),
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        draft.tasks.forEachIndexed { idx, task ->
                            if (idx > 0) {
                                HorizontalDivider(thickness = 0.65.dp, color = colors.outlineVariant.copy(alpha = 0.8f))
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = task.title.ifBlank { "#${idx + 1}" },
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontSize = 15.sp,
                                            lineHeight = 21.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = colors.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = forgeTaskModeLabel(task.mode),
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                        color = colors.onSurfaceVariant,
                                    )
                                    IconButton(
                                        onClick = { editingTask = task },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            HugeIcons.PencilEdit01,
                                            stringResource(R.string.forge_work_edit),
                                            Modifier.size(16.dp),
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            onChange(draft.copy(tasks = draft.tasks.filterNot { it.id == task.id }))
                                        },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            HugeIcons.Delete01,
                                            stringResource(R.string.forge_work_remove),
                                            Modifier.size(16.dp),
                                            tint = colors.error,
                                        )
                                    }
                                }
                                Text(
                                    text = task.prompt,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontSize = 14.sp,
                                        lineHeight = 21.sp,
                                    ),
                                    color = colors.onSurface,
                                )
                                if (task.focus.isNotBlank()) {
                                    Text(
                                        text = task.focus,
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                        color = colors.primary,
                                    )
                                }
                            }
                        }
                    }
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ForgeInputChip(
                        label = stringResource(R.string.forge_work_task_bank),
                        selected = bankOpen,
                        onClick = { bankOpen = !bankOpen },
                    )
                    ForgeInputChip(
                        label = stringResource(R.string.forge_work_task_new),
                        selected = false,
                        onClick = {
                            editingTask = DistillTrialTask(
                                id = Uuid.random().toString(),
                                styleId = null,
                                title = "",
                                mode = "free",
                                prompt = "",
                            )
                        },
                    )
                }

                if (bankOpen) {
                    Surface(
                        shape = RoundedCornerShape(LocalDesign.current.corner),
                        color = colors.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!styleIdForBank.isNullOrBlank()) {
                                ForgeInputSegmentedBar(
                                    labels = listOf(
                                        stringResource(R.string.forge_work_task_bank_public),
                                        stringResource(R.string.forge_work_task_bank_style),
                                    ),
                                    selectedIndex = if (bankScopeStyle) 1 else 0,
                                    onSelect = { bankScopeStyle = it == 1 },
                                )
                            }
                            val shown = if (bankScopeStyle && !styleIdForBank.isNullOrBlank()) styleTasks else publicTasks
                            val activeIds = remember(draft.tasks) { draft.tasks.map { it.id }.toSet() }
                            if (shown.isEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (bankScopeStyle && !styleIdForBank.isNullOrBlank()) {
                                                R.string.forge_work_task_bank_empty_style
                                            } else {
                                                R.string.forge_work_task_bank_empty_public
                                            },
                                        ),
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                                        color = colors.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = {
                                            editingTask = DistillTrialTask(
                                                id = Uuid.random().toString(),
                                                styleId = null,
                                                title = "",
                                                mode = "free",
                                                prompt = "",
                                            )
                                        },
                                    ) {
                                        Text(stringResource(R.string.forge_work_task_new))
                                    }
                                }
                            } else {
                                shown.forEachIndexed { idx, bankTask ->
                                    val checked = bankTask.id in activeIds
                                    if (idx > 0) {
                                        HorizontalDivider(
                                            thickness = 0.65.dp,
                                            color = colors.outlineVariant.copy(alpha = 0.65f),
                                        )
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                val next = if (checked) {
                                                    draft.tasks.filterNot { it.id == bankTask.id }
                                                } else {
                                                    draft.tasks + bankTask
                                                }
                                                onChange(draft.copy(tasks = next))
                                            }
                                            .padding(vertical = 8.dp),
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = null,
                                            modifier = Modifier.padding(top = 1.dp).size(20.dp),
                                        )
                                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = bankTask.title.ifBlank { bankTask.prompt.take(24) },
                                                style = MaterialTheme.typography.bodyMedium.copy(
                                                    fontSize = 14.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                            )
                                            Text(
                                                text = bankTask.prompt,
                                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                                color = colors.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (showIdentityConfig) {
                    ForgeIdentityPicker(draft = draft, onChange = onChange)
                }
            }
        }
    }

    editingTask?.let { initial ->
        ForgeTaskEditorDialog(
            initial = initial,
            styleIdForBank = styleIdForBank,
            onDismiss = { editingTask = null },
            onConfirm = { updated ->
                val exists = draft.tasks.any { it.id == updated.id }
                val next = if (exists) {
                    draft.tasks.map { if (it.id == updated.id) updated else it }
                } else {
                    draft.tasks + updated
                }
                onChange(draft.copy(tasks = next))
                editingTask = null
            },
            onSaveToBank = { taskToSave, targetStyleId ->
                scope.launch {
                    runCatching {
                        val prepared = taskToSave.copy(
                            id = Uuid.random().toString(),
                            styleId = targetStyleId,
                            revision = 0,
                            builtIn = false,
                        )
                        trialService.saveTask(prepared)
                    }.onSuccess { saved ->
                        if (targetStyleId == null) {
                            publicTasks = publicTasks.filterNot { it.id == saved.id } + saved
                        } else {
                            styleTasks = styleTasks.filterNot { it.id == saved.id } + saved
                        }
                        toaster.show(context.getString(R.string.forge_work_task_saved), ToastType.Success)
                    }.onFailure {
                        toaster.show(
                            context.getString(R.string.forge_work_task_save_failed_safe),
                            ToastType.Error,
                        )
                    }
                }
            },
        )
    }
}

/**
 * Task editor migrated to ModalBottomSheet.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ForgeTaskEditorDialog(
    initial: DistillTrialTask,
    styleIdForBank: String?,
    onDismiss: () -> Unit,
    onConfirm: (DistillTrialTask) -> Unit,
    onSaveToBank: ((DistillTrialTask, targetStyleId: String?) -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    var title by remember(initial.id) { mutableStateOf(initial.title) }
    var mode by remember(initial.id) { mutableStateOf(initial.mode.ifBlank { "free" }) }
    var prompt by remember(initial.id) { mutableStateOf(initial.prompt) }
    var material by remember(initial.id) { mutableStateOf(initial.material) }
    var focus by remember(initial.id) { mutableStateOf(initial.focus) }
    val valid = prompt.isNotBlank() && (mode == "free" || material.isNotBlank())
    val modeOptions = listOf("free", "rewrite", "continue")

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ForgeSheetHeader(title = stringResource(R.string.forge_work_task_new))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ForgeInputTextField(
                        value = title,
                        onValueChange = { title = it },
                        placeholder = stringResource(R.string.forge_work_task_title_hint),
                        singleLine = true,
                    )
                    ForgeInputSegmentedBar(
                        labels = modeOptions.map { forgeTaskModeLabel(it) },
                        selectedIndex = modeOptions.indexOf(mode).coerceAtLeast(0),
                        onSelect = { idx -> mode = modeOptions[idx] },
                    )
                    ForgeInputTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        placeholder = stringResource(R.string.forge_work_task_prompt_hint),
                        minLines = 2,
                        maxLines = 6,
                    )
                    if (mode != "free") {
                        ForgeInputTextField(
                            value = material,
                            onValueChange = { material = it },
                            placeholder = stringResource(R.string.forge_work_task_material_hint),
                            minLines = 2,
                            maxLines = 6,
                        )
                    }
                    ForgeInputTextField(
                        value = focus,
                        onValueChange = { focus = it },
                        placeholder = stringResource(R.string.forge_work_task_focus_hint),
                        minLines = 1,
                        maxLines = 3,
                    )
                    if (onSaveToBank != null && valid) {
                        val currentTask = initial.copy(
                            title = title.trim(),
                            mode = mode,
                            prompt = prompt.trim(),
                            material = material,
                            focus = focus.trim(),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = { onSaveToBank(currentTask, null) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.forge_work_task_save_public), style = MaterialTheme.typography.labelMedium)
                            }
                            if (!styleIdForBank.isNullOrBlank()) {
                                OutlinedButton(
                                    onClick = { onSaveToBank(currentTask, styleIdForBank) },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.forge_work_task_save_style), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.forge_work_cancel))
                    }
                    Button(
                        onClick = {
                            onConfirm(
                                initial.copy(
                                    title = title.trim(),
                                    mode = mode,
                                    prompt = prompt.trim(),
                                    material = if (mode == "free") "" else material,
                                    focus = focus.trim(),
                                ),
                            )
                        },
                        enabled = valid,
                        modifier = Modifier.height(40.dp),
                    ) {
                        Text(stringResource(R.string.forge_work_done))
                    }
                }
            }
        }
    }
}

@Composable
internal fun forgeTaskModeLabel(mode: String): String = when (mode) {
    "rewrite" -> stringResource(R.string.forge_work_task_mode_rewrite)
    "continue" -> stringResource(R.string.forge_work_task_mode_continue)
    else -> stringResource(R.string.forge_work_task_mode_free)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ForgeIdentityPicker(
    draft: ForgeDraft,
    onChange: (ForgeDraft) -> Unit,
) {
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val assistants = remember(settings.assistants, draft.assistantId) {
        settings.assistants.filter { it.enabled || it.id.toString() == draft.assistantId }
    }
    val selectedAssistant = assistants.firstOrNull { it.id.toString() == draft.assistantId }
    val summary = selectedAssistant?.let { it.name.ifBlank { stringResource(assistantNameFallback(it.id)) } }
        ?: stringResource(R.string.forge_work_identity_standalone)
    var expanded by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        ForgeInputSettingRow(
            title = stringResource(R.string.forge_work_identity_section),
            value = summary,
            expandedState = expanded,
            showTopDivider = true,
            onClick = { expanded = !expanded },
        )
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ForgeInputTextField(
                    value = draft.identity,
                    onValueChange = { onChange(draft.copy(identity = it)) },
                    placeholder = stringResource(R.string.forge_work_identity_hint),
                    minLines = 2,
                    maxLines = 4,
                )
                if (draft.identity != DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY) {
                    TextButton(
                        onClick = { onChange(draft.copy(identity = DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY)) },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(stringResource(R.string.forge_work_reset), style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (assistants.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.forge_work_assistant_label),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ForgeInputChip(
                            label = stringResource(R.string.forge_work_assistant_none),
                            selected = draft.assistantId.isNullOrBlank(),
                            onClick = { onChange(draft.copy(assistantId = null)) },
                        )
                        assistants.forEach { assistant ->
                            val idStr = assistant.id.toString()
                            ForgeInputChip(
                                label = assistant.name.ifBlank { stringResource(assistantNameFallback(assistant.id)) },
                                selected = draft.assistantId == idStr,
                                onClick = { onChange(draft.copy(assistantId = idStr)) },
                            )
                        }
                    }
                }
            }
        }
    }
}
