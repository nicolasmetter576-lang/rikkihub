package me.rerere.rikkihub.data.db.dao

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.db.entity.BoardStewardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMailEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 看板总管四张表（v55 → v56 AutoMigration）及 [BoardStewardDAO] 关键约束的真机/模拟器 SQLite 仪器测试：
 * - 迁移后四张表为空、既有 board 表数据完好；
 * - 删除父会话时四张表按外键 CASCADE 清理，且不影响其他会话；
 * - [BoardStewardDAO.claim] 原子事务（成功提交与冲突回滚）、[BoardStewardDAO.updateRunningMessage] 状态守卫、
 *   [BoardStewardDAO.deleteCheckpointsBySeq] 类型守卫以及信件投递隔离。
 */
@RunWith(AndroidJUnit4::class)
class BoardStewardMigrationInstrumentedTest {
    private val testDbName = "board-steward-migration-test"
    private val stewardTables = listOf(
        "board_steward",
        "board_steward_message",
        "board_steward_inbox",
        "board_steward_mail",
    )

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        SQLiteConfiguration.openHelperFactory(InstrumentationRegistry.getInstrumentation().targetContext),
    )

    @Test
    fun migration55To56AddsStewardTablesAndCascadesOnConversationDelete() {
        helper.createDatabase(testDbName, 55).use { db ->
            db.execSQL("INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) VALUES ('c1', 'chat1', '[]', 1, 1)")
            db.execSQL("INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) VALUES ('c2', 'chat2', '[]', 1, 1)")
            db.execSQL("INSERT INTO board (id, name, kind, created_at, updated_at) VALUES ('b_keep', 'Keep', 'PERSISTENT', 1, 1)")
        }

        helper.runMigrationsAndValidate(testDbName, 56, true).use { db ->
            stewardTables.forEach { assertEquals(it, 0, db.count(it)) }
            assertEquals(1, db.count("board"))

            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL("INSERT INTO board_steward (conversation_id, updated_at) VALUES ('c1', 10), ('c2', 20)")
            db.execSQL(
                "INSERT INTO board_steward_message (conversation_id, seq, kind, status, message, created_at) " +
                    "VALUES ('c1', 1, 'USER', NULL, '{}', 10), ('c2', 1, 'STEWARD', 'DONE', '{}', 20)"
            )
            db.execSQL(
                "INSERT INTO board_steward_inbox (id, conversation_id, source, text, created_at) " +
                    "VALUES ('i1', 'c1', 'MAIN_TOOL', 'hi', 10), ('i2', 'c2', 'STEWARD_VIEW', 'yo', 20)"
            )
            db.execSQL(
                "INSERT INTO board_steward_mail (id, conversation_id, board_id, text, created_at) " +
                    "VALUES ('m1', 'c1', 'b_keep', 'note1', 10), ('m2', 'c2', 'b_keep', 'note2', 20)"
            )

            // Defaults on board_steward
            db.query("SELECT cli_session, fed_path, fed_flags FROM board_steward WHERE conversation_id = 'c1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("", c.getString(0))
                assertEquals("[]", c.getString(1))
                assertEquals("{}", c.getString(2))
            }

            // Hard-deleting c1 cascades only c1's steward rows; c2 stays intact.
            db.execSQL("DELETE FROM ConversationEntity WHERE id = 'c1'")
            assertEquals(listOf("c2"), db.strings("SELECT conversation_id FROM board_steward"))
            assertEquals(listOf("c2"), db.strings("SELECT conversation_id FROM board_steward_message"))
            assertEquals(listOf("i2"), db.strings("SELECT id FROM board_steward_inbox"))
            assertEquals(listOf("m2"), db.strings("SELECT id FROM board_steward_mail"))
        }
    }

    @Test
    fun migration56To57KeepsActiveConversationBoardStewardAndLinkedPresets() {
        val settings = """{"mainAware":false,"stewardModelId":"old","instructions":"keep"}"""
        val presets = """[{"id":"shared","key":"editor"}]"""
        val projection = """[{"id":"local","key":"editor","libraryPresetId":"shared"}]"""
        helper.createDatabase(testDbName, 56).use { db ->
            db.execSQL(
                "INSERT INTO ConversationEntity (id, assistant_id, title, nodes, create_at, update_at, revision, generation) " +
                    "VALUES ('c', 'a', 'original', '[]', 1, 2, 7, 3)"
            )
            db.execSQL("INSERT INTO message_node (id, conversation_id, node_index, messages, select_index) VALUES ('n', 'c', 0, '[{}]', 0)")
            db.execSQL(
                "INSERT INTO board (id, name, kind, settings, created_at, updated_at) VALUES ('b', 'Keep', 'PERSISTENT', ?, 1, 2)",
                arrayOf(settings),
            )
            db.execSQL("INSERT INTO board_assistant_binding (assistant_id, board_id) VALUES ('a', 'b')")
            db.execSQL(
                "INSERT INTO board_steward (conversation_id, cli_session, fed_path, fed_board_id, fed_revision_id, fed_flags, updated_at) " +
                    """VALUES ('c', 'cli', '["node"]', 'b', 'rev', '{"mainAware":false}', 3)"""
            )
            db.execSQL(
                "INSERT INTO board_steward_message (conversation_id, seq, kind, status, message, created_at) " +
                    "VALUES ('c', 3, 'STEWARD', 'DONE', 'reply', 4)"
            )
            db.execSQL(
                "INSERT INTO board_steward_inbox (id, conversation_id, source, text, created_at) " +
                    "VALUES ('i', 'c', 'MAIN_TOOL', 'request', 5)"
            )
            db.execSQL(
                "INSERT INTO board_steward_mail (id, conversation_id, board_id, text, created_at) " +
                    "VALUES ('m', 'c', 'b', 'undelivered', 6)"
            )
            db.execSQL("INSERT INTO subagent_preset_library (id, presets, revision) VALUES (1, ?, 9)", arrayOf(presets))
            db.execSQL(
                "INSERT INTO workspaces (id, name, root, shell_status, created_at, updated_at, subagent_presets) " +
                    "VALUES ('w', 'old', '/w', 'ready', 1, 1, ?)", arrayOf(projection),
            )
        }
        helper.runMigrationsAndValidate(testDbName, 57, true).use { db ->
            assertEquals(listOf("original"), db.strings(
                "SELECT title FROM ConversationEntity WHERE id='c' AND revision=7 AND generation=3 AND collaboration_override IS NULL"
            ))
            assertEquals(listOf("[{}]"), db.strings("SELECT messages FROM message_node WHERE conversation_id='c'"))
            assertEquals(listOf(settings), db.strings(
                "SELECT settings FROM board JOIN board_assistant_binding ON id=board_id WHERE assistant_id='a'"
            ))
            assertEquals(listOf("cli"), db.strings(
                "SELECT cli_session FROM board_steward WHERE fed_board_id='b' AND fed_revision_id='rev' " +
                    """AND fed_path='["node"]' AND fed_flags='{"mainAware":false}'"""
            ))
            assertEquals(listOf("reply"), db.strings("SELECT message FROM board_steward_message WHERE seq=3 AND status='DONE'"))
            assertEquals(listOf("request"), db.strings("SELECT text FROM board_steward_inbox WHERE target IS NULL"))
            assertEquals(listOf("undelivered"), db.strings(
                "SELECT text FROM board_steward_mail WHERE board_id='b' AND sender='TRINE' AND delivered_message_id IS NULL"
            ))
            assertEquals(listOf(presets), db.strings("SELECT presets FROM subagent_preset_library WHERE revision=9 AND builtins_version=0"))
            assertEquals(listOf(projection), db.strings("SELECT subagent_presets FROM workspaces WHERE id='w'"))
        }
    }

    @Test
    fun boardStewardDaoEnforcesClaimAtomicityStatusGuardsAndMailDelivery() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(RequerySQLiteOpenHelperFactory())
            .allowMainThreadQueries()
            .build()
        try {
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at, assistant_id) VALUES ('c1', 'Steward Test', '[]', 1, 1, 'a')"
            )
            val dao = db.boardStewardDao()

            val conversations = db.conversationDao()
            val config = """{"mode":"SOLO","enabledSpecialistIds":[]}"""
            assertEquals(1, conversations.updateCollaboration("c1", config, 0, 0))
            assertEquals(0, conversations.updateCollaboration("c1", null, 0, 0))
            assertEquals(0, conversations.updateCollaboration("c1", null, 1, 1))
            assertEquals(config, conversations.getConversationById("c1")?.collaborationOverride)
            assertEquals(1, conversations.updateCollaboration("c1", null, 1, 0))
            assertNull(conversations.getConversationById("c1")?.collaborationOverride)

            // 1. Atomic claim succeeds and deletes inbox + inserts messages + upserts steward.
            dao.insertInbox(BoardStewardInboxEntity("in1", "c1", "MAIN_TOOL", "update hp", 10L))
            val userMsg = BoardStewardMessageEntity("c1", 1L, "USER", null, 1L, null, """{"id":"u1"}""", 11L)
            val runningReply = BoardStewardMessageEntity("c1", 2L, "STEWARD", "RUNNING", 1L, null, """{"id":"r1","v":1}""", 12L)
            val steward = BoardStewardEntity("c1", fedPath = """[{"id":"m1","fingerprint":"fp1"}]""", updatedAt = 12L)
            dao.claim(listOf("in1"), listOf(userMsg, runningReply), steward)

            assertTrue(dao.getInbox("c1").isEmpty())
            assertEquals(2L, dao.maxSeq("c1"))
            assertNotNull(dao.getSteward("c1"))

            // 2. Claim rollback on PK collision leaves new inbox row and old steward cursor untouched.
            dao.insertInbox(BoardStewardInboxEntity("in2", "c1", "STEWARD_VIEW", "retry", 15L, target = "destination"))
            val collision = BoardStewardMessageEntity("c1", 1L, "USER", null, 1L, null, """{"id":"dup"}""", 16L)
            val rolledBack = runCatching {
                dao.claim(
                    listOf("in2"),
                    listOf(collision),
                    steward.copy(fedPath = """[{"id":"should_not_persist"}]""", updatedAt = 99L),
                )
            }.isFailure
            assertTrue("Duplicate seq must fail claim transaction", rolledBack)
            assertEquals(listOf("in2"), dao.getInbox("c1").map { it.id })
            assertEquals("destination", dao.getInbox("c1").single().target)
            assertEquals(12L, dao.getSteward("c1")?.updatedAt)

            // 3. updateRunningMessage succeeds while RUNNING, refuses after terminal status.
            assertEquals(1, dao.updateRunningMessage("c1", 2L, """{"id":"r1","v":2}"""))
            assertEquals("""{"id":"r1","v":2}""", dao.getMessages("c1").first { it.seq == 2L }.message)

            dao.upsertMessage(runningReply.copy(status = "DONE", message = """{"id":"r1","final":true}"""))
            assertEquals(0, dao.updateRunningMessage("c1", 2L, """{"id":"r1","late":true}"""))
            assertEquals("""{"id":"r1","final":true}""", dao.getMessages("c1").first { it.seq == 2L }.message)

            // 4. deleteCheckpointsBySeq deletes ONLY CHECKPOINT rows even if regular seqs are included.
            val cp = BoardStewardMessageEntity("c1", 3L, "CHECKPOINT", null, null, 2L, """{"id":"cp1"}""", 20L)
            dao.insertMessages(listOf(cp))
            assertEquals(1, dao.deleteCheckpointsBySeq("c1", listOf(1L, 2L, 3L)))
            assertEquals(listOf(1L, 2L), dao.getMessages("c1").map { it.seq })

            // 5. Mail upsert + targeted delivery leaves newly written letters undelivered.
            dao.upsertMail(BoardStewardMailEntity("mail1", "c1", "b1", "v1", null, 30L))
            dao.upsertMail(BoardStewardMailEntity("mail1", "c1", "b1", "v2", null, 31L))
            dao.upsertMail(BoardStewardMailEntity("mail2", "c1", "b1", "later", null, 32L, sender = "FUSION"))
            assertEquals(listOf("mail1" to "v2", "mail2" to "later"), dao.getUndeliveredMail("c1").map { it.id to it.text })

            dao.markMailDelivered(listOf("mail1"), "user-msg-42")
            assertEquals(listOf("mail2"), dao.getUndeliveredMail("c1").map { it.id })
            assertEquals("FUSION", dao.getUndeliveredMail("c1").single().sender)
            // Re-marking mail1 with another messageId is a no-op because delivered_message_id is non-null.
            dao.markMailDelivered(listOf("mail1"), "user-msg-99")
            assertNull(dao.getUndeliveredMail("c1").firstOrNull { it.id == "mail1" })
        } finally {
            db.close()
        }
    }

    private fun SupportSQLiteDatabase.count(table: String): Int = query("SELECT COUNT(*) FROM $table").use { c ->
        assertTrue(c.moveToFirst())
        c.getInt(0)
    }

    private fun SupportSQLiteDatabase.strings(sql: String): List<String> = query(sql).use { c ->
        buildList { while (c.moveToNext()) add(c.getString(0)) }
    }
}
