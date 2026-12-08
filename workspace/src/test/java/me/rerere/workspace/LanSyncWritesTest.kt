package me.rerere.workspace

import me.rerere.lansync.WriteRefusedException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** LAN sync writes go through the workspace's observers and lock like every other writer. */
class LanSyncWritesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        WorkspaceChanges.observers = emptyList()
    }

    @Test
    fun `a final-draft lock turns into a refused sync write and the local file stays`() {
        val files = tmp.newFolder("files")
        val local = File(files, "ch1.md").apply { writeText("final") }
        WorkspaceChanges.observers = listOf({ if (it is WorkspaceChange.Overwrite) throw WorkspaceLockedException("locked") })
        val io = lanSyncFolderIo(files, tmp.newFolder("tmp"), null, { true })
        val download = io.newTemp().apply { writeText("remote") }
        val error = runCatching { io.install("ch1.md", download, 0, io.stamp("ch1.md"), null) }.exceptionOrNull()
        assertTrue(error.toString(), error is WriteRefusedException)
        assertEquals("final", local.readText())
    }

    @Test
    fun `changes are reported with absolute paths and replaced content is kept as a version`() {
        val root = tmp.newFolder("ws")
        val files = File(root, "files").apply { mkdirs() }
        val versions = File(root, "sync-versions")
        File(files, "notes").mkdirs()
        val local = File(files, "notes/a.txt").apply { writeText("v1") }
        val seen = mutableListOf<String>()
        WorkspaceChanges.observers = listOf({ change ->
            seen += when (change) {
                is WorkspaceChange.Overwrite -> "overwrite ${change.file.relativeTo(files).path} ${change.file.readText()} -> ${change.content().decodeToString()}"
                is WorkspaceChange.Written -> "written ${change.file.relativeTo(files).path} ${change.file.readText()}"
                is WorkspaceChange.Delete -> "delete ${change.file.relativeTo(files).path}"
                else -> change.javaClass.simpleName
            }
        })
        val io = lanSyncFolderIo(files, tmp.newFolder("tmp"), versions, { true }, nowMillis = { 1_796_731_683_000 })
        val download = io.newTemp().apply { writeText("v2") }
        io.install("notes/a.txt", download, 0, io.stamp("notes/a.txt"), null)
        io.delete("notes/a.txt", io.stamp("notes/a.txt")!!, null)
        assertEquals(listOf("overwrite notes/a.txt v1 -> v2", "written notes/a.txt v2", "delete notes/a.txt"), seen)

        val kept = LanSyncVersions.list(versions)
        assertEquals(listOf("notes/a.txt"), kept.map { it.path }.distinct())
        // Both copies were made within the same second: the later one (v2) replaced the first.
        assertEquals("v2", File(versions, kept.single().name).readText())
        assertNull(io.stamp("notes/a.txt"))

        LanSyncVersions.restore(files, versions, kept.single().name)
        assertEquals("v2", File(files, "notes/a.txt").readText())
        assertEquals("Created", seen.last())

        LanSyncVersions.prune(versions, nowMillis = kept.single().savedAt + 15L * 24 * 60 * 60 * 1000)
        assertEquals(emptyList<String>(), versions.list()!!.toList())
    }
}
