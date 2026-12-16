package me.rerere.rikkihub.data.projects

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

internal const val USER = "user"

@Serializable
enum class ProjectStatus { PENDING, ACTIVE, WAITING, BLOCKED, REVIEW, COMPLETED, PAUSED }

@Serializable
enum class PostKind { BRIEF, GUIDE, HANDOFF }

@Serializable
enum class WakePolicy { INHERIT, MANUAL, AUTO, ALLOW_LIST }

@Serializable
enum class DeliveryState { PENDING, APPROVED, QUEUED, AWAKE, DELIVERED, LEFT, PAUSED, APPROVAL, LIMITED, FAILED }

@Serializable
data class WorkProject(
    val id: String = Uuid.random().toString(),
    val name: String,
    val description: String = "",
    val tags: List<String> = emptyList(),
    val pinned: Boolean = false,
    val starred: Boolean = false,
    val archived: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class ProjectTask(
    val id: String = Uuid.random().toString(),
    val projectId: String,
    val name: String,
    val description: String = "",
    val progress: String = "",
    val status: ProjectStatus = ProjectStatus.PENDING,
    val done: Long? = null,
    val total: Long? = null,
    val requestedBy: String? = null,
    val tags: List<String> = emptyList(),
    val pinned: Boolean = false,
    val starred: Boolean = false,
    val archived: Boolean = false,
    val policy: WakePolicy = WakePolicy.INHERIT,
    val pauseAuto: Boolean = false,
    val wakeLimit: Int = 3,
    val budget: Int? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class ProjectMember(
    // Every new assignment gets a fresh identity, even after returning to the same task.
    val id: String = Uuid.random().toString(),
    val conversationId: String,
    val generation: Long,
    val chatCreatedAt: Long? = null,
    val taskId: String,
    val signature: String,
    val duty: String = "",
    val initialModelId: String? = null,
    val brief: String = "",
    val status: ProjectStatus = ProjectStatus.PENDING,
    val progress: String = "",
    val done: Long? = null,
    val total: Long? = null,
    val maintain: Boolean = false,
    val policy: WakePolicy = WakePolicy.INHERIT,
    val allowedSources: Set<String> = emptySet(),
    val sendTo: Set<String> = emptySet(),
    val chain: Int = 0,
    val stopped: Boolean = false,
    val seen: Map<String, String> = emptyMap(),
    val updatedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class ProjectMention(
    val memberId: String,
    val signature: String,
    val state: DeliveryState,
    val manual: Boolean = false,
) {
    val needsApproval get() = state == DeliveryState.PENDING || state == DeliveryState.LIMITED || state == DeliveryState.FAILED
}

@Serializable
data class ProjectReference(val entryId: String, val versionId: String? = null, val linkedVersionId: String? = null)

@Serializable
data class ProjectPost(
    val id: String = Uuid.random().toString(),
    val taskId: String,
    val kind: PostKind,
    val title: String,
    val body: String,
    val parentId: String? = null,
    val authorId: String = USER,
    val author: String = "",
    val editorId: String = USER,
    val editor: String = "",
    val revision: Long = 1,
    val active: Boolean = true,
    val mentions: List<ProjectMention> = emptyList(),
    val reference: ProjectReference? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
)

@Serializable
data class ProjectHistory(
    val id: String = Uuid.random().toString(),
    val post: ProjectPost,
    val action: String,
    val by: String,
    val time: Long = System.currentTimeMillis(),
)

@Serializable
data class ProjectState(
    val projects: List<WorkProject> = emptyList(),
    val tasks: List<ProjectTask> = emptyList(),
    val members: List<ProjectMember> = emptyList(),
    val posts: List<ProjectPost> = emptyList(),
    val history: List<ProjectHistory> = emptyList(),
    val defaultAuto: Boolean = false,
    val restoreStamp: String = "",
) {
    val pendingCount: Int get() = tasks.count { it.status == ProjectStatus.REVIEW || it.requestedBy != null } +
        posts.filter { it.active }.sumOf { post -> post.mentions.count { it.needsApproval } }

    fun member(conversationId: String) = members.firstOrNull { it.conversationId == conversationId }
    fun task(id: String) = tasks.first { it.id == id }
    fun team(taskId: String) = members.filter { it.taskId == taskId }
    fun board(taskId: String) = posts.filter { it.taskId == taskId && it.active }

    internal fun automatic(task: ProjectTask, recipient: ProjectMember, author: String): Boolean {
        if (task.pauseAuto || task.archived || task.status == ProjectStatus.PAUSED || task.status == ProjectStatus.COMPLETED ||
            projects.any { it.id == task.projectId && it.archived }
        ) return false
        return when (recipient.policy) {
            WakePolicy.ALLOW_LIST -> author in recipient.allowedSources
            WakePolicy.MANUAL -> false
            WakePolicy.AUTO -> true
            WakePolicy.INHERIT -> task.policy == WakePolicy.AUTO || (task.policy == WakePolicy.INHERIT && defaultAuto)
        }
    }

    internal fun syncTasks(ids: Set<String>): ProjectState = copy(tasks = tasks.map { task ->
        if (task.id !in ids || task.status in setOf(ProjectStatus.COMPLETED, ProjectStatus.PAUSED)) return@map task
        val people = team(task.id)
        val status = when {
            people.isNotEmpty() && people.all { it.status == ProjectStatus.COMPLETED } -> ProjectStatus.REVIEW
            task.status == ProjectStatus.REVIEW -> ProjectStatus.ACTIVE
            task.status == ProjectStatus.PENDING && people.any { it.status != ProjectStatus.PENDING } -> ProjectStatus.ACTIVE
            else -> task.status
        }
        task.copy(
            status = status, updatedAt = System.currentTimeMillis(),
            requestedBy = task.requestedBy?.takeIf { who -> people.any { it.id == who } },
        )
    })

    internal fun outline(taskId: String): List<BoardItem> {
        val active = board(taskId)
        val groups = active.groupBy { it.parentId }
        val roots = groups[null].orEmpty()
        return buildList {
            fun addPart(post: ProjectPost, number: String, parents: List<ProjectPost>) {
                val children = groups[post.id].orEmpty()
                add(BoardItem(post, number, parents, children.size))
                children.forEachIndexed { i, child -> addPart(child, "$number.${i + 1}", parents + post) }
            }
            roots.filter { it.kind == PostKind.BRIEF }.forEach { addPart(it, "", emptyList()) }
            roots.filter { it.kind == PostKind.GUIDE }.forEachIndexed { i, p -> addPart(p, (i + 1).toString(), emptyList()) }
            roots.filter { it.kind == PostKind.HANDOFF }.forEachIndexed { i, p -> addPart(p, (i + 1).toString(), emptyList()) }
        }
    }
}

internal data class BoardItem(
    val post: ProjectPost,
    val number: String,
    val parents: List<ProjectPost>,
    val childCount: Int,
) {
    val unfiled get() = post.kind == PostKind.HANDOFF && parents.isEmpty()
}
