package me.rerere.rikkihub.data.db.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Transaction
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.data.db.entity.CharacterEntity
import me.rerere.rikkihub.data.db.entity.CharacterSummaryRow

@Dao
interface CharacterDAO {
    @Query(
        "SELECT id, name, avatar_path AS avatarPath, fav, tags, created_at AS createdAt, updated_at AS updatedAt, revision " +
            "FROM characters ORDER BY name COLLATE NOCASE ASC, id ASC"
    )
    fun observeSummaries(): Flow<List<CharacterSummaryRow>>

    @Query(
        "SELECT id, name, avatar_path AS avatarPath, fav, tags, created_at AS createdAt, updated_at AS updatedAt, revision " +
            "FROM characters ORDER BY name COLLATE NOCASE ASC, id ASC"
    )
    suspend fun summaries(): List<CharacterSummaryRow>

    /** 搜索：[pattern] 是已经转义好的 `%…%`（见 [escapeLike]）。 */
    @Query("SELECT id FROM characters WHERE search_text LIKE :pattern ESCAPE '\\'")
    suspend fun searchIds(pattern: String): List<String>

    data class CardRow(@Embedded val item: CharacterEntity, val jsonBytes: Int)

    @Query("""
        SELECT id, name, avatar_path, source_name, fav, tags, search_text, created_at, updated_at, local_settings, revision,
            length(CAST(card_json AS BLOB)) AS jsonBytes,
            CASE WHEN length(CAST(card_json AS BLOB)) <= :chunkSize THEN card_json ELSE '' END AS card_json
        FROM characters WHERE id IN (:ids)
    """)
    suspend fun cardRows(ids: List<String>, chunkSize: Int): List<CardRow>

    @Query("SELECT substr(CAST(card_json AS BLOB), :offset + 1, :chunkSize) FROM characters WHERE id = :id")
    suspend fun cardChunk(id: String, offset: Int, chunkSize: Int): ByteArray

    suspend fun get(id: String): CharacterEntity? = getMany(listOf(id)).singleOrNull()

    @Transaction
    suspend fun getMany(ids: List<String>): List<CharacterEntity> {
        val chunkSize = 1024 * 1024
        return cardRows(ids, chunkSize).map { (item, length) ->
            if (length <= chunkSize) return@map item
            val bytes = ByteArray(length)
            for (offset in bytes.indices step chunkSize) {
                cardChunk(item.id, offset, chunkSize).copyInto(bytes, offset)
            }
            item.copy(cardJson = bytes.decodeToString())
        }
    }

    @Query("SELECT local_settings FROM characters WHERE id != :excludedId")
    suspend fun getOtherLocalSettings(excludedId: String): List<String>

    @Query("SELECT COUNT(*) FROM characters")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: CharacterEntity)

    @Query("UPDATE characters SET card_json = CAST(:json AS TEXT) WHERE id = :id")
    suspend fun writeCardBytes(id: String, json: ByteArray)

    // Keep TEXT on disk for existing readers. Binding UTF-8 directly avoids another
    // full-size Java string and Room's conversion back to UTF-8 for a large card.
    @Transaction
    suspend fun save(item: CharacterEntity, expectedRevision: Long?, largeJson: ByteArray?): Boolean {
        if (expectedRevision == null) {
            insert(item)
        } else {
            val rows = updateCas(
                id = item.id, expectedRevision = expectedRevision, name = item.name, avatarPath = item.avatarPath,
                cardJson = item.cardJson, sourceName = item.sourceName, fav = item.fav, tags = item.tags,
                searchText = item.searchText, updatedAt = item.updatedAt, localSettings = item.localSettings,
            )
            if (rows == 0) return false
        }
        if (largeJson != null) writeCardBytes(item.id, largeJson)
        return true
    }

    /** 整行 CAS：只在版本号还是 [expectedRevision] 时写，返回受影响行数（0 = 被别处改过或已删除）。 */
    @Query(
        "UPDATE characters SET name=:name, avatar_path=:avatarPath, card_json=:cardJson, source_name=:sourceName, fav=:fav, " +
            "tags=:tags, search_text=:searchText, updated_at=:updatedAt, local_settings=:localSettings, revision=revision+1 " +
            "WHERE id=:id AND revision=:expectedRevision"
    )
    suspend fun updateCas(
        id: String,
        expectedRevision: Long,
        name: String,
        avatarPath: String,
        cardJson: String,
        sourceName: String,
        fav: Boolean,
        tags: String,
        searchText: String,
        updatedAt: Long,
        localSettings: String,
    ): Int

    @Query("DELETE FROM characters WHERE id = :id AND (:expectedRevision IS NULL OR revision = :expectedRevision)")
    suspend fun delete(id: String, expectedRevision: Long? = null): Int

    @Query("SELECT COUNT(*) FROM conversationentity WHERE character_id = :id AND deleted_at IS NULL")
    suspend fun conversationCount(id: String): Int
}

/** 把用户输入变成 LIKE 的字面子串模式（`%`、`_`、转义符本身都转义）。 */
fun escapeLike(raw: String): String =
    "%" + raw.lowercase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
