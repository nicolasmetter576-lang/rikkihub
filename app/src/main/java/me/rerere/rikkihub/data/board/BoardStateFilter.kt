package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

data class BoardStateFilterResult(
    val state: JsonObject,
    val filteredCount: Int,
    val omittedEntityIds: Set<String> = emptySet(),
    val omittedMarkerIds: Set<String> = emptySet(),
)

/**
 * Single-source-of-truth anti-spoiler state filter (D16).
 * Used identically by `boardPayload()` (before sending state to WebView, with `emitRedactedFlags = true`)
 * and by what models are shown of the board (the steward's feed, snapshots, image prompts), with `emitRedactedFlags = false`.
 */
object BoardStateFilter {
    private val SECRET_KEYS = setOf("hidden", "secret", "hiddenPrompt")
    private val ENTITY_ID_ARRAY_KEYS = setOf("presentIds", "nearbyEntityIds", "focusEntityIds", "entityIds")
    private val MARKER_ARRAY_KEYS = setOf("markers", "places")
    private val ROUTE_ARRAY_KEYS = setOf("routes", "paths")

    internal fun isSecretKey(key: String): Boolean = key in SECRET_KEYS

    internal fun isHiddenObject(obj: JsonObject): Boolean {
        if ((obj["hiddenEntity"] as? JsonPrimitive)?.booleanOrNull == true) return true
        if ((obj["hiddenItem"] as? JsonPrimitive)?.booleanOrNull == true) return true
        if ((obj["hiddenOnly"] as? JsonPrimitive)?.booleanOrNull == true) return true
        val hidden = obj["hidden"] as? JsonPrimitive
        if (hidden != null && !hidden.isString && hidden.booleanOrNull == true) return true
        return false
    }

    fun filterForViewer(
        state: JsonObject,
        revealHidden: Boolean,
        emitRedactedFlags: Boolean = false,
        excludedEntityIds: Set<String> = emptySet(),
    ): BoardStateFilterResult {
        if (revealHidden || state.isEmpty()) {
            return BoardStateFilterResult(state = state, filteredCount = 0)
        }
        var count = 0
        val omittedEntities = excludedEntityIds.toCollection(linkedSetOf())
        val omittedMarkersByScope = linkedMapOf<List<String>, MutableSet<String>>()

        fun addOmittedMarker(scope: List<String>, id: String) {
            omittedMarkersByScope.getOrPut(scope) { linkedSetOf() }.add(id)
        }

        fun isNonEmptySecret(value: JsonElement): Boolean = when (value) {
            JsonNull -> false
            is JsonPrimitive -> if (value.isString) value.content.isNotBlank() else value.booleanOrNull != false
            is JsonArray -> value.isNotEmpty()
            is JsonObject -> value.isNotEmpty()
        }

        fun shouldDropObject(obj: JsonObject): Boolean = isHiddenObject(obj)

        fun pass1(element: JsonElement, parentKey: String?, scope: List<String>, isRoot: Boolean): JsonElement? = when (element) {
            is JsonPrimitive, JsonNull -> element
            is JsonArray -> {
                val out = mutableListOf<JsonElement>()
                element.forEachIndexed { idx, item ->
                    if (item is JsonObject && shouldDropObject(item)) {
                        count++
                        if (parentKey in MARKER_ARRAY_KEYS) {
                            (item["id"] as? JsonPrimitive)?.contentOrNull?.let { addOmittedMarker(scope, it) }
                        }
                        return@forEachIndexed
                    }
                    val itemScope = if (parentKey in MARKER_ARRAY_KEYS) scope else scope + idx.toString()
                    pass1(item, null, itemScope, isRoot = false)?.let(out::add)
                }
                JsonArray(out)
            }
            is JsonObject -> {
                if (!isRoot && shouldDropObject(element)) {
                    count++
                    return null
                }
                val out = linkedMapOf<String, JsonElement>()
                var strippedNonEmptyHidden = false
                val hasRedactedMask = (element["redactedMask"] as? JsonPrimitive)?.booleanOrNull == true
                for ((k, v) in element) {
                    if (k in SECRET_KEYS) {
                        if (isNonEmptySecret(v)) {
                            count++
                            if (k == "hidden") strippedNonEmptyHidden = true
                        }
                        continue
                    }
                    if (parentKey == "_entities" && (k in excludedEntityIds || v is JsonObject && shouldDropObject(v))) {
                        count++
                        omittedEntities += k
                        ((v as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull?.let(omittedEntities::add)
                        continue
                    }
                    val childScope = if (v is JsonArray) scope else scope + k
                    val filteredChild = pass1(v, k, childScope, isRoot = false)
                    if (filteredChild != null) {
                        out[k] = filteredChild
                    }
                }
                if (emitRedactedFlags && hasRedactedMask && strippedNonEmptyHidden) {
                    out["_redacted"] = JsonPrimitive(true)
                }
                JsonObject(out)
            }
        }

        val afterPass1 = pass1(state, null, emptyList(), isRoot = true) as? JsonObject ?: JsonObject(emptyMap())
        if (omittedEntities.isEmpty() && omittedMarkersByScope.isEmpty()) {
            return BoardStateFilterResult(
                state = afterPass1,
                filteredCount = count,
            )
        }

        // Collect any marker IDs tied to omitted entities before pruning routes/paths (scoped per container)
        fun collectEntityLinkedMarkers(element: JsonElement, parentKey: String?, scope: List<String>) {
            when (element) {
                is JsonArray -> {
                    element.forEachIndexed { idx, item ->
                        if (parentKey in MARKER_ARRAY_KEYS && item is JsonObject) {
                            val eid = (item["entityId"] as? JsonPrimitive)?.contentOrNull
                            if (eid != null && eid in omittedEntities) {
                                (item["id"] as? JsonPrimitive)?.contentOrNull?.let { addOmittedMarker(scope, it) }
                            }
                        } else {
                            collectEntityLinkedMarkers(item, null, scope + idx.toString())
                        }
                    }
                }
                is JsonObject -> {
                    for ((k, v) in element) {
                        val childScope = if (v is JsonArray) scope else scope + k
                        collectEntityLinkedMarkers(v, k, childScope)
                    }
                }
                else -> Unit
            }
        }
        collectEntityLinkedMarkers(afterPass1, null, emptyList())

        // Pass 2: prune dangling entity & marker references scoped to each container so hidden IDs never leak across maps
        fun pass2(element: JsonElement, parentKey: String?, scope: List<String>): JsonElement = when (element) {
            is JsonPrimitive, JsonNull -> element
            is JsonArray -> {
                val scopedOmitted = omittedMarkersByScope[scope].orEmpty()
                val out = mutableListOf<JsonElement>()
                element.forEachIndexed { idx, item ->
                    when {
                        parentKey == "_relations" && item is JsonObject -> {
                            val from = (item["from"] as? JsonPrimitive)?.contentOrNull
                            val to = (item["to"] as? JsonPrimitive)?.contentOrNull
                            if ((from != null && from in omittedEntities) || (to != null && to in omittedEntities)) {
                                count++
                                return@forEachIndexed
                            }
                            out += pass2(item, null, scope + idx.toString())
                        }
                        parentKey in ENTITY_ID_ARRAY_KEYS && item is JsonPrimitive && item.isString -> {
                            if (item.content in omittedEntities) return@forEachIndexed
                            out += item
                        }
                        parentKey in MARKER_ARRAY_KEYS && item is JsonObject -> {
                            val eid = (item["entityId"] as? JsonPrimitive)?.contentOrNull
                            val mid = (item["id"] as? JsonPrimitive)?.contentOrNull
                            if ((eid != null && eid in omittedEntities) || (mid != null && mid in scopedOmitted)) {
                                count++
                                return@forEachIndexed
                            }
                            out += pass2(item, null, scope + idx.toString())
                        }
                        parentKey in ROUTE_ARRAY_KEYS && item is JsonObject -> {
                            val from = (item["from"] as? JsonPrimitive)?.contentOrNull
                            val to = (item["to"] as? JsonPrimitive)?.contentOrNull
                            if ((from != null && from in scopedOmitted) || (to != null && to in scopedOmitted)) {
                                return@forEachIndexed
                            }
                            out += pass2(item, null, scope + idx.toString())
                        }
                        else -> out += pass2(item, null, scope + idx.toString())
                    }
                }
                JsonArray(out)
            }
            is JsonObject -> {
                val out = linkedMapOf<String, JsonElement>()
                for ((k, v) in element) {
                    val childScope = if (v is JsonArray) scope else scope + k
                    out[k] = pass2(v, k, childScope)
                }
                JsonObject(out)
            }
        }

        val finalState = pass2(afterPass1, null, emptyList()) as JsonObject
        val allOmittedMarkers = omittedMarkersByScope.values.flatten().toCollection(linkedSetOf())
        return BoardStateFilterResult(
            state = finalState,
            filteredCount = count,
            omittedEntityIds = omittedEntities,
            omittedMarkerIds = allOmittedMarkers,
        )
    }
}
