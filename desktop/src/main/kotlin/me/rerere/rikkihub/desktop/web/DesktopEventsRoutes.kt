package me.rerere.rikkihub.desktop.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkihub.desktop.chat.DesktopChatCoordinator
import me.rerere.rikkihub.desktop.storage.DesktopConversationStore
import me.rerere.rikkihub.desktop.storage.DesktopSettingsStore
import me.rerere.rikkihub.desktop.storage.DesktopStoreEvent
import me.rerere.rikkihub.web.runWhileAuthValid
import kotlin.time.Duration.Companion.seconds

private data class DesktopSseEventPayload(
    val event: String,
    val json: String,
)

@OptIn(ExperimentalCoroutinesApi::class)
fun Route.desktopEventsRoutes(
    settingsStore: DesktopSettingsStore,
    conversationStore: DesktopConversationStore,
    coordinator: DesktopChatCoordinator,
    shutdownSignal: StateFlow<Boolean>,
) {
    get("/settings/snapshot") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val snapshot = settingsStore.projectedForWeb()
        call.respondText(
            text = DesktopWebJson.encodeToString(JsonObject.serializer(), snapshot),
            contentType = ContentType.Application.Json,
        )
    }

    sse("/events") {
        heartbeat {
            period = 15.seconds
        }

        val streamSettings = call.request.queryParameters["settings"] == "stream"
        val settingsEvents = if (streamSettings) {
            settingsStore.settingsFlow.map { DesktopSseEventPayload("settings_changed", "{}") }
        } else {
            settingsStore.settingsFlow.map { settings ->
                DesktopSseEventPayload(
                    event = "settings",
                    json = DesktopWebJson.encodeToString(
                        JsonObject.serializer(),
                        DesktopSettingsStore.projectSettingsForWeb(settings),
                    ),
                )
            }.distinctUntilChanged()
        }

        val listInvalidateEvents = merge(
            conversationStore.events
                .filter { it is DesktopStoreEvent.ConversationListInvalidated }
                .map { event ->
                    DesktopSseEventPayload(
                        event = "conversation_list_invalidate",
                        json = DesktopWebJson.encodeToString(
                            DesktopConversationListInvalidateEvent.serializer(),
                            DesktopConversationListInvalidateEvent(
                                assistantId = event.assistantId.toString(),
                                timestamp = event.timestamp,
                            ),
                        ),
                    )
                },
            coordinator.generationListEvents.map { assistantId ->
                DesktopSseEventPayload(
                    event = "conversation_list_invalidate",
                    json = DesktopWebJson.encodeToString(
                        DesktopConversationListInvalidateEvent.serializer(),
                        DesktopConversationListInvalidateEvent(
                            assistantId = assistantId.toString(),
                            timestamp = System.currentTimeMillis(),
                        ),
                    ),
                )
            },
        )

        val folderEvents = settingsStore.settingsFlow
            .map { it.assistantId }
            .distinctUntilChanged()
            .flatMapLatest { assistantId ->
                val initial = flow {
                    val folders = conversationStore.listFolders(assistantId)
                    emit(
                        DesktopSseEventPayload(
                            event = "folders",
                            json = DesktopWebJson.encodeToString(
                                DesktopFolderListEvent.serializer(),
                                DesktopFolderListEvent(
                                    assistantId = assistantId.toString(),
                                    folders = folders.map { it.toDto() },
                                ),
                            ),
                        ),
                    )
                }
                val updates = conversationStore.events
                    .filter { it is DesktopStoreEvent.FoldersChanged && it.assistantId == assistantId }
                    .map { event ->
                        val changed = event as DesktopStoreEvent.FoldersChanged
                        DesktopSseEventPayload(
                            event = "folders",
                            json = DesktopWebJson.encodeToString(
                                DesktopFolderListEvent.serializer(),
                                DesktopFolderListEvent(
                                    assistantId = changed.assistantId.toString(),
                                    folders = changed.folders.map { it.toDto() },
                                ),
                            ),
                        )
                    }
                merge(initial, updates)
            }

        runWhileAuthValid {
            val streamJob = launch {
                merge(settingsEvents, listInvalidateEvents, folderEvents).collect { payload ->
                    send(data = payload.json, event = payload.event)
                }
            }
            val shutdownJob = launch {
                shutdownSignal.first { it }
                streamJob.cancel()
            }
            try {
                streamJob.join()
            } finally {
                shutdownJob.cancel()
            }
        }
    }
}
