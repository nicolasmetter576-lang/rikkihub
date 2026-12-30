package me.rerere.rikkihub.data.creator

import android.content.Context
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.encodeToStream
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.management.ports.ConversationCommandOp
import me.rerere.rikkihub.data.management.ports.ConversationRefStripOp
import me.rerere.rikkihub.data.management.ports.RefField
import me.rerere.rikkihub.data.management.ports.RefScope
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.localFileUrls
import me.rerere.rikkihub.data.mutation.ConversationCommandApplier
import me.rerere.rikkihub.data.mutation.ConversationCommandContext
import me.rerere.rikkihub.data.mutation.ConversationHostIds
import me.rerere.rikkihub.data.mutation.ConversationMutationCommand as Command
import me.rerere.rikkihub.data.mutation.ConversationVersion
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlin.uuid.Uuid

@Serializable
@ConsistentCopyVisibility
internal data class ConversationUndo private constructor(
    private val id: Uuid,
    private val change: Change,
) {
    @Serializable
    private sealed interface Change {
        @Serializable
        data class Created(val initial: Conversation) : Change

        @Serializable
        data class Deleted(val generation: Long, val subagents: SubagentPolicy, val archive: String) : Change

        @Serializable
        data object Restored : Change

        @Serializable
        data class Fields(val delta: ConfigurationDelta, val collaboration: Boolean = false) : Change

        @Serializable
        data class Reference(val field: RefField, val removed: Uuid) : Change

        @Serializable
        data class Selected(val node: Uuid, val message: Uuid) : Change

        @Serializable
        data class Added(val node: Uuid, val message: Uuid, val text: String, val previous: Uuid?) : Change

        @Serializable
        data class Removed(
            val archive: String,
            val index: Int,
            val preceding: Uuid?,
            val following: Uuid?,
            val candidateIndex: Int?,
            val reselect: Boolean,
        ) : Change
    }

    companion object {
        suspend fun capture(
            context: Context, conversations: ConversationRepository, op: ConversationCommandOp, folder: File,
        ): ConversationUndo = withContext(Dispatchers.IO) {
            val id = Uuid.parse(op.conversationId)
            val ids = op.hostIds
            suspend fun tree() = checkNotNull(conversations.managedTree(id))
            suspend fun row() = checkNotNull(conversations.managedRow(id))
            suspend fun node(key: String) = tree().messageNodes.first { it.id.toString() == key }
            suspend fun removed(nodeId: String, messageId: String?): Change.Removed {
                val conversation = tree()
                val nodes = conversation.messageNodes
                val index = nodes.indexOfFirst { it.id.toString() == nodeId }
                val original = nodes[index]
                val candidate = messageId?.let { key -> original.messages.indexOfFirst { it.id.toString() == key } }
                val saved = if (candidate == null) original else original.copy(
                    messages = listOf(original.messages[candidate]), selectIndex = 0,
                )
                return Change.Removed(
                    archive(context, folder, Conversation(id, conversation.assistantId, messageNodes = listOf(saved))),
                    index, nodes.getOrNull(index - 1)?.id, nodes.getOrNull(index + 1)?.id,
                    candidate, original.selectIndex == candidate,
                )
            }
            val change = when (val command = op.command) {
                is Command.CreateOrdinaryConversation -> Change.Created(ConversationCommandApplier.create(
                    command, ids, plannedReferences(command.assistantId, command.folderId,
                        command.modeInjectionIds, command.lorebookIds, command.diceIds),
                ))
                Command.SoftDelete -> {
                    val current = tree()
                    val archive = archive(context, folder, current)
                    val actions = File(context.noBackupFilesDir, "configuration-results/$id")
                    // The current conversation's undo folder is inside its own results.
                    if (!folder.startsWith(actions)) {
                        val saved = folder.resolve(archive).resolve("results")
                        for (record in actions.listFiles().orEmpty()) {
                            if (record.extension != "cfg" || !record.isFile) continue
                            record.copyTo(saved.resolve(record.name))
                            val payload = actions.resolve(record.nameWithoutExtension)
                            if (payload.isDirectory) WorkspaceSafeDelete.copyTreeNoFollow(
                                payload, saved.resolve(payload.name), skipRelativePrefixes = emptySet(),
                            )
                        }
                    }
                    Change.Deleted(current.generation, current.subagents, archive)
                }
                Command.Restore -> Change.Restored
                is Command.PatchMetadata, is Command.SetCollaboration -> {
                    val current = row()
                    val patch = command as? Command.PatchMetadata
                    val after = ConversationCommandApplier.apply(current, command, ids, plannedReferences(
                        patch?.moveToAssistantId, patch?.folderId, patch?.modeInjectionIds, patch?.lorebookIds,
                        patch?.diceIds, patch?.characterId,
                    )).conversation
                    Change.Fields(ConfigurationDelta.between(
                        JsonInstant.encodeToJsonElement(current), JsonInstant.encodeToJsonElement(after),
                    ), command is Command.SetCollaboration)
                }
                is Command.AppendPlainMessage -> Change.Added(
                    Uuid.parse(ids.nodeIds.single()), Uuid.parse(ids.messageIds.single()),
                    command.parts.joinToString("\n") { (it as Command.PlainPart.Text).text }, null,
                )
                is Command.EditPlainTextAsNewCandidate -> Change.Added(
                    Uuid.parse(command.nodeId), Uuid.parse(ids.messageIds.single()), command.text,
                    node(command.nodeId).currentMessage.id,
                )
                is Command.SelectCandidate -> Change.Selected(Uuid.parse(command.nodeId), node(command.nodeId).currentMessage.id)
                is Command.DeleteCandidate -> removed(command.nodeId, command.messageId)
                is Command.PruneNode -> removed(command.nodeId, null)
            }
            ConversationUndo(id, change)
        }

        // Dry-run the same transformation the planner validated. ChatService resolves the live references at commit.
        private fun plannedReferences(
            assistant: String?, folder: String?, modes: Set<String>?, books: Set<String>?, dice: Set<String>?,
            character: String? = null,
        ) = ConversationCommandContext(
            setOfNotNull(assistant?.let(Uuid::parse)), setOfNotNull(folder?.let(Uuid::parse)),
            modes.orEmpty().mapTo(mutableSetOf(), Uuid::parse), books.orEmpty().mapTo(mutableSetOf(), Uuid::parse),
            setOfNotNull(character?.let(Uuid::parse)), dice.orEmpty().mapTo(mutableSetOf(), Uuid::parse),
        )

        suspend fun captureReferences(
            conversations: ConversationRepository, op: ConversationRefStripOp,
        ): List<ConversationUndo> {
            val targets = when (val scope = op.scope) {
                is RefScope.ByIds -> scope.ids.toSet()
                RefScope.AllOrdinary -> null
            }
            val removed = Uuid.parse(op.removedId)
            return conversations.referenceRows().mapNotNull { row ->
                if (targets != null && row.id !in targets) return@mapNotNull null
                val field = when (op.field) {
                    RefField.MODE_INJECTION_IDS -> row.modeInjectionIds
                    RefField.LOREBOOK_IDS -> row.lorebookIds
                }
                if (removed !in JsonInstant.decodeFromString<Set<Uuid>>(field)) return@mapNotNull null
                ConversationUndo(Uuid.parse(row.id), Change.Reference(op.field, removed))
            }
        }

        private fun archive(context: Context, folder: File, value: Conversation): String {
            val dir = folder.resolve(Uuid.random().toString())
            check(dir.mkdirs()) { "Cannot save conversation for undo" }
            dir.resolve("chat.json").outputStream().use { output ->
                JsonInstant.encodeToStream(value, output)
                output.fd.sync()
            }
            val upload = context.filesDir.resolve(FileFolders.UPLOAD).canonicalFile
            for (url in value.localFileUrls()) {
                val file = url.toUri().path?.let(::File) ?: continue
                if (file.parentFile?.canonicalFile != upload || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) continue
                val copy = dir.resolve("upload").resolve(file.name)
                if (!copy.exists()) file.copyTo(copy)
            }
            return dir.name
        }
    }

    suspend fun editedCreation(conversations: ConversationRepository): Boolean = when (val action = change) {
        is Change.Created -> conversations.managedTree(id)?.let { it.deletedAt == null && !action.matches(it) } == true
        is Change.Added -> conversations.managedTree(id)?.takeIf { it.deletedAt == null }
            ?.messageNodes?.find { it.id == action.node }?.messages?.find { it.id == action.message }
            ?.let { it.parts != listOf(UIMessagePart.Text(action.text)) } == true
        else -> false
    }

    suspend fun restore(
        context: Context, chat: ChatService, conversations: ConversationRepository, folder: File, confirmed: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val row = conversations.managedRow(id)
        suspend fun read(name: String): Conversation {
            val dir = folder.resolve(name)
            val saved = dir.resolve("chat.json").inputStream().use { JsonInstant.decodeFromStream<Conversation>(it) }
            val paths = chat.restoreConfigurationUploads(context.filesDir, dir.resolve("upload"), saved.localFileUrls())
            if (paths.isEmpty()) return saved
            return saved.copy(messageNodes = saved.messageNodes.map { node ->
                node.copy(messages = node.messages.map { message ->
                    message.copy(parts = message.parts.map { it.relocate(paths) })
                })
            })
        }
        when (val action = change) {
            is Change.Created, Change.Restored -> {
                if (row == null || row.deletedAt != null) return@withContext true
                if (!confirmed && editedCreation(conversations)) return@withContext false
                chat.applyConversationCommand(id, ConversationVersion(0, row.generation, row.revision),
                    "config:remove:${Uuid.random()}", Command.SoftDelete, ConversationHostIds())
            }
            is Change.Deleted -> {
                if (row == null) {
                    val original = read(action.archive).copy(subagents = action.subagents, generation = action.generation + 2)
                    val results = folder.resolve(action.archive).resolve("results")
                    val actions = File(context.noBackupFilesDir, "configuration-results/$id")
                    if (results.isDirectory && !actions.exists()) Files.move(results.toPath(), actions.toPath())
                    chat.restoreConfigurationConversation(id, missing = original) { it }
                } else if (row.deletedAt != null) {
                    chat.restoreConversation(id, row.generation)
                }
            }
            else -> {
                if (row == null || row.deletedAt != null) return@withContext true
                val removed = if (action is Change.Removed) read(action.archive).messageNodes.single() else null
                try {
                    chat.restoreConfigurationConversation(id, collaboration = action is Change.Fields && action.collaboration) {
                        apply(it, removed, confirmed)
                    }
                } catch (_: ConfigurationDelta.EditedCreation) {
                    return@withContext false
                }
            }
        }
        true
    }

    @Suppress("DEPRECATION")
    private fun UIMessagePart.relocate(paths: Map<String, String>): UIMessagePart {
        fun rewrite(raw: String): String = paths.entries.fold(raw) { text, (old, new) -> text.replace(old, new) }
        fun remap(value: JsonElement) = JsonInstant.parseToJsonElement(rewrite(value.toString()))
        return when (this) {
            is UIMessagePart.Image -> copy(url = paths[url] ?: url)
            is UIMessagePart.Audio -> copy(url = paths[url] ?: url)
            is UIMessagePart.Video -> copy(url = paths[url] ?: url)
            is UIMessagePart.Document -> copy(url = paths[url] ?: url)
            is UIMessagePart.Tool -> copy(input = rewrite(input), output = output.map { it.relocate(paths) })
            is UIMessagePart.ServerTool -> copy(input = input?.let(::remap), output = output?.let(::remap))
            is UIMessagePart.ToolCall -> copy(arguments = rewrite(arguments))
            is UIMessagePart.ToolResult -> copy(content = remap(content))
            is UIMessagePart.Text, is UIMessagePart.Notice, is UIMessagePart.Reasoning, UIMessagePart.Search -> this
        }
    }

    private fun Change.Created.matches(current: Conversation): Boolean {
        val nodes = current.messageNodes.mapIndexed { index, node ->
            val expected = initial.messageNodes.getOrNull(index)?.messages?.single() ?: return false
            val message = node.messages.singleOrNull() ?: return false
            node.copy(messages = listOf(message.copy(createdAt = expected.createdAt)))
        }
        // A new conversation carries its initial switch, while subsequent edits advance the policy revision.
        return current.copy(
            messageNodes = nodes, revision = 0, generation = 0, updateAt = initial.updateAt,
            subagents = current.subagents.copy(genericToolEnabled = null),
        ) == initial
    }

    private fun apply(current: Conversation, removed: MessageNode?, confirmed: Boolean): Conversation {
        val nodes = current.messageNodes
        fun MessageNode.select(message: Uuid?) = copy(
            selectIndex = messages.indexOfFirst { it.id == message }.takeIf { it >= 0 } ?: selectIndex.coerceAtMost(messages.lastIndex),
        )
        return when (val action = change) {
            is Change.Fields -> {
                val original = JsonInstant.encodeToJsonElement(current.copy(messageNodes = emptyList()))
                JsonInstant.decodeFromJsonElement<Conversation>(action.delta.restore(original, confirmed = true)).copy(
                    messageNodes = nodes, revision = current.revision, generation = current.generation,
                    subagents = current.subagents,
                )
            }
            is Change.Reference -> when (action.field) {
                RefField.MODE_INJECTION_IDS -> current.copy(modeInjectionIds = current.modeInjectionIds + action.removed)
                RefField.LOREBOOK_IDS -> current.copy(lorebookIds = current.lorebookIds + action.removed)
            }
            is Change.Selected -> current.copy(messageNodes = nodes.map {
                if (it.id == action.node) it.select(action.message) else it
            })
            is Change.Added -> current.copy(messageNodes = nodes.mapNotNull { node ->
                if (node.id != action.node) return@mapNotNull node
                val added = node.messages.firstOrNull { it.id == action.message } ?: return@mapNotNull node
                if (!confirmed && added.parts != listOf(UIMessagePart.Text(action.text))) throw ConfigurationDelta.EditedCreation()
                val remaining = node.messages.filterNot { it.id == added.id }
                if (remaining.isEmpty()) null else node.copy(messages = remaining)
                    .select(action.previous ?: node.currentMessage.id)
            })
            is Change.Removed -> {
                val saved = checkNotNull(removed)
                val updated = nodes.toMutableList()
                val index = nodes.indexOfFirst { it.id == saved.id }
                if (index < 0) {
                    val position = nodes.indexOfFirst { it.id == action.following }.takeIf { it >= 0 }
                        ?: nodes.indexOfFirst { it.id == action.preceding }.takeIf { it >= 0 }?.plus(1)
                        ?: action.index.coerceAtMost(nodes.size)
                    updated.add(position, saved)
                } else {
                    val live = nodes[index]
                    val versions = live.messages.toMutableList()
                    saved.messages.forEachIndexed { i, message ->
                        if (versions.none { it.id == message.id }) versions.add((action.candidateIndex ?: i).coerceAtMost(versions.size), message)
                    }
                    updated[index] = live.copy(messages = versions)
                        .select(if (action.reselect) saved.currentMessage.id else live.currentMessage.id)
                }
                current.copy(messageNodes = updated)
            }
            is Change.Created, is Change.Deleted, Change.Restored -> error("Conversation lifecycle changes restore the row directly")
        }
    }
}
