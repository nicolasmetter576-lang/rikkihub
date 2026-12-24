/**
 * 再造（工作区文本编辑器）：SSE 客户端、选区接口、配置读写与替换校验。
 * 选区规整与扩展、多轮消息、提示词、输出解析都在服务端（与 App 共用 Kotlin 代码）；服务端不存会话，
 * 每次请求都带上会话开始时的全文与选区、从原文到底稿的各轮和本轮。
 * @see web-settings/src/main/java/me/rerere/rikkihub/web/routes/ZaizaoRoutes.kt
 */

import api from "~/services/api";
import { panelSession } from "~/hooks/use-panel-draft";
import { queueSetting } from "@overlay/hooks/use-settings-draft";
import { streamWritingTask, type LongTask, type StreamTranslateOptions } from "@overlay/lib/translator";

export type ZaizaoType = "MODIFY" | "INCREMENT" | "REWRITE";
export const ZAIZAO_TYPES: readonly ZaizaoType[] = ["MODIFY", "INCREMENT", "REWRITE"];
/** 与 ZaizaoConfig.MAX_REQUIREMENT_CHARS 一致。 */
export const ZAIZAO_MAX_REQUIREMENT_CHARS = 20_000;
export const ZAIZAO_REASONING_LEVELS = ["off", "auto", "low", "medium", "high", "xhigh", "max"] as const;
export type ZaizaoReasoningLevel = (typeof ZAIZAO_REASONING_LEVELS)[number];

/** 从原文到底稿那条线上已完成的一轮：要求和模型的完整回复。 */
export interface ZaizaoTurn {
  type: ZaizaoType;
  requirement: string;
  output: string;
}

export interface ZaizaoRequest extends LongTask {
  fileName: string;
  source: string;
  start: number;
  end: number;
  includeAfter?: boolean;
  history?: ZaizaoTurn[];
  type: ZaizaoType;
  requirement: string;
  /** 这一轮已经给过的稿（换一版）。 */
  avoid?: string[];
  /** false = 不记进最近用过的要求（换一版、重试）。 */
  record?: boolean;
}

export interface ZaizaoRange {
  start: number;
  end: number;
  original: string;
  format: "MARKDOWN" | "PLAIN";
}

export type ZaizaoEvent =
  | ({ type: "prepared" } & ZaizaoRange)
  | { type: "update"; reasoning: string; plan: string; result: string }
  | { type: "done"; reasoning: string; plan: string; result: string; output: string }
  | { type: "error"; code: string; message: string };

export interface ZaizaoConfig {
  cliEffort?: string | null;
  modelId: string | null;
  modelMissing: boolean;
  reasoningLevel: ZaizaoReasoningLevel;
  temperature: number | null;
  topP: number | null;
  maxTokens: number | null;
  includeAfter: boolean;
  defaultType: ZaizaoType;
  /** 自定义的三个类型提示词；null = 内置默认。 */
  prompts: Partial<Record<ZaizaoType, string | null>>;
  defaultPrompts: Partial<Record<ZaizaoType, string>>;
  recentRequirements: string[];
  extensions: string[];
  maxRequirementChars: number;
  maxPromptChars: number;
  maxRecent: number;
}

export interface ZaizaoConfigPatch {
  cliEffort?: string | null;
  modelId?: string | null;
  reasoningLevel?: ZaizaoReasoningLevel;
  temperature?: number | null;
  topP?: number | null;
  maxTokens?: number | null;
  includeAfter?: boolean;
  defaultType?: ZaizaoType;
  prompts?: Partial<Record<ZaizaoType, string | null>>;
  recentRequirements?: string[];
}

export function fetchZaizaoConfig(): Promise<ZaizaoConfig> {
  return api.get<ZaizaoConfig>("zaizao/config");
}

export function updateZaizaoConfig(patch: ZaizaoConfigPatch): Promise<ZaizaoConfig> {
  return api.put<ZaizaoConfig>("zaizao/config", patch);
}

export function forgetZaizaoRequirement(requirement: string) {
  return queueSetting("zaizao", async () => {
    const session = panelSession();
    // The endpoint replaces the whole list. Read after earlier removals settle.
    const current = await api.get<ZaizaoConfig>("zaizao/config", { cache: "no-store" });
    if (panelSession() !== session) throw new DOMException("Session changed", "AbortError");
    if (!current.recentRequirements.includes(requirement)) return current;
    const recentRequirements = current.recentRequirements.filter(item => item !== requirement);
    return api.put<ZaizaoConfig>("zaizao/config", { recentRequirements }, { retry: 0 });
  });
}

/** 第一轮之前：规整选区，[expand] 时扩到整句 / 整段（服务端规则）。选区为空时抛错。 */
export function fetchZaizaoRange(body: {
  modelId?: string | null;
  fileName: string;
  source: string;
  start: number;
  end: number;
  expand?: "SENTENCE" | "PARAGRAPH";
}): Promise<ZaizaoRange> {
  return api.post<ZaizaoRange>("zaizao/range", body);
}

/** 记下一条要求（与 ZaizaoConfig.remember 一致）：去两端空白，挪到最前，最多 [max] 条。 */
export function zaizaoRemember(recent: readonly string[], requirement: string, max = 10): string[] {
  const text = requirement.trim();
  if (!text) return [...recent];
  return [text, ...recent.filter(item => item !== text)].slice(0, max);
}

/** 替换前校验：文档在 [start, end) 处仍是原文才替换；返回 CodeMirror change，原文已变返回 null。 */
export function zaizaoChange(
  doc: string,
  range: { start: number; end: number; original: string },
  text: string,
): { from: number; to: number; insert: string } | null {
  if (range.end > doc.length || doc.slice(range.start, range.end) !== range.original) return null;
  return { from: range.start, to: range.end, insert: text };
}

const str = (value: unknown): string => (typeof value === "string" ? value : "");

/** 解析一个 SSE 事件的 data；未知事件 / 非法 JSON 返回 undefined。 */
export function parseZaizaoEvent(event: string, data: string): ZaizaoEvent | undefined {
  try {
    const parsed = JSON.parse(data) as Record<string, unknown>;
    switch (event) {
      case "prepared":
        if (typeof parsed.start !== "number" || typeof parsed.end !== "number") return undefined;
        return {
          type: "prepared",
          start: parsed.start,
          end: parsed.end,
          original: str(parsed.original),
          format: parsed.format === "PLAIN" ? "PLAIN" : "MARKDOWN",
        };
      case "update":
        return { type: "update", reasoning: str(parsed.reasoning), plan: str(parsed.plan), result: str(parsed.result) };
      case "done":
        return typeof parsed.result === "string" && parsed.result
          ? { type: "done", reasoning: str(parsed.reasoning), plan: str(parsed.plan), result: parsed.result, output: str(parsed.output) }
          : undefined;
      case "error":
        return { type: "error", code: str(parsed.code) || "MODEL_ERROR", message: str(parsed.message) };
      default:
        return undefined;
    }
  } catch {
    return undefined;
  }
}

export type StreamZaizaoOptions = StreamTranslateOptions;

export function streamZaizao(
  request: ZaizaoRequest,
  onEvent: (event: ZaizaoEvent) => void,
  options: StreamZaizaoOptions = {},
): Promise<void> {
  return streamWritingTask<ZaizaoEvent>("/api/zaizao", request, parseZaizaoEvent, onEvent, options);
}
