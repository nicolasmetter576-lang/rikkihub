package me.rerere.rikkihub.web.routes

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.mergeCollaborationEdit
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkRoutesTest {
    private val main = WorkTask(
        id = "root", conversationId = "chat", operationKey = "private-operation", requestHash = "private-hash", anchor = "original",
        role = "main", label = "Writer", backend = "AGY", contextKey = "private-context",
        payload = "private-payload", autoWake = true, independent = false,
        parentId = null, controlParentId = null, inputId = "input", createdAt = 1L,
        status = WorkStatus.RUNNING, attempt = 2, revision = 7L, lease = "private-lease",
    )

    @Test
    fun `summary excludes all private execution state and keeps only the current control identity`() {
        val view = webWorkTasks(listOf(main)).single()
        val json = JsonInstant.encodeToJsonElement(WebWorkTask.serializer(), view).jsonObject
        assertFalse(json.toString().contains("private-"))
        assertTrue(json.keys.intersect(setOf("lease", "operationKey", "contextKey", "payload")).isEmpty())
        assertEquals(main.attempt, view.attempt)
        assertEquals(main.revision, view.revision)
        assertEquals(main.anchor, view.anchor)
        assertEquals(main.inputId, view.inputId)
    }

    @Test fun failureSummaryDoesNotEchoProviderSecretsOrUntrustedMessages() {
        val failure = main.copy(
            status = WorkStatus.FAILED,
            error = "尚未送达。HTTP 403 https://example.invalid?key=private-value Authorization: Bearer private-header",
        )
        val wire = JsonInstant.encodeToString(webWorkTasks(listOf(failure)))
        assertFalse("Provider messages must not cross the task boundary", wire.contains("private-"))
        assertFalse(wire.contains("example.invalid"))
        assertEquals("HTTP 403", webWorkTasks(listOf(failure)).single().error)
        assertEquals(null, webWorkTasks(listOf(failure.copy(error = "untyped private-content"))).single().error)
    }

    @Test
    fun `tree preview reaches through completed roles but excludes detached branches`() {
        val coordinator = main.copy(
            id = "coordinator", parentId = main.id, controlParentId = main.id, status = WorkStatus.COMPLETED,
        )
        val child = main.copy(id = "reviewer", parentId = coordinator.id, controlParentId = coordinator.id)
        val tasks = listOf(child, coordinator, main)
        val views = webWorkTasks(tasks).associateBy { it.id }
        assertTrue(WorkAction.STOP_TREE in views.getValue(main.id).actions)
        assertFalse(WorkAction.STOP in views.getValue(coordinator.id).actions)
        assertFalse(WorkAction.STOP_TREE in views.getValue(child.id).actions)
        val detached = webWorkTasks(listOf(main, coordinator, child.copy(controlParentId = null)))
        assertTrue(detached.none { WorkAction.STOP_TREE in it.actions })
    }

    @Test
    fun `recovery only offers resume for confirmed interruptions`() {
        val interrupted = main.copy(status = WorkStatus.INTERRUPTED)
        val unknown = main.copy(id = "uncertain", status = WorkStatus.UNKNOWN)
        val (first, second) = webWorkTasks(listOf(interrupted, unknown))
        assertTrue(WorkAction.RESUME in first.actions)
        assertFalse(WorkAction.RESUME in second.actions)
        assertFalse(WorkAction.RETRY in second.actions)
        assertFalse(WorkAction.WAKE in second.actions)
    }

    @Test
    fun `legacy configuration preserves grants and strict settings while accepting edits to known fields`() {
        val current = CollaborationConfig(
            mode = CollaborationMode.FUSION, autoWake = false, activeWake = true, peerMessaging = true,
            allowRedispatch = true, companionSubagents = true, autoContinue = true,
        )
        val old = JsonObject(JsonInstant.encodeToJsonElement(CollaborationConfig.serializer(), CollaborationConfig())
            .jsonObject.filterKeys { it in setOf(
                "mode", "fusionSpecialistId", "stewardModelId", "mainAware", "autoFollow", "enabledSpecialistIds", "instructions",
            ) })
        val merged = withWorkSettings(old, current)
        assertEquals(current.copy(mode = CollaborationMode.SOLO),
            JsonInstant.decodeFromJsonElement(CollaborationConfig.serializer(), merged))
        val revoked = withWorkSettings(JsonObject(old + ("peerMessaging" to JsonPrimitive(false))), current)
        assertFalse(JsonInstant.decodeFromJsonElement(CollaborationConfig.serializer(), revoked).peerMessaging)
        assertEquals(JsonNull, withWorkSettings(JsonNull, current))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a partial legacy update cannot restore default permissions`() {
        withWorkSettings(JsonObject(mapOf("mode" to JsonPrimitive("SOLO"))), CollaborationConfig(mainAware = false), preferenceEdit = true)
    }

    @Test fun `old preference-only clients keep the received baseline without pinning board mode or turning contacts off`() {
        val shown = CollaborationConfig(mode = CollaborationMode.TRINE, allowRedispatch = false, companionSubagents = false)
        val current = CollaborationConfig(instructions = "already saved", overrideFields = setOf("instructions"))
        fun submit(key: String) = JsonInstant.decodeFromJsonElement(CollaborationConfig.serializer(),
            withWorkSettings(JsonObject(mapOf(key to JsonPrimitive(false))), shown, preferenceEdit = true))
        val now = current.over(shown)
        val saved = checkNotNull(current.mergeCollaborationEdit(null, shown, submit("autoFollow"), now, false))
        assertEquals("already saved", saved.instructions)
        assertEquals(setOf("instructions", "autoFollow"), saved.overrideFields)
        assertFalse(saved.autoFollow)
        for (key in listOf("mainAware", "autoWake", "activeWake", "peerMessaging")) {
            assertEquals(current, current.mergeCollaborationEdit(null, shown, submit(key), now, false))
        }
    }
}
