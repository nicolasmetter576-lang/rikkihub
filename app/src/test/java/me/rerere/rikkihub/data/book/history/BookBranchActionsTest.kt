package me.rerere.rikkihub.data.book.history

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.book.BookReplaceQuery
import me.rerere.rikkihub.data.book.BookReplaceTarget
import me.rerere.rikkihub.data.book.BookReplacer
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.book.BookUndoEntry
import me.rerere.rikkihub.data.book.BookUndoFile
import me.rerere.rikkihub.data.book.ReplacePair
import me.rerere.rikkihub.data.book.bookWordCount
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceChanges
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy

class BookBranchActionsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val ws = "w"
    private val chapter = "第1章.md"
    private val opening = "雨下了一整夜，镇上的石板路泛着冷光。"
    private val middle = "张三推开院门，院子里积着一洼洼的水。"
    private val ending = "远处传来几声狗叫，又很快安静下来。"
    private val original = listOf(opening, middle, ending).joinToString("\n\n")
    private var now = 1_000_000L
    private var freeSpace = Long.MAX_VALUE
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var root: File
    private lateinit var undoDir: File
    private lateinit var store: BookStore
    private lateinit var history: BookHistory
    private lateinit var replacer: BookReplacer
    private lateinit var actions: BookBranchActions

    @Before
    fun setUp() {
        val base = tmp.root
        root = File(base, "$ws/files").apply { mkdirs() }
        undoDir = File(base, "undo")
        val row = WorkspaceEntity(
            id = ws, name = "长夜", root = ws, shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1, updatedAt = 1, bookMode = true,
        )
        val dao = Proxy.newProxyInstance(WorkspaceDAO::class.java.classLoader, arrayOf(WorkspaceDAO::class.java)) { _, method, args ->
            when (method.name) {
                "getById" -> row.takeIf { args[0] == ws }
                else -> error("unexpected ${method.name}")
            }
        } as WorkspaceDAO
        val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(base, "settings.preferences_pb") })
        val settings = SettingsStore.forTesting(dataStore, MutationRuntime(File(base, "mutation"), File(base, "restore.marker")), scope)
        val manager = WorkspaceManager(base)
        val repository = WorkspaceRepository(
            dao = dao,
            manager = LocalWorkspaceBackend(manager, RootfsInstaller(manager), File("/nonexistent-native"), null),
            settingsStore = settings,
            runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
        )
        store = BookStore(repository, File(base, "cache"))
        history = BookHistory(scope, freeSpace = { freeSpace }) { now }
        history.setBooks(mapOf(ws to root))
        WorkspaceChanges.observers = listOf(history::onChange)
        replacer = BookReplacer(store, undoDir, history)
        actions = BookBranchActions(store, history, replacer)
    }

    @After
    fun tearDown() {
        WorkspaceChanges.observers = emptyList()
        scope.cancel()
    }

    private fun seed(path: String, text: String) = File(root, path).apply { writeText(text) }

    private suspend fun edit(path: String, text: String) = store.write(ws, path, text, store.read(ws, path).revision)

    private suspend fun fork(text: String = original): BranchSummaryDto {
        seed(chapter, text)
        return actions.createFromCurrent(ws, chapter, "另一稿")
    }

    private fun BranchMergeDto.request(choices: Map<Int, BranchMergeChoice> = emptyMap()) =
        BranchMergeRequest(chapterRevision, branchRevision, baseSha, choices)

    private suspend fun replace(
        find: String,
        replacement: String,
        time: Long,
        paths: List<String> = listOf(chapter),
        starts: Set<Int>? = null,
        ignoreCase: Boolean = false,
    ): BookUndoEntry {
        val query = BookReplaceQuery(listOf(ReplacePair(find, replacement)), ignoreCase, paths)
        val targets = replacer.preview(ws, query).files.map { BookReplaceTarget(it.path, it.revision, starts) }
        val id = checkNotNull(replacer.apply(ws, query, targets).undoId)
        val entry = replacer.history(ws).single { it.id == id }.copy(id = "replace-$time", time = time)
        val dir = File(undoDir, "$ws/$id")
        assertTrue(dir.renameTo(File(undoDir, "$ws/${entry.id}")))
        undoMeta(entry.id).writeText(JsonInstant.encodeToString(entry))
        return entry
    }

    private fun undoMeta(id: String) = File(undoDir, "$ws/$id/undo.json").apply { parentFile!!.mkdirs() }

    private suspend fun assertReplaceConflict(block: suspend () -> Unit) {
        assertTrue(runCatching { block() }.exceptionOrNull() is WorkspaceFileRevisionConflictException)
    }

    @Test
    fun `current and historical branches follow the chapter key and support rename and trash`() = runBlocking {
        seed(chapter, "\uFEFF# 长夜\r\n\r\n$middle")
        store.edit(ws) { book ->
            book.manifest.updateChapter(book.entryByPath(chapter)!!.id) { it.copy(title = "长夜") }
        }
        val current = actions.createFromCurrent(ws, chapter, "另一稿")
        assertEquals("长夜", current.chapterTitle)
        assertEquals(now, current.baseAt)
        assertEquals(now, current.createdAt)
        assertEquals(File(root, current.path).lastModified(), current.modifiedAt)
        assertEquals(bookWordCount("# 长夜\n\n$middle"), current.words)
        assertEquals(emptySet<String>(), history.branchById(ws, current.id)!!.baseUndoIds)
        assertNull(current.forkedFromHistoryAt)
        assertFalse(current.baseMissing)
        val version = history.entries(ws, chapter).filterIsInstance<HistoryEntry.Version>().single()

        now += 100
        edit(chapter, "# 长夜\n\n$ending")
        val old = actions.createFromVersion(ws, chapter, version.sha, "旧稿.MD")
        assertEquals("旧稿", old.name)
        assertEquals(version.at, old.forkedFromHistoryAt)
        assertEquals(version.at, old.baseAt)
        assertEquals(now, old.createdAt)
        assertNull(history.branchById(ws, old.id)!!.baseUndoIds)
        assertEquals("# 长夜\n\n$middle", File(root, old.path).readText())

        val renamed = actions.rename(ws, old.id, "历史稿")
        assertEquals(old.id, renamed.id)
        assertEquals(old.chapterKey, renamed.chapterKey)
        assertEquals("历史稿", renamed.name)
        assertFalse(File(root, old.path).exists())
        assertTrue(File(root, renamed.path).isFile)
        val moved = "第2章.md"
        store.moveFile(ws, chapter, moved)
        assertEquals(setOf(current.id, old.id), actions.list(ws, moved).branches.map { it.id }.toSet())
        assertTrue(actions.list(ws, chapter).branches.isEmpty())
        assertEquals(moved, actions.list(ws).branches.first().chapterPath)

        actions.delete(ws, current.id)
        assertEquals(listOf(old.id), actions.list(ws).branches.map { it.id })
        assertNotNull(history.branchById(ws, current.id)!!.trashed)
        actions.delete(ws, old.id)
        assertFalse(File(root, renamed.path).parentFile!!.exists())
    }

    @Test
    fun `orphan promotion avoids occupied names and retains its source`() = runBlocking {
        val branch = fork()
        val next = original.replace("张三", "李四")
        edit(branch.path, next)
        store.deleteFile(ws, chapter)
        val list = actions.list(ws)
        assertTrue(list.branches.isEmpty())
        assertEquals(chapter, list.orphaned.single().chapterPath)
        assertTrue(list.orphaned.single().orphaned)
        seed("另一稿.md", "已有")
        seed("另一稿 (1).md", "也已有")
        val target = actions.promoteOrphan(ws, branch.id)
        assertEquals("另一稿 (2).md", target)
        assertEquals("已有", File(root, "另一稿.md").readText())
        assertEquals(next, File(root, target).readText())
        assertEquals(next, File(root, branch.path).readText())
        assertTrue(target in store.open(ws).unlisted)
        assertEquals("另存.md", actions.promoteOrphan(ws, branch.id, "另存.MD"))
    }

    @Test
    fun `a broken branch table is reported and a missing fork base still allows replacing the chapter`() = runBlocking {
        val branch = fork()
        val record = history.branchById(ws, branch.id)!!
        val dir = File(root.parentFile, "history")
        assertTrue(File(dir, "objects/${record.baseSha}.gz").delete())
        assertTrue(actions.list(ws).branches.single().baseMissing)
        edit(branch.path, "$original\n\n平行稿结尾。")
        val preview = actions.previewReplace(ws, branch.id)
        assertTrue(preview.baseMissing)
        assertNull(preview.chapterChangesSinceFork)
        val merge = actions.loadMerge(ws, branch.id)
        assertTrue(merge.wholeOnly)
        assertTrue(merge.baseMissing)
        assertEquals(BranchWriteOutcome.MISSING, actions.applyMerge(ws, branch.id, merge.request()).outcome)
        assertEquals(BranchWriteOutcome.OK, actions.replaceMain(ws, branch.id, preview.chapterRevision, preview.branchRevision).outcome)

        File(dir, "branches.json").writeText("{ broken")
        File(dir, "branches.json.bak").writeText("{ broken")
        history.reloadBranches(ws)
        assertEquals(BranchListDto(emptyList(), emptyList(), broken = true), actions.list(ws))
    }

    @Test
    fun `replace and merge reject stale revisions of either draft and merge rejects a stale base`() = runBlocking {
        val branch = fork()
        edit(branch.path, original.replace(ending, "远处的狗叫声慢慢停了。"))
        val preview = actions.previewReplace(ws, branch.id)
        val merge = actions.loadMerge(ws, branch.id)
        assertEquals(0, preview.chapterChangesSinceFork)
        assertEquals(chapter, preview.chapterPath)
        val editedMain = original.replace(opening, "天刚亮，屋檐还滴着雨水。")
        edit(chapter, editedMain)
        assertEquals(BranchWriteOutcome.CONFLICT, actions.replaceMain(ws, branch.id, preview.chapterRevision, preview.branchRevision).outcome)
        assertEquals(BranchWriteOutcome.CONFLICT, actions.applyMerge(ws, branch.id, merge.request()).outcome)

        val refreshed = actions.previewReplace(ws, branch.id)
        val refreshedMerge = actions.loadMerge(ws, branch.id)
        assertEquals(1, refreshed.chapterChangesSinceFork)
        assertEquals(BranchWriteOutcome.CONFLICT, actions.applyMerge(ws, branch.id, refreshedMerge.request().copy(baseSha = null)).outcome)
        edit(branch.path, original.replace(ending, "远处隐约传来了钟声。"))
        assertEquals(BranchWriteOutcome.CONFLICT, actions.replaceMain(ws, branch.id, refreshed.chapterRevision, refreshed.branchRevision).outcome)
        assertEquals(BranchWriteOutcome.CONFLICT, actions.applyMerge(ws, branch.id, refreshedMerge.request()).outcome)
        assertEquals(editedMain, store.read(ws, chapter).content)

        val latest = actions.loadMerge(ws, branch.id)
        assertEquals(BranchWriteOutcome.FAILED, actions.applyMerge(ws, branch.id, latest.request(mapOf(99 to BranchMergeChoice.THEIRS))).outcome)
        freeSpace = 0
        assertEquals(BranchWriteOutcome.FAILED, actions.replaceMain(ws, branch.id, latest.chapterRevision, latest.branchRevision).outcome)
        assertEquals(BranchWriteOutcome.FAILED, actions.applyMerge(ws, branch.id, latest.request()).outcome)
        assertEquals(editedMain, store.read(ws, chapter).content)
    }

    @Test
    fun `a chapter lock allows branching but refuses replacing merging and undoing`() = runBlocking {
        seed(chapter, original)
        history.lockChapter(ws, chapter, File(root, chapter).readBytes(), web = false)
        val branch = actions.createFromCurrent(ws, chapter, "锁定章节的另一稿")
        edit(branch.path, original.replace("张三", "李四"))
        val preview = actions.previewReplace(ws, branch.id)
        val merge = actions.loadMerge(ws, branch.id)
        assertTrue(preview.chapterLocked)
        assertTrue(merge.chapterLocked)
        assertEquals(BranchWriteOutcome.LOCKED, actions.replaceMain(ws, branch.id, preview.chapterRevision, preview.branchRevision).outcome)
        assertEquals(BranchWriteOutcome.LOCKED, actions.applyMerge(ws, branch.id, merge.request()).outcome)
        assertEquals(BranchWriteOutcome.LOCKED, actions.undoMainWrite(ws, branch.id, merge.baseSha!!, merge.chapterRevision).outcome)
        assertEquals(original, store.read(ws, chapter).content)
    }

    @Test
    fun `locked branch-only change defaults to ours and the lock follows an explicit adoption`() = runBlocking {
        val branch = fork()
        val lockedText = middle.replace("张三", "李四")
        edit(branch.path, original.replace(middle, lockedText))
        history.lockPassage(ws, chapter, File(root, chapter).readBytes(), 2..2, web = false)
        assertEquals(1, actions.previewReplace(ws, branch.id).passageLockCount)
        val merge = actions.loadMerge(ws, branch.id)
        val block = merge.blocks.single()
        assertEquals(BranchBlockKind.ONLY_THEIRS, block.kind)
        assertTrue(block.locked)
        assertEquals(BranchMergeChoice.OURS, block.defaultChoice)
        assertEquals(BranchWriteResult(BranchWriteOutcome.OK), actions.applyMerge(ws, branch.id, merge.request()))
        assertEquals(merge.chapterRevision, store.read(ws, chapter).revision)

        val result = actions.applyMerge(ws, branch.id, merge.request(mapOf(block.index to BranchMergeChoice.THEIRS)))
        assertEquals(BranchWriteOutcome.OK, result.outcome)
        assertEquals(1, result.applied)
        assertEquals(original, history.read(ws, result.beforeSha!!))
        val lock = history.locksOf(ws, chapter)!!.passages.single()
        assertEquals(listOf(lockedText), lock.lines)
        assertNull(lock.dormantSince)
    }

    @Test
    fun `neither deletes the locked conflict and leaves its passage lock dormant`() = runBlocking {
        val branch = fork()
        edit(chapter, original.replace("张三", "李四"))
        edit(branch.path, original.replace("张三", "王五"))
        history.lockPassage(ws, chapter, File(root, chapter).readBytes(), 2..2, web = false)
        val merge = actions.loadMerge(ws, branch.id)
        val block = merge.blocks.single()
        assertEquals(BranchBlockKind.CONFLICT, block.kind)
        assertTrue(block.locked && block.allowNeither)
        assertNull(block.defaultChoice)
        assertNotNull(block.oursSpans)
        assertNotNull(block.theirsSpans)

        val result = actions.applyMerge(ws, branch.id, merge.request(mapOf(block.index to BranchMergeChoice.NEITHER)))
        assertEquals(BranchWriteOutcome.OK, result.outcome)
        assertEquals("$opening\n\n$ending", store.read(ws, chapter).content)
        assertNotNull(history.locksOf(ws, chapter)!!.passages.single().dormantSince)
        assertEquals(0, actions.previewReplace(ws, branch.id).passageLockCount)
    }

    @Test
    fun `undo resolves the renamed chapter through a trashed branch and restores one BOM with CRLF`() = runBlocking {
        val before = "\uFEFF" + original.replace("\n", "\r\n")
        val branch = fork(before)
        edit(branch.path, original.replace("张三", "周九"))
        val preview = actions.previewReplace(ws, branch.id)
        val replaced = actions.replaceMain(ws, branch.id, preview.chapterRevision, preview.branchRevision)
        assertEquals(BranchWriteOutcome.OK, replaced.outcome)
        assertEquals(1, replaced.applied)
        assertEquals(before, history.read(ws, replaced.beforeSha!!))
        assertEquals(HistorySource.Restore, history.currentWriter(ws, chapter))

        val renamed = "第2章.md"
        store.moveFile(ws, chapter, renamed)
        actions.delete(ws, branch.id)
        assertNotNull(history.branchById(ws, branch.id)!!.trashed)
        assertEquals(BranchWriteOutcome.MISSING, actions.undoMainWrite(ws, "unknown", replaced.beforeSha, replaced.writtenRevision!!).outcome)
        val undone = actions.undoMainWrite(ws, branch.id, replaced.beforeSha, replaced.writtenRevision)
        assertEquals(BranchWriteOutcome.OK, undone.outcome)
        assertEquals(before, File(root, renamed).readText())
        assertFalse(File(root, chapter).exists())
        assertEquals(BranchWriteOutcome.CONFLICT, actions.undoMainWrite(ws, branch.id, replaced.beforeSha, replaced.writtenRevision).outcome)
    }

    @Test
    fun `undo metadata records stable chapter keys and partial selections and drops restored files`() = runBlocking {
        val second = "第2章.md"
        val branch = fork("Zhang met zhang.")
        seed(second, "zhang waited.")
        assertNull(history.keyOf(ws, second))
        val entry = replace("zhang", "Li", now + 1, listOf(chapter, second), setOf(0), ignoreCase = true)
        assertEquals(listOf(ReplacePair("zhang", "Li")), entry.pairs)
        assertTrue(entry.ignoreCase)
        assertEquals(branch.chapterKey, entry.files[0].key)
        assertTrue(entry.files[0].partial)
        assertNotNull(entry.files[1].key)
        assertEquals(history.keyOf(ws, second), entry.files[1].key)
        assertFalse(entry.files[1].partial)
        assertTrue(actions.loadMerge(ws, branch.id).pendingReplaces.single().partial)
        edit(second, "A newer edit.")
        assertEquals(listOf(chapter), replacer.undo(ws, entry.id).restored)
        assertEquals(listOf(entry.files[1]), replacer.history(ws).single().files)
        assertTrue(actions.loadMerge(ws, branch.id).pendingReplaces.isEmpty())
    }

    @Test
    fun `current forks ignore existing undo ids despite wall clock jumps and match renamed chapters by key`() = runBlocking {
        seed(chapter, "张三")
        val previous = replace("张三", "李四", now + 10_000)
        val branch = actions.createFromCurrent(ws, chapter, "另一稿")
        assertEquals(setOf(previous.id), history.branchById(ws, branch.id)!!.baseUndoIds)
        store.moveFile(ws, chapter, "第2章.md")
        val after = replace("李四", "王五", now - 10_000, listOf("第2章.md"))
        store.moveFile(ws, "第2章.md", "第3章.md")
        edit(branch.path, "张三和李四")
        val preview = actions.loadMerge(ws, branch.id)
        assertEquals(listOf(after.id), preview.pendingReplaces.map { it.id })
        assertEquals(listOf("李四"), preview.pendingReplaces.single().hits.map { it.match })
    }

    @Test
    fun `history forks fall back to the version time including an entry at that exact time`() = runBlocking {
        val originalFork = fork("张三和李四")
        val version = history.entries(ws, chapter).filterIsInstance<HistoryEntry.Version>().single()
        val old = replace("张三", "赵六", version.at - 1)
        val current = replace("李四", "王五", version.at)
        val branch = actions.createFromVersion(ws, chapter, version.sha, "历史稿")
        assertNull(history.branchById(ws, branch.id)!!.baseUndoIds)
        assertEquals(listOf(current.id), actions.loadMerge(ws, branch.id).pendingReplaces.map { it.id })
        assertEquals(listOf(old.id, current.id), actions.loadMerge(ws, originalFork.id).pendingReplaces.map { it.id })
    }

    @Test
    fun `single-step previews recalculate offsets and reject invalid selections stale drafts and later steps`() = runBlocking {
        val branch = fork("张三与张三")
        val first = replace("张三", "李小四", now + 1, starts = setOf(0))
        val second = replace("李小四", "王五", now + 2)
        val merge = actions.loadMerge(ws, branch.id)
        assertEquals(listOf(first.id, second.id), merge.pendingReplaces.map { it.id })
        assertEquals(listOf(0, 3), merge.pendingReplaces.first().hits.map { it.start })
        assertTrue(merge.pendingReplaces.first().partial)
        assertTrue(merge.pendingReplaces.last().hits.isEmpty())
        assertFalse(merge.canApplyAllReplaces)
        assertReplaceConflict { actions.applyAllPendingReplaces(ws, branch.id, merge.branchRevision) }
        assertReplaceConflict { actions.applyPendingReplace(ws, branch.id, second.id, null, merge.branchRevision) }
        assertReplaceConflict { actions.applyPendingReplace(ws, branch.id, first.id, setOf(-1, 30), merge.branchRevision) }
        val afterFirst = actions.applyPendingReplace(ws, branch.id, first.id, setOf(3), merge.branchRevision)
        assertEquals("张三与李小四", store.read(ws, branch.path).content)
        assertReplaceConflict { actions.applyPendingReplace(ws, branch.id, second.id, setOf(3), merge.branchRevision) }
        assertEquals(second.id, afterFirst.pendingReplaces.single().id)
        assertEquals(listOf(3), afterFirst.pendingReplaces.single().hits.map { it.start })
        val afterSecond = actions.applyPendingReplace(ws, branch.id, second.id, null, afterFirst.branchRevision)
        assertEquals("张三与王五", store.read(ws, branch.path).content)
        assertEquals(HistorySource.Replace, history.currentWriter(ws, branch.path))
        assertTrue(afterSecond.pendingReplaces.isEmpty())
    }

    @Test
    fun `full substitutions can be applied as one chain and opposite substitutions cancel out`() = runBlocking {
        val branch = fork("张三")
        val opposite = actions.createFromCurrent(ws, chapter, "抵消稿")
        val first = replace("张三", "李四", now + 1)
        val second = replace("李四", "王五", now + 2)
        val merge = actions.loadMerge(ws, branch.id)
        assertTrue(merge.canApplyAllReplaces)
        assertEquals(listOf(first.id, second.id), merge.pendingReplaces.map { it.id })
        val after = actions.applyAllPendingReplaces(ws, branch.id, merge.branchRevision)
        assertTrue(after.pendingReplaces.isEmpty())
        assertEquals(setOf(first.id, second.id), history.branchById(ws, branch.id)!!.appliedReplaces)
        assertEquals("王五", store.read(ws, branch.path).content)

        replace("王五", "张三", now + 3)
        val cancelled = actions.loadMerge(ws, opposite.id)
        assertTrue(cancelled.pendingReplaces.isEmpty())
        assertFalse(cancelled.canApplyAllReplaces)
    }

    @Test
    fun `legacy undo metadata is a dismissible text hint and the history limit is exposed`() = runBlocking {
        val branch = fork("张三")
        val oldId = "legacy"
        undoMeta(oldId).writeText(
            """{"id":"$oldId","time":${now + 1},"summary":"旧替换","replaced":1,"files":[{"path":"$chapter","backup":"0.txt","writtenRevision":"old"}]}""",
        )
        val decoded = replacer.history(ws).single()
        assertEquals(listOf(BookUndoFile(chapter, "0.txt", "old")), decoded.files)
        assertTrue(decoded.pairs.isEmpty())
        assertFalse(decoded.ignoreCase)
        val first = replace("张三", "李四", now + 2)
        val second = replace("李四", "王五", now + 3)
        val merge = actions.loadMerge(ws, branch.id)
        assertEquals(listOf(oldId, first.id, second.id), merge.pendingReplaces.map { it.id })
        assertTrue(merge.pendingReplaces.first().pairsMissing)
        assertTrue(merge.pendingReplaces.first().hits.isEmpty())
        assertEquals(listOf("张三"), merge.pendingReplaces[1].hits.map { it.match })
        assertFalse(merge.canApplyAllReplaces)
        assertFalse(merge.replaceHistoryTruncated)
        val after = actions.dismissReplaces(ws, branch.id, setOf(oldId, first.id, second.id))
        assertTrue(after.pendingReplaces.isEmpty())
        assertEquals(merge.branchRevision, after.branchRevision)
        assertEquals("张三", store.read(ws, branch.path).content)

        repeat(7) { index ->
            val entry = BookUndoEntry("extra-$index", now + 4 + index, "其他章节", 1, listOf(BookUndoFile("第2章.md", "0.txt", "old")))
            undoMeta(entry.id).writeText(JsonInstant.encodeToString(entry))
        }
        assertTrue(actions.loadMerge(ws, branch.id).replaceHistoryTruncated)
    }

    @Test
    fun `word highlights skip overlong paragraphs and stop after the first two hundred blocks`() = runBlocking {
        val lines = List(205) { index -> "第$index 段描述了一场晨雨。" }
        val longLine = "甲".repeat(2_001)
        val branch = fork((listOf(longLine) + lines).joinToString("\n\n"))
        edit(branch.path, (listOf(longLine.dropLast(1) + "乙") + lines.map { it.replace("晨雨", "暮雨") }).joinToString("\n\n"))
        val merge = actions.loadMerge(ws, branch.id)
        assertEquals(206, merge.blocks.size)
        assertNull(merge.blocks.first().spans)
        assertTrue(merge.blocks.subList(1, 200).all { it.spans != null })
        assertTrue(merge.blocks.drop(200).all { it.spans == null })
    }

    @Test
    fun `word highlights stay within the total character budget`() = runBlocking {
        val lines = List(112) { index -> "第$index 段" + "甲".repeat(1_040) + "终" }
        val before = lines.mapIndexed { index, line -> "开篇锚点$index\n\n$line" }.joinToString("\n\n")
        val branch = fork(before)
        edit(branch.path, before.replace('终', '止'))
        val merge = actions.loadMerge(ws, branch.id)
        assertEquals(lines.size, merge.blocks.size)
        val highlighted = merge.blocks.filter { it.spans != null }
        assertTrue(highlighted.isNotEmpty())
        assertTrue(highlighted.size < lines.size)
        val used = highlighted.sumOf { block -> block.ours.sumOf { it.length } + block.theirs.sumOf { it.length } }
        assertTrue(used in 198_000..200_000)
    }

    @Test
    fun `byte cap pruning marks branch replace history truncated below ten entries`() = runBlocking {
        val cappedReplacer = BookReplacer(store, undoDir, history, maxWorkspaceUndoBytes = 10L)
        val cappedActions = BookBranchActions(store, history, cappedReplacer)
        val branch = fork("张三在镇口等李四")
        val q1 = BookReplaceQuery(listOf(ReplacePair("张三", "王五")), false, listOf(chapter))
        cappedReplacer.apply(ws, q1, cappedReplacer.preview(ws, q1).files.map { BookReplaceTarget(it.path, it.revision, null) })
        Thread.sleep(5)
        val q2 = BookReplaceQuery(listOf(ReplacePair("李四", "赵六")), false, listOf(chapter))
        cappedReplacer.apply(ws, q2, cappedReplacer.preview(ws, q2).files.map { BookReplaceTarget(it.path, it.revision, null) })

        assertEquals(1, cappedReplacer.history(ws).size)
        assertTrue(cappedActions.loadMerge(ws, branch.id).replaceHistoryTruncated)
    }
}
