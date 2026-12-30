import type { DraftEntry, DraftInsertUndo, StoppedQuote } from "~/lib/draft-insertion";
import type { ReplyNote } from "~/lib/reply-notes";
import type { HistoryChoice, Settings, UIMessagePart, WorkspaceTarget } from "~/types";

export interface Draft {
  suggestionUndo?: { text: string; start: number; end: number; offset: number };
  insertUndos?: DraftInsertUndo[];
  materialAttempt?: { key: string; operation: string };
  history?: { target: WorkspaceTarget; choice?: HistoryChoice; review?: boolean; operation?: string };
  workspaceNotice?: { requested: string | null; changed: boolean };
  pendingBindingSend?: {
    owner: string;
    bindingOperation?: string;
    workspaceId: string | null;
    target: WorkspaceTarget;
    answer: boolean;
    phase: "waiting" | "submitting" | "cancelling" | "unknown" | "cancel_unknown";
    anchor?: { anchorId: string; offset: number };
  };
  webAttempt?: {
    key: string; operation: string; messageId?: string; conversation: string; text: string; parts: UIMessagePart[];
    replaced?: boolean; cleared?: boolean; handled?: boolean; position?: { start: number; end: number; offset: number };
  };
  recovery?: { owner: string; kind: "withdrawn" | "missing" | "unknown" | "paste" | "queueEdit" | "handoff" };
  title?: string;
  text: string;
  parts: UIMessagePart[];
  /** 读回复时写下的批注，发送时并进正文。 */
  notes?: ReplyNote[];
  modeInjectionIds?: string[];
  lorebookIds?: string[];
  diceIds?: string[];
}

export interface EditingSession {
  branch?: string;
  replyPathKey?: string;
  paused?: boolean;
  detached?: boolean;
  originalSummary?: string;
  history?: {
    nodeId: string;
    assistantId: string;
    generation: number;
    sessionId: string | null;
    fragmentKeys?: string[];
    textSlots?: number[];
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

export interface PendingDraftInsert {
  conversationId: string;
  text: string;
  fromConversationId?: string | null;
  assistantId?: string | null;
  taskId?: string;
  taskAttempt?: number;
}

export interface ChatInputSlice {
  drafts: Record<string, Draft>;
  draftsReady: boolean;
  draftStorageError: "full" | "failed" | null;
  editors: Record<string, EditingSession>;
  draftPositions: Record<string, { start: number; end: number; offset: number; direction?: HTMLTextAreaElement["selectionDirection"] }>;
  homeDraftKeys: Record<string, string>;
  firstSends: Record<string, { assistantId: string; draft: Draft }>;
  chatPath: string;
  chatFolder: { assistantId: string; folderId: string } | null;
  jump: { id: string; nodeId: string; messageId?: string; query?: string; matchOffset?: number; afterEpoch?: number } | null;
  pendingDraftInsert: PendingDraftInsert | null;
  readingPositions: Record<string, { anchorId: string; nodeId?: string; offset: number }>;
  setDraftTitle: (key: string, title: string) => void;
  setText: (conversationId: string, text: string) => void;
  insertIntoDraft: (
    draftKey: string,
    entry: DraftEntry,
    caret?: { start: number; end: number; direction?: "forward" | "backward" | "none" },
    stoppedQuotes?: StoppedQuote[],
  ) => boolean;
  undoDraftInsert: (draftKey: string) => boolean;
  setNotes: (draftKey: string, update: (notes: ReplyNote[]) => ReplyNote[]) => void;
  /** 发送前把批注并进草稿文字，之后和普通文字走同一条发送流程。 */
  mergeNotes: (draftKey: string) => void;
  setPendingDraftInsert: (pending: PendingDraftInsert | null) => void;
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
