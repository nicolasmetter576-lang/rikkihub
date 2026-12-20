package me.rerere.tavern.card

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.tavern.worldinfo.WI_DEFAULT_DEPTH
import me.rerere.tavern.worldinfo.WI_DEFAULT_WEIGHT
import me.rerere.tavern.worldinfo.WorldInfoBook
import me.rerere.tavern.worldinfo.WorldInfoCodec
import me.rerere.tavern.worldinfo.WorldInfoEntry
import me.rerere.tavern.worldinfo.WorldInfoLogic
import me.rerere.tavern.worldinfo.WorldInfoPosition
import me.rerere.tavern.worldinfo.isJsTruthy

/**
 * 卡内世界书（`character_book`）与世界书文件之间的转换，照 `ST:public/scripts/world-info.js` 的
 * `convertCharacterBook` 和 `ST:src/endpoints/characters.js` 的 `convertWorldInfoToCharacterBook`。
 *
 * 转进来：每条卡内条目变成一条酒馆条目，卡内 `extensions` 里能对上的键（`position`、`depth`、`probability` ...）落到酒馆字段，
 * `extensions` 整体也保留在条目的 `extra` 里，原书除 `entries` 外的书级元数据放进书的 `extra["originalData"]`。
 */
object CharacterBooks {
    /** 卡内世界书 → 世界书文件；条目按 `id`（缺省取下标）升序。 */
    fun toWorldInfo(characterBook: JsonObject): WorldInfoBook {
        val source = characterBook["entries"] as? JsonArray ?: JsonArray(emptyList())
        val indices = source.indices.filter { source[it] is JsonObject }
        val lastByUid = mutableMapOf<Int, Int>()
        val rows = indices.mapIndexed { index, offset ->
            val entry = source[offset] as JsonObject
            val uid = idOf(entry, index)
            val key = ((entry["extensions"] as? JsonObject)?.get(BOOK_KEY) as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
            val decoded = WorldInfoCodec.decodeEntry(convertEntry(entry, uid, index), uid)
            if (key == null && decoded.scriptBinding == null) lastByUid[uid] = index
            key to decoded
        }
        // Unmarked duplicates in character cards have always used the last row.
        val active = rows.indices.filter { index ->
            val (key, row) = rows[index]
            key != null || row.scriptBinding != null || lastByUid[row.uid] == index
        }
        val book = WorldInfoCodec.importEntries(active.map(rows::get), active.map(indices::get))
        val name = (characterBook["name"] as? JsonPrimitive)?.contentOrNull
        val description = (characterBook["description"] as? JsonPrimitive)?.contentOrNull
        return book.copy(
            entries = book.entries.sortedBy { book.entryOrigins[it.uid]?.uid ?: it.uid },
            name = name,
            description = description,
            extra = JsonObject((characterBook - setOf("entries", "name", "description")) +
                ("originalData" to JsonObject(characterBook - "entries"))),
        )
    }

    private fun idOf(entry: JsonObject, index: Int): Int {
        val id = entry["id"] as? JsonPrimitive ?: return index
        if (id is JsonNull) return index
        return id.contentOrNull?.toDoubleOrNull()?.toInt() ?: index
    }

    private fun convertEntry(e: JsonObject, uid: Int, index: Int): JsonObject {
        val ext = e["extensions"] as? JsonObject ?: JsonObject(emptyMap())
        fun e2(k: String): JsonElement? = ext[k]?.takeIf { it !is JsonNull }
        fun truthy(el: JsonElement?): Boolean = el.isJsTruthy()
        val position = e2("position") ?: JsonPrimitive(
            if ((e["position"] as? JsonPrimitive)?.contentOrNull == "before_char") WorldInfoPosition.BEFORE else WorldInfoPosition.AFTER,
        )
        val comment = (e["comment"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull ?: ""
        val out = LinkedHashMap<String, JsonElement>()
        out["uid"] = JsonPrimitive(uid)
        out["key"] = e["keys"] ?: JsonArray(emptyList())
        out["keysecondary"] = (e["secondary_keys"]?.takeIf { truthy(it) }) ?: JsonArray(emptyList())
        out["comment"] = JsonPrimitive(comment)
        out["content"] = e["content"] ?: JsonPrimitive("")
        out["constant"] = JsonPrimitive(truthy(e["constant"]))
        out["selective"] = JsonPrimitive(truthy(e["selective"]))
        out["order"] = e["insertion_order"] ?: JsonPrimitive(100)
        out["position"] = position
        out["excludeRecursion"] = e2("exclude_recursion") ?: JsonPrimitive(false)
        out["preventRecursion"] = e2("prevent_recursion") ?: JsonPrimitive(false)
        out["delayUntilRecursion"] = e2("delay_until_recursion") ?: JsonPrimitive(false)
        out["disable"] = JsonPrimitive(!truthy(e["enabled"]))
        out["addMemo"] = JsonPrimitive(comment.isNotEmpty())
        out["displayIndex"] = e2("display_index") ?: JsonPrimitive(index)
        out["probability"] = e2("probability") ?: JsonPrimitive(100)
        out["useProbability"] = e2("useProbability") ?: JsonPrimitive(true)
        out["depth"] = e2("depth") ?: JsonPrimitive(WI_DEFAULT_DEPTH)
        out["selectiveLogic"] = e2("selectiveLogic") ?: JsonPrimitive(WorldInfoLogic.AND_ANY)
        out["outletName"] = e2("outlet_name") ?: JsonPrimitive("")
        out["group"] = e2("group") ?: JsonPrimitive("")
        out["groupOverride"] = e2("group_override") ?: JsonPrimitive(false)
        out["groupWeight"] = e2("group_weight") ?: JsonPrimitive(WI_DEFAULT_WEIGHT)
        out["scanDepth"] = e2("scan_depth") ?: JsonNull
        out["caseSensitive"] = e2("case_sensitive") ?: JsonNull
        out["matchWholeWords"] = e2("match_whole_words") ?: JsonNull
        out["useGroupScoring"] = e2("use_group_scoring") ?: JsonNull
        out["automationId"] = e2("automation_id") ?: JsonPrimitive("")
        out["role"] = e2("role") ?: JsonPrimitive(0)
        out["vectorized"] = e2("vectorized") ?: JsonPrimitive(false)
        out["sticky"] = e2("sticky") ?: JsonNull
        out["cooldown"] = e2("cooldown") ?: JsonNull
        out["delay"] = e2("delay") ?: JsonNull
        out["matchPersonaDescription"] = e2("match_persona_description") ?: JsonPrimitive(false)
        out["matchCharacterDescription"] = e2("match_character_description") ?: JsonPrimitive(false)
        out["matchCharacterPersonality"] = e2("match_character_personality") ?: JsonPrimitive(false)
        out["matchCharacterDepthPrompt"] = e2("match_character_depth_prompt") ?: JsonPrimitive(false)
        out["matchScenario"] = e2("match_scenario") ?: JsonPrimitive(false)
        out["matchCreatorNotes"] = e2("match_creator_notes") ?: JsonPrimitive(false)
        out["extensions"] = if (ext[BOOK_KEY] is JsonPrimitive) JsonObject(ext - BOOK_KEY) else ext
        out["triggers"] = e2("triggers")?.takeIf { truthy(it) } ?: JsonArray(emptyList())
        out["ignoreBudget"] = e2("ignore_budget") ?: JsonPrimitive(false)
        for ((key, value) in e) if (key !in CARD_FIELDS) out.putIfAbsent(key, value)
        return JsonObject(out)
    }

    private const val BOOK_KEY = "rikkihub_world_info_key"
    private val CARD_FIELDS = setOf("id", "name", "keys", "secondary_keys", "enabled", "insertion_order", "use_regex")

    /**
     * 世界书 → 卡内世界书。书里留着 `originalData`（从卡里转进来时存的原书）就以它为底，只换 `name` 和 `entries`，
     * 书级的 `scan_depth`、`token_budget`、`recursive_scanning`、`extensions` 不丢。
     */
    fun fromWorldInfo(book: WorldInfoBook, name: String, original: JsonObject? = null): JsonObject {
        val base = LinkedHashMap<String, JsonElement>()
        if (original != null) {
            base.putAll(original)
        } else {
            (book.extra["originalData"] as? JsonObject)?.let(base::putAll)
            base.putAll(book.extra - "originalData")
        }
        base["name"] = JsonPrimitive(name)
        val source = original?.get("entries") as? JsonArray
        val entries = if (book.entryOrigins.values.any { it.key != null } || book.entries.any { it.scriptBinding != null }) {
            book.entries.sortedBy { book.entryOrigins[it.uid]?.cardIndex ?: Int.MAX_VALUE }
        } else book.entries
        val output = entries.map { entry ->
            val origin = book.entryOrigins[entry.uid]
            toCardEntry(entry, origin?.uid ?: entry.uid, origin?.key)
        }
        base["entries"] = if (source == null) JsonArray(output) else mergeCardEntries(source, entries, output, book)
        if (!base.containsKey("description") && !book.description.isNullOrEmpty()) base["description"] = JsonPrimitive(book.description)
        return JsonObject(base)
    }

    private fun mergeCardEntries(
        source: JsonArray,
        entries: List<WorldInfoEntry>,
        output: List<JsonObject>,
        book: WorldInfoBook,
    ): JsonArray {
        val originalProjection = toWorldInfo(JsonObject(mapOf("entries" to source)))
        val oldByIndex = originalProjection.entries.associateBy { originalProjection.entryOrigins.getValue(it.uid).cardIndex }
        val currentByIndex = mutableMapOf<Int, JsonObject>()
        val appended = mutableListOf<JsonObject>()
        for ((i, entry) in entries.withIndex()) {
            val origin = book.entryOrigins[entry.uid]
            // A fresh row may reuse a deleted row's number. Only imported rows
            // have a layout. Old installations did not yet persist source offsets.
            val index = if (entry.layout == null) null else origin?.cardIndex
                ?: originalProjection.entryOrigins[entry.uid]?.cardIndex?.takeIf {
                    book.entryOrigins.isEmpty() && "extensions" in entry.extra
                }
            if (index == null) appended += output[i] else currentByIndex[index] = output[i]
        }
        val survivingIds = currentByIndex.keys.mapNotNullTo(HashSet()) { originalProjection.entryOrigins[oldByIndex[it]?.uid]?.uid }
        val result = mutableListOf<JsonElement>()
        var rowNumber = 0
        for ((index, original) in source.withIndex()) {
            if (original !is JsonObject) {
                result += original
                continue
            }
            val uid = idOf(original, rowNumber++)
            val previous = oldByIndex[index]
            if (previous == null) {
                if (uid in survivingIds) result += original
                continue
            }
            val replacement = currentByIndex[index] ?: continue
            val old = toCardEntry(previous, uid, originalProjection.entryOrigins[previous.uid]?.key)
            val merged = LinkedHashMap(original)
            for ((key, value) in replacement) if (value != old[key]) merged[key] = value
            for (key in old.keys - replacement.keys) merged.remove(key)
            result += JsonObject(merged)
        }
        result.addAll(appended)
        return JsonArray(result)
    }

    private fun toCardEntry(e: WorldInfoEntry, uid: Int, bookKey: String?): JsonObject {
        fun nullable(v: Int?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull
        fun nullableB(v: Boolean?): JsonElement = v?.let { JsonPrimitive(it) } ?: JsonNull
        val ext = LinkedHashMap<String, JsonElement>((e.extra["extensions"] as? JsonObject) ?: JsonObject(emptyMap()))
        if (bookKey != null) ext[BOOK_KEY] = JsonPrimitive(bookKey)
        ext["position"] = JsonPrimitive(e.position)
        ext["exclude_recursion"] = JsonPrimitive(e.excludeRecursion)
        ext["display_index"] = nullable(e.displayIndex)
        ext["probability"] = JsonPrimitive(e.probability)
        ext["useProbability"] = JsonPrimitive(e.useProbability)
        ext["depth"] = JsonPrimitive(e.depth)
        ext["selectiveLogic"] = JsonPrimitive(e.selectiveLogic)
        ext["outlet_name"] = JsonPrimitive(e.outletName)
        ext["group"] = JsonPrimitive(e.group)
        ext["group_override"] = JsonPrimitive(e.groupOverride)
        ext["group_weight"] = JsonPrimitive(e.groupWeight)
        ext["prevent_recursion"] = JsonPrimitive(e.preventRecursion)
        ext["delay_until_recursion"] = JsonPrimitive(e.delayUntilRecursion)
        ext["scan_depth"] = nullable(e.scanDepth)
        ext["match_whole_words"] = nullableB(e.matchWholeWords)
        ext["use_group_scoring"] = JsonPrimitive(e.useGroupScoring ?: false)
        ext["case_sensitive"] = nullableB(e.caseSensitive)
        ext["automation_id"] = JsonPrimitive(e.automationId)
        ext["role"] = nullable(e.role ?: 0)
        ext["vectorized"] = JsonPrimitive(e.vectorized)
        ext["sticky"] = nullable(e.sticky)
        ext["cooldown"] = nullable(e.cooldown)
        ext["delay"] = nullable(e.delay)
        ext["match_persona_description"] = JsonPrimitive(e.matchPersonaDescription)
        ext["match_character_description"] = JsonPrimitive(e.matchCharacterDescription)
        ext["match_character_personality"] = JsonPrimitive(e.matchCharacterPersonality)
        ext["match_character_depth_prompt"] = JsonPrimitive(e.matchCharacterDepthPrompt)
        ext["match_scenario"] = JsonPrimitive(e.matchScenario)
        ext["match_creator_notes"] = JsonPrimitive(e.matchCreatorNotes)
        ext["triggers"] = JsonArray(e.triggers.map { JsonPrimitive(it) })
        ext["ignore_budget"] = JsonPrimitive(e.ignoreBudget)
        val out = LinkedHashMap(e.extra)
        out["id"] = JsonPrimitive(uid)
        out["keys"] = JsonArray(e.key.map { JsonPrimitive(it) })
        out["secondary_keys"] = JsonArray(e.keysecondary.map { JsonPrimitive(it) })
        out["comment"] = JsonPrimitive(e.comment)
        out["content"] = JsonPrimitive(e.content)
        out["constant"] = JsonPrimitive(e.constant)
        out["selective"] = JsonPrimitive(e.selective)
        out["insertion_order"] = JsonPrimitive(e.order)
        out["enabled"] = JsonPrimitive(!e.disable)
        out["position"] = JsonPrimitive(if (e.position == 0) "before_char" else "after_char")
        out["use_regex"] = JsonPrimitive(true)
        out["extensions"] = JsonObject(ext)
        return JsonObject(out)
    }
}
