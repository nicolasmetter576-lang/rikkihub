package me.rerere.rikkihub.ui.pages.extensions.workspace

import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import me.rerere.workspace.WorkspacePty
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Group 5 (1B-5) regression tests: terminal PTY resize must run off the Main thread,
 * coalesce rapid size updates, and never lock out retries after a transient failure.
 */
class WorkspaceTerminalResizeTest {
    private fun fakeSessionWithSize(rows: Int, cols: Int): TerminalSession {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val emulator = allocate.invoke(unsafe, TerminalEmulator::class.java) as TerminalEmulator
        emulator.mRows = rows
        emulator.mColumns = cols
        val session = allocate.invoke(unsafe, TerminalSession::class.java) as TerminalSession
        val field = TerminalSession::class.java.getDeclaredField("mEmulator").apply { isAccessible = true }
        field.set(session, emulator)
        return session
    }

    private open class RecordingPty(
        private val onResize: (rows: Int, cols: Int) -> Unit,
    ) : WorkspacePty {
        override val exitCode: Int? = null
        override suspend fun write(bytes: ByteArray) = Unit
        override fun available(): Int = 0
        override fun read(buffer: ByteArray): Int = -1
        override fun resize(rows: Int, columns: Int) = onResize(rows, columns)
        override suspend fun awaitExit(): Int = 0
        override suspend fun awaitClosed(timeoutMillis: Long): Boolean = true
        override fun attachTerminalFd(): ParcelFileDescriptor = throw UnsupportedOperationException()
        override fun close() = Unit
    }

    @Test
    fun `1B-5 onTextChanged dispatches resize off main thread and retries same size after failure`() {
        val fakeMainRef = AtomicReference<Thread>()
        val fakeMain = Executors.newSingleThreadExecutor { r ->
            Thread(r, "fake-main").also { fakeMainRef.set(it) }
        }
        val resizeThreads = CopyOnWriteArrayList<Thread>()
        val appliedSizes = CopyOnWriteArrayList<Pair<Int, Int>>()
        val attempts = AtomicInteger(0)
        val successLatch = CountDownLatch(1)

        val pty = RecordingPty { rows, cols ->
            val current = Thread.currentThread()
            resizeThreads += current
            if (current === fakeMainRef.get()) {
                throw RuntimeException("Simulated android.os.NetworkOnMainThreadException")
            }
            if (attempts.incrementAndGet() == 1) {
                throw java.io.IOException("Transient channel not ready")
            }
            appliedSizes += rows to cols
            successLatch.countDown()
        }

        val client = WorkspaceTerminalSessionClient(
            context = object : ContextWrapper(null) {},
            onTitleUpdated = {},
            onFinished = {},
        ).apply {
            attachedPty = pty
        }
        val session = fakeSessionWithSize(rows = 42, cols = 110)

        try {
            // First notification from fake-main (transient failure on first IO attempt).
            fakeMain.submit { client.onTextChanged(session) }.get(5, TimeUnit.SECONDS)
            // Wait briefly for first async attempt, then trigger again for the SAME size (42x110).
            Thread.sleep(100)
            fakeMain.submit { client.onTextChanged(session) }.get(5, TimeUnit.SECONDS)

            assertTrue("Expected async resize to succeed off main thread", successLatch.await(5, TimeUnit.SECONDS))
            assertTrue(
                "PTY resize must never run on fake-main thread, saw ${resizeThreads.map { it.name }}",
                resizeThreads.none { it === fakeMainRef.get() },
            )
            assertEquals(listOf(42 to 110), appliedSizes.toList())
        } finally {
            client.stopResizing()
            fakeMain.shutdownNow()
        }
    }

    @Test
    fun `1B-5 coalesces A-B-A rapid resizes without dropping final A while B is in flight`() {
        val firstApplied = CountDownLatch(1)
        val bEntered = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val finalAApplied = CountDownLatch(1)
        val received = CopyOnWriteArrayList<Pair<Int, Int>>()

        val pty = RecordingPty { rows, cols ->
            val size = rows to cols
            received += size
            when {
                received.size == 1 && size == (24 to 80) -> firstApplied.countDown()
                size == (40 to 100) -> {
                    bEntered.countDown()
                    assertTrue("Timed out waiting to release B", releaseB.await(5, TimeUnit.SECONDS))
                }
                received.size >= 3 && size == (24 to 80) -> finalAApplied.countDown()
            }
        }

        val client = WorkspaceTerminalSessionClient(
            context = object : ContextWrapper(null) {},
            onTitleUpdated = {},
            onFinished = {},
        ).apply {
            attachedPty = pty
        }

        try {
            // Settle at A = 24x80.
            client.requestResize(24, 80)
            assertTrue("Expected initial A resize", firstApplied.await(5, TimeUnit.SECONDS))

            // Start B = 40x100 and wait until it is in flight.
            client.requestResize(40, 100)
            assertTrue("Expected B resize to enter pty.resize", bEntered.await(5, TimeUnit.SECONDS))

            // While B is in flight, update to C = 50x120 then back to A = 24x80.
            // Intermediate C must coalesce away, and final A must NOT be dropped against applied=(24,80).
            client.requestResize(50, 120)
            client.requestResize(24, 80)
            releaseB.countDown()

            assertTrue("Expected final A resize after B completes", finalAApplied.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(24 to 80, 40 to 100, 24 to 80), received.toList())
        } finally {
            releaseB.countDown()
            client.stopResizing()
        }
    }

    @Test
    fun `1B-5 stopResizing blocks subsequent PTY resizes`() {
        val calls = AtomicInteger(0)
        val pty = RecordingPty { _, _ -> calls.incrementAndGet() }
        val client = WorkspaceTerminalSessionClient(
            context = object : ContextWrapper(null) {},
            onTitleUpdated = {},
            onFinished = {},
        ).apply {
            attachedPty = pty
        }

        client.stopResizing()
        client.requestResize(30, 90)
        client.onTextChanged(fakeSessionWithSize(35, 100))
        Thread.sleep(80)

        assertEquals(0, calls.get())
    }

    @Test
    fun `1B-5 WorkspaceTerminalViewClient onEmulatorSet invokes size sync callback`() {
        val invoked = AtomicInteger(0)
        val viewClient = WorkspaceTerminalViewClient(
            context = object : ContextWrapper(null) {},
            onEmulatorSizeChanged = { invoked.incrementAndGet() },
        )
        viewClient.onEmulatorSet()
        assertEquals(1, invoked.get())
    }
}
