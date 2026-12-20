package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import me.rerere.rikkihub.ui.components.ui.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.BOARD
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.MEMORY_READ
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.MEMORY_WRITE
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.WEB_AND_EXTERNAL
import me.rerere.rikkihub.data.ai.tools.SpecialistCategory
import me.rerere.rikkihub.data.ai.tools.WorkerWorkspaceTools
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.previewControlledSubagentTools
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.ui.context.LocalSettings

@Composable
internal fun specialistCategoryName(category: SpecialistCategory): String = stringResource(when (category) {
    SpecialistCategory.WRITING -> R.string.specialist_writing
    SpecialistCategory.ROLEPLAY_BOARD -> R.string.specialist_story
    SpecialistCategory.ENGINEERING_RESEARCH -> R.string.specialist_research
    SpecialistCategory.CUSTOM -> R.string.specialist_custom
})

@Composable
internal fun specialistCapabilitiesText(capabilities: Set<SpecialistCapability>): String {
    val names = mutableListOf<String>()
    when {
        MEMORY_WRITE in capabilities && MEMORY_READ in capabilities -> names += stringResource(R.string.specialist_memory_both)
        MEMORY_WRITE in capabilities -> names += stringResource(R.string.specialist_memory_write)
        MEMORY_READ in capabilities -> names += stringResource(R.string.specialist_memory_read)
    }
    if (WEB_AND_EXTERNAL in capabilities) names += stringResource(R.string.specialist_external)
    if (names.isNotEmpty()) names.add(0, stringResource(R.string.external_original))
    if (BOARD in capabilities) names += stringResource(R.string.specialist_board)
    return names.joinToString(" · ")
}

@Composable
internal fun SpecialistAccessSummary(preset: WorkspaceSubagentPreset, workspace: WorkspaceEntity? = null) {
    val caps = preset.capabilities
    if (caps.isNotEmpty()) Text(specialistCapabilitiesText(caps), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    if (workspace == null || !preset.enabled) return
    val tools = workspace.previewControlledSubagentTools(preset)?.let { ids ->
        WorkerWorkspaceTools(workspace, ids, LocalSettings.current.toolOverrides, emptySet())
            .labels(stringResource(R.string.external_asks)).values
    }
    val reason = when {
        tools == null -> R.string.specialist_blocked
        tools.isEmpty() -> R.string.specialist_no_files
        else -> null
    }
    if (reason != null) Text(stringResource(reason), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    if (!tools.isNullOrEmpty()) {
        val names = tools.joinToString(", ")
        Text(stringResource(R.string.specialist_available, names), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun SpecialistPermissions(
    preset: WorkspaceSubagentPreset,
    global: Boolean,
    busy: Boolean,
    change: (Set<SpecialistCapability>) -> Unit,
) {
    val caps = preset.capabilities
    Text(stringResource(R.string.generic_external_read), style = MaterialTheme.typography.bodySmall)
    if (!global && BOARD !in caps) return
    val checked = BOARD in caps
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, !busy, Role.Checkbox) { on ->
            change(if (on) caps + BOARD else caps - BOARD)
        },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = !busy)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.specialist_board))
            Text(stringResource(R.string.specialist_board_warning), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
