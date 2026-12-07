package me.rerere.rikkihub.data.ai.prompts

import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTemplate
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tavern.RikkihubMacros
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import java.security.MessageDigest

/**
 * 助手选了模板就用助手的，没选（或选的模板已被删除）跟随全局，全局的也找不到就是原版·英。
 * 引用悬空不改写数据，只在这里回落。
 */
fun Settings.promptTemplateFor(assistant: Assistant?): PromptTemplate {
    val data = PromptRegistry.data
    fun find(id: String?): PromptTemplate? =
        id?.let { data.builtins[it] ?: promptTemplates.firstOrNull { template -> template.id == it } }
    return find(assistant?.promptTemplateId) ?: find(promptTemplateId) ?: data.builtins.getValue(PromptRegistry.ORIGINAL_EN)
}

/** 导入模板时，文字里写死这些工具名要提醒（应当写成 `{{tool:名字}}`）；太短、像普通单词的不算。 */
val promptKnownToolNames: Set<String> by lazy {
    BuiltinToolCatalog.all.filter { it.isTool && it.variantOf == null && '_' in it.id }.mapTo(HashSet()) { it.id }
}

/** 全局选择和助手选择里还在引用的模板 id，包括已经删掉的。 */
private fun Settings.referencedPromptTemplateIds(): Set<String> =
    assistants.mapNotNullTo(HashSet()) { it.promptTemplateId }.apply { add(promptTemplateId) }

/**
 * 导入预览时看到的状态：同 id 模板的内容，以及哪里在引用它。提交时不一致（别处改过它、
 * 或有助手刚选了它）就要重新预览。
 */
fun Settings.promptImportState(id: String): String {
    val existing = promptTemplates.firstOrNull { it.id == id }
    val references = assistants.filter { it.promptTemplateId == id }.map { it.id.toString() }.sorted()
    val seen = "${existing?.toString().orEmpty()}|${promptTemplateId == id}|$references"
    return MessageDigest.getInstance("SHA-256").digest(seen.toByteArray()).joinToString("") { "%02x".format(it) }
}

/**
 * 另存时用的新 id：在原 id 后加序号。现有模板、内置 id、以及任何仍被引用的 id（哪怕模板已删）都避开，
 * 否则另存出来的内容会立刻在那些地方生效。
 */
fun Settings.freePromptTemplateId(id: String): String {
    val taken = promptTemplates.mapTo(HashSet()) { it.id } + PromptRegistry.data.builtins.keys + referencedPromptTemplateIds()
    var n = 2
    while (true) {
        val candidate = id.take(44) + "-" + n
        if (candidate !in taken) return candidate
        n++
    }
}

/** [assistant] 为 null 表示只跟全局（搜索工具、持久化默认文本、没有助手上下文的路径）。 */
fun Settings.promptTexts(assistant: Assistant? = null, toolName: (String) -> String? = { it }): PromptTexts =
    PromptTexts.of(promptTemplateFor(assistant), PromptRegistry.data, RikkihubMacros.userName(this), toolName)
