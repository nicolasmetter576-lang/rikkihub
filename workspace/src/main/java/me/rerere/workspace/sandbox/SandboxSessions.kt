package me.rerere.workspace.sandbox

import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 管理每个工作区对应的云沙箱生命周期：懒创建、按需唤醒、操作期续期、空闲回缩、暂停、重置与删除清理。
 *
 * 锁与计费约束：
 * - 独立派生 OkHttpClient：清空所有应用层/网络层日志拦截器并禁用自动重定向，防止凭据外泄；
 * - [Entry.stateLock] 仅作纳秒级内存状态同步，严禁持锁执行网络、Room I/O 或监听回调；
 * - [Entry.lifecycleLock] 串行同一工作区的控制面写（创建、重连、续期、缩租、暂停、重置、清缓存、配置修改与删除封门）；
 * - 普通 `status` GET 仅在登记时短暂取锁定序，网络在锁外并发执行，按“最新已发起查询”裁决采纳；
 * - 同时持有两锁时严格遵循 `lifecycleLock -> stateLock` 顺序；
 * - `status` / `exists` / `cachedStatus` / `runtimeProjection` / `effectivePublicHost` 绝不创建、唤醒或续期；
 * - 远端 404 进入 LOST 时保留持久化 `sandboxId` 不清空，要求用户显式重置后再新建；
 * - 删除路径采用可恢复封门并在释放 `lifecycleLock` 后执行本地移除，避免与 `runtimeGate` 或后置清理死锁。
 */
class SandboxSessions(
    http: OkHttpClient,
    private val store: SandboxIdStore,
    // nanoTime 在设备休眠时会停走，高估剩余租期；使用墙钟时间戳
    private val now: () -> Long = System::currentTimeMillis,
    private val onStateChanged: (workspaceId: String) -> Unit = {},
) {
    /** 非敏感内存运行态快照（单次短锁原子读取，不暴露 Session 或凭据）。 */
    data class RuntimeProjection(
        val status: SandboxStatus?,
        val statusSandboxId: String?,
        val sessionSandboxId: String?,
        val sessionDomain: String?,
        val uncertainCreate: Boolean,
        val pendingAbandonedSandboxIds: List<String>,
        val stateVersion: Long,
        val generation: Int,
        val entryId: Long,
    )

    private val http: OkHttpClient = hardenSandboxHttpClient(http)
    private val stateListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val nextEntryId = AtomicLong(0L)

    /** 注册内存运行态变化监听（仅在 lastStatus / uncertainCreate / pendingAbandonedIds 实际变化时于锁外触发）。 */
    fun addStateChangeListener(listener: (workspaceId: String) -> Unit): () -> Unit {
        stateListeners.add(listener)
        return { stateListeners.remove(listener) }
    }

    private fun notifyStateChanged(workspaceId: String) {
        runCatching { onStateChanged(workspaceId) }
        for (listener in stateListeners) {
            runCatching { listener(workspaceId) }
        }
    }

    /**
     * 在短锁内更新可观察状态（`lastStatus` / `uncertainCreate` / `pendingAbandonedIds`），
     * 释放短锁后再通知监听。刻意非内联，杜绝非局部 return 跳过通知；不再按枚举变动推断 `statusEpoch`。
     */
    private fun <T> updateObservableState(
        workspaceId: String,
        entry: Entry,
        block: () -> T,
    ): T {
        var changed = false
        val result = entry.stateLock.withLock {
            val prevStatus = entry.lastStatus
            val prevUncertain = entry.uncertainCreate
            val prevAbandoned = if (entry.pendingAbandonedIds.isEmpty()) emptyList() else entry.pendingAbandonedIds.toList()
            try {
                block()
            } finally {
                changed = entry.lastStatus != prevStatus ||
                    entry.uncertainCreate != prevUncertain ||
                    entry.pendingAbandonedIds.size != prevAbandoned.size ||
                    (prevAbandoned.isNotEmpty() && entry.pendingAbandonedIds.toList() != prevAbandoned)
                if (changed) {
                    entry.stateVersion++
                }
            }
        }
        if (changed) {
            notifyStateChanged(workspaceId)
        }
        return result
    }

    private data class Session(
        val config: SandboxConnectionConfig,
        val scheme: String,
        val sandbox: E2bSandbox,
        val effectiveDomain: ParsedSandboxDomain,
        val effectivePublicAccess: Boolean,
        val expiresAt: Long,
        /** 区分同 ID 的不同连接实例；纯 E2B 延租/缩租沿用，任何 create/connect（含千问续期）换新。 */
        val connectionId: Any = Any(),
    )

    private class Entry(val id: Long) {
        /** 串行同一工作区的控制面写与读登记 */
        val lifecycleLock = ReentrantLock()

        /** 短锁：仅保护内存状态，严禁持锁执行任何网络、Room I/O 或监听回调 */
        val stateLock = ReentrantLock()

        var session: Session? = null
        var latestConnectionId: Any? = null
        var lastStatus: SandboxStatus? = null
        var statusSandboxId: String? = null
        var statusEpoch: Long = 0L

        /** 仅在绑定/运行态事实变化时递增（普通 GET 登记不递增），供本地快照一致性校验 */
        var stateVersion: Long = 0L
        var active: Int = 0
        var closing: Boolean = false
        var shortening: Boolean = false

        /** 写操作窗口引用计数：非零时禁止热路径复用旧缓存，支持 exclusive 嵌套对称恢复 */
        var hotReuseBlocked: Int = 0
        var uncertainCreate: Boolean = false
        val pendingAbandonedIds: LinkedHashSet<String> = LinkedHashSet()

        /** 活跃保活续期器的已停止中断钩子（由 stateLock 保护），用于在最后一个操作结束时一并中断已停止但仍在途的续期线程 */
        val activeKeepers: LinkedHashSet<() -> Unit> = LinkedHashSet()

        /** 每次沙箱首次确认丢失、成功终止、强制清理或删除时加一 */
        @Volatile
        var generation: Int = 0
    }

    private data class StatusReadRegistration(
        val entry: Entry,
        val generation: Int,
        val epoch: Long,
        val sandboxId: String,
    )

    private sealed interface StatusCommitOutcome {
        data class Adopted(val status: SandboxStatus) : StatusCommitOutcome
        data class Superseded(val confirmedStatus: SandboxStatus?) : StatusCommitOutcome
    }

    private sealed interface FailureProbeResult {
        data class Adopted(val status: SandboxStatus, val epoch: Long) : FailureProbeResult
        data object Stale : FailureProbeResult
        data object Failed : FailureProbeResult
    }

    private data class ShortenTarget(
        val workspaceId: String,
        val entry: Entry,
        val generation: Int,
        val connectionId: Any,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    /** 只读探测服务地址与凭据，绝不创建、唤醒或续期 */
    fun verify(config: SandboxConnectionConfig) = E2bApi(http, config).verify()

    /** 是否已存在持久化沙箱 ID（不发网络请求） */
    fun exists(workspaceId: String): Boolean = store.load(workspaceId) != null

    /** 单次短锁原子读取非敏感运行态投影（不发网络请求、不触碰密钥） */
    fun runtimeProjection(workspaceId: String): RuntimeProjection {
        val entry = entries[workspaceId] ?: return EMPTY_PROJECTION
        return entry.stateLock.withLock {
            if (entry.closing) {
                RuntimeProjection(
                    status = null,
                    statusSandboxId = null,
                    sessionSandboxId = null,
                    sessionDomain = null,
                    uncertainCreate = false,
                    pendingAbandonedSandboxIds = emptyList(),
                    stateVersion = entry.stateVersion,
                    generation = entry.generation,
                    entryId = entry.id,
                )
            } else {
                RuntimeProjection(
                    status = entry.lastStatus,
                    statusSandboxId = entry.statusSandboxId,
                    sessionSandboxId = entry.session?.sandbox?.sandboxID,
                    sessionDomain = entry.session?.effectiveDomain?.canonical(),
                    uncertainCreate = entry.uncertainCreate,
                    pendingAbandonedSandboxIds = if (entry.pendingAbandonedIds.isEmpty()) {
                        emptyList()
                    } else {
                        entry.pendingAbandonedIds.toList()
                    },
                    stateVersion = entry.stateVersion,
                    generation = entry.generation,
                    entryId = entry.id,
                )
            }
        }
    }

    /** 读取最近已知内存状态（不发网络请求；无持久化记录返回 NONE；与当前记录不匹配时返回 null） */
    fun cachedStatus(workspaceId: String): SandboxStatus? {
        val record = store.load(workspaceId) ?: return SandboxStatus.NONE
        val projection = runtimeProjection(workspaceId)
        return projection.status?.takeIf { projection.statusSandboxId == record.sandboxId }
    }

    /**
     * 获取当前活实例实际生效的公网主机名（`<sandboxId>.<domain>`）；
     * 不发网络请求，仅在存在持久化实例、非 LOST 态、活实例实际开启公网访问且域名已校验可用时返回非空。
     */
    fun effectivePublicHost(workspaceId: String, config: SandboxConnectionConfig): String? {
        val record = store.load(workspaceId) ?: return null
        val validId = runCatching { validateSandboxId(record.sandboxId) }.getOrNull() ?: return null
        val projection = runtimeProjection(workspaceId)
        if (projection.status == SandboxStatus.LOST && projection.statusSandboxId == validId) return null
        val effectivePublic = record.appliedPublicAccess ?: config.publicAccess
        if (!effectivePublic) return null
        val domainText = record.appliedDomain?.takeIf { it.isNotBlank() }
            ?: projection.sessionDomain?.takeIf { projection.sessionSandboxId == validId }
            ?: config.domain.trim().takeIf { it.isNotEmpty() }
            ?: return null
        val parsedDomain = runCatching { parseSandboxDomain(domainText) }.getOrNull() ?: return null
        return "$validId.${parsedDomain.canonical()}"
    }

    /** 是否因创建请求丢响应而处于不确定计费拦截态（不发网络请求） */
    fun hasUncertainCreate(workspaceId: String): Boolean =
        runtimeProjection(workspaceId).uncertainCreate

    /** 读取曾创建但清理失败、需提示用户在控制台手动核查的孤儿沙箱 ID */
    fun pendingAbandonedSandboxIds(workspaceId: String): List<String> =
        runtimeProjection(workspaceId).pendingAbandonedSandboxIds

    /** 清除因创建丢响应产生的不确定计费拦截标志（用户在控制台核查并确认后调用） */
    fun clearUncertainCreate(workspaceId: String) {
        val entry = entries[workspaceId] ?: return
        updateObservableState(workspaceId, entry) {
            if (entries[workspaceId] === entry && !entry.closing) {
                entry.uncertainCreate = false
                entry.pendingAbandonedIds.clear()
            }
        }
    }

    /** 仅清理内存缓存会话（不触发远端操作；纳入 lifecycleLock 并推进序号，遇 closing 静默无操作） */
    fun evictCache(workspaceId: String) {
        val entry = entries[workspaceId] ?: return
        entry.lifecycleLock.withLockInterruptibly {
            entry.stateLock.withLock {
                if (entries[workspaceId] !== entry || entry.closing) return
                entry.session = null
                entry.statusEpoch++
                entry.stateVersion++
            }
        }
    }

    /**
     * 只读查询状态：不创建、不唤醒、不续期；404 返回 LOST 并保留原 sandboxId。
     * 并发查询在发出前于 lifecycleLock 内登记定序，按“最新已发起”裁决采纳；
     * 若被更新转换、配置修订变化或更晚发起的冷读取代且无当前有效值，抛出 [SandboxStatusSupersededException]。
     */
    fun status(workspaceId: String, config: SandboxConnectionConfig): SandboxStatus {
        val entry = entryOf(workspaceId)
        val registration = entry.lifecycleLock.withLockInterruptibly {
            entry.stateLock.withLock {
                if (entries[workspaceId] !== entry || entry.closing) {
                    throw SandboxStatusSupersededException()
                }
            }
            val record = store.load(workspaceId) ?: return SandboxStatus.NONE
            if (config.revision.isNotEmpty() && store.revision(workspaceId) != config.revision) {
                throw SandboxStatusSupersededException()
            }
            entry.stateLock.withLock {
                if (entries[workspaceId] !== entry || entry.closing) {
                    throw SandboxStatusSupersededException()
                }
                val epoch = ++entry.statusEpoch
                StatusReadRegistration(
                    entry = entry,
                    generation = entry.generation,
                    epoch = epoch,
                    sandboxId = record.sandboxId,
                )
            }
        }

        val current = E2bApi(http, config).status(registration.sandboxId)

        val outcome = updateObservableState(workspaceId, entry) {
            if (entries[workspaceId] !== entry || entry.closing) {
                StatusCommitOutcome.Superseded(null)
            } else if (
                entry.generation == registration.generation &&
                entry.statusEpoch == registration.epoch
            ) {
                applyAdoptedStatusLocked(entry, registration.sandboxId, current)
                StatusCommitOutcome.Adopted(current)
            } else {
                val confirmed = when {
                    entry.lastStatus == SandboxStatus.NONE -> SandboxStatus.NONE
                    entry.lastStatus != null && entry.statusSandboxId == registration.sandboxId -> entry.lastStatus
                    else -> null
                }
                StatusCommitOutcome.Superseded(confirmed)
            }
        }
        return when (outcome) {
            is StatusCommitOutcome.Adopted -> outcome.status
            is StatusCommitOutcome.Superseded -> outcome.confirmedStatus ?: throw SandboxStatusSupersededException()
        }
    }

    /** 手动暂停运行中的沙箱并保留原 ID 与文件；有在途操作时拒绝且无副作用 */
    fun pause(workspaceId: String, config: SandboxConnectionConfig) =
        pause(workspaceId) { config }

    /** 手动暂停（在 lifecycleLock 内加载最新配置，封闭服务层先读配置与暂停之间的竞态窗口） */
    fun pause(workspaceId: String, loadConfig: () -> SandboxConnectionConfig) {
        val entry = entryOf(workspaceId)
        entry.lifecycleLock.withLockInterruptibly {
            entry.stateLock.withLock {
                if (entries[workspaceId] !== entry || entry.closing) {
                    throw SandboxException("Workspace is being deleted")
                }
                if (entry.active > 0) throw SandboxBusyException()
            }
            val record = store.load(workspaceId) ?: run {
                entry.stateLock.withLock {
                    if (entries[workspaceId] !== entry || entry.closing) {
                        throw SandboxException("Workspace is being deleted")
                    }
                    entry.statusEpoch++
                }
                return
            }
            val config = loadConfig()
            if (config.revision.isNotEmpty() && store.revision(workspaceId) != config.revision) {
                throw SandboxException("Workspace settings were changed. Nothing was executed, try again.")
            }
            val genBefore = entry.stateLock.withLock {
                if (entries[workspaceId] !== entry || entry.closing) {
                    throw SandboxException("Workspace is being deleted")
                }
                if (entry.active > 0) throw SandboxBusyException()
                entry.hotReuseBlocked++
                entry.statusEpoch++
                if (entry.session?.sandbox?.sandboxID == record.sandboxId) {
                    entry.session = null
                    entry.stateVersion++
                }
                entry.generation
            }
            try {
                E2bApi(http, config).pause(record.sandboxId)
                updateObservableState(workspaceId, entry) {
                    if (entries[workspaceId] === entry && !entry.closing && entry.generation == genBefore) {
                        applyAdoptedStatusLocked(entry, record.sandboxId, SandboxStatus.PAUSED)
                        entry.statusEpoch++
                    }
                }
            } catch (_: SandboxNotFoundException) {
                // 服务端已不存在，不再计费；保留原 ID 并标记 LOST，等待用户显式重置
                updateObservableState(workspaceId, entry) {
                    if (entries[workspaceId] === entry && !entry.closing && entry.generation == genBefore) {
                        applyAdoptedStatusLocked(entry, record.sandboxId, SandboxStatus.LOST)
                        entry.statusEpoch++
                    }
                }
            } finally {
                entry.stateLock.withLock {
                    entry.hotReuseBlocked = (entry.hotReuseBlocked - 1).coerceAtLeast(0)
                }
            }
        }
    }

    /** 显式重置/终止沙箱并清空持久化 ID；远端终止失败时保留原 ID 与记录以便重试 */
    fun kill(workspaceId: String, config: SandboxConnectionConfig) {
        val entry = entryOf(workspaceId)
        entry.lifecycleLock.withLockInterruptibly {
            withHotReuseBlocked(workspaceId, entry) {
                val record = store.load(workspaceId)
                if (record == null) {
                    updateObservableState(workspaceId, entry) {
                        entry.session = null
                        entry.latestConnectionId = null
                        entry.lastStatus = SandboxStatus.NONE
                        entry.statusSandboxId = null
                        entry.uncertainCreate = false
                        entry.statusEpoch++
                        entry.stateVersion++
                    }
                    return
                }
                if (config.revision.isNotEmpty() && store.revision(workspaceId) != config.revision) {
                    throw SandboxException("Workspace settings were changed. Nothing was executed, try again.")
                }
                entry.stateLock.withLock {
                    if (entry.session?.sandbox?.sandboxID == record.sandboxId) {
                        entry.session = null
                        entry.stateVersion++
                    }
                    entry.statusEpoch++
                }
                E2bApi(http, config).kill(record.sandboxId)
                val cleared = store.clear(workspaceId, record.sandboxId)
                if (cleared) {
                    updateObservableState(workspaceId, entry) {
                        entry.session = null
                        entry.latestConnectionId = null
                        entry.lastStatus = SandboxStatus.NONE
                        entry.statusSandboxId = null
                        entry.uncertainCreate = false
                        entry.pendingAbandonedIds.remove(record.sandboxId)
                        entry.generation++
                        entry.statusEpoch++
                        entry.stateVersion++
                    }
                } else {
                    // store.clear 未命中：重读当前绑定，禁止宣称别的实例已被清空
                    val currentRecord = store.load(workspaceId)
                    updateObservableState(workspaceId, entry) {
                        if (currentRecord == null) {
                            entry.session = null
                            entry.latestConnectionId = null
                            entry.lastStatus = SandboxStatus.NONE
                            entry.statusSandboxId = null
                            entry.uncertainCreate = false
                        } else if (entry.session?.sandbox?.sandboxID == record.sandboxId) {
                            entry.session = null
                        }
                        entry.pendingAbandonedIds.remove(record.sandboxId)
                        entry.generation++
                        entry.statusEpoch++
                        entry.stateVersion++
                    }
                    if (currentRecord != null && currentRecord.sandboxId != record.sandboxId) {
                        throw SandboxException(
                            "Sandbox binding changed while resetting (${record.sandboxId} -> ${currentRecord.sandboxId})",
                        )
                    }
                }
            }
        }
    }

    /**
     * 仅清空本地持久化 sandboxId 与内存会话态（不发远端 kill）。
     * 仅限密钥永久损坏或远端不可达且用户明确二次确认「已前往/将前往控制台核查计费」时调用。
     */
    fun forceClearLocal(workspaceId: String) {
        val entry = entryOf(workspaceId)
        entry.lifecycleLock.withLockInterruptibly {
            withHotReuseBlocked(workspaceId, entry) {
                val record = store.load(workspaceId)
                val cleared = if (record != null) store.clear(workspaceId, record.sandboxId) else true
                val remaining = if (cleared) null else store.load(workspaceId)
                updateObservableState(workspaceId, entry) {
                    if (remaining == null) {
                        entry.session = null
                        entry.latestConnectionId = null
                        entry.lastStatus = SandboxStatus.NONE
                        entry.statusSandboxId = null
                        entry.uncertainCreate = false
                    } else if (record != null && entry.session?.sandbox?.sandboxID == record.sandboxId) {
                        entry.session = null
                    }
                    if (record != null) {
                        entry.pendingAbandonedIds.remove(record.sandboxId)
                    }
                    entry.generation++
                    entry.statusEpoch++
                    entry.stateVersion++
                }
                if (remaining != null && record != null && remaining.sandboxId != record.sandboxId) {
                    throw SandboxException(
                        "Sandbox binding changed while clearing local record (${record.sandboxId} -> ${remaining.sandboxId})",
                    )
                }
            }
        }
    }

    /**
     * 可恢复封门式删除：
     * 1. 在 lifecycleLock 内先校验 `!closing` 并置 `closing = true`、`statusEpoch++`、`session = null`，阻断并发重入；
     * 2. 若需远端 kill 且成功（2xx/404），立即 `store.clear` 再写 `NONE`、`generation++`；
     *    若显式跳过远端终止（`config() == null`），仅清 `session` 与 `generation++`，不提前写 `NONE`；
     * 3. 释放 `lifecycleLock` 后执行 [remove]（关闭 runtimeGate、删 DB 行与清理文件），杜绝跨线程自死锁与锁环；
     * 4. `finally` 仅持 `stateLock`（不重取 `lifecycleLock`）：确认已删库则永久保持 `closing = true` 并移除 Entry，
     *    否则解封以便用户重试。
     */
    fun delete(workspaceId: String, config: () -> SandboxConnectionConfig?, remove: () -> Unit) {
        val entry = entryOf(workspaceId)
        val stoppedKeeperHooks = entry.stateLock.withLock {
            if (entry.activeKeepers.isEmpty()) emptyList() else entry.activeKeepers.toList()
        }
        for (interruptStoppedKeeper in stoppedKeeperHooks) {
            interruptStoppedKeeper()
        }
        var sealed = false
        var removed = false
        try {
            entry.lifecycleLock.withLockInterruptibly {
                entry.stateLock.withLock {
                    if (entries[workspaceId] !== entry || entry.closing) {
                        throw SandboxException("Workspace is being deleted")
                    }
                    entry.closing = true
                    entry.session = null
                    entry.statusEpoch++
                    entry.stateVersion++
                    sealed = true
                }
                val record = store.load(workspaceId)
                if (record != null) {
                    val cfg = config()
                    if (cfg != null) {
                        E2bApi(http, cfg).kill(record.sandboxId)
                        store.clear(workspaceId, record.sandboxId)
                        updateObservableState(workspaceId, entry) {
                            entry.session = null
                            entry.latestConnectionId = null
                            entry.lastStatus = SandboxStatus.NONE
                            entry.statusSandboxId = null
                            entry.uncertainCreate = false
                            entry.pendingAbandonedIds.remove(record.sandboxId)
                            entry.generation++
                            entry.statusEpoch++
                            entry.stateVersion++
                        }
                    } else {
                        // 显式跳过远端终止：远端状态未变，待 remove() 删库确认后再移出，不提前宣称 NONE
                        entry.stateLock.withLock {
                            entry.session = null
                            entry.latestConnectionId = null
                            entry.generation++
                            entry.statusEpoch++
                            entry.stateVersion++
                        }
                    }
                } else {
                    updateObservableState(workspaceId, entry) {
                        entry.session = null
                        entry.latestConnectionId = null
                        entry.lastStatus = SandboxStatus.NONE
                        entry.statusSandboxId = null
                        entry.uncertainCreate = false
                        entry.generation++
                        entry.statusEpoch++
                        entry.stateVersion++
                    }
                }
            }
            remove()
            removed = true
        } finally {
            if (sealed) {
                val dbRowGone = removed || runCatching { store.revision(workspaceId) == null }.getOrDefault(false)
                entry.stateLock.withLock {
                    if (dbRowGone) {
                        entry.session = null
                        entry.statusEpoch++
                        entry.stateVersion++
                    } else {
                        entry.closing = false
                        entry.statusEpoch++
                        entry.stateVersion++
                    }
                }
                if (dbRowGone) {
                    entries.remove(workspaceId, entry)
                }
            }
        }
    }

    /** 串行执行配置修改等互斥操作；操作全程阻止热路径缓存命中并使在途读作废 */
    fun <T> exclusive(workspaceId: String, block: () -> T): T {
        val entry = entryOf(workspaceId)
        return entry.lifecycleLock.withLockInterruptibly {
            withHotReuseBlocked(workspaceId, entry) { block() }
        }
    }

    /**
     * 在沙箱内执行 [block]，[operationMillis] 为本次操作预计最长耗时。
     *
     * @param createIfMissing false 时若尚无持久化实例，直接抛 [SandboxNotCreatedException] 而不创建计费。
     * @param wakeIfPaused false 时若已知暂停或只读查得暂停，直接抛 [SandboxPausedException] 而不唤醒计费。
     * @param retryOnPaused true 时仅当请求尚未送达（502 或本次同一连接确认暂停后的 500）才唤醒并至多重试一次；
     *                      对流式上传或不可重放写操作应传 false。
     */
    fun <T> use(
        workspaceId: String,
        config: SandboxConnectionConfig,
        operationMillis: Long,
        createIfMissing: Boolean = true,
        wakeIfPaused: Boolean = true,
        retryOnPaused: Boolean = true,
        block: (E2bEnvd) -> T,
    ): T {
        val entry = entryOf(workspaceId)
        val operationSeconds = ((operationMillis.coerceAtLeast(0L) / 1000L) + 1L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val (session, generation) = acquireAndEnter(
            workspaceId = workspaceId,
            entry = entry,
            config = config,
            operationSeconds = operationSeconds,
            createIfMissing = createIfMissing,
            wakeIfPaused = wakeIfPaused,
            expectedGeneration = null,
        )
        val leaseKeeper = startLeaseKeeperIfNeeded(
            workspaceId = workspaceId,
            entry = entry,
            initialSession = session,
            generation = generation,
            operationDeadlineMs = now() + operationMillis.coerceAtLeast(0L),
        )
        try {
            return try {
                block(newEnvd(session))
            } catch (e: SandboxException) {
                if (!e.mayBePaused()) throw e
                val probe = checkRemoteStatusOnFailure(workspaceId, entry, session, generation)
                when (probe) {
                    is FailureProbeResult.Adopted -> {
                        if (probe.status == SandboxStatus.LOST) {
                            throw SandboxLostException(session.sandbox.sandboxID)
                        }
                        if (probe.status == SandboxStatus.PAUSED && !wakeIfPaused) {
                            throw SandboxPausedException(session.sandbox.sandboxID)
                        }
                        if (!retryOnPaused || !wakeIfPaused) throw e
                        if (e !is SandboxUnavailableException && probe.status != SandboxStatus.PAUSED) throw e
                        val renewed = reacquireAfterPause(
                            workspaceId = workspaceId,
                            entry = entry,
                            failedSession = session,
                            config = config,
                            operationSeconds = operationSeconds,
                            expectedGeneration = generation,
                            allowReuseNewerSession = e is SandboxUnavailableException,
                            adoptedPaused = probe.status == SandboxStatus.PAUSED,
                            originalError = e,
                        )
                        leaseKeeper?.updateSession(renewed)
                        block(newEnvd(renewed))
                    }
                    FailureProbeResult.Stale -> {
                        val (alreadyLost, nowPaused) = entry.stateLock.withLock {
                            val lost = entry.generation != generation ||
                                (entry.lastStatus == SandboxStatus.LOST && entry.statusSandboxId == session.sandbox.sandboxID)
                            val paused = entry.lastStatus == SandboxStatus.PAUSED &&
                                entry.statusSandboxId == session.sandbox.sandboxID
                            lost to paused
                        }
                        if (alreadyLost) throw SandboxLostException(session.sandbox.sandboxID)
                        if (nowPaused && !wakeIfPaused) throw SandboxPausedException(session.sandbox.sandboxID)
                        // 过时探测绝不能作为 500 重放依据；502 仍保留未送达语义（优先复用其他线程已建新连接）
                        if (e !is SandboxUnavailableException || !retryOnPaused || !wakeIfPaused) throw e
                        val renewed = reacquireAfterPause(
                            workspaceId = workspaceId,
                            entry = entry,
                            failedSession = session,
                            config = config,
                            operationSeconds = operationSeconds,
                            expectedGeneration = generation,
                            allowReuseNewerSession = true,
                            adoptedPaused = false,
                            originalError = e,
                        )
                        leaseKeeper?.updateSession(renewed)
                        block(newEnvd(renewed))
                    }
                    FailureProbeResult.Failed -> {
                        // 探测失败不扩大到 500；502 保留原有未送达语义
                        if (e !is SandboxUnavailableException || !retryOnPaused || !wakeIfPaused) throw e
                        val renewed = reacquireAfterPause(
                            workspaceId = workspaceId,
                            entry = entry,
                            failedSession = session,
                            config = config,
                            operationSeconds = operationSeconds,
                            expectedGeneration = generation,
                            allowReuseNewerSession = true,
                            adoptedPaused = false,
                            originalError = e,
                        )
                        leaseKeeper?.updateSession(renewed)
                        block(newEnvd(renewed))
                    }
                }
            }
        } finally {
            // Stop a departing command’s renewals without interrupting other active commands.
            // 先于 stateLock 减 active 标记本 keeper 停止（不打断在途请求），建立 stopped=true -> active-- 的
            // happens-before 顺序：并发结束时无论谁先减到 0，最后退出者都能识别并中断全部已停但在途的续期，
            // 保留中断机制，防 pause/delete 阻塞 60s；仍有活跃操作（remainingActive > 0）时绝不误杀在途续期。
            leaseKeeper?.stop(interruptInFlight = false)
            val (remainingActive, shortenTarget, keepersToInterrupt) = entry.stateLock.withLock {
                entry.active = (entry.active - 1).coerceAtLeast(0)
                val remaining = entry.active
                val shorten = tryClaimShorteningLocked(workspaceId, entry)
                val toInterrupt = if (remaining == 0 && entry.activeKeepers.isNotEmpty()) {
                    entry.activeKeepers.toList()
                } else {
                    emptyList()
                }
                Triple(remaining, shorten, toInterrupt)
            }
            if (remainingActive == 0) {
                leaseKeeper?.stop(interruptInFlight = true)
                for (interruptStoppedKeeper in keepersToInterrupt) {
                    interruptStoppedKeeper()
                }
            }
            if (shortenTarget != null) {
                launchShortenInBackground(shortenTarget)
            }
        }
    }

    private fun acquireAndEnter(
        workspaceId: String,
        entry: Entry,
        config: SandboxConnectionConfig,
        operationSeconds: Int,
        createIfMissing: Boolean,
        wakeIfPaused: Boolean,
        expectedGeneration: Int?,
    ): Pair<Session, Int> {
        val leaseBudgetSeconds = minOf(operationSeconds, LEASE_CHUNK_SECONDS)
        val idleSeconds = config.effectiveIdleTimeoutSeconds()

        // 热路径：短锁内直接命中未过期、配置一致且无待完成缩租/写操作阻断的会话，零 DB、零网络、不争抢 lifecycleLock
        entry.stateLock.withLock {
            if (entries[workspaceId] !== entry || entry.closing) {
                throw SandboxException("Workspace is being deleted")
            }
            val currentGen = entry.generation
            if (expectedGeneration != null && currentGen != expectedGeneration) {
                throw SandboxLostException()
            }
            val cached = entry.session
            if (
                cached != null &&
                !entry.shortening &&
                entry.hotReuseBlocked == 0 &&
                isSessionReusable(cached, config, leaseBudgetSeconds, idleSeconds)
            ) {
                entry.active++
                entry.statusEpoch++
                return cached to currentGen
            }
        }

        return entry.lifecycleLock.withLockInterruptibly {
            val currentGen = entry.stateLock.withLock {
                if (entries[workspaceId] !== entry || entry.closing) {
                    throw SandboxException("Workspace is being deleted")
                }
                if (expectedGeneration != null && entry.generation != expectedGeneration) {
                    throw SandboxLostException()
                }
                // 慢路径已持 lifecycleLock，绝无在途缩租，无需因 entry.shortening 拒绝复用
                val cached = entry.session
                if (cached != null && isSessionReusable(cached, config, leaseBudgetSeconds, idleSeconds)) {
                    entry.active++
                    entry.statusEpoch++
                    return@withLockInterruptibly cached to entry.generation
                }
                // 未命中：进入写窗口，在读 DB / 发远端请求前先阻断热命中并令旧 GET 作废
                entry.hotReuseBlocked++
                entry.statusEpoch++
                entry.generation
            }

            try {
                val acquired = acquireUnderLifecycleLock(
                    workspaceId = workspaceId,
                    entry = entry,
                    config = config,
                    leaseBudgetSeconds = leaseBudgetSeconds,
                    idleSeconds = idleSeconds,
                    createIfMissing = createIfMissing,
                    wakeIfPaused = wakeIfPaused,
                    generation = currentGen,
                    expectedSandboxId = null,
                )
                updateObservableState(workspaceId, entry) {
                    if (entries[workspaceId] !== entry || entry.closing) {
                        throw SandboxException("Workspace is being deleted")
                    }
                    if (entry.generation != currentGen) {
                        throw SandboxLostException(acquired.sandbox.sandboxID)
                    }
                    entry.session = acquired
                    entry.latestConnectionId = acquired.connectionId
                    entry.lastStatus = SandboxStatus.RUNNING
                    entry.statusSandboxId = acquired.sandbox.sandboxID
                    entry.statusEpoch++
                    entry.stateVersion++
                    entry.active++
                    acquired to currentGen
                }
            } finally {
                entry.stateLock.withLock {
                    entry.hotReuseBlocked = (entry.hotReuseBlocked - 1).coerceAtLeast(0)
                }
            }
        }
    }

    private fun reacquireAfterPause(
        workspaceId: String,
        entry: Entry,
        failedSession: Session,
        config: SandboxConnectionConfig,
        operationSeconds: Int,
        expectedGeneration: Int,
        allowReuseNewerSession: Boolean,
        adoptedPaused: Boolean,
        originalError: SandboxException,
    ): Session {
        val leaseBudgetSeconds = minOf(operationSeconds, LEASE_CHUNK_SECONDS)
        val idleSeconds = config.effectiveIdleTimeoutSeconds()
        return entry.lifecycleLock.withLockInterruptibly {
            val reusableNewer: Session? = entry.stateLock.withLock {
                if (entries[workspaceId] !== entry || entry.closing) {
                    throw SandboxException("Workspace is being deleted")
                }
                if (entry.generation != expectedGeneration) {
                    throw SandboxLostException(failedSession.sandbox.sandboxID)
                }
                val cached = entry.session
                if (
                    cached != null &&
                    cached.connectionId !== failedSession.connectionId &&
                    isSessionReusable(cached, config, leaseBudgetSeconds, idleSeconds)
                ) {
                    if (allowReuseNewerSession) {
                        // 502：另一线程已取得同代同配置可用新连接，直接复用，禁止清掉再连
                        entry.statusEpoch++
                        return@withLock cached
                    } else {
                        // 500：旧 PAUSED 证据已被新连接取代，保留原错不再重放
                        throw originalError
                    }
                }
                if (!allowReuseNewerSession) {
                    // 500 必须仍具备本次同一失败连接的已采纳 PAUSED 证据（不要求缓存仍留旧 session）
                    if (
                        !adoptedPaused ||
                        entry.latestConnectionId !== failedSession.connectionId ||
                        entry.lastStatus != SandboxStatus.PAUSED ||
                        entry.statusSandboxId != failedSession.sandbox.sandboxID
                    ) {
                        throw originalError
                    }
                }
                entry.hotReuseBlocked++
                entry.statusEpoch++
                if (entry.session?.connectionId === failedSession.connectionId) {
                    entry.session = null
                    entry.stateVersion++
                }
                null
            }
            if (reusableNewer != null) return@withLockInterruptibly reusableNewer

            try {
                val renewed = acquireUnderLifecycleLock(
                    workspaceId = workspaceId,
                    entry = entry,
                    config = config,
                    leaseBudgetSeconds = leaseBudgetSeconds,
                    idleSeconds = idleSeconds,
                    createIfMissing = false,
                    wakeIfPaused = true,
                    generation = expectedGeneration,
                    expectedSandboxId = failedSession.sandbox.sandboxID,
                )
                updateObservableState(workspaceId, entry) {
                    if (entries[workspaceId] !== entry || entry.closing) {
                        throw SandboxException("Workspace is being deleted")
                    }
                    if (entry.generation != expectedGeneration) {
                        throw SandboxLostException(renewed.sandbox.sandboxID)
                    }
                    entry.session = renewed
                    entry.latestConnectionId = renewed.connectionId
                    entry.lastStatus = SandboxStatus.RUNNING
                    entry.statusSandboxId = renewed.sandbox.sandboxID
                    entry.statusEpoch++
                    entry.stateVersion++
                    renewed
                }
            } finally {
                entry.stateLock.withLock {
                    entry.hotReuseBlocked = (entry.hotReuseBlocked - 1).coerceAtLeast(0)
                }
            }
        }
    }

    /** 必须持有 [Entry.lifecycleLock] 且已进入 `hotReuseBlocked` 窗口，不可持有 [Entry.stateLock] */
    private fun acquireUnderLifecycleLock(
        workspaceId: String,
        entry: Entry,
        config: SandboxConnectionConfig,
        leaseBudgetSeconds: Int,
        idleSeconds: Int,
        createIfMissing: Boolean,
        wakeIfPaused: Boolean,
        generation: Int,
        expectedSandboxId: String?,
    ): Session {
        val api = E2bApi(http, config)
        val requestedTimeout = leaseBudgetSeconds + idleSeconds
        val record = store.load(workspaceId)
        val startedAt = now()

        if (record == null) {
            if (expectedSandboxId != null) throw SandboxLostException(expectedSandboxId)
            if (!createIfMissing) throw SandboxNotCreatedException()
            val uncertain = entry.stateLock.withLock { entry.uncertainCreate }
            if (uncertain) {
                throw SandboxUncertainCreateException(
                    "A previous sandbox creation request did not receive a response and may already be billing. " +
                        "Check your provider console and reset before creating a new sandbox.",
                )
            }
            when (store.revision(workspaceId)) {
                config.revision -> {
                    val created = createAndPersist(workspaceId, entry, api, config, requestedTimeout)
                    return Session(
                        config = config,
                        scheme = api.baseUrl.scheme,
                        sandbox = created.sandbox,
                        effectiveDomain = created.effectiveDomain,
                        effectivePublicAccess = config.publicAccess,
                        expiresAt = startedAt + requestedTimeout * 1000L,
                    )
                }
                null -> throw SandboxException("Workspace was deleted")
                else -> throw SandboxException("Workspace settings were changed. Nothing was executed, try again.")
            }
        }

        if (expectedSandboxId != null && record.sandboxId != expectedSandboxId) {
            throw SandboxLostException(expectedSandboxId)
        }

        val currentRevision = store.revision(workspaceId)
        if (currentRevision == null) {
            throw SandboxException("Workspace was deleted")
        }
        if (config.revision.isNotEmpty() && currentRevision != config.revision) {
            throw SandboxException("Workspace settings were changed. Nothing was executed, try again.")
        }

        if (!wakeIfPaused) {
            val knownStatus = entry.stateLock.withLock {
                if (entry.statusSandboxId == record.sandboxId) entry.lastStatus else null
            }
            when (knownStatus) {
                SandboxStatus.PAUSED -> throw SandboxPausedException(record.sandboxId)
                SandboxStatus.LOST -> throw SandboxLostException(record.sandboxId)
                else -> {
                    // 冷启动或缓存已驱逐：先发只读 status 检查并走同一采纳逻辑，绝不静默唤醒暂停中的沙箱
                    val probeEpoch = entry.stateLock.withLock {
                        if (entries[workspaceId] !== entry || entry.closing || entry.generation != generation) {
                            throw SandboxStatusSupersededException()
                        }
                        ++entry.statusEpoch
                    }
                    val remoteStatus = api.status(record.sandboxId)
                    val adopted = updateObservableState(workspaceId, entry) {
                        if (
                            entries[workspaceId] === entry &&
                            !entry.closing &&
                            entry.generation == generation &&
                            entry.statusEpoch == probeEpoch
                        ) {
                            applyAdoptedStatusLocked(entry, record.sandboxId, remoteStatus)
                            true
                        } else {
                            false
                        }
                    }
                    if (!adopted) throw SandboxStatusSupersededException()
                    if (remoteStatus == SandboxStatus.PAUSED) throw SandboxPausedException(record.sandboxId)
                    if (remoteStatus == SandboxStatus.LOST) throw SandboxLostException(record.sandboxId)
                    if (remoteStatus != SandboxStatus.RUNNING) {
                        throw SandboxException("Sandbox is not running ($remoteStatus)")
                    }
                }
            }
        }

        // 若有其他活跃操作正持有同实例更长租期，重连时长至少覆盖已有保证（向上取整），不缩短其他操作预算
        val effectiveTimeout = entry.stateLock.withLock {
            val existing = entry.session
            if (entry.active > 0 && existing != null && existing.sandbox.sandboxID == record.sandboxId) {
                val remainingMs = (existing.expiresAt - now()).coerceAtLeast(0L)
                val remainingSec = ((remainingMs + 999L) / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                maxOf(requestedTimeout, remainingSec)
            } else {
                requestedTimeout
            }
        }

        val connectStartedAt = now()
        val connected = try {
            api.connect(record.sandboxId, effectiveTimeout)
        } catch (_: SandboxNotFoundException) {
            // 404 进入 LOST：严格保留持久化 sandboxId，不清空 store
            updateObservableState(workspaceId, entry) {
                if (entries[workspaceId] === entry && !entry.closing && entry.generation == generation) {
                    applyAdoptedStatusLocked(entry, record.sandboxId, SandboxStatus.LOST)
                    entry.statusEpoch++
                }
            }
            throw SandboxLostException(record.sandboxId)
        }
        val canonicalDomain = connected.effectiveDomain.canonical()
        if (record.appliedDomain != canonicalDomain) {
            runCatching { store.updateAppliedDomain(workspaceId, record.sandboxId, canonicalDomain) }
        }
        val effectivePublic = record.appliedPublicAccess ?: config.publicAccess
        return Session(
            config = config,
            scheme = api.baseUrl.scheme,
            sandbox = connected.sandbox,
            effectiveDomain = connected.effectiveDomain,
            effectivePublicAccess = effectivePublic,
            expiresAt = connectStartedAt + effectiveTimeout * 1000L,
        )
    }

    private fun createAndPersist(
        workspaceId: String,
        entry: Entry,
        api: E2bApi,
        config: SandboxConnectionConfig,
        timeoutSeconds: Int,
    ): ValidatedSandbox {
        val created = try {
            api.create(
                timeoutSeconds = timeoutSeconds,
                onAbandonedKillFailed = { abandonedId ->
                    updateObservableState(workspaceId, entry) {
                        if (entries[workspaceId] === entry && !entry.closing) {
                            entry.pendingAbandonedIds.add(abandonedId)
                        }
                    }
                },
                onAbandonedUncertain = {
                    updateObservableState(workspaceId, entry) {
                        if (entries[workspaceId] === entry && !entry.closing) {
                            entry.uncertainCreate = true
                        }
                    }
                },
            )
        } catch (e: SandboxUncertainCreateException) {
            updateObservableState(workspaceId, entry) {
                if (entries[workspaceId] === entry && !entry.closing) {
                    entry.uncertainCreate = true
                }
            }
            throw e
        }
        val newRecord = SandboxRecord(
            sandboxId = created.sandbox.sandboxID,
            appliedDomain = created.effectiveDomain.canonical(),
            appliedPublicAccess = config.publicAccess,
        )
        val saved = try {
            store.saveCreated(workspaceId, config.revision, newRecord)
        } catch (e: Exception) {
            throw discardAbandoned(workspaceId, entry, api, created.sandbox, "Failed to save the new sandbox", e)
        }
        if (!saved) {
            val reason = if (store.revision(workspaceId) == null) {
                "Workspace was deleted"
            } else {
                "Workspace settings were changed while creating the sandbox"
            }
            throw discardAbandoned(workspaceId, entry, api, created.sandbox, reason)
        }
        return created
    }

    private fun discardAbandoned(
        workspaceId: String,
        entry: Entry,
        api: E2bApi,
        sandbox: E2bSandbox,
        reason: String,
        cause: Throwable? = null,
    ): SandboxException {
        if (api.killAbandoned(sandbox.sandboxID)) {
            return SandboxException(reason, cause)
        }
        updateObservableState(workspaceId, entry) {
            if (entries[workspaceId] === entry && !entry.closing) {
                entry.pendingAbandonedIds.add(sandbox.sandboxID)
            }
        }
        return SandboxException(
            "$reason. Its new sandbox ${sandbox.sandboxID} could not be deleted and may keep costing money. " +
                "Delete it in the console of the sandbox provider.",
            cause,
        )
    }

    /**
     * 失败后的只读状态探测：登记前核实原操作代、ID、配置修订与连接身份仍有效，
     * 防止旧连接的迟到错误伪装为新连接查询；按与普通 GET 相同的单次采纳规则提交。
     */
    private fun checkRemoteStatusOnFailure(
        workspaceId: String,
        entry: Entry,
        failedSession: Session,
        generation: Int,
    ): FailureProbeResult {
        val probeEpoch = entry.lifecycleLock.withLockInterruptibly {
            val currentRecord = store.load(workspaceId)
            if (currentRecord == null || currentRecord.sandboxId != failedSession.sandbox.sandboxID) {
                return FailureProbeResult.Stale
            }
            if (failedSession.config.revision.isNotEmpty() && store.revision(workspaceId) != failedSession.config.revision) {
                return FailureProbeResult.Stale
            }
            entry.stateLock.withLock {
                if (
                    entries[workspaceId] !== entry ||
                    entry.closing ||
                    entry.generation != generation
                ) {
                    return@withLock -1L
                }
                if (
                    entry.latestConnectionId != null &&
                    entry.latestConnectionId !== failedSession.connectionId
                ) {
                    return@withLock -1L
                }
                if (entry.session != null && entry.session?.connectionId !== failedSession.connectionId) {
                    return@withLock -1L
                }
                if (entry.lastStatus == SandboxStatus.LOST && entry.statusSandboxId == failedSession.sandbox.sandboxID) {
                    return@withLock -1L
                }
                ++entry.statusEpoch
            }
        }
        if (probeEpoch < 0L) return FailureProbeResult.Stale

        val remoteStatus = try {
            E2bApi(http, failedSession.config).status(failedSession.sandbox.sandboxID)
        } catch (_: IOException) {
            return FailureProbeResult.Failed
        }

        return updateObservableState(workspaceId, entry) {
            if (
                entries[workspaceId] === entry &&
                !entry.closing &&
                entry.generation == generation &&
                entry.statusEpoch == probeEpoch &&
                entry.latestConnectionId === failedSession.connectionId
            ) {
                applyAdoptedStatusLocked(entry, failedSession.sandbox.sandboxID, remoteStatus)
                FailureProbeResult.Adopted(remoteStatus, probeEpoch)
            } else {
                FailureProbeResult.Stale
            }
        }
    }

    /** 必须在 [Entry.stateLock] 内调用；单次原子采纳远端状态、撤销复用与首次 LOST 升代 */
    private fun applyAdoptedStatusLocked(entry: Entry, sandboxId: String, status: SandboxStatus) {
        val alreadyLostSameInstance = entry.lastStatus == SandboxStatus.LOST && entry.statusSandboxId == sandboxId
        entry.lastStatus = status
        entry.statusSandboxId = sandboxId
        when (status) {
            SandboxStatus.RUNNING -> Unit
            SandboxStatus.PAUSED -> {
                if (entry.session?.sandbox?.sandboxID == sandboxId) {
                    entry.session = null
                    entry.stateVersion++
                }
            }
            SandboxStatus.LOST -> {
                if (entry.session?.sandbox?.sandboxID == sandboxId) {
                    entry.session = null
                    entry.stateVersion++
                }
                if (!alreadyLostSameInstance) {
                    entry.generation++
                    entry.stateVersion++
                }
            }
            SandboxStatus.NONE -> {
                entry.session = null
                entry.latestConnectionId = null
                entry.statusSandboxId = null
                entry.stateVersion++
            }
        }
    }

    /** 必须在 [Entry.lifecycleLock] 内调用；嵌套对称维护 `hotReuseBlocked` 并在进入前令旧读失效 */
    private inline fun <T> withHotReuseBlocked(workspaceId: String, entry: Entry, block: () -> T): T {
        entry.stateLock.withLock {
            if (entries[workspaceId] !== entry || entry.closing) {
                throw SandboxException("Workspace is being deleted")
            }
            entry.hotReuseBlocked++
            entry.statusEpoch++
        }
        try {
            return block()
        } finally {
            entry.stateLock.withLock {
                entry.hotReuseBlocked = (entry.hotReuseBlocked - 1).coerceAtLeast(0)
            }
        }
    }

    /** 必须在 [Entry.stateLock] 内调用；若满足缩短条件且未在缩短中，抢占标记并捕获目标连接与代数 */
    private fun tryClaimShorteningLocked(workspaceId: String, entry: Entry): ShortenTarget? {
        if (entry.shortening || entry.active != 0 || entry.closing || entries[workspaceId] !== entry) return null
        val session = entry.session ?: return null
        if (session.config.dialect == SandboxDialect.QWEN) return null
        val idleSeconds = session.config.effectiveIdleTimeoutSeconds()
        if (session.expiresAt - now() <= (idleSeconds + SHORTEN_THRESHOLD_SECONDS) * 1000L) return null
        entry.shortening = true
        return ShortenTarget(
            workspaceId = workspaceId,
            entry = entry,
            generation = entry.generation,
            connectionId = session.connectionId,
        )
    }

    /**
     * 长命令结束后异步将租期缩短回空闲时长，省去多余计费。
     * 在 lifecycleLock 内串行远端 setTimeout（始终在 stateLock 之外），防止与新连接/暂停/终止交错。
     */
    private fun launchShortenInBackground(initialTarget: ShortenTarget) {
        Thread({
            var target: ShortenTarget? = initialTarget
            while (target != null) {
                target = runShortenAttempt(target)
            }
        }, "sandbox-shorten").apply { isDaemon = true }.start()
    }

    private fun runShortenAttempt(target: ShortenTarget): ShortenTarget? {
        val entry = target.entry
        val workspaceId = target.workspaceId
        var attempted = false
        var followUp: ShortenTarget? = null
        try {
            entry.lifecycleLock.withLockInterruptibly {
                val snapshot = entry.stateLock.withLock {
                    if (
                        entries[workspaceId] !== entry ||
                        entry.closing ||
                        entry.active != 0 ||
                        entry.generation != target.generation
                    ) {
                        return@withLock null
                    }
                    val s = entry.session ?: return@withLock null
                    if (s.connectionId !== target.connectionId) return@withLock null
                    if (s.config.dialect == SandboxDialect.QWEN) return@withLock null
                    val idleSeconds = s.config.effectiveIdleTimeoutSeconds()
                    if (s.expiresAt - now() <= (idleSeconds + SHORTEN_THRESHOLD_SECONDS) * 1000L) return@withLock null
                    entry.hotReuseBlocked++
                    entry.statusEpoch++
                    s to idleSeconds
                } ?: return@withLockInterruptibly

                val (session, idleSeconds) = snapshot
                attempted = true
                try {
                    val startedAt = now()
                    try {
                        E2bApi(http, session.config).setTimeout(session.sandbox.sandboxID, idleSeconds)
                        val shortenedAt = startedAt + idleSeconds * 1000L
                        entry.stateLock.withLock {
                            val current = entry.session
                            if (
                                entries[workspaceId] === entry &&
                                !entry.closing &&
                                entry.generation == target.generation &&
                                current === session
                            ) {
                                entry.session = current.copy(expiresAt = minOf(current.expiresAt, shortenedAt))
                                entry.statusEpoch++
                            }
                        }
                    } catch (_: SandboxNotFoundException) {
                        updateObservableState(workspaceId, entry) {
                            if (entries[workspaceId] === entry && !entry.closing && entry.generation == target.generation) {
                                applyAdoptedStatusLocked(entry, session.sandbox.sandboxID, SandboxStatus.LOST)
                                entry.statusEpoch++
                            }
                        }
                    } catch (_: Throwable) {
                        // 断流或中断后远端可能已改短：不再承诺旧长租，将保证期限降到不高于可能的短租
                        val conservativeExpiresAt = startedAt + idleSeconds * 1000L
                        entry.stateLock.withLock {
                            val current = entry.session
                            if (
                                entries[workspaceId] === entry &&
                                !entry.closing &&
                                entry.generation == target.generation &&
                                current === session
                            ) {
                                entry.session = current.copy(expiresAt = minOf(current.expiresAt, conservativeExpiresAt))
                                entry.statusEpoch++
                            }
                        }
                    }
                } finally {
                    entry.stateLock.withLock {
                        entry.hotReuseBlocked = (entry.hotReuseBlocked - 1).coerceAtLeast(0)
                    }
                }
            }
        } catch (_: Throwable) {
            // 等待锁时被中断等异常：由 finally 统一释放标记
        } finally {
            followUp = entry.stateLock.withLock {
                entry.shortening = false
                val current = entry.session
                if (!attempted) {
                    // 若因 active != 0 跳过且最后操作恰在释放标记前退出，补一次回缩
                    tryClaimShorteningLocked(workspaceId, entry)
                } else if (
                    current != null &&
                    (entry.generation != target.generation || current.connectionId !== target.connectionId)
                ) {
                    // 仅对换代/新连接补回缩；同一连接失败本身不自旋重试
                    tryClaimShorteningLocked(workspaceId, entry)
                } else {
                    null
                }
            }
        }
        return followUp
    }

    /**
     * 长操作按需租期保活：当操作剩余预算超出当前租期（例如 600s 命令分片续期）时，
     * 在 lifecycleLock 内串行续期并在短锁内按精确来源快照核对回写，操作结束即刻停止。
     */
    private fun startLeaseKeeperIfNeeded(
        workspaceId: String,
        entry: Entry,
        initialSession: Session,
        generation: Int,
        operationDeadlineMs: Long,
    ): LeaseKeeper? {
        val idleMs = initialSession.config.effectiveIdleTimeoutSeconds() * 1000L
        if (initialSession.expiresAt >= operationDeadlineMs + idleMs / 2) return null
        return LeaseKeeper(workspaceId, entry, initialSession, generation, operationDeadlineMs).also { keeper ->
            entry.stateLock.withLock { entry.activeKeepers.add(keeper.interruptIfStoppedHook) }
            keeper.start()
        }
    }

    private inner class LeaseKeeper(
        private val workspaceId: String,
        private val entry: Entry,
        initialSession: Session,
        private val generation: Int,
        private val operationDeadlineMs: Long,
    ) {
        private val expectedSandboxId: String = initialSession.sandbox.sandboxID
        private val expectedConfig: SandboxConnectionConfig = initialSession.config

        @Volatile
        private var lastKnownSession: Session = initialSession
        private val stopped = AtomicBoolean(false)
        private val stopLatch = CountDownLatch(1)

        @Volatile
        private var thread: Thread? = null

        /** 最后一个活跃操作结束时，对此前已停止但仍卡在在途网络中的旧续期线程补发中断 */
        val interruptIfStoppedHook: () -> Unit = {
            if (stopped.get()) {
                thread?.interrupt()
            }
        }

        fun updateSession(session: Session) {
            lastKnownSession = session
        }

        fun start() {
            val worker = Thread(::runLoop, "sandbox-lease-renew").apply { isDaemon = true }
            thread = worker
            worker.start()
        }

        /**
         * 停止本操作对应的续期器：
         * - 始终立刻标记 stopped 并唤醒休眠中的线程；
         * - 仅在 [interruptInFlight] 为 true（最后一个活跃操作结束）时中断在途续期请求，
         *   避免重叠长命令先一条结束时打断另一条所需续期，同时保留中断机制，防 pause/delete 阻塞 60s。
         */
        fun stop(interruptInFlight: Boolean = true) {
            if (stopped.compareAndSet(false, true)) {
                stopLatch.countDown()
            }
            if (interruptInFlight) {
                thread?.interrupt()
            }
        }

        private fun runLoop() {
            try {
                while (!stopped.get()) {
                    val waitMs = entry.stateLock.withLock {
                        if (entries[workspaceId] !== entry || entry.closing || entry.generation != generation) {
                            return
                        }
                        if (
                            (entry.lastStatus == SandboxStatus.PAUSED || entry.lastStatus == SandboxStatus.LOST) &&
                            entry.statusSandboxId == expectedSandboxId
                        ) {
                            return
                        }
                        val current = entry.session
                        val basis = if (
                            current != null &&
                            current.sandbox.sandboxID == expectedSandboxId &&
                            current.config == expectedConfig
                        ) {
                            current
                        } else {
                            lastKnownSession
                        }
                        val remainingOpMs = operationDeadlineMs - now()
                        if (remainingOpMs <= 0L) return
                        val idleSeconds = basis.config.effectiveIdleTimeoutSeconds()
                        if (basis.expiresAt >= operationDeadlineMs + idleSeconds * 500L) return
                        val renewAtMs = basis.expiresAt - (idleSeconds + LEASE_RENEW_LEAD_SECONDS) * 1000L
                        (renewAtMs - now()).coerceAtLeast(MIN_RENEW_SLEEP_MS)
                    }

                    try {
                        if (stopLatch.await(waitMs, TimeUnit.MILLISECONDS)) return
                    } catch (_: InterruptedException) {
                        return
                    }
                    if (stopped.get()) return

                    var shouldExit = false
                    var shortenAfterCommit: ShortenTarget? = null
                    try {
                        entry.lifecycleLock.withLockInterruptibly {
                            if (stopped.get()) return
                            val record = store.load(workspaceId)
                            if (record == null || record.sandboxId != expectedSandboxId) return
                            if (expectedConfig.revision.isNotEmpty() && store.revision(workspaceId) != expectedConfig.revision) {
                                return
                            }

                            val renewSpec = entry.stateLock.withLock {
                                // store.load/revision 期间尚未置 hotReuseBlocked，
                                // 入短锁必须复检 stopped，杜绝已结束命令逃逸发网或在 QWEN idle>=480s 下误清活跃会话。
                                if (stopped.get()) return
                                if (entries[workspaceId] !== entry || entry.closing || entry.generation != generation) {
                                    return
                                }
                                if (
                                    (entry.lastStatus == SandboxStatus.PAUSED || entry.lastStatus == SandboxStatus.LOST) &&
                                    entry.statusSandboxId == expectedSandboxId
                                ) {
                                    return
                                }
                                // 始终以 Entry 当前有效会话为唯一来源，绝不回写睡前旧凭据或复活已撤销缓存
                                val current = entry.session ?: return
                                if (current.sandbox.sandboxID != expectedSandboxId || current.config != expectedConfig) {
                                    return
                                }
                                val remainingOpMs = operationDeadlineMs - now()
                                if (remainingOpMs <= 0L) return
                                val idleSeconds = current.config.effectiveIdleTimeoutSeconds()
                                if (current.expiresAt >= operationDeadlineMs + idleSeconds * 500L) return

                                val remainingSeconds = ((remainingOpMs / 1000L) + 1L)
                                    .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                val desiredTimeout = minOf(remainingSeconds, LEASE_CHUNK_SECONDS) + idleSeconds
                                val desiredExpiresAt = now() + desiredTimeout * 1000L
                                // 已有更长操作保证了更长租期，或尚未到提前量窗口：绝不缩短他人租期，改为继续等待
                                if (
                                    current.expiresAt >= desiredExpiresAt ||
                                    current.expiresAt - now() > (idleSeconds + LEASE_RENEW_LEAD_SECONDS) * 1000L
                                ) {
                                    lastKnownSession = current
                                    return@withLock null
                                }
                                entry.hotReuseBlocked++
                                entry.statusEpoch++
                                current to desiredTimeout
                            } ?: return@withLockInterruptibly

                            val (session, desiredTimeout) = renewSpec
                            try {
                                val startedAt = now()
                                val api = E2bApi(http, session.config)
                                val renewed = when (session.config.dialect) {
                                    SandboxDialect.E2B -> {
                                        api.setTimeout(session.sandbox.sandboxID, desiredTimeout)
                                        session.copy(expiresAt = startedAt + desiredTimeout * 1000L)
                                    }
                                    SandboxDialect.QWEN -> {
                                        val connected = api.connect(session.sandbox.sandboxID, desiredTimeout)
                                        val canonicalDomain = connected.effectiveDomain.canonical()
                                        if (record.appliedDomain != canonicalDomain) {
                                            runCatching {
                                                store.updateAppliedDomain(workspaceId, record.sandboxId, canonicalDomain)
                                            }
                                        }
                                        Session(
                                            config = session.config,
                                            scheme = session.scheme,
                                            sandbox = connected.sandbox,
                                            effectiveDomain = connected.effectiveDomain,
                                            effectivePublicAccess = session.effectivePublicAccess,
                                            expiresAt = startedAt + desiredTimeout * 1000L,
                                        )
                                    }
                                }
                                lastKnownSession = renewed
                                // 即便期间收到 stop，已成功落远端的续期仍如实结算到同一来源快照；若 active==0 则按条件回缩
                                shortenAfterCommit = entry.stateLock.withLock {
                                    if (
                                        entries[workspaceId] === entry &&
                                        !entry.closing &&
                                        entry.generation == generation &&
                                        entry.session === session
                                    ) {
                                        entry.session = renewed
                                        if (session.config.dialect == SandboxDialect.QWEN) {
                                            entry.latestConnectionId = renewed.connectionId
                                        }
                                        entry.statusEpoch++
                                        entry.stateVersion++
                                        if (entry.active == 0) {
                                            tryClaimShorteningLocked(workspaceId, entry)
                                        } else {
                                            null
                                        }
                                    } else {
                                        null
                                    }
                                }
                            } catch (_: SandboxNotFoundException) {
                                updateObservableState(workspaceId, entry) {
                                    if (entries[workspaceId] === entry && !entry.closing && entry.generation == generation) {
                                        applyAdoptedStatusLocked(entry, session.sandbox.sandboxID, SandboxStatus.LOST)
                                        entry.statusEpoch++
                                    }
                                }
                                shouldExit = true
                            } catch (_: InterruptedException) {
                                // 按方言处理保活中断
                                // - E2B setTimeout 只延租不换 token，原 expiresAt 仍是保守下界，保留 entry.session；
                                //   若此时 active == 0 允许按条件走回缩；
                                // - QWEN connect 可能换 token，远端结果未知时撤销缓存复用（不碰在途局部引用）。
                                shortenAfterCommit = entry.stateLock.withLock {
                                    if (
                                        entries[workspaceId] === entry &&
                                        !entry.closing &&
                                        entry.generation == generation &&
                                        entry.session === session
                                    ) {
                                        entry.statusEpoch++
                                        when (session.config.dialect) {
                                            SandboxDialect.QWEN -> {
                                                entry.session = null
                                                entry.stateVersion++
                                                null
                                            }
                                            SandboxDialect.E2B -> {
                                                if (entry.active == 0) {
                                                    tryClaimShorteningLocked(workspaceId, entry)
                                                } else {
                                                    null
                                                }
                                            }
                                        }
                                    } else {
                                        null
                                    }
                                }
                                shouldExit = true
                            } catch (_: IOException) {
                                // 续期失败不得虚报成功，留待下一轮重试
                            } finally {
                                entry.stateLock.withLock {
                                    entry.hotReuseBlocked = (entry.hotReuseBlocked - 1).coerceAtLeast(0)
                                }
                            }
                        }
                    } catch (_: InterruptedException) {
                        return
                    }
                    shortenAfterCommit?.let(::launchShortenInBackground)
                    if (shouldExit) return
                }
            } finally {
                entry.stateLock.withLock { entry.activeKeepers.remove(interruptIfStoppedHook) }
            }
        }
    }

    private fun isSessionReusable(
        cached: Session,
        config: SandboxConnectionConfig,
        leaseBudgetSeconds: Int,
        idleSeconds: Int,
    ): Boolean {
        if (cached.config != config) return false
        val minimumRemainingSeconds = leaseBudgetSeconds + idleSeconds / 2
        return cached.expiresAt - now() >= minimumRemainingSeconds * 1000L
    }

    private fun newEnvd(session: Session): E2bEnvd = E2bEnvd(
        http = http,
        scheme = session.scheme,
        effectiveDomain = session.effectiveDomain,
        sandbox = session.sandbox,
        publicAccess = session.effectivePublicAccess,
    )

    private fun entryOf(workspaceId: String): Entry =
        entries.computeIfAbsent(workspaceId) { Entry(nextEntryId.incrementAndGet()) }

    private inline fun <T> ReentrantLock.withLockInterruptibly(block: () -> T): T {
        lockInterruptibly()
        try {
            return block()
        } finally {
            unlock()
        }
    }

    private companion object {
        const val SHORTEN_THRESHOLD_SECONDS = 60
        const val LEASE_CHUNK_SECONDS = 300
        const val LEASE_RENEW_LEAD_SECONDS = 60
        const val MIN_RENEW_SLEEP_MS = 10_000L

        val EMPTY_PROJECTION = RuntimeProjection(
            status = null,
            statusSandboxId = null,
            sessionSandboxId = null,
            sessionDomain = null,
            uncertainCreate = false,
            pendingAbandonedSandboxIds = emptyList(),
            stateVersion = 0L,
            generation = 0,
            entryId = 0L,
        )

        /**
         * 独立派生沙箱专用 OkHttpClient：
         * 保留调用方的代理、DNS、TLS 与连接池设置，清空全部拦截器防止令牌/响应体落入全局日志，
         * 显式禁用重定向与连接故障自动重发。
         */
        fun hardenSandboxHttpClient(base: OkHttpClient): OkHttpClient = base.newBuilder().apply {
            interceptors().clear()
            networkInterceptors().clear()
            followRedirects(false)
            followSslRedirects(false)
            retryOnConnectionFailure(false)
        }.build()
    }
}
