package me.rerere.ai.provider.providers.claude

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.util.HttpException
import me.rerere.common.http.jsonPrimitiveOrNull
import org.slf4j.LoggerFactory
import java.security.MessageDigest

private val logger = LoggerFactory.getLogger("ClaudeStaleThinking")

/**
 * Claude 的思考签名绑定它之前的全部内容（system、tools、消息）。压缩、整理、改提示词或开关工具都会改变前文，
 * 新模型随即以 400 拒收后面的思考块。这里去掉第一个失效的思考块和它之后的思考块，再发一次：
 * 接口允许从尾部整段去掉，不允许只去掉中间几个。对话正文、工具调用和结果都不动。
 *
 * 重发被接受后记下这次补救。之后的请求若完整包含同一段历史，就先去掉同样的思考块，不必每次都先被拒收，
 * 补救之后新产生的思考照常保留。历史不同的分支、撤销后的原稿不受影响。
 */
internal class ClaudeStaleThinking {
    private data class ThinkingEntry(
        val key: String,
        val blockIndexKey: String,
    )

    private data class RepairEntry(
        val droppedKeys: List<String>,
        val triggerBlockIndexKey: String,
    )

    private val stateLock = Any()

    /** 已知触发过 400 的 (service, thinkingSignatureOrBlockHash) 引用计数，用于 O(1) 跳过无关请求的全量哈希。 */
    private val knownBadBlockCounts = HashMap<String, Int>()

    /** 被去掉的最后一个思考块（连同它的前文）到那次去掉的全部思考块。 */
    private val repairs = object : LinkedHashMap<String, RepairEntry>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, RepairEntry>): Boolean {
            if (size <= MAX_REMEMBERED) return false
            decrementBadBlockLocked(eldest.value.triggerBlockIndexKey)
            return true
        }
    }

    /** 按报错位置去掉后仍被拒收的服务。网关可能改动过消息，下次直接去掉全部思考。 */
    private val unreliablePositions = object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Boolean>) = size > MAX_REMEMBERED
    }

    internal var keyComputationsForTest: Int = 0
        private set
    internal var renderCallsForTest: Int = 0
        private set

    suspend fun <T> execute(service: String, body: JsonObject, send: suspend (JsonObject) -> T): T {
        val attempt = Attempt(service, body)
        while (true) {
            try {
                return send(attempt.body).also { attempt.accepted() }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                if (!attempt.recover(error)) throw error
            }
        }
    }

    /** 只在收到第一段内容之前重发。 */
    fun stream(service: String, body: JsonObject, send: (JsonObject) -> Flow<StreamChunk>): Flow<StreamChunk> = flow {
        val attempt = Attempt(service, body)
        while (true) {
            var started = false
            try {
                send(attempt.body).collect {
                    if (!started) attempt.accepted()
                    started = true
                    emit(it)
                }
                return@flow
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                if (started || !attempt.recover(error)) throw error
            }
        }
    }

    private fun rememberRepair(triggerKey: String, droppedKeys: List<String>, triggerBlockIndexKey: String) {
        synchronized(stateLock) {
            val previous = repairs.put(triggerKey, RepairEntry(droppedKeys, triggerBlockIndexKey))
            if (previous != null) {
                decrementBadBlockLocked(previous.triggerBlockIndexKey)
            }
            knownBadBlockCounts[triggerBlockIndexKey] = (knownBadBlockCounts[triggerBlockIndexKey] ?: 0) + 1
        }
    }

    private fun decrementBadBlockLocked(indexKey: String) {
        val count = knownBadBlockCounts[indexKey] ?: return
        if (count <= 1) {
            knownBadBlockCounts.remove(indexKey)
        } else {
            knownBadBlockCounts[indexKey] = count - 1
        }
    }

    private fun lookupRepair(triggerKey: String): List<String> =
        synchronized(stateLock) { repairs[triggerKey]?.droppedKeys.orEmpty() }

    private fun isUnreliablePosition(service: String): Boolean =
        synchronized(stateLock) { service in unreliablePositions }

    private fun markUnreliablePosition(service: String) {
        synchronized(stateLock) { unreliablePositions[service] = true }
    }

    private fun mayHaveKnownRepair(service: String, body: JsonObject): Boolean {
        if (synchronized(stateLock) { knownBadBlockCounts.isEmpty() }) return false
        val messages = body.getValue("messages").jsonArray
        for (message in messages) {
            val content = message.jsonObject["content"] as? JsonArray ?: continue
            for (block in content) {
                if (!block.isThinking()) continue
                val indexKey = blockIndexKey(service, block)
                if (synchronized(stateLock) { indexKey in knownBadBlockCounts }) return true
            }
        }
        return false
    }

    private inner class Attempt(service: String, private val original: JsonObject) {
        private val service = "$service\n${original["model"]}"
        private val entries by lazy(LazyThreadSafetyMode.NONE) { original.thinkingEntries(this.service) }
        private var dropped: Set<String> = emptySet()
        private var removed: List<ThinkingEntry>? = null
        private var byPosition = false

        /** 当前请求里还留着的思考块：位置到键。 */
        private var kept: Map<Pair<Int, Int>, ThinkingEntry> = emptyMap()
        var body: JsonObject = original
            private set

        init {
            if (mayHaveKnownRepair(this.service, original)) {
                val matched = entries.flatMapTo(hashSetOf()) { lookupRepair(it.key) }
                if (matched.isNotEmpty()) {
                    dropped = matched
                    body = render()
                }
            }
        }

        fun accepted() {
            val stale = removed ?: return
            val last = stale.last()
            rememberRepair(
                triggerKey = last.key,
                droppedKeys = stale.map { it.key },
                triggerBlockIndexKey = last.blockIndexKey,
            )
        }

        /** 每次请求只补救一次。返回 false 表示原样报错。 */
        fun recover(error: Throwable): Boolean {
            val message = generateSequence(error) { it.cause }.take(8)
                .firstOrNull { it is HttpException && it.statusCode == 400 }?.message ?: return false
            if (BOUND_ELSEWHERE !in message) return false
            if (removed != null) {
                if (byPosition) markUnreliablePosition(service)
                return false
            }
            val position = if (isUnreliablePosition(service)) null else body.thinkingPosition(message)
            if (dropped.isEmpty() && kept.isEmpty()) {
                kept = collectKept()
            }
            val remaining = kept.values.toList()
            if (remaining.isEmpty()) return false
            val startIndex = if (position == null) {
                0
            } else {
                kept.keys.indexOf(position).takeIf { it >= 0 } ?: 0
            }
            val stale = remaining.drop(startIndex)
            dropped = dropped + stale.map { it.key }
            body = render()
            byPosition = position != null
            removed = stale
            logger.warn("Resending without ${stale.size} thinking block(s) bound to an earlier version of the conversation")
            return true
        }

        /** 未做过筛选时直接按原请求索引思考块位置，避免多跑一遍克隆请求的 [render]。 */
        private fun collectKept(): Map<Pair<Int, Int>, ThinkingEntry> {
            val order = entries.iterator()
            val left = linkedMapOf<Pair<Int, Int>, ThinkingEntry>()
            original.getValue("messages").jsonArray.forEachIndexed { messageIndex, message ->
                val content = message.jsonObject["content"] as? JsonArray ?: return@forEachIndexed
                content.forEachIndexed { blockIndex, block ->
                    if (block.isThinking()) {
                        left[messageIndex to blockIndex] = order.next()
                    }
                }
            }
            return left
        }

        /** 原请求去掉 [dropped]。只剩思考块的消息整条去掉，接口不接受空内容。 */
        private fun render(): JsonObject {
            renderCallsForTest++
            val order = entries.iterator()
            val left = linkedMapOf<Pair<Int, Int>, ThinkingEntry>()
            val messages = mutableListOf<JsonElement>()
            for (message in original.getValue("messages").jsonArray) {
                val content = message.jsonObject["content"] as? JsonArray
                val blocks = mutableListOf<JsonElement>()
                for (block in content.orEmpty()) {
                    if (block.isThinking()) {
                        val entry = order.next()
                        if (entry.key in dropped) continue
                        left[messages.size to blocks.size] = entry
                    }
                    blocks += block
                }
                when {
                    content == null || blocks.size == content.size -> messages += message
                    blocks.isNotEmpty() -> messages += JsonObject(message.jsonObject + ("content" to JsonArray(blocks)))
                }
            }
            kept = left
            return JsonObject(original + ("messages" to JsonArray(messages)))
        }
    }

    /**
     * 按请求里的顺序给每个思考块一个键，包含它之前的全部内容和思考。思考链中间少了一块，后面的键也随之不同。
     * 直接把 JSON 流式写入 [MessageDigest]，避免把多 MB Base64 附件整块物化为 String / ByteArray；
     * 每段只算到思考块为止，最后一个思考块之后的内容不参与。
     */
    private fun JsonObject.thinkingEntries(service: String): List<ThinkingEntry> {
        val messages = getValue("messages").jsonArray
        var lastThinkingMsg = -1
        var lastThinkingBlock = -1
        for (msgIndex in messages.indices) {
            val content = messages[msgIndex].jsonObject["content"] as? JsonArray ?: continue
            for (blockIndex in content.indices) {
                if (content[blockIndex].isThinking()) {
                    lastThinkingMsg = msgIndex
                    lastThinkingBlock = blockIndex
                }
            }
        }
        if (lastThinkingMsg < 0) return emptyList()
        keyComputationsForTest++
        return buildList {
            val hasher = DigestHasher()
            hasher.writeTaggedString('V', service)
            hasher.writeElement(get("system"))
            hasher.writeElement(get("tools"))
            for (msgIndex in 0..lastThinkingMsg) {
                val message = messages[msgIndex]
                val messageObj = message.jsonObject
                hasher.writeByte('M'.code)
                hasher.writeElement(messageObj["role"])
                val content = messageObj["content"] as? JsonArray
                if (content == null) {
                    hasher.writeByte('R'.code)
                    hasher.writeElement(message)
                    continue
                }
                val blockEnd = if (msgIndex == lastThinkingMsg) lastThinkingBlock else content.lastIndex
                for (blockIndex in 0..blockEnd) {
                    val block = content[blockIndex]
                    hasher.writeByte('B'.code)
                    hasher.writeElement(block)
                    if (!block.isThinking()) continue
                    val key = hasher.finishHex()
                    add(ThinkingEntry(key = key, blockIndexKey = blockIndexKey(service, block)))
                    if (msgIndex < lastThinkingMsg || blockIndex < lastThinkingBlock) {
                        hasher.writeTaggedString('C', key)
                    }
                }
            }
        }
    }

    private fun blockIndexKey(service: String, block: JsonElement): String {
        val token = when (block.text("type")) {
            "thinking" -> block.text("signature")?.takeIf { it.isNotEmpty() }?.let { sig ->
                if (sig.length <= MAX_INLINE_TOKEN_CHARS) "s:$sig" else "sh:${hashString(sig)}"
            }
            "redacted_thinking" -> block.text("data")?.takeIf { it.isNotEmpty() }?.let { data ->
                if (data.length <= MAX_INLINE_TOKEN_CHARS) "r:$data" else "rh:${hashString(data)}"
            }
            else -> null
        } ?: "b:${hashElement(block)}"
        return "$service\u0000$token"
    }

    private fun hashString(text: String): String =
        DigestHasher().apply { writeLengthPrefixedString(text) }.finishHex()

    private fun hashElement(element: JsonElement): String =
        DigestHasher().apply { writeElement(element) }.finishHex()

    /** 服务端会合并连续的同角色消息和消息里的 system，那时报错里的下标对不上请求，返回 null。 */
    private fun JsonObject.thinkingPosition(error: String): Pair<Int, Int>? {
        val messages = getValue("messages").jsonArray.map { it.jsonObject }
        val roles = messages.map { it.text("role") }
        if (roles.any { it != "user" && it != "assistant" } || roles.zipWithNext().any { (a, b) -> a == b }) return null
        val (i, j) = BLOCK_POSITION.find(error)?.destructured ?: return null
        val block = (messages.getOrNull(i.toInt())?.get("content") as? JsonArray)?.getOrNull(j.toInt()) ?: return null
        return if (block.isThinking()) i.toInt() to j.toInt() else null
    }

    private fun JsonElement.text(key: String) = (this as? JsonObject)?.get(key)?.jsonPrimitiveOrNull?.contentOrNull

    private fun JsonElement.isThinking() = text("type").let { it == "thinking" || it == "redacted_thinking" }

    /**
     * 以固定 8 KiB 缓冲把 [JsonElement] 直接流式喂给 SHA-256，跳过任意层级的 `cache_control` 断点，
     * 保持前缀绑定的结构无歧义且不产生大对象拷贝。
     */
    private class DigestHasher {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val buf = ByteArray(8192)
        private var pos = 0

        fun writeByte(b: Int) {
            if (pos == buf.size) flush()
            buf[pos++] = b.toByte()
        }

        fun writeInt(value: Int) {
            if (pos + 4 > buf.size) flush()
            buf[pos++] = (value ushr 24).toByte()
            buf[pos++] = (value ushr 16).toByte()
            buf[pos++] = (value ushr 8).toByte()
            buf[pos++] = value.toByte()
        }

        fun writeTaggedString(tag: Char, text: String) {
            writeByte(tag.code)
            writeLengthPrefixedString(text)
        }

        fun writeLengthPrefixedString(text: String) {
            writeInt(text.length)
            var i = 0
            val len = text.length
            while (i < len) {
                val c = text[i]
                val code = c.code
                if (code < 0x80) {
                    if (pos == buf.size) flush()
                    buf[pos++] = code.toByte()
                    i++
                } else if (code < 0x800) {
                    if (pos + 2 > buf.size) flush()
                    buf[pos++] = (0xC0 or (code ushr 6)).toByte()
                    buf[pos++] = (0x80 or (code and 0x3F)).toByte()
                    i++
                } else if (c.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate()) {
                    val cp = Character.toCodePoint(c, text[i + 1])
                    if (pos + 4 > buf.size) flush()
                    buf[pos++] = (0xF0 or (cp ushr 18)).toByte()
                    buf[pos++] = (0x80 or ((cp ushr 12) and 0x3F)).toByte()
                    buf[pos++] = (0x80 or ((cp ushr 6) and 0x3F)).toByte()
                    buf[pos++] = (0x80 or (cp and 0x3F)).toByte()
                    i += 2
                } else {
                    if (pos + 3 > buf.size) flush()
                    buf[pos++] = (0xE0 or (code ushr 12)).toByte()
                    buf[pos++] = (0x80 or ((code ushr 6) and 0x3F)).toByte()
                    buf[pos++] = (0x80 or (code and 0x3F)).toByte()
                    i++
                }
            }
        }

        fun writeElement(element: JsonElement?) {
            when (element) {
                null -> writeByte('N'.code)
                is JsonNull -> writeByte('u'.code)
                is JsonPrimitive -> {
                    writeByte(if (element.isString) 'S'.code else 'P'.code)
                    writeLengthPrefixedString(element.content)
                }
                is JsonArray -> {
                    writeByte('['.code)
                    writeInt(element.size)
                    for (child in element) {
                        writeElement(child)
                    }
                    writeByte(']'.code)
                }
                is JsonObject -> {
                    writeByte('{'.code)
                    for ((key, value) in element) {
                        if (key == "cache_control") continue
                        writeByte('K'.code)
                        writeLengthPrefixedString(key)
                        writeElement(value)
                    }
                    writeByte('}'.code)
                }
            }
        }

        fun finishHex(): String {
            flush()
            return digest.digest().toHexString()
        }

        private fun flush() {
            if (pos > 0) {
                digest.update(buf, 0, pos)
                pos = 0
            }
        }
    }

    private companion object {
        const val MAX_REMEMBERED = 500
        const val MAX_INLINE_TOKEN_CHARS = 512
        // 官方说明只保证这句话不变，报错的其余部分可能改写。
        const val BOUND_ELSEWHERE = "The block is bound to a different conversation"
        val BLOCK_POSITION = Regex("""\bmessages\.(\d{1,6})\.content\.(\d{1,6})\b""")
    }
}
