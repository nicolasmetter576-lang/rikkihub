package me.rerere.rikkihub.web.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveStream
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import me.rerere.rikkihub.data.board.BoardAssetOrigin
import me.rerere.rikkihub.data.board.BoardCharacterPackBridge
import me.rerere.rikkihub.data.board.BoardDiceBridge
import me.rerere.rikkihub.data.board.BoardMap
import me.rerere.rikkihub.data.board.BoardMode
import me.rerere.rikkihub.data.board.BoardOfflineHtmlExporter
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPresetCatalog
import me.rerere.rikkihub.data.board.BoardReachableAssets
import me.rerere.rikkihub.data.board.BoardSafeCss
import me.rerere.rikkihub.data.board.BoardSkinResolver
import me.rerere.rikkihub.data.board.BoardThemeMode
import me.rerere.rikkihub.data.board.PackConflictStrategy
import me.rerere.rikkihub.data.board.PackInspectResult
import me.rerere.rikkihub.data.board.boardContentHash
import me.rerere.rikkihub.data.board.boardPayload
import me.rerere.rikkihub.data.board.collectLiveReachableAssetNames
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.ForbiddenException
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Base64
import java.util.Locale

@Serializable
private data class ExportItem(val id: String, val kind: String, val version: String)

@Serializable
private data class ExportRequest(
    val source: WebBoardStamp,
    val format: String,
    val panelId: String? = null,
    val theme: Boolean = true,
    val state: Boolean = true,
    val guide: Boolean = false,
    val items: List<ExportItem> = emptyList(),
    val lang: String = "",
    val dark: Boolean = false,
    val vars: Map<String, String> = emptyMap(),
    val labels: Map<String, String> = emptyMap(),
)

private fun PackInspectResult.summary(token: String) = buildJsonObject {
    put("name", envelope.name)
    put("token", token)
    put("presetCount", presetCount)
    put("skinCount", skinCount)
    put("iconPackCount", iconPackCount)
    put("blueprintCount", blueprintCount)
    put("assetCount", assetCount)
    putJsonArray("items") {
        fun item(kind: String, id: String) = addJsonObject {
            put("kind", kind)
            put("id", id)
        }
        envelope.presets.forEach { item("preset", it.id) }
        envelope.skins.forEach { item("skin", it.id) }
        envelope.iconPacks.forEach { item("icon-pack", it.id) }
        envelope.blueprints.forEach { item("blueprint", it.id) }
    }
    putJsonArray("conflicts") {
        for (conflict in conflicts) addJsonObject {
            put("kind", conflict.kind)
            put("id", conflict.id)
            put("existingOrigin", conflict.existingOrigin.name)
        }
    }
    putJsonArray("scripts") {
        for (script in scriptPreviews) addJsonObject {
            put("title", script.title)
            put("source", script.source)
        }
    }
}

private suspend fun ApplicationCall.readPack() = withContext(Dispatchers.IO) {
    receiveStream().use { BoardPackCodec.readBoundedUtf8(it) }
}

private fun BoardPresetCatalog.exportResources(request: ExportRequest): String {
    val items = request.items.distinct()
    if (items.any { it.version != revision.toString() }) sourceChangedConflict()
    val grouped = items.groupBy({ it.kind }, { it.id })
    if (grouped.keys.any { it !in setOf("preset", "skin", "icon-pack", "blueprint") }) {
        throw BadRequestException("Unknown resource type")
    }
    return BoardPackCodec.exportSelection(
        bundleName = if (request.lang.startsWith("zh")) "看板资源" else "Board resources",
        presets = grouped["preset"].orEmpty().map { presets[it]?.spec ?: sourceChangedConflict() },
        skins = grouped["skin"].orEmpty().map { skins[it]?.spec ?: sourceChangedConflict() },
        iconPacks = grouped["icon-pack"].orEmpty().map { iconPacks[it]?.spec ?: sourceChangedConflict() },
        blueprints = grouped["blueprint"].orEmpty().map {
            val blueprint = blueprints[it] ?: sourceChangedConflict()
            if (Locale.forLanguageTag(request.lang).language == "zh") blueprint.chineseSpec ?: blueprint.spec else blueprint.spec
        },
    )
}

private suspend fun ApplicationCall.embeddedImages(
    repository: BoardRepository,
    boardId: String,
    names: Set<String>,
    html: Boolean,
): Map<String, String> = withContext(Dispatchers.IO) {
    val assets = linkedMapOf<String, String>()
    var size = 0L
    for (name in names.sorted()) {
        val type = boardAssetContentType(name) ?: continue
        if (!html && type == ContentType.Image.SVG) continue
        val file = repository.assetFile(boardId, name) ?: continue
        if (file.length() !in 1L..BoardPackCodec.MAX_SINGLE_ASSET_BYTES.toLong()) continue
        if (!html && size + file.length() > BoardPackCodec.MAX_TOTAL_ASSETS_BYTES) continue
        val bytes = try {
            file.readBytes()
        } catch (_: IOException) {
            continue
        }
        size += bytes.size
        assets[name] = "data:" + type + ";base64," + Base64.getEncoder().encodeToString(bytes)
    }
    response.header("X-Board-Missing", (names.size - assets.size).toString())
    assets
}

private suspend fun ApplicationCall.exportPack(
    access: WebBoardAccess,
    services: WebBoardServices,
    request: ExportRequest,
    source: WebBoardSource,
): String {
    val view = source.requireBoard()
    if (!view.settings.revealHidden) throw ForbiddenException("Switch to GM view before sharing editable content")
    if (request.format == "panel") {
        val panel = view.snapshot.panels.firstOrNull { it.id == request.panelId }
            ?: throw BadRequestException("Choose a panel")
        return BoardPackCodec.exportPanel(
            panel.id, panel.title, panel.type, view.blobs.getValue(panel.contentHash),
            panel.dockHash?.let(view.blobs::get), panel.pinned, panel.collapsed,
            panel.background, panel.bare, panel.dockOnly, panel.tray,
        )
    }
    val snapshot = view.snapshot.copy(
        theme = if (request.theme) view.snapshot.theme else JsonObject(emptyMap()),
        state = if (request.state) view.snapshot.state else JsonObject(emptyMap()),
    )
    val names = BoardCharacterPackBridge.collectReachableAssetNames(snapshot, view.blobs) +
        BoardReachableAssets.collectReferencedAssetNames(snapshot, view.blobs, true)
    val guide = if (request.guide) services.templates.combinedGuide(view, Locale.forLanguageTag(request.lang)) else ""
    return BoardPackCodec.exportBoard(
        view.board.name, guide, snapshot, view.blobs, request.theme, request.state, request.guide,
        embeddedAssets = embeddedImages(access.repository, view.board.id, names, html = false),
    )
}

private fun WebBoardSource.visualPayload(request: ExportRequest, catalog: BoardPresetCatalog): JsonObject {
    val view = requireBoard()
    if (view.snapshot.panels.isEmpty()) throw BadRequestException("Add a panel before exporting")
    val mode = when {
        !request.dark -> BoardThemeMode.LIGHT
        request.vars["--rk-is-amoled"] == "2" -> BoardThemeMode.AMOLED_STRONG
        else -> BoardThemeMode.DARK
    }
    val base = request.vars.filter { (k, v) -> BoardSafeCss.isValidKey(k) && BoardSafeCss.isValidValue(v) }
    val skin = catalog.resolveSkin(BoardSkinResolver.skinIdOf(view.snapshot.theme))?.spec
    val vars = BoardSkinResolver.resolve(base, skin, mode, view.snapshot.theme).vars
    // Shared files cannot call the chat host to expand panels or save edits.
    val expanded = view.layout.copy(collapsed = view.snapshot.panels.associate { it.id to false })
    val payload = boardPayload(
        view.copy(layout = expanded), BoardMode.FOCUS, vars, request.labels,
        recentDice = BoardDiceBridge.extractRecentRolls(conversation.currentMessages), powerSaveMode = true,
    )
    return JsonObject(payload + ("preview" to JsonPrimitive(true)))
}

private suspend fun ApplicationCall.exportHtml(
    access: WebBoardAccess,
    services: WebBoardServices,
    source: WebBoardSource,
    payload: JsonObject,
    catalog: BoardPresetCatalog,
) {
    val view = source.requireBoard()
    val reveal = view.settings.revealHidden
    val omitted = if (reveal) emptySet() else BoardMap.collectFogOnlyHiddenEntityIds(
        view.snapshot, view.blobs, view.snapshot.state, revealHidden = false,
    )
    val safe = BoardOfflineHtmlExporter.sanitizePayloadForOfflineExport(payload, reveal, emptyMap(), omitted)
    val names = BoardReachableAssets.collectReferencedAssetNamesFromPayload(safe.payload, reveal)
    val assets = embeddedImages(access.repository, view.board.id, names, html = true)
    val finalPayload = JsonObject(safe.payload + ("inlineAssets" to JsonInstant.encodeToJsonElement(assets)))
    val html = withContext(Dispatchers.IO) {
        fun asset(path: String) = services.context.assets.open("board/" + path).bufferedReader().use { it.readText() }
        val (css, js) = BoardOfflineHtmlExporter.parseBoardHtmlAssetOrder(asset("board.html"))
        BoardOfflineHtmlExporter.buildHtml(
            view.board.name, finalPayload, css.map { it to asset(it) }, js.map { it to asset(it) },
            catalog.runtimeIconPacksJson, Instant.now().toString(),
        )
    }
    access.checked(source.conversation.id, source.stamp)
    response.header("X-Board-Omitted", safe.omittedFreePanelTitles.size.toString())
    response.header(HttpHeaders.ContentDisposition, "attachment; filename=board.html")
    respondBytes(html.toByteArray(), ContentType.Text.Html)
}

private suspend fun ApplicationCall.exportPng(
    access: WebBoardAccess,
    services: WebBoardServices,
    source: WebBoardSource,
    payload: JsonObject,
) {
    val view = source.requireBoard()
    val names = collectLiveReachableAssetNames(view.snapshot, view.blobs, view.settings.revealHidden)
    val cache = withContext(Dispatchers.IO) {
        File.createTempFile("board-", ".png", services.context.cacheDir)
    }
    try {
        val image = services.renderer.renderLongPng(payload, view.board.id, cache, names)
            ?: throw BadRequestException("Could not render this board as an image")
        access.checked(source.conversation.id, source.stamp)
        response.header("X-Board-Truncated", image.truncated.toString())
        response.header("X-Board-Missing", image.missingAssets.size.toString())
        response.header(HttpHeaders.ContentDisposition, "attachment; filename=board.png")
        respondOutputStream(ContentType.Image.PNG) {
            withContext(Dispatchers.IO) { cache.inputStream().use { it.copyTo(this@respondOutputStream) } }
        }
    } finally {
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            cache.delete()
        }
    }
}

internal fun Route.boardExchangeRoutes(access: WebBoardAccess, services: WebBoardServices) {
    post("/inspect") {
        call.pathParameters["id"]?.let { access.read(it.toUuid()) }
        val summary = boardLibraryOperation {
            val raw = call.readPack()
            val catalog = services.registry.ensureLoaded()
            val inspected = services.codec.inspectAgainst(raw, catalog)
            inspected.summary(boardContentHash(catalog.revision.toString() + ":" + raw))
        }
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        call.respond(summary)
    }
    post("/import") {
        call.pathParameters["id"]?.let { access.read(it.toUuid()) }
        val params = call.request.queryParameters
        val strategy = PackConflictStrategy.entries.firstOrNull { it.name == params["strategy"] }
            ?: throw BadRequestException("Select how to handle existing items")
        val report = boardLibraryOperation {
            val raw = call.readPack()
            services.libraryWrites.withLock {
                val catalog = services.registry.ensureLoaded()
                if (params["token"] != boardContentHash(catalog.revision.toString() + ":" + raw)) sourceChangedConflict()
                val inspected = services.codec.inspectAgainst(raw, catalog)
                if (strategy == PackConflictStrategy.OVERWRITE &&
                    inspected.conflicts.any { it.existingOrigin == BoardAssetOrigin.BUILTIN }
                ) throw ConflictException("Use a copy to preserve built-in resources")
                try {
                    services.codec.importPack(raw, strategy)
                } catch (_: IOException) {
                    services.registry.reload()
                    throw ConflictException("Could not write every item. Check the library and available storage before retrying.")
                }
            }
        }
        call.respond(buildJsonObject {
            put("importedPresets", report.importedPresets)
            put("importedSkins", report.importedSkins)
            put("importedIconPacks", report.importedIconPacks)
            put("importedBlueprints", report.importedBlueprints)
            put("skippedCount", report.skippedCount)
            put("renamedIds", JsonInstant.encodeToJsonElement(report.renamedIds))
        })
    }
    post("/export") {
        val id = call.pathParameters["id"]?.toUuid()
        val request = call.receiveBoardRequest<ExportRequest>()
        val catalog = services.registry.ensureLoaded()
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        call.response.header("X-Content-Type-Options", "nosniff")
        boardLibraryOperation {
            val source = id?.let { access.checked(it, request.source) }
            val json = if (request.format == "resources") {
                catalog.exportResources(request)
            } else {
                if (source == null) throw BadRequestException("Choose a board")
                when (request.format) {
                    "json", "panel" -> call.exportPack(access, services, request, source)
                    "html" -> return@boardLibraryOperation call.exportHtml(
                        access, services, source, source.visualPayload(request, catalog), catalog,
                    )
                    "png" -> return@boardLibraryOperation call.exportPng(
                        access, services, source, source.visualPayload(request, catalog),
                    )
                    else -> throw BadRequestException("Unknown export format")
                }
            }
            services.codec.inspectAgainst(json, catalog)
            if (id != null) access.checked(id, request.source)
            call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=board.rkboard.json")
            call.respondBytes(json.toByteArray(), ContentType.Application.Json)
        }
    }
}
