package me.rerere.rikkihub.data.freehand

import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkihub.data.ai.tools.local.evaluateJavascript
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import kotlin.uuid.Uuid

/** 一次整理脚本的结果。[loaded] 表示它留下了待确认的修改。 */
class ContextEditOutcome(val output: String, val loaded: Boolean)

/**
 * 普通 API 主聊的工作稿：每次请求发送它，`manage_context` 修改它，聊天原文不动。
 *
 * 只属于创建它的那次主聊。子代理、专家和后台请求有自己的历史，不能经协程上下文拿到它。
 * 关闭工具后仍要创建，已有的工作稿才会继续使用。
 */
internal class ManagedContext(
    private val root: File,
    private val conversation: Conversation,
    assistant: Assistant,
    private val policy: ContextPolicy,
    /** 静默生成和协作修订的历史与主聊不同，只读取工作稿，不改动它。 */
    private val readOnly: Boolean = false,
    private val window: Int? = null,
    private val onProposed: () -> Unit = {},
    private val isCurrent: () -> Boolean = { true },
) {
    private val limit = assistant.contextMessageLimit
    private val assistantId = assistant.id
    private val follow = assistant.followContextEdits
    private var stored = storeFor(conversation)
    private var replyId: Uuid? = null

    private fun storeFor(conversation: Conversation) = FreehandTranscriptStore(root, "chat", conversation.id.toString(), "chat", freehandDigest(listOf(
        assistantId, limit, conversation.generation,
        conversation.currentMessages.lastOrNull { it.isContextCheckpoint }?.id, JsonInstant.encodeToString(policy),
    ).toString()))

    /** 生成循环用它确认或退回本次修改。只读时没有可确认的修改。 */
    val store get() = stored.takeUnless { readOnly }

    /** 用户在上下文构成里撤销或恢复。 */
    val editable get() = stored
    private var source: List<UIMessage>? = null
    private var path: List<UIMessage> = emptyList()
    private var outbound: List<UIMessage> = emptyList()
    private var tokens: Int? = null

    /** 上次请求之后的整理让上下文估算少了多少。接口报告的用量还是整理前的。 */
    var savedTokens = 0L
        private set

    /** 应用工作稿，先按助手的条数限制截取。 */
    suspend fun project(messages: List<UIMessage>): List<UIMessage> = withContext(Dispatchers.IO) {
        val history = messages.limitContext(limit)
        stored.project(history, readOnly, messages).also {
            source = history
            path = messages
            outbound = it
            savedTokens = 0
        }
    }

    /** 有没有适用于当前分支的工作稿。没有时不必整理出摘要。 */
    suspend fun hasWorkingCopy(messages: List<UIMessage>) = withContext(Dispatchers.IO) {
        stored.hasRevision(messages.limitContext(limit))
    }

    fun summary(messages: List<UIMessage>) = stored.summary(messages.limitContext(limit)).copy(
        retainedDisplay = follow && stored.hasRetainedDisplay(messages),
    )

    fun display(conversation: Conversation): ContextDisplay {
        if (!follow) return ContextDisplay()
        return stored.display(conversation.currentMessages, historyOf(conversation))
    }

    fun retainBeforeCheckpoint(before: Conversation, after: Conversation, checkpoint: Uuid) {
        val past = stored
        stored = storeFor(after)
        source = null
        outbound = emptyList()
        val cut = after.messageNodes.indexOfFirst { it.currentMessage.id == checkpoint }
        past.retainBeforeCheckpoint(before.currentMessages, historyOf(before), cut, checkpoint)
    }

    /** 切换版本、编辑或删除消息时，先从改动前的对话调用，再从改动后的对话调用 [adopt]。 */
    fun park() = stored.park(historyOf(conversation), policy.project(conversation).currentMessages)

    fun adopt() = stored.adopt(historyOf(conversation))

    private fun historyOf(conversation: Conversation) = policy.project(conversation).currentMessages.limitContext(limit)

    /** 每批工具开始前调用。审批后继续时这次运行还没有发过请求，要先取好基准。 */
    suspend fun beginBatch(messages: List<UIMessage>) {
        val last = messages.last()
        tokens = last.contextTokens()
        replyId = last.id
        if (source != null) return
        val prior = last.parts.indexOfLast { it is UIMessagePart.Tool && it.isExecuted }
        project(if (prior < 0) messages.dropLast(1) else messages.dropLast(1) + last.copy(parts = last.parts.take(prior + 1)))
    }

    /** 运行一段整理脚本。同批多次调用接着上一次有效的结果，整批只留一份待确认的修改。 */
    suspend fun edit(code: String): ContextEditOutcome {
        val history = source
        if (readOnly || history == null || !isCurrent()) return result("unavailable") { put("error", "Context editing is not available now.") }
        // 当前任务只认聊天里真实的用户消息。工作稿里排在最后的可能是模型自己写的笔记。
        val task = history.lastOrNull { it.isContextTask() }?.id
        val transcript = FreehandTranscript(outbound, task, history, stored.editOrigins(history, outbound))
        var edited: String? = null
        val output = JsonInstant.parseToJsonElement(evaluateJavascript(code, before = BEFORE, after = AFTER) {
            function("__contextLoad") { args ->
                when (args[0]) {
                    "messages" -> transcript.workingEntries.toString()
                    "original" -> transcript.referenceEntries.toString()
                    else -> buildJsonObject {
                        put("tokens", tokens?.let(::JsonPrimitive) ?: JsonNull)
                        put("window", window?.let(::JsonPrimitive) ?: JsonNull)
                    }.toString()
                }
            }
            function("__contextCommit") { args -> edited = args[0] as String }
        }).jsonObject
        val json = edited?.takeUnless { "error" in output } ?: return result("failed", output)
        val edit = try {
            transcript.parseMessages(json)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return result("rejected", output) { put("error", "messages has an invalid structure: ${e.message.orEmpty().take(300)}") }
        } ?: return result("unchanged", output)
        if (!isCurrent()) return result("unavailable") { put("error", "Context settings changed while the code was running.") }
        val onPath = path.mapTo(hashSetOf(replyId)) { it.id }
        val hasOtherVersions = conversation.messageNodes.any { node -> node.messages.any { it.id !in onPath } }
        withContext(Dispatchers.IO) { stored.propose(history, edit, replyId, path, hasOtherVersions) }
        onProposed()
        outbound = edit.messages
        savedTokens += edit.loaded.tokensBefore - edit.loaded.tokensAfter
        return result("loaded", output) {
            put("messages_before", edit.loaded.messagesBefore)
            put("messages_after", edit.loaded.messagesAfter)
            put("estimated_tokens_before", edit.loaded.tokensBefore)
            put("estimated_tokens_after", edit.loaded.tokensAfter)
        }
    }

    private fun result(
        status: String, output: JsonObject = JsonObject(emptyMap()), extra: JsonObjectBuilder.() -> Unit = {},
    ) = ContextEditOutcome(buildJsonObject {
        put("status", status)
        extra()
        output.forEach { (key, value) -> if (value !is JsonNull) put(key, value) }
    }.toString(), loaded = status == "loaded")

    private companion object {
        val BEFORE = """
            const contextLoad = globalThis.__contextLoad, contextCommit = globalThis.__contextCommit;
            delete globalThis.__contextLoad;
            delete globalThis.__contextCommit;
            const parse = JSON.parse;
            let original;
            globalThis.messages = parse(contextLoad('messages'));
            globalThis.usage = parse(contextLoad('usage'));
            Object.defineProperty(globalThis, 'original', { get: () => original || (original = parse(contextLoad('original'))) });
        """.trimIndent()
        const val AFTER = "contextCommit(stringify(globalThis.messages) ?? 'null');"
    }
}
