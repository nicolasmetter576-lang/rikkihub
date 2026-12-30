package me.rerere.rikkihub.data.ai.transformers

import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.workspace.deviceCpuArch
import me.rerere.rikkihub.data.workspace.multiWorkspaceReminderPrompt
import me.rerere.rikkihub.data.workspace.rootfsEnvironmentPromptLines
import me.rerere.rikkihub.data.workspace.workspaceReminderPrompt
import me.rerere.rikkihub.data.workspace.workspaceAgentsInstructions
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsEnvironment

/**
 * Workspace 系统提示注入转换器
 *
 * 当助手绑定了一个工作区时, 在系统提示词中追加一段引导, 让模型了解 workspace
 * 环境与本次请求真实可用的工具（含 Override 后的 wire 名）。
 *
 * 能力来源：
 * - `ctx.workspaceCapabilities != null` 且 id 与 assistant 绑定的工作区一致 →
 *   工具提示直接使用本次快照（不重新查 DB）；未 READY/全关时快照为空表，提示明确
 *   「tools unavailable」，绝不回退旧固定清单、不推荐已禁用工具。
 * - `null`（固定 tools 的旧调用方）→ 旧行为：查 DB、仅 READY 注入、按模式固定清单。
 * AGENTS.md 独立追加，不替换冻结提醒；每份读取经 repository gate 复核 READY/挂载，
 * 自动读取不依赖模型工具开关。cwd 来自快照（包括显式 null）。
 */
class WorkspaceReminderTransformer internal constructor(
    private val loadWorkspace: suspend (String) -> WorkspaceEntity?,
    /** Shell and distribution for the legacy (no snapshot) path. */
    private val rootfsEnvironment: (WorkspaceEntity) -> RootfsEnvironment? = { null },
    /** Lightweight remote_path projection for the legacy (no snapshot) path. */
    private val readRemotePath: suspend (String) -> String? = { null },
    /** Lightweight cloud sandbox config projection for the legacy (no snapshot) path. */
    private val readSandboxConfig: suspend (String) -> me.rerere.rikkihub.data.db.entity.WorkspaceSandboxConfigEntity? = { null },
    /** Zero-network Plan A public host projection for the legacy (no snapshot) path. */
    private val readSandboxEffectivePublicHost: suspend (String) -> String? = { null },
    /** Zero-network Plan A public access enabled (non-LOST) projection for the legacy (no snapshot) path. */
    private val readSandboxPublicAccessEnabled: suspend (String) -> Boolean = { false },
    /** (workspaceId, guest path, files scope) → text; the scope confines the read. */
    private val readInstructions: suspend (String, String, String?) -> String,
) : InputMessageTransformer {
    constructor(workspaceRepository: WorkspaceRepository) : this(
        loadWorkspace = workspaceRepository::getById,
        rootfsEnvironment = workspaceRepository::rootfsEnvironment,
        readRemotePath = workspaceRepository::remotePath,
        readSandboxConfig = workspaceRepository::sandboxConfig,
        readSandboxEffectivePublicHost = workspaceRepository::sandboxEffectivePublicHost,
        readSandboxPublicAccessEnabled = workspaceRepository::sandboxPublicAccessEnabled,
        readInstructions = workspaceRepository::readAgentsInstructions,
    )
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val caps = ctx.workspaceCapabilities
        val workspaceIds = ctx.assistant.workspaceIds.map { it.toString() }
        val workspaceId = workspaceIds.firstOrNull() ?: return messages

        val texts = ctx.settings.promptTexts(ctx.assistant)
        val reminder: String
        val instructionsEligible: Boolean
        val instructionsCwd: String?
        val effectiveFilesScope: String?
        val includeRootAgents: Boolean
        if (caps != null) {
            // Never fall back to a different/old workspace when a request supplied capabilities.
            if (caps.workspaceId != workspaceId) return messages
            if (caps.boundWorkspaces.isNotEmpty() && caps.boundWorkspaces.map { it.workspaceId } != workspaceIds) {
                return messages
            }
            // The snapshot carries overrides from the same settings used to build the wire schema.
            instructionsEligible = caps.instructionsEligible
            instructionsCwd = caps.instructionsCwd
            effectiveFilesScope = caps.filesScope
            includeRootAgents = !caps.remoteEnabled && caps.shellReady
            reminder = caps.reminderPrompt ?: if (caps.boundWorkspaces.size >= 2) {
                multiWorkspaceReminderPrompt(
                    primary = caps,
                    boundWorkspaces = caps.boundWorkspaces,
                    overrides = caps.effectiveReminderOverrides ?: ctx.settings.toolOverrides,
                    texts = texts,
                )
            } else {
                workspaceReminderPrompt(
                    workspaceName = caps.workspaceName,
                    exposedTargets = caps.exposedTargets,
                    cwd = if (caps.instructionsEligible) caps.instructionsCwd else ctx.workspaceCwd,
                    overrides = caps.effectiveReminderOverrides ?: ctx.settings.toolOverrides,
                    capabilities = caps,
                    texts = texts,
                )
            }
        } else {
            // 旧路径（未提供快照的调用方）：查 DB + filesReady 门 + 按模式固定清单。
            val workspace = loadWorkspace(workspaceId) ?: return messages
            if (!workspace.filesReady) return messages
            instructionsCwd = ctx.workspaceCwd
            includeRootAgents = !workspace.remoteEnabled && workspace.shellReady
            if (workspace.isSandbox) {
                val sandboxCfg = readSandboxConfig(workspaceId)
                val publicHost = readSandboxEffectivePublicHost(workspaceId)
                val publicAccessEnabled = readSandboxPublicAccessEnabled(workspaceId)
                val scopeResult = if (ctx.workspaceCwdScoped == true) {
                    runCatching { me.rerere.workspace.WorkspaceFilesScope.normalize(ctx.workspaceCwd) }
                } else {
                    Result.success(null)
                }
                effectiveFilesScope = scopeResult.getOrNull()
                instructionsEligible = scopeResult.isSuccess
                reminder = workspaceReminderPrompt(
                    workspaceName = workspace.name,
                    exposedTargets = workspace.exposedMountTargets(),
                    cwd = ctx.workspaceCwd,
                    overrides = ctx.settings.toolOverrides,
                    capabilities = null,
                    remoteEnabled = true,
                    texts = texts,
                    backendKind = workspace.backendKind,
                    sandboxWorkspaceDir = sandboxCfg?.normalizedWorkspaceDir(),
                    sandboxEffectivePublicHost = publicHost,
                    sandboxPublicAccessEnabled = publicAccessEnabled,
                    sandboxIdleMinutes = sandboxCfg?.effectiveIdleMinutes(),
                    sandboxAutoPause = sandboxCfg?.autoPause ?: true,
                )
            } else if (workspace.isSsh) {
                val remotePath = readRemotePath(workspaceId)
                val hideRemotePath: Boolean
                when (ctx.workspaceCwdScoped) {
                    false -> {
                        hideRemotePath = false
                        effectiveFilesScope = null
                        instructionsEligible = true
                    }
                    true -> {
                        val scopeResult = runCatching {
                            me.rerere.workspace.WorkspaceFilesScope.normalize(ctx.workspaceCwd)
                        }
                        if (scopeResult.isFailure) {
                            // Scoped declared with invalid cwd -> hide path & skip AGENTS.md rather than widening!
                            hideRemotePath = true
                            effectiveFilesScope = null
                            instructionsEligible = false
                        } else {
                            val normalizedScope = scopeResult.getOrNull()
                            hideRemotePath = normalizedScope != null
                            effectiveFilesScope = normalizedScope
                            instructionsEligible = true
                        }
                    }
                    null -> {
                        // Legacy caller cannot prove unconfined scope -> hide absolute remote path & skip AGENTS.md.
                        hideRemotePath = true
                        effectiveFilesScope = null
                        instructionsEligible = false
                    }
                }
                reminder = workspaceReminderPrompt(
                    workspaceName = workspace.name,
                    exposedTargets = workspace.exposedMountTargets(),
                    cwd = ctx.workspaceCwd,
                    overrides = ctx.settings.toolOverrides,
                    capabilities = null,
                    remoteEnabled = true,
                    remotePath = remotePath,
                    hideRemotePath = hideRemotePath,
                    texts = texts,
                )
            } else {
                effectiveFilesScope = null
                instructionsEligible = true
                reminder = workspaceReminderPrompt(
                    workspaceName = workspace.name,
                    exposedTargets = workspace.exposedMountTargets(),
                    cwd = ctx.workspaceCwd,
                    overrides = ctx.settings.toolOverrides,
                    capabilities = null,
                    rootfsEnvironment = if (workspace.shellReady) {
                        rootfsEnvironmentPromptLines(rootfsEnvironment(workspace), deviceCpuArch, texts)
                    } else "",
                    remoteEnabled = false,
                    shellReady = workspace.shellReady,
                    texts = texts,
                )
            }
        }

        val prompt = reminder + if (instructionsEligible) {
            workspaceAgentsInstructions(instructionsCwd, effectiveFilesScope, includeRootAgents) { path ->
                readInstructions(workspaceId, path, effectiveFilesScope)
            }
        } else ""

        // 追加到第一条 system 消息; 若不存在则插入一条
        val systemIndex = messages.indexOfFirst { it.role == MessageRole.SYSTEM }
        return if (systemIndex >= 0) {
            messages.toMutableList().apply {
                this[systemIndex] = this[systemIndex]
                    .appendText("\n\n$prompt")
                    .copy(isSynthetic = true)
            }
        } else {
            listOf(UIMessage.system(prompt).copy(isSynthetic = true)) + messages
        }
    }
}

internal fun UIMessage.appendText(extra: String): UIMessage {
    val updatedParts = parts.toMutableList()
    val firstTextIndex = updatedParts.indexOfFirst { it is UIMessagePart.Text }
    if (firstTextIndex >= 0) {
        val text = updatedParts[firstTextIndex] as UIMessagePart.Text
        updatedParts[firstTextIndex] = text.copy(text = text.text + extra)
    } else {
        updatedParts.add(UIMessagePart.Text(extra))
    }
    return copy(parts = updatedParts)
}
