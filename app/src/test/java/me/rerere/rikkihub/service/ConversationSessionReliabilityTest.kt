package me.rerere.rikkihub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.providers.openai.CodexExplicitFailureException
import me.rerere.ai.provider.providers.openai.CodexExplicitFailureKind
import me.rerere.ai.ui.IMAGE_STAGE_PENDING
import me.rerere.ai.ui.IMAGE_STAGE_PREVIEW
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.imageStageMetadata
import me.rerere.ai.ui.withoutTemporaryImagePreviews
import me.rerere.ai.util.HttpException
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.ImageGenerationFailedException
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.codex.CodexProvider
import me.rerere.rikkihub.data.codex.CodexSelectionError
import me.rerere.rikkihub.data.codex.CodexTurn
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.ReplyPoint
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.ReplyPlan
import java.io.FileNotFoundException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

/**
 * ConversationSession 可靠性原语测试：
 *
 * - 终态落库：普通失败与取消都把半截回复持久化，收尾时 reasoning 封口
 *   ([UIMessagePart.Reasoning.finishedAt])，生成槽位只等落库完成后才释放。
 * - 元数据与全量快照：并发 toggle 按 persistenceMutex 顺序落库且不吞流式
 *   消息；移动会话清 folder/换 assistant 但保留整棵消息树；旧全量快照不能撤回
 *   pin/assistant/title/customSystemPrompt/workspaceCwd；全量保存与 metadata
 *   写双向互斥（同一把 [ConversationSession.withPersistence] 锁）。
 * - 懒加载：并发初始化只加载一次；迟到的 DB 加载不能盖住在途编辑，也不能
 *   盖住已接管生成槽位的会话；取消/失败的 load 可重试；已初始化 session 不重复
 *   加载。
 *
 * 全量持久化与元数据更新共用 persistenceMutex；普通流式内存更新不拿此锁。
 * replaceConversation 保留已发布的元数据，initialize 不覆盖已编辑的内存状态。
 * ChatService 生产对应点：initializeConversation→session.initialize、
 * saveConversation/persistProtocolRollbackState→withPersistence+replaceConversation、
 * toggleConversationPin/moveConversation→updateMetadata、生成 onCompletion→finishGeneration。
 */
class ConversationSessionReliabilityTest {

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun partialReply() = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Reasoning("thinking so far", finishedAt = null),
            UIMessagePart.Text("partial reply"),
            UIMessagePart.Tool(
                toolCallId = "edit-1",
                toolName = "edit_file",
                input = "{}",
                output = listOf(UIMessagePart.Text("file updated")),
            ),
        ),
    )

    // ---------------------------------------------------------------------
    // 终态落库：半截内容持久化 + reasoning 封口 + 槽位释放时序
    // ---------------------------------------------------------------------

    @Test
    fun `failed stream persists partial content for a recreated session`() = runBlocking {
        val scope = newScope()
        val id = Uuid.random()
        var persisted = Conversation.ofId(id)
        val session = ConversationSession(id, persisted, scope, {})
        try {
            session.initialize { persisted }
            val failure = IllegalStateException("connection lost")
            // ChatService 生成循环同款：流中每个 chunk 先进会话态，onCompletion 统一收尾。
            val result = runCatching {
                flow {
                    emit(partialReply())
                    throw failure
                }.onCompletion {
                    session.finishGeneration { persisted = it }
                }.collect { message ->
                    session.replaceConversation(
                        session.state.value.updateCurrentMessages(listOf(message))
                    )
                }
            }
            assertSame(failure, result.exceptionOrNull())

            // 重开（新 session + 持久层快照）必须能还原半截回复，且 reasoning 已封口。
            val reopened = ConversationSession(id, Conversation.ofId(id), scope, {})
            try {
                reopened.initialize { persisted }
                val parts = reopened.state.value.currentMessages.single().parts
                assertEquals("thinking so far", (parts[0] as UIMessagePart.Reasoning).reasoning)
                assertNotNull((parts[0] as UIMessagePart.Reasoning).finishedAt)
                assertEquals(UIMessagePart.Text("partial reply"), parts[1])
                val tool = parts[2] as UIMessagePart.Tool
                assertEquals("edit_file", tool.toolName)
                assertEquals(listOf(UIMessagePart.Text("file updated")), tool.output)
            } finally {
                reopened.cleanup()
            }
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `cancelled generation waits for partial content to be persisted before releasing the slot`() =
        runBlocking {
            val scope = newScope()
            val id = Uuid.random()
            var persisted = Conversation.ofId(id)
            val session = ConversationSession(id, persisted, scope, {})
            try {
                session.initialize { persisted }
                val saving = CompletableDeferred<Unit>()
                val allowSave = CompletableDeferred<Unit>()
                val generation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    flow {
                        emit(partialReply())
                        awaitCancellation()
                    }.onCompletion {
                        session.finishGeneration {
                            saving.complete(Unit)
                            allowSave.await()
                            persisted = it
                        }
                    }.collect { message ->
                        session.replaceConversation(
                            session.state.value.updateCurrentMessages(listOf(message))
                        )
                    }
                }
                session.setJob(generation)
                generation.cancel()

                // 取消已生效，但 NonCancellable 落库还没完：协程未结束、槽位不释放。
                saving.await()
                assertFalse(generation.isCompleted)
                // isActive is already false after cancellation; the non-null job SLOT retains the session.
                assertFalse(session.isGenerating)
                assertSame(generation, session.getJob())
                assertTrue(session.isInUse)

                allowSave.complete(Unit)
                generation.join()

                assertNull(session.getJob())
                assertFalse(session.isGenerating)
                assertEquals(session.state.value, persisted)
                val parts = persisted.currentMessages.single().parts
                assertNotNull((parts[0] as UIMessagePart.Reasoning).finishedAt)
                assertEquals("partial reply", (parts[1] as UIMessagePart.Text).text)
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `finishGeneration seals reasoning across branches and bumps updateAt`() = runBlocking {
        val scope = newScope()
        val id = Uuid.random()
        val sealedAt = kotlin.time.Instant.fromEpochMilliseconds(1)
        val open = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("active branch reasoning", finishedAt = null)),
        )
        val alreadySealed = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("closed branch reasoning", finishedAt = sealedAt)
            ),
        )
        val initial = Conversation.ofId(id)
            .updateCurrentMessages(listOf(UIMessage.user("hi"), open))
            .copy(updateAt = Instant.EPOCH)
        // 第二个分支塞同一节点：收尾必须覆盖全分支，不是只盖 selectIndex。
        val withBranch = initial.copy(
            messageNodes = initial.messageNodes.mapIndexed { i, node ->
                if (i == initial.messageNodes.lastIndex) {
                    node.copy(messages = node.messages + alreadySealed)
                } else node
            }
        )
        val session = ConversationSession(id, withBranch, scope, {})
        try {
            var saved: Conversation? = null
            val finished = session.finishGeneration { saved = it }
            assertSame(finished, saved)

            val node = finished.messageNodes.last()
            val openReasoning = node.messages[0].parts[0] as UIMessagePart.Reasoning
            assertNotNull(openReasoning.finishedAt)
            // 已封口的 reasoning 不被改写
            val sealedReasoning = node.messages[1].parts[0] as UIMessagePart.Reasoning
            assertEquals(sealedAt, sealedReasoning.finishedAt)
            assertTrue(finished.updateAt.isAfter(Instant.EPOCH))
            assertSame(finished, session.state.value)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `metadata persist still completes when the caller is cancelled mid save`() = runBlocking {
        val scope = newScope()
        val id = Uuid.random()
        var persistedPinned: Boolean? = null
        val session = ConversationSession(id, Conversation.ofId(id), scope, {})
        try {
            session.initialize { Conversation.ofId(id) }
            val persistStarted = CompletableDeferred<Unit>()
            val allowPersist = CompletableDeferred<Unit>()
            val writer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                session.updateMetadata(
                    update = { it.copy(isPinned = true) },
                    persist = {
                        persistStarted.complete(Unit)
                        // updateMetadata 的 persist 段在 NonCancellable 中：调用协程被取消
                        // 也不能让列更新写到一半（对应 updatePinStatus 等单列 DAO 写）。
                        allowPersist.await()
                        persistedPinned = it.isPinned
                    },
                )
            }
            persistStarted.await()
            assertTrue(session.state.value.isPinned)
            writer.cancel()
            assertFalse(writer.isCompleted)
            allowPersist.complete(Unit)
            writer.join()
            assertTrue(writer.isCancelled)
            assertEquals(true, persistedPinned)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    // ---------------------------------------------------------------------
    // 元数据列写与全量快照的互斥与排序
    // ---------------------------------------------------------------------

    @Test
    fun `concurrent pin toggles persist in order without replacing streamed messages`() =
        runBlocking {
            val scope = newScope()
            val id = Uuid.random()
            var persisted = Conversation.ofId(id)
            val session = ConversationSession(id, persisted, scope, {})
            try {
                session.initialize { persisted }
                val allowFirstSave = CompletableDeferred<Unit>()
                val writtenPins = mutableListOf<Boolean>()
                // toggleConversationPin 同款路径：updateMetadata(update, persist)。
                // fork 把 updateState 也放进锁内，所以第二个 toggle 读到的一定是
                // 第一个 toggle 之后的状态 —— 两次写必然 true,false 不丢失更新。
                val first = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.updateMetadata(
                        update = { it.copy(isPinned = !it.isPinned) },
                        persist = {
                            allowFirstSave.await()
                            persisted = persisted.copy(isPinned = it.isPinned)
                            writtenPins.add(it.isPinned)
                        },
                    )
                }
                val second = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.updateMetadata(
                        update = { it.copy(isPinned = !it.isPinned) },
                        persist = {
                            persisted = persisted.copy(isPinned = it.isPinned)
                            writtenPins.add(it.isPinned)
                        },
                    )
                }
                // 第一次 toggle 已改内存态、持锁停在 persist；第二次还没进锁。
                assertTrue(session.state.value.isPinned)
                assertFalse(second.isCompleted)

                // metadata 写未落库期间，流式写仍可推进消息树（不占持久化锁）。
                val streaming = session.state.value.updateCurrentMessages(listOf(partialReply()))
                session.replaceConversation(streaming)

                allowFirstSave.complete(Unit)
                first.join()
                second.join()

                assertEquals(listOf(true, false), writtenPins)
                assertFalse(persisted.isPinned)
                assertFalse(session.state.value.isPinned)
                assertEquals(streaming.messageNodes, session.state.value.messageNodes)
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `collaboration permissions publish after commit without losing streamed messages or the latest version`() = runBlocking {
        val scope = newScope()
        val original = Conversation.ofId(Uuid.random()).copy(
            collaborationOverride = CollaborationConfig(enabledSpecialistIds = emptySet()), revision = 8, generation = 3,
        )
        val session = ConversationSession(original.id, original, scope, {})
        val allowed = CollaborationConfig(mode = CollaborationMode.FUSION)
        try {
            session.initialize { original }
            val failure = IllegalStateException("disk full")
            val result = runCatching {
                session.updateCollaboration(original, allowed, persist = { _, _ -> throw failure })
            }
            // Coroutine stack trace recovery may copy the exception and retain the original as its cause.
            assertTrue(generateSequence(result.exceptionOrNull()) { it.cause }.any { it === failure })
            assertEquals(original, session.state.value)

            val commit = CompletableDeferred<Unit>()
            val saving = launch(start = CoroutineStart.UNDISPATCHED) {
                session.updateCollaboration(original, allowed, persist = { current, next ->
                    assertEquals(allowed, next)
                    commit.await()
                    current.revision + 1
                })
            }
            val streaming = original.updateCurrentMessages(listOf(partialReply()))
            session.replaceConversation(streaming)
            assertEquals(original.collaborationOverride, session.state.value.collaborationOverride)
            commit.complete(Unit)
            saving.join()
            assertEquals(streaming.messageNodes, session.state.value.messageNodes)
            val updated = session.replaceConversation(streaming)
            assertEquals(allowed, updated.collaborationOverride)
            assertEquals(9L, updated.revision)
            assertEquals(3L, updated.generation)
            val stale = runCatching {
                session.updateCollaboration(original, null, persist = { _, _ -> error("Stale update reached the DAO") })
            }
            assertTrue(stale.exceptionOrNull() is MutationConflictException)
            assertEquals(updated, session.state.value)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `moving a conversation clears folder and rebinds assistant while keeping full history`() =
        runBlocking {
            val scope = newScope()
            val id = Uuid.random()
            val oldAssistant = Uuid.random()
            val targetAssistant = Uuid.random()
            var persisted = Conversation.ofId(id, assistantId = oldAssistant)
                .updateCurrentMessages(
                    listOf(UIMessage.user("q1"), UIMessage.assistant("a1"), UIMessage.user("q2"))
                )
                .copy(folderId = Uuid.random(), title = "folder chat")
            val session = ConversationSession(id, Conversation.ofId(id), scope, {})
            try {
                session.initialize { persisted }
                val historyNodes = session.state.value.messageNodes

                // moveConversation 同款：换 assistant + 清 folder，一次 metadata 写完成。
                session.updateMetadata(
                    update = { it.copy(assistantId = targetAssistant, folderId = null) },
                    persist = { updated ->
                        persisted = persisted.copy(
                            assistantId = updated.assistantId,
                            folderId = updated.folderId,
                        )
                    },
                )

                assertEquals(targetAssistant, session.state.value.assistantId)
                assertNull(session.state.value.folderId)
                // 元数据写不动消息树
                assertEquals(historyNodes, session.state.value.messageNodes)
                assertEquals(3, session.state.value.currentMessages.size)
                assertEquals("a1", session.state.value.currentMessages[1].toText())
                assertEquals(historyNodes, persisted.messageNodes)
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `stale full snapshot cannot undo pin assistant title system prompt cwd and cli session`() =
        runBlocking {
            val scope = newScope()
            val id = Uuid.random()
            val oldAssistant = Uuid.random()
            val targetAssistant = Uuid.random()
            val targetFolder = Uuid.random()
            val modeInjectionIds = setOf(Uuid.random())
            val lorebookIds = setOf(Uuid.random())
            val session = ConversationSession(id, Conversation.ofId(id, assistantId = oldAssistant), scope, {})
            try {
                session.initialize { Conversation.ofId(id, assistantId = oldAssistant) }

                // 各列更新的生产者（Web patch / App pin / 移动会话）先后写元数据。
                session.updateMetadata(
                    update = { it.copy(isPinned = true) },
                    persist = {},
                )
                session.updateMetadata(
                    update = {
                        it.copy(
                            assistantId = targetAssistant,
                            folderId = targetFolder,
                            title = "renamed",
                            customSystemPrompt = "sys",
                            workspaceCwd = "/workspace/app",
                            modeInjectionIds = modeInjectionIds,
                            lorebookIds = lorebookIds,
                        )
                    },
                    persist = {},
                )
                // CLI 回合把新开的 ACP 会话 id 写进单列。
                val cliSession = me.rerere.rikkihub.data.cli.ConversationCliSession(
                    agentId = me.rerere.rikkihub.data.cli.CliAgent.AGY,
                    acpSessionId = "acp-1",
                )
                session.updateMetadata(update = { it.copy(cliSession = cliSession) }, persist = {})

                // 迟到全量快照：旧 assistant、未 pin、空 title，但带更新的消息树。
                // 生产对应 saveConversation 里 replaceConversation 的合并语义。
                val streamed = partialReply()
                var replacedWith: Conversation? = null
                var oldSeen: Conversation? = null
                val stale = Conversation.ofId(id, assistantId = oldAssistant)
                    .updateCurrentMessages(listOf(UIMessage.user("hi"), streamed))
                    .copy(title = "", isPinned = false, workspaceCwd = null, folderId = null)
                val updated = session.replaceConversation(stale) { new, old ->
                    replacedWith = new
                    oldSeen = old
                }

                // 受保护列全部以内存态为准，消息树采纳快照。
                assertEquals(targetAssistant, updated.assistantId)
                assertEquals(targetFolder, updated.folderId)
                assertTrue(updated.isPinned)
                assertEquals("renamed", updated.title)
                assertEquals("sys", updated.customSystemPrompt)
                assertEquals("/workspace/app", updated.workspaceCwd)
                assertEquals(modeInjectionIds, updated.modeInjectionIds)
                assertEquals(lorebookIds, updated.lorebookIds)
                assertEquals(cliSession, updated.cliSession)
                assertEquals(stale.messageNodes, updated.messageNodes)
                assertSame(updated, replacedWith)
                assertSame(session.state.value, updated)
                assertEquals(targetAssistant, oldSeen!!.assistantId)
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `full snapshot is adopted verbatim before first initialization`() = runBlocking {
        val scope = newScope()
        val id = Uuid.random()
        val snapshotAssistant = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, {})
        try {
            // 会话从未 initialize：没有更可信的内存元数据，快照原样接管（否则分支）。
            val snapshot = Conversation.ofId(id, assistantId = snapshotAssistant)
                .copy(isPinned = true, title = "from store")
            val updated = session.replaceConversation(snapshot)
            assertEquals(snapshot, updated)
            assertEquals(snapshotAssistant, updated.assistantId)
            assertTrue(updated.isPinned)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `metadata edit waits for a suspended full save to finish`() = runBlocking {
        val scope = newScope()
        val id = Uuid.random()
        var persisted = Conversation.ofId(id)
        val session = ConversationSession(id, persisted, scope, {})
        try {
            session.initialize { persisted }
            val allowFullSave = CompletableDeferred<Unit>()
            val metaCalls = mutableListOf<Boolean>()
            val events = mutableListOf<String>()

            // saveConversation 同款：withPersistence { replaceConversation + persist }。
            val fullSave = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                session.withPersistence {
                    val snapshot = session.state.value.updateCurrentMessages(listOf(partialReply()))
                    val updated = session.replaceConversation(snapshot)
                    allowFullSave.await()
                    persisted = updated
                    events += "full-save"
                }
            }
            // toggleConversationPin 同款：metadata 写与全量保存同一把锁。
            val metaWrite = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                session.updateMetadata(
                    update = { it.copy(isPinned = !it.isPinned) },
                    persist = { updated ->
                        metaCalls += updated.isPinned
                        persisted = persisted.copy(isPinned = updated.isPinned)
                        events += "meta-save"
                    },
                )
            }

            assertFalse(metaWrite.isCompleted)
            allowFullSave.complete(Unit)
            fullSave.join()
            metaWrite.join()

            // metadata 写排在全量保存之后：状态已含消息树，落库顺序不乱。
            assertEquals(listOf("full-save", "meta-save"), events)
            assertEquals(listOf(true), metaCalls)
            assertTrue(persisted.isPinned)
            assertEquals(1, persisted.currentMessages.size)
            assertTrue(session.state.value.isPinned)
            assertEquals(persisted.messageNodes, session.state.value.messageNodes)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `full save waits for a suspended metadata persist and then sees pinned state`() =
        runBlocking {
            val scope = newScope()
            val id = Uuid.random()
            var persisted = Conversation.ofId(id)
            val session = ConversationSession(id, persisted, scope, {})
            try {
                session.initialize { persisted }
                val allowMeta = CompletableDeferred<Unit>()
                val events = mutableListOf<String>()
                var savedPinned: Boolean? = null

                val metaWrite = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.updateMetadata(
                        update = { it.copy(isPinned = true) },
                        persist = {
                            allowMeta.await()
                            events += "meta-save"
                        },
                    )
                }
                // finishGeneration 同款（也是 withPersistence 内的全量写）：在 metadata
                // persist 挂起期间不许插进来写一个未 pin 的全量快照。
                val finish = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.finishGeneration { finished ->
                        savedPinned = finished.isPinned
                        events += "full-save"
                        persisted = finished
                    }
                }

                assertFalse(finish.isCompleted)
                allowMeta.complete(Unit)
                metaWrite.join()
                finish.join()

                assertEquals(listOf("meta-save", "full-save"), events)
                assertEquals(true, savedPinned)
                assertTrue(persisted.isPinned)
                assertTrue(session.state.value.isPinned)
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    // ---------------------------------------------------------------------
    // 懒加载与并发初始化
    // ---------------------------------------------------------------------

    @Test
    fun `concurrent initialization loads once without blocking another conversation`() =
        runBlocking {
            val scope = newScope()
            val id = Uuid.random()
            val initial = Conversation.ofId(id)
            val session = ConversationSession(id, initial, scope, {})
            val otherId = Uuid.random()
            val other = ConversationSession(otherId, Conversation.ofId(otherId), scope, {})
            try {
                val loaded = CompletableDeferred<Conversation>()
                var loads = 0
                val first = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.initialize { loads++; loaded.await() }
                }
                val second = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.initialize { loads++; initial }
                }
                // 另一个会话的初始化不共享锁，不被挂起的加载堵住
                other.initialize { Conversation.ofId(otherId) }
                assertFalse(first.isCompleted)
                assertFalse(second.isCompleted)

                val persisted = initial.updateCurrentMessages(listOf(UIMessage.user("history")))
                loaded.complete(persisted)
                first.join()
                second.join()

                assertEquals(1, loads)
                assertEquals(persisted, session.state.value)
            } finally {
                session.cleanup()
                other.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `late database load cannot overwrite a newer conversation update`() = runBlocking {
        val scope = newScope()
        val id = Uuid.random()
        val initial = Conversation.ofId(id)
        val session = ConversationSession(id, initial, scope, {})
        try {
            val loaded = CompletableDeferred<Conversation>()
            val loading = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                session.initialize { loaded.await() }
            }
            // 加载挂起期间内存态被编辑：迟到的 DB 快照必须被丢弃。
            val updated = initial.updateCurrentMessages(listOf(partialReply()))
            session.replaceConversation(updated)
            loaded.complete(initial)
            loading.join()

            assertEquals(updated, session.state.value)
            // 且会话已视为初始化，后续 initialize 一律 no-op。
            session.initialize { error("Initialized session must not reload") }
            assertEquals(updated, session.state.value)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `late load cannot overwrite a session whose generation slot is already taken`() =
        runBlocking {
            val scope = newScope()
            val id = Uuid.random()
            val initial = Conversation.ofId(id)
            val session = ConversationSession(id, initial, scope, {})
            try {
                val loaded = CompletableDeferred<Conversation>()
                val loading = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.initialize { loaded.await() }
                }
                // 加载挂起期间生成任务接管槽位（sendMessage/regenerate 先到）：
                // 即使 state 引用未变，load 结果也不许落回，避免清掉在途生成视图。
                val generation = scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
                session.setJob(generation)
                loaded.complete(initial.updateCurrentMessages(listOf(UIMessage.user("db"))))
                loading.join()

                assertEquals(initial, session.state.value)
                generation.cancel()
                generation.join()
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `cancelled initial load can be retried`() = runBlocking {
        val scope = newScope()
        val id = Uuid.random()
        val initial = Conversation.ofId(id)
        val session = ConversationSession(id, initial, scope, {})
        try {
            val loading = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                session.initialize { awaitCancellation() }
            }
            loading.cancel()
            loading.join()
            val persisted = initial.updateCurrentMessages(listOf(UIMessage.user("history")))
            session.initialize { persisted }
            assertEquals(persisted, session.state.value)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `failed initial load can be retried`() = runBlocking {
        val scope = newScope()
        val id = Uuid.random()
        val initial = Conversation.ofId(id)
        val session = ConversationSession(id, initial, scope, {})
        try {
            // load 抛异常：锁必须释放且 initialized 不能置位，下一次调用重试。
            val first = runCatching {
                session.initialize { error("disk read failed") }
            }
            assertTrue(first.isFailure)
            val persisted = initial.updateCurrentMessages(listOf(UIMessage.user("history")))
            session.initialize { persisted }
            assertEquals(persisted, session.state.value)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `initialized session with no job is not reloaded`() = runBlocking {
        val scope = newScope()
        val id = Uuid.random()
        var persisted = Conversation.ofId(id)
        val session = ConversationSession(id, persisted, scope, {})
        try {
            session.initialize { persisted }
            val streaming = session.state.value.updateCurrentMessages(listOf(partialReply()))
            session.replaceConversation(streaming)

            // 页面返回 / Web 重连 / 元数据路径的前置 initialize 都只是 no-op：
            // 即便槽位为空也不重新读库覆盖内存态。
            assertNull(session.getJob())
            var loads = 0
            repeat(3) {
                session.initialize { loads++; error("Must not reload an initialized session") }
            }
            assertEquals(0, loads)
            assertEquals(streaming.messageNodes, session.state.value.messageNodes)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `metadata edits survive reopening and final generation save`() = runBlocking {
        val scope = newScope()
        val id = Uuid.random()
        val oldAssistant = Uuid.random()
        val targetAssistant = Uuid.random()
        var persisted = Conversation.ofId(id, assistantId = oldAssistant)
            .copy(folderId = Uuid.random())
        val session = ConversationSession(id, Conversation.ofId(id), scope, {})
        try {
            session.initialize { persisted }
            val streaming = session.state.value.updateCurrentMessages(listOf(partialReply()))
            session.replaceConversation(streaming)

            session.updateMetadata(
                update = { it.copy(isPinned = !it.isPinned) },
                persist = { persisted = persisted.copy(isPinned = it.isPinned) },
            )
            session.updateMetadata(
                update = { it.copy(assistantId = targetAssistant, folderId = null) },
                persist = {
                    persisted = persisted.copy(assistantId = it.assistantId, folderId = null)
                },
            )

            // 重新打开活动会话：initialize 不再读库，元数据与流式消息都在。
            session.initialize { error("Returning to an active conversation must not reload") }
            assertTrue(session.state.value.isPinned)
            assertEquals(targetAssistant, session.state.value.assistantId)
            assertNull(session.state.value.folderId)
            assertEquals(streaming.messageNodes, session.state.value.messageNodes)
            assertTrue(persisted.messageNodes.isEmpty())

            // 生成收尾的全量快照带上最新元数据与消息树一起落库。
            session.finishGeneration { persisted = it }
            assertTrue(persisted.isPinned)
            assertEquals(targetAssistant, persisted.assistantId)
            assertNull(persisted.folderId)
            assertEquals(
                streaming.currentMessages.single().id,
                persisted.currentMessages.single().id,
            )
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    // ---------------------------------------------------------------------
    // 生图临时预览投影、停止冻结与工具下标保护、Codex 明确失败分类
    // ---------------------------------------------------------------------

    @Test
    fun `projectForPersistence strips temporary previews without mutating memory and keeps unmarked data URIs guarded`() {
        val convId = Uuid.random()
        val userMsg = UIMessage.user("draw a cat")
        val streamingWithPreview = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("working"),
                UIMessagePart.Image("file:///upload/img1.png"),
                UIMessagePart.Image("data:image/png;base64,TEMP_PREVIEW", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)),
            ),
        )
        val convWithPreview = Conversation.ofId(convId)
            .updateCurrentMessages(listOf(userMsg, streamingWithPreview))

        val projected = convWithPreview.projectForPersistence()
        // In-memory conversation is untouched so active UI preview remains visible
        assertTrue(convWithPreview.currentMessages.last().hasBase64Part())
        // Persisted projection has zero base64 parts and passes ConversationRepository invariant
        assertTrue(projected.messageNodes.none { node -> node.messages.any { it.hasBase64Part() } })
        assertEquals(
            listOf(UIMessagePart.Text("working"), UIMessagePart.Image("file:///upload/img1.png")),
            projected.currentMessages.last().parts,
        )

        // Preview-only assistant node is omitted from persistence instead of writing an empty ghost node
        val previewOnlyAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Image("data:image/png;base64,", metadata = imageStageMetadata(IMAGE_STAGE_PENDING)),
            ),
        )
        val previewOnlyConv = Conversation.ofId(convId)
            .updateCurrentMessages(listOf(userMsg, previewOnlyAssistant))
        val projectedPreviewOnly = previewOnlyConv.projectForPersistence()
        assertEquals(1, projectedPreviewOnly.messageNodes.size)
        assertEquals(userMsg.id, projectedPreviewOnly.currentMessages.single().id)

        // Multi-branch node with preview-only draft keeps previous branch and valid selectIndex
        val oldReply = UIMessage.assistant("old reply")
        val regenConv = Conversation.ofId(
            id = convId,
            messages = listOf(
                MessageNode.of(userMsg),
                MessageNode(messages = listOf(oldReply, previewOnlyAssistant), selectIndex = 1),
            ),
        )
        val projectedRegen = regenConv.projectForPersistence()
        assertEquals(2, projectedRegen.messageNodes.size)
        assertEquals(0, projectedRegen.messageNodes[1].selectIndex)
        assertEquals(oldReply.id, projectedRegen.messageNodes[1].currentMessage.id)

        // Unmarked raw data: URI MUST NOT be silently stripped — keeps ConversationRepository.kt:2609 guard intact!
        val unmarkedDataConv = Conversation.ofId(convId).updateCurrentMessages(
            listOf(
                userMsg,
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Image("data:image/png;base64,RAW_UNMARKED")),
                ),
            )
        )
        val projectedUnmarked = unmarkedDataConv.projectForPersistence()
        assertTrue(projectedUnmarked.currentMessages.last().hasBase64Part())
        val repoGuardFailed = runCatching {
            require(projectedUnmarked.messageNodes.none { node -> node.messages.any { it.hasBase64Part() } })
        }.exceptionOrNull()
        assertTrue(repoGuardFailed is IllegalArgumentException)
    }

    @Test
    fun `markStopped stripping preceding temporary preview preserves CompletedTools merge results without index drift`() =
        runBlocking {
            val scope = newScope()
            val id = Uuid.random()
            val replyId = Uuid.random()
            val tool1 = UIMessagePart.Tool(
                toolCallId = "call_1",
                toolName = "read_file",
                input = """{"path":"a.txt"}""",
            )
            val tool2 = UIMessagePart.Tool(
                toolCallId = "call_2",
                toolName = "read_file",
                input = """{"path":"b.txt"}""",
            )
            val streamingReply = UIMessage(
                id = replyId,
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Image("data:image/png;base64,PREVIEW", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)),
                    tool1,
                    tool2,
                ),
            )
            val initial = Conversation.ofId(id)
                .updateCurrentMessages(listOf(UIMessage.user("inspect and draw"), streamingReply))
            val session = ConversationSession(id, initial, scope, {})
            try {
                val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
                session.setJob(job)
                session.noteReply(job, streamingReply)

                val completedTools = GenerationLoop.CompletedTools()
                val executed1 = tool1.copy(
                    output = listOf(UIMessagePart.Text("content-a")),
                    finishedAt = kotlin.time.Instant.fromEpochMilliseconds(100),
                )
                val executed2 = tool2.copy(
                    output = listOf(UIMessagePart.Text("content-b")),
                    finishedAt = kotlin.time.Instant.fromEpochMilliseconds(200),
                )
                // Recorded at pre-strip indexes 1 and 2
                completedTools.record(replyId, 1, executed1)
                completedTools.record(replyId, 2, executed2)

                assertTrue(session.markStopped(replyId))
                val frozen = session.finishReply(job)
                assertNotNull(frozen)
                assertFalse("frozen reply must strip temporary preview", frozen!!.hasBase64Part())
                assertEquals(2, frozen.parts.size)

                // After stripping TempPreview, tools shifted to indexes 0 and 1; merge must recover both results!
                val merged = completedTools.merge(frozen)
                val mergedTools = merged.getTools()
                assertEquals(2, mergedTools.size)
                assertTrue(mergedTools[0].isExecuted)
                assertEquals(listOf(UIMessagePart.Text("content-a")), mergedTools[0].output)
                assertTrue(mergedTools[1].isExecuted)
                assertEquals(listOf(UIMessagePart.Text("content-b")), mergedTools[1].output)

                job.cancel()
                job.join()
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `markStopped on preview-only assistant placeholder removes ghost bubble instead of freezing INCOMPLETE`() =
        runBlocking {
            val scope = newScope()
            val id = Uuid.random()
            val userMsg = UIMessage.user("draw a dragon")
            val placeholderId = Uuid.random()
            val placeholder = UIMessage(
                id = placeholderId,
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Image("data:image/png;base64,PREVIEW", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)),
                ),
            )
            val initial = Conversation.ofId(id).updateCurrentMessages(listOf(userMsg, placeholder))
            val session = ConversationSession(id, initial, scope, {})
            try {
                val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
                session.setJob(job)
                session.noteReply(job, placeholder)

                assertTrue(session.markStopped(placeholderId))
                assertNull("preview-only stop must keep stoppedReply null", session.finishReply(job))
                assertNull(session.replyMessageId.value)
                assertEquals(1, session.state.value.messageNodes.size)
                assertEquals(userMsg.id, session.state.value.currentMessages.single().id)
                assertTrue(session.state.value.messageNodes.none { node -> node.messages.any { it.hasBase64Part() } })

                job.cancel()
                job.join()
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `shouldPauseCodexTurnOnFailure isolates explicit image or param rejections from paused interrupted state`() {
        // Explicit image/param/content rejections with zero executed local tools MUST NOT set paused/interrupted
        assertFalse(shouldPauseCodexTurnOnFailure(HttpException("Codex HTTP 400 invalid_value · complexity", 400), executedLocalTool = false))
        assertFalse(shouldPauseCodexTurnOnFailure(IllegalStateException("Codex HTTP 400 image_generation_user_error · complexity"), executedLocalTool = false))
        assertFalse(shouldPauseCodexTurnOnFailure(IllegalStateException("Image generation failed"), executedLocalTool = false))
        assertFalse(shouldPauseCodexTurnOnFailure(IllegalStateException("Image generation ended without a final image"), executedLocalTool = false))
        assertFalse(shouldPauseCodexTurnOnFailure(ImageGenerationFailedException("corrupted image"), executedLocalTool = false))
        assertFalse(shouldPauseCodexTurnOnFailure(IllegalStateException("content_policy_violation: blocked"), executedLocalTool = false))

        // Selection errors, uncertain delivery, interrupted stream, transport drops, and 5xx MUST still pause
        assertTrue(shouldPauseCodexTurnOnFailure(CodexSelectionError(listOf("account")), executedLocalTool = false))
        assertTrue(shouldPauseCodexTurnOnFailure(CodexProvider.DeliveryUncertain(), executedLocalTool = false))
        assertTrue(shouldPauseCodexTurnOnFailure(CodexProvider.FinalAnswerInterruptedException(IOException("eof")), executedLocalTool = false))
        assertTrue(shouldPauseCodexTurnOnFailure(IOException("socket reset"), executedLocalTool = false))
        assertTrue(shouldPauseCodexTurnOnFailure(HttpException("Codex HTTP 502 bad gateway", 502), executedLocalTool = false))

        // Once ANY local tool executed in this turn, even an image failure MUST pause to avoid re-running tools
        assertTrue(shouldPauseCodexTurnOnFailure(HttpException("Codex HTTP 400 invalid_value · complexity", 400), executedLocalTool = true))
        assertTrue(shouldPauseCodexTurnOnFailure(ImageGenerationFailedException("failed"), executedLocalTool = true))

        // ImageGenerationFailedException wrapping disk IOException must NOT pause as interrupted
        assertFalse(
            shouldPauseCodexTurnOnFailure(
                ImageGenerationFailedException("Failed to save generated image", cause = IOException("ENOSPC")),
                executedLocalTool = false,
            )
        )
        // incomplete:content_filter and missing Codex local replay image must NOT pause as interrupted
        assertFalse(
            shouldPauseCodexTurnOnFailure(
                IllegalStateException("Codex: incomplete:content_filter"),
                executedLocalTool = false,
            )
        )
        assertFalse(
            shouldPauseCodexTurnOnFailure(
                IllegalStateException("Unable to encode Codex image", FileNotFoundException("missing.png")),
                executedLocalTool = false,
            )
        )
        assertFalse(
            shouldPauseCodexTurnOnFailure(
                CodexExplicitFailureException(
                    kind = CodexExplicitFailureKind.LOCAL_IMAGE_UNAVAILABLE,
                    message = "Unable to encode Codex image",
                    cause = FileNotFoundException("missing.png"),
                ),
                executedLocalTool = false,
            )
        )
        assertFalse(
            shouldPauseCodexTurnOnFailure(
                HttpException(
                    message = "Request rejected",
                    cause = CodexExplicitFailureException(
                        kind = CodexExplicitFailureKind.CONTENT_REJECTED,
                        message = "Request rejected",
                        errorCode = "content_policy_violation",
                    ),
                ),
                executedLocalTool = false,
            )
        )
        assertFalse(
            shouldPauseCodexTurnOnFailure(
                HttpException(
                    message = "Bad parameter",
                    cause = CodexExplicitFailureException(
                        kind = CodexExplicitFailureKind.PARAMETER_REJECTED,
                        message = "Bad parameter",
                        errorCode = "invalid_value",
                        param = "complexity",
                    ),
                ),
                executedLocalTool = false,
            )
        )
        assertFalse(
            shouldPauseCodexTurnOnFailure(
                IllegalStateException(
                    "Codex HTTP 400 content_policy_violation",
                    HttpException(
                        message = "Codex HTTP 400 content_policy_violation",
                        statusCode = 400,
                        cause = CodexExplicitFailureException(
                            kind = CodexExplicitFailureKind.CONTENT_REJECTED,
                            message = "Codex HTTP 400 content_policy_violation",
                            errorCode = "content_policy_violation",
                        ),
                    ),
                ),
                executedLocalTool = false,
            )
        )
    }

    @Test
    fun `markStopped on regenerate preview-only draft keeps ReplyPlan attempts non-empty and restores original branch`() =
        runBlocking {
            val scope = newScope()
            val convId = Uuid.random()
            val userMsg = UIMessage.user("draw a mountain")
            val oldReply = UIMessage.assistant("old answer")
            val otherReply = UIMessage.assistant("other answer")
            val newAttemptId = Uuid.random()
            val previewDraft = UIMessage(
                id = newAttemptId,
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Image("data:image/png;base64,PREVIEW", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)),
                ),
            )
            val anchorNode = MessageNode(
                messages = listOf(oldReply, otherReply, previewDraft),
                selectIndex = 2,
            )
            val baseConv = Conversation.ofId(
                id = convId,
                messages = listOf(
                    MessageNode.of(userMsg),
                    anchorNode.copy(messages = listOf(oldReply, otherReply), selectIndex = 0),
                ),
            )
            val liveConv = baseConv.copy(
                messageNodes = listOf(MessageNode.of(userMsg), anchorNode),
            )
            val session = ConversationSession(convId, liveConv, scope, {})
            val point = ReplyPoint(
                chatId = convId,
                generation = baseConv.generation,
                epoch = baseConv.replyEpoch,
                assistantId = baseConv.assistantId,
                questionNode = baseConv.messageNodes[0].id,
                question = userMsg.id,
                anchor = anchorNode.id,
                from = oldReply.id,
                to = newAttemptId,
                stamp = "stamp",
            )
            session.replyPlan = ReplyPlan(
                current = baseConv,
                target = liveConv,
                point = point,
                operation = Uuid.random(),
                sourceKey = null,
                targetKey = null,
                stamp = "stamp",
                regenerate = true,
                attempts = listOf(newAttemptId),
            )
            try {
                val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
                session.setJob(job)
                session.noteReply(job, previewDraft)

                assertTrue(session.markStopped(newAttemptId))
                val planAfterStop = session.replyPlan
                assertNotNull("ReplyPlan must stay attached for failure restoration", planAfterStop)
                assertTrue(
                    "ReplyPlan.attempts must never become empty (prevents NoSuchElementException on last())",
                    planAfterStop!!.attempts.isNotEmpty(),
                )
                assertEquals(newAttemptId, planAfterStop.attempts.last())
                assertNull(session.finishReply(job))
                assertEquals(oldReply.id, session.state.value.messageNodes[1].currentMessage.id)
                assertEquals(0, session.state.value.messageNodes[1].selectIndex)
                assertFalse(session.state.value.messageNodes[1].messages.any { it.id == newAttemptId })

                job.cancel()
                job.join()
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `projectForPersistence and finishGeneration drop emptied single-image failure draft with usage while keeping historical records`() =
        runBlocking {
            val scope = newScope()
            val convId = Uuid.random()
            val userMsg = UIMessage.user("draw a cat")
            // Historical saved empty assistant record (e.g. legacy DB entry) must NOT be deleted
            val historicalEmpty = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = emptyList(),
                usageComplete = null,
                finishedAt = kotlinx.datetime.LocalDateTime(2026, 1, 1, 12, 0),
            )
            // Current step draft whose sole image failed persistence (removeImagePart left empty parts, Usage chunk already arrived)
            val emptiedDraftId = Uuid.random()
            val emptiedDraftWithUsage = UIMessage(
                id = emptiedDraftId,
                role = MessageRole.ASSISTANT,
                parts = emptyList(),
                usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15),
                lastUsage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15),
                stepCount = 1,
                usageComplete = false,
                finishedAt = null,
            )
            val conv = Conversation.ofId(
                id = convId,
                messages = listOf(
                    MessageNode.of(userMsg),
                    MessageNode.of(historicalEmpty),
                    MessageNode.of(emptiedDraftWithUsage),
                ),
            )

            // Standalone projectForPersistence drops the emptied in-flight draft even with usage, keeps historical record
            val projected = conv.projectForPersistence()
            assertEquals(2, projected.messageNodes.size)
            assertEquals(historicalEmpty.id, projected.messageNodes[1].currentMessage.id)

            // finishGeneration also removes the ghost bubble from session state and saved snapshot
            val session = ConversationSession(convId, conv, scope, {})
            try {
                val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
                session.setJob(job)
                session.noteReply(job, emptiedDraftWithUsage)
                var saved: Conversation? = null
                session.finishGeneration { saved = it }
                assertNotNull(saved)
                assertEquals(2, saved!!.messageNodes.size)
                assertEquals(historicalEmpty.id, saved.messageNodes[1].currentMessage.id)
                assertEquals(2, session.state.value.messageNodes.size)

                job.cancel()
                job.join()
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `CompletedTools merge uses exact original part indexes without fuzzy cross-assignment on duplicate or blank toolCallIds`() =
        runBlocking {
            val scope = newScope()
            val id = Uuid.random()
            val replyId = Uuid.random()
            // Two identical blank-ID tool calls with identical name and input:
            // index 0 = temporary preview image (stripped on stop)
            // index 1 = first blank-id tool (NOT executed)
            // index 2 = second blank-id tool (executed -> "second-result")
            val blankTool = UIMessagePart.Tool(
                toolCallId = "",
                toolName = "run_cmd",
                input = """{"cmd":"ls"}""",
            )
            val streamingReply = UIMessage(
                id = replyId,
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Image("data:image/png;base64,PREVIEW", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)),
                    blankTool,
                    blankTool,
                ),
            )
            val initial = Conversation.ofId(id)
                .updateCurrentMessages(listOf(UIMessage.user("run twice"), streamingReply))
            val session = ConversationSession(id, initial, scope, {})
            try {
                val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
                session.setJob(job)
                session.noteReply(job, streamingReply)

                val completedTools = GenerationLoop.CompletedTools()
                // ONLY original index 2 completed; original index 1 did NOT complete
                val executedSecond = blankTool.copy(
                    output = listOf(UIMessagePart.Text("second-result")),
                    finishedAt = kotlin.time.Instant.fromEpochMilliseconds(200),
                )
                completedTools.record(replyId, 2, executedSecond)

                assertTrue(session.markStopped(replyId))
                val frozen = session.finishReply(job)
                assertNotNull(frozen)
                assertEquals(2, frozen!!.parts.size)

                val merged = completedTools.merge(frozen)
                val mergedTools = merged.getTools()
                assertEquals(2, mergedTools.size)
                assertFalse(
                    "Original index 1 must stay unexecuted and NEVER receive original index 2's result",
                    mergedTools[0].isExecuted,
                )
                assertTrue("Original index 2 must receive its exact result", mergedTools[1].isExecuted)
                assertEquals(listOf(UIMessagePart.Text("second-result")), mergedTools[1].output)

                // Also verify already-executed identical blank-id tool at index 0 + preview at index 1 + pending identical blank-id tool at index 2
                val reply2Id = Uuid.random()
                val alreadyExecuted0 = blankTool.copy(
                    output = listOf(UIMessagePart.Text("first-already-done")),
                    finishedAt = kotlin.time.Instant.fromEpochMilliseconds(100),
                )
                val completed2 = GenerationLoop.CompletedTools()
                completed2.record(reply2Id, 0, alreadyExecuted0)
                completed2.record(reply2Id, 2, executedSecond)
                val raw2 = UIMessage(
                    id = reply2Id,
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        alreadyExecuted0,
                        UIMessagePart.Image("data:image/png;base64,PREVIEW", metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW)),
                        blankTool,
                    ),
                )
                val stripped2 = raw2.withoutTemporaryImagePreviews(trackPartIndexes = true)
                val merged2 = completed2.merge(stripped2)
                assertEquals(listOf(UIMessagePart.Text("first-already-done")), merged2.getTools()[0].output)
                assertEquals(listOf(UIMessagePart.Text("second-result")), merged2.getTools()[1].output)

                job.cancel()
                job.join()
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `resolveCodexTargetModelUuid prioritizes trial then turn then paused queue head then pending regenerate then fallback`() {
        val modelA = Uuid.random()
        val modelB = Uuid.random()
        val modelC = Uuid.random()
        val modelD = Uuid.random()
        val modelDefault = Uuid.random()
        val queue = MessageQueue()
        queue.enqueue(QueuedMessage(parts = listOf(UIMessagePart.Text("hi")), modelOverrideId = modelB))
        queue.pause()
        // When paused, peekNext() is null, so paused queue head must still be read from state.value.messages.firstOrNull()
        assertNull(queue.peekNext())
        assertEquals(modelB, queue.state.value.messages.firstOrNull()?.modelOverrideId)

        val lookup = CodexModelLookup(
            queuedHeadModelOverrideId = queue.state.value.messages.firstOrNull()?.modelOverrideId,
            pendingRegenerateModelUuid = modelC.toString(),
            sessionModelOverrideId = modelD,
            assistantDefaultModelId = modelDefault,
            globalDefaultModelId = modelDefault,
            findModelUuid = { it.toString() },
        )

        // 1. dialog.trial modelUuid wins over turn, paused queue head, and default
        val trialDialog = CodexDialog(
            trial = "acc-1/$modelA/image_generation_plan",
            turn = CodexTurn("r1", "acc-1", "m", true, false, 4000, paused = true, modelUuid = modelD.toString()),
        )
        assertEquals(modelA.toString(), resolveCodexTargetModelUuid(trialDialog, lookup))

        // 2. dialog.turn.modelUuid wins when dialog.trial is absent
        assertEquals(modelD.toString(), resolveCodexTargetModelUuid(trialDialog.copy(trial = null), lookup))

        // 3. Paused queue head (modelB) wins when trial and turn are absent (never mis-targets default modelA/modelDefault!)
        assertEquals(modelB.toString(), resolveCodexTargetModelUuid(CodexDialog(conflict = "image_generation_plan"), lookup))

        // 4. Pending regenerate modelUuid wins when queue is empty
        val emptyQueueLookup = lookup.copy(queuedHeadModelOverrideId = null)
        assertEquals(modelC.toString(), resolveCodexTargetModelUuid(CodexDialog(conflict = "image_generation_plan"), emptyQueueLookup))

        // 5. Fallback to session override -> assistant default when everything else is absent
        val fallbackLookup = emptyQueueLookup.copy(pendingRegenerateModelUuid = null)
        assertEquals(modelD.toString(), resolveCodexTargetModelUuid(CodexDialog(conflict = "image_generation_plan"), fallbackLookup))
        assertEquals(
            modelDefault.toString(),
            resolveCodexTargetModelUuid(CodexDialog(conflict = "image_generation_plan"), fallbackLookup.copy(sessionModelOverrideId = null)),
        )

        // 6. applyCodexResumeDialog disables image generation ONLY on paused queue model B (not default modelDefault),
        //    clears approvedImageTrial while keeping an unrelated audio approvedTrial intact
        val pausedQueueDialog = CodexDialog(
            conflict = "trial",
            trial = "acc-1/$modelB/image_generation_plan",
            approvedTrial = "acc-1/$modelB/audio",
            approvedImageTrial = "acc-1/$modelB/image_generation_plan",
        )
        val disabled = applyCodexResumeDialog(
            dialog = pausedQueueDialog,
            lookup = lookup,
            key = null,
            once = false,
            normal = false,
            disableImageGen = true,
        )
        assertEquals(mapOf(modelB.toString() to false), disabled.imageGeneration)
        assertNull(disabled.conflict)
        assertNull(disabled.trial)
        assertNull(disabled.approvedImageTrial)
        assertEquals("acc-1/$modelB/audio", disabled.approvedTrial)

        // Switching to another account clears trial permits bound to the old account
        val switched = applyCodexResumeDialog(
            dialog = pausedQueueDialog,
            lookup = lookup,
            key = "acc-2",
            once = false,
            normal = false,
            disableImageGen = false,
        )
        assertEquals("acc-2", switched.account)
        assertNull(switched.approvedTrial)
        assertNull(switched.approvedImageTrial)
    }

    @Test
    fun `PendingCodexRegenerate validates exact target conversation state and clears on new run or cleanup`() =
        runBlocking {
            val scope = newScope()
            val convId = Uuid.random()
            val assistantId = Uuid.random()
            val userMsg = UIMessage.user("draw a cat")
            val oldReply = UIMessage.assistant("old")
            val altReply = UIMessage.assistant("alt")
            val initial = Conversation.ofId(
                id = convId,
                assistantId = assistantId,
                messages = listOf(
                    MessageNode.of(userMsg),
                    MessageNode(messages = listOf(oldReply, altReply), selectIndex = 0),
                ),
            )
            val pending = PendingCodexRegenerate(
                message = oldReply,
                regenerateAssistantMsg = true,
                modelUuid = "model-b",
                expectedGeneration = initial.generation,
                expectedAssistantId = initial.assistantId,
                expectedReplyEpoch = initial.replyEpoch,
                expectedPathStamp = initial.replyPathStamp,
            )

            assertTrue(pending.isValidFor(initial, "model-b"))
            // Model switch invalidates pending regenerate (C-P1-E)
            assertFalse(pending.isValidFor(initial, "model-other"))
            assertFalse(pending.isValidFor(initial, null))
            // Branch switch invalidates pending regenerate
            val switchedBranch = initial.copy(
                messageNodes = listOf(initial.messageNodes[0], initial.messageNodes[1].copy(selectIndex = 1)),
            )
            assertFalse(pending.isValidFor(switchedBranch, "model-b"))
            // Generation / epoch / assistant drift or CLI session invalidates pending regenerate
            assertFalse(pending.isValidFor(initial.copy(generation = initial.generation + 1), "model-b"))
            assertFalse(pending.isValidFor(initial.copy(replyEpoch = initial.replyEpoch + 1), "model-b"))
            assertFalse(pending.isValidFor(initial.copy(assistantId = Uuid.random()), "model-b"))
            assertFalse(pending.isValidFor(initial.copy(cliSession = ConversationCliSession(agentId = CliAgent.AGY)), "model-b"))
            // Deleted target message invalidates pending regenerate
            assertFalse(pending.isValidFor(initial.copy(messageNodes = listOf(initial.messageNodes[0])), "model-b"))

            val session = ConversationSession(convId, initial, scope, {})
            try {
                session.pendingCodexRegenerate = pending
                session.beginMessageRun(QueuedMessage(parts = listOf(UIMessagePart.Text("next"))))
                assertNull("Starting a new message run must clear pending regenerate", session.pendingCodexRegenerate)

                session.pendingCodexRegenerate = pending
                session.cleanup()
                assertNull("Session cleanup must clear pending regenerate", session.pendingCodexRegenerate)
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `C-P1-E decideCodexResumeAction prioritizes valid regenerate over queue and aborts stale regenerate without leaking trials`() {
        val convId = Uuid.random()
        val assistantId = Uuid.random()
        val userMsg = UIMessage.user("draw a cat")
        val oldReply = UIMessage.assistant("old")
        val conv = Conversation.ofId(
            id = convId,
            assistantId = assistantId,
            messages = listOf(MessageNode.of(userMsg), MessageNode.of(oldReply)),
        )
        val pending = PendingCodexRegenerate(
            message = oldReply,
            regenerateAssistantMsg = true,
            modelUuid = "model-a",
            expectedGeneration = conv.generation,
            expectedAssistantId = conv.assistantId,
            expectedReplyEpoch = conv.replyEpoch,
            expectedPathStamp = conv.replyPathStamp,
        )

        val regenTrialBefore = CodexDialog(
            conflict = "trial",
            trial = "acc-1/model-a/image_generation_plan",
            approvedImageTrial = "acc-1/model-a/image_generation_plan",
        )
        val updatedNoTurn = regenTrialBefore.copy(conflict = null, trial = null)

        // 1. Conflict from regenerate + non-empty queue + matching model -> RESUME_REGENERATE (never stolen by queue!)
        assertEquals(
            CodexResumeAction.RESUME_REGENERATE,
            decideCodexResumeAction(
                beforeDialog = regenTrialBefore,
                updatedDialog = updatedNoTurn,
                pendingRegenerate = pending,
                conversation = conv,
                currentModelUuid = "model-a",
                targetModelUuid = "model-a",
                hasQueuedMessages = true,
            ),
        )

        // 2. User switched model to model-b -> ABORT_STALE_REGENERATE (never regenerates wrong model, never hands trial to queue!)
        assertEquals(
            CodexResumeAction.ABORT_STALE_REGENERATE,
            decideCodexResumeAction(
                beforeDialog = regenTrialBefore,
                updatedDialog = updatedNoTurn,
                pendingRegenerate = pending,
                conversation = conv,
                currentModelUuid = "model-b",
                targetModelUuid = "model-a",
                hasQueuedMessages = true,
            ),
        )

        // 3. Conversation branch/epoch drifted -> ABORT_STALE_REGENERATE even with non-empty queue
        assertEquals(
            CodexResumeAction.ABORT_STALE_REGENERATE,
            decideCodexResumeAction(
                beforeDialog = regenTrialBefore,
                updatedDialog = updatedNoTurn,
                pendingRegenerate = pending,
                conversation = conv.copy(replyEpoch = conv.replyEpoch + 1),
                currentModelUuid = "model-a",
                targetModelUuid = "model-a",
                hasQueuedMessages = true,
            ),
        )

        // 4. Non-trial conflict from regenerate (trial == null, targetModelUuid == model-a) -> still prioritizes regenerate
        val nonTrialBefore = CodexDialog(conflict = "image")
        assertEquals(
            CodexResumeAction.RESUME_REGENERATE,
            decideCodexResumeAction(
                beforeDialog = nonTrialBefore,
                updatedDialog = CodexDialog(),
                pendingRegenerate = pending,
                conversation = conv,
                currentModelUuid = "model-a",
                targetModelUuid = "model-a",
                hasQueuedMessages = true,
            ),
        )

        // 5. Conflict from a DIFFERENT model in queue -> RESUME_QUEUE
        val queueTrialBefore = CodexDialog(conflict = "trial", trial = "acc-1/model-queue/image_generation_plan")
        assertEquals(
            CodexResumeAction.RESUME_QUEUE,
            decideCodexResumeAction(
                beforeDialog = queueTrialBefore,
                updatedDialog = CodexDialog(approvedImageTrial = "acc-1/model-queue/image_generation_plan"),
                pendingRegenerate = pending,
                conversation = conv,
                currentModelUuid = "model-a",
                targetModelUuid = "model-queue",
                hasQueuedMessages = true,
            ),
        )

        // 6. Paused turn always wins -> RESUME_PAUSED_TURN
        val pausedTurn = CodexTurn("r1", "acc-1", "m", true, false, 4000, paused = true, modelUuid = "model-a")
        assertEquals(
            CodexResumeAction.RESUME_PAUSED_TURN,
            decideCodexResumeAction(
                beforeDialog = CodexDialog(turn = pausedTurn, conflict = "interrupted"),
                updatedDialog = CodexDialog(turn = pausedTurn),
                pendingRegenerate = pending,
                conversation = conv,
                currentModelUuid = "model-b",
                targetModelUuid = "model-a",
                hasQueuedMessages = true,
            ),
        )
    }

    @Test
    fun `C-P0-B configuration undo persistence projects temporary image preview without mutating live memory`() {
        val convId = Uuid.random()
        val liveReplyId = Uuid.random()
        val livePreviewReply = UIMessage(
            id = liveReplyId,
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Generating..."),
                UIMessagePart.Image(
                    url = "data:image/png;base64,LIVE_PREVIEW_BLOB",
                    metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW),
                ),
            ),
        )
        val current = Conversation.ofId(
            id = convId,
            messages = listOf(MessageNode.of(UIMessage.user("draw")), MessageNode.of(livePreviewReply)),
        ).copy(title = "Edited Title", customSystemPrompt = "New Prompt")

        // Simulate configuration undo restoring metadata while image generation preview is live in memory
        val next = current.copy(title = "Original Title", customSystemPrompt = "Old Prompt")
        assertTrue(
            "Raw in-memory next still carries live preview (would trip ConversationRepository hasBase64Part assert)",
            next.messageNodes.any { node -> node.messages.any { it.hasBase64Part() } },
        )

        val persistedCopy = next.projectForPersistence(transientReplyId = liveReplyId)
        assertFalse(
            "Projected DB copy must contain zero base64 parts so persistConversationCas passes ConversationRepository assert",
            persistedCopy.messageNodes.any { node -> node.messages.any { it.hasBase64Part() } },
        )
        assertEquals("Original Title", persistedCopy.title)
        assertEquals("Old Prompt", persistedCopy.customSystemPrompt)
        // Live memory next remains untouched with its preview image
        assertEquals(2, next.messageNodes[1].currentMessage.parts.size)
        assertTrue(next.messageNodes[1].currentMessage.hasBase64Part())
    }

    @Test
    fun `C-P1-F finishGenerationAfterStream failure drops emptied transient draft by attempt id even with finishedAt while keeping historical records`() =
        runBlocking {
            val scope = newScope()
            val convId = Uuid.random()
            val userMsg = UIMessage.user("draw")
            val historicalEmpty = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = emptyList(),
                usageComplete = null,
                finishedAt = kotlinx.datetime.LocalDateTime(2026, 1, 1, 12, 0),
            )
            val failedAttemptId = Uuid.random()
            val emptiedFinishedDraft = UIMessage(
                id = failedAttemptId,
                role = MessageRole.ASSISTANT,
                parts = emptyList(),
                usage = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 15),
                usageComplete = true,
                finishedAt = kotlinx.datetime.LocalDateTime(2026, 12, 24, 18, 0),
            )
            val conv = Conversation.ofId(
                id = convId,
                messages = listOf(
                    MessageNode.of(userMsg),
                    MessageNode.of(historicalEmpty),
                    MessageNode.of(emptiedFinishedDraft),
                ),
            )
            val session = ConversationSession(convId, conv, scope, {})
            try {
                val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
                session.setJob(job)
                session.noteReply(job, emptiedFinishedDraft)

                var saved: Conversation? = null
                session.finishGenerationAfterStream(
                    cause = ImageGenerationFailedException("Failed to save generated image"),
                    save = { saved = it },
                    onSaveFailure = { throw it },
                )
                assertNotNull(saved)
                assertEquals(2, saved!!.messageNodes.size)
                assertEquals(historicalEmpty.id, saved.messageNodes[1].currentMessage.id)
                assertEquals(2, session.state.value.messageNodes.size)

                job.cancel()
                job.join()
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }

    @Test
    fun `ABORT_STALE_REGENERATE resumes empty paused queue and keeps non-empty queue paused`() {
        // 1. Empty paused queue -> auto-resumes queue and clears orphan trials without launching callbacks
        val emptyQueue = MessageQueue().apply { pause() }
        assertTrue(emptyQueue.state.value.paused)
        var emptyCallbacks = 0
        val emptyOutcome = executeCodexResumeAction(
            action = CodexResumeAction.ABORT_STALE_REGENERATE,
            messageQueue = emptyQueue,
            onResumePausedTurn = { emptyCallbacks++ },
            onResumeRegenerate = { emptyCallbacks++ },
            onResumeQueue = { emptyCallbacks++ },
        )
        assertTrue(emptyOutcome.clearOrphanTrials)
        assertNull(emptyOutcome.launchFailure)
        assertEquals(0, emptyCallbacks)
        assertFalse("Empty paused queue must resume on ABORT_STALE_REGENERATE", emptyQueue.state.value.paused)

        // 2. Non-empty paused queue -> stays paused waiting for explicit user action, never auto-dispatches
        val nonEmptyQueue = MessageQueue().apply {
            enqueue(listOf(UIMessagePart.Text("unrelated queued message")))
            pause()
        }
        assertTrue(nonEmptyQueue.state.value.paused)
        var nonEmptyCallbacks = 0
        val nonEmptyOutcome = executeCodexResumeAction(
            action = CodexResumeAction.ABORT_STALE_REGENERATE,
            messageQueue = nonEmptyQueue,
            onResumePausedTurn = { nonEmptyCallbacks++ },
            onResumeRegenerate = { nonEmptyCallbacks++ },
            onResumeQueue = { nonEmptyCallbacks++ },
        )
        assertTrue(nonEmptyOutcome.clearOrphanTrials)
        assertNull(nonEmptyOutcome.launchFailure)
        assertEquals(0, nonEmptyCallbacks)
        assertTrue("Non-empty queue must stay paused on ABORT_STALE_REGENERATE", nonEmptyQueue.state.value.paused)
        assertEquals(1, nonEmptyQueue.state.value.messages.size)
    }

    @Test
    fun `managedAgyRun defers persistStopped, projects provisional and deferred stop cleanly, and preserves successor ownership`() =
        runBlocking {
            val scope = newScope()
            val convId = Uuid.random()
            val userMsg = UIMessage.user("hello")
            val msgA = UIMessage(
                id = Uuid.random(),
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("draft A")),
            )
            val msgB = UIMessage(
                id = Uuid.random(),
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("draft B")),
            )
            val initial = Conversation.ofId(
                id = convId,
                messages = listOf(MessageNode.of(userMsg), MessageNode.of(msgA)),
            )
            val session = ConversationSession(convId, initial, scope, {})
            try {
                val job1 = scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
                session.setJob(job1)
                session.noteReply(job1, msgA)

                val token1 = session.beginManagedAgyRun(job1)
                assertTrue(session.isManagedAgyOwner(token1))
                assertTrue(session.shouldDeferPersistStopped(job1))
                assertEquals(null to null, session.managedAgyProjectionIds())

                // Provisional streaming reply marks INCOMPLETE only on persistence projection.
                session.setManagedAgyProvisional(token1, msgA.id)
                val (prov1, defer1) = session.managedAgyProjectionIds()
                assertEquals(msgA.id, prov1)
                assertNull(defer1)
                val projectedProvisional = session.state.value.projectForPersistence(
                    transientReplyId = msgA.id,
                    provisionalReplyId = prov1,
                    deferStoppedReplyId = defer1,
                )
                assertEquals(
                    MessageStopReason.INCOMPLETE,
                    projectedProvisional.messageNodes[1].currentMessage.stopReason,
                )
                assertNull(session.state.value.messageNodes[1].currentMessage.stopReason)

                // markStopped freezes msgA in memory, but persistence projection strips stopped=null until final release.
                assertTrue(session.markStopped(msgA.id))
                assertNotNull(session.state.value.messageNodes[1].currentMessage.stopped)
                val (prov2, defer2) = session.managedAgyProjectionIds()
                assertEquals(msgA.id, prov2)
                assertEquals(msgA.id, defer2)
                val projectedDeferred = session.state.value.projectForPersistence(
                    transientReplyId = msgA.id,
                    provisionalReplyId = prov2,
                    deferStoppedReplyId = defer2,
                )
                assertNull(projectedDeferred.messageNodes[1].currentMessage.stopped)
                assertEquals(
                    MessageStopReason.INCOMPLETE,
                    projectedDeferred.messageNodes[1].currentMessage.stopReason,
                )

                // Execute REAL ChatService placeInBoundNodeLocked replacement during stop-freeze:
                // When A is frozen by user stop and B arrives as forward replacement via Pending/CANCELLED,
                // real ChatService unfreezes A to INCOMPLETE, appends and freezes B, selects B, and persists both!
                val aPublished = CompletableDeferred<Unit>()
                val allowResetAndB = CompletableDeferred<Unit>()
                val harnessDir = java.nio.file.Files.createTempDirectory("conv-session-real-replace").toFile()
                val provider = object : me.rerere.ai.provider.Provider<me.rerere.ai.provider.ProviderSetting.AntigravityCli> {
                    override suspend fun listModels(providerSetting: me.rerere.ai.provider.ProviderSetting.AntigravityCli) =
                        providerSetting.models
                    override suspend fun generateText(
                        providerSetting: me.rerere.ai.provider.ProviderSetting.AntigravityCli,
                        messages: List<UIMessage>,
                        params: me.rerere.ai.provider.TextGenerationParams,
                    ) = error("unused")
                    override suspend fun streamText(
                        providerSetting: me.rerere.ai.provider.ProviderSetting.AntigravityCli,
                        messages: List<UIMessage>,
                        params: me.rerere.ai.provider.TextGenerationParams,
                    ) = me.rerere.rikkihub.data.ai.channelFlowDeliveringFailure<me.rerere.ai.ui.StreamChunk> {
                        val attempt = kotlin.coroutines.coroutineContext[me.rerere.rikkihub.data.cli.AgyProviderAttempt]
                        attempt?.beginRequest()
                        attempt?.writing()
                        fun emitTracked(chunk: me.rerere.ai.ui.StreamChunk) {
                            attempt?.pending?.offered(chunk)
                            trySend(chunk)
                        }
                        emitTracked(me.rerere.ai.ui.StreamChunk.TextStart("1"))
                        emitTracked(me.rerere.ai.ui.StreamChunk.TextDelta("1", "draft A"))
                        emitTracked(me.rerere.ai.ui.StreamChunk.TextEnd("1"))
                        aPublished.await()
                        allowResetAndB.await()
                        try {
                            awaitCancellation()
                        } finally {
                            // Offer Reset + B into Pending right as user stop cancels the stream!
                            attempt?.pending?.offered(me.rerere.ai.ui.StreamChunk.Reset)
                            attempt?.pending?.offered(me.rerere.ai.ui.StreamChunk.TextStart("2"))
                            attempt?.pending?.offered(me.rerere.ai.ui.StreamChunk.TextDelta("2", "draft B"))
                            attempt?.pending?.offered(me.rerere.ai.ui.StreamChunk.TextEnd("2"))
                        }
                    }.buffer(kotlinx.coroutines.channels.Channel.UNLIMITED).flowOn(Dispatchers.IO)
                }
                val harness = RealChatServiceTestHarness(
                    rootDir = harnessDir,
                    streamOutput = true,
                    customAgyProvider = provider,
                )
                try {
                    harness.start()
                    val realConv = harness.createAndOpenConversation()
                    harness.chatService.sendMessage(realConv.id, listOf(UIMessagePart.Text("replace me")))
                    harness.awaitCondition("draft A published on disk") {
                        harness.repo.getConversationById(realConv.id)?.messageNodes?.getOrNull(1)
                            ?.currentMessage?.toText() == "draft A"
                    }
                    aPublished.complete(Unit)
                    allowResetAndB.complete(Unit)
                    kotlinx.coroutines.delay(50L)
                    // User stops while A is selected -> markStopped freezes A, then Pending tail delivers Reset + B!
                    harness.chatService.stopGeneration(realConv.id)
                    harness.awaitIdle(realConv.id)

                    val savedAfterReplace = checkNotNull(harness.repo.getConversationById(realConv.id))
                    val realNode = savedAfterReplace.messageNodes[1]
                    assertEquals("Real placeInBoundNodeLocked must retain both A and B", 2, realNode.messages.size)
                    assertEquals(1, realNode.selectIndex)
                    assertEquals("draft A", realNode.messages[0].toText())
                    assertNull("Real placeInBoundNodeLocked must unfreeze prior A when B replaces it", realNode.messages[0].stopped)
                    assertEquals(MessageStopReason.INCOMPLETE, realNode.messages[0].stopReason)
                    assertEquals("draft B", realNode.messages[1].toText())
                    assertNotNull("Real placeInBoundNodeLocked + final save must freeze replacing B", realNode.messages[1].stopped)
                    assertEquals(MessageStopReason.INCOMPLETE, realNode.messages[1].stopReason)
                } finally {
                    harness.close()
                    harnessDir.deleteRecursively()
                }

                // Release for final stop write on standalone session: shouldDeferPersistStopped becomes false and stopped is preserved.
                session.releaseManagedAgyFinalStop(token1)
                assertFalse(session.shouldDeferPersistStopped(job1))
                assertEquals(null to null, session.managedAgyProjectionIds())
                val projectedFinal = session.state.value.projectForPersistence(
                    transientReplyId = msgA.id,
                    provisionalReplyId = null,
                    deferStoppedReplyId = null,
                )
                assertNotNull(projectedFinal.messageNodes[1].messages[0].stopped)

                // Successor job handoff: predecessor token/job completion must not clear successor token.
                val job2 = scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
                session.setJob(job2, cancelPrevious = false)
                val token2 = session.beginManagedAgyRun(job2)
                assertFalse(session.isManagedAgyOwner(token1))
                assertTrue(session.isManagedAgyOwner(token2))
                assertFalse(session.shouldDeferPersistStopped(job1))
                assertTrue(session.shouldDeferPersistStopped(job2))

                session.endManagedAgyRun(token1)
                job1.cancel()
                job1.join()
                assertTrue("predecessor end/completion must not clear successor managedAgyRun", session.isManagedAgyOwner(token2))
                assertTrue(session.shouldDeferPersistStopped(job2))

                session.endManagedAgyRun(token2)
                assertFalse(session.isManagedAgyOwner(token2))
                assertFalse(session.shouldDeferPersistStopped(job2))
                job2.cancel()
                job2.join()
            } finally {
                session.cleanup()
                scope.cancel()
            }
        }
}
