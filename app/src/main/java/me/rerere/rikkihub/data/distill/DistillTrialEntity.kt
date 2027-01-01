package me.rerere.rikkihub.data.distill

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "distill_trial_task",
    foreignKeys = [ForeignKey(
        entity = DistillStyleEntity::class, parentColumns = ["id"], childColumns = ["style_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("style_id"), Index("body_blob_id")],
)
data class DistillTrialTaskEntity(
    @PrimaryKey val id: String,
    @ColumnInfo("style_id") val styleId: String?,
    @ColumnInfo("body_blob_id") val bodyBlobId: String,
    val revision: Long,
    val deleted: Boolean,
)

@Entity(
    tableName = "distill_reading_sample",
    foreignKeys = [ForeignKey(
        entity = DistillStyleEntity::class, parentColumns = ["id"], childColumns = ["style_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("style_id", "order_index"), Index("body_blob_id")],
)
data class DistillReadingSampleEntity(
    @PrimaryKey val id: String,
    @ColumnInfo("style_id") val styleId: String,
    @ColumnInfo("body_blob_id") val bodyBlobId: String,
    @ColumnInfo("order_index") val orderIndex: Int,
    @ColumnInfo("is_default") val isDefault: Boolean,
    val revision: Long,
    val deleted: Boolean,
)

@Entity(
    tableName = "distill_trial_group",
    foreignKeys = [ForeignKey(
        entity = DistillStyleEntity::class, parentColumns = ["id"], childColumns = ["style_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("style_id", "updated_at"), Index("condition_blob_id"), Index("adjustment_blob_id")],
)
data class DistillTrialGroupEntity(
    @PrimaryKey val id: String,
    @ColumnInfo("style_id") val styleId: String,
    val title: String,
    @ColumnInfo("condition_blob_id") val conditionBlobId: String,
    val revision: Long,
    val status: String,
    @ColumnInfo("work_id") val workId: String,
    @ColumnInfo("updated_at") val updatedAt: Long,
    @ColumnInfo("error_code") val errorCode: String? = null,
    @ColumnInfo("candidate_id") val candidateId: String? = null,
    @ColumnInfo("adjustment_blob_id") val adjustmentBlobId: String? = null,
) {
    fun summary() = DistillTrialSummary(id, styleId, title, revision, status, updatedAt, errorCode)
}

@Entity(
    tableName = "distill_trial_question",
    primaryKeys = ["group_id", "question_id"],
    foreignKeys = [ForeignKey(
        entity = DistillTrialGroupEntity::class, parentColumns = ["id"], childColumns = ["group_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("group_id", "ordinal", unique = true), Index("input_blob_id")],
)
data class DistillTrialQuestionEntity(
    @ColumnInfo("group_id") val groupId: String,
    @ColumnInfo("question_id") val questionId: String,
    val ordinal: Int,
    @ColumnInfo("input_blob_id") val inputBlobId: String,
)

@Entity(
    tableName = "distill_trial_round",
    foreignKeys = [ForeignKey(
        entity = DistillTrialGroupEntity::class, parentColumns = ["id"], childColumns = ["group_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("group_id", "ordinal", unique = true), Index("plan_blob_id")],
)
data class DistillTrialRoundEntity(
    @PrimaryKey val id: String,
    @ColumnInfo("group_id") val groupId: String,
    val ordinal: Int,
    @ColumnInfo("parent_round_id") val parentRoundId: String?,
    @ColumnInfo("plan_blob_id") val planBlobId: String,
    @ColumnInfo("candidate_id") val candidateId: String?,
)

@Entity(
    tableName = "distill_trial_piece",
    foreignKeys = [ForeignKey(
        entity = DistillTrialRoundEntity::class, parentColumns = ["id"], childColumns = ["round_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("round_id", "question_id", unique = true), Index("output_blob_id")],
)
data class DistillTrialPieceEntity(
    @PrimaryKey val id: String,
    @ColumnInfo("round_id") val roundId: String,
    @ColumnInfo("question_id") val questionId: String,
    val status: String,
    @ColumnInfo("review_revision") val reviewRevision: Long = 0,
    @ColumnInfo("output_blob_id") val outputBlobId: String = "",
    @ColumnInfo("error_code") val errorCode: String? = null,
    @ColumnInfo("usage_json") val usageJson: String = "{}",
    @ColumnInfo("receipt_json") val receiptJson: String = "{}",
)

@Entity(
    tableName = "distill_trial_note",
    foreignKeys = [ForeignKey(
        entity = DistillTrialPieceEntity::class, parentColumns = ["id"], childColumns = ["piece_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    primaryKeys = ["piece_id", "note_id"],
    indices = [Index("payload_blob_id")],
)
data class DistillTrialNoteEntity(
    @ColumnInfo("piece_id") val pieceId: String,
    @ColumnInfo("note_id") val noteId: String,
    @ColumnInfo("payload_blob_id") val payloadBlobId: String,
    val ordinal: Int,
)
