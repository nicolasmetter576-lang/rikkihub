package me.rerere.rikkihub.data.repository

import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.ai.tools.resolveFreehandBashApproval
import me.rerere.rikkihub.data.ai.tools.toolEnabled
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.workspace.WorkspaceChangeSpec
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass

/** Content/file writes are deliberately absent: only configuration changes invalidate requests. */
internal fun workspaceConfigChangeSpec(
    current: WorkspaceEntity,
    next: WorkspaceEntity,
): WorkspaceChangeSpec? {
    val presetsChanged = current.subagentPresets != next.subagentPresets
    // Validate writes, but never reject or normalize unchanged corrupt JSON on metadata updates.
    val newPresets = if (presetsChanged) WorkspaceSubagentPresets.parse(next.subagentPresets) else null

    if (current.root != next.root || current.mode != next.mode ||
        current.hasConflictingModeFlags != next.hasConflictingModeFlags ||
        current.remoteEnabled != next.remoteEnabled ||
        current.shellStatus != next.shellStatus ||
        current.linuxRuntimeId != next.linuxRuntimeId ||
        current.exposedMountTargets() != next.exposedMountTargets() ||
        current.shellCompatibilityMode != next.shellCompatibilityMode
    ) return WorkspaceChangeSpec.structural()

    val old = WorkspaceToolEnablement.tryParse(current.toolEnablement)
    val new = WorkspaceToolEnablement.parse(next.toolEnablement)
    val affected = WorkspaceToolEnablement.configurableIds.filterTo(linkedSetOf()) { id ->
        // A damaged configuration has no available tools; explicit repair must invalidate old bindings.
        (old?.toolEnabled(id) ?: false) != new.toolEnabled(id)
    }
    if (current.mode == WorkspaceMode.FREEHAND &&
        (current.isFreehandCommandEnabled() != next.isFreehandCommandEnabled() ||
            !resolveFreehandBashApproval(current.toolApprovalOverrides(), current.remoteEnabled) &&
            resolveFreehandBashApproval(next.toolApprovalOverrides(), next.remoteEnabled))
    ) affected += BuiltinToolIds.BASH
    if (newPresets != null && WorkspaceSubagentPresets.requiresRevocation(
            WorkspaceSubagentPresets.tryParse(current.subagentPresets), newPresets,
        )
    ) affected += BuiltinToolIds.SUBAGENT
    if (current.subagentAllowContext && !next.subagentAllowContext &&
        // Corrupt catalogs are fail-closed; conservatively revoke their old bindings as well.
        WorkspaceSubagentPresets.tryParse(current.subagentPresets)?.isNotEmpty() != false
    ) affected += BuiltinToolIds.SUBAGENT

    // Codemode 关闭时吊销在途 codemode 调用；纯顶层折叠（OFF→HYBRID/ONLY、HYBRID↔ONLY）
    // 绝不把折叠工具写入 affectedStableIds，避免递增全局 toolEpochs 误杀在途脚本/子代理/持久 Bash。
    val codemodeChanged = current.mode != WorkspaceMode.FREEHAND && current.codemodeMode != next.codemodeMode
    if (codemodeChanged &&
        current.effectiveCodemodeMode != CodemodeMode.OFF &&
        next.effectiveCodemodeMode == CodemodeMode.OFF
    ) {
        affected += BuiltinToolIds.CODEMODE
    }

    // Collect all tool and preset revocations before returning (one combined patch may change both).
    if (affected.isNotEmpty()) {
        return if (codemodeChanged) {
            WorkspaceChangeSpec(
                affectedStableIds = affected,
                handleClasses = setOf(WorkspaceHandleClass.MODEL_EXECUTION, WorkspaceHandleClass.CHILD),
                bumpPolicyEpoch = true,
                bumpViewEpoch = false,
            )
        } else {
            WorkspaceChangeSpec.toolPolicy(affected)
        }
    }

    if (codemodeChanged) {
        return WorkspaceChangeSpec(
            affectedStableIds = emptySet(),
            handleClasses = setOf(WorkspaceHandleClass.MODEL_EXECUTION, WorkspaceHandleClass.CHILD),
            bumpPolicyEpoch = true,
            bumpViewEpoch = false,
        )
    }

    // These alter request prompts/approval/configuration but must not cancel unrelated executing tools.
    if (current.name != next.name || current.toolApprovals != next.toolApprovals ||
        current.codemodeMode != next.codemodeMode || current.codemodeApproval != next.codemodeApproval ||
        current.subagentModelId != next.subagentModelId ||
        current.subagentAllowContext != next.subagentAllowContext ||
        current.firstMessageFileSnapshot != next.firstMessageFileSnapshot ||
        current.firstMessageFileSnapshotDepth != next.firstMessageFileSnapshotDepth ||
        current.toolEnablement != next.toolEnablement || presetsChanged ||
        current.bookPromptLanguage != next.bookPromptLanguage
    ) return WorkspaceChangeSpec.toolPolicy(emptySet())
    return null
}
