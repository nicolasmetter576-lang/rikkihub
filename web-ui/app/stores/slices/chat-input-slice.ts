import type { StateCreator } from "zustand";

import type { AppStoreState, ChatInputSlice, Draft } from "~/stores/slices/types";
import type { UIMessagePart } from "~/types";

const EMPTY_DRAFT: Draft = {
  text: "",
  parts: [],
  modeInjectionIds: [],
  lorebookIds: [],
  diceIds: [],
};

function getDraft(drafts: Record<string, Draft>, conversationId: string): Draft {
  return drafts[conversationId] ?? EMPTY_DRAFT;
}

export const createChatInputSlice: StateCreator<AppStoreState, [], [], ChatInputSlice> = (
  set,
  get,
) => ({
  drafts: {},
  homeDraftKeys: {},
  firstSends: {},
  chatPath: "/",
  chatFolder: null,
  search: null,
  jump: null,
  readingPosition: null,
  setDraftTitle: (key, title) => {
    set(({ drafts }) => ({
      drafts: { ...drafts, [key]: { ...getDraft(drafts, key), title } },
    }));
  },
  setText: (conversationId, text) => {
    set((state) => {
      const draft = getDraft(state.drafts, conversationId);
      return {
        drafts: {
          ...state.drafts,
          [conversationId]: {
            ...draft,
            text,
          },
        },
      };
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
  clearDraft: (conversationId) => {
    set((state) => {
      if (!(conversationId in state.drafts)) return state;
      const nextDrafts = { ...state.drafts };
      delete nextDrafts[conversationId];
      return { drafts: nextDrafts };
    });
  },
  finishDraftSubmission: (sourceKey, targetKey, submitted) => {
    set((state) => {
      const current = state.drafts[sourceKey];
      if (!current) return state;

      const drafts = { ...state.drafts };
      delete drafts[sourceKey];
      // A new draft object means the user edited it, even if they typed the same text again.
      if (current !== submitted) {
        const parts = current.parts.filter((part) => !submitted.parts.includes(part));
        if (current.text || parts.length) drafts[targetKey] = { text: current.text, parts };
      }
      return { drafts };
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
