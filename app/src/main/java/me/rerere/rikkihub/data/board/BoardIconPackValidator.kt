package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * Dual-layer icon pack security validator & alias resolver.
 * Enforces strict 7-tag geometry whitelist, finite coordinate bounds, style token whitelist,
 * and a pure-Kotlin strict SVG subset normalizer (zero XXE, identical on JVM & Android).
 */
object BoardIconPackValidator {
    const val RESERVED_BUILTIN_PACK = "core-map-v1"
    const val MAX_ICON_PACK_BYTES = 512 * 1024
    const val MAX_ICON_PACK_DEPTH = 12
    const val MAX_ICONS_PER_PACK = 256
    const val MAX_SHAPES_PER_ICON = 32
    const val MAX_PATH_D_LENGTH = 4096
    const val MAX_PATH_COMMANDS = 128
    const val MAX_POLY_VERTICES = 128

    private val ALLOWED_TAGS = setOf("path", "circle", "rect", "line", "polyline", "polygon", "ellipse")
    private val STYLE_ATTRS = setOf(
        "fill",
        "stroke",
        "strokeWidth",
        "opacity",
        "fillOpacity",
        "strokeOpacity",
        "strokeDasharray",
        "strokeLinecap",
        "strokeLinejoin",
        "fillRule",
    )
    private val TAG_GEOM_ATTRS: Map<String, Set<String>> = mapOf(
        "path" to setOf("d"),
        "circle" to setOf("cx", "cy", "r"),
        "ellipse" to setOf("cx", "cy", "rx", "ry"),
        "rect" to setOf("x", "y", "width", "height", "rx", "ry"),
        "line" to setOf("x1", "y1", "x2", "y2"),
        "polyline" to setOf("points"),
        "polygon" to setOf("points"),
    )

    private val PATH_D_REGEX = Regex("^[MmLlHhVvCcSsQqTtAaZz0-9.,\\s+-]+$")
    private val PATH_CMD_REGEX = Regex("[MmLlHhVvCcSsQqTtAaZz]")
    private val POINTS_REGEX = Regex("^\\s*-?\\d+(?:\\.\\d+)?(?:[\\s,]+-?\\d+(?:\\.\\d+)?){3,255}\\s*$")
    private val NUMBER_TOKEN = Regex("-?\\d+(?:\\.\\d+)?")
    private val SEMANTIC_COLOR = Regex("^var\\(--rk-[a-z0-9-]+\\)$")
    private val DASHARRAY_REGEX = Regex("^\\d+(?:\\.\\d+)?(?:[\\s,]+\\d+(?:\\.\\d+)?){0,7}$")
    private val LINECAP_VALUES = setOf("round", "butt", "square")
    private val LINEJOIN_VALUES = setOf("round", "miter", "bevel")
    private val FILLRULE_VALUES = setOf("nonzero", "evenodd")
    private val CATEGORIES = setOf("unit", "place", "object", "signal")
    private val BADGES = setOf("circle", "rounded-square", "hex", "pill", "diamond", "triangle")

    /** Agent-tolerant alias table mapping common shorthand names to canonical `core-map-v1` icon IDs. */
    val ALIASES: Map<String, String> = mapOf(
        "hero" to "unit_self",
        "player" to "unit_self",
        "self" to "unit_self",
        "ally" to "unit_ally",
        "partner" to "unit_ally",
        "npc" to "unit_person",
        "person" to "unit_person",
        "char" to "unit_person",
        "character" to "unit_person",
        "npc_medic" to "unit_medic",
        "medic" to "unit_medic",
        "doctor" to "unit_medic",
        "npc_guard" to "unit_guard",
        "guard" to "unit_guard",
        "police" to "unit_guard",
        "npc_merchant" to "unit_vendor",
        "merchant" to "unit_vendor",
        "vendor" to "unit_vendor",
        "npc_scholar" to "unit_scholar",
        "scholar" to "unit_scholar",
        "analyst" to "unit_scholar",
        "enemy" to "unit_rival",
        "hostile" to "unit_rival",
        "boss" to "unit_rival",
        "rival" to "unit_rival",
        "mystery" to "unit_unknown",
        "unknown" to "unit_unknown",
        "house" to "place_building",
        "home" to "place_building",
        "room" to "place_building",
        "building" to "place_building",
        "town" to "place_settlement",
        "city" to "place_settlement",
        "village" to "place_settlement",
        "hospital" to "place_clinic",
        "clinic" to "place_clinic",
        "shop" to "place_store",
        "store" to "place_store",
        "market" to "place_store",
        "stairs_up" to "place_stairs_up",
        "up" to "place_stairs_up",
        "stairs_down" to "place_stairs_down",
        "down" to "place_stairs_down",
        "door" to "place_door",
        "exit" to "place_door",
        "entrance" to "place_door",
        "forest" to "place_woods",
        "park" to "place_woods",
        "tree" to "place_woods",
        "mountain" to "place_terrain",
        "hill" to "place_terrain",
        "water" to "place_water",
        "river" to "place_water",
        "lake" to "place_water",
        "chest" to "obj_box",
        "crate" to "obj_box",
        "box" to "obj_box",
        "bag" to "obj_bag",
        "key" to "obj_key",
        "card" to "obj_key",
        "pass" to "obj_key",
        "clue_doc" to "obj_document",
        "doc" to "obj_document",
        "document" to "obj_document",
        "letter" to "obj_document",
        "book" to "obj_book",
        "clue_magnify" to "obj_magnifier",
        "clue" to "obj_magnifier",
        "search" to "obj_magnifier",
        "potion" to "obj_medkit",
        "medkit" to "obj_medkit",
        "heal" to "obj_medkit",
        "phone" to "obj_device",
        "terminal" to "obj_device",
        "radio" to "obj_device",
        "camera" to "obj_camera",
        "quest" to "sig_star",
        "star" to "sig_star",
        "goal" to "sig_star",
        "target" to "sig_target",
        "alert" to "sig_alert",
        "warn" to "sig_alert",
        "danger" to "sig_danger",
        "hazard" to "sig_danger",
        "skull" to "sig_danger",
        "fire" to "sig_heat",
        "flame" to "sig_heat",
        "portal" to "sig_link",
        "warp" to "sig_link",
        "link" to "sig_link",
        "clock" to "sig_clock",
        "timer" to "sig_clock",
        "lock" to "sig_lock",
    )

    fun defaultIconForEntityKind(kind: String?): String = when (kind?.lowercase()) {
        "actor", "character" -> "$RESERVED_BUILTIN_PACK/unit_person"
        "location", "place" -> "$RESERVED_BUILTIN_PACK/place_pin"
        "item", "clue", "object" -> "$RESERVED_BUILTIN_PACK/obj_box"
        "group", "faction" -> "$RESERVED_BUILTIN_PACK/unit_group"
        else -> "$RESERVED_BUILTIN_PACK/sig_target"
    }

    /**
     * Resolves an icon reference (`"core-map-v1/hero"` or `"hero"`) against [availableIcons].
     * Returns pair `(normalizedRef, foundExactOrAlias)`.
     */
    fun resolveRef(
        rawRef: String,
        availableIcons: Map<String, Set<String>>,
        defaultPack: String = RESERVED_BUILTIN_PACK,
    ): Pair<String, Boolean> {
        val trimmed = rawRef.trim()
        if (trimmed.isEmpty()) return "$defaultPack/sig_target" to false
        val slash = trimmed.indexOf('/')
        val packId = if (slash > 0) trimmed.substring(0, slash) else defaultPack
        val rawIconId = if (slash > 0) trimmed.substring(slash + 1) else trimmed
        val packIcons = availableIcons[packId]
        if (packIcons != null && rawIconId in packIcons) {
            return "$packId/$rawIconId" to true
        }
        val alias = ALIASES[rawIconId.lowercase()]
        if (alias != null) {
            val builtinIcons = availableIcons[RESERVED_BUILTIN_PACK]
            if (builtinIcons == null || alias in builtinIcons) {
                return "$RESERVED_BUILTIN_PACK/$alias" to true
            }
        }
        return "$packId/$rawIconId" to false
    }

    /**
     * Validates and normalizes [pack]. Rejects reserved IDs when [allowReservedBuiltin] is false.
     * Any icon providing raw [BoardIconSpec.svg] is parsed via strict geometry subset parser into `shapes`
     * and `svg` is cleared so raw SVG markup is never written to disk.
     */
    fun validateAndNormalize(
        pack: BoardIconPackSpec,
        allowReservedBuiltin: Boolean = false,
    ): BoardIconPackSpec {
        if (!BoardIdentifiers.ICON_PACK_ID.matches(pack.id) || pack.id in BoardIdentifiers.RESERVED_JS_KEYS) {
            throw BoardPackException("invalid icon pack id \"${pack.id}\"")
        }
        if (!allowReservedBuiltin && pack.id == RESERVED_BUILTIN_PACK) {
            throw BoardPackException("cannot overwrite built-in icon pack \"$RESERVED_BUILTIN_PACK\"")
        }
        if (pack.name.isBlank()) {
            throw BoardPackException("icon pack \"${pack.id}\" is missing name")
        }
        val (_, _, width, height) = parseViewBox(pack.viewBox)
        if (!pack.defaultStrokeWidth.isFinite() || pack.defaultStrokeWidth < 0.25 || pack.defaultStrokeWidth > 4.0) {
            throw BoardPackException("icon pack \"${pack.id}\" defaultStrokeWidth out of range 0.25..4.0")
        }
        if (pack.icons.isEmpty()) {
            throw BoardPackException("icon pack \"${pack.id}\" has no icons")
        }
        if (pack.icons.size > MAX_ICONS_PER_PACK) {
            throw BoardPackException("icon pack \"${pack.id}\" exceeds $MAX_ICONS_PER_PACK icons")
        }
        val maxDim = maxOf(width, height)
        val normalizedIcons = linkedMapOf<String, BoardIconSpec>()
        for ((iconId, icon) in pack.icons) {
            if (!BoardIdentifiers.ICON_ID.matches(iconId) || iconId in BoardIdentifiers.RESERVED_JS_KEYS) {
                throw BoardPackException("invalid icon id \"$iconId\" in pack \"${pack.id}\"")
            }
            val category = icon.category.lowercase()
            if (category !in CATEGORIES) {
                throw BoardPackException("icon \"$iconId\" has invalid category \"${icon.category}\"")
            }
            val badge = icon.badge.lowercase()
            if (badge !in BADGES) {
                throw BoardPackException("icon \"$iconId\" has invalid badge \"${icon.badge}\"")
            }
            if (icon.color.isNotBlank() && !isValidIconColor(icon.color)) {
                throw BoardPackException("icon \"$iconId\" has unsafe color \"${icon.color}\"")
            }
            val rawShapes = if (!icon.svg.isNullOrBlank()) {
                parseStrictSvgShapes(icon.svg, "${pack.id}/$iconId")
            } else {
                icon.shapes
            }
            if (rawShapes.isEmpty() || rawShapes.size > MAX_SHAPES_PER_ICON) {
                throw BoardPackException("icon \"$iconId\" must have 1..$MAX_SHAPES_PER_ICON shapes")
            }
            val cleanShapes = rawShapes.mapIndexed { idx, shape ->
                validateShape(shape, maxDim, "${pack.id}/$iconId#$idx")
            }
            normalizedIcons[iconId] = icon.copy(
                category = category,
                badge = badge,
                color = icon.color.trim(),
                shapes = cleanShapes,
                svg = null,
            )
        }
        return pack.copy(
            viewBox = pack.viewBox.trim(),
            icons = normalizedIcons,
        )
    }

    fun parseViewBox(viewBox: String): DoubleArray {
        val parts = viewBox.trim().split(Regex("\\s+"))
        if (parts.size != 4) throw BoardPackException("invalid viewBox \"$viewBox\"")
        val nums = DoubleArray(4) { i ->
            parts[i].toDoubleOrNull()?.takeIf { it.isFinite() }
                ?: throw BoardPackException("invalid viewBox number in \"$viewBox\"")
        }
        if (nums[2] < 8.0 || nums[2] > 256.0 || nums[3] < 8.0 || nums[3] > 256.0) {
            throw BoardPackException("viewBox dimensions must be in 8..256: \"$viewBox\"")
        }
        return nums
    }

    private fun validateShape(shape: JsonObject, maxDim: Double, ref: String): JsonObject {
        val tag = (shape["tag"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()
            ?: throw BoardPackException("shape $ref missing tag")
        if (tag !in ALLOWED_TAGS) {
            throw BoardPackException("shape $ref uses forbidden tag \"$tag\"")
        }
        val geomAllowed = TAG_GEOM_ATTRS.getValue(tag)
        val minCoord = -2.0 * maxDim
        val maxCoord = 3.0 * maxDim

        for (key in shape.keys) {
            if (key == "tag") continue
            if (key !in geomAllowed && key !in STYLE_ATTRS) {
                throw BoardPackException("shape $ref uses forbidden attribute \"$key\"")
            }
        }

        fun reqNum(attr: String, positive: Boolean = false, nonNeg: Boolean = false): Double {
            val v = (shape[attr] as? JsonPrimitive)?.doubleOrNull
                ?: throw BoardPackException("shape $ref missing finite number \"$attr\"")
            if (!v.isFinite() || v < minCoord || v > maxCoord) {
                throw BoardPackException("shape $ref attribute \"$attr\" out of bounds")
            }
            if (positive && v <= 0.0) throw BoardPackException("shape $ref attribute \"$attr\" must be > 0")
            if (nonNeg && v < 0.0) throw BoardPackException("shape $ref attribute \"$attr\" must be >= 0")
            return v
        }

        fun optNum(attr: String, min: Double, max: Double): Double? {
            val el = shape[attr] ?: return null
            val v = (el as? JsonPrimitive)?.doubleOrNull
                ?: throw BoardPackException("shape $ref attribute \"$attr\" must be a number")
            if (!v.isFinite() || v < min || v > max) {
                throw BoardPackException("shape $ref attribute \"$attr\" out of range $min..$max")
            }
            return v
        }

        when (tag) {
            "path" -> {
                val d = (shape["d"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw BoardPackException("shape $ref missing path \"d\"")
                if (d.isBlank() || d.length > MAX_PATH_D_LENGTH) {
                    throw BoardPackException("shape $ref path \"d\" length invalid")
                }
                if (!PATH_D_REGEX.matches(d)) {
                    throw BoardPackException("shape $ref path \"d\" contains illegal characters")
                }
                if (PATH_CMD_REGEX.findAll(d).count() > MAX_PATH_COMMANDS) {
                    throw BoardPackException("shape $ref path \"d\" exceeds $MAX_PATH_COMMANDS commands")
                }
            }
            "circle" -> {
                reqNum("cx")
                reqNum("cy")
                reqNum("r", positive = true)
            }
            "ellipse" -> {
                reqNum("cx")
                reqNum("cy")
                reqNum("rx", positive = true)
                reqNum("ry", positive = true)
            }
            "rect" -> {
                reqNum("x")
                reqNum("y")
                reqNum("width", positive = true)
                reqNum("height", positive = true)
                if ("rx" in shape) reqNum("rx", nonNeg = true)
                if ("ry" in shape) reqNum("ry", nonNeg = true)
            }
            "line" -> {
                reqNum("x1")
                reqNum("y1")
                reqNum("x2")
                reqNum("y2")
            }
            "polyline", "polygon" -> {
                val pts = (shape["points"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw BoardPackException("shape $ref missing \"points\"")
                if (!POINTS_REGEX.matches(pts)) {
                    throw BoardPackException("shape $ref invalid \"points\"")
                }
                val coords = NUMBER_TOKEN.findAll(pts).map { it.value.toDouble() }.toList()
                if (coords.size % 2 != 0 || coords.size / 2 > MAX_POLY_VERTICES) {
                    throw BoardPackException("shape $ref invalid vertex count")
                }
                if (coords.any { !it.isFinite() || it < minCoord || it > maxCoord }) {
                    throw BoardPackException("shape $ref points out of bounds")
                }
            }
        }

        // Validate optional style attributes
        for (colorAttr in listOf("fill", "stroke")) {
            val el = shape[colorAttr] ?: continue
            val v = (el as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw BoardPackException("shape $ref \"$colorAttr\" must be string")
            if (!isValidIconColor(v)) {
                throw BoardPackException("shape $ref unsafe \"$colorAttr\": \"$v\"")
            }
        }
        optNum("strokeWidth", 0.25, 4.0)
        optNum("opacity", 0.0, 1.0)
        optNum("fillOpacity", 0.0, 1.0)
        optNum("strokeOpacity", 0.0, 1.0)
        shape["strokeDasharray"]?.let { el ->
            val v = (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?: throw BoardPackException("shape $ref strokeDasharray must be string")
            if (!DASHARRAY_REGEX.matches(v)) throw BoardPackException("shape $ref invalid strokeDasharray")
        }
        shape["strokeLinecap"]?.let { el ->
            val v = (el as? JsonPrimitive)?.contentOrNull
            if (v !in LINECAP_VALUES) throw BoardPackException("shape $ref invalid strokeLinecap")
        }
        shape["strokeLinejoin"]?.let { el ->
            val v = (el as? JsonPrimitive)?.contentOrNull
            if (v !in LINEJOIN_VALUES) throw BoardPackException("shape $ref invalid strokeLinejoin")
        }
        shape["fillRule"]?.let { el ->
            val v = (el as? JsonPrimitive)?.contentOrNull
            if (v !in FILLRULE_VALUES) throw BoardPackException("shape $ref invalid fillRule")
        }
        return shape
    }

    private fun isValidIconColor(raw: String): Boolean {
        val v = raw.trim()
        return v == "none" ||
            v == "currentColor" ||
            SEMANTIC_COLOR.matches(v) ||
            BoardSafeCss.isValidHexColor(v)
    }

    /**
     * Pure-Kotlin strict SVG subset parser covering only `<svg>`, `<g>`, and the 7 whitelisted geometry tags.
     * Pre-rejects DOCTYPE/ENTITY/processing-instructions and any disallowed tag or attribute (zero XXE, JVM + Android identical).
     */
    fun parseStrictSvgShapes(rawSvg: String, ref: String): List<JsonObject> {
        val lower = rawSvg.lowercase()
        if (lower.contains("<!doctype") || lower.contains("<!entity") || lower.contains("<?xml-stylesheet") || lower.contains("<![cdata[")) {
            throw BoardPackException("SVG $ref contains forbidden XML declaration or entity")
        }
        val stripped = rawSvg.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "").trim()
        val tagRegex = Regex("<\\s*(/?)\\s*([A-Za-z][A-Za-z0-9:_-]*)([^<>]*?)(/?)\\s*>")
        val attrRegex = Regex("([A-Za-z][A-Za-z0-9:_-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')")
        val numericAttrs = setOf("cx", "cy", "r", "rx", "ry", "x", "y", "width", "height", "x1", "y1", "x2", "y2", "strokeWidth", "opacity", "fillOpacity", "strokeOpacity")
        val kebabMap = mapOf(
            "stroke-width" to "strokeWidth",
            "fill-opacity" to "fillOpacity",
            "stroke-opacity" to "strokeOpacity",
            "stroke-dasharray" to "strokeDasharray",
            "stroke-linecap" to "strokeLinecap",
            "stroke-linejoin" to "strokeLinejoin",
            "fill-rule" to "fillRule",
        )
        val out = mutableListOf<JsonObject>()
        var sawSvg = false
        for (match in tagRegex.findAll(stripped)) {
            val isClosing = match.groupValues[1] == "/"
            val name = match.groupValues[2].lowercase()
            val rawAttrs = match.groupValues[3]
            if (isClosing) {
                if (name != "svg" && name != "g" && name !in ALLOWED_TAGS) {
                    throw BoardPackException("SVG $ref uses forbidden closing tag \"$name\"")
                }
                continue
            }
            if (name == "svg" || name == "g") {
                if (name == "svg") sawSvg = true
                // Ensure no event handlers or scripts on <svg>/<g>
                for (am in attrRegex.findAll(rawAttrs)) {
                    val attrName = am.groupValues[1].lowercase()
                    if (attrName.startsWith("on") || attrName == "style" || attrName == "href" || attrName == "xlink:href" || attrName == "transform") {
                        throw BoardPackException("SVG $ref uses forbidden attribute \"$attrName\" on <$name>")
                    }
                }
                continue
            }
            if (name !in ALLOWED_TAGS) {
                throw BoardPackException("SVG $ref uses forbidden tag \"<$name>\"")
            }
            val obj = buildJsonObject {
                put("tag", name)
                for (am in attrRegex.findAll(rawAttrs)) {
                    val rawKey = am.groupValues[1]
                    val mappedKey = kebabMap[rawKey.lowercase()] ?: rawKey
                    val value = am.groupValues[2].ifEmpty { am.groupValues[3] }
                    if (mappedKey in numericAttrs) {
                        val n = value.trim().toDoubleOrNull()
                            ?: throw BoardPackException("SVG $ref attribute \"$rawKey\" must be numeric")
                        put(mappedKey, n)
                    } else {
                        put(mappedKey, value)
                    }
                }
            }
            out += obj
            if (out.size > MAX_SHAPES_PER_ICON) {
                throw BoardPackException("SVG $ref exceeds $MAX_SHAPES_PER_ICON shapes")
            }
        }
        if (!sawSvg || out.isEmpty()) {
            throw BoardPackException("SVG $ref must be a valid <svg> containing geometry shapes")
        }
        return out
    }
}
