package me.rerere.rikkihub.web.routes

import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.principal
import io.ktor.server.sse.ServerSSESession
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.ai.LongTextTask
import me.rerere.rikkihub.data.ai.longTextKey
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.WebJwt
import kotlin.uuid.Uuid

internal typealias EventWriter = suspend (String, String) -> Unit

internal class LongTextStreams(private val scope: CoroutineScope) {
    private data class Event(val sequence: Long, val name: String, val data: String, val branch: String?)
    private class Work(val signature: String, val standaloneTranslation: Boolean) {
        val events = MutableStateFlow<List<Event>>(emptyList())
        var subscribers = 0
        var expiry: Job? = null
        lateinit var upstream: Job
        var count = 0L

        @Synchronized
        fun publish(name: String, data: String) {
            val branch = if (name == "progress") {
                val progress = JsonInstant.decodeFromString<me.rerere.rikkihub.data.ai.LongTextProgress>(data)
                "${progress.slot}:${progress.candidate}"
            } else null
            val retained = if (name in setOf("progress", "text", "update", "delta")) {
                events.value.filterNot { it.name == name && it.branch == branch }
            } else events.value
            events.value = retained + Event(++count, name, data, branch)
        }
    }

    private enum class Retirement { STOPPED, DISCARDED }
    private val jobs = mutableMapOf<String, Work>()
    private val retired = mutableMapOf<String, Retirement>()
    private val drafts = linkedMapOf<String, Pair<Long, String>>()

    @Synchronized
    fun saveDraft(id: String, output: String) {
        if (drafts.size >= 40) drafts.remove(drafts.keys.first())
        drafts[id] = System.currentTimeMillis() to output
    }

    @Synchronized
    fun draft(id: String): String {
        drafts.entries.removeAll { System.currentTimeMillis() - it.value.first >= 86_400_000L }
        return drafts[id]?.second ?: throw BadRequestException("底稿已失效，请重新选择")
    }

    private suspend fun retire(key: String, reason: Retirement) {
        val removed = synchronized(jobs) {
            if (reason == Retirement.STOPPED && jobs[key]?.standaloneTranslation == false) return
            // Stop can overtake the first POST or a reconnect. Keep only the owner-scoped key.
            if (key !in retired) scope.launch {
                delay(TRANSLATOR_STREAM_TIMEOUT)
                synchronized(jobs) { retired.remove(key) }
            }
            if (retired[key] != Retirement.DISCARDED) retired[key] = reason
            jobs.remove(key)
        }
        removed?.expiry?.cancel()
        removed?.upstream?.cancelAndJoin()
    }

    suspend fun stopTranslation(owner: String, id: String) = retire(longTextKey(owner, id), Retirement.STOPPED)

    suspend fun ensureTranslationOwner(task: LongTextTask) {
        val key = longTextKey(task.owner, task.taskId)
        val producer = currentCoroutineContext().job
        synchronized(jobs) {
            if (jobs[key]?.upstream !== producer) throw CancellationException()
            producer.ensureActive()
        }
    }

    suspend fun discard(owner: String, id: String) {
        val key = longTextKey(owner, id)
        retire(key, Retirement.DISCARDED)
        synchronized(this) { drafts.keys.removeAll { it.startsWith("$key-") } }
    }

    suspend fun collect(
        key: String, signature: String, write: EventWriter, resume: Boolean = false,
        standaloneTranslation: Boolean = false, resumeKey: String? = null, produce: suspend (EventWriter) -> Unit,
    ) {
        val work = synchronized(jobs) {
            val previous = jobs[key]
            val existing = previous?.takeUnless { resume && it.events.value.lastOrNull()?.name == "error" }
            if (existing != null && existing.signature != signature) throw ConflictException("任务材料已变更，请重新开始")
            // A stopped translation can be resumed explicitly with a new ID. A discarded checkpoint cannot.
            if (standaloneTranslation && existing == null &&
                (key in retired || resumeKey?.let { retired[it] } == Retirement.DISCARDED)
            ) return@synchronized null
            val job = existing ?: Work(signature, standaloneTranslation).also { task ->
                previous?.expiry?.cancel()
                jobs[key] = task
                task.upstream = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        produce { name, data -> task.publish(name, data) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        task.publish("error", JsonInstant.encodeToString(TranslatorErrorEvent(sanitizePublicError(e.message))))
                    }
                }
                task.upstream.invokeOnCompletion { cause ->
                    if (cause is CancellationException) task.publish("error", CANCELLED)
                }
            }
            job.expiry?.cancel()
            job.subscribers++
            job
        } ?: return write("error", CANCELLED)
        work.upstream.start()
        try {
            var sequence = 0L
            while (true) {
                val events = work.events.first { it.lastOrNull()?.sequence?.let { n -> n > sequence } == true }
                for (event in events) {
                    if (event.sequence <= sequence) continue
                    write(event.name, event.data)
                    sequence = event.sequence
                    if (event.name == "done" || event.name == "error") return
                }
            }
        } finally {
            synchronized(jobs) {
                if (--work.subscribers == 0 && jobs[key] === work) work.expiry = scope.launch {
                    delay(15_000)
                    synchronized(jobs) {
                        if (work.subscribers == 0 && jobs.remove(key, work)) work.upstream.cancel()
                    }
                }
            }
        }
    }

    private companion object {
        const val CANCELLED = """{"code":"CANCELLED","message":"任务已停止"}"""
    }
}

private val streamsKey = AttributeKey<LongTextStreams>("cli-longtext")
internal val ApplicationCall.longStreams get() = application.attributes.computeIfAbsent(streamsKey) { LongTextStreams(application) }
internal val ApplicationCall.longOwner get() = longTextKey(principal<WebJwt>()?.id ?: request.local.remoteAddress)

internal fun Settings.panelModel(id: String?): Uuid? = id?.takeIf { it.isNotBlank() }?.let {
    val model = resolveTranslatorRequestModel(this, it)
    validateTranslatorModelProvider(this, model)
    model.id
}

internal fun Settings.isCli(model: Model?) = model?.findProvider(providers) is ProviderSetting.AntigravityCli

internal suspend fun ServerSSESession.longTextStream(
    cli: Boolean, taskId: String?, resumeFromTaskId: String?, signature: String, sourceVersion: String? = null,
    standaloneTranslation: Boolean = false,
    run: suspend (LongTextTask, EventWriter) -> Unit,
) {
    val writer: EventWriter = { name, json -> send(data = json, event = name) }
    if (!cli) return run(LongTextTask(), writer)
    val id = taskId ?: Uuid.random().toString()
    val owner = call.longOwner
    val path = call.request.local.uri.substringBefore('?')
    val producer: suspend (EventWriter) -> Unit = { publish ->
        val task = LongTextTask(id, resumeFromTaskId, longTextKey(path, sourceVersion), owner) { progress ->
            publish("progress", JsonInstant.encodeToString(progress))
        }
        run(task, publish)
    }
    try {
        if (taskId == null) producer(writer)
        else call.longStreams.collect(longTextKey(owner, id), longTextKey(path, signature), writer,
            resume = id == resumeFromTaskId, standaloneTranslation = standaloneTranslation,
            resumeKey = resumeFromTaskId?.let { longTextKey(owner, it) }, produce = producer)
    } catch (conflict: ConflictException) {
        writer("error", JsonInstant.encodeToString(TuiqiaoErrorEvent("TASK_CHANGED", conflict.message.orEmpty())))
    }
}
