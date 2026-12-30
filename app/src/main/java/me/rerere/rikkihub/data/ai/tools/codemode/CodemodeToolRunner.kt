package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolConcurrency
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.ui.CodemodeApprovalGrant
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.CodemodeNestedCallSummary
import me.rerere.ai.ui.CodemodePendingSnapshot
import me.rerere.ai.ui.CodemodeStoreWrites
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.SubagentMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.data.ai.mcp.LiveMcpToolPolicy
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.ai.tools.BoundWorkspace
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_ROUTED_PARAM
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.allowsWorkspaceTool
import me.rerere.rikkihub.data.ai.tools.hasToolBackend
import me.rerere.rikkihub.data.ai.tools.isWorkspaceEditorView
import me.rerere.rikkihub.data.ai.tools.markSubagentLogInterrupted
import me.rerere.rikkihub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkihub.data.ai.tools.subagentString
import me.rerere.rikkihub.data.ai.tools.toolEnabled
import me.rerere.rikkihub.data.ai.tools.workspaceToolViewFingerprint
import me.rerere.rikkihub.data.ai.tools.workspaceToolWritesFiles
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * Propagated into nested `subagent` executions started inside a Codemode script so
 * `WorkspaceSubagentRunner` filters child tools BEFORE stripping approvals (on both dynamic
 * snapshot and fallback paths) and re-checks admissibility at dispatch time.
 */
internal class CodemodeSubagentGrantElement(
    val workspaceId: String,
    /** null = unrestricted (e.g., `codemode_approval = never` or dynamic full grant). */
    val allowedStableIds: Set<String>?,
    val hasWritePermit: Boolean,
    val isCurrent: (WorkspaceEntity) -> Boolean = { true },
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CodemodeSubagentGrantElement>
}

data class CodemodeCallableEntry(
    val stableId: String,
    val originalName: String = stableId,
    val jsName: String,
    val namespace: String,
    val description: String,
    val parameters: InputSchema?,
    val tool: Tool,
    val deferred: Boolean = false,
    val mcp: LiveMcpToolPolicy? = null,
    val isSubagent: Boolean = false,
) {
    internal val textOnlySubagent: Boolean get() = isSubagent && namespace == "local"

    fun toDescriptor(needsApproval: Boolean = false): CodemodeToolDescriptor = CodemodeToolDescriptor(
        stableId = stableId,
        originalName = originalName,
        jsIdentifier = jsName,
        namespace = namespace,
        description = description,
        inputSchema = parameters,
        deferred = deferred,
        needsApproval = needsApproval,
    )
}

data class CodemodeApprovalAnalysis(
    val needsApproval: Boolean,
    val pendingSnapshot: CodemodePendingSnapshot,
    val hasDynamicAccess: Boolean,
    val scriptSha256: String,
)

/** Replays committed `store()` / `load()` deltas on the active conversation branch after the last context checkpoint. */
object CodemodeBranchStoreReplay {
    fun replay(
        activeMessages: List<UIMessage>,
        beforeMessageId: String?,
        beforePartIndex: Int,
        workspaceId: String,
        filesScope: String?,
    ): Map<String, JsonElement> {
        val lastCheckpointIdx = activeMessages.indexOfLast { it.isContextCheckpoint }
        val startIdx = if (lastCheckpointIdx >= 0) lastCheckpointIdx + 1 else 0
        val store = LinkedHashMap<String, JsonElement>()
        for (i in startIdx until activeMessages.size) {
            val msg = activeMessages[i]
            val isTargetMsg = beforeMessageId != null && msg.id.toString() == beforeMessageId
            val limit = if (isTargetMsg && beforePartIndex >= 0) beforePartIndex.coerceAtMost(msg.parts.size) else msg.parts.size
            for (p in 0 until limit) {
                val part = msg.parts[p] as? UIMessagePart.Tool ?: continue
                val meta = part.metadataAs<CodemodeMetadata>() ?: continue
                if (meta.codemodeStatus != "completed") continue
                val writes = meta.storeWrites ?: continue
                if (writes.workspaceId != workspaceId || writes.filesScope != filesScope) continue
                writes.delete?.forEach { store.remove(it) }
                writes.set?.forEach { (k, v) -> store[k] = v }
            }
            if (isTargetMsg) break
        }
        return store
    }
}

/**
 * Classifies side-effecting and hard-exclusive tools inside Codemode independently of user
 * `ToolConcurrency` parallel overrides (which only affect top-level batching).
 */
object CodemodeToolClassifier {
    private val READ_ONLY_BUILTIN_IDS = setOf(
        BuiltinToolIds.WORKSPACE_READ_FILE,
        BuiltinToolIds.WORKSPACE_LIST_FILES,
        BuiltinToolIds.WORKSPACE_SEARCH,
        BuiltinToolIds.WORKSPACE_SHELL_OUTPUT,
        BuiltinToolIds.MEMORY_READ,
        BuiltinToolIds.MEMORY_LIST,
        BuiltinToolIds.SEARCH_WEB,
        BuiltinToolIds.SCRAPE_WEB,
        BuiltinToolIds.GET_TIME_INFO,
        BuiltinToolIds.QUBAGU_RULES_READ,
        BuiltinToolIds.QUBAGU_RULES_TEST,
    )

    private val SHELL_IDS = setOf(
        BuiltinToolIds.WORKSPACE_SHELL,
        BuiltinToolIds.WORKSPACE_SHELL_KILL,
        BuiltinToolIds.BASH,
    )

    private val EXTERNAL_NET_IDS = setOf(
        BuiltinToolIds.SEARCH_WEB,
        BuiltinToolIds.SCRAPE_WEB,
    )

    val MEMORY_WRITE_IDS = setOf(
        BuiltinToolIds.MEMORY_WRITE,
        BuiltinToolIds.MEMORY_STR_REPLACE,
        BuiltinToolIds.MEMORY_APPEND,
        BuiltinToolIds.MEMORY_DELETE,
    )


    fun isSideEffecting(entry: CodemodeCallableEntry, args: JsonElement): Boolean {
        if (entry.mcp != null) return true
        if (entry.isSubagent) return true // Paid model call + potential child edits
        if (entry.stableId in READ_ONLY_BUILTIN_IDS) return false
        return true
    }

    fun isHardExclusive(entry: CodemodeCallableEntry, args: JsonElement, subagentWritable: Boolean = true): Boolean {
        if (entry.mcp != null) return entry.mcp.tool.readOnlyHint != true
        if (entry.isSubagent) return subagentWritable
        if (entry.stableId in READ_ONLY_BUILTIN_IDS || entry.stableId == BuiltinToolIds.WORKSPACE_SHELL_KILL) return false
        return true
    }

    fun isFileWrite(entry: CodemodeCallableEntry, args: JsonElement): Boolean =
        workspaceToolWritesFiles(entry.stableId, args)

    fun isShell(entry: CodemodeCallableEntry): Boolean = entry.stableId in SHELL_IDS

    fun isExternalNetwork(entry: CodemodeCallableEntry): Boolean =
        entry.mcp != null || entry.stableId in EXTERNAL_NET_IDS
}

/**
 * Coordinates end-to-end execution of a single `codemode` tool call:
 * - Static reachability analysis & frozen pending approval snapshot (`CodemodePendingSnapshot`)
 * - Pre-JS synchronous checkpoint persistence (`startedAt` + `runId`, fail-stop on DB failure)
 * - Live exhaustive approval & capability digest verification (`CodemodeApprovalGrant`)
 * - Acyclic lock ordering (`CodemodeRwBarrier` -> `WorkspaceWriteMutex` -> `withOperation`)
 * - Nested `subagent` metadata folding + dual-path child tool filtering (`CodemodeSubagentGrantElement`)
 * - Staged image vault (`CodemodeImageVault`) & persistent run log (`CodemodeRunLogStore`)
 */
class CodemodeToolRunner(
    private val workspace: WorkspaceEntity,
    private val filesScope: String?,
    private val policyEpoch: Long,
    private val entries: List<CodemodeCallableEntry>,
    private val workspaceRuntimeGate: WorkspaceRuntimeGate,
    private val loadWorkspace: suspend (String) -> WorkspaceEntity?,
    private val filesDir: File,
    private val cacheDir: File,
    private val filesManager: FilesManager?,
    private val mcpManager: McpManager?,
    private val assistantId: Uuid?,
    private val conversationId: Uuid?,
    private val sandbox: CodemodeQuickJsSandbox = sharedSandbox,
    private val readActiveMessages: (() -> List<UIMessage>)? = null,
    private val readCurrentToolPart: ((messageId: String?, partIndex: Int) -> UIMessagePart.Tool?)? = null,
    private val exposesToolOutputs: Boolean = false,
    private val hasReadbackTool: Boolean = false,
    private val isLowRamDevice: Boolean = false,
    private val workerApproval: (suspend (JsonElement) -> Boolean)? = null,
    /** 多工作区绑定切片（主区在前；单区为空列表以完全保留既有单区逻辑）。 */
    private val boundWorkspaces: List<BoundWorkspace> = emptyList(),
    /** 多工作区 Codemode 嵌套路由表：stableId → (精确 workspace 标签 → (目标切片, 目标嵌套原 Tool))。 */
    private val routedNestedTargets: Map<String, Map<String, Pair<BoundWorkspace, Tool>>> = emptyMap(),
    /** 签发时刻各云沙箱工作区的 sandboxViewToken（零网络，用于对齐 viewFingerprint 口径）。 */
    private val initialSandboxViewTokens: Map<String, String> = emptyMap(),
    /** 运行期读取最新云沙箱 sandboxViewToken（与 loadWorkspace 配对）。 */
    private val loadSandboxViewToken: (suspend (String) -> String?)? = null,
) {
    companion object {
        private val sharedSandbox = CodemodeQuickJsSandbox(maxConcurrentVms = 2)
        private val sharedLowRamSandbox = CodemodeQuickJsSandbox(
            maxConcurrentVms = 1,
            config = CodemodeSandboxConfig(memoryLimitBytes = CodemodeSandboxConfig.LOW_RAM_MEMORY_LIMIT_BYTES),
        )
        private val compactJson = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        private const val UI_THROTTLE_MS = 120L

        /**
         * Finishes an interrupted `codemode` tool card after process death / stop (mirrors `finishInterruptedSubagentTool`).
         */
        fun finishInterruptedCodemodeTool(tool: UIMessagePart.Tool, filesDir: File): UIMessagePart.Tool? {
            val meta = tool.metadataAs<CodemodeMetadata>() ?: return null
            if (tool.isExecuted) return null
            val runId = meta.runId
            val updatedCalls = meta.calls?.map { call ->
                if (call.status == "running") call.copy(status = "interrupted") else call
            }
            // Mark any running nested subagent log as interrupted too.
            val subagentDir = File(filesDir, FileFolders.SUBAGENT_RUNS)
            updatedCalls?.forEach { call ->
                val subPath = call.subagentLogPath?.substringAfterLast('/')
                if (subPath != null && call.subagentStatus == "running") {
                    runCatching { markSubagentLogInterrupted(File(subagentDir, subPath)) }
                }
            }
            val updatedMeta = meta.copy(
                codemodeStatus = "interrupted",
                calls = updatedCalls,
            )
            if (runId != null) {
                val existingDoc = meta.logPath?.let { CodemodeRunLogStore.readRunLog(filesDir, it) }
                val nextDoc = if (existingDoc != null) {
                    existingDoc.copy(
                        status = "interrupted",
                        calls = existingDoc.calls.map { if (it.status == "running") it.copy(status = "interrupted") else it },
                    )
                } else {
                    CodemodeRunLogDocument(runId = runId, status = "interrupted")
                }
                runCatching { CodemodeRunLogStore.writeRunLogAtomic(filesDir, nextDoc) }
            }
            val outputText = buildJsonObject {
                put("status", "outcome_unknown")
                put("started", tool.startedAt != null)
                put("tool", tool.toolName)
                put("error", "Codemode script execution was interrupted before completion; some side effects may have occurred.")
            }.toString()
            return tool.copy(
                output = listOf(UIMessagePart.Text(outputText)),
                metadata = CodemodeRunLogStore.mergeCodemodeMetadataPreservingOthers(tool.metadata, updatedMeta),
            )
        }
    }

    private val isMultiWorkspace: Boolean = boundWorkspaces.size >= 2
    private val entriesByJsName: Map<String, CodemodeCallableEntry> = entries.associateBy { it.jsName }
    private val descriptors: List<CodemodeToolDescriptor> = entries.map { entry ->
        entry.toDescriptor(needsApproval = isEntryApprovalGatedAcrossTargets(entry, workspace))
    }

    private fun isEntryApprovalGatedAcrossTargets(entry: CodemodeCallableEntry, primaryEntity: WorkspaceEntity): Boolean {
        val routed = routedNestedTargets[entry.stableId]
        if (!isMultiWorkspace || routed.isNullOrEmpty()) {
            return isEntryApprovalGated(entry, primaryEntity)
        }
        return routed.values.any { (bw, _) ->
            val targetEntity = bw.slice.workspaceEntity ?: return@any true
            isEntryApprovalGatedForTarget(entry, targetEntity)
        }
    }

    private fun isEntryApprovalGatedForTarget(entry: CodemodeCallableEntry, targetEntity: WorkspaceEntity): Boolean {
        if (targetEntity.resolvedCodemodeApproval == CodemodeApprovalPolicy.ALWAYS) return true
        return isEntryApprovalGated(entry, targetEntity)
    }

    /** 附加区审批策略不受主区 NEVER 豁免：只要该工具存在任一需批附加区目标，即返回 true。 */
    private fun hasExtraWorkspaceRequiringApproval(entry: CodemodeCallableEntry): Boolean {
        val routed = routedNestedTargets[entry.stableId] ?: return false
        return routed.values.any { (bw, _) ->
            if (bw.isPrimary) return@any false
            val entity = bw.slice.workspaceEntity ?: return@any true
            when (entity.resolvedCodemodeApproval) {
                CodemodeApprovalPolicy.NEVER -> false
                CodemodeApprovalPolicy.ALWAYS -> true
                CodemodeApprovalPolicy.FOLLOW_TOOLS -> isEntryApprovalGated(entry, entity)
            }
        }
    }

    fun computeCapabilityDigest(
        entity: WorkspaceEntity,
        epoch: Long,
        currentEntries: List<CodemodeCallableEntry> = entries,
        liveWorkspaces: Map<String, WorkspaceEntity> = emptyMap(),
        liveSandboxTokens: Map<String, String> = initialSandboxViewTokens,
    ): String {
        val sb = StringBuilder()
        sb.append(entity.id).append('|').append(filesScope.orEmpty()).append('|').append(epoch).append('|')
        sb.append(entity.resolvedCodemodeApproval.id).append('|')
        if (isMultiWorkspace) {
            for (bw in boundWorkspaces) {
                val targetEntity = liveWorkspaces[bw.id] ?: if (bw.id == entity.id) entity else bw.slice.workspaceEntity
                val targetEpoch = if (bw.id == entity.id) epoch else workspaceRuntimeGate.currentEpoch(bw.id)
                val targetSandboxToken = if (targetEntity?.isSandbox == true) {
                    liveSandboxTokens[bw.id] ?: initialSandboxViewTokens[bw.id]
                } else null
                val targetView = targetEntity?.let {
                    workspaceToolViewFingerprint(it, workspaceRuntimeGate.currentViewEpoch(bw.id), targetSandboxToken)
                } ?: bw.slice.viewFingerprint.orEmpty()
                sb.append("ws:").append(bw.id).append(':')
                    .append(targetEpoch).append(':')
                    .append(targetView).append(':')
                    .append(targetEntity?.resolvedCodemodeMode?.id ?: "missing").append(':')
                    .append(targetEntity?.resolvedCodemodeApproval?.id ?: "missing").append('|')
            }
        }
        for (e in currentEntries.sortedBy { it.stableId }) {
            val routed = routedNestedTargets[e.stableId]
            if (isMultiWorkspace && !routed.isNullOrEmpty()) {
                sb.append(e.stableId).append("=[")
                for ((label, pair) in routed) {
                    val bw = pair.first
                    val targetEntity = liveWorkspaces[bw.id] ?: if (bw.id == entity.id) entity else bw.slice.workspaceEntity
                    val gated = targetEntity == null || isEntryApprovalGatedForTarget(e, targetEntity)
                    sb.append(bw.id).append('@').append(label).append('=').append(if (gated) '1' else '0').append(',')
                }
                sb.append("];")
            } else {
                val gated = isEntryApprovalGated(e, entity)
                if (e.textOnlySubagent) sb.append("text:")
                e.mcp?.let { sb.append(it.serverId).append(':').append(it.authorization).append(':') }
                sb.append(e.stableId).append('=').append(if (gated) '1' else '0').append(';')
            }
        }
        return CodemodeSourceParser.sha256Hex(sb.toString())
    }

    private fun isEntryApprovalGated(entry: CodemodeCallableEntry, entity: WorkspaceEntity): Boolean {
        entry.mcp?.let { issued ->
            val live = mcpManager?.findLiveToolPolicy(issued.serverId, issued.tool.name, assistantId)
            return live != issued || issued.needsApproval
        }
        if (entry.isSubagent && entry.tool.needsApproval(JsonObject(emptyMap()))) return true
        if (!entry.textOnlySubagent && entry.stableId in WorkspaceToolEnablement.actionIds) {
            return resolveWorkspaceToolApproval(entry.stableId, entity.toolApprovalOverrides(), entity.remoteEnabled)
        }
        return runCatching { entry.tool.needsApproval(JsonObject(emptyMap())) }.getOrDefault(false)
    }

    private fun subagentGatedChildIds(entity: WorkspaceEntity): List<String> {
        if (entries.none { it.isSubagent && !it.textOnlySubagent }) return emptyList()
        val parsed = WorkspaceToolEnablement.tryParse(entity.toolEnablement) ?: return emptyList()
        val overrides = entity.toolApprovalOverrides()
        return WorkspaceToolEnablement.actionsFor(entity.mode)
            .filter { it != BuiltinToolIds.SUBAGENT && parsed.toolEnabled(it) && entity.hasToolBackend(it) }
            .filter { resolveWorkspaceToolApproval(it, overrides, entity.remoteEnabled) }
            .sorted()
    }

    fun analyzeApproval(args: JsonElement): CodemodeApprovalAnalysis {
        val rawCode = extractCode(args).orEmpty()
        val normalized = runCatching {
            CodemodeSourceParser.parse(rawCode, isRemoteWorkspace = workspace.remoteEnabled)
        }.getOrNull()
        val cleanCode = normalized?.executableCode ?: rawCode
        val sha256 = normalized?.scriptSha256 ?: CodemodeSourceParser.sha256Hex(rawCode)
        val nameToStable = LinkedHashMap<String, String>(entries.size * 2)
        for (e in entries) {
            nameToStable[e.jsName] = e.stableId
            nameToStable[e.originalName] = e.stableId
            nameToStable[e.stableId] = e.stableId
        }
        val gatedStableSet = entries
            .filter { isEntryApprovalGatedAcrossTargets(it, workspace) }
            .mapTo(LinkedHashSet()) { it.stableId }
        val extraApprovalStableSet = if (isMultiWorkspace) {
            entries.filter(::hasExtraWorkspaceRequiringApproval).mapTo(LinkedHashSet()) { it.stableId }
        } else emptySet()
        val reach = CodemodeScriptReach.analyze(
            code = cleanCode,
            toolNameToStableId = nameToStable,
            gatedStableIds = gatedStableSet,
            subagentStableId = BuiltinToolIds.SUBAGENT,
        )
        val gatedDirect = reach.matchedGatedStableIds.sorted()
        val gatedSubagent = if (reach.referencesSubagent) subagentGatedChildIds(workspace) else emptyList()
        val anyCallableGated = gatedStableSet.isNotEmpty()
        val extraReachNeedsApproval = if (isMultiWorkspace && extraApprovalStableSet.isNotEmpty()) {
            val extraReach = CodemodeScriptReach.analyze(
                code = cleanCode,
                toolNameToStableId = nameToStable,
                gatedStableIds = extraApprovalStableSet,
                subagentStableId = BuiltinToolIds.SUBAGENT,
            )
            extraReach.matchedGatedStableIds.isNotEmpty() || extraReach.hasDynamicAccess
        } else false
        val policy = workspace.resolvedCodemodeApproval
        val needs = when (policy) {
            // 助手要求确认派发时，脚本不能代替用户确认；主区 NEVER 绝不免除附加区审批。
            CodemodeApprovalPolicy.NEVER -> extraReachNeedsApproval ||
                (BuiltinToolIds.SUBAGENT in gatedStableSet && (reach.referencesSubagent || reach.hasDynamicAccess))
            CodemodeApprovalPolicy.ALWAYS -> true
            CodemodeApprovalPolicy.FOLLOW_TOOLS ->
                gatedDirect.isNotEmpty() ||
                    gatedSubagent.isNotEmpty() ||
                    (reach.hasDynamicAccess && anyCallableGated)
        }
        val digest = computeCapabilityDigest(workspace, policyEpoch)
        val snapshot = CodemodePendingSnapshot(
            workspaceId = workspace.id,
            filesScope = filesScope,
            scriptSha256 = sha256,
            displayedGatedStableIds = gatedDirect,
            displayedSubagentGatedStableIds = gatedSubagent,
            displayedDynamicAccess = reach.hasDynamicAccess,
            displayedCapabilityDigest = digest,
            approvalPolicy = policy.id,
            targetWorkspaceIds = boundWorkspaces.map { it.id }.takeIf { isMultiWorkspace },
            targetPolicyEpochs = boundWorkspaces.associate { it.id to it.slice.policyEpoch }.takeIf { isMultiWorkspace },
        )
        return CodemodeApprovalAnalysis(
            needsApproval = needs,
            pendingSnapshot = snapshot,
            hasDynamicAccess = reach.hasDynamicAccess,
            scriptSha256 = sha256,
        )
    }

    fun buildTool(): Tool {
        val spec = BuiltinToolCatalog.require(BuiltinToolIds.CODEMODE)
        return Tool(
            name = BuiltinToolIds.CODEMODE,
            description = spec.defaultDescription,
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("code", buildJsonObject {
                            put("type", "string")
                            put("description", "Async JavaScript body to execute in QuickJS. Use `await tools.<name>(args)`, `text(...)`, `image(...)`, `store(k, v)`, `load(k)`, `searchTools(query)`, `describeTool(name)`.")
                        })
                    },
                    required = listOf("code"),
                )
            },
            needsApproval = { args -> workerApproval == null && analyzeApproval(args).needsApproval },
            prepareApprovalMetadata = { args ->
                val analysis = analyzeApproval(args)
                CodemodeMetadata(
                    codemodeStatus = "pending",
                    scriptSha256 = analysis.scriptSha256,
                    hasDynamicToolAccess = analysis.hasDynamicAccess,
                    pendingSnapshot = analysis.pendingSnapshot,
                ).toMetadata()
            },
            execute = { args ->
                executeRun(args, ToolExecutionContext(toolCallId = "direct") { })
            },
            executeWithContext = { args, ctx ->
                executeRun(args, ctx)
            },
            concurrency = ToolConcurrency.Exclusive,
        )
    }

    private suspend fun executeRun(
        args: JsonElement,
        ctx: ToolExecutionContext,
    ): List<UIMessagePart> {
        val rawCode = extractCode(args)
            ?: return listOf(UIMessagePart.Text(errorJson("Missing required string parameter 'code'.")))
        val parsed = try {
            CodemodeSourceParser.parse(rawCode, isRemoteWorkspace = workspace.remoteEnabled)
        } catch (e: CodemodeSourceException) {
            return listOf(UIMessagePart.Text(errorJson(e.message ?: "Invalid codemode script.")))
        }

        val workerGrant = workerApproval?.let { approve ->
            val analysis = analyzeApproval(args)
            if (!analysis.needsApproval) return@let null
            if (!approve(args)) return listOf(UIMessagePart.Text(errorJson("Script declined. No tools were called.")))
            val snap = analysis.pendingSnapshot
            CodemodeApprovalGrant(
                conversationId = conversationId?.toString(),
                messageId = ctx.messageId,
                partIndex = ctx.partIndex.takeIf { it >= 0 },
                scriptSha256 = snap.scriptSha256,
                workspaceId = snap.workspaceId,
                filesScope = snap.filesScope,
                approvedStableIds = snap.displayedGatedStableIds,
                dynamicApprovedCapabilityDigest = snap.displayedCapabilityDigest,
                dynamicAccessApproved = snap.displayedDynamicAccess,
                approvalPolicyAtGrant = snap.approvalPolicy,
                targetWorkspaceIds = snap.targetWorkspaceIds,
            )
        }
        val runId = "cm_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val logPath = CodemodeRunLogStore.relativePathForRun(runId)
        CodemodeRunLogStore.activeRunIds.add(runId)
        var vault: CodemodeImageVault? = null
        val runStartNanos = System.nanoTime()
        val stateMutex = Mutex()
        val inlineCalls = ArrayList<CodemodeNestedCallSummary>()
        val fullLogCalls = ArrayList<CodemodeRunLogCallEntry>()
        var totalCalls = 0
        var callsTruncated = false
        var hasFileWrites = false
        var hasShellCalls = false
        var hasExternalNetwork = false
        val memoryWritePaths = LinkedHashSet<String>()
        var lastPublishNanos = 0L

        val currentPartSnapshot = readCurrentToolPart?.invoke(ctx.messageId, ctx.partIndex)
        val initialMeta = currentPartSnapshot?.metadataAs<CodemodeMetadata>()
        val approvalGrant = workerGrant ?: initialMeta?.approvalGrant

        fun buildCurrentMetadata(
            status: String,
            wallTimeMs: Long? = null,
            fullOutputPath: String? = null,
            overflowOutputPath: String? = null,
            storeWrites: CodemodeStoreWrites? = null,
        ): CodemodeMetadata = CodemodeRunLogStore.trimCardMetadataToBudget(
            CodemodeMetadata(
                runId = runId,
                codemodeStatus = status,
                wallTimeMs = wallTimeMs,
                totalCallCount = totalCalls,
                calls = inlineCalls.takeLast(CodemodeRunLogStore.MAX_INLINE_CALL_SUMMARIES),
                callsTruncated = callsTruncated || inlineCalls.size > CodemodeRunLogStore.MAX_INLINE_CALL_SUMMARIES,
                logPath = logPath,
                fullOutputPath = fullOutputPath,
                overflowOutputPath = overflowOutputPath,
                hasFileWrites = hasFileWrites,
                hasShellCalls = hasShellCalls,
                hasExternalNetwork = hasExternalNetwork,
                hasDynamicToolAccess = initialMeta?.hasDynamicToolAccess,
                scriptSha256 = parsed.scriptSha256,
                pendingSnapshot = initialMeta?.pendingSnapshot,
                approvalGrant = approvalGrant,
                storeWrites = storeWrites,
                memoryWritePaths = memoryWritePaths.toList().takeIf { it.isNotEmpty() },
            ),
        )

        suspend fun publishProgress(force: Boolean, status: String = "running") {
            val now = System.nanoTime()
            val meta = stateMutex.withLock {
                if (!force && TimeUnit.NANOSECONDS.toMillis(now - lastPublishNanos) < UI_THROTTLE_MS) {
                    return
                }
                lastPublishNanos = now
                buildCurrentMetadata(status)
            }
            ctx.publishMetadata(meta.toMetadata())
        }

        try {
            // Synchronous fail-stop checkpoint BEFORE entering QuickJS: persist runId + startedAt so crash recovery
            // NEVER re-runs an already-started script.
            val startedNow = Clock.System.now()
            val runningMeta = CodemodeMetadata(
                runId = runId,
                codemodeStatus = "running",
                totalCallCount = 0,
                calls = emptyList(),
                callsTruncated = false,
                logPath = logPath,
                scriptSha256 = parsed.scriptSha256,
                hasDynamicToolAccess = initialMeta?.hasDynamicToolAccess,
                pendingSnapshot = initialMeta?.pendingSnapshot,
                approvalGrant = approvalGrant,
            )
            ctx.persistCheckpoint { part ->
                part.copy(
                    startedAt = part.startedAt ?: startedNow,
                    metadata = CodemodeRunLogStore.mergeCodemodeMetadataPreservingOthers(part.metadata, runningMeta),
                )
            }

            val initialStore = readActiveMessages?.invoke()?.let { active ->
                CodemodeBranchStoreReplay.replay(
                    activeMessages = active,
                    beforeMessageId = ctx.messageId,
                    beforePartIndex = ctx.partIndex,
                    workspaceId = workspace.id,
                    filesScope = filesScope,
                )
            }.orEmpty()

            val activeVault = if (filesManager != null) {
                CodemodeImageVault(runId = runId, cacheDir = cacheDir, filesManager = filesManager)
            } else {
                CodemodeImageVault(runId = runId, cacheDir = cacheDir, commitToFilesManager = { null })
            }
            vault = activeVault
            val rwBarrier = CodemodeRwBarrier()

            val parentOpContext = workspaceRuntimeGate.captureOperationContext(currentCoroutineContext())
            val businessContext = parentOpContext + CodemodeImageVaultElement(activeVault) + CodemodeExecutionElement

            val effectiveSandbox = if (isLowRamDevice && sandbox === sharedSandbox) {
                sharedLowRamSandbox
            } else {
                sandbox
            }

            val sandboxResult = effectiveSandbox.execute(
                rawCode = rawCode,
                tools = descriptors,
                initialStore = initialStore,
                isRemoteWorkspace = workspace.remoteEnabled,
                businessContextElements = businessContext,
                onInvokeTool = { seq, descriptor, callArgs ->
                    val entry = entriesByJsName[descriptor.jsIdentifier]
                        ?: return@execute CodemodeToolCallResult(
                            ok = false,
                            error = "Tool '${descriptor.jsIdentifier}' is not registered in this snapshot.",
                            code = "TOOL_NOT_FOUND",
                        )

                    // 1. Live fail-closed workspace + approval verification
                    val latestWs = loadWorkspace(workspace.id)
                        ?: return@execute CodemodeToolCallResult(
                            ok = false,
                            error = "Workspace ${workspace.id} no longer exists.",
                            code = "WORKSPACE_MISSING",
                        )
                    if (!latestWs.filesReady) {
                        return@execute CodemodeToolCallResult(
                            ok = false,
                            error = "Workspace ${workspace.id} is unavailable (status=${latestWs.shellStatus}).",
                            code = "WORKSPACE_NOT_READY",
                        )
                    }
                    if (latestWs.resolvedCodemodeMode == CodemodeMode.OFF) {
                        return@execute CodemodeToolCallResult(
                            ok = false,
                            error = "Codemode has been disabled for this workspace.",
                            code = "CODEMODE_DISABLED",
                        )
                    }

                    // Multi-workspace routed tool: resolve exact target workspace before approval & execution
                    val routedMap = routedNestedTargets[entry.stableId]
                    val targetBound: BoundWorkspace?
                    val effectiveEntry: CodemodeCallableEntry
                    val effectiveArgs: JsonElement
                    val targetLatestWs: WorkspaceEntity
                    if (isMultiWorkspace && routedMap != null) {
                        val obj = callArgs as? JsonObject
                        val rawLabel = (obj?.get(WORKSPACE_ROUTED_PARAM) as? JsonPrimitive)
                            ?.takeIf { it.isString }?.content?.trim()
                        if (rawLabel.isNullOrEmpty()) {
                            return@execute CodemodeToolCallResult(
                                ok = false,
                                error = "Missing required parameter '$WORKSPACE_ROUTED_PARAM'. Valid values: ${routedMap.keys.joinToString(", ")}",
                                code = "WORKSPACE_REQUIRED",
                            )
                        }
                        val resolvedPair = routedMap[rawLabel]
                            ?: return@execute CodemodeToolCallResult(
                                ok = false,
                                error = "Workspace '$rawLabel' is not available for '${entry.jsName}'. Valid values: ${routedMap.keys.joinToString(", ")}",
                                code = "WORKSPACE_INVALID",
                            )
                        targetBound = resolvedPair.first
                        effectiveEntry = entry.copy(tool = resolvedPair.second)
                        effectiveArgs = JsonObject(obj - WORKSPACE_ROUTED_PARAM)
                        targetLatestWs = if (targetBound.id == latestWs.id) latestWs else {
                            loadWorkspace(targetBound.id)
                                ?: return@execute CodemodeToolCallResult(
                                    ok = false,
                                    error = "Target workspace '${targetBound.label}' no longer exists.",
                                    code = "WORKSPACE_MISSING",
                                )
                        }
                        if (!targetLatestWs.filesReady) {
                            return@execute CodemodeToolCallResult(
                                ok = false,
                                error = "Target workspace '${targetBound.label}' is unavailable (status=${targetLatestWs.shellStatus}).",
                                code = "WORKSPACE_NOT_READY",
                            )
                        }
                        if (targetLatestWs.resolvedCodemodeMode == CodemodeMode.OFF) {
                            return@execute CodemodeToolCallResult(
                                ok = false,
                                error = "Codemode is disabled for target workspace '${targetBound.label}'.",
                                code = "CODEMODE_DISABLED",
                            )
                        }
                    } else {
                        targetBound = null
                        effectiveEntry = entry
                        effectiveArgs = callArgs
                        targetLatestWs = latestWs
                    }

                    val liveWorkspacesMap = if (isMultiWorkspace) {
                        buildMap {
                            put(latestWs.id, latestWs)
                            put(targetLatestWs.id, targetLatestWs)
                            for (bw in boundWorkspaces) {
                                if (bw.id !in this) {
                                    loadWorkspace(bw.id)?.let { put(bw.id, it) }
                                }
                            }
                        }
                    } else emptyMap()
                    val liveSandboxTokensMap = if (loadSandboxViewToken != null) {
                        buildMap {
                            val candidates = if (isMultiWorkspace) liveWorkspacesMap.values else listOf(latestWs, targetLatestWs)
                            for (ws in candidates) {
                                if (ws.isSandbox && ws.id !in this) {
                                    loadSandboxViewToken.invoke(ws.id)?.let { put(ws.id, it) }
                                }
                            }
                        }
                    } else initialSandboxViewTokens

                    val approvalError = verifyRuntimeApproval(
                        entry = effectiveEntry,
                        primaryLatestWs = latestWs,
                        targetLatestWs = targetLatestWs,
                        isPrimaryTarget = targetBound?.isPrimary ?: true,
                        liveWorkspaces = liveWorkspacesMap,
                        liveSandboxTokens = liveSandboxTokensMap,
                        grant = approvalGrant,
                        ctx = ctx,
                        scriptSha256 = parsed.scriptSha256,
                    )
                    if (approvalError != null) {
                        return@execute CodemodeToolCallResult(
                            ok = false,
                            error = approvalError,
                            code = "APPROVAL_REQUIRED",
                        )
                    }

                    val callId = "step_$seq"
                    val argsPreview = formatArgsPreview(callArgs)
                    val sideEffect = CodemodeToolClassifier.isSideEffecting(effectiveEntry, effectiveArgs)
                    val subagentWritable = effectiveEntry.isSubagent && !effectiveEntry.textOnlySubagent &&
                        isSubagentPotentiallyWritable(targetLatestWs, approvalGrant, effectiveArgs, liveSandboxTokensMap)
                    val hardExclusive = CodemodeToolClassifier.isHardExclusive(effectiveEntry, effectiveArgs, subagentWritable)

                    val callStartNanos = System.nanoTime()
                    stateMutex.withLock {
                        totalCalls++
                        if (CodemodeToolClassifier.isFileWrite(effectiveEntry, effectiveArgs)) hasFileWrites = true
                        if (CodemodeToolClassifier.isShell(effectiveEntry)) hasShellCalls = true
                        if (CodemodeToolClassifier.isExternalNetwork(effectiveEntry)) hasExternalNetwork = true
                        inlineCalls += CodemodeNestedCallSummary(
                            id = callId,
                            name = entry.jsName,
                            stableId = entry.stableId,
                            argsPreview = argsPreview,
                            status = "running",
                        )
                        if (fullLogCalls.size < CodemodeRunLogStore.MAX_LOG_CALL_ENTRIES) {
                            fullLogCalls += CodemodeRunLogCallEntry(
                                id = callId,
                                name = entry.jsName,
                                stableId = entry.stableId,
                                argsPreview = argsPreview,
                                status = "running",
                            )
                        } else {
                            callsTruncated = true
                        }
                    }

                    if (sideEffect) {
                        val cpMeta = stateMutex.withLock { buildCurrentMetadata("running") }
                        ctx.persistCheckpoint { part ->
                            part.copy(metadata = CodemodeRunLogStore.mergeCodemodeMetadataPreservingOthers(part.metadata, cpMeta))
                        }
                    } else {
                        publishProgress(force = false)
                    }

                    // 2. Execute under strict acyclic lock ordering:
                    //    CodemodeRwBarrier -> WorkspaceWriteMutex -> withOperation (on ACTUAL target workspace!)
                    val nestedResult = executeNestedEntry(
                        callId = callId,
                        parentCtx = ctx,
                        entry = effectiveEntry,
                        callArgs = effectiveArgs,
                        latestWs = targetLatestWs,
                        grant = approvalGrant,
                        hardExclusive = hardExclusive,
                        subagentWritable = subagentWritable,
                        rwBarrier = rwBarrier,
                        vault = vault,
                        liveSandboxTokens = liveSandboxTokensMap,
                        onSubagentProgress = { subMeta ->
                            stateMutex.withLock {
                                updateCallRecordLocked(inlineCalls, fullLogCalls, callId) { summary, logEntry ->
                                    summary.copy(
                                        subagentStepCount = subMeta.stepCount,
                                        subagentStatus = subMeta.status,
                                        subagentLogPath = subMeta.logPath,
                                    ) to logEntry.copy(
                                        subagentStepCount = subMeta.stepCount,
                                        subagentStatus = subMeta.status,
                                        subagentLogPath = subMeta.logPath,
                                    )
                                }
                            }
                            publishProgress(force = false)
                        },
                    )

                    val durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callStartNanos)
                    stateMutex.withLock {
                        nestedResult.memoryWritePath?.let { memoryWritePaths += it }
                        updateCallRecordLocked(inlineCalls, fullLogCalls, callId) { summary, logEntry ->
                            summary.copy(
                                status = nestedResult.stepStatus,
                                durationMs = durationMs,
                                errorPreview = nestedResult.callResult.error?.take(240),
                            ) to logEntry.copy(
                                status = nestedResult.stepStatus,
                                durationMs = durationMs,
                                errorPreview = nestedResult.callResult.error?.take(500),
                                diffPreview = nestedResult.diffPreview?.take(CodemodeRunLogStore.MAX_DIFF_PREVIEW_CHARS),
                            )
                        }
                    }
                    publishProgress(force = false)
                    nestedResult.callResult
                },
                onSpillFullOutput = { fullText ->
                    val overflowPath = runCatching {
                        CodemodeRunLogStore.writeOverflowOutputAtomic(filesDir, runId, fullText)
                    }.getOrNull()
                    if (exposesToolOutputs && hasReadbackTool) {
                        val toolOutDir = File(filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
                        val outName = "codemode_$runId.txt"
                        runCatching { File(toolOutDir, outName).writeText(fullText, Charsets.UTF_8) }
                        "/${FileFolders.TOOL_OUTPUTS}/$outName"
                    } else {
                        overflowPath
                    }
                },
            )

            // Accept ONLY images explicitly returned by the script via `image(...)`
            sandboxResult.imageRequests.forEach { vault.acceptRequest(it) }
            val committedImages = vault.commitAndCleanup()

            val finalStatus = when (sandboxResult.status) {
                CodemodeRunStatus.COMPLETED -> "completed"
                CodemodeRunStatus.FAILED -> "failed"
                CodemodeRunStatus.ABORTED -> "aborted"
                CodemodeRunStatus.TIMED_OUT -> "timed_out"
            }

            // Transactional store/load: commit storeWrites ONLY when script completed cleanly!
            val committedStoreWrites = if (sandboxResult.status == CodemodeRunStatus.COMPLETED && !sandboxResult.storeDelta.isEmpty()) {
                CodemodeStoreWrites(
                    workspaceId = workspace.id,
                    filesScope = filesScope,
                    set = sandboxResult.storeDelta.set.takeIf { it.isNotEmpty() },
                    delete = sandboxResult.storeDelta.delete.takeIf { it.isNotEmpty() },
                )
            } else {
                null
            }

            val finalOverflowPath = sandboxResult.fullOutputSpilledPath?.takeIf { it.startsWith("/${FileFolders.CODEMODE_RUNS}/") }
            val finalFullOutputPath = sandboxResult.fullOutputSpilledPath?.takeIf { it.startsWith("/${FileFolders.TOOL_OUTPUTS}/") }

            val runDoc = stateMutex.withLock {
                CodemodeRunLogDocument(
                    runId = runId,
                    status = finalStatus,
                    wallTimeMs = sandboxResult.wallTimeMs,
                    calls = fullLogCalls.toList(),
                    callsTruncated = callsTruncated,
                )
            }
            runCatching { CodemodeRunLogStore.writeRunLogAtomic(filesDir, runDoc) }

            val finalMeta = stateMutex.withLock {
                buildCurrentMetadata(
                    status = finalStatus,
                    wallTimeMs = sandboxResult.wallTimeMs,
                    fullOutputPath = finalFullOutputPath,
                    overflowOutputPath = finalOverflowPath,
                    storeWrites = committedStoreWrites,
                )
            }
            ctx.publishMetadata(finalMeta.toMetadata())

            val outputParts = ArrayList<UIMessagePart>()
            if (sandboxResult.outputText.isNotEmpty() || committedImages.isEmpty()) {
                outputParts += UIMessagePart.Text(sandboxResult.outputText.ifEmpty { "(no output)" })
            }
            outputParts += committedImages
            return outputParts
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                vault?.discardAll()
                val wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - runStartNanos)
                val subagentDir = File(filesDir, FileFolders.SUBAGENT_RUNS)
                val (runDoc, finalMeta) = stateMutex.withLock {
                    for (i in inlineCalls.indices) {
                        if (inlineCalls[i].status == "running") {
                            inlineCalls[i] = inlineCalls[i].copy(status = "cancelled")
                        }
                        val subLog = inlineCalls[i].subagentLogPath?.substringAfterLast('/')
                        if (subLog != null && inlineCalls[i].subagentStatus == "running") {
                            runCatching { markSubagentLogInterrupted(File(subagentDir, subLog)) }
                        }
                    }
                    for (i in fullLogCalls.indices) {
                        if (fullLogCalls[i].status == "running") {
                            fullLogCalls[i] = fullLogCalls[i].copy(status = "cancelled")
                        }
                    }
                    CodemodeRunLogDocument(
                        runId = runId,
                        status = "cancelled",
                        wallTimeMs = wallMs,
                        calls = fullLogCalls.toList(),
                        callsTruncated = callsTruncated,
                    ) to buildCurrentMetadata(status = "cancelled", wallTimeMs = wallMs)
                }
                runCatching { CodemodeRunLogStore.writeRunLogAtomic(filesDir, runDoc) }
                runCatching { ctx.publishMetadata(finalMeta.toMetadata()) }
            }
            throw cancelled
        } finally {
            runCatching { vault?.discardAll() }
            CodemodeRunLogStore.activeRunIds.remove(runId)
        }
    }

    private data class NestedCallOutcome(
        val callResult: CodemodeToolCallResult,
        val stepStatus: String,
        val diffPreview: String? = null,
        val memoryWritePath: String? = null,
    )

    private suspend fun executeNestedEntry(
        callId: String,
        parentCtx: ToolExecutionContext,
        entry: CodemodeCallableEntry,
        callArgs: JsonElement,
        latestWs: WorkspaceEntity,
        grant: CodemodeApprovalGrant?,
        hardExclusive: Boolean,
        subagentWritable: Boolean,
        rwBarrier: CodemodeRwBarrier,
        vault: CodemodeImageVault,
        liveSandboxTokens: Map<String, String> = initialSandboxViewTokens,
        onSubagentProgress: suspend (SubagentMetadata) -> Unit,
    ): NestedCallOutcome {
        val subagentGrantElement = if (entry.isSubagent && !entry.textOnlySubagent) {
            val allowedIds = computeSubagentAllowedStableIds(latestWs, grant, liveSandboxTokens)
            CodemodeSubagentGrantElement(
                workspaceId = latestWs.id,
                allowedStableIds = allowedIds,
                hasWritePermit = subagentWritable,
                isCurrent = { current ->
                    current.resolvedCodemodeMode != CodemodeMode.OFF &&
                        latestWs.resolvedCodemodeApproval == current.resolvedCodemodeApproval &&
                        latestWs.toolApprovals == current.toolApprovals &&
                        (grant?.dynamicAccessApproved != true ||
                            computeCapabilityDigest(
                                entity = current,
                                epoch = workspaceRuntimeGate.currentEpoch(current.id),
                                liveSandboxTokens = liveSandboxTokens,
                            ) == grant.dynamicApprovedCapabilityDigest)
                },
            )
        } else {
            EmptyCoroutineContext
        }

        suspend fun runBody(): NestedCallOutcome {
            if (entry.mcp != null && mcpManager != null) {
                val obj = (callArgs as? JsonObject) ?: JsonObject(emptyMap())
                val mcpRes = try {
                    mcpManager.callToolStructured(
                        issued = entry.mcp,
                        args = obj,
                        assistantId = assistantId,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (t: Throwable) {
                    return NestedCallOutcome(
                        callResult = CodemodeToolCallResult(
                            ok = false,
                            error = t.message ?: t.javaClass.simpleName,
                            code = "MCP_EXCEPTION",
                        ),
                        stepStatus = "error",
                    )
                }
                val stagedRefs = mcpRes.images.mapNotNull { img ->
                    runCatching { vault.stageBytes(img.bytes, img.mimeType) }.getOrNull()
                }
                if (mcpRes.isError) {
                    val errText = (mcpRes.texts + listOfNotNull(mcpRes.structuredContent?.toString()) + mcpRes.warnings)
                        .distinct().joinToString("\n").ifBlank { "MCP tool returned isError=true" }
                    return NestedCallOutcome(
                        callResult = CodemodeToolCallResult(ok = false, error = errText, code = "MCP_ERROR"),
                        stepStatus = "error",
                    )
                }
                val value = buildMcpJsonResult(mcpRes.texts, mcpRes.structuredContent, stagedRefs, mcpRes.warnings)
                return NestedCallOutcome(
                    callResult = CodemodeToolCallResult(ok = true, value = value),
                    stepStatus = "ok",
                )
            }

            val childCtx = ToolExecutionContext(
                toolCallId = "${parentCtx.toolCallId}:${callId}_${entry.stableId}",
                publishMetadataCallback = { childMeta ->
                    if (entry.isSubagent) {
                        val sub = runCatching {
                            compactJson.decodeFromJsonElement(SubagentMetadata.serializer(), childMeta)
                        }.getOrNull()
                        if (sub != null) onSubagentProgress(sub)
                    }
                },
                messageId = parentCtx.messageId,
                partIndex = parentCtx.partIndex,
            )
            val parts = try {
                withContext(subagentGrantElement) {
                    entry.tool.executeWithContext?.invoke(callArgs, childCtx)
                        ?: entry.tool.execute(callArgs)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                return NestedCallOutcome(
                    callResult = CodemodeToolCallResult(
                        ok = false,
                        error = t.message ?: t.javaClass.simpleName,
                        code = "TOOL_EXCEPTION",
                    ),
                    stepStatus = "error",
                )
            }
            return adaptToolParts(entry, callArgs, parts)
        }

        return when {
            entry.isSubagent && !subagentWritable -> rwBarrier.withReadOnlySubagentPermit { runBody() }
            // 保留脚本内的写屏障。工作区许可只由子工具取得，不能被并行子协程继承。
            entry.isSubagent -> rwBarrier.withWritePermit { runBody() }
            hardExclusive -> rwBarrier.withWritePermit {
                workspaceRuntimeGate.withWorkspaceWriteAdmission(latestWs.id) { runBody() }
            }
            else -> rwBarrier.withReadPermit { runBody() }
        }
    }

    private fun adaptToolParts(
        entry: CodemodeCallableEntry,
        callArgs: JsonElement,
        parts: List<UIMessagePart>,
    ): NestedCallOutcome {
        var diffPreview: String? = null
        val textBlocks = ArrayList<String>()
        for (p in parts) {
            if (p is UIMessagePart.Text) {
                textBlocks += p.text
                if (diffPreview == null) {
                    diffPreview = p.metadataAs<DiffMetadata>()?.diff
                }
            }
        }
        val combined = textBlocks.joinToString("\n").trim()
        val parsedJson = if (combined.startsWith("{") || combined.startsWith("[")) {
            runCatching { compactJson.parseToJsonElement(combined) }.getOrNull()
        } else {
            null
        }
        val obj = parsedJson as? JsonObject
        if (obj != null) {
            if (obj["locked"]?.jsonPrimitive?.booleanOrNull == true) {
                val msg = obj["error"]?.jsonPrimitive?.contentOrNull ?: "File or chapter is locked as final."
                return NestedCallOutcome(
                    callResult = CodemodeToolCallResult(ok = false, value = obj, error = msg, code = "LOCKED", locked = true),
                    stepStatus = "locked",
                    diffPreview = diffPreview,
                )
            }
            // Detect WorkspaceToolSnapshot unavailable / outcome_unknown
            val statusStr = obj["status"]?.jsonPrimitive?.contentOrNull
            if (statusStr == "unavailable" || statusStr == "outcome_unknown") {
                val msg = obj["error"]?.jsonPrimitive?.contentOrNull ?: "Tool status: $statusStr"
                return NestedCallOutcome(
                    callResult = CodemodeToolCallResult(ok = false, value = obj, error = msg, code = statusStr.uppercase()),
                    stepStatus = statusStr,
                    diffPreview = diffPreview,
                )
            }
            // Detect explicit error-only JSON objects
            val errorField = obj["error"]?.jsonPrimitive?.contentOrNull
            if (errorField != null && obj.size <= 2 && obj["ok"]?.jsonPrimitive?.booleanOrNull != true && obj["exitCode"] == null) {
                return NestedCallOutcome(
                    callResult = CodemodeToolCallResult(ok = false, value = obj, error = errorField, code = "TOOL_ERROR"),
                    stepStatus = "error",
                    diffPreview = diffPreview,
                )
            }
        }
        val memoryPath = if (entry.stableId in CodemodeToolClassifier.MEMORY_WRITE_IDS) {
            (callArgs as? JsonObject)?.get("path")?.jsonPrimitive?.contentOrNull
        } else {
            null
        }
        val returnValue = parsedJson ?: JsonPrimitive(combined)
        return NestedCallOutcome(
            callResult = CodemodeToolCallResult(ok = true, value = returnValue),
            stepStatus = "ok",
            diffPreview = diffPreview,
            memoryWritePath = memoryPath,
        )
    }

    private fun buildMcpJsonResult(
        texts: List<String>,
        structured: JsonElement?,
        imageRefs: List<String>,
        warnings: List<String>,
    ): JsonElement {
        if (structured != null && imageRefs.isEmpty() && warnings.isEmpty()) {
            return structured
        }
        if (texts.size == 1 && imageRefs.isEmpty() && warnings.isEmpty() && structured == null) {
            val single = texts.first().trim()
            if (single.startsWith("{") || single.startsWith("[")) {
                runCatching { compactJson.parseToJsonElement(single) }.getOrNull()?.let { return it }
            }
            return JsonPrimitive(texts.first())
        }
        return buildJsonObject {
            if (structured != null) put("structuredContent", structured)
            if (texts.isNotEmpty()) put("text", texts.joinToString("\n"))
            if (imageRefs.isNotEmpty()) {
                put("imageRefs", buildJsonArray { imageRefs.forEach { add(JsonPrimitive(it)) } })
            }
            if (warnings.isNotEmpty()) {
                put("warnings", buildJsonArray { warnings.forEach { add(JsonPrimitive(it)) } })
            }
        }
    }

    private fun verifyRuntimeApproval(
        entry: CodemodeCallableEntry,
        primaryLatestWs: WorkspaceEntity,
        targetLatestWs: WorkspaceEntity,
        isPrimaryTarget: Boolean,
        liveWorkspaces: Map<String, WorkspaceEntity>,
        liveSandboxTokens: Map<String, String> = initialSandboxViewTokens,
        grant: CodemodeApprovalGrant?,
        ctx: ToolExecutionContext,
        scriptSha256: String,
    ): String? {
        val targetPolicy = targetLatestWs.resolvedCodemodeApproval
        val effectivePolicy = if (isPrimaryTarget) primaryLatestWs.resolvedCodemodeApproval else targetPolicy
        val requiresGrant = when (effectivePolicy) {
            CodemodeApprovalPolicy.ALWAYS -> true
            CodemodeApprovalPolicy.FOLLOW_TOOLS -> isEntryApprovalGated(entry, targetLatestWs) ||
                (entry.isSubagent && subagentGatedChildIds(targetLatestWs).isNotEmpty())
            CodemodeApprovalPolicy.NEVER -> entry.isSubagent && isEntryApprovalGated(entry, targetLatestWs)
        }
        val livePrimaryEpoch = workspaceRuntimeGate.currentEpoch(primaryLatestWs.id)
        val liveDigest = computeCapabilityDigest(
            entity = primaryLatestWs,
            epoch = livePrimaryEpoch,
            liveWorkspaces = liveWorkspaces,
            liveSandboxTokens = liveSandboxTokens,
        )
        if (entry.mcp != null && grant != null &&
            grant.dynamicApprovedCapabilityDigest != liveDigest
        ) {
            return "MCP authorization changed after approval. The previous grant is no longer valid."
        }
        if (!requiresGrant) return null
        if (grant == null) {
            return "Tool '${entry.stableId}' requires user approval before execution."
        }
        if (grant.workspaceId != primaryLatestWs.id ||
            grant.filesScope != filesScope ||
            grant.scriptSha256 != scriptSha256
        ) {
            return "Codemode approval grant does not match this script or workspace scope."
        }
        if (isMultiWorkspace && !isPrimaryTarget &&
            grant.targetWorkspaceIds?.contains(targetLatestWs.id) != true
        ) {
            return "Codemode approval grant does not cover target workspace '${targetLatestWs.id}'."
        }
        if (conversationId != null && grant.conversationId != null && grant.conversationId != conversationId.toString()) {
            return "Codemode approval grant does not match this conversation."
        }
        if (ctx.messageId != null && grant.messageId != null && grant.messageId != ctx.messageId) {
            return "Codemode approval grant does not match this message."
        }
        if (ctx.partIndex >= 0 && grant.partIndex != null && grant.partIndex != ctx.partIndex) {
            return "Codemode approval grant does not match this tool call index."
        }
        val liveEntryGated = isEntryApprovalGated(entry, targetLatestWs)
        val liveSubagentGatedChildren = if (entry.isSubagent) subagentGatedChildIds(targetLatestWs) else emptyList()
        val liveGated = liveEntryGated || liveSubagentGatedChildren.isNotEmpty()
        // Under ALWAYS, once a bound grant for this exact script & location exists, ungated/read-only tools
        // are automatically covered without needing to appear in displayedGatedStableIds.
        if (effectivePolicy == CodemodeApprovalPolicy.ALWAYS && !liveGated) {
            return null
        }
        val approvedSet = grant.approvedStableIds.orEmpty().toSet()
        if (entry.stableId in approvedSet) {
            return null
        }
        // When `subagent` itself is ungated (default) and gated child tools triggered approval,
        // approving those child tools also authorizes dispatching the subagent.
        if (entry.isSubagent && !liveEntryGated && liveSubagentGatedChildren.isNotEmpty() &&
            liveSubagentGatedChildren.all { it in approvedSet }
        ) {
            return null
        }
        if (grant.dynamicAccessApproved == true) {
            if (liveDigest == grant.dynamicApprovedCapabilityDigest) {
                return null
            }
            return "Workspace or MCP permissions changed after approval; re-approval is required for dynamic tool '${entry.stableId}'."
        }
        return "Tool '${entry.stableId}' was not covered by the approved Codemode grant."
    }

    private fun computeSubagentAllowedStableIds(
        latestWs: WorkspaceEntity,
        grant: CodemodeApprovalGrant?,
        liveSandboxTokens: Map<String, String> = initialSandboxViewTokens,
    ): Set<String>? {
        val policy = latestWs.resolvedCodemodeApproval
        if (policy == CodemodeApprovalPolicy.NEVER) return null
        val parsed = WorkspaceToolEnablement.tryParse(latestWs.toolEnablement) ?: return emptySet()
        val enabledIds = WorkspaceToolEnablement.actionsFor(latestWs.mode)
            .filterTo(LinkedHashSet()) { it != BuiltinToolIds.SUBAGENT && parsed.toolEnabled(it) && latestWs.hasToolBackend(it) }
        val overrides = latestWs.toolApprovalOverrides()
        val ungated = enabledIds.filterTo(LinkedHashSet()) { !resolveWorkspaceToolApproval(it, overrides, latestWs.remoteEnabled) }
        if (grant == null) {
            return if (policy == CodemodeApprovalPolicy.ALWAYS) emptySet() else ungated
        }
        if (grant.dynamicAccessApproved == true) {
            val liveDigest = computeCapabilityDigest(
                entity = latestWs,
                epoch = workspaceRuntimeGate.currentEpoch(latestWs.id),
                liveSandboxTokens = liveSandboxTokens,
            )
            if (liveDigest == grant.dynamicApprovedCapabilityDigest) return enabledIds
        }
        val approved = grant.approvedStableIds.orEmpty().toSet()
        return ungated + enabledIds.intersect(approved)
    }

    private fun isSubagentPotentiallyWritable(
        latestWs: WorkspaceEntity,
        grant: CodemodeApprovalGrant?,
        args: JsonElement,
        liveSandboxTokens: Map<String, String> = initialSandboxViewTokens,
    ): Boolean {
        val agent = (args as? JsonObject)?.subagentString("agent") ?: WorkspaceSubagentPresets.DEFAULT_AGENT
        val preset = if (agent == WorkspaceSubagentPresets.DEFAULT_AGENT) null else {
            WorkspaceSubagentPresets.tryParse(latestWs.subagentPresets)?.firstOrNull { it.enabled && it.key == agent }
                ?: return false
        }
        val allowed = computeSubagentAllowedStableIds(latestWs, grant, liveSandboxTokens)
            ?: WorkspaceToolEnablement.actionsFor(latestWs.mode)
                .filterTo(LinkedHashSet()) { it != BuiltinToolIds.SUBAGENT && latestWs.hasToolBackend(it) }
        return allowed.any { id ->
            preset.allowsWorkspaceTool(id) && (id == BuiltinToolIds.WORKSPACE_SHELL ||
                id == BuiltinToolIds.BASH || workspaceToolWritesFiles(id, JsonNull))
        }
    }

    private fun extractCode(args: JsonElement): String? {
        val obj = args as? JsonObject ?: return null
        return obj["code"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    private fun errorJson(msg: String): String = buildJsonObject {
        put("error", msg)
    }.toString()

    private fun formatArgsPreview(args: JsonElement): String {
        val raw = args.toString()
        return if (raw.length <= 120) raw else raw.take(117) + "..."
    }

    private fun updateCallRecordLocked(
        inlineList: MutableList<CodemodeNestedCallSummary>,
        logList: MutableList<CodemodeRunLogCallEntry>,
        callId: String,
        transform: (CodemodeNestedCallSummary, CodemodeRunLogCallEntry) -> Pair<CodemodeNestedCallSummary, CodemodeRunLogCallEntry>,
    ) {
        val iIdx = inlineList.indexOfLast { it.id == callId }
        val lIdx = logList.indexOfLast { it.id == callId }
        if (iIdx >= 0 && lIdx >= 0) {
            val (nextSummary, nextLog) = transform(inlineList[iIdx], logList[lIdx])
            inlineList[iIdx] = nextSummary
            logList[lIdx] = nextLog
        } else if (iIdx >= 0) {
            val dummy = CodemodeRunLogCallEntry(id = callId, name = inlineList[iIdx].name.orEmpty(), stableId = inlineList[iIdx].stableId.orEmpty(), status = inlineList[iIdx].status.orEmpty())
            inlineList[iIdx] = transform(inlineList[iIdx], dummy).first
        }
    }
}
