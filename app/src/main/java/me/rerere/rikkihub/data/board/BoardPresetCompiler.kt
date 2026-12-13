package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.util.Locale

data class CompiledPreset(
    val presetId: String,
    val panelType: BoardPanelType,
    val content: String,
    val dock: String?,
    val themeDefaults: JsonObject,
    val panelDefaults: BoardPresetPanelDefaults,
    val resolvedParams: Map<String, JsonElement>,
)

/**
 * Pure-AST compile-time expander for [BoardPresetSpec] and zero-bypass custom script scanner.
 *
 * Supported AST node:
 * `{"$ifParam": "<key>", "equals": <optional JsonElement>, "then": <JsonElement>, "else": <optional JsonElement>}`
 *
 * Supported placeholders:
 * - Exact primitive `"${params.<key>}"` -> substituted with the typed `JsonElement` (pruned when absent)
 * - Embedded `"prefix ${params.<key>} suffix"` -> string interpolation (HTML-escaped in `htmlTemplate`/`dockHtmlTemplate`)
 * - `${t.<key>}` -> the preset's localized text, filled in before everything else (see [localize])
 *
 * Zero string ternary parsing and zero dynamic `eval`.
 */
object BoardPresetCompiler {
    val VALID_PARAM_TYPES: Set<String> = setOf(
        "string", "entityid", "asset", "enum", "color", "boolean", "integer", "number", "array"
    )
    private val EXACT_PLACEHOLDER = Regex("^\\$\\{params\\.([A-Za-z0-9_]+)\\}$")
    private val INLINE_PLACEHOLDER = Regex("\\$\\{params\\.([A-Za-z0-9_]+)\\}")
    private val TEXT_PLACEHOLDER = Regex("\\$\\{t\\.([A-Za-z0-9_]+)\\}")
    private val FORBIDDEN_URL_SCHEME = Regex("^\\s*(?:https?:|javascript:|vbscript:|file:)", RegexOption.IGNORE_CASE)
    private val URL_BEARING_KEYS = setOf("src", "image", "avatar", "href", "url")

    /** Validates [rawParams] against [preset.params], applying defaults and normalizing `focalPoint` to `[0..1]`. */
    fun resolveParams(preset: BoardPresetSpec, rawParams: JsonObject): Map<String, JsonElement> {
        val resolved = linkedMapOf<String, JsonElement>()
        for ((key, spec) in preset.params) {
            val supplied = rawParams[key].takeUnless { it == null || it is JsonNull }
            val value = supplied ?: spec.default.takeUnless { it == null || it is JsonNull }
            if (value == null) {
                if (spec.required) throw BoardOpException("preset \"${preset.id}\" requires param \"$key\"")
                continue
            }
            val validated = validateParamValue(preset.id, key, spec, value)
            resolved[key] = validated
        }
        return resolved
    }

    private fun validateParamValue(
        presetId: String,
        key: String,
        spec: BoardPresetParamSpec,
        value: JsonElement,
    ): JsonElement {
        if (spec.enum.isNotEmpty() && value !in spec.enum) {
            throw BoardOpException("preset \"$presetId\" param \"$key\" must be one of ${spec.enum}")
        }
        return when (spec.type.lowercase()) {
            "string", "entityid", "asset", "enum" -> {
                val prim = value as? JsonPrimitive ?: throw BoardOpException("param \"$key\" must be a string")
                val str = prim.content
                if (spec.maxLength != null && str.length > spec.maxLength) {
                    throw BoardOpException("param \"$key\" exceeds maxLength ${spec.maxLength}")
                }
                if (spec.type.equals("entityId", ignoreCase = true) && str.isNotEmpty() && !BoardIdentifiers.isSafeEntityId(str)) {
                    throw BoardOpException("param \"$key\" has invalid entityId \"$str\"")
                }
                if (spec.pattern != null && str.isNotEmpty() && !Regex(spec.pattern).matches(str)) {
                    throw BoardOpException("param \"$key\" does not match expected format")
                }
                if (key in URL_BEARING_KEYS && FORBIDDEN_URL_SCHEME.containsMatchIn(str)) {
                    throw BoardOpException("param \"$key\" forbids external or script URLs")
                }
                JsonPrimitive(str)
            }
            "color" -> {
                val prim = value as? JsonPrimitive ?: throw BoardOpException("param \"$key\" must be a CSS color string")
                val str = prim.content.trim()
                if (str.isEmpty()) return JsonPrimitive("")
                val safe = BoardSafeCss.sanitizeValue(str)
                    ?: throw BoardOpException("param \"$key\" failed safeCss check: \"$str\"")
                JsonPrimitive(safe)
            }
            "boolean" -> {
                val b = (value as? JsonPrimitive)?.booleanOrNull
                    ?: throw BoardOpException("param \"$key\" must be a boolean")
                JsonPrimitive(b)
            }
            "integer" -> {
                val prim = value as? JsonPrimitive ?: throw BoardOpException("param \"$key\" must be an integer")
                val n = prim.longOrNull
                    ?: prim.doubleOrNull?.takeIf { it.isFinite() && it == kotlin.math.floor(it) }?.toLong()
                    ?: throw BoardOpException("param \"$key\" must be an integer")
                if (spec.min != null && n < spec.min) throw BoardOpException("param \"$key\" must be >= ${spec.min.toLong()}")
                if (spec.max != null && n > spec.max) throw BoardOpException("param \"$key\" must be <= ${spec.max.toLong()}")
                JsonPrimitive(n)
            }
            "number" -> {
                val n = (value as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
                    ?: throw BoardOpException("param \"$key\" must be a finite number")
                if (spec.min != null && n < spec.min) throw BoardOpException("param \"$key\" must be >= ${spec.min}")
                if (spec.max != null && n > spec.max) throw BoardOpException("param \"$key\" must be <= ${spec.max}")
                JsonPrimitive(n)
            }
            "array" -> {
                val arr = value as? JsonArray ?: throw BoardOpException("param \"$key\" must be an array")
                if (spec.maxItems != null && arr.size > spec.maxItems) {
                    throw BoardOpException("param \"$key\" exceeds maxItems ${spec.maxItems}")
                }
                if (key == "focalPoint" && arr.size == 2) {
                    val fx = (arr[0] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
                        ?: throw BoardOpException("focalPoint[0] must be a number")
                    val fy = (arr[1] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
                        ?: throw BoardOpException("focalPoint[1] must be a number")
                    val nx = (if (fx > 1.0) fx / 100.0 else fx).coerceIn(0.0, 1.0)
                    val ny = (if (fy > 1.0) fy / 100.0 else fy).coerceIn(0.0, 1.0)
                    JsonArray(listOf(JsonPrimitive(nx), JsonPrimitive(ny)))
                } else {
                    arr
                }
            }
            else -> throw BoardOpException("preset \"$presetId\" param \"$key\" has unsupported type \"${spec.type}\"")
        }
    }

    /**
     * [preset] with its `${t.<key>}` texts filled in from `i18n.<lang>.strings`: [locale]'s language first, then
     * English, then any language that has the key; a key no language has stays as written. Texts in HTML templates
     * are escaped.
     */
    fun localize(preset: BoardPresetSpec, locale: Locale = Locale.getDefault()): BoardPresetSpec {
        val texts = buildMap {
            preset.i18n.values.forEach { putAll(it.strings) }
            preset.i18n["en"]?.let { putAll(it.strings) }
            preset.i18n[locale.language.lowercase()]?.let { putAll(it.strings) }
        }

        fun fill(text: String, escape: Boolean): String = TEXT_PLACEHOLDER.replace(text) { m ->
            texts[m.groupValues[1]]?.let { if (escape) escapeHtml(it) else it } ?: m.value
        }

        fun fill(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> JsonObject(element.mapValues { fill(it.value) })
            is JsonArray -> JsonArray(element.map(::fill))
            is JsonPrimitive -> if (element.isString && element.content.contains("\${t.")) JsonPrimitive(fill(element.content, false)) else element
        }

        return preset.copy(
            template = preset.template?.let(::fill),
            dockFallback = preset.dockFallback?.let(::fill),
            htmlTemplate = preset.htmlTemplate?.let { fill(it, true) },
            dockHtmlTemplate = preset.dockHtmlTemplate?.let { fill(it, true) },
            params = preset.params.mapValues { (_, spec) -> spec.default?.let { spec.copy(default = fill(it)) } ?: spec },
        )
    }

    /** [preset] as written and as compiled in every language, for checks that must hold whatever the UI language. */
    private fun localizedVariants(preset: BoardPresetSpec): List<BoardPresetSpec> =
        (listOf(preset, localize(preset, Locale.ROOT)) + preset.i18n.keys.map { localize(preset, Locale.forLanguageTag(it)) }).distinct()

    /** Rejects external/script URLs in [preset]'s templates and param defaults, in every language. */
    fun checkPresetUrls(preset: BoardPresetSpec) {
        for (variant in localizedVariants(preset)) {
            variant.params.forEach { (name, spec) -> spec.default?.let { checkNoExternalUrls(it, "${variant.id}.params.$name.default") } }
            variant.template?.let { checkNoExternalUrls(it, variant.id) }
            variant.dockFallback?.let { checkNoExternalUrls(it, "${variant.id}.dockFallback") }
        }
    }

    /** Compiles [source] in [locale]'s language (see [localize]). */
    fun compile(
        source: BoardPresetSpec,
        rawParams: JsonObject = JsonObject(emptyMap()),
        registeredModuleIds: Set<String> = emptySet(),
        locale: Locale = Locale.getDefault(),
    ): CompiledPreset {
        val preset = localize(source, locale)
        val missingMods = preset.requires.modules.filter { it !in registeredModuleIds }
        if (missingMods.isNotEmpty()) {
            throw BoardOpException("preset \"${preset.id}\" requires unregistered module(s): ${missingMods.joinToString(", ")}")
        }
        val params = resolveParams(preset, rawParams)
        val panelType = when (preset.panelDefaults.type.lowercase()) {
            "free" -> BoardPanelType.FREE
            else -> BoardPanelType.COMPONENT
        }
        val content: String = when {
            panelType == BoardPanelType.FREE && !preset.htmlTemplate.isNullOrBlank() ->
                substituteHtmlTemplate(preset.htmlTemplate, params)
            preset.template != null -> {
                val expanded = expandAst(preset.template, params)
                    ?: throw BoardOpException("preset \"${preset.id}\" expanded to empty template")
                expanded.toString()
            }
            !preset.htmlTemplate.isNullOrBlank() -> substituteHtmlTemplate(preset.htmlTemplate, params)
            else -> throw BoardOpException("preset \"${preset.id}\" has neither template nor htmlTemplate")
        }
        val dock: String? = when {
            !preset.dockHtmlTemplate.isNullOrBlank() -> substituteHtmlTemplate(preset.dockHtmlTemplate, params)
            preset.dockFallback != null -> {
                val expanded = expandAst(preset.dockFallback, params)
                when {
                    expanded == null || expanded is JsonNull -> null
                    expanded is JsonPrimitive && expanded.isString -> expanded.content.takeIf { it.isNotBlank() }
                    else -> expanded.toString()
                }
            }
            else -> null
        }
        return CompiledPreset(
            presetId = preset.id,
            panelType = panelType,
            content = content,
            dock = dock,
            themeDefaults = preset.themeDefaults,
            panelDefaults = preset.panelDefaults,
            resolvedParams = params,
        )
    }

    /** Expands `$ifParam` AST nodes and `${params.*}` placeholders. Returns null when a node should be pruned. */
    fun expandAst(element: JsonElement, params: Map<String, JsonElement>): JsonElement? = when (element) {
        is JsonNull -> null
        is JsonPrimitive -> {
            if (!element.isString) return element
            val raw = element.content
            val exact = EXACT_PLACEHOLDER.matchEntire(raw)
            if (exact != null) {
                params[exact.groupValues[1]]
            } else if (raw.contains("\${params.")) {
                val replaced = INLINE_PLACEHOLDER.replace(raw) { m ->
                    val v = params[m.groupValues[1]]
                    if (v == null || v is JsonNull) "" else (v as? JsonPrimitive)?.content ?: v.toString()
                }
                JsonPrimitive(replaced)
            } else {
                element
            }
        }
        is JsonArray -> {
            val out = element.mapNotNull { expandAst(it, params) }
            JsonArray(out)
        }
        is JsonObject -> {
            val condParam = (element["\$ifParam"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (condParam != null) {
                val value = params[condParam]
                val equalsTarget = element["equals"]
                val matched = if (equalsTarget != null) {
                    value == equalsTarget
                } else {
                    isTruthy(value)
                }
                val branch = if (matched) element["then"] else element["else"]
                if (branch == null || branch is JsonNull) null else expandAst(branch, params)
            } else {
                val map = linkedMapOf<String, JsonElement>()
                for ((k, v) in element) {
                    val expanded = expandAst(v, params)
                    if (expanded != null && expanded !is JsonNull) {
                        map[k] = expanded
                    }
                }
                JsonObject(map)
            }
        }
    }

    private fun isTruthy(value: JsonElement?): Boolean = when (value) {
        null, JsonNull -> false
        is JsonPrimitive -> when {
            value.isString -> value.content.isNotBlank()
            value.booleanOrNull != null -> value.booleanOrNull == true
            value.doubleOrNull != null -> value.doubleOrNull != 0.0
            else -> true
        }
        is JsonArray -> value.isNotEmpty()
        is JsonObject -> value.isNotEmpty()
    }

    private fun substituteHtmlTemplate(template: String, params: Map<String, JsonElement>): String =
        INLINE_PLACEHOLDER.replace(template) { m ->
            val v = params[m.groupValues[1]]
            val raw = if (v == null || v is JsonNull) "" else (v as? JsonPrimitive)?.content ?: v.toString()
            escapeHtml(raw)
        }

    fun escapeHtml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    /**
     * Unconditional custom script scanner (never trusts self-declared `containsCustomScript: false`).
     * Scans:
     * 1. Every preset: `panelDefaults.type == "free"`, non-blank `htmlTemplate`/`dockHtmlTemplate`,
     *    non-JSON string `dockFallback`, and every recursive branch of `template`/`dockFallback` (incl. `$ifParam`)
     *    for `type == "html"` or non-blank `"html"` fields.
     * 2. Every blueprint: parses `ops` via [BoardOp.parseList] and inspects `PanelAdd`/`PanelSet`/`PanelReplace`
     *    for `FREE` type, raw HTML `dock` on `COMPONENT` panels, and stringified component JSON containing `type == "html"`.
     */
    fun scanScripts(envelope: BoardPackEnvelope): List<PackScriptPreview> {
        val previews = mutableListOf<PackScriptPreview>()
        for (preset in envelope.presets) {
            scanPresetScripts(preset, previews)
        }
        for (bp in envelope.blueprints) {
            scanBlueprintScripts(bp, previews)
        }
        return previews
    }

    fun presetContainsScript(preset: BoardPresetSpec): Boolean {
        val list = mutableListOf<PackScriptPreview>()
        scanPresetScripts(preset, list)
        return list.isNotEmpty()
    }

    /** Scans [preset] as written, then adds what only one of its languages' texts would bring in. */
    private fun scanPresetScripts(preset: BoardPresetSpec, out: MutableList<PackScriptPreview>) {
        val variants = localizedVariants(preset)
        scanPresetVariant(variants.first(), out)
        for (variant in variants.drop(1)) {
            val found = mutableListOf<PackScriptPreview>()
            scanPresetVariant(variant, found)
            found.forEach { p -> if (out.none { it.itemId == p.itemId && it.source == p.source }) out += p }
        }
    }

    private fun scanPresetVariant(preset: BoardPresetSpec, out: MutableList<PackScriptPreview>) {
        if (preset.panelDefaults.type.equals("free", ignoreCase = true)) {
            val src = preset.htmlTemplate ?: preset.template?.toString().orEmpty()
            out += PackScriptPreview("preset", preset.id, "${preset.name} (FREE panel)", src)
        } else if (!preset.htmlTemplate.isNullOrBlank()) {
            out += PackScriptPreview("preset", preset.id, "${preset.name} (htmlTemplate)", preset.htmlTemplate)
        }
        if (!preset.dockHtmlTemplate.isNullOrBlank()) {
            out += PackScriptPreview("preset", preset.id, "${preset.name} (dockHtmlTemplate)", preset.dockHtmlTemplate)
        }
        preset.params.values.mapNotNull { it.default }.forEach { defVal ->
            scanJsonTreeForHtml(defVal, "preset", preset.id, "${preset.name} (param default)", out)
        }
        preset.dockFallback?.let { dock ->
            if (dock is JsonPrimitive && dock.isString && dock.content.isNotBlank()) {
                val trimmed = dock.content.trim()
                if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                    out += PackScriptPreview("preset", preset.id, "${preset.name} (dock HTML)", dock.content)
                } else {
                    BoardPackCodec.checkRawLimits(trimmed, BoardLimits.PANEL_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
                    val parsed = runCatching { me.rerere.rikkihub.utils.JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
                    if (parsed == null) {
                        out += PackScriptPreview("preset", preset.id, "${preset.name} (dock HTML)", dock.content)
                    } else {
                        scanJsonTreeForHtml(parsed, "preset", preset.id, "${preset.name} (dock)", out)
                    }
                }
            } else {
                scanJsonTreeForHtml(dock, "preset", preset.id, "${preset.name} (dock)", out)
            }
        }
        preset.template?.let { tpl ->
            if (tpl is JsonPrimitive && tpl.isString && tpl.content.contains("\${params.")) {
                out += PackScriptPreview("preset", preset.id, "${preset.name} (dynamic root template)", tpl.content)
            } else {
                scanJsonTreeForHtml(tpl, "preset", preset.id, preset.name, out)
            }
        }
    }

    private fun scanBlueprintScripts(bp: BoardBlueprintSpec, out: MutableList<PackScriptPreview>) {
        val ops = try {
            BoardOp.parseList(bp.ops)
        } catch (e: BoardOpException) {
            throw BoardPackException("blueprint \"${bp.id}\" has invalid ops: ${e.message}")
        }
        val panelTypes = linkedMapOf<String, BoardPanelType>()
        for (op in ops) {
            when (op) {
                is BoardOp.PanelAdd -> {
                    panelTypes[op.id] = op.type
                    if (op.type == BoardPanelType.FREE) {
                        out += PackScriptPreview("blueprint", bp.id, "${bp.name} / ${op.id} (FREE)", op.content)
                    } else {
                        scanComponentBodyForHtml(op.content, "blueprint", bp.id, "${bp.name} / ${op.id}", out)
                    }
                    op.dock?.takeIf { it.isNotBlank() }?.let { dock ->
                        scanDockStringForHtml(dock, op.type, "blueprint", bp.id, "${bp.name} / ${op.id} (dock)", out)
                    }
                }
                is BoardOp.PanelSet -> {
                    val effectiveType = op.type ?: panelTypes[op.id] ?: BoardPanelType.COMPONENT
                    if (op.type != null) panelTypes[op.id] = op.type
                    if (effectiveType == BoardPanelType.FREE) {
                        out += PackScriptPreview("blueprint", bp.id, "${bp.name} / ${op.id} (FREE)", op.content.orEmpty())
                    } else if (op.content != null) {
                        scanComponentBodyForHtml(op.content, "blueprint", bp.id, "${bp.name} / ${op.id}", out)
                    }
                    op.dock?.takeIf { it.isNotBlank() }?.let { dock ->
                        scanDockStringForHtml(dock, effectiveType, "blueprint", bp.id, "${bp.name} / ${op.id} (dock)", out)
                    }
                }
                is BoardOp.PanelReplace -> {
                    val effectiveType = panelTypes[op.id]
                    if (effectiveType == BoardPanelType.FREE || effectiveType == null) {
                        out += PackScriptPreview("blueprint", bp.id, "${bp.name} / ${op.id} (replace)", op.new)
                    }
                }
                else -> Unit
            }
        }
        // Simulate full op batch to defeat split-token panel.replace smuggling (P0 Vector A).
        val simBlobs = mutableMapOf<String, String>()
        val simResult = runCatching { BoardSnapshot().apply(ops) { simBlobs.getValue(it) } }
        val simulated = simResult.getOrNull()
        if (simulated != null) {
            simBlobs += simulated.newBlobs
            for (panel in simulated.snapshot.panels) {
                val body = simBlobs[panel.contentHash].orEmpty()
                if (panel.type == BoardPanelType.FREE) {
                    if (out.none { it.itemId == bp.id && it.source == body }) {
                        out += PackScriptPreview("blueprint", bp.id, "${bp.name} / ${panel.id} (FREE)", body)
                    }
                } else {
                    val postOut = mutableListOf<PackScriptPreview>()
                    scanComponentBodyForHtml(body, "blueprint", bp.id, "${bp.name} / ${panel.id} (post-apply)", postOut)
                    postOut.forEach { p -> if (out.none { it.itemId == p.itemId && it.source == p.source }) out += p }
                }
                panel.dockHash?.let { simBlobs[it] }?.takeIf { it.isNotBlank() }?.let { dock ->
                    val dockOut = mutableListOf<PackScriptPreview>()
                    scanDockStringForHtml(dock, panel.type, "blueprint", bp.id, "${bp.name} / ${panel.id} (dock post-apply)", dockOut)
                    dockOut.forEach { p -> if (out.none { it.itemId == p.itemId && it.source == p.source }) out += p }
                }
            }
        } else {
            // Blueprint patches pre-existing panels not created in the same batch: conservatively flag any panel.replace.
            ops.filterIsInstance<BoardOp.PanelReplace>().forEach { rep ->
                if (out.none { it.itemId == bp.id && it.source == rep.new }) {
                    out += PackScriptPreview("blueprint", bp.id, "${bp.name} / ${rep.id} (replace)", rep.new)
                }
            }
        }
    }

    private fun scanDockStringForHtml(
        dock: String,
        panelType: BoardPanelType,
        itemKind: String,
        itemId: String,
        title: String,
        out: MutableList<PackScriptPreview>,
    ) {
        val trimmed = dock.trim()
        if (panelType == BoardPanelType.FREE || (!trimmed.startsWith("{") && !trimmed.startsWith("["))) {
            out += PackScriptPreview(itemKind, itemId, title, dock)
            return
        }
        BoardPackCodec.checkRawLimits(trimmed, BoardLimits.PANEL_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
        val parsed = runCatching { me.rerere.rikkihub.utils.JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
        if (parsed == null) {
            out += PackScriptPreview(itemKind, itemId, title, dock)
        } else {
            scanJsonTreeForHtml(parsed, itemKind, itemId, title, out)
        }
    }

    private fun scanComponentBodyForHtml(
        content: String,
        itemKind: String,
        itemId: String,
        title: String,
        out: MutableList<PackScriptPreview>,
    ) {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return
        BoardPackCodec.checkRawLimits(trimmed, BoardLimits.PANEL_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
        val parsed = runCatching { me.rerere.rikkihub.utils.JsonInstant.parseToJsonElement(trimmed) }.getOrNull()
        if (parsed == null) {
            // Unparseable non-JSON string in a COMPONENT body cannot be safely proven script-free.
            out += PackScriptPreview(itemKind, itemId, "$title (non-JSON body)", content)
            return
        }
        scanJsonTreeForHtml(parsed, itemKind, itemId, title, out)
    }

    private fun scanJsonTreeForHtml(
        element: JsonElement,
        itemKind: String,
        itemId: String,
        title: String,
        out: MutableList<PackScriptPreview>,
    ) {
        when (element) {
            is JsonArray -> element.forEach { scanJsonTreeForHtml(it, itemKind, itemId, title, out) }
            is JsonObject -> {
                val typeEl = element["type"]
                val typeStr = (typeEl as? JsonPrimitive)?.takeIf { it.isString }?.content
                val hasHtmlKey = element.containsKey("html") && element["html"] != JsonNull &&
                    !((element["html"] as? JsonPrimitive)?.takeIf { it.isString }?.content.isNullOrBlank() && element["html"] is JsonPrimitive)
                val dynamicType = (typeStr != null && typeStr.contains("\${params.")) || (typeEl != null && typeEl !is JsonPrimitive)
                if (typeStr.equals("html", ignoreCase = true) || hasHtmlKey || dynamicType) {
                    val src = (element["html"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: element.toString()
                    out += PackScriptPreview(itemKind, itemId, "$title (html/dynamic node)", src)
                }
                element.values.forEach { scanJsonTreeForHtml(it, itemKind, itemId, title, out) }
            }
            else -> Unit
        }
    }

    /** Rejects external/script URLs (`http(s):`, `javascript:`, `file:`) embedded in preset template trees. */
    fun checkNoExternalUrls(element: JsonElement, ref: String) {
        when (element) {
            is JsonArray -> element.forEach { checkNoExternalUrls(it, ref) }
            is JsonObject -> {
                for ((k, v) in element) {
                    if (k in URL_BEARING_KEYS && v is JsonPrimitive && v.isString && FORBIDDEN_URL_SCHEME.containsMatchIn(v.content)) {
                        throw BoardPackException("$ref contains forbidden external/script URL in \"$k\"")
                    }
                    checkNoExternalUrls(v, ref)
                }
            }
            else -> Unit
        }
    }
}
