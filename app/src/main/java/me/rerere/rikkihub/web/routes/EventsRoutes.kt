package me.rerere.rikkihub.web.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.http.content.suppressCompression
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToStream
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.cli.AcpRuntimeInfo
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliProcessState
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FolderRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import me.rerere.rikkihub.web.WebSettingsSnapshotCache
import me.rerere.rikkihub.web.WebSettingsSnapshotResult
import me.rerere.rikkihub.web.acceptsGzipEncoding
import me.rerere.rikkihub.web.canUseSiwc
import me.rerere.rikkihub.web.matchesIfNoneMatch
import me.rerere.rikkihub.web.projectSettingsForWeb
import me.rerere.rikkihub.web.runWhileAuthValid
import me.rerere.rikkihub.web.dto.ConversationListInvalidateEvent
import me.rerere.rikkihub.web.dto.FolderListEvent
import me.rerere.rikkihub.web.dto.toDto
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

internal fun AcpSessionManager.webRuntime(
    process: CliProcessState,
    cli: ConversationCliSession?,
    runtime: AcpRuntimeInfo = process.runtime.value,
): AcpRuntimeInfo {
    if (process.agentId != CliAgent.AGY) return runtime
    val channel = liveChannel(process.conversationId)?.takeIf {
        it.isOpen && it.sessionId == cli?.acpSessionId && processState(process.conversationId)?.runtime === process.runtime
    }
    return runtime.copy(
        currentModelId = runtime.currentModelId.takeUnless { channel == null || channel.modelUnconfirmed },
        currentModeId = runtime.currentModeId.takeUnless { channel == null || channel.isChoiceUnconfirmed("mode") },
        configOptions = runtime.configOptions.map {
            if (channel == null || channel.isChoiceUnconfirmed(it.id)) it.copy(currentValue = "") else it
        },
    )
}

/**
 * Multiplexed server-sent events stream.
 *
 * A single `/api/events` connection carries several event types, distinguished by the
 * SSE `event:` field, so new event kinds can be added without opening a new connection:
 *  - `settings`                     -> full Settings snapshot
 *  - `conversation_list_invalidate` -> the conversation list for an assistant changed
 *  - `folders`                      -> the folder list for an assistant changed
 *  - `workspace_update`             -> workspace rows changed (ids only), App/Web 修改互可见
 *  - `draft_handoffs`               -> 手机传给网页的草稿有增减
 *
 * Per-conversation streaming (generation updates) keeps its own dedicated connection
 * at `/api/conversations/{id}/stream`.
 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
fun Route.eventsRoutes(
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    workspaceRepository: WorkspaceRepository,
    subagentPresetRepository: SubagentPresetRepository? = null,
    acpSessionManager: AcpSessionManager? = null,
    boardChanges: kotlinx.coroutines.flow.Flow<Unit>? = null,
    draftHandoffChanges: kotlinx.coroutines.flow.Flow<Unit>? = null,
    creatorSkill: me.rerere.rikkihub.data.creator.CreatorSkillService? = null,
    backgroundShellManager: me.rerere.rikkihub.service.BackgroundShellManager? = null,
    sandboxService: me.rerere.rikkihub.data.workspace.WorkspaceSandboxService? = null,
) {
    val snapshotCache = WebSettingsSnapshotCache()

    get("/settings/snapshot") {
        val settings = settingsStore.settingsFlow.value
        val canUseSiwc = call.canUseSiwc()
        val wantsGzip = acceptsGzipEncoding(call.request.headers[HttpHeaders.AcceptEncoding])
        val result = snapshotCache.getOrCompute(
            settings = settings,
            canUseSiwc = canUseSiwc,
        )
        call.response.header(HttpHeaders.CacheControl, "private, no-cache")
        call.response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
        when (result) {
            is WebSettingsSnapshotResult.Cached -> {
                val useGzip = wantsGzip && result.gzipBytes != null && result.gzipEtag != null
                val etag = if (useGzip) result.gzipEtag!! else result.identityEtag
                call.response.header(HttpHeaders.ETag, etag)
                call.suppressCompression()
                if (matchesIfNoneMatch(call.request.headers[HttpHeaders.IfNoneMatch], etag)) {
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                if (useGzip) {
                    call.response.header(HttpHeaders.ContentEncoding, "gzip")
                }
                call.respondBytes(
                    bytes = if (useGzip) result.gzipBytes!! else result.identityBytes,
                    contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8),
                )
            }

            is WebSettingsSnapshotResult.Uncached -> {
                call.respondOutputStream(ContentType.Application.Json.withCharset(Charsets.UTF_8)) {
                    withContext(Dispatchers.IO) {
                        JsonInstant.encodeToStream(JsonObject.serializer(), result.json, this@respondOutputStream)
                    }
                }
            }
        }
    }
    sse("/events") {
        heartbeat {
            period = 15.seconds
        }

        runWhileAuthValid {
            // Projected settings snapshot; StateFlow emits the current value
            // immediately on connect. NEVER serialize the raw Settings — it
            // contains live credentials (provider keys, MCP oauth, proxy/webdav
            // passwords). The projection masks secrets to "+Configured flags (see WebSettingsProjection).
            val settingsEvents = if (call.request.queryParameters["settings"] == "stream") {
                // Clients opt in to a streamed snapshot so large presets are never
                // serialized as one SSE line. Keep the existing wire for older clients.
                settingsStore.settingsFlow.map { EventPayload("settings_changed", "{}") }
            } else settingsStore.settingsFlow.map { settings ->
                EventPayload(
                    event = "settings",
                    json = JsonInstant.encodeBuffered(JsonObject.serializer(), projectSettingsForWeb(settings, call.canUseSiwc()))
                )
            }.distinctUntilChanged()

            // Conversation list invalidation, scoped to the currently selected assistant.
            val conversationListEvents = settingsStore.settingsFlow
                .map { it.assistantId }
                .distinctUntilChanged()
                .flatMapLatest { assistantId ->
                    combine(
                        conversationRepo.observeConversationInvalidationRows(assistantId),
                        chatService.getConversationJobs()
                    ) { rows, generationJobs ->
                        val activeJobIds = if (generationJobs.isEmpty()) {
                            emptySet()
                        } else {
                            generationJobs.keys.mapTo(HashSet(generationJobs.size * 2)) { it.toString() }
                        }
                        // Key per conversation folds in generation state (so start/stop invalidates the
                        // sidebar even when content isn't persisted) and folderId (so moving a
                        // conversation between folders invalidates other clients' folder views).
                        rows.map { row ->
                            buildString {
                                append(row.id)
                                append('|')
                                append(row.updateAt)
                                append('|')
                                append(row.id in activeJobIds)
                                append('|')
                                append(row.folderId)
                            }
                        }
                    }
                        .distinctUntilChanged()
                        .map { assistantId }
                }
                .map { assistantId ->
                    EventPayload(
                        event = "conversation_list_invalidate",
                        json = JsonInstant.encodeToString(
                            ConversationListInvalidateEvent(
                                assistantId = assistantId.toString(),
                                timestamp = System.currentTimeMillis()
                            )
                        )
                    )
                }

            // Folder list for the currently selected assistant (Room flow emits on any change).
            val folderEvents = settingsStore.settingsFlow
                .map { it.assistantId }
                .distinctUntilChanged()
                .flatMapLatest { assistantId ->
                    folderRepo.getFoldersOfAssistant(assistantId).map { folders ->
                        EventPayload(
                            event = "folders",
                            json = JsonInstant.encodeToString(
                                FolderListEvent(
                                    assistantId = assistantId.toString(),
                                    folders = folders.map { it.toDto() }
                                )
                            )
                        )
                    }
                }

            // Workspace 失效事件: Room listFlow 任意行变化后 diff 相邻快照, 推出受影响
            // 的 workspaceIds (含新增/删除)。首个快照不算变更 —— 页面加载时已自行拉取。
            // diff 逻辑在 WorkspaceInvalidation.kt; previous 缓存每订阅独立, 不跨连接共享。
            val workspaceEvents = workspaceUpdateEvents(workspaceRepository.listFlow()).map { event ->
                EventPayload(event = "workspace_update", json = JsonInstant.encodeToString(event))
            }
            // 云沙箱配置表变化（如首次懒创建写入 sandbox_id）与内存态变化（uncertainCreate / PAUSED / LOST / RUNNING）
            // 复用现有 workspace_update 失效通道；Web 端拉取 GET /workspaces/{id} 为零远端唤醒查询，不会触发计费。
            val sandboxConfigEvents = if (sandboxService == null) emptyFlow() else kotlinx.coroutines.flow.flow {
                var previous: Map<String, me.rerere.rikkihub.data.db.entity.WorkspaceSandboxConfigEntity>? = null
                sandboxService.observeAllConfigs().collect { current ->
                    val prev = previous
                    previous = current
                    if (prev != null) {
                        val changed = buildSet {
                            for ((id, entity) in current) if (prev[id] != entity) add(id)
                            for (id in prev.keys) if (id !in current) add(id)
                        }
                        if (changed.isNotEmpty()) {
                            emit(
                                EventPayload(
                                    event = "workspace_update",
                                    json = JsonInstant.encodeToString(
                                        me.rerere.rikkihub.web.dto.WorkspaceUpdateEvent(
                                            workspaceIds = changed.toList(),
                                            timestamp = System.currentTimeMillis(),
                                        ),
                                    ),
                                ),
                            )
                        }
                    }
                }
            }
            val sandboxRuntimeEvents = sandboxService?.runtimeStateChangedIds?.map { workspaceId ->
                EventPayload(
                    event = "workspace_update",
                    json = JsonInstant.encodeToString(
                        me.rerere.rikkihub.web.dto.WorkspaceUpdateEvent(
                            workspaceIds = listOf(workspaceId),
                            timestamp = System.currentTimeMillis(),
                        ),
                    ),
                )
            } ?: emptyFlow()
            // Library-only edits (including unassigned roles) must invalidate every client too.
            val presetEvents = subagentPresetRepository?.libraryFlow()?.map {
                EventPayload(event = "subagent_presets_update", json = "{\"timestamp\":${System.currentTimeMillis()}}")
            } ?: emptyFlow()
            val skillEvents = creatorSkill?.revision?.map {
                EventPayload("configuration_results", "{}")
            } ?: emptyFlow()
            val cliRuntimeEvents = if (acpSessionManager == null) emptyFlow() else
                acpSessionManager.state.flatMapLatest { processState ->
                    if (processState == null) {
                        flowOf(
                            EventPayload(
                                event = "cli_runtime",
                                json = JsonInstant.encodeToString(CliRuntimeSseEvent(active = false))
                            )
                        )
                    } else {
                        var commandRevision = Uuid.random().toString()
                        var previous = processState.runtime.value
                        processState.runtime.map { update ->
                            val cli = chatService.getConversationIfLoaded(processState.conversationId)?.cliSession
                            val runtime = acpSessionManager.webRuntime(processState, cli, update)
                            if (runtime.commandsReady != previous.commandsReady || runtime.commands != previous.commands ||
                                runtime.configOptions != previous.configOptions || runtime.models != previous.models ||
                                runtime.modes != previous.modes
                            ) commandRevision = Uuid.random().toString()
                            previous = runtime
                            EventPayload(
                                event = "cli_runtime",
                                json = JsonInstant.encodeToString(
                                    CliRuntimeSseEvent(
                                        active = true,
                                        conversationId = processState.conversationId.toString(),
                                        agentId = processState.agentId,
                                        busy = processState.busy,
                                        commandsReady = runtime.commandsReady,
                                        commandRevision = commandRevision,
                                        currentModelId = runtime.effectiveModelId,
                                        currentModeId = runtime.configOptions.firstOrNull { it.category == "mode" }
                                            ?.currentValue?.takeIf { it.isNotBlank() } ?: runtime.currentModeId,
                                        usedTokens = runtime.usedTokens,
                                        contextTokens = runtime.contextTokens,
                                        title = runtime.title,
                                    )
                                )
                            )
                        }
                    }
                }
            val sharedRuntimeEvents = workspaceRepository.sharedRuntimeManager()?.sharedRuntimeState
                ?.map { snap ->
                    EventPayload(
                        event = "shared_runtime_update",
                        json = JsonInstant.encodeToString(
                            SharedRuntimeSseEvent(
                                status = snap.status,
                                ready = snap.ready,
                                installing = snap.installing,
                                runtimeGeneration = snap.runtimeGeneration,
                                revision = snap.revision,
                                timestamp = System.currentTimeMillis(),
                            )
                        )
                    )
                }
                ?.distinctUntilChanged { a, b -> a.json.substringBefore(",\"timestamp\"") == b.json.substringBefore(",\"timestamp\"") }
                ?: emptyFlow()
            // Room emits an initial invalidation on each new subscription, including reconnects.
            val workEvents = chatService.work?.ledger?.observeChanges()?.conflate()?.transform {
                emit(EventPayload("work_changed", """{"revision":${System.currentTimeMillis()}}"""))
                delay(250)
            } ?: emptyFlow()
            val boardSignalFlows = buildList {
                if (boardChanges != null) add(boardChanges)
                chatService.boardSteward?.running?.let { flow -> add(flow.map { }) }
                chatService.boardSteward?.activity?.let { flow -> add(flow.map { }) }
            }
            val boardEvents = if (boardSignalFlows.isEmpty()) {
                emptyFlow()
            } else {
                merge(*boardSignalFlows.toTypedArray()).conflate().transform {
                    emit(EventPayload("board_changed", """{"revision":${System.currentTimeMillis()}}"""))
                    delay(250)
                }
            }
            val backgroundTasksSyncEvents = if (backgroundShellManager != null) {
                flowOf(EventPayload(event = "background_tasks_sync", json = "{}"))
            } else {
                emptyFlow()
            }
            val backgroundTaskEvents = backgroundShellManager?.events?.map { event ->
                EventPayload(
                    event = "background_tasks",
                    json = JsonInstant.encodeToString(event.toSseDto()),
                )
            } ?: emptyFlow()
            val backgroundKeepAliveEvents = backgroundShellManager?.keepAliveState?.map { state ->
                EventPayload(
                    event = "background_keep_alive",
                    json = JsonInstant.encodeToString(state.toDto()),
                )
            }?.distinctUntilChanged() ?: emptyFlow()
            merge(
                workEvents,
                boardEvents,
                settingsEvents,
                conversationListEvents,
                folderEvents,
                workspaceEvents,
                sandboxConfigEvents,
                sandboxRuntimeEvents,
                presetEvents,
                skillEvents,
                cliRuntimeEvents,
                sharedRuntimeEvents,
                backgroundTasksSyncEvents,
                backgroundTaskEvents,
                backgroundKeepAliveEvents,
                draftHandoffChanges?.map { EventPayload("draft_handoffs", "{}") } ?: emptyFlow(),
            ).collect { payload ->
                send(data = payload.json, event = payload.event)
            }
        }
    }
}

@Serializable
private data class SharedRuntimeSseEvent(
    val status: String,
    val ready: Boolean,
    val installing: Boolean,
    val runtimeGeneration: String = "",
    val revision: Long = 0L,
    val timestamp: Long = 0L,
)

@Serializable
private data class CliRuntimeSseEvent(
    val active: Boolean,
    val conversationId: String? = null,
    val agentId: String? = null,
    val busy: Boolean = false,
    val commandsReady: Boolean = false,
    val commandRevision: String? = null,
    val currentModelId: String? = null,
    val currentModeId: String? = null,
    val usedTokens: Long? = null,
    val contextTokens: Long? = null,
    val title: String? = null,
)

private data class EventPayload(
    val event: String,
    val json: String,
)
