import * as React from "react";
import { useQueryClient } from "@tanstack/react-query";
import { RefreshCw } from "lucide-react";
import { useTranslation } from "react-i18next";
import { useBlocker } from "react-router";
import { toast } from "sonner";
import { v4 as uuidv4 } from "uuid";
import { Button } from "~/components/ui/button";
import {
  parseBoardBridgeMessage,
  type BoardBridgeMessage,
  type BoardMapEditTarget,
  type BoardMapTarget,
  type BoardMode,
  type WebBoardIconsResponse,
  type WebBoardSnapshotDto,
} from "~/lib/board-bridge";
import { boardStamp, boardUrl, type BoardStamp } from "~/lib/board-source";
import { cn } from "~/lib/utils";
import api, { ApiError, onWebAuthRequired, WEB_LOGOUT_EVENT } from "~/services/api";

const BRIDGE_TIMEOUT_MS = 8_000;

export interface BoardRuntimeFrameProps {
  conversationId: string;
  board: WebBoardSnapshotDto;
  mode: BoardMode;
  panelId?: string | null;
  trayView?: string;
  scrollDock?: boolean;
  vars: Record<string, string>;
  labels: Record<string, string>;
  icons: WebBoardIconsResponse | null;
  inlineAssets: Record<string, string> | null;
  frameOwner: string;
  paused?: boolean;
  updating?: boolean;
  readOnly?: boolean;
  pointerBlocked?: boolean;
  pendingFocusEntityId?: string | null;
  onFocusEntityHandled?: () => void;
  pendingMapTarget?: BoardMapTarget | null;
  onMapTargetHandled?: () => void;
  pendingMapEdit?: BoardMapEditTarget | null;
  onMapEditHandled?: () => void;
  onMapEditorChange?: (editor: { back: () => void } | null) => void;
  onEscape?: () => void;
  pendingPanelId?: string | null;
  onPanelIdHandled?: () => void;
  onMessage?: (message: BoardBridgeMessage) => void;
  className?: string;
  title?: string;
}

interface ActiveMapEditor {
  id: string;
  panelId: string;
  source: BoardStamp;
  requestId: string | null;
  confirmedRevisionId: string | null;
}

interface SaveResult {
  editorSessionId: string;
  requestId: string;
  status: string;
  message: string;
}

function MapLeaveGuard({ saving }: { saving: boolean }) {
  const { t } = useTranslation("board");
  const blocker = useBlocker(true);
  React.useEffect(() => {
    if (blocker.state !== "blocked") return;
    if (saving) toast.info(t("labels.saving"));
    if (!saving && window.confirm(t("labels.mapDiscardConfirm"))) blocker.proceed();
    else blocker.reset();
  }, [blocker, saving, t]);

  React.useEffect(() => {
    const onUnload = (event: BeforeUnloadEvent) => {
      event.preventDefault();
      event.returnValue = true;
    };
    window.addEventListener("beforeunload", onUnload);
    return () => window.removeEventListener("beforeunload", onUnload);
  }, []);
  return null;
}

export function BoardRuntimeFrame(props: BoardRuntimeFrameProps) {
  const { board, conversationId, mode, readOnly } = props;
  // The same persistent board can be bound to several chats. Never reuse a privileged
  // document or an editor across chats, boards or a change of viewer.
  const owner = [conversationId, board.id, board.settings.revealHidden, mode, readOnly].join(":");
  return <BoardRuntimeSession key={owner} {...props} />;
}

function BoardRuntimeSession({
  conversationId,
  board,
  mode,
  panelId = null,
  trayView = "auto",
  scrollDock = false,
  vars,
  labels,
  icons,
  inlineAssets,
  frameOwner,
  paused = false,
  updating = false,
  readOnly = false,
  pointerBlocked = false,
  pendingFocusEntityId = null,
  onFocusEntityHandled,
  pendingMapTarget = null,
  onMapTargetHandled,
  pendingMapEdit = null,
  onMapEditHandled,
  onMapEditorChange,
  onEscape,
  pendingPanelId = null,
  onPanelIdHandled,
  onMessage,
  className,
  title,
}: BoardRuntimeFrameProps) {
  const { t } = useTranslation("board");
  const iframeRef = React.useRef<HTMLIFrameElement | null>(null);
  const queryClient = useQueryClient();
  const editor = React.useRef<ActiveMapEditor | null>(null);
  const [editStatus, setEditStatus] = React.useState<"closed" | "open" | "dirty" | "saving">(
    "closed",
  );
  const editorOpen = editStatus !== "closed";
  const editorEnabled = !readOnly && (mode === "focus" || mode === "tray" || mode === "float");
  const [reloadNonce, setReloadNonce] = React.useState(0);
  const [booted, setBooted] = React.useState(false);
  const [timedOut, setTimedOut] = React.useState(false);
  const [authLocked, setAuthLocked] = React.useState(false);
  const [docHidden, setDocHidden] = React.useState(
    () => typeof document !== "undefined" && document.visibilityState === "hidden",
  );

  // One unique instanceId per mounted iframe generation so messages from stale/sibling iframes never cross.
  const instanceId = React.useMemo(() => {
    void reloadNonce;
    return uuidv4();
  }, [reloadNonce]);

  const tokenRef = React.useRef<string>("");
  const previousTokenRef = React.useRef<string>("");
  const lastTokenKeyRef = React.useRef<string>("");
  const sentIconRevisionRef = React.useRef<number>(-1);
  const renderedOnceRef = React.useRef(false);

  // Unmount cleanly if the session expires or user logs out so board data never lingers behind login gate.
  React.useEffect(() => {
    const lock = () => {
      editor.current = null;
      setEditStatus("closed");
      setAuthLocked(true);
    };
    const removeAuth = onWebAuthRequired(lock);
    if (typeof window !== "undefined") {
      window.addEventListener(WEB_LOGOUT_EVENT, lock);
    }
    return () => {
      editor.current = null;
      removeAuth();
      if (typeof window !== "undefined") {
        window.removeEventListener(WEB_LOGOUT_EVENT, lock);
      }
    };
  }, []);

  // Track browser tab visibility to pause ambient animations and CSS timers when hidden.
  React.useEffect(() => {
    if (typeof document === "undefined") return;
    const onVis = () => setDocHidden(document.visibilityState === "hidden");
    document.addEventListener("visibilitychange", onVis);
    return () => document.removeEventListener("visibilitychange", onVis);
  }, []);

  // Reset per-mount handshake refs when remounting iframe.
  React.useEffect(() => {
    setBooted(false);
    setTimedOut(false);
    sentIconRevisionRef.current = -1;
    renderedOnceRef.current = false;
    lastTokenKeyRef.current = "";
    tokenRef.current = "";
    previousTokenRef.current = "";
  }, [instanceId]);

  // Handshake timeout fallback.
  React.useEffect(() => {
    if (booted || authLocked) return;
    const timer = window.setTimeout(() => setTimedOut(true), BRIDGE_TIMEOUT_MS);
    return () => window.clearTimeout(timer);
  }, [booted, authLocked, instanceId]);

  const postCommand = React.useCallback(
    (cmd: Record<string, unknown>) => {
      const win = iframeRef.current?.contentWindow;
      if (!win || typeof window === "undefined") return;
      win.postMessage(
        {
          __rkBoardBridge: "cmd",
          instanceId,
          ...cmd,
        },
        window.location.origin,
      );
    },
    [instanceId],
  );

  React.useEffect(() => {
    if (!editorOpen) return;
    const back = () => postCommand({ op: "handleMapEditorBack" });
    onMapEditorChange?.({ back });
    return () => onMapEditorChange?.(null);
  }, [editorOpen, onMapEditorChange, postCommand]);

  // Key events stay inside the runtime document. Its map editor handles Escape first.
  React.useEffect(() => {
    if (!booted || authLocked || !onEscape) return;
    const frame = iframeRef.current!.contentWindow!;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== "Escape" || event.defaultPrevented || event.isComposing) return;
      event.preventDefault();
      onEscape();
    };
    frame.addEventListener("keydown", onKeyDown);
    return () => frame.removeEventListener("keydown", onKeyDown);
  }, [booted, authLocked, onEscape]);

  const receiveMessage = React.useEffectEvent(
    async (message: BoardBridgeMessage, stale: boolean) => {
      if (message.type === "mapEditorState") {
        if (mode !== "focus" || !board.settings.revealHidden) return;
        if (message.opening) {
          editor.current = {
            id: message.editorSessionId,
            panelId: message.panelId,
            source: boardStamp(board),
            requestId: null,
            confirmedRevisionId: null,
          };
        }
        const active = editor.current;
        if (!active || active.id !== message.editorSessionId || active.panelId !== message.panelId)
          return;
        if (!message.editing) {
          editor.current = null;
          setEditStatus("closed");
        } else {
          active.requestId = message.requestId;
          setEditStatus(message.requestId ? "saving" : message.dirty ? "dirty" : "open");
        }
        return;
      }
      if (message.type !== "mapEditSave" && message.type !== "exportMap") {
        onMessage?.(message);
        return;
      }

      const active = editor.current;
      if (
        stale ||
        !active ||
        active.id !== message.editorSessionId ||
        active.panelId !== message.panelId
      ) {
        if (message.type === "mapEditSave") {
          postCommand({
            op: "onMapSaveResult",
            result: {
              editorSessionId: message.editorSessionId,
              requestId: message.requestId,
              status: "rejected",
              message: t("toast.sourceChanged"),
            },
          });
        }
        return;
      }
      const source = boardStamp(board);
      const url = boardUrl(conversationId) + "/map";
      const changed = active.source.pathFingerprint !== source.pathFingerprint;
      const errorText = (error: unknown) =>
        error instanceof ApiError
          ? error.code === 409
            ? t("toast.sourceChanged")
            : error.message
          : t("toast.actionFailed");
      if (message.type === "exportMap") {
        if (changed) return toast.info(t("toast.sourceChanged"));
        try {
          const { fileName, json } = await api.post<{ fileName: string; json: string }>(
            url,
            { source, event: message.event },
            { retry: 0 },
          );
          if (editor.current !== active) return;
          const link = document.createElement("a");
          link.href = URL.createObjectURL(new Blob([json], { type: "application/json" }));
          link.download = fileName;
          link.click();
          window.setTimeout(() => URL.revokeObjectURL(link.href), 1000);
        } catch (error) {
          toast.error(errorText(error));
        }
        return;
      }
      if (active.requestId !== message.requestId) return;
      active.requestId = null;
      const rejected = (reason: string): SaveResult => ({
        editorSessionId: active.id,
        requestId: message.requestId,
        status: "rejected",
        message: reason,
      });
      let result: SaveResult;
      if (changed || message.event.baseRevisionId !== active.source.revisionId) {
        result = rejected(t("toast.sourceChanged"));
      } else {
        try {
          result = await api.post<SaveResult>(
            url,
            { source, event: message.event, confirmedRevisionId: active.confirmedRevisionId },
            { retry: 0 },
          );
          if (result.editorSessionId !== active.id || result.requestId !== message.requestId) {
            result = rejected(t("toast.sourceChanged"));
          }
          active.confirmedRevisionId = result.status === "conflict" ? source.revisionId : null;
        } catch (error) {
          result = rejected(errorText(error));
        }
      }
      if (editor.current === active) postCommand({ op: "onMapSaveResult", result });
      void queryClient.invalidateQueries({ queryKey: ["board", conversationId] });
    },
  );

  // Receive strictly verified same-origin postMessage events from `web-bridge.js`.
  React.useLayoutEffect(() => {
    if (typeof window === "undefined") return;
    const expectedOrigin = window.location.origin;
    const onWindowMessage = (event: MessageEvent) => {
      const win = iframeRef.current?.contentWindow;
      if (!win || event.source !== win || event.origin !== expectedOrigin) return;
      const data = event.data;
      if (!data || typeof data !== "object" || data.instanceId !== instanceId) return;
      if (data.__rkBoardBridge === "booted") {
        setBooted(true);
        setTimedOut(false);
        return;
      }
      if (data.__rkBoardBridge === "event") {
        if (readOnly) return;
        if (typeof data.token !== "string" || !data.token || typeof data.json !== "string") return;
        const stale = data.token !== tokenRef.current;
        if (stale && data.token !== previousTokenRef.current) return;
        const parsed = parseBoardBridgeMessage(data.json);
        // A revision notification can arrive between the draft status and the save event.
        // Release that request without ever applying a stale action to the new revision.
        if (!parsed) return;
        if (
          stale &&
          parsed.type !== "mapEditSave" &&
          !(parsed.type === "mapEditorState" && !parsed.opening)
        )
          return;
        void receiveMessage(parsed, stale);
      }
    };
    window.addEventListener("message", onWindowMessage);
    return () => window.removeEventListener("message", onWindowMessage);
  }, [instanceId, readOnly]);

  // Sync icon packs before/with render whenever icon revision advances.
  React.useEffect(() => {
    if (!booted || !icons) return;
    if (sentIconRevisionRef.current === icons.revision) return;
    sentIconRevisionRef.current = icons.revision;
    postCommand({ op: "loadIcons", packs: icons.packs });
  }, [booted, icons, postCommand]);

  // Rotate runtime token on trust-boundary changes and push updated board payload.
  const tokenKey = `${conversationId}|${board.id}|${board.pathFingerprint}|${board.revisionId ?? ""}|${board.settings.revealHidden ? 1 : 0}|${board.settings.allowSend ? 1 : 0}`;
  const effectivePaused = paused || docHidden;
  const ready = booted && inlineAssets !== null;

  React.useLayoutEffect(() => {
    if (!ready) return;
    if (!readOnly && lastTokenKeyRef.current !== tokenKey) {
      lastTokenKeyRef.current = tokenKey;
      previousTokenRef.current = tokenRef.current;
      tokenRef.current = uuidv4();
    }
    const assetBase = `/api/conversations/${encodeURIComponent(conversationId)}/board/assets/`;
    const assetQuery = `?boardId=${encodeURIComponent(board.id)}`;
    const payload: Record<string, unknown> = {
      ...board.payload,
      mode,
      panelId: panelId ?? null,
      trayView,
      scrollDock,
      vars,
      labels,
      frameOwner,
      webHost: true,
      canEditField: !readOnly && mode === "focus",
      assetBase,
      assetQuery,
      inlineAssets,
      paused: effectivePaused,
    };
    if (!readOnly && tokenRef.current) {
      payload.token = tokenRef.current;
    }
    // Ensure icon packs are delivered before render if loaded simultaneously.
    if (icons && sentIconRevisionRef.current !== icons.revision) {
      sentIconRevisionRef.current = icons.revision;
      postCommand({ op: "loadIcons", packs: icons.packs });
    }
    postCommand({ op: "render", payload });
    renderedOnceRef.current = true;
  }, [
    ready,
    board.id,
    board.payload,
    conversationId,
    effectivePaused,
    frameOwner,
    icons,
    inlineAssets,
    labels,
    mode,
    panelId,
    postCommand,
    readOnly,
    scrollDock,
    tokenKey,
    trayView,
    vars,
  ]);

  // Sync paused state cleanly without forcing full payload re-render.
  React.useEffect(() => {
    if (!ready || !renderedOnceRef.current) return;
    postCommand({ op: "setPaused", value: effectivePaused });
  }, [ready, effectivePaused, postCommand]);

  // Sync steward updating indicator.
  React.useEffect(() => {
    if (!ready || !renderedOnceRef.current) return;
    postCommand({ op: "setUpdating", value: updating });
  }, [ready, updating, postCommand]);

  // Imperative commands: focus entity, open map target, show specific panel.
  React.useEffect(() => {
    if (!ready || !renderedOnceRef.current || !pendingFocusEntityId) return;
    postCommand({ op: "focusEntity", entityId: pendingFocusEntityId });
    onFocusEntityHandled?.();
  }, [ready, pendingFocusEntityId, onFocusEntityHandled, postCommand]);

  React.useEffect(() => {
    if (!ready || !renderedOnceRef.current || !pendingMapTarget) return;
    if (mode === "float" && pendingMapTarget.panelId && pendingMapTarget.panelId !== panelId) {
      return;
    }
    postCommand({
      op: "openMapTarget",
      panelId: pendingMapTarget.panelId ?? "",
      layerId: pendingMapTarget.layerId,
    });
    onMapTargetHandled?.();
  }, [ready, mode, panelId, pendingMapTarget, onMapTargetHandled, postCommand]);

  React.useEffect(() => {
    if (!ready || !renderedOnceRef.current || !pendingPanelId) return;
    postCommand({ op: "showPanel", panelId: pendingPanelId });
    onPanelIdHandled?.();
  }, [ready, pendingPanelId, onPanelIdHandled, postCommand]);

  React.useEffect(() => {
    if (!ready || !pendingMapEdit || mode !== "focus" || readOnly) return;
    postCommand({ op: "startMapEdit", ...pendingMapEdit });
    onMapEditHandled?.();
  }, [ready, pendingMapEdit, onMapEditHandled, mode, readOnly, postCommand]);

  if (authLocked) return null;

  const src = `/api/board/runtime/${editorEnabled ? "editor" : "index"}.html#instance=${encodeURIComponent(instanceId)}`;

  return (
    <div className={cn("relative h-full w-full overflow-hidden", className)}>
      {(editStatus === "dirty" || editStatus === "saving") && (
        <MapLeaveGuard saving={editStatus === "saving"} />
      )}
      <iframe
        key={instanceId}
        ref={iframeRef}
        src={src}
        title={title ?? board.name}
        className={cn(
          "block h-full w-full border-0 bg-transparent",
          pointerBlocked && "pointer-events-none select-none",
        )}
        referrerPolicy="no-referrer"
      />
      {timedOut && !booted && (
        <div className="absolute inset-0 flex flex-col items-center justify-center gap-2 bg-background/90 p-4 text-center text-xs text-muted-foreground">
          <p>{t("banner.runtimeTimeout")}</p>
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => setReloadNonce((n) => n + 1)}
          >
            <RefreshCw className="mr-1.5 size-3.5" />
            {t("banner.retry")}
          </Button>
        </div>
      )}
    </div>
  );
}
