package me.rerere.rikkihub.data.export

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToJsonElement
import me.rerere.rikkihub.data.character.PresetPorting
import me.rerere.rikkihub.data.datastore.migration.TavernSettingsMigration
import me.rerere.rikkihub.data.model.Dice
import me.rerere.rikkihub.data.model.DiceRules
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.rikkihub.data.model.withLibraryMeta
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.worldinfo.WorldInfoBook
import me.rerere.tavern.worldinfo.WorldInfoCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToStream
import java.io.OutputStream
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.utils.toLocalString
import java.time.LocalDateTime
import java.io.InputStream
import kotlin.uuid.Uuid

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
internal fun InputStream.readTavernJson(): JsonObject = buffered().use { input ->
    input.mark(3)
    if (input.read() != 0xef || input.read() != 0xbb || input.read() != 0xbf) input.reset()
    Json.decodeFromStream(JsonObject.serializer(), input)
}

@Serializable
data class ExportData(
    val version: Int = 1,
    val type: String,
    val data: JsonElement
)

interface ExportSerializer<T> {
    val type: String

    fun export(data: T): ExportData
    fun import(context: Context, uri: Uri): Result<T>

    // 获取导出文件名
    fun getExportFileName(data: T): String = "${type}.json"

    // 便捷方法：直接导出为 JSON 字符串
    fun exportToJson(data: T, json: Json = DefaultJson): String {
        return json.encodeToString(ExportData.serializer(), export(data))
    }

    // 读取 URI 内容的便捷方法
    fun readUri(context: Context, uri: Uri): String {
        return context.contentResolver.openInputStream(uri)
            ?.bufferedReader()
            ?.use { it.readText() }
            ?: error("Failed to read file")
    }

    fun getUriFileName(context: Context, uri: Uri): String? {
        return context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1) cursor.getString(nameIndex) else null
            } else null
        }
    }

    companion object {
        val DefaultJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
        }
    }
}

/**
 * 模式注入（提示词库条目）的导出文件。新格式 `version = 2`：数据就是酒馆格式的 `PromptEntry` JSON；
 * 2.32.0 及更早导出的文件（`version = 1`，数据是旧的模式注入对象）导入时仍然认得，用迁移同一套规则转换。
 */
object ModeInjectionSerializer : ExportSerializer<PromptEntry> {
    override val type = "mode_injection"

    override fun getExportFileName(data: PromptEntry): String {
        return "${data.name.orEmpty().ifEmpty { type }}.json"
    }

    override fun export(data: PromptEntry): ExportData {
        return ExportData(version = 2, type = type, data = data.toJson())
    }

    override fun import(context: Context, uri: Uri): Result<PromptEntry> {
        return runCatching {
            val json = readUri(context, uri)
            tryImportNative(json) ?: throw IllegalArgumentException("Unsupported format")
        }
    }

    internal fun tryImportNative(json: String): PromptEntry? {
        return runCatching {
            val exportData = ExportSerializer.DefaultJson.decodeFromString(ExportData.serializer(), json)
            if (exportData.type != type) return null
            val obj = exportData.data.jsonObject
            val entry = if ("identifier" in obj) PromptEntry.fromJson(obj) else TavernSettingsMigration.modeInjectionToLibraryEntry(obj)
            entry.copy(identifier = Uuid.random().toString())
        }.getOrNull()
    }
}

/**
 * 世界书的导出文件。新格式 `version = 2`：书的 `id / name / description / enabled / entries`，条目是酒馆世界书条目 JSON
 * （42 个字段原样）。导入认得三种：新格式、2.32.0 及更早的旧格式（条目按迁移规则转换）、酒馆世界书文件（`entries` 对象，无损）。
 */
object LorebookSerializer : ExportSerializer<Lorebook> {
    override val type = "lorebook"

    override fun getExportFileName(data: Lorebook): String {
        return "${data.name.ifEmpty { type }}.json"
    }

    override fun export(data: Lorebook): ExportData =
        ExportData(version = 2, type = type, data = sharedData(data, native = true))

    private fun sharedData(data: Lorebook, native: Boolean, onConnectionRemoved: () -> Unit = {}): JsonElement {
        val tree = if (native) ExportSerializer.DefaultJson.encodeToJsonElement(data)
        else WorldInfoBook(
            entries = data.entries, name = data.name.ifEmpty { null }, description = data.description.ifEmpty { null },
            extra = data.extra, entryOrigins = data.entryOrigins,
        ).toJson()
        val shared = PresetPorting.forSharing(tree)
        if (shared !== tree) onConnectionRemoved()
        return shared
    }

    internal fun fileData(book: Lorebook, native: Boolean, onConnectionRemoved: () -> Unit): JsonElement {
        val data = sharedData(book, native, onConnectionRemoved)
        return if (native) ExportSerializer.DefaultJson.encodeToJsonElement(ExportData(2, type, data)) else data
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    internal fun writeTo(book: Lorebook, native: Boolean, output: OutputStream): Boolean {
        var removed = false
        val file = fileData(book, native) { removed = true }
        ExportSerializer.DefaultJson.encodeToStream(JsonElement.serializer(), file, output)
        return removed
    }

    /** 酒馆世界书文件（`entries` 是以 uid 为键的对象），可以直接放进酒馆。 */
    fun exportSillyTavern(data: Lorebook): String = sharedData(data, native = false).toString()

    override fun import(context: Context, uri: Uri): Result<Lorebook> {
        return runCatching {
            val json = context.contentResolver.openInputStream(uri)?.readTavernJson() ?: error("Failed to read file")
            importObject(json, getUriFileName(context, uri)?.removeSuffix(".json"))
        }
    }

    internal fun importObject(json: JsonObject, fileName: String?): Lorebook {
        if (json["type"] == JsonPrimitive(type) && json["data"] is JsonObject) {
            val book = TavernSettingsMigration.migrateLorebook(json.getValue("data").jsonObject)
            return ExportSerializer.DefaultJson.decodeFromJsonElement<Lorebook>(book).copy(id = Uuid.random())
        }
        require("entries" in json) { "Unsupported lorebook file" }
        val book = WorldInfoCodec.decodeBook(json)
        return Lorebook(
            name = book.name ?: fileName ?: LocalDateTime.now().toLocalString(),
            description = book.description.orEmpty(),
            entries = book.entries,
            extra = book.extra,
            entryOrigins = book.entryOrigins,
        )
    }
}

/**
 * 骰子的导出文件（`version = 1`）：数据是骰子数组，可以是一个也可以是多个。
 * 导入一律换成新 id，不合规则的骰子（见 [DiceRules.validate]）让整个文件导入失败。
 */
object DiceSerializer : ExportSerializer<List<Dice>> {
    override val type = "dice"

    override fun getExportFileName(data: List<Dice>): String =
        "${data.singleOrNull()?.name?.ifEmpty { null } ?: type}.json"

    override fun export(data: List<Dice>): ExportData =
        ExportData(version = 1, type = type, data = ExportSerializer.DefaultJson.encodeToJsonElement(data))

    override fun import(context: Context, uri: Uri): Result<List<Dice>> = runCatching { decode(readUri(context, uri)) }

    fun decode(json: String): List<Dice> {
        val exportData = ExportSerializer.DefaultJson.decodeFromString(ExportData.serializer(), json)
        require(exportData.type == type) { "Not a dice file" }
        val dice = when (val data = exportData.data) {
            is JsonObject -> listOf(ExportSerializer.DefaultJson.decodeFromJsonElement<Dice>(data))
            else -> ExportSerializer.DefaultJson.decodeFromJsonElement<List<Dice>>(data)
        }
        require(dice.isNotEmpty()) { "The file has no dice" }
        dice.forEach { require(DiceRules.validate(it).isEmpty()) { "Invalid dice: ${it.name}" } }
        return dice.map { it.copy(id = Uuid.random()) }
    }
}
