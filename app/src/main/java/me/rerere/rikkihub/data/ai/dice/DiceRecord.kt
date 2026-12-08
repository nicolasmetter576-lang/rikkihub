package me.rerere.rikkihub.data.ai.dice

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.ai.transformers.appendText
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Dice
import me.rerere.rikkihub.data.model.DicePosition
import me.rerere.rikkihub.data.model.DiceRules
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.random.Random
import kotlin.uuid.Uuid

/** 一个骰子在一条消息上的结果。[text] 是求值后要插入的提示词，空串表示这一轮什么都不插。 */
@Serializable
data class DiceResult(
    val id: String,
    val name: String,
    /** 编号后的标签名（同名骰子按优先级加 `_1`、`_2`…）。 */
    val tag: String,
    val position: DicePosition,
    /** 掷法的写法：`1–20`、`2d6+3`。 */
    val roll: String,
    val value: Int,
    /** 表达式骰每颗的点数；区间骰为空。 */
    val faces: List<Int> = emptyList(),
    val label: String = "",
    val text: String = "",
)

@Serializable
private data class DiceRecordJson(val v: Int = 1, val results: List<DiceResult> = emptyList())

/**
 * 骰子记录：发送时掷好、求值好，存在这条用户消息第一个能带 metadata 的 part（文字、图片、文档）上，
 * 之后每次请求都原样使用（提示词缓存稳定），删分支、重新生成都不用另外清理。
 */
object DiceRecord {
    const val KEY = "dice"

    /** 本次发送生效的骰子：选用规则同提示词库（助手允许按会话注入就看会话，否则看助手），按骰子库顺序。 */
    fun selected(assistant: Assistant, settings: Settings, conversationDiceIds: Set<Uuid>): List<Dice> {
        val ids = if (assistant.allowConversationPromptInjection) conversationDiceIds else assistant.diceIds
        if (ids.isEmpty()) return emptyList()
        return settings.dice.filter { it.enabled && it.id in ids }
    }

    /**
     * 按优先级逐个掷骰。同一标签名出现两次以上时，这些骰子全部按优先级编号（结果为空的也占号），
     * 这样同一个会话里 `dice_2` 始终指同一个骰子。[evaluate] 是发送时的宏求值。
     */
    fun roll(dice: List<Dice>, random: Random, evaluate: (String) -> String): List<DiceResult> {
        val counts = dice.groupingBy { it.tag }.eachCount()
        val seen = HashMap<String, Int>()
        return dice.map { die ->
            val tag = if ((counts[die.tag] ?: 0) > 1) "${die.tag}_${seen.merge(die.tag, 1, Int::plus)}" else die.tag
            val thrown = DiceRules.roll(die.roll, random)
            val outcome = DiceRules.outcomeOf(die, thrown.value)
            DiceResult(
                id = die.id.toString(),
                name = die.name,
                tag = tag,
                position = die.position,
                roll = DiceRules.format(die.roll),
                value = thrown.value,
                faces = thrown.faces,
                label = outcome?.label.orEmpty(),
                text = outcome?.prompt?.takeIf { it.isNotBlank() }?.let(evaluate)?.trim().orEmpty(),
            )
        }
    }

    fun decode(element: JsonElement?): List<DiceResult>? {
        if (element !is JsonObject) return null
        return runCatching { JsonInstant.decodeFromJsonElement(DiceRecordJson.serializer(), element).results }.getOrNull()
    }

    fun of(parts: List<UIMessagePart>): List<DiceResult>? = parts.firstNotNullOfOrNull { decode(it.metadata?.get(KEY)) }

    fun of(message: UIMessage): List<DiceResult>? = if (message.role == MessageRole.USER) of(message.parts) else null

    /** 把结果挂到第一个能带 metadata 的 part 上（先去掉旧记录）；没有这类 part 时只去掉旧记录。 */
    fun attach(parts: List<UIMessagePart>, results: List<DiceResult>): List<UIMessagePart> {
        val stripped = strip(parts)
        if (results.isEmpty()) return stripped
        val index = stripped.indexOfFirst { it is UIMessagePart.Text || it is UIMessagePart.Image || it is UIMessagePart.Document }
        if (index < 0) return stripped
        val part = stripped[index]
        val record = JsonInstant.encodeToJsonElement(DiceRecordJson.serializer(), DiceRecordJson(results = results))
        val metadata = JsonObject((part.metadata ?: JsonObject(emptyMap())) + (KEY to record))
        return stripped.toMutableList().apply { this[index] = part.withMetadata(metadata) }
    }

    fun strip(parts: List<UIMessagePart>): List<UIMessagePart> {
        if (parts.none { it.metadata?.containsKey(KEY) == true }) return parts
        return parts.map { part ->
            val metadata = part.metadata ?: return@map part
            if (!metadata.containsKey(KEY)) part
            else part.withMetadata(JsonObject(metadata - KEY).takeIf { it.isNotEmpty() })
        }
    }

    /** 某个位置要插入的文字：结果按优先级，每个写成 `<tag>\n提示词\n</tag>`，之间空一行；没有可插的返回 null。 */
    fun block(results: List<DiceResult>, position: DicePosition): String? =
        results.filter { it.position == position && it.text.isNotEmpty() }
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n\n") { "<${it.tag}>\n${it.text}\n</${it.tag}>" }

    /**
     * 把这条用户消息冻结的顶部 / 尾部块并进文字：顶部并进第一个文字段开头，尾部并进最后一个文字段末尾，
     * 消息只有一个文字段时仍是一个文字段（有的网关只认字符串 content）；没有文字段（纯图片、文档）时才另加一段。
     * 不是用户消息、合成消息、没有记录的原样返回。
     */
    fun withUserBlocks(message: UIMessage): UIMessage {
        if (message.role != MessageRole.USER || message.isSynthetic) return message
        val results = of(message.parts) ?: return message
        val top = block(results, DicePosition.USER_TOP)
        val bottom = block(results, DicePosition.USER_BOTTOM)
        if (top == null && bottom == null) return message
        return message.copy(parts = message.parts.withTextAround(top?.let { "$it\n\n" }, bottom?.let { "\n\n$it" }))
    }

    /** 系统提示词顶部 / 末尾的块：只看最后一条真实用户消息（不算合成消息、压缩检查点）的结果。 */
    fun systemBlock(messages: List<UIMessage>, position: DicePosition): String? {
        val last = messages.lastOrNull { it.role == MessageRole.USER && !it.isSynthetic && !it.isContextCheckpoint } ?: return null
        return of(last)?.let { block(it, position) }
    }

    /** 两个系统位置的块，顶部在前（CLI 的本轮前置内容、Token 统计）。 */
    fun systemBlocks(messages: List<UIMessage>): List<String> =
        listOfNotNull(systemBlock(messages, DicePosition.SYSTEM_TOP), systemBlock(messages, DicePosition.SYSTEM_END))

    private fun UIMessagePart.withMetadata(metadata: JsonObject?): UIMessagePart = when (this) {
        is UIMessagePart.Text -> copy(metadata = metadata)
        is UIMessagePart.Image -> copy(metadata = metadata)
        is UIMessagePart.Document -> copy(metadata = metadata)
        is UIMessagePart.Video -> copy(metadata = metadata)
        is UIMessagePart.Audio -> copy(metadata = metadata)
        else -> this
    }
}

private fun List<UIMessagePart>.withTextAround(prefix: String?, suffix: String?): List<UIMessagePart> {
    val first = indexOfFirst { it is UIMessagePart.Text }
    if (first < 0) return listOfNotNull(prefix?.let { UIMessagePart.Text(it) }) + this + listOfNotNull(suffix?.let { UIMessagePart.Text(it) })
    val last = indexOfLast { it is UIMessagePart.Text }
    return mapIndexed { index, part ->
        if (part !is UIMessagePart.Text || (index != first && index != last)) return@mapIndexed part
        val before = if (index == first) prefix.orEmpty() else ""
        val after = if (index == last) suffix.orEmpty() else ""
        part.copy(text = before + part.text + after)
    }
}

/**
 * 请求时插入冻结的骰子结果（只给模型看）。排在所有输入转换器之后：
 * - 用户消息顶部 / 尾部：[DiceRecord.withUserBlocks]，消息模板、提示词正则都不会碰到它。
 * - 系统提示词顶部 / 末尾：插在第一条 system 消息最前 / 最后（末尾在工作区提醒、标题约定之后），没有 system 消息就插一条。
 */
object DiceTransformer : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
        val withUserBlocks = messages.map(DiceRecord::withUserBlocks)
        val top = DiceRecord.systemBlock(messages, DicePosition.SYSTEM_TOP)
        val end = DiceRecord.systemBlock(messages, DicePosition.SYSTEM_END)
        if (top == null && end == null) return withUserBlocks
        val systemIndex = withUserBlocks.indexOfFirst { it.role == MessageRole.SYSTEM }
        if (systemIndex < 0) {
            return listOf(UIMessage.system(listOfNotNull(top, end).joinToString("\n\n")).copy(isSynthetic = true)) + withUserBlocks
        }
        var system = withUserBlocks[systemIndex]
        if (top != null) system = system.copy(parts = system.parts.withTextAround("$top\n\n", null))
        if (end != null) system = system.appendText("\n\n$end")
        return withUserBlocks.toMutableList().apply { this[systemIndex] = system.copy(isSynthetic = true) }
    }
}
