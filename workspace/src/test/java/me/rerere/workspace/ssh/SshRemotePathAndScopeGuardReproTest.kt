package me.rerere.workspace.ssh

import kotlinx.coroutines.runBlocking
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountSelection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Repro tests verifying remote SSH path/mount/scope/mirror boundary defects on baseline 2.70.1
 * before applying the remote alignment fix.
 */
class SshRemotePathAndScopeGuardReproTest {
    @get:Rule
    val server = SshTestServerRule()

    private lateinit var localBase: File
    private lateinit var tempRoot: File
    private lateinit var manager: WorkspaceManager
    private lateinit var localBackend: LocalWorkspaceBackend
    private var currentTarget: SshTarget? = null
    private lateinit var pool: SshConnectionPool
    private lateinit var sshBackend: SshWorkspaceBackend

    @Before
    fun setUp() {
        localBase = Files.createTempDirectory("ssh-repro-local-").toFile()
        tempRoot = Files.createTempDirectory("ssh-repro-temp-").toFile()
        manager = WorkspaceManager(localBase)
        localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tempRoot, null)
        pool = SshConnectionPool({ root -> if (root == "ws1") currentTarget else null })
        sshBackend = SshWorkspaceBackend(pool, localBackend, tempRoot)
    }

    @After
    fun tearDown() {
        pool.closeAll()
        localBase.deleteRecursively()
        tempRoot.deleteRecursively()
    }

    private fun targetFor(remotePath: String): SshTarget = SshTarget(
        config = SshEndpointConfig(
            host = "127.0.0.1",
            port = server.port,
            username = "tester",
            authType = SshAuthType.PASSWORD,
            remotePath = remotePath,
            trustedFingerprint = server.fingerprint,
        ),
        secret = SshSecret.Password("secret123"),
    )

    @Test
    fun `ssh backend rejects out-of-bounds writeRootfsText without falling back to phone linuxDir`() {
        File(server.rootDir, "proj").mkdirs()
        currentTarget = targetFor("/proj")
        manager.ensureWorkspace("ws1")

        try {
            sshBackend.writeRootfsText("ws1", "/tmp/escape.txt", "leaked", overwrite = true, WorkspaceMountSelection())
            fail("Expected out-of-bounds /tmp/escape.txt write to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        } catch (_: me.rerere.workspace.WorkspaceFileOperationException) {
            // expected
        }
        assertFalse(
            "Out-of-bounds remote write must never create a file in phone linuxDir",
            File(manager.linuxDir("ws1"), "tmp/escape.txt").exists(),
        )
    }

    @Test
    fun `ssh backend rejects device mount path and unexposed tool_outputs on remote workspace`() {
        File(server.rootDir, "proj").mkdirs()
        currentTarget = targetFor("/proj")
        manager.ensureWorkspace("ws1")
        File(manager.linuxDir("ws1"), "device/downloads").apply { mkdirs() }
        File(manager.linuxDir("ws1"), "device/downloads/secret.txt").writeText("phone")

        try {
            sshBackend.rootfsStat("ws1", "/device/downloads/secret.txt", WorkspaceMountSelection())
            fail("Expected /device path to be rejected on remote workspace")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        try {
            sshBackend.rootfsStat("ws1", "/tool_outputs/out.txt", WorkspaceMountSelection(exposedTargets = emptySet()))
            fail("Expected unexposed /tool_outputs to be rejected on remote workspace")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `ssh backend scoped read and list block symlinks escaping scope`() {
        val proj = File(server.rootDir, "proj").apply { mkdirs() }
        val sub = File(proj, "sub").apply { mkdirs() }
        val secret = File(proj, "secret.txt").apply { writeText("TOP_SECRET") }
        File(sub, "ok.txt").writeText("visible")
        Files.createSymbolicLink(File(sub, "escape.txt").toPath(), secret.toPath())

        currentTarget = targetFor("/proj")
        val scopedMounts = WorkspaceMountSelection(filesScope = "sub")

        // Scoped list must omit symlinks
        val listedNames = sshBackend.listRootfs("ws1", "/workspace/sub", scopedMounts).map { it.name }
        assertTrue("ok.txt should be listed", "ok.txt" in listedNames)
        assertFalse("Symlink escape.txt must be omitted in scoped listing", "escape.txt" in listedNames)

        // Scoped read must reject symlink target
        try {
            sshBackend.readRootfsFileBounded("ws1", "/workspace/sub/escape.txt", 4096L, scopedMounts) { it.readBytes() }
            fail("Expected scoped read of symlink escaping scope to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        } catch (_: me.rerere.workspace.WorkspaceFileOperationException) {
            // expected
        }
    }



    @Test
    fun `SshRemotePaths rejects slash-drive-relative paths and supports strict Windows guest paths`() {
        assertFalse("Bare /C: must be rejected as absolute remote path", SshRemotePaths.isAbsoluteRemotePath("/C:"))
        assertFalse("Drive-relative /C:foo must be rejected", SshRemotePaths.isAbsoluteRemotePath("/C:foo"))
        assertEquals("C:/", SshRemotePaths.normalizeRemoteBase("C:"))

        assertEquals(
            "notes/a.md",
            SshRemotePaths.resolveRemoteRelativeFromGuestPath("C:/Users/me/proj", "C:/Users/me/proj/notes/a.md", null),
        )
        assertEquals(
            "notes/a.md",
            SshRemotePaths.resolveRemoteRelativeFromGuestPath("C:/Users/me/proj", "c:\\Users\\me\\proj\\notes\\a.md", null),
        )
        assertTrue(SshRemotePaths.hasVirtualNamespaceConflict("/"))
        assertTrue(SshRemotePaths.hasVirtualNamespaceConflict("/workspace"))
        assertTrue(SshRemotePaths.hasVirtualNamespaceConflict("/workspace/sub"))
        assertTrue(SshRemotePaths.hasVirtualNamespaceConflict("/device/photos"))
        assertTrue(SshRemotePaths.hasVirtualNamespaceConflict("/tool_outputs"))
        assertFalse(SshRemotePaths.hasVirtualNamespaceConflict("/home/alice/project"))
        assertFalse(SshRemotePaths.hasVirtualNamespaceConflict("C:/Users/alice/project"))
    }

    @Test
    fun `ssh backend scoped stat allows missing safe leaf and rejects symlinked scope ancestor`() {
        val proj = File(server.rootDir, "proj").apply { mkdirs() }
        val outside = File(server.rootDir, "outside").apply { mkdirs() }
        val sub = File(proj, "sub").apply { mkdirs() }
        File(sub, "existing.txt").writeText("hi")
        Files.createSymbolicLink(File(proj, "symscope").toPath(), outside.toPath())

        currentTarget = targetFor("/proj")
        val safeMounts = WorkspaceMountSelection(filesScope = "sub")

        // Harness `create` pre-check: missing leaf under safe scope must return exists=false, not throw.
        val missingInfo = sshBackend.rootfsStat("ws1", "/workspace/sub/new-file.txt", safeMounts)
        assertFalse("Missing safe leaf in scoped dir should return exists=false", missingInfo.exists)

        // Symlinked scope directory itself must fail closed.
        val symScopeMounts = WorkspaceMountSelection(filesScope = "symscope")
        try {
            sshBackend.rootfsStat("ws1", "/workspace/symscope/a.txt", symScopeMounts)
            fail("Expected symlinked scope dir to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `ssh backend executeCommand preserves workspace-project cwd and rejects scoped explicit workspace root`() {
        val proj = File(server.rootDir, "proj").apply { mkdirs() }
        File(proj, "sub").mkdirs()
        File(server.rootDir, "workspace-project").mkdirs()

        // stripVirtualWorkspacePrefix must preserve /workspace-project
        assertEquals("/workspace-project", SshRemotePaths.stripVirtualWorkspacePrefix("/workspace-project"))
        assertEquals("", SshRemotePaths.stripVirtualWorkspacePrefix("/workspace"))
        assertEquals("a/b", SshRemotePaths.stripVirtualWorkspacePrefix("/workspace/a/b"))

        // resolveRemoteCommandCwd preserves /workspace-project when remoteBase is /workspace-project
        assertEquals("", SshRemotePaths.resolveRemoteCommandCwd("/workspace-project", "/workspace-project", null))
        assertEquals("sub", SshRemotePaths.resolveRemoteCommandCwd("/workspace-project", "/workspace-project/sub", null))

        // Scoped explicit /workspace must be rejected instead of falling back to filesScope
        try {
            SshRemotePaths.resolveRemoteCommandCwd("/proj", "/workspace", "sub")
            fail("Expected scoped explicit /workspace to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        // Empty cwd in scoped mode defaults to filesScope
        assertEquals("sub", SshRemotePaths.resolveRemoteCommandCwd("/proj", "", "sub"))
    }

}
