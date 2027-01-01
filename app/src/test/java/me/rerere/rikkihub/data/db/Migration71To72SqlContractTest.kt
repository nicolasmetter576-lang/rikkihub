package me.rerere.rikkihub.data.db

import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.db.migrations.MIGRATION_71_72_SQL
import me.rerere.rikkihub.data.db.migrations.Migration_71_72
import me.rerere.rikkihub.data.distill.DISTILL_OP_STYLE_UPDATE
import me.rerere.rikkihub.data.distill.DistillDao
import me.rerere.rikkihub.data.distill.DistillOperationEntity
import me.rerere.rikkihub.data.distill.DistillOperationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.Executor

class Migration71To72SqlContractTest {
    private fun resolveAppFile(relative: String): File =
        sequenceOf(
            File(relative),
            File("app/$relative"),
            File("../app/$relative"),
        ).firstOrNull { it.isFile }
            ?: error("Cannot find $relative from ${File(".").absolutePath}")

    private fun resolveSource(packageRelative: String): String =
        resolveAppFile("src/main/java/me/rerere/rikkihub/$packageRelative").readText()

    @Test
    fun `migration 71 to 72 metadata and whitelist execute exact 23 create statements with zero drop or alter`() {
        assertEquals(71, Migration_71_72.startVersion)
        assertEquals(72, Migration_71_72.endVersion)

        val executed = mutableListOf<String>()
        var observedStateDuringMigration: MigrationState? = null
        val recordingDb = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            when (method.name) {
                "execSQL" -> {
                    observedStateDuringMigration = DatabaseMigrationTracker.state.value
                    executed.add(args!![0] as String)
                    Unit
                }
                else -> error("Unexpected SupportSQLiteDatabase.${method.name} during Migration_71_72")
            }
        } as SupportSQLiteDatabase

        Migration_71_72.migrate(recordingDb)

        assertEquals(MigrationState.Migrating(71, 72), observedStateDuringMigration)
        assertEquals(MigrationState.Idle, DatabaseMigrationTracker.state.value)
        assertEquals(23, executed.size)
        assertEquals(MIGRATION_71_72_SQL, executed)

        val tableCreates = executed.filter { it.startsWith("CREATE TABLE IF NOT EXISTS ") }
        val indexCreates = executed.filter { it.startsWith("CREATE INDEX IF NOT EXISTS ") }
        assertEquals(1, tableCreates.size)
        assertEquals(22, indexCreates.size)
        assertTrue(tableCreates.single().contains("`distill_job_preview`"))

        val forbiddenTokens = listOf("DROP ", "ALTER ", "PRAGMA ", "DELETE ", "UPDATE ", "INSERT ", "REPLACE ")
        for (sql in executed) {
            assertFalse("Multi-statement SQL forbidden: $sql", sql.contains(";"))
            assertTrue(
                "Only CREATE TABLE/INDEX IF NOT EXISTS allowed: $sql",
                sql.startsWith("CREATE TABLE IF NOT EXISTS ") || sql.startsWith("CREATE INDEX IF NOT EXISTS "),
            )
            // Strip standard FK referential action clauses (`ON UPDATE NO ACTION`, `ON DELETE CASCADE`)
            // inside `CREATE TABLE` before scanning for destructive DML/DDL tokens.
            val sanitizedUpper = sql.uppercase()
                .replace("ON UPDATE NO ACTION", "")
                .replace("ON DELETE CASCADE", "")
            for (token in forbiddenTokens) {
                assertFalse("Forbidden SQL token '$token' in: $sql", sanitizedUpper.contains(token))
            }
            assertFalse("Pruned table must not appear: $sql", sql.contains("distill_style_receipt_ref"))
            assertFalse("Pruned table must not appear: $sql", sql.contains("distill_session_step_meta"))
            assertFalse("Pruned *_create index must not appear: $sql", sql.contains("_create`"))
        }

        val expectedIndexNames = listOf(
            "index_distill_job_preview_preview_blob_id",
            "index_distill_style_template_snapshot_blob_id",
            "index_distill_style_supplement_blob_id",
            "index_distill_job_template_snapshot_blob_id",
            "index_distill_job_streaming_preview_blob_id",
            "index_distill_job_output_blob_id",
            "index_distill_candidate_raw_text_blob_id",
            "index_distill_candidate_payload_blob_id",
            "index_distill_operation_payload_blob_id",
            "index_distill_draft_recovery_payload_blob_id",
            "index_distill_trial_task_body_blob_id",
            "index_distill_reading_sample_body_blob_id",
            "index_distill_trial_group_condition_blob_id",
            "index_distill_trial_group_adjustment_blob_id",
            "index_distill_trial_question_input_blob_id",
            "index_distill_trial_round_plan_blob_id",
            "index_distill_trial_piece_output_blob_id",
            "index_distill_trial_note_payload_blob_id",
            "index_work_version_task_id",
            "idx_chat_assistant_update",
            "idx_chat_folder_update",
            "idx_chat_home_update",
        )
        val actualIndexNames = indexCreates.map { sql ->
            Regex("""CREATE INDEX IF NOT EXISTS `([^`]+)`""").find(sql)?.groupValues?.get(1)
                ?: error("Could not extract index name from $sql")
        }
        assertEquals(expectedIndexNames, actualIndexNames)
    }

    @Test
    fun `appDatabase is version 72 with DistillJobPreviewEntity registered in factory and zero AutoMigration 71 to 72`() {
        assertEquals(72, AppDatabase.VERSION)

        val dbSource = resolveSource("data/db/AppDatabase.kt")
        assertTrue(dbSource.contains("internal const val APP_DATABASE_VERSION = 72"))
        assertTrue(dbSource.contains("DistillJobPreviewEntity::class"))
        assertTrue(dbSource.contains("AutoMigration(from = 70, to = 71)"))
        assertFalse(
            "AppDatabase must NOT declare AutoMigration(from = 71, to = 72)",
            Regex("""AutoMigration\s*\(\s*from\s*=\s*71\s*,\s*to\s*=\s*72""").containsMatchIn(dbSource),
        )
        assertFalse(dbSource.contains("DistillStyleReceiptRefEntity"))
        assertFalse(dbSource.contains("DistillSessionStepMetaEntity"))

        val factorySource = resolveSource("data/db/AppDatabaseFactory.kt")
        assertTrue(factorySource.contains("Migration_71_72,"))
    }

    @Test
    fun `conversationEntity conversationDao and distillDao match DB72 and B-1 contracts`() {
        val convEntity = resolveSource("data/db/entity/ConversationEntity.kt")
        assertTrue(convEntity.contains("""Index("assistant_id")"""))
        assertTrue(convEntity.contains("""Index("folder_id")"""))
        assertTrue(convEntity.contains("""name = "idx_chat_assistant_update""""))
        assertTrue(convEntity.contains("""name = "idx_chat_folder_update""""))
        assertTrue(convEntity.contains("""name = "idx_chat_home_update""""))
        assertFalse("ConversationEntity indexes must remain all-ASC without orders=", convEntity.contains("orders"))
        assertFalse("Pruned *_create indexes must not be declared", convEntity.contains("idx_chat_assistant_create"))
        assertFalse("Pruned *_create indexes must not be declared", convEntity.contains("idx_chat_folder_create"))
        assertFalse("Pruned *_create indexes must not be declared", convEntity.contains("idx_chat_home_create"))

        val convDao = resolveSource("data/db/dao/ConversationDAO.kt")
        assertFalse("Static paging must not use CASE WHEN :sortByCreateTime", convDao.contains("CASE WHEN :sortByCreateTime"))
        assertTrue("Unfiled assistant query must use unary +folder_id = ''", convDao.contains("AND +folder_id = ''"))
        assertTrue(
            "hasReplyTails must check both reply_tail and reply_tail_node",
            convDao.contains("EXISTS(SELECT 1 FROM reply_tail WHERE conversation_id = c.id) OR EXISTS(SELECT 1 FROM reply_tail_node WHERE conversation_id = c.id)"),
        )

        val distillDao = resolveSource("data/distill/DistillDao.kt")
        val isBlobStart = distillDao.indexOf("SELECT EXISTS(SELECT 1 FROM distill_style WHERE template_snapshot_blob_id = :blobId)")
        val isBlobEnd = distillDao.indexOf("suspend fun isBlobReferenced", isBlobStart)
        assertTrue(isBlobStart >= 0 && isBlobEnd > isBlobStart)
        val isBlobQuery = distillDao.substring(isBlobStart, isBlobEnd)
        assertTrue(isBlobQuery.contains("FROM distill_job_preview WHERE preview_blob_id = :blobId"))
        val existsBodies = Regex("""EXISTS\(([^)]+)\)""").findAll(isBlobQuery).map { it.groupValues[1] }.toList()
        assertEquals("Expected 31 independent indexed EXISTS clauses in isBlobReferenced", 31, existsBodies.size)
        for (body in existsBodies) {
            assertFalse("Internal OR inside EXISTS disables index seek: $body", body.contains(" OR "))
        }
    }

    @Test
    fun `sqlite3 executes schema 71 plus migration 71 to 72 idempotently and unfiled query hits idx_chat_assistant_update`() {
        val hasPythonSqlite = runCatching {
            ProcessBuilder("python3", "-c", "import sqlite3").start().waitFor() == 0
        }.getOrDefault(false)
        assumeTrue("python3 with sqlite3 stdlib is required for live SQLite EQP check", hasPythonSqlite)

        val schema71 = resolveAppFile("schemas/me.rerere.rikkihub.data.db.AppDatabase/71.json")
        val ddlFile = File.createTempFile("migration_71_72_", ".sql").apply {
            deleteOnExit()
            writeText(MIGRATION_71_72_SQL.joinToString("\n---DDL_SEP---\n"))
        }

        val pyScript = """
import json, sqlite3, sys

schema_path, ddl_path = sys.argv[1], sys.argv[2]
with open(schema_path, 'r', encoding='utf-8') as f:
    schema = json.load(f)
with open(ddl_path, 'r', encoding='utf-8') as f:
    ddl_list = [s.strip() for s in f.read().split('\n---DDL_SEP---\n') if s.strip()]

con = sqlite3.connect(':memory:')
con.execute('PRAGMA foreign_keys = ON')

for entity in schema['database']['entities']:
    tname = entity['tableName']
    create_sql = entity['createSql'].replace('${'$'}{TABLE_NAME}', tname)
    con.execute(create_sql)
    for idx in entity.get('indices', []):
        idx_sql = idx['createSql'].replace('${'$'}{TABLE_NAME}', tname)
        con.execute(idx_sql)

# Seed live rows across parent/child tables before running migration
con.execute(
    "INSERT INTO ConversationEntity (id, assistant_id, title, nodes, create_at, update_at, folder_id, deleted_at) "
    "VALUES ('c1', 'a1', 'Unfiled 1', '[]', 10, 100, '', NULL), "
    "('c2', 'a1', 'Filed 1', '[]', 20, 200, 'f1', NULL), "
    "('c3', 'a2', 'Other Asst', '[]', 30, 300, '', NULL)"
)
con.execute(
    "INSERT INTO message_node (id, conversation_id, node_index, messages, select_index) "
    "VALUES ('n1', 'c1', 0, '[]', 0), ('n2', 'c1', 1, '[]', 0)"
)
con.execute(
    "INSERT INTO distill_style (id, name, created_at, updated_at) VALUES ('s1', 'Style 1', 10, 10)"
)
con.execute(
    "INSERT INTO distill_job (id, style_id, operation_id, status, created_at, updated_at) "
    "VALUES ('j1', 's1', 'op1', 'RUNNING', 10, 10)"
)

# Run all 23 DDL statements TWICE to prove idempotency under FK ON
for _ in range(2):
    for stmt in ddl_list:
        con.execute(stmt)

fk_errors = con.execute('PRAGMA foreign_key_check').fetchall()
assert not fk_errors, f'FK errors: {fk_errors}'
integrity = con.execute('PRAGMA integrity_check').fetchone()[0]
assert integrity == 'ok', f'Integrity check failed: {integrity}'

# Verify distill_job_preview FK CASCADE delete works cleanly
con.execute(
    "INSERT INTO distill_job_preview (job_id, attempt, restore_generation, process_token, seq, preview_blob_id, usage_json, updated_at) "
    "VALUES ('j1', 1, 'g1', 't1', 5, 'blob1', '{}', 100)"
)
assert con.execute('SELECT COUNT(*) FROM distill_job_preview').fetchone()[0] == 1
con.execute("DELETE FROM distill_job WHERE id = 'j1'")
assert con.execute('SELECT COUNT(*) FROM distill_job_preview').fetchone()[0] == 0

# Verify B-1: unary +folder_id = '' hits idx_chat_assistant_update and NOT idx_chat_folder_update
unfiled_sql = (
    "SELECT id, assistant_id, title, is_pinned, create_at, update_at, folder_id, character_id, revision, generation "
    "FROM conversationentity "
    "WHERE assistant_id = ? AND +folder_id = '' AND deleted_at IS NULL "
    "ORDER BY is_pinned DESC, update_at DESC, id DESC"
)
unfiled_eqp = [row[3] for row in con.execute('EXPLAIN QUERY PLAN ' + unfiled_sql, ('a1',)).fetchall()]
assert any('idx_chat_assistant_update' in line for line in unfiled_eqp), f'Expected idx_chat_assistant_update, got {unfiled_eqp}'
assert not any('idx_chat_folder_update' in line for line in unfiled_eqp), f'Must NOT pick idx_chat_folder_update, got {unfiled_eqp}'
assert not any('TEMP B-TREE' in line for line in unfiled_eqp), f'Unexpected TEMP B-TREE: {unfiled_eqp}'
unfiled_rows = [row[0] for row in con.execute(unfiled_sql, ('a1',)).fetchall()]
assert unfiled_rows == ['c1'], f'Unexpected unfiled rows: {unfiled_rows}'

# Verify folder and home paging plans hit their dedicated update indexes without TEMP B-TREE
folder_eqp = [row[3] for row in con.execute(
    "EXPLAIN QUERY PLAN SELECT id FROM conversationentity WHERE folder_id = ? AND deleted_at IS NULL ORDER BY is_pinned DESC, update_at DESC, id DESC",
    ('f1',),
).fetchall()]
assert any('idx_chat_folder_update' in line for line in folder_eqp), f'Expected idx_chat_folder_update, got {folder_eqp}'
assert not any('TEMP B-TREE' in line for line in folder_eqp), f'Unexpected TEMP B-TREE: {folder_eqp}'

home_eqp = [row[3] for row in con.execute(
    "EXPLAIN QUERY PLAN SELECT id FROM conversationentity WHERE deleted_at IS NULL AND (? = '' OR instr(lower(title), lower(?)) > 0) ORDER BY is_pinned DESC, update_at DESC, id DESC",
    ('', ''),
).fetchall()]
assert any('idx_chat_home_update' in line for line in home_eqp), f'Expected idx_chat_home_update, got {home_eqp}'
assert not any('TEMP B-TREE' in line for line in home_eqp), f'Unexpected TEMP B-TREE: {home_eqp}'

# Verify DB2 Keyset queries seek index_message_node_conversation_id_node_index with zero TEMP B-TREE
for label, sql, params in [
    ('first', 'SELECT mn.rowid, mn.node_index FROM message_node mn WHERE mn.conversation_id = ? ORDER BY mn.node_index, mn.rowid LIMIT ?', ('c1', 64)),
    ('same', 'SELECT mn.rowid, mn.node_index FROM message_node mn WHERE mn.conversation_id = ? AND mn.node_index = ? AND mn.rowid > ? ORDER BY mn.node_index, mn.rowid LIMIT ?', ('c1', 0, 1, 64)),
    ('next', 'SELECT mn.rowid, mn.node_index FROM message_node mn WHERE mn.conversation_id = ? AND mn.node_index > ? ORDER BY mn.node_index, mn.rowid LIMIT ?', ('c1', 0, 64)),
]:
    eqp = [row[3] for row in con.execute('EXPLAIN QUERY PLAN ' + sql, params).fetchall()]
    assert any('index_message_node_conversation_id_node_index' in line for line in eqp), f'{label} missed index: {eqp}'
    assert not any('TEMP B-TREE' in line for line in eqp), f'{label} used TEMP B-TREE: {eqp}'

# Verify style_update receipt pruning SQL protects both raw and prefixed pending_operation_id
con.execute(
    "INSERT INTO distill_operation (operation_id, domain, target_id, status, payload_blob_id, created_at, updated_at) VALUES "
    "('style_update:old_free', 'style_update', 's1', 'APPLIED', 'b1', 100, 100), "
    "('style_update:old_raw_protected', 'style_update', 's1', 'APPLIED', 'b2', 100, 100), "
    "('style_update:old_prefixed_protected', 'style_update', 's1', 'APPLIED', 'b3', 100, 100), "
    "('style_update:fresh', 'style_update', 's1', 'APPLIED', 'b4', 999, 999), "
    "('other:old', 'distill_publish', 's1', 'APPLIED', 'b5', 100, 100)"
)
con.execute(
    "INSERT INTO distill_draft_recovery (style_id, client_key, pending_operation_id, payload_blob_id, updated_at) VALUES "
    "('s1', 'app', 'old_raw_protected', 'd1', 100), "
    "('s1', 'web', 'style_update:old_prefixed_protected', 'd2', 100), "
    "('s1', 'null_op', NULL, 'd3', 100)"
)
prunable = [r[0] for r in con.execute(
    "SELECT operation_id FROM distill_operation "
    "WHERE domain = 'style_update' AND updated_at < 500 AND payload_blob_id != '' "
    "AND operation_id NOT IN (SELECT pending_operation_id FROM distill_draft_recovery WHERE pending_operation_id IS NOT NULL) "
    "AND operation_id NOT IN (SELECT 'style_update:' || pending_operation_id FROM distill_draft_recovery WHERE pending_operation_id IS NOT NULL) "
    "ORDER BY updated_at ASC, rowid ASC LIMIT 32"
).fetchall()]
assert prunable == ['style_update:old_free'], f'Unexpected prunable style_update ops: {prunable}'
print('SQLITE_CONTRACT_OK')
""".trimIndent()

        val proc = ProcessBuilder("python3", "-c", pyScript, schema71.absolutePath, ddlFile.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        val exitCode = proc.waitFor()
        assertEquals("SQLite contract verification failed:\n$output", 0, exitCode)
        assertTrue(output.contains("SQLITE_CONTRACT_OK"))
    }

    @Test
    fun `pruneExpiredStyleUpdateReceipts clears expired payloads in batches protects pending recovery keys and stops on abort`() = runBlocking {
        val now = 100L * StorageMaintenanceCoordinator.DAY_MILLIS
        val cutoff = now - StorageMaintenanceCoordinator.RECEIPT_RETENTION_MILLIS
        val ops = linkedMapOf(
            "style_update:exp-1" to DistillOperationEntity(
                operationId = "style_update:exp-1",
                domain = DISTILL_OP_STYLE_UPDATE,
                targetId = "s1",
                status = DistillOperationStatus.APPLIED.name,
                payloadBlobId = "blob-1",
                createdAt = cutoff - 500,
                updatedAt = cutoff - 500,
            ),
            "style_update:exp-2" to DistillOperationEntity(
                operationId = "style_update:exp-2",
                domain = DISTILL_OP_STYLE_UPDATE,
                targetId = "s1",
                status = DistillOperationStatus.APPLIED.name,
                payloadBlobId = "blob-shared",
                createdAt = cutoff - 400,
                updatedAt = cutoff - 400,
            ),
            "style_update:exp-3" to DistillOperationEntity(
                operationId = "style_update:exp-3",
                domain = DISTILL_OP_STYLE_UPDATE,
                targetId = "s1",
                status = DistillOperationStatus.CONFLICT.name,
                payloadBlobId = "blob-3",
                createdAt = cutoff - 300,
                updatedAt = cutoff - 300,
            ),
            "style_update:protected-raw" to DistillOperationEntity(
                operationId = "style_update:protected-raw",
                domain = DISTILL_OP_STYLE_UPDATE,
                targetId = "s1",
                status = DistillOperationStatus.APPLIED.name,
                payloadBlobId = "blob-protected",
                createdAt = cutoff - 600,
                updatedAt = cutoff - 600,
            ),
            "style_update:fresh" to DistillOperationEntity(
                operationId = "style_update:fresh",
                domain = DISTILL_OP_STYLE_UPDATE,
                targetId = "s1",
                status = DistillOperationStatus.APPLIED.name,
                payloadBlobId = "blob-fresh",
                createdAt = cutoff + 1_000,
                updatedAt = cutoff + 1_000,
            ),
        )
        val pendingRecoveryOpIds = setOf("protected-raw")
        val externalReferencedBlobs = setOf("blob-shared")
        val deletedBlobs = mutableListOf<String>()
        var txCount = 0

        val distillDao = Proxy.newProxyInstance(
            DistillDao::class.java.classLoader,
            arrayOf(DistillDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "listPrunableStyleUpdateOperations" -> {
                    val argCutoff = args!![0] as Long
                    val limit = args[1] as Int
                    ops.values
                        .filter {
                            it.domain == DISTILL_OP_STYLE_UPDATE &&
                                it.updatedAt < argCutoff &&
                                it.payloadBlobId.isNotEmpty() &&
                                it.operationId !in pendingRecoveryOpIds &&
                                it.operationId.removePrefix("$DISTILL_OP_STYLE_UPDATE:") !in pendingRecoveryOpIds
                        }
                        .sortedBy { it.updatedAt }
                        .take(limit)
                }
                "clearOperationPayloadBlob" -> {
                    val opId = args!![0] as String
                    val expectedBlob = args[1] as String
                    val cur = ops[opId]
                    if (cur != null && cur.payloadBlobId == expectedBlob) {
                        ops[opId] = cur.copy(payloadBlobId = "")
                        1
                    } else {
                        0
                    }
                }
                "isBlobReferenced" -> {
                    val blobId = args!![0] as String
                    blobId in externalReferencedBlobs || ops.values.any { it.payloadBlobId == blobId }
                }
                "deleteBlob" -> {
                    deletedBlobs.add(args!![0] as String)
                    Unit
                }
                else -> error("Unexpected DistillDao.${method.name}")
            }
        } as DistillDao

        val db = MinimalDistillDatabase(distillDao, onBeginTx = { txCount++ })
        val cleared = StorageMaintenanceCoordinator.pruneExpiredStyleUpdateReceipts(
            database = db,
            cutoff = cutoff,
            batchSize = 2,
        )

        assertEquals(3, cleared)
        assertEquals(2, txCount)
        assertEquals("", ops.getValue("style_update:exp-1").payloadBlobId)
        assertEquals("", ops.getValue("style_update:exp-2").payloadBlobId)
        assertEquals("", ops.getValue("style_update:exp-3").payloadBlobId)
        assertEquals("blob-protected", ops.getValue("style_update:protected-raw").payloadBlobId)
        assertEquals("blob-fresh", ops.getValue("style_update:fresh").payloadBlobId)
        assertEquals(listOf("blob-1", "blob-3"), deletedBlobs)

        // Verify shouldAbort halts before starting any transaction
        ops["style_update:exp-4"] = DistillOperationEntity(
            operationId = "style_update:exp-4",
            domain = DISTILL_OP_STYLE_UPDATE,
            targetId = "s1",
            status = DistillOperationStatus.APPLIED.name,
            payloadBlobId = "blob-4",
            createdAt = cutoff - 100,
            updatedAt = cutoff - 100,
        )
        val clearedWhenAborted = StorageMaintenanceCoordinator.pruneExpiredStyleUpdateReceipts(
            database = db,
            cutoff = cutoff,
            batchSize = 2,
            shouldAbort = { true },
        )
        assertEquals(0, clearedWhenAborted)
        assertEquals("blob-4", ops.getValue("style_update:exp-4").payloadBlobId)
    }

    private class MinimalDistillDatabase(
        private val distillDao: DistillDao,
        private val onBeginTx: () -> Unit = {},
    ) : AppDatabase() {
        private val executor = Executor { it.run() }
        private var txDepth = 0

        override val transactionExecutor: Executor get() = executor
        @Suppress("OVERRIDE_DEPRECATION")
        override fun beginTransaction() {
            if (txDepth == 0) onBeginTx()
            txDepth++
        }
        @Suppress("OVERRIDE_DEPRECATION")
        override fun setTransactionSuccessful() = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun endTransaction() { txDepth-- }
        override fun inTransaction(): Boolean = txDepth > 0
        override fun clearAllTables() = Unit
        override fun createInvalidationTracker(): InvalidationTracker =
            InvalidationTracker(this, emptyMap(), emptyMap(), "distill_operation")
        override val openHelper: SupportSQLiteOpenHelper get() = error("unused")
        override fun distillDao(): DistillDao = distillDao
        override fun conversationDao() = error("unused")
        override fun memoryDao() = error("unused")
        override fun memoryConsolidationDao() = error("unused")
        override fun genMediaDao() = error("unused")
        override fun messageNodeDao() = error("unused")
        override fun managedFileDao() = error("unused")
        override fun noteDao() = error("unused")
        override fun favoriteDao() = error("unused")
        override fun workspaceDao() = error("unused")
        override fun workspaceDeviceMountDao() = error("unused")
        override fun workspaceRemoteConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO = error("unused")
        override fun workspaceSandboxConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceSandboxConfigDAO = error("unused")
        override fun subagentPresetLibraryDao() = error("unused")
        override fun folderDao() = error("unused")
        override fun operationReceiptDao() = error("unused")
        override fun attachmentRetentionDao() = error("unused")
        override fun translationHistoryDao() = error("unused")
        override fun mediaCreationDao() = error("unused")
        override fun characterDao() = error("unused")
        override fun usageRecordDao() = error("unused")
        override fun lanSyncDao() = error("unused")
        override fun boardDao() = error("unused")
        override fun codexDialogDao(): me.rerere.rikkihub.data.codex.CodexDialogDao = error("unused")
        override fun boardStewardDao() = error("unused")
        override fun workDao() = error("unused")
    }
}
