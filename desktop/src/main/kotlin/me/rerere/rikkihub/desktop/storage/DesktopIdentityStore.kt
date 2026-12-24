package me.rerere.rikkihub.desktop.storage

import me.rerere.lansync.Identity
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.uuid.Uuid

/**
 * Manages this desktop host's persistent Ed25519 LAN sync [Identity].
 *
 * The private key is created atomically with `rw-------` (`0600`) permissions under
 * `<dataDir>/identity/private.pkcs8`, never stored in SQLite, and never exposed in logs or HTTP responses.
 */
class DesktopIdentityStore(dataDir: Path) {

    val identityDir: Path = dataDir.toAbsolutePath().normalize().resolve("identity")
    val privateKeyPath: Path = identityDir.resolve("private.pkcs8")
    val certificatePath: Path = identityDir.resolve("cert.der")

    private val lock = Any()

    @Volatile
    private var cached: Identity? = null

    val identity: Identity
        get() = loadOrCreate()

    val deviceId: String
        get() = loadOrCreate().deviceId.toString()

    fun loadOrCreate(): Identity {
        cached?.let { return it }
        return synchronized(lock) {
            cached?.let { return@synchronized it }
            val resolved = if (Files.isRegularFile(privateKeyPath) && Files.isRegularFile(certificatePath)) {
                tightenPrivateKeyPermissionsIfPosix()
                Identity.load(
                    privateKeyPkcs8 = Files.readAllBytes(privateKeyPath),
                    certificateDer = Files.readAllBytes(certificatePath),
                )
            } else {
                Files.createDirectories(identityDir)
                val generated = Identity.generate()
                writeAtomicallyWithMode(
                    target = privateKeyPath,
                    bytes = generated.privateKeyPkcs8(),
                    posixMode = "rw-------",
                )
                writeAtomicallyWithMode(
                    target = certificatePath,
                    bytes = generated.certificate.encoded,
                    posixMode = "rw-r--r--",
                )
                generated
            }
            cached = resolved
            resolved
        }
    }

    private fun tightenPrivateKeyPermissionsIfPosix() {
        runCatching {
            val desired = PosixFilePermissions.fromString("rw-------")
            if (Files.getPosixFilePermissions(privateKeyPath) != desired) {
                Files.setPosixFilePermissions(privateKeyPath, desired)
            }
        }
    }

    private fun writeAtomicallyWithMode(target: Path, bytes: ByteArray, posixMode: String) {
        val parent = target.parent
        Files.createDirectories(parent)
        val tmp = parent.resolve(".${target.fileName}.${Uuid.random()}.tmp")
        val perms = PosixFilePermissions.fromString(posixMode)
        try {
            try {
                Files.createFile(tmp, PosixFilePermissions.asFileAttribute(perms))
            } catch (_: UnsupportedOperationException) {
                Files.createFile(tmp)
            }
            Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { out ->
                out.write(bytes)
                out.flush()
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw t
        }
    }
}
