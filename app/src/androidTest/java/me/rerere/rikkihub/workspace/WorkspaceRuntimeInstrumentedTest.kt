package me.rerere.rikkihub.workspace

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.defaultRootfsUrl
import me.rerere.rikkihub.withTestCleanup
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspacePtySession
import me.rerere.workspace.WorkspaceShellRequest
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceSubprocessRequest
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.koin.core.context.GlobalContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * The workspace runtime as production wires it (Koin [WorkspaceBackend] = RoutingWorkspaceBackend
 * routing registered local workspaces to LocalWorkspaceBackend): files live in the app's own
 * storage, PRoot shells run in the app process tree.
 *
 * The rootfs test downloads the official Ubuntu base image for the device ABI; it is
 * skipped when `-e rootfs false` is passed.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class WorkspaceRuntimeInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val backend get() = GlobalContext.get().get<WorkspaceBackend>()
    private val repo get() = GlobalContext.get().get<WorkspaceRepository>()

    private suspend fun ensureShellRoot(): String {
        shellWorkspace.get()?.let { return it.root }
        val created = repo.create("itest-shell-${UUID.randomUUID()}", linuxRuntimeIdOverride = null)
        if (!shellWorkspace.compareAndSet(null, created)) {
            repo.delete(created.id)
            return checkNotNull(shellWorkspace.get()).root
        }
        return created.root
    }

    @Test(timeout = 60_000)
    fun a_fileOperationsLiveInAppStorage() = runBlocking<Unit> {
        val workspace = repo.create("itest-files-${UUID.randomUUID()}", linuxRuntimeIdOverride = null)
        withTestCleanup({ repo.delete(workspace.id) }) {
            val root = workspace.root
            backend.deleteWorkspace(root)
            assertFalse(backend.workspaceExists(root))
            backend.ensureWorkspace(root)
            backend.createFile(root, "hello.txt", "hi there")
            assertEquals("hi there", backend.readText(root, "hello.txt"))
            backend.copyFile(root, "hello.txt", "copy.txt")
            assertEquals("hi there", backend.readText(root, "copy.txt"))
            assertEquals("hi there",
                File(context.filesDir.canonicalFile, "workspaces/$root/files/hello.txt").readText())
            val out = ByteArrayOutputStream()
            backend.exportFile(root, "hello.txt", WorkspaceStorageArea.FILES, out)
            assertEquals("hi there", out.toString())
            assertTrue(backend.deleteWorkspace(root))
        }
    }

    @Test(timeout = 15 * 60_000)
    fun b_rootfsCommandsMountsAndPty() = runBlocking<Unit> {
        assumeTrue(args.getString("rootfs") != "false")
        val root = ensureShellRoot()
        backend.ensureWorkspace(root)
        if (!backend.hasRootfs(root)) {
            backend.installRootfs(root, defaultRootfsUrl())
        }
        assertTrue(backend.hasRootfs(root))

        val result = backend.executeCommand(root,
            "cat /proc/self/status | grep '^Uid'; echo ok > /workspace/out.txt",
            timeoutMillis = 60_000)
        assertEquals(result.stderr, 0, result.exitCode)
        // PRoot fakes root inside; the kernel-level uid is the app's own.
        assertTrue(result.stdout, result.stdout.contains("${Process.myUid()}"))
        assertEquals("ok\n", backend.readText(root, "out.txt"))

        // /skills is a direct bind of the app's skills tree: shell edits are visible to the app.
        val marker = File(context.filesDir.canonicalFile, "${FileFolders.SKILLS}/itest-bind.txt")
        marker.delete()
        try {
            val write = backend.executeCommand(root, "echo bound > /skills/itest-bind.txt",
                timeoutMillis = 30_000, mounts = WorkspaceMountSelection(exposedTargets = setOf("/skills")))
            assertEquals(write.stderr, 0, write.exitCode)
            assertEquals("bound\n", marker.readText())
        } finally {
            marker.delete()
        }

        val pty = backend.openShell(root, WorkspaceShellRequest(rows = 24, columns = 80))
        try {
            assertTrue("terminals attach to a duplicate PTY master", pty is WorkspacePtySession)
            (pty as WorkspacePtySession).dupMaster().close()
            pty.write("echo pty-\$((40+2))\nexit 3\n".toByteArray())
            val seen = StringBuilder()
            val buffer = ByteArray(4096)
            withTimeout(60_000) {
                while (!seen.contains("pty-42")) {
                    val n = pty.read(buffer)
                    if (n <= 0) break
                    seen.append(String(buffer, 0, n))
                }
            }
            assertTrue(seen.toString(), seen.contains("pty-42"))
            assertEquals(3, withTimeout(30_000) { pty.awaitExit() })
        } finally {
            pty.close()
        }
    }

    @Test(timeout = 5 * 60_000)
    fun c_unavailableDeviceDirectoryIsANoteFileThatRejectsWrites() = runBlocking<Unit> {
        assumeTrue(args.getString("rootfs") != "false")
        val existingRoot = shellWorkspace.get()?.root // rootfs installed by b_
        assumeTrue(existingRoot != null && backend.hasRootfs(existingRoot))
        val root = checkNotNull(existingRoot)
        val mounts = WorkspaceMountSelection(exposedTargets = emptySet(), unavailableDeviceAliases = listOf("gone"))

        // The shell still starts; the alias exists and explains itself instead of failing the whole workspace.
        val list = backend.executeCommand(root, "cat /device/gone", timeoutMillis = 30_000, mounts = mounts)
        assertEquals(list.stderr, 0, list.exitCode)
        assertTrue(list.stdout, list.stdout.contains("unavailable"))

        // Writes fail loudly rather than landing in the rootfs.
        val write = backend.executeCommand(root, "echo x > /device/gone/new.txt", timeoutMillis = 30_000, mounts = mounts)
        assertTrue("write below the placeholder must fail", write.exitCode != 0)
        val mkdir = backend.executeCommand(root, "mkdir -p /device/gone/sub", timeoutMillis = 30_000, mounts = mounts)
        assertTrue("mkdir below the placeholder must fail", mkdir.exitCode != 0)
        val leaked = backend.executeCommand(root, "ls /device/gone/ 2>/dev/null; ls -d /device/gone/sub 2>/dev/null; echo end",
            timeoutMillis = 30_000, mounts = mounts)
        assertFalse(leaked.stdout, leaked.stdout.contains("new.txt") || leaked.stdout.contains("sub"))
        // Without the placeholder binding nothing was created in the rootfs either.
        val bare = backend.executeCommand(root, "test -e /device/gone && echo leaked || echo clean",
            timeoutMillis = 30_000, mounts = WorkspaceMountSelection(exposedTargets = emptySet()))
        assertEquals("clean\n", bare.stdout)

        // App-side file tools are refused too.
        assertTrue(runCatching {
            backend.writeRootfsText(root, "/device/gone/tool.txt", "x", overwrite = true, mounts = mounts)
        }.isFailure)
    }

    @Test(timeout = 5 * 60_000)
    fun d_subprocessStdoutStaysCleanAndStdinEofEndsIt() = runBlocking<Unit> {
        assumeTrue(args.getString("rootfs") != "false")
        val existingRoot = shellWorkspace.get()?.root // rootfs installed by b_
        assumeTrue(existingRoot != null && backend.hasRootfs(existingRoot))
        val root = checkNotNull(existingRoot)
        // A chatty login profile and a stand-in ACP agent on ~/.local/bin (not on the base PATH).
        val agent = "#!/bin/sh\necho stderr-noise >&2\n" +
            "while IFS= read -r line; do printf '{\"echo\":\"%s\",\"pwd\":\"%s\"}\\n' \"\$line\" \"\$PWD\"; done\n"
        backend.executeCommand(root, "mkdir -p /root/.local/bin", timeoutMillis = 30_000)
        backend.writeRootfsText(root, "/root/.local/bin/itest-agent", agent, overwrite = true, mounts = WorkspaceMountSelection())
        val setup = backend.executeCommand(root,
            "cp /root/.profile /root/.profile.itest 2>/dev/null; echo 'echo profile-noise' >> /root/.profile; " +
                "chmod +x /root/.local/bin/itest-agent",
            timeoutMillis = 30_000)
        assertEquals(setup.stderr, 0, setup.exitCode)
        try {
            val process = backend.openSubprocess(root, WorkspaceSubprocessRequest(command = listOf("itest-agent")))
            try {
                val stdout = process.stdout.bufferedReader()
                process.stdin.write("hello world\n".toByteArray())
                process.stdin.flush()
                val line = withContext(Dispatchers.IO) { withTimeout(60_000) { stdout.readLine() } }
                assertEquals("""{"echo":"hello world","pwd":"/workspace"}""", line)
                process.close()
                assertEquals(0, withTimeout(30_000) { process.awaitExit() })
                assertEquals(null, stdout.readLine())
                val stderr = process.stderr.bufferedReader().readText()
                assertTrue(stderr, stderr.contains("profile-noise") && stderr.contains("stderr-noise"))
            } finally {
                process.close()
            }
        } finally {
            backend.executeCommand(root,
                "if [ -f /root/.profile.itest ]; then mv /root/.profile.itest /root/.profile; else rm -f /root/.profile; fi; " +
                    "rm -f /root/.local/bin/itest-agent", timeoutMillis = 30_000)
        }
    }

    companion object {
        private val shellWorkspace = AtomicReference<WorkspaceEntity?>(null)

        @JvmStatic
        @AfterClass
        fun cleanUpShellWorkspace() {
            val workspace = shellWorkspace.getAndSet(null) ?: return
            runBlocking {
                GlobalContext.get().get<WorkspaceRepository>().delete(workspace.id)
            }
        }
    }
}
