package me.rerere.rikkihub.data.ai.tools

import me.rerere.rikkihub.data.projects.ProjectStore
import me.rerere.rikkihub.data.projects.projectAccess
import me.rerere.rikkihub.data.vault.WorkVault
import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolConcurrency
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.WorkspaceToolWirePolicy
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeCallableEntry
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeDeclarationRenderer
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeIdentifier
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeToolRunner
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeSubagentGrantElement
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.qubagu.Qubagu
import me.rerere.rikkihub.data.ai.mcp.LiveMcpToolPolicy
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.mcp.byWireName
import me.rerere.rikkihub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkihub.data.ai.tools.local.LocalTools
import me.rerere.rikkihub.data.ai.tools.local.PseudoIoNames
import me.rerere.rikkihub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkihub.data.board.BoardAgyHost
import me.rerere.rikkihub.data.board.BoardWorker
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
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
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.files.SkillMetadata
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.allowsGenericSubagent
import me.rerere.rikkihub.data.model.canDispatchSubagents
import me.rerere.rikkihub.data.model.genericDefaultsFor
import me.rerere.rikkihub.data.model.specialistDispatch
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceDeviceConfigException
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceUnavailableException
import me.rerere.rikkihub.data.workspace.workspaceReminderPrompt
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.WorkRun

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
    private val persistentBashSessionManager: WorkspacePersistentBashSessionManager,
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
    /**
     * 创造助手的 `creator_*` 工具；会话助手为创造助手时追加。null（测试）时不追加。
     */
    private val creatorToolSurface: CreatorToolSurface? = null,
    /** 作品模式工作区的作品工具；null（测试）时不追加。 */
    private val bookStore: BookStore? = null,
    /** 文件管理器（供 Codemode 暂存图片提交聊天附件；null 时跳过）。 */
    private val filesManager: FilesManager? = null,
    private val agyHost: BoardAgyHost? = null,
    private val subagentPresetRepository: SubagentPresetRepository? = null,
    private val usageRecorder: UsageRecorder? = null,
    private val boards: BoardRepository? = null,
    private val boardWorker: BoardWorker? = null,
    private val projects: ProjectStore? = null,
    private val workVault: WorkVault? = null,
    private val creatorSkill: me.rerere.rikkihub.data.creator.CreatorSkillService? = null,
) {
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)
    internal val approvals = SpecialistApprovals()
    internal val specialists: SpecialistRuntime by lazy {
        SpecialistRuntime(
            context, settingsStore, subagentPresetRepository, workspaceRepository, memoryRepository, mcpManager,
            persistentBashSessionManager, bookStore, agyHost, usageRecorder,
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
    internal val creatorEnabled: Boolean get() = creatorSkill?.state?.value?.enabled != false

    suspend fun requireCreatorEnabled(assistant: Assistant) {
        if (CreatorAssistantDefinition.isCreator(assistant.id)) creatorSkill?.requireEnabled()
    }

    /** Extra input transformers of a creator conversation (proposal status notes); empty otherwise. */
    fun creatorInputTransformers(
        assistant: Assistant,
        conversationId: kotlin.uuid.Uuid,
    ): List<me.rerere.rikkihub.data.ai.transformers.InputMessageTransformer> =
        creatorToolSurface
            ?.takeIf { CreatorAssistantDefinition.isCreator(assistant.id) && creatorEnabled }
            ?.let { listOf(it.proposalReminder(conversationId)) }
            .orEmpty()

    suspend fun createSnapshot(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        workspaceCwd: String? = null,
        workspace: WorkspaceEntity? = null,
        /** 创造助手会话的 ID：提案归属；创造助手且非 null 时追加 `creator_*` 工具。 */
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
        readOnly: Boolean = false,
        disabledTools: Set<String> = emptySet(),
        dispatchCurrent: () -> Boolean = { true },
    ): ChatToolSnapshot {
        val boundWorkspaceId = assistant.workspaceId?.toString()
        if (boundWorkspaceId != null && workspaceRepository.getById(boundWorkspaceId)?.mode == WorkspaceMode.FREEHAND) {
            return workspaceRuntimeGate.withSnapshot(boundWorkspaceId) { epochs ->
                val entity = checkNotNull(workspaceRepository.getById(boundWorkspaceId))
                check(entity.mode == WorkspaceMode.FREEHAND) { "工作区模式已变化，请重新发送。" }
                val scope = if (workspaceCwdScoped) me.rerere.workspace.WorkspaceFilesScope.normalize(workspaceCwd) else null
                val slice = createWorkspaceToolSnapshot(
                    workspace = entity,
                    workspaceRepository = workspaceRepository,
                    cwd = workspaceCwd,
                    includeSubagent = false,
                    toolRunner = workspaceToolRunner,
                    loadWorkspace = workspaceRepository::getById,
                    overrides = settings.toolOverrides,
                    snapshotEpochs = epochs,
                    exposedTargets = emptySet(),
                    filesScope = scope,
                    disabledTools = disabledTools,
                )
                checkForbiddenNameConflicts(slice.tools, slice.forbidden)
                ChatToolSnapshot(
                    tools = slice.tools,
                    bindings = buildToolBindings(slice.tools),
                    forbiddenWorkspaceToolNames = slice.forbidden.keys,
                    wirePolicy = slice.wirePolicy.copy(toolOverridesFingerprint = toolOverridesFingerprint(settings.toolOverrides)),
                    workspaceCapabilities = slice.capabilities,
                    toolCategories = slice.tools.associate { it.name to ToolCategory.WORKSPACE },
                    isCurrent = { slice.isCurrent() && settingsStore.settingsFlow.value.toolOverrides == settings.toolOverrides },
                    texts = texts, globalTexts = globalTexts,
                )
            }
        }
        val legacyCreator = CreatorAssistantDefinition.isCreator(assistant.id)
        requireCreatorEnabled(assistant)
        // 技能与 workspace 元数据每轮只取一次（调用方可在构造工具前预取复用）
        val allSkills = if (readOnly) skillManager.listSkillsReadOnly() else skillManager.listSkills()
        // 绑定归属权威：assistant.workspaceId。传入的 workspace 实体不参与授权，
        // 也绝不绕过锁内最新 DB 读——与助手绑定不符的传入实体得不到工具。
        val overrides = settings.toolOverrides
        val toolTexts = texts.withToolNames { id -> BuiltinToolCatalog[id]?.resolvedName(overrides) }
        val legacyWorkspace = boundWorkspaceId != null &&
            (conversation == null || assistant.subagents.legacyWorkspaceId == boundWorkspaceId)
        val collaboration = conversation?.collaborationOverride ?: assistant.collaboration
        val boundBoard = if (conversation == null || boards == null) null else {
            boards.effectiveBoardId(conversation.id.toString(), assistant.id.toString())?.let { boards.getBoard(it) }
        }
        val legacyBoard = collaboration == null && boundBoard != null
        val canDispatch = !legacyBoard && (conversation?.canDispatchSubagents(assistant)
            ?: !CreatorAssistantDefinition.isCreator(assistant.id))
        val allowGeneric = canDispatch && (conversation?.allowsGenericSubagent(assistant) ?: true)
        val allowNamed = canDispatch && (collaboration == null || collaboration.mode == CollaborationMode.SOLO) &&
            (conversation?.specialistDispatch(assistant) ?: true)
        val host = WorkspaceSubagentHost(
            conversationId = conversation?.id ?: conversationId,
            generationHandler = generationLoop,
            settingsStore = settingsStore,
            reminderTransformer = workspaceReminderTransformer,
            context = context,
            parentAssistant = assistant,
            parentModel = model,
            cwd = workspaceCwd,
            texts = toolTexts,
            allowGeneric = allowGeneric,
            allowNamed = allowNamed,
            allowedPresetIds = collaboration?.enabledSpecialistIds,
            workerTools = if (conversation == null) null else { workerModel ->
                val work = checkNotNull(currentCoroutineContext()[WorkRun])
                val helper = if (work.config.allowRedispatch) {
                    val route = CompanionRoute(conversation, assistant, boundBoard, subagentPresetRepository?.list()?.presets.orEmpty(), settings)
                    specialists.directory(route, workerModel, null, dispatch = false, delegatedBy = work.task.role) {
                        dispatchCurrent()
                    }.tool
                } else null
                work.communicationTools(settings, assistant) + listOfNotNull(helper)
            },
            genericTools = { options ->
                val live = settingsStore.settingsFlow.value
                val actor = checkNotNull(live.getAssistantById(assistant.id))
                check(actor.enabled && actor.subagents == assistant.subagents &&
                    actor.memoryId == assistant.memoryId && actor.workspaceId == assistant.workspaceId)
                specialists.externalTools(live, actor, options.capabilities, options)
            },
            dispatchCurrent = dispatchCurrent,
        )
        val availableSkillTools = if (assistant.enabledSkills.isNotEmpty()) {
            resolveEnabledSkills(assistant.enabledSkills, allSkills)
        } else {
            emptyList()
        }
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
        ) + mapOf(
            "read_tool" to PseudoIoNames.of(overrides).read,
            "write_tool" to PseudoIoNames.of(overrides).write,
        )

        // workspace 切片整体在 withSnapshot 准入锁内装配：锁内最新 DB 行 +
        // 同时刻双 epoch + 工具/守卫/禁用别名/wire 策略一次物化，不在锁外拼接。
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
                        val targets = if (readOnly) workspaceRepository.exposedTargetsReadOnly(entity.id, filesScope)
                            else workspaceRepository.executionMountTargets(entity, filesScope)
                        val remotePath = if (entity.remoteEnabled) workspaceRepository.remotePath(workspaceId) else null
                        createWorkspaceToolSnapshot(
                            workspace = entity,
                            workspaceRepository = workspaceRepository,
                            cwd = workspaceCwd,
                            persistentBashSessionManager = persistentBashSessionManager,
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
                                extraMounts = extraMountPromptLines(
                                    exposedTargets = targets,
                                    remoteEnabled = entity.remoteEnabled,
                                    hasLocalFileReader = WorkspaceToolEnablement.tryParse(entity.toolEnablement)?.let { parsed ->
                                        if (entity.harnessMinimal) parsed.toolEnabled(BuiltinToolIds.STR_REPLACE_EDITOR)
                                        else parsed.toolEnabled(BuiltinToolIds.WORKSPACE_READ_FILE)
                                    } ?: false,
                                ),
                            ),
                            snapshotEpochs = epochs,
                            exposedTargets = targets,
                            filesScope = filesScope,
                            bookStore = bookStore,
                            remotePath = remotePath,
                            useSkillWireName = useSkillWireName,
                            texts = toolTexts,
                            disabledTools = disabledTools,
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
        if (slice?.workspaceEntity?.hasConflictingModeFlags == true) {
            val tools = slice.tools.applyBuiltinConcurrency(settings.toolExecution)
            checkForbiddenNameConflicts(tools, slice.forbidden)
            return ChatToolSnapshot(
                tools = tools,
                bindings = buildToolBindings(tools),
                forbiddenWorkspaceToolNames = slice.forbidden.keys,
                wirePolicy = slice.wirePolicy.copy(toolOverridesFingerprint = toolOverridesFingerprint(overrides)),
                workspaceCapabilities = slice.capabilities,
                toolCategories = tools.associate { it.name to ToolCategory.WORKSPACE },
                isCurrent = { slice.isCurrent() && settingsStore.settingsFlow.value.toolOverrides == overrides },
                texts = toolTexts,
                globalTexts = globalTexts,
            )
        }

        // 旧工具已挂载时保留其目录和审批。文字入口只复用已迁移的默认设置，绝不接入文件快照。
        val legacyDefaults = if (legacyWorkspace) {
            slice?.workspaceEntity ?: boundWorkspaceId?.let { workspaceRepository.getById(it) }
        } else null
        val defaults = assistant.subagents.genericDefaultsFor(legacyDefaults)
        val genericWorker = if (conversation != null && canDispatch && allowGeneric && isToolCapableChatModel(model) &&
            (!legacyWorkspace || legacyDefaults != null) &&
            BuiltinToolCatalog.require(BuiltinToolIds.SUBAGENT).resolvedName(overrides) !in disabledTools &&
            slice?.tools.orEmpty().none { it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT }
        ) {
            val original = createGenericSubagentTool(host, defaults)
            val tool = if (slice?.workspaceEntity?.effectiveCodemodeMode == CodemodeMode.ONLY &&
                slice.workspaceEntity.resolvedCodemodeApproval == CodemodeApprovalPolicy.ALWAYS
            ) original.copy(needsApproval = { true }) else original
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
                for (role in captureSubagentCatalog(legacyDefaults, host, bookStore != null && !workspaceCwdScoped).available) {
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
                conversation.id, assistant.id, assistant.subagents.revision, conversation.subagents.revision,
                allowGeneric, defaults, legacyDefaults?.id, legacyDefaults?.subagentModelId, legacyDefaults?.subagentAllowContext,
                legacyDefaults?.remoteEnabled, legacyDefaults?.toolApprovals, model.id, model.modelId,
                worker.workspaceIdentity?.viewFingerprint, worker.workspaceIdentity?.implementationId,
                worker.workspaceIdentity?.activationEpoch, legacyDefaults?.effectiveCodemodeMode,
                legacyDefaults?.resolvedCodemodeApproval, collaboration?.mode, collaboration?.enabledSpecialistIds,
            ).joinToString("\u0000")
            return mapOf(worker.name to { args ->
                val key = (args as? kotlinx.serialization.json.JsonObject)?.subagentString("agent")
                    ?: WorkspaceSubagentPresets.DEFAULT_AGENT
                workerRoles[key]?.let { role ->
                    val actor = if (role == "subagent") "expert:$GENERIC_EXPERT_ID" else role
                    val policy = ContextJournal.policy(conversation.id, actor).copy(compressionHint = null)
                    "$identity\u0000$role\u0000$policy"
                }
            })
        }

        // 非 workspace 工具各自过一次 Override（不与切片混批）：顺序保持
        // 旧装配序，workspace 切片插在原位置（recentChats 之后、skills 之前）。
        val headTools = buildList {
            if (assistant.enableMemory) {
                addAll(buildMemoryTools(memoryRepository, assistant.memoryId))
            }
            if (shouldUseExternalWebSearch(assistant, model)) {
                addAll(createSearchTools(settings))
            }
            addAll(localTools.getTools(assistant.localTools))
            if (assistant.enableRecentChatsReference) {
                addAll(createConversationTools(conversationRepository, assistant.id))
            }
        }.applyBuiltinConcurrency(settings.toolExecution)
            .applyBuiltinOverrides(overrides, nonWorkspacePlaceholders, texts = toolTexts) + listOfNotNull(genericWorker)

        val skillTargets = workspaceSlice?.capabilities?.exposedTargets.orEmpty()
        val effectiveSkillPlaceholders = nonWorkspacePlaceholders + mapOf(
            "skills" to formatEffectiveSkillsXml(
                allSkills.filter { it.name in assistant.enabledSkills }, skillTargets,
            ),
        )
        var skillVersions = emptyMap<String, String>()
        val skillTools = buildList {
            if (assistant.enabledSkills.isNotEmpty()) {
                addAll(
                    createSkillTools(
                        enabledSkills = assistant.enabledSkills,
                        allSkills = allSkills,
                        exposedTargets = skillTargets,
                        onIssued = { skillVersions = it },
                    )
                )
            }
            if (QUBAGU_RULES_SKILL in assistant.enabledSkills) {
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
        val mcpRawEntries = mcpManager.getLiveTools(assistant)
        val mcpToolList = mcpRawEntries.byWireName().map { (name, issued) ->
            val tool = issued.tool
            Tool(
                name = name,
                description = tool.description.orEmpty(),
                parameters = { tool.inputSchema },
                needsApproval = { tool.needsApproval },
                execute = { mcpManager.callTool(assistant.id, issued, it.jsonObject) },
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
        val workspaceTools = (workspaceSlice?.tools ?: emptyList()).applyBuiltinConcurrency(settings.toolExecution)

        val creatorTools = creatorToolSurface
            ?.takeIf { conversationId != null && CreatorAssistantDefinition.isCreator(assistant.id) }
            ?.tools(conversationId!!)
            ?.map { tool ->
                tool.copy(
                    execute = { args ->
                        creatorSkill?.requireEnabled()
                        tool.execute(args)
                    },
                    executeWithContext = tool.executeWithContext?.let { execute ->
                        { args, ctx ->
                            creatorSkill?.requireEnabled()
                            execute(args, ctx)
                        }
                    },
                )
            }
            ?.applyBuiltinConcurrency(settings.toolExecution)
            ?.applyBuiltinOverrides(overrides, nonWorkspacePlaceholders + CreatorToolSurface.placeholders(), texts = toolTexts)
            .orEmpty()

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
            // OFF 模式保持与旧版逐字节一致（零额外工具、零提示变更）。
            val ordinaryTools = headTools + workspaceTools + skillTools + mcpToolList
            val finalWorkspaceToolNames = ordinaryTools.mapNotNull { tool ->
                tool.workspaceIdentity?.let { it.stableId to tool.name }
            }.toMap()
            ordinaryTools.forEach { tool ->
                CreatorToolNamespace.requireOrdinaryWireName(tool.name)
            }
            val tools = ordinaryTools + creatorTools + projectTools
            checkForbiddenNameConflicts(tools, workspaceSlice?.forbidden)
            val toolCategories = buildMap {
                headTools.forEach { put(it.name, ToolCategory.LOCAL) }
                workspaceTools.forEach { put(it.name, ToolCategory.WORKSPACE) }
                skillTools.forEach { put(it.name, ToolCategory.SKILLS) }
                mcpToolList.forEach { put(it.name, ToolCategory.MCP) }
                (creatorTools + projectTools).forEach { put(it.name, ToolCategory.LOCAL) }
            }
            return ChatToolSnapshot(
                tools = tools,
                bindings = buildToolBindings(tools),
                forbiddenWorkspaceToolNames = workspaceSlice?.forbidden?.keys?.toSet(),
                pseudoIo = pseudoIo,
                toolCategories = toolCategories,
                wirePolicy = workspaceSlice?.wirePolicy?.copy(
                    toolOverridesFingerprint = toolOverridesFingerprint(overrides),
                ),
                workspaceCapabilities = workspaceSlice?.capabilities?.copy(
                    availableToolNames = finalWorkspaceToolNames,
                ),
                isCurrent = {
                    (!legacyCreator || creatorEnabled) && dispatchCurrent() && project?.current() != false && (workspaceSlice?.isCurrent?.invoke() ?: true) &&
                        settingsStore.settingsFlow.value.toolOverrides == overrides &&
                        mcpManager.getLiveTools(assistant) == mcpRawEntries
                },
                collaborationIdentities = projectIdentity + dispatchIdentities() + mcpIdentities + skillIdentities,
                projectAccess = project,
                workerRoles = workerRoles,
                texts = toolTexts,
                globalTexts = globalTexts,
            )
        }

        // Codemode（HYBRID / ONLY）装配：严格遵循 A/B/C 三分类冻结矩阵。
        val isLowRam = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.isLowRamDevice == true
        }.getOrDefault(false)

        fun stableIdOf(tool: Tool): String =
            tool.workspaceIdentity?.stableId
                ?: resolveBuiltinToolId(tool.name, overrides)
                ?: tool.name

        fun isBClass(stableId: String): Boolean = stableId in CODEMODE_B_CLASS_IDS ||
            stableId.startsWith(CreatorToolNamespace.PREFIX)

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
        workspaceSlice.codemodeNestedTools.forEach { nested ->
            val sid = nested.workspaceIdentity?.stableId ?: nested.name
            val ns = if (sid.startsWith("book_")) "book" else "workspace"
            rawCallables += RawCallable(
                stableId = sid,
                originalName = sid,
                namespace = ns,
                tool = nested,
                deferred = false,
                isSubagent = sid == BuiltinToolIds.SUBAGENT,
            )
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
        val topWorkspaceTools = when (codemodeMode) {
            CodemodeMode.HYBRID -> workspaceTools
            CodemodeMode.ONLY -> if (conversation == null || codemodeDisabled) emptyList() else {
                val enabledNames = workspaceTools.map { it.name }.toSet()
                workspaceSlice.codemodeNestedTools.filter {
                    it.workspaceIdentity?.stableId == BuiltinToolIds.SUBAGENT && it.name in enabledNames
                }.map { it.asManagedDispatch(wsEntity) }
            }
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
            val codemodeIdentity = workspaceToolIdentity(wsEntity, BuiltinToolIds.CODEMODE, workspaceToolRunner)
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
                assistantId = assistant.id,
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
            )
            val guarded = runner.buildTool().withWorkspaceExecutionGuard(
                identity = codemodeIdentity,
                loadWorkspace = { id -> workspaceRepository.getById(id) },
                toolRunner = workspaceToolRunner,
                caller = WorkspaceToolCaller.PARENT,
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
        ordinaryTools.forEach { tool ->
            CreatorToolNamespace.requireOrdinaryWireName(tool.name)
        }
        val tools = ordinaryTools + creatorTools + projectTools
        checkForbiddenNameConflicts(tools, workspaceSlice.forbidden)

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

        val updatedCapsBase = workspaceSlice.capabilities.copy(
            availableToolNames = finalWorkspaceToolNames,
            codemodeMode = codemodeMode,
            codemodeCallableTools = callableJsMap,
            codemodeCatalogBlock = codemodeCatalogBlock,
            codemodeWireName = codemodeWireName,
            codemodeManagedToolCount = callableEntries.size,
            codemodeDeferredMcpCount = deferredMcpCount,
        )
        val updatedCaps = updatedCapsBase.copy(
            reminderPrompt = workspaceReminderPrompt(
                workspaceName = updatedCapsBase.workspaceName,
                harnessMinimal = updatedCapsBase.harnessMinimal,
                exposedTargets = updatedCapsBase.exposedTargets,
                cwd = updatedCapsBase.instructionsCwd,
                overrides = updatedCapsBase.effectiveReminderOverrides ?: overrides,
                capabilities = updatedCapsBase,
                texts = toolTexts,
            ),
        )

        val foldedWorkspaceWireNames = if (codemodeMode == CodemodeMode.ONLY) {
            (workspaceTools + listOfNotNull(genericWorker)).map { it.name }.toSet() - ordinaryTools.map { it.name }.toSet()
        } else {
            emptySet()
        }
        val allForbiddenWireNames = buildSet {
            addAll(workspaceSlice.forbidden.keys)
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
            (creatorTools + projectTools).forEach { put(it.name, ToolCategory.LOCAL) }
        }
        return ChatToolSnapshot(
            tools = tools,
            bindings = buildToolBindings(tools),
            forbiddenWorkspaceToolNames = allForbiddenWireNames,
            pseudoIo = pseudoIo,
            toolCategories = toolCategories,
            wirePolicy = workspaceSlice.wirePolicy.copy(
                forbiddenWireNames = allForbiddenWireNames,
                toolOverridesFingerprint = toolOverridesFingerprint(overrides),
            ),
            workspaceCapabilities = updatedCaps,
            isCurrent = {
                (!legacyCreator || creatorEnabled) && dispatchCurrent() && project?.current() != false && workspaceSlice.isCurrent() &&
                    settingsStore.settingsFlow.value.toolOverrides == overrides &&
                    mcpManager.getLiveTools(assistant) == mcpRawEntries
            },
            collaborationIdentities = projectIdentity + dispatchIdentities() + skillIdentities,
            projectAccess = project,
            workerRoles = workerRoles,
            texts = toolTexts,
            globalTexts = globalTexts,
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
            appendLine("- Codemode (`$codemodeWireName`) is enabled in ONLY mode: workspace, book, memory, web search, and MCP tools are invoked inside `$codemodeWireName` via `await tools.<name>(args)` (use `text(...)`, `image(...)`, `store(k, v)`/`load(k)`, `searchTools(q)`, `describeTool(name)`).")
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
