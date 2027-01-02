package me.rerere.rikkihub.web.routes

import me.rerere.rikkihub.data.model.promptLibraryIds
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkihub.data.board.CompanionRevision
import me.rerere.rikkihub.data.cli.AcpRuntimeInfo
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.AgyContextPreview
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyTranscriptTrace
import me.rerere.rikkihub.data.cli.AgyWorkspaceBinding
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliAgentDefaultConfig
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.creator.CreatorAction
import me.rerere.rikkihub.data.creator.CreatorResult
import me.rerere.rikkihub.data.creator.CreatorSkillService
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.siwc.SiwcPermit
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.CompressErrorCodes
import me.rerere.rikkihub.service.CompressOrigin
import me.rerere.rikkihub.service.CompressRejectedException
import me.rerere.rikkihub.data.cli.CliRemoteWorkspaceUnsupportedException
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.fts.MessageSearchSort
import me.rerere.rikkihub.data.freehand.ContextDisplay
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.NodeFavoriteTarget
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.model.isLockedToEmptyWorkspace
import me.rerere.rikkihub.data.mutation.ConversationVersion
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FavoriteRepository
import me.rerere.rikkihub.data.repository.FolderRepository
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.service.ChatErrorSolution
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.service.TurnOutcome
import me.rerere.rikkihub.service.HistoryRef
import me.rerere.rikkihub.service.ResultRequest
import me.rerere.rikkihub.service.forkPrefixStamps
import me.rerere.rikkihub.service.agyQuestion
import me.rerere.rikkihub.service.agyFollowing
import me.rerere.rikkihub.service.isAgyLocalCommand
import me.rerere.rikkihub.service.MissingAgyFile
import me.rerere.rikkihub.service.excludedAgyQuestion
import me.rerere.rikkihub.service.MessageQueue
import me.rerere.rikkihub.service.MessageQueueState
import me.rerere.rikkihub.service.WorkspaceTarget
import me.rerere.rikkihub.service.workspaceTarget
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.WebFileForbiddenException
import me.rerere.rikkihub.web.WebFileNotFoundException
import me.rerere.rikkihub.web.WebFileSymlinkDeniedException
import me.rerere.rikkihub.web.canUseSiwc
import me.rerere.rikkihub.web.ForbiddenException
import me.rerere.rikkihub.web.resolveManagedWebFile
import me.rerere.rikkihub.web.runWhileAuthValid
import me.rerere.rikkihub.web.toAssistantUuid
import java.io.File
import me.rerere.rikkihub.web.dto.ConversationErrorDto
import me.rerere.rikkihub.web.dto.ConversationErrorsEvent
import me.rerere.rikkihub.web.dto.ContinueAttachedSendRequest
import me.rerere.rikkihub.web.dto.ConversationAttachedSendEvent
import me.rerere.rikkihub.web.dto.ConversationMetadataPatch
import me.rerere.rikkihub.web.dto.ConversationNodeUpdateEvent
import me.rerere.rikkihub.web.dto.ConversationQueueEvent
import me.rerere.rikkihub.web.dto.ConversationSnapshotEvent
import me.rerere.rikkihub.web.dto.ConversationTurnResultEvent
import me.rerere.rikkihub.web.dto.ConversationWaitDto
import me.rerere.rikkihub.web.dto.EditMessageRequest
import me.rerere.rikkihub.web.dto.ErrorEvent
import me.rerere.rikkihub.web.dto.ForkConversationRequest
import me.rerere.rikkihub.web.dto.ForkConversationResponse
import me.rerere.rikkihub.web.dto.MessageLocationDto
import me.rerere.rikkihub.web.dto.MoveConversationRequest
import me.rerere.rikkihub.web.dto.MoveConversationToFolderRequest
import me.rerere.rikkihub.web.dto.PagedResult
import me.rerere.rikkihub.web.dto.QueuedMessageDto
import me.rerere.rikkihub.web.dto.RegenerateRequest
import me.rerere.rikkihub.web.dto.SelectMessageNodeRequest
import me.rerere.rikkihub.web.dto.SendMessageRequest
import me.rerere.rikkihub.service.ToolChangeRequest
import me.rerere.rikkihub.web.dto.ToolApprovalRequest
import me.rerere.rikkihub.web.dto.MessageSearchResultDto
import me.rerere.rikkihub.web.dto.TranslateMessageRequest
import me.rerere.rikkihub.web.dto.UpdateConversationInjectionsRequest
import me.rerere.rikkihub.web.dto.UpdateConversationTitleRequest
import me.rerere.rikkihub.web.dto.toDto
import me.rerere.rikkihub.web.dto.sanitizeToolPartsForWeb
import me.rerere.rikkihub.web.dto.toListDto
import me.rerere.rikkihub.utils.JsonInstant
import java.util.Locale
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

fun Route.conversationRoutes(
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    favoriteRepo: FavoriteRepository,
    displayProjector: me.rerere.rikkihub.web.dto.WebDisplayProjector? = null,
    acpSessionManager: AcpSessionManager? = null,
    filesDir: File? = null,
    filesManager: FilesManager? = null,
    workspaceRepository: WorkspaceRepository? = null,
    creatorSkill: CreatorSkillService? = null,
    backgroundShellManager: me.rerere.rikkihub.service.BackgroundShellManager? = null,
) {
    suspend fun ApplicationCall.planPermit(id: Uuid): SiwcPermit? {
        val conversation = chatService.getConversationIfLoaded(id) ?: conversationRepo.managedRow(id) ?: return null
        if (conversation.cliSession != null) return null
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(conversation.assistantId)
        val model = settings.findModelById(chatService.assistiveModelOverrideId(id) ?: assistant?.chatModelId ?: settings.chatModelId)
        val permit = chatService.chatPlanPermit(model) ?: return null
        if (!canUseSiwc()) throw ForbiddenException("Sign in to use your ChatGPT plan")
        return permit
    }

    suspend fun historyState(chat: Conversation, hold: String?): Pair<String?, Boolean> {
        val status = chatService.historyStatus(chat, hold)
        val pending = chat.cliSession?.agyBindingStatus in setOf("WAITING_SOURCE", "NEEDS_CHOICE") &&
            conversationRepo.forkReceipt(chat.id)?.phase in setOf("FORK_WAIT", "FORK_CHOICE")
        return (status ?: chat.cliSession?.agyBindingStatus?.takeIf { pending }) to pending
    }

    suspend fun ApplicationCall.respondConversation(chat: Conversation) {
        val settings = settingsStore.settingsFlow.value
        val view = chatService.workspaceSnapshot(chat, settings)
        val queue = chatService.getMessageQueueStateIfLoaded(chat.id)
        val attached = chatService.getAttachedSendSnapshot(chat.id)
        val (status, canRetry) = historyState(view, attached?.holdReason)
        val generating = chatService.getGenerationJobStateFlow(chat.id).first() != null
        val dto = view.toDto(
            isGenerating = generating,
            queueSize = queue?.messages?.size ?: 0,
            queuePaused = queue?.paused ?: false,
            attachedSend = attached?.toDto(),
            workspaceTarget = view.workspaceTarget(settings),
            historyStatus = status,
            canRetryFork = canRetry,
        ).copy(
            replyMessageId = if (generating) chatService.getReplyMessageIdFlow(chat.id).value?.toString() else null,
            contextDisplay = chatService.contextDisplaySnapshot(chat, settings).takeUnless { it.isEmpty },
        )
        respond(HttpStatusCode.OK, displayProjector?.project(dto, view) ?: dto)
    }

    workRoutes(chatService, conversationRepo)
    route("/conversations") {
        conversationErrorDismissRoute(chatService::dismissConversationError)
        contextRoutes(chatService, conversationRepo, filesManager, workspaceRepository)
        suspend fun ApplicationCall.freehandId(): Uuid {
            response.header(HttpHeaders.CacheControl, "no-store")
            val id = parameters["id"].toUuid("conversation id")
            if (!conversationRepo.existsConversationById(id)) throw NotFoundException("Conversation not found")
            return id
        }
        get("/{id}/freehand/memory") {
            call.respond(chatService.getFreehandMemorySummary(call.freehandId()))
        }
        post("/{id}/freehand/memory/undo") {
            call.respond(chatService.undoFreehandMemory(call.freehandId()))
        }
        post("/{id}/freehand/memory/restore-original") {
            call.respond(chatService.restoreFreehandOriginalMemory(call.freehandId()))
        }
        if (workspaceRepository != null) {
            cliSelectionRoutes(chatService, conversationRepo, settingsStore, workspaceRepository)
        }
        if (backgroundShellManager != null) {
            backgroundTaskRoutes(conversationRepo, backgroundShellManager)
        }

        // GET /api/conversations - List conversations of current assistant
        get {
            val settings = settingsStore.settingsFlow.first()
            val generationJobs = chatService.getConversationJobs().first()
            val conversations = conversationRepo
                .getConversationsOfAssistant(settings.assistantId)
                .first()
                .map { conversation ->
                    conversation.toListDto(isGenerating = generationJobs[conversation.id] != null)
                }
            call.respond(conversations)
        }

        // GET /api/conversations/paged?offset=0&limit=20&query=foo&folderId=none|<uuid>
        // folderId: absent = all conversations, "none" = unfiled only, <uuid> = that folder
        get("/paged") {
            val settings = settingsStore.settingsFlow.first()
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            val folderParam = call.request.queryParameters["folderId"]?.trim()

            if (offset < 0) {
                throw BadRequestException("offset must be >= 0")
            }
            if (limit !in 1..100) {
                throw BadRequestException("limit must be in 1..100")
            }

            val page = when {
                // Search ignores folder filter (searches across all conversations of the assistant)
                query.isNotBlank() -> conversationRepo.searchConversationsOfAssistantPage(
                    assistantId = settings.assistantId,
                    titleKeyword = query,
                    offset = offset,
                    limit = limit
                )

                folderParam == null -> conversationRepo.getConversationsOfAssistantPage(
                    assistantId = settings.assistantId,
                    offset = offset,
                    limit = limit
                )

                folderParam.isEmpty() || folderParam == "none" ->
                    conversationRepo.getUnfiledConversationsOfAssistantPage(
                        assistantId = settings.assistantId,
                        offset = offset,
                        limit = limit
                    )

                else -> conversationRepo.getConversationsOfFolderPage(
                    folderId = folderParam.toUuid("folderId"),
                    offset = offset,
                    limit = limit
                )
            }
            val generationJobs = chatService.getConversationJobs().first()

            call.respond(
                PagedResult(
                    items = page.items.map { conversation ->
                        conversation.toListDto(isGenerating = generationJobs[conversation.id] != null)
                    },
                    nextOffset = page.nextOffset
                )
            )
        }

        // GET /api/conversations/search?query=foo&assistantId=<uuid>&sort=RELEVANCE|NEWEST_FIRST|OLDEST_FIRST
        // assistantId 缺省 = 全部助手；sort 缺省 = RELEVANCE
        get("/search") {
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            if (query.isBlank()) {
                call.respond(emptyList<MessageSearchResultDto>())
                return@get
            }
            val assistantId = call.request.queryParameters["assistantId"]
                ?.takeIf { it.isNotBlank() }
                ?.toAssistantUuid("assistantId")
            val sort = call.request.queryParameters["sort"]
                ?.takeIf { it.isNotBlank() }
                ?.let { raw ->
                    runCatching { MessageSearchSort.valueOf(raw.uppercase()) }.getOrNull()
                        ?: throw BadRequestException("Invalid sort")
                }
                ?: MessageSearchSort.RELEVANCE
            val offset = call.request.queryParameters["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val results = conversationRepo.searchMessages(query, sort = sort, assistantId = assistantId, offset = offset)
            call.respond(results.map { result ->
                MessageSearchResultDto(
                    nodeId = result.nodeId,
                    messageId = result.messageId,
                    conversationId = result.conversationId,
                    title = result.title,
                    updateAt = result.updateAt.toEpochMilli(),
                    snippet = result.snippet,
                    matchText = result.matchText,
                    matchOffset = result.matchOffset,
                )
            })
        }

        // GET /api/conversations/{id} - Get single conversation
        get("/{id}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val conversation = conversationRepo.getConversationById(uuid, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")

            call.respondConversation(conversation)
        }

        // PUT /api/conversations/{id}/workspace - Lock/unlock or update locked workspace bindings for a single conversation
        // Supports materializing an unsaved conversation when locking (e.g. from Web home page before first message).
        put("/{id}/workspace") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val body = call.receive<JsonObject>()
            val request = body.decodeConversationMutation(ChangeConversationWorkspaceRequest.serializer())
            val parsedIds = request.ids?.map { it.toUuid("workspace id") }
            val operation = request.operation?.toUuid("operation") ?: Uuid.random()
            val expectedAssistantId = request.expectedAssistantId?.toUuid("assistant id")
            val folderId = request.folderId?.takeIf { it.isNotBlank() }?.toUuid("folder id")
            if (expectedAssistantId != null && expectedAssistantId != request.expectedWorkspace.assistantId) {
                throw BadRequestException("Inconsistent expectedAssistantId")
            }
            val exists = conversationRepo.existsConversationById(uuid)
            if (!exists && !request.locked) {
                throw NotFoundException("Conversation not found")
            }
            val settings = settingsStore.settingsFlow.value
            val ownerAssistant = settings.getAssistantById(request.expectedWorkspace.assistantId)
                ?: throw CodedApiException(HttpStatusCode.Conflict, "ASSISTANT_CHANGED", "The active assistant changed")
            if (!exists && !ownerAssistant.enabled) {
                throw CodedApiException(HttpStatusCode.Conflict, "ASSISTANT_CHANGED", "The active assistant changed")
            }
            try {
                chatService.changeWorkspaceSelection(
                    conversationId = uuid,
                    expected = request.expectedWorkspace,
                    locked = request.locked,
                    ids = parsedIds,
                    operation = operation,
                    expectedAssistantId = expectedAssistantId ?: request.expectedWorkspace.assistantId,
                    folderId = folderId,
                    initialTitle = request.initialTitle?.trim()?.takeIf { it.isNotEmpty() },
                )
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict()
            }
            val updatedConversation = chatService.getConversationIfLoaded(uuid)
                ?: conversationRepo.getConversationById(uuid, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")
            call.respondConversation(updatedConversation)
        }

        // PUT /api/conversations/{id} - Merge-patch conversation metadata
        // allowlist: title / customSystemPrompt / workspaceCwd / workspaceCwdScoped; 未知键 400；显式 null = 清除
        put("/{id}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val body = call.receive<JsonObject>()

            val conversation = conversationRepo.getConversationById(uuid, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")

            val settings = settingsStore.settingsFlow.first()
            val assistant = settings.assistants.firstOrNull { it.id == conversation.assistantId }
                ?: throw NotFoundException("Assistant not found")

            val expectedWorkspace = body["expectedWorkspace"]?.let {
                (it as? JsonObject ?: throw BadRequestException("Invalid expectedWorkspace"))
                    .decodeConversationMutation(WorkspaceTarget.serializer())
            }
            val patch = parseConversationMetadataPatch(
                body = JsonObject(body - "expectedWorkspace"),
                allowConversationSystemPrompt = assistant.allowConversationSystemPrompt,
            )
            val updatedConversation = try {
                chatService.updateConversationMetadata(uuid, patch, expectedWorkspace = expectedWorkspace)
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict()
            }
            call.respondConversation(updatedConversation)
        }

        // DELETE /api/conversations/{id} - Delete conversation
        delete("/{id}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val conversation = conversationRepo.getConversationById(uuid, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")

            val discard = call.request.queryParameters["deleteDocuments"] == "true"
            val selection = if (discard) {
                val generation = call.request.queryParameters["generation"]?.toLongOrNull()
                val revision = call.request.queryParameters["revision"]?.toLongOrNull()
                if (generation == null || revision == null) throw BadRequestException("Missing conversation version")
                ConversationVersion(0, generation, revision)
            } else null
            try {
                conversationRepo.deleteConversation(conversation, expected = selection, discardDocuments = discard)
            } catch (_: MutationConflictException) {
                throw ConflictException("Conversation changed")
            } catch (e: me.rerere.rikkihub.service.BackgroundTaskUnconfirmedExitException) {
                throw ConflictException(e.message ?: "Background command exit could not be confirmed")
            }
            if (call.request.queryParameters["includeRestore"] == "true") {
                call.respond(mapOf("generation" to (conversation.generation + 1).toString()))
            } else {
                call.respond(HttpStatusCode.NoContent)
            }
        }

        post("/{id}/restore") {
            val id = call.parameters["id"].toUuid("conversation id")
            val generation = call.receive<JsonObject>()["generation"]?.jsonPrimitive?.longOrNull
                ?: throw BadRequestException("Missing deleted conversation generation")
            try {
                chatService.restoreConversation(id, generation)
            } catch (_: MutationConflictException) {
                throw ConflictException("Conversation changed or no longer available")
            }
            call.respond(mapOf("status" to "restored"))
        }

        // POST /api/conversations/{id}/pin - Toggle pinned status
        post("/{id}/pin") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            if (!conversationRepo.existsConversationById(uuid)) {
                throw NotFoundException("Conversation not found")
            }

            chatService.toggleConversationPin(uuid)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/regenerate-title - Regenerate conversation title
        post("/{id}/regenerate-title") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val conversation = conversationRepo.getConversationById(uuid, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")

            chatService.generateTitle(uuid, conversation, force = true)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        get("/{id}/title") {
            val id = call.parameters["id"].toUuid("conversation id")
            val conversation = conversationRepo.managedRow(id)?.takeIf { it.deletedAt == null }
                ?: throw NotFoundException("Conversation not found")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(mapOf("title" to conversation.title))
        }

        // POST /api/conversations/{id}/title - Update conversation title
        post("/{id}/title") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<UpdateConversationTitleRequest>()
            val title = request.title.trim()

            if (title.isEmpty()) {
                throw BadRequestException("Title must not be blank")
            }

            if (!conversationRepo.existsConversationById(uuid)) {
                throw NotFoundException("Conversation not found")
            }

            chatService.updateConversationMetadata(
                uuid,
                ConversationMetadataPatch(patchedTitle = true, title = title),
            )
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/injections - Update conversation-scoped prompt injections
        post("/{id}/injections") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<UpdateConversationInjectionsRequest>()
            val conversation = conversationRepo.getConversationById(uuid, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")

            val settings = settingsStore.settingsFlow.first()
            val assistant = settings.assistants.firstOrNull { it.id == conversation.assistantId }
                ?: throw NotFoundException("Assistant not found")
            if (!assistant.allowConversationPromptInjection) {
                throw BadRequestException("Conversation prompt injection is not enabled for this assistant")
            }

            val (modeInjectionIds, lorebookIds, diceIds) = validateConversationInjectionIds(
                settings = settings,
                modeInjectionIds = request.modeInjectionIds,
                lorebookIds = request.lorebookIds,
                // 旧网页端不发 diceIds：沿用会话现有的（去掉已删除的骰子，免得旧客户端改别的注入时被拒）
                diceIds = request.diceIds ?: conversation.diceIds.filter { id -> settings.dice.any { it.id == id } }.map { it.toString() },
            )
            val updatedConversation = conversation.copy(
                modeInjectionIds = modeInjectionIds,
                lorebookIds = lorebookIds,
                diceIds = diceIds,
            )
            chatService.updateConversationInjections(uuid, modeInjectionIds, lorebookIds, diceIds)

            call.respondConversation(updatedConversation)
        }

        // POST /api/conversations/{id}/move - Move conversation to another assistant
        post("/{id}/move") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<MoveConversationRequest>()
            val targetAssistantId = request.assistantId.toAssistantUuid("assistant id")

            val settings = settingsStore.settingsFlow.first()
            if (settings.assistants.none { it.id == targetAssistantId }) {
                throw BadRequestException("Assistant not found")
            }

            if (!conversationRepo.existsConversationById(uuid)) {
                throw NotFoundException("Conversation not found")
            }
            chatService.moveConversationToAssistant(uuid, targetAssistantId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/folder - Move conversation to a folder (null = unfiled)
        post("/{id}/folder") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<MoveConversationToFolderRequest>()

            val idStr = uuid.toString()
            val summary = conversationRepo.getActiveConversationSummaries(listOf(idStr))[idStr]
                ?: throw NotFoundException("Conversation not found")

            val targetFolderId = request.folderId?.takeIf { it.isNotBlank() }?.toUuid("folder id")
            if (targetFolderId != null) {
                val folder = folderRepo.getFolderById(targetFolderId)
                    ?: throw NotFoundException("Folder not found")
                if (folder.assistantId.toString() != summary.assistantId) {
                    throw BadRequestException("Folder belongs to another assistant")
                }
            }

            chatService.moveConversationToFolder(uuid, targetFolderId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        get("/{id}/send-receipt/{operation}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val operation = call.parameters["operation"].toUuid("send operation")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val accepted = chatService.receivedWebSend(uuid, operation)
            val phase = if (accepted) conversationRepo.sendPhase(uuid, operation) else null
            val messageId = if (accepted) chatService.resolvedWebSendMessageId(uuid, operation) else null
            call.respond(buildJsonObject {
                put("accepted", accepted)
                phase?.let { put("phase", it) }
                messageId?.let { put("messageId", it.toString()) }
            })
        }

        delete("/{id}/send-receipt/{operation}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val operation = call.parameters["operation"].toUuid("send operation")
            val runId = call.request.queryParameters["expectedRunId"]?.toUuid("run id")
            try {
                call.respond(mapOf("cancelled" to chatService.cancelWebSend(uuid, operation, expectedRunId = runId)))
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("ATTACHED_SEND_STALE")
            }
        }

        post("/{id}/messages") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val body = call.receive<JsonObject>()
            val expectedFreehand = body["expectedFreehand"]?.takeUnless { it is JsonNull }?.let {
                it.jsonPrimitive.booleanOrNull ?: throw BadRequestException("Invalid expectedFreehand")
            }
            val request = JsonObject(body - "expectedFreehand").decodeConversationMutation(SendMessageRequest.serializer())
            val requestMessageId = request.messageId?.takeIf { it.isNotBlank() }?.toUuid("message id")
            val operation = request.webOperation?.takeIf { it.isNotBlank() }?.toUuid("send operation") ?: requestMessageId
            if (operation != null && chatService.receivedWebSend(uuid, operation)) {
                call.respondToSend(conversationRepo, chatService, uuid, operation)
                return@post
            }
            if (requestMessageId != null && request.previewToken == null) {
                try {
                    chatService.checkExternalMessageIdAvailable(uuid, requestMessageId, operation)
                } catch (conflict: MutationConflictException) {
                    conflict.sendConflict("MESSAGE_ID_CONFLICT")
                }
            }
            request.checkWorkspaceFields(expectedFreehand)
            if (request.previewToken != null) {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                if (!conversationRepo.existsConversationById(uuid)) throw NotFoundException("Conversation not found")
                if (!request.answer || request.previewToken.isBlank()) throw BadRequestException("Invalid preview")
                val parts = filesManager.contextDraftParts(request.parts)
                try {
                    chatService.sendPreview(
                        uuid, parts, request.previewToken, call.planPermit(uuid),
                        scriptVisit = request.scriptVisit?.toUuid("script visit"), webOperation = operation,
                        expectedWorkspace = request.expectedWorkspace, historyChoice = request.historyChoice,
                        messageId = requestMessageId,
                    )
                } catch (conflict: MutationConflictException) {
                    if (operation == null || conflict.message != "SEND_CANCELLED") conflict.sendConflict("CONTEXT_CHANGED")
                } catch (_: IllegalArgumentException) {
                    throw CodedApiException(HttpStatusCode.Conflict, "CONTEXT_CHANGED", "Refresh the preview")
                }
                call.respondToSend(conversationRepo, chatService, uuid, operation)
                return@post
            }
            val folderId = request.folderId?.takeIf { it.isNotBlank() }?.toUuid("folder id")
            val expectedAssistantId = request.expectedAssistantId?.toUuid("assistant id")

            chatService.prepareChat(uuid, preferredAssistantId = expectedAssistantId)
            if (expectedAssistantId != null && chatService.getConversationFlow(uuid).value.assistantId != expectedAssistantId) {
                throw CodedApiException(HttpStatusCode.Conflict, "ASSISTANT_CHANGED", "The active assistant changed")
            }
            val current = chatService.getConversationFlow(uuid).value
            val target = request.captureWorkspace(chatService, current, settingsStore.settingsFlow.value)
            if (expectedFreehand != null && expectedFreehand != (current.cliSession?.isFreehandAgy == true) ||
                current.cliSession?.isFreehandAgy == true && expectedFreehand == null
            ) throw CodedApiException(HttpStatusCode.Conflict, "CLI_CHANGED", "CLI selection changed")
            if (request.answer && current.cliSession?.isFreehandAgy == true) {
                try {
                    chatService.requireFreehandAgy(current)
                } catch (e: IllegalStateException) {
                    throw CodedApiException(HttpStatusCode.Conflict, "CLI_CHANGED", e.message.orEmpty())
                }
            }
            if (folderId != null) chatService.updateDraftConversationFolder(uuid, folderId)
            applyInitialConversationInjections(
                chatService = chatService,
                settingsStore = settingsStore,
                conversationId = uuid,
                modeInjectionIds = request.modeInjectionIds,
                lorebookIds = request.lorebookIds,
                diceIds = request.diceIds,
            )
            request.initialTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { title ->
                chatService.updateDraftConversationTitle(uuid, title)
            }
            val skipAttachedId = request.skipAttachedMessageId?.takeIf { it.isNotBlank() }?.toUuid("skipAttachedMessageId")
            try {
                if (skipAttachedId != null) {
                    chatService.skipAttachedAndSend(
                        uuid, skipAttachedId, request.parts, answer = request.answer,
                        siwcPermit = if (request.answer) call.planPermit(uuid) else null,
                        expectedCliAgentId = request.expectedCliAgentId,
                        expectedFreehand = expectedFreehand,
                        expectedBranch = request.expectedBranch,
                        scriptVisit = request.scriptVisit?.toUuid("script visit"),
                        webOperation = operation,
                        expectedWorkspace = target,
                        historyChoice = request.historyChoice,
                        messageId = requestMessageId,
                        expectedRunId = request.expectedRunId?.toUuid("run id"),
                    )?.await()
                } else {
                    chatService.sendMessage(
                        uuid, request.parts, answer = request.answer,
                        siwcPermit = if (request.answer) call.planPermit(uuid) else null,
                        expectedCliAgentId = request.expectedCliAgentId,
                        expectedFreehand = expectedFreehand,
                        expectedBranch = request.expectedBranch,
                        scriptVisit = request.scriptVisit?.toUuid("script visit"),
                        webOperation = operation,
                        expectedWorkspace = target,
                        historyChoice = request.historyChoice,
                        messageId = requestMessageId,
                    )?.await()
                }
            } catch (blocked: ChatService.AttachedSendBlockingException) {
                throw CodedApiException(HttpStatusCode.Conflict, "ATTACHED_SEND_PENDING", blocked.message.orEmpty(),
                    messageId = blocked.messageId.toString())
            } catch (conflict: MutationConflictException) {
                if (operation == null || conflict.message != "SEND_CANCELLED") {
                    conflict.sendConflict(when {
                        skipAttachedId != null -> "ATTACHED_SEND_EXCLUDE_FAILED"
                        request.expectedBranch != null && request.expectedBranch != chatService.getConversationFlow(uuid).value.selectedBranch ->
                            "BRANCH_CHANGED"
                        else -> "CLI_CHANGED"
                    })
                }
            }

            call.respondToSend(conversationRepo, chatService, uuid, operation)
        }

        // POST /api/conversations/{id}/messages/{messageId}/continue-send - Continue an attached HELD question
        post("/{id}/messages/{messageId}/continue-send") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")
            val request = call.optionalSendBody().decodeConversationMutation(ContinueAttachedSendRequest.serializer())
            val operation = request.operationId?.takeIf { it.isNotBlank() }?.toUuid("operation id")

            chatService.prepareChat(uuid)
            try {
                val status = chatService.continueAttachedSend(
                    conversationId = uuid,
                    messageId = messageId,
                    confirmChanged = request.confirmChanged,
                    operationId = operation,
                    siwcPermit = call.planPermit(uuid),
                    expectedRunId = request.expectedRunId?.toUuid("run id"),
                    expectedWorkspace = request.expectedWorkspace,
                    historyChoice = request.historyChoice,
                )
                call.respond(HttpStatusCode.Accepted, mapOf("status" to status))
            } catch (confirm: ChatService.AttachedSendNeedsConfirmationException) {
                throw CodedApiException(HttpStatusCode.Conflict, "ATTACHED_SEND_CHANGED", confirm.message.orEmpty())
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("ATTACHED_SEND_STALE")
            }
        }

        // POST /api/conversations/{id}/messages/{messageId}/cancel-send - Cancel an attached HELD send intent
        post("/{id}/messages/{messageId}/cancel-send") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")

            val request = call.optionalSendBody().decodeConversationMutation(ContinueAttachedSendRequest.serializer())
            val runId = (request.expectedRunId ?: call.request.queryParameters["expectedRunId"])?.toUuid("run id")
            chatService.prepareChat(uuid)
            try {
                val cancelled = chatService.cancelAttachedSend(uuid, messageId, expectedRunId = runId)
                if (!cancelled && runId != null) {
                    throw CodedApiException(HttpStatusCode.Conflict, "ATTACHED_SEND_STALE", "Pending message changed")
                }
                call.respond(HttpStatusCode.OK, mapOf("status" to "cancelled"))
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("ATTACHED_SEND_STALE")
            }
        }

        // GET /api/conversations/{id}/queue - Pending message queue state
        // 只读探针：无待发持久化项时不加载 session；冷启动库中有待发项时无副作用预加载。
        get("/{id}/queue") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            if (!conversationRepo.existsConversationById(uuid) &&
                chatService.getMessageQueueStateIfLoaded(uuid) == null
            ) {
                throw NotFoundException("Conversation not found")
            }
            if (chatService.getMessageQueueStateIfLoaded(uuid) == null && chatService.hasQueuedChatSends(uuid)) {
                chatService.prepareChat(uuid)
            }

            val queueState = chatService.getMessageQueueStateIfLoaded(uuid)
                ?: MessageQueueState()
            call.respond(queueState.toDto(chatService.waitFor(uuid).first()?.toDto()))
        }

        // POST /api/conversations/{id}/queue/resume - Resume a paused queue (idempotent)
        post("/{id}/queue/resume") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            if (!conversationRepo.existsConversationById(uuid) &&
                chatService.getMessageQueueStateIfLoaded(uuid) == null
            ) {
                throw NotFoundException("Conversation not found")
            }
            if (chatService.getMessageQueueStateIfLoaded(uuid) == null && chatService.hasQueuedChatSends(uuid)) {
                chatService.prepareChat(uuid)
            }

            chatService.resumeMessageQueue(uuid, personalChat = call.canUseSiwc())
            chatService.awaitQueueWrite(uuid)
            val queueState = chatService.getMessageQueueStateIfLoaded(uuid)
                ?: MessageQueueState()
            call.respond(HttpStatusCode.OK, queueState.toDto(chatService.waitFor(uuid).first()?.toDto()))
        }

        post("/{id}/queue/{messageId}/continue-send") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")
            val request = call.receive<JsonObject>().decodeConversationMutation(ContinueAttachedSendRequest.serializer())
            val runId = request.expectedRunId.toUuid("run id")
            val target = request.expectedWorkspace ?: throw BadRequestException("Missing expectedWorkspace")
            if (chatService.getMessageQueueStateIfLoaded(uuid) == null && !chatService.hasQueuedChatSends(uuid)) {
                throw NotFoundException("Queued message not found")
            }
            chatService.prepareChat(uuid)
            val queued = chatService.getMessageQueueStateIfLoaded(uuid)?.messages?.firstOrNull { it.id == messageId }
                ?: throw NotFoundException("Queued message not found")
            val newRunId = try {
                val run = chatService.continueQueuedSend(
                    uuid, messageId, runId, target, request.historyChoice,
                    siwcPermit = if (queued.answer) call.planPermit(uuid) else null,
                )
                chatService.awaitQueueWrite(uuid)
                run
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("ATTACHED_SEND_STALE")
            }
            val state = chatService.getMessageQueueStateIfLoaded(uuid) ?: MessageQueueState()
            call.respond(HttpStatusCode.OK, state.toDto(chatService.waitFor(uuid).first()?.toDto(), updatedRunId = newRunId.toString()))
        }

        // DELETE /api/conversations/{id}/queue/{messageId} - Withdraw a queued message
        delete("/{id}/queue/{messageId}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")
            if (!conversationRepo.existsConversationById(uuid) &&
                chatService.getMessageQueueStateIfLoaded(uuid) == null
            ) {
                throw NotFoundException("Conversation not found")
            }
            if (chatService.getMessageQueueStateIfLoaded(uuid) == null && chatService.hasQueuedChatSends(uuid)) {
                chatService.prepareChat(uuid)
            }

            val recover = call.request.queryParameters["recover"] == "true"
            val runId = call.request.queryParameters["expectedRunId"]?.toUuid("run id")
            val withdraw = chatService.withdrawQueuedMessage(uuid, messageId, recover, expectedRunId = runId)
            when (withdraw.status) {
                ChatService.QueuedWithdrawStatus.WITHDRAWN -> {
                    chatService.awaitQueueWrite(uuid)
                    val withdrawn = withdraw.message
                    if (recover && withdrawn != null) call.respond(withdrawn.toDto())
                    else call.respond(HttpStatusCode.NoContent)
                }
                ChatService.QueuedWithdrawStatus.STALE_RUN_ID -> {
                    throw CodedApiException(HttpStatusCode.Conflict, "ATTACHED_SEND_STALE", "Pending message changed")
                }
                ChatService.QueuedWithdrawStatus.PENDING_VERIFY_CONFLICT -> {
                    throw CodedApiException(
                        HttpStatusCode.Conflict,
                        "SEND_OUTCOME_UNCERTAIN",
                        "Pending send write outcome could not be confirmed; original message preserved",
                    )
                }
                ChatService.QueuedWithdrawStatus.ALREADY_COMMITTED -> {
                    throw CodedApiException(
                        HttpStatusCode.Conflict,
                        "SEND_ALREADY_COMMITTED",
                        "Queued message was already committed",
                    )
                }
                ChatService.QueuedWithdrawStatus.NOT_FOUND -> {
                    chatService.awaitQueueWrite(uuid)
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }

        // POST /api/conversations/{id}/queue/{messageId}/begin-edit - Lock a queued message for editing
        // 幂等：已在编辑中直接返回当前态；仅当本次调用实际原子取得锁时返回 acquiredEditToken。
        post("/{id}/queue/{messageId}/begin-edit") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")
            if (!conversationRepo.existsConversationById(uuid) && chatService.getMessageQueueStateIfLoaded(uuid) == null) {
                throw NotFoundException("Conversation not found")
            }
            if (chatService.getMessageQueueStateIfLoaded(uuid) == null && chatService.hasQueuedChatSends(uuid)) {
                chatService.prepareChat(uuid)
            }
            val queueState = chatService.getMessageQueueStateIfLoaded(uuid)

            if (queueState?.messages?.none { it.id == messageId } != false) {
                throw NotFoundException("Queued message not found")
            }
            val acquired = chatService.beginEditQueuedMessage(uuid, messageId)
            chatService.awaitQueueWrite(uuid)

            val updatedState = chatService.getMessageQueueStateIfLoaded(uuid)
                ?: MessageQueueState()
            if (acquired == null && updatedState.messages.none { it.id == messageId }) {
                throw NotFoundException("Queued message not found")
            }
            val dto = updatedState.toDto(chatService.waitFor(uuid).first()?.toDto())
            call.respond(
                HttpStatusCode.OK,
                BeginEditQueueResponse(
                    messages = dto.messages,
                    paused = dto.paused,
                    acquiredEditToken = acquired?.editToken?.toString(),
                ),
            )
        }

        // POST /api/conversations/{id}/queue/{messageId}/finish-edit - Finish or cancel the edit
        // body {parts, editToken?}: null parts = 取消编辑只解锁（不清附件）；非 null = 更新排队内容。
        // 传入 editToken 时在队列 @Synchronized 内原子校验当前锁仍匹配该 token，避免误解或覆盖他方新取得的锁。
        post("/{id}/queue/{messageId}/finish-edit") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")
            val request = call.receive<QueueEditFinishRequest>()
            val expectedEditToken = request.editToken?.takeIf { it.isNotBlank() }?.toUuid("edit token")
            if (!conversationRepo.existsConversationById(uuid) && chatService.getMessageQueueStateIfLoaded(uuid) == null) {
                throw NotFoundException("Conversation not found")
            }
            if (chatService.getMessageQueueStateIfLoaded(uuid) == null && chatService.hasQueuedChatSends(uuid)) {
                chatService.prepareChat(uuid)
            }
            val queueState = chatService.getMessageQueueStateIfLoaded(uuid)
            if (queueState?.messages?.none { it.id == messageId } != false) {
                throw NotFoundException("Queued message not found")
            }
            if (request.parts != null && request.parts.isEmptyInputMessage()) {
                throw BadRequestException("Empty message")
            }

            val permit = request.parts?.let { call.planPermit(uuid) }
            val updatedRunId = when (
                val editResult = chatService.finishEditQueuedMessageChecked(
                    conversationId = uuid,
                    messageId = messageId,
                    parts = request.parts,
                    siwcPermit = permit,
                    expectedEditToken = expectedEditToken,
                )
            ) {
                is MessageQueue.FinishEditResult.Applied -> editResult.updatedQueueRunId?.toString()
                MessageQueue.FinishEditResult.AlreadyUnlocked -> null

                MessageQueue.FinishEditResult.NotFound ->
                    throw NotFoundException("Queued message not found")

                MessageQueue.FinishEditResult.EmptyInput ->
                    throw BadRequestException("Empty message")

                MessageQueue.FinishEditResult.LockChanged ->
                    throw CodedApiException(
                        HttpStatusCode.Conflict,
                        "QUEUE_EDIT_LOCK_CHANGED",
                        "Edit lock changed",
                    )
            }
            chatService.awaitQueueWrite(uuid)
            val updatedState = chatService.getMessageQueueStateIfLoaded(uuid)
                ?: MessageQueueState()
            call.respond(HttpStatusCode.OK, updatedState.toDto(chatService.waitFor(uuid).first()?.toDto(), updatedRunId = updatedRunId))
        }

        // POST /api/conversations/{id}/messages/{messageId}/edit - Edit a message as a new branch version
        post("/{id}/messages/{messageId}/edit") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")
            val body = call.receive<JsonObject>()
            val request = body.decodeConversationMutation(EditMessageRequest.serializer())
            val partial = request.textSlots != null || request.removedAttachmentSlots.isNotEmpty()
            if (partial) {
                if (request.textSlots?.size?.let { it != request.parts.size } == true ||
                    request.parts.any { it !is UIMessagePart.Text } ||
                    request.parts.isEmpty() && request.removedAttachmentSlots.isEmpty()
                ) throw BadRequestException("Invalid message slots")
            } else if (request.parts.isEmptyInputMessage()) throw BadRequestException("Empty message")

            chatService.prepareChat(uuid)
            val conversation = chatService.getConversationFlow(uuid).value
            conversation.checkReplyPath(request.expectedReplyEpoch, request.expectedPathStamp)
            val originalNode = conversation.getMessageNodeByMessageId(messageId) ?: conversationRepo.missingReply(uuid, messageId)
            val original = originalNode.messages.first { it.id == messageId }
            if (partial && (!chatService.usesAgyRevision(conversation) || originalNode.currentMessage.isContextCheckpoint)) {
                historyChanged()
            }
            val expectedNodeId = request.expectedNodeId?.toUuid("message node id")
            val expectedCurrent = request.expectedCurrentId?.toUuid("current message id") ?: messageId
            if (originalNode.currentMessage.id != expectedCurrent) historyChanged()
            if (expectedNodeId != null) {
                if (originalNode.id != expectedNodeId || original.isSynthetic || CompanionRevision.of(original)?.complete == false || conversation.isAgyLocalCommand(messageId)
                ) throw CodedApiException(HttpStatusCode.Conflict, "HISTORY_EDIT_CHANGED", "Message version changed")
            }
            // Old clients echo the visible tools. Compare their projection and retain the original private receipts.
            val parts = if (chatService.usesAgyRevision(conversation) && request.parts.any { it is UIMessagePart.Tool }) {
                val stored = original.parts.filterIsInstance<UIMessagePart.Tool>()
                val visible = sanitizeToolPartsForWeb(stored)
                var index = 0
                request.parts.map { part ->
                    if (part !is UIMessagePart.Tool) return@map part
                    if (part != visible.getOrNull(index) && part != stored.getOrNull(index)) historyChanged()
                    stored[index++]
                }
            } else request.parts
            val receipt = mutableMapOf("status" to "accepted")
            val returnBranch = request.expectedBranch != null || request.expectedReplyEpoch != null
            try {
                chatService.editMessage(
                    uuid, messageId, parts,
                    revokeAffectedCheckpoints = request.revokeAffectedCheckpoints,
                    failIfMissing = true,
                    expectedNodeId = expectedNodeId,
                    expectedCurrentId = expectedCurrent,
                    expectedAgySessionId = null,
                    expectedSummary = request.expectedSummary,
                    expectedAffectedCheckpoints = request.expectedAffectedCheckpoints?.map { it.toUuid("checkpoint message id") },
                    expectedBranch = request.expectedBranch,
                    textSlots = request.textSlots,
                    removedAttachmentSlots = request.removedAttachmentSlots,
                    expectedReplyEpoch = conversation.replyEpoch,
                    expectedPathStamp = request.expectedPathStamp,
                    onUndo = { receipt["undo"] = it.toString() },
                    onSavedBranch = if (returnBranch) { branch -> receipt["branch"] = branch } else null,
                )
            } catch (_: MutationConflictException) {
                throw CodedApiException(HttpStatusCode.Conflict, "HISTORY_EDIT_CHANGED", "Message version changed")
            } catch (_: AgyHistoryRewriter.CoveredBySummary) {
                call.respond(HttpStatusCode.Conflict, mapOf("errorCode" to "AGY_NATIVE_SUMMARY"))
                return@post
            }

            val saved = chatService.getConversationFlow(uuid).value
            if (receipt["branch"] == saved.selectedBranch) receipt["replyPathKey"] = saved.replyPathKey
            call.respond(HttpStatusCode.Accepted, receipt)
        }

        // POST /api/conversations/{id}/messages/{messageId}/reroll-dice - 重掷最新一条用户消息的骰子并重新生成
        post("/{id}/messages/{messageId}/reroll-dice") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")

            chatService.prepareChat(uuid)
            try {
                val chat = chatService.regenerationSource(uuid) ?: chatService.getConversationFlow(uuid).first()
                val operation = call.request.queryParameters["operationId"]?.toUuid("operation id")
                conversationRepo.regenerationStatus(uuid, operation, messageId)?.let { status ->
                    call.respond(HttpStatusCode.Accepted, mapOf("status" to status))
                    return@post
                }
                call.checkReplyPath(chat)
                val following = (call.request.queryParameters.getAll("expectedFollowing")
                    ?: call.request.queryParameters.getAll("confirmedFollowing"))?.let { ids ->
                    if (ids == listOf("")) emptyList() else ids.map { it.toUuid("following message id") }
                }
                val message = conversationRepo.regenerationTarget(chat, messageId)
                if (chat.cliSession?.agentId == CliAgent.AGY && operation != null) {
                    val replacements = call.request.queryParameters.getAll("file").orEmpty().associate { item ->
                        val index = item.substringBefore(':').toIntOrNull() ?: throw BadRequestException("Invalid attachment slot")
                        val file = item.substringAfter(':').toLongOrNull() ?: throw BadRequestException("Invalid upload")
                        index to file
                    }
                    chatService.submitAgyRequest(chat, message, operation, includeOnce = false, reroll = true,
                        replacementFiles = replacements, expectedFollowing = following, expectedReplyEpoch = chat.replyEpoch,
                        expectedPathStamp = call.request.queryParameters["expectedPathStamp"])
                } else chatService.rerollDice(
                    uuid, messageId, call.planPermit(uuid), operationId = operation,
                    expectedFollowing = following, expectedReplyEpoch = chat.replyEpoch,
                    expectedPathStamp = call.request.queryParameters["expectedPathStamp"],
                )
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("HISTORY_EDIT_CHANGED")
            } catch (missing: MissingAgyFile) {
                throw CodedApiException(HttpStatusCode.Conflict, "AGY_FILE_${missing.index}", missing.name)
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Cannot reroll this message")
            } catch (e: IllegalStateException) {
                throw ConflictException(e.message ?: "Cannot reroll now")
            }

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/fork - Create a forked conversation up to message
        post("/{id}/fork") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<JsonObject>().decodeConversationMutation(ForkConversationRequest.serializer())
            val messageId = request.messageId.toUuid("message id")
            val operation = request.operationId?.toUuid("fork operation") ?: Uuid.random()
            try {
                val fork = chatService.forkConversationAtMessage(
                    uuid, messageId, operationId = operation, expectedGeneration = request.expectedGeneration,
                    expectedPath = request.expectedPath, expectedPrefix = request.expectedPrefix,
                )
                call.respond(HttpStatusCode.Created, ForkConversationResponse(fork.id.toString()))
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("FORK_PREFIX_CHANGED")
            }
        }

        get("/{id}/fork/{operationId}") {
            val id = call.parameters["id"].toUuid("conversation id")
            val operation = call.parameters["operationId"].toUuid("fork operation")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            try {
                val child = chatService.forkResult(id, operation) ?: throw NotFoundException("Fork not found")
                call.respond(ForkConversationResponse(child.toString()))
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("FORK_OPERATION_CHANGED")
            }
        }

        post("/{id}/fork/retry") {
            val id = call.parameters["id"].toUuid("conversation id")
            if (!conversationRepo.existsConversationById(id)) throw NotFoundException("Conversation not found")
            chatService.prepareChat(id)
            try {
                chatService.retryFork(id)
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("FORK_PREFIX_CHANGED")
            }
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        if (creatorSkill != null) {
            fun CreatorResult.forDisplay() = copy(items = items.map { item ->
                item.copy(diff = item.diff.map { line ->
                    line.copy(before = null, after = line.after.takeUnless { line.secret })
                })
            })
            route("/{id}/configuration-results") {
                get {
                    val id = call.parameters["id"].toUuid("conversation id")
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respond(creatorSkill.results(id).map { it.forDisplay() })
                }
                post {
                    val id = call.parameters["id"].toUuid("conversation id")
                    val action = call.receive<CreatorAction>()
                    if (action.conversationId != id.toString()) throw BadRequestException("Conversation mismatch")
                    val result = try {
                        creatorSkill.act(action)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: IllegalStateException) {
                        throw ConflictException(e.message ?: "Change unavailable")
                    } catch (e: IllegalArgumentException) {
                        throw BadRequestException("Invalid configuration action")
                    }
                    call.respond(result.forDisplay())
                }
            }
        }

        // DELETE /api/conversations/{id}/messages/{messageId} - Delete a message
        delete("/{id}/messages/{messageId}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")

            chatService.prepareChat(uuid)
            val current = chatService.getConversationFlow(uuid).value
            call.checkReplyPath(current)
            val node = current.getMessageNodeByMessageId(messageId) ?: conversationRepo.missingReply(uuid, messageId)
            val undo = try {
                chatService.deleteMessage(
                    uuid, messageId,
                    deleteVersion = when (call.request.queryParameters["intent"]) {
                        "version" -> true
                        "message" -> false
                        null -> null
                        else -> throw BadRequestException("Unknown deletion intent")
                    },
                    expectedSelection = call.request.queryParameters["selected"]?.toUuid("selected message")
                        ?: node.currentMessage.id,
                    expectedAffectedCheckpoints = call.request.queryParameters["checkpoints"]?.let { ids ->
                        if (ids.isEmpty()) emptyList() else ids.split(',').map { it.toUuid("affected checkpoint") }
                    },
                    revokeAffectedCheckpoints = call.request.queryParameters["revokeAffectedCheckpoints"] == "true",
                    expectedReplyEpoch = current.replyEpoch,
                    expectedPathStamp = call.request.queryParameters["expectedPathStamp"],
                    expectedDeletionImpact = call.request.queryParameters["expectedDeletionImpact"],
                )
            } catch (changed: MutationConflictException) {
                changed.sendConflict("HISTORY_EDIT_CHANGED")
            }

            call.respond(HttpStatusCode.OK, buildMap {
                put("status", "deleted")
                if (undo != null) put("undo", undo.toString())
            })
        }

        post("/{id}/messages/restore/{token}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            chatService.prepareChat(uuid)
            try {
                chatService.undoMessageDeletion(uuid, call.parameters["token"].toUuid("deletion id"))
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("HISTORY_EDIT_CHANGED")
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "restored"))
        }

        get("/{id}/nodes/{nodeId}/location") {
            val id = call.parameters["id"].toUuid("conversation id")
            val requestedNode = call.parameters["nodeId"].toUuid("node id")
            val messageId = call.request.queryParameters["messageId"]?.toUuid("message id")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val current = chatService.getConversationIfLoaded(id)
                ?: conversationRepo.getConversationById(id, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")
            val nodeId = if (messageId == requestedNode) {
                conversationRepo.originalNodeId(id, requestedNode) ?: throw NotFoundException("Message not found")
            } else requestedNode
            val target = conversationRepo.replyPath(id, nodeId, messageId) ?: throw NotFoundException("Message not found")
            if (target.generation != current.generation || target.replyEpoch != current.replyEpoch) historyChanged()
            val index = target.messageNodes.indexOfFirst { it.id == nodeId }
            val node = target.messageNodes[index]
            val dto = node.toDto(target.forkPrefixStamps()[nodeId])
            call.respond(MessageLocationDto(
                visible = current.messageNodes.any { it.id == nodeId && it.currentMessage.id == node.currentMessage.id },
                node = displayProjector?.projectNode(dto, target, index) ?: dto,
                path = target.messageNodes.take(index + 1).map { HistoryRef(it.id, it.currentMessage.id) },
                replyEpoch = current.replyEpoch,
                pathStamp = current.replyPathStamp,
            ))
        }

        // POST /api/conversations/{id}/nodes/{nodeId}/select - Switch branch selection for a message node
        post("/{id}/nodes/{nodeId}/select") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val nodeId = call.parameters["nodeId"].toUuid("node id")
            val request = call.receive<JsonObject>().decodeConversationMutation(SelectMessageNodeRequest.serializer())
            if ((request.expectedCurrentId == null) != (request.expectedTargetId == null)) {
                throw BadRequestException("Both message IDs are required for a guarded selection")
            }
            if (request.revokeAffectedCheckpoints &&
                (request.expectedCurrentId == null || request.expectedAffectedCheckpoints == null) ||
                request.expectedAffectedCheckpoints != null && request.expectedCurrentId == null
            ) throw BadRequestException("A confirmed selection requires both versions and the affected checkpoints")

            chatService.prepareChat(uuid)
            try {
                val current = chatService.getConversationFlow(uuid).value
                current.checkReplyPath(request.expectedReplyEpoch, request.expectedPathStamp)
                val node = current.messageNodes.singleOrNull { it.id == nodeId } ?: run {
                    if (conversationRepo.locateReplyPath(uuid, nodeId) != null) historyChanged()
                    throw NotFoundException("Message node not found")
                }
                val from = request.expectedCurrentId?.toUuid("current message id") ?: node.currentMessage.id
                val to = request.expectedTargetId?.toUuid("target message id")
                    ?: node.messages.getOrNull(request.selectIndex)?.id ?: historyChanged()
                val locate = request.locate
                if (locate != null) {
                    val path = conversationRepo.locateReplyPath(uuid, locate.nodeId, locate.messageId)
                        ?: throw NotFoundException("Message not found")
                    val selected = current.messageNodes.associate { it.id to it.currentMessage.id }
                    val firstChange = path.firstOrNull { selected[it.nodeId] != it.messageId }
                    if (node.currentMessage.id != from || firstChange != HistoryRef(nodeId, to)) {
                        historyChanged()
                    }
                    chatService.selectReplyPath(uuid, locate.nodeId, locate.messageId, expectedReplyEpoch = current.replyEpoch)
                } else {
                    chatService.selectMessageNode(
                        uuid, nodeId, request.selectIndex,
                        expectedCurrentId = from,
                        expectedTargetId = to,
                        revokeAffectedCheckpoints = request.revokeAffectedCheckpoints,
                        expectedAffectedCheckpoints = request.expectedAffectedCheckpoints?.map { it.toUuid("checkpoint message id") },
                        expectedReplyEpoch = current.replyEpoch,
                        expectedPathStamp = request.expectedPathStamp,
                    )
                }
            } catch (_: MutationConflictException) {
                throw CodedApiException(HttpStatusCode.Conflict, "HISTORY_EDIT_CHANGED", "Message version changed")
            } catch (_: AgyHistoryRewriter.CoveredBySummary) {
                call.respond(HttpStatusCode.Conflict, mapOf("errorCode" to "AGY_NATIVE_SUMMARY"))
                return@post
            }

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/nodes/{nodeId}/favorite - Toggle node favorite
        // 镜像 ChatVM.toggleMessageFavorite：查库决定方向，再翻转内存态。
        post("/{id}/nodes/{nodeId}/favorite") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val nodeId = call.parameters["nodeId"].toUuid("node id")

            chatService.prepareChat(uuid)
            val conversation = chatService.getConversationFlow(uuid).first()
            val node = conversation.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw NotFoundException("Message node not found")

            val currentlyFavorited = favoriteRepo.isNodeFavorited(uuid, nodeId)
            if (currentlyFavorited) {
                favoriteRepo.removeNodeFavorite(uuid, nodeId)
            } else {
                favoriteRepo.addNodeFavorite(
                    NodeFavoriteTarget(
                        conversationId = uuid,
                        conversationTitle = conversation.title,
                        nodeId = nodeId,
                        node = node,
                    )
                )
            }

            chatService.updateConversationState(uuid) { currentConversation ->
                currentConversation.copy(
                    messageNodes = currentConversation.messageNodes.map { existingNode ->
                        if (existingNode.id == nodeId) {
                            existingNode.copy(isFavorite = !currentlyFavorited)
                        } else {
                            existingNode
                        }
                    }
                )
            }

            call.respond(HttpStatusCode.OK, mapOf("isFavorite" to !currentlyFavorited))
        }

        // POST /api/conversations/{id}/messages/{messageId}/translate - Translate a message
        // body {language} 为 BCP-47 tag；翻译在后台异步进行（同 App），流式更新走 SSE。
        post("/{id}/messages/{messageId}/translate") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")
            val request = call.receive<TranslateMessageRequest>()

            val language = request.language.trim()
            val locale = runCatching {
                Locale.Builder().setLanguageTag(language).build()
            }.getOrNull()?.takeIf { it.language.isNotBlank() }
                ?: throw BadRequestException("Invalid language tag")

            chatService.prepareChat(uuid)
            val conversation = chatService.getConversationFlow(uuid).first()
            val node = conversation.getMessageNodeByMessageId(messageId)
            val message = node?.messages?.find { it.id == messageId }
                ?: throw NotFoundException("Message not found")

            chatService.translateMessage(uuid, message, locale)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // DELETE /api/conversations/{id}/messages/{messageId}/translation - Clear translation
        // 只清内存态不落库，与 App clearTranslationField 行为一致。
        delete("/{id}/messages/{messageId}/translation") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")

            chatService.prepareChat(uuid)
            chatService.clearTranslationField(uuid, messageId)

            call.respond(HttpStatusCode.NoContent)
        }

        // POST /api/conversations/{id}/regenerate - Regenerate message
        post("/{id}/regenerate") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<JsonObject>().decodeConversationMutation(RegenerateRequest.serializer())
            val messageId = request.messageId.toUuid("message id")

            chatService.prepareChat(uuid)
            val conversation = chatService.regenerationSource(uuid) ?: chatService.getConversationFlow(uuid).first()
            val operation = request.operationId?.toUuid("operation id")
            conversationRepo.regenerationStatus(uuid, operation, messageId)?.let { status ->
                call.respond(HttpStatusCode.Accepted, mapOf("status" to status))
                return@post
            }
            conversation.checkReplyPath(request.expectedReplyEpoch, request.expectedPathStamp)
            val expectedFollowing = request.followingIds()
            val message = conversationRepo.regenerationTarget(conversation, messageId)
            if (conversation.cliSession?.agentId == CliAgent.AGY) {
                if (conversation.isAgyLocalCommand(messageId)) {
                    throw ConflictException("No model question at this position")
                }
                val question = conversation.agyQuestion(message)
                    ?: throw CodedApiException(HttpStatusCode.Conflict, "AGY_NO_QUESTION", "The original question is missing")
                if (request.confirmedFollowing != null) {
                    val following = conversation.agyFollowing(question).map { it.toString() }
                    if (request.confirmedFollowing != following) {
                        if (request.confirmedFollowing.isNotEmpty()) throw ConflictException("Following messages changed")
                        val excluded = conversation.excludedAgyQuestion(question).isNotEmpty()
                        throw CodedApiException(HttpStatusCode.Conflict,
                            if (excluded) "AGY_EXCLUDED_FOLLOWING" else "AGY_FOLLOWING", "Confirm following messages")
                    }
                }
                if (!request.includeOnce && conversation.excludedAgyQuestion(message).isNotEmpty()) {
                    throw CodedApiException(HttpStatusCode.Conflict, "AGY_EXCLUDED", "This question was excluded")
                }
            }
            if (conversation.cliSession?.agentId == CliAgent.AGY) {
                try {
                    val status = chatService.submitAgyRequest(conversation, message, operation ?: Uuid.random(), request.includeOnce,
                        reroll = false, replacementFiles = request.replacementFiles, unanswered = request.unanswered,
                        expectedRunId = request.expectedRunId?.toUuid("run id"), expectedWorkspace = request.expectedWorkspace,
                        historyChoice = request.historyChoice,
                        // Older confirmations above excluded local commands. Freeze the actual tail at admission.
                        expectedFollowing = expectedFollowing.takeIf { request.expectedFollowing != null },
                        expectedReplyEpoch = conversation.replyEpoch,
                        expectedPathStamp = request.expectedPathStamp,
                    )
                    call.respond(HttpStatusCode.Accepted, mapOf("status" to status))
                    return@post
                } catch (missing: MissingAgyFile) {
                    throw CodedApiException(HttpStatusCode.Conflict, "AGY_FILE_${missing.index}", missing.name)
                } catch (conflict: MutationConflictException) {
                    conflict.sendConflict("HISTORY_EDIT_CHANGED")
                } catch (confirm: ChatService.AttachedSendNeedsConfirmationException) {
                    throw CodedApiException(HttpStatusCode.Conflict, "ATTACHED_SEND_CHANGED", confirm.message.orEmpty())
                }
            } else {
                val permit = call.planPermit(uuid)
                val visitId = request.scriptVisit?.toUuid("script visit")
                if (!request.includeOnce && message.role == me.rerere.ai.core.MessageRole.USER) {
                    try {
                        val attachedStatus = chatService.trySubmitAttachedSend(
                            conversationId = uuid,
                            messageId = messageId,
                            operationId = operation,
                            confirmChanged = false,
                            siwcPermit = permit,
                            scriptVisit = visitId,
                            unanswered = request.unanswered,
                            expectedRunId = request.expectedRunId?.toUuid("run id"),
                            expectedWorkspace = request.expectedWorkspace,
                            historyChoice = request.historyChoice,
                        )
                        if (attachedStatus != null) {
                            call.respond(HttpStatusCode.Accepted, mapOf("status" to attachedStatus))
                            return@post
                        }
                    } catch (confirm: ChatService.AttachedSendNeedsConfirmationException) {
                        throw CodedApiException(HttpStatusCode.Conflict, "ATTACHED_SEND_CHANGED", confirm.message.orEmpty())
                    } catch (conflict: MutationConflictException) {
                        conflict.sendConflict("ATTACHED_SEND_STALE")
                    }
                }
                try {
                    chatService.regenerateAtMessage(uuid, message, siwcPermit = permit,
                        operationId = operation, includeOnce = request.includeOnce, scriptVisit = visitId,
                        expectedFollowing = expectedFollowing, expectedReplyEpoch = conversation.replyEpoch,
                        expectedPathStamp = request.expectedPathStamp)
                } catch (conflict: MutationConflictException) {
                    conflict.sendConflict("HISTORY_EDIT_CHANGED")
                }
            }
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/stop - Stop generation
        post("/{id}/stop") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val reply = call.request.queryParameters["replyId"]?.toUuid("reply id")
            if (reply != null && !chatService.isGenerating(uuid, reply)) throw ConflictException("Reply changed")
            chatService.stopGeneration(uuid, reply)
            call.respond(HttpStatusCode.OK, mapOf("status" to "stopped"))
        }

        post("/{id}/tool-result") {
            val id = call.parameters["id"].toUuid("conversation id")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val body = call.receive<JsonObject>()
            if (body.keys.any { it !in toolResultFields }) throw BadRequestException("Invalid result request")
            val request = body.decodeConversationMutation(ResultRequest.serializer())
            if (request.action !in setOf("inspect", "page", "find") || request.partIndex < 0 ||
                request.offset < 0 || request.limit <= 0 || request.action == "find" && request.needle.isNullOrEmpty()
            ) throw BadRequestException("Invalid result request")
            if (!conversationRepo.existsConversationById(id)) throw NotFoundException("Conversation not found")
            try {
                call.respond(chatService.toolResults.query(id, request))
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("TOOL_RESULT_CHANGED")
            } catch (_: IllegalArgumentException) {
                throw BadRequestException("Invalid result request")
            }
        }

        post("/{id}/tool-change") {
            val id = call.parameters["id"].toUuid("conversation id")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val request = call.receive<ToolChangeRequest>()
            call.respond(chatService.toolChanges.review(id, request))
        }

        post("/{id}/tool-approval") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            if (chatService.getConversationIfLoaded(uuid) == null && !conversationRepo.existsConversationById(uuid)) {
                throw NotFoundException("Conversation not found")
            }
            chatService.prepareChat(uuid)
            val request = call.receive<JsonObject>().decodeConversationMutation(ToolApprovalRequest.serializer())
            val parsedMessageId = request.messageId?.takeIf { it.isNotBlank() }?.toUuid("message id")
            when (
                chatService.submitToolApproval(
                    conversationId = uuid,
                    toolCallId = request.toolCallId,
                    approved = request.approved,
                    reason = request.reason,
                    answer = request.answer,
                    messageId = parsedMessageId,
                    partIndex = request.partIndex,
                    expectedScriptSha256 = request.expectedScriptSha256?.takeIf { it.isNotBlank() },
                    siwcPermit = call.planPermit(uuid),
                )
            ) {
                ChatService.ToolApprovalSubmitStatus.ACCEPTED ->
                    call.respond(HttpStatusCode.OK, mapOf("status" to "accepted"))
                ChatService.ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND ->
                    throw CodedApiException(HttpStatusCode.Conflict, "APPROVAL_STALE", "This tool approval request is no longer pending")
                ChatService.ToolApprovalSubmitStatus.SCRIPT_HASH_MISMATCH ->
                    throw CodedApiException(HttpStatusCode.Conflict, "SCRIPT_HASH_MISMATCH", "Script content changed before approval")
            }
        }

        // GET /api/conversations/{id}/codemode-runs/{runId} - Conversation-scoped Codemode run log / overflow reader
        get("/{id}/codemode-runs/{runId}") {
            val baseDir = filesDir ?: throw NotFoundException("Codemode run logs unavailable")
            val uuid = call.parameters["id"].toUuid("conversation id")
            val runId = call.parameters["runId"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw BadRequestException("Missing runId")
            if (!CodemodeRunLogStore.isValidLogFileName("$runId.json")) {
                throw NotFoundException("Codemode run not found")
            }
            val wantOverflow = call.request.queryParameters["overflow"] == "true"
            val conversation = chatService.getConversationIfLoaded(uuid)
                ?: conversationRepo.getConversationById(uuid, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")
            val expectedLogPath = CodemodeRunLogStore.relativePathForRun(runId)
            val expectedOverflowPath = CodemodeRunLogStore.relativePathForOverflow(runId)
            val owned = conversation.messageNodes.asSequence()
                .flatMap { it.messages.asSequence() }
                .flatMap { it.parts.asSequence() }
                .filterIsInstance<UIMessagePart.Tool>()
                .any { part ->
                    val meta = part.metadataAs<CodemodeMetadata>() ?: return@any false
                    meta.runId == runId ||
                        meta.logPath == expectedLogPath ||
                        meta.overflowOutputPath == expectedOverflowPath
                }
            if (!owned) {
                throw NotFoundException("Codemode run not found")
            }
            val relPath = if (wantOverflow) expectedOverflowPath else expectedLogPath
            try {
                resolveManagedWebFile(baseDir, relPath.removePrefix("/"))
            } catch (_: WebFileForbiddenException) {
                throw NotFoundException("Codemode run not found")
            } catch (_: WebFileSymlinkDeniedException) {
                throw NotFoundException("Codemode run not found")
            } catch (_: WebFileNotFoundException) {
                throw NotFoundException("Codemode run not found")
            }
            if (wantOverflow) {
                val output = CodemodeRunLogStore.readOverflowOutput(baseDir, relPath)
                    ?: throw NotFoundException("Codemode overflow output not found")
                call.respond(HttpStatusCode.OK, mapOf("runId" to runId, "output" to output))
            } else {
                val doc = CodemodeRunLogStore.readRunLog(baseDir, relPath)
                    ?: throw NotFoundException("Codemode run log not found")
                call.respond(HttpStatusCode.OK, doc)
            }
        }

        // POST /api/conversations/{id}/cli - Switch CLI agent/mode/model/permission or exit CLI
        post("/{id}/cli") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val body = call.receive<JsonObject>()
            body.rejectPrivateCliBindings()
            val hasAgentId = "agentId" in body
            val agentId = if (hasAgentId) {
                body["agentId"]?.let { elem ->
                    if (elem is JsonNull) null else elem.jsonPrimitive.contentOrNull
                }
            } else null
            val permissionMode = if ("permissionMode" in body) {
                val raw = body["permissionMode"]?.jsonPrimitive?.contentOrNull?.lowercase()
                when (raw) {
                    "ask" -> CliPermissionMode.ASK
                    "auto" -> CliPermissionMode.AUTO
                    else -> throw BadRequestException("Invalid permissionMode")
                }
            } else null
            val modelId = if ("modelId" in body) {
                body["modelId"]?.let { elem ->
                    if (elem is JsonNull) null else elem.jsonPrimitive.contentOrNull
                }
            } else null
            val modeId = if ("modeId" in body) {
                body["modeId"]?.let { elem ->
                    if (elem is JsonNull) null else elem.jsonPrimitive.contentOrNull
                }
            } else null
            val hasProfileMode = "profileMode" in body
            val profileMode = if (hasProfileMode) {
                val elem = body["profileMode"]
                if (elem == null || elem is JsonNull) null else {
                    when (elem.jsonPrimitive.contentOrNull?.lowercase()) {
                        "native_aligned" -> AgyProfileMode.NATIVE_ALIGNED
                        "workspace_agent" -> AgyProfileMode.WORKSPACE_AGENT
                        "raw_agy" -> AgyProfileMode.RAW_AGY
                        "freehand" -> AgyProfileMode.FREEHAND
                        else -> throw BadRequestException("Invalid profileMode")
                    }
                }
            } else null
            val hasWorkspaceAgentName = "workspaceAgentName" in body
            val workspaceAgentName = if (hasWorkspaceAgentName) {
                body["workspaceAgentName"]?.let { elem ->
                    if (elem is JsonNull) null else elem.jsonPrimitive.contentOrNull
                }
            } else null
            val replaceWorkspaceAgentBody = if ("replaceWorkspaceAgentBody" in body) {
                body["replaceWorkspaceAgentBody"]?.let { elem ->
                    if (elem is JsonNull) null else elem.jsonPrimitive.booleanOrNull
                        ?: throw BadRequestException("Invalid replaceWorkspaceAgentBody")
                }
            } else null
            try {
                chatService.updateConversationCliFromApi(
                    conversationId = uuid,
                    hasAgentId = hasAgentId,
                    expectedFreehand = body["expectedFreehand"]?.jsonPrimitive?.booleanOrNull,
                    freehand = body["freehand"]?.jsonPrimitive?.booleanOrNull,
                    agentId = agentId,
                    permissionMode = permissionMode,
                    modelId = modelId,
                    modeId = modeId,
                    hasProfileMode = hasProfileMode,
                    profileMode = profileMode,
                    hasWorkspaceAgentName = hasWorkspaceAgentName,
                    workspaceAgentName = workspaceAgentName,
                    replaceWorkspaceAgentBody = replaceWorkspaceAgentBody,
                    expectedRevision = body["expectedRevision"]?.takeUnless { it is JsonNull }?.let {
                        it.jsonPrimitive.longOrNull ?: throw BadRequestException("Invalid expectedRevision")
                    },
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: MutationConflictException) {
                throw CodedApiException(HttpStatusCode.Conflict, "CLI_CHANGED", "CLI selection changed")
            } catch (e: CliRemoteWorkspaceUnsupportedException) {
                throw BadRequestException(e.message ?: "CLI mode is not supported for remote SSH workspaces")
            } catch (e: IllegalArgumentException) {
                throw BadRequestException(e.message ?: "Invalid CLI request")
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        // GET /api/conversations/{id}/cli/preview - Read-only pre-send composition and transcript trace
        get("/{id}/cli/preview") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val uuid = call.parameters["id"].toUuid("conversation id")
            if (!conversationRepo.existsConversationById(uuid)) {
                throw NotFoundException("Conversation not found")
            }
            val (preview, trace) = chatService.buildAgyContextPreview(uuid)
                ?: throw NotFoundException("CLI preview is unavailable for this conversation")
            call.respond(
                HttpStatusCode.OK,
                CliAgyPreviewDto(
                    conversationId = uuid.toString(),
                    preview = preview.copy(
                        agentProfileHash = "",
                        runtimeAlignment = preview.runtimeAlignment.copy(acpSessionId = null, activeSessionId = null),
                    ),
                    trace = trace.copy(sessionId = null),
                    limited = false,
                ),
            )
        }

        // POST /api/conversations/{id}/cli/restart - Restart CLI session
        post("/{id}/cli/restart") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            try {
                chatService.restartCliSession(uuid)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: CliRemoteWorkspaceUnsupportedException) {
                throw BadRequestException(e.message ?: "CLI mode is not supported for remote SSH workspaces")
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "restarted"))
        }

        suspend fun cliActionTarget(id: Uuid, expected: WorkspaceTarget?): WorkspaceTarget {
            if (expected != null) return expected
            // Older clients omit the target. Freeze the actual selection before resolving files or opening a channel.
            val settings = settingsStore.settingsFlow.value
            val chat = chatService.getConversationIfLoaded(id)
                ?: conversationRepo.getConversationById(id, seedBaseline = false)
                ?: throw NotFoundException("Conversation not found")
            return chatService.workspaceSnapshot(chat, settings).workspaceTarget(settings)
                ?: throw CodedApiException(HttpStatusCode.Conflict, "ASSISTANT_CHANGED", "The active assistant changed")
        }

        // POST /api/conversations/{id}/cli/shell - Run one-off shell command in CLI workspace
        post("/{id}/cli/shell") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<JsonObject>().decodeConversationMutation(CliShellCommandRequest.serializer())
            val command = request.command.trim()
            if (command.isBlank()) {
                throw BadRequestException("command must not be blank")
            }
            try {
                val target = cliActionTarget(uuid, request.expectedWorkspace)
                chatService.runCliShellCommand(uuid, command, expectedWorkspace = target)
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: CliRemoteWorkspaceUnsupportedException) {
                throw BadRequestException(e.message ?: "CLI mode is not supported for remote SSH workspaces")
            }
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        suspend fun cliConversation(id: Uuid): Conversation =
            chatService.getConversationIfLoaded(id)
                ?: conversationRepo.managedRow(id)?.takeIf { it.deletedAt == null }
                ?: throw NotFoundException("Conversation not found")

        suspend fun cliHost(conversation: Conversation): String? {
            val settings = settingsStore.settingsFlow.value
            settings.getAssistantById(conversation.assistantId) ?: return null
            if (conversation.isLockedToEmptyWorkspace) return null
            return conversation.effectivePrimaryWorkspaceId(settings)?.toString()
                ?: workspaceRepository?.resolveSharedCliWorkspaceId(settings.sharedCliWorkspaceId)
        }

        suspend fun cliRuntime(id: Uuid): CliRuntimeSnapshotDto {
            val conversation = cliConversation(id)
            val cli = conversation.cliSession
            val process = acpSessionManager?.processState(id)?.takeIf {
                it.conversationId == id && it.agentId == cli?.agentId
            }
            val runtime = process?.let { acpSessionManager?.webRuntime(it, cli) }
            val cached = if (cli != null && runtime?.hasCatalogChoices != true) {
                val host = cliHost(conversation)
                val catalog = acpSessionManager?.catalogStore
                catalog?.ensureLoaded()
                catalog?.resolveForSession(cli, host)?.takeIf {
                    it.hostKey == host && it.hasChoices && (cli.agentId != CliAgent.AGY ||
                        !AgyWorkspaceBinding.managedLoginChanged(cli.agyLoginSource, settingsStore.settingsFlow.value) &&
                        (cli.runtimeGeneration == null || workspaceRepository?.cliHostGeneration(it.hostKey) == cli.runtimeGeneration))
                }?.let {
                    AcpRuntimeInfo(
                        configOptions = it.configOptions.map { option ->
                            val saved = when (option.category ?: option.id) {
                                "model" -> cli.modelId
                                "mode" -> cli.modeId
                                else -> null
                            } ?: cli.configValues[option.id]
                            if (saved == null) option else option.copy(currentValue = saved)
                        },
                        models = it.models,
                        currentModelId = cli.modelId ?: it.defaultModelId,
                        modes = it.modes,
                        currentModeId = cli.modeId ?: it.defaultModeId,
                    ).toDto()
                }
            } else null
            return CliRuntimeSnapshotDto(
                active = process != null,
                conversationId = id.toString(),
                agentId = cli?.agentId,
                busy = process?.busy == true,
                runtime = runtime?.toDto(),
                catalog = cached,
                selected = cli?.let { CliAgentDefaultConfig(it.agentId, it.modelId, it.modeId, it.configValues) },
                revision = conversation.revision,
                effectiveProfileMode = if (cli?.agentId == CliAgent.AGY) chatService.resolveCliProfileMode(conversation) else null,
                canEditAgyHistory = chatService.canEditAgyHistory(conversation),
                compactSupported = cli?.agentId == CliAgent.AGY && process?.busy == false &&
                    runtime?.commands?.any { it.name == "compact" } == true &&
                    !cli.needsHistorySeed && chatService.buildAgyContextPreview(id)?.first?.runtimeAlignment?.configSyncStatus == "SYNCED",
            )
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        fun runtimeEvents(id: Uuid): Flow<ConversationStreamPayload.Feedback> {
            val active = acpSessionManager?.processFor(id)?.flatMapLatest { process ->
                process?.runtime?.map { Unit } ?: flowOf(Unit)
            } ?: flowOf(Unit)
            val selection = chatService.getConversationFlow(id).map { chat ->
                chat.cliSession?.let { it to chat.revision }
            }.distinctUntilChanged()
            val catalog = acpSessionManager?.catalogStore?.catalogs?.map { catalogs ->
                val cli = chatService.getConversationIfLoaded(id)?.cliSession
                if (cli == null || acpSessionManager?.processState(id)?.runtime?.value?.hasCatalogChoices == true) null
                else catalogs.entries.filter { it.agentId == cli.agentId && (cli.hostKey == null || it.hostKey == cli.hostKey) }
            }?.distinctUntilChanged() ?: flowOf(null)
            return combine(active, selection, catalog) { _, _, _ -> Unit }.mapLatest {
                try {
                    cliRuntime(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // An unavailable host or preview must not interrupt the message stream.
                    CliRuntimeSnapshotDto(active = false, conversationId = id.toString())
                }
            }.distinctUntilChanged().map {
                ConversationStreamPayload.Feedback("cli_runtime", JsonInstant.encodeToString(it))
            }
        }

        get("/{id}/cli/runtime") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val id = call.parameters["id"].toUuid("conversation id")
            if (chatService.getConversationIfLoaded(id) == null && !conversationRepo.existsConversationById(id)) {
                call.respond(CliRuntimeSnapshotDto(active = false, conversationId = id.toString()))
                return@get
            }
            call.respond(cliRuntime(id))
        }

        fun cliOptionsBusy(id: Uuid): Boolean = when (chatService.managementBusyReason(id)) {
            null -> false
            "QUEUED_MESSAGES" -> chatService.getMessageQueueStateIfLoaded(id)?.paused != true
            else -> true
        }

        post("/{id}/cli/history-check") {
            val id = call.parameters["id"].toUuid("conversation id")
            if (cliOptionsBusy(id)) throw ConflictException("Conversation is busy")
            chatService.prepareChat(id)
            val cli = cliConversation(id).cliSession
            if (cli?.agentId != CliAgent.AGY) throw ConflictException("CLI session changed")
            call.respond(cliRuntime(id))
        }

        post("/{id}/cli/catalog") {
            val id = call.parameters["id"].toUuid("conversation id")
            if (cliOptionsBusy(id)) throw ConflictException("Conversation is busy")
            val conversation = cliConversation(id)
            val cli = conversation.cliSession ?: throw ConflictException("CLI session changed")
            val host = cliHost(conversation) ?: throw ConflictException("No CLI runtime available")
            try {
                chatService.probeCliCatalog(cli.agentId, host)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw ConflictException("Cannot load CLI options on the selected host")
            }
            call.respond(cliRuntime(id))
        }

        post("/{id}/cli/option") {
            val id = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<JsonObject>().decodeConversationMutation(CliOptionRequest.serializer())
            chatService.prepareChat(id)
            val snapshot = cliRuntime(id)
            if (snapshot.agentId != request.agentId || snapshot.revision != request.expectedRevision ||
                snapshot.busy || cliOptionsBusy(id)
            ) {
                throw ConflictException("CLI session changed or busy")
            }
            val info = snapshot.catalog ?: snapshot.runtime
            val saved = snapshot.selected
            val (options, selected) = when (request.kind) {
                "config" -> {
                    val option = info?.configOptions?.firstOrNull { it.id == request.optionId }
                    val value = saved?.configValues?.get(request.optionId) ?: when (option?.category ?: request.optionId) {
                        "model" -> saved?.modelId
                        "mode" -> saved?.modeId
                        else -> null
                    }
                    option?.options to value
                }
                "model" -> info?.models to saved?.modelId
                "mode" -> info?.modes to saved?.modeId
                else -> throw BadRequestException("Invalid option kind")
            }
            val reselect = request.agentId == CliAgent.AGY && selected == request.value && request.value.isNotBlank()
            if (request.optionId.isBlank() || request.kind != "config" && request.optionId != request.kind ||
                !reselect && options.orEmpty().none { it.id == request.value }
            ) throw ConflictException("CLI option changed")
            try {
                when (request.kind) {
                    "config" -> chatService.setCliConfigOption(id, request.optionId, request.value, request.expectedRevision, request.agentId)
                    "model" -> chatService.setCliModel(id, request.value, request.expectedRevision, request.agentId)
                    "mode" -> chatService.setCliMode(id, request.value, request.expectedRevision, request.agentId)
                }
            } catch (_: IllegalArgumentException) {
                throw ConflictException("CLI option unavailable")
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict("CLI_CHANGED")
            }
            call.respond(cliRuntime(id))
        }

        post("/{id}/cli/compact") {
            val id = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<JsonObject>().decodeConversationMutation(CliCompactRequest.serializer())
            val operationId = request.operationId.toUuid("operation id").toString()
            if (request.target != "main" || request.expectedRevision < 0L) {
                throw BadRequestException("Invalid compression target or revision")
            }
            if (!request.useAppSummary && request.followUp.isNotBlank()) {
                throw BadRequestException("Follow-up requires explicit summary selection")
            }
            if (request.fileIds.isNotEmpty() && request.followUp.isBlank()) {
                throw BadRequestException("Attachments require a follow-up task")
            }
            if (request.fileIds.distinct().size != request.fileIds.size) throw BadRequestException("Duplicate upload")
            val target = cliActionTarget(id, request.expectedWorkspace)
            if (target.cliAgentId != CliAgent.AGY) throw ConflictException("CLI session changed")
            val followUp = buildList {
                if (request.followUp.isNotBlank()) add(UIMessagePart.Text(request.followUp))
                for (fileId in request.fileIds) add(filesManager.uploadedPart(fileId))
            }
            val state = try {
                chatService.startCliCompact(
                    conversationId = id,
                    origin = CompressOrigin.WEB,
                    operationId = operationId,
                    expectedRevision = request.expectedRevision,
                    useAppSummary = request.useAppSummary,
                    followUp = followUp,
                    review = request.review,
                    confirmMultiple = request.confirmMultiple,
                    expectedWorkspace = target,
                )
            } catch (conflict: MutationConflictException) {
                conflict.sendConflict()
            } catch (e: CompressRejectedException) {
                val status = when (e.code) {
                    CompressErrorCodes.NOTHING_TO_COMPRESS, CompressErrorCodes.NOT_ENOUGH_MESSAGES -> HttpStatusCode.BadRequest
                    else -> HttpStatusCode.Conflict
                }
                throw CodedApiException(status, e.code, e.message ?: e.code)
            }
            call.respond(HttpStatusCode.Accepted, CompressStateResponse(state.toDto(id)))
        }

        // SSE /api/conversations/{id}/stream - Stream conversation updates
        route("/{id}/stream") {
            // Validation must run before the sse handler: respond() in the SSE
            // handler commits the status line and headers first, so anything
            // thrown there can no longer produce a JSON 404. handle() on the same
            // route node runs before it and its exceptions still reach StatusPages.
            handle {
                val uuid = call.parameters["id"].toUuid("conversation id")
                if (!conversationRepo.existsConversationById(uuid)) {
                    throw NotFoundException("Conversation not found")
                }
            }

            sse {
                val id = call.parameters["id"] ?: return@sse
                val uuid = runCatching { Uuid.parse(id) }.getOrNull() ?: return@sse

                chatService.prepareChat(uuid)
                chatService.addConversationReference(uuid)

                heartbeat {
                    period = 15.seconds
                }

                try {
                    runWhileAuthValid {
                        val knownErrorIds = chatService.errors.value.map { it.id }.toMutableSet()

                        val history = combine(
                            chatService.getAttachedSendFlow(uuid).map { it?.holdReason }.distinctUntilChanged(),
                            ContextJournal.changes.map { ContextJournal.policy(uuid) }.distinctUntilChanged(),
                            chatService.getContextDisplayFlow(uuid),
                        ) { hold, policy, display -> Triple(hold, policy, display) }
                        val conversationEvents = combine(
                            chatService.getConversationFlow(uuid),
                            chatService
                                .getGenerationJobStateFlow(uuid)
                                .map { it != null }
                                .distinctUntilChanged(),
                            chatService.getReplyMessageIdFlow(uuid),
                            settingsStore.settingsFlow,
                            history,
                        ) { conversation, isGenerating, replyId, settings, (holdReason, policy, display) ->
                            val view = chatService.workspaceView(conversation, settings)
                            val (status, canRetry) = historyState(view, holdReason)
                            ConversationStreamPayload.Conversation(
                                view, isGenerating, replyId?.takeIf { isGenerating }?.toString(),
                                view.workspaceTarget(settings), status, policy, canRetry, display.takeUnless { it.isEmpty },
                            )
                        }

                        val errorEvents = chatService.errors.map { errors ->
                            errors
                                .asSequence()
                                .filter { it.conversationId == uuid && knownErrorIds.add(it.id) }
                                .map { chatError ->
                                    ErrorEvent(
                                        errorCode = chatError.replySaveCode,
                                        message = chatError.error.message?.takeIf { it.isNotBlank() }
                                            ?: chatError.error.toString(),
                                        solution = chatError.solution?.takeIf { it == ChatErrorSolution.CompressAndRetry }
                                            ?.let { "compress_and_retry" },
                                    )
                                }
                                .toList()
                        }.map { events ->
                            ConversationStreamPayload.BatchErrors(events)
                        }

                        // 有状态错误快照：建连和重连立即补发当前未关闭的会话错误，关闭/新回合开始时推空列表清掉
                        val errorsStateEvents = chatService.errors
                            .conversationErrorsFlow(uuid)
                            .map { ConversationStreamPayload.ErrorsState(it) }

                        val queueEvents = combine(
                            chatService.getMessageQueueFlow(uuid), chatService.waitFor(uuid),
                        ) { queueState, wait ->
                            ConversationStreamPayload.Queue(queueState, wait?.toDto())
                        }

                        val attachedSendEvents = chatService.getAttachedSendFlow(uuid).map { attachedSend ->
                            ConversationStreamPayload.AttachedSend(attachedSend)
                        }

                        // claudelife：会话缓存保活状态 → `cache_warm` 事件（Web 输入框提示区）
                        val cacheWarmEvents = chatService.observeCacheWarmStatus(uuid).map { status ->
                            ConversationStreamPayload.CacheWarm(status)
                        }

                        // 后台压缩状态 → `compress_state`（连上时若有状态先推一次）
                        val compressEvents = chatService.compressStateFlow(uuid).filterNotNull().map { state ->
                            ConversationStreamPayload.Compress(state)
                        }

                        // 「仅提醒」档位的压缩提示 → `compress_suggestion`（null 清掉）
                        val suggestionEvents = chatService.compressSuggestionFlow(uuid).map { suggestion ->
                            ConversationStreamPayload.Suggestion(suggestion)
                        }

                        // 操作确证结果（发送落库 / 重答有效候选 / 终态），独立于 snapshot/node_update seq
                        val sentTurnOutcomes = mutableMapOf<Uuid, TurnOutcome>()
                        val turnResultEvents = chatService.getTurnOutcomesFlow(uuid).transform { outcomes ->
                            for ((opId, outcome) in outcomes) {
                                if (sentTurnOutcomes[opId] == outcome) continue
                                sentTurnOutcomes[opId] = outcome
                                val dto = when (outcome) {
                                    is TurnOutcome.Published -> ConversationTurnResultEvent(
                                        conversationId = uuid.toString(),
                                        kind = outcome.kind.name.lowercase(),
                                        status = "published",
                                        operationId = outcome.operationId.toString(),
                                        assistantId = outcome.assistantId.toString(),
                                        generation = outcome.generation,
                                        userNodeId = outcome.userNodeId.toString(),
                                        userMessageId = outcome.userMessageId.toString(),
                                        queueRunId = outcome.queueRunId?.toString(),
                                        answerMessageId = outcome.answerMessageId?.toString(),
                                        answerAnchorNodeId = outcome.answerAnchorNodeId?.toString(),
                                    )
                                    is TurnOutcome.Ended -> ConversationTurnResultEvent(
                                        conversationId = uuid.toString(),
                                        kind = outcome.kind.name.lowercase(),
                                        status = "ended",
                                        operationId = outcome.operationId.toString(),
                                        assistantId = outcome.assistantId.toString(),
                                        generation = outcome.generation,
                                    )
                                }
                                emit(
                                    ConversationStreamPayload.Feedback(
                                        "turn_result",
                                        JsonInstant.encodeToString(ConversationTurnResultEvent.serializer(), dto),
                                    ),
                                )
                            }
                        }

                        // Share the chat stream so two open tabs leave room for normal requests.
                        val feedback = if (call.request.queryParameters["feedback"] == "true") {
                            chatService.cliFeedbackEvents(uuid).map { (event, data) -> ConversationStreamPayload.Feedback(event, data) }
                        } else emptyFlow()
                        emitConversationStream(
                            uuid = uuid,
                            displayProjector = displayProjector,
                            queueStateProvider = { chatService.getMessageQueueStateIfLoaded(uuid) },
                            attachedSendProvider = { chatService.getAttachedSendIfLoaded(uuid) },
                            cacheWarmNowMs = { chatService.cacheWarmNowMs() },
                            upstreamEvents = merge(
                                conversationEvents,
                                errorEvents,
                                errorsStateEvents,
                                queueEvents,
                                attachedSendEvents,
                                cacheWarmEvents,
                                compressEvents,
                                suggestionEvents,
                                turnResultEvents,
                                runtimeEvents(uuid),
                                feedback,
                            ),
                            emitEvent = { event, data -> send(data = data, event = event) },
                        )
                    }
                } finally {
                    chatService.removeConversationReference(uuid)
                }
            }
        }
    }
}

private val toolResultFields = setOf(
    "messageId", "partIndex", "toolCallId", "receiptId", "expectedWorkspace", "action", "offset", "limit", "needle", "stream",
)

private fun ChatService.Wait.toDto() = ConversationWaitDto(
    reason, operationId?.toString(), runId?.toString(), messageId?.toString(), replyId?.toString(),
)

private const val MAX_NODE_UPDATES_PER_EVENT = 8
internal const val SSE_NODE_COALESCE_MS = 30L

private val ChatError.replySaveCode: String?
    get() = when ((error as? ChatService.PendingReplySave)?.durable) {
        true -> "HISTORY_REPLY_PENDING_SAVE"
        false -> "HISTORY_REPLY_MEMORY_ONLY"
        null -> null
    }

internal fun ChatError.toConversationErrorDto(): ConversationErrorDto = ConversationErrorDto(
    id = id.toString(),
    errorCode = replySaveCode,
    message = error.message?.takeIf { it.isNotBlank() } ?: error.toString(),
    title = title?.takeIf { it.isNotBlank() },
    solution = solution?.takeIf { it == ChatErrorSolution.CompressAndRetry }?.let { "compress_and_retry" },
    timestamp = timestamp,
    affectsReply = affectsReply,
)

internal fun Flow<List<ChatError>>.conversationErrorsFlow(conversationId: Uuid): Flow<ConversationErrorsEvent> =
    map { errors ->
        ConversationErrorsEvent(
            conversationId = conversationId.toString(),
            errors = errors.asSequence()
                .filter { it.conversationId == conversationId }
                .map { it.toConversationErrorDto() }
                .toList(),
        )
    }.distinctUntilChanged()

internal fun Route.conversationErrorDismissRoute(
    dismiss: (conversationId: Uuid, errorId: Uuid) -> Unit,
) {
    delete("/{id}/errors/{errorId}") {
        val conversationId = (call.parameters["id"] ?: throw BadRequestException("Missing conversation id"))
            .toUuid("conversation id")
        val errorId = (call.parameters["errorId"] ?: throw BadRequestException("Missing error id"))
            .toUuid("error id")
        dismiss(conversationId, errorId)
        call.respond(HttpStatusCode.NoContent)
    }
}

internal sealed interface ConversationStreamPayload {
    data class Conversation(
        val conversation: me.rerere.rikkihub.data.model.Conversation,
        val isGenerating: Boolean,
        val replyMessageId: String? = null,
        val workspaceTarget: WorkspaceTarget? = null,
        val historyStatus: String? = null,
        val policy: ContextPolicy = ContextJournal.policy(conversation.id),
        val canRetryFork: Boolean = false,
        val contextDisplay: ContextDisplay? = null,
    ) : ConversationStreamPayload

    data object FlushPendingConversation : ConversationStreamPayload

    data class Feedback(val event: String, val data: String) : ConversationStreamPayload

    data class BatchErrors(val events: List<ErrorEvent>) : ConversationStreamPayload

    data class ErrorsState(val event: ConversationErrorsEvent) : ConversationStreamPayload

    data class Queue(val queueState: MessageQueueState, val wait: ConversationWaitDto? = null) : ConversationStreamPayload

    data class AttachedSend(val attachedSend: me.rerere.rikkihub.service.AttachedSendState?) : ConversationStreamPayload

    data class CacheWarm(val status: me.rerere.ai.claudelife.CacheWarmStatus) : ConversationStreamPayload

    data class Compress(val state: me.rerere.rikkihub.service.CompressState) : ConversationStreamPayload

    data class Suggestion(val suggestion: me.rerere.rikkihub.service.CompressSuggestion?) : ConversationStreamPayload
}

internal suspend fun emitConversationStream(
    uuid: Uuid,
    displayProjector: me.rerere.rikkihub.web.dto.WebDisplayProjector?,
    queueStateProvider: () -> MessageQueueState?,
    cacheWarmNowMs: () -> Long,
    upstreamEvents: Flow<ConversationStreamPayload>,
    timeSource: TimeSource = TimeSource.Monotonic,
    coalesceMs: Long = SSE_NODE_COALESCE_MS,
    attachedSendProvider: () -> me.rerere.rikkihub.service.AttachedSendState? = { null },
    emitEvent: suspend (event: String, data: String) -> Unit,
) = coroutineScope {
    var sequence = 0L
    var emittedConversation: me.rerere.rikkihub.data.model.Conversation? = null
    var emittedIsGenerating = false
    var replyMessageId: String? = null
    var workspaceTarget: WorkspaceTarget? = null
    var historyStatus: String? = null
    var canRetryFork = false
    var contextDisplay: ContextDisplay? = null
    var policy = ContextJournal.policy(uuid)
    var pathStamp: String? = null
    var replyPathKey = ""
    var prefixes = emptyMap<Uuid, String>()
    var pendingConversationPayload: ConversationStreamPayload.Conversation? = null
    var lastEmitMark: TimeMark? = null
    var flushTimerJob: Job? = null
    val flushTicks = Channel<ConversationStreamPayload>(Channel.CONFLATED)

    suspend fun emitSnapshot(
        seq: Long,
        conversation: me.rerere.rikkihub.data.model.Conversation,
        isGenerating: Boolean,
    ) {
        val queueState = queueStateProvider()
        prefixes = conversation.forkPrefixStamps(policy)
        if (isGenerating && replyMessageId != null) {
            val draft = conversation.messageNodes.lastOrNull { it.currentMessage.id.toString() == replyMessageId }
            if (draft != null) prefixes = prefixes - draft.id
        }
        val dto = conversation.toDto(
            isGenerating = isGenerating,
            queueSize = queueState?.messages?.size ?: 0,
            queuePaused = queueState?.paused ?: false,
            attachedSend = attachedSendProvider()?.toDto(),
            workspaceTarget = workspaceTarget,
            historyStatus = historyStatus,
            forkPrefixes = prefixes,
            canRetryFork = canRetryFork,
        ).copy(replyMessageId = replyMessageId, contextDisplay = contextDisplay)
        pathStamp = dto.pathStamp
        replyPathKey = dto.replyPathKey
        val json = JsonInstant.encodeToString(
            ConversationSnapshotEvent(
                seq = seq,
                conversation = displayProjector?.project(dto, conversation, isGenerating = isGenerating) ?: dto,
            )
        )
        emitEvent("snapshot", json)
    }

    suspend fun emitNodeUpdate(
        seq: Long,
        conversation: me.rerere.rikkihub.data.model.Conversation,
        node: me.rerere.rikkihub.data.model.MessageNode,
        nodeIndex: Int,
        isGenerating: Boolean,
    ) {
        val streaming = isGenerating && node.currentMessage.id.toString() == replyMessageId
        val nodeDto = node.toDto(prefixes[node.id].takeUnless { streaming }).let {
            displayProjector?.projectNode(it, conversation, nodeIndex, isGenerating = isGenerating) ?: it
        }
        val json = JsonInstant.encodeToString(
            ConversationNodeUpdateEvent(
                seq = seq,
                conversationId = conversation.id.toString(),
                nodeId = nodeDto.id,
                nodeIndex = nodeIndex,
                node = nodeDto,
                updateAt = conversation.updateAt.toEpochMilli(),
                isGenerating = isGenerating,
                replyMessageId = replyMessageId,
                replyEpoch = conversation.replyEpoch,
                pathStamp = pathStamp,
                replyPathKey = replyPathKey,
            )
        )
        emitEvent("node_update", json)
    }

    suspend fun flushConversationPayload(payload: ConversationStreamPayload.Conversation) {
        flushTimerJob?.cancel()
        flushTimerJob = null
        pendingConversationPayload = null

        val conversation = payload.conversation
        val isGenerating = payload.isGenerating
        val replyChanged = replyMessageId != payload.replyMessageId
        replyMessageId = payload.replyMessageId
        val targetChanged = workspaceTarget != payload.workspaceTarget || contextDisplay != payload.contextDisplay ||
            historyStatus != payload.historyStatus || policy != payload.policy || canRetryFork != payload.canRetryFork
        policy = payload.policy
        canRetryFork = payload.canRetryFork
        contextDisplay = payload.contextDisplay
        workspaceTarget = payload.workspaceTarget
        historyStatus = payload.historyStatus
        val emitted = emittedConversation

        if (emitted == null) {
            sequence += 1
            emitSnapshot(sequence, conversation, isGenerating)
            lastEmitMark = timeSource.markNow()
        } else {
            val contentIdentical = emitted === conversation
            val metadataChanged = !contentIdentical && !emitted.sameMetadataAs(conversation)
            val changedIndices = if (contentIdentical) {
                emptyList()
            } else {
                emitted.changedNodeIndices(conversation)
            }
            val depthShifted = emitted.messageNodes.size != conversation.messageNodes.size &&
                displayProjector?.dependsOnDepth(conversation) == true
            val sendSnapshot = metadataChanged || targetChanged ||
                depthShifted ||
                changedIndices == null ||
                changedIndices.size > MAX_NODE_UPDATES_PER_EVENT ||
                changedIndices.any { index ->
                    index < emitted.messageNodes.lastIndex &&
                        emitted.messageNodes[index].currentMessage !== conversation.messageNodes[index].currentMessage
                } ||
                // Reordering/index churn is ambiguous for index-based
                // client updates; a snapshot is the safe fallback.
                (changedIndices.size > 1 && changedIndices.first() < emitted.messageNodes.size)

            when {
                sendSnapshot -> {
                    sequence += 1
                    emitSnapshot(sequence, conversation, isGenerating)
                    lastEmitMark = timeSource.markNow()
                }

                changedIndices.isNotEmpty() -> {
                    if (conversation.messageNodes.size != emitted.messageNodes.size) {
                        pathStamp = conversation.replyPathStamp
                        replyPathKey = conversation.replyPathKey
                    }
                    if (!isGenerating || conversation.messageNodes.size != emitted.messageNodes.size) {
                        prefixes = conversation.forkPrefixStamps(policy)
                    }
                    for (index in changedIndices) {
                        sequence += 1
                        emitNodeUpdate(
                            sequence,
                            conversation,
                            conversation.messageNodes[index],
                            index,
                            isGenerating,
                        )
                    }
                    lastEmitMark = timeSource.markNow()
                }

                conversation.messageNodes.isEmpty() &&
                    (isGenerating != emittedIsGenerating || emitted.updateAt != conversation.updateAt) -> {
                    sequence += 1
                    emitSnapshot(sequence, conversation, isGenerating)
                    lastEmitMark = timeSource.markNow()
                }

                conversation.messageNodes.isNotEmpty() &&
                    (replyChanged || isGenerating != emittedIsGenerating || emitted.updateAt != conversation.updateAt) -> {
                    val lastIndex = conversation.messageNodes.lastIndex
                    if (!isGenerating && emittedIsGenerating) prefixes = conversation.forkPrefixStamps(policy)
                    sequence += 1
                    emitNodeUpdate(
                        sequence,
                        conversation,
                        conversation.messageNodes[lastIndex],
                        lastIndex,
                        isGenerating,
                    )
                    lastEmitMark = timeSource.markNow()
                }
            }
        }

        emittedConversation = conversation
        emittedIsGenerating = isGenerating
    }

    suspend fun flushPendingIfPresent() {
        val pending = pendingConversationPayload ?: return
        flushConversationPayload(pending)
    }

    try {
        val guardedUpstream = upstreamEvents.onCompletion { cause ->
            if (cause != null) {
                flushTimerJob?.cancel()
            } else {
                flushTimerJob?.join()
            }
            flushTicks.close()
        }
        merge(guardedUpstream, flushTicks.receiveAsFlow()).collect { payload ->
            when (payload) {
                is ConversationStreamPayload.Conversation -> {
                    val baseline = emittedConversation
                    if (baseline != null && baseline.generation == payload.conversation.generation &&
                        baseline.replyEpoch > payload.conversation.replyEpoch
                    ) return@collect
                    val emitMark = lastEmitMark
                    val immediateBarrier = baseline == null ||
                        payload.isGenerating != emittedIsGenerating ||
                        payload.replyMessageId != replyMessageId ||
                        payload.workspaceTarget != workspaceTarget ||
                        payload.historyStatus != historyStatus ||
                        payload.policy != policy ||
                        payload.canRetryFork != canRetryFork ||
                        payload.contextDisplay != contextDisplay ||
                        !payload.isGenerating ||
                        payload.conversation.messageNodes.size != baseline.messageNodes.size ||
                        !baseline.sameMetadataAs(payload.conversation) ||
                        emitMark == null ||
                        emitMark.elapsedNow().inWholeMilliseconds >= coalesceMs

                    if (immediateBarrier) {
                        flushConversationPayload(payload)
                    } else {
                        pendingConversationPayload = payload
                        if (flushTimerJob?.isActive != true) {
                            val elapsedMs = emitMark.elapsedNow().inWholeMilliseconds
                            val remainingMs = (coalesceMs - elapsedMs).coerceAtLeast(1L)
                            flushTimerJob = launch {
                                delay(remainingMs)
                                flushTicks.trySend(ConversationStreamPayload.FlushPendingConversation)
                            }
                        }
                    }
                }

                is ConversationStreamPayload.FlushPendingConversation -> {
                    val pending = pendingConversationPayload ?: return@collect
                    flushConversationPayload(pending)
                }

                is ConversationStreamPayload.Feedback -> emitEvent(payload.event, payload.data)

                is ConversationStreamPayload.BatchErrors -> {
                    if (payload.events.isNotEmpty()) {
                        flushPendingIfPresent()
                        payload.events.forEach { event ->
                            emitEvent("error", JsonInstant.encodeToString(event))
                        }
                    }
                }

                is ConversationStreamPayload.ErrorsState -> {
                    flushPendingIfPresent()
                    emitEvent("errors", JsonInstant.encodeToString(payload.event))
                }

                is ConversationStreamPayload.CacheWarm -> {
                    val json = JsonInstant.encodeToString(
                        payload.status.toEvent(
                            conversationId = uuid.toString(),
                            monotonicNowMs = cacheWarmNowMs(),
                        )
                    )
                    emitEvent("cache_warm", json)
                }

                is ConversationStreamPayload.Compress -> {
                    flushPendingIfPresent()
                    emitEvent("compress_state", JsonInstant.encodeToString(payload.state.toDto(uuid)))
                }

                is ConversationStreamPayload.Suggestion -> {
                    flushPendingIfPresent()
                    emitEvent("compress_suggestion", JsonInstant.encodeToString(payload.suggestion.toEvent(uuid)))
                }

                is ConversationStreamPayload.Queue -> {
                    flushPendingIfPresent()
                    val json = JsonInstant.encodeToString(
                        ConversationQueueEvent(
                            conversationId = uuid.toString(),
                            queue = payload.queueState.toDto(payload.wait),
                        )
                    )
                    emitEvent("queue_update", json)
                }

                is ConversationStreamPayload.AttachedSend -> {
                    flushPendingIfPresent()
                    val json = JsonInstant.encodeToString(
                        ConversationAttachedSendEvent(
                            conversationId = uuid.toString(),
                            attachedSend = payload.attachedSend?.toDto(),
                        )
                    )
                    emitEvent("attached_send", json)
                }
            }
        }
    } finally {
        flushTimerJob?.cancel()
        flushTicks.close()
    }
}

private data class ConversationInjectionIds(
    val modeInjectionIds: Set<Uuid>,
    val lorebookIds: Set<Uuid>,
    val diceIds: Set<Uuid>,
)

private fun validateConversationInjectionIds(
    settings: me.rerere.rikkihub.data.datastore.Settings,
    modeInjectionIds: List<String>,
    lorebookIds: List<String>,
    diceIds: List<String>,
): ConversationInjectionIds {
    val validModeInjectionIds = settings.promptLibraryIds()
    val requestedModeInjectionIds = modeInjectionIds.map { it.toUuid("modeInjectionIds") }.toSet()
    if (!validModeInjectionIds.containsAll(requestedModeInjectionIds)) {
        throw BadRequestException("modeInjectionIds contains unknown injection id")
    }

    val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
    val requestedLorebookIds = lorebookIds.map { it.toUuid("lorebookIds") }.toSet()
    if (!validLorebookIds.containsAll(requestedLorebookIds)) {
        throw BadRequestException("lorebookIds contains unknown lorebook id")
    }

    val validDiceIds = settings.dice.map { it.id }.toSet()
    val requestedDiceIds = diceIds.map { it.toUuid("diceIds") }.toSet()
    if (!validDiceIds.containsAll(requestedDiceIds)) {
        throw BadRequestException("diceIds contains unknown dice id")
    }

    return ConversationInjectionIds(
        modeInjectionIds = requestedModeInjectionIds,
        lorebookIds = requestedLorebookIds,
        diceIds = requestedDiceIds,
    )
}

internal suspend fun applyInitialConversationInjections(
    chatService: ChatService,
    settingsStore: SettingsStore,
    conversationId: Uuid,
    modeInjectionIds: List<String>?,
    lorebookIds: List<String>?,
    diceIds: List<String>?,
) {
    if (modeInjectionIds == null && lorebookIds == null && diceIds == null) {
        return
    }

    val conversation = chatService.getConversationFlow(conversationId).first()
    val settings = settingsStore.settingsFlow.first()
    val assistant = settings.assistants.firstOrNull { it.id == conversation.assistantId }
        ?: throw NotFoundException("Assistant not found")
    if (!assistant.allowConversationPromptInjection) {
        if (modeInjectionIds.orEmpty().isNotEmpty() || lorebookIds.orEmpty().isNotEmpty() || diceIds.orEmpty().isNotEmpty()) {
            throw BadRequestException("Conversation prompt injection is not enabled for this assistant")
        }
        return
    }

    val (requestedModeInjectionIds, requestedLorebookIds, requestedDiceIds) = validateConversationInjectionIds(
        settings = settings,
        modeInjectionIds = modeInjectionIds ?: conversation.modeInjectionIds.map { it.toString() },
        lorebookIds = lorebookIds ?: conversation.lorebookIds.map { it.toString() },
        diceIds = diceIds ?: conversation.diceIds.filter { id -> settings.dice.any { it.id == id } }.map { it.toString() },
    )

    chatService.updateConversationState(conversationId) {
        it.copy(
            modeInjectionIds = requestedModeInjectionIds,
            lorebookIds = requestedLorebookIds,
            diceIds = requestedDiceIds,
        )
    }
}

@Serializable
private data class ChangeConversationWorkspaceRequest(
    val expectedWorkspace: WorkspaceTarget,
    val locked: Boolean,
    val ids: List<String>? = null,
    val operation: String? = null,
    val expectedAssistantId: String? = null,
    val folderId: String? = null,
    val initialTitle: String? = null,
)

@Serializable
private data class CliCompactRequest(
    val target: String,
    val operationId: String,
    val expectedRevision: Long,
    val useAppSummary: Boolean = false,
    val followUp: String = "",
    val fileIds: List<Long> = emptyList(),
    val review: Boolean = false,
    val confirmMultiple: Boolean = false,
    val expectedWorkspace: WorkspaceTarget? = null,
)

@Serializable
private data class CliOptionRequest(
    val expectedRevision: Long,
    val agentId: String,
    val kind: String,
    val optionId: String,
    val value: String,
)

@Serializable
private data class CliShellCommandRequest(
    val command: String,
    val expectedWorkspace: WorkspaceTarget? = null,
)

@Serializable
private data class CliChoiceDto(
    val id: String,
    val name: String,
    val description: String? = null,
)

@Serializable
private data class CliConfigOptionDto(
    val id: String,
    val name: String,
    val category: String? = null,
    val currentValue: String,
    val options: List<CliChoiceDto> = emptyList(),
)

@Serializable
private data class CliCommandDto(
    val name: String,
    val description: String,
    val inputHint: String? = null,
)

@Serializable
private data class CliRuntimeInfoDto(
    val configOptions: List<CliConfigOptionDto> = emptyList(),
    val models: List<CliChoiceDto> = emptyList(),
    val currentModelId: String? = null,
    val modes: List<CliChoiceDto> = emptyList(),
    val currentModeId: String? = null,
    val commands: List<CliCommandDto> = emptyList(),
    val commandsReady: Boolean = false,
    val usedTokens: Long? = null,
    val contextTokens: Long? = null,
    val title: String? = null,
)

@Serializable
private data class CliRuntimeSnapshotDto(
    val active: Boolean,
    val conversationId: String,
    val agentId: String? = null,
    val busy: Boolean = false,
    val runtime: CliRuntimeInfoDto? = null,
    val catalog: CliRuntimeInfoDto? = null,
    val revision: Long? = null,
    val effectiveProfileMode: AgyProfileMode? = null,
    val compactSupported: Boolean = false,
    val canEditAgyHistory: Boolean = false,
    val agyHistoryCheckAvailable: Boolean = false,
    val optionControl: Boolean = true,
    val selected: CliAgentDefaultConfig? = null,
)

@Serializable
private data class CliAgyPreviewDto(
    val conversationId: String,
    val preview: AgyContextPreview,
    val trace: AgyTranscriptTrace,
    val limited: Boolean,
)

private fun AcpRuntimeInfo.toDto(): CliRuntimeInfoDto = CliRuntimeInfoDto(
    configOptions = configOptions.map { option ->
        CliConfigOptionDto(
            id = option.id,
            name = option.name,
            category = option.category,
            currentValue = option.currentValue,
            options = option.options.map { CliChoiceDto(it.id, it.name, it.description) },
        )
    },
    models = models.map { CliChoiceDto(it.id, it.name, it.description) },
    currentModelId = effectiveModelId,
    modes = modes.map { CliChoiceDto(it.id, it.name, it.description) },
    currentModeId = configOptions.firstOrNull { it.category == "mode" }?.currentValue?.takeIf { it.isNotBlank() } ?: currentModeId,
    commands = commands.map { CliCommandDto(it.name, it.description, it.inputHint) },
    commandsReady = commandsReady,
    usedTokens = usedTokens,
    contextTokens = contextTokens,
    title = title,
)

@Serializable
private data class QueueEditFinishRequest(
    val parts: List<UIMessagePart>? = null,
    val editToken: String? = null,
)

@Serializable
private data class BeginEditQueueResponse(
    val messages: List<QueuedMessageDto>,
    val paused: Boolean,
    val acquiredEditToken: String? = null,
)
