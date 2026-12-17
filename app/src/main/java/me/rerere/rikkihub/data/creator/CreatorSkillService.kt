package me.rerere.rikkihub.data.creator

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.tools.isToolCapableChatModel
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.creator.runtime.CreatorSkillEngine
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.management.coordinator.WriteGateStatus
import me.rerere.rikkihub.data.management.persistence.AtomicFileIO
import me.rerere.rikkihub.data.management.proposal.Proposal
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import me.rerere.rikkihub.data.management.proposal.Provenance
import me.rerere.rikkihub.data.management.recovery.AesGcmPayloadCipher
import me.rerere.rikkihub.data.management.runtime.ManagementRuntime
import me.rerere.rikkihub.data.model.mainPromptText
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

class CreatorSkillService(
    private val context: Context,
    private val scope: AppScope,
    private val settings: SettingsStore,
    private val conversations: ConversationRepository,
    private val engine: CreatorSkillEngine,
    management: Lazy<ManagementRuntime>,
    private val onDisabled: () -> Unit,
) {
    // A UI draft id is not authority over a management session. Only the host chooses session/run ids.
    @Serializable
    private data class Session(
        val sessionId: String,
        val record: CreatorSkillRecord,
        val runId: String = "",
        val route: String = "",
        val original: CreatorSkillRecord? = null,
        val previous: String = "",
        val visibleIds: Set<String> = emptySet(),
    )

    @Serializable
    private data class Preferences(val enabled: Boolean, val legacy: Boolean)

    private val runtime by management
    private val dir = File(context.noBackupFilesDir, "creator_skill")
    private val preferences = File(dir, "preferences.json")
    private val io = AtomicFileIO()
    private val cipher = AesGcmPayloadCipher.android("rikkihub.creator.skill.v1")
    private val mutex = Mutex()
    private val sessions = mutableMapOf<String, Session>()
    private val running = mutableMapOf<String, Job>()
    private val permissions = mutableMapOf<String, CompletableDeferred<Boolean>>()
    private val mutable = MutableStateFlow(CreatorSkillState(enabled = false))
    val state = mutable.asStateFlow()
    private val ready = CompletableDeferred<Unit>()
    private val chinese get() = context.resources.configuration.locales[0].language == "zh"
    private fun message(zh: String, en: String) = if (chinese) zh else en

    init {
        scope.launch(Dispatchers.IO) {
            try {
                val initial = settings.settingsFlowRaw.first()
                val legacy = CreatorAssistantDefinition.ID
                val saved = io.readJson(preferences, Preferences.serializer())
                val oldAssistant = initial.assistants.firstOrNull { it.id == legacy }
                val customized = oldAssistant != null && (oldAssistant.chatModelId != null || oldAssistant.cardNote.isNotEmpty() ||
                    oldAssistant.mainPromptText != CreatorAssistantDefinition.SYSTEM_PROMPT ||
                    oldAssistant.name != CreatorAssistantDefinition.defaultName())
                val prefs = Preferences(
                    enabled = saved?.enabled ?: true,
                    legacy = saved?.legacy == true || (saved == null && settings.hadCreatorAssistant) ||
                        initial.assistantId == legacy || customized ||
                        conversations.getFirstConversationIdOfAssistant(legacy) != null,
                )
                if (prefs != saved) io.writeAtomic(preferences, Preferences.serializer(), prefs)
                val files = dir.listFiles { f -> f.extension == "session" }.orEmpty()
                if (files.isNotEmpty()) runtime.ensureStarted()
                for (file in files) {
                    try {
                        val data = cipher.decrypt(Base64.decode(file.readText()))
                        val session = JsonInstant.decodeFromString<Session>(data.decodeToString())
                        require(session.record.id == file.nameWithoutExtension)
                        sessions[session.record.id] = session
                        if (session.record.status in setOf("running", "permission")) {
                            put(session.copy(record = session.record.copy(
                                status = "stopped", permission = "", progress = "",
                                error = message("上次生成中断，已保留要求。", "Generation stopped. Your draft was kept."),
                            )))
                        }
                        reconcile(session.record.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("CreatorSkill", "Could not load configuration record: ${e.javaClass.simpleName}")
                    }
                }
                emit(prefs.enabled, prefs.legacy)
                ready.complete(Unit)
            } catch (e: Exception) {
                ready.completeExceptionally(e)
                mutable.value = CreatorSkillState(enabled = false, revision = 1, legacyVisible = true)
                Log.w("CreatorSkill", "Storage unavailable: ${e.javaClass.simpleName}")
            }
        }
    }

    suspend fun requireEnabled() {
        ready.await()
        check(state.value.enabled) {
            message("配置 RikkiHub 已关闭。请从扩展盒的 Skills 开启。", "Enable Configure RikkiHub in Skills to continue.")
        }
    }

    private fun emit(enabled: Boolean = state.value.enabled, legacy: Boolean = state.value.legacyVisible) {
        mutable.value = CreatorSkillState(enabled, legacy, state.value.revision + 1,
            sessions.values.map { it.record }.sortedByDescending { it.updatedAt })
    }

    // This encrypted record is the publication boundary. Unpublished/partial runs never enter an approval list.
    private suspend fun put(session: Session): Session {
        val id = session.record.id
        val next = session.copy(record = session.record.copy(
            updatedAt = System.currentTimeMillis(),
            revision = (sessions[id]?.record?.revision ?: 0) + 1,
            canRestore = session.original != null,
        ))
        val encrypted = cipher.encrypt(JsonInstant.encodeToString(next).encodeToByteArray())
        io.writeAtomicText(File(dir, "$id.session"), Base64.encode(encrypted))
        sessions[id] = next
        if (ready.isCompleted) emit()
        return next
    }

    suspend fun act(action: CreatorSkillAction): CreatorSkillState = withContext(Dispatchers.IO) {
        ready.await()
        mutex.withLock {
            val id = action.id
            val session = sessions[id]
            if (action.action !in setOf("enable", "disable", "refresh")) {
                require(Uuid.parse(id).toString() == id)
                check(action.revision == (session?.record?.revision ?: 0)) {
                    message("这份配置已更新，请刷新后重试。", "This configuration changed. Refresh and review it again.")
                }
            }
            when (action.action) {
                "enable", "disable" -> {
                    val enabled = action.action == "enable"
                    io.writeAtomic(preferences, Preferences.serializer(), Preferences(enabled, state.value.legacyVisible))
                    emit(enabled)
                    if (!enabled) {
                        onDisabled()
                        running.keys.toList().forEach { stop(sessions.getValue(it)) }
                    }
                }
                "save", "send" -> edit(action, session)
                "stop" -> stop(requireNotNull(session))
                "allow", "deny" -> {
                    requireEnabled()
                    val pending = checkNotNull(permissions[id])
                    val current = requireNotNull(session)
                    put(current.copy(record = current.record.copy(status = "running", permission = "")))
                    permissions.remove(id)
                    pending.complete(action.action == "allow")
                }
                "restore" -> {
                    requireNotNull(session)
                    check(id !in running)
                    put(session.copy(record = checkNotNull(session.original), original = null,
                        route = "", previous = "", visibleIds = emptySet()))
                    reconcile(id)
                }
                "refresh" -> if (id.isEmpty()) sessions.keys.toList().forEach { reconcile(it) } else reconcile(id)
                "delete" -> {
                    requireNotNull(session)
                    check(id !in running && session.record.status != "recovery") {
                        message("请先停止生成或等待恢复完成。", "Stop generation or wait for recovery first.")
                    }
                    check(session.record.proposals.none { it.status == "pending_approval" }) {
                        message("请先拒绝或撤回待处理的改动。", "Reject or withdraw pending changes first.")
                    }
                    check(File(dir, "$id.session").delete())
                    sessions.remove(id)
                    emit()
                }
                "approve", "reject", "cancel", "undo" -> decide(action, requireNotNull(session))
                else -> error("Unknown configuration action")
            }
            state.value
        }
    }

    private suspend fun stop(session: Session) {
        val id = session.record.id
        running.remove(id)?.cancel() ?: return
        permissions.remove(id)?.cancel()
        put(session.copy(record = session.record.copy(status = "stopped", progress = "", permission = "")))
    }

    private fun route(settings: Settings, id: String): String {
        val model = settings.findModelById(Uuid.parse(id))
        val provider = model?.findProvider(settings.providers)
        require(model != null && isToolCapableChatModel(model) && provider?.enabled == true &&
            provider !is ProviderSetting.Siwc && model.findProvider(settings.providers, checkOverwrite = false)?.let {
                it.enabled && it !is ProviderSetting.Siwc
            } == true
        ) {
            message("请选择可调用工具的聊天模型。", "Choose an enabled chat model with tool support.")
        }
        return MessageDigest.getInstance("SHA-256")
            .digest((JsonInstant.encodeToString(provider) + JsonInstant.encodeToString(model)).encodeToByteArray()).toHexString()
    }

    private suspend fun edit(action: CreatorSkillAction, existing: Session?) {
        val sending = action.action == "send"
        val old = existing?.record
        check(action.id !in running && old?.status != "recovery")
        require(action.prompt.length + action.quote.length <= 128 * 1024 && action.branch.length <= 512)
        require(!CreatorSkillEngine.containsCredential(action.prompt) && !CreatorSkillEngine.containsCredential(action.quote)) {
            message("请删去凭据，在提供商设置中填写密钥。", "Remove credentials and enter keys in provider settings.")
        }
        if (old != null) {
            require(old.assistantId == action.assistantId && old.conversationId == action.conversationId && old.branch == action.branch)
        } else {
            if (action.conversationId.isNotBlank()) {
                val source = conversations.getConversationById(Uuid.parse(action.conversationId), seedBaseline = false)
                require(source == null || source.assistantId.toString() == action.assistantId)
            }
            if (action.assistantId.isNotBlank()) Uuid.parse(action.assistantId)
        }
        val original = existing?.original ?: old?.takeIf { it.status == "review" }
        val runId = if (sending) "skill:${Uuid.random()}" else ""
        val target = action.targetId.ifBlank { action.assistantId }
        val nextRoute = if (sending) {
            requireEnabled()
            require(action.prompt.isNotBlank())
            val snapshot = settings.settingsFlowRaw.first()
            if (target.isNotEmpty()) require(snapshot.assistants.any { it.id.toString() == target }) {
                message("目标助手已不存在，请重新选择。", "Select another assistant. The target was removed.")
            }
            route(snapshot, action.modelId)
        } else existing?.route.orEmpty()
        val previous = when {
            existing == null || existing.route != nextRoute || old?.targetId != target -> ""
            old.reply.isNotBlank() -> (old.prompt + "\n" + old.reply).take(8000)
            else -> existing.previous
        }
        val record = CreatorSkillRecord(
            action.id, action.assistantId, action.conversationId, action.branch, target,
            action.modelId, action.prompt, action.quote, 0, 0, if (sending) "running" else "draft",
            proposals = old?.proposals.orEmpty().map { it.copy(canApply = false) },
        )
        val saved = put(Session(existing?.sessionId ?: Uuid.random().toString(), record,
            runId, nextRoute, original, previous,
            existing?.visibleIds.orEmpty().takeIf { existing?.route == nextRoute && old?.targetId == target }.orEmpty()))
        if (sending) {
            running[record.id] = scope.launch(Dispatchers.IO) { generate(saved) }
        }
    }

    private suspend fun generate(session: Session) {
        val record = session.record
        val id = record.id
        val job = currentCoroutineContext()[Job]!!
        val request = CreatorSkillRequest(
            session.sessionId, session.runId, record.assistantId, record.targetId, record.modelId,
            record.prompt, record.quote, session.previous,
            proposalIds = session.visibleIds,
            checkActive = {
                job.ensureActive()
                check(state.value.enabled && route(settings.settingsFlow.value, record.modelId) == session.route) {
                    message("模型或连接设置已变化，请检查后重新发送。", "The model or connection changed. Review before retrying.")
                }
            },
            publish = { ids ->
                mutex.withLock {
                    job.ensureActive()
                    val current = sessions.getValue(id)
                    require(running[id] === job && current.runId == session.runId && ids.isNotEmpty() && ids.distinct().size == ids.size)
                    val group = ids.map { proposalId ->
                        runtime.proposals.get(proposalId).also {
                            require(it.runId == session.runId && it.sessionId == session.sessionId)
                        }
                    }
                    require(current.record.proposals.none { it.id in ids })
                    publish(current, group)
                    running.remove(id)
                }
            },
        )
        var response = ""
        var error = ""
        try {
            response = engine.run(request, onPermission = { description ->
                val decision = CompletableDeferred<Boolean>()
                mutex.withLock {
                    job.ensureActive()
                    check(id !in permissions)
                    val current = sessions.getValue(id)
                    put(current.copy(record = current.record.copy(status = "permission", permission = description)))
                    permissions[id] = decision
                }
                decision.await()
            }, onProgress = { progress ->
                scope.launch(Dispatchers.IO) {
                    mutex.withLock {
                        if (running[id] !== job) return@withLock
                        val current = sessions.getValue(id)
                        if (current.record.status == "running") {
                            sessions[id] = current.copy(record = current.record.copy(progress = progress))
                            emit()
                        }
                    }
                }
            })
            if (CreatorSkillEngine.containsCredential(response)) response = message("已隐藏含凭据的回复。", "Reply hidden because it contains credentials.")
        } catch (e: CancellationException) {
            if (!job.isCancelled) error = message("请求超时，请核对连接后重试。", "Request timed out. Check the connection and retry.")
        } catch (e: Exception) {
            error = if (e is IllegalArgumentException || e is IllegalStateException)
                e.message.orEmpty().take(400).takeUnless { CreatorSkillEngine.containsCredential(it) }.orEmpty() else ""
            if (error.isBlank()) error = message("生成中断，请检查模型和网络。", "Generation interrupted. Check the model and network.") + " (${e.javaClass.simpleName})"
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (running[id] === job) {
                        running.remove(id)
                        permissions.remove(id)?.cancel()
                        val current = sessions.getValue(id)
                        val status = if (error.isNotEmpty()) "error" else "answered"
                        put(current.copy(record = current.record.copy(
                            status = status, progress = "", permission = "", reply = response, error = error,
                        )))
                    }
                }
            }
        }
    }

    private suspend fun publish(current: Session, group: List<Proposal>, undoOf: String? = null) {
        val record = current.record
        val snapshot = settings.settingsFlowRaw.first()
        val prepared = group.map { proposal ->
            check(proposal.status == ProposalStatus.PENDING_APPROVAL && proposal.diffSummary.isNotEmpty())
            check(proposal.canonicalDigest == runtime.proposals.digestOf(proposal))
            val command = JsonInstant.parseToJsonElement(proposal.commandJson) as JsonObject
            val undo = undoOf ?: (command["undoOf"] as? JsonPrimitive)?.content
            val count = record.proposals.find { it.id == undo }?.count
                ?: (command["commands"] as? kotlinx.serialization.json.JsonArray)?.size ?: 1
            val display = creatorSkillReview(proposal, snapshot, chinese)
            val individual = runtime.requiresIndividualReview(proposal)
            CreatorSkillProposal(
                proposal.proposalId, proposal.canonicalDigest, "pending_approval",
                display.first, proposal.risk.name.lowercase(), count, proposal.expiresAtMillis,
                display.second, individual, runtime.writeGateStatus() == WriteGateStatus.Enabled, undoOf = undo,
            )
        }
        val superseded = if (undoOf == null) record.proposals.filter { it.status == "pending_approval" } else emptyList()
        put(current.copy(
            original = null,
            visibleIds = (current.visibleIds - superseded.map { it.id }.toSet()) + prepared.map { it.id },
            record = record.copy(
                proposals = prepared + (record.proposals - superseded), status = "review",
                permission = "", progress = "", error = "",
            ),
        ))
        // Only the version in the durable record can be approved, even if cleanup is interrupted.
        for (stale in superseded) {
            try {
                runtime.cancel(stale.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("CreatorSkill", "Superseded proposal cleanup: ${e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun reconcile(id: String) {
        val current = sessions[id] ?: return
        val record = current.record
        if (record.proposals.isEmpty() || id in running) return
        val active = current.original == null
        val updated = record.proposals.map { shown ->
            val stored = runtime.store.get(shown.id)
            if (stored == null || stored.sessionId != current.sessionId || stored.canonicalDigest != shown.digest ||
                stored.runId?.startsWith("skill:") != true || runtime.proposals.digestOf(stored) != shown.digest
            ) {
                shown.copy(status = "failed", canApply = false, reason = message(
                    "记录不完整，不能应用，请重新生成。", "Incomplete record. Generate a new preview.",
                ))
            } else {
                val pending = stored.status == ProposalStatus.PENDING_APPROVAL
                val expired = pending && stored.expiresAtMillis <= System.currentTimeMillis()
                val gate = runtime.writeGateStatus() == WriteGateStatus.Enabled
                shown.copy(
                    status = if (expired) "expired" else stored.status.name.lowercase(),
                    canApply = active && pending && gate && !expired,
                    reason = when {
                        expired -> message("已过期，请重新比较。", "Expired. Compare again.")
                        pending && !gate -> message("正在恢复数据，请稍后刷新。", "Storage is recovering. Refresh shortly.")
                        stored.status == ProposalStatus.CONFLICT -> message("内容已变化，请重新比较。", "Content changed. Compare again.")
                        stored.status == ProposalStatus.NEEDS_RECOVERY -> message("执行结果待核对，请勿重复应用。", "Checking receipts. Do not apply again.")
                        stored.status == ProposalStatus.FAILED -> message("执行失败，请检查目标后重新比较。", "Apply failed. Check the target and compare again.")
                        else -> ""
                    },
                )
            }
        }
        val status = when {
            updated.any { it.status in setOf("approved", "applying", "needs_recovery") } -> "recovery"
            !active || record.status in setOf("draft", "stopped", "error", "answered") -> record.status
            updated.any { it.status == "pending_approval" } -> "review"
            else -> "finished"
        }
        if (updated != record.proposals || status != record.status) {
            put(current.copy(record = record.copy(proposals = updated, status = status)))
        }
    }

    private suspend fun decide(action: CreatorSkillAction, session: Session) {
        val record = session.record
        check(record.id !in running && record.status != "recovery") {
            message("正在处理，请等待结果。", "Wait for the current operation to finish.")
        }
        val stale = message("审阅内容已变化，请刷新并重新核对。", "Review changed. Refresh and check the changes again.")
        require(action.selected.isNotEmpty()) { stale }
        val selected = record.proposals.filter { it.id in action.selected }
        require(selected.size == action.selected.size) { stale }
        val undo = action.action == "undo"
        if (undo || action.action == "approve") check(session.original == null) {
            message("旧版已暂停，请先恢复或完成修改。", "Previous version paused. Restore it or finish editing.")
        }
        if (undo) require(selected.size == 1)
        val proposals = selected.map { shown ->
            val proposal = runtime.proposals.get(shown.id)
            check(proposal.sessionId == session.sessionId && proposal.runId?.startsWith("skill:") == true &&
                proposal.canonicalDigest == action.selected[shown.id] && proposal.canonicalDigest == shown.digest &&
                proposal.canonicalDigest == runtime.proposals.digestOf(proposal)) { stale }
            if (undo) {
                check(proposal.status == ProposalStatus.APPLIED && shown.undoOf == null &&
                    record.proposals.none { it.status == "pending_approval" || (it.undoOf == shown.id && it.status == "applied") }
                ) { stale }
            } else check(proposal.status == ProposalStatus.PENDING_APPROVAL) { stale }
            if (action.action == "approve") {
                require(selected.size == 1 || !runtime.requiresIndividualReview(proposal)) {
                    message("这份改动需要单独审阅。", "Review this change individually.")
                }
                check(shown.canApply && runtime.writeGateStatus() == WriteGateStatus.Enabled &&
                    proposal.expiresAtMillis > System.currentTimeMillis()) {
                    message("改动已过期或暂时不能应用，请刷新。", "Expired or unavailable. Refresh the preview.")
                }
            }
            proposal
        }
        if (undo) {
            val original = proposals.single()
            val runId = "skill:${Uuid.random()}"
            val inverse = runtime.previewUndo(original, Provenance(session.sessionId, runId, Uuid.random().toString()))
                ?: error(message("没有可用的撤销记录，请在对应设置中手动调整。", "Undo is unavailable. Change it in settings."))
            publish(session.copy(runId = runId), listOf(inverse), original.proposalId)
            return
        }

        // Once approved, losing the HTTP connection or leaving the sheet must not interrupt bookkeeping.
        withContext(NonCancellable) {
            try {
                for (proposal in proposals) {
                    when (action.action) {
                        "approve" -> {
                            val (latest, review) = runtime.review(proposal.proposalId)
                            check(latest.canonicalDigest == proposal.canonicalDigest)
                            runtime.approveAndApply(review)
                        }
                        "reject" -> runtime.reject(proposal.proposalId)
                        "cancel" -> runtime.cancel(proposal.proposalId)
                    }
                }
            } finally {
                reconcile(record.id)
            }
        }
    }
}
