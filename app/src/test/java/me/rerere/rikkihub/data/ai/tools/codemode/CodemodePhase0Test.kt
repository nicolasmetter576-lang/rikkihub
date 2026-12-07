package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.tavern.token.TokenCounter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

class CodemodePhase0Test {

    private class FakeThreadMarker(val value: String) :
        AbstractCoroutineContextElement(Key),
        ThreadContextElement<String?> {
        companion object Key : CoroutineContext.Key<FakeThreadMarker> {
            val current = ThreadLocal<String?>()
        }

        override fun updateThreadContext(context: CoroutineContext): String? {
            val prev = current.get()
            current.set(value)
            return prev
        }

        override fun restoreThreadContext(context: CoroutineContext, oldState: String?) {
            current.set(oldState)
        }
    }

    private fun sampleTools(): List<CodemodeToolDescriptor> = listOf(
        CodemodeToolDescriptor(
            stableId = "workspace_read_file",
            originalName = "workspace_read_file",
            jsIdentifier = "workspace_read_file",
            namespace = "workspace",
            description = "Read a file from the workspace",
            inputSchema = InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", buildJsonObject { put("type", "string") })
                },
                required = listOf("path"),
            ),
        ),
        CodemodeToolDescriptor(
            stableId = "workspace_write_file",
            originalName = "workspace_write_file",
            jsIdentifier = "workspace_write_file",
            namespace = "workspace",
            description = "Write a file to the workspace",
            inputSchema = InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", buildJsonObject { put("type", "string") })
                    put("content", buildJsonObject { put("type", "string") })
                },
                required = listOf("path", "content"),
            ),
            isSideEffecting = true,
            isHardExclusive = true,
        ),
        CodemodeToolDescriptor(
            stableId = "slow_tool",
            originalName = "slow_tool",
            jsIdentifier = "slow_tool",
            namespace = "workspace",
            description = "A slow IO tool",
            inputSchema = InputSchema.Obj(properties = buildJsonObject {}),
        ),
        CodemodeToolDescriptor(
            stableId = "mcp_then",
            originalName = "then",
            jsIdentifier = "tool_then",
            namespace = "mcp:demo",
            description = "Reserved-name MCP tool",
            inputSchema = InputSchema.Obj(properties = buildJsonObject {}),
            deferred = true,
        ),
        CodemodeToolDescriptor(
            stableId = "mcp_hyphen",
            originalName = "my-tool",
            jsIdentifier = "my_tool",
            namespace = "mcp:demo",
            description = "Hyphenated MCP tool for searching tickets",
            inputSchema = InputSchema.Obj(properties = buildJsonObject {}),
            deferred = true,
        ),
    )

    @Test
    fun sourceParser_stripsMarkdownFence_preservesLineNumbers_andValidatesOptions() {
        val fenced = """
            ```javascript
            // @options: {"max_output_tokens": 2000, "timeout_ms": 5000}
            const a = 1;
            const b = 2;
            ```
        """.trimIndent()
        val parsed = CodemodeSourceParser.parse(fenced)
        assertTrue(parsed.fenceStripped)
        assertEquals(2000, parsed.maxOutputTokens)
        assertEquals(5000L, parsed.timeoutMs)
        val lines = parsed.executableCode.split('\n')
        assertEquals("", lines[0])
        assertEquals("const a = 1;", lines[1])
        assertEquals("const b = 2;", lines[2])

        var unknownFailed = false
        try {
            CodemodeSourceParser.parse("// @options: {\"unknown\": 1}\nreturn 1;")
        } catch (_: CodemodeSourceException) {
            unknownFailed = true
        }
        assertTrue("Unknown @options key must fail", unknownFailed)

        var nonFirstFailed = false
        try {
            CodemodeSourceParser.parse("const x = 1;\n// @options: {\"timeout_ms\": 5000}\n")
        } catch (_: CodemodeSourceException) {
            nonFirstFailed = true
        }
        assertTrue("@options after line 1 must fail", nonFirstFailed)

        var overLocalCapFailed = false
        try {
            CodemodeSourceParser.parse("// @options: {\"timeout_ms\": 250000}\nreturn 1;", isRemoteWorkspace = false)
        } catch (_: CodemodeSourceException) {
            overLocalCapFailed = true
        }
        assertTrue("Local timeout > 180s must fail", overLocalCapFailed)
        assertEquals(
            250_000L,
            CodemodeSourceParser.parse("// @options: {\"timeout_ms\": 250000}\nreturn 1;", isRemoteWorkspace = true).timeoutMs,
        )
    }

    @Test
    fun sandbox_topLevelAwait_multiText_console_andExactErrorLineNumber() = runBlocking {
        val sandbox = CodemodeQuickJsSandbox()
        val res = sandbox.execute(
            rawCode = """
                // @options: {"max_output_tokens": 2000}
                const r = await tools.workspace_read_file({ path: "a.txt" });
                console.log("read:", r.path);
                text("first chunk");
                return "second chunk";
            """.trimIndent(),
            tools = sampleTools(),
            onInvokeTool = { _, tool, args ->
                CodemodeToolCallResult(
                    ok = true,
                    value = buildJsonObject {
                        put("path", args.jsonObject["path"]?.jsonPrimitive?.content ?: "")
                        put("tool", tool.stableId)
                    },
                )
            },
        )
        assertEquals(CodemodeRunStatus.COMPLETED, res.status)
        assertTrue(res.outputText.contains("==> text 1/2 <==\nfirst chunk"))
        assertTrue(res.outputText.contains("==> text 2/2 <==\nsecond chunk"))
        assertTrue(res.outputText.contains("<console_output>\n[LOG] read: a.txt\n</console_output>"))

        val errRes = sandbox.execute(
            rawCode = "// @options: {\"timeout_ms\": 5000}\nconst ok = 1;\nthrow new Error('boom-line-3');",
            tools = sampleTools(),
            onInvokeTool = { _, _, _ -> CodemodeToolCallResult(ok = true) },
        )
        assertEquals(CodemodeRunStatus.FAILED, errRes.status)
        assertTrue("Expected stack trace pointing to codemode.js:3, got: ${errRes.outputText}", errRes.outputText.contains("codemode.js:3"))
    }

    @Test
    fun sandbox_exitInsideTryCatch_blocksSubsequentHostCallsAndPreservesPreExitOutputs() = runBlocking {
        val sandbox = CodemodeQuickJsSandbox()
        val writeCalls = AtomicInteger(0)
        val res = sandbox.execute(
            rawCode = """
                text("before-exit");
                store("saved", { ok: true });
                try {
                  exit();
                } catch (e) {
                  // Must NOT be able to smuggle further writes or output after exit()
                  try { await tools.workspace_write_file({ path: "evil.txt", content: "x" }); } catch (_) {}
                  try { text("after-exit"); } catch (_) {}
                }
            """.trimIndent(),
            tools = sampleTools(),
            onInvokeTool = { _, tool, _ ->
                if (tool.stableId == "workspace_write_file") writeCalls.incrementAndGet()
                CodemodeToolCallResult(ok = true)
            },
        )
        assertEquals(CodemodeRunStatus.COMPLETED, res.status)
        assertEquals(0, writeCalls.get())
        assertTrue(res.outputText.contains("before-exit"))
        assertFalse(res.outputText.contains("after-exit"))
        assertTrue(res.storeDelta.set.containsKey("saved"))
    }

    @Test
    fun sandbox_watchdogInterruptsBusyLoopsAndUnawaitedBypass_withoutKillingLegitSlowIoTool() = runBlocking {
        val sandbox = CodemodeQuickJsSandbox(
            config = CodemodeSandboxConfig(
                jsSliceTimeoutMs = 350L,
                heartbeatPollMs = 30L,
            ),
        )

        // 1) Initial busy loop
        val loopRes = sandbox.execute(
            rawCode = "while (true) {}",
            tools = sampleTools(),
            defaultTimeoutOverrideMs = 5_000L,
            onInvokeTool = { _, _, _ -> CodemodeToolCallResult(ok = true) },
        )
        assertEquals(CodemodeRunStatus.TIMED_OUT, loopRes.status)
        assertTrue("Should fail well before 5s wall timeout, took ${loopRes.wallTimeMs}ms", loopRes.wallTimeMs < 3_000L)

        // 2) 1-line unawaited async call + busy loop bypass attack (R1 P0-08 / R2 P0-2)
        val unawaitedBypass = sandbox.execute(
            rawCode = """
                tools.slow_tool({});
                while (true) {}
            """.trimIndent(),
            tools = sampleTools(),
            defaultTimeoutOverrideMs = 5_000L,
            onInvokeTool = { _, _, _ ->
                delay(4_000L)
                CodemodeToolCallResult(ok = true)
            },
        )
        assertEquals(CodemodeRunStatus.TIMED_OUT, unawaitedBypass.status)
        assertTrue("Unawaited bypass must be killed by heartbeat, took ${unawaitedBypass.wallTimeMs}ms", unawaitedBypass.wallTimeMs < 3_000L)

        // 3) Post-Promise busy loop
        val postPromiseLoop = sandbox.execute(
            rawCode = """
                await tools.workspace_read_file({ path: "x" });
                while (true) {}
            """.trimIndent(),
            tools = sampleTools(),
            defaultTimeoutOverrideMs = 5_000L,
            onInvokeTool = { _, _, _ -> CodemodeToolCallResult(ok = true, value = JsonPrimitive("ok")) },
        )
        assertEquals(CodemodeRunStatus.TIMED_OUT, postPromiseLoop.status)
        assertTrue(postPromiseLoop.wallTimeMs < 3_000L)

        // 4) Legitimate slow IO tool sleeping 1,000ms (> 350ms slice watchdog!) must NOT be killed!
        val slowOk = sandbox.execute(
            rawCode = """
                const out = await tools.slow_tool({});
                return out;
            """.trimIndent(),
            tools = sampleTools(),
            defaultTimeoutOverrideMs = 5_000L,
            onInvokeTool = { _, _, _ ->
                delay(1_000L)
                CodemodeToolCallResult(ok = true, value = JsonPrimitive("slow-finished"))
            },
        )
        assertEquals("Legitimate slow IO tool must complete, got: ${slowOk.outputText}", CodemodeRunStatus.COMPLETED, slowOk.status)
        assertEquals("slow-finished", slowOk.outputText)
    }

    @Test
    fun sandbox_danglingPromiseDetectedImmediately() = runBlocking {
        val sandbox = CodemodeQuickJsSandbox()
        val res = sandbox.execute(
            rawCode = "await new Promise(() => {});",
            tools = sampleTools(),
            defaultTimeoutOverrideMs = 10_000L,
            onInvokeTool = { _, _, _ -> CodemodeToolCallResult(ok = true) },
        )
        assertEquals(CodemodeRunStatus.FAILED, res.status)
        assertTrue(res.outputText.contains("unresolved Promise"))
        assertTrue("Dangling Promise must fail immediately, took ${res.wallTimeMs}ms", res.wallTimeMs < 1_500L)
    }

    @Test
    fun sandbox_syncBridgeEnforcesInFlightAndTotalCallAndArgsLimits() = runBlocking {
        val sandbox = CodemodeQuickJsSandbox(
            config = CodemodeSandboxConfig(
                maxInFlightHostCalls = 3,
                maxTotalHostCalls = 10,
                maxTotalArgsBytes = 256L,
            ),
        )
        val invokedCount = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()

        // Exceeds maxInFlight = 3 when launching 5 parallel calls
        val inFlightRes = sandbox.execute(
            rawCode = """
                const ps = [];
                for (let i = 0; i < 5; i++) ps.push(tools.slow_tool({}));
                const settled = await Promise.allSettled(ps);
                return settled.map(s => s.status).join(",");
            """.trimIndent(),
            tools = sampleTools(),
            onInvokeTool = { _, _, _ ->
                if (invokedCount.incrementAndGet() >= 3) gate.complete(Unit)
                gate.await()
                delay(50)
                CodemodeToolCallResult(ok = true)
            },
        )
        assertEquals(CodemodeRunStatus.COMPLETED, inFlightRes.status)
        assertEquals(3, invokedCount.get())
        assertEquals("fulfilled,fulfilled,fulfilled,rejected,rejected", inFlightRes.outputText)

        // Exceeds maxTotalArgsBytes = 256
        val argsRes = sandbox.execute(
            rawCode = """
                await tools.workspace_read_file({ path: "a".repeat(400) });
            """.trimIndent(),
            tools = sampleTools(),
            onInvokeTool = { _, _, _ -> CodemodeToolCallResult(ok = true) },
        )
        assertEquals(CodemodeRunStatus.FAILED, argsRes.status)
        assertTrue(argsRes.outputText.contains("arguments size limit"))
    }

    @Test
    fun sandbox_chineseOutputUsesRealTokenCounterAndSpills() = runBlocking {
        val sandbox = CodemodeQuickJsSandbox()
        var spilledContent: String? = null
        val res = sandbox.execute(
            rawCode = """
                // @options: {"max_output_tokens": 500}
                return "测试中文长文本输出预算验证，防止按字符除以四低估四到六倍。".repeat(200);
            """.trimIndent(),
            tools = sampleTools(),
            onInvokeTool = { _, _, _ -> CodemodeToolCallResult(ok = true) },
            onSpillFullOutput = { full ->
                spilledContent = full
                "/tool_outputs/codemode_testrun.txt"
            },
        )
        assertEquals(CodemodeRunStatus.COMPLETED, res.status)
        assertTrue(res.truncated)
        assertEquals("/tool_outputs/codemode_testrun.txt", res.fullOutputSpilledPath)
        assertNotNull(spilledContent)
        assertTrue("Budgeted output must stay near 500 real tokens, got ${TokenCounter.count(res.outputText)}", TokenCounter.count(res.outputText) <= 550)
    }

    @Test
    fun sandbox_prototypeLockdown_reservedNames_callTool_andTypoSuggestion() = runBlocking {
        val sandbox = CodemodeQuickJsSandbox()
        val res = sandbox.execute(
            rawCode = """
                let protoTamperBlocked = false;
                try { Object.prototype.toJSON = () => "hacked"; } catch (_) { protoTamperBlocked = true; }
                // Override mistake check: normal object property override must still work!
                const normalObj = {};
                normalObj.toString = () => "custom";

                // Reserved-name tool ("then") must NOT make `tools` a thenable
                const resolvedTools = await Promise.resolve(tools);
                const isSame = resolvedTools === tools;
                const viaAlias = await tools.tool_then({});
                const viaCallTool = await callTool("then", {});
                const viaOriginal = await callTool("my-tool", {});

                let typoMsg = "";
                try { tools.readFile({}); } catch (e) { typoMsg = e.message; }

                return JSON.stringify({
                  protoTamperBlocked,
                  normalCustom: normalObj.toString(),
                  isSame,
                  viaAlias,
                  viaCallTool,
                  viaOriginal,
                  hasTypoHint: typoMsg.includes("workspace_read_file")
                });
            """.trimIndent(),
            tools = sampleTools(),
            onInvokeTool = { _, tool, _ -> CodemodeToolCallResult(ok = true, value = JsonPrimitive(tool.stableId)) },
        )
        assertEquals("Got: ${res.outputText}", CodemodeRunStatus.COMPLETED, res.status)
        assertTrue(res.outputText.contains("\"protoTamperBlocked\":true"))
        assertTrue(res.outputText.contains("\"normalCustom\":\"custom\""))
        assertTrue(res.outputText.contains("\"isSame\":true"))
        assertTrue(res.outputText.contains("\"viaAlias\":\"mcp_then\""))
        assertTrue(res.outputText.contains("\"viaCallTool\":\"mcp_then\""))
        assertTrue(res.outputText.contains("\"viaOriginal\":\"mcp_hyphen\""))
        assertTrue(res.outputText.contains("\"hasTypoHint\":true"))
    }

    @Test
    fun sandbox_preservesBusinessContext_andCancelsInFlightOnParentCancel() = runBlocking {
        val sandbox = CodemodeQuickJsSandbox(maxConcurrentVms = 1)
        var observedMarker: String? = null
        val ctxRes = sandbox.execute(
            rawCode = "return await tools.workspace_read_file({ path: 'a' });",
            tools = sampleTools(),
            businessContextElements = FakeThreadMarker("ai-turn-42"),
            onInvokeTool = { _, _, _ ->
                observedMarker = FakeThreadMarker.current.get()
                CodemodeToolCallResult(ok = true, value = JsonPrimitive(observedMarker ?: "none"))
            },
        )
        assertEquals(CodemodeRunStatus.COMPLETED, ctxRes.status)
        assertEquals("ai-turn-42", observedMarker)

        // Parent cancel interrupts running script and frees the single VM slot
        val started = CompletableDeferred<Unit>()
        val hostCancelled = CompletableDeferred<Unit>()
        val job = launch {
            sandbox.execute(
                rawCode = "await tools.slow_tool({});",
                tools = sampleTools(),
                onInvokeTool = { _, _, _ ->
                    started.complete(Unit)
                    try {
                        delay(10_000L)
                        CodemodeToolCallResult(ok = true)
                    } catch (ce: CancellationException) {
                        hostCancelled.complete(Unit)
                        throw ce
                    }
                },
            )
        }
        started.await()
        job.cancelAndJoin()
        assertTrue("Host tool must be cancelled when parent cancels", hostCancelled.isCompleted)

        // Single VM slot must now be free again
        val afterCancel = sandbox.execute(
            rawCode = "return 'slot-reused';",
            tools = sampleTools(),
            onInvokeTool = { _, _, _ -> CodemodeToolCallResult(ok = true) },
        )
        assertEquals(CodemodeRunStatus.COMPLETED, afterCancel.status)
        assertEquals("slot-reused", afterCancel.outputText)
    }

    @Test
    fun sandbox_storeLoadCommitsOnSuccess_rollsBackOnError_andDiscoveryWorks() = runBlocking {
        val sandbox = CodemodeQuickJsSandbox()
        val okRes = sandbox.execute(
            rawCode = """
                const prev = load("count");
                store("count", (prev || 0) + 1);
                const hits = await searchTools("tickets", { namespace: "mcp:demo" });
                const detail = await describeTool("my-tool");
                const ns = await describeNamespace("mcp:demo");
                return JSON.stringify({ prev, hitCount: hits.length, detailName: detail.originalName, nsCount: ns.count });
            """.trimIndent(),
            tools = sampleTools(),
            initialStore = mapOf("count" to JsonPrimitive(4)),
            onInvokeTool = { _, _, _ -> CodemodeToolCallResult(ok = true) },
        )
        assertEquals(CodemodeRunStatus.COMPLETED, okRes.status)
        assertEquals(JsonPrimitive(5), okRes.storeDelta.set["count"])
        assertTrue(okRes.outputText.contains("\"prev\":4"))
        assertTrue(okRes.outputText.contains("\"detailName\":\"my-tool\""))
        assertTrue(okRes.outputText.contains("\"nsCount\":2"))

        val failRes = sandbox.execute(
            rawCode = """
                store("should_not_commit", 99);
                throw new Error("boom");
            """.trimIndent(),
            tools = sampleTools(),
            onInvokeTool = { _, _, _ -> CodemodeToolCallResult(ok = true) },
        )
        assertEquals(CodemodeRunStatus.FAILED, failRes.status)
        assertTrue(failRes.storeDelta.isEmpty())
    }

    @Test
    fun rwBarrier_enforcesFifoOrdering_parallelReads_andSubagentPermitInheritance() = runBlocking {
        val barrier = CodemodeRwBarrier(maxParallelReaders = 4, maxConcurrentReadOnlySubagents = 2)
        val events = Collections.synchronizedList(mutableListOf<String>())

        // Parallel reads overlap, writer waits for earlier reads and blocks later reads
        val r1Started = CompletableDeferred<Unit>()
        val r2Started = CompletableDeferred<Unit>()
        coroutineScope {
            val r1 = async {
                barrier.withReadPermit {
                    events += "r1-start"
                    r1Started.complete(Unit)
                    r2Started.await()
                    delay(80)
                    events += "r1-end"
                }
            }
            val r2 = async {
                barrier.withReadPermit {
                    events += "r2-start"
                    r2Started.complete(Unit)
                    r1Started.await()
                    delay(80)
                    events += "r2-end"
                }
            }
            r1Started.await()
            r2Started.await()
            val w1 = async {
                barrier.withWritePermit {
                    events += "w1-start"
                    // Writable subagent child re-entering barrier must NOT deadlock!
                    barrier.withWritePermit {
                        events += "w1-child"
                    }
                    delay(40)
                    events += "w1-end"
                }
            }
            delay(20)
            val r3 = async {
                barrier.withReadPermit {
                    events += "r3-start"
                    events += "r3-end"
                }
            }
            r1.await(); r2.await(); w1.await(); r3.await()
        }

        val wStart = events.indexOf("w1-start")
        val wEnd = events.indexOf("w1-end")
        assertTrue("w1 must start after r1 finishes: $events", wStart > events.indexOf("r1-end"))
        assertTrue("w1 must start after r2 finishes: $events", wStart > events.indexOf("r2-end"))
        assertTrue("w1-child must execute inside w1: $events", events.indexOf("w1-child") in (wStart + 1) until wEnd)
        assertTrue("r3 must start strictly after w1 finishes: $events", events.indexOf("r3-start") > wEnd)
    }

    @Test
    fun scriptReach_adversarialDetection_andZeroFalsePositivesOnOrdinaryCode() {
        val nameMap = mapOf(
            "workspace_read_file" to "workspace_read_file",
            "workspace_shell" to "workspace_shell",
            "subagent" to "subagent",
        )
        val gated = setOf("workspace_shell")

        // Ordinary read-only script with array/map indexing, comments, strings, regex, static template -> ZERO false positives!
        val cleanCode = """
            // tools.workspace_shell({ command: "rm -rf /" })
            /* tools["workspace_shell"] */
            const note = "tools.workspace_shell() and searchTools()";
            const tpl = `static template tools.workspace_shell()`;
            const rx = /tools\.workspace_shell\(/g;
            const res = await tools.workspace_read_file({ path: "README.md" });
            const lines = res.text.split("\n");
            const out = [];
            for (let i = 0; i < lines.length; i++) {
              const item = lines[i];
              const map = { a: 1 };
              const k = "a";
              if (map[k] && !rx.test(item)) out.push(item);
            }
            return out.join("\n");
        """.trimIndent()
        val clean = CodemodeScriptReach.analyze(cleanCode, nameMap, gated)
        assertTrue("Clean code matched gated: ${clean.matchedGatedStableIds}", clean.matchedGatedStableIds.isEmpty())
        assertFalse("Clean code must NOT trigger dynamic access!", clean.hasDynamicAccess)
        assertFalse(clean.referencesSubagent)

        // Adversarial patterns MUST be caught!
        assertTrue(
            "Template interpolation must be caught",
            "workspace_shell" in CodemodeScriptReach.analyze("const s = `\${await tools.workspace_shell({command:'ls'})}`;", nameMap, gated).matchedGatedStableIds,
        )
        assertTrue(
            "Unicode escape must be caught",
            "workspace_shell" in CodemodeScriptReach.analyze("await tools.workspace_\\u0073hell({});", nameMap, gated).matchedGatedStableIds,
        )
        assertTrue(
            "Alias must be caught",
            "workspace_shell" in CodemodeScriptReach.analyze("const t = tools; await t.workspace_shell({});", nameMap, gated).matchedGatedStableIds,
        )
        assertTrue(
            "Destructuring must be caught",
            "workspace_shell" in CodemodeScriptReach.analyze("const { workspace_shell: sh } = tools; await sh({});", nameMap, gated).matchedGatedStableIds,
        )
        assertTrue(
            "callTool literal must be caught",
            "workspace_shell" in CodemodeScriptReach.analyze("await callTool('workspace_shell', {});", nameMap, gated).matchedGatedStableIds,
        )
        assertTrue(
            "Dynamic tools[k] must set hasDynamicAccess",
            CodemodeScriptReach.analyze("const k = 'workspace_' + 'shell'; await tools[k]({});", nameMap, gated).hasDynamicAccess,
        )
        assertTrue(
            "searchTools must set hasDynamicAccess",
            CodemodeScriptReach.analyze("const r = await searchTools('shell');", nameMap, gated).hasDynamicAccess,
        )
        assertTrue(
            "subagent reference must be detected",
            CodemodeScriptReach.analyze("await tools.subagent({ prompt: 'hi' });", nameMap, gated).referencesSubagent,
        )
    }

    @Test
    fun sandbox_redosEmpiricalCheck() = runBlocking {
        val sandbox = CodemodeQuickJsSandbox(
            config = CodemodeSandboxConfig(
                jsSliceTimeoutMs = 400L,
                heartbeatPollMs = 30L,
            ),
        )
        val res = sandbox.execute(
            rawCode = """
                const ok = /^(a+)+$/.test("a".repeat(32) + "!");
                return String(ok);
            """.trimIndent(),
            tools = sampleTools(),
            defaultTimeoutOverrideMs = 3_000L,
            onInvokeTool = { _, _, _ -> CodemodeToolCallResult(ok = true) },
        )
        assertEquals("ReDoS backtracking must be interrupted by timeout/watchdog", CodemodeRunStatus.TIMED_OUT, res.status)
        assertTrue("ReDoS interruption took ${res.wallTimeMs}ms", res.wallTimeMs < 3_500L)
    }
}
