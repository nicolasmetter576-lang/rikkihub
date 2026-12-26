package me.rerere.rikkihub.data.distill

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.AppDatabaseFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class DistillMaterialInstrumentedTest {
    private lateinit var directory: File
    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var store: DistillMaterialStore
    private lateinit var importDir: File
    private lateinit var repository: DistillRepository
    private lateinit var service: DistillMaterialService
    private var now: Long = 1_700_000_000_000L

    @Before
    fun setUp() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        directory = Files.createTempDirectory(app.cacheDir.toPath(), "distill-material-test-").toFile()
        context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = if (File(name).isAbsolute) File(name)
                else File(directory, "databases/$name").also { it.parentFile!!.mkdirs() }
        }
        database = AppDatabaseFactory.create(context, File(directory, "databases/test.db").path, initFts = false)
        store = DistillMaterialStore(context)
        importDir = File(directory, "imports").apply { mkdirs() }
        repository = DistillRepository(database = database, clock = { now })
        service = DistillMaterialService(
            database = database,
            store = store,
            importDirectory = importDir,
            clock = { now },
        )
    }

    @After
    fun tearDown() {
        database.close()
        directory.deleteRecursively()
    }

    private suspend fun createStyle(name: String = "测试文风"): DistillStyleDetail =
        repository.createStyle(DistillCreateStyleRequest(name = name))

    private fun sampleBookText(): String = listOf(
        "封面",
        "书名封面",
        "",
        "第一章 雨夜",
        "　　檐下滴水不停，灯火微明。",
        "",
        "第二章 归途",
        "　　长街尽头走来一个人影😀，手里提着油灯。",
        "",
        "第三章 天明",
        "　　晨光洒在石桥上。",
    ).joinToString("\n")

    @Test
    fun importThenReadAndSearchWorks() = runBlocking {
        val style = createStyle()
        val materialId = Uuid.random().toString()
        val text = sampleBookText()

        val imported = service.import(
            styleId = style.id,
            materialId = materialId,
            fileName = "《长街》.txt",
            input = ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
        )
        assertNotNull(imported)
        imported!!
        assertEquals(materialId, imported.id)
        assertEquals(style.id, imported.styleId)
        assertEquals("长街", imported.title)
        assertEquals("text", imported.format)
        assertEquals("UTF-8", imported.charset)
        assertTrue(imported.charsetChoices.isNotEmpty())
        assertTrue(imported.active)
        assertTrue(imported.textAvailable)
        assertEquals(text.length, imported.charLength)

        val listed = service.list(style.id)
        assertEquals(1, listed.size)
        assertEquals(imported.id, listed.single().id)

        val fullRead = service.readText(imported.id, 0, imported.charLength)
        assertEquals(text, fullRead)

        val matches = service.search(imported.id, "油灯")
        assertNotNull(matches)
        assertFalse(matches!!.truncated)
        assertEquals(1, matches.matches.size)
        val hit = matches.matches.single()
        assertEquals("油灯", hit.snippet.substring(hit.snippetStart, hit.snippetStart + (hit.end - hit.start)))
        assertEquals("油灯", service.readText(imported.id, hit.start, hit.end))
    }

    @Test
    fun duplicateImportWithSameMaterialIdKeepsSingleCopy() = runBlocking {
        val style = createStyle()
        val materialId = Uuid.random().toString()
        val bytes = "第一章 唯一\n正文内容。\n\n第二章 续篇\n第二段。".toByteArray(Charsets.UTF_8)

        val first = service.import(style.id, materialId, "book.txt", ByteArrayInputStream(bytes))
        now += 1_000
        val second = service.import(style.id, materialId, "book.txt", ByteArrayInputStream(bytes))

        assertNotNull(first)
        assertEquals(first, second)
        assertEquals(1, service.list(style.id).size)
    }

    @Test
    fun selectSplitMergeAndRenameUpdateSectionsAndRevision() = runBlocking {
        val style = createStyle()
        val text = "第一章 初遇\n前段内容。\n\n第二章 离别\n中段😀后段。\n\n第三章 重逢\n尾段内容。"
        val imported = service.import(
            style.id,
            Uuid.random().toString(),
            "story.txt",
            ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
        )!!
        assertEquals(3, imported.sections.size)
        var rev = imported.revision

        // Rename book
        now += 100
        val renamed = service.edit(imported.id, rev, DistillMaterialEdit.Rename("新书名"))
        assertTrue(renamed is DistillMaterialResult.Updated)
        val afterRename = (renamed as DistillMaterialResult.Updated).material
        assertEquals("新书名", afterRename.title)
        assertEquals(rev + 1, afterRename.revision)
        rev = afterRename.revision

        // Rename section 0
        now += 100
        val renamedSec = service.edit(imported.id, rev, DistillMaterialEdit.RenameSection(0, "第一章 改名"))
        val afterRenameSec = (renamedSec as DistillMaterialResult.Updated).material
        assertEquals("第一章 改名", afterRenameSec.sections[0].title)
        rev = afterRenameSec.revision

        // Split section 1 right in the middle of the surrogate pair 😀: must snap cleanly without splitting surrogate
        val emojiIndex = text.indexOf("\uD83D\uDE00")
        now += 100
        val splitResult = service.edit(imported.id, rev, DistillMaterialEdit.Split(emojiIndex + 1, "第二章 下半"))
        val afterSplit = (splitResult as DistillMaterialResult.Updated).material
        assertEquals(4, afterSplit.sections.size)
        assertEquals(emojiIndex, afterSplit.sections[1].end)
        assertEquals(emojiIndex, afterSplit.sections[2].start)
        assertEquals("第二章 下半", afterSplit.sections[2].title)
        assertEquals(afterSplit.sections.first().start, 0)
        assertEquals(afterSplit.sections.last().end, text.length)
        rev = afterSplit.revision

        // Select only sections 0 and 3
        now += 100
        val selectResult = service.edit(imported.id, rev, DistillMaterialEdit.Select(listOf(0, 3)))
        val afterSelect = (selectResult as DistillMaterialResult.Updated).material
        assertEquals(listOf(true, false, false, true), afterSelect.sections.map { it.selected })
        rev = afterSelect.revision

        // Merge section 2 back into section 1 (both unselected -> stays unselected)
        now += 100
        val mergeResult = service.edit(imported.id, rev, DistillMaterialEdit.MergeUp(2))
        val afterMerge = (mergeResult as DistillMaterialResult.Updated).material
        assertEquals(3, afterMerge.sections.size)
        assertEquals(afterSplit.sections[1].start, afterMerge.sections[1].start)
        assertEquals(afterSplit.sections[2].end, afterMerge.sections[1].end)
        assertFalse(afterMerge.sections[1].selected)
    }

    @Test
    fun mergeUpNeverBringsBackUnselectedContent() = runBlocking {
        val style = createStyle()
        val text = "第一章 甲\n内容甲。\n\n第二章 乙\n内容乙。\n\n第三章 丙\n内容丙。\n\n第四章 丁\n内容丁。"
        val imported = service.import(
            style.id,
            Uuid.random().toString(),
            "merge.txt",
            ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
        )!!
        assertEquals(4, imported.sections.size)

        // Select sections 0 and 2; leave 1 and 3 unselected.
        val selected = (service.edit(imported.id, imported.revision, DistillMaterialEdit.Select(listOf(0, 2)))
            as DistillMaterialResult.Updated).material
        assertEquals(listOf(true, false, true, false), selected.sections.map { it.selected })

        // Case 1: merge unselected section 1 into selected section 0 -> merged section must be unselected.
        val merged1 = (service.edit(imported.id, selected.revision, DistillMaterialEdit.MergeUp(1))
            as DistillMaterialResult.Updated).material
        assertEquals(3, merged1.sections.size)
        assertFalse("Merging unselected into selected must not pull unselected text back", merged1.sections[0].selected)

        // Case 2: merge selected section 1 (old section 2) into unselected section 0 -> must still be unselected.
        val merged2 = (service.edit(imported.id, merged1.revision, DistillMaterialEdit.MergeUp(1))
            as DistillMaterialResult.Updated).material
        assertEquals(2, merged2.sections.size)
        assertFalse("Merging selected into unselected must not pull unselected text back", merged2.sections[0].selected)
        val source = service.activeSource(style.id)!!
        assertEquals("", source.text)

        // Case 3: select both remaining sections and merge -> stays selected.
        val selectBoth = (service.edit(imported.id, merged2.revision, DistillMaterialEdit.Select(listOf(0, 1)))
            as DistillMaterialResult.Updated).material
        val merged3 = (service.edit(imported.id, selectBoth.revision, DistillMaterialEdit.MergeUp(1))
            as DistillMaterialResult.Updated).material
        assertEquals(1, merged3.sections.size)
        assertTrue(merged3.sections[0].selected)
    }

    @Test
    fun staleBaseRevisionReturnsConflictWithoutOverwriting() = runBlocking {
        val style = createStyle()
        val imported = service.import(
            style.id,
            Uuid.random().toString(),
            "conflict.txt",
            ByteArrayInputStream("第一章 一\n正文一。\n\n第二章 二\n正文二。".toByteArray(Charsets.UTF_8)),
        )!!
        val staleRev = imported.revision

        val firstEdit = service.edit(imported.id, staleRev, DistillMaterialEdit.Rename("先改的名称"))
        assertTrue(firstEdit is DistillMaterialResult.Updated)
        val latest = (firstEdit as DistillMaterialResult.Updated).material

        val staleEdit = service.edit(imported.id, staleRev, DistillMaterialEdit.Rename("后来的旧版本"))
        assertTrue("Expected Conflict, got $staleEdit", staleEdit is DistillMaterialResult.Conflict)
        assertEquals(latest, (staleEdit as DistillMaterialResult.Conflict).current)

        val staleCharset = service.changeCharset(imported.id, staleRev, "GB18030")
        assertTrue("Expected Conflict on changeCharset, got $staleCharset", staleCharset is DistillMaterialResult.Conflict)
        assertEquals(latest, (staleCharset as DistillMaterialResult.Conflict).current)
        assertEquals("先改的名称", service.list(style.id).single().title)
    }

    @Test
    fun changeCharsetRedecodesRebuildsSectionsAndResetsSelection() = runBlocking {
        val style = createStyle()
        val gbText = "第一章 春风\n　　那年春天，他一个人走在青石街上，心里想着家里的事，路上的人来来往往说着话。\n\n第二章 秋雨\n　　风吹过桥头，一切都慢慢安静了下来，大家都回到屋里去了。\n"
        val gbBytes = gbText.toByteArray(Charset.forName("GB18030"))

        val imported = service.import(
            style.id,
            Uuid.random().toString(),
            "gb.txt",
            ByteArrayInputStream(gbBytes),
        )!!
        assertEquals("GB18030", imported.charset)
        assertEquals(2, imported.sections.size)

        // Narrow selection to only section 0.
        val narrowed = (service.edit(imported.id, imported.revision, DistillMaterialEdit.Select(listOf(0)))
            as DistillMaterialResult.Updated).material
        assertEquals(listOf(true, false), narrowed.sections.map { it.selected })

        // Switch to UTF-8 (wrong charset for GB18030 bytes -> produces replacement chars & changes text).
        now += 100
        val asUtf8 = (service.changeCharset(imported.id, narrowed.revision, "UTF-8")
            as DistillMaterialResult.Updated).material
        assertEquals("UTF-8", asUtf8.charset)
        assertEquals(narrowed.revision + 1, asUtf8.revision)
        assertTrue(asUtf8.issues.any { it.kind == DistillMaterialIssueKind.GARBLED })

        // Switch back to GB18030 -> clean text restored, sections rebuilt, default selection restored (both selected).
        now += 100
        val backToGb = (service.changeCharset(imported.id, asUtf8.revision, "GB18030")
            as DistillMaterialResult.Updated).material
        assertEquals("GB18030", backToGb.charset)
        assertEquals(2, backToGb.sections.size)
        assertEquals(listOf(true, true), backToGb.sections.map { it.selected })
        assertTrue(backToGb.issues.none { it.kind == DistillMaterialIssueKind.GARBLED })
        assertEquals(gbText, service.readText(imported.id, 0, backToGb.charLength))
    }

    @Test
    fun removeAndRestoreToggleVisibilityAndActiveState() = runBlocking {
        val style = createStyle()
        val first = service.import(
            style.id,
            Uuid.random().toString(),
            "first.txt",
            ByteArrayInputStream("第一章 甲\n甲正文。".toByteArray(Charsets.UTF_8)),
        )!!
        assertNotNull(service.activeSource(style.id))

        assertTrue(service.remove(first.id))
        assertTrue(service.list(style.id).isEmpty())
        assertNull(service.activeSource(style.id))

        // Import a second material while the first is removed.
        now += 1_000
        val second = service.import(
            style.id,
            Uuid.random().toString(),
            "second.txt",
            ByteArrayInputStream("第一章 乙\n乙正文。".toByteArray(Charsets.UTF_8)),
        )!!
        assertEquals(second.id, service.activeSource(style.id)?.materialId)

        // Restoring the first (which was active when removed) brings it back and leaves only one active material.
        now += 1_000
        val restored = service.restore(first.id)
        assertNotNull(restored)
        val all = service.list(style.id)
        assertEquals(2, all.size)
        assertEquals("Only one material may be active after restore", 1, all.count { it.active })
        assertEquals(first.id, service.activeSource(style.id)?.materialId)
    }

    @Test
    fun cleanUpPurgesRemovedMaterialsAndSweepsOnlyUnreferencedFiles() = runBlocking {
        val style = createStyle()
        val kept = service.import(
            style.id,
            Uuid.random().toString(),
            "kept.txt",
            ByteArrayInputStream("第一章 保留\n保留正文。".toByteArray(Charsets.UTF_8)),
        )!!
        val removed = service.import(
            style.id,
            Uuid.random().toString(),
            "removed.txt",
            ByteArrayInputStream("第一章 删除\n删除正文。".toByteArray(Charsets.UTF_8)),
        )!!
        val removedEntity = database.distillDao().getMaterial(removed.id)!!
        val keptEntity = database.distillDao().getMaterial(kept.id)!!
        assertTrue(service.remove(removed.id))

        val orphanFile = store.publishText("孤立临时文本")
        val staleTemp = File(importDir, "material-stale.tmp").apply {
            writeText("stale")
            setLastModified(now - 2L * 60 * 60 * 1000)
        }
        val freshTemp = File(importDir, "material-fresh.tmp").apply {
            writeText("fresh")
            setLastModified(now)
        }

        // When canSweepNow is false: soft-deleted material and store files stay untouched.
        service.cleanUp(canSweepNow = { false })
        assertNotNull(database.distillDao().getDeletedMaterial(removed.id))
        assertNotNull(store.resolve(removedEntity.textFile))
        assertNotNull(store.resolve(orphanFile))
        assertFalse("Stale temp import should be cleaned even when DB sweep is deferred", staleTemp.exists())
        assertTrue("Fresh temp import should be kept", freshTemp.exists())

        // When canSweepNow is true: deleted row is purged and unreferenced store files are deleted.
        service.cleanUp(canSweepNow = { true })
        assertNull("Purged material cannot be restored", service.restore(removed.id))
        assertNull("Deleted material text file should be swept", store.resolve(removedEntity.textFile))
        assertNull("Deleted material original file should be swept", store.resolve(removedEntity.originalFile))
        assertNull("Orphan file should be swept", store.resolve(orphanFile))
        assertNotNull("Kept material text file must remain", store.resolve(keptEntity.textFile))
        assertEquals("第一章 保留\n保留正文。", service.readText(kept.id, 0, kept.charLength))
    }

    @Test
    fun duplicatedStyleKeepsReadableMaterialAfterOriginalStyleDeleted() = runBlocking {
        val originalStyle = createStyle("原文风")
        val text = "第一章 共享\n两份文风共享底层不可变正文文件。\n\n第二章 独立\n删除原文风后副本仍可读。"
        service.import(
            originalStyle.id,
            Uuid.random().toString(),
            "shared.txt",
            ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
        )!!

        now += 1_000
        val copyStyle = repository.duplicateStyle(originalStyle.id, newName = "复制文风")!!
        val copyMaterials = service.list(copyStyle.id)
        assertEquals(1, copyMaterials.size)
        val copyMaterial = copyMaterials.single()
        assertTrue(copyMaterial.textAvailable)

        // Delete and hard-purge the original style, then run material cleanUp.
        now += 1_000
        assertTrue(repository.softDeleteStyle(originalStyle.id).deleted)
        assertEquals(1, repository.purgeExpiredSoftDeletedStyles(olderThanMs = now))
        service.cleanUp(canSweepNow = { true })

        // Copied style's material must remain completely readable.
        val afterDelete = service.list(copyStyle.id).single()
        assertTrue("Copied material file must survive original style deletion", afterDelete.textAvailable)
        assertEquals(text, service.readText(afterDelete.id, 0, afterDelete.charLength))
        val activeSource = service.activeSource(copyStyle.id)
        assertNotNull(activeSource)
        assertEquals(text, activeSource!!.text)
    }

    @Test
    fun activeSourceContainsOnlySelectedSectionsAndTracksExcerptFlag() = runBlocking {
        val style = createStyle()
        val epubBytes = buildMinimalEpubWithSupplement()
        val imported = service.import(
            style.id,
            Uuid.random().toString(),
            "book.epub",
            ByteArrayInputStream(epubBytes),
        )!!
        assertTrue("EPUB does not expose manual charset choices", imported.charsetChoices.isEmpty())
        assertEquals(4, imported.sections.size)
        assertTrue("Cover section should default to supplement & unselected", imported.sections[0].supplement && !imported.sections[0].selected)
        assertTrue(imported.sections[1].selected && !imported.sections[1].supplement)
        assertTrue(imported.sections[2].selected && !imported.sections[2].supplement)
        assertTrue(imported.sections[3].selected && !imported.sections[3].supplement)

        // Default selection skips only supplement -> isExcerpt must be false, cover excluded.
        val defaultSource = service.activeSource(style.id)!!
        assertFalse("Skipping only supplement is not an excerpt", defaultSource.isExcerpt)
        assertFalse(defaultSource.text!!.contains("版权声明"))
        assertTrue(defaultSource.text!!.contains("第一章正文"))
        assertTrue(defaultSource.text!!.contains("第二章正文"))
        assertTrue(defaultSource.text!!.contains("第三章正文"))

        // Unselect chapter 2 -> activeSource excludes chapter 2 and marks isExcerpt = true.
        val updated = (service.edit(imported.id, imported.revision, DistillMaterialEdit.Select(listOf(1, 3)))
            as DistillMaterialResult.Updated).material
        val excerptSource = service.activeSource(style.id)!!
        assertEquals(updated.revision, excerptSource.revision)
        assertTrue("Leaving out a body chapter must set isExcerpt = true", excerptSource.isExcerpt)
        assertTrue(excerptSource.text!!.contains("第一章正文"))
        assertFalse("Unselected chapter must not appear in activeSource", excerptSource.text!!.contains("第二章正文"))
        assertTrue(excerptSource.text!!.contains("第三章正文"))

        // Deactivate all materials -> activeSource becomes null (reverts to pasted source).
        service.activate(style.id, null)
        assertNull(service.activeSource(style.id))
    }

    private fun buildMinimalEpubWithSupplement(): ByteArray {
        val container = """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>
        """.trimIndent()
        val opf = """
            <?xml version="1.0" encoding="UTF-8"?>
            <package version="3.0" xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/">
              <metadata><dc:title>样书</dc:title><dc:creator>作者</dc:creator></metadata>
              <manifest>
                <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                <item id="copy" href="copy.xhtml" media-type="application/xhtml+xml"/>
                <item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/>
                <item id="c2" href="c2.xhtml" media-type="application/xhtml+xml"/>
                <item id="c3" href="c3.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine>
                <itemref idref="copy"/>
                <itemref idref="c1"/>
                <itemref idref="c2"/>
                <itemref idref="c3"/>
              </spine>
            </package>
        """.trimIndent()
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <body><nav epub:type="toc"><ol>
              <li><a href="copy.xhtml">版权页</a></li>
              <li><a href="c1.xhtml">第一章</a></li>
              <li><a href="c2.xhtml">第二章</a></li>
              <li><a href="c3.xhtml">第三章</a></li>
            </ol></nav></body></html>
        """.trimIndent()
        fun page(body: String, attr: String = "") =
            """<?xml version="1.0" encoding="UTF-8"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body$attr>$body</body></html>"""

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            val entries = listOf(
                "mimetype" to "application/epub+zip",
                "META-INF/container.xml" to container,
                "OEBPS/content.opf" to opf,
                "OEBPS/nav.xhtml" to nav,
                "OEBPS/copy.xhtml" to page("<p>版权声明 ISBN 978-0-000-00000-0</p>", """ epub:type="copyright-page""""),
                "OEBPS/c1.xhtml" to page("<h2>第一章</h2><p>第一章正文。</p>"),
                "OEBPS/c2.xhtml" to page("<h2>第二章</h2><p>第二章正文。</p>"),
                "OEBPS/c3.xhtml" to page("<h2>第三章</h2><p>第三章正文。</p>"),
            )
            for ((path, content) in entries) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
