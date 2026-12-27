package me.rerere.rikkihub.data.distill

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.uuid.Uuid

/** Portable template schema with no local IDs, revisions, timestamps, models, styles, or materials. */
@Serializable
internal data class DistillTemplateFile(
    val format: String,
    val version: Int,
    val name: String,
    val tier: DistillTier,
    val generalPrompt: String,
    val blocks: List<Block>,
    val outputFormat: DistillOutputFormat = DistillOutputFormat(),
) {
    @Serializable
    data class Block(
        val title: String,
        val key: String? = null,
        val mappedKey: String? = null,
        val prompt: String,
        val enabled: Boolean = true,
        val tierOverride: DistillTier? = null,
        val tierPrompts: Map<DistillTier, String> = emptyMap(),
        val formatOverride: DistillBlockFormatOverride? = null,
    )
}

@Serializable
internal data class DistillTemplateFilePreview(
    val document: DistillTemplateFile,
)

@Serializable
internal data class DistillTemplateExport(
    val fileName: String,
    val document: DistillTemplateFile,
) {
    fun contents(): String = templateFileJson.encodeToString(document)
}

@Serializable
internal data class DistillTemplateImport(
    val operationId: String,
    val document: DistillTemplateFile,
)

private val templateFileJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    coerceInputValues = true
}

internal class DistillTemplateFiles(
    private val repository: DistillRepository,
    private val templateLoader: DistillTemplateLoader,
) {
    class NewerVersion : IllegalArgumentException()
    class WrongFileType(val detectedFormat: String) : IllegalArgumentException()
    class NotFound : IllegalStateException()

    suspend fun export(templateId: String): DistillTemplateExport = withContext(Dispatchers.IO) {
        val id = templateId.trim()
        require(id.isNotEmpty())
        val template = templateLoader.loadBuiltIns().findById(id)
            ?: repository.getUserTemplate(id)
            ?: throw NotFound()
        exportTemplate(template)
    }

    suspend fun apply(request: DistillTemplateImport): DistillTemplate = withContext(Dispatchers.IO) {
        require(request.operationId.isNotBlank())
        val normalized = validateAndNormalize(request.document)
        val newTemplate = DistillTemplate(
            id = Uuid.random().toString(),
            name = normalized.name,
            tier = normalized.tier,
            builtIn = false,
            baseBuiltInId = DistillTemplate.builtInIdFor(normalized.tier),
            generalPrompt = normalized.generalPrompt,
            blocks = normalized.blocks.map { block ->
                DistillTemplateBlock(
                    id = Uuid.random().toString(),
                    key = block.key,
                    mappedKey = block.mappedKey,
                    title = block.title,
                    prompt = block.prompt,
                    enabled = block.enabled,
                    tierOverride = block.tierOverride,
                    tierPrompts = block.tierPrompts,
                    formatOverride = block.formatOverride,
                )
            },
            outputFormat = normalized.outputFormat,
            revision = 1L,
        )
        when (
            val result = repository.saveUserTemplate(
                DistillTemplateSaveRequest(
                    operationId = "template_import:${request.operationId}",
                    template = newTemplate,
                    baseRevision = null,
                ),
            )
        ) {
            is DistillTemplateSaveResult.Saved -> result.template
            is DistillTemplateSaveResult.Conflict,
            is DistillTemplateSaveResult.BuiltInReadOnly -> error("Unexpected template import result: $result")
        }
    }

    companion object {
        internal const val FORMAT = "rikkihub.distill-template"
        private const val VERSION = 1
        const val FILE_EXTENSION = ".rikkitemplate.json"
        private val VALID_TIERS = setOf("brief", "detailed", "professional")

        fun exportTemplate(template: DistillTemplate): DistillTemplateExport {
            val baseTitle = template.name.ifBlank { "template" }
            val fileName = DistillMarkdownService.buildExportFileName(baseTitle, DistillMarkdownScope.ALL)
                .removeSuffix(".md") + FILE_EXTENSION
            return DistillTemplateExport(
                fileName = fileName,
                document = DistillTemplateFile(
                    format = FORMAT,
                    version = VERSION,
                    name = template.name,
                    tier = template.tier,
                    generalPrompt = template.generalPrompt,
                    blocks = template.blocks.map { block ->
                        DistillTemplateFile.Block(
                            title = block.title,
                            key = block.key?.takeIf(DistillBlockKey::isBuiltIn),
                            mappedKey = block.mappedKey?.takeIf(DistillBlockKey::isBuiltIn),
                            prompt = block.prompt,
                            enabled = block.enabled,
                            tierOverride = block.tierOverride,
                            tierPrompts = block.tierPrompts,
                            formatOverride = block.formatOverride?.takeUnless { it.isEmpty },
                        )
                    },
                    outputFormat = template.outputFormat,
                ),
            )
        }

        fun preview(text: String): DistillTemplateFilePreview {
            require(
                text.length <= DistillStyleFiles.MAX_FILE_BYTES &&
                    text.toByteArray(Charsets.UTF_8).size <= DistillStyleFiles.MAX_FILE_BYTES,
            )
            val raw = text.removePrefix("\uFEFF")
            require(raw.isNotBlank() && '\u0000' !in raw)
            val tree = try {
                templateFileJson.parseToJsonElement(raw).jsonObject
            } catch (err: IllegalArgumentException) {
                if (raw.contains(DistillStyleFiles.FOOTER_MARKER)) {
                    throw WrongFileType(DistillStyleFiles.FORMAT)
                }
                throw err
            }
            val formatEl = tree["format"] as? JsonPrimitive
            require(formatEl?.isString == true)
            if (formatEl.content == DistillStyleFiles.FORMAT) {
                throw WrongFileType(formatEl.content)
            }
            require(formatEl.content == FORMAT)
            val versionEl = tree["version"] as? JsonPrimitive
            require(versionEl != null && !versionEl.isString)
            val version = requireNotNull(versionEl.content.toLongOrNull())
            if (version > VERSION) throw NewerVersion()
            require(version == VERSION.toLong())
            val nameEl = tree["name"] as? JsonPrimitive
            require(nameEl?.isString == true && nameEl.content.isNotBlank())
            val tierEl = tree["tier"] as? JsonPrimitive
            require(tierEl?.isString == true && tierEl.content in VALID_TIERS)
            val generalPromptEl = tree["generalPrompt"] as? JsonPrimitive
            require(generalPromptEl?.isString == true)
            val blocksEl = tree["blocks"] as? JsonArray
            require(blocksEl != null && blocksEl.isNotEmpty())
            for (element in blocksEl) {
                val obj = element as? JsonObject ?: throw IllegalArgumentException("Block must be an object")
                val titleEl = obj["title"] as? JsonPrimitive
                val promptEl = obj["prompt"] as? JsonPrimitive
                require(titleEl?.isString == true && promptEl?.isString == true)
                val tierOverrideEl = obj["tierOverride"]
                if (tierOverrideEl != null && tierOverrideEl !is JsonNull) {
                    require(tierOverrideEl is JsonPrimitive && tierOverrideEl.isString && tierOverrideEl.content in VALID_TIERS)
                }
                val tierPromptsEl = obj["tierPrompts"]
                if (tierPromptsEl != null && tierPromptsEl !is JsonNull) {
                    val mapObj = tierPromptsEl as? JsonObject ?: throw IllegalArgumentException("tierPrompts must be an object")
                    for ((k, v) in mapObj) {
                        require(k in VALID_TIERS && v is JsonPrimitive && v.isString)
                    }
                }
            }
            val outputFormatEl = tree["outputFormat"]
            if (outputFormatEl != null && outputFormatEl !is JsonNull) {
                require(outputFormatEl is JsonObject)
            }
            val decoded = templateFileJson.decodeFromJsonElement(DistillTemplateFile.serializer(), tree)
            return DistillTemplateFilePreview(document = validateAndNormalize(decoded))
        }

        private fun validateAndNormalize(file: DistillTemplateFile): DistillTemplateFile {
            if (file.format == DistillStyleFiles.FORMAT) throw WrongFileType(file.format)
            require(file.format == FORMAT)
            if (file.version > VERSION) throw NewerVersion()
            require(file.version == VERSION)
            require(file.name.isNotBlank())
            require(file.blocks.isNotEmpty())
            return file.copy(
                blocks = file.blocks.map { block ->
                    block.copy(
                        key = block.key?.takeIf(DistillBlockKey::isBuiltIn),
                        mappedKey = block.mappedKey?.takeIf(DistillBlockKey::isBuiltIn),
                        formatOverride = block.formatOverride?.takeUnless { it.isEmpty },
                    )
                },
            )
        }
    }
}
