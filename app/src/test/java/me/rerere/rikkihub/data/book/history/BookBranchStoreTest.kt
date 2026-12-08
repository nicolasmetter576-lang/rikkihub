package me.rerere.rikkihub.data.book.history

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.workspace.WorkspaceChanges
import me.rerere.workspace.WorkspaceFileSystem
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class BookBranchStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var files: File
    private lateinit var dir: File
    private lateinit var store: BookHistoryStore
    private val scope = CoroutineScope(SupervisorJob())
    private val fs = WorkspaceFileSystem()
    private var now = 1_000_000L
    private var free = Long.MAX_VALUE
    private val ai = HistorySource.Ai("conversation", "reply")

    @Before
    fun setUp() {
        files = tmp.newFolder("files").canonicalFile
        dir = File(files.parentFile, "history")
        store = openStore()
    }

    @After
    fun tearDown() {
        WorkspaceChanges.observers = emptyList()
        scope.cancel()
    }

    private fun openStore() = BookHistoryStore(files, { now }, { free })

    private fun attachHistory() = BookHistory(scope, freeSpace = { free }) { now }.also {
        it.setBooks(mapOf("w" to files))
        WorkspaceChanges.observers = listOf(it::onChange)
    }

    private fun seed(path: String, text: String) = File(files, path).apply {
        parentFile!!.mkdirs()
        writeText(text)
        setLastModified(now)
    }

    private fun reserve(chapter: File, name: String) =
        store.pinAndReserveBranch(chapter, chapter.readBytes(), name, setOf("existing-undo"))

    private fun createBranch(chapter: File, name: String): BranchRecord {
        val reservation = reserve(chapter, name)
        val file = seed(reservation.path, chapter.readText())
        return store.commitBranch(reservation.id, file.readBytes())
    }

    private fun persistedVersions() = listOf("objects", "files").flatMap { folder ->
        File(dir, folder).walkTopDown().filter { it.isFile }.toList()
    }.associate { it.relativeTo(dir).path to it.readBytes().toList() }

    private fun assertReserveRefused(reason: BranchRefusedException.Reason, block: () -> Unit) {
        val versions = persistedVersions()
        val branches = store.branches()
        val refused = assertThrows(BranchRefusedException::class.java) { block() }
        assertEquals(reason, refused.reason)
        assertEquals(versions, persistedVersions())
        assertEquals(branches, store.branches())
    }

    private fun objectFile(sha: String) = File(dir, "objects/$sha.gz")

    private fun trashFile(entry: TrashedFile) = File(dir, "trash/${entry.key}/${entry.name}")

    @Test
    fun `invalid names sources sizes and occupied paths leave history untouched`() {
        val chapter = seed("chapter.MD", "正文")
        for (name in listOf("", " ", ".", "..", ".hidden", "草".repeat(61), "a\u001fb", "a\u007fb") +
            "/\\:*?\"<>|".map { "a${it}b" }
        ) {
            assertReserveRefused(BranchRefusedException.Reason.INVALID_NAME) { reserve(chapter, name) }
        }
        assertReserveRefused(BranchRefusedException.Reason.NOT_TRACKED) { reserve(seed("notes.json", "{}"), "Draft") }
        assertReserveRefused(BranchRefusedException.Reason.TOO_LARGE) {
            store.pinAndReserveBranch(chapter, ByteArray((BookStore.MAX_TEXT_BYTES + 1).toInt()), "Draft", emptySet())
        }
        store.scan(HistorySource.External)
        val key = store.keyOf(chapter.name)!!
        val occupiedPath = branchPath(key, "Occupied", "MD")
        val occupied = seed(occupiedPath, "已有文件")
        assertReserveRefused(BranchRefusedException.Reason.DUPLICATE_NAME) { reserve(chapter, "Occupied") }
        assertReserveRefused(BranchRefusedException.Reason.FROM_BRANCH) { reserve(occupied, "Another") }
        assertEquals("已有文件", occupied.readText())

        val unicodeName = "😀".repeat(60)
        val branch = reserve(chapter, "  $unicodeName.md  ")
        assertEquals(unicodeName, branch.name)
        assertEquals(branchPath(key, unicodeName, "MD"), branch.path)
        assertEquals(setOf("existing-undo"), branch.baseUndoIds)
        assertEquals(setOf(branch.baseSha), store.branchShas())
        assertTrue(store.pinned().isEmpty())
    }

    @Test
    fun `pending and active names collide case insensitively for new drafts and rename`() {
        val chapter = seed("chapter.md", "初稿")
        val pending = reserve(chapter, "Draft")
        chapter.writeText("新正文")
        assertReserveRefused(BranchRefusedException.Reason.DUPLICATE_NAME) { reserve(chapter, "dRaFT.MD") }
        val branch = store.commitBranch(pending.id, seed(pending.path, "初稿").readBytes())
        assertReserveRefused(BranchRefusedException.Reason.DUPLICATE_NAME) { reserve(chapter, "DRAFT") }
        val other = createBranch(chapter, "Another")
        assertReserveRefused(BranchRefusedException.Reason.DUPLICATE_NAME) { store.validateRename(other.id, "draft") }
        assertEquals(branch to branch.path, store.validateRename(branch.id, "Draft"))
        val (_, target) = store.validateRename(branch.id, "draft")
        assertEquals(branchPath(branch.chapterKey, "draft", "md"), target)
    }

    @Test
    fun `forking a historic version requires the chapter own readable version`() {
        val chapter = seed("main.md", "旧正文")
        store.checkpoint(chapter, null, HistorySource.Manual)
        val version = store.entries(chapter.name).filterIsInstance<HistoryEntry.Version>().single()
        val other = seed("other.md", "另一章")
        store.checkpoint(other, null, HistorySource.Manual)
        assertReserveRefused(BranchRefusedException.Reason.VERSION_MISSING) {
            store.reserveBranchFromVersion(other, version.sha, "wrong chapter")
        }
        now += 20_000
        chapter.writeText("新正文")
        val (reservation, bytes) = store.reserveBranchFromVersion(chapter, version.sha, "From history")
        assertArrayEquals("旧正文".toByteArray(), bytes)
        assertTrue(reservation.pending)
        assertEquals(version.sha, reservation.baseSha)
        assertEquals(version.at, reservation.baseAt)
        assertEquals(version.at, reservation.forkedFromHistoryAt)
        assertEquals(now, reservation.createdAt)
        assertNull(reservation.baseUndoIds)
        assertEquals(listOf(version), store.entries(chapter.name))
        assertTrue(objectFile(version.sha).delete())
        assertReserveRefused(BranchRefusedException.Reason.VERSION_MISSING) {
            store.reserveBranchFromVersion(chapter, version.sha, "Unreadable")
        }
    }

    @Test
    fun `scan leaves in flight reservations and unfinished writes alone`() {
        val chapter = seed("main.md", "完整正文")
        val reserved = reserve(chapter, "Draft")
        runBlocking { withContext(Dispatchers.IO) { store.scan(HistorySource.External) } }
        assertEquals(reserved, store.branchById(reserved.id))
        val draft = seed(reserved.path, "未写完")
        runBlocking { withContext(Dispatchers.IO) { store.scan(ai) } }
        assertEquals(reserved, store.branchById(reserved.id))
        assertEquals("未写完", draft.readText())
        assertNull(store.keyOf(reserved.path))

        draft.writeText(chapter.readText())
        val committed = store.commitBranch(reserved.id, draft.readBytes())
        assertFalse(committed.pending)
        assertEquals(committed.fileKey, store.keyOf(committed.path))
        assertEquals(HistorySource.Manual, store.currentWriter(committed.path))
    }

    @Test
    fun `aborting a reservation cleans its partial file and releases the base reference`() {
        val chapter = seed("main.md", "正文")
        val reserved = reserve(chapter, "Draft")
        val draft = seed(reserved.path, "partial")
        store.abortBranch(reserved.id)
        assertNull(store.branchById(reserved.id))
        assertNull(store.keyOf(reserved.path))
        assertFalse(draft.exists())
        assertTrue(store.branchShas().isEmpty())
        assertEquals(1, store.entries(chapter.name).size)
    }

    @Test
    fun `restart discards missing empty and partially written files and commits matching normalized text`() {
        val chapter = seed("main.md", "\uFEFF" + "正文的一段。\r\n".repeat(40_000))
        val empty = seed("empty.txt", "")
        val missing = reserve(chapter, "Missing")
        val zero = reserve(chapter, "Zero")
        val partial = reserve(chapter, "Partial")
        val complete = reserve(chapter, "Complete")
        val genuinelyEmpty = reserve(empty, "Empty")
        seed(zero.path, "")
        seed(partial.path, chapter.readText().take(120_000))
        seed(complete.path, BookLocks.normalize(chapter.readText()))
        seed(genuinelyEmpty.path, "")

        val reopened = openStore()
        reopened.scan(HistorySource.External)
        for (record in listOf(missing, zero, partial)) {
            assertNull(reopened.branchById(record.id))
            assertNull(reopened.keyOf(record.path))
            assertFalse(File(files, record.path).exists())
        }
        for (record in listOf(complete, genuinelyEmpty)) {
            val recovered = reopened.branchById(record.id)!!
            assertFalse(recovered.pending)
            assertEquals(record.baseSha, recovered.baseSha)
            assertNotNull(recovered.fileKey)
            assertEquals(recovered.fileKey, openStore().keyOf(record.path))
        }
    }

    @Test
    fun `concurrent reservations consume at most ten chapter slots`() {
        val chapter = seed("main.md", "正文")
        val bytes = chapter.readBytes()
        val results = runBlocking {
            val started = CompletableDeferred<Unit>()
            val attempts = List(16) { number ->
                async(Dispatchers.IO) {
                    started.await()
                    runCatching { store.pinAndReserveBranch(chapter, bytes, "Draft $number", emptySet()) }
                }
            }
            started.complete(Unit)
            attempts.awaitAll()
        }
        val pending = results.mapNotNull { it.getOrNull() }
        assertEquals(MAX_BRANCHES_PER_CHAPTER, pending.size)
        assertEquals(pending.toSet(), store.branches().toSet())
        assertTrue(store.activeBranches().isEmpty())
        for (refused in results.mapNotNull { it.exceptionOrNull() }) {
            assertEquals(BranchRefusedException.Reason.CHAPTER_LIMIT, (refused as BranchRefusedException).reason)
        }
        for (record in pending) {
            seed(record.path, chapter.readText())
            store.commitBranch(record.id, bytes)
        }
        chapter.writeText("超额申请不应留下这一稿")
        assertReserveRefused(BranchRefusedException.Reason.CHAPTER_LIMIT) { reserve(chapter, "Extra") }
        store.scan(HistorySource.External)
        assertEquals(pending.map { it.path }.toSet(), store.activeBranches().map { it.path }.toSet())
    }

    @Test
    fun `the book limit applies to new reservations but external files and trash restore bypass both limits`() {
        val chapters = List(11) { seed("chapter-$it.md", "chapter $it") }
        val first = chapters.first()
        val retired = createBranch(first, "Retired")
        store.delete(File(files, retired.path), HistorySource.Manual)
        val trashed = store.trashed().single()
        chapters.take(10).forEach { chapter ->
            repeat(MAX_BRANCHES_PER_CHAPTER) { createBranch(chapter, "Draft $it") }
        }
        assertEquals(MAX_BRANCHES_PER_BOOK, store.activeBranches().size)
        assertReserveRefused(BranchRefusedException.Reason.BOOK_LIMIT) { reserve(chapters.last(), "Over the limit") }
        val external = branchPath(retired.chapterKey, "External", "md")
        seed(external, "外部建的稿子")
        store.scan(HistorySource.External)
        assertNotNull(store.branchByPath(external))
        assertEquals(retired.path, store.restore(trashed.key, trashed.name))
        assertEquals(MAX_BRANCHES_PER_BOOK + 2, store.activeBranches().size)
        assertEquals(MAX_BRANCHES_PER_CHAPTER + 2, store.activeBranches(retired.chapterKey).size)
    }

    @Test
    fun `hook refuses chapter and passage locks before moving a file or directory across the boundary`() {
        val history = attachHistory()
        val one = seed("one.md", "整章定稿")
        val passage = seed("volume/locked.md", "这是一段定稿文字，无论放在哪个目录都不能让锁悄悄消失。")
        history.lockChapter("w", one.name, one.readBytes(), web = false)
        history.lockPassage("w", "volume/locked.md", passage.readBytes(), 0..0, web = false)
        val key = runBlocking { history.keyOf("w", one.name) }!!
        val target = branchPath(key, "Moved", "md")
        val refused = assertThrows(BookLockedException::class.java) { fs.move(files, one.name, target) }
        assertEquals(BookLockedException.Reason.MOVE_OUT, refused.reason)
        assertEquals(one.name, refused.path)
        val directory = target.substringBeforeLast('/')
        val refusedDirectory = assertThrows(BookLockedException::class.java) {
            BookHistory.withLockContext(BookLockContext(moveOut = true)) { fs.move(files, "volume", directory) }
        }
        assertEquals(BookLockedException.Reason.MOVE_OUT, refusedDirectory.reason)
        assertEquals("volume/locked.md", refusedDirectory.path)
        assertTrue(one.isFile)
        assertTrue(passage.isFile)
        assertFalse(File(files, directory).exists())
    }

    @Test
    fun `moving a directory across the boundary trashes each old key and claims legal new branch paths`() {
        val anchor = seed("anchor.md", "原章")
        val a = seed("volume/a.txt", "第一份")
        seed("volume/b.md", "第二份")
        store.scan(HistorySource.External)
        val chapterKey = store.keyOf(anchor.name)!!
        val aKey = store.keyOf("volume/a.txt")
        val bKey = store.keyOf("volume/b.md")
        assertTrue(objectFile(BookHistoryStore.sha256(a.readBytes())).delete())
        a.writeText("未扫描的最新内容")
        val folder = ".book/branches/$chapterKey"
        fs.move(files, "volume", folder)
        store.moved(File(files, "volume"), File(files, folder), HistorySource.Manual)

        val trash = store.trashed().associateBy { it.path }
        assertEquals(aKey, trash.getValue("volume/a.txt").key)
        assertEquals(bKey, trash.getValue("volume/b.md").key)
        assertEquals("未扫描的最新内容", trashFile(trash.getValue("volume/a.txt")).readText())
        assertEquals("第二份", trashFile(trash.getValue("volume/b.md")).readText())
        assertNull(store.keyOf("volume/a.txt"))
        for ((name, oldKey) in listOf("a.txt" to aKey, "b.md" to bKey)) {
            val path = "$folder/$name"
            val record = store.branchByPath(path)!!
            assertNull(record.baseSha)
            assertNotEquals(oldKey, record.fileKey)
            assertEquals(record.fileKey, store.keyOf(path))
            assertTrue(store.entries(path).none { it is HistoryEntry.Renamed })
            assertNull(store.locksOf(path))
        }
    }

    @Test
    fun `moving a branch to the manuscript leaves its identity and base in the trash`() {
        val chapter = seed("main.md", "正文")
        val branch = createBranch(chapter, "Draft")
        val history = attachHistory()
        fs.move(files, branch.path, "new-chapter.md")
        val trash = runBlocking { history.trashed("w") }.single()
        val record = runBlocking { history.branchById("w", branch.id) }!!
        assertEquals(trash.name, record.trashed)
        assertEquals(branch.fileKey, trash.key)
        assertEquals(branch.baseSha, record.baseSha)
        assertNotEquals(branch.fileKey, runBlocking { history.keyOf("w", "new-chapter.md") })
        assertFalse(File(files, branch.path).parentFile!!.exists())
        assertTrue(runBlocking { history.entries("w", "new-chapter.md") }.none { it is HistoryEntry.Renamed })
    }

    @Test
    fun `external crossing is a deletion and creation and never moves the old lock onto the target`() {
        val anchor = seed("anchor.md", "新分支所属正文")
        val locked = seed("volume/locked.md", "整章定稿")
        val unlocked = seed("volume/unlocked.md", "可挪动的稿子")
        store.lockChapter(locked, locked.readBytes(), web = false)
        store.scan(HistorySource.External)
        val originalKeys = listOf("volume/locked.md", "volume/unlocked.md").associateWith { store.keyOf(it) }
        assertTrue(objectFile(BookHistoryStore.sha256(unlocked.readBytes())).delete())
        val chapterKey = store.keyOf(anchor.name)!!
        val target = File(files, ".book/branches/$chapterKey").apply { parentFile!!.mkdirs() }
        assertTrue(locked.parentFile!!.renameTo(target))
        store.scan(HistorySource.External)

        val trashed = store.trashed().associateBy { it.path }
        for ((original, key) in originalKeys) {
            val path = "${target.relativeTo(files).invariantSeparatorsPath}/${File(original).name}"
            assertEquals(key, trashed.getValue(original).key)
            assertEquals(File(files, path).readText(), trashFile(trashed.getValue(original)).readText())
            assertNull(store.keyOf(original))
            assertNotEquals(key, store.keyOf(path))
            assertNull(store.locksOf(path))
            assertNull(store.branchByPath(path)!!.baseSha)
            assertTrue(store.entries(path).none { it is HistoryEntry.Renamed })
        }
        val old = trashed.getValue("volume/locked.md")
        assertEquals(old.name, store.trashedSlot(old.key))
        assertEquals(old.path, store.restore(old.key, old.name))
        assertNotNull(store.locksOf(old.path)?.chapter)
    }

    @Test
    fun `hook and external renames preserve branch identity and external deletion marks it trashed`() {
        val chapter = seed("main.md", "正文")
        val branch = createBranch(chapter, "Draft")
        val history = attachHistory()
        val renamed = runBlocking { history.validateBranchRename("w", branch.id, "Renamed") }.second
        fs.move(files, branch.path, renamed)
        val external = branchPath(branch.chapterKey, "External rename", "md")
        assertTrue(File(files, renamed).renameTo(File(files, external)))
        runBlocking { history.scan("w") }
        val record = runBlocking { history.branchByPath("w", external) }!!
        assertEquals(branch.id, record.id)
        assertEquals(branch.baseSha, record.baseSha)
        assertEquals(branch.fileKey, record.fileKey)
        assertEquals("External rename", record.name)
        assertTrue(File(files, external).delete())
        runBlocking { history.scan("w") }
        val trash = runBlocking { history.trashed("w") }.single()
        assertEquals(trash.name, runBlocking { history.branchById("w", branch.id) }?.trashed)
        assertFalse(File(files, external).parentFile!!.exists())
    }

    @Test
    fun `restoring avoids both existing case variant files and active branch names`() {
        val chapter = seed("main.md", "正文")
        val old = createBranch(chapter, "Draft")
        store.delete(File(files, old.path), HistorySource.Manual)
        val trashed = store.trashed().single()
        val raw = seed(branchPath(old.chapterKey, "dRaFt", "md"), "未纳管")
        val active = createBranch(chapter, "DRAFT (1)")
        val restoredPath = branchPath(old.chapterKey, "Draft (2)", "md")
        assertEquals(restoredPath, store.restore(trashed.key, trashed.name))
        assertEquals(old.copy(path = restoredPath, name = "Draft (2)"), store.branchById(old.id))
        assertEquals(old.fileKey, store.keyOf(restoredPath))
        assertEquals("未纳管", raw.readText())
        assertEquals(active, store.branchByPath(active.path))
    }

    @Test
    fun `a base can be forced at 64 MB without clearing the history pause`() {
        val chapter = seed("main.md", "正文")
        free = 64L * 1024 * 1024 - 1
        store.scan(HistorySource.External)
        assertTrue(store.paused)
        assertThrows(IOException::class.java) { reserve(chapter, "Too little space") }
        assertTrue(persistedVersions().isEmpty())
        assertTrue(store.branches().isEmpty())

        free++
        val reservation = reserve(chapter, "Enough space")
        assertEquals("正文", store.read(reservation.baseSha!!)?.decodeToString())
        assertEquals(reservation.baseSha, store.entries(chapter.name).filterIsInstance<HistoryEntry.Version>().single().sha)
        assertTrue(store.paused)
    }

    @Test
    fun `cleanup and clear keep the branch base and deletion refuses until the trash slot is removed`() {
        val chapter = seed("main.md", "分叉时的正文")
        val branch = createBranch(chapter, "Draft")
        val base = store.entries(chapter.name).filterIsInstance<HistoryEntry.Version>().single()
        repeat(25) { index ->
            now += 1_000
            seed(chapter.name, "编辑后的版本 $index")
            store.checkpoint(chapter, null, HistorySource.Manual)
        }
        now += 40L * 24 * 60 * 60 * 1_000
        objectFile(base.sha).setLastModified(now - 2 * 60 * 60 * 1_000)
        assertFalse(base in BookHistoryStore.thin(store.entries(chapter.name).filterIsInstance<HistoryEntry.Version>(), now))
        store.cleanup(Long.MAX_VALUE)
        assertTrue(base in store.entries(chapter.name))
        store.cleanup(0)
        assertTrue(base in store.entries(chapter.name))
        store.clear()
        assertEquals(listOf(base), store.entries(chapter.name))
        assertEquals(listOf(branch), store.branches())
        assertEquals(LockRefusedException.Reason.BRANCH_IN_USE, assertThrows(LockRefusedException::class.java) {
            store.deleteVersion(chapter.name, base)
        }.reason)

        store.delete(File(files, branch.path), HistorySource.Manual)
        val trash = store.trashed().single()
        assertEquals(trash.name, store.branchById(branch.id)?.trashed)
        store.clear()
        store.cleanup(0)
        assertEquals(setOf(base.sha), store.branchShas())
        assertNotNull(store.read(base.sha))
        assertEquals(LockRefusedException.Reason.BRANCH_IN_USE, assertThrows(LockRefusedException::class.java) {
            store.deleteVersion(chapter.name, base)
        }.reason)

        store.deleteTrashed(trash.key, trash.name)
        assertNull(store.branchById(branch.id))
        assertTrue(store.branchShas().isEmpty())
        assertTrue(store.trashed().isEmpty())
        store.deleteVersion(chapter.name, base)
        assertNull(store.read(base.sha))
    }

    @Test
    fun `garbage collection protects a base referenced only by the branch table until trash is emptied`() {
        val chapter = seed("main.md", "分叉时的正文")
        val branch = createBranch(chapter, "Draft")
        val base = branch.baseSha!!
        seed(chapter.name, "正文改了")
        store.scan(HistorySource.External)
        store.delete(File(files, branch.path), HistorySource.Manual)
        val active = createBranch(chapter, "Still active")
        assertTrue(File(dir, "files/${branch.chapterKey}.jsonl").delete())
        now += 20_000_000
        objectFile(base).setLastModified(now - 2 * 60 * 60 * 1_000L)

        store.clear()
        assertNotNull(store.read(base))
        store.emptyTrash()
        assertNull(store.branchById(branch.id))
        assertFalse(base in store.branchShas())
        assertEquals(listOf(active), store.activeBranches())
        store.clear()
        assertNull(store.read(base))
    }

    @Test
    fun `both lock entry points refuse parallel drafts before pinning them`() {
        val chapter = seed("main.md", "正文")
        val branch = createBranch(chapter, "Draft")
        val draft = File(files, branch.path)
        val before = persistedVersions()
        val chapterLock = assertThrows(LockRefusedException::class.java) { store.lockChapter(draft, draft.readBytes(), web = false) }
        val passageLock = assertThrows(LockRefusedException::class.java) { store.lockPassage(draft, draft.readBytes(), 0..0, web = false) }
        assertEquals(LockRefusedException.Reason.BRANCH_NOT_LOCKABLE, chapterLock.reason)
        assertEquals(LockRefusedException.Reason.BRANCH_NOT_LOCKABLE, passageLock.reason)
        assertEquals(before, persistedVersions())
        assertTrue(store.locks().isEmpty())
    }

    @Test
    fun `AI creation edits and command scans skip review while retaining history and trash`() = runBlocking {
        val history = attachHistory()
        val chapter = seed("main.md", "正文")
        history.scan("w")
        val key = history.keyOf("w", chapter.name)!!
        val path = branchPath(key, "AI draft", "md")
        fs.mkdir(files, path.substringBeforeLast('/'))
        withContext(BookHistory.sourceElement(ai)) {
            fs.createFile(files, path, "工具创建")
        }
        withContext(BookHistory.sourceElement(ai.copy(messageId = "rewrite"))) {
            fs.writeText(files, path, "工具改过")
        }
        assertNull(history.read("w", BookHistoryStore.sha256("工具改过".toByteArray())))
        assertNotNull(history.branchByPath("w", path))
        val commandFile = branchPath(key, "Command draft", "md")
        withContext(BookHistory.sourceElement(ai)) {
            history.watching("w") { seed(path, "命令改过这份稿子") }
            history.watching("w") {
                withContext(BookHistory.sourceElement(ai.copy(messageId = "overlapping"))) {
                    history.watching("w") { seed(commandFile, "命令建的") }
                }
            }
        }
        assertNotNull(history.branchByPath("w", commandFile))
        val kept = history.entries("w", path).filterIsInstance<HistoryEntry.Version>()
        assertEquals(listOf("工具创建", "工具改过"), kept.map { history.read("w", it.sha) })
        fs.delete(files, path)
        val trashed = history.trashed("w").single()
        assertEquals("命令改过这份稿子", trashFile(trashed).readText())
        assertTrue(openStore().turns().isEmpty())
    }

    @Test
    fun `explicit creation bypasses the created hook and publishes branch changes`() = runBlocking {
        val history = attachHistory()
        val chapter = seed("main.md", "正文")
        val update = async(start = CoroutineStart.UNDISPATCHED) { history.branchChanges.first() }
        val reserved = history.pinAndReserveBranch("w", chapter.name, chapter.readBytes(), "Draft", emptySet())
        assertEquals("w", update.await())
        fs.mkdir(files, reserved.path.substringBeforeLast('/'))
        withContext(BookHistory.sourceElement(ai) + BookHistory.branchCreatingElement()) {
            fs.createFile(files, reserved.path, "正文")
        }
        assertNull(history.keyOf("w", reserved.path))
        assertEquals(listOf(reserved), history.branches("w"))
        val committed = history.commitBranch("w", reserved.id, chapter.readBytes())
        assertEquals(listOf(committed), history.branchFlow("w").first())
        history.markReplacesApplied("w", committed.id, setOf("one", "two"))
        history.markReplacesApplied("w", committed.id, setOf("two", "three"))
        assertEquals(setOf("one", "two", "three"), history.branchById("w", committed.id)?.appliedReplaces)
    }

    @Test
    fun `external claiming requires a single legal file name under a known manuscript key`() {
        val chapter = seed("main.md", "正文")
        val branch = createBranch(chapter, "Explicit")
        val valid = branchPath(branch.chapterKey, "External", "TXT")
        seed(valid, "可纳管")
        val folder = branch.path.substringBeforeLast('/')
        val rejected = listOf(
            "$folder/.hidden.md", "$folder/deep/draft.md", "$folder/a?.md", "$folder/a.json",
            branchPath(BookHistoryStore.newKey(), "Unknown", "md"),
            branchPath(branch.fileKey!!, "Under branch key", "md"),
        )
        rejected.forEach { seed(it, "不能纳管") }
        store.scan(HistorySource.External)
        assertEquals(setOf(branch.path, valid), store.activeBranches().map { it.path }.toSet())
        val external = store.branchByPath(valid)!!
        assertNull(external.baseSha)
        assertEquals(branch.chapterKey, external.chapterKey)
        assertEquals("External", external.name)
        assertEquals(external.fileKey, store.keyOf(valid))
    }

    @Test
    fun `rebuilding the index preserves the keys of unedited branches and their chapters`() {
        val chapter = seed("main.md", "正文")
        val branch = createBranch(chapter, "Unedited")
        assertTrue(store.entries(branch.path).isEmpty())
        store.clear()
        File(dir, "index.json").writeText("{broken")
        val reopened = openStore()
        assertEquals(branch.fileKey, reopened.keyOf(branch.path))
        assertEquals(branch.chapterKey, reopened.keyOf(chapter.name))
        reopened.scan(HistorySource.External)
        assertEquals(branch.fileKey, reopened.keyOf(branch.path))
        assertEquals(branch, reopened.branchByPath(branch.path))
    }

    @Test
    fun `keep for review can assign a key before the first scan`() {
        val chapter = seed("main.md", "正文")
        assertNull(store.keyOf(chapter.name))
        val sha = store.keepForReview(chapter.name, chapter.readBytes())!!
        val key = store.keyOf(chapter.name)
        assertNotNull(key)
        assertEquals(key, openStore().keyOf(chapter.name))
        assertEquals(sha, store.entries(chapter.name).filterIsInstance<HistoryEntry.Version>().single().sha)
        assertEquals("正文", store.read(sha)?.decodeToString())
    }

    @Test
    fun `full scan removes a branch only when its file and history index entry are gone`() {
        val chapter = seed("main.md", "正文")
        val missing = createBranch(chapter, "Missing")
        val present = createBranch(chapter, "Present")
        assertTrue(File(files, missing.path).delete())
        assertTrue(File(dir, "index.json").delete())
        val reopened = openStore()
        reopened.scan(HistorySource.External, only = chapter)
        assertEquals(missing, reopened.branchById(missing.id))
        reopened.scan(HistorySource.External)
        assertNull(reopened.branchById(missing.id))
        assertEquals(listOf(present), reopened.activeBranches())
        assertTrue(reopened.trashed().isEmpty())
    }

    @Test
    fun `broken tables stop all history cleanup and keep zombie records untouched`() {
        val chapter = seed("main.md", "分叉点")
        val branch = createBranch(chapter, "Draft")
        val version = store.entries(chapter.name).filterIsInstance<HistoryEntry.Version>().single()
        assertTrue(File(files, branch.path).delete())
        assertTrue(File(dir, "index.json").delete())
        val primary = File(dir, "branches.json")
        val good = primary.readText()
        primary.writeText("{broken")
        val backup = File(dir, "branches.json.bak").apply { writeText("{bad backup") }
        val orphanSha = BookHistoryStore.sha256("没有引用".toByteArray())
        val orphan = objectFile(orphanSha)
        BookHistoryStore.fastGzip(orphan.outputStream()).use { it.write("没有引用".toByteArray()) }
        now += 10_000_000
        orphan.setLastModified(now - 10_000_000)
        val reopened = openStore()
        reopened.cleanup(0)
        assertTrue(reopened.branchesBroken)
        assertThrows(BranchTableBrokenException::class.java) { reopened.deleteVersion(chapter.name, version) }
        assertThrows(BranchTableBrokenException::class.java) { reopened.clear() }
        BookHistoryStore::class.java.getDeclaredMethod("collectGarbage").apply { isAccessible = true }.invoke(reopened)
        assertTrue(orphan.exists())
        assertNotNull(reopened.read(version.sha))
        reopened.scan(HistorySource.External)
        assertEquals("{broken", primary.readText())
        assertEquals("{bad backup", backup.readText())
        primary.writeText(good)
        reopened.reloadBranches()
        assertEquals(branch, reopened.branchById(branch.id))
    }

    @Test
    fun `a branch table failure in file hooks does not signal a lock failure or block the file operation`() = runBlocking {
        val chapter = seed("main.md", "正文")
        val branch = createBranch(chapter, "Draft")
        val history = attachHistory()
        val temp = File(dir, ".branches.json.tmp")
        assertTrue(temp.mkdir())
        fs.delete(files, branch.path)
        assertFalse(history.lockFailed)
        assertFalse(File(files, branch.path).exists())
        val trashed = history.trashed("w").single()
        assertTrue(temp.delete())

        val primary = File(dir, "branches.json").apply { writeText("{broken") }
        val backup = File(dir, "branches.json.bak").apply { writeText("{broken") }
        history.reloadBranches("w")
        assertTrue(history.branchesBroken("w"))
        assertEquals(branch.path, history.restoreTrashed("w", trashed.key, trashed.name))
        fs.writeText(files, chapter.name, "正文照常保存")
        fs.move(files, branch.path, branchPath(branch.chapterKey, "Rename", "md"))
        now += 1_000
        fs.delete(files, branchPath(branch.chapterKey, "Rename", "md"))
        val after = history.trashed("w").single()
        history.deleteTrashed("w", after.key, after.name)
        history.emptyTrash("w")
        assertFalse(history.lockFailed)
        assertEquals("正文照常保存", chapter.readText())
        assertEquals("{broken", primary.readText())
        assertEquals("{broken", backup.readText())
    }

    @Test
    fun `a damaged primary uses the backup and the next write keeps that good backup`() {
        val chapter = seed("main.md", "正文")
        val branch = createBranch(chapter, "Draft")
        store.markReplacesApplied(branch.id, setOf("one"))
        val primary = File(dir, "branches.json")
        primary.writeText("{broken")
        store.reloadBranches()
        assertFalse(store.branchesBroken)
        assertEquals(branch, store.branchById(branch.id))
        store.markReplacesApplied(branch.id, setOf("two"))
        primary.writeText("{broken again")
        val reopened = openStore()
        assertEquals(branch, reopened.branchById(branch.id))
        assertFalse(reopened.branchesBroken)
    }
}
