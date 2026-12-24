package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
}
