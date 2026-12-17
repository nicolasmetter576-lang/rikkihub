package me.rerere.rikkihub.ui.pages.chat.board

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import coil3.compose.AsyncImage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.BoardApplyTarget
import me.rerere.rikkihub.data.board.BoardBlueprintSpec
import me.rerere.rikkihub.data.board.PackScriptPreview
import me.rerere.rikkihub.data.board.BoardAssetOrigin
import me.rerere.rikkihub.data.board.BoardDockLayout
import me.rerere.rikkihub.data.board.BoardLimits
import me.rerere.rikkihub.data.board.BoardMode
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.boardPayload
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPackEnvelope
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPlayerView
import me.rerere.rikkihub.data.board.BoardPresetCatalog
import me.rerere.rikkihub.data.board.BoardPresetCompiler
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardPreviewSample
import me.rerere.rikkihub.data.board.BoardPreviewSamples
import me.rerere.rikkihub.data.board.BoardReachableAssets
import me.rerere.rikkihub.data.board.BoardSkinResolver
import me.rerere.rikkihub.data.board.BoardSnapshot
import me.rerere.rikkihub.data.board.SafeApplyPlan
import me.rerere.rikkihub.data.board.apply
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.JsonInstant
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private data class StartingField(
    val label: Int,
    val patch: (String) -> JsonObject,
)

/** Writes only a missing binding. An occupied or hidden binding must never be reset by adding a panel. */
private fun startingField(id: String, state: JsonObject, newId: String): StartingField? {
    fun field(key: String, subkey: String, label: Int = R.string.board_catalog_title): StartingField? {
        val old = state[key]
        if (old != null && (old !is JsonObject || subkey in old)) return null
        return StartingField(label) { text -> buildJsonObject { putJsonObject(key) { put(subkey, text) } } }
    }
    fun entry(key: String, label: Int, item: (String) -> JsonObject): StartingField? {
        if (key in state) return null
        return StartingField(label) { text -> buildJsonObject { put(key, JsonArray(listOf(item(text)))) } }
    }
    fun nestedEntry(key: String, subkey: String, item: (String) -> JsonObject): StartingField? {
        val old = state[key]
        if (old != null && (old !is JsonObject || subkey in old)) return null
        return StartingField(R.string.board_name) { name ->
            buildJsonObject { putJsonObject(key) { put(subkey, JsonArray(listOf(item(name)))) } }
        }
    }
    return when (id) {
        "card.metrics_panel" -> nestedEntry("metrics", "stats") { name ->
            buildJsonObject { put("label", name); put("value", 0) }
        }
        "card.stat_radar" -> nestedEntry("stats", "axes") { name ->
            buildJsonObject { put("label", name); put("value", 0); put("max", 100) }
        }
        "card.turn_tracker" -> nestedEntry("turn", "entries") { name ->
            buildJsonObject { put("id", newId); put("name", name); put("score", 0) }
        }
        "dock.metrics_bar" -> entry("meters", R.string.board_name) { name ->
            buildJsonObject { put("id", newId); put("label", name); put("value", 0); put("max", 100) }
        }
        "card.resource_grid" -> entry("inventory", R.string.board_name) { name ->
            buildJsonObject { put("id", newId); put("name", name); put("kind", "item"); put("count", 1) }
        }
        "dock.entity_strip", "tray.entity_quick_view", "card.relation_graph" ->
            if ("_entities" in state) null else StartingField(R.string.board_name) { name ->
                buildJsonObject {
                    putJsonObject("_entities") {
                        putJsonObject(newId) { put("id", newId); put("name", name); put("kind", "actor") }
                    }
                }
            }
        "card.context_overview", "dock.context_strip" -> field("context", "title", R.string.board_catalog_scene)
        "card.document_excerpt" -> field("document", "title")
        "tray.memo_outline" -> field("outline", "title")
        "dock.countdown_watch" -> field("watch", "title")
        "dock.goal_progress" -> field("goal", "title")
        "dock.step_action" -> field("flow", "active")
        "card.clue_corkboard" -> field("clues", "summary")
        "card.progress_clocks" -> entry("clocks", R.string.board_catalog_clock) { name ->
            buildJsonObject { put("id", newId); put("label", name); put("value", 0); put("segments", 6) }
        }
        "card.event_timeline" -> entry("timeline", R.string.board_catalog_title) { name ->
            buildJsonObject { put("id", newId); put("text", name) }
        }
        "card.artifact_showcase", "card.goal_tracker" -> {
            val key = if (id == "card.artifact_showcase") "artifacts" else "goals"
            entry(key, R.string.board_catalog_title) { name ->
                buildJsonObject { put("id", newId); put("title", name) }
            }
        }
        "tray.quick_actions" -> entry("quickActions", R.string.board_catalog_action) { name ->
            buildJsonObject { put("label", name); put("fill", name) }
        }
        "card.comm_messenger" -> entry("channels", R.string.board_name) { name ->
            buildJsonObject { put("id", newId); put("name", name); put("messages", JsonArray(emptyList())) }
        }
        else -> null
    }
}

@Composable
internal fun BoardApplyContent(
    subject: PreviewLabSubject,
    view: BoardView?,
    catalog: BoardPresetCatalog,
    busy: Boolean,
    onBack: () -> Unit,
    onSubmit: (SafeApplyPlan, BoardMode) -> Unit,
    onCreateInstead: (() -> Unit)? = null,
    name: String? = null,
    onNameChange: (String) -> Unit = {},
    controls: @Composable () -> Unit = {},
) {
    val registry: BoardPresetRegistry = koinInject()
    val repository: BoardRepository = koinInject()
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val preset = (subject as? PreviewLabSubject.Preset)?.registered?.spec
    val builtIn = preset?.id?.takeIf { subject.origin == BoardAssetOrigin.BUILTIN }
    val source = view?.snapshot ?: BoardSnapshot()
    val sourceBlobs = view?.blobs.orEmpty()
    val originalPlayer = remember(source, sourceBlobs) { BoardPlayerView(source, sourceBlobs) }
    val useSkinExample = subject is PreviewLabSubject.Skin && originalPlayer.snapshot.panels.none {
        it.type == BoardPanelType.COMPONENT && it.contentHash in originalPlayer.blobs
    }
    val version = view?.revision?.id
    var seen by rememberSaveable(subject.id, view?.board?.id) { mutableStateOf(version) }
    var seenPath by remember(subject.id, view?.board?.id) { mutableStateOf(view?.resolvedPath) }
    val changed = seen != version || seenPath != view?.resolvedPath
    val entities = originalPlayer.snapshot.state["_entities"] as? JsonObject
    val profiles = remember(entities) {
        entities.orEmpty().mapNotNull { (id, obj) ->
            val title = ((obj as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
            title?.takeIf { it.isNotBlank() }?.let { id to it }
        }
    }
    val portrait = builtIn == "card.entity_profile"
    val gallery = builtIn == "image.media_gallery" && "gallery" !in source.state
    val needsImage = gallery || builtIn in setOf("image.focal_portrait", "image.framed_photo", "image.wide_banner")
    val required = remember(preset, builtIn) {
        if (builtIn == null) preset?.params.orEmpty().filterValues { it.required && (it.default == null || it.default is JsonNull) }
        else emptyMap()
    }
    var text by rememberSaveable(subject.id, view?.board?.id) { mutableStateOf("") }
    var entityId by rememberSaveable(subject.id, view?.board?.id) { mutableStateOf<String?>(null) }
    val newId = rememberSaveable(subject.id, view?.board?.id) { "custom_" + Uuid.random().toString().take(12) }
    // An existing inventory can coexist with character profiles. Match the runtime's item aliases.
    val useInventory = remember(builtIn, entities) {
        builtIn == "card.resource_grid" && entities.orEmpty().values.none { entity ->
            val kind = ((entity as? JsonObject)?.get("kind") as? JsonPrimitive)?.contentOrNull
            kind?.trim()?.lowercase() in setOf("item", "object", "prop", "clue")
        }
    }
    val field = remember(builtIn, source.state, newId, useInventory) {
        builtIn?.takeUnless { it == "card.resource_grid" && !useInventory }?.let { startingField(it, source.state, newId) }
    }
    var image by remember(subject.id, view?.board?.id) { mutableStateOf<Pair<String, ByteArray>?>(null) }
    val existingImages = remember(originalPlayer, view?.board?.id) {
        if (view == null) emptyList() else BoardReachableAssets.collectReferencedAssetNames(
            originalPlayer.snapshot, originalPlayer.blobs, revealHidden = false,
        ).toList()
    }
    var reuse by rememberSaveable(subject.id, view?.board?.id) { mutableStateOf<String?>(null) }
    val imageName = image?.first ?: reuse?.takeIf { it in existingImages }
    var imageError by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        reading = true
        scope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    sequenceOf(1280, 880, 560, 360).mapNotNull { encodeBoardImage(context, uri, it) }
                        .firstOrNull { it.size <= BoardPackCodec.MAX_SINGLE_ASSET_BYTES }
                }
                imageError = data == null
                if (data != null) {
                    image = "img-${Uuid.random()}.webp" to data
                    reuse = null
                }
            } finally {
                reading = false
            }
        }
    }
    val sourceScripts = remember(subject) {
        when (subject) {
            is PreviewLabSubject.Preset -> BoardPresetCompiler.scanScripts(
                BoardPackEnvelope(id = subject.id, name = subject.name, presets = listOf(subject.registered.spec)),
            )
            is PreviewLabSubject.Blueprint -> BoardPresetCompiler.scanScripts(
                BoardPackEnvelope(id = subject.id, name = subject.name, blueprints = listOf(subject.registered.spec)),
            )
            else -> emptyList()
        }
    }
    val missingEntity = portrait && entityId != null && profiles.none { it.first == entityId }
    val needsText = (portrait && entityId == null) || required.isNotEmpty()
    val incomplete = (needsText && text.isBlank()) || missingEntity || (needsImage && imageName == null)
    val result = remember(subject, source, sourceBlobs, view?.layout, locale, text, entityId, image, imageName, newId, incomplete) {
        if (incomplete) return@remember null
        runCatching {
            val patch = when {
                portrait && entityId == null -> buildJsonObject {
                    require("_entities" !in source.state || source.state["_entities"] is JsonObject)
                    putJsonObject("_entities") {
                        putJsonObject(newId) { put("id", newId); put("name", text.trim()); put("kind", "actor") }
                    }
                }
                gallery -> buildJsonObject {
                    put("gallery", JsonArray(listOf(buildJsonObject { put("src", "asset:$imageName") })))
                }
                field != null && text.isNotBlank() -> field.patch(text.trim())
                else -> null
            }
            val target = when (subject) {
                is PreviewLabSubject.Skin -> BoardApplyTarget.Skin(subject.registered.spec)
                is PreviewLabSubject.Blueprint -> BoardApplyTarget.Blueprint(subject.registered.spec)
                is PreviewLabSubject.Preset -> {
                    val params = buildJsonObject {
                        if (portrait) put("entityId", entityId ?: newId)
                        if (builtIn == "image.pending_slot") put("slotId", newId)
                        if (useInventory) put("sourceMode", "array")
                        if (needsImage && !gallery) put("src", "asset:$imageName")
                        if (required.isNotEmpty()) {
                            BoardPackCodec.checkRawLimits(text, BoardLimits.PANEL_BYTES)
                            val input = JsonInstant.parseToJsonElement(text) as JsonObject
                            required.keys.forEach { key -> put(key, input.getValue(key)) }
                        }
                    }
                    BoardApplyTarget.Preset(subject.registered.spec, params)
                }
                is PreviewLabSubject.IconPack -> error("Icon packs do not create panels")
            }
            val base = if (view == null) {
                BoardPreviewSamples.buildNewBoardPlan(target, registry.registeredModuleIds, locale)
            } else {
                BoardPreviewSamples.buildSafeApplyPlan(source, sourceBlobs, target, registry.registeredModuleIds, locale)
            }
            if (base.requiresNewBoard) return@runCatching base to null
            val plan = base.copy(
                ops = if (patch == null) base.ops else base.ops + BoardOp.StateMerge(patch),
                assets = image?.let { mapOf(it) } ?: base.assets,
            )
            val edit = source.apply(plan.ops) { sourceBlobs.getValue(it) }
            val blobs = sourceBlobs + edit.newBlobs
            val projected = BoardPlayerView(edit.snapshot, blobs)
            val previewIds = plan.ops.filterIsInstance<BoardOp.PanelAdd>().mapTo(hashSetOf()) { it.id }
            val panels = if (previewIds.isNotEmpty()) {
                edit.snapshot.panels.filter { it.id in previewIds }
            } else {
                val byId = projected.snapshot.panels.associateBy { it.id }
                val order = view?.layout?.order.orEmpty()
                val sorted = order.mapNotNull(byId::get) + byId.values.filterNot { it.id in order }
                sorted.filter { it.type == BoardPanelType.COMPONENT && it.contentHash in projected.blobs }
                    .map { panel ->
                        panel.copy(
                            pinned = view?.layout?.pinned?.get(panel.id) ?: panel.pinned,
                            collapsed = view?.layout?.collapsed?.get(panel.id) ?: panel.collapsed,
                        )
                    }
            }
            val sample = if (useSkinExample && subject is PreviewLabSubject.Skin) {
                BoardPreviewSamples.forSkin(subject.registered.spec, locale)
            } else BoardPreviewSample(
                snapshot = projected.snapshot.copy(panels = panels),
                blobs = projected.blobs + blobs,
                assets = plan.assets,
            )
            plan to sample
        }
    }
    val plan = result?.getOrNull()?.first
    val preview = result?.getOrNull()?.second
    val scripts = remember(sourceScripts, preview, subject) {
        // A parameter may expand into an HTML node. Inspect the final body before mounting the preview.
        if (preview == null || (builtIn != null && required.isEmpty())) sourceScripts else {
            val expanded = preview.snapshot.panels.map { panel ->
                buildJsonObject {
                    put("op", "panel.add")
                    put("id", panel.id)
                    put("type", panel.type.name.lowercase())
                    put("content", preview.blobs[panel.contentHash].orEmpty())
                    panel.dockHash?.let { put("dock", preview.blobs[it].orEmpty()) }
                }
            }
            val compiledBlueprint = BoardBlueprintSpec(id = subject.id, name = subject.name, ops = JsonArray(expanded))
            val compiled = BoardPresetCompiler.scanScripts(
                BoardPackEnvelope(id = subject.id, name = subject.name, blueprints = listOf(compiledBlueprint)),
            )
            (sourceScripts + compiled).distinctBy { it.source }
        }
    }
    var reviewed by remember(subject, scripts) { mutableStateOf(false) }
    val first = preview?.snapshot?.panels?.firstOrNull()
    val mode = when {
        first?.dockOnly == true && preview.snapshot.panels.all { it.dockOnly } -> BoardMode.DOCK
        first?.tray == true -> BoardMode.TRAY
        else -> BoardMode.FOCUS
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            IconButton(onClick = onBack) {
                Icon(HugeIcons.ArrowLeft01, stringResource(R.string.assistive_nav_back))
            }
            Column(Modifier.weight(1f)) {
                Text(subject.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    view?.board?.name ?: stringResource(if (name == null) R.string.board_create_conversation else R.string.board_library_new),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (subject is PreviewLabSubject.Preset) {
                Text(stringResource(presetCategory(subject.registered.spec.category)), style = MaterialTheme.typography.labelMedium)
            }
        }
        controls()
        if (scripts.isNotEmpty() && !reviewed && !incomplete) {
            ScriptReview(scripts, onBack) { reviewed = true }
            return@Column
        }
        if (changed) {
            TextButton(onClick = {
                seen = version
                seenPath = view?.resolvedPath
            }) { Text(stringResource(R.string.board_catalog_changed)) }
        }
        if (useSkinExample) {
            Text(stringResource(R.string.board_catalog_example), style = MaterialTheme.typography.labelMedium)
        }
        val problem = when {
            source.panels.size >= BoardLimits.MAX_PANELS && preset != null -> stringResource(R.string.board_catalog_limit, BoardLimits.MAX_PANELS)
            plan?.requiresNewBoard == true -> stringResource(R.string.board_lab_conflict_desc)
            result?.isFailure == true -> stringResource(R.string.board_catalog_invalid)
            missingEntity -> stringResource(R.string.board_lab_head_changed)
            else -> null
        }
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            when {
                problem != null -> SelectionContainer { Text(problem, color = MaterialTheme.colorScheme.error) }
                preview != null -> BoardApplyPreview(preview, view, mode, catalog, repository, existingImages)
                else -> Text(
                    stringResource(if (needsImage) R.string.avatar_pick_image else R.string.board_catalog_fill),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(
            modifier = Modifier.heightIn(max = 172.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (name != null) {
                OutlinedTextField(name, onNameChange, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.board_name)) }, singleLine = true)
            }
            if (portrait && profiles.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = entityId == null, onClick = { entityId = null }, label = { Text(stringResource(R.string.board_catalog_new_profile)) })
                    profiles.forEach { (id, title) ->
                        FilterChip(selected = id == entityId, onClick = { entityId = id }, label = { Text(title) })
                    }
                }
            }
            if (needsText || field != null) {
                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        Text(when {
                            required.isNotEmpty() -> "JSON · " + required.keys.joinToString()
                            field != null -> stringResource(field.label)
                            else -> stringResource(R.string.board_name)
                        })
                    },
                    singleLine = required.isEmpty(), maxLines = 3,
                )
            }
            if (needsImage) {
                Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                        Text(stringResource(R.string.avatar_pick_image))
                    }
                    if (reading) CircularProgressIndicator(Modifier.size(18.dp))
                    if (imageError) Text(stringResource(R.string.board_images_failed), color = MaterialTheme.colorScheme.error)
                    if (view != null) existingImages.forEach { fileName ->
                        val file = remember(view.board.id, fileName) { repository.assetFile(view.board.id, fileName) }
                        if (file != null) AsyncImage(
                            model = file,
                            contentDescription = stringResource(R.string.avatar_pick_image),
                            modifier = Modifier.size(48.dp).clickable(enabled = !reading) {
                                image = null
                                reuse = fileName
                                imageError = false
                            }.padding(3.dp),
                        )
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.cancel)) }
            if (plan?.requiresNewBoard == true && onCreateInstead != null) {
                Button(onClick = onCreateInstead) { Text(stringResource(R.string.board_library_new)) }
            } else {
                Button(
                    enabled = !busy && !changed && !reading && plan != null && problem == null && (name == null || name.isNotBlank()),
                    onClick = { if (plan != null) onSubmit(plan, mode) },
                ) {
                    Text(stringResource(when {
                        view == null && field != null && text.isBlank() -> R.string.board_catalog_create_blank
                        view == null -> R.string.board_catalog_create
                        subject is PreviewLabSubject.Skin -> R.string.board_catalog_use_skin
                        field != null && text.isBlank() -> R.string.board_catalog_empty
                        subject is PreviewLabSubject.Blueprint -> R.string.board_lab_apply_persistent
                        else -> R.string.board_catalog_apply
                    }))
                }
            }
        }
    }
}

@Composable
private fun ScriptReview(
    scripts: List<PackScriptPreview>,
    onBack: () -> Unit,
    onAccept: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.board_lab_q10_apply_desc), style = MaterialTheme.typography.bodyMedium)
        SelectionContainer(Modifier.weight(1f)) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                scripts.forEach { script ->
                    Text(script.title, style = MaterialTheme.typography.titleSmall)
                    Text(script.source, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.cancel)) }
            Button(onClick = onAccept) { Text(stringResource(R.string.board_lab_q10_confirm_apply)) }
        }
    }
}

@Composable
private fun BoardApplyPreview(
    sample: BoardPreviewSample,
    view: BoardView?,
    mode: BoardMode,
    catalog: BoardPresetCatalog,
    repository: BoardRepository,
    existingImages: List<String>,
) {
    val theme = sample.snapshot.theme
    val scheme = MaterialTheme.colorScheme
    val themeMode = rememberHostBoardThemeMode()
    val vars = remember(theme, catalog, themeMode, scheme) {
        val skin = catalog.resolveSkin(BoardSkinResolver.skinIdOf(theme))?.spec
        BoardSkinResolver.resolve(scheme.boardVars(), skin, themeMode, theme).vars
    }
    val labels = boardLabels()
    val payload = remember(sample, mode, vars, labels) {
        BoardPreviewSamples.buildPreviewPayload(sample, mode.wire, vars, labels)
    }
    val boardId = view?.board?.id
    val names = remember(payload, existingImages) {
        BoardReachableAssets.collectReferencedAssetNamesFromPayload(payload, false).intersect(existingImages.toSet())
    }
    val images by produceState<Map<String, ByteArray>?>(null, names, boardId, sample.assets) {
        value = null
        value = withContext(Dispatchers.IO) {
            val existing = if (boardId == null) emptyMap() else buildMap {
                var remaining = BoardPackCodec.MAX_TOTAL_ASSETS_BYTES.toLong()
                for (name in names) {
                    val file = repository.assetFile(boardId, name) ?: continue
                    if (file.length() > remaining) continue
                    runCatching { file.readBytes() }.getOrNull()?.let {
                        remaining -= it.size
                        put(name, it)
                    }
                }
            }
            existing + sample.assets
        }
    }
    val maxHeight = if (mode == BoardMode.DOCK && view != null) {
        BoardDockLayout.resolveDockCapDp(view.settings, LocalConfiguration.current.screenHeightDp.toFloat()).dp
    } else 220.dp
    val surface = parseHexColorOrNull(vars["--rk-bg"]) ?: scheme.background
    Surface(
        modifier = if (mode == BoardMode.DOCK) Modifier.fillMaxWidth().heightIn(max = maxHeight) else Modifier.fillMaxSize(),
        color = surface,
    ) {
        val assets = images
        if (assets != null) key(assets, boardId) {
            BoardWebView(payload, paused = false, onMessage = {}, previewMode = true, previewAssets = assets, modifier = Modifier.fillMaxSize())
        }
    }
}
