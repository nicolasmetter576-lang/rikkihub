package me.rerere.rikkihub.data.workspace

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

enum class RuntimeMaintenanceMode {
    INSTALLING,
    UNINSTALLING,
    PROMOTING,
    CLONING,
    CLEANING_SYSTEM_CACHE,
}

class WorkspaceRuntimeBusyException(
    val runtimeKey: String,
    val mode: RuntimeMaintenanceMode?,
    message: String,
) : IllegalStateException(message)

/**
 * Coordinates runtime-level read leases and exclusive maintenance windows across shared and isolated
 * Linux runtimes without deadlocking against [WorkspaceRuntimeGate].
 *
 * Strict lock order (NEVER reversed):
 *   1. [stateLock] (short non-suspending synchronized block — never held across suspend / IO / Gate)
 *   2. [membershipMutex] (serializes shared membership mutations and final member resnapshot)
 *   3. [WorkspaceRuntimeGate.publishPreparedMany] (sorted workspace IDs + SHARED_RUNTIME_GATE_ID)
 *   4. Room DB transaction (raw DAO calls inside publish callback — never re-enter applyConfigPatch)
 */
class WorkspaceRuntimeCoordinator {

    private class RuntimeSlot {
        var maintenanceMode: RuntimeMaintenanceMode? = null
        var quarantined: Boolean = false
        var activeLeases: Int = 0
        var drainWaiter: CompletableDeferred<Unit>? = null
    }

    private val stateLock = Any()
    private val slots = HashMap<String, RuntimeSlot>()
    private val membershipMutex = Mutex()

    interface RuntimeLease : AutoCloseable {
        val runtimeKey: String
        override fun close()
    }

    class MaintenanceToken internal constructor(
        val runtimeKeys: List<String>,
        val mode: RuntimeMaintenanceMode,
        private val coordinator: WorkspaceRuntimeCoordinator,
    ) {
        private val released = AtomicBoolean(false)

        fun release(keepQuarantined: Boolean = false) {
            if (released.compareAndSet(false, true)) {
                coordinator.releaseMaintenanceInternal(runtimeKeys, keepQuarantined)
            }
        }
    }

    suspend fun <T> withMembershipLock(block: suspend () -> T): T = membershipMutex.withLock { block() }

    fun maintenanceMode(runtimeKey: String): RuntimeMaintenanceMode? = synchronized(stateLock) {
        slots[runtimeKey]?.maintenanceMode
    }

    fun isInMaintenance(runtimeKey: String): Boolean = synchronized(stateLock) {
        val slot = slots[runtimeKey]
        slot != null && (slot.maintenanceMode != null || slot.quarantined)
    }

    fun activeLeaseCount(runtimeKey: String): Int = synchronized(stateLock) {
        slots[runtimeKey]?.activeLeases ?: 0
    }

    fun clearQuarantine(runtimeKey: String) = synchronized(stateLock) {
        slots[runtimeKey]?.quarantined = false
    }

    /** Isolates only [runtimeKey] without affecting unrelated workspaces or clearing other quarantines. */
    fun quarantine(runtimeKey: String) = synchronized(stateLock) {
        slots.getOrPut(runtimeKey) { RuntimeSlot() }.quarantined = true
    }

    /**
     * Acquires a non-blocking read lease on [runtimeKey]. Throws [WorkspaceRuntimeBusyException] if
     * a maintenance window or quarantine is active. Releasing the lease NEVER touches Gate or suspends.
     */
    fun acquireLease(runtimeKey: String): RuntimeLease = synchronized(stateLock) {
        val slot = slots.getOrPut(runtimeKey) { RuntimeSlot() }
        if (slot.quarantined) {
            throw WorkspaceRuntimeBusyException(
                runtimeKey,
                slot.maintenanceMode,
                "Runtime $runtimeKey is quarantined after a failed cleanup",
            )
        }
        val mode = slot.maintenanceMode
        if (mode != null) {
            throw WorkspaceRuntimeBusyException(
                runtimeKey,
                mode,
                "Runtime $runtimeKey is busy ($mode)",
            )
        }
        slot.activeLeases++
        object : RuntimeLease {
            override val runtimeKey: String = runtimeKey
            private val closed = AtomicBoolean(false)
            override fun close() {
                if (closed.compareAndSet(false, true)) {
                    releaseLeaseInternal(runtimeKey)
                }
            }
        }
    }

    fun tryAcquireLease(runtimeKey: String): RuntimeLease? =
        runCatching { acquireLease(runtimeKey) }.getOrNull()

    inline fun <T> withLease(runtimeKey: String, block: () -> T): T {
        val lease = acquireLease(runtimeKey)
        return try {
            block()
        } finally {
            lease.close()
        }
    }

    /**
     * Atomically registers an exclusive maintenance intent on all [runtimeKeys] (sorted canonically:
     * `"runtime:shared" < "ws:<id>"`). Fails immediately if any key already has an active maintenance
     * window; never holds [stateLock] while waiting for readers to drain.
     */
    fun beginMaintenance(
        runtimeKeys: Collection<String>,
        mode: RuntimeMaintenanceMode,
        allowRecoverFromQuarantine: Boolean = false,
    ): MaintenanceToken {
        val ordered = runtimeKeys.distinct().sorted()
        require(ordered.isNotEmpty()) { "At least one runtimeKey is required" }
        synchronized(stateLock) {
            for (key in ordered) {
                val slot = slots[key]
                if (slot != null) {
                    if (slot.maintenanceMode != null) {
                        throw WorkspaceRuntimeBusyException(
                            key,
                            slot.maintenanceMode,
                            "Runtime $key already in maintenance (${slot.maintenanceMode})",
                        )
                    }
                    if (slot.quarantined && !allowRecoverFromQuarantine) {
                        throw WorkspaceRuntimeBusyException(
                            key,
                            null,
                            "Runtime $key is quarantined from an earlier incomplete teardown",
                        )
                    }
                }
            }
            for (key in ordered) {
                val slot = slots.getOrPut(key) { RuntimeSlot() }
                slot.maintenanceMode = mode
                if (allowRecoverFromQuarantine) slot.quarantined = false
            }
        }
        return MaintenanceToken(ordered, mode, this)
    }

    /** Suspends until all active leases on [runtimeKey] are returned, or returns false on timeout. */
    suspend fun awaitLeasesDrained(runtimeKey: String, timeoutMillis: Long = DEFAULT_DRAIN_TIMEOUT_MS): Boolean {
        val waiter: CompletableDeferred<Unit> = synchronized(stateLock) {
            val slot = slots[runtimeKey] ?: return true
            if (slot.activeLeases <= 0) return true
            slot.drainWaiter ?: CompletableDeferred<Unit>().also { slot.drainWaiter = it }
        }
        return withTimeoutOrNull(timeoutMillis) { waiter.await() } != null
    }

    private fun releaseLeaseInternal(runtimeKey: String) {
        val toComplete = synchronized(stateLock) {
            val slot = slots[runtimeKey] ?: return
            slot.activeLeases = (slot.activeLeases - 1).coerceAtLeast(0)
            if (slot.activeLeases == 0) {
                val waiter = slot.drainWaiter
                slot.drainWaiter = null
                waiter
            } else {
                null
            }
        }
        toComplete?.complete(Unit)
    }

    private fun releaseMaintenanceInternal(runtimeKeys: List<String>, keepQuarantined: Boolean) {
        synchronized(stateLock) {
            for (key in runtimeKeys) {
                val slot = slots[key] ?: continue
                slot.maintenanceMode = null
                if (keepQuarantined) {
                    slot.quarantined = true
                }
            }
        }
    }

    companion object {
        const val DEFAULT_DRAIN_TIMEOUT_MS = 10_000L
    }
}
