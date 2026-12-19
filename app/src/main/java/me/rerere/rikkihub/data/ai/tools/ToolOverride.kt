package me.rerere.rikkihub.data.ai.tools

import kotlinx.serialization.Serializable
import me.rerere.ai.core.Tool
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.creator.definition.CreatorToolNamespace
import me.rerere.rikkihub.utils.toLocalString
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.security.MessageDigest

@Serializable
data class ToolOverride(
    val name: String? = null,
    val description: String? = null,
    val systemPrompt: String? = null,
) {
    fun isBlank(): Boolean =
        name.isNullOrEmpty() && description.isNullOrEmpty() && systemPrompt.isNullOrEmpty()
}

fun interpolateToolText(text: String, placeholders: Map<String, String>): String {
    if (text.isEmpty() || placeholders.isEmpty()) return text
    var result = text
    placeholders.forEach { (key, value) ->
        result = result.replace("{{$key}}", value)
    }
    return result
}

fun extraMountPromptLines(
    exposedTargets: Set<String>,
    remoteEnabled: Boolean = false,
    hasLocalFileReader: Boolean = true,
): String = buildString {
    append(me.rerere.rikkihub.data.workspace.deviceDirectoryPromptLines(exposedTargets))
    if ("/skills" in exposedTargets) {
        appendLine("- The skills directory is mounted at `/skills`. Each skill is a subdirectory `/skills/<skill-name>/` containing a `SKILL.md` (with `name` and `description` frontmatter) plus any supporting files. Read a skill's `SKILL.md` before using it, and follow its instructions.")
    } else {
        appendLine("- This workspace does not mount `/skills`. Use `use_skill` for installed skills.")
    }
    append(me.rerere.rikkihub.data.workspace.builtinSkillsMountGuidance(exposedTargets))
    if ("/upload" in exposedTargets) {
        appendLine("- Files the user uploaded are mounted at `/upload`. Treat `/upload` as READ-ONLY: read uploaded files from `/upload/<file-name>`, but never modify, overwrite, or delete anything there. If you need to change an uploaded file, copy it into `/workspace` first and edit the copy.")
    } else {
        appendLine("- This workspace does not mount `/upload`. Chat attachments are provided in the conversation text, not as files under `/upload`.")
    }
    if ("/tool_outputs" in exposedTargets) {
        if (remoteEnabled) {
            if (hasLocalFileReader) {
                appendLine("- Truncated tool output may be saved on the phone at `/tool_outputs`. Remote shell commands cannot access `/tool_outputs`; use a file-reading tool to read those files if a tool result says the full output was saved there.")
            } else {
                appendLine("- `/tool_outputs` is mounted on the phone for saved tool outputs, but no local file-reading tool is enabled to read them (remote shell commands cannot access `/tool_outputs`).")
            }
        } else {
            appendLine("- Truncated tool output may be saved at `/tool_outputs`. Use the shell to read those files if a tool result says the full output was saved there.")
        }
    }
}

fun builtinToolPlaceholders(
    cwd: String? = null,
    skillsXml: String = "",
    workspaceName: String = "",
    extraMounts: String = "",
    shellReady: Boolean = true,
): Map<String, String> {
    val zone = ZoneId.systemDefault()
    val offset = OffsetDateTime.now().offset
    val cwdValue = me.rerere.workspace.ssh.SshRemotePaths.stripVirtualWorkspacePrefix(cwd)
    val cwdClause = if (cwdValue.isNotBlank()) " Defaults to '$cwdValue'." else ""
    val cwdLine = if (cwd.isNullOrBlank()) {
        ""
    } else if (shellReady) {
        "- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands.\n"
    } else {
        "- Current working directory: `$cwd`. Use this as the default context for file operations.\n"
    }
    return mapOf(
        "today" to LocalDate.now().toLocalString(true),
        "timezone" to zone.id,
        "utc_offset" to offset.id,
        "cwd" to cwd.orEmpty(),
        "cwd_clause" to cwdClause,
        "cwd_line" to cwdLine,
        "skills" to skillsXml,
        "workspace_name" to workspaceName,
        "extra_mounts" to extraMounts,
    )
}

/** [promptLanguage]: book workspaces take description and system prompt from that language's variant; the name is shared. */
fun Tool.applyBuiltinOverride(
    overrides: Map<String, ToolOverride>,
    placeholders: Map<String, String> = emptyMap(),
    promptLanguage: BookPromptLanguage? = null,
    defaultDescriptionOverride: ((String) -> String?)? = null,
    remoteEnabled: Boolean = false,
    allowRealAbsolutePath: Boolean = false,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): Tool {
    val base = BuiltinToolCatalog[name] ?: return this
    val spec = promptLanguage?.let { BookToolPrompts.variant(it, base.id) } ?: base
    val override = overrides[spec.id]
    val resolvedName = base.resolvedName(overrides)
    // 用户覆写和远程说明钩子的文字照旧走 interpolateToolText；默认文字来自当前模板，一遍渲染完。
    val customDescription = override?.description?.takeIf { it.isNotBlank() } ?: defaultDescriptionOverride?.invoke(base.id)
    // 作品模式按工作区语言取 book_zh / book_en 前缀的键；英文作品工具用基础规格，没有变体规格，但同样有 book_en 键。
    val textId = if (promptLanguage != null && base.category != BuiltinToolCategory.COLLABORATION)
        BookToolPrompts.variantId(promptLanguage, base.id) else spec.id
    val descriptionKey = "tool.$textId.description"
    val resolvedDescription = when {
        customDescription != null -> interpolateToolText(customDescription, placeholders)
        texts.has(descriptionKey) -> texts.text(descriptionKey, placeholders)
        else -> interpolateToolText(spec.defaultDescription, placeholders)
    }
    // Live specialist names and permissions come from the same snapshot as the parameter enum.
    val specialistDirectory = base.id == BuiltinToolIds.INVOKE_SPECIALIST || base.id == BuiltinToolIds.DISPATCH_SPECIALIST
    val originalSystemPrompt = systemPrompt
    val customPrompt = override?.systemPrompt
    val systemPromptKey = "tool.$textId.system_prompt"
    val originalParameters = parameters
    return copy(
        name = resolvedName,
        description = if (specialistDirectory && description.isNotBlank() && description != spec.defaultDescription) {
            "$resolvedDescription\n$description"
        } else resolvedDescription,
        parameters = if (promptLanguage == null || base.category == BuiltinToolCategory.COLLABORATION) originalParameters else {
            {
                BookToolPrompts.describeParameters(
                    language = promptLanguage,
                    toolId = base.id,
                    schema = originalParameters(),
                    remoteEnabled = remoteEnabled,
                    allowRealAbsolutePath = allowRealAbsolutePath,
                )
            }
        },
        systemPrompt = { model, messages ->
            // 工具自己给出了系统提示（默认文字）才换成模板里的；工具自己不给的（例如 subagent）保持不发。
            val own = originalSystemPrompt(model, messages)
            val rawOriginal = if (own.isNotEmpty() && texts.has(systemPromptKey)) {
                texts.text(systemPromptKey, placeholders)
            } else {
                interpolateToolText(own, placeholders)
            }
            val original = if (base.id == BuiltinToolIds.USE_SKILL && resolvedName != BuiltinToolIds.USE_SKILL) {
                rewriteUseSkillDefaultPromptWireName(rawOriginal, BuiltinToolIds.USE_SKILL, resolvedName)
            } else {
                rawOriginal
            }
            val custom = customPrompt?.let { interpolateToolText(it, placeholders) }
            when {
                custom.isNullOrBlank() -> original
                spec.mergeSystemPrompt && original.isNotBlank() -> "$custom\n$original"
                else -> custom
            }
        },
    )
}

internal fun collaborationSystemPrompt(
    id: String,
    overrides: Map<String, ToolOverride>,
    texts: PromptTexts,
    dispatchLimit: Int,
    toolPrefix: String = "",
    specialistName: String = "",
): String {
    val vars = mapOf(
        "tool_prefix" to toolPrefix,
        "parallel_specialists" to dispatchLimit.toString(),
        "specialist_name" to specialistName,
    )
    val key = "tool.$id.system_prompt"
    val custom = overrides[id]?.systemPrompt?.takeIf { it.isNotBlank() }
    return when {
        custom != null -> interpolateToolText(custom, vars)
        texts.has(key) -> texts.text(key, vars)
        else -> interpolateToolText(BuiltinToolCatalog.require(id).defaultSystemPrompt.orEmpty(), vars)
    }
}

fun Iterable<Tool>.applyBuiltinOverrides(
    overrides: Map<String, ToolOverride>,
    placeholders: Map<String, String> = emptyMap(),
    promptLanguage: BookPromptLanguage? = null,
    defaultDescriptionOverride: ((String) -> String?)? = null,
    remoteEnabled: Boolean = false,
    allowRealAbsolutePath: Boolean = false,
    texts: PromptTexts = PromptTexts.ORIGINAL_EN,
): List<Tool> = map {
    it.applyBuiltinOverride(
        overrides = overrides,
        placeholders = placeholders,
        texts = texts,
        promptLanguage = promptLanguage,
        defaultDescriptionOverride = defaultDescriptionOverride,
        remoteEnabled = remoteEnabled,
        allowRealAbsolutePath = allowRealAbsolutePath,
    )
}

fun resolveBuiltinToolId(
    name: String,
    overrides: Map<String, ToolOverride> = emptyMap(),
): String {
    if (overrides.isEmpty() || BuiltinToolCatalog[name]?.resolvedName(overrides) == name) return name
    return overrides.entries.firstOrNull { (key, value) ->
        val alias = value.name?.trim() ?: return@firstOrNull false
        (alias == name || CreatorToolNamespace.isCreatorWireName(alias)) && BuiltinToolCatalog[key]?.resolvedName(overrides) == name
    }?.key ?: name
}

/** Stable local fingerprint of request-build overrides, not request contents or provider wire. */
fun toolOverridesFingerprint(overrides: Map<String, ToolOverride>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun field(value: String?) {
        val bytes = value?.toByteArray(Charsets.UTF_8)
        val size = bytes?.size ?: -1
        digest.update(byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(),
            (size ushr 8).toByte(), size.toByte()))
        if (bytes != null) digest.update(bytes)
    }
    overrides.toSortedMap().forEach { (id, override) ->
        field(id); field(override.name); field(override.description); field(override.systemPrompt)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** 与 Agent Skills 规范的 description 上限一致 */
internal const val MAX_SKILL_DESCRIPTION_LENGTH = 1024

/** 转义注入技能提示 XML 的文本（导入技能的 name/description 不受信任） */
internal fun escapeSkillXmlText(value: String): String = buildString(value.length) {
    for (c in value) {
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(c)
        }
    }
}

fun formatAvailableSkillsXml(
    skills: List<Pair<String, String>>,
): String = buildString {
    skills.forEach { (name, description) ->
        appendLine("  <skill>")
        // 技能可能来自第三方导入，转义并限长，防止 name/description 闭合标签注入任意系统提示
        appendLine("    <name>${escapeSkillXmlText(name)}</name>")
        appendLine("    <description>${escapeSkillXmlText(description.take(MAX_SKILL_DESCRIPTION_LENGTH))}</description>")
        appendLine("  </skill>")
    }
}.trimEnd()
