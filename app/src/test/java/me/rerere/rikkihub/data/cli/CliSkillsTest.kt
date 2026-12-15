package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.rikkihub.data.ai.tools.QUBAGU_RULES_SKILL
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.files.SkillFileEntry
import me.rerere.rikkihub.data.files.SkillMetadata
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class CliSkillsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun skill(name: String, dir: File, builtin: Boolean, description: String = "$name skill") =
        SkillMetadata(name = name, description = description, skillDir = dir, isBuiltin = builtin)

    private val catalog = listOf(
        skill("pdf-tools", File("/lib/builtin/pdf-tools"), builtin = true, description = "Builtin PDF helper"),
        skill("pdf-tools", File("/lib/user/pdf-tools"), builtin = false, description = "User PDF helper"),
        skill("rikkihub-guide", File("/lib/builtin/rikkihub-guide"), builtin = true),
        skill(QUBAGU_RULES_SKILL, File("/lib/builtin/qubagu-rules"), builtin = true),
        skill("unused", File("/lib/user/unused"), builtin = false),
    )
    private val assistant = Assistant(
        name = "Rikki",
        promptPreset = AssistantPresets.withSystemPrompt("System base"),
        enabledSkills = setOf("pdf-tools", "rikkihub-guide", QUBAGU_RULES_SKILL),
    )

    private fun delivery(shared: Boolean = false, canRead: Boolean = true, targets: Set<String> = emptySet(), scope: String? = null) =
        CliPrompts.skillDelivery(assistant, catalog, shared, canRead, targets, scope)

    @Test
    fun deliveryFollowsWorkspaceMountsAndReadAbility() {
        assertEquals(CliPrompts.SkillDelivery.Via.TOOL, delivery(shared = true, targets = setOf("/skills"))?.via)
        assertEquals(CliPrompts.SkillDelivery.Via.TOOL, delivery(canRead = false, targets = setOf("/skills"))?.via)
        assertEquals(CliPrompts.SkillDelivery.Via.MOUNTS, delivery(targets = setOf("/skills", "/builtin_skills"))?.via)
        assertEquals(CliPrompts.SkillDelivery.Via.FOLDER, delivery(targets = setOf("/upload"))?.via)
        assertEquals(CliPrompts.SkillDelivery.Via.FOLDER, delivery(targets = setOf("/skills"), scope = "proj")?.via)
        assertNull(
            "only the Qubagu rule pack is not a readable skill",
            CliPrompts.skillDelivery(assistant.copy(enabledSkills = setOf(QUBAGU_RULES_SKILL)), catalog, false, true, emptySet(), null),
        )
    }

    @Test
    fun layoutKeepsUserOverBuiltinAndGivesDistinctFolders() {
        val clash = listOf(
            skill("a", File("/lib/user/common"), builtin = false),
            skill("b", File("/lib/builtin/common"), builtin = true),
        )
        val layout = CliSkills.layout(setOf("a", "b"), clash)
        assertEquals(listOf("common", "common-2"), layout.map { it.dir })
        assertEquals(
            listOf("pdf-tools" to false, "rikkihub-guide" to true),
            delivery()!!.entries.map { it.skill.name to it.skill.isBuiltin },
        )
    }

    @Test
    fun folderPromptListsCopiesWithoutUseSkill() {
        val prompt = CliPrompts.systemPrompt(
            assistant = assistant,
            conversation = Conversation(assistantId = assistant.id, messageNodes = emptyList()),
            settings = Settings(),
            exposedTargets = setOf("/upload"),
            allSkills = catalog,
        )
        assertTrue(prompt, prompt.contains("<available_skills>"))
        assertTrue(prompt, prompt.contains("<path>/.rkskills/pdf-tools/SKILL.md</path>"))
        assertTrue(prompt, prompt.contains("<path>/.rkskills/rikkihub-guide/SKILL.md</path>"))
        assertTrue(prompt, prompt.contains("User PDF helper"))
        assertFalse(prompt, prompt.contains("Builtin PDF helper"))
        assertFalse(prompt, prompt.contains(QUBAGU_RULES_SKILL))
        assertFalse(prompt, prompt.contains("unused"))
        assertFalse(prompt, prompt.contains("use_skill"))
    }

    @Test
    fun toolDeliveryForAgentsWithoutFileReading() {
        val appendix = CliPrompts.rikkihubAppendix(
            assistant = assistant,
            settings = Settings(),
            exposedTargets = setOf("/skills", "/builtin_skills"),
            skillDelivery = delivery(canRead = false, targets = setOf("/skills", "/builtin_skills")),
        )
        assertTrue(appendix, appendix.contains("ToolName=\"rk__use_skill\""))
        assertFalse(appendix, appendix.contains("/skills/pdf-tools/SKILL.md"))
    }

    private fun source(name: String, vararg files: Pair<String, String>): File =
        temp.newFolder("src-$name-${Uuid.random()}").apply {
            files.forEach { (path, text) -> File(this, path).apply { parentFile.mkdirs() }.writeText(text) }
        }

    private fun entriesOf(dir: File) = dir.walkTopDown().filter { it.isFile }
        .map { SkillFileEntry(it.relativeTo(dir).invariantSeparatorsPath, it.length(), it) }.toList()

    @Test
    fun syncCopiesChangedSkillsOnlyAndRemovesDisabledOnes() {
        val history = CliHistory(temp.newFolder("antihistory"))
        val id = Uuid.random()
        val dir = history.skillsMountSource(id)
        val alpha = source("alpha", "SKILL.md" to "alpha v1", "scripts/run.sh" to "echo hi")
        val beta = source("beta", "SKILL.md" to "beta v1")
        val alphaEntry = CliSkills.Entry(skill("alpha", alpha, builtin = false), "alpha")
        val betaEntry = CliSkills.Entry(skill("beta", beta, builtin = true), "beta")

        CliSkills.sync(dir, listOf(alphaEntry to entriesOf(alpha), betaEntry to entriesOf(beta)))
        assertEquals("alpha v1", File(dir, "alpha/SKILL.md").readText())
        assertEquals("echo hi", File(dir, "alpha/scripts/run.sh").readText())
        assertEquals("beta v1", File(dir, "beta/SKILL.md").readText())

        // unchanged skill is not copied again: a marker the agent left there survives
        File(dir, "beta/marker").writeText("x")
        File(alpha, "SKILL.md").writeText("alpha version 2")
        CliSkills.sync(dir, listOf(alphaEntry to entriesOf(alpha), betaEntry to entriesOf(beta)))
        assertEquals("alpha version 2", File(dir, "alpha/SKILL.md").readText())
        assertTrue(File(dir, "beta/marker").exists())

        // a deleted copy is restored even though its source did not change
        File(dir, "alpha").deleteRecursively()
        File(dir, "stray.txt").writeText("left by the agent")
        CliSkills.sync(dir, listOf(alphaEntry to entriesOf(alpha)))
        assertEquals("alpha version 2", File(dir, "alpha/SKILL.md").readText())
        assertFalse("disabled skill removed", File(dir, "beta").exists())
        assertFalse("stray file removed", File(dir, "stray.txt").exists())

        CliSkills.sync(dir, emptyList())
        assertTrue("the bind target itself stays", dir.isDirectory)
        assertEquals(emptyList<String>(), dir.list()!!.toList())
        assertEquals(dir, history.skillsMountSource(id))
        assertFalse("skills sit beside the file-manager folder", history.filesDir(id.toString()).listFiles().orEmpty().any { it.name == "skills" })

        history.delete(id.toString())
        assertFalse("deleted with the conversation", dir.exists())
    }

    @Test
    fun onlyReadsInsideTheSkillsFolderGoWithoutAsking() {
        fun call(kind: String, vararg paths: String) = buildJsonObject {
            put("kind", kind)
            putJsonArray("locations") { paths.forEach { add(buildJsonObject { put("path", it) }) } }
        }
        assertTrue(CliSkills.isSkillsRead(call("read", "/.rkskills/pdf-tools/SKILL.md")))
        assertFalse(CliSkills.isSkillsRead(call("edit", "/.rkskills/pdf-tools/SKILL.md")))
        assertFalse(CliSkills.isSkillsRead(call("read", "/.rkskills/../root/.ssh/id_rsa")))
        assertFalse(CliSkills.isSkillsRead(call("read", "/.rkskills-other/x")))
        assertFalse(CliSkills.isSkillsRead(call("read", "/.antihistory/index.md")))
    }

    @Test
    fun equalSizeSameTimestampSkillEditMustReplaceCopy() {
        val dir = temp.newFolder()
        val input = source("howto", "SKILL.md" to "alpha")
        val file = File(input, "SKILL.md")
        val entry = CliSkills.Entry(skill("howto", input, false), "howto")
        val lastModified = file.lastModified()
        CliSkills.sync(dir, listOf(entry to entriesOf(input)))
        file.writeText("bravo")
        assertTrue(file.setLastModified(lastModified))
        CliSkills.sync(dir, listOf(entry to entriesOf(input)))
        assertEquals("bravo", File(dir, "howto/SKILL.md").readText())
    }

    @Test
    fun managedProfilesUseIndependentNativeSkillsAndReadOnlyPreview() {
        val native = source("manual", "SKILL.md" to "first", "usage/notes.md" to "other")
        val guide = skill("pdf-tools", native, false)
        val all = catalog.filterNot { it.name == guide.name } + guide
        val settings = Settings()
        val delivery = CliPrompts.skillDelivery(assistant, all, false, true, setOf("/skills"), null,
            managed = true, excludedSkills = listOf("rikkihub-guide"))
        assertEquals(CliPrompts.SkillDelivery.Via.NATIVE, delivery!!.via)
        assertEquals(listOf(guide.name), delivery.entries.map { it.skill.name })
        val appendix = CliPrompts.rikkihubAppendix(
            assistant, settings, skillDelivery = delivery, managedTools = emptySet(),
        )
        assertFalse(appendix.contains("<available_skills>"))
        assertFalse(appendix.contains("use_skill"))
        val id = Uuid.random()
        val store = AgyProfileStore(temp.newFolder())
        val workspace = WorkspaceEntity(id = "test", name = "test", root = "test", createdAt = 1L, updatedAt = 1L)
        fun project(write: Boolean) = store.prepareProfile(
            id, ConversationCliSession(agentId = CliAgent.AGY), workspace, null, null,
            assistant, AgyGuardConfig(), "Guide", writeToDisk = write, skillDelivery = delivery,
        )
        val preview = project(false)
        assertFalse(store.profileDir(id.toString()).exists())
        val first = project(true)
        assertEquals(preview.agentProfileHash, first.agentProfileHash)
        assertEquals(listOf(guide.name), first.preview.nativeSkills)
        val notes = File(native, "usage/notes.md")
        val stamp = notes.lastModified()
        notes.writeText("later")
        assertTrue(notes.setLastModified(stamp))
        val second = project(true)
        assertFalse(first.agentProfileHash == second.agentProfileHash)
        assertEquals("other", File(first.profileMountSource, "skills/${native.name}/usage/notes.md").readText())
        assertEquals("later", File(second.profileMountSource, "skills/${native.name}/usage/notes.md").readText())
        assertEquals(listOf(native.name), File(second.profileMountSource, "skills").list()!!.toList())
    }

    @Test
    fun ownBodyKeepsTheEnabledSkillListWithoutGrantingFileAccess() {
        val source = source("instructions", "SKILL.md" to "manual")
        val skill = skill("guide", source, false)
        val actor = assistant.copy(enabledSkills = setOf("guide"))
        val files = temp.newFolder()
        File(files, ".agents/agents/editor.md").apply {
            parentFile!!.mkdirs()
            writeText("---\nname: editor\ntools: []\n---\nEDITOR")
        }
        val store = AgyProfileStore(temp.newFolder())
        val delivery = CliPrompts.skillDelivery(actor, listOf(skill), false, false, emptySet(), null, managed = true)
        val cli = ConversationCliSession(agentId = CliAgent.AGY, profileMode = AgyProfileMode.WORKSPACE_AGENT,
            workspaceAgentName = "editor", replaceWorkspaceAgentBody = false)
        fun project(names: List<String>) = store.prepareProfile(
            Uuid.random(), cli, null, files, null, actor, AgyGuardConfig(), "synthetic",
            bridgedMcpTools = names, skillDelivery = delivery, writeToDisk = false,
        )
        val prepared = project(listOf("rk__use_skill"))
        assertTrue(prepared.preview.allowedBuiltinTools.isEmpty())
        assertEquals("EDITOR", prepared.preview.systemPromptText)
        assertTrue(prepared.systemPromptAppend.contains("guide — guide skill"))
        assertFalse(project(emptyList()).systemPromptAppend.contains("guide"))
    }
}
