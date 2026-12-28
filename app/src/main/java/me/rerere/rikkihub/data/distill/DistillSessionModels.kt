package me.rerere.rikkihub.data.distill

import kotlinx.serialization.Serializable

@Serializable
data class ForgeSource(
    val styleId: String = "",
    val revision: Long = 0,
    val versionId: String? = null,
    val candidateId: String? = null,
    val blockIds: List<String>? = null,
    val kind: String = "style",
    val name: String = "",
    val text: String = "",
    val materialId: String? = null,
    val jobId: String? = null,
    val ranges: List<ForgeSpan> = emptyList(),
    val stepId: String? = null,
)

@Serializable
data class ForgeSpan(
    val blockId: String,
    val start: Int,
    val end: Int,
    val quote: String,
    val kind: String = "lock",
    val comment: String = "",
)

@Serializable
data class ForgeChoice(
    val id: String,
    val choice: String,
    val comment: String = "",
    val stepId: String? = null,
)

@Serializable
data class ForgeDraft(
    val schemaVersion: Int = 1,
    val title: String = "",
    val intent: String = "",
    val direction: String = "",
    val keep: String = "",
    val feedback: String = "",
    val sources: List<ForgeSource> = emptyList(),
    val choices: List<ForgeChoice> = emptyList(),
    val marks: List<ForgeSpan> = emptyList(),
    val tasks: List<DistillTrialTask> = emptyList(),
    val model: DistillModelSelection? = null,
    val writer: DistillModelSelection? = null,
    val reviewer: DistillModelSelection? = null,
    val identity: String = DistillMergeDefaults.DEFAULT_PARTNER_IDENTITY,
    val assistantId: String? = null,
    val templateId: String? = null,
    val resultId: String? = null,
    val analysisId: String? = null,
)

@Serializable
data class ForgeStyle(
    val name: String,
    val blocks: List<DistillBlock>,
    val template: DistillTemplate? = null,
    val format: DistillOutputFormat = DistillOutputFormat(),
    val styleId: String? = null,
    val versionId: String? = null,
    val revision: Long = 0,
    val rendered: String = "",
)

@Serializable
data class ForgePiece(val id: String, val text: String, val trait: String = "")

@Serializable
data class ForgeEvidence(
    val source: Int,
    val blockId: String,
    val quote: String,
    val start: Int = -1,
    val end: Int = -1,
    val sample: String = "",
    val finding: String = "",
    val stepId: String? = null,
)

@Serializable
data class ForgePatch(val blockId: String, val start: Int, val end: Int, val before: String, val after: String)

@Serializable
data class ForgeItem(
    val id: String,
    val kind: String,
    val title: String,
    val reason: String = "",
    val proposal: String = "",
    val targets: List<String> = emptyList(),
    val evidence: List<ForgeEvidence> = emptyList(),
    val patches: List<ForgePatch> = emptyList(),
    val details: Map<String, String> = emptyMap(),
)

@Serializable
data class ForgeOutput(
    val text: String = "",
    val style: ForgeStyle? = null,
    val pieces: List<ForgePiece> = emptyList(),
    val items: List<ForgeItem> = emptyList(),
    val tasks: List<DistillTrialTask> = emptyList(),
    val partial: Boolean = false,
    val usage: DistillJobUsage = DistillJobUsage(),
    val receipt: DistillInputReceipt = DistillInputReceipt(),
    val finishReason: String? = null,
    val warnings: List<String> = emptyList(),
)

@Serializable
data class ForgeCommand(
    val operationId: String,
    val restoreGeneration: String,
    val baseRevision: Long = 0,
    val method: String = "",
    val draft: ForgeDraft? = null,
    val action: String = "",
    val previewHash: String? = null,
    val stepId: String? = null,
    val stepIds: List<String> = emptyList(),
    val confirmedIds: List<String> = emptyList(),
    val taskIds: List<String> = emptyList(),
    val itemIds: List<String> = emptyList(),
    val edits: Map<String, String> = emptyMap(),
    val name: String = "",
    val targetId: String? = null,
    val targetRevision: Long? = null,
    val nonStream: Boolean = false,
    val originalFormat: Boolean = false,
)

@Serializable
data class ForgeReceipt(
    val sessionId: String,
    val revision: Long,
    val seq: Long,
    val runId: String? = null,
    val stepId: String? = null,
    val styleId: String? = null,
    val replayed: Boolean = false,
)

@Serializable
data class ForgeSummary(
    val id: String,
    val method: String,
    val title: String,
    val revision: Long,
    val seq: Long,
    val updatedAt: Long,
    val activeRunId: String? = null,
    val deletedAt: Long? = null,
)

@Serializable
data class ForgeLibrary(
    val restoreGeneration: String,
    val sessions: List<ForgeSummary>,
    val nextCursor: String? = null,
)

@Serializable
data class ForgeStep(
    val id: String,
    val runId: String,
    val unitKey: String,
    val attempt: Int,
    val kind: String,
    val status: String,
    val baseRevision: Long,
    val seq: Long,
    val errorCode: String? = null,
    val taskId: String? = null,
    val source: Int? = null,
    val parentId: String? = null,
    val model: DistillModelSelection? = null,
    val output: ForgeOutput? = null,
    val original: ForgeStyle? = null,
    val start: Int = 0,
    val end: Int = 0,
    val total: Int = 0,
)

@Serializable
data class ForgeSession(
    val summary: ForgeSummary,
    val restoreGeneration: String,
    val draft: ForgeDraft,
    val steps: List<ForgeStep>,
)

@Serializable
data class ForgePreview(
    val previewHash: String,
    val count: Int,
    val reusable: Int = 0,
    val requests: List<DistillTrialInput> = emptyList(),
    val models: List<DistillModelSelection> = emptyList(),
    val pending: List<String> = emptyList(),
)

@Serializable
internal data class ForgeContext(
    val method: String,
    val draft: ForgeDraft,
    val command: ForgeCommand,
    val styles: List<ForgeStyle>,
    val template: DistillTemplate,
    val history: List<ForgeStep> = emptyList(),
    val writeInputs: Map<String, WriteInput> = emptyMap(),
    val followUps: List<FollowUp>? = null,
    val reusedWriteIds: List<String>? = null,
) {
    @Serializable
    data class WriteInput(
        val conditions: TrialConditions,
        val question: TrialQuestion,
        val identity: String,
        val assistantId: String?,
    )

    @Serializable
    data class FollowUp(
        val kind: String,
        val count: Int,
        val conditions: TrialConditions,
    )
}

@Serializable
internal data class ForgeRequest(
    val kind: String,
    val unitKey: String,
    val system: String,
    val user: String,
    val taskId: String? = null,
    val source: Int? = null,
    val parentId: String? = null,
    val messages: List<DistillTrialMessage> = emptyList(),
    val conditions: TrialConditions? = null,
    val question: TrialQuestion? = null,
    val target: ForgeStyle? = null,
    val parts: List<ForgeEvidence> = emptyList(),
    val locks: Map<String, String> = emptyMap(),
    val lockWord: String? = null,
)

internal class ForgeFailure(val code: String, val status: Int = 400) : IllegalArgumentException(code)
