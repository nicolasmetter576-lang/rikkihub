package me.rerere.rikkihub.data.board

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpSession
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BoardLeaseTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun independentChannelsKeepTheirOptionsAndCanOverlap() = runTest {
        val target = BoardAgyHost.Target("host", "g1", CliAgent.BUILT_IN.single { it.id == CliAgent.AGY },
            ConversationCliSession(CliAgent.AGY, modelId = "first"))
        val other = target.copy(cli = target.cli.copy(modelId = "second"))
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        var starts = 0
        val host = BoardAgyHost(temp.root, InMemoryBoardStewardDAO(), backgroundScope) { _, _ ->
            starts++
            object : BoardAgyHost.Process {
                override val session: AcpSession get() = error("No transport in lease test")
                override val bridge = AcpLocalBridge()
                override val isAlive = true
                override suspend fun <T> operation(block: suspend () -> T) = block()
                override suspend fun close() = bridge.close()
            }
        }
        val a = async {
            host.lease(target) {
                first.complete(Unit)
                withTimeout(2_000) { second.await() }
                assertEquals("first", it.target.cli.modelId)
            }
        }
        first.await()
        host.lease(other) {
            assertEquals("second", it.target.cli.modelId)
            second.complete(Unit)
        }
        a.await()
        assertEquals(1, starts)
    }
}
