import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { createId } from "@overlay/lib/id";
import type { StoppedQuote } from "~/lib/draft-insertion";
import { draftWithNotes } from "~/lib/reply-notes";
import { hasLoadedCapability } from "~/lib/runtime-capabilities";
import api, { ApiError } from "~/services/api";
import { EVENT_DRAFT_HANDOFFS, subscribeToEvent } from "~/services/events";
import { useChatInputStore, useSettingsStore } from "~/stores";
import type { Draft, EditingSession } from "~/stores/slices/types";
import type { ConversationDto, MessageDto, UIMessagePart } from "~/types";

/** 手机和网页互传的一份草稿，和手机端 DraftHandoffStore.kt 保持一致。 */
export interface DraftHandoff {
  id: string;
  text: string;
  quotes?: StoppedQuote[];
  attachments?: UIMessagePart[];
  /** 正在修改的旧消息。kept 是还留着的原附件地址，缺省时没动过原附件。 */
  edit?: { message: string; texts: string[]; kept?: string[] | null } | null;
}

const urlOf = (part: UIMessagePart) => "url" in part ? part.url : undefined;
const isEmptyDraft = (draft: Draft | undefined) => !draft?.text && !draft?.parts.length && !draft?.notes?.length;

function outgoing(main: string | undefined, session: EditingSession | null, isOriginal: (part: UIMessagePart) => boolean): Omit<DraftHandoff, "id"> | null {
  const { drafts } = useChatInputStore.getState();
  if (session) {
    const texts = (session.history?.fragmentKeys ?? [session.key]).map(key => drafts[key]?.text ?? "");
    const parts = drafts[session.key]?.parts ?? [];
    // 历史编辑器只有带附件的消息才显示附件，没显示就说明没动过
    const showsAttachments = !session.history || !!session.history.textSlots;
    return {
      text: texts.join("\n\n"),
      attachments: parts.filter(part => !isOriginal(part)),
      edit: {
        message: session.messageId, texts,
        kept: showsAttachments ? parts.filter(isOriginal).flatMap(part => urlOf(part) ?? []) : null,
      },
    };
  }
  const draft = main ? drafts[main] : undefined;
  if (!draft || isEmptyDraft(draft)) return null;
  const merged = draftWithNotes(draft);
  return { text: merged.text, quotes: merged.insertUndos?.flatMap(op => op.stoppedQuotes ?? []) ?? [], attachments: merged.parts };
}

/** 网页的普通编辑只改最后一段，手机上改过前面几段时接不了。 */
function canEdit(detail: ConversationDto | undefined, handoff: DraftHandoff): MessageDto | undefined {
  const node = detail?.messages.find(item => item.messages[item.selectIndex]?.id === handoff.edit?.message);
  const message = node?.messages[node.selectIndex];
  if (!message || !handoff.edit || detail?.cliSession?.agentId === "builtin:agy") return message;
  const original = message.parts.flatMap(part => part.type === "text" ? part.text : []).slice(-handoff.edit.texts.length);
  return handoff.edit.texts.slice(0, -1).every((text, index) => text === original[index]) ? message : undefined;
}

export function useDraftHandoffs({ detail, mainKey, session, held, ready, isOriginal, startEdit }: {
  detail: ConversationDto | undefined;
  mainKey: string | undefined;
  /** 正在进行的编辑。 */
  session: EditingSession | null;
  /** 正在进行或暂停中的编辑。 */
  held: boolean;
  ready: boolean;
  isOriginal: (part: UIMessagePart) => boolean;
  startEdit: (message: MessageDto) => Promise<void>;
}) {
  const { t } = useTranslation("input");
  const client = useQueryClient();
  const supported = useSettingsStore(state => hasLoadedCapability(state.settings, "draftHandoffs"));
  const id = detail?.id;
  const key = React.useMemo(() => ["draft-handoffs", id], [id]);
  const query = useQuery({
    queryKey: key,
    queryFn: ({ signal }) => api.get<DraftHandoff[]>(`conversations/${id}/draft-handoffs`, { signal, retry: 0, cache: "no-store" }),
    enabled: !!id && ready && supported,
    retry: false,
  });
  React.useEffect(() => subscribeToEvent(EVENT_DRAFT_HANDOFFS, () => {
    void client.invalidateQueries({ queryKey: ["draft-handoffs"] });
  }), [client]);

  const next = query.data?.[0];
  const editable = !next?.edit || !!canEdit(detail, next);
  const mainEmpty = useChatInputStore(state => isEmptyDraft(mainKey ? state.drafts[mainKey] : undefined));

  const claim = React.useCallback(async (handoff: DraftHandoff, discard = false) => {
    try {
      // 几个标签页同时开着时，只有先来的那个收得到
      await api.delete(`conversations/${id}/draft-handoffs/${handoff.id}${discard ? "?discard=true" : ""}`, { retry: 0 });
      return true;
    } catch (error) {
      if (!(error instanceof ApiError && error.code === 404)) toast.error(t("handoff.receive_failed"));
      return false;
    } finally {
      void client.invalidateQueries({ queryKey: key });
    }
  }, [client, id, key, t]);

  const receive = React.useCallback(async (handoff: DraftHandoff, options: { replace?: boolean; edit?: boolean } = {}) => {
    if (!mainKey || !(await claim(handoff))) return;
    const store = useChatInputStore.getState();
    const message = options.edit ? canEdit(detail, handoff) : undefined;
    if (message && handoff.edit) {
      await startEdit(message);
      const editor = useChatInputStore.getState().editors[mainKey];
      if (editor?.messageId === message.id) {
        const fields = editor.history?.fragmentKeys ?? [editor.key];
        const texts = handoff.edit.texts.slice(-fields.length);
        fields.slice(-texts.length).forEach((field, index) => store.setText(field, texts[index]));
        const { kept } = handoff.edit;
        useChatInputStore.setState(({ drafts }) => {
          const draft = drafts[editor.key];
          if (!draft) return {};
          const parts = [...draft.parts.filter(part => !kept || kept.includes(urlOf(part) ?? "")), ...(handoff.attachments ?? [])];
          return { drafts: { ...drafts, [editor.key]: { ...draft, parts } } };
        });
        toast.success(t("handoff.received"));
        return;
      }
    }
    const current = store.drafts[mainKey];
    if (options.replace && current && !isEmptyDraft(current)) {
      store.keepPrevious(mainKey, createId(), current, "handoff");
      store.clearDraft(mainKey);
    }
    const end = useChatInputStore.getState().drafts[mainKey]?.text.length ?? 0;
    store.insertIntoDraft(mainKey, handoff.text, { start: end, end }, handoff.quotes);
    store.addParts(mainKey, handoff.attachments ?? []);
    toast.success(t("handoff.received"));
  }, [claim, detail, mainKey, startEdit, t]);

  // 输入框空着就直接接进来。后台标签页不抢
  const automatic = ready && !!next && editable && !held && mainEmpty;
  React.useEffect(() => {
    if (!automatic) return;
    const accept = () => {
      if (document.visibilityState === "visible") void receive(next, { edit: !!next.edit });
    };
    accept();
    document.addEventListener("visibilitychange", accept);
    return () => document.removeEventListener("visibilitychange", accept);
  }, [automatic, next, receive]);

  const hasContent = !!session || !mainEmpty;
  const send = async () => {
    const draft = outgoing(mainKey, session, isOriginal);
    if (!draft) return;
    try {
      await api.post(`conversations/${id}/draft-handoffs`, draft, { retry: 0, timeout: false });
      toast.success(t("handoff.sent"));
    } catch {
      toast.error(t("handoff.failed"));
    }
  };
  return {
    waiting: automatic ? undefined : next,
    editable, held,
    receive,
    discard: (handoff: DraftHandoff) => claim(handoff, true),
    send: query.isSuccess && hasContent ? send : undefined,
  };
}
