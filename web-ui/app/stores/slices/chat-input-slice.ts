import type { StateCreator } from "zustand";

import { insertAtCursor, shiftInsertUndos, trackManualEdit, undoLastInsert } from "~/lib/draft-insertion";
import { draftWithNotes } from "~/lib/reply-notes";
import type { AppStoreState, ChatInputSlice, Draft } from "~/stores/slices/types";
import type { ConversationDto, UIMessagePart } from "~/types";

const EMPTY_DRAFT: Draft = {
  text: "",
  parts: [],
  modeInjectionIds: [],
  lorebookIds: [],
  diceIds: [],
};

// A new reply extends the active path. Only choosing another message changes this key.
export function selectedBranch(conversation: ConversationDto) {
  return conversation.messages.map(node => node.selectIndex > 0
    ? `${node.id}/${node.messages[node.selectIndex].id};` : "").join("");
}

export function conversationDraftKey(conversation: ConversationDto, branch = conversation.replyPathKey ?? selectedBranch(conversation)) {
  return [conversation.id, conversation.assistantId, conversation.generation ?? 0, branch].join("/");
}

function getDraft(drafts: Record<string, Draft>, conversationId: string): Draft {
  return drafts[conversationId] ?? EMPTY_DRAFT;
}

// Attachments in the original submission share object identity with that
// editor, including after IndexedDB restores the structured clone.
function separateUnsentParts(draft: Draft): Draft {
  const attempt = draft.webAttempt;
  if (!attempt?.cleared || !draft.text || !attempt.parts.length || attempt.handled) return draft;
  const parts = draft.parts.filter(part => !attempt.parts.includes(part));
  return parts.length === draft.parts.length ? draft : { ...draft, parts };
}

function applyTextEdit(drafts: Record<string, Draft>, draft: Draft, next: Draft): Draft {
  const { text } = next;
  if (draft.history?.operation && draft.text !== text) {
    next.history = { ...draft.history, operation: undefined };
  }
  const attempt = draft.webAttempt;
  if (attempt && !attempt.handled) {
    if (!text && draft.text && attempt.text) {
      next.webAttempt = { ...attempt, replaced: true, cleared: true };
    } else if (!attempt.replaced && !text.startsWith(attempt.text)) {
      next.webAttempt = { ...attempt, replaced: true };
    }
  }
  const recovery = attempt && drafts["previous:" + attempt.operation];
  return recovery ? separateUnsentParts(next) : next;
}

export const createChatInputSlice: StateCreator<AppStoreState, [], [], ChatInputSlice> = (
  set,
  get,
) => ({
  drafts: {},
  draftsReady: typeof indexedDB === "undefined",
  draftStorageError: null,
  editors: {},
  draftPositions: {},
  homeDraftKeys: {},
  firstSends: {},
  chatPath: "/",
  chatFolder: null,
  jump: null,
  pendingDraftInsert: null,
  readingPositions: {},
  setPendingDraftInsert: (pending) => set({ pendingDraftInsert: pending }),
  setDraftTitle: (key, title) => {
    set(({ drafts }) => ({
      drafts: { ...drafts, [key]: { ...getDraft(drafts, key), title } },
    }));
  },
  setText: (conversationId, text) => {
    set((state) => {
      const draft = getDraft(state.drafts, conversationId);
      const insertUndos = trackManualEdit(draft.text, text, draft.insertUndos);
      const next = applyTextEdit(state.drafts, draft, {
        ...draft,
        text,
        insertUndos,
        suggestionUndo: text === draft.text ? draft.suggestionUndo : undefined,
      });
      return { drafts: { ...state.drafts, [conversationId]: next } };
    });
  },
  insertIntoDraft: (draftKey, entry, caret, stoppedQuotes) => {
    if (!draftKey || !entry) return false;
    let ok = false;
    set((state) => {
      const draft = getDraft(state.drafts, draftKey);
      const pos = caret ?? state.draftPositions[draftKey];
      const start = pos ? pos.start : draft.text.length;
      const end = pos ? pos.end : draft.text.length;
      const result = insertAtCursor(draft.text, start, end, entry, draft.insertUndos, caret?.direction ?? "none", stoppedQuotes);
      ok = true;
      const offset = state.draftPositions[draftKey]?.offset ?? 0;
      const next: Draft = {
        ...draft,
        text: result.text,
        insertUndos: result.undos.length ? result.undos : undefined,
        suggestionUndo: result.text === draft.text ? draft.suggestionUndo : undefined,
      };
      return {
        drafts: { ...state.drafts, [draftKey]: typeof entry === "string" ? next : applyTextEdit(state.drafts, draft, next) },
        draftPositions: {
          ...state.draftPositions,
          [draftKey]: { start: result.caret, end: result.caret, offset },
        },
      };
    });
    return ok;
  },
  undoDraftInsert: (draftKey) => {
    if (!draftKey) return false;
    let ok = false;
    set((state) => {
      const draft = state.drafts[draftKey];
      if (!draft?.insertUndos?.length) return state;
      const pos = state.draftPositions[draftKey];
      const result = undoLastInsert(draft.text, pos ? pos.end : draft.text.length, draft.insertUndos);
      if (!result) return state;
      ok = true;
      const offset = pos?.offset ?? 0;
      const next: Draft = {
        ...draft,
        text: result.text,
        insertUndos: result.undos.length ? result.undos : undefined,
        suggestionUndo: undefined,
      };
      return {
        drafts: { ...state.drafts, [draftKey]: next },
        draftPositions: {
          ...state.draftPositions,
          [draftKey]: { start: result.start, end: result.end, offset, ...(result.direction && { direction: result.direction }) },
        },
      };
    });
    return ok;
  },
  setNotes: (draftKey, update) => {
    set((state) => {
      const draft = getDraft(state.drafts, draftKey);
      const notes = update(draft.notes ?? []);
      return { drafts: { ...state.drafts, [draftKey]: { ...draft, notes: notes.length ? notes : undefined } } };
    });
  },
  mergeNotes: (draftKey) => {
    set((state) => {
      const draft = state.drafts[draftKey];
      return draft?.notes?.length ? { drafts: { ...state.drafts, [draftKey]: draftWithNotes(draft) } } : state;
    });
  },
  addParts: (conversationId, parts) => {
    if (parts.length === 0) return;

    set((state) => {
      const draft = getDraft(state.drafts, conversationId);
      return {
        drafts: {
          ...state.drafts,
          [conversationId]: {
            ...draft,
            parts: [...draft.parts, ...parts],
          },
        },
      };
    });
  },
  removePartAt: (conversationId, index) => {
    set((state) => {
      const draft = state.drafts[conversationId];
      if (!draft) return state;
      if (index < 0 || index >= draft.parts.length) return state;

      return {
        drafts: {
          ...state.drafts,
          [conversationId]: {
            ...draft,
            parts: draft.parts.filter((_, partIndex) => partIndex !== index),
          },
        },
      };
    });
  },
  setPromptInjectionIds: (conversationId, ids) => {
    set((state) => {
      const draft = getDraft(state.drafts, conversationId);
      return {
        drafts: {
          ...state.drafts,
          [conversationId]: {
            ...draft,
            modeInjectionIds: ids.modeInjectionIds,
            lorebookIds: ids.lorebookIds,
            diceIds: ids.diceIds,
          },
        },
      };
    });
  },
  getPromptInjectionIds: (conversationId) => {
    const draft = get().drafts[conversationId];
    return {
      modeInjectionIds: draft?.modeInjectionIds ?? [],
      lorebookIds: draft?.lorebookIds ?? [],
      diceIds: draft?.diceIds ?? [],
    };
  },
  moveDraft: (source, target, editor) => {
    set(state => {
      if (state.drafts[target] || state.editors[source] !== editor) return state;
      const drafts = { ...state.drafts };
      const current = state.drafts[source];
      let moved = !!current;
      if (current) drafts[target] = current;
      for (const [id, item] of Object.entries(drafts)) {
        if (item.recovery?.owner === source) {
          drafts[id] = { ...item, recovery: { ...item.recovery, owner: target } };
          moved = true;
        }
        // A first send can create the chat while another submission is still waiting for its receipt.
        if (item.pendingBindingSend?.owner === source &&
            (item.webAttempt?.conversation === target || item.webAttempt?.conversation === source)) {
          drafts[id] = { ...item, pendingBindingSend: { ...item.pendingBindingSend, owner: target } };
          moved = true;
        }
      }
      if (!moved) return state;
      delete drafts[source];
      const draftPositions = { ...state.draftPositions };
      if (draftPositions[source]) draftPositions[target] = draftPositions[source];
      delete draftPositions[source];
      return { drafts, draftPositions };
    });
  },
  keepPrevious: (owner, id, previous, kind) => {
    set(state => {
      const key = "previous:" + id;
      const position = previous.webAttempt?.position;
      const drafts = { ...state.drafts, [key]: {
        text: previous.text, parts: previous.parts, recovery: { owner, kind },
        ...(previous.insertUndos && { insertUndos: previous.insertUndos }),
        ...(previous.notes && { notes: previous.notes }),
        ...(previous.history && { history: previous.history }),
        ...(previous.workspaceNotice && { workspaceNotice: previous.workspaceNotice }),
      } };
      if (previous.pendingBindingSend) delete drafts["pending:" + id];
      const active = state.drafts[owner];
      if (active?.webAttempt?.operation === id) drafts[owner] = separateUnsentParts(active);
      return {
        drafts,
        ...(position && { draftPositions: { ...state.draftPositions, [key]: position } }),
      };
    });
  },
  clearDraft: (conversationId) => {
    set((state) => {
      if (!(conversationId in state.drafts)) return state;
      const nextDrafts = { ...state.drafts };
      delete nextDrafts[conversationId];
      const draftPositions = { ...state.draftPositions };
      delete draftPositions[conversationId];
      return { drafts: nextDrafts, draftPositions };
    });
  },
  finishDraftSubmission: (sourceKey, targetKey, submitted) => {
    set((state) => {
      const current = state.drafts[sourceKey];
      if (!current) return state;

      const drafts = { ...state.drafts };
      delete drafts[sourceKey];
      if (sourceKey !== targetKey) {
        for (const [id, item] of Object.entries(drafts)) {
          if (item.recovery?.owner === sourceKey) drafts[id] = { ...item, recovery: { ...item.recovery, owner: targetKey } };
        }
      }
      // Notes are merged into the text before sending, so any left here belong to the next message.
      const notes = current.notes?.length ? { notes: current.notes } : undefined;
      if (notes) drafts[targetKey] = { text: "", parts: [], ...notes };
      // A new draft object means the user edited it, even if they typed the same text again.
      if (current !== submitted) {
        const parts = current.parts.filter((part) => !submitted.parts.includes(part));
        const attempt = submitted.webAttempt && current.webAttempt?.operation === submitted.webAttempt.operation
          ? current.webAttempt : undefined;
        const trim = attempt ? !attempt.replaced : current.text !== submitted.text;
        const text = trim && current.text.startsWith(submitted.text)
          ? current.text.slice(submitted.text.length) : current.text;
        if (text || parts.length) {
          const removed = current.text.length - text.length;
          const insertUndos = removed && current.insertUndos
            ? shiftInsertUndos(current.insertUndos, 0, removed, 0) : current.insertUndos;
          drafts[targetKey] = { text, parts, ...(insertUndos?.length && { insertUndos }), ...notes };
        }
      }
      const draftPositions = { ...state.draftPositions };
      if (submitted.webAttempt) {
        const previous = "previous:" + submitted.webAttempt.operation;
        delete drafts[previous];
        delete draftPositions[previous];
      }
      const position = draftPositions[sourceKey];
      delete draftPositions[sourceKey];
      if (position && drafts[targetKey]) {
        const removed = current.text.length - drafts[targetKey].text.length;
        draftPositions[targetKey] = { ...position, start: Math.max(0, position.start - removed), end: Math.max(0, position.end - removed) };
      }
      return { drafts, draftPositions };
    });
  },
  isEmpty: (conversationId) => {
    const draft = get().drafts[conversationId];
    if (!draft) return true;
    return draft.text.trim().length === 0 && draft.parts.length === 0 && !draft.notes?.length;
  },
  getSubmitParts: (conversationId) => {
    const draft = get().drafts[conversationId];
    if (!draft) return [];

    const hasText = draft.text.trim().length > 0;
    if (!hasText) {
      return draft.parts;
    }

    const quotes = draft.insertUndos?.flatMap(op => op.stoppedQuotes ?? []);
    const textPart: UIMessagePart = {
      type: "text",
      text: draft.text,
      ...(quotes?.length && { metadata: { rikkihub_stopped_quotes: quotes } }),
    };

    return [textPart, ...draft.parts];
  },
});
