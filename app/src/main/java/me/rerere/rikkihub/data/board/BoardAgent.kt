package me.rerere.rikkihub.data.board

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.classifyProviderFinishReason
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageTag
import me.rerere.rikkihub.data.ai.tools.stripWorkerAssistant
import me.rerere.rikkihub.data.board.modules.BuiltinMapModule
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AcpPromptResult
import me.rerere.rikkihub.data.cli.isAgyErrorCandidate
import me.rerere.rikkihub.data.cli.hasVisibleAgyText
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import java.security.MessageDigest
import java.util.Base64
import kotlin.uuid.Uuid

private fun UIMessage.hasCompleteToolResults(): Boolean = parts.all { part ->
    when (part) {
        is UIMessagePart.Tool -> part.isExecuted && part.approvalState !is ToolApprovalState.Pending &&
            part.approvalState !is ToolApprovalState.Denied
        is UIMessagePart.ServerTool -> part.status == ServerToolStatus.COMPLETED
        else -> true
    }
}

internal fun completedApiTurn(
    end: GenerationChunk.GenerationEnd?,
    lastStep: GenerationChunk.StepFinished?,
    reply: UIMessage,
): Boolean {
    if (end?.reason != GenerationChunk.GenerationEnd.Reason.COMPLETED || lastStep == null || lastStep.pendingToolCount != 0 ||
        reply.role != MessageRole.ASSISTANT || reply.stopReason != null || !reply.hasCompleteToolResults()
    ) return false
    val reason = lastStep.finishReason?.trim()?.lowercase()
    if (classifyProviderFinishReason(reason) != null) return false
    return when (reason) {
        "stop", "completed", "end_turn", "stop_sequence" -> true
        null, "" -> reply.parts.asReversed().takeWhile { it !is UIMessagePart.Tool && it !is UIMessagePart.ServerTool }
            .any { it is UIMessagePart.Text && it.text.isNotBlank() }
        else -> false
    }
}

/** Evaluate the live transcript before AcpParts.finishTools adds display-only output. */
internal fun completedAgyTurn(result: AcpPromptResult, reply: UIMessage): Boolean {
    if (!result.hasExplicitStopReason || result.handoffUncertain) return false
    val ok = result.agyEnd?.let { it.kind == AcpPromptResult.AgyEnd.Kind.COMPLETE }
        ?: (result.stopReason == "end_turn")
    return ok && reply.hasCompleteAgyReply(result.agyEnd)
}

internal fun UIMessage.hasCompleteAgyReply(end: AcpPromptResult.AgyEnd? = null): Boolean =
    hasTerminalAgyReply(end) { AcpParts.status(it) == "completed" }

internal fun UIMessage.hasTerminalAgyReply(
    end: AcpPromptResult.AgyEnd? = null,
    accept: (UIMessagePart.Tool) -> Boolean,
): Boolean {
    if (stopReason != null || role != MessageRole.ASSISTANT || !hasCompleteToolResults()) return false
    val boundary = parts.indexOfLast { it is UIMessagePart.Tool && it.toolName != AcpParts.PLAN_TOOL || it is UIMessagePart.ServerTool }
    val tailText = parts.subList(boundary + 1, parts.size).filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
    if (end != null) {
        if (end.kind != AcpPromptResult.AgyEnd.Kind.COMPLETE) return false
        if (!end.verifiedQuote && tailText.isAgyErrorCandidate()) return false
    } else {
        val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        if (text.isAgyErrorCandidate() || tailText.isAgyErrorCandidate()) return false
    }
    val calls = getTools().filterNot { it.toolName == AcpParts.PLAN_TOOL }
    return (toText().hasVisibleAgyText() || calls.isNotEmpty()) && calls.all {
        !AcpParts.hasPlaceholderOutput(it) && accept(it)
    }
}

/**
 * The board worker's agent: a separate model with real tools, working on a [Draft] of the board. It runs on
 * its own context (the rules, the steward's task, the board and its earlier reports), not on the chat's request, so it
 * shares no cache with the chat. [run] uses an API model; [BoardWorker] runs the same draft's tools in the board process
 * for `agy` chats.
 */
class BoardAgent(private val generationLoop: GenerationLoop) {
    /**
     * The copy of the board the agent's [tools] work on. Every tool call is checked atomically under one monitor
     * against [working] (including `userLocked` protection and extension diagnostics); the caller commits [accepted]
     * as one revision.
     */
    class Draft(
        base: BoardSnapshot,
        blobs: Map<String, String>,
        private val catalog: BoardPresetCatalog = BoardPresetCatalog(),
        private val assetSizes: Map<String, Long> = emptyMap(),
        private val modules: List<BoardExtensionModule> = BoardModules.BUILTIN,
        private val boardId: String = "",
        private val previewRenderer: BoardSnapshotRenderer? = null,
        private val playerOnly: Boolean = false,
        private val authorized: suspend () -> Boolean = { true },
    ) : BoardDraftContext {
        private var working = base
        private val known = blobs.toMutableMap()
        private var player = if (playerOnly) BoardPlayerView(base, blobs) else null
        private val applied = mutableListOf<BoardOp>()
        private val staged = linkedMapOf<String, ByteArray>()
        private val rejectedWrites = mutableSetOf<String>()
        @Volatile private var revoked = false
        private var previewCallsUsed = 0
        private val registeredModuleIds: Set<String> = modules.mapTo(linkedSetOf()) { it.id }
        private val registeredComponentTypes: Set<String> = BoardCoreTypes.allDeclarative(modules)

        /** The accepted board ops across all tool calls in this run, in order. */
        val accepted: List<BoardOp> get() = synchronized(this) { applied.toList() }
        internal val canPublish: Boolean get() = synchronized(this) { !revoked && rejectedWrites.isEmpty() }

        override fun currentSnapshot(): BoardSnapshot = synchronized(this) { player?.snapshot ?: working }

        override fun readBlob(hash: String): String? = synchronized(this) { (player?.blobs ?: known)[hash] }

        internal fun currentBlobs(): Map<String, String> = synchronized(this) { (player?.blobs ?: known).toMap() }

        /**
         * The images [stageAsset] kept that the board still uses in its state or a panel (one replaced or deleted later
         * in the run is left out), for the caller to write into the board's asset folder before committing [accepted].
         */
        val stagedAssets: Map<String, ByteArray>
            get() = synchronized(this) {
                val used = buildString {
                    append(working.state)
                    append(working.theme)
                    working.panels.forEach { panel ->
                        append(known[panel.contentHash])
                        panel.dockHash?.let { append(known[it]) }
                    }
                }
                staged.filterKeys { "asset:$it" in used }
            }

        override fun availableAssets(): Set<String> = synchronized(this) { assetSizes.keys + staged.keys }

        override fun availableIcons(): Map<String, Set<String>> = catalog.availableIconIds

        override fun stageAsset(extension: String, bytes: ByteArray): String = synchronized(this) {
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            "img-${hash.take(16)}.$extension".also { staged[it] = bytes }
        }

        override fun commitToDraft(ops: List<BoardOp>, diagnostics: List<BoardDiagnostic>): DraftCommitResult {
            return when (val out = transact { _, _ -> TransactPlan(ops, Unit, diagnostics) }) {
                is TransactOutcome.Committed -> DraftCommitResult.Success(out.appliedCount, out.diagnostics)
                is TransactOutcome.Rejected -> DraftCommitResult.Failure(out.reason)
            }
        }

        override fun <T> transact(
            block: (snapshot: BoardSnapshot, readBlob: (String) -> String?) -> TransactPlan<T>,
        ): TransactOutcome<T> = synchronized(this) {
            val stagedBefore = staged.keys.toSet()
            try {
                val view = player
                val plan = block(view?.snapshot ?: working, (view?.blobs ?: known)::get)
                view?.checkTargets(plan.ops)
                val edit = verifyGuardsAndApply(working, known, plan.ops)
                val afterBlobs = if (edit.newBlobs.isEmpty()) known else known + edit.newBlobs
                val hasPanelMutation = plan.ops.any {
                    it is BoardOp.PanelRemove ||
                        it is BoardOp.PanelReplace ||
                        (it is BoardOp.PanelSet && (it.content != null || it.type != null || it.dock != null))
                }
                val cleanupOps = if (hasPanelMutation) {
                    BoardMap.appendOrphanUnitCleanupOps(working, edit.snapshot, known, afterBlobs)
                } else {
                    emptyList()
                }
                val finalEdit = if (cleanupOps.isNotEmpty()) {
                    edit.snapshot.apply(cleanupOps) { hash -> afterBlobs.getValue(hash) }
                } else {
                    edit
                }
                val finalNewBlobs = if (cleanupOps.isNotEmpty()) edit.newBlobs + finalEdit.newBlobs else edit.newBlobs
                if (view != null) {
                    val next = BoardPlayerView(finalEdit.snapshot, known + finalNewBlobs)
                    view.checkResult(next)
                    player = next
                }
                working = finalEdit.snapshot
                known.putAll(finalNewBlobs)
                applied += plan.ops
                applied += cleanupOps
                val allDiagnostics = if (playerOnly) emptyList() else buildList {
                    addAll(plan.diagnostics)
                    addAll(collectPostApplyDiagnostics(working, known, finalNewBlobs))
                }
                TransactOutcome.Committed(plan.value, plan.ops.size, allDiagnostics)
            } catch (e: BoardOpException) {
                staged.keys.retainAll(stagedBefore)
                TransactOutcome.Rejected(if (playerOnly) BoardPlayerView.UNAVAILABLE else e.message ?: "operation failed")
            }
        }

        private fun collectPostApplyDiagnostics(
            snapshot: BoardSnapshot,
            blobs: Map<String, String>,
            newBlobs: Map<String, String>,
        ): List<BoardDiagnostic> {
            val out = mutableListOf<BoardDiagnostic>()
            val ctx = BoardValidationContext(
                snapshot = snapshot,
                availableAssets = availableAssets(),
                availableIcons = availableIcons(),
                registeredComponentTypes = registeredComponentTypes,
            )
            // Validate newly added/updated component panel trees through extension modules
            if (newBlobs.isNotEmpty() && modules.isNotEmpty()) {
                for (panel in snapshot.panels) {
                    if (panel.type != BoardPanelType.COMPONENT) continue
                    val body = newBlobs[panel.contentHash] ?: continue
                    val parsed = runCatching { JsonInstant.parseToJsonElement(body) }.getOrNull() ?: continue
                    validateTree(parsed, ctx, out)
                }
            }
            // Watermark warnings (>= 75% of state or board byte budget)
            val stateBytes = JsonInstant.encodeToString(JsonObject.serializer(), snapshot.state).toByteArray().size
            if (stateBytes >= (BoardLimits.STATE_BYTES * 3) / 4) {
                out += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "STATE_WATERMARK",
                    message = "state 已用 ${stateBytes / 1024} KB / ${BoardLimits.STATE_BYTES / 1024} KB，请尽快清理过时条目。",
                )
            }
            val totalBytes = snapshot.panels.sumOf { p ->
                (blobs[p.contentHash]?.toByteArray()?.size ?: 0) + (p.dockHash?.let { blobs[it]?.toByteArray()?.size } ?: 0)
            } + stateBytes
            if (totalBytes >= (BoardLimits.BOARD_BYTES * 3) / 4) {
                out += BoardDiagnostic(
                    severity = BoardDiagnostic.Severity.WARNING,
                    code = "BOARD_WATERMARK",
                    message = "看板总大小 ${totalBytes / 1024} KB / ${BoardLimits.BOARD_BYTES / 1024} KB，请保持面板精简。",
                )
            }
            return out
        }

        private fun validateTree(el: JsonElement, ctx: BoardValidationContext, out: MutableList<BoardDiagnostic>) {
            when (el) {
                is JsonArray -> el.forEach { validateTree(it, ctx, out) }
                is JsonObject -> {
                    modules.forEach { mod -> out += mod.validateNode(el, ctx) }
                    el.values.forEach { validateTree(it, ctx, out) }
                }
                else -> Unit
            }
        }

        private val coreTools: List<Tool> = listOf(
            Tool(
                name = GET,
                description = if (playerOnly) "读取玩家可见的状态、关系和面板信息，包括本轮草稿。"
                    else "读取当前看板（包括本次运行中的改动）。默认返回精简摘要；传 scope 或 panelIds 可取完整内容。",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            putJsonObject("scope") {
                                put("type", "string")
                                put("description", "summary（默认）、state、entities、panels 或 full")
                            }
                            putJsonObject("panelIds") {
                                put("type", "array")
                                putJsonObject("items") { put("type", "string") }
                                put("description", if (playerOnly) "可选，要查看的面板编号列表" else "可选，要返回完整内容的面板编号列表")
                            }
                        },
                    )
                },
                execute = { args -> listOf(UIMessagePart.Text(readBoard(args))) },
            ),
            Tool(
                name = APPLY,
                description = "原子地应用一组底层看板操作（JSON 数组）。只要有一个操作失败，就全部不应用，并说明原因。",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            putJsonObject("ops") {
                                put("type", "array")
                                putJsonObject("items") { put("type", "object") }
                                put("description", "操作数组，例如 [{\"op\":\"state.merge\",\"value\":{\"hp\":80}}]")
                            }
                        },
                        required = listOf("ops"),
                    )
                },
                execute = { args -> listOf(UIMessagePart.Text(applyRaw(args))) },
            ),
        )

        val tools: List<Tool> = buildList<Tool> {
            addAll(coreTools)
            if (previewRenderer != null && !playerOnly) add(previewTool(previewRenderer))
            addAll(BoardAgentTools.build(this@Draft, catalog, registeredModuleIds, assetSizes, playerOnly))
            modules.forEach { mod ->
                if (!playerOnly || mod === BuiltinMapModule) addAll(mod.tools(this@Draft))
            }
        }.map { tool ->
            tool.copy(execute = { args ->
                val unavailable = listOf(UIMessagePart.Text(BoardPlayerView.UNAVAILABLE))
                try {
                    if (revoked || !authorized()) {
                        revoked = true
                        unavailable
                    } else {
                        val output = tool.execute(args)
                        val rejected = output.any { it is UIMessagePart.Text && it.text.startsWith("未应用") }
                        if (tool.name in WRITE_TOOLS) synchronized(this) {
                            if (rejected) rejectedWrites.add(tool.name) else rejectedWrites.remove(tool.name)
                        }
                        if (!authorized()) {
                            revoked = true
                            unavailable
                        } else if (!playerOnly) output
                        else output.map { part ->
                            if (part !is UIMessagePart.Text || BoardPlayerView.containsPrivateMedia(part.text) ||
                                part.text.startsWith("未应用") || part.text.startsWith("查询失败")
                            ) UIMessagePart.Text(BoardPlayerView.UNAVAILABLE) else part
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (tool.name in WRITE_TOOLS) synchronized(this) { rejectedWrites.add(tool.name) }
                    if (!playerOnly) throw e
                    unavailable
                }
            })
        }

        private fun previewTool(renderer: BoardSnapshotRenderer) = Tool(
            name = PREVIEW_SNAPSHOT,
            description = "截取当前草稿的玩家视角缩略图，用于视觉自检（检查文字截断、排版拥挤或重叠）。每轮最多调用 $MAX_PREVIEW_CALLS 次。",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("mode") {
                            put("type", "string")
                            put("description", "可选：focus（默认）、dock 或 tray")
                        }
                        putJsonObject("panelIds") {
                            put("type", "array")
                            putJsonObject("items") { put("type", "string") }
                            put("description", "可选：仅聚焦预览指定面板编号列表")
                        }
                    },
                )
            },
            execute = { args -> capturePreview(renderer, args) },
        )

        private class PreviewCaptureSnapshot(
            val used: Int,
            val snapshot: BoardSnapshot,
            val blobs: Map<String, String>,
            val stagedAssets: Map<String, ByteArray>,
        )

        private suspend fun capturePreview(renderer: BoardSnapshotRenderer, args: JsonElement): List<UIMessagePart> {
            val obj = args as? JsonObject ?: JsonObject(emptyMap())
            val mode = (obj["mode"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                ?.takeIf { it == "focus" || it == "dock" || it == "tray" }
                ?: "focus"
            val panelIds = (obj["panelIds"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                ?.takeIf { it.isNotEmpty() }

            // P1-2: Claim quota and copy draft state atomically under lock, then release before offscreen rendering.
            val captured = synchronized(this) {
                if (previewCallsUsed >= MAX_PREVIEW_CALLS) return@synchronized null
                previewCallsUsed++
                val snap = working
                val referencedBlobs = linkedMapOf<String, String>()
                snap.panels.forEach { panel ->
                    known[panel.contentHash]?.let { referencedBlobs[panel.contentHash] = it }
                    panel.dockHash?.let { dh -> known[dh]?.let { referencedBlobs[dh] = it } }
                }
                PreviewCaptureSnapshot(
                    used = previewCallsUsed,
                    snapshot = snap,
                    blobs = referencedBlobs,
                    stagedAssets = staged.toMap(),
                )
            } ?: return listOf(
                UIMessagePart.Text("本轮视觉自检次数已达上限（$MAX_PREVIEW_CALLS 次），请直接完成调整。")
            )

            // P0-1: Always render player projection (revealHidden = false) before sending pixels to remote models.
            val res = renderer.renderDraftThumbnail(
                BoardSnapshotCaptureRequest(
                    boardId = boardId,
                    snapshot = captured.snapshot,
                    blobs = captured.blobs,
                    stagedAssets = captured.stagedAssets,
                    mode = mode,
                    panelIds = panelIds,
                    revealHidden = false,
                )
            ) ?: return listOf(
                UIMessagePart.Text("草稿预览截图失败（离屏渲染不可用或超时），请直接根据数据完成调整。")
            )

            val b64 = Base64.getEncoder().encodeToString(res.jpegBytes)
            val truncSuffix = if (res.truncated) "，仅展示顶部区域" else ""
            return listOf(
                UIMessagePart.Text("已截取玩家视角草稿预览图（${res.widthPx}×${res.heightPx}${truncSuffix}，第 ${captured.used}/$MAX_PREVIEW_CALLS 次）。请检查文字是否截断、排版是否拥挤或重叠。"),
                UIMessagePart.Image("data:image/jpeg;base64,$b64"),
            )
        }

        private fun readBoard(args: JsonElement): String = synchronized(this) {
            val working = player?.snapshot ?: this.working
            // Fusion uses the panel catalogue, never the original HTML, script or component source.
            val known = if (playerOnly) emptyMap() else this.known
            val obj = args as? JsonObject ?: JsonObject(emptyMap())
            val requestedPanelIds = (obj["panelIds"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .orEmpty()
            if (requestedPanelIds.isNotEmpty()) {
                return@synchronized BoardPrompt.describePanels(working, known, requestedPanelIds)
            }
            when ((obj["scope"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()) {
                "full" -> BoardPrompt.describe(working, known)
                "panels" -> BoardPrompt.describePanels(working, known, working.panels.map { it.id })
                "state" -> "<state>${JsonInstant.encodeToString(JsonObject.serializer(), working.state)}</state>"
                "entities" -> {
                    val entities = working.state["_entities"] as? JsonObject ?: JsonObject(emptyMap())
                    val relations = working.state["_relations"] as? JsonArray ?: JsonArray(emptyList())
                    buildString {
                        appendLine("<entities>${JsonInstant.encodeToString(JsonObject.serializer(), entities)}</entities>")
                        append("<relations>${JsonInstant.encodeToString(JsonArray.serializer(), relations)}</relations>")
                    }
                }
                else -> BoardPrompt.describeSummary(working, known)
            }
        }

        private fun applyRaw(args: JsonElement): String {
            val ops = try {
                BoardOp.parseList(args.jsonObject["ops"] as? JsonArray ?: throw BoardOpException("ops 必须是数组"))
            } catch (e: Exception) {
                return "未应用：${e.message}"
            }
            return when (val result = commitToDraft(ops)) {
                is DraftCommitResult.Failure -> "未应用：${result.reason}"
                is DraftCommitResult.Success -> BoardAgentTools.formatDiagnostics(
                    "已应用 ${result.appliedCount} 个操作。",
                    result.diagnostics,
                )
            }
        }
    }

    /**
     * Runs the agent on [model] with the draft's [tools]. [requestId] is the run's
     * own request identity; usage is booked to [conversationId].
     */
    suspend fun run(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        conversationId: Uuid,
        requestId: Uuid,
        system: String,
        prompt: String,
        tools: List<Tool>,
    ): List<UIMessage> {
        val worker = stripWorkerAssistant(assistant).copy(
            promptPreset = AssistantPresets.withSystemPrompt(system),
            chatModelId = model.id,
            workspaceId = null,
            extraWorkspaceIds = emptyList(),
            tavernMode = false,
            reasoningLevel = ReasoningLevel.AUTO,
            streamOutput = true,
            contextMessageLimit = 0,
        )
        val work = currentCoroutineContext()[WorkRun]?.takeIf { it.task.role == "board" }
        val initialMessages = listOf(UIMessage.user(prompt)).let { base ->
            if (work?.resuming == true) work.withResults(base) else base
        }
        var transcript = emptyList<UIMessage>()
        var lastStep: GenerationChunk.StepFinished? = null
        var end: GenerationChunk.GenerationEnd? = null
        generationLoop.generateTextObserved(
            settings = settings,
            model = model,
            messages = initialMessages,
            assistant = worker,
            memories = emptyList(),
            tools = tools,
            maxSteps = MAX_STEPS,
            processingStatus = MutableStateFlow(null),
            conversationId = requestId,
            usageTag = UsageTag(UsageSource.BOARD, assistant.id, conversationId),
        ).collect { chunk ->
            when (chunk) {
                is GenerationChunk.Messages -> transcript = chunk.messages
                is GenerationChunk.StepFinished -> lastStep = chunk
                is GenerationChunk.GenerationEnd -> end = chunk
                is GenerationChunk.ToolBatchCompleted -> chunk.decision.complete(null)
            }
        }
        check(transcript.lastOrNull()?.let { completedApiTurn(end, lastStep, it) } == true) {
            "模型未正常完成本轮维护，改动未提交"
        }
        return transcript.drop(initialMessages.size)
    }

    companion object {
        const val GET = "board_get"
        const val APPLY = "board_apply"
        const val PREVIEW_SNAPSHOT = "board_preview_snapshot"
        private const val MAX_PREVIEW_CALLS = 2
        private const val MAX_STEPS = 12
        private val WRITE_TOOLS = setOf(
            APPLY, BoardAgentTools.PRESET_APPLY, BoardAgentTools.ENTITY_UPSERT, BoardAgentTools.RELATION_UPSERT,
            BoardAgentTools.DOCK_CONFIGURE, BuiltinMapModule.CANVAS, BuiltinMapModule.UNITS,
        )

        internal fun checkUserLockedGuards(snapshot: BoardSnapshot, ops: List<BoardOp>) {
            val lockedIds = snapshot.panels.filter { it.userLocked }.map { it.id }.toSet()
            val lockedBackgroundId = snapshot.panels.firstOrNull { it.userLocked && it.background }?.id
            for (op in ops) {
                when (op) {
                    is BoardOp.PanelSet -> {
                        if (op.id in lockedIds) {
                            throw BoardOpException("面板 \"${op.id}\" 已被用户锁定（userLocked=true）；不要改它的结构，改为更新 state")
                        }
                        if (op.background == true && lockedBackgroundId != null && op.id != lockedBackgroundId) {
                            throw BoardOpException("不能设为背景：面板 \"$lockedBackgroundId\" 已被用户锁定")
                        }
                    }
                    is BoardOp.PanelReplace -> {
                        if (op.id in lockedIds) {
                            throw BoardOpException("面板 \"${op.id}\" 已被用户锁定（userLocked=true）；不要改它的结构")
                        }
                    }
                    is BoardOp.PanelRemove -> {
                        if (op.id in lockedIds) {
                            throw BoardOpException("面板 \"${op.id}\" 已被用户锁定（userLocked=true），不能删除")
                        }
                    }
                    is BoardOp.PanelMove -> {
                        if (op.id in lockedIds) {
                            throw BoardOpException("面板 \"${op.id}\" 已被用户锁定（userLocked=true），不能移动")
                        }
                    }
                    is BoardOp.PanelAdd -> {
                        if (op.background && lockedBackgroundId != null && op.id != lockedBackgroundId) {
                            throw BoardOpException("不能添加背景面板：面板 \"$lockedBackgroundId\" 已被用户锁定")
                        }
                    }
                    else -> Unit
                }
            }
        }

        /**
         * Shared atomic guard check used by both [Draft.transact] and [BoardWorker] stale-base commit
         * verification (Rulings 10-5, 10-6). Throws [BoardOpException] before any state mutates.
         */
        internal fun verifyGuardsAndApply(
            snapshot: BoardSnapshot,
            blobs: Map<String, String>,
            ops: List<BoardOp>,
        ): BoardEdit {
            checkUserLockedGuards(snapshot, ops)
            val edit = snapshot.apply(ops) { hash -> blobs.getValue(hash) }
            val afterBlobs = if (edit.newBlobs.isEmpty()) blobs else blobs + edit.newBlobs
            BoardMap.verifyTerrainLocksPreserved(snapshot, edit.snapshot, blobs, afterBlobs, ops)
            return edit
        }

    }
}
