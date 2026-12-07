import api from "~/services/api";
import { parsePartialJsonObject } from "~/lib/partial-json";
import type { ToolPart as UIToolPart } from "~/types";

export interface CodemodeNestedCallSummary {
  id?: string;
  name?: string;
  stableId?: string;
  argsPreview?: string;
  status?: string;
  durationMs?: number;
  errorPreview?: string;
  subagentStepCount?: number;
  subagentStatus?: string;
  subagentLogPath?: string;
}

export interface CodemodePendingSnapshot {
  workspaceId?: string;
  filesScope?: string;
  scriptSha256?: string;
  displayedGatedStableIds: string[];
  displayedSubagentGatedStableIds: string[];
  displayedDynamicAccess: boolean;
  displayedCapabilityDigest?: string;
  approvalPolicy?: string;
}

export interface CodemodeMetadata {
  runId?: string;
  codemodeStatus?: string;
  wallTimeMs?: number;
  totalCallCount?: number;
  calls: CodemodeNestedCallSummary[];
  callsTruncated: boolean;
  logPath?: string;
  fullOutputPath?: string;
  overflowOutputPath?: string;
  hasExternalNetwork: boolean;
  hasFileWrites: boolean;
  hasShellCalls: boolean;
  memoryWritePaths: string[];
  referencedGatedTools: string[];
  subagentGatedTools: string[];
  hasDynamicToolAccess: boolean;
  scriptSha256?: string;
  pendingSnapshot?: CodemodePendingSnapshot;
}

export interface CodemodeRunLogCallEntry {
  id: string;
  name: string;
  stableId: string;
  argsPreview?: string;
  status: string;
  durationMs?: number;
  errorPreview?: string;
  diffPreview?: string;
  subagentStepCount?: number;
  subagentStatus?: string;
  subagentLogPath?: string;
}

export interface CodemodeRunLogDocument {
  runId: string;
  status: string;
  wallTimeMs?: number;
  calls: CodemodeRunLogCallEntry[];
  callsTruncated?: boolean;
  overflowOutputText?: string;
}

function asRecord(value: unknown): Record<string, unknown> | null {
  if (!value || typeof value !== "object" || Array.isArray(value)) return null;
  return value as Record<string, unknown>;
}

function asString(value: unknown): string | undefined {
  return typeof value === "string" ? value : undefined;
}

function asNumber(value: unknown): number | undefined {
  return typeof value === "number" && Number.isFinite(value) ? value : undefined;
}

function asBoolean(value: unknown): boolean {
  return value === true;
}

function asStringArray(value: unknown): string[] {
  if (!Array.isArray(value)) return [];
  return value.filter((item): item is string => typeof item === "string" && item.length > 0);
}

export function hasCodemodeMetadataShape(metadata: unknown): boolean {
  const rec = asRecord(metadata);
  if (!rec) return false;
  return (
    "codemode_run_id" in rec ||
    "codemode_status" in rec ||
    "codemode_pending_snapshot" in rec ||
    "codemode_script_sha256" in rec ||
    "codemode_calls" in rec
  );
}

export function isCodemodeToolPart(tool: Pick<UIToolPart, "toolName" | "metadata">): boolean {
  return tool.toolName === "codemode" || hasCodemodeMetadataShape(tool.metadata);
}

export function parseCodemodeMetadata(metadata: unknown): CodemodeMetadata | null {
  const rec = asRecord(metadata);
  if (!rec || !hasCodemodeMetadataShape(rec)) return null;

  const rawCalls = Array.isArray(rec.codemode_calls) ? rec.codemode_calls : [];
  const calls: CodemodeNestedCallSummary[] = [];
  for (const item of rawCalls) {
    const entry = asRecord(item);
    if (!entry) continue;
    calls.push({
      id: asString(entry.id),
      name: asString(entry.name),
      stableId: asString(entry.stableId),
      argsPreview: asString(entry.argsPreview),
      status: asString(entry.status),
      durationMs: asNumber(entry.durationMs),
      errorPreview: asString(entry.errorPreview),
      subagentStepCount: asNumber(entry.subagentStepCount),
      subagentStatus: asString(entry.subagentStatus),
      subagentLogPath: asString(entry.subagentLogPath),
    });
  }

  const rawSnap = asRecord(rec.codemode_pending_snapshot);
  const pendingSnapshot: CodemodePendingSnapshot | undefined = rawSnap
    ? {
        workspaceId: asString(rawSnap.workspaceId),
        filesScope: asString(rawSnap.filesScope),
        scriptSha256: asString(rawSnap.scriptSha256),
        displayedGatedStableIds: asStringArray(rawSnap.displayedGatedStableIds),
        displayedSubagentGatedStableIds: asStringArray(rawSnap.displayedSubagentGatedStableIds),
        displayedDynamicAccess: asBoolean(rawSnap.displayedDynamicAccess),
        displayedCapabilityDigest: asString(rawSnap.displayedCapabilityDigest),
        approvalPolicy: asString(rawSnap.approvalPolicy),
      }
    : undefined;

  return {
    runId: asString(rec.codemode_run_id),
    codemodeStatus: asString(rec.codemode_status),
    wallTimeMs: asNumber(rec.codemode_wall_time_ms),
    totalCallCount: asNumber(rec.codemode_total_calls),
    calls,
    callsTruncated: asBoolean(rec.codemode_calls_truncated),
    logPath: asString(rec.codemode_log_path),
    fullOutputPath: asString(rec.codemode_full_output_path),
    overflowOutputPath: asString(rec.codemode_overflow_output_path),
    hasExternalNetwork: asBoolean(rec.codemode_has_external_network),
    hasFileWrites: asBoolean(rec.codemode_has_file_writes),
    hasShellCalls: asBoolean(rec.codemode_has_shell_calls),
    memoryWritePaths: asStringArray(rec.codemode_memory_write_paths),
    referencedGatedTools: asStringArray(rec.codemode_referenced_gated_tools),
    subagentGatedTools: asStringArray(rec.codemode_subagent_gated_tools),
    hasDynamicToolAccess: asBoolean(rec.codemode_has_dynamic_access),
    scriptSha256: asString(rec.codemode_script_sha256),
    pendingSnapshot,
  };
}

/** Extracts JS `code` from complete or streaming partial JSON arguments (display only). */
export function extractCodemodeCode(input: string, streaming: boolean): string {
  if (!input) return "";
  const parsed = streaming
    ? parsePartialJsonObject(input)
    : (() => {
        try {
          const obj = JSON.parse(input);
          return asRecord(obj) ?? {};
        } catch {
          return parsePartialJsonObject(input);
        }
      })();
  return typeof parsed.code === "string" ? parsed.code : "";
}

/** Splits `<console_output>...</console_output>` from main tool output text for clean display. */
export function splitCodemodeConsoleOutput(outputText: string): {
  mainText: string;
  consoleText: string | null;
} {
  const match = /<console_output>\s*([\s\S]*?)\s*<\/console_output>/i.exec(outputText);
  if (!match) {
    return { mainText: outputText, consoleText: null };
  }
  const consoleText = match[1] ?? "";
  const mainText = (outputText.slice(0, match.index) + outputText.slice(match.index + match[0].length)).trim();
  return { mainText, consoleText };
}

export function fetchCodemodeRunLog(conversationId: string, runId: string) {
  return api.get<CodemodeRunLogDocument>(
    `conversations/${conversationId}/codemode-runs/${encodeURIComponent(runId)}`,
    { retry: 0 },
  );
}

export function fetchCodemodeOverflowOutput(conversationId: string, runId: string) {
  return api.get<{ runId: string; output: string }>(
    `conversations/${conversationId}/codemode-runs/${encodeURIComponent(runId)}?overflow=true`,
    { retry: 0 },
  );
}
