package me.rerere.workspace.ssh

import java.security.MessageDigest
import java.util.Base64

enum class SshAuthType {
    PASSWORD,
    PRIVATE_KEY,
    ;

    companion object {
        fun parse(raw: String?): SshAuthType = when (raw?.trim()?.uppercase()) {
            "PRIVATE_KEY", "KEY" -> PRIVATE_KEY
            else -> PASSWORD
        }
    }
}

enum class RemoteShellKind {
    POSIX,
    WINDOWS_CMD,
    WINDOWS_POWERSHELL,
    UNKNOWN,
}

data class SshEndpointConfig(
    val host: String,
    val port: Int = DEFAULT_SSH_PORT,
    val username: String,
    val authType: SshAuthType = SshAuthType.PASSWORD,
    val remotePath: String = "",
    val trustedFingerprint: String? = null,
) {
    init {
        require(host.isNotBlank()) { "SSH host is required" }
        require(port in 1..65535) { "SSH port must be in 1..65535" }
        require(username.isNotBlank()) { "SSH username is required" }
    }

    companion object {
        const val DEFAULT_SSH_PORT = 22
    }
}

sealed interface SshSecret {
    data class Password(val password: String) : SshSecret {
        override fun toString(): String = "Password(***)"
    }

    data class PrivateKey(
        val pem: String,
        val passphrase: String? = null,
    ) : SshSecret {
        override fun toString(): String = "PrivateKey(***)"
    }
}

/** Identity of a PC for sync baselines: another host, port, account or host key means another PC. */
internal fun sshEndpointKey(config: SshEndpointConfig): String =
    "${config.host.trim().lowercase()}:${config.port}:${config.username}:${config.trustedFingerprint.orEmpty()}"

data class SshTarget(
    val config: SshEndpointConfig,
    val secret: SshSecret,
    val isBookMode: Boolean = false,
)

data class SshDirectoryEntry(
    val name: String,
    val path: String,
)

data class SshProbeResult(
    val fingerprint: String,
    val keyType: String,
    val resolvedPath: String,
    val directories: List<SshDirectoryEntry>,
)

class SshHostKeyUntrustedException(
    val fingerprint: String,
    val keyType: String,
) : IllegalStateException("Host key not yet trusted: $fingerprint ($keyType)")

class SshHostKeyChangedException(
    val expectedFingerprint: String,
    val actualFingerprint: String,
    val keyType: String,
) : IllegalStateException(
    "Host key changed: expected $expectedFingerprint, got $actualFingerprint ($keyType)",
)

class SshAuthenticationException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

class SshOperationException(
    val reason: Reason,
    message: String,
    cause: Throwable? = null,
    /** True only when the error is a confirmed SSH/SFTP transport disconnect (not config eviction, permission, or local I/O). */
    val transportDisconnect: Boolean = false,
) : IllegalStateException(message, cause) {
    enum class Reason {
        CONNECTION_FAILED,
        CONFIGURATION_CHANGED,
        INVALID_PRIVATE_KEY,
        PATH_NOT_FOUND,
        NOT_A_DIRECTORY,
        PERMISSION_DENIED,
        SFTP_ERROR,
    }
}

class RemoteBookUninitializedException(
    message: String = "Remote book workspace is not initialized (.book/book.json missing)",
) : IllegalStateException(message)

fun sshHostKeyFingerprint(keyBytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(keyBytes)
    return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
}
