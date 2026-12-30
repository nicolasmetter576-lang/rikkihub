package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.ai.dice.DiceResult

/**
 * Read-only bridge from frozen conversation dice rolls ([DiceRecord]) into the board runtime payload
 * and the board agent's task prompt. Never writes to `state` and never exposes prompt `text` bodies.
 */
object BoardDiceBridge {
    const val DEFAULT_MAX_TURNS = 6
    const val DEFAULT_MAX_ENTRIES = 12

    /**
     * Extracts recent frozen dice results from real user messages on the active branch (newest first).
     * Each entry is uniquely keyed by `"<messageId>:<dieId>"` and contains only safe display metadata
     * (`entryId`, `id`, `name`, `tag`, `roll`, `value`, `faces`, `label`, `turn`).
     */
    fun extractRecentRolls(
        messages: List<UIMessage>,
        maxTurns: Int = DEFAULT_MAX_TURNS,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
    ): JsonArray {
        val realUserMessages = messages.filter {
            it.role == MessageRole.USER && !it.isSynthetic && !it.isContextCheckpoint && !it.isNoticeOnly()
        }
        if (realUserMessages.isEmpty()) return JsonArray(emptyList())
        val out = mutableListOf<kotlinx.serialization.json.JsonObject>()
        var turnsUsed = 0
        for (idx in realUserMessages.indices.reversed()) {
            if (turnsUsed >= maxTurns || out.size >= maxEntries) break
            val msg = realUserMessages[idx]
            val results = DiceRecord.of(msg.parts).orEmpty()
            if (results.isEmpty()) continue
            turnsUsed++
            val turnNumber = idx + 1
            for (res in results) {
                if (out.size >= maxEntries) break
                out += toPayloadEntry(msg.id.toString(), turnNumber, res)
            }
        }
        return JsonArray(out)
    }

    /** The frozen dice results of one user message as the board agent and the steward read them. */
    fun turnSummary(message: UIMessage): String? {
        val results = DiceRecord.of(message).orEmpty()
        if (results.isEmpty()) return null
        val parts = results.take(8).map { r ->
            val facesPart = if (r.faces.size > 1) " [${r.faces.joinToString(",")}]" else ""
            val labelPart = r.label.trim().takeIf { it.isNotEmpty() }?.let { "（$it）" }.orEmpty()
            "${r.name}（${r.roll}）=${r.value}$facesPart$labelPart"
        }
        return "本轮冻结骰子结果：${parts.joinToString("；")}"
    }

    private fun toPayloadEntry(messageId: String, turnNumber: Int, res: DiceResult) = buildJsonObject {
        put("entryId", "$messageId:${res.id}")
        put("id", res.id)
        put("name", res.name)
        put("tag", res.tag)
        put("roll", res.roll)
        put("value", res.value)
        put("faces", buildJsonArray { res.faces.forEach { add(JsonPrimitive(it)) } })
        put("label", res.label)
        put("turn", turnNumber)
    }
}
