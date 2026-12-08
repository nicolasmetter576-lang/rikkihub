package me.rerere.rikkihub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** A device paired for LAN sync (Syncthing device ID, 56 characters with dashes). */
@Entity(tableName = "lan_sync_devices")
data class LanSyncDeviceEntity(
    @PrimaryKey
    @ColumnInfo("device_id")
    val deviceId: String,
    @ColumnInfo("name")
    val name: String,
    /** JSON list of `tcp://host:port` or `dynamic`. */
    @ColumnInfo("addresses", defaultValue = "'[\"dynamic\"]'")
    val addresses: String = "[\"dynamic\"]",
    @ColumnInfo("paused", defaultValue = "0")
    val paused: Boolean = false,
    @ColumnInfo("created_at")
    val createdAt: Long,
)

/** One local workspace shared as a sync folder. */
@Entity(
    tableName = "lan_sync_folders",
    foreignKeys = [
        ForeignKey(
            entity = WorkspaceEntity::class,
            parentColumns = ["id"],
            childColumns = ["workspace_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["workspace_id"], unique = true)],
)
data class LanSyncFolderEntity(
    @PrimaryKey
    @ColumnInfo("folder_id")
    val folderId: String,
    @ColumnInfo("workspace_id")
    val workspaceId: String,
    @ColumnInfo("label")
    val label: String,
    /** `send_receive`, `send_only` or `receive_only`. */
    @ColumnInfo("type", defaultValue = "'send_receive'")
    val type: String = "send_receive",
    /** JSON list of device IDs. */
    @ColumnInfo("device_ids", defaultValue = "'[]'")
    val deviceIds: String = "[]",
    @ColumnInfo("paused", defaultValue = "0")
    val paused: Boolean = false,
    /** `auto`, `scheduled` or `manual`. */
    @ColumnInfo("sync_mode", defaultValue = "'auto'")
    val syncMode: String = "auto",
    @ColumnInfo("sync_interval_minutes", defaultValue = "30")
    val syncIntervalMinutes: Int = 30,
    @ColumnInfo("last_synced_at")
    val lastSyncedAt: Long? = null,
    @ColumnInfo("created_at")
    val createdAt: Long,
)

/** The single settings row ([id] 0). [localDeviceId] tells a restored backup apart from this install's identity. */
@Entity(tableName = "lan_sync_meta")
data class LanSyncMetaEntity(
    @PrimaryKey
    @ColumnInfo("id")
    val id: Int = 0,
    @ColumnInfo("local_device_id")
    val localDeviceId: String,
    @ColumnInfo("enabled", defaultValue = "0")
    val enabled: Boolean = false,
    @ColumnInfo("keep_alive", defaultValue = "0")
    val keepAlive: Boolean = false,
    @ColumnInfo("device_name", defaultValue = "''")
    val deviceName: String = "",
)
