import { v4 as uuid } from "uuid";

export const readingScenes = ["edit", "preview", "chat"] as const;
export type ReadingScene = typeof readingScenes[number];
export type ReadingScope = ReadingScene | "defaults";
export type Tone = "light" | "dark";
type Slot = "fixed" | Tone;
export type Binding =
  | { mode: "original" }
  | { mode: "inherit" }
  | { mode: "fixed"; fixed: string }
  | { mode: "auto"; light: string; dark: string };

export type Composition = {
  visible: boolean;
  fit: "cover" | "contain" | "tile";
  x: number;
  y: number;
  scale: number;
  lightness: number;
  opacity: number;
  blur: number;
};

export const initialFrame: Composition = {
  visible: true, fit: "cover", x: 0.5, y: 0.5, scale: 1, lightness: 0, opacity: 12, blur: 0,
};

export type ReadingStyle = {
  name: string;
  bg: string;
  ink: string;
  quote: string | null;
  link: string | null;
  select: string | null;
  caret: string | null;
  level: number;
  grain: "book" | "cotton";
  paper: boolean;
  strength: number;
  guard: boolean;
  composition?: Composition;
  pictureId?: string;
};

export type ReadingLibrary = {
  revision: string;
  styles: Record<string, ReadingStyle>;
  scenes: Record<ReadingScope, Binding>;
  recent: string[];
};

export const emptyLibrary: ReadingLibrary = {
  revision: "",
  styles: {},
  scenes: {
    defaults: { mode: "auto", light: "rice", dark: "warm" }, edit: { mode: "original" },
    preview: { mode: "original" }, chat: { mode: "original" },
  },
  recent: [],
};

export function plainStyle(name: string, bg: string, ink: string): ReadingStyle {
  return {
    name, bg, ink, quote: null, link: null, select: null, caret: null,
    level: 100, grain: "book", paper: false, strength: 32, guard: true,
  };
}

export const presets: Record<string, ReadingStyle> = {
  warm: plainStyle("warm", "#242321", "#B9B3A8"),
  jade: plainStyle("jade", "#191D1E", "#A4A9A7"),
  rice: plainStyle("rice", "#EBE4D4", "#4D493F"),
};

export function resolveBinding(library: ReadingLibrary, binding: Binding) {
  return binding.mode === "inherit" ? library.scenes.defaults : binding;
}

export function chosenStyle(binding: Binding, tone: Tone) {
  return binding.mode === "fixed" ? binding.fixed : binding.mode === "auto" ? binding[tone] : null;
}

export function replaceStyle(binding: Binding, from: string, to: string): Binding {
  if (binding.mode === "fixed" && binding.fixed === from) return { mode: "fixed", fixed: to };
  if (binding.mode === "auto") return {
    mode: "auto", light: binding.light === from ? to : binding.light, dark: binding.dark === from ? to : binding.dark,
  };
  return binding;
}

export function references(library: ReadingLibrary, id: string) {
  const refs: { scene: ReadingScope; slot: Slot }[] = [];
  for (const scene of ["defaults", ...readingScenes] as const) {
    const binding = resolveBinding(library, library.scenes[scene]);
    if (binding.mode === "fixed" && binding.fixed === id) refs.push({ scene, slot: "fixed" });
    if (binding.mode === "auto") {
      for (const slot of ["light", "dark"] as const) if (binding[slot] === id) refs.push({ scene, slot });
    }
  }
  return refs;
}

export function uniqueName(name: string, existing: string[]) {
  const stem = name.trim().slice(0, 32).replace(/[\ud800-\udbff]$/, "");
  let candidate = stem;
  for (let n = 2; existing.includes(candidate); n++) {
    const suffix = " " + n;
    candidate = stem.slice(0, 32 - suffix.length).replace(/[\ud800-\udbff]$/, "").trimEnd() + suffix;
  }
  return candidate;
}

const storeName = "library";
const settingsKey = "reading";
export const channelName = "rikkihub-reading-styles";

function openLibrary(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(channelName, 1);
    request.onupgradeneeded = () => request.result.createObjectStore(storeName);
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
    request.onblocked = () => reject(new Error("blocked"));
  });
}

export async function readLibrary(): Promise<ReadingLibrary>;
export async function readLibrary(pictureId: string): Promise<Blob | undefined>;
export async function readLibrary(key = settingsKey) {
  const db = await openLibrary();
  try {
    return await new Promise<ReadingLibrary | Blob | undefined>((resolve, reject) => {
      const request = db.transaction(storeName).objectStore(storeName).get(key);
      request.onsuccess = () => resolve(request.result ?? (key === settingsKey ? emptyLibrary : undefined));
      request.onerror = () => reject(request.error);
    });
  } finally {
    db.close();
  }
}

export class LibraryConflict extends Error {}
export class MissingPicture extends Error {}

// The optimistic revision check, image writes and reclamation all run under the same IDB write lock.
export async function saveLibrary(next: ReadingLibrary, staged: Map<string, Blob>): Promise<ReadingLibrary> {
  const db = await openLibrary();
  try {
    return await new Promise<ReadingLibrary>((resolve, reject) => {
      const transaction = db.transaction(storeName, "readwrite");
      const store = transaction.objectStore(storeName);
      const request = store.get(settingsKey);
      const saved = { ...next, revision: uuid() };
      request.onsuccess = () => {
        const current: ReadingLibrary = request.result ?? emptyLibrary;
        if (current.revision !== next.revision) {
          reject(new LibraryConflict());
          transaction.abort();
          return;
        }
        const used = new Set(Object.values(next.styles).map(style => style.pictureId));
        const added = new Set<string>();
        for (const [key, { pictureId }] of Object.entries(next.styles)) {
          if (pictureId && pictureId !== current.styles[key]?.pictureId) added.add(pictureId);
        }
        for (const id of added) {
          const blob = staged.get(id);
          if (blob) {
            store.put(blob, id);
          } else {
            // A different tab can delete the last owner while this tab still has the old draft.
            const check = store.get(id);
            check.onsuccess = () => {
              if (!(check.result instanceof Blob) || !check.result.size) {
                reject(new MissingPicture());
                transaction.abort();
              }
            };
          }
        }
        for (const { pictureId } of Object.values(current.styles)) {
          if (pictureId && !used.has(pictureId)) store.delete(pictureId);
        }
        store.put(saved, settingsKey);
      };
      transaction.oncomplete = () => resolve(saved);
      transaction.onabort = () => reject(transaction.error);
    });
  } finally {
    db.close();
  }
}

const format = "rikkihub.reading-style";
const maxFileBytes = 16 * 1024 * 1024;

function validRange(n: unknown, low: number, high: number): n is number {
  return typeof n === "number" && n >= low && n <= high;
}

export async function readStyleFile(file: File) {
  if (file.size > maxFileBytes) throw new Error("size");
  const data = JSON.parse(await file.text());
  const style = data?.style;
  if (data?.format !== format || data.version !== 1 || typeof style?.name !== "string" ||
      !style.name.trim() || style.name.trim().length > 32 || !validRange(style.level, 40, 100) ||
      !validRange(style.strength, 0, 100) || !["book", "cotton"].includes(style.grain) ||
      typeof style.guard !== "boolean" || typeof style.paper !== "boolean") throw new Error("style");
  const result = plainStyle(style.name.trim(), style.bg, style.ink);
  for (const key of ["bg", "ink", "quote", "link", "select", "caret"] as const) {
    const color = style[key];
    if (color == null && key !== "bg" && key !== "ink") continue;
    if (typeof color !== "string" || !/^#[0-9a-f]{6}$/i.test(color)) throw new Error("color");
    result[key] = color.toUpperCase();
  }
  const { level, strength, grain, guard, paper } = style;
  Object.assign(result, { level: Math.round(level), strength: Math.round(strength), grain, guard, paper });
  if (data.composition != null) {
    const { visible, fit, x, y, scale, lightness, opacity, blur } = data.composition;
    if (Object.hasOwn(data.composition, "asset") || typeof visible !== "boolean" || !["cover", "contain", "tile"].includes(fit) ||
        !validRange(x, 0, 1) || !validRange(y, 0, 1) || !validRange(lightness, -100, 100) ||
        !validRange(scale, fit === "cover" ? 1 : 0.4, fit === "contain" ? 1 : 3) ||
        !validRange(opacity, 0, 100) || !validRange(blur, 0, 20)) throw new Error("composition");
    result.composition = {
      visible, fit, x, y, scale, lightness: Math.round(lightness), opacity: Math.round(opacity), blur: Math.round(blur),
    };
  }
  let image: Blob | undefined;
  if (data.picture != null) {
    const match = typeof data.picture === "string" && /^data:(image\/(?:jpeg|png|webp));base64,([A-Za-z0-9+/]+={0,2})$/.exec(data.picture);
    if (!match || !result.composition) throw new Error("image");
    const decoded = atob(match[2]);
    const bytes = new Uint8Array(decoded.length);
    for (let i = 0; i < decoded.length; i++) bytes[i] = decoded.charCodeAt(i);
    image = new Blob([bytes], { type: match[1] });
  }
  return { style: result, image };
}

export function downloadStyle(profile: ReadingStyle, picture?: string) {
  const { name, bg, ink, quote, link, select, caret, level, grain, paper, strength, guard, composition } = profile;
  const style = { name, bg, ink, quote, link, select, caret, level, grain, paper, strength, guard };
  const file = new Blob([JSON.stringify({ format, version: 1, style, composition, picture })], { type: "application/json" });
  if (file.size > maxFileBytes) throw new Error("size");
  const anchor = document.createElement("a");
  anchor.href = URL.createObjectURL(file);
  anchor.download = name.replace(/[\\/:*?"<>|]/g, "_") + ".reading.json";
  document.body.appendChild(anchor);
  anchor.click();
  anchor.remove();
  setTimeout(() => URL.revokeObjectURL(anchor.href), 1000);
}
