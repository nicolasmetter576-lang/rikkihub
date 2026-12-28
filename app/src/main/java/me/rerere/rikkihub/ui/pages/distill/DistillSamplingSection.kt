package me.rerere.rikkihub.ui.pages.distill

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialService
import me.rerere.rikkihub.data.distill.DistillSampling
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.data.distill.DistillTextRange
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.random.Random

internal const val DEFAULT_SAMPLING_COUNT = 12
internal const val DEFAULT_SAMPLING_LENGTH = 2000
private const val SAMPLE_SEGMENT_PREVIEW_MAX_CHARS = 8_000

internal enum class DistillSamplingSheetTab {
    SAMPLES,
    EXCLUDED,
}

internal data class SampleRangeEntry(
    val material: DistillMaterial,
    val range: DistillTextRange,
    val chapterTitle: String,
)

internal fun allowedRangesForMaterial(
    material: DistillMaterial,
    selectedIndices: Set<Int>,
): List<DistillTextRange> {
    val selected = buildSelectedRanges(material.sections, selectedIndices)
    if (selected.isEmpty()) return emptyList()
    val validExcluded = material.excluded
        .map { it.normalized() }
        .filter { !it.isEmpty && it.start < material.charLength }
        .map { DistillTextRange(it.start.coerceAtLeast(0), it.end.coerceAtMost(material.charLength)) }
        .filter { !it.isEmpty }
    return if (validExcluded.isEmpty()) {
        selected
    } else {
        DistillMaterialService.subtractRanges(selected, validExcluded)
    }
}

internal fun isTaskSamplingActive(activeMaterials: List<DistillMaterial>): Boolean =
    activeMaterials.any { it.sampling.mode != DistillSampling.MODE_FULL }

internal fun isMaterialAssignedToTargetBlocks(
    blockIds: List<String>,
    targetBlocks: List<DistillTemplateBlock>,
): Boolean {
    if (blockIds.isEmpty() || targetBlocks.isEmpty()) return false
    val targetIds = targetBlocks.mapTo(HashSet(targetBlocks.size)) { it.id }
    return blockIds.any { it in targetIds }
}

/** Positive non-zero 31-bit integer seed matching Web `createRandomSamplingSeed`. */
internal fun createRandomSamplingSeed(previousSeed: Long = 0L): Long {
    var next = Random.nextInt(1, Int.MAX_VALUE).toLong()
    if (previousSeed in 1L..Int.MAX_VALUE.toLong() && next == previousSeed) {
        next = (next % (Int.MAX_VALUE - 2L)) + 2L
    }
    return next
}

internal fun normalizeSamplingSeed(seed: Long): Int {
    val masked = (seed and 0x7FFF_FFFFL).toInt()
    return if (masked == 0) 1 else masked
}

/** 32-bit Mulberry32 PRNG bit-compatible with Web `distill-ranges.ts`. */
private class Mulberry32(seed: Int) {
    private var state: Int = seed xor 0x9e3779b9.toInt()

    fun nextDouble(): Double {
        state += 0x6d2b79f5
        var t = (state xor (state ushr 15)) * (state or 1)
        t = (t + (t xor (t ushr 7)) * (t or 61)) xor t
        val unsigned = (t xor (t ushr 14)).toLong() and 0xFFFF_FFFFL
        return unsigned.toDouble() / 4294967296.0
    }
}

internal fun effectiveRangesForMaterial(
    material: DistillMaterial,
    selectedIndices: Set<Int>,
    taskSamplingActive: Boolean = material.sampling.mode != DistillSampling.MODE_FULL,
): List<DistillTextRange> {
    val allowed = allowedRangesForMaterial(material, selectedIndices)
    if (allowed.isEmpty()) return emptyList()
    val sampling = material.sampling
    if (taskSamplingActive && sampling.mode == DistillSampling.MODE_FULL) return emptyList()
    if (sampling.mode == DistillSampling.MODE_FULL) return allowed
    if (sampling.ranges.isEmpty()) return emptyList()
    return DistillMaterialService.intersectRanges(sampling.ranges, allowed)
}

internal fun mergeNormalizedRanges(ranges: List<DistillTextRange>): List<DistillTextRange> {
    val sorted = ranges
        .map { it.normalized() }
        .filter { !it.isEmpty }
        .sortedWith(compareBy<DistillTextRange>({ it.start }, { it.end }))
    if (sorted.isEmpty()) return emptyList()
    val merged = ArrayList<DistillTextRange>(sorted.size)
    for (r in sorted) {
        val last = merged.lastOrNull()
        if (last != null && r.start <= last.end) {
            merged[merged.lastIndex] = DistillTextRange(last.start, maxOf(last.end, r.end))
        } else {
            merged.add(r)
        }
    }
    return merged
}

internal fun hasRangeNeedingReview(material: DistillMaterial): Boolean {
    if (material.rangesNeedReview) return true
    val max = material.charLength
    val badSample = material.sampling.ranges.any { it.start < 0 || it.end > max || it.start >= it.end }
    val badExcluded = material.excluded.any { it.start < 0 || it.end > max || it.start >= it.end }
    return badSample || badExcluded
}

internal fun estimateTokensForRanges(
    material: DistillMaterial,
    ranges: List<DistillTextRange>,
): Int {
    if (ranges.isEmpty() || material.sections.isEmpty()) return 0
    var total = 0L
    for (section in material.sections) {
        val secLen = (section.end - section.start).coerceAtLeast(0)
        if (secLen == 0 || section.tokens <= 0) continue
        var covered = 0L
        for (range in ranges) {
            val overlapStart = maxOf(section.start, range.start)
            val overlapEnd = minOf(section.end, range.end)
            if (overlapEnd > overlapStart) {
                covered += (overlapEnd - overlapStart)
            }
        }
        if (covered > 0L) {
            total += (section.tokens.toLong() * covered / secLen.toLong()).coerceAtLeast(1L)
        }
    }
    return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/**
 * Computes uniform or seeded-random ranges across one or more active materials by mapping every
 * active material's allowed ranges onto a single continuous virtual coordinate space and projecting
 * each picked window back into real UTF-16 coordinates (splitting cleanly across excluded gaps).
 */
internal fun computeMultiMaterialSampleRanges(
    activeMaterials: List<DistillMaterial>,
    selectedByMaterialId: (DistillMaterial) -> Set<Int>,
    mode: String,
    count: Int,
    length: Int,
    seed: Long,
): Map<String, List<DistillTextRange>> {
    data class Piece(
        val materialId: String,
        val virtualStart: Long,
        val virtualEnd: Long,
        val realStart: Int,
    )

    val pieces = ArrayList<Piece>()
    var cursor = 0L
    for (material in activeMaterials) {
        val allowed = allowedRangesForMaterial(material, selectedByMaterialId(material))
        for (r in allowed) {
            val len = r.length.toLong()
            if (len <= 0L) continue
            pieces.add(Piece(material.id, cursor, cursor + len, r.start))
            cursor += len
        }
    }
    if (cursor <= 0L) {
        return activeMaterials.associate { it.id to emptyList() }
    }

    val safeCount = count.coerceAtLeast(1)
    val safeLen = length.coerceAtLeast(1).toLong()
    val virtualWindows = ArrayList<LongRange>(safeCount)

    if (cursor <= safeLen) {
        virtualWindows.add(0L until cursor)
    } else {
        val maxStart = (cursor - safeLen).coerceAtLeast(0L)
        val halfLen = safeLen / 2L
        if (mode == DistillSampling.MODE_RANDOM) {
            val rng = Mulberry32(normalizeSamplingSeed(seed))
            repeat(safeCount) {
                val center = floor(cursor.toDouble() * rng.nextDouble()).toLong()
                val start = (center - halfLen).coerceIn(0L, maxStart)
                val end = minOf(cursor, start + safeLen)
                if (end > start) {
                    virtualWindows.add(start until end)
                }
            }
        } else {
            // Uniform: center at floor(total * (i + 0.5) / count), shifted within [0, max(0, total - length)].
            for (i in 0 until safeCount) {
                val center = floor(cursor.toDouble() * ((i.toDouble() + 0.5) / safeCount.toDouble())).toLong()
                val start = (center - halfLen).coerceIn(0L, maxStart)
                val end = minOf(cursor, start + safeLen)
                if (end > start) {
                    virtualWindows.add(start until end)
                }
            }
        }
    }

    // Merge overlapping virtual windows so deduplication is exact.
    val mergedVirtual = ArrayList<Pair<Long, Long>>()
    for (w in virtualWindows.sortedWith(compareBy<LongRange>({ it.first }, { it.last }))) {
        val start = w.first
        val end = w.last + 1L
        val prev = mergedVirtual.lastOrNull()
        if (prev != null && start <= prev.second) {
            mergedVirtual[mergedVirtual.lastIndex] = prev.first to maxOf(prev.second, end)
        } else {
            mergedVirtual.add(start to end)
        }
    }

    val byMaterial = LinkedHashMap<String, MutableList<DistillTextRange>>(activeMaterials.size)
    activeMaterials.forEach { byMaterial[it.id] = ArrayList() }

    for ((vStart, vEnd) in mergedVirtual) {
        for (piece in pieces) {
            if (piece.virtualEnd <= vStart) continue
            if (piece.virtualStart >= vEnd) break
            val oStart = maxOf(vStart, piece.virtualStart)
            val oEnd = minOf(vEnd, piece.virtualEnd)
            if (oEnd > oStart) {
                val realStart = piece.realStart + (oStart - piece.virtualStart).toInt()
                val realEnd = piece.realStart + (oEnd - piece.virtualStart).toInt()
                byMaterial[piece.materialId]?.add(DistillTextRange(realStart, realEnd))
            }
        }
    }

    return byMaterial.mapValues { (_, list) -> mergeNormalizedRanges(list) }
}

/** Ensures computed sample boundaries never split a UTF-16 surrogate pair when text is readable. */
internal suspend fun snapRangesToSurrogateBoundaries(
    materialService: DistillMaterialService,
    material: DistillMaterial,
    ranges: List<DistillTextRange>,
): List<DistillTextRange> {
    if (!material.textAvailable || ranges.isEmpty()) return ranges
    val max = material.charLength
    val out = ArrayList<DistillTextRange>(ranges.size)
    for (raw in ranges) {
        var s = raw.start.coerceIn(0, max)
        var e = raw.end.coerceIn(s, max)
        if (s in 1 until max) {
            val pair = materialService.readText(material.id, s - 1, s + 1)
            if (pair != null && pair.length == 2 && pair[0].isHighSurrogate() && pair[1].isLowSurrogate()) {
                s += 1
            }
        }
        if (e in 1 until max) {
            val pair = materialService.readText(material.id, e - 1, e + 1)
            if (pair != null && pair.length == 2 && pair[0].isHighSurrogate() && pair[1].isLowSurrogate()) {
                e -= 1
            }
        }
        if (e > s) out.add(DistillTextRange(s, e))
    }
    return mergeNormalizedRanges(out)
}

internal fun formatSamplePercentage(sampleChars: Int, allowedChars: Int): String {
    if (allowedChars <= 0 || sampleChars <= 0) return "0%"
    val pct = (sampleChars.toDouble() * 100.0 / allowedChars.toDouble()).coerceIn(0.0, 100.0)
    return if (pct < 1.0) {
        String.format(Locale.US, "%.1f%%", pct)
    } else if (pct >= 99.5) {
        "100%"
    } else {
        val tenths = (pct * 10.0).roundToInt()
        if (tenths % 10 == 0) "${tenths / 10}%" else "${tenths / 10}.${tenths % 10}%"
    }
}

@Composable
internal fun DistillFlatSegmentedBar(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    itemTestTags: List<String> = emptyList(),
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    val outerCorner = LocalDesign.current.corner
    val innerCorner = (outerCorner - 2.dp).coerceAtLeast(4.dp)
    val selectedBg = if (dark) {
        lerp(colors.surfaceContainerLow, colors.primaryContainer, 0.65f)
    } else {
        lerp(colors.primaryContainer, colors.primary, 0.08f)
    }
    val selectedFg = if (dark) {
        colors.onSurface
    } else {
        lerp(colors.primary, colors.onSurface, 0.35f)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 34.dp)
            .clip(RoundedCornerShape(outerCorner))
            .background(colors.surfaceContainerHigh)
            .padding(2.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        labels.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            val tag = itemTestTags.getOrNull(index)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 30.dp)
                    .clip(RoundedCornerShape(innerCorner))
                    .background(if (selected) selectedBg else Color.Transparent)
                    .then(if (tag != null) Modifier.testTag(tag) else Modifier)
                    .selectable(
                        selected = selected,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onSelect(index) },
                    )
                    .padding(horizontal = 6.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (selected) selectedFg else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun BookSourceController.stagedSamplingMode(): String = pendingSamplingMode.takeIf {
    it == DistillSampling.MODE_UNIFORM ||
        it == DistillSampling.MODE_RANDOM ||
        it == DistillSampling.MODE_MANUAL
} ?: DistillSampling.MODE_UNIFORM

private fun BookSourceController.stagedSamplingDiffers(activeMaterials: List<DistillMaterial>): Boolean {
    val committed = activeMaterials.firstOrNull { it.sampling.mode != DistillSampling.MODE_FULL }?.sampling
        ?: return true
    val staged = stagedSamplingMode()
    return staged != committed.mode ||
        (staged != DistillSampling.MODE_MANUAL && (
            pendingSamplingCountInput.toIntOrNull()?.takeIf { it > 0 } != committed.count ||
                pendingSamplingLengthInput.toIntOrNull()?.takeIf { it > 0 } != committed.length
            ))
}

/** True while the sampling panel shows a range that has not been confirmed, so a start would send another one. */
internal fun BookSourceController.hasUnconfirmedSampling(activeMaterials: List<DistillMaterial>): Boolean =
    pendingSamplingOpen && activeMaterials.isNotEmpty() && stagedSamplingDiffers(activeMaterials)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DistillReadingScopeSection(
    activeMaterials: List<DistillMaterial>,
    controller: BookSourceController,
    onOpenSamplingSheet: (DistillSamplingSheetTab) -> Unit,
    onOpenAiSelection: () -> Unit,
    onOpenBookForManualPick: (materialId: String) -> Unit,
    modifier: Modifier = Modifier,
    hasActiveAiSelection: Boolean = false,
) {
    if (activeMaterials.isEmpty()) return
    val context = LocalContext.current

    val isSampling = isTaskSamplingActive(activeMaterials)
    val primarySampling = remember(activeMaterials) {
        activeMaterials.firstOrNull { it.sampling.mode != DistillSampling.MODE_FULL }?.sampling
            ?: activeMaterials.first().sampling
    }
    val committedMode = if (isSampling) primarySampling.mode else DistillSampling.MODE_FULL
    val unsampledFullMaterials = remember(activeMaterials, isSampling) {
        if (isSampling) activeMaterials.filter { it.sampling.mode == DistillSampling.MODE_FULL }
        else emptyList()
    }

    // Sync staged inputs when committed sampling changes externally and editor is not actively staging new params.
    LaunchedEffect(primarySampling.mode, primarySampling.count, primarySampling.length, isSampling) {
        if (isSampling && !controller.pendingSamplingOpen) {
            controller.pendingSamplingMode = primarySampling.mode
            controller.pendingSamplingCountInput = primarySampling.count.coerceAtLeast(1).toString()
            controller.pendingSamplingLengthInput = primarySampling.length.coerceAtLeast(1).toString()
        }
    }

    var pickBookCandidates by remember { mutableStateOf<List<DistillMaterial>?>(null) }

    val totalAllowedChars = remember(activeMaterials, controller.selectionRevisionToken) {
        activeMaterials.sumOf { mat ->
            allowedRangesForMaterial(mat, controller.selectedSetFor(mat)).sumOf { it.length }
        }
    }
    val effectiveByMaterial = remember(activeMaterials, isSampling, controller.selectionRevisionToken) {
        activeMaterials.associate { mat ->
            mat.id to effectiveRangesForMaterial(
                mat,
                controller.selectedSetFor(mat),
                taskSamplingActive = isSampling,
            )
        }
    }
    val totalSampleSegments = remember(effectiveByMaterial) {
        effectiveByMaterial.values.sumOf { it.size }
    }
    val totalSampleChars = remember(effectiveByMaterial) {
        effectiveByMaterial.values.sumOf { list -> list.sumOf { it.length } }
    }
    val totalExcludedCount = remember(activeMaterials) {
        activeMaterials.sumOf { it.excluded.size }
    }
    val anyNeedsCheck = remember(activeMaterials) {
        activeMaterials.any { hasRangeNeedingReview(it) }
    }
    val busy = controller.busyMaterialId != null

    val showSamplingPanel = isSampling || controller.pendingSamplingOpen
    val activeSegmentIndex = when {
        showSamplingPanel -> 1
        hasActiveAiSelection && !controller.fullScopeChosen -> 2
        else -> 0
    }
    val stagedMode = controller.stagedSamplingMode()

    Column(
        modifier = modifier.fillMaxWidth().testTag("distill_reading_scope_section"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.distill_mat_read_how_much_label),
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 14.5.sp,
                lineHeight = 19.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )

        DistillFlatSegmentedBar(
            labels = listOf(
                stringResource(R.string.distill_mat_scope_full),
                stringResource(R.string.distill_mat_scope_sampling_short),
                stringResource(R.string.distill_mat_scope_ai_short),
            ),
            selectedIndex = activeSegmentIndex,
            enabled = !busy,
            itemTestTags = listOf(
                "distill_reading_scope_full",
                "distill_reading_scope_sampling",
                "distill_sample_mode_ai",
            ),
            onSelect = { idx ->
                if (busy) return@DistillFlatSegmentedBar
                when (idx) {
                    0 -> {
                        controller.fullScopeChosen = true
                        controller.pendingSamplingOpen = false
                        if (isSampling) {
                            controller.setReadingScopeFull()
                        }
                    }
                    1 -> {
                        if (!isSampling && !controller.pendingSamplingOpen) {
                            controller.pendingSamplingMode = DistillSampling.MODE_UNIFORM
                            controller.pendingSamplingCountInput = primarySampling.count.coerceAtLeast(1).toString()
                            controller.pendingSamplingLengthInput = primarySampling.length.coerceAtLeast(1).toString()
                        }
                        controller.pendingSamplingOpen = true
                    }
                    2 -> {
                        controller.fullScopeChosen = false
                        controller.pendingSamplingOpen = false
                        onOpenAiSelection()
                    }
                }
            },
            modifier = Modifier.testTag("distill_reading_scope_row"),
        )

        Text(
            text = stringResource(
                when (activeSegmentIndex) {
                    1 -> R.string.distill_mat_scope_sampling_desc
                    2 -> R.string.distill_mat_scope_ai_desc
                    else -> R.string.distill_mat_scope_full_desc
                },
            ),
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!showSamplingPanel) {
            if (totalExcludedCount > 0) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_mat_sample_excluded_chip, totalExcludedCount),
                        selected = false,
                        onClick = { onOpenSamplingSheet(DistillSamplingSheetTab.EXCLUDED) },
                        modifier = Modifier.testTag("distill_excluded_manage_chip"),
                    )
                }
            }
            if (anyNeedsCheck) {
                RangeNeedsCheckBanner(onClick = { onOpenSamplingSheet(DistillSamplingSheetTab.EXCLUDED) })
            }
        } else {
            val isStagedUnapplied = controller.stagedSamplingDiffers(activeMaterials)

            // Sampling mode chips: Uniform / Random / Manual (staged; never mutates before confirm)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CliChoiceChip(
                    label = stringResource(R.string.distill_mat_sample_uniform),
                    selected = stagedMode == DistillSampling.MODE_UNIFORM,
                    enabled = !busy,
                    onClick = {
                        controller.pendingSamplingMode = DistillSampling.MODE_UNIFORM
                        controller.pendingSamplingOpen = true
                    },
                    modifier = Modifier.testTag("distill_sample_mode_uniform"),
                )
                CliChoiceChip(
                    label = stringResource(R.string.distill_mat_sample_random),
                    selected = stagedMode == DistillSampling.MODE_RANDOM,
                    enabled = !busy,
                    onClick = {
                        controller.pendingSamplingMode = DistillSampling.MODE_RANDOM
                        controller.pendingSamplingOpen = true
                    },
                    modifier = Modifier.testTag("distill_sample_mode_random"),
                )
                CliChoiceChip(
                    label = stringResource(R.string.distill_mat_sample_manual),
                    selected = stagedMode == DistillSampling.MODE_MANUAL,
                    enabled = !busy,
                    onClick = {
                        controller.pendingSamplingMode = DistillSampling.MODE_MANUAL
                        controller.pendingSamplingOpen = true
                    },
                    modifier = Modifier.testTag("distill_sample_mode_manual"),
                )
            }

            if (stagedMode == DistillSampling.MODE_UNIFORM || stagedMode == DistillSampling.MODE_RANDOM) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = controller.pendingSamplingCountInput,
                        onValueChange = { raw ->
                            controller.pendingSamplingCountInput = raw.filter { it.isDigit() }.take(4)
                            controller.pendingSamplingOpen = true
                        },
                        label = { Text(stringResource(R.string.distill_mat_sample_count_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f).testTag("distill_sample_count_input"),
                    )
                    OutlinedTextField(
                        value = controller.pendingSamplingLengthInput,
                        onValueChange = { raw ->
                            controller.pendingSamplingLengthInput = raw.filter { it.isDigit() }.take(6)
                            controller.pendingSamplingOpen = true
                        },
                        label = { Text(stringResource(R.string.distill_mat_sample_length_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f).testTag("distill_sample_length_input"),
                    )
                }
            }

            if (isStagedUnapplied) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(
                        onClick = {
                            if (stagedMode == DistillSampling.MODE_MANUAL) {
                                controller.switchSamplingToManual()
                            } else {
                                val c = controller.pendingSamplingCountInput.toIntOrNull()?.coerceAtLeast(1)
                                    ?: DEFAULT_SAMPLING_COUNT
                                val l = controller.pendingSamplingLengthInput.toIntOrNull()?.coerceAtLeast(1)
                                    ?: DEFAULT_SAMPLING_LENGTH
                                controller.pendingSamplingCountInput = c.toString()
                                controller.pendingSamplingLengthInput = l.toString()
                                controller.applyAutoSampling(
                                    mode = stagedMode,
                                    count = c,
                                    length = l,
                                    forceNewSeed = stagedMode == DistillSampling.MODE_RANDOM &&
                                        (committedMode != DistillSampling.MODE_RANDOM ||
                                            primarySampling.seed !in 1L..Int.MAX_VALUE.toLong()),
                                )
                            }
                            controller.pendingSamplingOpen = false
                        },
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        modifier = Modifier.testTag("distill_sample_confirm_button"),
                    ) {
                        Text(
                            text = stringResource(
                                if (stagedMode == DistillSampling.MODE_MANUAL) R.string.distill_mat_sample_confirm_manual
                                else R.string.distill_mat_sample_confirm,
                            ),
                        )
                    }
                    TextButton(
                        onClick = {
                            controller.pendingSamplingOpen = false
                            if (isSampling) {
                                controller.pendingSamplingMode = primarySampling.mode
                                controller.pendingSamplingCountInput = primarySampling.count.coerceAtLeast(1).toString()
                                controller.pendingSamplingLengthInput = primarySampling.length.coerceAtLeast(1).toString()
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.testTag("distill_sample_cancel_button"),
                    ) {
                        Text(stringResource(R.string.distill_mat_sample_cancel))
                    }
                }
            }

            if (isSampling) {
                if (anyNeedsCheck) {
                    RangeNeedsCheckBanner(onClick = { onOpenSamplingSheet(DistillSamplingSheetTab.SAMPLES) })
                }

                if (unsampledFullMaterials.isNotEmpty()) {
                    UnsampledBooksBanner(
                        unsampledMaterials = unsampledFullMaterials,
                        busy = busy,
                        onAddFromText = {
                            if (unsampledFullMaterials.size == 1) {
                                onOpenBookForManualPick(unsampledFullMaterials.first().id)
                            } else {
                                pickBookCandidates = unsampledFullMaterials
                            }
                        },
                        onResample = {
                            val c = controller.pendingSamplingCountInput.toIntOrNull()?.coerceAtLeast(1)
                                ?: DEFAULT_SAMPLING_COUNT
                            val l = controller.pendingSamplingLengthInput.toIntOrNull()?.coerceAtLeast(1)
                                ?: DEFAULT_SAMPLING_LENGTH
                            val targetMode = if (committedMode == DistillSampling.MODE_RANDOM) {
                                DistillSampling.MODE_RANDOM
                            } else {
                                DistillSampling.MODE_UNIFORM
                            }
                            controller.applyAutoSampling(
                                mode = targetMode,
                                count = c,
                                length = l,
                                forceNewSeed = targetMode == DistillSampling.MODE_RANDOM,
                            )
                        },
                        onSwitchToFull = {
                            controller.pendingSamplingOpen = false
                            controller.setReadingScopeFull()
                        },
                    )
                }

                if (totalSampleSegments == 0) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth().testTag("distill_sample_empty_warning"),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Alert02,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = stringResource(R.string.distill_mat_sample_empty_warning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                } else {
                    Text(
                        text = stringResource(
                            R.string.distill_mat_sample_stats,
                            totalSampleSegments,
                            formatBookChars(context, totalSampleChars),
                            formatSamplePercentage(totalSampleChars, totalAllowedChars),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("distill_sample_stats_line"),
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = { onOpenSamplingSheet(DistillSamplingSheetTab.SAMPLES) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_sample_preview_button"),
                    ) {
                        Icon(HugeIcons.Eye, null, modifier = Modifier.size(15.dp))
                        Text(
                            text = stringResource(R.string.distill_mat_sample_preview_btn, totalSampleSegments),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }

                    if (!isStagedUnapplied &&
                        (committedMode == DistillSampling.MODE_RANDOM || committedMode == DistillSampling.MODE_UNIFORM)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val c = controller.pendingSamplingCountInput.toIntOrNull()?.coerceAtLeast(1)
                                    ?: DEFAULT_SAMPLING_COUNT
                                val l = controller.pendingSamplingLengthInput.toIntOrNull()?.coerceAtLeast(1)
                                    ?: DEFAULT_SAMPLING_LENGTH
                                controller.applyAutoSampling(
                                    mode = committedMode,
                                    count = c,
                                    length = l,
                                    forceNewSeed = committedMode == DistillSampling.MODE_RANDOM,
                                )
                            },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_sample_resample_button"),
                        ) {
                            Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(R.string.distill_mat_sample_resample),
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            if (activeMaterials.size == 1) {
                                onOpenBookForManualPick(activeMaterials.first().id)
                            } else {
                                pickBookCandidates = activeMaterials
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_sample_pick_from_text"),
                    ) {
                        Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(15.dp))
                        Text(
                            text = stringResource(R.string.distill_mat_sample_pick_from_text),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }

                    if (totalExcludedCount > 0) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_mat_sample_excluded_chip, totalExcludedCount),
                            selected = false,
                            onClick = { onOpenSamplingSheet(DistillSamplingSheetTab.EXCLUDED) },
                            modifier = Modifier.testTag("distill_excluded_manage_chip"),
                        )
                    }
                }
            }
        }
    }

    pickBookCandidates?.let { candidates ->
        PickBookForManualSampleSheet(
            materials = candidates,
            onPick = { matId ->
                pickBookCandidates = null
                onOpenBookForManualPick(matId)
            },
            onDismiss = { pickBookCandidates = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UnsampledBooksBanner(
    unsampledMaterials: List<DistillMaterial>,
    busy: Boolean,
    onAddFromText: () -> Unit,
    onResample: () -> Unit,
    onSwitchToFull: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val names = remember(unsampledMaterials) {
        unsampledMaterials.joinToString("、") { it.title.ifBlank { it.fileName } }
    }
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
        modifier = modifier.fillMaxWidth().testTag("distill_sample_unsampled_books_banner"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Alert02,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = stringResource(R.string.distill_mat_sample_unsampled_banner, names),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.weight(1f),
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CliChoiceChip(
                    label = stringResource(R.string.distill_mat_sample_join_unsampled),
                    selected = false,
                    enabled = !busy,
                    onClick = onAddFromText,
                    modifier = Modifier.testTag("distill_unsampled_join_btn"),
                )
                CliChoiceChip(
                    label = stringResource(R.string.distill_mat_sample_resample),
                    selected = false,
                    enabled = !busy,
                    onClick = onResample,
                    modifier = Modifier.testTag("distill_unsampled_resample_btn"),
                )
                CliChoiceChip(
                    label = stringResource(R.string.distill_mat_sample_switch_to_full),
                    selected = false,
                    enabled = !busy,
                    onClick = onSwitchToFull,
                    modifier = Modifier.testTag("distill_unsampled_full_btn"),
                )
            }
        }
    }
}

@Composable
private fun PickBookForManualSampleSheet(
    materials: List<DistillMaterial>,
    onPick: (materialId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = AppSpacing.md)
                .padding(bottom = AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_mat_sample_pick_book_title),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.distill_close),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            PickBookForManualSampleContent(
                materials = materials,
                onPick = onPick,
            )
        }
    }
}

@Composable
private fun PickBookForManualSampleContent(
    materials: List<DistillMaterial>,
    onPick: (materialId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        materials.forEach { mat ->
            Surface(
                onClick = { onPick(mat.id) },
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth().testTag("distill_pick_book_${mat.id}"),
            ) {
                Text(
                    text = mat.title.ifBlank { mat.fileName },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun RangeNeedsCheckBanner(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth().testTag("distill_sample_needs_check_banner"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Alert02,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = stringResource(R.string.distill_mat_sample_range_needs_check),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
internal fun DistillSamplingSheet(
    activeMaterials: List<DistillMaterial>,
    controller: BookSourceController,
    initialTab: DistillSamplingSheetTab,
    onOpenBookForManualPick: (materialId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var activeTab by remember(initialTab) { mutableStateOf(initialTab) }
    var pickBookCandidates by remember { mutableStateOf<List<DistillMaterial>?>(null) }

    val isSampling = isTaskSamplingActive(activeMaterials)
    val unsampledFullMaterials = remember(activeMaterials, isSampling) {
        if (isSampling) activeMaterials.filter { it.sampling.mode == DistillSampling.MODE_FULL }
        else emptyList()
    }

    val sampleEntries = remember(activeMaterials, isSampling, controller.selectionRevisionToken) {
        buildList {
            for (mat in activeMaterials) {
                val ranges = effectiveRangesForMaterial(
                    mat,
                    controller.selectedSetFor(mat),
                    taskSamplingActive = isSampling,
                )
                for (r in ranges) {
                    val secIdx = findSectionIndexForOffset(mat.sections, r.start)
                    add(
                        SampleRangeEntry(
                            material = mat,
                            range = r,
                            chapterTitle = sectionDisplayName(context, mat.sections, secIdx),
                        ),
                    )
                }
            }
        }
    }
    val excludedEntries = remember(activeMaterials) {
        buildList {
            for (mat in activeMaterials) {
                for (r in mat.excluded) {
                    val clamped = DistillTextRange(
                        r.start.coerceIn(0, mat.charLength),
                        r.end.coerceIn(0, mat.charLength),
                    ).normalized()
                    val secIdx = findSectionIndexForOffset(mat.sections, clamped.start)
                    add(
                        SampleRangeEntry(
                            material = mat,
                            range = r,
                            chapterTitle = sectionDisplayName(context, mat.sections, secIdx),
                        ),
                    )
                }
            }
        }
    }

    val totalAllowedChars = remember(activeMaterials, controller.selectionRevisionToken) {
        activeMaterials.sumOf { mat ->
            allowedRangesForMaterial(mat, controller.selectedSetFor(mat)).sumOf { it.length }
        }
    }
    val totalSampleChars = remember(sampleEntries) { sampleEntries.sumOf { it.range.length } }
    val primarySampling = activeMaterials.firstOrNull { it.sampling.mode != "full" }?.sampling
        ?: activeMaterials.firstOrNull()?.sampling
        ?: DistillSampling()
    val showBookTitle = activeMaterials.size > 1

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        val activePickCandidates = pickBookCandidates
        BackHandler(enabled = activePickCandidates != null) {
            pickBookCandidates = null
        }

        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            if (activePickCandidates != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = AppSpacing.md)
                        .padding(bottom = AppSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        IconButton(
                            onClick = { pickBookCandidates = null },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.ArrowLeft01,
                                contentDescription = stringResource(R.string.back),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Text(
                            text = stringResource(R.string.distill_mat_sample_pick_book_title),
                            style = MaterialTheme.typography.compactSheetTitle,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    PickBookForManualSampleContent(
                        materials = activePickCandidates,
                        onPick = { matId ->
                            pickBookCandidates = null
                            onDismiss()
                            onOpenBookForManualPick(matId)
                        },
                    )
                }
            } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.88f)
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("distill_sampling_sheet"),
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.md, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.distill_mat_sample_sheet_title),
                            style = MaterialTheme.typography.compactSheetTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(
                                R.string.distill_mat_sample_stats,
                                sampleEntries.size,
                                formatBookChars(context, totalSampleChars),
                                formatSamplePercentage(totalSampleChars, totalAllowedChars),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.distill_close),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                DistillFlatSegmentedBar(
                    labels = listOf(
                        stringResource(R.string.distill_mat_sample_tab_samples, sampleEntries.size),
                        stringResource(R.string.distill_mat_sample_tab_excluded, excludedEntries.size),
                    ),
                    selectedIndex = if (activeTab == DistillSamplingSheetTab.SAMPLES) 0 else 1,
                    itemTestTags = listOf("distill_sampling_tab_samples", "distill_sampling_tab_excluded"),
                    onSelect = { idx ->
                        activeTab = if (idx == 0) DistillSamplingSheetTab.SAMPLES else DistillSamplingSheetTab.EXCLUDED
                    },
                    modifier = Modifier.padding(horizontal = AppSpacing.md, vertical = 6.dp),
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                if (activeMaterials.any { it.rangesNeedReview }) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AppSpacing.md, vertical = 6.dp)
                            .testTag("distill_sampling_sheet_review_banner"),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.distill_mat_sample_range_needs_check),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { controller.confirmReviewedRanges() },
                                enabled = controller.busyMaterialId == null,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.testTag("distill_sampling_confirm_reviewed"),
                            ) {
                                Text(stringResource(R.string.distill_mat_sample_confirm_reviewed))
                            }
                        }
                    }
                }

                when (activeTab) {
                    DistillSamplingSheetTab.SAMPLES -> {
                        if (unsampledFullMaterials.isNotEmpty()) {
                            UnsampledBooksBanner(
                                unsampledMaterials = unsampledFullMaterials,
                                busy = controller.busyMaterialId != null,
                                onAddFromText = {
                                    if (unsampledFullMaterials.size == 1) {
                                        onDismiss()
                                        onOpenBookForManualPick(unsampledFullMaterials.first().id)
                                    } else {
                                        pickBookCandidates = unsampledFullMaterials
                                    }
                                },
                                onResample = {
                                    val targetMode = if (primarySampling.mode == DistillSampling.MODE_RANDOM) {
                                        DistillSampling.MODE_RANDOM
                                    } else {
                                        DistillSampling.MODE_UNIFORM
                                    }
                                    controller.applyAutoSampling(
                                        mode = targetMode,
                                        count = primarySampling.count.coerceAtLeast(1),
                                        length = primarySampling.length.coerceAtLeast(1),
                                        forceNewSeed = targetMode == DistillSampling.MODE_RANDOM,
                                    )
                                },
                                onSwitchToFull = { controller.setReadingScopeFull() },
                                modifier = Modifier.padding(horizontal = AppSpacing.md, vertical = 6.dp),
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AppSpacing.md, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (primarySampling.mode == DistillSampling.MODE_RANDOM ||
                                primarySampling.mode == DistillSampling.MODE_UNIFORM
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        controller.applyAutoSampling(
                                            mode = primarySampling.mode,
                                            count = primarySampling.count.coerceAtLeast(1),
                                            length = primarySampling.length.coerceAtLeast(1),
                                            forceNewSeed = primarySampling.mode == DistillSampling.MODE_RANDOM,
                                        )
                                    },
                                    enabled = controller.busyMaterialId == null,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(15.dp))
                                    Text(
                                        text = stringResource(R.string.distill_mat_sample_resample),
                                        modifier = Modifier.padding(start = 4.dp),
                                    )
                                }
                            }
                            if (activeMaterials.isNotEmpty()) {
                                OutlinedButton(
                                    onClick = {
                                        if (activeMaterials.size == 1) {
                                            onDismiss()
                                            onOpenBookForManualPick(activeMaterials.first().id)
                                        } else {
                                            pickBookCandidates = activeMaterials
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                    modifier = Modifier.testTag("distill_sampling_sheet_pick_from_text"),
                                ) {
                                    Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(15.dp))
                                    Text(
                                        text = stringResource(R.string.distill_mat_sample_pick_from_text),
                                        modifier = Modifier.padding(start = 4.dp),
                                    )
                                }
                            }
                        }

                        if (sampleEntries.isEmpty()) {
                            Box(
                                modifier = Modifier.weight(1f).fillMaxWidth().padding(AppSpacing.md),
                                contentAlignment = Alignment.TopStart,
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_mat_sample_empty_warning),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        } else {
                            LazyColumn(
                                contentPadding = PaddingValues(horizontal = AppSpacing.md, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f).fillMaxWidth().testTag("distill_sampling_entries_list"),
                            ) {
                                itemsIndexed(
                                    items = sampleEntries,
                                    key = { idx, item -> "s_${item.material.id}_${item.range.start}_${item.range.end}_$idx" },
                                ) { index, entry ->
                                    SampleOrExcludedCard(
                                        index = index,
                                        entry = entry,
                                        showBookTitle = showBookTitle,
                                        isExcluded = false,
                                        materialService = controller.materialService,
                                        actionEnabled = controller.busyMaterialId == null,
                                        onRemove = {
                                            controller.removeSampleRange(entry.material.id, entry.range)
                                        },
                                    )
                                }
                            }
                        }
                    }

                    DistillSamplingSheetTab.EXCLUDED -> {
                        if (excludedEntries.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = AppSpacing.md, vertical = 6.dp),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                TextButton(
                                    onClick = { controller.clearAllExclusions() },
                                    enabled = controller.busyMaterialId == null,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                ) {
                                    Text(stringResource(R.string.distill_mat_sample_clear_excluded))
                                }
                            }
                        }

                        if (excludedEntries.isEmpty()) {
                            Box(
                                modifier = Modifier.weight(1f).fillMaxWidth().padding(AppSpacing.md),
                                contentAlignment = Alignment.TopStart,
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_mat_sample_excluded_empty),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else {
                            LazyColumn(
                                contentPadding = PaddingValues(horizontal = AppSpacing.md, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f).fillMaxWidth().testTag("distill_excluded_entries_list"),
                            ) {
                                itemsIndexed(
                                    items = excludedEntries,
                                    key = { idx, item -> "e_${item.material.id}_${item.range.start}_${item.range.end}_$idx" },
                                ) { index, entry ->
                                    SampleOrExcludedCard(
                                        index = index,
                                        entry = entry,
                                        showBookTitle = showBookTitle,
                                        isExcluded = true,
                                        materialService = controller.materialService,
                                        actionEnabled = controller.busyMaterialId == null,
                                        onRemove = {
                                            controller.removeExcludedRange(entry.material.id, entry.range)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun SampleOrExcludedCard(
    index: Int,
    entry: SampleRangeEntry,
    showBookTitle: Boolean,
    isExcluded: Boolean,
    materialService: DistillMaterialService,
    actionEnabled: Boolean,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    var expanded by remember(entry.material.id, entry.range.start, entry.range.end) { mutableStateOf(false) }
    var text by remember(entry.material.id, entry.range.start, entry.range.end, entry.material.revision) {
        mutableStateOf<String?>(null)
    }
    var loading by remember(entry.material.id, entry.range.start, entry.range.end) { mutableStateOf(false) }

    LaunchedEffect(expanded, entry.material.id, entry.material.revision, entry.range) {
        if (!expanded || text != null || !entry.material.textAvailable) return@LaunchedEffect
        val max = entry.material.charLength
        val s = entry.range.start.coerceIn(0, max)
        val e = minOf(entry.range.end.coerceIn(s, max), s + SAMPLE_SEGMENT_PREVIEW_MAX_CHARS)
        if (e <= s) {
            text = ""
            return@LaunchedEffect
        }
        loading = true
        text = runCatching { materialService.readText(entry.material.id, s, e) }.getOrNull().orEmpty()
        loading = false
    }

    val headerTitle = buildString {
        append("${index + 1}. ")
        if (showBookTitle) {
            append(entry.material.title.ifBlank { entry.material.fileName })
            append(" · ")
        }
        append(entry.chapterTitle)
    }
    val subLine = "${formatBookChars(context, entry.range.length)} · #${entry.range.start + 1}–${entry.range.end}"

    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (isExcluded) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.28f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(MaterialTheme.shapes.extraSmall)
                        .clickable { expanded = !expanded }
                        .padding(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = headerTitle,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                IconButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = stringResource(
                            if (expanded) R.string.distill_collapse_card else R.string.distill_expand_card,
                        ),
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (isExcluded) {
                    TextButton(
                        onClick = onRemove,
                        enabled = actionEnabled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_mat_sample_restore_excluded),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                } else {
                    IconButton(
                        onClick = onRemove,
                        enabled = actionEnabled,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Delete02,
                            contentDescription = stringResource(R.string.distill_mat_sample_remove_cd),
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            if (expanded) {
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                    modifier = Modifier.padding(vertical = 6.dp),
                )
                when {
                    !entry.material.textAvailable -> {
                        Text(
                            text = stringResource(R.string.distill_book_text_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    loading -> {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                    }
                    else -> {
                        SelectionContainer {
                            Text(
                                text = text.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}
