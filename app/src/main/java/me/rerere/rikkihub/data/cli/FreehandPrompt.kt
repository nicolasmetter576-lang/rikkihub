package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** One explicit user prompt. The local probe never counts as either of the AGY callbacks. */
internal class FreehandPrompt(
    val sessionId: String,
    val owner: Job,
    val turnKey: String,
    private val nonce: String,
    private val restored: Boolean,
    private val current: suspend () -> Boolean,
    private val persistOrigin: suspend () -> Unit,
    earlyStart: Boolean = false,
    private val requireProbe: Boolean = true,
    private val needsOrigin: Boolean = !restored,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<FreehandPrompt> {
        private const val MISSING_RECEIPT = "未收到本次 Antigravity 执行检查回执，请核对本轮结果。"
    }

    class MissingReceipt(val prompt: FreehandPrompt) : IllegalStateException(MISSING_RECEIPT)

    private var probeReceived = false
    private var active: (() -> Boolean)? = null
    private var claimed = false
    private var sent = false
    private var started = earlyStart
    private var invoked = false
    private var stopped = false
    @Volatile var observedAction = false
        private set
    @Volatile var observedToolActivity = false
        private set

    fun noteAction() {
        observedAction = true
    }

    fun noteToolActivity() {
        observedAction = true
        observedToolActivity = true
    }

    @Synchronized
    fun receiveProbe(id: String?, value: String?): Boolean {
        if (!owner.isActive || stopped || claimed || probeReceived || sessionId != id || nonce != value) return false
        probeReceived = true
        return true
    }

    @Synchronized
    fun probed(): Boolean = probeReceived && !stopped

    @Synchronized
    fun activate(bound: () -> Boolean) {
        check((!requireProbe || probeReceived) && !stopped && owner.isActive && active == null) { FREEHAND_CHECK_FAILED }
        active = bound
    }

    @Synchronized
    fun revoke() {
        stopped = true
    }

    private fun valid(id: String?) = !stopped && owner.isActive && sessionId == id && active?.invoke() == true

    suspend fun write(id: String?, beforeOutput: (suspend () -> Unit)? = null, send: () -> Unit) {
        synchronized(this) {
            check(valid(id) && !claimed) { FREEHAND_CHECK_FAILED }
            claimed = true
        }
        try {
            check(current()) { FREEHAND_CHECK_FAILED }
            beforeOutput?.invoke()
            synchronized(this) {
                check(valid(id)) { FREEHAND_CHECK_FAILED }
                sent = true
                send()
            }
        } catch (failure: Throwable) {
            revoke()
            throw failure
        }
    }

    @Synchronized
    fun nextPart(id: String) {
        check(valid(id) && claimed && sent && invoked) { FREEHAND_CHECK_FAILED }
        claimed = false
        sent = false
        invoked = false
    }

    @Synchronized
    fun sessionStart(id: String?) {
        if (sent && valid(id)) started = true
    }

    suspend fun preInvocation(id: String?): Boolean {
        noteAction()
        val allowed = synchronized(this) { valid(id) && sent && (started || restored) }
        val live = try {
            allowed && current()
        } catch (cancel: CancellationException) {
            revoke()
            throw cancel
        } catch (_: Exception) {
            false
        }
        return synchronized(this) {
            if (!live || !valid(id)) {
                stopped = true
                false
            } else {
                invoked = true
                true
            }
        }
    }

    @Synchronized
    fun canExecute(id: String?): Boolean = invoked && valid(id)

    suspend fun confirm(result: AcpPromptResult? = null) {
        val confirmed = synchronized(this) {
            val currentTurn = valid(sessionId)
            stopped = true
            check(currentTurn) { MISSING_RECEIPT }
            invoked
        }
        if (!confirmed) {
            // Pure-text turns with no observed action must not fail just because the optional
            // PreInvocation hook receipt did not arrive. The permit is already revoked above,
            // so execution rights are never granted without a verified hook invocation.
            check(sent && !observedAction && result?.hasExplicitStopReason == true &&
                result.stopReason == "end_turn" && !result.parked && !result.handoffUncertain
            ) { MISSING_RECEIPT }
            val live = try {
                current()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                false
            }
            check(live && owner.isActive && active?.invoke() == true && !observedAction) { MISSING_RECEIPT }
        }
        if (needsOrigin && (!restored || confirmed)) persistOrigin()
    }
}

internal const val FREEHAND_CHECK_FAILED = "Antigravity 本机执行检查未通过，本轮未发送。"
