package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Step
import okio.utf8Size

/** Only the newest generation normally retains the full prompt in agy 1.5.29. */
internal object AgyGenerationEvidence {
    private val textFields = setOf(2, 3, 4, 18, 21)
    private val toolFields = setOf(1, 2, 3)

    fun extract(sessionId: String, stepIndex: Int, data: ByteArray): JsonObject? {
        val row = AgyProto(data)
        if (row.numbers(2).firstOrNull() != stepIndex.toLong()) return null
        val generation = row.message(1) ?: return null
        val system = generation.text(1) ?: return null
        if (!matchesConversationIdentity(system, sessionId, allowMissing = false)) return null

        // The enclosing config can also contain server addresses, headers and environment variables.
        val config = row.message(3) ?: return null
        val model = config.text(28)?.takeIf { it.isNotBlank() } ?: return null
        val modelId = generation.number(3) ?: return null
        if (config.number(1) != modelId) return null
        val messages = generation.messages(2)
        val response = messages.lastOrNull() ?: return null
        if (response.number(18) != stepIndex.toLong() || response.number(2) != 2L) return null

        val metadata = generation.message(4)
        val modelSession = metadata?.messages(8)?.singleOrNull { it.text(1) == "sessionId" }?.text(2)
        val threshold = generation.message(9)?.message(10)?.number(4)
        val output = config.number(6)
        return buildJsonObject {
            put("model", model)
            if (modelSession != null && modelSession.toLongOrNull()?.toString() == modelSession) {
                put("sessionId", modelSession)
            }
            if (threshold != null && threshold in 1L..Int.MAX_VALUE) put("compressionThreshold", threshold)
            if (output != null && output in 1L..Int.MAX_VALUE) put("maxOutputTokens", output)
            putJsonObject("systemInstruction") {
                putJsonArray("parts") { addJsonObject { put("text", system) } }
                put("role", "user")
            }
            tools(generation)?.let { put("tools", it) }
            // Do not include the selected step's reply in its own input.
            textInputs(messages.dropLast(1), stepIndex)?.let { (contents, indices) ->
                put("contents", contents)
                put("contentSteps", indices)
            }
        }
    }

    private fun tools(generation: AgyProto): JsonArray? {
        val declarations = generation.messages(8)
        if (declarations.isEmpty()) return null
        val tools = declarations.map { tool ->
            if (tool.fields() != toolFields) return null
            val name = tool.text(1) ?: return null
            val description = tool.text(2) ?: return null
            val schema = tool.text(3) ?: return null
            val parameters = try {
                Json.parseToJsonElement(schema) as? JsonObject ?: return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            buildJsonObject {
                put("description", description)
                put("name", name)
                put("parametersJsonSchema", parameters)
            }
        }
        return buildJsonArray {
            addJsonObject { put("functionDeclarations", JsonArray(tools)) }
        }
    }

    private fun textInputs(messages: List<AgyProto>, stepIndex: Int): Pair<JsonArray, JsonArray>? {
        if (messages.isEmpty()) return null
        var previous = -1L
        val indices = mutableListOf<JsonPrimitive>()
        val contents = messages.map { message ->
            // Media entries contain references, not bytes. Preserve the step-based reconstruction
            // for those entries, tools, signatures and unfamiliar part formats.
            if (!textFields.containsAll(message.fields())) return null
            val index = message.number(18) ?: 0L
            if (index <= previous || index >= stepIndex) return null
            val role = when (message.number(2)) {
                1L -> "user"
                2L -> "model"
                else -> return null
            }
            val text = message.text(3) ?: return null
            indices += JsonPrimitive(index)
            previous = index
            buildJsonObject {
                putJsonArray("parts") { addJsonObject { put("text", text) } }
                put("role", role)
            }
        }
        return JsonArray(contents) to JsonArray(indices)
    }

    data class Observation(
        val step: Int,
        val retained: Int?,
        val answerHash: String?,
    ) {
        val first get() = retained != null
    }

    data class ToolReceipt(
        val answer: Int,
        val step: Int,
        val sha256: String,
        val bytes: Long,
        val retainedBytes: Long,
    )

    data class Scan(
        val execution: String,
        val input: Int,
        val answer: Observation?,
        val checkpoints: List<Int>,
        val summaryAt: Map<Int, Int>,
        val current: Set<Int>,
        val terminalError: Int?,
        val noAnswerRequest: Boolean,
        val continuations: Map<Int, Int>,
        val tools: List<ToolReceipt>,
        val finalModelStep: Int? = null,
        val terminalCause: AgyCause? = null,
        val lastStepIndex: Int? = null,
    )

    fun merge(early: Scan?, late: Scan?): Scan? {
        if (early == null) return late
        if (late == null || late === early) return early
        if (early.execution != late.execution || early.input != late.input) {
            return early.copy(noAnswerRequest = false)
        }
        val first = early.answer
        val last = late.answer
        val answer = when {
            first == null -> last
            last == null -> first
            first.step != last.step -> return early
            else -> last.copy(retained = first.retained ?: last.retained)
        }
        return late.copy(
            answer = answer,
            checkpoints = (early.checkpoints + late.checkpoints).distinct(),
            summaryAt = early.summaryAt + late.summaryAt,
            current = early.current + late.current,
            noAnswerRequest = late.noAnswerRequest && answer == null && early.checkpoints.isEmpty() &&
                (early.terminalError == null || early.terminalError == late.terminalError),
            continuations = (early.continuations + late.continuations).toSortedMap(),
            tools = (early.tools + late.tools).distinct(),
            lastStepIndex = listOfNotNull(early.lastStepIndex, late.lastStepIndex).maxOrNull(),
        )
    }

    fun notices(
        attempt: String,
        prompt: Int,
        scan: Scan?,
        compacted: Boolean = false,
        budgetError: Boolean = false,
    ): List<UIMessage.CliNotice> = buildList {
        val checkpoints = scan?.checkpoints.orEmpty()
        if (compacted && checkpoints.isEmpty()) add(UIMessage.CliNotice(attempt, prompt, "compacted"))
        for (step in checkpoints) add(UIMessage.CliNotice(attempt, prompt, "compacted", step))
        if (scan != null) {
            val reported = mutableSetOf<Int>()
            for ((answer, checkpoint) in scan.summaryAt) {
                if (!reported.add(checkpoint)) continue
                val kind = if (checkpoint in scan.current) "current_summary" else "history_summary"
                add(UIMessage.CliNotice(attempt, prompt, kind, answer))
            }
        }
        if (budgetError) {
            add(UIMessage.CliNotice(attempt, prompt, "budget_error", scan?.terminalError))
            if (!compacted && scan?.noAnswerRequest == true) {
                add(UIMessage.CliNotice(attempt, prompt, "no_answer_request", scan.terminalError))
            }
        }
    }

    fun checkpoint(step: Step, execution: String): Boolean {
        if (step.kind != 23 || execution.isBlank()) return false
        val payload = step.payload
        val meta = payload.message(5) ?: return false
        val index = step.index.toLong()
        return payload.number(1) == 23L && payload.number(4) == 3L &&
            meta.text(12) == execution && meta.number(3) == 5L &&
            meta.message(20)?.number(2) == index && payload.message(30)?.number(12) == index &&
            (step.row.isEmpty() || step.row.str("type") == "CHECKPOINT" && step.row.str("source") == "SYSTEM" &&
                step.row.str("status") == "DONE")
    }

    private val genClip = Regex("""\n<truncated ([1-9][0-9]*) bytes>\z""")
    internal val logClip = Regex(
        """\n<truncated ([1-9][0-9]*) bytes>\n\nNOTE: The output was truncated because it was too long\. """ +
            """Use a more targeted query or a smaller range to get the information you need\.\z""",
    )

    internal fun hasClipMarker(text: String): Boolean =
        logClip.containsMatchIn(text) || genClip.containsMatchIn(text)

    private fun matchesConversationIdentity(
        system: String,
        sessionId: String,
        allowMissing: Boolean,
    ): Boolean {
        val identityLines = system.lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.trimStart().startsWith("Conversation ID:", ignoreCase = true) }
            .toList()
        return when (identityLines.size) {
            0 -> allowMissing
            1 -> identityLines[0] == "Conversation ID: $sessionId"
            else -> false
        }
    }

    /** The first planner step owns initial coverage even if its generation has already been reduced. */
    fun scan(
        sessionId: String,
        expected: String,
        steps: List<Step>,
        records: Map<Int, AgyProto?>,
        latestGeneration: Int?,
        allowMissingConversationId: Boolean,
        recentRequests: (List<AgyProto>) -> Boolean,
    ): Scan {
        val user = steps.first()
        val execution = checkNotNull(user.payload.message(5)?.text(12))
        val hasForeignExecution = steps.drop(1).any { step ->
            if (step.kind != 15 && step.kind != 17) return@any false
            val meta = runCatching { step.payload.message(5) }.getOrNull() ?: return@any false
            val hasField12 = runCatching { 12 in meta.fields() }.getOrElse { return@any true }
            if (!hasField12) return@any false
            val values = runCatching { meta.messages(12) }.getOrElse { return@any true }
            if (values.size != 1) return@any true
            val stepExecution = runCatching { meta.text(12) }.getOrElse { return@any true }
            !stepExecution.isNullOrEmpty() && stepExecution != execution
        }
        val answers = steps.filter { it.kind == 15 && it.payload.message(5)?.text(12) == execution }
        val checkpoints = steps.filter { checkpoint(it, execution) }
        val rendered = mutableMapOf<Int, JsonObject>()
        val current = mutableSetOf<Int>()
        for (step in checkpoints) {
            val body = step.payload.message(30) ?: continue
            // Either list budget can appear in the log. The answer's generation input must still match below.
            val summary = runCatching { AgyStepEvidence.checkpoint(step.row, body, model = null) }.getOrNull() ?: continue
            val requests = body.messages(30)
            if (requests.last().text(1) == expected && recentRequests(requests)) current += step.index
            rendered[step.index] = summary
        }
        val byIndex = steps.associateBy { it.index }
        val summaryAt = mutableMapOf<Int, Int>()
        val retained = mutableMapOf<Int, Int>()
        val tools = mutableListOf<ToolReceipt>()
        val first = answers.firstOrNull()
        for (answer in answers) {
            val record = records[answer.index] ?: continue
            val inputs = runCatching {
                inputs(sessionId, answer, record, allowMissingConversationId && answer === first)
            }.getOrNull() ?: continue
            val direct = inputs[user.index]
            val count = runCatching {
                when {
                    direct != null -> if (direct.number(2) == 1L) {
                        direct.text(3)?.let { retainedInput(it, expected) }
                    } else null
                    checkpoints.isEmpty() && absent(inputs, user, byIndex) -> 0
                    else -> null
                }
            }.getOrNull()
            if (count != null) retained[answer.index] = count
            var calls = emptyList<AgyProto>()
            for ((index, message) in inputs) {
                val step = byIndex[index] ?: continue
                if (step.kind == 15) {
                    calls = runCatching {
                        if (step.payload.message(5)?.text(12) == execution && message.number(2) == 2L &&
                            step.isModelAnswer()
                        ) message.messages(6) else emptyList()
                    }.getOrDefault(emptyList())
                } else if (step.kind == 23) {
                    val summary = rendered[index] ?: continue
                    if (index !in current && count == null) continue
                    val matches = runCatching {
                        message.number(2) == 1L && textFields.containsAll(message.fields()) &&
                            message.text(3)?.let { it == summary.str("summary") || it == summary.str("alternateSummary") } == true
                    }.getOrDefault(false)
                    if (matches) summaryAt[answer.index] = index
                } else if (step.kind == 132) {
                    runCatching { toolReceipt(answer, step, message, calls, execution) }.getOrNull()?.let(tools::add)
                }
            }
        }
        val last = answers.lastOrNull()
        val finalModel = if (hasForeignExecution) null else last?.takeIf {
            steps.lastOrNull() === it &&
                it.isModelAnswer() &&
                it.payload.message(20)?.messages(7)?.isEmpty() == true
        }
        val answerHash = finalModel?.payload?.message(20)?.text(1)
            ?.takeIf { it.isAgyErrorCandidate() }
            ?.let(CliPrompts::hash)
        val finalModelStep = finalModel?.index?.takeIf { answerHash != null }

        val lastStep = steps.last()
        val systemError = lastStep.takeIf { step ->
            if (step.kind != 17 || step.payload.number(4) != 3L) return@takeIf false
            val meta = step.payload.message(5) ?: return@takeIf false
            meta.number(3) == 5L &&
                (step.row.isEmpty() || step.row.str("type") == "ERROR_MESSAGE" &&
                    step.row.str("source") == "SYSTEM" && step.row.str("status") == "DONE")
        }
        // The bounded generation query returns -1 for an empty interval and null for an unreadable one.
        val noRequest = !hasForeignExecution && systemError != null && steps.size == 2 && latestGeneration == -1 && records.isEmpty() &&
            runCatching { systemError.isBudgetRejection(user, sessionId, execution) }.getOrDefault(false)
        val terminalSystem = systemError?.takeIf { !hasForeignExecution && (noRequest || it.payload.message(5)?.text(12) == execution) }
        val terminalPair: Pair<Int, AgyCause>? = when {
            hasForeignExecution -> null
            terminalSystem != null -> {
                val cause = if (noRequest) {
                    AgyCause.INPUT
                } else {
                    val msg = runCatching { terminalSystem.payload.message(24)?.message(3)?.text(2) }.getOrNull()
                    msg?.let(::diagnosticLineCause) ?: AgyCause.OTHER
                }
                terminalSystem.index to cause
            }
            else -> lastStep.plannerErrorCause(execution)?.let { lastStep.index to it }
        }
        return Scan(
            execution, user.index, first?.let { Observation(it.index, retained.remove(it.index), answerHash) },
            checkpoints.map { it.index }, summaryAt, current, terminalPair?.first, noRequest, retained, tools,
            finalModelStep = finalModelStep,
            terminalCause = terminalPair?.second,
            lastStepIndex = lastStep.index,
        )
    }

    private fun Step.plannerErrorCause(execution: String): AgyCause? {
        if (kind != 15 || execution.isBlank() || payload.number(4) != 7L) return null
        val meta = payload.message(5) ?: return null
        if (meta.number(3) != 2L || meta.text(12) != execution) return null
        if (row.isNotEmpty() && (row.str("type") != "PLANNER_RESPONSE" ||
                row.str("source") != "MODEL" || row.str("status") != "ERROR")
        ) return null
        val hasField31 = runCatching { 31 in payload.fields() }.getOrElse { return null }
        val protoErr = if (hasField31) {
            val errorMsgs = runCatching { payload.messages(31) }.getOrElse { return null }
            if (errorMsgs.size != 1) return null
            val errorMsg = errorMsgs.single()
            runCatching {
                errorMsg.fields()
                if (errorMsg.messages(2).size > 1) return null
                errorMsg.text(2)
            }.getOrElse { return null }?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val rowErr = row.str("error")?.takeIf { it.isNotEmpty() }
        if ((protoErr != null && isUserCancellationError(protoErr)) ||
            (rowErr != null && isUserCancellationError(rowErr))
        ) return null
        if (protoErr != null && rowErr != null && protoErr != rowErr) return null
        val errText = protoErr ?: rowErr ?: return null
        val firstLine = errText.firstNonBlankLine() ?: return null
        return diagnosticLineCause(firstLine) ?: AgyCause.OTHER
    }

    private fun Step.isBudgetRejection(user: Step, sessionId: String, execution: String): Boolean {
        if (user.kind != 14 || user.index < 0 || index.toLong() != user.index + 1L || execution.isBlank()) return false
        val input = user.payload.message(5) ?: return false
        val error = payload.message(5) ?: return false
        if (input.number(3) != 4L || user.payload.number(4) != 3L) return false
        // A pre-generation error can omit the execution ID. A conflicting or repeated ID is never equivalent.
        if (12 in error.fields() && error.text(12) != execution) return false
        val before = input.message(20) ?: return false
        val after = error.message(20) ?: return false
        val trajectory = before.text(1)?.takeIf { it.isNotBlank() } ?: return false
        val generation = before.number(3) ?: 0L
        if (after.text(1) != trajectory || before.text(4) != sessionId || after.text(4) != sessionId ||
            (before.number(2) ?: 0L) != user.index.toLong() || after.number(2) != index.toLong() ||
            generation < 0 || generation != (after.number(3) ?: 0L)
        ) return false
        val detail = payload.message(24)?.message(3) ?: return false
        if (detail.text(6) != "$trajectory-$index") return false
        val message = detail.text(2) ?: return false
        if (detail.text(9) != message || !"⚠ $message".isAgyInputBudgetError()) return false
        val info = Json.parseToJsonElement(detail.text(10) ?: return false) as? JsonObject ?: return false
        return info.str("@type") == "type.googleapis.com/google.rpc.ErrorInfo" &&
            info.str("domain") == "oneharness" && info.str("reason") == "CONTEXT_BUDGET_EXCEEDED"
    }

    private fun Step.isModelAnswer(): Boolean =
        payload.number(4) == 3L && payload.message(5)?.number(3) == 2L &&
            payload.message(20) != null && runCatching { 31 !in payload.fields() }.getOrDefault(false) &&
            (row.isEmpty() || row.str("type") == "PLANNER_RESPONSE" && row.str("source") == "MODEL" && row.str("status") == "DONE")

    private const val USER_CANCELLED_PHRASE = "context canceled by user"
    private val USER_CANCELLED_PATTERN = Regex("""\bcancell?ed\b(?:\s+|[^\n]*)\bby\s+user\b""", RegexOption.IGNORE_CASE)

    private fun isUserCancellationError(text: String): Boolean =
        text.contains(USER_CANCELLED_PHRASE, ignoreCase = true) ||
            USER_CANCELLED_PATTERN.containsMatchIn(text)

    private fun inputs(
        sessionId: String,
        answer: Step,
        row: AgyProto,
        allowMissingConversationId: Boolean,
    ): Map<Int, AgyProto>? {
        if (!answer.isModelAnswer() || row.numbers(2).firstOrNull() != answer.index.toLong()) return null
        val generation = row.message(1) ?: return null
        val system = generation.text(1) ?: return null
        if (!matchesConversationIdentity(system, sessionId, allowMissingConversationId)) return null
        val config = row.message(3) ?: return null
        val modelId = generation.number(3) ?: return null
        val usage = answer.payload.message(5)?.message(9)
        if (config.number(1) != modelId || usage?.number(1)?.let { it != modelId } == true) return null
        val model = AgyStepEvidence.model(modelId)
        if (model != null && answer.row.str("model")?.let { it != model } == true) return null
        val usageSessions = usage?.messages(8)?.filter { it.text(1) == "sessionId" }.orEmpty()
        if (usageSessions.size > 1) return null
        if (usageSessions.size == 1) {
            val modelSession = usageSessions[0].text(2) ?: return null
            val genSessions = generation.message(4)?.messages(8)?.filter { it.text(1) == "sessionId" }.orEmpty()
            if (genSessions.size != 1 || genSessions[0].text(2) != modelSession) return null
        }
        val messages = generation.messages(2)
        val response = messages.lastOrNull() ?: return null
        if (response.number(18) != answer.index.toLong() || response.number(2) != 2L) return null
        val result = linkedMapOf<Int, AgyProto>()
        var previous = -1L
        for (i in 0 until messages.lastIndex) {
            val input = messages[i]
            val index = input.number(18) ?: 0L
            if (index <= previous || index >= answer.index) return null
            result[index.toInt()] = input
            previous = index
        }
        return result
    }

    // Only a complete, ordered list of directly attributable later inputs proves the user step was omitted.
    private fun absent(inputs: Map<Int, AgyProto>, user: Step, steps: Map<Int, Step>): Boolean {
        if (inputs.isEmpty() || user.payload.message(19)?.messages(9)?.isNotEmpty() != false) return false
        for ((index, input) in inputs) {
            val step = steps[index] ?: return false
            if (index <= user.index || !textFields.containsAll(input.fields()) || input.number(2) != 1L) return false
            val meta = step.payload.message(5) ?: return false
            if (step.kind != 14 || meta.number(3) != 6L || step.payload.number(4) != 3L ||
                meta.text(12) != user.payload.message(5)?.text(12)
            ) return false
            val body = step.payload.message(19) ?: return false
            if (body.messages(9).isNotEmpty() || retainedInput(input.text(3) ?: return false, body.text(2) ?: return false) == null) {
                return false
            }
        }
        return true
    }

    private fun toolReceipt(
        answer: Step, step: Step, input: AgyProto, calls: List<AgyProto>, execution: String,
    ): ToolReceipt? {
        if (input.number(2) != 4L || step.payload.number(4) != 3L) return null
        if (step.row.isNotEmpty() && (step.row.str("type") != "GENERIC" || step.row.str("status") != "DONE")) return null
        val id = input.text(7)?.takeIf { it.isNotBlank() } ?: return null
        val meta = step.payload.message(5) ?: return null
        val call = meta.message(4) ?: return null
        if (meta.number(3) != 2L || meta.text(12) != execution || call.text(1) != id) return null
        val sent = calls.singleOrNull { it.text(1) == id } ?: return null
        val name = call.text(2) ?: return null
        val args = call.text(3) ?: return null
        if (sent.text(2) != name || sent.text(3) != args) return null
        val original = step.payload.message(140)?.message(2)?.text(1) ?: return null
        val text = input.text(3) ?: return null
        val count = if (text == original) original.length else clipped(text, original, 0) ?: return null
        return ToolReceipt(answer.index, step.index, CliPrompts.hash(original), original.utf8Size(), original.utf8Size(0, count))
    }

    private fun retainedInput(value: String, expected: String): Int? {
        val open = "<USER_REQUEST>\n"
        val close = "\n</USER_REQUEST>"
        if (!value.startsWith(open)) return null
        val end = open.length + expected.length
        if (value.startsWith(expected, open.length) && value.startsWith(close, end) &&
            (value.length == end + close.length || value[end + close.length] == '\n')
        ) return expected.length
        return clipped(value, expected, open.length)
    }

    private fun clipped(value: String, expected: String, offset: Int): Int? {
        val mark = genClip.find(value) ?: return null
        val length = (mark.range.first - offset).coerceAtLeast(0)
        if (length >= expected.length || !expected.regionMatches(0, value, offset, length)) return null
        val omitted = mark.groupValues[1].toLongOrNull() ?: return null
        if (omitted < expected.utf8Size(length)) return null
        // A literal marker that is also part of the original is ambiguous without the closing wrapper.
        if (expected.regionMatches(0, value, offset, value.length - offset)) return null
        return length
    }

    internal fun matchesUserLog(row: JsonObject, expected: String): Boolean {
        val logged = row.str("content") ?: return false
        if (retainedInput(logged, expected) != null || matchesClippedUserPrefix(logged, expected)) return true
        // Some native logs remove command escapes. Only the log is compared this way.
        val plain = expected.replace("\u200B", "").replace("\u2060", "")
        return plain != expected && retainedInput(logged, plain) != null
    }

    internal fun matchesClippedUserPrefix(loggedText: String, savedUserText: String): Boolean {
        if (!loggedText.startsWith("<USER_REQUEST>\n")) return false
        val match = logClip.find(loggedText) ?: return false
        val start = "<USER_REQUEST>\n".length
        val retained = loggedText.substring(start, match.range.first.coerceAtLeast(start))
        val retainedBytes = retained.encodeToByteArray()
        val savedBytes = savedUserText.encodeToByteArray()
        if (isProperBytePrefix(retainedBytes, savedBytes)) return true
        val stripped = savedUserText.replace("\u200B", "").replace("\u2060", "")
        return stripped != savedUserText && isProperBytePrefix(retainedBytes, stripped.encodeToByteArray())
    }

    private fun isProperBytePrefix(prefix: ByteArray, full: ByteArray): Boolean {
        if (prefix.size >= full.size) return false
        for (i in prefix.indices) {
            if (full[i] != prefix[i]) return false
        }
        return true
    }
}
