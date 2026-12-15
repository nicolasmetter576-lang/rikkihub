package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import me.rerere.rikkihub.ui.components.ui.Checkbox
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.BOARD
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.MEMORY_READ
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.MEMORY_WRITE
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.WEB_AND_EXTERNAL
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.WORKSPACE_READ
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.WORKSPACE_SHELL
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.WORKSPACE_WRITE
import me.rerere.rikkihub.data.ai.tools.SpecialistCategory
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.previewControlledSubagentTools
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity

@Composable
internal fun specialistCategoryName(category: SpecialistCategory): String = stringResource(when (category) {
    SpecialistCategory.WRITING -> R.string.specialist_writing
    SpecialistCategory.ROLEPLAY_BOARD -> R.string.specialist_story
    SpecialistCategory.ENGINEERING_RESEARCH -> R.string.specialist_research
    SpecialistCategory.CUSTOM -> R.string.specialist_custom
})

private fun label(capability: SpecialistCapability): Int = when (capability) {
    WORKSPACE_READ -> R.string.specialist_read
    WORKSPACE_WRITE -> R.string.specialist_write
    WORKSPACE_SHELL -> R.string.specialist_command
    MEMORY_READ -> R.string.specialist_memory_read
    MEMORY_WRITE -> R.string.specialist_memory_write
    BOARD -> R.string.specialist_board
    WEB_AND_EXTERNAL -> R.string.specialist_external
}

@Composable
internal fun specialistCapabilitiesText(capabilities: Set<SpecialistCapability>): String {
    if (capabilities.isEmpty()) return stringResource(R.string.specialist_text_only)
    val names = mutableListOf<String>()
    if (WORKSPACE_SHELL in capabilities) names += stringResource(label(WORKSPACE_SHELL))
    when {
        WORKSPACE_WRITE in capabilities -> names += stringResource(label(WORKSPACE_WRITE))
        WORKSPACE_READ in capabilities -> names += stringResource(label(WORKSPACE_READ))
    }
    when {
        MEMORY_WRITE in capabilities && MEMORY_READ in capabilities -> names += stringResource(R.string.specialist_memory_both)
        MEMORY_WRITE in capabilities -> names += stringResource(label(MEMORY_WRITE))
        MEMORY_READ in capabilities -> names += stringResource(label(MEMORY_READ))
    }
    if (WEB_AND_EXTERNAL in capabilities) names += stringResource(label(WEB_AND_EXTERNAL))
    if (BOARD in capabilities) names += stringResource(label(BOARD))
    return names.joinToString(" · ")
}

@Composable
internal fun SpecialistAccessSummary(preset: WorkspaceSubagentPreset, workspace: WorkspaceEntity? = null) {
    val caps = preset.capabilities
    Text(specialistCapabilitiesText(caps), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    if (preset.legacyWorkspaceAccess) Text(stringResource(R.string.specialist_legacy), style = MaterialTheme.typography.bodySmall)
    if (workspace == null || !preset.enabled) return
    val tools = workspace.previewControlledSubagentTools(preset, includeBookTools = true)
    val reason = when {
        workspace.resolvedCodemodeMode == CodemodeMode.ONLY -> R.string.specialist_codemode
        tools == null -> R.string.specialist_blocked
        WORKSPACE_READ !in caps -> null
        tools.isEmpty() -> R.string.specialist_no_files
        else -> null
    }
    if (reason != null) Text(stringResource(reason), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    if (!tools.isNullOrEmpty()) {
        val view = stringResource(R.string.specialist_view)
        val names = tools.sorted().joinToString(", ") {
            if (it == BuiltinToolIds.STR_REPLACE_EDITOR && WORKSPACE_WRITE !in caps) "$it ($view)" else it
        }
        Text(stringResource(R.string.specialist_available, names), style = MaterialTheme.typography.bodySmall)
    }
    if (workspace.bookMode && WORKSPACE_SHELL in caps) {
        Text(stringResource(R.string.specialist_book_guard), style = MaterialTheme.typography.bodySmall)
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun SpecialistPermissions(
    preset: WorkspaceSubagentPreset,
    global: Boolean,
    busy: Boolean,
    change: (Set<SpecialistCapability>) -> Unit,
) {
    val caps = preset.capabilities
    val level = when {
        WORKSPACE_WRITE in caps -> WORKSPACE_WRITE
        WORKSPACE_READ in caps -> WORKSPACE_READ
        else -> null
    }
    Text(stringResource(R.string.specialist_permissions), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.workspace_subagent_preset_notice), style = MaterialTheme.typography.bodySmall)
    if (preset.legacyWorkspaceAccess) Text(stringResource(R.string.specialist_legacy), color = MaterialTheme.colorScheme.primary)
    FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.SpaceBetween) {
        for (option in listOf(null, WORKSPACE_READ, WORKSPACE_WRITE)) {
            val checked = level == option
            Row(
                Modifier.heightIn(min = 48.dp).selectable(checked, !busy, Role.RadioButton) {
                    val other = caps - WORKSPACE_READ - WORKSPACE_WRITE - WORKSPACE_SHELL
                    if (!checked) change(when (option) {
                        null -> other
                        WORKSPACE_WRITE -> other + WORKSPACE_READ + WORKSPACE_WRITE
                        else -> other + WORKSPACE_READ
                    })
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = checked, onClick = null, enabled = !busy)
                Text(stringResource(option?.let(::label) ?: R.string.specialist_off), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    for (capability in listOf(WORKSPACE_SHELL, MEMORY_READ, MEMORY_WRITE, BOARD, WEB_AND_EXTERNAL)) {
        if (capability == BOARD && !global && BOARD !in caps) continue
        val enabled = !busy && (capability != WORKSPACE_SHELL || level == WORKSPACE_WRITE)
        val checked = capability in caps
        val note = when (capability) {
            WORKSPACE_SHELL -> R.string.specialist_command_warning
            MEMORY_WRITE -> R.string.specialist_memory_warning
            BOARD -> R.string.specialist_board_warning
            WEB_AND_EXTERNAL -> R.string.specialist_external_warning
            else -> null
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled, Role.Checkbox) { on ->
                change(if (on) caps + capability else caps - capability)
            },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
            Column(Modifier.weight(1f)) {
                Text(stringResource(label(capability)), color = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant)
                if (note != null) Text(stringResource(note), style = MaterialTheme.typography.bodySmall,
                    color = if (checked && capability == WORKSPACE_SHELL) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
