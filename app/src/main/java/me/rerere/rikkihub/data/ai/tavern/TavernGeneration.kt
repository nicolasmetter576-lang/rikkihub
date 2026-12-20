package me.rerere.rikkihub.data.ai.tavern

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.rikkihub.service.ContextPreview
import me.rerere.ai.core.Tool
import me.rerere.ai.core.TokenUsage
import me.rerere.tavern.worldinfo.WorldInfoCodec
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.tavern.core.GenerationType
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

internal class TavernGeneration(
    private val page: TavernScriptPage,
    private val input: TavernScriptInput,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TavernGeneration>

    internal class WebVisit(val id: Uuid) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<WebVisit>
    }

    private val token = Uuid.random().toString()
    private var lastRequest: JsonArray? = null
    private var preparedStep = -1
    private var processed: JsonObject? = null
    private var offered = emptyMap<String, JsonObject>()

    private var streamed = ""
    private var modelId = ""
    private var step = 0
    private var scriptChanges: ContextPreview.ScriptChanges? = null

    private fun changes(before: List<UIMessage>, sent: List<UIMessage>): ContextPreview.ScriptChanges? {
        val original = before.associateBy { it.id }
        val delivered = sent.associateBy { it.id }
        val added = sent.count { it.id !in original }
        val removed = before.count { it.id !in delivered }
        val modified = before.mapNotNull { row ->
            val next = delivered[row.id] ?: return@mapNotNull null
            row.id.takeIf { row.role != next.role || row.textForScript() != next.textForScript() }
        }.toSet()
        if (added == 0 && removed == 0 && modified.isEmpty()) return null
        val history = input.conversation.messageNodes.mapIndexedNotNull { index, node ->
            val id = node.currentMessage.id
            val from = original[id] ?: return@mapIndexedNotNull null
            if (id !in modified && id in delivered) return@mapIndexedNotNull null
            ContextPreview.HistoryEdit(index + 1, from.textForScript().length, delivered[id]?.textForScript()?.length)
        }
        return ContextPreview.ScriptChanges(added, removed, modified.size, history)
    }

    suspend fun stream(reply: UIMessage) {
        if (!input.assistant.streamOutput || reply.role != MessageRole.ASSISTANT) return
        val text = reply.textForScript()
        if (text == streamed) return
        streamed = text
        page.call("stream", JsonPrimitive(text))
    }

    suspend fun start(
        history: List<UIMessage>,
        type: GenerationType,
        model: Model,
        resuming: Boolean,
        turn: PreparedTurn,
    ) {
        modelId = model.modelId
        page.call("start", buildJsonObject {
            put("token",token)
            put("resuming",resuming)
            put("activated", buildJsonArray {
                for (activation in turn.activations) {
                    val book = input.books.firstOrNull { it.id.toString() == activation.bookId }
                    val entry = book?.entries?.firstOrNull { it.uid == activation.entry.uid && it.scriptBinding == null }
                        ?: continue
                    add(JsonObject(WorldInfoCodec.encodeEntry(entry) + buildJsonObject {
                        put("world", activation.bookName)
                        put("content", activation.entry.content)
                        put("hash", activation.entry.hash)
                    }))
                }
            })
            put("chat",input.chat(history))
            put("model",model.modelId)
            put("type",type.wire)
            put("sent",type == GenerationType.NORMAL && history.lastOrNull()?.role == MessageRole.USER)
            put("canUseTools",ModelAbility.TOOL in model.abilities)
            for ((key, value) in input.variables()) put(key, value)
        })
    }

    data class Request(val messages: List<UIMessage>, val params: TextGenerationParams)

    suspend fun prepare(messages: List<UIMessage>, params: TextGenerationParams): Request {
        val request = buildJsonObject {
            put("messages",JsonArray(messages.mapIndexed { index, message ->
                buildJsonObject {
                    put("_index",index)
                    if (!message.isSynthetic) put("_source", message.id.toString())
                    put("role",message.role.name.lowercase())
                    val multiple = message.parts.size > 1 && message.parts.any { it is UIMessagePart.Text }
                    if (multiple) {
                        put("content",JsonArray(message.parts.mapIndexed { n, part ->
                            buildJsonObject {
                                put("_part",n)
                                if (part is UIMessagePart.Text) {
                                    put("type","text")
                                    put("text",part.text)
                                } else {
                                    put("type",when (part) {
                                        is UIMessagePart.Image -> "image_url"
                                        is UIMessagePart.Audio -> "input_audio"
                                        is UIMessagePart.Video -> "video_url"
                                        else -> "attachment"
                                    })
                                }
                            }
                        }))
                    } else put("content",message.textForScript())
                    val tools=message.parts.filterIsInstance<UIMessagePart.Tool>()
                    if (tools.isNotEmpty()) put("tool_calls",JsonArray(tools.map {
                        buildJsonObject { put("id",it.toolCallId) }
                    }))
                }
            }))
            put("tools",JsonArray(params.tools.map { tool ->
                buildJsonObject {
                    put("type","function")
                    put("function",buildJsonObject {
                        put("name",tool.name)
                        put("description",tool.description)
                    })
                }
            }))
            put("stream",input.assistant.streamOutput)
            params.temperature?.let { put("temperature",it) }
            params.topP?.let { put("top_p",it) }
            params.maxTokens?.let { put("max_tokens",it) }
        }
        // The provider may rebuild an identical request after a transport failure.
        // Reuse its script output but splice it into the current native parts.
        val content = request.getValue("messages").jsonArray
        val retry = preparedStep == step && content == lastRequest
        val output = if (retry) checkNotNull(processed) else {
            page.call("prepare",request).jsonObject.also {
                if (it["cancelled"] == JsonPrimitive(true)) throw CancellationException("Cancelled before sending")
                lastRequest = content
                preparedStep = step
                processed = it
            }
        }
        val rows = output.getValue("messages").jsonArray.map { it.jsonObject }
        val edited = projectScriptMessages(messages,rows)
        if (!retry) scriptChanges = changes(messages, edited)
        val names=params.tools.mapTo(HashSet()) { it.name }
        val offeredTools = output.getValue("tools").jsonArray
        val available = if (retry && offeredTools.isNotEmpty()) page.call("availableTools", offeredTools).jsonArray else offeredTools
        offered = if (ModelAbility.TOOL in params.model.abilities) available
            .map { it.jsonObject }.associateBy { it.getValue("name").jsonPrimitive.content }.filterKeys { it !in names }
        else emptyMap()
        val functions = offered.map { (name, spec) ->
            val schema = spec["parameters"] as? JsonObject
            Tool(name=name,description=spec["description"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                parameters={ InputSchema.Obj(
                    properties = schema?.get("properties") as? JsonObject ?: JsonObject(emptyMap()),
                    required = (schema?.get("required") as? JsonArray)?.map { it.jsonPrimitive.content },
                    additionalProperties = (schema?.get("additionalProperties") as? JsonPrimitive)?.booleanOrNull,
                ) },
                execute = { args ->
                    val result = invokeTool(Uuid.random(), name, spec, args)
                    listOf(UIMessagePart.Text(result["text"]?.jsonPrimitive?.contentOrNull ?: result["result"]?.toString().orEmpty()))
                })
        }
        val choice = output["choice"]?.takeIf {
            val target = ((it as? JsonObject)?.get("function") as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
            it !is JsonNull && functions.isNotEmpty() && (target == null || target in offered)
        }
        return Request(edited,params.copy(
            tools=params.tools+functions,
            temperature=output["temperature"]?.jsonPrimitive?.floatOrNull ?: params.temperature,
            topP=output["top_p"]?.jsonPrimitive?.floatOrNull ?: params.topP,
            maxTokens=output["max_tokens"]?.jsonPrimitive?.intOrNull ?: params.maxTokens,
            customBody=if (choice == null || params.customBody.any { it.key=="tool_choice" }) params.customBody
                else params.customBody + CustomBody("tool_choice",choice),
        ))
    }

    private suspend fun invokeTool(replyId: Uuid, name: String, spec: JsonObject, args: JsonElement): JsonObject =
        page.call("execute", buildJsonObject {
            put("id", replyId.toString())
            put("name", name)
            put("binding", spec.getValue("binding"))
            put("args", args)
        }).jsonObject

    suspend fun handleFunctions(reply: UIMessage, from: Int): UIMessage {
        if (offered.isEmpty()) return reply
        val parts = reply.parts.mapIndexed { index, part ->
            if (index < from || part !is UIMessagePart.Tool || part.isExecuted) return@mapIndexed part
            val definition = offered[part.toolName] ?: return@mapIndexed part
            val args = runCatching { Json.parseToJsonElement(part.input) }.getOrNull() ?: return@mapIndexed part
            val result = try {
                invokeTool(reply.id, part.toolName, definition, args)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                page.problem.value = error.message
                return@mapIndexed part.copy(output=listOf(UIMessagePart.Text(error.message.orEmpty())))
            }
            val text=result["text"]?.jsonPrimitive?.contentOrNull
            if (text != null) UIMessagePart.Text(text)
            else part.copy(output=listOf(UIMessagePart.Text(result["result"]?.toString().orEmpty())))
        }
        return reply.copy(parts=parts)
    }

    suspend fun reportResponse(reply: UIMessage, usage: TokenUsage?, finishReason: String?) {
        val response = buildJsonObject {
            put("serial", "$token-${++step}")
            put("model", modelId)
            put("id", reply.id.toString())
            put("text", reply.textForScript())
            put("stream", input.assistant.streamOutput)
            put("reason", finishReason)
            usage?.let {
                put("usage", buildJsonObject {
                    put("prompt_tokens", it.promptTokens)
                    put("completion_tokens", it.completionTokens)
                    put("total_tokens", it.totalTokens)
                    if (it.reportedCacheRead != null || it.reportedCacheWrite != null) {
                        put("prompt_tokens_details", buildJsonObject {
                            it.reportedCacheRead?.let { count -> put("cached_tokens", count) }
                            it.reportedCacheWrite?.let { count -> put("cache_write_tokens", count) }
                        })
                    }
                })
            }
        }
        page.lastScriptChanges = scriptChanges
        page.lastUsage.value = JsonObject(response - "text")
        page.call("response", response)
    }

    suspend fun finish(reply: UIMessage): UIMessage {
        val node = input.conversation.messageNodes.find { it.messages.any { msg -> msg.id==reply.id } }
        val row = if (node == null) input.row(reply) else input.row(reply,
            node.messages.map { if (it.id == reply.id) reply else it },node.messages.indexOfFirst { it.id==reply.id },node.id)
        val result=page.call("finish",buildJsonObject {
            put("row",row)
            put("stream",input.assistant.streamOutput)
        }).jsonObject
        return reply.withScriptText(result["text"]?.jsonPrimitive?.contentOrNull ?: reply.textForScript())
    }

    fun stop() = page.signal("stop")
}

internal fun projectScriptMessages(original: List<UIMessage>, rows: List<JsonObject>): List<UIMessage> {
    val seen = mutableSetOf<Int>()
    val sources = rows.map { row ->
        (row["_index"] as? JsonPrimitive)?.intOrNull?.takeIf { it in original.indices && seen.add(it) }
    }.toMutableList()
    val text = rows.map { row ->
        when (val content = row["content"]) {
            is JsonArray -> content.mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }.joinToString("\n")
            is JsonPrimitive -> content.contentOrNull.orEmpty()
            else -> ""
        }
    }
    // Some extensions rebuild the entire array, losing the private position marker.
    // Prefer unchanged messages as anchors before matching edited rows within each gap.
    val remaining = original.indices.filterNot(seen::contains).groupBy {
        original[it].role.name.lowercase() to original[it].textForScript()
    }.mapValues { ArrayDeque(it.value) }
    for (i in rows.indices) {
        if (sources[i] != null || "_index" in rows[i]) continue
        val role = (rows[i]["role"] as? JsonPrimitive)?.contentOrNull
        val match = remaining[role to text[i]]?.removeFirstOrNull() ?: continue
        sources[i] = match
        seen += match
    }
    for (role in MessageRole.entries) {
        val source = original.indices.singleOrNull { it !in seen && original[it].role == role } ?: continue
        val target = rows.indices.singleOrNull { sources[it]==null && "_index" !in rows[it] &&
            rows[it]["role"]==JsonPrimitive(role.name.lowercase()) } ?: continue
        if (original[source].parts.any { it !is UIMessagePart.Text }) {
            val fragments = original[source].parts.filterIsInstance<UIMessagePart.Text>()
            if (fragments.none { it.text.isNotBlank() && it.text in text[target] }) continue
        }
        sources[target]=source
        seen+=source
    }
    var left = -1
    var rowStart = 0
    for (boundary in 0..rows.size) {
        val right = if (boundary == rows.size) original.size else sources[boundary] ?: continue
        if (boundary > rowStart && right > left) {
            val gap = (left+1 until right).filterNot(seen::contains)
            if (gap.size == boundary - rowStart) {
                for ((offset,index) in gap.withIndex()) {
                    val at = rowStart+offset
                    if ("_index" !in rows[at] && rows[at]["role"] == JsonPrimitive(original[index].role.name.lowercase())) {
                        sources[at] = index
                        seen += index
                    }
                }
            }
        }
        left = right
        rowStart = boundary + 1
    }

    val projected = ArrayList<UIMessage>(rows.size)
    for ((i,row) in rows.withIndex()) {
        val index = sources[i]
        val old = index?.let(original::get)
        val role = when ((row["role"] as? JsonPrimitive)?.contentOrNull) {
            "assistant" -> MessageRole.ASSISTANT
            "user" -> MessageRole.USER
            "system" -> MessageRole.SYSTEM
            else -> old?.role ?: MessageRole.SYSTEM
        }
        if (old == null) {
            if (text[i].isNotEmpty()) projected += UIMessage(role=role,parts=listOf(UIMessagePart.Text(text[i])),isSynthetic=true)
            continue
        }
        val segments = row["content"] as? JsonArray
        val edits = segments?.mapNotNull { item ->
            val node = item as? JsonObject ?: return@mapNotNull null
            val content = (node["text"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            (node["_part"] as? JsonPrimitive)?.intOrNull to content
        }.orEmpty()
        val changed = if (edits.isNotEmpty() && edits.all { old.parts.getOrNull(it.first ?: -1) is UIMessagePart.Text }) {
            val byPart = edits.groupBy({it.first}, {it.second})
            old.copy(parts=old.parts.mapIndexed { n, part ->
                if (part is UIMessagePart.Text) part.copy(text=byPart[n]?.joinToString("").orEmpty()) else part
            })
        } else old.withScriptText(text[i])
        projected += if (role != old.role && old.parts.all { it is UIMessagePart.Text }) changed.copy(role=role) else changed
    }
    return projected
}

internal fun UIMessage.withScriptText(value: String): UIMessage {
    val old = textForScript()
    if (old == value) return this
    val segments = parts.filterIsInstance<UIMessagePart.Text>()
    if (segments.isEmpty()) return copy(parts=parts+UIMessagePart.Text(value))
    val prefix = old.commonPrefixWith(value).length
    val suffix = old.substring(prefix).commonSuffixWith(value.substring(prefix)).length
    val delta = value.length - old.length
    var offset = 0
    var start = 0
    var n = 0
    return copy(parts=parts.map { part ->
        if (part !is UIMessagePart.Text) return@map part
        offset += part.text.length
        val end = when {
            ++n == segments.size -> value.length
            offset < prefix -> offset
            offset >= old.length - suffix -> offset + delta
            else -> value.indexOf('\n',start).takeIf { it >= 0 } ?: (value.length - suffix)
        }.coerceIn(start,value.length)
        val next = part.copy(text=value.substring(start,end))
        start = if (value.getOrNull(end) == '\n') end + 1 else end
        offset++
        next
    })
}
