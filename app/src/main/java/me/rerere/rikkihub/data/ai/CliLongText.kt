package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.cli.AntigravityCliInput
import me.rerere.rikkihub.data.cli.AntigravityCliProvider
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliInputTooLargeException
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.uuid.Uuid

@Serializable
data class LongTextProgress(
    val taskId: String,
    val stage: String,
    val current: Int,
    val total: Int,
    val completedText: String,
    val preview: String = "",
    val candidate: Int? = null,
    val slot: String? = null,
    val failedSegment: Int? = null,
    val reason: String? = null,
)

data class LongTextTask(
    val taskId: String = Uuid.random().toString(),
    val resumeFromTaskId: String? = null,
    val sourceVersion: String = "",
    val owner: String = "",
    val onProgress: suspend (LongTextProgress) -> Unit = {},
)

internal fun longTextKey(vararg values: Any?): String = MessageDigest.getInstance("SHA-256")
    .digest(Json.encodeToString(values.map { it?.toString() }).encodeToByteArray()).toHexString()

@Serializable
data class LongTextCheckpoint(
    val taskId: String, val stage: String, val completed: Int, val total: Int, val updatedAt: Long,
)

internal class LongTextCache(private val folder: File) {
    @Serializable
    data class Snapshot(
        val signature: String, val ends: List<Int>, val completed: List<String>,
        val stage: String, val notes: List<String> = emptyList(),
    )

    @Serializable
    private data class TaskFile(val id: String, val branches: Map<String, Snapshot>)

    private val summaries = linkedMapOf<String, String>()
    private val summaryLocks = Array(16) { Mutex() }

    suspend fun background(key: String, compute: suspend () -> String): String =
        summaryLocks[key.hashCode().and(15)].withLock {
            synchronized(summaries) { summaries[key] } ?: compute().also {
                synchronized(summaries) {
                    if (summaries.size >= 16) summaries.remove(summaries.keys.first())
                    summaries[key] = it
                }
            }
        }

    fun sweep(now: Long = System.currentTimeMillis()) {
        folder.listFiles()?.filter { now - it.lastModified() >= 86_400_000 }?.forEach { it.delete() }
    }

    private fun file(id: String, owner: String) = File(folder, "${longTextKey(owner)}-${longTextKey(id)}.json")

    @Synchronized
    fun discard(id: String, owner: String = "") {
        file(id, owner).delete()
    }

    private fun load(path: File): TaskFile? {
        if (!path.isFile) return null
        if (System.currentTimeMillis() - path.lastModified() >= 86_400_000L) {
            path.delete()
            return null
        }
        return runCatching { Json.decodeFromString<TaskFile>(path.readText()) }.getOrNull()
    }

    @Synchronized
    fun pending(owner: String): List<LongTextCheckpoint> {
        sweep()
        val prefix = longTextKey(owner) + "-"
        return folder.listFiles().orEmpty().filter { it.name.startsWith(prefix) && it.extension == "json" }
            .mapNotNull { path ->
                val task = load(path) ?: return@mapNotNull null
                val latest = task.branches.values.lastOrNull() ?: return@mapNotNull null
                LongTextCheckpoint(task.id, latest.stage, latest.completed.size, latest.ends.size, path.lastModified())
            }.sortedByDescending { it.updatedAt }
    }

    fun read(task: LongTextTask, branch: String, signature: String): Snapshot? {
        val id = task.resumeFromTaskId ?: return null
        return load(file(id, task.owner))?.branches?.get(branch)?.takeIf { it.signature == signature }
    }

    @Synchronized
    fun write(task: LongTextTask, branch: String, snapshot: Snapshot) {
        // Storage pressure may evict the private cache at any point. It must never lose the live result.
        runCatching {
            folder.mkdirs()
            val dest = file(task.taskId, task.owner)
            val branches = load(dest)?.branches.orEmpty() - branch + (branch to snapshot)
            val tmp = File.createTempFile(dest.name, ".tmp", folder)
            try {
                tmp.writeText(Json.encodeToString(TaskFile(task.taskId, branches)))
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }
    }
}

internal data class CliSegment(
    val number: Int, val start: Int, val end: Int, val original: String,
    val prefix: String = "", val suffix: String = "",
) {
    val input get() = prefix + original + suffix

    fun restore(output: String, preserveLines: Boolean = false): String {
        val value = output.trim()
        val expected = input.trim()
        check(value.isNotEmpty() || expected.isEmpty()) { "本段没有返回正文" }
        check(!value.contains("<plan>") || expected.contains("<plan>")) { "本段混入构思" }
        check(!Regex("""^(?:下面是|以下是|Here is |Here's )""", RegexOption.IGNORE_CASE).containsMatchIn(value) ||
            expected.startsWith(value.take(3))) { "本段混入说明" }
        if (value.startsWith("{\"") || value.startsWith("[{")) {
            check(expected.firstOrNull() == value.firstOrNull() &&
                runCatching { Json.parseToJsonElement(value) }.isSuccess) { "本段返回了错误的格式" }
        }
        check(fenceLines.findAll(expected).map { it.value.trim() }.toList() ==
            fenceLines.findAll(value).map { it.value.trim() }.toList()) { "代码围栏不完整" }
        check(protected.findAll(expected).map { it.value }.toList() ==
            protected.findAll(value).map { it.value }.toList()) { "链接或占位符不完整" }
        val opened = if (prefix.isEmpty()) value else value.substringAfter('\n', "")
        val body = if (suffix.isEmpty()) opened.trim() else opened.substringBeforeLast('\n', "").trim()
        if (original.isBlank()) return original
        val lines = original.split(lineBreak)
        val translated = body.split(lineBreak).filterNot(String::isBlank)
        if (translated.size == lines.count { it.isNotBlank() }) {
            val content = translated.iterator()
            val separators = lineBreak.findAll(original).iterator()
            return buildString {
                lines.forEachIndexed { index, line ->
                    if (index != 0) append(separators.next().value)
                    if (line.isBlank()) append(line) else {
                        append(line.takeWhile(Char::isWhitespace))
                        append(content.next().trim())
                        append(line.takeLastWhile(Char::isWhitespace))
                    }
                }
            }
        }
        check(!preserveLines && prefix.isEmpty() && suffix.isEmpty()) { "本段行数与原文不符" }
        return original.takeWhile(Char::isWhitespace) + body + original.takeLastWhile(Char::isWhitespace)
    }

    companion object {
        val lineBreak = Regex("""\r\n|\r|\n""")
        val fenceLines = Regex("""(?m)^[ \t]*(?:`{3,}|~{3,})[^\r\n]*""")
        val protected = Regex("""https?://[^\s)>\]]+|\]\([^\r\n)]*\)|\{\{[^{}\r\n]+\}\}|\$\{[^{}\r\n]+\}|\{[\w.-]+\}|%\d*[$]?[sd]""")
    }
}

internal class CliSegments(private val text: String) {
    private data class Block(val start: Int, val end: Int, val header: String, val close: String)
    private val blocks = buildList<Block> {
        var opening: MatchResult? = null
        for (match in CliSegment.fenceLines.findAll(text)) {
            val start = opening
            if (start == null) opening = match
            else {
                val mark = start.value.trimStart().takeWhile { it == start.value.trimStart().first() }
                if (match.value.trim().startsWith(mark) && match.value.trim().all { it == mark.first() }) {
                    add(Block(start.range.first, match.range.last + 1, start.value, mark))
                    opening = null
                }
            }
        }
        var first = -1
        var last = -1
        fun endTable() {
            if (first >= 0 && none { first in it.start until it.end }) add(Block(first, last, "", ""))
            first = -1
        }
        for (row in Regex("""(?m)^[ \t]*\|[^\r\n]*\|[ \t]*(?:\r?\n|$)""").findAll(text)) {
            if (row.range.first != last) endTable()
            if (first < 0) first = row.range.first
            last = row.range.last + 1
        }
        endTable()
    }
    private val protected = (Regex("""!?\[[^\]\r\n]*]\([^\r\n)]*\)""").findAll(text) +
        CliSegment.protected.findAll(text)).map { it.range }.toList()
    private val chapters = Regex("""(?m)^(?:#{1,6}\s|第[一二三四五六七八九十百千零〇两\d]+[章节卷]|Chapter\s+\d)""")
        .findAll(text).map { it.range.first }.toList()

    fun segment(number: Int, start: Int, end: Int): CliSegment {
        val a = blocks.firstOrNull { start > it.start && start < it.end && it.header.isNotEmpty() }
        val b = blocks.firstOrNull { end > it.start && end < it.end && it.header.isNotEmpty() }
        return CliSegment(number, start, end, text.substring(start, end),
            a?.let { it.header + "\n" }.orEmpty(),
            b?.let { (if (text[end - 1] == '\n') "" else "\n") + it.close }.orEmpty())
    }

    private fun boundary(start: Int, max: Int): Int {
        if (max == text.length) return max
        val block = blocks.firstOrNull { max > it.start && max < it.end }
        if (block != null && block.start > start) return block.start
        if (block == null) chapters.lastOrNull { position ->
            position in start + 1..max && blocks.none { position in it.start until it.end }
        }?.let { return it }
        var cut = max
        if (text[cut].isLowSurrogate() || text[cut] == '\n' && text[cut - 1] == '\r') cut--
        val line = text.lastIndexOf('\n', cut - 1)
        if (line >= start) {
            val lines = text.substring(start, cut)
            val blank = maxOf(lines.lastIndexOf("\n\n").let { if (it < 0) 0 else it + 2 },
                lines.lastIndexOf("\r\n\r\n").let { if (it < 0) 0 else it + 4 })
            cut = if (blank > 0) start + blank else line + 1
        } else if (block == null) {
            val sentence = text.lastIndexOfAny(charArrayOf('。', '！', '？', '.', '!', '?'), cut - 1)
            if (sentence >= start) cut = sentence + 1
        }
        blocks.firstOrNull { cut > it.start && cut < it.end && it.start > start }?.let { cut = it.start }
        protected.firstOrNull { cut > it.first && cut <= it.last }?.let { cut = it.first }
        return cut
    }

    fun ends(fits: (CliSegment) -> Boolean): MutableList<Int> {
        val ends = mutableListOf<Int>()
        var start = 0
        while (start < text.length) {
            val number = ends.size + 1
            var hi = CliLongText.limit?.let { minOf(text.length.toLong(), start.toLong() + it).toInt() } ?: text.length
            var lo = start
            if (fits(segment(number, start, hi))) lo = hi else while (hi > lo + 1) {
                val mid = (lo + hi) ushr 1
                if (fits(segment(number, start, mid))) lo = mid else hi = mid
            }
            val end = if (lo > start) boundary(start, lo) else start
            check(end > start && fits(segment(number, start, end))) { "固定要求、链接或占位符超出本机 CLI 单段预算" }
            ends.add(end)
            start = end
        }
        return ends
    }

    fun shrink(segment: CliSegment): Int = boundary(segment.start, (segment.start + segment.end) ushr 1)
        .also { check(it > segment.start && it < segment.end) { "本段已截断，无法继续缩小" } }
}

internal class CliTruncated : IllegalStateException("本段输出已截断")

internal class CliLongText(
    private val task: LongTextTask,
    private val cache: LongTextCache?,
    private val identity: String,
    private val timeoutMs: Long,
    private val stream: suspend (List<UIMessage>, suspend (String) -> Unit) -> String,
) {
    companion object {
        val limit: Int? = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }.maxMessageBytes?.takeIf { it > 0 }

        fun fits(messages: List<UIMessage>, output: String, copies: Int = 1): Boolean {
            val cap = limit ?: return true
            val bytes = try {
                AntigravityCliInput.prepare(messages, "", emptyMap(), false).bytes
            } catch (_: CliInputTooLargeException) {
                return false
            }
            return bytes + maxOf(4096L, output.encodeToByteArray().size.toLong() * copies) <= cap
        }

        fun create(
            manager: ProviderManager, recorder: UsageRecorder?, tag: UsageTag, provider: AntigravityCli,
            params: TextGenerationParams, task: LongTextTask?, timeoutMs: Long,
        ): CliLongText {
            val raw = manager.getProviderByType(provider)
            val cache = if (params.sensitiveContent || task == null) null else (raw as? AntigravityCliProvider)?.runtime?.longTextCache
            val handler = recorder.wrapOrSelf(raw, tag)
            val key = longTextKey(provider.hostId, provider.generation, provider.sourceRevision, params.model.id,
                params.model.modelId, params.cliEffort)
            return CliLongText(task ?: LongTextTask(), cache, key, timeoutMs) { messages, preview ->
                val output = StringBuilder()
                var finish: String? = null
                handler.streamText(provider, messages, params).collect { chunk ->
                    when (chunk) {
                        is StreamChunk.TextDelta -> preview(output.append(chunk.text).toString())
                        is StreamChunk.Finish -> finish = chunk.finishReason
                        else -> Unit
                    }
                }
                if (finish in setOf("max_tokens", "length", "max_output_tokens")) throw CliTruncated()
                check(finish == "end_turn" && output.isNotBlank()) { "本机 CLI 未返回完整正文" }
                output.toString()
            }
        }
    }

    fun discard() {
        cache?.discard(task.taskId, task.owner)
        task.resumeFromTaskId?.let { cache?.discard(it, task.owner) }
    }

    suspend fun plan(configuration: String, generate: suspend () -> String): String {
        val signature = longTextKey(identity, task.sourceVersion, configuration)
        val existing = cache?.read(task, "plan", signature)?.completed?.singleOrNull()
        val plan = existing ?: generate()
        cache?.write(task, "plan", LongTextCache.Snapshot(signature, listOf(plan.length), listOf(plan), "构思"))
        return plan
    }

    suspend fun ask(messages: List<UIMessage>, preview: suspend (String) -> Unit = {}): String {
        currentCoroutineContext().ensureActive()
        return stream(messages, preview)
    }

    suspend fun background(before: String, selection: String, after: String, includeAfter: Boolean): Pair<String, String> {
        val visible = if (includeAfter) after else ""
        val key = longTextKey(identity, before, selection, visible, before.length, selection.length, includeAfter, task.sourceVersion, task.owner)
        val nearBefore = before.takeLast(1200).dropWhile { it.isLowSurrogate() }
        val nearAfter = visible.take(1200).dropLastWhile { it.isHighSurrogate() }
        suspend fun summarize(): String {
            var text = before.dropLast(nearBefore.length) + "\n【后文】\n" + visible.drop(nearAfter.length)
            if (text.isBlank() || text.trim() == "【后文】") return ""
            var pass = 0
            do {
                val size = text.encodeToByteArray().size
                text = run(text, key, "整理背景", slot = "background-${pass++}", restore = false,
                    prompt = { part, _ -> listOf(UIMessage.system("只提炼客观人物、事实、时间顺序和专名术语，按出现顺序列出，最多 1200 字，不作改写。"),
                        UIMessage.user(part.input)) }, decode = { _, output -> output.trim() + "\n" })
                check(text.encodeToByteArray().size < size || text.length <= 6000) { "背景摘要过长" }
            } while (text.length > 6000)
            return text
        }
        val summary = cache?.background(key) { summarize() } ?: summarize()
        return (summary + nearBefore) to nearAfter
    }

    suspend fun run(
        text: String,
        configuration: String,
        stage: String,
        candidate: Int? = null,
        slot: String? = null,
        restore: Boolean = true,
        preserveLines: Boolean = false,
        notes: MutableCollection<String>? = null,
        forceSplit: Boolean = false,
        prompt: (CliSegment, String) -> List<UIMessage>,
        decode: (CliSegment, String) -> String = { _, output -> output },
        display: (String) -> String = { it },
        preview: suspend (String) -> Unit = {},
    ): String {
        val segments = CliSegments(text)
        val branch = longTextKey(stage, slot, candidate, if (stage == "整理背景") configuration else null)
        val signature = longTextKey(identity, text, task.sourceVersion, configuration, branch)
        val saved = cache?.read(task, branch, signature)
        if (saved != null) notes?.addAll(saved.notes)
        val ends = saved?.ends?.toMutableList() ?: segments.ends { part ->
            val output = if (part.start == 0) part.input else part.input + "参".repeat(4000)
            (!forceSplit || part.original.length * 2 <= text.length + 1) && fits(prompt(part, ""), output)
        }
        val completed = saved?.completed?.toMutableList() ?: mutableListOf()
        var done = completed.joinToString("")
        if (saved != null && completed.isNotEmpty()) {
            task.onProgress(LongTextProgress(task.taskId, stage, minOf(completed.size + 1, ends.size), ends.size,
                done, candidate = candidate, slot = slot))
            preview(done)
        }
        var retry = false
        while (completed.size < ends.size) {
            currentCoroutineContext().ensureActive()
            val index = completed.size
            val part = segments.segment(index + 1, ends.getOrNull(index - 1) ?: 0, ends[index])
            val state = LongTextProgress(task.taskId, stage, part.number, ends.size, done, candidate = candidate, slot = slot)
            task.onProgress(state)
            try {
                val request = prompt(part, done)
                if (!fits(request, part.input)) throw CliTruncated()
                val raw = ask(request) {
                    currentCoroutineContext().ensureActive()
                    val shown = display(it)
                    task.onProgress(state.copy(preview = shown))
                    preview(done + shown)
                }
                currentCoroutineContext().ensureActive()
                val result = decode(part, raw)
                check(result.isNotBlank() || part.original.isBlank()) { "本段缺少正文" }
                completed += if (restore) part.restore(result, preserveLines) else result
                done += completed.last()
                retry = false
                if (ends.size > 1 || slot != null) {
                    cache?.write(task, branch, LongTextCache.Snapshot(signature, ends, completed, stage, notes.orEmpty().toList()))
                }
                task.onProgress(state.copy(completedText = done))
                preview(done)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (error is CliTruncated && !retry && part.original.length > 1) {
                    retry = true
                    ends.add(index, segments.shrink(part))
                    continue
                }
                task.onProgress(state.copy(failedSegment = part.number, reason = error.message))
                throw error
            }
        }
        return done
    }
}
