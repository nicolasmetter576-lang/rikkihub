package me.rerere.rikkihub.data.repository

import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.db.entity.MemoryFileEntity
import me.rerere.rikkihub.data.model.MemoryFile
import me.rerere.rikkihub.data.model.groupByDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRepositoryTest {
    private val dao = FakeMemoryDAO()
    private val repository = MemoryRepository(dao)
    private val assistant = "assistant"

    private suspend fun create(path: String, content: String): MemoryFile {
        val result = repository.writeFile(assistant, path, content, MemoryRepository.NEW_FILE_VERSION)
        return (result as MemoryWriteResult.Success).file!!
    }

    @Test
    fun `creating a file that already exists returns the current content`() = runBlocking {
        val file = create("/topics/food.md", "- [stated] Likes noodles\n")

        val result = repository.writeFile(assistant, "/topics/food.md", "other", MemoryRepository.NEW_FILE_VERSION)

        assertEquals(MemoryWriteResult.Conflict(file), result)
        assertEquals(file.content, repository.getFile(assistant, "/topics/food.md")?.content)
    }

    @Test
    fun `writing with a stale version is rejected and a fresh version succeeds`() = runBlocking {
        val first = create("/profile.md", "- [stated] Lives in Shenzhen\n")
        val second = (repository.appendToFile(assistant, "/profile.md", "- [stated] Works as a designer", first.version)
            as MemoryWriteResult.Success).file!!

        val stale = repository.appendToFile(assistant, "/profile.md", "- [stated] Stale", first.version)
        assertEquals(MemoryWriteResult.Conflict(second), stale)

        val fresh = repository.writeFile(assistant, "/profile.md", "rewritten", second.version)
        assertEquals("rewritten", (fresh as MemoryWriteResult.Success).file?.content)
    }

    @Test
    fun `editing a missing file reports that it does not exist`() = runBlocking {
        val result = repository.appendToFile(assistant, "/topics/none.md", "line", "abc")

        assertEquals(MemoryWriteResult.Conflict(null), result)
    }

    @Test
    fun `append adds a line break when the file does not end with one`() = runBlocking {
        val file = create("/topics/food.md", "- first")

        val result = repository.appendToFile(assistant, "/topics/food.md", "- second\n", file.version)

        assertEquals("- first\n- second\n", (result as MemoryWriteResult.Success).file?.content)
    }

    @Test
    fun `replacing a whole line with nothing removes the line`() = runBlocking {
        val file = create("/topics/food.md", "- keep one\n- forget me\n- keep two\n")

        val result = repository.replaceInFile(assistant, "/topics/food.md", "- forget me", "", file.version)

        assertEquals("- keep one\n- keep two\n", (result as MemoryWriteResult.Success).file?.content)
    }

    @Test
    fun `replacing part of a line keeps the rest of the line`() = runBlocking {
        val file = create("/topics/work.md", "- [stated] On the search team\n")

        val result = repository.replaceInFile(
            assistant,
            "/topics/work.md",
            "On the search team",
            "On the infra team (previously on search)",
            file.version,
        )

        assertEquals(
            "- [stated] On the infra team (previously on search)\n",
            (result as MemoryWriteResult.Success).file?.content,
        )
    }

    @Test
    fun `replace is rejected when old_str matches nothing or several places`() = runBlocking {
        val file = create("/topics/food.md", "- tea\n- tea\n")

        val several = repository.replaceInFile(assistant, "/topics/food.md", "- tea", "- coffee", file.version)
        val none = repository.replaceInFile(assistant, "/topics/food.md", "- milk", "- coffee", file.version)

        assertTrue(several is MemoryWriteResult.Rejected)
        assertTrue(none is MemoryWriteResult.Rejected)
        assertEquals(file.content, repository.getFile(assistant, "/topics/food.md")?.content)
    }

    @Test
    fun `delete checks the version and removes the file`() = runBlocking {
        val file = create("/people/mom.md", "- [stated] Lives in Chengdu\n")

        assertEquals(MemoryWriteResult.Conflict(file), repository.deleteFile(assistant, "/people/mom.md", "stale"))
        assertEquals(MemoryWriteResult.Success(null), repository.deleteFile(assistant, "/people/mom.md", file.version))
        assertNull(repository.getFile(assistant, "/people/mom.md"))
    }

    @Test
    fun `oversized content and invalid paths are rejected`() = runBlocking {
        val tooLarge = repository.writeFile(assistant, "/topics/big.md", "a".repeat(MemoryFile.MAX_BYTES + 1))
        val notMarkdown = repository.writeFile(assistant, "/topics/food.txt", "content")
        val traversal = repository.writeFile(assistant, "/topics/../profile.md", "content")

        assertTrue(tooLarge is MemoryWriteResult.Rejected)
        assertTrue(notMarkdown is MemoryWriteResult.Rejected)
        assertTrue(traversal is MemoryWriteResult.Rejected)
        assertTrue(repository.getFiles(assistant).isEmpty())
    }

    @Test
    fun `an oversized file can shrink but not grow`() = runBlocking {
        // 迁移直接写库，不经过大小检查
        val lines = List(MemoryFile.MAX_BYTES / 1000 + 10) { "- [stated] Fact $it ${"x".repeat(1000)}\n" }
        dao.upsertFile(MemoryFileEntity(assistant, "/profile.md", lines.joinToString(""), updatedAt = 0))
        val file = repository.getFile(assistant, "/profile.md")!!

        val append = repository.appendToFile(assistant, "/profile.md", "- [stated] More", file.version)
        assertTrue(append is MemoryWriteResult.Rejected)

        val trimmed = lines.drop(1).joinToString("")
        val removed = repository.replaceInFile(assistant, "/profile.md", lines.first().trimEnd(), "", file.version)
        assertEquals(trimmed, (removed as MemoryWriteResult.Success).file?.content)
        assertTrue(trimmed.toByteArray().size > MemoryFile.MAX_BYTES)

        // 用户在编辑页删掉一部分后保存，同样走 writeFile
        val edited = lines.drop(2).joinToString("")
        val saved = repository.writeFile(assistant, "/profile.md", edited)
        assertEquals(edited, (saved as MemoryWriteResult.Success).file?.content)
    }

    @Test
    fun `paths without a leading slash are normalized`() = runBlocking {
        create("topics/food.md", "content")

        assertEquals(listOf("/topics/food.md"), repository.getFiles(assistant).map { it.path })
        assertEquals("content", repository.getFile(assistant, "topics/food.md")?.content)
    }

    @Test
    fun `memory stores are isolated and can migrate safely with conflict strategies`() = runBlocking {
        create("/profile.md", "---\nname: profile\ndescription: About Lin\naliases: [Lin]\n---\n\n- [stated] Name is Lin\n- [stated] Likes tea\n")
        create("/topics/food.md", "- [stated] Likes noodles\n")

        assertTrue(repository.getFiles("other").isEmpty())
        val firstPreview = repository.previewMigration(assistant, "other")
        assertEquals(2, firstPreview.sourceCount)
        assertEquals(listOf("/profile.md", "/topics/food.md"), firstPreview.newPaths)
        assertTrue(firstPreview.conflicts.isEmpty())

        val first = repository.migrateFiles(assistant, "other", MemoryConflictStrategy.MERGE)
        assertEquals(MemoryMigrationResult(copied = 2, merged = 0, overwritten = 0, skipped = 0), first)
        assertEquals("- [stated] Likes noodles\n", repository.getFile("other", "/topics/food.md")?.content)

        // Identical files are skipped cleanly
        val secondPreview = repository.previewMigration(assistant, "other")
        assertEquals(listOf("/profile.md", "/topics/food.md"), secondPreview.identicalPaths)
        assertTrue(secondPreview.conflicts.isEmpty())

        // Diverge target /profile.md and verify SKIP, MERGE (idempotent + frontmatter), and OVERWRITE
        repository.writeFile(
            "other",
            "/profile.md",
            "---\nname: profile\ntitle: 个人资料\naliases: [小林]\ncustom: keep\n---\n\n- [stated] Name is Lin\n- [stated] Lives in Hangzhou\n",
        )
        val conflictPreview = repository.previewMigration(assistant, "other")
        assertEquals(listOf("/profile.md"), conflictPreview.conflicts.map { it.path })
        assertEquals(false, conflictPreview.conflicts.single().mergeExceedsLimit)

        val skipped = repository.migrateFiles(assistant, "other", MemoryConflictStrategy.SKIP)
        assertEquals(MemoryMigrationResult(copied = 0, merged = 0, overwritten = 0, skipped = 2), skipped)
        assertTrue(repository.getFile("other", "/profile.md")!!.content.contains("Lives in Hangzhou"))
        assertTrue(!repository.getFile("other", "/profile.md")!!.content.contains("Likes tea"))

        val merged = repository.migrateFiles(assistant, "other", MemoryConflictStrategy.MERGE)
        assertEquals(MemoryMigrationResult(copied = 0, merged = 1, overwritten = 0, skipped = 1), merged)
        val mergedFile = repository.getFile("other", "/profile.md")!!
        assertEquals("个人资料", mergedFile.title)
        assertEquals("About Lin", mergedFile.description)
        assertEquals(listOf("小林", "Lin"), mergedFile.aliases)
        assertTrue(mergedFile.content.contains("custom: keep"))
        // Duplicate bullet "- [stated] Name is Lin" appears only once
        assertEquals(1, Regex("""-\s+\[stated\]\s+Name is Lin""").findAll(mergedFile.body).count())
        assertTrue(mergedFile.body.contains("Lives in Hangzhou"))
        assertTrue(mergedFile.body.contains("Likes tea"))
        // Second merge is idempotent (no new diff)
        assertEquals(
            MemoryMigrationResult(copied = 0, merged = 0, overwritten = 0, skipped = 2),
            repository.migrateFiles(assistant, "other", MemoryConflictStrategy.MERGE),
        )

        val overwritten = repository.migrateFiles(assistant, "other", MemoryConflictStrategy.OVERWRITE)
        assertEquals(MemoryMigrationResult(copied = 0, merged = 0, overwritten = 1, skipped = 1), overwritten)
        assertEquals(repository.getFile(assistant, "/profile.md")?.content, repository.getFile("other", "/profile.md")?.content)

        // Source store was never modified or deleted
        repository.deleteFilesOfAssistant(assistant)
        assertTrue(repository.getFiles(assistant).isEmpty())
        assertEquals(2, repository.getFiles("other").size)
    }

    @Test
    fun `merging files that would exceed 48KB is rejected without corrupting target`() = runBlocking {
        val bigSource = "---\nname: big\n---\n\n- [stated] " + "s".repeat(30 * 1024) + "\n"
        val bigTarget = "---\nname: big\n---\n\n- [stated] " + "t".repeat(30 * 1024) + "\n"
        create("/topics/big.md", bigSource)
        repository.writeFile("other", "/topics/big.md", bigTarget, MemoryRepository.NEW_FILE_VERSION)

        val preview = repository.previewMigration(assistant, "other")
        assertTrue(preview.conflicts.single().mergeExceedsLimit)

        val result = repository.migrateFiles(assistant, "other", MemoryConflictStrategy.MERGE) as MemoryMigrationResult
        assertEquals(listOf("/topics/big.md"), result.failedOversized)
        assertEquals(0, result.merged)
        assertEquals(bigTarget, repository.getFile("other", "/topics/big.md")?.content)
    }

    private val global = "other"

    private suspend fun edit(store: String, path: String, content: String) {
        assertTrue(repository.writeFile(store, path, content) is MemoryWriteResult.Success)
    }

    private suspend fun contents(store: String) = repository.getFiles(store).associate { it.path to it.content }

    private suspend fun migrate(strategy: MemoryConflictStrategy, reviewed: MemoryMigrationPreview) =
        repository.migrateFiles(assistant, global, strategy, reviewed.seen)

    /** 迁移应当停下、两边逐字不变，返回新的预览 */
    private suspend fun assertHeldBack(
        strategy: MemoryConflictStrategy,
        reviewed: MemoryMigrationPreview,
        changedPaths: List<String>,
    ): MemoryMigrationPreview {
        val before = contents(assistant) to contents(global)
        val outcome = migrate(strategy, reviewed)
        assertTrue("$strategy should be held back but was $outcome", outcome is MemoryMigrationPreview)
        assertEquals(before, contents(assistant) to contents(global))
        assertEquals(changedPaths, (outcome as MemoryMigrationPreview).changedPaths)
        return outcome
    }

    private suspend fun createConflicts(count: Int): List<String> = (1..count).map { "/topics/conflict-$it.md" }.onEach {
        create(it, "- [stated] Private $it\n")
        edit(global, it, "- [stated] Global $it\n")
    }

    @Test
    fun `overwriting keeps a global file that changed after the preview`() = runBlocking<Unit> {
        listOf(6, 7).forEach { count ->
            repository.deleteFilesOfAssistant(assistant)
            repository.deleteFilesOfAssistant(global)
            val paths = createConflicts(count)
            val preview = repository.previewMigration(assistant, global)
            assertEquals(paths, preview.conflicts.map { it.path })
            assertTrue(preview.changedPaths.isEmpty())

            edit(global, paths.last(), "- [stated] Written after the preview\n")

            val refreshed = assertHeldBack(MemoryConflictStrategy.OVERWRITE, preview, listOf(paths.last()))
            assertEquals(paths, refreshed.conflicts.map { it.path })
        }
    }

    @Test
    fun `overwriting is held back when a listed source file changed`() = runBlocking<Unit> {
        val path = createConflicts(1).single()
        val preview = repository.previewMigration(assistant, global)

        edit(assistant, path, "- [stated] Trimmed\n")

        assertHeldBack(MemoryConflictStrategy.OVERWRITE, preview, listOf(path))
    }

    @Test
    fun `overwriting is held back when a new path appeared in global memory`() = runBlocking<Unit> {
        create("/a.md", "- [stated] Private\n")
        val preview = repository.previewMigration(assistant, global)
        assertEquals(emptyMap<String, String>(), preview.seen)

        edit(global, "/a.md", "- [stated] Global\n")

        val refreshed = assertHeldBack(MemoryConflictStrategy.OVERWRITE, preview, listOf("/a.md"))
        assertEquals(listOf("/a.md"), refreshed.conflicts.map { it.path })
    }

    @Test
    fun `overwriting is held back when files that were identical diverged`() = runBlocking<Unit> {
        listOf(global, assistant).forEach { changedStore ->
            edit(assistant, "/a.md", "- [stated] Same\n")
            edit(global, "/a.md", "- [stated] Same\n")
            val preview = repository.previewMigration(assistant, global)
            assertEquals(listOf("/a.md"), preview.identicalPaths)

            edit(changedStore, "/a.md", "- [stated] Edited\n")

            assertHeldBack(MemoryConflictStrategy.OVERWRITE, preview, listOf("/a.md"))
        }
    }

    @Test
    fun `merging is held back when it would add something the user has not reviewed`() = runBlocking<Unit> {
        val paths = createConflicts(2)
        val preview = repository.previewMigration(assistant, global)

        edit(global, paths.first(), "- [stated] Edited\n")

        assertHeldBack(MemoryConflictStrategy.MERGE, preview, listOf(paths.first()))
    }

    @Test
    fun `merging goes ahead when the changed file has nothing left to add`() = runBlocking {
        create("/a.md", "- [stated] One\n")
        edit(global, "/a.md", "- [stated] Two\n")
        val preview = repository.previewMigration(assistant, global)

        val superset = "- [stated] One\n- [stated] Two\n- [stated] Three\n"
        edit(global, "/a.md", superset)

        assertEquals(MemoryMigrationResult(0, 0, 0, skipped = 1), migrate(MemoryConflictStrategy.MERGE, preview))
        assertEquals(superset, repository.getFile(global, "/a.md")?.content)
    }

    @Test
    fun `a merge that became too large is reported in the new preview`() = runBlocking<Unit> {
        create("/a.md", "- [stated] ${"s".repeat(30 * 1024)}\n")
        edit(global, "/a.md", "- [stated] Short\n")
        val preview = repository.previewMigration(assistant, global)
        assertEquals(false, preview.conflicts.single().mergeExceedsLimit)

        edit(global, "/a.md", "- [stated] ${"t".repeat(30 * 1024)}\n")

        val refreshed = assertHeldBack(MemoryConflictStrategy.MERGE, preview, listOf("/a.md"))
        assertTrue(refreshed.conflicts.single().mergeExceedsLimit)
    }

    @Test
    fun `skipping ignores changed conflicts`() = runBlocking {
        val path = createConflicts(1).single()
        val preview = repository.previewMigration(assistant, global)

        edit(global, path, "- [stated] Edited\n")

        assertEquals(MemoryMigrationResult(0, 0, 0, skipped = 1), migrate(MemoryConflictStrategy.SKIP, preview))
        assertEquals("- [stated] Edited\n", repository.getFile(global, path)?.content)
    }

    @Test
    fun `a global file deleted after the preview only comes back after another review`() = runBlocking {
        MemoryConflictStrategy.entries.forEach { strategy ->
            edit(assistant, "/a.md", "- [stated] Private\n")
            edit(global, "/a.md", "- [stated] Global\n")
            val preview = repository.previewMigration(assistant, global)

            repository.deleteFile(global, "/a.md")

            val refreshed = assertHeldBack(strategy, preview, listOf("/a.md"))
            assertEquals(listOf("/a.md"), refreshed.newPaths)
            assertEquals(MemoryMigrationResult(copied = 1, 0, 0, 0), migrate(strategy, refreshed))
        }
    }

    @Test
    fun `confirming the new preview goes ahead and later prompts only list later changes`() = runBlocking {
        val paths = createConflicts(3)
        val first = repository.previewMigration(assistant, global)

        edit(global, paths[0], "- [stated] First edit\n")
        val second = assertHeldBack(MemoryConflictStrategy.OVERWRITE, first, listOf(paths[0]))
        edit(global, paths[1], "- [stated] Second edit\n")
        val third = assertHeldBack(MemoryConflictStrategy.OVERWRITE, second, listOf(paths[1]))

        assertEquals(MemoryMigrationResult(0, 0, overwritten = 3, 0), migrate(MemoryConflictStrategy.OVERWRITE, third))
        assertEquals(contents(assistant), contents(global))
    }

    @Test
    fun `repeating a merge whose reply was lost does not append the text twice`() = runBlocking<Unit> {
        create("/a.md", "Private paragraph.\n")
        edit(global, "/a.md", "Global paragraph.\n")
        val preview = repository.previewMigration(assistant, global)
        assertEquals(MemoryMigrationResult(0, merged = 1, 0, 0), migrate(MemoryConflictStrategy.MERGE, preview))

        assertHeldBack(MemoryConflictStrategy.MERGE, preview, listOf("/a.md"))

        val merged = repository.getFile(global, "/a.md")!!.content
        assertEquals(1, Regex("Private paragraph").findAll(merged).count())
    }

    @Test
    fun `repeating an overwrite whose reply was lost skips everything`() = runBlocking {
        createConflicts(2)
        val preview = repository.previewMigration(assistant, global)
        assertEquals(MemoryMigrationResult(0, 0, overwritten = 2, 0), migrate(MemoryConflictStrategy.OVERWRITE, preview))

        assertEquals(MemoryMigrationResult(0, 0, 0, skipped = 2), migrate(MemoryConflictStrategy.OVERWRITE, preview))
    }

    @Test
    fun `an emptied source is held back instead of reported as done`() = runBlocking {
        createConflicts(1)
        val preview = repository.previewMigration(assistant, global)

        repository.deleteFilesOfAssistant(assistant)

        assertEquals(0, assertHeldBack(MemoryConflictStrategy.OVERWRITE, preview, emptyList()).sourceCount)
    }

    @Test
    fun `changes that overwrite nothing do not ask again`() = runBlocking {
        create("/new.md", "- [stated] Draft\n")
        create("/converging.md", "- [stated] Private\n")
        edit(global, "/converging.md", "- [stated] Global\n")
        create("/restored.md", "- [stated] Private\n")
        edit(global, "/restored.md", "- [stated] Global\n")
        create("/removed.md", "- [stated] Private\n")
        val preview = repository.previewMigration(assistant, global)

        create("/added.md", "- [stated] Added to the source\n")
        edit(assistant, "/new.md", "- [stated] Final\n")
        edit(global, "/converging.md", "- [stated] Private\n")
        edit(global, "/restored.md", "- [stated] Edited\n")
        edit(global, "/restored.md", "- [stated] Global\n")
        repository.deleteFile(assistant, "/removed.md")

        assertEquals(
            MemoryMigrationResult(copied = 2, merged = 0, overwritten = 1, skipped = 1),
            migrate(MemoryConflictStrategy.OVERWRITE, preview),
        )
        assertEquals("- [stated] Final\n", repository.getFile(global, "/new.md")?.content)
        assertNull(repository.getFile(global, "/removed.md"))
    }

    @Test
    fun `a request without versions keeps overwriting everything`() = runBlocking {
        val paths = createConflicts(7)
        repository.previewMigration(assistant, global)
        edit(global, paths.last(), "- [stated] Edited\n")

        assertEquals(
            MemoryMigrationResult(0, 0, overwritten = 7, 0),
            repository.migrateFiles(assistant, global, MemoryConflictStrategy.OVERWRITE),
        )
        assertEquals(contents(assistant), contents(global))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `migrating a memory store into itself is rejected`() = runBlocking<Unit> {
        repository.migrateFiles(assistant, assistant, MemoryConflictStrategy.MERGE)
    }

    @Test
    fun `description and aliases come from the frontmatter`() = runBlocking {
        val file = create(
            "/people/mom.md",
            """
                ---
                name: mom
                description: The user's mother and her move to Chengdu
                aliases: [妈妈, mother]
                ---

                - [stated] Lives in Chengdu
            """.trimIndent(),
        )

        assertEquals("The user's mother and her move to Chengdu", file.description)
        assertEquals(listOf("妈妈", "mother"), file.aliases)
    }

    @Test
    fun `files are grouped by directory with profile and preferences first`() = runBlocking {
        listOf(
            "/people/mom.md",
            "/topics/food.md",
            "/work/notes.md",
            "/preferences.md",
            "/areas/house-hunt.md",
            "/profile.md",
            "/topics/books.md",
        ).forEach { create(it, "content") }

        val groups = repository.getFiles(assistant).groupByDirectory()

        assertEquals(
            listOf(
                "/" to listOf("profile", "preferences"),
                "/topics" to listOf("books", "food"),
                "/areas" to listOf("house-hunt"),
                "/people" to listOf("mom"),
                "/work" to listOf("notes"),
            ),
            groups.map { (directory, files) -> directory to files.map { it.name } },
        )
    }

    @Test
    fun `titles are derived from the file name`() = runBlocking {
        assertEquals("Frontend Tooling", create("/topics/frontend-tooling.md", "content").title)
        assertEquals("Profile", create("/profile.md", "content").title)
        assertEquals("妈妈", create("/people/妈妈.md", "content").title)
    }

    @Test
    fun `a title in the frontmatter takes precedence over the file name`() = runBlocking {
        val food = create("/topics/food.md", "---\nname: food\ntitle: 饮食\n---\n\n- [stated] Likes noodles\n")
        assertEquals("饮食", food.title)
        assertEquals("Books", create("/topics/books.md", "---\nname: books\ntitle: \"\"\n---\n").title)
    }

    @Test
    fun `the stated marker is hidden from the displayed body`() = runBlocking {
        val file = create(
            "/topics/work.md",
            """
                ---
                name: work
                ---

                ## Work

                - [stated] On the infra team (previously on search)
                - [Stated] Works with [[alex]]
                - A line without the marker
            """.trimIndent(),
        )

        assertEquals(
            """
                ## Work

                - On the infra team (previously on search)
                - Works with [[alex]]
                - A line without the marker
            """.trimIndent(),
            file.displayBody.trim(),
        )
    }
}
