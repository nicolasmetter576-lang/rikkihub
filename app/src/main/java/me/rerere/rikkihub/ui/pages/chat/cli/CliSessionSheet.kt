package me.rerere.rikkihub.ui.pages.chat.cli

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.CommandLine
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.cli.AcpConfigOption
import me.rerere.rikkihub.data.cli.AcpRuntimeInfo
import me.rerere.rikkihub.data.ai.tools.resolveFreehandBashApproval
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.service.resolveInitialCliSession
import me.rerere.rikkihub.ui.components.ai.FreehandAgyContext
import me.rerere.rikkihub.data.cli.AgyContextPreview
import me.rerere.rikkihub.data.cli.AgyGuardConfig
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgySelfTestReport
import me.rerere.rikkihub.data.cli.AgyTranscriptStepDetail
import me.rerere.rikkihub.data.cli.AgyTranscriptTrace
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliAgentCatalog
import me.rerere.rikkihub.data.cli.CliCatalogSnapshot
import me.rerere.rikkihub.data.cli.CliCatalogStore
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.cli.CliProcessState
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.WorkspaceAgentDescriptor
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveAssistant
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.model.isLockedToEmptyWorkspace
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.ai.ChatModelButton
import me.rerere.rikkihub.ui.components.ui.AssistChip
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.CardGroupValue
import me.rerere.rikkihub.ui.components.ui.ChoiceButton
import me.rerere.rikkihub.ui.components.ui.ComposerModelIcon
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.RadioButton
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.selectionEdge
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.pages.setting.upsertCliAgentDefault
import me.rerere.rikkihub.ui.theme.AmoledBlack
import me.rerere.rikkihub.ui.theme.AppIcon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.JetbrainsMono
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.utils.computeAIIconByName
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject

/** What the top bar shows for a chat's workspace CLI. */
enum class CliBarState { OFF, DORMANT, RUNNING, AWAITING_APPROVAL }

/** Presentation mode of [CliSessionSheet]. */
internal enum class CliSheetMode {
    /** Lightweight quick switcher for models and session parameters. */
    QUICK,
    /** Full CLI cockpit with engine selection, runtime/safety, and session controls. */
    FULL,
}

internal enum class CliOptionKind { CONFIG_OPTION, LEGACY_MODEL, LEGACY_MODE }

internal data class CliOptionChoice(
    val id: String,
    val label: String,
    val iconKey: String?,
)

internal data class CliOptionGroup(
    val id: String,
    val title: String,
    val kind: CliOptionKind,
    val isModelGroup: Boolean,
    val selectedId: String?,
    val choices: List<CliOptionChoice>,
    val matchesTarget: Boolean,
    val saved: Boolean = false,
)

internal data class CliSessionOptionsProjection(
    val groups: List<CliOptionGroup>,
    val isCached: Boolean,
    val missingTarget: Boolean,
    val canSaveCurrentAsDefault: Boolean,
    val autoExpandSessionOptions: Boolean,
    val summaryModelLabel: String?,
    val summaryModelIconKey: String?,
    val summaryOtherLabels: List<String>,
    val unlisted: Map<String, String> = emptyMap(),
)

internal data class CliDefaultDraft(
    val modelId: String?,
    val modeId: String?,
    val configValues: Map<String, String>,
)

private val effortOptionKeys = setOf("thought_level", "effort", "thinking", "reasoning_effort")

private fun AcpConfigOption.isModelOption(): Boolean = category == "model" || id == "model"
private fun AcpConfigOption.isModeOption(): Boolean = category == "mode" || id == "mode"
private fun AcpConfigOption.isEffortOption(): Boolean = category in effortOptionKeys || id in effortOptionKeys

private fun AcpConfigOption.matchesTarget(target: CliInput.Local?): Boolean = when (target) {
    CliInput.Local.MODEL -> isModelOption()
    CliInput.Local.MODE -> isModeOption()
    CliInput.Local.EFFORT -> isEffortOption()
    else -> false
}

internal fun ConversationCliSession.canCompactFreehand(runtime: AcpRuntimeInfo?): Boolean =
    isFreehandAgy && acpSessionId != null && !needsHistorySeed && hostKey == freehandWorkspaceId &&
        runtime?.commands?.any { it.name == "compact" } == true

internal fun isOptionTarget(target: CliInput.Local?): Boolean =
    target == CliInput.Local.MODEL || target == CliInput.Local.MODE || target == CliInput.Local.EFFORT

internal fun defaultCliSheetModeForTarget(target: CliInput.Local?): CliSheetMode = when (target) {
    CliInput.Local.MODEL, CliInput.Local.MODE, CliInput.Local.EFFORT -> CliSheetMode.QUICK
    CliInput.Local.STATUS, CliInput.Local.RESTART, CliInput.Local.LOGIN, null -> CliSheetMode.FULL
}

internal fun resolveEffectiveSheetMode(
    requestedMode: CliSheetMode,
    remoteWorkspace: Boolean,
    workspaceId: String?,
    cli: ConversationCliSession?,
    selectedAgent: CliAgent?,
): CliSheetMode {
    if (requestedMode == CliSheetMode.FULL) return CliSheetMode.FULL
    if (remoteWorkspace || workspaceId == null || cli == null || selectedAgent == null) {
        return CliSheetMode.FULL
    }
    return CliSheetMode.QUICK
}

internal fun resolveCachedCatalogForSheet(
    catalogSnapshot: CliCatalogSnapshot,
    agentId: String,
    workspaceId: String?,
    target: CliInput.Local?,
): CliAgentCatalog? = catalogSnapshot.resolve(agentId, workspaceId)?.takeIf {
    !isOptionTarget(target) || it.hostKey == workspaceId
}

internal fun resolveCliSessionOptions(
    cli: ConversationCliSession,
    liveRuntime: AcpRuntimeInfo?,
    cachedCatalog: CliAgentCatalog?,
    target: CliInput.Local?,
    modelTitle: String,
    modeTitle: String,
    probeError: String? = null,
    fallbackAgentName: String? = null,
): CliSessionOptionsProjection {
    val liveHasChoices = liveRuntime != null && liveRuntime.hasCatalogChoices
    val isCached: Boolean
    val listed: List<CliOptionGroup>

    fun mapChoices(choices: List<me.rerere.rikkihub.data.cli.AcpChoice>, isModel: Boolean): List<CliOptionChoice> =
        choices.map { choice ->
            val label = choice.name.ifBlank { choice.id }
            val iconKey = if (isModel) {
                choice.id.takeIf { computeAIIconByName(it) != null } ?: label
            } else null
            CliOptionChoice(id = choice.id, label = label, iconKey = iconKey)
        }

    if (liveHasChoices) {
        isCached = false
        listed = if (liveRuntime.configOptions.isNotEmpty()) {
            val nonEmpty = liveRuntime.configOptions.filter { it.options.isNotEmpty() }
            val targetIndex = nonEmpty.indexOfFirst { it.matchesTarget(target) }
            nonEmpty.mapIndexed { index, option ->
                val isModel = option.isModelOption()
                CliOptionGroup(
                    id = option.id,
                    title = option.name,
                    kind = CliOptionKind.CONFIG_OPTION,
                    isModelGroup = isModel,
                    selectedId = option.currentValue,
                    choices = mapChoices(option.options, isModel),
                    matchesTarget = index == targetIndex,
                )
            }
        } else {
            buildList {
                if (liveRuntime.models.isNotEmpty()) {
                    add(
                        CliOptionGroup(
                            id = "model",
                            title = modelTitle,
                            kind = CliOptionKind.LEGACY_MODEL,
                            isModelGroup = true,
                            selectedId = liveRuntime.currentModelId,
                            choices = mapChoices(liveRuntime.models, isModel = true),
                            matchesTarget = target == CliInput.Local.MODEL,
                        )
                    )
                }
                if (liveRuntime.modes.isNotEmpty()) {
                    add(
                        CliOptionGroup(
                            id = "mode",
                            title = modeTitle,
                            kind = CliOptionKind.LEGACY_MODE,
                            isModelGroup = false,
                            selectedId = liveRuntime.currentModeId,
                            choices = mapChoices(liveRuntime.modes, isModel = false),
                            matchesTarget = target == CliInput.Local.MODE,
                        )
                    )
                }
            }
        }
    } else if (cachedCatalog != null && cachedCatalog.hasChoices) {
        val rawGroups = if (cachedCatalog.configOptions.isNotEmpty()) {
            val nonEmpty = cachedCatalog.configOptions.filter { it.options.isNotEmpty() }
            val targetIndex = nonEmpty.indexOfFirst { it.matchesTarget(target) }
            nonEmpty.mapIndexed { index, option ->
                val isModel = option.isModelOption()
                val selectedValue = when {
                    isModel && !cli.modelId.isNullOrBlank() -> cli.modelId
                    option.isModeOption() && !cli.modeId.isNullOrBlank() -> cli.modeId
                    else -> cli.configValues[option.id]?.takeIf { it.isNotBlank() } ?: option.currentValue
                }
                CliOptionGroup(
                    id = option.id,
                    title = option.name,
                    kind = CliOptionKind.CONFIG_OPTION,
                    isModelGroup = isModel,
                    selectedId = selectedValue,
                    choices = mapChoices(option.options, isModel),
                    matchesTarget = index == targetIndex,
                )
            }
        } else {
            buildList {
                if (cachedCatalog.models.isNotEmpty()) {
                    val selectedModelId = cli.modelId?.takeIf { it.isNotBlank() } ?: cachedCatalog.defaultModelId
                    add(
                        CliOptionGroup(
                            id = "model",
                            title = modelTitle,
                            kind = CliOptionKind.LEGACY_MODEL,
                            isModelGroup = true,
                            selectedId = selectedModelId,
                            choices = mapChoices(cachedCatalog.models, isModel = true),
                            matchesTarget = target == CliInput.Local.MODEL,
                        )
                    )
                }
                if (cachedCatalog.modes.isNotEmpty()) {
                    val selectedModeId = cli.modeId?.takeIf { it.isNotBlank() } ?: cachedCatalog.defaultModeId
                    add(
                        CliOptionGroup(
                            id = "mode",
                            title = modeTitle,
                            kind = CliOptionKind.LEGACY_MODE,
                            isModelGroup = false,
                            selectedId = selectedModeId,
                            choices = mapChoices(cachedCatalog.modes, isModel = false),
                            matchesTarget = target == CliInput.Local.MODE,
                        )
                    )
                }
            }
        }
        listed = rawGroups
        isCached = rawGroups.isNotEmpty()
    } else {
        listed = emptyList()
        isCached = false
    }

    val unlisted = mutableMapOf<String, String>()
    val groups = if (cli.agentId != CliAgent.AGY) listed else {
        unlisted.putAll(cli.configValues.filterValues { it.isNotBlank() })
        cli.modelId?.takeIf { it.isNotBlank() }?.let { unlisted["model"] = it }
        cli.modeId?.takeIf { it.isNotBlank() }?.let { unlisted["mode"] = it }
        listed.map { group ->
            val option = (if (liveHasChoices) liveRuntime?.configOptions else cachedCatalog?.configOptions)
                ?.firstOrNull { it.id == group.id }
            val key = when {
                group.isModelGroup -> "model"
                option?.isModeOption() == true -> "mode"
                option?.isEffortOption() == true -> "thought_level"
                else -> group.id
            }
            val explicit = unlisted.remove(group.id)
            val fallback = unlisted.remove(key)
            val saved = explicit ?: fallback ?: return@map group
            val choices = if (group.choices.any { it.id == saved }) group.choices
                else group.choices + CliOptionChoice(saved, saved, saved.takeIf { group.isModelGroup })
            group.copy(selectedId = saved, choices = choices, saved = true)
        }
    }
    val missingTarget = isOptionTarget(target) && groups.none { it.matchesTarget }
    val hasLiveGroups = !isCached && groups.isNotEmpty()
    val hasCachedGroups = isCached && groups.isNotEmpty()
    val canSaveCurrentAsDefault = hasLiveGroups ||
        (hasCachedGroups && (cli.configValues.isNotEmpty() || !cli.modelId.isNullOrBlank() || !cli.modeId.isNullOrBlank()))
    val autoExpandSessionOptions = groups.isEmpty() || missingTarget || !probeError.isNullOrBlank()

    val modelGroup = groups.firstOrNull { it.isModelGroup }
    val selectedModelChoice = modelGroup?.choices?.firstOrNull { it.id == modelGroup.selectedId }
    val summaryModelLabel = selectedModelChoice?.label
        ?: modelGroup?.selectedId?.takeIf { it.isNotBlank() }
    val summaryModelIconKey = if (modelGroup != null) {
        selectedModelChoice?.iconKey
            ?: modelGroup.selectedId?.takeIf { it.isNotBlank() }
            ?: fallbackAgentName
    } else {
        fallbackAgentName
    }
    val summaryOtherLabels = groups.asSequence()
        .filter { it !== modelGroup }
        .mapNotNull { group ->
            group.choices.firstOrNull { it.id == group.selectedId }?.label
                ?: group.selectedId?.takeIf { it.isNotBlank() }
        }
        .toList()

    return CliSessionOptionsProjection(
        groups = groups,
        isCached = isCached,
        missingTarget = missingTarget,
        canSaveCurrentAsDefault = canSaveCurrentAsDefault,
        autoExpandSessionOptions = autoExpandSessionOptions,
        summaryModelLabel = summaryModelLabel,
        summaryModelIconKey = summaryModelIconKey,
        unlisted = unlisted.filterKeys { it == "model" || it == "mode" || it in effortOptionKeys },
        summaryOtherLabels = summaryOtherLabels,
    )
}

internal fun buildCliDefaultUpdate(
    cli: ConversationCliSession,
    liveRuntime: AcpRuntimeInfo?,
    cachedCatalog: CliAgentCatalog?,
): CliDefaultDraft {
    val liveHasChoices = liveRuntime != null && liveRuntime.hasCatalogChoices
    if (liveHasChoices) {
        if (liveRuntime.configOptions.isNotEmpty()) {
            return CliDefaultDraft(
                modelId = null,
                modeId = null,
                configValues = liveRuntime.configOptions
                    .associate { it.id to it.currentValue }
                    .filterValues { it.isNotBlank() },
            )
        }
        return CliDefaultDraft(
            modelId = liveRuntime.currentModelId?.takeIf { it.isNotBlank() },
            modeId = liveRuntime.currentModeId?.takeIf { it.isNotBlank() },
            configValues = cli.configValues.filterValues { it.isNotBlank() },
        )
    }
    val cachedOptions = cachedCatalog?.configOptions.orEmpty()
    if (cachedOptions.isNotEmpty()) {
        val merged = cli.configValues.filterValues { it.isNotBlank() }.toMutableMap()
        val modelOpt = cachedOptions.firstOrNull { it.isModelOption() }
        val modeOpt = cachedOptions.firstOrNull { it.isModeOption() }
        val legacyModelId = cli.modelId?.takeIf { it.isNotBlank() }
        val legacyModeId = cli.modeId?.takeIf { it.isNotBlank() }
        if (legacyModelId != null && modelOpt != null) {
            merged[modelOpt.id] = legacyModelId
        }
        if (legacyModeId != null && modeOpt != null) {
            merged[modeOpt.id] = legacyModeId
        }
        return CliDefaultDraft(
            modelId = if (modelOpt == null) legacyModelId else null,
            modeId = if (modeOpt == null) legacyModeId else null,
            configValues = merged,
        )
    }
    return CliDefaultDraft(
        modelId = cli.modelId?.takeIf { it.isNotBlank() },
        modeId = cli.modeId?.takeIf { it.isNotBlank() },
        configValues = cli.configValues.filterValues { it.isNotBlank() },
    )
}

internal fun resolveCockpitSubtitleParts(
    remoteWorkspace: Boolean,
    workspaceId: String?,
    usesSharedWorkspace: Boolean,
    workspaceName: String?,
    cli: ConversationCliSession?,
    selectedAgent: CliAgent?,
    pureChatLabel: String,
    sharedProfileLabel: String,
    liveOrInstallLabel: String?,
): List<String> {
    if (remoteWorkspace || workspaceId == null) return emptyList()
    val hasActiveAgent = cli != null && selectedAgent != null
    if (usesSharedWorkspace) {
        val profileTag = sharedProfileLabel.takeIf { hasActiveAgent && selectedAgent.id == CliAgent.AGY }
        val statusTag = liveOrInstallLabel?.takeIf { hasActiveAgent && it.isNotBlank() }
        return listOfNotNull(pureChatLabel, profileTag, statusTag)
    }
    val statusTag = liveOrInstallLabel?.takeIf { hasActiveAgent && it.isNotBlank() }
    return listOfNotNull(workspaceName?.takeIf { it.isNotBlank() }, statusTag)
}

@Composable
fun CliTopBarButton(state: CliBarState, onClick: () -> Unit) {
    val active = state != CliBarState.OFF
    val face = LocalFinishes.current
    val shape = RoundedCornerShape(6.dp)
    val colors = MaterialTheme.colorScheme
    val plate = if (active) {
        Modifier.keySurface(
            color = if (face.control == null) face.action else colors.surfaceContainerHigh,
            shape = shape,
            pressed = true,
            surface = face.control,
        ).selectionEdge(active, shape)
    } else Modifier
    IconButton(
        onClick = onClick,
        shape = shape,
        modifier = Modifier.size(36.dp).testTag("cli_top_bar_button").semantics { selected = active },
    ) {
        Box(Modifier.size(32.dp, 30.dp).then(plate), contentAlignment = Alignment.Center) {
            val ink = when {
                !active -> face.barInk
                face.control != null -> colors.onSurface
                else -> face.actionInk
            }
            BadgedBox(
                badge = {
                    when (state) {
                        CliBarState.OFF, CliBarState.DORMANT -> Unit
                        CliBarState.RUNNING -> Badge(containerColor = if (face.control == null) ink else colors.primary)
                        CliBarState.AWAITING_APPROVAL -> Badge()
                    }
                },
            ) {
                GlyphIcon(Glyphs.Cli, stringResource(R.string.cli_title), tint = ink)
            }
        }
    }
}

/**
 * Takes the model picker's place in a CLI chat: the model the agent reports while its process
 * runs, or the pre-selected model resolved from the cached catalog when dormant, else the agent's name.
 */
@Composable
fun CliModelCapsule(
    agentName: String,
    runtime: AcpRuntimeInfo?,
    onClick: () -> Unit,
    cliSession: ConversationCliSession? = null,
    catalogSnapshot: CliCatalogSnapshot? = null,
    hostKey: String? = null,
) {
    val label = catalogSnapshot?.resolveCapsuleLabel(agentName, cliSession, runtime, hostKey)
        ?: runtime?.currentModelName
        ?: runtime?.currentModeName
        ?: agentName
    ChatModelButton(
        label = label,
        modelId = runtime?.effectiveModelId ?: cliSession?.modelId ?: cliSession?.configValues?.get("model"),
        onClick = onClick,
        modifier = Modifier.testTag("cli_model_capsule"),
    )
}

/** Compact selectable chip without M3 FilterChip's 48dp invisible vertical inflation. */
@Composable
internal fun CliChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val face = LocalFinishes.current
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(LocalDesign.current.corner)
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val amoledStrong = LocalAmoledStrong.current
    val containerColor = if (selected) face.action else colors.surfaceContainerHigh
    val contentColor = if (selected) face.actionInk else colors.onSurface

    Box(
        modifier = modifier
            .heightIn(min = 28.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .keySurface(
                color = containerColor,
                shape = shape,
                pressed = pressed,
                surface = face.control.takeIf { !selected },
            )
            .then(
                when {
                    selected -> Modifier.selectionEdge(true, shape)
                    face.control == null && !amoledStrong ->
                        Modifier.border(0.75.dp, colors.outlineVariant.copy(alpha = 0.65f), shape)
                    else -> Modifier
                }
            )
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                interactionSource = source,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = contentColor,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.5.sp,
                lineHeight = 14.sp,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun selectedSoftContainerColor(): Color {
    val face = LocalFinishes.current
    val colors = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    val amoledStrong = LocalAmoledStrong.current
    val base = if (amoledStrong) AmoledBlack else face.paper
    val tintFraction = when {
        amoledStrong -> 0.12f
        dark -> 0.16f
        else -> 0.11f
    }
    return lerp(base, colors.primary, tintFraction)
}

@Composable
private fun selectedSoftSurfaceBrush(tintBg: Color): Brush {
    val colors = MaterialTheme.colorScheme
    val dark = LocalDarkMode.current
    val amoledStrong = LocalAmoledStrong.current
    return when {
        amoledStrong -> SolidColor(tintBg)
        dark -> Brush.verticalGradient(
            0f to lerp(tintBg, Color.White, 0.06f),
            1f to lerp(tintBg, Color.Black, 0.08f),
        )
        else -> Brush.verticalGradient(
            0f to lerp(tintBg, Color.White, 0.35f),
            1f to lerp(tintBg, colors.primary, 0.06f),
        )
    }
}

@Composable
private fun selectedAccentInk(): Color {
    val colors = MaterialTheme.colorScheme
    return if (LocalAmoledStrong.current && colors.primary.luminance() < 0.45f) {
        colors.onSurface
    } else {
        colors.primary
    }
}

private fun adaptiveGreenDotColor(background: Color): Color =
    if (background.luminance() > 0.4f) Color(0xFF0A802D) else Color(0xFF6EE787)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CliSessionSheet(
    conversation: Conversation,
    assistant: Assistant,
    settings: Settings,
    workspaceId: String?,
    processState: CliProcessState?,
    onDismiss: () -> Unit,
    onSelectAgent: (String?) -> Unit,
    onExitCliToOrdinaryChat: (() -> Unit)? = null,
    onPermissionMode: (CliPermissionMode) -> Unit,
    onConfigOption: (String, String) -> Unit,
    onModel: (String) -> Unit,
    onMode: (String) -> Unit,
    onRestart: () -> Unit,
    onAssistantDefault: (Boolean) -> Unit,
    onOpenTerminal: (command: String?) -> Unit,
    onUpdateSettings: ((Settings) -> Settings) -> Unit,
    stderrTail: () -> String?,
    remoteWorkspace: Boolean = false,
    workspaceResolved: Boolean = true,
    workspace: WorkspaceEntity? = null,
    usesSharedWorkspace: Boolean = false,
    onProfileMode: (AgyProfileMode) -> Unit = {},
    onWorkspaceAgent: (String?) -> Unit = {},
    onReplaceWorkspaceAgentBody: (Boolean) -> Unit = {},
    onBuildAgyPreview: suspend () -> Pair<AgyContextPreview, AgyTranscriptTrace>? = { null },
    onLoadAgyTraceDetail: suspend (String, Int) -> AgyTranscriptStepDetail? = { _, _ -> null },
    onRunAgySelfTest: suspend () -> AgySelfTestReport = { AgySelfTestReport(0, 0, emptyList()) },
    onOpenCliSettings: () -> Unit = {},
    onProbeCatalog: (suspend (agentId: String) -> AcpRuntimeInfo)? = null,
    target: CliInput.Local? = null,
    initialMode: CliSheetMode = defaultCliSheetModeForTarget(target),
    requestId: Int = 0,
    freehandLocation: String? = null,
    generationBusy: Boolean = false,
    onFreehandCompact: (appSummary: Boolean) -> Unit = {},
    onOpenWorkspace: () -> Unit = {},
) {
    val workspaceRepository: WorkspaceRepository = koinInject()
    val agyGuardConfigStore: AgyGuardConfigStore = koinInject()
    val agyProfileStore: AgyProfileStore = koinInject()
    val catalogStore: CliCatalogStore = koinInject()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(catalogStore) {
        catalogStore.ensureLoaded()
    }

    val catalogSnapshot by catalogStore.catalogs.collectAsState()
    val agents = remember(settings.customCliAgents, settings.builtInCliEnvOverrides) { CliAgent.all(settings) }
    val effectivePrimaryId = conversation.effectivePrimaryWorkspaceId(settings)
    val isLockedEmpty = conversation.isLockedToEmptyWorkspace
    val effectiveAssistant = conversation.effectiveAssistant(settings) ?: assistant
    val boundFreehand = workspace?.mode == WorkspaceMode.FREEHAND && effectivePrimaryId?.toString() == workspace.id
    val freehandPicker = boundFreehand || conversation.cliSession?.isFreehandAgy == true
    var installed by remember(workspaceId, workspace?.shellStatus, remoteWorkspace) { mutableStateOf<Set<String>?>(null) }
    var checkFailed by remember(workspaceId) { mutableStateOf(false) }
    var hooks by remember(workspaceId) { mutableStateOf<WorkspaceRepository.AgyHookCapabilities?>(null) }
    var guardConfig by remember(workspaceId) { mutableStateOf(AgyGuardConfig()) }
    var deniedCount by remember(workspaceId) { mutableIntStateOf(0) }
    var wsMainAgents by remember(workspaceId) { mutableStateOf<List<WorkspaceAgentDescriptor>>(emptyList()) }
    var guardRefreshTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(workspaceId, workspace?.shellStatus, workspace?.toolEnablement, remoteWorkspace, workspaceResolved, usesSharedWorkspace,
        freehandPicker, agents.map { it.executable }, guardRefreshTick) {
        checkFailed = false
        if (!workspaceResolved) {
            installed = null
            hooks = null
            wsMainAgents = emptyList()
        } else if (workspaceId == null || remoteWorkspace) {
            installed = emptySet()
            hooks = null
            wsMainAgents = emptyList()
        } else if (boundFreehand) {
            installed = null
            hooks = null
            if (workspace.shellReady) {
                val executable = agents.first { it.id == CliAgent.AGY }.executable
                try {
                    val dir = workspaceRepository.localWorkspaceDir(workspaceId, createIfMissing = false)
                    if (dir != null) guardConfig = withContext(Dispatchers.IO) { agyGuardConfigStore.load(dir) }
                    val present = workspaceRepository.hasInstalledAgy(workspaceId) ||
                        executable in workspaceRepository.installedExecutables(workspaceId, listOf(executable))
                    if (present) hooks = workspaceRepository.agyHookCapabilities(workspaceId)
                    installed = if (present) setOf(executable) else emptySet()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    checkFailed = true
                }
            }
        } else {
            installed = runCatching { workspaceRepository.installedExecutables(workspaceId, agents.map { it.executable }.distinct()) }
                .getOrDefault(emptySet())
            hooks = workspaceRepository.agyHookCapabilities(workspaceId)
            val wsDir = workspaceRepository.localWorkspaceDir(workspaceId, createIfMissing = false)
            val filesDir = if (usesSharedWorkspace || freehandPicker) null else workspaceRepository.localFilesDir(workspaceId)
            if (wsDir != null) {
                guardConfig = withContext(Dispatchers.IO) { agyGuardConfigStore.load(wsDir) }
                deniedCount = withContext(Dispatchers.IO) { agyGuardConfigStore.readLogs(wsDir).size }
            }
            if (filesDir != null) {
                val scopeDir = if (conversation.workspaceCwdScoped) {
                    me.rerere.workspace.WorkspaceFilesScope.normalize(conversation.workspaceCwd)
                } else null
                wsMainAgents = withContext(Dispatchers.IO) {
                    agyProfileStore.scanWorkspaceAgents(filesDir, scopeDir).filter { it.mainAgent }
                }
            } else {
                wsMainAgents = emptyList()
            }
        }
    }

    var showLog by remember { mutableStateOf(false) }
    var showAgyGuardSheet by remember { mutableStateOf(false) }
    val cli = conversation.cliSession
    val selected = cli?.let { current -> agents.firstOrNull { it.id == current.agentId } }
    val live = processState?.takeIf { it.conversationId == conversation.id && it.agentId == cli?.agentId }
    val runtime by (live?.runtime ?: remember { MutableStateFlow(AcpRuntimeInfo()) }).collectAsState()

    var probing by remember(selected?.id, workspaceId) { mutableStateOf(false) }
    var probeError by remember(selected?.id, workspaceId) { mutableStateOf<String?>(null) }
    var savedDefaultFeedback by remember(
        selected?.id,
        cli?.modelId,
        cli?.modeId,
        cli?.configValues,
        runtime.configOptions,
        runtime.currentModelId,
        runtime.currentModeId,
    ) { mutableStateOf(false) }

    var requestedMode by remember(initialMode, target, requestId) { mutableStateOf(initialMode) }
    val effectiveMode = resolveEffectiveSheetMode(
        requestedMode = requestedMode,
        remoteWorkspace = remoteWorkspace,
        workspaceId = workspaceId,
        cli = cli,
        selectedAgent = selected,
    )

    val modelTitle = stringResource(R.string.cli_model)
    val modeTitle = stringResource(R.string.cli_mode)
    val cachedCatalog = remember(catalogSnapshot, cli, workspaceId, target) {
        if (cli?.agentId == CliAgent.AGY) catalogSnapshot.resolveForSession(cli, workspaceId)
        else selected?.let { resolveCachedCatalogForSheet(catalogSnapshot, it.id, workspaceId, target) }
    }
    val manager = koinInject<me.rerere.rikkihub.data.cli.AcpSessionManager>()
    val channel = if (live != null && cli?.agentId == CliAgent.AGY) manager.liveChannel(conversation.id)?.takeIf {
        it.isOpen && it.sessionId == cli.acpSessionId && it.runtime.value == runtime && !cli.needsHistorySeed
    } else null
    val projection = remember(cli, live, runtime, cachedCatalog, target, modelTitle, modeTitle, probeError, selected?.name) {
        if (cli != null && selected != null) {
            resolveCliSessionOptions(
                cli = cli,
                liveRuntime = live?.let { runtime },
                cachedCatalog = cachedCatalog,
                target = target,
                modelTitle = modelTitle,
                modeTitle = modeTitle,
                probeError = probeError,
                fallbackAgentName = selected.name,
            )
        } else null
    }

    var userExpandedOptions by remember(selected?.id, workspaceId) { mutableStateOf(false) }
    val sessionOptionsExpanded = projection != null && (projection.autoExpandSessionOptions || userExpandedOptions)

    val scroll = rememberScrollState()
    val dragging by scroll.interactionSource.collectIsDraggedAsState()
    val targetBringIntoView = remember(target, requestId) { BringIntoViewRequester() }
    var targetLocated by remember(target, requestId) { mutableStateOf(false) }

    val optionsVisible = cli != null && selected != null && !remoteWorkspace && workspaceId != null &&
        (effectiveMode == CliSheetMode.QUICK || sessionOptionsExpanded)
    val targetAnchorPresent = when (target) {
        CliInput.Local.MODEL, CliInput.Local.MODE, CliInput.Local.EFFORT ->
            optionsVisible && projection != null && projection.groups.isNotEmpty()
        CliInput.Local.STATUS, CliInput.Local.RESTART ->
            effectiveMode == CliSheetMode.FULL && cli != null && selected != null && !remoteWorkspace && workspaceId != null
        CliInput.Local.LOGIN, null -> false
    }
    val targetAnchorKey = when {
        !targetAnchorPresent -> null
        target == CliInput.Local.STATUS -> "status"
        target == CliInput.Local.RESTART -> "restart"
        projection?.missingTarget == true -> "missing:${target?.name}"
        else -> "group:${projection?.groups?.firstOrNull { it.matchesTarget }?.id}"
    }
    LaunchedEffect(dragging) {
        if (dragging) targetLocated = true
    }
    LaunchedEffect(showLog) {
        if (showLog) {
            withFrameNanos { }
            scroll.animateScrollTo(scroll.maxValue)
        }
    }
    LaunchedEffect(target, requestId, effectiveMode, targetAnchorPresent, targetAnchorKey) {
        if (target == null || targetLocated || dragging || !targetAnchorPresent) return@LaunchedEffect
        withFrameNanos { }
        if (!dragging && !targetLocated) {
            targetBringIntoView.bringIntoView()
            targetLocated = true
        }
    }

    fun triggerProbe() {
        val agent = selected ?: return
        val probe = onProbeCatalog ?: return
        if (probing || workspaceId == null) return
        scope.launch {
            probing = true
            probeError = null
            try {
                val probed = probe(agent.id)
                val hasNonEmptyOptions = probed.hasCatalogChoices &&
                    !(probed.configOptions.isNotEmpty() && probed.configOptions.all { it.options.isEmpty() })
                if (!hasNonEmptyOptions) {
                    probeError = context.getString(R.string.cli_probe_no_options)
                } else if (effectiveMode == CliSheetMode.FULL) {
                    userExpandedOptions = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                probeError = e.message?.ifBlank { null } ?: e.toString()
            } finally {
                probing = false
            }
        }
    }

    fun saveCurrentAsDefault() {
        val currentCli = cli ?: return
        val currentSelected = selected ?: return
        val draft = buildCliDefaultUpdate(
            cli = currentCli,
            liveRuntime = live?.let { runtime },
            cachedCatalog = cachedCatalog,
        )
        onUpdateSettings { latest ->
            latest.copy(
                cliAgentDefaults = upsertCliAgentDefault(latest.cliAgentDefaults, currentSelected.id) {
                    it.copy(
                        modelId = draft.modelId,
                        modeId = draft.modeId,
                        configValues = draft.configValues,
                    )
                },
            )
        }
        savedDefaultFeedback = true
    }

    val face = LocalFinishes.current
    val colors = MaterialTheme.colorScheme
    val pureChatLabel = stringResource(R.string.cli_pure_chat_short)
    val sharedProfileLabel = stringResource(
        if (cli?.profileMode == AgyProfileMode.RAW_AGY) R.string.cli_agy_mode_raw else R.string.cli_agy_mode_native_short,
    )

    val liveOrInstallLabel: String? = selected?.let { agent ->
        when {
            live != null && live.busy -> stringResource(R.string.cli_state_running)
            live != null -> stringResource(R.string.cli_state_idle)
            checkFailed -> stringResource(R.string.freehand_check_failed)
            installed == null -> stringResource(R.string.cli_status_checking)
            agent.executable in installed.orEmpty() -> stringResource(R.string.cli_state_stopped)
            else -> stringResource(R.string.cli_status_missing)
        }
    }
    val headerDotColor: Color? = selected?.let { agent ->
        when {
            live != null && live.busy -> colors.primary
            live != null -> adaptiveGreenDotColor(face.paper)
            installed == null -> colors.outline.copy(alpha = 0.5f)
            agent.executable in installed.orEmpty() -> colors.outline
            else -> colors.error
        }
    }

    val liveHasNonEmptyGroups = projection != null && !projection.isCached && projection.groups.isNotEmpty()
    val showHeaderRefresh = cli != null && selected != null && !remoteWorkspace && workspaceId != null &&
        onProbeCatalog != null && projection != null && projection.groups.isNotEmpty() &&
        (!liveHasNonEmptyGroups || projection.missingTarget)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // 在抽屉外预留顶部安全区，避免内容下拉时内边距随位移变化，反复重算展开位置。
        modifier = Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            .semantics { testTagsAsResourceId = true },
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(if (effectiveMode == CliSheetMode.QUICK) "cli_sheet_quick" else "cli_sheet_full")
                    .verticalScroll(scroll)
                    .animateContentSize(animationSpec = tween(160))
                    .padding(horizontal = AppSpacing.sm)
                    .padding(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            ) {
                if (effectiveMode == CliSheetMode.QUICK && cli != null && selected != null && projection != null) {
                    val quickSubtitle = listOfNotNull(
                        if (usesSharedWorkspace) pureChatLabel else freehandLocation ?: workspace?.name?.takeIf { it.isNotBlank() },
                        liveOrInstallLabel,
                    ).joinToString(" · ")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = selected.name,
                                style = MaterialTheme.typography.compactSheetTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (quickSubtitle.isNotEmpty()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    if (headerDotColor != null) {
                                        Box(
                                            Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(headerDotColor),
                                        )
                                    }
                                    Text(
                                        text = quickSubtitle,
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                                        color = colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (showHeaderRefresh) {
                                RefreshOptionsIconButton(
                                    probing = probing,
                                    onClick = ::triggerProbe,
                                )
                            }
                            CliCompactIconButton(
                                contentDescription = stringResource(R.string.cli_open_full_settings),
                                onClick = {
                                    requestedMode = CliSheetMode.FULL
                                    targetLocated = true
                                    scope.launch { scroll.scrollTo(0) }
                                },
                                modifier = Modifier.testTag("cli_open_full_cockpit"),
                            ) {
                                AppIcon(
                                    HugeIcons.Settings02,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = colors.onSurface,
                                )
                            }
                        }
                    }

                    CardGroup {
                        formItem {
                            CliSessionOptionsContent(
                                projection = projection,
                                channel = channel,
                                target = target,
                                probeError = probeError,
                                probing = probing,
                                canProbe = workspaceId != null && onProbeCatalog != null,
                                onProbe = ::triggerProbe,
                                onConfigOption = onConfigOption,
                                onModel = onModel,
                                onMode = onMode,
                                targetBringIntoView = targetBringIntoView,
                            )
                            if (projection.canSaveCurrentAsDefault) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    SaveDefaultButton(
                                        saved = savedDefaultFeedback,
                                        onClick = ::saveCurrentAsDefault,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    val subtitleParts = if (freehandLocation != null) {
                        listOfNotNull(freehandLocation, liveOrInstallLabel.takeIf { live != null && !remoteWorkspace })
                    } else resolveCockpitSubtitleParts(
                        remoteWorkspace = remoteWorkspace,
                        workspaceId = workspaceId,
                        usesSharedWorkspace = usesSharedWorkspace,
                        workspaceName = workspace?.name,
                        cli = cli,
                        selectedAgent = selected,
                        pureChatLabel = pureChatLabel,
                        sharedProfileLabel = sharedProfileLabel,
                        liveOrInstallLabel = liveOrInstallLabel,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.cli_title),
                                style = MaterialTheme.typography.compactSheetTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (subtitleParts.isNotEmpty()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    if (headerDotColor != null) {
                                        Box(
                                            Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(headerDotColor),
                                        )
                                    }
                                    Text(
                                        text = subtitleParts.joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                                        color = colors.onSurfaceVariant,
                                        maxLines = if (freehandPicker) Int.MAX_VALUE else 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (showHeaderRefresh) {
                            RefreshOptionsIconButton(
                                probing = probing,
                                onClick = ::triggerProbe,
                            )
                        }
                    }

                    val effectiveAgyMode = cli?.takeIf { it.agentId == CliAgent.AGY }?.let {
                        agyProfileStore.resolveEffectiveMode(it, guardConfig, it.usesSharedWorkspace)
                    }
                    val busy = generationBusy || live?.busy == true
                    if (freehandPicker || effectivePrimaryId == null && workspaceId == null) {
                        val agy = agents.first { it.id == CliAgent.AGY }
                        val reason = when {
                            isLockedEmpty -> R.string.cli_error_workspace_locked_empty
                            remoteWorkspace -> R.string.freehand_ssh_agy
                            effectivePrimaryId == null -> R.string.freehand_bind_phone
                            !workspaceResolved -> R.string.cli_status_checking
                            !boundFreehand -> R.string.freehand_changed
                            !workspace.shellReady -> R.string.freehand_linux_needed
                            checkFailed -> R.string.freehand_check_failed
                            installed == null -> R.string.cli_status_checking
                            agy.executable !in installed.orEmpty() -> R.string.freehand_agy_missing
                            !guardConfig.enabled -> R.string.freehand_check_off
                            else -> null
                        }
                        FreehandPicker(
                            conversation = conversation,
                            currentName = selected?.name,
                            mode = effectiveAgyMode,
                            sameWorkspace = cli?.freehandWorkspaceId == workspace?.id,
                            busy = busy,
                            reason = reason,
                            onSelect = onSelectAgent,
                            onExit = onExitCliToOrdinaryChat,
                        )
                        when (reason) {
                            null, R.string.cli_status_checking, R.string.freehand_bind_phone, R.string.cli_error_workspace_locked_empty -> Unit
                            R.string.freehand_check_failed -> TextButton(onClick = { guardRefreshTick++ }) {
                                Text(stringResource(R.string.cli_agy_refresh))
                            }
                            R.string.freehand_check_off -> TextButton(onClick = { showAgyGuardSheet = true }) {
                                Text(stringResource(R.string.cli_agy_guard_entry))
                            }
                            R.string.freehand_agy_missing -> TextButton(
                                enabled = !busy, onClick = { onOpenTerminal(agy.installCommand) },
                            ) { Text(stringResource(R.string.cli_terminal_install)) }
                            else -> TextButton(onClick = onOpenWorkspace) { Text(stringResource(R.string.cli_open_workspace)) }
                        }
                        if (reason != null || cli == null) return@Column
                        if (cli.isFreehandAgy && !cli.belongsToFreehandWorkspace(effectiveAssistant, workspace)) return@Column
                    } else {
                        if (effectivePrimaryId == null && !isLockedEmpty) {
                            Text(stringResource(R.string.freehand_bind_phone), style = MaterialTheme.typography.bodySmall)
                        }
                        if (remoteWorkspace) {
                            CliErrorBanner(
                                message = stringResource(R.string.cli_error_remote_workspace),
                                showExitButton = cli != null,
                                onExit = {
                                    if (onExitCliToOrdinaryChat != null) onExitCliToOrdinaryChat()
                                    else onSelectAgent(null)
                                },
                            )
                            return@Column
                        }

                        if (workspaceId == null) {
                            CliErrorBanner(
                                message = stringResource(
                                    if (isLockedEmpty) R.string.cli_error_workspace_locked_empty
                                    else R.string.cli_error_no_workspace
                                ),
                                showExitButton = cli != null,
                                onExit = {
                                    if (conversation.messageNodes.isNotEmpty() && onExitCliToOrdinaryChat != null) {
                                        onExitCliToOrdinaryChat()
                                    } else {
                                        onSelectAgent(null)
                                    }
                                },
                            )
                        }

                        val hasHistory = conversation.messageNodes.isNotEmpty()
                        if (hasHistory) {
                            Text(
                                text = stringResource(R.string.cli_new_chat_hint),
                                style = MaterialTheme.typography.labelSmall.copy(lineHeight = 14.sp),
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        }

                        CliEnginePicker(
                            agents = agents,
                            cli = cli,
                            selected = selected,
                            installed = installed,
                            live = live,
                            workspaceId = workspaceId,
                            hasHistory = hasHistory,
                            onSelectAgent = onSelectAgent,
                        )
                    }

                    if (cli != null && selected == null) {
                        CliErrorBanner(
                            message = stringResource(R.string.cli_error_agent_missing),
                            showExitButton = false,
                            onExit = {},
                        )
                    }

                    if (cli != null && selected != null && projection != null) {
                        if (target == CliInput.Local.STATUS) {
                            val model = catalogSnapshot.resolveModelLabel(cli, runtime, workspaceId)
                            val stateRes = when {
                                live == null -> R.string.cli_state_stopped
                                live.busy -> R.string.cli_state_running
                                else -> R.string.cli_state_idle
                            }
                            val commands = if (runtime.commandsReady) {
                                stringResource(R.string.cli_commands_count, runtime.commands.size)
                            } else stringResource(R.string.cli_commands_waiting)
                            val statusText = listOfNotNull(
                                selected.name,
                                live?.agent?.version?.takeIf(String::isNotBlank),
                                model,
                                runtime.currentModeName,
                                stringResource(stateRes),
                                commands,
                            ).joinToString(" · ")
                            CardGroup(
                                modifier = Modifier.bringIntoViewRequester(targetBringIntoView),
                            ) {
                                formItem {
                                    Text(
                                        text = statusText,
                                        modifier = Modifier.testTag("cli_command_status"),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }

                        // CardGroup 1: Current session options
                        CardGroup(
                            title = { Text(stringResource(R.string.cli_session_settings)) },
                        ) {
                            if (!projection.autoExpandSessionOptions) {
                                item(
                                    onClick = { userExpandedOptions = !userExpandedOptions },
                                    modifier = Modifier.testTag("cli_session_summary_row"),
                                    leadingContent = {
                                        val cliProvider = me.rerere.rikkihub.ui.context.LocalSettings.current.providers
                                            .filterIsInstance<me.rerere.ai.provider.ProviderSetting.AntigravityCli>()
                                            .firstOrNull()
                                        val summaryModel = projection.summaryModelIconKey?.let { key ->
                                            cliProvider?.models?.firstOrNull { it.modelId == key || it.displayName == key }
                                        }
                                        ComposerModelIcon(
                                            name = projection.summaryModelIconKey,
                                            modifier = Modifier
                                                .size(20.dp)
                                                .clearAndSetSemantics {},
                                            avatar = summaryModel?.avatar,
                                            providerAvatar = cliProvider?.avatar,
                                        )
                                    },
                                    supportingContent = projection.summaryOtherLabels
                                        .takeIf { it.isNotEmpty() }
                                        ?.let { labels ->
                                            {
                                                Text(
                                                    text = labels.joinToString(" · "),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        },
                                    trailingContent = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = stringResource(
                                                    if (sessionOptionsExpanded) R.string.code_block_collapse
                                                    else R.string.code_block_expand,
                                                ),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = colors.onSurfaceVariant,
                                            )
                                            GlyphIcon(
                                                if (sessionOptionsExpanded) Glyphs.Collapse else Glyphs.Expand,
                                                contentDescription = null,
                                                size = 15.dp,
                                                tint = colors.onSurfaceVariant,
                                            )
                                        }
                                    },
                                ) {
                                    Text(
                                        text = projection.summaryModelLabel ?: selected.name,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (sessionOptionsExpanded) {
                                formItem {
                                    CliSessionOptionsContent(
                                        projection = projection,
                                        channel = channel,
                                        target = target,
                                        probeError = probeError,
                                        probing = probing,
                                        canProbe = workspaceId != null && onProbeCatalog != null,
                                        onProbe = ::triggerProbe,
                                        onConfigOption = onConfigOption,
                                        onModel = onModel,
                                        onMode = onMode,
                                        targetBringIntoView = targetBringIntoView,
                                    )
                                    if (projection.canSaveCurrentAsDefault) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End,
                                        ) {
                                            SaveDefaultButton(
                                                saved = savedDefaultFeedback,
                                                onClick = ::saveCurrentAsDefault,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // CardGroup 2: Runtime & safety
                        CardGroup(
                            title = { Text(stringResource(R.string.cli_section_runtime_safety)) },
                        ) {
                            if (cli.isFreehandAgy && workspace != null) {
                                val required = resolveFreehandBashApproval(workspace.toolApprovalOverrides())
                                switchItem(
                                    checked = cli.commandNeedsApproval(workspace),
                                    enabled = !required && !busy,
                                    onCheckedChange = { onPermissionMode(if (it) CliPermissionMode.ASK else CliPermissionMode.AUTO) },
                                    supportingContent = if (required) ({ Text(stringResource(R.string.freehand_workspace_requires)) }) else null,
                                ) { Text(stringResource(R.string.freehand_ask)) }
                                item(
                                    onClick = { showAgyGuardSheet = true },
                                    modifier = Modifier.testTag("cli_agy_open_guard"),
                                ) { Text(stringResource(R.string.cli_agy_tab_preview)) }
                            } else {
                                formItem {
                                    CliPermissionSelector(
                                        mode = cli.permissionMode,
                                        onSelect = onPermissionMode,
                                    )
                                }
                            }

                            if (effectiveAgyMode != null && workspaceId != null && !freehandPicker) {
                                formItem(
                                    headlineContent = { Text(stringResource(R.string.cli_agy_profile_mode)) },
                                ) {
                                    CliAgyModeSelector(
                                        effectiveMode = effectiveAgyMode,
                                        workspaceAgentsAvailable = wsMainAgents.isNotEmpty(),
                                        onSelectMode = { mode ->
                                            onProfileMode(mode)
                                            if (mode == AgyProfileMode.WORKSPACE_AGENT && cli.workspaceAgentName.isNullOrBlank()) {
                                                wsMainAgents.firstOrNull()?.name?.let(onWorkspaceAgent)
                                            }
                                        },
                                    )
                                }
                                if (effectiveAgyMode == AgyProfileMode.WORKSPACE_AGENT) {
                                    if (wsMainAgents.isEmpty()) {
                                        formItem {
                                            Text(
                                                text = stringResource(R.string.cli_agy_workspace_agent_none),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.onSurfaceVariant,
                                            )
                                        }
                                    } else {
                                        val singleAgent = wsMainAgents.singleOrNull()
                                        val singleMatchesCurrent = singleAgent != null && (
                                            cli.workspaceAgentName.isNullOrBlank() ||
                                                cli.workspaceAgentName.equals(singleAgent.name, ignoreCase = true)
                                            )
                                        if (singleMatchesCurrent) {
                                            item(
                                                trailingContent = { CardGroupValue(singleAgent.name) },
                                            ) {
                                                Text(stringResource(R.string.cli_agy_workspace_agent))
                                            }
                                        } else {
                                            formItem(
                                                headlineContent = { Text(stringResource(R.string.cli_agy_workspace_agent)) },
                                            ) {
                                                val selectedWsName = cli.workspaceAgentName ?: wsMainAgents.firstOrNull()?.name
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    verticalArrangement = Arrangement.spacedBy(5.dp),
                                                ) {
                                                    wsMainAgents.forEach { desc ->
                                                        CliChoiceChip(
                                                            label = desc.name,
                                                            selected = desc.name.equals(selectedWsName, ignoreCase = true),
                                                            onClick = { onWorkspaceAgent(desc.name) },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        switchItem(
                                            checked = cli.replaceWorkspaceAgentBody,
                                            onCheckedChange = onReplaceWorkspaceAgentBody,
                                            supportingContent = {
                                                Text(stringResource(R.string.cli_agy_replace_body_desc))
                                            },
                                        ) {
                                            Text(stringResource(R.string.cli_agy_replace_body))
                                        }
                                    }
                                }

                                item(
                                    onClick = { showAgyGuardSheet = true },
                                    modifier = Modifier.testTag("cli_agy_open_guard"),
                                    trailingContent = {
                                        val statusBadge = when {
                                            guardConfig.enabled && hooks?.fileOnly == true -> stringResource(R.string.cli_guard_limited)
                                            guardConfig.enabled -> stringResource(R.string.cli_agy_guard_status_enabled, deniedCount)
                                            else -> stringResource(R.string.cli_agy_guard_status_disabled)
                                        }
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = statusBadge,
                                                color = colors.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            GlyphIcon(
                                                Glyphs.Forward,
                                                contentDescription = null,
                                                size = 16.dp,
                                                tint = colors.onSurfaceVariant,
                                            )
                                        }
                                    },
                                ) {
                                    Text(stringResource(R.string.cli_agy_guard_entry))
                                }
                            }
                        }

                        if (effectiveAgyMode == AgyProfileMode.FREEHAND) {
                            FreehandAgyContext(
                                busy = busy,
                                onCompact = if (cli.canCompactFreehand(runtime)) ({ onFreehandCompact(false) }) else null,
                                onSummary = { onFreehandCompact(true) },
                            )
                        }

                        // CardGroup 3: Session control
                        CardGroup(
                            title = { Text(stringResource(R.string.cli_section_session_control)) },
                        ) {
                            if (cli.isFreehandAgy) {
                                val initial = resolveInitialCliSession(
                                    override = null,
                                    assistant = assistant,
                                    workspace = workspace,
                                    agyDefaultProfileMode = guardConfig.defaultMode,
                                )
                                switchItem(
                                    checked = initial?.isFreehandAgy == true,
                                    onCheckedChange = onAssistantDefault,
                                    supportingContent = {
                                        Text(stringResource(if (cli.permissionMode == CliPermissionMode.AUTO)
                                            R.string.freehand_default_auto else R.string.freehand_default_hint))
                                    },
                                ) { Text(stringResource(R.string.freehand_default)) }
                            } else if (!freehandPicker) {
                                switchItem(
                                    checked = assistant.defaultCliAgentId == cli.agentId,
                                    onCheckedChange = onAssistantDefault,
                                ) { Text(stringResource(R.string.cli_default_for_assistant)) }
                            }
                            item(
                                modifier = if (target == CliInput.Local.RESTART) {
                                    Modifier.bringIntoViewRequester(targetBringIntoView)
                                } else Modifier,
                                supportingContent = {
                                    Text(stringResource(if (settings.cliHistoryPrompt.enabled) {
                                        R.string.cli_restart_desc
                                    } else R.string.cli_restart_no_history))
                                },
                                trailingContent = {
                                    CliCompactToolButton(
                                        label = stringResource(R.string.cli_restart_action),
                                        onClick = onRestart,
                                        modifier = Modifier.testTag("cli_restart"),
                                        contentDescription = stringResource(R.string.cli_restart),
                                    )
                                },
                            ) {
                                Text(stringResource(R.string.cli_restart))
                            }
                        }
                    }

                    // Bottom toolbar
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val toolbarLabelStyle = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.5.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        if (workspaceId != null) {
                            val missingWithInstaller = selected != null &&
                                installed != null &&
                                selected.executable !in installed.orEmpty() &&
                                selected.installCommand.isNotBlank()
                            val terminalCmd = if (missingWithInstaller) {
                                selected.installCommand
                            } else {
                                selected?.loginCommand
                            }
                            if (missingWithInstaller) {
                                CliCompactToolButton(
                                    label = stringResource(R.string.cli_terminal_install),
                                    onClick = { onOpenTerminal(terminalCmd) },
                                    emphasized = true,
                                    minHeight = 32.dp,
                                    horizontalPadding = 10.dp,
                                    leadingIcon = {
                                        AppIcon(
                                            HugeIcons.CommandLine,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp),
                                            tint = selectedAccentInk(),
                                        )
                                    },
                                )
                            } else {
                                AssistChip(
                                    onClick = { onOpenTerminal(terminalCmd) },
                                    leadingIcon = {
                                        AppIcon(
                                            HugeIcons.CommandLine,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp),
                                        )
                                    },
                                    label = {
                                        Text(
                                            text = stringResource(R.string.cli_terminal_short),
                                            style = toolbarLabelStyle,
                                            maxLines = 1,
                                        )
                                    },
                                )
                            }
                        }

                        AssistChip(
                            onClick = onOpenCliSettings,
                            modifier = Modifier.testTag("cli_manage"),
                            leadingIcon = {
                                GlyphIcon(Glyphs.Manage, contentDescription = null, size = 14.dp)
                            },
                            label = {
                                Text(
                                    text = stringResource(R.string.cli_manage),
                                    style = toolbarLabelStyle,
                                    maxLines = 1,
                                )
                            },
                        )

                        if (live != null) {
                            if (showLog) {
                                CliCompactToolButton(
                                    label = stringResource(R.string.cli_stderr),
                                    onClick = { showLog = false },
                                    emphasized = true,
                                    minHeight = 32.dp,
                                    horizontalPadding = 10.dp,
                                    modifier = Modifier.testTag("cli_stderr_toggle"),
                                    leadingIcon = {
                                        AppIcon(
                                            HugeIcons.Code,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp),
                                            tint = selectedAccentInk(),
                                        )
                                    },
                                )
                            } else {
                                AssistChip(
                                    onClick = { showLog = true },
                                    modifier = Modifier.testTag("cli_stderr_toggle"),
                                    leadingIcon = {
                                        AppIcon(
                                            HugeIcons.Code,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp),
                                        )
                                    },
                                    label = {
                                        Text(
                                            text = stringResource(R.string.cli_stderr),
                                            style = toolbarLabelStyle,
                                            maxLines = 1,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    if (showLog && live != null) {
                        CliStderrLogCard(
                            rawLog = stderrTail()?.takeLast(4_000)?.ifBlank { null },
                        )
                    }
                }
            }
        }
    }

    if (showAgyGuardSheet && workspaceId != null && !remoteWorkspace) {
        val activeFilesScope = if (!usesSharedWorkspace && conversation.workspaceCwdScoped) {
            me.rerere.workspace.WorkspaceFilesScope.normalize(conversation.workspaceCwd)
        } else null
        AgyGuardSheet(
            freehand = cli?.isFreehandAgy == true && guardConfig.enabled,
            conversationId = conversation.id,
            workspaceId = workspaceId,
            workspace = workspace,
            assistant = assistant,
            usesSharedWorkspace = usesSharedWorkspace,
            filesScope = activeFilesScope,
            hooks = hooks,
            onDismiss = {
                showAgyGuardSheet = false
                guardRefreshTick++
            },
            onOpenTerminal = { cmd ->
                showAgyGuardSheet = false
                onOpenTerminal(cmd)
            },
            onBuildPreview = onBuildAgyPreview,
            onLoadStepDetail = onLoadAgyTraceDetail,
            onRunSelfTest = onRunAgySelfTest,
        )
    }
}

@Composable
private fun FreehandPicker(
    conversation: Conversation,
    currentName: String?,
    mode: AgyProfileMode?,
    sameWorkspace: Boolean,
    busy: Boolean,
    reason: Int?,
    onSelect: (String?) -> Unit,
    onExit: (() -> Unit)?,
) {
    val cli = conversation.cliSession
    val history = conversation.messageNodes.isNotEmpty()
    val selected = cli?.isFreehandAgy == true && sameWorkspace
    val colors = MaterialTheme.colorScheme
    if (cli != null && !selected) {
        val identity = when (mode) {
            AgyProfileMode.RAW_AGY -> stringResource(R.string.freehand_agy_original)
            AgyProfileMode.NATIVE_ALIGNED -> stringResource(R.string.freehand_agy_aligned)
            AgyProfileMode.WORKSPACE_AGENT -> stringResource(R.string.cli_agy_mode_workspace)
            AgyProfileMode.FREEHAND -> "Antigravity · Freehand"
            null -> currentName ?: cli.agentId
        }
        Text(stringResource(R.string.freehand_current, identity), style = MaterialTheme.typography.labelLarge)
    }
    for (agent in listOf(null, CliAgent.AGY)) {
        val ordinary = agent == null
        val checked = if (ordinary) cli == null else selected
        val enabled = !busy && (ordinary || reason == null)
        val title = if (ordinary) {
            stringResource(if (history && !checked) R.string.freehand_new_ordinary else R.string.freehand_ordinary)
        } else "Antigravity"
        val detail = when {
            ordinary -> R.string.freehand_app_model
            reason != null -> reason
            history && !checked -> R.string.freehand_new_agy
            else -> R.string.freehand_agy_context
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag(if (ordinary) "cli_agent_off" else "cli_agent_agy")
                .selectable(checked, enabled = enabled, role = Role.RadioButton) { if (!checked) onSelect(agent) }
                .padding(horizontal = 4.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = checked, onClick = null, enabled = enabled)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(stringResource(detail), style = MaterialTheme.typography.bodySmall,
                    color = if (!ordinary && reason != null) colors.error else colors.onSurfaceVariant)
            }
        }
    }
    if (busy || history) {
        Text(stringResource(if (busy) R.string.cli_choice_busy else R.string.freehand_new_hint),
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
    if (history && cli != null && onExit != null) {
        TextButton(onClick = onExit, enabled = !busy, modifier = Modifier.testTag("cli_exit_ordinary_chat")) {
            Text(stringResource(R.string.freehand_exit_here))
        }
    }
}

@Composable
private fun CliErrorBanner(
    message: String,
    showExitButton: Boolean,
    onExit: () -> Unit,
) {
    val shape = RoundedCornerShape(LocalDesign.current.corner)
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .amoledOutline(shape),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 16.sp),
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            if (showExitButton) {
                Button(
                    onClick = onExit,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier
                        .heightIn(min = 28.dp)
                        .testTag("cli_exit_ordinary_chat"),
                    shape = shape,
                ) {
                    Text(
                        stringResource(R.string.cli_exit_ordinary_chat),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun SaveDefaultButton(
    saved: Boolean,
    onClick: () -> Unit,
) {
    val accentInk = selectedAccentInk()
    CliCompactToolButton(
        label = stringResource(if (saved) R.string.cli_saved_as_default else R.string.cli_save_as_default),
        onClick = onClick,
        emphasized = saved,
        modifier = Modifier.testTag("cli_save_as_default"),
        leadingIcon = if (saved) {
            {
                AppIcon(
                    HugeIcons.Tick02,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = accentInk,
                )
            }
        } else null,
    )
}

@Composable
private fun RefreshOptionsIconButton(
    probing: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(if (probing) R.string.cli_loading_options else R.string.cli_refresh_options)
    CliCompactIconButton(
        contentDescription = description,
        enabled = !probing,
        onClick = onClick,
        modifier = Modifier.testTag("cli_sheet_probe_options"),
    ) {
        if (probing) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 1.6.dp,
            )
        } else {
            GlyphIcon(
                Glyphs.Retry,
                contentDescription = null,
                size = 16.dp,
                tint = colors.onSurface,
            )
        }
    }
}

@Composable
private fun CliCompactIconButton(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val face = LocalFinishes.current
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(LocalDesign.current.corner)
    val amoledStrong = LocalAmoledStrong.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()

    val surfaceModifier = when {
        face.control != null -> Modifier.keySurface(
            color = colors.surfaceContainerHigh,
            shape = shape,
            pressed = pressed,
            surface = face.control,
        )
        amoledStrong -> Modifier
            .clip(shape)
            .background(AmoledBlack)
            .amoledOutline(shape)
        else -> Modifier
            .clip(shape)
            .background(colors.surfaceContainerHigh)
            .border(0.75.dp, colors.outlineVariant.copy(alpha = 0.65f), shape)
    }

    Box(
        modifier = modifier
            .size(30.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .then(surfaceModifier)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = source,
                onClick = onClick,
            )
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun CliCompactToolButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    emphasized: Boolean = false,
    minHeight: Dp = 28.dp,
    horizontalPadding: Dp = 8.dp,
    contentDescription: String? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    val face = LocalFinishes.current
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(LocalDesign.current.corner)
    val amoledStrong = LocalAmoledStrong.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val tintBg = selectedSoftContainerColor()
    val tintBrush = selectedSoftSurfaceBrush(tintBg)

    val dark = LocalDarkMode.current
    val emphasizedBorder = colors.primary.copy(alpha = if (dark && face.control != null) 0.85f else 1f)
    val surfaceModifier = when {
        emphasized && face.control != null -> Modifier
            .keySurface(color = tintBg, shape = shape, pressed = pressed, surface = tintBrush)
            .border(1.2.dp, emphasizedBorder, shape)
        emphasized -> Modifier
            .clip(shape)
            .background(tintBg)
            .border(1.2.dp, colors.primary, shape)
        face.control != null -> Modifier.keySurface(
            color = colors.surfaceContainerHigh,
            shape = shape,
            pressed = pressed,
            surface = face.control,
        )
        amoledStrong -> Modifier
            .clip(shape)
            .background(AmoledBlack)
            .amoledOutline(shape)
        else -> Modifier
            .clip(shape)
            .background(colors.surfaceContainerHigh)
            .border(0.75.dp, colors.outlineVariant.copy(alpha = 0.65f), shape)
    }

    Row(
        modifier = modifier
            .heightIn(min = minHeight)
            .alpha(if (enabled) 1f else 0.45f)
            .then(surfaceModifier)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = source,
                onClick = onClick,
            )
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else Modifier
            )
            .padding(horizontal = horizontalPadding, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        leadingIcon?.invoke()
        Text(
            text = label,
            color = colors.onSurface,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.5.sp,
                lineHeight = 14.sp,
                fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CliSessionOptionsContent(
    channel: me.rerere.rikkihub.data.cli.AcpSession.Channel?,
    projection: CliSessionOptionsProjection,
    target: CliInput.Local?,
    probeError: String?,
    probing: Boolean,
    canProbe: Boolean,
    onProbe: () -> Unit,
    onConfigOption: (String, String) -> Unit,
    onModel: (String) -> Unit,
    onMode: (String) -> Unit,
    targetBringIntoView: BringIntoViewRequester,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (projection.missingTarget && projection.groups.isNotEmpty() && target != null) {
            Text(
                text = stringResource(R.string.cli_option_missing, target.command),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .bringIntoViewRequester(targetBringIntoView),
            )
        }
        if (!probeError.isNullOrBlank()) {
            Text(
                text = probeError,
                style = MaterialTheme.typography.labelSmall,
                color = colors.error,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        projection.unlisted.forEach { (key, saved) ->
            val title = when (key) {
                "model" -> stringResource(R.string.cli_model)
                "mode" -> stringResource(R.string.cli_mode)
                in effortOptionKeys -> stringResource(R.string.cli_effort)
                else -> key
            }
            val applied = channel != null && !channel.isChoiceUnconfirmed(key) && when (key) {
                "model" -> channel.runtime.value.matchesModel(saved)
                "mode" -> channel.runtime.value.currentModeId == saved
                else -> channel.runtime.value.configOptions.any { it.id == key && it.currentValue == saved }
            }
            val state = stringResource(if (applied) R.string.cli_choice_effective else R.string.cli_choice_pending)
            Text("$title · $saved · $state", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        }
        if (projection.groups.isNotEmpty()) {
            if (projection.isCached) {
                Text(
                    text = stringResource(R.string.cli_choice_cached),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
            projection.groups.forEach { group ->
                val anchorModifier = if (group.matchesTarget && !projection.missingTarget) {
                    Modifier.bringIntoViewRequester(targetBringIntoView)
                } else Modifier
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(anchorModifier),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val selected = group.selectedId
                    val applied = selected != null && channel != null && !channel.isChoiceUnconfirmed(group.id) &&
                        when {
                            group.isModelGroup -> channel.runtime.value.matchesModel(selected)
                            group.kind == CliOptionKind.LEGACY_MODE -> channel.runtime.value.currentModeId == selected
                            else -> channel.runtime.value.configOptions.any { it.id == group.id && it.currentValue == selected }
                        }
                    val state = when {
                        applied -> R.string.cli_choice_effective
                        group.saved && projection.isCached -> R.string.cli_choice_selected
                        group.saved -> R.string.cli_choice_pending
                        else -> null
                    }
                    Text(
                        text = if (state != null) "${group.title} · ${stringResource(state)}" else group.title,
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                    val onPick: (String) -> Unit = { choiceId ->
                        when (group.kind) {
                            CliOptionKind.CONFIG_OPTION -> onConfigOption(group.id, choiceId)
                            CliOptionKind.LEGACY_MODEL -> onModel(choiceId)
                            CliOptionKind.LEGACY_MODE -> onMode(choiceId)
                        }
                    }
                    if (group.isModelGroup) {
                        CliModelGrid(
                            choices = group.choices,
                            selectedId = group.selectedId,
                            onSelect = onPick,
                        )
                    } else {
                        CliShortOptionGroup(
                            choices = group.choices,
                            selectedId = group.selectedId,
                            onSelect = onPick,
                        )
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.cli_options_empty_cache_hint),
                    style = MaterialTheme.typography.labelSmall.copy(lineHeight = 15.sp),
                    color = colors.onSurfaceVariant,
                )
                if (canProbe) {
                    Button(
                        onClick = onProbe,
                        enabled = !probing,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier
                            .heightIn(min = 32.dp)
                            .testTag("cli_sheet_probe_options"),
                        shape = RoundedCornerShape(LocalDesign.current.corner),
                    ) {
                        if (probing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(13.dp),
                                strokeWidth = 1.6.dp,
                                color = LocalFinishes.current.actionInk,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.cli_loading_options),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.cli_load_options),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CliModelGrid(
    choices: List<CliOptionChoice>,
    selectedId: String?,
    onSelect: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (choices.size == 1) {
            val single = choices.first()
            CliModelCell(
                choice = single,
                selected = single.id == selectedId,
                onClick = { onSelect(single.id) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            choices.chunked(2).forEach { row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    row.forEach { choice ->
                        CliModelCell(
                            choice = choice,
                            selected = choice.id == selectedId,
                            onClick = { onSelect(choice.id) },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                    if (row.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun CliModelCell(
    choice: CliOptionChoice,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val face = LocalFinishes.current
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(LocalDesign.current.corner)
    val amoledStrong = LocalAmoledStrong.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val tintBg = selectedSoftContainerColor()
    val tintBrush = selectedSoftSurfaceBrush(tintBg)
    val checkTint = selectedAccentInk()

    val dark = LocalDarkMode.current
    val selectedBorder = colors.primary.copy(alpha = if (dark && face.control != null) 0.85f else 1f)
    val surfaceModifier = when {
        selected && face.control != null -> Modifier
            .keySurface(color = tintBg, shape = shape, pressed = pressed, surface = tintBrush)
            .border(1.5.dp, selectedBorder, shape)
        selected -> Modifier
            .clip(shape)
            .background(tintBg)
            .border(1.5.dp, colors.primary, shape)
        face.control != null -> Modifier.keySurface(
            color = colors.surfaceContainerHigh,
            shape = shape,
            pressed = pressed,
            surface = face.control,
        )
        amoledStrong -> Modifier
            .clip(shape)
            .background(AmoledBlack)
            .amoledOutline(shape)
        else -> Modifier
            .clip(shape)
            .background(colors.surfaceContainerLow)
            .border(0.75.dp, colors.outlineVariant.copy(alpha = 0.65f), shape)
    }

    Row(
        modifier = modifier
            .heightIn(min = 40.dp)
            .then(surfaceModifier)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                interactionSource = source,
                onClick = onClick,
            )
            .padding(horizontal = 6.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val cliProvider = me.rerere.rikkihub.ui.context.LocalSettings.current.providers
            .filterIsInstance<me.rerere.ai.provider.ProviderSetting.AntigravityCli>()
            .firstOrNull()
        val choiceModel = cliProvider?.models?.firstOrNull {
            it.modelId == choice.id || (choice.iconKey != null && it.modelId == choice.iconKey)
        }
        ComposerModelIcon(
            name = choice.iconKey,
            modifier = Modifier
                .size(15.dp)
                .clearAndSetSemantics {},
            avatar = choiceModel?.avatar,
            providerAvatar = cliProvider?.avatar,
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = choice.label,
            modifier = Modifier.weight(1f),
            color = colors.onSurface,
            style = MaterialTheme.typography.labelMedium.copy(
                fontSize = 11.5.sp,
                lineHeight = 14.5.sp,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (selected) {
            Spacer(Modifier.width(2.dp))
            AppIcon(
                HugeIcons.Tick02,
                contentDescription = null,
                modifier = Modifier.size(11.dp),
                tint = checkTint,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CliShortOptionGroup(
    choices: List<CliOptionChoice>,
    selectedId: String?,
    onSelect: (String) -> Unit,
) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge.copy(fontSize = 11.sp)
    val longestPx = remember(choices, style) {
        choices.maxOfOrNull { measurer.measure(it.label, style, softWrap = false).size.width } ?: 0
    }
    val longestDp = with(LocalDensity.current) { longestPx.toDp() }
    val count = choices.size
    val requiredSingleRow = (longestDp + 16.dp) * (count + 0.3f) + 2.dp * (count - 1).coerceAtLeast(0)
    val requiredTwoPerRow = (longestDp + 16.dp) * 2.3f + 2.dp
    val selectedChoice = choices.firstOrNull { it.id == selectedId }
    val colors = MaterialTheme.colorScheme

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        when {
            count in 2..4 && requiredSingleRow <= maxWidth -> {
                ConnectedChoiceButtons<CliOptionChoice?>(
                    options = choices,
                    selected = selectedChoice,
                    onSelect = { it?.let { picked -> onSelect(picked.id) } },
                    minHeight = 36.dp,
                ) { option, isSelected ->
                    ConnectedChoiceLabel(option?.label.orEmpty(), isSelected)
                }
            }
            count == 4 && requiredTwoPerRow <= maxWidth -> {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    choices.chunked(2).forEach { pair ->
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            pair.forEachIndexed { index, choice ->
                                val isSelected = choice.id == selectedId
                                ChoiceButton(
                                    selected = isSelected,
                                    onClick = { onSelect(choice.id) },
                                    modifier = Modifier.weight(1f),
                                    role = Role.RadioButton,
                                    containerColor = colors.surfaceContainerHigh,
                                    shape = segmentShape(index, pair.size),
                                    height = 36.dp,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    ConnectedChoiceLabel(choice.label, isSelected)
                                }
                            }
                        }
                    }
                }
            }
            else -> {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    choices.forEach { choice ->
                        CliChoiceChip(
                            label = choice.label,
                            selected = choice.id == selectedId,
                            onClick = { onSelect(choice.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CliEnginePicker(
    agents: List<CliAgent>,
    cli: ConversationCliSession?,
    selected: CliAgent?,
    installed: Set<String>?,
    live: CliProcessState?,
    workspaceId: String?,
    hasHistory: Boolean,
    onSelectAgent: (String?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val face = LocalFinishes.current
    val offShort = stringResource(R.string.cli_shared_env_off)
    val offLong = stringResource(R.string.cli_off)
    val totalCount = 1 + agents.size

    val measurer = rememberTextMeasurer()
    val measureStyle = MaterialTheme.typography.labelLarge.copy(fontSize = 10.5.sp)
    val suffix = if (hasHistory) " ↗" else ""
    val longestPx = remember(offShort, agents, hasHistory, measureStyle) {
        val candidates = buildList {
            add(offShort + suffix)
            agents.forEach { add(it.name + suffix) }
        }
        candidates.maxOfOrNull { measurer.measure(it, measureStyle, softWrap = false).size.width } ?: 0
    }
    val longestDp = with(LocalDensity.current) { longestPx.toDp() }
    val requiredSegWidth = (longestDp + 24.dp) * totalCount + 2.dp * (totalCount - 1).coerceAtLeast(0)

    var engineListExpanded by remember(selected?.id, cli?.agentId) {
        mutableStateOf(cli != null && selected == null)
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (totalCount <= 3 && requiredSegWidth <= maxWidth) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                val offSelected = cli == null
                ChoiceButton(
                    selected = offSelected,
                    onClick = { if (!offSelected) onSelectAgent(null) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("cli_agent_off")
                        .semantics { contentDescription = offLong },
                    role = Role.RadioButton,
                    containerColor = colors.surfaceContainerHigh,
                    shape = segmentShape(0, totalCount),
                    height = 38.dp,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (hasHistory && !offSelected) "$offShort ↗" else offShort,
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.5.sp, maxFontSize = 13.sp),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                agents.forEachIndexed { idx, agent ->
                    val isSelected = cli?.agentId == agent.id
                    val isMissing = installed != null && agent.executable !in installed
                    val isRunning = live?.agentId == agent.id && live.busy
                    val isIdle = live?.agentId == agent.id && !live.busy
                    val statusLabel = when {
                        installed == null -> stringResource(R.string.cli_status_checking)
                        !isMissing -> stringResource(R.string.cli_status_installed)
                        else -> stringResource(R.string.cli_status_missing)
                    }
                    val stateLabel = when {
                        isRunning -> stringResource(R.string.cli_state_running)
                        isIdle -> stringResource(R.string.cli_state_idle)
                        else -> null
                    }
                    val a11yLabel = listOfNotNull(agent.name, statusLabel, stateLabel).joinToString(" · ")
                    val segBg = if (isSelected) face.action else colors.surfaceContainerHigh

                    ChoiceButton(
                        selected = isSelected,
                        onClick = { if (!isSelected) onSelectAgent(agent.id) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("cli_agent_${agent.executable}")
                            .semantics { contentDescription = a11yLabel },
                        role = Role.RadioButton,
                        containerColor = colors.surfaceContainerHigh,
                        shape = segmentShape(idx + 1, totalCount),
                        height = 38.dp,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        enabled = workspaceId != null,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = if (isMissing && !isSelected) Modifier.alpha(0.72f) else Modifier,
                        ) {
                            EngineStatusDot(
                                background = segBg,
                                selected = isSelected,
                                running = isRunning,
                                idle = isIdle,
                                installedKnown = installed != null,
                                missing = isMissing,
                            )
                            Text(
                                text = if (hasHistory && !isSelected) "${agent.name} ↗" else agent.name,
                                autoSize = TextAutoSize.StepBased(minFontSize = 10.5.sp, maxFontSize = 13.sp),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        } else {
            val statusChecking = stringResource(R.string.cli_status_checking)
            val statusInstalled = stringResource(R.string.cli_status_installed)
            val statusMissing = stringResource(R.string.cli_status_missing)
            val stateRunning = stringResource(R.string.cli_state_running)
            val stateIdle = stringResource(R.string.cli_state_idle)
            val currentName = when {
                cli == null -> offShort
                selected != null -> selected.name
                else -> cli.agentId
            }
            CardGroup {
                item(
                    onClick = { engineListExpanded = !engineListExpanded },
                    modifier = Modifier.testTag("cli_engine_dropdown"),
                    trailingContent = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            if (selected != null) {
                                val isMissing = installed != null && selected.executable !in installed
                                EngineStatusDot(
                                    background = face.paper,
                                    selected = false,
                                    running = live?.agentId == selected.id && live.busy,
                                    idle = live?.agentId == selected.id && !live.busy,
                                    installedKnown = installed != null,
                                    missing = isMissing,
                                )
                            }
                            Text(
                                text = currentName,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            GlyphIcon(
                                if (engineListExpanded) Glyphs.Collapse else Glyphs.Expand,
                                contentDescription = null,
                                size = 15.dp,
                                tint = colors.onSurfaceVariant,
                            )
                        }
                    },
                ) {
                    Text(stringResource(R.string.cli_current_engine))
                }

                if (engineListExpanded) {
                    val offSelected = cli == null
                    item(
                        modifier = Modifier
                            .testTag("cli_agent_off")
                            .selectable(
                                selected = offSelected,
                                role = Role.RadioButton,
                                onClick = {
                                    if (!offSelected) onSelectAgent(null)
                                    engineListExpanded = false
                                },
                            ),
                        trailingContent = {
                            RadioButton(selected = offSelected, onClick = null)
                        },
                    ) {
                        Text(
                            text = if (hasHistory && !offSelected) "$offLong ↗" else offLong,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    agents.forEach { agent ->
                        val isSelected = cli?.agentId == agent.id
                        val isMissing = installed != null && agent.executable !in installed
                        val statusLabel = when {
                            installed == null -> statusChecking
                            !isMissing -> statusInstalled
                            else -> statusMissing
                        }
                        val stateLabel = when {
                            live?.agentId != agent.id -> null
                            live.busy -> stateRunning
                            else -> stateIdle
                        }
                        val sub = listOfNotNull("${agent.executable} · $statusLabel", stateLabel).joinToString(" · ")
                        val enabled = workspaceId != null
                        item(
                            modifier = Modifier
                                .testTag("cli_agent_${agent.executable}")
                                .alpha(if (!enabled) 0.45f else if (isMissing && !isSelected) 0.72f else 1f)
                                .selectable(
                                    selected = isSelected,
                                    enabled = enabled,
                                    role = Role.RadioButton,
                                    onClick = {
                                        if (!isSelected) onSelectAgent(agent.id)
                                        engineListExpanded = false
                                    },
                                ),
                            supportingContent = {
                                Text(sub, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            trailingContent = {
                                RadioButton(selected = isSelected, onClick = null, enabled = enabled)
                            },
                        ) {
                            Text(
                                text = if (hasHistory && !isSelected) "${agent.name} ↗" else agent.name,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EngineStatusDot(
    background: Color,
    selected: Boolean,
    running: Boolean,
    idle: Boolean,
    installedKnown: Boolean,
    missing: Boolean,
) {
    val face = LocalFinishes.current
    val colors = MaterialTheme.colorScheme
    if (missing) {
        val ringColor = if (selected) face.actionInk.copy(alpha = 0.78f) else colors.outline
        Box(
            Modifier
                .size(6.dp)
                .border(1.dp, ringColor, CircleShape),
        )
        return
    }
    val dotColor = when {
        running -> if (selected) face.actionInk else colors.primary
        idle -> adaptiveGreenDotColor(background)
        !installedKnown -> (if (selected) face.actionInk else colors.outline).copy(alpha = 0.5f)
        else -> adaptiveGreenDotColor(background).copy(alpha = 0.72f)
    }
    Box(
        Modifier
            .size(6.dp)
            .clip(CircleShape)
            .background(dotColor),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CliPermissionSelector(
    mode: CliPermissionMode,
    onSelect: (CliPermissionMode) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val title = stringResource(R.string.cli_permission)
    val askLabel = stringResource(R.string.cli_permission_ask)
    val autoLabel = stringResource(R.string.cli_permission_auto)
    val measurer = rememberTextMeasurer()
    val titleStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp, lineHeight = 19.sp)
    val btnStyle = MaterialTheme.typography.labelLarge.copy(fontSize = 11.sp)
    val density = LocalDensity.current

    val titleDp = with(density) { measurer.measure(title, titleStyle, softWrap = false).size.width.toDp() }
    val longestBtnDp = with(density) {
        maxOf(
            measurer.measure(askLabel, btnStyle, softWrap = false).size.width,
            measurer.measure(autoLabel, btnStyle, softWrap = false).size.width,
        ).toDp()
    }
    val segWidth = (longestBtnDp + 20.dp) * 2 + 2.dp

    @Composable
    fun SegmentedPair(height: Dp, modifier: Modifier) {
        SingleChoiceSegmentedButtonRow(modifier) {
            ChoiceButton(
                selected = mode == CliPermissionMode.ASK,
                onClick = { onSelect(CliPermissionMode.ASK) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("cli_permission_ask"),
                role = Role.RadioButton,
                containerColor = colors.surfaceContainerHigh,
                shape = segmentShape(0, 2),
                height = height,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                ConnectedChoiceLabel(askLabel, mode == CliPermissionMode.ASK)
            }
            ChoiceButton(
                selected = mode == CliPermissionMode.AUTO,
                onClick = { onSelect(CliPermissionMode.AUTO) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("cli_permission_auto"),
                role = Role.RadioButton,
                containerColor = colors.surfaceContainerHigh,
                shape = segmentShape(1, 2),
                height = height,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                ConnectedChoiceLabel(autoLabel, mode == CliPermissionMode.AUTO)
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        when {
            titleDp + 12.dp + segWidth <= maxWidth -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(text = title, style = titleStyle)
                    SegmentedPair(height = 34.dp, modifier = Modifier.weight(1f))
                }
            }
            segWidth <= maxWidth -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = title, style = titleStyle)
                    SegmentedPair(height = 36.dp, modifier = Modifier.fillMaxWidth())
                }
            }
            else -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = title, style = titleStyle)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        CliChoiceChip(
                            label = askLabel,
                            selected = mode == CliPermissionMode.ASK,
                            onClick = { onSelect(CliPermissionMode.ASK) },
                            modifier = Modifier.testTag("cli_permission_ask"),
                        )
                        CliChoiceChip(
                            label = autoLabel,
                            selected = mode == CliPermissionMode.AUTO,
                            onClick = { onSelect(CliPermissionMode.AUTO) },
                            modifier = Modifier.testTag("cli_permission_auto"),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CliAgyModeSelector(
    effectiveMode: AgyProfileMode,
    workspaceAgentsAvailable: Boolean,
    onSelectMode: (AgyProfileMode) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val items = listOf(
        Triple(AgyProfileMode.NATIVE_ALIGNED, stringResource(R.string.cli_agy_mode_native_short), "cli_agy_mode_native"),
        Triple(AgyProfileMode.WORKSPACE_AGENT, stringResource(R.string.cli_agy_mode_workspace), "cli_agy_mode_workspace"),
        Triple(AgyProfileMode.RAW_AGY, stringResource(R.string.cli_agy_mode_raw), "cli_agy_mode_raw"),
    )
    val measurer = rememberTextMeasurer()
    val measureStyle = MaterialTheme.typography.labelLarge.copy(fontSize = 10.5.sp)
    val longestDp = with(LocalDensity.current) {
        items.maxOf { measurer.measure(it.second, measureStyle, softWrap = false).size.width }.toDp()
    }
    val requiredWidth = (longestDp + 16.dp) * items.size + 4.dp

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (requiredWidth <= maxWidth) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                items.forEachIndexed { index, (mode, label, tag) ->
                    val enabled = mode != AgyProfileMode.WORKSPACE_AGENT || workspaceAgentsAvailable
                    ChoiceButton(
                        selected = effectiveMode == mode,
                        onClick = { onSelectMode(mode) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag(tag),
                        role = Role.RadioButton,
                        containerColor = colors.surfaceContainerHigh,
                        shape = segmentShape(index, items.size),
                        height = 36.dp,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        enabled = enabled,
                    ) {
                        Text(
                            text = label,
                            autoSize = TextAutoSize.StepBased(minFontSize = 10.5.sp, maxFontSize = 13.sp),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                items.forEach { (mode, label, tag) ->
                    val enabled = mode != AgyProfileMode.WORKSPACE_AGENT || workspaceAgentsAvailable
                    CliChoiceChip(
                        label = label,
                        selected = effectiveMode == mode,
                        enabled = enabled,
                        onClick = { onSelectMode(mode) },
                        modifier = Modifier.testTag(tag),
                    )
                }
            }
        }
    }
}

@Composable
private fun CliStderrLogCard(rawLog: String?) {
    val context = LocalContext.current
    val face = LocalFinishes.current
    val colors = MaterialTheme.colorScheme
    val amoledStrong = LocalAmoledStrong.current
    val shape = RoundedCornerShape(LocalDesign.current.corner)
    var copied by remember(rawLog) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000)
            copied = false
        }
    }

    val containerModifier = if (face.control == null) {
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (amoledStrong) AmoledBlack else colors.surfaceContainerLow)
            .then(
                if (amoledStrong) Modifier.amoledOutline(shape)
                else Modifier.border(0.75.dp, colors.outlineVariant.copy(alpha = 0.55f), shape)
            )
    } else {
        Modifier
            .fillMaxWidth()
            .finish(face.group, shape, rim = face.rim, light = face.light)
            .amoledOutline(shape)
    }

    Column(modifier = containerModifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.cli_stderr),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
            CliCompactToolButton(
                label = stringResource(if (copied) R.string.copied else R.string.copy),
                enabled = rawLog != null,
                emphasized = copied,
                onClick = {
                    rawLog?.let {
                        context.writeClipboardText(it)
                        copied = true
                    }
                },
                modifier = Modifier.testTag("cli_stderr_copy"),
                leadingIcon = {
                    if (copied) {
                        AppIcon(
                            HugeIcons.Tick02,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                            tint = colors.primary,
                        )
                    } else {
                        GlyphIcon(
                            Glyphs.Copy,
                            contentDescription = null,
                            size = 13.dp,
                            tint = colors.onSurface,
                        )
                    }
                },
            )
        }
        CardGroupDivider()
        SelectionContainer {
            Text(
                text = rawLog ?: stringResource(R.string.cli_stderr_empty),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetbrainsMono,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                ),
                color = if (rawLog != null) colors.onSurface else colors.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 200.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
    }
}
