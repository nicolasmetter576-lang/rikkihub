package me.rerere.rikkihub.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.ai.ui.limitContext
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.ai.dice.DiceTransformer
import me.rerere.rikkihub.data.model.DicePosition
import me.rerere.rikkihub.data.ai.parallelToolCallsPrompt
import me.rerere.rikkihub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkihub.data.ai.tavern.PreparedTurn
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.ToolCategory
import me.rerere.rikkihub.data.ai.tools.resolveBuiltinToolId
import me.rerere.rikkihub.data.ai.tools.withProviderWireToolRenames
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkihub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkihub.data.ai.transformers.MessageTitleConventionTransformer
import me.rerere.rikkihub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkihub.data.board.BoardTransformer
import me.rerere.rikkihub.data.board.StewardRecord
import me.rerere.rikkihub.data.cli.AgyContextSection
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MemoryFile
import me.rerere.rikkihub.data.workspace.WorkspaceFileSnapshotTransformer
import me.rerere.rikkihub.data.workspace.resolveSafeLocalFile
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.AssembledItem
import me.rerere.tavern.prompt.PromptMarkers
import me.rerere.tavern.token.TokenCounter
import java.io.File

private val SQUASH_EXCLUDED_IDENTIFIERS = setOf("newMainChat", "newChat", "groupNudge")
private val METER_ESTIMATE_EXCLUDED_KINDS = setOf("template", "variables", "world_info", "tool_group", "status", "error")
private const val WORKSPACE_INSTRUCTIONS_MARKER = "\n\n<workspace_instructions>"

/** 诚实直达路由白名单：禁止产出无真实可达路由的 `conversation` 或泛化 `role/...`。 */
internal fun sanitizeContextOrigin(origin: String?): String? {
    val value = origin?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val area = value.substringBefore('/')
    return when (area) {
        "assistant", "memory", "workspace", "book", "character", "subagent", "generic_subagent" ->
            value.takeIf { '/' in value && value.substringAfter('/').isNotBlank() }
        "skills", "tools", "library", "dice", "cli" -> value
        else -> null
    }
}

internal fun ContextSection.withSanitizedOrigins(): ContextSection = copy(
    origin = sanitizeContextOrigin(origin),
    segments = segments.map { seg -> seg.copy(origin = sanitizeContextOrigin(seg.origin)) },
)

/** 在非 CLI 原生 API 尚无上次实测用量时，按已计算出的有效发送段补齐下一轮估算（三态计量卡）。 */
internal fun ContextMeter.withEstimatedFallback(sections: List<ContextSection>, cli: Boolean): ContextMeter {
    if (cli || used != null) return this
    val estimatedTotal = sections.asSequence()
        .filter { it.omitted == null && it.kind !in METER_ESTIMATE_EXCLUDED_KINDS }
        .sumOf { it.tokens ?: 0 }
    return if (estimatedTotal > 0) copy(used = estimatedTotal, estimated = true) else this
}

internal fun ChatToolSnapshot.withSafeProviderRenamesAndFilter(
    model: Model,
    settings: Settings,
    policy: ContextPolicy,
): ChatToolSnapshot {
    val provider = model.findProvider(settings.providers)
    val renamed = if (provider != null) withProviderWireToolRenames(provider, settings.toolOverrides) else this
    return policy.filter(renamed)
}

internal fun ChatToolSnapshot.freehandWireName(): String? =
    tools.singleOrNull { it.workspaceIdentity?.mode == WorkspaceToolMode.FREEHAND }?.name

/**
 * 与 [me.rerere.rikkihub.data.ai.requestPromptSection] + `boardDelivery` 逐字节一致，
 * 并同步产出 `RIKKIHUB_CONTEXT` 槽位内的有序分段。
 */
internal fun buildRequestPromptParts(
    assistant: Assistant,
    memories: List<MemoryFile>,
    settings: Settings,
    snapshot: ChatToolSnapshot,
    model: Model,
    messages: List<UIMessage>,
    boardDeliveryText: String? = null,
    includeMemory: Boolean = assistant.enableMemory,
): Pair<String, List<ContextSegment>> {
    val segments = mutableListOf<ContextSegment>()
    val text = buildString {
        if (includeMemory) {
            val memoryPrompt = buildMemoryPrompt(memories, settings.toolOverrides)
            appendLine()
            append(memoryPrompt)
            if (memoryPrompt.isNotBlank()) {
                segments += ContextSegment(
                    kind = "memory",
                    text = memoryPrompt.trim(),
                    source = "memory",
                    origin = "memory/${assistant.id}",
                )
            }
        }
        snapshot.tools.forEach { tool ->
            val toolPrompt = tool.systemPrompt(model, messages)
            appendLine()
            append(toolPrompt)
            if (toolPrompt.isNotBlank()) {
                val isSkill = tool.name == snapshot.workspaceCapabilities?.useSkillWireName ||
                    resolveBuiltinToolId(tool.name, settings.toolOverrides) == BuiltinToolIds.USE_SKILL ||
                    snapshot.toolCategories[tool.name] == ToolCategory.SKILLS
                segments += ContextSegment(
                    kind = if (isSkill) "skills" else "tool_prompt",
                    label = if (isSkill) "" else tool.name,
                    text = toolPrompt.trim(),
                    source = if (isSkill) "skills" else tool.name,
                    origin = if (isSkill) "skills" else "tools",
                )
            }
        }
        parallelToolCallsPrompt(settings.toolExecution, snapshot.tools, snapshot.texts)?.let { parallel ->
            appendLine()
            append(parallel)
            if (parallel.isNotBlank()) {
                segments += ContextSegment(
                    kind = "parallel_tools",
                    text = parallel.trim(),
                    source = "parallel_tools",
                    origin = "tools",
                )
            }
        }
        boardDeliveryText?.let { delivery ->
            append("\n")
            append(delivery)
            if (delivery.isNotBlank()) {
                segments += ContextSegment(
                    kind = "project_delivery",
                    text = delivery.trim(),
                    source = "project_delivery",
                )
            }
        }
    }
    return text to segments
}

internal fun splitWorkspacePromptSegments(
    addedText: String,
    workspaceName: String,
    workspaceOrigin: String?,
): List<ContextSegment> {
    if (addedText.isBlank()) return emptyList()
    val markerIndex = addedText.indexOf(WORKSPACE_INSTRUCTIONS_MARKER)
    return buildList {
        if (markerIndex < 0) {
            val trimmed = addedText.trim()
            if (trimmed.startsWith("<workspace_instructions>")) {
                add(ContextSegment("workspace_instructions", "AGENTS.md", trimmed, "workspace_instructions", workspaceOrigin))
            } else if (trimmed.isNotEmpty()) {
                add(ContextSegment("workspace_reminder", workspaceName, trimmed, "workspace", workspaceOrigin))
            }
        } else {
            val reminder = addedText.substring(0, markerIndex).trim()
            if (reminder.isNotEmpty()) {
                add(ContextSegment("workspace_reminder", workspaceName, reminder, "workspace", workspaceOrigin))
            }
            val instructions = addedText.substring(markerIndex + 2).trim()
            if (instructions.isNotEmpty()) {
                add(ContextSegment("workspace_instructions", "AGENTS.md", instructions, "workspace_instructions", workspaceOrigin))
            }
        }
    }
}

internal data class SegmentedPreviewMessage(
    val message: UIMessage,
    val segments: List<ContextSegment>,
)

/**
 * 复用只读 [PreparedTurn.inspect]（不改动 `TurnPreparation.kt`）复现 [me.rerere.tavern.prompt.ChatCompletion.squashSystemMessages]
 * 的精确合并分组，输出与 [PreparedTurn.build] 逐条 1-to-1 对齐的有序分段。
 */
internal suspend fun buildSegmentedTurnMessages(
    turn: PreparedTurn,
    history: List<UIMessage>,
    rikkihubContext: String,
    rikkihubSegments: List<ContextSegment>,
    assistant: Assistant,
    customSystemPrompt: String?,
    characterId: String?,
    workspaceId: String?,
): List<SegmentedPreviewMessage> {
    val built = turn.build(history, rikkihubContext)
    val inspected = turn.inspect(history, rikkihubContext)
    val squash = turn.base.options.squashSystemMessages
    val characterOrigin = characterId?.let { "character/$it" }
    val workspaceOrigin = workspaceId?.let { "workspace/$it" }
    val entriesById = turn.base.layout.entries.associateBy { it.identifier }

    fun shouldSquash(item: AssembledItem): Boolean =
        item is AssembledItem.Generated &&
            item.identifier !in SQUASH_EXCLUDED_IDENTIFIERS &&
            item.role == PromptRole.SYSTEM &&
            item.name == null

    fun segmentsForGenerated(item: AssembledItem.Generated): List<ContextSegment> {
        if (item.identifier == PromptMarkers.RIKKIHUB_CONTEXT) {
            return if (rikkihubSegments.isNotEmpty()) rikkihubSegments
            else item.content.trim().takeIf { it.isNotEmpty() }?.let {
                listOf(ContextSegment(if (turn.freehandMode) "freehand_guide" else "tool_prompt", "", it, item.identifier, workspaceOrigin))
            }.orEmpty()
        }
        val text = item.content.trim()
        if (text.isEmpty()) return emptyList()
        val id = item.identifier
        val entry = entriesById[id]
        return when {
            id == PromptMarkers.WORLD_INFO_BEFORE || id == PromptMarkers.WORLD_INFO_AFTER || id.startsWith("customDepthWI_") -> {
                val label = when (id) {
                    PromptMarkers.WORLD_INFO_BEFORE, PromptMarkers.WORLD_INFO_AFTER -> entry?.name?.trim().orEmpty()
                    else -> ""
                }
                listOf(ContextSegment("world_info", label, text, id))
            }
            id in setOf(
                PromptMarkers.CHAR_DESCRIPTION,
                PromptMarkers.CHAR_PERSONALITY,
                PromptMarkers.SCENARIO,
                PromptMarkers.DIALOGUE_EXAMPLES,
                "DEPTH_PROMPT",
                "example",
            ) -> listOf(ContextSegment("character", entry?.name?.trim().orEmpty(), text, id, characterOrigin))
            id == PromptMarkers.PERSONA_DESCRIPTION || id == "PERSONA_DESCRIPTION" ->
                listOf(ContextSegment("character", entry?.name?.trim().orEmpty(), text, id, "assistant/${assistant.id}"))
            id == "authorsNote" || id == "2_floating_prompt" ->
                listOf(ContextSegment("character", entry?.name?.trim().orEmpty(), text, id))
            entry != null && entry.marker != true -> {
                val rawName = entry.name?.trim().orEmpty()
                val label = if (id == PromptMarkers.MAIN && rawName.lowercase() in setOf("", "main", "main prompt", "主提示词")) "" else rawName
                val overriddenByCard = characterOrigin != null && entry.forbidOverrides != true && (
                    id == PromptMarkers.MAIN && !turn.base.systemPromptOverride.isNullOrEmpty() ||
                        id == PromptMarkers.JAILBREAK && !turn.base.jailbreakPromptOverride.isNullOrEmpty()
                    )
                val isConversationOverride = id == PromptMarkers.MAIN &&
                    assistant.allowConversationSystemPrompt &&
                    !customSystemPrompt.isNullOrBlank()
                val origin = when {
                    overriddenByCard -> characterOrigin
                    id in turn.libraryIdentifiers -> "library"
                    isConversationOverride -> null
                    else -> "assistant/${assistant.id}"
                }
                listOf(ContextSegment("assistant_prompt", label, text, id, origin))
            }
            else -> listOf(ContextSegment("assistant_prompt", entry?.name?.trim().orEmpty().ifEmpty { id }, text, id, "assistant/${assistant.id}"))
        }
    }

    val grouped = mutableListOf<MutableList<ContextSegment>>()
    var lastWasSquashable = false
    for (item in inspected) {
        if (item is AssembledItem.Generated && item.role == PromptRole.SYSTEM && item.content.isEmpty()) continue
        if (squash && shouldSquash(item)) {
            val segs = segmentsForGenerated(item as AssembledItem.Generated)
            if (lastWasSquashable && grouped.isNotEmpty()) {
                grouped.last().addAll(segs)
            } else {
                grouped += segs.toMutableList()
                lastWasSquashable = true
            }
        } else {
            lastWasSquashable = false
            grouped += when (item) {
                is AssembledItem.Generated -> segmentsForGenerated(item).toMutableList()
                is AssembledItem.History -> mutableListOf()
            }
        }
    }

    if (grouped.size != built.size) {
        return built.map { msg -> SegmentedPreviewMessage(msg, emptyList()) }
    }
    return built.mapIndexed { index, msg ->
        val segs = grouped[index]
        if (segs.isEmpty() && msg.isSynthetic && msg.role == MessageRole.USER && msg.toRawText().startsWith("<time_reminder>")) {
            SegmentedPreviewMessage(
                msg,
                listOf(ContextSegment("time_reminder", "", msg.inspectionText().trim(), "TimeReminder", "assistant/${assistant.id}")),
            )
        } else {
            SegmentedPreviewMessage(msg, segs)
        }
    }
}

/**
 * 标准原生 API 预览组装：跑完与真实发送完全一致的后置转换器链，
 * 保证每条 [SegmentedPreviewMessage.message] 与真实出站逐字节一致，同时记录每步插入的分段。
 */
internal suspend fun assembleStandardApiPreview(
    ctx: TransformerContext,
    turn: PreparedTurn,
    allMessages: List<UIMessage>,
    ownText: String,
    ownSegments: List<ContextSegment>,
    assistant: Assistant,
    customSystemPrompt: String?,
    characterId: String?,
    workspaceId: String?,
    workspaceName: String,
    policy: ContextPolicy,
    uploadDir: File,
    templateTransformer: InputMessageTransformer,
    workspaceReminderTransformer: WorkspaceReminderTransformer,
    companionVisible: Boolean,
    /** 按条数限制截取后再整理过的消息，不能再截一次。 */
    workingCopy: List<UIMessage>? = null,
): List<SegmentedPreviewMessage> {
    val workspaceOrigin = workspaceId?.let { "workspace/$it" }
    val limited = workingCopy ?: allMessages.limitContext(assistant.contextMessageLimit)
    val history = TimeReminderTransformer.transform(ctx, limited)
    val initial = buildSegmentedTurnMessages(
        turn = turn,
        history = history,
        rikkihubContext = ownText,
        rikkihubSegments = ownSegments,
        assistant = assistant,
        customSystemPrompt = customSystemPrompt,
        characterId = characterId,
        workspaceId = workspaceId,
    )

    val messages = initial.map { it.message }.toMutableList()
    val systemSegments = initial.map { it.segments.toMutableList() }.toMutableList()

    // 追踪真实历史/草稿消息内的附加块，仅在存在附加块时产出多段 segments。
    data class UserTracks(
        var diceTop: String? = null,
        val documents: MutableList<Pair<String, String>> = mutableListOf(),
        var bodyPartsStart: Int = 0,
        var bodyPartsEnd: Int = 0,
        var correctionPartIndex: Int? = null,
        var snapshotPartIndex: Int? = null,
        var diceBottom: String? = null,
        var boardText: String? = null,
    )
    val tracks = messages.map { msg ->
        if (msg.isSynthetic) null else {
            val correction = policy.corrections[msg.id.toString()]?.takeIf(String::isNotBlank)
            val corrIdx = if (correction != null && msg.parts.lastOrNull() is UIMessagePart.Text &&
                (msg.parts.last() as UIMessagePart.Text).text == "\n\n[Correction] $correction"
            ) msg.parts.lastIndex else null
            UserTracks(
                bodyPartsStart = 0,
                bodyPartsEnd = corrIdx ?: msg.parts.size,
                correctionPartIndex = corrIdx,
            )
        }
    }.toMutableList()

    // 1. 不可读上传附件占位 + DocumentAsPromptTransformer
    val upload = listOf(uploadDir)
    val docNamesPerMsg = messages.map { msg ->
        msg.parts.filterIsInstance<UIMessagePart.Document>().map { it.fileName }
    }
    var current: List<UIMessage> = withContext(Dispatchers.IO) {
        messages.map { msg ->
            if (msg.parts.none { it is UIMessagePart.Document }) msg else msg.copy(parts = msg.parts.map { part ->
                if (part is UIMessagePart.Document && resolveSafeLocalFile(part.url, upload) == null) {
                    UIMessagePart.Text("[File: ${part.fileName}]")
                } else part
            })
        }
    }
    val beforeDoc = current
    current = DocumentAsPromptTransformer.transform(ctx, current)
    current.forEachIndexed { idx, msg ->
        val track = tracks[idx] ?: return@forEachIndexed
        val added = msg.parts.size - beforeDoc[idx].parts.size
        if (added > 0) {
            track.bodyPartsStart += added
            track.bodyPartsEnd += added
            track.correctionPartIndex = track.correctionPartIndex?.plus(added)
            val names = docNamesPerMsg[idx]
            for (p in 0 until added) {
                val partText = (msg.parts[p] as? UIMessagePart.Text)?.text?.trim().orEmpty()
                if (partText.isNotEmpty()) {
                    val label = Regex("""name="([^"]+)"""").find(partText)?.groupValues?.getOrNull(1)
                        ?: names.getOrNull(p).orEmpty()
                    track.documents += label to partText
                }
            }
        }
    }

    // 2. WorkspaceFileSnapshotTransformer
    val beforeSnap = current
    current = WorkspaceFileSnapshotTransformer.transform(ctx, current)
    current.forEachIndexed { idx, msg ->
        val track = tracks[idx] ?: return@forEachIndexed
        if (msg.parts.size > beforeSnap[idx].parts.size) {
            track.snapshotPartIndex = msg.parts.lastIndex
        }
    }

    // 3. TemplateTransformer
    current = templateTransformer.transform(ctx, current)
    val afterTemplate = current

    // 4. WorkspaceReminderTransformer
    val beforeWs = current
    current = workspaceReminderTransformer.transform(ctx, current)
    if (current.size == beforeWs.size + 1) {
        val added = current[0].inspectionText()
        systemSegments.add(0, splitWorkspacePromptSegments(added, workspaceName, workspaceOrigin).toMutableList())
        tracks.add(0, null)
    } else if (current.size == beforeWs.size) {
        val sysIdx = beforeWs.indexOfFirst { it.role == MessageRole.SYSTEM }
        if (sysIdx >= 0) {
            val prevText = beforeWs[sysIdx].inspectionText()
            val nextText = current[sysIdx].inspectionText()
            if (nextText != prevText && nextText.startsWith(prevText)) {
                val added = nextText.removePrefix(prevText).removePrefix("\n\n")
                systemSegments[sysIdx].addAll(splitWorkspacePromptSegments(added, workspaceName, workspaceOrigin))
            }
        }
    }

    // 5. MessageTitleConventionTransformer
    val beforeTitle = current
    current = MessageTitleConventionTransformer.transform(ctx, current)
    if (current.size == beforeTitle.size + 1) {
        val added = current[0].inspectionText().trim()
        systemSegments.add(0, mutableListOf(ContextSegment("message_title", "", added, "message_title", "assistant/${assistant.id}")))
        tracks.add(0, null)
    } else if (current.size == beforeTitle.size) {
        val sysIdx = beforeTitle.indexOfFirst { it.role == MessageRole.SYSTEM }
        if (sysIdx >= 0) {
            val prevText = beforeTitle[sysIdx].inspectionText()
            val nextText = current[sysIdx].inspectionText()
            if (nextText != prevText && nextText.startsWith(prevText)) {
                val added = nextText.removePrefix(prevText).removePrefix("\n\n").trim()
                if (added.isNotEmpty()) {
                    systemSegments[sysIdx].add(ContextSegment("message_title", "", added, "message_title", "assistant/${assistant.id}"))
                }
            }
        }
    }

    // 6. DiceTransformer
    val beforeDice = current
    val diceSystemTop = DiceRecord.systemBlock(beforeDice, DicePosition.SYSTEM_TOP)
    val diceSystemEnd = DiceRecord.systemBlock(beforeDice, DicePosition.SYSTEM_END)
    current = DiceTransformer.transform(ctx, current)
    if (current.size == beforeDice.size + 1) {
        val segs = mutableListOf<ContextSegment>()
        diceSystemTop?.trim()?.takeIf { it.isNotEmpty() }?.let { segs += ContextSegment("dice", "", it, "Dice", "dice") }
        diceSystemEnd?.trim()?.takeIf { it.isNotEmpty() }?.let { segs += ContextSegment("dice", "", it, "Dice", "dice") }
        systemSegments.add(0, segs)
        tracks.add(0, null)
    } else if (current.size == beforeDice.size) {
        val sysIdx = beforeDice.indexOfFirst { it.role == MessageRole.SYSTEM }
        if (sysIdx >= 0) {
            diceSystemTop?.trim()?.takeIf { it.isNotEmpty() }?.let {
                systemSegments[sysIdx].add(0, ContextSegment("dice", "", it, "Dice", "dice"))
            }
            diceSystemEnd?.trim()?.takeIf { it.isNotEmpty() }?.let {
                systemSegments[sysIdx].add(ContextSegment("dice", "", it, "Dice", "dice"))
            }
        }
    }
    val offsetAfterSys = current.size - beforeDice.size
    beforeDice.forEachIndexed { i, beforeMsg ->
        val idx = i + offsetAfterSys
        val track = tracks[idx] ?: return@forEachIndexed
        val dice = DiceRecord.of(beforeMsg) ?: return@forEachIndexed
        track.diceTop = DiceRecord.block(dice, DicePosition.USER_TOP)?.trim()?.takeIf { it.isNotEmpty() }
        track.diceBottom = DiceRecord.block(dice, DicePosition.USER_BOTTOM)?.trim()?.takeIf { it.isNotEmpty() }
    }

    // 7. BoardTransformer
    val beforeBoard = current
    current = BoardTransformer { companionVisible }.transform(ctx, current)
    current.forEachIndexed { idx, msg ->
        val track = tracks[idx] ?: return@forEachIndexed
        val prevText = beforeBoard[idx].inspectionText()
        val nextText = msg.inspectionText()
        if (nextText != prevText && nextText.startsWith(prevText)) {
            track.boardText = nextText.removePrefix(prevText).trim().takeIf { it.isNotEmpty() }
        }
    }

    val templateOffset = current.size - afterTemplate.size
    return current.mapIndexed { idx, msg ->
        val track = tracks[idx]
        if (track == null) {
            SegmentedPreviewMessage(msg, systemSegments[idx])
        } else {
            val hasEnrichment = track.diceTop != null || track.documents.isNotEmpty() ||
                track.correctionPartIndex != null || track.snapshotPartIndex != null ||
                track.diceBottom != null || track.boardText != null
            if (!hasEnrichment) {
                SegmentedPreviewMessage(msg, emptyList())
            } else {
                val baseTemplateMsg = afterTemplate.getOrNull(idx - templateOffset) ?: msg
                val segs = buildList {
                    track.diceTop?.let { add(ContextSegment("dice", "", it, "Dice", "dice")) }
                    for ((label, docText) in track.documents) {
                        add(ContextSegment("document", label, docText, "document"))
                    }
                    val bodySlice = baseTemplateMsg.parts.subList(
                        track.bodyPartsStart.coerceIn(0, baseTemplateMsg.parts.size),
                        track.bodyPartsEnd.coerceIn(0, baseTemplateMsg.parts.size),
                    )
                    val bodyText = UIMessage(role = msg.role, parts = bodySlice).inspectionText().trim()
                    if (bodyText.isNotEmpty()) {
                        add(ContextSegment("message", "", bodyText, msg.role.name))
                    }
                    track.correctionPartIndex?.let { cIdx ->
                        val cText = (baseTemplateMsg.parts.getOrNull(cIdx) as? UIMessagePart.Text)?.text?.trim().orEmpty()
                        if (cText.isNotEmpty()) add(ContextSegment("correction", "", cText, "correction"))
                    }
                    track.snapshotPartIndex?.let { sIdx ->
                        val sText = (baseTemplateMsg.parts.getOrNull(sIdx) as? UIMessagePart.Text)?.text?.trim().orEmpty()
                        if (sText.isNotEmpty()) {
                            add(ContextSegment("workspace_file_snapshot", workspaceName, sText, "workspace_files", workspaceOrigin))
                        }
                    }
                    track.diceBottom?.let { add(ContextSegment("dice", "", it, "Dice", "dice")) }
                    track.boardText?.let { add(ContextSegment("board", "", it, "board")) }
                }
                SegmentedPreviewMessage(msg, segs)
            }
        }
    }
}

/** Freehand 原生 API 历史/草稿消息的轻分段（仅当含协作来信或纠正说明时拆段，绝不虚构工作区提示）。 */
internal fun freehandMessageSegments(message: UIMessage, policy: ContextPolicy): List<ContextSegment> {
    if (message.isSynthetic) return emptyList()
    val correction = policy.corrections[message.id.toString()]?.takeIf(String::isNotBlank)
    val hasSteward = message.role == MessageRole.USER && StewardRecord.of(message.parts)?.letters?.isNotEmpty() == true
    if (correction == null && !hasSteward) return emptyList()
    val full = message.inspectionText()
    val letters = if (hasSteward) StewardRecord.of(message.parts) else null
    val withoutSteward = if (letters != null) {
        val stewardBlock = StewardRecord.withUserBlock(
            UIMessage(role = MessageRole.USER, parts = StewardRecord.attach(listOf(UIMessagePart.Text("")), letters)),
        ).toRawText().trim()
        if (stewardBlock.isNotEmpty() && full.endsWith(stewardBlock)) {
            full.removeSuffix(stewardBlock).trimEnd() to stewardBlock
        } else full to null
    } else full to null
    val (beforeBoard, boardText) = withoutSteward
    val corrMarker = correction?.let { "[Correction] $it" }
    val (bodyText, corrText) = if (corrMarker != null && beforeBoard.endsWith(corrMarker)) {
        beforeBoard.removeSuffix(corrMarker).trimEnd() to corrMarker
    } else beforeBoard to null
    return buildList {
        if (bodyText.isNotBlank()) add(ContextSegment("message", "", bodyText.trim(), message.role.name))
        corrText?.let { add(ContextSegment("correction", "", it, "correction")) }
        boardText?.let { add(ContextSegment("board", "", it, "board")) }
    }
}

/**
 * AGY CLI 稳定层合并：仅将**同一 `delivery` 通道**内连续的 `stableSections` 合并为一条多段 `SYSTEM` 卡片，
 * 不同 `delivery`（如 `AGENT_MD_BODY` / `WORKSPACE_AGENT_FILE` / `SYSTEM_PROMPT_APPEND`）保持独立卡片。
 */
internal fun mergeAgyStableSections(
    stableSections: List<AgyContextSection>,
    freehand: Boolean,
    assistantId: String,
    characterId: String?,
    workspaceId: String?,
    workspaceName: String,
    libraryIdentifiers: Set<String>,
    systemPromptText: String? = null,
): List<ContextSection> {
    if (stableSections.isEmpty()) return emptyList()
    val workspaceOrigin = workspaceId?.let { "workspace/$it" }
    val characterOrigin = characterId?.let { "character/$it" }

    fun toSegment(block: AgyContextSection): ContextSegment {
        val key = block.key
        return when {
            key == "workspace_env" -> ContextSegment("workspace_env", workspaceName, block.content, key, workspaceOrigin)
            key == "freehand_runtime" -> ContextSegment("freehand_guide", block.label, block.content, key, workspaceOrigin)
            key == "memory" -> ContextSegment("memory", "", block.content, key, "memory/$assistantId")
            key == "skills" -> ContextSegment("skills", "", block.content, key, "skills")
            key == "bridged_tools" -> ContextSegment("tool_prompt", block.label, block.content, key, "tools")
            key == "message_title" -> ContextSegment("message_title", "", block.content, key, "assistant/$assistantId")
            key == "workspace_agent_body" -> ContextSegment("workspace_instructions", block.label, block.content, key, workspaceOrigin)
            key == "world_info_before" || key == "world_info_after" || key == "world_info_constant" ->
                ContextSegment("world_info", block.label, block.content, key)
            key in setOf("char_description", "char_personality", "scenario", "dialogue_examples", "char_depth_prompt") ->
                ContextSegment("character", block.label, block.content, key, characterOrigin)
            key == "persona" -> ContextSegment("character", block.label, block.content, key, "assistant/$assistantId")
            key.startsWith("preset:") -> {
                val id = key.removePrefix("preset:")
                val label = if (id == PromptMarkers.MAIN && block.label.lowercase() in setOf("", "main", "main prompt", "主提示词")) "" else block.label
                val origin = if (id in libraryIdentifiers) "library" else "assistant/$assistantId"
                ContextSegment("assistant_prompt", label, block.content, key, origin)
            }
            else -> ContextSegment("assistant_prompt", block.label, block.content, key, "assistant/$assistantId")
        }
    }

    val runs = mutableListOf<MutableList<AgyContextSection>>()
    for (block in stableSections) {
        if (runs.isEmpty() || runs.last().last().delivery != block.delivery) {
            runs += mutableListOf(block)
        } else {
            runs.last() += block
        }
    }

    return runs.map { group ->
        val delivery = group.first().delivery
        val segments = group.map(::toSegment)
        val joined = if (runs.size == 1 && !systemPromptText.isNullOrEmpty() &&
            delivery in setOf("AGENT_MD_BODY", "WORKSPACE_AGENT_FILE", "SYSTEM_PROMPT_APPEND")
        ) {
            systemPromptText
        } else if (freehand && group.size > 1) {
            // 与 AgyProfileStore.agentBody 拼接规则一致：预设/运行说明间用 \n，末尾 bridged_tools 前用 \n\n
            buildString {
                group.forEachIndexed { index, block ->
                    if (index > 0) append(if (block.key == "bridged_tools") "\n\n" else "\n")
                    append(block.content)
                }
            }
        } else {
            group.joinToString("\n\n") { it.content }
        }
        val sectionOrigin = if (segments.size == 1) segments.single().origin else when (delivery) {
            "WORKSPACE_AGENT_FILE" -> workspaceOrigin
            "SYSTEM_PROMPT_APPEND" -> "cli"
            else -> "assistant/$assistantId"
        }
        ContextSection(
            kind = "prompt",
            title = MessageRole.SYSTEM.name,
            text = joined,
            source = if (group.size == 1) group.single().key else delivery,
            tokens = TokenCounter.count(joined),
            delivery = delivery,
            origin = sanitizeContextOrigin(sectionOrigin),
            segments = segments,
        )
    }
}

internal fun agyDynamicSectionToContext(
    block: AgyContextSection,
    assistantId: String,
    workspaceId: String?,
    workspaceName: String,
): ContextSection {
    val workspaceOrigin = workspaceId?.let { "workspace/$it" }
    val (segKind, label, origin) = when (block.key) {
        "history_guide" -> Triple("history_guide", "", "cli")
        "first_file_snapshot" -> Triple("workspace_file_snapshot", workspaceName, workspaceOrigin)
        "time_reminder" -> Triple("time_reminder", "", "assistant/$assistantId")
        "project_delivery" -> Triple("project_delivery", "", null)
        "dynamic_world_info" -> Triple("world_info", block.label, null)
        "authors_note" -> Triple("character", block.label, null)
        else -> Triple("assistant_prompt", block.label, "assistant/$assistantId")
    }
    return ContextSection(
        kind = "prompt",
        title = block.label,
        text = block.content,
        source = block.key,
        tokens = TokenCounter.count(block.content),
        delivery = block.delivery,
        origin = sanitizeContextOrigin(origin),
        segments = listOf(ContextSegment(segKind, label, block.content, block.key, sanitizeContextOrigin(origin))),
    )
}

/** 精确推导未带入历史消息的真实原因（B9）。 */
internal fun classifyOmittedHistoryReason(
    message: UIMessage,
    base: Conversation,
    policy: ContextPolicy,
    projectedMessages: List<UIMessage>,
    checkpointCutIds: Set<String>,
    limitedIds: Set<String>,
    freehandRetainedIds: Set<String>?,
    isCli: Boolean,
): String {
    val id = message.id.toString()
    val node = base.messageNodes.firstOrNull { it.currentMessage.id == message.id }
    val excludedByAgyVariant = isCli && node?.id !in base.replyAnchorIds && policy.excluded.isNotEmpty() &&
        node?.messages?.any { it.id.toString() in policy.excluded } == true
    if (id in policy.excluded || excludedByAgyVariant) return "excluded"
    if (id in policy.invalidated) return "invalidated"
    if (isCli && message.isContextCheckpoint && message.agySummarySource != null &&
        projectedMessages.none { it.id == message.id }
    ) {
        val active = projectedMessages.firstOrNull { it.isContextCheckpoint }
        val boundary = base.messageNodes.indexOfLast {
            it.currentMessage.isClearContextCheckpoint || it.currentMessage.id == active?.id
        }
        return if (boundary > base.messageNodes.indexOf(node)) "checkpoint" else "invalidated"
    }
    if (message.isContextCheckpoint && message.cliHistoryStatus == "stale") return "checkpoint"
    if (projectedMessages.none { it.id == message.id }) return "excluded"
    if (id in checkpointCutIds) return "checkpoint"
    if (id !in limitedIds) return "limit"
    if (freehandRetainedIds != null && id !in freehandRetainedIds) return "freehand"
    return "budget"
}

/** 收集被最新检查点截断（含位于最新检查点之前的旧消息及旧检查点）的消息 id 集合。 */
internal fun checkpointCoveredMessageIds(messages: List<UIMessage>): Set<String> {
    val lastCheckpoint = messages.indexOfLast { it.isContextCheckpoint }
    if (lastCheckpoint <= 0) return emptySet()
    return messages.subList(0, lastCheckpoint).mapTo(hashSetOf()) { it.id.toString() }
}
