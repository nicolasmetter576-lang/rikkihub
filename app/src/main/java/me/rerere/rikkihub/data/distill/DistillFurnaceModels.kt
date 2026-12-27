package me.rerere.rikkihub.data.distill

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
enum class DistillFurnaceItemKind {
    @SerialName("style")
    STYLE,

    @SerialName("block")
    BLOCK,

    @SerialName("excerpt")
    EXCERPT,

    @SerialName("text")
    TEXT,
}

@Serializable
enum class DistillFurnaceWeightMode {
    @SerialName("per_block")
    PER_BLOCK,

    @SerialName("overall")
    OVERALL,
}

@Serializable
enum class DistillFurnaceMethod {
    @SerialName("together")
    TOGETHER,

    @SerialName("separate")
    SEPARATE,
}

@Serializable
enum class DistillFurnaceNoticeKind {
    @SerialName("updated")
    UPDATED,

    @SerialName("source_deleted")
    SOURCE_DELETED,

    @SerialName("not_finalized")
    NOT_FINALIZED,

    @SerialName("block_missing")
    BLOCK_MISSING,

    @SerialName("lock_lost")
    LOCK_LOST,

    @SerialName("locks_inactive")
    LOCKS_INACTIVE,
}

@Serializable
enum class DistillFurnaceAction {
    @SerialName("generate")
    GENERATE,

    @SerialName("locked")
    LOCKED,

    @SerialName("reuse")
    REUSE,

    @SerialName("conflict")
    CONFLICT,

    @SerialName("empty")
    EMPTY,
}

@Serializable
enum class DistillFurnaceRole {
    @SerialName("active")
    ACTIVE,

    @SerialName("reference")
    REFERENCE,

    @SerialName("unused")
    UNUSED,
}

@Serializable
enum class DistillFurnaceGroupStatus {
    @SerialName("queued")
    QUEUED,

    @SerialName("running")
    RUNNING,

    @SerialName("done")
    DONE,

    @SerialName("partial")
    PARTIAL,

    @SerialName("failed")
    FAILED,

    @SerialName("stopped")
    STOPPED,

    @SerialName("unconfirmed")
    UNCONFIRMED,

    @SerialName("conflict")
    CONFLICT;

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING
}

@Serializable
enum class DistillFurnaceRunStatus {
    @SerialName("queued")
    QUEUED,

    @SerialName("running")
    RUNNING,

    @SerialName("stopping")
    STOPPING,

    @SerialName("completed")
    COMPLETED,

    @SerialName("partial")
    PARTIAL,

    @SerialName("failed")
    FAILED,

    @SerialName("stopped")
    STOPPED,

    @SerialName("needs_verification")
    NEEDS_VERIFICATION;

    val wireValue: String
        get() = name.lowercase()

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == STOPPING

    companion object {
        fun fromWire(raw: String): DistillFurnaceRunStatus =
            entries.firstOrNull { it.wireValue == raw } ?: NEEDS_VERIFICATION
    }
}

@Serializable
enum class DistillFurnaceLockProblem {
    @SerialName("missing")
    MISSING,

    @SerialName("repeated")
    REPEATED,

    @SerialName("unknown")
    UNKNOWN,

    @SerialName("moved")
    MOVED,
}

@Serializable
data class DistillFurnaceLock(
    val id: String = Uuid.random().toString(),
    val start: Int,
    val end: Int,
    val text: String = "",
)

@Serializable
data class DistillFurnacePart(
    val id: String = Uuid.random().toString(),
    val sourceBlockId: String? = null,
    val key: String? = null,
    val title: String = "",
    val text: String,
    /** 所属类块，对应 [DistillFurnaceTarget.id]，null 为未归类。 */
    val targetId: String? = null,
    val lockWhole: Boolean = false,
    val locks: List<DistillFurnaceLock> = emptyList(),
)

@Serializable
data class DistillFurnaceOrigin(
    val styleId: String,
    val styleName: String = "",
    val blockId: String? = null,
    val versionId: String? = null,
    val start: Int? = null,
    val end: Int? = null,
)

@Serializable
data class DistillFurnaceItem(
    val id: String = Uuid.random().toString(),
    val kind: DistillFurnaceItemKind,
    val title: String = "",
    val parts: List<DistillFurnacePart>,
    val origin: DistillFurnaceOrigin? = null,
    /** 仅 STYLE、BLOCK 可为 true。 */
    val follow: Boolean = false,
    val requirement: String = "",
    val overallWeight: Int = 1,
    /** 键为类块 id，未归类为空字符串，缺省 1。 */
    val blockWeights: Map<String, Int> = emptyMap(),
)

@Serializable
data class DistillFurnaceTarget(
    val id: String = Uuid.random().toString(),
    val key: String? = null,
    val title: String,
    /** null 为自动：有归入的材料就输出，全炉只有未归类材料时全部输出。 */
    val enabled: Boolean? = null,
    val formatOverride: DistillBlockFormatOverride? = null,
    /** 整块锁定冲突的选择，填 part 或成品锁的 id。 */
    val keepLockId: String? = null,
    val keepAllLocks: Boolean = false,
)

/** 锁定某炉的成品，独立于投料，移除后回到原配比。 */
@Serializable
data class DistillFurnaceOutputLock(
    val id: String = Uuid.random().toString(),
    val targetId: String,
    val runId: String? = null,
    val text: String,
)

@Serializable
data class DistillFurnaceRecipe(
    val items: List<DistillFurnaceItem> = emptyList(),
    val targets: List<DistillFurnaceTarget> = emptyList(),
    val weightMode: DistillFurnaceWeightMode = DistillFurnaceWeightMode.PER_BLOCK,
    val method: DistillFurnaceMethod = DistillFurnaceMethod.TOGETHER,
    val requirement: String = "",
    val templateId: String? = null,
    val outputFormat: DistillOutputFormat = DistillOutputFormat(),
    val model: DistillModelSelection? = null,
    val outputLocks: List<DistillFurnaceOutputLock> = emptyList(),
)

// ---- 预览 ----

@Serializable
data class DistillFurnaceShare(
    val itemId: String,
    val percent: Int?,
    val role: DistillFurnaceRole,
)

@Serializable
data class DistillFurnaceTargetPreview(
    val targetId: String,
    val title: String,
    val action: DistillFurnaceAction,
    val shares: List<DistillFurnaceShare>,
    val conflictLockIds: List<String> = emptyList(),
)

@Serializable
data class DistillFurnaceNotice(
    val itemId: String,
    val kind: DistillFurnaceNoticeKind,
    val lockId: String? = null,
)

@Serializable
data class DistillFurnacePreview(
    val furnaceId: String,
    val revision: Long,
    val requestCount: Int,
    val targets: List<DistillFurnaceTargetPreview>,
    val unassigned: List<DistillFurnaceShare>,
    val notices: List<DistillFurnaceNotice>,
    val model: DistillModelSelection?,
    val modelErrorCode: String?,
    val blockingCode: String?,
)

// ---- 一炉 ----

@Serializable
data class DistillFurnaceLockIssue(
    val marker: String,
    val problem: DistillFurnaceLockProblem,
    val text: String = "",
)

@Serializable
data class DistillFurnaceOutput(
    val targetId: String,
    val blockId: String,
    val title: String,
    val text: String,
    val source: DistillFurnaceAction,
    val applied: Boolean,
    val issues: List<DistillFurnaceLockIssue> = emptyList(),
)

@Serializable
data class DistillFurnaceGroup(
    val id: String,
    val targetIds: List<String>,
    val status: DistillFurnaceGroupStatus,
    val attempt: Int = 1,
    val outputs: List<DistillFurnaceOutput> = emptyList(),
    val unassignedText: String = "",
    val usage: DistillJobUsage = DistillJobUsage(),
    val receipt: DistillReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE,
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
)

@Serializable
data class DistillFurnaceRunSummary(
    val runId: String,
    val furnaceId: String,
    val styleId: String,
    val ordinal: Int,
    val status: DistillFurnaceRunStatus,
    val seq: Long,
    val filed: Boolean,
    val styleDeleted: Boolean,
    val name: String,
    val groupsDone: Int,
    val groupsTotal: Int,
    val errorCode: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class DistillFurnaceRun(
    val summary: DistillFurnaceRunSummary,
    val recipe: DistillFurnaceRecipe,
    val preview: List<DistillFurnaceTargetPreview>,
    val groups: List<DistillFurnaceGroup>,
    /** groupId 到已收文字，只在内存。 */
    val streaming: Map<String, String> = emptyMap(),
)

@Serializable
data class DistillFurnace(
    val id: String,
    val revision: Long,
    val recipeId: String?,
    val name: String,
    val recipe: DistillFurnaceRecipe,
    val runs: List<DistillFurnaceRunSummary>,
    val updatedAt: Long,
)

@Serializable
data class DistillRecipeSummary(
    val id: String,
    val revision: Long,
    val name: String,
    val itemTitles: List<String>,
    val followCount: Int,
    val updatedAt: Long,
)

@Serializable
data class DistillRecipeDetail(
    val id: String,
    val revision: Long,
    val name: String,
    val recipe: DistillFurnaceRecipe,
    val updatedAt: Long,
)

// ---- 请求与结果 ----

@Serializable
data class DistillFurnaceInputPart(
    val title: String = "",
    val key: String? = null,
    val text: String,
)

@Serializable
data class DistillFurnaceInput(
    val kind: DistillFurnaceItemKind,
    val styleId: String? = null,
    val blockId: String? = null,
    val start: Int? = null,
    val end: Int? = null,
    val quote: String? = null,
    val title: String = "",
    /** 仅 TEXT 用。 */
    val parts: List<DistillFurnaceInputPart> = emptyList(),
)

@Serializable
data class DistillFurnaceAdd(
    val operationId: String,
    val furnaceId: String? = null,
    val inputs: List<DistillFurnaceInput>,
    /** 新开一炉，不投入当前炉。 */
    val newFurnace: Boolean = false,
)

@Serializable
data class DistillFurnaceAdded(
    val furnace: DistillFurnace,
    val itemIds: List<String>,
)

@Serializable
data class DistillFurnaceStart(
    val operationId: String,
    val furnaceId: String,
    val baseRevision: Long,
    val fromRunId: String? = null,
    val outputLocks: List<DistillFurnaceOutputLock> = emptyList(),
)

@Serializable
data class DistillFurnaceRetry(
    val runId: String,
    val groupIds: List<String>? = null,
    val confirmResend: Boolean = false,
    val streamOverride: Boolean? = null,
)

@Serializable
data class DistillRecipeSave(
    val operationId: String,
    val furnaceId: String,
    val name: String,
    /** 填写时更新原丹方，并须带 [baseRevision]。 */
    val recipeId: String? = null,
    val baseRevision: Long? = null,
)

@Serializable
data class DistillFurnaceLoaded(
    val furnace: DistillFurnace,
    val notices: List<DistillFurnaceNotice>,
)

@Serializable
data class DistillFurnaceResolved(
    val recipe: DistillFurnaceRecipe,
    val notices: List<DistillFurnaceNotice>,
)

internal class DistillFurnaceFailure(val code: String) : IllegalArgumentException(code)
