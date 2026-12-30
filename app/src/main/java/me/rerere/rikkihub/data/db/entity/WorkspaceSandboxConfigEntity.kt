package me.rerere.rikkihub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import me.rerere.workspace.sandbox.SandboxConnectionConfig
import me.rerere.workspace.sandbox.SandboxDialect
import me.rerere.workspace.sandbox.SandboxRecord
import me.rerere.workspace.sandbox.normalizeSandboxWorkspaceDir

enum class SandboxServicePreset(
    val dbValue: String,
    val dialect: SandboxDialect,
    val defaultApiUrl: String,
    val defaultDomain: String,
    val defaultTemplate: String,
    val defaultIdleMinutes: Int,
    val minIdleMinutes: Int,
) {
    E2B(
        dbValue = "e2b",
        dialect = SandboxDialect.E2B,
        defaultApiUrl = SandboxConnectionConfig.E2B_DEFAULT_API_URL,
        defaultDomain = SandboxConnectionConfig.E2B_DEFAULT_DOMAIN,
        defaultTemplate = SandboxConnectionConfig.E2B_DEFAULT_TEMPLATE,
        defaultIdleMinutes = 5,
        minIdleMinutes = 2,
    ),
    QWEN(
        dbValue = "qwen",
        dialect = SandboxDialect.QWEN,
        defaultApiUrl = SandboxConnectionConfig.QWEN_DEFAULT_API_URL,
        defaultDomain = "",
        defaultTemplate = SandboxConnectionConfig.E2B_DEFAULT_TEMPLATE,
        defaultIdleMinutes = 5,
        minIdleMinutes = 5,
    ),
    CUSTOM(
        dbValue = "custom",
        dialect = SandboxDialect.E2B,
        defaultApiUrl = "",
        defaultDomain = "",
        defaultTemplate = SandboxConnectionConfig.E2B_DEFAULT_TEMPLATE,
        defaultIdleMinutes = 5,
        minIdleMinutes = 2,
    );

    fun clampIdleMinutes(rawMinutes: Int): Int =
        rawMinutes.coerceAtLeast(minIdleMinutes)

    companion object {
        val IDLE_MINUTE_OPTIONS: List<Int> = listOf(2, 5, 10, 20)

        fun fromStored(raw: String?): SandboxServicePreset {
            val normalized = raw?.trim()?.lowercase()
            return entries.firstOrNull { it.dbValue == normalized } ?: CUSTOM
        }

        fun parseStrict(raw: String): SandboxServicePreset {
            val normalized = raw.trim().lowercase()
            return entries.firstOrNull { it.dbValue == normalized }
                ?: throw IllegalArgumentException("Unknown cloud sandbox service preset: $raw")
        }
    }
}

/**
 * Single source of truth for a cloud sandbox workspace's connection settings and active instance binding (DB71).
 *
 * Plan A invariant: when [sandboxId] is non-null, creation-time fields ([service], [apiUrl], [domain],
 * [template], [autoPause], [publicAccess]) represent the authoritative configuration applied to the
 * live instance and cannot be overwritten without first terminating/resetting that instance.
 * Plaintext API keys are never stored here; [secretRef] points only to a validated random `.enc` file
 * inside `noBackupFilesDir/workspace_sandbox_secrets`.
 */
@Entity(
    tableName = "workspace_sandbox_configs",
    foreignKeys = [
        ForeignKey(
            entity = WorkspaceEntity::class,
            parentColumns = ["id"],
            childColumns = ["workspace_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class WorkspaceSandboxConfigEntity(
    @PrimaryKey
    @ColumnInfo("workspace_id")
    val workspaceId: String,
    @ColumnInfo("service", defaultValue = "'e2b'")
    val service: String = SandboxServicePreset.E2B.dbValue,
    @ColumnInfo("api_url", defaultValue = "'https://api.e2b.app'")
    val apiUrl: String = SandboxConnectionConfig.E2B_DEFAULT_API_URL,
    @ColumnInfo("domain", defaultValue = "'e2b.app'")
    val domain: String = SandboxConnectionConfig.E2B_DEFAULT_DOMAIN,
    @ColumnInfo("template", defaultValue = "'base'")
    val template: String = SandboxConnectionConfig.E2B_DEFAULT_TEMPLATE,
    @ColumnInfo("workspace_dir", defaultValue = "'/home/user'")
    val workspaceDir: String = SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR,
    @ColumnInfo("idle_minutes", defaultValue = "5")
    val idleMinutes: Int = 5,
    @ColumnInfo("auto_pause", defaultValue = "1")
    val autoPause: Boolean = true,
    @ColumnInfo("public_access", defaultValue = "0")
    val publicAccess: Boolean = false,
    @ColumnInfo("applied_domain")
    val appliedDomain: String? = null,
    @ColumnInfo("secret_ref")
    val secretRef: String? = null,
    @ColumnInfo("revision", defaultValue = "''")
    val revision: String = "",
    @ColumnInfo("sandbox_id")
    val sandboxId: String? = null,
    @ColumnInfo("updated_at", defaultValue = "0")
    val updatedAt: Long = 0L,
) {
    fun resolvedPreset(): SandboxServicePreset = SandboxServicePreset.fromStored(service)

    fun dialect(): SandboxDialect = resolvedPreset().dialect

    fun effectiveIdleMinutes(): Int = resolvedPreset().clampIdleMinutes(idleMinutes)

    fun normalizedWorkspaceDir(): String =
        runCatching { normalizeSandboxWorkspaceDir(workspaceDir) }
            .getOrDefault(SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR)

    fun toConnectionConfig(apiKey: String): SandboxConnectionConfig {
        val preset = resolvedPreset()
        return SandboxConnectionConfig(
            apiUrl = apiUrl.trim(),
            domain = domain.trim(),
            apiKey = apiKey,
            template = template.trim().ifEmpty { preset.defaultTemplate },
            workspaceDir = normalizedWorkspaceDir(),
            idleTimeoutSeconds = effectiveIdleMinutes() * 60,
            autoPause = autoPause,
            publicAccess = publicAccess,
            dialect = preset.dialect,
            revision = revision,
        )
    }

    /**
     * Plan A: when [sandboxId] is present, [publicAccess] is guaranteed to equal the instance's
     * creation-time `allowPublicTraffic` flag.
     */
    fun toSandboxRecord(): SandboxRecord? {
        val id = sandboxId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return SandboxRecord(
            sandboxId = id,
            appliedDomain = appliedDomain?.trim()?.takeIf { it.isNotEmpty() },
            appliedPublicAccess = publicAccess,
        )
    }
}
