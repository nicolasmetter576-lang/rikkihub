package me.rerere.rikkihub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity

@Dao
interface WorkspaceRemoteConfigDAO {
    @Query("SELECT * FROM workspace_remote_configs WHERE workspace_id = :workspaceId")
    fun observeByWorkspaceId(workspaceId: String): Flow<WorkspaceRemoteConfigEntity?>

    @Query("SELECT * FROM workspace_remote_configs")
    fun observeAll(): Flow<List<WorkspaceRemoteConfigEntity>>

    @Query("SELECT * FROM workspace_remote_configs WHERE workspace_id = :workspaceId")
    suspend fun getByWorkspaceId(workspaceId: String): WorkspaceRemoteConfigEntity?

    @Query("SELECT remote_path FROM workspace_remote_configs WHERE workspace_id = :workspaceId")
    suspend fun getRemotePathByWorkspaceId(workspaceId: String): String?

    @Query("SELECT * FROM workspace_remote_configs")
    suspend fun getAll(): List<WorkspaceRemoteConfigEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WorkspaceRemoteConfigEntity)

    @Query(
        "UPDATE workspace_remote_configs SET trusted_fingerprint = :fingerprint, trusted_key_type = :keyType, updated_at = :updatedAt WHERE workspace_id = :workspaceId",
    )
    suspend fun updateTrustedHostKey(
        workspaceId: String,
        fingerprint: String,
        keyType: String?,
        updatedAt: Long,
    ): Int

    @Query("DELETE FROM workspace_remote_configs WHERE workspace_id = :workspaceId")
    suspend fun deleteByWorkspaceId(workspaceId: String): Int
}
