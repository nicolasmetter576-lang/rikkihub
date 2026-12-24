package me.rerere.rikkihub.ui.components.message

import me.rerere.ai.ui.CodexReceipt
import me.rerere.ai.ui.IMAGE_STAGE_PENDING
import me.rerere.ai.ui.IMAGE_STAGE_PREVIEW
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.imageStageMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMessageImageUiTest {
    @Test
    fun `tablet attachment falls back while streaming or for temporary image previews`() {
        val persistedImage = UIMessagePart.Image("file:///data/user/0/app/files/upload/final.png")
        val previewImage = UIMessagePart.Image(
            "data:image/png;base64,UA==",
            metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW),
        )
        val pendingImage = UIMessagePart.Image(
            "data:image/png;base64,",
            metadata = imageStageMetadata(IMAGE_STAGE_PENDING),
        )

        assertFalse(canOpenTabletAttachment(loading = true, part = persistedImage))
        assertFalse(canOpenTabletAttachment(loading = true, part = previewImage))
        assertFalse(canOpenTabletAttachment(loading = false, part = previewImage))
        assertFalse(canOpenTabletAttachment(loading = false, part = pendingImage))
        assertTrue(canOpenTabletAttachment(loading = false, part = persistedImage))
    }

    @Test
    fun `codex requested details include image auto effort badge only when active`() {
        val base = CodexReceipt(
            account = "acc-1",
            model = "gpt-6.3-astra",
            effort = "high",
            fast = true,
            transport = "http",
            fallback = null,
            imageAutoEffort = false,
        )
        assertEquals(
            listOf("gpt-6.3-astra", "high", "Fast", "http"),
            codexRequestedLineParts(base, "生图自动强度"),
        )

        val autoEffort = base.copy(effort = null, fast = false, imageAutoEffort = true)
        assertEquals(
            listOf("gpt-6.3-astra", "生图自动强度", "http"),
            codexRequestedLineParts(autoEffort, "生图自动强度"),
        )
    }
}
