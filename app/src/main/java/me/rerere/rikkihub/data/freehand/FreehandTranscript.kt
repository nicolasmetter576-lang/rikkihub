package me.rerere.rikkihub.data.freehand

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.service.estimatedTokens
import me.rerere.rikkihub.utils.JsonInstantPretty
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** Only the editable representation crosses into the guest. Provider metadata stays on the phone. */
@OptIn(ExperimentalSerializationApi::class)
internal class FreehandTranscript(
    original: List<UIMessage>,
    private val taskId: Uuid? = original.lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }?.id,
    /** 本次允许读取的原始消息。和工作稿共用一套编号，内容相同的步骤用同一个编号，可以直接放回工作稿。 */
    private val reference: List<UIMessage>? = null,
    private val workingOrigins: List<List<Int?>> = emptyList(),
) {
    data class Edit(
        val messages: List<UIMessage>, val omittedTurnCount: Int, val customBlockCount: Int, val attachedImageCount: Int,
        val loaded: FreehandEditLoaded,
        val origins: List<List<Int?>> = emptyList(),
    )

    private val sources = mutableMapOf<String, UIMessage>()
    private val sourceOrigins = mutableMapOf<String, List<Int?>>()
    private val refs = mutableMapOf<String, UIMessagePart>()
    private val steps = mutableMapOf<String, List<UIMessagePart>>()
    private val originalEntries = mutableMapOf<String, JsonObject>()
    private var nextId = 1
    private val issued = mutableMapOf<Pair<Uuid, List<UIMessagePart>>, ArrayDeque<List<JsonObject>>>()
    private val entries = entriesOf(original)
    private val workingIds = sources.keys.toSet()

    /** 与 `messages` 同格式的原始消息，用到时才生成。 */
    val referenceEntries by lazy { entriesOf(reference.orEmpty(), reuse = true) }

    private fun entriesOf(list: List<UIMessage>, reuse: Boolean = false) = buildJsonArray {
        for ((messageIndex, message) in list.withIndex()) {
            if (message.role == MessageRole.SYSTEM || message.isSynthetic && message.parts.none { it.isFreehandDelivery }) continue
            val parts = mutableListOf<UIMessagePart>()
            val positions = mutableListOf<Int?>()
            fun flush() {
                if (parts.isEmpty()) return
                val origin = message.id to parts.toList()
                if (reuse) issued[origin]?.removeFirstOrNull()?.let { same ->
                    same.forEach(::add)
                    positions.clear()
                    parts.clear()
                    return
                }
                val produced = mutableListOf<JsonObject>()
                val id = "msg_${nextId++}"
                val assistant = message.role == MessageRole.ASSISTANT
                val step = "step_${steps.size + 1}"
                if (assistant) steps[step] = parts.toList()
                sources[id] = message.copy(parts = parts.toList())
                if (reference != null) {
                    sourceOrigins[id] = positions.toList()
                    positions.clear()
                }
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
                produced += entry
                originalEntries[id] = entry
                if (calls.isNotEmpty()) {
                    val resultId = "msg_${nextId++}"
                    produced += buildJsonObject {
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
                produced.forEach(::add)
                if (!reuse) issued.getOrPut(origin) { ArrayDeque() } += produced
                parts.clear()
            }
            for ((index, part) in message.parts.withIndex()) {
                if (parts.lastOrNull() is UIMessagePart.Tool && (part !is UIMessagePart.Tool || part.startsStep)) flush()
                if (part !is UIMessagePart.Tool || part.isExecuted) {
                    parts += part
                    if (reference != null) positions += if (reuse || workingOrigins.isEmpty()) index else workingOrigins[messageIndex][index]
                }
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

    /** 一步里的工具调用在 [messages] 中出现几次。有些接口会重复使用调用编号。 */
    private fun stepCounts(messages: Collection<UIMessage>): Map<Pair<Uuid, List<String>>, Int> = messages.flatMap { message ->
        val steps = mutableListOf<MutableList<String>>()
        var previous: UIMessagePart? = null
        for (part in message.parts) {
            if (part is UIMessagePart.Tool && part.isExecuted) {
                if (previous !is UIMessagePart.Tool || part.startsStep) steps += mutableListOf<String>()
                steps.last() += part.toolCallId
            }
            previous = part
        }
        steps.map { message.id to it.toList() }
    }.groupingBy { it }.eachCount()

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

    /** 整理脚本交回的 `messages`。 */
    fun parseMessages(json: String): Edit? = parse(
        { """{"version":1,"messages":$json}""".byteInputStream() }, vision = true, image = null,
    )

    val workingEntries: JsonArray get() = entries

    fun parse(
        open: () -> InputStream,
        vision: Boolean,
        /** null 表示不接受文件路径。 */
        image: ((String) -> UIMessagePart.Image)?,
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
        val origins = mutableListOf<List<Int?>>()
        val ids = mutableSetOf<String>()
        val images = mutableMapOf<String, UIMessagePart>()
        var custom = 0
        val anchors = sources.filterValues { it.id == taskId }.keys
        val anchor = workingIds.lastOrNull { it in anchors }
        // 整理脚本能同时拿到工作稿和原始消息，同一次工具调用不能放进去两遍。
        val callLimits = if (reference == null) null else stepCounts(sources.filterKeys { it in workingIds }.values)
            .let { working -> stepCounts(reference).mapValues { (key, count) -> maxOf(count, working[key] ?: 0) } + (working - stepCounts(reference).keys) }
        val callsSeen = mutableMapOf<Pair<Uuid, List<String>>, Int>()
        fun JsonObject.string(field: String) = getValue(field).jsonPrimitive.also { require(it.isString) }.content
        fun JsonObject.picture(): UIMessagePart {
            val path = string("path")
            requireNotNull(image) { "image blocks can only be kept by ref" }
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
                require(results.size == uses.size) { "every tool_use needs its tool_result right after it" }
                if (callLimits != null && source != null) {
                    val key = source.id to uses.map { it.string("call_id") }
                    val count = (callsSeen[key] ?: 0) + 1
                    callsSeen[key] = count
                    require(count <= (callLimits[key] ?: 1)) { "the same tool call appears twice: $id" }
                }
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
                            if (id in anchors) anchorImages += picture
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
            if (reference != null && source?.isContextCheckpoint == true) {
                parts.clear()
                parts += source.parts
            }
            if (id in anchors && source != null) {
                val retained = source.parts.filter { part ->
                    part.metadata?.get("freehandImage") != JsonPrimitive(true) || part in parts
                }
                parts.clear()
                parts += retained
                parts += anchorImages.distinct()
            }
            if (parts.isNotEmpty()) {
                result += source?.copy(parts = parts) ?: UIMessage(role = role, parts = parts)
                if (reference != null) {
                    val slots = sourceOrigins[id].orEmpty()
                    val callSlots = originalStep.indices.filter { originalStep[it] is UIMessagePart.Tool }
                    val kept = uses.map { callSlots[it.callIndex()] }
                    origins += matchContextParts(source?.parts.orEmpty(), parts, kept).map { it?.let(slots::get) }
                }
            }
            if (extraImages.isNotEmpty()) result += UIMessage(role = MessageRole.USER, parts = extraImages)
        }
        if (reference != null) {
            // 更早的内容已经压缩进这条摘要，不在原始消息里，删掉就找不回来了。
            val summary = workingIds.firstOrNull { sources.getValue(it).isContextCheckpoint }
            if (summary != null && result.none { it.isContextCheckpoint }) {
                result.add(0, sources.getValue(summary))
                origins.add(0, sourceOrigins.getValue(summary))
            }
        }
        if (anchor != null && anchors.none { it in ids }) {
            val task = sources.getValue(anchor)
            result += task.copy(parts = task.parts.filterNot { it.metadata?.get("freehandImage") == JsonPrimitive(true) })
            if (reference != null) origins += sourceOrigins.getValue(anchor).filterIndexed { i, _ ->
                task.parts[i].metadata?.get("freehandImage") != JsonPrimitive(true)
            }
        }
        val before = workingIds.map(sources::getValue)
        if (result == before) return null
        val omitted = if (reference == null) {
            sources.count { (id, msg) -> id !in ids && id != anchor && msg.role == MessageRole.USER }
        } else {
            val present = result.mapTo(hashSetOf()) { it.id }
            reference.count { it.role == MessageRole.USER && !it.isSynthetic && it.id != taskId && it.id !in present }
        }
        return Edit(result, omitted,
            custom, result.sumOf { msg ->
                msg.parts.count { part -> part is UIMessagePart.Image &&
                    (part in images.values || part.metadata?.get("freehandImage") == JsonPrimitive(true)) }
            }, FreehandEditLoaded(before.size, result.size,
                before.sumOf { it.estimatedTokens() }, result.sumOf { it.estimatedTokens() }), origins)
    }

}
