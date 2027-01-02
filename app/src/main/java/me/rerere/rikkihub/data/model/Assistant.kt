package me.rerere.rikkihub.data.model

import kotlinx.serialization.json.JsonObject
import me.rerere.tavern.prompt.PromptPreset
import me.rerere.tavern.worldinfo.WorldInfoBook
import me.rerere.tavern.worldinfo.WorldInfoEntry
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkihub.data.ai.tools.local.LocalToolOption
import kotlin.uuid.Uuid

@Serializable
data class Assistant(
    val id: Uuid = Uuid.random(),
    val chatModelId: Uuid? = null, // 如果为null, 使用全局默认模型
    val name: String = "",
    // 停用的助手不在选助手的地方（抽屉、移动到助手、分享）列出；当前正在用的照常可用
    val enabled: Boolean = true,
    val avatar: Avatar = Avatar.Dummy,
    val useAssistantAvatar: Boolean = false, // 使用助手头像替代模型头像
    val tags: List<Uuid> = emptyList(),
    // 酒馆预设：提示词条目 + 顺序 + 组装选项 + 助手作用域正则（extensions.regex_scripts）。取代旧的整块/分块系统提示词
    @Serializable(with = PromptPresetSerializer::class)
    val promptPreset: PromptPreset = AssistantPresets.withSystemPrompt(""),
    /** 导入时从公开预设中分离的原始连接字段。仅随本人的设置保存。 */
    val localPresetFields: JsonObject = JsonObject(emptyMap()),
    val presetImportReceipt: String? = null,
    val temperature: Float? = null,
    val topP: Float? = null,
    // 上下文消息条数上限, 超出后阶梯式截断; 0 表示不限制
    val contextMessageLimit: Int = 0,
    val streamOutput: Boolean = true,
    val enableMemory: Boolean = false,
    val useGlobalMemory: Boolean = false, // 使用全局共享记忆而非助手隔离记忆
    val autoConsolidateMemory: Boolean = true, // 对话停下来后在后台自动整理记忆（做梦）; 关闭后只能手动整理
    val enableRecentChatsReference: Boolean = false,
    val messageTemplate: String = "{{ message }}",
    val presetMessages: List<UIMessage> = emptyList(),
    val quickMessageIds: Set<Uuid> = emptySet(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val maxTokens: Int? = null,
    // 酒馆预设带来的采样参数；null = 不发。top_k 之外的几个由各协议决定发不发（见 TextGenerationParams）
    val topK: Int? = null,
    val frequencyPenalty: Float? = null,
    val presencePenalty: Float? = null,
    val repetitionPenalty: Float? = null,
    val minP: Float? = null,
    val topA: Float? = null,
    val seed: Long? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val mcpServers: Set<Uuid> = emptySet(),
    val localTools: List<LocalToolOption> = emptyList(), // 2.8.0 起默认不开启任何本地工具（含时间信息）
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val followContextEdits: Boolean = true,
    val enableWebSearch: Boolean = false, // 网络搜索开关(每个助手独立)
    val workspaceId: Uuid? = null,
    // 附加工作区有序列表（主工作区删掉后按此顺序顺位接替）；空时省略序列化以保持旧快照/预设兼容。
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val extraWorkspaceIds: List<Uuid> = emptyList(),
    val background: String? = null, // 聊天页背景图地址(本地文件 URI 或网络 URL), 为 null 时无背景
    val backgroundOpacity: Float = 1.0f, // 背景图不透明度(0~1)
    val useGradientBackground: Boolean = false, // 开启后聊天页使用动态渐变背景
    val libraryEntryIds: Set<Uuid> = emptySet(),        // 启用的提示词库条目 ID（原模式注入）
    val lorebookIds: Set<Uuid> = emptySet(),            // 关联的 Lorebook ID
    val diceIds: Set<Uuid> = emptySet(),                // 选用的骰子 ID（顺序以骰子库为准）
    val enabledSkills: Set<String> = emptySet(),        // 启用的 skill 名称列表
    val enableTimeReminder: Boolean = false,            // 时间间隔提醒注入
    val timeReminderIntervalMinutes: Int = 60,          // 时间提醒间隔（分钟，至少 1 分钟）
    val promptTemplateId: String? = null,               // 这个助手用的提示词模板；null = 跟随全局
    val allowConversationSystemPrompt: Boolean = false, // 允许对话单独重写 system prompt
    val allowConversationPromptInjection: Boolean = false, // 允许对话单独绑定提示词注入
    // 酒馆模式：开时按完整布局组装（角色卡、用户设定、作者注释、组装选项）；
    // 关时用精简布局，提示词库和手动选用的世界书照常生效。新建助手默认关，导入酒馆预设的助手开
    val tavernMode: Boolean = false,
    val tavernScriptsEnabled: Boolean = false,
    // 每轮标题：在系统提示词末尾附上约定，让模型在回复末行写 <rk-title>（普通模式与酒馆模式共用）
    val enableMessageTitle: Boolean = false,
    // 新对话默认开启的工作区 CLI（agentId）；null = 普通对话。更换工作区时清空
    val defaultCliAgentId: String? = null,
    val freehandAgyWorkspaceIds: Set<String> = emptySet(),
    val disabledFreehandAgyWorkspaceIds: Set<String> = emptySet(),
    // 助手级默认审批策略覆盖；null = 跟随全局 Settings.defaultCliPermissionMode
    val defaultCliPermissionMode: me.rerere.rikkihub.data.cli.CliPermissionMode? = null,
    // 双栏助手卡片展示偏好：手写备注（留空不显示）与手动固定整行显示
    val cardNote: String = "",
    val cardWide: Boolean = false,
    val collaboration: CollaborationConfig? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val subagents: SubagentPolicy = SubagentPolicy(),
    val chatCliEffort: String? = null,
    // Keep the new-chat default out of task grants and omit it when unset to preserve older preset import receipts.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val defaultGenericSubagentEnabled: Boolean? = null,
    // 提炼文风条目的本机来源与字面选择映射（key = PromptEntry.identifier）；空时省略序列化，不进公开预设与普通投影。
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val distillEntrySources: Map<String, DistillEntrySource> = emptyMap(),
    // 显式删除来自提炼文风的条目的本机墓碑记录；空时省略序列化。
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val distillDeletedSources: Map<String, DistillDeletedSource> = emptyMap(),
) {
    /**
     * 更新助手绑定的主工作区（旧单选接口兼容语义）：
     * - 传 null 时清空全部工作区（含附加工作区）；
     * - 与当前主工作区相同时保留既有附加工作区与 CLI/子代理配置；
     * - 显式换到另一个非空主工作区时整体替换并清空默认 CLI 与其审批覆盖。
     */
    fun withWorkspace(newWorkspaceId: Uuid?): Assistant {
        if (newWorkspaceId == null) return withWorkspaceIds(emptyList())
        if (newWorkspaceId == workspaceId) return this
        return withWorkspaceIds(listOf(newWorkspaceId))
    }
}

/**
 * 助手提示词条目的本机提炼文风来源与字面语义元数据。
 * 仅随本机设置保存，不随公开预设、配置技能或普通网页写入暴露。
 * 克隆或 `copyFrom` 产出的副本仅保留 [literalText]，[styleId]/[blockId] 及上次写入依据置空。
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class DistillEntrySource(
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val styleId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val blockId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val styleVersionId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val lastWrittenContent: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val lastWrittenDigest: String? = null,
    val literalText: Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val followFinalized: Boolean = false,
) {
    val hasProvenance: Boolean
        get() = !styleId.isNullOrBlank() && !blockId.isNullOrBlank()

    fun detachedForCopy(): DistillEntrySource = DistillEntrySource(literalText = literalText)
}

/**
 * 显式删除提炼文风提示词条目的本机记录：
 * 后续重合入不自行复活已删来源；原生撤销以同 entryId 重建时可对应恢复原来源与字面选择。
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class DistillDeletedSource(
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val styleId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val blockId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val entryId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val previousSource: DistillEntrySource? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val deletedAtMillis: Long = 0L,
)

@Serializable
data class DistillLiteralUpdate(
    val entryId: String,
    val expectedLiteral: Boolean,
    val literal: Boolean,
)

data class DistillLiteralConflict(
    val entryId: String,
    val expectedLiteral: Boolean,
    val actualLiteral: Boolean?,
    val entryExists: Boolean,
    val isDistillEntry: Boolean,
)

data class DistillLiteralApplyResult(
    val assistant: Assistant,
    val appliedEntryIds: Set<String>,
    val conflicts: List<DistillLiteralConflict>,
) {
    val hasConflicts: Boolean get() = conflicts.isNotEmpty()
}

fun distillSourceKey(styleId: String, blockId: String): String =
    "source:${styleId.length}:$styleId:$blockId"

fun distillDetachedDeletedKey(entryId: String): String = "entry:$entryId"

internal fun Assistant.detachDistillLinks(all: Boolean = false): Assistant {
    if (distillEntrySources.values.none { it.followFinalized }) return this
    val entries = promptPreset.prompts.associateBy { it.identifier }
    val updated = distillEntrySources.mapValues { (id, source) ->
        if (source.followFinalized && (all || entries[id]?.content.orEmpty() != source.lastWrittenContent)) {
            source.copy(followFinalized = false)
        } else source
    }
    return if (updated == distillEntrySources) this else copy(distillEntrySources = updated)
}

fun Assistant.distillEntrySource(entryId: String): DistillEntrySource? = distillEntrySources[entryId]

fun Assistant.isDistillEntry(entryId: String): Boolean = entryId in distillEntrySources

fun Assistant.isDistillLiteralEntry(entryId: String): Boolean = distillEntrySources[entryId]?.literalText == true

/** 当前助手提示词中实际存在且开启字面语义的提炼条目 ID 集合。 */
fun Assistant.distillLiteralEntryIds(): Set<String> {
    if (distillEntrySources.isEmpty()) return emptySet()
    val present = promptPreset.prompts.mapTo(HashSet()) { it.identifier }
    return distillEntrySources.entries.mapNotNullTo(LinkedHashSet()) { (entryId, source) ->
        entryId.takeIf { source.literalText && entryId in present }
    }
}

/**
 * 面向网页投影与预览刷新键的字面标志映射：只包含当前可见的提炼条目，`false` 同样标明该条目来自提炼文风。
 * 无提炼条目时返回空映射。
 */
fun Assistant.distillLiteralFlags(): Map<String, Boolean> {
    if (distillEntrySources.isEmpty()) return emptyMap()
    val visibleIds = effectivePromptLayoutEntries().mapTo(HashSet()) { it.identifier }
    return buildMap {
        for ((entryId, source) in distillEntrySources) {
            if (entryId in visibleIds) put(entryId, source.literalText)
        }
    }
}

/** 查找当前助手中仍归属于 `(styleId, blockId)` 的有效提示词条目 ID（按布局顺序优先）。 */
fun Assistant.findDistillEntryIdBySource(styleId: String, blockId: String): String? {
    if (distillEntrySources.isEmpty()) return null
    val layoutIds = promptPreset.layout().entries.map { it.identifier }
    for (id in layoutIds) {
        val src = distillEntrySources[id] ?: continue
        if (src.styleId == styleId && src.blockId == blockId) return id
    }
    for (entry in promptPreset.prompts) {
        val src = distillEntrySources[entry.identifier] ?: continue
        if (src.styleId == styleId && src.blockId == blockId) return entry.identifier
    }
    return null
}

/** 查找 `(styleId, blockId)` 的显式删除记录。 */
fun Assistant.findDistillDeletedSource(styleId: String, blockId: String): DistillDeletedSource? {
    if (distillDeletedSources.isEmpty()) return null
    return distillDeletedSources[distillSourceKey(styleId, blockId)]
        ?: distillDeletedSources.values.firstOrNull { it.styleId == styleId && it.blockId == blockId }
}

/** 普通助手更新后显式保留写锁内最新助手的本机提炼来源与删除记录。 */
fun Assistant.preservingDistillMetadataFrom(current: Assistant): Assistant =
    if (distillEntrySources == current.distillEntrySources && distillDeletedSources == current.distillDeletedSources) this
    else copy(
        distillEntrySources = current.distillEntrySources,
        distillDeletedSources = current.distillDeletedSources,
    )

/** 清空本机提炼来源与删除记录（如 `fromPreset` 导入）。 */
fun Assistant.withoutDistillMetadata(): Assistant =
    if (distillEntrySources.isEmpty() && distillDeletedSources.isEmpty()) this
    else copy(distillEntrySources = emptyMap(), distillDeletedSources = emptyMap())

/** 克隆或 `copyFrom` 时仅带入实际复制条目的字面选择，不继承来源、合入依据与墓碑。 */
fun Assistant.withClonedDistillMetadata(
    source: Assistant,
    copiedEntryIds: Set<String> = promptPreset.prompts.mapTo(HashSet()) { it.identifier },
): Assistant {
    val copied = buildMap {
        for ((entryId, meta) in source.distillEntrySources) {
            if (entryId in copiedEntryIds) put(entryId, meta.detachedForCopy())
        }
    }
    return copy(distillEntrySources = copied, distillDeletedSources = emptyMap())
}

/** 显式删除单条提示词条目，并在同笔助手更新中为提炼条目留下删除记录。 */
fun Assistant.withPromptEntryRemoved(
    identifier: String,
    deletedAtMillis: Long = System.currentTimeMillis(),
): Assistant {
    val target = promptPreset.prompts.firstOrNull { it.identifier == identifier } ?: return this
    if (target.marker == true) return this
    return copy(promptPreset = promptPreset.withEntryRemoved(identifier))
        .recordingDistillEntriesRemoved(listOf(identifier), deletedAtMillis)
}

/** 显式删除多条提示词条目，并同笔记录对应提炼条目的删除事实。 */
fun Assistant.withPromptEntriesRemoved(
    identifiers: Collection<String>,
    deletedAtMillis: Long = System.currentTimeMillis(),
): Assistant {
    if (identifiers.isEmpty()) return this
    var next = this
    for (id in identifiers) {
        next = next.withPromptEntryRemoved(id, deletedAtMillis)
    }
    return next
}

/** 对已从预设显式移除的条目 ID 同步移除来源映射并写入墓碑。 */
fun Assistant.recordingDistillEntriesRemoved(
    identifiers: Collection<String>,
    deletedAtMillis: Long = System.currentTimeMillis(),
): Assistant {
    if (identifiers.isEmpty() || distillEntrySources.isEmpty()) return this
    var nextSources: MutableMap<String, DistillEntrySource>? = null
    var nextDeleted: MutableMap<String, DistillDeletedSource>? = null
    for (id in identifiers) {
        val previous = (nextSources ?: distillEntrySources)[id] ?: continue
        val sources = nextSources ?: distillEntrySources.toMutableMap().also { nextSources = it }
        val deleted = nextDeleted ?: distillDeletedSources.toMutableMap().also { nextDeleted = it }
        sources.remove(id)
        val stillTrackedElsewhere = previous.hasProvenance &&
            sources.values.any { it.styleId == previous.styleId && it.blockId == previous.blockId }
        val key = if (previous.hasProvenance && !stillTrackedElsewhere) {
            distillSourceKey(previous.styleId!!, previous.blockId!!)
        } else {
            distillDetachedDeletedKey(id)
        }
        deleted[key] = DistillDeletedSource(
            styleId = previous.styleId,
            blockId = previous.blockId,
            entryId = id,
            previousSource = previous,
            deletedAtMillis = deletedAtMillis,
        )
    }
    return if (nextSources == null) this else copy(
        distillEntrySources = nextSources,
        distillDeletedSources = nextDeleted ?: distillDeletedSources,
    )
}

/**
 * 预设条目集合发生真实增删（如配置技能 `presetEntries` 的 old/new 差异）时同步维护本机来源与墓碑：
 * - 仅改正文、名称、启停、排序的条目保留原来源与字面选择；
 * - 真实移除的提炼条目写入删除记录；
 * - 原生撤销重建同 ID 时从墓碑恢复原来源与字面选择。
 */
fun Assistant.reconcileDistillEntriesAfterPresetChange(
    previousEntryIds: Set<String>,
    currentEntryIds: Set<String> = promptPreset.prompts.mapTo(HashSet()) { it.identifier },
    deletedAtMillis: Long = System.currentTimeMillis(),
): Assistant {
    val removedIds = previousEntryIds - currentEntryIds
    val addedIds = currentEntryIds - previousEntryIds
    var next = if (removedIds.isEmpty()) this else recordingDistillEntriesRemoved(removedIds, deletedAtMillis)
    if (addedIds.isEmpty() || next.distillDeletedSources.isEmpty()) return next
    var nextSources: MutableMap<String, DistillEntrySource>? = null
    var nextDeleted: MutableMap<String, DistillDeletedSource>? = null
    for (id in addedIds) {
        if (id in (nextSources ?: next.distillEntrySources)) continue
        val deletedMap = nextDeleted ?: next.distillDeletedSources
        val matched = deletedMap.entries.firstOrNull { (_, record) ->
            record.entryId == id && record.previousSource != null
        } ?: continue
        val sources = nextSources ?: next.distillEntrySources.toMutableMap().also { nextSources = it }
        val deleted = nextDeleted ?: next.distillDeletedSources.toMutableMap().also { nextDeleted = it }
        sources[id] = matched.value.previousSource!!.copy(followFinalized = false)
        deleted.remove(matched.key)
    }
    return if (nextSources == null) next else next.copy(
        distillEntrySources = nextSources,
        distillDeletedSources = nextDeleted ?: next.distillDeletedSources,
    )
}

/** 更新单条已存在提炼条目的字面开关（仅对该条目存在于预设与来源映射时生效）。 */
fun Assistant.withDistillEntryLiteral(identifier: String, literal: Boolean): Assistant {
    if (promptPreset.prompts.none { it.identifier == identifier }) return this
    val current = distillEntrySources[identifier] ?: return this
    if (current.literalText == literal) return this
    return copy(distillEntrySources = distillEntrySources + (identifier to current.copy(literalText = literal)))
}

/** 按基线逐项校验并应用网页提交的提炼条目字面开关变更；存在任一冲突时不部分写入。 */
fun Assistant.applyDistillLiteralUpdates(updates: List<DistillLiteralUpdate>): DistillLiteralApplyResult {
    if (updates.isEmpty()) return DistillLiteralApplyResult(this, emptySet(), emptyList())
    val presentIds = promptPreset.prompts.mapTo(HashSet()) { it.identifier }
    val conflicts = ArrayList<DistillLiteralConflict>()
    val working = distillEntrySources.toMutableMap()
    val applied = LinkedHashSet<String>()
    for (update in updates) {
        val exists = update.entryId in presentIds
        val current = working[update.entryId]
        if (!exists || current == null || current.literalText != update.expectedLiteral) {
            conflicts += DistillLiteralConflict(
                entryId = update.entryId,
                expectedLiteral = update.expectedLiteral,
                actualLiteral = current?.literalText,
                entryExists = exists,
                isDistillEntry = current != null,
            )
            continue
        }
        if (current.literalText != update.literal) {
            working[update.entryId] = current.copy(literalText = update.literal)
        }
        applied += update.entryId
    }
    if (conflicts.isNotEmpty()) {
        return DistillLiteralApplyResult(this, emptySet(), conflicts)
    }
    val updated = if (working == distillEntrySources) this else copy(distillEntrySources = working)
    return DistillLiteralApplyResult(updated, applied, emptyList())
}

@Serializable
data class QuickMessage(
    val id: Uuid = Uuid.random(),
    val title: String = "",
    val content: String = "",
)

/**
 * 世界书：一组酒馆世界书条目（`WorldInfoEntry`，酒馆原格式，导入导出无损）。
 * [enabled] 是 rikkihub 自己的总开关；其余字段对应酒馆世界书文件。
 */
@Serializable
data class Lorebook(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val description: String = "",
    val enabled: Boolean = true,
    val entries: List<@Serializable(with = WorldInfoEntrySerializer::class) WorldInfoEntry> = emptyList(),
    val extra: JsonObject = JsonObject(emptyMap()),
    val entryOrigins: Map<Int, WorldInfoBook.EntryOrigin> = emptyMap(),
)
