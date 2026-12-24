import { validate as isUuid } from "uuid";
import type { JournalPage } from "~/components/context-journal";
import type { WorkDetail, WorkTask } from "~/hooks/use-work";
import { parseSubagentRunLog } from "~/lib/subagent-log";
import api from "~/services/api";

type Operation = WorkDetail["operations"][number];
type ToolEntry = JournalPage["records"][number]["entries"][number];
type PublicCall = { name?: string; input?: string; output?: string };
const privateContent = /authorization|api[_-]?key|password|bearer |(?:access|refresh)_token|credential|secret|signature|rk_collaboration_grant|rikkihub\.work\.|internal_task_event|__rk|_rk_op|rikkihub:\/\/|"(?:_meta|metadata|jsonrpc|accepted)"\s*:/i;

export function attemptRecords(all: Operation[], attempt: number) {
  const operations: Operation[] = [];
  const records = new Map<string, { name: "CONTEXT" | "SUBAGENT_LOG"; scope: string }>();
  for (const op of all) {
    if (op.attempt !== attempt) continue;
    const { name, scope } = op;
    if (name === "AGY_DELIVERY") continue;
    if (name !== "CONTEXT" && name !== "SUBAGENT_LOG") operations.push(op);
    else if (op.stage === "PROCESSED" && isUuid(scope)) records.set(`${name}/${scope}`, { name, scope });
  }
  return { operations, records: [...records.values()] };
}

function toolEntry(entry: ToolEntry) {
  if (entry.failed || privateContent.test(entry.title)) return false;
  return entry.kind === "tool_input" || entry.kind === "tool_result" ||
    (entry.kind === "tool" && ["tools/call", "tool_call", "tool_call_update"].includes(entry.source));
}

export async function readWorkContext(task: Pick<WorkTask, "conversationId" | "role">, runId: string, signal: AbortSignal) {
  if (!isUuid(task.conversationId) || !isUuid(runId)) throw new Error("Invalid context reference");
  const page = await api.post<JournalPage>(`conversations/${task.conversationId}/context/records`, { runId },
    { signal, cache: "no-store", retry: 0 });
  const role = task.role === "subagent" ? "expert:00000000-0000-0000-0000-000000000000" : task.role;
  const record = page.records.find(record => record.id === runId && record.role === role);
  if (!record || !page.preferences.enabled || page.preferences.optedOut) return [];
  const entries = new Map<number, ToolEntry>();
  for (const entry of record.entries) {
    if (toolEntry(entry) && Number.isSafeInteger(entry.sequence) && entry.sequence > 0) entries.set(entry.sequence, entry);
  }
  return [...entries.values()];
}

function object(value: unknown): Record<string, unknown> | undefined {
  return value && typeof value === "object" && !Array.isArray(value) ? value as Record<string, unknown> : undefined;
}

function string(value: unknown) {
  return typeof value === "string" ? value : undefined;
}

// Protocol metadata and the host operation stamp are not part of public tool arguments.
function publicText(value: unknown): string | undefined {
  if (value == null) return;
  let text = typeof value === "string" ? value : JSON.stringify(value);
  if (/^\s*[[{]/.test(text) && /_rk_op|_meta|metadata|authorization|headers/i.test(text)) {
    try {
      const parsed = JSON.parse(text, (key, part) => /^(?:_rk_op|_meta|metadata|authorization|headers)$/i.test(key)
        ? undefined : part);
      text = JSON.stringify(parsed);
    } catch {
      return;
    }
  }
  return text.trim() && !privateContent.test(text) ? text : undefined;
}

function contentText(value: unknown) {
  if (!Array.isArray(value)) return;
  return value.flatMap(part => {
    const block = part?.type === "content" ? part.content : part;
    return block?.type === "text" && typeof block.text === "string" ? [publicText(block.text)] : [];
  }).filter(Boolean).join("\n") || undefined;
}

function projectCall(entry: ToolEntry, text: string): PublicCall | null {
  if (entry.kind === "tool_input" || entry.kind === "tool_result") {
    const body = publicText(text);
    if (!body) return null;
    return entry.kind === "tool_input" ? { name: entry.title, input: body } : { name: entry.title, output: body };
  }
  let frame: Record<string, unknown> | undefined;
  try { frame = object(JSON.parse(text)); } catch { return null; }
  if (!frame) return null;
  if (entry.source === "tools/call") {
    const name = string(frame.name);
    if (name) {
      const input = publicText(frame.arguments);
      return input && !privateContent.test(name) ? { name, input } : null;
    }
    const output = contentText(object(frame.result)?.content) ?? publicText(string(object(frame.error)?.message));
    return output ? { output } : null;
  }
  const args = frame.rawInput ?? frame.args;
  const raw = object(frame.rawOutput);
  const name = string(frame.name) ?? string(frame.kind);
  if (name === "call_mcp_tool" || privateContent.test(name ?? "") || object(args)?.ServerName) return null;
  const input = publicText(args);
  const output = contentText(frame.content) ?? contentText(raw?.content) ??
    publicText(string(frame.rawOutput) ?? string(raw?.output) ?? string(raw?.stdout) ?? string(raw?.text) ?? string(raw?.stderr));
  return input || output ? { name, input, output } : null;
}

export async function readWorkEntry(conversationId: string, entry: ToolEntry, signal: AbortSignal) {
  if (!isUuid(conversationId) || !toolEntry(entry) || !Number.isSafeInteger(entry.sequence) || entry.sequence < 1) {
    throw new Error("Invalid context entry");
  }
  const { text } = await api.get<{ text: string }>(`conversations/${conversationId}/context/entries/${entry.sequence}`,
    { signal, cache: "no-store", retry: 0 });
  const bytes = new TextEncoder().encode(text);
  if (bytes.length !== entry.bytes) throw new Error("Context entry incomplete");
  if (globalThis.crypto?.subtle) {
    const digest = await crypto.subtle.digest("SHA-256", bytes);
    const hex = Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, "0")).join("");
    if (hex !== entry.digest) throw new Error("Context entry changed");
  }
  return projectCall(entry, text);
}

export async function readWorkLog(runId: string, signal: AbortSignal) {
  if (!isUuid(runId)) throw new Error("Invalid subagent reference");
  const raw = await api.get<unknown>(`files/path/subagent_runs/${runId}.json`, { signal, cache: "no-store", retry: 0 });
  if (object(raw)?.run_id !== runId) return [];
  const log = parseSubagentRunLog(raw);
  const items: (PublicCall | { text: string })[] = [];
  for (const message of log?.messages ?? []) {
    if (message.role.toLowerCase() !== "assistant") continue;
    for (const part of message.parts) {
      if (part.type === "text" && part.text.trim() && !privateContent.test(part.text)) items.push({ text: part.text });
      if (part.type === "tool" && !privateContent.test(part.toolName)) {
        const output = contentText(part.output);
        const input = publicText(part.input);
        if (input || output) items.push({ name: part.toolName, input, output });
      }
    }
  }
  return items;
}
