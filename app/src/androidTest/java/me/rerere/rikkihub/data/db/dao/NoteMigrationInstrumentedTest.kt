package me.rerere.rikkihub.data.db.dao

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.AppDatabaseFactory
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.db.entity.NoteEntity
import me.rerere.rikkihub.data.repository.NoteRepository
import me.rerere.rikkihub.ui.pages.notes.NoteEditorState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteMigrationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "notes-48-49-migration"

    @get:Rule
    val helper = MigrationTestHelper(
        instrumentation, AppDatabase::class.java, emptyList(),
        SQLiteConfiguration.openHelperFactory(context),
    )

    @After
    fun deleteDatabase() {
        context.deleteDatabase(name)
    }

    @Test
    fun overlayAndTabletCannotSilentlyOverwriteOrDeleteEachOthersChanges() = runBlocking {
        val db = AppDatabaseFactory.create(context, name)
        try {
            val repository = NoteRepository(db.noteDao(), this)
            val source = repository.create("A")
            val tablet = NoteEditorState(repository, source)
            val overlay = NoteEditorState(repository, source)
            tablet.textState.setTextAndPlaceCursorAtEnd("B")
            assertTrue(tablet.finish())
            overlay.textState.setTextAndPlaceCursorAtEnd("C")
            assertFalse(overlay.finish())
            assertFalse(overlay.delete())
            assertTrue(overlay.saveCopy())
            val contents = db.noteDao().observeAll().first().map { it.content }
            assertEquals(setOf("B", "C"), contents.toSet())
            assertEquals(2, contents.size)
            assertTrue(tablet.delete())
            assertNull(repository.getById(source.id))
            assertEquals("C", db.noteDao().observeAll().first().single().content)
        } finally {
            db.close()
        }
    }

    @Test
    fun migratesExistingDataAndSupportsOrderedNoteCrud() = runBlocking {
        helper.createDatabase(name, 48).use { db ->
            db.execSQL("INSERT INTO subagent_preset_library (id, revision) VALUES (1, 7)")
        }
        helper.runMigrationsAndValidate(name, 49, true).use { db ->
            db.query("SELECT revision FROM subagent_preset_library WHERE id = 1").use {
                assertTrue(it.moveToFirst())
                assertEquals(7, it.getInt(0))
            }
            db.execSQL("INSERT INTO notes (id, content, created_at, updated_at) VALUES ('older', '# One', 10, 10)")
        }
        val db = AppDatabaseFactory.create(context, name)
        try {
            val notes = db.noteDao()
            assertFalse(notes.getById("older")!!.pinned)
            notes.insert(NoteEntity("newer", "# Two", createdAt = 20, updatedAt = 20))
            assertEquals(listOf("newer", "older"), notes.observeAll().first().map { it.id })
            notes.updatePinned("older", true)
            assertEquals(1, notes.updateContentIfExists("older", "Edited", 15))
            assertEquals(listOf("older", "newer"), notes.observeAll().first().map { it.id })
            assertEquals(NoteEntity("older", "Edited", pinned = true, createdAt = 10, updatedAt = 15), notes.getById("older"))
            notes.deleteById("older")
            assertEquals(0, notes.updateContentIfExists("older", "Stale draft", 30))
            assertNull(notes.getById("older"))
            assertEquals(1, notes.countAll())
        } finally {
            db.close()
        }
    }
}
