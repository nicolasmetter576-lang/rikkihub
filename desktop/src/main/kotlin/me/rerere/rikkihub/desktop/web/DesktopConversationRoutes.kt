package me.rerere.rikkihub.desktop.web

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkihub.desktop.chat.DesktopChatCoordinator
import me.rerere.rikkihub.desktop.chat.DesktopChatError
import me.rerere.rikkihub.desktop.chat.DesktopLiveConversationState
import me.rerere.rikkihub.desktop.storage.DesktopConversation
import me.rerere.rikkihub.desktop.storage.DesktopConversationStore
import me.rerere.rikkihub.desktop.storage.DesktopFtsIndex
import me.rerere.rikkihub.desktop.storage.DesktopMessageNode
import me.rerere.rikkihub.desktop.storage.DesktopSearchResult
import me.rerere.rikkihub.desktop.storage.DesktopSettingsStore
import me.rerere.rikkihub.desktop.storage.SearchSort
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.runWhileAuthValid
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private const val MAX_NODE_UPDATES_PER_EVENT = 8
private const val DESKTOP_SSE_NODE_COALESCE_MS = 30L
private val METADATA_PATCH_ALLOWED_KEYS = setOf("title", "customSystemPrompt")

fun Route.desktopConversationRoutes(
    coordinator: DesktopChatCoordinator,
    conversationStore: DesktopConversationStore,
    ftsIndex: DesktopFtsIndex,
    settingsStore: DesktopSettingsStore,
    fileUrlMapper: DesktopFileUrlMapper,
    shutdownSignal: StateFlow<Boolean>,
) {
    route("/conversations") {
        // GET /api/conversations - Active conversations of current assistant
        get {
            val assistantId = call.request.queryParameters["assistantId"]
                ?.takeIf { it.isNotBlank() }
                ?.toDesktopUuid("assistantId")
                ?: settingsStore.current.assistantId
            val generating = coordinator.generatingConversationIds.value
            val items = conversationStore.listConversations(assistantId).map { summary ->
                summary.toListDto(isGenerating = summary.id in generating)
            }
            call.respond(HttpStatusCode.OK, items)
        }

        // GET /api/conversations/paged?offset=0&limit=20&query=...&folderId=...&assistantId=...
        get("/paged") {
            val assistantId = call.request.queryParameters["assistantId"]
                ?.takeIf { it.isNotBlank() }
                ?.toDesktopUuid("assistantId")
                ?: settingsStore.current.assistantId
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
            val query = call.request.queryParameters["query"]
            val folderId = call.request.queryParameters["folderId"]

            val page = conversationStore.listConversationsPaged(
                assistantId = assistantId,
                folderId = folderId,
                query = query,
                offset = offset,
                limit = limit,
            )
            val generating = coordinator.generatingConversationIds.value
            call.respond(
                HttpStatusCode.OK,
                DesktopPagedResultDto(
                    items = page.items.map { it.toListDto(isGenerating = it.id in generating) },
                    nextOffset = page.nextOffset,
                    hasMore = page.hasMore,
                ),
            )
        }

        // GET /api/conversations/search?query=...&sort=RELEVANCE|NEWEST_FIRST|OLDEST_FIRST&assistantId=...&offset=0&limit=50
        // Directly returns a JSON array List<DesktopSearchResult>.
        get("/search") {
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            if (query.isEmpty()) {
                call.respond(HttpStatusCode.OK, emptyList<DesktopSearchResult>())
                return@get
            }
            val assistantId = call.request.queryParameters["assistantId"]
                ?.takeIf { it.isNotBlank() }
                ?.toDesktopUuid("assistantId")
                ?.toString()
            val sort = call.request.queryParameters["sort"]
                ?.takeIf { it.isNotBlank() }
                ?.let { raw ->
                    runCatching { SearchSort.valueOf(raw.uppercase()) }.getOrNull()
                        ?: throw BadRequestException("Invalid sort")
                }
                ?: SearchSort.RELEVANCE
            val offset = call.request.queryParameters["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
            val results = ftsIndex.search(
                query = query,
                sort = sort,
                assistantId = assistantId,
                offset = offset,
                limit = limit,
            )
            call.respond(HttpStatusCode.OK, results)
        }

        // GET /api/conversations/{id}
        get("/{id}") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val state = coordinator.getLiveState(id)
                ?: throw NotFoundException("Conversation not found")
            call.respond(
                HttpStatusCode.OK,
                state.conversation.toDto(
                    fileUrlMapper = fileUrlMapper,
                    isGenerating = state.isGenerating,
                    replyMessageId = state.replyMessageId?.toString(),
                ),
            )
        }

        // PUT /api/conversations/{id} - Merge-patch title / customSystemPrompt
        put("/{id}") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val body = call.receive<JsonObject>()
            val existing = conversationStore.getConversation(id)
                ?: throw NotFoundException("Conversation not found")
            val assistant = settingsStore.getAssistant(existing.assistantId)
                ?: throw NotFoundException("Assistant not found")

            body.keys.firstOrNull { it !in METADATA_PATCH_ALLOWED_KEYS }?.let { unknown ->
                throw BadRequestException("Unknown field: $unknown")
            }

            var patchTitle = false
            var nextTitle: String? = null
            body["title"]?.let { value ->
                val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                    ?: throw BadRequestException("title must be a string")
                if (raw.isEmpty()) throw BadRequestException("title must not be blank")
                patchTitle = true
                nextTitle = raw
            }

            var patchPrompt = false
            var nextPrompt: String? = null
            body["customSystemPrompt"]?.let { value ->
                val raw = when {
                    value is JsonNull -> ""
                    value is JsonPrimitive && value.isString -> value.content.ifBlank { "" }
                    else -> throw BadRequestException("customSystemPrompt must be a string or null")
                }
                if (raw.isNotEmpty() && !assistant.allowConversationSystemPrompt) {
                    throw BadRequestException("Conversation system prompt is not enabled for this assistant")
                }
                patchPrompt = true
                nextPrompt = raw
            }

            if (!patchTitle && !patchPrompt) {
                throw BadRequestException("Empty patch")
            }

            val updated = conversationStore.updateMetadata(
                id = id,
                title = nextTitle,
                updateTitle = patchTitle,
                customSystemPrompt = nextPrompt,
                updateCustomSystemPrompt = patchPrompt,
            )
            coordinator.refreshFromStore(id, updated)
            val state = coordinator.getLiveState(id)
            call.respond(
                HttpStatusCode.OK,
                (state?.conversation ?: updated).toDto(
                    fileUrlMapper = fileUrlMapper,
                    isGenerating = state?.isGenerating == true,
                    replyMessageId = state?.replyMessageId?.toString(),
                ),
            )
        }

        // DELETE /api/conversations/{id}?includeRestore=true
        delete("/{id}") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val nextGeneration = coordinator.softDeleteConversation(id)
            if (call.request.queryParameters["includeRestore"] == "true") {
                call.respond(HttpStatusCode.OK, mapOf("generation" to nextGeneration.toString()))
            } else {
                call.respond(HttpStatusCode.NoContent)
            }
        }

        // POST /api/conversations/{id}/restore
        post("/{id}/restore") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val body = call.receive<JsonObject>()
            val generation = body["generation"]?.jsonPrimitive?.longOrNull
                ?: throw BadRequestException("Missing deleted conversation generation")
            coordinator.restoreConversation(id, generation)
            call.respond(HttpStatusCode.OK, mapOf("status" to "restored"))
        }

        // POST /api/conversations/{id}/pin
        post("/{id}/pin") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val updated = conversationStore.togglePin(id)
            coordinator.refreshFromStore(id, updated)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/regenerate-title
        post("/{id}/regenerate-title") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            if (!conversationStore.existsConversation(id)) {
                throw NotFoundException("Conversation not found")
            }
            coordinator.triggerTitleGeneration(id, force = true)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // GET /api/conversations/{id}/title
        get("/{id}/title") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val title = conversationStore.getConversationTitle(id)
                ?: throw NotFoundException("Conversation not found")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(HttpStatusCode.OK, mapOf("title" to title))
        }

        // POST /api/conversations/{id}/title
        post("/{id}/title") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val request = call.receive<DesktopUpdateConversationTitleRequest>()
            val title = request.title.trim()
            if (title.isEmpty()) throw BadRequestException("Title must not be blank")
            val updated = conversationStore.updateTitle(id, title)
            coordinator.refreshFromStore(id, updated)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/move
        post("/{id}/move") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val request = call.receive<DesktopMoveConversationRequest>()
            val targetAssistantId = request.assistantId.toDesktopUuid("assistant id")
            if (settingsStore.getAssistant(targetAssistantId) == null) {
                throw BadRequestException("Assistant not found")
            }
            val updated = conversationStore.moveToAssistant(id, targetAssistantId)
            coordinator.refreshFromStore(id, updated)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/folder
        post("/{id}/folder") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val request = call.receive<DesktopMoveConversationToFolderRequest>()
            val folderId = request.folderId?.takeIf { it.isNotBlank() }?.toDesktopUuid("folder id")
            val updated = conversationStore.moveToFolder(id, folderId)
            coordinator.refreshFromStore(id, updated)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // GET /api/conversations/{id}/send-receipt/{operation}
        get("/{id}/send-receipt/{operation}") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val operation = call.parameters["operation"].toDesktopUuid("send operation")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val receipt = coordinator.getSendReceipt(id, operation)
            call.respond(
                HttpStatusCode.OK,
                buildJsonObject {
                    put("accepted", receipt.accepted)
                    receipt.phase?.let { put("phase", it) }
                    receipt.messageId?.let { put("messageId", it.toString()) }
                },
            )
        }

        // DELETE /api/conversations/{id}/send-receipt/{operation}
        delete("/{id}/send-receipt/{operation}") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val operation = call.parameters["operation"].toDesktopUuid("send operation")
            val cancelled = coordinator.cancelSendReceipt(id, operation)
            call.respond(HttpStatusCode.OK, mapOf("cancelled" to cancelled))
        }

        // POST /api/conversations/{id}/messages -> 202 {"status":"accepted","messageId":"..."}
        post("/{id}/messages") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val request = call.receive<DesktopSendMessageRequest>()
            val folderId = request.folderId?.takeIf { it.isNotBlank() }?.toDesktopUuid("folder id")
            val webOperation = request.webOperation?.takeIf { it.isNotBlank() }?.toDesktopUuid("send operation")
            val messageId = request.messageId?.takeIf { it.isNotBlank() }?.toDesktopUuid("message id")
            val expectedAssistantId = request.expectedAssistantId?.takeIf { it.isNotBlank() }
                ?.toDesktopUuid("assistant id")

            val result = coordinator.sendMessage(
                conversationId = id,
                rawParts = request.parts,
                folderId = folderId,
                answer = request.answer,
                webOperation = webOperation,
                messageId = messageId,
                initialTitle = request.initialTitle,
                expectedAssistantId = expectedAssistantId,
                expectedBranch = request.expectedBranch,
            )
            call.respond(
                HttpStatusCode.Accepted,
                buildJsonObject {
                    put("status", result.status)
                    result.messageId?.let { put("messageId", it.toString()) }
                },
            )
        }

        // POST /api/conversations/{id}/stop
        post("/{id}/stop") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val replyId = call.request.queryParameters["replyId"]?.takeIf { it.isNotBlank() }
                ?.toDesktopUuid("reply id")
            coordinator.stopGeneration(id, replyId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "stopped"))
        }

        // POST /api/conversations/{id}/messages/{messageId}/edit -> 202 {"status":"accepted","undo":...,"branch":...,"replyPathKey":...}
        post("/{id}/messages/{messageId}/edit") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val messageId = call.parameters["messageId"].toDesktopUuid("message id")
            val request = call.receive<DesktopEditMessageRequest>()
            val result = coordinator.editMessage(
                conversationId = id,
                messageId = messageId,
                rawParts = request.parts,
                expectedBranch = request.expectedBranch,
                expectedNodeId = request.expectedNodeId?.takeIf { it.isNotBlank() }?.toDesktopUuid("message node id"),
                expectedCurrentId = request.expectedCurrentId?.takeIf { it.isNotBlank() }
                    ?.toDesktopUuid("current message id"),
                expectedReplyEpoch = request.expectedReplyEpoch,
                expectedPathStamp = request.expectedPathStamp,
            )
            call.respond(
                HttpStatusCode.Accepted,
                mapOf(
                    "status" to "accepted",
                    "undo" to result.undoToken,
                    "branch" to result.branch,
                    "replyPathKey" to result.replyPathKey,
                ),
            )
        }

        // POST /api/conversations/{id}/regenerate -> 202 {"status":"accepted","replyId":...}
        post("/{id}/regenerate") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val request = call.receive<DesktopRegenerateRequest>()
            val messageId = request.messageId.toDesktopUuid("message id")
            val operationId = request.operationId?.takeIf { it.isNotBlank() }?.toDesktopUuid("operation id")
            val replyId = coordinator.regenerate(
                conversationId = id,
                messageId = messageId,
                expectedReplyEpoch = request.expectedReplyEpoch,
                expectedPathStamp = request.expectedPathStamp,
                operationId = operationId,
            )
            call.respond(
                HttpStatusCode.Accepted,
                buildJsonObject {
                    put("status", "accepted")
                    replyId?.let { put("replyId", it.toString()) }
                },
            )
        }

        // POST /api/conversations/{id}/nodes/{nodeId}/select -> 202 {"status":"accepted"}
        post("/{id}/nodes/{nodeId}/select") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val nodeId = call.parameters["nodeId"].toDesktopUuid("node id")
            val request = call.receive<DesktopSelectMessageNodeRequest>()
            coordinator.selectCandidate(
                conversationId = id,
                nodeId = nodeId,
                selectIndex = request.selectIndex,
                expectedCurrentId = request.expectedCurrentId?.takeIf { it.isNotBlank() }
                    ?.toDesktopUuid("current message id"),
                expectedTargetId = request.expectedTargetId?.takeIf { it.isNotBlank() }
                    ?.toDesktopUuid("target message id"),
                expectedReplyEpoch = request.expectedReplyEpoch,
                expectedPathStamp = request.expectedPathStamp,
                locateNodeId = request.locate?.nodeId?.toDesktopUuid("locate node id"),
                locateMessageId = request.locate?.messageId?.toDesktopUuid("locate message id"),
            )
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // GET /api/conversations/{id}/nodes/{nodeId}/location
        get("/{id}/nodes/{nodeId}/location") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val nodeId = call.parameters["nodeId"].toDesktopUuid("node id")
            val messageId = call.request.queryParameters["messageId"]
                ?.takeIf { it.isNotBlank() }
                ?.toDesktopUuid("message id")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val state = coordinator.getLiveState(id)
                ?: throw NotFoundException("Conversation not found")
            val conversation = state.conversation
            val location = conversationStore.locateNode(id, nodeId, messageId)
                ?: throw NotFoundException("Message not found")
            val node = conversation.messageNodes.getOrNull(location.nodeIndex)
                ?: throw NotFoundException("Message not found")
            val visible = node.currentMessage.id == location.messageId
            val path = conversation.messageNodes.take(location.nodeIndex + 1).mapIndexed { idx, n ->
                val selectedMsgId = if (idx == location.nodeIndex) location.messageId else n.currentMessage.id
                DesktopHistoryRefDto(nodeId = n.id.toString(), messageId = selectedMsgId.toString())
            }
            call.respond(
                HttpStatusCode.OK,
                DesktopMessageLocationDto(
                    visible = visible,
                    node = node.toDto(fileUrlMapper),
                    path = path,
                    replyEpoch = conversation.replyEpoch,
                    pathStamp = conversation.pathStamp,
                ),
            )
        }

        // DELETE /api/conversations/{id}/messages/{messageId}
        delete("/{id}/messages/{messageId}") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val messageId = call.parameters["messageId"].toDesktopUuid("message id")
            val expectedSelection = call.request.queryParameters["selected"]
                ?.takeIf { it.isNotBlank() }
                ?.toDesktopUuid("selected message")
            val expectedReplyEpoch = call.request.queryParameters["expectedReplyEpoch"]
                ?.takeIf { it.isNotBlank() }
                ?.let { it.toLongOrNull() ?: throw BadRequestException("Invalid reply epoch") }
            val expectedPathStamp = call.request.queryParameters["expectedPathStamp"]
            val result = coordinator.deleteMessage(
                conversationId = id,
                messageId = messageId,
                expectedSelection = expectedSelection,
                expectedReplyEpoch = expectedReplyEpoch,
                expectedPathStamp = expectedPathStamp,
            )
            call.respond(
                HttpStatusCode.OK,
                mapOf(
                    "status" to "deleted",
                    "undo" to result.undoToken,
                ),
            )
        }

        // POST /api/conversations/{id}/messages/restore/{token}
        post("/{id}/messages/restore/{token}") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val token = call.parameters["token"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw BadRequestException("Missing restore token")
            coordinator.restoreMessage(id, token)
            call.respond(HttpStatusCode.OK, mapOf("status" to "restored"))
        }

        // DELETE /api/conversations/{id}/errors/{errorId}
        delete("/{id}/errors/{errorId}") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            val errorId = call.parameters["errorId"].toDesktopUuid("error id")
            coordinator.dismissError(id, errorId)
            call.respond(HttpStatusCode.NoContent)
        }

        // GET /api/conversations/{id}/configuration-results -> []
        get("/{id}/configuration-results") {
            call.parameters["id"].toDesktopUuid("conversation id")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(HttpStatusCode.OK, emptyList<JsonObject>())
        }

        // GET /api/conversations/{id}/queue -> empty queue
        get("/{id}/queue") {
            val id = call.parameters["id"].toDesktopUuid("conversation id")
            if (!conversationStore.existsConversation(id)) {
                throw NotFoundException("Conversation not found")
            }
            call.respond(HttpStatusCode.OK, DesktopMessageQueueDto())
        }

        // GET /api/conversations/{id}/stream?feedback=true
        route("/{id}/stream") {
            // Lightweight existence check before SSE commits response headers so missing
            // conversations return JSON 404 without doing a redundant full conversation load.
            handle {
                val id = call.parameters["id"].toDesktopUuid("conversation id")
                if (!conversationStore.existsConversation(id)) {
                    throw NotFoundException("Conversation not found")
                }
            }

            sse {
                val id = call.parameters["id"]?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: return@sse
                val runtime = coordinator.attachStream(id) ?: return@sse

                heartbeat {
                    period = 15.seconds
                }

                try {
                    runWhileAuthValid {
                        val liveFlow = runtime.liveState.filterNotNull().map { state ->
                            DesktopStreamPayload.Conversation(state)
                        }
                        val errorsStateFlow = runtime.errors
                            .map { list ->
                                DesktopConversationErrorsEvent(
                                    conversationId = id.toString(),
                                    errors = list.map { it.toDto() },
                                )
                            }
                            .distinctUntilChanged()
                            .map { DesktopStreamPayload.ErrorsState(it) }
                        val transientErrorFlow = runtime.transientErrors.map { err ->
                            DesktopStreamPayload.TransientError(
                                DesktopErrorEvent(
                                    message = err.message,
                                    solution = err.solution,
                                    errorCode = err.errorCode,
                                ),
                            )
                        }

                        // Send initial queue_update once on connect
                        send(
                            data = DesktopWebJson.encodeToString(
                                DesktopConversationQueueEvent.serializer(),
                                DesktopConversationQueueEvent(conversationId = id.toString()),
                            ),
                            event = "queue_update",
                        )

                        val streamJob = launch {
                            emitDesktopConversationStream(
                                fileUrlMapper = fileUrlMapper,
                                upstreamEvents = merge(liveFlow, errorsStateFlow, transientErrorFlow),
                                emitEvent = { event, data -> send(data = data, event = event) },
                            )
                        }
                        val shutdownJob = launch {
                            merge(shutdownSignal, runtime.streamClosed).first { it }
                            streamJob.cancel()
                        }
                        try {
                            streamJob.join()
                        } finally {
                            shutdownJob.cancel()
                        }
                    }
                } finally {
                    coordinator.detachStream(runtime)
                }
            }
        }
    }
}

private fun DesktopChatError.toDto(): DesktopConversationErrorDto = DesktopConversationErrorDto(
    id = id.toString(),
    message = message,
    title = title?.takeIf { it.isNotBlank() },
    solution = solution,
    timestamp = timestamp,
    affectsReply = affectsReply,
    errorCode = errorCode,
)

private sealed interface DesktopStreamPayload {
    data class Conversation(val state: DesktopLiveConversationState) : DesktopStreamPayload
    data object FlushPending : DesktopStreamPayload
    data class ErrorsState(val event: DesktopConversationErrorsEvent) : DesktopStreamPayload
    data class TransientError(val event: DesktopErrorEvent) : DesktopStreamPayload
}

private suspend fun emitDesktopConversationStream(
    fileUrlMapper: DesktopFileUrlMapper,
    upstreamEvents: Flow<DesktopStreamPayload>,
    timeSource: TimeSource = TimeSource.Monotonic,
    coalesceMs: Long = DESKTOP_SSE_NODE_COALESCE_MS,
    emitEvent: suspend (event: String, data: String) -> Unit,
) = coroutineScope {
    var sequence = 0L
    var emittedConversation: DesktopConversation? = null
    var emittedIsGenerating = false
    var emittedReplyMessageId: Uuid? = null
    var pendingState: DesktopLiveConversationState? = null
    var lastEmitMark: TimeMark? = null
    var flushTimerJob: Job? = null
    val flushTicks = Channel<DesktopStreamPayload>(Channel.CONFLATED)

    suspend fun emitSnapshot(seq: Long, state: DesktopLiveConversationState) {
        val dto = state.conversation.toDto(
            fileUrlMapper = fileUrlMapper,
            isGenerating = state.isGenerating,
            replyMessageId = state.replyMessageId?.toString(),
        )
        val json = DesktopWebJson.encodeToString(
            DesktopConversationSnapshotEvent.serializer(),
            DesktopConversationSnapshotEvent(seq = seq, conversation = dto),
        )
        emitEvent("snapshot", json)
    }

    suspend fun emitNodeUpdate(
        seq: Long,
        state: DesktopLiveConversationState,
        node: DesktopMessageNode,
        nodeIndex: Int,
    ) {
        val conv = state.conversation
        val nodeDto = node.toDto(fileUrlMapper)
        val json = DesktopWebJson.encodeToString(
            DesktopConversationNodeUpdateEvent.serializer(),
            DesktopConversationNodeUpdateEvent(
                seq = seq,
                conversationId = conv.id.toString(),
                nodeId = nodeDto.id,
                nodeIndex = nodeIndex,
                node = nodeDto,
                updateAt = conv.updateAt,
                isGenerating = state.isGenerating,
                replyMessageId = state.replyMessageId?.takeIf { state.isGenerating }?.toString(),
                replyEpoch = conv.replyEpoch,
                replyPathKey = conv.replyPathKey,
                pathStamp = conv.pathStamp,
            ),
        )
        emitEvent("node_update", json)
    }

    suspend fun flushConversationState(state: DesktopLiveConversationState) {
        flushTimerJob?.cancel()
        flushTimerJob = null
        pendingState = null

        val conversation = state.conversation
        val isGenerating = state.isGenerating
        val replyChanged = emittedReplyMessageId != state.replyMessageId
        val previous = emittedConversation

        if (previous == null) {
            sequence += 1
            emitSnapshot(sequence, state)
            lastEmitMark = timeSource.markNow()
        } else {
            val contentIdentical = previous === conversation
            val metadataChanged = !contentIdentical && !previous.sameMetadataAs(conversation)
            val changedIndices = if (contentIdentical) emptyList() else previous.changedNodeIndices(conversation)

            val sendSnapshot = metadataChanged ||
                changedIndices == null ||
                changedIndices.size > MAX_NODE_UPDATES_PER_EVENT ||
                changedIndices.any { idx ->
                    idx < previous.messageNodes.lastIndex &&
                        previous.messageNodes[idx].currentMessage !== conversation.messageNodes[idx].currentMessage
                } ||
                (changedIndices.size > 1 && changedIndices.first() < previous.messageNodes.size)

            when {
                sendSnapshot -> {
                    sequence += 1
                    emitSnapshot(sequence, state)
                    lastEmitMark = timeSource.markNow()
                }

                changedIndices.isNotEmpty() -> {
                    for (idx in changedIndices) {
                        sequence += 1
                        emitNodeUpdate(sequence, state, conversation.messageNodes[idx], idx)
                    }
                    lastEmitMark = timeSource.markNow()
                }

                conversation.messageNodes.isEmpty() &&
                    (isGenerating != emittedIsGenerating || previous.updateAt != conversation.updateAt) -> {
                    sequence += 1
                    emitSnapshot(sequence, state)
                    lastEmitMark = timeSource.markNow()
                }

                conversation.messageNodes.isNotEmpty() &&
                    (replyChanged || isGenerating != emittedIsGenerating || previous.updateAt != conversation.updateAt) -> {
                    val lastIdx = conversation.messageNodes.lastIndex
                    sequence += 1
                    emitNodeUpdate(sequence, state, conversation.messageNodes[lastIdx], lastIdx)
                    lastEmitMark = timeSource.markNow()
                }
            }
        }

        emittedConversation = conversation
        emittedIsGenerating = isGenerating
        emittedReplyMessageId = state.replyMessageId
    }

    suspend fun flushPendingIfPresent() {
        val pending = pendingState ?: return
        flushConversationState(pending)
    }

    try {
        val guardedUpstream = upstreamEvents.onCompletion { cause ->
            if (cause != null) flushTimerJob?.cancel() else flushTimerJob?.join()
            flushTicks.close()
        }
        merge(guardedUpstream, flushTicks.receiveAsFlow()).collect { payload ->
            when (payload) {
                is DesktopStreamPayload.Conversation -> {
                    val state = payload.state
                    val baseline = emittedConversation
                    val emitMark = lastEmitMark
                    val immediateBarrier = baseline == null ||
                        state.isGenerating != emittedIsGenerating ||
                        state.replyMessageId != emittedReplyMessageId ||
                        !state.isGenerating ||
                        state.conversation.messageNodes.size != baseline.messageNodes.size ||
                        !baseline.sameMetadataAs(state.conversation) ||
                        emitMark == null ||
                        emitMark.elapsedNow().inWholeMilliseconds >= coalesceMs

                    if (immediateBarrier) {
                        flushConversationState(state)
                    } else {
                        pendingState = state
                        if (flushTimerJob?.isActive != true) {
                            val elapsedMs = emitMark.elapsedNow().inWholeMilliseconds
                            val remainingMs = (coalesceMs - elapsedMs).coerceAtLeast(1L)
                            flushTimerJob = launch {
                                delay(remainingMs)
                                flushTicks.trySend(DesktopStreamPayload.FlushPending)
                            }
                        }
                    }
                }

                is DesktopStreamPayload.FlushPending -> {
                    val pending = pendingState ?: return@collect
                    flushConversationState(pending)
                }

                is DesktopStreamPayload.ErrorsState -> {
                    flushPendingIfPresent()
                    emitEvent(
                        "errors",
                        DesktopWebJson.encodeToString(DesktopConversationErrorsEvent.serializer(), payload.event),
                    )
                }

                is DesktopStreamPayload.TransientError -> {
                    flushPendingIfPresent()
                    emitEvent(
                        "error",
                        DesktopWebJson.encodeToString(DesktopErrorEvent.serializer(), payload.event),
                    )
                }
            }
        }
    } finally {
        flushTimerJob?.cancel()
        flushTicks.close()
    }
}

private fun DesktopConversation.sameMetadataAs(other: DesktopConversation): Boolean =
    id == other.id &&
        generation == other.generation &&
        replyEpoch == other.replyEpoch &&
        assistantId == other.assistantId &&
        title == other.title &&
        isPinned == other.isPinned &&
        customSystemPrompt == other.customSystemPrompt &&
        folderId == other.folderId &&
        createAt == other.createAt

private fun DesktopConversation.changedNodeIndices(current: DesktopConversation): List<Int>? {
    if (messageNodes === current.messageNodes) return emptyList()
    if (current.messageNodes.size < messageNodes.size) return null

    var changed: MutableList<Int>? = null
    for (index in current.messageNodes.indices) {
        val prevNode = messageNodes.getOrNull(index)
        val node = current.messageNodes[index]
        if (prevNode === node) continue
        if (prevNode != null && (
                prevNode.id != node.id ||
                    prevNode.selectIndex != node.selectIndex ||
                    prevNode.currentMessage.id != node.currentMessage.id
                )
        ) {
            return null
        }
        if (changed == null) changed = mutableListOf()
        changed.add(index)
    }
    return changed.orEmpty()
}
