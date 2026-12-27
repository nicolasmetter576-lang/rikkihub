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
    indices = [
        Index(value = ["style_id", "order_index"]),
        Index("pre_refine_blob_id"),
    ],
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
    /** Kept when encoding can be re-chosen or when retaining the original binary PDF for OCR/preview. */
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
    /** Assigned target block IDs JSON (`List<String>`); in assigned mode, empty means unassigned (not sent). */
    @ColumnInfo("block_ids_json", defaultValue = "'[]'")
    val blockIdsJson: String = "[]",
    /** Reading scope sampling config JSON (`DistillSampling`). */
    @ColumnInfo("sampling_json", defaultValue = "'{}'")
    val samplingJson: String = "{}",
    /** User-excluded UTF-16 ranges JSON (`List<DistillTextRange>`). */
    @ColumnInfo("excluded_json", defaultValue = "'[]'")
    val excludedJson: String = "[]",
    /** Immutable `.text` file preserved before AI refine so original text can be restored without touching `original_file`. */
    @ColumnInfo("pre_refine_text_file")
    val preRefineTextFile: String? = null,
    /** Chunked blob ID holding pre-refine sections, sampling, exclusions and metadata for atomic recovery. */
    @ColumnInfo("pre_refine_blob_id")
    val preRefineBlobId: String? = null,
    /** True when prior manual sampling ranges or exclusions could not be accurately remapped after a rewrite. */
    @ColumnInfo("ranges_need_review", defaultValue = "0")
    val rangesNeedReview: Boolean = false,
)

/**
 * Frozen ordered material source snapshot for a job. Foreign key cascades only with [DistillJobEntity],
 * so editing or removing the live material never alters running or retried jobs.
 */
@Entity(
    tableName = "distill_job_source",
    primaryKeys = ["job_id", "material_id"],
    foreignKeys = [
        ForeignKey(
            entity = DistillJobEntity::class,
            parentColumns = ["id"],
            childColumns = ["job_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["job_id", "order_index"]),
        Index("text_file"),
        Index("sections_blob_id"),
    ],
)
data class DistillJobSourceEntity(
    @ColumnInfo("job_id")
    val jobId: String,
    @ColumnInfo("material_id")
    val materialId: String,
    @ColumnInfo("order_index", defaultValue = "0")
    val orderIndex: Int = 0,
    @ColumnInfo("material_revision", defaultValue = "1")
    val materialRevision: Long = 1L,
    @ColumnInfo("title", defaultValue = "''")
    val title: String = "",
    @ColumnInfo("text_file")
    val textFile: String,
    /** Frozen effective UTF-16 ranges (`List<DistillTextRange>` JSON). */
    @ColumnInfo("ranges_json", defaultValue = "'[]'")
    val rangesJson: String = "[]",
    /** Frozen allowed UTF-16 ranges (`List<DistillTextRange>` JSON, selected minus excluded). */
    @ColumnInfo("allowed_ranges_json", defaultValue = "'[]'")
    val allowedRangesJson: String = "[]",
    /** Frozen per-block UTF-16 ranges (`Map<String, List<DistillTextRange>>` JSON) when blocks differ. */
    @ColumnInfo("block_ranges_json", defaultValue = "'{}'")
    val blockRangesJson: String = "{}",
    /** Frozen assigned block IDs (`List<String>` JSON); in assigned mode, empty means unassigned. */
    @ColumnInfo("block_ids_json", defaultValue = "'[]'")
    val blockIdsJson: String = "[]",
    /** Frozen sampling configuration (`DistillSampling` JSON). */
    @ColumnInfo("sampling_json", defaultValue = "'{}'")
    val samplingJson: String = "{}",
    @ColumnInfo("char_length", defaultValue = "0")
    val charLength: Int = 0,
    @ColumnInfo("is_excerpt", defaultValue = "0")
    val isExcerpt: Boolean = false,
    /** Optional chunked blob ID holding frozen `List<DistillMaterialSection>` for retries after live edits. */
    @ColumnInfo("sections_blob_id")
    val sectionsBlobId: String? = null,
)

/** Per-page OCR and manual proofreading progress for PDF scan pages without a text layer. */
@Entity(
    tableName = "distill_material_page",
    primaryKeys = ["material_id", "page_number"],
    foreignKeys = [
        ForeignKey(
            entity = DistillMaterialEntity::class,
            parentColumns = ["id"],
            childColumns = ["material_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["material_id", "status"]),
    ],
)
data class DistillMaterialPageEntity(
    @ColumnInfo("material_id")
    val materialId: String,
    /** 1-based page number matching the PDF document. */
    @ColumnInfo("page_number")
    val pageNumber: Int,
    /** One of `pending`, `recognizing`, `recognized`, `corrected`, `failed`, `skipped`. */
    @ColumnInfo("status", defaultValue = "'pending'")
    val status: String = DistillMaterialPageStatus.PENDING,
    @ColumnInfo("text", defaultValue = "''")
    val text: String = "",
    /** 0-based line indices inside [text] marked low confidence (`List<Int>` JSON). */
    @ColumnInfo("low_confidence_lines_json", defaultValue = "'[]'")
    val lowConfidenceLinesJson: String = "[]",
    /** Half-open UTF-16 anchor start in the current material text file, or -1 if unanchored. */
    @ColumnInfo("start_offset", defaultValue = "-1")
    val startOffset: Int = -1,
    /** Half-open UTF-16 anchor end in the current material text file, or -1 if unanchored. */
    @ColumnInfo("end_offset", defaultValue = "-1")
    val endOffset: Int = -1,
    @ColumnInfo("error_message")
    val errorMessage: String? = null,
    @ColumnInfo("revision", defaultValue = "1")
    val revision: Long = 1L,
    @ColumnInfo("updated_at", defaultValue = "0")
    val updatedAt: Long = 0L,
)

/** Resumable pre-distill work checkpoint shared by AI material selection (`selection`) and AI refine (`refine`). */
@Entity(
    tableName = "distill_work",
    foreignKeys = [
        ForeignKey(
            entity = DistillStyleEntity::class,
            parentColumns = ["id"],
            childColumns = ["style_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["style_id", "kind", "updated_at"]),
        Index("payload_blob_id"),
        Index("status"),
    ],
)
data class DistillWorkEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("style_id")
    val styleId: String,
    /** `selection` or `refine`. */
    @ColumnInfo("kind")
    val kind: String,
    @ColumnInfo("status")
    val status: String,
    @ColumnInfo("seq", defaultValue = "1")
    val seq: Long = 1L,
    @ColumnInfo("payload_blob_id", defaultValue = "''")
    val payloadBlobId: String = "",
    @ColumnInfo("updated_at")
    val updatedAt: Long,
    @ColumnInfo("process_token", defaultValue = "''")
    val processToken: String = "",
    @ColumnInfo("restore_generation", defaultValue = "''")
    val restoreGeneration: String = "",
    /** JSON array of `DistillMaterialStore` filenames pinned by this work checkpoint or pending review. */
    @ColumnInfo("referenced_files_json", defaultValue = "'[]'")
    val referencedFilesJson: String = "[]",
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
    /** 1-based starting PDF page number when imported from a page-based format; null for other formats or legacy rows. */
    @ColumnInfo("start_page")
    val startPage: Int? = null,
)

/** Strips raw body-text previews before persisting section snapshots, keeping split and range metadata. */
internal fun List<DistillMaterialSection>.stripPreviewsForSnapshot(): List<DistillMaterialSection> =
    map { if (it.preview.isEmpty()) it else it.copy(preview = "") }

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

object DistillMaterialPageStatus {
    const val PENDING = "pending"
    const val RECOGNIZING = "recognizing"
    const val RECOGNIZED = "recognized"
    const val CORRECTED = "corrected"
    const val FAILED = "failed"
    const val SKIPPED = "skipped"
}

object DistillWorkKind {
    const val SELECTION = "selection"
    const val REFINE = "refine"
    const val ADJUSTMENT = "adjustment"
    const val FURNACE = "furnace"
}

@Serializable
data class DistillMaterialRef(
    val id: String,
    val revision: Long,
)

@Serializable
data class DistillSampling(
    /** One of `full`, `uniform`, `random`, `manual`. */
    val mode: String = MODE_FULL,
    val count: Int = DEFAULT_COUNT,
    val length: Int = DEFAULT_LENGTH,
    val seed: Long = 0L,
    val ranges: List<DistillTextRange> = emptyList(),
) {
    companion object {
        const val MODE_FULL = "full"
        const val MODE_UNIFORM = "uniform"
        const val MODE_RANDOM = "random"
        const val MODE_MANUAL = "manual"
        const val DEFAULT_COUNT = 12
        const val DEFAULT_LENGTH = 2000

        val MODES: Set<String> = setOf(MODE_FULL, MODE_UNIFORM, MODE_RANDOM, MODE_MANUAL)
    }
}

@Serializable
data class DistillMaterialPage(
    val materialId: String,
    /** 1-based PDF page number. */
    val pageNumber: Int,
    /** One of `pending`, `recognizing`, `recognized`, `corrected`, `failed`, `skipped`. */
    val status: String = DistillMaterialPageStatus.PENDING,
    val text: String = "",
    /** 0-based line indices inside [text] marked low confidence. */
    val lowConfidenceLines: List<Int> = emptyList(),
    /** Half-open UTF-16 anchor `[startOffset, endOffset)` inside the current material text file, or -1 if unanchored. */
    val startOffset: Int = -1,
    val endOffset: Int = -1,
    val errorMessage: String? = null,
    val revision: Long = 1L,
    val updatedAt: Long = 0L,
)

/** Describes one non-overlapping replacement `[start, end)` -> [newLength] on the prior text, for accurate range remapping. */
@Serializable
data class DistillTextReplacement(
    val start: Int,
    val end: Int,
    val newLength: Int,
)

@Serializable
data class DistillMaterial(
    val id: String,
    val styleId: String,
    val revision: Long,
    val title: String,
    val author: String,
    val fileName: String,
    /** `epub`, `text`, `markdown`, `html`, `docx`, `doc` or `pdf`. */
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
    /** Assigned target block IDs; in assigned mode, empty means unassigned (not sent). */
    val blockIds: List<String> = emptyList(),
    /** Reading scope sampling settings persisted on this material. */
    val sampling: DistillSampling = DistillSampling(),
    /** User-excluded half-open UTF-16 ranges inside the current text file. */
    val excluded: List<DistillTextRange> = emptyList(),
    /** 0-based display and processing order within the style. */
    val orderIndex: Int = 0,
    /** True when the `.orig` attachment (PDF binary or raw encoded text) exists on disk. */
    val originalAvailable: Boolean = false,
    /** True when a pre-refine recovery snapshot and its immutable `.text` file are available. */
    val preRefineAvailable: Boolean = false,
    /** True when prior manual ranges or exclusions could not be accurately remapped after a rewrite. */
    val rangesNeedReview: Boolean = false,
    /** Count of PDF scan pages still pending OCR or retry (`pending`, `recognizing`, `failed`). */
    val pendingScanPages: Int = 0,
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

    /** Enables or disables this material without deactivating sibling materials. */
    @Serializable
    @SerialName("active")
    data class Active(val active: Boolean) : DistillMaterialEdit

    /** Moves this material to 0-based position [orderIndex] within its style. */
    @Serializable
    @SerialName("move")
    data class Move(val orderIndex: Int) : DistillMaterialEdit

    /** Assigns target block IDs for this material; in assigned mode, empty list means unassigned. */
    @Serializable
    @SerialName("blocks")
    data class Blocks(val blockIds: List<String>) : DistillMaterialEdit

    /** Updates sampling mode, parameters, or explicit sample ranges. */
    @Serializable
    @SerialName("sampling")
    data class Sampling(val sampling: DistillSampling) : DistillMaterialEdit

    /** Replaces user-excluded UTF-16 ranges on this material. */
    @Serializable
    @SerialName("exclude")
    data class Exclude(val ranges: List<DistillTextRange>) : DistillMaterialEdit

    /** Explicitly confirms reviewed sample and excluded ranges after a rewrite, clearing [DistillMaterial.rangesNeedReview]. */
    @Serializable
    @SerialName("confirm_ranges")
    data object ConfirmRanges : DistillMaterialEdit
}

sealed interface DistillMaterialResult {
    data class Updated(val material: DistillMaterial) : DistillMaterialResult

    /** Someone else changed it first; [current] is the version to continue from. */
    data class Conflict(val current: DistillMaterial) : DistillMaterialResult

    data object NotFound : DistillMaterialResult
}

sealed interface DistillMaterialRestoreResult {
    data class Restored(val material: DistillMaterial) : DistillMaterialRestoreResult

    /**
     * Either [baseRevision] was stale (`hasSubsequentEdits == false`) or manual proofreading /
     * text edits happened after refine (`hasSubsequentEdits == true`), requiring explicit confirmation.
     */
    data class Conflict(
        val current: DistillMaterial,
        val hasSubsequentEdits: Boolean = false,
    ) : DistillMaterialRestoreResult

    data object NoBackup : DistillMaterialRestoreResult

    data object BackupFileMissing : DistillMaterialRestoreResult

    data object NotFound : DistillMaterialRestoreResult
}

sealed interface DistillMaterialPageWriteResult {
    data class Updated(
        val material: DistillMaterial,
        val page: DistillMaterialPage,
    ) : DistillMaterialPageWriteResult

    /** A late OCR result was rejected because the page already holds manual proofreading. */
    data class ProtectedByManualCorrection(
        val material: DistillMaterial,
        val page: DistillMaterialPage,
    ) : DistillMaterialPageWriteResult

    data class Conflict(
        val material: DistillMaterial,
        val page: DistillMaterialPage?,
    ) : DistillMaterialPageWriteResult

    data object TextUnavailable : DistillMaterialPageWriteResult

    data object NotFound : DistillMaterialPageWriteResult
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
