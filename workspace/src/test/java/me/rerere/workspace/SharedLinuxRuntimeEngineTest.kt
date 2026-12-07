package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class SharedLinuxRuntimeEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createUsableRootfs(dir: File): File {
        File(dir, "bin").mkdirs()
        File(dir, "etc").mkdirs()
        File(dir, "bin/sh").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true, false)
        }
        return dir
    }

    @Test
    fun sharedRuntimeIsolatesTmpVarTmpAcrossHostAndAllProotEntrypoints() {
        val base = tempFolder.newFolder("workspaces")
        val sharedRootfs = createUsableRootfs(tempFolder.newFolder("shared"))
        var capturedContext: WorkspaceShellContext? = null
        val runner = object : WorkspaceShellRunner {
            override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
                capturedContext = context
                return WorkspaceCommandResult(0, "", "")
            }
        }
        val manager = WorkspaceManager(
            baseDir = base,
            shellRunner = runner,
            linuxDirResolver = { sharedRootfs },
            isSharedRuntimeResolver = { true },
            sharedLinuxDirProvider = { sharedRootfs },
        )
        manager.ensureWorkspace("wsA")
        manager.ensureWorkspace("wsB")

        // 1. Host resolveRootfsPath & writeRootfsText isolate /tmp and /var/tmp between wsA and wsB
        manager.writeRootfsText("wsA", "/tmp/probe.txt", "from-A", overwrite = true)
        manager.writeRootfsText("wsB", "/tmp/probe.txt", "from-B", overwrite = true)
        assertEquals("from-A", manager.resolveRootfsFile("wsA", "/tmp/probe.txt").readText())
        assertEquals("from-B", manager.resolveRootfsFile("wsB", "/tmp/probe.txt").readText())
        assertNotEquals(
            manager.resolveRootfsFile("wsA", "/tmp/probe.txt").canonicalPath,
            manager.resolveRootfsFile("wsB", "/tmp/probe.txt").canonicalPath,
        )
        assertFalse(File(sharedRootfs, "tmp/probe.txt").exists())

        // 2. deleteRootfsFile deletes wsA's isolated /tmp file without touching wsB
        assertTrue(manager.deleteRootfsFile("wsA", "/tmp/probe.txt"))
        assertFalse(manager.resolveRootfsFile("wsA", "/tmp/probe.txt").exists())
        assertTrue(manager.resolveRootfsFile("wsB", "/tmp/probe.txt").exists())

        // 3. One-shot executeCommand receives the exact same /tmp, /var/tmp, /run/rikkihub/ws_state mounts
        manager.executeCommand("wsA", "echo hi")
        val ctx = requireNotNull(capturedContext)
        val targets = ctx.bindMounts.associate { it.target to it }
        assertTrue("/tmp" in targets)
        assertTrue("/var/tmp" in targets)
        assertTrue(WorkspaceManager.GUEST_WS_STATE_DIR in targets)
        assertTrue(targets.getValue("/tmp").required)
        assertEquals(
            targets.getValue("/tmp").source.canonicalFile,
            targets.getValue("/tmp").source.absoluteFile.normalize(),
        )
        assertEquals(
            manager.resolveRootfsFile("wsA", "/tmp/probe.txt").parentFile!!.canonicalFile,
            targets.getValue("/tmp").source.canonicalFile,
        )
    }

    @Test
    fun noLinuxLightReadyBlocksSystemPathsTmpAndReservedMounts() {
        val base = tempFolder.newFolder("workspaces")
        val openUrlDir = tempFolder.newFolder("open_url")
        val sharedRootfs = tempFolder.newFolder("shared_empty")
        val manager = WorkspaceManager(
            baseDir = base,
            bindMounts = listOf(WorkspaceBindMount(openUrlDir, WorkspaceUrlHandoff.GUEST_DIR)),
            linuxDirResolver = { sharedRootfs },
            isSharedRuntimeResolver = { true },
        )
        manager.ensureWorkspace("ws1")
        manager.writeRootfsText("ws1", "/workspace/note.md", "hello", overwrite = true, allowSystemRootfs = false)
        assertEquals("hello", manager.resolveRootfsFile("ws1", "/workspace/note.md", allowSystemRootfs = false).readText())

        listOf(
            "/etc/passwd",
            "/root/secret",
            "/tmp/a.txt",
            "/var/tmp/b.txt",
            "/proc/self/environ",
            "${WorkspaceUrlHandoff.GUEST_DIR}/evil.url",
            "${WorkspaceManager.GUEST_WS_STATE_DIR}/.bash_history",
            "/.rikkihub-agy/runtime.env",
        ).forEach { forbidden ->
            val err = runCatching {
                manager.resolveRootfsPath("ws1", forbidden, allowSystemRootfs = false)
            }.exceptionOrNull()
            assertTrue(
                "Expected IllegalArgumentException for $forbidden, got $err",
                err is IllegalArgumentException,
            )
        }
        // Reserved paths are also blocked even when allowSystemRootfs == true!
        val openUrlErr = runCatching {
            manager.resolveRootfsPath("ws1", "${WorkspaceUrlHandoff.GUEST_DIR}/evil.url", allowSystemRootfs = true)
        }.exceptionOrNull()
        assertTrue("Expected open-url blocked even when shell ready", openUrlErr is IllegalArgumentException)
    }

    @Test
    fun danglingSymlinkWriteRejectedAndCreateMissingParentsWorksSafely() {
        val base = tempFolder.newFolder("workspaces")
        val outsideDir = tempFolder.newFolder("outside")
        val outsideTarget = File(outsideDir, "pwned.txt")
        val manager = WorkspaceManager(baseDir = base)
        manager.ensureWorkspace("ws1")

        // Plant a dangling symlink inside /workspace pointing outside
        val danglingLink = File(manager.filesDir("ws1"), "escape.txt")
        Files.createSymbolicLink(danglingLink.toPath(), outsideTarget.toPath())

        val escapeErr = runCatching {
            manager.writeRootfsText("ws1", "/workspace/escape.txt", "boom", overwrite = true, allowSystemRootfs = false)
        }.exceptionOrNull()
        assertTrue("Dangling symlink write must fail, got $escapeErr", escapeErr != null)
        assertFalse("Outside target must NOT be created via dangling symlink", outsideTarget.exists())

        // overwrite=false with createMissingParents=true creates missing nested dirs safely
        manager.writeRootfsText(
            root = "ws1",
            path = "/workspace/a/b/new.md",
            text = "created",
            overwrite = false,
            allowSystemRootfs = false,
            createMissingParents = true,
        )
        assertEquals("created", File(manager.filesDir("ws1"), "a/b/new.md").readText())

        // Plant a symlinked parent dir inside /workspace and verify createMissingParents refuses traversing it
        val linkDir = File(manager.filesDir("ws1"), "linkdir")
        Files.createSymbolicLink(linkDir.toPath(), outsideDir.toPath())
        val parentEscapeErr = runCatching {
            manager.writeRootfsText(
                root = "ws1",
                path = "/workspace/linkdir/sub/pwn.md",
                text = "boom",
                overwrite = false,
                allowSystemRootfs = false,
                createMissingParents = true,
            )
        }.exceptionOrNull()
        assertNotNull("Must refuse creating under symlinked parent directory", parentEscapeErr)
        assertFalse(File(outsideDir, "sub/pwn.md").exists())
    }

    @Test
    fun safeDeleteNoFollowPreservesExternalSymlinkTargetAndDeleteWorkspacePreservesSharedRootfs() {
        val base = tempFolder.newFolder("workspaces")
        val outside = tempFolder.newFolder("outside_precious")
        val preciousFile = File(outside, "keep.txt").apply { writeText("keep") }
        val sharedRootfs = createUsableRootfs(tempFolder.newFolder("shared"))

        val manager = WorkspaceManager(
            baseDir = base,
            linuxDirResolver = { sharedRootfs },
            isSharedRuntimeResolver = { true },
            sharedLinuxDirProvider = { sharedRootfs },
        )
        manager.ensureWorkspace("ws1")
        Files.createSymbolicLink(File(manager.filesDir("ws1"), "outside_link").toPath(), outside.toPath())

        assertTrue(manager.deleteWorkspace("ws1"))
        assertFalse(manager.workspaceDir("ws1").exists())
        assertTrue("External symlink target must survive safe delete", preciousFile.exists())
        assertTrue("Shared rootfs must survive single workspace deletion", WorkspaceManager.isUsableRootfs(sharedRootfs))
    }

    @Test
    fun recoverRuntimeTransactionsRollsBackOldWhenStagingIncompleteAndRollsForwardWhenComplete() {
        // Case 1: process died after shared -> shared.old.<id>, staging incomplete -> MUST restore old!
        val rt1 = tempFolder.newFolder("rt_rollback")
        val old1 = createUsableRootfs(File(rt1, "shared.old.111")).also {
            File(it, "root").mkdirs()
            File(it, "root/keep.txt").writeText("user-login")
        }
        val staging1 = File(rt1, "shared.staging.111").apply { mkdirs() }
        WorkspaceRuntimeTxn.writeAtomic(
            rt1,
            WorkspaceRuntimeTxn(op = WorkspaceRuntimeTxn.OP_SWAP, stagingName = staging1.name, oldName = old1.name),
        )
        assertNull(RootfsInstaller.recoverRuntimeTransactions(rt1))
        assertTrue(WorkspaceManager.isUsableRootfs(File(rt1, "shared")))
        assertEquals("user-login", File(rt1, "shared/root/keep.txt").readText())
        assertFalse(old1.exists())
        assertFalse(staging1.exists())

        // Case 2: process died after shared -> shared.old.<id>, staging complete -> roll forward to staging!
        val rt2 = tempFolder.newFolder("rt_forward")
        val old2 = createUsableRootfs(File(rt2, "shared.old.222"))
        val staging2 = createUsableRootfs(File(rt2, "shared.staging.222")).also {
            File(it, "etc/marker").writeText("new-version")
            WorkspaceRuntimeTxn.markComplete(it)
        }
        WorkspaceRuntimeTxn.writeAtomic(
            rt2,
            WorkspaceRuntimeTxn(op = WorkspaceRuntimeTxn.OP_SWAP, stagingName = staging2.name, oldName = old2.name),
        )
        assertNull(RootfsInstaller.recoverRuntimeTransactions(rt2))
        assertEquals("new-version", File(rt2, "shared/etc/marker").readText())
        assertFalse(old2.exists())
        assertFalse(staging2.exists())

        // Case 3: pending promote txn is returned for DB layer roll-forward
        val rt3 = tempFolder.newFolder("rt_promote")
        WorkspaceRuntimeTxn.writeAtomic(
            rt3,
            WorkspaceRuntimeTxn(op = WorkspaceRuntimeTxn.OP_PROMOTE, workspaceId = "w1", workspaceRoot = "w1"),
        )
        val pending = RootfsInstaller.recoverRuntimeTransactions(rt3)
        assertNotNull(pending)
        assertEquals(WorkspaceRuntimeTxn.OP_PROMOTE, pending!!.op)
        assertEquals("w1", pending.workspaceId)
    }

    @Test
    fun cleanupAllTempDirsKeepsMountpointsAndShellHistoryAndPatcherIsThreadSafe() {
        val base = tempFolder.newFolder("workspaces")
        val sharedRootfs = createUsableRootfs(tempFolder.newFolder("shared"))
        val manager = WorkspaceManager(
            baseDir = base,
            linuxDirResolver = { sharedRootfs },
            isSharedRuntimeResolver = { true },
            sharedLinuxDirProvider = { sharedRootfs },
        )
        manager.ensureWorkspace("ws1")
        val history = File(manager.shellStateDir("ws1").apply { mkdirs() }, ".bash_history").apply { writeText("ls\n") }
        File(sharedRootfs, "tmp").apply { mkdirs(); File(this, "junk").writeText("x") }
        File(sharedRootfs, "var/tmp").apply { mkdirs(); File(this, "junk2").writeText("y") }

        manager.cleanupAllTempDirs()
        assertTrue("shell_state/.bash_history must survive temp cleanup", history.isFile)
        assertTrue("shared/tmp mountpoint directory must stay", File(sharedRootfs, "tmp").isDirectory)
        assertTrue("shared/var/tmp nested mountpoint directory must stay", File(sharedRootfs, "var/tmp").isDirectory)
        assertFalse(File(sharedRootfs, "tmp/junk").exists())
        assertFalse(File(sharedRootfs, "var/tmp/junk2").exists())

        // Concurrent RootfsPatcher stress test
        val patcher = RootfsPatcher()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = (1..16).map {
                Callable {
                    patcher.patch(sharedRootfs, RootfsPatchOptions(nameservers = listOf("1.1.1.1"), groupIds = listOf(1000L)))
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        val hostsLines = File(sharedRootfs, "etc/hosts").readLines()
        assertEquals(1, hostsLines.count { it.startsWith("127.0.0.1 ") })
        assertTrue(File(sharedRootfs, WorkspaceManager.GUEST_WS_STATE_DIR.trimStart('/')).isDirectory)
        assertTrue(File(sharedRootfs, WorkspaceUrlHandoff.GUEST_DIR.trimStart('/')).isDirectory)
    }

    @Test
    fun copyAndDeleteTreeNoFollowHandlesReadOnlyDirsAndUnreadableFiles() {
        val src = tempFolder.newFolder("ro_src")
        val dst = File(tempFolder.root, "ro_dst")
        val roDir = File(src, "etc/readonly_dir").apply { mkdirs() }
        val inner = File(roDir, "data.txt").apply { writeText("secret-payload") }
        val unreadable = File(roDir, "shadow").apply {
            writeText("root:*:0:0:::")
            setReadable(false, false)
            setWritable(false, false)
        }
        // Make directory read-only (0555) just like Ubuntu rootfs package dirs
        roDir.setWritable(false, false)
        try {
            WorkspaceSafeDelete.copyTreeNoFollow(src, dst)
            val clonedInner = File(dst, "etc/readonly_dir/data.txt")
            assertTrue(clonedInner.isFile)
            assertEquals("secret-payload", clonedInner.readText())
            val clonedUnreadable = File(dst, "etc/readonly_dir/shadow")
            assertTrue(clonedUnreadable.exists())
            assertFalse(clonedUnreadable.canRead())
            assertTrue("deleteTreeNoFollow must remove trees with 0555 dirs", WorkspaceSafeDelete.deleteTreeNoFollow(dst))
            assertFalse(dst.exists())
        } finally {
            roDir.setWritable(true, true)
            unreadable.setReadable(true, true)
            unreadable.setWritable(true, true)
            inner.setWritable(true, true)
        }
    }
}
