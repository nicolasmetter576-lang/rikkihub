package me.rerere.rikkihub.data.distill

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class DistillTrialTask(
    val id: String = Uuid.random().toString(),
    val styleId: String? = null,
    val title: String = "",
    val mode: String = "free",
    val prompt: String,
    val material: String = "",
    val focus: String = "",
    val revision: Long = 0,
    val deleted: Boolean = false,
    val builtIn: Boolean = false,
)

@Serializable
data class DistillReadingSample(
    val id: String = Uuid.random().toString(),
    val styleId: String,
    val title: String,
    val text: String,
    val orderIndex: Int = 0,
    val isDefault: Boolean = false,
    val deleted: Boolean = false,
    val revision: Long = 0,
)

@Serializable
data class DistillReadingSampleSwap(
    val styleId: String,
    val firstId: String,
    val firstRevision: Long,
    val secondId: String,
    val secondRevision: Long,
)

@Serializable
data class DistillTrialSummary(
    val id: String,
    val styleId: String,
    val title: String,
    val revision: Long,
    val status: String,
    val updatedAt: Long,
    val errorCode: String? = null,
)

@Serializable
data class DistillTrialLibrary(
    val tasks: List<DistillTrialTask>,
    val groups: List<DistillTrialSummary>,
    val samples: List<DistillReadingSample>,
)

@Serializable
data class DistillTrialStart(
    val styleId: String,
    val operationId: String,
    val styleRevision: Long,
    val questions: List<DistillTrialTask>,
    val candidateId: String? = null,
    val versionId: String? = null,
    val identity: String = DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY,
    val assistantId: String? = null,
    val model: DistillModelSelection? = null,
    val previewHash: String? = null,
)

@Serializable
data class DistillTrialMessage(val role: String, val text: String)

@Serializable
data class DistillTrialInput(
    val questionId: String,
    val system: String,
    val user: String,
    val messages: List<DistillTrialMessage>,
)

@Serializable
data class DistillTrialPreview(
    val model: DistillModelSelection,
    val inputs: List<DistillTrialInput>,
    val previewHash: String,
    val temporarilyEnabled: List<String> = emptyList(),
)

@Serializable
data class DistillTrialFeedback(val pieceId: String, val reviewRevision: Long)

@Serializable
data class DistillTrialNext(
    val groupId: String,
    val operationId: String,
    val baseRoundId: String,
    val expectedGroupRevision: Long,
    val rewriteQuestionIds: List<String>,
    val lockedBlockIds: List<String> = emptyList(),
    val feedback: List<DistillTrialFeedback> = emptyList(),
    val instruction: String = "",
    val adjust: Boolean = false,
    val reviewBeforeRewrite: Boolean = false,
    val candidateId: String? = null,
    val model: DistillModelSelection? = null,
    val confirmResend: Boolean = false,
)

@Serializable
data class DistillTrialNote(
    val id: String = Uuid.random().toString(),
    val start: Int = 0,
    val end: Int = 0,
    val quote: String = "",
    val comment: String,
    val keep: Boolean = false,
)

@Serializable
data class DistillTrialNotes(
    val pieceId: String,
    val reviewRevision: Long,
    val notes: List<DistillTrialNote>,
    val overall: String = "",
)

@Serializable
data class DistillTrialPiece(
    val id: String,
    val questionId: String,
    val roundId: String,
    val status: String,
    val errorCode: String? = null,
    val reviewRevision: Long = 0,
    val usage: DistillJobUsage = DistillJobUsage(),
    val receipt: DistillInputReceipt = DistillInputReceipt(),
)

@Serializable
data class DistillTrialResult(
    val piece: DistillTrialPiece,
    val text: String,
    val review: DistillTrialNotes,
)

@Serializable
data class DistillTrialRound(
    val id: String,
    val ordinal: Int,
    val parentRoundId: String? = null,
    val blocks: List<DistillBlock>,
    val lockedBlockIds: List<String>,
    val pieces: List<DistillTrialPiece>,
    val candidateId: String? = null,
)

@Serializable
data class DistillTrialReviewPlan(
    val baseRoundId: String,
    val rewriteQuestionIds: List<String>,
    val lockedBlockIds: List<String>,
)

@Serializable
data class DistillTrialGroup(
    val summary: DistillTrialSummary,
    val model: DistillModelSelection,
    val questions: List<DistillTrialTask>,
    val rounds: List<DistillTrialRound>,
    val pendingCandidateId: String? = null,
    val pendingReview: DistillTrialReviewPlan? = null,
    val unconfirmedAdjustment: Boolean = false,
    val adjustmentText: String = "",
)

@Serializable
data class DistillTrialGenerate(
    val styleId: String,
    val operationId: String,
    val instruction: String,
    val mode: String = "free",
    val count: Int = 3,
    val model: DistillModelSelection? = null,
)
