import i18next from "i18next";

import type { ConversationDto, ImagePart, MessageDto, UIMessagePart } from "~/types";
import { isNoticeOnly } from "~/types/helpers";

import { isRemoteHttpUrl, isTemporaryImagePart, resolveFileUrl } from "~/lib/files";
import { stripTitleFromParts } from "~/lib/message-title";
import { normalizeReasoningSegment } from "~/lib/utils";
import api from "~/services/api";

export interface MarkdownExportLabels {
  incompleteImage: string;
  exportFailedImage: string;
}

export interface ExportMarkdownOptions {
  labels?: Partial<MarkdownExportLabels>;
  fetchBlob?: (apiPath: string) => Promise<Blob>;
}

function resolveLabels(overrides?: Partial<MarkdownExportLabels>): MarkdownExportLabels {
  const incompleteDefault = i18next.isInitialized
    ? i18next.t("message:image.incomplete_export", { defaultValue: "Image not completed" })
    : "Image not completed";
  const failedDefault = i18next.isInitialized
    ? i18next.t("message:image.export_failed", { defaultValue: "Failed to export image" })
    : "Failed to export image";

  return {
    incompleteImage: overrides?.incompleteImage ?? incompleteDefault,
    exportFailedImage: overrides?.exportFailedImage ?? failedDefault,
  };
}

function formatImageForSyncMarkdown(part: ImagePart, labels: MarkdownExportLabels): string {
  if (isTemporaryImagePart(part.url, part.metadata)) {
    return `[${labels.incompleteImage}]`;
  }
  const trimmed = part.url.trim();
  if (isRemoteHttpUrl(trimmed) || trimmed.toLowerCase().startsWith("data:")) {
    return `![image](${trimmed})`;
  }
  return `[${labels.exportFailedImage}]`;
}

function sniffImageMime(bytes: Uint8Array): string | null {
  if (
    bytes.length >= 8 &&
    bytes[0] === 0x89 &&
    bytes[1] === 0x50 &&
    bytes[2] === 0x4e &&
    bytes[3] === 0x47 &&
    bytes[4] === 0x0d &&
    bytes[5] === 0x0a &&
    bytes[6] === 0x1a &&
    bytes[7] === 0x0a
  ) {
    return "image/png";
  }
  if (bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
    return "image/jpeg";
  }
  if (
    bytes.length >= 12 &&
    bytes[0] === 0x52 &&
    bytes[1] === 0x49 &&
    bytes[2] === 0x46 &&
    bytes[3] === 0x46 &&
    bytes[8] === 0x57 &&
    bytes[9] === 0x45 &&
    bytes[10] === 0x42 &&
    bytes[11] === 0x50
  ) {
    return "image/webp";
  }
  if (
    bytes.length >= 6 &&
    bytes[0] === 0x47 &&
    bytes[1] === 0x49 &&
    bytes[2] === 0x46 &&
    bytes[3] === 0x38 &&
    (bytes[4] === 0x37 || bytes[4] === 0x39) &&
    bytes[5] === 0x61
  ) {
    return "image/gif";
  }
  return null;
}

function resolveBlobImageMime(blob: Blob, bytes: Uint8Array, resolvedUrl: string): string | null {
  const rawType = (blob.type || "").split(";", 1)[0].trim().toLowerCase();
  if (rawType.startsWith("image/")) {
    return rawType;
  }
  if (rawType && rawType !== "application/octet-stream") {
    return null;
  }
  const sniffed = sniffImageMime(bytes);
  if (sniffed) {
    return sniffed;
  }
  const cleanUrl = resolvedUrl.split(/[?#]/, 1)[0] ?? "";
  const ext = cleanUrl.match(/\.([a-z0-9]+)$/i)?.[1]?.toLowerCase();
  switch (ext) {
    case "png":
      return "image/png";
    case "jpg":
    case "jpeg":
      return "image/jpeg";
    case "webp":
      return "image/webp";
    case "gif":
      return "image/gif";
    case "avif":
      return "image/avif";
    default:
      return null;
  }
}

function bytesToBase64(bytes: Uint8Array): string {
  const chunkSize = 0x8000;
  const chunks: string[] = [];
  for (let offset = 0; offset < bytes.length; offset += chunkSize) {
    chunks.push(String.fromCharCode(...bytes.subarray(offset, offset + chunkSize)));
  }
  return btoa(chunks.join(""));
}

async function formatImageForAsyncMarkdown(
  part: ImagePart,
  labels: MarkdownExportLabels,
  fetchBlob: (apiPath: string) => Promise<Blob>,
  cache: Map<string, string>,
): Promise<string> {
  if (isTemporaryImagePart(part.url, part.metadata)) {
    return `[${labels.incompleteImage}]`;
  }
  const trimmed = part.url.trim();
  if (isRemoteHttpUrl(trimmed) || trimmed.toLowerCase().startsWith("data:")) {
    return `![image](${trimmed})`;
  }

  const resolved = resolveFileUrl(trimmed);
  if (!resolved.startsWith("/api/")) {
    return `[${labels.exportFailedImage}]`;
  }

  const cached = cache.get(resolved);
  if (cached !== undefined) {
    return cached;
  }

  const apiPath = resolved.slice("/api/".length);
  try {
    const blob = await fetchBlob(apiPath);
    const bytes = new Uint8Array(await blob.arrayBuffer());
    if (bytes.byteLength === 0) {
      const failed = `[${labels.exportFailedImage}]`;
      cache.set(resolved, failed);
      return failed;
    }
    const mime = resolveBlobImageMime(blob, bytes, resolved);
    if (!mime) {
      const failed = `[${labels.exportFailedImage}]`;
      cache.set(resolved, failed);
      return failed;
    }
    const embedded = `![image](data:${mime};base64,${bytesToBase64(bytes)})`;
    cache.set(resolved, embedded);
    return embedded;
  } catch {
    const failed = `[${labels.exportFailedImage}]`;
    cache.set(resolved, failed);
    return failed;
  }
}

function appendNonImagePart(lines: string[], part: UIMessagePart, includeReasoning: boolean): boolean {
  if (part.type === "text" && part.text.trim()) {
    lines.push(part.text.trim());
    lines.push("");
    return true;
  }
  if (part.type === "reasoning" && includeReasoning) {
    const cleaned = normalizeReasoningSegment(part.reasoning);
    if (cleaned) {
      lines.push("> **Thinking:**");
      for (const line of cleaned.split("\n")) {
        lines.push(`> ${line}`);
      }
      lines.push("");
    }
    return true;
  }
  if (part.type === "document" && part.fileName) {
    lines.push(`[${part.fileName}](${part.url})`);
    lines.push("");
    return true;
  }
  return false;
}

export function convertMessageToMarkdown(
  message: MessageDto,
  includeReasoning: boolean,
  labels?: Partial<MarkdownExportLabels>,
): string {
  const resolvedLabels = resolveLabels(labels);
  const lines: string[] = [];

  for (const part of stripTitleFromParts(message.parts, message.role)) {
    if (part.type === "image") {
      lines.push(formatImageForSyncMarkdown(part, resolvedLabels));
      lines.push("");
    } else {
      appendNonImagePart(lines, part, includeReasoning);
    }
  }

  return lines.join("\n").trim();
}

function formatExportMessageTime(createdAt?: string): string | null {
  if (!createdAt?.trim()) return null;
  const date = new Date(createdAt);
  if (Number.isNaN(date.getTime())) return null;
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

function formatRoleHeading(role: string, createdAt?: string): string {
  const roleLabel =
    role === "USER"
      ? "## User"
      : role === "ASSISTANT"
        ? "## Assistant"
        : `## ${role}`;
  const formattedTime = formatExportMessageTime(createdAt);
  return formattedTime ? `${roleLabel} · *${formattedTime}*` : roleLabel;
}

export function convertConversationToMarkdown(
  detail: ConversationDto,
  includeReasoning: boolean,
  labels?: Partial<MarkdownExportLabels>,
): string {
  const resolvedLabels = resolveLabels(labels);
  const lines: string[] = [];

  if (detail.title) {
    lines.push(`# ${detail.title}`);
    lines.push("");
  }

  for (const node of detail.messages) {
    const message = node.messages[node.selectIndex] ?? node.messages[0];
    if (!message || isNoticeOnly(message)) continue;

    lines.push(formatRoleHeading(message.role, message.createdAt));
    lines.push("");

    for (const part of stripTitleFromParts(message.parts, message.role)) {
      if (part.type === "image") {
        lines.push(formatImageForSyncMarkdown(part, resolvedLabels));
        lines.push("");
      } else {
        appendNonImagePart(lines, part, includeReasoning);
      }
    }
  }

  return lines.join("\n").trim();
}

const defaultFetchBlob = (apiPath: string) => api.getBlob(apiPath, { retry: 0 });

export async function exportMessageToMarkdownAsync(
  message: MessageDto,
  includeReasoning: boolean,
  options?: ExportMarkdownOptions,
): Promise<string> {
  const labels = resolveLabels(options?.labels);
  const fetchBlob = options?.fetchBlob ?? defaultFetchBlob;
  const cache = new Map<string, string>();
  const lines: string[] = [];

  for (const part of stripTitleFromParts(message.parts, message.role)) {
    if (part.type === "image") {
      lines.push(await formatImageForAsyncMarkdown(part, labels, fetchBlob, cache));
      lines.push("");
    } else {
      appendNonImagePart(lines, part, includeReasoning);
    }
  }

  return lines.join("\n").trim();
}

export async function exportConversationToMarkdownAsync(
  detail: ConversationDto,
  includeReasoning: boolean,
  options?: ExportMarkdownOptions,
): Promise<string> {
  const labels = resolveLabels(options?.labels);
  const fetchBlob = options?.fetchBlob ?? defaultFetchBlob;
  const cache = new Map<string, string>();
  const lines: string[] = [];

  if (detail.title) {
    lines.push(`# ${detail.title}`);
    lines.push("");
  }

  for (const node of detail.messages) {
    const message = node.messages[node.selectIndex] ?? node.messages[0];
    if (!message || isNoticeOnly(message)) continue;

    lines.push(formatRoleHeading(message.role, message.createdAt));
    lines.push("");

    for (const part of stripTitleFromParts(message.parts, message.role)) {
      if (part.type === "image") {
        lines.push(await formatImageForAsyncMarkdown(part, labels, fetchBlob, cache));
        lines.push("");
      } else {
        appendNonImagePart(lines, part, includeReasoning);
      }
    }
  }

  return lines.join("\n").trim();
}

export function downloadMarkdown(content: string, filename: string) {
  const blob = new Blob([content], { type: "text/markdown;charset=utf-8" });
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  URL.revokeObjectURL(url);
}
