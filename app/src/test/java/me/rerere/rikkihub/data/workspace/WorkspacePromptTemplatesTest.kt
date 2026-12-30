package me.rerere.rikkihub.data.workspace

import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolSnapshot
import me.rerere.rikkihub.data.ai.tools.builtinToolPlaceholders
import me.rerere.rikkihub.data.ai.tools.createWorkspaceToolSnapshot
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.RootfsEnvironment
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The selected prompt template decides the language and the voice of every workspace text. */
class WorkspacePromptTemplatesTest {
    private val data = PromptRegistry.data
    private val english = Regex("\\b(the|and|is|are|of|this)\\b", RegexOption.IGNORE_CASE)
    private val allMounts = setOf("/skills", "/builtin_skills", "/upload", "/tool_outputs", "/subagent_runs", "/device/music")

    private fun texts(id: String) = PromptTexts.of(data.builtins.getValue(id), data, "Mika")

    private fun workspace(remote: Boolean = false, freehand: Boolean = false) = WorkspaceEntity(
        id = "w", name = "W", root = "w", shellStatus = WorkspaceShellStatus.READY.name,
        createdAt = 1L, updatedAt = 1L, backendKind = if (remote) me.rerere.workspace.ssh.WorkspaceBackendKind.SSH_DIRECT else me.rerere.workspace.ssh.WorkspaceBackendKind.LOCAL, freehand = freehand,
    )

    private fun snapshot(
        texts: PromptTexts,
        workspace: WorkspaceEntity = workspace(),
        mounts: Set<String> = emptySet(),
        scope: String? = null,
        remotePath: String? = null,
        skillTool: String? = null,
        overrides: Map<String, ToolOverride> = emptyMap(),
    ): WorkspaceToolSnapshot = createWorkspaceToolSnapshot(
        workspace = workspace, workspaceRepository = null, cwd = scope, loadWorkspace = { workspace }, overrides = overrides,
        placeholders = builtinToolPlaceholders(cwd = scope, texts = texts), exposedTargets = mounts, filesScope = scope,
        remotePath = remotePath, useSkillWireName = skillTool, texts = texts,
    )

    private fun WorkspaceToolSnapshot.modelTexts() =
        tools.associate { it.name to it.description } + ("reminder" to capabilities.reminderPrompt.orEmpty())

    @Test
    fun `every surface follows the template language and voice`() {
        val problems = ArrayList<String>()
        for (id in PromptRegistry.BUILTIN_IDS) {
            val texts = texts(id)
            val surfaces = buildList {
                for (mounts in listOf(emptySet(), allMounts)) for (scope in listOf(null, "novel")) {
                    add(snapshot(texts, mounts = mounts, scope = scope, skillTool = "use_skill"))
                    for (path in listOf("/home/me/project", "C:/Users/me/project", null)) {
                        add(snapshot(texts, workspace(remote = true), mounts, scope, path))
                    }
                }
                add(snapshot(texts, workspace(freehand = true)))
                add(snapshot(texts, workspace(remote = true, freehand = true), remotePath = "/home/me/project"))
            }
            for ((name, text) in surfaces.flatMap { it.modelTexts().entries }.map { it.key to it.value }) {
                if ("{{" in text) problems += "$id/$name leaves a placeholder: $text"
                if (id.endsWith("zh") && english.containsMatchIn(text)) problems += "$id/$name still has English: $text"
                if (id == PromptRegistry.ROLEPLAY_ZH && '你' in text) problems += "$id/$name addresses the model: $text"
            }
            for (environment in listOf(RootfsEnvironment("/bin/bash", "Ubuntu"), RootfsEnvironment("/bin/sh", null))) {
                val lines = rootfsEnvironmentPromptLines(environment, "aarch64", texts)
                if ("{{" in lines || "aarch64" !in lines || "arm64" !in lines) problems += "$id environment: $lines"
            }
        }
        assertTrue(problems.distinct().joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `background jobs are described for the machine that runs the command`() {
        for ((freehand, name) in listOf(false to "workspace_shell", true to "bash")) {
            val phone = snapshot(PromptTexts.ORIGINAL_EN, workspace(freehand = freehand)).modelTexts().getValue(name)
            val remote = snapshot(
                PromptTexts.ORIGINAL_EN, workspace(remote = true, freehand = freehand), remotePath = "/home/me/project",
            ).modelTexts().getValue(name)
            assertTrue(phone, "background processes it starts end when the command finishes" in phone)
            assertTrue(remote, "Background processes keep running after the command finishes" in remote)
        }
        val windows = snapshot(PromptTexts.ORIGINAL_EN, workspace(remote = true), remotePath = "C:/Users/me/project")
            .modelTexts().getValue("workspace_shell")
        assertFalse("not measured on Windows: $windows", "Background processes" in windows)
    }

    @Test
    fun `skills are mentioned only when they can be used`() {
        fun reminder(skillTool: String?) = snapshot(PromptTexts.ORIGINAL_EN, skillTool = skillTool).capabilities.reminderPrompt!!
        assertFalse(reminder(null), "/skills" in reminder(null))
        assertTrue(reminder("load_skill"), "Use `load_skill` for installed skills." in reminder("load_skill"))
    }

    @Test
    fun `a user description still replaces the Freehand default`() {
        val overrides = mapOf(BuiltinToolIds.BASH to ToolOverride(description = "mine"))
        for (remote in listOf(false, true)) {
            assertEquals("mine", snapshot(texts(PromptRegistry.ORIGINAL_ZH), workspace(remote, freehand = true), overrides = overrides)
                .tools.single().description)
        }
        assertNotEquals(
            snapshot(PromptTexts.ORIGINAL_EN, workspace(freehand = true)).tools.single().description,
            snapshot(texts(PromptRegistry.ORIGINAL_ZH), workspace(freehand = true)).tools.single().description,
        )
    }
}
