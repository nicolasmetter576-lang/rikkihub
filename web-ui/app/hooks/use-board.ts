import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { ensureI18nNamespaces } from "~/i18n";
import type { BoardManagementDraft } from "~/components/board/board-management";
import { useTheme } from "~/components/theme-provider";
import {
  arrayBufferToBase64,
  boardAssetMime,
  BoardFrameOwnerTracker,
  BoardInlineAssetCache,
  dockEligiblePanels,
  hasCustomDockContent,
  isSafeExternalUrl,
  isSafeLightboxSrc,
  resolveEntityChildMapTarget,
  type BoardBridgeMessage,
  type BoardLightboxRequest,
  type BoardMapTarget,
  type BoardMode,
  type BoardPaneMode,
  type WebBoardActionResponse,
  type WebBoardEnvelope,
  type WebBoardIconsResponse,
  type WebBoardSnapshotDto,
} from "~/lib/board-bridge";
import {
  readHostBoardBaseVars,
  resolveBoardThemeVars,
  type BoardThemeMode,
  type ResolvedBoardThemeVars,
} from "~/lib/board-theme";
import { hasCapability, hasLoadedCapability } from "~/lib/runtime-capabilities";
import api, { ApiError, onWebAuthRequired, WEB_LOGOUT_EVENT } from "~/services/api";
import { EVENT_BOARD_CHANGED, subscribeToEvent, type BoardChangedEvent } from "~/services/events";
import { useSettingsStore } from "~/stores";

const BOARD_LABEL_KEYS = [
  "empty",
  "pin",
  "expand",
  "component",
  "free",
  "details",
  "secretLabel",
  "redacted",
  "pendingImage",
  "generating",
  "mapGrid",
  "mapRecenter",
  "mapFrom",
  "mapUnsupported",
  "mapMeasure",
  "mapMeasureHint",
  "mapMeasureNext",
  "mapMeasureUndo",
  "mapMeasureClear",
  "mapMeasureExit",
  "mapEdit",
  "mapEnterChild",
  "mapPresent",
  "mapFogEditGuard",
  "mapEnableGm",
  "mapUndo",
  "mapRedo",
  "mapGridSettings",
  "mapTerrainLock",
  "mapExport",
  "mapDiscardConfirm",
  "mapContinueEdit",
  "mapDiscard",
  "mapForceOverwrite",
  "mapConvertConfirm",
  "mapConvertBounds",
  "mapConvertCenters",
  "mapConvertSnap",
  "mapConvertSaveSnap",
  "mapConvertResize",
  "mapConvertFog",
  "mapConvertGridLimit",
  "mapConvertNoCenter",
  "mapConvertZoneError",
  "mapConvertMarkerError",
  "mapConvertRouteError",
  "mapConvertLimit",
  "mapConvertFree",
  "mapZoneName",
  "mapMarkerProps",
  "cancel",
  "done",
  "saving",
  "confirm",
  "flip",
  "front",
  "declassified",
  "nextTurn",
  "round",
  "resetLayout",
  "replyPlaceholder",
  "fillReply",
  "noDice",
  "locate",
] as const;

const sharedInlineAssetCache = new BoardInlineAssetCache(32, 8 * 1024 * 1024);

export interface BoardDockMetricsState {
  heightPx: number;
  hasContent: boolean;
  pendingFrames: number;
  requestedHeightPx: number | null;
}

export interface BoardActiveEntity {
  entityId: string;
  fromPanelId: string | null;
}

export interface BoardPanelErrorState {
  panelId: string;
  message: string;
}

export type BoardTool = "library" | "edit" | "history" | "settings" | "share";

export interface UseBoardOptions {
  home?: { key: string; start: (choice: object, signal: AbortSignal) => Promise<void> };
  generating: boolean;
  conversationId: string | undefined;
  pathIds: readonly string[];
  diceSignature: string;
  isDesktopSplit: boolean;
  onFill: (text: string) => boolean;
  onSend: (text: string) => Promise<boolean>;
  onCopy: (text: string) => void;
  onOpenPane?: () => void;
}

interface HostThemeSnapshot {
  mode: BoardThemeMode;
  isDark: boolean;
  isAmoled: boolean;
  baseVars: Record<string, string>;
}

function readDomThemeFlags(): { isDark: boolean; isAmoled: boolean; dataTheme: string } {
  if (typeof document === "undefined") {
    return { isDark: false, isAmoled: false, dataTheme: "default" };
  }
  const root = document.documentElement;
  return {
    isDark: root.classList.contains("dark"),
    isAmoled: root.classList.contains("dark") && root.hasAttribute("data-amoled"),
    dataTheme: root.dataset.theme ?? "default",
  };
}

function useHostBoardTheme(): HostThemeSnapshot {
  const { theme, colorTheme, appearance, customThemeCss } = useTheme();
  const [revision, setRevision] = React.useState(0);

  React.useEffect(() => {
    if (typeof document === "undefined") return;
    const bump = () => setRevision((n) => n + 1);
    const rootObserver = new MutationObserver(bump);
    rootObserver.observe(document.documentElement, {
      attributes: true,
      attributeFilter: ["class", "data-amoled", "data-theme"],
    });
    const headObserver = new MutationObserver((records) => {
      for (const record of records) {
        const target = record.target;
        if (target instanceof HTMLStyleElement && target.id === "rikkihub-custom-theme") {
          bump();
          return;
        }
        for (const node of [...record.addedNodes, ...record.removedNodes]) {
          if (node instanceof HTMLStyleElement && node.id === "rikkihub-custom-theme") {
            bump();
            return;
          }
        }
      }
    });
    headObserver.observe(document.head, { childList: true, subtree: true, characterData: true });
    return () => {
      rootObserver.disconnect();
      headObserver.disconnect();
    };
  }, []);

  return React.useMemo(() => {
    // Re-read after ThemeProvider effects apply class/data-theme/custom CSS changes.
    void revision;
    void theme;
    void colorTheme;
    void appearance.amoled;
    void customThemeCss.light;
    void customThemeCss.dark;
    const { isDark, isAmoled } = readDomThemeFlags();
    const mode: BoardThemeMode = !isDark ? "LIGHT" : isAmoled ? "AMOLED_STRONG" : "DARK";
    const baseVars = readHostBoardBaseVars(isDark, isAmoled);
    return { mode, isDark, isAmoled, baseVars };
  }, [revision, theme, colorTheme, appearance.amoled, customThemeCss.light, customThemeCss.dark]);
}

const DEFAULT_DOCK_METRICS: BoardDockMetricsState = {
  heightPx: 0,
  hasContent: true,
  pendingFrames: 0,
  requestedHeightPx: null,
};

export function useBoard(options: UseBoardOptions) {
  const {
    conversationId,
    pathIds,
    generating,
    diceSignature,
    isDesktopSplit,
    onFill,
    onSend,
    onCopy,
    onOpenPane,
  } = options;

  const { i18n } = useTranslation("common");
  const [boardI18nRev, setBoardI18nRev] = React.useState(0);
  const t = React.useCallback(
    (key: string, opts?: Record<string, unknown>) =>
      i18n.t(key, { ns: "board", ...opts }) as string,
    [i18n, boardI18nRev],
  );
  const queryClient = useQueryClient();
  const hostTheme = useHostBoardTheme();
  const boardSupported = useSettingsStore((state) => hasCapability(state.settings, "board"));
  const boardQueryEnabled = useSettingsStore((state) => hasLoadedCapability(state.settings, "board"));

  const pathKey = React.useMemo(() => pathIds.join(","), [pathIds]);

  const boardQuery = useQuery({
    queryKey: ["board", conversationId, pathKey, diceSignature],
    queryFn: ({ signal }) =>
      api.get<WebBoardEnvelope>(`conversations/${conversationId}/board`, { signal }),
    enabled: boardQueryEnabled && Boolean(conversationId),
    placeholderData: (previousData, previousQuery) =>
      previousQuery &&
      previousQuery.queryKey[1] === conversationId &&
      (previousQuery.queryKey[2] === pathKey ||
        pathKey.startsWith(String(previousQuery.queryKey[2]) + ","))
        ? previousData
        : undefined,
    gcTime: 0,
    refetchInterval: ({ state }) => (state.data?.board?.status.maintaining ? 1500 : false),
    retry: 1,
  });

  const board: WebBoardSnapshotDto | null =
    boardSupported && conversationId ? (boardQuery.data?.board ?? null) : null;

  const wasGenerating = React.useRef(false);
  React.useEffect(() => {
    const ended = wasGenerating.current && !generating;
    wasGenerating.current = generating;
    if (!ended || !conversationId || !boardQueryEnabled) return;
    const timer = window.setTimeout(() => {
      void queryClient.invalidateQueries({ queryKey: ["board", conversationId] });
    }, 2200);
    return () => window.clearTimeout(timer);
  }, [boardQueryEnabled, conversationId, generating, queryClient]);

  const iconRevision = board?.iconRevision ?? 0;
  const iconsQuery = useQuery({
    queryKey: ["board-icons", iconRevision],
    queryFn: ({ signal }) => api.get<WebBoardIconsResponse>("board/icons", { signal }),
    enabled: boardQueryEnabled && Boolean(board),
    staleTime: Infinity,
    retry: 1,
  });

  // Subscribe to multiplexed `/api/events` `board_changed` SSE to stay in sync with App/steward updates.
  React.useEffect(() => {
    if (!conversationId || !boardQueryEnabled) return;
    let timer: ReturnType<typeof setTimeout> | null = null;
    const unsubscribe = subscribeToEvent<BoardChangedEvent>(EVENT_BOARD_CHANGED, () => {
      if (timer !== null) return;
      timer = setTimeout(() => {
        timer = null;
        void queryClient.invalidateQueries({ queryKey: ["board", conversationId] });
        void queryClient.invalidateQueries({ queryKey: ["companion", conversationId] });
      }, 80);
    });
    return () => {
      unsubscribe();
      if (timer !== null) clearTimeout(timer);
    };
  }, [boardQueryEnabled, conversationId, queryClient]);

  const [tool, showTool] = React.useState<BoardTool | null>(null);
  const [fieldRequest, setFieldRequest] = React.useState<{ scope: string; label: string } | null>(null);
  const owner = conversationId ?? options.home?.key;
  const draftScope = JSON.stringify([owner, board?.id, board?.settings.revealHidden]);
  const managementDraft = React.useMemo(
    () => React.createRef<BoardManagementDraft>(),
    [draftScope],
  );
  const [mapEditorBack, setMapEditorBack] = React.useState<{ back: () => void } | null>(null);
  const [pendingMapEdit, setPendingMapEdit] = React.useState<{
    panelId: string;
    nodePath: string;
    layerId: string;
  } | null>(null);

  const setTool = React.useCallback(
    (next: BoardTool | null, label: string | null = null) => {
      if (mapEditorBack) return mapEditorBack.back();
      setFieldRequest(label ? { scope: draftScope, label } : null);
      showTool(next);
    },
    [draftScope, mapEditorBack],
  );

  React.useLayoutEffect(() => {
    setFieldRequest(null);
    setPendingMapEdit(null);
  }, [draftScope]);

  // Clear cached inline assets on logout / auth lock.
  React.useEffect(() => {
    const clear = () => {
      sharedInlineAssetCache.clear();
      managementDraft.current = null;
      setFieldRequest(null);
      setPendingMapEdit(null);
      showTool(null);
      setPaneOpenState(false);
      setFullscreen(false);
      setFloatPanelId(null);
      setActiveEntity(null);
      setActiveLightbox(null);
      setPendingLink(null);
      queryClient.removeQueries({ queryKey: ["board"] });
    };
    const removeAuth = onWebAuthRequired(clear);
    if (typeof window !== "undefined") {
      window.addEventListener(WEB_LOGOUT_EVENT, clear);
    }
    return () => {
      removeAuth();
      if (typeof window !== "undefined") {
        window.removeEventListener(WEB_LOGOUT_EVENT, clear);
      }
    };
  }, [managementDraft, queryClient]);

  // UI state
  const [paneOpen, setPaneOpenState] = React.useState(false);

  // Load heavy `board` dictionary only when a board exists or the user opens board tools/pane.
  const needsBoardI18n = Boolean(board || paneOpen || tool !== null);
  React.useEffect(() => {
    if (!needsBoardI18n) return;
    let cancelled = false;
    void ensureI18nNamespaces(["board"]).then(() => {
      if (!cancelled) setBoardI18nRev((v) => v + 1);
    });
    return () => {
      cancelled = true;
    };
  }, [needsBoardI18n, i18n.language]);
  const [paneMode, setPaneMode] = React.useState<BoardPaneMode>("focus");
  const [fullscreen, setFullscreen] = React.useState(false);
  const fullscreenButton = React.useRef<HTMLButtonElement>(null);
  const boardToggle = React.useRef<HTMLButtonElement>(null);
  const [fullscreenHost, setFullscreenHost] = React.useState<HTMLDivElement | null>(null);
  const [floatPanelId, setFloatPanelId] = React.useState<string | null>(null);
  const [activeEntity, setActiveEntity] = React.useState<BoardActiveEntity | null>(null);
  const [activeLightbox, setActiveLightbox] = React.useState<BoardLightboxRequest | null>(null);
  const [pendingLink, setPendingLink] = React.useState<string | null>(null);
  const [pendingFocusEntityId, setPendingFocusEntityId] = React.useState<string | null>(null);
  const [pendingMapTarget, setPendingMapTarget] = React.useState<BoardMapTarget | null>(null);
  const [pendingPanelId, setPendingPanelId] = React.useState<string | null>(null);
  const [panelError, setPanelError] = React.useState<BoardPanelErrorState | null>(null);
  const [dockMetrics, setDockMetrics] = React.useState<BoardDockMetricsState>(DEFAULT_DOCK_METRICS);
  const [seenRevisionByBoard, setSeenRevisionByBoard] = React.useState<
    Record<string, string | null>
  >({});
  const [settingsBusy, setSettingsBusy] = React.useState(false);

  const setPaneOpen = React.useCallback(
    (next: boolean) => {
      if (!next && mapEditorBack) return mapEditorBack.back();
      setPaneOpenState(next);
      if (next) {
        onOpenPane?.();
      } else {
        setFullscreen(false);
      }
    },
    [onOpenPane, mapEditorBack],
  );

  const dismissBoardLayer = React.useCallback(() => {
    if (floatPanelId) setFloatPanelId(null);
    else if (mapEditorBack) mapEditorBack.back();
    else if (fullscreen) setFullscreen(false);
    else setPaneOpen(false);
  }, [floatPanelId, mapEditorBack, fullscreen, setPaneOpen]);

  // Reset UI overlays when switching conversations.
  React.useLayoutEffect(() => {
    showTool(null);
    setMapEditorBack(null);
    setPaneOpenState(false);
    setPaneMode("focus");
    setFullscreen(false);
    setFloatPanelId(null);
    setActiveEntity(null);
    setActiveLightbox(null);
    setPendingLink(null);
    setPendingFocusEntityId(null);
    setPendingMapTarget(null);
    setPendingPanelId(null);
    setPanelError(null);
    setDockMetrics(DEFAULT_DOCK_METRICS);
  }, [owner]);

  // Auto-close pane & overlays if conversation loses its board.
  React.useEffect(() => {
    if (!board && !boardQuery.isLoading) {
      showTool((prev) => (prev === "library" ? prev : null));
      setPaneOpenState(false);
      setFullscreen(false);
      setFloatPanelId(null);
      setActiveEntity(null);
      setActiveLightbox(null);
      setPendingLink(null);
      setPendingFocusEntityId(null);
      setPendingMapTarget(null);
      setPendingPanelId(null);
      setPanelError(null);
    }
  }, [board, boardQuery.isLoading]);

  // Reset transient dock metrics on board/revision change while keeping measured height stable across revisions of the same board.
  const boardId = board?.id ?? null;
  const revisionId = board?.revisionId ?? null;
  const prevMetricsBoardRef = React.useRef<string | null>(null);
  React.useEffect(() => {
    const boardChanged = prevMetricsBoardRef.current !== boardId;
    prevMetricsBoardRef.current = boardId;
    setDockMetrics((prev) =>
      boardChanged
        ? DEFAULT_DOCK_METRICS
        : {
            ...prev,
            hasContent: true,
            pendingFrames: 0,
            requestedHeightPx: null,
          },
    );
  }, [boardId, revisionId]);

  // Evict inline assets and overlays immediately on GM -> Player transition, or when switching boards.
  const prevBoardRevealRef = React.useRef<{ boardId: string | null; revealHidden: boolean }>({
    boardId: null,
    revealHidden: false,
  });
  React.useLayoutEffect(() => {
    const prev = prevBoardRevealRef.current;
    const nextReveal = board?.settings.revealHidden ?? false;
    if (prev.boardId && (prev.boardId !== boardId || (prev.revealHidden && !nextReveal))) {
      sharedInlineAssetCache.evictBoard(prev.boardId);
      if (prev.boardId !== boardId || (prev.revealHidden && !nextReveal)) {
        setFloatPanelId(null);
        setPendingLink(null);
        setActiveEntity(null);
        setActiveLightbox(null);
        setPendingFocusEntityId(null);
        setPendingMapTarget(null);
        setPanelError(null);
      }
    }
    prevBoardRevealRef.current = { boardId, revealHidden: nextReveal };
  }, [boardId, board?.settings.revealHidden]);

  // Auto-clear float window if target panel is removed.
  const panels = React.useMemo(() => board?.payload.panels ?? [], [board?.payload.panels]);
  React.useEffect(() => {
    if (floatPanelId && board && !panels.some((p) => p.id === floatPanelId)) {
      setFloatPanelId(null);
    }
  }, [floatPanelId, board, panels]);

  const dockPanels = React.useMemo(() => dockEligiblePanels(panels), [panels]);
  const hasDock = dockPanels.length > 0;
  const hasCustomDock = React.useMemo(() => hasCustomDockContent(dockPanels), [dockPanels]);
  const hasTray = React.useMemo(() => panels.some((p) => p.tray), [panels]);
  const hasBackgroundPanel = React.useMemo(() => panels.some((p) => p.background), [panels]);

  // Auto-fallback paneMode when dock/tray panels disappear.
  React.useEffect(() => {
    if ((paneMode === "dock" && !hasDock) || (paneMode === "tray" && !hasTray)) {
      setPaneMode("focus");
    }
  }, [paneMode, hasDock, hasTray]);

  // Mark revision as seen whenever board is actively visible (pane or float) or first loaded.
  React.useEffect(() => {
    if (!boardId || !revisionId) return;
    setSeenRevisionByBoard((prev) => {
      const seen = prev[boardId];
      if (seen === undefined || paneOpen || floatPanelId !== null) {
        if (seen === revisionId) return prev;
        return { ...prev, [boardId]: revisionId };
      }
      return prev;
    });
  }, [boardId, revisionId, paneOpen, floatPanelId]);

  const seenRevisionId = boardId ? (seenRevisionByBoard[boardId] ?? null) : null;
  const hasUpdate = Boolean(
    boardId && revisionId && seenRevisionId !== null && seenRevisionId !== revisionId,
  );

  // Stable frameOwner across append-only turns; rotates on board switch or branch divergence.
  const frameOwnerTrackerRef = React.useRef<BoardFrameOwnerTracker | null>(null);
  if (!frameOwnerTrackerRef.current) {
    frameOwnerTrackerRef.current = new BoardFrameOwnerTracker();
  }
  const frameOwner = React.useMemo(() => {
    if (!boardId) return "owner-none";
    return frameOwnerTrackerRef.current!.resolve(boardId, pathIds);
  }, [boardId, pathIds]);

  // Resolve 4-tier skin & host theme variables.
  const resolvedTheme: ResolvedBoardThemeVars = React.useMemo(
    () =>
      resolveBoardThemeVars(hostTheme.baseVars, board?.skin, hostTheme.mode, board?.payload.theme),
    [hostTheme.baseVars, hostTheme.mode, board?.skin, board?.payload.theme],
  );

  // Runtime localized labels (all 65 keys matching Android boardLabels()).
  const labels = React.useMemo(() => {
    if (!board) return {};
    const out: Record<string, string> = {};
    for (const key of BOARD_LABEL_KEYS) {
      out[key] = t(`labels.${key}`);
    }
    return out;
  }, [board, t, i18n.language]);

  // Inline assets prefetch for FREE panels (`sandbox="allow-scripts"` has opaque null origin).
  const freeAssetNamesKey = React.useMemo(
    () => (board?.freeAssetNames ?? []).join("\0"),
    [board?.freeAssetNames],
  );
  const assetScope = JSON.stringify([
    conversationId,
    boardId,
    board?.settings.revealHidden,
    freeAssetNamesKey,
  ]);
  const [loadedAssets, setLoadedAssets] = React.useState<{
    scope: string;
    data: Record<string, string>;
  } | null>(null);
  const inlineAssets = React.useMemo(
    () => (!freeAssetNamesKey ? {} : loadedAssets?.scope === assetScope ? loadedAssets.data : null),
    [freeAssetNamesKey, loadedAssets, assetScope],
  );

  React.useEffect(() => {
    if (!conversationId || !boardId || !freeAssetNamesKey) {
      setLoadedAssets(null);
      return;
    }
    const names = freeAssetNamesKey.split("\0").filter(Boolean);
    const initial: Record<string, string> = {};
    const missing: string[] = [];
    for (const name of names) {
      const cached = sharedInlineAssetCache.get(boardId, name);
      if (cached) initial[name] = cached;
      else missing.push(name);
    }
    if (missing.length === 0) {
      setLoadedAssets({ scope: assetScope, data: initial });
      return;
    }

    const controller = new AbortController();
    void (async () => {
      const next = { ...initial };
      for (const name of missing) {
        if (controller.signal.aborted) return;
        const mime = boardAssetMime(name);
        if (!mime) continue;
        try {
          const buf = await api.getBytes(
            `conversations/${encodeURIComponent(conversationId)}/board/assets/${encodeURIComponent(name)}?boardId=${encodeURIComponent(boardId)}`,
            { signal: controller.signal, retry: 0 },
          );
          if (controller.signal.aborted) return;
          const dataUri = `data:${mime};base64,${arrayBufferToBase64(buf)}`;
          if (sharedInlineAssetCache.set(boardId, name, dataUri)) {
            next[name] = dataUri;
          }
        } catch {
          // Asset may have become unreachable (e.g. hidden in player mode); skip silently.
        }
      }
      if (!controller.signal.aborted) {
        setLoadedAssets({ scope: assetScope, data: next });
      }
    })();

    return () => controller.abort();
  }, [conversationId, boardId, freeAssetNamesKey, assetScope]);

  // Sequential write queue for `/board/actions`.
  const actionQueueRef = React.useRef<Promise<unknown>>(Promise.resolve());
  const latestBoardRef = React.useRef<WebBoardSnapshotDto | null>(board);
  latestBoardRef.current = board;
  const latestConversationIdRef = React.useRef<string | undefined>(conversationId);
  latestConversationIdRef.current = conversationId;

  const enqueueBoardAction = React.useCallback(
    (
      bodyBuilder: (snap: WebBoardSnapshotDto) => Record<string, unknown>,
      onSuccess?: (res: WebBoardActionResponse) => void,
    ) => {
      const convId = latestConversationIdRef.current;
      const snap = latestBoardRef.current;
      if (!convId || !snap) return;
      const run = async () => {
        const current = latestBoardRef.current;
        if (
          convId !== latestConversationIdRef.current ||
          snap.id !== current?.id ||
          snap.pathFingerprint !== current.pathFingerprint ||
          snap.settings.revealHidden !== current.settings.revealHidden
        ) {
          toast.info(t("toast.sourceChanged"));
          return;
        }
        try {
          const res = await api.post<WebBoardActionResponse>(
            `conversations/${encodeURIComponent(convId)}/board/actions`,
            {
              boardId: snap.id,
              pathFingerprint: snap.pathFingerprint,
              revealHidden: snap.settings.revealHidden,
              ...bodyBuilder(snap),
            },
            { retry: 0 },
          );
          onSuccess?.(res);
          void queryClient.invalidateQueries({ queryKey: ["board", convId] });
        } catch (err) {
          if (err instanceof ApiError && err.code === 409) {
            toast.info(t("toast.sourceChanged"));
            void queryClient.invalidateQueries({ queryKey: ["board", convId] });
          } else {
            toast.error(
              err instanceof ApiError && err.message ? err.message : t("toast.actionFailed"),
            );
          }
        }
      };
      actionQueueRef.current = actionQueueRef.current.then(run, run);
    },
    [queryClient, t],
  );

  // Debounced/coalesced `local` persistence for `/board/layout`.
  const localBufferRef = React.useRef<{
    conversationId: string;
    boardId: string;
    entries: Map<string, { panelId: string; key: string; value: unknown }>;
  } | null>(null);
  const localTimerRef = React.useRef<ReturnType<typeof setTimeout> | null>(null);

  const flushLocalBuffer = React.useCallback(() => {
    if (localTimerRef.current !== null) {
      clearTimeout(localTimerRef.current);
      localTimerRef.current = null;
    }
    const buf = localBufferRef.current;
    localBufferRef.current = null;
    if (!buf || buf.entries.size === 0) return;
    const entries = [...buf.entries.values()];
    void api
      .patch(`conversations/${encodeURIComponent(buf.conversationId)}/board/layout`, {
        boardId: buf.boardId,
        local: entries,
      })
      .then(() => {
        void queryClient.invalidateQueries({ queryKey: ["board", buf.conversationId] });
      })
      .catch(() => {
        // Non-critical UI layout write failure; next snapshot reconciles.
      });
  }, [queryClient]);

  // Flush pending local updates on board/conversation switch or unmount.
  React.useEffect(() => {
    return () => flushLocalBuffer();
  }, [conversationId, boardId, flushLocalBuffer]);

  const queueLocalUpdate = React.useCallback(
    (panelId: string, key: string, value: unknown) => {
      const convId = latestConversationIdRef.current;
      const snap = latestBoardRef.current;
      if (!convId || !snap) return;
      if (
        localBufferRef.current &&
        (localBufferRef.current.conversationId !== convId ||
          localBufferRef.current.boardId !== snap.id)
      ) {
        flushLocalBuffer();
      }
      if (!localBufferRef.current) {
        localBufferRef.current = {
          conversationId: convId,
          boardId: snap.id,
          entries: new Map(),
        };
      }
      localBufferRef.current.entries.set(`${panelId}\0${key}`, { panelId, key, value });
      if (localTimerRef.current !== null) clearTimeout(localTimerRef.current);
      localTimerRef.current = setTimeout(flushLocalBuffer, 250);
    },
    [flushLocalBuffer],
  );

  const patchLayout = React.useCallback(
    async (patch: Record<string, unknown>) => {
      const convId = latestConversationIdRef.current;
      const snap = latestBoardRef.current;
      if (!convId || !snap) return;
      try {
        await api.patch(
          `conversations/${encodeURIComponent(convId)}/board/layout`,
          { boardId: snap.id, ...patch },
          { retry: 0 },
        );
        void queryClient.invalidateQueries({ queryKey: ["board", convId] });
      } catch (err) {
        if (err instanceof ApiError && err.code === 409) {
          toast.info(t("toast.sourceChanged"));
        } else {
          toast.error(t("toast.actionFailed"));
        }
        void queryClient.invalidateQueries({ queryKey: ["board", convId] });
      }
    },
    [queryClient, t],
  );

  const setRevealHidden = React.useCallback(
    async (next: boolean) => {
      const convId = latestConversationIdRef.current;
      const snap = latestBoardRef.current;
      if (!convId || !snap || settingsBusy) return;
      if (snap.settings.revealHidden === next) return;
      if (managementDraft.current?.settings && !window.confirm(t("edit.discardView"))) return;
      setSettingsBusy(true);
      try {
        if (!next) {
          sharedInlineAssetCache.evictBoard(snap.id);
          setActiveEntity(null);
          setActiveLightbox(null);
          setPendingFocusEntityId(null);
          setPendingMapTarget(null);
          setPanelError(null);
        }
        await api.patch(
          `conversations/${encodeURIComponent(convId)}/board/settings`,
          { boardId: snap.id, revealHidden: next },
          { retry: 0 },
        );
        toast.success(t(next ? "toast.gmEnabled" : "toast.playerEnabled"));
        void queryClient.invalidateQueries({ queryKey: ["board", convId] });
      } catch (err) {
        if (err instanceof ApiError && err.code === 409) {
          toast.info(t("toast.sourceChanged"));
        } else {
          toast.error(t("toast.actionFailed"));
        }
        void queryClient.invalidateQueries({ queryKey: ["board", convId] });
      } finally {
        setSettingsBusy(false);
      }
    },
    [queryClient, settingsBusy, t, managementDraft],
  );

  const dismissElsewhere = React.useCallback(async () => {
    const convId = latestConversationIdRef.current;
    const snap = latestBoardRef.current;
    if (!convId || !snap) return;
    try {
      await api.post(
        `conversations/${encodeURIComponent(convId)}/board/dismiss-elsewhere`,
        { boardId: snap.id },
        { retry: 0 },
      );
      void queryClient.invalidateQueries({ queryKey: ["board", convId] });
    } catch {
      void queryClient.invalidateQueries({ queryKey: ["board", convId] });
    }
  }, [queryClient]);

  const setDockCollapsed = React.useCallback(
    (collapsed: boolean) => {
      void patchLayout({ dockCollapsed: collapsed });
    },
    [patchLayout],
  );

  const openEntityDossier = React.useCallback(
    (entityId: string, fromPanelId: string | null = null) => {
      setActiveEntity({ entityId, fromPanelId });
    },
    [],
  );

  const locateEntityOnBoard = React.useCallback(
    (entityId: string) => {
      setActiveEntity(null);
      setFloatPanelId(null);
      setPendingFocusEntityId(entityId);
      setPaneMode("focus");
      if (!paneOpen) setPaneOpen(true);
    },
    [paneOpen, setPaneOpen],
  );

  const openChildMapForEntity = React.useCallback(
    (entityId: string, fromPanelId: string | null) => {
      const snap = latestBoardRef.current;
      if (!snap) return;
      const target = resolveEntityChildMapTarget(
        snap.entityMapActions[entityId],
        snap.mapPanelLayers,
        fromPanelId,
      );
      if (!target) return;
      setFloatPanelId(null);
      setActiveEntity(null);
      setPendingMapTarget(target);
      setPaneMode("focus");
      if (!paneOpen) setPaneOpen(true);
    },
    [paneOpen, setPaneOpen],
  );

  const openPanelInBoard = React.useCallback(
    (panelId: string) => {
      setFloatPanelId(null);
      setPaneMode("focus");
      setPendingPanelId(panelId);
      setPaneOpen(true);
    },
    [setPaneOpen],
  );

  const openLightbox = React.useCallback(
    (req: BoardLightboxRequest) => {
      const convId = latestConversationIdRef.current;
      const snap = latestBoardRef.current;
      if (!convId || !snap) return;
      if (!isSafeLightboxSrc(req.src, convId, snap.id)) {
        toast.error(t("lightbox.unavailable"));
        return;
      }
      setActiveLightbox(req);
    },
    [t],
  );

  const handleBridgeMessage = React.useCallback(
    (msg: BoardBridgeMessage, sourceMode: BoardMode) => {
      const snap = latestBoardRef.current;
      if (!snap) return;
      const showInput = () => {
        if (conversationId !== latestConversationIdRef.current) return;
        if (sourceMode === "float") setFloatPanelId(null);
        if (!isDesktopSplit || fullscreen) setPaneOpen(false);
      };
      switch (msg.type) {
        case "editField":
          setTool("edit", msg.label);
          break;
        case "openFocusEdit":
          setFloatPanelId(null);
          setPaneMode("focus");
          setPendingMapEdit(msg);
          setPaneOpen(true);
          break;
        case "fill": {
          if (onFill(msg.text)) showInput();
          break;
        }
        case "send": {
          if (!snap.settings.allowSend) {
            if (onFill(msg.text)) {
              showInput();
              toast.info(t("toast.sendDisabled"));
            }
            return;
          }
          void onSend(msg.text).then((filled) => {
            if (filled) showInput();
          });
          break;
        }
        case "copy": {
          onCopy(msg.text);
          break;
        }
        case "openLink": {
          const safe = isSafeExternalUrl(msg.url);
          if (!safe) {
            toast.error(t("link.invalid"));
            return;
          }
          setPendingLink(safe);
          break;
        }
        case "setState": {
          enqueueBoardAction(() => ({ type: "setState", patch: msg.patch }));
          break;
        }
        case "patchItem": {
          enqueueBoardAction(() => ({
            type: "patchItem",
            arrayPath: msg.arrayPath,
            rowId: msg.rowId,
            field: msg.field,
            value: msg.value,
          }));
          break;
        }
        case "advanceTurn": {
          enqueueBoardAction(() => ({
            type: "advanceTurn",
            entriesPath: msg.entriesPath,
            activePath: msg.activePath,
            roundPath: msg.roundPath,
            delta: msg.delta,
          }));
          break;
        }
        case "requestMediaGen": {
          enqueueBoardAction(
            () => ({
              type: "requestMediaGen",
              slotId: msg.slotId,
              aspect: msg.aspect,
              prompt: msg.prompt,
              styleHint: msg.styleHint,
              targetStatePath: msg.targetStatePath,
              entityId: msg.entityId,
            }),
            (res) => {
              if (res.status === "started") {
                toast.info(t("toast.mediaGenStarted"));
              } else {
                toast.info(res.message || t("toast.mediaGenUnavailable"));
              }
            },
          );
          break;
        }
        case "local": {
          queueLocalUpdate(msg.panelId, msg.key, msg.value);
          break;
        }
        case "pin": {
          void patchLayout({ pin: { panelId: msg.panelId, pinned: msg.pinned } });
          break;
        }
        case "collapse": {
          void patchLayout({ collapse: { panelId: msg.panelId, collapsed: msg.collapsed } });
          break;
        }
        case "expand": {
          setFloatPanelId(msg.panelId);
          break;
        }
        case "dockMetrics": {
          if (sourceMode === "dock") {
            setDockMetrics((prev) =>
              prev.heightPx === msg.heightDp &&
              prev.hasContent === msg.hasContent &&
              prev.pendingFrames === msg.pendingFrames
                ? prev
                : {
                    ...prev,
                    heightPx: msg.heightDp,
                    hasContent: msg.hasContent,
                    pendingFrames: msg.pendingFrames,
                  },
            );
          }
          break;
        }
        case "height": {
          if (sourceMode === "dock") {
            setDockMetrics((prev) =>
              prev.heightPx === msg.px
                ? prev
                : { ...prev, heightPx: msg.px, hasContent: msg.px > 0 || prev.hasContent },
            );
          }
          break;
        }
        case "requestHeight": {
          if (sourceMode === "dock") {
            setDockMetrics((prev) =>
              prev.requestedHeightPx === msg.dp ? prev : { ...prev, requestedHeightPx: msg.dp },
            );
          }
          break;
        }
        case "openEntity": {
          openEntityDossier(msg.entityId, msg.fromPanelId);
          break;
        }
        case "locateEntity": {
          locateEntityOnBoard(msg.entityId);
          break;
        }
        case "openLightbox": {
          openLightbox({
            src: msg.src,
            caption: msg.caption,
            meta: msg.meta,
            entityId: msg.entityId,
          });
          break;
        }
        case "enableGm": {
          void setRevealHidden(true);
          break;
        }
        case "openFocus": {
          if (sourceMode === "dock" || sourceMode === "tray") {
            setPaneMode("focus");
            setPaneOpen(true);
          }
          break;
        }
        case "openTray": {
          if (sourceMode === "dock") {
            setPaneMode(hasTray && snap.layout.trayView !== "all" ? "tray" : "focus");
            setPaneOpen(true);
          }
          break;
        }
        case "closeTray": {
          if (!isDesktopSplit && sourceMode === "tray") {
            setPaneOpen(false);
          }
          break;
        }
        case "close": {
          if (!isDesktopSplit && sourceMode === "focus") {
            setPaneOpen(false);
          }
          break;
        }
        case "panelError": {
          setPanelError({ panelId: msg.panelId, message: msg.message });
          break;
        }
        case "report":
        case "ready":
          break;
      }
    },
    [
      conversationId,
      fullscreen,
      setTool,
      enqueueBoardAction,
      hasTray,
      isDesktopSplit,
      locateEntityOnBoard,
      onCopy,
      onFill,
      onSend,
      openEntityDossier,
      openLightbox,
      patchLayout,
      queueLocalUpdate,
      setPaneOpen,
      setRevealHidden,
      t,
    ],
  );

  return {
    conversationId,
    home: options.home,
    board,
    tool,
    setTool,
    fieldLabel: fieldRequest?.scope === draftScope ? fieldRequest.label : null,
    managementDraft,
    draftScope,
    pendingMapEdit,
    clearPendingMapEdit: React.useCallback(() => setPendingMapEdit(null), []),
    mapEditorBack,
    setMapEditorBack,
    patchLayout,
    loading: boardQuery.isLoading,
    error: boardQuery.isError,
    refetch: boardQuery.refetch,
    icons: iconsQuery.data ?? null,
    inlineAssets,
    frameOwner,
    hostTheme,
    resolvedTheme,
    labels,
    panels,
    dockPanels,
    hasDock,
    hasCustomDock,
    hasTray,
    hasBackgroundPanel,
    paneOpen,
    setPaneOpen,
    paneMode,
    setPaneMode,
    fullscreen,
    setFullscreen,
    fullscreenButton,
    boardToggle,
    fullscreenHost,
    setFullscreenHost,
    dismissBoardLayer,
    floatPanelId,
    setFloatPanelId,
    activeEntity,
    setActiveEntity,
    activeLightbox,
    setActiveLightbox,
    pendingLink,
    setPendingLink,
    pendingFocusEntityId,
    clearPendingFocusEntity: React.useCallback(() => setPendingFocusEntityId(null), []),
    pendingMapTarget,
    clearPendingMapTarget: React.useCallback(() => setPendingMapTarget(null), []),
    pendingPanelId,
    clearPendingPanelId: React.useCallback(() => setPendingPanelId(null), []),
    panelError,
    clearPanelError: React.useCallback(() => setPanelError(null), []),
    dockMetrics,
    hasUpdate,
    settingsBusy,
    setRevealHidden,
    setDockCollapsed,
    dismissElsewhere,
    openEntityDossier,
    locateEntityOnBoard,
    openChildMapForEntity,
    openPanelInBoard,
    openLightbox,
    handleBridgeMessage,
  };
}

export type BoardController = ReturnType<typeof useBoard>;
