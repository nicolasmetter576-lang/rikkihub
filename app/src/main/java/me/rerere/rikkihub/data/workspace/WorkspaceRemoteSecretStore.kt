package me.rerere.rikkihub.data.workspace

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.ssh.SshSecret
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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
            encryptWithSelfHeal(plain)
        } finally {
            plain.fill(0)
        }

        secretsDir.mkdirs()
        val target = secretFile(workspaceId)
        val tmp = File(secretsDir, "$workspaceId.enc.tmp")
        tmp.writeBytes(payload)
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun encryptWithSelfHeal(plain: ByteArray): ByteArray {
        fun encryptOnce(): ByteArray {
            val key = keyProvider.getOrCreateKey()
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            require(iv.size == IV_LENGTH_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
            val encrypted = cipher.doFinal(plain)
            return ByteBuffer.allocate(1 + IV_LENGTH_BYTES + encrypted.size)
                .put(FORMAT_VERSION)
                .put(iv)
                .put(encrypted)
                .array()
        }

        return try {
            encryptOnce()
        } catch (error: Throwable) {
            if (!isPermanentKeyInvalidation(error)) throw error
            keyProvider.resetKey()
            // All existing .enc files were encrypted under the invalidated shared alias;
            // quarantine them now so other workspaces do not falsely report hasSecret = true.
            quarantineAllEncryptedFiles()
            encryptOnce()
        }
    }

    @Synchronized
    fun loadSecret(workspaceId: String): SshSecret? {
        val file = secretFile(workspaceId)
        if (!file.isFile) return null
        val payload = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (payload.isEmpty()) {
            quarantineFile(file)
            return null
        }
        if (payload[0] != FORMAT_VERSION) {
            // Preserve unknown future format versions instead of destroying them.
            return null
        }
        if (payload.size <= 1 + IV_LENGTH_BYTES + GCM_TAG_BYTES) {
            quarantineFile(file)
            return null
        }
        val iv = payload.copyOfRange(1, 1 + IV_LENGTH_BYTES)
        val ciphertext = payload.copyOfRange(1 + IV_LENGTH_BYTES, payload.size)

        val key = try {
            keyProvider.getExistingKey()
        } catch (_: Throwable) {
            // Transient KeyStore/provider error or unreadable alias: preserve .enc and do not crash.
            return null
        } ?: run {
            quarantineFile(file)
            return null
        }

        val plain = try {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        } catch (error: Throwable) {
            if (isCorruptCiphertextOrPermanentKeyLoss(error)) {
                quarantineFile(file)
            }
            return null
        }

        return try {
            val json = plain.decodeToString()
            when (val decoded = JsonInstant.decodeFromString(StoredSecret.serializer(), json)) {
                is StoredSecret.Password -> SshSecret.Password(decoded.password)
                is StoredSecret.PrivateKey -> SshSecret.PrivateKey(decoded.pem, decoded.passphrase)
            }
        } catch (_: Throwable) {
            quarantineFile(file)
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

    private fun quarantineFile(file: File) {
        if (!file.isFile) return
        val corrupt = File(file.parentFile, "${file.name}.corrupt")
        runCatching {
            Files.move(file.toPath(), corrupt.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun quarantineAllEncryptedFiles() {
        val children = secretsDir.listFiles() ?: return
        for (child in children) {
            if (child.isFile && child.name.endsWith(".enc")) {
                quarantineFile(child)
            }
        }
    }

    private fun isPermanentKeyInvalidation(error: Throwable): Boolean {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is UserNotAuthenticatedException) return false
            if (cur is KeyPermanentlyInvalidatedException || cur is UnrecoverableKeyException) return true
            cur = cur.cause
        }
        return false
    }

    private fun isCorruptCiphertextOrPermanentKeyLoss(error: Throwable): Boolean {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is UserNotAuthenticatedException) return false
            if (cur is AEADBadTagException || cur is BadPaddingException || cur is KeyPermanentlyInvalidatedException) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun secretFile(workspaceId: String): File {
        require(SAFE_ID.matches(workspaceId)) { "Invalid workspace id" }
        return File(secretsDir, "$workspaceId.enc")
    }

    private class AndroidKeyStoreSecretKeyProvider(
        private val alias: String = KEY_ALIAS,
    ) : SecretKeyProvider {
        override fun getExistingKey(): SecretKey? {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!ks.containsAlias(alias)) return null
            return ks.getKey(alias, null) as? SecretKey
        }

        override fun getOrCreateKey(): SecretKey {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(alias, null) as? SecretKey
            if (existing != null) return existing
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            return gen.generateKey()
        }

        override fun resetKey() {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias)
            }
        }
    }

    companion object {
        const val SECRETS_DIR_NAME = "workspace_remote_secrets"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "rikkihub_workspace_remote_secret_v1"
        private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FORMAT_VERSION: Byte = 1
        private const val IV_LENGTH_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
