package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.MemoryToolNames
import me.rerere.rikkihub.data.ai.tools.escapeSkillXmlText
import me.rerere.rikkihub.data.ai.tools.formatAvailableSkillsXml
import me.rerere.rikkihub.data.ai.tools.formatEffectiveSkillsXml
import me.rerere.rikkihub.data.board.BoardRecord
import me.rerere.rikkihub.data.board.StewardRecord
import me.rerere.rikkihub.data.cli.AcpLocalBridge.Companion.definition
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.files.SkillFrontmatterParser
import me.rerere.rikkihub.data.files.SkillMetadata
import me.rerere.rikkihub.data.files.SkillPaths
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.LibraryEntryMeta
import me.rerere.rikkihub.data.model.MemoryFile
import me.rerere.rikkihub.data.model.libraryAnchor
import me.rerere.rikkihub.data.model.libraryEnabled
import me.rerere.rikkihub.data.model.promptPreviewText
import me.rerere.rikkihub.data.workspace.deviceDirectoryPromptLines
import me.rerere.rikkihub.data.workspace.resolveCliGuestPath
import me.rerere.rikkihub.data.workspace.rootfsEnvironmentPromptLines
import me.rerere.rikkihub.data.workspace.workspacePath
import me.rerere.rikkihub.service.FileReadCoverage
import me.rerere.rikkihub.utils.toLocalDateTime
import me.rerere.tavern.macro.LegacyPlaceholderMigration
import me.rerere.tavern.prompt.InjectionPosition
import me.rerere.workspace.RootfsEnvironment
import me.rerere.workspace.WorkspaceFilesScope
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import kotlin.uuid.Uuid
import kotlin.time.toJavaInstant

/** What a CLI session gets from rikkihub: the assistant's prompt text and, when needed, the earlier chat. */
object CliPrompts {
    private const val TOOL_TITLE_CHARS = 200
    private const val UPLOAD_READ_ONLY_LINE =
        "- Files the user uploaded are mounted at `/upload`. Treat `/upload` as READ-ONLY: " +
            "read uploaded files from `/upload/<file-name>`, but never modify, overwrite, or delete anything there. " +
            "If you need to change an uploaded file, copy it into `/workspace` first and edit the copy."
    private const val WORKSPACE_AGENTS_HINT =
        "- Workspace conventions and agent instructions may be defined in `/root/.agents/AGENTS.md`; " +
            "check it if present before making assumptions about project conventions."

    /**
     * The assistant prompt as plain text, without side effects: the conversation's own system prompt
     * when the assistant allows one, else the enabled preset text entries, merged with the selected
     * relative prompt library entries by anchor and descending order, plus optional CLI environment,
     * mount, and skill guidance. Only static identity macros (`{{user}}`, `<USER>`, `{{char}}`,
     * `<BOT>`, `{{nickname}}`) are substituted; dynamic macros, lorebooks and regexes are not applied.
     */
    fun systemPrompt(
        assistant: Assistant,
        conversation: Conversation,
        settings: Settings,
        exposedTargets: Set<String> = emptySet(),
        filesScope: String? = null,
        rootfsEnvironment: RootfsEnvironment? = null,
        userName: String? = null,
        allSkills: List<SkillMetadata> = emptyList(),
        usesSharedWorkspace: Boolean = false,
        memoryFiles: List<MemoryFile> = emptyList(),
        bridgedToolCheatSheet: String? = null,
        skillDelivery: SkillDelivery? = skillDelivery(assistant, allSkills, usesSharedWorkspace, true, exposedTargets, filesScope),
    ): String {
        val basePrompt = conversation.customSystemPrompt
            ?.takeIf { assistant.allowConversationSystemPrompt && it.isNotBlank() }
            ?.let { LegacyPlaceholderMigration.migrate(it.trim()) }
            ?: assistant.promptPreviewText()
        val ids = (if (assistant.allowConversationPromptInjection) conversation.modeInjectionIds else assistant.libraryEntryIds)
            .mapTo(HashSet()) { it.toString() }
        val relativeLibrary = settings.promptLibrary
            .filter {
                it.libraryEnabled &&
                    it.identifier in ids &&
                    it.injectionPosition != InjectionPosition.ABSOLUTE &&
                    !it.content.isNullOrBlank()
            }
            .sortedByDescending { it.injectionOrder ?: 0 }

        fun anchored(anchor: String): List<String> = relativeLibrary
            .filter { (it.libraryAnchor ?: LibraryEntryMeta.AFTER_SYSTEM) == anchor }
            .mapNotNull { it.content }

        val appendix = rikkihubAppendix(
            assistant = assistant,
            settings = settings,
            exposedTargets = exposedTargets,
            filesScope = filesScope,
            rootfsEnvironment = rootfsEnvironment,
            usesSharedWorkspace = usesSharedWorkspace,
            memoryFiles = memoryFiles,
            bridgedToolCheatSheet = bridgedToolCheatSheet,
            skillDelivery = skillDelivery,
        )

        val assembled = (anchored(LibraryEntryMeta.BEFORE_SYSTEM) +
            listOfNotNull(basePrompt.takeIf { it.isNotBlank() }) +
            anchored(LibraryEntryMeta.AFTER_SYSTEM) +
            anchored(LibraryEntryMeta.BEFORE_HISTORY) +
            listOfNotNull(appendix.takeIf { it.isNotBlank() }))
            .filter { it.isNotBlank() }
            .joinToString("\n\n")

        return applyStaticMacros(assembled, userName = userName, charName = assistant.name)
    }

    /** How a CLI turn gets the assistant's enabled skills ([entries]: the effective skills, in listing order). */
    data class SkillDelivery(val via: Via, val entries: List<CliSkills.Entry>) {
        internal fun toolPrompt() = entries.joinToString("\n", prefix = "Skills (rk__use_skill)\n") {
            "- ${it.skill.name} — ${it.skill.description.lineSequence().firstOrNull().orEmpty()}"
        }

        enum class Via {
            /** AGY discovers only the installed skills projected into this profile. */
            NATIVE,
            /** The bridged `use_skill` tool. */
            TOOL,
            /** The workspace's `/skills` and `/builtin_skills` mounts. */
            MOUNTS,
            /** Copies of the enabled skills at [CliSkills.GUEST_DIR]. */
            FOLDER,
        }
    }

    /**
     * Shared pure-chat workspaces and agents that cannot read files load skills through the bridged `use_skill`;
     * a workspace that mounts `/skills` (chat not confined to a FILES subdirectory) lists them there; any other
     * agent reads the per-conversation copies at [CliSkills.GUEST_DIR]. Null when no skill is enabled.
     */
    fun skillDelivery(
        assistant: Assistant,
        allSkills: List<SkillMetadata>,
        usesSharedWorkspace: Boolean,
        canReadFiles: Boolean,
        exposedTargets: Set<String>,
        filesScope: String?,
        managed: Boolean = false,
        excludedSkills: List<String> = emptyList(),
    ): SkillDelivery? {
        val enabled = if (managed) assistant.enabledSkills - excludedSkills.map(String::trim).toSet() else assistant.enabledSkills
        val entries = CliSkills.layout(enabled, allSkills).takeIf { it.isNotEmpty() } ?: return null
        val via = when {
            usesSharedWorkspace || !canReadFiles -> SkillDelivery.Via.TOOL
            managed -> SkillDelivery.Via.NATIVE
            filesScope == null && "/skills" in exposedTargets -> SkillDelivery.Via.MOUNTS
            else -> SkillDelivery.Via.FOLDER
        }
        return SkillDelivery(via, entries)
    }

    /** The receiving profile's read permissions, scoped to the unpublished history copy. */
    internal class HistoryAccess(
        private val skillDelivery: SkillDelivery?,
        private val tools: Map<String, BridgeTool>,
        guard: AgyGuardEvalContext?,
        memoryFiles: List<MemoryFile>,
        val cwd: String = guard?.cwd ?: "/workspace",
    ) {
        val server = guard?.mcpServerName ?: AcpLocalBridge.SERVER_NAME
        private val guard = guard?.copy(onDenied = null)
        private val allowedTools = guard?.allowedMcpToolNames ?: tools.keys
        private val memories = memoryFiles.associateBy { it.path }
        private val skillFolders = buildMap<String, File> {
            val delivery = skillDelivery ?: return@buildMap
            for ((skill, dir) in delivery.entries) {
                when (delivery.via) {
                    SkillDelivery.Via.TOOL -> Unit
                    SkillDelivery.Via.NATIVE -> guard?.skillRoot?.let { put("${CliSkills.NATIVE_GUEST_DIR}/$dir", it.resolve(dir)) }
                    SkillDelivery.Via.FOLDER -> put("${CliSkills.GUEST_DIR}/$dir", skill.skillDir)
                    SkillDelivery.Via.MOUNTS -> {
                        val root = if (skill.isBuiltin) "/builtin_skills" else "/skills"
                        put("$root/${skill.skillDir.name}", skill.skillDir)
                    }
                }
            }
        }

        fun expiredBridgeRead(wire: String, args: JsonObject?, output: () -> String?): Boolean {
            val tool = tools[wire]
            if (wire.startsWith(AcpLocalBridge.EXTERNAL_PREFIX)) {
                return wire !in allowedTools || tool !is BridgeTool.ExternalMcp || !tool.isCurrent()
            }
            if (!wire.startsWith(AcpLocalBridge.NATIVE_PREFIX)) return false
            val raw = wire.removePrefix(AcpLocalBridge.NATIVE_PREFIX)
            val allowed = wire in allowedTools && (tool as? BridgeTool.Native)?.rawName == raw
            return when (raw) {
                BuiltinToolIds.USE_SKILL -> !allowed || args == null || !matchesSkill(args, output())
                MemoryToolNames.READ, MemoryToolNames.LIST -> !allowed || !matchesMemory(output(), raw == MemoryToolNames.READ)
                "history_read" -> !allowed
                "tool_info" -> {
                    val name = args?.str("name") ?: return true
                    val current = tools[name] ?: return true
                    val definition = output() ?: return true
                    !allowed || name !in allowedTools ||
                        runCatching { Json.parseToJsonElement(definition) }.getOrNull() != current.definition(name)
                }
                else -> false
            }
        }

        private fun matchesSkill(args: JsonObject, output: String?): Boolean {
            if (skillDelivery?.via != SkillDelivery.Via.TOOL || output == null) return false
            val name = args.str("name") ?: return false
            val skill = skillDelivery.entries.singleOrNull { it.skill.name == name }?.skill ?: return false
            val path = args.str("path")?.takeIf { it.isNotBlank() }
            val bytes = skillBytes(skill.skillDir, path ?: "SKILL.md") ?: return false
            val text = bytes.decodeToString()
            return output == if (path == null) SkillFrontmatterParser.extractBody(text) else text
        }

        private fun matchesMemory(output: String?, read: Boolean): Boolean {
            if (output == null) return false
            val result = runCatching { Json.parseToJsonElement(output) as? JsonObject }.getOrNull() ?: return false
            val files = result["files"] as? JsonArray ?: return false
            return files.all { item ->
                val row = item as? JsonObject ?: return false
                val file = memories[row.str("path")] ?: return false
                !read || row.str("version") == file.version && row.str("content") == file.promptContent
            }
        }

        fun expiredFileRead(path: String, args: JsonObject?, output: () -> String?): Boolean {
            if (guard != null) {
                val payload = buildJsonObject {
                    put("hookEventName", "PreToolUse")
                    put("toolName", "read_file")
                    put("toolInput", buildJsonObject { put("Path", path) })
                }
                if (AgyGuardEvaluator.evaluate(payload, guard).str("decision") != "allow") return true
            }
            val mount = skillMounts.firstOrNull { AgyGuardEvaluator.isGuestSubpath(path, it) } ?: return false
            val relative = path.removePrefix("$mount/")
            val root = skillFolders["$mount/${relative.substringBefore('/')}"] ?: return true
            val page = FileReadCoverage.page(args ?: return true, output() ?: return true) ?: return true
            val bytes = skillBytes(root, relative.substringAfter('/', "")) ?: return true
            return FileReadCoverage.Source(bytes).match(page) == null
        }

        private fun skillBytes(root: File, relative: String): ByteArray? {
            if (root.canonicalFile != root.absoluteFile.normalize()) return null
            val file = SkillPaths.resolveSkillFile(root, relative) ?: return null
            if (file != root.resolve(relative).absoluteFile.normalize() || !file.isFile) return null
            return Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { it.readBytes() }
        }
    }

    /** Named section captured during [rikkihubAppendixDetailed] / [CliTavernAdapter.buildStablePromptDetailed] without changing output bytes. */
    data class PromptSection(
        val key: String,
        val label: String,
        val content: String,
    )

    /** RikkiHub's own CLI sections (workspace env, memory prompt, skills, bridged tool cheat sheet, `<rk-title>`). */
    fun rikkihubAppendix(
        assistant: Assistant,
        settings: Settings,
        exposedTargets: Set<String> = emptySet(),
        filesScope: String? = null,
        rootfsEnvironment: RootfsEnvironment? = null,
        usesSharedWorkspace: Boolean = false,
        memoryFiles: List<MemoryFile> = emptyList(),
        bridgedToolCheatSheet: String? = null,
        skillDelivery: SkillDelivery? = null,
        managedTools: Set<String>? = null,
    ): String = rikkihubAppendixDetailed(
        assistant = assistant,
        settings = settings,
        exposedTargets = exposedTargets,
        filesScope = filesScope,
        rootfsEnvironment = rootfsEnvironment,
        usesSharedWorkspace = usesSharedWorkspace,
        memoryFiles = memoryFiles,
        bridgedToolCheatSheet = bridgedToolCheatSheet,
        skillDelivery = skillDelivery,
        managedTools = managedTools,
    ).first

    /** Same byte-exact text as [rikkihubAppendix], paired with ordered section metadata for transparent previews. */
    fun rikkihubAppendixDetailed(
        assistant: Assistant,
        settings: Settings,
        exposedTargets: Set<String> = emptySet(),
        filesScope: String? = null,
        rootfsEnvironment: RootfsEnvironment? = null,
        usesSharedWorkspace: Boolean = false,
        memoryFiles: List<MemoryFile> = emptyList(),
        bridgedToolCheatSheet: String? = null,
        skillDelivery: SkillDelivery? = null,
        managedTools: Set<String>? = null,
    ): Pair<String, List<PromptSection>> {
        val envSection = if (usesSharedWorkspace) {
            null
        } else {
            buildList {
                rootfsEnvironmentPromptLines(rootfsEnvironment).trimEnd().takeIf { it.isNotBlank() }?.let(::add)
                if (filesScope == null) {
                    deviceDirectoryPromptLines(exposedTargets).trimEnd().takeIf { it.isNotBlank() }?.let(::add)
                    if ("/upload" in exposedTargets) add(UPLOAD_READ_ONLY_LINE)
                    if (managedTools == null && (exposedTargets.isNotEmpty() || rootfsEnvironment != null)) add(WORKSPACE_AGENTS_HINT)
                }
            }.joinToString("\n").takeIf { it.isNotBlank() }
        }

        val memorySection = if (assistant.enableMemory && managedTools != null) {
            val readable = "rk__memory_read" in managedTools
            buildString {
                for (file in memoryFiles) {
                    if (file.path == MemoryFile.PROFILE_PATH || file.path == MemoryFile.PREFERENCES_PATH) {
                        appendLine("<memory path=\"${file.path}\" version=\"${file.version}\">")
                        appendLine(file.promptContent)
                        appendLine("</memory>")
                    } else if (readable) {
                        appendLine("${file.path} — ${file.description}")
                    }
                }
            }.trimEnd()
        } else if (assistant.enableMemory) {
            buildString {
                // The CLI bridge registers the original memory tool IDs, independently of API aliases.
                append(buildMemoryPrompt(memoryFiles).trimEnd())
                append("\n\n")
                append(
                    "Note: Invoke memory tools through `call_mcp_tool(ServerName=\"${AcpLocalBridge.SERVER_NAME}\", ToolName=\"${AcpLocalBridge.NATIVE_PREFIX}<memory_tool>\", Arguments={...})`.",
                )
            }
        } else {
            null
        }

        val skillsSection = skillDelivery?.let { delivery ->
            if (managedTools != null && delivery.via == SkillDelivery.Via.TOOL) {
                return@let if ("rk__use_skill" in managedTools) delivery.toolPrompt() else null
            }
            val skills = delivery.entries.map { it.skill }
            buildString {
                appendLine("**Skills**")
                when (delivery.via) {
                    SkillDelivery.Via.NATIVE -> return@let null
                    SkillDelivery.Via.TOOL -> {
                        appendLine(
                            "You have access to the following skills. Load a skill with `call_mcp_tool(ServerName=\"${AcpLocalBridge.SERVER_NAME}\", ToolName=\"${AcpLocalBridge.NATIVE_PREFIX}use_skill\", Arguments={\"name\":\"...\"})` when relevant."
                        )
                        appendLine("<available_skills>")
                        appendLine(formatEffectiveSkillsXml(skills, emptySet()).trimEnd())
                    }
                    SkillDelivery.Via.MOUNTS -> {
                        appendLine(
                            "You have access to the following skills. Read a skill's `SKILL.md` with your file-reading tool when the user's request matches, and follow its instructions."
                        )
                        appendLine("<available_skills>")
                        appendLine(formatEffectiveSkillsXml(skills, exposedTargets).trimEnd())
                    }
                    SkillDelivery.Via.FOLDER -> {
                        appendLine(
                            "You have access to the following skills. Their files are copied under `${CliSkills.GUEST_DIR}` (read-only). Read a skill's `SKILL.md` with your file-reading tool when the user's request matches, and follow its instructions."
                        )
                        appendLine("<available_skills>")
                        appendLine(formatAvailableSkillsXml(skills.map { it.name to it.description }).trimEnd())
                        appendLine("<skill_locations>")
                        delivery.entries.forEach { entry ->
                            appendLine(
                                "<skill_location><name>${escapeSkillXmlText(entry.skill.name)}</name>" +
                                    "<path>${escapeSkillXmlText(entry.guestPath)}</path></skill_location>"
                            )
                        }
                        appendLine("</skill_locations>")
                    }
                }
                append("</available_skills>")
            }
        }

        val titleSection = if (assistant.enableMessageTitle) {
            settings.messageTitlePrompt.takeIf { it.isNotBlank() }
        } else {
            null
        }

        val cheatSheetSection = bridgedToolCheatSheet?.trim()?.takeIf { it.isNotEmpty() }

        val sections = buildList {
            envSection?.takeIf { it.isNotBlank() }?.let { add(PromptSection("workspace_env", "Workspace environment", it)) }
            memorySection?.takeIf { it.isNotBlank() }?.let { add(PromptSection("memory", "Memory catalog", it)) }
            skillsSection?.takeIf { it.isNotBlank() }?.let { add(PromptSection("skills", "Enabled skills", it)) }
            cheatSheetSection?.takeIf { it.isNotBlank() }?.let { add(PromptSection("bridged_tools", "Bridged MCP tools", it)) }
            titleSection?.takeIf { it.isNotBlank() }?.let { add(PromptSection("message_title", "Title instruction", it)) }
        }
        return sections.joinToString("\n\n") { it.content } to sections
    }

    /**
     * Builds a per-turn `<time_reminder>...</time_reminder>` block matching [TimeReminderTransformer] semantics:
     * emitted on the first non-synthetic user message or whenever the gap from the previous user message exceeds [intervalMinutes].
     */
    fun buildTimeReminderBlock(
        history: List<UIMessage>,
        currentUserMessage: UIMessage,
        intervalMinutes: Int = 60,
    ): String? {
        val tz = TimeZone.currentSystemDefault()
        val thresholdSeconds = intervalMinutes.coerceAtLeast(1).toLong() * 60
        val currInstant = currentUserMessage.createdAt.toInstant(tz)
        val prevUser = history.lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }
        val gapSeconds = prevUser?.let { (currInstant - it.createdAt.toInstant(tz)).inWholeSeconds }
        if (gapSeconds != null && gapSeconds <= thresholdSeconds) return null
        val javaInstant = currInstant.toJavaInstant()
        val dayOfWeek = javaInstant.atZone(ZoneId.systemDefault()).dayOfWeek
            .getDisplayName(TextStyle.FULL, Locale.getDefault())
        val timeStr = javaInstant.toLocalDateTime()
        return if (gapSeconds != null) {
            val gapText = when {
                gapSeconds < 3600 -> "${gapSeconds / 60} min"
                gapSeconds < 86400 -> "${gapSeconds / 3600} h"
                else -> "${gapSeconds / 86400} d"
            }
            "<time_reminder>Current time: $dayOfWeek, $timeStr ($gapText since last message)</time_reminder>"
        } else {
            "<time_reminder>Current time: $dayOfWeek, $timeStr</time_reminder>"
        }
    }

    private fun applyStaticMacros(text: String, userName: String?, charName: String): String {
        var result = text
        val resolvedUser = userName?.takeIf { it.isNotBlank() }
        if (resolvedUser != null) {
            result = result
                .replace("{{user}}", resolvedUser)
                .replace("<USER>", resolvedUser)
                .replace("{{nickname}}", resolvedUser)
        }
        val resolvedChar = charName.takeIf { it.isNotBlank() }
        if (resolvedChar != null) {
            result = result
                .replace("{{char}}", resolvedChar)
                .replace("<BOT>", resolvedChar)
        }
        return result
    }

    fun hash(prompt: String): String =
        MessageDigest.getInstance("SHA-256").digest(prompt.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Identity of a chat history: edits, deletions, branch switches and regenerations all change it. */
    fun fingerprint(messages: List<UIMessage>): String = hash(messages.joinToString(",") { it.id.toString() })

    /** Compare what AGY can keep. Display metadata and private reasoning never represent a history change. */
    internal fun historyFingerprint(messages: List<UIMessage>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray()
            digest.update("${bytes.size}:".toByteArray())
            digest.update(bytes)
        }
        fun content(part: UIMessagePart) {
            when (part) {
                is UIMessagePart.Text -> {
                    add("text")
                    add(part.text)
                }
                is UIMessagePart.Document -> {
                    add("document")
                    add(part.fileName)
                    add(part.mime)
                    add(part.url)
                }
                is UIMessagePart.Image -> {
                    add("image")
                    add(part.url)
                    add(part.originalDetail.toString())
                }
                is UIMessagePart.Audio -> {
                    add("audio")
                    add(part.url)
                }
                is UIMessagePart.Video -> {
                    add("video")
                    add(part.url)
                }
                is UIMessagePart.Tool -> {
                    add("tool")
                    add(part.toolCallId)
                    add(part.toolName)
                    add(part.input)
                    add(part.approvalState.toString())
                    add(AcpParts.status(part).orEmpty())
                    add(AcpParts.titleOf(part))
                    add(part.metadata?.obj(AcpParts.META_KEY)?.get("locations")?.toString().orEmpty())
                    for (result in part.output) content(result)
                    add("end-tool")
                }
                else -> return
            }
            if (part !is UIMessagePart.Text && part !is UIMessagePart.Tool) add(part.workspacePath.orEmpty())
            part.metadata?.let { metadata ->
                for (key in listOf(DiceRecord.KEY, BoardRecord.KEY, StewardRecord.KEY)) {
                    metadata[key]?.let {
                        add(key)
                        add(it.toString())
                    }
                }
            }
        }
        for ((index, message) in messages.withIndex()) {
            if (messages.isLocalExchange(index)) continue
            add(message.id.toString())
            add(if (message.isContextCheckpoint) "checkpoint" else message.role.name)
            for (part in message.parts) content(part)
        }
        return digest.digest().toHexString()
    }

    private fun List<UIMessage>.isLocalExchange(index: Int): Boolean =
        AcpParts.isLocalRecord(this[index], getOrNull(index + 1))

    /** [number] counts from 1 within the effective context, including any prior summary. */
    data class TranscriptEntry(
        val number: Int,
        val role: String,
        val createdAt: LocalDateTime,
        val body: String,
        val messageId: Uuid? = null,
        val unfinished: Boolean = false,
    )

    internal fun stoppedEntry(message: UIMessage, number: Int, fragments: List<String>) =
        TranscriptEntry(number, "Assistant", message.createdAt, fragments.joinToString(""), message.id, unfinished = true)

    private val skillMounts = listOf(CliSkills.NATIVE_GUEST_DIR, CliSkills.GUEST_DIR, "/skills", "/builtin_skills")
    private val workspaceTools = setOf("read_file", "write_file", "edit_file")
    private val privateOutput = Regex(
        """(?i)(?:\b(?:authorization|cookie|api[-_]?key|access[-_]?token|refresh[-_]?token|password|secret|token)["']?\s*[:=]|\bbearer\s+\S+|(?:sk-|AIza)[\w-]{12,}|-----BEGIN [\w ]*PRIVATE KEY|/\.antihistory/|/\.rikkihub-agy/|rk__history_read|<earlier_conversation>)""",
    )

    /** Never replay command lines, dispatch envelopes, or a tool's copy of the earlier transcript. */
    private fun toolReceipt(
        part: UIMessagePart.Tool,
        name: String,
        title: String?,
        status: String,
        workspaceRoot: String,
        exposeUpload: Boolean,
        allowedBuiltinTools: Set<String>?,
    ): String {
        val outcome = "[Tool $name: $status]"
        if (name !in workspaceTools || allowedBuiltinTools != null && name !in allowedBuiltinTools) return outcome
        val locations = part.metadata?.obj(AcpParts.META_KEY)?.arr("locations").orEmpty()
        val paths = buildSet {
            (part.inputAsJson() as? JsonObject)?.let(AgyGuardEvaluator::argPath)?.let(::add)
            for (location in locations) (location as? JsonObject)?.str("path")?.let(::add)
        }.map { AgyGuardEvaluator.normalizeGuestPath(it.removePrefix("file://"), "/workspace") }
        if (title?.let(privateOutput::containsMatchIn) == true) return outcome
        for (path in paths) {
            if (privateOutput.containsMatchIn(path)) return outcome
            if (!AgyGuardEvaluator.isGuestSubpath(path, workspaceRoot) &&
                !(exposeUpload && AgyGuardEvaluator.isGuestSubpath(path, "/upload"))
            ) return outcome
        }
        if (paths.isEmpty()) return outcome
        return buildString {
            append(outcome)
            if (paths.isNotEmpty()) append(" ").append(paths.joinToString())
            if (part.approvalState is ToolApprovalState.Denied || AcpParts.hasPlaceholderOutput(part)) return@buildString
            for (result in part.output) {
                if (result !is UIMessagePart.Text || result.text.isBlank()) continue
                if (privateOutput.containsMatchIn(result.text) || CliHistory.GENERATED_HEADER in result.text ||
                    "/run/rikkihub/results/" in result.text || "/.system_generated/steps/" in result.text
                ) continue
                append("\n[Recorded result]\n").append(result.text)
            }
        }
    }

    /**
     * The chat so far as text for a fresh agent session ([CliHistory] writes it as files): tool calls as
     * one line each, attachments as guest paths. Messages with nothing to show are left out.
     */
    fun transcript(
        messages: List<UIMessage>,
        filesScope: String? = null,
        exposeUpload: Boolean = false,
        includeToolResults: Boolean = false,
        toolScope: String? = null,
        allowedBuiltinTools: Set<String>? = null,
        canReadForkResult: ((UIMessage, Int) -> Boolean)? = null,
    ): List<TranscriptEntry> {
        val entries = mutableListOf<TranscriptEntry>()
        val workspaceRoot = filesScope?.let(WorkspaceFilesScope::guestPath) ?: "/workspace"
        for ((index, message) in messages.withIndex()) {
            if (messages.isLocalExchange(index)) continue
            val role = when (message.role) {
                MessageRole.USER -> if (message.isContextCheckpoint) "Earlier conversation summary" else "User"
                MessageRole.ASSISTANT -> "Assistant"
                else -> continue
            }
            val body = message.parts.mapIndexedNotNull { slot, part ->
                when (part) {
                    is UIMessagePart.Text -> part.text.takeIf { it.isNotBlank() }
                    is UIMessagePart.Tool -> {
                        val name = part.toolName.removePrefix(AcpParts.TOOL_PREFIX)
                        // The agent's title is what the call did (the command, the file); the name alone is only its kind.
                        val title = part.metadata?.obj(AcpParts.META_KEY)?.str("title")
                            ?.replace('\n', ' ')?.trim()?.take(TOOL_TITLE_CHARS)?.takeIf { it.isNotEmpty() }
                        val status = when {
                            part.approvalState is ToolApprovalState.Denied -> "denied"
                            part.approvalState is ToolApprovalState.Pending -> "not run"
                            AcpParts.unconfirmedWorkspace(part) != null ||
                                AcpParts.hasPlaceholderOutput(part) && AcpParts.status(part) != "failed" -> "unconfirmed"
                            else -> AcpParts.status(part) ?: if (part.isExecuted) "completed" else "not run"
                        }
                        val readable = includeToolResults && status in setOf("completed", "failed") &&
                            (canReadForkResult?.invoke(message, slot) ?: (toolScope == null || toolScope == message.cliToolScope))
                        when {
                            readable ->
                                toolReceipt(part, name, title, status, workspaceRoot, exposeUpload, allowedBuiltinTools)
                            includeToolResults || allowedBuiltinTools != null || toolScope != null ||
                                canReadForkResult != null -> "[Tool $name: $status]"
                            else -> "[Tool $name${title?.let { " `$it`" }.orEmpty()}: $status]"
                        }
                    }
                    is UIMessagePart.Image -> {
                        val guestPath = resolveCliGuestPath(part, filesScope, exposeUpload)
                        if (guestPath != null) "[Image at $guestPath]" else "[Image]"
                    }
                    is UIMessagePart.Document -> {
                        val guestPath = resolveCliGuestPath(part, filesScope, exposeUpload)
                        if (guestPath != null) "[File ${part.fileName} at $guestPath]" else "[File ${part.fileName}]"
                    }
                    is UIMessagePart.Video -> resolveCliGuestPath(part, filesScope, exposeUpload)?.let { "[Video at $it]" }
                        ?: "[Video unavailable]".takeIf { includeToolResults }
                    is UIMessagePart.Audio -> resolveCliGuestPath(part, filesScope, exposeUpload)?.let { "[Audio at $it]" }
                        ?: "[Audio unavailable]".takeIf { includeToolResults }
                    else -> null
                }
            }.joinToString("\n")
            if (body.isNotBlank()) entries += TranscriptEntry(
                entries.size + 1, role, message.createdAt, body, message.id, unfinished = message.stopped != null,
            )
        }
        return entries
    }
}
