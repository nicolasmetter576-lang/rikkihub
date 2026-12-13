package me.rerere.rikkihub.data.ai.transformers

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import kotlin.uuid.Uuid

class TransformerContext(
    val context: Context,
    val model: Model,
    val assistant: Assistant,
    val settings: Settings,
    val processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    val workspaceCwd: String? = null,
    val harnessMinimalWorkspace: Boolean = false,
    val exposeUpload: Boolean = true,
    /**
     * 本次请求的工作区能力快照：真实启用工具 stableId→wireName、挂载目标、
     * policyEpoch/viewFingerprint。由装配方（ChatToolFactory/GenerationLoop）填入；
     * 约定：assistant 绑定工作区且实体存在时非 null，shell 未 READY 时
     * availableToolNames 为空表（提示明确 unavailable，不回退旧固定清单）。
     * null = 旧调用方未提供快照 → transformer 走旧 DB/固定清单行为。
     */
    val workspaceCapabilities: WorkspaceRequestCapabilities? = null,
    /** 本回合的酒馆准备结果（正则脚本表与宏环境，含角色自带的脚本和角色名）；没有回合的调用方为 null。 */
    val turn: me.rerere.rikkihub.data.ai.tavern.PreparedTurn? = null,
    /** 这一步之前的会话消息；只有 [OutputMessageTransformer.onGenerationFinish] 能拿到。 */
    val history: List<UIMessage> = emptyList(),
    val visualPass: VisualPass = VisualPass.FINAL,
    /** Explicit working-directory confinement flag for legacy (`workspaceCapabilities == null`) callers; null = unknown. */
    val workspaceCwdScoped: Boolean? = null,
)

/** [OutputMessageTransformer.visualTransform] 这一次求值的用途。 */
enum class VisualPass {
    /** 步末与中断结算：权威求值，副作用（宏写变量）生效。 */
    FINAL,

    /** 流式增量预览：副作用隔离，转换器可以节流、在窗口内复用上一帧的结果。 */
    PREVIEW,

    /** 预览的定稿帧（出错、等重试、上游停顿）：副作用隔离但不节流，结果对应当前全文。 */
    SETTLED_PREVIEW,
}

interface MessageTransformer {
    /**
     * 消息转换器，用于对消息进行转换
     *
     * 对于输入消息，消息会转换被提供给API模块
     *
     * 对于输出消息，会对消息输出chunk进行转换
     */
    suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages
    }
}

interface InputMessageTransformer : MessageTransformer

/**
 * 在酒馆组装之前运行的输入转换器：处理的是聊天消息本身（比如在用户消息前插时间提醒），
 * 此时还没有系统块和注入。其余输入转换器在组装之后处理完整的请求消息。
 */
interface PreAssemblyTransformer : InputMessageTransformer

interface OutputMessageTransformer : MessageTransformer {
    /**
     * 一个视觉的转换，例如转换think tag为reasoning parts
     * 但是不实际转换消息，因为流式输出需要处理消息delta chunk
     * 不能还没结束生成就transform，因此提供一个visualTransform
     */
    suspend fun visualTransform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages
    }

    /**
     * 消息生成完成后调用
     */
    suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages
    }
}

suspend fun List<UIMessage>.transforms(
    transformers: List<MessageTransformer>,
    context: Context,
    model: Model,
    assistant: Assistant,
    settings: Settings,
    processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    workspaceCwd: String? = null,
    harnessMinimalWorkspace: Boolean = false,
    exposeUpload: Boolean = true,
    workspaceCapabilities: WorkspaceRequestCapabilities? = null,
    turn: me.rerere.rikkihub.data.ai.tavern.PreparedTurn? = null,
): List<UIMessage> {
    val ctx = TransformerContext(
        context = context,
        model = model,
        assistant = assistant,
        settings = settings,
        processingStatus = processingStatus,
        workspaceCwd = workspaceCwd,
        harnessMinimalWorkspace = harnessMinimalWorkspace,
        exposeUpload = exposeUpload,
        workspaceCapabilities = workspaceCapabilities,
        turn = turn,
    )
    return transformers.fold(this) { acc, transformer ->
        transformer.transform(ctx, acc)
    }
}

suspend fun List<UIMessage>.visualTransforms(
    transformers: List<MessageTransformer>,
    context: Context,
    model: Model,
    assistant: Assistant,
    settings: Settings,
    turn: me.rerere.rikkihub.data.ai.tavern.PreparedTurn? = null,
    visualPass: VisualPass = VisualPass.FINAL,
): List<UIMessage> {
    val ctx = TransformerContext(
        context = context,
        model = model,
        assistant = assistant,
        settings = settings,
        turn = turn,
        visualPass = visualPass,
    )
    return transformers.fold(this) { acc, transformer ->
        if (transformer is OutputMessageTransformer) {
            transformer.visualTransform(ctx, acc)
        } else {
            acc
        }
    }
}

suspend fun List<UIMessage>.onGenerationFinish(
    transformers: List<MessageTransformer>,
    context: Context,
    model: Model,
    assistant: Assistant,
    settings: Settings,
    turn: me.rerere.rikkihub.data.ai.tavern.PreparedTurn? = null,
    history: List<UIMessage> = emptyList(),
): List<UIMessage> {
    val ctx = TransformerContext(context, model, assistant, settings, turn = turn, history = history)
    return transformers.fold(this) { acc, transformer ->
        if (transformer is OutputMessageTransformer) {
            transformer.onGenerationFinish(ctx, acc)
        } else {
            acc
        }
    }
}

/**
 * Records frozen into a user message when it is sent (dice results, the board state) live under their own key in the
 * metadata of the message's first text, image or document part, so later requests reuse them unchanged.
 */
internal fun List<UIMessagePart>.messageRecord(key: String): JsonElement? = firstNotNullOfOrNull { it.metadata?.get(key) }

/** Puts [record] under [key] on the first part that can carry metadata (dropping old copies); without one only drops them. */
internal fun List<UIMessagePart>.withMessageRecord(key: String, record: JsonElement): List<UIMessagePart> {
    val stripped = withoutMessageRecord(key)
    val index = stripped.indexOfFirst { it is UIMessagePart.Text || it is UIMessagePart.Image || it is UIMessagePart.Document }
    if (index < 0) return stripped
    val part = stripped[index]
    val metadata = JsonObject((part.metadata ?: JsonObject(emptyMap())) + (key to record))
    return stripped.toMutableList().apply { this[index] = part.withMetadata(metadata) }
}

internal fun List<UIMessagePart>.withoutMessageRecord(key: String): List<UIMessagePart> {
    if (none { it.metadata?.containsKey(key) == true }) return this
    return map { part ->
        val metadata = part.metadata ?: return@map part
        if (!metadata.containsKey(key)) part
        else part.withMetadata(JsonObject(metadata - key).takeIf { it.isNotEmpty() })
    }
}

private fun UIMessagePart.withMetadata(metadata: JsonObject?): UIMessagePart = when (this) {
    is UIMessagePart.Text -> copy(metadata = metadata)
    is UIMessagePart.Image -> copy(metadata = metadata)
    is UIMessagePart.Document -> copy(metadata = metadata)
    is UIMessagePart.Video -> copy(metadata = metadata)
    is UIMessagePart.Audio -> copy(metadata = metadata)
    else -> this
}

/**
 * Merges [prefix] into the first text part and [suffix] into the last one, so a message with one text part keeps one
 * (some gateways only accept a string `content`); adds separate text parts only when there is no text at all.
 */
internal fun List<UIMessagePart>.withTextAround(prefix: String?, suffix: String?): List<UIMessagePart> {
    val first = indexOfFirst { it is UIMessagePart.Text }
    if (first < 0) return listOfNotNull(prefix?.let { UIMessagePart.Text(it) }) + this + listOfNotNull(suffix?.let { UIMessagePart.Text(it) })
    val last = indexOfLast { it is UIMessagePart.Text }
    return mapIndexed { index, part ->
        if (part !is UIMessagePart.Text || (index != first && index != last)) return@mapIndexed part
        val before = if (index == first) prefix.orEmpty() else ""
        val after = if (index == last) suffix.orEmpty() else ""
        part.copy(text = before + part.text + after)
    }
}
