package me.rerere.rikkihub.ui.pages.chat.board

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Share01
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.BoardApplyTarget
import me.rerere.rikkihub.data.board.BoardAssetOrigin
import me.rerere.rikkihub.data.board.BoardBlueprintSpec
import me.rerere.rikkihub.data.board.BoardIconPackSpec
import me.rerere.rikkihub.data.board.BoardIconSpec
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPresetCatalog
import me.rerere.rikkihub.data.board.BoardPresetSpec
import me.rerere.rikkihub.data.board.BoardPreviewSample
import me.rerere.rikkihub.data.board.BoardPreviewSamples
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.board.BoardSkinResolver
import me.rerere.rikkihub.data.board.BoardSkinSpec
import me.rerere.rikkihub.data.board.BoardSnapshotRenderer
import me.rerere.rikkihub.data.board.BoardThemeMode
import me.rerere.rikkihub.data.board.RegisteredBlueprint
import me.rerere.rikkihub.data.board.RegisteredIconPack
import me.rerere.rikkihub.data.board.RegisteredPreset
import me.rerere.rikkihub.data.board.RegisteredSkin
import me.rerere.rikkihub.data.board.SafeApplyPlan
import me.rerere.rikkihub.data.board.buildPersistentBoardPreviewRequest
import me.rerere.rikkihub.data.board.persistentBoardPreviewCacheKey
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.CommitOnHeadResult
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.hooks.rememberAmoledDarkMode
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import org.koin.compose.koinInject

sealed interface PreviewLabSubject {
    val kind: String
    val id: String
    val name: String
    val description: String
    val origin: BoardAssetOrigin
    val tags: List<String>

    data class Preset(
        val registered: RegisteredPreset,
        override val name: String,
        override val description: String,
        override val tags: List<String>,
    ) : PreviewLabSubject {
        override val kind: String = "preset"
        override val id: String = registered.spec.id
        override val origin: BoardAssetOrigin = registered.origin
    }

    data class Skin(
        val registered: RegisteredSkin,
        override val name: String,
        override val description: String,
        override val tags: List<String>,
    ) : PreviewLabSubject {
        override val kind: String = "skin"
        override val id: String = registered.spec.id
        override val origin: BoardAssetOrigin = registered.origin
    }

    data class Blueprint(
        val registered: RegisteredBlueprint,
        override val name: String,
        override val description: String,
        override val tags: List<String>,
    ) : PreviewLabSubject {
        override val kind: String = "blueprint"
        override val id: String = registered.spec.id
        override val origin: BoardAssetOrigin = registered.origin
    }

    data class IconPack(
        val registered: RegisteredIconPack,
        override val name: String,
        override val description: String,
        override val tags: List<String> = emptyList(),
    ) : PreviewLabSubject {
        override val kind: String = "icon-pack"
        override val id: String = registered.spec.id
        override val origin: BoardAssetOrigin = registered.origin
    }
}

/**
 * Interactive Preset Preview & Skin Lab bottom sheet (E2).
 * Renders offline samples inside an isolated preview [BoardWebView] (`previewMode = true`,
 * zero host JS bridge, memory-only sample assets), gates custom scripts behind Q10 full-source
 * review before mounting WebView, and commits non-destructively via [BoardRepository.commitOnHead].
 */
@Composable
fun BoardPreviewLabSheet(
    subject: PreviewLabSubject,
    catalog: BoardPresetCatalog,
    boards: List<BoardEntity>,
    repository: BoardRepository,
    registeredModuleIds: Set<String>,
    onDismiss: () -> Unit,
    onExport: () -> Unit,
    onDelete: (() -> Unit)? = null,
    onNotify: (String, ToastType) -> Unit,
) {
    val appScope: AppScope = koinInject()
    val uiScope = rememberCoroutineScope()
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val hostColorScheme = MaterialTheme.colorScheme
    val hostIsDark = hostColorScheme.background.luminance() < 0.5f
    val hostAmoled by rememberAmoledDarkMode()
    val hostAmoledStrong = LocalAmoledStrong.current
    val initialThemeMode = remember(hostIsDark, hostAmoled, hostAmoledStrong) {
        when {
            !hostIsDark -> BoardThemeMode.LIGHT
            hostAmoledStrong -> BoardThemeMode.AMOLED_STRONG
            hostAmoled -> BoardThemeMode.AMOLED
            else -> BoardThemeMode.DARK
        }
    }

    val sample: BoardPreviewSample = remember(subject, registeredModuleIds, locale) {
        when (subject) {
            is PreviewLabSubject.Preset -> BoardPreviewSamples.forPreset(subject.registered.spec, registeredModuleIds, locale)
            is PreviewLabSubject.Skin -> BoardPreviewSamples.forSkin(subject.registered.spec, locale)
            is PreviewLabSubject.Blueprint -> BoardPreviewSamples.forBlueprint(subject.registered.spec, locale)
            is PreviewLabSubject.IconPack -> BoardPreviewSamples.forIconPack(subject.registered.spec, locale)
        }
    }

    var previewThemeMode by remember(subject.kind, subject.id) { mutableStateOf(initialThemeMode) }
    var selectedSkinId by remember(subject.kind, subject.id) {
        mutableStateOf(if (subject is PreviewLabSubject.Skin) subject.registered.spec.id else null)
    }
    var activeMode by remember(subject.kind, subject.id, sample.defaultMode) { mutableStateOf(sample.defaultMode) }
    var scriptConfirmed by remember(subject.kind, subject.id) { mutableStateOf(false) }
    var showQ10Sources by remember(subject.kind, subject.id) { mutableStateOf(false) }
    var showDetails by remember(subject.kind, subject.id) { mutableStateOf(false) }
    var showBoardPicker by remember { mutableStateOf(false) }
    var showNewBoardDialog by remember { mutableStateOf(false) }
    var pendingConflictReasons by remember { mutableStateOf<List<String>?>(null) }
    var pendingScriptApplyAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var busy by remember { mutableStateOf(false) }

    val applyTarget: BoardApplyTarget? = remember(subject) {
        when (subject) {
            is PreviewLabSubject.Skin -> BoardApplyTarget.Skin(subject.registered.spec)
            is PreviewLabSubject.Preset -> BoardApplyTarget.Preset(subject.registered.spec)
            is PreviewLabSubject.Blueprint -> BoardApplyTarget.Blueprint(subject.registered.spec)
            is PreviewLabSubject.IconPack -> null
        }
    }

    val effectiveSkin: BoardSkinSpec? = remember(selectedSkinId, subject, catalog) {
        val id = selectedSkinId ?: when (subject) {
            is PreviewLabSubject.Skin -> subject.registered.spec.id
            else -> BoardSkinResolver.skinIdOf(sample.snapshot.theme)
        }
        catalog.resolveSkin(id)?.spec ?: (subject as? PreviewLabSubject.Skin)?.registered?.spec
    }

    val previewScheme = remember(hostColorScheme, previewThemeMode) {
        previewColorSchemeFor(hostColorScheme, previewThemeMode)
    }

    val previewVars = remember(previewScheme, previewThemeMode, effectiveSkin, sample.snapshot.theme, selectedSkinId) {
        val baseVars = previewScheme.boardVars()
        val themeObj = if (selectedSkinId != null) {
            JsonObject(sample.snapshot.theme + ("skinId" to JsonPrimitive(selectedSkinId!!)))
        } else {
            sample.snapshot.theme
        }
        BoardSkinResolver.resolve(baseVars, effectiveSkin, previewThemeMode, themeObj)
    }

    val previewLabels = previewBoardLabels()
    val previewPayload = remember(sample, activeMode, previewVars, previewLabels, selectedSkinId) {
        BoardPreviewSamples.buildPreviewPayload(
            sample = sample,
            mode = activeMode,
            vars = previewVars.vars,
            labels = previewLabels,
            overrideSkinId = selectedSkinId,
        )
    }

    val fullSourceJson = remember(subject) {
        when (subject) {
            is PreviewLabSubject.Preset -> BoardPackCodec.EXPORT_JSON.encodeToString(BoardPresetSpec.serializer(), subject.registered.spec)
            is PreviewLabSubject.Skin -> BoardPackCodec.EXPORT_JSON.encodeToString(BoardSkinSpec.serializer(), subject.registered.spec)
            is PreviewLabSubject.Blueprint -> BoardPackCodec.EXPORT_JSON.encodeToString(BoardBlueprintSpec.serializer(), subject.registered.spec)
            is PreviewLabSubject.IconPack -> BoardPackCodec.EXPORT_JSON.encodeToString(BoardIconPackSpec.serializer(), subject.registered.spec)
        }
    }

    fun guardScriptBeforeWrite(action: () -> Unit) {
        if (sample.containsCustomScript && !scriptConfirmed) {
            pendingScriptApplyAction = action
        } else {
            action()
        }
    }

    fun applyToExistingBoard(board: BoardEntity) {
        val target = applyTarget ?: return
        busy = true
        appScope.launch {
            val outcome = runCatching {
                // Dry-run against current head to check conflicts and stage blueprint assets safely.
                val liveBoard = repository.getBoard(board.id) ?: return@runCatching ApplyExecutionResult.NotFound
                val headRev = liveBoard.headRevisionId?.let { repository.getRevision(it) }
                val headSnap = headRev?.toSnapshot() ?: me.rerere.rikkihub.data.board.BoardSnapshot()
                val headBlobs = repository.loadBlobs(board.id, headSnap.panels)
                val dryPlan = BoardPreviewSamples.buildSafeApplyPlan(
                    targetSnapshot = headSnap,
                    targetBlobs = headBlobs,
                    target = target,
                    registeredModuleIds = registeredModuleIds,
                    locale = locale,
                )
                if (dryPlan.requiresNewBoard) {
                    return@runCatching ApplyExecutionResult.Conflict(dryPlan.conflictReasons)
                }
                if (dryPlan.assets.isNotEmpty()) {
                    for ((assetName, bytes) in dryPlan.assets) {
                        repository.putAsset(board.id, assetName, bytes)
                    }
                }
                var lockedPlan: SafeApplyPlan? = null
                val commitRes = repository.commitOnHead(
                    boardId = board.id,
                    source = BoardRevisionSource.USER,
                    expectedHeadRevisionId = liveBoard.headRevisionId,
                ) { _, liveSnapshot, liveBlobs ->
                    val plan = BoardPreviewSamples.buildSafeApplyPlan(
                        targetSnapshot = liveSnapshot,
                        targetBlobs = liveBlobs,
                        target = target,
                        registeredModuleIds = registeredModuleIds,
                        locale = locale,
                    )
                    lockedPlan = plan
                    if (plan.requiresNewBoard) null else plan.ops
                }
                when (commitRes) {
                    is CommitOnHeadResult.Committed -> ApplyExecutionResult.Success(board.name)
                    is CommitOnHeadResult.HeadChanged -> ApplyExecutionResult.HeadChanged
                    CommitOnHeadResult.BoardNotFound -> ApplyExecutionResult.NotFound
                    CommitOnHeadResult.NoOp -> {
                        val conflicts = lockedPlan?.conflictReasons.orEmpty()
                        if (conflicts.isNotEmpty()) ApplyExecutionResult.Conflict(conflicts) else ApplyExecutionResult.NoOp
                    }
                }
            }
            withContext(Dispatchers.Main) {
                busy = false
                outcome.onSuccess { res ->
                    when (res) {
                        is ApplyExecutionResult.Success -> onNotify(context.getString(R.string.board_lab_applied_to, res.boardName), ToastType.Success)
                        is ApplyExecutionResult.Conflict -> pendingConflictReasons = res.reasons
                        ApplyExecutionResult.HeadChanged -> onNotify(context.getString(R.string.board_lab_head_changed), ToastType.Error)
                        ApplyExecutionResult.NotFound -> onNotify(context.getString(R.string.board_lab_board_not_found), ToastType.Error)
                        ApplyExecutionResult.NoOp -> onNotify(context.getString(R.string.board_lab_nothing_to_apply), ToastType.Normal)
                    }
                }.onFailure { err ->
                    onNotify(err.message ?: context.getString(R.string.board_lab_apply_failed), ToastType.Error)
                }
            }
        }
    }

    fun createPersistentBoardFromSubject(boardName: String) {
        val target = applyTarget ?: return
        busy = true
        appScope.launch {
            val res = runCatching {
                val plan = BoardPreviewSamples.buildNewBoardPlan(
                    target = target,
                    registeredModuleIds = registeredModuleIds,
                    locale = locale,
                )
                if (plan.requiresNewBoard) {
                    error(plan.conflictReasons.joinToString("; ").ifBlank { context.getString(R.string.board_lab_apply_failed) })
                }
                val guide = (target as? BoardApplyTarget.Blueprint)?.spec?.guide.orEmpty()
                val board = repository.createBoard(
                    name = boardName,
                    kind = BoardKind.PERSISTENT,
                    settings = BoardSettings(instructions = guide),
                )
                try {
                    for ((assetName, bytes) in plan.assets) {
                        repository.putAsset(board.id, assetName, bytes)
                    }
                    if (plan.ops.isNotEmpty()) {
                        repository.commitOnHead(board.id, BoardRevisionSource.USER) { _, _, _ -> plan.ops }
                    }
                    board
                } catch (e: Throwable) {
                    repository.delete(board.id)
                    throw e
                }
            }
            withContext(Dispatchers.Main) {
                busy = false
                res.onSuccess { created ->
                    onNotify(context.getString(R.string.board_lab_created_board, created.name), ToastType.Success)
                }.onFailure { err ->
                    onNotify(err.message ?: context.getString(R.string.board_lab_apply_failed), ToastType.Error)
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(horizontal = AppSpacing.sm)
                .padding(bottom = AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            // Header row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = subject.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        LabBadge(text = subjectKindLabel(subject), highlighted = false)
                        LabBadge(
                            text = stringResource(
                                if (subject.origin == BoardAssetOrigin.BUILTIN) R.string.board_assets_origin_builtin
                                else R.string.board_assets_origin_user
                            ),
                            highlighted = subject.origin == BoardAssetOrigin.USER,
                        )
                        if (sample.containsCustomScript) {
                            LabBadge(
                                text = stringResource(R.string.board_assets_script_custom),
                                highlighted = false,
                                isWarning = true,
                            )
                        }
                    }
                }
                IconButton(onClick = onExport, modifier = Modifier.size(36.dp)) {
                    Icon(HugeIcons.Share01, contentDescription = stringResource(R.string.board_export_pack), modifier = Modifier.size(18.dp))
                }
                if (onDelete != null) {
                    IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                        Icon(HugeIcons.Delete01, contentDescription = stringResource(R.string.delete), modifier = Modifier.size(18.dp))
                    }
                }
            }

            // Compact preview controls (4-state preview theme, skin selector, view mode)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.board_lab_preview_theme_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        BoardThemeMode.LIGHT to stringResource(R.string.board_lab_theme_light),
                        BoardThemeMode.DARK to stringResource(R.string.board_lab_theme_dark),
                        BoardThemeMode.AMOLED to stringResource(R.string.board_lab_theme_amoled),
                        BoardThemeMode.AMOLED_STRONG to stringResource(R.string.board_lab_theme_amoled_strong),
                    ).forEach { (mode, label) ->
                        FilterChip(
                            selected = previewThemeMode == mode,
                            onClick = { previewThemeMode = mode },
                            label = { Text(label, fontSize = 12.sp, maxLines = 1) },
                        )
                    }
                }

                if (catalog.skins.isNotEmpty() && subject !is PreviewLabSubject.Skin && subject !is PreviewLabSubject.IconPack) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChip(
                            selected = selectedSkinId == null,
                            onClick = { selectedSkinId = null },
                            label = { Text(stringResource(R.string.board_lab_default_skin), fontSize = 12.sp, maxLines = 1) },
                        )
                        catalog.skins.values.forEach { skinReg ->
                            val skinLabel = BoardPresetCatalog.localize(
                                skinReg.spec.name,
                                skinReg.spec.description,
                                skinReg.spec.tags,
                                skinReg.spec.i18n,
                                locale,
                            ).name
                            FilterChip(
                                selected = selectedSkinId == skinReg.spec.id,
                                onClick = { selectedSkinId = skinReg.spec.id },
                                label = { Text(skinLabel, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                }

                if (sample.supportedModes.size > 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        sample.supportedModes.forEach { mode ->
                            FilterChip(
                                selected = activeMode == mode,
                                onClick = { activeMode = mode },
                                label = { Text(modeLabel(mode), fontSize = 12.sp, maxLines = 1) },
                            )
                        }
                    }
                }
            }

            // Main preview surface (or Q10 script gate BEFORE mounting WebView)
            val previewBg = remember(previewThemeMode, previewVars) {
                parseHexColorOrNull(previewVars.vars["--rk-bg"])
                    ?: if (previewThemeMode == BoardThemeMode.LIGHT) Color(0xFFF6F7FB) else Color(0xFF101218)
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                shape = RoundedCornerShape(14.dp),
                color = if ((sample.containsCustomScript && !scriptConfirmed) || showDetails) MaterialTheme.colorScheme.surfaceContainer else previewBg,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                when {
                    sample.error != null -> {
                        Box(Modifier.fillMaxSize().padding(AppSpacing.md), contentAlignment = Alignment.Center) {
                            Text(
                                text = sample.error,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }

                    sample.containsCustomScript && !scriptConfirmed -> {
                        // P0-3 Q10 gate: DO NOT mount BoardWebView until user reviews full script & confirms.
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(AppSpacing.sm),
                            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = stringResource(R.string.board_import_script_warning_title),
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    Text(
                                        text = stringResource(R.string.board_lab_q10_preview_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                                        Button(onClick = { scriptConfirmed = true }) {
                                            Text(stringResource(R.string.board_lab_q10_confirm_preview), maxLines = 1)
                                        }
                                        TextButton(onClick = { showQ10Sources = !showQ10Sources }) {
                                            Text(
                                                if (showQ10Sources) stringResource(R.string.board_lab_hide_source)
                                                else stringResource(R.string.board_lab_view_source_count, sample.scriptPreviews.size),
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                            if (showQ10Sources) {
                                sample.scriptPreviews.forEach { script ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(Modifier.padding(AppSpacing.xs), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(
                                                "${script.title} (${script.itemId})",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            SelectionContainer {
                                                Text(
                                                    text = script.source,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 10.sp,
                                                    lineHeight = 14.sp,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    showDetails -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(AppSpacing.sm),
                            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                        ) {
                            Text(
                                text = stringResource(R.string.board_assets_detail_id, subject.id),
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (subject.description.isNotBlank()) {
                                Text(subject.description, style = MaterialTheme.typography.bodySmall)
                            }
                            if (subject.tags.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    subject.tags.forEach { tag -> LabBadge(tag, highlighted = false) }
                                }
                            }
                            if (subject is PreviewLabSubject.Preset && subject.registered.spec.params.isNotEmpty()) {
                                HorizontalDivider()
                                Text(stringResource(R.string.board_lab_params_title), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                subject.registered.spec.params.forEach { (key, spec) ->
                                    val resolved = sample.synthesizedParams[key]
                                    Text(
                                        text = buildString {
                                            append(key)
                                            append(" : ")
                                            append(spec.type)
                                            if (spec.required) append(" *")
                                            if (resolved != null) append(" = $resolved")
                                            if (spec.desc.isNotBlank()) append(" — ${spec.desc}")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                    )
                                }
                            }
                            HorizontalDivider()
                            Text(stringResource(R.string.board_lab_source_title), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            SelectionContainer {
                                Text(
                                    text = fullSourceJson,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 14.sp,
                                )
                            }
                        }
                    }

                    subject is PreviewLabSubject.IconPack -> {
                        MaterialTheme(colorScheme = previewScheme) {
                            IconPackGridPreview(
                                pack = subject.registered.spec,
                                vars = previewVars.vars,
                                locale = locale,
                                onCopyRef = { ref ->
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    clipboard?.setPrimaryClip(ClipData.newPlainText("boardIconRef", ref))
                                    onNotify(context.getString(R.string.board_lab_icon_copied, ref), ToastType.Success)
                                },
                            )
                        }
                    }

                    else -> {
                        val webModifier = if (activeMode == "dock") {
                            Modifier
                                .fillMaxWidth()
                                .height(120.dp)
                                .padding(AppSpacing.xs)
                                .clip(RoundedCornerShape(10.dp))
                        } else {
                            Modifier.fillMaxSize()
                        }
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = if (activeMode == "dock") Alignment.Center else Alignment.TopStart,
                        ) {
                            BoardWebView(
                                payload = previewPayload,
                                paused = false,
                                onMessage = {},
                                modifier = webModifier,
                                previewMode = true,
                                previewAssets = sample.assets,
                            )
                        }
                    }
                }
            }

            // Bottom action bar
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
            ) {
                if (applyTarget != null) {
                    FilledTonalButton(
                        enabled = !busy && sample.error == null,
                        onClick = { guardScriptBeforeWrite { showBoardPicker = true } },
                    ) {
                        Text(stringResource(R.string.board_lab_apply_persistent), maxLines = 1)
                    }
                    OutlinedButton(
                        enabled = !busy && sample.error == null,
                        onClick = { guardScriptBeforeWrite { showNewBoardDialog = true } },
                    ) {
                        Text(stringResource(R.string.board_lab_new_persistent), maxLines = 1)
                    }
                }
                OutlinedButton(
                    onClick = { showDetails = !showDetails },
                ) {
                    Text(
                        stringResource(if (showDetails) R.string.board_lab_back_preview else R.string.board_lab_details_source),
                        maxLines = 1,
                    )
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.board_close), maxLines = 1)
                }
            }
        }
    }

    if (showBoardPicker) {
        AlertDialog(
            onDismissRequest = { showBoardPicker = false },
            title = { Text(stringResource(R.string.board_lab_pick_board)) },
            text = {
                if (boards.isEmpty()) {
                    Text(stringResource(R.string.board_lab_no_boards), style = MaterialTheme.typography.bodyMedium)
                } else {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 300.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        boards.forEach { board ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showBoardPicker = false
                                        applyToExistingBoard(board)
                                    },
                            ) {
                                Text(
                                    text = board.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (boards.isEmpty()) {
                    TextButton(onClick = {
                        showBoardPicker = false
                        showNewBoardDialog = true
                    }) { Text(stringResource(R.string.board_lab_new_persistent)) }
                }
            },
            dismissButton = {
                TextButton(onClick = { showBoardPicker = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    if (showNewBoardDialog) {
        var newName by remember(subject.name) { mutableStateOf(subject.name) }
        AlertDialog(
            onDismissRequest = { showNewBoardDialog = false },
            title = { Text(stringResource(R.string.board_lab_new_persistent)) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text(stringResource(R.string.board_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newName.isNotBlank() && !busy,
                    onClick = {
                        showNewBoardDialog = false
                        createPersistentBoardFromSubject(newName.trim())
                    },
                ) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showNewBoardDialog = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    pendingConflictReasons?.let { reasons ->
        AlertDialog(
            onDismissRequest = { pendingConflictReasons = null },
            title = { Text(stringResource(R.string.board_lab_conflict_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.board_lab_conflict_desc), style = MaterialTheme.typography.bodySmall)
                    reasons.forEach { reason ->
                        Text(
                            text = "• $reason",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingConflictReasons = null
                    showNewBoardDialog = true
                }) { Text(stringResource(R.string.board_lab_new_persistent)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingConflictReasons = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    pendingScriptApplyAction?.let { action ->
        AlertDialog(
            onDismissRequest = { pendingScriptApplyAction = null },
            title = { Text(stringResource(R.string.board_import_script_warning_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.board_lab_q10_apply_desc), style = MaterialTheme.typography.bodySmall)
                    sample.scriptPreviews.forEach { script ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(AppSpacing.xs), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(script.title, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                                SelectionContainer {
                                    Text(script.source, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 14.sp)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scriptConfirmed = true
                    val next = action
                    pendingScriptApplyAction = null
                    uiScope.launch { next() }
                }) { Text(stringResource(R.string.board_lab_q10_confirm_apply)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingScriptApplyAction = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

private sealed interface ApplyExecutionResult {
    data class Success(val boardName: String) : ApplyExecutionResult
    data class Conflict(val reasons: List<String>) : ApplyExecutionResult
    data object HeadChanged : ApplyExecutionResult
    data object NotFound : ApplyExecutionResult
    data object NoOp : ApplyExecutionResult
}

@Composable
private fun LabBadge(text: String, highlighted: Boolean, isWarning: Boolean = false) {
    val bg = when {
        isWarning -> MaterialTheme.colorScheme.errorContainer
        highlighted -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        isWarning -> MaterialTheme.colorScheme.onErrorContainer
        highlighted -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(shape = CircleShape, color = bg) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

internal fun previewColorSchemeFor(host: ColorScheme, mode: BoardThemeMode): ColorScheme {
    val hostIsDark = host.background.luminance() < 0.5f
    return when (mode) {
        BoardThemeMode.LIGHT -> if (!hostIsDark) host else lightColorScheme(
            primary = host.primary,
            secondary = host.secondary,
            tertiary = host.tertiary,
        )
        BoardThemeMode.DARK -> darkColorScheme(
            primary = host.primary,
            secondary = host.secondary,
            tertiary = host.tertiary,
        )
        BoardThemeMode.AMOLED -> darkColorScheme(
            primary = host.primary,
            secondary = host.secondary,
            tertiary = host.tertiary,
            background = Color.Black,
            surface = Color.Black,
            surfaceContainerLow = Color(0xFF0A0A0D),
            surfaceContainer = Color(0xFF111116),
            surfaceContainerHigh = Color(0xFF18181F),
            surfaceContainerHighest = Color(0xFF21212A),
        )
        BoardThemeMode.AMOLED_STRONG -> darkColorScheme(
            primary = host.primary,
            secondary = host.secondary,
            tertiary = host.tertiary,
            background = Color.Black,
            surface = Color.Black,
            surfaceContainerLow = Color.Black,
            surfaceContainer = Color.Black,
            surfaceContainerHigh = Color(0xFF0A0A0C),
            surfaceContainerHighest = Color(0xFF141418),
        )
    }
}

internal fun parseHexColorOrNull(raw: String?): Color? {
    val text = raw?.trim()?.removePrefix("#") ?: return null
    val hex = when (text.length) {
        3 -> buildString(8) {
            append("FF")
            for (ch in text) {
                append(ch)
                append(ch)
            }
        }
        6 -> "FF$text"
        8 -> text
        else -> return null
    }
    return runCatching { Color(hex.toLong(16)) }.getOrNull()
}

@Composable
internal fun rememberHostBoardThemeMode(): BoardThemeMode {
    val hostIsDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val hostAmoled by rememberAmoledDarkMode()
    val hostAmoledStrong = LocalAmoledStrong.current
    return remember(hostIsDark, hostAmoled, hostAmoledStrong) {
        when {
            !hostIsDark -> BoardThemeMode.LIGHT
            hostAmoledStrong -> BoardThemeMode.AMOLED_STRONG
            hostAmoled -> BoardThemeMode.AMOLED
            else -> BoardThemeMode.DARK
        }
    }
}

internal sealed interface PersistentBoardPreviewState {
    data object Loading : PersistentBoardPreviewState
    data object Empty : PersistentBoardPreviewState
    data object Failed : PersistentBoardPreviewState
    data class Ready(val bitmap: ImageBitmap, val truncated: Boolean) : PersistentBoardPreviewState
}

internal object PersistentBoardPreviewCache {
    private data class Entry(val jpegBytes: ByteArray, val truncated: Boolean)

    private val lru = object : LruCache<String, Entry>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Entry): Int = value.jpegBytes.size.coerceAtLeast(1)
    }

    fun get(key: String): Pair<ByteArray, Boolean>? = lru.get(key)?.let { it.jpegBytes to it.truncated }

    fun put(key: String, jpegBytes: ByteArray, truncated: Boolean) {
        lru.put(key, Entry(jpegBytes, truncated))
    }
}

@Composable
internal fun rememberPersistentBoardPreview(
    board: BoardEntity,
    repository: BoardRepository,
    renderer: BoardSnapshotRenderer,
    themeMode: BoardThemeMode,
    baseVars: Map<String, String>,
    mode: String,
    widthPx: Int,
    maxHeightPx: Int,
    retryNonce: Int = 0,
): PersistentBoardPreviewState {
    val headRevisionId = board.headRevisionId
    val cacheKey = remember(board.id, headRevisionId, board.updatedAt, themeMode, mode, widthPx, maxHeightPx, baseVars["--rk-bg"]) {
        persistentBoardPreviewCacheKey(
            boardId = board.id,
            headRevisionId = headRevisionId,
            updatedAt = board.updatedAt,
            themeMode = themeMode,
            mode = mode,
            widthPx = widthPx,
            maxHeightPx = maxHeightPx,
            baseBgHex = baseVars["--rk-bg"],
        )
    }
    var state by remember(cacheKey, retryNonce) {
        mutableStateOf<PersistentBoardPreviewState>(
            if (headRevisionId.isNullOrBlank()) PersistentBoardPreviewState.Empty else PersistentBoardPreviewState.Loading
        )
    }
    LaunchedEffect(cacheKey, retryNonce) {
        if (headRevisionId.isNullOrBlank()) {
            state = PersistentBoardPreviewState.Empty
            return@LaunchedEffect
        }
        val cached = PersistentBoardPreviewCache.get(cacheKey)
        if (cached != null) {
            val bmp = withContext(Dispatchers.Default) {
                BitmapFactory.decodeByteArray(cached.first, 0, cached.first.size)?.asImageBitmap()
            }
            if (bmp != null) {
                state = PersistentBoardPreviewState.Ready(bmp, cached.second)
                return@LaunchedEffect
            }
        }
        state = PersistentBoardPreviewState.Loading
        val request = withContext(Dispatchers.IO) {
            val headRev = repository.getRevision(headRevisionId) ?: return@withContext null
            val snapshot = headRev.toSnapshot()
            if (snapshot.panels.isEmpty()) return@withContext null
            val blobs = repository.loadBlobs(board.id, snapshot.panels)
            buildPersistentBoardPreviewRequest(
                boardId = board.id,
                headRevisionId = headRevisionId,
                snapshot = snapshot,
                blobs = blobs,
                mode = mode,
                widthPx = widthPx,
                maxHeightPx = maxHeightPx,
                themeMode = themeMode,
                baseVars = baseVars,
            )
        }
        if (request == null) {
            state = PersistentBoardPreviewState.Empty
            return@LaunchedEffect
        }
        val rendered = renderer.renderDraftThumbnail(request)
        if (rendered == null) {
            state = PersistentBoardPreviewState.Failed
            return@LaunchedEffect
        }
        PersistentBoardPreviewCache.put(cacheKey, rendered.jpegBytes, rendered.truncated)
        val bmp = withContext(Dispatchers.Default) {
            BitmapFactory.decodeByteArray(rendered.jpegBytes, 0, rendered.jpegBytes.size)?.asImageBitmap()
        }
        state = if (bmp != null) {
            PersistentBoardPreviewState.Ready(bmp, rendered.truncated)
        } else {
            PersistentBoardPreviewState.Failed
        }
    }
    return state
}

/**
 * Full-screen offscreen preview sheet for a persistent board, rendered from its current head
 * revision and real board assets after player-view anti-spoiler filtering.
 */
@Composable
internal fun PersistentBoardPreviewSheet(
    board: BoardEntity,
    repository: BoardRepository,
    renderer: BoardSnapshotRenderer,
    assistantId: String?,
    isAssistantDefault: Boolean,
    onToggleDefault: (() -> Unit)?,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val hostColorScheme = MaterialTheme.colorScheme
    val initialThemeMode = rememberHostBoardThemeMode()
    var previewThemeMode by remember(board.id) { mutableStateOf(initialThemeMode) }
    var activeMode by remember(board.id) { mutableStateOf("focus") }
    var retryNonce by remember(board.id) { mutableIntStateOf(0) }

    val usage by remember(board.id) { repository.observeUsage(board.id) }.collectAsStateWithLifecycle(0 to 0)
    val previewScheme = remember(hostColorScheme, previewThemeMode) {
        previewColorSchemeFor(hostColorScheme, previewThemeMode)
    }
    val baseVars = remember(previewScheme) { previewScheme.boardVars() }
    val previewBg = remember(previewThemeMode, baseVars) {
        parseHexColorOrNull(baseVars["--rk-bg"])
            ?: if (previewThemeMode == BoardThemeMode.LIGHT) Color(0xFFF6F7FB) else Color(0xFF101218)
    }
    val previewState = rememberPersistentBoardPreview(
        board = board,
        repository = repository,
        renderer = renderer,
        themeMode = previewThemeMode,
        baseVars = baseVars,
        mode = activeMode,
        widthPx = 720,
        maxHeightPx = if (activeMode == "dock") 360 else 1800,
        retryNonce = retryNonce,
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(horizontal = AppSpacing.sm)
                .padding(bottom = AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = board.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        LabBadge(
                            text = stringResource(R.string.board_library_preview_player_view),
                            highlighted = false,
                        )
                        LabBadge(
                            text = stringResource(R.string.board_library_bindings, usage.first, usage.second),
                            highlighted = isAssistantDefault,
                        )
                    }
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                    Icon(HugeIcons.Delete01, contentDescription = stringResource(R.string.board_delete), modifier = Modifier.size(18.dp))
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.board_lab_preview_theme_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        BoardThemeMode.LIGHT to stringResource(R.string.board_lab_theme_light),
                        BoardThemeMode.DARK to stringResource(R.string.board_lab_theme_dark),
                        BoardThemeMode.AMOLED to stringResource(R.string.board_lab_theme_amoled),
                        BoardThemeMode.AMOLED_STRONG to stringResource(R.string.board_lab_theme_amoled_strong),
                    ).forEach { (mode, label) ->
                        FilterChip(
                            selected = previewThemeMode == mode,
                            onClick = { previewThemeMode = mode },
                            label = { Text(label, fontSize = 12.sp, maxLines = 1) },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("focus", "dock", "tray").forEach { mode ->
                        FilterChip(
                            selected = activeMode == mode,
                            onClick = { activeMode = mode },
                            label = { Text(modeLabel(mode), fontSize = 12.sp, maxLines = 1) },
                        )
                    }
                }
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                shape = RoundedCornerShape(14.dp),
                color = previewBg,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                MaterialTheme(colorScheme = previewScheme) {
                    when (previewState) {
                    PersistentBoardPreviewState.Loading -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                                Text(
                                    text = stringResource(R.string.board_library_preview_loading),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    PersistentBoardPreviewState.Empty -> {
                        Box(Modifier.fillMaxSize().padding(AppSpacing.md), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(R.string.board_library_preview_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    PersistentBoardPreviewState.Failed -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { retryNonce++ }
                                .padding(AppSpacing.md),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.board_library_preview_failed),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }

                    is PersistentBoardPreviewState.Ready -> {
                        if (activeMode == "dock") {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(AppSpacing.sm),
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    bitmap = previewState.bitmap,
                                    contentDescription = board.name,
                                    contentScale = ContentScale.FillWidth,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp)),
                                )
                            }
                        } else {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState()),
                            ) {
                                Image(
                                    bitmap = previewState.bitmap,
                                    contentDescription = board.name,
                                    contentScale = ContentScale.FillWidth,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (previewState.truncated) {
                                    Text(
                                        text = stringResource(R.string.board_library_preview_truncated),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 8.dp, horizontal = 12.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
            ) {
                if (assistantId != null && onToggleDefault != null) {
                    FilledTonalButton(onClick = onToggleDefault) {
                        Text(
                            stringResource(
                                if (isAssistantDefault) R.string.board_assistant_unset_default
                                else R.string.board_assistant_set_default
                            ),
                            maxLines = 1,
                        )
                    }
                }
                OutlinedButton(onClick = onRename) {
                    Text(stringResource(R.string.board_rename), maxLines = 1)
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.board_close), maxLines = 1)
                }
            }
        }
    }
}

/** Dedicated native icon-grid viewer for offline vector icon packs (4+ columns, category filter, tap-to-copy ref). */
@Composable
private fun IconPackGridPreview(
    pack: BoardIconPackSpec,
    vars: Map<String, String>,
    locale: java.util.Locale,
    onCopyRef: (String) -> Unit,
) {
    val zh = locale.language.equals("zh", ignoreCase = true)
    val viewBox = remember(pack.viewBox) { BoardPreviewSamples.parseIconViewBox(pack.viewBox) }
    val categories = remember(pack) { BoardPreviewSamples.iconPackCategories(pack) }
    var selectedCategory by remember(pack.id) { mutableStateOf<String?>(null) }

    val filteredIcons = remember(pack, selectedCategory) {
        val entries = pack.icons.entries.toList()
        if (selectedCategory == null) entries
        else entries.filter { it.value.category.equals(selectedCategory, ignoreCase = true) }
    }

    val fgColor = parseHexColorOrNull(vars["--rk-fg"]) ?: MaterialTheme.colorScheme.onSurface
    val mutedColor = parseHexColorOrNull(vars["--rk-muted"]) ?: MaterialTheme.colorScheme.onSurfaceVariant
    val cardBg = parseHexColorOrNull(vars["--rk-surface-2"]) ?: MaterialTheme.colorScheme.surfaceContainerHigh
    val badgeBg = parseHexColorOrNull(vars["--rk-surface-highest"]) ?: MaterialTheme.colorScheme.surfaceContainerHighest
    val borderColor = parseHexColorOrNull(vars["--rk-border"]) ?: MaterialTheme.colorScheme.outlineVariant
    val accentSoft = parseHexColorOrNull(vars["--rk-accent-soft"]) ?: MaterialTheme.colorScheme.secondaryContainer
    val chipColors = FilterChipDefaults.filterChipColors(
        containerColor = cardBg,
        labelColor = fgColor,
        selectedContainerColor = accentSoft,
        selectedLabelColor = fgColor,
    )

    Column(modifier = Modifier.fillMaxSize()) {
        if (categories.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = selectedCategory == null,
                    onClick = { selectedCategory = null },
                    colors = chipColors,
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selectedCategory == null,
                        borderColor = borderColor,
                    ),
                    label = { Text(stringResource(R.string.board_lab_icon_cat_all, pack.icons.size), fontSize = 12.sp, maxLines = 1) },
                )
                categories.forEach { cat ->
                    val isSelected = selectedCategory == cat
                    FilterChip(
                        selected = isSelected,
                        onClick = { selectedCategory = cat },
                        colors = chipColors,
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = isSelected,
                            borderColor = borderColor,
                        ),
                        label = { Text(iconCategoryLabel(cat), fontSize = 12.sp, maxLines = 1) },
                    )
                }
            }
        }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 78.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(filteredIcons, key = { it.key }) { (iconId, spec) ->
                val label = if (zh) {
                    spec.labelZh.ifBlank { spec.labelEn.ifBlank { iconId } }
                } else {
                    spec.labelEn.ifBlank { spec.labelZh.ifBlank { iconId } }
                }
                val resolvedTint = resolveIconColor(spec.color, vars, fgColor)
                val badgeBorder = if (spec.color.isNotBlank()) resolvedTint.copy(alpha = 0.55f) else borderColor
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = cardBg,
                    border = BorderStroke(1.dp, borderColor.copy(alpha = 0.6f)),
                    modifier = Modifier.clickable { onCopyRef("${pack.id}/$iconId") },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Surface(
                            shape = if (spec.badge.equals("circle", ignoreCase = true)) CircleShape else RoundedCornerShape(8.dp),
                            color = badgeBg,
                            border = BorderStroke(1.dp, badgeBorder),
                            modifier = Modifier.size(36.dp),
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                BoardVectorIcon(
                                    spec = spec,
                                    viewBox = viewBox,
                                    defaultStrokeWidth = pack.defaultStrokeWidth,
                                    vars = vars,
                                    fallbackTint = fgColor,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                        Text(
                            text = label,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = fgColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = iconId,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.5.sp,
                            lineHeight = 12.sp,
                            color = mutedColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun iconCategoryLabel(category: String): String = when (category.lowercase()) {
    "unit" -> stringResource(R.string.board_lab_icon_cat_unit)
    "place" -> stringResource(R.string.board_lab_icon_cat_place)
    "object" -> stringResource(R.string.board_lab_icon_cat_object)
    "signal" -> stringResource(R.string.board_lab_icon_cat_signal)
    else -> category
}

private fun resolveIconColor(raw: String?, vars: Map<String, String>, currentColor: Color): Color {
    val resolved = BoardPreviewSamples.resolveIconColorToken(raw, vars) ?: return currentColor
    if (resolved.equals("currentColor", ignoreCase = true)) return currentColor
    return parseHexColorOrNull(resolved) ?: currentColor
}

private data class CompiledIconShape(
    val tag: String,
    val path: Path?,
    val cx: Float = 0f,
    val cy: Float = 0f,
    val r: Float = 0f,
    val rx: Float = 0f,
    val ry: Float = 0f,
    val x: Float = 0f,
    val y: Float = 0f,
    val width: Float = 0f,
    val height: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val fillToken: String = "none",
    val strokeToken: String = "currentColor",
    val strokeWidth: Float = 1.75f,
    val opacity: Float = 1f,
    val fillOpacity: Float = 1f,
    val strokeOpacity: Float = 1f,
    val cap: StrokeCap = StrokeCap.Round,
    val join: StrokeJoin = StrokeJoin.Round,
    val dashIntervals: FloatArray? = null,
)

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()
private fun JsonObject.flt(key: String, default: Float = 0f): Float = (this[key] as? JsonPrimitive)?.floatOrNull ?: default

private fun compileIconShapes(spec: BoardIconSpec, defaultStrokeWidth: Double): List<CompiledIconShape> {
    val defaultSw = defaultStrokeWidth.toFloat().coerceIn(0.25f, 8f)
    return spec.shapes.take(32).mapNotNull { shape ->
        val tag = shape.str("tag")?.lowercase() ?: return@mapNotNull null
        val fillToken = shape.str("fill") ?: "none"
        val strokeToken = shape.str("stroke") ?: "currentColor"
        val sw = shape.flt("strokeWidth", defaultSw).coerceIn(0f, 8f)
        val opacity = shape.flt("opacity", 1f).coerceIn(0f, 1f)
        val fillOpacity = shape.flt("fillOpacity", 1f).coerceIn(0f, 1f)
        val strokeOpacity = shape.flt("strokeOpacity", 1f).coerceIn(0f, 1f)
        val cap = when (shape.str("strokeLinecap")?.lowercase()) {
            "butt" -> StrokeCap.Butt
            "square" -> StrokeCap.Square
            else -> StrokeCap.Round
        }
        val join = when (shape.str("strokeLinejoin")?.lowercase()) {
            "miter" -> StrokeJoin.Miter
            "bevel" -> StrokeJoin.Bevel
            else -> StrokeJoin.Round
        }
        val dash = shape.str("strokeDasharray")
            ?.split(Regex("[\\s,]+"))
            ?.mapNotNull { it.toFloatOrNull()?.takeIf { v -> v >= 0f } }
            ?.takeIf { it.isNotEmpty() }
            ?.let { raw -> if (raw.size % 2 == 1) (raw + raw).toFloatArray() else raw.toFloatArray() }
        val fillRule = if (shape.str("fillRule").equals("evenodd", ignoreCase = true)) {
            PathFillType.EvenOdd
        } else {
            PathFillType.NonZero
        }
        when (tag) {
            "path" -> {
                val d = shape.str("d") ?: return@mapNotNull null
                val parsed = runCatching { PathParser().parsePathString(d).toPath() }.getOrNull() ?: return@mapNotNull null
                parsed.fillType = fillRule
                CompiledIconShape(tag, parsed, fillToken = fillToken, strokeToken = strokeToken, strokeWidth = sw, opacity = opacity, fillOpacity = fillOpacity, strokeOpacity = strokeOpacity, cap = cap, join = join, dashIntervals = dash)
            }
            "polyline", "polygon" -> {
                val coords = shape.str("points")
                    ?.split(Regex("[\\s,]+"))
                    ?.mapNotNull { it.toFloatOrNull() }
                    ?: return@mapNotNull null
                if (coords.size < 4) return@mapNotNull null
                val p = Path().apply {
                    fillType = fillRule
                    moveTo(coords[0], coords[1])
                    var i = 2
                    while (i + 1 < coords.size) {
                        lineTo(coords[i], coords[i + 1])
                        i += 2
                    }
                    if (tag == "polygon") close()
                }
                CompiledIconShape(tag, p, fillToken = fillToken, strokeToken = strokeToken, strokeWidth = sw, opacity = opacity, fillOpacity = fillOpacity, strokeOpacity = strokeOpacity, cap = cap, join = join, dashIntervals = dash)
            }
            "circle" -> CompiledIconShape(tag, null, cx = shape.flt("cx"), cy = shape.flt("cy"), r = shape.flt("r"), fillToken = fillToken, strokeToken = strokeToken, strokeWidth = sw, opacity = opacity, fillOpacity = fillOpacity, strokeOpacity = strokeOpacity, cap = cap, join = join, dashIntervals = dash)
            "ellipse" -> CompiledIconShape(tag, null, cx = shape.flt("cx"), cy = shape.flt("cy"), rx = shape.flt("rx"), ry = shape.flt("ry"), fillToken = fillToken, strokeToken = strokeToken, strokeWidth = sw, opacity = opacity, fillOpacity = fillOpacity, strokeOpacity = strokeOpacity, cap = cap, join = join, dashIntervals = dash)
            "rect" -> CompiledIconShape(tag, null, x = shape.flt("x"), y = shape.flt("y"), width = shape.flt("width"), height = shape.flt("height"), rx = shape.flt("rx"), ry = shape.flt("ry"), fillToken = fillToken, strokeToken = strokeToken, strokeWidth = sw, opacity = opacity, fillOpacity = fillOpacity, strokeOpacity = strokeOpacity, cap = cap, join = join, dashIntervals = dash)
            "line" -> CompiledIconShape(tag, null, x = shape.flt("x1"), y = shape.flt("y1"), x2 = shape.flt("x2"), y2 = shape.flt("y2"), fillToken = "none", strokeToken = strokeToken, strokeWidth = sw, opacity = opacity, fillOpacity = fillOpacity, strokeOpacity = strokeOpacity, cap = cap, join = join, dashIntervals = dash)
            else -> null
        }
    }
}

/** Native vector renderer matching `board-icons.js` geometry and style defaults for icon pack grids. */
@Composable
internal fun BoardVectorIcon(
    spec: BoardIconSpec,
    viewBox: BoardPreviewSamples.IconViewBox,
    defaultStrokeWidth: Double,
    vars: Map<String, String>,
    fallbackTint: Color,
    modifier: Modifier = Modifier,
) {
    val compiled = remember(spec, defaultStrokeWidth) { compileIconShapes(spec, defaultStrokeWidth) }
    val currentColor = resolveIconColor(spec.color, vars, fallbackTint)

    Canvas(modifier = modifier) {
        val sx = size.width / viewBox.width
        val sy = size.height / viewBox.height
        val scale = minOf(sx, sy)
        val dx = (size.width - viewBox.width * scale) / 2f - viewBox.minX * scale
        val dy = (size.height - viewBox.height * scale) / 2f - viewBox.minY * scale

        withTransform({
            translate(left = dx, top = dy)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
        }) {
            for (shape in compiled) {
                val fillColor = if (shape.fillToken.equals("none", ignoreCase = true)) {
                    null
                } else {
                    resolveIconColor(shape.fillToken, vars, currentColor)
                        .copy(alpha = (shape.opacity * shape.fillOpacity).coerceIn(0f, 1f))
                }
                val strokeColor = if (shape.strokeToken.equals("none", ignoreCase = true) || shape.strokeWidth <= 0f) {
                    null
                } else {
                    resolveIconColor(shape.strokeToken, vars, currentColor)
                        .copy(alpha = (shape.opacity * shape.strokeOpacity).coerceIn(0f, 1f))
                }
                val strokeStyle = strokeColor?.let {
                    Stroke(
                        width = shape.strokeWidth,
                        cap = shape.cap,
                        join = shape.join,
                        pathEffect = shape.dashIntervals?.let { intervals -> PathEffect.dashPathEffect(intervals, 0f) },
                    )
                }

                when (shape.tag) {
                    "path", "polyline", "polygon" -> {
                        val path = shape.path ?: continue
                        if (fillColor != null) drawPath(path = path, color = fillColor, style = Fill)
                        if (strokeColor != null && strokeStyle != null) drawPath(path = path, color = strokeColor, style = strokeStyle)
                    }
                    "circle" -> {
                        val center = Offset(shape.cx, shape.cy)
                        if (fillColor != null) drawCircle(color = fillColor, radius = shape.r, center = center, style = Fill)
                        if (strokeColor != null && strokeStyle != null) drawCircle(color = strokeColor, radius = shape.r, center = center, style = strokeStyle)
                    }
                    "ellipse" -> {
                        val topLeft = Offset(shape.cx - shape.rx, shape.cy - shape.ry)
                        val ovalSize = Size(shape.rx * 2f, shape.ry * 2f)
                        if (fillColor != null) drawOval(color = fillColor, topLeft = topLeft, size = ovalSize, style = Fill)
                        if (strokeColor != null && strokeStyle != null) drawOval(color = strokeColor, topLeft = topLeft, size = ovalSize, style = strokeStyle)
                    }
                    "rect" -> {
                        val topLeft = Offset(shape.x, shape.y)
                        val rectSize = Size(shape.width, shape.height)
                        val cornerX = if (shape.rx > 0f) shape.rx else shape.ry
                        val cornerY = if (shape.ry > 0f) shape.ry else shape.rx
                        if (cornerX > 0f || cornerY > 0f) {
                            val cr = CornerRadius(cornerX, cornerY)
                            if (fillColor != null) drawRoundRect(color = fillColor, topLeft = topLeft, size = rectSize, cornerRadius = cr, style = Fill)
                            if (strokeColor != null && strokeStyle != null) drawRoundRect(color = strokeColor, topLeft = topLeft, size = rectSize, cornerRadius = cr, style = strokeStyle)
                        } else {
                            if (fillColor != null) drawRect(color = fillColor, topLeft = topLeft, size = rectSize, style = Fill)
                            if (strokeColor != null && strokeStyle != null) drawRect(color = strokeColor, topLeft = topLeft, size = rectSize, style = strokeStyle)
                        }
                    }
                    "line" -> {
                        if (strokeColor != null) {
                            drawLine(
                                color = strokeColor,
                                start = Offset(shape.x, shape.y),
                                end = Offset(shape.x2, shape.y2),
                                strokeWidth = shape.strokeWidth,
                                cap = shape.cap,
                                pathEffect = shape.dashIntervals?.let { intervals -> PathEffect.dashPathEffect(intervals, 0f) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun previewBoardLabels(): Map<String, String> = mapOf(
    "empty" to stringResource(R.string.board_no_panels),
    "pin" to stringResource(R.string.board_pin),
    "expand" to stringResource(R.string.board_expand),
    "component" to stringResource(R.string.board_badge_component),
    "free" to stringResource(R.string.board_badge_free),
    "details" to stringResource(R.string.board_label_details),
    "secretLabel" to stringResource(R.string.board_label_secret),
    "redacted" to stringResource(R.string.board_label_redacted),
    "pendingImage" to stringResource(R.string.board_label_pending_image),
    "generating" to stringResource(R.string.board_label_generating),
    "mapGrid" to stringResource(R.string.board_label_map_grid),
    "mapRecenter" to stringResource(R.string.board_label_map_recenter),
)

@Composable
private fun subjectKindLabel(subject: PreviewLabSubject): String = when (subject) {
    is PreviewLabSubject.Preset -> subject.registered.spec.category.uppercase()
    is PreviewLabSubject.Skin -> stringResource(R.string.board_lab_kind_skin)
    is PreviewLabSubject.Blueprint -> stringResource(R.string.board_lab_kind_blueprint)
    is PreviewLabSubject.IconPack -> stringResource(R.string.board_lab_kind_icon_pack)
}

@Composable
private fun modeLabel(mode: String): String = when (mode) {
    "dock" -> stringResource(R.string.board_lab_mode_dock)
    "tray" -> stringResource(R.string.board_lab_mode_tray)
    else -> stringResource(R.string.board_lab_mode_focus)
}
