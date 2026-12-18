package me.rerere.rikkihub.data.cli

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class AgyRevisionStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private val id = Uuid.random()
    private val key = Uuid.random().toString()
    private val sid = Uuid.random().toString()
    private val cli = ConversationCliSession(
        agentId = CliAgent.AGY,
        acpSessionId = sid,
        localBinding = "local",
        agyRevision = key,
    )

    @Test
    fun `staging a restored owner keeps the previous binding usable until Room commits`() {
        val proof = temp.newFile("owner").apply { writeText("original") }
        AgyRestoreOwnership.stage(proof, "original", "first")
        assertTrue(AgyRestoreOwnership.matches(proof, "original"))
        assertTrue(AgyRestoreOwnership.matches(proof, "first"))
        AgyRestoreOwnership.stage(proof, "first", "second")
        assertTrue(AgyRestoreOwnership.matches(proof, "first"))
        assertTrue(AgyRestoreOwnership.matches(proof, "second"))
        AgyRestoreOwnership.stage(proof, "second", "third")
        assertFalse(AgyRestoreOwnership.matches(proof, "first"))
        assertTrue(AgyRestoreOwnership.matches(proof, "second"))
        assertTrue(AgyRestoreOwnership.matches(proof, "third"))
        assertEquals("original", proof.readText())
    }

    @Test
    fun `undo receipts cannot be reused under a different original owner`() {
        val proof = temp.newFile("owner").apply { writeText("first profile") }
        assertFailsWith<IllegalArgumentException> {
            AgyRestoreOwnership.stage(proof, "other profile", "unrelated")
        }
        assertFalse(AgyRestoreOwnership.matches(proof, "unrelated"))
        AgyRestoreOwnership.stage(proof, "first profile", "after undo")
        proof.writeText("new profile")
        assertFalse(AgyRestoreOwnership.matches(proof, "after undo"))
        assertTrue(AgyRestoreOwnership.matches(proof, "new profile"))
    }

    @Test
    fun `undo rejects redirected receipt files and never changes their target`() {
        val actual = temp.newFile("source").apply { writeText("real") }
        val proof = temp.root.resolve("owner")
        Files.createSymbolicLink(proof.toPath(), actual.toPath())
        assertFalse(AgyRestoreOwnership.matches(proof, "real"))
        assertFailsWith<IllegalArgumentException> {
            AgyRestoreOwnership.stage(proof, "real", "next")
        }
        assertEquals("real", actual.readText())
    }

    @Test
    fun `replay proof binds role order boundaries and raw Unicode`() {
        val scope = AgyRevisionStore.ReplayBinding(id, key, sid)
        val rows = listOf(false to "a", true to "bc", false to "正文🍋\n", true to "é")
        val proof = scope.proof(rows)
        assertEquals(4, AgyRevisionStore.ReplayBinding.size(proof))
        assertEquals(proof, scope.proof(rows))
        assertFalse(proof.contains("正文"))
        for (other in listOf(
            rows.reversed(),
            listOf(false to "ab", true to "c") + rows.drop(2),
            listOf(true to "a") + rows.drop(1),
            rows.dropLast(1) + (true to "e\u0301"),
            rows + (false to "later"),
            rows.dropLast(1),
        )) {
            assertFalse(scope.matches(proof, other))
        }
    }

    @Test
    fun `the same text cannot authorize a different revision or conversation`() {
        val scope = AgyRevisionStore.ReplayBinding(id, key, sid)
        val rows = listOf(true to "unchanged")
        val proof = scope.proof(rows)
        val other = Uuid.random()
        assertFalse(AgyRevisionStore.ReplayBinding(other, key, sid).matches(proof, rows))
        assertFalse(AgyRevisionStore.ReplayBinding(id, other.toString(), sid).matches(proof, rows))
        assertFalse(AgyRevisionStore.ReplayBinding(id, key, other.toString()).matches(proof, rows))
    }

    @Test
    fun `a sealed empty window does not authenticate extra replies or malformed counts`() {
        val scope = AgyRevisionStore.ReplayBinding(id, key, sid)
        val empty = scope.proof(emptyList())
        assertEquals(0, AgyRevisionStore.ReplayBinding.size(empty))
        assertFalse(scope.matches(empty, listOf(true to "")))
        assertFalse(scope.matches(empty, listOf(false to "unexpected")))
        for (invalid in listOf("", "0$empty", "-$empty", empty.dropLast(1), "$empty\n", "9999999999$empty")) {
            assertFailsWith<IllegalArgumentException> { AgyRevisionStore.ReplayBinding.size(invalid) }
        }
    }

    @Test
    fun `a truncated journal must be an empty regular file`() {
        val journal = temp.newFile("copy.db-journal")
        assertTrue(AgyHistoryRewriter.emptyJournal(journal))
        journal.writeBytes(byteArrayOf(0))
        assertFalse(AgyHistoryRewriter.emptyJournal(journal))
        journal.writeBytes(byteArrayOf())
        val alias = temp.root.resolve("other.db-journal")
        Files.createSymbolicLink(alias.toPath(), journal.toPath())
        assertFalse(AgyHistoryRewriter.emptyJournal(alias))
        assertFalse(AgyHistoryRewriter.emptyJournal(temp.newFolder()))
    }

    @Test
    fun `a redirected revision parent is never followed during read or cleanup`() {
        val outside = temp.newFolder()
        val files = temp.newFolder()
        val archive = files.resolve("agy-revisions")
        val sentinel = outside.resolve("$id/$key/keep")
        assertTrue(sentinel.parentFile!!.mkdirs())
        sentinel.writeText("preserved")
        Files.createSymbolicLink(archive.toPath(), outside.toPath())
        val store = AgyRevisionStore(files)
        assertFailsWith<IllegalArgumentException> { store.linux(id, cli) }
        assertFailsWith<IllegalArgumentException> { store.discard(id, key) }
        assertFailsWith<IllegalArgumentException> { store.delete(id) }
        assertEquals("preserved", sentinel.readText())
    }

    @Test
    fun `discard removes one candidate without following links or deleting siblings`() {
        val files = temp.newFolder()
        val home = files.resolve("agy-revisions/$id")
        val selected = home.resolve(key)
        val other = home.resolve(Uuid.random().toString())
        assertTrue(selected.mkdirs() && other.mkdir())
        val outside = temp.newFile().apply { writeText("unchanged") }
        Files.createSymbolicLink(selected.resolve("output").toPath(), outside.toPath())
        val store = AgyRevisionStore(files)
        assertFailsWith<IllegalArgumentException> { store.discard(id, "../$key") }
        assertTrue(store.discard(id, key))
        assertTrue(store.discard(id, key))
        assertFalse(selected.exists())
        assertTrue(other.isDirectory)
        assertEquals("unchanged", outside.readText())
    }

    @Test
    fun `an unowned Linux root cannot get mounts or an event inbox`() {
        val parent = temp.newFolder().canonicalFile
        val linux = parent.resolve("linux").apply { mkdir() }
        assertFailsWith<IllegalArgumentException> { AgyRevisionStore.inbox(linux, sid) }
        assertFailsWith<IllegalArgumentException> { AgyRevisionStore.mounts(linux, sid) }
        assertFalse(parent.resolve("events").exists())
    }

    @Test
    fun `a revision cannot pose as an unedited source`() {
        val files = temp.newFolder().canonicalFile
        val wrong = files.resolve("agy-revisions/$id/$key/linux")
        assertTrue(wrong.mkdirs())
        val store = AgyRevisionStore(files)
        val source = cli.copy(agyRevision = null)
        assertFailsWith<IllegalArgumentException> { store.prepare(id, source, wrong, emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            store.prepare(id, source.copy(localBinding = null), temp.newFolder(), emptyList())
        }
        assertEquals(listOf(key), wrong.parentFile!!.parentFile!!.list()!!.toList())
    }

    @Test
    fun `owner file cannot be borrowed from another revision`() {
        val files = temp.newFolder().canonicalFile
        val candidate = files.resolve("agy-revisions/$id/$key")
        assertTrue(candidate.mkdirs())
        val old = temp.newFile().apply { writeText("borrowed") }
        Files.createSymbolicLink(candidate.resolve("owner").toPath(), old.toPath())
        val store = AgyRevisionStore(files)
        assertFailsWith<IllegalArgumentException> { store.linux(id, cli) }
        assertEquals("borrowed", old.readText())
    }
}
