package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

class DesktopDatabaseAndIdentityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun resolveDataDirFollowsPriority() {
        val cli = resolveDesktopDataDir(
            cliDataDir = "/tmp/custom-cli-dir",
            env = mapOf("RIKKIHUB_DATA_DIR" to "/tmp/env-dir", "XDG_DATA_HOME" to "/tmp/xdg"),
            userHome = "/home/tester",
        )
        assertEquals(Path.of("/tmp/custom-cli-dir"), cli)

        val envDir = resolveDesktopDataDir(
            cliDataDir = null,
            env = mapOf("RIKKIHUB_DATA_DIR" to "/tmp/env-dir", "XDG_DATA_HOME" to "/tmp/xdg"),
            userHome = "/home/tester",
        )
        assertEquals(Path.of("/tmp/env-dir"), envDir)

        val xdgDir = resolveDesktopDataDir(
            cliDataDir = "  ",
            env = mapOf("XDG_DATA_HOME" to "/tmp/xdg"),
            userHome = "/home/tester",
        )
        assertEquals(Path.of("/tmp/xdg/rikkihub"), xdgDir)

        val homeDir = resolveDesktopDataDir(
            cliDataDir = null,
            env = emptyMap(),
            userHome = "/home/tester",
        )
        assertEquals(Path.of("/home/tester/.local/share/rikkihub"), homeDir)
    }

    @Test
    fun walPragmasCheckpointAndReopenPersistence() = runBlocking {
        val dataDir = tempFolder.newFolder("db-wal").toPath()
        val db = DesktopDatabase(dataDir)
        assertFalse(db.simpleEnabled)
        assertEquals(DesktopDatabase.TOKENIZER_TRIGRAM, db.ftsTokenizer)

        // Verify PRAGMAs on an independently opened connection
        db.openConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("PRAGMA journal_mode").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("wal", rs.getString(1).lowercase())
                }
                stmt.executeQuery("PRAGMA foreign_keys").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                }
                stmt.executeQuery("PRAGMA busy_timeout").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(5000, rs.getInt(1))
                }
                stmt.executeQuery("PRAGMA synchronous").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1)) // NORMAL = 1
                }
            }
        }

        // Write a row via transaction and checkpoint + close
        db.writeTransaction { conn ->
            conn.prepareStatement(
                "INSERT INTO desktop_settings(key, value_json, updated_at) VALUES (?, ?, ?)",
            ).use { ps ->
                ps.setString(1, "probe")
                ps.setString(2, "{\"ok\":true}")
                ps.setLong(3, 12345L)
                ps.executeUpdate()
            }
        }
        db.walCheckpointAndClose()

        val walPath = dataDir.resolve("desktop.db-wal")
        assertTrue(
            "WAL file should be removed or truncated to 0 bytes after walCheckpointAndClose",
            !Files.exists(walPath) || Files.size(walPath) == 0L,
        )

        // Reopen and verify persistence
        val reopened = DesktopDatabase(dataDir)
        try {
            val persisted = reopened.read { conn ->
                conn.prepareStatement("SELECT value_json FROM desktop_settings WHERE key = ?").use { ps ->
                    ps.setString(1, "probe")
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                }
            }
            assertEquals("{\"ok\":true}", persisted)
        } finally {
            reopened.walCheckpointAndClose()
        }
    }

    @Test
    fun invalidSimpleExtensionGracefullyFallsBackToTrigram() = runBlocking {
        val dataDir = tempFolder.newFolder("db-bad-simple").toPath()
        val fakeLib = dataDir.resolve("libsimple.so")
        val fakeDict = dataDir.resolve("simple_dict")
        Files.writeString(fakeLib, "not a real shared object")
        Files.createDirectories(fakeDict)

        val db = DesktopDatabase(
            dataDir = dataDir,
            simpleExtensionOverride = SimpleExtensionPaths(fakeLib, fakeDict),
        )
        try {
            assertFalse(db.simpleEnabled)
            assertEquals(DesktopDatabase.TOKENIZER_TRIGRAM, db.ftsTokenizer)
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun identityStoreCreates0600PrivateKeyAndNeverLeaksToDatabase() = runBlocking {
        val dataDir = tempFolder.newFolder("identity-test").toPath()
        val store1 = DesktopIdentityStore(dataDir)
        val id1 = store1.loadOrCreate()
        val deviceId1 = store1.deviceId

        assertEquals(id1.deviceId.toString(), deviceId1)
        assertTrue(deviceId1.contains('-'))
        assertTrue(Files.isRegularFile(store1.privateKeyPath))
        assertTrue(Files.isRegularFile(store1.certificatePath))

        val perms = Files.getPosixFilePermissions(store1.privateKeyPath)
        assertEquals(PosixFilePermissions.fromString("rw-------"), perms)

        // Re-load from disk returns identical identity and deviceId
        val store2 = DesktopIdentityStore(dataDir)
        val id2 = store2.loadOrCreate()
        assertEquals(deviceId1, store2.deviceId)
        assertTrue(id1.privateKeyPkcs8().contentEquals(id2.privateKeyPkcs8()))

        // Use with DB + conversation store and verify raw private key bytes never enter SQLite
        val db = DesktopDatabase(dataDir)
        try {
            val fts = DesktopFtsIndex(db)
            val convStore = DesktopConversationStore(db, store2, fts)
            convStore.createConversation(assistantId = DEFAULT_DESKTOP_ASSISTANT_ID, title = "identity check")
        } finally {
            db.walCheckpointAndClose()
        }

        val dbBytes = Files.readAllBytes(dataDir.resolve("desktop.db"))
        val pkcs8 = id1.privateKeyPkcs8()
        assertFalse(
            "Private key bytes must never appear inside desktop.db",
            containsSubarray(dbBytes, pkcs8),
        )
    }

    @Test
    fun readPoolSupportsFourConcurrentReadersEnforcesReadOnlyAndDeferredSnapshots() = runBlocking {
        val dataDir = tempFolder.newFolder("db-1w4r").toPath()
        val db = DesktopDatabase(dataDir)
        try {
            db.writeTransaction { conn ->
                conn.prepareStatement(
                    "INSERT INTO desktop_settings(key, value_json, updated_at) VALUES (?, ?, ?)",
                ).use { ps ->
                    ps.setString(1, "snap")
                    ps.setString(2, "v1")
                    ps.setLong(3, 1L)
                    ps.executeUpdate()
                }
            }

            // 1. All 4 readers run concurrently on distinct connections with query_only=ON and autoCommit=false
            val allEntered = CountDownLatch(DesktopDatabase.READ_POOL_SIZE)
            val releaseReaders = CountDownLatch(1)
            val readerJobs = (1..DesktopDatabase.READ_POOL_SIZE).map { idx ->
                async(Dispatchers.IO) {
                    db.read { conn ->
                        assertFalse("Reader must run inside deferred read tx (autoCommit=false)", conn.autoCommit)
                        conn.createStatement().use { stmt ->
                            stmt.executeQuery("PRAGMA query_only").use { rs ->
                                assertTrue(rs.next())
                                assertEquals(1, rs.getInt(1))
                            }
                            stmt.executeQuery("PRAGMA journal_mode").use { rs ->
                                assertTrue(rs.next())
                                assertEquals("wal", rs.getString(1).lowercase())
                            }
                        }

                        // Attempt write on reader connection must fail with SQLITE_READONLY
                        var writeRejected = false
                        try {
                            conn.prepareStatement(
                                "INSERT INTO desktop_settings(key, value_json, updated_at) VALUES (?, ?, ?)",
                            ).use { ps ->
                                ps.setString(1, "forbidden-$idx")
                                ps.setString(2, "nope")
                                ps.setLong(3, 2L)
                                ps.executeUpdate()
                            }
                        } catch (e: SQLException) {
                            writeRejected = true
                        }
                        assertTrue("Reader connection must reject writes (PRAGMA query_only=ON)", writeRejected)

                        allEntered.countDown()
                        assertTrue("All 4 readers should enter concurrently", releaseReaders.await(5, TimeUnit.SECONDS))
                        System.identityHashCode(conn)
                    }
                }
            }

            assertTrue("Expected 4 concurrent active readers", allEntered.await(5, TimeUnit.SECONDS))
            assertEquals(DesktopDatabase.READ_POOL_SIZE, db.activeReaderCountForTest())
            releaseReaders.countDown()

            val distinctConnections = readerJobs.awaitAll().toSet()
            assertEquals(DesktopDatabase.READ_POOL_SIZE, distinctConnections.size)
            assertEquals(0, db.activeReaderCountForTest())
            assertEquals(DesktopDatabase.READ_POOL_SIZE, db.idleReaderCountForTest())

            // 2. Deferred read transaction preserves snapshot consistency while writer commits concurrently
            val firstReadDone = CountDownLatch(1)
            val writerCommitted = CountDownLatch(1)
            val snapshotReader = async(Dispatchers.IO) {
                db.read { conn ->
                    val before = conn.prepareStatement("SELECT value_json FROM desktop_settings WHERE key = 'snap'").use { ps ->
                        ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
                    }
                    firstReadDone.countDown()
                    assertTrue(writerCommitted.await(5, TimeUnit.SECONDS))
                    val after = conn.prepareStatement("SELECT value_json FROM desktop_settings WHERE key = 'snap'").use { ps ->
                        ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
                    }
                    before to after
                }
            }

            assertTrue(firstReadDone.await(5, TimeUnit.SECONDS))
            db.writeTransaction { conn ->
                conn.prepareStatement("UPDATE desktop_settings SET value_json = 'v2' WHERE key = 'snap'").use { ps ->
                    ps.executeUpdate()
                }
            }
            writerCommitted.countDown()

            val (before, after) = snapshotReader.await()
            assertEquals("v1", before)
            assertEquals("Same deferred read tx must keep consistent snapshot", "v1", after)

            val fresh = db.read { conn ->
                conn.prepareStatement("SELECT value_json FROM desktop_settings WHERE key = 'snap'").use { ps ->
                    ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
                }
            }
            assertEquals("v2", fresh)
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun walCheckpointAndCloseCancelsSlowInFlightReaderWithinBoundedTimeout() = runBlocking {
        val dataDir = tempFolder.newFolder("db-cancel-close").toPath()
        val db = DesktopDatabase(dataDir, readerDrainTimeoutMs = 400L)
        val queryStarted = CountDownLatch(1)
        val slowReader = async(Dispatchers.IO) {
            runCatching {
                db.read { conn ->
                    conn.createStatement().use { stmt ->
                        queryStarted.countDown()
                        stmt.executeQuery(
                            "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM cnt WHERE x < 50000000) SELECT sum(x) FROM cnt",
                        ).use { rs ->
                            if (rs.next()) rs.getLong(1) else 0L
                        }
                    }
                }
            }
        }

        assertTrue(queryStarted.await(5, TimeUnit.SECONDS))
        delay(50L)

        val startNanos = System.nanoTime()
        db.walCheckpointAndClose()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertTrue(
            "walCheckpointAndClose must finish within bounded timeout (took ${elapsedMs}ms)",
            elapsedMs < 3_000L,
        )

        val readerOutcome = slowReader.await()
        assertTrue(
            "Slow reader should have been interrupted or failed when cancelled/closed",
            readerOutcome.isFailure,
        )

        // Calling walCheckpointAndClose a second time must be a safe no-op
        db.walCheckpointAndClose()
    }

    @Test
    fun openingExistingSimpleFtsDatabaseWithoutLibSimpleFailsClosedBeforeDropTable() = runBlocking {
        // Case A: fts_meta records tokenizer='simple' with existing message_fts table
        val dirA = tempFolder.newFolder("db-simple-meta").toPath()
        val initDb = DesktopDatabase(dirA)
        try {
            val idStore = DesktopIdentityStore(dirA)
            val fts = DesktopFtsIndex(initDb)
            val store = DesktopConversationStore(initDb, idStore, fts)
            store.createConversation(assistantId = DEFAULT_DESKTOP_ASSISTANT_ID, title = "preserve me")
            initDb.writeTransaction { conn ->
                initDb.writeFtsMeta(conn, DesktopDatabase.META_KEY_TOKENIZER, DesktopDatabase.TOKENIZER_SIMPLE)
            }
        } finally {
            initDb.walCheckpointAndClose()
        }

        try {
            DesktopDatabase(dirA)
            fail("Expected MissingSimpleTokenizerException when simple tokenizer is unavailable")
        } catch (expected: MissingSimpleTokenizerException) {
            assertTrue(expected.message.orEmpty().contains("simple"))
        }

        // Verify fail-closed happened BEFORE DROP TABLE: message_fts & conversations remain intact
        DriverManager.getConnection("jdbc:sqlite:${dirA.resolve(DesktopDatabase.DEFAULT_DB_FILE_NAME)}").use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'message_fts'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                }
                stmt.executeQuery("SELECT count(*) FROM conversations").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                }
            }
        }

        // Case B: sqlite_master DDL mentions tokenize = 'simple' even if fts_meta has no tokenizer entry
        val dirB = tempFolder.newFolder("db-simple-ddl").toPath()
        val dbPathB = dirB.resolve(DesktopDatabase.DEFAULT_DB_FILE_NAME)
        DriverManager.getConnection("jdbc:sqlite:$dbPathB").use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA journal_mode = WAL")
                stmt.execute("CREATE TABLE message_fts(x TEXT DEFAULT 'tokenize = simple')")
            }
        }

        try {
            DesktopDatabase(dirB)
            fail("Expected MissingSimpleTokenizerException when sqlite_master.sql matches tokenize = simple")
        } catch (expected: MissingSimpleTokenizerException) {
            assertTrue(expected.message.orEmpty().contains("simple"))
        }

        DriverManager.getConnection("jdbc:sqlite:$dbPathB").use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'message_fts'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt(1))
                }
            }
        }
    }

    @Test
    fun upgradingV1FtsSchemaAddsNodeIdColumnAndMarksNeedsRebuild() = runBlocking {
        val dataDir = tempFolder.newFolder("db-fts-v1-upgrade").toPath()
        val db1 = DesktopDatabase(dataDir)
        try {
            val idStore = DesktopIdentityStore(dataDir)
            val fts = DesktopFtsIndex(db1)
            val store = DesktopConversationStore(db1, idStore, fts)
            store.appendUserMessage(
                Uuid.random(),
                DEFAULT_DESKTOP_ASSISTANT_ID,
                me.rerere.ai.ui.UIMessage.user("旧版本 FTS 索引升级验证"),
            )

            // Downgrade message_fts_rowid to v1 schema (no node_id column) and schema_version='1'
            db1.writeTransaction { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("DROP TABLE message_fts_rowid")
                    stmt.execute(
                        "CREATE TABLE message_fts_rowid(fts_rowid INTEGER PRIMARY KEY, conversation_id TEXT NOT NULL)",
                    )
                }
                db1.writeFtsMeta(conn, DesktopDatabase.META_KEY_SCHEMA_VERSION, "1")
                db1.writeFtsMeta(conn, DesktopDatabase.META_KEY_NEEDS_REBUILD, "0")
            }
        } finally {
            db1.walCheckpointAndClose()
        }

        val db2 = DesktopDatabase(dataDir)
        try {
            val (version, needsRebuild, cols, hasIndex) = db2.read { conn ->
                val v = db2.readFtsMeta(conn, DesktopDatabase.META_KEY_SCHEMA_VERSION)
                val nr = db2.readFtsMeta(conn, DesktopDatabase.META_KEY_NEEDS_REBUILD)
                val c = buildSet {
                    conn.createStatement().use { stmt ->
                        stmt.executeQuery("PRAGMA table_info(message_fts_rowid)").use { rs ->
                            while (rs.next()) add(rs.getString(2))
                        }
                    }
                }
                val idx = conn.createStatement().use { stmt ->
                    stmt.executeQuery(
                        "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = 'idx_message_fts_rowid_conv_node'",
                    ).use { it.next() }
                }
                Quad(v, nr, c, idx)
            }
            assertEquals("2", version)
            assertEquals("1", needsRebuild)
            assertTrue(cols.containsAll(setOf("fts_rowid", "conversation_id", "node_id")))
            assertTrue(hasIndex)

            val fts2 = DesktopFtsIndex(db2)
            assertEquals(1, fts2.search("升级验证").size)
        } finally {
            db2.walCheckpointAndClose()
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }
}
