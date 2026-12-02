package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class WorkspaceBoundedReadTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun fileGrowthAfterStatAndOpenIsStoppedAtTheFirstExcessByte() {
        val limit = 8L * 1024 * 1024
        val manager = WorkspaceManager(temporary.newFolder())
        val root = "workspace"
        manager.ensureWorkspace(root)
        val directory = File(manager.filesDir(root), "scoped").apply { mkdir() }
        val file = File(directory, "growing.txt")
        val path = "/workspace/scoped/growing.txt"
        RandomAccessFile(file, "rw").use { writer ->
            writer.setLength(limit)
            assertEquals(limit, manager.rootfsFileSize(root, path, filesScope = "scoped"))
            manager.openRootfsFileBounded(root, path, limit, filesScope = "scoped").use { stream ->
                writer.setLength(limit + 4096)
                val buffer = ByteArray(8192)
                repeat((limit / buffer.size).toInt()) {
                    assertEquals(buffer.size, stream.read(buffer))
                }
                val error = assertThrows(WorkspaceFileReadLimitExceededException::class.java) {
                    stream.read(buffer)
                }
                assertEquals(limit + 1, error.bytesRead)
            }
        }
    }

    @Test
    fun mountedFileCanEndExactlyAtTheByteLimit() {
        val outputDir = temporary.newFolder()
        File(outputDir, "saved").writeText("é")
        val manager = WorkspaceManager(
            temporary.newFolder(),
            bindMounts = listOf(WorkspaceBindMount(outputDir, "/tool_outputs")),
        )
        manager.ensureWorkspace("workspace")
        manager.openRootfsFileBounded("workspace", "/tool_outputs/saved", 2).use { stream ->
            assertEquals("é", stream.readBytes().toString(Charsets.UTF_8))
        }
    }
}
