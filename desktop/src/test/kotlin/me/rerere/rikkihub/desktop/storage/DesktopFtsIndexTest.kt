package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.decodeStoredMessages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random
import kotlin.uuid.Uuid

class DesktopFtsIndexTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun trigramHandlesChineseShortTermsMultiShortTermsPunctuationLongTailAndSorts() = runBlocking {
        val dataDir = tempFolder.newFolder("fts-trigram").toPath()
        var clock = 100_000L
        val db = DesktopDatabase(dataDir)
        try {
            assertFalse(db.simpleEnabled)
            val identityStore = DesktopIdentityStore(dataDir)
            val fts = DesktopFtsIndex(db)
            val convStore = DesktopConversationStore(db, identityStore, fts, nowMillis = { clock += 5_000; clock })

            val assistantA = DEFAULT_DESKTOP_ASSISTANT_ID
            val assistantB = Uuid.random()

            // 1. Old conversation with 2-char Chinese "星河", multi-term short "AI 模型", and special punctuation
            val conv1Id = Uuid.random()
            val msg1 = UIMessage.user("遥望星河万里，探讨 AI 与本地模型融合架构；符号样本 foo-bar:baz/1.0 (test) 以及 C++ \"foo-bar\":baz。")
            convStore.appendUserMessage(conv1Id, assistantA, msg1, initialTitle = "星河探索")

            // 2. Newer conversation with higher frequency of "星河" + regular Chinese phrase
            val conv2Id = Uuid.random()
            val msg2 = UIMessage.assistant("星河、星河、星河！今天测试中文全文检索与多关键词匹配，只有 AI 没有那个词。")
            convStore.appendUserMessage(conv2Id, assistantA, msg2, initialTitle = "常规检索")

            // 3. Long message > 15,000 chars with emoji surrogate pairs near 10,000 boundary,
            //    overlap-zone token OVERLAP_TOKEN_888, and tail token TAIL_MARK_9527
            val prefix = buildString {
                repeat(4_800) { append("甲乙") } // 9,600 chars
                append(" OVERLAP_TOKEN_888 ") // around offset 9,600..9,850 (lands inside overlap window!)
                while (length < 9_999) append('A')
                append("\uD83D\uDE80") // 🚀 surrogate pair crossing 9999..10000 boundary!
                repeat(5_500) { append('B') }
                append(" TAIL_MARK_9527 结束")
            }
            assertTrue(prefix.length > 15_000)
            val conv3Id = Uuid.random()
            val longMsg = UIMessage.assistant(prefix)
            convStore.appendUserMessage(conv3Id, assistantA, longMsg, initialTitle = "超长文测试")

            // 4. Another assistant's conversation & a soft-deleted conversation (must be filtered appropriately)
            val conv4Id = Uuid.random()
            convStore.appendUserMessage(conv4Id, assistantB, UIMessage.user("另一个助手的星河记录"), initialTitle = "助手B")
            val deletedConvId = Uuid.random()
            convStore.appendUserMessage(deletedConvId, assistantA, UIMessage.user("已删除对话里的星河内容"), initialTitle = "已删")
            convStore.softDeleteConversation(deletedConvId)

            // A. Regular >= 3-char Chinese query
            val regularHits = fts.search("中文全文检索")
            assertEquals(1, regularHits.size)
            assertEquals(conv2Id.toString(), regularHits[0].conversationId)
            assertEquals(msg2.id.toString(), regularHits[0].messageId)
            assertTrue(regularHits[0].snippet.contains("["))
            assertEquals("中文全文检索", regularHits[0].matchText)

            // B. 1-char & 2-char Chinese query ("星河") with all 3 sort orders + assistantId filter + soft-delete exclusion
            val shortNewest = fts.search("星河", sort = SearchSort.NEWEST_FIRST, assistantId = assistantA.toString())
            assertEquals(listOf(conv2Id.toString(), conv1Id.toString()), shortNewest.map { it.conversationId })
            assertTrue(shortNewest[0].snippet.contains("[星河]"))
            assertEquals("星河", shortNewest[0].matchText)
            assertNotNull(shortNewest[0].matchOffset)

            val shortOldest = fts.search("星河", sort = SearchSort.OLDEST_FIRST, assistantId = assistantA.toString())
            assertEquals(listOf(conv1Id.toString(), conv2Id.toString()), shortOldest.map { it.conversationId })

            // In RELEVANCE: conv1 has title hit ("星河探索" -> +100 bonus) whereas conv2 does not
            val shortRelevance = fts.search("星河", sort = SearchSort.RELEVANCE, assistantId = assistantA.toString())
            assertEquals(listOf(conv1Id.toString(), conv2Id.toString()), shortRelevance.map { it.conversationId })

            // Without assistant filter, assistantB is included, soft-deleted is still excluded
            val allAssistants = fts.search("星河")
            assertEquals(3, allAssistants.size)
            assertTrue(allAssistants.none { it.conversationId == deletedConvId.toString() })

            // Single-character Chinese query
            val singleChar = fts.search("星", assistantId = assistantA.toString())
            assertEquals(2, singleChar.size)
            assertTrue(singleChar.all { it.snippet.contains("[星]") })

            // C. Multi-term short query "ai 模型" (case-insensitive AND across both short terms)
            val multiShort = fts.search("ai 模型")
            assertEquals(1, multiShort.size)
            assertEquals(conv1Id.toString(), multiShort[0].conversationId)
            assertTrue(multiShort[0].snippet.contains("[AI]"))
            assertTrue(multiShort[0].snippet.contains("[模型]"))
            assertEquals("AI", multiShort[0].matchText)
            assertEquals(msg1.toText().indexOf("AI"), multiShort[0].matchOffset)

            // D. Special FTS5 punctuation & operators must NEVER throw syntax errors
            val punctHits = fts.search("foo-bar:baz/1.0 (test)")
            assertEquals(1, punctHits.size)
            assertEquals(conv1Id.toString(), punctHits[0].conversationId)

            val cppQuoteHits = fts.search("""C++ "foo-bar":baz""")
            assertEquals(1, cppQuoteHits.size)
            assertEquals(conv1Id.toString(), cppQuoteHits[0].conversationId)

            // Pure FTS operator keywords must not throw syntax error
            assertEquals(0, fts.search("AND OR NOT NEAR").size)

            // E. Long text (>15,000 chars) tail segment match with accurate offset
            val tailHits = fts.search("TAIL_MARK_9527")
            assertEquals(1, tailHits.size)
            assertEquals(conv3Id.toString(), tailHits[0].conversationId)
            assertEquals("TAIL_MARK_9527", tailHits[0].matchText)
            assertEquals(prefix.indexOf("TAIL_MARK_9527"), tailHits[0].matchOffset)
            assertTrue(tailHits[0].matchOffset!! > 15_000)

            // F. Overlap-zone token deduplicates to exactly 1 hit for (conversation_id, node_id, message_id)
            val overlapHits = fts.search("OVERLAP_TOKEN_888")
            assertEquals(1, overlapHits.size)
            assertEquals(conv3Id.toString(), overlapHits[0].conversationId)

            // G. Verify segmenting never broke UTF-16 surrogate pairs
            val segments = DesktopFtsIndex.segmentText(prefix)
            assertTrue(segments.size >= 2)
            for (seg in segments) {
                assertFalse("Segment starts with orphan low surrogate", seg.text.first().isLowSurrogate())
                assertFalse("Segment ends with orphan high surrogate", seg.text.last().isHighSurrogate())
            }

            // H. Long-term FTS5 MATCH sort modes (NEWEST_FIRST vs OLDEST_FIRST)
            val convOldLong = Uuid.random()
            val convNewLong = Uuid.random()
            convStore.appendUserMessage(convOldLong, assistantA, UIMessage.user("unique_sort_keyword_alpha old"))
            convStore.appendUserMessage(convNewLong, assistantA, UIMessage.user("unique_sort_keyword_alpha new"))
            assertEquals(
                listOf(convNewLong.toString(), convOldLong.toString()),
                fts.search("unique_sort_keyword_alpha", sort = SearchSort.NEWEST_FIRST).map { it.conversationId },
            )
            assertEquals(
                listOf(convOldLong.toString(), convNewLong.toString()),
                fts.search("unique_sort_keyword_alpha", sort = SearchSort.OLDEST_FIRST).map { it.conversationId },
            )
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun tokenizerMetaChangeTriggersAutomaticShortTransactionRebuild() = runBlocking {
        val dataDir = tempFolder.newFolder("fts-rebuild").toPath()
        val db1 = DesktopDatabase(dataDir)
        val convId = Uuid.random()
        try {
            val idStore = DesktopIdentityStore(dataDir)
            val fts1 = DesktopFtsIndex(db1)
            val convStore1 = DesktopConversationStore(db1, idStore, fts1)
            convStore1.appendUserMessage(convId, DEFAULT_DESKTOP_ASSISTANT_ID, UIMessage.user("触发索引重建测试关键词"))

            // Simulate prior tokenizer mismatch in fts_meta
            db1.writeTransaction { conn ->
                db1.writeFtsMeta(conn, DesktopDatabase.META_KEY_TOKENIZER, "legacy_other")
            }
        } finally {
            db1.walCheckpointAndClose()
        }

        // Reopen database: DesktopDatabase detects tokenizer mismatch and marks needs_rebuild=1
        val db2 = DesktopDatabase(dataDir)
        try {
            val needsRebuild = db2.read { conn ->
                db2.readFtsMeta(conn, DesktopDatabase.META_KEY_NEEDS_REBUILD)
            }
            assertEquals("1", needsRebuild)

            val fts2 = DesktopFtsIndex(db2)
            val hits = fts2.search("触发索引重建")
            assertEquals(1, hits.size)
            assertEquals(convId.toString(), hits[0].conversationId)

            val rebuiltFlag = db2.read { conn ->
                db2.readFtsMeta(conn, DesktopDatabase.META_KEY_NEEDS_REBUILD)
            }
            assertEquals("0", rebuiltFlag)
        } finally {
            db2.walCheckpointAndClose()
        }
    }

    @Test
    fun incrementalNodeFtsLeavesUntouchedNodeRowidsStableAndReflectsMetadataViaJoin() = runBlocking {
        val dataDir = tempFolder.newFolder("fts-node-incremental").toPath()
        var clock = 50_000L
        val db = DesktopDatabase(dataDir)
        try {
            val idStore = DesktopIdentityStore(dataDir)
            val fts = DesktopFtsIndex(db)
            val store = DesktopConversationStore(db, idStore, fts, nowMillis = { clock += 1_000; clock })

            val convId = Uuid.random()
            val m1 = UIMessage.user("节点一唯一锚点 alpha_anchor")
            val m2 = UIMessage.assistant("节点二唯一锚点 beta_anchor")
            val m3 = UIMessage.user("节点三唯一锚点 gamma_anchor")

            val c1 = store.appendUserMessage(convId, DEFAULT_DESKTOP_ASSISTANT_ID, m1, initialTitle = "旧标题")
            val c2 = store.commitAssistantReply(convId, m2)
            val c3 = store.appendUserMessage(convId, DEFAULT_DESKTOP_ASSISTANT_ID, m3)

            val n1Id = c1.messageNodes[0].id.toString()
            val n2Id = c2.messageNodes[1].id.toString()
            val n3Id = c3.messageNodes[2].id.toString()

            fun rowIdsForNode(nodeId: String): Set<Long> = runBlocking {
                db.read { conn ->
                    buildSet {
                        conn.prepareStatement(
                            "SELECT fts_rowid FROM message_fts_rowid WHERE conversation_id = ? AND node_id = ?",
                        ).use { ps ->
                            ps.setString(1, convId.toString())
                            ps.setString(2, nodeId)
                            ps.executeQuery().use { rs ->
                                while (rs.next()) add(rs.getLong(1))
                            }
                        }
                    }
                }
            }

            val n1Before = rowIdsForNode(n1Id)
            val n2Before = rowIdsForNode(n2Id)
            assertTrue(n1Before.isNotEmpty())
            assertTrue(n2Before.isNotEmpty())

            // Verify title and update_at columns in message_fts are NULL (joined dynamically from conversations)
            db.read { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT title, update_at FROM message_fts").use { rs ->
                        var count = 0
                        while (rs.next()) {
                            count++
                            assertNull("message_fts.title must be NULL", rs.getObject(1))
                            assertNull("message_fts.update_at must be NULL", rs.getObject(2))
                        }
                        assertEquals(3, count)
                    }
                }
            }

            // Edit node 3 -> ONLY node 3 is replaced; node 1 & node 2 rowids MUST stay identical
            store.editMessage(convId, m3.id, listOf(UIMessagePart.Text("节点三编辑后新词 delta_anchor")))
            assertEquals(n1Before, rowIdsForNode(n1Id))
            assertEquals(n2Before, rowIdsForNode(n2Id))

            val n3AfterEdit = rowIdsForNode(n3Id)
            assertEquals(2, n3AfterEdit.size) // original + edited candidate

            // selectCandidate -> ZERO FTS writes
            store.selectCandidate(convId, Uuid.parse(n3Id), 0)
            assertEquals(n1Before, rowIdsForNode(n1Id))
            assertEquals(n2Before, rowIdsForNode(n2Id))
            assertEquals(n3AfterEdit, rowIdsForNode(n3Id))

            // updateTitle + togglePin -> ZERO FTS writes, yet search immediately reflects new title via JOIN
            store.updateTitle(convId, "崭新联表标题")
            store.togglePin(convId, true)
            assertEquals(n1Before, rowIdsForNode(n1Id))
            assertEquals(n2Before, rowIdsForNode(n2Id))
            assertEquals(n3AfterEdit, rowIdsForNode(n3Id))

            val hits = fts.search("alpha_anchor")
            assertEquals(1, hits.size)
            assertEquals("崭新联表标题", hits[0].title)
            assertFtsMatchesSqlOracle(db)
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun randomizedMultiOperationSequenceAndLargeBatchDeleteMatchSqlOracle() = runBlocking {
        val dataDir = tempFolder.newFolder("fts-oracle-random").toPath()
        var clock = 1_000_000L
        val db = DesktopDatabase(dataDir)
        try {
            val idStore = DesktopIdentityStore(dataDir)
            val fts = DesktopFtsIndex(db)
            val store = DesktopConversationStore(db, idStore, fts, nowMillis = { clock += 50; clock })

            val assistants = listOf(DEFAULT_DESKTOP_ASSISTANT_ID, Uuid.random())
            val liveConvs = mutableListOf<Uuid>()
            val deletedConvs = mutableListOf<Pair<Uuid, Long>>()
            val undoTokens = mutableListOf<Pair<Uuid, String>>()
            val rng = Random(20270101L)
            var tokenSeq = 0

            fun nextText(prefix: String): String = "$prefix tok_${++tokenSeq} 中文词${tokenSeq % 17}"

            repeat(75) { step ->
                val action = if (liveConvs.isEmpty()) 0 else rng.nextInt(12)
                when (action) {
                    0 -> {
                        val c = store.createConversation(
                            assistantId = assistants[rng.nextInt(assistants.size)],
                            title = "Conv-$step",
                            initialNodes = if (rng.nextBoolean()) {
                                listOf(DesktopMessageNode(messages = listOf(UIMessage.user(nextText("init")))))
                            } else {
                                emptyList()
                            },
                        )
                        liveConvs.add(c.id)
                    }

                    1 -> {
                        val cid = liveConvs[rng.nextInt(liveConvs.size)]
                        val conv = store.getConversation(cid)!!
                        store.appendUserMessage(cid, conv.assistantId, UIMessage.user(nextText("user")))
                    }

                    2 -> {
                        val cid = liveConvs[rng.nextInt(liveConvs.size)]
                        val conv = store.getConversation(cid)!!
                        val target = conv.messageNodes.lastOrNull()
                        if (target != null && rng.nextBoolean()) {
                            store.commitAssistantReply(
                                cid,
                                UIMessage.assistant(nextText("regen")),
                                targetNodeId = target.id,
                                appendAsCandidate = true,
                            )
                        } else {
                            store.commitAssistantReply(cid, UIMessage.assistant(nextText("reply")))
                        }
                    }

                    3 -> {
                        val cid = liveConvs[rng.nextInt(liveConvs.size)]
                        val conv = store.getConversation(cid)!!
                        val node = conv.messageNodes.takeIf { it.isNotEmpty() }?.let { it[rng.nextInt(it.size)] }
                        if (node != null) {
                            val edit = store.editMessage(
                                cid,
                                node.currentMessage.id,
                                listOf(UIMessagePart.Text(nextText("edit"))),
                            )
                            undoTokens.add(cid to edit.undoToken)
                        }
                    }

                    4 -> {
                        val cid = liveConvs[rng.nextInt(liveConvs.size)]
                        val conv = store.getConversation(cid)!!
                        val multi = conv.messageNodes.filter { it.messages.size > 1 }
                        if (multi.isNotEmpty()) {
                            val node = multi[rng.nextInt(multi.size)]
                            store.selectCandidate(cid, node.id, rng.nextInt(node.messages.size))
                        }
                    }

                    5 -> {
                        val cid = liveConvs[rng.nextInt(liveConvs.size)]
                        val conv = store.getConversation(cid)!!
                        val node = conv.messageNodes.takeIf { it.isNotEmpty() }?.let { it[rng.nextInt(it.size)] }
                        if (node != null) {
                            val msg = node.messages[rng.nextInt(node.messages.size)]
                            val del = store.deleteMessage(cid, msg.id)
                            undoTokens.add(cid to del.undoToken)
                        }
                    }

                    6 -> {
                        if (undoTokens.isNotEmpty()) {
                            val (cid, tok) = undoTokens.removeAt(rng.nextInt(undoTokens.size))
                            if (cid in liveConvs) {
                                runCatching { store.restoreMessage(cid, tok) }
                            }
                        }
                    }

                    7 -> {
                        val cid = liveConvs[rng.nextInt(liveConvs.size)]
                        store.updateTitle(cid, "Renamed-$step")
                    }

                    8 -> {
                        val cid = liveConvs[rng.nextInt(liveConvs.size)]
                        store.togglePin(cid)
                    }

                    9 -> {
                        val cid = liveConvs[rng.nextInt(liveConvs.size)]
                        store.moveToAssistant(cid, assistants[rng.nextInt(assistants.size)])
                    }

                    10 -> {
                        val idx = rng.nextInt(liveConvs.size)
                        val cid = liveConvs.removeAt(idx)
                        val res = store.softDeleteConversation(cid)
                        deletedConvs.add(cid to res.generation)
                        undoTokens.removeAll { it.first == cid }
                    }

                    11 -> {
                        if (deletedConvs.isNotEmpty()) {
                            val (cid, gen) = deletedConvs.removeAt(rng.nextInt(deletedConvs.size))
                            store.restoreConversation(cid, gen)
                            liveConvs.add(cid)
                        }
                    }
                }

                if (step % 5 == 0) {
                    assertFtsMatchesSqlOracle(db)
                }
            }
            assertFtsMatchesSqlOracle(db)

            // Verify >400 node ID chunked deletion in replaceNodesInTx stays within SQLite bind limits
            val bulkConv = store.createConversation(assistantId = DEFAULT_DESKTOP_ASSISTANT_ID, title = "Bulk450")
            val bulkNodes = (1..450).map { i ->
                DesktopMessageNode(messages = listOf(UIMessage.user("bulk_node_item_$i")))
            }
            db.writeTransaction { conn ->
                bulkNodes.forEachIndexed { idx, node ->
                    conn.prepareStatement(
                        "INSERT INTO message_node(id, conversation_id, node_index, messages, select_index) VALUES (?, ?, ?, ?, 0)",
                    ).use { ps ->
                        ps.setString(1, node.id.toString())
                        ps.setString(2, bulkConv.id.toString())
                        ps.setInt(3, idx)
                        ps.setString(4, me.rerere.ai.ui.encodeStoredMessages(node.messages))
                        ps.executeUpdate()
                    }
                }
                fts.replaceNodesInTx(conn, bulkConv.id.toString(), changedNodes = bulkNodes, assumeAbsent = true)
            }
            assertFtsMatchesSqlOracle(db)

            // Remove all 450 nodes in a single chunked replaceNodesInTx call
            db.writeTransaction { conn ->
                conn.prepareStatement("DELETE FROM message_node WHERE conversation_id = ?").use { ps ->
                    ps.setString(1, bulkConv.id.toString())
                    ps.executeUpdate()
                }
                fts.replaceNodesInTx(conn, bulkConv.id.toString(), removedNodeIds = bulkNodes.map { it.id })
            }
            assertFtsMatchesSqlOracle(db)
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun concurrentShortTermSearchesDiscoveringNeedsRebuildReleasePermitsWithoutDeadlock() = runBlocking {
        val dataDir = tempFolder.newFolder("fts-s5-slow-rebuild").toPath()
        val db = DesktopDatabase(dataDir)
        try {
            val idStore = DesktopIdentityStore(dataDir)
            val fts = DesktopFtsIndex(db)
            val store = DesktopConversationStore(db, idStore, fts)

            val convIds = (1..3).map { idx ->
                val cid = Uuid.random()
                store.appendUserMessage(cid, DEFAULT_DESKTOP_ASSISTANT_ID, UIMessage.user("并发星河记录 #$idx"), initialTitle = "星河 $idx")
                cid.toString()
            }.toSet()

            // Prime verifiedClean = true so the next concurrent searches bypass rebuildIfNeeded()
            // and discover needs_rebuild='1' INSIDE slowRead (requiring release of BOTH permits).
            assertEquals(3, fts.search("星河").size)

            db.writeTransaction { conn ->
                db.writeFtsMeta(conn, DesktopDatabase.META_KEY_NEEDS_REBUILD, "1")
                conn.createStatement().use { stmt ->
                    stmt.execute("DELETE FROM message_fts")
                    stmt.execute("DELETE FROM message_fts_rowid")
                }
            }

            // Launch 4 concurrent short-term searches (> SLOW_READ_PERMITS = 2) under a strict timeout
            val allResults = withTimeout(10_000L) {
                (1..4).map {
                    async { fts.search("星河") }
                }.awaitAll()
            }

            for (hits in allResults) {
                assertEquals(convIds, hits.map { it.conversationId }.toSet())
            }
            val needsRebuildAfter = db.read { conn ->
                db.readFtsMeta(conn, DesktopDatabase.META_KEY_NEEDS_REBUILD)
            }
            assertEquals("0", needsRebuildAfter)
            assertEquals(0, db.activeReaderCountForTest())
        } finally {
            db.walCheckpointAndClose()
        }
    }

    private data class FtsTuple(
        val conversationId: String,
        val nodeId: String,
        val messageId: String,
        val segOffset: Int,
        val text: String,
    )

    private suspend fun assertFtsMatchesSqlOracle(db: DesktopDatabase) {
        db.read { conn ->
            // 1. Check 1:1 bijection between message_fts and message_fts_rowid, and NULL metadata
            val ftsByRowId = LinkedHashMap<Long, Pair<String, String>>()
            val actualTuples = ArrayList<FtsTuple>()
            conn.createStatement().use { stmt ->
                stmt.executeQuery(
                    "SELECT rowid, conversation_id, node_id, message_id, seg_offset, text, title, update_at FROM message_fts",
                ).use { rs ->
                    while (rs.next()) {
                        val rowId = rs.getLong(1)
                        val convId = rs.getString(2)
                        val nodeId = rs.getString(3)
                        val msgId = rs.getString(4)
                        val segOffset = rs.getInt(5)
                        val text = rs.getString(6)
                        assertNull("message_fts.title must stay NULL", rs.getObject(7))
                        assertNull("message_fts.update_at must stay NULL", rs.getObject(8))
                        ftsByRowId[rowId] = convId to nodeId
                        actualTuples.add(FtsTuple(convId, nodeId, msgId, segOffset, text))
                    }
                }
            }

            val mapByRowId = LinkedHashMap<Long, Pair<String, String>>()
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT fts_rowid, conversation_id, node_id FROM message_fts_rowid").use { rs ->
                    while (rs.next()) {
                        mapByRowId[rs.getLong(1)] = rs.getString(2) to rs.getString(3)
                    }
                }
            }
            assertEquals("message_fts and message_fts_rowid must have identical rowid/conv/node mapping", ftsByRowId, mapByRowId)

            // 2. Build authoritative expected tuples from live conversations + message_node
            val expectedTuples = ArrayList<FtsTuple>()
            conn.createStatement().use { stmt ->
                stmt.executeQuery(
                    """
                    SELECT mn.conversation_id, mn.id, mn.messages
                    FROM message_node mn
                    JOIN conversations c ON c.id = mn.conversation_id
                    WHERE c.deleted_at IS NULL
                    """.trimIndent(),
                ).use { rs ->
                    while (rs.next()) {
                        val convId = rs.getString(1)
                        val nodeId = rs.getString(2)
                        val messages = decodeStoredMessages(rs.getString(3))
                        for (msg in messages) {
                            val rawText = DesktopFtsIndex.extractIndexableText(msg)
                            if (rawText.isBlank()) continue
                            for (seg in DesktopFtsIndex.segmentText(rawText)) {
                                expectedTuples.add(FtsTuple(convId, nodeId, msg.id.toString(), seg.segOffset, seg.text))
                            }
                        }
                    }
                }
            }

            assertEquals(
                expectedTuples.groupingBy { it }.eachCount(),
                actualTuples.groupingBy { it }.eachCount(),
            )
        }
    }
}
