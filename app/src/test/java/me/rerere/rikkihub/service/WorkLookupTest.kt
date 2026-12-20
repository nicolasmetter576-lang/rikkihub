package me.rerere.rikkihub.service

import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class WorkLookupTest {
    private val row = WorkspaceEntity("w", "writing", "root", createdAt = 1, updatedAt = 1, subagentAllowContext = true)
    private val version = WorkVersion("v", "doc", 1, "lookup", "sender", "chat", "WORKSPACE_LOOKUP", "hash", 1, 2)
    private fun json(value: String) = JsonInstant.parseToJsonElement(value).jsonObject
    private val listing = json("""{"path":".","entries":[{"path":"卷一/第 1 章\n正文.md","type":"file"}],
        "complete":false,"hasMore":true,"nextCursor":"part-two","unreadable":0}""")
    private fun tool(id: String, workspace: String = "w", approval: Boolean = false) = Tool(
        name = "renamed", description = "", workspaceIdentity = WorkspaceToolIdentity(workspace, id),
        needsApproval = { approval }, execute = { error("Must not run a tool to reuse a result") },
    )

    @Test fun scopedPagesKeepExactNamesAndOnlyAContinuousSequenceCanBeComplete() {
        val source = BuiltinToolIds.WORKSPACE_LIST_FILES
        val first = requireNotNull(WorkLookup.capture(row, "op1", source, "draft", "draft", listing, recursive = true))
        assertEquals("/workspace/draft", first.path)
        val item = first.pages.single().result.getValue("entries").jsonArray.single().jsonObject
        assertEquals("/workspace/draft/卷一/第 1 章\n正文.md", item["path"]?.jsonPrimitive?.content)
        val last = json("""{"path":".","entries":[],"unreadable":0,"hasMore":false,"complete":true}""")
        val page = requireNotNull(WorkLookup.capture(row, "op2", source, "draft", "draft", last, "part-two", recursive = true))
        val full = page.following(first)
        assertEquals(2, full.pages.size)
        assertEquals(JsonPrimitive(true), json(full.material(version))["complete"])
        for (partial in listOf(first, page, page.following(first.copy(recursive = false)), page.following(first.copy(workspace = "other")))) {
            assertEquals(JsonPrimitive(false), json(partial.material(version))["complete"])
        }
        assertNull(WorkLookup.capture(row, "op", source, "draft", "draft", json("""{"path":".","entries":[{"path":"../outside"}]}""")))
        assertNull(WorkLookup.capture(row, "op", source, "draft", "draft", json("""{"path":"/workspace/other","entries":[]}""")))
        assertNull(WorkLookup.capture(row, "op", BuiltinToolIds.WORKSPACE_READ_FILE, null, null,
            json("""{"path":"/workspace/file","text":"unrelated contents"}""")))
    }

    @Test fun incompleteDeliveryNamesTheOriginalReaderAndNeverMarksUnsentPagesComplete() {
        val source = BuiltinToolIds.WORKSPACE_LIST_FILES
        val first = requireNotNull(WorkLookup.capture(row, "one", source, "draft", "draft", listing))
        val tail = json("""{"path":".","entries":[{"path":"later.md","type":"file"}],"complete":true,"unreadable":0}""")
        val joined = requireNotNull(WorkLookup.capture(row, "two", source, "draft", "draft", tail, "part-two")).following(first)
        val (sent, partial) = requireNotNull(joined.project(version, "reader_alias") { text ->
            json(text).getValue("lookup").jsonObject.getValue("pages").jsonArray.size <= 1
        })
        assertTrue(partial)
        assertFalse("later.md" in sent)
        assertTrue("part-two" in sent)
        val message = json(sent)
        assertEquals(JsonPrimitive(false), message["complete"])
        assertEquals(JsonPrimitive("reader_alias"), message["tool"])
        assertEquals(JsonPrimitive(1), message["includedPages"])
        assertEquals(JsonPrimitive(2), message["totalPages"])
        assertEquals(JsonPrimitive("lookup:v"), message.getValue("arguments").jsonObject["cursor"])
        assertNull(joined.project(version, null) { false })
        assertNull(joined.project(version, "reader_alias") { false })
        assertTrue("later.md" in joined.material(version))
    }

    @Test fun searchKeepsPositionsAndNeverConfusesUnverifiedCoverageWithReadingTheSource() {
        val source = BuiltinToolIds.WORKSPACE_SEARCH
        val result = json("""{"path":"/workspace","matches":[{"path":"a.md","line":7,"offset":92,"text":"刀锋"}],
            "hasMore":false,"complete":true,"unreadable":1,"recheck":[{"path":"b.md","reason":"modified"}]}""")
        val observation = requireNotNull(WorkLookup.capture(row, "op", source, null, null, result, query = "刀锋", recursive = true))
        val material = json(observation.material(version))
        assertEquals(JsonPrimitive(false), material["complete"])
        assertEquals(JsonPrimitive("v"), material["version"])
        val page = observation.pages.single().result
        val match = page.getValue("matches").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(7), match["line"])
        assertEquals(JsonPrimitive(92), match["offset"])
        assertEquals(JsonPrimitive("刀锋"), match["text"])
        assertTrue(observation.allowed(listOf(tool(source)), allowContext = false))
        assertFalse(observation.allowed(listOf(tool(source, "other")), allowContext = true))
        assertFalse(observation.allowed(listOf(tool(source, approval = true)), allowContext = true))
        assertFalse(observation.allowed(listOf(tool(source).copy(workspaceIdentity = null)), allowContext = true))
        assertNull(WorkLookup.capture(row.copy(toolApprovals = """{"workspace_read_file":true}"""),
            "op", source, null, null, result, query = "刀锋"))
    }

    @Test fun partialCommandOutputRemainsOpaqueAndRequiresBothAnAuthorizedCommandAndContext() {
        val source = BuiltinToolIds.WORKSPACE_SHELL
        val output = json("""{"exitCode":1,"stdout":"  41   6755 ./第 1 章\n续.md\n","stderr":"partial","truncated":true,"timedOut":false}""")
        val command = """find . -type f | sort -V | xargs -d '\n' wc -lc"""
        val lookup = requireNotNull(WorkLookup.capture(row, "op", source, "active", null, output, command = command))
        val material = json(lookup.material(version))
        assertEquals(JsonPrimitive(false), material["complete"])
        assertEquals(output, material.getValue("lookup").jsonObject.getValue("pages").jsonArray.single().jsonObject["result"])
        assertFalse(lookup.material(version).contains("\"entries\""))
        assertFalse(lookup.allowed(listOf(tool(source)), allowContext = false))
        assertTrue(lookup.allowed(listOf(tool(source)), allowContext = true))
        assertFalse(lookup.allowed(listOf(tool(BuiltinToolIds.WORKSPACE_READ_FILE)), allowContext = true))
        for (unsafe in listOf("cat /etc/profile", "ls && cat private", "find /tool_outputs", "find . -exec cat {} +", "ls | sh")) {
            assertNull(unsafe, WorkLookup.capture(row, "op", source, "active", null, output, command = unsafe))
        }
        assertNull(WorkLookup.capture(row.copy(subagentAllowContext = false), "op", source, null, null, output, command = command))
    }
}
