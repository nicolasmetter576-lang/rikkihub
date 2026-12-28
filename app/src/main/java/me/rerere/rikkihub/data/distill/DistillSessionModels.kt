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
    val suggestedName: String? = null,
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
    val assessment: ForgeAssessment? = null,
    val errorHttpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
    val proseStepIds: List<String> = emptyList(),
)

@Serializable
data class ForgeAssessment(
    val readableBlockIds: List<String> = emptyList(),
    val missingBlockIds: List<String> = emptyList(),
    val unchangedItemIds: List<String> = emptyList(),
    val usableItemIds: List<String> = emptyList(),
    val canSave: Boolean = false,
    val canUseStyle: Boolean = false,
    val canUseAnalysis: Boolean = false,
    val canConcludeEmpty: Boolean = false,
    val incomplete: Boolean = false,
    val reason: String? = null,
)

@Serializable
data class ForgeMethodStatus(
    val runningMethods: Set<String> = emptySet(),
    val attentionMethods: Set<String> = emptySet(),
    val sessionStatus: Map<String, String> = emptyMap(),
)

@Serializable
data class ForgeLiveTail(
    val runId: String, val stepId: String, val attempt: Int,
    val total: Int, val text: String,
)

@Serializable
data class ForgeProjectionRequest(
    val command: ForgeCommand,
    val selectedIds: Set<String>? = null,
    val editSeq: Long = 0,
    val expectedDigest: String? = null,
)

@Serializable
data class ForgeProjection(val style: ForgeStyle, val digest: String, val editSeq: Long)

@Serializable
data class ForgeFreshness(
    val fresh: Boolean,
    val reason: String? = null,
    val blockId: String? = null,
    val taskId: String? = null,
)

@Serializable
data class ForgeClientContext(
    val storageScopeId: String,
    val restoreGeneration: String,
    val capabilities: List<String>,
)

fun ForgeDraft.hasFeedback(): Boolean =
    feedback.isNotBlank() || direction.isNotBlank() || intent.isNotBlank() || choices.isNotEmpty() ||
        marks.any { it.kind in setOf("comment", "keep", "delete") || it.comment.isNotBlank() }

fun assessOutput(step: ForgeStep, expectedTargets: Set<String> = emptySet()): ForgeAssessment {
    val out = step.output
    if (step.status !in setOf("done", "partial") || out == null) {
        return ForgeAssessment(reason = "not_ready")
    }
    val blocks = out.style?.blocks.orEmpty()
    val codes = out.warnings.map { it.substringBefore(':') }
    val unparsed = codes.any {
        it.startsWith("missing_") && (it.endsWith("_array") || it.endsWith("_payload")) ||
            it.startsWith("unparseable_") && it != "unparseable_links"
    }
    // 整份回复读不出来时，解析器会原样放回母稿。那不是这次写出的成稿。
    val echoed = unparsed && step.original?.blocks?.map { it.id to it.content } == blocks.map { it.id to it.content }
    val readable = if (echoed) emptyList() else blocks.filter { it.content.isNotBlank() }.map { it.id }
    val missing = (expectedTargets - readable).toMutableSet()
    for (warning in out.warnings) {
        if (warning.startsWith("missing_blocks:")) {
            warning.substringAfter(':').split(',').mapTo(missing) { it.trim() }
        }
    }
    missing.remove("")
    val broken = unparsed || codes.any {
        it == "missing_blocks" || it == "no_matched_blocks" || it == "truncated_json_recovered"
    } || step.errorCode in setOf(DistillErrorCodes.OUTPUT_TRUNCATED, DistillErrorCodes.OUTPUT_INCOMPLETE,
        DistillErrorCodes.INPUT_PARTIAL, DistillErrorCodes.INPUT_ZERO, DistillErrorCodes.CONTENT_FILTERED,
        DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED, "forge_parse_failed")
    val incomplete = broken || missing.isNotEmpty()
    val unchanged = out.items.filter { it.details["violation"] != null ||
        it.details["status"] in setOf("rejected", "omitted", "locked", "skipped_locked", "skipped_conflict", "lock_violation")
    }.map { it.id }
    val counts = out.items.groupingBy { it.id }.eachCount()
    val usable = out.items.filter { item ->
        item.id.isNotBlank() && counts[item.id] == 1 && item.id !in unchanged &&
            item.targets.none { it in missing } &&
            when (step.kind) {
                "diagnose" -> item.kind == "finding" && item.targets.isNotEmpty() &&
                    item.evidence.any { it.start >= 0 && it.end > it.start }
                "compare" -> item.kind == "dimension"
                "analyze_blend" -> item.kind in setOf("major", "minor", "compatible", "unassigned")
                else -> true
            }
    }.map { it.id }
    val arrayKey = when (step.kind) {
        "analyze_blend" -> "issues"
        "compare" -> "dimensions"
        "diagnose" -> "findings"
        else -> null
    }
    val analysis = arrayKey != null
    val conclusive = !incomplete && out.items.isEmpty() &&
        (step.status == "done" || codes.isNotEmpty() && codes.all { it in setOf(
            "input_receipt_unverified", "cli_compacted", "no_changes", "missing_explanation",
        ) }) && if (arrayKey == null) {
            step.kind == "revise" && out.style != null
        } else {
            ForgeReviewSupport.extractJsonObject(out.text)?.let { root ->
                ForgeReviewSupport.jsonArray(root, arrayKey, "items")?.isEmpty()
            } == true
        }
    val save = readable.isNotEmpty()
    // 诊断收全了，但发现都没有可改的块时，仍要能看、能只复测。能不能据此改稿另看 usableItemIds。
    val readableDiagnosis = step.kind == "diagnose" && !incomplete && out.items.isNotEmpty()
    return ForgeAssessment(
        readableBlockIds = readable,
        missingBlockIds = missing.toList(),
        unchangedItemIds = unchanged,
        usableItemIds = usable,
        canSave = save,
        canUseStyle = save && blocks.any { it.enabled && it.content.isNotBlank() },
        canUseAnalysis = analysis && (conclusive || usable.isNotEmpty() || readableDiagnosis) &&
            (step.kind != "analyze_blend" || !incomplete && usable.size == out.items.size),
        canConcludeEmpty = conclusive,
        incomplete = incomplete,
        reason = when {
            missing.isNotEmpty() -> "missing_blocks"
            incomplete -> "incomplete"
            unchanged.isNotEmpty() -> "unchanged"
            else -> null
        },
    )
}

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
    val proseStepIds: List<String> = emptyList(),
)

internal class ForgeFailure(val code: String, val status: Int = 400) : IllegalArgumentException(code)
