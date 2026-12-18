package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.utils.JsonInstant
import java.util.Base64
import java.util.Locale
import kotlin.math.roundToInt

/**
 * High-level semantic tools registered onto [BoardAgent.Draft].
 * Every write tool compiles deterministically into standard [BoardOp]s inside [BoardDraftContext.transact]
 * so all changes commit atomically as one revision, inherit `userLocked` protection, and bridge cleanly to `agy`.
 */
internal object BoardAgentTools {
    const val PRESET_LIST = "board_preset_list"
    const val PRESET_INSPECT = "board_preset_inspect"
    const val PRESET_APPLY = "board_preset_apply"
    const val ENTITY_UPSERT = "board_entity_upsert"
    const val RELATION_UPSERT = "board_relation_upsert"
    const val DOCK_CONFIGURE = "board_dock_configure"
    const val ASSET_LIST = "board_asset_list"

    private val KIND_ALIASES = mapOf(
        "character" to "actor",
        "npc" to "actor",
        "person" to "actor",
        "place" to "location",
        "scene" to "location",
        "clue" to "item",
        "object" to "item",
        "prop" to "item",
        "faction" to "group",
    )

    private val VALID_DOCK_STYLES = setOf("card", "pill", "glass", "bare")
    private val SAFE_AVATAR_DATA_URI = Regex("^data:image/(png|jpeg|webp|gif);base64,([A-Za-z0-9+/=\\r\\n]+)$", RegexOption.IGNORE_CASE)
    private const val MAX_AVATAR_BYTES = BoardPackCodec.MAX_SINGLE_ASSET_BYTES // so a board pack can carry it

    fun build(
        draft: BoardDraftContext,
        catalog: BoardPresetCatalog,
        registeredModuleIds: Set<String>,
        assetSizes: Map<String, Long>,
        playerOnly: Boolean = false,
    ): List<Tool> {
        val visible = if (!playerOnly) catalog else catalog.copy(
            presets = catalog.presets.filterValues { it.origin == BoardAssetOrigin.BUILTIN && !it.containsCustomScript },
            skins = catalog.skins.filterValues { it.origin == BoardAssetOrigin.BUILTIN },
            iconPacks = catalog.iconPacks.filterValues { it.origin == BoardAssetOrigin.BUILTIN },
            blueprints = catalog.blueprints.filterValues { it.origin == BoardAssetOrigin.BUILTIN && !it.containsCustomScript },
        )
        return buildList {
            add(presetListTool(visible))
            add(presetInspectTool(visible))
            add(presetApplyTool(draft, visible, registeredModuleIds))
            add(entityUpsertTool(draft))
            add(relationUpsertTool(draft))
            add(dockConfigureTool(draft, visible, registeredModuleIds))
            if (!playerOnly) add(assetListTool(visible, assetSizes))
        }
    }

    private fun presetListTool(catalog: BoardPresetCatalog) = Tool(
        name = PRESET_LIST,
        description = "列出可用的看板预置、皮肤、图标包和蓝图，附简短说明。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("category") {
                        put("type", "string")
                        put("description", "可选筛选：dock、card、image、map、tray、skin、icon-pack、blueprint")
                    }
                    putJsonObject("query") {
                        put("type", "string")
                        put("description", "可选关键词，匹配编号、名称或标签")
                    }
                },
            )
        },
        execute = { args ->
            val obj = args as? JsonObject ?: JsonObject(emptyMap())
            val cat = (obj["category"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
            val q = (obj["query"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
            val lines = mutableListOf<String>()

            fun matches(id: String, name: String, desc: String, tags: List<String>, aliases: List<String>): Boolean {
                if (q.isEmpty()) return true
                return id.lowercase().contains(q) ||
                    name.lowercase().contains(q) ||
                    desc.lowercase().contains(q) ||
                    tags.any { it.lowercase().contains(q) } ||
                    aliases.any { it.lowercase().contains(q) }
            }

            if (cat.isEmpty() || cat in setOf("dock", "card", "image", "map", "tray")) {
                catalog.presets.values
                    .filter { (cat.isEmpty() || it.spec.category == cat) }
                    .forEach { reg ->
                        val s = reg.spec
                        val loc = BoardPresetCatalog.localize(s.name, s.description, s.tags, s.i18n, Locale.SIMPLIFIED_CHINESE)
                        if (matches(s.id, "${s.name} ${loc.name}", "${s.description} ${loc.description}", s.tags + loc.tags, s.aliases)) {
                            val req = s.params.filterValues { it.required }.keys
                            val reqHint = if (req.isEmpty()) "" else " [必填：${req.joinToString(",")}]"
                            lines += "- ${s.id} (${s.category}): ${loc.name} — ${loc.description}$reqHint"
                        }
                    }
            }
            if (cat.isEmpty() || cat == "skin") {
                catalog.skins.values.forEach { reg ->
                    val s = reg.spec
                    val loc = BoardPresetCatalog.localize(s.name, s.description, s.tags, s.i18n, Locale.SIMPLIFIED_CHINESE)
                    if (matches(s.id, "${s.name} ${loc.name}", "${s.description} ${loc.description}", s.tags + loc.tags, s.aliases)) {
                        lines += "- ${s.id} (skin): ${loc.name} — ${loc.description}"
                    }
                }
            }
            if (cat.isEmpty() || cat == "icon-pack") {
                catalog.iconPacks.values.forEach { reg ->
                    val s = reg.spec
                    if (matches(s.id, s.name, s.description, emptyList(), emptyList())) {
                        lines += "- ${s.id} (icon-pack): ${s.name}（${s.icons.size} 个图标）"
                    }
                }
            }
            if (cat.isEmpty() || cat == "blueprint") {
                catalog.blueprints.values.forEach { reg ->
                    val s = reg.spec
                    val loc = BoardPresetCatalog.localize(s.name, s.description, s.tags, s.i18n, Locale.SIMPLIFIED_CHINESE)
                    if (matches(s.id, "${s.name} ${loc.name}", "${s.description} ${loc.description}", s.tags + loc.tags, s.aliases)) {
                        lines += "- ${s.id} (blueprint): ${loc.name} — ${loc.description}"
                    }
                }
            }
            val text = if (lines.isEmpty()) "没有匹配的预置。" else lines.joinToString("\n")
            listOf(UIMessagePart.Text(text))
        },
    )

    private fun presetInspectTool(catalog: BoardPresetCatalog) = Tool(
        name = PRESET_INSPECT,
        description = "查看某个预置、皮肤、图标包或蓝图的参数槽位、默认值和使用说明。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("id") {
                        put("type", "string")
                        put("description", "预置、皮肤、图标包或蓝图的编号（支持别名）")
                    }
                },
                required = listOf("id"),
            )
        },
        execute = { args ->
            val id = ((args as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (id.isEmpty()) return@Tool listOf(UIMessagePart.Text("未查看：缺少 id。"))
            val text = catalog.resolvePreset(id)?.let { reg ->
                // Defaults as the panel will get them (App language): some, like card.resource_grid's categories, are matched against state.
                val s = BoardPresetCompiler.localize(reg.spec)
                buildString {
                    appendLine("预置：${s.id} (${s.category}) — ${s.name}")
                    if (s.aliases.isNotEmpty()) appendLine("别名：${s.aliases.joinToString(", ")}")
                    if (s.description.isNotBlank()) appendLine("说明：${s.description}")
                    if (s.agentGuide.isNotBlank()) appendLine("用法：${s.agentGuide}")
                    if (s.themeDefaults.isNotEmpty()) appendLine("默认主题：${s.themeDefaults}")
                    appendLine("参数：")
                    if (s.params.isEmpty()) {
                        appendLine("  （无）")
                    } else {
                        s.params.forEach { (k, p) ->
                            val req = if (p.required) " 必填" else ""
                            val def = p.default?.let { " 默认=$it" }.orEmpty()
                            val en = if (p.enum.isNotEmpty()) " 可选值=${p.enum}" else ""
                            val desc = if (p.desc.isNotBlank()) " — ${p.desc}" else ""
                            appendLine("  - $k (${p.type}$req$def$en)$desc")
                        }
                    }
                }.trimEnd()
            } ?: catalog.resolveSkin(id)?.let { reg ->
                val s = reg.spec
                buildString {
                    appendLine("皮肤：${s.id} — ${s.name}")
                    if (s.aliases.isNotEmpty()) appendLine("别名：${s.aliases.joinToString(", ")}")
                    if (s.description.isNotBlank()) appendLine("说明：${s.description}")
                    appendLine("推荐 dockStyle：${s.recommendedDockStyle}，inheritHostColors=${s.inheritHostColors}")
                    appendLine("用 board_preset_apply(presetId=\"${s.id}\") 套用；现有面板和状态都会保留。")
                }.trimEnd()
            } ?: catalog.resolveIconPack(id)?.let { reg ->
                formatIconPackSummary(reg.spec)
            } ?: catalog.resolveBlueprint(id)?.let { reg ->
                val s = reg.spec
                buildString {
                    appendLine("蓝图：${s.id} — ${s.name}")
                    if (s.description.isNotBlank()) appendLine("说明：${s.description}")
                    if (s.guide.isNotBlank()) appendLine("用法：${s.guide}")
                    appendLine("操作数：${s.ops.size}")
                }.trimEnd()
            } ?: "未找到 \"$id\"。调用 $PRESET_LIST 查看有效编号。"
            listOf(UIMessagePart.Text(text))
        },
    )

    private fun presetApplyTool(
        draft: BoardDraftContext,
        catalog: BoardPresetCatalog,
        registeredModuleIds: Set<String>,
    ) = Tool(
        name = PRESET_APPLY,
        description = "按编号套用预置面板、视觉皮肤或蓝图，并按参数编译成看板操作。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("presetId") {
                        put("type", "string")
                        put("description", "预置、皮肤或蓝图的编号（支持别名）")
                    }
                    putJsonObject("panelId") {
                        put("type", "string")
                        put("description", "目标面板编号（不存在则新建；已存在且未锁定则原位替换）")
                    }
                    putJsonObject("title") {
                        put("type", "string")
                        put("description", "面板显示标题；不传则用预置名称")
                    }
                    putJsonObject("params") {
                        put("type", "object")
                        put("description", "参数值，以 board_preset_inspect 列出的为准")
                    }
                    putJsonObject("flags") {
                        put("type", "object")
                        put("description", "可选覆盖：pinned、dockOnly、tray、background、bare、collapsed、index")
                    }
                    putJsonObject("overrideState") {
                        put("type", "object")
                        put("description", "可选 state.merge 补丁，与预置一起原子应用")
                    }
                },
                required = listOf("presetId"),
            )
        },
        execute = { args ->
            val obj = args as? JsonObject ?: return@Tool listOf(UIMessagePart.Text("未应用：参数必须是对象。"))
            val presetId = (obj["presetId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (presetId.isEmpty()) return@Tool listOf(UIMessagePart.Text("未应用：缺少 presetId。"))
            val rawParams = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
            val flags = obj["flags"] as? JsonObject ?: JsonObject(emptyMap())
            val overrideState = obj["overrideState"] as? JsonObject

            // 1. Skin preset -> zero-data-loss ThemeMerge
            catalog.resolveSkin(presetId)?.let { reg ->
                val ops = buildList {
                    add(BoardOp.ThemeMerge(buildJsonObject { put("skinId", reg.spec.id) }))
                    if (overrideState != null && overrideState.isNotEmpty()) add(BoardOp.StateMerge(overrideState))
                }
                val result = draft.commitToDraft(ops)
                return@Tool listOf(UIMessagePart.Text(formatCommitResult("已套用皮肤 \"${reg.spec.id}\"。", result)))
            }

            // 2. Blueprint -> expand its ops + optional overrideState
            catalog.resolveBlueprint(presetId)?.let { reg ->
                val bpOps = try {
                    BoardOp.parseList(reg.spec.ops)
                } catch (e: BoardOpException) {
                    return@Tool listOf(UIMessagePart.Text("未应用：蓝图 \"${reg.spec.id}\" 无效：${e.message}"))
                }
                val ops = buildList {
                    addAll(bpOps)
                    if (overrideState != null && overrideState.isNotEmpty()) add(BoardOp.StateMerge(overrideState))
                }
                val result = draft.commitToDraft(ops)
                return@Tool listOf(UIMessagePart.Text(formatCommitResult("已套用蓝图 \"${reg.spec.id}\"。", result)))
            }

            // 3. Component / dock / tray / card / image preset
            val reg = catalog.resolvePreset(presetId)
                ?: return@Tool listOf(UIMessagePart.Text("未应用：未知预置 \"$presetId\"。调用 $PRESET_LIST 浏览编号。"))
            val compiled = try {
                BoardPresetCompiler.compile(reg.spec, rawParams, registeredModuleIds)
            } catch (e: BoardOpException) {
                return@Tool listOf(UIMessagePart.Text("未应用：${e.message}"))
            }

            val requestedPanelId = (obj["panelId"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val defaultPanelId = when (reg.spec.category) {
                "dock" -> "dock_main"
                "tray" -> "tray_${reg.spec.id.substringAfter('.')}"
                else -> reg.spec.id.replace('.', '_')
            }
            val panelId = requestedPanelId ?: defaultPanelId
            if (!BoardIdentifiers.isSafeAssetId(panelId)) {
                return@Tool listOf(UIMessagePart.Text("未应用：panelId \"$panelId\" 无效。"))
            }
            val title = (obj["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: displayName(reg.spec)

            fun flagBool(k: String, default: Boolean): Boolean =
                (flags[k] as? JsonPrimitive)?.booleanOrNull ?: default

            val pinned = flagBool("pinned", compiled.panelDefaults.pinned)
            val collapsed = flagBool("collapsed", compiled.panelDefaults.collapsed)
            val background = flagBool("background", compiled.panelDefaults.background)
            val bare = flagBool("bare", compiled.panelDefaults.bare)
            val dockOnly = flagBool("dockOnly", compiled.panelDefaults.dockOnly)
            val tray = flagBool("tray", compiled.panelDefaults.tray)
            val index = (flags["index"] as? JsonPrimitive)?.intOrNull

            val outcome = draft.transact { snapshot, _ ->
                val diagnostics = mutableListOf<BoardDiagnostic>()
                val entities = snapshot.state["_entities"] as? JsonObject
                // Warn if an entityId / anchorEntityId / focusEntityId param points to an entity not yet registered
                for (entityKey in listOf("entityId", "anchorEntityId", "focusEntityId")) {
                    val eid = (compiled.resolvedParams[entityKey] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    if (eid != null && (entities == null || eid !in entities)) {
                        val mergedEntities = overrideState?.get("_entities") as? JsonObject
                        if (mergedEntities == null || eid !in mergedEntities) {
                            diagnostics += BoardDiagnostic(
                                severity = BoardDiagnostic.Severity.WARNING,
                                code = "MISSING_ENTITY",
                                message = "参数 $entityKey=\"$eid\" 指向的实体还不在 state._entities 里；请调用 $ENTITY_UPSERT 补上它的资料。",
                                path = entityKey,
                            )
                        }
                    }
                }
                val exists = snapshot.panels.any { it.id == panelId }
                val ops = buildList {
                    if (compiled.themeDefaults.isNotEmpty()) {
                        add(BoardOp.ThemeMerge(compiled.themeDefaults))
                    }
                    if (exists) {
                        add(
                            BoardOp.PanelSet(
                                id = panelId,
                                title = title,
                                type = compiled.panelType,
                                content = compiled.content,
                                dock = compiled.dock.orEmpty(),
                                pinned = pinned,
                                collapsed = collapsed,
                                background = background,
                                bare = bare,
                                dockOnly = dockOnly,
                                tray = tray,
                                presetId = compiled.presetId,
                            )
                        )
                    } else {
                        add(
                            BoardOp.PanelAdd(
                                id = panelId,
                                title = title,
                                type = compiled.panelType,
                                content = compiled.content,
                                dock = compiled.dock,
                                index = index,
                                pinned = pinned,
                                collapsed = collapsed,
                                background = background,
                                bare = bare,
                                dockOnly = dockOnly,
                                tray = tray,
                                presetId = compiled.presetId,
                            )
                        )
                    }
                    if (overrideState != null && overrideState.isNotEmpty()) {
                        add(BoardOp.StateMerge(overrideState))
                    }
                }
                TransactPlan(ops = ops, value = exists, diagnostics = diagnostics)
            }

            val reply = when (outcome) {
                is TransactOutcome.Rejected -> "未应用：${outcome.reason}"
                is TransactOutcome.Committed -> {
                    val verb = if (outcome.value) "更新" else "创建"
                    formatDiagnostics("已${verb}面板 \"$panelId\"（预置 \"${compiled.presetId}\"）。", outcome.diagnostics)
                }
            }
            listOf(UIMessagePart.Text(reply))
        },
    )

    private fun entityUpsertTool(draft: BoardDraftContext) = Tool(
        name = ENTITY_UPSERT,
        description = "批量新建、合并或删除 state._entities 中的实体（人物、地点、物品、概念、组织等）。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("entities") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "object") }
                        put("description", "实体补丁数组，每项必须有 id；设 delete:true 删除该实体。avatar 填 asset:<名称>、HTTP(S) 图片地址或 base64 图片 data URI（会自动存成看板图片）。")
                    }
                },
                required = listOf("entities"),
            )
        },
        execute = { args ->
            val arr = ((args as? JsonObject)?.get("entities") as? JsonArray)
                ?: return@Tool listOf(UIMessagePart.Text("未应用：entities 必须是 JSON 数组。"))
            if (arr.isEmpty()) return@Tool listOf(UIMessagePart.Text("未应用：entities 数组为空。"))

            val availableAssets = draft.availableAssets()
            val availableIcons = draft.availableIcons()
            val outcome = draft.transact { snapshot, _ ->
                val diagnostics = mutableListOf<BoardDiagnostic>()
                val patchEntries = linkedMapOf<String, JsonElement>()
                val deletedIds = mutableSetOf<String>()

                for ((idx, item) in arr.withIndex()) {
                    val obj = item as? JsonObject
                        ?: throw BoardOpException("entities[$idx] 必须是对象")
                    val id = (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
                    if (!BoardIdentifiers.isSafeEntityId(id)) {
                        throw BoardOpException("entities[$idx] 的 id \"$id\" 无效")
                    }
                    if ((obj["delete"] as? JsonPrimitive)?.booleanOrNull == true) {
                        patchEntries[id] = JsonNull
                        deletedIds += id
                        continue
                    }
                    val normalized = linkedMapOf<String, JsonElement>()
                    normalized["id"] = JsonPrimitive(id)
                    var resolvedKind = (obj["kind"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.let { KIND_ALIASES[it] ?: it }
                        ?: ((snapshot.state["_entities"] as? JsonObject)?.get(id) as? JsonObject)
                            ?.get("kind")?.let { (it as? JsonPrimitive)?.contentOrNull }
                    for ((k, v) in obj) {
                        if (k == "delete") continue
                        when (k) {
                            "kind" -> {
                                val rawKind = (v as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                                val mapped = KIND_ALIASES[rawKind] ?: rawKind ?: "actor"
                                resolvedKind = mapped
                                normalized["kind"] = JsonPrimitive(mapped)
                            }
                            "faction" -> {
                                // Keep `group` as canonical while accepting `faction` alias cleanly
                                if ("group" !in obj) normalized["group"] = v
                                normalized["faction"] = v
                            }
                            "icon" -> {
                                val rawIcon = (v as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                                if (rawIcon.isNullOrEmpty()) {
                                    normalized["icon"] = v
                                } else {
                                    val (resolvedRef, found) = BoardIconPackValidator.resolveRef(rawIcon, availableIcons)
                                    if (found) {
                                        normalized["icon"] = JsonPrimitive(resolvedRef)
                                    } else {
                                        val fallback = BoardIconPackValidator.defaultIconForEntityKind(resolvedKind)
                                        normalized["icon"] = JsonPrimitive(fallback)
                                        diagnostics += BoardDiagnostic(
                                            severity = BoardDiagnostic.Severity.WARNING,
                                            code = "UNKNOWN_ICON",
                                            message = "实体 \"$id\" 的图标 \"$rawIcon\" 不存在，已改用 \"$fallback\"。可调用 $ASSET_LIST(includeIcons=true) 查看图标。",
                                            path = "_entities.$id.icon",
                                        )
                                    }
                                }
                            }
                            "avatar" -> {
                                val rawAvatar = (v as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
                                val dataUri = SAFE_AVATAR_DATA_URI.matchEntire(rawAvatar)
                                if (rawAvatar.isNotEmpty() && !rawAvatar.startsWith("asset:") && dataUri == null && !BoardIdentifiers.isWebImage(rawAvatar)) {
                                    throw BoardOpException("entities[$idx] 的 avatar 需为 asset:<名称>、HTTP(S) 图片地址或 base64 图片 data URI")
                                }
                                if (dataUri != null) {
                                    // Kept as a board image at full quality; state, revisions and prompts carry only its name.
                                    val bytes = runCatching { Base64.getMimeDecoder().decode(dataUri.groupValues[2]) }.getOrNull()
                                        ?.takeIf { it.isNotEmpty() }
                                        ?: throw BoardOpException("entities[$idx] 的头像 base64 无法解码")
                                    if (bytes.size > MAX_AVATAR_BYTES) {
                                        throw BoardOpException("entities[$idx] 的头像超过 ${MAX_AVATAR_BYTES / 1024} KB")
                                    }
                                    val extension = dataUri.groupValues[1].lowercase().let { if (it == "jpeg") "jpg" else it }
                                    val name = draft.stageAsset(extension, bytes)
                                    normalized["avatar"] = JsonPrimitive("asset:$name")
                                    diagnostics += BoardDiagnostic(
                                        severity = BoardDiagnostic.Severity.INFO,
                                        code = "AVATAR_SAVED",
                                        message = "实体 \"$id\" 的头像已存为看板图片 asset:$name。",
                                        path = "_entities.$id.avatar",
                                    )
                                    continue
                                }
                                if (rawAvatar.startsWith("asset:")) {
                                    val assetName = rawAvatar.removePrefix("asset:")
                                    if (assetName !in availableAssets) {
                                        diagnostics += BoardDiagnostic(
                                            severity = BoardDiagnostic.Severity.WARNING,
                                            code = "MISSING_ASSET",
                                            message = "实体 \"$id\" 的头像 \"$rawAvatar\" 不在已上传的图片里；请调用 $ASSET_LIST 核对。",
                                            path = "_entities.$id.avatar",
                                        )
                                    }
                                }
                                normalized["avatar"] = v
                            }
                            "color" -> {
                                val rawColor = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                                if (rawColor != null && rawColor.isNotBlank() && !BoardSafeCss.isValidValue(rawColor)) {
                                    throw BoardOpException("entities[$idx] 的 color 未通过安全 CSS 检查")
                                }
                                normalized["color"] = v
                            }
                            "childMap" -> {
                                BoardMap.validateChildMap(v, "entities[$idx]")
                                normalized["childMap"] = v
                            }
                            else -> normalized[k] = v
                        }
                    }
                    patchEntries[id] = JsonObject(normalized)
                }

                // Inform if deleted entities are still referenced in _relations
                if (deletedIds.isNotEmpty()) {
                    val rels = snapshot.state["_relations"] as? JsonArray
                    val dangling = rels?.count { r ->
                        val ro = r as? JsonObject ?: return@count false
                        val f = (ro["from"] as? JsonPrimitive)?.contentOrNull
                        val t = (ro["to"] as? JsonPrimitive)?.contentOrNull
                        f in deletedIds || t in deletedIds
                    } ?: 0
                    if (dangling > 0) {
                        diagnostics += BoardDiagnostic(
                            severity = BoardDiagnostic.Severity.INFO,
                            code = "DANGLING_RELATIONS",
                            message = "仍有 $dangling 条关系指向已删除的实体，显示时会隐藏。",
                        )
                    }
                }

                val patch = buildJsonObject { put("_entities", JsonObject(patchEntries)) }
                TransactPlan(
                    ops = listOf(BoardOp.StateMerge(patch)),
                    value = patchEntries.size,
                    diagnostics = diagnostics,
                )
            }

            val reply = when (outcome) {
                is TransactOutcome.Rejected -> "未应用：${outcome.reason}"
                is TransactOutcome.Committed -> formatDiagnostics("已写入 ${outcome.value} 个实体。", outcome.diagnostics)
            }
            listOf(UIMessagePart.Text(reply))
        },
    )

    private fun relationUpsertTool(draft: BoardDraftContext) = Tool(
        name = RELATION_UPSERT,
        description = "在 state._relations 中新建、更新或删除实体之间的关系。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("relations") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "object") }
                        put("description", "关系数组，每项为 {id?, from, to, label, value?, max?, color?, bidirectional?, summary?, hidden?, delete?}")
                    }
                },
                required = listOf("relations"),
            )
        },
        execute = { args ->
            val arr = ((args as? JsonObject)?.get("relations") as? JsonArray)
                ?: return@Tool listOf(UIMessagePart.Text("未应用：relations 必须是 JSON 数组。"))
            if (arr.isEmpty()) return@Tool listOf(UIMessagePart.Text("未应用：relations 数组为空。"))

            val outcome = draft.transact { snapshot, _ ->
                val diagnostics = mutableListOf<BoardDiagnostic>()
                val entities = snapshot.state["_entities"] as? JsonObject ?: JsonObject(emptyMap())
                val currentList = (snapshot.state["_relations"] as? JsonArray)
                    ?.mapNotNull { it as? JsonObject }
                    ?.toMutableList()
                    ?: mutableListOf()

                fun relationKey(obj: JsonObject): String {
                    val explicit = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim()
                    if (!explicit.isNullOrEmpty()) return "id:$explicit"
                    val f = (obj["from"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val t = (obj["to"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    val l = (obj["label"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    return "edge:$f|$t|$l"
                }

                for ((idx, raw) in arr.withIndex()) {
                    val obj = raw as? JsonObject ?: throw BoardOpException("relations[$idx] 必须是对象")
                    val from = (obj["from"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val to = (obj["to"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val label = (obj["label"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    val isDelete = (obj["delete"] as? JsonPrimitive)?.booleanOrNull == true

                    if (isDelete) {
                        currentList.removeAll { existing ->
                            (id.isNotEmpty() && (existing["id"] as? JsonPrimitive)?.contentOrNull == id) ||
                                (from.isNotEmpty() && to.isNotEmpty() &&
                                    (existing["from"] as? JsonPrimitive)?.contentOrNull == from &&
                                    (existing["to"] as? JsonPrimitive)?.contentOrNull == to &&
                                    (label.isEmpty() || (existing["label"] as? JsonPrimitive)?.contentOrNull == label))
                        }
                        continue
                    }

                    if (from.isEmpty() || to.isEmpty()) {
                        throw BoardOpException("relations[$idx] 需要非空的 \"from\" 和 \"to\"")
                    }
                    if (!BoardIdentifiers.isSafeEntityId(from) || !BoardIdentifiers.isSafeEntityId(to)) {
                        throw BoardOpException("relations[$idx] 的 from/to 实体编号无效")
                    }
                    if (id.isNotEmpty() && !BoardIdentifiers.isSafeEntityId(id)) {
                        throw BoardOpException("relations[$idx] 的关系编号 \"$id\" 无效")
                    }
                    val color = (obj["color"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (color != null && color.isNotBlank() && !BoardSafeCss.isValidValue(color)) {
                        throw BoardOpException("relations[$idx] 的 color 未通过安全 CSS 检查")
                    }
                    if (from !in entities) {
                        diagnostics += BoardDiagnostic(
                            severity = BoardDiagnostic.Severity.WARNING,
                            code = "MISSING_ENTITY",
                            message = "关系端点 \"$from\" 还不在 state._entities 里。",
                        )
                    }
                    if (to !in entities) {
                        diagnostics += BoardDiagnostic(
                            severity = BoardDiagnostic.Severity.WARNING,
                            code = "MISSING_ENTITY",
                            message = "关系端点 \"$to\" 还不在 state._entities 里。",
                        )
                    }

                    val existingIdx = currentList.indexOfFirst { existing ->
                        (id.isNotEmpty() && (existing["id"] as? JsonPrimitive)?.contentOrNull == id) ||
                            relationKey(existing) == relationKey(obj) ||
                            ((existing["from"] as? JsonPrimitive)?.contentOrNull == from &&
                                (existing["to"] as? JsonPrimitive)?.contentOrNull == to &&
                                (existing["label"] as? JsonPrimitive)?.contentOrNull == label)
                    }
                    val existingId = if (existingIdx >= 0) {
                        (currentList[existingIdx]["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    } else null
                    val canonicalId = id.ifEmpty {
                        existingId ?: "rel:${boardContentHash("$from|$to|$label").take(8)}"
                    }
                    val mergedMap = linkedMapOf<String, JsonElement>()
                    if (existingIdx >= 0) mergedMap.putAll(currentList[existingIdx])
                    mergedMap["id"] = JsonPrimitive(canonicalId)
                    for ((k, v) in obj) {
                        if (k == "delete") continue
                        if (v is JsonNull) mergedMap.remove(k) else mergedMap[k] = v
                    }
                    val mergedObj = JsonObject(mergedMap)
                    if (existingIdx >= 0) currentList[existingIdx] = mergedObj else currentList += mergedObj
                }

                val patch = buildJsonObject { put("_relations", JsonArray(currentList)) }
                TransactPlan(
                    ops = listOf(BoardOp.StateMerge(patch)),
                    value = currentList.size,
                    diagnostics = diagnostics,
                )
            }

            val reply = when (outcome) {
                is TransactOutcome.Rejected -> "未应用：${outcome.reason}"
                is TransactOutcome.Committed -> formatDiagnostics("已更新关系（共 ${outcome.value} 条）。", outcome.diagnostics)
            }
            listOf(UIMessagePart.Text(reply))
        },
    )

    private fun dockConfigureTool(
        draft: BoardDraftContext,
        catalog: BoardPresetCatalog,
        registeredModuleIds: Set<String>,
    ) = Tool(
        name = DOCK_CONFIGURE,
        description = "设置聊天状态条（dock）的样式、高度、场景标题，以及可选的 dock.* 预置。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("presetId") {
                        put("type", "string")
                        put("description", "可选的 dock.* 预置编号（如 dock.metrics_bar、dock.context_strip）")
                    }
                    putJsonObject("style") {
                        put("type", "string")
                        put("description", "可选 dockStyle：card、pill、glass 或 bare")
                    }
                    putJsonObject("height") {
                        put("description", "可选 dockHeight：\"auto\" 或 dp 数值（限制在 26..220）")
                    }
                    putJsonObject("interactive") {
                        put("type", "boolean")
                        put("description", "状态条里的按钮和标签是否直接响应点击")
                    }
                    putJsonObject("header") {
                        put("type", "object")
                        put("description", "可选的全屏场景标题 {title, subtitle}")
                    }
                    putJsonObject("params") {
                        put("type", "object")
                        put("description", "presetId 的参数")
                    }
                    putJsonObject("panelId") {
                        put("type", "string")
                        put("description", "目标状态条面板编号（默认 \"dock_main\"）")
                    }
                },
            )
        },
        execute = { args ->
            val obj = args as? JsonObject ?: JsonObject(emptyMap())
            val presetId = (obj["presetId"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val style = (obj["style"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            if (style != null && style !in VALID_DOCK_STYLES) {
                return@Tool listOf(UIMessagePart.Text("未应用：dock 样式 \"$style\" 无效（可选 card、pill、glass、bare）。"))
            }
            val heightEl = obj["height"]
            val resolvedHeight: JsonElement? = when (heightEl) {
                null, JsonNull -> null
                is JsonPrimitive -> {
                    if (heightEl.isString && heightEl.content.trim().equals("auto", ignoreCase = true)) {
                        JsonPrimitive("auto")
                    } else {
                        val n = heightEl.doubleOrNull?.takeIf { it.isFinite() }
                            ?: return@Tool listOf(UIMessagePart.Text("未应用：height 只能是 \"auto\" 或正数。"))
                        JsonPrimitive(n.roundToInt().coerceIn(BoardDockLayout.MIN_HEIGHT_DP, BoardDockLayout.MAX_HEIGHT_DP))
                    }
                }
                else -> return@Tool listOf(UIMessagePart.Text("未应用：height 只能是 \"auto\" 或数字。"))
            }
            val interactive = (obj["interactive"] as? JsonPrimitive)?.booleanOrNull
            val header = obj["header"] as? JsonObject
            val panelId = (obj["panelId"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "dock_main"
            if (!BoardIdentifiers.isSafeAssetId(panelId)) {
                return@Tool listOf(UIMessagePart.Text("未应用：panelId \"$panelId\" 无效。"))
            }

            val preset = presetId?.let {
                catalog.resolvePreset(it)?.spec
                    ?: return@Tool listOf(UIMessagePart.Text("未应用：未知状态条预置 \"$it\"。请调用 $PRESET_LIST(category=\"dock\")。"))
            }
            val compiled = preset?.let {
                try {
                    BoardPresetCompiler.compile(it, obj["params"] as? JsonObject ?: JsonObject(emptyMap()), registeredModuleIds)
                } catch (e: BoardOpException) {
                    return@Tool listOf(UIMessagePart.Text("未应用：${e.message}"))
                }
            }

            val themePatch = buildJsonObject {
                compiled?.themeDefaults?.forEach { (k, v) -> put(k, v) }
                style?.let { put("dockStyle", it) }
                resolvedHeight?.let { put("dockHeight", it) }
                interactive?.let { put("dockInteractive", it) }
                header?.let { put("header", it) }
            }

            if (compiled == null && themePatch.isEmpty()) {
                return@Tool listOf(UIMessagePart.Text("未应用：请至少传入 presetId、style、height、interactive、header 中的一项。"))
            }

            val outcome = draft.transact { snapshot, _ ->
                val ops = buildList {
                    if (themePatch.isNotEmpty()) add(BoardOp.ThemeMerge(themePatch))
                    if (preset != null && compiled != null) {
                        val exists = snapshot.panels.any { it.id == panelId }
                        val title = displayName(preset)
                        if (exists) {
                            add(
                                BoardOp.PanelSet(
                                    id = panelId,
                                    title = title,
                                    type = compiled.panelType,
                                    content = compiled.content,
                                    dock = compiled.dock.orEmpty(),
                                    pinned = true,
                                    dockOnly = true,
                                    collapsed = false,
                                    presetId = compiled.presetId,
                                )
                            )
                        } else {
                            add(
                                BoardOp.PanelAdd(
                                    id = panelId,
                                    title = title,
                                    type = compiled.panelType,
                                    content = compiled.content,
                                    dock = compiled.dock,
                                    index = 0,
                                    pinned = true,
                                    collapsed = false,
                                    background = false,
                                    bare = false,
                                    dockOnly = true,
                                    tray = false,
                                    presetId = compiled.presetId,
                                )
                            )
                        }
                    }
                }
                TransactPlan(ops = ops, value = Unit)
            }

            val reply = when (outcome) {
                is TransactOutcome.Rejected -> "未应用：${outcome.reason}"
                is TransactOutcome.Committed -> formatDiagnostics(
                    buildString {
                        append("已设置状态条")
                        if (compiled != null) append("，在面板 \"$panelId\" 上套用预置 \"${compiled.presetId}\"")
                        append("。")
                    },
                    outcome.diagnostics,
                )
            }
            listOf(UIMessagePart.Text(reply))
        },
    )

    private fun assetListTool(
        catalog: BoardPresetCatalog,
        assetSizes: Map<String, Long>,
    ) = Tool(
        name = ASSET_LIST,
        description = "列出已上传的看板图片（asset:<名称>）和已安装的离线图标包。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("includeIcons") {
                        put("type", "boolean")
                        put("description", "设为 true 时列出 iconPackId 里的图标编号（默认 core-map-v1）")
                    }
                    putJsonObject("iconPackId") {
                        put("type", "string")
                        put("description", "可选，要列出图标的图标包编号")
                    }
                },
            )
        },
        execute = { args ->
            val obj = args as? JsonObject ?: JsonObject(emptyMap())
            val includeIcons = (obj["includeIcons"] as? JsonPrimitive)?.booleanOrNull == true
            val packId = (obj["iconPackId"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: BoardIconPackValidator.RESERVED_BUILTIN_PACK
            val text = buildString {
                appendLine("已上传的看板图片：")
                if (assetSizes.isEmpty()) {
                    appendLine("  （无。不要编造 asset:<名称>；需要配图时用 image.pending_slot）")
                } else {
                    assetSizes.toSortedMap().forEach { (name, bytes) ->
                        val kb = ((bytes + 1023) / 1024).coerceAtLeast(1)
                        appendLine("  - asset:$name (${kb} KB)")
                    }
                }
                appendLine("图标包：")
                catalog.iconPacks.values.forEach { reg ->
                    appendLine("  - ${reg.spec.id}: ${reg.spec.name}（${reg.spec.icons.size} 个图标）")
                }
                if (includeIcons) {
                    val pack = catalog.resolveIconPack(packId)?.spec
                    if (pack == null) {
                        appendLine("未找到图标包 \"$packId\"。")
                    } else {
                        appendLine()
                        append(formatIconPackSummary(pack))
                    }
                }
            }.trimEnd()
            listOf(UIMessagePart.Text(text))
        },
    )

    private fun formatIconPackSummary(pack: BoardIconPackSpec): String = buildString {
        appendLine("图标包：${pack.id}（${pack.icons.size} 个图标，引用格式 \"${pack.id}/<iconId>\"）")
        val grouped = pack.icons.entries.groupBy { it.value.category }
        for (cat in listOf("unit", "place", "object", "signal")) {
            val items = grouped[cat].orEmpty()
            if (items.isNotEmpty()) {
                appendLine("  $cat: ${items.joinToString(", ") { it.key }}")
            }
        }
    }.trimEnd()

    /** A preset's name in the app's language, for panel titles the user sees. */
    private fun displayName(spec: BoardPresetSpec): String =
        BoardPresetCatalog.localize(spec.name, spec.description, spec.tags, spec.i18n).name

    private fun formatCommitResult(successPrefix: String, result: DraftCommitResult): String = when (result) {
        is DraftCommitResult.Failure -> "未应用：${result.reason}"
        is DraftCommitResult.Success -> formatDiagnostics(successPrefix, result.diagnostics)
    }

    internal fun formatDiagnostics(summary: String, diagnostics: List<BoardDiagnostic>): String {
        if (diagnostics.isEmpty()) return summary
        return buildString {
            appendLine(summary)
            diagnostics.forEach { d ->
                val tag = when (d.severity) {
                    BoardDiagnostic.Severity.ERROR -> "错误"
                    BoardDiagnostic.Severity.WARNING -> "警告"
                    BoardDiagnostic.Severity.INFO -> "提示"
                }
                appendLine("- $tag [${d.code}]：${d.message}")
            }
        }.trimEnd()
    }
}
