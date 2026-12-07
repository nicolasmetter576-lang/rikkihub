package me.rerere.rikkihub.service

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * 补-3：悬浮球拿 [ChatService.assistiveReplyStartedAt] 的流盯住目标对话。会话空闲被驱逐、之后为同一对话
 * 新建会话时，这条流必须跟到新会话上；只是观察也不能凭空建出一个会话。
 */
@RunWith(AndroidJUnit4::class)
class AssistiveReplyStartedAtInstrumentedTest {
    private val chatService get() = GlobalContext.get().get<ChatService>()

    @Suppress("UNCHECKED_CAST")
    private fun sessions(): ConcurrentHashMap<Uuid, ConversationSession> =
        ChatService::class.java.getDeclaredField("sessions").apply { isAccessible = true }
            .get(chatService) as ConcurrentHashMap<Uuid, ConversationSession>

    @Test
    fun observingDoesNotCreateASession() = runBlocking {
        val id = Uuid.random()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            chatService.assistiveReplyStartedAt(id).stateIn(scope, SharingStarted.Eagerly, null)
            Thread.sleep(300)
            assertFalse("observing created a session", sessions().containsKey(id))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun followsTheSessionCreatedAfterEviction() = runBlocking {
        val id = Uuid.random()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // The chat page holds the conversation while the ball starts watching it.
            chatService.addConversationReference(id)
            val observed = chatService.assistiveReplyStartedAt(id).stateIn(scope, SharingStarted.Eagerly, null)
            Thread.sleep(300)

            // The page is left: the idle session is evicted after the 5 s timeout.
            chatService.removeConversationReference(id)
            Thread.sleep(6_500)
            assertFalse("idle session was not evicted", sessions().containsKey(id))

            // The conversation is opened again: a new session starts a floating-ball reply.
            chatService.addConversationReference(id)
            try {
                sessions().getValue(id).assistiveReplyStartedAt.value = 123L
                Thread.sleep(300)
                assertEquals(123L, observed.value)
            } finally {
                chatService.removeConversationReference(id)
            }
        } finally {
            scope.cancel()
        }
    }
}
