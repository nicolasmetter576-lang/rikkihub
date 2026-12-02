package me.rerere.rikkihub.ui.floating.assistive

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class AssistiveSelectionStore(
    private val clock: () -> Long,
    private val scope: CoroutineScope,
) {
    data class Snapshot(val text: String, val packageName: String, val windowId: Int, val capturedAt: Long)
    private data class Frozen(val snapshot: Snapshot, val expiresAt: Long)

    private var live: Snapshot? = null
    private var frozen: Frozen? = null
    private var liveExpiry: Job? = null
    private var frozenExpiry: Job? = null

    @Synchronized
    fun capture(text: String?, packageName: String, windowId: Int) {
        liveExpiry?.cancel()
        live = text?.takeIf { it.isNotBlank() }?.let { Snapshot(it, packageName, windowId, clock()) }
        val snapshot = live ?: return
        liveExpiry = scope.launch {
            delay(LIVE_TTL_MS)
            synchronized(this@AssistiveSelectionStore) {
                if (live === snapshot) live = null
            }
        }
    }

    @Synchronized
    fun onWindowChanged(packageName: String, windowId: Int, ownPackage: String, className: String? = null) {
        if (packageName == ownPackage && className != ROUTE_ACTIVITY_CLASS) return
        val l = live
        val f = frozen?.snapshot
        if ((l != null && (l.packageName != packageName || l.windowId != windowId)) ||
            (f != null && (f.packageName != packageName || f.windowId != windowId))
        ) clear()
    }

    @Synchronized
    fun clear() {
        live = null
        liveExpiry?.cancel()
        clearFrozen()
    }

    @Synchronized
    fun current(): Snapshot? {
        if (live?.let { clock() - it.capturedAt >= LIVE_TTL_MS } == true) {
            live = null
            liveExpiry?.cancel()
        }
        return live
    }

    @Synchronized
    fun freezeForGesture() {
        clearFrozen()
        val snapshot = current() ?: return
        val now = clock()
        val expiresAt = minOf(now + GESTURE_TTL_MS, snapshot.capturedAt + LIVE_TTL_MS)
        val copy = Frozen(snapshot, expiresAt)
        frozen = copy
        frozenExpiry = scope.launch {
            delay(expiresAt - now)
            synchronized(this@AssistiveSelectionStore) {
                if (frozen === copy) frozen = null
            }
        }
    }

    @Synchronized
    fun consumeForGesture(): Snapshot? {
        val snapshot = frozen?.takeIf { clock() < it.expiresAt }?.snapshot
        clearFrozen()
        return snapshot ?: current()
    }

    private fun clearFrozen() {
        frozen = null
        frozenExpiry?.cancel()
    }

    companion object {
        const val LIVE_TTL_MS = 300_000L
        const val GESTURE_TTL_MS = 30_000L
        private const val ROUTE_ACTIVITY_CLASS = "me.rerere.rikkihub.RouteActivity"
        val shared by lazy {
            AssistiveSelectionStore(SystemClock::elapsedRealtime, CoroutineScope(Dispatchers.Main + SupervisorJob()))
        }
    }
}
