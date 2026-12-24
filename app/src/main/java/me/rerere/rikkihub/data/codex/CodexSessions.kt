package me.rerere.rikkihub.data.codex

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.CodexReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.mergeCustomBody
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.transformers.OcrRecovery
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

@Entity(tableName = "codex_dialog")
data class CodexDialogEntity(@PrimaryKey val conversation: String, val data: String)

@Dao
interface CodexDialogDao {
    @Query("SELECT data FROM codex_dialog WHERE conversation=:id")
    suspend fun get(id: String): String?

    @Query("SELECT data FROM codex_dialog WHERE conversation=:id")
    fun observe(id: String): Flow<String?>

    @Query("SELECT * FROM codex_dialog")
    suspend fun all(): List<CodexDialogEntity>

    @Upsert
    suspend fun save(rows: List<CodexDialogEntity>)

    @Query("DELETE FROM codex_dialog WHERE conversation=:id")
    suspend fun remove(id: String)
}

@Serializable
enum class CodexImagePolicy {
    @SerialName("off") OFF,
    @SerialName("model") MODEL,
    @SerialName("prefer") PREFER,
}

@Serializable
data class CodexDialog(
    val account: String? = null,
    val fast: Set<String> = emptySet(),
    val search: String? = null,
    val turn: CodexTurn? = null,
    val conflict: String? = null,
    val normalOnce: Boolean = false,
    val trial: String? = null,
    val approvedTrial: String? = null,
    val imageGeneration: Map<String, Boolean> = emptyMap(),
    val approvedImageTrial: String? = null,
) {
    fun inherited() = CodexDialog(account, fast, search, imageGeneration = imageGeneration)

    fun effectiveImagePolicy(model: Model): CodexImagePolicy = when (imageGeneration[model.id.toString()]) {
        false -> CodexImagePolicy.OFF
        true -> CodexImagePolicy.PREFER
        null -> if (BuiltInTools.ImageGeneration in model.tools) CodexImagePolicy.MODEL else CodexImagePolicy.OFF
    }

    fun isImageGenerationDisabled(model: Model): Boolean =
        imageGeneration[model.id.toString()] == false

    fun modelFor(model: Model): Model = applyCodexModelTools(model, search, effectiveImagePolicy(model))
}

@Serializable
data class CodexTurn(
    val id: String,
    val key: String,
    val model: String,
    val pinned: Boolean,
    val fast: Boolean,
    val contextLength: Int,
    val paused: Boolean = false,
    val awaitingApproval: Boolean = false,
    val modelUuid: String = "",
    val search: String? = null,
    val imageGeneration: CodexImagePolicy? = null,
    val approvedImageTrial: String? = null,
    val imageGenerationDisabled: Boolean = false,
    val toolsCleared: Boolean = false,
) {
    fun effectiveImagePolicy(model: Model): CodexImagePolicy =
        imageGeneration ?: if (BuiltInTools.ImageGeneration in model.tools) CodexImagePolicy.MODEL else CodexImagePolicy.OFF

    fun modelFor(model: Model): Model =
        applyCodexModelTools(model, search, effectiveImagePolicy(model)).copy(contextLength = contextLength)

    internal fun matchesDialog(
        dialog: CodexDialog,
        model: Model,
        allowNormalOnce: Boolean = false,
    ): Boolean {
        if (modelUuid != model.id.toString()) return false
        if (pinned != (dialog.account != null)) return false
        if (dialog.account != null && key != dialog.account) return false
        val expectedFast = !dialog.normalOnce && model.id.toString() in dialog.fast
        if (fast != expectedFast && !(allowNormalOnce && !fast && model.id.toString() in dialog.fast)) return false
        if (search != dialog.search) return false
        if (effectiveImagePolicy(model) != dialog.effectiveImagePolicy(model)) return false
        if (imageGenerationDisabled != dialog.isImageGenerationDisabled(model)) return false
        if (dialog.conflict != null || dialog.trial != null || dialog.approvedTrial != null || dialog.approvedImageTrial != null) return false
        return true
    }
}

internal fun applyCodexModelTools(
    model: Model,
    search: String?,
    imagePolicy: CodexImagePolicy,
): Model {
    val withSearch = when (search) {
        "native" -> model.tools + BuiltInTools.Search
        "local", "off" -> model.tools - BuiltInTools.Search
        else -> model.tools
    }
    val tools = when (imagePolicy) {
        CodexImagePolicy.OFF -> withSearch - BuiltInTools.ImageGeneration
        CodexImagePolicy.MODEL, CodexImagePolicy.PREFER -> withSearch + BuiltInTools.ImageGeneration
    }
    return if (tools == model.tools) model else model.copy(tools = tools)
}

internal class CodexTask(
    val owner: String?,
    val source: UsageSource,
    val session: String?,
    var turn: CodexTurn? = null,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CodexTask>
    var job: Job? = null
    var receipt: CodexReceipt? = null
    var executedTool = false
}

class CodexSessions(private val dao: CodexDialogDao) {
    private val writes = Mutex()
    private val dialogJson = Json { ignoreUnknownKeys = true }
    private val cache = ConcurrentHashMap<String, CodexDialog>()
    private val normalOnceTurns = ConcurrentHashMap<String, String>()

    @Serializable
    data class Running(val id: String, val owner: String, val account: String, val model: String, val source: String)

    private val _running = MutableStateFlow<Map<Running, Job>>(emptyMap())
    internal val running = _running.asStateFlow()

    internal fun track(task: CodexTask, turn: CodexTurn) {
        if (task.source != UsageSource.SUBAGENT && task.source != UsageSource.BOARD) return
        val owner = task.owner ?: return
        val job = task.job ?: return
        val entry = Running(java.util.UUID.randomUUID().toString(), owner, turn.key, turn.model, task.source.name)
        _running.update { it + (entry to job) }
        job.invokeOnCompletion { _running.update { it - entry } }
    }

    internal fun stop(id: String, task: String) {
        running.value.entries.find { it.key.owner == id && it.key.id == task }?.value?.cancel()
    }

    private fun decode(raw: String?) = raw?.let { dialogJson.decodeFromString<CodexDialog>(it) } ?: CodexDialog()
    fun observe(id: String) = dao.observe(id).map { raw -> decode(raw).also { cache[id] = it } }
    suspend fun get(id: String) = decode(dao.get(id)).also { cache[id] = it }

    internal fun markNormalOnceTurn(id: String, turnId: String) {
        normalOnceTurns[id] = turnId
    }

    internal fun clearNormalOnceTurn(id: String) {
        normalOnceTurns.remove(id)
    }

    internal fun isTurnConsistent(id: String, turn: CodexTurn, model: Model): Boolean {
        val dialog = cache[id] ?: return true
        return turn.matchesDialog(dialog, model, allowNormalOnce = normalOnceTurns[id] == turn.id)
    }

    suspend fun edit(id: String, change: (CodexDialog) -> CodexDialog): CodexDialog = writes.withLock {
        val current = decode(dao.get(id))
        val updated = change(current)
        if (updated != current) {
            dao.save(listOf(CodexDialogEntity(id, dialogJson.encodeToString(updated))))
            if (updated.fast != current.fast || updated.normalOnce) {
                normalOnceTurns.remove(id)
            }
        }
        cache[id] = updated
        updated
    }

    internal suspend fun prepareFork(source: String, target: String): suspend () -> Unit {
        val settings = get(source).inherited()
        val row = settings.takeUnless { it == CodexDialog() }?.let { CodexDialogEntity(target, dialogJson.encodeToString(it)) }
        return {
            if (row != null) dao.save(listOf(row))
            cache[target] = settings
        }
    }

    suspend fun inherit(source: String, target: String) = writes.withLock {
        prepareFork(source, target).invoke()
    }

    suspend fun change(
        id: String, action: String, key: String?, modelId: String?, repository: CodexAccountRepository,
    ) {
        if (key != null) repository.byKey(key)
        when (action) {
            "account" -> edit(id) { it.copy(account = key).clearStaleConflict() }
            "rebind" -> rebind(checkNotNull(get(id).account), key)
            "native", "local", "off", "default" -> edit(id) { it.copy(search = action.takeUnless { it == "default" }) }
            "fast" -> {
                val model = checkNotNull(modelId)
                repository.configure { it.copy(fastInformed = true) }
                edit(id) { it.copy(fast = if (model in it.fast) it.fast - model else it.fast + model) }
            }
            "image_allow" -> {
                val model = checkNotNull(modelId)
                edit(id) { it.copy(imageGeneration = it.imageGeneration + (model to true)).clearStaleConflict() }
            }
            "image_off" -> {
                val model = checkNotNull(modelId)
                edit(id) { it.copy(imageGeneration = it.imageGeneration + (model to false)).clearStaleConflict() }
            }
            "image_default" -> {
                val model = checkNotNull(modelId)
                edit(id) { it.copy(imageGeneration = it.imageGeneration - model).clearStaleConflict() }
            }
            "trial" -> edit(id) { dialog ->
                val token = checkNotNull(dialog.trial)
                if (isCodexImageTrial(token)) dialog.copy(approvedImageTrial = token)
                else dialog.copy(approvedTrial = token)
            }
            "informed" -> repository.configure { it.copy(informed = true) }
            else -> error("Unknown Codex operation")
        }
    }

    private fun CodexDialog.clearStaleConflict(): CodexDialog =
        if (turn?.paused == true) this else copy(
            conflict = null,
            trial = null,
            approvedTrial = null,
            approvedImageTrial = null,
        )

    private suspend fun rebind(previous: String, key: String?) = writes.withLock {
        val updated = dao.all().mapNotNull { row ->
            val dialog = decode(row.data)
            if (dialog.account != previous) null else {
                val next = dialog.copy(account = key).clearStaleConflict()
                cache[row.conversation] = next
                row.copy(data = dialogJson.encodeToString(next))
            }
        }
        dao.save(updated)
    }
}

class CodexSelectionError(val reasons: List<String>, val trial: String? = null) : IllegalStateException(
    "Codex · " + reasons.joinToString(" / ")
)

@Serializable
data class CodexCapability(
    val slug: String,
    val name: String,
    val efforts: List<String> = emptyList(),
    val summary: Boolean? = null,
    val context: Int? = null,
    val fast: Boolean = false,
    val image: Boolean = true,
    val audio: Boolean = false,
    val original: Boolean = false,
    val search: Boolean? = null,
    val listed: Boolean = true,
    val maxContext: Int? = null,
    val useResponsesLite: Boolean? = null,
) {
    fun effort(level: ReasoningLevel): String? {
        val desired = codexReasoningEffort(level) ?: return null
        if (efforts.isEmpty() || desired in efforts) return desired
        val order = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")
        val index = order.indexOf(desired)
        return order.filter { it in efforts }.minByOrNull { kotlin.math.abs(order.indexOf(it) - index) }
    }
}

internal fun Model.codexWindow(accountWindow: Int?): Int = when (codexManualContext) {
    true -> contextLength
    false -> accountWindow ?: contextLength
    null -> minOf(contextLength, accountWindow ?: contextLength)
}

internal fun CodexDialog.previewModel(model: Model, accounts: List<CodexAccount>, running: Boolean): Model {
    val active = turn?.takeIf { (running || it.awaitingApproval) && it.modelUuid == model.id.toString() }
    if (active != null) return model.copy(contextLength = active.contextLength)
    if (model.codexManualContext == true) return model
    val required = CodexRequirements(
        model = modelFor(model),
        fast = !normalOnce && model.id.toString() in fast,
        parts = emptyList(),
        imageGenerationDisabled = isImageGenerationDisabled(model),
    )
    val hardEligible = accounts.filter { (account == null || it.key == account) && required.conflicts(it, account != null).isEmpty() }
    val imageEligible = hardEligible.filter { required.imageGenerationReason(it) == null }
    val pool = if (account == null && imageEligible.isNotEmpty()) imageEligible else hardEligible
    val windows = pool.map { candidate -> model.codexWindow(candidate.models.find { it.slug == model.modelId }?.context) }
    return windows.minOrNull()?.let { model.copy(contextLength = it) } ?: model
}

internal const val CODEX_IMAGE_PLAN_REASON = "image_generation_plan"
internal const val CODEX_IMAGE_MODEL_REASON = "image_generation_model"

internal fun isCodexImageTrial(trial: String?): Boolean {
    if (trial.isNullOrBlank()) return false
    val firstSlash = trial.indexOf('/')
    val secondSlash = if (firstSlash > 0) trial.indexOf('/', firstSlash + 1) else -1
    val reason = if (secondSlash >= 0) trial.substring(secondSlash + 1) else trial
    return reason.split(',', '/').any { token ->
        val normalized = token.trim().lowercase()
        normalized == CODEX_IMAGE_PLAN_REASON || normalized == CODEX_IMAGE_MODEL_REASON
    }
}

internal fun codexImageGenerationReason(account: CodexAccount, capability: CodexCapability?): String? = when {
    account.isKnownFreePlan() -> CODEX_IMAGE_PLAN_REASON
    capability?.image == false -> CODEX_IMAGE_MODEL_REASON
    else -> null
}

internal fun hasOptionalImageGenerationTool(body: Map<String, JsonElement>): Boolean {
    val toolChoice = body["tool_choice"]
    if ((toolChoice as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.equals("none", ignoreCase = true) == true) {
        return false
    }
    val tools = body["tools"] as? JsonArray ?: return false
    return tools.any { tool ->
        ((tool as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "image_generation"
    }
}

internal fun resolveEffectiveCodexImageGeneration(
    model: Model,
    customBody: List<CustomBody> = model.customBodies,
    toolsCleared: Boolean = false,
    explicitlyDisabled: Boolean = false,
): Boolean {
    if (toolsCleared || explicitlyDisabled) return false
    val base = buildJsonObject {
        if (BuiltInTools.ImageGeneration in model.tools) {
            putJsonArray("tools") {
                add(buildJsonObject {
                    put("type", "image_generation")
                })
            }
        }
    }
    return hasOptionalImageGenerationTool(base.mergeCustomBody(customBody))
}

internal fun contextHasCodexInputImage(
    messages: List<UIMessage>,
    model: Model,
    ocrRecovery: OcrRecovery? = null,
    ocrTransformsInlineDataUrl: Boolean = false,
    freehand: Boolean = false,
    applyOcr: Boolean = true,
): Boolean {
    val modelSupportsImage = Modality.IMAGE in model.inputModalities
    val ocrActive = applyOcr && !freehand && (ocrRecovery != null || !modelSupportsImage)
    val allowInlineOcr = ocrRecovery != null || ocrTransformsInlineDataUrl
    return messages.any { message ->
        if (message.role == MessageRole.SYSTEM) return@any false
        message.parts.any { part ->
            when (part) {
                is UIMessagePart.Image -> when {
                    !applyOcr -> true
                    freehand -> modelSupportsImage
                    !ocrActive -> true
                    ocrRecovery == OcrRecovery.TextOnly -> false
                    part.url.startsWith("file:") -> false
                    allowInlineOcr && part.url.startsWith("data:image/") -> false
                    else -> true
                }
                is UIMessagePart.Tool -> part.output.any { it is UIMessagePart.Image }
                else -> false
            }
        }
    }
}

internal data class CodexRequirements(
    val model: Model,
    val fast: Boolean,
    val inputImage: Boolean,
    val audio: Boolean,
    val original: Boolean,
    val imageGeneration: Boolean = resolveEffectiveCodexImageGeneration(model),
) {
    constructor(
        model: Model,
        fast: Boolean,
        parts: List<UIMessagePart>,
        customBody: List<CustomBody> = model.customBodies,
        toolsCleared: Boolean = false,
        contextInputImage: Boolean? = null,
        imageGenerationDisabled: Boolean = false,
    ) : this(
        model = model,
        fast = fast,
        inputImage = contextInputImage ?: parts.any { it is UIMessagePart.Image },
        audio = parts.any { it is UIMessagePart.Audio },
        original = (contextInputImage ?: true) && parts.any { it is UIMessagePart.Image && it.originalDetail },
        imageGeneration = resolveEffectiveCodexImageGeneration(
            model = model,
            customBody = customBody,
            toolsCleared = toolsCleared,
            explicitlyDisabled = imageGenerationDisabled,
        ),
    )

    fun trial(account: CodexAccount): String? {
        val inputs = buildList {
            if (audio && "${model.modelId}/audio" !in account.verifiedInputs) add("audio")
            if (original && "${model.modelId}/original" !in account.verifiedInputs) add("original")
        }
        if (inputs.isEmpty()) return null
        return "${account.key}/${model.id}/${inputs.joinToString()}"
    }

    fun imageGenerationReason(account: CodexAccount): String? {
        if (!imageGeneration) return null
        return codexImageGenerationReason(account, account.models.find { it.slug == model.modelId })
    }

    fun imageTrial(account: CodexAccount): String? {
        val reason = imageGenerationReason(account) ?: return null
        return "${account.key}/${model.id}/$reason"
    }

    fun conflicts(account: CodexAccount, pinned: Boolean): List<String> = buildList {
        if (!account.isAvailable()) add("account")
        val cap = account.models.find { it.slug == model.modelId }
        if (model.modelId in account.deniedModels || cap == null && !pinned) add("model")
        if (fast && cap?.fast != true) add("Fast")
        if (audio && cap?.audio != true) add("audio")
        if (original && cap?.original != true) add("original")
        if (inputImage && cap?.image == false) add("image")
        if (BuiltInTools.Search in model.tools && cap?.search == false) add("search")
    }
}
