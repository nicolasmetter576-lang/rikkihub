package me.rerere.rikkihub.service

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.ai.tavern.PreparedTurn
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AgyArchive
import me.rerere.rikkihub.data.cli.AgyContents
import me.rerere.rikkihub.data.cli.AgyProfileStore.Companion.TranscriptCursor
import me.rerere.rikkihub.data.cli.AgyProfileStore.Companion.TranscriptDelta
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyPromptTemplate
import me.rerere.rikkihub.data.cli.AgyReconstruction
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MemoryFile
import me.rerere.rikkihub.data.sync.PendingRestore
import okio.utf8Size
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

internal class ContextRun(
    val conversationId: Uuid,
    val role: String,
    val source: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ContextRun>
    internal val started = System.nanoTime()
    val archiveEpoch = if (source == "agy") ContextJournal.archiveEpoch(conversationId) else null
    val id = Uuid.random().toString()
    val requestCount = java.util.concurrent.atomic.AtomicInteger()

    fun add(kind: String, title: String, text: String, source: String = "", failed: Boolean = false) =
        ContextJournal.append(this, kind, title, text, source, failed)

    fun bind(messageId: String) = ContextJournal.bind(this, messageId)
    fun finish() = ContextJournal.finish(this)

    fun usage(used: Long?, window: Long?, model: String?, threshold: Int? = null) =
        ContextJournal.usage(conversationId, role, used, window, model, started, threshold)

    fun recordInput(message: UIMessage, draft: List<UIMessagePart>?) {
        val finalText = message.toRawText()
        val original = draft?.filterIsInstance<UIMessagePart.Text>()?.joinToString("\n") { it.text }
        if (original != null && finalText != original) {
            add("template", "USER", original, "input")
        }
        val headline = finalText.take(96).lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        add("message", headline.ifEmpty { "USER" }, finalText, message.id.toString())
        DiceRecord.of(message).orEmpty().forEach { die ->
            add("dice", die.name, "${die.roll} → ${die.value}\n${die.text}", die.position.name)
        }
    }

    private val linked = ConcurrentHashMap.newKeySet<String>()

    fun addSource(kind: String, title: String, text: String, key: String, original: String, origin: String, tokens: Int? = null) {
        if (!linked.add(key)) return
        if (text.isBlank()) {
            if (original.isNotBlank()) add(kind, "未带入 · excluded · $title", "", origin)
            return
        }
        val link = ContextSourceLink(kind, key, origin, tokens)
        add("source_text", title, text, Json.encodeToString(ContextSourceLink.serializer(), link))
    }

    private var candidates: List<ContextSection> = emptyList()
    private var originalMessages: Map<Uuid, UIMessage> = emptyMap()

    fun recordTurn(turn: PreparedTurn, originals: List<UIMessage> = emptyList(), memory: List<MemoryFile> = emptyList(),
                   memoryId: String = "", assistantId: String = "") {
        val sections = runCatching { turn.contextSources() }.getOrElse {
            add("error", "无法读取提示词来源", it.javaClass.simpleName, "RikkiHub", failed = true)
            return
        }
        originalMessages = originals.associateBy { it.id }
        candidates = buildList {
            for (section in sections) {
                if (section.omitted != null) {
                    this@ContextRun.add(section.kind, "未带入 · ${section.omitted} · ${section.title}", "", section.origin ?: section.source.take(160))
                } else if (section.temporaryKey != null) add(section)
            }
            for (file in memory) {
                if (file.path != MemoryFile.PROFILE_PATH && file.path != MemoryFile.PREFERENCES_PATH) continue
                add(ContextSection("memory", file.path, file.promptContent.trim(), origin = "memory/$assistantId",
                    temporaryKey = file.temporaryKey(memoryId)))
            }
        }
    }

    // Record only projected text still present at dispatch. Never copy a skipped candidate into the journal.
    fun recordDispatch(messages: List<UIMessage>, system: String = "", wire: String? = null) {
        if (candidates.isEmpty() && originalMessages.isEmpty()) return
        val sent = messages.map { it.inspectionText() } + system
        fun included(text: String) = wire == null || text in wire || JsonPrimitive(text).toString().removeSurrounding("\"") in wire
        for (section in candidates) {
            val key = section.temporaryKey ?: continue
            if (section.text.isNotBlank() && sent.any { section.text in it } && included(section.text)) {
                addSource(section.kind, section.title, section.text, key, section.text, section.origin.orEmpty(), section.tokens)
            }
        }
        for (message in messages) {
            val original = originalMessages[message.id] ?: continue
            if (original.isSynthetic || original.isContextCheckpoint || original.parts.any(me.rerere.rikkihub.data.cli.AcpParts::isLocalCommand)) continue
            val origin = "message/${message.id}"
            val slots = message.sourceSlots
            message.parts.forEachIndexed { index, part ->
                val slot = if (slots == null) index else slots.getOrNull(index) ?: return@forEachIndexed
                val old = original.parts.getOrNull(slot)
                if (part is UIMessagePart.Text && old is UIMessagePart.Text && included(part.text)) {
                    addSource("history", message.role.name, part.text, "$origin/$slot", old.text, origin,
                        if (message.parts.size == 1) message.estimatedTokens() else null)
                } else if (part is UIMessagePart.Tool && old is UIMessagePart.Tool && old.canProjectResult() && part.toolCallId == old.toolCallId) {
                    part.output.forEachIndexed { offset, value ->
                        val saved = old.output.getOrNull(offset)
                        if (value is UIMessagePart.Text && saved is UIMessagePart.Text && included(value.text)) {
                            addSource("tool_result", part.toolName, value.text, original.outputKey(slot, old, offset), saved.text, origin)
                        }
                    }
                }
            }
        }
    }

}

/** Only the managed AGY main chat displays the bridged name. Other roles edit the raw tool name. */
internal fun ContextEdit.sharedToolChanges(
    targetRole: String,
    disabled: Set<String>,
    cli: ConversationCliSession?,
): Set<String> {
    val managed = cli?.agentId == CliAgent.AGY && (cli.usesSharedWorkspace ||
        cli.profileMode != AgyProfileMode.RAW_AGY && (cli.profileMode != null || cli.acpSessionId == null))
    val raw = BuiltinToolIds.COORDINATE
    val wire = AcpLocalBridge.NATIVE_PREFIX + raw
    fun project(names: Set<String>) = when {
        !managed -> names
        role == "main" && wire in names -> names - wire + raw
        targetRole == "main" && raw in names -> names - raw + wire
        else -> names
    }
    return (disabled - project(previous.disabledTools - policy.disabledTools)) +
        project(policy.disabledTools - previous.disabledTools)
}

/** Separate from Room exports. All writes, eviction and pinning share a FIFO, never the provider's I/O thread. */
internal object ContextJournal {
    @Serializable
    private data class Options(
        val enabled: Boolean = false,
        val archive: Boolean = false,
        val off: Set<String> = emptySet(),
        val capacityMiB: Int = 512,
        val policies: Map<String, ContextPolicy> = emptyMap(),
        val clearedMessages: Map<String, Set<String>> = emptyMap(),
        val replyRestore: String? = null,
    )

    @Serializable
    private data class ReplyRestore(val id: String, val chats: Set<String>)

    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "context-journal") }
    private val io = executor.asCoroutineDispatcher()
    private val reads = Dispatchers.IO.limitedParallelism(2)
    private val queued = AtomicLong()
    private const val MAX_BYTES = 48L * 1024 * 1024
    private const val CHUNK_CHARS = 16 * 1024
    private const val MIN_SECTION_CHARS = 2 * 1024
    private val meters = ConcurrentHashMap<String, ContextMeter>()
    private val lastObservation = mutableMapOf<String, Long>()
    private val pendingMeters = ConcurrentHashMap<String, Pair<Long, ContextMeter>>()
    private val codec = Json { ignoreUnknownKeys = true }
    private lateinit var root: File
    private lateinit var filesDir: File
    private val journalFile by lazy { File(root, "journal.db") }
    private val walFile by lazy { File(root, "journal.db-wal") }
    private val optionsFile by lazy { AtomicFile(File(root, "options.json")) }
    @Volatile private var options = Options()
    @Volatile private var consentEpoch = 0L
    private val optOutChanges = ConcurrentHashMap<String, Long>()
    private val preparingForks = ConcurrentHashMap.newKeySet<String>()

    fun archiveEpoch(conversationId: Uuid): Long? {
        if (!options.archive || !enabled(conversationId)) return null
        return maxOf(consentEpoch, optOutChanges[conversationId.toString()] ?: 0L)
    }

    fun globalArchiveEpoch(): Long? {
        if (!options.archive || !options.enabled) return null
        return consentEpoch
    }

    private val scratch get() = File(root, "archive-copy")
    @Volatile private var failure: String? = null
    val changes = MutableStateFlow(0L)
    val overrideCount = MutableStateFlow(0)
    val changedSources = MutableStateFlow<Map<TemporarySelection, String>>(emptyMap())

    // The next eligible assembly refreshes this in-memory view. It is never used to build a request.
    fun observedSource(policy: ContextPolicy, key: String, rule: TemporaryContext, text: String) {
        val owner = options.policies.entries.firstOrNull { it.value === policy }?.key ?: return
        val id = Uuid.parseOrNull(owner.substringBefore('/')) ?: return
        val entry = TemporarySelection(id, owner.substringAfter('/'), key, rule)
        changedSources.update { observed ->
            when {
                options.policies[owner] !== policy -> observed
                text == rule.original -> observed - entry
                text == observed[entry] -> observed
                else -> observed + (entry to text)
            }
        }
    }

    fun overrides(): List<TemporarySelection> = options.policies.flatMap { (owner, policy) ->
        val id = Uuid.parseOrNull(owner.substringBefore('/')) ?: return@flatMap emptyList()
        policy.temporary.map { (key, rule) -> TemporarySelection(id, owner.substringAfter('/'), key, rule) }
    }

    fun preferences(conversationId: Uuid?): ContextPreferences = options.let {
        ContextPreferences(it.enabled, conversationId?.toString() in it.off, it.capacityMiB,
            journalFile.length() + walFile.length(), failure, it.archive)
    }
    private var database: SQLiteDatabase? = null

    fun replyRestoreDirectory(context: Context) = File(context.noBackupFilesDir, "context-journal/reply-restore")

    fun prepareReplyRestore(context: Context, chats: Set<String>): () -> Unit {
        val directory = replyRestoreDirectory(context)
        val journal = directory.parentFile
        if (!File(journal, "options.json").exists() && !File(journal, "options.json.bak").exists()) return {}
        // PendingRestore stashes this directory before the install hook. An empty original
        // lets a failed first restore roll the new scope back too.
        check(directory.isDirectory || directory.mkdirs())
        val restore = ReplyRestore(Uuid.random().toString(), chats)
        return {
            check(directory.isDirectory || directory.mkdirs())
            PendingRestore.writeDurably(File(directory, "scope.json"), codec.encodeToString(restore))
        }
    }

    private fun Options.forRestoredReplies(restore: ReplyRestore): Options {
        if (replyRestore == restore.id) return this
        val kept = policies.toMutableMap()
        for (id in restore.chats) {
            val key = "$id/main"
            val policy = kept[key] ?: continue
            val local = policy.copy(
                excluded = emptySet(),
                corrections = emptyMap(),
                invalidated = emptySet(),
                temporary = policy.temporary.filterKeys { !it.startsWith("message/") },
            )
            if (local == ContextPolicy()) kept.remove(key) else kept[key] = local
        }
        return copy(policies = kept, clearedMessages = clearedMessages - restore.chats, replyRestore = restore.id)
    }

    fun install(context: Context) {
        filesDir = context.filesDir
        root = File(context.noBackupFilesDir, "context-journal")
        if (!root.exists()) return
        if (scratch.exists()) enqueue { scratch.deleteRecursively() }
        if (optionsFile.baseFile.exists() || File(root, "options.json.bak").exists()) {
            runCatching { options = codec.decodeFromString<Options>(optionsFile.readFully().decodeToString()) }
                .onFailure { failure = "settings" }
        }
        // The scope survives a crash between database commit and journal startup. Mark it in
        // the same atomic write as the reset so a retry cannot erase later manual edits.
        val scope = File(replyRestoreDirectory(context), "scope.json")
        if (scope.isFile && failure != "settings") {
            runCatching {
                val next = options.forRestoredReplies(codec.decodeFromString(scope.readText()))
                if (next !== options) {
                    options = next
                    save(next)
                }
                scope.delete()
            }.onFailure { failure = "settings" }
        }
        overrideCount.value = options.policies.values.sumOf { it.temporary.size }
        if (journalFile.exists()) enqueue {
            db().rawQuery("SELECT key, value FROM meters", null).use { rows ->
                while (rows.moveToNext()) {
                    val key = rows.getString(0)
                    val meter = codec.decodeFromString<ContextMeter>(rows.getString(1))
                    if (!key.endsWith("/companion") || meter.basis == "agy") meters[key] = meter
                }
            }
            changes.update { it + 1 }
        }
    }

    private fun save(next: Options) {
        root.mkdirs()
        val bytes = codec.encodeToString(Options.serializer(), next).encodeToByteArray()
        val stream = optionsFile.startWrite()
        try {
            stream.write(bytes)
            optionsFile.finishWrite(stream)
        } catch (e: Exception) {
            optionsFile.failWrite(stream)
            throw e
        }
        if (options.archive != next.archive || options.enabled != next.enabled) {
            consentEpoch = System.nanoTime()
            optOutChanges.clear()
        } else if (options.off != next.off) {
            val now = System.nanoTime()
            for (id in (options.off - next.off) + (next.off - options.off)) optOutChanges[id] = now
        }
        options = next
        overrideCount.value = next.policies.values.sumOf { it.temporary.size }
        changedSources.update { observed ->
            observed.filterKeys { entry -> next.policies["${entry.conversationId}/${entry.role}"]?.temporary?.get(entry.key) == entry.rule }
        }
        changes.update { it + 1 }
    }

    fun policy(conversationId: Uuid, role: String = "main"): ContextPolicy =
        options.policies["$conversationId/$role"] ?: ContextPolicy()

    fun replyPolicyState(id: Uuid): Pair<ContextPolicy, Set<String>> = options.let {
        (it.policies["$id/main"] ?: ContextPolicy()) to it.clearedMessages[id.toString()].orEmpty()
    }

    fun cliPolicy(conversationId: Uuid, agent: String?): ContextPolicy {
        val current = policy(conversationId)
        return if (agent == null || agent == CliAgent.AGY) current else ContextPolicy(temporary = current.temporary)
    }

    internal fun ContextPolicy.messageRules(messages: List<UIMessage>): ContextPolicy {
        val versions = messages.associateBy { it.id.toString() }
        return ContextPolicy(
            excluded = excluded.filterTo(linkedSetOf()) { key ->
                if ("/tool/" !in key) key in versions
                else versions[key.substringBefore("/tool/")]?.toolGroups()?.containsKey(key) == true
            },
            corrections = corrections.filterKeys { it in versions },
            invalidated = invalidated.intersect(versions.keys),
            temporary = temporary.filterKeys { key ->
                key.startsWith("message/") &&
                    versions[key.substringAfter('/').substringBefore('/')]?.hasTemporaryKey(key) == true
            },
        )
    }

    fun replyPolicy(chat: Conversation): String? {
        val current = policy(chat.id)
        if (current == ContextPolicy()) return null
        val rules = current.selectedExclusions(chat).messageRules(chat.currentMessages)
        return if (rules == ContextPolicy()) null else codec.encodeToString(ContextPolicy.serializer(), rules)
    }

    suspend fun restoreReplyPolicy(chat: Conversation, value: String?) {
        if (value == null) return
        withContext(io) {
            val current = policy(chat.id)
            val cleared = options.clearedMessages[chat.id.toString()].orEmpty()
            val saved = codec.decodeFromString<ContextPolicy>(value).messageRules(
                chat.currentMessages.filterNot { it.id.toString() in cleared },
            )
            val restored = current.copy(
                excluded = current.excluded + saved.excluded,
                invalidated = current.invalidated + saved.invalidated,
                corrections = saved.corrections + current.corrections,
                temporary = saved.temporary + current.temporary,
            )
            if (restored != current) save(options.copy(policies = options.policies + ("${chat.id}/main" to restored)))
        }
    }

    suspend fun copyForkPolicy(
        source: Conversation,
        child: Conversation,
        nodeMap: Map<Uuid, Uuid>,
        frozen: ContextPolicy = policy(source.id),
    ): Conversation {
        val owner = currentCoroutineContext().job
        val childId = child.id
        return withContext(Dispatchers.Default) {
            val fork = child.withForkedAgyHistory(source, nodeMap)
            val anchors = source.replyAnchorIds.mapNotNullTo(hashSetOf(), nodeMap::get)
            val original = frozen.selectedExclusions(fork.copy(replyAnchorIds = anchors))
            val rules = original.messageRules(fork.messageNodes.flatMap {
                if (it.id in anchors) listOf(it.currentMessage) else it.messages
            })
            val copied = original.copy(
                excluded = rules.excluded,
                corrections = rules.corrections,
                invalidated = rules.invalidated,
                temporary = original.temporary.filterKeys { !it.startsWith("message/") } + rules.temporary,
            )
            withContext(io) {
                val key = "$childId/main"
                val policies = if (copied == ContextPolicy()) options.policies - key else options.policies + (key to copied)
                if (policies != options.policies) {
                    preparingForks.add(childId.toString())
                    owner.invokeOnCompletion { finishForkPolicy(childId) }
                    save(options.copy(policies = policies))
                }
            }
            fork
        }
    }

    fun finishForkPolicy(childId: Uuid) {
        preparingForks.remove(childId.toString())
    }

    fun meter(conversationId: Uuid, role: String): ContextMeter? = meters["$conversationId/$role"]

    fun invalidateCompanionMeter(conversationId: String) {
        if (!::root.isInitialized) return
        val key = "$conversationId/companion"
        val time = System.nanoTime()
        enqueue {
            if (time < (lastObservation[key] ?: Long.MIN_VALUE)) return@enqueue
            lastObservation[key] = time
            if (meters.remove(key) != null) {
                changes.update { it + 1 }
                db().execSQL("DELETE FROM meters WHERE key=?", arrayOf(key))
            }
        }
    }

    suspend fun followAgySelection(previous: Conversation, next: Conversation) {
        if (policy(previous.id).excluded.isEmpty()) return
        withContext(io) {
            val current = policy(previous.id)
            val selected = current.selectedExclusions(next, previous)
            if (selected != current) save(options.copy(policies = options.policies + ("${previous.id}/main" to selected)))
        }
    }

    suspend fun updatePolicies(
        conversationId: Uuid,
        edit: ContextEdit,
        main: Conversation,
        companion: Conversation?,
    ) = withContext(io) {
        require(policy(conversationId, edit.role) == edit.previous)
        val policies = options.policies.toMutableMap()
        val reset = mutableListOf<String>()
        var cleared = options.clearedMessages
        val revokedTools = mutableSetOf<String>()
        (edit.alsoApplyTo + edit.role).forEach { role ->
            val key = "$conversationId/$role"
            val previous = policy(conversationId, role)
            val selection = if (role == edit.role) edit.policy else previous.copy(
                prompt = if (edit.previous.prompt != edit.policy.prompt) edit.policy.prompt else previous.prompt,
                variables = if (edit.previous.variables != edit.policy.variables) edit.policy.variables else previous.variables,
                disabledTools = edit.sharedToolChanges(role, previous.disabledTools, main.cliSession),
                excluded = (previous.excluded - (edit.previous.excluded - edit.policy.excluded)) +
                    (edit.policy.excluded - edit.previous.excluded),
                temporary = (previous.temporary - (edit.previous.temporary.keys - edit.policy.temporary.keys)) +
                    edit.policy.temporary.filter { (k, v) -> edit.previous.temporary[k] != v || k == edit.selectedTemporaryKey },
                corrections = (previous.corrections - (edit.previous.corrections.keys - edit.policy.corrections.keys)) +
                    edit.policy.corrections.filter { (k, v) -> edit.previous.corrections[k] != v },
            )
            fun ContextPolicy.messageOverrides() = temporary.keys.filter { it.startsWith("message/") }
                .map { it.substringAfter('/').substringBefore('/') }
            val agy = role == "main" && main.cliSession?.agentId == CliAgent.AGY
            val changed = previous.excluded != selection.excluded || previous.corrections != selection.corrections ||
                previous.temporary.filterKeys { it.startsWith("message/") } !=
                selection.temporary.filterKeys { it.startsWith("message/") }
            val invalidated = if (!changed) previous.invalidated else if (agy) {
                val summaries = main.messageNodes.filter {
                    it.currentMessage.isContextCheckpoint && !it.currentMessage.isClearContextCheckpoint
                }.associateBy { it.currentMessage.id.toString() }
                val keep = previous.invalidated - summaries.keys
                val projected = selection.copy(invalidated = keep).project(main)
                val active = projected.messageNodes.mapTo(hashSetOf()) { it.currentMessage.id.toString() }
                keep + summaries.filter { (id, node) ->
                    id !in active && id !in selection.excluded && node.currentMessage.agySummarySource == null
                }.keys
            } else buildSet<String> {
                val edited = selection.excluded.mapTo(mutableSetOf()) { it.substringBefore("/tool/") } + selection.corrections.keys + selection.messageOverrides()
                val missing = previous.excluded.mapTo(mutableSetOf()) { it.substringBefore("/tool/") }
                missing.addAll(previous.corrections.keys)
                missing.addAll(previous.messageOverrides())
                missing.retainAll(edited)
                fun invalidateSummaries(history: Conversation, fromMain: Boolean) {
                    var affected = false
                    for (node in history.messageNodes) {
                        val message = node.currentMessage
                        val id = message.id.toString()
                        if (message.isClearContextCheckpoint) {
                            affected = false
                            continue
                        }
                        if (fromMain) {
                            val meta = (message.parts.firstOrNull() as? UIMessagePart.Text)?.metadata
                            val feed = meta?.get("context_main_ids") as? JsonArray
                            if (meta?.get("context_legacy_feed") == JsonPrimitive(true) || feed?.any {
                                    val source = (it as? JsonPrimitive)?.content ?: return@any false
                                    source in edited || source in this
                                } == true
                            ) add(id)
                        }
                        // Switching versions keeps later summaries in place. They may quote a hidden version.
                        if (id in this) affected = true
                        for (version in node.messages) {
                            val versionId = version.id.toString()
                            if (versionId in edited) {
                                missing.remove(versionId)
                                affected = true
                            }
                        }
                        if (affected && message.isContextCheckpoint) add(id)
                    }
                }
                val mainChanged = edited.isNotEmpty() && main.messageNodes.any { node ->
                    node.messages.any { it.id.toString() in edited }
                }
                if (mainChanged) invalidateSummaries(main, fromMain = false)
                if (role == "companion" && companion != null) invalidateSummaries(companion, fromMain = mainChanged)
                if (role == "main" && main.replyAnchorIds.isNotEmpty()) {
                    val visible = main.currentMessages.mapTo(hashSetOf()) { it.id.toString() }
                    addAll(previous.invalidated - visible)
                }
                // Deleting an excluded version does not remove its text from older summaries.
                if (missing.isNotEmpty()) addAll(previous.invalidated)
            }
            val next = selection.copy(invalidated = invalidated)
            if (role == "main") revokedTools += next.disabledTools - previous.disabledTools
            if (role == "main" && main.replyAnchorIds.isNotEmpty() && changed) {
                // A parked snapshot may predate a user explicitly removing a rule, including the last rule.
                val removed = buildSet {
                    (previous.excluded - next.excluded).mapTo(this) { it.substringBefore('/') }
                    addAll(previous.corrections.keys - next.corrections.keys)
                    addAll(previous.invalidated - next.invalidated)
                    (previous.temporary.keys - next.temporary.keys).filter { it.startsWith("message/") }
                        .mapTo(this) { it.substringAfter('/').substringBefore('/') }
                }
                if (removed.isNotEmpty()) {
                    val id = conversationId.toString()
                    cleared = cleared + (id to (cleared[id].orEmpty() + removed))
                }
            }
            if (previous.copy(compressionHint = next.compressionHint) != next) reset += key
            if (next == ContextPolicy()) policies.remove(key) else policies[key] = next
        }
        save(options.copy(policies = policies, clearedMessages = cleared))
        if (revokedTools.isNotEmpty()) ToolResults.revokeConversation(conversationId, revokedTools)
        if (reset.isNotEmpty()) {
            reset.forEach { key ->
                lastObservation[key] = System.nanoTime()
                meters.remove(key)
            }
            if (journalFile.exists()) db().write {
                reset.forEach { key -> execSQL("DELETE FROM meters WHERE key=?", arrayOf(key)) }
            }
        }
    }

    fun usage(
        conversationId: Uuid,
        role: String,
        used: Long?,
        window: Long?,
        model: String?,
        started: Long = System.nanoTime(),
        threshold: Int? = null,
    ) {
        if (!::root.isInitialized || role != "main" && role != "companion") return
        val key = "$conversationId/$role"
        val value = ContextMeter(
            used = used?.takeIf { it in 0..Int.MAX_VALUE }?.toInt(),
            window = window?.takeIf { it in 1..Int.MAX_VALUE }?.toInt(),
            threshold = threshold,
            basis = "agy",
            model = model.orEmpty(),
        )
        var first = false
        pendingMeters.compute(key) { _, old ->
            first = old == null
            if (old == null || old.first <= started) started to value else old
        }
        if (first) enqueue {
            val (time, meter) = pendingMeters.remove(key) ?: return@enqueue
            if (time < (lastObservation[key] ?: Long.MIN_VALUE)) return@enqueue
            lastObservation[key] = time
            if (meters.put(key, meter) != meter) {
                changes.update { it + 1 }
                db().execSQL("INSERT OR REPLACE INTO meters(key,value) VALUES(?,?)",
                    arrayOf(key, codec.encodeToString(ContextMeter.serializer(), meter)))
                if (walFile.length() >= 1024L * 1024) db().checkpoint()
            }
        }
    }

    private fun db(): SQLiteDatabase {
        database?.let { return it }
        root.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(journalFile, null)
        try {
            // Android may already have created android_metadata. Switching an existing database
            // from NONE requires a one-time VACUUM before deletes can shrink the file at commit.
            if (db.long("PRAGMA auto_vacuum") != 1L) {
                db.execSQL("PRAGMA auto_vacuum=FULL")
                if (db.long("PRAGMA auto_vacuum") == 0L) {
                    try {
                        db.execSQL("VACUUM")
                    } catch (_: SQLiteException) {
                        // A full device can prevent conversion. Leave existing records accessible.
                        failure = "storage"
                    }
                }
            }
            db.enableWriteAheadLogging()
            db.setForeignKeyConstraintsEnabled(true)
            db.execSQL("CREATE TABLE IF NOT EXISTS meters(key TEXT PRIMARY KEY, value TEXT)")
            db.execSQL("CREATE TABLE IF NOT EXISTS runs(id TEXT PRIMARY KEY, cid TEXT, grp TEXT, role TEXT, source TEXT, anchor TEXT, stamp INTEGER, locked INTEGER, failed INTEGER, done INTEGER)")
            db.execSQL("CREATE INDEX IF NOT EXISTS turns ON runs(cid,grp,stamp)")
            db.execSQL("CREATE INDEX IF NOT EXISTS group_age ON runs(grp,locked,done,stamp)")
            db.execSQL("CREATE TABLE IF NOT EXISTS inbox_links(item TEXT PRIMARY KEY, run TEXT REFERENCES runs ON DELETE CASCADE) WITHOUT ROWID")
            db.execSQL("CREATE INDEX IF NOT EXISTS inbox_owner ON inbox_links(run)")
            db.execSQL("CREATE TABLE IF NOT EXISTS dep_blocks(id INTEGER PRIMARY KEY, digest TEXT UNIQUE)")
            db.execSQL("CREATE TABLE IF NOT EXISTS dep_ids(msg TEXT, block INTEGER REFERENCES dep_blocks ON DELETE CASCADE, PRIMARY KEY(msg,block)) WITHOUT ROWID")
            db.execSQL("CREATE INDEX IF NOT EXISTS block_members ON dep_ids(block)")
            db.execSQL("CREATE TABLE IF NOT EXISTS run_blocks(run TEXT REFERENCES runs ON DELETE CASCADE, block INTEGER REFERENCES dep_blocks, PRIMARY KEY(run,block)) WITHOUT ROWID")
            db.execSQL("CREATE INDEX IF NOT EXISTS block_users ON run_blocks(block)")
            db.execSQL("""CREATE TRIGGER IF NOT EXISTS drop_unused_block AFTER DELETE ON run_blocks BEGIN
                DELETE FROM dep_blocks WHERE id=OLD.block AND NOT EXISTS(SELECT 1 FROM run_blocks WHERE block=OLD.block);
            END""")
            db.execSQL("CREATE TABLE IF NOT EXISTS entries(seq INTEGER PRIMARY KEY AUTOINCREMENT, run TEXT REFERENCES runs ON DELETE CASCADE, kind TEXT, title TEXT, origin TEXT, bytes INTEGER, digest TEXT, failed INTEGER)")
            db.execSQL("CREATE INDEX IF NOT EXISTS steps ON entries(run)")
            db.execSQL("""CREATE TABLE IF NOT EXISTS agy_prompts(
                start_seq INTEGER PRIMARY KEY REFERENCES entries(seq) ON DELETE CASCADE,
                end_seq INTEGER, after_step INTEGER, steps INTEGER, previous TEXT, boundary TEXT)""")
            db.execSQL("CREATE INDEX IF NOT EXISTS agy_boundary ON agy_prompts(boundary)")
            db.execSQL("""CREATE TABLE IF NOT EXISTS agy_proofs(
                start_seq INTEGER PRIMARY KEY REFERENCES agy_prompts(start_seq) ON DELETE CASCADE,
                proof_seq INTEGER REFERENCES entries(seq) ON DELETE CASCADE, parent INTEGER,
                owner TEXT, session TEXT, last_step INTEGER, prefix TEXT)""")
            db.execSQL("CREATE INDEX IF NOT EXISTS agy_owner ON agy_proofs(owner,last_step)")
            db.execSQL("CREATE TABLE IF NOT EXISTS contents(hash TEXT PRIMARY KEY, data BLOB)")
            db.execSQL("CREATE TABLE IF NOT EXISTS chunks(seq INTEGER REFERENCES entries ON DELETE CASCADE, pos INTEGER, hash TEXT REFERENCES contents, PRIMARY KEY(seq,pos))")
            db.execSQL("CREATE INDEX IF NOT EXISTS reuse ON chunks(hash)")
            db.execSQL("""CREATE TRIGGER IF NOT EXISTS drop_unused_content AFTER DELETE ON chunks BEGIN
                DELETE FROM contents WHERE hash=OLD.hash AND NOT EXISTS(SELECT 1 FROM chunks WHERE hash=OLD.hash);
            END""")
            db.write {
                execSQL("UPDATE runs SET done=1,failed=1 WHERE done=0")
                if (failure != "settings") trim()
            }
            db.checkpoint()
        } catch (e: Exception) {
            db.close()
            throw e
        }
        database = db
        return db
    }

    private fun enqueue(action: () -> Unit) {
        executor.execute {
            try {
                action()
            } catch (_: Exception) {
                failure = "storage"
                changes.update { it + 1 }
            }
        }
    }

    // A queued tool call can be consumed by a different coroutine or after a restart. Keep its
    // link in this private database so the backed-up companion inbox never contains journal data.
    fun linkInbox(parent: ContextRun, item: String) = enqueue {
        db().execSQL("INSERT INTO inbox_links SELECT ?,id FROM runs WHERE id=? AND cid=?",
            arrayOf(item, parent.id, parent.conversationId.toString()))
    }

    fun begin(
        conversationId: Uuid,
        role: String = "main",
        anchor: String = "",
        source: String = "api",
        dependencies: List<String> = emptyList(),
        parent: ContextRun? = null,
        inboxItems: List<String> = emptyList(),
    ): ContextRun? {
        if (!enabled(conversationId)) return null
        val run = ContextRun(conversationId, role, source)
        val stamp = System.currentTimeMillis()
        enqueue {
            if (!enabled(conversationId)) return@enqueue
            db().write {
                val cid = conversationId.toString()
                // Resolve inside this transaction. A late child must not resurrect a removed group.
                val group = when {
                    parent != null -> rawQuery("SELECT grp FROM runs WHERE cid=? AND id=?", arrayOf(cid, parent.id)).use {
                        if (!it.moveToFirst()) return@write
                        it.getString(0)
                    }
                    inboxItems.isNotEmpty() -> {
                        val owners = inboxItems.map { item ->
                            rawQuery("SELECT grp FROM inbox_links JOIN runs ON run=id WHERE cid=? AND item=?",
                                arrayOf(cid, item)).use {
                                if (!it.moveToFirst()) return@write
                                it.getString(0)
                            }
                        }
                        // A single real request combining several turns has no unique owner.
                        owners.distinct().singleOrNull() ?: run.id
                    }
                    else -> run.id
                }
                execSQL("""INSERT INTO runs VALUES(?,?,?,?,?,?,?,
                    COALESCE((SELECT max(locked) FROM runs WHERE grp=?),0),?,0)""",
                    arrayOf<Any>(run.id, cid, group, role, source, anchor, stamp, group, if (source == "agy") 1 else 0))
                storeDependencies(run.id, dependencies)
            }
            changes.update { it + 1 }
        }
        return run
    }

    // Chat paths usually share a long prefix. Reuse complete pages, splitting the tail into powers
    // of two so appending one message does not copy an entire partial page on every turn.
    private fun SQLiteDatabase.storeDependencies(runId: String, ids: List<String>) {
        var start = 0
        while (start < ids.size) {
            val end = start + (ids.size - start).coerceAtMost(256).takeHighestOneBit()
            val page = ids.subList(start, end)
            val hash = digest(page.joinToString("\u0000").encodeToByteArray())
            val block = rawQuery("SELECT id FROM dep_blocks WHERE digest=?", arrayOf(hash)).use {
                if (it.moveToFirst()) it.getLong(0) else null
            } ?: run {
                execSQL("INSERT INTO dep_blocks(digest) VALUES(?)", arrayOf(hash))
                val blockId = long("SELECT last_insert_rowid()")
                compileStatement("INSERT OR IGNORE INTO dep_ids(msg,block) VALUES(?,?)").use { insert ->
                    insert.bindLong(2, blockId)
                    for (id in page) {
                        insert.bindString(1, id)
                        insert.execute()
                    }
                }
                blockId
            }
            execSQL("INSERT OR IGNORE INTO run_blocks(run,block) VALUES(?,?)", arrayOf<Any>(runId, block))
            start = end
        }
    }

    fun enabled(conversationId: Uuid) = options.let { it.enabled && conversationId.toString() !in it.off }

    fun bind(run: ContextRun, messageId: String) = enqueue {
        db().write {
            // A retry can leave an interrupted reply on an earlier branch of the same run.
            val earlier = rawQuery("""SELECT anchor FROM runs WHERE id=? AND anchor<>'' AND NOT EXISTS
                (SELECT 1 FROM run_blocks JOIN dep_ids USING(block) WHERE run=runs.id AND msg=runs.anchor)""",
                arrayOf(run.id)).use { if (it.moveToFirst()) it.getString(0) else null }
            if (earlier != null && earlier != messageId) storeDependencies(run.id, listOf(earlier))
            execSQL("UPDATE runs SET anchor=? WHERE id=?", arrayOf(messageId, run.id))
        }
    }

    fun finish(run: ContextRun) = enqueue {
        db().write {
            execSQL("""UPDATE runs SET done=1,failed=CASE WHEN NOT EXISTS
                (SELECT 1 FROM entries WHERE run=? AND kind IN ('request','request_delta','request_part'))
                THEN 1 ELSE failed END WHERE id=?""",
                arrayOf(run.id, run.id))
            trim()
        }
        db().checkpoint()
        changes.update { it + 1 }
    }

    private inline fun SQLiteDatabase.write(block: SQLiteDatabase.() -> Unit) {
        beginTransactionNonExclusive()
        try {
            block()
            setTransactionSuccessful()
        } finally {
            endTransaction()
        }
    }

    private fun digest(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).toHexString()

    fun append(run: ContextRun, kind: String, title: String, text: String, origin: String, failed: Boolean) {
        if (!enabled(run.conversationId)) return
        val label = title.take(512)
        if (origin.length > 1024) append(run, "source", label, origin, "RikkiHub", failed = false)
        val source = origin.take(1024)
        val size = if (text.length > MAX_BYTES) MAX_BYTES + 1 else text.utf8Size()
        if (queued.addAndGet(size) > MAX_BYTES) {
            queued.addAndGet(-size)
            failure = "queue"
            enqueue {
                db().execSQL("UPDATE runs SET failed=1 WHERE id=?", arrayOf(run.id))
                changes.update { it + 1 }
            }
            return
        }
        enqueue {
            try {
                if (!enabled(run.conversationId)) return@enqueue
                persistEntry(run.id, kind, label, text, source, failed, size)
            } catch (e: Exception) {
                db().execSQL("UPDATE runs SET failed=1 WHERE id=?", arrayOf(run.id))
                if (e !is CapacityExceeded) throw e
                changes.update { it + 1 }
            } finally {
                queued.addAndGet(-size)
            }
        }
    }

    // These are deduplication hints only. A different field order or an incidental nested
    // match can change where we split a request, never what we store or return.
    private inline fun forEachChunk(kind: String, text: String, store: (Int, ByteArray) -> Unit) {
        // Offline reconstructions already put the stable fields first, so leave short ones intact.
        val boundaries = if (kind == "request" && text.length >= 8 * 1024 ||
            kind == "reconstruction" && text.length > 2 * CHUNK_CHARS
        ) {
            intArrayOf(
                text.indexOf(",\"tools\":["),
                text.indexOf(",\"contents\":["),
                text.indexOf("{\"role\":\"user\""),
            ).apply { sort() }.takeIf { it.last() > 0 }
        } else null
        var pos = 0
        while (pos < text.length) {
            var end = minOf(text.length, pos + CHUNK_CHARS)
            if (boundaries != null) {
                // Isolate even a short changing header from the history following it.
                val minEnd = if (pos == 0 && text.length > CHUNK_CHARS) 1 else pos + MIN_SECTION_CHARS
                for (cut in boundaries) {
                    if (cut < minEnd || cut > text.length - MIN_SECTION_CHARS) continue
                    if (cut <= end) end = cut
                    else if (cut - end < MIN_SECTION_CHARS) end = cut - MIN_SECTION_CHARS
                    break
                }
                // Reuse the prefix of a growing partial chunk, leaving a short mutable tail.
                if (text.length > 2 * CHUNK_CHARS && end - pos in 3 * MIN_SECTION_CHARS until CHUNK_CHARS) {
                    end = pos + (end - pos - MIN_SECTION_CHARS).takeHighestOneBit()
                }
            }
            if (end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
            store(pos, text.encodeToByteArray(pos, end))
            pos = end
        }
    }

    private fun persistEntry(
        runId: String, kind: String, label: String, text: String, source: String, failed: Boolean, size: Long, allowEviction: Boolean = true,
    ): Long {
        var sequence = 0L
        db().write {
            if (!exists("SELECT 1 FROM runs WHERE id=?", runId)) return@write
            execSQL("INSERT INTO entries(run,kind,title,origin,bytes,digest,failed) VALUES(?,?,?,?,?,'',?)",
                arrayOf<Any>(runId, kind, label, source, size, if (failed) 1 else 0))
            val seq = long("SELECT last_insert_rowid()")
            sequence = seq
            val checksum = MessageDigest.getInstance("SHA-256")
            forEachChunk(kind, text) { pos, part ->
                checksum.update(part)
                val hash = digest(part)
                if (!exists("SELECT 1 FROM contents WHERE hash=?", hash)) {
                    val buffer = ByteArrayOutputStream()
                    GZIPOutputStream(buffer).use { it.write(part) }
                    execSQL("INSERT INTO contents(hash,data) VALUES(?,?)", arrayOf<Any>(hash, buffer.toByteArray()))
                }
                execSQL("INSERT INTO chunks VALUES(?,?,?)", arrayOf<Any>(seq, pos, hash))
            }
            execSQL("UPDATE entries SET digest=? WHERE seq=?", arrayOf<Any>(checksum.digest().toHexString(), seq))
            // Another successful POST in this run cannot vouch for this particular attempt.
            val missingRequest = kind == "request_complete" && !rawQuery(
                """SELECT 1 FROM entries WHERE run=? AND kind IN ('request','request_delta','request_part')
                    AND instr(origin, ? || ' · ') = 1 LIMIT 1""",
                arrayOf(runId, source),
            ).use { it.moveToFirst() }
            if (failed || missingRequest) execSQL("UPDATE runs SET failed=1 WHERE id=?", arrayOf(runId))
            if (!trim(allowEviction)) throw CapacityExceeded()
        }
        return sequence
    }

    // Ordinary recording permissions can change between two prompts on the same live channel.
    // Check the entire chain of retained proofs, including prompts before a compression boundary.
    private fun SQLiteDatabase.archivePrior(
        owner: String, step: Int, previous: String, before: Long, fork: Boolean,
    ): AgyArchive.Prior? {
        val match = if (fork) "" else "AND boundary=?"
        val args = listOfNotNull(owner, step.toString(), before.toString(), previous.takeUnless { fork })
        val prior = rawQuery("""SELECT start_seq,boundary,prefix FROM agy_proofs JOIN agy_prompts USING(start_seq)
            WHERE owner=? AND last_step=? AND start_seq<? $match ORDER BY start_seq DESC LIMIT 2""",
            args.toTypedArray()).use {
            if (!it.moveToFirst() || it.count != 1) return null
            AgyArchive.Prior(it.getLong(0), it.getString(1), it.getString(2))
        }
        return rawQuery("""WITH RECURSIVE retained(seq,parent,depth) AS (
            SELECT start_seq,parent,1 FROM agy_proofs WHERE start_seq=?
            UNION ALL
            SELECT start_seq,p.parent,r.depth+1 FROM agy_proofs p JOIN retained r ON p.start_seq=r.parent
            WHERE p.start_seq<r.seq AND r.depth<4096)
            SELECT 1 FROM retained WHERE parent=0 LIMIT 1""", arrayOf(prior.sequence.toString())).use {
            if (it.moveToFirst()) prior else null
        }
    }

    // A cursor proves the transcript boundary, not permission to read the preceding file. Walk
    // only ranges already recorded for this conversation. Deleting a run breaks the chain.
    fun reconstruct(
        run: ContextRun,
        input: AgyReconstruction,
        cursor: TranscriptCursor?,
        trace: TranscriptDelta?,
        dataDir: File?,
    ) {
        val first = trace?.steps?.firstOrNull()
        val firstStep = ((first?.get("step_index") ?: first?.get("stepIndex")) as? JsonPrimitive)?.intOrNull ?: 0
        val count = trace?.steps?.size ?: 0
        val endDigest = trace?.digest
        enqueue {
            if (!enabled(run.conversationId)) return@enqueue
            val db = db()
            if (!db.exists("SELECT 1 FROM runs WHERE id=? AND done=0", run.id)) return@enqueue
            val origin = "agy ${input.version.take(80)}"
            fun save(step: AgyContents.Step?, body: String, size: Long = body.utf8Size()) {
                val label = "#${step?.stepIndex ?: 0} · ${step?.type ?: "UNKNOWN"}"
                persistEntry(run.id, "reconstruction", label, body, origin, step == null || step.type == "API_ERROR", size)
            }
            fun missing(code: String) = save(null, input.snapshot(null, null, code).toString())
            if (cursor == null || endDigest == null) return@enqueue missing("MISSING_TRANSCRIPT")
            try {
                val range = db.rawQuery("""SELECT max(CASE WHEN kind='acp' AND origin='session/prompt' THEN seq END),
                    max(seq) FROM entries WHERE run=?""", arrayOf(run.id)).use {
                    it.moveToFirst()
                    it.getLong(0) to it.getLong(1)
                }
                if (range.first == 0L || db.exists("SELECT 1 FROM agy_prompts WHERE start_seq=?", range.first.toString())) {
                    return@enqueue missing("INCOMPLETE_TURN")
                }
                var available = 12L * 1024 * 1024
                fun readPrompt(
                    id: String, first: Long, last: Long, after: Int, size: Int, session: String, proof: Long?,
                ): AgyReconstruction.Prompt? {
                    val prompt = AgyReconstruction.Prompt()
                    db.rawQuery("""SELECT seq,kind,bytes,digest FROM entries WHERE run=? AND seq BETWEEN ? AND ?
                        AND (kind='acp' OR (kind='history' AND origin IN ('transcript_full.jsonl','transcript.jsonl'))
                        OR (kind='tool' AND origin IN ('tool_call','tool_call_update'))) ORDER BY seq""",
                        arrayOf(id, first.toString(), last.toString())).use { rows ->
                        while (rows.moveToNext()) {
                            available -= rows.getLong(2)
                            if (available < 0) return null
                            val text = db.content(rows.getLong(0), rows.getString(3)) ?: return null
                            val item = Json.parseToJsonElement(text) as? JsonObject ?: return null
                            prompt.accept(rows.getString(1), item)
                        }
                    }
                    if (!prompt.matches(session, after, size)) return null
                    if (proof != null) {
                        db.rawQuery("SELECT digest,bytes FROM entries WHERE run=? AND seq=? AND kind='archive'",
                            arrayOf(id, proof.toString())).use { row ->
                            if (!row.moveToFirst()) return null
                            available -= row.getLong(1)
                            if (available < 0) return null
                            val text = db.content(proof, row.getString(0)) ?: return null
                            val items = Json.parseToJsonElement(text) as? JsonObject ?: return null
                            prompt.enrich(items)
                        }
                    }
                    return prompt
                }
                val after = cursor.step.takeIf { it >= 0 } ?: firstStep - 1
                val fork = cursor.step < 0 && after >= 0
                val current = readPrompt(run.id, range.first, range.second, after, count, input.sessionId, null)
                    ?: return@enqueue missing(if (available < 0) "RECONSTRUCTION_LIMIT" else "INCOMPLETE_TURN")
                fun boundary(step: Int, hash: String) =
                    digest("${run.conversationId}\u0000${input.sessionId}\u0000$step\u0000$hash".encodeToByteArray())
                val scope = if (run.role == "compression" && !input.board) "main" else run.role
                fun owner(session: String, trajectory: String) =
                    digest("${run.conversationId}\u0000$scope\u0000$session\u0000$trajectory".encodeToByteArray())
                var previous = if (cursor.step < 0) "" else boundary(cursor.step, cursor.digest)
                val authorized = dataDir != null && run.archiveEpoch != null && run.archiveEpoch == archiveEpoch(run.conversationId)
                val archive = if (!authorized) null else try {
                    AgyArchive.read(scratch, filesDir, dataDir, input.sessionId, after, current.steps, fork) { sid, trajectory, parent ->
                        db.archivePrior(owner(sid, trajectory), after, previous, range.first, parent)
                    }
                } catch (_: AgyArchive.Limit) {
                    current.archiveGap = "ARCHIVE_LIMIT"
                    null
                } catch (_: Exception) {
                    current.archiveGap = "ARCHIVE_UNAVAILABLE"
                    null
                }
                if (archive != null) {
                    if (fork && archive.previous != null) previous = archive.previous.boundary
                    current.attach(archive, fork)
                }
                val proofText = archive?.let {
                    Json.encodeToString(JsonObject.serializer(), JsonObject(it.steps.mapKeys { pair -> pair.key.toString() }))
                }
                var proofSeq: Long? = null
                if (proofText != null) {
                    try {
                        proofSeq = persistEntry(run.id, "archive", "AGY · #${after + 1}–#${after + count}", proofText,
                            "agy ${input.version}", false, proofText.utf8Size())
                    } catch (_: CapacityExceeded) {
                        current.archiveGap = "ARCHIVE_LIMIT"
                    }
                }
                db.write {
                    execSQL("INSERT INTO agy_prompts VALUES(?,?,?,?,?,?)", arrayOf<Any>(
                        range.first, range.second, after, count, previous, boundary(after + count, endDigest),
                    ))
                    if (proofSeq != null && archive?.digest != null) {
                        execSQL("INSERT INTO agy_proofs VALUES(?,?,?,?,?,?,?)", arrayOf<Any>(
                            range.first, proofSeq, archive.previous?.sequence ?: 0L, owner(input.sessionId, archive.trajectory),
                            input.sessionId, after + count, archive.digest,
                        ))
                    }
                    if (!trim()) throw CapacityExceeded()
                }
                val history = ArrayDeque<List<JsonObject>>()
                var before = range.first
                var total = 0
                var proof = archive?.previous?.sequence
                while (previous.isNotEmpty() && history.size < 512 && total < 4000) {
                    val prior = db.rawQuery("""SELECT run,start_seq,end_seq,after_step,steps,previous,
                            p.session,p.proof_seq,p.parent FROM agy_prompts JOIN entries ON entries.seq=agy_prompts.start_seq
                            LEFT JOIN agy_proofs p USING(start_seq)
                            WHERE boundary=? AND start_seq<? ORDER BY start_seq DESC LIMIT 1""",
                        arrayOf(previous, before.toString())).use { rows ->
                        if (!rows.moveToFirst()) return@use null
                        before = rows.getLong(1)
                        previous = rows.getString(5)
                        val verified = proof == before
                        val session = if (verified) rows.getString(6) else input.sessionId
                        val sequence = if (verified) rows.getLong(7) else null
                        proof = if (verified) rows.getLong(8) else null
                        readPrompt(rows.getString(0), before, rows.getLong(2), rows.getInt(3), rows.getInt(4), session, sequence)
                    } ?: break
                    history.addFirst(prior.annotated())
                    total += prior.steps.size
                    if (prior.steps.any { it.str("type") == "CHECKPOINT" && it.str("status") == "DONE" }) break
                }
                val observed = archive?.generation?.get("compressionThreshold") as? JsonPrimitive
                if (observed != null && run.role in setOf("main", "companion")) {
                    val key = "${run.conversationId}/${run.role}"
                    val meter = meters[key]
                    if (meter != null && lastObservation[key] == run.started) {
                        val updated = meter.copy(threshold = observed.intOrNull)
                        meters[key] = updated
                        db.execSQL("INSERT OR REPLACE INTO meters(key,value) VALUES(?,?)",
                            arrayOf(key, codec.encodeToString(ContextMeter.serializer(), updated)))
                    }
                }
                val limited = available < 0 || previous.isNotEmpty() && (history.size >= 512 || total >= 4000)
                val steps = current.reconstruct(input.sessionId, history.flatten(), after, input.version).iterator()
                if (!steps.hasNext()) return@enqueue missing("STEP_UNKNOWN")
                // Reserve room for the final request when images repeat across many tool steps.
                var remaining = 24L * 1024 * 1024
                var compact = false
                while (steps.hasNext()) {
                    val step = steps.next()
                    val last = !steps.hasNext()
                    val gap = if (limited && "HISTORY_GAP" in step.gaps) "RECONSTRUCTION_LIMIT" else null
                    if (last || !compact) {
                        val snapshot = input.snapshot(step, current, gap)
                        val body = Json.encodeToString(JsonObject.serializer(), snapshot)
                        val size = body.utf8Size()
                        if (size <= remaining && (last || remaining - size >= 10L * 1024 * 1024)) {
                            save(step, body, size)
                            remaining -= size
                            continue
                        }
                        compact = true
                    }
                    save(step, input.snapshot(step, current, "RECONSTRUCTION_LIMIT", metadataOnly = true).toString())
                }
            } catch (e: SQLiteException) {
                throw e
            } catch (_: CapacityExceeded) {
                changes.update { it + 1 }
            } catch (_: Exception) {
                missing("INCOMPLETE_TURN")
            }
        }
    }

    // Pre-adapter records lack the chain proof. Rebuild only the retained steps of that same ACP turn.
    suspend fun recalibrate(): Int {
        val version = AgyPromptTemplate.MANAGED_VERSION
        val live = "agy $version"
        val recovered = "agy $version · local-v1"
        val pending = withContext(io) {
            if (!options.enabled || !journalFile.exists()) return@withContext emptyList()
            db().rawQuery("""SELECT r.id,r.cid FROM runs r WHERE r.source='agy' AND r.done=1
                AND EXISTS (SELECT 1 FROM entries WHERE run=r.id AND kind='reconstruction' AND origin=? AND title LIKE '%UNKNOWN')
                AND NOT EXISTS (SELECT 1 FROM entries WHERE run=r.id AND origin=?) ORDER BY stamp DESC""",
                arrayOf(live, recovered)).use { rows ->
                buildList {
                    while (rows.moveToNext()) if (rows.getString(1) !in options.off) add(rows.getString(0) to rows.getString(1))
                }
            }
        }
        var count = 0
        for ((run, cid) in pending) {
            val added = withContext(io) {
                if (!options.enabled || cid in options.off) return@withContext false
                val db = db()
                var session: String? = null
                val prompt = AgyReconstruction.Prompt()
                var remaining = 12L * 1024 * 1024
                db.rawQuery("""SELECT seq,kind,bytes,digest,origin FROM entries WHERE run=?
                    AND ((kind='acp' AND origin='session/prompt') OR (kind='history' AND origin IN
                    ('transcript_full.jsonl','transcript.jsonl')) OR origin=?) ORDER BY seq""", arrayOf(run, recovered)).use { rows ->
                    while (rows.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        if (rows.getString(4) == recovered) return@withContext false
                        remaining -= rows.getLong(2)
                        if (remaining < 0) return@withContext false
                        val body = db.content(rows.getLong(0), rows.getString(3)) ?: return@withContext false
                        val item = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return@withContext false
                        if (rows.getString(1) == "acp") {
                            if (session != null || prompt.steps.isNotEmpty()) return@withContext false
                            session = item.str("sessionId") ?: return@withContext false
                        }
                        prompt.accept(rows.getString(1), item)
                    }
                }
                val sid = session ?: return@withContext false
                if (prompt.steps.size != 2 || prompt.steps[0].str("type") != "USER_INPUT" ||
                    prompt.steps[1].str("type") != "PLANNER_RESPONSE" ||
                    prompt.steps.any { it.str("status") != "DONE" || "truncated_fields" in it }
                ) return@withContext false
                val first = prompt.steps.first()
                val start = ((first["step_index"] ?: first["stepIndex"]) as? JsonPrimitive)?.intOrNull ?: return@withContext false
                if (!prompt.matches(sid, start - 1, 2)) return@withContext false
                val step = prompt.reconstruct(sid, emptyList(), start - 1, version).singleOrNull() ?: return@withContext false
                if (step.contents.isEmpty()) return@withContext false
                val body = buildJsonObject {
                    put("basis", "retained")
                    put("version", version)
                    put("stepIndex", step.stepIndex)
                    put("type", step.type)
                    put("contents", step.contents)
                    put("gaps", JsonArray((step.gaps + "AGY_PROFILE").map(::JsonPrimitive)))
                }.toString()
                try {
                    persistEntry(run, "reconstruction", "#${step.stepIndex} · ${step.type}", body, recovered,
                        false, body.utf8Size(), allowEviction = false)
                } catch (_: CapacityExceeded) {
                    return@withContext false
                }
                true
            }
            if (added) count++
        }
        if (count > 0) changes.update { it + 1 }
        return count
    }

    private class CapacityExceeded : Exception()

    private fun SQLiteDatabase.long(sql: String) = compileStatement(sql).use { it.simpleQueryForLong() }
    private fun SQLiteDatabase.exists(sql: String, arg: String) = rawQuery(sql, arrayOf(arg)).use { it.moveToFirst() }

    // FULL auto-vacuum releases free pages at commit. In WAL mode a checkpoint must also
    // propagate the new length to the main file and release temporary WAL storage.
    private fun SQLiteDatabase.checkpoint() {
        if (walFile.length() == 0L) return
        try {
            rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        } catch (_: SQLiteException) {
            failure = "storage"
        }
    }

    private fun SQLiteDatabase.trim(allowEviction: Boolean = true): Boolean {
        val pageLimit = options.capacityMiB * 1024L * 1024 / pageSize
        fun fits() = long("PRAGMA page_count") - long("PRAGMA freelist_count") <= pageLimit
        if (fits()) return true
        if (!allowEviction) return false
        val candidates = rawQuery("""SELECT grp FROM runs GROUP BY grp HAVING max(locked)=0 AND min(done)=1
            ORDER BY min(stamp),min(rowid)""", null).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0)) }
        }
        for (group in candidates) {
            execSQL("DELETE FROM runs WHERE grp=?", arrayOf(group))
            if (fits()) return true
        }
        failure = "capacity"
        return false
    }

    private fun SQLiteDatabase.content(seq: Long, expected: String, caller: CoroutineContext = EmptyCoroutineContext): String? {
        val hash = MessageDigest.getInstance("SHA-256")
        val out = StringBuilder()
        rawQuery("SELECT data FROM chunks JOIN contents USING(hash) WHERE seq=? ORDER BY pos", arrayOf(seq.toString())).use {
            while (it.moveToNext()) {
                caller.ensureActive()
                val part = GZIPInputStream(it.getBlob(0).inputStream()).use { stream -> stream.readBytes() }
                hash.update(part)
                out.append(part.decodeToString())
            }
        }
        return if (hash.digest().toHexString() == expected) out.toString() else null
    }

    suspend fun read(conversationId: Uuid, sequence: Long): String? {
        val db = withContext(io) { db() }
        return withContext(reads) {
            db.rawQuery("SELECT digest FROM entries e JOIN runs r ON e.run=r.id WHERE r.cid=? AND e.seq=?",
                arrayOf(conversationId.toString(), sequence.toString())).use {
                if (it.moveToFirst()) db.content(sequence, it.getString(0), currentCoroutineContext()) else null
            }
        }
    }

    suspend fun configure(
        conversationId: Uuid?,
        enabled: Boolean,
        optedOut: Boolean,
        capacityMiB: Int,
        previous: ContextPreferences,
        archive: Boolean? = null,
    ) = withContext(io) {
        require(capacityMiB in 1..32768)
        val id = conversationId?.toString()
        require(previous.enabled == options.enabled && previous.optedOut == (id in options.off) &&
            previous.capacityMiB == options.capacityMiB && (archive == null || previous.archive == options.archive))
        failure = null
        save(options.copy(enabled = enabled, archive = enabled && (archive ?: options.archive),
            off = if (id == null) options.off else if (optedOut) options.off + id else options.off - id, capacityMiB = capacityMiB))
        db().write { trim() }
        db().checkpoint()
    }

    suspend fun lock(conversationId: Uuid, group: String, locked: Boolean) = withContext(io) {
        db().write {
            execSQL("UPDATE runs SET locked=? WHERE cid=? AND grp=?", arrayOf<Any>(if (locked) 1 else 0, conversationId.toString(), group))
            if (!locked) trim()
        }
        if (!locked) db().checkpoint()
        changes.update { it + 1 }
    }

    suspend fun remove(conversationId: Uuid, group: String) = withContext(io) {
        db().write {
            val args = arrayOf(conversationId.toString(), group)
            rawQuery("SELECT 1 FROM runs WHERE cid=? AND grp=? AND (locked=1 OR done=0)", args).use {
                require(!it.moveToFirst())
            }
            execSQL("DELETE FROM runs WHERE cid=? AND grp=?", args)
        }
        db().checkpoint()
        changes.update { it + 1 }
    }

    suspend fun hasRelated(conversationId: Uuid, messageId: Uuid): Boolean = withContext(io) {
        if (!::root.isInitialized || !root.exists()) return@withContext false
        runCatching {
            val msg = messageId.toString()
            db().rawQuery("""SELECT 1 FROM runs WHERE cid=? AND (anchor=? OR EXISTS
                (SELECT 1 FROM run_blocks JOIN dep_ids USING(block) WHERE run=runs.id AND msg=?)) LIMIT 1""",
                arrayOf(conversationId.toString(), msg, msg)).use { it.moveToFirst() }
        }.getOrDefault(false)
    }

    suspend fun clearUnlocked(conversationId: Uuid) = withContext(io) {
        db().write {
            val cid = conversationId.toString()
            execSQL("""DELETE FROM runs WHERE cid=? AND grp IN (SELECT grp FROM runs WHERE cid=?
                GROUP BY grp HAVING max(locked)=0 AND min(done)=1)""", arrayOf(cid, cid))
        }
        db().checkpoint()
        changes.update { it + 1 }
    }

    fun purge(ids: List<String>) {
        if (ids.isEmpty() || !::root.isInitialized) return
        enqueue { purgeOwned(ids.toSet()) }
    }

    suspend fun purgeReplacement(id: String) {
        if (!::root.isInitialized) return
        withContext(NonCancellable + io) { purgeOwned(setOf(id)) }
    }

    suspend fun sweep(exists: suspend (String) -> Boolean) {
        if (!root.exists()) return
        val candidates = withContext(io) {
            buildSet {
                addAll(options.off)
                addAll(options.clearedMessages.keys)
                options.policies.keys.forEach { add(it.substringBefore('/')) }
                meters.keys.forEach { add(it.substringBefore('/')) }
                if (journalFile.exists()) {
                    db().rawQuery("SELECT DISTINCT cid FROM runs", null).use { cursor ->
                        while (cursor.moveToNext()) add(cursor.getString(0))
                    }
                }
                removeAll(preparingForks)
            }
        }
        purge(candidates.filterNot { exists(it) })
    }

    private fun purgeOwned(removed: Set<String>) {
        preparingForks.removeAll(removed)
        val next = options.copy(
            off = options.off - removed,
            policies = options.policies.filterKeys { it.substringBefore('/') !in removed },
            clearedMessages = options.clearedMessages - removed,
        )
        if (next != options) save(next)
        removed.mapNotNull(Uuid::parseOrNull).forEach { ToolResults.revokeConversation(it) }
        removed.forEach { optOutChanges.remove(it) }
        val keys = removed.flatMap { listOf("$it/main", "$it/companion") }
        for (key in keys) {
            lastObservation[key] = System.nanoTime()
            meters.remove(key)
        }
        if (journalFile.exists()) {
            db().write {
                for (id in removed) execSQL("DELETE FROM runs WHERE cid=?", arrayOf(id))
                for (key in keys) execSQL("DELETE FROM meters WHERE key=?", arrayOf(key))
            }
            db().checkpoint()
        }
        changes.update { it + 1 }
    }

    suspend fun searchRequests(
        query: String,
        limit: Int = 50,
        conversationId: Uuid? = null,
        offset: Int = 0,
    ): List<ContextRequestHit> {
        val db = withContext(io) { db() }
        return withContext(reads) {
            val search = query.takeIf { it.isNotBlank() }?.let(::EntrySearch)
            val scope = if (conversationId == null) "" else "WHERE cid=?"
            val args = conversationId?.let { arrayOf(it.toString()) }
            var skip = offset
            db.rawQuery("""SELECT cid,id,anchor,role,source,stamp,
                    (SELECT title FROM entries WHERE run=r.id AND kind='message' ORDER BY seq LIMIT 1)
                    FROM runs r $scope ORDER BY stamp DESC,rowid DESC""", args).use { cursor ->
                buildList {
                    while (size < limit && cursor.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        val cid = cursor.getString(0)
                        val run = cursor.getString(1)
                        if (search != null && !search.matches(db, cid, run, byRun = true)) continue
                        if (skip-- > 0) continue
                        add(ContextRequestHit(
                            Uuid.parse(cid), run, cursor.getString(2), cursor.getString(3), cursor.getString(4),
                            cursor.getLong(5), cursor.getString(6).orEmpty().ifBlank { cursor.getString(4).uppercase() },
                        ))
                    }
                }
            }
        }
    }

    suspend fun page(
        conversationId: Uuid,
        query: String = "",
        anchor: String? = null,
        offset: Int = 0,
        runId: String? = null,
        userView: Boolean = false,
    ): ContextPage {
        val db = withContext(io) { db() }
        return withContext(reads) {
            val cid = conversationId.toString()
            val matches = mutableListOf<String>()
            val search = query.takeIf { it.isNotBlank() }?.let(::EntrySearch)
            var skip = offset
            val (sql, args) = when {
                runId != null -> "SELECT grp FROM runs WHERE cid=? AND id=?" to arrayOf(cid, runId)
                anchor == null -> "SELECT grp FROM runs WHERE cid=? GROUP BY grp ORDER BY min(stamp) DESC,min(rowid) DESC" to arrayOf(cid)
                else -> """SELECT grp FROM runs WHERE cid=? AND (anchor=? OR EXISTS
                    (SELECT 1 FROM run_blocks JOIN dep_ids USING(block) WHERE run=runs.id AND msg=?)) GROUP BY grp
                    ORDER BY max(anchor=? AND role='main') DESC,max(anchor=?) DESC,min(stamp) DESC,min(rowid) DESC""" to
                    arrayOf(cid, anchor, anchor, anchor, anchor)
            }
            db.rawQuery(sql, args).use { groups ->
                while (matches.size <= 20 && groups.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val group = groups.getString(0)
                    if (search != null && !search.matches(db, cid, group)) continue
                    if (skip-- > 0) continue
                    matches += group
                }
            }
            val records = matches.take(20).flatMap { group ->
                currentCoroutineContext().ensureActive()
                val filter = if (runId == null) "grp=?" else "id=?"
                db.rawQuery("SELECT id,role,source,anchor,stamp,locked,failed,done FROM runs WHERE cid=? AND $filter ORDER BY stamp,rowid",
                    arrayOf(cid, runId ?: group)).use { runs ->
                    buildList {
                        while (runs.moveToNext()) {
                            val id = runs.getString(0)
                            val policy = if (runId != null && !userView) policy(conversationId, runs.getString(1)) else null
                            if (policy != null && (!enabled(conversationId) || runs.getString(3) in policy.excluded ||
                                    runs.getString(3) in policy.invalidated || runs.getString(3) in policy.corrections)
                            ) continue
                            val entries = db.rawQuery("SELECT seq,kind,title,origin,bytes,digest,failed FROM entries WHERE run=? ORDER BY seq",
                                arrayOf(id)).use { rows ->
                                buildList {
                                    while (rows.moveToNext()) {
                                        if (policy != null) {
                                            val origin = rows.getString(3).substringBefore(" · ")
                                            if (origin in policy.excluded || origin in policy.invalidated || origin in policy.corrections ||
                                                policy.excluded.any { it.startsWith("$origin/tool/") } || rows.getString(2) in policy.disabledTools
                                            ) continue
                                        }
                                        add(ContextEntry(rows.getLong(0), rows.getString(1), rows.getString(2), rows.getString(3),
                                            rows.getLong(4), rows.getString(5), rows.getInt(6) == 1))
                                    }
                                }
                            }
                            add(ContextRecord(id, group, runs.getString(1), runs.getString(2), runs.getString(3),
                                runs.getLong(4), runs.getInt(5) == 1, runs.getInt(6) == 1, runs.getInt(7) == 1, entries))
                        }
                    }
                }
            }
            val used = journalFile.length() + walFile.length()
            ContextPage(ContextPreferences(options.enabled, cid in options.off, options.capacityMiB, used, failure, options.archive),
                records, matches.size > 20)
        }
    }

    // One search may encounter the same prompt prefix hundreds of times. Cache only this
    // query's result and the edges needed to match across different neighbouring chunks.
    private class EntrySearch(private val query: String) {
        private class Part(val hit: Boolean, val start: String, val end: String)

        private val overlap = query.length - 1
        private val limit = minOf(1024, 128 * 1024 / query.length)
        private val cache = object : LinkedHashMap<String, Part>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Part>?) = size > limit
        }

        suspend fun matches(db: SQLiteDatabase, cid: String, group: String, byRun: Boolean = false): Boolean {
            val caller = currentCoroutineContext()
            val target = if (byRun) "run" else "grp"
            db.rawQuery("SELECT seq,title,origin FROM entries JOIN runs ON run=runs.id WHERE cid=? AND $target=?",
                arrayOf(cid, group)).use { rows ->
                while (rows.moveToNext()) {
                    caller.ensureActive()
                    if (rows.getString(1).contains(query, true) || rows.getString(2).contains(query, true)) return true
                    db.rawQuery("SELECT hash,data FROM chunks JOIN contents USING(hash) WHERE seq=? ORDER BY pos",
                        arrayOf(rows.getLong(0).toString())).use { parts ->
                        if (matchesContent(parts, caller)) return true
                    }
                }
            }
            return false
        }

        private fun matchesContent(parts: Cursor, caller: CoroutineContext): Boolean {
            fun readText() = GZIPInputStream(parts.getBlob(1).inputStream()).use { it.readBytes().decodeToString() }
            val single = parts.count == 1
            var tail = ""
            while (parts.moveToNext()) {
                caller.ensureActive()
                if (single) return readText().contains(query, true)
                val part = cache.getOrPut(parts.getString(0)) {
                    val text = readText()
                    Part(text.contains(query, true), text.take(overlap), text.takeLast(overlap))
                }
                if (part.hit) return true
                val boundary = tail + part.start
                if (tail.isNotEmpty() && boundary.contains(query, true)) return true
                tail = if (part.end.length == overlap) part.end else boundary.takeLast(overlap)
            }
            return false
        }
    }
}
