package me.rerere.rikkihub.data.ai.tavern

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import kotlin.uuid.Uuid
import android.view.ViewGroup.LayoutParams
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class TavernScriptPage(
    private val context: Context,
    parent: CoroutineScope,
    private val action: suspend (String, JsonElement, String?) -> JsonElement,
    private val save: suspend (JsonObject) -> Unit,
    draftOwner: String,
    private val leftVisits: Set<Uuid>,
) : AutoCloseable {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]) + Dispatchers.Default)
    private val loaded = CompletableDeferred<Unit>()
    private val started = Mutex()
    private val sequence = AtomicInteger()
    private val callbacks = ConcurrentHashMap<Int, CompletableDeferred<JsonElement>>()
    private val writes = Mutex()
    private data class Turn(val token: String, val visit: Uuid?)
    @Volatile private var turn: Turn? = null
    val followups = MutableStateFlow<String?>(null)

    fun requireCurrent(token: String?) {
        val current = turn
        if (closed || token != null && (current?.token != token || current.visit?.let(leftVisits::contains) == true)) {
            throw CancellationException("The original turn has ended")
        }
    }

    fun visitFor(token: String?): Uuid? = turn?.takeIf { it.token == token }?.visit

    @Synchronized
    fun leave(visit: Uuid?) {
        val current = turn ?: return
        if (current.visit != visit) return
        turn = null
        followups.value = null
        signal("leave", JsonPrimitive(current.token))
    }

    @Synchronized
    fun preventFollowups(token: String) {
        val current = turn ?: return
        if (current.token == token) leave(current.visit)
    }

    private var sources: JsonObject? = null
    private var version: JsonObject? = null
    @Volatile var closed = false
        private set
    val scriptIssue = MutableStateFlow<JsonObject?>(null)
    var view: WebView? = null
        private set
    val buttons = MutableStateFlow(emptyScripts)
    val buttonStatus = MutableStateFlow(JsonObject(emptyMap()))
    val hasSurface = MutableStateFlow(false)
    val lastUsage = MutableStateFlow<JsonObject?>(null)
    @Volatile var lastScriptChanges: me.rerere.rikkihub.service.ContextPreview.ScriptChanges? = null
    val problem = MutableStateFlow<String?>(null)
    val notice = MutableStateFlow<String?>(null)
    val pending = MutableStateFlow<JsonObject?>(null)
    val edits = TavernScriptEdits(context, parent, draftOwner)
    val review = MutableStateFlow<JsonObject?>(null)
    val reviewEdits = MutableStateFlow<Map<String, String>>(emptyMap())
    private val decisions = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()

    fun answerReview(id: String, choice: String, edits: JsonObject? = null): Boolean {
        require(choice in setOf("cancel", "continue", "retry", "original"))
        return decisions.remove(id)?.complete(buildJsonObject {
            put("choice", choice)
            edits?.let { put("edits", it) }
        }) == true
    }

    private val reviews = Mutex()

    suspend fun requestReview(data: JsonObject): JsonObject = reviews.withLock {
        val id = kotlin.uuid.Uuid.random().toString()
        val reply = CompletableDeferred<JsonObject>()
        decisions[id] = reply
        val item = JsonObject(data + ("id" to JsonPrimitive(id)))
        reviewEdits.value = emptyMap()
        review.value = item
        scriptIssue.update { issue -> issue?.takeUnless { it["id"] == item["owner"] } }
        try {
            return reply.await()
        } finally {
            decisions.remove(id)
            if (review.value?.get("id") == item["id"]) {
                review.value = null
                reviewEdits.value = emptyMap()
            }
        }
    }

    suspend fun sync(input: TavernScriptInput) = started.withLock {
        val first = sources == null
        val preset = input.assistant.promptPreset.toJson()
        if (!first && sources == input.trees && version == preset) return@withLock
        val snapshot = withContext(Dispatchers.Default) { input.snapshot() }
        if (first) {
            val code = withContext(Dispatchers.IO) {
                context.assets.open("tavern/runtime.js").bufferedReader().use { it.readText() }
            }
            withContext(Dispatchers.Main.immediate) {
                check(!closed)
                if (view == null) view = create(code)
            }
            check(withTimeoutOrNull(15_000) { loaded.await() } != null) { "Script page failed to load" }
        }
        call(if (first) "open" else "reload",snapshot)
        sources = input.trees
        version = preset
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun create(code: String) = WebView(MutableContextWrapper(context.applicationContext)).apply {
        // A wrap-content WebView can report zero CSS viewport height inside AndroidView.
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.domStorageEnabled = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = request.isForMainFrame

            override fun onPageFinished(view: WebView, url: String) {
                loaded.complete(Unit)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                problem.value = "Script page interrupted"
                this@TavernScriptPage.close()
                return true
            }
        }
        addJavascriptInterface(object {
            @JavascriptInterface
            fun send(message: String) {
                scope.launch {
                    try {
                        val packet = Json.parseToJsonElement(message).jsonObject
                        receive(packet.getValue("kind").jsonPrimitive.content,packet.getValue("data"))
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        problem.value = error.message
                    }
                }
            }
        },"RikkiBridge")
        val html = """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,interactive-widget=resizes-content"><style>html{color-scheme:light dark}body{margin:0}#chat,#send_form,#extensionsMenu{display:none}</style><body><div id="chat"></div><div id="extensionsMenu"></div><div id="send_form"><textarea id="send_textarea"></textarea></div><script>$code</script>"""
        // Some scripts decide whether to open their panel from the viewport.
        // Give the detached page its initial size before the first button press.
        val metrics = resources.displayMetrics
        val width = android.view.View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, android.view.View.MeasureSpec.EXACTLY)
        val height = android.view.View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, android.view.View.MeasureSpec.EXACTLY)
        measure(width, height)
        layout(0, 0, metrics.widthPixels, metrics.heightPixels)
        loadDataWithBaseURL("https://tavern.rikkihub.invalid/", html, "text/html", "UTF-8", null)
    }

    private suspend fun receive(kind: String, data: JsonElement) {
        when(kind) {
            "result" -> {
                val response = data.jsonObject
                val callback = callbacks.remove(response.getValue("id").jsonPrimitive.int) ?: return
                val error = response["error"]?.jsonPrimitive?.contentOrNull
                if (error == null) callback.complete(response["data"] ?: JsonNull)
                else callback.completeExceptionally(IllegalStateException(error))
            }
            "followups" -> synchronized(this) {
                val token = data.jsonObject.getValue("token").jsonPrimitive.content
                if (turn?.token == token) {
                    followups.value = token.takeIf { data.jsonObject["active"] == JsonPrimitive(true) }
                }
            }
            "buttons" -> buttons.value = data.jsonArray
            "buttonStatus" -> buttonStatus.value = data.jsonObject
            "surface" -> hasSurface.value = data == JsonPrimitive(true)
            "unapplied" -> pending.value = data.jsonObject
            "heldEdit" -> if (data is JsonObject) {
                edits.keepEdit(data.getValue("text").jsonPrimitive.content, data.getValue("id").jsonPrimitive.content)
            } else edits.keepEdit(data.jsonPrimitive.content)
            "savedEdit" -> {
                edits.removeEdit(data.jsonPrimitive.content + ".txt")
                pending.value = null
                problem.value = null
            }
            "problem" -> {
                val issue = data.jsonObject
                if (issue["id"] != null && issue["id"] == review.value?.get("owner")) return
                if ("ticket" in issue) scriptIssue.value = issue
                else problem.value = issue.getValue("error").jsonPrimitive.content
            }
            "problemCleared" -> scriptIssue.update { issue -> issue?.takeUnless { it["ticket"] == data } }
            "notice" -> notice.value = data.jsonObject["message"]?.jsonPrimitive?.content
            "request" -> {
                val request = data.jsonObject
                val response = buildJsonObject {
                    put("id",request.getValue("id"))
                    try {
                        val key = request.getValue("action").jsonPrimitive.content
                        if (key == "review") {
                            put("data", requestReview(request.getValue("data").jsonObject))
                        } else if (key == "save") {
                            writes.withLock { save(request.getValue("data").jsonObject) }
                            put("data",true)
                        } else {
                            val token = request["turn"]?.jsonPrimitive?.contentOrNull
                            requireCurrent(token)
                            put("data", action(key, request["data"] ?: JsonNull, token))
                        }
                    } catch (cancel: CancellationException) {
                        put("cancelled", true)
                    } catch (error: Exception) {
                        problem.value = error.message
                        put("error",error.message ?: "Script action failed")
                    }
                }
                withContext(NonCancellable) {
                    if (!closed) evaluate("RikkiTavern.reply("+response+")")
                }
            }
        }
    }

    private suspend fun evaluate(code: String) = withContext(Dispatchers.Main.immediate) {
        check(!closed)
        checkNotNull(view).evaluateJavascript(code,null)
    }

    suspend fun call(command: String, data: JsonElement = JsonNull): JsonElement {
        if (command == "start") {
            val visit = kotlinx.coroutines.currentCoroutineContext()[TavernGeneration.WebVisit]?.id
            synchronized(this) {
                followups.value = null
                turn = Turn(data.jsonObject.getValue("token").jsonPrimitive.content, visit)
            }
        }
        val id = sequence.incrementAndGet()
        val result = CompletableDeferred<JsonElement>()
        callbacks[id] = result
        try {
            // Parse JSON as data instead of executing object literals from imported cards.
            val js = withContext(Dispatchers.Default) {
                "RikkiTavern.call($id," + JsonPrimitive(command) + ",JSON.parse(" + JsonPrimitive(data.toString()) + "))"
            }
            evaluate(js)
            return result.await()
        } finally {
            callbacks.remove(id)
        }
    }

    suspend fun retry(issue: JsonObject?) {
        if (issue != null) {
            call("retry", buildJsonObject {
                put("id", issue.getValue("id"))
                put("ticket", issue.getValue("ticket"))
                put("restart", issue["uncertain"] == JsonPrimitive(true))
            })
        } else {
            call("flush")
            pending.value = null
            problem.value = null
        }
    }

    fun signal(command: String, data: JsonElement = JsonNull) {
        if (command == "stop") synchronized(this) { turn = null; followups.value = null }
        if (command == "stop") decisions.keys.forEach { answerReview(it, "cancel") }
        scope.launch {
            try {
                call(command,data)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                problem.value = error.message
            }
        }
    }

    override fun close() {
        Handler(Looper.getMainLooper()).post {
            if (closed) return@post
            closed = true
            decisions.values.forEach { it.cancel() }
            callbacks.values.forEach { it.cancel() }
            loaded.cancel()
            scope.cancel()
            view?.apply {
                removeJavascriptInterface("RikkiBridge")
                stopLoading()
                (parent as? android.view.ViewGroup)?.removeView(this)
                destroy()
            }
            view = null
        }
    }
}

internal class TavernScriptEdits(context: Context, private val scope: CoroutineScope, draftOwner: String) {
    private val validId = Regex("[a-zA-Z0-9-]{1,80}")
    val problem = MutableStateFlow<String?>(null)
    private val drafts = File(context.noBackupFilesDir, "script-drafts/$draftOwner")
    private val draftWrites = Mutex()
    val heldEdits = MutableStateFlow<Map<String, String>>(emptyMap())

    val restoring = scope.launch(Dispatchers.IO) {
            draftWrites.withLock {
                val restored = mutableMapOf<String,String>()
                drafts.listFiles()?.filter { it.extension == "txt" }?.sortedBy { it.lastModified() }?.forEach { file ->
                    try {
                        restored[file.name] = AtomicFile(file).openRead().bufferedReader().use { it.readText() }
                    } catch (e: IOException) {
                        problem.value = e.message
                    }
                }
                heldEdits.update { restored + it }
            }
    }

    suspend fun keepEdit(text: String, id: String? = null) {
        val key = "${id?.takeIf { validId.matches(it) } ?: Uuid.random()}.txt"
        heldEdits.update { it + (key to text) }
        withContext(NonCancellable + Dispatchers.IO) {
            draftWrites.withLock {
                if (key !in heldEdits.value) return@withLock
                val file = AtomicFile(File(drafts, key))
                try {
                    val stream = file.startWrite()
                    try {
                        stream.write(text.toByteArray())
                        file.finishWrite(stream)
                    } catch (e: IOException) {
                        file.failWrite(stream)
                        throw e
                    }
                } catch (e: IOException) {
                    problem.value = e.message
                }
            }
        }
    }

    fun removeEdit(key: String) {
        if (key !in heldEdits.value) return
        scope.launch(Dispatchers.IO) {
            draftWrites.withLock {
                AtomicFile(File(drafts, key)).delete()
                heldEdits.update { it - key }
            }
        }
    }
}
