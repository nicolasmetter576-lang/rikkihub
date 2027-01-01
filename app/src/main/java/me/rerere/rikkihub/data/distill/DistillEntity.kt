package me.rerere.rikkihub.data.distill

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Chunked UTF-16-safe text storage backing large block bodies, pasted source novels,
 * long templates, version snapshots, job outputs, candidates, and operation payloads
 * so no single SQLite row ever approaches Android's CursorWindow limit.
 */
@Entity(
    tableName = "distill_text_chunk",
    primaryKeys = ["blob_id", "chunk_index"],
)
data class DistillTextChunkEntity(
    @ColumnInfo("blob_id") val blobId: String,
    @ColumnInfo("chunk_index") val chunkIndex: Int,
    @ColumnInfo("start_offset") val startOffset: Int,
    @ColumnInfo("char_length") val charLength: Int,
    @ColumnInfo("content") val content: String,
)

@Entity(
    tableName = "distill_style",
    indices = [
        Index(value = ["deleted_at", "updated_at"]),
        Index(value = ["deleted_at", "manual_order"]),
        Index(value = ["favorite", "updated_at"]),
        Index("cover_id"),
        Index("active_job_id"),
        Index("template_snapshot_blob_id"),
        Index("supplement_blob_id"),
    ],
)
data class DistillStyleEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("revision", defaultValue = "1")
    val revision: Long = 1L,
    @ColumnInfo("name", defaultValue = "''")
    val name: String = "",
    @ColumnInfo("summary", defaultValue = "''")
    val summary: String = "",
    @ColumnInfo("effective_summary", defaultValue = "''")
    val effectiveSummary: String = "",
    @ColumnInfo("block_summaries_json", defaultValue = "'[]'")
    val blockSummariesJson: String = "[]",
    @ColumnInfo("source_meta_json", defaultValue = "'[]'")
    val sourceMetaJson: String = "[]",
    @ColumnInfo("tags_json", defaultValue = "'[]'")
    val tagsJson: String = "[]",
    @ColumnInfo("favorite", defaultValue = "0")
    val favorite: Boolean = false,
    @ColumnInfo("manual_order", defaultValue = "0")
    val manualOrder: Long = 0L,
    @ColumnInfo("cover_id")
    val coverId: String? = null,
    @ColumnInfo("current_source_id")
    val currentSourceId: String? = null,
    @ColumnInfo("current_source_version", defaultValue = "0")
    val currentSourceVersion: Long = 0L,
    @ColumnInfo("has_source_text", defaultValue = "0")
    val hasSourceText: Boolean = false,
    @ColumnInfo("has_style_content", defaultValue = "0")
    val hasStyleContent: Boolean = false,
    @ColumnInfo("selection_json")
    val selectionJson: String? = null,
    @ColumnInfo("template_id", defaultValue = "'builtin_brief'")
    val templateId: String = DistillTemplate.BUILTIN_BRIEF_ID,
    @ColumnInfo("template_snapshot_blob_id")
    val templateSnapshotBlobId: String? = null,
    @ColumnInfo("output_format_json")
    val outputFormatJson: String? = null,
    @ColumnInfo("supplement_blob_id")
    val supplementBlobId: String? = null,
    @ColumnInfo("model_config_json")
    val modelConfigJson: String? = null,
    @ColumnInfo("selected_block_ids_json")
    val selectedBlockIdsJson: String? = null,
    @ColumnInfo("extract_scope_mode", defaultValue = "'FULL'")
    val extractScopeMode: String = DistillExtractScopeMode.FULL.name,
    @ColumnInfo("extract_target_mode", defaultValue = "'FULL'")
    val extractTargetMode: String = DistillExtractTargetMode.FULL.name,
    @ColumnInfo("finalized_version_id")
    val finalizedVersionId: String? = null,
    @ColumnInfo("finalized_block_versions_json", defaultValue = "'{}'")
    val finalizedBlockVersionsJson: String = "{}",
    @ColumnInfo("has_unfinalized_changes", defaultValue = "0")
    val hasUnfinalizedChanges: Boolean = false,
    @ColumnInfo("active_job_id")
    val activeJobId: String? = null,
    @ColumnInfo("active_job_attempt", defaultValue = "0")
    val activeJobAttempt: Int = 0,
    @ColumnInfo("deleted_at")
    val deletedAt: Long? = null,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
    /** 炼丹炉出的稿，尚未存入文风库。 */
    @ColumnInfo("unfiled", defaultValue = "0")
    val unfiled: Boolean = false,
    /** 出自哪一炉，入库后保留。对应 distill_recipe.id，不设外键。 */
    @ColumnInfo("furnace_id")
    val furnaceId: String? = null,
)

@Entity(
    tableName = "distill_block",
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
        Index("block_key"),
        Index("content_blob_id"),
    ],
)
data class DistillBlockEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("style_id")
    val styleId: String,
    @ColumnInfo("block_key")
    val blockKey: String? = null,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("enabled", defaultValue = "1")
    val enabled: Boolean = true,
    @ColumnInfo("order_index", defaultValue = "0")
    val orderIndex: Int = 0,
    @ColumnInfo("content_blob_id", defaultValue = "''")
    val contentBlobId: String = "",
    @ColumnInfo("content_length", defaultValue = "0")
    val contentLength: Int = 0,
    @ColumnInfo("content_preview", defaultValue = "''")
    val contentPreview: String = "",
    @ColumnInfo("format_override_json")
    val formatOverrideJson: String? = null,
    @ColumnInfo("origin_json")
    val originJson: String? = null,
    @ColumnInfo("revision", defaultValue = "1")
    val revision: Long = 1L,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

@Entity(
    tableName = "distill_source",
    foreignKeys = [
        ForeignKey(
            entity = DistillStyleEntity::class,
            parentColumns = ["id"],
            childColumns = ["style_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("style_id"),
        Index("content_blob_id"),
    ],
)
data class DistillSourceEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("style_id")
    val styleId: String,
    @ColumnInfo("version", defaultValue = "1")
    val version: Long = 1L,
    @ColumnInfo("title", defaultValue = "''")
    val title: String = "",
    @ColumnInfo("content_blob_id", defaultValue = "''")
    val contentBlobId: String = "",
    @ColumnInfo("char_length", defaultValue = "0")
    val charLength: Int = 0,
    @ColumnInfo("sha256", defaultValue = "''")
    val sha256: String = "",
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

@Entity(
    tableName = "distill_version",
    foreignKeys = [
        ForeignKey(
            entity = DistillStyleEntity::class,
            parentColumns = ["id"],
            childColumns = ["style_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["style_id", "version_number"], unique = true),
        Index(value = ["style_id", "created_at"]),
        Index("cover_id"),
        Index("payload_blob_id"),
    ],
)
data class DistillVersionEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("style_id")
    val styleId: String,
    @ColumnInfo("version_number")
    val versionNumber: Int,
    @ColumnInfo("name", defaultValue = "''")
    val name: String = "",
    @ColumnInfo("kind")
    val kind: String,
    @ColumnInfo("is_finalized", defaultValue = "0")
    val isFinalized: Boolean = false,
    @ColumnInfo("finalized_block_ids_json")
    val finalizedBlockIdsJson: String? = null,
    @ColumnInfo("cover_id")
    val coverId: String? = null,
    @ColumnInfo("source_job_id")
    val sourceJobId: String? = null,
    @ColumnInfo("payload_blob_id")
    val payloadBlobId: String,
    @ColumnInfo("created_at")
    val createdAt: Long,
)

@Entity(
    tableName = "distill_template",
    indices = [
        Index(value = ["deleted_at", "updated_at"]),
        Index("payload_blob_id"),
    ],
)
data class DistillTemplateEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("name")
    val name: String,
    @ColumnInfo("tier")
    val tier: String,
    @ColumnInfo("base_built_in_id")
    val baseBuiltInId: String? = null,
    @ColumnInfo("revision", defaultValue = "1")
    val revision: Long = 1L,
    @ColumnInfo("payload_blob_id")
    val payloadBlobId: String,
    @ColumnInfo("deleted_at")
    val deletedAt: Long? = null,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

@Entity(tableName = "distill_config")
data class DistillConfigEntity(
    @PrimaryKey
    @ColumnInfo("config_key")
    val configKey: String,
    @ColumnInfo("revision", defaultValue = "1")
    val revision: Long = 1L,
    @ColumnInfo("payload_json")
    val payloadJson: String,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

@Entity(
    tableName = "distill_job",
    foreignKeys = [
        ForeignKey(
            entity = DistillStyleEntity::class,
            parentColumns = ["id"],
            childColumns = ["style_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["operation_id"], unique = true),
        Index(value = ["style_id", "updated_at"]),
        Index(value = ["status", "updated_at"]),
        Index("source_blob_id"),
        Index("template_snapshot_blob_id"),
        Index("streaming_preview_blob_id"),
        Index("output_blob_id"),
    ],
)
data class DistillJobEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("style_id")
    val styleId: String,
    @ColumnInfo("operation_id")
    val operationId: String,
    @ColumnInfo("attempt", defaultValue = "1")
    val attempt: Int = 1,
    @ColumnInfo("seq", defaultValue = "1")
    val seq: Long = 1L,
    @ColumnInfo("process_token", defaultValue = "''")
    val processToken: String = "",
    @ColumnInfo("restore_generation", defaultValue = "''")
    val restoreGeneration: String = "",
    @ColumnInfo("status")
    val status: String,
    @ColumnInfo("pause_requested", defaultValue = "0")
    val pauseRequested: Boolean = false,
    @ColumnInfo("stop_requested", defaultValue = "0")
    val stopRequested: Boolean = false,
    @ColumnInfo("target_style_revision", defaultValue = "1")
    val targetStyleRevision: Long = 1L,
    @ColumnInfo("is_first_extract", defaultValue = "0")
    val isFirstExtract: Boolean = false,
    @ColumnInfo("source_id")
    val sourceId: String? = null,
    @ColumnInfo("source_version", defaultValue = "0")
    val sourceVersion: Long = 0L,
    @ColumnInfo("source_blob_id")
    val sourceBlobId: String? = null,
    @ColumnInfo("selection_json")
    val selectionJson: String? = null,
    @ColumnInfo("template_id")
    val templateId: String? = null,
    @ColumnInfo("template_snapshot_blob_id")
    val templateSnapshotBlobId: String? = null,
    @ColumnInfo("expected_blocks_json", defaultValue = "'[]'")
    val expectedBlocksJson: String = "[]",
    @ColumnInfo("model_config_json", defaultValue = "'{}'")
    val modelConfigJson: String = "{}",
    @ColumnInfo("streaming_preview_blob_id")
    val streamingPreviewBlobId: String? = null,
    @ColumnInfo("output_blob_id")
    val outputBlobId: String? = null,
    @ColumnInfo("candidate_id")
    val candidateId: String? = null,
    @ColumnInfo("input_receipt_status", defaultValue = "'NOT_APPLICABLE'")
    val inputReceiptStatus: String = DistillReceiptStatus.NOT_APPLICABLE.name,
    @ColumnInfo("input_total_bytes")
    val inputTotalBytes: Long? = null,
    @ColumnInfo("input_retained_bytes")
    val inputRetainedBytes: Long? = null,
    @ColumnInfo("finish_reason_raw")
    val finishReasonRaw: String? = null,
    @ColumnInfo("stop_reason")
    val stopReason: String? = null,
    @ColumnInfo("output_confirmed", defaultValue = "0")
    val outputConfirmed: Boolean = false,
    @ColumnInfo("usage_json", defaultValue = "'{}'")
    val usageJson: String = "{}",
    @ColumnInfo("error_code")
    val errorCode: String? = null,
    @ColumnInfo("error_http_status")
    val errorHttpStatus: Int? = null,
    @ColumnInfo("applied_to_style", defaultValue = "0")
    val appliedToStyle: Boolean = false,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
    @ColumnInfo("finished_at")
    val finishedAt: Long? = null,
)

@Entity(
    tableName = "distill_job_preview",
    foreignKeys = [
        ForeignKey(
            entity = DistillJobEntity::class,
            parentColumns = ["id"],
            childColumns = ["job_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("preview_blob_id"),
    ],
)
data class DistillJobPreviewEntity(
    @PrimaryKey
    @ColumnInfo("job_id")
    val jobId: String,
    @ColumnInfo("attempt")
    val attempt: Int,
    @ColumnInfo("restore_generation")
    val restoreGeneration: String,
    @ColumnInfo("process_token")
    val processToken: String,
    @ColumnInfo("seq")
    val seq: Long,
    @ColumnInfo("preview_blob_id")
    val previewBlobId: String,
    @ColumnInfo("usage_json")
    val usageJson: String,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

@Entity(
    tableName = "distill_candidate",
    foreignKeys = [
        ForeignKey(
            entity = DistillStyleEntity::class,
            parentColumns = ["id"],
            childColumns = ["style_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["style_id", "created_at"]),
        Index("job_id"),
        Index("raw_text_blob_id"),
        Index("payload_blob_id"),
    ],
)
data class DistillCandidateEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("style_id")
    val styleId: String,
    @ColumnInfo("job_id")
    val jobId: String? = null,
    @ColumnInfo("attempt", defaultValue = "1")
    val attempt: Int = 1,
    @ColumnInfo("base_style_revision", defaultValue = "0")
    val baseStyleRevision: Long = 0L,
    @ColumnInfo("status")
    val status: String,
    @ColumnInfo("is_complete_output", defaultValue = "1")
    val isCompleteOutput: Boolean = true,
    @ColumnInfo("raw_text_blob_id", defaultValue = "''")
    val rawTextBlobId: String = "",
    @ColumnInfo("payload_blob_id")
    val payloadBlobId: String,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

@Entity(
    tableName = "distill_operation",
    indices = [
        Index(value = ["domain", "target_id", "created_at"]),
        Index("created_at"),
        Index("payload_blob_id"),
    ],
)
data class DistillOperationEntity(
    @PrimaryKey
    @ColumnInfo("operation_id")
    val operationId: String,
    @ColumnInfo("domain")
    val domain: String,
    @ColumnInfo("target_id")
    val targetId: String,
    @ColumnInfo("restore_generation", defaultValue = "''")
    val restoreGeneration: String = "",
    @ColumnInfo("settings_restore_generation", defaultValue = "''")
    val settingsRestoreGeneration: String = "",
    @ColumnInfo("fingerprint", defaultValue = "''")
    val fingerprint: String = "",
    @ColumnInfo("status")
    val status: String,
    @ColumnInfo("payload_blob_id", defaultValue = "''")
    val payloadBlobId: String = "",
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)

@Entity(
    tableName = "distill_draft_recovery",
    primaryKeys = ["style_id", "client_key"],
    indices = [
        Index("client_key"),
        Index("updated_at"),
        Index("payload_blob_id"),
    ],
)
data class DistillDraftRecoveryEntity(
    @ColumnInfo("style_id")
    val styleId: String,
    @ColumnInfo("client_key")
    val clientKey: String,
    @ColumnInfo("base_revision", defaultValue = "0")
    val baseRevision: Long = 0L,
    @ColumnInfo("pending_operation_id")
    val pendingOperationId: String? = null,
    @ColumnInfo("payload_blob_id")
    val payloadBlobId: String,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)
