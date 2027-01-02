package me.rerere.rikkihub.web.dto

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tavern.ActiveCharacter
import me.rerere.rikkihub.data.ai.tavern.linkedTavernSources
import me.rerere.rikkihub.data.ai.tavern.RegexScripts
import me.rerere.rikkihub.data.ai.tavern.TavernRegexes
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.freehand.ContextDisplay
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CharacterRecord
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.tavern.macro.MacroEnvNames
import me.rerere.tavern.regex.RegexScript
import kotlin.uuid.Uuid

/**
 * 网页端的「仅显示」正则：和 App 渲染时用同一个引擎、同一套宏环境，在服务端算好，随消息下发。
 * 存储里的文字不动，网页端编辑消息拿到的还是原文；`display` 里只有被正则改过的那几段（键是 part 的下标）。
 *
 * 深度 = 消息所在节点离会话末尾的距离（最新一条为 0），和 App 聊天列表提供的一样。
 * 没有「仅显示」脚本时什么都不做，不进正则引擎。
 */
class WebDisplayProjector(
    private val settingsStore: SettingsStore,
    runtime: TavernRuntime,
    private val characters: CharacterRepository? = null,
) {
    private val regexes = TavernRegexes(runtime)

    private data class CacheKey(
        val signature: Int,
        val role: MessageRole,
        val reasoning: Boolean,
        val depth: Int?,
        val text: String,
    )

    private val cacheLock = Any()

    private val cache = object : LinkedHashMap<CacheKey, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, String>?) = size > SETTLED_CACHE_SIZE
    }

    private val streamingCache = object : LinkedHashMap<CacheKey, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, String>?) = size > STREAMING_CACHE_SIZE
    }

    fun clearCache() {
        synchronized(cacheLock) {
            cache.clear()
            streamingCache.clear()
        }
        synchronized(characterCacheLock) {
            characterCacheGeneration++
            characterCache.clear()
        }
    }

    /** Invalidates cached character card records (one id or all) and dependent display entries. */
    fun invalidateCharacter(characterId: Uuid? = null) {
        synchronized(characterCacheLock) {
            characterCacheGeneration++
            if (characterId == null) {
                characterCache.clear()
            } else {
                characterCache.remove(characterId)
            }
        }
        synchronized(cacheLock) {
            cache.clear()
            streamingCache.clear()
        }
    }

    /** 有带深度范围的「仅显示」脚本时，会话多了或少了节点，所有节点的深度都变了，要整份重发。 */
    suspend fun dependsOnDepth(conversation: Conversation): Boolean =
        dependsOnDepth(conversation.assistantId, conversation.characterId)

    suspend fun dependsOnDepth(assistantId: Uuid, characterId: Uuid? = null): Boolean =
        contextFor(assistantId, characterId)?.depthMatters == true

    /** 整个会话：每个节点按它离末尾的距离算。 */
    suspend fun project(
        dto: ConversationDto,
        conversation: Conversation,
        isGenerating: Boolean = dto.isGenerating,
    ): ConversationDto {
        val settings = settingsStore.settingsFlow.value
        val owner = settings.assistants.find { it.id == conversation.assistantId }
        val sources = if (owner?.tavernMode == true) {
            conversation.linkedTavernSources(owner, settings, activeCharacter(settings, conversation.characterId))
        } else emptyList()
        val context = contextFor(conversation.assistantId, conversation.characterId)
        if (context == null) return if (sources.isEmpty()) dto else dto.copy(linkedTavernSources = sources)
        val last = dto.messages.lastIndex
        val projectedMessages = dto.messages.mapIndexed { index, node ->
            projectNode(context, node, last - index, isGenerating)
        }
        val projectedContextPartDisplay = dto.contextDisplay?.let {
            projectContextPartDisplay(context, it, dto.messages)
        }
        return dto.copy(
            linkedTavernSources = sources,
            messages = projectedMessages,
            contextPartDisplay = projectedContextPartDisplay,
        )
    }

    private suspend fun projectContextPartDisplay(
        context: Context,
        display: ContextDisplay,
        nodes: List<MessageNodeDto>,
    ): Map<String, Map<Int, String>>? {
        if (display.parts.isEmpty()) return null
        val last = nodes.lastIndex
        val metaByMsgId = HashMap<String, Pair<MessageRole, Int>>(nodes.size)
        nodes.forEachIndexed { index, node ->
            val depth = last - index
            val selected = node.messages.getOrNull(node.selectIndex) ?: node.messages.firstOrNull() ?: return@forEachIndexed
            val role = when (selected.role) {
                MessageRole.USER.name -> MessageRole.USER
                MessageRole.ASSISTANT.name -> MessageRole.ASSISTANT
                else -> null
            } ?: return@forEachIndexed
            metaByMsgId[selected.id] = role to depth
        }
        val rendered = LinkedHashMap<String, Map<Int, String>>()
        for ((msgId, marks) in display.parts) {
            val (role, depth) = metaByMsgId[msgId] ?: continue
            val perPart = LinkedHashMap<Int, String>()
            marks.forEachIndexed { index, mark ->
                if (mark.kind == ContextDisplay.Kind.TEXT && !mark.text.isNullOrEmpty()) {
                    val transformed = shown(
                        context = context,
                        text = mark.text,
                        role = role,
                        reasoning = false,
                        depthFromEnd = depth,
                        isUnsettledStreaming = false,
                    )
                    if (transformed != mark.text) {
                        perPart[index] = transformed
                    }
                }
            }
            if (perPart.isNotEmpty()) {
                rendered[msgId] = perPart
            }
        }
        return rendered.ifEmpty { null }
    }

    /** 一个节点（流式更新用）。 */
    suspend fun projectNode(
        node: MessageNodeDto,
        conversation: Conversation,
        nodeIndex: Int,
        nodeCount: Int = conversation.messageNodes.size,
        isGenerating: Boolean = false,
    ): MessageNodeDto =
        projectNode(node, nodeIndex, nodeCount, conversation.assistantId, conversation.characterId, isGenerating)

    /** 一个节点（流式更新用）：[nodeIndex] 是它在会话里的下标，[nodeCount] 是节点总数。 */
    suspend fun projectNode(
        node: MessageNodeDto,
        nodeIndex: Int,
        nodeCount: Int,
        assistantId: Uuid,
        characterId: Uuid? = null,
        isGenerating: Boolean = false,
    ): MessageNodeDto {
        val context = contextFor(assistantId, characterId) ?: return node
        return projectNode(context, node, nodeCount - 1 - nodeIndex, isGenerating)
    }

    private class Context(
        val scripts: List<RegexScript>,
        val names: MacroEnvNames,
        val globalVars: JsonObject,
        val signature: Int,
        val depthMatters: Boolean,
    )

    private class CachedCharacter(val loadedAtNanos: Long, val record: CharacterRecord?)

    private val characterCacheLock = Any()
    private var characterCacheGeneration = 0L
    private val characterCache = object : LinkedHashMap<Uuid, CachedCharacter>(CHARACTER_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uuid, CachedCharacter>?): Boolean =
            size > CHARACTER_CACHE_SIZE
    }

    internal fun characterCacheSizeForTest(): Int = synchronized(characterCacheLock) { characterCache.size }

    /**
     * 会话绑的角色。流式更新每一帧都会来问，所以短时间内用有界 access-order LRU（上限 32，含查空）缓存，
     * 锁外加载并用代次防过期回填，[clearCache] 同步失效。
     */
    private suspend fun activeCharacter(settings: Settings, characterId: Uuid?): ActiveCharacter? {
        if (characterId == null || characters == null) return null
        val now = System.nanoTime()
        val (cached, observedGen) = synchronized(characterCacheLock) {
            val entry = characterCache[characterId]?.takeIf { now - it.loadedAtNanos < CHARACTER_CACHE_NANOS }
            entry to characterCacheGeneration
        }
        val record = if (cached != null) {
            cached.record
        } else {
            val loaded = characters.get(characterId)
            val loadedAt = System.nanoTime()
            synchronized(characterCacheLock) {
                if (characterCacheGeneration == observedGen) {
                    characterCache[characterId] = CachedCharacter(loadedAt, loaded)
                }
            }
            loaded
        }
        return record?.let { ActiveCharacter.of(it, settings) }
    }

    private suspend fun contextFor(assistantId: Uuid, characterId: Uuid?): Context? {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.assistants.firstOrNull { it.id == assistantId }
        val character = activeCharacter(settings, characterId)
        val scripts = displayScripts(settings, assistant, character)
        if (scripts.isEmpty()) return null
        val names = regexes.namesFor(settings, assistant, character)
        val globalVars = settings.tavern.globalVariables
        // 脚本的替换串里可以有宏，结果会随用户名、助手名、角色名和全局变量变，所以它们也进缓存键
        val signature = listOf(scripts, globalVars, names).hashCode()
        return Context(
            scripts = scripts,
            names = names,
            globalVars = globalVars,
            signature = signature,
            depthMatters = scripts.any { it.minDepth != null || it.maxDepth != null },
        )
    }

    private fun displayScripts(
        settings: Settings,
        assistant: Assistant?,
        character: ActiveCharacter?,
    ): List<RegexScript> = RegexScripts.of(settings, assistant, character).filter { it.markdownOnly && !it.disabled }

    private suspend fun projectNode(
        context: Context,
        node: MessageNodeDto,
        depthFromEnd: Int,
        isGenerating: Boolean,
    ): MessageNodeDto = node.copy(
        messages = node.messages.map { projectMessage(context, it, depthFromEnd, isGenerating) }
    )

    private suspend fun projectMessage(
        context: Context,
        message: MessageDto,
        depthFromEnd: Int,
        isGenerating: Boolean,
    ): MessageDto {
        val role = when (message.role) {
            MessageRole.USER.name -> MessageRole.USER
            MessageRole.ASSISTANT.name -> MessageRole.ASSISTANT
            else -> return message
        }
        val isUnsettledStreaming = isGenerating &&
            role == MessageRole.ASSISTANT &&
            message.finishedAt == null
        val display = LinkedHashMap<Int, String>()
        message.parts.forEachIndexed { index, part ->
            val (text, reasoning) = when (part) {
                is UIMessagePart.Text -> part.text to false
                is UIMessagePart.Reasoning -> part.reasoning to true
                else -> return@forEachIndexed
            }
            if (text.isEmpty()) return@forEachIndexed
            val shown = shown(context, text, role, reasoning, depthFromEnd, isUnsettledStreaming)
            if (shown != text) display[index] = shown
        }
        return if (display.isEmpty()) message else message.copy(display = display)
    }

    private suspend fun shown(
        context: Context,
        text: String,
        role: MessageRole,
        reasoning: Boolean,
        depthFromEnd: Int,
        isUnsettledStreaming: Boolean,
    ): String {
        val key = CacheKey(
            context.signature,
            role,
            reasoning,
            if (context.depthMatters) depthFromEnd else null,
            text,
        )
        synchronized(cacheLock) {
            cache[key] ?: if (isUnsettledStreaming) streamingCache[key] else null
        }?.let { return it }
        val result = try {
            regexes.displayPrepared(
                text = text,
                role = role,
                depth = depthFromEnd,
                scripts = context.scripts,
                names = context.names,
                globalVars = context.globalVars,
                isReasoning = reasoning,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            text // 脚本坏了不该让整条消息发不出去，显示原文
        }
        synchronized(cacheLock) {
            if (isUnsettledStreaming) {
                streamingCache[key] = result
            } else {
                cache[key] = result
            }
        }
        return result
    }

    private companion object {
        const val SETTLED_CACHE_SIZE = 512
        const val STREAMING_CACHE_SIZE = 32
        const val CHARACTER_CACHE_SIZE = 32
        const val CHARACTER_CACHE_NANOS = 2_000_000_000L
    }
}
