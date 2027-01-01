package me.rerere.rikkihub.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.data.db.entity.ConversationEntity
import me.rerere.rikkihub.data.repository.LightConversationEntity

private const val LIGHT_CONVERSATION_COLUMNS =
    "id, assistant_id as assistantId, title, is_pinned as isPinned, " +
        "create_at as createAt, update_at as updateAt, folder_id as folderId, character_id as characterId, " +
        "revision, generation"

@Dao
interface ConversationDAO {
    @Query("SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity WHERE assistant_id = :assistantId AND deleted_at IS NULL ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfAssistant(assistantId: String): Flow<List<LightConversationEntity>>

    @Query(
        "SELECT id FROM conversationentity " +
            "WHERE assistant_id = :assistantId AND deleted_at IS NULL " +
            "ORDER BY is_pinned DESC, update_at DESC LIMIT 1"
    )
    suspend fun getFirstConversationIdOfAssistant(assistantId: String): String?

    @Query(
        "SELECT id, update_at AS updateAt, folder_id AS folderId " +
            "FROM conversationentity WHERE assistant_id = :assistantId AND deleted_at IS NULL " +
            "ORDER BY is_pinned DESC, update_at DESC"
    )
    fun observeConversationInvalidationRows(assistantId: String): Flow<List<ConversationInvalidationRow>>

    @Query(
        "SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity " +
            "WHERE assistant_id = :assistantId AND deleted_at IS NULL " +
            "ORDER BY is_pinned DESC, update_at DESC, id DESC"
    )
    fun getConversationsOfAssistantPagingByUpdate(assistantId: String): PagingSource<Int, LightConversationEntity>

    @Query(
        "SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity " +
            "WHERE assistant_id = :assistantId AND deleted_at IS NULL " +
            "ORDER BY is_pinned DESC, create_at DESC, id DESC"
    )
    fun getConversationsOfAssistantPagingByCreate(assistantId: String): PagingSource<Int, LightConversationEntity>

    fun getConversationsOfAssistantPaging(
        assistantId: String,
        sortByCreateTime: Boolean = false,
    ): PagingSource<Int, LightConversationEntity> =
        if (sortByCreateTime) getConversationsOfAssistantPagingByCreate(assistantId)
        else getConversationsOfAssistantPagingByUpdate(assistantId)

    // Unary `+folder_id = ''` disqualifies `idx_chat_folder_update` so SQLite consistently selects
    // `idx_chat_assistant_update` and filters unfiled rows residually (R-Beta B-1).
    @Query(
        "SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity " +
            "WHERE assistant_id = :assistantId AND +folder_id = '' AND deleted_at IS NULL " +
            "ORDER BY is_pinned DESC, update_at DESC, id DESC"
    )
    fun getUnfiledConversationsOfAssistantPagingByUpdate(assistantId: String): PagingSource<Int, LightConversationEntity>

    @Query(
        "SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity " +
            "WHERE assistant_id = :assistantId AND +folder_id = '' AND deleted_at IS NULL " +
            "ORDER BY is_pinned DESC, create_at DESC, id DESC"
    )
    fun getUnfiledConversationsOfAssistantPagingByCreate(assistantId: String): PagingSource<Int, LightConversationEntity>

    fun getUnfiledConversationsOfAssistantPaging(
        assistantId: String,
        sortByCreateTime: Boolean,
    ): PagingSource<Int, LightConversationEntity> =
        if (sortByCreateTime) getUnfiledConversationsOfAssistantPagingByCreate(assistantId)
        else getUnfiledConversationsOfAssistantPagingByUpdate(assistantId)

    @Query(
        "SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity " +
            "WHERE folder_id = :folderId AND deleted_at IS NULL " +
            "ORDER BY is_pinned DESC, update_at DESC, id DESC"
    )
    fun getConversationsOfFolderPagingByUpdate(folderId: String): PagingSource<Int, LightConversationEntity>

    @Query(
        "SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity " +
            "WHERE folder_id = :folderId AND deleted_at IS NULL " +
            "ORDER BY is_pinned DESC, create_at DESC, id DESC"
    )
    fun getConversationsOfFolderPagingByCreate(folderId: String): PagingSource<Int, LightConversationEntity>

    fun getConversationsOfFolderPaging(
        folderId: String,
        sortByCreateTime: Boolean,
    ): PagingSource<Int, LightConversationEntity> =
        if (sortByCreateTime) getConversationsOfFolderPagingByCreate(folderId)
        else getConversationsOfFolderPagingByUpdate(folderId)

    @Query("SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity WHERE assistant_id = :assistantId AND deleted_at IS NULL ORDER BY is_pinned DESC, update_at DESC LIMIT :limit")
    suspend fun getRecentConversationsOfAssistant(assistantId: String, limit: Int): List<LightConversationEntity>

    @Query("SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity WHERE assistant_id = :assistantId AND title LIKE '%' || :searchText || '%' AND deleted_at IS NULL ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsOfAssistantPaging(assistantId: String, searchText: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity WHERE deleted_at IS NULL " +
        "AND instr(lower(title),lower(:text)) > 0 ORDER BY update_at DESC LIMIT :limit")
    suspend fun workTitles(text: String, limit: Int): List<LightConversationEntity>

    @Query(
        "SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity " +
            "WHERE deleted_at IS NULL AND (:text = '' OR instr(lower(title), lower(:text)) > 0) " +
            "ORDER BY is_pinned DESC, update_at DESC, id DESC"
    )
    fun homePagingByUpdate(text: String): PagingSource<Int, LightConversationEntity>

    @Query(
        "SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity " +
            "WHERE deleted_at IS NULL AND (:text = '' OR instr(lower(title), lower(:text)) > 0) " +
            "ORDER BY is_pinned DESC, create_at DESC, id DESC"
    )
    fun homePagingByCreate(text: String): PagingSource<Int, LightConversationEntity>

    fun homePaging(text: String, sortByCreateTime: Boolean = false): PagingSource<Int, LightConversationEntity> =
        if (sortByCreateTime) homePagingByCreate(text) else homePagingByUpdate(text)

    // 含软删除的会话：撤销删除后标题也不会和新 fork 重名
    @Query("SELECT title FROM conversationentity WHERE assistant_id = :assistantId")
    suspend fun getTitlesOfAssistant(assistantId: String): List<String>

    @Query("SELECT id FROM conversationentity WHERE deleted_at IS NULL")
    suspend fun getAllIds(): List<String>

    @Query("SELECT id FROM conversationentity WHERE deleted_at IS NULL AND id IN (SELECT conversation_id FROM board_steward_inbox)")
    suspend fun getConversationsWithCompanionInbox(): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM board_steward_inbox WHERE conversation_id = :id)")
    suspend fun hasCompanionInbox(id: String): Boolean

    @Query("SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity WHERE id IN (:ids) AND deleted_at IS NULL")
    suspend fun getLightConversationsByIds(ids: List<String>): List<LightConversationEntity>

    @Query("SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity WHERE id IN (:ids) AND deleted_at IS NULL ORDER BY update_at DESC")
    fun observeLightConversationsByIds(ids: List<String>): Flow<List<LightConversationEntity>>

    @Query(
        "SELECT id FROM conversationentity WHERE deleted_at IS NULL AND (:excluded IS NULL OR id != :excluded) " +
            "AND EXISTS (SELECT 1 FROM message_node mn WHERE mn.conversation_id = conversationentity.id AND $ACTIVE_NODE) " +
            "ORDER BY update_at DESC LIMIT 1"
    )
    suspend fun latestNonEmptyConversationId(excluded: String?): String?

    data class ConversationRow(
        @Embedded val item: ConversationEntity,
        val cliBytes: Int,
        val hasReplyTails: Boolean,
        val hasInputs: Boolean,
    )

    // Legacy unsettled turns may contain entire replacement questions in cli_session.
    @Query("""
        SELECT id, assistant_id, title, nodes, create_at, update_at, suggestions, is_pinned,
            custom_system_prompt, mode_injection_ids, lorebook_ids, dice_ids, workspace_cwd, workspace_cwd_scoped,
            folder_id, tavern_metadata, character_id, compression, collaboration_override, revision, generation,
            deleted_at, reply_epoch, workspace_selection, length(CAST(cli_session AS BLOB)) AS cliBytes,
            CASE WHEN length(CAST(cli_session AS BLOB)) <= :inlineBytes THEN cli_session ELSE '' END AS cli_session,
            (EXISTS(SELECT 1 FROM reply_tail WHERE conversation_id = c.id) OR EXISTS(SELECT 1 FROM reply_tail_node WHERE conversation_id = c.id)) AS hasReplyTails,
            EXISTS(SELECT 1 FROM chat_send_input WHERE conversation_id = c.id) AS hasInputs
        FROM conversationentity c WHERE id = :id AND (:includeDeleted OR deleted_at IS NULL)
    """)
    suspend fun conversationRow(id: String, includeDeleted: Boolean, inlineBytes: Int): ConversationRow?

    @Query("SELECT substr(CAST(cli_session AS BLOB), :offset + 1, :size) FROM conversationentity WHERE id = :id")
    suspend fun cliChunk(id: String, offset: Int, size: Int): ByteArray

    @Transaction
    suspend fun getConversationById(id: String): ConversationEntity? = readConversation(id, includeDeleted = false)

    @Query("""SELECT id FROM conversationentity WHERE deleted_at IS NULL AND
        (instr(cli_session, '"agyPendingTurn":"') > 0 OR instr(cli_session, '"agyUnsettled":["') > 0 OR
            instr(cli_session, '"agyVariableChange":"') > 0)""")
    suspend fun pendingAgyChats(): List<String>

    /** 包括 tombstone（软删除）的行；恢复/ABA 校验专用，普通读路径不得用它。 */
    @Transaction
    suspend fun getConversationByIdIncludingDeleted(id: String): ConversationEntity? = readConversation(id, includeDeleted = true)

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE id = :id AND deleted_at IS NULL)")
    suspend fun existsById(id: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE id = :id)")
    suspend fun existsByIdIncludingDeleted(id: String): Boolean

    @Insert
    suspend fun insert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Upsert
    suspend fun upsert(conversation: ConversationEntity)

    @Delete
    suspend fun delete(conversation: ConversationEntity)

    /**
     * 乐观并发整行 CAS：会话行/节点/FTS/receipt 的同事务写入口。
     * 仅在 (revision, generation, reply_epoch) 与当前行一致且未删除时命中；返回受影响行数，
     * 0 = 并发冲突/已删除（调用方转 MutationConflictException）。
     */
    @Query(
        "UPDATE conversationentity SET assistant_id=:assistantId, title=:title, nodes=:nodes, " +
            "create_at=:createAt, update_at=:updateAt, suggestions=:chatSuggestions, is_pinned=:isPinned, " +
            "custom_system_prompt=:customSystemPrompt, mode_injection_ids=:modeInjectionIds, " +
            "lorebook_ids=:lorebookIds, dice_ids=:diceIds, workspace_cwd=:workspaceCwd, workspace_cwd_scoped=:workspaceCwdScoped, " +
            "folder_id=:folderId, tavern_metadata=:tavernMetadata, character_id=:characterId, " +
            "cli_session=:cliSession, compression=:compression, collaboration_override=:collaborationOverride, " +
            "reply_epoch=:replyEpoch, workspace_selection=:workspaceSelection, revision=revision+1 " +
            "WHERE id=:id AND revision=:expectedRevision AND generation=:expectedGeneration " +
            "AND reply_epoch=:expectedReplyEpoch AND deleted_at IS NULL"
    )
    suspend fun updateCas(
        id: String,
        expectedRevision: Long,
        expectedGeneration: Long,
        assistantId: String,
        title: String,
        nodes: String,
        createAt: Long,
        updateAt: Long,
        chatSuggestions: String,
        isPinned: Boolean,
        customSystemPrompt: String,
        modeInjectionIds: String,
        lorebookIds: String,
        diceIds: String,
        workspaceCwd: String,
        workspaceCwdScoped: Boolean,
        folderId: String,
        tavernMetadata: String,
        characterId: String,
        cliSession: String,
        compression: String,
        collaborationOverride: String?,
        expectedReplyEpoch: Long = 0,
        replyEpoch: Long = expectedReplyEpoch,
        workspaceSelection: String? = null,
    ): Int

    /** 软删除（tombstone）：同事务置 deleted_at、generation+1（防 ABA）、revision+1。 */
    @Query(
        "UPDATE conversationentity SET deleted_at=:deletedAt, generation=generation+1, revision=revision+1 " +
            "WHERE id=:id AND revision=:expectedRevision AND generation=:expectedGeneration AND deleted_at IS NULL"
    )
    suspend fun markDeletedCas(
        id: String,
        expectedRevision: Long,
        expectedGeneration: Long,
        deletedAt: Long,
    ): Int

    /**
     * 从 tombstone 恢复：清删除标记 + generation+1 + revision+1（同 ID 恢复换代）。
     * update_at 保持原值：撤销删除后会话回到它在列表里的原位置。
     */
    @Query(
        "UPDATE conversationentity SET deleted_at=NULL, generation=generation+1, revision=revision+1, " +
            "cli_session=COALESCE(:restoredCli, cli_session), " +
            "folder_id=CASE WHEN EXISTS (SELECT 1 FROM conversation_folder f WHERE f.id=conversationentity.folder_id " +
            "AND f.assistant_id=conversationentity.assistant_id) THEN folder_id ELSE '' END " +
            "WHERE id=:id AND generation=:expectedGeneration AND deleted_at IS NOT NULL"
    )
    suspend fun restoreDeletedCas(
        id: String,
        expectedGeneration: Long,
        restoredCli: String? = null,
    ): Int

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE deleted_at IS NOT NULL AND deleted_at < :cutoff LIMIT 1)")
    suspend fun hasExpiredDeletedConversations(cutoff: Long): Boolean

    @Query("SELECT id FROM conversationentity WHERE deleted_at IS NOT NULL AND deleted_at < :cutoff")
    suspend fun getExpiredDeletedConversationIds(cutoff: Long): List<String>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM favorites WHERE type = 'node' AND NOT EXISTS (" +
            "SELECT 1 FROM message_node n " +
            "WHERE n.id = substr(favorites.ref_key, 43) AND n.conversation_id = substr(favorites.ref_key, 6, 36)" +
            ") LIMIT 1)"
    )
    suspend fun hasOrphanNodeFavorites(): Boolean

    /** 物理删除 [cutoff] 之前软删除的会话；节点经外键级联删除，FTS 在软删除时已清理。 */
    @Query("DELETE FROM conversationentity WHERE deleted_at IS NOT NULL AND deleted_at < :cutoff")
    suspend fun purgeDeletedBefore(cutoff: Long): Int

    @Query("SELECT $LIGHT_CONVERSATION_COLUMNS FROM conversationentity WHERE is_pinned = 1 AND deleted_at IS NULL ORDER BY update_at DESC")
    fun getPinnedConversations(): Flow<List<LightConversationEntity>>

    @Query("SELECT is_pinned FROM conversationentity WHERE id = :id AND deleted_at IS NULL")
    suspend fun isPinned(id: String): Boolean?

    @Query("UPDATE conversationentity SET is_pinned = :isPinned, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updatePinStatus(id: String, isPinned: Boolean)

    @Query("UPDATE conversationentity SET assistant_id = :assistantId, folder_id = '', revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateAssistant(id: String, assistantId: String)

    @Query("UPDATE conversationentity SET title = :title, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateTitle(id: String, title: String)

    @Query(
        "UPDATE conversationentity SET title = :title, revision=revision+1 " +
            "WHERE id = :id AND generation = :expectedGeneration AND title = :expectedTitle AND deleted_at IS NULL " +
            "AND (:expectedRevision IS NULL OR revision = :expectedRevision)"
    )
    suspend fun updateTitleIfUnchanged(
        id: String,
        expectedGeneration: Long,
        expectedTitle: String,
        title: String,
        expectedRevision: Long? = null,
    ): Int

    @Query("UPDATE conversationentity SET suggestions = :chatSuggestions, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateChatSuggestions(id: String, chatSuggestions: String)

    @Query("UPDATE conversationentity SET mode_injection_ids = :modeInjectionIds, lorebook_ids = :lorebookIds, dice_ids = :diceIds, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateInjectionIds(id: String, modeInjectionIds: String, lorebookIds: String, diceIds: String)

    @Query("UPDATE conversationentity SET folder_id = :folderId, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateFolderId(id: String, folderId: String)

    @Query("UPDATE conversationentity SET custom_system_prompt = :customSystemPrompt, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateCustomSystemPrompt(id: String, customSystemPrompt: String)

    @Query("UPDATE conversationentity SET compression = :compression, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateCompression(id: String, compression: String)

    @Query(
        "UPDATE conversationentity SET collaboration_override=:config, revision=revision+1 " +
            "WHERE id=:id AND revision=:expectedRevision AND generation=:expectedGeneration AND deleted_at IS NULL"
    )
    suspend fun updateCollaboration(id: String, config: String?, expectedRevision: Long, expectedGeneration: Long): Int

    @Query("UPDATE conversationentity SET workspace_cwd = :workspaceCwd, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateWorkspaceCwd(id: String, workspaceCwd: String)

    @Query("UPDATE conversationentity SET workspace_cwd_scoped = :scoped, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateWorkspaceCwdScoped(id: String, scoped: Boolean)

    @Query("UPDATE conversationentity SET tavern_metadata = :tavernMetadata, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateTavernMetadata(id: String, tavernMetadata: String)

    @Query(
        "UPDATE conversationentity SET tavern_metadata=:tavernMetadata, revision=revision+1 " +
            "WHERE id=:id AND assistant_id=:assistantId AND generation=:expectedGeneration " +
            "AND revision=:expectedRevision AND deleted_at IS NULL"
    )
    suspend fun recoverTavernMetadata(
        id: String, assistantId: String, expectedGeneration: Long, expectedRevision: Long, tavernMetadata: String,
    ): Int

    @Query("UPDATE conversationentity SET cli_session = :cliSession, revision=revision+1 WHERE id = :id AND deleted_at IS NULL")
    suspend fun updateCliSession(id: String, cliSession: String)

    @Query(
        "UPDATE conversationentity SET cli_session=:cliSession, revision=revision+1 " +
            "WHERE id=:id AND revision=:expectedRevision AND generation=:expectedGeneration AND deleted_at IS NULL"
    )
    suspend fun updateCliSessionIfCurrent(id: String, cliSession: String, expectedRevision: Long, expectedGeneration: Long): Int

    @Query("UPDATE conversationentity SET folder_id = '', revision=revision+1 WHERE folder_id = :folderId AND deleted_at IS NULL")
    suspend fun clearFolder(folderId: String)

    @Query("SELECT assistant_id AS assistantId, COUNT(*) AS count FROM conversationentity WHERE deleted_at IS NULL GROUP BY assistant_id")
    suspend fun countByAssistant(): List<ConversationAssistantCount>

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE assistant_id = :assistantId)")
    suspend fun usesAssistantIncludingTrash(assistantId: String): Boolean

    @Query("SELECT COUNT(*) FROM conversationentity WHERE deleted_at IS NULL")
    suspend fun countAll(): Int

    @Query(
        "SELECT strftime('%Y-%m-%d', create_at/1000, 'unixepoch', 'localtime') AS day, " +
            "COUNT(*) AS count " +
            "FROM conversationentity " +
            "WHERE create_at >= :startMillis AND deleted_at IS NULL " +
            "GROUP BY day"
    )
    suspend fun getConversationCountPerDay(startMillis: Long): List<ConversationDayCount>

    @Query("SELECT id, mode_injection_ids AS modeInjectionIds, lorebook_ids AS lorebookIds, dice_ids AS diceIds, revision, generation FROM conversationentity WHERE deleted_at IS NULL ORDER BY id")
    suspend fun referenceRows(): List<ConversationReferenceRow>

    /** 列出所有带会话工作区锁列的行（含软删除行），供工作区删除/转本地在单事务内清理与规范化。 */
    @Query(
        "SELECT id, assistant_id AS assistantId, generation, revision, reply_epoch AS replyEpoch, " +
            "workspace_selection AS workspaceSelection, workspace_cwd AS workspaceCwd, " +
            "workspace_cwd_scoped AS workspaceCwdScoped, deleted_at AS deletedAt " +
            "FROM conversationentity WHERE workspace_selection IS NOT NULL"
    )
    suspend fun listWorkspaceSelectionRowsIncludingDeleted(): List<LockedWorkspaceConversationRow>

    /** Creator listing: conversations of every assistant except [excludedAssistantId], deleted ones last. */
    @Query(
        "SELECT id, assistant_id AS assistantId, title, is_pinned AS isPinned, update_at AS updateAt, deleted_at AS deletedAt " +
            "FROM conversationentity WHERE assistant_id != :excludedAssistantId AND title LIKE '%' || :filter || '%' " +
            "ORDER BY (deleted_at IS NOT NULL), update_at DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun managedConversationPage(excludedAssistantId: String, filter: String, limit: Int, offset: Int): List<ManagedConversationRow>
}

private suspend fun ConversationDAO.readConversation(id: String, includeDeleted: Boolean): ConversationEntity? {
    val inlineBytes = 256 * 1024
    val row = conversationRow(id, includeDeleted, inlineBytes) ?: return null
    val item = if (row.cliBytes <= inlineBytes) row.item else row.item.copy(
        cliSession = readStoredText(row.cliBytes, "cli_session $id") { offset, size -> cliChunk(id, offset, size) }
    )
    item.hasReplyTails = row.hasReplyTails
    item.hasInputs = row.hasInputs
    return item
}

/** One row of [ConversationDAO.managedConversationPage]. */
data class ManagedConversationRow(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val updateAt: Long,
    val deletedAt: Long?,
)

data class ConversationAssistantCount(val assistantId: String, val count: Long)

data class ConversationDayCount(val day: String, val count: Int)

/** Reference projection used for management predicate baselines (no bodies). */
data class ConversationReferenceRow(
    val id: String,
    val modeInjectionIds: String,
    val lorebookIds: String,
    val diceIds: String,
    val revision: Long,
    val generation: Long,
)

data class ConversationInvalidationRow(
    val id: String,
    val updateAt: Long,
    val folderId: String,
)

data class LockedWorkspaceConversationRow(
    val id: String,
    val assistantId: String,
    val generation: Long,
    val revision: Long,
    val replyEpoch: Long,
    val workspaceSelection: String,
    val workspaceCwd: String,
    val workspaceCwdScoped: Boolean,
    val deletedAt: Long?,
)
