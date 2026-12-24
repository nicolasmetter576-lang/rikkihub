package me.rerere.rikkihub.data.codex

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.CodexReceipt
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.UsageSource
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
data class CodexDialog(
    val account: String? = null,
    val fast: Set<String> = emptySet(),
    val search: String? = null,
    val turn: CodexTurn? = null,
    val conflict: String? = null,
    val normalOnce: Boolean = false,
    val trial: String? = null,
    val approvedTrial: String? = null,
) {
    fun inherited() = CodexDialog(account, fast, search)

    fun modelFor(model: Model): Model = when (search) {
        "native" -> model.copy(tools = model.tools + BuiltInTools.Search)
        "local", "off" -> model.copy(tools = model.tools - BuiltInTools.Search)
        else -> model
    }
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
)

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

    private fun decode(raw: String?) = raw?.let { Json.decodeFromString<CodexDialog>(it) } ?: CodexDialog()
    fun observe(id: String) = dao.observe(id).map(::decode)
    suspend fun get(id: String) = decode(dao.get(id))

    suspend fun edit(id: String, change: (CodexDialog) -> CodexDialog): CodexDialog = writes.withLock {
        val current = get(id)
        val updated = change(current)
        if (updated != current) dao.save(listOf(CodexDialogEntity(id, Json.encodeToString(updated))))
        updated
    }

    internal suspend fun prepareFork(source: String, target: String): suspend () -> Unit {
        val settings = get(source).inherited()
        val row = settings.takeUnless { it == CodexDialog() }?.let { CodexDialogEntity(target, Json.encodeToString(it)) }
        return { if (row != null) dao.save(listOf(row)) }
    }

    suspend fun inherit(source: String, target: String) = writes.withLock {
        prepareFork(source, target).invoke()
    }

    suspend fun change(
        id: String, action: String, key: String?, modelId: String?, repository: CodexAccountRepository,
    ) {
        if (key != null) repository.byKey(key)
        when (action) {
            "account" -> edit(id) { it.copy(account = key) }
            "rebind" -> rebind(checkNotNull(get(id).account), key)
            "native", "local", "off", "default" -> edit(id) { it.copy(search = action.takeUnless { it == "default" }) }
            "fast" -> {
                val model = checkNotNull(modelId)
                repository.configure { it.copy(fastInformed = true) }
                edit(id) { it.copy(fast = if (model in it.fast) it.fast - model else it.fast + model) }
            }
            "trial" -> edit(id) { it.copy(approvedTrial = checkNotNull(it.trial)) }
            "informed" -> repository.configure { it.copy(informed = true) }
            else -> error("Unknown Codex operation")
        }
    }

    private suspend fun rebind(previous: String, key: String?) = writes.withLock {
        dao.save(dao.all().mapNotNull { row ->
            val dialog = decode(row.data)
            if (dialog.account != previous) null else
                row.copy(data = Json.encodeToString(dialog.copy(account = key, conflict = null)))
        })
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
    val required = CodexRequirements(modelFor(model), !normalOnce && model.id.toString() in fast, emptyList())
    val windows = accounts.filter { (account == null || it.key == account) && required.conflicts(it, account != null).isEmpty() }
        .map { candidate -> model.codexWindow(candidate.models.find { it.slug == model.modelId }?.context) }
    return windows.minOrNull()?.let { model.copy(contextLength = it) } ?: model
}

internal data class CodexRequirements(
    val model: Model,
    val fast: Boolean,
    val image: Boolean,
    val audio: Boolean,
    val original: Boolean,
) {
    constructor(model: Model, fast: Boolean, parts: List<UIMessagePart>) : this(
        model, fast, parts.any { it is UIMessagePart.Image }, parts.any { it is UIMessagePart.Audio },
        parts.any { it is UIMessagePart.Image && it.originalDetail },
    )

    fun trial(account: CodexAccount): String? {
        val inputs = buildList {
            if (audio && "${model.modelId}/audio" !in account.verifiedInputs) add("audio")
            if (original && "${model.modelId}/original" !in account.verifiedInputs) add("original")
        }
        if (inputs.isEmpty()) return null
        return "${account.key}/${model.id}/${inputs.joinToString()}"
    }

    fun conflicts(account: CodexAccount, pinned: Boolean): List<String> = buildList {
        if (!account.isAvailable()) add("account")
        val cap = account.models.find { it.slug == model.modelId }
        if (model.modelId in account.deniedModels || cap == null && !pinned) add("model")
        if (fast && cap?.fast != true) add("Fast")
        if (audio && cap?.audio != true) add("audio")
        if (original && cap?.original != true) add("original")
        if (image && cap?.image == false) add("image")
        if (BuiltInTools.Search in model.tools && cap?.search == false) add("search")
    }
}
