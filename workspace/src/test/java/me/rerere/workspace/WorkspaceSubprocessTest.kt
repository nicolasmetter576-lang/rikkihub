package me.rerere.workspace

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The launch script and staged shutdown, run against the host's own shells. */
class WorkspaceSubprocessTest {
    private lateinit var home: File

    @Before fun setup() {
        home = Files.createTempDirectory("subprocess-home").toFile()
        File(home, ".profile").writeText("echo profile-noise\nprintf 'no newline'\n")
        File(home, ".bash_profile").writeText(". \"\$HOME/.profile\"\necho bash-profile-noise\n")
        File(home, ".local/bin").mkdirs()
        File(home, ".local/bin/fake-agent").apply {
            writeText(
                "#!/bin/sh\necho agent-stderr >&2\nprintf '[%s]' \"\$@\"; echo\n" +
                    "while IFS= read -r line; do echo \"got:\$line\"; done\necho bye\n",
            )
            setExecutable(true)
        }
    }

    @After fun cleanup() { home.deleteRecursively() }

    private fun launch(shell: String, vararg command: String): WorkspaceSubprocess {
        assumeTrue(File(shell).canExecute())
        val process = ProcessBuilder(WorkspaceSubprocess.launchCommand(shell, command.toList()))
            .redirectErrorStream(false)
            .apply {
                environment().clear()
                environment()["HOME"] = home.absolutePath
                environment()["PATH"] = "/usr/bin:/bin"
            }
            .start()
        return WorkspaceSubprocess(process)
    }

    @Test fun profileOutputGoesToStderrAndArgumentsArriveIntact() = runBlocking {
        for (shell in listOf("/bin/bash", "/bin/sh")) {
            val process = launch(shell, "fake-agent", "a b", "\$HOME", "it's \"quoted\"")
            process.stdin.write("{\"id\":1}\n".toByteArray())
            process.close()
            assertEquals(shell, 0, process.awaitExit())
            val stdout = process.stdout.bufferedReader().readText()
            val stderr = process.stderr.bufferedReader().readText()
            assertEquals(shell, "[a b][\$HOME][it's \"quoted\"]\ngot:{\"id\":1}\nbye\n", stdout)
            assertTrue("$shell: $stderr", stderr.contains("profile-noise") && stderr.contains("agent-stderr"))
        }
    }

    @Test fun missingProgramFailsWith127() = runBlocking {
        val process = launch("/bin/sh", "no-such-agent")
        assertEquals(127, process.awaitExit())
        assertEquals("", process.stdout.bufferedReader().readText())
    }

    @Test fun closeEscalatesWhenStdinEofAndSigtermAreIgnored() = runBlocking {
        File(home, ".local/bin/stubborn").apply {
            writeText("#!/bin/sh\ntrap '' TERM\nwhile :; do sleep 0.1; done\n")
            setExecutable(true)
        }
        val process = launch("/bin/sh", "stubborn")
        Thread.sleep(300)
        assertTrue(process.isAlive)
        val started = System.nanoTime()
        process.close()
        process.close()
        assertTrue("killed within the staged deadline", process.awaitClosed(WorkspaceSubprocess.KILL_AFTER_MS + 2_000))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("SIGKILL comes after the SIGTERM grace: ${elapsedMs}ms", elapsedMs >= WorkspaceSubprocess.KILL_AFTER_MS - 100)
    }

    @Test fun closeOnACooperativeProgramIsJustStdinEof() = runBlocking {
        val process = launch("/bin/sh", "fake-agent")
        val started = System.nanoTime()
        process.close()
        assertEquals(0, process.awaitExit())
        assertTrue((System.nanoTime() - started) / 1_000_000 < WorkspaceSubprocess.TERM_AFTER_MS)
    }

    @Test fun onlyAnExplicitRevisionStartsThePrivateLauncher() = runBlocking {
        val root = File(home, "rootfs")
        File(root, "bin").mkdirs()
        File(root, "bin/sh").createNewFile()
        val session = java.util.UUID.randomUUID().toString()
        val dir = File(home, session).canonicalFile
        File(dir, "inbox").mkdirs()
        File(dir, "notices").mkdirs()
        for (name in listOf("libproot_exec.so", "libproot_agy_exec.so")) {
            File(home, name).apply {
                writeText("#!/bin/sh\nprintf '%s\\n' \"\$0\" \"\$PROOT_LOADER\" \"\${RIKKIHUB_AGY_REVISION:-none}\" \"\$@\"\n")
                check(setExecutable(true))
            }
        }
        File(home, "libproot_loader.so").createNewFile()
        File(home, "libproot_agy_loader.so").createNewFile()
        suspend fun arguments(inbox: File?): List<String> {
            val process = WorkspaceSubprocess.start(
                home, File(home, "files"), root, File(home, "tmp"), emptyList(),
                WorkspaceSubprocessRequest(listOf("agy", "acp"), agyRevisionInbox = inbox),
            )
            val lines = process.stdout.bufferedReader().readLines()
            assertEquals(0, process.awaitExit())
            return lines
        }
        val before = arguments(null)
        assertEquals("libproot_exec.so", File(before[0]).name)
        assertEquals("libproot_loader.so", File(before[1]).name)
        val revised = arguments(dir)
        assertEquals("libproot_agy_exec.so", File(revised[0]).name)
        assertEquals("libproot_agy_loader.so", File(revised[1]).name)
        assertEquals(dir.path, revised[2])
        assertEquals(
            listOf("${dir.path}/inbox:/root/.gemini/antigravity-cli/brain/$session/.system_generated/messages"),
            revised.drop(3).filter { it.contains(dir.path) },
        )
        assertEquals(before, arguments(null))
    }

    @Test fun revisionBindRejectsChangedOrExposedDirectories() {
        val dir = File(home, java.util.UUID.randomUUID().toString()).canonicalFile
        val inbox = File(dir, "inbox").apply { mkdirs() }
        val notices = File(dir, "notices").apply { mkdirs() }
        fun command(files: File = File(home, "files")) = WorkspaceSubprocess.buildStartCommand(
            proot = File(home, "libproot_agy_exec.so"), filesDir = files, linuxDir = File(home, "linux"),
            tempDir = File(home, "tmp"), shell = "/bin/sh", bindMounts = emptyList(),
            request = WorkspaceSubprocessRequest(listOf("agy", "acp"), agyRevisionInbox = dir),
        )
        assertThrows(IllegalArgumentException::class.java) { command(home) }
        val old = File(inbox, "waiting").apply { createNewFile() }
        assertThrows(IllegalArgumentException::class.java) { command() }
        check(old.delete() && notices.delete())
        Files.createSymbolicLink(notices.toPath(), inbox.toPath())
        assertThrows(IllegalArgumentException::class.java) { command() }
    }

    @Test fun isolatedEmptyWorkspaceNeverMountsHostFilesDir() {
        val proot = File(home, "libproot.so")
        val filesDir = File(home, "secret-host-workspace").apply { mkdirs() }
        val linuxDir = File(home, "linux").apply { mkdirs() }
        val tempDir = File(home, "tmp").apply { mkdirs() }
        val (args, workingDir) = WorkspaceSubprocess.buildStartCommand(
            proot = proot,
            filesDir = filesDir,
            linuxDir = linuxDir,
            tempDir = tempDir,
            shell = "/bin/bash",
            bindMounts = emptyList(),
            request = WorkspaceSubprocessRequest(
                command = listOf("agy", "acp"),
                cwd = "/workspace/subdir",
                mounts = WorkspaceMountSelection(filesScope = "subdir"),
                isolatedEmptyWorkspace = true,
            ),
        )
        val joined = args.joinToString(" ")
        assertTrue("host filesDir must never appear in proot args: $joined", !joined.contains(filesDir.absolutePath))
        assertTrue("empty workspace dir must be bound to /workspace: $joined", joined.contains("cli-empty-workspace:/workspace"))
        assertEquals(File(tempDir, "cli-empty-workspace").canonicalFile, workingDir)
        assertTrue("cwd must reset to /workspace", args.contains("/workspace"))
    }
}
