package me.rerere.rikkihub.ui

import androidx.compose.ui.text.TextRange
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.components.richtext.ParsedMarkdownSnapshot
import me.rerere.rikkihub.ui.components.richtext.parseMarkdown
import me.rerere.rikkihub.ui.components.richtext.resolveMarkdownSnapshot
import me.rerere.rikkihub.ui.pages.chat.isMessageNodeLoading
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorAutoSavePause
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorDraftStore
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorDraftViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class UiAndEditorBatch4Test {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `3A-5 isMessageNodeLoading targets exact replyMessageId even on historical non-last node and never mislabels when null`() {
        val oldBranch = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("old")))
        val regenBranch = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("regenerating...")))
        val trailingMsg = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("later message")))

        val historicalNode = MessageNode(messages = listOf(oldBranch, regenBranch), selectIndex = 1)
        val trailingNode = MessageNode(messages = listOf(trailingMsg), selectIndex = 0)

        assertTrue(
            "Historical node whose current branch matches replyMessageId must be loading",
            isMessageNodeLoading(loading = true, replyMessageId = regenBranch.id, node = historicalNode),
        )
        assertFalse(
            "Trailing node must NOT be loading when an earlier historical node is regenerating",
            isMessageNodeLoading(loading = true, replyMessageId = regenBranch.id, node = trailingNode),
        )
        assertFalse(
            "Switching away to another branch of the same node must NOT mark the old branch loading",
            isMessageNodeLoading(loading = true, replyMessageId = regenBranch.id, node = historicalNode.copy(selectIndex = 0)),
        )
        assertFalse(
            "When replyMessageId is null (before first chunk), no node may be falsely marked loading",
            isMessageNodeLoading(loading = true, replyMessageId = null, node = trailingNode),
        )
        assertFalse(
            "When loading is false, matching replyMessageId must NOT be loading",
            isMessageNodeLoading(loading = false, replyMessageId = regenBranch.id, node = historicalNode),
        )
    }

    @Test
    fun `3A-7 resolveMarkdownSnapshot rejects stale branch content and preserves streaming prefix only while streaming`() {
        val branchA = "# Branch A\n\nSome long text."
        val branchB = "# Branch B\n\nCompletely different branch."
        val parsedA = parseMarkdown(branchA)
        val snapshotA = ParsedMarkdownSnapshot(branchA, parsedA)

        // Exact match reuses async snapshot.
        assertEquals(snapshotA, resolveMarkdownSnapshot(branchA, isStreaming = false, syncParsed = null, asyncSnapshot = snapshotA))

        // Branch switch (unrelated content) MUST return null so UI falls back to plain text instead of showing stale Branch A!
        assertNull(resolveMarkdownSnapshot(branchB, isStreaming = false, syncParsed = null, asyncSnapshot = snapshotA))
        assertNull(resolveMarkdownSnapshot(branchB, isStreaming = true, syncParsed = null, asyncSnapshot = snapshotA))

        // Streaming append on same prefix reuses last frame to avoid flicker, while settled (isStreaming=false) requires exact match.
        val grownA = "$branchA More streamed tokens."
        assertEquals(snapshotA, resolveMarkdownSnapshot(grownA, isStreaming = true, syncParsed = null, asyncSnapshot = snapshotA))
        assertNull(resolveMarkdownSnapshot(grownA, isStreaming = false, syncParsed = null, asyncSnapshot = snapshotA))

        // Parse failure cleared asyncSnapshot -> returns null (plain text fallback).
        assertNull(resolveMarkdownSnapshot(branchB, isStreaming = false, syncParsed = null, asyncSnapshot = null))

        // Sync parse result always wins with exact source pairing.
        val parsedB = parseMarkdown(branchB)
        val resolvedSync = resolveMarkdownSnapshot(branchB, isStreaming = false, syncParsed = parsedB, asyncSnapshot = snapshotA)
        assertNotNull(resolvedSync)
        assertEquals(branchB, resolvedSync!!.source)
        assertEquals(parsedB, resolvedSync.result)
    }

    @Test
    fun `patch-14 resetSession clears loadedFileKey, autoSavePause, baseline, and bound disk draft`() {
        val draftDir = tmp.newFolder("editor-drafts")
        val store = WorkspaceEditorDraftStore(draftDir)
        val vm = WorkspaceEditorDraftViewModel().apply { draftStore = store }
        val fileKey = "ws1:FILES:ref.md"
        val token = store.save(
            fileKey = fileKey,
            text = "dirty edit",
            selStart = 0,
            selEnd = 5,
            existingToken = null,
            originalText = "clean disk",
            revision = "rev1",
            openedText = "clean disk",
        )!!
        vm.adoptRestoredDraft(
            text = "dirty edit",
            selStart = 0,
            selEnd = 5,
            token = token,
            fileKey = fileKey,
            originalText = "clean disk",
            revision = "rev1",
            openedText = "clean disk",
        )
        vm.autoSavePause = WorkspaceEditorAutoSavePause.CONFLICT
        val epochBefore = vm.revisionEpoch
        assertTrue(vm.hasLiveDraft(fileKey))
        assertTrue(store.hasDraft(token))

        vm.resetSession()

        assertFalse("resetSession must clear loadedFileKey so reopening file reloads from disk", vm.hasLiveDraft(fileKey))
        assertNull(vm.loadedFileKey)
        assertNull(vm.autoSavePause)
        assertNull(vm.originalText)
        assertNull(vm.baselineRevision)
        assertNull(vm.openedText)
        assertNull(vm.draftToken)
        assertFalse("resetSession must delete persisted draft file", store.hasDraft(token))
        assertTrue("resetSession must increment revisionEpoch", vm.revisionEpoch > epochBefore)
    }
}
