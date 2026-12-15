import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { v4 as uuidv4 } from "uuid";
import { isCliControlForbiddenError } from "~/lib/cli";
import { useCollaboration, type CollaborationMode } from "~/hooks/use-collaboration";
import api, { ApiError } from "~/services/api";
import { useChatInputStore } from "~/stores";
import type { CompressStateDto, UploadFilesResponseDto } from "~/types";

export const companionTextLimit = 512 * 1024;
export const companionImageLimit = 20 * 1024 * 1024;

export interface CompanionReport {
  id: string;
  mode: CollaborationMode;
  specialist: string | null;
  anchor: string;
  current: boolean;
  canReference: boolean;
  autoReference?: "SUMMARIES" | "FULL" | null;
  findings: {
    severity: "INFO" | "SUGGESTION" | "CRITICAL";
    runStatus?: string | null;
    summary: string;
    detail: string;
    specialist: string | null;
    runId: string | null;
  }[];
}

export interface CompanionSnapshot {
  identity: string;
  automatic: boolean;
  mode: CollaborationMode;
  specialist: string | null;
  model: string | null;
  acceptsImages: boolean;
  canCompress: boolean;
  agy?: boolean;
  compactControl?: boolean;
  compression?: CompressStateDto | null;
  running: boolean;
  approvals?: {
    id: string;
    name: string;
    operation: string;
    creating: boolean;
    global: boolean;
    path: string;
  }[];
  activity?: {
    state: {
      anchor: string | null;
      mode: CollaborationMode;
      name: string | null;
      synchronous: boolean;
      taskId?: string | null;
      ownerReplyId?: string | null;
      background?: boolean;
      startedAt: number;
      active?: string[];
      queued?: number;
    };
    waiting: boolean;
    elapsedMs: number;
  } | null;
  compressing: boolean;
  problem: string | null;
  warning: string | null;
  board: { name: string; locked: boolean; panels: string[]; lastResult: string | null } | null;
  messages: {
    seq: number;
    id: string;
    kind: "FEED" | "USER" | "STEWARD" | "CHECKPOINT";
    status: string | null;
    source?: string | null;
    name?: string | null;
    toolCount?: number;
    text: string;
    images: number;
    createdAt: number;
    tasks: { name: string; status: string | null; summary: string | null; runId: string | null }[];
  }[];
  hasOlder: boolean;
  checkpoints?: number[];
  inbox: {
    id: string;
    text: string;
    source: string;
    images: number;
    paused: boolean;
    revision?: string;
    canRetry?: boolean;
    materialBudget?: { required: number; available: number; held: boolean } | null;
    blocking?: boolean;
    blockedBy?: string | null;
  }[];
  reports: CompanionReport[];
}

interface CompanionCommand {
  action: "message" | "material" | "stop" | "retry" | "hold" | "continue" | "dismiss" | "compress" | "clear" |
    "revoke" | "revise" | "reference" | "ignore" | "board" | "createBoard";
  itemId?: string;
  revision?: string;
  boardName?: string;
  followBoard?: boolean;
  text?: string;
  imageIds?: number[];
  selected?: number[];
  startedAt?: number;
  anchor?: string;
  taskId?: string;
  synchronous?: boolean;
  seq?: number;
}

export function useCompanion(id: string | undefined, anchor?: string, generating = false) {
  const { t } = useTranslation("page");
  const cache = useQueryClient();
  const collaboration = useCollaboration("conversations", id);
  const [opened, setOpened] = React.useState<string>();
  const [materialTarget, setMaterialTarget] = React.useState<string>();
  const open = !!id && opened === id;
  const path = `conversations/${id}/companion`;
  const query = useQuery({
    queryKey: ["companion", id, collaboration.data?.effective, collaboration.data?.boardId, open],
    queryFn: ({ signal }) => api.get<CompanionSnapshot>(open ? path : `${path}?summary=true`, { signal }),
    gcTime: open ? 0 : undefined,
    enabled: !!id && !!collaboration.data,
    refetchInterval: ({ state }) => {
      if (state.data?.running || state.data?.compressing || state.data?.approvals?.length || generating) return 1200;
      if (open || state.data?.inbox.length) return 3000;
      return state.data?.mode === "SOLO" && !state.data?.board ? false : 9000;
    },
    retry: 1,
  });
  // A change to the main reply should refresh the same timeline, not restore an old page.
  const previousTurn = React.useRef({ id, anchor, generating });
  const refresh = query.refetch;
  React.useEffect(() => {
    const previous = previousTurn.current;
    previousTurn.current = { id, anchor, generating };
    if (id && collaboration.data && previous.id === id && (anchor !== previous.anchor || generating !== previous.generating)) {
      void refresh();
    }
  }, [id, anchor, generating, refresh, collaboration.data]);
  const data = query.data;
  const reportsByAnchor = React.useMemo(() => {
    const groups = new Map<string, CompanionReport[]>();
    for (const report of data?.reports ?? []) {
      const group = groups.get(report.anchor);
      if (group) group.push(report);
      else groups.set(report.anchor, [report]);
    }
    return groups;
  }, [data?.reports]);
  const role = !data ? t("companion.title") : data.mode === "SOLO" ? t("companion.board") : data.mode === "FUSION"
    ? data.specialist || t("companion.assistant") : t("companion.steward");
  const target = React.useRef<{ id?: string; identity?: string }>({});
  React.useLayoutEffect(() => {
    target.current = { id, identity: data?.identity };
    return () => { target.current = {}; };
  }, [id, data?.identity]);
  const sameRecipient = () => !!data && target.current.id === id && target.current.identity === data.identity;
  const inFlight = React.useRef(new Set<string>());
  const compactAttempt = React.useRef<{ key: string; operationId: string } | null>(null);
  const [pending, setPending] = React.useState<Set<string>>(() => new Set());
  const busy = !!id && pending.has(id);
  const [inboxFocus, setInboxFocus] = React.useState<{ chat: string; item: string }>();
  const locateInboxItem = (item: string) => {
    if (id && sameRecipient()) setInboxFocus({ chat: id, item });
  };
  const setOpen = (value: boolean) => {
    setOpened(value ? id : undefined);
    if (value) void query.refetch();
    else setMaterialTarget(undefined);
  };
  const submit = async (command: CompanionCommand, files: File[] = []) => {
    if (!id || !data || inFlight.current.has(id)) return false;
    if (command.action === "message" || command.action === "material") {
      if (!sameRecipient() || query.isError) {
        toast.error(t("companion.changed"));
        return false;
      }
      if (command.text && new TextEncoder().encode(command.text).length > companionTextLimit) {
        toast.error(t("companion.textLimit"));
        return false;
      }
    }
    inFlight.current.add(id);
    setPending(new Set(inFlight.current));
    try {
      const count = files.length + (command.imageIds?.length ?? 0);
      if (count && (!data.acceptsImages || count > 8 ||
        files.some((file) => !file.type.startsWith("image/") || !file.size) ||
        files.reduce((sum, file) => sum + file.size, 0) > companionImageLimit)) {
        toast.error(t("companion.imagesUnavailable"));
        return false;
      }
      let imageIds = command.imageIds;
      if (files.length) {
        const upload = new FormData();
        files.forEach((file) => upload.append("files", file, file.name));
        const result = await api.postMultipart<UploadFilesResponseDto>("files/upload", upload);
        if (result.files.length !== files.length) throw new Error("Incomplete upload");
        if (!sameRecipient()) {
          toast.error(t("companion.changed"));
          return false;
        }
        imageIds = result.files.map((file) => file.id);
      }
      if (command.action === "compress" && data.compactControl) {
        if (!sameRecipient() || query.isError) {
          toast.error(t("companion.changed"));
          return false;
        }
        const key = JSON.stringify([id, data.identity, data.messages.at(-1)?.id]);
        const operationId = compactAttempt.current?.key === key ? compactAttempt.current.operationId : uuidv4();
        compactAttempt.current = { key, operationId };
        const run = (allowMultiple: boolean) => api.post(path, {
          action: "compress", identity: data.identity, operationId, allowMultiple,
        }, { retry: 0, timeout: false });
        try {
          await run(false);
        } catch (error) {
          if (!(error instanceof ApiError && error.errorCode === "CLI_MULTIPLE_REQUESTS")) throw error;
          if (!sameRecipient() || !window.confirm([error.message, t("conversations.cli.multiple")].join("\n"))) return false;
          await run(true);
        }
        compactAttempt.current = null;
        toast.success(t("conversations.compress.succeeded"));
      } else {
        await api.post(path, { ...command, imageIds, identity: data.identity }, { retry: 0, timeout: false });
      }
      if (command.action === "material") toast.success(t("companion.delivered", { role }));
      if (command.action === "retry") toast.success(t("companion.queued"));
      if (command.action === "hold") toast.success(t("companion.held"));
      if (command.action === "reference") toast.success(t("companion.referenced"));
      if (command.action === "revise") toast.success(t("companion.revising"));
      return true;
    } catch (error) {
      if (isCliControlForbiddenError(error)) {
        toast.error(t("common:cli_control_forbidden"));
      } else if (command.action === "compress" && error instanceof ApiError) {
        if (error.errorCode === "CLI_COMPACT_CANCELLED") toast.info(t("conversations.compress.cancelled"));
        else toast.error(error.message);
        if (error.code < 500) compactAttempt.current = null;
      } else if (error instanceof ApiError && error.code === 409) {
        switch (error.errorCode) {
          case "COMPANION_REFERENCE_TOO_LONG":
            toast.error(t("companion.referenceTooLong"));
            break;
          case "COMPANION_REFERENCE_FULL":
            toast.error(t("companion.referenceFull"));
            break;
          case "COMPANION_INBOX_BLOCKED":
            toast.error(t("companion.inboxBlocked"));
            if (typeof error.details?.blockedBy === "string") locateInboxItem(error.details.blockedBy);
            break;
          case "COMPANION_INBOX_CHANGED":
            toast.error(t("companion.inboxChanged"));
            break;
          case "COMPANION_INBOX_IMAGES":
            toast.error(t("companion.imagesUnavailable"));
            break;
          default:
            toast.error(t(command.action === "continue" ? "companion.continueChanged" : "companion.changed"));
        }
      } else {
        toast.error(t("companion.failed"));
      }
      return false;
    } finally {
      inFlight.current.delete(id);
      setPending(new Set(inFlight.current));
      void cache.invalidateQueries({ queryKey: ["companion", id] });
      void cache.invalidateQueries({ queryKey: ["collaboration", "conversations", id] });
    }
  };

  const reviewCompact = async (summary: string | null) => {
    const state = data?.compression;
    if (!id || !data || !state?.cliOperationId || !sameRecipient()) throw new Error(t("companion.changed"));
    try {
      await api.post(path, {
        action: summary === null ? "cancelCompression" : "reviewCompression",
        operationId: state.cliOperationId, identity: data.identity, startedAt: state.startedAt, text: summary ?? "",
      }, { retry: 0 });
    } catch (error) {
      throw new Error(isCliControlForbiddenError(error) ? t("common:cli_control_forbidden") : t("companion.changed"));
    } finally {
      void cache.invalidateQueries({ queryKey: ["companion", id] });
    }
  };

  const sendDraft = async () => {
    if (!id || !data || data.mode === "SOLO") return;
    const store = useChatInputStore.getState();
    const draft = store.drafts[id];
    if (!draft || (!draft.text.trim() && !draft.parts.length)) return;
    const imageIds: number[] = [];
    for (const part of draft.parts) {
      const image = part.metadata?.fileId;
      if (part.type !== "image" || typeof image !== "number" || !Number.isSafeInteger(image)) {
        toast.error(t("companion.mainFiles"));
        return;
      }
      imageIds.push(image);
    }
    if (!await submit({ action: "material", text: draft.text, imageIds })) return;
    const current = useChatInputStore.getState();
    // Keep edits made during a request, including the main chat's prompt selections.
    if (current.drafts[id] === draft) {
      current.setText(id, "");
      for (let i = draft.parts.length - 1; i >= 0; i--) current.removePartAt(id, i);
    }
    if (sameRecipient()) setOpen(true);
  };

  return { id, path, data, reportsByAnchor, open, setOpen, role, submit, sendDraft, busy, reviewCompact, updatedAt: query.dataUpdatedAt,
    inboxFocus, locateInboxItem, setInboxFocus,
    materialTarget, setMaterialTarget, openMaterials: () => {
      if (!sameRecipient() || !data || data.mode === "SOLO") return;
      setMaterialTarget(data.identity);
      setOpen(true);
    },
    error: query.isError, retry: query.refetch };
}

export type CompanionController = ReturnType<typeof useCompanion>;
