package me.rerere.rikkihub.data.ai.tools.codemode

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.tavern.token.TokenCounter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

enum class CodemodeRunStatus {
    COMPLETED,
    FAILED,
    ABORTED,
    TIMED_OUT,
}

data class CodemodeToolCallResult(
    val ok: Boolean,
    val value: JsonElement = JsonNull,
    val error: String? = null,
    val code: String? = null,
    val locked: Boolean = false,
)

data class CodemodeImageRequest(
    val ref: String? = null,
    val dataUrl: String? = null,
)

data class CodemodeStoreDelta(
    val set: Map<String, JsonElement> = emptyMap(),
    val delete: List<String> = emptyList(),
) {
    fun isEmpty(): Boolean = set.isEmpty() && delete.isEmpty()
}

data class CodemodeSandboxConfig(
    val memoryLimitBytes: Long = DEFAULT_MEMORY_LIMIT_BYTES,
    val maxStackBytes: Long = DEFAULT_MAX_STACK_BYTES,
    val vmAcquireTimeoutMs: Long = DEFAULT_VM_ACQUIRE_TIMEOUT_MS,
    val jsSliceTimeoutMs: Long = DEFAULT_JS_SLICE_TIMEOUT_MS,
    val heartbeatPollMs: Long = DEFAULT_HEARTBEAT_POLL_MS,
    val hostJoinTimeoutMs: Long = DEFAULT_HOST_JOIN_TIMEOUT_MS,
    val maxInFlightHostCalls: Int = MAX_IN_FLIGHT_HOST_CALLS,
    val maxTotalHostCalls: Int = MAX_TOTAL_HOST_CALLS,
    val maxTotalArgsBytes: Long = MAX_TOTAL_ARGS_BYTES,
    val maxSingleResultChars: Int = MAX_SINGLE_RESULT_CHARS,
    val maxTotalOutputChars: Int = MAX_TOTAL_OUTPUT_CHARS,
    val maxOutputItems: Int = MAX_OUTPUT_ITEMS,
    val maxStoreDeltaBytes: Int = MAX_STORE_DELTA_BYTES,
    val maxStoreBranchBytes: Int = MAX_STORE_BRANCH_BYTES,
) {
    companion object {
        const val DEFAULT_MEMORY_LIMIT_BYTES = 64L * 1024 * 1024
        const val LOW_RAM_MEMORY_LIMIT_BYTES = 32L * 1024 * 1024
        const val DEFAULT_MAX_STACK_BYTES = 256L * 1024
        const val DEFAULT_VM_ACQUIRE_TIMEOUT_MS = 30_000L
        const val DEFAULT_JS_SLICE_TIMEOUT_MS = 15_000L
        const val DEFAULT_HEARTBEAT_POLL_MS = 250L
        const val DEFAULT_HOST_JOIN_TIMEOUT_MS = 5_000L
        const val MAX_IN_FLIGHT_HOST_CALLS = 32
        const val MAX_TOTAL_HOST_CALLS = 256
        const val MAX_TOTAL_ARGS_BYTES = 2L * 1024 * 1024
        const val MAX_SINGLE_RESULT_CHARS = 256 * 1024
        const val MAX_TOTAL_OUTPUT_CHARS = 4 * 1024 * 1024
        const val MAX_OUTPUT_ITEMS = 20_000
        const val MAX_STORE_DELTA_BYTES = 32 * 1024
        const val MAX_STORE_BRANCH_BYTES = 64 * 1024
    }
}

data class CodemodeSandboxResult(
    val status: CodemodeRunStatus,
    val outputText: String,
    val fullOutputSpilledPath: String? = null,
    val truncated: Boolean = false,
    val imageRequests: List<CodemodeImageRequest> = emptyList(),
    val storeDelta: CodemodeStoreDelta = CodemodeStoreDelta(),
    val wallTimeMs: Long = 0L,
    val errorMessage: String? = null,
    val hadUnsettledHostCalls: Boolean = false,
)

/**
 * Pure-Kotlin QuickJS Codemode sandbox (v2.2).
 *
 * Key invariants:
 * - Dedicated single-thread serial dispatcher per active VM so QuickJS root evaluation, JS
 *   continuations, and QuickJS job dispatching stay on 1 thread while blocking host tools run on
 *   [Dispatchers.IO].
 * - Independent pure-Kotlin heartbeat monitor detects JS busy-loops (initial, post-Promise, or
 *   unawaited `tools.slow(); while(true){}`) without touching `rootEvaluationMutex` or false-killing
 *   legitimate slow IO tools.
 * - Sync-bridge reservation (`__cmReserve`) enforces in-flight/total/args quotas BEFORE QuickJS
 *   allocates an async coroutine Job, and immediately blocks new admissions once Kotlin enters
 *   FINISHING state (immune to `try { exit() } catch {}`).
 * - `finish()` calls BOTH `runCatching { quickJs.interruptEvaluation() }` AND `evalJob.cancel()`
 *   to wake suspended `runtimeProgress.first`, and tears down in strict NonCancellable order:
 *   stop watchdog -> join evalJob & host jobs -> close QuickJs -> shutdown VM executor -> release VM slot.
 */
class CodemodeQuickJsSandbox(
    maxConcurrentVms: Int = 2,
    private val config: CodemodeSandboxConfig = CodemodeSandboxConfig(),
) {
    private val vmSemaphore = Semaphore(maxConcurrentVms.coerceAtLeast(1))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private enum class VmState { RUNNING, FINISHING, CLOSED }

    private enum class TerminationReason {
        NATURAL_OK,
        EXPLICIT_EXIT,
        SCRIPT_ERROR,
        OUTPUT_LIMIT,
        JS_SLICE_TIMEOUT,
        WALL_TIMEOUT,
        EXTERNAL_CANCEL,
    }

    @OptIn(InternalCoroutinesApi::class)
    suspend fun execute(
        rawCode: String,
        tools: List<CodemodeToolDescriptor>,
        initialStore: Map<String, JsonElement> = emptyMap(),
        isRemoteWorkspace: Boolean = false,
        defaultTimeoutOverrideMs: Long? = null,
        maxTimeoutOverrideMs: Long? = null,
        businessContextElements: CoroutineContext = EmptyCoroutineContext,
        onInvokeTool: suspend (seq: Int, tool: CodemodeToolDescriptor, args: JsonElement) -> CodemodeToolCallResult,
        onSpillFullOutput: (suspend (fullText: String) -> String?)? = null,
    ): CodemodeSandboxResult {
        val startNanos = System.nanoTime()
        val parsed = try {
            CodemodeSourceParser.parse(
                rawCode = rawCode,
                isRemoteWorkspace = isRemoteWorkspace,
                defaultTimeoutOverrideMs = defaultTimeoutOverrideMs,
                maxTimeoutOverrideMs = maxTimeoutOverrideMs,
            )
        } catch (e: CodemodeSourceException) {
            return CodemodeSandboxResult(
                status = CodemodeRunStatus.FAILED,
                outputText = "Error: ${e.message}",
                wallTimeMs = elapsedMs(startNanos),
                errorMessage = e.message,
            )
        }

        val acquired = withTimeoutOrNull(config.vmAcquireTimeoutMs) {
            vmSemaphore.acquire()
            true
        } ?: false
        if (!acquired) {
            return CodemodeSandboxResult(
                status = CodemodeRunStatus.TIMED_OUT,
                outputText = "Error: Timed out waiting for a free Codemode JS runtime slot (${config.vmAcquireTimeoutMs}ms).",
                wallTimeMs = elapsedMs(startNanos),
                errorMessage = "VM semaphore acquire timeout",
            )
        }

        var vmExecutorHandle: java.util.concurrent.ExecutorService? = null
        var vmDispatcherHandle: kotlinx.coroutines.ExecutorCoroutineDispatcher? = null
        var quickJsHandle: QuickJs? = null
        var parentCancelHandle: kotlinx.coroutines.DisposableHandle? = null
        var watchdogJob: Job? = null
        var evalJob: Job? = null
        var hadUnsettledHostCalls = false
        var externalCancelled = false

        val state = AtomicReference(VmState.RUNNING)
        val terminationReason = AtomicReference<TerminationReason?>(null)
        val scriptDone = AtomicBoolean(false)
        val scriptError = AtomicReference<String?>(null)
        val activeHostJobs = ConcurrentHashMap<Int, Job>()

        val textOutputs = mutableListOf<String>()
        val consoleLines = mutableListOf<String>()
        val imageRequests = mutableListOf<CodemodeImageRequest>()
        val outputLock = Any()
        var totalOutputChars = 0
        var totalOutputItems = 0

        // Working copy of branch store (only committed into CodemodeSandboxResult on success).
        val workingStore = LinkedHashMap<String, JsonElement>(initialStore)
        val storeSetKeys = LinkedHashSet<String>()
        val storeDeletedKeys = LinkedHashSet<String>()
        val storeLock = Any()
        var storeDeltaBytes = 0

        val evalJobRef = AtomicReference<Job?>(null)

        try {
            val vmExecutor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "codemode-qjs-${vmThreadCounter.incrementAndGet()}").apply { isDaemon = true }
            }
            vmExecutorHandle = vmExecutor
            val vmDispatcher = vmExecutor.asCoroutineDispatcher()
            vmDispatcherHandle = vmDispatcher
            val quickJs = QuickJs.create(vmDispatcher).apply {
                memoryLimit = config.memoryLimitBytes
                maxStackSize = config.maxStackBytes
                evaluationTimeoutMillis = parsed.timeoutMs
            }
            quickJsHandle = quickJs

            val bm25 = CodemodeBm25Index(tools)
            val toolsByStableId = tools.associateBy { it.stableId }
            val sanitizedBusinessCtx = stripJobAndDispatcher(businessContextElements) + CodemodeExecutionElement

            val seqCounter = AtomicInteger(0)
            val inFlightCount = AtomicInteger(0)
            val totalCallsCount = AtomicInteger(0)
            val totalArgsBytes = AtomicLong(0L)
            val reservedSeqs = ConcurrentHashMap<Int, String>()

        fun finish(reason: TerminationReason) {
            if (!state.compareAndSet(VmState.RUNNING, VmState.FINISHING)) return
            terminationReason.set(reason)
            if (reason != TerminationReason.NATURAL_OK) {
                runCatching { quickJs.interruptEvaluation() }
                evalJobRef.get()?.cancel()
            }
            for (job in activeHostJobs.values) {
                job.cancel()
            }
        }

        fun checkOutputBudgetLocked(addedChars: Int): String? {
            if (state.get() != VmState.RUNNING) return "Script execution has already ended"
            totalOutputItems++
            totalOutputChars += addedChars
            if (totalOutputItems > config.maxOutputItems || totalOutputChars > config.maxTotalOutputChars) {
                finish(TerminationReason.OUTPUT_LIMIT)
                return "Output hard limit exceeded (${config.maxTotalOutputChars} chars / ${config.maxOutputItems} items)"
            }
            return null
        }

        // Sync bridges (strictly O(1), non-blocking)
        quickJs.function("__cmReserve") { args ->
            if (state.get() != VmState.RUNNING) {
                return@function "ERR:Script execution has already ended"
            }
            val stableId = args.getOrNull(0) as? String
                ?: return@function "ERR:Missing tool identifier"
            val argsJson = args.getOrNull(1) as? String ?: "{}"
            val argBytes = argsJson.toByteArray(Charsets.UTF_8).size.toLong()

            if (toolsByStableId[stableId] == null) {
                return@function "ERR:Tool '$stableId' is not available in this script"
            }
            val newTotal = totalCallsCount.incrementAndGet()
            if (newTotal > config.maxTotalHostCalls) {
                totalCallsCount.decrementAndGet()
                return@function "ERR:Maximum tool calls per script (${config.maxTotalHostCalls}) exceeded"
            }
            val newInFlight = inFlightCount.incrementAndGet()
            if (newInFlight > config.maxInFlightHostCalls) {
                inFlightCount.decrementAndGet()
                totalCallsCount.decrementAndGet()
                return@function "ERR:Maximum concurrent pending tool calls (${config.maxInFlightHostCalls}) exceeded"
            }
            val newArgsBytes = totalArgsBytes.addAndGet(argBytes)
            if (newArgsBytes > config.maxTotalArgsBytes) {
                totalArgsBytes.addAndGet(-argBytes)
                inFlightCount.decrementAndGet()
                totalCallsCount.decrementAndGet()
                return@function "ERR:Cumulative tool arguments size limit (${config.maxTotalArgsBytes} bytes) exceeded"
            }
            val seq = seqCounter.incrementAndGet()
            reservedSeqs[seq] = stableId
            "OK:$seq"
        }

        quickJs.asyncFunction("__cmInvoke") { args ->
            val seq = (args.getOrNull(0) as? String)?.toIntOrNull()
                ?: return@asyncFunction encodeToolResult(CodemodeToolCallResult(ok = false, error = "Invalid call sequence"))
            val expectedStableId = reservedSeqs.remove(seq)
                ?: return@asyncFunction encodeToolResult(CodemodeToolCallResult(ok = false, error = "Unreserved tool call #$seq"))
            val bridgeJob = currentCoroutineContext().job
            activeHostJobs[seq] = bridgeJob
            try {
                if (state.get() != VmState.RUNNING) {
                    return@asyncFunction encodeToolResult(CodemodeToolCallResult(ok = false, error = "Script execution has already ended"))
                }
                val tool = toolsByStableId[expectedStableId]
                    ?: return@asyncFunction encodeToolResult(CodemodeToolCallResult(ok = false, error = "Unknown tool $expectedStableId"))
                val argsJson = args.getOrNull(2) as? String ?: "{}"
                val parsedArgs = try {
                    json.parseToJsonElement(argsJson)
                } catch (e: Exception) {
                    return@asyncFunction encodeToolResult(CodemodeToolCallResult(ok = false, error = "Invalid JSON arguments: ${e.message}"))
                }
                val result = withContext(Dispatchers.IO + sanitizedBusinessCtx) {
                    onInvokeTool(seq, tool, parsedArgs)
                }
                encodeBoundedToolResult(result)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                encodeToolResult(CodemodeToolCallResult(ok = false, error = t.message ?: t::class.simpleName ?: "Tool error"))
            } finally {
                activeHostJobs.remove(seq)
                inFlightCount.decrementAndGet()
            }
        }

        quickJs.asyncFunction("__cmDiscover") { args ->
            if (state.get() != VmState.RUNNING) return@asyncFunction "null"
            val op = args.getOrNull(0) as? String ?: return@asyncFunction "null"
            val payload = args.getOrNull(1) as? String ?: "{}"
            val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: JsonObject(emptyMap())
            when (op) {
                "search" -> {
                    val query = obj["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val limit = obj["limit"]?.jsonPrimitive?.intOrNull ?: 8
                    val ns = obj["namespace"]?.jsonPrimitive?.contentOrNull
                    val hits = bm25.search(query, limit, ns)
                    buildJsonArray {
                        for (hit in hits) {
                            add(
                                buildJsonObject {
                                    put("name", hit.jsIdentifier)
                                    put("originalName", hit.originalName)
                                    put("namespace", hit.namespace)
                                    put("description", hit.description.take(240))
                                    put("signature", CodemodeDeclarationRenderer.renderToolSignature(hit))
                                }
                            )
                        }
                    }.toString()
                }
                "tool" -> {
                    val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val found = bm25.findByName(name)
                    if (found == null) "null" else buildJsonObject {
                        put("name", found.jsIdentifier)
                        put("originalName", found.originalName)
                        put("namespace", found.namespace)
                        put("description", found.description)
                        put("declaration", CodemodeDeclarationRenderer.renderToolDetail(found))
                    }.toString()
                }
                "namespace" -> {
                    val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val list = bm25.describeNamespace(name)
                    buildJsonObject {
                        put("namespace", name)
                        put("count", list.size)
                        put(
                            "tools",
                            buildJsonArray {
                                for (t in list) {
                                    add(
                                        buildJsonObject {
                                            put("name", t.jsIdentifier)
                                            put("originalName", t.originalName)
                                            put("description", t.description.take(200))
                                            put("signature", CodemodeDeclarationRenderer.renderToolSignature(t))
                                        }
                                    )
                                }
                            },
                        )
                    }.toString()
                }
                else -> "null"
            }
        }

        quickJs.function("__cmOutput") { args ->
            val kind = args.getOrNull(0) as? String ?: return@function "Invalid output kind"
            val payload = args.getOrNull(1) as? String ?: ""
            synchronized(outputLock) {
                val err = checkOutputBudgetLocked(payload.length)
                if (err != null) return@function err
                when (kind) {
                    "text", "return" -> textOutputs += payload
                    "image" -> {
                        val obj = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
                        val ref = obj?.get("ref")?.jsonPrimitive?.contentOrNull
                        val dataUrl = obj?.get("dataUrl")?.jsonPrimitive?.contentOrNull
                        if (ref == null && dataUrl == null) {
                            return@function "image() expects a tool image handle { ref } or a base64 data: URL string"
                        }
                        imageRequests += CodemodeImageRequest(ref = ref, dataUrl = dataUrl)
                    }
                }
                null
            }
        }

        quickJs.function("__cmConsole") { args ->
            val level = (args.getOrNull(0) as? String ?: "log").uppercase()
            val message = args.getOrNull(1) as? String ?: ""
            val line = "[$level] $message"
            synchronized(outputLock) {
                val err = checkOutputBudgetLocked(line.length)
                if (err != null) return@function err
                consoleLines += line
                null
            }
        }

        quickJs.function("__cmStore") { args ->
            if (state.get() != VmState.RUNNING) return@function "Script execution has already ended"
            val key = args.getOrNull(0) as? String ?: return@function "Missing store key"
            val isDelete = (args.getOrNull(1) as? String) == "1"
            val encoded = args.getOrNull(2) as? String ?: ""
            synchronized(storeLock) {
                if (isDelete) {
                    workingStore.remove(key)
                    storeSetKeys.remove(key)
                    storeDeletedKeys.add(key)
                    return@function null
                }
                val elem = try {
                    json.parseToJsonElement(encoded)
                } catch (e: Exception) {
                    return@function "store() value is not valid JSON: ${e.message}"
                }
                val entryBytes = key.toByteArray(Charsets.UTF_8).size + encoded.toByteArray(Charsets.UTF_8).size
                if (storeDeltaBytes + entryBytes > config.maxStoreDeltaBytes) {
                    return@function "store() per-run delta exceeds limit (${config.maxStoreDeltaBytes} bytes)"
                }
                val candidate = LinkedHashMap(workingStore).apply { put(key, elem) }
                val totalBytes = JsonObject(candidate).toString().toByteArray(Charsets.UTF_8).size
                if (totalBytes > config.maxStoreBranchBytes) {
                    return@function "store() active branch total exceeds limit (${config.maxStoreBranchBytes} bytes)"
                }
                workingStore[key] = elem
                storeDeletedKeys.remove(key)
                storeSetKeys.add(key)
                storeDeltaBytes += entryBytes
                null
            }
        }

        quickJs.function("__cmLoad") { args ->
            val key = args.getOrNull(0) as? String ?: return@function null
            synchronized(storeLock) {
                workingStore[key]?.toString()
            }
        }

        quickJs.function("__cmExit") { _ ->
            scriptDone.set(true)
            finish(TerminationReason.EXPLICIT_EXIT)
            null
        }

        quickJs.function("__cmDone") { args ->
            val kind = args.getOrNull(0) as? String ?: "error"
            val detail = args.getOrNull(1) as? String ?: ""
            scriptDone.set(true)
            when (kind) {
                "ok" -> finish(TerminationReason.NATURAL_OK)
                "exit" -> finish(TerminationReason.EXPLICIT_EXIT)
                else -> {
                    scriptError.compareAndSet(null, detail.ifBlank { "Script failed" })
                    finish(TerminationReason.SCRIPT_ERROR)
                }
            }
            null
        }

        quickJs.function("__cmMarkProgress") { _ -> null }

        val parentJob = currentCoroutineContext().job
        parentCancelHandle = parentJob.invokeOnCompletion(onCancelling = true) { cause ->
            if (cause != null) {
                finish(TerminationReason.EXTERNAL_CANCEL)
            }
        }

            // Bootstrap prelude on the VM serial thread
            withContext(vmDispatcher) {
                quickJs.evaluate<Unit>(CodemodePrelude.buildBootstrapScript(tools), filename = "codemode-prelude.js")
            }

            val wrapped = CodemodePrelude.wrapUserCode(parsed.executableCode)

            coroutineScope {
                val innerEvalJob = launch(vmDispatcher) {
                    try {
                        quickJs.evaluate<Unit>(wrapped, filename = "codemode.js")
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ie: QuickJsInterruptedException) {
                        // Expected when interrupted by watchdog, wall timeout, exit(), or external cancel.
                        if (terminationReason.get() == null) {
                            scriptError.compareAndSet(null, ie.message ?: "Script execution interrupted")
                            finish(TerminationReason.WALL_TIMEOUT)
                        }
                    } catch (e: QuickJsException) {
                        if (terminationReason.get() == null) {
                            scriptDone.set(true)
                            scriptError.compareAndSet(null, e.message ?: "JavaScript execution error")
                            finish(TerminationReason.SCRIPT_ERROR)
                        }
                    }
                }
                evalJob = innerEvalJob
                evalJobRef.set(innerEvalJob)

                // Independent pure-Kotlin heartbeat monitor on Dispatchers.Default:
                // Never calls QuickJs.evaluate() (avoids rootEvaluationMutex deadlock during slow IO tools).
                val monitorScope = this
                watchdogJob = launch(Dispatchers.Default) {
                    var pendingPing: CompletableDeferred<Unit>? = null
                    var pingSentAtNanos = 0L
                    while (state.get() == VmState.RUNNING && innerEvalJob.isActive) {
                        val now = System.nanoTime()
                        if ((now - startNanos) / 1_000_000L >= parsed.timeoutMs) {
                            finish(TerminationReason.WALL_TIMEOUT)
                            break
                        }
                        val currentPing = pendingPing
                        if (currentPing == null || currentPing.isCompleted) {
                            val nextPing = CompletableDeferred<Unit>()
                            pendingPing = nextPing
                            pingSentAtNanos = now
                            monitorScope.launch(vmDispatcher) {
                                nextPing.complete(Unit)
                            }
                        } else {
                            val stalledMs = (now - pingSentAtNanos) / 1_000_000L
                            if (stalledMs >= config.jsSliceTimeoutMs) {
                                finish(TerminationReason.JS_SLICE_TIMEOUT)
                                break
                            }
                        }
                        delay(config.heartbeatPollMs)
                    }
                }

                innerEvalJob.join()
                watchdogJob.cancelAndJoin()
            }
        } catch (ce: CancellationException) {
            externalCancelled = true
            if (state.compareAndSet(VmState.RUNNING, VmState.FINISHING)) {
                terminationReason.set(TerminationReason.EXTERNAL_CANCEL)
                runCatching { quickJsHandle?.interruptEvaluation() }
                evalJobRef.get()?.cancel()
                for (job in activeHostJobs.values) {
                    job.cancel()
                }
            }
            throw ce
        } finally {
            withContext(NonCancellable) {
                parentCancelHandle?.dispose()
                runCatching { watchdogJob?.cancelAndJoin() }
                runCatching { evalJob?.join() }
                // Cancel any leftover host jobs and wait boundedly before closing QuickJS.
                for (job in activeHostJobs.values) {
                    job.cancel()
                }
                val settled = withTimeoutOrNull(config.hostJoinTimeoutMs) {
                    for (job in activeHostJobs.values.toList()) {
                        runCatching { job.join() }
                    }
                    true
                } ?: false
                if (!settled || activeHostJobs.isNotEmpty()) {
                    hadUnsettledHostCalls = true
                }
                state.set(VmState.CLOSED)
                runCatching { quickJsHandle?.close() }
                runCatching { vmDispatcherHandle?.close() }
                runCatching { vmExecutorHandle?.shutdownNow() }
                vmSemaphore.release()
            }
        }

        if (externalCancelled) {
            currentCoroutineContext().ensureActive()
        }

        val reason = terminationReason.get()
        val danglingPromise = reason == null && !scriptDone.get()

        val status = when {
            danglingPromise -> CodemodeRunStatus.FAILED
            reason == TerminationReason.NATURAL_OK || reason == TerminationReason.EXPLICIT_EXIT -> CodemodeRunStatus.COMPLETED
            reason == TerminationReason.WALL_TIMEOUT || reason == TerminationReason.JS_SLICE_TIMEOUT -> CodemodeRunStatus.TIMED_OUT
            reason == TerminationReason.EXTERNAL_CANCEL -> CodemodeRunStatus.ABORTED
            else -> CodemodeRunStatus.FAILED
        }

        val finalError = when {
            danglingPromise -> "Script stalled on an unresolved Promise (no timers exist in the Codemode sandbox)."
            reason == TerminationReason.JS_SLICE_TIMEOUT ->
                "Script exceeded continuous JS execution slice limit (${config.jsSliceTimeoutMs}ms — possible infinite loop)."
            reason == TerminationReason.WALL_TIMEOUT ->
                "Script exceeded total execution timeout (${parsed.timeoutMs}ms)."
            reason == TerminationReason.OUTPUT_LIMIT ->
                "Script exceeded hard output limit (${config.maxTotalOutputChars} chars / ${config.maxOutputItems} items)."
            reason == TerminationReason.EXTERNAL_CANCEL -> "Script execution was cancelled."
            else -> scriptError.get()
        }

        val rawCombinedOutput = buildCombinedOutput(
            texts = synchronized(outputLock) { textOutputs.toList() },
            console = synchronized(outputLock) { consoleLines.toList() },
            error = if (status == CodemodeRunStatus.COMPLETED) null else finalError,
        )

        val (budgetedOutput, wasTruncated, spilledPath) = applyTokenBudget(
            fullOutput = rawCombinedOutput,
            maxTokens = parsed.maxOutputTokens,
            onSpillFullOutput = onSpillFullOutput,
        )

        // Store writes commit ONLY on clean completion (`NATURAL_OK` or `EXPLICIT_EXIT`).
        val committedStoreDelta = if (status == CodemodeRunStatus.COMPLETED) {
            synchronized(storeLock) {
                val sets = LinkedHashMap<String, JsonElement>()
                for (k in storeSetKeys) {
                    workingStore[k]?.let { sets[k] = it }
                }
                CodemodeStoreDelta(set = sets, delete = storeDeletedKeys.toList())
            }
        } else {
            CodemodeStoreDelta()
        }

        return CodemodeSandboxResult(
            status = status,
            outputText = budgetedOutput,
            fullOutputSpilledPath = spilledPath,
            truncated = wasTruncated,
            imageRequests = synchronized(outputLock) { imageRequests.toList() },
            storeDelta = committedStoreDelta,
            wallTimeMs = elapsedMs(startNanos),
            errorMessage = if (status == CodemodeRunStatus.COMPLETED) null else finalError,
            hadUnsettledHostCalls = hadUnsettledHostCalls,
        )
    }

    private fun encodeBoundedToolResult(result: CodemodeToolCallResult): String {
        val raw = encodeToolResult(result)
        if (raw.length <= config.maxSingleResultChars) return raw
        val preview = raw.take(config.maxSingleResultChars - 256)
        return buildJsonObject {
            put("ok", result.ok)
            put(
                "value",
                buildJsonObject {
                    put("truncated", true)
                    put("totalChars", raw.length)
                    put("preview", preview)
                },
            )
            result.error?.let { put("error", it.take(1024)) }
            result.code?.let { put("code", it) }
            if (result.locked) put("locked", true)
        }.toString()
    }

    private fun encodeToolResult(result: CodemodeToolCallResult): String = buildJsonObject {
        put("ok", result.ok)
        if (result.ok) {
            put("value", result.value)
        } else {
            put("error", result.error ?: "Tool call failed")
            result.code?.let { put("code", it) }
            if (result.locked) put("locked", true)
        }
    }.toString()

    private fun buildCombinedOutput(
        texts: List<String>,
        console: List<String>,
        error: String?,
    ): String = buildString {
        if (texts.size == 1) {
            append(texts[0])
        } else if (texts.size > 1) {
            for (i in texts.indices) {
                if (i > 0) append("\n")
                append("==> text ${i + 1}/${texts.size} <==\n")
                append(texts[i])
            }
        }
        if (console.isNotEmpty()) {
            if (isNotEmpty()) append("\n\n")
            append("<console_output>\n")
            append(console.joinToString("\n"))
            append("\n</console_output>")
        }
        if (!error.isNullOrBlank()) {
            if (isNotEmpty()) append("\n\n")
            append("Error: ")
            append(error)
        }
    }

    private suspend fun applyTokenBudget(
        fullOutput: String,
        maxTokens: Int,
        onSpillFullOutput: (suspend (String) -> String?)?,
    ): Triple<String, Boolean, String?> {
        if (fullOutput.isEmpty()) return Triple("", false, null)
        val totalTokens = TokenCounter.count(fullOutput)
        if (totalTokens <= maxTokens) return Triple(fullOutput, false, null)

        val spilledPath = onSpillFullOutput?.let { runCatching { it(fullOutput) }.getOrNull() }
        val halfBudget = ((maxTokens - 80).coerceAtLeast(100)) / 2
        val head = takeLeadingTokens(fullOutput, halfBudget)
        val tail = takeTrailingTokens(fullOutput, halfBudget)
        val omittedChars = (fullOutput.length - head.length - tail.length).coerceAtLeast(0)
        val notice = buildString {
            append("\n\n... [output truncated: $totalTokens tokens exceeded budget of $maxTokens tokens; $omittedChars chars omitted")
            if (spilledPath != null) {
                append("; full output saved to $spilledPath")
            }
            append("] ...\n\n")
        }
        return Triple(head + notice + tail, true, spilledPath)
    }

    private fun takeLeadingTokens(text: String, budgetTokens: Int): String {
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (TokenCounter.count(text.substring(0, mid)) <= budgetTokens) {
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        return text.substring(0, lo)
    }

    private fun takeTrailingTokens(text: String, budgetTokens: Int): String {
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (TokenCounter.count(text.substring(text.length - mid)) <= budgetTokens) {
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        return text.substring(text.length - lo)
    }

    private fun stripJobAndDispatcher(ctx: CoroutineContext): CoroutineContext =
        ctx.minusKey(Job).minusKey(ContinuationInterceptor)

    private fun elapsedMs(startNanos: Long): Long = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)

    companion object {
        private val vmThreadCounter = AtomicInteger(0)
    }
}
