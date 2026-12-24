/**
 * 独立翻译页和工作区选区翻译客户端。
 * 契约见 /tmp/rikkihub-web-six/TRANSLATOR-CONTRACT.md：
 *   POST /api/translator/translate  {text, language, modelId?, editorFormat?}  ->  text/event-stream
 *   事件： text{ "text" }(累计快照) / done{ "text" } / error{ "message" }，注释行为心跳。
 *
 * 认证：同源请求自动携带 Web 会话 cookie；401 时 dispatch rikkihub:web-auth-required（与 api.ts 一致）。
 */

import { createId } from "./id";
import { cliPath } from "~/lib/cli-models";
import api, { ApiError, dispatchWebAuthRequired, webLoginGeneration } from "~/services/api";
import type { ProviderProfile, Settings } from "@overlay/types/settings";

export const TRANSLATOR_MAX_TEXT_BYTES = 32 * 1024;
export const TRANSLATOR_MAX_LANGUAGE_TAG_LENGTH = 64;
export const COMMON_LANGUAGE_TAGS: readonly string[] = [
  "en", "zh-CN", "zh-TW", "ja", "ko", "fr", "de", "es", "ru", "pt", "it", "ar", "th", "vi", "id",
];

// ---------- 请求 / 事件类型（与 TranslatorRoutes.kt 的 DTO 一一对应） ----------

export interface TranslatorTranslateRequest extends LongTask {
  text: string;
  language: string;
  /** 选区翻译不进入共享历史，Markdown 还会检查行内标记。 */
  editorFormat?: "MARKDOWN" | "PLAIN";
  /** 划词翻译时选中的字所在的句子，只用来判断词义。 */
  sentence?: string;
}

export type TranslatorStreamErrorCode = "incomplete_stream" | "unreadable_stream";

const TRANSLATOR_STREAM_ERROR_MESSAGES: Record<TranslatorStreamErrorCode, string> = {
  incomplete_stream: "Stream ended early",
  unreadable_stream: "Response body is not readable",
};

const BACKEND_INCOMPLETE_STREAM_MESSAGE = "Translation stopped before completion";

const MODEL_UNAVAILABLE_PATTERN =
  /^(Default translation model|Model not found|Invalid 'modelId'|Model is not a chat model|The provider of the selected model|The selected model does not support text translation)/i;

export class TranslatorStreamError extends Error {
  readonly code: TranslatorStreamErrorCode;

  constructor(code: TranslatorStreamErrorCode, message = TRANSLATOR_STREAM_ERROR_MESSAGES[code]) {
    super(message);
    this.name = "TranslatorStreamError";
    this.code = code;
  }
}

export type TranslatorStreamEvent =
  | { type: "text"; text: string }
  | { type: "done"; text: string; keepsMarkup?: boolean; inputDelivery?: LongInputDelivery | null }
  | { type: "error"; message: string; code?: TranslatorStreamErrorCode };

export type TranslatorErrorInput = Error | Extract<TranslatorStreamEvent, { type: "error" }>;

export type ClassifiedTranslatorError =
  | { code: TranslatorStreamErrorCode; message: string }
  | { code: "model_unavailable"; message: string }
  | { code: "unknown"; message: string };

function parseTranslatorStreamErrorCode(code: unknown, message: string): TranslatorStreamErrorCode | undefined {
  if (code === "incomplete_stream" || code === "unreadable_stream") return code;
  if (message === BACKEND_INCOMPLETE_STREAM_MESSAGE) return "incomplete_stream";
  return undefined;
}

export function classifyTranslatorError(error: TranslatorErrorInput): ClassifiedTranslatorError {
  if (error instanceof TranslatorStreamError) {
    return { code: error.code, message: error.message };
  }
  if (!(error instanceof Error) && error.code) {
    return { code: error.code, message: error.message };
  }
  if (MODEL_UNAVAILABLE_PATTERN.test(error.message)) {
    return { code: "model_unavailable", message: error.message };
  }
  return { code: "unknown", message: error.message };
}

export interface TranslatorStreamCallbacks {
  onEvent: (event: TranslatorStreamEvent) => void;
  /** 网络层 / HTTP 层错误（非 SSE error 事件）。 */
  onError?: (error: Error) => void;
  onOpen?: () => void;
  /** 流结束（正常 / abort / error 事件后）都会调用，且只调用一次。 */
  onClose?: () => void;
}

// ---------- 纯 helpers（node:test 可测） ----------

/** BCP-47 tag 校验（与后端 Locale.Builder 同源的宽松校验：结构合法且有语言子tag）。 */
export function isValidBcp47Tag(tag: string): boolean {
  const value = tag.trim();
  if (value.length === 0 || value.length > TRANSLATOR_MAX_LANGUAGE_TAG_LENGTH) return false;
  try {
    const locale = new Intl.Locale(value);
    return Boolean(locale.language);
  } catch {
    return false;
  }
}

/** UTF-8 字节数（服务端按字节限 32KiB，前端预检一致）。 */
export function translatorTextByteLength(text: string): number {
  return new TextEncoder().encode(text).length;
}

export function isTranslatorTextAcceptable(text: string): boolean {
  return text.trim().length > 0 && translatorTextByteLength(text) <= TRANSLATOR_MAX_TEXT_BYTES;
}

function parseInputDelivery(raw: unknown): LongInputDelivery | undefined {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return undefined;
  const obj = raw as Record<string, unknown>;
  const retainedBytes = typeof obj.retainedBytes === "number" ? obj.retainedBytes : null;
  const totalBytes = typeof obj.totalBytes === "number" ? obj.totalBytes : null;
  const segment = typeof obj.segment === "number" ? obj.segment : null;
  const kind = typeof obj.kind === "string" ? obj.kind : undefined;
  let status: string | undefined;
  if (typeof obj.status === "string" && obj.status) {
    status = obj.status.toLowerCase();
  } else if (typeof obj.coverage === "string" && obj.coverage) {
    const cov = obj.coverage.toUpperCase();
    status = cov === "FULL" ? "full"
      : cov === "REFERENCE" ? "reference"
      : cov === "PARTIAL" ? (retainedBytes === 0 ? "missing" : "partial")
      : cov === "UNAVAILABLE" ? "missing"
      : "unknown";
  }
  if (!status) return undefined;
  return { status, kind, retainedBytes, totalBytes, segment };
}

/** 解析一个 SSE 事件的 data JSON；未知事件 / 非法 JSON 返回 undefined。 */
export function parseTranslatorEventData(event: string, data: string): TranslatorStreamEvent | undefined {
  try {
    const parsed = JSON.parse(data) as Record<string, unknown>;
    switch (event) {
      case "text":
        return typeof parsed.text === "string" ? { type: "text", text: parsed.text } : undefined;
      case "done": {
        if (typeof parsed.text !== "string") return undefined;
        const inputDelivery = parseInputDelivery(parsed.inputDelivery);
        return {
          type: "done",
          text: parsed.text,
          ...(typeof parsed.keepsMarkup === "boolean" ? { keepsMarkup: parsed.keepsMarkup } : {}),
          ...(inputDelivery ? { inputDelivery } : {}),
        };
      }
      case "error": {
        const message = typeof parsed.message === "string" ? parsed.message : "";
        const code = parseTranslatorStreamErrorCode(parsed.code, message);
        return code ? { type: "error", message, code } : { type: "error", message };
      }
      default:
        return undefined;
    }
  } catch {
    return undefined;
  }
}

export interface ParsedSseBlock {
  event: string;
  data: string;
}

/**
 * 增量 SSE 解析器：feed() 吃进（已解码的）字符串片段，吐出完整事件块；
 * 处理 \n / \r\n / 孤立 \r 行尾、注释行（心跳 `: hb`）、多行 data: 拼接。
 * 字符串层面分片安全；UTF-8 多字节分片由调用方 TextDecoder({stream:true}) 保证。
 */
export function createTranslatorSseParser(): {
  feed: (chunk: string) => ParsedSseBlock[];
} {
  let buffer = "";
  let event = "message";
  let dataLines: string[] = [];

  const dispatch = (): ParsedSseBlock | undefined => {
    if (dataLines.length === 0) {
      // 空块 / 纯注释块：重置 event，不产生输出
      event = "message";
      return undefined;
    }
    const block: ParsedSseBlock = { event, data: dataLines.join("\n") };
    event = "message";
    dataLines = [];
    return block;
  };

  const handleLine = (rawLine: string): ParsedSseBlock | undefined => {
    if (rawLine === "") {
      return dispatch();
    }
    if (rawLine.startsWith(":")) {
      return undefined; // 注释 / 心跳
    }
    const colonIndex = rawLine.indexOf(":");
    const field = colonIndex === -1 ? rawLine : rawLine.slice(0, colonIndex);
    let value = colonIndex === -1 ? "" : rawLine.slice(colonIndex + 1);
    if (value.startsWith(" ")) value = value.slice(1);

    if (field === "event") {
      event = value;
    } else if (field === "data") {
      dataLines.push(value);
    }
    // id / retry 等字段本协议不使用，忽略
    return undefined;
  };

  return {
    feed(chunk: string): ParsedSseBlock[] {
      buffer += chunk;
      const out: ParsedSseBlock[] = [];
      let start = 0;
      for (let i = 0; i < buffer.length; i += 1) {
        const ch = buffer[i];
        if (ch === "\n" || ch === "\r") {
          const line = buffer.slice(start, i);
          if (ch === "\r" && buffer[i + 1] === "\n") i += 1; // \r\n 算作一个行尾
          start = i + 1;
          const block = handleLine(line);
          if (block) out.push(block);
        }
      }
      buffer = buffer.slice(start);
      return out;
    },
  };
}

/** 把 UTF-8 字节分片安全地转成字符串，再走 SSE 解析；返回累计事件数组。 */
export function feedTranslatorSseBytes(
  parser: { feed: (chunk: string) => ParsedSseBlock[] },
  decoder: TextDecoder,
  chunk: Uint8Array,
): TranslatorStreamEvent[] {
  const text = decoder.decode(chunk, { stream: true });
  return parser
    .feed(text)
    .map((block) => parseTranslatorEventData(block.event, block.data))
    .filter((item): item is TranslatorStreamEvent => item !== undefined);
}

// ---------- 模型选择（只读快照，不写设置） ----------

export interface TranslatorModelOption {
  /** ProviderModel.id（请求体 modelId 用这个值） */
  id: string;
  /** 展示用 modelId（模型 API 名） */
  modelId: string;
  label: string;
  providerName: string;
}

/** 可翻译模型 = enabled provider 下的 CHAT 模型；只读，切换不写任何设置。 */
export function listTranslatorChatModels(
  settings: Settings | undefined | null,
  available?: (provider: ProviderProfile) => boolean,
): TranslatorModelOption[] {
  if (!settings) return [];
  const options: TranslatorModelOption[] = [];
  for (const provider of settings.providers ?? []) {
    if (!provider.enabled || (available && !available(provider))) continue;
    for (const model of provider.models ?? []) {
      if (model.type !== "CHAT") continue;
      const name = model.displayName || model.modelId || model.id;
      options.push({
        id: model.id,
        modelId: model.modelId,
        label: `${provider.name} / ${name}`,
        providerName: provider.name,
      });
    }
  }
  return options;
}

export function readTranslateModeId(settings: Settings | undefined | null): string | undefined {
  const value = settings?.translateModeId;
  return typeof value === "string" && value.length > 0 ? value : undefined;
}

/** 显式选择了 CLI 默认档时也要传型号，否则服务端会继承全局档位。 */
export function buildTranslatorRequest(
  text: string,
  language: string,
  selectedModelId: string | undefined,
  defaultModelId: string | undefined,
  cliEffort?: string | null,
): TranslatorTranslateRequest {
  const trimmedLanguage = language.trim();
  const request: TranslatorTranslateRequest = { text, language: trimmedLanguage };
  if (selectedModelId && (selectedModelId !== defaultModelId || cliEffort !== undefined)) {
    if (cliEffort !== undefined) request.cliEffort = cliEffort;
    request.modelId = selectedModelId;
  }
  return request;
}

// ---------- stale 防旧响应覆盖 ----------

/**
 * 自增序号守卫：start() 拿一个 token，之后用 isCurrent(token) 判断该请求仍是最新。
 * 开始新请求 / 卸载时旧 token 自动失效。
 */
export function createRequestEpoch(): {
  next: () => number;
  isCurrent: (epoch: number) => boolean;
  invalidate: () => void;
} {
  let current = 0;
  return {
    next: () => {
      current += 1;
      return current;
    },
    isCurrent: (epoch: number) => epoch === current,
    invalidate: () => {
      current += 1;
    },
  };
}

// ---------- POST SSE 流 ----------

async function readErrorMessage(response: Response): Promise<string> {
  try {
    const data = (await response.json()) as { error?: unknown; code?: unknown };
    if (typeof data.error === "string" && data.error.length > 0) return data.error;
  } catch {
    // ignore body parse errors
  }
  return `HTTP ${response.status}`;
}

export interface LongTask {
  taskId?: string;
  resumeFromTaskId?: string;
  sourceVersion?: string;
  modelId?: string | null;
  cliEffort?: string | null;
}

export interface LongInputDelivery {
  status: string;
  kind?: string;
  retainedBytes?: number | null;
  totalBytes?: number | null;
  segment?: number | null;
}

export interface LongProgress {
  taskId: string;
  stage: string;
  current: number;
  total: number;
  completedText: string;
  preview?: string;
  slot?: string | null;
  candidate?: number | null;
  failedSegment?: number | null;
  reason?: string | null;
  inputDelivery?: LongInputDelivery | null;
}

export interface StreamTranslateOptions {
  signal?: AbortSignal;
  fetchImpl?: typeof fetch;
  onProgress?: (progress: LongProgress) => void;
  onConnecting?: (retrying: boolean) => void;
}

export function newTask(kind: string, resumeFromTaskId?: string, sourceVersion?: string) {
  return { taskId: kind + "-" + createId(), resumeFromTaskId, sourceVersion };
}

export function discardTask(id?: string) {
  if (id) return api.delete(cliPath + "/tasks/" + encodeURIComponent(id)).catch(() => undefined);
}

function retryDelay(ms: number, signal?: AbortSignal) {
  return new Promise<void>(resolve => {
    const finish = () => {
      clearTimeout(timer);
      signal?.removeEventListener("abort", finish);
      resolve();
    };
    const timer = setTimeout(finish, ms);
    if (signal?.aborted) finish();
    else signal?.addEventListener("abort", finish, { once: true });
  });
}

// The CLI stream retains the latest snapshots but replays every prepared/candidate/slot_error event on reconnect.
async function readTask<E extends { type: string }>(
  url: string, request: LongTask, parse: (event: string, data: string) => E | undefined,
  onEvent: (event: E) => void, options: StreamTranslateOptions, onOpen?: () => void,
) {
  const { signal, fetchImpl = fetch } = options;
  const body = JSON.stringify(request);
  let deadline = 0;
  let delivered = 0;
  let lastSnapshot = "";
  let backoff = 300;
  while (!signal?.aborted) {
    if (deadline && Date.now() >= deadline) throw new TranslatorStreamError("incomplete_stream");
    let replay = delivered;
    let attachedAt = 0;
    let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
    const connection = new AbortController();
    const abort = () => connection.abort();
    signal?.addEventListener("abort", abort, { once: true });
    const timer = deadline ? setTimeout(() => connection.abort(), Math.max(0, deadline - Date.now())) : undefined;
    try {
      const generation = webLoginGeneration;
      const response = await fetchImpl(url, {
        method: "POST", headers: { "Content-Type": "application/json", Accept: "text/event-stream, application/json;q=0.8" }, body,
        signal: connection.signal,
      });
      if (!response.ok) {
        const message = await readErrorMessage(response);
        if (response.status === 401) dispatchWebAuthRequired({ message, code: 401 }, generation);
        throw new ApiError(message, response.status);
      }
      if (!response.body) throw new TranslatorStreamError("unreadable_stream");
      onOpen?.();
      reader = response.body.getReader();
      const parser = createTranslatorSseParser();
      attachedAt = Date.now();
      clearTimeout(timer);
      options.onConnecting?.(false);
      const decoder = new TextDecoder();
      while (!signal?.aborted) {
        const { done, value } = await reader.read();
        if (done) throw new TranslatorStreamError("incomplete_stream");
        for (const block of parser.feed(decoder.decode(value, { stream: true }))) {
          if (signal?.aborted) return;
          if (block.event === "progress") {
            let progress: LongProgress;
            try { progress = JSON.parse(block.data); } catch { continue; }
            if (progress?.taskId !== request.taskId || typeof progress?.completedText !== "string") continue;
            if (deadline && lastSnapshot === block.data) continue;
            lastSnapshot = block.data;
            options.onProgress?.(progress);
          } else {
            const event = parse(block.event, block.data);
            if (!event) continue;
            if (["prepared", "candidate", "slot_error"].includes(event.type)) {
              if (replay > 0) { replay--; continue; }
              delivered++;
            } else if (event.type !== "done" && event.type !== "error") {
              if (deadline && lastSnapshot === block.data) continue;
              lastSnapshot = block.data;
            }
            onEvent(event);
            if (event.type === "done" || event.type === "error") return;
          }
          if (deadline) {
            deadline = 0;
            backoff = 300;
          }
        }
      }
    } catch (error) {
      if (signal?.aborted) return;
      if (!request.taskId || (error instanceof ApiError && ![502, 503, 504].includes(error.code))) throw error;
      if (!deadline || (attachedAt && Date.now() - attachedAt > 1000)) deadline = Date.now() + 15_000;
      if (Date.now() + backoff >= deadline) throw error;
      options.onConnecting?.(true);
      await retryDelay(backoff, signal);
      backoff = Math.min(1500, backoff * 2);
    } finally {
      clearTimeout(timer);
      signal?.removeEventListener("abort", abort);
      reader?.releaseLock();
    }
  }
}

export async function streamWritingTask<E extends { type: string }>(
  url: string, request: LongTask, parse: (event: string, data: string) => E | undefined,
  onEvent: (event: E | { type: "error"; code: string; message: string }) => void, options: StreamTranslateOptions,
) {
  try {
    await readTask(url, request, parse, onEvent, options);
  } catch (error) {
    if (!options.signal?.aborted) onEvent({ type: "error", code: error instanceof ApiError ? "HTTP_" + error.code : "NETWORK",
      message: error instanceof Error ? error.message : String(error) });
  } finally {
    options.onConnecting?.(false);
  }
}

export async function streamTranslate(
  request: TranslatorTranslateRequest, callbacks: TranslatorStreamCallbacks, options: StreamTranslateOptions = {},
): Promise<void> {
  try {
    await readTask("/api/translator/translate", request, parseTranslatorEventData, callbacks.onEvent, options, callbacks.onOpen);
  } catch (error) {
    if (!options.signal?.aborted) callbacks.onError?.(error instanceof Error ? error : new Error(String(error)));
  } finally {
    options.onConnecting?.(false);
    callbacks.onClose?.();
  }
}

// ---------- 翻译历史（App 与 Web 共用，服务端只留最近 100 条） ----------

export interface TranslatorHistoryItem {
  id: string;
  sourceText: string;
  translatedText: string;
  /** BCP-47 tag */
  targetLanguage: string;
  modelId: string;
  /** epoch millis */
  createAt: number;
}

export interface TranslatorHistoryPage {
  items: TranslatorHistoryItem[];
  total: number;
}

export const TRANSLATOR_HISTORY_PAGE_SIZE = 20;

export function fetchTranslatorHistory(
  offset = 0,
  limit = TRANSLATOR_HISTORY_PAGE_SIZE,
  signal?: AbortSignal,
): Promise<TranslatorHistoryPage> {
  return api.get<TranslatorHistoryPage>("translator/history", {
    searchParams: { offset, limit },
    signal,
  });
}

export function deleteTranslatorHistoryItem(id: string): Promise<unknown> {
  return api.delete(`translator/history/${encodeURIComponent(id)}`, { retry: 0 });
}

export function clearTranslatorHistory(): Promise<unknown> {
  return api.delete("translator/history", { retry: 0 });
}

/** 合并新取回的一页：按 id 去重，保持新的在前（服务端已按时间倒序） */
export function mergeTranslatorHistory(
  current: TranslatorHistoryItem[],
  incoming: TranslatorHistoryItem[],
): TranslatorHistoryItem[] {
  const seen = new Set(current.map((item) => item.id));
  return [...current, ...incoming.filter((item) => !seen.has(item.id))];
}

