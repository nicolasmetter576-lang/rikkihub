package me.rerere.rikkihub.data.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.db.dao.NoteDAO
import me.rerere.rikkihub.data.db.entity.NoteEntity
import kotlin.uuid.Uuid

class NoteRepository(private val dao: NoteDAO, private val scope: CoroutineScope) {
    private class Pending(val content: String, val insert: Boolean) {
        var timer: Job? = null
    }

    private val lock = Any()
    private val pending = mutableMapOf<String, Pending>()
    private val writes = mutableMapOf<String, Deferred<Unit>>()
    private val openEditors = linkedMapOf<Any, String?>()
    private val _currentNoteId = MutableStateFlow<String?>(null)
    val currentNoteId = _currentNoteId.asStateFlow()

    fun observeAll() = dao.observeAll()

    suspend fun create(content: String = ""): NoteEntity {
        val now = System.currentTimeMillis()
        val note = NoteEntity(Uuid.random().toString(), content, createdAt = now, updatedAt = now)
        dao.insert(note)
        return note
    }

    suspend fun getById(id: String): NoteEntity? {
        flush(id)
        return dao.getById(id)
    }

    suspend fun setPinned(id: String, pinned: Boolean) = dao.updatePinned(id, pinned)

    suspend fun delete(id: String) {
        synchronized(lock) { pending.remove(id)?.timer?.cancel() }
        dao.deleteById(id)
    }

    fun editorOpened(owner: Any, id: String?) = synchronized(lock) {
        openEditors[owner] = id
        _currentNoteId.value = openEditors.values.lastOrNull()
    }

    fun editorClosed(owner: Any) {
        synchronized(lock) {
            val id = openEditors.remove(owner)
            _currentNoteId.value = openEditors.values.lastOrNull()
            if (id != null) startWrite(id)
        }
    }

    fun save(id: String, content: String, insert: Boolean = false) = synchronized(lock) {
        pending.remove(id)?.timer?.cancel()
        val edit = Pending(content, insert)
        pending[id] = edit
        if (insert) {
            startWrite(id)
            return@synchronized
        }
        edit.timer = scope.launch {
            delay(300)
            synchronized(lock) {
                if (pending[id] === edit) startWrite(id)
            }
        }
    }

    suspend fun flush(noteId: String) {
        synchronized(lock) { startWrite(noteId) }?.await()
    }

    suspend fun flushAll() {
        synchronized(lock) {
            pending.keys.toList().forEach { startWrite(it) }
            writes.values.toList()
        }.awaitAll()
    }

    // Only the delay is cancelled. Once dispatched, writes for this ID finish in submission order.
    private fun startWrite(id: String): Deferred<Unit>? {
        val previous = writes[id]
        val edit = pending.remove(id) ?: return previous
        edit.timer?.cancel()
        val write = scope.async<Unit> {
            previous?.join()
            val now = System.currentTimeMillis()
            if (edit.insert) {
                dao.insert(NoteEntity(id, edit.content, createdAt = now, updatedAt = now))
            } else {
                dao.updateContentIfExists(id, edit.content, now)
            }
        }
        writes[id] = write
        write.invokeOnCompletion {
            synchronized(lock) {
                if (writes[id] === write) writes.remove(id)
            }
        }
        return write
    }
}

internal object NoteTitle {
    fun extract(content: String): String =
        content.lineSequence().firstOrNull { it.isNotBlank() }?.removePrefix("# ")?.trim().orEmpty()

    fun display(content: String): String = display(content as CharSequence)

    fun display(content: CharSequence): String {
        val len = content.length
        var i = 0
        var rowStart = -1
        while (i < len) {
            val lineStart = i
            while (i < len && content[i] != '\n' && content[i] != '\r' && content[i].isWhitespace()) {
                i++
            }
            if (i >= len) return ""
            val ch = content[i]
            if (ch == '\n' || ch == '\r') {
                i += if (ch == '\r' && i + 1 < len && content[i + 1] == '\n') 2 else 1
                continue
            }
            rowStart = lineStart
            break
        }
        if (rowStart < 0) return ""
        val afterPrefix = if (rowStart + 2 <= len && content[rowStart] == '#' && content[rowStart + 1] == ' ') {
            rowStart + 2
        } else {
            rowStart
        }
        var start = afterPrefix
        while (start < len && content[start] != '\n' && content[start] != '\r' && content[start].isWhitespace()) {
            start++
        }
        if (start >= len || content[start] == '\n' || content[start] == '\r') return ""
        var p = start
        var count = 0
        while (p < len && count < 40) {
            val ch = content[p]
            if (ch == '\n' || ch == '\r') break
            p += if (ch.isHighSurrogate() && p + 1 < len && content[p + 1].isLowSurrogate()) 2 else 1
            count++
        }
        var hasMoreNonWs = false
        var q = p
        while (q < len) {
            val ch = content[q]
            if (ch == '\n' || ch == '\r') break
            if (!ch.isWhitespace()) {
                hasMoreNonWs = true
                break
            }
            q++
        }
        var end = p
        if (!hasMoreNonWs) {
            while (end > start && content[end - 1].isWhitespace()) end--
        }
        return content.subSequence(start, end).toString()
    }

    fun attachmentNames(contents: List<String>): List<String> {
        val used = hashSetOf<String>()
        return contents.map { content ->
            val base = extract(content).filterNot { it.isISOControl() || it in "/\\:*?\"<>|" }
                .trim { it.isWhitespace() || it == '.' }.ifBlank { "note" }
            var name = "$base.md"
            var suffix = 2
            while (!used.add(name)) name = "$base (${suffix++}).md"
            name
        }
    }
}

internal fun joinedNoteText(notes: List<NoteEntity>): String = notes.joinToString("\n\n---\n\n") { it.content }

internal fun noteTextExceedsLimit(text: String, threshold: Int): Boolean = text.length > threshold
