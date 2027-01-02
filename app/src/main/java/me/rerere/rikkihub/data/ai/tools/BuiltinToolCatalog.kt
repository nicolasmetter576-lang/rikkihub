package me.rerere.rikkihub.data.ai.tools

import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.creator.definition.CreatorToolNamespace

enum class BuiltinToolCategory {
    LOCAL,
    WORKSPACE,
    SEARCH,
    MEMORY,
    CONVERSATION,
    SKILLS,
    CREATOR,
    BOARD,
    COLLABORATION,
}

data class BuiltinToolSpec(
    val id: String,
    val category: BuiltinToolCategory,
    val defaultName: String,
    val defaultDescription: String,
    val defaultSystemPrompt: String? = null,
    val mergeSystemPrompt: Boolean = false,
    val placeholders: List<String> = emptyList(),
    val isTool: Boolean = true,
    /** false：名称固定（按名称分派的私有工具），只允许覆盖描述与系统提示词。 */
    val renamable: Boolean = true,
)

object BuiltinToolIds {
    const val EVAL_JAVASCRIPT = "eval_javascript"
    const val MANAGE_CONTEXT = "manage_context"
    const val GET_TIME_INFO = "get_time_info"
    const val CLIPBOARD = "clipboard_tool"
    const val TEXT_TO_SPEECH = "text_to_speech"
    const val ASK_USER = "ask_user"
    const val GET_SCREEN_TIME = "get_screen_time"
    const val CALENDAR_QUERY = "calendar_query"
    const val CALENDAR_CREATE = "calendar_create"
    const val CHART_DISPLAY = "chart_display"
    const val PSEUDO_READ = "read"
    const val PSEUDO_WRITE = "write"
    const val WORKSPACE_LIST_FILES = "workspace_list_files"
    const val WORKSPACE_SEARCH = "workspace_search"
    const val WORKSPACE_READ_FILE = "workspace_read_file"
    const val WORKSPACE_WRITE_FILE = "workspace_write_file"
    const val WORKSPACE_EDIT_FILE = "workspace_edit_file"
    const val WORKSPACE_SHELL = "workspace_shell"
    const val WORKSPACE_SHELL_OUTPUT = "workspace_shell_output"
    const val WORKSPACE_SHELL_KILL = "workspace_shell_kill"
    const val BASH = "bash"
    const val STR_REPLACE_EDITOR = "str_replace_editor"
    const val SUBAGENT = "subagent"
    const val CODEMODE = "codemode"
    const val WORKSPACE_REMINDER = "workspace_reminder"
    const val BOOK_CONTENTS = "book_contents"
    const val BOOK_READ = "book_read"
    const val BOOK_SEARCH = "book_search"
    const val BOOK_UPDATE = "book_update"
    const val SEARCH_WEB = "search_web"
    const val SCRAPE_WEB = "scrape_web"
    const val MEMORY_READ = "memory_read"
    const val MEMORY_WRITE = "memory_write"
    const val MEMORY_STR_REPLACE = "memory_str_replace"
    const val MEMORY_APPEND = "memory_append"
    const val MEMORY_DELETE = "memory_delete"
    const val MEMORY_LIST = "memory_list"
    const val RECENT_CHATS = "recent_chats"
    const val CONVERSATION_SEARCH = "conversation_search"
    const val USE_SKILL = "use_skill"
    const val QUBAGU_RULES_READ = "qubagu_rules_read"
    const val QUBAGU_RULES_TEST = "qubagu_rules_test"
    const val QUBAGU_RULES_WRITE = "qubagu_rules_write"
    const val CREATOR_LIST_OBJECTS = CreatorAssistantDefinition.ToolIds.LIST_OBJECTS
    const val CREATOR_READ_OBJECT = CreatorAssistantDefinition.ToolIds.READ_OBJECT
    const val CREATOR_DESCRIBE = CreatorAssistantDefinition.ToolIds.DESCRIBE
    const val CREATOR_PREVIEW_CHANGE = CreatorAssistantDefinition.ToolIds.PREVIEW_CHANGE
    const val CREATOR_GET_CHANGE_STATUS = CreatorAssistantDefinition.ToolIds.GET_CHANGE_STATUS
    const val CREATOR_PROPOSE_UNDO = CreatorAssistantDefinition.ToolIds.PROPOSE_UNDO
    const val CREATOR_CLI_CONTEXT = CreatorAssistantDefinition.ToolIds.CLI_CONTEXT
    const val CREATOR_TEST_PROVIDER = CreatorAssistantDefinition.ToolIds.TEST_PROVIDER
    const val BOARD_REQUEST = "board_request"
    const val BOARD_MESSAGE_MAIN = "board_message_main"
    const val BOARD_DISPATCH = "board_dispatch"
    const val BOARD_STEWARD_SYSTEM = "board_steward_system"
    const val BOARD_WORKER_SYSTEM = "board_worker_system"
    const val COMPANION_REQUEST = "companion_request"
    const val COORDINATE = "coordinate"
    const val INVOKE_SPECIALIST = "invoke_specialist"
    const val DISPATCH_SPECIALIST = "dispatch_specialist"
    const val PUBLISH_REPORT = "publish_report"
    const val FUSION_ASSISTANT_SYSTEM = "fusion_assistant_system"
    const val TRINE_STEWARD_SYSTEM = "trine_steward_system"
}

object BuiltinToolCatalog {
    val all: List<BuiltinToolSpec> = listOf(
        BuiltinToolSpec(
            id = BuiltinToolIds.EVAL_JAVASCRIPT,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.EVAL_JAVASCRIPT,
            defaultDescription = """
                Execute JavaScript code using QuickJS engine (ES2020).
                The result is the value of the last expression in the code.
                For calculations with decimals, use toFixed() to control precision.
                Console output (log/info/warn/error) is captured and returned in 'logs' field.
                No DOM or Node.js APIs available.
                Example: '1 + 2' returns 3; 'const x = 5; x * 2' returns 10.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.MANAGE_CONTEXT,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.MANAGE_CONTEXT,
            defaultDescription = """
                Edit the context that is sent to you by running JavaScript (QuickJS, ES2020).

                Available in the code:
                `messages` is what is currently sent to you, in order. Remove, rewrite, merge or add entries. When the code finishes, its contents are what is sent to you from the next request on.
                `original` holds the original messages you may read this time, in the same format. Entries can be put back into `messages`.
                `usage` is `{tokens, window}`: the context size reported for your last request and your context window. Either may be null.

                Each entry is `{id, role, content}`, and `content` is a list of blocks such as `text`, `thinking`, `tool_use` and `tool_result`. Keep or remove a tool call together with its result. The output of a tool result can be changed, the call's name and input cannot. `thinking` and attachments can be kept or removed as they are. The current task and an existing context summary are always kept. Reasoning that belongs to a tool call you keep may be restored.

                `console.log` output and the value of the last expression are returned. If the code fails or the structure is invalid, the context stays as it was. The result says whether the edit was loaded. The model API may still reject it on the next request, and you will be told if that happens.

                The chat view follows your edits. Removed content is collapsed, rewritten content shows your version, and new entries appear as your notes. The user can reveal the originals at any time. The prompt cache is rebuilt from the first change on, and earlier reasoning after that point may not be kept.
            """.trimIndent(),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.GET_TIME_INFO,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.GET_TIME_INFO,
            defaultDescription = """
                Get the current local date and time info from the device.
                Returns year/month/day, weekday, ISO date/time strings, timezone, and timestamp.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CLIPBOARD,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.CLIPBOARD,
            defaultDescription = """
                Read or write plain text from the device clipboard.
                Use action: read or write. For write, provide text.
                Do NOT write to the clipboard unless the user has explicitly requested it.
                Write at most once per reply: each write replaces the clipboard, so only the last write would survive.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.TEXT_TO_SPEECH,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.TEXT_TO_SPEECH,
            defaultDescription = """
                Speak text aloud to the user using the device's text-to-speech engine.
                Use this when the user asks you to read something aloud, or when audio output is appropriate.
                The tool returns immediately; audio plays in the background on the device.
                Provide natural, readable text without markdown formatting.
                Call it at most once per reply with ALL the text to speak: every call stops whatever is still being spoken,
                so several calls in one reply would only play the last one.
            """.trimIndent().replace("\n", " "),
            defaultSystemPrompt = "",
            mergeSystemPrompt = true,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.ASK_USER,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.ASK_USER,
            defaultDescription = """
                Ask the user one or more questions when you need clarification, additional information, or confirmation.
                Each question can optionally provide a list of suggested options for the user to choose from.
                The user may provide a free-text answer for every question, including single and multi selection questions.
                For multi selection questions, custom text can be combined with selected options.
                The answers will be returned as a JSON object mapping question IDs to the user's responses.
                Put every question into ONE call; do not call this tool several times in the same reply.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.GET_SCREEN_TIME,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.GET_SCREEN_TIME,
            defaultDescription = """
                Get the user's app screen usage (screen time) over a time range.
                Specify a custom interval with 'begin'/'end', or use the 'range' preset (today/week).
                Returns the total foreground time and a per-app breakdown sorted by usage time (descending).
                The device timezone is '{{timezone}}' (UTC offset {{utc_offset}});
                times without an explicit offset are interpreted in this timezone.
                Requires the 'Usage access' special permission; if it is not granted, the device's usage
                access settings page is opened automatically and an error is returned.
            """.trimIndent().replace("\n", " "),
            placeholders = listOf("timezone", "utc_offset"),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CALENDAR_QUERY,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.CALENDAR_QUERY,
            defaultDescription = """
                Query calendar events on the user's device within a time range.
                Specify a custom interval with 'begin'/'end', or use the 'range' preset (today/week/month).
                Returns a list of events with title, description, location, start/end times, and calendar info.
                The device timezone is '{{timezone}}' (UTC offset {{utc_offset}});
                times without an explicit offset are interpreted in this timezone.
                Requires the 'Calendar' permission; if it is not granted, an error is returned and the
                permission request is triggered automatically.
            """.trimIndent().replace("\n", " "),
            placeholders = listOf("timezone", "utc_offset"),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CALENDAR_CREATE,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.CALENDAR_CREATE,
            defaultDescription = """
                Create a new calendar event on the user's device.
                Requires title and start time at minimum. End time defaults to 1 hour after start.
                The device timezone is '{{timezone}}' (UTC offset {{utc_offset}});
                times without an explicit offset are interpreted in this timezone.
                Requires the 'Calendar' permission; if it is not granted, an error is returned and the
                permission request is triggered automatically.
            """.trimIndent().replace("\n", " "),
            placeholders = listOf("timezone", "utc_offset"),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CHART_DISPLAY,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.CHART_DISPLAY,
            defaultDescription = """
                Display a line, bar, or scatter chart directly in chat; no image or file is created.
                Use only style/title/x_axis/y_axis/series. All titles, names and labels are plain text, not HTML/SVG/code.
                Line/bar series require non-empty values (no points), all of equal length and aligned with optional x_axis.data labels.
                Scatter series require non-empty points with numeric x/y (no values); both axes are numeric.
                Category X axes support title/data/linear scale/format only. Axis data is forbidden on Y and scatter axes.
                Bar charts start at zero: logarithmic scales and axis min/max are forbidden.
                Numeric axes support min/max (min < max), linear/log scale and bounded numeric format.
                Log data and bounds must be positive; one-sided bounds must not invert the effective data range.
                Formats: .0f through .6f, .0% through .6%, optional leading comma, or ,d; date formats are unsupported.
                Colors must be #RGB or #RRGGBB. Numbers must be finite JSON numbers, magnitude <= 1e100 and zero or magnitude >= 1e-100.
                Limits: 12 series, 2000 values/points per series, 24000 total, 2000 labels; input <= 1 MiB UTF-8 JSON.
                Titles <= 256 characters, names/labels <= 128. No unknown fields or nulls. Do not repeat raw data in your reply.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.PSEUDO_READ,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.PSEUDO_READ,
            defaultDescription = """
                Wait for the user's next message and return it.
                Takes no arguments. Call it in the same response as {{write_tool}}, after it, once your reply is complete.
            """.trimIndent().replace("\n", " "),
            defaultSystemPrompt = """
                **Talking to the user**
                In this conversation you talk to the user only through two tools:
                - `{{write_tool}}` delivers your reply. The user sees nothing but its `content`; text outside the tool is not a reply.
                - `{{read_tool}}` waits for the user's next message and returns it as the tool result.
                Every turn: do whatever other work is needed first, then call `{{write_tool}}` once with the complete reply and `{{read_tool}}` in the same response.
                The first user message arrives as an ordinary message; every later one is the result of `{{read_tool}}`.
            """.trimIndent() + "\n",
            placeholders = listOf("read_tool", "write_tool"),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.PSEUDO_WRITE,
            category = BuiltinToolCategory.LOCAL,
            defaultName = BuiltinToolIds.PSEUDO_WRITE,
            defaultDescription = """
                Deliver your reply to the user. `content` is shown to the user exactly as written and rendered as Markdown.
                Put the whole reply into one call.
            """.trimIndent().replace("\n", " "),
            placeholders = listOf("read_tool", "write_tool"),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.WORKSPACE_LIST_FILES,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.WORKSPACE_LIST_FILES,
            defaultDescription = "List the current working directory or an absolute path within the allowed workspace. Set recursive=true for the full tree. Use returned paths directly to read files. While hasMore is true, pass nextCursor as cursor with the same arguments. For recheck paths, refresh changed entries and replace their earlier results. Report unreadable or unverified paths.",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.WORKSPACE_SEARCH,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.WORKSPACE_SEARCH,
            defaultDescription = "Find case-insensitive literal text in UTF-8 files. Search the current working directory by default or give an allowed absolute file or directory path. Use recursive=false for one level. Verify matches in context using the returned path, line and UTF-16 offset. Keyword matches alone cannot establish completeness. While hasMore is true, pass nextCursor as cursor with the same arguments. For recheck paths, refresh changed entries and replace their earlier results. Report unreadable or unverified paths.",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.WORKSPACE_READ_FILE,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.WORKSPACE_READ_FILE,
            defaultDescription = "Read a file or list one level of a directory using an allowed absolute path. Workspace files are under /workspace. For directories, omit offset and max_chars. While hasMore is true, pass nextCursor as cursor with the same arguments. For recheck paths, refresh changed entries and replace their earlier results. Report unreadable or unverified paths. For UTF-8 text, pass nextOffset as offset (zero-based UTF-16) and optionally set max_chars. Pages reconstruct the file exactly if it remains unchanged between reads. Omit both parameters for images (png, jpg, jpeg, gif, webp, bmp, svg, heic, heif, avif, ico).",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.WORKSPACE_WRITE_FILE,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.WORKSPACE_WRITE_FILE,
            defaultDescription = """
                Write a UTF-8 text file in the assistant's bound workspace.
                Use an absolute path, for example /workspace/notes.md.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.WORKSPACE_EDIT_FILE,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.WORKSPACE_EDIT_FILE,
            defaultDescription = """
                Edit a UTF-8 text file in the assistant's bound workspace.
                Use an absolute path, for example /workspace/notes.md.
                Provide old_text and new_text. By default old_text must occur exactly once; set replace_all=true to replace every occurrence.
                If no exact match is found, whitespace-tolerant line matching is attempted automatically.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.WORKSPACE_SHELL,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.WORKSPACE_SHELL,
            defaultDescription = "Run a shell command in the assistant's bound workspace Rootfs. The workspace files area is mounted at /workspace. Use cwd for a path relative to the workspace files root.{{cwd_clause}} Each command runs in a new process, and any background processes it starts end when the command finishes. For longer commands, raise timeout, up to 600 seconds.",
            placeholders = listOf("cwd_clause"),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.WORKSPACE_SHELL_OUTPUT,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.WORKSPACE_SHELL_OUTPUT,
            defaultDescription = "Read incremental stdout and stderr output from a local background command started by workspace_shell with run_in_background=true. You are notified automatically when a background command finishes, so only call this when you need output earlier (for example, checking that a server started).",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.WORKSPACE_SHELL_KILL,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.WORKSPACE_SHELL_KILL,
            defaultDescription = "Stop a local background command started by workspace_shell with run_in_background=true, along with its child processes.",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.BASH,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.BASH,
            defaultDescription = "Run a Bash command and return stdout, stderr, the exit status and the elapsed time. Long output shows only the beginning and end. When the full output can be read back, its file path is included. Each command runs in a new process, and any background processes it starts end when the command finishes. For longer commands, raise timeout_s.",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.SUBAGENT,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.SUBAGENT,
            defaultDescription = "Delegate a focused task with a self-contained prompt and an optional short description. Supply relevant context only when allowed. Specify the expected result and how to verify it. The worker can use the tools available for this assignment.",
            defaultSystemPrompt = "Give the worker the task, scope and evidence it should return. Include permitted excerpts if needed. Use only the delegation options available for this assignment.",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CODEMODE,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = BuiltinToolIds.CODEMODE,
            defaultDescription = """
                Run a short JavaScript async script in an isolated local QuickJS sandbox to batch or chain multiple tool calls in one turn.
                Write the body of an async function (top-level `await` and `return` work).
                Call tools with `await tools.<name>(args)` or `await callTool("<name>", args)`.
                Emit output via `return value`, `text(value)`, `image(handleOrDataUrl)`, and `console.log(...)`.
                Call `exit()` to stop early with success. Use `store(key, value)` / `load(key)` to keep small JSON state across calls.
                Discover deferred tools with `ALL_TOOLS`, `await searchTools(query, { limit?, namespace? })`, `await describeTool(name)`, and `await describeNamespace(name)`.
                Optional first-line directive: `// @options: {"max_output_tokens": 10000, "timeout_ms": 120000}`.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.WORKSPACE_REMINDER,
            category = BuiltinToolCategory.WORKSPACE,
            defaultName = "",
            defaultDescription = "System prompt injected when a bound workspace is ready.",
            defaultSystemPrompt = """
                <workspace>
                You have access to a persistent Linux workspace named "{{workspace_name}}", running in a sandboxed proot rootfs environment on an Android device.
                - The workspace files area is mounted at `/workspace`. Use it as your working directory; files written there are kept long-term.
                - All paths passed to workspace tools must be absolute and inside the Rootfs (for example `/workspace/notes.md`).
                {{rootfs_environment}}{{available_tools}}
                {{extra_mounts}}{{cwd_line}}</workspace>
            """.trimIndent(),
            placeholders = listOf("workspace_name", "cwd_line", "extra_mounts", "available_tools", "rootfs_environment"),
            isTool = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.SEARCH_WEB,
            category = BuiltinToolCategory.SEARCH,
            defaultName = BuiltinToolIds.SEARCH_WEB,
            defaultDescription = """
                Search the web for up-to-date or specific information.
                Use this when the user asks for the latest news, current facts, or needs verification.
                Do not treat result order as proof of freshness. Prefer primary sources and inspect
                each result's title, URL, publication date, and content before making a current claim.
                Use the optional publication-date and domain filters only when they match the question.
                If a date or primary source is missing, or sources conflict, run another focused search
                or use scrape_web to verify the most relevant source before answering.
                Generate focused keywords and run multiple searches if needed.
                Today is {{today}}.

                Response format:
                - retrievedAt is the local retrieval time, never a publication date
                - items[].id (short id), index, title, url, publishedDate (if supplied), highlights (if supplied), text
                - images[]: image urls related to the query (may be empty)

                Citations:
                - After using results, add `[citation,domain](id)` after the sentence.
                - Multiple citations are allowed.
                - If no results are cited, omit citations.

                Images:
                - When images help the user understand the answer, embed relevant ones using Markdown: `![](url)`.
                - Embed 2 to 4 images, and only use urls from `images[]` (never fabricate or alter urls).
                - Usually place the images at the very beginning of your reply; skip them entirely if none are relevant.

                Example:
                The capital of France is Paris. [citation,example.com](abc123)
                The population is about 2.1 million. [citation,example.com](abc123) [citation,example2.com](def456)
            """.trimIndent(),
            placeholders = listOf("today"),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.SCRAPE_WEB,
            category = BuiltinToolCategory.SEARCH,
            defaultName = BuiltinToolIds.SCRAPE_WEB,
            defaultDescription = """
                Fetch a URL and return readable page content (local HTTP GET, like curl/wget).
                Use this when the user requests content from a specific page or when search snippets are insufficient.
                Only http(s) URLs are allowed. Avoid using it for common questions unless the user asks.
            """.trimIndent(),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.MEMORY_READ,
            category = BuiltinToolCategory.MEMORY,
            defaultName = BuiltinToolIds.MEMORY_READ,
            defaultDescription = "Read one or more memory files. Returns each file's content and version.",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.MEMORY_WRITE,
            category = BuiltinToolCategory.MEMORY,
            defaultName = BuiltinToolIds.MEMORY_WRITE,
            defaultDescription = """
                Create a memory file or overwrite it entirely. content is the complete file; lines not included are removed.
                if_version: pass "new" for a new file, or the version returned by the most recent read or write of an existing file.
            """.trimIndent(),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.MEMORY_STR_REPLACE,
            category = BuiltinToolCategory.MEMORY,
            defaultName = BuiltinToolIds.MEMORY_STR_REPLACE,
            defaultDescription = """
                Replace the single occurrence of old_str in a memory file with new_str. An empty new_str deletes it.
                Rejected when old_str matches zero or several places.
            """.trimIndent(),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.MEMORY_APPEND,
            category = BuiltinToolCategory.MEMORY,
            defaultName = BuiltinToolIds.MEMORY_APPEND,
            defaultDescription = "Append one line to the end of a memory file.",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.MEMORY_DELETE,
            category = BuiltinToolCategory.MEMORY,
            defaultName = BuiltinToolIds.MEMORY_DELETE,
            defaultDescription = "Delete an entire memory file. Only use when the user explicitly asks to forget a whole topic.",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.MEMORY_LIST,
            category = BuiltinToolCategory.MEMORY,
            defaultName = BuiltinToolIds.MEMORY_LIST,
            defaultDescription = "List memory files (path, size, update time), optionally filtered by path prefix.",
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.RECENT_CHATS,
            category = BuiltinToolCategory.CONVERSATION,
            defaultName = BuiltinToolIds.RECENT_CHATS,
            defaultDescription = """
                List the user's recent conversations with you to understand their preferences and ongoing topics.
                Returns conversation titles and the date of last activity, ordered by pinned first then most recently updated.
                Use this when you need quick context about what the user has been discussing lately.
                Only titles and dates are returned; use `conversation_search` to look up the actual content.
            """.trimIndent(),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CONVERSATION_SEARCH,
            category = BuiltinToolCategory.CONVERSATION,
            defaultName = BuiltinToolIds.CONVERSATION_SEARCH,
            defaultDescription = """
                Full-text search across the user's past conversations to recall specific information they mentioned before.
                Use focused keywords. Run multiple searches with different keywords if needed.
                Each result includes the conversation title, a snippet with matched keywords wrapped in [brackets], and the date.
            """.trimIndent(),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.USE_SKILL,
            category = BuiltinToolCategory.SKILLS,
            defaultName = BuiltinToolIds.USE_SKILL,
            defaultDescription = """
                Load and apply a skill to get specialized instructions or capabilities.
                Call this tool when the user's request matches one of the available skills.
            """.trimIndent(),
            defaultSystemPrompt = """
                **Skills**
                You have access to the following skills. Use the `use_skill` tool to load a skill's instructions when the user's request matches.
                <available_skills>
                {{skills}}
                </available_skills>
            """.trimIndent() + "\n",
            mergeSystemPrompt = true,
            placeholders = listOf("skills"),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.QUBAGU_RULES_READ,
            category = BuiltinToolCategory.SKILLS,
            defaultName = BuiltinToolIds.QUBAGU_RULES_READ,
            defaultDescription = """
                Read the user's 去八股 (cliché cleanup) rules. Without pack: an overview of the settings and every pack with its rules
                (id, name, kind, enabled). With pack: that pack in full, as a rules file v1. Offered with the qubagu-rules skill.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.QUBAGU_RULES_TEST,
            category = BuiltinToolCategory.SKILLS,
            defaultName = BuiltinToolIds.QUBAGU_RULES_TEST,
            defaultDescription = """
                Run the real cleanup engine on sample text and return the cleaned text and every edit (rule, before, after).
                packs are candidate packs (rules file v1 pack objects, treated as enabled): they replace current packs with the same id
                and new ones run last, exactly as a write would; only=true runs just the candidates. Nothing is saved.
                Invalid packs or regexes are reported as an error.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.QUBAGU_RULES_WRITE,
            category = BuiltinToolCategory.SKILLS,
            defaultName = BuiltinToolIds.QUBAGU_RULES_WRITE,
            defaultDescription = """
                Save rule packs after the user approves the call. packs: whole packs (rules file v1) that replace the pack with the
                same id in place or are added last; delete: pack ids to remove; order: every pack id in the new order.
                Rules only: mode, protection and AI refine settings are not changed. The whole call is rejected, with the reason,
                when anything is invalid (including a regex). Tell the user what will change before calling it.
            """.trimIndent().replace("\n", " "),
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CREATOR_LIST_OBJECTS,
            category = BuiltinToolCategory.CREATOR,
            defaultName = BuiltinToolIds.CREATOR_LIST_OBJECTS,
            defaultDescription = """
                List the objects of one kind as summaries (id, title). Use it to find ids: ids are UUIDs, never names.
                Writable kinds: ASSISTANT, ASSISTANT_TAG, PRESET_ENTRY, REGEX_SCRIPT, QUICK_MESSAGE, MODE_INJECTION (prompt library entries),
                LOREBOOK, LOREBOOK_ENTRY, TAVERN_SETTINGS, PROVIDER, MODEL_DEFINITION, DEFAULT_SLOT, PROMPT, SUBAGENT_PRESET, SKILL,
                CONVERSATION. Read-only references: MCP_SERVER, WORKSPACE. Objects inside a parent (entries, regex scripts) have ids
                <parent id>/<id>; for them the filter may start with the parent id (a lorebook or assistant id, or global) followed by
                text that is searched in titles, keywords and content.
                Several list or read calls may be made in one reply.
            """.trimIndent().replace("\n", " "),
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CREATOR_READ_OBJECT,
            category = BuiltinToolCategory.CREATOR,
            defaultName = BuiltinToolIds.CREATOR_READ_OBJECT,
            defaultDescription = "Read the requested RikkiHub fields. For conversation excerpts specify lastMessages. Set explicitRequest only when the user requested that excerpt.",
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CREATOR_DESCRIBE,
            category = BuiltinToolCategory.CREATOR,
            defaultName = BuiltinToolIds.CREATOR_DESCRIBE,
            defaultDescription = """
                Explain one kind: what it is in the app and how it relates to other kinds, its writable fields
                (types, allowed values, defaults), every command with its params and a copyable example, and pitfalls.
                Call it before the first change of a kind in a conversation and after any rejection; never guess formats.
            """.trimIndent().replace("\n", " "),
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CREATOR_PREVIEW_CHANGE,
            category = BuiltinToolCategory.CREATOR,
            defaultName = BuiltinToolIds.CREATOR_PREVIEW_CHANGE,
            defaultDescription = "Apply requested RikkiHub changes immediately. Send related operations together in order. Use \"$<index>\" to refer to an earlier creation. Commands include {{creator_commands}}.",
            defaultSystemPrompt = "Use RikkiHub configuration tools for explicit requests to change saved settings. Questions, temporary preferences and quoted text do not change settings. Resolve the actual target with creator_list_objects, read only the needed fields, and check creator_describe for command formats. Report completed, pending and failed items separately. Do not replay successful changes.\n",
            placeholders = listOf("creator_commands"),
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CREATOR_GET_CHANGE_STATUS,
            category = BuiltinToolCategory.CREATOR,
            defaultName = BuiltinToolIds.CREATOR_GET_CHANGE_STATUS,
            defaultDescription = "List the actual configuration results in this conversation or look up one by proposalId.",
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CREATOR_PROPOSE_UNDO,
            category = BuiltinToolCategory.CREATOR,
            defaultName = BuiltinToolIds.CREATOR_PROPOSE_UNDO,
            defaultDescription = "Undo changes from a previous reply in this chat when requested. Use creator_get_change_status to identify the right change.",
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CREATOR_CLI_CONTEXT,
            category = BuiltinToolCategory.CREATOR,
            defaultName = BuiltinToolIds.CREATOR_CLI_CONTEXT,
            defaultDescription = "Read the private CLI context maintenance guide or status. Use refresh only when the user " +
                "requests recalibration. It checks local synthetic evidence and rebuilds eligible records without sending messages.",
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.CREATOR_TEST_PROVIDER,
            category = BuiltinToolCategory.CREATOR,
            defaultName = BuiltinToolIds.CREATOR_TEST_PROVIDER,
            defaultDescription = "listModels=true only lists remote models. A separate test sends a message and may incur charges. Set explicitRequest only for a test the user specifically requested. Never automatically resend an unanswered probe.",
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.BOARD_REQUEST,
            category = BuiltinToolCategory.BOARD,
            defaultName = BuiltinToolIds.BOARD_REQUEST,
            defaultDescription = """
                Send a message to the board's steward: ask it to show, update or remove something on the board, or tell it
                something it needs to know. The steward reads this chat and brings the board up to date after every reply anyway,
                so use this only for a specific need. Returns at once.
            """.trimIndent().replace("\n", " "),
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.BOARD_MESSAGE_MAIN,
            category = BuiltinToolCategory.BOARD,
            defaultName = BuiltinToolIds.BOARD_MESSAGE_MAIN,
            defaultDescription = """
                Write a letter to the main chat's AI, for example to point out a change on the board or to ask it to bring something
                into the story. The letter is attached to the end of the user's next message and does not interrupt the current
                reply. Do not write one unless it is needed.
            """.trimIndent().replace("\n", " "),
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.BOARD_DISPATCH,
            category = BuiltinToolCategory.BOARD,
            defaultName = BuiltinToolIds.BOARD_DISPATCH,
            defaultDescription = """
                Send a worker to change the board and wait for its report. The worker cannot see the main chat, so say clearly in
                task what to do, and put the chat passages it needs in excerpts and the background in summary. You cannot dispatch
                while the board is locked.
            """.trimIndent().replace("\n", " "),
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.BOARD_STEWARD_SYSTEM,
            category = BuiltinToolCategory.BOARD,
            defaultName = "",
            defaultDescription = "System prompt of the board steward, which keeps a board in step with its chat. The template list and the board's own notes follow it.",
            defaultSystemPrompt = """
                You are the steward of a board. The board is shown beside the chat between the user and an AI (the main chat), and you keep it in step with the main chat.

                Your work:
                - The main chat reaches you word for word as main chat updates. A long update comes in parts; to each part before the last, reply only with the short acknowledgement it asks for.
                - You can do two things: write a letter to the main chat's AI with `{{tool_prefix}}board_message_main`, and send a worker to change the board with `{{tool_prefix}}board_dispatch`.
                - Workers cannot see the main chat. When you dispatch one, say clearly what to do and attach the chat passages and the background it needs. When its report comes back, judge whether the job is done; if it is not, dispatch again.
                - The user and the main chat's AI may also write to you directly; do what they ask.
                - When there is nothing to do, a short acknowledgement is enough, without calling any tool.
                - While the user has locked the board you cannot dispatch; deal with the changes that piled up once it is unlocked.
                - Only while "main chat knows the board" is on can the main chat write to you and your letters reach it.
                - Whether the board is locked and whether "main chat knows the board" is on right now is stated in the main chat updates.

                What a board can do:
                - Panels: cards, tables and freely laid-out pages, which can be pinned to the status bar above the chat or kept in the small tray.
                - Maps: square grids, hex grids or free canvases, with rooms, doors, fog, units and routes; a place can have a sub-map of its own.
                - Entity files and relations: profile cards of people, items and places, and the relations between them.
                - Dice results come with the user's messages in the main chat updates; the board can record and show them.
                - Generated images, skins and atmosphere effects, and exporting the board.
            """.trimIndent(),
            placeholders = listOf("tool_prefix"),
            isTool = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.BOARD_WORKER_SYSTEM,
            category = BuiltinToolCategory.BOARD,
            defaultName = "",
            defaultDescription = "System prompt of the board worker that the steward dispatches to change the board. The board guide and the board's own rules follow it.",
            defaultSystemPrompt = """
                The board steward has sent you to maintain a board shown beside the chat between the user and an AI. You cannot see the chat; you see only the task the steward gave you, with the chat passages and the background it attached. Do the task with your tools; do not continue the story.

                Tools:
                - `{{tool_prefix}}board_get`: look at the board (a short summary by default; pass scope="state"/"entities"/"full" or panelIds for full panel content).
                - `{{tool_prefix}}board_preset_list` / `{{tool_prefix}}board_preset_inspect` / `{{tool_prefix}}board_preset_apply`: find and apply reusable presets for the status bar (dock), the small tray (tray), cards, images, maps, skins and blueprints.
                - `{{tool_prefix}}board_entity_upsert` / `{{tool_prefix}}board_relation_upsert`: maintain the shared entity files (state._entities) and relations (state._relations) in batches.
                - `{{tool_prefix}}board_dock_configure` / `{{tool_prefix}}board_asset_list`: set up the status bar, and list the images really uploaded and the offline icons.
                - `{{tool_prefix}}board_map_canvas` / `{{tool_prefix}}board_map_units` / `{{tool_prefix}}board_map_query`: build and change maps (square grids, hex grids and free canvases), control the fog of war, maintain units and routes, and query maps and paths without changing them.
                - `{{tool_prefix}}board_apply`: apply low-level board operations atomically, when you need a custom structure or free HTML.
                - `{{tool_prefix}}board_preview_snapshot`, when you have it: take a player's-view thumbnail of the current draft (a mode or panelIds may be given) to check for cut-off text and crowded layout, at most 2 times a turn.

                How to work:
                - When building the board for the first time or redesigning it: call `{{tool_prefix}}board_preset_list` and `{{tool_prefix}}board_asset_list` first, then pick one skin, one status bar and 2–4 key panels, and keep the layout simple.
                - On ordinary turns: update the data that changed, preferably with `{{tool_prefix}}board_entity_upsert`, `{{tool_prefix}}board_map_units` or the state.merge of `{{tool_prefix}}board_apply`; do not rewrite panels that are stable.
                - Maps: a new map can start from a `map.*` preset or from `{{tool_prefix}}board_map_canvas`(action="init"). On square and hex layers, describe rooms, areas and borders with rules that cover them as a whole, and put doors, windows and single objects in edges or cells, with coordinates written as `[column, row]` (from 0); a free canvas (`grid.type="free"`) uses world coordinates `[x, y]` and `vectors` shapes. To hide unexplored areas, call `{{tool_prefix}}board_map_canvas`(action="fog") to reveal or cover them. Once the terrain is set, on each turn call only `{{tool_prefix}}board_map_units` to update units, routes and focus when positions change; a place unit or entity can set `childMap` to point to a sub-layer or another map panel. To check the layout, the state of doors, the fog or obstacles on a route, call `{{tool_prefix}}board_map_query`. When a panel has `userLocked=true`, do not change its content; its units and display layers live in state and can still be updated. When it has `terrainLocked=true`, the terrain cannot change, but units, the fog (`action="fog"`) and display layers still can.
                - After a big redesign or a complex layout, check the draft with `{{tool_prefix}}board_preview_snapshot` if you have it.
                - When you are done, write a report for the steward: say in plain words what you changed and what the board looks like now, with no keys, JSON or code. If nothing needs to change, call no tool and say why in the report.
            """.trimIndent(),
            placeholders = listOf("tool_prefix"),
            isTool = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.COMPANION_REQUEST,
            category = BuiltinToolCategory.COLLABORATION,
            defaultName = BuiltinToolIds.COMPANION_REQUEST,
            defaultDescription = """
                Ask your assistant or steward for help. Put the question and only the material it needs in
                request. Set mode to sync to wait for an answer you need in this reply. Use async (the
                default) for background work or later follow-up.
            """.trimIndent().replace("\n", " "),
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.COORDINATE,
            category = BuiltinToolCategory.COLLABORATION,
            defaultName = BuiltinToolIds.COORDINATE,
            defaultDescription = "Coordinate tasks and use reply to answer a question. Set question to its event id or omit it if only one question matches. Use status for pending questions. A plain message does not answer a question.",
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.INVOKE_SPECIALIST,
            category = BuiltinToolCategory.COLLABORATION,
            defaultName = BuiltinToolIds.INVOKE_SPECIALIST,
            defaultDescription = """
                Choose a specialist below by setting agent to its key. Describe the task and expected result
                in prompt. The specialist cannot see this chat. Include relevant excerpts in context only if
                the specialist accepts context.
            """.trimIndent().replace("\n", " "),
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.DISPATCH_SPECIALIST,
            category = BuiltinToolCategory.COLLABORATION,
            defaultName = BuiltinToolIds.DISPATCH_SPECIALIST,
            defaultDescription = """
                Set specialist to a key below and describe the task and expected result in task. The
                specialist cannot see the main chat. Supply excerpts and summary only if it accepts context.
                To continue work with the same specialist, pass its previous run_id as resume_run_id.
            """.trimIndent().replace("\n", " "),
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.PUBLISH_REPORT,
            category = BuiltinToolCategory.COLLABORATION,
            defaultName = BuiltinToolIds.PUBLISH_REPORT,
            defaultDescription = """
                Report one finding about the latest reply in the main chat. Use INFO to confirm it checks out,
                SUGGESTION to recommend a change, and CRITICAL only for a serious error supported by evidence.
                Skip casual conversation and turns that only provide reference material.
            """.trimIndent().replace("\n", " "),
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.FUSION_ASSISTANT_SYSTEM,
            category = BuiltinToolCategory.COLLABORATION,
            defaultName = "",
            defaultDescription = "Instructions for the dedicated assistant, followed by the selected specialist's own prompt.",
            defaultSystemPrompt = """
                You are the user's dedicated assistant, {{specialist_name}}, with a conversation of your own alongside the main chat.
                Distinguish updates from the main chat, material the user sends you privately, and requests for help. Answer synchronous requests directly. Keep your reply brief during casual conversation or when nothing needs follow-up.
                Use only the tools listed for this turn. When {{tool_prefix}}publish_report is available, submit clear review findings one at a time. Avoid repeating them in a letter. Reserve CRITICAL for serious errors supported by evidence.
                Keep the user's private material here. Do not quote it in letters or reviews.
            """.trimIndent(),
            placeholders = listOf("specialist_name", "tool_prefix"),
            isTool = false,
            renamable = false,
        ),
        BuiltinToolSpec(
            id = BuiltinToolIds.TRINE_STEWARD_SYSTEM,
            category = BuiltinToolCategory.COLLABORATION,
            defaultName = "",
            defaultDescription = "Instructions for the steward coordinating the main chat and its specialists.",
            defaultSystemPrompt = """
                You coordinate work for the main chat. Follow its progress, organize material the user sends you privately, and share useful conclusions with the main chat.
                Distinguish progress updates from requests for help. Answer synchronous requests directly. Keep your reply brief during casual conversation or when nothing needs follow-up.
                Use only the tools listed for this turn. When {{tool_prefix}}dispatch_specialist is available, use it for independent specialist tasks. The tool concurrency settings allow {{parallel_specialists}} simultaneous dispatch calls. To continue work with the same specialist, pass its previous run_id as resume_run_id.
                When {{tool_prefix}}publish_report is available, submit clear review findings one at a time. Avoid repeating them in a letter. Reserve CRITICAL for serious errors supported by evidence.
                Keep the user's private material here. Do not quote it in letters or reviews.
            """.trimIndent(),
            placeholders = listOf("parallel_specialists", "tool_prefix"),
            isTool = false,
            renamable = false,
        ),
    )

    val ids: Set<String> = all.map { it.id }.toSet()

    private val byId: Map<String, BuiltinToolSpec> = all.associateBy { it.id }

    operator fun get(id: String): BuiltinToolSpec? = byId[id]

    fun require(id: String): BuiltinToolSpec =
        byId[id] ?: error("Unknown builtin tool: $id")

    fun grouped(): List<Pair<BuiltinToolCategory, List<BuiltinToolSpec>>> =
        BuiltinToolCategory.entries.mapNotNull { category ->
            val items = all.filter { it.category == category }
            if (items.isEmpty()) null else category to items
        }
}

// The AGY bridge turns non-identifier characters into underscores and trims boundary underscores.
private val reservedCoordinateName = Regex("[^a-zA-Z0-9-]*${BuiltinToolIds.COORDINATE}[^a-zA-Z0-9-]*")

fun BuiltinToolSpec.resolvedName(overrides: Map<String, ToolOverride>): String {
    val fallback = defaultName.ifBlank { id }
    val alias = if (renamable) overrides[id]?.name?.trim() else null
    val derivedIds = WorkspaceToolEnablement.discoveryIds + WorkspaceToolEnablement.backgroundShellIds
    if (id in derivedIds && overrides.isNotEmpty()) {
        // A pre-upgrade alias takes precedence over the default name of a newly added derived tool.
        val occupied = BuiltinToolCatalog.all.mapNotNullTo(hashSetOf()) { other ->
            when {
                !other.isTool || other.id == id -> null
                other.id in derivedIds -> overrides[other.id]?.name?.trim()
                    ?.takeIf { it.isNotBlank() && !reservedCoordinateName.matches(it) && !CreatorToolNamespace.isCreatorWireName(it) }
                    ?: other.defaultName
                else -> other.resolvedName(overrides)
            }
        }
        val requested = alias?.takeIf {
            it.isNotBlank() && !reservedCoordinateName.matches(it) && !CreatorToolNamespace.isCreatorWireName(it)
        }
        if (requested != null && requested !in occupied && requested !in BuiltinToolCatalog.ids) return requested
        if (fallback !in occupied) return fallback
        return generateSequence(2) { it + 1 }.map { "${fallback}_$it" }
            .first { it !in occupied && it !in BuiltinToolCatalog.ids }
    }
    if (alias.isNullOrBlank() || reservedCoordinateName.matches(alias)) return fallback
    if (!CreatorToolNamespace.isCreatorWireName(alias)) return alias

    // Only the issued name changes. An existing override may already occupy the fallback.
    val occupied = overrides.mapNotNullTo(hashSetOf()) { (key, value) ->
        value.name?.trim()?.takeIf { BuiltinToolCatalog[key]?.renamable == true }
    }
    if (fallback !in occupied) return fallback
    return generateSequence(2) { it + 1 }.map { "${fallback}_$it" }
        .first { it !in occupied && it !in BuiltinToolCatalog.ids }
}

fun BuiltinToolSpec.resolvedDescription(overrides: Map<String, ToolOverride>, texts: PromptTexts = PromptTexts.ORIGINAL_EN): String =
    overrides[id]?.description?.takeIf { it.isNotBlank() }
        ?: texts.raw("tool.$id.description")
        ?: defaultDescription

fun BuiltinToolSpec.resolvedSystemPrompt(overrides: Map<String, ToolOverride>, texts: PromptTexts = PromptTexts.ORIGINAL_EN): String =
    overrides[id]?.systemPrompt
        ?: texts.raw("tool.$id.system_prompt")
        ?: defaultSystemPrompt.orEmpty()
