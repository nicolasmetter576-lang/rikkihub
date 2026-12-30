package me.rerere.rikkihub.data.db.dao

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.AppDatabaseFactory
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteSecretStore
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshSecret
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Verifies DB49 -> DB50 AutoMigration (`workspaces.remote_enabled` + `workspace_remote_configs`
 * with `ON DELETE CASCADE`) and real `AndroidKeyStore` AES-256-GCM secret round-trip.
 */
@RunWith(AndroidJUnit4::class)
class WorkspaceRemoteMigrationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val dbName = "workspace-remote-49-50-migration-test"
    private val testSecretId = "instrumented-remote-secret-test"

    @get:Rule
    val helper = MigrationTestHelper(
        instrumentation,
        AppDatabase::class.java,
        emptyList(),
        SQLiteConfiguration.openHelperFactory(context),
    )

    @After
    fun cleanup() {
        context.deleteDatabase(dbName)
        WorkspaceRemoteSecretStore(context).deleteSecret(testSecretId)
    }

    @Test
    fun migrates49To50AndEnforcesCascadeDelete() = runBlocking {
        helper.createDatabase(dbName, 49).use { db ->
            val values = ContentValues().apply {
                put("id", "ws-local")
                put("name", "LocalBook")
                put("root", "ws-local")
                put("shell_status", "DISABLED")
                put("created_at", 100L)
                put("updated_at", 100L)
                put("book_mode", 1)
                put("book_prompt_language", "zh")
            }
            db.insert("workspaces", SQLiteDatabase.CONFLICT_ABORT, values)
        }

        helper.runMigrationsAndValidate(dbName, 50, true).use { db ->
            db.query("SELECT id, book_mode, remote_enabled FROM workspaces WHERE id = 'ws-local'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("ws-local", cursor.getString(0))
                assertEquals(1, cursor.getInt(1))
                assertEquals(0, cursor.getInt(2))
            }
        }

        val appDb = AppDatabaseFactory.create(context, dbName)
        try {
            val wsDao = appDb.workspaceDao()
            val remoteDao = appDb.workspaceRemoteConfigDao()

            val migrated = wsDao.getById("ws-local")
            assertNotNull(migrated)
            assertFalse(migrated!!.remoteEnabled)
            assertEquals("BOOK", migrated.previousMode)
            assertEquals("normal", migrated.mode.id)
            assertNull(migrated.linuxRuntimeId)

            remoteDao.upsert(
                WorkspaceRemoteConfigEntity(
                    workspaceId = "ws-local",
                    host = "192.168.1.42",
                    port = 2222,
                    username = "writer",
                    authType = SshAuthType.PASSWORD.name,
                    remotePath = "/home/writer/novel",
                    trustedFingerprint = "SHA256:initialFp",
                    trustedKeyType = "ssh-ed25519",
                    updatedAt = 200L,
                ),
            )
            wsDao.setBackendKind("ws-local", me.rerere.workspace.ssh.WorkspaceBackendKind.SSH_DIRECT, 200L)

            val savedConfig = remoteDao.getByWorkspaceId("ws-local")
            assertNotNull(savedConfig)
            assertEquals("192.168.1.42", savedConfig!!.host)
            assertEquals(2222, savedConfig.port)
            assertEquals("SHA256:initialFp", savedConfig.trustedFingerprint)
            assertTrue(wsDao.getById("ws-local")!!.remoteEnabled)

            assertEquals(
                1,
                remoteDao.updateTrustedHostKey("ws-local", "SHA256:updatedFp", "rsa-sha2-512", 300L),
            )
            val updatedConfig = remoteDao.getByWorkspaceId("ws-local")!!
            assertEquals("SHA256:updatedFp", updatedConfig.trustedFingerprint)
            assertEquals("rsa-sha2-512", updatedConfig.trustedKeyType)

            // Deleting parent workspace must cascade-delete its remote config row.
            assertEquals(1, wsDao.deleteById("ws-local"))
            assertNull(remoteDao.getByWorkspaceId("ws-local"))
        } finally {
            appDb.close()
        }
    }

    @Test
    fun androidKeyStoreEncryptsAndDeletesRemoteSecrets() {
        val store = WorkspaceRemoteSecretStore(context)
        store.deleteSecret(testSecretId)
        assertFalse(store.hasSecret(testSecretId))
        assertNull(store.loadSecret(testSecretId))

        val secretPassword = "HardwareBacked-Secret-Pass-9876!"
        store.saveSecret(testSecretId, SshSecret.Password(secretPassword))
        assertTrue(store.hasSecret(testSecretId))

        val encFile = File(File(context.noBackupFilesDir, "workspace_remote_secrets"), "$testSecretId.enc")
        assertTrue("Encrypted file should live under noBackupFilesDir", encFile.isFile)
        val rawOnDisk = encFile.readBytes().decodeToString()
        assertFalse("Plaintext password must never appear on disk", rawOnDisk.contains(secretPassword))

        val loadedPassword = store.loadSecret(testSecretId)
        assertEquals(SshSecret.Password(secretPassword), loadedPassword)

        val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nFAKEKEYDATA12345\n-----END OPENSSH PRIVATE KEY-----"
        val passphrase = "key-passphrase-xyz"
        store.saveSecret(testSecretId, SshSecret.PrivateKey(pem, passphrase))
        val rawKeyOnDisk = encFile.readBytes().decodeToString()
        assertFalse("Plaintext PEM must never appear on disk", rawKeyOnDisk.contains("FAKEKEYDATA12345"))
        assertFalse("Plaintext passphrase must never appear on disk", rawKeyOnDisk.contains(passphrase))

        val loadedKey = store.loadSecret(testSecretId)
        assertEquals(SshSecret.PrivateKey(pem, passphrase), loadedKey)

        assertTrue(store.deleteSecret(testSecretId))
        assertFalse(store.hasSecret(testSecretId))
        assertNull(store.loadSecret(testSecretId))
        assertFalse(encFile.exists())
    }
}
