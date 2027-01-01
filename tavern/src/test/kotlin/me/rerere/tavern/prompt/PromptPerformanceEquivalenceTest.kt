package me.rerere.tavern.prompt

import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.token.TokenCounter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptPerformanceEquivalenceTest {

    private fun marker(id: String) =
        PromptEntry(identifier = id, name = id, systemPrompt = true, marker = true, enabled = true)

    @Test
    fun injectionPromptsMatchesReferenceAcrossDepthsOrdersRolesFiltersAndLiterals() {
        val filterCalls = ArrayList<String>()
        val host = object : PromptHost {
            override fun substitute(text: String): String = text.replace("{{char}}", "Seraphina")
            override fun countTokens(text: String): Int = TokenCounter.count(text)
        }

        // Layout indices:
        // 0: main
        // 1: chatHistory
        // 2: depth 0, order 200, SYSTEM
        // 3: depth 0, order 100, SYSTEM, literalContent = true (tracked!)
        // 4: depth 0, order 50, USER
        // 5: depth 0, order 50, ASSISTANT
        // 6: depth 2, order 100, SYSTEM whitespace-only ("   ") to test jsTrim() join with ext prompt
        // 7: depth 10000 (MAX_INJECTION_DEPTH boundary), order 100, SYSTEM
        // 8: depth -1 (out of range -> ignored)
        // 9: depth 10001 (out of range -> ignored)
        // 10: depth null (ignored)
        val layout = PromptLayout(
            listOf(
                PromptEntry(identifier = "main", role = PromptRole.SYSTEM, content = "MAIN", systemPrompt = true),
                marker("chatHistory"),
                PromptEntry(
                    identifier = "d0_high",
                    role = PromptRole.SYSTEM,
                    content = "D0_HIGH",
                    systemPrompt = false,
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = 0,
                    injectionOrder = 200,
                ),
                PromptEntry(
                    identifier = "d0_lit",
                    role = PromptRole.SYSTEM,
                    content = "LIT_{{char}}",
                    systemPrompt = false,
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = 0,
                    injectionOrder = 100,
                    literalContent = true,
                ),
                PromptEntry(
                    identifier = "d0_user",
                    role = PromptRole.USER,
                    content = "D0_USER",
                    systemPrompt = false,
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = 0,
                    injectionOrder = 50,
                ),
                PromptEntry(
                    identifier = "d0_asst",
                    role = PromptRole.ASSISTANT,
                    content = "D0_ASST",
                    systemPrompt = false,
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = 0,
                    injectionOrder = 50,
                ),
                PromptEntry(
                    identifier = "d2_ws",
                    role = PromptRole.SYSTEM,
                    content = "   ",
                    systemPrompt = false,
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = 2,
                    injectionOrder = 100,
                ),
                PromptEntry(
                    identifier = "d_max",
                    role = PromptRole.SYSTEM,
                    content = "AT_MAX_DEPTH",
                    systemPrompt = false,
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = 10000,
                    injectionOrder = 100,
                ),
                PromptEntry(
                    identifier = "d_neg",
                    role = PromptRole.SYSTEM,
                    content = "NEG_IGNORED",
                    systemPrompt = false,
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = -1,
                    injectionOrder = 100,
                ),
                PromptEntry(
                    identifier = "d_over",
                    role = PromptRole.SYSTEM,
                    content = "OVER_IGNORED",
                    systemPrompt = false,
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = 10001,
                    injectionOrder = 100,
                ),
                PromptEntry(
                    identifier = "d_null",
                    role = PromptRole.SYSTEM,
                    content = "NULL_IGNORED",
                    systemPrompt = false,
                    injectionPosition = InjectionPosition.ABSOLUTE,
                    injectionDepth = null,
                    injectionOrder = 100,
                ),
            ),
        )

        val extraExts = linkedMapOf(
            "z_ext" to ExtensionPromptInput(
                value = "  Z_{{char}}  ",
                position = ExtensionPromptType.IN_CHAT,
                depth = 0,
                role = PromptRole.SYSTEM,
                filter = { filterCalls.add("z_ext"); true },
            ),
            "a_ext" to ExtensionPromptInput(
                value = "A_EXT",
                position = ExtensionPromptType.IN_CHAT,
                depth = 0,
                role = PromptRole.SYSTEM,
                filter = { filterCalls.add("a_ext"); true },
            ),
            "b_blocked" to ExtensionPromptInput(
                value = "BLOCKED",
                position = ExtensionPromptType.IN_CHAT,
                depth = 0,
                role = PromptRole.SYSTEM,
                filter = { filterCalls.add("b_blocked"); false },
            ),
            "c_all_roles" to ExtensionPromptInput(
                value = "ALL_ROLES_D1",
                position = ExtensionPromptType.IN_CHAT,
                depth = 1,
                role = null,
            ),
            "d_d2_ext" to ExtensionPromptInput(
                value = "D2_EXT",
                position = ExtensionPromptType.IN_CHAT,
                depth = 2,
                role = PromptRole.SYSTEM,
            ),
            "e_empty" to ExtensionPromptInput(
                value = "",
                position = ExtensionPromptType.IN_CHAT,
                depth = 0,
                role = PromptRole.SYSTEM,
                filter = { filterCalls.add("e_empty"); true },
            ),
            "f_wrong_pos" to ExtensionPromptInput(
                value = "BEFORE_NOT_CHAT",
                position = ExtensionPromptType.NONE,
                depth = 0,
                role = PromptRole.SYSTEM,
                filter = { filterCalls.add("f_wrong_pos"); true },
            ),
            "g_out_of_range" to ExtensionPromptInput(
                value = "TOO_DEEP",
                position = ExtensionPromptType.IN_CHAT,
                depth = 10001,
                role = PromptRole.SYSTEM,
                filter = { filterCalls.add("g_out_of_range"); true },
            ),
        )

        val history = listOf(
            HistoryItem(PromptRole.USER, "User", "H0"),
            HistoryItem(PromptRole.ASSISTANT, "Seraphina", "H1"),
            HistoryItem(PromptRole.USER, "User", "H2"),
        )

        val input = AssemblyInput(
            layout = layout,
            options = AssemblyOptions(newChatPrompt = "", squashSystemMessages = false),
            history = history,
            extraExtensionPrompts = extraExts,
        )

        val result = PromptAssembler.assemble(input, host, trackedEntries = setOf(3))
        val summary = result.items.map { item ->
            when (item) {
                is AssembledItem.History -> "H${item.originalIndex}"
                is AssembledItem.Generated -> "${item.role}:${item.content}"
            }
        }

        // Order check:
        // newest-first insertion:
        //   depth 0: [SYS:D0_HIGH, SYS:LIT_{{char}}\nA_EXT\nZ_Seraphina, USER:D0_USER, ASST:D0_ASST] inserted at idx 0
        //   depth 1: [SYS:ALL_ROLES_D1, USER:ALL_ROLES_D1, ASST:ALL_ROLES_D1] inserted at idx 1+4=5 (after H2)
        //   depth 2: [SYS:\nD2_EXT] inserted at idx 2+7=9 (after H1)
        //   depth 10000: [SYS:AT_MAX_DEPTH] appended at tail (oldest end)
        // Final oldest-first reverses the list!
        assertEquals(
            listOf(
                "SYSTEM:MAIN",
                "SYSTEM:AT_MAX_DEPTH",
                "H0",
                "SYSTEM:\nD2_EXT",
                "H1",
                "ASSISTANT:ALL_ROLES_D1",
                "USER:ALL_ROLES_D1",
                "SYSTEM:ALL_ROLES_D1",
                "H2",
                "ASSISTANT:D0_ASST",
                "USER:D0_USER",
                "SYSTEM:LIT_{{char}}\nA_EXT\nZ_Seraphina",
                "SYSTEM:D0_HIGH",
            ),
            summary,
        )

        // Exact filter invocation order (sorted by key; empty, wrong position, out-of-range never called).
        assertEquals(listOf("a_ext", "b_blocked", "z_ext"), filterCalls)

        // Tracked literal entry range points precisely to "LIT_{{char}}" without macro substitution.
        val litMsg = result.items.filterIsInstance<AssembledItem.Generated>()
            .single { it.content.startsWith("LIT_{{char}}") }
        assertEquals(1, litMsg.entryRanges.size)
        val range = litMsg.entryRanges.single()
        assertEquals(3, range.layoutIndex)
        assertEquals("LIT_{{char}}", litMsg.content.substring(range.start, range.end))
    }

    @Test
    fun wildcardDepthExtensionPromptFallsBackAndPreservesFilterSemantics() {
        val host = object : PromptHost {
            override fun substitute(text: String): String = text
            override fun countTokens(text: String): Int = TokenCounter.count(text)
        }
        var calls = 0
        val input = AssemblyInput(
            layout = PromptLayout(listOf(marker("chatHistory"))),
            options = AssemblyOptions(newChatPrompt = "", squashSystemMessages = false),
            history = listOf(
                HistoryItem(PromptRole.USER, "User", "H0"),
                HistoryItem(PromptRole.ASSISTANT, "Char", "H1"),
            ),
            extraExtensionPrompts = mapOf(
                "wild" to ExtensionPromptInput(
                    value = "WILD",
                    position = ExtensionPromptType.IN_CHAT,
                    depth = null,
                    role = PromptRole.SYSTEM,
                    // Allow only the first two depths (depth 0 and depth 1) to stay small while verifying wildcard path.
                    filter = { calls++ < 2 },
                ),
            ),
        )

        val result = PromptAssembler.assemble(input, host)
        // Must have probed all 10,001 depths (0..MAX_INJECTION_DEPTH) for SYSTEM role.
        assertEquals(10_001, calls)
        val summary = result.items.map { item ->
            when (item) {
                is AssembledItem.History -> "H${item.originalIndex}"
                is AssembledItem.Generated -> "${item.role}:${item.content}"
            }
        }
        assertEquals(listOf("H0", "SYSTEM:WILD", "H1", "SYSTEM:WILD"), summary)
    }

    @Test
    fun populateChatHistorySkipsTokenCountingWhenPresetTokensProvided() {
        val countedTexts = ArrayList<String>()
        val host = object : PromptHost {
            override fun substitute(text: String): String = text
            override fun countTokens(text: String): Int {
                countedTexts.add(text)
                return TokenCounter.count(text)
            }
        }

        val input = AssemblyInput(
            layout = PromptLayout(
                listOf(
                    PromptEntry(identifier = "main", role = PromptRole.SYSTEM, content = "SYS", systemPrompt = true),
                    marker("chatHistory"),
                ),
            ),
            options = AssemblyOptions(
                contextSize = 100,
                responseTokens = 20,
                newChatPrompt = "",
                squashSystemMessages = false,
            ),
            history = listOf(
                HistoryItem(PromptRole.USER, "User", "OLD_MESSAGE_OVER_BUDGET", tokens = 60),
                HistoryItem(PromptRole.ASSISTANT, "Char", "RECENT_PRESET_ONE", tokens = 15),
                HistoryItem(PromptRole.USER, "User", "RECENT_PRESET_TWO", tokens = 15),
            ),
        )

        val result = PromptAssembler.assemble(input, host)
        val historyIndices = result.items.filterIsInstance<AssembledItem.History>().map { it.originalIndex }
        assertEquals(listOf(1, 2), historyIndices)

        // None of the preset-token history contents should have been tokenized by host.countTokens.
        assertFalse(countedTexts.any { it == "OLD_MESSAGE_OVER_BUDGET" })
        assertFalse(countedTexts.any { it == "RECENT_PRESET_ONE" })
        assertFalse(countedTexts.any { it == "RECENT_PRESET_TWO" })
    }

    @Test
    fun squashSystemMessagesMatchesReferencePreservesRangesAndAvoidsQuadraticRetokenization() {
        var countCalls = 0
        val counter: (PromptRole, String, String?) -> Int = { role, content, name ->
            countCalls++
            TokenCounter.count(role.wire) + TokenCounter.count(content) + (name?.let { TokenCounter.count(it) + 1 } ?: 0) + 4
        }

        fun buildFixture(recount: Boolean): Pair<List<PromptMessage>, Int> {
            countCalls = 0
            val cc = ChatCompletion(counter)
            cc.setTokenBudget(100_000, 1_000)

            // Run 1: 40 consecutive squashable system messages with tracked ranges and interspersed empty system msgs.
            for (i in 0 until 40) {
                val text = "sys_part_$i"
                val msg = PromptMessage(PromptRole.SYSTEM, text, "p_$i", tokens = 10)
                if (i % 5 == 0) {
                    msg.entryRanges = listOf(PromptEntryRange(layoutIndex = i, start = 0, end = text.length))
                }
                cc.add(MessageCollection("p_$i").apply { add(msg) })
                if (i == 10) {
                    // Empty system message (even with excluded identifier) must not break the run.
                    cc.add(MessageCollection("newMainChat").apply {
                        add(PromptMessage(PromptRole.SYSTEM, "", "newMainChat", tokens = 0))
                    })
                }
            }

            // Barrier 1: excluded non-empty system message
            cc.add(MessageCollection("newMainChat").apply {
                add(PromptMessage(PromptRole.SYSTEM, "[New Chat]", "newMainChat", tokens = 8))
            })

            // Run 2: 20 consecutive squashable system messages
            for (i in 0 until 20) {
                val text = "second_run_$i"
                val msg = PromptMessage(PromptRole.SYSTEM, text, "q_$i", tokens = 12)
                if (i == 0 || i == 19) {
                    msg.entryRanges = listOf(PromptEntryRange(layoutIndex = 100 + i, start = 0, end = text.length))
                }
                cc.add(MessageCollection("q_$i").apply { add(msg) })
            }

            // Barrier 2: named system message
            cc.add(MessageCollection("example").apply {
                add(PromptMessage(PromptRole.SYSTEM, "EX", "example", tokens = 6, name = "example_user"))
            })

            // Singleton squashable system message (no merge needed -> 0 recount calls)
            cc.add(MessageCollection("solo").apply {
                add(PromptMessage(PromptRole.SYSTEM, "SOLO", "solo", tokens = 7))
            })

            // User message
            cc.add(MessageCollection("u1").apply {
                add(PromptMessage(PromptRole.USER, "hello", "u1", tokens = 5))
            })

            assertEquals(0, countCalls)
            cc.squashSystemMessages(recountTokens = recount)
            return cc.getChat() to countCalls
        }

        val (exactChat, exactCalls) = buildFixture(recount = true)
        val (fastChat, fastCalls) = buildFixture(recount = false)

        // Two merged runs -> recountTokens=true calls counter exactly twice (not 58 times); recountTokens=false calls 0 times.
        assertEquals(2, exactCalls)
        assertEquals(0, fastCalls)

        assertEquals(6, exactChat.size)
        assertEquals(exactChat.map { it.role to it.content }, fastChat.map { it.role to it.content })
        assertEquals(exactChat.map { it.entryRanges }, fastChat.map { it.entryRanges })

        val expectedRun1 = (0 until 40).joinToString("\n") { "sys_part_$it" }
        val expectedRun2 = (0 until 20).joinToString("\n") { "second_run_$it" }
        assertEquals(expectedRun1, exactChat[0].content)
        assertEquals("[New Chat]", exactChat[1].content)
        assertEquals(expectedRun2, exactChat[2].content)
        assertEquals("EX", exactChat[3].content)
        assertEquals("SOLO", exactChat[4].content)
        assertEquals("hello", exactChat[5].content)

        // Every tracked entry range must slice back to its exact original text.
        for (range in exactChat[0].entryRanges) {
            assertEquals("sys_part_${range.layoutIndex}", exactChat[0].content.substring(range.start, range.end))
        }
        assertEquals(8, exactChat[0].entryRanges.size)
        assertEquals(2, exactChat[2].entryRanges.size)
        assertEquals("second_run_0", exactChat[2].content.substring(exactChat[2].entryRanges[0].start, exactChat[2].entryRanges[0].end))
        assertEquals("second_run_19", exactChat[2].content.substring(exactChat[2].entryRanges[1].start, exactChat[2].entryRanges[1].end))

        // Exact token count on recountTokens=true matches direct countMessageTokens call.
        assertEquals(
            TokenCounter.count(PromptRole.SYSTEM.wire) + TokenCounter.count(expectedRun1) + 4,
            exactChat[0].getTokens(),
        )
        // Fast mode preserves accumulated tokens and leaves solo message untouched.
        assertEquals(40 * 10, fastChat[0].getTokens())
        assertEquals(7, fastChat[4].getTokens())
    }

    @Test
    fun assembleWithSquashDoesNotRetokenizeMergedSystemPrompt() {
        val counted = ArrayList<String>()
        val host = object : PromptHost {
            override fun substitute(text: String): String = text
            override fun countTokens(text: String): Int {
                counted.add(text)
                return TokenCounter.count(text)
            }
        }

        val entries = buildList {
            add(PromptEntry(identifier = "main", role = PromptRole.SYSTEM, content = "MAIN_BLOCK", systemPrompt = true))
            for (i in 0 until 25) {
                add(PromptEntry(identifier = "s_$i", role = PromptRole.SYSTEM, content = "BLOCK_$i", systemPrompt = false))
            }
            add(marker("chatHistory"))
        }

        val result = PromptAssembler.assemble(
            AssemblyInput(
                layout = PromptLayout(entries),
                options = AssemblyOptions(newChatPrompt = "", squashSystemMessages = true),
                history = listOf(HistoryItem(PromptRole.USER, "User", "hi", tokens = 5)),
            ),
            host,
        )

        val squashedSystem = result.items.first() as AssembledItem.Generated
        assertTrue(squashedSystem.content.startsWith("MAIN_BLOCK\nBLOCK_0\n"))
        assertTrue(squashedSystem.content.endsWith("\nBLOCK_24"))
        // The squashed mega-string must never be passed to host.countTokens.
        assertFalse(counted.any { it.contains("MAIN_BLOCK\nBLOCK_0") })
    }
}
