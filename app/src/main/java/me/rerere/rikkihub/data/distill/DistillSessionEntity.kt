package me.rerere.rikkihub.data.distill

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** 一次可继续的炼制会话。轻量元数据放列中，分型状态放 `state_blob_id`。 */
@Entity(
    tableName = "distill_session",
    indices = [
        Index(value = ["method", "deleted_at", "updated_at"]),
        Index("state_blob_id"),
    ],
)
data class DistillSessionEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("method")
    val method: String,
    @ColumnInfo("title", defaultValue = "''")
    val title: String = "",
    @ColumnInfo("revision", defaultValue = "1")
    val revision: Long = 1L,
    @ColumnInfo("seq", defaultValue = "1")
    val seq: Long = 1L,
    @ColumnInfo("active_run_id")
    val activeRunId: String? = null,
    @ColumnInfo("state_blob_id", defaultValue = "''")
    val stateBlobId: String = "",
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
    @ColumnInfo("deleted_at")
    val deletedAt: Long? = null,
)

/** 会话内的一份不可变材料、一次外发尝试或一项本地成果。 */
@Entity(
    tableName = "distill_session_step",
    foreignKeys = [
        ForeignKey(
            entity = DistillSessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["session_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["session_id", "run_id", "unit_key", "attempt"], unique = true),
        Index(value = ["session_id", "created_at"]),
        Index(value = ["status", "process_token"]),
        Index("input_blob_id"),
        Index("output_blob_id"),
    ],
)
data class DistillSessionStepEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: String,
    @ColumnInfo("session_id")
    val sessionId: String,
    @ColumnInfo("run_id")
    val runId: String,
    @ColumnInfo("unit_key")
    val unitKey: String,
    @ColumnInfo("attempt", defaultValue = "1")
    val attempt: Int = 1,
    @ColumnInfo("kind")
    val kind: String,
    @ColumnInfo("status")
    val status: String,
    @ColumnInfo("base_revision", defaultValue = "0")
    val baseRevision: Long = 0L,
    @ColumnInfo("seq", defaultValue = "0")
    val seq: Long = 0L,
    @ColumnInfo("input_blob_id")
    val inputBlobId: String? = null,
    @ColumnInfo("output_blob_id")
    val outputBlobId: String? = null,
    @ColumnInfo("referenced_files_json", defaultValue = "'[]'")
    val referencedFilesJson: String = "[]",
    @ColumnInfo("process_token")
    val processToken: String? = null,
    @ColumnInfo("restore_generation", defaultValue = "''")
    val restoreGeneration: String = "",
    @ColumnInfo("error_code")
    val errorCode: String? = null,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
)
