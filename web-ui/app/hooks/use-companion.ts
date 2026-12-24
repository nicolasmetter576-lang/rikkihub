import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { v4 as uuidv4, v5 as uuidv5 } from "uuid";
import { useCollaboration, type CollaborationMode } from "~/hooks/use-collaboration";
import { hasLoadedCapability } from "~/lib/runtime-capabilities";
import api, { ApiError } from "~/services/api";
import { useChatInputStore, useSettingsStore } from "~/stores";
import type { CompressStateDto, UploadFilesResponseDto } from "~/types";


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
  draftOwner?: string;
  branch?: string;
  workspaceId?: string | null;
  workspaceRoot?: string;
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
    taskId?: string | null;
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
    contacts?: { position: number; action: string; text: string | null; event: string | null; error: string | null }[];
    text: string;
    hasFullText?: boolean;
    turnSeq?: number | null;
    continued?: boolean;
    images: number;
    createdAt: number;
    tasks: { name: string; status: string | null; summary: string | null; runId: string | null }[];
  }[];
  hasOlder: boolean;
  checkpoints?: number[];
  inbox: {
    id: string;
    text: string;
    hasFullText?: boolean;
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

// Keep all sequence numbers in the paging state. The final part owns the images
// and can still open the original if older parts lie outside the current page.
export function companionHistoryRows(rows: CompanionSnapshot["messages"]) {
  const visible: CompanionSnapshot["messages"] = [];
  let previous = -1;
  for (const row of rows) {
    if (row.kind === "USER") {
      const first = visible[previous];
      if (row.continued && row.turnSeq != null && first?.turnSeq === row.turnSeq && first.source === row.source) {
        visible[previous] = { ...row, text: first.text, hasFullText: true };
        continue;
      }
      previous = visible.length;
    }
    visible.push(row);
  }
  return visible;
}

interface UploadBlock {
  id: string;
  bytes: number;
  sha256: string;
}

interface Transfer {
  recipient: string;
  done: number;
  total: number;
  controller: AbortController;
}

export async function stageCompanionUpload(path: string, operation: string, inputs: Blob[],
  transfer: Transfer, show: (transfer: Transfer) => void) {
  const url = `${path}/incoming/${operation}`;
  const options = { headers: { "X-Recipient": transfer.recipient }, signal: transfer.controller.signal, retry: 0 };
  const state = await api.get<{ received: boolean; blocks: UploadBlock[] }>(url, { ...options, cache: "no-store" });
  if (state.received) return null;
  const known = new Map(state.blocks.map(block => [block.id, block]));
  const items: UploadBlock[][] = [];
  let done = 0;
  const width = 256 * 1024;
  for (const file of inputs) {
    const item: UploadBlock[] = [];
    for (let offset = 0; offset < file.size; offset += width) {
      options.signal.throwIfAborted();
      const part = file.slice(offset, offset + width);
      const bytes = await part.arrayBuffer();
      const id = uuidv5(new Uint8Array(bytes), operation);
      let block = known.get(id);
      if (!block || block.bytes !== part.size) {
        block = await api.putBinary<UploadBlock>(`${url}/${id}`, part, options);
        known.set(id, block);
      }
      if (block.id !== id || block.bytes !== part.size) throw new Error("Incomplete upload");
      if (globalThis.crypto?.subtle) {
        const digest = await crypto.subtle.digest("SHA-256", bytes);
        if (Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, "0")).join("") !== block.sha256) {
          throw new Error("Mismatched upload block");
        }
      }
      item.push(block);
      done += part.size;
      show({ ...transfer, done });
    }
    items.push(item);
  }
  const [text, ...images] = items;
  return { text, images };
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
  documentIds?: number[];
  operationId?: string;
  selected?: number[];
  startedAt?: number;
  anchor?: string;
  taskId?: string;
  synchronous?: boolean;
  seq?: number;
}

export function useCompanion(id: string | undefined, anchor?: string, generating = false, mainKey = id) {
  const { t } = useTranslation("page");
  const cache = useQueryClient();
  const companionEnabled = useSettingsStore((state) => hasLoadedCapability(state.settings, "companion"));
  const collaboration = useCollaboration("conversations", companionEnabled ? id : undefined);
  const [opened, setOpened] = React.useState<string>();
  const [materialTarget, setMaterialTarget] = React.useState<string>();
  const open = companionEnabled && !!id && opened === id;
  const path = `conversations/${id}/companion`;
  const query = useQuery({
    queryKey: ["companion", id, collaboration.data?.effective, collaboration.data?.boardId, open],
    queryFn: ({ signal }) => api.get<CompanionSnapshot>(open ? `${path}?previews=true` : `${path}?summary=true`, { signal }),
    gcTime: open ? 0 : undefined,
    enabled: companionEnabled && !!id && !!collaboration.data,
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
    if (companionEnabled && id && collaboration.data && previous.id === id && (anchor !== previous.anchor || generating !== previous.generating)) {
      void refresh();
    }
  }, [companionEnabled, id, anchor, generating, refresh, collaboration.data]);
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
  const panelTitle = data?.mode === "SOLO" ? t(data.board ? "companion.maintainBoard" : "companion.createBoard") : role;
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
  const [transfer, showTransfer] = React.useState<Transfer>();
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
    }
    inFlight.current.add(id);
    setPending(new Set(inFlight.current));
    let uploading: Transfer | undefined;
    try {
      const count = files.length + (command.imageIds?.length ?? 0);
      if (count && (!data.acceptsImages || files.some((file) => !file.type.startsWith("image/") || !file.size))) {
        toast.error(t("companion.imagesUnavailable"));
        return false;
      }
      const outgoing = command.action === "material" || command.action === "message";
      const operation = outgoing ? command.operationId ?? uuidv4() : undefined;
      const body = new Blob([command.text ?? ""]);
      const total = files.reduce((sum, file) => sum + file.size, body.size);
      let staged: Awaited<ReturnType<typeof stageCompanionUpload>> | undefined;
      let imageIds = command.imageIds;
      if (operation && total > 512 * 1024) {
        uploading = { recipient: data.identity, total, done: 0, controller: new AbortController() };
        showTransfer(uploading);
        staged = await stageCompanionUpload(path, operation, [body, ...files], uploading, showTransfer);
        uploading.controller.signal.throwIfAborted();
        showTransfer(undefined);
        if (!sameRecipient()) {
          toast.error(t("companion.changed"));
          return false;
        }
      } else if (files.length) {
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
      } else if (staged !== null) {
        await api.post(path, { ...command, ...(operation && { operationId: operation }), imageIds,
          ...(staged && { upload: staged, text: "" }), identity: data.identity, branch: data.branch }, { retry: 0, timeout: false });
      }
      if (command.action === "material") toast.success(t("companion.delivered", { role }));
      if (command.action === "retry") toast.success(t("companion.queued"));
      if (command.action === "hold") toast.success(t("companion.held"));
      if (command.action === "reference") toast.success(t("companion.referenced"));
      if (command.action === "revise") toast.success(t("companion.revising"));
      return true;
    } catch (error) {
      if (uploading?.controller.signal.aborted) {
        toast.info(t("companion.uploadPaused"));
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
      if (uploading) showTransfer(current => current?.controller === uploading?.controller ? undefined : current);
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
    } catch {
      throw new Error(t("companion.changed"));
    } finally {
      void cache.invalidateQueries({ queryKey: ["companion", id] });
    }
  };

  const sendDraft = async () => {
    if (!id || !mainKey || !data || data.mode === "SOLO") return;
    const store = useChatInputStore.getState();
    const draft = store.drafts[mainKey];
    if (!draft || (!draft.text.trim() && !draft.parts.length)) return;
    const imageIds: number[] = [];
    const documentIds: number[] = [];
    const sent = new Set<typeof draft.parts[number]>();
    for (const part of draft.parts) {
      const image = part.metadata?.fileId;
      if (typeof image !== "number" || !Number.isSafeInteger(image)) continue;
      if (part.type === "image" && data.acceptsImages) imageIds.push(image);
      else if (part.type === "document") documentIds.push(image);
      else continue;
      sent.add(part);
    }
    if (!draft.text.trim() && !sent.size) {
      toast.error(t("companion.mainFiles"));
      return;
    }
    if (sent.size !== draft.parts.length && !window.confirm(t("companion.partialConfirm"))) return;
    const key = uuidv5(JSON.stringify([data.draftOwner ?? data.identity, draft.text, imageIds, documentIds]), id);
    const operationId = draft.materialAttempt?.key === key ? draft.materialAttempt.operation : uuidv4();
    useChatInputStore.setState(({ drafts }) => ({
      drafts: { ...drafts, [mainKey]: { ...draft, materialAttempt: { key, operation: operationId } } },
    }));
    if (!await submit({ action: "material", text: draft.text, imageIds, documentIds, operationId })) return;
    const current = useChatInputStore.getState();
    const latest = current.drafts[mainKey];
    if (latest) {
      if (latest.materialAttempt?.operation === operationId) {
        useChatInputStore.setState(({ drafts }) => ({
          drafts: { ...drafts, [mainKey]: { ...latest, materialAttempt: undefined } },
        }));
      }
      if (latest.text.startsWith(draft.text)) current.setText(mainKey, latest.text.slice(draft.text.length));
      for (let i = latest.parts.length - 1; i >= 0; i--) if (sent.has(latest.parts[i])) current.removePartAt(mainKey, i);
    }
    if (sameRecipient()) setOpen(true);
  };

  return { id, path, data, reportsByAnchor, open, setOpen, role, panelTitle, submit, sendDraft, busy, reviewCompact, updatedAt: query.dataUpdatedAt,
    transfer: transfer?.recipient === data?.identity ? transfer : undefined,
    inboxFocus, locateInboxItem, setInboxFocus,
    materialTarget, setMaterialTarget, openMaterials: () => {
      if (!sameRecipient() || !data || data.mode === "SOLO") return;
      setMaterialTarget(data.identity);
      setOpen(true);
    },
    error: query.isError, retry: query.refetch };
}

export type CompanionController = ReturnType<typeof useCompanion>;
