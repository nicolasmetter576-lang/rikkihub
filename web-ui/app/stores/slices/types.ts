import type { Settings, UIMessagePart } from "~/types";

export interface Draft {
  suggestionUndo?: { text: string; start: number; end: number; offset: number };
  materialAttempt?: { key: string; operation: string };
  webAttempt?: {
    key: string; operation: string; conversation: string; text: string; parts: UIMessagePart[];
    replaced?: boolean; cleared?: boolean; handled?: boolean; position?: { start: number; end: number; offset: number };
  };
  recovery?: { owner: string; kind: "withdrawn" | "missing" | "unknown" | "paste" | "queueEdit" };
  title?: string;
  text: string;
  parts: UIMessagePart[];
  modeInjectionIds?: string[];
  lorebookIds?: string[];
  diceIds?: string[];
}

export interface EditingSession {
  branch?: string;
  history?: {
    nodeId: string;
    assistantId: string;
    generation: number;
    sessionId: string | null;
    fragmentKeys?: string[];
    originalSummary?: string;
  };
  conversationId: string;
  key: string;
  messageId: string;
  sourceParts: UIMessagePart[];
  textPartIndex: number | null;
}

export interface SettingsSlice {
  settings: Settings | null;
  settingsStatus: "loading" | "ready" | "interrupted" | "retrying";
  setSettings: (settings: Settings) => void;
  setSettingsStatus: (status: SettingsSlice["settingsStatus"]) => void;
}

export interface ChatInputSlice {
  drafts: Record<string, Draft>;
  draftsReady: boolean;
  editors: Record<string, EditingSession>;
  draftPositions: Record<string, { start: number; end: number; offset: number }>;
  homeDraftKeys: Record<string, string>;
  firstSends: Record<string, { assistantId: string; draft: Draft }>;
  chatPath: string;
  chatFolder: { assistantId: string; folderId: string } | null;
  jump: { id: string; nodeId: string; messageId?: string; query?: string } | null;
  readingPositions: Record<string, { anchorId: string; offset: number }>;
  setDraftTitle: (key: string, title: string) => void;
  setText: (conversationId: string, text: string) => void;
  addParts: (conversationId: string, parts: UIMessagePart[]) => void;
  removePartAt: (conversationId: string, index: number) => void;
  setPromptInjectionIds: (
    conversationId: string,
    ids: { modeInjectionIds: string[]; lorebookIds: string[]; diceIds: string[] },
  ) => void;
  getPromptInjectionIds: (conversationId: string) => {
    modeInjectionIds: string[];
    lorebookIds: string[];
    diceIds: string[];
  };
  keepPrevious: (owner: string, id: string, previous: Draft, kind: NonNullable<Draft["recovery"]>["kind"]) => void;
  clearDraft: (conversationId: string) => void;
  moveDraft: (source: string, target: string, editor?: EditingSession) => void;
  finishDraftSubmission: (sourceKey: string, targetKey: string, submitted: Draft) => void;
  isEmpty: (conversationId: string) => boolean;
  getSubmitParts: (conversationId: string) => UIMessagePart[];
}

export interface ClockSlice {
  clockOffset: number;
  setClockOffset: (serverTime: number) => void;
}

export type AppStoreState = SettingsSlice & ChatInputSlice & ClockSlice;
