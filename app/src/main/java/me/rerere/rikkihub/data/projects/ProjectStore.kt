package me.rerere.rikkihub.data.projects

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.newChatGenericSubagentEnabled
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.data.sync.restoreGeneration
import me.rerere.rikkihub.service.ChatService
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

@OptIn(ExperimentalSerializationApi::class)
class ProjectStore(
    private val context: Context,
    private val conversations: ConversationRepository,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) : KoinComponent {
    private val file = AtomicFile(File(context.filesDir, "work-projects/state.json"))
    private val format = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val data = MutableStateFlow(ProjectState())
    val state = data.asStateFlow()
    private val error = MutableStateFlow<String?>(null)
    val failure = error.asStateFlow()
    private val chat by inject<ChatService>()
    internal val vault by inject<WorkVault>()
    private val wakes = Channel<Unit>(Channel.CONFLATED)
    private val initial = scope.async(Dispatchers.IO) { reload() }

    init {
        scope.launch {
            conversations.deletedConversationIds.collect { id ->
                val key = id.toString()
                if (ready().member(key) != null) change { existing ->
                    val live = conversations.getActiveConversationSummaries(listOf(key))[key]
                    existing.without(existing.members.filter { it.conversationId == key && it.generation != live?.generation })
                }
            }
        }
        scope.launch {
            for (signal in wakes) {
                delay(350)
                try {
                    deliverApproved()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (ex: Exception) {
                    android.util.Log.e("ProjectStore", "Could not schedule project turn", ex)
                }
            }
        }
    }

    suspend fun reload() = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                val saved = try {
                    file.openRead().buffered().use { format.decodeFromStream<ProjectState>(it) }
                } catch (missing: FileNotFoundException) {
                    if (file.baseFile.exists()) throw missing
                    ProjectState()
                }
                val live = conversations.getActiveConversationSummaries(saved.members.map { it.conversationId })
                val stamp = restoreGeneration(context.noBackupFilesDir)
                val restored = saved.restoreStamp != stamp
                // Before explicit review provenance, only an incomplete team rules out an automatic review.
                val baseline = if (saved.userSeen != null) saved else saved.copy(tasks = saved.tasks.map { task ->
                    if (task.status != ProjectStatus.REVIEW) task else {
                        val team = saved.team(task.id)
                        task.copy(reviewFromCompletion = team.isNotEmpty() && team.all { it.status == ProjectStatus.COMPLETED })
                    }
                })
                val ready = baseline.without(saved.members.filter { member ->
                    val row = live[member.conversationId]
                    row == null || row.generation != member.generation ||
                        (restored || member.chatCreatedAt != null) && row.createAt != member.chatCreatedAt
                })
                // After a backup is installed, never inherit permission to start models or edit instructions.
                val members = ready.members.associateBy { it.id }
                val checks = mutableMapOf<String, DeliveryState>()
                val reconciled = ready.copy(
                    restoreStamp = stamp,
                    userSeen = ready.userSeen ?: ready.posts.associate { it.id to it.revision },
                    defaultAuto = !restored && ready.defaultAuto,
                    tasks = if (!restored) ready.tasks else ready.tasks.map { it.copy(policy = WakePolicy.INHERIT) },
                    members = ready.members.map { member ->
                        if (restored) member.copy(
                            policy = WakePolicy.INHERIT, maintain = false, allowedSources = emptySet(), sendTo = emptySet(),
                            chain = 0,
                        ) else member.copy(chatCreatedAt = live.getValue(member.conversationId).createAt)
                    },
                    posts = ready.posts.map { post ->
                        if (!post.active) post else post.copy(mentions = post.mentions.map { mention ->
                            when (mention.state) {
                                DeliveryState.APPROVAL, DeliveryState.PAUSED, DeliveryState.APPROVED, DeliveryState.QUEUED -> {
                                    val status = checks.getOrPut(mention.memberId) {
                                        val member = members[mention.memberId]
                                        when {
                                            member == null -> DeliveryState.LEFT
                                            awaitingTool(member) -> DeliveryState.APPROVAL
                                            ready.paused(member) -> DeliveryState.PAUSED
                                            else -> DeliveryState.PENDING
                                        }
                                    }
                                    mention.copy(state = status, manual = false)
                                }
                                DeliveryState.PENDING, DeliveryState.LEFT, DeliveryState.AWAKE, DeliveryState.DELIVERED,
                                DeliveryState.FAILED, DeliveryState.LIMITED, DeliveryState.RESTORED -> mention
                            }
                        })
                    },
                )
                if (saved != reconciled && file.baseFile.exists()) persist(reconciled)
                data.value = reconciled
                error.value = null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (ex: Exception) {
                error.value = ex.message ?: ex.javaClass.simpleName
            }
        }
    }

    internal suspend fun ready(): ProjectState {
        initial.await()
        return data.value
    }

    internal suspend fun change(edit: suspend (ProjectState) -> ProjectState): ProjectState {
        initial.await()
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                check(error.value == null) { error.value.orEmpty() }
                val current = data.value
                val next = edit(current)
                if (current != next) withContext(NonCancellable) {
                    persist(next)
                    data.value = next
                }
                next
            }
        }
    }

    private fun persist(next: ProjectState) {
        val stream = file.startWrite()
        try {
            val buffer = stream.buffered()
            format.encodeToStream(next, buffer)
            buffer.flush()
            file.finishWrite(stream)
        } catch (e: Throwable) {
            file.failWrite(stream)
            throw e
        }
    }

    internal suspend fun access(conversation: Conversation): ProjectMember? {
        val id = conversation.id.toString()
        val member = ready().member(id) ?: return null
        if (member.generation != conversation.generation || conversation.deletedAt != null) return null
        val row = conversations.getActiveConversationSummaries(listOf(id))[id] ?: return null
        return member.takeIf { row.generation == member.generation && row.createAt == member.chatCreatedAt }
    }

    internal suspend fun saveProject(id: String?, name: String, description: String, tags: List<String>): WorkProject {
        val key = id ?: Uuid.random().toString()
        return change { s ->
            require(name.isNotBlank())
            val base = if (id == null) WorkProject(key, name) else s.projects.first { it.id == id }
            val edited = base.copy(name = name, description = description, tags = tags, updatedAt = System.currentTimeMillis())
            s.copy(projects = s.projects.filterNot { it.id == key } + edited)
        }.projects.first { it.id == key }
    }

    internal suspend fun saveTask(
        id: String?, projectId: String, name: String, description: String, tags: List<String>,
        progress: String, done: Long?, total: Long?, newProject: WorkProject? = null,
    ): ProjectTask {
        val key = id ?: Uuid.random().toString()
        return change { s ->
            val projects = if (newProject == null) s.projects else s.projects + newProject
            require(name.isNotBlank() && projects.any { it.id == projectId })
            checkProgress(done, total)
            val task = if (id == null) ProjectTask(key, projectId, name) else s.task(id)
            val target = task.copy(
                projectId = projectId, name = name, description = description, tags = tags,
                progress = progress, done = done, total = total, updatedAt = System.currentTimeMillis(),
            )
            val members = if (task.projectId == projectId) s.members else s.members.map { m ->
                if (m.taskId == key) m.copy(sendTo = emptySet()) else m.copy(sendTo = m.sendTo - key)
            }
            s.copy(projects = projects, tasks = s.tasks.filterNot { it.id == key } + target, members = members)
        }.task(key)
    }

    suspend fun organize(id: String, pinned: Boolean, starred: Boolean, archived: Boolean, tags: List<String>) {
        val now = System.currentTimeMillis()
        change { s -> s.copy(
            projects = s.projects.map { if (it.id == id) it.copy(
                pinned = pinned, starred = starred, archived = archived, tags = tags, updatedAt = now,
            ) else it },
            tasks = s.tasks.map { if (it.id == id) it.copy(
                pinned = pinned, starred = starred, archived = archived, tags = tags, updatedAt = now,
            ) else it },
        ) }
    }

    private suspend fun updateTask(taskId: String, edit: (ProjectTask) -> ProjectTask) {
        change { s -> s.copy(tasks = s.tasks.map {
            if (it.id != taskId) it else {
                val edited = edit(it)
                val complete = s.team(taskId).let { team -> team.isNotEmpty() && team.all { m -> m.status == ProjectStatus.COMPLETED } }
                edited.copy(reviewDeferred = edited.reviewDeferred && complete, updatedAt = System.currentTimeMillis())
            }
        }).let { next ->
            if (s.task(taskId).status == ProjectStatus.PAUSED && next.task(taskId).status != ProjectStatus.PAUSED) {
                next.releaseReminders(next.team(taskId), DeliveryState.PAUSED)
            } else next
        } }
    }

    internal suspend fun setStatus(taskId: String, status: ProjectStatus) = updateTask(taskId) {
        it.copy(status = status, reviewDeferred = status != ProjectStatus.REVIEW, reviewFromCompletion = false)
    }

    internal suspend fun accept(taskId: String, reopen: Boolean) = updateTask(taskId) {
        it.copy(
            status = if (reopen) ProjectStatus.ACTIVE else ProjectStatus.COMPLETED,
            requestedBy = null, reviewDeferred = reopen, reviewFromCompletion = false,
        )
    }

    internal suspend fun deferReview(task: ProjectTask) = updateTask(task.id) {
        require(it.requestedBy == task.requestedBy && it.status == task.status) { context.getString(R.string.wp_changed) }
        it.copy(
            status = if (it.status == ProjectStatus.REVIEW) ProjectStatus.ACTIVE else it.status,
            requestedBy = null, reviewDeferred = true, reviewFromCompletion = false,
        )
    }

    internal suspend fun saveProgress(taskId: String, text: String) = updateTask(taskId) {
        it.copy(progress = text)
    }

    internal suspend fun markSeen(post: ProjectPost) {
        change { s ->
            if (!s.unread(post)) s else s.copy(userSeen = s.userSeen.orEmpty() + (post.id to post.revision))
        }
    }

    private fun checkProgress(done: Long?, total: Long?) {
        require((done == null && total == null) || (done != null && total != null && total > 0 && done in 0L..total)) {
            "Progress needs both a nonnegative count and a positive total."
        }
    }

    internal suspend fun progress(
        actor: String, status: ProjectStatus, text: String, done: Long?, total: Long?,
        requestReview: Boolean = false, signature: String? = null, duty: String? = null,
    ) {
        change { s ->
            val self = s.members.first { it.id == actor }
            require(status != ProjectStatus.REVIEW)
            checkProgress(done, total)
            if (signature != null) s.checkSignature(self.taskId, signature, actor)
            val updated = self.copy(
                status = status, progress = text, done = done, total = total,
                signature = signature ?: self.signature, duty = duty ?: self.duty, updatedAt = System.currentTimeMillis(),
            )
            s.copy(
                members = s.members.map { if (it.id == actor) updated else it },
                tasks = s.tasks.map { task ->
                    if (requestReview && task.id == self.taskId && task.status != ProjectStatus.COMPLETED) {
                        task.copy(requestedBy = actor, reviewDeferred = false)
                    } else task
                },
            ).syncTasks(setOf(self.taskId)).let { next ->
                if (self.status == ProjectStatus.PAUSED && status != ProjectStatus.PAUSED) {
                    next.releaseReminders(listOf(updated), DeliveryState.PAUSED)
                } else next
            }
        }
    }

    private fun ProjectState.checkSignature(taskId: String, name: String, excluding: String? = null) {
        require(validSignature(name) &&
            team(taskId).none { it.id != excluding && it.signature.equals(name, ignoreCase = true) }
        ) { context.getString(R.string.wp_unique) }
    }

    private fun ProjectState.without(leaving: List<ProjectMember>): ProjectState {
        if (leaving.isEmpty()) return this
        val gone = leaving.map { it.id }.toSet()
        return copy(
            members = members.filterNot { it.id in gone }.map { it.copy(allowedSources = it.allowedSources - gone) },
            posts = posts.map { post ->
                if (post.mentions.none { it.memberId in gone }) post else post.copy(mentions = post.mentions.map {
                    if (it.memberId in gone) it.copy(state = DeliveryState.LEFT) else it
                })
            },
        ).syncTasks(leaving.map { it.taskId }.toSet())
    }

    internal suspend fun assign(
        taskId: String?, names: Map<String, String>, previous: Map<String, String?>,
        expected: Map<String, Pair<Long, Long>>, newTask: ProjectTask? = null, newProject: WorkProject? = null,
    ) {
        change { currentState ->
            val s = if (newTask == null) currentState else {
                val projects = if (newProject == null) currentState.projects else currentState.projects + newProject
                require(projects.any { it.id == newTask.projectId }) { context.getString(R.string.wp_changed) }
                currentState.copy(projects = projects, tasks = currentState.tasks + newTask)
            }
            val known = conversations.getActiveConversationSummaries(names.keys)
            for (key in names.keys - known.keys) {
                val id = Uuid.parse(key)
                require(chat.getConversationIfLoaded(id)?.newConversation == true) { "Conversation no longer exists." }
                chat.materializeConversation(id)
            }
            val summaries = if (known.size == names.size) known else conversations.getActiveConversationSummaries(names.keys)
            require(summaries.size == names.size) { "Conversation no longer exists." }
            require(summaries.all { (id, row) -> expected[id] == (row.generation to row.createAt) }) {
                context.getString(R.string.wp_changed)
            }
            if (taskId != null) s.task(taskId)
            val old = names.keys.mapNotNull { s.member(it) }
            val departing = old.filter { it.taskId != taskId }
            require(old.all {
                val row = summaries.getValue(it.conversationId)
                it.generation == row.generation && it.chatCreatedAt == row.createAt
            }) { context.getString(R.string.wp_changed) }
            require(names.keys.all { previous[it] == s.member(it)?.id }) { context.getString(R.string.wp_changed) }
            require(departing.none { chat.drawerConversationBusy(Uuid.parse(it.conversationId)) || awaitingTool(it) }) {
                context.getString(R.string.wp_move_busy)
            }
            val reduced = s.without(departing)
            if (taskId == null) {
                departing.forEach { chat.resetProjectContext(Uuid.parse(it.conversationId)) }
                return@change reduced
            }
            val members = reduced.members.filterNot { it.conversationId in names } + names.map { (id, name) ->
                val row = summaries.getValue(id)
                val current = reduced.member(id)
                if (current != null) current.copy(signature = name) else ProjectMember(
                    conversationId = id, generation = row.generation, chatCreatedAt = row.createAt, taskId = taskId, signature = name,
                    initialModelId = s.member(id)?.initialModelId,
                    initialCliEffort = s.member(id)?.initialCliEffort,
                )
            }
            val next = reduced.copy(members = members)
            next.team(taskId).forEach { next.checkSignature(taskId, it.signature, it.id) }
            departing.forEach { chat.resetProjectContext(Uuid.parse(it.conversationId)) }
            next.syncTasks(setOf(taskId))
        }
    }

    @kotlinx.serialization.Serializable
    internal data class NewChat(
        val signature: String,
        val duty: String,
        val brief: String,
        val assistantId: Uuid,
        val modelId: Uuid?,
        val workspaceId: Uuid?,
        val mode: CollaborationMode?,
        val start: Boolean,
        val cliEffort: String? = null,
    )

    internal suspend fun createChats(taskId: String, drafts: List<NewChat>): List<String> {
        val starts = mutableListOf<ProjectMember>()
        change { s ->
            s.task(taskId)
            val config = settings.settingsFlow.value
            val assignments = drafts.map { item ->
                val source = requireNotNull(config.getAssistantById(item.assistantId))
                require(source.enabled)
                require(item.modelId == null || config.findModelById(item.modelId) != null)
                val assistant = if (item.workspaceId == source.workspaceId) source else {
                    source.withWorkspace(item.workspaceId).copy(
                        id = Uuid.random(), name = "${source.name} · ${item.signature}",
                        avatar = if (source.avatar is Avatar.Image) Avatar.Dummy else source.avatar, background = null,
                    )
                }
                val mode = item.mode?.let { (source.collaboration ?: CollaborationConfig()).copy(mode = it) }
                val conversation = Conversation(
                    assistantId = assistant.id, title = item.signature, collaborationOverride = mode, messageNodes = emptyList(),
                    subagents = SubagentPolicy(genericToolEnabled = assistant.newChatGenericSubagentEnabled()),
                ).updateCurrentMessages(assistant.presetMessages)
                val member = ProjectMember(
                    conversationId = conversation.id.toString(), taskId = taskId, generation = conversation.generation,
                    chatCreatedAt = conversation.createAt.toEpochMilli(),
                    signature = item.signature, duty = item.duty, brief = item.brief, initialModelId = item.modelId?.toString(),
                    initialCliEffort = item.cliEffort.takeIf { item.modelId != null },
                )
                if (item.start) starts += member
                Triple(conversation, member, assistant.takeUnless { it.id == item.assistantId })
            }
            val next = s.copy(members = s.members + assignments.map { it.second })
            next.team(taskId).forEach { next.checkSignature(taskId, it.signature, it.id) }
            val copies = assignments.mapNotNull { it.third }
            if (copies.isNotEmpty()) settings.update { it.copy(assistants = it.assistants + copies) }
            assignments.forEach { conversations.insertConversation(it.first) }
            next.syncTasks(setOf(taskId))
        }
        val failed = mutableListOf<String>()
        for (m in starts) {
            try {
                start(m)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed.add(m.signature)
                progress(m.id, ProjectStatus.BLOCKED, context.getString(R.string.wp_failed), null, null)
            }
        }
        return failed
    }

    internal suspend fun saveRules(task: ProjectTask, members: List<ProjectMember>) {
        change { s ->
            val current = s.task(task.id)
            require(task.wakeLimit > 0 && (task.budget == null || task.budget > 0))
            val policies = members.associateBy { it.id }
            s.copy(
                tasks = s.tasks.map { if (it != current) it else it.copy(
                    policy = task.policy, pauseAuto = task.pauseAuto, wakeLimit = task.wakeLimit, budget = task.budget,
                ) },
                members = s.members.map { m ->
                    val policy = policies[m.id]
                    if (m.taskId != task.id || policy == null) m else m.copy(
                        maintain = policy.maintain, policy = policy.policy,
                        allowedSources = policy.allowedSources, sendTo = policy.sendTo,
                    )
                },
            )
        }
    }

    internal suspend fun awaitingTool(member: ProjectMember): Boolean {
        val id = Uuid.parse(member.conversationId)
        return chat.getConversationIfLoaded(id)?.hasPendingApproval ?: conversations.hasStoredPendingApprovals(id)
    }

    private fun ProjectState.paused(member: ProjectMember) =
        task(member.taskId).status == ProjectStatus.PAUSED || member.stopped || member.status == ProjectStatus.PAUSED ||
            chat.getMessageQueueStateIfLoaded(Uuid.parse(member.conversationId))?.paused == true

    private fun ProjectState.releaseReminders(team: List<ProjectMember>, reason: DeliveryState): ProjectState {
        val recipients = team.associateBy { it.id }
        return copy(posts = posts.map { post ->
            if (!post.active || post.mentions.none { it.state == reason && it.memberId in recipients }) post
            else post.copy(mentions = post.mentions.map { mention ->
                val recipient = recipients[mention.memberId]
                if (recipient == null || mention.state != reason) mention else {
                    mention.copy(state = if (paused(recipient)) DeliveryState.PAUSED else DeliveryState.PENDING, manual = false)
                }
            })
        })
    }

    internal fun toolApprovalFinished(id: Uuid) = resumeReminders(id, DeliveryState.APPROVAL)

    internal fun queueResumed(id: Uuid) = resumeReminders(id, DeliveryState.PAUSED)

    private fun resumeReminders(id: Uuid, reason: DeliveryState) {
        val member = state.value.member(id.toString()) ?: return
        scope.launch {
            try {
                change { s ->
                    val live = s.member(member.conversationId)?.takeIf { it.id == member.id } ?: return@change s
                    if (reason == DeliveryState.APPROVAL && awaitingTool(live)) return@change s
                    s.releaseReminders(listOf(live), reason)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (ex: Exception) {
                error.value = ex.message ?: ex.javaClass.simpleName
            }
        }
    }

    internal suspend fun plannedDelivery(
        state: ProjectState, task: ProjectTask, member: ProjectMember, actorId: String,
    ): DeliveryState = when {
        awaitingTool(member) -> DeliveryState.APPROVAL
        member.stopped || member.status == ProjectStatus.PAUSED || task.status == ProjectStatus.PAUSED -> DeliveryState.PAUSED
        !state.automatic(task, member, actorId) -> DeliveryState.PENDING
        member.chain >= task.wakeLimit -> DeliveryState.LIMITED
        else -> DeliveryState.APPROVED
    }

    private fun ProjectState.actor(id: String) = if (id == USER) null else members.first { it.id == id }

    internal suspend fun savePost(
        actorId: String, taskId: String, id: String?, expected: Long?, kind: PostKind,
        title: String, body: String, parentId: String?, recipients: Set<String>,
        reference: ProjectReference?, restore: ProjectPost? = null, toNames: Set<String> = emptySet(),
        expectedNames: Map<String, String>? = null,
    ): ProjectPost {
        val key = id ?: Uuid.random().toString()
        val next = change { s ->
            val actor = s.actor(actorId)
            val task = s.task(taskId)
            if (actor != null && actor.taskId != taskId) {
                require(taskId in actor.sendTo && s.task(actor.taskId).projectId == task.projectId &&
                    kind == PostKind.HANDOFF && parentId == null && id == null) { "Delivery not permitted." }
            }
            val old = if (id == null) null else s.posts.first { it.taskId == taskId && it.id == id }
            require(old?.revision == expected && (old == null || old.kind == kind && (old.active || restore != null && actor == null))) {
                "This item changed. Review the current version before saving."
            }
            require(kind == PostKind.HANDOFF || actor == null || actor.maintain) { "Only designated editors may change guidelines." }
            require(title.isNotBlank() && body.isNotBlank()) { "Title and body are required." }
            val board = s.board(taskId)
            if (kind == PostKind.BRIEF) require(parentId == null && board.none { it.kind == kind && it.id != key })
            if (parentId != null) {
                val parent = s.outline(taskId).first { it.post.id == parentId }
                require(parent.post.kind == PostKind.GUIDE && parentId != key && parent.parents.none { it.id == key }) {
                    "Choose an existing parent outside this branch."
                }
            }
            val members = s.team(taskId)
            require(recipients.all { target ->
                members.any { it.id == target && (expectedNames == null || expectedNames[target] == it.signature) }
            }) { if (actor == null) context.getString(R.string.wp_changed) else "The recipient has left." }
            val mentions = members.mapNotNull { member ->
                if (restore != null) {
                    return@mapNotNull restore.mentions.find { it.memberId == member.id }
                        ?.copy(state = DeliveryState.RESTORED, manual = false)
                }
                val before = old?.mentions.orEmpty().firstOrNull { it.memberId == member.id }
                val typed = expectedNames == null && mentions(body, member.signature) && (old == null || !mentions(old.body, member.signature))
                val removed = expectedNames == null && before != null && old != null &&
                    mentions(old.body, before.signature) && !mentions(body, before.signature)
                val selected = !removed && member.id in recipients || member.signature in toNames
                if (!selected && !typed || member.id == actorId && before == null) return@mapNotNull null
                ProjectMention(member.id, member.signature, plannedDelivery(s, task, member, actorId))
            } + (restore ?: old)?.mentions.orEmpty().filter {
                members.none { member -> member.id == it.memberId } && (restore != null || mentions(body, it.signature))
            }.map { it.copy(state = DeliveryState.LEFT) }
            val now = System.currentTimeMillis()
            val link = reference?.let { ref ->
                if (ref.versionId != null || ref.linkedVersionId != null) ref else {
                    val current = vault.state.value.entries.firstOrNull {
                        it.id == ref.entryId && vault.state.value.visible(it)
                    }?.versions?.lastOrNull()
                    ref.copy(linkedVersionId = current?.id)
                }
            }
            val post = ProjectPost(
                id = key, taskId = taskId, kind = kind, title = title, body = body, parentId = parentId,
                authorId = old?.authorId ?: actorId, author = old?.author ?: actor?.signature.orEmpty(),
                editorId = actorId, editor = actor?.signature.orEmpty(), revision = (old?.revision ?: 0) + 1,
                mentions = mentions, reference = link, createdAt = old?.createdAt ?: now, updatedAt = now,
            )
            if (reference != null) {
                if (actor != null && old?.reference != reference) require(vault.readable(actor.conversationId, reference.entryId)) {
                    "File unavailable."
                }
                if (reference.versionId != null) vault.protect(reference.entryId, reference.versionId, "project:${post.id}:${post.revision}")
            }
            val history = if (old == null) s.history else listOf(
                ProjectHistory(post = old, action = if (restore != null) "restore" else "edit", by = post.editor),
            ) + s.history
            s.copy(
                posts = if (old == null) s.posts + post else s.posts.map { if (it.id == key) post else it },
                history = history,
            )
        }
        if (restore == null) wakes.trySend(Unit)
        return next.posts.first { it.id == key }
    }

    internal fun mentions(body: String, signature: String): Boolean = mentionOffsets(body, signature).any()

    internal fun unmention(body: String, signature: String): String {
        val text = StringBuilder(body)
        mentionOffsets(body, signature).toList().asReversed().forEach { text.deleteCharAt(it) }
        return text.toString()
    }

    private fun mentionOffsets(body: String, signature: String) = sequence {
        val tag = "@$signature"
        var start = body.indexOf(tag)
        while (start >= 0) {
            val end = body.getOrNull(start + tag.length)
            if (end == null || end.isWhitespace() || end in "，。！？：、.,!?:;；)]）】") yield(start)
            start = body.indexOf(tag, start + tag.length)
        }
    }

    internal suspend fun withdraw(actorId: String, postId: String, expected: Long, done: Boolean): ProjectHistory {
        return change { s ->
            val actor = s.actor(actorId)
            val item = s.posts.first { it.id == postId && it.active && (actor == null || it.taskId == actor.taskId) }
            require(item.revision == expected) { "The item changed. Read the current version first." }
            require(item.kind == PostKind.HANDOFF || !done && (actor == null || actor.maintain))
            require(s.posts.none { it.active && it.parentId == postId }) { "Move child items before deleting this section." }
            val removed = item.copy(
                active = false, revision = item.revision + 1, updatedAt = System.currentTimeMillis(),
                editorId = actorId, editor = actor?.signature.orEmpty(), mentions = emptyList(),
            )
            s.copy(
                posts = s.posts.map { if (it.id == postId) removed else it },
                history = listOf(ProjectHistory(
                    post = item, action = if (done) "done" else "delete", by = removed.editor,
                )) + s.history,
            )
        }.history.first()
    }

    internal suspend fun restore(h: ProjectHistory, expected: Long) {
        val p = h.post
        val ref = p.reference
        if (ref?.versionId != null) {
            vault.locked {
                val library = vault.current
                require(library.entries.any { entry ->
                    entry.id == ref.entryId && library.visible(entry) && entry.versions.any { it.id == ref.versionId }
                }) { context.getString(R.string.wp_reference_lost) }
            }
        }
        val s = state.value
        savePost(
            USER, p.taskId, p.id, expected, p.kind, p.title, p.body,
            p.parentId?.takeIf { parent -> s.board(p.taskId).any { it.id == parent } },
            emptySet(),
            p.reference, restore = p,
        )
    }

    internal suspend fun reorder(id: String, delta: Int) {
        change { s ->
            val post = s.posts.first { it.active && it.id == id }
            val siblings = s.board(post.taskId).filter {
                it.parentId == post.parentId && (post.parentId != null || it.kind == post.kind)
            }
            val other = siblings.getOrNull(siblings.indexOf(post) + delta) ?: return@change s
            s.copy(posts = s.posts.map { when (it.id) { id -> other; other.id -> post; else -> it } })
        }
    }

    internal suspend fun approve(postId: String, revision: Long, memberId: String) {
        change { s ->
            val post = s.posts.first { it.id == postId && it.active && it.revision == revision }
            val recipient = s.team(post.taskId).first { it.id == memberId }
            require(post.mentions.any {
                it.memberId == memberId && it.state in setOf(
                    DeliveryState.PENDING, DeliveryState.PAUSED, DeliveryState.APPROVAL,
                    DeliveryState.LIMITED, DeliveryState.FAILED,
                )
            })
            s.copy(
                posts = s.posts.map { p ->
                    if (p != post) p else p.copy(mentions = p.mentions.map { target ->
                        if (target.memberId != memberId) target else target.copy(state = DeliveryState.APPROVED, manual = true)
                    })
                },
                members = s.members.map { if (it.id == memberId) recipient.copy(chain = 0) else it },
            )
        }
        wakes.trySend(Unit)
    }

    internal fun initialText(brief: String, duty: String) =
        brief.ifBlank { duty }.ifBlank { context.getString(R.string.wp_start_text) }

    internal suspend fun start(member: ProjectMember): DeliveryState {
        val snapshot = ready()
        val current = snapshot.members.first { it.id == member.id }
        require(initialText(current.brief, current.duty) == initialText(member.brief, member.duty) &&
            current.initialSent == member.initialSent) { context.getString(R.string.wp_changed) }
        val response = chat.startProjectTurn(
            current, initialText(current.brief, current.duty), true,
            ProjectTurn(taskId = current.taskId, taskName = snapshot.task(current.taskId).name),
        )
        check(response == DeliveryState.AWAKE || response == DeliveryState.QUEUED) { context.getString(R.string.wp_start_fail) }
        change { s -> s.copy(members = s.members.map {
            if (it.id != member.id) it else it.copy(
                status = if (it.status == current.status && response == DeliveryState.AWAKE) ProjectStatus.ACTIVE else it.status,
                initialSent = true, chain = 0, stopped = false, updatedAt = System.currentTimeMillis(),
            )
        }).syncTasks(setOf(member.taskId)).let { next ->
            next.releaseReminders(next.members.filter { it.id == member.id }, DeliveryState.PAUSED)
        } }
        return response
    }

    internal suspend fun userActivity(id: Uuid, stopped: Boolean) {
        val member = ready().member(id.toString()) ?: return
        if (!stopped && !member.stopped && member.chain == 0 && member.status != ProjectStatus.PENDING) return
        try {
            updateActivity(member.id, stopped)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (ex: Exception) {
            // Local bookkeeping must not block a user's normal send or stop.
            error.value = ex.message ?: ex.javaClass.simpleName
        }
    }

    private suspend fun updateActivity(memberId: String, stopped: Boolean) {
        change { s ->
            val member = s.members.firstOrNull { it.id == memberId } ?: return@change s
            val next = member.copy(
                stopped = stopped, chain = 0,
                status = if (!stopped && member.status == ProjectStatus.PENDING) ProjectStatus.ACTIVE else member.status,
            )
            s.copy(
                members = s.members.map { if (it.id == member.id) next else it },
                posts = if (!stopped) s.posts else s.posts.map { post ->
                    if (!post.active || post.taskId != member.taskId) post else post.copy(mentions = post.mentions.map { m ->
                        if (m.memberId == member.id && m.state in setOf(
                                DeliveryState.APPROVED, DeliveryState.AWAKE, DeliveryState.QUEUED,
                            )
                        ) m.copy(state = DeliveryState.PAUSED) else m
                    })
                },
            ).syncTasks(setOf(member.taskId)).let { updated ->
                if (stopped) updated else updated.releaseReminders(listOf(next), DeliveryState.PAUSED)
            }
        }
    }

    internal fun retryWake() { wakes.trySend(Unit) }

    private suspend fun deliverApproved() {
        if (error.value != null) return
        val approved = setOf(DeliveryState.APPROVED, DeliveryState.QUEUED)
        val keys = ready().posts.filter { it.active }.flatMap { p ->
            p.mentions.filter { it.state in approved }.map { it.memberId }
        }.distinct()
        for (id in keys) {
            val current = state.value
            val recipient = current.members.firstOrNull { it.id == id } ?: continue
            val task = current.task(recipient.taskId)
            val targets = current.board(task.id).mapNotNull { p ->
                p.mentions.firstOrNull { it.memberId == id && it.state in approved }?.let { p to it }
            }
            val allowed = targets.filter { (p, mention) ->
                mention.manual || current.automatic(task, recipient, p.editorId) && recipient.chain < task.wakeLimit
            }
            val launched = when {
                allowed.isEmpty() -> DeliveryState.PENDING
                recipient.stopped || recipient.status == ProjectStatus.PAUSED || task.status == ProjectStatus.PAUSED -> DeliveryState.PAUSED
                else -> try {
                    val ids = allowed.joinToString { it.first.id }
                    val numbers = current.outline(task.id).associate { it.post.id to it.number }
                    val turn = ProjectTurn(taskId = task.id, taskName = task.name, posts = allowed.map { (p, _) ->
                        ProjectTurn.Post(p.id, p.revision, p.title, p.author, number = numbers[p.id].orEmpty())
                    })
                    chat.startProjectTurn(recipient, context.getString(R.string.wp_notice, ids), false, turn) {
                        val latest = state.value
                        allowed.all { (p, target) ->
                            latest.posts.any { it == p } && (target.manual || latest.automatic(task, recipient, p.editorId))
                        } && latest.members.any { it == recipient } && latest.task(task.id) == task
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    DeliveryState.FAILED
                }
            }
            change { s ->
                val byId = targets.associateBy { it.first.id }
                s.copy(
                    posts = s.posts.map { post ->
                        val pair = byId[post.id] ?: return@map post
                        if (post.revision != pair.first.revision) post else post.copy(mentions = post.mentions.map {
                            if (it != pair.second) it else it.copy(state = if (pair in allowed) launched else DeliveryState.PENDING)
                        })
                    },
                    members = s.members.map { m ->
                        if (m.id != id || launched != DeliveryState.AWAKE) m else m.copy(
                            chain = if (allowed.any { it.second.manual }) 0 else m.chain + 1,
                            status = if (m.status == ProjectStatus.PENDING) ProjectStatus.ACTIVE else m.status,
                        )
                    },
                ).syncTasks(setOf(task.id))
            }
        }
    }
}
