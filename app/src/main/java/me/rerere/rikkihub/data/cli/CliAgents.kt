package me.rerere.rikkihub.data.cli

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.CustomHeader
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.ai.tools.resolveFreehandBashApproval
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.model.Assistant
import kotlin.uuid.Uuid

@Serializable
enum class CliPermissionMode {
    @SerialName("ask") ASK,
    @SerialName("auto") AUTO,
}

/** A user-added ACP agent. `{system_prompt_file}` in [args] becomes the container path of the assistant prompt. */
@Serializable
data class CustomCliAgentConfig(
    val id: String = Uuid.random().toString(),
    val name: String = "",
    val executable: String = "",
    val args: List<String> = emptyList(),
    val envVars: List<CustomHeader> = emptyList(),
    val loginCommand: String = "",
    val installCommand: String = "",
)

/** Extra environment for a built-in agent ([id] = its agent id); a list so settings merge by id. */
@Serializable
data class CliEnvOverride(
    val id: String,
    val envVars: List<CustomHeader> = emptyList(),
)

/** Per-agent default model/mode/config options for new CLI conversations; keyed by [id] for settings merge. */
@Serializable
data class CliAgentDefaultConfig(
    val id: String,
    val modelId: String? = null,
    val modeId: String? = null,
    val configValues: Map<String, String> = emptyMap(),
) {
    val isEmpty: Boolean
        get() = modelId.isNullOrBlank() && modeId.isNullOrBlank() && configValues.isEmpty()
}

/**
 * The CLI state of one conversation. Written only through `ChatService.updateSessionMetadata`
 * (its own column); full conversation saves keep the stored value.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ConversationCliSession(
    val agentId: String,
    val acpSessionId: String? = null,
    val permissionMode: CliPermissionMode = CliPermissionMode.ASK,
    /** Legacy model/mode choice for agents without config options. */
    val modelId: String? = null,
    val modeId: String? = null,
    /** Chosen session config options (id → value), re-applied when a new agent session starts. */
    val configValues: Map<String, String> = emptyMap(),
    val systemPromptHash: String? = null,
    /** Fingerprint of the chat the agent session has seen; a different one means the chat was edited. */
    val historyFingerprint: String? = null,
    /** The next session must start with the conversation history (fork, restart). */
    val needsHistorySeed: Boolean = false,
    val lastActiveAtMillis: Long = 0L,
    /** Selected `agy` profile mode (null = inherit workspace default for new sessions, or preserve RAW_AGY for legacy sessions). */
    val profileMode: AgyProfileMode? = null,
    /** Selected workspace custom agent name under `/workspace/.agents/agents/` when [profileMode] is `WORKSPACE_AGENT`. */
    val workspaceAgentName: String? = null,
    /** Whether `WORKSPACE_AGENT` mode replaces the main agent's Markdown body with RikkiHub's assistant prompt in an isolated copy. */
    val replaceWorkspaceAgentBody: Boolean = true,
    /** Launch identity of the generated profile. Transport changes can reopen the same native session. */
    val agentProfileHash: String? = null,
    /** True when this CLI conversation borrows the global shared `agy` container in isolated pure-chat mode. */
    val usesSharedWorkspace: Boolean = false,
    /** Runtime host identity (`"__shared_runtime__"` or workspaceId) that owns [acpSessionId]; mismatch triggers rebuild. */
    val hostKey: String? = null,
    /** Shared runtime generation UUID when [acpSessionId] was created; reinstall/uninstall bumps it to invalidate resume. */
    val runtimeGeneration: String? = null,
    /** The level came from the preceding model. An explicit selection must never silently fall back. */
    val inheritedThoughtLevel: Boolean = false,
    val localBinding: String? = null,
    val historyLookup: Boolean = false,
    val lastPromptTokens: Long? = null,
    val lastPromptModel: String? = null,
    val injectedWorldInfo: Map<String, String> = emptyMap(),
    val freehandWorkspaceId: String? = null,
    val agyVersion: String? = null,
    val agyRevision: String? = null,
    val agyRevisionPending: Boolean = false,
    val agyRevisionProof: String? = null,
    val agyFirstNode: String? = null,
    val agyHistoryCopies: Map<String, String> = emptyMap(),
    val agyQuestionByAnswer: Map<String, String> = emptyMap(),
    val agyCarried: Set<String> = emptySet(),
    val agyCarriedByQuestion: Map<String, List<String>> = emptyMap(),
    val agyPartlyCarried: Set<String> = emptySet(),
    val agyOmitted: Set<String> = emptySet(),
    val agyPreviousSid: String? = null,
    val agyPendingTurn: String? = null,
    val agyVariableChange: String? = null,
    val agyRestoreStamp: String? = null,
    val agyUnsettled: List<String> = emptyList(),
    val agyForkFromSid: String? = null,
    /** Names in the transcript retain their owner across resets and forks, without carrying any grants. */
    val mcpAliases: Map<String, String> = emptyMap(),
    val agyBindingId: String? = null,
    val agyLoginSource: String? = null,
    val agySelectionHash: String? = null,
    val agyBindingSource: BindingSource? = null,
    val agyBindingStatus: String? = null,
    /** Only a choice made for this chat survives a change of defaults as an override. */
    val permissionModeExplicit: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val agyAppliedProfile: AppliedProfile? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val agyProfileSource: ProfileSource? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val agyProjectionBase: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val agyFragmentCopies: Map<String, String> = emptyMap(),
) {
    /** Declarations accepted on this native session, independent of the current settings preview. */
    @Serializable
    data class AppliedProfile(val agent: String, val append: String, val skills: String, val tools: String)

    @Serializable
    data class ProfileSource(val owner: BindingSource, val profileHash: String?, val applied: AppliedProfile?)

    /** The former native owner stays outside the target's mounts. A revision key also locates its saved window. */
    @Serializable
    data class BindingSource(
        val bindingId: String?,
        val targetBindingId: String,
        val workspaceCwd: String?,
        val workspaceCwdScoped: Boolean,
        val hostKey: String?,
        val runtimeGeneration: String?,
        val loginSource: String?,
        val acpSessionId: String,
        val localBinding: String?,
        val agyRevision: String?,
        val agyRevisionProof: String?,
        val agySelectionHash: String?,
        val historyFingerprint: String?,
        val agyFirstNode: String?,
    )

    val isFreehandAgy: Boolean
        get() = agentId == CliAgent.AGY && (profileMode == AgyProfileMode.FREEHAND || !freehandWorkspaceId.isNullOrBlank())

    internal fun pendingTurns(): List<String> = agyPendingTurn?.let { agyUnsettled + it } ?: agyUnsettled

    internal fun agyChoiceHash(): String? {
        if (agentId != CliAgent.AGY) return null
        val choices = configValues.filterValues { it.isNotBlank() }.toSortedMap()
        modelId?.takeIf { it.isNotBlank() }?.let { choices["model"] = it }
        modeId?.takeIf { it.isNotBlank() }?.let { choices["mode"] = it }
        if (inheritedThoughtLevel) choices.remove("thought_level")
        return if (choices.isEmpty()) null else CliPrompts.hash(Json.encodeToString<Map<String, String>>(choices))
    }

    internal fun rebuildHistory() = reset().copy(
        agyUnsettled = pendingTurns(), agyPreviousSid = acpSessionId ?: agyPreviousSid,
        agyQuestionByAnswer = agyQuestionByAnswer,
    )

    internal fun matchesFreehandWorkspace(assistant: Assistant?, workspace: WorkspaceEntity?): Boolean =
        workspace != null && workspace.isFreehandCommandEnabled() && belongsToFreehandWorkspace(assistant, workspace)

    internal fun belongsToFreehandWorkspace(assistant: Assistant?, workspace: WorkspaceEntity?): Boolean =
        isFreehandAgy && !usesSharedWorkspace && workspace != null && workspace.id == freehandWorkspaceId &&
            assistant?.workspaceId?.toString() == workspace.id && !workspace.remoteEnabled &&
            workspace.mode == WorkspaceMode.FREEHAND

    internal fun commandNeedsApproval(workspace: WorkspaceEntity): Boolean =
        permissionMode == CliPermissionMode.ASK || resolveFreehandBashApproval(workspace.toolApprovalOverrides(), false)

    internal fun withPermissionChoice(mode: CliPermissionMode?): ConversationCliSession =
        if (mode == null) this else copy(permissionMode = mode, permissionModeExplicit = true)

    internal fun forWorkspacePermission(settings: Settings, assistant: Assistant): ConversationCliSession {
        if (agentId != CliAgent.AGY || isFreehandAgy || assistant.workspaceId == null ||
            permissionModeExplicit || permissionMode == CliPermissionMode.ASK
        ) return this
        // Binding clears the former assistant override. An inherited AUTO needs a current default.
        val current = assistant.defaultCliPermissionMode ?: settings.defaultCliPermissionMode
        return if (permissionMode == current) this else copy(permissionMode = current)
    }

    /** Only for checking reuse of a channel. Tasks and approvals retain the complete execution identity. */
    internal fun forChannelReuse(): ConversationCliSession = if (agentId == CliAgent.AGY) copy(
        modelId = null,
        modeId = null,
        configValues = emptyMap(),
        inheritedThoughtLevel = false,
        permissionMode = CliPermissionMode.ASK,
        permissionModeExplicit = false,
    ) else this

    internal fun selectAgyOptions(
        live: AcpSession.Channel?,
        cached: CliAgentCatalog?,
        model: String?,
        mode: String?,
        option: Pair<String, String>?,
    ): ConversationCliSession {
        val runtime = live?.runtime?.value
        val catalogue = runtime ?: cached?.let {
            AcpRuntimeInfo(configOptions = it.configOptions, models = it.models, currentModelId = it.defaultModelId)
        }
        val options = catalogue?.configOptions.orEmpty()
        val category = options.firstOrNull { it.id == option?.first }?.category ?: option?.first
        val values = configValues.toMutableMap()
        val thought = catalogue?.option("thought_level")
        var inherited = inheritedThoughtLevel

        fun select(key: String, legacy: String?, requested: String?): String? {
            val value = if (category == key) option?.second else requested
            if (value.isNullOrBlank()) return legacy
            val group = catalogue?.option(key)
            val stored = legacy ?: group?.let { values[it.id] } ?: values[key]
            // Reapplying a saved value must not change its wire field when the catalogue is incomplete.
            if (value == stored) return legacy
            values.remove(key)
            group?.let { values.remove(it.id) }
            val configId = if (category == key) option?.first else group?.takeIf { field ->
                field.options.any { it.id == value } || field.currentValue == value
            }?.id
            if (configId != null) values[configId] = value
            if (key == "model") {
                val previous = thought?.let { values.remove(it.id) } ?: values["thought_level"]
                values.remove("thought_level")
                val complete = configId == null &&
                    (catalogue?.currentModelId == value || catalogue?.models?.any { it.id == value } == true)
                if (!complete) {
                    val level = previous ?: thought?.currentValue?.takeIf {
                        it.isNotBlank() && live != null && !live.modelUnconfirmed &&
                            !live.isChoiceUnconfirmed(thought.id) && (stored == null || runtime?.matchesModel(stored) == true)
                    }
                    if (level != null) values["thought_level"] = level
                }
                inherited = "thought_level" in values
            }
            return value.takeIf { configId == null }
        }

        var nextModel = select("model", modelId, model)
        val nextMode = select("mode", modeId, mode)
        if (option != null && category != "model" && category != "mode") {
            val (id, value) = option
            if (category == "thought_level") {
                if ((values[id] ?: values["thought_level"]) == value) return this
                val field = catalogue?.option("model")
                val selected = nextModel ?: field?.let { values[it.id] } ?: values["model"]
                val family = selected?.let { catalogue?.variantFamily(it) }
                if (field != null && family != null) {
                    nextModel = null
                    values.remove("model")
                    values[field.id] = family
                }
                values.remove("thought_level")
                thought?.let { values.remove(it.id) }
                inherited = false
            }
            values[id] = value
        }
        return copy(modelId = nextModel, modeId = nextMode, configValues = values, inheritedThoughtLevel = inherited)
    }

    internal fun withConfirmedThoughtLevel(runtime: AcpRuntimeInfo): ConversationCliSession {
        if (agentId != CliAgent.AGY || !inheritedThoughtLevel) return this
        val (requested, replacement) = runtime.adjustedThoughtLevel ?: return this
        val option = runtime.option("thought_level") ?: return this
        val model = modelId ?: runtime.option("model")?.let { configValues[it.id] } ?: configValues["model"]
        if (model != null && !runtime.matchesModel(model)) return this
        val key = if (option.id in configValues) option.id else "thought_level"
        if (configValues[key] != requested || option.currentValue != replacement) return this
        return copy(configValues = configValues + (key to replacement))
    }

    /** Forget the agent-side session; the next turn opens a new one seeded with the history. */
    fun reset(): ConversationCliSession = copy(
        acpSessionId = null,
        agyVersion = null,
        agyRevision = null,
        agyRevisionPending = false,
        agyRevisionProof = null,
        agyFirstNode = null,
        agyHistoryCopies = emptyMap(),
        agyQuestionByAnswer = emptyMap(),
        agyCarried = emptySet(),
        agyCarriedByQuestion = emptyMap(),
        agyPartlyCarried = emptySet(),
        agyOmitted = emptySet(),
        agyPreviousSid = null,
        agyPendingTurn = null,
        agyVariableChange = null,
        agyRestoreStamp = null,
        agyUnsettled = emptyList(),
        agyForkFromSid = null,
        agyBindingId = null,
        agyLoginSource = null,
        agySelectionHash = null,
        agyBindingSource = null,
        agyBindingStatus = null,
        agyAppliedProfile = null,
        agyProfileSource = null,
        agyProjectionBase = null,
        agyFragmentCopies = emptyMap(),
        systemPromptHash = null,
        agentProfileHash = null,
        hostKey = null,
        runtimeGeneration = null,
        localBinding = null,
        historyLookup = false,
        lastPromptTokens = null,
        lastPromptModel = null,
        injectedWorldInfo = emptyMap(),
        needsHistorySeed = true,
        historyFingerprint = historyFingerprint.takeUnless { isFreehandAgy },
        profileMode = if (isFreehandAgy) AgyProfileMode.FREEHAND else profileMode,
    )
}

internal const val FREEHAND_AGY_UNAVAILABLE = "当前工作区不能继续使用这次 Antigravity 配置。"

internal sealed interface AgyReuseAction {
    data object ReuseLiveChannel : AgyReuseAction
    data class ReconnectSameSession(val restartProcess: Boolean) : AgyReuseAction
    data object PrepareChangedProfile : AgyReuseAction
    data class RebuildNewSession(val reasons: List<String>) : AgyReuseAction
}

internal data class AgySessionReuseInput(
    val cli: ConversationCliSession,
    val effectiveMode: AgyProfileMode,
    val resolvedWorkspaceAgentName: String?,
    val replaceWorkspaceAgentBody: Boolean,
    val usesSharedWorkspace: Boolean,
    val workspaceId: String,
    val sameOwner: Boolean,
    val effectiveRuntimeGeneration: String?,
    val canonicalHistoryFingerprint: String,
    val processLaunchHash: String,
    val isManagedAgy: Boolean,
    val liveChannelSessionId: String? = null,
    val liveProcessLaunchHash: String? = null,
    val liveChannelSystemAppend: String? = null,
    val desiredSystemAppend: String? = null,
    val legacyProfileHashes: Set<String> = emptySet(),
    val appliedTarget: ConversationCliSession.AppliedProfile? = null,
    val previousProfileChanged: Boolean = false,
)

internal data class AgySessionReuseDecision(
    val action: AgyReuseAction,
    val reasons: List<String>,
    val hostKeyDiverged: Boolean,
    val generationDiverged: Boolean,
    val profileIdentityDiverged: Boolean,
    val historyDiverged: Boolean,
) {
    val willRebuild: Boolean get() = action is AgyReuseAction.RebuildNewSession
}

internal fun resolveAgySessionReuse(input: AgySessionReuseInput): AgySessionReuseDecision {
    val cli = input.cli
    val hostKeyDiverged = !input.sameOwner || (cli.hostKey != null && cli.hostKey != input.workspaceId)
    val generationDiverged = cli.runtimeGeneration != null &&
        input.effectiveRuntimeGeneration != null &&
        cli.runtimeGeneration != input.effectiveRuntimeGeneration
    val domainChanged = cli.usesSharedWorkspace != input.usesSharedWorkspace ||
        cli.isFreehandAgy != (input.effectiveMode == AgyProfileMode.FREEHAND) ||
        cli.agyAppliedProfile != null && !input.isManagedAgy ||
        cli.profileMode != null && (cli.profileMode == AgyProfileMode.RAW_AGY) != (input.effectiveMode == AgyProfileMode.RAW_AGY)
    // The first pass has no target yet. It only decides whether to defer the history tool.
    val profileChanged = input.isManagedAgy && input.processLaunchHash.isNotEmpty() && when {
        input.appliedTarget != null && cli.agyAppliedProfile != null -> cli.agyAppliedProfile != input.appliedTarget
        input.previousProfileChanged -> true
        cli.agentProfileHash == input.processLaunchHash ||
            cli.agentProfileHash != null && cli.agentProfileHash in input.legacyProfileHashes -> false
        cli.isFreehandAgy -> cli.agentProfileHash != null
        cli.profileMode != null && cli.profileMode != input.effectiveMode -> true
        input.effectiveMode == AgyProfileMode.WORKSPACE_AGENT ->
            (cli.workspaceAgentName != null && cli.workspaceAgentName != input.resolvedWorkspaceAgentName) ||
                cli.replaceWorkspaceAgentBody != input.replaceWorkspaceAgentBody
        else -> false
    }
    val profileIdentityDiverged = domainChanged || profileChanged
    val historyDiverged = cli.acpSessionId != null && cli.historyFingerprint != input.canonicalHistoryFingerprint

    if (cli.acpSessionId == null) {
        return AgySessionReuseDecision(
            action = AgyReuseAction.RebuildNewSession(emptyList()),
            reasons = emptyList(),
            hostKeyDiverged = hostKeyDiverged,
            generationDiverged = generationDiverged,
            profileIdentityDiverged = false,
            historyDiverged = false,
        )
    }

    val reasons = buildList {
        if (cli.needsHistorySeed) add("NEEDS_HISTORY_SEED")
        if (profileIdentityDiverged) add("AGENT_PROFILE_CHANGED")
        if (hostKeyDiverged) add("HOST_CHANGED")
        if (generationDiverged) add("RUNTIME_GENERATION_CHANGED")
        if (historyDiverged) add("HISTORY_CHANGED")
    }
    if (reasons.isNotEmpty()) {
        return AgySessionReuseDecision(
            action = if (profileChanged && !domainChanged && !hostKeyDiverged && !generationDiverged && !cli.needsHistorySeed) {
                AgyReuseAction.PrepareChangedProfile
            } else AgyReuseAction.RebuildNewSession(reasons),
            reasons = reasons,
            hostKeyDiverged = hostKeyDiverged,
            generationDiverged = generationDiverged,
            profileIdentityDiverged = profileIdentityDiverged,
            historyDiverged = historyDiverged,
        )
    }

    val liveMatchesSession = input.liveChannelSessionId == cli.acpSessionId
    val processMatches = !input.isManagedAgy || input.liveProcessLaunchHash == input.processLaunchHash
    val appendMatches = input.isManagedAgy || input.liveChannelSystemAppend == input.desiredSystemAppend
    val action = if (liveMatchesSession && processMatches && appendMatches) {
        AgyReuseAction.ReuseLiveChannel
    } else {
        AgyReuseAction.ReconnectSameSession(restartProcess = !liveMatchesSession || !processMatches)
    }
    return AgySessionReuseDecision(
        action = action,
        reasons = emptyList(),
        hostKeyDiverged = false,
        generationDiverged = false,
        profileIdentityDiverged = false,
        historyDiverged = false,
    )
}

internal fun Assistant.withCliDefault(cli: ConversationCliSession?, enabled: Boolean, global: CliPermissionMode): Assistant {
    if (cli?.isFreehandAgy == true) {
        val id = requireNotNull(cli.freehandWorkspaceId)
        require(id == workspaceId?.toString()) { FREEHAND_AGY_UNAVAILABLE }
        return copy(
            freehandAgyWorkspaceIds = if (enabled) freehandAgyWorkspaceIds + id else freehandAgyWorkspaceIds - id,
            disabledFreehandAgyWorkspaceIds = if (enabled) disabledFreehandAgyWorkspaceIds - id else disabledFreehandAgyWorkspaceIds + id,
            defaultCliPermissionMode = if (enabled) cli.permissionMode.takeIf { it != global } else defaultCliPermissionMode,
        )
    }
    return copy(
        defaultCliAgentId = cli?.agentId.takeIf { enabled },
        defaultCliPermissionMode = cli?.permissionMode?.takeIf { enabled && it != global },
    )
}

/** A resolved agent, built-in or custom, ready to launch. */
data class CliAgent(
    val id: String,
    val name: String,
    val executable: String,
    val args: List<String>,
    val envVars: List<CustomHeader>,
    val loginCommand: String,
    val installCommand: String,
    /** Environment variable → ACP auth method to call when the variable is set. */
    val apiKeyAuth: Map<String, String> = emptyMap(),
    val builtIn: Boolean = false,
    /** UTF-8 size of the text one prompt may carry; past it the agent cuts the message without a word. Null = unknown. */
    val maxMessageBytes: Int? = null,
    /** UTF-8 size of the system prompt and one prompt together; past it the agent fails the whole turn. Null = unknown. */
    val maxTurnBytes: Int? = null,
    /** Where the agent writes its own log inside the workspace, for errors that only show there. */
    val logDir: String? = null,
    /** How the agent's reply text starts when it failed inside (it reports the failure as a message, not an error). */
    val internalErrorMarker: String? = null,
) {
    val usesPromptFile: Boolean get() = args.any { PROMPT_FILE_PLACEHOLDER in it }

    companion object {
        const val PROMPT_FILE_PLACEHOLDER = "{system_prompt_file}"
        const val AGY = "builtin:agy"
        const val DROID = "builtin:droid"
        const val AGY_COMPACT_OVERRIDE = "AGY_CLI_AUTO_COMPACT_OVERRIDE"

        private val compactValue = Regex("""([0-9]+(?:[.][0-9]+)?)([KkMm%]?)""")

        internal fun parseAgyCompactThreshold(value: String, window: Int = 1_048_576): Int? {
            val (number, unit) = compactValue.matchEntire(value.trim())?.destructured ?: return null
            val amount = number.toDoubleOrNull() ?: return null
            val tokens = when (unit.uppercase()) {
                "K" -> amount * 1000
                "M" -> amount * 1_000_000
                "%" -> amount * window / 100
                else -> return number.toIntOrNull()?.takeIf { it in 1..window }
            }
            return tokens.takeIf { it >= 1 && it <= window }?.toInt()
        }

        /** Ubuntu Base has no curl; both official installers and the RikkiHub guard hook rely on it. */
        const val INSTALL_CURL_COMMAND =
            "apt-get update && apt-get install -y --no-install-recommends curl ca-certificates && apt-get clean && rm -rf /var/lib/apt/lists/*"

        private const val ENSURE_CURL =
            "command -v curl >/dev/null 2>&1 || { $INSTALL_CURL_COMMAND; }; "

        val BUILT_IN = listOf(
            CliAgent(
                id = AGY,
                name = "Antigravity",
                executable = "agy",
                args = listOf("acp", "--disable-telemetry"),
                envVars = emptyList(),
                loginCommand = "agy",
                installCommand = ENSURE_CURL + "curl -fsSL https://antigravity.google/cli/install.sh | bash",
                apiKeyAuth = mapOf("GEMINI_API_KEY" to "gemini-api-key"),
                builtIn = true,
                maxMessageBytes = null,
                maxTurnBytes = null,
                logDir = "~/.gemini/antigravity-cli/log/",
                internalErrorMarker = AGY_EXECUTOR_ERROR,
            ),
            CliAgent(
                id = DROID,
                name = "Droid",
                executable = "droid",
                args = listOf("exec", "--output-format", "acp", "--append-system-prompt-file", PROMPT_FILE_PLACEHOLDER),
                envVars = emptyList(),
                loginCommand = "droid",
                installCommand = ENSURE_CURL + "curl -fsSL https://app.factory.ai/cli | sh",
                apiKeyAuth = mapOf("FACTORY_API_KEY" to "factory-api-key"),
                builtIn = true,
            ),
        )

        fun isAllowedEnvName(name: String): Boolean =
            name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))

        fun all(settings: Settings): List<CliAgent> = BUILT_IN.map { agent ->
            agent.copy(envVars = settings.builtInCliEnvOverrides.firstOrNull { it.id == agent.id }?.envVars.orEmpty())
        } + settings.customCliAgents.map { config ->
            CliAgent(
                id = config.id,
                name = config.name.ifBlank { config.executable },
                executable = config.executable,
                args = config.args,
                envVars = config.envVars,
                loginCommand = config.loginCommand,
                installCommand = config.installCommand,
            )
        }

        fun find(settings: Settings, id: String): CliAgent? = all(settings).firstOrNull { it.id == id }

        /**
         * Builds the initial [ConversationCliSession] for [agentId] using consistent precedence:
         * permissionMode = explicit -> current -> assistant override -> global default;
         * model/mode/configOptions = seeded once from [agentDefaults] for [agentId].
         */
        fun initialSession(
            agentId: String,
            defaultPermissionMode: CliPermissionMode = CliPermissionMode.ASK,
            assistantPermissionMode: CliPermissionMode? = null,
            currentPermissionMode: CliPermissionMode? = null,
            explicitPermissionMode: CliPermissionMode? = null,
            agentDefaults: List<CliAgentDefaultConfig> = emptyList(),
            usesSharedWorkspace: Boolean = false,
            profileMode: AgyProfileMode? = null,
            freehandWorkspaceId: String? = null,
            currentPermissionExplicit: Boolean = false,
        ): ConversationCliSession {
            val seeded = agentDefaults.firstOrNull { it.id == agentId }
            val resolvedPermission = explicitPermissionMode
                ?: currentPermissionMode
                ?: assistantPermissionMode
                ?: defaultPermissionMode
            return ConversationCliSession(
                agentId = agentId,
                permissionMode = resolvedPermission,
                permissionModeExplicit = explicitPermissionMode != null ||
                    currentPermissionMode != null && currentPermissionExplicit,
                modelId = seeded?.modelId?.takeIf { it.isNotBlank() },
                modeId = seeded?.modeId?.takeIf { it.isNotBlank() },
                configValues = seeded?.configValues.orEmpty(),
                usesSharedWorkspace = usesSharedWorkspace,
                freehandWorkspaceId = freehandWorkspaceId,
                profileMode = when {
                    freehandWorkspaceId != null -> AgyProfileMode.FREEHAND
                    usesSharedWorkspace -> profileMode.forSharedWorkspace()
                    else -> profileMode
                },
            )
        }
    }
}
