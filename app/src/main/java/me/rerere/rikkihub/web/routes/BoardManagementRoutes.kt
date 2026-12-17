package me.rerere.rikkihub.web.routes

import android.content.Context
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.data.ai.tools.isToolCapableChatModel
import me.rerere.rikkihub.data.board.BoardApplyTarget
import me.rerere.rikkihub.data.board.BoardAssetOrigin
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPackException
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPresetCatalog
import me.rerere.rikkihub.data.board.BoardPresetCompiler
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardPreviewSample
import me.rerere.rikkihub.data.board.BoardPreviewSamples
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.board.BoardSnapshot
import me.rerere.rikkihub.data.board.BoardSnapshotCaptureRequest
import me.rerere.rikkihub.data.board.BoardSnapshotRenderer
import me.rerere.rikkihub.data.board.BoardTemplate
import me.rerere.rikkihub.data.board.BoardTemplates
import me.rerere.rikkihub.data.board.BoardThemeMode
import me.rerere.rikkihub.data.board.BoardWorker
import me.rerere.rikkihub.data.board.SafeApplyPlan
import me.rerere.rikkihub.data.board.apply
import me.rerere.rikkihub.data.board.boardContentHash
import me.rerere.rikkihub.data.board.listAvailableBoardImageGenModels
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.ForbiddenException
import java.util.Locale
import kotlin.uuid.Uuid

class WebBoardServices(
    val context: Context,
    val templates: BoardTemplates,
    val registry: BoardPresetRegistry,
    val codec: BoardPackCodec,
    val renderer: BoardSnapshotRenderer,
    val worker: BoardWorker,
) {
    internal val libraryWrites = Mutex()
}

@Serializable
private data class LibraryItem(
    val kind: String,
    val id: String,
    val name: String,
    val version: String,
    val description: String = "",
    val user: Boolean = false,
    val script: Boolean = false,
    val params: JsonObject = JsonObject(emptyMap()),
    val uses: Int = 0,
)

@Serializable
private data class LibraryRequest(
    val source: WebBoardStamp,
    val action: String = "",
    val kind: String = "",
    val id: String = "",
    val version: String = "",
    val name: String = "",
    val lang: String = "",
    val params: JsonObject = JsonObject(emptyMap()),
    val original: JsonObject = JsonObject(emptyMap()),
    val patch: JsonObject = JsonObject(emptyMap()),
    val dark: Boolean = false,
    val draft: NewChatDraft? = null,
)

@Serializable
private data class NewChatDraft(
    val expectedAssistantId: String,
    val folderId: String? = null,
    val initialTitle: String? = null,
    val modeInjectionIds: List<String>? = null,
    val lorebookIds: List<String>? = null,
    val diceIds: List<String>? = null,
)

@Serializable
private data class MaintenanceModel(val id: String, val name: String, val tools: Boolean)

@Serializable
private data class ImageModel(val providerId: String, val modelId: String, val name: String)

@Serializable
private data class ManagementInfo(
    val source: WebBoardStamp,
    val config: JsonObject?,
    val items: List<LibraryItem>,
    val models: List<MaintenanceModel>,
    val imageModels: List<ImageModel>,
)

private fun Settings.maintenanceModels() = providers.filter { it.enabled }.flatMap { provider ->
    provider.models.filter { it.type == ModelType.CHAT && it.modelId.isNotBlank() }.map { model ->
        MaintenanceModel(
            model.id.toString(), provider.name + " · " + model.displayName.ifBlank { model.modelId },
            isToolCapableChatModel(model),
        )
    }
}

private fun BoardView.configuration() = buildJsonObject {
    put("name", board.name)
    put("locked", board.locked)
    put("persistent", board.kind == BoardKind.PERSISTENT.name)
    put("inherited", inherited)
    for ((key, value) in JsonInstant.encodeToJsonElement(settings).jsonObject) {
        put(key, if (key == "instructions" && !settings.revealHidden) JsonNull else value)
    }
}

private suspend fun WebBoardAccess.configure(source: WebBoardSource, request: LibraryRequest, app: Settings) {
    val view = source.requireBoard()
    val patch = request.patch
    val current = view.configuration()
    if (patch.isEmpty() || patch.keys.any { it !in current || it == "inherited" || it == "templateId" }) {
        throw BadRequestException("Invalid board setting")
    }
    for (key in patch.keys) {
        val old = request.original[key]
        if (old != current[key] && !(key == "backgroundOpacity" &&
                (old as? JsonPrimitive)?.floatOrNull == view.settings.backgroundOpacity)
        ) sourceChangedConflict()
    }
    if ("instructions" in patch && !view.settings.revealHidden) throw ForbiddenException("Switch to GM view first")
    val name = if ("name" in patch) {
        (patch["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw BadRequestException("Board name is required")
    } else null
    val locked = if ("locked" in patch) {
        (patch["locked"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: throw BadRequestException("Invalid board lock")
    } else null
    if ("persistent" in patch && patch["persistent"] != JsonPrimitive(true)) {
        throw BadRequestException("A saved board must stay in the library")
    }
    val settings = JsonInstant.encodeToJsonElement(view.settings).jsonObject
    val changes = patch.filterKeys { it in settings }
    val next = JsonInstant.decodeFromJsonElement<BoardSettings>(JsonObject(settings + changes))
    if (("dockMaxHeightDp" in patch && next.dockMaxHeightDp !in 26..220) ||
        ("dockMaxLines" in patch && next.dockMaxLines !in 0..3) ||
        ("backgroundOpacity" in patch && next.backgroundOpacity !in 0.05f..1f)
    ) throw BadRequestException("Invalid board display settings")
    if ("writerModelId" in patch || "stewardModelId" in patch) {
        val models = app.maintenanceModels()
        if ("writerModelId" in patch && next.writerModelId != null && models.none { it.id == next.writerModelId } ||
            "stewardModelId" in patch && next.stewardModelId != null && models.none { it.id == next.stewardModelId && it.tools }
        ) throw BadRequestException("Select an available board model")
    }
    if ("imageGenModelId" in patch || "imageGenProviderId" in patch) {
        if ("imageGenModelId" !in patch || "imageGenProviderId" !in patch ||
            (next.imageGenModelId != null || next.imageGenProviderId != null) && listAvailableBoardImageGenModels(app).none {
                it.providerId == next.imageGenProviderId && it.modelId == next.imageGenModelId
            }
        ) throw BadRequestException("Select an available image model")
    }
    val saved = repository.configureBoard(view.board.id, name, locked, "persistent" in patch) { latest ->
        val fresh = checked(source.conversation.id, request.source).requireBoard()
        val now = fresh.configuration()
        if (patch.keys.any { now[it] != current[it] } || fresh.inherited != view.inherited) sourceChangedConflict()
        if (latest == view.settings) next else {
            val latestValues = JsonInstant.encodeToJsonElement(latest).jsonObject
            JsonInstant.decodeFromJsonElement<BoardSettings>(JsonObject(latestValues + changes))
        }
    }
    if (!saved) sourceChangedConflict()
}

private fun BoardEntity.version() = boardContentHash(listOf(
    id, updatedAt, name, headRevisionId, settings, layout, locked,
).joinToString("\u0000"))

private fun BoardTemplate.version(revision: Int) = boardContentHash(listOf(
    id, revision, name, description, guide, ops,
).joinToString("\u0000"))

private suspend fun WebBoardServices.library(repository: BoardRepository, locale: Locale): List<LibraryItem> {
    val catalog = registry.ensureLoaded()
    val result = mutableListOf<LibraryItem>()
    for (board in repository.observePersistentBoards().first()) {
        result += LibraryItem(
            "board", board.id, board.name, board.version(),
            user = true, uses = repository.boardBindings(board.id).size,
        )
    }
    val revision = templates.revision.value
    val startingBoards = templates.list(locale)
    val usage = if (startingBoards.any { it.id.startsWith(BoardTemplates.USER_PREFIX) }) {
        repository.templateUsage()
    } else emptyMap()
    for (template in startingBoards) {
        val user = template.id.startsWith(BoardTemplates.USER_PREFIX)
        result += LibraryItem(
            "template", template.id, template.name, template.version(revision), template.description, user,
            script = template.ops.any { it is BoardOp.PanelAdd && it.type == BoardPanelType.FREE },
            uses = usage[template.id].orEmpty().size,
        )
    }
    val version = catalog.revision.toString()
    for ((id, item) in catalog.presets) {
        val spec = item.spec
        val label = BoardPresetCatalog.localize(spec.name, spec.description, spec.tags, spec.i18n, locale)
        val defaults = BoardPresetCompiler.localize(spec, locale).params.mapNotNull { (key, param) ->
            param.default?.let { key to it }
        }.toMap()
        val required = BoardPreviewSamples.synthesizeSampleParams(spec, locale).filterKeys { spec.params[it]?.required == true }
        result += LibraryItem(
            "preset", id, label.name, version, label.description, item.origin == BoardAssetOrigin.USER,
            item.containsCustomScript, JsonObject(defaults + required),
        )
    }
    for ((id, item) in catalog.blueprints) {
        val spec = if (locale.language == "zh") item.chineseSpec ?: item.spec else item.spec
        val label = BoardPresetCatalog.localize(spec.name, spec.description, spec.tags, spec.i18n, locale)
        result += LibraryItem(
            "blueprint", id, label.name, version, label.description, item.origin == BoardAssetOrigin.USER,
            item.containsCustomScript,
        )
    }
    for ((id, item) in catalog.skins) {
        val spec = item.spec
        val label = BoardPresetCatalog.localize(spec.name, spec.description, spec.tags, spec.i18n, locale)
        result += LibraryItem("skin", id, label.name, version, label.description, item.origin == BoardAssetOrigin.USER)
    }
    for ((id, item) in catalog.iconPacks) {
        val spec = item.spec
        val label = BoardPresetCatalog.localize(spec.name, spec.description, emptyList(), spec.i18n, locale)
        result += LibraryItem("icon-pack", id, label.name, version, label.description, item.origin == BoardAssetOrigin.USER)
    }
    return result
}

private suspend fun BoardRepository.selectedBoard(request: LibraryRequest): BoardEntity =
    getBoard(request.id)?.takeIf { it.kind == BoardKind.PERSISTENT.name && it.version() == request.version }
        ?: sourceChangedConflict()

private suspend fun BoardTemplates.selected(request: LibraryRequest, locale: Locale): BoardTemplate {
    val atRevision = revision.value
    return list(locale).firstOrNull { it.id == request.id && it.version(atRevision) == request.version }
        ?: sourceChangedConflict()
}

private fun BoardPresetCatalog.target(request: LibraryRequest, locale: Locale): BoardApplyTarget {
    if (request.version != revision.toString()) sourceChangedConflict()
    return when (request.kind) {
        "preset" -> presets[request.id]?.let { BoardApplyTarget.Preset(it.spec, request.params) }
        "skin" -> skins[request.id]?.let { BoardApplyTarget.Skin(it.spec) }
        "blueprint" -> blueprints[request.id]?.let {
            BoardApplyTarget.Blueprint(if (locale.language == "zh") it.chineseSpec ?: it.spec else it.spec)
        }
        else -> null
    } ?: throw BadRequestException("Choose an available preset, blueprint or skin")
}

private suspend fun WebBoardServices.destination(
    repository: BoardRepository,
    request: LibraryRequest,
    locale: Locale,
): BoardRepository.Destination {
    val name = request.name.trim()
    return when (request.kind) {
        "board" -> BoardRepository.Destination.Existing(repository.selectedBoard(request))
        "blank" -> BoardRepository.Destination.New(
            name.ifEmpty { if (locale.language == "zh") "看板" else "Board" }, BoardSettings(), SafeApplyPlan(emptyList()),
        )
        "template" -> {
            val template = templates.selected(request, locale)
            BoardRepository.Destination.New(
                name.ifEmpty { template.name }, BoardSettings(templateId = template.id),
                SafeApplyPlan(template.ops, template.assets()),
            )
        }
        else -> {
            val target = registry.ensureLoaded().target(request, locale)
            val title = when (target) {
                is BoardApplyTarget.Blueprint -> target.spec.name
                is BoardApplyTarget.Preset -> target.spec.name
                is BoardApplyTarget.Skin -> target.spec.name
            }
            BoardRepository.Destination.New(
                name.ifEmpty { title },
                BoardSettings(instructions = (target as? BoardApplyTarget.Blueprint)?.spec?.guide.orEmpty()),
                BoardPreviewSamples.buildNewBoardPlan(target, registry.registeredModuleIds, locale),
            )
        }
    }
}

private suspend fun WebBoardServices.preview(
    repository: BoardRepository,
    request: LibraryRequest,
    locale: Locale,
): ByteArray {
    val catalog = registry.ensureLoaded()
    var boardId = BoardPreviewSamples.PREVIEW_BOARD_ID
    val sample = when (request.kind) {
        "board" -> {
            val board = repository.selectedBoard(request)
            boardId = board.id
            val snapshot = board.headRevisionId?.let { repository.getRevision(it) }?.toSnapshot() ?: BoardSnapshot()
            BoardPreviewSample(snapshot, repository.loadBlobs(board.id, snapshot.panels))
        }
        "template" -> {
            val template = templates.selected(request, locale)
            val edit = BoardSnapshot().apply(template.ops) { error("Missing template content") }
            BoardPreviewSample(edit.snapshot, edit.newBlobs, template.assets())
        }
        "icon-pack" -> {
            if (request.version != catalog.revision.toString()) sourceChangedConflict()
            val pack = catalog.iconPacks[request.id] ?: sourceChangedConflict()
            BoardPreviewSamples.forIconPack(pack.spec, locale)
        }
        else -> when (val target = catalog.target(request, locale)) {
            is BoardApplyTarget.Skin -> BoardPreviewSamples.forSkin(target.spec, locale)
            is BoardApplyTarget.Blueprint -> BoardPreviewSamples.forBlueprint(target.spec, locale)
            is BoardApplyTarget.Preset -> BoardPreviewSamples.forPreset(target.spec, registry.registeredModuleIds, locale)
        }
    }
    sample.error?.let { throw BadRequestException(it) }
    if (sample.snapshot.panels.isEmpty()) throw BadRequestException("No panels to preview")
    return renderer.renderDraftThumbnail(
        BoardSnapshotCaptureRequest(
            boardId = boardId, snapshot = sample.snapshot, blobs = sample.blobs, stagedAssets = sample.assets,
            mode = sample.defaultMode, themeMode = if (request.dark) BoardThemeMode.DARK else BoardThemeMode.LIGHT,
        ),
    )?.jpegBytes ?: throw BadRequestException("Could not render this preview")
}

internal suspend inline fun <T> boardLibraryOperation(action: () -> T): T {
    try {
        return action()
    } catch (_: BoardRepository.SourceChanged) {
        sourceChangedConflict()
    } catch (_: BoardRepository.AssetConflict) {
        throw ConflictException("Image name already in use. Create a separate board instead.")
    } catch (e: BoardPackException) {
        throw BadRequestException(e.message ?: "Invalid board pack")
    } catch (e: BoardOpException) {
        throw BadRequestException(e.message ?: "Invalid board content")
    } catch (_: SerializationException) {
        throw BadRequestException("Invalid board settings")
    }
}

internal suspend fun BoardTemplates.combinedGuide(view: BoardView, locale: Locale): String {
    val template = view.settings.templateId?.let { id -> list(locale).firstOrNull { it.id == id } }
    return listOfNotNull(template?.guide, view.settings.instructions).filter { it.isNotBlank() }.joinToString("\n\n")
}

private suspend fun WebBoardServices.remove(
    repository: BoardRepository,
    request: LibraryRequest,
    locale: Locale,
) {
    when (request.kind) {
        "board" -> {
            val board = repository.selectedBoard(request)
            val bindings = repository.boardBindings(board.id)
            if (board.id == request.source.boardId || bindings.isNotEmpty()) {
                throw ConflictException("This board is still in use")
            }
            if (!repository.deleteIfUnchanged(board, bindings)) sourceChangedConflict()
        }
        "template" -> {
            val template = templates.selected(request, locale)
            if (!template.id.startsWith(BoardTemplates.USER_PREFIX)) throw ForbiddenException("Built-in template")
            if (repository.templateUsers(template.id).isNotEmpty()) throw ConflictException("This template is still in use")
            templates.delete(template.id)
        }
        else -> {
            val catalog = registry.ensureLoaded()
            if (catalog.revision.toString() != request.version) sourceChangedConflict()
            val origin = when (request.kind) {
                "preset" -> catalog.presets[request.id]?.origin
                "skin" -> catalog.skins[request.id]?.origin
                "blueprint" -> catalog.blueprints[request.id]?.origin
                "icon-pack" -> catalog.iconPacks[request.id]?.origin
                else -> null
            }
            if (origin != BoardAssetOrigin.USER) throw ForbiddenException("Only imported items can be removed")
            if (!registry.deleteUserAsset(request.kind, request.id)) sourceChangedConflict()
        }
    }
}

private suspend fun WebBoardAccess.applyItem(
    source: WebBoardSource,
    request: LibraryRequest,
    registry: BoardPresetRegistry,
    locale: Locale,
) {
    val view = source.requireBoard()
    val target = registry.ensureLoaded().target(request, locale)
    val plan = BoardPreviewSamples.buildSafeApplyPlan(
        view.snapshot, view.blobs, target, registry.registeredModuleIds, locale,
    )
    if (plan.requiresNewBoard) {
        throw ConflictException(plan.conflictReasons.joinToString("\n").ifBlank { "Create a separate board instead" })
    }
    if (plan.ops.isEmpty()) throw BadRequestException("No content to add")
    val id = source.conversation.id
    repository.commitOnBranch(
        boardId = view.board.id,
        conversationId = id.toString(),
        pathMessageIds = source.path,
        anchorMessageId = source.path.lastOrNull(),
        source = BoardRevisionSource.USER,
        assets = plan.assets,
        beforeCommit = { checked(id, request.source) },
    ) { base, _, _ ->
        if (base?.id != request.source.revisionId) sourceChangedConflict()
        plan.ops
    }
}

private suspend fun WebBoardAccess.switchTo(
    source: WebBoardSource,
    destination: BoardRepository.Destination,
): String {
    val id = source.conversation.id
    materialize(source)
    return repository.switchConversationBoard(
        conversationId = id.toString(),
        assistantId = source.conversation.assistantId.toString(),
        path = source.path,
        expected = source.view,
        destination = destination,
        keepCurrent = true,
        name = null,
        instructions = null,
        stillCurrent = { stillCurrent(source) },
    )
}

internal fun Route.boardHomeRoutes(
    access: WebBoardAccess,
    services: WebBoardServices,
    settingsStore: SettingsStore,
    chat: ChatService,
) {
    val repository = access.repository
    val empty = WebBoardStamp(null, null, "", false)
    get("/management") {
        val locale = Locale.forLanguageTag(call.request.queryParameters["lang"].orEmpty())
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        call.respond(ManagementInfo(empty, null, services.library(repository, locale), emptyList(), emptyList()))
    }
    post("/manage") {
        val request = call.receiveBoardRequest<LibraryRequest>()
        if (request.source != empty) sourceChangedConflict()
        val locale = Locale.forLanguageTag(request.lang)
        if (request.action == "delete") {
            boardLibraryOperation { services.libraryWrites.withLock { services.remove(repository, request, locale) } }
            return@post call.respond(mapOf("status" to "ok"))
        }
        if (request.action != "switch") throw BadRequestException("Choose a board")
        val draft = request.draft ?: throw BadRequestException("Missing conversation draft")
        val assistant = draft.expectedAssistantId.toUuid("assistant")
        val folder = draft.folderId?.toUuid("folder")
        val destination = boardLibraryOperation { services.destination(repository, request, locale) }
        val settings = settingsStore.settingsFlow.value
        if (assistant != settings.assistantId || CreatorAssistantDefinition.isCreator(assistant) ||
            settings.assistants.none { it.id == assistant && it.enabled }
        ) sourceChangedConflict()

        // Only the explicit choice creates a conversation. Browsing the library never opens a session.
        val id = Uuid.random()
        chat.addConversationReference(id)
        try {
            chat.prepareChat(id, preferredAssistantId = assistant)
            if (chat.getConversationIfLoaded(id)?.assistantId != assistant) sourceChangedConflict()
            if (folder != null) chat.updateDraftConversationFolder(id, folder)
            applyInitialConversationInjections(
                chat, settingsStore, id, draft.modeInjectionIds, draft.lorebookIds, draft.diceIds,
            )
            draft.initialTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { chat.updateDraftConversationTitle(id, it) }
            val source = access.read(id)
            if (source.conversation.folderId != folder || settingsStore.settingsFlow.value.assistantId != assistant) {
                sourceChangedConflict()
            }
            val boardId = boardLibraryOperation { access.switchTo(source, destination) }
            call.respond(mapOf("conversationId" to id.toString(), "boardId" to boardId))
        } finally {
            chat.removeConversationReference(id)
        }
    }
    boardLibraryFiles(access, services)
}

internal fun Route.boardManagementRoutes(
    access: WebBoardAccess,
    services: WebBoardServices,
    settingsStore: SettingsStore,
) {
    val repository = access.repository
    get("/management") {
        val id = call.parameters["id"].toUuid()
        val source = access.read(id)
        val locale = Locale.forLanguageTag(call.request.queryParameters["lang"].orEmpty())
        val settings = settingsStore.settingsFlow.value
        val items = services.library(repository, locale)
        val info = ManagementInfo(
            source.stamp, source.view?.configuration(), items, settings.maintenanceModels(),
            listAvailableBoardImageGenModels(settings).map {
                ImageModel(it.providerId, it.modelId, it.providerName + " · " + it.displayName)
            },
        )
        access.checked(id, source.stamp)
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        call.respond(info)
    }

    post("/manage") {
        val id = call.parameters["id"].toUuid()
        val request = call.receiveBoardRequest<LibraryRequest>()
        val source = access.checked(id, request.source)
        val locale = Locale.forLanguageTag(request.lang)
        var boardId = request.source.boardId
        var missing = 0
        boardLibraryOperation {
            when (request.action) {
                "configure" -> access.configure(source, request, settingsStore.settingsFlow.value)
                "switch" -> {
                    val destination = services.destination(repository, request, locale)
                    boardId = access.switchTo(source, destination)
                }
                "apply" -> {
                    access.materialize(source)
                    access.applyItem(source, request, services.registry, locale)
                }
                "detach" -> {
                    val view = source.requireBoard()
                    if (view.inherited) throw ConflictException("This board follows the assistant")
                    repository.keepAndUnbind(id.toString(), view.board.id, null, null) {
                        if (access.checked(id, request.source).requireBoard().inherited) sourceChangedConflict()
                    }
                    boardId = repository.effectiveBoardId(id.toString(), source.conversation.assistantId.toString())
                }
                "saveTemplate" -> {
                    val view = source.requireBoard()
                    if (request.name.isBlank()) throw BadRequestException("Template name is required")
                    if (!view.settings.revealHidden) throw ForbiddenException("Switch to GM view first")
                    val guide = services.templates.combinedGuide(view, locale)
                    access.checked(id, request.source)
                    missing = services.templates.save(
                        request.name.trim(), guide, view.snapshot, view.blobs, repository.assetDir(view.board.id),
                    )
                }
                "delete" -> services.libraryWrites.withLock { services.remove(repository, request, locale) }
                else -> throw BadRequestException("Unknown board action")
            }
        }
        call.respond(buildJsonObject {
            put("status", "ok")
            put("boardId", boardId)
            put("missing", missing)
        })
    }
    boardLibraryFiles(access, services)
}

private fun Route.boardLibraryFiles(access: WebBoardAccess, services: WebBoardServices) {
    post("/preview") {
        val id = call.pathParameters["id"]?.toUuid()
        val request = call.receiveBoardRequest<LibraryRequest>()
        if (id != null) access.checked(id, request.source)
        val jpeg = boardLibraryOperation {
            services.preview(access.repository, request, Locale.forLanguageTag(request.lang))
        }
        if (id != null) access.checked(id, request.source)
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        call.respondBytes(jpeg, ContentType.Image.JPEG)
    }

    boardExchangeRoutes(access, services)
}
