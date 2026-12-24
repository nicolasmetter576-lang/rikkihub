import * as React from "react";
import { createLongPress } from "@overlay/lib/long-press";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { v4 as uuid } from "uuid";
import { hasCapability, hasLoadedCapability } from "~/lib/runtime-capabilities";
import api, { ApiError } from "~/services/api";
import { EVENT_WORK_CHANGED, subscribeToEvent } from "~/services/events";
import { useSettingsStore } from "~/stores";

export type WorkStatus = "QUEUED" | "RUNNING" | "SLEEPING" | "PAUSED" | "STOPPING" | "STOPPED"
  | "COMPLETED" | "FAILED" | "INTERRUPTED" | "UNKNOWN";
export type WorkAction = "STOP" | "STOP_TREE" | "PAUSE" | "RESUME" | "WAKE" | "DETACH" | "RETRY";
type Stage = "PENDING" | "CLAIMED" | "SENT" | "RECEIVED" | "AWAKE" | "PROCESSED" | "FAILED" | "UNKNOWN" | "DISCARDED";

export interface WorkTask {
  id: string;
  conversationId: string;
  anchor: string;
  role: string;
  label: string;
  backend: string;
  status: WorkStatus;
  attempt: number;
  revision: number;
  createdAt: number;
  updatedAt: number;
  parentId: string | null;
  controlParentId: string | null;
  waitIds: string[];
  waitAny: boolean;
  questionId: string | null;
  independent: boolean;
  autoWake: boolean;
  pauseRequested: boolean;
  resumeStatus: WorkStatus | null;
  error: string | null;
  inputId: string;
  resultId: string | null;
  draftId: string | null;
  actions: WorkAction[];
  deferred?: boolean;
  questionTarget?: string | null;
  recoveryEvidence?: string | null;
}

export interface WorkVersion {
  id: string;
  documentId: string;
  version: number;
  label: string;
  taskId: string | null;
  conversationId: string;
  kind: "INPUT" | "DOCUMENT" | "MESSAGE" | "DRAFT";
  sha256: string;
  bytes: number;
  createdAt: number;
  previousId: string | null;
}

export interface WorkDiagnosis {
  attempt: number;
  revision: number;
  fact: "EXECUTION" | "SAVE" | "FILE" | "UNSENT" | "RECEIPT" | "WAKE" | "PROCESSING"
    | "INTERRUPTED" | "UNCONFIRMED" | "OPERATION";
  cause: "TARGET" | "ACCESS" | "INPUT" | "LIMIT" | "STORAGE" | "CONNECTIVITY" | "SERVER"
    | "RATE" | "PROCESS" | "TIMEOUT" | "HANDOFF" | "UNKNOWN";
  next: "PUBLISH" | "KEEP" | "REDIRECT" | "DELIVER" | "CONTINUE" | "RESTART" | "VERIFY" | "APPROVAL" | "WAIT" | "RESUME";
  code: string | null;
  evidenceAt: number;
}

export function retryLabel(task: WorkTask, diagnosis?: WorkDiagnosis | null) {
  if (!task.actions.includes("RETRY") || diagnosis?.attempt !== task.attempt || diagnosis.revision !== task.revision) {
    return null;
  }
  switch (diagnosis.next) {
    case "PUBLISH": return "retrySave";
    case "REDIRECT": return "redirectDelivery";
    case "DELIVER": return "retryDelivery";
    case "CONTINUE": return "retryProcessing";
    case "RESTART": return "actions.RETRY";
    default: return null;
  }
}

export type Resolution = "HOLD" | "SKIP" | "ALREADY_DONE" | "REPEAT";

export interface WorkReview {
  key: string;
  issues: { id: string; attempt: number; name: string; code: string | null; at: number; contact: boolean;
    target: string | null; preview: string | null; canRepeat: boolean; received?: boolean;
    stableId?: string | null; missingRequest?: boolean; kind?: WorkDetail["deliveries"][number]["kind"] | null }[];
  request?: string | null;
  excerpts?: Record<string, string>;
  draftBytes?: number | null;
  reason?: "CHAT" | "BRANCH" | "ROLE" | "DIRECTORY" | "MODEL" | "GRANT" | "HISTORY" | "LEGACY" | null;
  saved: WorkVersion[];
  newTask: boolean;
  recordOnly?: boolean;
  requireVersion?: boolean;
  recipients: Record<string, string>;
}

export interface WorkDeliveryItem {
  key: string;
  eventId?: string | null;
  versionId: string;
  label: string;
  attempt: number;
  kind: string;
  incoming: boolean;
  senderId?: string | null;
  targetId: string;
  submitted: "submitted" | "reference" | "pending" | "failed" | "discarded" | "unknown" | (string & {});
  delivered: "full" | "partial" | "missing" | "reference" | "unknown" | (string & {});
  executed: "processed" | "running" | "received" | "sent" | "pending" | "failed" | "stopped" | "discarded" | "unknown" | (string & {});
  retainedBytes?: number | null;
  totalBytes: number;
  missingStartBytes?: number | null;
  missingRanges?: Array<{ start: number; end: number }>;
  hasEvidence: boolean;
  discarded?: boolean;
}

export interface WorkSupplementTarget {
  mode:
    | "task_draft"
    | "main_chat_draft"
    | "blocked_redirected"
    | "blocked_revoked"
    | "blocked_target_missing"
    | "blocked_unconfirmed"
    | (string & {});
  conversationId?: string | null;
  conversationTitle?: string | null;
}

export interface WorkDetail {
  review?: WorkReview | null;
  diagnosis: WorkDiagnosis | null;
  files: WorkVersion[];
  deliveryItems?: WorkDeliveryItem[];
  supplement?: WorkSupplementTarget | null;
  attempts: {
    attempt: number; status: WorkStatus; startedAt: number; finishedAt: number | null;
    waitIds: string[]; steps: number; tokens: number | null; cost: number | null; error: string | null;
  }[];
  operations: {
    attempt: number; name: string; stage: Stage; createdAt: number;
    updatedAt: number; scope: string; error: string | null;
  }[];
  deliveries: {
    id: string; senderId: string | null; targetId: string;
    kind: "RESULT" | "MESSAGE" | "QUESTION" | "REPLY" | "WAKE" | "INSTRUCTION";
    stage: Stage; versionId: string | null; questionId: string | null; wake: boolean;
    attempt: number | null; error: string | null; createdAt: number; updatedAt: number;
    coverage: "FULL" | "PARTIAL" | "UNKNOWN" | "REFERENCE" | "UNAVAILABLE";
    sentBytes: number | null; sentAt: number | null; receivedAt: number | null;
    awakenedAt: number | null; processedAt: number | null;
  }[];
}

export type WorkTab = "current" | "active" | "recovery" | "documents" | "questions";

export function failedStage(event: Pick<WorkDetail["deliveries"][number], "stage" | "awakenedAt" | "receivedAt" | "sentAt">) {
  if (event.stage === "UNKNOWN") return "uncertain";
  if (event.stage !== "FAILED") return null;
  if (event.awakenedAt != null) return "processingFailed";
  if (event.receivedAt != null) return "wakeFailed";
  if (event.sentAt != null) return "unconfirmed";
  return "unsent";
}

export function taskRows(tasks: WorkTask[]) {
  const ids = new Set(tasks.map(task => task.id));
  const children = new Map<string, WorkTask[]>();
  const roots: WorkTask[] = [];
  for (const task of tasks) {
    if (task.controlParentId && ids.has(task.controlParentId)) {
      const group = children.get(task.controlParentId);
      if (group) group.push(task); else children.set(task.controlParentId, [task]);
    } else roots.push(task);
  }
  const stack = roots.sort((a, b) => a.createdAt - b.createdAt).map(task => ({ task, depth: 0 }));
  const rows: typeof stack = [];
  while (stack.length) {
    const row = stack.pop()!;
    rows.push(row);
    for (const child of children.get(row.task.id) ?? []) stack.push({ task: child, depth: row.depth + 1 });
  }
  return rows;
}

export function recoveryKey(task: WorkTask) {
  return [task.id, task.attempt, task.revision, task.recoveryEvidence].join("/");
}

export function currentMain(tasks: WorkTask[], id?: string) {
  const running = tasks.filter(task => task.role === "main" && task.conversationId === id && task.status === "RUNNING");
  return running.length === 1 ? running[0] : undefined;
}

export function controlRequest(task: WorkTask, action: WorkAction, operationId: string, preview?: WorkTask[]) {
  return {
    operationId, action, attempt: task.attempt, revision: task.revision,
    scope: action === "STOP_TREE" && preview
      ? Object.fromEntries(preview.map(member => [member.id, member.revision]))
      : undefined,
  };
}

export async function readWorkVersion(id: string, signal: AbortSignal) {
  const path = `work/versions/${id}`;
  const version = await api.get<WorkVersion>(path, { signal, cache: "no-store" });
  const bytes = await api.getBytes(`${path}/content`, { signal, cache: "no-store", retry: 0, timeout: false });
  if (version.id !== id || version.bytes !== bytes.byteLength) throw new Error("Document incomplete");
  if (globalThis.crypto?.subtle) {
    const checksum = await crypto.subtle.digest("SHA-256", bytes);
    const hex = Array.from(new Uint8Array(checksum), b => b.toString(16).padStart(2, "0")).join("");
    if (hex !== version.sha256) throw new Error("Document changed");
  }
  return { version, text: new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(bytes) };
}

// Bind a hold to the task shown at pointer-down. A new reply may replace it before release.
export function useStopPress(key: string | undefined, click: () => void, tree?: () => void) {
  const press = React.useRef<ReturnType<typeof createLongPress> | undefined>(undefined);
  const leaf = React.useRef<{ key: string; x: number; y: number; click: () => void } | null>(null);
  React.useLayoutEffect(() => () => {
    press.current?.cancel();
    leaf.current = null;
  }, [key]);
  return {
    onPointerDown(event: React.PointerEvent<HTMLButtonElement>) {
      press.current?.cancel();
      press.current = undefined;
      leaf.current = null;
      if (!key || event.button !== 0) return;
      event.currentTarget.setPointerCapture(event.pointerId);
      if (!tree) {
        leaf.current = { key, x: event.clientX, y: event.clientY, click };
        return;
      }
      press.current = createLongPress(() => ({ onClick: click, onLongPress: tree }));
      press.current.down(event);
    },
    onPointerMove(event: React.PointerEvent) {
      if (!key || !leaf.current && !press.current) return;
      const box = event.currentTarget.getBoundingClientRect();
      if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) {
        press.current?.cancel();
        leaf.current = null;
        return;
      }
      press.current?.move(event);
      const active = leaf.current;
      if (active && Math.hypot(event.clientX - active.x, event.clientY - active.y) > 8) leaf.current = null;
    },
    onPointerUp() {
      const active = leaf.current;
      leaf.current = null;
      if (active && active.key === key) active.click();
      else press.current?.up();
    },
    onPointerCancel() { leaf.current = null; press.current?.cancel(); },
    onLostPointerCapture() { leaf.current = null; press.current?.cancel(); },
    onClick(event: React.MouseEvent) {
      if (!key || event.detail === 0) click();
    },
    onContextMenu(event: React.MouseEvent) {
      if (!tree || !key) return;
      event.preventDefault();
      press.current?.cancel();
      if (event.button === 2 || event.detail === 0) tree();
    },
  };
}

export function useWork(conversationId?: string) {
  const { t } = useTranslation("page", { keyPrefix: "work" });
  const cache = useQueryClient();
  const workSupported = useSettingsStore((state) => hasCapability(state.settings, "work"));
  const workQueryEnabled = useSettingsStore((state) => hasLoadedCapability(state.settings, "work"));
  const [tab, setTab] = React.useState<WorkTab>();
  const [selected, setSelected] = React.useState<WorkTask>();
  const [preview, setPreview] = React.useState<WorkTask[]>();
  const [pending, setPending] = React.useState(false);
  const [failure, setFailure] = React.useState<{ message: string; error: unknown }>();
  const inFlight = React.useRef(false);
  const [deferred, setDeferred] = React.useState(() => new Set<string>());
  const observed = React.useRef(new Map<string, string>());
  const [selection, setChosen] = React.useState<WorkTask[]>([]);
  const refresh = React.useCallback(() => {
    void cache.invalidateQueries({ queryKey: ["work"] });
  }, [cache]);
  React.useEffect(
    () => (workQueryEnabled ? subscribeToEvent(EVENT_WORK_CHANGED, refresh) : undefined),
    [workQueryEnabled, refresh],
  );

  const active = useQuery({
    queryKey: ["work", "active"],
    queryFn: ({ signal }) => api.get<WorkTask[]>("work", { signal, cache: "no-store", retry: 0 }),
    enabled: workQueryEnabled,
    retry: false, gcTime: 0,
  });
  const denied = active.error instanceof ApiError && [401, 403, 404].includes(active.error.code);
  const allowed = workSupported && !denied && !!active.data;
  const available = workSupported && !denied && (active.isFetched || active.isPaused);
  const live = allowed ? active.data! : [];
  const scope = selected?.conversationId ?? conversationId;
  const history = useQuery({
    queryKey: ["work", "history", scope],
    queryFn: ({ signal }) => api.get<WorkTask[]>(`work?conversationId=${scope}`, { signal, cache: "no-store", retry: 0 }),
    enabled: workQueryEnabled && available && !!scope && (!!selected || tab === "current"),
    retry: false, gcTime: 0,
  });
  const tasks = history.error instanceof ApiError && [401, 403].includes(history.error.code) ? [] : history.data ?? [];
  const focused = selected && tasks.find(task => task.id === selected.id);
  const recovery = live.filter(task => task.status === "INTERRUPTED" || task.status === "UNKNOWN");
  const chosen = selection.filter(item => recovery.some(task =>
    task.actions.includes("RESUME") && recoveryKey(task) === recoveryKey(item)));
  const here = live.filter(task => task.conversationId === conversationId && !task.deferred);
  const main = currentMain(here, conversationId);

  const open = (view?: WorkTab) => {
    setTab(view);
    setSelected(undefined);
    setPreview(undefined);
  };

  const inspect = (task: WorkTask) => {
    open(task.conversationId === conversationId ? "current" : "active");
    setSelected(task);
  };

  React.useEffect(() => {
    if (!tab && recovery.some(task => !task.deferred && task.resumeStatus !== "STOPPING" && !deferred.has(recoveryKey(task)))) setTab("recovery");
  }, [tab, recovery, deferred]);

  const report = (error: unknown, previewOnly = false) => {
    const code = error instanceof ApiError ? error.code : undefined;
    const message = t(code === 409 ? "conflict" : previewOnly ? "notSent"
      : code && code >= 400 && code < 500 && code !== 408 ? "rejected" : "failed");
    setFailure({ message, error });
    toast.error(message);
  };

  const close = () => {
    setChosen([]);
    if (tab === "recovery") {
      const outstanding = recovery.filter(row => !row.deferred && row.resumeStatus !== "STOPPING");
      setDeferred(previous => new Set([...previous, ...outstanding.map(recoveryKey)]));
      for (const task of outstanding) {
        const evidence = observed.current.get(task.id) ?? task.recoveryEvidence;
        if (!evidence) continue;
        void api.post("work/tasks/" + task.id + "/defer", {
          attempt: task.attempt, revision: task.revision, evidence,
        }, { retry: 0 }).then(() => cache.invalidateQueries({ queryKey: ["work"] }), report).finally(() => {
          setDeferred(previous => {
            const next = new Set(previous);
            next.delete(recoveryKey(task));
            return next;
          });
        });
      }
    }
    open();
  };

  const execute = async (action: () => Promise<void>, onError: (error: unknown) => void = report) => {
    if (inFlight.current) return false;
    inFlight.current = true;
    setPending(true);
    setFailure(undefined);
    try {
      await action();
      return true;
    } catch (error) {
      onError(error);
      return false;
    } finally {
      inFlight.current = false;
      setPending(false);
      refresh();
    }
  };

  const inspectTree = async (task: WorkTask) => {
    await execute(async () => {
      const tree = await api.get<WorkTask[]>(`work/tasks/${task.id}/tree`, { cache: "no-store", retry: 0 });
      if (!tree.some(item => item.id !== task.id && item.actions.includes("STOP"))
        || tree[0].id !== task.id || tree[0].attempt !== task.attempt) {
        throw new ApiError("Task changed", 409);
      }
      setPreview(tree);
    }, error => report(error, true));
  };

  const control = async (task: WorkTask, action: WorkAction, tree?: WorkTask[], diagnosis?: WorkDiagnosis) => {
    if (action === "STOP_TREE" && !tree) {
      await inspectTree(task);
      return;
    }
    if (action === "RETRY") {
      if (!diagnosis || !retryLabel(task, diagnosis)) return;
      const confirmation = [
        t(`diagnosis.factText.${diagnosis.fact}`), t(`diagnosis.causeText.${diagnosis.cause}`),
        t(`diagnosis.nextText.${diagnosis.next}`), t("diagnosis.confirm"),
      ].join("\n");
      if (!window.confirm(confirmation)) return;
    }
    if (action === "DETACH" && !window.confirm(t("confirmDetach"))) return;
    let changed = false;
    await execute(async () => {
      await api.post(`work/tasks/${task.id}/control`, {
        ...controlRequest(task, action, uuid(), tree),
        ...(action === "RESUME" && task.recoveryEvidence && { evidence: task.recoveryEvidence }),
        ...(action === "RETRY" && diagnosis?.next === "REDIRECT" && { redirect: true }),
      },
        { retry: 0, timeout: false });
    }, error => {
      changed = error instanceof ApiError && error.code === 409;
      report(error);
    });
    if (tree) {
      setPreview(undefined);
      if (changed) await inspectTree(task);
    }
  };

  const resumeSelected = async () => {
    setChosen([]);
    for (const task of chosen) await control(task, "RESUME");
  };

  const instruct = async (task: WorkTask, text: string, question: string | null, operationId: string) => execute(async () => {
    await api.post("work/tasks/" + task.id + "/instruct", {
      attempt: task.attempt, revision: task.revision, operationId, text,
      action: question ? "REPLY" : "INSTRUCTION", question,
    }, { retry: 0, timeout: false });
    toast.success(t("queued"));
  });

  const resolve = (task: WorkTask, review: WorkReview, choices: Record<string, Resolution>,
    operationId: string, version?: string, recipient?: string) => execute(async () => {
    await api.post("work/tasks/" + task.id + "/resolve", {
      attempt: task.attempt, revision: task.revision,
      decision: { key: review.key, operationId, choices, newTask: review.newTask, version, recipient },
    }, { retry: 0, timeout: false });
    toast.success(t(review.recordOnly ? "resolved" : "queued"));
  });

  return {
    tab, open, close, inspect, resolve, observed, selected, setSelected, focused, conversationId, tasks, main, here, live, recovery,
    chosen, setChosen, resumeSelected, preview, setPreview, inspectTree, control, execute, pending, instruct, allowed, refresh,
    available, loading: history.isFetching, error: history.error,
    activeError: active.error, offline: active.isPaused, failure, clearFailure: () => setFailure(undefined),
  };
}

export type WorkController = ReturnType<typeof useWork>;

export const WorkContactContext = React.createContext<Pick<WorkController, "live" | "tasks" | "inspect" | "open" | "conversationId"> | null>(null);
