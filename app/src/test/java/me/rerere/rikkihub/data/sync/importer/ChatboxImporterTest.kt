package me.rerere.rikkihub.data.sync.importer

import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.model.Conversation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executor
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

class ChatboxImporterTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `imports backup v2 providers resources and message forks`() = runBlocking {
        val backup = temporaryFolder.newFile("chatbox.zip")
        val imageBytes = byteArrayOf(1, 2, 3, 4)
        ZipOutputStream(backup.outputStream()).use { zip ->
            zip.writeEntry(
                "manifest.json",
                """
                {
                  "format": "chatbox-backup",
                  "formatVersion": 2,
                  "data": {"settings": {"path": "settings.json"}},
                  "sessions": [{
                    "id": "test-session",
                    "path": "sessions/test-session/session.json",
                    "meta": {"name": "Manifest title", "createdAt": 1000, "starred": true}
                  }],
                  "resources": [{
                    "id": "resource-1",
                    "path": "sessions/test-session/resources/resource-1.png",
                    "mimeType": "image/png",
                    "kind": "image",
                    "originalStorageKeys": ["picture:test"]
                  }]
                }
                """.trimIndent().encodeToByteArray(),
            )
            zip.writeEntry(
                "settings.json",
                """
                {
                  "providers": {
                    "deepseek": {
                      "apiKey": "test-key",
                      "models": [{
                        "modelId": "deepseek-test",
                        "nickname": "DeepSeek Test",
                        "capabilities": ["vision", "tool_use", "reasoning"]
                      }]
                    }
                  }
                }
                """.trimIndent().encodeToByteArray(),
            )
            zip.writeEntry(
                "sessions/test-session/session.json",
                """
                {
                  "id": "test-session",
                  "name": "Session name",
                  "threadName": "Thread title",
                  "settings": {"provider": "deepseek", "modelId": "deepseek-test"},
                  "messages": [
                    {"id": "system", "role": "system", "contentParts": [{"type": "text", "text": "Be helpful"}]},
                    {"id": "user", "role": "user", "timestamp": 2000, "contentParts": [
                      {"type": "text", "text": "Describe this"},
                      {"type": "image", "storageKey": "picture:test"}
                    ]},
                    {"id": "current", "role": "assistant", "timestamp": 3000, "aiProvider": "deepseek", "contentParts": [
                      {"type": "text", "text": "Current answer"}
                    ]}
                  ],
                  "messageForksHash": {
                    "user": {
                      "position": 1,
                      "lists": [
                        {"id": "old-fork", "messages": [{"id": "alternative", "role": "assistant", "timestamp": 2500, "contentParts": [{"type": "text", "text": "Alternative answer"}]}]},
                        {"id": "current-fork", "messages": []}
                      ]
                    }
                  }
                }
                """.trimIndent().encodeToByteArray(),
            )
            zip.writeEntry("sessions/test-session/resources/resource-1.png", imageBytes)
        }

        var importedConversation: Conversation? = null
        var savedImage: ChatboxImageResource? = null
        val result = ChatboxImporter.importStreaming(
            file = backup,
            assistantId = Uuid.random(),
            providers = emptyList(),
            saveImage = { resource ->
                savedImage = resource
                "file:///imported/resource-1.png"
            },
            onConversation = { importedConversation = it },
        )

        assertEquals(1, result.providers.size)
        assertEquals(1, result.parsedConversations)
        assertEquals(1, result.importedImageParts)
        assertEquals(0, result.skippedImageParts)
        assertArrayEquals(imageBytes, savedImage?.bytes)

        val conversation = assertNotNull(importedConversation).let { importedConversation!! }
        assertEquals("Thread title", conversation.title)
        assertEquals("Be helpful", conversation.customSystemPrompt)
        assertTrue(conversation.isPinned)
        assertEquals(2, conversation.messageNodes.size)
        assertTrue(conversation.messageNodes[0].messages.single().parts[1] is UIMessagePart.Image)

        val assistantNode = conversation.messageNodes[1]
        assertEquals(2, assistantNode.messages.size)
        assertEquals(1, assistantNode.selectIndex)
        assertEquals("Alternative answer", (assistantNode.messages[0].parts.single() as UIMessagePart.Text).text)
        assertEquals("Current answer", (assistantNode.currentMessage.parts.single() as UIMessagePart.Text).text)
        assertNotNull(assistantNode.currentMessage.modelId)
    }

    @Test
    fun `rolls back transaction and deletes created image files when later session json is corrupt`() = runBlocking {
        val backup = temporaryFolder.newFile("chatbox_corrupt.zip")
        val uploadDir = temporaryFolder.newFolder("uploads")
        ZipOutputStream(backup.outputStream()).use { zip ->
            zip.writeEntry(
                "manifest.json",
                """
                {
                  "format": "chatbox-backup",
                  "formatVersion": 2,
                  "sessions": [
                    {"id": "good-session", "path": "sessions/good/session.json"},
                    {"id": "bad-session", "path": "sessions/bad/session.json"}
                  ],
                  "resources": [{
                    "id": "res-1",
                    "path": "sessions/good/resources/pic.png",
                    "mimeType": "image/png",
                    "kind": "image",
                    "originalStorageKeys": ["picture:good"]
                  }]
                }
                """.trimIndent().encodeToByteArray(),
            )
            zip.writeEntry(
                "sessions/good/session.json",
                """
                {
                  "id": "good-session",
                  "name": "Good Session",
                  "messages": [{
                    "id": "u1",
                    "role": "user",
                    "timestamp": 1000,
                    "contentParts": [
                      {"type": "text", "text": "Here is an image"},
                      {"type": "image", "storageKey": "picture:good"}
                    ]
                  }]
                }
                """.trimIndent().encodeToByteArray(),
            )
            zip.writeEntry("sessions/good/resources/pic.png", byteArrayOf(9, 8, 7, 6))
            zip.writeEntry("sessions/bad/session.json", """{"id": "bad-session", "messages": [""".encodeToByteArray())
        }

        val durableConversations = mutableListOf<Conversation>()
        val stagedConversations = mutableListOf<Conversation>()
        val fakeDb = RollbackTrackingDatabase(
            onBegin = { stagedConversations.clear(); stagedConversations.addAll(durableConversations) },
            onCommit = { durableConversations.clear(); durableConversations.addAll(stagedConversations) },
            onRollback = { stagedConversations.clear() },
        )

        var createdImageFile: File? = null
        try {
            ChatboxImporter.importStreaming(
                file = backup,
                assistantId = Uuid.random(),
                providers = emptyList(),
                saveImage = { resource ->
                    val target = File(uploadDir, "imported_${resource.fileName}").apply {
                        writeBytes(resource.bytes)
                    }
                    createdImageFile = target
                    target.toURI().toString()
                },
                database = fakeDb,
                onConversation = { conversation ->
                    stagedConversations += conversation
                },
            )
            fail("Expected corrupt session.json to fail streaming import")
        } catch (_: SerializationException) {
            // Expected from Json.decodeFromStream
        }

        assertEquals(1, fakeDb.beginCount)
        assertEquals(0, fakeDb.commitCount)
        assertTrue(fakeDb.rolledBack)
        assertTrue("Transaction rollback must leave zero durable conversations", durableConversations.isEmpty())
        assertNotNull("Session 1 image should have been written before failure", createdImageFile)
        assertFalse("Newly written image file must be cleaned up on rollback", createdImageFile!!.exists())
    }

    private fun ZipOutputStream.writeEntry(path: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(path))
        write(bytes)
        closeEntry()
    }

    private class RollbackTrackingDatabase(
        private val onBegin: () -> Unit,
        private val onCommit: () -> Unit,
        private val onRollback: () -> Unit,
    ) : AppDatabase() {
        private val directExecutor = Executor { it.run() }
        private var depth = 0
        private var txSucceeded = false

        var beginCount = 0
            private set
        var commitCount = 0
            private set
        var rolledBack = false
            private set

        override val transactionExecutor: Executor get() = directExecutor

        @Suppress("OVERRIDE_DEPRECATION")
        override fun beginTransaction() {
            if (depth == 0) {
                beginCount++
                txSucceeded = false
                onBegin()
            }
            depth++
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun setTransactionSuccessful() {
            if (depth == 1) {
                txSucceeded = true
            }
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun endTransaction() {
            depth--
            if (depth == 0) {
                if (txSucceeded) {
                    commitCount++
                    onCommit()
                } else {
                    rolledBack = true
                    onRollback()
                }
            }
        }

        override fun inTransaction(): Boolean = depth > 0
        override fun clearAllTables() = Unit
        override fun createInvalidationTracker(): InvalidationTracker =
            InvalidationTracker(this, emptyMap(), emptyMap(), "conversationentity")
        override val openHelper: SupportSQLiteOpenHelper get() = error("unused")
        override fun conversationDao() = error("unused")
        override fun memoryDao() = error("unused")
        override fun memoryConsolidationDao() = error("unused")
        override fun genMediaDao() = error("unused")
        override fun messageNodeDao() = error("unused")
        override fun managedFileDao() = error("unused")
        override fun noteDao() = error("unused")
        override fun favoriteDao() = error("unused")
        override fun workspaceDao() = error("unused")
        override fun workspaceDeviceMountDao() = error("unused")
        override fun workspaceRemoteConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO = error("unused")
        override fun workspaceSandboxConfigDao(): me.rerere.rikkihub.data.db.dao.WorkspaceSandboxConfigDAO = error("unused")
        override fun subagentPresetLibraryDao() = error("unused")
        override fun folderDao() = error("unused")
        override fun operationReceiptDao() = error("unused")
        override fun attachmentRetentionDao() = error("unused")
        override fun translationHistoryDao() = error("unused")
        override fun mediaCreationDao() = error("unused")
        override fun characterDao() = error("unused")
        override fun usageRecordDao() = error("unused")
        override fun lanSyncDao() = error("unused")
        override fun boardDao() = error("unused")
        override fun codexDialogDao(): me.rerere.rikkihub.data.codex.CodexDialogDao = error("unused")
        override fun boardStewardDao() = error("unused")
        override fun workDao() = error("unused")
        override fun distillDao() = error("unused")
    }
}
