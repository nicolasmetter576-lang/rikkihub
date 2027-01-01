package me.rerere.rikkihub.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkihub.data.db.migrations.Migration_71_72
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented migration verification template for DB71 -> DB72 (`Migration_71_72`).
 *
 * Uses a dedicated fixture database (never user data) with real `PRAGMA foreign_keys = ON`,
 * seeding both critical parent tables (`ConversationEntity`, `distill_style`) and all 18+18
 * descendant tables to guarantee zero table rebuilds, zero cascade row loss, intact rootpages,
 * all 22 new indexes, empty `distill_job_preview` with cascade delete, clean `foreign_key_check`,
 * `integrity_check = ok`, and B-1 EQP selection of `idx_chat_assistant_update`.
 */
@RunWith(AndroidJUnit4::class)
class Db72MigrationInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testDb = "migration-71-72-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        SQLiteConfiguration.openHelperFactory(context),
    )

    @Before
    @After
    fun removeFixture() {
        context.deleteDatabase(testDb)
    }

    @Test
    fun migrates71To72WithForeignKeysOnPreservingAllParentsAndDescendants() {
        val conversationDescendants = listOf(
            "message_node",
            "reply_tail",
            "reply_turn",
            "chat_send_input",
            "memory_consolidation",
            "board",
            "board_conversation_binding",
            "board_session",
            "board_steward",
            "board_steward_message",
            "board_steward_inbox",
            "board_steward_mail",
            "reply_choice",
            "reply_tail_node",
            "reply_context_part",
            "board_assistant_binding",
            "board_revision",
            "board_blob",
        )
        val distillDescendants = listOf(
            "distill_block",
            "distill_source",
            "distill_material",
            "distill_work",
            "distill_version",
            "distill_job",
            "distill_candidate",
            "distill_reading_sample",
            "distill_trial_task",
            "distill_trial_group",
            "distill_material_section",
            "distill_material_page",
            "distill_job_source",
            "distill_batch",
            "distill_trial_question",
            "distill_trial_round",
            "distill_trial_piece",
            "distill_trial_note",
        )
        val extraTables = listOf(
            "distill_text_chunk",
            "distill_operation",
            "distill_draft_recovery",
            "work_task",
            "work_version",
            "work_block",
        )
        val allCheckedTables = listOf("ConversationEntity", "distill_style") +
            conversationDescendants + distillDescendants + extraTables

        val preCounts = LinkedHashMap<String, Int>()
        val preRootPages = LinkedHashMap<String, Int>()

        helper.createDatabase(testDb, 71).use { db ->
            db.execSQL("PRAGMA foreign_keys = ON")

            // Parent 1: ConversationEntity + all 18 descendant tables
            db.execSQL(
                "INSERT INTO ConversationEntity (id, assistant_id, title, nodes, create_at, update_at, folder_id, deleted_at) " +
                    "VALUES ('conv-1', 'asst-1', 'Unfiled Chat', '[]', 100, 500, '', NULL), " +
                    "('conv-2', 'asst-1', 'Filed Chat', '[]', 200, 600, 'folder-1', NULL)"
            )
            db.execSQL(
                "INSERT INTO message_node (id, conversation_id, node_index, messages, select_index) " +
                    "VALUES ('node-1', 'conv-1', 0, '[]', 0), ('node-2', 'conv-1', 1, '[]', 0)"
            )
            db.execSQL(
                "INSERT INTO reply_tail (conversation_id, tail_id, anchor_node_id, last_answer_id) " +
                    "VALUES ('conv-1', 'tail-1', 'node-1', 'ans-1')"
            )
            db.execSQL(
                "INSERT INTO reply_turn (conversation_id, operation_id, generation, reply_epoch, path_stamp, target_stamp, " +
                    "clicked_id, question_node_id, question_id, anchor_node_id, from_answer_id, reply_id) " +
                    "VALUES ('conv-1', 'rop-1', 0, 0, 'p', 't', 'c', 'node-1', 'q1', 'node-1', 'a0', 'a1')"
            )
            db.execSQL(
                "INSERT INTO chat_send_input (position, conversation_id, operation_id, target, parts, uploads) " +
                    "VALUES (0, 'conv-1', 'send-1', 't', '[]', '[]')"
            )
            db.execSQL(
                "INSERT INTO memory_consolidation (conversation_id, memory_id, consolidated_at) " +
                    "VALUES ('conv-1', 'asst-1', 500)"
            )
            db.execSQL(
                "INSERT INTO board (id, name, kind, owner_conversation_id, created_at, updated_at) " +
                    "VALUES ('board-1', 'Board 1', 'whiteboard', 'conv-1', 100, 100)"
            )
            db.execSQL(
                "INSERT INTO board_conversation_binding (conversation_id, board_id) VALUES ('conv-1', 'board-1')"
            )
            db.execSQL(
                "INSERT INTO board_session (board_id, conversation_id) VALUES ('board-1', 'conv-1')"
            )
            db.execSQL(
                "INSERT INTO board_steward (conversation_id, updated_at) VALUES ('conv-1', 100)"
            )
            db.execSQL(
                "INSERT INTO board_steward_message (conversation_id, seq, kind, message, created_at) " +
                    "VALUES ('conv-1', 1, 'info', 'hello', 100)"
            )
            db.execSQL(
                "INSERT INTO board_steward_inbox (id, conversation_id, source, text, created_at) " +
                    "VALUES ('inbox-1', 'conv-1', 'sys', 'note', 100)"
            )
            db.execSQL(
                "INSERT INTO board_steward_mail (id, conversation_id, board_id, text, created_at) " +
                    "VALUES ('mail-1', 'conv-1', 'board-1', 'mail', 100)"
            )
            db.execSQL(
                "INSERT INTO reply_choice (conversation_id, anchor_node_id, answer_id, tail_id) " +
                    "VALUES ('conv-1', 'node-1', 'ans-1', 'tail-1')"
            )
            db.execSQL(
                "INSERT INTO reply_tail_node (conversation_id, node_id, tail_id, ordinal) " +
                    "VALUES ('conv-1', 'node-2', 'tail-1', 0)"
            )
            db.execSQL(
                "INSERT INTO reply_context_part (conversation_id, tail_id, kind, subject_id, part_no, data) " +
                    "VALUES ('conv-1', 'tail-1', 'policy', 'node-1', 0, X'0102')"
            )
            db.execSQL(
                "INSERT INTO board_assistant_binding (assistant_id, board_id) VALUES ('asst-1', 'board-1')"
            )
            db.execSQL(
                "INSERT INTO board_revision (id, board_id, created_at, source, panels) " +
                    "VALUES ('rev-1', 'board-1', 100, 'user', '[]')"
            )
            db.execSQL(
                "INSERT INTO board_blob (board_id, hash, content) VALUES ('board-1', 'h1', 'body')"
            )

            // Parent 2: distill_style + all 18 descendant tables + shared chunk/op/draft/work tables
            db.execSQL(
                "INSERT INTO distill_text_chunk (blob_id, chunk_index, start_offset, char_length, content) " +
                    "VALUES ('blob-seed', 0, 0, 4, 'seed')"
            )
            db.execSQL(
                "INSERT INTO distill_style (id, name, template_snapshot_blob_id, supplement_blob_id, created_at, updated_at) " +
                    "VALUES ('style-1', 'Style 1', 'blob-seed', 'blob-seed', 100, 100)"
            )
            db.execSQL(
                "INSERT INTO distill_block (id, style_id, title, content_blob_id, updated_at) " +
                    "VALUES ('blk-1', 'style-1', 'Block 1', 'blob-seed', 100)"
            )
            db.execSQL(
                "INSERT INTO distill_source (id, style_id, content_blob_id, created_at, updated_at) " +
                    "VALUES ('src-1', 'style-1', 'blob-seed', 100, 100)"
            )
            db.execSQL(
                "INSERT INTO distill_material (id, style_id, title, file_name, format, text_file, char_length, created_at, updated_at) " +
                    "VALUES ('mat-1', 'style-1', 'Book', 'a.txt', 'text', '00000000-0000-0000-0000-000000000001.text', 10, 100, 100)"
            )
            db.execSQL(
                "INSERT INTO distill_work (id, style_id, kind, status, payload_blob_id, updated_at) " +
                    "VALUES ('dw-1', 'style-1', 'refine', 'DONE', 'blob-seed', 100)"
            )
            db.execSQL(
                "INSERT INTO distill_version (id, style_id, version_number, kind, payload_blob_id, created_at) " +
                    "VALUES ('ver-1', 'style-1', 1, 'MANUAL', 'blob-seed', 100)"
            )
            db.execSQL(
                "INSERT INTO distill_job (id, style_id, operation_id, status, template_snapshot_blob_id, streaming_preview_blob_id, output_blob_id, created_at, updated_at) " +
                    "VALUES ('job-1', 'style-1', 'jop-1', 'COMPLETED', 'blob-seed', 'blob-seed', 'blob-seed', 100, 100)"
            )
            db.execSQL(
                "INSERT INTO distill_candidate (id, style_id, job_id, status, raw_text_blob_id, payload_blob_id, created_at, updated_at) " +
                    "VALUES ('cand-1', 'style-1', 'job-1', 'PENDING', 'blob-seed', 'blob-seed', 100, 100)"
            )
            db.execSQL(
                "INSERT INTO distill_reading_sample (id, style_id, body_blob_id, order_index, is_default, revision, deleted) " +
                    "VALUES ('rs-1', 'style-1', 'blob-seed', 0, 1, 1, 0)"
            )
            db.execSQL(
                "INSERT INTO distill_trial_task (id, style_id, body_blob_id, revision, deleted) " +
                    "VALUES ('tt-1', 'style-1', 'blob-seed', 1, 0)"
            )
            db.execSQL(
                "INSERT INTO distill_trial_group (id, style_id, title, condition_blob_id, adjustment_blob_id, revision, status, work_id, updated_at) " +
                    "VALUES ('tg-1', 'style-1', 'Group 1', 'blob-seed', 'blob-seed', 1, 'done', 'dw-1', 100)"
            )
            db.execSQL(
                "INSERT INTO distill_material_section (material_id, section_index, title, preview, level, start_offset, end_offset, tokens, supplement, selected) " +
                    "VALUES ('mat-1', 0, 'Ch1', 'prev', 1, 0, 10, 5, 0, 1)"
            )
            db.execSQL(
                "INSERT INTO distill_material_page (material_id, page_number) VALUES ('mat-1', 1)"
            )
            db.execSQL(
                "INSERT INTO distill_job_source (job_id, material_id, text_file) " +
                    "VALUES ('job-1', 'mat-1', '00000000-0000-0000-0000-000000000001.text')"
            )
            db.execSQL(
                "INSERT INTO distill_batch (id, job_id, level, order_index, first_title, last_title, char_length, tokens, status, updated_at) " +
                    "VALUES ('bat-1', 'job-1', 0, 0, 'A', 'B', 10, 5, 'DONE', 100)"
            )
            db.execSQL(
                "INSERT INTO distill_trial_question (group_id, question_id, ordinal, input_blob_id) " +
                    "VALUES ('tg-1', 'q-1', 0, 'blob-seed')"
            )
            db.execSQL(
                "INSERT INTO distill_trial_round (id, group_id, ordinal, plan_blob_id) " +
                    "VALUES ('tr-1', 'tg-1', 0, 'blob-seed')"
            )
            db.execSQL(
                "INSERT INTO distill_trial_piece (id, round_id, question_id, status, review_revision, output_blob_id, usage_json, receipt_json) " +
                    "VALUES ('tp-1', 'tr-1', 'q-1', 'done', 1, 'blob-seed', '{}', '{}')"
            )
            db.execSQL(
                "INSERT INTO distill_trial_note (piece_id, note_id, payload_blob_id, ordinal) " +
                    "VALUES ('tp-1', 'tn-1', 'blob-seed', 0)"
            )
            db.execSQL(
                "INSERT INTO distill_operation (operation_id, domain, target_id, status, payload_blob_id, created_at, updated_at) " +
                    "VALUES ('style_update:op-1', 'style_update', 'style-1', 'APPLIED', 'blob-seed', 100, 100)"
            )
            db.execSQL(
                "INSERT INTO distill_draft_recovery (style_id, client_key, payload_blob_id, updated_at) " +
                    "VALUES ('style-1', 'app', 'blob-seed', 100)"
            )
            db.execSQL(
                "INSERT INTO work_task (id, conversation_id, operation_key, request_hash, anchor, role, label, backend, " +
                    "context_key, payload, auto_wake, independent, input_id, created_at, updated_at, status, attempt, revision, " +
                    "goal_revision, wait_ids, wait_any, pause_requested, checkpoint_sequence) " +
                    "VALUES ('wt-1', 'conv-1', 'k1', 'h1', 'a', 'r', 'l', 'b', 'ck', '{}', 0, 0, 'in1', 100, 100, 'DONE', 1, 1, 0, '[]', 0, 0, 0)"
            )
            db.execSQL(
                "INSERT INTO work_version (id, document_id, version, label, task_id, conversation_id, kind, sha256, bytes, created_at) " +
                    "VALUES ('wv-1', 'doc-1', 1, 'v1', 'wt-1', 'conv-1', 'md', 'abc', 4, 100)"
            )
            db.execSQL(
                "INSERT INTO work_block (sha256, position, body) VALUES ('abc', 0, X'61626364')"
            )

            db.query("PRAGMA foreign_key_check").use { c ->
                assertFalse("Seeded DB71 must pass foreign_key_check", c.moveToFirst())
            }
            for (table in allCheckedTables) {
                preCounts[table] = db.count(table)
                assertTrue("Expected seeded rows in $table", preCounts.getValue(table) > 0)
            }
            preRootPages["ConversationEntity"] = db.rootPage("ConversationEntity")
            preRootPages["distill_style"] = db.rootPage("distill_style")
        }

        val db = helper.runMigrationsAndValidate(testDb, 72, true, Migration_71_72)
        try {
            assertEquals(MigrationState.Idle, DatabaseMigrationTracker.state.value)

            // 1. Zero row loss across both parent tables + all 36 descendants + extra tables
            for (table in allCheckedTables) {
                assertEquals("Row count changed during 71->72 for $table", preCounts.getValue(table), db.count(table))
            }
            // Parent table rootpages remain unchanged (proves zero DROP/rebuild)
            assertEquals(preRootPages["ConversationEntity"], db.rootPage("ConversationEntity"))
            assertEquals(preRootPages["distill_style"], db.rootPage("distill_style"))

            // 2. All 22 new indexes exist with exact non-unique definitions
            val expectedIndexes: Map<String, Pair<String, List<String>>> = linkedMapOf(
                "index_distill_job_preview_preview_blob_id" to ("distill_job_preview" to listOf("preview_blob_id")),
                "index_distill_style_template_snapshot_blob_id" to ("distill_style" to listOf("template_snapshot_blob_id")),
                "index_distill_style_supplement_blob_id" to ("distill_style" to listOf("supplement_blob_id")),
                "index_distill_job_template_snapshot_blob_id" to ("distill_job" to listOf("template_snapshot_blob_id")),
                "index_distill_job_streaming_preview_blob_id" to ("distill_job" to listOf("streaming_preview_blob_id")),
                "index_distill_job_output_blob_id" to ("distill_job" to listOf("output_blob_id")),
                "index_distill_candidate_raw_text_blob_id" to ("distill_candidate" to listOf("raw_text_blob_id")),
                "index_distill_candidate_payload_blob_id" to ("distill_candidate" to listOf("payload_blob_id")),
                "index_distill_operation_payload_blob_id" to ("distill_operation" to listOf("payload_blob_id")),
                "index_distill_draft_recovery_payload_blob_id" to ("distill_draft_recovery" to listOf("payload_blob_id")),
                "index_distill_trial_task_body_blob_id" to ("distill_trial_task" to listOf("body_blob_id")),
                "index_distill_reading_sample_body_blob_id" to ("distill_reading_sample" to listOf("body_blob_id")),
                "index_distill_trial_group_condition_blob_id" to ("distill_trial_group" to listOf("condition_blob_id")),
                "index_distill_trial_group_adjustment_blob_id" to ("distill_trial_group" to listOf("adjustment_blob_id")),
                "index_distill_trial_question_input_blob_id" to ("distill_trial_question" to listOf("input_blob_id")),
                "index_distill_trial_round_plan_blob_id" to ("distill_trial_round" to listOf("plan_blob_id")),
                "index_distill_trial_piece_output_blob_id" to ("distill_trial_piece" to listOf("output_blob_id")),
                "index_distill_trial_note_payload_blob_id" to ("distill_trial_note" to listOf("payload_blob_id")),
                "index_work_version_task_id" to ("work_version" to listOf("task_id")),
                "idx_chat_assistant_update" to ("ConversationEntity" to listOf("assistant_id", "deleted_at", "is_pinned", "update_at", "id")),
                "idx_chat_folder_update" to ("ConversationEntity" to listOf("folder_id", "deleted_at", "is_pinned", "update_at", "id")),
                "idx_chat_home_update" to ("ConversationEntity" to listOf("deleted_at", "is_pinned", "update_at", "id")),
            )
            assertEquals(22, expectedIndexes.size)
            for ((indexName, pair) in expectedIndexes) {
                val (tableName, expectedCols) = pair
                val (unique, actualCols) = db.indexSpec(tableName, indexName)
                assertFalse("Index $indexName must be non-unique", unique)
                assertEquals("Column mismatch for index $indexName", expectedCols, actualCols)
            }

            // 3. New table distill_job_preview starts empty and cascades on DELETE FROM distill_job
            assertEquals(0, db.count("distill_job_preview"))
            db.execSQL("PRAGMA foreign_keys = ON")
            db.execSQL(
                "INSERT INTO distill_job_preview (job_id, attempt, restore_generation, process_token, seq, preview_blob_id, usage_json, updated_at) " +
                    "VALUES ('job-1', 1, 'gen-1', 'tok-1', 9, 'blob-seed', '{}', 900)"
            )
            assertEquals(1, db.count("distill_job_preview"))

            // 4. Integrity & foreign key checks pass cleanly
            db.query("PRAGMA foreign_key_check").use { c ->
                assertFalse("Migrated DB72 must have zero foreign_key_check violations", c.moveToFirst())
            }
            db.query("PRAGMA integrity_check").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("ok", c.getString(0))
            }

            // 5. B-1 EQP check: +folder_id = '' hits idx_chat_assistant_update, not idx_chat_folder_update
            val eqp = db.query(
                "EXPLAIN QUERY PLAN SELECT id, title FROM ConversationEntity " +
                    "WHERE assistant_id = 'asst-1' AND +folder_id = '' AND deleted_at IS NULL " +
                    "ORDER BY is_pinned DESC, update_at DESC, id DESC"
            ).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("detail"))) }
            }
            assertTrue("Expected idx_chat_assistant_update in $eqp", eqp.any { "idx_chat_assistant_update" in it })
            assertFalse("Must not pick idx_chat_folder_update in $eqp", eqp.any { "idx_chat_folder_update" in it })
            assertFalse("Must not sort with TEMP B-TREE in $eqp", eqp.any { "TEMP B-TREE" in it })

            // Verify FK CASCADE on distill_job_preview
            db.execSQL("DELETE FROM distill_job WHERE id = 'job-1'")
            assertEquals(0, db.count("distill_job_preview"))
        } finally {
            db.close()
        }
    }

    private fun SupportSQLiteDatabase.count(table: String): Int =
        query("SELECT COUNT(*) FROM `$table`").use { c ->
            assertTrue(c.moveToFirst())
            c.getInt(0)
        }

    private fun SupportSQLiteDatabase.rootPage(table: String): Int =
        query("SELECT rootpage FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use { c ->
            assertTrue("Missing table $table", c.moveToFirst())
            c.getInt(0)
        }

    private fun SupportSQLiteDatabase.indexSpec(table: String, indexName: String): Pair<Boolean, List<String>> {
        var found = false
        var unique = false
        query("PRAGMA index_list(`$table`)").use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == indexName) {
                    found = true
                    unique = c.getInt(2) != 0
                    break
                }
            }
        }
        assertTrue("Missing index $indexName on $table", found)
        val cols = query("PRAGMA index_info(`$indexName`)").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(2)) }
        }
        return unique to cols
    }
}
