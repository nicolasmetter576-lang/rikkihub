package me.rerere.rikkihub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.utils.JsonInstant
import okio.utf8Size
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import kotlin.uuid.Uuid

// 只在写消息节点时省略默认值。思考中的 finishedAt 必须保留显式 null，缺失会被解码成当前时间。
internal val MessageNodeJson = Json(JsonInstant) {
    encodeDefaults = false
    explicitNulls = true
}

private val strictNodeJson = Json(MessageNodeJson) { ignoreUnknownKeys = false }

// Compare against a full encoding, including defaults. A known field cleared on the next
// write must disappear even when the compact encoder omits it.
private fun extraFields(raw: JsonElement, known: JsonElement): JsonElement? {
    if (raw == known) return null
    if (raw is JsonArray && known is JsonArray) {
        val fields = raw.zip(known) { item, model -> extraFields(item, model) ?: JsonNull }
        return if (fields.all { it == JsonNull }) null else JsonArray(fields)
    }
    if (raw !is JsonObject || known !is JsonObject) return null
    val fields = mutableMapOf<String, JsonElement>()
    for ((key, value) in raw) {
        val model = known[key]
        if (model == null) fields[key] = value
        else extraFields(value, model)?.let { fields[key] = it }
    }
    if (fields.isEmpty()) return null
    known["type"]?.let { fields["type"] = it }
    known["toolCallId"]?.let { fields["toolCallId"] = it }
    return JsonObject(fields)
}

private fun mergeFields(current: JsonElement, known: JsonElement, fields: JsonElement): JsonElement {
    if (current is JsonArray && known is JsonArray && fields is JsonArray) {
        return JsonArray(current.mapIndexed { index, item ->
            fields.getOrNull(index)?.let { mergeFields(item, known[index], it) } ?: item
        })
    }
    if (current !is JsonObject || known !is JsonObject || fields !is JsonObject) return current
    if ("type" in known && "type" in fields && fields["type"] != current["type"] ||
        "toolCallId" in known && "toolCallId" in fields && fields["toolCallId"] != current["toolCallId"]
    ) return current
    val merged = current.toMutableMap()
    for ((key, value) in fields) {
        val model = known[key]
        if (model == null) merged[key] = value
        else current[key]?.let { merged[key] = mergeFields(it, model, value) }
    }
    return JsonObject(merged)
}

private fun storedFields(raw: String, messages: List<UIMessage>): Map<Uuid, JsonObject> {
    val originals = MessageNodeJson.parseToJsonElement(raw).jsonArray
    return buildMap {
        messages.forEachIndexed { index, message ->
            val fields = extraFields(originals[index], JsonInstant.encodeToJsonElement(message))
            if (fields is JsonObject) put(message.id, fields)
        }
    }
}

internal const val INLINE_NODE_BYTES = 1_200_000
private const val PACKED_DIFF = "rikkihub.file_diff.v1"
private const val DIFF_BUDGET = 8 * 1024 * 1024

// Only the redundant file bodies are packed. Room scans the raw JSON for IDs, paths and pending approvals.
internal fun encodeStoredMessages(
    messages: List<UIMessage>,
    maxBytes: Int,
    original: String? = null,
    extensions: Map<Uuid, JsonObject> = emptyMap(),
): String {
    val fields = if (original == null) extensions
        else storedFields(original, MessageNodeJson.decodeFromString(original))
    fun encode(items: List<UIMessage>): String {
        if (fields.isEmpty()) return MessageNodeJson.encodeToString(items)
        return JsonArray(items.map { message ->
            val current = MessageNodeJson.encodeToJsonElement(message)
            fields[message.id]?.let { mergeFields(current, JsonInstant.encodeToJsonElement(message), it) } ?: current
        }).toString()
    }
    val plain = encode(messages)
    if (plain.length <= maxBytes / 3 || plain.utf8Size() <= maxBytes) return plain
    if (!messages.any { it.hasPart<UIMessagePart.Tool>() }) return plain
    var remaining = DIFF_BUDGET
    val packed = messages.mapFileDiffs("diff") { tool, diff ->
        val fields = JsonObject(diff.filterKeys { it == "oldText" || it == "newText" })
        if (fields.values.any { it !is JsonPrimitive }) return@mapFileDiffs diff
        val body = fields.toString().toByteArray()
        if (body.size !in 4096..remaining || PACKED_DIFF in diff) return@mapFileDiffs diff
        val bytes = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            // write_file repeats Content in newText. edit_file's two versions share most of their text.
            deflater.setDictionary(tool.input.toByteArray())
            DeflaterOutputStream(bytes, deflater).use { it.write(body) }
        } finally {
            deflater.end()
        }
        val data = Base64.getEncoder().encodeToString(bytes.toByteArray())
        if (data.length + 128 >= body.size) return@mapFileDiffs diff
        remaining -= body.size
        JsonObject(diff - fields.keys + mapOf(
            "type" to JsonPrimitive(PACKED_DIFF),
            PACKED_DIFF to JsonArray(listOf(JsonPrimitive(body.size), JsonPrimitive(data))),
        ))
    }
    return if (remaining == DIFF_BUDGET) plain else encode(packed)
}

internal fun decodeStoredMessages(
    raw: String,
    onExtensions: ((Map<Uuid, JsonObject>) -> Unit)? = null,
): List<UIMessage> {
    val messages = if (onExtensions == null) MessageNodeJson.decodeFromString<List<UIMessage>>(raw)
    else try {
        strictNodeJson.decodeFromString<List<UIMessage>>(raw)
    } catch (_: SerializationException) {
        MessageNodeJson.decodeFromString<List<UIMessage>>(raw).also { onExtensions(storedFields(raw, it)) }
    }
    if (PACKED_DIFF !in raw) return messages
    var remaining = DIFF_BUDGET
    return messages.mapFileDiffs(PACKED_DIFF) { tool, diff ->
        val packed = diff[PACKED_DIFF] as? JsonArray ?: return@mapFileDiffs diff
        val size = (packed.getOrNull(0) as? JsonPrimitive)?.intOrNull ?: return@mapFileDiffs diff
        val data = (packed.getOrNull(1) as? JsonPrimitive)?.content ?: return@mapFileDiffs diff
        if (size !in 4096..remaining) return@mapFileDiffs diff
        remaining -= size
        // A corrupt backup must not drop the whole message or render an incomplete change as a deletion.
        val inflater = Inflater()
        try {
            inflater.setInput(Base64.getDecoder().decode(data))
            val text = ByteArray(size + 1)
            var read = inflater.inflate(text)
            if (inflater.needsDictionary()) {
                inflater.setDictionary(tool.input.toByteArray())
                read += inflater.inflate(text, read, text.size - read)
            }
            if (read != size || !inflater.finished()) return@mapFileDiffs diff
            val fields = Json.parseToJsonElement(text.decodeToString(endIndex = size)) as? JsonObject
                ?: return@mapFileDiffs diff
            if (fields.any { (k, v) -> k != "oldText" && k != "newText" || v !is JsonPrimitive }) return@mapFileDiffs diff
            JsonObject(diff - PACKED_DIFF + fields + ("type" to JsonPrimitive("diff")))
        } catch (_: DataFormatException) {
            diff
        } catch (_: IllegalArgumentException) {
            diff
        } finally {
            inflater.end()
        }
    }
}

private inline fun List<UIMessage>.mapFileDiffs(
    type: String,
    transform: (UIMessagePart.Tool, JsonObject) -> JsonObject,
) = map { message ->
    message.copy(parts = message.parts.map parts@{ part ->
        if (part !is UIMessagePart.Tool || !part.isExecuted || AcpParts.status(part) != "completed" ||
            part.approvalState is ToolApprovalState.Denied || part.approvalState is ToolApprovalState.Pending ||
            part.toolName != "acp_write_file" && part.toolName != "acp_edit_file"
        ) return@parts part
        val metadata = part.metadata ?: return@parts part
        val acp = metadata[AcpParts.META_KEY] as? JsonObject ?: return@parts part
        val content = acp["content"] as? JsonArray ?: return@parts part
        val updated = JsonArray(content.map { item ->
            if (item is JsonObject && item["type"] == JsonPrimitive(type)) transform(part, item) else item
        })
        part.copy(metadata = JsonObject(metadata + (AcpParts.META_KEY to JsonObject(acp + ("content" to updated)))))
    })
}

@Entity(
    tableName = "message_node",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    // 分页按 node_index 排序读取；以 conversation_id 为前导列同时覆盖外键与按会话查询
    indices = [Index("conversation_id", "node_index")]
)
data class MessageNodeEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("conversation_id")
    val conversationId: String,
    @ColumnInfo("node_index")
    val nodeIndex: Int,
    @ColumnInfo("messages")
    val messages: String,  // JSON serialized List<UIMessage>
    @ColumnInfo("select_index")
    val selectIndex: Int
)
