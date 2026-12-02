package me.rerere.rikkihub.data.privilege

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PrivilegeIsolationTest {
    private val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").isFile }

    @Test
    fun `privilege code has no entry point in AI tools creator or Web`() {
        val main = "app/src/main/java/me/rerere/rikkihub"
        val directories = listOf(
            "$main/data/ai/tools",
            "$main/data/creator",
            "$main/web",
            "web/src/main",
        )
        val forbidden = listOf("data.privilege", "com.topjohnwu.superuser")
        val violations = directories.flatMap { path ->
            val directory = File(root, path)
            assertTrue("Missing source directory: $path", directory.isDirectory)
            directory.walkTopDown()
                .filter { it.isFile && it.extension in setOf("kt", "java", "kts", "ts", "tsx", "js", "xml") }
                .filter { file -> forbidden.any { it in file.readText() } }
                .map { it.relativeTo(root).path }
                .toList()
        }
        assertTrue(violations.joinToString("\n"), violations.isEmpty())
    }
}
