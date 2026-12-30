package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.encodeBase64
import me.rerere.rikkihub.data.ai.mcp.MCP_FAILURE
import me.rerere.rikkihub.data.ai.tools.local.PseudoIo
import me.rerere.rikkihub.data.ai.tools.review
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkihub.data.cli.AcpLocalBridge.Companion.definition
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.cliPromptBytes
import me.rerere.rikkihub.service.cliTextBlock
import okio.utf8Size
import java.util.IdentityHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

class CliInputTooLargeException(val actualBytes: Long, val limitBytes: Int) :
    IllegalArgumentException("当前材料共 $actualBytes 字节，超出本机 CLI 单轮上限 $limitBytes 字节")

class CliImageException : IllegalArgumentException("图片未完整读取或当前型号不支持识图，原图已保留")

internal data class AntigravityCliInput(
    val system: String,
    val blocks: List<JsonObject>,
    val images: Int,
    val bytes: Long,
    val parts: List<AgyPromptInput.Part>,
    val requireEvidence: Boolean = false,
) {
    /** One build only. Keep positions across transforms, never recover text from the chat. */
    class Origins(chat: List<UIMessage>, work: WorkRun?) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Origins>

        class Expansion(val start: Int, val length: Int, val hash: String, val unavailable: Boolean)
        class Slot(val projected: Int?, val expansion: Expansion? = null, val caption: Boolean = false)
        private class Mark(val message: Uuid, val slot: Slot, val metadata: JsonObject?)
        @Suppress("DEPRECATION")
        private class Source(message: UIMessage) {
            val count = message.parts.size
            val auxiliary = message.isSynthetic || message.role == MessageRole.SYSTEM
            val slots = message.sourceSlots
            val references = message.referenceSlots
            val toolStep = when (message.parts.lastOrNull()) {
                is UIMessagePart.Tool, is UIMessagePart.ToolCall, is UIMessagePart.ToolResult, is UIMessagePart.ServerTool -> true
                else -> false
            }
        }

        private val marks = IdentityHashMap<JsonObject, Mark>()
        private val originals = mutableMapOf<Uuid, List<UIMessagePart>>()
        private val slots = mutableMapOf<Uuid, List<Slot>>()
        private val sources = chat.associate { it.id to Source(it) }
        private val reads = IdentityHashMap<List<UIMessagePart>, Uuid>()
        private val delivery = work?.takeIf { it.hasPendingDelivery }?.deliveryMetadata
        val delivering = delivery != null
        private val questionIndex = chat.indexOfLast {
            it.role == MessageRole.USER && !it.isSynthetic && !it.isContextCheckpoint && !it.isNoticeOnly() && it.parts.none { part -> part.isDelivery }
        }
        val question = chat.getOrNull(questionIndex)?.id
        private val materials = buildSet {
            for (index in questionIndex - 1 downTo 0) {
                val message = chat[index]
                if (message.isContextCheckpoint) break
                if (message.isSynthetic) continue
                if (message.role == MessageRole.ASSISTANT || message.role == MessageRole.TOOL) break
                if (message.role == MessageRole.USER && message.parts.none { it.isDelivery }) add(message.id)
            }
        }
        var compression: Uuid? = null

        fun scope(id: Uuid, kind: String): String = when {
            kind == "work" -> "material"
            sources[id]?.auxiliary != false || kind == "request" -> "auxiliary"
            compression != null -> if (id == compression) "current" else "history"
            delivering -> "history"
            id == question -> "current"
            id in materials -> "material"
            else -> "history"
        }

        fun incoming(part: UIMessagePart): Boolean = delivery != null && part.metadata === delivery

        fun containsDelivery(part: UIMessagePart): Boolean =
            incoming(part) || part is UIMessagePart.Tool && part.output.any(::containsDelivery)

        // Text.copy keeps the metadata instance through templates, dice and board edits.
        // A fresh object is a private identity token even when two attachments are identical.
        private fun tagged(id: Uuid, slot: Slot, text: String, metadata: JsonObject? = null): UIMessagePart.Text {
            val token = JsonObject(metadata.orEmpty())
            marks[token] = Mark(id, slot, metadata)
            return UIMessagePart.Text(text, token)
        }

        fun mark(message: UIMessage): MutableList<UIMessagePart> {
            originals[message.id] = message.parts
            return message.parts.mapIndexedTo(mutableListOf()) { i, part ->
                if (part is UIMessagePart.Text) tagged(message.id, Slot(i), part.text, part.metadata) else part
            }
        }

        fun document(id: Uuid, number: Int, prompt: String, start: Int, length: Int, unavailable: Boolean) =
            tagged(id, Slot(number, Expansion(start, length, CliPrompts.hash(prompt), unavailable)), prompt)

        fun caption(id: Uuid, number: Int, prompt: String) = tagged(id, Slot(number, caption = true), prompt)

        fun detach(messages: List<UIMessage>): List<UIMessage> {
            if (originals.isEmpty()) return messages
            val result = messages.map { message ->
                val original = originals[message.id] ?: return@map message
                val numbers = IdentityHashMap<UIMessagePart, ArrayDeque<Int>>()
                for ((i, part) in original.withIndex()) {
                    if (part !is UIMessagePart.Text) numbers.getOrPut(part) { ArrayDeque() }.addLast(i)
                }
                val mapping = mutableListOf<Slot>()
                var next = 0
                val parts = message.parts.map { part ->
                    val mark = marks[part.metadata]?.takeIf { it.message == message.id }
                    if (part is UIMessagePart.Text && mark != null) {
                        mapping += mark.slot
                        if (mark.slot.expansion == null && !mark.slot.caption) mark.slot.projected?.let { next = it + 1 }
                        part.copy(metadata = mark.metadata)
                    } else {
                        // OCR can replace an image with text or remove the image altogether.
                        val number = numbers[part]?.removeFirstOrNull()
                            ?: next.takeIf { part is UIMessagePart.Text && original.getOrNull(it) is UIMessagePart.Image }
                        mapping += Slot(number)
                        if (number != null) next = number + 1
                        part
                    }
                }
                slots[message.id] = mapping
                message.copy(parts = parts)
            }
            marks.clear()
            originals.clear()
            return result
        }

        fun bind(before: List<UIMessage>, wire: List<UIMessage>, pseudo: Boolean) {
            if (before === wire) return
            if (!pseudo) {
                for (message in before) {
                    if (message.role != MessageRole.ASSISTANT || message.parts.none(PseudoIo::isRead)) continue
                    slots[message.id] = message.parts.indices.filterNot { PseudoIo.isRead(message.parts[it]) }
                        .map { slot(message.id, it) }
                }
                return
            }
            val retained = wire.mapTo(mutableSetOf()) { it.id }
            for (message in before) {
                if (message.role == MessageRole.USER && message.id !in retained) reads[message.parts] = message.id
            }
        }

        fun read(tool: UIMessagePart.Tool): Uuid? = reads[tool.output]

        fun endsInTool(id: Uuid) = sources[id]?.toolStep == true

        fun slot(id: Uuid, index: Int): Slot {
            val mapping = slots[id]
            if (mapping != null) return mapping.getOrNull(index) ?: Slot(null)
            return Slot(index.takeUnless { it >= (sources[id]?.count ?: Int.MAX_VALUE) })
        }

        // Attachment pairing uses the projected position, receipts use the stored one.
        fun original(id: Uuid, slot: Slot): Int? {
            val index = slot.projected ?: return null
            val mapping = sources[id]?.slots ?: return index
            return mapping.getOrNull(index)
        }

        fun reference(id: Uuid, slot: Slot): Boolean =
            slot.caption || slot.expansion?.unavailable == true || slot.projected in sources[id]?.references.orEmpty()
    }

    companion object {
        private val agent = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }
        private const val URI = "rikkihub://request/messages.json"
        private const val GUIDE = "Respond to the current request in the embedded messages. Earlier messages and tool results are context. Image numbers refer to the accompanying images in order."
        private const val ORDERED_GUIDE = "Answer only the current request. Use latestExchange and earlier messages as context. Recorded actions are history. Do not repeat them. Match material by position, part path and field. Image numbers refer to the accompanying images in order."

        // Observed prefix of the CLI's wrapped user text, solely for choosing the layout of this resource.
        private const val OBSERVED_USER_PREFIX = 192_000L

        fun prepare(
            messages: List<UIMessage>,
            server: String,
            tools: Map<String, BridgeTool>,
            recentOnly: Boolean,
            origins: Origins? = null,
        ) = Request(messages, origins).prepare(server, tools, recentOnly)

        private val UIMessagePart.isDelivery: Boolean
            get() = this is UIMessagePart.Text && metadata?.get(WorkRun.DELIVERY) == JsonPrimitive(true)

        private fun mediaName(url: String) = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
            .takeUnless { url.startsWith("data:") }.orEmpty()

        private fun imageBlock(image: UIMessagePart.Image): JsonObject {
            if (!image.url.startsWith("file://") && !image.url.startsWith("data:image/")) throw CliImageException()
            val data = image.encodeBase64(withPrefix = false, preserve = true).getOrNull() ?: throw CliImageException()
            if (!data.mimeType.startsWith("image/") || data.base64.isBlank() ||
                runCatching { Base64.decode(data.base64).isEmpty() }.getOrDefault(true)
            ) throw CliImageException()
            return buildJsonObject {
                put("type", "image")
                put("mimeType", data.mimeType)
                put("data", data.base64)
            }
        }
    }

    /** Tool negotiation changes the system sheet. The selected text and the media belong to this request. */
    class Request(private val messages: List<UIMessage>, private val origins: Origins?) {
        private val leading = messages.takeWhile { it.role == MessageRole.SYSTEM && it.parts.all { part -> part is UIMessagePart.Text } }
        private val documents = mutableMapOf<UIMessagePart.Document, String?>()
        private val current = when {
            origins == null -> messages.indexOfLast { it.role == MessageRole.USER }.coerceAtLeast(leading.size)
            origins.compression != null -> messages.indexOfLast { it.id == origins.compression }
            origins.delivering -> messages.indexOfLast { it.parts.any(origins::containsDelivery) }
            else -> messages.indexOfLast { message ->
                origins.question != null && (message.id == origins.question || message.parts.any {
                    it is UIMessagePart.Tool && origins.read(it) == origins.question
                })
            }
        }
        private val full by lazy { encode(leading.size) }

        fun prepare(server: String, tools: Map<String, BridgeTool>, recentOnly: Boolean): AntigravityCliInput {
            val sheet = AcpLocalBridge.buildToolCheatSheet(tools, server, managed = true)
            val system = (leading.map { it.toRawText() } + listOfNotNull(sheet.takeIf { it.isNotBlank() })).joinToString("\n\n")
            val systemBytes = JsonPrimitive(system).toString().utf8Size() +
                tools.entries.sumOf { (name, tool) -> tool.definition(name).toString().utf8Size() }
            val limit = agent.maxMessageBytes?.takeIf { it > 0 }
            val material = if (limit == null || !recentOnly || full.bytes + systemBytes <= limit) full else {
                val starts = (leading.size + 1..current).filter { messages[it].role == MessageRole.USER }
                var low = 0
                var high = starts.lastIndex
                while (low < high) {
                    val mid = (low + high) / 2
                    if (encode(starts[mid]).bytes + systemBytes <= limit) high = mid else low = mid + 1
                }
                starts.getOrNull(low)?.let { encode(it) } ?: full
            }
            val bytes = material.bytes + systemBytes
            if (limit != null && bytes > limit) throw CliInputTooLargeException(bytes, limit)
            return material.copy(system = system, bytes = bytes)
        }

        private class InputPart(
            val value: UIMessagePart,
            val slot: Origins.Slot,
            val expanded: String? = null,
        )

        private fun originalOrder(message: UIMessage): List<InputPart> {
            val parts = message.parts.mapIndexed { i, value ->
                InputPart(value, origins?.slot(message.id, i) ?: Origins.Slot(i))
            }
            if (parts.none { it.slot.expansion != null }) return parts
            val generated = parts.filter { it.slot.expansion != null && it.value is UIMessagePart.Text }
                .groupBy { it.slot.projected }
            val documents = parts.filter { it.value is UIMessagePart.Document }.groupBy { it.slot.projected }
            val pairs = generated.mapNotNull { (slot, matches) ->
                if (slot == null) return@mapNotNull null
                val expansion = matches.singleOrNull() ?: return@mapNotNull null
                val document = documents[slot]?.singleOrNull() ?: return@mapNotNull null
                document to expansion
            }.toMap()
            val consumed = pairs.values.toSet()
            return parts.mapNotNull { part ->
                val match = pairs[part]
                when {
                    match != null -> InputPart(part.value, match.slot, (match.value as UIMessagePart.Text).text)
                    part in consumed -> null
                    else -> part
                }
            }
        }

        private class Field(
            val row: Int,
            val path: List<Int>,
            val owner: JsonObject,
            val key: String,
            val kind: String,
            val id: Uuid,
            val slot: Int?,
            val role: String,
            val expansion: Origins.Expansion?,
        ) {
            val value get() = owner.getValue(key)
        }

        // A legacy call/result or two server tools may share the same JsonElement. Each
        // serialized string needs its own identity for AgyTextRange.fields.
        private fun JsonElement.forOccurrence(): JsonElement = when (this) {
            is JsonPrimitive -> if (isString) JsonPrimitive(content) else this
            is JsonArray -> JsonArray(map { it.forOccurrence() })
            is JsonObject -> JsonObject(mapValues { it.value.forOccurrence() })
        }

        @Suppress("DEPRECATION")
        private fun encode(first: Int): AntigravityCliInput {
            val images = mutableListOf<UIMessagePart.Image>()
            val imageParts = mutableListOf<AgyPromptInput.Part>()
            val fields = mutableListOf<Field>()
            val actions = IdentityHashMap<JsonObject, UIMessagePart>()
            val rows = (first until messages.size).map { index ->
                val message = messages[index]
                val role = if (message.role == MessageRole.SYSTEM) "user" else message.role.name.lowercase()
                fun part(input: InputPart, path: List<Int>, id: Uuid, userRead: Boolean = false): JsonObject {
                    val value = input.value
                    val original = if (origins == null) input.slot.projected else origins.original(id, input.slot)
                    val partRole = if (userRead) "user" else role
                    val encoded = buildJsonObject {
                        when (value) {
                            is UIMessagePart.Text -> put("text", value.text)
                            is UIMessagePart.Notice -> put("text", value.text)
                            is UIMessagePart.Reasoning -> put("reasoning", value.reasoning)
                            is UIMessagePart.Image -> {
                                imageParts += AgyPromptInput.Part(
                                    AgyTextRange(""), "image", id.takeIf { original != null }, original, partRole,
                                    scope = origins?.scope(id, "image"), path = path, field = "image", mediaIndex = images.size,
                                )
                                images += value
                                put("image", images.size)
                            }
                            is UIMessagePart.Tool -> {
                                put("tool", value.toolName)
                                put("call", value.toolCallId)
                                put("arguments", value.input)
                                when (val approval = value.approvalState) {
                                    is ToolApprovalState.Denied -> put("denied", approval.reason)
                                    is ToolApprovalState.Answered -> put("answer", approval.answer)
                                    else -> if (!value.isExecuted) put("resultUnknown", true)
                                }
                                val read = origins?.read(value)
                                put("results", JsonArray(value.output.mapIndexed { i, child ->
                                    val slot = if (read == null) input.slot else origins.slot(read, i)
                                    part(InputPart(child, slot), path + i, read ?: id, userRead = read != null)
                                }))
                            }
                            is UIMessagePart.ToolCall -> {
                                put("tool", value.toolName)
                                put("call", value.toolCallId)
                                put("arguments", value.arguments)
                            }
                            is UIMessagePart.ToolResult -> {
                                put("tool", value.toolName)
                                put("call", value.toolCallId)
                                put("arguments", value.arguments.forOccurrence())
                                put("result", value.content.forOccurrence())
                            }
                            is UIMessagePart.ServerTool -> {
                                put("serverTool", value.toolName)
                                put("call", value.toolCallId)
                                put("status", value.status.name)
                                value.input?.let { put("input", it.forOccurrence()) }
                                value.output?.let { put("output", it.forOccurrence()) }
                            }
                            is UIMessagePart.Document -> {
                                put("document", value.fileName)
                                if (input.expanded == null && value !in documents) {
                                    var unavailable = false
                                    val text = DocumentAsPromptTransformer.readDocumentContent(value) { unavailable = true }
                                    documents[value] = text.takeUnless { unavailable }
                                }
                                val text = input.expanded ?: documents[value]
                                if (text != null) put("text", text) else put("mime", value.mime)
                            }
                            is UIMessagePart.Audio -> put("audio", mediaName(value.url))
                            is UIMessagePart.Video -> put("video", mediaName(value.url))
                            UIMessagePart.Search -> put("search", true)
                        }
                    }
                    if ("call" in encoded) actions[encoded] = value
                    val kind = when {
                        origins?.incoming(value) == true -> "work"
                        value.isDelivery -> if (path.size > 1 && !userRead) "tool" else "history"
                        origins?.reference(id, input.slot) == true -> "reference"
                        value is UIMessagePart.Document ->
                            if ("text" in encoded && input.expanded?.isBlank() != true) "document" else "reference"
                        value is UIMessagePart.Audio || value is UIMessagePart.Video -> "reference"
                        input.slot.projected == null && value is UIMessagePart.Text -> if (index == current) "request" else "history"
                        userRead -> if (index == current && id == origins?.question) "text" else "history"
                        path.size > 1 || "call" in encoded -> "tool"
                        index == current && message.role == MessageRole.USER -> "text"
                        else -> "history"
                    }
                    for (key in encoded.keys) {
                        when (key) {
                            "text" -> if (value is UIMessagePart.Document && kind == "reference") continue
                            "reasoning", "arguments", "input", "result", "output", "answer", "denied",
                            "audio", "video" -> Unit
                            "document" -> if (kind != "reference") continue
                            else -> continue
                        }
                        fields += Field(index, path, encoded, key, kind, id, original, partRole, input.slot.expansion)
                    }
                    return encoded
                }
                buildJsonObject {
                    put("position", index)
                    put("role", role)
                    if (index == current) put("current", true)
                    put("parts", JsonArray(originalOrder(message).mapIndexed { i, input ->
                        part(input, listOf(i), message.id)
                    }))
                }
            }
            val direct = JsonArray(rows)
            val text = direct.toString()
            // Count the CLI concatenation through the last request object, excluding the outer ']'.
            val end = prefixBytes(GUIDE) + text.utf8Size() - 1
            val inspect = origins != null && end > OBSERVED_USER_PREFIX
            val ordered = if (inspect && current in first until messages.size) {
                prioritize(first, rows, fields, actions, end)
            } else null
            val material = ordered ?: direct
            val blocks = CliInput.neutralizeAgyContext(listOf(cliTextBlock(if (ordered == null) GUIDE else ORDERED_GUIDE), buildJsonObject {
                put("type", "resource")
                putJsonObject("resource") {
                    put("uri", URI)
                    put("mimeType", "application/json")
                    put("text", ordered?.toString() ?: text)
                }
            }))
            val positions = AgyTextRange.fields(material)
            val parts = buildList {
                for (field in fields) {
                    fun addField(value: JsonElement, path: List<Int>) {
                        when (value) {
                            is JsonArray -> value.forEachIndexed { i, child -> addField(child, path + i) }
                            is JsonObject -> value.values.forEachIndexed { i, child -> addField(child, path + i) }
                            is JsonPrimitive -> {
                                val range = positions[value] ?: return
                                val doc = field.expansion
                                val body = if (doc != null && !doc.unavailable && CliPrompts.hash(range.value) == doc.hash) {
                                    range.subRange(doc.start, doc.length)
                                } else null
                                add(AgyPromptInput.Part(
                                    body ?: range, field.kind, field.id.takeIf { field.slot != null },
                                    field.slot, field.role, scope = origins?.scope(field.id, field.kind),
                                    path = path, field = field.key,
                                ))
                            }
                        }
                    }
                    addField(field.value, field.path)
                }
            }.sortedBy { it.range.start }
            val encoded = images.map(::imageBlock)
            return AntigravityCliInput("", blocks + encoded, images.size, cliPromptBytes(blocks), parts + imageParts, inspect)
        }

        private fun prefixBytes(guide: String) = "<USER_REQUEST>\n$guide\nContent of $URI:\n".utf8Size()

        @Suppress("DEPRECATION")
        private fun prioritize(
            first: Int,
            rows: List<JsonObject>,
            fields: List<Field>,
            actions: IdentityHashMap<JsonObject, UIMessagePart>,
            directEnd: Long,
        ): JsonArray? {
            val source = origins ?: return null
            val batch = source.delivering && source.compression == null
            // A reply ends an exchange. Consecutive user messages are still awaiting the same reply.
            // A pseudo read places the next user input inside the answering row.
            var recent = first
            var now = first
            var afterTool = false
            for (index in first..(if (batch) messages.lastIndex else current)) {
                val message = messages[index]
                when {
                    message.isContextCheckpoint -> {
                        now = index + 1
                        recent = if (message.isClearContextCheckpoint) now else index
                        afterTool = false
                    }
                    message.isSynthetic -> continue
                    message.role == MessageRole.ASSISTANT -> {
                        val read = message.parts.any { it is UIMessagePart.Tool && source.read(it) != null }
                        if (!batch && index == current && !read) break
                        // Older histories can keep tool steps and the final answer on separate rows.
                        if (!afterTool) recent = now
                        now = if (read) index else index + 1
                        afterTool = !read && source.endsInTool(message.id)
                    }
                    message.role == MessageRole.TOOL -> {
                        now = index + 1
                        afterTool = true
                    }
                    message.role == MessageRole.USER -> afterTool = false
                }
            }
            if (source.compression != null) now = current
            // Results can be appended to older dispatch calls, on either side of earlier notices.
            val currentRows = if (batch) {
                fields.asSequence().filter { it.kind == "work" }.mapTo(linkedSetOf()) { it.row }
            } else {
                (now until messages.size).filterNotTo(linkedSetOf()) { index ->
                    val message = messages[index]
                    message.role == MessageRole.USER && message.parts.any { it.isDelivery }
                }
            }
            val latestRows = (recent until messages.size).filterNot { it in currentRows }
            val candidates = fields.filter { it.row >= recent || it.row in currentRows }
            if (first == current && rows.size == 1 && candidates.size <= 1 && actions.isEmpty()) return null

            val links = IdentityHashMap<JsonObject, MutableMap<String, JsonObject>>()
            val statuses = IdentityHashMap<JsonObject, String>()
            fun projectPart(number: Int, part: JsonObject): JsonObject = buildJsonObject {
                put("part", number)
                val action = actions[part]
                for ((key, value) in part) {
                    if (key == "resultUnknown" && action is UIMessagePart.Tool && action.isPending) continue
                    if (key == "results") {
                        put(key, JsonArray(part.arr(key).mapIndexed { i, child -> projectPart(i, child as JsonObject) }))
                    } else {
                        put(key, links[part]?.get(key) ?: value)
                    }
                }
                when (action) {
                    is UIMessagePart.Tool -> {
                        if (source.read(action) != null) {
                            put("resultsRole", "user")
                        } else {
                            put("status", statuses.getOrPut(part) { actionStatus(action) })
                        }
                    }
                    is UIMessagePart.ToolCall -> when (val approval = action.approvalState) {
                        is ToolApprovalState.Denied -> put("denied", approval.reason)
                        is ToolApprovalState.Answered -> put("answer", approval.answer)
                        ToolApprovalState.Pending -> put("status", "pending")
                        else -> put("status", "requested")
                    }
                    is UIMessagePart.ToolResult -> put("status", reportedStatus(action.content) ?: "returned")
                    else -> Unit
                }
            }
            fun section(indices: Collection<Int>) = JsonArray(indices.map { index ->
                val row = rows[index - first]
                val parts = row.arr("parts").mapIndexed { i, value -> projectPart(i, value as JsonObject) }
                JsonObject(row + ("parts" to JsonArray(parts)))
            })
            fun group() = buildJsonObject {
                put("latestExchange", section(latestRows))
                put("current", section(currentRows))
            }

            fun materialOrder(field: Field) = when {
                field.row !in currentRows || batch && field.kind != "work" -> 2
                field.kind == "tool" || field.kind == "request" -> 1
                else -> 0
            }
            var front = group()
            var end = prefixBytes(ORDERED_GUIDE) + 1 + front.toString().utf8Size()
            val deferred = mutableMapOf<Field, Long>()
            if (end > OBSERVED_USER_PREFIX) {
                // Prefer a complete current attachment to old bulk text. Compare payloads to this
                // group's framing cost so short corrections and receipts stay with the question.
                val sizes = candidates.associateWith { it.value.toString().utf8Size() }
                val framing = end - sizes.values.sum()
                val ranked = sizes.entries.sortedWith(compareByDescending<Map.Entry<Field, Long>> { (field, size) ->
                    if (size <= framing) -1 else materialOrder(field)
                }.thenByDescending { it.value })
                for ((field, size) in ranked) {
                    val reference = buildJsonObject { put("material", deferred.size + 1) }
                    val saving = size - reference.toString().utf8Size()
                    if (saving <= 0) continue
                    links.getOrPut(field.owner) { mutableMapOf() }[field.key] = reference
                    deferred[field] = saving
                    end -= saving
                    if (end <= OBSERVED_USER_PREFIX) break
                }
                // Restoring old bulk would consume the prefix of a still-deferred current attachment.
                val restore = deferred.entries.sortedWith(compareBy({ materialOrder(it.key) }, { it.value }))
                var pendingMaterial = false
                for ((field, saving) in restore) {
                    if (end + saving > OBSERVED_USER_PREFIX) {
                        if (materialOrder(field) == 0) pendingMaterial = true
                        continue
                    }
                    if (pendingMaterial && materialOrder(field) > 0 && sizes.getValue(field) > framing) continue
                    links.getValue(field.owner).remove(field.key)
                    deferred.remove(field)
                    end += saving
                }
                // Only spend spare bytes on reported facts after the question and receipts fit.
                for ((field, saving) in deferred) {
                    if (field.kind != "tool" || field.key !in setOf("result", "output", "text")) continue
                    val budget = minOf(OBSERVED_USER_PREFIX - end, saving - 1, framing)
                    if (budget <= 0) continue
                    val owner = links.getValue(field.owner)
                    val reference = owner.getValue(field.key)
                    val bytes = reference.toString().utf8Size()
                    val withFacts = withReportedFacts(reference, field.value, bytes + budget)
                    owner[field.key] = withFacts
                    end += withFacts.toString().utf8Size() - bytes
                }
                if (deferred.isNotEmpty()) front = group()
            }
            if (end >= directEnd || end > OBSERVED_USER_PREFIX) return null

            val material = deferred.keys.sortedWith(compareBy(
                ::materialOrder,
                { it.row },
                { it.path.first() },
            )).map { field ->
                buildJsonObject {
                    put("material", links.getValue(field.owner).getValue(field.key).getValue("material"))
                    put("position", field.row)
                    put("role", field.role)
                    put("path", JsonArray(field.path.map { JsonPrimitive(it) }))
                    put("field", field.key)
                    put("value", field.value)
                }
            }
            val background = (first until recent).filterNot { it in currentRows }.map { rows[it - first] }
            return JsonArray(listOf(front) + material + background)
        }

        private fun actionStatus(tool: UIMessagePart.Tool): String = when {
            tool.approvalState is ToolApprovalState.Denied -> "denied"
            tool.approvalState is ToolApprovalState.Answered -> "answered"
            tool.isPending -> "pending"
            !tool.isExecuted -> "outcome_unknown"
            tool.output.any { it.metadata?.get(MCP_FAILURE) == JsonPrimitive(true) } -> "error"
            tool.review?.get("verified") == JsonPrimitive(true) -> "verified"
            else -> tool.output.firstNotNullOfOrNull { output ->
                if (output is UIMessagePart.Text && output.metadata?.get(WorkRun.DELIVERY) == null) {
                    reportedStatus(JsonPrimitive(output.text))
                } else null
            } ?: "returned"
        }

        private fun resultObject(value: JsonElement): JsonObject? = when {
            value is JsonObject -> value
            value is JsonPrimitive && value.isString && value.content.firstOrNull { !it.isWhitespace() } == '{' ->
                runCatching { Json.parseToJsonElement(value.content) as? JsonObject }.getOrNull()
            else -> null
        }

        private fun reportedStatus(value: JsonElement): String? {
            val result = resultObject(value) ?: return null
            val status = result.str("status")
            val error = result["error"]
            return when {
                status == "outcome_unknown" || status == "unavailable" || status == "interrupted_unconfirmed" -> status
                status == "failed" || status == "error" || result["isError"] == JsonPrimitive(true) ||
                    result["ok"] == JsonPrimitive(false) || result["success"] == JsonPrimitive(false) ||
                    error != null && error != JsonNull && error != JsonPrimitive(false) && error != JsonPrimitive("") -> "reported_error"
                status == "success" || result["ok"] == JsonPrimitive(true) ||
                    result["success"] == JsonPrimitive(true) -> "reported_success"
                else -> null
            }
        }

        // Keep only facts the result itself declares. Plain tool prose has no inferred version or outcome.
        private fun withReportedFacts(reference: JsonObject, value: JsonElement, maxBytes: Long): JsonObject {
            val result = resultObject(value) ?: return reference
            var link = reference
            for (key in listOf("ok", "success", "isError", "exitCode", "exit_code", "status",
                "version", "versionId", "revision", "sha256")) {
                val fact = result[key] as? JsonPrimitive ?: continue
                if (fact.content.length > maxBytes) continue
                val facts = JsonObject(link.obj("reported").orEmpty() + (key to fact))
                val next = JsonObject(reference + ("reported" to facts))
                if (next.toString().utf8Size() <= maxBytes) link = next
            }
            return link
        }
    }
}
