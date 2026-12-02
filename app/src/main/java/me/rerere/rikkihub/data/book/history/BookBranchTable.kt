package me.rerere.rikkihub.data.book.history

import android.util.Log
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.io.IOException

private const val TAG = "BookBranchTable"
internal const val BRANCH_PATH_PREFIX = "${BookStore.BRANCHES_DIR}/"
private val CHAPTER_KEY = Regex("[0-9a-f]{32}")
private const val INVALID_NAME_CHARS = "/\\:*?\"<>|"

const val MAX_BRANCHES_PER_CHAPTER = 10
const val MAX_BRANCHES_PER_BOOK = 100

@Serializable
data class BranchRecord(
    val id: String,
    val chapterKey: String,
    val fileKey: String? = null,
    val path: String,
    val name: String,
    val baseSha: String? = null,
    val baseAt: Long,
    /** 当前稿分叉时已有的替换记录。历史版本分叉按 [baseAt] 比较。 */
    val baseUndoIds: Set<String>? = null,
    val forkedFromHistoryAt: Long? = null,
    val createdAt: Long,
    val chapterPathHint: String,
    val pending: Boolean = false,
    val trashed: String? = null,
    val appliedReplaces: Set<String> = emptySet(),
) {
    internal val active: Boolean get() = !pending && trashed == null
}

@Serializable
data class BranchTableData(val branches: List<BranchRecord> = emptyList())

class BranchTableBrokenException : IOException("The branch table cannot be read")

class BranchRefusedException(val reason: Reason) : IllegalArgumentException(reason.name) {
    enum class Reason {
        NOT_TRACKED,
        FROM_BRANCH,
        TOO_LARGE,
        INVALID_NAME,
        DUPLICATE_NAME,
        CHAPTER_LIMIT,
        BOOK_LIMIT,
        VERSION_MISSING,
        NOT_FOUND,
    }
}

fun isBranchPath(path: String): Boolean = path.startsWith(BRANCH_PATH_PREFIX)

fun branchChapterKeyOf(path: String): String? {
    if (!isBranchPath(path)) return null
    val relative = path.removePrefix(BRANCH_PATH_PREFIX)
    val chapterKey = relative.substringBefore('/')
    val fileName = relative.substringAfter('/', "")
    return chapterKey.takeIf { CHAPTER_KEY.matches(it) && fileName.isNotEmpty() && '/' !in fileName }
}

fun normalizeBranchName(rawName: String, extension: String): String? {
    val trimmed = rawName.trim()
    val suffix = ".$extension"
    val name = if (trimmed.endsWith(suffix, ignoreCase = true)) trimmed.dropLast(suffix.length).trimEnd() else trimmed
    return name.takeIf {
        it.codePointCount(0, it.length) in 1..60 && !it.startsWith('.') &&
            it.none { char -> char in INVALID_NAME_CHARS || char.code < 0x20 || char.code == 0x7F }
    }
}

fun branchPath(chapterKey: String, name: String, extension: String): String = "$BRANCH_PATH_PREFIX$chapterKey/$name.$extension"

/** 平行稿表由作品的历史锁保护。主文件读坏时用上一份好的备份。 */
internal class BookBranchTable(private val dir: File) {
    private val file = File(dir, "branches.json")
    private val backup = File(dir, "branches.json.bak")
    private var cached: BranchTableData? = null
    private var damaged = false
    private var loadedBackup = false

    val broken: Boolean
        get() {
            read()
            return damaged
        }

    fun read(): BranchTableData = cached ?: load().also { cached = it }

    fun write(data: BranchTableData) {
        if (broken) throw BranchTableBrokenException()
        if (data == cached) return
        dir.mkdirs()
        if (file.isFile && !loadedBackup) file.copyTo(backup, overwrite = true)
        val temp = File(dir, ".branches.json.tmp")
        temp.writeText(JsonInstant.encodeToString(data))
        if (!temp.renameTo(file)) throw IOException("Cannot save the branch table")
        cached = data
        loadedBackup = false
    }

    fun reload(): BranchTableData {
        cached = null
        damaged = false
        loadedBackup = false
        return read()
    }

    private fun load(): BranchTableData {
        if (!file.exists() && !backup.exists()) return BranchTableData()
        decode(file)?.let { return it }
        Log.w(TAG, "branches.json is damaged, falling back to the backup")
        decode(backup)?.let {
            loadedBackup = true
            return it
        }
        damaged = true
        return BranchTableData()
    }

    private fun decode(source: File): BranchTableData? =
        runCatching { JsonInstant.decodeFromString<BranchTableData>(source.readText()) }.getOrNull()
}
