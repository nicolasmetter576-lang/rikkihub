package me.rerere.rikkihub.data.files

import java.io.File

/** Draft owners are independent across Android windows and browser tabs. */
class AttachmentLeaseRegistry(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    val defaultTtlMillis: Long = DEFAULT_LEASE_TTL_MILLIS,
) {
    companion object {
        const val DEFAULT_LEASE_TTL_MILLIS: Long = 24L * 60 * 60 * 1000

        const val HANDOFF_MILLIS = 3L * 60 * 1000
    }

    private val lock = Any()
    private val leases = mutableMapOf<String, MutableMap<String, Long>>()

    /**
     * 在租约锁内执行 [block]。锁内不得调用 suspend / DB / 网络。
     * 非 inline：避免 public API 暴露内部锁引用。
     */
    fun <T> withLeaseLock(block: () -> T): T = synchronized(lock, block)

    fun track(relativePath: String, ttlMillis: Long = defaultTtlMillis, stillValid: () -> Boolean = { true }): Boolean =
        renew(relativePath, ttlMillis, owner = "", stillValid = stillValid)

    fun renew(
        relativePath: String,
        ttlMillis: Long = defaultTtlMillis,
        owner: String = "legacy",
        stillValid: () -> Boolean = { true },
    ): Boolean = synchronized(lock) {
        if (!stillValid()) return@synchronized false
        val holders = leases.getOrPut(relativePath) { mutableMapOf() }
        // The first draft takes over the upload handoff without leaving an extra timer.
        if (owner.isNotEmpty()) holders.remove("")
        holders[owner] = nowMillis() + ttlMillis
        true
    }

    fun releaseExcept(owner: String, retained: Set<String>) = synchronized(lock) {
        leases.entries.removeAll { (path, holders) ->
            if (path !in retained) holders.remove(owner)
            holders.isEmpty()
        }
        Unit
    }

    fun isLeased(relativePath: String): Boolean = leaseExpiry(relativePath) != null

    fun leaseExpiry(relativePath: String): Long? = synchronized(lock) {
        val holders = leases[relativePath] ?: return@synchronized null
        val now = nowMillis()
        holders.values.removeAll { it <= now }
        if (holders.isEmpty()) leases.remove(relativePath)
        holders.values.maxOrNull()
    }

    fun release(relativePath: String): Boolean = synchronized(lock) {
        leases.remove(relativePath) != null
    }

    fun pruneExpired(): Int = synchronized(lock) {
        val before = leases.size
        leases.keys.toList().forEach(::leaseExpiry)
        before - leases.size
    }

    fun activeLeases(): Map<String, Long> = synchronized(lock) {
        leases.keys.toList().mapNotNull { path -> leaseExpiry(path)?.let { path to it } }.toMap()
    }

    /**
     * 锁内完成「复查租约 → 删盘」两步，消灭续租与删除之间的竞态窗口。
     * 文件不存在视为已删除（幂等成功）。DB 行清理由调用方在锁外执行。
     */
    fun guardedDeleteIfUnleased(relativePath: String, file: File): LeaseDeleteResult =
        synchronized(lock) {
            leaseExpiry(relativePath)?.let { return@synchronized LeaseDeleteResult.Leased(it) }
            if (!file.exists()) {
                leases.remove(relativePath)
                return@synchronized LeaseDeleteResult.Deleted(bytesFreed = 0, alreadyMissing = true)
            }
            val size = file.length().coerceAtLeast(0)
            if (runCatching { file.delete() }.getOrDefault(false)) {
                leases.remove(relativePath)
                LeaseDeleteResult.Deleted(bytesFreed = size, alreadyMissing = false)
            } else {
                LeaseDeleteResult.DeleteFailed
            }
        }
}

sealed interface LeaseDeleteResult {
    /** 仍有未过期租约，未删。 */
    data class Leased(val expiresAt: Long) : LeaseDeleteResult

    /** 已删盘（或盘上本就不存在）。 */
    data class Deleted(val bytesFreed: Long, val alreadyMissing: Boolean) : LeaseDeleteResult

    /** 无租约但 File.delete() 失败。 */
    data object DeleteFailed : LeaseDeleteResult
}
