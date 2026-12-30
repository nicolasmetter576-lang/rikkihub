package me.rerere.rikkihub.web.routes

import android.net.Uri
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Modality
import me.rerere.ai.ui.SubagentMetadata
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.data.ai.tools.SpecialistApprovals
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardPlayerView
import me.rerere.rikkihub.data.board.CompanionActivity
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.workContact
import me.rerere.rikkihub.data.board.CompanionMaterials
import me.rerere.rikkihub.data.board.CompanionReport
import me.rerere.rikkihub.data.board.CompanionReport.ReferenceResult
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.isSynchronousCompanionRequest
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.ui.pages.chat.prepareMaterial
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.resolveSafeLocalFile
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.CompressOrigin
import me.rerere.rikkihub.service.CompressRejectedException
import me.rerere.rikkihub.service.CompressRequest
import me.rerere.rikkihub.service.CompressStatus
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.ForbiddenException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.respondManagedWebFile
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.SequenceInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Enumeration
import kotlin.uuid.Uuid

@Serializable
private data class UploadBlock(val id: String, val bytes: Long, val sha256: String)

@Serializable
private data class UploadContents(val text: List<UploadBlock>, val images: List<List<UploadBlock>>)

@Serializable
private data class UploadStatus(val received: Boolean, val blocks: List<UploadBlock>)

/** Unpublished blocks live outside chat uploads, the workspace, and the backup. */
private class MaterialTransfer(files: FilesManager, source: CompanionRoute, operation: Uuid) {
    val directory = files.pendingMaterials.resolve(source.key).resolve(source.identity).resolve(operation.toString())

    fun existing(): List<UploadBlock> = directory.listFiles().orEmpty().mapNotNull { file ->
        val id = file.name.substringBefore('.')
        if (Uuid.parseOrNull(id) == null || !file.isFile) return@mapNotNull null
        val digest = file.name.substringAfter('.')
        UploadBlock(id, file.length(), digest)
    }

    fun store(id: Uuid, input: InputStream): UploadBlock {
        val checksum = MessageDigest.getInstance("SHA-256")
        directory.mkdirs()
        val temp = File.createTempFile("part-", ".tmp", directory)
        try {
            val size = DigestOutputStream(temp.outputStream(), checksum).use { input.copyTo(it) }
            if (size == 0L) throw BadRequestException("Empty transfer block")
            val digest = checksum.digest().toHexString()
            Files.move(temp.toPath(), directory.resolve("$id.$digest").toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return UploadBlock(id.toString(), size, digest)
        } finally {
            temp.delete()
        }
    }

    fun open(blocks: List<UploadBlock>) = SequenceInputStream(object : Enumeration<InputStream> {
        private val stream = blocks.iterator()

        override fun hasMoreElements() = stream.hasNext()

        override fun nextElement(): InputStream {
            val part = stream.next()
            val id = part.id.toUuid()
            if (!part.sha256.matches(Regex("[0-9a-f]{64}"))) throw BadRequestException("Invalid transfer digest")
            val file = directory.resolve("$id.${part.sha256}")
            if (!file.isFile) throw ConflictException("Missing transfer block")
            val checksum = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    checksum.update(buffer, 0, count)
                }
            }
            if (file.length() != part.bytes || checksum.digest().toHexString() != part.sha256) {
                file.delete()
                throw ConflictException("Transfer block changed")
            }
            return file.inputStream()
        }
    })
}

@Serializable
private data class CompanionAction(
    val identity: String,
    val action: String,
    val text: String = "",
    val upload: UploadContents? = null,
    val imageIds: List<Long> = emptyList(),
    val documentIds: List<Long> = emptyList(),
    val branch: String? = null,
    val itemId: String? = null,
    val revision: String? = null,
    val boardName: String? = null,
    val followBoard: Boolean = false,
    val selected: Set<Int>? = null,
    val startedAt: Long? = null,
    val anchor: String? = null,
    val taskId: String? = null,
    val synchronous: Boolean? = null,
    val seq: Long? = null,
    val operationId: String? = null,
    val allowMultiple: Boolean = false,
)

@Serializable
private data class PreviewRequest(
    val key: String,
    val versions: Map<String, Long>,
    val includeUnselected: Boolean = false,
)

@Serializable
private data class WebSpecialistPreview(
    val key: String,
    val available: List<String>,
    val roleTools: Map<String, List<String>>,
    val count: Int,
    val unavailable: Map<String, String>,
    val problems: Map<String, String>,
    val tools: List<String>,
    val model: String?,
    val defaultModel: String?,
)

@Serializable
private data class SpecialistReviewSummary(
    val id: String,
    val name: String,
    val global: Boolean,
    val operation: String,
    val creating: Boolean,
    val path: String,
    val taskId: String?,
)

@Serializable
private data class SpecialistReviewDecision(val identity: String, val allow: Boolean)

@Serializable
private data class WebCompanionActivity(
    val state: CompanionActivity,
    val waiting: Boolean,
    val elapsedMs: Long,
)

@Serializable
private data class WebCompanion(
    val identity: String,
    val draftOwner: String,
    val branch: String,
    val workspaceId: String?,
    val workspaceRoot: String,
    val mode: CollaborationMode,
    val automatic: Boolean,
    val specialist: String?,
    val model: String?,
    val acceptsImages: Boolean,
    val canCompress: Boolean,
    val agy: Boolean,
    val compactControl: Boolean,
    val compression: CompressStateDto?,
    val running: Boolean,
    val activity: WebCompanionActivity?,
    val approvals: List<SpecialistReviewSummary>,
    val compressing: Boolean,
    val problem: String?,
    val warning: String?,
    val board: WebCompanionBoard?,
    val messages: List<WebCompanionMessage>,
    val hasOlder: Boolean,
    val checkpoints: List<Long>,
    val inbox: List<WebCompanionItem>,
    val reports: List<WebCompanionReport>,
)

@Serializable
private data class WebCompanionBoard(
    val name: String,
    val locked: Boolean,
    val panels: List<String>,
    val lastResult: String?,
)

@Serializable
private data class WebCompanionMessage(
    val seq: Long,
    val id: String,
    val kind: String,
    val status: String?,
    val source: String?,
    val name: String?,
    val toolCount: Int,
    val text: String,
    val hasFullText: Boolean,
    val turnSeq: Long? = null,
    val continued: Boolean = false,
    val images: Int,
    val createdAt: Long,
    val tasks: List<WebCompanionTask>,
    val contacts: List<WebContact>,
)

@Serializable
private data class WebContact(
    val position: Int, val action: String, val text: String?, val event: String?, val error: String?,
)

@Serializable
private data class WebContactDetail(val input: String, val output: String)

@Serializable
private data class WebCompanionTask(
    val name: String,
    val status: String?,
    val summary: String?,
    val runId: String?,
)

@Serializable
private data class WebCompanionItem(
    val id: String,
    val text: String,
    val hasFullText: Boolean,
    val source: String,
    val images: Int,
    val paused: Boolean,
    val revision: String,
    val canRetry: Boolean,
    val materialBudget: CompanionRoute.MaterialBudget?,
    val blocking: Boolean,
    val blockedBy: String?,
)

@Serializable
private data class WebCompanionReport(
    val id: String,
    val mode: CollaborationMode,
    val specialist: String?,
    val anchor: String,
    val current: Boolean,
    val canReference: Boolean,
    val findings: List<WebCompanionFinding>,
    val autoReference: CompanionReport.AutoReference?,
)

@Serializable
private data class WebCompanionFinding(
    val severity: CompanionReport.Severity,
    val summary: String,
    val detail: String,
    val specialist: String?,
    val runId: String?,
    val runStatus: String?,
)

private fun String?.specialistId(): String? {
    val value = this?.substringAfterLast('/')?.removeSuffix(".json") ?: return null
    return runCatching { Uuid.parse(value).toString() }.getOrNull()
}

private fun String.messageOrNull(): UIMessage? =
    runCatching { JsonInstant.decodeFromString(UIMessage.serializer(), this) }.getOrNull()

internal fun Route.companionRoutes(
    chat: ChatService,
    conversations: ConversationRepository,
    files: FilesManager,
    workspaces: WorkspaceRepository? = null,
) {
    val engine = chat.boardSteward ?: return

    subagentRoutes(chat, conversations)

    fun SpecialistApprovals.Request.appliesTo(source: CompanionRoute): Boolean {
        if (conversationId != source.key) return false
        if (operation.startsWith("workspace:")) return !global && source.conversation.effectiveWorkspaceIds(source.settings).isNotEmpty()
        if (operation.startsWith("mcp:")) return !global && source.assistant.mcpServers.any {
            it.toString() == operation.substringAfter(':')
        }
        return if (operation == "dispatch") {
            !global && chat.specialistApprovals.canReviewDispatch(id, source)
        } else {
            source.assistant.enableMemory && global == source.assistant.useGlobalMemory
        }
    }

    suspend fun owner(id: Uuid): CompanionRoute {
        val conversation = chat.getConversationIfLoaded(id)
            ?: conversations.getConversationById(id, seedBaseline = false)
            ?: throw NotFoundException("Conversation not found")
        return engine.route(conversation) ?: throw ForbiddenException("Collaboration unavailable")
    }

    fun progress(source: CompanionRoute): WebCompanionActivity? {
        val live = engine.activity.value[source.key]
        val chatId = source.conversation.id
        val reply = source.conversation.currentMessages.lastOrNull()?.takeIf { chat.isGenerating(chatId, it.id) }
        val owner = live?.ownerReplyId
        val question = reply?.getTools()?.firstOrNull { it.isSynchronousCompanionRequest() }
        val state = when {
            live?.taskId != null -> live.copy(anchor = owner ?: live.anchor)
            live?.background == true -> live
            live?.synchronous == true -> {
                if (owner != null && owner != reply?.id?.toString()) return null
                live.copy(anchor = owner ?: reply?.id?.toString())
            }
            question != null -> CompanionActivity(
                anchor = reply.id.toString(), mode = source.mode, name = source.specialist?.name, synchronous = true,
                startedAt = question.startedAt?.toEpochMilliseconds()
                    ?: reply.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds(),
            )
            else -> live ?: return null
        }
        val waiting = question != null && live?.synchronous != true && !state.background
        val start = if (owner != null) state.startedAt else question?.startedAt?.toEpochMilliseconds() ?: state.startedAt
        return WebCompanionActivity(state, waiting, (System.currentTimeMillis() - start).coerceAtLeast(0))
    }

    route("/conversations/{id}/companion") {
        get("/incoming/{operation}") {
            val id = call.parameters["id"].toUuid()
            val source = owner(id)
            if (call.request.headers["X-Recipient"] != source.identity) throw ConflictException("Recipient changed")
            val operation = call.parameters["operation"].toUuid()
            val received = engine.receivedSubmission(id, operation.toString())
            val transfer = MaterialTransfer(files, source, operation)
            val blocks = withContext(Dispatchers.IO) {
                if (received) {
                    transfer.directory.deleteRecursively()
                    emptyList()
                } else transfer.existing()
            }
            call.respond(UploadStatus(received, blocks))
        }

        put("/incoming/{operation}/{part}") {
            val source = owner(call.parameters["id"].toUuid())
            if (call.request.headers["X-Recipient"] != source.identity) throw ConflictException("Recipient changed")
            val transfer = MaterialTransfer(files, source, call.parameters["operation"].toUuid())
            val part = call.parameters["part"].toUuid()
            val channel = call.receiveChannel()
            call.respond(withContext(Dispatchers.IO) { channel.toInputStream().use { transfer.store(part, it) } })
        }

        post("/preview") {
            val id = call.parameters["id"].toUuid()
            val request = try {
                call.receive<PreviewRequest>()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw BadRequestException("Invalid preview request")
            }
            fun checkRoute(route: CompanionRoute) {
                if (!route.assistant.enabled) throw ForbiddenException("Preview unavailable")
                if (request.key != collaborationPreviewKey(route.conversation, route.assistant, route.board, workspaces, route.settings) ||
                    request.versions != route.presets.associate { it.id to it.version }
                ) throw ConflictException("Collaboration settings changed")
            }
            val source = owner(id)
            checkRoute(source)
            val route = if (request.includeUnselected && source.mode != CollaborationMode.FUSION) {
                CompanionRoute(
                    source.conversation.copy(collaborationOverride = source.config.copy(enabledSpecialistIds = null)),
                    source.assistant, source.board, source.presets, source.settings,
                )
            } else source
            val current = route.settings
            val preview = engine.preview(route)
            val fusion = route.mode == CollaborationMode.FUSION
            val selected = route.config.enabledSpecialistIds
            val roles = route.presets.filter { it.builtinKind == null }
            val unavailable = buildMap {
                for (role in roles) {
                    if (fusion) {
                        if (!role.enabled) continue
                        val candidate = route.conversation.copy(collaborationOverride = route.config.copy(fusionSpecialistId = role.id))
                        val backend = engine.resolveBackend(candidate, route.board, current, route.presets)
                        if (backend is CompanionEngine.StewardBackend.Unavailable) {
                            put(role.id, backend.code)
                        }
                    } else if (selected == null || role.id in selected) {
                        if (role.key in preview.unavailable) put(role.id, preview.codes[role.key] ?: "unavailable")
                    }
                }
            }
            val available = roles.filter { role ->
                role.enabled && (selected == null || role.id in selected) && role.id !in unavailable &&
                    role.id in preview.roleTools
            }.map { it.id }
            val problems = preview.unavailable.filterKeys { it in setOf("main", "workspace", "agy", "companion", "*") }
                .mapValues { (key, _) -> preview.codes[key] ?: "unavailable" }
            fun label(backend: CompanionEngine.StewardBackend) = when (backend) {
                is CompanionEngine.StewardBackend.Agy -> backend.modelLabel ?: "Antigravity"
                is CompanionEngine.StewardBackend.Api -> backend.recipientLabel
                is CompanionEngine.StewardBackend.Unavailable -> null
            }
            val model = label(engine.resolveBackend(route))
            val defaultModel = if (route.config.stewardModelId == null) model else {
                val candidate = route.conversation.copy(collaborationOverride = route.config.copy(stewardModelId = null))
                label(engine.resolveBackend(candidate, route.board, current, route.presets))
            }
            checkRoute(owner(id))
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(WebSpecialistPreview(
                key = request.key,
                available = available,
                count = preview.roleTools.size,
                roleTools = preview.roleTools,
                unavailable = unavailable,
                problems = problems,
                tools = preview.tools,
                model = model,
                defaultModel = defaultModel,
            ))
        }

        get {
            val id = call.parameters["id"].toUuid()
            val source = owner(id)
            val key = source.key
            val solo = source.mode == CollaborationMode.SOLO
            val backend = engine.resolveBackend(source)
            val api = (backend as? CompanionEngine.StewardBackend.Api)?.model
            val live = engine.liveReplies.value[key]
            val compact = call.request.queryParameters["summary"] == "true"
            val previews = call.request.queryParameters["previews"] == "true"
            fun preview(text: String) = if (previews) text.take(CompanionRoute.INBOX_PREVIEW_CHARS).dropLastWhile { it.isHighSurrogate() } else text
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 60
            val before = call.request.queryParameters["before"]?.toLongOrNull() ?: Long.MAX_VALUE
            val historical = before != Long.MAX_VALUE
            val page = if (compact) null else engine.historyPage(id, before, limit)
            val history = page?.first.orEmpty()
            val messages = history.takeLast(limit).mapNotNull { row ->
                val running = row.status == CompanionEngine.STATUS_RUNNING
                val message = live?.takeIf { running && it.first == row.seq }?.second ?: row.message.messageOrNull()
                    ?: return@mapNotNull null
                val fullText = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                val excerpt = if (row.kind == CompanionEngine.KIND_USER && !running) preview(fullText) else fullText
                val continued = previews && row.kind == CompanionEngine.KIND_USER && CompanionEngine.continuedRequest(message)
                WebCompanionMessage(
                    seq = row.seq, id = message.id.toString(), kind = row.kind, status = row.status,
                    source = CompanionEngine.requestSource(message),
                    name = CompanionEngine.companionName(message),
                    toolCount = message.parts.count { it is UIMessagePart.Tool && AcpParts.isAcpTool(it) && it.toolName != AcpParts.PLAN_TOOL },
                    text = excerpt, hasFullText = continued || fullText.length != excerpt.length,
                    turnSeq = row.turnSeq.takeIf { previews && row.kind == CompanionEngine.KIND_USER }, continued = continued,
                    images = if (row.kind == CompanionEngine.KIND_USER) message.parts.count { it is UIMessagePart.Image } else 0,
                    createdAt = row.createdAt,
                    contacts = message.getTools().mapIndexedNotNull { index, tool ->
                        val contact = tool.workContact() ?: return@mapIndexedNotNull null
                        WebContact(index, contact.action, contact.text?.take(240), contact.eventId, contact.error?.take(240))
                    },
                    tasks = message.getTools().mapNotNull task@{ tool ->
                        val meta = tool.metadataAs<SubagentMetadata>() ?: return@task null
                        val status = if (!running && meta.status == "running") "interrupted" else meta.status
                        WebCompanionTask(meta.presetName ?: meta.title.orEmpty(), status, meta.summary, meta.logPath.specialistId())
                    },
                )
            }
            val requests = if (historical) emptyList() else engine.observeInbox(source).first()
            val problem = engine.problems.value[key]
            val inbox = requests.map { entry ->
                val item = entry.row
                val long = entry.needsOriginal
                val complete = if (long && !compact && !previews) engine.inboxOriginal(id, item.id) else null
                WebCompanionItem(
                    id = item.id, source = item.source, text = if (compact) "" else complete ?: preview(item.text),
                    hasFullText = compact || long && complete == null,
                    images = item.images?.let { runCatching { JsonInstant.decodeFromString<List<String>>(it).size }.getOrNull() } ?: 0,
                    paused = !entry.ready || entry.blocking || (entry.blockedBy == null && problem != null),
                    revision = entry.revision, canRetry = entry.canRetry, materialBudget = entry.budget,
                    blocking = entry.blocking, blockedBy = entry.blockedBy,
                )
            }
            val reports = if (historical) emptyList() else engine.reports(id)
            val anchors = if (reports.isEmpty()) emptySet() else source.conversation.currentMessages.mapTo(hashSetOf()) { it.id.toString() }
            val anchored = reports.asReversed().filter { it.anchor in anchors }
            val accepted = if (solo || !source.config.mainAware) emptySet()
                else source.acceptedDestinations(anchored.mapTo(hashSetOf()) { it.target })
            val visibleReports = anchored.map { report ->
                val matches = report.target in accepted
                WebCompanionReport(
                    report.id, report.mode, report.specialistName, report.anchor,
                    matches && source.path.lastOrNull()?.id == report.anchor && source.pathFingerprint == report.branch,
                    matches,
                    report.findings.map { finding ->
                        WebCompanionFinding(
                            finding.severity, finding.summary, finding.detail, finding.specialist,
                            finding.logPath.specialistId(), finding.runStatus,
                        )
                    },
                    report.autoReference,
                )
            }
            val board = source.board?.let { bound ->
                val view = if (compact || before != Long.MAX_VALUE) null else chat.boardRepository.observeView(
                    key, source.assistant.id.toString(), flowOf(source.conversation.currentMessages.map { it.id.toString() }),
                ).first()?.takeIf { it.board.id == bound.id }
                val panels = view?.let { BoardPlayerView(it.snapshot, it.blobs).snapshot.panels }.orEmpty()
                WebCompanionBoard(
                    bound.name, bound.locked, panels.map { it.title }.filter(String::isNotBlank),
                    if (solo) engine.soloResults.value[key] else null,
                )
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val activity = progress(source)
            val approvals = if (before != Long.MAX_VALUE) emptyList() else
                chat.specialistApprovals.pending.value.mapNotNull { request ->
                    if (!request.appliesTo(source)) return@mapNotNull null
                    SpecialistReviewSummary(request.id, request.name, request.global, request.operation,
                        request.operation == "memory_write" && request.before == null, request.path, request.taskId)
                }
            val compression = engine.compressStates.value[key]
            val runningCompression = compression?.takeIf {
                it.status == CompressStatus.RUNNING || it.status == CompressStatus.AWAITING_REVIEW
            }
            val workspace = me.rerere.rikkihub.data.workspace.workspaceImageContext(
                source.conversation.effectivePrimaryWorkspaceId(source.settings)?.toString(),
                source.conversation.workspaceCwd,
                source.conversation.workspaceCwdScoped,
            )
            call.respond(WebCompanion(
                workspaceId = workspace?.workspaceId, workspaceRoot = workspace?.filesScope.orEmpty(),
                draftOwner = "${source.key}/${source.conversation.generation}/${source.assistant.id}/${source.mode}/${source.specialistId}",
                branch = source.pathFingerprint,
                identity = source.identity, mode = source.mode, automatic = source.automatic, specialist = source.specialist?.name,
                model = (backend as? CompanionEngine.StewardBackend.Api)?.recipientLabel
                    ?: (backend as? CompanionEngine.StewardBackend.Agy)?.let { it.modelLabel ?: "Antigravity" },
                acceptsImages = backend is CompanionEngine.StewardBackend.Agy || api?.inputModalities?.contains(Modality.IMAGE) == true,
                canCompress = api != null || backend is CompanionEngine.StewardBackend.Agy,
                agy = backend is CompanionEngine.StewardBackend.Agy,
                compactControl = true,
                compression = runningCompression?.takeIf { !compact }?.toDto(id),
                running = activity != null || key in engine.running.value, activity = activity,
                approvals = approvals,
                compressing = runningCompression != null,
                problem = problem ?: if (solo) null else (backend as? CompanionEngine.StewardBackend.Unavailable)?.reason,
                warning = engine.modelWarnings.value[key], board = board,
                messages = messages, hasOlder = history.size > limit, checkpoints = page?.second.orEmpty(),
                inbox = inbox, reports = visibleReports,
            ))
        }

        // Request contents stay out of the polling response and are read only when opening the review.
        get("/original/{itemId}") {
            val id = call.parameters["id"].toUuid()
            owner(id)
            val item = call.parameters["itemId"] ?: throw BadRequestException("Missing item")
            val seq = call.request.queryParameters["seq"]?.toLongOrNull()
            val body = if (seq == null) {
                engine.inboxOriginal(id, item)
            } else if (seq in 0 until Long.MAX_VALUE) {
                engine.historyOriginal(id, seq, item)
            } else null
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(buildJsonObject { put("text", body ?: throw NotFoundException("Original unavailable")) })
        }

        get("/approvals/{requestId}") {
            val source = owner(call.parameters["id"].toUuid())
            val request = chat.specialistApprovals.pending.value.singleOrNull {
                it.id == call.parameters["requestId"] && it.appliesTo(source)
            } ?: throw NotFoundException("Request unavailable")
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(request)
        }
        post("/approvals/{requestId}") {
            val id = call.parameters["id"].toUuid()
            val requestId = call.parameters["requestId"] ?: throw BadRequestException("Missing request")
            val decision = call.receive<SpecialistReviewDecision>()
            val source = owner(id)
            if (source.identity != decision.identity || chat.specialistApprovals.pending.value.none {
                    it.id == requestId && it.appliesTo(source)
                } || !chat.specialistApprovals.resolve(source.key, requestId, decision.allow)
            ) {
                throw ConflictException("Request unavailable")
            }
            call.respond(mapOf("status" to "ok"))
        }

        get("/contacts/{seq}/{index}") {
            val id = call.parameters["id"].toUuid()
            owner(id)
            val seq = call.parameters["seq"]?.toLongOrNull()?.takeIf { it in 0 until Long.MAX_VALUE }
                ?: throw BadRequestException("Invalid message")
            val index = call.parameters["index"]?.toIntOrNull() ?: throw BadRequestException("Invalid call")
            val row = engine.historyPage(id, seq + 1, 1).first.lastOrNull { it.seq == seq }
            val tool = row?.message?.messageOrNull()?.getTools()?.getOrNull(index)
                ?.takeIf { it.workContact() != null } ?: throw NotFoundException("Contact not found")
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(WebContactDetail(tool.input, tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }))
        }

        // A row and its image index are the only selectors. A client cannot supply a URL or a disk path.
        get("/images/{seq}/{index}") {
            val id = call.parameters["id"].toUuid()
            val source = owner(id)
            val seq = call.parameters["seq"]?.toLongOrNull() ?: throw BadRequestException("Invalid message")
            val index = call.parameters["index"]?.toIntOrNull() ?: throw BadRequestException("Invalid image")
            if (seq !in 0 until Long.MAX_VALUE || index < 0) {
                throw BadRequestException("Invalid image")
            }
            val image = engine.materialImage(id, seq, index)
                ?: throw NotFoundException("Image unavailable")
            val directory = CompanionMaterials(files.filesDir()).directory(source.key)
            val file = resolveSafeLocalFile(image.url, listOf(directory)) ?: throw NotFoundException("Image unavailable")
            val requestId = file.parentFile?.name
            if (requestId == null || runCatching { Uuid.parse(requestId).toString() }.getOrNull() != requestId ||
                file.parentFile?.parentFile != directory.canonicalFile || file.nameWithoutExtension != index.toString() ||
                directory.canonicalFile.parentFile?.parentFile != files.filesDir().canonicalFile ||
                file.extension.lowercase() !in setOf("png", "jpeg", "jpg", "gif", "webp", "bmp", "avif", "heic", "heif")
            ) throw NotFoundException("Image unavailable")
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondManagedWebFile(file, "image/${file.extension.lowercase()}")
        }

        post {
            val id = call.parameters["id"].toUuid()
            val action = try {
                call.receive<CompanionAction>()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw BadRequestException("Invalid companion request")
            }
            val source = owner(id)
            if (source.identity != action.identity) throw ConflictException("The recipient changed. Refresh and try again.")
            if (action.imageIds.distinct().size != action.imageIds.size ||
                action.imageIds.isNotEmpty() && action.action != "material"
            ) throw BadRequestException("Invalid companion material")

            fun requireRecipient() {
                if (source.mode == CollaborationMode.SOLO) throw ConflictException("No companion in this mode")
            }
            fun itemId() = action.itemId?.takeIf { it.isNotBlank() } ?: throw BadRequestException("Missing item")
            fun accepted(ok: Boolean) {
                if (!ok) throw ConflictException("The request is no longer applicable. Refresh and try again.")
            }
            fun requireResult(result: Result<*>) {
                val error = result.exceptionOrNull()
                if (error is CancellationException) throw error
                if (error is CompressRejectedException) {
                    throw CodedApiException(HttpStatusCode.Conflict, error.code, error.message ?: error.code)
                }
                if (error is IllegalArgumentException) throw BadRequestException("Unsupported input or attachment")
                accepted(result.isSuccess)
            }

            val upload = action.upload
            if (upload != null) {
                requireRecipient()
                if (action.action !in setOf("message", "material") || action.text.isNotEmpty() ||
                    action.action == "message" && upload.images.isNotEmpty() || action.imageIds.isNotEmpty() && upload.images.isNotEmpty()
                ) throw BadRequestException("Invalid transfer")
            }
            when (action.action) {
                "message", "material" -> {
                    requireRecipient()
                    val operation = action.operationId?.toUuid()
                    if (upload != null && operation == null) throw BadRequestException("Missing transfer id")
                    val transfer = if (upload != null) MaterialTransfer(files, source, checkNotNull(operation)) else null
                    if (operation != null && engine.receivedSubmission(id, operation.toString())) {
                        withContext(Dispatchers.IO) { transfer?.directory?.deleteRecursively() }
                        call.respond(HttpStatusCode.OK, buildJsonObject { put("ok", true) })
                        return@post
                    }
                    val images = action.imageIds.map { imageId ->
                        val (entity, file) = files.resolveUploadEntity(imageId)
                            ?: throw BadRequestException("Upload unavailable")
                        if (!entity.mimeType.startsWith("image/")) throw BadRequestException("Only images are supported")
                        UIMessagePart.Image(Uri.fromFile(file).toString())
                    }
                    val documents = action.documentIds.map { documentId ->
                        val (entity, file) = files.resolveUploadEntity(documentId)
                            ?: throw BadRequestException("Upload unavailable")
                        UIMessagePart.Document(Uri.fromFile(file).toString(), entity.displayName, entity.mimeType)
                    }
                    val temporary = mutableListOf<File>()
                    try {
                        val (body, pictures) = if (transfer != null && upload != null) withContext(Dispatchers.IO) {
                            val text = InputStreamReader(transfer.open(upload.text), Charsets.UTF_8.newDecoder()).use { it.readText() }
                            val photos = upload.images.map { blocks ->
                                val file = File.createTempFile("companion-", ".tmp", files.uploadDir().apply { mkdirs() })
                                temporary += file
                                transfer.open(blocks).use { input -> file.outputStream().use { input.copyTo(it) } }
                                UIMessagePart.Image(Uri.fromFile(file).toString())
                            }
                            text to photos
                        } else action.text to emptyList()
                        if (action.action == "message") {
                            accepted(engine.request(id, CompanionEngine.Source.STEWARD_VIEW, body, source.identity, action.branch, action.operationId))
                        } else {
                            val text = if (documents.isEmpty()) body else files.prepareMaterial(documents).textWith("", body)
                            requireResult(engine.submitMaterial(id, text, images + pictures, action.identity, action.operationId, action.branch))
                        }
                        withContext(Dispatchers.IO) { transfer?.directory?.deleteRecursively() }
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) { temporary.forEach { it.delete() } }
                    }
                }
                "stop" -> {
                    val progress = progress(source)
                        ?: throw ConflictException("No current companion task")
                    val current = progress.state
                    if (action.startedAt != null && (current.startedAt != action.startedAt || current.anchor != action.anchor) ||
                        action.taskId != null && action.taskId != current.taskId ||
                        action.synchronous != null && action.synchronous != current.synchronous
                    ) throw ConflictException("The task has changed. Refresh and try again.")
                    if (current.taskId != null) {
                        val work = chat.work ?: throw ConflictException("Task unavailable")
                        val task = work.ledger.get(current.taskId)?.takeIf {
                            it.conversationId == source.key && it.role == "companion" && it.status == WorkStatus.RUNNING
                        } ?: throw ConflictException("Task changed")
                        accepted(work.control(task, Uuid.random().toString(), WorkAction.STOP))
                    } else if (current.synchronous) {
                        accepted(engine.stopQuestion(id, current.startedAt.takeUnless { progress.waiting }))
                    } else {
                        accepted(engine.stopActivity(id, current.startedAt, current.anchor))
                    }
                }
                "retry", "hold", "dismiss" -> {
                    val operation = when (action.action) {
                        "retry" -> CompanionEngine.InboxAction.RETRY
                        "hold" -> CompanionEngine.InboxAction.HOLD
                        else -> CompanionEngine.InboxAction.DISMISS
                    }
                    when (val result = engine.updateInbox(id, itemId(), operation, action.identity, action.revision)) {
                        CompanionEngine.InboxResult.Done -> Unit
                        CompanionEngine.InboxResult.Unavailable -> throw CodedApiException(
                            HttpStatusCode.Conflict, "COMPANION_INBOX_CHANGED", "The inbox item is no longer applicable.",
                        )
                        CompanionEngine.InboxResult.ImagesUnsupported -> throw CodedApiException(
                            HttpStatusCode.Conflict, "COMPANION_INBOX_IMAGES", "The recipient cannot accept images.",
                        )
                        is CompanionEngine.InboxResult.Blocked -> return@post call.respond(HttpStatusCode.Conflict, buildJsonObject {
                            put("code", HttpStatusCode.Conflict.value)
                            put("error", "An earlier item exceeds the model input limit.")
                            put("errorCode", "COMPANION_INBOX_BLOCKED")
                            put("blockedBy", result.by)
                        })
                    }
                }
                "continue" -> {
                    requireRecipient()
                    val seq = action.seq ?: throw BadRequestException("Missing message")
                    accepted(engine.continueLast(id, seq, source.identity))
                }
                "compress" -> {
                    requireRecipient()
                    when (engine.resolveBackend(source)) {
                        is CompanionEngine.StewardBackend.Agy -> {
                            if (action.operationId == null) throw BadRequestException("Missing operation id")
                        }
                        is CompanionEngine.StewardBackend.Api -> Unit
                        is CompanionEngine.StewardBackend.Unavailable -> throw ConflictException("Companion model is unavailable")
                    }
                    val review = action.operationId != null && source.usesAgy && source.settings.compression.reviewBeforeApply
                    val result = engine.compress(
                        id, CompressRequest(review = review), expectedIdentity = source.identity,
                        operationId = action.operationId?.toUuid()?.toString() ?: Uuid.random().toString(),
                        allowMultiple = action.allowMultiple, origin = CompressOrigin.WEB,
                    )
                    if (result.exceptionOrNull() is CancellationException) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        throw CodedApiException(HttpStatusCode.Conflict, "CLI_COMPACT_CANCELLED", "Compression cancelled")
                    }
                    requireResult(result)
                }
                "reviewCompression" -> {
                    requireRecipient()
                    val operationId = action.operationId?.toUuid()?.toString() ?: throw BadRequestException("Missing operation id")
                    val startedAt = action.startedAt ?: throw BadRequestException("Missing start time")
                    if (action.text.isBlank()) throw BadRequestException("Empty summary")
                    accepted(engine.reviewCompression(id, startedAt, action.text, operationId))
                }
                "cancelCompression" -> {
                    requireRecipient()
                    val operationId = action.operationId?.toUuid()?.toString() ?: throw BadRequestException("Missing operation id")
                    accepted(engine.cancelCompression(id, operationId))
                }
                "clear" -> {
                    requireRecipient()
                    requireResult(engine.clearContext(id))
                }
                "revoke" -> {
                    requireRecipient()
                    requireResult(engine.revokeCheckpoints(id, itemId().toUuid(), cascadeLater = false))
                }
                "revise", "reference", "ignore" -> {
                    val report = engine.findReport(id, itemId()) ?: throw NotFoundException("Report unavailable")
                    val selected = action.selected
                    if (selected != null && (selected.isEmpty() || selected.any { it !in report.findings.indices })) {
                        throw BadRequestException("Select valid findings")
                    }
                    when (action.action) {
                        "ignore" -> engine.dismissReport(id, report.id)
                        "reference" -> when (engine.referenceReport(id, report.id, selected)) {
                            ReferenceResult.QUEUED -> Unit
                            ReferenceResult.UNAVAILABLE -> throw ConflictException("The report is no longer applicable.")
                            ReferenceResult.TOO_LONG -> throw CodedApiException(
                                HttpStatusCode.Conflict, "COMPANION_REFERENCE_TOO_LONG", "A selected finding exceeds the letter limit.",
                            )
                            ReferenceResult.FULL -> throw CodedApiException(
                                HttpStatusCode.Conflict, "COMPANION_REFERENCE_FULL", "There is not enough room for the selected findings.",
                            )
                        }
                        "revise" -> {
                            accepted(source.acceptsDestination(report.target) && report.isCurrent(source.conversation))
                            accepted(chat.reviseFromReport(id, report.id, selected))
                        }
                    }
                }
                "board" -> {
                    accepted(source.board?.locked == false)
                    accepted(engine.request(id, CompanionEngine.Source.BUTTON, action.text, source.identity))
                }
                "createBoard" -> {
                    val name = action.boardName?.trim().orEmpty()
                    if (name.isBlank() || name.length > 80 || action.text.isBlank()) throw BadRequestException("Invalid board request")
                    accepted(source.board == null)
                    accepted(!action.followBoard || source.automatic)
                    // Older web clients explicitly show Solo when creating the first board.
                    val pinSolo = source.automatic && !action.followBoard
                    if (pinSolo) {
                        chat.updateConversationCollaboration(id, source.config, source.conversation)
                    } else {
                        chat.materializeConversation(id)
                    }
                    var created: String? = null
                    engine.changeConfiguration(id) {
                        val current = owner(id)
                        accepted(current.board == null && current.mode == source.mode && current.assistant.id == source.assistant.id &&
                            if (pinSolo) current.conversation.collaborationOverride == source.config else current.identity == source.identity)
                        created = chat.boardRepository.createBoard(name, BoardKind.CONVERSATION, source.key).id
                    }
                    val linked = owner(id)
                    accepted(linked.board?.id == created && linked.assistant.id == source.assistant.id &&
                        if (action.followBoard) linked.legacyBoard else linked.mode == source.mode)
                    accepted(engine.request(id, CompanionEngine.Source.BUTTON, action.text, linked.identity))
                }
                else -> throw BadRequestException("Unknown companion action")
            }
            call.respond(mapOf("status" to "ok"))
        }
    }
}
