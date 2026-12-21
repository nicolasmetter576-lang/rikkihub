@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.SubagentEdit
import me.rerere.rikkihub.data.model.SubagentState
import me.rerere.rikkihub.ui.components.ui.FormSwitch
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.formLabel

@Composable
internal fun RepairRow(
    reason: String,
    editable: Boolean,
    additionalAction: (@Composable () -> Unit)? = null,
    onRepair: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Hint(
            reason,
            warning = true,
            modifier = if (additionalAction == null) Modifier else Modifier.fillMaxWidth(),
        )
        OutlinedButton(onClick = onRepair, enabled = editable) { Text(stringResource(R.string.dispatch_repair)) }
        additionalAction?.invoke()
    }
}

@Composable
internal fun SubagentSwitches(
    state: SubagentState,
    mode: CollaborationMode,
    legacyBoard: Boolean,
    defaults: Boolean,
    editable: Boolean,
    onEdit: (SubagentEdit) -> Unit,
) {
    val title = when (mode) {
        CollaborationMode.SOLO -> R.string.dispatch_solo_title
        CollaborationMode.FUSION -> R.string.dispatch_legacy_tool.takeIf { state.legacyWorkspace }
        CollaborationMode.TRINE -> if (legacyBoard) R.string.dispatch_title else R.string.dispatch_steward
    }
    if (title != null) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(state.enabled, editable, Role.Switch) {
                onEdit(SubagentEdit(state.revision, "enabled", it))
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.formLabel)
            if (!defaults && state.overrideEnabled != null) {
                TextButton(enabled = editable, onClick = { onEdit(SubagentEdit(state.revision, "enabled")) }) {
                    Text(stringResource(R.string.dispatch_restore))
                }
            }
            Switch(checked = state.enabled, enabled = editable, onCheckedChange = null)
        }
    }
    if (!defaults) {
        FormSwitch(
            label = stringResource(R.string.dispatch_generic),
            checked = state.generic,
            enabled = editable,
            description = stringResource(when {
                mode == CollaborationMode.TRINE -> R.string.dispatch_generic_trine
                mode == CollaborationMode.SOLO && !state.enabled -> R.string.dispatch_generic_paused
                else -> R.string.collab_only_here
            }),
        ) { onEdit(SubagentEdit(state.revision, "generic", it)) }
    }
}
