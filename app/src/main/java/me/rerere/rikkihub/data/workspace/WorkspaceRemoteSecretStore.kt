package me.rerere.rikkihub.data.workspace

import android.content.Context
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.ssh.SshSecret
import java.io.File
import java.security.SecureRandom
import javax.crypto.SecretKey

/**
 * Hardware-backed encrypted store for workspace SSH credentials.
 *
 * Credentials live exclusively inside `noBackupFilesDir/workspace_remote_secrets/<workspaceId>.enc`
 * encrypted with an `AndroidKeyStore` AES-256-GCM key, never in Room SQLite or backups.
 */
class WorkspaceRemoteSecretStore(
    private val secretsDir: File,
    private val keyProvider: SecretKeyProvider = AndroidKeyStoreSecretKeyProvider(),
    private val random: SecureRandom = SecureRandom(),
) {
    constructor(context: Context) : this(
        secretsDir = File(context.noBackupFilesDir, SECRETS_DIR_NAME),
    )

    interface SecretKeyProvider {
        fun getOrCreateKey(): SecretKey
        fun getExistingKey(): SecretKey? = getOrCreateKey()
        fun resetKey() = Unit
    }

    @Serializable
    private sealed interface StoredSecret {
        @Serializable
        @SerialName("password")
        data class Password(val password: String) : StoredSecret

        @Serializable
        @SerialName("private_key")
        data class PrivateKey(val pem: String, val passphrase: String? = null) : StoredSecret
    }

    @Synchronized
    fun hasSecret(workspaceId: String): Boolean = secretFile(workspaceId).isFile

    @Synchronized
    fun saveSecret(workspaceId: String, secret: SshSecret) {
        val stored = when (secret) {
            is SshSecret.Password -> StoredSecret.Password(secret.password)
            is SshSecret.PrivateKey -> StoredSecret.PrivateKey(secret.pem, secret.passphrase)
        }
        val plain = JsonInstant.encodeToString(StoredSecret.serializer(), stored).toByteArray(Charsets.UTF_8)
        val payload = try {
            WorkspaceSecretCrypto.encryptWithSelfHeal(
                plain = plain,
                getOrCreateKey = keyProvider::getOrCreateKey,
                resetKey = keyProvider::resetKey,
                secretsDir = secretsDir,
            )
        } finally {
            plain.fill(0)
        }

        WorkspaceSecretCrypto.writeAtomically(secretsDir, secretFile(workspaceId), payload)
    }

    @Synchronized
    fun loadSecret(workspaceId: String): SshSecret? {
        val file = secretFile(workspaceId)
        val plain = WorkspaceSecretCrypto.decryptFile(file, keyProvider::getExistingKey) ?: return null

        return try {
            val json = plain.decodeToString()
            when (val decoded = JsonInstant.decodeFromString(StoredSecret.serializer(), json)) {
                is StoredSecret.Password -> SshSecret.Password(decoded.password)
                is StoredSecret.PrivateKey -> SshSecret.PrivateKey(decoded.pem, decoded.passphrase)
            }
        } catch (_: Throwable) {
            WorkspaceSecretCrypto.quarantineFile(file)
            null
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    fun deleteSecret(workspaceId: String): Boolean {
        val file = secretFile(workspaceId)
        val tmp = File(secretsDir, "$workspaceId.enc.tmp")
        val corrupt = File(secretsDir, "$workspaceId.enc.corrupt")
        if (tmp.exists()) tmp.delete()
        if (corrupt.exists()) corrupt.delete()
        return if (file.exists()) file.delete() else false
    }

    private fun secretFile(workspaceId: String): File {
        require(SAFE_ID.matches(workspaceId)) { "Invalid workspace id" }
        return File(secretsDir, "$workspaceId.enc")
    }

    private class AndroidKeyStoreSecretKeyProvider(
        private val alias: String = KEY_ALIAS,
    ) : SecretKeyProvider {
        override fun getExistingKey(): SecretKey? = WorkspaceSecretCrypto.getExistingAndroidKey(alias)
        override fun getOrCreateKey(): SecretKey = WorkspaceSecretCrypto.getOrCreateAndroidKey(alias)
        override fun resetKey() = WorkspaceSecretCrypto.resetAndroidKey(alias)
    }

    companion object {
        const val SECRETS_DIR_NAME = "workspace_remote_secrets"
        private const val KEY_ALIAS = "rikkihub_workspace_remote_secret_v1"
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
