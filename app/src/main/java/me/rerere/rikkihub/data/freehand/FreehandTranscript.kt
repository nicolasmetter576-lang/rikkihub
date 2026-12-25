package me.rerere.rikkihub.data.freehand

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.utils.JsonInstantPretty
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** Only the editable representation crosses into the guest. Provider metadata stays on the phone. */
@OptIn(ExperimentalSerializationApi::class)
internal class FreehandTranscript(
    original: List<UIMessage>,
    private val taskId: kotlin.uuid.Uuid? = original.lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }?.id,
) {
    data class Edit(
        val messages: List<UIMessage>, val omittedTurnCount: Int, val customBlockCount: Int, val attachedImageCount: Int,
    )

    private val sources = mutableMapOf<String, UIMessage>()
    private val refs = mutableMapOf<String, UIMessagePart>()
    private val steps = mutableMapOf<String, List<UIMessagePart>>()
    private val originalEntries = mutableMapOf<String, JsonObject>()
    private val entries = buildJsonArray {
        var nextId = 1
        for (message in original) {
            if (message.role == MessageRole.SYSTEM || message.isSynthetic && message.parts.none { it.isFreehandDelivery }) continue
            val parts = mutableListOf<UIMessagePart>()
            fun flush() {
                if (parts.isEmpty()) return
                val id = "msg_${nextId++}"
                val assistant = message.role == MessageRole.ASSISTANT
                val step = "step_${steps.size + 1}"
                if (assistant) steps[step] = parts.toList()
                sources[id] = message.copy(parts = parts.toList())
                val calls = parts.filterIsInstance<UIMessagePart.Tool>()
                val counts = calls.groupingBy { it.toolCallId }.eachCount()
                fun JsonObjectBuilder.reference(call: UIMessagePart.Tool, position: Int) {
                    put("call_id", call.toolCallId)
                    if (call.toolCallId.isBlank() || counts.getValue(call.toolCallId) > 1) put("call_index", position)
                }
                val entry = buildJsonObject {
                    put("id", id)
                    put("role", if (assistant) "assistant" else "user")
                    if (assistant) put("step_id", step)
                    putJsonArray("content") {
                        var callIndex = 0
                        for (part in parts) addJsonObject {
                            when (part) {
                                is UIMessagePart.Text -> {
                                    put("type", "text")
                                    put("text", part.text)
                                }
                                is UIMessagePart.Tool -> {
                                    put("type", "tool_use")
                                    reference(part, callIndex++)
                                    put("name", part.toolName)
                                    put("input", part.inputAsJson())
                                }
                                else -> {
                                    val ref = "part_${refs.size + 1}"
                                    refs[ref] = part
                                    put("ref", ref)
                                    if (part is UIMessagePart.Reasoning) {
                                        put("type", "thinking")
                                        put("summary", part.reasoning)
                                    } else {
                                        put("type", if (part is UIMessagePart.Image) "image" else "attachment")
                                    }
                                }
                            }
                        }
                    }
                }
                add(entry)
                originalEntries[id] = entry
                if (calls.isNotEmpty()) {
                    val resultId = "msg_${nextId++}"
                    addJsonObject {
                        put("id", resultId)
                        put("step_id", step)
                        put("role", "tool")
                        putJsonArray("content") {
                            for ((position, call) in calls.withIndex()) addJsonObject {
                                put("type", "tool_result")
                                reference(call, position)
                                put("output", outputText(call))
                            }
                        }
                    }
                }
                parts.clear()
            }
            for (part in message.parts) {
                if (parts.lastOrNull() is UIMessagePart.Tool && (part !is UIMessagePart.Tool || part.startsStep)) flush()
                if (part !is UIMessagePart.Tool || part.isExecuted) parts += part
            }
            flush()
        }
    }

    private val document = buildJsonObject {
        put("version", 1)
        put("messages", entries)
    }
    private var writtenHash: ByteArray? = null

    fun writeTo(output: OutputStream) {
        val hash = MessageDigest.getInstance("SHA-256")
        JsonInstantPretty.encodeToStream(JsonObject.serializer(), document, DigestOutputStream(output, hash))
        writtenHash = hash.digest()
    }

    val bytes get() = ByteArrayOutputStream().also(::writeTo).toByteArray()

    private fun outputText(call: UIMessagePart.Tool) = call.output.joinToString("\n") {
        if (it is UIMessagePart.Text) it.text else "[媒体]"
    }

    fun isUnchanged(open: () -> InputStream): Boolean {
        val hash = MessageDigest.getInstance("SHA-256")
        DigestInputStream(open(), hash).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (input.read(buffer) >= 0) Unit
        }
        return hash.digest().contentEquals(writtenHash)
    }

    fun parse(
        bytes: ByteArray,
        vision: Boolean,
        image: (String) -> UIMessagePart.Image,
    ): Edit? = parse({ bytes.inputStream() }, vision, image)

    fun parse(
        open: () -> InputStream,
        vision: Boolean,
        image: (String) -> UIMessagePart.Image,
    ): Edit? {
        // Most commands leave the transcript untouched. Validate UTF-8 and check it without
        // allocating a second copy of the whole conversation.
        val hash = MessageDigest.getInstance("SHA-256")
        InputStreamReader(DigestInputStream(open(), hash), Charsets.UTF_8.newDecoder()).use { reader ->
            val buffer = CharArray(DEFAULT_BUFFER_SIZE)
            while (reader.read(buffer) >= 0) Unit
        }
        if (hash.digest().contentEquals(writtenHash)) return null
        val doc = open().buffered().use { Json.decodeFromStream<JsonObject>(it) }
        require(doc["version"] == JsonPrimitive(1))
        val messages = doc.getValue("messages").jsonArray
        val result = mutableListOf<UIMessage>()
        val ids = mutableSetOf<String>()
        val images = mutableMapOf<String, UIMessagePart>()
        var custom = 0
        val anchor = sources.entries.lastOrNull { it.value.id == taskId }?.key
        fun JsonObject.string(field: String) = getValue(field).jsonPrimitive.also { require(it.isString) }.content
        fun JsonObject.picture(): UIMessagePart {
            val path = string("path")
            if (!vision) return UIMessagePart.Text("[当前模型不支持图片输入: $path]")
            if (path in images) return UIMessagePart.Text("[本批已处理图片: $path]")
            val part = try {
                image(path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                UIMessagePart.Text("[图片不可用或超出授权范围: $path]")
            }
            images[path] = part
            return part
        }
        fun JsonObject.id(): String {
            val id = string("id")
            require(id.isNotBlank() && ids.add(id))
            return id
        }
        var index = 0
        while (index < messages.size) {
            val entry = messages[index++].jsonObject
            if (entry["type"] == JsonPrimitive("image") && "role" !in entry) {
                result += UIMessage(role = MessageRole.USER, parts = listOf(entry.picture()))
                continue
            }
            val id = entry.id()
            val role = when (entry.string("role")) {
                "user" -> MessageRole.USER
                "assistant" -> MessageRole.ASSISTANT
                else -> error("invalid message role or orphan tool result")
            }
            val source = sources[id]
            require(source == null || source.role == role)
            val content = entry.getValue("content").jsonArray.map { it.jsonObject }
            val uses = content.filter { it.string("type") == "tool_use" }
            val anchorImages = mutableListOf<UIMessagePart>()
            val step = entry["step_id"]?.jsonPrimitive?.content
            val originalStep = steps[step].orEmpty()
            val calls = originalStep.filterIsInstance<UIMessagePart.Tool>()
            fun JsonObject.callIndex(): Int {
                val callId = string("call_id")
                val position = get("call_index")?.jsonPrimitive?.int
                    ?: calls.indices.single { calls[it].toolCallId == callId }
                require(calls[position].toolCallId == callId)
                return position
            }
            val results = mutableMapOf<Int, String>()
            val extraImages = mutableListOf<UIMessagePart>()
            if (uses.isNotEmpty()) {
                require(role == MessageRole.ASSISTANT && originalEntries[id]?.get("step_id") == entry["step_id"])
                val pair = messages[index++].jsonObject
                require(pair.id() !in sources)
                require(pair.string("role") == "tool" && pair.string("step_id") == step)
                for (block in pair.getValue("content").jsonArray.map { it.jsonObject }) {
                    when (block.string("type")) {
                        "tool_result" -> require(results.put(block.callIndex(), block.string("output")) == null)
                        "image" -> extraImages += block.picture()
                        else -> error("invalid tool result")
                    }
                }
                require(results.size == uses.size)
            }
            val parts = mutableListOf<UIMessagePart>()
            for (block in content) {
                when (block.string("type")) {
                    "text" -> {
                        val text = block.string("text")
                        val old = source?.parts?.filterIsInstance<UIMessagePart.Text>()?.firstOrNull { it.text == text }
                        if (old == null) custom++
                        parts += old ?: UIMessagePart.Text(text)
                    }
                    "thinking", "image", "attachment" -> {
                        if ("ref" in block) {
                            val part = refs.getValue(block.string("ref"))
                            require(part in source!!.parts && part !in parts)
                            parts += part
                        } else {
                            require(role == MessageRole.USER && block.string("type") == "image")
                            val picture = block.picture()
                            parts += picture
                            if (id == anchor) anchorImages += picture
                        }
                    }
                    "tool_use" -> {
                        val position = block.callIndex()
                        val call = calls[position]
                        require(call.toolName == block.string("name") && call.inputAsJson() == block["input"])
                        val output = requireNotNull(results.remove(position))
                        parts += if (output == outputText(call)) call else call.copy(output = listOf(UIMessagePart.Text(output)))
                    }
                    else -> error("invalid block")
                }
            }
            if (uses.isNotEmpty()) {
                val signed = originalStep.filterIsInstance<UIMessagePart.Reasoning>().filter { it.metadata != null }
                if (signed.isNotEmpty()) {
                    parts.removeAll(signed.toSet())
                    parts.addAll(0, signed)
                }
            }
            if (id == anchor && source != null) {
                val retained = source.parts.filter { part ->
                    part.metadata?.get("freehandImage") != JsonPrimitive(true) || part in parts
                }
                parts.clear()
                parts += retained
                parts += anchorImages.distinct()
            }
            if (parts.isNotEmpty()) result += source?.copy(parts = parts) ?: UIMessage(role = role, parts = parts)
            if (extraImages.isNotEmpty()) result += UIMessage(role = MessageRole.USER, parts = extraImages)
        }
        if (anchor != null && anchor !in ids) {
            val task = sources.getValue(anchor)
            result += task.copy(parts = task.parts.filterNot { it.metadata?.get("freehandImage") == JsonPrimitive(true) })
        }
        return Edit(result, sources.count { (id, msg) -> id !in ids && id != anchor && msg.role == MessageRole.USER },
            custom, result.sumOf { msg ->
                msg.parts.count { part -> part is UIMessagePart.Image &&
                    (part in images.values || part.metadata?.get("freehandImage") == JsonPrimitive(true)) }
            })
    }

}
