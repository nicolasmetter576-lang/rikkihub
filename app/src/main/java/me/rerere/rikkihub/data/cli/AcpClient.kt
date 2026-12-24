package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.cli.ReopenResult.Step
import me.rerere.rikkihub.utils.JsonInstant
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** A JSON-RPC error returned by the agent, or one we return to it from a request handler. */
class AcpException(val code: Int, message: String, val data: JsonElement? = null) : Exception(message) {
    companion object {
        const val AUTH_REQUIRED = -32000
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602
        const val INTERNAL_ERROR = -32603
    }
}

/** The agent's stdout ended (process exited, crashed, or sent an oversized frame). */
class AcpClosedException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A control or handshake ACP request exceeded its deadline without a response. */
class AcpTimeoutException(val method: String, val timeoutMs: Long) :
    IOException("ACP request '$method' timed out after ${timeoutMs}ms")

internal enum class AcpErrorKind { AUTH_REQUIRED, SESSION_NOT_FOUND, TRANSIENT, PROTOCOL_REJECTED }

private val AUTH_ERROR_PATTERN = Regex(
    """(?i)\b(auth(?:entication)?\s+required|unauthenticated|unauthorized|not\s+logged\s+in|login\s+required|invalid\s+api\s+key|token\s+expired|oauth|401)\b"""
)
private val SESSION_NOT_FOUND_PATTERN = Regex(
    """(?i)(not\s+found|no\s+such\s+session|does\s+not\s+exist|unknown\s+session|invalid\s+session|failed\s+to\s+read\s+session|session.*corrupt|trajectory.*not\s+found)"""
)

internal fun classifyAcpError(error: Throwable): AcpErrorKind = when (error) {
    is AcpException -> {
        val detail = buildString {
            append(error.message.orEmpty())
            if (error.data != null) {
                append('\n')
                append(error.data)
            }
        }
        when {
            error.code == AcpException.AUTH_REQUIRED || AUTH_ERROR_PATTERN.containsMatchIn(detail) ->
                AcpErrorKind.AUTH_REQUIRED
            error.code == AcpException.METHOD_NOT_FOUND ->
                AcpErrorKind.PROTOCOL_REJECTED
            SESSION_NOT_FOUND_PATTERN.containsMatchIn(detail) ->
                AcpErrorKind.SESSION_NOT_FOUND
            error.code == AcpException.INVALID_PARAMS ->
                AcpErrorKind.PROTOCOL_REJECTED
            else -> AcpErrorKind.TRANSIENT
        }
    }
    is AcpClosedException, is AcpTimeoutException, is IOException -> AcpErrorKind.TRANSIENT
    else -> AcpErrorKind.TRANSIENT
}

private val REOPEN_BUSY = Regex("""(?i)\b(busy|locked|in use|already (?:open|active|running)|sqlite_busy|sqlite_locked)\b""")
private val REOPEN_CONNECTION = Regex(
    """(?i)\b(connection (?:lost|closed|refused|reset)|broken pipe|timed out|deadline exceeded|unexpected eof)\b"""
)
private val REOPEN_MISSING = Regex(
    """(?i)\b(?:no such|unknown) (?:session|trajectory|conversation)\b|\b(?:session|trajectory|conversation)(?: id)?(?: <id>)? (?:not found|does not exist)\b"""
)
private val REOPEN_CORRUPT = Regex(
    """(?i)\b(?:database disk image is malformed|file is not a database|sqlite_corrupt|(?:session|trajectory|conversation)(?: <id>)? (?:is )?corrupt(?:ed)?)\b"""
)

/** Model, tool and directory lookup failures also say "not found". Keep them out of loss evidence. */
internal fun AcpException.reopenStep(sessionId: String): Step {
    if (classifyAcpError(this) == AcpErrorKind.AUTH_REQUIRED) return Step.AUTH_REQUIRED
    if (code == AcpException.METHOD_NOT_FOUND) return Step.UNSUPPORTED
    val detail = listOfNotNull(message, (data as? JsonObject)?.str("message"), (data as? JsonPrimitive)?.contentOrNull)
        .joinToString("\n").replace(sessionId, "<id>")
    return when {
        REOPEN_BUSY.containsMatchIn(detail) -> Step.BUSY
        REOPEN_CONNECTION.containsMatchIn(detail) -> Step.CONNECTION
        code == AcpException.INVALID_PARAMS -> Step.REJECTED
        REOPEN_CORRUPT.containsMatchIn(detail) -> Step.CORRUPT
        REOPEN_MISSING.containsMatchIn(detail) -> Step.MISSING
        detail.contains("failed to read session <id>", ignoreCase = true) -> Step.UNREADABLE
        else -> Step.FAILED
    }
}

/**
 * JSON-RPC 2.0 over newline-delimited stdio, the ACP transport.
 *
 * - Our requests use numeric ids; responses complete them, and all of them fail with
 *   [AcpClosedException] once stdout ends.
 * - Agent→client requests run [onRequest] in their own coroutine (a permission prompt may wait
 *   for the user); its result or [AcpException] becomes the response.
 * - Notifications run [onNotification] on the reader, in arrival order; keep it non-blocking.
 * - stderr is drained continuously; the last [STDERR_TAIL_CHARS] characters are kept for diagnostics.
 */
class AcpClient(
    private val input: InputStream,
    output: OutputStream,
    private val stderr: InputStream,
    private val scope: CoroutineScope,
    private val onRequest: suspend (method: String, params: JsonObject) -> JsonElement,
    private val onNotification: (method: String, params: JsonObject) -> Unit,
    private val permissionGuard: ((String) -> (() -> Boolean))? = null,
) {
    private val frameReader = AcpFrameReader(input)
    private val output = output.buffered()
    private val writeMutex = Mutex()
    private val nextId = AtomicLong(1)
    private class Pending(val beforeResume: ((JsonElement) -> Unit)?) {
        val response = CompletableDeferred<JsonElement>()
    }

    private val pending = ConcurrentHashMap<Long, Pending>()
    private val failure = AtomicReference<AcpClosedException?>(null)
    private val stderrTail = StringBuilder()

    // A failed request can resume on another thread before the reader has drained the pending map.
    internal val isClosed: Boolean get() = failure.get() != null

    /** Completes when stdout has ended; the value says why. */
    val closed = CompletableDeferred<AcpClosedException>()

    private lateinit var readers: List<Job>

    fun start() {
        readers = listOf(
            scope.launch(Dispatchers.IO) { readStdout() },
            scope.launch(Dispatchers.IO) { readStderr() },
        )
    }

    suspend fun request(
        method: String,
        params: JsonElement? = JsonObject(emptyMap()),
        timeoutMs: Long? = null,
        onWriting: (() -> Unit)? = null,
        beforeResume: ((JsonElement) -> Unit)? = null,
    ): JsonElement {
        val response = call(method, params, onWriting = onWriting, beforeResume = beforeResume)
        return try {
            if (timeoutMs != null) {
                withTimeoutOrNull(timeoutMs) { response.await() }
                    ?: throw AcpTimeoutException(method, timeoutMs)
            } else {
                response.await()
            }
        } finally {
            if (!response.isCompleted) response.cancel()
        }
    }

    /** Sends a request; the response can still be awaited after the caller was cancelled (prompt turns). */
    suspend fun call(
        method: String,
        params: JsonElement? = JsonObject(emptyMap()),
        beforeOutput: (suspend () -> Unit)? = null,
        timeoutMs: Long? = null,
        onFinalSyncCheck: (() -> Unit)? = null,
        onWriting: (() -> Unit)? = null,
        onRevertUnwritten: (suspend () -> Unit)? = null,
        onSettled: (() -> Unit)? = null,
        beforeResume: ((JsonElement) -> Unit)? = null,
    ): Deferred<JsonElement> {
        failure.get()?.let { throw it }
        val id = nextId.getAndIncrement()
        val entry = Pending(beforeResume)
        val response = entry.response
        pending[id] = entry
        response.invokeOnCompletion {
            pending.remove(id)
            onSettled?.invoke()
        }
        // Closing between the check above and registration: fail it here, the reader has already swept.
        failure.get()?.let {
            response.completeExceptionally(it)
            return response
        }
        try {
            write(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    if (params != null) put("params", params)
                },
                beforeOutput = beforeOutput,
                onFinalSyncCheck = onFinalSyncCheck,
                onWriting = onWriting,
                onRevertUnwritten = onRevertUnwritten,
            )
        } catch (error: Throwable) {
            response.completeExceptionally(error)
            throw error
        }
        if (timeoutMs != null) {
            val timer = scope.launch {
                delay(timeoutMs)
                if (response.completeExceptionally(AcpTimeoutException(method, timeoutMs))) {
                    pending.remove(id)
                }
            }
            response.invokeOnCompletion { timer.cancel() }
        }
        return response
    }

    suspend fun notify(method: String, params: JsonObject) {
        failure.get()?.let { throw it }
        write(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        })
    }

    fun stderrTail(): String = synchronized(stderrTail) { stderrTail.toString() }

    /** Waits for both readers to reach EOF (after the process has been told to close). */
    suspend fun awaitReaders() {
        readers.forEach { it.join() }
    }

    private suspend fun write(
        frame: JsonObject,
        beforeOutput: (suspend () -> Unit)? = null,
        onFinalSyncCheck: (() -> Unit)? = null,
        onWriting: (() -> Unit)? = null,
        onRevertUnwritten: (suspend () -> Unit)? = null,
        permissionCurrent: (() -> Boolean)? = null,
    ) {
        fun encode(value: JsonObject) = (JsonInstant.encodeToString(JsonObject.serializer(), value) + "\n").toByteArray()
        val bytes = encode(frame)
        writeMutex.withLock {
            try {
                withContext(Dispatchers.IO) {
                    val params = if (frame.str("method") == "session/prompt") frame.obj("params") else null
                    val provider = if (params != null) currentCoroutineContext()[AgyProviderAttempt] else null
                    val native = params != null && provider == null
                    val prompt = if (native) currentCoroutineContext()[FreehandPrompt] else null
                    val revision = if (native) currentCoroutineContext()[AgyRevisionSend] else null
                    suspend fun prepare() {
                        failure.get()?.let { throw it }
                        revision?.beforeWrite(checkNotNull(params), markAttempt = false)
                        beforeOutput?.invoke()
                    }
                    fun send() {
                        failure.get()?.let { throw it }
                        onFinalSyncCheck?.invoke()
                        onWriting?.invoke()
                        revision?.writing()
                        provider?.writing()
                        try {
                            // A user can stop this turn while its permission reply waits for stdin.
                            val outgoing = if (permissionCurrent != null && !permissionCurrent()) {
                                encode(buildJsonObject {
                                    put("jsonrpc", "2.0")
                                    put("id", frame.getValue("id"))
                                    put("result", AcpPermissionOutcome.Cancelled.response())
                                })
                            } else bytes
                            output.write(outgoing)
                            output.flush()
                        } catch (error: IOException) {
                            // A failed flush may leave part of this frame in the buffer. Never
                            // flush it a second time with a later request or permission reply.
                            val closed = AcpClosedException("Agent stdin closed", error)
                            failure.compareAndSet(null, closed)
                            pending.values.forEach { it.response.completeExceptionally(closed) }
                            throw closed
                        }
                    }
                    try {
                        if (prompt == null) {
                            prepare()
                            send()
                        } else prompt.write(params?.str("sessionId"), beforeOutput = ::prepare, send = ::send)
                    } catch (error: Throwable) {
                        withContext(kotlinx.coroutines.NonCancellable) {
                            try {
                                onRevertUnwritten?.invoke()
                            } catch (_: Throwable) {
                                // Rollback failed: treat as possibly written so no retry loop can reissue.
                                revision?.writing()
                                provider?.writing()
                                revision?.dispatch?.markRollbackFailed()
                                provider?.dispatch?.markRollbackFailed()
                            }
                        }
                        throw error
                    }
                }
            } catch (error: IOException) {
                throw failure.get() ?: AcpClosedException("Agent stdin closed", error)
            }
        }
    }

    private suspend fun readStdout() {
        val reason = try {
            while (true) {
                val line = runInterruptible { frameReader.readFrame() } ?: break
                if (line.isBlank()) continue
                val frame = runCatching { JsonInstant.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                dispatch(frame)
            }
            AcpClosedException("Agent exited")
        } catch (error: AcpFrameTooLargeException) {
            AcpClosedException("Agent sent a frame larger than ${MAX_FRAME_BYTES / (1024 * 1024)} MiB", error)
        } catch (error: Exception) {
            AcpClosedException("Agent stdout failed", error)
        }
        failure.compareAndSet(null, reason)
        val final = failure.get()!!
        pending.values.forEach { it.response.completeExceptionally(final) }
        closed.complete(final)
    }

    private suspend fun dispatch(frame: JsonObject) {
        val method = (frame["method"] as? JsonPrimitive)?.contentOrNull
        val id = frame["id"]?.takeUnless { it is JsonNull }
        val params = frame["params"] as? JsonObject ?: JsonObject(emptyMap())
        when {
            // Capture the permission's turn before the reader consumes a later prompt response.
            method != null && id != null -> scope.launch(start = CoroutineStart.UNDISPATCHED) { answer(id, method, params) }
            method != null -> runCatching { onNotification(method, params) }
            id != null -> {
                val call = (id as? JsonPrimitive)?.longOrNull?.let { pending.remove(it) } ?: return
                val waiter = call.response
                val error = frame["error"] as? JsonObject
                if (error != null) {
                    waiter.completeExceptionally(
                        AcpException(
                            code = (error["code"] as? JsonPrimitive)?.intOrNull ?: AcpException.INTERNAL_ERROR,
                            message = (error["message"] as? JsonPrimitive)?.contentOrNull ?: "Invalid ACP error",
                            data = error["data"],
                        )
                    )
                } else {
                    val result = frame["result"] ?: JsonNull
                    try {
                        call.beforeResume?.invoke(result)
                        waiter.complete(result)
                    } catch (error: Exception) {
                        waiter.completeExceptionally(error)
                    }
                }
            }
        }
    }

    private suspend fun answer(id: JsonElement, method: String, params: JsonObject) {
        val current = if (method == "session/request_permission") {
            params.str("sessionId")?.let { permissionGuard?.invoke(it) }
        } else null
        val reply = try {
            val result = if (current != null && !current()) AcpPermissionOutcome.Cancelled.response() else onRequest(method, params)
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val acp = error as? AcpException
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("error", buildJsonObject {
                    put("code", acp?.code ?: AcpException.INTERNAL_ERROR)
                    put("message", acp?.message ?: "ACP request handler failed")
                })
            }
        }
        runCatching { write(reply, permissionCurrent = current) }
    }

    private fun readStderr() {
        val buffer = ByteArray(4096)
        runCatching {
            while (true) {
                val n = stderr.read(buffer)
                if (n < 0) break
                val text = String(buffer, 0, n)
                synchronized(stderrTail) {
                    stderrTail.append(text)
                    if (stderrTail.length > STDERR_TAIL_CHARS) {
                        stderrTail.delete(0, stderrTail.length - STDERR_TAIL_CHARS)
                    }
                }
            }
        }
    }

    companion object {
        const val MAX_FRAME_BYTES = 16 * 1024 * 1024
        const val STDERR_TAIL_CHARS = 64 * 1024
    }
}

internal class AcpFrameTooLargeException : IOException()

/**
 * Stateful 8 KiB block-buffered `\n`-delimited UTF-8 frame reader.
 * Single-reader (called serially from `readStdout`); preserves unread trailing bytes in [buffer]
 * across coalesced frames and enforces [maxFrameBytes] before terminating `\n` or EOF.
 */
internal class AcpFrameReader(
    private val input: InputStream,
    private val maxFrameBytes: Int = AcpClient.MAX_FRAME_BYTES,
) {
    private val buffer = ByteArray(BUFFER_SIZE)
    private var pos = 0
    private var limit = 0
    private var carry = ByteArrayOutputStream(INITIAL_CARRY_BYTES)

    fun readFrame(): String? {
        while (true) {
            if (pos >= limit) {
                val n = input.read(buffer)
                if (n < 0) {
                    if (carry.size() == 0) return null
                    val frame = carry.toByteArray().decodeToString()
                    resetCarry()
                    return frame
                }
                if (n == 0) continue
                pos = 0
                limit = n
            }

            var nl = -1
            for (i in pos until limit) {
                if (buffer[i] == '\n'.code.toByte()) {
                    nl = i
                    break
                }
            }

            if (nl >= 0) {
                val segLen = nl - pos
                if (carry.size().toLong() + segLen > maxFrameBytes) {
                    pos = nl + 1
                    resetCarry()
                    throw AcpFrameTooLargeException()
                }
                if (carry.size() == 0) {
                    val frame = String(buffer, pos, segLen, Charsets.UTF_8)
                    pos = nl + 1
                    return frame
                }
                carry.write(buffer, pos, segLen)
                pos = nl + 1
                val frame = carry.toByteArray().decodeToString()
                resetCarry()
                return frame
            } else {
                val rem = limit - pos
                if (carry.size().toLong() + rem > maxFrameBytes) {
                    pos = limit
                    resetCarry()
                    throw AcpFrameTooLargeException()
                }
                carry.write(buffer, pos, rem)
                pos = limit
            }
        }
    }

    private fun resetCarry() {
        if (carry.size() > SHRINK_CARRY_THRESHOLD) {
            carry = ByteArrayOutputStream(INITIAL_CARRY_BYTES)
        } else {
            carry.reset()
        }
    }

    private companion object {
        const val BUFFER_SIZE = 8192
        const val INITIAL_CARRY_BYTES = 1024
        const val SHRINK_CARRY_THRESHOLD = 64 * 1024
    }
}
