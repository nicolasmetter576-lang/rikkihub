package me.rerere.ai.provider.providers.claude

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.util.HttpException
import me.rerere.common.http.jsonPrimitiveOrNull
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.util.Collections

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
    /** 被去掉的最后一个思考块（连同它的前文）到那次去掉的全部思考块。 */
    private val repairs = recentMap<List<String>>()

    /** 按报错位置去掉后仍被拒收的服务。网关可能改动过消息，下次直接去掉全部思考。 */
    private val unreliablePositions = recentMap<Boolean>()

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

    private inner class Attempt(service: String, private val original: JsonObject) {
        private val service = "$service\n${original["model"]}"
        private val keys by lazy(LazyThreadSafetyMode.NONE) { original.thinkingKeys(this.service) }
        private var dropped: Set<String> = if (repairs.isEmpty() || !original.hasThinking()) emptySet() else
            keys.flatMapTo(hashSetOf()) { repairs[it].orEmpty() }
        private var removed: List<String>? = null
        private var byPosition = false

        /** 当前请求里还留着的思考块：位置到键。 */
        private var kept: Map<Pair<Int, Int>, String> = emptyMap()
        var body: JsonObject = if (dropped.isEmpty()) original else render()
            private set

        fun accepted() {
            removed?.let { repairs[it.last()] = it }
        }

        /** 每次请求只补救一次。返回 false 表示原样报错。 */
        fun recover(error: Throwable): Boolean {
            val message = generateSequence(error) { it.cause }.take(8)
                .firstOrNull { it is HttpException && it.statusCode == 400 }?.message ?: return false
            if (BOUND_ELSEWHERE !in message) return false
            if (removed != null) {
                if (byPosition) unreliablePositions[service] = true
                return false
            }
            val position = if (service in unreliablePositions) null else body.thinkingPosition(message)
            if (kept.isEmpty()) render()
            val remaining = kept.values.toList()
            if (remaining.isEmpty()) return false
            val stale = remaining.drop(position?.let { remaining.indexOf(kept.getValue(it)) } ?: 0)
            dropped = dropped + stale
            body = render()
            byPosition = position != null
            removed = stale
            logger.warn("Resending without ${stale.size} thinking block(s) bound to an earlier version of the conversation")
            return true
        }

        /** 原请求去掉 [dropped]。只剩思考块的消息整条去掉，接口不接受空内容。 */
        private fun render(): JsonObject {
            val order = keys.iterator()
            val left = linkedMapOf<Pair<Int, Int>, String>()
            val messages = mutableListOf<JsonElement>()
            for (message in original.getValue("messages").jsonArray) {
                val content = message.jsonObject["content"] as? JsonArray
                val blocks = mutableListOf<JsonElement>()
                for (block in content.orEmpty()) {
                    if (block.isThinking()) {
                        val key = order.next()
                        if (key in dropped) continue
                        left[messages.size to blocks.size] = key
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

    private fun JsonObject.hasThinking() = getValue("messages").jsonArray.any { message ->
        (message.jsonObject["content"] as? JsonArray)?.any { it.isThinking() } == true
    }

    /**
     * 按请求里的顺序给每个思考块一个键，包含它之前的全部内容和思考。思考链中间少了一块，后面的键也随之不同。
     * 每段只算到思考块为止，最后一个思考块之后的内容不参与。
     */
    private fun JsonObject.thinkingKeys(service: String): List<String> = buildList {
        val segment = mutableListOf<Any?>(service, get("system")?.withoutCacheMarks(), get("tools")?.withoutCacheMarks())
        for (message in getValue("messages").jsonArray) {
            segment += message.jsonObject["role"]
            val content = message.jsonObject["content"] as? JsonArray
            if (content == null) segment += message
            for (block in content.orEmpty()) {
                segment += block.withoutCacheMarks()
                if (!block.isThinking()) continue
                val digest = MessageDigest.getInstance("SHA-256")
                segment.forEach { digest.update("$it\n".toByteArray()) }
                val key = digest.digest().toHexString()
                add(key)
                segment.clear()
                segment += key
            }
        }
    }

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

    /** 缓存断点每次请求都会移动，不算内容。 */
    private fun JsonElement.withoutCacheMarks(): JsonElement = when (this) {
        is JsonArray -> JsonArray(map { it.withoutCacheMarks() })
        is JsonObject -> if ("cache_control" in this) JsonObject(this - "cache_control") else this
        else -> this
    }

    private companion object {
        const val MAX_REMEMBERED = 500
        // 官方说明只保证这句话不变，报错的其余部分可能改写。
        const val BOUND_ELSEWHERE = "The block is bound to a different conversation"
        val BLOCK_POSITION = Regex("""\bmessages\.(\d{1,6})\.content\.(\d{1,6})\b""")

        fun <T> recentMap(): MutableMap<String, T> = Collections.synchronizedMap(object : LinkedHashMap<String, T>() {
            override fun removeEldestEntry(eldest: Map.Entry<String, T>) = size > MAX_REMEMBERED
        })
    }
}
