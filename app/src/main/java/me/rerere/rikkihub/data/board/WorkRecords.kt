package me.rerere.rikkihub.data.board

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.utils.JsonInstant

@Serializable
enum class WorkStatus {
    QUEUED, RUNNING, SLEEPING, PAUSED, STOPPING, STOPPED, COMPLETED, FAILED, INTERRUPTED, UNKNOWN;

    val terminal: Boolean get() = this == STOPPED || this == COMPLETED || this == FAILED
}

@Serializable
enum class WorkAction { STOP, STOP_TREE, DETACH, PAUSE, RESUME, WAKE, RETRY }

@Serializable
enum class WorkKind { RESULT, MESSAGE, QUESTION, REPLY, WAKE, INSTRUCTION }

@Serializable
enum class WorkCoverage { UNKNOWN, FULL, REFERENCE, PARTIAL, UNAVAILABLE }

@Serializable
enum class WorkStage { PENDING, CLAIMED, SENT, RECEIVED, AWAKE, PROCESSED, FAILED, UNKNOWN, DISCARDED }

object WorkIds {
    @TypeConverter
    fun encode(ids: List<String>): String = JsonInstant.encodeToString(ids)

    @TypeConverter
    fun decode(ids: String): List<String> = JsonInstant.decodeFromString(ids)
}

// A chat may be materialized after its first turn, or be replaced during import. Only an
// explicit deletion releases the work records. Published documents have their own lifetime.
@Serializable
@Entity(
    tableName = "work_task",
    indices = [
        Index(value = ["conversation_id", "operation_key"], unique = true),
        Index(value = ["status", "updated_at"]),
    ],
)
@TypeConverters(WorkIds::class)
data class WorkTask(
    @PrimaryKey val id: String,
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("operation_key") val operationKey: String,
    @ColumnInfo("request_hash") val requestHash: String,
    val anchor: String,
    val role: String,
    val label: String,
    val backend: String,
    @ColumnInfo("context_key") val contextKey: String,
    val payload: String,
    @ColumnInfo("auto_wake") val autoWake: Boolean,
    val independent: Boolean,
    @ColumnInfo("parent_id") val parentId: String?,
    @ColumnInfo("control_parent_id") val controlParentId: String?,
    @ColumnInfo("input_id") val inputId: String,
    @ColumnInfo("created_at") val createdAt: Long,
    @ColumnInfo("updated_at") val updatedAt: Long = createdAt,
    val status: WorkStatus = WorkStatus.QUEUED,
    val attempt: Int = 0,
    val lease: String? = null,
    val revision: Long = 0,
    @ColumnInfo("goal_revision") val goalRevision: Long = 0,
    @ColumnInfo("wait_ids") val waitIds: List<String> = emptyList(),
    @ColumnInfo("wait_any") val waitAny: Boolean = false,
    @ColumnInfo("question_id") val questionId: String? = null,
    @ColumnInfo("pause_requested") val pauseRequested: Boolean = false,
    @ColumnInfo("resume_status") val resumeStatus: WorkStatus? = null,
    @ColumnInfo("result_id") val resultId: String? = null,
    @ColumnInfo("draft_id") val draftId: String? = null,
    @ColumnInfo("checkpoint_sequence") val checkpointSequence: Long = Long.MIN_VALUE,
    val error: String? = null,
)

@Serializable
@Entity(
    tableName = "work_attempt",
    primaryKeys = ["task_id", "attempt"],
    foreignKeys = [
        ForeignKey(WorkTask::class, ["id"], ["task_id"], onDelete = ForeignKey.CASCADE),
    ],
)
@TypeConverters(WorkIds::class)
data class WorkAttempt(
    @ColumnInfo("task_id") val taskId: String,
    val attempt: Int,
    val lease: String,
    @ColumnInfo("started_at") val startedAt: Long,
    @ColumnInfo("session_id") val sessionId: String? = null,
    @ColumnInfo("history_id") val historyId: String? = null,
    val steps: Int = 0,
    val tokens: Long? = null,
    val cost: Double? = null,
    @ColumnInfo("connection_id") val connectionId: String? = null,
    @ColumnInfo("finished_at") val finishedAt: Long? = null,
    @ColumnInfo("wait_ids") val waitIds: List<String> = emptyList(),
    val status: WorkStatus = WorkStatus.RUNNING,
    val error: String? = null,
)

@Serializable
@Entity(
    tableName = "work_delivery",
    indices = [Index(value = ["target_id", "stage"]), Index("sender_id")],
    foreignKeys = [
        ForeignKey(WorkTask::class, ["id"], ["target_id"], onDelete = ForeignKey.CASCADE),
    ],
)
data class WorkDelivery(
    @PrimaryKey val id: String,
    @ColumnInfo("sender_id") val senderId: String?,
    @ColumnInfo("target_id") val targetId: String,
    val kind: WorkKind,
    @ColumnInfo("version_id") val versionId: String?,
    @ColumnInfo("created_at") val createdAt: Long,
    @ColumnInfo("goal_revision") val goalRevision: Long,
    val wake: Boolean,
    @ColumnInfo("question_id") val questionId: String? = null,
    val stage: WorkStage = WorkStage.PENDING,
    val attempt: Int? = null,
    @ColumnInfo("updated_at") val updatedAt: Long = createdAt,
    @ColumnInfo("request_hash") val requestHash: String? = null,
    val coverage: WorkCoverage = WorkCoverage.UNKNOWN,
    @ColumnInfo("sent_bytes") val sentBytes: Long? = null,
    @ColumnInfo("sent_at") val sentAt: Long? = null,
    @ColumnInfo("received_at") val receivedAt: Long? = null,
    @ColumnInfo("awakened_at") val awakenedAt: Long? = null,
    @ColumnInfo("processed_at") val processedAt: Long? = null,
    val error: String? = null,
)

@Serializable
@Entity(
    tableName = "work_operation",
    primaryKeys = ["task_id", "operation_id"],
    foreignKeys = [
        ForeignKey(WorkTask::class, ["id"], ["task_id"], onDelete = ForeignKey.CASCADE),
    ],
)
data class WorkOperation(
    @ColumnInfo("task_id") val taskId: String,
    @ColumnInfo("operation_id") val operationId: String,
    val attempt: Int,
    val name: String,
    @ColumnInfo("parameters_hash") val parametersHash: String,
    val scope: String,
    val stage: WorkStage,
    @ColumnInfo("created_at") val createdAt: Long,
    @ColumnInfo("updated_at") val updatedAt: Long = createdAt,
    val error: String? = null,
)

@Serializable
@Entity(
    tableName = "work_version",
    indices = [
        Index(value = ["document_id", "version"], unique = true),
        Index(value = ["conversation_id", "kind"]),
        Index("sha256"),
        Index("task_id"),
    ],
)
data class WorkVersion(
    @PrimaryKey val id: String,
    @ColumnInfo("document_id") val documentId: String,
    val version: Int,
    val label: String,
    @ColumnInfo("task_id") val taskId: String?,
    @ColumnInfo("conversation_id") val conversationId: String,
    val kind: String,
    val sha256: String,
    val bytes: Long,
    @ColumnInfo("created_at") val createdAt: Long,
    @ColumnInfo("previous_id") val previousId: String? = null,
)

@Entity(
    tableName = "work_reference",
    primaryKeys = ["conversation_id", "version_id"],
    foreignKeys = [
        ForeignKey(WorkVersion::class, ["id"], ["version_id"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("version_id")],
)
data class WorkReference(
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("version_id") val versionId: String,
)

@Entity(tableName = "work_block", primaryKeys = ["sha256", "position"])
class WorkBlock(val sha256: String, val position: Int, val body: ByteArray)
