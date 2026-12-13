package me.rerere.rikkihub.data.db.dao

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.codex.CodexAccount
import me.rerere.rikkihub.data.codex.CodexAccountRepository
import me.rerere.rikkihub.data.codex.CodexAccountState
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.codex.CodexSessions
import me.rerere.rikkihub.data.codex.CodexTurn
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CodexDialogMigrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "codex-migration-58"
    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java, emptyList(),
        SQLiteConfiguration.openHelperFactory(context),
    )

    @Test fun upgradePreservesOldConversationAndCreatesEmptyPreferences() {
        helper.createDatabase(name, 57).use { db ->
            db.execSQL("INSERT INTO ConversationEntity (id,title,nodes,create_at,update_at) VALUES ('old','existing','[]',1,1)")
        }
        helper.runMigrationsAndValidate(name, 58, true).use { db ->
            db.query("SELECT title FROM ConversationEntity WHERE id='old'").use {
                assertTrue(it.moveToFirst())
                assertEquals("existing", it.getString(0))
            }
            db.query("SELECT * FROM codex_dialog").use { assertEquals(0, it.count) }
        }
    }

    @Test fun approvalSurvivesReopeningButForkOnlyInheritsLongTermSettings() = runBlocking {
        val database = "codex-reopen-test"
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, database)
            .openHelperFactory(SQLiteConfiguration.openHelperFactory(context)).build()
        val run = CodexTurn("run", "temporary", "model", true, false, 24000, awaitingApproval = true)
        val original = CodexDialog("missing", setOf("fast"), "native", turn = run)
        context.deleteDatabase(database)
        try {
            var db = open()
            try {
                val sessions = CodexSessions(db.codexDialogDao())
                sessions.edit("source") { original }
                sessions.inherit("source", "copy")
            } finally { db.close() }
            db = open()
            try {
                val sessions = CodexSessions(db.codexDialogDao())
                assertEquals(run, sessions.get("source").turn)
                val job = kotlinx.coroutines.Job()
                sessions.track(me.rerere.rikkihub.data.codex.CodexTask(
                    "source", me.rerere.rikkihub.data.ai.UsageSource.SUBAGENT, "worker",
                ).apply { this.job = job }, run)
                val worker = sessions.running.value.keys.single()
                sessions.stop("wrong", worker.id)
                assertTrue(job.isActive)
                sessions.stop("source", worker.id)
                assertTrue(job.isCancelled)
                assertTrue(sessions.running.value.isEmpty())
                assertEquals(original.inherited(), sessions.get("copy"))
                val account = CodexAccount("local", name = "offline", chatgptAccountId = "w",
                    accessToken = "mock", refreshToken = "mock", expiresAt = Long.MAX_VALUE)
                val repository = CodexAccountRepository(CodexAccountState(listOf(account)), OkHttpClient(), Json) {}
                sessions.change("source", "rebind", account.key, null, repository)
                assertEquals(account.key, sessions.get("source").account)
                assertEquals(account.key, sessions.get("copy").account)
                assertEquals(run, sessions.get("source").turn)
                assertFalse(db.codexDialogDao().get("source")!!.contains("mock"))
            } finally { db.close() }
        } finally { context.deleteDatabase(database) }
        Unit
    }
}
