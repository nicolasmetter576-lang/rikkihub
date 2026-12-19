package me.rerere.rikkihub.web.routes

import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.principal
import io.ktor.server.sse.ServerSSESession
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
    private class Work(val signature: String) {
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

    private val jobs = mutableMapOf<String, Work>()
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

    suspend fun discard(owner: String, id: String) {
        val key = longTextKey(owner, id)
        val removed = synchronized(jobs) { jobs.remove(key) }
        removed?.expiry?.cancel()
        removed?.upstream?.cancelAndJoin()
        synchronized(this) { drafts.keys.removeAll { it.startsWith("$key-") } }
    }

    suspend fun collect(
        key: String, signature: String, write: EventWriter, resume: Boolean = false, produce: suspend (EventWriter) -> Unit,
    ) {
        val work = synchronized(jobs) {
            val existing = jobs[key]?.takeUnless { old ->
                val retry = resume && old.events.value.lastOrNull()?.name == "error"
                if (retry) old.expiry?.cancel()
                retry
            }
            if (existing != null && existing.signature != signature) throw ConflictException("任务材料已变更，请重新开始")
            val job = existing ?: Work(signature).also { task ->
                jobs[key] = task
                task.upstream = scope.launch {
                    try {
                        produce { name, data -> task.publish(name, data) }
                    } catch (e: CancellationException) {
                        task.publish("error", """{"code":"CANCELLED","message":"任务已停止"}""")
                        throw e
                    } catch (e: Exception) {
                        task.publish("error", JsonInstant.encodeToString(TranslatorErrorEvent(sanitizePublicError(e.message))))
                    }
                }
            }
            job.expiry?.cancel()
            job.subscribers++
            job
        }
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
            resume = id == resumeFromTaskId, produce = producer)
    } catch (conflict: ConflictException) {
        writer("error", JsonInstant.encodeToString(TuiqiaoErrorEvent("TASK_CHANGED", conflict.message.orEmpty())))
    }
}
