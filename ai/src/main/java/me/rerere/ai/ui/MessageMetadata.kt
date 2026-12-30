package me.rerere.ai.ui

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.util.json

/**
 * [UIMessagePart.metadata] 的类型安全 schema
 *
 * metadata 在序列化层仍然是 [JsonObject], 这里只是为读写提供编译期类型:
 * - 读: `part.metadataAs<ClaudeReasoningMetadata>()?.signature`
 * - 写: `part.metadata = ClaudeReasoningMetadata(signature = ...).toMetadata()`
 *
 * 所有字段必须可空且 key 与历史数据保持一致(必要时用 [SerialName]),
 * 否则旧会话中持久化的 metadata 将无法解析
 */
sealed interface PartMetadata

/**
 * Claude thinking block 的元数据, 回传时需要携带 signature
 *
 * [redactedData] 不为空时这一块是 redacted_thinking, 没有可见文本, 回传时原样带上加密数据
 */
@Serializable
data class ClaudeReasoningMetadata(
    val signature: String? = null,
    @SerialName("claude_redacted_data")
    val redactedData: String? = null,
) : PartMetadata

/**
 * OpenAI Responses API reasoning item 的元数据, 回传时需要携带 id 和 encrypted_content
 */
@Serializable
data class OpenAIReasoningMetadata(
    @SerialName("reasoning_id")
    val reasoningId: String? = null,
    @SerialName("encrypted_content")
    val encryptedContent: String? = null,
) : PartMetadata

/**
 * Devin reasoning part 的元数据, 回传时需要携带 signature 与其类型.
 * [signature] 为原始 signature 字节的 base64 编码.
 */
@Serializable
data class DevinReasoningMetadata(
    val signature: String? = null,
    @SerialName("signature_type")
    val signatureType: String? = null,
) : PartMetadata

/**
 * 服务端工具原始块所属的 wire protocol，与实际提供商品牌无关。
 */
@Serializable
enum class ServerToolProtocol {
    @SerialName("openai_responses")
    OPENAI_RESPONSES,

    @SerialName("anthropic_messages")
    ANTHROPIC_MESSAGES,

    @SerialName("google_generate_content")
    GOOGLE_GENERATE_CONTENT,

    @SerialName("google_interactions")
    GOOGLE_INTERACTIONS,
}

/**
 * Provider 服务端工具的原始协议块。
 *
 * 通用字段保存在 [UIMessagePart.ServerTool] 自身；这里额外保留 Provider 原始调用/结果，供多轮请求
 * 原样回传。OpenAI Responses API 通常只使用 [call]，Claude 则分别使用 [call] 和 [result]。
 */
@Serializable
data class ServerToolMetadata(
    @SerialName("server_tool_protocol")
    val protocol: ServerToolProtocol? = null,
    @SerialName("server_tool_call")
    val call: JsonObject? = null,
    @SerialName("server_tool_call_index")
    val callIndex: Int? = null,
    @SerialName("server_tool_result")
    val result: JsonObject? = null,
    @SerialName("server_tool_result_index")
    val resultIndex: Int? = null,
) : PartMetadata

/**
 * OpenRouter Chat Completions 的结构化 reasoning_details，工具调用续轮时需要原样回传。
 */
@Serializable
data class OpenRouterReasoningMetadata(
    @SerialName("openrouter_reasoning_details")
    val reasoningDetails: JsonArray? = null,
) : PartMetadata

/**
 * Google Gemini 部件的 thoughtSignature，回传时需要携带
 */
@Serializable
data class GoogleThoughtMetadata(
    val thoughtSignature: String? = null,
) : PartMetadata

/** Interactions-only signature and original step/content positions. No raw text snapshot:
 * edited visible parts remain the source of truth when stateless history is rebuilt. */
@Serializable
data class GoogleInteractionsMetadata(
    @SerialName("interactions_signature")
    val signature: String? = null,
    @SerialName("interactions_step_index")
    val stepIndex: Int? = null,
    @SerialName("interactions_content_index")
    val contentIndex: Int? = null,
    @SerialName("interactions_exchange_key")
    val exchangeKey: String? = null,
) : PartMetadata

/**
 * 文件编辑类工具(如 workspace_edit_file)输出部件的元数据,
 * 携带 unified diff 文本供 UI 渲染 diff view, 不会发送给 API
 */
@Serializable
data class DiffMetadata(
    val diff: String? = null,
) : PartMetadata

/**
 * 工作区 subagent 工具的展示结构, 供卡片渲染; 逐步日志在 [logPath] 对应的宿主文件里。
 *
 * 运行中该结构会被实时发布到 `UIMessagePart.Tool.metadata` (status=running, 无 summary);
 * 终态同时出现在 tool part metadata 和输出 Text part metadata 上。
 * v2 新字段全部可缺省, 旧会话里的 metadata 不带它们也能解析。
 */
@Serializable
data class SubagentMetadata(
    val title: String? = null,
    val status: String? = null,
    val summary: String? = null,
    val toolsUsed: List<String> = emptyList(),
    val editedPaths: List<String> = emptyList(),
    val truncated: Boolean? = null,
    val logPath: String? = null,
    val stepCount: Int? = null,
    val error: String? = null,
    /** 实际运行的 model.modelId */
    val modelId: String? = null,
    /** 运行耗时毫秒; 运行中为截至当前发布的实时值 */
    val elapsedMs: Long? = null,
    /** 子代理新生成 assistant turn 的 usage.totalTokens 之和; 无 usage 数据时为 null, 不虚报 0 */
    val totalTokens: Long? = null,
    val startedAtEpochMs: Long? = null,
    val completedAtEpochMs: Long? = null,
    val presetId: String? = null,
    val presetKey: String? = null,
    val presetName: String? = null,
    val presetRevision: Long? = null,
) : PartMetadata

/**
 * Codemode 单次嵌套调用的精简摘要（行内保留最近 <= 20 条，全量 256 条与完整红绿 Diff 外置至 `codemode_runs/<runId>.json`）。
 */
@Serializable
data class CodemodeNestedCallSummary(
    val id: String? = null,
    val name: String? = null,
    val stableId: String? = null,
    val argsPreview: String? = null,
    /** running | ok | error | locked | unavailable | cancelled | interrupted | outcome_unknown */
    val status: String? = null,
    val durationMs: Long? = null,
    val errorPreview: String? = null,
    val subagentStepCount: Int? = null,
    val subagentStatus: String? = null,
    val subagentLogPath: String? = null,
)

/**
 * 置 `Pending` 时冻结落盘的能力快照，确保用户审批所见即所得且跨冷启动可安全重检。
 */
@Serializable
data class CodemodePendingSnapshot(
    val workspaceId: String? = null,
    val filesScope: String? = null,
    val scriptSha256: String? = null,
    val displayedGatedStableIds: List<String>? = null,
    val displayedSubagentGatedStableIds: List<String>? = null,
    val displayedDynamicAccess: Boolean? = null,
    val displayedCapabilityDigest: String? = null,
    val approvalPolicy: String? = null,
    /** 多工作区时记录所有已参与本次快照的工作区 ID（单区为空/缺省保持旧格式）。 */
    val targetWorkspaceIds: List<String>? = null,
    /** 多工作区时记录各区 policyEpoch 映射（单区为空/缺省保持旧格式）。 */
    val targetPolicyEpochs: Map<String, Long>? = null,
)

/**
 * 服务端在 `Pending -> Approved` 同一事务中签发落盘的有界授权凭证。
 */
@Serializable
data class CodemodeApprovalGrant(
    val conversationId: String? = null,
    val messageId: String? = null,
    val partIndex: Int? = null,
    val scriptSha256: String? = null,
    val workspaceId: String? = null,
    val filesScope: String? = null,
    val approvedStableIds: List<String>? = null,
    val dynamicApprovedCapabilityDigest: String? = null,
    val dynamicAccessApproved: Boolean? = null,
    val approvalPolicyAtGrant: String? = null,
    /** 多工作区时记录获批快照覆盖的目标工作区 ID 列表（单区为 null 兼容旧凭证）。 */
    val targetWorkspaceIds: List<String>? = null,
)

/**
 * 跨轮 `store()` / `load()` 的原生 JSON 增量提交（仅脚本成功时写入，SSE 推送时由 WebDto 剥离）。
 */
@Serializable
data class CodemodeStoreWrites(
    val workspaceId: String? = null,
    val filesScope: String? = null,
    val set: Map<String, kotlinx.serialization.json.JsonElement>? = null,
    val delete: List<String>? = null,
)

/**
 * Codemode 脚本编排工具卡片的元数据（单卡软目标 <= 96 KiB、硬顶 <= 128 KiB）。
 */
@Serializable
data class CodemodeMetadata(
    @SerialName("codemode_run_id")
    val runId: String? = null,
    @SerialName("codemode_status")
    val codemodeStatus: String? = null,
    @SerialName("codemode_wall_time_ms")
    val wallTimeMs: Long? = null,
    @SerialName("codemode_total_calls")
    val totalCallCount: Int? = null,
    @SerialName("codemode_calls")
    val calls: List<CodemodeNestedCallSummary>? = null,
    @SerialName("codemode_calls_truncated")
    val callsTruncated: Boolean? = null,
    @SerialName("codemode_log_path")
    val logPath: String? = null,
    @SerialName("codemode_full_output_path")
    val fullOutputPath: String? = null,
    @SerialName("codemode_overflow_output_path")
    val overflowOutputPath: String? = null,
    @SerialName("codemode_has_external_network")
    val hasExternalNetwork: Boolean? = null,
    @SerialName("codemode_has_file_writes")
    val hasFileWrites: Boolean? = null,
    @SerialName("codemode_has_shell_calls")
    val hasShellCalls: Boolean? = null,
    @SerialName("codemode_memory_write_paths")
    val memoryWritePaths: List<String>? = null,
    @SerialName("codemode_referenced_gated_tools")
    val referencedGatedTools: List<String>? = null,
    @SerialName("codemode_subagent_gated_tools")
    val subagentGatedTools: List<String>? = null,
    @SerialName("codemode_has_dynamic_access")
    val hasDynamicToolAccess: Boolean? = null,
    @SerialName("codemode_script_sha256")
    val scriptSha256: String? = null,
    @SerialName("codemode_pending_snapshot")
    val pendingSnapshot: CodemodePendingSnapshot? = null,
    @SerialName("codemode_approval_grant")
    val approvalGrant: CodemodeApprovalGrant? = null,
    @SerialName("codemode_store_writes")
    val storeWrites: CodemodeStoreWrites? = null,
) : PartMetadata

@PublishedApi
internal val SUBAGENT_METADATA_SHAPE_KEYS: Set<String> = setOf(
    "title",
    "status",
    "summary",
    "toolsUsed",
    "editedPaths",
    "truncated",
    "logPath",
    "stepCount",
    "error",
    "modelId",
    "elapsedMs",
    "totalTokens",
    "startedAtEpochMs",
    "completedAtEpochMs",
    "presetId",
    "presetKey",
    "presetName",
    "presetRevision",
)

/**
 * 将 metadata 解析为类型化的 [PartMetadata], 解析失败或 metadata 为 null 时返回 null
 *
 * 由于 json 配置了 ignoreUnknownKeys, 不同 provider 的 metadata 互不干扰
 * (例如切换 provider 后, OpenAI 写入的 reasoning 元数据不会影响 Claude 的解析)。
 * 对所有字段均有默认值的 [CodemodeMetadata] / [SubagentMetadata]，额外校验至少包含一个特征键，
 * 避免仅含 `step_start` / `thoughtSignature` 等通用元数据的普通工具被误判。
 */
inline fun <reified T : PartMetadata> UIMessagePart.metadataAs(): T? = metadata?.let { obj ->
    if (T::class == CodemodeMetadata::class && obj.keys.none { it.startsWith("codemode_") }) {
        return null
    }
    if (T::class == SubagentMetadata::class && obj.keys.none { it in SUBAGENT_METADATA_SHAPE_KEYS }) {
        return null
    }
    runCatching { json.decodeFromJsonElement<T>(obj) }.getOrNull()
}

/**
 * 将类型化的 [PartMetadata] 编码为 metadata [JsonObject]
 *
 * 由于 json 配置了 explicitNulls = false, 值为 null 的字段不会写入
 */
inline fun <reified T : PartMetadata> T.toMetadata(): JsonObject =
    json.encodeToJsonElement(this).jsonObject
