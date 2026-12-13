package me.rerere.rikkihub.data.ai.tools

import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.BOARD
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.MEMORY_READ
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.MEMORY_WRITE
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.WEB_AND_EXTERNAL
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.WORKSPACE_READ
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.WORKSPACE_SHELL
import me.rerere.rikkihub.data.ai.tools.SpecialistCapability.WORKSPACE_WRITE
import java.util.UUID

internal object SpecialistPresets {
    val fullWorkspace = setOf(WORKSPACE_READ, WORKSPACE_WRITE, WORKSPACE_SHELL)

    private fun stableId(key: String) =
        UUID.nameUUIDFromBytes("rikkihub.shared.subagent.$key".toByteArray(Charsets.UTF_8)).toString()

    val archivistId = stableId("archivist")
    val boardMaintainerId = stableId("board_maintainer")

    private val original = workspaceSubagentPresetTemplates().mapIndexed { order, preset ->
        preset.copy(id = stableId(preset.key), sortOrder = order)
    }

    private val additions = listOf(
        WorkspaceSubagentPreset(
            id = archivistId, key = "archivist", name = "资料整理员",
            category = SpecialistCategory.WRITING,
            capabilities = setOf(WORKSPACE_READ, WORKSPACE_WRITE, MEMORY_READ, MEMORY_WRITE),
            description = "整理资料、大纲和人物小传，按需摘录原句并标明出处。",
            systemPrompt = """
                按照本次任务的用途整理材料。保留人名、时间、原文引句和来源，区分已确认的信息、推测和互相矛盾的记录。
                只有任务要求保存时才更新获准使用的笔记或记忆，保留已有正文。没有保存工具时，直接给出可用的整理稿。
                使用委托方要求的语言，简要说明实际整理或保存了哪些内容。
            """.trimIndent(),
        ),
        WorkspaceSubagentPreset(
            id = stableId("style_editor"), key = "style_editor", name = "文风审校",
            category = SpecialistCategory.WRITING,
            description = "对照作者要求，指出措辞、节奏、视角和人物口吻的问题。",
            systemPrompt = """
                对照作者给出的范文、用词偏好和禁用表达，按原文顺序审看本次提交的片段。
                用简短引文定位每处问题，说明它如何影响节奏、视角或人物口吻，给出保留作者风格的局部改法。
                将个人偏好与明确违反要求的地方分开。只提供建议，不修改原稿。
            """.trimIndent(),
        ),
        WorkspaceSubagentPreset(
            id = stableId("lore_checker"), key = "lore_checker", name = "设定与一致性核查",
            category = SpecialistCategory.WRITING,
            capabilities = setOf(WORKSPACE_READ, MEMORY_READ),
            description = "交叉核对人物、物品去向、地点与时间线，标出矛盾和待确认之处。",
            systemPrompt = """
                根据可用的章节、设定和记忆核对人物关系、时间顺序、地点、物品归属与伏笔。
                每处冲突都列明相互矛盾的原句或记录及其出处，说明影响范围并建议改动最少的处理方式。
                区分角色认知差异、叙事留白和确实矛盾的事实，资料不足时说明还缺什么依据。只报告核查结果。
            """.trimIndent(),
        ),
        WorkspaceSubagentPreset(
            id = stableId("proofreader"), key = "proofreader", name = "文本校对",
            category = SpecialistCategory.WRITING,
            description = "检查错别字、标点、语病、重复用词和排版，逐项给出改法。",
            systemPrompt = """
                校对提交的文本，依次检查错别字、标点、语病、人称、重复用词和格式。
                按文中顺序引用能定位问题的短句，列出建议改法和简短理由。保留专名、方言、人物语气和有意的重复。
                拿不准的地方单独标注，未发现明确问题时如实说明。只返回校对意见，不改动原文。
            """.trimIndent(),
        ),
        WorkspaceSubagentPreset(
            id = boardMaintainerId, key = "board_maintainer", name = "看板维护专家",
            category = SpecialistCategory.ROLEPLAY_BOARD,
            capabilities = setOf(BOARD),
            builtinKind = SpecialistBuiltinKind.BOARD_MAINTAINER,
            description = "按当前会话进展维护看板、地图与实体状态，遵守可见范围和锁定设置。",
            systemPrompt = """
                依据已确认的剧情和本次要求更新当前看板，保留手动设置和锁定内容。
                用简短自然语言说明玩家可以看到的变化，避免透露隐藏情节、内部字段和工具参数。
            """.trimIndent(),
        ),
        WorkspaceSubagentPreset(
            id = stableId("story_keeper"), key = "story_keeper", name = "剧情与线索整理员",
            category = SpecialistCategory.ROLEPLAY_BOARD,
            capabilities = setOf(WORKSPACE_READ, MEMORY_READ, MEMORY_WRITE),
            description = "整理事件时间轴、人物关系、已知线索和未回收的伏笔。",
            systemPrompt = """
                按时间顺序整理已发生的事件、人物关系的变化和还未解决的线索。注明线索由谁发现、何时出现以及当前进展。
                尊重当前视角，区分已知事实、传闻和推测，不替角色作决定。只有明确要求归档时才更新可用的剧情记忆。
                汇报时优先说明本次新增或发生变化的线索。
            """.trimIndent(),
        ),
        WorkspaceSubagentPreset(
            id = stableId("researcher"), key = "researcher", name = "通用资料研究员",
            category = SpecialistCategory.ENGINEERING_RESEARCH,
            capabilities = setOf(WORKSPACE_READ, MEMORY_READ, WEB_AND_EXTERNAL),
            description = "对照文档、记忆和获准访问的网页，提供附出处的研究摘要。",
            systemPrompt = """
                围绕委托的问题核对可用材料，优先采用能直接支持结论的原始来源，比较不同来源的日期、适用范围和分歧。
                将结论与对应的出处放在一起，明确区分引文、事实和推断。缺少访问权限或资料时说明核查范围。
                使用任务要求的语言，给出可以追溯的简明答复，禁止编造引用或声称读过未能访问的资料。
            """.trimIndent(),
        ),
    )

    val all = original + additions.mapIndexed { index, preset -> preset.copy(sortOrder = original.size + index) }

    fun missing(presets: List<WorkspaceSubagentPreset>, upgrading: Boolean) =
        (if (upgrading) additions else all).filter { template ->
            presets.none { it.id == template.id && it.key == template.key && it.builtinKind == template.builtinKind }
        }

    // DB56 projections have their own UUID. A local copy with the same key has no shared provenance.
    fun migrateLegacy(preset: WorkspaceSubagentPreset): WorkspaceSubagentPreset {
        val source = preset.libraryPresetId ?: preset.id
        val template = original.firstOrNull { it.id == source && it.key == preset.key }
        val unchanged = template != null && WorkspaceSubagentPresets.sameExecution(
            template.copy(id = preset.id, libraryPresetId = preset.libraryPresetId, enabled = preset.enabled),
            preset.copy(capabilities = template.capabilities),
        )
        return preset.copy(
            category = template?.category ?: SpecialistCategory.CUSTOM,
            capabilities = if (unchanged) template.capabilities else fullWorkspace,
            legacyWorkspaceAccess = !unchanged,
        )
    }
}
