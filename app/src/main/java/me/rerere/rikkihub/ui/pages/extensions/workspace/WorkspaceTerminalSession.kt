package me.rerere.rikkihub.ui.pages.extensions.workspace

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.core.net.toUri
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import me.rerere.workspace.WorkspaceExitBarrier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * App terminal tab. The bash process is started by [me.rerere.workspace.WorkspaceInteractiveShell]
 * (same PTY path as persistent bash and Web terminals); Termux's emulator attaches to a
 * duplicate of its PTY master through the libtermux attach bridge.
 */
internal fun createWorkspaceTerminalSession(
    pty: me.rerere.workspace.WorkspacePty,
    client: WorkspaceTerminalSessionClient,
    root: String,
    scope: kotlinx.coroutines.CoroutineScope,
): Pair<TerminalSession, String> {
    val fd = pty.attachTerminalFd()
    val token = java.util.UUID.randomUUID().toString()
    client.attachedPty = pty
    // Native code owns this fd until the session claims it (or forget()).
    me.rerere.rikkihub.terminal.RemotePtyNative.register(token, fd.detachFd())
    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
        val code = runCatching { pty.awaitExit() }.getOrDefault(-1)
        client.stopResizing()
        me.rerere.rikkihub.terminal.RemotePtyNative.markExited(token, code)
        me.rerere.rikkihub.terminal.RemotePtyNative.forget(token)
        client.exitBarrier.signalExit()
    }
    val terminal = TerminalSession(
        me.rerere.rikkihub.terminal.RemotePtyNative.COMMAND_PREFIX + token,
        "/",
        emptyArray(),
        emptyArray(),
        2_000,
        client,
    ).apply { mSessionName = root }
    return terminal to token
}

internal class WorkspaceTerminalSessionClient(
    private val context: Context,
    private val onTitleUpdated: (String?) -> Unit,
    private val onFinished: () -> Unit,
    resizeScope: CoroutineScope? = null,
    private val resizeDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : TerminalSessionClient {
    /**
     * 进程退出栅栏：libtermux 的 waitFor 线程是唯一 native waiter（waitpid 只发生一次），
     * 它经 MainThreadHandler MSG_PROCESS_EXITED 调到 [onSessionFinished] —— 回调里只
     * signalExit，绝不在 AndroidHandler 线程死等，awaiter 也绝不再 waitpid。
     */
    val exitBarrier = WorkspaceExitBarrier()
    var terminalView: TerminalView? = null
    @Volatile
    internal var attachedPty: me.rerere.workspace.WorkspacePty? = null

    private val ownedResizeScope: CoroutineScope? =
        if (resizeScope == null) CoroutineScope(SupervisorJob() + resizeDispatcher) else null
    private val effectiveResizeScope: CoroutineScope = resizeScope ?: ownedResizeScope!!
    private val resizeLock = Any()
    private var appliedRows = -1
    private var appliedCols = -1
    private var pendingRows = -1
    private var pendingCols = -1
    private var resizeWorkerRunning = false
    private var resizeClosed = false
    private var resizeJob: Job? = null

    /**
     * 供关闭路径 suspend 等待真实退出；已 finished 的会话立即返回 true，
     * 超时返回 false 由调用方决定（不谎称已关闭）。
     */
    suspend fun awaitClosed(timeoutMillis: Long = TERMINAL_CLOSE_AWAIT_MS): Boolean =
        exitBarrier.awaitClosed(timeoutMillis)

    /** drain 协程用：无界等到退出信号才返回（record 只在证明退出后出表）。 */
    suspend fun awaitFinished() = exitBarrier.awaitFinished()

    /**
     * Requests a coalesced async PTY resize off the Main thread.
     * Rapid layout/keyboard size updates overwrite [pendingRows]/[pendingCols]; if a worker is already
     * running we never short-circuit against [appliedRows]/[appliedCols] (prevents A->B->A drops).
     * Failed resizes leave [appliedRows]/[appliedCols] unchanged so the same size can be retried.
     */
    internal fun requestResize(rows: Int, cols: Int) {
        if (rows <= 0 || cols <= 0) return
        val shouldStart = synchronized(resizeLock) {
            if (resizeClosed) return
            if (!resizeWorkerRunning && rows == appliedRows && cols == appliedCols) return
            pendingRows = rows
            pendingCols = cols
            if (resizeWorkerRunning) {
                false
            } else {
                resizeWorkerRunning = true
                true
            }
        }
        if (!shouldStart) return
        val job = effectiveResizeScope.launch(resizeDispatcher) {
            try {
                while (true) {
                    val target = synchronized(resizeLock) {
                        if (resizeClosed || pendingRows <= 0 || pendingCols <= 0) {
                            resizeWorkerRunning = false
                            return@launch
                        }
                        val r = pendingRows
                        val c = pendingCols
                        pendingRows = -1
                        pendingCols = -1
                        if (r == appliedRows && c == appliedCols) {
                            if (pendingRows <= 0 || pendingCols <= 0) {
                                resizeWorkerRunning = false
                                return@launch
                            }
                            null
                        } else {
                            r to c
                        }
                    } ?: continue

                    val pty = attachedPty
                    if (pty == null) {
                        synchronized(resizeLock) { resizeWorkerRunning = false }
                        return@launch
                    }
                    val ok = try {
                        pty.resize(target.first, target.second)
                        true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        Log.w("WorkspaceTerminal", "Async PTY resize (${target.first}x${target.second}) failed", error)
                        false
                    }
                    synchronized(resizeLock) {
                        if (ok) {
                            appliedRows = target.first
                            appliedCols = target.second
                        }
                        if (resizeClosed || pendingRows <= 0 || pendingCols <= 0) {
                            resizeWorkerRunning = false
                            return@launch
                        }
                    }
                }
            } finally {
                synchronized(resizeLock) {
                    resizeWorkerRunning = false
                }
            }
        }
        synchronized(resizeLock) {
            if (resizeClosed) {
                job.cancel()
            } else {
                resizeJob = job
            }
        }
    }

    internal fun syncEmulatorSize(session: TerminalSession?) {
        val emulator = session?.emulator ?: return
        requestResize(emulator.mRows, emulator.mColumns)
    }

    internal fun stopResizing() {
        val jobToCancel = synchronized(resizeLock) {
            resizeClosed = true
            pendingRows = -1
            pendingCols = -1
            val current = resizeJob
            resizeJob = null
            current
        }
        jobToCancel?.cancel()
        ownedResizeScope?.cancel()
    }

    override fun onTextChanged(changedSession: TerminalSession) {
        syncEmulatorSize(changedSession)
        terminalView?.onScreenUpdated()
    }

    override fun onTitleChanged(changedSession: TerminalSession) {
        onTitleUpdated(changedSession.title)
    }

    override fun onSessionFinished(finishedSession: TerminalSession) {
        stopResizing()
        exitBarrier.signalExit()
        terminalView?.onScreenUpdated()
        onFinished()
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("terminal", text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()
            ?: return
        val bytes = text.toByteArray()
        session.write(bytes, 0, bytes.size)
    }

    override fun onBell(session: TerminalSession) = Unit

    override fun onColorsChanged(session: TerminalSession) {
        terminalView?.invalidate()
    }

    override fun onTerminalCursorStateChange(state: Boolean) {
        terminalView?.invalidate()
    }

    override fun getTerminalCursorStyle(): Int =
        TerminalEmulator.DEFAULT_TERMINAL_CURSOR_STYLE

    override fun logError(tag: String, message: String) {
        Log.e(tag, message)
    }

    override fun logWarn(tag: String, message: String) {
        Log.w(tag, message)
    }

    override fun logInfo(tag: String, message: String) {
        Log.i(tag, message)
    }

    override fun logDebug(tag: String, message: String) {
        Log.d(tag, message)
    }

    override fun logVerbose(tag: String, message: String) {
        Log.v(tag, message)
    }

    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
        Log.e(tag, message, e)
    }

    override fun logStackTrace(tag: String, e: Exception) {
        Log.e(tag, "Terminal error", e)
    }
}

internal class WorkspaceTerminalViewClient(
    private val context: Context,
    private val onEmulatorSizeChanged: () -> Unit = {},
) : TerminalViewClient {
    var terminalView: TerminalView? = null
    var controlDown: Boolean = false
    var altDown: Boolean = false

    override fun onScale(scale: Float): Float = scale.coerceIn(0.8f, 1.25f)

    override fun onSingleTapUp(e: MotionEvent) {
        if (openUrlAtTap(e)) return
        focusAndShowKeyboard()
    }

    /**
     * 检测点击位置是否落在一个 URL 上, 是则用浏览器打开并返回 true.
     * TerminalView 0.118.0 没有内置链接点击, 这里基于 getColumnAndRow() + 屏幕缓冲文本自行实现,
     * 并通过 getLineWrap() 还原被软换行拆开的长 URL.
     */
    private fun openUrlAtTap(e: MotionEvent): Boolean {
        val view = terminalView ?: return false
        if (view.isSelectingText) return false
        val emulator = view.mEmulator ?: return false
        val screen = emulator.getScreen()
        val columns = emulator.mColumns
        val columnAndRow = view.getColumnAndRow(e, true)
        val column = columnAndRow[0]
        val row = columnAndRow[1]
        val rows = emulator.mRows
        val minAccessibleRow = -screen.activeTranscriptRows
        val maxAccessibleRow = rows - 1
        if (column < 0 || column >= columns) return false
        if (row < minAccessibleRow || row > maxAccessibleRow) return false

        // 向上/向下扩展到完整逻辑行(被软换行拆开的行 mLineWrap 为 true).
        // 限制最多扩展 URL_MAX_WRAP_ROWS 行: 真实 URL 跨不了这么多行, 同时避免连续无换行的
        // 长输出导致单次点击遍历整个 transcript.
        val minRow = (row - URL_MAX_WRAP_ROWS).coerceAtLeast(minAccessibleRow)
        val maxRow = (row + URL_MAX_WRAP_ROWS).coerceAtMost(maxAccessibleRow)
        var startRow = row
        while (startRow > minRow && screen.getLineWrap(startRow - 1)) startRow--
        var endRow = row
        while (endRow < maxRow && screen.getLineWrap(endRow)) endRow++

        val line = StringBuilder()
        var tapIndex = -1
        for (r in startRow..endRow) {
            if (r == row) {
                // 用 [0, column] 这段文本的长度精确换算点击字符在本行内的下标, 避免宽字符错位
                tapIndex = line.length + (screen.getSelectedText(0, r, column, r).length - 1).coerceAtLeast(0)
            }
            line.append(screen.getSelectedText(0, r, columns - 1, r))
        }
        if (tapIndex < 0) return false

        val match = URL_REGEX.findAll(line).firstOrNull { tapIndex in it.range } ?: return false
        val url = match.value.trimEnd(*URL_TRAILING_TRIM)
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, url.toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrElse {
            Log.w("WorkspaceTerminal", "Failed to open url: $url", it)
            false
        }
    }

    fun focusAndShowKeyboard() {
        val view = terminalView ?: return
        val inputMethodManager = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        view.post {
            view.requestFocus()
            inputMethodManager.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun shouldBackButtonBeMappedToEscape(): Boolean = false

    override fun shouldEnforceCharBasedInput(): Boolean = true

    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false

    override fun isTerminalViewSelected(): Boolean = true

    override fun copyModeChanged(copyMode: Boolean) = Unit

    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false

    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false

    override fun onLongPress(event: MotionEvent): Boolean = false

    override fun readControlKey(): Boolean = controlDown

    override fun readAltKey(): Boolean = altDown

    override fun readShiftKey(): Boolean = false

    override fun readFnKey(): Boolean = false

    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false

    override fun onEmulatorSet() {
        onEmulatorSizeChanged()
    }

    override fun logError(tag: String, message: String) {
        Log.e(tag, message)
    }

    override fun logWarn(tag: String, message: String) {
        Log.w(tag, message)
    }

    override fun logInfo(tag: String, message: String) {
        Log.i(tag, message)
    }

    override fun logDebug(tag: String, message: String) {
        Log.d(tag, message)
    }

    override fun logVerbose(tag: String, message: String) {
        Log.v(tag, message)
    }

    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
        Log.e(tag, message, e)
    }

    override fun logStackTrace(tag: String, e: Exception) {
        Log.e(tag, "Terminal view error", e)
    }
}

// 关闭路径等待 libtermux 回调回填退出的上限；超时按失败上报，不宣称已退出
internal const val TERMINAL_CLOSE_AWAIT_MS = 5_000L

// 一个 URL 最多还原跨越的软换行行数(向上/向下各算), 足够覆盖任意真实 URL
private const val URL_MAX_WRAP_ROWS = 50

private val URL_REGEX =
    Regex("""(https?|ftp)://[\w\-._~:/?#\[\]@!$&'()*+,;=%]+""", RegexOption.IGNORE_CASE)

// 终端里 URL 后面常跟标点(行尾句号、被括号包裹等), 打开前去掉这些结尾字符
private val URL_TRAILING_TRIM = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"')
