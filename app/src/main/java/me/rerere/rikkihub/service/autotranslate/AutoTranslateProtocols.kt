package me.rerere.rikkihub.service.autotranslate

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.classifyProviderFinishReason
import me.rerere.rikkihub.data.datastore.ScreenshotOcrMode
import java.util.Locale
import kotlin.uuid.Uuid

internal data class AutoTranslateCacheScope(
    val targetWindowId: Int,
    val selectionGeneration: Long,
    val targetLanguageTag: String,
    val effectiveModelId: Uuid,
    val ocrMode: ScreenshotOcrMode,
    val translateThinkingBudget: Int,
    val cliRevision: String? = null,
    val cliEffort: String? = null,
)

/**
 * Bounded LRU translation cache keyed by trimmed source text, invalidated whenever any
 * result-affecting scope field (including target window identity and selection generation) changes.
 */
internal class AutoTranslateBlockCache(
    private val maxEntries: Int = 256,
) {
    private var scope: AutoTranslateCacheScope? = null
    private val map = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun updateScope(newScope: AutoTranslateCacheScope): Boolean {
        if (scope == newScope) return false
        scope = newScope
        map.clear()
        return true
    }

    @Synchronized
    fun get(sourceText: String): String? = map[sourceText.trim()]

    @Synchronized
    fun putAll(entries: Map<String, String>, expectedScope: AutoTranslateCacheScope): Boolean {
        if (scope != expectedScope) return false
        for ((k, v) in entries) {
            val key = k.trim()
            val value = v.trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                map[key] = value
            }
        }
        return true
    }

    @Synchronized
    fun clear() {
        scope = null
        map.clear()
    }

    @Synchronized
    fun size(): Int = map.size
}

internal data class BatchParseResult(
    val translations: Map<Int, String>,
    val abnormalStop: Boolean,
    val complete: Boolean,
)

internal object AutoTranslateBatchProtocol {
    fun buildPrompt(items: List<Pair<Int, String>>, targetLanguage: Locale): String {
        val targetDesc = describeTargetLanguage(targetLanguage)
        val payload = buildJsonObject {
            put(
                "items",
                buildJsonArray {
                    for ((id, text) in items) {
                        add(
                            buildJsonObject {
                                put("id", id)
                                put("text", text)
                            },
                        )
                    }
                },
            )
        }.toString()
        return """
            Translate each text item in the JSON array below accurately and concisely into $targetDesc.
            Respond with ONLY a single raw JSON object (no markdown fences, no extra text) keeping the exact numeric "id" for every item:
            {"items":[{"id":0,"translation":"..."}]}
            Input:
            $payload
        """.trimIndent()
    }

    fun parseResponse(
        raw: String,
        finishReason: String?,
        expectedIds: Set<Int>,
    ): BatchParseResult {
        val abnormalStop = classifyProviderFinishReason(finishReason) != null
        if (raw.isBlank() || expectedIds.isEmpty()) {
            return BatchParseResult(emptyMap(), abnormalStop = abnormalStop, complete = false)
        }
        val stripped = stripCodeFence(raw)
        val root = runCatching { Json.parseToJsonElement(stripped) }.getOrNull()
            ?: return BatchParseResult(emptyMap(), abnormalStop = abnormalStop, complete = false)

        val array: JsonArray = when (root) {
            is JsonObject -> (root["items"] as? JsonArray)
                ?: return BatchParseResult(emptyMap(), abnormalStop = abnormalStop, complete = false)
            is JsonArray -> root
            else -> return BatchParseResult(emptyMap(), abnormalStop = abnormalStop, complete = false)
        }

        val accepted = LinkedHashMap<Int, String>()
        val conflicted = HashSet<Int>()
        for (elem in array) {
            val obj = elem as? JsonObject ?: continue
            val id = extractIntId(obj["id"]) ?: continue
            if (id !in expectedIds || id in conflicted) continue
            val transElem = obj["translation"] as? JsonPrimitive ?: continue
            if (!transElem.isString) continue
            val trans = transElem.content.trim()
            if (trans.isEmpty()) continue

            val existing = accepted[id]
            if (existing != null && existing != trans) {
                accepted.remove(id)
                conflicted.add(id)
            } else {
                accepted[id] = trans
            }
        }

        val complete = !abnormalStop && accepted.size == expectedIds.size
        return BatchParseResult(
            translations = accepted,
            abnormalStop = abnormalStop,
            complete = complete,
        )
    }

    private fun extractIntId(elem: JsonElement?): Int? {
        val prim = elem as? JsonPrimitive ?: return null
        return prim.intOrNull ?: prim.content.trim().toIntOrNull()
    }
}

internal data class VisionNormalizedBlock(
    val source: String,
    val translation: String,
    val left: Int?,
    val top: Int?,
    val right: Int?,
    val bottom: Int?,
) {
    val hasValidBox: Boolean
        get() = left != null && top != null && right != null && bottom != null &&
            left in 0..1000 && top in 0..1000 && right in 0..1000 && bottom in 0..1000 &&
            (right - left) >= MIN_BOX_WIDTH && (bottom - top) >= MIN_BOX_HEIGHT

    companion object {
        const val MIN_BOX_WIDTH = 15
        const val MIN_BOX_HEIGHT = 12
    }
}

internal sealed interface AutoVisionParsed {
    data object Empty : AutoVisionParsed
    data class PerBlock(val blocks: List<VisionNormalizedBlock>) : AutoVisionParsed
    data class WholeRegion(val blocks: List<VisionNormalizedBlock>) : AutoVisionParsed
    data class Failed(val reason: String) : AutoVisionParsed
}

internal object AutoTranslateVisionParser {
    private val REFUSAL_PATTERNS = listOf(
        "i'm sorry",
        "i am sorry",
        "sorry, i can't",
        "sorry, i cannot",
        "i cannot assist",
        "i can't assist",
        "i cannot view",
        "i can't view",
        "i cannot see the image",
        "i can't see the image",
        "i cannot read the image",
        "i can't read the image",
        "i cannot process",
        "i'm unable to",
        "i am unable to",
        "as an ai",
        "no image provided",
        "抱歉，我无法",
        "抱歉,我无法",
        "对不起，我无法",
        "我无法查看",
        "我无法处理",
        "我无法识别",
        "请提供图片",
    )

    fun buildPrompt(targetLanguage: Locale): String {
        val targetDesc = describeTargetLanguage(targetLanguage)
        return """
            Read all visible text blocks in this cropped screenshot region and translate each block concisely into $targetDesc.
            Respond with ONLY a single raw JSON object (no markdown fences, no extra text):
            {"empty":false,"blocks":[{"source":"<original text>","translation":"<translated text in $targetDesc>","left":0,"top":0,"right":1000,"bottom":1000}]}
            Coordinates left, top, right, bottom MUST be integers from 0 to 1000 relative to this image (top-left is 0,0; bottom-right is 1000,1000).
            If there is no readable text in this image, respond with ONLY:
            {"empty":true,"blocks":[]}
        """.trimIndent()
    }

    fun parseFinal(raw: String, finishReason: String?): AutoVisionParsed {
        val stopReason = classifyProviderFinishReason(finishReason)
        if (stopReason != null) {
            return AutoVisionParsed.Failed("abnormal_stop_${stopReason.name.lowercase()}")
        }
        if (raw.isBlank()) {
            return AutoVisionParsed.Failed("empty_response")
        }
        val stripped = stripCodeFence(raw)
        if (stripped.isBlank()) {
            return AutoVisionParsed.Failed("empty_stripped")
        }
        if (looksLikeRefusal(stripped)) {
            return AutoVisionParsed.Failed("refusal")
        }

        val obj = runCatching { Json.parseToJsonElement(stripped) as? JsonObject }.getOrNull()
            ?: return AutoVisionParsed.Failed("invalid_json")

        val hasKnownKey = "empty" in obj || "blocks" in obj || "translation" in obj
        if (!hasKnownKey) {
            return AutoVisionParsed.Failed("unknown_schema")
        }

        val emptyElem = obj["empty"]
        val emptyFlag = when (emptyElem) {
            null, JsonNull -> null
            is JsonPrimitive -> emptyElem.booleanOrNull ?: return AutoVisionParsed.Failed("invalid_empty_flag")
            else -> return AutoVisionParsed.Failed("invalid_empty_flag")
        }

        val blocksElem = obj["blocks"]
        val parsedBlocks = when (blocksElem) {
            null, JsonNull -> emptyList()
            is JsonArray -> parseBlocksArray(blocksElem)
            else -> return AutoVisionParsed.Failed("invalid_blocks_type")
        }

        if (parsedBlocks.isEmpty()) {
            // Fallback single-translation JSON object (no boxes)
            val fallbackTrans = (obj["translation"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content?.trim()
                .orEmpty()
            val fallbackSrc = (obj["source"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content?.trim()
                .orEmpty()
            if (fallbackTrans.isNotEmpty() && !looksLikeRefusal(fallbackTrans)) {
                return AutoVisionParsed.WholeRegion(
                    listOf(
                        VisionNormalizedBlock(
                            source = fallbackSrc,
                            translation = fallbackTrans,
                            left = null,
                            top = null,
                            right = null,
                            bottom = null,
                        ),
                    ),
                )
            }
            return if (emptyFlag == true) {
                AutoVisionParsed.Empty
            } else {
                AutoVisionParsed.Failed("empty_blocks_without_empty_flag")
            }
        }

        // Lossless degradation rule (S5): if ANY block lacks valid named coordinates (or used ambiguous array box),
        // or if blocks severely overlap, render ALL translated blocks cleanly in WholeRegion mode.
        val allBoxesValid = parsedBlocks.all { it.hasValidBox }
        return if (allBoxesValid && !hasSevereOverlap(parsedBlocks)) {
            AutoVisionParsed.PerBlock(parsedBlocks)
        } else {
            AutoVisionParsed.WholeRegion(parsedBlocks)
        }
    }

    private fun parseBlocksArray(array: JsonArray): List<VisionNormalizedBlock> {
        val out = ArrayList<VisionNormalizedBlock>(array.size)
        for (elem in array) {
            val obj = elem as? JsonObject ?: continue
            val trans = (obj["translation"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
            if (trans.isEmpty()) continue
            val src = (obj["source"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()

            // Only accept explicit named coordinates; array `box`/`bbox` is axis-ambiguous so left=null triggers lossless WholeRegion
            val left = (obj["left"] as? JsonPrimitive)?.intOrNull
            val top = (obj["top"] as? JsonPrimitive)?.intOrNull
            val right = (obj["right"] as? JsonPrimitive)?.intOrNull
            val bottom = (obj["bottom"] as? JsonPrimitive)?.intOrNull
            out.add(
                VisionNormalizedBlock(
                    source = src,
                    translation = trans,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                ),
            )
        }
        return out
    }

    private fun hasSevereOverlap(blocks: List<VisionNormalizedBlock>): Boolean {
        if (blocks.size < 2) return false
        var overlapCount = 0
        var totalPairs = 0
        for (i in blocks.indices) {
            val a = blocks[i]
            val al = a.left ?: continue
            val at = a.top ?: continue
            val ar = a.right ?: continue
            val ab = a.bottom ?: continue
            for (j in (i + 1) until blocks.size) {
                val b = blocks[j]
                val bl = b.left ?: continue
                val bt = b.top ?: continue
                val br = b.right ?: continue
                val bb = b.bottom ?: continue
                totalPairs++
                if (computeIoU(al, at, ar, ab, bl, bt, br, bb) > 0.6f) {
                    overlapCount++
                }
            }
        }
        return totalPairs > 0 && overlapCount * 2 > totalPairs
    }

    private fun computeIoU(
        al: Int, at: Int, ar: Int, ab: Int,
        bl: Int, bt: Int, br: Int, bb: Int,
    ): Float {
        val il = maxOf(al, bl)
        val it = maxOf(at, bt)
        val ir = minOf(ar, br)
        val ib = minOf(ab, bb)
        if (ir <= il || ib <= it) return 0f
        val inter = (ir - il).toLong() * (ib - it).toLong()
        val areaA = (ar - al).toLong() * (ab - at).toLong()
        val areaB = (br - bl).toLong() * (bb - bt).toLong()
        val union = areaA + areaB - inter
        return if (union > 0L) inter.toFloat() / union.toFloat() else 0f
    }

    private fun looksLikeRefusal(text: String): Boolean {
        val lower = text.trim().lowercase(Locale.ROOT)
        return REFUSAL_PATTERNS.any { lower.contains(it) }
    }
}

private fun describeTargetLanguage(targetLanguage: Locale): String {
    val displayName = targetLanguage.getDisplayName(Locale.ENGLISH).trim()
    val tag = targetLanguage.toLanguageTag().trim()
    return when {
        displayName.isNotEmpty() && tag.isNotEmpty() -> "$displayName ($tag)"
        tag.isNotEmpty() -> tag
        else -> targetLanguage.toString()
    }
}

private fun stripCodeFence(raw: String): String {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("```")) return trimmed
    val firstNewline = trimmed.indexOf('\n')
    if (firstNewline == -1) return trimmed
    val afterOpen = trimmed.substring(firstNewline + 1)
    val closeIdx = afterOpen.lastIndexOf("```")
    return if (closeIdx >= 0) afterOpen.substring(0, closeIdx).trim() else afterOpen.trim()
}
