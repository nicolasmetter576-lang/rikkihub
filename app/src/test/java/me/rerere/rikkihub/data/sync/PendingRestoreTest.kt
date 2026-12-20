package me.rerere.rikkihub.data.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class PendingRestoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun restore() = PendingRestore(
        File(temporary.root, "restore"), database(), File(temporary.root, "files")
    )

    private fun database() = File(temporary.root, "databases/rikka_hub")

    private fun write(file: File, contents: String): File {
        file.parentFile!!.mkdirs()
        file.writeText(contents)
        return file
    }

    private fun stage(restore: PendingRestore): File = restore.createStagingDirectory().also {
        write(File(it, "payload/database/rikka_hub"), "new database")
        write(File(it, "payload/files/upload/photo"), "new photo")
        write(File(it, "settings.json"), "new settings")
        restore.publish(it)
    }

    @Test fun databaseAndFileRestoresInvalidatePinsBeforeInstallAndCannotReuseGenerationAfterRollback() = runBlocking {
        val noBackup = temporary.newFolder("private")
        val restore = PendingRestore(File(noBackup, "backup-restore"), database(), File(temporary.root, "files"))
        assertEquals("", restoreGeneration(noBackup))
        val stage = restore.createStagingDirectory()
        write(File(stage, "payload/files/upload/photo"), "different")
        restore.publish(stage)
        assertTrue(restore.apply {})
        val first = restoreGeneration(noBackup)
        assertTrue(first.isNotEmpty())
        stage(restore)
        assertTrue(runCatching {
            restore.apply { throw IOException("settings rejected") }
        }.exceptionOrNull() is RestoreFailedException)
        assertTrue(first != restoreGeneration(noBackup))
        assertEquals("different", File(temporary.root, "files/upload/photo").readText())
    }

    @Test fun publishingDoesNotTouchLiveFiles() {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        stage(restore())
        assertEquals("old database", database().readText())
        assertEquals("old wal", File(database().path + "-wal").readText())
        assertFalse(File(temporary.root, "files/upload/photo").exists())
    }

    @Test fun installsStandaloneDatabaseAndDoesNotReplayOnLaterLaunches() = runBlocking {
        write(database(), "old database")
        listOf("-wal", "-shm", "-journal").forEach { write(File(database().path + it), "old") }
        stage(restore())
        val restored = restore().apply {
            assertEquals("new settings", it)
            assertEquals("new database", database().readText())
            assertEquals("new photo", File(temporary.root, "files/upload/photo").readText())
            listOf("-wal", "-shm", "-journal").forEach { suffix ->
                assertFalse(File(database().path + suffix).exists())
            }
        }
        assertTrue(restored)
        database().writeText("subsequent user changes")
        assertFalse(restore().apply { error("Settings must not be applied again") })
        assertEquals("subsequent user changes", database().readText())
    }

    @Test fun failedSettingsWriteRestoresOriginalDatabaseAndSidecarsAndCanRetry() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stage(restore())
        try {
            restore().apply { throw IOException("Disk full") }
            error("Expected failure")
        } catch (_: RestoreFailedException) {
            assertEquals("old database", database().readText())
            assertEquals("old wal", File(database().path + "-wal").readText())
            assertEquals("old photo", File(temporary.root, "files/upload/photo").readText())
        }
        stage(restore())
        restore().apply { }
        assertEquals("new database", database().readText())
        assertFalse(File(database().path + "-wal").exists())
    }

    @Test fun upgradeFailureBeforeInstallOrOnJournalRetryKeepsOriginals() = runBlocking {
        for (interrupted in listOf(false, true)) {
            write(database(), "original")
            val sidecar = write(File(database().path + "-wal"), "original wal")
            stage(restore())
            if (interrupted) {
                try {
                    restore().apply { throw SimulatedProcessDeath() }
                } catch (_: SimulatedProcessDeath) {
                    assertEquals("new database", database().readText())
                }
            }
            val error = runCatching {
                restore().apply(prepareDatabase = { restored ->
                    assertEquals(interrupted, restored == database())
                    assertEquals("new database", restored.readText())
                    write(File(restored.path + "-wal"), "partial migration")
                    throw IOException("disk full")
                }) { error("Settings must wait for schema validation") }
            }.exceptionOrNull()
            assertTrue(error is RestoreFailedException && error.cause is IOException)
            assertEquals("original", database().readText())
            assertEquals("original wal", sidecar.readText())
            assertFalse(restore().hasPending())
        }
        stage(restore())
        assertTrue(restore().apply(prepareDatabase = { it.writeText("upgraded") }) {
            assertEquals("upgraded", database().readText())
        })
    }

    @Test fun failedInitialJournalWriteKeepsOriginalDataAndDoesNotBlockLaterLaunches() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        write(File(temporary.root, "files/upload/photo"), "old photo")
        stage(restore())
        // Force a real I/O failure without relying on disk capacity or filesystem permissions.
        assertTrue(File(temporary.root, "restore/pending/journal.json.tmp").mkdir())

        try {
            restore().apply { error("Settings must not be applied without a journal") }
            error("Expected failure")
        } catch (e: RestoreFailedException) {
            assertTrue(e.cause is IOException)
        }

        assertEquals("old database", database().readText())
        assertEquals("old wal", File(database().path + "-wal").readText())
        assertEquals("old photo", File(temporary.root, "files/upload/photo").readText())
        assertFalse(File(temporary.root, "restore/pending").exists())
        val failed = File(temporary.root, "restore").listFiles()!!.single { it.name.startsWith("failed-") }
        assertEquals("new database", File(failed, "payload/database/rikka_hub").readText())
        assertFalse(restore().apply { error("Failed restore must not be replayed") })

        stage(restore())
        assertTrue(restore().apply { })
        assertEquals("new database", database().readText())
    }

    @Test fun aJournalWithoutAnInstalledCopyCannotCommitTheExistingDatabaseAsARestore() = runBlocking {
        write(database(), "live")
        val interrupted = PendingRestore(File(temporary.root, "restore"), database(), File(temporary.root, "files")) {
            throw SimulatedProcessDeath()
        }
        stage(interrupted)
        try {
            interrupted.apply {}
        } catch (_: SimulatedProcessDeath) {
            assertTrue(File(temporary.root, "restore/pending/payload/database/rikka_hub").delete())
        }
        val failed = runCatching {
            restore().apply(prepareDatabase = { error("The live database must not be migrated as a staged archive") }) {
                error("An incomplete archive must not update settings")
            }
        }
        assertTrue(failed.exceptionOrNull() is RestoreFailedException)
        assertEquals("live", database().readText())
        assertFalse(restore().hasPending())
    }

    @Test fun invalidJournalAfterInterruptionRestoresOriginalsAndQuarantines() = runBlocking {
        write(database(), "old database")
        stage(restore())
        try {
            restore().apply { throw SimulatedProcessDeath() }
        } catch (_: SimulatedProcessDeath) {
            // The live database has been replaced, but the original is still needed for recovery.
        }
        val pending = File(temporary.root, "restore/pending")
        File(pending, "journal.json").writeText("invalid journal")

        try {
            restore().apply { error("Settings must not be applied with an invalid journal") }
            error("Expected failure")
        } catch (_: RestoreFailedException) {
            // The corrupt journal is quarantined so startup does not abort on every launch.
        }

        assertFalse(pending.exists())
        val failed = File(temporary.root, "restore").listFiles()!!.single { it.name.startsWith("failed-") }
        assertEquals("invalid journal", File(failed, "journal.json").readText())
        // Stashed originals were put back over the half-installed live files.
        assertEquals("old database", database().readText())
        assertFalse(restore().apply { error("Failed restore must not be replayed") })
    }

    @Test fun restartResumesInstallationInterruptedBeforeCommit() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        stage(restore())
        try {
            // Error bypasses ordinary exception rollback, simulating process loss after file moves.
            restore().apply { throw SimulatedProcessDeath() }
        } catch (_: SimulatedProcessDeath) {
            assertTrue(File(temporary.root, "restore/pending").exists())
        }
        restore().apply { assertEquals("new settings", it) }
        assertEquals("new database", database().readText())
        assertFalse(File(database().path + "-wal").exists())
        assertFalse(File(temporary.root, "restore/pending").exists())
    }

    @Test fun filesOnlyRestoreLeavesDatabaseAndWalUntouched() = runBlocking {
        write(database(), "old database")
        write(File(database().path + "-wal"), "old wal")
        val restore = restore()
        val staging = restore.createStagingDirectory()
        write(File(staging, "payload/files/fonts/custom.ttf"), "font")
        restore.publish(staging)
        restore.apply { error("No settings in backup") }
        assertEquals("old database", database().readText())
        assertEquals("old wal", File(database().path + "-wal").readText())
        assertEquals("font", File(temporary.root, "files/fonts/custom.ttf").readText())
    }

    @Test fun cannotReplaceAlreadyPendingRestore() {
        stage(restore())
        assertThrows(IllegalStateException::class.java) { restore().createStagingDirectory() }
    }

    @Test fun rejectsArchiveTraversalPaths() {
        for (path in listOf("../database", "/absolute", "skills/../../database", "skills/..\\database")) {
            assertThrows(IllegalArgumentException::class.java) {
                PendingRestore.resolveInside(temporary.root, path)
            }
        }
    }

    private class SimulatedProcessDeath : Error()
}
