package me.rerere.rikkihub.data.management.coordinator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkihub.data.management.common.ObjectRef
import me.rerere.rikkihub.data.management.persistence.FenceEntry
import me.rerere.rikkihub.data.management.persistence.FenceStore
import me.rerere.rikkihub.data.management.proposal.ProposalErrorCode
import me.rerere.rikkihub.data.management.proposal.ProposalServiceError
import java.util.Collections

/**
 * 全局稳定 `(domain,id)` 顺序 lease。批准等待期间不持 lease；
 * 获取失败快速抛 LEASE_BUSY（不死等），由 UI 提示用户显式停止后重新提案。
 */
class DomainLeaseRegistry {
    private val mutex = Mutex()
    private val holders = HashMap<ObjectRef, String>()

    data class LeaseHandle internal constructor(
        internal val registry: DomainLeaseRegistry,
        val ownerId: String,
        val refs: List<ObjectRef>,
    ) {
        suspend fun release() = registry.release(this)
    }

    /**
     * 原子获取全部 ref 的 lease（排序避免死锁；任一已占用则整体失败）。
     * timeoutMillis 当前为 0-等待语义：占用即 BUSY——审批期间不持锁的
     * 设计下，BUSY 应该是罕见的竞争，提示重提案而非阻塞。
     */
    suspend fun acquire(refs: List<ObjectRef>, ownerId: String): LeaseHandle =
        mutex.withLock {
            val sorted = refs.distinct().sortedBy { "${it.domain.name}:${it.id}" }
            val busy = sorted.filter { it in holders && holders[it] != ownerId }
            if (busy.isNotEmpty()) {
                throw ProposalServiceError.DomainError(
                    ProposalErrorCode.LEASE_BUSY,
                    "busy: ${busy.joinToString()}",
                )
            }
            sorted.forEach { holders[it] = ownerId }
            LeaseHandle(this, ownerId, sorted)
        }

    suspend fun release(handle: LeaseHandle) = mutex.withLock {
        handle.refs.forEach { ref ->
            if (holders[ref] == handle.ownerId) holders.remove(ref)
        }
    }

    suspend fun ownerOf(ref: ObjectRef): String? = mutex.withLock { holders[ref] }
}

/**
 * 对象 fence：APPLYING 期间普通写/新 run 不得消费半完成依赖。
 * 持久到 [FenceStore]；`isFenced` 是供 mutation 普通写路径/生成装配挂接的
 * 检查点（跨包请求：PreferencesStore/Room 写者与新 run 装配先查本注册表）。
 */
class ObjectFenceRegistry(
    private val store: FenceStore,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    initiallyClosed: Boolean = false,
) {
    private val mutex = Mutex()

    internal class Snapshot(
        val closed: Boolean,
        val closedReason: String?,
        val entries: Map<ObjectRef, FenceEntry>,
    )

    @Volatile
    private var snapshot: Snapshot = Snapshot(
        closed = initiallyClosed,
        closedReason = if (initiallyClosed) "STARTUP_FENCE_NOT_LOADED" else null,
        entries = emptyMap(),
    )

    /**
     * Synchronous startup publication after O(1) absent probe or strict synchronous read.
     * Validates ownership uniqueness before atomically publishing the immutable snapshot.
     */
    internal fun publishStartupVerified(entries: List<FenceEntry>) {
        val next = validateAndFreeze(entries)
        snapshot = Snapshot(closed = false, closedReason = null, entries = next)
    }

    /** Marks the fence registry fail-closed when startup probe/read encounters corruption or error. */
    internal fun markStartupFailed(reason: String) {
        snapshot = Snapshot(closed = true, closedReason = reason, entries = snapshot.entries)
    }

    /** 启动重建：从持久 fence 恢复（Vault/进程死亡均可）。原子替换不可变快照，消除 clear 空窗。 */
    suspend fun restore() = mutex.withLock {
        val next = try {
            validateAndFreeze(store.allFences())
        } catch (ce: CancellationException) {
            throw ce
        } catch (failure: Throwable) {
            snapshot = Snapshot(
                closed = true,
                closedReason = "FENCE_RESTORE_FAILED:${failure::class.java.simpleName}",
                entries = snapshot.entries,
            )
            throw failure
        }
        snapshot = Snapshot(closed = false, closedReason = null, entries = next)
    }

    suspend fun install(proposalId: String, refs: List<ObjectRef>) = mutex.withLock {
        val current = snapshot
        val entries = refs.map { FenceEntry(it, proposalId, nowMillis()) }
        entries.forEach { entry ->
            require(current.entries[entry.ref]?.proposalId.let { it == null || it == proposalId }) { "Fence already owned" }
        }
        store.install(entries)
        if (entries.isNotEmpty()) {
            val next = LinkedHashMap(current.entries).apply {
                for (entry in entries) put(entry.ref, entry)
            }
            snapshot = Snapshot(
                closed = current.closed,
                closedReason = current.closedReason,
                entries = Collections.unmodifiableMap(next),
            )
        }
    }

    suspend fun release(proposalId: String) = mutex.withLock {
        store.release(proposalId)
        val current = snapshot
        if (current.entries.values.any { it.proposalId == proposalId }) {
            val next = LinkedHashMap<ObjectRef, FenceEntry>(current.entries.size).apply {
                for ((k, v) in current.entries) {
                    if (v.proposalId != proposalId) put(k, v)
                }
            }
            snapshot = Snapshot(
                closed = current.closed,
                closedReason = current.closedReason,
                entries = Collections.unmodifiableMap(next),
            )
        }
    }

    internal fun admissionSnapshot(): Snapshot = snapshot

    fun isClosedNow(): Boolean = snapshot.closed

    fun isFencedNow(ref: ObjectRef): Boolean {
        val s = snapshot
        return s.closed || s.entries.containsKey(ref)
    }

    /** Non-suspending snapshot of live fences (ordinary write admission runs inside a DataStore edit). */
    fun liveRefs(): List<ObjectRef> = snapshot.entries.keys.toList()

    suspend fun isFenced(ref: ObjectRef): Boolean = isFencedNow(ref)

    suspend fun fencedRefs(): List<FenceEntry> = snapshot.entries.values.toList()

    suspend fun fencedBy(ref: ObjectRef): String? = snapshot.entries[ref]?.proposalId

    private fun validateAndFreeze(entries: List<FenceEntry>): Map<ObjectRef, FenceEntry> {
        require(entries.groupBy { it.ref }.values.none { group ->
            group.map { it.proposalId }.distinct().size > 1
        }) { "Conflicting fence ownership in persisted fences" }
        if (entries.isEmpty()) return emptyMap()
        val map = LinkedHashMap<ObjectRef, FenceEntry>(entries.size)
        for (entry in entries) map[entry.ref] = entry
        return Collections.unmodifiableMap(map)
    }
}
