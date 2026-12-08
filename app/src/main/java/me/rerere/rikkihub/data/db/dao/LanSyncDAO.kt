package me.rerere.rikkihub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkihub.data.db.entity.LanSyncDeviceEntity
import me.rerere.rikkihub.data.db.entity.LanSyncFolderEntity
import me.rerere.rikkihub.data.db.entity.LanSyncMetaEntity

@Dao
interface LanSyncDAO {
    @Query("SELECT * FROM lan_sync_meta WHERE id = 0")
    fun observeMeta(): Flow<LanSyncMetaEntity?>

    @Query("SELECT * FROM lan_sync_meta WHERE id = 0")
    suspend fun getMeta(): LanSyncMetaEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMeta(meta: LanSyncMetaEntity)

    @Query("SELECT * FROM lan_sync_devices ORDER BY created_at")
    fun observeDevices(): Flow<List<LanSyncDeviceEntity>>

    @Query("SELECT * FROM lan_sync_devices ORDER BY created_at")
    suspend fun getDevices(): List<LanSyncDeviceEntity>

    @Query("SELECT * FROM lan_sync_devices WHERE device_id = :deviceId")
    suspend fun getDevice(deviceId: String): LanSyncDeviceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDevice(device: LanSyncDeviceEntity)

    @Query("DELETE FROM lan_sync_devices WHERE device_id = :deviceId")
    suspend fun deleteDevice(deviceId: String)

    @Query("SELECT * FROM lan_sync_folders ORDER BY created_at")
    fun observeFolders(): Flow<List<LanSyncFolderEntity>>

    @Query("SELECT * FROM lan_sync_folders")
    suspend fun getFolders(): List<LanSyncFolderEntity>

    @Query("SELECT * FROM lan_sync_folders WHERE workspace_id = :workspaceId")
    suspend fun getFolderByWorkspace(workspaceId: String): LanSyncFolderEntity?

    @Query("SELECT * FROM lan_sync_folders WHERE folder_id = :folderId")
    suspend fun getFolder(folderId: String): LanSyncFolderEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFolder(folder: LanSyncFolderEntity)

    @Query("DELETE FROM lan_sync_folders WHERE folder_id = :folderId")
    suspend fun deleteFolder(folderId: String)

    @Query("UPDATE lan_sync_folders SET last_synced_at = :at WHERE folder_id = :folderId")
    suspend fun setLastSynced(folderId: String, at: Long)

    @Query("UPDATE lan_sync_folders SET paused = 1 WHERE workspace_id = :workspaceId")
    suspend fun pauseWorkspace(workspaceId: String)

    /** A backup restored onto another install: pairings belong to the old identity. */
    @Transaction
    suspend fun resetForIdentity(meta: LanSyncMetaEntity) {
        clearFolders()
        clearDevices()
        upsertMeta(meta)
    }

    @Query("DELETE FROM lan_sync_folders")
    suspend fun clearFolders()

    @Query("DELETE FROM lan_sync_devices")
    suspend fun clearDevices()
}
