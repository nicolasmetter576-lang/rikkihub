package me.rerere.rikkihub.data.workspace

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Shared AndroidKeyStore AES-256-GCM framing, atomic file write, and corruption quarantine helper
 * for workspace credential stores (SSH and cloud sandbox keep separate Keystore aliases and directories).
 */
internal object WorkspaceSecretCrypto {
    const val ANDROID_KEYSTORE = "AndroidKeyStore"
    const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
    const val FORMAT_VERSION: Byte = 1
    const val IV_LENGTH_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = GCM_TAG_BITS / 8

    fun encryptWithSelfHeal(
        plain: ByteArray,
        getOrCreateKey: () -> SecretKey,
        resetKey: () -> Unit,
        secretsDir: File,
    ): ByteArray {
        fun encryptOnce(): ByteArray {
            val key = getOrCreateKey()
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
            resetKey()
            // All existing .enc files under this alias were encrypted with the invalidated key;
            // quarantine them so callers never falsely report hasSecret = true.
            quarantineAllEncryptedFiles(secretsDir)
            encryptOnce()
        }
    }

    fun decryptFile(
        file: File,
        getExistingKey: () -> SecretKey?,
    ): ByteArray? {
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
            getExistingKey()
        } catch (_: Throwable) {
            // Transient KeyStore/provider error or unreadable alias: preserve .enc and do not crash.
            return null
        } ?: run {
            quarantineFile(file)
            return null
        }

        return try {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(ciphertext)
        } catch (error: Throwable) {
            if (isCorruptCiphertextOrPermanentKeyLoss(error)) {
                quarantineFile(file)
            }
            null
        }
    }

    fun writeAtomically(secretsDir: File, target: File, payload: ByteArray) {
        secretsDir.mkdirs()
        val tmp = File(secretsDir, "${target.name}.tmp")
        try {
            tmp.writeBytes(payload)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (error: Throwable) {
            runCatching { if (tmp.exists()) tmp.delete() }
            throw error
        }
    }

    fun quarantineFile(file: File) {
        if (!file.isFile) return
        val corrupt = File(file.parentFile, "${file.name}.corrupt")
        runCatching {
            Files.move(file.toPath(), corrupt.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun quarantineAllEncryptedFiles(secretsDir: File) {
        val children = secretsDir.listFiles() ?: return
        for (child in children) {
            if (child.isFile && child.name.endsWith(".enc")) {
                quarantineFile(child)
            }
        }
    }

    fun isPermanentKeyInvalidation(error: Throwable): Boolean {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is UserNotAuthenticatedException) return false
            if (cur is KeyPermanentlyInvalidatedException || cur is UnrecoverableKeyException) return true
            cur = cur.cause
        }
        return false
    }

    fun isCorruptCiphertextOrPermanentKeyLoss(error: Throwable): Boolean {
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

    fun getExistingAndroidKey(alias: String): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(alias)) return null
        return ks.getKey(alias, null) as? SecretKey
    }

    fun getOrCreateAndroidKey(alias: String): SecretKey {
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

    fun resetAndroidKey(alias: String) {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(alias)) {
            ks.deleteEntry(alias)
        }
    }
}
