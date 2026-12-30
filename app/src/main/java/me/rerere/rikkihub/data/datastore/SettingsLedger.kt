package me.rerere.rikkihub.data.datastore

import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.model.regexScripts
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.data.mutation.ExpectedVersions
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationDomain
import me.rerere.rikkihub.data.mutation.VersionToken
import kotlin.uuid.Uuid

/** Trusted host read snapshot; private settings never become a model DTO. */
internal data class SettingsReadSnapshot(
    val settings: Settings,
    val epoch: Long,
    val objects: Map<String, VersionToken>,
    val collections: Map<String, Long>,
    val workspaceChanges: Map<String, SettingsLedger.WorkspaceChange>,
)

/** Lives in the SAME Preferences transaction as the business data. */
@Serializable
internal data class SettingsLedger(
    val objects: Map<String, SettingsLedgerEntry> = emptyMap(),
    val collections: Map<String, Long> = emptyMap(),
    val commitRevision: Long = 0,
    val receipts: Map<String, SettingsOperationReceipt> = emptyMap(),
    val workspaceBindings: Map<String, WorkspaceChange> = emptyMap(),
    val agyAuthGeneration: String? = null,
) {
    enum class WorkspaceOrigin { MANUAL, SKILL, UNDO, DELETE, IMPORT, RESTORE, CREATE, OTHER }

    @Serializable
    data class WorkspaceChange(
        val id: String,
        val from: Uuid?,
        val to: Uuid?,
        val sharedHost: String?,
        val firstBinding: Boolean,
        val previousId: String? = null,
        val origin: String? = null,
        val bindingOperation: String? = null,
        val legacyUnbound: Boolean = false,
        val legacyPickerCleanup: Boolean = false,
        val resetsUnmarkedDirectory: Boolean = previousId != null && from != to && origin != WorkspaceOrigin.CREATE.name,
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val fromIds: List<Uuid>? = null,
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val toIds: List<Uuid>? = null,
    ) {
        val replacesSettings: Boolean get() = origin == WorkspaceOrigin.RESTORE.name || origin == WorkspaceOrigin.IMPORT.name
        val effectiveFromIds: List<Uuid> get() = fromIds ?: listOfNotNull(from)
        val effectiveToIds: List<Uuid> get() = toIds ?: listOfNotNull(to)
    }

    fun withWorkspaceChanges(
        before: Settings?,
        after: Settings,
        origin: WorkspaceOrigin = WorkspaceOrigin.OTHER,
        bindingOperation: String? = null,
        legacyPickerCleanup: Boolean = false,
    ): SettingsLedger {
        val replacing = origin == WorkspaceOrigin.RESTORE || origin == WorkspaceOrigin.IMPORT
        if (!replacing && before != null && before.assistants === after.assistants) return this
        val previous = before?.assistants?.associateBy { it.id }
        val bindings = buildMap {
            for (assistant in after.assistants) {
                val id = assistant.id.toString()
                val old = previous?.get(assistant.id)
                val oldIds = old?.workspaceIds.orEmpty()
                val newIds = assistant.workspaceIds
                if (!replacing && old != null && oldIds == newIds) {
                    workspaceBindings[id]?.let { put(id, it) }
                    continue
                }
                val prior = workspaceBindings[id]
                val source = if (!replacing && before != null && old == null && origin != WorkspaceOrigin.UNDO) {
                    WorkspaceOrigin.CREATE
                } else origin
                // A never-bound new assistant is eligible. An empty value after undo, restore or recreation isn't.
                val firstCandidate = old != null && oldIds.isEmpty() && assistant.workspaceId != null &&
                    (source == WorkspaceOrigin.MANUAL || source == WorkspaceOrigin.SKILL) &&
                    (objects["assistant:$id"]?.generation ?: 0L) == 0L && prior?.from == null && prior?.to == null
                val primaryChanged = old?.workspaceId != assistant.workspaceId
                put(id, WorkspaceChange(
                    id = Uuid.random().toString(),
                    from = old?.workspaceId,
                    to = assistant.workspaceId,
                    sharedHost = before?.sharedCliWorkspaceId,
                    firstBinding = firstCandidate && (prior == null || prior.origin == WorkspaceOrigin.CREATE.name),
                    previousId = before?.let { prior?.id.orEmpty() },
                    origin = source.name,
                    bindingOperation = bindingOperation.takeIf { source == WorkspaceOrigin.MANUAL },
                    legacyUnbound = firstCandidate && prior != null && prior.origin == null,
                    legacyPickerCleanup = legacyPickerCleanup && source == WorkspaceOrigin.MANUAL,
                    // A settings replay can precede the first load of a pre-DB62 conversation.
                    // Changing only extraWorkspaceIds keeps resetsUnmarkedDirectory false unless already flagged.
                    resetsUnmarkedDirectory = before != null && source != WorkspaceOrigin.CREATE &&
                        (primaryChanged || prior?.resetsUnmarkedDirectory == true),
                    fromIds = oldIds.takeIf { it.size > 1 },
                    toIds = newIds.takeIf { it.size > 1 },
                ))
            }
        }
        return if (bindings == workspaceBindings) this else copy(workspaceBindings = bindings)
    }

    // Top-bar launches use the first built-in override and the last value of each name.
    // Compare the existing settings entries in memory. Only a random generation is persisted.
    fun withAgyAuth(before: Settings?, after: Settings): SettingsLedger {
        fun Settings.authOverride() = builtInCliEnvOverrides.firstOrNull { it.id == CliAgent.AGY }
            ?.envVars?.lastOrNull { it.name == "GEMINI_API_KEY" }?.takeIf { it.value.isNotBlank() }

        val active = after.authOverride()
        val generation = when {
            active == null -> null
            agyAuthGeneration != null && before?.authOverride() == active -> agyAuthGeneration
            else -> Uuid.random().toString()
        }
        return if (generation == agyAuthGeneration) this else copy(agyAuthGeneration = generation)
    }

    fun token(key: String, epoch: Long): VersionToken? = objects[key]
        ?.takeUnless { it.deleted }
        ?.let { VersionToken(MutationDomain.SETTINGS, key, epoch, it.generation, it.revision) }

    fun assertExpected(epoch: Long, expected: ExpectedVersions) {
        expected.objects.forEach { (key, wanted) ->
            if (wanted.domain != MutationDomain.SETTINGS || wanted.objectKey != key || token(key, epoch) != wanted) {
                throw MutationConflictException("settings object version changed: $key")
            }
        }
        expected.collections.forEach { (key, wanted) ->
            if ((collections[key] ?: 0) != wanted) {
                throw MutationConflictException("settings collection version changed: $key")
            }
        }
    }

    fun seed(settings: Settings): SettingsLedger {
        val missingObjects = settingsObjects(settings).keys.filterNot(objects::containsKey)
        // Older installations may have only deletedAssistantIds as evidence of reuse.
        val missingDeleted = settings.deletedAssistantIds.map { "assistant:$it" }.filterNot(objects::containsKey)
        val missingCollections = settingsCollections(settings).keys.filterNot(collections::containsKey)
        val seeded = withAgyAuth(settings, settings)
        if (missingObjects.isEmpty() && missingDeleted.isEmpty() && missingCollections.isEmpty()) return seeded
        return seeded.copy(
            objects = objects + missingDeleted.associateWith { SettingsLedgerEntry(deleted = true) } +
                missingObjects.associateWith { SettingsLedgerEntry() },
            collections = if (missingCollections.isEmpty()) collections else collections + missingCollections.associateWith { 0L },
        )
    }

    fun changed(
        oldObjects: Map<String, Any?>,
        newObjects: Map<String, Any?>,
        oldCollections: Map<String, List<Any?>>,
        newCollections: Map<String, List<Any?>>,
    ): SettingsLedger {
        val nextObjects = objects.toMutableMap()
        for (key in oldObjects.keys + newObjects.keys) {
            val old = oldObjects[key]
            val new = newObjects[key]
            val entry = nextObjects[key] ?: SettingsLedgerEntry()
            nextObjects[key] = when {
                old === new || old == new -> entry
                new == null -> entry.copy(generation = entry.generation + 1, revision = 0, deleted = true)
                old == null -> SettingsLedgerEntry(
                    generation = entry.generation + if (entry.deleted) 1 else 0,
                    revision = 1,
                )
                else -> entry.copy(revision = entry.revision + 1, deleted = false)
            }
        }
        val nextCollections = collections.toMutableMap()
        for ((key, value) in newCollections) {
            val oldVal = oldCollections[key]
            if (oldVal !== value && oldVal != value) nextCollections[key] = (nextCollections[key] ?: 0) + 1
        }
        return copy(objects = nextObjects, collections = nextCollections, commitRevision = commitRevision + 1)
    }

    fun changed(before: Settings, after: Settings): SettingsLedger = changed(
        oldObjects = settingsObjects(before),
        newObjects = settingsObjects(after),
        oldCollections = settingsCollections(before),
        newCollections = settingsCollections(after),
    )
}

@Serializable
internal data class SettingsLedgerEntry(
    val generation: Long = 0,
    val revision: Long = 0,
    val deleted: Boolean = false,
)

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
internal data class SettingsOperationReceipt(
    val operationId: String,
    val requestFingerprint: String,
    val appliedAtMillis: Long,
    val epoch: Long,
    val afterTokens: Map<String, String>,
    val afterCollections: Map<String, Long> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val workspaceBindingId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val workspaceEditKeys: Set<String> = emptySet(),
)

internal const val SHARED_CLI_WORKSPACE_KEY = "setting:sharedCliWorkspaceId"

internal fun settingsObjects(settings: Settings): Map<String, Any?> = buildMap {
    settings.assistants.forEach { put("assistant:${it.id}", it) }
    settings.providers.forEach { provider ->
        put("provider:${provider.id}", provider)
        provider.models.forEach { put("model:${it.id}", it) }
    }
    settings.lorebooks.forEach { put("lorebook:${it.id}", it) }
    // 内部键名沿用 modeInjection：提示词库就是原来的模式注入，管理链/撤销按这个键找对象
    settings.promptLibrary.forEach { put("modeInjection:${it.identifier}", it) }
    settings.quickMessages.forEach { put("quickMessage:${it.id}", it) }
    settings.dice.forEach { put("dice:${it.id}", it) }
    settings.mcpServers.forEach { put("mcpServer:${it.id}", it) }
    settings.assistantTags.forEach { put("assistantTag:${it.id}", it) }
    // 创造助手按条目、预设条目、正则脚本逐个管理：它们各有自己的版本号
    settings.lorebooks.forEach { book -> book.entries.forEach { put("lorebookEntry:${book.id}/${it.uid}", it) } }
    settings.assistants.forEach { assistant ->
        assistant.promptPreset.prompts.forEach { put("presetEntry:${assistant.id}/${it.identifier}", it) }
        assistant.promptPreset.regexScripts.forEach { put("assistantRegex:${assistant.id}/${it.id}", it) }
    }
    settings.tavern.regexScripts.forEach { put("globalRegex:${it.id}", it) }
    put("setting:tavern", settings.tavern)
    settings.searchServices.forEach { put("searchService:${it.id}", it) }
    settings.asrProviders.forEach { put("asrProvider:${it.id}", it) }
    settings.ttsProviders.forEach { put("ttsProvider:${it.id}", it) }
    put("setting:chatModelId", settings.chatModelId)
    put("setting:fastModelId", settings.fastModelId)
    put("setting:translateModeId", settings.translateModeId)
    put("setting:translateVisionModelId", settings.translateVisionModelId?.toString() ?: "FOLLOW_TRANSLATE")
    put("setting:imageGenerationModelId", settings.imageGenerationModelId)
    put("setting:ocrModelId", settings.ocrModelId)
    put("setting:titleModelId", settings.titleModelId)
    put("setting:chatCliEffort", settings.chatCliEffort)
    put("setting:fastCliEffort", settings.fastCliEffort)
    put("setting:titleCliEffort", settings.titleCliEffort)
    put("setting:translateCliEffort", settings.translateCliEffort)
    put("setting:translateVisionCliEffort", settings.translateVisionCliEffort)
    put("setting:ocrCliEffort", settings.ocrCliEffort)
    put("setting:tuiqiao", settings.tuiqiao)
    put("setting:zaizao", settings.zaizao)
    put("setting:compression", settings.compression)
    put("setting:promptPolish", settings.promptPolish)
    put("setting:qubagu", settings.qubagu)
    put("setting:memoryDream", settings.memoryDream)
    put("setting:titlePrompt", settings.titlePrompt)
    put("setting:translatePrompt", settings.translatePrompt)
    put("setting:suggestionPrompt", settings.suggestionPrompt)
    put("setting:ocrPrompt", settings.ocrPrompt)
    put("setting:messageTitlePrompt", settings.messageTitlePrompt)
    put("setting:toolOverrides", settings.toolOverrides)
    settings.promptTemplates.forEach { put("promptTemplate:${it.id}", it) }
    put("setting:promptTemplateId", settings.promptTemplateId)
    put("setting:assistantId", settings.assistantId)
    put("setting:favoriteModels", settings.favoriteModels)
    put("setting:deletedAssistantIds", settings.deletedAssistantIds)
    put(SHARED_CLI_WORKSPACE_KEY, settings.sharedCliWorkspaceId ?: "")
    put("setting:defaultCliPermissionMode", settings.defaultCliPermissionMode.name)
    put("setting:cliAgentDefaults", settings.cliAgentDefaults)
    put("setting:cliHistoryPrompt", settings.cliHistoryPrompt)
}

/** Predicate revisions also change when a binding changes without adding/removing an object. */
internal fun settingsCollections(settings: Settings): Map<String, List<Any?>> = buildMap {
    put("assistants", settings.assistants)
    put("promptTemplates", settings.promptTemplates)
    put("assistants[].promptTemplateId", settings.assistants.map { it.id to it.promptTemplateId })
    put("providers", settings.providers)
    put("lorebooks", settings.lorebooks)
    put("modeInjections", settings.promptLibrary)
    put("quickMessages", settings.quickMessages)
    put("dice", settings.dice)
    put("mcpServers", settings.mcpServers)
    // SDK token renewal keeps a grant. Revocation, reauthorization or a changed destination does not.
    settings.mcpServers.forEach { server ->
        val options = server.commonOptions
        val oauth = options.oauth
        val grant = oauth?.copy(accessToken = null, refreshToken = null, expiresAt = 0)
        put("mcpGrant:${server.id}", listOf(server.clone(commonOptions = options.copy(oauth = grant)), oauth?.isAuthorized))
    }
    settings.assistants.filter { it.mcpServers.isNotEmpty() }.forEach {
        put("mcpBinding:${it.id}", it.mcpServers.toList())
    }
    put("assistantTags", settings.assistantTags)
    put("searchServices", settings.searchServices)
    put("asrProviders", settings.asrProviders)
    put("ttsProviders", settings.ttsProviders)
    put("favoriteModels", settings.favoriteModels)
    put("assistants[].quickMessageIds", settings.assistants.map { it.id to it.quickMessageIds })
    put("assistants[].modeInjectionIds", settings.assistants.map { it.id to it.libraryEntryIds })
    put("assistants[].lorebookIds", settings.assistants.map { it.id to it.lorebookIds })
    put("assistants[].diceIds", settings.assistants.map { it.id to it.diceIds })
    put("assistants[].enabledSkills", settings.assistants.map { it.id to it.enabledSkills })
    put("assistants[].chatModelId", settings.assistants.map { it.id to it.chatModelId })
    put("assistants[].workspaceId", settings.assistants.map { it.id to it.workspaceId })
    put("assistants[].workspaceIds", settings.assistants.map { it.id to it.workspaceIds })
    put("defaults.modelSlots", listOf(settings.chatModelId, settings.fastModelId, settings.translateModeId,
        settings.translateVisionModelId, settings.imageGenerationModelId, settings.ocrModelId, settings.titleModelId,
        settings.chatCliEffort, settings.fastCliEffort, settings.translateCliEffort, settings.translateVisionCliEffort,
        settings.ocrCliEffort, settings.titleCliEffort))
    put("defaults.prompts", listOf(settings.titlePrompt, settings.translatePrompt, settings.suggestionPrompt,
        settings.ocrPrompt, settings.messageTitlePrompt))
    settings.providers.forEach { put("providers.${it.id}.models", it.models) }
    settings.lorebooks.forEach { put("lorebooks.${it.id}.entries", it.entries) }
    settings.assistants.forEach {
        put("assistants.${it.id}.presetEntries", listOf(it.promptPreset.prompts, it.promptPreset.promptOrder))
        put("assistants.${it.id}.regexScripts", it.promptPreset.regexScripts)
    }
    put("tavern", listOf(settings.tavern))
    put("tavern.regexScripts", settings.tavern.regexScripts)
}
