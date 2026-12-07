package me.rerere.rikkihub.data.book.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BookHistoryBatch4ReproTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `3B-4 verified must not record fresh stamp when file changes with same size before lock acquisition`() {
        val files = File(tmp.newFolder("stamp-race"), "files").apply { mkdirs() }.canonicalFile
        val chapter = File(files, "ch1.md").apply { writeText("hello\n") }
        var now = 1_000_000L
        val store = BookHistoryStore(files, clock = { now }, freeSpace = { Long.MAX_VALUE })
        store.scan(HistorySource.External)
        store.lockChapter(chapter, chapter.readBytes(), web = false)

        val (_, key, locks) = store.lockTargets().single()
        val beforeAttr = store.readFileAttrStamp(chapter)
        val oldBytes = chapter.readBytes()

        // Simulate concurrent external edit with identical byte size AND preserved mtime between readBytes() and verified().
        val originalMtime = chapter.lastModified()
        chapter.writeText("world\n")
        chapter.setLastModified(originalMtime)

        // Calling verified() with stale bytes & pre-edit stamp must NOT mark the modified file fresh.
        store.verified(key, "ch1.md", locks, oldBytes, chapter, expectedFileAttr = beforeAttr)

        assertFalse(
            "Stale verified() must not stamp a file whose content changed to same-size 'world\\n' as fresh",
            store.isLockVerificationFresh(key, chapter, locks),
        )
    }

    @Test
    fun `3B-4 corrupted chapter base object is atomically repaired when locked file matches sha`() {
        val files = File(tmp.newFolder("corrupt-base"), "files").apply { mkdirs() }.canonicalFile
        val chapter = File(files, "ch1.md").apply { writeText("locked content\n") }
        val store = BookHistoryStore(files, clock = { 1_000_000L }, freeSpace = { Long.MAX_VALUE })
        store.scan(HistorySource.External)
        store.lockChapter(chapter, chapter.readBytes(), web = false)
        val locks = store.locksOf("ch1.md")!!
        val sha = locks.chapter!!.sha
        val objFile = File(files.parentFile, "history/objects/$sha.gz")
        assertTrue(objFile.isFile)

        // Corrupt the stored base object on disk while keeping the file itself intact.
        objFile.writeBytes("corrupted-not-gzip".toByteArray())
        assertEquals(null, store.read(sha))

        val (_, key, currentLocks) = store.lockTargets().single()
        val attr = store.readFileAttrStamp(chapter)
        val bytes = chapter.readBytes()
        store.verified(key, "ch1.md", currentLocks, bytes, chapter, expectedFileAttr = attr)

        assertEquals("locked content\n", store.read(sha)?.decodeToString())
    }

    @Test
    fun `3B-4 cold start flushIndex before scan must not delete crash-recovery manual dirty marker`() {
        val root = tmp.newFolder("cold-dirty")
        val files = File(root, "files").apply { mkdirs() }.canonicalFile
        val chapter = File(files, "ch1.md").apply { writeText("v1\n") }
        val other = File(files, "ch2.md").apply { writeText("other\n") }
        var now = 1_000_000L

        // Process 1: initial scan, then two manual edits within MANUAL_WINDOW_MS write .index_manual_dirty and "crash" without flushing index.json.
        val store1 = BookHistoryStore(files, clock = { now }, freeSpace = { Long.MAX_VALUE })
        store1.scan(HistorySource.External)
        now += 1_000L
        val v2 = "v2 manual\n".toByteArray()
        store1.overwrite(chapter, { v2 }, HistorySource.Manual)
        chapter.writeBytes(v2)
        now += 1_000L
        val v3 = "v3 manual\n".toByteArray()
        val deferred = store1.overwrite(chapter, { v3 }, HistorySource.Manual)
        chapter.writeBytes(v3)
        assertTrue("Second manual edit within window must defer index save", deferred)

        val dirtyMarker = File(files.parentFile, "history/.index_manual_dirty")
        assertTrue("Expected deferred manual write to create .index_manual_dirty", dirtyMarker.isFile)

        // Process 2 (cold start): editor exit calls flushIndex() before scan() has ever run.
        val store2 = BookHistoryStore(files, clock = { now + 5_000L }, freeSpace = { Long.MAX_VALUE })
        store2.flushIndex()

        assertTrue(
            "Cold-start flushIndex() when index==null must preserve .index_manual_dirty for crash recovery",
            dirtyMarker.isFile,
        )

        // Even if a read (lockTargets) loaded index.json before flushIndex(), unrecovered marker must still survive until scan()!
        store2.lockTargets()
        store2.flushIndex()
        assertTrue(
            "Cold-start flushIndex() after read-only index load must still preserve .index_manual_dirty until scan()",
            dirtyMarker.isFile,
        )

        // Single-file scan of an unrelated file must NOT wipe ch1.md's crash recovery marker!
        store2.scan(HistorySource.External, only = other)
        assertTrue(
            "Single-file scan of unrelated file must preserve ch1.md's .index_manual_dirty marker",
            dirtyMarker.isFile,
        )

        // Subsequent full scan() must recognize the un-flushed edit as Manual (not External) AND consume the marker.
        val changes = store2.scan(HistorySource.External)
        assertTrue(
            "Recovered manual edit must not be attributed as External change",
            changes.isEmpty(),
        )
        assertFalse(
            "Full scan() after recovery must clear consumed .index_manual_dirty marker",
            dirtyMarker.exists(),
        )

        // A later real external edit after recovery MUST be detected as External.
        chapter.writeText("external edit after recovery\n")
        chapter.setLastModified(chapter.lastModified() + 5_000L)
        val extChanges = store2.scan(HistorySource.External)
        assertEquals(1, extChanges.size)
        assertEquals("ch1.md", extChanges.single().path)
    }
}
