package me.rerere.rikkihub.data.creator

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Missing keys are distinct from explicit JSON null. Store only fields this operation touched. */
@Serializable
internal data class ConfigurationDelta private constructor(
    private val previous: JsonElement = JsonNull,
    private val created: JsonElement? = null,
    private val added: Boolean = false,
    private val removed: Boolean = false,
    private val fields: Map<String, ConfigurationDelta>? = null,
    private val members: Map<String, ConfigurationDelta>? = null,
    private val memberId: String = "id",
    private val order: List<String>? = null,
    private val moved: List<String> = emptyList(),
) {
    class EditedCreation : IllegalStateException()

    fun editedCreation(current: JsonElement): Boolean = when {
        fields != null && current is JsonObject -> fields.any { (key, delta) ->
            current[key]?.let(delta::editedCreation) == true
        }
        members != null && current is JsonArray -> current.any { item ->
            val key = keyOf(item, memberId) ?: return@any false
            val delta = members[key] ?: return@any false
            if (delta.added) delta.created is JsonObject && item != delta.created else delta.editedCreation(item)
        }
        else -> false
    }

    fun restore(current: JsonElement, confirmed: Boolean): JsonElement {
        if (!confirmed && editedCreation(current)) throw EditedCreation()
        return restoreValue(current)
    }

    private fun restoreValue(current: JsonElement): JsonElement = when {
        created is JsonObject && !added && created["overrideFields"] is JsonArray -> {
            val now = (current as? JsonObject)?.get("overrideFields") as? JsonArray
            val installed = created.getValue("overrideFields") as JsonArray
            val remaining = now.orEmpty() - installed.toSet()
            when {
                current !is JsonObject -> JsonNull
                now == null -> current
                remaining.isEmpty() -> JsonNull
                else -> JsonObject(current + ("overrideFields" to JsonArray(remaining)))
            }
        }
        fields != null -> {
            val restored = (current as? JsonObject ?: previous as? JsonObject).orEmpty().toMutableMap()
            for ((key, delta) in fields) {
                val value = restored[key] ?: JsonNull
                if (delta.added) {
                    // Other extensions can have been added to a newly introduced container.
                    val remaining = if (value is JsonObject && delta.created is JsonObject) {
                        between(JsonObject(emptyMap()), delta.created).restoreValue(value) as JsonObject
                    } else null
                    if (remaining.isNullOrEmpty()) restored.remove(key) else restored[key] = remaining
                } else restored[key] = delta.restoreValue(value)
            }
            JsonObject(restored)
        }
        members != null -> restoreMembers((current as? JsonArray ?: previous as? JsonArray).orEmpty(), members)
        else -> previous
    }

    private fun restoreMembers(
        current: List<JsonElement>,
        changes: Map<String, ConfigurationDelta>,
    ): JsonArray {
        val rows = linkedMapOf<String, JsonElement>()
        val untracked = mutableListOf<Pair<Int, JsonElement>>()
        current.forEachIndexed { index, item ->
            val key = keyOf(item, memberId)
            if (key == null || key in rows) untracked += index to item else rows[key] = item
        }
        val reinserted = mutableMapOf<String, String>()
        for ((key, delta) in changes) {
            val value = rows[key]
            when {
                delta.added -> rows.remove(key)
                delta.removed && value == null -> {
                    rows[key] = delta.previous
                    reinserted[key] = key
                }
                delta.removed && value != delta.previous && memberId == "uid" -> {
                    // World book entries reuse the last numeric ID after a deletion.
                    val next = generateSequence(0) { it + 1 }.first { it.toString() !in rows && it.toString() !in changes }
                    rows[next.toString()] = JsonObject((delta.previous as JsonObject) + ("uid" to JsonPrimitive(next)))
                    reinserted[key] = next.toString()
                }
                value != null && !delta.removed -> rows[key] = delta.restoreValue(value)
            }
        }
        val keys = rows.keys.toMutableList()
        if (moved.isNotEmpty()) {
            val original = moved.filter { it in rows }.iterator()
            val affected = moved.toSet()
            for (i in keys.indices) if (keys[i] in affected) keys[i] = original.next()
        }
        if (order != null && reinserted.isNotEmpty()) {
            val old = order.toSet()
            keys.removeAll(reinserted.values.toSet())
            var next: String? = null
            for (key in order.asReversed()) {
                val restoredKey = reinserted[key]
                if (restoredKey != null) {
                    val position = next?.let(keys::indexOf) ?: (keys.indexOfLast { it in old } + 1)
                    keys.add(position, restoredKey)
                    next = restoredKey
                } else if (key in rows) next = key
            }
        }
        val restored = keys.mapTo(mutableListOf(), rows::getValue)
        untracked.forEach { (index, item) -> restored.add(index.coerceAtMost(restored.size), item) }
        return JsonArray(restored)
    }

    companion object {
        private fun keyOf(item: JsonElement, memberId: String): String? = when (item) {
            is JsonObject -> (item[memberId] as? JsonPrimitive)?.contentOrNull
            is JsonPrimitive -> item.toString()
            is JsonArray -> null
        }

        private fun index(values: JsonArray, memberId: String): Map<String, JsonElement>? {
            val map = linkedMapOf<String, JsonElement>()
            for (item in values) {
                val key = keyOf(item, memberId) ?: return null
                if (map.put(key, item) != null) return null
            }
            return map
        }

        private fun changed(before: Map<String, JsonElement>, after: Map<String, JsonElement>) = buildMap {
            for (key in before.keys + after.keys) {
                val old = before[key]
                val new = after[key]
                if (old == new) continue
                put(key, when {
                    old == null -> ConfigurationDelta(added = true, created = new)
                    new == null -> ConfigurationDelta(previous = old, removed = true)
                    else -> between(old, new, key)
                })
            }
        }

        // Only members whose relative order changed may trade places during undo.
        private fun movedKeys(old: Set<String>, new: Set<String>): List<String> {
            val before = old.filter { it in new }
            val after = new.filter { it in old }
            if (before == after) return emptyList()
            val ranks = after.withIndex().associate { it.value to it.index }
            val moved = mutableSetOf<String>()
            var high = -1
            var low = before.size
            for (i in before.indices) {
                val left = before[i]
                val right = before[before.lastIndex - i]
                val a = ranks.getValue(left)
                val b = ranks.getValue(right)
                if (a < high) moved += left else high = a
                if (b > low) moved += right else low = b
            }
            return before.filter { it in moved }
        }

        fun between(before: JsonElement, after: JsonElement, field: String = ""): ConfigurationDelta {
            val collaboration = field.endsWith(".collaboration") || field == "collaboration" || field == "collaborationOverride"
            if (collaboration && before is JsonNull && after is JsonObject && after["overrideFields"] is JsonArray) {
                return ConfigurationDelta(created = after)
            }
            if (before is JsonObject && after is JsonObject) {
                val nullable = collaboration || field == "characterFilter" || field == "pricing"
                return ConfigurationDelta(
                    fields = changed(before, after),
                    previous = if (nullable) before else JsonNull,
                )
            }
            if (before is JsonArray && after is JsonArray) {
                // Recovery snapshots use SillyTavern's native field names.
                val nativeId = when (field) {
                    "settings.modeInjections", "prompts", "order" -> "identifier"
                    "prompt_order" -> "character_id"
                    "entries" -> "uid"
                    else -> "id"
                }
                val memberId = if (nativeId != "id" && (before.asSequence() + after.asSequence())
                        .any { it is JsonObject && nativeId in it }) nativeId else "id"
                val old = index(before, memberId)
                val new = index(after, memberId)
                if (old != null && new != null) {
                    return ConfigurationDelta(
                        members = changed(old, new),
                        memberId = memberId,
                        order = old.keys.toList().takeIf { old.keys.any { it !in new } },
                        moved = movedKeys(old.keys, new.keys),
                        previous = if (field == "enabledSpecialistIds" || field == "injection_trigger") before else JsonNull,
                    )
                }
            }
            return ConfigurationDelta(previous = before)
        }
    }
}
