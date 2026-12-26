package me.rerere.rikkihub.data.distill

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One imported file. Text lives in [DistillMaterialStore]; rows only keep its structure. */
@Entity(
    tableName = "distill_material",
    foreignKeys = [
        ForeignKey(
            entity = DistillStyleEntity::class,
            parentColumns = ["id"],
            childColumns = ["style_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["style_id", "order_index"])],
)
data class DistillMaterialEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("style_id")
    val styleId: String,
    /** Bumped by every change that can alter the text a job would receive. */
    @ColumnInfo("revision", defaultValue = "1")
    val revision: Long = 1L,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("author", defaultValue = "''")
    val author: String = "",
    @ColumnInfo("file_name")
    val fileName: String,
    @ColumnInfo("format")
    val format: String,
    @ColumnInfo("charset")
    val charset: String? = null,
    @ColumnInfo("text_file")
    val textFile: String,
    /** Kept only when the encoding can be chosen again. */
    @ColumnInfo("original_file")
    val originalFile: String? = null,
    @ColumnInfo("char_length")
    val charLength: Int,
    /** Active materials replace the pasted source text of the style. */
    @ColumnInfo("active", defaultValue = "1")
    val active: Boolean = true,
    @ColumnInfo("order_index", defaultValue = "0")
    val orderIndex: Int = 0,
    @ColumnInfo("issues_json", defaultValue = "'[]'")
    val issuesJson: String = "[]",
    @ColumnInfo("deleted_at")
    val deletedAt: Long? = null,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

@Entity(
    tableName = "distill_material_section",
    primaryKeys = ["material_id", "section_index"],
    foreignKeys = [
        ForeignKey(
            entity = DistillMaterialEntity::class,
            parentColumns = ["id"],
            childColumns = ["material_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class DistillMaterialSectionEntity(
    @ColumnInfo("material_id")
    val materialId: String,
    @ColumnInfo("section_index")
    val index: Int,
    @Embedded
    val section: DistillMaterialSection,
)

/**
 * Contents entry over the half-open UTF-16 range `[start, end)`. Sections are contiguous and cover
 * the whole text; entries that follow with a deeper [level] belong to this one.
 */
@Serializable
data class DistillMaterialSection(
    @ColumnInfo("title")
    val title: String,
    /** First words of the text, for entries without a title. */
    @ColumnInfo("preview")
    val preview: String,
    @ColumnInfo("level")
    val level: Int,
    @ColumnInfo("start_offset")
    val start: Int,
    @ColumnInfo("end_offset")
    val end: Int,
    @ColumnInfo("tokens")
    val tokens: Int,
    /** Cover, copyright page, contents page and the like. */
    @ColumnInfo("supplement")
    val supplement: Boolean,
    @ColumnInfo("selected")
    val selected: Boolean,
)

@Serializable
enum class DistillMaterialIssueKind {
    /** The book lists this file but does not contain it. */
    @SerialName("missing_file")
    MISSING_FILE,

    @SerialName("unreadable")
    UNREADABLE,

    @SerialName("empty_section")
    EMPTY_SECTION,

    /** [DistillMaterialIssue.count] characters could not be decoded. */
    @SerialName("garbled")
    GARBLED,
}

@Serializable
data class DistillMaterialIssue(
    val kind: DistillMaterialIssueKind,
    val offset: Int,
    /** File name for file problems, section title otherwise. */
    val detail: String = "",
    val count: Int = 1,
)

@Serializable
data class DistillMaterial(
    val id: String,
    val styleId: String,
    val revision: Long,
    val title: String,
    val author: String,
    val fileName: String,
    /** `epub`, `text`, `markdown`, `html` or `docx`. */
    val format: String,
    val charset: String? = null,
    /** Encodings the user may switch to; empty when the format declares its own. */
    val charsetChoices: List<String> = emptyList(),
    val charLength: Int,
    val active: Boolean,
    /** False when the private text file is gone, for example after restoring a backup without attachments. */
    val textAvailable: Boolean,
    val sections: List<DistillMaterialSection>,
    val issues: List<DistillMaterialIssue>,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
sealed interface DistillMaterialEdit {
    /** Replaces the whole selection with these section indexes. */
    @Serializable
    @SerialName("select")
    data class Select(val sections: List<Int>) : DistillMaterialEdit

    @Serializable
    @SerialName("rename")
    data class Rename(val title: String) : DistillMaterialEdit

    @Serializable
    @SerialName("rename_section")
    data class RenameSection(val section: Int, val title: String) : DistillMaterialEdit

    /** Starts a new section at [offset], a UTF-16 position inside the whole text. */
    @Serializable
    @SerialName("split")
    data class Split(val offset: Int, val title: String = "") : DistillMaterialEdit

    /** Joins [section] into the one before it. */
    @Serializable
    @SerialName("merge_up")
    data class MergeUp(val section: Int) : DistillMaterialEdit
}

sealed interface DistillMaterialResult {
    data class Updated(val material: DistillMaterial) : DistillMaterialResult

    /** Someone else changed it first; [current] is the version to continue from. */
    data class Conflict(val current: DistillMaterial) : DistillMaterialResult

    data object NotFound : DistillMaterialResult
}

@Serializable
data class DistillMaterialMatch(
    val section: Int,
    val start: Int,
    val end: Int,
    /** Surrounding text; the match is at `[snippetStart, snippetStart + end - start)` inside it. */
    val snippet: String,
    val snippetStart: Int,
)

@Serializable
data class DistillMaterialMatches(
    val matches: List<DistillMaterialMatch>,
    /** True when more matches exist than were returned. */
    val truncated: Boolean,
)

/** Room left for source text in one request. */
@Serializable
data class DistillCapacity(
    val modelName: String? = null,
    /** Null when the model's window is unknown, so nothing can be said before sending. */
    val contextWindow: Int? = null,
    /** Tokens left after template, supplement and output reserve; null when the window is unknown. */
    val availableTokens: Int? = null,
)
