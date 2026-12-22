import type { QueryClient } from "@tanstack/react-query";
import api from "~/services/api";
import { toast } from "sonner";
import { createId } from "./id";
import type {
  CharacterDetail,
  CharacterExportFormat,
  CharacterFields,
  CharacterImportResult,
  CharacterSummary,
  PresetImportReport,
} from "../types/character";
import type { AssistantProfile } from "../types/settings";

export const charactersQueryKey = ["characters"] as const;
export const characterQueryKey = (id: string) => ["characters", id] as const;

// Different fields can save concurrently. A later revision already contains earlier edits.
export function publishCharacter(client: QueryClient, detail: CharacterDetail) {
  const queryKey = characterQueryKey(detail.id);
  void client.cancelQueries({ queryKey });
  client.setQueryData<CharacterDetail>(queryKey, (previous) =>
    previous && previous.revision > detail.revision ? previous : detail,
  );
  void client.invalidateQueries({ queryKey: [...charactersQueryKey, "list"] });
}

export const AVATAR_MAX_BYTES = 8 * 1024 * 1024;

/** A card edit: the fields it names change, the rest stay. `expectedRevision` makes the server refuse a stale base. */
export type CharacterPatch = Partial<Omit<CharacterFields, "depth_prompt">> & {
  depth_prompt?: Partial<CharacterFields["depth_prompt"]>;
  tags?: string[] | string;
  fav?: boolean;
  expectedRevision?: number;
};

export const charactersApi = {
  list: (query?: string) =>
    api.get<CharacterSummary[]>("characters", { searchParams: query?.trim() ? { query: query.trim() } : undefined }),
  get: (id: string) => api.get<CharacterDetail>(`characters/${id}`),
  create: (name: string) => api.post<CharacterDetail>("characters", { name }),
  /** The card file's bytes (PNG, CHARX or JSON; the server tells them apart by content). */
  import: (file: File) =>
    api.postBinary<CharacterImportResult>("characters/import", file, { timeout: false, searchParams: { name: file.name } }),
  patch: (id: string, patch: CharacterPatch) => api.put<CharacterDetail>(`characters/${id}`, patch),
  remove: (id: string, deleteBook: boolean) =>
    api.delete(`characters/${id}`, deleteBook ? { searchParams: { deleteBook: "true" } } : undefined),
  setAvatar: (id: string, file: Blob) => api.putBinary<CharacterDetail>(`characters/${id}/avatar`, file),
  setBooks: (id: string, body: { extraBookIds?: string[]; embeddedBookId?: null }) =>
    api.put<CharacterDetail>(`characters/${id}/books`, body),
  setRegexAllowed: (id: string, allowed: boolean) =>
    api.put<CharacterDetail>(`characters/${id}/regex-allowed`, { allowed }),
  /** A new conversation with the character, greeting already in it. */
  startChat: (id: string) => api.post<{ conversationId: string }>(`characters/${id}/chat`, {}),
};

export const personaApi = {
  save: (patch: { nickname?: string; description?: string }) =>
    api.put<{ nickname: string; description: string }>("tavern/persona", patch),
};

export const presetApi = {
  import(file: File, operation: string, signal: AbortSignal, progress: (percent: number) => void) {
    return api.postBinary<{ assistant: AssistantProfile; report: PresetImportReport }>("assistants/import-preset", file, {
      searchParams: { name: file.name, operation },
      signal,
      timeout: false,
      // Fetch upload streams require HTTP/2, while the phone also serves HTTP/1.1.
      fetch: (input) => new Promise<Response>((resolve, reject) => {
        const request = input as Request;
        const transfer = new XMLHttpRequest();
        const cancel = () => transfer.abort();
        signal.throwIfAborted();
        transfer.open(request.method, request.url);
        request.headers.forEach((value, name) => transfer.setRequestHeader(name, value));
        transfer.responseType = "blob";
        transfer.upload.onprogress = e => {
          if (e.lengthComputable && e.total) progress(Math.floor(100 * e.loaded / e.total));
        };
        transfer.upload.onload = () => progress(100);
        transfer.onerror = () => reject(new TypeError("Failed to fetch"));
        transfer.onabort = () => reject(signal.reason);
        transfer.onload = () => resolve(new Response(transfer.response, {
          status: transfer.status, statusText: transfer.statusText,
        }));
        signal.addEventListener("abort", cancel, { once: true });
        transfer.onloadend = () => signal.removeEventListener("abort", cancel);
        transfer.send(file);
      }),
    });
  },
};

/** Where the browser downloads the preset of an assistant (the server sends it as an attachment). */
export const presetExportHref = (assistantId: string) => `/api/assistants/${encodeURIComponent(assistantId)}/export-preset`;

export const characterExportHref = (id: string, format: CharacterExportFormat) =>
  `/api/characters/${encodeURIComponent(id)}/export?format=${format}`;

/** Start a download of [href] (same origin, the session cookie goes along). */
export function startDownload(href: string, t: (key: string) => string, filename?: string): void {
  const link = document.createElement("a");
  const receipt = createId();
  const url = new URL(href, location.href);
  url.searchParams.set("receipt", receipt);
  link.href = url.href;
  link.download = (filename ?? "").replace(/[\\/:*?"<>|]/g, "_");
  link.rel = "noopener";
  document.body.appendChild(link);
  link.click();
  link.remove();

  // A normal attachment download never exposes its response headers to this
  // page. Read only the short-lived, per-download status set by the phone.
  const key = "rk_export_" + receipt + "=";
  const start = Date.now();
  let waiting = false;
  function readStatus() {
    let status;
    try {
      status = document.cookie.split("; ").find((item) => item.startsWith(key))?.slice(key.length);
      if (status !== undefined) document.cookie = key + "; Max-Age=0; Path=/; SameSite=Strict";
    } catch {
      toast(t("scripts.downloadUnconfirmed"));
      return;
    }
    if (status !== undefined) {
      if (waiting) toast.dismiss(receipt);
      if (status === "failed") toast.error(t("scripts.downloadFailed"));
      if (Number(status) & 1) toast(t("scripts.removedConnection"));
      if (Number(status) & 2) toast(t("scripts.partialBook"));
      return;
    }
    const elapsed = Date.now() - start;
    if (!waiting && (elapsed > 6500 || !navigator.onLine)) {
      waiting = true;
      toast(t("scripts.downloadUnconfirmed"), { id: receipt });
    }
    if (elapsed < 120000) setTimeout(readStatus, elapsed < 3000 ? 250 : 1500);
  }
  setTimeout(readStatus, 150);
}

/** The tag box shows comma separated text; the server takes the same text or an array. */
export function tagsToText(tags: readonly string[]): string {
  return tags.join(", ");
}

/** Comma (also the full-width one) separated tags: trimmed, blanks and repeats dropped, order kept. */
export function textToTags(text: string): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const part of text.split(/[,，]/)) {
    const tag = part.trim();
    if (tag && !seen.has(tag)) {
      seen.add(tag);
      out.push(tag);
    }
  }
  return out;
}

/** Favourites first, then by name (case-insensitive) — the order the server lists them in. */
export function sortCharacters<T extends Pick<CharacterSummary, "fav" | "name">>(list: readonly T[]): T[] {
  return [...list].sort((a, b) => Number(b.fav) - Number(a.fav) || a.name.toLowerCase().localeCompare(b.name.toLowerCase()));
}

/** How many favourites the sidebar shows as quick starts (six 32px avatars fill one row of the narrow sidebar). */
export const QUICK_CHARACTER_LIMIT = 6;

/** The picker draws this many rows first and the next page each time the list is scrolled to its end. */
export const CHARACTER_PAGE_SIZE = 40;

/** The favourites among [list], in list order (favourites first, then by name), at most [limit]. */
export function quickCharacters<T extends Pick<CharacterSummary, "fav" | "name">>(
  list: readonly T[],
  limit: number = QUICK_CHARACTER_LIMIT,
): T[] {
  return sortCharacters(list.filter((character) => character.fav)).slice(0, limit);
}

/** The order the picker's rows were drawn in, and what it was taken from. */
export interface RowOrder {
  key: string;
  ids: string[];
}

/**
 * The row order to draw [list] in: the one in [previous] while only a star changed (the rows stay where they are, so a
 * character you just starred does not jump out of sight), a new one when [query] or the set of characters changes.
 */
export function keepOrder<T extends { id: string }>(list: readonly T[], query: string, previous: RowOrder | null): RowOrder {
  const key = `${query}\n${list.map((item) => item.id).sort().join(",")}`;
  return previous?.key === key ? previous : { key, ids: list.map((item) => item.id) };
}

/** [list] in the order of [ids]: ids that are gone are skipped, items [ids] does not know come last. */
export function inOrder<T extends { id: string }>(ids: readonly string[], list: readonly T[]): T[] {
  const byId = new Map(list.map((item) => [item.id, item] as const));
  const known = new Set(ids);
  const ordered: T[] = [];
  for (const id of ids) {
    const item = byId.get(id);
    if (item) ordered.push(item);
  }
  for (const item of list) if (!known.has(item.id)) ordered.push(item);
  return ordered;
}

/** The first [pages] pages of [list]; the rest is drawn only when the list is scrolled to its end. */
export function pageOf<T>(list: readonly T[], pages: number, pageSize: number = CHARACTER_PAGE_SIZE): T[] {
  return list.slice(0, Math.max(1, pages) * pageSize);
}

export function checkAvatarFile(file: File): "ok" | "too_large" | "not_image" {
  if (!file.type.startsWith("image/")) return "not_image";
  if (file.size > AVATAR_MAX_BYTES) return "too_large";
  return "ok";
}
