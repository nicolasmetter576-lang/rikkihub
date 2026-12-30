package me.rerere.workspace

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.serialization.Serializable
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.NoSuchFileException

/**
 * Immutable host-side process identity captured when a PRoot background command is spawned.
 *
 * Upper layers persist this into `operation_receipts` so cold-start recovery can prove ownership
 * via `(pid, /proc/<pid>/stat starttime, uid, /proc/<pid>/cmdline)` before ever signalling a PID.
 */
@Serializable
data class ProotProcessIdentity(
    val prootPid: Int,
    /** Linux `/proc/<pid>/stat` field 22 (clock ticks since boot); null if the process exited before capture. */
    val prootStartTimeTicks: Long?,
    val supervisorPid: Int,
    val supervisorStartTimeTicks: Long?,
    val taskId: String,
    /** Exact NUL-delimited argv element in PRoot's `/proc/<pid>/cmdline`. */
    val cmdlineTaskToken: String,
    /** Exact bind-mount argv element in PRoot's `/proc/<pid>/cmdline`, e.g. `<ownerLogDir>:/tmp/rikkihub/background`. */
    val bindMountArg: String,
    val uid: Int,
) {
    companion object {
        const val CMDLINE_TASK_ENV_KEY = "RIKKIHUB_BACKGROUND_TASK_ID"

        fun cmdlineTaskToken(taskId: String): String = "$CMDLINE_TASK_ENV_KEY=$taskId"
    }
}

enum class ProotIdentityMatch {
    /** PID is alive and matches starttime, UID, executable, task token, and owner bind-mount arg. */
    MATCHED,
    /** No process at that PID, or the process is already a zombie/dead. */
    NOT_RUNNING,
    /** Another process now owns this PID (starttime, UID, or cmdline differs); must never be signalled. */
    MISMATCH,
    /** Identity cannot be proven (missing starttime or `/proc` unreadable); must not be signalled blindly. */
    UNVERIFIABLE,
}

enum class ProotRecoveryStatus {
    /** Process was already gone before recovery. */
    ALREADY_EXITED,
    /** PID now belongs to a different process; left untouched (old task already exited). */
    PID_REUSED_NOT_KILLED,
    /** Verified orphan PRoot was killed via SIGKILL (triggering PTRACE_O_EXITKILL) and confirmed gone. */
    RECOVERED_KILLED,
    /** Verified orphan PRoot was signalled SIGKILL but was still matching after the wait window. */
    UNCONFIRMED_STILL_ALIVE,
    /** Identity could not be proven; no signal was sent and caller should expose a manual check entry. */
    UNCONFIRMED_IDENTITY,
}

data class ProotTraceeSnapshot(
    val allTracees: List<Int>,
    /** Tracees whose `PPid != prootPid` (commands spawned beneath PRoot's direct login shell). */
    val nonDirectChildTracees: List<Int>,
)

internal data class ProcStatSummary(
    val state: Char,
    val ppid: Int,
    val startTimeTicks: Long,
)

internal data class ProcStatusSummary(
    val uid: Int?,
    val ppid: Int?,
    val tracerPid: Int?,
)

/**
 * `/proc`-based process inspection, graceful tracee targeting, and cold-start orphan recovery for
 * local PRoot background commands.
 */
object ProotProcessInspector {
    private val WHITESPACE_REGEX = Regex("\\s+")
    private const val RECOVERY_POLL_INTERVAL_MS = 50L
    const val DEFAULT_RECOVERY_WAIT_MS = 2_000L

    fun captureIdentity(
        prootPid: Int,
        supervisorPid: Int,
        taskId: String,
        bindMountArg: String,
        procRoot: File = File("/proc"),
        uidProvider: () -> Int = ::defaultUid,
    ): ProotProcessIdentity = ProotProcessIdentity(
        prootPid = prootPid,
        prootStartTimeTicks = readProcStat(prootPid, procRoot)?.startTimeTicks,
        supervisorPid = supervisorPid,
        supervisorStartTimeTicks = readProcStat(supervisorPid, procRoot)?.startTimeTicks,
        taskId = taskId,
        cmdlineTaskToken = ProotProcessIdentity.cmdlineTaskToken(taskId),
        bindMountArg = bindMountArg,
        uid = uidProvider(),
    )

    fun verifyProcess(
        identity: ProotProcessIdentity,
        procRoot: File = File("/proc"),
    ): ProotIdentityMatch {
        if (identity.prootPid <= 0 || identity.prootStartTimeTicks == null || identity.uid < 0) {
            return ProotIdentityMatch.UNVERIFIABLE
        }
        val procDir = File(procRoot, identity.prootPid.toString())
        if (!procDir.exists()) return ProotIdentityMatch.NOT_RUNNING

        val statText = readProcText(File(procDir, "stat")) ?: return if (!procDir.exists()) {
            ProotIdentityMatch.NOT_RUNNING
        } else {
            ProotIdentityMatch.UNVERIFIABLE
        }
        val stat = parseProcStat(statText) ?: return ProotIdentityMatch.UNVERIFIABLE
        if (stat.startTimeTicks != identity.prootStartTimeTicks) {
            return ProotIdentityMatch.MISMATCH
        }
        if (stat.state == 'Z' || stat.state == 'X') {
            return ProotIdentityMatch.NOT_RUNNING
        }

        val statusText = readProcText(File(procDir, "status")) ?: return if (!procDir.exists()) {
            ProotIdentityMatch.NOT_RUNNING
        } else {
            ProotIdentityMatch.UNVERIFIABLE
        }
        val status = parseProcStatus(statusText)
        val actualUid = status.uid ?: return ProotIdentityMatch.UNVERIFIABLE
        if (actualUid != identity.uid) {
            return ProotIdentityMatch.MISMATCH
        }

        val cmdlineBytes = readProcBytes(File(procDir, "cmdline")) ?: return if (!procDir.exists()) {
            ProotIdentityMatch.NOT_RUNNING
        } else {
            ProotIdentityMatch.UNVERIFIABLE
        }
        val argv = parseProcCmdline(cmdlineBytes)
        if (argv.isEmpty()) {
            return if (!procDir.exists()) ProotIdentityMatch.NOT_RUNNING else ProotIdentityMatch.MISMATCH
        }
        val executableName = argv[0].substringAfterLast('/')
        if (executableName != ProotLauncher.PROOT_EXEC) {
            return ProotIdentityMatch.MISMATCH
        }
        if (identity.cmdlineTaskToken !in argv || identity.bindMountArg !in argv) {
            return ProotIdentityMatch.MISMATCH
        }
        return ProotIdentityMatch.MATCHED
    }

    /**
     * Cold-start recovery helper: verifies `(pid, starttime, uid, cmdline)` before sending SIGKILL
     * to [identity.prootPid] (which relies on `exit-kill.patch` `PTRACE_O_EXITKILL` to kill all tracees).
     */
    fun recoverOrphan(
        identity: ProotProcessIdentity,
        waitMillis: Long = DEFAULT_RECOVERY_WAIT_MS,
        procRoot: File = File("/proc"),
        signalSender: (pid: Int, signal: Int) -> Boolean = ::defaultSignal,
    ): ProotRecoveryStatus {
        return when (verifyProcess(identity, procRoot)) {
            ProotIdentityMatch.NOT_RUNNING -> ProotRecoveryStatus.ALREADY_EXITED
            ProotIdentityMatch.MISMATCH -> ProotRecoveryStatus.PID_REUSED_NOT_KILLED
            ProotIdentityMatch.UNVERIFIABLE -> ProotRecoveryStatus.UNCONFIRMED_IDENTITY
            ProotIdentityMatch.MATCHED -> {
                signalSender(identity.prootPid, SIGNAL_KILL)
                val deadline = System.nanoTime() + waitMillis.coerceAtLeast(0L) * 1_000_000L
                var status = ProotRecoveryStatus.UNCONFIRMED_STILL_ALIVE
                while (true) {
                    when (verifyProcess(identity, procRoot)) {
                        ProotIdentityMatch.NOT_RUNNING,
                        ProotIdentityMatch.MISMATCH,
                        -> {
                            status = ProotRecoveryStatus.RECOVERED_KILLED
                            break
                        }
                        ProotIdentityMatch.UNVERIFIABLE -> {
                            status = ProotRecoveryStatus.UNCONFIRMED_IDENTITY
                            break
                        }
                        ProotIdentityMatch.MATCHED -> {
                            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                            if (remainingMs <= 0L) {
                                status = ProotRecoveryStatus.UNCONFIRMED_STILL_ALIVE
                                break
                            }
                            Thread.sleep(minOf(RECOVERY_POLL_INTERVAL_MS, remainingMs))
                        }
                    }
                }
                status
            }
        }
    }

    /**
     * Finds same-UID processes currently traced by [prootPid].
     * Prefers non-direct children (`PPid != prootPid`) for graceful SIGTERM so PRoot's `--kill-on-exit`
     * does not immediately SIGKILL the guest command when its wrapper login shell exits first.
     */
    fun findTracees(
        prootPid: Int,
        expectedUid: Int = defaultUid(),
        procRoot: File = File("/proc"),
    ): ProotTraceeSnapshot {
        if (prootPid <= 0 || expectedUid < 0) {
            return ProotTraceeSnapshot(emptyList(), emptyList())
        }
        val all = mutableListOf<Int>()
        val nonDirect = mutableListOf<Int>()
        val entries = procRoot.listFiles().orEmpty()
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == prootPid) continue
            val statusText = readProcText(File(entry, "status")) ?: continue
            val status = parseProcStatus(statusText)
            if (status.uid != expectedUid || status.tracerPid != prootPid) continue
            all += pid
            if (status.ppid != null && status.ppid != prootPid) {
                nonDirect += pid
            }
        }
        return ProotTraceeSnapshot(allTracees = all, nonDirectChildTracees = nonDirect)
    }

    internal fun readProcStat(pid: Int, procRoot: File = File("/proc")): ProcStatSummary? {
        if (pid <= 0) return null
        val text = readProcText(File(File(procRoot, pid.toString()), "stat")) ?: return null
        return parseProcStat(text)
    }

    internal fun parseProcStat(raw: String): ProcStatSummary? {
        val rparen = raw.lastIndexOf(')')
        if (rparen < 0 || rparen + 2 >= raw.length) return null
        val tail = raw.substring(rparen + 1).trim()
        if (tail.isEmpty()) return null
        val fields = tail.split(WHITESPACE_REGEX)
        // After "(comm)", index 0 is field 3 (state), index 1 is field 4 (ppid), index 19 is field 22 (starttime).
        if (fields.size <= 19) return null
        val state = fields[0].firstOrNull() ?: return null
        val ppid = fields[1].toIntOrNull() ?: return null
        val startTimeTicks = fields[19].toLongOrNull() ?: return null
        return ProcStatSummary(state = state, ppid = ppid, startTimeTicks = startTimeTicks)
    }

    internal fun parseProcStatus(raw: String): ProcStatusSummary {
        var uid: Int? = null
        var ppid: Int? = null
        var tracerPid: Int? = null
        raw.lineSequence().forEach { line ->
            when {
                uid == null && line.startsWith("Uid:") -> {
                    uid = line.removePrefix("Uid:").trim().split(WHITESPACE_REGEX).firstOrNull()?.toIntOrNull()
                }
                ppid == null && line.startsWith("PPid:") -> {
                    ppid = line.removePrefix("PPid:").trim().toIntOrNull()
                }
                tracerPid == null && line.startsWith("TracerPid:") -> {
                    tracerPid = line.removePrefix("TracerPid:").trim().toIntOrNull()
                }
            }
        }
        return ProcStatusSummary(uid = uid, ppid = ppid, tracerPid = tracerPid)
    }

    internal fun parseProcCmdline(bytes: ByteArray): List<String> {
        if (bytes.isEmpty()) return emptyList()
        val args = mutableListOf<String>()
        var start = 0
        for (i in bytes.indices) {
            if (bytes[i] == 0.toByte()) {
                args += String(bytes, start, i - start, StandardCharsets.UTF_8)
                start = i + 1
            }
        }
        if (start < bytes.size) {
            args += String(bytes, start, bytes.size - start, StandardCharsets.UTF_8)
        }
        return args
    }

    internal fun defaultUid(): Int = runCatching { Os.getuid() }.getOrElse {
        readProcText(File("/proc/self/status"))?.let(::parseProcStatus)?.uid ?: -1
    }

    internal fun defaultSignal(pid: Int, signal: Int): Boolean {
        if (pid <= 0) return false
        return try {
            Os.kill(pid, signal)
            true
        } catch (_: ErrnoException) {
            false
        }
    }

    internal val SIGNAL_TERM: Int
        get() = runCatching { OsConstants.SIGTERM }.getOrDefault(15)

    internal val SIGNAL_KILL: Int
        get() = runCatching { OsConstants.SIGKILL }.getOrDefault(9)

    private fun readProcText(file: File): String? =
        readProcBytes(file)?.toString(StandardCharsets.UTF_8)

    private fun readProcBytes(file: File): ByteArray? = try {
        Files.readAllBytes(file.toPath())
    } catch (_: NoSuchFileException) {
        null
    } catch (_: Exception) {
        null
    }
}
