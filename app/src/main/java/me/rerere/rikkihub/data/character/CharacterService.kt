package me.rerere.rikkihub.data.character

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkihub.data.ai.tavern.ActiveCharacter
import me.rerere.rikkihub.data.board.BoardCharacterPackBridge
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.CharacterLocalSettings
import me.rerere.rikkihub.data.model.CharacterRecord
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.tavern.card.CardFormatException
import me.rerere.tavern.card.CardFiles
import me.rerere.tavern.card.ImportedCharacter
import me.rerere.tavern.card.CharacterBooks
import me.rerere.tavern.card.CharacterCard
import me.rerere.tavern.card.Charx
import me.rerere.tavern.card.PngCards
import me.rerere.tavern.worldinfo.WorldInfoBook
import me.rerere.tavern.worldinfo.WorldInfoCodec
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipFile
import kotlin.uuid.Uuid

enum class CharacterExportFormat(val extension: String, val mimeType: String) {
    PNG("png", "image/png"),
    JSON("json", "application/json"),
    CHARX("charx", "application/zip"),
}

class ExportedCharacter(val fileName: String, val mimeType: String, val bytes: ByteArray)

/** Controls how `extensions.rikkihub_board` is handled when exporting a character card (P1-4). */
sealed interface CharacterBoardExportOption {
    data object KeepExisting : CharacterBoardExportOption
    data object Remove : CharacterBoardExportOption
    data class ReplaceWithBoard(
        val boardId: String,
        val includeGmSecrets: Boolean = false,
    ) : CharacterBoardExportOption
}

/** 卡内世界书导入后的结果。 */
sealed interface BookOutcome {
    val bookId: Uuid
    val name: String

    /** 新建了一本世界书。 */
    data class Created(override val bookId: Uuid, override val name: String, val entries: Int) : BookOutcome

    /** 已有同名且内容完全相同的书，直接用它。 */
    data class Reused(override val bookId: Uuid, override val name: String) : BookOutcome
}

/** 导入报告：这张卡带来了什么，哪些要用户点头（卡内正则）。 */
data class ImportReport(
    val container: String,
    val cardFormat: String,
    val book: BookOutcome?,
    val regexScripts: Int,
    val greetings: Int,
    val hasDepthPrompt: Boolean,
    val assets: Int,
    val bundledBoardName: String? = null,
    val bundledBoardHasScript: Boolean = false,
)

class ImportedRecord(val record: CharacterRecord, val report: ImportReport)

/**
 * 角色的导入、导出和它与世界书的关系。仓库管存取；这里管卡文件的读写、卡内世界书转成 [Lorebook]
 * （重名自动编号，内容完全相同就复用已有的），以及导出时把角色书写回卡里。
 */
class CharacterService(
    private val repository: CharacterRepository,
    private val readSettings: () -> Settings,
    private val updateSettings: suspend ((Settings) -> Settings) -> Unit,
    /** 非 PNG 的卡面（JPEG、WebP……）转成 PNG；转不了返回 null，导出就用占位图。 */
    private val toPng: (ByteArray, String?) -> ByteArray? = { _, _ -> null },
    private val boardRepository: BoardRepository? = null,
    private val boardPresetRegistry: BoardPresetRegistry? = null,
) {
    /** 读一个卡文件并建成角色（PNG / CHARX / JSON，按内容认）。 */
    suspend fun import(bytes: ByteArray, fileName: String): ImportedRecord = importCard(CardFiles.read(bytes), fileName)

    private suspend fun importCard(imported: ImportedCharacter, fileName: String): ImportedRecord {
        val card = imported.card
        val book = card.characterBook?.takeIf { (it["entries"] as? JsonArray)?.isNotEmpty() == true }
            ?.let { importBook(CharacterBooks.toWorldInfo(it), card) }
        val record = repository.create(
            card = card,
            avatar = imported.avatar,
            avatarExt = imported.avatarExt,
            assets = imported.assets,
            sourceName = fileName,
            local = CharacterLocalSettings(embeddedBookId = book?.bookId),
        )
        val bundledBoard = BoardCharacterPackBridge.extractBundledPack(record.card, boardPresetRegistry)
        return ImportedRecord(
            record,
            ImportReport(
                container = imported.container,
                cardFormat = imported.cardFormat,
                book = book,
                regexScripts = card.regexScripts.size,
                greetings = card.greetings.size,
                hasDepthPrompt = card.depthPrompt.prompt.isNotBlank(),
                assets = imported.assets.size,
                bundledBoardName = bundledBoard?.packName,
                bundledBoardHasScript = bundledBoard?.containsCustomScript == true,
            ),
        )
    }

    /** 按磁盘文件流式嗅探并导入角色卡（先判 PNG 签名，再判标准 ZIP 或前 1 MiB 内的 SFX CHARX，最后兜底 JSON）。 */
    suspend fun importFile(file: File, fileName: String): ImportedRecord = withContext(Dispatchers.IO) {
        if (!file.isFile || file.length() == 0L) throw CardFormatException("The file is empty")
        val headerCap = minOf(file.length(), (SFX_SCAN_LIMIT + 4).toLong()).toInt()
        val rawHeader = ByteArray(headerCap)
        val readCount = file.inputStream().use { inp ->
            var offset = 0
            while (offset < headerCap) {
                val n = inp.read(rawHeader, offset, headerCap - offset)
                if (n < 0) break
                offset += n
            }
            offset
        }
        if (readCount == 0) throw CardFormatException("The file is empty")
        val header = if (readCount == rawHeader.size) rawHeader else rawHeader.copyOf(readCount)
        when {
            PngCards.isPng(header) -> {
                import(file.readBytes(), fileName)
            }
            isStandardZipHeader(header) -> importCharxFile(file, sfxOffset = 0, fileName = fileName)
            else -> {
                val sfxOffset = findSfxZipOffset(header)
                if (sfxOffset > 0) {
                    importCharxFile(file, sfxOffset = sfxOffset, fileName = fileName)
                } else {
                    // When the file fits, the string lexer can slice a single long
                    // script directly. The stream lexer doubles a UTF-16 scratch array
                    // for each token. Keep streaming for larger, multi-entry files.
                    if (file.length() <= Runtime.getRuntime().maxMemory() / 6) {
                        import(file.readBytes(), fileName)
                    } else {
                        importCard(file.inputStream().use(CardFiles::readJson), fileName)
                    }
                }
            }
        }
    }

    private suspend fun importCharxFile(file: File, sfxOffset: Int, fileName: String): ImportedRecord {
        val id = Uuid.random()
        val dir = repository.directory(id)
        try {
            val unpacked = Charx.readFile(file, sfxOffset = sfxOffset, retainArchive = { source ->
                dir.mkdirs()
                source.copyTo(File(dir, RETAINED_CHARX))
            }) { path, input ->
                repository.writeAssetStream(dir, path, input)
            }
            val card = if (unpacked.card.fav) unpacked.card.withExtension("fav", JsonPrimitive(false)) else unpacked.card
            val book = card.characterBook?.takeIf { (it["entries"] as? JsonArray)?.isNotEmpty() == true }
                ?.let { importBook(CharacterBooks.toWorldInfo(it), card) }
            val record = repository.createWithPreparedAssets(
                id = id,
                card = card,
                avatar = unpacked.avatar,
                avatarExt = unpacked.avatarExt,
                sourceName = fileName,
                local = CharacterLocalSettings(embeddedBookId = book?.bookId),
            )
            val bundledBoard = BoardCharacterPackBridge.extractBundledPack(record.card, boardPresetRegistry)
            return ImportedRecord(
                record,
                ImportReport(
                    container = "charx",
                    cardFormat = unpacked.sourceFormat,
                    book = book,
                    regexScripts = card.regexScripts.size,
                    greetings = card.greetings.size,
                    hasDepthPrompt = card.depthPrompt.prompt.isNotBlank(),
                    assets = unpacked.assetCount,
                    bundledBoardName = bundledBoard?.packName,
                    bundledBoardHasScript = bundledBoard?.containsCustomScript == true,
                ),
            )
        } catch (e: Throwable) {
            withContext(NonCancellable) { dir.deleteRecursively() }
            throw e
        }
    }

    /** 空白角色，只有名字。 */
    suspend fun createBlank(name: String): CharacterRecord = repository.create(CharacterCard.blank(name.trim().ifEmpty { "New character" }))

    private suspend fun importBook(book: WorldInfoBook, card: CharacterCard): BookOutcome {
        val baseName = (book.name?.takeIf { it.isNotBlank() } ?: card.name).trim().ifEmpty { "Character book" }
        val signature = book.entries.map { WorldInfoCodec.encodeEntry(it) }
        var outcome: BookOutcome? = null
        updateSettings { s ->
            val sameName = s.lorebooks.filter { it.name == baseName || it.name.matches(numbered(baseName)) }
            sameName.firstOrNull { saved ->
                (saved.entryOrigins == book.entryOrigins || saved.entryOrigins.isEmpty() &&
                    book.entryOrigins.none { (uid, source) -> uid != source.uid || source.key != null }) &&
                    saved.extra["originalData"] == book.extra["originalData"] &&
                    saved.entries.map { WorldInfoCodec.encodeEntry(it) } == signature
            }?.let {
                outcome = BookOutcome.Reused(it.id, it.name)
                return@updateSettings s
            }
            val taken = s.lorebooks.mapTo(HashSet()) { it.name }
            val name = if (baseName !in taken) baseName else generateSequence(2) { it + 1 }.map { "$baseName ($it)" }.first { it !in taken }
            val created = Lorebook(
                id = Uuid.random(), name = name, description = book.description.orEmpty(), enabled = true,
                entries = book.entries, extra = book.extra, entryOrigins = book.entryOrigins,
            )
            outcome = BookOutcome.Created(created.id, name, created.entries.count { it.scriptBinding == null })
            s.copy(lorebooks = s.lorebooks + created)
        }
        return outcome!!
    }

    private fun numbered(base: String) = Regex("^" + Regex.escape(base) + " \\(\\d+\\)$")

    /** 导出：卡里的世界书换成角色当前挂着的卡内世界书（编辑过的内容跟着走），不带“收藏”标记。 */
    suspend fun export(
        id: Uuid,
        format: CharacterExportFormat,
        boardExportOption: CharacterBoardExportOption = CharacterBoardExportOption.KeepExisting,
    ): ExportedCharacter {
        val out = java.io.ByteArrayOutputStream()
        val fileName = exportTo(id, format, out, boardExportOption = boardExportOption)
        return ExportedCharacter(fileName, format.mimeType, out.toByteArray())
    }

    /** 流式导出角色到 [output]（不关闭 [output]），返回建议下载文件名。 */
    suspend fun exportTo(
        id: Uuid,
        format: CharacterExportFormat,
        output: OutputStream,
        boardExportOption: CharacterBoardExportOption = CharacterBoardExportOption.KeepExisting,
        boardRepository: BoardRepository? = this.boardRepository,
        boardPresetRegistry: BoardPresetRegistry? = this.boardPresetRegistry,
        onConnectionRemoved: () -> Unit = {},
        onBookReadFailure: () -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        val record = repository.get(id) ?: throw NoSuchElementException("No character with id $id")
        val baseCard = cardForExport(record, onConnectionRemoved, onBookReadFailure)
        val card = when (boardExportOption) {
            CharacterBoardExportOption.KeepExisting -> baseCard
            CharacterBoardExportOption.Remove -> BoardCharacterPackBridge.removeBoardPack(baseCard)
            is CharacterBoardExportOption.ReplaceWithBoard -> {
                val repo = boardRepository
                    ?: throw IllegalStateException("Board repository is not configured for board attachment export")
                val packJson = BoardCharacterPackBridge.exportBoardPackForCard(
                    boardId = boardExportOption.boardId,
                    includeGmSecrets = boardExportOption.includeGmSecrets,
                    repository = repo,
                    registry = boardPresetRegistry,
                ).getOrThrow()
                BoardCharacterPackBridge.attachBoardPack(baseCard, packJson)
            }
        }
        val fileName = safeFileName(card.name) + "." + format.extension
        val avatarFile = repository.avatarFile(record)
        val ext = record.avatarPath.substringAfterLast('.', "").lowercase().ifEmpty { null }
        when (format) {
            CharacterExportFormat.PNG -> {
                val avatar = avatarFile?.readBytes()
                val pngBytes = CardFiles.toPng(card, avatar?.let { if (ext == "png") it else toPng(it, ext) })
                output.write(pngBytes)
                output.flush()
            }
            CharacterExportFormat.JSON -> {
                CardFiles.writeJson(card, output)
                output.flush()
            }
            CharacterExportFormat.CHARX -> {
                val assets = repository.assetFiles(id)
                val source = File(repository.directory(id), RETAINED_CHARX)
                source.takeIf { it.isFile }?.let(::ZipFile).use { archive ->
                    Charx.writeTo(
                        output = output,
                        card = card,
                        avatarStream = avatarFile?.let { file -> { file.inputStream() } },
                        avatarExt = ext,
                        assetPaths = assets.keys,
                        openAsset = { path -> assets[path]?.takeIf { it.isFile }?.inputStream() },
                        retained = archive,
                    )
                }
            }
        }
        fileName
    }

    /** 导出用的那张卡（也给 Web 预览用）。 */
    fun cardForExport(
        record: CharacterRecord,
        onConnectionRemoved: () -> Unit = {},
        onBookReadFailure: () -> Unit = {},
    ): CharacterCard {
        var card = record.card.withExtension("fav", JsonPrimitive(false))
        val book = record.local.embeddedBookId?.let { bid -> readSettings().lorebooks.firstOrNull { it.id == bid } }
        if (book != null) {
            val worldInfo = WorldInfoBook(
                entries = book.entries, name = book.name, description = book.description,
                extra = book.extra, entryOrigins = book.entryOrigins,
            )
            card = card.withData("character_book", CharacterBooks.fromWorldInfo(worldInfo, book.name, repository.originalBook(record, onBookReadFailure)))
                .withExtension("world", JsonPrimitive(book.name))
        }
        val data = PresetPorting.forSharing(card.data) as JsonObject
        val extra = PresetPorting.forSharing(card.extra) as JsonObject
        if (data === card.data && extra === card.extra) return card
        onConnectionRemoved()
        return CharacterCard(card.spec, card.specVersion, data, extra)
    }

    /** 这个角色在聊天里生效的世界书（卡内的在前，已删除或已停用的跳过）。 */
    fun activeBooks(record: CharacterRecord, settings: Settings = readSettings()): List<Lorebook> =
        record.local.bookIds.mapNotNull { id -> settings.lorebooks.firstOrNull { it.id == id && it.enabled } }

    /** 删除角色；[deleteEmbeddedBook] 为真时连同它的卡内世界书一起删（没有别的角色在用的情况下）。 */
    suspend fun delete(id: Uuid, deleteEmbeddedBook: Boolean = false): Boolean {
        val bookId = if (deleteEmbeddedBook) repository.get(id)?.local?.embeddedBookId else null
        val removed = repository.delete(id)
        if (removed) setRegexAllowed(id, false)
        if (removed && deleteEmbeddedBook && bookId != null) {
            if (!repository.isBookUsedByOtherCharacters(id, bookId)) {
                updateSettings { s -> s.copy(lorebooks = s.lorebooks.filterNot { it.id == bookId }) }
            }
        }
        return removed
    }

    /** 放行（或收回放行）这个角色卡内的正则脚本；放行记在全局酒馆设置里，键是 `character:<id>`。 */
    suspend fun setRegexAllowed(id: Uuid, allowed: Boolean) {
        val key = ActiveCharacter.regexSource(id)
        updateSettings { s ->
            s.copy(tavern = s.tavern.copy(regexAllowed = if (allowed) s.tavern.regexAllowed + key else s.tavern.regexAllowed - key))
        }
    }

    private fun safeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.').ifEmpty { "character" }.take(80)

    private companion object {
        const val SFX_SCAN_LIMIT = 1 shl 20
        const val RETAINED_CHARX = "original.charx"

        fun isStandardZipHeader(b: ByteArray): Boolean =
            b.size >= 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() && (b[2] == 0x03.toByte() || b[2] == 0x05.toByte())

        fun findSfxZipOffset(b: ByteArray): Int {
            if (b.size < 4 || b[0] != 'M'.code.toByte()) return -1
            val limit = minOf(b.size - 4, SFX_SCAN_LIMIT)
            for (i in 1..limit) {
                if (b[i] == 0x50.toByte() && b[i + 1] == 0x4B.toByte() && b[i + 2] == 0x03.toByte() && b[i + 3] == 0x04.toByte()) {
                    return i
                }
            }
            return -1
        }
    }
}
