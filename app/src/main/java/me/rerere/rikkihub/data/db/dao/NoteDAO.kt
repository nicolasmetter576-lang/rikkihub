package me.rerere.rikkihub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.data.db.entity.NoteEntity

@Dao
interface NoteDAO {
    @Query("SELECT * FROM notes ORDER BY pinned DESC, updated_at DESC")
    fun observeAll(): Flow<List<NoteEntity>>

    @Query("SELECT * FROM notes WHERE id = :id")
    suspend fun getById(id: String): NoteEntity?

    @Insert
    suspend fun insert(note: NoteEntity)

    @Query("UPDATE notes SET content = :content, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateContentIfExists(id: String, content: String, updatedAt: Long): Int

    @Query("UPDATE notes SET content = :content, updated_at = :updatedAt WHERE id = :id AND content = :expected AND (:createdAt IS NULL OR created_at = :createdAt)")
    suspend fun updateUnchanged(id: String, expected: String, content: String, updatedAt: Long, createdAt: Long?): Int

    @Query("UPDATE notes SET pinned = :pinned WHERE id = :id")
    suspend fun updatePinned(id: String, pinned: Boolean)

    @Query("DELETE FROM notes WHERE id = :id AND (:expected IS NULL OR content = :expected) AND (:createdAt IS NULL OR created_at = :createdAt)")
    suspend fun deleteById(id: String, expected: String? = null, createdAt: Long? = null): Int

    @Query("SELECT COUNT(*) FROM notes")
    suspend fun countAll(): Int
}
