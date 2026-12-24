package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ImageOverLimit
import me.rerere.ai.util.ImageSendSetting
import me.rerere.rikkihub.web.ForbiddenException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.uuid.Uuid

class DesktopDraftAndFileStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun draftsIncludingReadingPositionsAndHandoffPersistAcrossReopen() = runBlocking {
        val dataDir = tempFolder.newFolder("drafts-persist").toPath()
        val db1 = DesktopDatabase(dataDir)
        try {
            val draftStore = DesktopDraftStore(db1)
            draftStore.batchSync(
                upserts = listOf(
                    DraftUpsert(
                        scope = DesktopDraftScopes.DRAFTS,
                        key = "conv-1",
                        payload = buildJsonObject {
                            put("text", "未发草稿内容")
                            put("parts", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "image")
                                    put("url", "/api/files/path/upload/sample-1.webp")
                                })
                            })
                        },
                    ),
                    DraftUpsert(
                        scope = DesktopDraftScopes.EDITORS,
                        key = "conv-1",
                        payload = buildJsonObject { put("messageId", "msg-1") },
                    ),
                    DraftUpsert(
                        scope = DesktopDraftScopes.HOME_DRAFT_KEYS,
                        key = DEFAULT_DESKTOP_ASSISTANT_ID.toString(),
                        payload = JsonPrimitive("home:1"),
                    ),
                    DraftUpsert(
                        scope = DesktopDraftScopes.FIRST_SENDS,
                        key = "fs-1",
                        payload = buildJsonObject { put("assistantId", DEFAULT_DESKTOP_ASSISTANT_ID.toString()) },
                    ),
                    DraftUpsert(
                        scope = DesktopDraftScopes.DRAFT_POSITIONS,
                        key = "conv-1",
                        payload = buildJsonObject {
                            put("start", 3)
                            put("end", 3)
                            put("offset", 12)
                        },
                    ),
                    DraftUpsert(
                        scope = DesktopDraftScopes.READING_POSITIONS,
                        key = "conv-1",
                        payload = buildJsonObject {
                            put("anchorId", "node-42")
                            put("offset", 128)
                        },
                    ),
                    DraftUpsert(
                        scope = DesktopDraftScopes.HANDOFF,
                        key = "handoff-1",
                        payload = buildJsonObject {
                            put("text", "交接草稿")
                            put("url", "file:///tmp/demo/files/upload/sample-2.png")
                        },
                    ),
                ),
                deletes = emptyList(),
            )

            val refs = draftStore.referencedUploadPaths()
            assertEquals(setOf("upload/sample-1.webp", "upload/sample-2.png"), refs)
        } finally {
            db1.walCheckpointAndClose()
        }

        // Reopen and verify all 6 scopes + handoff restored intact
        val db2 = DesktopDatabase(dataDir)
        try {
            val draftStore2 = DesktopDraftStore(db2)
            val snapshot = draftStore2.loadAll()
            assertEquals("未发草稿内容", snapshot.drafts["conv-1"]?.jsonObject?.get("text")?.jsonPrimitive?.content)
            assertEquals("msg-1", snapshot.editors["conv-1"]?.jsonObject?.get("messageId")?.jsonPrimitive?.content)
            assertEquals("home:1", snapshot.homeDraftKeys[DEFAULT_DESKTOP_ASSISTANT_ID.toString()]?.jsonPrimitive?.content)
            assertNotNull(snapshot.firstSends["fs-1"])
            assertEquals(12, snapshot.draftPositions["conv-1"]?.jsonObject?.get("offset")?.jsonPrimitive?.int)
            assertEquals("node-42", snapshot.readingPositions["conv-1"]?.jsonObject?.get("anchorId")?.jsonPrimitive?.content)
            assertEquals(128, snapshot.readingPositions["conv-1"]?.jsonObject?.get("offset")?.jsonPrimitive?.int)
            assertEquals("交接草稿", snapshot.handoff["handoff-1"]?.jsonObject?.get("text")?.jsonPrimitive?.content)

            assertTrue(draftStore2.delete(DesktopDraftScopes.READING_POSITIONS, "conv-1"))
            assertFalse(draftStore2.delete(DesktopDraftScopes.READING_POSITIONS, "conv-1"))
            assertTrue(draftStore2.loadAll().readingPositions.isEmpty())
        } finally {
            db2.walCheckpointAndClose()
        }
    }

    @Test
    fun webpProbeChineseFileNameTraversalGuardAndDraftAttachmentProtection() = runBlocking {
        val dataDir = tempFolder.newFolder("files-store").toPath()
        var clock = 1_000_000L
        val db = DesktopDatabase(dataDir)
        try {
            val identityStore = DesktopIdentityStore(dataDir)
            val fts = DesktopFtsIndex(db)
            val convStore = DesktopConversationStore(db, identityStore, fts, nowMillis = { clock })
            val draftStore = DesktopDraftStore(db, nowMillis = { clock })
            val fileStore = DesktopFileStore(
                database = db,
                dataDir = dataDir,
                conversationReferencedPaths = convStore::referencedUploadRelativePaths,
                conversationReferencedIds = convStore::referencedUploadIds,
                draftReferencedPaths = draftStore::referencedUploadPaths,
                draftReferencedIds = draftStore::referencedUploadIds,
                nowMillis = { clock },
            )

            // 1. Upload valid RIFF WebP (VP8L 320x240) with Chinese display name
            val webpBytes = buildSyntheticVp8lWebp(width = 320, height = 240)
            val uploadedWebp = fileStore.saveUploadBytes(
                bytes = webpBytes,
                displayName = "测试截图_星河.webp",
                mimeType = "image/webp",
                imageSend = ImageSendSetting(),
            )
            assertEquals("测试截图_星河.webp", uploadedWebp.entity.displayName)
            assertEquals("image/webp", uploadedWebp.entity.mimeType)
            assertEquals(64, uploadedWebp.entity.sha256.length)
            assertTrue(uploadedWebp.url.startsWith("file:///"))
            assertTrue(uploadedWebp.url.contains("/files/upload/"))
            val webpImage = uploadedWebp.image
            assertNotNull("WebP dimensions should be probed cleanly", webpImage)
            assertNotNull(webpImage!!.send)
            assertNull(webpImage.before) // 320x240 is under default limits

            // Verify resolveById & resolveByRelativePath work
            val (resolvedEntity, resolvedFile) = fileStore.resolveById(uploadedWebp.entity.id)!!
            assertEquals(uploadedWebp.entity.relativePath, resolvedEntity.relativePath)
            assertTrue(resolvedFile.isFile)
            val (_, resolvedByRel) = fileStore.resolveByRelativePath(uploadedWebp.entity.relativePath)
            assertEquals(resolvedFile.canonicalPath, resolvedByRel.canonicalPath)

            // 2. Upload over-limit PNG to verify ImageSendSetting overLimit ASK computes before + after facts
            val pngBytes = buildPngBytes(width = 200, height = 100)
            val overLimitSetting = ImageSendSetting(maxEdge = 64, overLimit = ImageOverLimit.ASK)
            val uploadedPng = fileStore.saveUploadBytes(
                bytes = pngBytes,
                displayName = "大图.png",
                mimeType = "image/png",
                imageSend = overLimitSetting,
            )
            val pngImage = uploadedPng.image
            assertNotNull(pngImage)
            assertNull("ASK over-limit leaves send=null for user choice", pngImage!!.send)
            assertEquals(200, pngImage.before!!.width)
            assertEquals(100, pngImage.before.height)
            assertNotNull(pngImage.after)

            // 3. Path traversal & symlink escapes must be blocked
            val traversalPaths = listOf(
                "../desktop.db",
                "/etc/passwd",
                "upload/../../desktop.db",
                "identity/private.pkcs8",
                "upload/.hidden",
            )
            for (bad in traversalPaths) {
                var blocked = false
                try {
                    fileStore.resolveByRelativePath(bad)
                } catch (_: ForbiddenException) {
                    blocked = true
                }
                assertTrue("Expected ForbiddenException for path: $bad", blocked)
            }

            // Symlink escape inside upload/ pointing outside filesDir
            val outsideFile = tempFolder.newFile("outside-secret.txt")
            outsideFile.writeText("do not read")
            val linkPath = fileStore.uploadDir.toPath().resolve("escape-link.txt")
            Files.createSymbolicLink(linkPath, outsideFile.toPath())
            var symlinkBlocked = false
            try {
                fileStore.resolveByRelativePath("upload/escape-link.txt")
            } catch (_: ForbiddenException) {
                symlinkBlocked = true
            }
            assertTrue("Expected symlink escape to be rejected", symlinkBlocked)

            // 4. Draft reference protects attachment from physical deletion
            draftStore.batchSync(
                upserts = listOf(
                    DraftUpsert(
                        scope = DesktopDraftScopes.DRAFTS,
                        key = "draft-with-webp",
                        payload = buildJsonObject {
                            put("text", "看图")
                            put("parts", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "image")
                                    put("url", uploadedWebp.url)
                                })
                            })
                        },
                    ),
                ),
                deletes = emptyList(),
            )

            // Renew lease for draft owner
            val renewed = fileStore.renewLeases(listOf(uploadedWebp.url), owner = "tab-1")
            assertEquals(listOf(uploadedWebp.entity.id), renewed.renewedIds)
            assertTrue(renewed.rejected.isEmpty())

            // Attempt DELETE /api/files/{id} while still referenced by draft -> deferred to retention, file KEPT!
            val delWhileInDraft = fileStore.deleteFile(uploadedWebp.entity.id)
            assertTrue(delWhileInDraft is DesktopDeleteFileResult.DeferredRetention)
            assertTrue("File referenced by draft must NOT be physically deleted", uploadedWebp.file.exists())
            assertTrue(uploadedWebp.entity.relativePath in fileStore.listRetentionEntries())

            // Advance clock past 24h retention + lease expiry, while STILL in desktop_drafts -> sweep MUST NOT delete!
            clock += DesktopFileStore.RELEASE_RETENTION_MILLIS + 60_000L
            assertEquals(0, fileStore.sweepExpiredRetention())
            assertTrue("File still in desktop_drafts must survive retention sweep", uploadedWebp.file.exists())

            // Also test active conversation reference protection
            val convId = Uuid.random()
            convStore.appendUserMessage(
                conversationId = convId,
                assistantId = DEFAULT_DESKTOP_ASSISTANT_ID,
                message = UIMessage(
                    role = me.rerere.ai.core.MessageRole.USER,
                    parts = listOf(UIMessagePart.Image(url = uploadedWebp.url)),
                ),
            )
            // Remove from draft, but still referenced by active conversation -> sweep STILL keeps it!
            draftStore.delete(DesktopDraftScopes.DRAFTS, "draft-with-webp")
            assertEquals(0, fileStore.sweepExpiredRetention())
            assertTrue("File referenced by active conversation must survive sweep", uploadedWebp.file.exists())

            // Soft-delete conversation -> now unreferenced and past retention -> sweep deletes cleanly!
            convStore.softDeleteConversation(convId)
            assertEquals(1, fileStore.sweepExpiredRetention())
            assertFalse("Unreferenced expired file should be deleted by sweep", uploadedWebp.file.exists())
            assertNull(fileStore.resolveById(uploadedWebp.entity.id))

            // 5. Completely unreferenced file deletes immediately
            val delUnreferenced = fileStore.deleteFile(uploadedPng.entity.id)
            assertTrue(delUnreferenced is DesktopDeleteFileResult.Deleted)
            assertFalse(uploadedPng.file.exists())
        } finally {
            db.walCheckpointAndClose()
        }
    }

    /** Builds a minimal valid RIFF WEBP VP8L lossless header with the specified dimensions. */
    private fun buildSyntheticVp8lWebp(width: Int, height: Int): ByteArray {
        val w = (width - 1) and 0x3FFF
        val h = (height - 1) and 0x3FFF
        val packed = w or (h shl 14)
        val out = ByteArray(25)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        val riffSize = out.size - 8
        out[4] = (riffSize and 0xFF).toByte()
        out[5] = ((riffSize ushr 8) and 0xFF).toByte()
        out[6] = ((riffSize ushr 16) and 0xFF).toByte()
        out[7] = ((riffSize ushr 24) and 0xFF).toByte()
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "VP8L".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        out[16] = 5 // chunk payload size
        out[20] = 0x2F // VP8L signature byte
        out[21] = (packed and 0xFF).toByte()
        out[22] = ((packed ushr 8) and 0xFF).toByte()
        out[23] = ((packed ushr 16) and 0xFF).toByte()
        out[24] = ((packed ushr 24) and 0xFF).toByte()
        return out
    }

    private fun buildPngBytes(width: Int, height: Int): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color(0x33, 0x66, 0x99)
            g.fillRect(0, 0, width, height)
        } finally {
            g.dispose()
        }
        val baos = ByteArrayOutputStream()
        ImageIO.write(img, "png", baos)
        return baos.toByteArray()
    }
}
