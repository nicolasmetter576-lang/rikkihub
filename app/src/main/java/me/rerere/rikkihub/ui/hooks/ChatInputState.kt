package me.rerere.rikkihub.ui.hooks

import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.TextRange
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ImageSend
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.service.DRAFT_QUOTE_PREFIX
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

internal val LocalInsertionDraft = androidx.compose.runtime.compositionLocalOf<ChatInputState?> { null }

class ChatInputState(@StringRes internal val agyHistoryLabel: Int? = null) {
    internal val agyHistoryEditor get() = agyHistoryLabel != null
    internal var savingHistoryEdit by mutableStateOf(false)
    internal var compareEdit by mutableStateOf(false)
    internal var editSaveError by mutableStateOf<String?>(null)
    internal var historyHasAttachments by mutableStateOf(false)
    internal var historyFields by mutableStateOf(listOf(TextFieldState()))
    internal var historyIndex by mutableStateOf(0)
    val textContent get() = historyFields[historyIndex]
    internal var importedArguments by mutableStateOf<Pair<List<Uri>, String?>?>(null)
    internal var onDraftCleared: (() -> Unit)? = null
    internal var savingSketch by mutableStateOf(false)
    private var quoteInserted by mutableStateOf(false)
    private var insertUndos by mutableStateOf<List<DraftInsertUndo>>(emptyList())
    private var lastTrackedText by mutableStateOf("")
    internal val canUndoDraftInsert: Boolean get() = !isEditing() && insertUndos.isNotEmpty()
    internal val containsQuote get() = notes.isNotEmpty() && !holdsNotes || quoteInserted && DRAFT_QUOTE_PREFIX in textContent.text
    private var attachments by mutableStateOf(listOf<UIMessagePart>())
    private var materialTargets by mutableStateOf(emptyMap<String, String>())
    var messageContent: List<UIMessagePart>
        get() = attachments
        set(value) {
            attachments = value
            if (materialTargets.isNotEmpty()) {
                val kept = value.mapNotNull { it.attachmentUrlOrNull() }.toSet()
                materialTargets = materialTargets.filterKeys { it in kept }
            }
        }

    // Keep the recipient on the draft, outside message metadata and the main model's context.
    fun materialTarget(part: UIMessagePart): String? = part.attachmentUrlOrNull()?.let(materialTargets::get)

    fun targetMaterial(part: UIMessagePart, recipient: String?) {
        val url = part.attachmentUrlOrNull() ?: return
        materialTargets = if (recipient == null) materialTargets - url else materialTargets + (url to recipient)
    }

    val directAttachments: List<UIMessagePart> get() = messageContent.filter { materialTarget(it) != null }
    var editingMessage by mutableStateOf<Uuid?>(null)

    /** 读回复时写下的批注，和输入框里的文字一起发送。 */
    internal var notes by mutableStateOf<List<ReplyNote>>(emptyList())
    /** 命令行对话里 `/` 和 `!` 开头的是命令，要单独发送，批注留到下一条。 */
    internal var acceptsCommands by mutableStateOf(false)
    private val holdsNotes get() = isEditing() || acceptsCommands && CliInput.hasCommandHead(textContent.text.toString())

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    internal data class Draft(
        val text: String,
        val selectionStart: Int,
        val selectionEnd: Int,
        val quoted: Boolean,
        val attachments: List<UIMessagePart>,
        val targets: Map<String, String>,
        val pendingMaterial: Pair<String, String>? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val insertUndos: List<DraftInsertUndo> = emptyList(),
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val notes: List<ReplyNote> = emptyList(),
    )

    private var pendingMaterial by mutableStateOf<Pair<String, String>?>(null)

    internal fun materialSubmission(key: String): String {
        val fingerprint = java.util.UUID.nameUUIDFromBytes(key.encodeToByteArray()).toString()
        pendingMaterial?.takeIf { it.first == fingerprint }?.let { return it.second }
        return Uuid.random().toString().also { pendingMaterial = fingerprint to it }
    }

    internal fun receivedMaterial(operation: String) {
        if (pendingMaterial?.second == operation) pendingMaterial = null
    }

    internal fun draftValue(): Draft? {
        if (isEditing() || textContent.text.isEmpty() && attachments.isEmpty() && pendingMaterial == null && notes.isEmpty()) return null
        val currentText = textContent.text.toString()
        val selection = textContent.selection
        return Draft(currentText, selection.start, selection.end, containsQuote, attachments, materialTargets, pendingMaterial,
            insertUndosFor(currentText), notes)
    }

    /** 随 [contents] 一起交出去的草稿，撤回时用来还原。不一致时为 null。 */
    internal fun submittedDraft(contents: List<UIMessagePart>): Draft? {
        val draft = draftValue() ?: return null
        return if (notes.isEmpty() || holdsNotes) draft.copy(notes = emptyList())
        else draft.takeIf { getContents() == contents }
    }

    internal fun restoreDraft(draft: Draft) {
        historyFields = listOf(TextFieldState(draft.text, TextRange(draft.selectionStart, draft.selectionEnd)))
        quoteInserted = draft.quoted
        insertUndos = draft.insertUndos
        lastTrackedText = draft.text
        attachments = draft.attachments
        materialTargets = draft.targets
        pendingMaterial = draft.pendingMaterial
        notes = draft.notes
    }

    internal fun recoverWithdrawn(draft: Draft) {
        if (draftValue() == null) {
            restoreDraft(draft)
            return
        }
        if (draft.text.isNotEmpty()) {
            insertIntoDraftAtCursor(draft.text, draft.insertUndos.flatMap { it.stoppedQuotes })
        }
        quoteInserted = quoteInserted || draft.quoted
        attachments = attachments + draft.attachments.filterNot { it in attachments }
        notes = notes + draft.notes.filter { recovered -> notes.none { it.id == recovered.id } }
    }

    /** 编辑中的消息允许改思考内容时不为 null，见 [setContents] */
    var editingReasoning by mutableStateOf<TextFieldState?>(null)
        private set
    private var editingParts: List<UIMessagePart>? = null
    private var editedTextIndices: List<Int> = emptyList()
    private var editingAttachmentUrls: Set<String> = emptySet()

    fun clearInput() {
        if (!holdsNotes) notes = emptyList()
        pendingMaterial = null
        quoteInserted = false
        insertUndos = emptyList()
        lastTrackedText = ""
        historyIndex = 0
        if (historyFields.size > 1) historyFields = historyFields.take(1)
        textContent.setTextAndPlaceCursorAtEnd("")
        messageContent = emptyList()
        historyHasAttachments = false
        editingMessage = null
        compareEdit = false
        editSaveError = null
        editingReasoning = null
        editingParts = null
        editedTextIndices = emptyList()
        editingAttachmentUrls = emptySet()
        onDraftCleared?.invoke()
    }

    fun isEditing() = editingMessage != null

    fun setMessageText(text: String) {
        quoteInserted = false
        insertUndos = emptyList()
        lastTrackedText = text
        textContent.setTextAndPlaceCursorAtEnd(text)
    }

    private fun insertUndosFor(text: String) = DraftInsertion.trackManualEdit(lastTrackedText, text, insertUndos)

    internal fun syncManualTextEdit(currentText: String) {
        if (insertUndos.isEmpty() || currentText == lastTrackedText) return
        Snapshot.withMutableSnapshot {
            insertUndos = insertUndosFor(currentText)
            lastTrackedText = currentText
        }
    }

    // TextFieldState can wake draft observers synchronously while committing an edit.
    private inline fun editDraft(undos: List<DraftInsertUndo>, edit: TextFieldBuffer.() -> Unit) {
        Snapshot.withMutableSnapshot {
            textContent.edit(edit)
            insertUndos = undos
            lastTrackedText = textContent.text.toString()
        }
    }

    internal fun insertIntoDraftAtCursor(entry: String, stoppedQuotes: List<UIMessage.StoppedQuote> = emptyList()): Boolean {
        if (isEditing() || entry.isEmpty()) return false
        val current = textContent.text.toString()
        val selection = textContent.selection
        val result = DraftInsertion.insertAtCursor(current, selection.start, selection.end, entry, insertUndosFor(current), stoppedQuotes)
        editDraft(result.undos) {
            replace(0, length, result.text)
            this.selection = TextRange(result.caret)
        }
        return true
    }

    internal fun undoLastDraftInsert(): Boolean {
        if (isEditing() || insertUndos.isEmpty()) return false
        val current = textContent.text.toString()
        syncManualTextEdit(current)
        val result = DraftInsertion.undoLastInsert(current, textContent.selection.end, insertUndos) ?: return false
        editDraft(result.undos) {
            replace(0, length, result.text)
            selection = TextRange(result.start, result.end)
        }
        return true
    }

    internal fun insertQuote(text: String, cli: Boolean, source: UIMessage? = null): Boolean {
        if (isEditing() || text.isEmpty()) return false
        val input = textContent.text
        if (cli && CliInput.hasCommandHead(input.toString())) return false
        val selected = textContent.selection
        val current = input.toString()
        val position = DraftInsertion.safeBoundary(current, selected.max)
        val stoppedQuotes = mutableListOf<UIMessage.StoppedQuote>()
        val quote = buildString {
            if (position > 0 && input[position - 1] != '\n') append('\n')
            append(DRAFT_QUOTE_PREFIX)
            var offset = position + length
            source?.stopped?.let { stopped ->
                source.parts.forEachIndexed { index, part ->
                    val slot = if (source.sourceSlots == null) index else source.sourceSlots?.getOrNull(index)
                    if (slot == null || slot !in stopped.bodySlots || part !is UIMessagePart.Text || part.text.isEmpty()) {
                        return@forEachIndexed
                    }
                    val end = offset + part.text.length + part.text.count { it == '\n' } * DRAFT_QUOTE_PREFIX.length
                    stoppedQuotes += UIMessage.StoppedQuote(source.id, slot, offset, end)
                    offset = end
                }
            }
            append(text.replace("\n", "\n" + DRAFT_QUOTE_PREFIX))
            if (position == input.length || input[position] != '\n') append('\n')
        }
        val undos = DraftInsertion.shiftRanges(insertUndosFor(current), position, position, quote.length) +
            DraftInsertUndo(current, selected.start, selected.end, listOf(position to position + quote.length), stoppedQuotes)
        editDraft(undos) {
            replace(position, position, quote)
            selection = TextRange(position + quote.length)
            quoteInserted = true
        }
        return true
    }

    fun insertTextAtSelection(text: String) {
        textContent.edit {
            val start = selection.min
            replace(start, selection.max, text)
            selection = TextRange(start + text.length)
        }
    }

    // 追加到已有文本之后；已有内容且不以换行结尾时自动补一个换行
    fun appendText(content: String) {
        val current = textContent.text.toString()
        val text = when {
            current.isBlank() -> content
            current.endsWith('\n') -> current + content
            else -> current + "\n" + content
        }
        textContent.setTextAndPlaceCursorAtEnd(text)
    }

    fun setContents(contents: List<UIMessagePart>) {
        quoteInserted = false
        insertUndos = emptyList()
        lastTrackedText = ""
        materialTargets = emptyMap()
        val boundary = contents.indexOfLast { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }
            .let { if (it >= 0) it + 1 else 0 }
        val textIndices = contents.indices.filter { it >= boundary && contents[it] is UIMessagePart.Text }
        historyIndex = 0
        if (textIndices.size > 1) {
            historyFields = textIndices.map { TextFieldState((contents[it] as UIMessagePart.Text).text) }
        } else {
            if (historyFields.size > 1) historyFields = historyFields.take(1)
            val text = textIndices.singleOrNull()?.let { (contents[it] as UIMessagePart.Text).text }.orEmpty()
            textContent.setTextAndPlaceCursorAtEnd(text)
        }
        editedTextIndices = textIndices
        val reasoning = contents.editableReasoningOrNull()
        editingReasoning = reasoning?.let { TextFieldState(it.reasoning) }
        messageContent = contents.filterIndexed { index, part ->
            index >= boundary && part.attachmentUrlOrNull() != null
        }
        editingParts = contents
        editingAttachmentUrls = contents.mapNotNull { it.attachmentUrlOrNull() }.toSet()
    }

    fun getContents(): List<UIMessagePart> {
        if (agyHistoryEditor && isEditing()) return historyFields.map { UIMessagePart.Text(it.text.toString()) }
        val main = if (materialTargets.isEmpty()) messageContent else messageContent.filter { materialTarget(it) == null }
        if (isEditing()) {
            val originalParts = editingParts
            if (originalParts != null) {
                val boundary = originalParts.indexOfLast { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }
                    .let { if (it >= 0) it + 1 else 0 }
                val textSlotByIndex = editedTextIndices.withIndex().associate { (slot, index) -> index to slot }
                val remainingAttachments = main.toMutableList()
                val merged = mutableListOf<UIMessagePart>()

                originalParts.forEachIndexed { index, part ->
                    val slot = textSlotByIndex[index]
                    when {
                        index < boundary -> merged.add(part)

                        slot != null -> {
                            val edited = historyFields.getOrNull(slot)?.text?.toString().orEmpty()
                            if (edited.isNotBlank() || editedTextIndices.size > 1) {
                                merged.add(UIMessagePart.Text(edited))
                            }
                        }

                        part is UIMessagePart.Text -> {
                            if (part.text.isNotBlank()) {
                                merged.add(part)
                            }
                        }

                        part is UIMessagePart.Reasoning && editingReasoning != null -> {
                            val reasoning = editingReasoning!!.text.toString()
                            if (reasoning.isNotBlank()) {
                                merged.add(part.copy(reasoning = reasoning))
                            }
                        }

                        part.attachmentUrlOrNull() != null -> {
                            val currentIndex = remainingAttachments.indexOf(part)
                            if (currentIndex >= 0) {
                                merged.add(remainingAttachments.removeAt(currentIndex))
                            }
                        }

                        else -> merged.add(part)
                    }
                }
                if (editedTextIndices.isEmpty()) {
                    val text = textContent.text.toString()
                    if (text.isNotBlank()) {
                        merged.add(boundary.coerceAtMost(merged.size), UIMessagePart.Text(text))
                    }
                }
                // Newly added attachments are appended in insertion order.
                merged.addAll(remainingAttachments)
                return merged
            }
            if (historyFields.size > 1) {
                val texts = if (historyFields.any { it.text.isNotBlank() }) {
                    historyFields.map { UIMessagePart.Text(it.text.toString()) }
                } else emptyList()
                return texts + main
            }
        }
        val typed = textContent.text.toString()
        val noted = if (holdsNotes) "" else notes.asMessageText()
        if (typed.isBlank() && noted.isEmpty()) return main
        val lead = if (typed.isBlank() || noted.isEmpty()) noted else noted + "\n\n"
        val text = if (typed.isBlank()) noted else lead + typed
        val quotes = insertUndosFor(typed).flatMap { it.stoppedQuotes }
            .map { it.copy(start = it.start + lead.length, end = it.end + lead.length) }
        val metadata = if (quotes.isEmpty()) null else JsonObject(
            mapOf(UIMessage.StoppedQuote.KEY to JsonInstant.encodeToJsonElement(quotes)),
        )
        return listOf(UIMessagePart.Text(text, metadata)) + main
    }

    fun isEmpty(): Boolean {
        return !historyHasAttachments && historyFields.all { it.text.isBlank() } && messageContent.isEmpty() && notes.isEmpty()
    }

    fun addImages(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Image(uri.toString()))
        }
        messageContent = newMessage
    }

    internal fun chooseImageSend(urls: Set<String>, send: ImageSend) {
        if (urls.isEmpty()) return
        messageContent = messageContent.map { if (it is UIMessagePart.Image && it.url in urls) it.copy(send = send) else it }
    }

    fun addVideos(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Video(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addAudios(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Audio(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addFiles(uris: List<UIMessagePart.Document>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach {
            newMessage.add(it)
        }
        messageContent = newMessage
    }

    /**
     * 当前草稿里所有本地附件的 file:// URL（去重）。
     * 供草稿租约心跳续租使用：这些文件尚未进入会话/队列，服务端无从追踪，
     * 只能靠在 FilesManager.attachmentLeases 上的租约保护不被清理页误删。
     */
    fun draftAttachmentFileUrls(): List<String> =
        messageContent.mapNotNull { it.attachmentUrlOrNull() }
            .filter { it.startsWith("file://") }
            .distinct()

    /**
     * 仅删除当前输入组件临时新增的本地文件。
     * 编辑历史消息时，原有附件不在这里删除，由会话层统一做差异清理。
     */
    fun shouldDeleteFileOnRemove(part: UIMessagePart): Boolean {
        val url = part.attachmentUrlOrNull() ?: return false
        if (!url.startsWith("file:")) return false
        return !isEditing() || url !in editingAttachmentUrls
    }

    /**
     * 只有一段思考加正文的消息才允许改思考内容。
     * 带 metadata 的思考（Claude/Gemini 签名、OpenAI 加密内容等）回传时要和原文对得上，改了会失效或被拒，不允许编辑。
     */
    private fun List<UIMessagePart>.editableReasoningOrNull(): UIMessagePart.Reasoning? {
        if (!all { it is UIMessagePart.Text || it is UIMessagePart.Reasoning }) return null
        val reasoning = filterIsInstance<UIMessagePart.Reasoning>().singleOrNull() ?: return null
        return reasoning.takeIf { it.metadata.isNullOrEmpty() }
    }

    private fun UIMessagePart.attachmentUrlOrNull(): String? {
        return when (this) {
            is UIMessagePart.Image -> this.url
            is UIMessagePart.Video -> this.url
            is UIMessagePart.Audio -> this.url
            is UIMessagePart.Document -> this.url
            else -> null
        }
    }
}
