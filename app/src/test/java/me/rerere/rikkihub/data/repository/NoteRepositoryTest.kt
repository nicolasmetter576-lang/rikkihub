package me.rerere.rikkihub.data.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.rikkihub.data.db.dao.NoteDAO
import me.rerere.rikkihub.data.db.entity.NoteEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NoteRepositoryTest {
    @Test
    fun titleUsesFirstNonBlankLineAndDisplayCountsCodePoints() {
        assertEquals("Title", NoteTitle.extract("# Title\nOther line"))
        assertEquals("Plain text", NoteTitle.extract("Plain text\n# Later title"))
        assertEquals("Fallback", NoteTitle.extract(" \t\n\n# Fallback\r\nDetails"))
        assertEquals("# Heading level two", NoteTitle.extract("# # Heading level two"))
        assertEquals("", NoteTitle.extract(" \n\t"))
        assertEquals("🌙".repeat(40), NoteTitle.display("# " + "🌙".repeat(41)))
        assertEquals("🌙".repeat(41), NoteTitle.extract("# " + "🌙".repeat(41)))
    }

    @Test
    fun attachmentNamesRemovePathCharactersAndAvoidCollisionsAcrossTheBatch() {
        assertEquals(
            listOf("note.md", "A.md", "A (2).md", "A (2) (2).md", "A (3).md", "note (2).md"),
            NoteTitle.attachmentNames(listOf("", "# A/?\u0000", "A", "A (2)", "A", "..")),
        )
    }

    @Test
    fun pasteCountsUtf16UnitsIncludingSeparatorsInSelectionOrder() {
        val text = joinedNoteText(listOf(note("b", "🌙"), note("a", "前文")))
        assertEquals("🌙\n\n---\n\n前文", text)
        assertFalse(noteTextExceedsLimit(text, 11))
        assertTrue(noteTextExceedsLimit(text, 10))
    }

    @Test
    fun debounceCoalescesAndFlushPersistsImmediatelyWithoutOverwritingPinned() = runTest {
        val dao = MemoryNotes()
        val repository = NoteRepository(dao, backgroundScope)
        val note = repository.create()
        repository.save(note.id, "old")
        advanceTimeBy(200)
        repository.save(note.id, "new")
        advanceTimeBy(299)
        runCurrent()
        assertEquals("", dao.getById(note.id)?.content)
        repository.setPinned(note.id, true)
        repository.flush(note.id)
        assertEquals(listOf("new"), dao.writes)
        assertEquals("new", dao.getById(note.id)?.content)
        assertTrue(dao.getById(note.id)!!.pinned)

        val other = repository.create()
        repository.save(note.id, "flush first")
        repository.save(other.id, "flush second")
        repository.flushAll()
        assertEquals("flush first", dao.getById(note.id)?.content)
        assertEquals("flush second", dao.getById(other.id)?.content)
    }

    @Test
    fun inFlightWritesSerializePerNoteAndNeverRecreateDeletedRows() = runTest {
        val dao = MemoryNotes()
        val repository = NoteRepository(dao, backgroundScope)
        val note = repository.create()
        val other = repository.create()
        val releaseOldWrite = CompletableDeferred<Unit>()
        dao.beforeUpdate = { if (it == "first") releaseOldWrite.await() }

        repository.save(note.id, "first")
        advanceTimeBy(300)
        runCurrent()
        assertEquals(listOf("first"), dao.writes)

        repository.save(note.id, "second")
        repository.save(other.id, "independent")
        val flush = async { repository.flush(note.id) }
        advanceTimeBy(300)
        runCurrent()
        assertFalse(flush.isCompleted)
        assertEquals("independent", dao.getById(other.id)?.content)
        assertFalse("second" in dao.writes)

        repository.delete(note.id)
        releaseOldWrite.complete(Unit)
        flush.await()
        assertEquals(listOf("first", "independent", "second"), dao.writes)
        assertNull(dao.getById(note.id))
    }

    @Test
    fun closingEditorFlushesAndRestoresPreviouslyOpenNote() = runTest {
        val dao = MemoryNotes()
        val repository = NoteRepository(dao, backgroundScope)
        val first = repository.create()
        val second = repository.create()
        val page = Any()
        val overlay = Any()
        repository.editorOpened(page, first.id)
        repository.editorOpened(overlay, second.id)
        assertEquals(second.id, repository.currentNoteId.value)
        repository.save(second.id, "overlay draft")
        repository.editorClosed(overlay)
        runCurrent()
        assertEquals("overlay draft", dao.getById(second.id)?.content)
        assertEquals(first.id, repository.currentNoteId.value)
        repository.editorClosed(page)
        assertNull(repository.currentNoteId.value)
    }

    private class MemoryNotes : NoteDAO {
        private val rows = mutableMapOf<String, NoteEntity>()
        val writes = mutableListOf<String>()
        var beforeUpdate: suspend (String) -> Unit = {}

        override fun observeAll() = flowOf(rows.values.toList())
        override suspend fun getById(id: String) = rows[id]
        override suspend fun insert(note: NoteEntity) { check(rows.putIfAbsent(note.id, note) == null) }
        override suspend fun updateContentIfExists(id: String, content: String, updatedAt: Long): Int {
            writes += content
            beforeUpdate(content)
            val note = rows[id] ?: return 0
            rows[id] = note.copy(content = content, updatedAt = updatedAt)
            return 1
        }
        override suspend fun updatePinned(id: String, pinned: Boolean) {
            rows[id]?.let { rows[id] = it.copy(pinned = pinned) }
        }
        override suspend fun deleteById(id: String) { rows.remove(id) }
        override suspend fun countAll() = rows.size
    }

    private fun note(id: String, text: String) = NoteEntity(id, text, createdAt = 0, updatedAt = 0)
}
