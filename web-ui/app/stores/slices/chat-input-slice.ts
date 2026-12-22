import type { StateCreator } from "zustand";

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

export function conversationDraftKey(conversation: ConversationDto, branch = selectedBranch(conversation)) {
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

export const createChatInputSlice: StateCreator<AppStoreState, [], [], ChatInputSlice> = (
  set,
  get,
) => ({
  drafts: {},
  draftsReady: typeof indexedDB === "undefined",
  editors: {},
  draftPositions: {},
  homeDraftKeys: {},
  firstSends: {},
  chatPath: "/",
  chatFolder: null,
  jump: null,
  readingPositions: {},
  setDraftTitle: (key, title) => {
    set(({ drafts }) => ({
      drafts: { ...drafts, [key]: { ...getDraft(drafts, key), title } },
    }));
  },
  setText: (conversationId, text) => {
    set((state) => {
      const draft = getDraft(state.drafts, conversationId);
      const next = { ...draft, text, suggestionUndo: text === draft.text ? draft.suggestionUndo : undefined };
      const attempt = draft.webAttempt;
      if (attempt && !attempt.handled) {
        if (!text && draft.text && attempt.text) {
          next.webAttempt = { ...attempt, replaced: true, cleared: true };
        } else if (!attempt.replaced && !text.startsWith(attempt.text)) {
          next.webAttempt = { ...attempt, replaced: true };
        }
      }
      const recovery = attempt && state.drafts["previous:" + attempt.operation];
      return { drafts: { ...state.drafts, [conversationId]: recovery ? separateUnsentParts(next) : next } };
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
      if (!state.drafts[source] || state.drafts[target] || state.editors[source] !== editor) return state;
      const drafts = { ...state.drafts, [target]: state.drafts[source] };
      for (const [id, item] of Object.entries(drafts)) {
        if (item.recovery?.owner === source) drafts[id] = { ...item, recovery: { ...item.recovery, owner: target } };
      }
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
      const drafts = { ...state.drafts, [key]: { text: previous.text, parts: previous.parts, recovery: { owner, kind } } };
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
      // A new draft object means the user edited it, even if they typed the same text again.
      if (current !== submitted) {
        const parts = current.parts.filter((part) => !submitted.parts.includes(part));
        const attempt = submitted.webAttempt && current.webAttempt?.operation === submitted.webAttempt.operation
          ? current.webAttempt : undefined;
        const trim = attempt ? !attempt.replaced : current.text !== submitted.text;
        const text = trim && current.text.startsWith(submitted.text)
          ? current.text.slice(submitted.text.length) : current.text;
        if (text || parts.length) drafts[targetKey] = { text, parts };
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
    return draft.text.trim().length === 0 && draft.parts.length === 0;
  },
  getSubmitParts: (conversationId) => {
    const draft = get().drafts[conversationId];
    if (!draft) return [];

    const hasText = draft.text.trim().length > 0;
    if (!hasText) {
      return draft.parts;
    }

    const textPart: UIMessagePart = {
      type: "text",
      text: draft.text,
    };

    return [textPart, ...draft.parts];
  },
});
