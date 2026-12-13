package me.rerere.rikkihub.data.ai.tavern

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Dice
import me.rerere.tavern.core.SystemTavernClock
import me.rerere.tavern.core.SystemTavernRandom
import me.rerere.tavern.core.TavernClock
import me.rerere.tavern.core.TavernRandom
import me.rerere.tavern.macro.MacroEnvCharacter
import me.rerere.tavern.macro.MacroEnvNames
import me.rerere.tavern.regex.RegexParams
import me.rerere.tavern.regex.RegexPlacement
import me.rerere.tavern.variable.VariableScope
import me.rerere.tavern.variable.Variables
import kotlin.random.Random
import kotlin.uuid.Uuid

/** 发送时处理后的用户输入，以及宏求值之后要保存的变量。 */
class ProcessedInput(
    val parts: List<UIMessagePart>,
    /** 变量被改过时的新会话状态（`tavern_metadata`），否则为 null。 */
    val metadata: JsonObject?,
    /** 全局变量被改过时的新值，否则为 null。 */
    val globalVariables: JsonObject?,
)

/**
 * 用户输入进入聊天之前的处理（`ST:public/script.js` 发送路径）：先跑 USER_INPUT 正则，再求宏，结果存进消息。
 * 存下来的是求值后的文本：之后每次请求都原样使用，`{{cur_date}}` 不会随日期变化而改写历史，提示词缓存也稳定。
 * 骰子也在这里掷：提示词和用户输入用同一个宏会话求值，结果记在消息上（见 [DiceRecord]）。
 */
class TavernInputProcessor(private val runtime: TavernRuntime) {

    /** 发送：正则 + 宏，再按优先级掷 [dice]。 */
    suspend fun processSend(
        parts: List<UIMessagePart>,
        assistant: Assistant,
        settings: Settings,
        model: Model,
        conversationId: Uuid?,
        metadata: JsonObject,
        history: List<UIMessage>,
        ownMacros: Map<String, () -> String>,
        clock: TavernClock = SystemTavernClock,
        random: TavernRandom = SystemTavernRandom,
        character: ActiveCharacter? = null,
        dice: List<Dice> = emptyList(),
        diceRandom: Random = Random.Default,
        variableOverrides: JsonObject? = null,
    ): ProcessedInput {
        val scripts = RegexScripts.of(settings, assistant, character)
        val input = InputSession(assistant, settings, model, conversationId, metadata, history, ownMacros, clock, random, character, variableOverrides)
        val session = input.session
        val processed = parts.map { part ->
            if (part !is UIMessagePart.Text) return@map part
            session.input = part.text
            val regexed = runtime.regexEngine.getRegexedString(scripts, part.text, RegexPlacement.USER_INPUT, session.regexHost)
            part.copy(text = session.evaluate(regexed))
        }
        // 掷骰记录只由这里写：客户端（例如网页端）带来的一律丢掉
        return input.result(if (dice.isEmpty()) DiceRecord.strip(processed) else input.rollDice(processed, dice, diceRandom))
    }

    /**
     * 重掷：用户文字已经在发送时求过宏，这里不再碰它，只把 [dice] 重新掷一次换掉旧记录。
     * 提示词的宏照常求值，变量的改动和发送时一样保存。
     */
    fun processReroll(
        parts: List<UIMessagePart>,
        dice: List<Dice>,
        assistant: Assistant,
        settings: Settings,
        model: Model,
        conversationId: Uuid?,
        metadata: JsonObject,
        history: List<UIMessage>,
        ownMacros: Map<String, () -> String>,
        character: ActiveCharacter? = null,
        diceRandom: Random = Random.Default,
        variableOverrides: JsonObject? = null,
    ): ProcessedInput {
        val input = InputSession(
            assistant, settings, model, conversationId, metadata, history, ownMacros,
            SystemTavernClock, SystemTavernRandom, character, variableOverrides,
        )
        return input.result(input.rollDice(parts, dice, diceRandom))
    }

    /** 一次输入处理用的宏会话，以及它改动的会话变量和全局变量。 */
    private inner class InputSession(
        assistant: Assistant,
        settings: Settings,
        model: Model,
        conversationId: Uuid?,
        metadata: JsonObject,
        history: List<UIMessage>,
        ownMacros: Map<String, () -> String>,
        clock: TavernClock,
        random: TavernRandom,
        character: ActiveCharacter?,
        private val variableOverrides: JsonObject?,
    ) {
        private val state = TavernConversationState.from(metadata)
        private val local = state.localScope(variableOverrides)
        private val global = VariableScope(settings.tavern.globalVariables)
        val session: MacroSession

        init {
            val userName = RikkihubMacros.userName(settings)
            val charName = RikkihubMacros.charName(assistant, character)
            fun session(card: MacroEnvCharacter) = MacroSession(
                engine = runtime.macroEngine,
                names = MacroEnvNames.solo(userName, charName),
                variables = Variables(local, global),
                model = model.modelId,
                ownMacros = ownMacros,
                chat = TurnPreparation.chatLines(history, userName, charName),
                character = card,
                clock = clock,
                random = random,
                chatId = conversationId?.toString(),
            )
            session = session(CardFields.compute(session(MacroEnvCharacter()), character, settings).macroEnv())
        }

        fun rollDice(parts: List<UIMessagePart>, dice: List<Dice>, random: Random): List<UIMessagePart> {
            session.input = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            return DiceRecord.attach(parts, DiceRecord.roll(dice, random, session::evaluate))
        }

        fun result(parts: List<UIMessagePart>) = ProcessedInput(
            parts = parts,
            metadata = if (local.dirty) state.copy(variables = state.savedVariables(local, variableOverrides)).toMetadata() else null,
            globalVariables = if (global.dirty) global.toJson() else null,
        )
    }

    /** 编辑已发送的消息：只跑标了「编辑时运行」的脚本，不再求宏（宏在发送时求过一次了）。 */
    suspend fun processEdit(
        parts: List<UIMessagePart>,
        assistant: Assistant,
        settings: Settings,
        character: ActiveCharacter? = null,
    ): List<UIMessagePart> {
        val scripts = RegexScripts.of(settings, assistant, character)
        if (scripts.none { it.runOnEdit && !it.disabled }) return parts
        val host = TavernRegexes(runtime).hostFor(settings, assistant, character)
        return parts.map { part ->
            if (part !is UIMessagePart.Text) part
            else part.copy(
                text = runtime.regexEngine.getRegexedString(
                    scripts, part.text, RegexPlacement.USER_INPUT, host, RegexParams(isEdit = true),
                )
            )
        }
    }
}
