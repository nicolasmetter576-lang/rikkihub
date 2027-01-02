package me.rerere.rikkihub.workspace

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.workspace.WorkspacePtySession
import me.rerere.workspace.WorkspacePtySpec
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspacePtyCloseInstrumentedTest {
    @Test(timeout = 30_000)
    fun closeReleasesAWriteTheForegroundProgramNeverReads() = runBlocking<Unit> {
        val pty = WorkspacePtySession(
            WorkspacePtySpec(
                command = "/system/bin/sh",
                cwd = InstrumentationRegistry.getInstrumentation().targetContext.filesDir,
                args = arrayOf("-c", "stty raw -echo; echo READY; exec sleep 1000"),
                env = arrayOf("PATH=/system/bin"),
            ),
        )
        try {
            val seen = StringBuilder()
            val buffer = ByteArray(4096)
            while (!seen.contains("READY")) {
                val read = pty.read(buffer)
                assertTrue("the shell ended early: $seen", read >= 0)
                seen.append(String(buffer, 0, read))
            }
            val write = async(Dispatchers.IO) { runCatching { pty.write(ByteArray(1 shl 20)) } }
            delay(1_000)
            assertTrue("the write must be blocked before closing", write.isActive)

            withContext(Dispatchers.IO) { pty.close() }

            withTimeout(5_000) {
                write.await()
                pty.awaitExit()
            }
        } finally {
            pty.close()
        }
    }
}
