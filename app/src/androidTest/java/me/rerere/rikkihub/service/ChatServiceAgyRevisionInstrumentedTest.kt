package me.rerere.rikkihub.service

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AcpSessionManager
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter
import me.rerere.rikkihub.data.cli.AgyWindow
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgyProto
import me.rerere.rikkihub.data.cli.AgyRevisionStore
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.mutation.ConversationBusyException
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.withTestCleanup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import kotlin.uuid.Uuid

/** No installed runtime or account. Only an empty private workspace and its own generated text archive. */
@RunWith(AndroidJUnit4::class)
class ChatServiceAgyRevisionInstrumentedTest {
    private val koin get() = GlobalContext.get()
    private val chat get() = koin.get<ChatService>()
    private val repo get() = koin.get<ConversationRepository>()
    private val sessions get() = koin.get<AcpSessionManager>()
    private val store = AgyRevisionStore(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir)
    private val original = listOf("小艇出发", "沿河航行", "水色浅蓝", "记录于木板", "经过石桥", "抵达港口")

    private suspend fun fixture(signedAnswer: Boolean = false, action: suspend (Conversation, File) -> Unit) {
        val workspaces = koin.get<WorkspaceRepository>()
        val settings = koin.get<SettingsStore>()
        val previousAssistantId = settings.settingsSnapshot().assistantId
        val id = Uuid.random()
        val sid = Uuid.random().toString()
        val workspace = workspaces.create("test-revision-$id", linuxRuntimeIdOverride = null)
        val assistant = Assistant(name = "测试航程", workspaceId = Uuid.parse(workspace.id), contextMessageLimit = 0)
        chat.addConversationReference(id)
        withTestCleanup(
            { chat.stopGeneration(id) },
            { sessions.closeConversation(id) },
            { repo.getConversationById(id)?.let { repo.deleteConversation(it) } },
            { chat.clearConversationErrors(id) },
            { chat.removeConversationReference(id) },
            {
                settings.update { current ->
                    current.copy(
                        assistants = current.assistants.filterNot { it.id == assistant.id },
                        assistantId = if (current.assistantId == assistant.id) previousAssistantId else current.assistantId,
                    )
                }
            },
            { workspaces.delete(workspace.id) },
        ) {
            check(!workspace.remoteEnabled && !workspace.isSharedRuntime && workspace.linuxRuntimeId == null)
            val linux = checkNotNull(workspaces.localLinuxDir(workspace.id)).canonicalFile
            val data = AgyProfileStore.cliDataDir(linux)
            check(!data.exists() && data.mkdirs() && data.canonicalFile == data)
            seed(data, sid, signedAnswer)
            settings.update { it.copy(assistants = it.assistants + assistant) }
            withTimeout(10_000) { settings.settingsFlow.first { s -> s.assistants.any { it.id == assistant.id } } }
            val conversation = Conversation(
                id = id, assistantId = assistant.id,
                messageNodes = original.mapIndexed { index, text ->
                    (if (index % 2 == 0) UIMessage.user(text) else UIMessage.assistant(text)).toMessageNode()
                },
            )
            val cli = ConversationCliSession(
                agentId = CliAgent.AGY, acpSessionId = sid, profileMode = AgyProfileMode.RAW_AGY,
                hostKey = workspace.id, agyVersion = "1.6.1",
                historyFingerprint = CliPrompts.historyFingerprint(conversation.currentMessages),
                localBinding = chat.localAgyBinding(conversation, workspace.id, sid),
            )
            repo.insertConversation(conversation.copy(cliSession = cli))
            chat.initializeConversation(id)
            val current = chat.getConversationFlow(id).value
            assertTrue(chat.canEditAgyHistory(current))
            for (version in listOf(null, "1.5.30", "1.6.0", "1.6.1", "2.0.0-pre")) {
                assertTrue(chat.usesAgyRevision(current.copy(cliSession = cli.copy(agyVersion = version))))
            }
            assertTrue(chat.usesAgyRevision(current.copy(cliSession = cli.copy(acpSessionId = null))))
            assertEquals(sid, current.cliSession?.acpSessionId)
            assertNotEquals(cli.localBinding, chat.localAgyBinding(current.copy(generation = current.generation + 1), workspace.id, sid))
            assertNotEquals(cli.localBinding, chat.localAgyBinding(current, workspace.id, Uuid.random().toString()))
            action(current, data)
        }
    }

    private suspend fun edit(source: Conversation, index: Int, text: String) {
        val node = source.messageNodes[index]
        chat.editMessage(source.id, node.currentMessage.id, listOf(UIMessagePart.Text(text)),
            failIfMissing = true, expectedNodeId = node.id, expectedAgySessionId = source.cliSession?.acpSessionId)
    }

    private suspend fun read(source: Conversation, expected: List<String>): Conversation {
        val saved = checkNotNull(repo.getConversationById(source.id, seedBaseline = false))
        val current = chat.getConversationFlow(source.id).value
        assertEquals(saved.revision, current.revision)
        assertEquals(saved.cliSession, current.cliSession)
        assertEquals(saved.messageNodes.map { it.selectIndex }, current.messageNodes.map { it.selectIndex })
        assertEquals(saved.currentMessages.map { it.id }, current.currentMessages.map { it.id })
        assertEquals(source.messageNodes.map { it.id }, saved.messageNodes.map { it.id })
        assertEquals(expected, saved.currentMessages.map { it.toRawText() })
        val cli = checkNotNull(saved.cliSession)
        val sid = checkNotNull(cli.acpSessionId)
        assertEquals(source.cliSession?.acpSessionId, sid)
        assertFalse(cli.needsHistorySeed)
        assertTrue(cli.agyRevisionPending)
        assertEquals(CliPrompts.historyFingerprint(saved.currentMessages), cli.historyFingerprint)
        val actual = store.verifyReplay(store.linux(source.id, cli), sid, checkNotNull(cli.agyRevisionProof))
        assertEquals(expected.mapIndexed { i, s -> (i % 2 == 1) to s }, actual)
        assertNull(sessions.liveSession(source.id))
        return current
    }

    @Test(timeout = 60_000)
    fun consecutiveWindowTurnsAreVerifiedBeforeASecondCut() = runBlocking {
        fixture { source, data ->
            val sid = checkNotNull(source.cliSession?.acpSessionId)
            for (start in listOf(1, 2)) verifyWindow(data.resolve("window-$start"), sid, start)
        }
    }

    private fun replay(root: File, sid: String) =
        AgyRevisionStore.Replay.mixed(AgyHistoryRewriter.mixedReplay(root, sid)).text

    private fun verifyWindow(root: File, sid: String, start: Int) {
        val trajectory = Uuid.random().toString()
        val complete = original + listOf("第一问", "第一答", "第二问", "第二答", "第三问", "第三答")
        val entries = complete.mapIndexed { i, text -> AgyHistoryRewriter.Entry(i % 2 == 1, text) }
        val full = root.resolve("full")
        val limited = root.resolve("limited")
        val active = root.resolve("active")
        seed(full, sid, false, trajectory)
        seed(limited, sid, false, trajectory)
        seed(active, sid, false, trajectory, complete)
        AgyHistoryRewriter.rewrite(limited, sid, entries.take(original.size), start)
        AgyHistoryRewriter.rewrite(active, sid, entries, start)
        val window = AgyWindow.capture(limited, sid, original.size, start, "a".repeat(64))
        val expected = entries.map { it.assistant to it.before }
        val incorrect = entries.toMutableList().apply { this[lastIndex] = AgyHistoryRewriter.Entry(true, "不同的末答") }
        for (bad in listOf(entries.dropLast(1), entries.dropLast(2), incorrect)) {
            assertTrue(runCatching { window.merge(full, active, sid, bad) }.isFailure)
            assertEquals(expected.take(original.size), replay(full, sid))
        }
        window.merge(full, active, sid, entries)
        assertEquals(expected, replay(full, sid))
        AgyHistoryRewriter.rewrite(full, sid, entries, start + 4)
        assertEquals(expected.drop(start + 4), replay(full, sid))
    }

    @Test(timeout = 60_000)
    fun recoveredWindowErrorsMustBelongToAnAppendedQuestionWithItsOwnAnswer() = runBlocking {
        fixture { source, data ->
            val sid = checkNotNull(source.cliSession?.acpSessionId)
            for (start in listOf(1, 2)) verifyRecoveredWindow(data.resolve("recovered-$start"), sid, start)
        }
    }

    private fun verifyRecoveredWindow(root: File, sid: String, start: Int) {
        val trajectory = Uuid.random().toString()
        val complete = original + listOf("湖岸", "白塔", "船只", "三艘", "天气", "晴朗")
        val entries = complete.mapIndexed { i, text -> AgyHistoryRewriter.Entry(i % 2 == 1, text) }
        val expected = entries.map { it.assistant to it.before }
        val prefix = root.resolve("prefix")
        seed(prefix, sid, false, trajectory, start = start)
        val window = AgyWindow.capture(prefix, sid, original.size, start, "a".repeat(64))
        val cases = mapOf(
            "inside-prefix" to mapOf(5 to listOf(1)),
            "before-prompt" to mapOf(6 to listOf(1)),
            "after-answer" to mapOf(8 to listOf(1)),
            "gap" to mapOf(7 to listOf(1, 3)),
            "missing-first" to mapOf(9 to listOf(2)),
            "interrupted" to mapOf(7 to listOf(1, 2), 9 to listOf(1), 11 to listOf(1, 2, 3)),
            "single" to mapOf(7 to listOf(1)),
            "multiple" to mapOf(7 to listOf(1, 2), 9 to listOf(1), 11 to listOf(1, 2, 3)),
        )
        for ((name, attempts) in cases) {
            val full = root.resolve("$name/full")
            val active = root.resolve("$name/active")
            seed(full, sid, false, trajectory)
            val interrupted = if (name == "interrupted") setOf(7, 11) else emptySet()
            seed(active, sid, false, trajectory, complete, start, attempts, interrupted)
            val originalLog = active.resolve("brain/$sid/.system_generated/logs/transcript_full.jsonl")
            val bytes = originalLog.readBytes()
            val valid = name != "inside-prefix"
            val merged = runCatching { window.merge(full, active, sid, entries) }
            if (valid) merged.getOrThrow()
            assertEquals(name, valid, merged.isSuccess)
            assertTrue(name, originalLog.readBytes().contentEquals(bytes))
            assertEquals(name, if (valid) expected else expected.take(original.size), replay(full, sid))
            if (valid) {
                val changed = entries.mapIndexed { i, e -> if (i == 7) e.copy(after = "灯塔") else e }
                AgyHistoryRewriter.rewrite(full, sid, changed, start + 3)
                assertEquals(name, changed.drop(start + 3).map { it.assistant to it.after }, replay(full, sid))
            }
        }
    }

    @Test(timeout = 60_000)
    fun aColdReadRequiresOneUnambiguousCompletedAnswerAfterTheSealedHistory() = runBlocking {
        fixture { source, data ->
            verifyColdAnswer(data.resolve("cold-answer"), source.id, checkNotNull(source.cliSession))
        }
    }

    private fun verifyColdAnswer(root: File, id: Uuid, cli: ConversationCliSession) {
        val local = AgyRevisionStore(root.apply { check(mkdir()) })
        val linux = root.resolve("original")
        val trajectory = Uuid.random().toString()
        val sid = checkNotNull(cli.acpSessionId)
        val selected = original.take(3).mapIndexed { i, text -> AgyHistoryRewriter.Entry(i == 1, text) }
        seed(AgyProfileStore.cliDataDir(linux), sid, false, trajectory, original.take(2))
        val key = local.prepare(id, cli, linux, selected.take(2))
        val active = cli.copy(agyRevision = key, agyRevisionPending = true, needsHistorySeed = true)
        val revision = local.linux(id, active)
        val pending = active.copy(agyRevisionProof = local.replayProof(revision, sid))
        val data = AgyProfileStore.cliDataDir(revision)
        val cursor = checkNotNull(AgyProfileStore.transcriptCursor(data, sid))
        fun install(rows: List<String>, retries: Map<Int, List<Int>> = emptyMap(), interrupted: Boolean = false) {
            check(data.deleteRecursively())
            seed(data, sid, true, trajectory, rows, attempts = retries,
                interruptedAt = if (interrupted) setOf(3) else emptySet())
        }
        assertNull(local.completedReply(id, pending, selected))
        install(original.take(4))
        val db = data.resolve("conversations/$sid.db")
        val bytes = db.readBytes()
        assertEquals(original[3], local.completedReply(id, pending, selected))
        assertTrue(db.readBytes().contentEquals(bytes))
        assertNull(local.completedReply(Uuid.random(), pending, selected))
        for (changed in listOf(
            pending.copy(localBinding = "other"),
            pending.copy(agyRevisionPending = false),
            pending.copy(needsHistorySeed = false),
            pending.copy(agyRevisionProof = "2." + "0".repeat(64)),
        )) assertNull(local.completedReply(id, changed, selected))
        for (position in selected.indices) {
            val changed = selected.toMutableList()
            changed[position] = AgyHistoryRewriter.Entry(position == 1, "另一版本")
            assertNull(local.completedReply(id, pending, changed))
        }
        for (rows in listOf(
            original, original.take(3), original.take(3) + "\u200b",
            original.take(3) + "⚠ failed to construct executor: example",
            original.take(2) + listOf("额外段落\n\n" + original[2], original[3]),
            listOf("过期记录") + original.drop(1).take(3),
        )) {
            install(rows)
            assertNull(local.completedReply(id, pending, selected))
        }
        val prior = selected.dropLast(1).map { it.assistant to it.before }
        fun reject(name: String) {
            assertNull(name, local.completedReply(id, pending, selected))
            assertTrue(name, runCatching { local.deliveryHistory(id, pending, cursor) }.isFailure)
        }
        for (interrupted in listOf(false, true)) {
            for (count in 1..3) {
                install(original.take(4), mapOf(3 to (1..count).toList()), interrupted)
                assertEquals(original[3], local.completedReply(id, pending, selected))
                val (before, after) = local.deliveryHistory(id, pending, cursor)
                assertEquals(prior, before)
                assertEquals(prior + listOf(false to original[2], true to original[3]), after)
                assertEquals(prior, local.verifyReplayPrefix(revision, sid, checkNotNull(pending.agyRevisionProof)))
            }
        }
        for (name in listOf("missing-answer", "wrong-execution", "unrelated-tool", "error-mismatch", "answer-mismatch")) {
            install(original.take(4), mapOf(3 to listOf(1, 2)), true)
            SQLiteDatabase.openDatabase(db.path, null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { connection ->
                when (name) {
                    "missing-answer" -> connection.execSQL("DELETE FROM steps WHERE idx=6")
                    "wrong-execution" -> connection.execSQL("UPDATE executor_metadata SET data=? WHERE idx=1",
                        arrayOf(number(3, 6) + text(9, "unrelated")))
                    "unrelated-tool" -> connection.execSQL("UPDATE steps SET step_type=132 WHERE idx=4")
                }
            }
            val logs = data.resolve("brain/$sid/.system_generated/logs")
            for (tag in listOf("transcript", "transcript_full")) {
                val file = logs.resolve("$tag.jsonl")
                val current = file.readLines()
                val changed = when (name) {
                    "missing-answer" -> current.dropLast(1)
                    "error-mismatch" -> current.mapIndexed { i, line -> if (i == 3) line.replace("failed to stream", "other stream") else line }
                    "answer-mismatch" -> current.mapIndexed { i, line -> if (i == 6) line.replace(original[3], "另一版本") else line }
                    else -> current
                }.joinToString("\n", postfix = "\n")
                file.writeText(changed)
                logs.resolve("chunks/$tag/00000000.jsonl").writeText(changed)
            }
            if (name == "error-mismatch") assertEquals(original[3], local.completedReply(id, pending, selected))
            else reject(name)
        }
        install(original.take(4), mapOf(3 to listOf(2)), true)
        assertEquals(original[3], local.completedReply(id, pending, selected))
        install(original.take(4), mapOf(3 to listOf(1, 3)), false)
        assertEquals(original[3], local.completedReply(id, pending, selected))
    }

    @Test(timeout = 60_000)
    fun aPublishedRevisionStaysInWalModeAndReplayNeverOpensTheMountedDatabase() = runBlocking {
        fixture { source, _ ->
            val expected = original.toMutableList().apply { this[2] = "河道转弯" }
            edit(source, 2, expected[2])
            val cli = checkNotNull(read(source, expected).cliSession)
            val sid = checkNotNull(cli.acpSessionId)
            val linux = store.linux(source.id, cli)
            val data = AgyProfileStore.cliDataDir(linux)
            val directory = data.resolve("conversations")
            val database = directory.resolve("$sid.db")
            val header = database.readBytes()
            assertEquals(2, header[18].toInt())
            assertEquals(2, header[19].toInt())
            assertEquals(0L, directory.resolve("$sid.db-wal").length())
            fun files() = checkNotNull(directory.listFiles()).associate { it.name to it.readBytes().toList() }
            val previous = files()
            val checked = AgyHistoryRewriter.withCopy(data, sid, SQLiteDatabase.OPEN_READONLY) { copy ->
                val privateFile = File(copy.db.path).canonicalFile
                assertNotEquals(database.canonicalFile, privateFile)
                assertEquals(expected, AgyRevisionStore.Replay.mixed(copy.steps()).text.map { it.second })
                privateFile
            }
            assertFalse(checked.exists())
            val proof = checkNotNull(cli.agyRevisionProof)
            assertEquals(expected, store.verifyReplayPrefix(linux, sid, proof).map { it.second })
            assertEquals(previous, files())
        }
    }

    @Test(timeout = 60_000)
    fun firstSaveOfAnIdenticalTextVersionStillSealsTheOriginalSession() = runBlocking {
        fixture(signedAnswer = true) { source, data ->
            val db = data.resolve("conversations/${source.cliSession?.acpSessionId}.db")
            val originalBytes = db.readBytes()
            edit(source, 2, original[2])
            val selected = read(source, original)
            val node = selected.messageNodes[2]
            assertEquals(2, node.messages.size)
            assertNotEquals(source.currentMessages[2].id, node.currentMessage.id)
            assertNotEquals(source.cliSession?.historyFingerprint, selected.cliSession?.historyFingerprint)
            val revision = checkNotNull(selected.cliSession?.agyRevision)
            chat.selectMessageNode(source.id, node.id, 0, node.currentMessage.id, node.messages.first().id)
            val switched = read(source, original)
            assertEquals(source.currentMessages[2].id, switched.currentMessages[2].id)
            assertEquals(revision, switched.cliSession?.agyRevision)
            assertTrue(originalBytes.contentEquals(db.readBytes()))
        }
    }

    @Test(timeout = 60_000)
    fun historyVersionsArePublishedWithTheSameNativeIdentity() = runBlocking {
        fixture { source, data ->
            val db = data.resolve("conversations/${source.cliSession!!.acpSessionId}.db")
            val oldBytes = db.readBytes()
            val text = original.toMutableList()
            text[2] = "水色翠绿🍃\n安静无风"
            edit(source, 2, text[2])
            val first = read(source, text)
            assertNotEquals(source.cliSession?.historyFingerprint, first.cliSession?.historyFingerprint)
            text[3] = "写在帆布上"
            edit(first, 3, text[3])
            val second = read(source, text)
            assertNotEquals(first.cliSession?.agyRevision, second.cliSession?.agyRevision)
            val user = second.messageNodes[2]
            val answer = second.messageNodes[3]
            assertEquals(2, user.messages.size)
            assertEquals(2, answer.messages.size)
            assertEquals(source.messageNodes.takeLast(2), second.messageNodes.takeLast(2))
            assertTrue(runCatching {
                chat.selectMessageNode(source.id, user.id, 0, user.messages.first().id, user.messages.first().id)
            }.exceptionOrNull() is MutationConflictException)
            assertEquals(second.revision, repo.getConversationById(source.id, false)?.revision)
            chat.selectMessageNode(source.id, user.id, 0, user.currentMessage.id, user.messages.first().id)
            text[2] = original[2]
            val switched = read(source, text)
            assertEquals(answer, switched.messageNodes[3])
            assertEquals(0, switched.messageNodes[2].selectIndex)
            chat.deleteMessage(source.id, answer.currentMessage.id)
            text[3] = original[3]
            val deleted = read(source, text)
            assertEquals(1, deleted.messageNodes[3].messages.size)
            assertEquals(2, deleted.messageNodes[2].messages.size)
            edit(deleted, 2, text[2])
            val repeated = read(source, text)
            assertEquals(3, repeated.messageNodes[2].messages.size)
            assertNotEquals(deleted.currentMessages[2].id, repeated.currentMessages[2].id)
            assertNotEquals(deleted.cliSession?.historyFingerprint, repeated.cliSession?.historyFingerprint)
            assertTrue(db.readBytes().contentEquals(oldBytes))
        }
    }

    @Test(timeout = 60_000)
    fun editingDialogueThatLooksLikeACommandKeepsTheTextAndTheSameSession() = runBlocking {
        fixture { source, _ ->
            val texts = original.toMutableList()
            var current = source
            for (replacement in listOf("!别开门", "/续写", "/compact")) {
                edit(current, 2, replacement)
                texts[2] = replacement
                current = read(source, texts)
                assertTrue(current.currentMessages[2].literalInput)
            }
            val node = current.messageNodes[2]
            // A stale expectedAgySessionId alone must not block editing the selected message.
            chat.editMessage(source.id, node.currentMessage.id, listOf(UIMessagePart.Text("跨会话号编辑")),
                expectedNodeId = node.id, expectedAgySessionId = Uuid.random().toString())
            texts[2] = "跨会话号编辑"
            current = read(source, texts)
            // Editing an outdated message version (stale messageId) still raises MutationConflictException.
            val staleConflict = runCatching {
                chat.editMessage(source.id, node.currentMessage.id, listOf(UIMessagePart.Text("不能覆盖")),
                    expectedNodeId = node.id)
            }.exceptionOrNull()
            assertTrue(staleConflict is MutationConflictException)
            read(source, texts)
        }
    }

    @Test(timeout = 60_000)
    fun invalidInputAndInconsistentNativeFilesPreserveBothHistories() = runBlocking {
        fixture { source, _ ->
            val before = checkNotNull(repo.getConversationById(source.id, seedBaseline = false))
            val node = source.messageNodes[2]
            for (parts in listOf(
                listOf(UIMessagePart.Text("x"), UIMessagePart.Text("y")),
                listOf(UIMessagePart.Image("unused")),
            )) {
                val error = runCatching {
                    chat.editMessage(source.id, node.currentMessage.id, parts, expectedNodeId = node.id, expectedAgySessionId = source.cliSession?.acpSessionId)
                }.exceptionOrNull()
                assertTrue(error is MutationConflictException)
            }
            assertEquals(before.revision, repo.getConversationById(source.id, false)?.revision)
            edit(source, 2, "水色橙黄")
            val good = read(source, original.toMutableList().apply { this[2] = "水色橙黄" })
            val cli = checkNotNull(good.cliSession)
            val data = AgyProfileStore.cliDataDir(store.linux(source.id, cli))
            val chunk = data.resolve("brain/${cli.acpSessionId}/.system_generated/logs/chunks/transcript_full/00000000.jsonl")
            chunk.appendText("incomplete")
            edit(good, 3, "正常保留")
            read(source, original.toMutableList().apply { this[2] = "水色橙黄"; this[3] = "正常保留" })
            assertTrue(runCatching { edit(source, 2, "过时请求") }.exceptionOrNull() is MutationConflictException)
            val last = good.currentMessages.last().id
            val undo = checkNotNull(chat.deleteMessage(source.id, last, deleteVersion = false, expectedSelection = last))
            assertFalse(checkNotNull(repo.getConversationById(source.id, false)).currentMessages.any { it.id == last })
            chat.undoMessageDeletion(source.id, undo)
            assertEquals(last, checkNotNull(repo.getConversationById(source.id, false)).currentMessages.last().id)
        }
    }

    @Test(timeout = 60_000)
    fun concurrentEditsOfTheSameMessageCannotOverwriteEachOther() = runBlocking {
        fixture { source, _ ->
            val results = coroutineScope {
                listOf("清晨", "傍晚").map { replacement ->
                    async(Dispatchers.Default) { runCatching { edit(source, 2, replacement) } }
                }.awaitAll()
            }
            assertEquals(1, results.count { it.isSuccess })
            val other = results.single { it.isFailure }.exceptionOrNull()
            assertTrue(other is MutationConflictException || other is ConversationBusyException)
            val current = chat.getConversationFlow(source.id).value
            val winner = current.currentMessages[2].toRawText()
            assertTrue(winner in setOf("清晨", "傍晚"))
            assertEquals(2, current.messageNodes[2].messages.size)
            read(source, original.toMutableList().apply { this[2] = winner })
        }
    }

    @Test(timeout = 60_000)
    fun missingRuntimeKeepsOneQuestionEvenWhenTheRevisionIsUnavailable() = runBlocking {
        fixture { source, _ ->
            edit(source, 2, "河面转绿")
            val current = read(source, original.toMutableList().apply { this[2] = "河面转绿" })
            val cli = checkNotNull(current.cliSession)
            val owner = checkNotNull(store.linux(current.id, cli).parentFile).resolve("owner")
            val marker = owner.readBytes()
            val question = "刚才记录的河面颜色是什么？"
            owner.writeText("invalid")
            try {
                chat.sendMessage(source.id, listOf(UIMessagePart.Text(question)), expectedCliAgentId = CliAgent.AGY)
                withTimeout(15_000) {
                    chat.errors.first { errors -> errors.any { it.conversationId == source.id } }
                    chat.getGenerationJobStateFlow(source.id).first { it == null }
                }
                assertTrue(chat.getMessageQueueStateIfLoaded(source.id)?.messages.orEmpty().isEmpty())
                assertNull(sessions.liveSession(source.id))
                val stored = checkNotNull(repo.getConversationById(source.id, seedBaseline = false))
                assertEquals(cli, stored.cliSession)
                assertEquals(current.currentMessages.map { it.id }, stored.currentMessages.dropLast(1).map { it.id })
                assertEquals(MessageRole.USER, stored.currentMessages.last().role)
                assertEquals(question, stored.currentMessages.last().toRawText())
                assertEquals(1, stored.currentMessages.count { it.toRawText() == question })

                chat.clearConversationErrors(source.id)
                chat.regenerateAtMessage(source.id, stored.currentMessages.last())
                withTimeout(15_000) {
                    chat.errors.first { errors -> errors.any { it.conversationId == source.id } }
                    chat.getGenerationJobStateFlow(source.id).first { it == null }
                }
                assertNull(sessions.liveSession(source.id))
                val retried = checkNotNull(repo.getConversationById(source.id, seedBaseline = false))
                assertEquals(stored.cliSession, retried.cliSession)
                assertEquals(stored.currentMessages.map { it.id }, retried.currentMessages.map { it.id })
            } finally {
                owner.writeBytes(marker)
            }
        }
    }

    private fun seed(
        data: File,
        sid: String,
        signedAnswer: Boolean,
        trajectory: String = Uuid.random().toString(),
        messages: List<String> = original,
        start: Int = 0,
        attempts: Map<Int, List<Int>> = emptyMap(),
        interruptedAt: Set<Int> = emptySet(),
    ) {
        val db = data.resolve("conversations/$sid.db")
        check(db.parentFile!!.mkdirs())
        val lines = StringBuilder()
        SQLiteDatabase.openDatabase(db.path, null,
            SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { connection ->
            connection.execSQL("CREATE TABLE trajectory_meta(trajectory_id TEXT, cascade_id TEXT)")
            connection.execSQL("INSERT INTO trajectory_meta VALUES(?,?)", arrayOf(trajectory, sid))
            connection.execSQL("CREATE TABLE trajectory_metadata_blob(id TEXT PRIMARY KEY, data BLOB)")
            connection.execSQL("INSERT INTO trajectory_metadata_blob VALUES('main',?)", arrayOf(text(6, sid)))
            connection.execSQL("CREATE TABLE battle_mode_infos(idx INTEGER)")
            connection.execSQL("CREATE TABLE parent_references(idx INTEGER)")
            connection.execSQL("CREATE TABLE steps(idx INTEGER PRIMARY KEY, step_type INTEGER, status INTEGER, step_format INTEGER, " +
                "has_subtrajectory INTEGER, error_details BLOB, permissions BLOB, task_details BLOB, render_info BLOB, metadata BLOB, step_payload BLOB)")
            connection.execSQL("CREATE TABLE executor_metadata(idx INTEGER PRIMARY KEY, data BLOB)")
            connection.execSQL("CREATE TABLE gen_metadata(idx INTEGER PRIMARY KEY, data BLOB, size INTEGER)")
            var physical = 0
            var failedGenerations = 0
            for ((i, body) in messages.withIndex()) {
                if (i < start) continue
                val turn = i / 2 - start / 2
                val execution = "synthetic-${i / 2}"
                val user = i % 2 == 0
                val kind = if (user) 14 else 15
                fun links(index: Int) = text(1, trajectory) + number(2, index) + number(3, turn + failedGenerations) + text(4, sid)
                val interrupted = i in interruptedAt
                val stamp = number(1, i + 1)
                val usage = number(1, 1532) + number(2, 4) + number(3, 1)
                val reason = "failed to stream request: read tcp 192.0.2.1:1234->192.0.2.2:443: read: connection reset by peer"
                if (interrupted) {
                    val index = physical++
                    val metadata = field(1, stamp) + number(3, 2) + field(6, stamp) + field(7, stamp) + field(8, stamp) +
                        field(9, usage) + number(11, 1532) + text(12, execution) + field(20, links(index)) +
                        field(26, stamp) + field(32, stamp) + field(35, stamp)
                    val details = text(2, reason) + number(7, 2)
                    val failed = text(3, "temporary") + field(6, stamp) + field(11, stamp) + number(12, 18) + field(15, stamp)
                    val payload = number(1, 15) + number(4, 7) + field(5, metadata) + field(31, details) + field(20, failed)
                    connection.execSQL("INSERT INTO steps VALUES(?,15,7,0,0,?,NULL,NULL,NULL,?,?)",
                        arrayOf(index, details, metadata, payload))
                    val positions = AgyProto.varint(index) + AgyProto.varint(index + 1)
                    val failedGen = field(1, number(3, 1532)) + field(2, positions) + text(4, execution) +
                        field(5, stamp) + field(8, stamp)
                    connection.execSQL("INSERT INTO gen_metadata VALUES(?,?,?)",
                        arrayOf(turn + failedGenerations, failedGen, failedGen.size))
                    lines.appendLine(buildJsonObject {
                        put("step_index", index)
                        put("type", "PLANNER_RESPONSE")
                        put("source", "MODEL")
                        put("status", "ERROR")
                        put("model", "gemini-4-neon-high")
                        put("input_tokens", 4)
                        put("cache_read_tokens", 0)
                        put("output_tokens", 1)
                        put("thinking", "temporary")
                        put("error", reason)
                        put("error_code", 2)
                        put("created_at", kotlin.time.Instant.fromEpochSeconds((i + 1).toLong()).toString())
                    })
                }
                for ((ordinal, attempt) in attempts[i].orEmpty().withIndex()) {
                    val index = physical++
                    val error = "API error (attempt $attempt): $reason"
                    val meta = field(1, number(1, i + 1)) + number(3, 5) + field(8, number(1, i + 1)) +
                        text(12, execution) + field(20, links(index)) + field(26, number(1, 1)) + field(35, number(1, 1))
                    val detail = text(2, error) + text(6, "s".repeat(38)) + number(7, 2)
                    val step = number(1, 17) + number(4, 3) + field(5, meta) + field(24, field(3, detail) + number(6, 4))
                    connection.execSQL("INSERT INTO steps VALUES(?,17,3,0,0,NULL,NULL,NULL,NULL,?,?)", arrayOf(index, meta, step))
                    lines.appendLine(buildJsonObject {
                        put("step_index", index)
                        put("type", "ERROR_MESSAGE")
                        put("source", "SYSTEM")
                        put("status", "DONE")
                        put("error", error)
                        put("error_code", 2)
                        put("created_at", kotlin.time.Instant.fromEpochSeconds((i + 1).toLong()).toString())
                    })
                    if (interrupted && ordinal == 0) failedGenerations++
                }
                val index = physical++
                val links = links(index)
                val signed = signedAnswer && i == 3 && !interrupted
                val model = when {
                    interrupted -> field(9, usage) + number(11, 1532)
                    signed -> field(9, number(1, 1468)) + number(11, 1468)
                    else -> byteArrayOf()
                }
                val metadata = field(1, stamp) + model + text(12, execution) + field(20, links)
                val marker = when {
                    interrupted -> field(6, stamp) + number(12, 2) + field(14, stamp) + field(15, stamp)
                    signed -> number(12, 2) + field(14, byteArrayOf(3, 0, 9))
                    i in attempts -> number(12, 2)
                    else -> byteArrayOf()
                }
                val content = if (user) field(19, text(2, body) + field(3, text(1, body)))
                    else field(20, text(1, body) + text(8, body) + marker)
                val extra = if (interrupted) field(158, stamp) else byteArrayOf()
                val payload = number(1, kind) + number(4, 3) + field(5, metadata) + extra + content
                connection.execSQL("INSERT INTO steps VALUES(?,?,3,0,0,NULL,NULL,NULL,NULL,?,?)", arrayOf(index, kind, metadata, payload))
                if (!user) {
                    connection.execSQL("INSERT INTO executor_metadata VALUES(?,?)", arrayOf(turn, number(3, index) + text(9, execution)))
                    val request = if (interrupted) number(3, 1532) else field(2, text(3, body))
                    val gen = field(1, request) + field(2, AgyProto.varint(index)) + text(4, execution)
                    connection.execSQL("INSERT INTO gen_metadata VALUES(?,?,?)", arrayOf(turn + failedGenerations, gen, gen.size))
                }
                val row = buildJsonObject {
                    put("step_index", index)
                    put("type", if (user) "USER_INPUT" else "PLANNER_RESPONSE")
                    put("source", if (user) "USER_EXPLICIT" else "MODEL")
                    put("status", "DONE")
                    if (signed) put("model", "gemini-4-neon-xhigh")
                    if (interrupted) {
                        put("model", "gemini-4-neon-high")
                        put("input_tokens", 4)
                        put("cache_read_tokens", 0)
                        put("output_tokens", 1)
                    }
                    put("created_at", kotlin.time.Instant.fromEpochSeconds((i + 1).toLong()).toString())
                    put("content", if (user) "<USER_REQUEST>\n$body\n</USER_REQUEST>\n<ADDITIONAL_METADATA>\n</ADDITIONAL_METADATA>" else body)
                }
                lines.appendLine(row)
            }
        }
        val logs = data.resolve("brain/$sid/.system_generated/logs")
        for (tag in listOf("transcript", "transcript_full")) {
            val dir = logs.resolve("chunks/$tag")
            check(dir.mkdirs())
            logs.resolve("$tag.jsonl").writeText(lines.toString())
            dir.resolve("00000000.jsonl").writeText(lines.toString())
        }
    }

    private fun number(key: Int, value: Int) = AgyProto.varint(key shl 3) + AgyProto.varint(value)
    private fun field(key: Int, value: ByteArray) = AgyProto.varint((key shl 3) or 2) + AgyProto.varint(value.size) + value
    private fun text(key: Int, value: String) = field(key, value.encodeToByteArray())
}
