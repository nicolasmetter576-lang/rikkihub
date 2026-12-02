package me.rerere.rikkihub.data.privilege

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.assistive.AssistiveBallExportBundle
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class PrivilegeServiceTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `privilege configuration is recreated only from the no-backup file`() = runBlocking {
        val noBackup = temp.newFolder("no_backup")
        val local = PrivilegeLocalStore(noBackup)
        local.update {
            it.copy(
                rootEnabled = true,
                accessibilitySelectionCapture = false,
                keepAliveForegroundService = true,
                rootKeepAliveEnabled = true,
                userStoppedAssistiveBall = true,
            )
        }
        val file = File(noBackup, "privilege_local.json")
        assertTrue(file.isFile)
        assertEquals(local.state.value, PrivilegeLocalStore(noBackup).state.value)

        val fields = PrivilegeLocalConfig.serializer().descriptor
        val settings = JsonInstant.encodeToString(Settings())
        val export = AssistiveBallExportBundle.encode(AssistiveBallConfig()).decodeToString()
        for (i in 0 until fields.elementsCount) {
            val key = "\"${fields.getElementName(i)}\""
            assertTrue(key in file.readText())
            assertFalse(key in settings)
            assertFalse(key in export)
        }
        assertEquals(
            PrivilegeLocalConfig(),
            Json.decodeFromString<PrivilegeLocalConfig>("{}"),
        )
    }

    @Test
    fun `disabled Root never opens a shell including refresh and watchdog cleanup`() = runBlocking {
        val local = PrivilegeLocalStore(temp.newFolder())
        var opens = 0
        val service = service(local) {
            opens++
            error("Root is disabled")
        }
        assertFalse(service.requestRoot())
        service.refreshStatus()
        for (op in PrivilegedOp.entries) service.execute(op)
        assertEquals(0, opens)
    }

    @Test
    fun `commands accept only a valid package and bind the Android user from the UID`() = runBlocking {
        val local = PrivilegeLocalStore(temp.newFolder())
        val commands = mutableListOf<String>()
        val service = service(local, pkg = "me.rerere.rikkihub.debug", uid = 1_012_345) {
            PrivilegeService.RootShell(run = { command -> commands += command; emptyList() })
        }
        local.update { it.copy(rootEnabled = true) }
        assertTrue(service.execute(PrivilegedOp.GRANT_OVERLAY_APPOPS))
        assertTrue(service.execute(PrivilegedOp.WHITELIST_BATTERY_IDLE))
        assertTrue(service.execute(PrivilegedOp.SET_STANDBY_ACTIVE))
        assertEquals(
            listOf(
                "appops set --user 10 me.rerere.rikkihub.debug SYSTEM_ALERT_WINDOW allow",
                "dumpsys deviceidle whitelist +me.rerere.rikkihub.debug",
                "am set-standby-bucket --user 10 me.rerere.rikkihub.debug active",
            ),
            commands,
        )
        for (invalid in listOf("", "x;id", "x y", "x/other", "x\nother")) {
            assertTrue(runCatching { service(local, invalid) { error("invalid package reached Root") } }.isFailure)
        }
    }

    @Test
    fun `watchdog stops when any local consent is withdrawn`() = runBlocking {
        for ((name, revoke) in listOf<Pair<String, (PrivilegeLocalConfig) -> PrivilegeLocalConfig>>(
            "ball" to { it.copy(userStoppedAssistiveBall = true) },
            "watchdog" to { it.copy(rootKeepAliveEnabled = false) },
            "root" to { it.copy(rootEnabled = false) },
        )) {
            val fixture = WatchdogFixture(temp.newFolder(name))
            try {
                fixture.arm()
                fixture.setAppRunning(true)
                assertEquals(true, fixture.watchdog.sync(fixture.shell, fixture.token))
                val pid = fixture.pidFile.readText()
                assertEquals(true, fixture.watchdog.sync(fixture.shell, fixture.token))
                assertEquals("A second sync must reuse the running worker", pid, fixture.pidFile.readText())
                fixture.local.update(revoke)
                assertNull(fixture.token)
                assertEquals(false, fixture.watchdog.sync(fixture.shell, fixture.token))
                fixture.awaitStopped()
                assertEquals(0, fixture.wakes())
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `a stale PID belonging to an unrelated process is never killed`() {
        val fixture = WatchdogFixture(temp.newFolder())
        val unrelated = ProcessBuilder("/bin/sh", "-c", "echo $$; exec sleep 10").start()
        try {
            val unrelatedPid = unrelated.inputStream.bufferedReader().readLine().trim()
            fixture.pidFile.parentFile.mkdirs()
            fixture.pidFile.writeText("$unrelatedPid 00000000-0000-0000-0000-000000000000\n")
            assertEquals(false, fixture.watchdog.isRunning(fixture.shell))
            assertEquals(false, fixture.watchdog.sync(fixture.shell, null))
            assertTrue(unrelated.isAlive)
        } finally {
            unrelated.destroyForcibly()
            fixture.close()
        }
    }

    @Test
    fun `force stop is scoped to the current user and prevents all wakes`() = runBlocking {
        val fixture = WatchdogFixture(temp.newFolder())
        try {
            fixture.arm()
            fixture.setAppRunning(true)
            assertEquals(true, fixture.watchdog.sync(fixture.shell, fixture.token))
            fixture.setStopped(true)
            fixture.setAppRunning(false)
            fixture.awaitStopped()
            assertEquals(0, fixture.wakes())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `watchdog uses a shared rolling budget and backs off after three wakes`() = runBlocking {
        val fixture = WatchdogFixture(temp.newFolder())
        try {
            fixture.arm()
            fixture.watchdog.sync(fixture.shell, fixture.token)
            fixture.awaitStopped()
            assertEquals(3, fixture.wakes())
            fixture.watchdog.sync(fixture.shell, fixture.token)
            fixture.awaitStopped()
            assertEquals(3, fixture.wakes())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `watchdog skips dumpsys while app is running and wakes when process becomes zombie`() = runBlocking {
        val fixture = WatchdogFixture(temp.newFolder())
        try {
            fixture.arm()
            fixture.setAppRunning(true)
            fixture.watchdog.sync(fixture.shell, fixture.token)
            Thread.sleep(360)
            assertEquals(0, fixture.dumpsysCalls())
            assertEquals(0, fixture.wakes())

            fixture.setAppZombie(true)
            Thread.sleep(260)
            assertTrue(fixture.dumpsysCalls() >= 1)
            assertTrue(fixture.wakes() >= 1)
        } finally {
            fixture.close()
        }
    }

    private fun service(
        local: PrivilegeLocalStore,
        pkg: String = "me.rerere.rikkihub",
        uid: Int = 12_345,
        open: () -> PrivilegeService.RootShell?,
    ) = PrivilegeService(local, pkg, uid, { true }, { true }, { true }, open)

    /** Runs the production worker against fake Android commands, with a real lock and proc cmdline. */
    private class WatchdogFixture(private val directory: File) {
        private val bin = File(directory, "bin").apply { mkdir() }
        private val procApp = File(directory, "proc/54321").apply { mkdirs() }
        private val state = File(directory, "package")
        private val running = File(directory, "running")
        private val log = File(directory, "wakes")
        private val dumpsysLog = File(directory, "dumpsys.log")
        val pidFile = File(directory, "wd/pid")
        val local = PrivilegeLocalStore(directory)
        val token get() = local.state.value.watchdogToken
        val watchdog = AssistiveWatchdog("me.rerere.rikkihub", 10, UID, local.file)
        val shell = PrivilegeService.RootShell(run = { script ->
            val command = script
                .replace("/data/local/tmp/.rikkihub-wd-me.rerere.rikkihub-10", pidFile.parent)
                .replace("/system/bin:/system/xbin", "$bin:/usr/bin:/bin")
                .replace("/system/bin/sh", "/bin/sh")
                .replace("proc=/proc", "proc='$directory/proc'")
            val process = ProcessBuilder("/bin/sh", "-c", command).redirectError(File("/dev/null")).start()
            check(process.waitFor(5, TimeUnit.SECONDS)) { "Watchdog command did not finish" }
            process.inputStream.bufferedReader().use { it.readLines() }.takeIf { process.exitValue() == 0 }
        })

        init {
            setStopped(false)
            File(procApp, "status").writeText("Uid: \t$UID\t$UID\t$UID\t$UID\n")
            setAppZombie(false)
            executable("dumpsys", "echo 1 >> '$dumpsysLog'; cat '$state'")
            executable("pidof", "[ -e '$running' ] && echo 54321")
            executable("am", "printf '%s\\n' \"\$*\" >> '$log'")
            executable("sleep", "if [ \"\$1\" = 15 ] || [ \"\$1\" = 30 ]; then /bin/sleep 0.15; else /bin/sleep \"\$1\"; fi")
        }

        suspend fun arm() {
            local.update { it.copy(rootEnabled = true, rootKeepAliveEnabled = true) }
            local.setWatchdogArmed(true)
            assertNotNull(token)
        }

        fun setStopped(stopped: Boolean) {
            state.writeText("  User 0: stopped=false\n  User 10: stopped=$stopped installed=true\n")
        }

        fun setAppRunning(value: Boolean) {
            if (value) running.createNewFile() else running.delete()
        }

        fun setAppZombie(zombie: Boolean) {
            val stateChar = if (zombie) "Z" else "S"
            File(procApp, "stat").writeText("54321 (me.rerere (worker)) $stateChar 1 54321 0 0 -1 0 0 0 0 0 0 0 0 20 0 1 0 98765 0\n")
        }

        fun wakes(): Int = if (log.exists()) log.readLines().size else 0

        fun dumpsysCalls(): Int = if (dumpsysLog.exists()) dumpsysLog.readLines().size else 0

        fun awaitStopped() {
            repeat(100) {
                if (watchdog.isRunning(shell) == false) return
                Thread.sleep(30)
            }
            error("Watchdog did not stop")
        }

        fun close() {
            watchdog.sync(shell, null)
        }

        private fun executable(name: String, command: String) {
            File(bin, name).apply {
                writeText("#!/bin/sh\n$command\n")
                check(setExecutable(true))
            }
        }

        private companion object {
            const val UID = 1_012_345
        }
    }
}
