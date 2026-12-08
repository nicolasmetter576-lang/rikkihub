package me.rerere.workspace.ssh

import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Per-workspace SSH/SFTP connection pool with TOFU host-key verification and idle eviction.
 *
 * - Rejects untrusted/changed host keys inside KEX before any credentials leave the phone.
 * - Uses BouncyCastle-backed JSch algorithm implementations when available (API 26+ Ed25519/X25519).
 * - Disconnects idle sessions after [idleTimeoutMs] once no PTY/subprocess/SFTP handle is active.
 */
class SshConnectionPool(
    private val targetProvider: (root: String) -> SshTarget?,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
) {
    internal class OpenedChannel<C : Channel>(
        val channel: C,
        val target: SshTarget,
        val shellKind: RemoteShellKind,
        private val connectFn: () -> Unit,
        private val releaseFn: () -> Unit,
    ) {
        fun connect() = connectFn()
        fun release() = releaseFn()
    }

    private class PoolEntry(
        val target: SshTarget,
        val session: Session,
        val generation: Pair<Long, Long>,
        var activeHandles: Int = 0,
    ) {
        val idleSftp = ArrayDeque<ChannelSftp>()
        val shellDetectLock = Any()
        @Volatile
        var remoteShellKind: RemoteShellKind? = null
        var lastUsedAtMs: Long = System.currentTimeMillis()
        var closed: Boolean = false
    }

    private data class ClaimedResources(
        val session: Session,
        val idleSftp: List<ChannelSftp>,
    )

    // Lock ordering: connectLocks[root] -> stateLock (never reverse).
    // Never perform network, Room, KeyStore, or blocking disconnect I/O while holding stateLock.
    private val stateLock = Any()
    private val entries = HashMap<String, PoolEntry>()
    private val rootGenerations = HashMap<String, Long>()
    private var poolGeneration: Long = 0L
    private val connectLocks = ConcurrentHashMap<String, Any>()
    private var reaperScheduler: ScheduledExecutorService? = null
    private var reaperFuture: ScheduledFuture<*>? = null

    fun requireTarget(root: String): SshTarget =
        targetProvider(root) ?: throw IllegalStateException("Remote workspace is not configured: $root")

    fun <T> withSftp(root: String, block: (ChannelSftp, SshTarget) -> T): T {
        val entry = acquireHandle(root)
        var sftp: ChannelSftp? = null
        var broken = false
        var evictSession = false
        try {
            sftp = openOrReuseSftp(root, entry)
            return block(sftp, entry.target)
        } catch (t: Throwable) {
            val configChanged = synchronized(stateLock) { generationLocked(root) != entry.generation }
            evictSession = isSessionLevelFailure(entry.session, t)
            broken = evictSession || sftp == null || !sftp.isConnected || sftp.isClosed || t is JSchException
            throw normalizeWithSftpError(t, entry.session, configChanged)
        } finally {
            val channel = sftp
            if (channel != null) {
                returnSftpAndRelease(entry, channel, broken)
            } else {
                releaseHandle(entry)
            }
            if (evictSession) {
                invalidateEntry(root, entry)
            }
        }
    }

    internal fun detectRemoteShell(root: String): RemoteShellKind {
        val entry = acquireHandle(root)
        return try {
            detectRemoteShellForEntry(root, entry)
        } finally {
            releaseHandle(entry)
        }
    }

    private fun detectRemoteShellForEntry(root: String, entry: PoolEntry): RemoteShellKind {
        if (!SshRemotePaths.isWindowsDrivePath(entry.target.config.remotePath)) {
            return RemoteShellKind.POSIX
        }
        entry.remoteShellKind?.let { return it }
        synchronized(entry.shellDetectLock) {
            entry.remoteShellKind?.let { return it }
            val detected = probeEntryShellKind(root, entry)
            if (detected != RemoteShellKind.UNKNOWN) {
                entry.remoteShellKind = detected
            }
            return detected
        }
    }

    private fun probeEntryShellKind(root: String, entry: PoolEntry): RemoteShellKind {
        val channel = try {
            entry.session.openChannel("exec") as ChannelExec
        } catch (t: Throwable) {
            if (isSessionLevelFailure(entry.session, t)) invalidateEntry(root, entry)
            return RemoteShellKind.UNKNOWN
        }
        try {
            channel.setPty(false)
            channel.setCommand(SHELL_PROBE_COMMAND)
            val stdout = channel.inputStream
            val stderr = channel.errStream
            channel.connect(minOf(connectTimeoutMs, SHELL_PROBE_TIMEOUT_MS))
            val outBuf = java.io.ByteArrayOutputStream()
            val outThread = kotlin.concurrent.thread(name = "ssh-shell-probe-out", isDaemon = true) {
                runCatching {
                    val buf = ByteArray(1024)
                    var total = 0
                    while (total < MAX_SHELL_PROBE_BYTES) {
                        val n = stdout.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            val keep = minOf(n, MAX_SHELL_PROBE_BYTES - total)
                            outBuf.write(buf, 0, keep)
                            total += keep
                        }
                    }
                }
            }
            val errThread = kotlin.concurrent.thread(name = "ssh-shell-probe-err", isDaemon = true) {
                runCatching {
                    val buf = ByteArray(1024)
                    var total = 0
                    while (total < MAX_SHELL_PROBE_BYTES) {
                        val n = stderr.read(buf)
                        if (n < 0) break
                        total += n
                    }
                }
            }
            val deadline = System.currentTimeMillis() + SHELL_PROBE_TIMEOUT_MS
            while (channel.isConnected && !channel.isClosed && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            if (!channel.isClosed) {
                runCatching { channel.disconnect() }
            }
            outThread.join(500)
            errThread.join(500)
            val text = outBuf.toString(StandardCharsets.UTF_8.name())
            return parseRemoteShellProbeOutput(text)
        } catch (t: Throwable) {
            if (isSessionLevelFailure(entry.session, t)) invalidateEntry(root, entry)
            return RemoteShellKind.UNKNOWN
        } finally {
            runCatching { channel.disconnect() }
        }
    }

    internal fun openShellChannel(root: String): OpenedChannel<ChannelShell> {
        val entry = acquireHandle(root)
        val shellKind = try {
            detectRemoteShellForEntry(root, entry)
        } catch (t: Throwable) {
            releaseHandle(entry)
            throw normalizeEntryError(root, entry, t)
        }
        val channel = try {
            entry.session.openChannel("shell") as ChannelShell
        } catch (t: Throwable) {
            val evictSession = isSessionLevelFailure(entry.session, t)
            releaseHandle(entry)
            if (evictSession) invalidateEntry(root, entry)
            throw normalizeEntryError(root, entry, t)
        }
        return OpenedChannel(
            channel = channel,
            target = entry.target,
            shellKind = shellKind,
            connectFn = { connectChannel(root, entry, channel) },
            releaseFn = { releaseHandle(entry) },
        )
    }

    internal fun openExecChannel(root: String): OpenedChannel<ChannelExec> {
        val entry = acquireHandle(root)
        val shellKind = try {
            detectRemoteShellForEntry(root, entry)
        } catch (t: Throwable) {
            releaseHandle(entry)
            throw normalizeEntryError(root, entry, t)
        }
        val channel = try {
            entry.session.openChannel("exec") as ChannelExec
        } catch (t: Throwable) {
            val evictSession = isSessionLevelFailure(entry.session, t)
            releaseHandle(entry)
            if (evictSession) invalidateEntry(root, entry)
            throw normalizeEntryError(root, entry, t)
        }
        return OpenedChannel(
            channel = channel,
            target = entry.target,
            shellKind = shellKind,
            connectFn = { connectChannel(root, entry, channel) },
            releaseFn = { releaseHandle(entry) },
        )
    }

    private fun connectChannel(root: String, entry: PoolEntry, channel: Channel) {
        try {
            channel.connect(connectTimeoutMs)
        } catch (t: Throwable) {
            if (isSessionLevelFailure(entry.session, t)) {
                invalidateEntry(root, entry)
            }
            throw normalizeEntryError(root, entry, t)
        }
    }

    fun probeAndBrowse(
        config: SshEndpointConfig,
        secret: SshSecret,
        acceptNewHostKey: Boolean,
        browsePath: String? = null,
    ): SshProbeResult {
        val opened = connectSession(config, secret, acceptUntrusted = acceptNewHostKey)
        try {
            val sftp = try {
                (opened.session.openChannel("sftp") as ChannelSftp).also {
                    it.connect(connectTimeoutMs)
                }
            } catch (e: JSchException) {
                throw SshOperationException(
                    SshOperationException.Reason.CONNECTION_FAILED,
                    summarizeConnectError(e),
                    e,
                )
            }
            try {
                val targetPath = resolveBrowsePath(sftp, browsePath ?: config.remotePath)
                val targetAttrs = sftp.stat(SshRemotePaths.sftpLiteral(targetPath))
                if (!targetAttrs.isDir) {
                    throw SshOperationException(
                        SshOperationException.Reason.NOT_A_DIRECTORY,
                        "Remote path is not a directory",
                    )
                }
                @Suppress("UNCHECKED_CAST")
                val rawEntries = sftp.ls(SshRemotePaths.sftpLiteral(targetPath)) as java.util.Vector<ChannelSftp.LsEntry>
                val dirs = rawEntries
                    .asSequence()
                    .filter { it.filename != "." && it.filename != ".." }
                    .filter { entry ->
                        val attrs = entry.attrs
                        attrs.isDir || (attrs.isLink && isRemoteDir(sftp, joinPosixOrWindows(targetPath, entry.filename)))
                    }
                    .sortedBy { it.filename.lowercase() }
                    .take(MAX_BROWSE_DIRS)
                    .map { entry ->
                        SshDirectoryEntry(
                            name = entry.filename,
                            path = joinPosixOrWindows(targetPath, entry.filename),
                        )
                    }
                    .toList()
                return SshProbeResult(
                    fingerprint = opened.fingerprint,
                    keyType = opened.keyType,
                    resolvedPath = targetPath,
                    directories = dirs,
                )
            } catch (e: SftpException) {
                throw mapSftpException(e)
            } catch (e: JSchException) {
                throw SshOperationException(
                    SshOperationException.Reason.CONNECTION_FAILED,
                    summarizeConnectError(e),
                    e,
                )
            } finally {
                runCatching { sftp.disconnect() }
            }
        } finally {
            runCatching { opened.session.disconnect() }
        }
    }

    /**
     * Runs [block] on a one-off session to [target], outside the pool: for whole-folder transfers of a workspace that is
     * not (or no longer) bound to the PC, so [targetProvider] cannot resolve it. The pinned fingerprint must match.
     */
    internal fun <T> withDetachedSftp(target: SshTarget, block: (ChannelSftp, SshTarget) -> T): T {
        val opened = connectSession(target.config, target.secret, acceptUntrusted = false)
        try {
            val sftp = try {
                (opened.session.openChannel("sftp") as ChannelSftp).also { it.connect(connectTimeoutMs) }
            } catch (e: JSchException) {
                throw normalizeWithSftpError(e, opened.session, configChanged = false)
            }
            try {
                return block(sftp, target)
            } catch (t: Throwable) {
                throw normalizeWithSftpError(t, opened.session, configChanged = false)
            } finally {
                runCatching { sftp.disconnect() }
            }
        } finally {
            runCatching { opened.session.disconnect() }
        }
    }

    fun evict(root: String) {
        val claimed = synchronized(stateLock) {
            rootGenerations[root] = (rootGenerations[root] ?: 0L) + 1L
            val removed = entries.remove(root)
            stopReaperIfEmptyLocked()
            removed?.let(::claimCloseLocked)
        }
        claimed?.let(::disconnectClaimed)
    }

    fun closeAll() {
        val (claimedList, schedulerToClose) = synchronized(stateLock) {
            poolGeneration++
            for (root in rootGenerations.keys.toList()) {
                rootGenerations[root] = (rootGenerations[root] ?: 0L) + 1L
            }
            val claimed = entries.values.mapNotNull(::claimCloseLocked)
            entries.clear()
            reaperFuture?.cancel(false)
            reaperFuture = null
            val sched = reaperScheduler
            reaperScheduler = null
            claimed to sched
        }
        claimedList.forEach(::disconnectClaimed)
        runCatching { schedulerToClose?.shutdownNow() }
    }

    private fun generationLocked(root: String): Pair<Long, Long> =
        poolGeneration to (rootGenerations[root] ?: 0L)

    private fun acquireHandle(root: String): PoolEntry {
        val genBefore = synchronized(stateLock) { generationLocked(root) }
        val target = requireTarget(root)

        // Fast path: reuse an active session without taking connectLock.
        synchronized(stateLock) {
            val existing = entries[root]
            if (existing != null && !existing.closed && existing.session.isConnected && existing.target == target &&
                generationLocked(root) == genBefore
            ) {
                existing.activeHandles++
                existing.lastUsedAtMs = System.currentTimeMillis()
                return existing
            }
        }

        // Slow path: serialize concurrent connects for the same workspace root.
        val connectLock = connectLocks.computeIfAbsent(root) { Any() }
        synchronized(connectLock) {
            val slowGenBefore = synchronized(stateLock) { generationLocked(root) }
            val freshTarget = requireTarget(root)
            var staleToClose: ClaimedResources? = null
            synchronized(stateLock) {
                val existing = entries[root]
                if (existing != null) {
                    if (!existing.closed && existing.session.isConnected && existing.target == freshTarget &&
                        generationLocked(root) == slowGenBefore
                    ) {
                        existing.activeHandles++
                        existing.lastUsedAtMs = System.currentTimeMillis()
                        return existing
                    }
                    entries.remove(root)
                    staleToClose = claimCloseLocked(existing)
                }
            }
            staleToClose?.let(::disconnectClaimed)

            val opened = connectSession(freshTarget.config, freshTarget.secret, acceptUntrusted = false)
            var replacedToClose: ClaimedResources? = null
            val published = synchronized(stateLock) {
                if (generationLocked(root) != slowGenBefore) {
                    null
                } else {
                    val created = PoolEntry(freshTarget, opened.session, slowGenBefore, activeHandles = 1)
                    val prev = entries.put(root, created)
                    if (prev != null) replacedToClose = claimCloseLocked(prev)
                    ensureReaperRunningLocked()
                    created
                }
            }
            replacedToClose?.let(::disconnectClaimed)
            if (published == null) {
                runCatching { opened.session.disconnect() }
                throw SshOperationException(
                    SshOperationException.Reason.CONFIGURATION_CHANGED,
                    "SSH configuration changed while connecting",
                    transportDisconnect = false,
                )
            }
            return published
        }
    }

    private fun openOrReuseSftp(root: String, entry: PoolEntry): ChannelSftp {
        while (true) {
            val cached = synchronized(stateLock) {
                val configChanged = generationLocked(root) != entry.generation
                if (entry.closed && configChanged) {
                    throw SshOperationException(
                        SshOperationException.Reason.CONFIGURATION_CHANGED,
                        "SSH configuration changed",
                        transportDisconnect = false,
                    )
                }
                if (entry.closed || !entry.session.isConnected) {
                    throw SshOperationException(
                        SshOperationException.Reason.CONNECTION_FAILED,
                        "SSH session is closed",
                        transportDisconnect = !configChanged && !entry.session.isConnected,
                    )
                }
                entry.idleSftp.removeFirstOrNull()
            } ?: break
            if (cached.isConnected && !cached.isClosed) {
                return cached
            }
            runCatching { cached.disconnect() }
        }
        val channel = entry.session.openChannel("sftp") as ChannelSftp
        channel.connect(connectTimeoutMs)
        return channel
    }

    private fun returnSftpAndRelease(entry: PoolEntry, sftp: ChannelSftp, broken: Boolean) {
        val shouldDisconnect = synchronized(stateLock) {
            if (entry.activeHandles > 0) entry.activeHandles--
            entry.lastUsedAtMs = System.currentTimeMillis()
            val cacheable = !broken && !entry.closed && entry.session.isConnected &&
                sftp.isConnected && !sftp.isClosed && entry.idleSftp.size < MAX_IDLE_SFTP_CHANNELS
            if (cacheable) {
                entry.idleSftp.addLast(sftp)
                false
            } else {
                true
            }
        }
        if (shouldDisconnect) {
            runCatching { sftp.disconnect() }
        }
    }

    private fun releaseHandle(entry: PoolEntry) {
        synchronized(stateLock) {
            if (entry.activeHandles > 0) entry.activeHandles--
            entry.lastUsedAtMs = System.currentTimeMillis()
        }
    }

    private fun invalidateEntry(root: String, entry: PoolEntry) {
        val claimed = synchronized(stateLock) {
            if (entries[root] === entry) {
                entries.remove(root)
                stopReaperIfEmptyLocked()
            }
            claimCloseLocked(entry)
        }
        claimed?.let(::disconnectClaimed)
    }

    private fun claimCloseLocked(entry: PoolEntry): ClaimedResources? {
        if (entry.closed) return null
        entry.closed = true
        val channels = entry.idleSftp.toList()
        entry.idleSftp.clear()
        return ClaimedResources(entry.session, channels)
    }

    private fun disconnectClaimed(claimed: ClaimedResources) {
        for (sftp in claimed.idleSftp) {
            runCatching { sftp.disconnect() }
        }
        runCatching { claimed.session.disconnect() }
    }

    private fun ensureReaperRunningLocked() {
        if (idleTimeoutMs <= 0L || reaperFuture != null) return
        val scheduler = reaperScheduler ?: Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "ssh-pool-reaper").apply { isDaemon = true }
        }.also { reaperScheduler = it }
        val interval = (idleTimeoutMs / 4L).coerceIn(1_000L, 15_000L)
        reaperFuture = scheduler.scheduleWithFixedDelay(
            { reapIdleEntries() },
            interval,
            interval,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun reapIdleEntries() {
        val now = System.currentTimeMillis()
        val claimedList = synchronized(stateLock) {
            val toClose = mutableListOf<ClaimedResources>()
            val iter = entries.entries.iterator()
            while (iter.hasNext()) {
                val (_, entry) = iter.next()
                val shouldEvict = entry.closed || !entry.session.isConnected ||
                    (entry.activeHandles == 0 && (now - entry.lastUsedAtMs) >= idleTimeoutMs)
                if (shouldEvict) {
                    iter.remove()
                    claimCloseLocked(entry)?.let(toClose::add)
                }
            }
            stopReaperIfEmptyLocked()
            toClose
        }
        claimedList.forEach(::disconnectClaimed)
    }

    private fun stopReaperIfEmptyLocked() {
        if (entries.isEmpty()) {
            reaperFuture?.cancel(false)
            reaperFuture = null
        }
    }

    private data class OpenedSession(
        val session: Session,
        val fingerprint: String,
        val keyType: String,
    )

    private fun connectSession(
        config: SshEndpointConfig,
        secret: SshSecret,
        acceptUntrusted: Boolean,
    ): OpenedSession {
        val jsch = JSch()
        configureAlgorithms(jsch)

        var observedFingerprint: String? = null
        var observedKeyType: String? = null
        var rejectedException: IllegalStateException? = null

        jsch.hostKeyRepository = object : HostKeyRepository {
            override fun check(host: String?, key: ByteArray): Int {
                val actualFp = sshHostKeyFingerprint(key)
                val keyType = runCatching { HostKey(host ?: config.host, key).type }.getOrDefault("unknown")
                val expected = config.trustedFingerprint?.takeIf { it.isNotBlank() }
                return when {
                    expected == null && !acceptUntrusted -> {
                        rejectedException = SshHostKeyUntrustedException(actualFp, keyType)
                        HostKeyRepository.NOT_INCLUDED
                    }
                    expected != null && expected != actualFp -> {
                        rejectedException = SshHostKeyChangedException(expected, actualFp, keyType)
                        HostKeyRepository.CHANGED
                    }
                    else -> {
                        observedFingerprint = actualFp
                        observedKeyType = keyType
                        HostKeyRepository.OK
                    }
                }
            }

            override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
            override fun remove(host: String?, type: String?) = Unit
            override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
            override fun getKnownHostsRepositoryID(): String = "rikkihub-tofu"
            override fun getHostKey(): Array<HostKey> = emptyArray()
            override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
        }

        when (secret) {
            is SshSecret.Password -> Unit
            is SshSecret.PrivateKey -> {
                val keyBytes = secret.pem.toByteArray(StandardCharsets.UTF_8)
                val passBytes = secret.passphrase?.takeIf { it.isNotEmpty() }?.toByteArray(StandardCharsets.UTF_8)
                try {
                    jsch.addIdentity("rikkihub-key", keyBytes, null, passBytes)
                } catch (e: JSchException) {
                    val converted = convertPkcs8Ed25519ToOpenSsh(secret.pem)
                        ?: throw SshOperationException(
                            SshOperationException.Reason.INVALID_PRIVATE_KEY,
                            "Invalid SSH private key or passphrase",
                            e,
                        )
                    try {
                        jsch.addIdentity("rikkihub-key", converted.toByteArray(StandardCharsets.UTF_8), null, null)
                    } catch (e2: JSchException) {
                        throw SshOperationException(
                            SshOperationException.Reason.INVALID_PRIVATE_KEY,
                            "Invalid SSH private key or passphrase",
                            e2,
                        )
                    }
                }
            }
        }

        val session = jsch.getSession(config.username, config.host, config.port)
        val props = Properties().apply {
            put("StrictHostKeyChecking", "yes")
            put(
                "PreferredAuthentications",
                when (secret) {
                    is SshSecret.Password -> "password,keyboard-interactive"
                    is SshSecret.PrivateKey -> "publickey"
                },
            )
            put("MaxAuthTries", "2")
        }
        session.setConfig(props)
        session.setServerAliveInterval(SERVER_ALIVE_INTERVAL_MS)
        session.setServerAliveCountMax(3)
        when (secret) {
            is SshSecret.Password -> {
                // Deliver credentials strictly via UserInfo + UIKeyboardInteractive (never session.setPassword)
                // so keyboard-interactive PAM prompts and retry counts are controlled in one place.
                var plainPasswordSent = false
                var kiPasswordSent = false
                session.userInfo = object : UserInfo, UIKeyboardInteractive {
                    override fun getPassphrase(): String? = null
                    override fun getPassword(): String = secret.password
                    override fun promptPassword(message: String?): Boolean {
                        if (plainPasswordSent) return false
                        plainPasswordSent = true
                        return true
                    }
                    override fun promptPassphrase(message: String?): Boolean = false
                    override fun promptYesNo(message: String?): Boolean = false
                    override fun showMessage(message: String?) = Unit
                    override fun promptKeyboardInteractive(
                        destination: String?,
                        name: String?,
                        instruction: String?,
                        prompt: Array<out String>?,
                        echo: BooleanArray?,
                    ): Array<String>? {
                        if (prompt.isNullOrEmpty()) return emptyArray()
                        if (kiPasswordSent) return null
                        if (prompt.size != 1 || echo == null || echo.size != 1 || echo[0]) return null
                        if (isUnsupportedInteractivePrompt(prompt[0])) return null
                        kiPasswordSent = true
                        return arrayOf(secret.password)
                    }
                }
            }
            is SshSecret.PrivateKey -> {
                session.userInfo = object : UserInfo {
                    override fun getPassphrase(): String? = secret.passphrase
                    override fun getPassword(): String? = null
                    override fun promptPassword(message: String?): Boolean = false
                    override fun promptPassphrase(message: String?): Boolean = secret.passphrase != null
                    override fun promptYesNo(message: String?): Boolean = false
                    override fun showMessage(message: String?) = Unit
                }
            }
        }

        try {
            session.connect(connectTimeoutMs)
        } catch (error: JSchException) {
            runCatching { session.disconnect() }
            rejectedException?.let { throw it }
            val msg = error.message.orEmpty()
            if (msg.contains("Auth fail", ignoreCase = true) ||
                msg.contains("USERAUTH", ignoreCase = true) ||
                msg.contains("Auth cancel", ignoreCase = true)
            ) {
                throw SshAuthenticationException("SSH authentication failed: ${config.username}@${config.host}", error)
            }
            throw SshOperationException(
                SshOperationException.Reason.CONNECTION_FAILED,
                summarizeConnectError(error),
                error,
                transportDisconnect = isConfirmedTransportJSchException(error),
            )
        }

        val fp = observedFingerprint
            ?: session.hostKey?.key?.let { b64 ->
                runCatching { sshHostKeyFingerprint(java.util.Base64.getDecoder().decode(b64)) }.getOrNull()
            }
            ?: throw SshHostKeyUntrustedException("unknown", "unknown")
        val kt = observedKeyType ?: session.hostKey?.type ?: "unknown"
        return OpenedSession(session, fp, kt)
    }

    private fun resolveBrowsePath(sftp: ChannelSftp, rawPath: String): String {
        val trimmed = rawPath.trim().replace('\\', '/')
        val candidate = when {
            trimmed.isEmpty() || trimmed == "~" -> {
                val home = sftp.home.ifBlank { "/" }
                SshRemotePaths.toSftpPath(SshRemotePaths.normalizeRemoteBase(home))
            }
            trimmed.startsWith("~/") -> {
                val home = SshRemotePaths.toSftpPath(SshRemotePaths.normalizeRemoteBase(sftp.home.ifBlank { "/" }))
                val sub = trimmed.removePrefix("~/").trim('/')
                if (sub.isEmpty()) home else SshRemotePaths.joinRemote(home, sub)
            }
            else -> SshRemotePaths.toSftpPath(trimmed)
        }
        val resolved = sftp.realpath(candidate).ifBlank { candidate }
        return SshRemotePaths.toSftpPath(SshRemotePaths.normalizeRemoteBase(resolved))
    }

    private fun isRemoteDir(sftp: ChannelSftp, path: String): Boolean =
        runCatching { sftp.stat(SshRemotePaths.sftpLiteral(path)).isDir }.getOrDefault(false)

    private fun joinPosixOrWindows(base: String, name: String): String {
        val cleanBase = base.trimEnd('/')
        return if (cleanBase.isEmpty()) "/$name" else "$cleanBase/$name"
    }

    private fun convertPkcs8Ed25519ToOpenSsh(pem: String): String? {
        if (!pem.contains("BEGIN PRIVATE KEY")) return null
        val body = pem
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace(Regex("\\s+"), "")
        val der = runCatching { java.util.Base64.getDecoder().decode(body) }.getOrNull() ?: return null
        val prefix = byteArrayOf(0x06, 0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20)
        var offset = -1
        for (i in 0..(der.size - prefix.size - 32)) {
            var matched = true
            for (j in prefix.indices) {
                if (der[i + j] != prefix[j]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                offset = i + prefix.size
                break
            }
        }
        if (offset < 0 || offset + 32 > der.size) return null
        val seed = der.copyOfRange(offset, offset + 32)
        val blob = runCatching {
            org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil.encodePrivateKey(
                org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters(seed, 0),
            )
        }.getOrNull() ?: return null
        val b64 = java.util.Base64.getMimeEncoder(70, "\n".toByteArray()).encodeToString(blob)
        return "-----BEGIN OPENSSH PRIVATE KEY-----\n$b64\n-----END OPENSSH PRIVATE KEY-----\n"
    }

    private fun isSessionLevelFailure(session: Session, error: Throwable): Boolean {
        if (!session.isConnected) return true
        return when (error) {
            is SftpException -> error.id == ChannelSftp.SSH_FX_NO_CONNECTION ||
                error.id == ChannelSftp.SSH_FX_CONNECTION_LOST
            is JSchException -> {
                val msg = error.message.orEmpty()
                msg.contains("session is down", ignoreCase = true) ||
                    msg.contains("Packet corrupt", ignoreCase = true) ||
                    msg.contains("connection is closed", ignoreCase = true) ||
                    error.cause is IOException
            }
            else -> false
        }
    }

    private fun isConfirmedTransportJSchException(error: JSchException): Boolean {
        var cur: Throwable? = error.cause
        while (cur != null) {
            if (cur is IOException) return true
            cur = cur.cause
        }
        val msg = error.message.orEmpty().lowercase()
        return msg.contains("timeout") ||
            msg.contains("connection refused") ||
            msg.contains("connection reset") ||
            msg.contains("connection is closed") ||
            msg.contains("session is down") ||
            msg.contains("packet corrupt") ||
            msg.contains("network is unreachable") ||
            msg.contains("no route to host") ||
            msg.contains("unknownhost") ||
            msg.contains("socket")
    }

    private fun normalizeEntryError(root: String, entry: PoolEntry, error: Throwable): Throwable {
        val configChanged = synchronized(stateLock) { generationLocked(root) != entry.generation }
        return normalizeWithSftpError(error, entry.session, configChanged)
    }

    private fun normalizeWithSftpError(error: Throwable, session: Session, configChanged: Boolean): Throwable {
        if (configChanged && (
                error is JSchException ||
                    error is SftpException ||
                    error is IOException ||
                    (error is SshOperationException && error.reason == SshOperationException.Reason.CONNECTION_FAILED)
                )
        ) {
            return SshOperationException(
                SshOperationException.Reason.CONFIGURATION_CHANGED,
                "SSH configuration changed during SFTP operation",
                error,
                transportDisconnect = false,
            )
        }
        val sessionDropped = !configChanged && !session.isConnected
        return when (error) {
            is SftpException -> mapSftpException(error, sessionDropped = sessionDropped)
            is JSchException -> SshOperationException(
                SshOperationException.Reason.CONNECTION_FAILED,
                summarizeConnectError(error),
                error,
                transportDisconnect = sessionDropped || (!configChanged && isConfirmedTransportJSchException(error)),
            )
            else -> error
        }
    }

    private fun mapSftpException(error: SftpException, sessionDropped: Boolean = false): SshOperationException = when (error.id) {
        ChannelSftp.SSH_FX_NO_SUCH_FILE -> SshOperationException(
            SshOperationException.Reason.PATH_NOT_FOUND,
            "Remote path not found",
            error,
        )
        ChannelSftp.SSH_FX_PERMISSION_DENIED -> SshOperationException(
            SshOperationException.Reason.PERMISSION_DENIED,
            "Permission denied for remote path",
            error,
        )
        ChannelSftp.SSH_FX_NO_CONNECTION, ChannelSftp.SSH_FX_CONNECTION_LOST -> SshOperationException(
            SshOperationException.Reason.CONNECTION_FAILED,
            "SSH connection lost",
            error,
            transportDisconnect = true,
        )
        ChannelSftp.SSH_FX_FAILURE -> if (sessionDropped) {
            SshOperationException(
                SshOperationException.Reason.CONNECTION_FAILED,
                "SSH connection lost",
                error,
                transportDisconnect = true,
            )
        } else {
            SshOperationException(
                SshOperationException.Reason.SFTP_ERROR,
                "Remote SFTP operation failed",
                error,
            )
        }
        else -> SshOperationException(
            SshOperationException.Reason.SFTP_ERROR,
            "Remote SFTP operation failed",
            error,
        )
    }

    private fun summarizeConnectError(error: Throwable): String {
        var cur: Throwable? = error
        while (cur != null) {
            when (cur) {
                is SocketTimeoutException -> return "SSH connection timed out"
                is UnknownHostException -> return "SSH host could not be resolved"
                is ConnectException -> return "SSH connection refused"
                is NoRouteToHostException -> return "SSH host is unreachable"
            }
            cur = cur.cause
        }
        val msg = error.message.orEmpty()
        return when {
            msg.contains("timeout", ignoreCase = true) -> "SSH connection timed out"
            msg.contains("UnknownHost", ignoreCase = true) -> "SSH host could not be resolved"
            msg.contains("Connection refused", ignoreCase = true) -> "SSH connection refused"
            msg.contains("invalid privatekey", ignoreCase = true) -> "Invalid SSH private key or passphrase"
            else -> "SSH connection failed"
        }
    }

    private fun isUnsupportedInteractivePrompt(prompt: String): Boolean {
        val lower = prompt.lowercase()
        return UNSUPPORTED_KI_PROMPT_TOKENS.any { token -> token in lower }
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 60_000L
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        private const val SERVER_ALIVE_INTERVAL_MS = 15_000
        private const val MAX_IDLE_SFTP_CHANNELS = 2
        private const val MAX_BROWSE_DIRS = 500
        private const val SHELL_PROBE_TIMEOUT_MS = 5_000
        private const val MAX_SHELL_PROBE_BYTES = 4_096
        private const val SHELL_PROBE_COMMAND = "echo RIKKI_CMD:%COMSPEC% RIKKI_PS:\$PSVersionTable"

        internal fun parseRemoteShellProbeOutput(output: String): RemoteShellKind {
            // PowerShell Write-Output often prints each token on its own line; parse tokens individually.
            val tokens = output.lineSequence()
                .flatMap { it.trim().split(Regex("\\s+")).asSequence() }
                .filter { it.isNotEmpty() }
                .toList()
            val psVal = tokens.firstOrNull { it.startsWith("RIKKI_PS:") }?.removePrefix("RIKKI_PS:")
            val cmdVal = tokens.firstOrNull { it.startsWith("RIKKI_CMD:") }?.removePrefix("RIKKI_CMD:")
            if (psVal != null && psVal.isNotEmpty() && psVal != "\$PSVersionTable") {
                return RemoteShellKind.WINDOWS_POWERSHELL
            }
            if (cmdVal != null && cmdVal.isNotEmpty() && !cmdVal.startsWith("%COMSPEC%", ignoreCase = true)) {
                return RemoteShellKind.WINDOWS_CMD
            }
            if (cmdVal != null && cmdVal.equals("%COMSPEC%", ignoreCase = true) && psVal != null && psVal.isEmpty()) {
                return RemoteShellKind.POSIX
            }
            return RemoteShellKind.UNKNOWN
        }
        private val UNSUPPORTED_KI_PROMPT_TOKENS = listOf(
            "new password", "retype", "confirm", "verification", "one-time", "otp",
            "authenticator", "2fa", "token", "duo", "passcode", "验证码", "动态码", "动态口令", "新密码",
        )

        private fun configureAlgorithms(jsch: JSch) {
            fun classExists(name: String): Boolean =
                runCatching { Class.forName(name, false, SshConnectionPool::class.java.classLoader) }.isSuccess

            if (classExists("com.jcraft.jsch.bc.SignatureEd25519") &&
                classExists("org.bouncycastle.crypto.params.Ed25519PublicKeyParameters")
            ) {
                JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
            }
            if (classExists("com.jcraft.jsch.bc.SignatureEd448") &&
                classExists("org.bouncycastle.crypto.params.Ed448PublicKeyParameters")
            ) {
                JSch.setConfig("ssh-ed448", "com.jcraft.jsch.bc.SignatureEd448")
            }
            if (classExists("com.jcraft.jsch.bc.XDH") &&
                classExists("org.bouncycastle.crypto.agreement.X25519Agreement")
            ) {
                JSch.setConfig("xdh", "com.jcraft.jsch.bc.XDH")
            }
            if (classExists("com.jcraft.jsch.bc.ChaCha20Poly1305")) {
                JSch.setConfig("chacha20-poly1305@openssh.com", "com.jcraft.jsch.bc.ChaCha20Poly1305")
            }
        }
    }
}
