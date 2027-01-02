package me.rerere.rikkihub.data.ai.tools

import me.rerere.rikkihub.data.projects.ProjectStore
import me.rerere.rikkihub.data.projects.projectAccess
import me.rerere.rikkihub.data.vault.WorkVault
import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolConcurrency
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.WorkspaceToolWirePolicy
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeCallableEntry
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeDeclarationRenderer
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeIdentifier
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeToolRunner
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeSubagentGrantElement
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.qubagu.Qubagu
import me.rerere.rikkihub.data.ai.mcp.LiveMcpToolPolicy
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.mcp.byWireName
import me.rerere.rikkihub.data.ai.mcp.mcpRecipient
import me.rerere.rikkihub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkihub.data.ai.tools.local.LocalTools
import me.rerere.rikkihub.data.ai.tools.local.buildManageContextTool
import me.rerere.rikkihub.data.ai.tools.local.originalChatDescription
import me.rerere.rikkihub.data.freehand.ContextEditOutcome
import me.rerere.rikkihub.data.ai.tools.local.PseudoIoNames
import me.rerere.rikkihub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkihub.data.board.BoardAgyHost
import me.rerere.rikkihub.data.board.BoardWorker
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.creator.definition.CreatorToolNamespace
import me.rerere.rikkihub.data.creator.runtime.CreatorToolSurface
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.SkillFrontmatterParser
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.files.SkillMetadata
import me.rerere.rikkihub.data.files.SkillPaths
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.allowsGenericSubagent
import me.rerere.rikkihub.data.model.canDispatchSubagents
import me.rerere.rikkihub.data.model.effectiveAssistant
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.model.genericDefaultsFor
import me.rerere.rikkihub.data.model.automaticCollaboration
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.data.model.specialistDispatch
import me.rerere.rikkihub.data.model.withWorkspaceIds
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.SubagentPresetLibraryStamp
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.BoundWorkspacePromptInfo
import me.rerere.rikkihub.data.workspace.WorkspaceDeviceConfigException
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceUnavailableException
import me.rerere.rikkihub.data.workspace.deviceCpuArch
import me.rerere.rikkihub.data.workspace.multiWorkspaceReminderPrompt
import me.rerere.rikkihub.data.workspace.rootfsEnvironmentPromptLines
import me.rerere.rikkihub.data.workspace.workspaceMountPromptLines
import me.rerere.rikkihub.data.workspace.workspaceReminderPrompt
import me.rerere.rikkihub.service.BackgroundShellManager
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

private const val TAG = "ChatToolFactory"

internal fun shouldUseExternalWebSearch(assistant: Assistant, model: Model): Boolean {
    return assistant.enableWebSearch && BuiltInTools.Search !in model.tools
}

/** Creates the complete tool set for one generation run, including approval resumption. */
class ChatToolFactory(
    private val memoryRepository: MemoryRepository,
    private val conversationRepository: ConversationRepository,
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val generationLoop: GenerationLoop,
    private val qubagu: Qubagu,
    /**
     * T0 公共运行准入：createSnapshot 的 workspace 读取走它的 withSnapshot
     * （准入锁内最新 DB 行 + 同时刻双 epoch，装配与守卫准入共用一致视图）。
     * 默认挂在 WorkspaceRepository.runtimeGate（集成方在 repo 上提供该字段）。
     */
    private val workspaceRuntimeGate: WorkspaceRuntimeGate = workspaceRepository.runtimeGate,
    /**
     * 工具执行准入实现：默认直接适配 gate（validate 在 admission lock 内跑
     * 最新 DB 读；victim 取消/epoch 拒绝由守卫分类为 unavailable/
     * outcome_unknown）。集成方如需替换整条准入链可注入其他实现。
     */
    private val workspaceToolRunner: WorkspaceToolRunner = WorkspaceGateToolRunner(workspaceRuntimeGate),
    /** 文件管理器（供 Codemode 暂存图片提交聊天附件；null 时跳过）。 */
    private val filesManager: FilesManager? = null,
    private val agyHost: BoardAgyHost? = null,
    private val subagentPresetRepository: SubagentPresetRepository? = null,
    private val usageRecorder: UsageRecorder? = null,
    private val boards: BoardRepository? = null,
    private val boardWorker: BoardWorker? = null,
    private val projects: ProjectStore? = null,
    private val workVault: WorkVault? = null,
    internal val creatorSkill: me.rerere.rikkihub.data.creator.CreatorSkillService? = null,
    private val backgroundShellManager: BackgroundShellManager? = null,
) {
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)
    internal val approvals = SpecialistApprovals()

    internal suspend fun subagentPresetLibraryStamp(): SubagentPresetLibraryStamp? =
        subagentPresetRepository?.libraryStamp()

    internal fun vaultProjectionStamp(conversationId: String): String? =
        workVault?.projectionStamp(conversationId)
    internal val specialists: SpecialistRuntime by lazy {
        SpecialistRuntime(
            context, settingsStore, subagentPresetRepository, workspaceRepository, memoryRepository, mcpManager,
            agyHost, usageRecorder,
            WorkspaceSubagentRunner(generationLoop, settingsStore, workspaceReminderTransformer, context),
            boards, boardWorker, approvals,
        )
    }

    suspend fun createTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        workspaceCwd: String? = null,
        workspace: WorkspaceEntity? = null,
        conversationId: kotlin.uuid.Uuid? = null,
        workspaceCwdScoped: Boolean = false,
    ): List<Tool> = createSnapshot(
        settings, assistant, model, workspaceCwd, workspace, conversationId, workspaceCwdScoped,
    ).tools

    /**
     * 一次生成请求的工具快照：除最终 wire 面外还产出精确 wireName→Tool 映射
     *（身份直接读 [Tool.workspaceIdentity]，不依赖 Override 反查）、禁用工具
     * 别名表、wire 策略与工作区能力快照。任何重复 wireName 抛
     * [DuplicateToolWireNameException]；启用工具与禁用 workspace 别名撞名抛
     * [ForbiddenWorkspaceToolNameException]。
     *
     * workspace 绑定归属只看 [assistant]（workspaceId），传入的 [workspace] 实
     * 体仅作调用方上下文不参与授权——与助手绑定不符的实体绝不发工具。切片
     * （最新 entity + 同时刻双 epoch + 工具装配）整个在
     * [WorkspaceRuntimeGate.withSnapshot] 准入锁内 materialize，与执行准入共用
     * 一致视图；工作区缺失/closed/quarantined（快照读 fail-fast）产出显式空能
     * 力面 + all-forbidden wire 策略而非 null，提示层不走旧式固定清单回退。
     *
     * workspace 切片工具在 [createWorkspaceToolSnapshot] 内完成唯一一次
     * Override；非 workspace 工具在此分别 Override 后拼接，绝不对切片二次
     * applyBuiltinOverrides（Override 名恰为另一 builtin ID 时会按别人 spec
     * 重写 name/schema/prompt，身份与 wire 名错位）。
     */
    suspend fun createSnapshot(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        workspaceCwd: String? = null,
        workspace: WorkspaceEntity? = null,
        conversationId: kotlin.uuid.Uuid? = null,
        /** 会话开关：开且选了非根 cwd 时，模型只看得到该目录。 */
        workspaceCwdScoped: Boolean = false,
        /** 本次生成用的提示词模板；调用方在生成入口取快照后传入，默认按当前设置解析。 */
        texts: PromptTexts = settings.promptTexts(assistant),
        /** 全局模板（搜索工具的文字只跟它），同样在生成入口取。 */
        globalTexts: PromptTexts = settings.promptTexts(null),
        /** 可选的活跃分支消息读口（供 Codemode 跨轮 `store()` / `load()` 支线回放）。 */
        readActiveMessages: (() -> List<UIMessage>)? = null,
        /** 可选的当前工具卡片读口（供 Codemode 读取落盘 `CodemodeApprovalGrant`）。 */
        readCurrentToolPart: ((messageId: String?, partIndex: Int) -> UIMessagePart.Tool?)? = null,
        conversation: Conversation? = null,
        requestEnd: Int? = null,
        readOnly: Boolean = false,
        disabledTools: Set<String> = emptySet(),
        dispatchCurrent: () -> Boolean = { true },
        resolveOriginNodeId: ((messageId: String?) -> Uuid?)? = null,
        /** 普通 API 主聊的上下文整理入口。其他调用方不传，也就不会得到 `manage_context`。 */
        editContext: (suspend (code: String) -> ContextEditOutcome)? = null,
    ): ChatToolSnapshot {
        val effectiveWorkspaceIds: List<Uuid> = conversation?.effectiveWorkspaceIds(settings) ?: assistant.workspaceIds
        val effectiveWorkspaceIdStrings: List<String> = effectiveWorkspaceIds.map { it.toString() }
        val boundWorkspaceId: String? = effectiveWorkspaceIdStrings.firstOrNull()
        val effectiveBindingId: String? = conversation?.effectiveWorkspaceBindingId(settings)
            ?: settings.workspaceBinding(assistant.id)
        val isMultiWorkspace: Boolean = effectiveWorkspaceIdStrings.size >= 2
        val effectiveAssistant: Assistant = if (assistant.workspaceIds == effectiveWorkspaceIds) {
            assistant
        } else {
            assistant.withWorkspaceIds(effectiveWorkspaceIds)
        }
        val overrides = settings.toolOverrides
        val toolTexts = texts.withToolNames { id -> BuiltinToolCatalog[id]?.resolvedName(overrides) }

        if (boundWorkspaceId != null && workspaceRepository.getById(boundWorkspaceId)?.mode == WorkspaceMode.FREEHAND) {
            val scope = if (workspaceCwdScoped) me.rerere.workspace.WorkspaceFilesScope.normalize(workspaceCwd) else null
            val primaryFreehandSlice = workspaceRuntimeGate.withSnapshot(boundWorkspaceId) { epochs ->
                val entity = checkNotNull(workspaceRepository.getById(boundWorkspaceId))
                check(entity.mode == WorkspaceMode.FREEHAND) { "工作区模式已变化，请重新发送。" }
                createWorkspaceToolSnapshot(
                    workspace = entity,
                    workspaceRepository = workspaceRepository,
                    cwd = workspaceCwd,
                    includeSubagent = false,
                    toolRunner = workspaceToolRunner,
                    loadWorkspace = workspaceRepository::getById,
                    overrides = overrides,
                    snapshotEpochs = epochs,
                    exposedTargets = emptySet(),
                    filesScope = scope,
                    texts = toolTexts,
                    disabledTools = if (isToolCapableChatModel(model) && entity.isFreehandCommandEnabled() &&
                        workspaceRepository.freehandCommandAvailable(entity, workspaceCwd, scope)
                    ) disabledTools else disabledTools + BuiltinToolIds.BASH,
                )
            }
            if (!isMultiWorkspace) {
                checkForbiddenNameConflicts(primaryFreehandSlice.tools, primaryFreehandSlice.forbidden)
                val entity = checkNotNull(primaryFreehandSlice.workspaceEntity)
                val singleBound = BoundWorkspace(
                    id = entity.id,
                    name = entity.name,
                    label = "${entity.name.trim().ifEmpty { "workspace" }}#${entity.id.take(8)}",
                    isPrimary = true,
                    slice = primaryFreehandSlice,
                )
                return ChatToolSnapshot(
                    tools = primaryFreehandSlice.tools,
                    bindings = buildToolBindings(primaryFreehandSlice.tools),
                    forbiddenWorkspaceToolNames = primaryFreehandSlice.forbidden.keys,
                    wirePolicy = primaryFreehandSlice.wirePolicy.copy(
                        toolOverridesFingerprint = toolOverridesFingerprint(overrides),
                        workspaceIds = listOf(entity.id),
                        policyEpochs = mapOf(entity.id to primaryFreehandSlice.policyEpoch),
                    ),
                    workspaceCapabilities = primaryFreehandSlice.capabilities,
                    toolCategories = primaryFreehandSlice.tools.associate { it.name to ToolCategory.WORKSPACE },
                    isCurrent = {
                        primaryFreehandSlice.isCurrent() &&
                            settingsStore.settingsFlow.value.toolOverrides == overrides
                    },
                    texts = texts,
                    globalTexts = globalTexts,
                    boundWorkspaces = listOf(singleBound),
                    workspaceBindingId = effectiveBindingId,
                )
            }

            // 多区 Freehand（主区 Freehand + N 附加区）：逐个独立持锁采集切片，统一收敛到 bash（带必填 workspace 枚举）
            data class FreehandSliceEntry(
                val id: String,
                val name: String,
                val isPrimary: Boolean,
                val slice: WorkspaceToolSnapshot,
                val commandTool: Tool?,
                val unavailableReason: String? = null,
            )

            val rawEntries = mutableListOf<FreehandSliceEntry>()
            val primaryEntity = checkNotNull(primaryFreehandSlice.workspaceEntity)
            rawEntries += FreehandSliceEntry(
                id = primaryEntity.id,
                name = primaryEntity.name,
                isPrimary = true,
                slice = primaryFreehandSlice,
                commandTool = primaryFreehandSlice.tools.singleOrNull(),
            )
            val bashWireName = BuiltinToolCatalog.require(BuiltinToolIds.BASH).resolvedName(overrides)
            val shellWireName = BuiltinToolCatalog.require(BuiltinToolIds.WORKSPACE_SHELL).resolvedName(overrides)
            val commandGloballyDisabled = !isToolCapableChatModel(model) ||
                bashWireName in disabledTools || BuiltinToolIds.BASH in disabledTools
            for (extraId in effectiveWorkspaceIdStrings.drop(1)) {
                rawEntries += try {
                    workspaceRuntimeGate.withSnapshot(extraId) { epochs ->
                        val extraEntity = workspaceRepository.getById(extraId)
                        if (extraEntity == null) {
                            FreehandSliceEntry(
                                id = extraId,
                                name = "workspace",
                                isPrimary = false,
                                slice = unavailableWorkspaceToolSlice(extraId, overrides, workspaceToolRunner, epochs, texts = toolTexts),
                                commandTool = null,
                                unavailableReason = "workspace missing",
                            )
                        } else if (extraEntity.mode == WorkspaceMode.FREEHAND) {
                            val remotePath = if (extraEntity.isSsh) workspaceRepository.remotePath(extraId) else null
                            val cmdTool = if (commandGloballyDisabled || shellWireName in disabledTools || extraEntity.isSandbox) null else {
                                buildExtraFreehandShellTool(
                                    workspace = extraEntity,
                                    workspaceRepository = workspaceRepository,
                                    toolRunner = workspaceToolRunner,
                                    caller = WorkspaceToolCaller.PARENT,
                                    loadWorkspace = workspaceRepository::getById,
                                    remotePath = remotePath,
                                )
                            }
                            val extraSlice = extraFreehandSlice(
                                entity = extraEntity,
                                shellTool = cmdTool,
                                epochs = epochs,
                                remotePath = remotePath,
                                overrides = overrides,
                                texts = toolTexts,
                                disabledTools = disabledTools,
                            )
                            FreehandSliceEntry(
                                id = extraId,
                                name = extraEntity.name,
                                isPrimary = false,
                                slice = extraSlice,
                                commandTool = cmdTool,
                                unavailableReason = if (!extraEntity.filesReady) "workspace not ready" else null,
                            )
                        } else {
                            val remotePath = if (extraEntity.isSsh) workspaceRepository.remotePath(extraId) else null
                            val extraSandboxCfg = if (extraEntity.isSandbox) workspaceRepository.sandboxConfig(extraId) else null
                            val extraSandboxPublicHost = if (extraEntity.isSandbox) workspaceRepository.sandboxEffectivePublicHost(extraId) else null
                            val extraSandboxPublicAccessEnabled = if (extraEntity.isSandbox) workspaceRepository.sandboxPublicAccessEnabled(extraId) else false
                            val extraSandboxViewToken = if (extraEntity.isSandbox) workspaceRepository.sandboxViewToken(extraId) else null
                            val extraSlice = createWorkspaceToolSnapshot(
                                workspace = extraEntity,
                                workspaceRepository = workspaceRepository,
                                cwd = null,
                                includeSubagent = false,
                                toolRunner = workspaceToolRunner,
                                caller = WorkspaceToolCaller.PARENT,
                                loadWorkspace = workspaceRepository::getById,
                                overrides = overrides,
                                snapshotEpochs = epochs,
                                exposedTargets = emptySet(),
                                filesScope = null,
                                remotePath = remotePath,
                                useSkillWireName = null,
                                texts = toolTexts,
                                childToolIds = setOf(BuiltinToolIds.WORKSPACE_SHELL),
                                disabledTools = if (commandGloballyDisabled) disabledTools + shellWireName else disabledTools,
                                sandboxWorkspaceDir = extraSandboxCfg?.normalizedWorkspaceDir(),
                                sandboxEffectivePublicHost = extraSandboxPublicHost,
                                sandboxPublicAccessEnabled = extraSandboxPublicAccessEnabled,
                                sandboxIdleMinutes = extraSandboxCfg?.effectiveIdleMinutes(),
                                sandboxAutoPause = extraSandboxCfg?.autoPause ?: true,
                                sandboxViewToken = extraSandboxViewToken,
                            )
                            val shellTool = if (extraEntity.effectiveCodemodeMode == CodemodeMode.ONLY) null
                            else extraSlice.tools.firstOrNull { it.workspaceIdentity?.stableId == BuiltinToolIds.WORKSPACE_SHELL }
                            FreehandSliceEntry(
                                id = extraId,
                                name = extraEntity.name,
                                isPrimary = false,
                                slice = extraSlice,
                                commandTool = shellTool,
                                unavailableReason = if (!extraEntity.filesReady) "workspace not ready" else null,
                            )
                        }
                    }
                } catch (_: WorkspaceDeviceConfigException) {
                    FreehandSliceEntry(
                        id = extraId,
                        name = "workspace",
                        isPrimary = false,
                        slice = unavailableWorkspaceToolSlice(extraId, overrides, workspaceToolRunner, texts = toolTexts),
                        commandTool = null,
                        unavailableReason = "device mount unavailable",
                    )
                } catch (_: WorkspaceUnavailableException) {
                    FreehandSliceEntry(
                        id = extraId,
                        name = "workspace",
                        isPrimary = false,
                        slice = unavailableWorkspaceToolSlice(extraId, overrides, workspaceToolRunner, blockedAtCapture = true, texts = toolTexts),
                        commandTool = null,
                        unavailableReason = "workspace closed or quarantined",
                    )
                }
            }
            val labelById = buildBoundWorkspaceLabels(rawEntries.map { it.id to it.name })
            val boundList = rawEntries.map { entry ->
                BoundWorkspace(
                    id = entry.id,
                    name = entry.name,
                    label = labelById.getValue(entry.id),
                    isPrimary = entry.isPrimary,
                    slice = entry.slice,
                    unavailableReason = entry.unavailableReason,
                )
            }
            val routedTargets = LinkedHashMap<String, Tool>()
            rawEntries.forEach { entry ->
                val targetTool = entry.commandTool ?: return@forEach
                routedTargets[labelById.getValue(entry.id)] = targetTool
            }
            val routedBashTool: Tool? = if (routedTargets.isNotEmpty()) {
                val baseBash = primaryFreehandSlice.tools.singleOrNull() ?: Tool(
                    name = bashWireName,
                    description = BuiltinToolCatalog.require(BuiltinToolIds.BASH).defaultDescription,
                    parameters = {
                        InputSchema.Obj(
                            properties = buildJsonObject {
                                put("command", buildJsonObject {
                                    put("type", "string")
                                    put("description", "Command or script to run")
                                })
                                put("timeout_s", buildJsonObject {
                                    put("type", "integer")
                                    put("minimum", 1)
                                    put("maximum", 86_400)
                                    put("description", "Command timeout in seconds. Defaults to 120.")
                                })
                            },
                            required = listOf("command"),
                            additionalProperties = false,
                        )
                    },
                    workspaceIdentity = routedTargets.values.first().workspaceIdentity,
                    execute = { emptyList() },
                )
                buildRoutedMultiWorkspaceTool(
                    wireName = bashWireName,
                    baseTool = baseBash,
                    targetsByLabel = routedTargets,
                    fromFreehandBash = true,
                )
            } else null
            val finalTools = listOfNotNull(routedBashTool)
            val mergedForbidden = LinkedHashMap<String, String>()
            boundList.forEach { bw ->
                bw.slice.forbidden.forEach { (w, s) ->
                    if (w != routedBashTool?.name) mergedForbidden.putIfAbsent(w, s)
                }
            }
            checkForbiddenNameConflicts(finalTools, mergedForbidden)
            val promptInfos = boundList.map { bw ->
                val e = bw.slice.workspaceEntity
                val hasCmd = bw.label in routedTargets
                BoundWorkspacePromptInfo(
                    workspaceId = bw.id,
                    workspaceName = bw.name,
                    label = bw.label,
                    isPrimary = bw.isPrimary,
                    remoteEnabled = e?.remoteEnabled == true,
                    remotePath = bw.slice.capabilities.remotePath,
                    freehandMode = e?.mode == WorkspaceMode.FREEHAND,
                    filesReady = e?.filesReady == true,
                    shellReady = e?.shellReady == true,
                    unavailableReason = bw.unavailableReason,
                    cwd = if (bw.isPrimary) workspaceCwd else null,
                    filesScope = if (bw.isPrimary) scope else null,
                    exposedTargets = emptySet(),
                    availableToolNames = if (hasCmd && routedBashTool != null) mapOf(BuiltinToolIds.BASH to routedBashTool.name) else emptyMap(),
                    rootfsEnvironment = bw.slice.capabilities.rootfsEnvironment,
                    backendKind = bw.slice.capabilities.backendKind,
                    sandboxWorkspaceDir = bw.slice.capabilities.sandboxWorkspaceDir,
                    sandboxEffectivePublicHost = bw.slice.capabilities.sandboxEffectivePublicHost,
                    sandboxPublicAccessEnabled = bw.slice.capabilities.sandboxPublicAccessEnabled,
                    sandboxIdleMinutes = bw.slice.capabilities.sandboxIdleMinutes,
                    sandboxAutoPause = bw.slice.capabilities.sandboxAutoPause,
                )
            }
            return ChatToolSnapshot(
                tools = finalTools,
                bindings = buildToolBindings(finalTools),
                forbiddenWorkspaceToolNames = mergedForbidden.keys,
                wirePolicy = primaryFreehandSlice.wirePolicy.copy(
                    forbiddenWireNames = mergedForbidden.keys,
                    freehandCommandName = routedBashTool?.name,
                    freehandWorkspaceLabels = routedTargets.keys.takeIf { it.isNotEmpty() },
                    toolOverridesFingerprint = toolOverridesFingerprint(overrides),
                    workspaceIds = effectiveWorkspaceIdStrings,
                    policyEpochs = boundList.associate { it.id to it.slice.policyEpoch },
                ),
                workspaceCapabilities = primaryFreehandSlice.capabilities.copy(
                    availableToolNames = routedBashTool?.let { mapOf(BuiltinToolIds.BASH to it.name) }.orEmpty(),
                    boundWorkspaces = promptInfos,
                ),
                toolCategories = finalTools.associate { it.name to ToolCategory.WORKSPACE },
                isCurrent = {
                    boundList.all { it.slice.isCurrent() } &&
                        settingsStore.settingsFlow.value.toolOverrides == overrides
                },
                texts = texts,
                globalTexts = globalTexts,
                boundWorkspaces = boundList,
                workspaceBindingId = effectiveBindingId,
                routedWorkspaceTools = routedBashTool?.let { mapOf(it.name to routedTargets) }.orEmpty(),
            )
        }
        // 技能与 workspace 元数据每轮只取一次（单次扫描同时收集 frontmatter 与已启用技能文件摘要）
        val skillCatalog = skillManager.catalogSnapshot(
            readOnly = readOnly,
            enabled = effectiveAssistant.enabledSkills,
        )
        val allSkills = skillCatalog.skills
        // 绑定归属权威：Conversation.effectiveWorkspaceIds(settings)（未锁时等同助手有序列表）。
        val legacyWorkspace = boundWorkspaceId != null &&
            (conversation == null || effectiveAssistant.subagents.legacyWorkspaceId == boundWorkspaceId)
        val collaboration = conversation?.resolveCollaboration(effectiveAssistant, null) ?: effectiveAssistant.collaboration
        val boundBoard = if (conversation == null || boards == null) null else {
            boards.effectiveBoardId(conversation.id.toString(), effectiveAssistant.id.toString())?.let { boards.getBoard(it) }
        }
        val legacyBoard = boundBoard != null && (conversation?.automaticCollaboration(effectiveAssistant) ?: (effectiveAssistant.collaboration == null))
        val canDispatch = !legacyBoard && (conversation?.canDispatchSubagents(effectiveAssistant)
            ?: true)
        val allowGeneric = canDispatch && (conversation?.allowsGenericSubagent(effectiveAssistant) ?: true)
        val allowNamed = canDispatch && (collaboration == null || collaboration.mode == CollaborationMode.SOLO) &&
            (conversation?.specialistDispatch(effectiveAssistant) ?: true)
        val host = WorkspaceSubagentHost(
            approveWorkspace = { name, id, args ->
                (conversation?.id ?: conversationId)?.let { approvals.workspaceAction(it.toString(), name, id, args) } == true
            },
            conversationId = conversation?.id ?: conversationId,
            generationHandler = generationLoop,
            settingsStore = settingsStore,
            reminderTransformer = workspaceReminderTransformer,
            context = context,
            parentAssistant = effectiveAssistant,
            parentModel = model,
            cwd = workspaceCwd,
            texts = toolTexts,
            allowGeneric = allowGeneric,
            allowNamed = allowNamed,
            allowedPresetIds = collaboration?.enabledSpecialistIds,
            workerTools = if (conversation == null) null else { workerModel ->
                val work = checkNotNull(currentCoroutineContext()[WorkRun])
                val helper = if (work.config.allowRedispatch) {
                    val route = CompanionRoute(conversation, effectiveAssistant, boundBoard, subagentPresetRepository?.list()?.presets.orEmpty(), settings)
                    specialists.directory(route, workerModel, null, dispatch = false, delegatedBy = work.task.role) {
                        dispatchCurrent()
                    }.tool
                } else null
                work.communicationTools(settings, effectiveAssistant) + listOfNotNull(helper)
            },
            externalTools = { options, preset ->
                val live = settingsStore.settingsFlow.value
                val liveEffective = conversation?.effectiveAssistant(live)
                    ?: checkNotNull(live.getAssistantById(effectiveAssistant.id))
                val liveWorkspaceIds = conversation?.effectiveWorkspaceIds(live) ?: liveEffective.workspaceIds
                check(liveEffective.enabled && liveEffective.subagents == effectiveAssistant.subagents &&
                    liveEffective.memoryId == effectiveAssistant.memoryId && liveWorkspaceIds == effectiveWorkspaceIds)
                specialists.workerTools(
                    live, liveEffective, options, preset, (conversation?.id ?: conversationId)?.toString(),
                    conversationSnapshot = conversation,
                ) {
                    dispatchCurrent()
                }
            },
            dispatchCurrent = dispatchCurrent,
        )
        val availableSkillTools = skillCatalog.enabledSkills
        val useSkillWireName = if (availableSkillTools.isNotEmpty()) {
            BuiltinToolCatalog.require(BuiltinToolIds.USE_SKILL).resolvedName(overrides).takeUnless { it in disabledTools }
        } else {
            null
        }
        val pseudoIo = PseudoIoNames.of(overrides).takeIf { LocalToolOption.PseudoIo in assistant.localTools }
        val nonWorkspacePlaceholders = builtinToolPlaceholders(
            cwd = workspaceCwd,
            skillsXml = formatAvailableSkillsXml(
                allSkills
                    .filter { it.name in assistant.enabledSkills }
                    .map { it.name to it.description }
            ),
            texts = toolTexts,
        ) + mapOf(
            "read_tool" to PseudoIoNames.of(overrides).read,
            "write_tool" to PseudoIoNames.of(overrides).write,
        )

        // workspace 切片整体在 withSnapshot 准入锁内装配：锁内最新 DB 行 +
        // 同时刻双 epoch + 工具/守卫/禁用别名/wire 策略一次物化，不在锁外拼接。
        val backgroundContext: WorkspaceBackgroundContext? = if (
            conversation != null &&
            !readOnly &&
            conversation.cliSession == null &&
            backgroundShellManager != null
        ) {
            WorkspaceBackgroundContext(
                manager = backgroundShellManager,
                conversationId = conversation.id,
                generation = conversation.generation,
                bindingId = effectiveBindingId,
                resolveOriginNodeId = resolveOriginNodeId ?: { msgId ->
                    if (msgId != null) {
                        conversation.messageNodes.lastOrNull { node ->
                            node.messages.any { m -> m.id.toString() == msgId }
                        }?.id ?: conversation.messageNodes.lastOrNull()?.id
                    } else {
                        conversation.messageNodes.lastOrNull()?.id
                    }
                },
            )
        } else null
        val scopeResult = if (workspaceCwdScoped) {
            runCatching { me.rerere.workspace.WorkspaceFilesScope.normalize(workspaceCwd) }
        } else Result.success(null)
        val slice = boundWorkspaceId?.let { workspaceId ->
            try {
                workspaceRuntimeGate.withSnapshot(workspaceId) { epochs ->
                    val entity = workspaceRepository.getById(workspaceId)
                    if (entity == null) {
                        // 绑定还在但行缺失：空能力面 + 全禁 wire 策略，不能回落
                        // null（那会让提示层回退到旧式固定清单推荐禁用工具）。
                        unavailableWorkspaceToolSlice(
                            workspaceId = workspaceId,
                            overrides = overrides,
                            toolRunner = workspaceToolRunner,
                            snapshotEpochs = epochs,
                            texts = toolTexts,
                        )
                    } else if (scopeResult.isFailure) {
                        // Invalid cwd under the switch fails closed, never widens to the whole workspace.
                        unavailableWorkspaceToolSlice(
                            workspaceId = workspaceId,
                            overrides = overrides,
                            toolRunner = workspaceToolRunner,
                            snapshotEpochs = epochs,
                            texts = toolTexts,
                        )
                    } else {
                        val filesScope = scopeResult.getOrNull()
                        val targets = if (readOnly) workspaceRepository.previewMountTargets(entity, filesScope)
                            else workspaceRepository.executionMountTargets(entity, filesScope)
                        val remotePath = if (entity.isSsh) workspaceRepository.remotePath(workspaceId) else null
                        val sandboxCfg = if (entity.isSandbox) workspaceRepository.sandboxConfig(workspaceId) else null
                        val sandboxPublicHost = if (entity.isSandbox) workspaceRepository.sandboxEffectivePublicHost(workspaceId) else null
                        val sandboxPublicAccessEnabled = if (entity.isSandbox) workspaceRepository.sandboxPublicAccessEnabled(workspaceId) else false
                        val sandboxViewToken = if (entity.isSandbox) workspaceRepository.sandboxViewToken(workspaceId) else null
                        createWorkspaceToolSnapshot(
                            workspace = entity,
                            workspaceRepository = workspaceRepository,
                            cwd = workspaceCwd,
                            subagentHost = host,
                            includeSubagent = canDispatch && legacyWorkspace,
                            toolRunner = workspaceToolRunner,
                            caller = WorkspaceToolCaller.PARENT,
                            loadWorkspace = { id -> workspaceRepository.getById(id) },
                            overrides = overrides,
                            placeholders = builtinToolPlaceholders(
                                cwd = workspaceCwd,
                                skillsXml = nonWorkspacePlaceholders["skills"].orEmpty(),
                                workspaceName = entity.name,
                                extraMounts = workspaceMountPromptLines(
                                    exposedTargets = targets,
                                    canReadFiles = !entity.remoteEnabled || WorkspaceToolEnablement.tryParse(entity.toolEnablement)
                                        ?.toolEnabled(BuiltinToolIds.WORKSPACE_READ_FILE) == true,
                                    remoteEnabled = entity.remoteEnabled,
                                    texts = toolTexts,
                                ),
                                texts = toolTexts,
                            ),
                            snapshotEpochs = epochs,
                            exposedTargets = targets,
                            filesScope = filesScope,
                            remotePath = remotePath,
                            useSkillWireName = useSkillWireName,
                            texts = toolTexts,
                            disabledTools = disabledTools,
                            backgroundContext = backgroundContext,
                            sandboxWorkspaceDir = sandboxCfg?.normalizedWorkspaceDir(),
                            sandboxEffectivePublicHost = sandboxPublicHost,
                            sandboxPublicAccessEnabled = sandboxPublicAccessEnabled,
                            sandboxIdleMinutes = sandboxCfg?.effectiveIdleMinutes(),
                            sandboxAutoPause = sandboxCfg?.autoPause ?: true,
                            sandboxViewToken = sandboxViewToken,
                        )
                    }
                }
            } catch (_: WorkspaceDeviceConfigException) {
                // An active device source/permission disappeared: do not issue a partial schema.
                unavailableWorkspaceToolSlice(
                    workspaceId = workspaceId,
                    overrides = overrides,
                    toolRunner = workspaceToolRunner,
                    texts = toolTexts,
                )
            } catch (closed: WorkspaceUnavailableException) {
                // closed/quarantined：快照读 fail-fast（quarantine 不无限挂起）→
                // 同样产空能力面 + 全禁策略的显式不可用切片。
                unavailableWorkspaceToolSlice(
                    workspaceId = workspaceId,
                    overrides = overrides,
                    toolRunner = workspaceToolRunner,
                    blockedAtCapture = true,
                    texts = toolTexts,
                )
            }
        }

        check(slice?.workspaceEntity?.mode != WorkspaceMode.FREEHAND) { "工作区模式已变化，请重新发送。" }

        // 多区时逐个独立持锁收集附加工作区切片（绝不嵌套持多把 gate 锁）。
        data class NormalSliceEntry(
            val id: String,
            val name: String,
            val isPrimary: Boolean,
            val slice: WorkspaceToolSnapshot,
            val unavailableReason: String? = null,
            val subagentIdentity: me.rerere.ai.ui.WorkspaceToolIdentity? = null,
        )

        val rawBoundEntries = mutableListOf<NormalSliceEntry>()
        if (boundWorkspaceId != null && slice != null) {
            val primaryUnavailable = when {
                slice.workspaceEntity == null -> "workspace missing or unavailable"
                scopeResult.isFailure -> "invalid working directory scope"
                !slice.workspaceEntity.filesReady -> "workspace not ready"
                else -> null
            }
            val primarySubagentId = slice.tools.firstOrNull { it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT }?.workspaceIdentity
                ?: slice.workspaceEntity?.takeIf { it.filesReady && it.mode != WorkspaceMode.FREEHAND }?.let { ent ->
                    workspaceToolIdentity(
                        workspace = ent,
                        stableId = BuiltinToolIds.SUBAGENT,
                        toolRunner = workspaceToolRunner,
                        sandboxToken = if (ent.isSandbox) workspaceRepository.sandboxViewToken(ent.id) else null,
                    )
                }
            rawBoundEntries += NormalSliceEntry(
                id = boundWorkspaceId,
                name = slice.workspaceEntity?.name.orEmpty().ifBlank { "workspace" },
                isPrimary = true,
                slice = slice,
                unavailableReason = primaryUnavailable,
                subagentIdentity = primarySubagentId,
            )
            if (isMultiWorkspace) {
                for (extraId in effectiveWorkspaceIdStrings.drop(1)) {
                    rawBoundEntries += try {
                        workspaceRuntimeGate.withSnapshot(extraId) { epochs ->
                            val extraEntity = workspaceRepository.getById(extraId)
                            if (extraEntity == null) {
                                NormalSliceEntry(
                                    id = extraId,
                                    name = "workspace",
                                    isPrimary = false,
                                    slice = unavailableWorkspaceToolSlice(
                                        workspaceId = extraId,
                                        overrides = overrides,
                                        toolRunner = workspaceToolRunner,
                                        snapshotEpochs = epochs,
                                        texts = toolTexts,
                                    ),
                                    unavailableReason = "workspace missing",
                                )
                            } else if (extraEntity.mode == WorkspaceMode.FREEHAND) {
                                val remotePath = if (extraEntity.isSsh) workspaceRepository.remotePath(extraId) else null
                                val rawShell = if (extraEntity.isSandbox) null else buildExtraFreehandShellTool(
                                    workspace = extraEntity,
                                    workspaceRepository = workspaceRepository,
                                    toolRunner = workspaceToolRunner,
                                    caller = WorkspaceToolCaller.PARENT,
                                    loadWorkspace = { id -> workspaceRepository.getById(id) },
                                    remotePath = remotePath,
                                )?.let { raw ->
                                    listOf(raw).applyBuiltinOverrides(
                                        overrides = overrides,
                                        placeholders = builtinToolPlaceholders(
                                            cwd = null,
                                            skillsXml = nonWorkspacePlaceholders["skills"].orEmpty(),
                                            workspaceName = extraEntity.name,
                                            texts = toolTexts,
                                        ),
                                        remoteEnabled = extraEntity.isSsh,
                                        texts = toolTexts,
                                    ).first().takeUnless { it.name in disabledTools }
                                }
                                val extraSlice = extraFreehandSlice(
                                    entity = extraEntity,
                                    shellTool = rawShell,
                                    epochs = epochs,
                                    remotePath = remotePath,
                                    overrides = overrides,
                                    texts = toolTexts,
                                    disabledTools = disabledTools,
                                )
                                NormalSliceEntry(
                                    id = extraId,
                                    name = extraEntity.name,
                                    isPrimary = false,
                                    slice = extraSlice,
                                    unavailableReason = if (!extraEntity.filesReady) "workspace not ready" else null,
                                )
                            } else {
                                val extraTargets = if (readOnly) workspaceRepository.previewMountTargets(extraEntity, null)
                                else workspaceRepository.executionMountTargets(extraEntity, null)
                                val extraRemotePath = if (extraEntity.isSsh) workspaceRepository.remotePath(extraId) else null
                                val extraSandboxCfg = if (extraEntity.isSandbox) workspaceRepository.sandboxConfig(extraId) else null
                                val extraSandboxPublicHost = if (extraEntity.isSandbox) workspaceRepository.sandboxEffectivePublicHost(extraId) else null
                                val extraSandboxPublicAccessEnabled = if (extraEntity.isSandbox) workspaceRepository.sandboxPublicAccessEnabled(extraId) else false
                                val extraSandboxViewToken = if (extraEntity.isSandbox) workspaceRepository.sandboxViewToken(extraId) else null
                                val extraSlice = createWorkspaceToolSnapshot(
                                    workspace = extraEntity,
                                    workspaceRepository = workspaceRepository,
                                    cwd = null,
                                    subagentHost = null,
                                    includeSubagent = false,
                                    toolRunner = workspaceToolRunner,
                                    caller = WorkspaceToolCaller.PARENT,
                                    loadWorkspace = { id -> workspaceRepository.getById(id) },
                                    overrides = overrides,
                                    placeholders = builtinToolPlaceholders(
                                        cwd = null,
                                        skillsXml = nonWorkspacePlaceholders["skills"].orEmpty(),
                                        workspaceName = extraEntity.name,
                                        extraMounts = workspaceMountPromptLines(
                                            exposedTargets = extraTargets,
                                            canReadFiles = !extraEntity.remoteEnabled || WorkspaceToolEnablement.tryParse(extraEntity.toolEnablement)
                                                ?.toolEnabled(BuiltinToolIds.WORKSPACE_READ_FILE) == true,
                                            remoteEnabled = extraEntity.remoteEnabled,
                                            texts = toolTexts,
                                        ),
                                        texts = toolTexts,
                                    ),
                                    snapshotEpochs = epochs,
                                    exposedTargets = extraTargets,
                                    filesScope = null,
                                    remotePath = extraRemotePath,
                                    useSkillWireName = null,
                                    texts = toolTexts,
                                    disabledTools = disabledTools,
                                    backgroundContext = backgroundContext,
                                    sandboxWorkspaceDir = extraSandboxCfg?.normalizedWorkspaceDir(),
                                    sandboxEffectivePublicHost = extraSandboxPublicHost,
                                    sandboxPublicAccessEnabled = extraSandboxPublicAccessEnabled,
                                    sandboxIdleMinutes = extraSandboxCfg?.effectiveIdleMinutes(),
                                    sandboxAutoPause = extraSandboxCfg?.autoPause ?: true,
                                    sandboxViewToken = extraSandboxViewToken,
                                )
                                val extraSubagentId = if (extraEntity.filesReady && extraEntity.mode != WorkspaceMode.FREEHAND &&
                                    extraEntity.isToolEnabled(BuiltinToolIds.SUBAGENT)
                                ) {
                                    workspaceToolIdentity(
                                        workspace = extraEntity,
                                        stableId = BuiltinToolIds.SUBAGENT,
                                        toolRunner = workspaceToolRunner,
                                        sandboxToken = extraSandboxViewToken,
                                    )
                                } else null
                                NormalSliceEntry(
                                    id = extraId,
                                    name = extraEntity.name,
                                    isPrimary = false,
                                    slice = extraSlice,
                                    unavailableReason = if (!extraEntity.filesReady) "workspace not ready" else null,
                                    subagentIdentity = extraSubagentId,
                                )
                            }
                        }
                    } catch (_: WorkspaceDeviceConfigException) {
                        NormalSliceEntry(
                            id = extraId,
                            name = "workspace",
                            isPrimary = false,
                            slice = unavailableWorkspaceToolSlice(
                                workspaceId = extraId,
                                overrides = overrides,
                                toolRunner = workspaceToolRunner,
                                texts = toolTexts,
                            ),
                            unavailableReason = "device mount unavailable",
                        )
                    } catch (_: WorkspaceUnavailableException) {
                        NormalSliceEntry(
                            id = extraId,
                            name = "workspace",
                            isPrimary = false,
                            slice = unavailableWorkspaceToolSlice(
                                workspaceId = extraId,
                                overrides = overrides,
                                toolRunner = workspaceToolRunner,
                                blockedAtCapture = true,
                                texts = toolTexts,
                            ),
                            unavailableReason = "workspace closed or quarantined",
                        )
                    }
                }
            }
        }
        val labelById = buildBoundWorkspaceLabels(rawBoundEntries.map { it.id to it.name })
        val boundWorkspacesList: List<BoundWorkspace> = rawBoundEntries.map { entry ->
            BoundWorkspace(
                id = entry.id,
                name = entry.name,
                label = labelById.getValue(entry.id),
                isPrimary = entry.isPrimary,
                slice = entry.slice,
                unavailableReason = entry.unavailableReason,
                subagentIdentity = entry.subagentIdentity,
            )
        }

        val legacyDefaults = if (legacyWorkspace) {
            slice?.workspaceEntity ?: boundWorkspaceId?.let { workspaceRepository.getById(it) }
        } else null
        val defaults = effectiveAssistant.subagents.genericDefaultsFor(legacyDefaults)
        val genericWorker = if (conversation != null && canDispatch && allowGeneric && isToolCapableChatModel(model) &&
            BuiltinToolCatalog.require(BuiltinToolIds.SUBAGENT).resolvedName(overrides) !in disabledTools &&
            slice?.tools.orEmpty().none { it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT }
        ) {
            val tool = createGenericSubagentTool(
                host = host,
                defaults = defaults,
                workspace = slice?.workspaceEntity,
                repository = workspaceRepository,
                filesScope = scopeResult.getOrNull(),
                boundWorkspaces = boundWorkspacesList,
            )
            tool.withBuiltinConcurrency(settings.toolExecution).applyBuiltinOverride(
                overrides, defaultDescriptionOverride = { tool.description }, texts = toolTexts,
            )
        } else null
        val workspaceSlice = if (genericWorker != null && slice != null) {
            val forbidden = slice.forbidden.filterNot { (name, id) ->
                id == BuiltinToolIds.SUBAGENT && name == genericWorker.name
            }
            slice.copy(forbidden = forbidden, wirePolicy = slice.wirePolicy.copy(forbiddenWireNames = forbidden.keys))
        } else slice
        val workerRoles = buildMap {
            if (allowGeneric) put(WorkspaceSubagentPresets.DEFAULT_AGENT, "subagent")
            if (allowNamed && legacyDefaults != null && genericWorker == null) {
                for (role in captureSubagentCatalog(legacyDefaults, host).available) {
                    put(role.key, role.workerRole())
                }
            }
        }
        fun dispatchIdentities(): Map<String, (JsonElement) -> String?> {
            if (conversation == null) return emptyMap()
            val worker = genericWorker ?: workspaceSlice?.tools?.singleOrNull {
                it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT
            } ?: return emptyMap()
            val identity = listOf(
                if (genericWorker != null) "text" else "workspace",
                conversation.id, effectiveAssistant.id, effectiveAssistant.subagents.revision, conversation.subagents.revision,
                allowGeneric, defaults, legacyDefaults?.id, legacyDefaults?.subagentModelId, legacyDefaults?.subagentAllowContext,
                legacyDefaults?.remoteEnabled, legacyDefaults?.toolApprovals, model.id, model.modelId,
                worker.workspaceIdentity?.viewFingerprint, worker.workspaceIdentity?.implementationId,
                worker.workspaceIdentity?.activationEpoch, legacyDefaults?.effectiveCodemodeMode,
                legacyDefaults?.resolvedCodemodeApproval, collaboration?.mode, collaboration?.enabledSpecialistIds,
                effectiveBindingId,
            ).joinToString("\u0000")
            return mapOf(worker.name to { args ->
                val obj = args as? kotlinx.serialization.json.JsonObject
                val key = obj?.subagentString("agent") ?: WorkspaceSubagentPresets.DEFAULT_AGENT
                val requestedWs = obj?.subagentString(WORKSPACE_ROUTED_PARAM)?.trim()?.takeIf { it.isNotEmpty() }
                val targetBound = if (isMultiWorkspace) {
                    if (requestedWs == null) boundWorkspacesList.firstOrNull()
                    else boundWorkspacesList.firstOrNull { it.label == requestedWs }
                } else {
                    if (requestedWs != null) return@to null
                    boundWorkspacesList.firstOrNull()
                }
                if (isMultiWorkspace && targetBound == null) return@to null
                val targetEntity = targetBound?.slice?.workspaceEntity
                if (isMultiWorkspace && targetBound != null) {
                    if (targetEntity == null || !targetEntity.filesReady ||
                        targetEntity.mode == WorkspaceMode.FREEHAND ||
                        (!targetBound.isPrimary && !targetEntity.isToolEnabled(BuiltinToolIds.SUBAGENT))
                    ) return@to null
                }
                val targetFingerprint = if (targetBound != null) {
                    listOf(
                        targetBound.id,
                        targetBound.label,
                        targetEntity?.mode,
                        targetBound.slice.viewFingerprint,
                        targetBound.slice.policyEpoch,
                        targetEntity?.remoteEnabled,
                        targetEntity?.toolApprovals,
                        targetEntity?.toolEnablement,
                        targetEntity?.effectiveCodemodeMode,
                        targetEntity?.resolvedCodemodeApproval,
                        targetBound.subagentIdentity?.implementationId,
                        targetBound.subagentIdentity?.activationEpoch,
                    ).joinToString("\u0001")
                } else {
                    boundWorkspaceId.orEmpty()
                }
                workerRoles[key]?.let { role ->
                    val actor = if (role == "subagent") "expert:$GENERIC_EXPERT_ID" else role
                    val policy = ContextJournal.policy(conversation.id, actor).copy(compressionHint = null)
                    "$identity\u0000$role\u0000$targetFingerprint\u0000$policy"
                }
            })
        }

        // 非 workspace 工具各自过一次 Override（不与切片混批）：顺序保持
        // 旧装配序，workspace 切片插在原位置（recentChats 之后、skills 之前）。
        val headTools = buildList {
            if (effectiveAssistant.enableMemory) {
                addAll(buildMemoryTools(memoryRepository, effectiveAssistant.memoryId))
            }
            if (shouldUseExternalWebSearch(effectiveAssistant, model)) {
                addAll(createSearchTools(settings))
            }
            addAll(localTools.getTools(effectiveAssistant.localTools))
            if (editContext != null) add(buildManageContextTool(editContext))
            if (effectiveAssistant.enableRecentChatsReference) {
                addAll(createConversationTools(conversationRepository, effectiveAssistant.id))
            }
        }.applyBuiltinConcurrency(settings.toolExecution)
            .applyBuiltinOverrides(overrides, nonWorkspacePlaceholders, defaultDescriptionOverride = { id ->
                if (id == BuiltinToolIds.MANAGE_CONTEXT && !effectiveAssistant.followContextEdits) {
                    toolTexts.originalChatDescription()
                } else null
            }, texts = toolTexts) + listOfNotNull(genericWorker)

        val skillTargets = workspaceSlice?.capabilities?.exposedTargets.orEmpty()
        val effectiveSkillPlaceholders = nonWorkspacePlaceholders + mapOf(
            "skills" to formatEffectiveSkillsXml(
                allSkills.filter { it.name in effectiveAssistant.enabledSkills }, skillTargets,
            ),
        )
        var skillVersions = emptyMap<String, String>()
        val skillTools = buildList {
            if (availableSkillTools.isNotEmpty()) {
                addAll(
                    buildSkillToolsFromCatalog(
                        available = availableSkillTools,
                        digests = skillCatalog.fileDigests,
                        exposedTargets = skillTargets,
                        onIssued = { skillVersions = it },
                    )
                )
            }
            if (QUBAGU_RULES_SKILL in effectiveAssistant.enabledSkills) {
                addAll(
                    createQubaguRuleTools(
                        engine = qubagu,
                        config = { settingsStore.settingsFlow.value.qubagu },
                        savePacks = { packs -> settingsStore.update { it.copy(qubagu = it.qubagu.copy(packs = packs)) } },
                    )
                )
            }
        }.applyBuiltinConcurrency(settings.toolExecution)
            .applyBuiltinOverrides(overrides, effectiveSkillPlaceholders, texts = toolTexts)

        val skillIdentities = if (conversation == null || useSkillWireName == null || skillVersions.isEmpty()) emptyMap()
            else mapOf(useSkillWireName to { args: JsonElement ->
                val name = (args as? kotlinx.serialization.json.JsonObject)?.subagentString("name")
                skillVersions[name]?.let { "skill:$name:$it" }
            })
        val (mcpCapturedSettings, mcpRawEntries) = mcpManager.captureLiveTools(effectiveAssistant)
        val mcpToolList = mcpRawEntries.byWireName().map { (name, issued) ->
            val tool = issued.tool
            Tool(
                name = name,
                description = tool.description.orEmpty(),
                parameters = { tool.inputSchema },
                needsApproval = { tool.needsApproval },
                prepareApprovalMetadata = {
                    buildJsonObject {
                        put(TOOL_REVIEW, externalReview(settings.mcpRecipient(issued.serverId, issued.serverName), tool.name))
                    }
                },
                execute = { mcpManager.callTool(effectiveAssistant.id, issued, it.jsonObject) },
                concurrency = if (tool.isParallel) ToolConcurrency.Parallel else ToolConcurrency.Exclusive,
            )
        }.applyBuiltinConcurrency(settings.toolExecution)
            .applyBuiltinOverrides(overrides, effectiveSkillPlaceholders, texts = toolTexts)

        val mcpIdentities = if (conversation == null) emptyMap() else {
            mcpToolList.mapIndexed { index, tool ->
                val issued = mcpRawEntries[index]
                val destination = "mcp:${issued.serverId}:${issued.tool.name}:${issued.authorization}"
                tool.name to { _: JsonElement -> destination }
            }.toMap()
        }

        // 单区完全保留原工具与旧 schema；多区合并同 wire 名工具并注入必填 workspace 枚举路由。
        val routedWorkspaceToolsMap = LinkedHashMap<String, Map<String, Tool>>()
        val requiredWorkspaceEnumByWireName = LinkedHashMap<String, Set<String>>()
        val workspaceTools: List<Tool> = if (!isMultiWorkspace) {
            (workspaceSlice?.tools ?: emptyList()).applyBuiltinConcurrency(settings.toolExecution)
        } else {
            val topTargetsByWireName = LinkedHashMap<String, LinkedHashMap<String, Tool>>()
            var primarySubagentTool: Tool? = null
            for (bw in boundWorkspacesList) {
                val entity = bw.slice.workspaceEntity
                // 附加区 Codemode ONLY 不露顶层（只进 Codemode 脚本）
                if (!bw.isPrimary && entity?.effectiveCodemodeMode == CodemodeMode.ONLY) continue
                for (tool in bw.slice.tools) {
                    val sid = tool.workspaceIdentity?.stableId
                    if (sid == BuiltinToolIds.SUBAGENT) {
                        if (bw.isPrimary) {
                            primarySubagentTool = wrapLegacySubagentForMultiWorkspace(
                                primaryTool = tool,
                                host = host,
                                defaults = defaults,
                                repository = workspaceRepository,
                                boundWorkspaces = boundWorkspacesList,
                            )
                        }
                        continue
                    }
                    topTargetsByWireName.getOrPut(tool.name) { LinkedHashMap() }[bw.label] = tool
                }
            }
            buildList {
                for ((wireName, targetsByLabel) in topTargetsByWireName) {
                    routedWorkspaceToolsMap[wireName] = targetsByLabel
                    requiredWorkspaceEnumByWireName[wireName] = targetsByLabel.keys.toSet()
                    add(buildRoutedMultiWorkspaceTool(wireName, targetsByLabel.values.first(), targetsByLabel))
                }
                primarySubagentTool?.let(::add)
            }.applyBuiltinConcurrency(settings.toolExecution)
        }

        val mergedForbiddenMap: Map<String, String>? = if (!isMultiWorkspace) {
            workspaceSlice?.forbidden
        } else {
            val exposedWorkspaceWireNames = workspaceTools.mapTo(HashSet()) { it.name } +
                listOfNotNull(genericWorker?.name)
            LinkedHashMap<String, String>().apply {
                for (bw in boundWorkspacesList) {
                    for ((wireName, sid) in bw.slice.forbidden) {
                        if (wireName !in exposedWorkspaceWireNames) {
                            putIfAbsent(wireName, sid)
                        }
                    }
                }
            }
        }

        val allSlicesCurrent: () -> Boolean = {
            if (!isMultiWorkspace) {
                workspaceSlice?.isCurrent?.invoke() ?: true
            } else {
                boundWorkspacesList.all { it.slice.isCurrent() }
            }
        }
        val capturedPolicyEpochs = boundWorkspacesList.associate { it.id to it.slice.policyEpoch }

        fun buildPromptInfos(
            codemodeCallableByWorkspace: Map<String, Map<String, String>> = emptyMap(),
            activeRoutedMap: Map<String, Map<String, Tool>> = routedWorkspaceToolsMap,
            topLevelSubagentWireName: String? = null,
        ): List<BoundWorkspacePromptInfo> = boundWorkspacesList.map { bw ->
            val entity = bw.slice.workspaceEntity
            val directMap = LinkedHashMap<String, String>()
            for (tool in bw.slice.tools) {
                val sid = tool.workspaceIdentity?.stableId ?: continue
                if (sid == BuiltinToolIds.SUBAGENT) continue
                if (bw.label in activeRoutedMap[tool.name].orEmpty()) {
                    directMap[sid] = tool.name
                }
            }
            if (bw.isPrimary && topLevelSubagentWireName != null) {
                directMap[BuiltinToolIds.SUBAGENT] = topLevelSubagentWireName
            }
            BoundWorkspacePromptInfo(
                workspaceId = bw.id,
                workspaceName = bw.name,
                label = bw.label,
                isPrimary = bw.isPrimary,
                remoteEnabled = entity?.remoteEnabled == true,
                remotePath = bw.slice.capabilities.remotePath,
                freehandMode = entity?.mode == WorkspaceMode.FREEHAND,
                filesReady = entity?.filesReady == true,
                shellReady = entity?.shellReady == true,
                unavailableReason = bw.unavailableReason,
                cwd = if (bw.isPrimary) workspaceCwd else null,
                filesScope = if (bw.isPrimary) scopeResult.getOrNull() else null,
                exposedTargets = bw.slice.capabilities.exposedTargets,
                availableToolNames = directMap,
                rootfsEnvironment = bw.slice.capabilities.rootfsEnvironment,
                codemodeMode = entity?.effectiveCodemodeMode ?: CodemodeMode.OFF,
                codemodeCallableTools = codemodeCallableByWorkspace[bw.id].orEmpty(),
                backendKind = bw.slice.capabilities.backendKind,
                sandboxWorkspaceDir = bw.slice.capabilities.sandboxWorkspaceDir,
                sandboxEffectivePublicHost = bw.slice.capabilities.sandboxEffectivePublicHost,
                sandboxPublicAccessEnabled = bw.slice.capabilities.sandboxPublicAccessEnabled,
                sandboxIdleMinutes = bw.slice.capabilities.sandboxIdleMinutes,
                sandboxAutoPause = bw.slice.capabilities.sandboxAutoPause,
            )
        }

        val creatorTools = if (conversation != null && creatorSkill != null &&
            availableSkillTools.any { it.isBuiltin && it.name == SkillManager.CONFIGURATION }
        ) {
            configurationTools(conversation, effectiveAssistant, requestEnd, settings, toolTexts, cli = false)
                .filterNot { it.name in disabledTools }
        } else emptyList()

        val project = projects?.projectAccess(conversation)
        val projectTools = if (project == null || conversation == null) emptyList() else {
            val occupied = (headTools + workspaceTools + skillTools + mcpToolList + creatorTools).mapTo(hashSetOf()) { it.name }
            (listOf(project.tool()) + vaultTools(conversation)).filterNot { it.name in occupied }.map(project::scoped)
        }
        val projectIdentity = if (project == null) emptyMap() else projectTools.associate { tool ->
            tool.name to { _: JsonElement -> "${project.identity}:${tool.name}" }
        }
        val wsEntity = workspaceSlice?.workspaceEntity
        val codemodeMode = wsEntity?.effectiveCodemodeMode ?: CodemodeMode.OFF
        if (wsEntity == null || !wsEntity.filesReady || codemodeMode == CodemodeMode.OFF) {
            // OFF 模式：单区保持与旧版逐字节一致；多区输出多区总览提示词与路由表。
            val ordinaryTools = headTools + workspaceTools + skillTools + mcpToolList
            val finalWorkspaceToolNames = ordinaryTools.mapNotNull { tool ->
                tool.workspaceIdentity?.let { it.stableId to tool.name }
            }.toMap()
            val tools = ordinaryTools + creatorTools + projectTools
            checkForbiddenNameConflicts(tools, mergedForbiddenMap)
            val toolCategories = buildMap {
                headTools.forEach { put(it.name, ToolCategory.LOCAL) }
                workspaceTools.forEach { put(it.name, ToolCategory.WORKSPACE) }
                skillTools.forEach { put(it.name, ToolCategory.SKILLS) }
                mcpToolList.forEach { put(it.name, ToolCategory.MCP) }
                creatorTools.forEach { put(it.name, ToolCategory.SKILLS) }
                projectTools.forEach { put(it.name, ToolCategory.LOCAL) }
            }
            val finalCapabilities = workspaceSlice?.capabilities?.let { baseCaps ->
                if (!isMultiWorkspace) {
                    baseCaps.copy(availableToolNames = finalWorkspaceToolNames)
                } else {
                    val topSubagentName = ordinaryTools.firstOrNull {
                        it === genericWorker || it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT
                    }?.name
                    val infos = buildPromptInfos(
                        activeRoutedMap = routedWorkspaceToolsMap,
                        topLevelSubagentWireName = topSubagentName,
                    )
                    val multiCaps = baseCaps.copy(
                        availableToolNames = finalWorkspaceToolNames,
                        boundWorkspaces = infos,
                    )
                    multiCaps.copy(
                        reminderPrompt = multiWorkspaceReminderPrompt(
                            primary = multiCaps,
                            boundWorkspaces = infos,
                            overrides = baseCaps.effectiveReminderOverrides ?: overrides,
                            texts = toolTexts,
                        ),
                    )
                }
            }
            return ChatToolSnapshot(
                tools = tools,
                bindings = buildToolBindings(tools),
                forbiddenWorkspaceToolNames = mergedForbiddenMap?.keys?.toSet(),
                pseudoIo = pseudoIo,
                toolCategories = toolCategories,
                wirePolicy = workspaceSlice?.wirePolicy?.copy(
                    forbiddenWireNames = mergedForbiddenMap?.keys?.toSet().orEmpty(),
                    requiredWorkspaceEnumByWireName = requiredWorkspaceEnumByWireName,
                    toolOverridesFingerprint = toolOverridesFingerprint(overrides),
                    workspaceIds = effectiveWorkspaceIdStrings,
                    policyEpochs = capturedPolicyEpochs,
                ),
                workspaceCapabilities = finalCapabilities,
                isCurrent = {
                    dispatchCurrent() && project?.current() != false && allSlicesCurrent() &&
                        settingsStore.settingsFlow.value.toolOverrides == overrides &&
                        mcpManager.isLiveToolsSnapshotCurrent(mcpCapturedSettings, effectiveAssistant, mcpRawEntries)
                },
                collaborationIdentities = projectIdentity + dispatchIdentities() + mcpIdentities + skillIdentities,
                projectAccess = project,
                workerRoles = workerRoles,
                texts = toolTexts,
                globalTexts = globalTexts,
                boundWorkspaces = boundWorkspacesList,
                workspaceBindingId = effectiveBindingId,
                routedWorkspaceTools = routedWorkspaceToolsMap,
            )
        }

        // Codemode（HYBRID / ONLY）装配：严格遵循 A/B/C 三分类冻结矩阵；多区按主区决定入口，附加区 OFF 不进脚本。
        val isLowRam = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.isLowRamDevice == true
        }.getOrDefault(false)

        fun stableIdOf(tool: Tool): String =
            tool.workspaceIdentity?.stableId
                ?: resolveBuiltinToolId(tool.name, overrides)
                ?: tool.name

        fun isBClass(stableId: String): Boolean = stableId in CODEMODE_B_CLASS_IDS ||
            CreatorToolNamespace.isCreatorWireName(stableId)

        fun isCClass(stableId: String): Boolean = stableId == BuiltinToolIds.EVAL_JAVASCRIPT

        // 收集 A 类可编排条目（工作区嵌套版 + 非 B/C headTools + 非 B skillTools + MCP deferred）
        data class RawCallable(
            val stableId: String,
            val originalName: String,
            val namespace: String,
            val tool: Tool,
            val deferred: Boolean,
            val mcp: LiveMcpToolPolicy? = null,
            val isSubagent: Boolean = false,
        )

        val rawCallables = ArrayList<RawCallable>()
        val routedNestedTargets = LinkedHashMap<String, Map<String, Pair<BoundWorkspace, Tool>>>()
        if (!isMultiWorkspace) {
            workspaceSlice.codemodeNestedTools.forEach { nested ->
                val sid = nested.workspaceIdentity?.stableId ?: nested.name
                rawCallables += RawCallable(
                    stableId = sid,
                    originalName = sid,
                    namespace = "workspace",
                    tool = nested,
                    deferred = false,
                    isSubagent = sid == BuiltinToolIds.SUBAGENT,
                )
            }
        } else {
            val nestedByStableId = LinkedHashMap<String, LinkedHashMap<String, Pair<BoundWorkspace, Tool>>>()
            for (bw in boundWorkspacesList) {
                val entity = bw.slice.workspaceEntity ?: continue
                // 附加区 Codemode OFF 不进脚本；Freehand 无 Codemode
                if (!bw.isPrimary && entity.effectiveCodemodeMode == CodemodeMode.OFF) continue
                for (nested in bw.slice.codemodeNestedTools) {
                    val sid = nested.workspaceIdentity?.stableId ?: nested.name
                    if (sid == BuiltinToolIds.SUBAGENT && !bw.isPrimary) continue
                    nestedByStableId.getOrPut(sid) { LinkedHashMap() }[bw.label] = bw to nested
                }
            }
            for ((sid, targets) in nestedByStableId) {
                if (sid == BuiltinToolIds.SUBAGENT) {
                    val primaryNested = targets.values.first().second
                    rawCallables += RawCallable(
                        stableId = sid,
                        originalName = sid,
                        namespace = "workspace",
                        tool = primaryNested,
                        deferred = false,
                        isSubagent = true,
                    )
                } else {
                    routedNestedTargets[sid] = targets
                    val targetsByLabel = targets.mapValues { (_, pair) -> pair.second }
                    val routedTool = buildRoutedMultiWorkspaceTool(
                        wireName = targetsByLabel.values.first().name,
                        baseTool = targetsByLabel.values.first(),
                        targetsByLabel = targetsByLabel,
                    )
                    rawCallables += RawCallable(
                        stableId = sid,
                        originalName = sid,
                        namespace = "workspace",
                        tool = routedTool,
                        deferred = false,
                        isSubagent = false,
                    )
                }
            }
        }
        headTools.forEach { t ->
            val sid = stableIdOf(t)
            if (isBClass(sid) || isCClass(sid)) return@forEach
            val ns = when {
                sid.startsWith("memory_") -> "memory"
                sid == BuiltinToolIds.SEARCH_WEB || sid == BuiltinToolIds.SCRAPE_WEB -> "search"
                else -> "local"
            }
            rawCallables += RawCallable(
                stableId = sid, originalName = sid, namespace = ns, tool = t, deferred = false, isSubagent = t === genericWorker,
            )
        }
        skillTools.forEach { t ->
            val sid = stableIdOf(t)
            if (isBClass(sid) || isCClass(sid)) return@forEach
            rawCallables += RawCallable(stableId = sid, originalName = sid, namespace = "qubagu", tool = t, deferred = false)
        }
        mcpRawEntries.forEachIndexed { idx, issued ->
            val serverName = issued.serverName
            val toolObj = mcpToolList.getOrNull(idx) ?: return@forEachIndexed
            val stableId = toolObj.name
            rawCallables += RawCallable(
                stableId = stableId,
                originalName = stableId,
                namespace = "mcp_$serverName",
                tool = toolObj,
                deferred = true,
                mcp = issued,
            )
        }

        // Preserve JS names across policy changes so a script cannot be redirected to a similarly named tool.
        val assignedJsIds = CodemodeIdentifier.assignIdentifiers(rawCallables.map { it.originalName to it.stableId })
        val codemodeName = BuiltinToolCatalog.require(BuiltinToolIds.CODEMODE).resolvedName(overrides)
        val codemodeDisabled = codemodeName in disabledTools
        val callableEntries = rawCallables.mapNotNull { rc ->
            // A live JS stack cannot be parked and resumed from a durable task receipt.
            if (conversation != null && rc.isSubagent) return@mapNotNull null
            if (codemodeDisabled || rc.tool.name in disabledTools) return@mapNotNull null
            CodemodeCallableEntry(
                stableId = rc.stableId,
                originalName = rc.originalName,
                jsName = assignedJsIds[rc.stableId] ?: CodemodeIdentifier.sanitizeBase(rc.originalName),
                namespace = rc.namespace,
                description = rc.tool.description,
                parameters = rc.tool.parameters(),
                tool = rc.tool,
                deferred = rc.deferred,
                mcp = rc.mcp,
                isSubagent = rc.isSubagent,
            )
        }

        val topHeadTools = when (codemodeMode) {
            CodemodeMode.HYBRID -> headTools.filterNot { isCClass(stableIdOf(it)) }
            CodemodeMode.ONLY -> headTools.filter {
                isBClass(stableIdOf(it)) || !codemodeDisabled && it === genericWorker
            }
            CodemodeMode.OFF -> headTools
        }
        val onlyTopRoutedMap = LinkedHashMap<String, Map<String, Tool>>()
        val onlyRequiredEnums = LinkedHashMap<String, Set<String>>()
        val topWorkspaceTools = when (codemodeMode) {
            CodemodeMode.HYBRID -> workspaceTools
            CodemodeMode.ONLY -> buildList {
                if (isMultiWorkspace) {
                    // 主区 ONLY 仅折叠主区与 ONLY 附加区；未进 Codemode 的 OFF/FREEHAND 附加区及 HYBRID 附加区保留专属顶层路由工具。
                    val extraTopTargetsByWireName = LinkedHashMap<String, LinkedHashMap<String, Tool>>()
                    for (bw in boundWorkspacesList) {
                        if (bw.isPrimary) continue
                        val entity = bw.slice.workspaceEntity
                        if (entity?.effectiveCodemodeMode == CodemodeMode.ONLY) continue
                        for (tool in bw.slice.tools) {
                            if (tool.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT) continue
                            extraTopTargetsByWireName.getOrPut(tool.name) { LinkedHashMap() }[bw.label] = tool
                        }
                    }
                    for ((wireName, targetsByLabel) in extraTopTargetsByWireName) {
                        onlyTopRoutedMap[wireName] = targetsByLabel
                        onlyRequiredEnums[wireName] = targetsByLabel.keys.toSet()
                        add(buildRoutedMultiWorkspaceTool(wireName, targetsByLabel.values.first(), targetsByLabel))
                    }
                }
                if (conversation != null && !codemodeDisabled) {
                    val enabledNames = workspaceTools.map { it.name }.toSet()
                    workspaceSlice.codemodeNestedTools.filter {
                        it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT && it.name in enabledNames
                    }.forEach { baseSub ->
                        val managed = baseSub.asManagedDispatch(wsEntity)
                        add(
                            if (isMultiWorkspace) {
                                wrapLegacySubagentForMultiWorkspace(
                                    primaryTool = managed,
                                    host = host,
                                    defaults = defaults,
                                    repository = workspaceRepository,
                                    boundWorkspaces = boundWorkspacesList,
                                )
                            } else managed
                        )
                    }
                }
            }.applyBuiltinConcurrency(settings.toolExecution)
            CodemodeMode.OFF -> workspaceTools
        }
        val topSkillTools = when (codemodeMode) {
            CodemodeMode.HYBRID -> skillTools
            CodemodeMode.ONLY -> skillTools.filter { isBClass(stableIdOf(it)) }
            CodemodeMode.OFF -> skillTools
        }
        // MCP 在 HYBRID 与 ONLY 均默认走 Codemode deferred 池，免去顶层全量 schema 膨胀
        val topMcpTools = emptyList<Tool>()

        val callableJsMap = callableEntries.associate { it.stableId to it.jsName }
        val deferredMcpCount = callableEntries.count { it.deferred }
        val deferredNamespaces = callableEntries.filter { it.deferred }.map { it.namespace }.distinct().sorted()

        val codemodeTool: Tool? = if (wsEntity.filesReady && callableEntries.isNotEmpty()) {
            val initialSandboxTokens = buildMap {
                if (wsEntity.isSandbox) {
                    workspaceRepository.sandboxViewToken(wsEntity.id)?.let { put(wsEntity.id, it) }
                }
                if (isMultiWorkspace) {
                    for (bw in boundWorkspacesList) {
                        if (bw.slice.workspaceEntity?.isSandbox == true && bw.id !in this) {
                            workspaceRepository.sandboxViewToken(bw.id)?.let { put(bw.id, it) }
                        }
                    }
                }
            }
            val codemodeIdentity = workspaceToolIdentity(
                workspace = wsEntity,
                stableId = BuiltinToolIds.CODEMODE,
                toolRunner = workspaceToolRunner,
                sandboxToken = initialSandboxTokens[wsEntity.id],
            )
            val runner = CodemodeToolRunner(
                workspace = wsEntity,
                filesScope = workspaceSlice.capabilities.filesScope,
                policyEpoch = workspaceSlice.policyEpoch,
                entries = callableEntries,
                workspaceRuntimeGate = workspaceRuntimeGate,
                loadWorkspace = { id -> workspaceRepository.getById(id) },
                filesDir = context.filesDir,
                cacheDir = context.cacheDir,
                filesManager = filesManager,
                mcpManager = mcpManager,
                assistantId = effectiveAssistant.id,
                conversationId = conversationId,
                readActiveMessages = readActiveMessages,
                readCurrentToolPart = readCurrentToolPart,
                exposesToolOutputs = workspaceSlice.capabilities.exposesToolOutputs,
                hasReadbackTool = workspaceSlice.capabilities.copy(
                    codemodeMode = codemodeMode,
                    codemodeCallableTools = callableJsMap,
                    codemodeWireName = BuiltinToolIds.CODEMODE,
                ).hasReadbackTool,
                isLowRamDevice = isLowRam,
                boundWorkspaces = if (isMultiWorkspace) boundWorkspacesList else emptyList(),
                routedNestedTargets = if (isMultiWorkspace) routedNestedTargets else emptyMap(),
                initialSandboxViewTokens = initialSandboxTokens,
                loadSandboxViewToken = { id -> workspaceRepository.sandboxViewToken(id) },
            )
            val guarded = runner.buildTool().withWorkspaceExecutionGuard(
                identity = codemodeIdentity,
                loadWorkspace = { id -> workspaceRepository.getById(id) },
                toolRunner = workspaceToolRunner,
                caller = WorkspaceToolCaller.PARENT,
                workspaceRepository = workspaceRepository,
                filesScope = workspaceSlice.capabilities.filesScope,
            )
            listOf(guarded)
                .applyBuiltinOverrides(overrides, nonWorkspacePlaceholders, texts = toolTexts)
                .first()
                .copy(concurrency = ToolConcurrency.Exclusive)
        } else {
            null
        }

        val ordinaryTools = buildList {
            addAll(topHeadTools)
            addAll(topWorkspaceTools)
            addAll(topSkillTools)
            addAll(topMcpTools)
            if (codemodeTool != null) add(codemodeTool)
        }
        val tools = ordinaryTools + creatorTools + projectTools
        checkForbiddenNameConflicts(tools, mergedForbiddenMap)

        val finalWorkspaceToolNames = ordinaryTools.mapNotNull { tool ->
            tool.workspaceIdentity?.let { it.stableId to tool.name }
        }.toMap()

        val codemodeWireName = codemodeTool?.name
        val codemodeCatalogBlock = if (codemodeTool != null) {
            buildCodemodeCatalogBlock(
                mode = codemodeMode,
                codemodeWireName = codemodeWireName!!,
                entries = callableEntries,
                deferredNamespaces = deferredNamespaces,
            )
        } else {
            ""
        }

        val activeTopRoutedMap = if (codemodeMode == CodemodeMode.ONLY) onlyTopRoutedMap else routedWorkspaceToolsMap
        val activeRequiredEnums = if (codemodeMode == CodemodeMode.ONLY) onlyRequiredEnums else requiredWorkspaceEnumByWireName

        val codemodeCallableByWorkspace: Map<String, Map<String, String>> = if (!isMultiWorkspace) {
            emptyMap()
        } else {
            boundWorkspacesList.associate { bw ->
                val map = LinkedHashMap<String, String>()
                for ((sid, targets) in routedNestedTargets) {
                    if (bw.label in targets) {
                        callableJsMap[sid]?.let { map[sid] = it }
                    }
                }
                bw.id to map
            }
        }
        val promptInfos = if (isMultiWorkspace) {
            val topSubagentName = ordinaryTools.firstOrNull {
                it === genericWorker || it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT
            }?.name
            buildPromptInfos(
                codemodeCallableByWorkspace = codemodeCallableByWorkspace,
                activeRoutedMap = activeTopRoutedMap,
                topLevelSubagentWireName = topSubagentName,
            )
        } else emptyList()

        val updatedCapsBase = workspaceSlice.capabilities.copy(
            availableToolNames = finalWorkspaceToolNames,
            codemodeMode = codemodeMode,
            codemodeCallableTools = callableJsMap,
            codemodeCatalogBlock = codemodeCatalogBlock,
            codemodeWireName = codemodeWireName,
            codemodeManagedToolCount = callableEntries.size,
            codemodeDeferredMcpCount = deferredMcpCount,
            boundWorkspaces = promptInfos,
        )
        val updatedCaps = updatedCapsBase.copy(
            reminderPrompt = if (isMultiWorkspace) {
                multiWorkspaceReminderPrompt(
                    primary = updatedCapsBase,
                    boundWorkspaces = promptInfos,
                    overrides = updatedCapsBase.effectiveReminderOverrides ?: overrides,
                    texts = toolTexts,
                )
            } else {
                workspaceReminderPrompt(
                    workspaceName = updatedCapsBase.workspaceName,
                    exposedTargets = updatedCapsBase.exposedTargets,
                    cwd = updatedCapsBase.instructionsCwd,
                    overrides = updatedCapsBase.effectiveReminderOverrides ?: overrides,
                    capabilities = updatedCapsBase,
                    texts = toolTexts,
                )
            },
        )

        val foldedWorkspaceWireNames = if (codemodeMode == CodemodeMode.ONLY) {
            (workspaceTools + listOfNotNull(genericWorker)).map { it.name }.toSet() - ordinaryTools.map { it.name }.toSet()
        } else {
            emptySet()
        }
        val allForbiddenWireNames = buildSet {
            addAll(mergedForbiddenMap?.keys.orEmpty())
            addAll(foldedWorkspaceWireNames)
            if (codemodeDisabled) {
                add(BuiltinToolIds.CODEMODE)
                add(codemodeName)
            }
        }

        val toolCategories = buildMap {
            topHeadTools.forEach { put(it.name, ToolCategory.LOCAL) }
            topWorkspaceTools.forEach { put(it.name, ToolCategory.WORKSPACE) }
            topSkillTools.forEach { put(it.name, ToolCategory.SKILLS) }
            topMcpTools.forEach { put(it.name, ToolCategory.MCP) }
            if (codemodeTool != null) put(codemodeTool.name, ToolCategory.WORKSPACE)
            creatorTools.forEach { put(it.name, ToolCategory.SKILLS) }
            projectTools.forEach { put(it.name, ToolCategory.LOCAL) }
        }
        return ChatToolSnapshot(
            tools = tools,
            bindings = buildToolBindings(tools),
            forbiddenWorkspaceToolNames = allForbiddenWireNames,
            pseudoIo = pseudoIo,
            toolCategories = toolCategories,
            wirePolicy = workspaceSlice.wirePolicy.copy(
                forbiddenWireNames = allForbiddenWireNames,
                requiredWorkspaceEnumByWireName = activeRequiredEnums,
                toolOverridesFingerprint = toolOverridesFingerprint(overrides),
                workspaceIds = effectiveWorkspaceIdStrings,
                policyEpochs = capturedPolicyEpochs,
            ),
            workspaceCapabilities = updatedCaps,
            isCurrent = {
                dispatchCurrent() && project?.current() != false && allSlicesCurrent() &&
                    settingsStore.settingsFlow.value.toolOverrides == overrides &&
                    mcpManager.isLiveToolsSnapshotCurrent(mcpCapturedSettings, effectiveAssistant, mcpRawEntries)
            },
            collaborationIdentities = projectIdentity + dispatchIdentities() + skillIdentities,
            projectAccess = project,
            workerRoles = workerRoles,
            texts = toolTexts,
            globalTexts = globalTexts,
            boundWorkspaces = boundWorkspacesList,
            workspaceBindingId = effectiveBindingId,
            routedWorkspaceTools = activeTopRoutedMap,
        )
    }

    private fun extraFreehandSlice(
        entity: WorkspaceEntity,
        shellTool: Tool?,
        epochs: me.rerere.rikkihub.data.workspace.WorkspaceEpochs,
        remotePath: String?,
        overrides: Map<String, ToolOverride>,
        texts: PromptTexts,
        disabledTools: Set<String>,
    ): WorkspaceToolSnapshot {
        val tools = listOfNotNull(shellTool)
        val capturedSession = workspaceToolRunner.activationSession
        val capturedBlocked = workspaceToolRunner.isWorkspaceBlocked(entity.id)
        val viewFingerprint = workspaceToolViewFingerprint(entity, epochs.viewEpoch)
        val forbidden = forbiddenWorkspaceToolNames(
            entity,
            overrides,
            excludeSubagent = true,
            disabledTools = disabledTools,
        ).filterNot { (wire, _) -> shellTool != null && wire == shellTool.name }
        val capabilities = WorkspaceRequestCapabilities(
            workspaceId = entity.id,
            workspaceName = entity.name,
            availableToolNames = tools.associate { it.workspaceIdentity!!.stableId to it.name },
            instructionsCwd = null,
            instructionsEligible = false,
            exposedTargets = emptySet(),
            policyEpoch = epochs.policyEpoch,
            viewFingerprint = viewFingerprint,
            filesScope = null,
            rootfsEnvironment = rootfsEnvironmentPromptLines(workspaceRepository.rootfsEnvironment(entity), deviceCpuArch, texts),
            remoteEnabled = entity.remoteEnabled,
            remotePath = if (entity.isSsh) remotePath else null,
            shellReady = entity.shellReady,
            useSkillWireName = null,
            effectiveReminderOverrides = overrides,
            backendKind = entity.backendKind,
        )
        return WorkspaceToolSnapshot(
            tools = tools,
            capabilities = capabilities,
            forbidden = forbidden,
            wirePolicy = WorkspaceToolWirePolicy(
                forbiddenWireNames = forbidden.keys,
                workspaceId = entity.id,
                policyEpoch = epochs.policyEpoch,
                viewFingerprint = viewFingerprint,
            ),
            policyEpoch = epochs.policyEpoch,
            viewFingerprint = viewFingerprint,
            texts = texts,
            workspaceEntity = entity,
            codemodeNestedTools = emptyList(),
            isCurrent = {
                workspaceToolRunner.activationSession == capturedSession &&
                    workspaceToolRunner.currentEpochs(entity.id) == epochs &&
                    workspaceToolRunner.isWorkspaceBlocked(entity.id) == capturedBlocked
            },
        )
    }

    private fun Tool.asManagedDispatch(workspace: WorkspaceEntity): Tool {
        val approvals = workspace.toolApprovalOverrides()
        val grant = CodemodeSubagentGrantElement(
            workspaceId = workspace.id,
            allowedStableIds = declaredWorkspaceToolIds(workspace).filterTo(mutableSetOf()) {
                it != BuiltinToolIds.SUBAGENT && !resolveWorkspaceToolApproval(it, approvals, workspace.remoteEnabled)
            },
            hasWritePermit = true,
            isCurrent = { live ->
                live.effectiveCodemodeMode == CodemodeMode.ONLY && live.toolApprovals == workspace.toolApprovals &&
                    live.resolvedCodemodeApproval == workspace.resolvedCodemodeApproval
            },
        )
        return copy(
            needsApproval = { workspace.resolvedCodemodeApproval == CodemodeApprovalPolicy.ALWAYS || needsApproval(it) },
            execute = { args -> withContext(grant) { execute(args) } },
            executeWithContext = { args, context -> withContext(grant) { checkNotNull(executeWithContext)(args, context) } },
        )
    }

    private fun buildCodemodeCatalogBlock(
        mode: CodemodeMode,
        codemodeWireName: String,
        entries: List<CodemodeCallableEntry>,
        deferredNamespaces: List<String>,
    ): String = when (mode) {
        CodemodeMode.OFF -> ""
        CodemodeMode.HYBRID -> buildString {
            appendLine("- Codemode (`$codemodeWireName`) is enabled in HYBRID mode: you can call top-level tools directly for single-step actions, or call `$codemodeWireName` to run an async JavaScript script (`await tools.<name>(args)`, `text(...)`, `image(...)`, `store(k, v)`/`load(k)`) when batching multiple reads, edits, searches, or MCP calls in one turn.")
            if (deferredNamespaces.isNotEmpty()) {
                appendLine("- Deferred MCP namespaces callable inside `$codemodeWireName` (discover with `searchTools(query)` / `describeNamespace(ns)` / `describeTool(name)`): ${deferredNamespaces.joinToString(", ")}.")
            }
        }.trimEnd()
        CodemodeMode.ONLY -> buildString {
            appendLine("- Codemode (`$codemodeWireName`) is enabled in ONLY mode: workspace, memory, web search, and MCP tools are invoked inside `$codemodeWireName` via `await tools.<name>(args)` (use `text(...)`, `image(...)`, `store(k, v)`/`load(k)`, `searchTools(q)`, `describeTool(name)`).")
            val tsCatalog = CodemodeDeclarationRenderer.renderCatalogBlock(
                tools = entries.map { it.toDescriptor() },
            )
            if (tsCatalog.isNotBlank()) {
                appendLine("```ts")
                appendLine(tsCatalog)
                appendLine("```")
            }
        }.trimEnd()
    }

    companion object {
        /** B 类工具：永不进入 Codemode `tools.*` 池，且在 `ONLY` 模式保持顶层直调可用。 */
        private val CODEMODE_B_CLASS_IDS: Set<String> = setOf(
            BuiltinToolIds.CODEMODE,
            BuiltinToolIds.MANAGE_CONTEXT,
            BuiltinToolIds.PSEUDO_READ,
            BuiltinToolIds.PSEUDO_WRITE,
            BuiltinToolIds.ASK_USER,
            BuiltinToolIds.CHART_DISPLAY,
            BuiltinToolIds.TEXT_TO_SPEECH,
            BuiltinToolIds.USE_SKILL,
            BuiltinToolIds.CLIPBOARD,
            BuiltinToolIds.CALENDAR_QUERY,
            BuiltinToolIds.CALENDAR_CREATE,
            BuiltinToolIds.GET_SCREEN_TIME,
            BuiltinToolIds.RECENT_CHATS,
            BuiltinToolIds.CONVERSATION_SEARCH,
        )
    }

    private fun buildSkillToolsFromCatalog(
        available: List<SkillMetadata>,
        digests: Map<String, Map<String, String>>,
        exposedTargets: Set<String>,
        onIssued: ((Map<String, String>) -> Unit)? = null,
    ): List<Tool> {
        if (available.isEmpty()) return emptyList()
        onIssued?.invoke(digests.mapValues { (_, files) ->
            MessageDigest.getInstance("SHA-256")
                .digest(JsonInstant.encodeToString(files).toByteArray())
                .toHexString()
        })
        return listOf(
            Tool(
                name = BuiltinToolIds.USE_SKILL,
                description = BuiltinToolCatalog.require(BuiltinToolIds.USE_SKILL).defaultDescription,
                systemPrompt = { _, _ ->
                    interpolateToolText(
                        text = BuiltinToolCatalog.require(BuiltinToolIds.USE_SKILL).defaultSystemPrompt.orEmpty(),
                        placeholders = mapOf(
                            "skills" to formatEffectiveSkillsXml(available, exposedTargets)
                        ),
                    )
                },
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("name", buildJsonObject {
                                put("type", "string")
                                put("description", "The name of the skill to use")
                            })
                            put("path", buildJsonObject {
                                put("type", "string")
                                put(
                                    "description",
                                    "Optional relative path to a file inside the skill directory. Omit to read the default SKILL.md instructions. Only use paths extracted from Markdown links in the SKILL.md content. Do NOT guess or infer paths."
                                )
                            })
                        },
                        required = listOf("name")
                    )
                },
                execute = {
                    val name = it.jsonObject["name"]?.jsonPrimitive?.content
                        ?: error("name is required")
                    val skill = available.firstOrNull { skill -> skill.name == name }
                        ?: error("Skill '$name' is not available. Available skills: ${available.joinToString { it.name }}")
                    val path = it.jsonObject["path"]?.jsonPrimitive?.content
                    require(skill.skillDir.canonicalFile == skill.skillDir.absoluteFile.normalize()) {
                        "Skill directory changed or is unsafe"
                    }
                    fun readIssuedFile(relative: String): String {
                        val target = SkillPaths.resolveSkillFile(skill.skillDir, relative)
                            ?: error("Path '$relative' is outside the skill directory")
                        val key = target.relativeTo(skill.skillDir).invariantSeparatorsPath
                        val expected = digests.getValue(name)[key] ?: error("Skill file was not available when issued.")
                        val bytes = Files.newInputStream(target.toPath(), LinkOption.NOFOLLOW_LINKS).use { input -> input.readBytes() }
                        check(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == expected) {
                            "Skill changed after this tool was issued."
                        }
                        return bytes.toString(Charsets.UTF_8)
                    }
                    val instructions = readIssuedFile("SKILL.md")
                    val content = if (path.isNullOrBlank()) SkillFrontmatterParser.extractBody(instructions) else readIssuedFile(path)
                    listOf(UIMessagePart.Text(content))
                }
            )
        )
    }

    private fun configurationTools(
        conversation: Conversation,
        assistant: Assistant,
        end: Int?,
        settings: Settings,
        texts: PromptTexts,
        cli: Boolean,
    ): List<Tool> = checkNotNull(creatorSkill).tools(conversation, assistant, end, cli)
        .applyBuiltinOverrides(settings.toolOverrides, builtinToolPlaceholders() + CreatorToolSurface.placeholders(), texts = texts)
        .map { tool ->
            if (tool.name != BuiltinToolIds.CREATOR_PREVIEW_CHANGE) tool else tool.copy(
                description = tool.description +
                    " Current assistant ID: ${assistant.id}. Current conversation ID: ${conversation.id}.",
            )
        }

    internal suspend fun vaultTools(conversation: Conversation) = workVault?.tools(conversation.id.toString()).orEmpty()

    /**
     * Collects RikkiHub-native tools bridged into `AcpLocalBridge` (`/mcp`) for CLI sessions:
     * memory, Qubagu rules, recent chats, non-PseudoIo local tools, and `use_skill` when [bridgeSkills]
     * (the turn's skills go through the bridge, see `CliPrompts.skillDelivery`).
     */
    suspend fun buildCliNativeTools(
        settings: Settings,
        assistant: Assistant,
        bridgeSkills: List<SkillMetadata>,
        configurationChat: Conversation? = null,
    ): List<Tool> {
        val nonPseudoLocal = assistant.localTools.filter { it !is LocalToolOption.PseudoIo }
        return buildList {
            if (assistant.enableMemory) {
                addAll(buildMemoryTools(memoryRepository, assistant.memoryId))
            }
            if (nonPseudoLocal.isNotEmpty()) {
                addAll(localTools.getTools(nonPseudoLocal))
            }
            if (assistant.enableRecentChatsReference) {
                addAll(createConversationTools(conversationRepository, assistant.id))
            }
            if (QUBAGU_RULES_SKILL in assistant.enabledSkills) {
                addAll(
                    createQubaguRuleTools(
                        engine = qubagu,
                        config = { settingsStore.settingsFlow.value.qubagu },
                        savePacks = { packs -> settingsStore.update { it.copy(qubagu = it.qubagu.copy(packs = packs)) } },
                    ),
                )
            }
            if (configurationChat != null && creatorSkill != null && SkillManager.CONFIGURATION in assistant.enabledSkills) {
                addAll(configurationTools(configurationChat, assistant, null, settings, settings.promptTexts(assistant), cli = true))
            }
            if (bridgeSkills.isNotEmpty()) {
                addAll(
                    createSkillTools(
                        enabledSkills = assistant.enabledSkills - QUBAGU_RULES_SKILL,
                        allSkills = bridgeSkills,
                        exposedTargets = emptySet(),
                    ),
                )
            }
        }
    }
}
