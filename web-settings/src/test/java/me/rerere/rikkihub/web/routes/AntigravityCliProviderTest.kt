package me.rerere.rikkihub.web.routes

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.web.BadRequestException
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class AntigravityCliProviderTest {
    @Test fun localSourceAndModelsStayPrivateToDiscovery() {
        val model = Model(modelId = "same")
        val saved = ProviderSetting.AntigravityCli(enabled = false, hostId = "real", models = listOf(model))
        val raw = Json.parseToJsonElement("""{"type":"antigravity_cli","name":"Local","hostId":"foreign",
            "models":[{"modelId":"same"}],"customHeaders":[{"name":"X-Test","value":"ignored"}]}""").jsonObject
        val merged = mergeProvider(saved, parseProviderUpdate(raw)) as ProviderSetting.AntigravityCli
        assertEquals(saved.copy(name = "Local"), merged)
        assertTrue(merged.customHeaders.isEmpty())
        assertTrue(runCatching { mergeProviderOverwrite(null, raw) }.exceptionOrNull() is BadRequestException)
        assertEquals(model, merged.editModel(model.copy(modelId = "new")).models.single())
    }

    @Test fun partialAssistantSaveKeepsSelectionWhileExplicitDefaultClearsEffort() {
        val saved = Assistant(chatModelId = Uuid.random(), chatCliEffort = "high")
        val incoming = saved.copy(chatModelId = null, chatCliEffort = null)
        val kept = mergeAssistant(saved, incoming, presentKeys = setOf("name"))
        assertEquals(saved.chatModelId, kept.chatModelId)
        assertEquals("high", kept.chatCliEffort)
        assertNull(mergeAssistant(saved, incoming, presentKeys = setOf("chatCliEffort")).chatCliEffort)
        assertNull(mergeAssistant(saved, incoming, presentKeys = setOf("chatModelId")).chatCliEffort)
    }

    @Test fun webSubagentPresetPersistsAndClearsCliEffortCleanly() {
        val modelA = Uuid.random().toString()
        val modelB = Uuid.random().toString()
        val created = mergeWebSubagentPreset(Json.parseToJsonElement(
            """{"key":"writer","name":"Writer","description":"Drafts","systemPrompt":"Write.","modelSelection":"fixed","modelId":"$modelA","cliEffort":"high"}"""
        ).jsonObject)
        assertEquals("high", created.cliEffort)
        val kept = mergeWebSubagentPreset(Json.parseToJsonElement("""{"name":"Writer 2"}""").jsonObject, created)
        assertEquals("high", kept.cliEffort)
        val switchedModel = mergeWebSubagentPreset(Json.parseToJsonElement("""{"modelId":"$modelB"}""").jsonObject, created)
        assertNull(switchedModel.cliEffort)
        val switchedParent = mergeWebSubagentPreset(Json.parseToJsonElement("""{"modelSelection":"parent"}""").jsonObject, created)
        assertNull(switchedParent.cliEffort)
    }
}
