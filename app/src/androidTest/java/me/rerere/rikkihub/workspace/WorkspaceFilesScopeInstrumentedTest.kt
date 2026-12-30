package me.rerere.rikkihub.workspace

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.defaultRootfsUrl
import me.rerere.rikkihub.withTestCleanup
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceShellRequest
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * 选中工作目录且开关开启时，真实 PRoot 里只看得到该目录。
 * `files/a/b` 是范围，`files/other/secret.txt` 与 `files/top-secret.txt` 必须探测不到。
 * 需要真实 rootfs（`-e rootfs false` 时跳过）。
 */
@RunWith(AndroidJUnit4::class)
class WorkspaceFilesScopeInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val backend get() = GlobalContext.get().get<WorkspaceBackend>()
    private val repo get() = GlobalContext.get().get<WorkspaceRepository>()

    private val scoped = WorkspaceMountSelection(exposedTargets = emptySet(), filesScope = "a/b")

    private suspend fun ensureRoot(): String {
        scopeWorkspace.get()?.let { return it.root }
        val created = repo.create("itest-files-scope-${UUID.randomUUID()}", linuxRuntimeIdOverride = null)
        if (!scopeWorkspace.compareAndSet(null, created)) {
            repo.delete(created.id)
            return checkNotNull(scopeWorkspace.get()).root
        }
        return created.root
    }

    private fun files(root: String) = File(context.filesDir.canonicalFile, "workspaces/$root/files")

    private suspend fun prepare(): String {
        val root = ensureRoot()
        backend.ensureWorkspace(root)
        if (!backend.hasRootfs(root)) backend.installRootfs(root, defaultRootfsUrl())
        assertTrue(backend.hasRootfs(root))
        val files = files(root)
        File(files, "a/b").mkdirs()
        File(files, "a/b/in.txt").writeText("inside")
        File(files, "a/sibling-secret.txt").writeText("secret")
        File(files, "other").mkdirs()
        File(files, "other/secret.txt").writeText("secret")
        File(files, "top-secret.txt").writeText("secret")
        File(files, "a/b/made.txt").delete()
        File(files, "stray.txt").delete()
        File(files, "a/b/rel-escape").delete()
        File(files, "a/b/abs-escape").delete()
        Files.createSymbolicLink(File(files, "a/b/rel-escape").toPath(), File("../../other/secret.txt").toPath())
        Files.createSymbolicLink(File(files, "a/b/abs-escape").toPath(), File(files, "other/secret.txt").toPath())
        return root
    }

    private fun run(root: String, command: String) =
        backend.executeCommand(root, command, timeoutMillis = 120_000, mounts = scoped)

    @Test(timeout = 15 * 60_000)
    fun confinedShellCannotSeeOrReachOutsideFiles() = runBlocking<Unit> {
        assumeTrue(args.getString("rootfs") != "false")
        val root = prepare()

        assertEquals("/workspace/a/b", run(root, "pwd").stdout.trim())
        assertEquals(listOf("abs-escape", "in.txt", "rel-escape"), run(root, "ls -1A").stdout.trim().lines().sorted())
        assertEquals("a", run(root, "ls -A /workspace").stdout.trim())
        assertEquals("b", run(root, "cd .. && ls -A").stdout.trim())
        assertEquals("b", run(root, "ls -A /workspace/a").stdout.trim())

        val probes = listOf(
            "cat /workspace/other/secret.txt",
            "cat /workspace/top-secret.txt",
            "cat /workspace/a/sibling-secret.txt",
            "cat rel-escape",
            "cat abs-escape",
            "cat ../../other/secret.txt",
        )
        for (probe in probes) {
            val result = run(root, probe)
            assertFalse("$probe -> ${result.stdout}", result.stdout.contains("secret"))
            assertTrue("$probe should fail", result.exitCode != 0)
        }
        val found = run(
            root,
            "find / \\( -path /proc -o -path /sys -o -path /dev \\) -prune -o -name '*secret*' -print 2>/dev/null",
        ).stdout
        assertFalse(found, found.contains("secret"))
        val grep = run(root, "grep -rs secret /workspace 2>/dev/null; true").stdout
        assertFalse(grep, grep.contains("secret"))

        // Work inside the scope reaches FILES; writes elsewhere under /workspace do not.
        assertEquals(0, run(root, "echo made > made.txt").exitCode)
        assertEquals("made\n", File(files(root), "a/b/made.txt").readText())
        run(root, "echo stray > /workspace/stray.txt")
        assertFalse(File(files(root), "stray.txt").exists())

        // Outside cwd is rejected before a process starts.
        assertTrue(runCatching { backend.executeCommand(root, "ls", cwd = "other", mounts = scoped) }.isFailure)
    }

    @Test(timeout = 15 * 60_000)
    fun confinedInteractiveAndModelShells() = runBlocking<Unit> {
        assumeTrue(args.getString("rootfs") != "false")
        val root = prepare()
        val pty = backend.openShell(root, WorkspaceShellRequest(rows = 24, columns = 80, mounts = scoped))
        try {
            pty.write("pwd; ls -A /workspace; cat /workspace/other/secret.txt; echo done-\$((1+1))\nexit\n".toByteArray())
            val seen = StringBuilder()
            val buffer = ByteArray(4096)
            withTimeout(60_000) {
                while (!seen.contains("done-2")) {
                    val n = pty.read(buffer)
                    if (n <= 0) break
                    seen.append(String(buffer, 0, n))
                }
            }
            val out = seen.toString()
            assertTrue(out, out.contains("/workspace/a/b"))
            assertFalse(out, out.contains("secret\r\n") || out.lines().any { it.trim() == "secret" })
        } finally {
            pty.close()
        }

        // Model commands start in their own scope.
        val workspace = repo.create("itest-scope-${UUID.randomUUID()}", linuxRuntimeIdOverride = null)
        withTestCleanup({ repo.delete(workspace.id) }) {
            assertTrue(repo.installRootfs(workspace.id, defaultRootfsUrl()))
            val files = File(context.filesDir.canonicalFile, "workspaces/${workspace.root}/files")
            File(files, "p/q").mkdirs()
            File(files, "x").mkdirs()
            fun String.last() = trim().lines().last().trim()
            assertEquals("/workspace/p/q", repo.executeCommand(workspace.id, "pwd", filesScope = "p/q").stdout.last())
            assertEquals("p", repo.executeCommand(workspace.id, "ls -A --color=never /workspace", filesScope = "p/q").stdout.last())
            assertEquals("/workspace", repo.executeCommand(workspace.id, "pwd").stdout.last())
            assertEquals(emptySet<String>(), repo.executionMountTargets(workspace.id, "p/q") - "/tool_outputs")
        }
    }

    companion object {
        private val scopeWorkspace = AtomicReference<WorkspaceEntity?>(null)

        @JvmStatic
        @AfterClass
        fun cleanUpScopeWorkspace() {
            val workspace = scopeWorkspace.getAndSet(null) ?: return
            runBlocking {
                GlobalContext.get().get<WorkspaceRepository>().delete(workspace.id)
            }
        }
    }
}
