package me.rerere.rikkihub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshEndpointConfig

@Entity(
    tableName = "workspace_remote_configs",
    foreignKeys = [
        ForeignKey(
            entity = WorkspaceEntity::class,
            parentColumns = ["id"],
            childColumns = ["workspace_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class WorkspaceRemoteConfigEntity(
    @PrimaryKey
    @ColumnInfo("workspace_id")
    val workspaceId: String,
    @ColumnInfo("host")
    val host: String,
    @ColumnInfo("port", defaultValue = "22")
    val port: Int = 22,
    @ColumnInfo("username")
    val username: String,
    @ColumnInfo("auth_type")
    val authType: String = SshAuthType.PASSWORD.name,
    @ColumnInfo("remote_path")
    val remotePath: String,
    @ColumnInfo("trusted_fingerprint")
    val trustedFingerprint: String? = null,
    @ColumnInfo("trusted_key_type")
    val trustedKeyType: String? = null,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
) {
    fun toEndpointConfig(): SshEndpointConfig = SshEndpointConfig(
        host = host.trim(),
        port = port.coerceIn(1, 65535),
        username = username.trim(),
        authType = runCatching { SshAuthType.valueOf(authType) }.getOrDefault(SshAuthType.PASSWORD),
        remotePath = remotePath.trim(),
        trustedFingerprint = trustedFingerprint?.trim()?.takeIf { it.isNotEmpty() },
    )
}
