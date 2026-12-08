package me.rerere.rikkihub.data.lansync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import me.rerere.lansync.Identity
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * This install's LAN sync identity (Ed25519 key and certificate) in `noBackupFilesDir/lan_sync/identity.bin`,
 * encrypted with an AndroidKeyStore AES-256-GCM key like [me.rerere.rikkihub.data.workspace.WorkspaceRemoteSecretStore].
 * It never goes into backups: a restored database on another phone must not reuse this device ID.
 */
class LanSyncIdentityStore(
    private val file: File,
    private val key: () -> SecretKey = ::keystoreKey,
) {
    /** The stored identity, or null when there is none or it can no longer be read (then a new one is made). */
    @Synchronized
    fun load(): Identity? = runCatching {
        val payload = file.readBytes()
        require(payload[0] == FORMAT_VERSION)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, payload, 1, IV_BYTES))
        val plain = ByteBuffer.wrap(cipher.doFinal(payload, 1 + IV_BYTES, payload.size - 1 - IV_BYTES))
        val privateKey = ByteArray(plain.int).also(plain::get)
        val certificate = ByteArray(plain.remaining()).also(plain::get)
        Identity.load(privateKey, certificate)
    }.getOrNull()

    @Synchronized
    fun create(): Identity {
        val identity = Identity.generate()
        val privateKey = identity.privateKeyPkcs8()
        val certificate = identity.certificate.encoded
        val plain = ByteBuffer.allocate(4 + privateKey.size + certificate.size).putInt(privateKey.size).put(privateKey).put(certificate).array()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(plain)
        plain.fill(0)
        privateKey.fill(0)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(byteArrayOf(FORMAT_VERSION) + cipher.iv + encrypted)
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return identity
    }

    private companion object {
        const val FORMAT_VERSION: Byte = 1
        const val IV_BYTES = 12
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_ALIAS = "rikkihub_lan_sync_identity_v1"

        fun keystoreKey(): SecretKey {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
            }.generateKey()
        }
    }
}
