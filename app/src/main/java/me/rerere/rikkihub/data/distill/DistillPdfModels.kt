package me.rerere.rikkihub.data.distill

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.ocr.OfflineOcrModelSpec
import kotlin.uuid.Uuid

object DistillPdfErrorCodes {
    const val MATERIAL_NOT_FOUND = "material_not_found"
    const val NOT_PDF_MATERIAL = "not_pdf_material"
    const val PAGE_NOT_FOUND = "page_not_found"
    const val ORIGINAL_MISSING = "original_missing"
    const val ORIGINAL_INVALID = "original_invalid"
    const val PDF_ENCRYPTED = "pdf_encrypted"
    const val PDF_DAMAGED = "pdf_damaged"
    const val OCR_MODEL_NOT_INSTALLED = "ocr_model_not_installed"
    const val OCR_MODEL_DOWNLOADING = "ocr_model_downloading"
    const val OCR_ALREADY_RUNNING = "ocr_already_running"
    const val OCR_NOT_RUNNING = "ocr_not_running"
    const val REVISION_CONFLICT = "material_conflict"
    const val PAGE_REVISION_CONFLICT = "page_conflict"
    const val PROTECTED_BY_MANUAL_CORRECTION = "protected_by_manual_correction"
    const val TEXT_UNAVAILABLE = "text_unavailable"
    const val INVALID_STATUS = "invalid_status"
    const val PAGE_RENDER_FAILED = "page_render_failed"
    const val OCR_FAILED = "ocr_failed"
}

@Serializable
enum class DistillPdfOcrModelStateKind {
    @SerialName("not_installed")
    NOT_INSTALLED,

    @SerialName("downloading")
    DOWNLOADING,

    @SerialName("verifying")
    VERIFYING,

    @SerialName("ready")
    READY,

    @SerialName("error")
    ERROR,
}

@Serializable
data class DistillPdfOcrModelStatus(
    val state: DistillPdfOcrModelStateKind,
    val packVersion: String = OfflineOcrModelSpec.PACK_VERSION,
    val expectedDownloadBytes: Long = OfflineOcrModelSpec.totalExpectedBytes,
    val installedBytes: Long? = null,
    val progress: Float = 0f,
    val currentFileIndex: Int = 0,
    val totalFiles: Int = OfflineOcrModelSpec.FILES.size,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = OfflineOcrModelSpec.totalExpectedBytes,
    /** Lowercase `network`, `checksum_mismatch`, `storage`, or `cancelled` when [state] is `error`. */
    val errorReason: String? = null,
    val errorDetail: String? = null,
) {
    val isReady: Boolean
        get() = state == DistillPdfOcrModelStateKind.READY
}

@Serializable
enum class DistillPdfRunStatus {
    @SerialName("idle")
    IDLE,

    @SerialName("running")
    RUNNING,

    @SerialName("pausing")
    PAUSING,

    @SerialName("paused")
    PAUSED,

    @SerialName("stopping")
    STOPPING,

    @SerialName("stopped")
    STOPPED,

    @SerialName("completed")
    COMPLETED,

    @SerialName("failed")
    FAILED;

    val isActive: Boolean
        get() = this == RUNNING || this == PAUSING || this == STOPPING
}

@Serializable
data class DistillPdfRunState(
    val materialId: String,
    val operationId: String? = null,
    val seq: Long = 0L,
    val status: DistillPdfRunStatus = DistillPdfRunStatus.IDLE,
    val pauseRequested: Boolean = false,
    val stopRequested: Boolean = false,
    /** 1-based PDF page number currently being recognized, or null when idle/finished. */
    val currentPage: Int? = null,
    /** Ordered 1-based PDF page numbers targeted by the current or most recent run. */
    val targetPages: List<Int> = emptyList(),
    val completedInRun: Int = 0,
    val failedInRun: Int = 0,
    val skippedInRun: Int = 0,
    val totalInRun: Int = 0,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val updatedAt: Long = 0L,
)

/**
 * Normalized `[0, 1]` bounding box for a low-confidence recognized line on a PDF page.
 * [lineIndex] is 0-based and matches the `\n`-separated lines of [DistillMaterialPage.text].
 */
@Serializable
data class DistillPdfLineBox(
    val lineIndex: Int,
    val confidence: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

/** Lightweight per-page projection suitable for polling and page lists (never embeds full page text). */
@Serializable
data class DistillPdfPageSummary(
    /** 1-based PDF page number. */
    val pageNumber: Int,
    /** One of [DistillMaterialPageStatus] values (`pending`, `recognizing`, `recognized`, `corrected`, `failed`, `skipped`). */
    val status: String,
    val charLength: Int,
    /** First characters of recognized/corrected text for quick scanning. */
    val preview: String,
    val lowConfidenceCount: Int,
    /** 0-based line indices inside this page's text marked low confidence. */
    val lowConfidenceLines: List<Int> = emptyList(),
    val hasAnchor: Boolean,
    val startOffset: Int,
    val endOffset: Int,
    /** True when persisted page text has not yet been rebuilt into the material `.text` file. */
    val needsTextSync: Boolean = false,
    val errorMessage: String? = null,
    val revision: Long,
    val updatedAt: Long,
)

/** On-demand single-page detail for side-by-side manual proofreading. */
@Serializable
data class DistillPdfPageDetail(
    val materialId: String,
    val materialRevision: Long,
    val originalAvailable: Boolean,
    val page: DistillMaterialPage,
    /** Optional normalized bounding boxes cached in-memory for low-confidence lines of this page revision. */
    val lowConfidenceBoxes: List<DistillPdfLineBox> = emptyList(),
    val needsTextSync: Boolean = false,
    val run: DistillPdfRunState,
)

/** Overall PDF OCR and proofreading status for a material (never embeds full book text or disk paths). */
@Serializable
data class DistillPdfState(
    val materialId: String,
    val styleId: String,
    val materialRevision: Long,
    val materialTitle: String,
    val originalAvailable: Boolean,
    val textAvailable: Boolean,
    val rangesNeedReview: Boolean = false,
    val totalPdfPages: Int? = null,
    val scanPageCount: Int,
    val pendingCount: Int,
    val recognizedCount: Int,
    val correctedCount: Int,
    val failedCount: Int,
    val skippedCount: Int,
    val lowConfidencePageCount: Int,
    val unsyncedPageCount: Int,
    /** Ordered 1-based page numbers still pending recognition or failed (`pending`, `recognizing`, `failed`). */
    val missingPages: List<Int> = emptyList(),
    val canResume: Boolean,
    val model: DistillPdfOcrModelStatus,
    val run: DistillPdfRunState,
    val pages: List<DistillPdfPageSummary> = emptyList(),
)

@Serializable
data class DistillPdfStartOcrParams(
    val operationId: String = Uuid.random().toString(),
    /** Optional explicit 1-based page numbers to process; null or empty processes all `pending` and `failed` pages. */
    val pageNumbers: List<Int>? = null,
    /** When true and [pageNumbers] is null/empty, only retries `failed` pages. */
    val retryFailedOnly: Boolean = false,
    /** When true, allows re-running OCR on already `recognized` pages. */
    val includeRecognized: Boolean = false,
    /** When true, allows re-running OCR on manually `corrected` pages (defaults to false to protect manual work). */
    val includeCorrected: Boolean = false,
    /** Lines with minimum block confidence below this threshold are marked low confidence. */
    val lowConfidenceThreshold: Float = DEFAULT_LOW_CONFIDENCE_THRESHOLD,
) {
    companion object {
        const val DEFAULT_LOW_CONFIDENCE_THRESHOLD = 0.85f
    }
}

@Serializable
data class DistillPdfControlParams(
    val operationId: String = Uuid.random().toString(),
    val expectedSeq: Long? = null,
)

@Serializable
data class DistillPdfProofreadParams(
    val operationId: String = Uuid.random().toString(),
    /** Material revision last seen by the caller; required for optimistic concurrency protection. */
    val baseRevision: Long,
    /** Optional page revision last seen by the caller for fine-grained single-page conflict detection. */
    val basePageRevision: Long? = null,
    val text: String,
    /** One of `corrected` (default) or `skipped`. */
    val status: String = DistillMaterialPageStatus.CORRECTED,
)

@Serializable
data class DistillPdfRebuildParams(
    val operationId: String = Uuid.random().toString(),
    /** Optional expected material revision; when null, rebuilds against the latest revision. */
    val baseRevision: Long? = null,
)

@Serializable
enum class DistillPdfImageFormat(val mimeType: String) {
    @SerialName("jpeg")
    JPEG("image/jpeg"),

    @SerialName("webp")
    WEBP("image/webp"),

    @SerialName("png")
    PNG("image/png"),
}

data class DistillPdfPageImage(
    val materialId: String,
    val pageNumber: Int,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val pageWidthPt: Float,
    val pageHeightPt: Float,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DistillPdfPageImage) return false
        return materialId == other.materialId &&
            pageNumber == other.pageNumber &&
            mimeType == other.mimeType &&
            width == other.width &&
            height == other.height &&
            pageWidthPt == other.pageWidthPt &&
            pageHeightPt == other.pageHeightPt &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = materialId.hashCode()
        result = 31 * result + pageNumber
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + pageWidthPt.hashCode()
        result = 31 * result + pageHeightPt.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

sealed interface DistillPdfStartResult {
    data class Accepted(
        val state: DistillPdfState,
        /** True if a background OCR loop was started; false when no pages required recognition. */
        val started: Boolean,
        val reusedExisting: Boolean = false,
    ) : DistillPdfStartResult

    data class Rejected(
        val errorCode: String,
        val state: DistillPdfState? = null,
        val model: DistillPdfOcrModelStatus? = null,
        val message: String? = null,
    ) : DistillPdfStartResult
}

sealed interface DistillPdfControlResult {
    data class Updated(val state: DistillPdfState) : DistillPdfControlResult

    data class Conflict(
        val errorCode: String,
        val state: DistillPdfState,
    ) : DistillPdfControlResult

    data class NotFound(val materialId: String) : DistillPdfControlResult
}

sealed interface DistillPdfProofreadResult {
    data class Updated(
        val material: DistillMaterial,
        val page: DistillMaterialPage,
        val state: DistillPdfState,
        val reusedExisting: Boolean = false,
    ) : DistillPdfProofreadResult

    data class Conflict(
        val errorCode: String,
        val currentMaterial: DistillMaterial,
        val currentPage: DistillMaterialPage?,
        val state: DistillPdfState,
    ) : DistillPdfProofreadResult

    data class Rejected(
        val errorCode: String,
        val message: String? = null,
    ) : DistillPdfProofreadResult

    data class NotFound(val materialId: String) : DistillPdfProofreadResult
}

sealed interface DistillPdfRebuildResult {
    data class Updated(
        val material: DistillMaterial,
        val state: DistillPdfState,
        val appliedPages: Int,
    ) : DistillPdfRebuildResult

    data class NoChanges(
        val material: DistillMaterial,
        val state: DistillPdfState,
    ) : DistillPdfRebuildResult

    data class Conflict(
        val errorCode: String,
        val currentMaterial: DistillMaterial,
        val state: DistillPdfState,
    ) : DistillPdfRebuildResult

    data class Rejected(
        val errorCode: String,
        val message: String? = null,
    ) : DistillPdfRebuildResult

    data class NotFound(val materialId: String) : DistillPdfRebuildResult
}

sealed interface DistillPdfImageResult {
    data class Ready(val image: DistillPdfPageImage) : DistillPdfImageResult

    data class OriginalMissing(val materialId: String) : DistillPdfImageResult

    data class InvalidPage(
        val materialId: String,
        val pageNumber: Int,
        val totalPages: Int,
    ) : DistillPdfImageResult

    data class Failed(
        val errorCode: String,
        val message: String? = null,
    ) : DistillPdfImageResult

    data class NotFound(val materialId: String) : DistillPdfImageResult
}

sealed interface DistillPdfAttachOriginalResult {
    data class Updated(
        val material: DistillMaterial,
        val state: DistillPdfState,
    ) : DistillPdfAttachOriginalResult

    data class Conflict(val currentMaterial: DistillMaterial) : DistillPdfAttachOriginalResult

    data class Rejected(
        val errorCode: String,
        val message: String? = null,
    ) : DistillPdfAttachOriginalResult

    data class NotFound(val materialId: String) : DistillPdfAttachOriginalResult
}
