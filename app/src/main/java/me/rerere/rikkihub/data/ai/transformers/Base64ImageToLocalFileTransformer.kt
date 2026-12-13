package me.rerere.rikkihub.data.ai.transformers

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.files.FilesManager
import org.koin.java.KoinJavaComponent.getKoin

object Base64ImageToLocalFileTransformer : OutputMessageTransformer {
    override suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val caller = currentCoroutineContext()
        val first = messages.indexOfFirst {
            caller.ensureActive()
            it.hasBase64Part()
        }
        if (first < 0) return messages
        val filesManager = getKoin().get<FilesManager>()
        val converted = messages.toMutableList()
        for (index in first..converted.lastIndex) {
            caller.ensureActive()
            val message = converted[index]
            if (message.hasBase64Part()) {
                converted[index] = filesManager.convertBase64ImagePartToLocalFile(message)
            }
        }
        return converted
    }
}
