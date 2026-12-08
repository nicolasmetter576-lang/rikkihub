package me.rerere.lansync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end sync scenarios: our engine against a real Syncthing 2.1.7, one scenario per test.
 * "Desktop" is Syncthing's folder, "phone" ours.
 */
class SyncScenarioTest {
    private class Pair(
        val st: SyncthingRig,
        var engine: SyncEngine,
        val identity: Identity,
        val phone: File,
        val desktop: File,
        val indexDir: File,
    ) {
        val phoneId get() = identity.deviceId
        val traced = CopyOnWriteArrayList<kotlin.Pair<BepMessage, Boolean>>()
        /** Stops our engine, runs the block, and starts a new one with the same identity, port and folder. */
        lateinit var restart: suspend (between: () -> Unit) -> Unit
    }

    @Test
    fun `S1 desktop creates, edits and deletes - phone follows`() = scenario {
        write(desktop, "a.txt", "one")
        write(desktop, "sub/b.txt", "two")
        st.scan(F)
        converge()
        assertEquals("one", File(phone, "a.txt").readText())
        assertEquals("two", File(phone, "sub/b.txt").readText())

        write(desktop, "a.txt", "one, edited")
        st.scan(F)
        converge()
        assertEquals("one, edited", File(phone, "a.txt").readText())

        File(desktop, "sub/b.txt").delete()
        st.scan(F)
        converge()
        assertFalse(File(phone, "sub/b.txt").exists())
        assertEquals(0, conflicts(phone).size)
    }

    @Test
    fun `S2 phone creates, edits and deletes - desktop follows`() = scenario {
        write(phone, "a.txt", "one")
        write(phone, "sub/b.txt", "")
        engine.scan(F)
        converge()
        assertEquals("one", File(desktop, "a.txt").readText())
        assertEquals("live empty file arrives as a file", 0L, File(desktop, "sub/b.txt").length())

        write(phone, "a.txt", "one, edited")
        engine.scan(F)
        converge()
        assertEquals("one, edited", File(desktop, "a.txt").readText())

        File(phone, "a.txt").delete()
        engine.scan(F)
        converge()
        assertFalse(File(desktop, "a.txt").exists())
        assertEquals("deleting a file leaves its record a tombstone with no content", true, st.file(F, "a.txt")["global"]!!.jsonObject["deleted"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `S3 nested and empty directories both ways, and type changes`() = scenario {
        File(desktop, "d1/d2/d3").mkdirs()
        write(desktop, "d1/x.txt", "x")
        File(phone, "p1/p2").mkdirs()
        engine.scan(F)
        st.scan(F)
        converge()
        assertTrue(File(phone, "d1/d2/d3").isDirectory)
        assertTrue(File(desktop, "p1/p2").isDirectory)

        // file -> directory on the desktop, directory -> file on the phone
        File(desktop, "d1/x.txt").delete()
        File(desktop, "d1/x.txt").mkdirs()
        File(phone, "p1/p2").delete()
        write(phone, "p1/p2", "now a file")
        st.scan(F)
        engine.scan(F)
        converge()
        assertTrue(File(phone, "d1/x.txt").isDirectory)
        assertEquals("now a file", File(desktop, "p1/p2").readText())

        // removing a tree on one side removes it on the other, deepest first
        File(desktop, "d1").deleteRecursively()
        st.scan(F)
        converge()
        assertFalse(File(phone, "d1").exists())
    }

    @Test
    fun `S4 a renamed file is assembled from local blocks`() = scenario {
        File(desktop, "big.bin").writeBytes(Random.nextBytes(4 shl 20))
        st.scan(F)
        converge()
        val before = st.outBytes(phoneId)
        Files.move(File(desktop, "big.bin").toPath(), File(desktop, "moved/big-renamed.bin").also { it.parentFile.mkdirs() }.toPath())
        st.scan(F)
        converge()
        val sent = st.outBytes(phoneId) - before
        assertTrue("Syncthing sent $sent bytes for a rename; blocks should have come from the phone's own copy", sent < 256 * 1024)
        assertFalse(File(phone, "big.bin").exists())
    }

    @Test
    fun `S5 block sizes at the 2000-block boundary match Syncthing, fresh and retained`() = scenario(timeout = 240.seconds) {
        val threshold = 2000L * BlockSizes.MIN // 250 MiB: from here a fresh file gets 256 KiB blocks
        randomFile(File(desktop, "big.bin"), threshold - 1)
        st.scan(F)
        converge()
        assertSameBlocks("big.bin", expectedBlockSize = BlockSizes.MIN)

        // Grown past the threshold: both keep 128 KiB blocks (within 2x), so it now has more than 2000 blocks.
        File(desktop, "big.bin").appendBytes(byteArrayOf(1, 2))
        st.scan(F)
        converge()
        assertSameBlocks("big.bin", expectedBlockSize = BlockSizes.MIN)

        File(phone, "big.bin").appendBytes(byteArrayOf(3))
        engine.scan(F)
        converge()
        assertSameBlocks("big.bin", expectedBlockSize = BlockSizes.MIN)

        // A fresh file of exactly 2000 x 128 KiB gets 256 KiB blocks on both sides.
        randomFile(File(phone, "fresh.bin"), threshold)
        engine.scan(F)
        converge()
        assertSameBlocks("fresh.bin", expectedBlockSize = 2 * BlockSizes.MIN)
    }

    @Test
    fun `S6a concurrent edits, desktop newer - phone keeps its copy as a conflict named after the desktop`() = scenario {
        syncedFile("a.txt", "base")
        offline {
            write(desktop, "a.txt", "desktop edit", mtime = now() + 60_000)
            st.scan(F)
            write(phone, "a.txt", "phone edit", mtime = now() - 60_000)
            engine.scan(F)
        }
        converge()
        assertEquals("desktop edit", File(phone, "a.txt").readText())
        val copies = conflicts(phone)
        assertEquals(copies.toString(), 1, copies.size)
        assertTrue(copies[0], Regex("""a\.sync-conflict-\d{8}-\d{6}-${st.deviceId.shortString}\.txt""").matches(copies[0]))
        assertEquals("phone edit", File(phone, copies[0]).readText())
    }

    @Test
    fun `S6b concurrent edits, phone newer - Syncthing keeps its copy as a conflict named after the phone`() = scenario {
        syncedFile("notes.md", "base")
        offline {
            write(desktop, "notes.md", "desktop edit", mtime = now() - 60_000)
            st.scan(F)
            write(phone, "notes.md", "phone edit", mtime = now() + 60_000)
            engine.scan(F)
        }
        converge()
        assertEquals("phone edit", File(desktop, "notes.md").readText())
        val copies = conflicts(desktop)
        assertEquals(copies.toString(), 1, copies.size)
        assertTrue(copies[0], Regex("""notes\.sync-conflict-\d{8}-\d{6}-${phoneId.shortString}\.md""").matches(copies[0]))
        assertEquals("desktop edit", File(desktop, copies[0]).readText())
    }

    @Test
    fun `S6c an edit that saw the other side's last version is no conflict`() = scenario {
        syncedFile("a.txt", "base")
        write(phone, "a.txt", "phone edit")
        engine.scan(F)
        converge()
        write(desktop, "a.txt", "desktop edit on top")
        st.scan(F)
        converge()
        assertEquals("desktop edit on top", File(phone, "a.txt").readText())
        assertEquals(0, conflicts(phone).size + conflicts(desktop).size)
    }

    @Test
    fun `S7a phone deletes, older desktop edit loses - desktop keeps it as a conflict copy`() = scenario {
        syncedFile("a.txt", "base")
        offline {
            write(desktop, "a.txt", "desktop edit", mtime = now() - 3_600_000)
            st.scan(F)
            File(phone, "a.txt").delete()
            engine.scan(F)
        }
        converge()
        assertFalse(File(phone, "a.txt").exists())
        val copies = conflicts(desktop)
        assertEquals(copies.toString(), 1, copies.size)
        assertEquals("desktop edit", File(desktop, copies[0]).readText())
    }

    @Test
    fun `S7b phone deletes, newer desktop edit wins - phone gets the file back`() = scenario {
        syncedFile("a.txt", "base")
        offline {
            File(phone, "a.txt").delete()
            engine.scan(F)
            write(desktop, "a.txt", "desktop edit", mtime = now() + 3_600_000)
            st.scan(F)
        }
        converge()
        assertEquals("desktop edit", File(phone, "a.txt").readText())
    }

    @Test
    fun `S7c desktop deletes, older phone edit loses - phone keeps it as a conflict copy`() = scenario {
        syncedFile("a.txt", "base")
        offline {
            File(desktop, "a.txt").delete()
            st.scan(F)
            write(phone, "a.txt", "phone edit", mtime = now() - 3_600_000)
            engine.scan(F)
        }
        converge()
        assertFalse(File(desktop, "a.txt").exists())
        val copies = conflicts(phone)
        assertEquals(copies.toString(), 1, copies.size)
        assertTrue("named after the deleting device: ${copies[0]}", copies[0].endsWith("-${st.deviceId.shortString}.txt"))
        assertEquals("phone edit", File(phone, copies[0]).readText())
    }

    @Test
    fun `S7d desktop deletes, newer phone edit wins - desktop gets the file back`() = scenario {
        syncedFile("a.txt", "base")
        offline {
            File(desktop, "a.txt").delete()
            st.scan(F)
            write(phone, "a.txt", "phone edit", mtime = now() + 3_600_000)
            engine.scan(F)
        }
        converge()
        assertEquals("phone edit", File(desktop, "a.txt").readText())
    }

    @Test
    fun `S8 same contents added on both sides before pairing make no conflict`() = scenario(
        setup = { phone, desktop ->
            write(desktop, "same.txt", "identical", mtime = now() - 10_000)
            write(phone, "same.txt", "identical", mtime = now() - 20_000)
            File(desktop, "dir").mkdirs()
            File(phone, "dir").mkdirs()
        },
    ) {
        converge()
        assertEquals(0, conflicts(phone).size + conflicts(desktop).size)
    }

    @Test
    fun `S9 reconnecting exchanges only what changed`() = scenario {
        write(desktop, "a.txt", "a")
        write(phone, "b.txt", "b")
        st.scan(F)
        engine.scan(F)
        converge()
        traced.clear()
        offline {
            write(desktop, "c.txt", "c")
            st.scan(F)
            write(phone, "d.txt", "d")
            engine.scan(F)
        }
        converge()
        val sent = traced.filter { it.second }.map { it.first }
        val received = traced.filter { !it.second }.map { it.first }
        assertTrue("we sent a full Index after reconnecting: $sent", sent.none { it is Index })
        assertTrue("we sent no IndexUpdate: $sent", sent.any { it is IndexUpdate && it.files.any { f -> f.name == "d.txt" } })
        assertTrue("Syncthing sent a full Index after reconnecting: $received", received.none { it is Index })
        assertTrue(received.any { it is IndexUpdate && it.files.any { f -> f.name == "c.txt" } })
    }

    @Test
    fun `S10 a lost index is rebuilt with a new index ID - unchanged files make no conflicts, offline deletions come back`() = scenario {
        write(desktop, "from-desktop.txt", "d")
        write(phone, "from-phone.txt", "p")
        write(phone, "gone.txt", "deleted while the index was lost")
        st.scan(F)
        engine.scan(F)
        converge()
        val firstIndexId = FolderIndex.open(indexDir, F).indexId
        restart {
            File(indexDir, "index.bin").delete()
            File(phone, "gone.txt").delete()
        }
        converge()
        assertTrue("a new index ID", FolderIndex.open(indexDir, F).indexId != firstIndexId)
        assertEquals(0, conflicts(phone).size + conflicts(desktop).size)
        assertEquals("p", File(desktop, "from-phone.txt").readText())
        // Without the old record there is no tombstone to send: the peer's copy is restored.
        assertEquals("deleted while the index was lost", File(phone, "gone.txt").readText())
    }

    @Test
    fun `S11a send-only takes over equal records, never writes, keeps real differences outstanding`() = scenario(
        phoneType = FolderType.SEND_ONLY,
        setup = { phone, desktop ->
            write(phone, "same.txt", "same", mtime = 1_700_000_000_000)
            write(desktop, "same.txt", "same", mtime = 1_700_000_000_000)
        },
    ) {
        write(phone, "mine.txt", "phone")
        engine.scan(F)
        awaitTrue("desktop got the phone's file") { File(desktop, "mine.txt").exists() }
        write(desktop, "mine.txt", "desktop edit")
        write(desktop, "theirs.txt", "desktop only")
        st.scan(F)
        delay(3_000)
        assertEquals("phone", File(phone, "mine.txt").readText())
        assertFalse(File(phone, "theirs.txt").exists())
        val status = engine.status.value.folders.getValue(F)
        assertEquals("mine.txt and theirs.txt stay outstanding", 2, status.needFiles)
        val index = FolderIndex.open(indexDir, F)
        assertEquals("the identical file took the cluster's version", false, index.needs("same.txt"))
    }

    @Test
    fun `S11b receive-only keeps local edits local and adopts the cluster when they are reverted`() = scenario(
        phoneType = FolderType.RECEIVE_ONLY,
    ) {
        syncedFile("a.txt", "base")
        write(phone, "a.txt", "local edit")
        engine.scan(F)
        delay(3_000)
        assertEquals("base", File(desktop, "a.txt").readText())
        assertEquals("local edit", File(phone, "a.txt").readText())

        write(phone, "a.txt", "base")
        engine.scan(F)
        awaitTrue("reverted record is valid again") { FolderIndex.open(indexDir, F).local("a.txt")?.isInvalid == false }
    }

    @Test
    fun `S12 ignore patterns keep files out both ways, with an un-ignored child and a rule added later`() = scenario(
        setup = { phone, _ -> write(phone, ".stignore", "!/build/keep.txt\n/build\nsecret*\n") },
    ) {
        write(desktop, "build/out.o", "o")
        write(desktop, "build/keep.txt", "keep")
        write(desktop, "secret.txt", "s")
        write(desktop, "ok.txt", "ok")
        write(phone, "secret2.txt", "phone secret")
        st.scan(F)
        engine.scan(F)
        awaitTrue("ok.txt and build/keep.txt arrive") { File(phone, "ok.txt").exists() && File(phone, "build/keep.txt").exists() }
        delay(2_000)
        assertFalse(File(phone, "build/out.o").exists())
        assertFalse(File(phone, "secret.txt").exists())
        assertFalse(File(desktop, "secret2.txt").exists())

        // Ignoring something already synced: the phone stops caring, the desktop keeps its copy.
        write(phone, ".stignore", "!/build/keep.txt\n/build\nsecret*\nok.txt\n")
        engine.scan(F)
        write(desktop, "ok.txt", "ok, edited")
        st.scan(F)
        delay(3_000)
        assertEquals("ok", File(phone, "ok.txt").readText())
        assertEquals("ok, edited", File(desktop, "ok.txt").readText())
        assertEquals(0, engine.status.value.folders.getValue(F).needFiles)
    }

    @Test
    fun `S13 sessions - paused to running and back, twice, with changes on both sides`() = scenario(phonePaused = true) {
        write(desktop, "d1.txt", "d1")
        st.scan(F)
        write(phone, "p1.txt", "p1")
        engine.scan(F)
        delay(3_000)
        assertFalse("nothing moves while paused", File(phone, "d1.txt").exists())
        assertEquals(SyncEngine.SessionResult.COMPLETE, engine.syncSession(F, timeout = 60.seconds))
        assertTrue(File(phone, "d1.txt").exists())
        assertTrue(File(desktop, "p1.txt").exists())

        write(desktop, "d2.txt", "d2")
        st.scan(F)
        write(phone, "p1.txt", "p1 edited")
        engine.scan(F)
        delay(2_000)
        assertFalse(File(phone, "d2.txt").exists())
        assertEquals(SyncEngine.SessionResult.COMPLETE, engine.syncSession(F, timeout = 60.seconds))
        assertTrue(File(phone, "d2.txt").exists())
        assertEquals("p1 edited", File(desktop, "p1.txt").readText())
        assertEquals(SyncEngine.FolderState.PAUSED, engine.status.value.folders.getValue(F).state)
    }

    @Test
    fun `S13b cancelling an engine mid-dial leaves no zombie connection and the next manual session completes`() {
        val desktop = Files.createTempDirectory("lansync-s13b-desktop").toFile()
        val phoneDir = Files.createTempDirectory("lansync-s13b-phone").toFile()
        val indexDir = Files.createTempDirectory("lansync-s13b-index").toFile()
        try {
            SyncthingRig.start().use { st ->
                val identity = Identity.generate()
                st.addDevice(identity.deviceId, "phone", "dynamic")
                st.addFolder(F, desktop, listOf(identity.deviceId))
                write(desktop, "from-pc.txt", "hello from pc")
                st.scan(F)
                write(phoneDir, "from-phone.txt", "hello from phone")

                runBlocking {
                    // Repeatedly start an engine that dials Syncthing and cancel it mid-handshake,
                    // mirroring switching a freshly shared workspace from auto -> manual while dialing.
                    repeat(5) { attempt ->
                        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                        val e1 = SyncEngine(identity, "phone", "test", SyncthingRig.freePort(), InetAddress.getLoopbackAddress(), dialInterval = 1.seconds)
                        e1.configure(
                            listOf(SyncEngine.DeviceConfig(st.deviceId, "desktop", listOf("tcp://127.0.0.1:${st.listenPort}"))),
                            listOf(SyncEngine.FolderConfig(F, F, FolderType.SEND_RECEIVE, setOf(st.deviceId), paused = false, FolderIo(phoneDir, phoneDir), indexDir)),
                        )
                        val job = scope.launch { e1.run() }
                        delay((20L + attempt * 35L))
                        job.cancelAndJoin()
                        scope.cancel()
                    }

                    // Now start a fresh engine in manual (paused) mode and run a manual sync session.
                    // If any prior dial leaked a zombie socket, Syncthing will reject the new connection as duplicate.
                    val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    try {
                        val e2 = SyncEngine(identity, "phone", "test", SyncthingRig.freePort(), InetAddress.getLoopbackAddress(), dialInterval = 1.seconds)
                        e2.configure(
                            listOf(SyncEngine.DeviceConfig(st.deviceId, "desktop", listOf("tcp://127.0.0.1:${st.listenPort}"))),
                            listOf(SyncEngine.FolderConfig(F, F, FolderType.SEND_RECEIVE, setOf(st.deviceId), paused = true, FolderIo(phoneDir, phoneDir), indexDir)),
                        )
                        val job2 = scope2.launch { e2.run() }
                        try {
                            assertEquals(SyncEngine.SessionResult.COMPLETE, e2.syncSession(F, timeout = 30.seconds))
                            assertEquals("hello from pc", File(phoneDir, "from-pc.txt").readText())
                            assertEquals("hello from phone", File(desktop, "from-phone.txt").readText())
                        } finally {
                            job2.cancelAndJoin()
                        }
                    } finally {
                        scope2.cancel()
                    }
                }
            }
        } finally {
            desktop.deleteRecursively()
            phoneDir.deleteRecursively()
            indexDir.deleteRecursively()
        }
    }

    @Test
    fun `S14 a local edit during the pull is never overwritten`() {
        var armed = false
        scenario(io = { root ->
            FolderIo(root, root, canApplyNow = { rel ->
                if (armed && rel == "a.txt") {
                    armed = false
                    write(root, "a.txt", "phone edit during pull", mtime = now() + 60_000)
                }
                true
            })
        }) {
            syncedFile("a.txt", "base")
            armed = true
            write(desktop, "a.txt", "desktop edit")
            st.scan(F)
            converge()
            assertEquals("phone edit during pull", File(phone, "a.txt").readText())
            val copies = conflicts(desktop)
            assertEquals(copies.toString(), 1, copies.size)
            assertEquals("desktop edit", File(desktop, copies[0]).readText())
        }
    }

    @Test
    fun `S15 a refused write keeps the local copy and the desktop gets it plus a conflict copy`() = scenario(io = { root ->
        FolderIo(root, root, observe = { change ->
            if (change is FolderIo.Change.Replacing && change.rel == "locked.txt") throw WriteRefusedException(change.rel, "locked")
        })
    }) {
        syncedFile("locked.txt", "final draft")
        write(desktop, "locked.txt", "desktop edit")
        st.scan(F)
        converge()
        assertEquals("final draft", File(phone, "locked.txt").readText())
        assertEquals("final draft", File(desktop, "locked.txt").readText())
        val copies = conflicts(phone)
        assertEquals(copies.toString(), 1, copies.size)
        assertTrue(copies[0].contains(st.deviceId.shortString))
        assertEquals("desktop edit", File(desktop, copies[0]).readText())
    }

    @Test
    fun `S16 names - symlinks unsupported, case-only differences kept apart, non-NFC normalised`() = scenario {
        write(desktop, "target.txt", "t")
        Files.createSymbolicLink(File(desktop, "link").toPath(), File("target.txt").toPath())
        write(desktop, "Readme.md", "upper")
        write(desktop, "README.md", "all caps")
        write(desktop, "é.txt", "decomposed")
        write(phone, "ö.txt", "phone decomposed")
        st.scan(F)
        engine.scan(F)
        awaitTrue("files arrive") { File(phone, "README.md").exists() && File(phone, "é.txt").exists() }
        delay(2_000)
        assertFalse("symlinks aren't made on the phone", Files.exists(File(phone, "link").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.isSymbolicLink(File(desktop, "link").toPath()))
        assertEquals("upper", File(phone, "Readme.md").readText())
        assertEquals("all caps", File(phone, "README.md").readText())
        assertFalse("a non-NFC name of ours is not published", File(desktop, "ö.txt").exists() || File(desktop, "ö.txt").exists())
        val index = FolderIndex.open(indexDir, F)
        assertEquals(LocalFlags.UNSUPPORTED, index.local("link")!!.flags and LocalFlags.UNSUPPORTED)
        assertEquals(0, engine.status.value.folders.getValue(F).needFiles)
    }

    // ---- harness ----

    private fun scenario(
        phoneType: FolderType = FolderType.SEND_RECEIVE,
        phonePaused: Boolean = false,
        timeout: Duration = 120.seconds,
        setup: (phone: File, desktop: File) -> Unit = { _, _ -> },
        io: (File) -> FolderIo = { FolderIo(it, it) },
        block: suspend Pair.() -> Unit,
    ) {
        val desktop = Files.createTempDirectory("lansync-desktop").toFile()
        val phoneDir = Files.createTempDirectory("lansync-phone").toFile()
        val indexDir = Files.createTempDirectory("lansync-index").toFile()
        setup(phoneDir, desktop)
        SyncthingRig.start().use { st ->
            val identity = Identity.generate()
            val port = SyncthingRig.freePort()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var current: Pair? = null
            suspend fun start(): Pair {
                val engine = SyncEngine(identity, "phone", "test", port, InetAddress.getLoopbackAddress(), dialInterval = 2.seconds)
                engine.trace = { _, message, sent ->
                    if (System.getenv("LANSYNC_TRACE") != null) System.err.println("TRACE ${if (sent) "->" else "<-"} ${message.toString().take(300)}")
                    if (message !is ClusterConfig) current?.traced?.add(message to sent)
                }
                engine.configure(
                    listOf(SyncEngine.DeviceConfig(st.deviceId, "desktop", listOf("tcp://127.0.0.1:${st.listenPort}"))),
                    listOf(SyncEngine.FolderConfig(F, F, phoneType, setOf(st.deviceId), phonePaused, io(phoneDir), indexDir)),
                )
                val job = scope.launch { engine.run() }
                val pair = current?.also { it.engine = engine } ?: Pair(st, engine, identity, phoneDir, desktop, indexDir)
                current = pair
                pair.restart = { between ->
                    job.cancelAndJoin()
                    between()
                    start()
                }
                return pair
            }
            try {
                st.addDevice(identity.deviceId, "phone", "tcp://127.0.0.1:$port")
                st.addFolder(F, desktop, listOf(identity.deviceId))
                runBlocking {
                    val pair = start()
                    kotlinx.coroutines.withTimeout(timeout) { pair.block() }
                }
            } catch (e: Throwable) {
                current?.let { System.err.println("--- engine status ---\n${it.engine.status.value}") }
                System.err.println("--- Syncthing log (tail) ---\n${st.log.readLines().takeLast(80).joinToString("\n")}")
                throw e
            } finally {
                scope.cancel()
                desktop.deleteRecursively()
                phoneDir.deleteRecursively()
                indexDir.deleteRecursively()
            }
        }
    }

    /** Both trees equal and both sides settled with nothing outstanding. */
    private suspend fun Pair.converge(timeout: Duration = 90.seconds) {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            if (tree(phone) == tree(desktop) && settled()) return
            delay(300)
        }
        throw AssertionError(
            "no convergence\nphone:   ${tree(phone)}\ndesktop: ${tree(desktop)}\n" +
                "engine:  ${engine.status.value.folders[F]}\nsyncthing: ${st.folderStatus(F)}\ncompletion: ${st.completion(F, phoneId)}",
        )
    }

    private fun Pair.settled(): Boolean {
        val ours = engine.status.value.folders[F] ?: return false
        if (ours.needFiles != 0 || ours.failed.isNotEmpty() || ours.state != SyncEngine.FolderState.IDLE) return false
        if (st.deviceId !in engine.status.value.connected) return false
        val completion = st.completion(F, phoneId)
        val status = st.folderStatus(F)
        return completion["needItems"]!!.jsonPrimitive.long == 0L && completion["needDeletes"]!!.jsonPrimitive.long == 0L &&
            status["needTotalItems"]!!.jsonPrimitive.long == 0L && status["state"]!!.jsonPrimitive.content == "idle"
    }

    private suspend fun awaitTrue(what: String, timeout: Duration = 60.seconds, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeout.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            if (condition()) return
            delay(300)
        }
        throw AssertionError("timed out waiting: $what")
    }

    /** A file both sides have in sync. */
    private suspend fun Pair.syncedFile(name: String, text: String) {
        write(desktop, name, text, mtime = now() - 120_000)
        st.scan(F)
        converge()
    }

    /** Runs [block] while Syncthing refuses the phone, so both sides change without seeing each other. */
    private suspend fun Pair.offline(block: suspend () -> Unit) {
        st.pauseDevice(phoneId, true)
        awaitTrue("disconnected") { st.deviceId !in engine.status.value.connected && !st.isConnected(phoneId) }
        block()
        st.pauseDevice(phoneId, false)
        awaitTrue("reconnected") { st.deviceId in engine.status.value.connected }
    }

    private fun Pair.assertSameBlocks(name: String, expectedBlockSize: Int) {
        val ours = FolderIndex.open(indexDir, F).local(name)!!.file
        val theirs = st.file(F, name)["global"]!!.jsonObject
        assertEquals(expectedBlockSize, ours.blockSize)
        assertEquals(theirs["numBlocks"]!!.jsonPrimitive.int, ours.blocks.size)
        assertEquals(theirs["blocksHash"]!!.jsonPrimitive.content, Base64.getEncoder().encodeToString(ours.blocksHash))
    }

    companion object {
        private const val F = "work"

        fun now() = System.currentTimeMillis()

        fun write(root: File, rel: String, text: String, mtime: Long? = null) {
            val file = File(root, rel)
            file.parentFile.mkdirs()
            file.writeText(text)
            mtime?.let(file::setLastModified)
        }

        private fun randomFile(file: File, size: Long) {
            val random = Random(size)
            file.outputStream().buffered(1 shl 20).use { out ->
                val chunk = ByteArray(1 shl 20)
                var left = size
                while (left > 0) {
                    random.nextBytes(chunk)
                    val n = minOf(left, chunk.size.toLong()).toInt()
                    out.write(chunk, 0, n)
                    left -= n
                }
            }
        }

        fun conflicts(root: File): List<String> =
            root.walkTopDown().filter { it.isFile && Puller.isConflict(it.name) }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()

        /** Relative path to "dir" or the content hash, without Syncthing's and our internal files. */
        fun tree(root: File): Map<String, String> = root.walkTopDown()
            .filter { it != root }
            .map { it.relativeTo(root).invariantSeparatorsPath to it }
            .filter { (rel, _) -> rel.split('/').none { Scanner.reserved(it) } }
            .associate { (rel, f) ->
                rel to when {
                    Files.isSymbolicLink(f.toPath()) -> "link"
                    f.isDirectory -> "dir"
                    else -> MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
                }
            }
            .toSortedMap()
    }
}
