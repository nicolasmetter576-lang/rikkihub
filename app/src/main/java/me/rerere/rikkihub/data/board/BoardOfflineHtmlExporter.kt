package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkihub.utils.JsonInstant

data class ExportSanitizedPayload(
    val payload: JsonObject,
    val omittedFreePanelTitles: List<String> = emptyList(),
)

/**
 * Pure-Kotlin builder for self-contained offline single-page board HTML exports (E6).
 *
 * Security invariants (P0-1, P0-7, P1-7, P2):
 * - Asset load order is parsed directly from `assets/board/board.html` rather than duplicated.
 * - Strict offline CSP blocks all network origins (`default-src 'none'`).
 * - Trusted APK JS is embedded verbatim (never regex-munged for `</`).
 * - Untrusted JSON payloads and icon packs escape `<`, `>`, U+2028, and U+2029 so no data can
 *   break out of its inline `<script>` tag.
 * - When `!revealHidden`, raw `FREE` HTML/script panels are omitted so GM secrets cannot leak.
 */
object BoardOfflineHtmlExporter {
    const val OFFLINE_CSP =
        "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; media-src data:; font-src data:; frame-src about: data:"

    private val LINK_TAG_REGEX = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val SCRIPT_TAG_REGEX = Regex("<script\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val REL_ATTR_REGEX = Regex("""\brel\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val HREF_ATTR_REGEX = Regex("""\bhref\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val SRC_ATTR_REGEX = Regex("""\bsrc\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)

    private const val OMITTED_FREE_PANEL_NOTICE_CONTENT =
        """{"type":"text","style":"muted small","text":"以玩家视角导出离线网页时已省略此自由面板。如需查看，请切换到主持人视角后重新导出。"}"""

    /**
     * Parses stylesheet and script relative asset paths in exact load order from `assets/board/board.html`.
     */
    fun parseBoardHtmlAssetOrder(boardHtml: String): Pair<List<String>, List<String>> {
        val cssPaths = mutableListOf<String>()
        for (match in LINK_TAG_REGEX.findAll(boardHtml)) {
            val tag = match.value
            val rel = attrValue(tag, REL_ATTR_REGEX)?.lowercase().orEmpty()
            if (!rel.split(Regex("\\s+")).contains("stylesheet")) continue
            val href = attrValue(tag, HREF_ATTR_REGEX)?.trim().orEmpty()
            if (isSafeRelativeAssetPath(href)) cssPaths += href
        }
        val jsPaths = mutableListOf<String>()
        for (match in SCRIPT_TAG_REGEX.findAll(boardHtml)) {
            val src = attrValue(match.value, SRC_ATTR_REGEX)?.trim().orEmpty()
            if (isSafeRelativeAssetPath(src)) jsPaths += src
        }
        return cssPaths to jsPaths
    }

    /**
     * Prepares a viewer-filtered payload for offline HTML embedding: strips host token, forces
     * `offline=true`, `paused=true`, `ambientEnabled=false`, attaches `inlineAssets`, and omits
     * raw `FREE` panel source when `!revealHidden` (P0-1).
     */
    fun sanitizePayloadForOfflineExport(
        payload: JsonObject,
        revealHidden: Boolean,
        inlineAssets: Map<String, String>,
        omitEntityIds: Set<String> = emptySet(),
    ): ExportSanitizedPayload {
        val omittedTitles = mutableListOf<String>()
        val entries = LinkedHashMap<String, JsonElement>(payload.size + 5)
        for ((k, v) in payload) {
            if (k == "token") continue
            entries[k] = v
        }
        entries["offline"] = JsonPrimitive(true)
        entries["paused"] = JsonPrimitive(true)
        entries["ambientEnabled"] = JsonPrimitive(false)
        entries["revealHidden"] = JsonPrimitive(revealHidden)
        entries["inlineAssets"] = JsonObject(inlineAssets.mapValues { JsonPrimitive(it.value) })

        if (!revealHidden) {
            val rawPanels = entries["panels"] as? JsonArray
            if (rawPanels != null) {
                val filteredPanels = mutableListOf<JsonElement>()
                for (el in rawPanels) {
                    val panel = el as? JsonObject
                    if (panel == null) {
                        filteredPanels += el
                        continue
                    }
                    val type = (panel["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (type.equals("FREE", ignoreCase = true)) {
                        val title = (panel["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                            ?: (panel["id"] as? JsonPrimitive)?.contentOrNull
                            ?: "panel"
                        omittedTitles += title
                        val dockOnly = (panel["dockOnly"] as? JsonPrimitive)?.booleanOrNull == true
                        val background = (panel["background"] as? JsonPrimitive)?.booleanOrNull == true
                        if (!dockOnly && !background) {
                            val replacement = LinkedHashMap<String, JsonElement>(panel.size)
                            for ((pk, pv) in panel) {
                                replacement[pk] = pv
                            }
                            replacement["type"] = JsonPrimitive("COMPONENT")
                            replacement["content"] = JsonPrimitive(OMITTED_FREE_PANEL_NOTICE_CONTENT)
                            replacement["dock"] = JsonNull
                            filteredPanels += JsonObject(replacement)
                        }
                    } else {
                        filteredPanels += panel
                    }
                }
                entries["panels"] = JsonArray(filteredPanels)
            }

            if (omitEntityIds.isNotEmpty()) {
                val rawState = entries["state"] as? JsonObject
                if (rawState != null) {
                    val nextState = LinkedHashMap<String, JsonElement>(rawState.size)
                    for ((sk, sv) in rawState) {
                        nextState[sk] = sv
                    }
                    val entitiesObj = nextState["_entities"] as? JsonObject
                    if (entitiesObj != null && entitiesObj.keys.any { it in omitEntityIds }) {
                        nextState["_entities"] = JsonObject(entitiesObj.filterKeys { it !in omitEntityIds })
                    }
                    val relationsArr = nextState["_relations"] as? JsonArray
                    if (relationsArr != null) {
                        val keptRelations = relationsArr.filter { relEl ->
                            val rel = relEl as? JsonObject ?: return@filter true
                            val from = (rel["from"] as? JsonPrimitive)?.contentOrNull
                            val to = (rel["to"] as? JsonPrimitive)?.contentOrNull
                            from !in omitEntityIds && to !in omitEntityIds
                        }
                        if (keptRelations.size != relationsArr.size) {
                            nextState["_relations"] = JsonArray(keptRelations)
                        }
                    }
                    entries["state"] = JsonObject(nextState)
                }
            }
        }

        return ExportSanitizedPayload(
            payload = JsonObject(entries),
            omittedFreePanelTitles = omittedTitles,
        )
    }

    /**
     * Escapes serialized JSON so it can be embedded safely inside a `<script>` block without
     * risking `</script>`, `<!--`, or JS line-separator syntax breaks (P0-7).
     */
    fun escapeJsonForInlineScript(rawJson: String): String = buildString(rawJson.length + 16) {
        for (ch in rawJson) {
            when (ch) {
                '<' -> append("\\u003c")
                '>' -> append("\\u003e")
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> append(ch)
            }
        }
    }

    fun escapeHtmlText(text: String): String = buildString(text.length + 16) {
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

    fun buildHtml(
        title: String,
        sanitizedPayload: JsonObject,
        cssFiles: List<Pair<String, String>>,
        jsFiles: List<Pair<String, String>>,
        iconPacksJson: String,
        exportedAtIso: String,
    ): String {
        val safeTitle = escapeHtmlText(title.ifBlank { "Board" })
        val payloadJson = escapeJsonForInlineScript(
            JsonInstant.encodeToString(JsonObject.serializer(), sanitizedPayload)
        )
        val safeIconPacksJson = escapeJsonForInlineScript(iconPacksJson.ifBlank { "{}" })
        val metaJson = escapeJsonForInlineScript(
            JsonInstant.encodeToString(
                JsonObject.serializer(),
                JsonObject(
                    mapOf(
                        "title" to JsonPrimitive(title.ifBlank { "Board" }),
                        "exportedAt" to JsonPrimitive(exportedAtIso),
                    )
                ),
            )
        )

        return buildString(64 * 1024) {
            appendLine("<!DOCTYPE html>")
            appendLine("<html>")
            appendLine("<head>")
            appendLine("<meta charset=\"utf-8\">")
            appendLine("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, maximum-scale=1\">")
            appendLine("<meta http-equiv=\"Content-Security-Policy\" content=\"$OFFLINE_CSP\">")
            appendLine("<title>$safeTitle</title>")
            for ((name, css) in cssFiles) {
                append("<style data-asset=\"")
                append(escapeHtmlText(name))
                appendLine("\">")
                appendLine(css)
                appendLine("</style>")
            }
            appendLine(
                "<style>" +
                    ".rk-export-meta{display:flex;align-items:baseline;justify-content:space-between;gap:8px;" +
                    "padding:6px 10px;margin:0 0 10px;border-radius:var(--rk-card-radius,10px);" +
                    "background:var(--rk-surface);border:1px solid color-mix(in srgb,var(--rk-fg) 8%,transparent);" +
                    "color:var(--rk-muted);font-size:11.5px;line-height:1.4}" +
                    ".rk-export-meta-title{color:var(--rk-fg);font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}" +
                    ".rk-export-meta-time{flex-shrink:0;font-variant-numeric:tabular-nums}" +
                    "</style>"
            )
            appendLine("<script>window.RkBoardHost={post:function(){}};</script>")
            for ((name, js) in jsFiles) {
                append("<script data-asset=\"")
                append(escapeHtmlText(name))
                appendLine("\">")
                appendLine(js)
                appendLine("</script>")
            }
            appendLine("</head>")
            appendLine("<body>")
            appendLine("<script>")
            appendLine("(function(){")
            appendLine("var ICON_PACKS=$safeIconPacksJson;")
            appendLine("var PAYLOAD=$payloadJson;")
            appendLine("var EXPORT_META=$metaJson;")
            appendLine("if(window.rkBoardIcons&&typeof rkBoardIcons.loadPacks===\"function\"){rkBoardIcons.loadPacks(ICON_PACKS);}")
            appendLine("if(window.rkBoard){")
            appendLine("if(typeof rkBoard.setPaused===\"function\")rkBoard.setPaused(true);")
            appendLine("rkBoard.render(PAYLOAD);")
            appendLine("if(typeof rkBoard.setPaused===\"function\")rkBoard.setPaused(true);")
            appendLine("}")
            appendLine("if(document.body&&(EXPORT_META.title||EXPORT_META.exportedAt)){")
            appendLine("var bar=document.createElement(\"div\");bar.className=\"rk-export-meta\";")
            appendLine("var t=document.createElement(\"span\");t.className=\"rk-export-meta-title\";t.textContent=EXPORT_META.title||\"\";bar.appendChild(t);")
            appendLine("if(EXPORT_META.exportedAt){var tm=document.createElement(\"span\");tm.className=\"rk-export-meta-time\";tm.textContent=EXPORT_META.exportedAt;bar.appendChild(tm);}")
            appendLine("document.body.insertBefore(bar,document.body.firstChild);")
            appendLine("}")
            appendLine("})();")
            appendLine("</script>")
            appendLine("</body>")
            appendLine("</html>")
        }
    }

    private fun attrValue(tag: String, regex: Regex): String? {
        val m = regex.find(tag) ?: return null
        return m.groupValues[1].ifEmpty { m.groupValues[2] }.takeIf { it.isNotEmpty() }
    }

    private fun isSafeRelativeAssetPath(path: String): Boolean {
        if (path.isEmpty()) return false
        if (path.startsWith("/") || path.startsWith("http://", true) || path.startsWith("https://", true) || path.startsWith("//")) {
            return false
        }
        if (path.contains("..") || path.contains('\\')) return false
        return true
    }
}
