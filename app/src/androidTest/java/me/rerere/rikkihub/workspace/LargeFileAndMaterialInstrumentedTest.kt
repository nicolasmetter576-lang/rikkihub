package me.rerere.rikkihub.workspace

import android.graphics.Bitmap
import androidx.core.net.toFile
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import me.rerere.rikkihub.ui.pages.chat.ChatDraft
import me.rerere.rikkihub.ui.pages.chat.ChatDraftStore
import me.rerere.rikkihub.ui.pages.chat.draftOwner
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.repository.ConversationRepository
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkihub.ui.pages.chat.MaterialRecipient
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.ai.tools.WorkerWorkspaceTools
import me.rerere.rikkihub.data.ai.tools.specialistReadIds
import me.rerere.rikkihub.data.ai.tools.forSubagent
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeImageRequest
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeImageVault
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeImageVaultElement
import me.rerere.rikkihub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkihub.data.ai.tools.withWorkspaceSubagentTools
import me.rerere.rikkihub.data.ai.tools.WorkspaceGateToolRunner
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkArchive
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.CompanionMaterials
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabaseFactory
import me.rerere.rikkihub.data.db.entity.BoardStewardEntity
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.freehand.FreehandBashExecutor
import me.rerere.rikkihub.data.freehand.FreehandTranscript
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.pages.chat.prepareMaterial
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.RandomAccessFile
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class LargeFileAndMaterialInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val koin = GlobalContext.get()

    @Test
    fun freehandLargeUploadAndEditedTranscriptKeepAllReceiptsAndNineImagesAcrossReopen() = runBlocking {
        val repo = koin.get<WorkspaceRepository>()
        val workspace = repo.create("freehand-large-${Uuid.random()}", mode = WorkspaceMode.FREEHAND)
        val owner = Assistant(workspaceId = Uuid.parse(workspace.id))
        val chat = Conversation(assistantId = owner.id, messageNodes = emptyList())
        val model = Model(modelId = "test", abilities = listOf(ModelAbility.TOOL),
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
        val root = context.cacheDir.resolve("freehand-${chat.id}").apply { mkdirs() }
        val upload = koin.get<FilesManager>().uploadDir().apply { mkdirs() }
        val file = upload.resolve("${chat.id}.txt")
        suspend fun executor() = FreehandBashExecutor.create(root, upload, repo, workspace, chat, model, owner)
        val runtime = executor()
        try {
            val body = "正文🌕".repeat(850_000)
            file.writeText(body)
            assertEquals(8_500_000L, file.length())
            val document = UIMessagePart.Document(file.toUri().toString(), file.name, "text/plain")
            val prior = listOf(
                UIMessagePart.Tool("1", "bash", """{"command":"true"}""", listOf(UIMessagePart.Text("first"))),
                UIMessagePart.Tool("1", "coordinate", """{"action":"ask"}""", listOf(UIMessagePart.Text("second"))),
            )
            val history = listOf(UIMessage.user("old-draft"), UIMessage(role = MessageRole.ASSISTANT, parts = prior),
                UIMessage(role = MessageRole.USER, parts = listOf(document)))
            val projected = runtime.project(history, "bash")
            assertTrue((projected.last().parts.single() as UIMessagePart.Text).text.endsWith(body))
            val files = checkNotNull(repo.localFilesDir(workspace.id))
            repeat(9) { n -> createImage(files.resolve("$n.png"), if (n == 8) 21L * 1024 * 1024 else 0L) }
            val canRun = repo.freehandCommandAvailable(workspace, null, null)
            val transcript = runtime.store.exchange.resolve("transcript.json")
            val staged = if (canRun) {
                runtime.beginBatch(history, "bash")
                val args = buildJsonObject { put("command", "printf hello") }
                val command = UIMessagePart.Tool("run", "bash", args.toString())
                val execution = ToolExecutionContext("run", {}, persistCheckpointCallback = { update ->
                    assertTrue(update(command).startedAt != null)
                })
                val receipt = runtime.execute(workspace.id, args, execution).single() as UIMessagePart.Text
                assertEquals("hello", JsonInstant.parseToJsonElement(receipt.text).jsonObject.getValue("stdout").jsonPrimitive.content)
                null
            } else {
                runtime.store.exchange.mkdirs()
                FreehandTranscript(projected).also { copy -> transcript.outputStream().use(copy::writeTo) }
            }
            assertTrue(transcript.length() > file.length())
            RandomAccessFile(transcript, "rw").use { data ->
                val head = ByteArray(1024).also(data::readFully).toString(Charsets.ISO_8859_1)
                val start = head.indexOf("old-draft")
                assertTrue(start >= 0)
                data.seek(start.toLong())
                data.writeBytes("new-draft")
                val tail = data.length() - 1024
                data.seek(tail)
                val end = ByteArray(1024).also(data::readFully).toString(Charsets.ISO_8859_1).lastIndexOf(']')
                assertTrue(end > 0)
                data.seek(tail + end)
                repeat(9) { data.writeBytes(""",{"type":"image","path":"/workspace/$it.png"}""") }
                data.writeBytes("]}")
                data.setLength(data.filePointer)
            }
            if (staged == null) {
                assertEquals(null, runtime.finishBatch(1))
            } else {
                val edit = staged.parse(transcript::inputStream, true) { path ->
                    runtime.store.saveImage { stream -> files.resolve(path.substringAfterLast('/')).inputStream().use { it.copyTo(stream) } }
                }
                runtime.store.propose(history, checkNotNull(edit))
            }
            runtime.store.accept()
            runtime.close()
            val reopened = executor()
            try {
                val result = reopened.store.project(history)
                assertEquals("new-draft", result.first().toText())
                assertEquals(prior, result[1].getTools())
                assertTrue((result[2].parts.single() as UIMessagePart.Text).text.endsWith(body))
                val images = result.flatMap { it.parts }.filterIsInstance<UIMessagePart.Image>()
                assertEquals(9, images.size)
                assertEquals(21L * 1024 * 1024, images.last().url.toUri().toFile().length())
            } finally {
                reopened.close()
            }
        } finally {
            runtime.close()
            file.delete()
            root.deleteRecursively()
            repo.delete(workspace.id)
        }
    }

    @Test
    fun modelWritesReadsAndEditsBeyondEightMiB() = runBlocking {
        val repo = koin.get<WorkspaceRepository>()
        val workspace = repo.create("limit-${Uuid.random()}", linuxRuntimeIdOverride = null)
        try {
            val tools = createWorkspaceTools(workspace.id, repo).associateBy { it.name }
            val path = "/workspace/long.md"
            val prefix = "a".repeat(9 * 1024 * 1024)
            val file = File(context.filesDir, "workspaces/${workspace.root}/files/long.md")
            tools.getValue(BuiltinToolIds.WORKSPACE_WRITE_FILE).execute(buildJsonObject {
                put("path", path)
                put("text", prefix + "末尾🎯")
            })
            assertEquals(prefix.length + 10L, file.length())
            val output = tools.getValue(BuiltinToolIds.WORKSPACE_READ_FILE).execute(buildJsonObject {
                put("path", path)
                put("offset", prefix.length)
            }).single() as UIMessagePart.Text
            val page = JsonInstant.parseToJsonElement(output.text).jsonObject
            assertEquals("末尾🎯", page.getValue("text").jsonPrimitive.content)
            assertEquals("false", page.getValue("hasMore").jsonPrimitive.content)
            val edit = tools.getValue(BuiltinToolIds.WORKSPACE_EDIT_FILE).execute(buildJsonObject {
                put("path", path)
                put("old_text", "末尾🎯")
                put("new_text", "已改")
            })
            val preview = requireNotNull(edit.single().metadataAs<DiffMetadata>()?.diff)
            assertTrue(preview.contains("末尾🎯") && preview.contains("已改") && preview.length < 20_000)
            assertTrue(file.readText() == prefix + "已改")
        } finally {
            repo.delete(workspace.id)
        }
    }

    @Test
    fun workspaceImageLargerThanEightMiBIsDeliveredUnchanged() = runBlocking {
        val repo = koin.get<WorkspaceRepository>()
        val workspace = repo.create("image-${Uuid.random()}", linuxRuntimeIdOverride = null)
        try {
            val source = File(context.filesDir, "workspaces/${workspace.root}/files/image.png")
            createImage(source, 9L * 1024 * 1024)
            val read = createWorkspaceTools(workspace.id, repo).single { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }
            val image = read.execute(buildJsonObject { put("path", "/workspace/image.png") })
                .filterIsInstance<UIMessagePart.Image>().single()
            try {
                assertTrue(source.readBytes().contentEquals(image.url.toUri().toFile().readBytes()))
            } finally {
                koin.get<FilesManager>().deleteChatFiles(listOf(image.url.toUri()))
            }
        } finally {
            repo.delete(workspace.id)
        }
    }

    @Test
    fun codemodeReturnsNineSelectedImagesBeyondTheOldTotal() = runBlocking {
        val repo = koin.get<WorkspaceRepository>()
        val files = koin.get<FilesManager>()
        val workspace = repo.create("staged-${Uuid.random()}", linuxRuntimeIdOverride = null)
        val vault = CodemodeImageVault(workspace.id, context.cacheDir, files)
        try {
            val root = File(context.filesDir, "workspaces/${workspace.root}/files")
            createImage(root.resolve("large.png"), 9L * 1024 * 1024)
            createImage(root.resolve("small.png"), 0L)
            val read = createWorkspaceTools(workspace.id, repo).single { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }
            withContext(CodemodeImageVaultElement(vault)) {
                repeat(9) { index ->
                    val name = if (index < 2) "large.png" else "small.png"
                    val output = read.execute(buildJsonObject { put("path", "/workspace/$name") }).single() as UIMessagePart.Text
                    val ref = JsonInstant.parseToJsonElement(output.text).jsonObject.getValue("imageRef").jsonPrimitive.content
                    assertTrue(vault.acceptRequest(CodemodeImageRequest(ref = ref)))
                }
            }
            val uris = vault.commitAndCleanup().map { it.url.toUri() }
            try {
                assertEquals(9, uris.size)
                assertTrue(uris.take(2).all { it.toFile().length() == 9L * 1024 * 1024 })
            } finally {
                files.deleteChatFiles(uris)
            }
        } finally {
            vault.discardAll()
            repo.delete(workspace.id)
        }
    }

    @Test
    fun textSurvivesTheFormerHalfMiBBoundary() = runBlocking {
        val files = koin.get<FilesManager>()
        val document = files.uploadDir().apply { mkdirs() }.resolve("${Uuid.random()}.txt")
        val part = UIMessagePart.Document(url = document.toUri().toString(), fileName = document.name, mime = "text/plain")
        try {
            for (bytes in listOf(524_287, 524_288, 524_289, 1_048_576)) {
                val expected = "x".repeat(bytes - 7) + "文🎯"
                document.writeText(expected)
                assertEquals(bytes.toLong(), document.length())
                assertTrue("UTF-8 bytes=$bytes", files.prepareMaterial(listOf(part)).documents == document.name + "\n" + expected)
            }
        } finally {
            document.delete()
        }
    }

    @Test
    fun queuedOriginalsVerifyOwnershipAndKeepOtherItemsReadableWhenOneBlockIsMissing() = runBlocking {
        val store = koin.get<SettingsStore>()
        val owner = store.settingsFlow.value.assistants.first()
        val chat = Conversation(
            assistantId = owner.id, messageNodes = emptyList(),
            collaborationOverride = CollaborationConfig(mode = CollaborationMode.TRINE),
        )
        val key = chat.id.toString()
        val name = "queued-$key"
        val db = AppDatabaseFactory.create(context, name, initFts = false)
        val scope = AppScope()
        try {
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at, assistant_id) VALUES (?, 'test', '[]', 1, 1, ?)",
                arrayOf(key, owner.id.toString()),
            )
            val dao = db.boardStewardDao()
            val ledger = WorkLedger(db)
            val engine = CompanionEngine(context.filesDir, store, dao, koin.get(), koin.get(), koin.get(), koin.get(),
                scope, mainChat = { chat }, workLedger = ledger)
            val route = checkNotNull(engine.route(chat))
            val source = CompanionEngine.Source.DIRECT_ROUTE.name
            val legacy = BoardStewardInboxEntity(Uuid.random().toString(), key, source,
                "旧稿🌕".repeat(220_000), 1, route.encodeDestination())
            dao.insertInbox(legacy)
            val originals = listOf("甲", "乙").mapIndexed { index, label ->
                val text = label.repeat(639) + "🎯" + "完整原文".repeat(40_000)
                val row = legacy.copy(id = Uuid.random().toString(), createdAt = index + 2L, text = text)
                ledger.enqueue(WorkLedger.Spec(key, key, "companion", text, id = row.id), "inbox:${row.id}", inbox = row)
                row
            }
            val queued = dao.getInbox(key)
            assertEquals(3, queued.size)
            val first = queued[1]
            val second = queued[2]
            assertEquals(639, first.text.length)
            val archive = WorkArchive(db)
            val orphan = archive.stage(key, null, "unfinished", "unpublished")
            val shared = archive.stage(key, null, "unfinished", originals.last().text)
            val work = db.workDao()
            work.update(orphan.copy(createdAt = 0))
            work.update(shared.copy(createdAt = 0))
            ledger.freezeOnStart()
            assertTrue(work.block(orphan.sha256, 0) == null)
            assertTrue(work.block(shared.sha256, 0) != null)
            val failed = legacy.copy(text = "pending".repeat(1024))
            assertTrue(runCatching {
                ledger.enqueue(WorkLedger.Spec(key, key, "companion", failed.text, id = failed.id),
                    "failed:${failed.id}", inbox = failed)
            }.isFailure)
            assertTrue(ledger.get(failed.id) == null)
            assertTrue(work.unpublishedBefore(Long.MAX_VALUE).isEmpty())
            val version = checkNotNull(CompanionRoute.materialInput(first))
            val wrong = second.copy(target = CompanionRoute.withMaterialInput(checkNotNull(second.target), version))
            assertTrue(runCatching { ledger.materialText(wrong) }.isFailure)
            val held = route.withBudget(first, CompanionRoute.MaterialBudget(500, 1, held = true))
            assertTrue(dao.updateInboxIfCurrent(first, held))
            assertEquals(originals.first().text, engine.inboxOriginal(chat.id, first.id))
            val digest = checkNotNull(ledger.version(version)).sha256
            db.openHelper.writableDatabase.execSQL("DELETE FROM work_block WHERE sha256 = ? AND position = 1", arrayOf(digest))
            val poll = engine.observeInbox(route).first()
            assertEquals(3, poll.size)
            assertTrue(poll[0].row.text.length < legacy.text.length && poll[1].held && poll[2].ready)
            assertTrue(engine.inboxOriginal(chat.id, first.id) == null)
            assertTrue(engine.inboxOriginal(chat.id, legacy.id) == legacy.text)
            assertTrue(engine.inboxOriginal(chat.id, second.id) == originals.last().text)
            assertTrue(dao.claimCurrent(key, listOf(second), emptyList(), null))
            assertEquals(setOf(legacy.id, first.id), dao.getInbox(key).map { it.id }.toSet())
        } finally {
            scope.cancel()
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun longTextAndNineImagesSurvivePrivateDeliveryAndDatabaseReopen() = runBlocking {
        val store = koin.get<SettingsStore>()
        val owner = store.settingsFlow.value.assistants.first()
        val chat = Conversation(
            assistantId = owner.id, messageNodes = emptyList(),
            collaborationOverride = CollaborationConfig(mode = CollaborationMode.TRINE),
            cliSession = ConversationCliSession(CliAgent.AGY),
        )
        val key = chat.id.toString()
        val operation = Uuid.random().toString()
        val databaseName = "material-$key"
        val scope = AppScope()
        val files = koin.get<FilesManager>()
        val uploads = files.uploadDir().apply { mkdirs() }
        val document = uploads.resolve("$key.txt")
        val images = List(9) { uploads.resolve("$key-$it.png") }
        val materials = CompanionMaterials(context.filesDir)
        try {
            document.writeText("[ERROR, sample]\n" + "文🎯".repeat(480_000) + "�结尾")
            images.forEachIndexed { index, file -> createImage(file, if (index == 8) 21L * 1024 * 1024 else 0L) }
            val material = files.prepareMaterial(
                listOf(UIMessagePart.Document(url = document.toUri().toString(), fileName = document.name, mime = "text/plain")) +
                    images.map { UIMessagePart.Image(it.toUri().toString()) },
            )
            val body = material.textWith("核对原稿", "")
            assertTrue(body.endsWith("�结尾"))
            assertEquals(9, material.images.size)
            val db = AppDatabaseFactory.create(context, databaseName, initFts = false)
            try {
                db.openHelper.writableDatabase.execSQL(
                    "INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at, assistant_id) VALUES (?, 'test', '[]', 1, 1, ?)",
                    arrayOf(key, owner.id.toString()),
                )
                val dao = db.boardStewardDao()
                val engine = CompanionEngine(
                    context.filesDir, store, dao, koin.get(), koin.get(), koin.get(), koin.get(), scope,
                    mainChat = { chat }, workLedger = WorkLedger(db), submitWork = { item ->
                        WorkLedger(db).enqueue(WorkLedger.Spec(key, key, "companion", item.text, id = item.id),
                            "inbox:${item.id}", inbox = item)
                        true
                    },
                )
                val route = requireNotNull(engine.route(chat))
                engine.submitMaterial(chat.id, body, material.images, route.identity, operation).getOrThrow()
                val preview = engine.observeInbox(route).first().single().row
                assertTrue(preview.text.length <= CompanionRoute.INBOX_PREVIEW_CHARS)
                assertTrue(body.startsWith(preview.text))
                assertEquals(WorkLedger(db).get(preview.id)?.inputId, CompanionRoute.materialInput(preview))
                assertTrue(engine.inboxOriginal(chat.id, preview.id) == body)
            } finally {
                db.close()
            }
            val reopened = AppDatabaseFactory.create(context, databaseName, initFts = false)
            try {
                val dao = reopened.boardStewardDao()
                val row = dao.getInbox(key).single()
                assertTrue(row.text.length <= CompanionRoute.INBOX_PREVIEW_CHARS)
                assertTrue(CompanionRoute.materialInput(row) != null)
                val saved = materials.images(row)
                assertEquals(9, saved.size)
                assertEquals(images.last().length(), saved.last().url.toUri().toFile().length())
                val engine = CompanionEngine(
                    context.filesDir, store, dao, koin.get(), koin.get(), koin.get(), koin.get(), scope,
                    mainChat = { chat }, workLedger = WorkLedger(reopened), submitWork = { true },
                )
                val original = checkNotNull(engine.inboxOriginal(chat.id, row.id))
                assertTrue(original == body)
                assertTrue(engine.inboxOriginal(Uuid.random(), row.id) == null)
                val request = CompanionEngine.StewardRow.Request(CompanionEngine.Source.DIRECT_ROUTE, original, saved)
                val rows = request.parts().mapIndexed { n, part -> part.entity(key, n + 1L, 1L, 1L) }
                assertTrue(dao.claimCurrent(key, listOf(row), rows, BoardStewardEntity(key, updatedAt = 1L)))
                assertTrue(dao.getInbox(key).isEmpty())
                assertTrue(dao.receivedMaterial(key, row.id))
                assertTrue(!dao.receivedMaterial(Uuid.random().toString(), row.id))
                val route = requireNotNull(engine.route(chat))
                engine.submitMaterial(chat.id, body, material.images, route.identity, operation).getOrThrow()
                assertTrue(dao.getInbox(key).isEmpty())
                assertEquals(9, materials.directory(key).walk().count { it.extension == "png" })
                val received = engine.assemble(dao.getMessages(key)).single().parts
                assertTrue((received.first() as UIMessagePart.Text).text.endsWith(body))
                assertEquals(9, received.filterIsInstance<UIMessagePart.Image>().size)
                assertEquals(saved.last().url, engine.materialImage(chat.id, rows.last().seq, 8)?.url)
                val tail = engine.historyPage(chat.id, Long.MAX_VALUE, 1).first.last()
                val tailId = JsonInstant.decodeFromString(UIMessage.serializer(), tail.message).id.toString()
                assertTrue(tail.seq > 1 && engine.historyOriginal(chat.id, tail.seq, tailId) == body)
                assertTrue(engine.historyOriginal(Uuid.random(), tail.seq, tailId) == null)
            } finally {
                reopened.close()
            }
        } finally {
            scope.cancel()
            context.deleteDatabase(databaseName)
            document.delete()
            images.forEach { it.delete() }
            materials.directory(key).deleteRecursively()
        }
    }

    @Test
    fun branchDraftsRestoreEditsSelectionsAndTargetsAfterActualHistorySwitchAndStoreReopen() = runBlocking<Unit> {
        val service = koin.get<ChatService>()
        val repo = koin.get<ConversationRepository>()
        val assistant = koin.get<SettingsStore>().settingsSnapshot().assistantId
        val node = MessageNode(messages = listOf(UIMessage.user("原稿"), UIMessage.user("另一稿")))
        val seed = Conversation(assistantId = assistant, messageNodes = listOf(node))
        val id = seed.id
        val scope = AppScope()
        val stores = mutableListOf<ChatDraftStore>()
        val cache = File(context.noBackupFilesDir, "chat-drafts/$id")
        suspend fun open() = withContext(Dispatchers.Main) {
            ChatDraftStore(koin.get(), repo, koin.get(), scope).also { stores += it; it.prepare(id) }
        }
        suspend fun select(index: Int): Conversation {
            val current = service.getConversationFlow(id).value.messageNodes.single().currentMessage
            service.selectMessageNode(id, node.id, index, expectedCurrentId = current.id, expectedTargetId = node.messages[index].id)
            return service.getConversationFlow(id).value.also { assertEquals(index, it.messageNodes.single().selectIndex) }
        }
        repo.insertConversation(seed)
        service.addConversationReference(id)
        try {
            service.initializeConversation(id)
            val first = service.getConversationFlow(id).value
            val original = open()
            val image = UIMessagePart.Image("file:///upload/$id.png")
            val before = withContext(Dispatchers.Main) {
                original.acquire(first).apply {
                    main.setMessageText("留给原稿的要求")
                    main.textContent.edit { selection = TextRange(4, 1) }
                    main.messageContent = listOf(image)
                    main.targetMaterial(image, "first")
                    ordinaryEdit.editingMessage = node.currentMessage.id
                    ordinaryEdit.setContents(listOf(UIMessagePart.Text("正在改原稿")))
                    ordinaryEdit.textContent.edit { selection = TextRange(1, 3) }
                    anchors["main/"] = 0 to 7
                }
            }
            val other = select(1)
            assertTrue(runCatching {
                service.sendMessage(id, before.main.getContents(), answer = false, expectedBranch = first.selectedBranch)
            }.exceptionOrNull() is me.rerere.rikkihub.data.mutation.MutationConflictException)
            withContext(Dispatchers.Main) {
                original.select(other, before)
                assertTrue(before.activeInput.isEmpty())
                assertTrue(image.url in before.attachmentUrls())
                before.main.setMessageText("另一份要求")
                before.editHistory(ChatDraft.HistoryEdit(node.id, "session", node.messages.last().id, "",
                    listOf("首段", "第二段内容")))
                before.activeInput.historyIndex = 1
                before.activeInput.textContent.edit { selection = TextRange(2, 5) }
                original.save(other, before)?.join()
                original.release(other, before, false)
                original.viewModelScope.cancel()
            }
            val store = open()
            val draft = withContext(Dispatchers.Main) { store.acquire(other) }
            assertEquals(other.draftOwner, draft.owner)
            assertEquals(1, draft.activeInput.historyIndex)
            assertEquals(TextRange(2, 5), draft.activeInput.textContent.selection)
            val restored = select(0)
            withContext(Dispatchers.Main) {
                store.select(restored, draft)
                assertEquals(restored.draftOwner, draft.owner)
                assertEquals("正在改原稿", draft.activeInput.textContent.text.toString())
                assertEquals(TextRange(1, 3), draft.activeInput.textContent.selection)
                draft.activeInput.clearInput()
                assertEquals("留给原稿的要求", draft.activeInput.textContent.text.toString())
                assertEquals(TextRange(4, 1), draft.activeInput.textContent.selection)
                assertEquals("first", draft.main.materialTarget(image))
                assertEquals(0 to 7, draft.anchors["main/"])
                draft.main.clearInput()
                store.save(restored, draft)?.join()
            }
            val again = select(1)
            withContext(Dispatchers.Main) {
                store.select(again, draft)
                assertEquals(TextRange(2, 5), draft.activeInput.textContent.selection)
                draft.activeInput.clearInput()
                assertEquals("另一份要求", draft.main.textContent.text.toString())
                store.release(again, draft, false)
                draft.saving?.join()
            }
        } finally {
            stores.forEach { it.viewModelScope.cancel() }
            scope.cancel()
            service.removeConversationReference(id)
            repo.getConversationById(id, seedBaseline = false)?.let { repo.deleteConversation(it) }
            cache.deleteRecursively()
        }
    }

    @Test
    fun draftRoundTripSeparatesHistoryMainAndTwoRecipientsWithTheSameName() = runBlocking {
        val scope = AppScope()
        val owner = ChatDraft.Owner(Uuid.random(), Uuid.random(), 1)
        val first = Uuid.random().toString()
        val second = Uuid.random().toString()
        val path = File(context.cacheDir, "${owner.id}-draft.json")
        try {
            val source = ChatDraft(scope, owner)
            val image = UIMessagePart.Image("file:///upload/${owner.id}.png")
            source.main.setMessageText("给主聊的要求")
            source.main.messageContent = listOf(image)
            source.main.targetMaterial(image, first)
            val direct = source.main.materialSubmission("first:picture")
            val notes = source.material.input.materialSubmission("first:notes")
            source.companion(CollaborationMode.FUSION, first).setMessageText("给甲")
            source.companion(CollaborationMode.FUSION, second).setMessageText("给乙")
            source.material.instructions = "只读原件"
            source.material.destination = MaterialRecipient("role", first, "同名研究员")
            source.material.skipped = listOf("失效.txt")
            source.ordinaryEdit.editingMessage = Uuid.random()
            source.ordinaryEdit.setContents(listOf(UIMessagePart.Text("编辑旧消息")))
            source.anchors[first] = 20 to 17
            path.writeText(JsonInstant.encodeToString(requireNotNull(source.snapshot(null))))
            val restored = ChatDraft(scope, owner)
            restored.restore(JsonInstant.decodeFromString<ChatDraft.Saved>(path.readText()))
            assertEquals("编辑旧消息", restored.activeInput.textContent.text.toString())
            restored.activeInput.clearInput()
            assertEquals("给主聊的要求", restored.activeInput.textContent.text.toString())
            assertEquals(first, restored.main.materialTarget(image))
            assertEquals(direct, restored.main.materialSubmission("first:picture"))
            assertEquals(notes, restored.material.input.materialSubmission("first:notes"))
            restored.main.receivedMaterial(notes)
            assertEquals(direct, restored.main.materialSubmission("first:picture"))
            restored.main.receivedMaterial(direct)
            assertTrue(direct != restored.main.materialSubmission("first:picture"))
            assertEquals("给甲", restored.companion(CollaborationMode.FUSION, first).textContent.text.toString())
            assertEquals("给乙", restored.companion(CollaborationMode.FUSION, second).textContent.text.toString())
            assertEquals(first, restored.material.destination?.key)
            assertEquals(listOf("失效.txt"), restored.material.skipped)
            assertEquals(20 to 17, restored.anchors[first])
        } finally {
            path.delete()
            scope.cancel()
        }
    }

    @Test
    fun concurrentEditsDoNotHideTheLastChapterOrTheRemainingChanges() = runBlocking {
        val repo = koin.get<WorkspaceRepository>()
        val workspace = repo.create("scan-${Uuid.random()}", linuxRuntimeIdOverride = null)
        try {
            val root = File(context.filesDir, "workspaces/${workspace.root}/files")
            val names = (1..900).map { "$it 章节.md" }.sorted()
            names.forEach { root.resolve(it).writeText("刀锋贴地。") }
            val tool = createWorkspaceTools(workspace.id, repo).single { it.name == "workspace_search" }
            val seen = mutableListOf<String>()
            val verify = mutableSetOf<String>()
            val positions = hashSetOf<String>()
            var cursor: String? = null
            do {
                val output = tool.execute(buildJsonObject {
                    put("query", "刀锋")
                    cursor?.let { put("cursor", it) }
                }).single() as UIMessagePart.Text
                assertTrue(output.text.length < 32768)
                val page = JsonInstant.parseToJsonElement(output.text).jsonObject
                seen += page.getValue("matches").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content }
                verify += page["recheck"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("path").jsonPrimitive.content }
                if (cursor == null) names.take(160).forEach { root.resolve(it).appendText("续") }
                cursor = page["nextCursor"]?.jsonPrimitive?.content
                cursor?.let { assertTrue(positions.add(it)) }
            } while (cursor != null)
            assertEquals(names.map { "/workspace/$it" }, seen)
            assertEquals(names.take(160).map { "/workspace/$it" }.toSet(), verify)
        } finally {
            repo.delete(workspace.id)
        }
    }

    @Test
    fun previewMatchesIssuedReaderAndScriptNamesAfterTurnExclusions() = runBlocking {
        val repo = koin.get<WorkspaceRepository>()
        val aliases = mapOf(
            BuiltinToolIds.WORKSPACE_READ_FILE to ToolOverride(name = "open_chapter"),
            BuiltinToolIds.CODEMODE to ToolOverride(name = "batch"),
        )
        for (mode in CodemodeMode.entries) {
            val row = repo.create("preview-${Uuid.random()}", linuxRuntimeIdOverride = null, codemodeMode = mode)
            try {
                repo.setToolApproval(row.id, BuiltinToolIds.WORKSPACE_READ_FILE, true)
                val live = requireNotNull(repo.getById(row.id))
                for (disabled in listOf(emptySet(), setOf("batch"), setOf("open_chapter"))) {
                    val preview = WorkerWorkspaceTools(live, specialistReadIds, aliases, disabled)
                    withWorkspaceSubagentTools(
                        row.id, repo, null, null, WorkspaceGateToolRunner(repo.runtimeGate), PromptTexts.ORIGINAL_EN,
                        null, { requireNotNull(repo.getById(row.id)) }, specialistReadIds, context = context,
                        overrides = aliases, disabled = disabled,
                    ) { snapshot ->
                        val actual = snapshot().forSubagent(null, specialistReadIds).tools
                        assertEquals("$mode $disabled", preview.exposed.values.toSet(), actual.map { it.name }.toSet())
                        assertTrue(preview.labels("ask").values.all { "ask" in it })
                        if ("open_chapter" in disabled || mode == CodemodeMode.ONLY && "batch" in disabled) {
                            assertTrue("$mode $disabled", actual.isEmpty())
                        }
                        if (mode != CodemodeMode.OFF && disabled.isEmpty()) {
                            assertTrue(actual.single { it.name == "batch" }.description.contains("tools.open_chapter"))
                        }
                    }
                }
            } finally {
                repo.delete(row.id)
            }
        }
    }

    @Test
    fun workerReadsThroughTheOnlyScriptAfterOneApprovalAndLosesAccessOnRevocation() = runBlocking {
        val repo = koin.get<WorkspaceRepository>()
        val workspace = repo.create("scripts-${Uuid.random()}", linuxRuntimeIdOverride = null, codemodeMode = CodemodeMode.ONLY)
        try {
            val root = File(context.filesDir, "workspaces/${workspace.root}/files")
            root.resolve("chapter.md").writeText("before\n刀锋贴地。")
            repo.setToolApproval(workspace.id, BuiltinToolIds.WORKSPACE_READ_FILE, true)
            var decisions = 0
            withWorkspaceSubagentTools(
                workspace.id, repo, null, null, WorkspaceGateToolRunner(repo.runtimeGate), PromptTexts.ORIGINAL_EN,
                WorkspaceSubagentPreset(key = "researcher", name = "Researcher", capabilities = emptySet()),
                { requireNotNull(repo.getById(workspace.id)) }, context = context,
                approveScript = { decisions++; true },
            ) { snapshot ->
                val tool = snapshot().tools.single()
                assertEquals(BuiltinToolIds.CODEMODE, tool.name)
                val script = buildJsonObject {
                    put("code", "const index = await tools.workspace_list_files({}); const result = await tools.workspace_search({query:'刀锋'}); text(JSON.stringify([index, result]));")
                }
                val result = tool.execute(script).filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
                assertTrue(result, "chapter.md" in result && "刀锋" in result)
                assertEquals(1, decisions)
                repo.setToolEnablement(workspace.id, BuiltinToolIds.WORKSPACE_READ_FILE, false)
                val disabled = snapshot().tools.single().execute(script).filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
                assertTrue(disabled, "刀锋贴地" !in disabled)
            }
        } finally {
            repo.delete(workspace.id)
        }
    }

    @Test
    fun partialIntakeKeepsValidLogTextAndIdentifiesEveryExcludedObject() = runBlocking {
        val files = koin.get<FilesManager>()
        val key = Uuid.random()
        val input = listOf("first.log", "empty.txt", "last.txt", "image.png", "missing.txt")
            .map { files.uploadDir().apply { mkdirs() }.resolve("$key-$it") }
        try {
            val ansi = "[ERROR, sample]\n\u001b[31m红字\u001b[0m�"
            input[0].writeText(ansi)
            input[1].writeText("")
            input[2].writeText("末稿")
            createImage(input[3], 0)
            val parts = input.map { file ->
                if (file.extension == "png") UIMessagePart.Image(file.toUri().toString())
                else UIMessagePart.Document(file.toUri().toString(), file.name, "text/plain")
            }
            val batch = files.prepareMaterial(parts, acceptsImages = false, allowPartial = true)
            assertEquals(listOf(parts[0], parts[2]), batch.sources.map { it.first })
            assertEquals(listOf(parts[1], parts[3], parts[4]), batch.rejected.map { it.first })
            assertTrue(batch.documents.contains(ansi) && batch.documents.endsWith("末稿"))
            assertTrue(files.prepareMaterial(listOf(parts[3])).images.size == 1)
        } finally {
            input.forEach { it.delete() }
        }
    }

    @Test
    fun unlabelledTextAndAnsiSurvivePhoneImportWhileUndecodableFilesStaySeparate() = runBlocking {
        val files = koin.get<FilesManager>()
        val folder = context.cacheDir.resolve(Uuid.random().toString()).apply { mkdirs() }
        val content = "[ERROR, literal]\u001b[31m正文\u001b[0m�"
        val good = listOf("chapter", "chapter.my-notes", "chapter.log").map { folder.resolve(it).apply { writeText(content) } }
        val bad = listOf(folder.resolve("corrupt.raw").apply { writeBytes(byteArrayOf(0xc3.toByte())) },
            folder.resolve("empty.txt").apply { writeText("") }, folder.resolve("binary.data").apply { writeBytes(byteArrayOf(0, 1)) })
        val staged = mutableListOf<File>()
        try {
            val imported = files.createChatPartsFromLocalFiles(good)
            try {
                assertEquals(good.map { it.name }, imported.attachments.map { (it.part as UIMessagePart.Document).fileName })
                val checked = files.prepareMaterial(imported.attachments.map { it.part })
                assertEquals(3, checked.documents.lines().count { it == content })
            } finally {
                imported.attachments.forEach { files.deleteManagedUpload(it.file.id) }
            }
            val parts = (good + bad).map { source ->
                val copy = source.copyTo(files.uploadDir().resolve("${folder.name}-${source.name}"))
                staged.add(copy)
                UIMessagePart.Document(copy.toUri().toString(), source.name, "application/octet-stream")
            }
            val batch = files.prepareMaterial(parts, allowPartial = true)
            assertEquals(parts.take(3), batch.sources.map { it.first })
            assertEquals(parts.drop(3), batch.rejected.map { it.first })
            assertEquals(3, batch.documents.lines().count { it == content })
        } finally {
            staged.forEach { it.delete() }
            folder.deleteRecursively()
        }
    }

    @Test
    fun materialContinuesAfterTheLastAcknowledgedPieceInTheSamePrivateFolder() = runBlocking {
        val key = Uuid.random().toString()
        val text = (0 until 1200).joinToString("\n") { "第 $it 段 向左拧腕，借力🎯" }
        val request = UIMessage.user(text)
        val row = BoardStewardInboxEntity(id = Uuid.random().toString(), conversationId = key,
            source = "DIRECT_ROUTE", text = text, createdAt = 1)
        val materials = CompanionMaterials(context.filesDir)
        val sent = mutableListOf<String>()
        try {
            val interrupted = runCatching {
                materials.prepareLongInput(request, row, "reader", 1800) { chunk, _ ->
                    if (sent.isNotEmpty()) error("simulated interruption")
                    sent += chunk.toText()
                    "已读首段"
                }
            }
            assertTrue(interrupted.isFailure)
            val restored = CompanionMaterials(context.filesDir)
            val last = restored.prepareLongInput(request, row, "reader", 1800) { chunk, _ ->
                sent += chunk.toText()
                "保留已读记录"
            }
            sent += requireNotNull(last).toText()
            assertTrue(sent.size > 2)
            assertEquals(1, sent.count { "第 1 段 " in it })
            assertTrue("第 1199 段 " in sent.last())
            for (page in sent) assertEquals(page, page.encodeToByteArray().decodeToString())
            assertTrue(text.lines().all { line -> sent.any { line in it } })
        } finally {
            materials.directory(key).deleteRecursively()
        }
    }

    @Test
    fun updatingMainChatWhilePrivateReadingIsInterruptedNeverMovesTheSourceOffset() = runBlocking {
        val key = Uuid.random().toString()
        val text = (0 until 1200).joinToString("\n") { "第${it.toString().padStart(4, '0')}节 转身右手借力🎯" }
        val request = UIMessage.user(text)
        val old = UIMessage.user("主聊此前的资料\n".repeat(24))
        val materials = CompanionMaterials(context.filesDir)
        try {
            for (feed in listOf(null, UIMessage.user("缩短后的前文"), UIMessage.user(old.toText() + "新增指示"))) {
                val row = BoardStewardInboxEntity(id = Uuid.random().toString(), conversationId = key,
                    source = "DIRECT_ROUTE", text = text, createdAt = 1)
                val sent = mutableListOf<String>()
                val stop = runCatching {
                    materials.prepareTurn(request, old, row, "reader", 1800) { chunk, _ ->
                        if (sent.isNotEmpty()) error("interrupted")
                        sent += chunk.toText()
                        "首段记录"
                    }
                }
                assertEquals("interrupted", stop.exceptionOrNull()?.message)
                suspend fun resume() = CompanionMaterials(context.filesDir).prepareTurn(request, feed, row, "reader", 1800) { chunk, _ ->
                    sent += chunk.toText()
                    "前段记录"
                }
                val last = requireNotNull(resume()).toText()
                val calls = sent.size
                assertEquals(last, requireNotNull(resume()).toText())
                assertEquals(calls, sent.size)
                if (feed != null) assertTrue(last.contains(feed.toText()))
                assertTrue(last.endsWith("第1199节 转身右手借力🎯"))
                sent += last
                val delivered = sent.flatMap { it.lines() }.filter { it.startsWith("第") }
                assertEquals(text.lines(), delivered)
            }
        } finally {
            materials.directory(key).deleteRecursively()
        }
    }

    private fun createImage(file: File, size: Long) {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        if (size > 0) RandomAccessFile(file, "rw").use { it.setLength(size) }
    }
}
