package me.rerere.lansync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** Engine pieces whose edge cases a two-device sync can't reach. */
class SyncUnitTest {
    private val peerA = Identity.generate().deviceId
    private val peerB = Identity.generate().deviceId
    private val me = 0x1111L

    private fun file(name: String, vararg counters: Pair<Long, Long>, invalid: Boolean = false, deleted: Boolean = false, mtime: Long = 1_000) =
        FileInfo(
            name, FileInfoType.FILE, 1, 0b110_100_100, mtime, 0, counters.firstOrNull()?.first ?: 0, deleted, invalid, true,
            Vector(counters.map { Counter(it.first, it.second) }.sortedWith { x, y -> java.lang.Long.compareUnsigned(x.id, y.id) }),
            0, BlockSizes.MIN, emptyList(), ByteArray(0), ByteArray(0), ByteArray(0),
        )

    private fun index() = FolderIndex.open(Files.createTempDirectory("lansync-unit").toFile(), "f")

    @Test
    fun `global is the best valid record and a dominating invalid local copy still counts as having it`() {
        val index = index()
        // Our receive-only change dominates the remote record but is invalid.
        index.putLocal(file("a", me to 5, 0x22L to 1), LocalFlags.RECEIVE_ONLY, null)
        index.mergePeer(peerA, listOf(file("a", 0x22L to 1)))
        assertEquals(peerA, index.global("a")!!.device)
        assertFalse("sorted before the global, so we have it", index.needs("a"))
    }

    @Test
    fun `an all-invalid name has the best invalid record as global and nobody needs it`() {
        val index = index()
        index.mergePeer(peerA, listOf(file("a", 0x22L to 2, invalid = true)))
        index.mergePeer(peerB, listOf(file("a", 0x22L to 1, invalid = true)))
        assertEquals(peerA, index.global("a")!!.device)
        assertFalse(index.needs("a"))
    }

    @Test
    fun `a global deletion is satisfied without a local record, and an equal local version further down too`() {
        val index = index()
        index.mergePeer(peerA, listOf(file("gone", 0x22L to 3, deleted = true)))
        assertFalse(index.needs("gone"))

        // Equal versions: ours ranks before peers anyway, but an invalid copy of ours ranks after them.
        index.putLocal(file("same", 0x22L to 1), LocalFlags.IGNORED, null)
        index.mergePeer(peerA, listOf(file("same", 0x22L to 1)))
        assertFalse(index.needs("same"))
    }

    @Test
    fun `concurrent records - valid beats invalid, then newer mtime, then the greater vector`() {
        val index = index()
        index.mergePeer(peerA, listOf(file("a", 0x22L to 1, mtime = 2_000)))
        index.mergePeer(peerB, listOf(file("a", 0x33L to 1, mtime = 1_000)))
        assertEquals(peerA, index.global("a")!!.device)
        index.mergePeer(peerA, listOf(file("a", 0x22L to 1, mtime = 2_000, invalid = true)))
        assertEquals(peerB, index.global("a")!!.device)
    }

    @Test
    fun `vector counters compare and grow unsigned`() {
        val high = Vector(listOf(Counter(me, -5L))) // above Long.MAX_VALUE as unsigned
        assertEquals(-4L, high.update(me, nowSeconds = 1_800_000_000).counter(me))
        assertEquals(Vector.Ordering.GREATER, high.compare(Vector(listOf(Counter(me, 1_800_000_000)))))
        val merged = high.merge(Vector(listOf(Counter(me, 7))))
        assertEquals(-5L, merged.counter(me))
        // IDs sort unsigned too: a high-bit ID goes last.
        val ids = Vector(emptyList()).update(-1L, 10).update(1L, 10).counters.map { it.id }
        assertEquals(listOf(1L, -1L), ids)
    }

    @Test
    fun `conflict names match Syncthing's format, extension rule and short ID`() {
        val zone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            // base32("abcdefgh") starts MFRGGZD; checked with Python's base64.b32encode.
            val device = DeviceId.fromBytes("abcdefgh".toByteArray() + ByteArray(24))
            val at = 1_796_731_683_000L // 2026-12-08 12:08:03 UTC
            assertEquals(device.shortString, DeviceId.shortString(device.shortId))
            assertEquals("MFRGGZD", device.shortString)
            assertEquals("dir/notes.sync-conflict-20261208-120803-MFRGGZD.md", Puller.conflictName("dir/notes.md", device.shortId, at))
            assertEquals("a.tar.sync-conflict-20261208-120803-MFRGGZD.gz", Puller.conflictName("a.tar.gz", device.shortId, at))
            // filepath.Ext of a dotfile is the whole name.
            assertEquals("dir/.sync-conflict-20261208-120803-MFRGGZD.bashrc", Puller.conflictName("dir/.bashrc", device.shortId, at))
            assertEquals("v1.0/README.sync-conflict-20261208-120803-MFRGGZD", Puller.conflictName("v1.0/README", device.shortId, at))
            assertEquals("x.sync-conflict-20261208-120803-.txt", Puller.conflictName("x.txt", 0, at))
            assertTrue(Puller.isConflict("d/a.sync-conflict-20261208-120803-MFRGGZD.txt"))
            assertFalse(Puller.isConflict("a.sync-conflict-dir/plain.txt"))
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test
    fun `ignore rules - first match wins, unanchored at any depth, anchored, case folding, directories`() {
        val ignores = Ignores(listOf("// comment", "!/build/keep.txt", "/build", "*.tmp", "(?i)Secret*", "cache/", "a/**/z"))
        assertFalse(ignores.isIgnored("build/keep.txt"))
        assertTrue(ignores.isIgnored("build"))
        assertTrue(ignores.isIgnored("build/out/o.o"))
        assertFalse("anchored", ignores.isIgnored("src/build/x"))
        assertTrue(ignores.isIgnored("deep/down/x.tmp"))
        assertTrue(ignores.isIgnored("SECRET.txt"))
        assertTrue(ignores.isIgnored("sub/secretive"))
        assertTrue(ignores.isIgnored("x/cache/y"))
        assertFalse("a trailing slash only matches the directory's contents", ignores.isIgnored("cachex"))
        assertTrue(ignores.isIgnored("a/b/c/z"))
        assertFalse(ignores.canSkipIgnoredDirs)
        assertTrue(Ignores(listOf("*.log")).canSkipIgnoredDirs)
    }

    @Test
    fun `ignore includes are read in place, relative to the including file, without loops`() {
        val root = Files.createTempDirectory("lansync-ignore").toFile()
        File(root, ".stignore").writeText("#include rules/more.txt\nlocal.txt\n")
        File(root, "rules").mkdirs()
        File(root, "rules/more.txt").writeText("from-include\n#include ../.stignore\n")
        val ignores = Ignores.load(root)
        assertTrue(ignores.isIgnored("from-include"))
        assertTrue(ignores.isIgnored("local.txt"))
        assertFalse(ignores.isIgnored("other"))
        root.deleteRecursively()
    }

    @Test
    fun `index batches stop at 1000 files or 5000 blocks but keep a rename's delete with its add`() {
        fun f(i: Int, deleted: Boolean = false, blocks: Int = 0) = file("f$i", me to 1, deleted = deleted).copy(
            sequence = i.toLong(), blocks = List(blocks) { BlockInfo(it.toLong() * BlockSizes.MIN, BlockSizes.MIN, ByteArray(32)) },
        )
        assertEquals(listOf(1000, 1), SyncEngine.batches((1..1001).map { f(it) }).map { it.size })
        assertEquals(listOf(1001), SyncEngine.batches((1..1000).map { f(it) } + f(1001, deleted = true)).map { it.size })
        assertEquals(listOf(1001, 1), SyncEngine.batches((1..1000).map { f(it) } + f(1001, deleted = true) + f(1002, deleted = true)).map { it.size })
        assertEquals(listOf(5, 1), SyncEngine.batches((1..6).map { f(it, blocks = 1000) }).map { it.size })
        assertEquals(emptyList<List<FileInfo>>(), SyncEngine.batches(emptyList()))
    }

    @Test
    fun `unusable names and symlinks get an unsupported record and are not needed any more`(): Unit = runBlocking {
        val root = Files.createTempDirectory("lansync-names").toFile()
        val index = index()
        val long = "x".repeat(300)
        index.mergePeer(peerA, listOf(file("dir/$long.txt", 0x22L to 1), file("link", 0x22L to 1).copy(type = FileInfoType.SYMLINK)))
        val result = Puller(index, Mutex(), FolderIo(root, root), me, FolderType.SEND_RECEIVE, { _, _, _, _ -> null }).pull(Ignores.NONE)
        assertTrue(result.failed.toString(), result.failed.isEmpty())
        assertEquals(LocalFlags.UNSUPPORTED, index.local("dir/$long.txt")!!.flags)
        assertEquals(LocalFlags.UNSUPPORTED, index.local("link")!!.flags)
        assertFalse(index.needs("link"))
        assertEquals("nothing written", 0, root.listFiles()!!.size)
        // and peers see it as invalid, keeping their copy
        assertTrue(index.localSince(0).all { it.invalid })
        root.deleteRecursively()
    }

    @Test
    fun `a missing folder root publishes nothing`() {
        val root = Files.createTempDirectory("lansync-root").toFile()
        File(root, "a.txt").writeText("a")
        val index = index()
        Scanner(root, me, false).scan(index, Ignores.NONE)
        val sequence = index.sequence
        root.deleteRecursively()
        assertThrows(FolderUnavailableException::class.java) { Scanner(root, me, false).scan(index, Ignores.NONE) }
        assertEquals(sequence, index.sequence)
        assertFalse(index.local("a.txt")!!.file.deleted)
    }

    @Test
    fun `an unreadable directory is not taken for deleted`() {
        val root = Files.createTempDirectory("lansync-perm").toFile()
        File(root, "locked").mkdirs()
        File(root, "locked/a.txt").writeText("a")
        val index = index()
        Scanner(root, me, false).scan(index, Ignores.NONE)
        assumeTrue("needs a non-root user", File(root, "locked").setReadable(false) && !File(root, "locked").canRead())
        try {
            Scanner(root, me, false).scan(index, Ignores.NONE)
            assertFalse(index.local("locked/a.txt")!!.file.deleted)
        } finally {
            File(root, "locked").setReadable(true)
            root.deleteRecursively()
        }
    }

    @Test
    fun `a racy file is hashed again on the next scan even when its stamp looks the same`() {
        val root = Files.createTempDirectory("lansync-racy").toFile()
        val index = index()
        val f = File(root, "a.txt").apply { writeText("one") }
        // Millisecond stamp, so that setting it again later reproduces it exactly.
        val stamp = System.currentTimeMillis()
        f.setLastModified(stamp)
        Scanner(root, me, false).scan(index, Ignores.NONE)
        assertTrue(index.local("a.txt")!!.flags and LocalFlags.AMBIGUOUS != 0)
        // Same size and mtime, different bytes: only the forced rehash notices.
        f.writeText("two")
        f.setLastModified(stamp)
        val changed = Scanner(root, me, false, nowMillis = { System.currentTimeMillis() + 10_000 }).scan(index, Ignores.NONE)
        assertEquals(listOf("a.txt"), changed.map { it.name })
        assertEquals(0, index.local("a.txt")!!.flags and LocalFlags.AMBIGUOUS)
        root.deleteRecursively()
    }

    @Test
    fun `an edit records the previous blocks hash, a deletion clears content and names the deleter`() {
        val root = Files.createTempDirectory("lansync-prev").toFile()
        val index = index()
        val f = File(root, "a.txt").apply { writeText("one") }
        f.setLastModified(1_700_000_000_000)
        val later = { 1_800_000_000_000L }
        Scanner(root, me, false, later).scan(index, Ignores.NONE)
        val first = index.local("a.txt")!!.file
        f.writeText("two!")
        f.setLastModified(1_700_000_100_000)
        Scanner(root, me, false, later).scan(index, Ignores.NONE)
        val second = index.local("a.txt")!!.file
        assertTrue(second.previousBlocksHash.contentEquals(first.blocksHash))
        assertFalse(second.inConflictWith(first))
        f.delete()
        Scanner(root, me, false, later).scan(index, Ignores.NONE)
        val gone = index.local("a.txt")!!.file
        assertTrue(gone.deleted)
        assertTrue(gone.blocks.isEmpty() && gone.blocksHash.isEmpty())
        assertEquals(me, gone.modifiedBy)
        assertEquals(Vector.Ordering.GREATER, gone.version.compare(second.version))
        root.deleteRecursively()
    }

    @Test
    fun `the index survives a reload with rows and sequence from one generation`() {
        val dir = Files.createTempDirectory("lansync-idx").toFile()
        val index = FolderIndex.open(dir, "f")
        index.putLocal(file("a", me to 1).copy(platform = byteArrayOf(10, 2, 8, 1)), LocalFlags.RECEIVE_ONLY, DiskStamp(false, 1, 42))
        index.resetPeer(peerA, 77)
        index.mergePeer(peerA, listOf(file("b", 0x22L to 1).copy(sequence = 9)))
        index.save()
        val again = FolderIndex.open(dir, "f")
        assertEquals(index.indexId, again.indexId)
        assertEquals(1L, again.sequence)
        assertEquals(DiskStamp(false, 1, 42), again.local("a")!!.disk)
        assertTrue("platform bytes kept", again.local("a")!!.file.platform.contentEquals(byteArrayOf(10, 2, 8, 1)))
        assertEquals(LocalFlags.RECEIVE_ONLY, again.local("a")!!.flags)
        assertTrue("sent with an empty version", again.localSince(0).single().version.counters.isEmpty())
        assertEquals(77L, again.peer(peerA)!!.indexId)
        assertEquals(9L, again.peer(peerA)!!.maxSequence)
        File(dir, "index.bin").writeBytes(byteArrayOf(1, 2, 3))
        val fresh = FolderIndex.open(dir, "f")
        assertNull(fresh.local("a"))
        assertTrue(fresh.indexId != index.indexId)
        dir.deleteRecursively()
    }

    // ---- protocol & edge-case regressions ----

    private fun dir(name: String, vararg counters: Pair<Long, Long>) = file(name, *counters).copy(type = FileInfoType.DIRECTORY, size = 0)

    private suspend fun pull(index: FolderIndex, root: File, type: FolderType = FolderType.SEND_RECEIVE) =
        Puller(index, Mutex(), FolderIo(root, root), me, type, { _, _, _, _ -> null }).pull(Ignores.NONE)

    @Test
    fun `a pull never recreates a missing folder root`(): Unit = runBlocking {
        val root = Files.createTempDirectory("lansync-gone").toFile()
        root.delete()
        val index = index()
        index.mergePeer(peerA, listOf(dir("docs", 0x22L to 1)))
        val result = pull(index, root)
        assertFalse(root.exists())
        assertTrue(result.failed.containsKey("docs"))
    }

    @Test
    fun `nothing is written through a parent that became a symlink`(): Unit = runBlocking {
        val root = Files.createTempDirectory("lansync-link").toFile()
        val outside = Files.createTempDirectory("lansync-outside").toFile()
        val index = index()
        File(root, "d").mkdirs()
        Scanner(root, me, false).scan(index, Ignores.NONE)
        File(root, "d").delete()
        Files.createSymbolicLink(File(root, "d").toPath(), outside.toPath())
        index.mergePeer(peerA, listOf(dir("d/sub", 0x22L to 1)))
        val result = pull(index, root)
        assertEquals(0, outside.listFiles()!!.size)
        assertTrue(result.toString(), "d/sub" in result.rescan)
        root.deleteRecursively()
        outside.deleteRecursively()
    }

    @Test
    fun `a conflict copy never replaces an existing file`() {
        val root = Files.createTempDirectory("lansync-copy").toFile()
        File(root, "a.txt").writeText("mine")
        File(root, "a.sync-conflict-1.txt").writeText("older copy")
        val io = FolderIo(root, root)
        val applied = io.delete("a.txt", io.stamp("a.txt")!!, { "a.sync-conflict-${it + 1}.txt" })
        assertEquals("a.sync-conflict-2.txt", applied.conflictCopy)
        assertEquals("older copy", File(root, "a.sync-conflict-1.txt").readText())
        assertEquals("mine", File(root, "a.sync-conflict-2.txt").readText())
        root.deleteRecursively()
    }

    @Test
    fun `an ignored record that becomes valid again keeps only our counter`() {
        val root = Files.createTempDirectory("lansync-unignore").toFile()
        val index = index()
        File(root, "draft.txt").writeText("old bytes")
        // Ignored here while the desktop moved on to its version 5.
        index.putLocal(file("draft.txt", 0x22L to 5).copy(blocks = emptyList()), LocalFlags.IGNORED, null)
        Scanner(root, me, false).scan(index, Ignores.NONE)
        val mine = index.local("draft.txt")!!.file
        assertEquals(listOf(me), mine.version.counters.map { it.id })
        assertTrue(mine.version.compare(Vector(listOf(Counter(0x22L, 5)))).name.startsWith("CONCURRENT"))
        root.deleteRecursively()
    }

    @Test
    fun `ignoring and then removing a file is not a deletion`() {
        val root = Files.createTempDirectory("lansync-ign-del").toFile()
        val index = index()
        File(root, "a.txt").writeText("a")
        Scanner(root, me, false).scan(index, Ignores.NONE)
        File(root, "a.txt").delete()
        Scanner(root, me, false).scan(index, Ignores(listOf("a.txt")))
        assertFalse(index.local("a.txt")!!.file.deleted)
        assertEquals(LocalFlags.IGNORED, index.local("a.txt")!!.flags and LocalFlags.IGNORED)
        root.deleteRecursively()
    }

    @Test
    fun `a targeted scan below an unreadable directory deletes nothing`() {
        val root = Files.createTempDirectory("lansync-target").toFile()
        File(root, "locked").mkdirs()
        File(root, "locked/a.txt").writeText("a")
        val index = index()
        Scanner(root, me, false).scan(index, Ignores.NONE)
        assumeTrue("needs a non-root user", File(root, "locked").setExecutable(false) && !File(root, "locked/a.txt").exists())
        try {
            Scanner(root, me, false).scan(index, Ignores.NONE, listOf("locked/a.txt"))
            assertFalse(index.local("locked/a.txt")!!.file.deleted)
        } finally {
            File(root, "locked").setExecutable(true)
            root.deleteRecursively()
        }
    }

    @Test
    fun `an unchanged receive-only edit is not published again on every scan`() {
        val root = Files.createTempDirectory("lansync-ro").toFile()
        val index = index()
        File(root, "a.txt").apply { writeText("local edit"); setLastModified(1_700_000_000_000) }
        File(root, "d").mkdirs()
        val later = { 1_800_000_000_000L }
        Scanner(root, me, true, later).scan(index, Ignores.NONE)
        val sequence = index.sequence
        assertEquals(LocalFlags.RECEIVE_ONLY, index.local("a.txt")!!.flags)
        assertEquals(emptyList<FileInfo>(), Scanner(root, me, true, later).scan(index, Ignores.NONE))
        assertEquals(sequence, index.sequence)
        root.deleteRecursively()
    }

    @Test
    fun `internal directories are reserved all the way down, and a broken include is an error`() {
        assertTrue(Scanner.reserved(".stversions/a.txt"))
        assertTrue(Scanner.reserved("sub/.stfolder/x"))
        assertFalse(Scanner.reserved("notes/stversions.txt"))
        val root = Files.createTempDirectory("lansync-inc").toFile()
        File(root, ".stignore").writeText("#include missing.txt\n")
        assertThrows(java.io.IOException::class.java) { Ignores.load(root) }
        // Only `//` starts a comment; any other `#` line is a pattern.
        assertTrue(Ignores(listOf("#hash")).isIgnored("#hash"))
        root.deleteRecursively()
    }

    @Test
    fun `scan and syncSession return promptly instead of hanging when the engine stops`(): Unit = runBlocking {
        val root = Files.createTempDirectory("lansync-stop-root").toFile()
        val indexDir = Files.createTempDirectory("lansync-stop-index").toFile()
        try {
            File(root, "a.txt").writeText("hello")
            val id = Identity.generate()
            val peer = Identity.generate().deviceId
            val engine = SyncEngine(id, "phone", "test", SyncthingRig.freePort(), InetAddress.getLoopbackAddress(), dialInterval = 1.seconds)
            engine.configure(
                listOf(SyncEngine.DeviceConfig(peer, "desktop", listOf("tcp://127.0.0.1:${SyncthingRig.freePort()}"))),
                listOf(SyncEngine.FolderConfig("f", "f", FolderType.SEND_RECEIVE, setOf(peer), paused = false, FolderIo(root, root), indexDir)),
            )
            val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val runJob = engineScope.launch { engine.run() }
            // Start syncSession while the engine is running, then stop the engine mid-session.
            val session = async { engine.syncSession("f", timeout = 30.seconds, connectWait = 15.seconds) }
            delay(150)
            runJob.cancelAndJoin()
            engineScope.cancel()

            assertTrue(engine.isStopped)
            assertEquals(SyncEngine.SessionResult.STOPPED, withTimeout(5.seconds) { session.await() })
            // Subsequent calls on a stopped engine must also return immediately instead of hanging on closed folder loops.
            assertFalse(withTimeout(5.seconds) { engine.scan("f") })
            assertEquals(SyncEngine.SessionResult.STOPPED, withTimeout(5.seconds) { engine.syncSession("f", timeout = 30.seconds) })
        } finally {
            root.deleteRecursively()
            indexDir.deleteRecursively()
        }
    }

    @Test
    fun `ByteArrayKey matches by content equality and lookup toHex covers all byte values`() {
        val a1 = ByteArrayKey(byteArrayOf(0x00, 0x0a, 0x7f, 0x80.toByte(), 0xff.toByte()))
        val a2 = ByteArrayKey(byteArrayOf(0x00, 0x0a, 0x7f, 0x80.toByte(), 0xff.toByte()))
        val b = ByteArrayKey(byteArrayOf(0x00, 0x0a, 0x7f, 0x81.toByte(), 0xff.toByte()))
        assertEquals(a1, a2)
        assertEquals(a1.hashCode(), a2.hashCode())
        assertNotEquals(a1, b)
        val map = HashMap<ByteArrayKey, String>().apply { put(a1, "hit") }
        assertEquals("hit", map[a2])
        assertNull(map[b])

        val allBytes = ByteArray(256) { it.toByte() }
        val expected = allBytes.joinToString("") { "%02x".format(it) }
        val actual = with(Puller.Companion) { allBytes.toHex() }
        assertEquals(expected, actual)
    }

    @Test
    fun `puller bounds in-flight worker concurrency by MAX_IN_FLIGHT_BYTES and reuses LocalBlockCache across rounds`(): Unit = runBlocking {
        val root = Files.createTempDirectory("lansync-pull-cap").toFile()
        val indexDir = Files.createTempDirectory("lansync-pull-cap-idx").toFile()
        try {
            val index = FolderIndex.open(indexDir, "f")
            val sha = MessageDigest.getInstance("SHA-256")
            // 20 blocks advertised with 16 MiB blockSize -> permits = (32 MiB / 16 MiB) = 2 workers max.
            val chunkBytes = List(20) { i -> ByteArray(1024) { j -> ((i * 31 + j) and 0xFF).toByte() } }
            val blockInfos = chunkBytes.mapIndexed { i, bytes ->
                BlockInfo(i.toLong() * bytes.size, bytes.size, sha.digest(bytes))
            }
            val totalSize = chunkBytes.sumOf { it.size.toLong() }
            val remoteFile = file("big.bin", 0x22L to 1).copy(
                size = totalSize,
                blockSize = BlockSizes.MAX,
                blocks = blockInfos,
                blocksHash = Scanner.blocksHash(blockInfos),
            )
            index.mergePeer(peerA, listOf(remoteFile))

            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            val requests = AtomicInteger(0)
            val cache = Puller.LocalBlockCache()

            val round1 = Puller(
                index = index,
                mutex = Mutex(),
                io = FolderIo(root, root),
                myShort = me,
                type = FolderType.SEND_RECEIVE,
                request = { _, _, _, blockNo ->
                    requests.incrementAndGet()
                    val now = active.incrementAndGet()
                    maxActive.accumulateAndGet(now, ::maxOf)
                    try {
                        delay(15)
                        chunkBytes[blockNo]
                    } finally {
                        active.decrementAndGet()
                    }
                },
                localBlocks = cache,
            ).pull(Ignores.NONE)

            assertTrue(round1.failed.toString(), round1.failed.isEmpty())
            assertEquals(20, requests.get())
            assertTrue("expected <= 2 concurrent workers for 16 MiB blockSize, got ${maxActive.get()}", maxActive.get() <= 2)
            assertArrayEquals(chunkBytes.reduce(ByteArray::plus), File(root, "big.bin").readBytes())

            // Round 2: peer announces a copy with the exact same blocks; LocalBlockCache should assemble it with 0 peer requests.
            val copyFile = remoteFile.copy(name = "copy.bin", sequence = 2)
            index.mergePeer(peerA, listOf(copyFile))
            val round2Requests = AtomicInteger(0)
            val round2 = Puller(
                index = index,
                mutex = Mutex(),
                io = FolderIo(root, root),
                myShort = me,
                type = FolderType.SEND_RECEIVE,
                request = { _, _, _, _ ->
                    round2Requests.incrementAndGet()
                    null
                },
                localBlocks = cache,
            ).pull(Ignores.NONE)

            assertTrue(round2.failed.toString(), round2.failed.isEmpty())
            assertEquals("copy should reuse local blocks without peer fetches", 0, round2Requests.get())
            assertArrayEquals(File(root, "big.bin").readBytes(), File(root, "copy.bin").readBytes())
        } finally {
            root.deleteRecursively()
            indexDir.deleteRecursively()
        }
    }

    @Test
    fun `FolderIndex global, needs, needed, neededFiles and hasNeeded match candidate sort semantics`() {
        val peerC = Identity.generate().deviceId

        fun referenceGlobal(index: FolderIndex, name: String): FolderIndex.Candidate? {
            val sorted = index.candidates(name)
            return sorted.firstOrNull { !it.file.invalid } ?: sorted.firstOrNull()
        }

        fun referenceNeeds(index: FolderIndex, name: String): Boolean {
            val sorted = index.candidates(name)
            if (sorted.isEmpty()) return false
            val globalIndex = sorted.indexOfFirst { !it.file.invalid }.coerceAtLeast(0)
            val global = sorted[globalIndex].file
            val localIndex = sorted.indexOfFirst { it.device == null }
            val have = localIndex in 0..globalIndex ||
                (localIndex >= 0 && sorted[localIndex].file.version.compare(global.version) == Vector.Ordering.EQUAL) ||
                (localIndex < 0 && global.deleted)
            return !have && !global.invalid
        }

        fun assertIndexMatchesReference(index: FolderIndex) {
            val expectedNeededNames = index.names().filter { referenceNeeds(index, it) }.toSet()
            for (name in index.names()) {
                val expectedGlobal = referenceGlobal(index, name)
                val actualGlobal = index.global(name)
                assertEquals("global($name) device", expectedGlobal?.device, actualGlobal?.device)
                assertEquals("global($name) file", expectedGlobal?.file, actualGlobal?.file)
                assertEquals("needs($name)", referenceNeeds(index, name), index.needs(name))
            }
            assertEquals(expectedNeededNames, index.needed().toSet())
            assertEquals(expectedNeededNames, index.neededFiles().map { it.name }.toSet())
            assertEquals(expectedNeededNames.isNotEmpty(), index.hasNeeded())
            for (f in index.neededFiles()) {
                assertEquals(referenceGlobal(index, f.name)!!.file, f)
            }
        }

        // 0 peers (local-only)
        val zeroPeers = index()
        zeroPeers.putLocal(file("only-local", me to 1), 0, null)
        zeroPeers.putLocal(file("only-local-invalid", me to 1), LocalFlags.IGNORED, null)
        assertIndexMatchesReference(zeroPeers)
        assertFalse(zeroPeers.hasNeeded())

        // 1 peer fast path
        val onePeer = index()
        onePeer.putLocal(file("equal", 0x22L to 2), 0, null)
        onePeer.putLocal(file("behind", 0x22L to 1), 0, null)
        onePeer.putLocal(file("ahead", me to 2, 0x22L to 1), 0, null)
        onePeer.putLocal(file("ro-ahead", me to 5, 0x22L to 1), LocalFlags.RECEIVE_ONLY, null)
        onePeer.putLocal(file("ign-equal", 0x22L to 3), LocalFlags.IGNORED, null)
        onePeer.putLocal(file("ign-behind", 0x22L to 1), LocalFlags.IGNORED, null)
        onePeer.putLocal(file("conc-local-newer", me to 1, mtime = 5_000), 0, null)
        onePeer.putLocal(file("conc-peer-newer", me to 1, mtime = 1_000), 0, null)
        onePeer.putLocal(file("conc-local-invalid", me to 1, mtime = 9_000), LocalFlags.RECEIVE_ONLY, null)
        onePeer.mergePeer(
            peerA,
            listOf(
                file("equal", 0x22L to 2),
                file("behind", 0x22L to 2),
                file("ahead", 0x22L to 1),
                file("ro-ahead", 0x22L to 1),
                file("ign-equal", 0x22L to 3),
                file("ign-behind", 0x22L to 2),
                file("conc-local-newer", 0x22L to 1, mtime = 2_000),
                file("conc-peer-newer", 0x22L to 1, mtime = 4_000),
                file("conc-local-invalid", 0x22L to 1, mtime = 1_000),
                file("remote-new", 0x22L to 1),
                file("remote-deleted", 0x22L to 1, deleted = true),
                file("remote-invalid", 0x22L to 1, invalid = true),
            ),
        )
        assertIndexMatchesReference(onePeer)

        // Multi-peer path (3 peers)
        val multiPeer = index()
        multiPeer.putLocal(file("shared", 0x22L to 1), 0, null)
        multiPeer.putLocal(file("all-invalid", me to 1), LocalFlags.IGNORED, null)
        multiPeer.mergePeer(
            peerA,
            listOf(
                file("shared", 0x22L to 2, mtime = 1_000),
                file("all-invalid", 0x22L to 3, invalid = true),
                file("multi-conc", 0x22L to 1, mtime = 2_000),
                file("peer-only-del", 0x22L to 2, deleted = true),
            ),
        )
        multiPeer.mergePeer(
            peerB,
            listOf(
                file("shared", 0x22L to 3, mtime = 900),
                file("all-invalid", 0x33L to 2, invalid = true),
                file("multi-conc", 0x33L to 1, mtime = 3_000),
                file("peer-only-del", 0x22L to 1, deleted = false),
            ),
        )
        multiPeer.mergePeer(
            peerC,
            listOf(
                file("shared", 0x22L to 4, invalid = true),
                file("multi-conc", 0x44L to 1, mtime = 4_000, invalid = true),
            ),
        )
        assertIndexMatchesReference(multiPeer)
    }
}
