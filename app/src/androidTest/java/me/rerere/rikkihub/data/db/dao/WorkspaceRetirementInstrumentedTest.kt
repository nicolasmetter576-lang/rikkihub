package me.rerere.rikkihub.data.db.dao

import android.content.Context
import android.content.ContextWrapper
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.ai.tools.isToolEnabled
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.AppDatabaseFactory
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.sync.BackupManager
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorAutoSavePause
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorDocument
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorDraftStore
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorDraftViewModel
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.core.context.GlobalContext
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class WorkspaceRetirementInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val dbName = "workspace-retirement-60"
    private val directory = Files.createTempDirectory(app.cacheDir.toPath(), "retired-workspaces-").toFile()
    private val context = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
        override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
        override fun getDatabasePath(name: String) = if (File(name).isAbsolute) File(name)
            else File(directory, "databases/$name").also { it.parentFile!!.mkdirs() }
    }

    @get:Rule val helper = MigrationTestHelper(
        instrumentation, AppDatabase::class.java, emptyList(), SQLiteConfiguration.openHelperFactory(app),
    )

    @After fun cleanup() {
        app.deleteDatabase(dbName)
        directory.deleteRecursively()
    }

    private fun oldDatabase(): File {
        helper.createDatabase(dbName, 60).use { db ->
            db.execSQL(
                """
                INSERT INTO workspaces(id,name,root,shell_status,created_at,updated_at,book_mode,harness_minimal,
                    freehand,remote_enabled,tool_enablement,tool_approvals,subagent_presets)
                VALUES
                ('normal','N','n','DISABLED',1,2,0,0,0,0,'{}','{}','[]'),
                ('book','B','b','DISABLED',1,2,1,0,0,0,'{"book_read":true,"workspace_shell":false}','{}','[]'),
                ('pc','P','p','DISABLED',1,2,1,0,0,1,'{}','{}','[]'),
                ('dsh','D','d','DISABLED',1,2,0,1,0,0,
                    '{"str_replace_editor":true,"workspace_write_file":false,"bash":false,"x":[1]}',
                    '{"str_replace_editor":true,"workspace_write_file":false,"bash":false,"workspace_shell":true}',
                    '[{"key":"notes","extra":[1]}]'),
                ('free','F','f','DISABLED',1,2,0,0,1,0,'{"bash":false}','{"bash":true}','[]'),
                ('conflict','C','c','DISABLED',1,2,1,1,1,0,'{}','{}','[]')
                """.trimIndent(),
            )
            db.execSQL(
                "INSERT INTO workspace_device_mounts(id,workspace_id,alias,source_relative_path,created_at,updated_at) " +
                    "VALUES('mount','dsh','source','folder/docs',1,2)",
            )
            db.execSQL(
                "INSERT INTO workspace_remote_configs(workspace_id,host,username,auth_type,remote_path,updated_at) " +
                    "VALUES('pc','offline.invalid','writer','PASSWORD','/remote/novel',2)",
            )
            db.execSQL(
                "INSERT INTO lan_sync_folders(folder_id,workspace_id,label,device_ids,paused,sync_mode,created_at) " +
                    "VALUES('lan','book','local','[\"device\"]',1,'manual',1)",
            )
        }
        return app.getDatabasePath(dbName)
    }

    private suspend fun verifyTwice() {
        repeat(2) {
            val room = AppDatabaseFactory.create(context, initFts = false)
            try {
                val rows = room.workspaceDao().getAll().associateBy { it.id }
                assertEquals(setOf("normal", "book", "pc", "dsh", "free", "conflict"), rows.keys)
                assertEquals(listOf("free"), rows.values.filter { it.mode == WorkspaceMode.FREEHAND }.map { it.id })
                assertTrue(rows.values.all { it.updatedAt == 2L })
                val book = rows.getValue("book")
                assertNull(book.linuxRuntimeId)
                assertEquals("BOOK", book.previousMode)
                assertFalse(book.isToolEnabled("workspace_shell"))
                assertFalse(book.toolEnablement.contains("book_read"))
                val dsh = rows.getValue("dsh")
                assertEquals("d", dsh.root)
                assertEquals("""[{"key":"notes","extra":[1]}]""", dsh.subagentPresets)
                assertTrue(dsh.isToolEnabled("workspace_read_file"))
                assertTrue(dsh.isToolEnabled("workspace_edit_file"))
                assertFalse(dsh.isToolEnabled("workspace_write_file"))
                assertFalse(dsh.isToolEnabled("workspace_shell"))
                assertEquals(true, dsh.toolApprovalOverrides()["workspace_shell"])
                assertEquals(true, dsh.toolApprovalOverrides()["workspace_write_file"])
                assertTrue(dsh.toolEnablement.contains(""""x":[1]"""))
                assertFalse(rows.getValue("free").isToolEnabled("bash"))
                assertEquals(true, rows.getValue("free").toolApprovalOverrides()["bash"])
                assertFalse(rows.getValue("conflict").isToolEnabled("workspace_shell"))
                val db = room.openHelper.writableDatabase
                assertEquals(AppDatabase.VERSION, db.version)
                db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                val checks = listOf(
                    "workspace_device_mounts WHERE workspace_id='dsh' AND id='mount' AND source_relative_path='folder/docs'",
                    "workspace_remote_configs WHERE workspace_id='pc' AND host='offline.invalid' AND remote_path='/remote/novel'",
                    "lan_sync_folders WHERE workspace_id='book' AND paused=1 AND sync_mode='manual' AND device_ids='[\"device\"]'",
                )
                for (query in checks) {
                    db.query("SELECT COUNT(*) FROM $query").use {
                        assertTrue(it.moveToFirst())
                        assertEquals(query, 1, it.getInt(0))
                    }
                }
            } finally {
                room.close()
            }
        }
    }

    @Test fun upgradesExistingDatabaseAndPreservesWorkspaceContents() = runBlocking {
        val roots = listOf("b", "p", "p.remote").map { File(context.filesDir, "workspaces/$it") }
        for (root in roots) {
            for (path in listOf("files/story.md", "files/.book/book.json", "files/.book/branches/old.md", "history/revision", "trash/entry")) {
                File(root, path).apply { parentFile!!.mkdirs(); writeText("${root.name}-$path") }
            }
        }
        fun contents() = roots.flatMap { root -> root.walkTopDown().filter(File::isFile).toList() }
            .associate { it.relativeTo(directory).path to it.readText() }
        File(roots.last(), "tmp/untouched").apply { parentFile!!.mkdirs(); writeText("mirror") }
        val before = contents()
        oldDatabase().copyTo(context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME))
        verifyTwice()
        WorkspaceManager(File(context.filesDir, "workspaces")).cleanupAllTempDirs()
        assertEquals(before, contents())
    }

    @Test fun installsAnAlreadyStagedOldArchiveOnlyAfterMigration() = runBlocking {
        val database = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME)
        val staged = File(context.noBackupFilesDir, "backup-restore/pending/payload/database/${database.name}")
        oldDatabase().copyTo(staged)
        database.writeText("previous install")
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))
        RandomAccessFile(database, "r").use { file ->
            file.seek(60)
            assertEquals("The committed SQLite header must already be upgraded", AppDatabase.VERSION, file.readInt())
        }
        assertFalse(BackupManager.applyPendingRestore(context, JsonInstant))
        verifyTwice()
    }

    @Test fun verifiesRestoredDraftsAndProtectsChangedTargets() = runBlocking {
        oldDatabase().copyTo(context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME))
        val room = AppDatabaseFactory.create(context, initFts = false)
        try {
            val dao = room.workspaceDao()
            val remotes = room.workspaceRemoteConfigDao()
            dao.setBackendKind("normal", me.rerere.workspace.ssh.WorkspaceBackendKind.SSH_DIRECT, 3L)
            remotes.upsert(WorkspaceRemoteConfigEntity(
                workspaceId = "normal", host = "old.invalid", username = "writer", remotePath = "/files", updatedAt = 3L,
            ))
            // Isolated files stand in for the PC, while the editor resolves the actual Room endpoint and revision.
            val manager = WorkspaceManager(File(directory, "workspaces"))
            val backend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), context.cacheDir, null)
            fun repository() = WorkspaceRepository(
                dao, backend, GlobalContext.get().get<SettingsStore>(), remoteConfigDao = remotes,
            )
            val drafts = WorkspaceEditorDraftStore(File(directory, "drafts"))
            val area = WorkspaceStorageArea.FILES
            val cases = listOf("normal" to "plain.md", "pc" to "novel.md", "book" to ".book/branches/branch.md", "book" to "chapter.md")
            for ((id, path) in cases) {
                val workspace = requireNotNull(dao.getById(id))
                val remote = remotes.getByWorkspaceId(id)
                val wasBook = workspace.previousMode == "BOOK"
                val branch = path.startsWith(".book/")
                val file = repository().EditorFile(id, area, path)
                val disk = File(manager.filesDir(workspace.root), path).apply {
                    parentFile!!.mkdirs()
                    writeText("original text")
                }
                val document = WorkspaceEditorDocument(
                    "$id\u0000$area\u0000$path", disk.name, path, true, file::read, file::write,
                    checkRemoteChanged = file::poll, reviewEndpoint = file::reviewEndpoint,
                )
                val (original, current) = file.read(null)
                val root = manager.filesDir(workspace.root + if (wasBook && remote != null) ".remote" else "").canonicalFile
                val location = listOf(
                    "", id, workspace.createdAt, workspace.root, root.path, wasBook, area.name, path,
                    remote?.host, remote?.port, remote?.username, remote?.remotePath, remote?.trustedFingerprint,
                    remote?.updatedAt, remote?.let { "previous-process" },
                ).joinToString("\u0000")
                val fingerprint = listOf(
                    location, File(root, path).canonicalPath, if (branch) "branch-id" else null, if (branch) "chapter-key" else null,
                ).joinToString("\u0000").encodeToByteArray()
                val source = java.security.MessageDigest.getInstance("SHA-256").digest(fingerprint).toHexString() +
                    (if (remote == null) "/${current.substringAfter('/')}" else "") + (if (wasBook) ":old-chapter" else "")
                val token = requireNotNull(drafts.save(
                    document.key, "unsaved text", 2, 7, originalText = original.content, revision = original.revision, source = source,
                ))
                val saved = requireNotNull(drafts.restore(token))
                val vm = WorkspaceEditorDraftViewModel()
                vm.adoptRestoredDraft(saved.text, saved.selStart, saved.selEnd, token, saved.fileKey,
                    saved.originalText, saved.revision, source = saved.source)
                if (remote == null && !branch) {
                    assertEquals(current, vm.reconnect(document, source))
                    assertNull(vm.autoSavePause)
                } else {
                    assertNull(vm.reconnect(document, source))
                    assertEquals(WorkspaceEditorAutoSavePause.UNVERIFIED, vm.autoSavePause)
                }
                assertEquals("unsaved text", vm.textState.text.toString())
                assertEquals(2, vm.textState.selection.start)
                assertEquals(7, vm.textState.selection.end)
                assertEquals(original.content, disk.readText())
                val restarted = repository().EditorFile(id, area, path)
                assertEquals(current, restarted.read(current).second)
                if (remote != null) {
                    remotes.upsert(remote.copy(host = "other.invalid"))
                    assertTrue(runCatching { file.write("stale", original.revision, current, null) }
                        .exceptionOrNull() is WorkspaceRepository.EditorSourceChanged)
                    val endpoint = requireNotNull(file.reviewEndpoint(file.read(null).second))
                    assertTrue(endpoint.contains("other.invalid"))
                }
                disk.writeText("changed after preview")
                assertTrue(runCatching { file.write("stale", original.revision, current, null) }.isFailure)
                assertEquals("changed after preview", disk.readText())
                val (reviewed, confirmed) = file.read(null)
                file.write(saved.text, reviewed.revision, confirmed, null)
                assertEquals(saved.text, disk.readText())
                val missing = WorkspaceEditorDraftViewModel()
                missing.adoptRestoredDraft(saved.text, 2, 7, token, document.key)
                assertNull(missing.reconnect(document, null))
                assertEquals(WorkspaceEditorAutoSavePause.UNVERIFIED, missing.autoSavePause)
                assertEquals(saved.text, missing.textState.text.toString())
            }
        } finally {
            room.close()
        }
    }
}
