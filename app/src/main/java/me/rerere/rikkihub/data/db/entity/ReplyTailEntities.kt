package me.rerere.rikkihub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

@Entity(
    tableName = "reply_tail",
    primaryKeys = ["conversation_id", "tail_id"],
    indices = [Index("conversation_id", "anchor_node_id")],
    foreignKeys = [ForeignKey(
        entity = ConversationEntity::class,
        parentColumns = ["id"],
        childColumns = ["conversation_id"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class ReplyTailEntity(
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("tail_id") val tailId: String,
    @ColumnInfo("anchor_node_id") val anchorNodeId: String,
    @ColumnInfo("last_answer_id") val lastAnswerId: String,
    // null 表示锚点选中了这条后文，即使锚点本身已随祖先收起。0 表示收起的空后文。
    @ColumnInfo("parked_count") val parkedCount: Int?,
    @ColumnInfo("paired_question_node_id") val pairedQuestionNodeId: String? = null,
    @ColumnInfo("paired_question_id") val pairedQuestionId: String? = null,
    @ColumnInfo("local_source_key") val localSourceKey: String? = null,
    @ColumnInfo("undo_token") val undoToken: String? = null,
    @ColumnInfo("expires_at") val expiresAt: Long? = null,
)

@Entity(
    tableName = "reply_choice",
    primaryKeys = ["conversation_id", "anchor_node_id", "answer_id"],
    indices = [Index("conversation_id", "tail_id")],
    foreignKeys = [ForeignKey(
        entity = ReplyTailEntity::class,
        parentColumns = ["conversation_id", "tail_id"],
        childColumns = ["conversation_id", "tail_id"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class ReplyChoiceEntity(
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("anchor_node_id") val anchorNodeId: String,
    @ColumnInfo("answer_id") val answerId: String,
    @ColumnInfo("tail_id") val tailId: String,
)

@Entity(
    tableName = "reply_tail_node",
    primaryKeys = ["conversation_id", "node_id"],
    indices = [Index("conversation_id", "tail_id", "ordinal", unique = true)],
    foreignKeys = [ForeignKey(
        entity = ReplyTailEntity::class,
        parentColumns = ["conversation_id", "tail_id"],
        childColumns = ["conversation_id", "tail_id"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class ReplyTailNodeEntity(
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("node_id") val nodeId: String,
    @ColumnInfo("tail_id") val tailId: String,
    val ordinal: Int,
)

@Entity(
    tableName = "reply_turn",
    primaryKeys = ["conversation_id", "operation_id"],
    indices = [Index("conversation_id", "reply_id")],
    foreignKeys = [ForeignKey(
        entity = ConversationEntity::class,
        parentColumns = ["id"],
        childColumns = ["conversation_id"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class ReplyTurnEntity(
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("operation_id") val operationId: String,
    val generation: Long,
    @ColumnInfo("reply_epoch") val replyEpoch: Long,
    @ColumnInfo("path_stamp") val pathStamp: String,
    @ColumnInfo("target_stamp") val targetStamp: String,
    @ColumnInfo("clicked_id") val clickedId: String,
    @ColumnInfo("question_node_id") val questionNodeId: String,
    @ColumnInfo("question_id") val questionId: String,
    @ColumnInfo("anchor_node_id") val anchorNodeId: String,
    @ColumnInfo("from_answer_id") val fromAnswerId: String,
    @ColumnInfo("reply_id") val replyId: String,
    @ColumnInfo("replacement_question_id") val replacementQuestionId: String? = null,
    @ColumnInfo("attempt_id") val attemptId: String? = null,
)

@Entity(
    tableName = "reply_context_part",
    primaryKeys = ["conversation_id", "tail_id", "kind", "subject_id", "part_no"],
    foreignKeys = [ForeignKey(
        entity = ReplyTailEntity::class,
        parentColumns = ["conversation_id", "tail_id"],
        childColumns = ["conversation_id", "tail_id"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class ReplyContextPartEntity(
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("tail_id") val tailId: String,
    val kind: String,
    @ColumnInfo("subject_id") val subjectId: String,
    @ColumnInfo("part_no") val partNo: Int,
    val data: ByteArray,
    @ColumnInfo("total_bytes") val totalBytes: Int? = null,
    val sha256: String? = null,
)
