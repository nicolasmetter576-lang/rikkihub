package me.rerere.rikkihub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.files.SkillFrontmatterParser
import me.rerere.rikkihub.data.files.SkillMetadata
import me.rerere.rikkihub.data.files.SkillPaths
import me.rerere.rikkihub.data.files.filesForProjection
import me.rerere.rikkihub.utils.JsonInstant
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

internal fun resolveEnabledSkills(
    enabledSkills: Set<String>,
    allSkills: List<SkillMetadata>,
): List<SkillMetadata> = allSkills.sortedBy { it.isBuiltin }.distinctBy { it.name }
    .filter { it.name in enabledSkills }

/** Updates the built-in `USE_SKILL` default segment to name [newWireName] without altering any user custom prefix. */
internal fun rewriteUseSkillDefaultPromptWireName(
    prompt: String,
    oldWireName: String,
    newWireName: String,
): String {
    if (oldWireName == newWireName || prompt.isEmpty()) return prompt
    val oldPhrase = "Use the `$oldWireName` tool to load a skill's instructions when the user's request matches."
    val newPhrase = "Use the `$newWireName` tool to load a skill's instructions when the user's request matches."
    return prompt.replace(oldPhrase, newPhrase)
}

fun createSkillTools(
    enabledSkills: Set<String>,
    allSkills: List<SkillMetadata>,
    exposedTargets: Set<String> = emptySet(),
    onIssued: ((Map<String, String>) -> Unit)? = null,
): List<Tool> {
    val available = resolveEnabledSkills(enabledSkills, allSkills)
    if (available.isEmpty()) return emptyList()
    val digests = available.associate { skill ->
        skill.name to skill.filesForProjection(Int.MAX_VALUE).associate { entry ->
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(entry.file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            entry.path to digest.digest().toHexString()
        }
    }
    onIssued?.invoke(digests.mapValues { (_, files) ->
        MessageDigest.getInstance("SHA-256").digest(JsonInstant.encodeToString(files).toByteArray()).toHexString()
    })

    return listOf(
        Tool(
            name = BuiltinToolIds.USE_SKILL,
            description = BuiltinToolCatalog.require(BuiltinToolIds.USE_SKILL).defaultDescription,
            systemPrompt = { _, _ ->
                interpolateToolText(
                    text = BuiltinToolCatalog.require(BuiltinToolIds.USE_SKILL).defaultSystemPrompt.orEmpty(),
                    placeholders = mapOf(
                        "skills" to formatEffectiveSkillsXml(available, exposedTargets)
                    ),
                )
            },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("name", buildJsonObject {
                            put("type", "string")
                            put("description", "The name of the skill to use")
                        })
                        put("path", buildJsonObject {
                            put("type", "string")
                            put(
                                "description",
                                "Optional relative path to a file inside the skill directory. Omit to read the default SKILL.md instructions. Only use paths extracted from Markdown links in the SKILL.md content. Do NOT guess or infer paths."
                            )
                        })
                    },
                    required = listOf("name")
                )
            },
            execute = {
                val name = it.jsonObject["name"]?.jsonPrimitive?.content
                    ?: error("name is required")
                val skill = available.firstOrNull { skill -> skill.name == name }
                    ?: error("Skill '$name' is not available. Available skills: ${available.joinToString { it.name }}")
                val path = it.jsonObject["path"]?.jsonPrimitive?.content
                require(skill.skillDir.canonicalFile == skill.skillDir.absoluteFile.normalize()) {
                    "Skill directory changed or is unsafe"
                }
                fun readIssuedFile(relative: String): String {
                    val target = SkillPaths.resolveSkillFile(skill.skillDir, relative)
                        ?: error("Path '$relative' is outside the skill directory")
                    val key = target.relativeTo(skill.skillDir).invariantSeparatorsPath
                    val expected = digests.getValue(name)[key] ?: error("Skill file was not available when issued.")
                    val bytes = Files.newInputStream(target.toPath(), LinkOption.NOFOLLOW_LINKS).use { input -> input.readBytes() }
                    check(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == expected) {
                        "Skill changed after this tool was issued."
                    }
                    return bytes.toString(Charsets.UTF_8)
                }
                val instructions = readIssuedFile("SKILL.md")
                val content = if (path.isNullOrBlank()) SkillFrontmatterParser.extractBody(instructions) else readIssuedFile(path)
                listOf(UIMessagePart.Text(content))
            }
        )
    )
}

/** Guest paths come from the selected physical directory, never an Android host path. */
fun formatEffectiveSkillsXml(skills: List<SkillMetadata>, exposedTargets: Set<String>): String {
    val effective = skills.sortedBy { it.isBuiltin }.distinctBy { it.name }
    return buildString {
        append(formatAvailableSkillsXml(effective.map { it.name to it.description }))
        val located = effective.mapNotNull { skill ->
            val root = if (skill.isBuiltin) "/builtin_skills" else "/skills"
            if (root !in exposedTargets) return@mapNotNull null
            "<skill_location><name>${escapeSkillXmlText(skill.name)}</name>" +
                "<path>${escapeSkillXmlText("$root/${skill.skillDir.name}/SKILL.md")}</path>" +
                "<origin>${if (skill.isBuiltin) "builtin" else "user"}</origin></skill_location>"
        }
        if (located.isNotEmpty()) append("\n<skill_locations>\n${located.joinToString("\n")}\n</skill_locations>")
        val guidance = me.rerere.rikkihub.data.workspace.builtinSkillsMountGuidance(exposedTargets)
        if (guidance.isNotBlank()) append("\n$guidance")
    }
}
