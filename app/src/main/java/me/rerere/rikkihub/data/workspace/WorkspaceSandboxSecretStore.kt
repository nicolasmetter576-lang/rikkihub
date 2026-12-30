package me.rerere.rikkihub.data.workspace

import android.content.Context
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.util.Locale
import javax.crypto.SecretKey
import kotlin.uuid.Uuid

/**
 * Hardware-backed encrypted store for cloud sandbox API keys.
 *
 * Uses a dedicated AndroidKeyStore alias and dedicated `noBackupFilesDir/workspace_sandbox_secrets`
 * directory isolated from SSH secrets. Every ciphertext file name (`secret_ref`) is a random
 * lowercase UUID matching `^[a-f0-9-]{36}\.enc$` so callers can write new keys before updating
 * Room and cleanly roll back or retire old files without path traversal risks.
 */
class WorkspaceSandboxSecretStore(
    private val secretsDir: File,
    private val keyProvider: SecretKeyProvider = AndroidKeyStoreSandboxKeyProvider(),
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
    private data class StoredSandboxSecret(
        val apiKey: String,
    )

    fun isValidSecretRef(secretRef: String?): Boolean =
        secretRef != null && SECRET_REF_REGEX.matches(secretRef)

    @Synchronized
    fun hasSecret(secretRef: String?): Boolean {
        val file = resolveSecretFileOrNull(secretRef) ?: return false
        return file.isFile
    }

    /**
     * Encrypts [apiKey] into a brand-new random `.enc` file and returns its validated `secret_ref`.
     * Callers must delete this `secret_ref` if the subsequent Room commit fails, and delete any
     * superseded `secret_ref` only after Room commits.
     */
    @Synchronized
    fun saveNewSecret(apiKey: String): String {
        val trimmed = apiKey.trim()
        require(trimmed.isNotEmpty()) { "Sandbox API key is required" }
        val secretRef = "${Uuid.random().toString().lowercase(Locale.ROOT)}.enc"
        val target = resolveSecretFile(secretRef)
        val plain = JsonInstant.encodeToString(
            StoredSandboxSecret.serializer(),
            StoredSandboxSecret(apiKey = trimmed),
        ).toByteArray(Charsets.UTF_8)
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
        WorkspaceSecretCrypto.writeAtomically(secretsDir, target, payload)
        return secretRef
    }

    @Synchronized
    fun loadSecret(secretRef: String?): String? {
        val file = resolveSecretFileOrNull(secretRef) ?: return null
        val plain = WorkspaceSecretCrypto.decryptFile(file, keyProvider::getExistingKey) ?: return null
        return try {
            val decoded = JsonInstant.decodeFromString(
                StoredSandboxSecret.serializer(),
                plain.decodeToString(),
            )
            decoded.apiKey.trim().takeIf { it.isNotEmpty() } ?: run {
                WorkspaceSecretCrypto.quarantineFile(file)
                null
            }
        } catch (_: Throwable) {
            WorkspaceSecretCrypto.quarantineFile(file)
            null
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    fun deleteSecret(secretRef: String?): Boolean {
        val file = resolveSecretFileOrNull(secretRef) ?: return false
        val tmp = File(secretsDir, "${file.name}.tmp")
        val corrupt = File(secretsDir, "${file.name}.corrupt")
        if (tmp.exists()) tmp.delete()
        if (corrupt.exists()) corrupt.delete()
        return if (file.exists()) file.delete() else false
    }

    /**
     * Deletes unreferenced `.enc` / `.enc.tmp` / `.enc.corrupt` files left behind by interrupted
     * writes or deleted workspaces. Must only run outside active backups and pending restores.
     */
    @Synchronized
    fun sweepOrphans(referencedSecretRefs: Set<String>): Int {
        val children = secretsDir.listFiles() ?: return 0
        val validReferenced = referencedSecretRefs.filterTo(HashSet()) { isValidSecretRef(it) }
        var removed = 0
        for (child in children) {
            if (!child.isFile) continue
            val name = child.name
            val baseRef = when {
                name.endsWith(".enc") -> name
                name.endsWith(".enc.tmp") -> name.removeSuffix(".tmp")
                name.endsWith(".enc.corrupt") -> name.removeSuffix(".corrupt")
                else -> null
            }
            val keep = baseRef != null && name == baseRef && baseRef in validReferenced
            if (!keep && child.delete()) {
                removed++
            }
        }
        return removed
    }

    private fun resolveSecretFile(secretRef: String): File {
        require(SECRET_REF_REGEX.matches(secretRef)) { "Invalid sandbox secret reference" }
        return File(secretsDir, secretRef)
    }

    private fun resolveSecretFileOrNull(secretRef: String?): File? {
        if (!isValidSecretRef(secretRef)) return null
        return File(secretsDir, secretRef!!)
    }

    private class AndroidKeyStoreSandboxKeyProvider(
        private val alias: String = KEY_ALIAS,
    ) : SecretKeyProvider {
        override fun getExistingKey(): SecretKey? = WorkspaceSecretCrypto.getExistingAndroidKey(alias)
        override fun getOrCreateKey(): SecretKey = WorkspaceSecretCrypto.getOrCreateAndroidKey(alias)
        override fun resetKey() = WorkspaceSecretCrypto.resetAndroidKey(alias)
    }

    companion object {
        const val SECRETS_DIR_NAME = "workspace_sandbox_secrets"
        private const val KEY_ALIAS = "rikkihub_workspace_sandbox_secret_v1"
        val SECRET_REF_REGEX = Regex("^[a-f0-9-]{36}\\.enc$")
    }
}
