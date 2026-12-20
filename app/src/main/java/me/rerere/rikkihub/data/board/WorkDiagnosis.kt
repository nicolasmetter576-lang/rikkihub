package me.rerere.rikkihub.data.board

import kotlinx.serialization.Serializable

@Serializable
internal data class WorkDiagnosis(
    val attempt: Int,
    val revision: Long,
    val fact: Fact,
    val cause: Cause,
    val next: Next,
    val code: String?,
    val evidenceAt: Long,
) {
    enum class Fact { EXECUTION, SAVE, FILE, UNSENT, RECEIPT, WAKE, PROCESSING, INTERRUPTED, UNCONFIRMED, OPERATION }
    enum class Cause { TARGET, ACCESS, INPUT, LIMIT, STORAGE, CONNECTIVITY, SERVER, RATE, PROCESS, TIMEOUT, HANDOFF, UNKNOWN }
    enum class Next { PUBLISH, KEEP, REDIRECT, DELIVER, CONTINUE, RESTART, VERIFY, APPROVAL, WAIT, RESUME }
}

// Providers and tools can include URLs, credentials and the entire prompt in an exception.
// Project only codes and narrowly recognized host failures on both presentation paths.
internal fun String?.workErrorCode(): String? {
    val raw = this?.removePrefix("尚未送达。")?.removePrefix("后续处理失败。")?.removePrefix("投递后回执待核实。")?.trim()
        ?: return null
    if (raw.startsWith("HTTP ")) {
        val status = raw.substringAfter("HTTP ").substringBefore(' ')
        return if (status.length == 3 && status.toIntOrNull() in 400..599) "HTTP $status" else null
    }
    if (raw.startsWith("SAVE_FAILED:") || raw.startsWith("SAVE_INCOMPLETE:")) {
        return if (raw.substringAfter(':') == "SQLiteFullException") "SQLiteFullException" else raw.substringBefore(':')
    }
    if (raw.startsWith("This message is too long for Antigravity:") || raw.startsWith("这条消息太长，Antigravity")) {
        return "INPUT_LIMIT"
    }
    return when (val code = raw.removePrefix("生成未完整结束。原因 ").removePrefix("AGY 未正常完成本轮。结束原因 ")) {
        "工作区文件已写入，未能确认成果版本已保存。请核对原文件，不要重复写入。" -> "FILE_VERSION_UNCONFIRMED"
        "原派发消息已编辑、删除或不在当前分支。成果保留，未投递。" -> "DISPATCH_CHANGED"
        "目标分支、角色、模型、上下文或权限已改变。原成果已保留。", "目标分支、上下文或授权已经改变，未发送成果。",
        "授权或上下文已变更，未开放文档。", "成果的来源授权或目标已变更，未自动转交。", "原会话已删除或角色不可用。",
        "缺少任务的原始调用，已保留来信，未重新发起请求。" -> "TARGET_CHANGED"
        "派发权限已变更。", "本任务的联络权限已改变。" -> "ACCESS_CHANGED"
        "正文超出当前输入容量，且此角色无法读取文档。原稿已保存。" -> "INPUT_LIMIT"
        "已受理下游任务，但未核实本轮停止信号。请核对原会话与任务进度，勿重复派发。" -> "HANDOFF_UNCONFIRMED"
        "AGY 返回结束信号，但没有可交付的答复。" -> "EMPTY_REPLY"
        "PROCESS_INTERRUPTED", "FOREGROUND_SERVICE_TIMEOUT", "USER_STOPPED", "CANCEL_UNCONFIRMED", "CHAT_DELETED",
        "WAITING_TOOL", "APPROVAL_EXPIRED", "CONTACT_NOT_SENT", "RECIPIENT_STOPPED", "CONTINUED_ELSEWHERE", "USER_SKIPPED", "USER_MARKED_DONE",
        "DETACHED", "AWAITING_APPROVAL", "DELIVERY_NOT_SENT", "DELIVERY_UNCONFIRMED",
        "STEP_LIMIT", "MAX_TOKENS", "MAX_OUTPUT_TOKENS", "CONTEXT_LENGTH", "REFUSAL", "CONTENT_FILTER",
        "max_tokens", "max_turn_requests", "length", "refusal", "cancelled", "no response",
        "SocketTimeoutException", "ConnectException", "UnknownHostException", "SocketException",
        "SQLiteFullException", "timeout", "Connection reset", "Broken pipe" -> code
        else -> null
    }
}

internal fun WorkTask.diagnose(
    deliveries: List<WorkDelivery>,
    operations: List<WorkOperation>,
): WorkDiagnosis? {
    val unresolved = unresolvedOperations(operations).lastOrNull()
    if (status != WorkStatus.FAILED && status != WorkStatus.UNKNOWN && status != WorkStatus.INTERRUPTED &&
        !(status == WorkStatus.STOPPED && unresolved != null)
    ) return null
    val event = deliveries.lastOrNull {
        it.targetId == id && it.attempt == attempt && (it.stage == WorkStage.FAILED || it.stage == WorkStage.UNKNOWN)
    }
    val code = error.workErrorCode() ?: event?.error.workErrorCode() ?: unresolved?.error.workErrorCode()
    val fact = when {
        code == "FILE_VERSION_UNCONFIRMED" -> WorkDiagnosis.Fact.FILE
        status == WorkStatus.FAILED && resumeStatus == WorkStatus.COMPLETED -> WorkDiagnosis.Fact.SAVE
        unresolved != null -> WorkDiagnosis.Fact.OPERATION
        event?.awakenedAt != null -> WorkDiagnosis.Fact.PROCESSING
        event?.receivedAt != null -> WorkDiagnosis.Fact.WAKE
        event?.sentAt != null -> WorkDiagnosis.Fact.RECEIPT
        event != null || code == "DELIVERY_NOT_SENT" -> WorkDiagnosis.Fact.UNSENT
        status == WorkStatus.UNKNOWN -> WorkDiagnosis.Fact.UNCONFIRMED
        status == WorkStatus.INTERRUPTED -> WorkDiagnosis.Fact.INTERRUPTED
        else -> WorkDiagnosis.Fact.EXECUTION
    }
    val cause = when (code) {
        "TARGET_CHANGED", "CHAT_DELETED", "DISPATCH_CHANGED" -> WorkDiagnosis.Cause.TARGET
        "HTTP 401", "HTTP 403", "ACCESS_CHANGED" -> WorkDiagnosis.Cause.ACCESS
        "INPUT_LIMIT", "CONTEXT_LENGTH", "HTTP 413" -> WorkDiagnosis.Cause.INPUT
        "STEP_LIMIT", "MAX_TOKENS", "MAX_OUTPUT_TOKENS", "max_tokens", "max_turn_requests", "length" -> WorkDiagnosis.Cause.LIMIT
        "SQLiteFullException" -> WorkDiagnosis.Cause.STORAGE
        "HTTP 408", "SocketTimeoutException", "ConnectException", "UnknownHostException", "SocketException",
        "timeout", "Connection reset", "Broken pipe" -> WorkDiagnosis.Cause.CONNECTIVITY
        "HTTP 429" -> WorkDiagnosis.Cause.RATE
        "PROCESS_INTERRUPTED" -> WorkDiagnosis.Cause.PROCESS
        "FOREGROUND_SERVICE_TIMEOUT" -> WorkDiagnosis.Cause.TIMEOUT
        "HANDOFF_UNCONFIRMED" -> WorkDiagnosis.Cause.HANDOFF
        else -> if (code?.startsWith("HTTP 5") == true) WorkDiagnosis.Cause.SERVER else WorkDiagnosis.Cause.UNKNOWN
    }
    val next = when {
        fact == WorkDiagnosis.Fact.SAVE -> if (WorkAction.RETRY in actions(false)) WorkDiagnosis.Next.PUBLISH else WorkDiagnosis.Next.KEEP
        status == WorkStatus.UNKNOWN || unresolved != null || event?.stage == WorkStage.UNKNOWN ||
            fact == WorkDiagnosis.Fact.RECEIPT || fact == WorkDiagnosis.Fact.FILE -> WorkDiagnosis.Next.VERIFY
        status == WorkStatus.INTERRUPTED -> when {
            resumeStatus == WorkStatus.PAUSED -> WorkDiagnosis.Next.APPROVAL
            resumeStatus == WorkStatus.SLEEPING || resumeStatus == WorkStatus.RUNNING &&
                (waitIds.isNotEmpty() || questionId != null) -> WorkDiagnosis.Next.WAIT
            else -> WorkDiagnosis.Next.RESUME
        }
        role == "main" && backend.startsWith("AGY") && cause == WorkDiagnosis.Cause.TARGET &&
            (fact == WorkDiagnosis.Fact.UNSENT || event == null && (draftId != null ||
                deliveries.any { it.targetId == id && it.stage == WorkStage.PENDING })) -> WorkDiagnosis.Next.REDIRECT
        fact == WorkDiagnosis.Fact.UNSENT -> WorkDiagnosis.Next.DELIVER
        event?.receivedAt != null -> WorkDiagnosis.Next.CONTINUE
        else -> WorkDiagnosis.Next.RESTART
    }
    return WorkDiagnosis(attempt, revision, fact, cause, next, code,
        maxOf(updatedAt, event?.updatedAt ?: 0L, unresolved?.updatedAt ?: 0L))
}
