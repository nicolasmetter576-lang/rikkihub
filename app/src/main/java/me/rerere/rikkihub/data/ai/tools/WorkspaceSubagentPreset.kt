package me.rerere.rikkihub.data.ai.tools

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Transient
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.utils.JsonInstant
import java.security.MessageDigest
import kotlin.uuid.Uuid

@Serializable
enum class SpecialistCategory { WRITING, ROLEPLAY_BOARD, ENGINEERING_RESEARCH, CUSTOM }

@Serializable
enum class SpecialistCapability {
    WORKSPACE_READ, WORKSPACE_WRITE, WORKSPACE_SHELL, MEMORY_READ, MEMORY_WRITE, BOARD, WEB_AND_EXTERNAL,
}

@Serializable
enum class SpecialistBuiltinKind { BOARD_MAINTAINER }

@Serializable
enum class SubagentPresetModelSelection {
    @SerialName("workspace_default") WORKSPACE_DEFAULT,
    @SerialName("parent") PARENT,
    @SerialName("fixed") FIXED,
}

@Serializable
data class SubagentPresetGenerationConfig(
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
)

/** A worker definition or frozen workspace projection, never a chat Assistant/credential. */
@OptIn(ExperimentalSerializationApi::class)
@KeepGeneratedSerializer
@Serializable(with = WorkspaceSubagentPreset.Storage::class)
data class WorkspaceSubagentPreset(
    val id: String = Uuid.random().toString(),
    val key: String = "",
    val name: String = "",
    val description: String = "",
    val systemPrompt: String = "",
    val enabled: Boolean = true,
    val modelSelection: SubagentPresetModelSelection = SubagentPresetModelSelection.WORKSPACE_DEFAULT,
    val modelId: String? = null,
    val generationConfig: SubagentPresetGenerationConfig = SubagentPresetGenerationConfig(),
    val acceptContext: Boolean = true,
    val maxSteps: Int = SUBAGENT_DEFAULT_STEPS,
    val sortOrder: Int = 0,
    /** Optimistic edit version: every persisted modification increments this value. */
    val version: Long = 1,
    /** Incremented only when execution semantics change; display-only edits do not revoke calls. */
    val executionRevision: Long = 1,
    /** Server-owned provenance of a shared library projection; null means workspace-local. */
    val libraryPresetId: String? = null,
    val category: SpecialistCategory = SpecialistCategory.CUSTOM,
    // Missing capabilities identify pre-DB57 rows. Persist even the default in every snapshot.
    @EncodeDefault val capabilities: Set<SpecialistCapability> = emptySet(),
    val builtinKind: SpecialistBuiltinKind? = null,
    val legacyWorkspaceAccess: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val promptSections: List<PromptSection> = emptyList(),
    val cliEffort: String? = null,
    @Transient internal val extensions: JsonObject = JsonObject(emptyMap()),
    @Transient internal val generationExtensions: JsonObject = JsonObject(emptyMap()),
    @Transient internal val unrecognizedCapabilities: Set<String> = emptySet(),
    @Transient internal val unsupportedRecord: JsonObject? = null,
) {
    @Serializable
    data class PromptSection(
        val title: String, val content: String, val enabled: Boolean,
        @Transient internal val extensions: JsonObject = JsonObject(emptyMap()),
    )

    /** Unknown data follows the same record through edits, copies, projection and undo. */
    object Storage : KSerializer<WorkspaceSubagentPreset> {
        override val descriptor get() = generatedSerializer().descriptor

        override fun deserialize(decoder: Decoder): WorkspaceSubagentPreset {
            if (decoder !is JsonDecoder) return generatedSerializer().deserialize(decoder)
            val raw = decoder.decodeJsonElement().jsonObject
            val grants = raw["capabilities"] as? JsonArray
            val unrecognized = grants.orEmpty().filterIsInstance<JsonPrimitive>().filter { value ->
                value.isString && SpecialistCapability.entries.none { it.name == value.content }
            }
            val known = if (unrecognized.isEmpty()) raw else JsonObject(
                raw + ("capabilities" to JsonArray(grants.orEmpty() - unrecognized.toSet())),
            )
            val decoded = JsonInstant.decodeFromJsonElement(generatedSerializer(), known)
            val generation = raw["generationConfig"] as? JsonObject
            val sections = raw["promptSections"] as? JsonArray
            return decoded.copy(
                capabilities = decoded.capabilities - SpecialistPresets.fullWorkspace,
                legacyWorkspaceAccess = false,
                unrecognizedCapabilities = unrecognized.mapTo(linkedSetOf()) { it.content },
                extensions = JsonObject(raw.filterKeys { descriptor.getElementIndex(it) < 0 }),
                generationExtensions = JsonObject(generation.orEmpty().filterKeys {
                    SubagentPresetGenerationConfig.serializer().descriptor.getElementIndex(it) < 0
                }),
                promptSections = decoded.promptSections.mapIndexed { index, section ->
                    val item = sections?.getOrNull(index) as? JsonObject
                    section.copy(extensions = JsonObject(item.orEmpty() - setOf("title", "content", "enabled")))
                },
            )
        }

        override fun serialize(encoder: Encoder, value: WorkspaceSubagentPreset) {
            if (encoder !is JsonEncoder) return generatedSerializer().serialize(encoder, value)
            val record = encoder.json.encodeToJsonElement(generatedSerializer(), value.copy(
                capabilities = value.capabilities - SpecialistPresets.fullWorkspace,
                legacyWorkspaceAccess = false,
            )).jsonObject.toMutableMap()
            if (value.unrecognizedCapabilities.isNotEmpty()) {
                record["capabilities"] = JsonArray(
                    (record["capabilities"] as? JsonArray).orEmpty() + value.unrecognizedCapabilities.map(::JsonPrimitive),
                )
            }
            if (value.generationExtensions.isNotEmpty()) {
                record["generationConfig"] = JsonObject(value.generationExtensions + (record["generationConfig"] as? JsonObject).orEmpty())
            }
            val sections = record["promptSections"] as? JsonArray
            if (sections != null) record["promptSections"] = JsonArray(sections.mapIndexed { index, part ->
                JsonObject(value.promptSections[index].extensions + part.jsonObject)
            })
            encoder.encodeJsonElement(JsonObject(value.extensions + record))
        }
    }

    internal fun keepExtensions(old: WorkspaceSubagentPreset) = copy(
        extensions = JsonObject(old.extensions + extensions),
        generationExtensions = JsonObject(old.generationExtensions + generationExtensions),
        unrecognizedCapabilities = old.unrecognizedCapabilities + unrecognizedCapabilities,
        promptSections = promptSections.mapIndexed { index, section ->
            val previous = old.promptSections.singleOrNull { it.title == section.title }
                ?: old.promptSections.singleOrNull { it.content == section.content }
                ?: old.promptSections.getOrNull(index)?.takeIf {
                    it.title == section.title || old.promptSections.size == promptSections.size
                }
            if (previous == null) section else section.copy(extensions = JsonObject(previous.extensions + section.extensions))
        },
    )

    fun withSections(sections: List<PromptSection>) = copy(
        promptSections = sections,
        systemPrompt = sections.filter { it.enabled && it.content.isNotBlank() }.joinToString("\n\n") { it.content },
    )

    /** Preserve unedited blocks on either side, including paragraphs inside a single block. */
    fun withWholePrompt(text: String): WorkspaceSubagentPreset {
        if (text == systemPrompt) return this
        if (promptSections.isEmpty()) return copy(systemPrompt = text)
        val active = promptSections.indices.filter { promptSections[it].enabled && promptSections[it].content.isNotBlank() }
        if (active.isEmpty()) {
            val empty = promptSections.indexOfFirst { it.enabled }
            val sections = promptSections.toMutableList()
            if (empty < 0) sections.add(PromptSection("", text, true))
            else sections[empty] = sections[empty].copy(content = text)
            return withSections(sections)
        }
        var start = 0
        var end = active.lastIndex
        var remaining = text
        while (start < end) {
            val prefix = promptSections[active[start]].content + "\n\n"
            if (!remaining.startsWith(prefix)) break
            remaining = remaining.removePrefix(prefix)
            start++
        }
        while (start < end) {
            val suffix = "\n\n" + promptSections[active[end]].content
            if (!remaining.endsWith(suffix)) break
            remaining = remaining.removeSuffix(suffix)
            end--
        }
        val parts = remaining.split("\n\n", limit = end - start + 1)
        val next = promptSections.toMutableList()
        for (index in start..end) {
            val slot = active[index]
            next[slot] = next[slot].copy(content = parts.getOrNull(index - start).orEmpty())
        }
        val updated = withSections(next)
        if (updated.systemPrompt == text || text.isBlank()) return updated
        // Removing a separator can join blocks. Retain their names and all disabled content.
        for (slot in active) next[slot] = next[slot].copy(content = if (slot == active.first()) text else "")
        return withSections(next)
    }
}

class SubagentPresetConflictException(message: String = "Subagent preset was changed by another editor") :
    IllegalStateException(message)

/** Strict, bounded storage codec. Corruption must not be silently replaced with an empty catalog. */
object WorkspaceSubagentPresets {
    val newRoleSources = setOf(SpecialistCapability.MEMORY_READ, SpecialistCapability.MEMORY_WRITE, SpecialistCapability.WEB_AND_EXTERNAL)
    const val MAX_PRESETS = 16
    const val MAX_PROMPT_SECTIONS = 128
    const val MAX_NAME_CHARS = 48
    const val MAX_DESCRIPTION_CHARS = 240
    const val MAX_KEY_CHARS = 32
    const val DEFAULT_AGENT = "default"
    private val keyPattern = Regex("[a-z][a-z0-9_-]{0,31}")

    fun normalize(preset: WorkspaceSubagentPreset): WorkspaceSubagentPreset = preset.copy(
        key = preset.key.trim(),
        name = preset.name.trim(),
        description = preset.description.trim(),
        modelId = preset.modelId?.trim()?.takeIf(String::isNotEmpty),
        cliEffort = if (preset.modelSelection == SubagentPresetModelSelection.FIXED) {
            preset.cliEffort?.trim()?.takeIf(String::isNotEmpty)
        } else null,
        capabilities = preset.capabilities - SpecialistPresets.fullWorkspace,
        legacyWorkspaceAccess = false,
    )

    /** An independent copy cannot inherit a system route or a legacy permission grant. */
    fun independentCopy(preset: WorkspaceSubagentPreset): WorkspaceSubagentPreset = preset.copy(
        libraryPresetId = null,
        category = SpecialistCategory.CUSTOM,
        capabilities = (preset.capabilities - SpecialistPresets.fullWorkspace).let {
            if (preset.builtinKind == null) it else it - SpecialistCapability.BOARD
        },
        builtinKind = null,
        legacyWorkspaceAccess = false,
    )

    fun mergeLegacyEdit(current: WorkspaceSubagentPreset, edit: WorkspaceSubagentPreset) = edit.copy(
        cliEffort = edit.cliEffort ?: current.cliEffort?.takeIf { current.modelId == edit.modelId },
        libraryPresetId = current.libraryPresetId,
        category = current.category,
        capabilities = current.capabilities - SpecialistPresets.fullWorkspace,
        builtinKind = current.builtinKind,
        legacyWorkspaceAccess = false,
    ).keepExtensions(current)

    /** A patch containing only retired levels must not revoke independent permissions. */
    internal fun editedCapabilities(
        current: WorkspaceSubagentPreset, requested: Set<SpecialistCapability>?,
    ): Set<SpecialistCapability> {
        if (requested == null) return current.capabilities
        val active = requested - SpecialistPresets.fullWorkspace
        return if (requested.isNotEmpty() && active.isEmpty()) current.capabilities else active
    }

    fun validateEdit(current: WorkspaceSubagentPreset, next: WorkspaceSubagentPreset) {
        require(current.unsupportedRecord == null) { "This saved role cannot be edited by this version" }
        require(next.id == current.id && next.key == current.key && next.libraryPresetId == current.libraryPresetId) {
            "Preset identity is immutable"
        }
        require(next.builtinKind == current.builtinKind && (!next.legacyWorkspaceAccess || current.legacyWorkspaceAccess)) {
            "Specialist provenance is managed by the library"
        }
        if (current.builtinKind == SpecialistBuiltinKind.BOARD_MAINTAINER) {
            require(next.category == current.category && next.capabilities == current.capabilities &&
                next.generationConfig == current.generationConfig && next.acceptContext == current.acceptContext &&
                next.maxSteps == current.maxSteps && next.name == current.name && next.description == current.description) {
                "Only the model, prompt and enabled state of the built-in board maintainer can be changed"
            }
        }
        validate(next)
    }

    fun validPrompt(preset: WorkspaceSubagentPreset): Boolean {
        val sections = preset.promptSections
        if (preset.systemPrompt.isBlank() || preset.systemPrompt.length > SUBAGENT_MAX_FIELD_CHARS ||
            '\u0000' in preset.systemPrompt || sections.size > MAX_PROMPT_SECTIONS
        ) return false
        if (sections.isEmpty()) return true
        return sections.all { it.title.length <= MAX_NAME_CHARS && '\u0000' !in it.title && '\u0000' !in it.content } &&
            sections.sumOf { it.content.length } <= SUBAGENT_MAX_FIELD_CHARS &&
            preset.withSections(sections).systemPrompt == preset.systemPrompt
    }

    fun decodeSections(raw: kotlinx.serialization.json.JsonElement): List<WorkspaceSubagentPreset.PromptSection> {
        require(raw is JsonArray && raw.size <= MAX_PROMPT_SECTIONS) { "Invalid prompt sections" }
        return raw.map {
            require(it is JsonObject && it.keys.containsAll(setOf("title", "content", "enabled")) &&
                (it["title"] as? JsonPrimitive)?.isString == true && (it["content"] as? JsonPrimitive)?.isString == true &&
                it["enabled"].let { value -> value is JsonPrimitive && !value.isString && value.content in setOf("true", "false") }
            ) { "Invalid prompt section" }
            JsonInstant.decodeFromJsonElement<WorkspaceSubagentPreset.PromptSection>(it).copy(
                extensions = JsonObject(it - setOf("title", "content", "enabled")),
            )
        }
    }

    fun validate(preset: WorkspaceSubagentPreset) {
        require(preset.unsupportedRecord == null) { "This saved role requires a compatible editor" }
        require(runCatching { Uuid.parse(preset.id) }.isSuccess) { "Invalid subagent preset id" }
        preset.libraryPresetId?.let {
            require(runCatching { Uuid.parse(it) }.isSuccess) { "Invalid library preset reference" }
        }
        require(preset.key.matches(keyPattern) && preset.key != DEFAULT_AGENT) {
            "Preset key must be 1-$MAX_KEY_CHARS lowercase ASCII letters, digits, '_' or '-', start with a letter, and not be 'default'"
        }
        val grants = preset.capabilities
        if (preset.builtinKind == SpecialistBuiltinKind.BOARD_MAINTAINER) {
            require(preset.id == SpecialistPresets.boardMaintainerId && preset.key == "board_maintainer" &&
                preset.libraryPresetId == null && grants == setOf(SpecialistCapability.BOARD)) {
                "Only the built-in board maintainer can own the system board role"
            }
        }
        require(preset.name.isNotBlank() && preset.name.length <= MAX_NAME_CHARS) {
            "Preset name must contain 1-$MAX_NAME_CHARS characters"
        }
        require(preset.description.isNotBlank() && preset.description.length <= MAX_DESCRIPTION_CHARS) {
            "Preset description must contain 1-$MAX_DESCRIPTION_CHARS characters"
        }
        require(validPrompt(preset)) {
            "Preset system prompt must contain 1-$SUBAGENT_MAX_FIELD_CHARS characters"
        }
        require(preset.version in 1 until Long.MAX_VALUE && preset.executionRevision in 1 until Long.MAX_VALUE) {
            "Invalid subagent preset version"
        }
        require(listOf(preset.name, preset.description, preset.systemPrompt).none { '\u0000' in it }) {
            "Preset text must not contain NUL characters"
        }
        require(preset.maxSteps in 1..SUBAGENT_MAX_STEPS) { "Preset maxSteps must be between 1 and $SUBAGENT_MAX_STEPS" }
        require(preset.sortOrder >= 0) { "Preset sortOrder must not be negative" }
        when (preset.modelSelection) {
            SubagentPresetModelSelection.FIXED -> require(
                preset.modelId != null && runCatching { Uuid.parse(preset.modelId) }.isSuccess
            ) { "Fixed preset model must be a model UUID" }
            else -> require(preset.modelId == null) { "Only a fixed-model preset may set modelId" }
        }
        preset.generationConfig.temperature?.let {
            require(it.isFinite() && it in 0f..2f) { "Preset temperature must be between 0 and 2" }
        }
        preset.generationConfig.topP?.let {
            require(it.isFinite() && it > 0f && it <= 1f) { "Preset topP must be greater than 0 and at most 1" }
        }
        preset.generationConfig.maxTokens?.let {
            require(it > 0) { "Preset maxTokens must be a positive integer" }
        }
    }

    fun validateAll(presets: List<WorkspaceSubagentPreset>, maximum: Int = MAX_PRESETS) {
        require(presets.size <= maximum) { "At most $maximum subagent presets are allowed" }
        presets.forEach { preset ->
            if (preset.unsupportedRecord == null) validate(preset) else require(!preset.enabled) {
                "This saved role cannot run in this version"
            }
        }
        require(presets.map { it.id }.distinct().size == presets.size) { "Duplicate subagent preset id" }
        require(presets.map { it.key }.distinct().size == presets.size) { "Duplicate subagent preset key" }
        val links = presets.mapNotNull { it.libraryPresetId }
        require(links.distinct().size == links.size) { "Duplicate shared preset association" }
    }

    fun parse(json: String, maximum: Int = MAX_PRESETS): List<WorkspaceSubagentPreset> {
        val presets = try {
            val array = JsonInstant.parseToJsonElement(json) as? JsonArray
                ?: throw IllegalArgumentException("subagent_presets must be an array")
            require(array.size <= maximum) { "Too many subagent presets" }
            array.map { element ->
                val obj = element as? JsonObject ?: throw IllegalArgumentException("Preset must be an object")
                try {
                    decodeRecord(obj)
                } catch (error: IllegalArgumentException) {
                    // A later format or a bad value must not erase a whole library when a sibling is saved.
                    // Without a stable identity we cannot safely distinguish this row from another role.
                    fun string(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    val id = string("id")?.takeIf { Uuid.parseOrNull(it) != null } ?: throw error
                    val key = string("key")?.takeIf { keyPattern.matches(it) && it != DEFAULT_AGENT } ?: throw error
                    val link = string("libraryPresetId")
                    if (obj["libraryPresetId"]?.let { it != JsonNull } == true && (link == null || Uuid.parseOrNull(link) == null)) throw error
                    WorkspaceSubagentPreset(
                        id = id, key = key, name = string("name") ?: key, description = string("description").orEmpty(),
                        systemPrompt = string("systemPrompt").orEmpty(), libraryPresetId = link, enabled = false,
                        sortOrder = (obj["sortOrder"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
                        version = (obj["version"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 1,
                        unsupportedRecord = obj,
                    )
                }
            }
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("subagent_presets must be a valid preset array")
        }
        validateAll(presets, maximum)
        return presets
    }

    private fun decodeRecord(obj: JsonObject): WorkspaceSubagentPreset {
        // A constructor-generated UUID must never repair a missing stored identity: otherwise
        // reading the same corrupt row twice would produce different signed implementations.
        listOf("id", "key", "name", "description", "systemPrompt").forEach { field ->
            require((obj[field] as? JsonPrimitive)?.isString == true) { "Preset $field must be a string" }
        }
        obj["libraryPresetId"]?.takeUnless { it == JsonNull }?.let { raw ->
            require((raw as? JsonPrimitive)?.isString == true) { "libraryPresetId must be a string or null" }
        }
        listOf("enabled", "acceptContext", "legacyWorkspaceAccess").forEach { field ->
            obj[field]?.let { raw ->
                val primitive = raw as? JsonPrimitive
                require(primitive != null && !primitive.isString && primitive.content in setOf("true", "false")) {
                    "Preset $field must be a boolean"
                }
            }
        }
        listOf("version", "executionRevision", "maxSteps", "sortOrder").forEach { field ->
            obj[field]?.let { raw ->
                val primitive = raw as? JsonPrimitive
                require(primitive != null && !primitive.isString && primitive.content.toLongOrNull() != null) {
                    "Preset $field must be an integer"
                }
            }
        }
        obj["generationConfig"]?.let { raw ->
            val config = raw as? JsonObject
                ?: throw IllegalArgumentException("Preset generationConfig must be an object")

            listOf("temperature", "topP", "maxTokens").forEach { field ->
                config[field]?.takeUnless { it == JsonNull }?.let { value ->
                    val primitive = value as? JsonPrimitive
                    require(primitive != null && !primitive.isString && primitive.content.toFloatOrNull() != null) {
                        "Preset generationConfig.$field must be a number or null"
                    }
                    if (field == "maxTokens") require(primitive.content.toIntOrNull() != null) {
                        "Preset maxTokens must be an integer or null"
                    }
                }
            }
        }
        obj["promptSections"]?.let(::decodeSections)
        val rawCapabilities = obj["capabilities"]
        if (rawCapabilities != null) {
            require(rawCapabilities is JsonArray && rawCapabilities.all { it is JsonPrimitive && it.isString } &&
                rawCapabilities.distinct().size == rawCapabilities.size) { "Invalid specialist capabilities" }
        } else {
            require("category" !in obj && "builtinKind" !in obj && "legacyWorkspaceAccess" !in obj) {
                "Missing specialist capabilities"
            }
        }
        val preset = JsonInstant.decodeFromJsonElement<WorkspaceSubagentPreset>(obj)
        return (if (rawCapabilities == null) SpecialistPresets.migrateLegacy(preset) else preset).also(::validate)
    }

    fun tryParse(json: String): List<WorkspaceSubagentPreset>? = runCatching { parse(json) }.getOrNull()
        ?.takeIf { presets -> presets.none { it.builtinKind != null } }

    /** Only persisted library records and host-owned recycle images use the legacy migration. */
    internal fun parseSnapshot(json: String): WorkspaceSubagentPreset {
        return decodeRecord(JsonInstant.parseToJsonElement(json).jsonObject)
    }

    fun encode(presets: List<WorkspaceSubagentPreset>, maximum: Int = MAX_PRESETS): String {
        validateAll(presets, maximum)
        return JsonArray(presets.map { preset ->
            preset.unsupportedRecord ?: JsonInstant.encodeToJsonElement(WorkspaceSubagentPreset.serializer(), preset)
        }).toString()
    }

    fun sameExecution(a: WorkspaceSubagentPreset, b: WorkspaceSubagentPreset): Boolean =
        a.id == b.id && a.libraryPresetId == b.libraryPresetId && a.key == b.key &&
            a.systemPrompt == b.systemPrompt && a.enabled == b.enabled &&
            a.modelSelection == b.modelSelection && a.modelId == b.modelId &&
            a.generationConfig == b.generationConfig && a.acceptContext == b.acceptContext && a.maxSteps == b.maxSteps &&
            a.capabilities == b.capabilities && a.builtinKind == b.builtinKind &&
            a.legacyWorkspaceAccess == b.legacyWorkspaceAccess

    /** Used in the already-signed implementation identity; never sent as a model argument. */
    fun executionFingerprint(presets: List<WorkspaceSubagentPreset>?): String {
        if (presets == null) return "invalid"
        val executionOnly = presets.sortedBy { it.id }.map {
            it.copy(name = "", description = "", promptSections = emptyList(), sortOrder = 0, version = 1, category = SpecialistCategory.CUSTOM,
                capabilities = it.capabilities.sorted().toSet())
        }
        return sha256(JsonInstant.encodeToString(executionOnly))
    }

    /** Empty legacy workspaces keep their original implementation identity. */
    fun implementationId(json: String, workspaceModelId: String?, workspaceAllowContext: Boolean): String {
        val presets = tryParse(json)
        if (presets != null && presets.isEmpty()) return BuiltinToolIds.SUBAGENT
        return "subagent.presets.v1:" + sha256(
            executionFingerprint(presets) + "\n" + workspaceModelId.orEmpty() + "\n" + workspaceAllowContext
        )
    }

    /** Disabling/removing a role or reducing its access revokes the subagent resource family. */
    fun requiresRevocation(before: List<WorkspaceSubagentPreset>?, after: List<WorkspaceSubagentPreset>): Boolean {
        if (before == null) return true
        val byId = after.associateBy { it.id }
        return before.any { old ->
            val next = byId[old.id]
            old.enabled && (next == null || !next.enabled || (old.acceptContext && !next.acceptContext) ||
                !next.capabilities.containsAll(old.capabilities) || (old.legacyWorkspaceAccess && !next.legacyWorkspaceAccess) ||
                old.builtinKind != next.builtinKind)
        }
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/** Fixed references never fall back to another model, including when their provider is disabled. */
fun resolveSubagentPresetModel(
    settings: Settings,
    parentModel: Model,
    workspaceModelId: String?,
    preset: WorkspaceSubagentPreset,
    requiresTools: Boolean = true,
): Model? {
    val reference = when (preset.modelSelection) {
        SubagentPresetModelSelection.WORKSPACE_DEFAULT -> workspaceModelId
        SubagentPresetModelSelection.PARENT -> null
        SubagentPresetModelSelection.FIXED -> preset.modelId
    }
    val model = resolveSubagentModel(settings, parentModel, reference, requiresTools) ?: return null
    return model.takeIf {
        settings.providers.any { provider -> provider.enabled && provider.models.any { listed -> listed.id == it.id } } &&
            it.findProvider(settings.providers)?.enabled == true
    }
}

/** Built-in role templates are copied explicitly; migrations never auto-enable them. */
fun workspaceSubagentPresetTemplates(): List<WorkspaceSubagentPreset> = listOf(
    WorkspaceSubagentPreset(
        key = "explorer", name = "Explorer",
        category = SpecialistCategory.ENGINEERING_RESEARCH,
        description = "Locate implementations and trace call chains; return relevant files and concrete evidence.",
        systemPrompt = """
            You are a repository exploration subagent. Investigate only the delegated scope.
            Read the relevant implementations and callers before drawing conclusions. Do not modify files.
            Return a concise architecture summary, exact file locations, evidence, and remaining uncertainties.
            Do not claim that builds or tests passed unless you actually ran them.
        """.trimIndent(),
    ),
    WorkspaceSubagentPreset(
        key = "developer", name = "Developer",
        category = SpecialistCategory.ENGINEERING_RESEARCH,
        capabilities = emptySet(),
        description = "Implement a clearly scoped change and report the modifications and verification results.",
        systemPrompt = """
            You are an implementation subagent. Implement the delegated task while preserving unrelated changes.
            Inspect existing conventions first, keep changes focused, and add appropriate regression tests.
            Never reset, stash, or discard existing work. Do not expand the task without justification.
            Report changed files, tests actually run, failures or environment blockers, and remaining risks.
        """.trimIndent(),
    ),
    WorkspaceSubagentPreset(
        key = "reviewer", name = "Reviewer",
        category = SpecialistCategory.ENGINEERING_RESEARCH,
        description = "Review correctness, concurrency, and security; provide reproducible evidence and fixes.",
        systemPrompt = """
            You are a code review subagent. Review only the delegated scope and do not modify files.
            Inspect implementations and callers. Focus on correctness, state consistency, concurrency,
            authorization boundaries, and compatibility. Do not present speculation as a confirmed defect.
            For each finding give severity, file location, triggering conditions, impact, and a fix suggestion.
            Finish with confirmed findings, unverified risks, and the reviewed scope. If no reliable issue
            was found, say so rather than inventing findings. Never fabricate test results.
        """.trimIndent(),
    ),
    WorkspaceSubagentPreset(
        key = "tester", name = "Tester",
        category = SpecialistCategory.ENGINEERING_RESEARCH,
        capabilities = emptySet(),
        description = "Design and add regression tests; distinguish verified results from environment blockers.",
        systemPrompt = """
            You are a regression testing subagent. Inspect the delegated behavior and existing test conventions.
            Add focused tests for the expected behavior, edge cases, failure paths, and compatibility.
            Prefer deterministic offline tests. Do not call real external APIs unless explicitly authorized.
            Report files changed, exact test commands and outcomes, untested scenarios, and environment blockers.
        """.trimIndent(),
    ),
)
