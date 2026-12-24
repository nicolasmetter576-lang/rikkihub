package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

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
