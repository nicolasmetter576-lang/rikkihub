package me.rerere.rikkihub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.data.db.entity.WorkspaceSandboxConfigEntity

@Dao
interface WorkspaceSandboxConfigDAO {
    @Query("SELECT * FROM workspace_sandbox_configs WHERE workspace_id = :workspaceId")
    fun observeByWorkspaceId(workspaceId: String): Flow<WorkspaceSandboxConfigEntity?>

    @Query("SELECT * FROM workspace_sandbox_configs")
    fun observeAll(): Flow<List<WorkspaceSandboxConfigEntity>>

    @Query("SELECT * FROM workspace_sandbox_configs WHERE workspace_id = :workspaceId")
    suspend fun getByWorkspaceId(workspaceId: String): WorkspaceSandboxConfigEntity?

    @Query("SELECT * FROM workspace_sandbox_configs WHERE workspace_id = :workspaceId")
    fun getByWorkspaceIdBlocking(workspaceId: String): WorkspaceSandboxConfigEntity?

    @Query("SELECT * FROM workspace_sandbox_configs")
    suspend fun getAll(): List<WorkspaceSandboxConfigEntity>

    @Query("SELECT * FROM workspace_sandbox_configs WHERE sandbox_id IS NOT NULL ORDER BY updated_at DESC")
    suspend fun listActiveInstances(): List<WorkspaceSandboxConfigEntity>

    @Query("SELECT secret_ref FROM workspace_sandbox_configs WHERE secret_ref IS NOT NULL")
    suspend fun listSecretRefs(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WorkspaceSandboxConfigEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertBlocking(entity: WorkspaceSandboxConfigEntity)

    @Query(
        "UPDATE workspace_sandbox_configs " +
            "SET sandbox_id = :sandboxId, applied_domain = :appliedDomain, updated_at = :updatedAt " +
            "WHERE workspace_id = :workspaceId AND revision = :expectedRevision AND sandbox_id IS NULL",
    )
    fun saveCreatedCasBlocking(
        workspaceId: String,
        expectedRevision: String,
        sandboxId: String,
        appliedDomain: String?,
        updatedAt: Long,
    ): Int

    @Query(
        "UPDATE workspace_sandbox_configs " +
            "SET sandbox_id = NULL, applied_domain = NULL, revision = :newRevision, updated_at = :updatedAt " +
            "WHERE workspace_id = :workspaceId AND sandbox_id = :expectedSandboxId",
    )
    fun clearSandboxIdBlocking(
        workspaceId: String,
        expectedSandboxId: String,
        newRevision: String,
        updatedAt: Long,
    ): Int

    @Query(
        "UPDATE workspace_sandbox_configs " +
            "SET applied_domain = :appliedDomain, updated_at = :updatedAt " +
            "WHERE workspace_id = :workspaceId AND sandbox_id = :sandboxId",
    )
    fun updateAppliedDomainBlocking(
        workspaceId: String,
        sandboxId: String,
        appliedDomain: String,
        updatedAt: Long,
    ): Int

    @Query("SELECT revision FROM workspace_sandbox_configs WHERE workspace_id = :workspaceId")
    fun getRevisionBlocking(workspaceId: String): String?

    @Query("UPDATE workspace_sandbox_configs SET revision = :revision, updated_at = :updatedAt WHERE workspace_id = :workspaceId")
    suspend fun updateRevision(workspaceId: String, revision: String, updatedAt: Long): Int

    @Query("UPDATE workspace_sandbox_configs SET revision = :revision, updated_at = :updatedAt WHERE workspace_id = :workspaceId")
    fun updateRevisionBlocking(workspaceId: String, revision: String, updatedAt: Long): Int

    @Query("DELETE FROM workspace_sandbox_configs WHERE workspace_id = :workspaceId")
    suspend fun deleteByWorkspaceId(workspaceId: String): Int
}
