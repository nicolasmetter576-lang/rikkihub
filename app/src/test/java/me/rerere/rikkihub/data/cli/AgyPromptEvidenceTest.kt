package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.cli.AcpPromptResult.AgyEnd
import me.rerere.rikkihub.data.cli.AcpPromptResult.AgyEnd.Kind
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Step
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

class AgyPromptEvidenceTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun cleanup() {
        scope.cancel()
    }

    private fun varintField(field: Int, value: Long): ByteArray =
        AgyProto.varint(field shl 3) + AgyProto.varint(value.toInt())

    private fun msgField(field: Int, body: ByteArray): ByteArray =
        AgyProto.lengthDelimited(field, body)

    private fun stepMeta(
        source: Long,
        execution: String?,
        trajectory: String = "traj-1",
        stepIndex: Int = 0,
        generation: Long = 0,
        sessionId: String = "00000000-0000-0000-0000-000000000001",
    ): ByteArray {
        val ref = AgyProto.textField(1, trajectory) +
            varintField(2, stepIndex.toLong()) +
            varintField(3, generation) +
            AgyProto.textField(4, sessionId)
        return varintField(3, source) +
            (execution?.let { AgyProto.textField(12, it) } ?: ByteArray(0)) +
            msgField(20, ref)
    }

    private fun userStep(
        index: Int,
        execution: String,
        text: String,
        sessionId: String = "00000000-0000-0000-0000-000000000001",
        trajectory: String = "traj-1",
    ): Step {
        val payload = AgyProto(
            varintField(1, 14) +
                varintField(4, 3) +
                msgField(5, stepMeta(4, execution, trajectory, index, 0, sessionId)) +
                msgField(19, AgyProto.textField(2, text)),
        )
        val row = buildJsonObject {
            put("step_index", index)
            put("type", "USER_INPUT")
            put("source", "USER_EXPLICIT")
            put("status", "DONE")
            put("content", "<USER_REQUEST>\n$text\n</USER_REQUEST>")
        }
        return Step(index, 14, row, payload)
    }

    private fun modelDoneStep(
        index: Int,
        execution: String,
        text: String,
        errorField31: ByteArray? = null,
    ): Step {
        val payload = AgyProto(
            varintField(1, 15) +
                varintField(4, 3) +
                msgField(5, stepMeta(2, execution, stepIndex = index)) +
                msgField(20, AgyProto.textField(1, text)) +
                (errorField31?.let { msgField(31, it) } ?: ByteArray(0)),
        )
        val row = buildJsonObject {
            put("step_index", index)
            put("type", "PLANNER_RESPONSE")
            put("source", "MODEL")
            put("status", "DONE")
            put("content", text)
        }
        return Step(index, 15, row, payload)
    }

    private fun modelErrorStep(
        index: Int,
        execution: String?,
        protoError: String? = null,
        rowError: String? = null,
        rawErrorField31: ByteArray? = null,
        includeRow: Boolean = true,
    ): Step {
        val field31 = rawErrorField31 ?: protoError?.let { AgyProto.textField(2, it) }
        val payload = AgyProto(
            varintField(1, 15) +
                varintField(4, 7) +
                msgField(5, stepMeta(2, execution, stepIndex = index)) +
                (field31?.let { msgField(31, it) } ?: ByteArray(0)),
        )
        val row = if (!includeRow) JsonObject(emptyMap()) else buildJsonObject {
            put("step_index", index)
            put("type", "PLANNER_RESPONSE")
            put("source", "MODEL")
            put("status", "ERROR")
            rowError?.let { put("error", it) }
        }
        return Step(index, 15, row, payload)
    }

    private fun systemErrorStep(
        index: Int,
        execution: String?,
        message: String,
        sessionId: String = "00000000-0000-0000-0000-000000000001",
        trajectory: String = "traj-1",
        errorInfoJson: String? = null,
    ): Step {
        val detail = AgyProto.textField(2, message) +
            AgyProto.textField(6, "$trajectory-$index") +
            AgyProto.textField(9, message) +
            (errorInfoJson?.let { AgyProto.textField(10, it) } ?: ByteArray(0))
        val payload = AgyProto(
            varintField(1, 17) +
                varintField(4, 3) +
                msgField(5, stepMeta(5, execution, trajectory, index, 0, sessionId)) +
                msgField(24, msgField(3, detail)),
        )
        val row = buildJsonObject {
            put("step_index", index)
            put("type", "ERROR_MESSAGE")
            put("source", "SYSTEM")
            put("status", "DONE")
            put("content", message)
        }
        return Step(index, 17, row, payload)
    }

    private fun transcriptFile(dataDir: File, sessionId: String): File =
        File(dataDir, "brain/$sessionId/.system_generated/logs/transcript_full.jsonl").apply {
            parentFile?.mkdirs()
        }

    private fun writeLines(file: File, vararg lines: String) {
        file.writeText(lines.joinToString("\n") + "\n")
    }

    private fun appendLines(file: File, vararg lines: String) {
        file.appendText(lines.joinToString("\n") + "\n")
    }

    @Test
    fun scanRecognizesPlannerErrorBranchExcludesUserCancelAndKeepsStrictExecutionRules() {
        val sid = "00000000-0000-0000-0000-000000000001"
        val user = userStep(0, "exec-1", "hello", sid)

        // Branch B: safety, output limit, input budget, generic, raw bytes(31)
        val safetyMsg = "generating and executing: A response attempt was blocked by content safety filters: PROHIBITED_CONTENT\nOutput retries exhausted"
        val safetyScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, modelErrorStep(1, "exec-1", protoError = safetyMsg, rowError = safetyMsg)),
            emptyMap(), -1, false,
        ) { false }
        assertEquals(1, safetyScan.terminalError)
        assertEquals(AgyCause.FILTER, safetyScan.terminalCause)
        assertFalse(safetyScan.noAnswerRequest)

        val outputMsg = "generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit"
        val outputScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, modelErrorStep(1, "exec-1", protoError = outputMsg, rowError = null)),
            emptyMap(), -1, false,
        ) { false }
        assertEquals(1, outputScan.terminalError)
        assertEquals(AgyCause.OUTPUT, outputScan.terminalCause)

        val inputMsg = "generating and executing: serializing trajectory: no messages fit within the context token budget"
        val inputScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, modelErrorStep(1, "exec-1", protoError = null, rowError = inputMsg)),
            emptyMap(), -1, false,
        ) { false }
        assertEquals(1, inputScan.terminalError)
        assertEquals(AgyCause.INPUT, inputScan.terminalCause)
        assertFalse(inputScan.noAnswerRequest)

        val rawBytesScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, modelErrorStep(1, "exec-1", rawErrorField31 = varintField(7, 13))),
            emptyMap(), -1, false,
        ) { false }
        assertNull("field 31 without decoded text must not default to OTHER", rawBytesScan.terminalError)
        assertNull("field 31 without decoded text must not default to OTHER", rawBytesScan.terminalCause)

        val genericTextScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, modelErrorStep(1, "exec-1", protoError = "generating and executing: unexpected timeout", rowError = null)),
            emptyMap(), -1, false,
        ) { false }
        assertEquals(1, genericTextScan.terminalError)
        assertEquals(AgyCause.OTHER, genericTextScan.terminalCause)

        // Corrupt/unparseable field 31 bytes and repeated field 31 MUST return null even if rowError is present!
        val corruptField31Scan = AgyGenerationEvidence.scan(
            sid, "hello",
            listOf(user, modelErrorStep(1, "exec-1", rowError = safetyMsg, rawErrorField31 = byteArrayOf(0xFF.toByte(), 0xFF.toByte()))),
            emptyMap(), -1, false,
        ) { false }
        assertNull(corruptField31Scan.terminalError)
        assertNull(corruptField31Scan.terminalCause)

        val repeatedField31Payload = AgyProto(
            varintField(1, 15) +
                varintField(4, 7) +
                msgField(5, stepMeta(2, "exec-1", stepIndex = 1)) +
                msgField(31, AgyProto.textField(2, safetyMsg)) +
                msgField(31, AgyProto.textField(2, safetyMsg)),
        )
        val repeatedField31Step = Step(
            1, 15,
            buildJsonObject {
                put("step_index", 1)
                put("type", "PLANNER_RESPONSE")
                put("source", "MODEL")
                put("status", "ERROR")
                put("error", safetyMsg)
            },
            repeatedField31Payload,
        )
        val repeatedField31ErrorScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, repeatedField31Step), emptyMap(), -1, false,
        ) { false }
        assertNull(repeatedField31ErrorScan.terminalError)
        assertNull(repeatedField31ErrorScan.terminalCause)

        // Mismatch between proto error and row error -> rejected
        val conflictScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, modelErrorStep(1, "exec-1", protoError = safetyMsg, rowError = outputMsg)),
            emptyMap(), -1, false,
        ) { false }
        assertNull(conflictScan.terminalError)
        assertNull(conflictScan.terminalCause)

        // Different or missing execution -> rejected (never relaxes 2-step missing execution)
        for (badExec in listOf(null, "exec-other")) {
            val badScan = AgyGenerationEvidence.scan(
                sid, "hello", listOf(user, modelErrorStep(1, badExec, protoError = safetyMsg, rowError = safetyMsg)),
                emptyMap(), -1, false,
            ) { false }
            assertNull("badExec=$badExec", badScan.terminalError)
            assertNull("badExec=$badExec", badScan.terminalCause)
        }

        // User cancellation (single-line, multi-line, double-L variant, in protoErr or rowErr) MUST be excluded!
        for (cancelText in listOf(
            "context canceled by user",
            "generating and executing: context canceled by user\n",
            "generating and executing: internal wrapper\ncontext canceled by user",
            "generating and executing:\nrequest cancelled by user\ntrailing detail",
        )) {
            val cancelScan = AgyGenerationEvidence.scan(
                sid, "hello", listOf(user, modelErrorStep(1, "exec-1", protoError = cancelText, rowError = cancelText)),
                emptyMap(), -1, false,
            ) { false }
            assertNull("cancel=$cancelText", cancelScan.terminalError)
            assertNull("cancel=$cancelText", cancelScan.terminalCause)
        }
        val rowCancelScan = AgyGenerationEvidence.scan(
            sid, "hello",
            listOf(user, modelErrorStep(1, "exec-1", protoError = null, rowError = "wrapper line\ncontext canceled by user")),
            emptyMap(), -1, false,
        ) { false }
        assertNull(rowCancelScan.terminalError)
        assertNull(rowCancelScan.terminalCause)

        // Branch A: kind == 17 ERROR_MESSAGE with strict noRequest vs missing execution non-budget
        val budgetMsg = "agent executor error: generating and executing: serializing trajectory: no messages fit within the context token budget"
        val budgetInfo = """{"@type":"type.googleapis.com/google.rpc.ErrorInfo","domain":"oneharness","reason":"CONTEXT_BUDGET_EXCEEDED"}"""
        val noReqScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, systemErrorStep(1, null, budgetMsg, sid, errorInfoJson = budgetInfo)),
            emptyMap(), -1, false,
        ) { false }
        assertTrue(noReqScan.noAnswerRequest)
        assertEquals(1, noReqScan.terminalError)
        assertEquals(AgyCause.INPUT, noReqScan.terminalCause)

        // Non-budget 2-step system error without execution MUST remain null
        val noExecNonBudget = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, systemErrorStep(1, null, "agent executor error: transient network drop", sid)),
            emptyMap(), -1, false,
        ) { false }
        assertFalse(noExecNonBudget.noAnswerRequest)
        assertNull(noExecNonBudget.terminalError)
        assertNull(noExecNonBudget.terminalCause)

        // Verified safety quote produces answerHash + finalModelStep; error field 31 disqualifies isModelAnswer
        val safetyQuote = "$AGY_CONTENT_SAFETY_ERROR."
        val quoteScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, modelDoneStep(1, "exec-1", safetyQuote)),
            emptyMap(), -1, false,
        ) { false }
        assertEquals(CliPrompts.hash(safetyQuote), quoteScan.answer?.answerHash)
        assertEquals(1, quoteScan.finalModelStep)

        val poisonedModelScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, modelDoneStep(1, "exec-1", safetyQuote, errorField31 = AgyProto.textField(2, "err"))),
            emptyMap(), -1, false,
        ) { false }
        assertNull(poisonedModelScan.answer?.answerHash)
        assertNull(poisonedModelScan.finalModelStep)

        // notices honors caller's budgetError even if scan.answer.answerHash is non-null
        val notices = AgyGenerationEvidence.notices("att-1", 0, quoteScan, compacted = false, budgetError = true)
        assertEquals(listOf("budget_error"), notices.map { it.kind })
    }

    @Test
    fun promptSourceEnforcesAuthorizationRevocationTransientLeaseAndFinalReadCacheBypass() = runBlocking {
        val root = temp.newFolder("root")
        val dataDir = File(root, "profile/antigravity-cli").apply { mkdirs() }
        val scratch = File(root, "scratch").apply { mkdirs() }
        val sid = "00000000-0000-0000-0000-000000000002"
        val log = transcriptFile(dataDir, sid)

        // 1. Unauthorized (epoch == null) never reads or inspects
        writeLines(
            log,
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\nhi\n</USER_REQUEST>"}""",
        )
        val unauthCalls = AtomicInteger()
        val unauthorized = AgyPromptSource(
            root, dataDir, scratch, fresh = true, cursor = null, conversationId = Uuid.random(),
            currentArchiveEpoch = { null },
            inspectDelivery = { _, _, _, _, _, _, _, _, _, _ -> unauthCalls.incrementAndGet(); null },
        )
        unauthorized.beforeWrite(sid)
        assertNull(unauthorized.observe("hi", requireEvidence = true, sessionId = sid, finalRead = true))
        assertEquals(0, unauthCalls.get())

        // 2. Authorized: finalRead=false caches by digest; finalRead=true MUST bypass cache and re-scan; revocation clears cache
        val epoch = AtomicReference<Long?>(42L)
        val leaseActive = AtomicBoolean(true)
        val reqId = Uuid.random().toHexString()
        val inspectCalls = AtomicInteger()
        val returnedScan = AtomicReference<AgyGenerationEvidence.Scan?>()
        val transient = AgyPromptSource.TransientChannel(reqId, sid, dataDir) { leaseActive.get() }
        // Start with empty log so fresh cursor is step=-1
        log.delete()
        val source = AgyPromptSource(
            root, dataDir, scratch, fresh = true, cursor = null, conversationId = Uuid.random(),
            transientChannel = transient,
            currentArchiveEpoch = { epoch.get() },
            inspectDelivery = { _, _, _, _, _, _, _, _, _, active ->
                inspectCalls.incrementAndGet()
                if (!active()) null else returnedScan.get()
            },
        )
        source.beforeWrite(sid, reqId)

        writeLines(
            log,
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\nhi\n</USER_REQUEST>"}""",
            """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","status":"ERROR","error":"generating and executing: A response attempt was blocked by content safety filters"}""",
        )

        val scan1 = AgyGenerationEvidence.Scan(
            execution = "exec-1", input = 0, answer = AgyGenerationEvidence.Observation(1, retained = 2, answerHash = null),
            checkpoints = emptyList(), summaryAt = emptyMap(), current = emptySet(),
            terminalError = null, noAnswerRequest = false, continuations = emptyMap(), tools = emptyList(),
        )
        val scan2 = scan1.copy(terminalError = 1, terminalCause = AgyCause.FILTER)
        returnedScan.set(scan1)

        // status=="ERROR" triggers inspect even when requireEvidence=false!
        assertEquals(scan1, source.observe("hi", requireEvidence = false, sessionId = sid, providerRequest = reqId, finalRead = false))
        assertEquals(1, inspectCalls.get())

        // Second finalRead=false with identical digest hits cache
        returnedScan.set(scan2)
        assertEquals(scan1, source.observe("hi", requireEvidence = false, sessionId = sid, providerRequest = reqId, finalRead = false))
        assertEquals(1, inspectCalls.get())

        // finalRead=true MUST bypass cache and re-scan!
        assertEquals(scan2, source.observe("hi", requireEvidence = false, sessionId = sid, providerRequest = reqId, finalRead = true))
        assertEquals(2, inspectCalls.get())

        // Lease expiration immediately blocks observation and clears cache
        leaseActive.set(false)
        assertNull(source.observe("hi", requireEvidence = true, sessionId = sid, providerRequest = reqId, finalRead = false))
        assertEquals(2, inspectCalls.get())

        // Restoring lease with revoked epoch still fails
        leaseActive.set(true)
        epoch.set(99L)
        assertNull(source.observe("hi", requireEvidence = true, sessionId = sid, providerRequest = reqId, finalRead = false))
        assertEquals(2, inspectCalls.get())
    }

    @Test
    fun promptSourceHandlesMultiInputTruncationLeadingRowsHalfLineJsonAndUnknownSources() = runBlocking {
        val root = temp.newFolder("multi-root")
        val dataDir = File(root, "profile/antigravity-cli").apply { mkdirs() }
        val scratch = File(root, "scratch").apply { mkdirs() }
        val sid = "00000000-0000-0000-0000-000000000003"
        val log = transcriptFile(dataDir, sid)

        // Baseline prior turn at step 0..1
        writeLines(
            log,
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\nold\n</USER_REQUEST>"}""",
            """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"old reply"}""",
        )

        val seenTrace = AtomicReference<List<JsonObject>?>()
        val dummyScan = AgyGenerationEvidence.Scan(
            "exec-2", 3, null, emptyList(), emptyMap(), emptySet(), null, false, emptyMap(), emptyList(),
        )
        fun makeSource(): AgyPromptSource = AgyPromptSource(
            root, dataDir, scratch, fresh = false, cursor = null, conversationId = Uuid.random(),
            currentArchiveEpoch = { 1L },
            inspectDelivery = { _, _, _, _, _, _, tr, _, _, _ -> seenTrace.set(tr); dummyScan },
        ).also { it.beforeWrite(sid) }

        val source = makeSource()

        // Append: leading SYSTEM_MESSAGE (step 2), matching USER_EXPLICIT (step 3), system retry USER_INPUT (step 4),
        // model DONE (step 5), NEXT turn USER_EXPLICIT (step 6), NEXT turn model ERROR (step 7)
        appendLines(
            log,
            """{"step_index":2,"source":"SYSTEM","type":"SYSTEM_MESSAGE","status":"DONE","content":"session notice"}""",
            """{"step_index":3,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\nquestion-A\n</USER_REQUEST>"}""",
            """{"step_index":4,"source":"SYSTEM","type":"USER_INPUT","status":"DONE","content":"Error: retry"}""",
            """{"step_index":5,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"answer-A"}""",
            """{"step_index":6,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\nquestion-B\n</USER_REQUEST>"}""",
            """{"step_index":7,"source":"MODEL","type":"PLANNER_RESPONSE","status":"ERROR","error":"later turn error"}""",
        )

        // Verify AgyProfileStore.transcriptSince default singleInput=true was NOT altered
        val cursorAfter1 = AgyProfileStore.transcriptCursor(dataDir, sid)!!
        assertNotNull(cursorAfter1)
        val rawBefore = AgyProfileStore.Companion.TranscriptCursor(
            sid, log.name,
            fileSizeOfFirstLines(log, 2),
            1,
            log.readLines()[1].toByteArray().size,
            sha256Hex(log.readLines()[1]),
        )
        assertNull("Default singleInput=true must still reject multiple USER_INPUT steps", AgyProfileStore.transcriptSince(dataDir, rawBefore))

        // observe() keeps leading SYSTEM_MESSAGE at index 0 (NO trimming of leading rows!) and truncates before step 6
        assertNotNull(source.observe("question-A", requireEvidence = true, sessionId = sid, finalRead = true))
        val passed = checkNotNull(seenTrace.get())
        assertEquals(listOf(2, 3, 4, 5), passed.map { (it["step_index"] as JsonPrimitive).content.toInt() })

        // Mismatched expected input -> abandoned
        seenTrace.set(null)
        assertNull(source.observe("different-question", requireEvidence = true, sessionId = sid, finalRead = true))
        assertNull(seenTrace.get())

        // Unknown USER_INPUT source -> abandoned
        val sidUnknown = "00000000-0000-0000-0000-000000000004"
        val logUnknown = transcriptFile(dataDir, sidUnknown)
        val srcUnknown = AgyPromptSource(
            root, dataDir, scratch, fresh = true, cursor = null, conversationId = Uuid.random(),
            currentArchiveEpoch = { 1L },
            inspectDelivery = { _, _, _, _, _, _, tr, _, _, _ -> seenTrace.set(tr); dummyScan },
        ).also { it.beforeWrite(sidUnknown) }
        writeLines(
            logUnknown,
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\nq\n</USER_REQUEST>"}""",
            """{"step_index":1,"source":"MYSTERY_SOURCE","type":"USER_INPUT","status":"DONE","content":"ambiguous"}""",
            """{"step_index":2,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"ok"}""",
        )
        seenTrace.set(null)
        assertNull(srcUnknown.observe("q", requireEvidence = true, sessionId = sidUnknown, finalRead = true))
        assertNull(seenTrace.get())

        // Half-written JSON line safely converts to null without throwing
        val sidHalf = "00000000-0000-0000-0000-000000000005"
        val logHalf = transcriptFile(dataDir, sidHalf)
        val srcHalf = AgyPromptSource(
            root, dataDir, scratch, fresh = true, cursor = null, conversationId = Uuid.random(),
            currentArchiveEpoch = { 1L },
            inspectDelivery = { _, _, _, _, _, _, tr, _, _, _ -> seenTrace.set(tr); dummyScan },
        ).also { it.beforeWrite(sidHalf) }
        logHalf.writeText(
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\nq\n</USER_REQUEST>"}""" + "\n" +
                """{"step_index":1,"source":"MODEL","type":"PLANNER_RES""",
        )
        assertNull(srcHalf.observe("q", requireEvidence = true, sessionId = sidHalf, finalRead = true))

        // Indeterminate trailing status on finalRead=true -> abandoned
        val sidRunning = "00000000-0000-0000-0000-000000000006"
        val logRunning = transcriptFile(dataDir, sidRunning)
        val srcRunning = AgyPromptSource(
            root, dataDir, scratch, fresh = true, cursor = null, conversationId = Uuid.random(),
            currentArchiveEpoch = { 1L },
            inspectDelivery = { _, _, _, _, _, _, tr, _, _, _ -> seenTrace.set(tr); dummyScan },
        ).also { it.beforeWrite(sidRunning) }
        writeLines(
            logRunning,
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\nq\n</USER_REQUEST>"}""",
            """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","status":"RUNNING","content":"in progress"}""",
        )
        assertNull(srcRunning.observe("q", requireEvidence = true, sessionId = sidRunning, finalRead = true))
    }

    @Test
    fun laggedDiskErrorNeverVetoesNormalProseInAcpSessionWhileMissingProseStillHonorsIt() = runBlocking {
        withTimeout(15_000L) {
            val initAgy = buildJsonObject {
                putJsonObject("agentInfo") { put("name", "Antigravity"); put("version", "1.6.7") }
                putJsonObject("agentCapabilities") {
                    putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                    putJsonObject("_meta") { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", true) } } }
                }
            }
            val agent = AcpSessionChannelTest.FakeAgent(initAgy)
            val session = agent.session(scope)
            session.initialize(isBuiltInAgy = true)
            val channel = session.open(null, "/w", null).channel

            val root = temp.newFolder("lag-root")
            val dataDir = File(root, "profile/antigravity-cli").apply { mkdirs() }
            val scratch = File(root, "scratch").apply { mkdirs() }
            val inspectCalls = AtomicInteger()
            fun freshSource(scan: AgyGenerationEvidence.Scan?) = AgyPromptSource(
                root, dataDir, scratch, fresh = true, cursor = null, conversationId = Uuid.random(),
                currentArchiveEpoch = { 7L },
                inspectDelivery = { _, _, _, _, _, _, _, _, _, _ ->
                    inspectCalls.incrementAndGet()
                    scan
                },
            )
            val laggedErrorScan = AgyGenerationEvidence.Scan(
                execution = "exec-lag", input = 0, answer = null,
                checkpoints = emptyList(), summaryAt = emptyMap(), current = emptySet(),
                terminalError = 1, noAnswerRequest = false, continuations = emptyMap(), tools = emptyList(),
                finalModelStep = null, terminalCause = AgyCause.FILTER,
            )

            // 1. Normal prose arrived over ACP -> lagged disk ERROR WAS observed, yet must NOT veto normal prose!
            val proseTurn = scope.async {
                withContext(freshSource(laggedErrorScan)) {
                    channel.prompt(
                        blocks = listOf(buildJsonObject { put("type", "text"); put("text", "tell a story") }),
                        onUpdate = {},
                        onPermission = { AcpPermissionOutcome.Cancelled },
                    )
                }
            }
            val req1 = agent.next { it["method"]?.let { m -> (m as JsonPrimitive).content } == "session/prompt" }
            agent.update(channel.sessionId, "正常回复正文。")
            agent.reply(req1["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            val proseResult = proseTurn.await()
            assertEquals(1, inspectCalls.get())
            assertEquals(AgyEnd(Kind.COMPLETE), proseResult.agyEnd)

            // 2. Empty/no visible prose over ACP -> same disk ERROR DOES classify as CONTENT_FILTER!
            val emptyTurn = scope.async {
                withContext(freshSource(laggedErrorScan)) {
                    channel.prompt(
                        blocks = listOf(buildJsonObject { put("type", "text"); put("text", "blocked prompt") }),
                        onUpdate = {},
                        onPermission = { AcpPermissionOutcome.Cancelled },
                    )
                }
            }
            val req2 = agent.next { it["method"]?.let { m -> (m as JsonPrimitive).content } == "session/prompt" }
            agent.reply(req2["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            val emptyResult = emptyTurn.await()
            assertEquals(2, inspectCalls.get())
            assertEquals(AgyEnd(Kind.CONTENT_FILTER), emptyResult.agyEnd)

            // 3. Verified quote with finalModelStep != null succeeds; missing finalModelStep stays rejected!
            val quoted = "$AGY_CONTENT_SAFETY_ERROR."
            val verifiedScan = AgyGenerationEvidence.Scan(
                execution = "exec-quote", input = 0,
                answer = AgyGenerationEvidence.Observation(1, retained = 5, answerHash = CliPrompts.hash(quoted)),
                checkpoints = emptyList(), summaryAt = emptyMap(), current = emptySet(),
                terminalError = null, noAnswerRequest = false, continuations = emptyMap(), tools = emptyList(),
                finalModelStep = 1, terminalCause = null,
            )
            val verifiedTurn = scope.async {
                withContext(freshSource(verifiedScan)) {
                    channel.prompt(
                        blocks = listOf(buildJsonObject { put("type", "text"); put("text", "quote it") }),
                        onUpdate = {},
                        onPermission = { AcpPermissionOutcome.Cancelled },
                    )
                }
            }
            val req3 = agent.next { it["method"]?.let { m -> (m as JsonPrimitive).content } == "session/prompt" }
            agent.update(channel.sessionId, quoted)
            agent.reply(req3["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(AgyEnd(Kind.COMPLETE, verifiedQuote = true), verifiedTurn.await().agyEnd)

            val nonFinalScan = verifiedScan.copy(finalModelStep = null)
            val nonFinalTurn = scope.async {
                withContext(freshSource(nonFinalScan)) {
                    channel.prompt(
                        blocks = listOf(buildJsonObject { put("type", "text"); put("text", "quote it again") }),
                        onUpdate = {},
                        onPermission = { AcpPermissionOutcome.Cancelled },
                    )
                }
            }
            val req4 = agent.next { it["method"]?.let { m -> (m as JsonPrimitive).content } == "session/prompt" }
            agent.update(channel.sessionId, quoted)
            agent.reply(req4["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(AgyEnd(Kind.CONTENT_FILTER, verifiedQuote = false), nonFinalTurn.await().agyEnd)
        }
    }

    @Test
    fun foreignExecutionRepeatedField31AnswerRegressionAndLaggedDbRejectTerminalProof() = runBlocking {
        val sid = "00000000-0000-0000-0000-000000000009"
        val user = userStep(0, "E1", "hello", sid)
        val safetyQuote = "$AGY_CONTENT_SAFETY_ERROR."

        // 1. USER(E1) -> MODEL(E2) -> MODEL(E1, DONE, quote) suppresses terminal proof while keeping delivery coverage.
        val foreignModel = modelDoneStep(1, "E2", "foreign answer")
        val ownFinalQuote = modelDoneStep(2, "E1", safetyQuote)
        val genRecord = AgyProto(
            msgField(
                1,
                AgyProto.textField(1, "Conversation ID: $sid") +
                    msgField(2, varintField(2, 1) + AgyProto.textField(3, "<USER_REQUEST>\nhello\n</USER_REQUEST>") + varintField(18, 0)) +
                    msgField(2, varintField(2, 2) + AgyProto.textField(3, safetyQuote) + varintField(18, 2)) +
                    varintField(3, 1),
            ) +
                varintField(2, 2) +
                msgField(3, varintField(1, 1)),
        )
        val foreignQuoteScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, foreignModel, ownFinalQuote), mapOf(2 to genRecord), 0, false,
        ) { false }
        assertEquals("Initial delivery retained coverage must still be computed", 5, foreignQuoteScan.answer?.retained)
        assertNull("Foreign execution must suppress answerHash", foreignQuoteScan.answer?.answerHash)
        assertNull("Foreign execution must suppress finalModelStep", foreignQuoteScan.finalModelStep)
        assertNull("Foreign execution must suppress terminalCause", foreignQuoteScan.terminalCause)

        val foreignErrScan = AgyGenerationEvidence.scan(
            sid, "hello",
            listOf(user, foreignModel, modelErrorStep(2, "E1", protoError = "generating and executing: blocked by content safety filters")),
            emptyMap(), -1, false,
        ) { false }
        assertNull(foreignErrScan.terminalCause)
        assertNull(foreignErrScan.terminalError)

        // 2. Repeated field 31 on kind==15 DONE disqualifies isModelAnswer() (no singleOrNull null-bypass!).
        val repeatedField31Done = Step(
            1, 15,
            buildJsonObject {
                put("step_index", 1)
                put("type", "PLANNER_RESPONSE")
                put("source", "MODEL")
                put("status", "DONE")
                put("content", safetyQuote)
            },
            AgyProto(
                varintField(1, 15) +
                    varintField(4, 3) +
                    msgField(5, stepMeta(2, "E1", stepIndex = 1)) +
                    msgField(20, AgyProto.textField(1, safetyQuote)) +
                    msgField(31, AgyProto.textField(2, "err-a")) +
                    msgField(31, AgyProto.textField(2, "err-b")),
            ),
        )
        val repeatedDoneScan = AgyGenerationEvidence.scan(
            sid, "hello", listOf(user, repeatedField31Done), emptyMap(), -1, false,
        ) { false }
        assertNull("Repeated field 31 must disqualify answerHash", repeatedDoneScan.answer?.answerHash)
        assertNull("Repeated field 31 must disqualify finalModelStep", repeatedDoneScan.finalModelStep)

        // 3. DB lagging behind JSONL on finalRead=true clears terminal proof while preserving retained coverage.
        val lagRoot = temp.newFolder("db-lag-root")
        val lagDataDir = File(lagRoot, "profile/antigravity-cli").apply { mkdirs() }
        val lagScratch = File(lagRoot, "scratch").apply { mkdirs() }
        val lagLog = transcriptFile(lagDataDir, sid)
        val dbLaggedScan = AgyGenerationEvidence.Scan(
            execution = "E1",
            input = 0,
            answer = AgyGenerationEvidence.Observation(1, retained = 5, answerHash = CliPrompts.hash(safetyQuote)),
            checkpoints = emptyList(),
            summaryAt = emptyMap(),
            current = emptySet(),
            terminalError = 1,
            noAnswerRequest = false,
            continuations = emptyMap(),
            tools = emptyList(),
            finalModelStep = 1,
            terminalCause = AgyCause.FILTER,
            lastStepIndex = 1,
        )
        val lagSource = AgyPromptSource(
            lagRoot, lagDataDir, lagScratch, fresh = true, cursor = null, conversationId = Uuid.random(),
            currentArchiveEpoch = { 1L },
            inspectDelivery = { _, _, _, _, _, _, _, _, _, _ -> dbLaggedScan },
        ).also { it.beforeWrite(sid) }
        writeLines(
            lagLog,
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","status":"DONE","content":"<USER_REQUEST>\nhello\n</USER_REQUEST>"}""",
            """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","status":"ERROR","error":"blocked by content safety filters"}""",
            """{"step_index":2,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"recovered ok"}""",
        )
        val observedLag = lagSource.observe("hello", requireEvidence = true, sessionId = sid, finalRead = true)
        assertNotNull(observedLag)
        assertEquals(5, observedLag!!.answer?.retained)
        assertNull("Lagged DB must drop answerHash", observedLag.answer?.answerHash)
        assertNull("Lagged DB must drop finalModelStep", observedLag.finalModelStep)
        assertNull("Lagged DB must drop terminalCause", observedLag.terminalCause)

        // 4. Turn.isCompatibleProofScan rejects early.answer != null -> late.answer == null regression.
        withTimeout(15_000L) {
            val initAgy = buildJsonObject {
                putJsonObject("agentInfo") { put("name", "Antigravity"); put("version", "1.6.7") }
                putJsonObject("agentCapabilities") {
                    putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                    putJsonObject("_meta") { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", true) } } }
                }
            }
            val agent = AcpSessionChannelTest.FakeAgent(initAgy)
            val session = agent.session(scope)
            session.initialize(isBuiltInAgy = true)
            val channel = session.open(null, "/w", null).channel

            val regRoot = temp.newFolder("regress-root")
            val regDataDir = File(regRoot, "profile/antigravity-cli").apply { mkdirs() }
            val regScratch = File(regRoot, "scratch").apply { mkdirs() }
            val callIndex = AtomicInteger()
            val earlyObserved = kotlinx.coroutines.CompletableDeferred<Unit>()
            val earlyWithAnswer = AgyGenerationEvidence.Scan(
                execution = "E-reg", input = 0,
                answer = AgyGenerationEvidence.Observation(1, retained = 5, answerHash = null),
                checkpoints = emptyList(), summaryAt = emptyMap(), current = emptySet(),
                terminalError = null, noAnswerRequest = false, continuations = emptyMap(), tools = emptyList(),
                lastStepIndex = 1,
            )
            val lateRegressed = AgyGenerationEvidence.Scan(
                execution = "E-reg", input = 0,
                answer = null,
                checkpoints = emptyList(), summaryAt = emptyMap(), current = emptySet(),
                terminalError = 1, noAnswerRequest = false, continuations = emptyMap(), tools = emptyList(),
                finalModelStep = null, terminalCause = AgyCause.FILTER, lastStepIndex = 1,
            )
            val regSource = AgyPromptSource(
                regRoot, regDataDir, regScratch, fresh = true, cursor = null, conversationId = Uuid.random(),
                currentArchiveEpoch = { 3L },
                inspectDelivery = { _, _, _, _, _, _, _, _, _, _ ->
                    if (callIndex.getAndIncrement() == 0) {
                        earlyWithAnswer.also { earlyObserved.complete(Unit) }
                    } else {
                        lateRegressed
                    }
                },
            )
            val turn = scope.async {
                withContext(regSource) {
                    channel.prompt(
                        blocks = listOf(buildJsonObject { put("type", "text"); put("text", "check") }),
                        onUpdate = {},
                        onPermission = { AcpPermissionOutcome.Cancelled },
                    )
                }
            }
            val req = agent.next { it["method"]?.let { m -> (m as JsonPrimitive).content } == "session/prompt" }
            agent.rawUpdate(channel.sessionId, buildJsonObject {
                put("sessionUpdate", "tool_call")
                put("toolCallId", "t-reg")
                put("status", "in_progress")
            })
            earlyObserved.await()
            agent.rawUpdate(channel.sessionId, buildJsonObject {
                put("sessionUpdate", "tool_call_update")
                put("toolCallId", "t-reg")
                put("status", "completed")
            })
            agent.reply(req["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            val res = turn.await()
            assertEquals("Regressed late.answer==null must not override turn with terminalCause=FILTER", AgyEnd(Kind.COMPLETE), res.agyEnd)
        }
    }

    private fun fileSizeOfFirstLines(file: File, count: Int): Long =
        file.readLines().take(count).sumOf { it.toByteArray().size + 1L }

    private fun sha256Hex(line: String): String = CliPrompts.hash(line)
}
