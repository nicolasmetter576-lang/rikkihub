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

/**
 * Portable recipe schema. Deliberately excludes local IDs, source style IDs/origins,
 * follow flags, template IDs, model/provider selections, and connection info.
 */
@Serializable
internal data class DistillRecipeFile(
    val format: String,
    val version: Int,
    val name: String,
    val items: List<Item>,
    val targets: List<Target>,
    val weightMode: DistillFurnaceWeightMode = DistillFurnaceWeightMode.PER_BLOCK,
    val method: DistillFurnaceMethod = DistillFurnaceMethod.TOGETHER,
    val requirement: String = "",
    val outputFormat: DistillOutputFormat = DistillOutputFormat(),
    val outputLocks: List<OutputLock> = emptyList(),
) {
    @Serializable
    data class Target(
        val id: String,
        val title: String,
        val key: String? = null,
        val enabled: Boolean? = null,
        val formatOverride: DistillBlockFormatOverride? = null,
    )

    @Serializable
    data class Item(
        val kind: DistillFurnaceItemKind,
        val title: String = "",
        val parts: List<Part>,
        val requirement: String = "",
        val overallWeight: Int = 1,
        val blockWeights: Map<String, Int> = emptyMap(),
    )

    @Serializable
    data class Part(
        val text: String,
        val title: String = "",
        val key: String? = null,
        val target: String? = null,
        val lockWhole: Boolean = false,
        val locks: List<DistillTextRange> = emptyList(),
    )

    @Serializable
    data class OutputLock(
        val target: String,
        val text: String,
    )
}

@Serializable
internal data class DistillRecipeExport(
    val fileName: String,
    val document: DistillRecipeFile,
    val notices: List<DistillFurnaceNotice>,
) {
    fun contents(): String = DistillRecipeFiles.encode(document)
}

private val recipeFileJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    coerceInputValues = true
}

internal class DistillRecipeFiles(private val furnace: DistillFurnaceService) {
    class NewerVersion : IllegalArgumentException()
    class WrongFileType(val detectedFormat: String) : IllegalArgumentException(detectedFormat)

    /** Resolves follow items into fixed text and rewrites target IDs to portable `t1`, `t2`, ... */
    suspend fun export(recipeId: String): DistillRecipeExport = withContext(Dispatchers.IO) {
        val id = recipeId.trim()
        require(id.isNotEmpty())
        val detail = furnace.getRecipe(id)
        val resolved = furnace.resolve(detail.recipe)
        val recipe = resolved.recipe

        val targetIdMap = LinkedHashMap<String, String>(recipe.targets.size)
        val portableTargets = recipe.targets.mapIndexed { index, target ->
            val portableId = "t${index + 1}"
            targetIdMap[target.id] = portableId
            DistillRecipeFile.Target(
                id = portableId,
                title = target.title,
                key = target.key?.takeIf(DistillBlockKey::isBuiltIn),
                enabled = target.enabled,
                formatOverride = target.formatOverride?.takeUnless { it.isEmpty },
            )
        }

        val portableItems = recipe.items.map { item ->
            val portableWeights = LinkedHashMap<String, Int>()
            for ((k, v) in item.blockWeights) {
                val mappedKey = if (k.isEmpty()) "" else targetIdMap[k] ?: continue
                portableWeights[mappedKey] = v.coerceIn(1, 100)
            }
            DistillRecipeFile.Item(
                kind = item.kind,
                title = item.title,
                parts = item.parts.map { part ->
                    val mappedTarget = part.targetId?.let { targetIdMap[it] }
                    val portableLocks = normalizeLocksForExport(part.text, part.locks)
                    DistillRecipeFile.Part(
                        text = part.text,
                        title = part.title,
                        key = part.key?.takeIf(DistillBlockKey::isBuiltIn),
                        target = mappedTarget,
                        lockWhole = part.lockWhole,
                        locks = portableLocks,
                    )
                },
                requirement = item.requirement,
                overallWeight = item.overallWeight.coerceIn(1, 100),
                blockWeights = portableWeights,
            )
        }

        val portableOutputLocks = recipe.outputLocks.mapNotNull { lock ->
            val mappedTarget = targetIdMap[lock.targetId] ?: return@mapNotNull null
            DistillRecipeFile.OutputLock(target = mappedTarget, text = lock.text)
        }

        val baseTitle = detail.name.ifBlank { "recipe" }
        val fileName = DistillMarkdownService.buildExportFileName(baseTitle, DistillMarkdownScope.ALL)
            .removeSuffix(".md") + FILE_EXTENSION

        DistillRecipeExport(
            fileName = fileName,
            document = DistillRecipeFile(
                format = FORMAT,
                version = VERSION,
                name = detail.name,
                items = portableItems,
                targets = portableTargets,
                weightMode = recipe.weightMode,
                method = recipe.method,
                requirement = recipe.requirement,
                outputFormat = recipe.outputFormat,
                outputLocks = portableOutputLocks,
            ),
            notices = resolved.notices,
        )
    }

    /** Always imports as a brand-new fixed recipe with freshly generated IDs. */
    suspend fun importFile(operationId: String, document: DistillRecipeFile): DistillRecipeDetail =
        withContext(Dispatchers.IO) {
            val opId = operationId.trim()
            require(opId.isNotEmpty())
            val validated = validateAndNormalize(document)

            val newTargetIds = LinkedHashMap<String, String>(validated.targets.size)
            val targets = validated.targets.map { target ->
                val freshId = Uuid.random().toString()
                newTargetIds[target.id] = freshId
                DistillFurnaceTarget(
                    id = freshId,
                    key = target.key,
                    title = target.title,
                    enabled = target.enabled,
                    formatOverride = target.formatOverride,
                )
            }

            val items = validated.items.map { item ->
                val mappedWeights = LinkedHashMap<String, Int>(item.blockWeights.size)
                for ((k, v) in item.blockWeights) {
                    val freshKey = if (k.isEmpty()) "" else newTargetIds.getValue(k)
                    mappedWeights[freshKey] = v
                }
                DistillFurnaceItem(
                    id = Uuid.random().toString(),
                    kind = item.kind,
                    title = item.title,
                    parts = item.parts.map { part ->
                        DistillFurnacePart(
                            id = Uuid.random().toString(),
                            sourceBlockId = null,
                            key = part.key,
                            title = part.title,
                            text = part.text,
                            targetId = part.target?.let { newTargetIds.getValue(it) },
                            lockWhole = part.lockWhole,
                            locks = part.locks.map { range ->
                                DistillFurnaceLock(
                                    id = Uuid.random().toString(),
                                    start = range.start,
                                    end = range.end,
                                    text = part.text.substring(range.start, range.end),
                                )
                            },
                        )
                    },
                    origin = null,
                    follow = false,
                    requirement = item.requirement,
                    overallWeight = item.overallWeight,
                    blockWeights = mappedWeights,
                )
            }

            val outputLocks = validated.outputLocks.map { lock ->
                DistillFurnaceOutputLock(
                    id = Uuid.random().toString(),
                    targetId = newTargetIds.getValue(lock.target),
                    runId = null,
                    text = lock.text,
                )
            }

            val recipe = DistillFurnaceRecipe(
                items = items,
                targets = targets,
                weightMode = validated.weightMode,
                method = validated.method,
                requirement = validated.requirement,
                templateId = null,
                outputFormat = validated.outputFormat,
                model = null,
                outputLocks = outputLocks,
            )
            furnace.importRecipe(name = validated.name, recipe = recipe, operationId = opId)
        }

    companion object {
        const val MAX_FILE_BYTES = 20 * 1024 * 1024
        internal const val FORMAT = "rikkihub.recipe"
        private const val VERSION = 1
        const val FILE_EXTENSION = ".rikkirecipe.json"

        private val VALID_KINDS = setOf("style", "block", "excerpt", "text")
        private val VALID_WEIGHT_MODES = setOf("per_block", "overall")
        private val VALID_METHODS = setOf("together", "separate")

        fun preview(text: String): DistillRecipeFile {
            require(
                text.length <= MAX_FILE_BYTES &&
                    text.toByteArray(Charsets.UTF_8).size <= MAX_FILE_BYTES,
            )
            val raw = text.removePrefix("\uFEFF")
            require(raw.isNotBlank() && '\u0000' !in raw)

            val tree = try {
                recipeFileJson.parseToJsonElement(raw).jsonObject
            } catch (err: IllegalArgumentException) {
                if (raw.contains(DistillStyleFiles.FOOTER_MARKER)) {
                    throw WrongFileType(DistillStyleFiles.FORMAT)
                }
                throw err
            }

            val formatEl = tree["format"] as? JsonPrimitive
            require(formatEl?.isString == true)
            when (formatEl.content) {
                DistillStyleFiles.FORMAT,
                DistillTemplateFiles.FORMAT,
                -> throw WrongFileType(formatEl.content)
            }
            require(formatEl.content == FORMAT)

            val versionEl = tree["version"] as? JsonPrimitive
            require(versionEl != null && !versionEl.isString)
            val version = requireNotNull(versionEl.content.toLongOrNull())
            if (version > VERSION) throw NewerVersion()
            require(version == VERSION.toLong())

            val nameEl = tree["name"] as? JsonPrimitive
            require(nameEl?.isString == true)
            val itemsEl = tree["items"] as? JsonArray
            require(itemsEl != null)
            val targetsEl = tree["targets"] as? JsonArray
            require(targetsEl != null)

            val weightModeEl = tree["weightMode"]
            if (weightModeEl != null && weightModeEl !is JsonNull) {
                require(weightModeEl is JsonPrimitive && weightModeEl.isString && weightModeEl.content in VALID_WEIGHT_MODES)
            }
            val methodEl = tree["method"]
            if (methodEl != null && methodEl !is JsonNull) {
                require(methodEl is JsonPrimitive && methodEl.isString && methodEl.content in VALID_METHODS)
            }
            val outputFormatEl = tree["outputFormat"]
            if (outputFormatEl != null && outputFormatEl !is JsonNull) {
                require(outputFormatEl is JsonObject)
            }
            val outputLocksEl = tree["outputLocks"]
            if (outputLocksEl != null && outputLocksEl !is JsonNull) {
                require(outputLocksEl is JsonArray)
            }

            for (targetEl in targetsEl) {
                val obj = targetEl as? JsonObject ?: throw IllegalArgumentException("Target must be an object")
                val idEl = obj["id"] as? JsonPrimitive
                val titleEl = obj["title"] as? JsonPrimitive
                require(idEl?.isString == true && titleEl?.isString == true)
            }
            for (itemEl in itemsEl) {
                val obj = itemEl as? JsonObject ?: throw IllegalArgumentException("Item must be an object")
                val kindEl = obj["kind"] as? JsonPrimitive
                require(kindEl?.isString == true && kindEl.content in VALID_KINDS)
                val partsEl = obj["parts"] as? JsonArray ?: throw IllegalArgumentException("Item parts must be an array")
                for (partEl in partsEl) {
                    val partObj = partEl as? JsonObject ?: throw IllegalArgumentException("Part must be an object")
                    val textEl = partObj["text"] as? JsonPrimitive
                    require(textEl?.isString == true)
                }
            }

            val decoded = recipeFileJson.decodeFromJsonElement(DistillRecipeFile.serializer(), tree)
            return validateAndNormalize(decoded)
        }

        fun encode(document: DistillRecipeFile): String {
            val sanitized = sanitizeForEncode(document)
            val validated = validateAndNormalize(sanitized)
            return recipeFileJson.encodeToString(validated)
        }

        private fun normalizeLocksForExport(text: String, locks: List<DistillFurnaceLock>): List<DistillTextRange> {
            if (locks.isEmpty() || text.isEmpty()) return emptyList()
            val raw = locks.mapNotNull { lock ->
                val s = DistillEditing.snapSurrogateOffset(text, lock.start.coerceIn(0, text.length), biasForward = false)
                val e = DistillEditing.snapSurrogateOffset(text, lock.end.coerceIn(s, text.length), biasForward = true)
                if (e > s) DistillTextRange(s, e) else null
            }.sortedWith(compareBy({ it.start }, { it.end }))
            return mergeRanges(raw)
        }

        private fun sanitizeForEncode(document: DistillRecipeFile): DistillRecipeFile = document.copy(
            format = FORMAT,
            version = VERSION,
            items = document.items.map { item ->
                item.copy(
                    overallWeight = item.overallWeight.coerceIn(1, 100),
                    parts = item.parts.map { part ->
                        val validLocks = part.locks.mapNotNull { r ->
                            val s = DistillEditing.snapSurrogateOffset(part.text, r.start.coerceIn(0, part.text.length), biasForward = false)
                            val e = DistillEditing.snapSurrogateOffset(part.text, r.end.coerceIn(s, part.text.length), biasForward = true)
                            if (e > s) DistillTextRange(s, e) else null
                        }.sortedWith(compareBy({ it.start }, { it.end }))
                        part.copy(locks = mergeRanges(validLocks))
                    },
                )
            },
        )

        private fun mergeRanges(sorted: List<DistillTextRange>): List<DistillTextRange> {
            if (sorted.size <= 1) return sorted
            val merged = ArrayList<DistillTextRange>(sorted.size)
            for (r in sorted) {
                val prev = merged.lastOrNull()
                if (prev != null && r.start <= prev.end) {
                    merged[merged.lastIndex] = DistillTextRange(prev.start, maxOf(prev.end, r.end))
                } else {
                    merged.add(r)
                }
            }
            return merged
        }

        private fun validateAndNormalize(file: DistillRecipeFile): DistillRecipeFile {
            require(file.format == FORMAT)
            if (file.version > VERSION) throw NewerVersion()
            require(file.version == VERSION)

            val targetIds = HashSet<String>(file.targets.size)
            val normalizedTargets = file.targets.map { target ->
                require(target.id.isNotBlank())
                require(targetIds.add(target.id))
                target.copy(
                    key = target.key?.takeIf(DistillBlockKey::isBuiltIn),
                    formatOverride = target.formatOverride?.takeUnless { it.isEmpty },
                )
            }

            val normalizedItems = file.items.map { item ->
                require(item.parts.isNotEmpty())
                require(item.overallWeight in 1..100)
                for ((weightTarget, weight) in item.blockWeights) {
                    require(weightTarget.isEmpty() || weightTarget in targetIds)
                    require(weight in 1..100)
                }
                item.copy(
                    parts = item.parts.map { part ->
                        if (part.target != null) {
                            require(part.target in targetIds)
                        }
                        for (lock in part.locks) {
                            require(lock.start >= 0 && lock.end > lock.start && lock.end <= part.text.length)
                            require(
                                DistillEditing.snapSurrogateOffset(part.text, lock.start, biasForward = false) == lock.start &&
                                    DistillEditing.snapSurrogateOffset(part.text, lock.end, biasForward = true) == lock.end,
                            )
                        }
                        part.copy(key = part.key?.takeIf(DistillBlockKey::isBuiltIn))
                    },
                )
            }

            for (outputLock in file.outputLocks) {
                require(outputLock.target in targetIds)
            }

            return file.copy(
                targets = normalizedTargets,
                items = normalizedItems,
            )
        }
    }
}
