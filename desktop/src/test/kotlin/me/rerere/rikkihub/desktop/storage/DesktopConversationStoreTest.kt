package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.NotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class DesktopConversationStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun syncVersionChainTracksContinuousParentLinksAndUuidPaths() = runBlocking {
        val dataDir = tempFolder.newFolder("conv-sync").toPath()
        var clock = 1_000_000L
        val db = DesktopDatabase(dataDir)
        try {
            val identityStore = DesktopIdentityStore(dataDir)
            val fts = DesktopFtsIndex(db)
            val store = DesktopConversationStore(db, identityStore, fts, nowMillis = { clock += 100; clock })

            val convId = Uuid.random()
            val userMsg = UIMessage.user("你好，请介绍 RikkiHub")
            val afterUser = store.appendUserMessage(
                conversationId = convId,
                assistantId = DEFAULT_DESKTOP_ASSISTANT_ID,
                message = userMsg,
                initialTitle = "RikkiHub 简介",
            )
            assertEquals(1, afterUser.messageNodes.size)
            assertNotNull(afterUser.headChangeId)

            val reply1 = UIMessage.assistant("第一个回复版本")
            val afterReply1 = store.commitAssistantReply(convId, reply1)
            val assistantNodeId = afterReply1.messageNodes[1].id

            val reply2 = UIMessage.assistant("第二个重答版本")
            val afterRegen = store.commitAssistantReply(
                conversationId = convId,
                assistantMessage = reply2,
                targetNodeId = assistantNodeId,
                appendAsCandidate = true,
            )
            assertEquals(1, afterRegen.messageNodes[1].selectIndex)
            assertTrue(afterRegen.replyPathKey.contains("${assistantNodeId}/${reply2.id};"))

            val afterSelect = store.selectCandidate(convId, assistantNodeId, 0)
            assertEquals(0, afterSelect.messageNodes[1].selectIndex)
            assertEquals("", afterSelect.replyPathKey)
            assertNotEquals(afterRegen.pathStamp, afterSelect.pathStamp)
            assertTrue(afterSelect.replyEpoch > afterRegen.replyEpoch)

            val editResult = store.editMessage(
                conversationId = convId,
                messageId = userMsg.id,
                newParts = listOf(UIMessagePart.Text("修改后的提问")),
            )
            assertTrue(editResult.undoToken.isNotBlank())
            assertTrue(editResult.replyPathKey.contains("${editResult.node.id}/${editResult.editedMessage.id};"))

            val afterMeta = store.updateTitle(convId, "更新后标题")
            val softDel = store.softDeleteConversation(convId)
            assertEquals(1L, softDel.generation)
            assertNull(store.getConversation(convId))

            val restored = store.restoreConversation(convId, softDel.generation)
            assertEquals("更新后标题", restored.title)
            assertEquals(afterMeta.messageNodes.size, restored.messageNodes.size)

            // Inspect continuous version chain in conversation_sync_changes
            val changes = store.listSyncChanges(convId)
            assertEquals(
                listOf(
                    DesktopConversationStore.CHANGE_CREATE,
                    DesktopConversationStore.CHANGE_REPLY_COMPLETE,
                    DesktopConversationStore.CHANGE_REGENERATE,
                    DesktopConversationStore.CHANGE_SELECT_CANDIDATE,
                    DesktopConversationStore.CHANGE_EDIT,
                    DesktopConversationStore.CHANGE_METADATA_UPDATE,
                    DesktopConversationStore.CHANGE_SOFT_DELETE,
                    DesktopConversationStore.CHANGE_RESTORE_CONVERSATION,
                ),
                changes.map { it.changeKind },
            )

            assertNull(changes.first().parentChangeId)
            for (i in 1 until changes.size) {
                assertEquals(
                    "Broken parent_change_id link at step $i (${changes[i].changeKind})",
                    changes[i - 1].changeId,
                    changes[i].parentChangeId,
                )
            }
            assertEquals(changes.last().changeId, restored.headChangeId)

            val expectedDeviceId = identityStore.deviceId
            for (change in changes) {
                assertEquals(expectedDeviceId, change.originDeviceId)
                val pathArr = Json.parseToJsonElement(change.selectedPathJson).jsonArray
                for (entry in pathArr) {
                    val obj = entry.jsonObject
                    // Verify nodeId and messageId are valid UUID strings, NOT numeric indices
                    Uuid.parse(obj["nodeId"]!!.jsonPrimitive.content)
                    Uuid.parse(obj["messageId"]!!.jsonPrimitive.content)
                }
            }
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun unknownExtensionsHistoricalToolsAndErrorResiduesRoundTripLosslessly() = runBlocking {
        val dataDir = tempFolder.newFolder("conv-lossless").toPath()
        val db = DesktopDatabase(dataDir)
        try {
            val identityStore = DesktopIdentityStore(dataDir)
            val fts = DesktopFtsIndex(db)
            val store = DesktopConversationStore(db, identityStore, fts)

            val convId = Uuid.random()
            val node1Id = Uuid.random()
            val userMsgId = Uuid.random()
            val node2Id = Uuid.random()
            val assistantMsgId = Uuid.random()

            // Seed conversation directly with unknown extension fields, historical executed Tool part, and error residue
            val rawUserNodeJson = """
                [{
                    "id":"$userMsgId",
                    "role":"user",
                    "parts":[{"type":"text","text":"原始提问","future_part_meta":{"source":"phone"}}],
                    "createdAt":"2026-12-24T10:00:00",
                    "future_top_flag":true,
                    "phone_only_receipt":{"rev":7,"kind":"legacy_error_residue"}
                }]
            """.trimIndent()
            val rawAssistantNodeJson = """
                [{
                    "id":"$assistantMsgId",
                    "role":"assistant",
                    "parts":[
                        {
                            "type":"tool",
                            "toolCallId":"call_hist_1",
                            "toolName":"workspace_read_file",
                            "input":"{\"path\":\"README.md\"}",
                            "output":[{"type":"text","text":"[historical output]"}],
                            "metadata":{"acp":{"status":"completed","title":"Read README"}}
                        },
                        {"type":"text","text":"历史回复（含错误残留）"}
                    ],
                    "createdAt":"2026-12-24T10:00:05",
                    "unknown_assistant_ext":"preserve-this-value"
                }]
            """.trimIndent()

            db.writeTransaction { conn ->
                conn.prepareStatement(
                    """
                    INSERT INTO conversations(
                        id, assistant_id, title, create_at, update_at, is_pinned,
                        custom_system_prompt, folder_id, revision, generation, deleted_at,
                        reply_epoch, head_change_id, sync_scope, extra_json
                    ) VALUES (?, ?, '遗留对话', 1000, 1000, 0, '', '', 1, 0, NULL, 0, NULL, 'normal', '{"preserved":1}')
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, convId.toString())
                    ps.setString(2, DEFAULT_DESKTOP_ASSISTANT_ID.toString())
                    ps.executeUpdate()
                }
                conn.prepareStatement(
                    "INSERT INTO message_node(id, conversation_id, node_index, messages, select_index) VALUES (?, ?, ?, ?, 0)",
                ).use { ps ->
                    ps.setString(1, node1Id.toString())
                    ps.setString(2, convId.toString())
                    ps.setInt(3, 0)
                    ps.setString(4, rawUserNodeJson)
                    ps.executeUpdate()

                    ps.setString(1, node2Id.toString())
                    ps.setString(2, convId.toString())
                    ps.setInt(3, 1)
                    ps.setString(4, rawAssistantNodeJson)
                    ps.executeUpdate()
                }
            }

            // Read without error
            val loaded = store.getConversation(convId)
            assertNotNull(loaded)
            assertEquals(2, loaded!!.messageNodes.size)
            assertEquals(1, loaded.messageNodes[1].currentMessage.getTools().size)

            // Edit the user message (adds a new candidate to node1) — original userMsgId's unknown fields MUST survive!
            val edited = store.editMessage(
                conversationId = convId,
                messageId = userMsgId,
                newParts = listOf(UIMessagePart.Text("追问新版本")),
            )
            assertEquals(2, edited.node.messages.size)

            // Append a new turn — assistant node's tool & unknown extension MUST remain untouched!
            store.appendUserMessage(convId, DEFAULT_DESKTOP_ASSISTANT_ID, UIMessage.user("继续聊"))

            // Delete & restore candidate on node1 — verify extensions survive even delete + restore!
            val del = store.deleteMessage(convId, userMsgId)
            store.restoreMessage(convId, del.undoToken)

            // Verify raw SQLite rows still contain all unknown extension fields & historical tool part
            val (persistedUserRaw, persistedAssistantRaw) = db.read { conn ->
                val userRaw = conn.prepareStatement("SELECT messages FROM message_node WHERE id = ?").use { ps ->
                    ps.setString(1, node1Id.toString())
                    ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
                }
                val assistantRaw = conn.prepareStatement("SELECT messages FROM message_node WHERE id = ?").use { ps ->
                    ps.setString(1, node2Id.toString())
                    ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
                }
                userRaw to assistantRaw
            }

            assertTrue(persistedUserRaw.contains("\"future_top_flag\":true"))
            assertTrue(persistedUserRaw.contains("\"legacy_error_residue\""))
            assertTrue(persistedUserRaw.contains("\"future_part_meta\":{\"source\":\"phone\"}"))
            assertTrue(persistedAssistantRaw.contains("\"unknown_assistant_ext\":\"preserve-this-value\""))
            assertTrue(persistedAssistantRaw.contains("workspace_read_file"))
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun foldersPagingQueryDeleteUndoAndEventsWorkEndToEnd() = runBlocking {
        val dataDir = tempFolder.newFolder("conv-crud").toPath()
        var clock = 10_000L
        val db = DesktopDatabase(dataDir)
        try {
            val identityStore = DesktopIdentityStore(dataDir)
            val fts = DesktopFtsIndex(db)
            val store = DesktopConversationStore(db, identityStore, fts, nowMillis = { clock += 1000; clock })

            val receivedEvents = mutableListOf<DesktopStoreEvent>()
            val collector = launch {
                store.events.collect { receivedEvents.add(it) }
            }

            val folder = store.createFolder(DEFAULT_DESKTOP_ASSISTANT_ID, "工作区")
            val renamedFolder = store.renameFolder(folder.id, "研究资料")
            assertEquals("研究资料", renamedFolder.name)

            val c1 = store.createConversation(
                assistantId = DEFAULT_DESKTOP_ASSISTANT_ID,
                title = "Alpha 项目计划",
                folderId = folder.id,
            )
            val c2 = store.createConversation(
                assistantId = DEFAULT_DESKTOP_ASSISTANT_ID,
                title = "Beta 日常记录",
                folderId = null,
            )
            val c3 = store.createConversation(
                assistantId = DEFAULT_DESKTOP_ASSISTANT_ID,
                title = "Alpha 置顶讨论",
                folderId = null,
            )
            store.togglePin(c3.id, pinned = true)

            // All paged: pinned first, then updateAt DESC
            val page1 = store.listConversationsPaged(DEFAULT_DESKTOP_ASSISTANT_ID, offset = 0, limit = 2)
            assertEquals(listOf(c3.id, c2.id), page1.items.map { it.id })
            assertTrue(page1.hasMore)
            assertEquals(2, page1.nextOffset)

            // Folder filter
            val inFolder = store.listConversationsPaged(DEFAULT_DESKTOP_ASSISTANT_ID, folderId = folder.id.toString())
            assertEquals(listOf(c1.id), inFolder.items.map { it.id })

            // Unfiled filter ("none")
            val unfiled = store.listConversationsPaged(DEFAULT_DESKTOP_ASSISTANT_ID, folderId = "none")
            assertEquals(listOf(c3.id, c2.id), unfiled.items.map { it.id })

            // Title query ignores folderId
            val searched = store.listConversationsPaged(
                assistantId = DEFAULT_DESKTOP_ASSISTANT_ID,
                folderId = "none",
                query = "alpha",
            )
            assertEquals(listOf(c3.id, c1.id), searched.items.map { it.id })

            // Delete message node + 30s undo restore
            val m1 = UIMessage.user("会被删掉的一条")
            store.appendUserMessage(c1.id, DEFAULT_DESKTOP_ASSISTANT_ID, m1)
            val delRes = store.deleteMessage(c1.id, m1.id)
            assertEquals(0, delRes.conversation.messageNodes.size)
            val restoredAfterDel = store.restoreMessage(c1.id, delRes.undoToken)
            assertEquals(1, restoredAfterDel.messageNodes.size)
            assertEquals(m1.id, restoredAfterDel.messageNodes.single().currentMessage.id)

            // Expired undo token after > 30s is rejected
            val del2 = store.deleteMessage(c1.id, m1.id)
            clock += DesktopConversationStore.UNDO_TTL_MILLIS + 1_000L
            var expiredRejected = false
            try {
                store.restoreMessage(c1.id, del2.undoToken)
            } catch (_: NotFoundException) {
                expiredRejected = true
            }
            assertTrue("Expected expired undo token to be rejected", expiredRejected)

            // Delete folder clears conversation folder_id
            store.deleteFolder(folder.id)
            assertNull(store.getConversation(c1.id)!!.folderId)
            assertTrue(store.listFolders(DEFAULT_DESKTOP_ASSISTANT_ID).isEmpty())

            // Move to another assistant clears folder and switches assistant_id
            val otherAssistant = Uuid.random()
            val moved = store.moveToAssistant(c2.id, otherAssistant)
            assertEquals(otherAssistant, moved.assistantId)

            collector.cancel()
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun crossConversationIsolationUndoRollbackAndFullLoadCounter() = runBlocking {
        val dataDir = tempFolder.newFolder("conv-s5-isolation").toPath()
        var clock = 20_000L
        val db = DesktopDatabase(dataDir)
        try {
            val identityStore = DesktopIdentityStore(dataDir)
            val fts = DesktopFtsIndex(db)
            val store = DesktopConversationStore(db, identityStore, fts, nowMillis = { clock += 100; clock })

            val convA = Uuid.random()
            val convB = Uuid.random()
            val msgA1 = UIMessage.user("会话A独占内容 unique_conv_a_secret")
            val afterA1 = store.appendUserMessage(convA, DEFAULT_DESKTOP_ASSISTANT_ID, msgA1, initialTitle = "会话A")
            val nodeAId = afterA1.messageNodes.single().id
            val editedA = store.editMessage(convA, msgA1.id, listOf(UIMessagePart.Text("会话A编辑候选")))
            assertEquals(1, editedA.node.selectIndex)

            store.appendUserMessage(convB, DEFAULT_DESKTOP_ASSISTANT_ID, UIMessage.user("会话B内容 unique_conv_b"), initialTitle = "会话B")

            // 1. selectCandidate from convB targeting nodeAId must fail and NEVER mutate convA
            try {
                store.selectCandidate(convB, nodeAId, 0)
                fail("Expected NotFoundException for cross-conversation selectCandidate")
            } catch (_: NotFoundException) {
            }
            assertEquals(1, store.getConversation(convA)!!.messageNodes.single().selectIndex)

            // 2. deleteMessage from convB targeting msgA1 must fail and NEVER mutate convA
            try {
                store.deleteMessage(convB, msgA1.id)
                fail("Expected NotFoundException for cross-conversation deleteMessage")
            } catch (_: NotFoundException) {
            }
            assertEquals(2, store.getConversation(convA)!!.messageNodes.single().messages.size)

            // 3. upsertMessageNodeInTx ownership guard rejects reusing nodeAId in convB with ConflictException
            try {
                store.appendUserMessage(
                    conversationId = convB,
                    assistantId = DEFAULT_DESKTOP_ASSISTANT_ID,
                    message = UIMessage.user("试图覆盖会话A节点"),
                    nodeId = nodeAId,
                )
                fail("Expected ConflictException when attempting cross-conversation nodeId overwrite")
            } catch (_: ConflictException) {
            }
            try {
                store.commitAssistantReply(
                    conversationId = convB,
                    assistantMessage = UIMessage.assistant("试图通过回复覆盖会话A节点"),
                    targetNodeId = nodeAId,
                )
                fail("Expected ConflictException when commitAssistantReply targets foreign nodeId")
            } catch (_: ConflictException) {
            }
            assertEquals(1, store.getConversation(convA)!!.messageNodes.size)
            assertEquals(1, store.getConversation(convB)!!.messageNodes.size)
            assertEquals(1, fts.search("unique_conv_a_secret").size)

            // 4. Undo token rollback safety: wrong conversation must NOT consume valid undo token
            val delSingle = store.deleteMessage(convA, msgA1.id)
            assertEquals(1, delSingle.conversation.messageNodes.single().messages.size)
            assertEquals(0, fts.search("unique_conv_a_secret").size)

            try {
                store.restoreMessage(convB, delSingle.undoToken)
                fail("Expected ConflictException when restoring convA undo token under convB")
            } catch (_: ConflictException) {
            }

            // Token must still be valid for convA and restore FTS visibility
            val restored = store.restoreMessage(convA, delSingle.undoToken)
            assertEquals(2, restored.messageNodes.single().messages.size)
            assertEquals(1, fts.search("unique_conv_a_secret").size)

            // 5. Lightweight existsConversation does NOT increment fullLoadCount, while getConversation does
            store.fullLoadCount.set(0)
            assertTrue(store.existsConversation(convA))
            assertFalse(store.existsConversation(Uuid.random()))
            assertEquals(0, store.fullLoadCount.get())

            assertNotNull(store.getConversation(convA))
            assertEquals(1, store.fullLoadCount.get())
        } finally {
            db.walCheckpointAndClose()
        }
    }
}
