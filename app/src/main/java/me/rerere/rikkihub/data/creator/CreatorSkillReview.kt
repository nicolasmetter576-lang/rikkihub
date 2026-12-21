package me.rerere.rikkihub.data.creator

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.effectiveApiKeyEntries
import me.rerere.rikkihub.data.creator.runtime.CreatorSkillEngine
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.management.common.DiffLine
import me.rerere.rikkihub.data.management.common.ManagementDomain
import me.rerere.rikkihub.data.management.ports.BoardAssetStoreOp
import me.rerere.rikkihub.data.management.ports.StoreOperationCodec
import me.rerere.rikkihub.data.management.proposal.Proposal
import me.rerere.rikkihub.utils.JsonInstant

private val idPattern = Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")

internal fun creatorSkillReview(
    proposal: Proposal,
    settings: Settings,
    chinese: Boolean,
): Pair<String, List<DiffLine>> {
    fun tr(zh: String, en: String) = if (chinese) zh else en
    val title = when (proposal.commandDomain) {
        ManagementDomain.QUICK_MESSAGE -> tr("快捷消息", "Quick message")
        ManagementDomain.MODE_INJECTION -> tr("提示词库", "Prompt library")
        ManagementDomain.WORLD_BOOK -> tr("世界书", "Lorebook")
        ManagementDomain.ASSISTANT -> tr("助手", "Assistant")
        ManagementDomain.MODEL_AND_PROMPT_DEFAULTS -> tr("提供商、模型和默认值", "Providers, models and defaults")
        ManagementDomain.SUBAGENT_PRESET -> tr("专家", "Specialist")
        ManagementDomain.USER_SKILL -> tr("技能", "Skill")
        ManagementDomain.CONVERSATION -> tr("对话", "Conversation")
        ManagementDomain.CHARACTER -> tr("角色卡", "Character")
        ManagementDomain.DICE -> tr("骰子", "Dice")
        ManagementDomain.BOARD_ASSET -> tr("看板模板与皮肤", "Board templates and skins")
    }
    fun decode(value: String?): String? {
        if (value == null || !value.startsWith('"')) return value
        return runCatching { (JsonInstant.parseToJsonElement(value) as JsonPrimitive).content }.getOrDefault(value)
    }
    val names = buildMap {
        for (assistant in settings.assistants) {
            val tags = settings.assistantTags.filter { it.id in assistant.tags }.joinToString { it.name }
            put(assistant.id.toString(), listOf(assistant.name.ifBlank { tr("默认助手", "Default assistant") }, tags, assistant.cardNote).filter { it.isNotBlank() }.joinToString(" · "))
        }
        settings.quickMessages.forEach { put(it.id.toString(), it.title) }
        settings.lorebooks.forEach { put(it.id.toString(), it.name) }
        settings.dice.forEach { put(it.id.toString(), it.name) }
        settings.providers.forEach { provider ->
            put(provider.id.toString(), provider.name)
            provider.models.forEach { put(it.id.toString(), it.displayName.ifBlank { it.modelId }) }
        }
        for (line in proposal.diffSummary) {
            if (line.path.substringAfterLast('.') !in setOf("title", "name", "displayName")) continue
            val id = line.path.substringAfterLast('[').substringBefore(']')
            if (id in proposal.hostAssignedIds.values) decode(line.after)?.let { put(id, it) }
        }
    }
    fun named(value: String) = idPattern.replace(value) { match ->
        val name = names[match.value].orEmpty()
        if (name.isBlank() || CreatorSkillEngine.containsCredential(name)) match.value
        else "$name · #${match.value.take(6)}"
    }
    val labels = mapOf(
        "title" to tr("标题", "Title"), "name" to tr("名称", "Name"), "content" to tr("内容", "Content"),
        "systemPrompt" to tr(if (proposal.commandDomain == ManagementDomain.SUBAGENT_PRESET) "专家提示词" else "系统提示词", "System prompt"),
        "baseUrl" to tr("API 基础地址", "Endpoint"),
        "quickMessageIds" to tr("可用快捷消息 · 使用该助手的所有对话", "Quick messages for all chats using this assistant"),
        "lorebookIds" to tr("世界书", "Lorebooks"), "enabledSkills" to tr("启用的技能", "Enabled skills"),
        "chatModelId" to tr("聊天模型", "Chat model"), "enabled" to tr("启用", "Enabled"),
        "modelId" to tr("模型 ID", "Model ID"), "displayName" to tr("显示名称", "Display name"),
        "customSystemPrompt" to tr("对话系统提示词", "Conversation system prompt"),
        "modeInjectionIds" to tr("提示词库", "Prompt library"),
        "diceIds" to tr("骰子", "Dice"),
        "workspaceCwd" to tr("工作目录", "Working directory"),
        "isPinned" to tr("置顶", "Pinned"),
        "messageTemplate" to tr("消息模板", "Message template"),
        "temperature" to tr("温度", "Temperature"),
        "maxTokens" to tr("最大输出 Token 数", "Max output tokens"),
        "reasoningLevel" to tr("思考强度", "Reasoning effort"),
        "enableMemory" to tr("启用记忆", "Enable memory"),
        "enableTimeReminder" to tr("时间提醒", "Time reminder"),
        "first_mes" to tr("开场白", "Opening message"),
        "alternate_greetings" to tr("备选开场白", "Alternate greetings"),
        "mes_example" to tr("对话示例", "Example dialogue"),
        "system_prompt" to tr("主提示词覆盖", "Main prompt override"),
        "post_history_instructions" to tr("历史之后的指令", "Post-history instructions"),
        "modelSelection" to tr("模型选择", "Model selection"),
        "acceptContext" to tr("接收任务上下文", "Accept task context"),
        "maxSteps" to tr("最大步数", "Max steps"),
    )
    val rows = buildList {
        for (line in proposal.diffSummary) {
            val field = line.path.substringAfterLast('.')
            val owner = line.path.substringBeforeLast('.', "")
            val path = labels[field]?.let { label ->
                val rawId = owner.substringAfterLast('[').removeSuffix("]")
                if (rawId in names && !owner.contains("].")) {
                    val name = names.getValue(rawId)
                    if (name.isNotBlank() && !CreatorSkillEngine.containsCredential(name) && names.values.count { it == name } == 1)
                        "$name · $label" else named(rawId) + " · " + label
                }
                else named(owner) + " · " + label
            } ?: named(line.path)
            val sensitive = line.secret || listOfNotNull(line.before, line.after).any(CreatorSkillEngine::containsCredential)
            fun value(input: String?): String? {
                if (input == null || sensitive) return null
                return if (field.endsWith("Ids") || field.endsWith("Id")) named(input)
                    else decode(input)
            }
            add(DiffLine(path, value(line.before), value(line.after), sensitive))
            if (field in setOf("baseUrl", "chatCompletionsPath", "vertexAI", "useResponseApi") && line.before != null) {
                val id = owner.substringAfterLast('[').removeSuffix("]")
                val provider = settings.providers.firstOrNull { it.id.toString() == id }
                val carries = provider != null && (provider.customHeaders.isNotEmpty() ||
                    provider.models.any { it.customHeaders.isNotEmpty() } ||
                    provider.effectiveApiKeyEntries().any { it.key.isNotBlank() })
                add(DiffLine(tr("凭证去向", "Credential destination"), null, if (carries)
                    tr("请求将向新地址发送已保存的凭证或请求头，请核对地址。", "Requests will send saved credentials or headers to the new endpoint.")
                else tr("已更新请求地址。", "Request destination updated.")))
            }
        }
        for (step in proposal.steps) {
            val op = StoreOperationCodec.decode(step.opJson)
            if (op is BoardAssetStoreOp) {
                val before = when (op) {
                    is BoardAssetStoreOp.Put -> op.previousJson
                    is BoardAssetStoreOp.Delete -> op.previousJson
                }
                val after = (op as? BoardAssetStoreOp.Put)?.json
                val secret = listOfNotNull(before, after).any(CreatorSkillEngine::containsCredential)
                add(DiffLine("${op.kind.wire} · ${op.id}", before.takeUnless { secret }, after.takeUnless { secret }, secret))
            }
        }
    }
    return title to rows
}
