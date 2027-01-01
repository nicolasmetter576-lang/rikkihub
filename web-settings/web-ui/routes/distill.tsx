import * as React from "react";
import { Link, useNavigate, useSearchParams } from "react-router";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowLeft, GitMerge, Loader2, Pencil, RefreshCw, Settings } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { I18nRouteGate, LazyBoundary, LazyLoadingFallback } from "~/components/lazy-boundary";
import { SettingsSyncNotice } from "~/components/settings-pending";
import { Button } from "~/components/ui/button";
import { extractErrorMessage } from "~/lib/error";
import { isDistillAvailable } from "~/lib/runtime-capabilities";
import { WEB_SESSION_CHANGED_EVENT } from "~/services/api";
import { useChatInputStore, useSettingsStore } from "~/stores";
import { SettingsSegmented } from "@overlay/components/settings/settings-ui";
import type { FurnacePanelTab } from "@overlay/components/distill/furnace-panel";
import { DistillJobBanner, formatDistillApiError } from "@overlay/components/distill/job-banner";

const DISTILL_I18N_NAMESPACES = ["distill", "settings"] as const;

const DistillEditorPanel = React.lazy(() =>
  import("@overlay/components/distill/editor-panel").then((m) => ({
    default: m.DistillEditorPanel,
  })),
);
const ForgeShell = React.lazy(() =>
  import("@overlay/components/distill/forge-shell").then((m) => ({
    default: m.ForgeShell,
  })),
);
const FurnacePanel = React.lazy(() =>
  import("@overlay/components/distill/furnace-panel").then((m) => ({
    default: m.FurnacePanel,
  })),
);
const LibraryMetaDialog = React.lazy(() =>
  import("@overlay/components/distill/library-meta-dialog").then((m) => ({
    default: m.LibraryMetaDialog,
  })),
);
const LibraryView = React.lazy(() =>
  import("@overlay/components/distill/library-view").then((m) => ({
    default: m.LibraryView,
  })),
);
const DistillMergeDialog = React.lazy(() =>
  import("@overlay/components/distill/merge-dialog").then((m) => ({
    default: m.DistillMergeDialog,
  })),
);
const DistillSourcePanel = React.lazy(() =>
  import("@overlay/components/distill/source-panel").then((m) => ({
    default: m.DistillSourcePanel,
  })),
);
const DistillTrialPanel = React.lazy(() =>
  import("@overlay/components/distill/trial-panel").then((m) => ({
    default: m.DistillTrialPanel,
  })),
);
import {
  acceptMonotonicJobBrief,
  acceptMonotonicJobSnapshot,
  acceptMonotonicStyleDetail,
  createDistillOperationId,
  distillApi,
  extractDistillErrorInfo,
  isDistillJobActive,
  jobToBrief,
} from "@overlay/lib/distill";
import { createId } from "@overlay/lib/id";
import {
  DISTILL_FURNACE_QUERY_KEYS,
  distillFurnaceApi,
  formatFurnaceError,
  type FurnaceInput,
  type FurnaceLoaded,
  type FurnaceNotice,
} from "@overlay/lib/distill-furnace";
import {
  consumeForgeReturnPoint,
  onForgeAuthReset,
  getForgeWriteEpoch,
  isForgeMethod,
  peekForgeReturnPoint,
  readForgeExtractRecovery,
  readLastDistillSurface,
  rememberForgeReturnPoint,
  writeForgeExtractRecovery,
  writeLastDistillSurface,
  type ForgeMethod,
} from "@overlay/lib/distill-session";
import {
  DISTILL_QUERY_KEYS,
  getCreatedStyleIdForDraft,
  rememberCreatedStyleForDraft,
  useDistillJobPolling,
} from "@overlay/lib/distill-state";
import type {
  DistillActiveMergeRequest,
  DistillConfig,
  DistillJob,
  DistillJobBrief,
  DistillJobRetryActionOptions,
  DistillJobRetryOutcome,
  DistillMaterial,
  DistillMergeSourceSpec,
  DistillMergeTargetContext,
  DistillStyleDetail,
  DistillStyleSummary,
  DistillTemplate,
  DistillWorkspaceTab,
} from "@overlay/lib/distill-types";
import type { AssistantProfile } from "@overlay/types/settings";

const NO_STYLES: readonly DistillStyleSummary[] = [];
const NO_JOBS: readonly DistillJobBrief[] = [];
const NO_TEMPLATES: DistillTemplate[] = [];
const NO_ASSISTANTS: readonly AssistantProfile[] = [];
const NO_MATERIALS: readonly DistillMaterial[] = [];

function pickNewestJobBrief(
  tracked: DistillJob | null,
  fromStyle: DistillJobBrief | null | undefined,
): DistillJobBrief | null {
  const trackedBrief = tracked ? jobToBrief(tracked) : null;
  if (!trackedBrief) return fromStyle ?? null;
  if (!fromStyle) return trackedBrief;
  if (trackedBrief.jobId === fromStyle.jobId) {
    return acceptMonotonicJobBrief(trackedBrief, fromStyle);
  }
  const trackedActive = isDistillJobActive(trackedBrief.status);
  const styleActive = isDistillJobActive(fromStyle.status);
  if (trackedActive !== styleActive) {
    return styleActive ? fromStyle : trackedBrief;
  }
  return fromStyle.updatedAt > trackedBrief.updatedAt ? fromStyle : trackedBrief;
}

export default function DistillPage() {
  return (
    <I18nRouteGate namespaces={DISTILL_I18N_NAMESPACES}>
      <DistillPageContent />
    </I18nRouteGate>
  );
}

function DistillPageContent() {
  const { t } = useTranslation("distill");
  const { t: tf } = useTranslation("distillFurnace");
  const chatPath = useChatInputStore((state) => state.chatPath);
  const navigate = useNavigate();
  const settings = useSettingsStore((state) => state.settings);
  const settingsStatus = useSettingsStore((state) => state.settingsStatus);
  const assistants = useSettingsStore((state) => state.settings?.assistants) ?? NO_ASSISTANTS;

  const canDistill = isDistillAvailable(settings);
  const queryClient = useQueryClient();
  const [searchParams, setSearchParams] = useSearchParams();

  const furnaceParam = searchParams.get("furnace");
  const runParam = searchParams.get("run");
  const styleParam = searchParams.get("style");
  const draftParam = searchParams.get("draft");
  const viewParam = searchParams.get("view");
  const methodParam = searchParams.get("method");
  const sessionParam = searchParams.get("session");
  const stepParam = searchParams.get("step");
  const segmentParam = searchParams.get("segment");
  const rawTabParam = searchParams.get("tab");
  const tabParam: DistillWorkspaceTab =
    rawTabParam === "style" ? "style" : rawTabParam === "trial" ? "trial" : "source";
  const furnaceTabParam: FurnacePanelTab | null =
    rawTabParam === "materials" || rawTabParam === "run" || rawTabParam === "trial"
      ? rawTabParam
      : null;
  const groupParam = searchParams.get("group");
  const roundParam = searchParams.get("round");
  const pieceParam = searchParams.get("piece");
  const trialCandidateParam = searchParams.get("trialCandidate");
  const trialVersionParam = searchParams.get("trialVersion");
  const assistantIdParam = searchParams.get("assistantId");
  const entryIdParam = searchParams.get("entryId");
  const returnToParam = searchParams.get("returnTo");

  const mountedRef = React.useRef(true);
  React.useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  // Allocate a stable fallback draft UUID if someone directly visits `/distill?view=new` without `draft`.
  const fallbackDraftIdRef = React.useRef<string | null>(null);
  if (!styleParam && viewParam === "new" && !draftParam) {
    if (!fallbackDraftIdRef.current) {
      fallbackDraftIdRef.current = createId();
    }
  } else {
    fallbackDraftIdRef.current = null;
  }

  const mappedStyleFromDraft = React.useMemo(
    () => (!styleParam && draftParam ? getCreatedStyleIdForDraft(draftParam) : null),
    [draftParam, styleParam],
  );

  // If this unsaved draft was flushed and created on leave (e.g. navigating to /settings/distill
  // and returning via Back), seamlessly promote the URL to the created style ID.
  React.useEffect(() => {
    if (!canDistill) return;
    if (!styleParam && draftParam && mappedStyleFromDraft) {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.delete("view");
          next.delete("draft");
          next.set("style", mappedStyleFromDraft);
          return next;
        },
        { replace: true },
      );
      return;
    }
    if (!styleParam && viewParam === "new" && !draftParam && fallbackDraftIdRef.current) {
      const assigned = fallbackDraftIdRef.current;
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.set("view", "new");
          next.set("draft", assigned);
          return next;
        },
        { replace: true },
      );
    }
  }, [canDistill, draftParam, mappedStyleFromDraft, setSearchParams, styleParam, viewParam]);

  const [mergeTarget, setMergeTarget] = React.useState<DistillMergeTargetContext | null>(() =>
    assistantIdParam
      ? { assistantId: assistantIdParam, entryId: entryIdParam, returnTo: returnToParam }
      : null,
  );

  React.useEffect(() => {
    if (!assistantIdParam) return;
    const matched = assistants.find((assistant) => assistant.id === assistantIdParam);
    setMergeTarget({
      assistantId: assistantIdParam,
      assistantName: matched?.name || null,
      entryId: entryIdParam,
      returnTo: returnToParam,
    });
  }, [assistantIdParam, assistants, entryIdParam, returnToParam]);

  const stylesQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.styles(),
    queryFn: ({ signal }) => distillApi.listStyles({ signal }),
    enabled: canDistill,
    retry: false,
  });

  const templatesQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.templates(),
    queryFn: ({ signal }) => distillApi.listTemplates({ signal }),
    enabled: canDistill,
    retry: false,
  });

  const configQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.config(),
    queryFn: ({ signal }) => distillApi.getConfig({ signal }),
    enabled: canDistill,
    retry: false,
  });

  const currentFurnaceQuery = useQuery({
    queryKey: DISTILL_FURNACE_QUERY_KEYS.current(),
    queryFn: ({ signal }) => distillFurnaceApi.getCurrentFurnace({ signal }),
    enabled: canDistill,
    retry: false,
  });

  const styles = stylesQuery.data?.styles ?? NO_STYLES;
  const listActiveJobs = stylesQuery.data?.activeJobs ?? NO_JOBS;
  const templates = templatesQuery.data ?? NO_TEMPLATES;
  const config = configQuery.data ?? null;
  const currentFurnace = currentFurnaceQuery.data?.furnace ?? null;
  const furnaceItemCount = currentFurnace?.recipe.items.length ?? 0;

  const [pendingLoadNotices, setPendingLoadNotices] = React.useState<FurnaceNotice[]>([]);
  const [forgeUnsupported, setForgeUnsupported] = React.useState(false);
  const forgeLoginEpoch = React.useSyncExternalStore(onForgeAuthReset, getForgeWriteEpoch, getForgeWriteEpoch);

  React.useEffect(() => {
    if (typeof window === "undefined") return;
    const onSessionChanged = () => setForgeUnsupported(false);
    window.addEventListener(WEB_SESSION_CHANGED_EVENT, onSessionChanged);
    return () => window.removeEventListener(WEB_SESSION_CHANGED_EVENT, onSessionChanged);
  }, []);

  const rememberedSurfaceRef = React.useRef(readLastDistillSurface());
  const lastSessionByMethodRef = React.useRef<Partial<Record<ForgeMethod, string | null>>>(
    rememberedSurfaceRef.current?.view === "forge" && rememberedSurfaceRef.current.sessionId
      ? { [rememberedSurfaceRef.current.method]: rememberedSurfaceRef.current.sessionId }
      : {},
  );

  const inFurnace = Boolean(furnaceParam);
  const activeStyleId = !inFurnace ? styleParam || mappedStyleFromDraft || null : null;
  const inWorkspace =
    !inFurnace && (Boolean(activeStyleId) || viewParam === "new" || Boolean(draftParam));
  const hasExplicitForge =
    !inFurnace && !inWorkspace && (isForgeMethod(methodParam) || Boolean(sessionParam));
  const hasExplicitLibrary =
    !inFurnace &&
    !inWorkspace &&
    !hasExplicitForge &&
    (viewParam === "library" || Boolean(assistantIdParam));
  const inForge =
    !inFurnace &&
    !inWorkspace &&
    !hasExplicitLibrary &&
    (hasExplicitForge || (!forgeUnsupported && rememberedSurfaceRef.current?.view !== "library"));

  const activeForgeMethod: ForgeMethod = isForgeMethod(methodParam)
    ? methodParam
    : hasExplicitForge
      ? "heart"
      : rememberedSurfaceRef.current?.view === "forge"
        ? rememberedSurfaceRef.current.method
        : "heart";

  const activeForgeSessionId: string | null = hasExplicitForge
    ? sessionParam || null
    : rememberedSurfaceRef.current?.view === "forge"
      ? (rememberedSurfaceRef.current.sessionId ?? null)
      : null;

  React.useEffect(() => {
    if (inForge) {
      lastSessionByMethodRef.current[activeForgeMethod] = activeForgeSessionId;
    } else if (!inFurnace && !inWorkspace && viewParam === "library") {
      rememberedSurfaceRef.current = { view: "library" };
      writeLastDistillSurface({ view: "library" });
    }
  }, [activeForgeMethod, activeForgeSessionId, inForge, inFurnace, inWorkspace, viewParam]);

  // Track in-app transitions from Workspace or Library -> Forge so Back returns to origin.
  const prevRouteSnapRef = React.useRef<{
    surface: "forge" | "workspace" | "library" | "furnace";
    styleId: string | null;
    tab: DistillWorkspaceTab;
  } | null>(null);
  const [hasReturnPoint, setHasReturnPoint] = React.useState<boolean>(() =>
    Boolean(peekForgeReturnPoint()),
  );

  React.useEffect(() => {
    const curSurface: "forge" | "workspace" | "library" | "furnace" = inFurnace
      ? "furnace"
      : inWorkspace
        ? "workspace"
        : inForge
          ? "forge"
          : "library";
    const prev = prevRouteSnapRef.current;
    if (prev && curSurface === "forge" && prev.surface === "workspace" && prev.styleId) {
      rememberForgeReturnPoint({
        route: "workspace",
        draftId: prev.styleId,
        tab: prev.tab,
      });
      setHasReturnPoint(true);
    } else if (
      prev &&
      curSurface === "forge" &&
      prev.surface === "library" &&
      Boolean(sessionParam)
    ) {
      rememberForgeReturnPoint({ route: "library" });
      setHasReturnPoint(true);
    } else if (curSurface !== "forge") {
      setHasReturnPoint(Boolean(peekForgeReturnPoint()));
    }
    prevRouteSnapRef.current = {
      surface: curSurface,
      styleId: activeStyleId,
      tab: tabParam,
    };
  }, [activeStyleId, inForge, inFurnace, inWorkspace, sessionParam, tabParam]);

  // Embedded Extract source recovery state (resumes last unfinished draft/style/job).
  const [extractDraftId, setExtractDraftId] = React.useState<string>(() => {
    const saved = readForgeExtractRecovery();
    return saved?.draftId || createId();
  });
  const [extractStyleIdOverride, setExtractStyleIdOverride] = React.useState<string | null>(() => {
    const saved = readForgeExtractRecovery();
    return saved?.styleId ?? null;
  });

  const resolvedExtractStyleId = React.useMemo(() => {
    if (extractStyleIdOverride && styles.some((s) => s.id === extractStyleIdOverride)) {
      return extractStyleIdOverride;
    }
    const mapped = getCreatedStyleIdForDraft(extractDraftId);
    if (mapped && styles.some((s) => s.id === mapped)) return mapped;
    const activeJob = listActiveJobs.find(
      (j) => isDistillJobActive(j.status) && styles.some((s) => s.id === j.styleId),
    );
    if (activeJob) return activeJob.styleId;
    return null;
  }, [extractDraftId, extractStyleIdOverride, listActiveJobs, styles]);

  const extractStyleQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.style(resolvedExtractStyleId ?? ""),
    queryFn: ({ signal }) => distillApi.getStyle(resolvedExtractStyleId!, { signal }),
    enabled: canDistill && inForge && activeForgeMethod === "extract" && Boolean(resolvedExtractStyleId),
    retry: false,
  });
  const extractStyleDetail =
    resolvedExtractStyleId && extractStyleQuery.data?.id === resolvedExtractStyleId
      ? extractStyleQuery.data
      : null;

  // Embedded Blend ratio ("按份数混配") state — preserves recipes/weights/locks inside Blend page.
  const [embeddedFurnaceId, setEmbeddedFurnaceId] = React.useState<string | null>(null);
  const [embeddedFurnaceRunId, setEmbeddedFurnaceRunId] = React.useState<string | null>(null);
  const [embeddedFurnaceTab, setEmbeddedFurnaceTab] = React.useState<FurnacePanelTab | null>(null);
  const activeEmbeddedFurnaceId = embeddedFurnaceId ?? currentFurnace?.id ?? "new";

  const activeDraftId = activeStyleId ?? draftParam ?? fallbackDraftIdRef.current;
  const activeTab: DistillWorkspaceTab = tabParam;

  const workspaceSessionKey = activeStyleId
    ? `style:${activeStyleId}`
    : inWorkspace
      ? `draft:${activeDraftId ?? "new"}`
      : "library";
  const workspaceSessionRef = React.useRef(workspaceSessionKey);
  workspaceSessionRef.current = workspaceSessionKey;

  const styleDetailQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.style(activeStyleId ?? ""),
    queryFn: ({ signal }) => distillApi.getStyle(activeStyleId!, { signal }),
    enabled: canDistill && Boolean(activeStyleId),
    retry: false,
  });

  // Strictly match returned detail to activeStyleId so switching styles never leaks stale content.
  const styleDetail =
    activeStyleId && styleDetailQuery.data?.id === activeStyleId ? styleDetailQuery.data : null;

  const [trackedJobHint, setTrackedJobHint] = React.useState<DistillJob | null>(null);
  const [mergeRequest, setMergeRequest] = React.useState<DistillActiveMergeRequest | null>(null);
  const [metaOpen, setMetaOpen] = React.useState(false);

  React.useEffect(() => {
    setMetaOpen(false);
    setTrackedJobHint((prev) => (prev && activeStyleId && prev.styleId === activeStyleId ? prev : null));
  }, [activeStyleId]);

  const activeBriefHint = React.useMemo<DistillJobBrief | null>(() => {
    if (!canDistill) return null;
    if (inWorkspace) {
      if (!activeStyleId) return null;
      const scopedTracked =
        trackedJobHint && trackedJobHint.styleId === activeStyleId ? trackedJobHint : null;
      return pickNewestJobBrief(scopedTracked, styleDetail?.activeJob ?? null);
    }
    const activeFromList = listActiveJobs.find((job) => isDistillJobActive(job.status));
    if (activeFromList) return activeFromList;
    const activeFromStyle = styles.find(
      (style) => style.activeJob && isDistillJobActive(style.activeJob.status),
    );
    return activeFromStyle?.activeJob ?? null;
  }, [
    activeStyleId,
    canDistill,
    inWorkspace,
    listActiveJobs,
    styleDetail?.activeJob,
    styles,
    trackedJobHint,
  ]);

  const activeJobIdToPoll = activeBriefHint?.jobId ?? null;
  const initialPolledJob =
    trackedJobHint && activeJobIdToPoll && trackedJobHint.id === activeJobIdToPoll
      ? trackedJobHint
      : null;

  const refreshLibrary = React.useCallback(async () => {
    if (!canDistill) return;
    await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.styles() });
  }, [canDistill, queryClient]);

  const refreshActiveStyle = React.useCallback(async () => {
    if (!canDistill) return;
    await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.styles() });
    if (activeStyleId) {
      await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.style(activeStyleId) });
      await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.materials(activeStyleId) });
      await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.versions(activeStyleId) });
      await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.candidates(activeStyleId) });
    }
  }, [activeStyleId, canDistill, queryClient]);

  const syncJobIntoCache = React.useCallback(
    (incoming: DistillJob) => {
      setTrackedJobHint((prev) => {
        if (prev && prev.id === incoming.id) {
          return acceptMonotonicJobSnapshot(prev, incoming);
        }
        return incoming;
      });
      const brief = jobToBrief(incoming);
      queryClient.setQueryData<DistillStyleDetail | undefined>(
        DISTILL_QUERY_KEYS.style(incoming.styleId),
        (prev) => {
          if (!prev) return prev;
          const nextBrief =
            prev.activeJob && prev.activeJob.jobId === brief.jobId
              ? acceptMonotonicJobBrief(prev.activeJob, brief)
              : brief;
          if (nextBrief === prev.activeJob) return prev;
          return { ...prev, activeJob: nextBrief };
        },
      );
    },
    [queryClient],
  );

  const polling = useDistillJobPolling({
    enabled: canDistill,
    jobId: activeJobIdToPoll,
    initialJob: initialPolledJob,
    initialBrief: activeBriefHint,
    onJobSnapshot: (snapshot) => {
      syncJobIntoCache(snapshot);
    },
    onTerminal: () => {
      void refreshActiveStyle();
    },
    onReconnect: () => {
      void refreshActiveStyle();
    },
  });

  const openLibrary = React.useCallback(() => {
    rememberedSurfaceRef.current = { view: "library" };
    writeLastDistillSurface({ view: "library" });
    setTrackedJobHint(null);
    setMetaOpen(false);
    setSearchParams(
      (prev) => {
        const next = new URLSearchParams(prev);
        next.delete("method");
        next.delete("session");
        next.delete("step");
        next.delete("furnace");
        next.delete("run");
        next.delete("style");
        next.delete("draft");
        next.delete("tab");
        next.delete("group");
        next.delete("round");
        next.delete("piece");
        next.delete("trialCandidate");
        next.delete("trialVersion");
        next.set("view", "library");
        return next;
      },
      { replace: false },
    );
  }, [setSearchParams]);

  const openForge = React.useCallback(
    (targetMethod?: ForgeMethod, targetSessionId?: string | null) => {
      setTrackedJobHint(null);
      setMetaOpen(false);
      const resolvedMethod: ForgeMethod =
        targetMethod ??
        (rememberedSurfaceRef.current?.view === "forge"
          ? rememberedSurfaceRef.current.method
          : "heart");
      const resolvedSession =
        targetSessionId !== undefined
          ? targetSessionId
          : (lastSessionByMethodRef.current[resolvedMethod] ?? null);
      rememberedSurfaceRef.current = {
        view: "forge",
        method: resolvedMethod,
        sessionId: resolvedSession,
      };
      writeLastDistillSurface(rememberedSurfaceRef.current);
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.delete("view");
          next.delete("furnace");
          next.delete("run");
          next.delete("style");
          next.delete("draft");
          next.delete("tab");
          next.delete("group");
          next.delete("round");
          next.delete("piece");
          next.delete("trialCandidate");
          next.delete("trialVersion");
          next.delete("step");
          next.set("method", resolvedMethod);
          if (resolvedSession) next.set("session", resolvedSession);
          else next.delete("session");
          return next;
        },
        { replace: false },
      );
    },
    [setSearchParams],
  );

  const handleSelectForgeMethod = React.useCallback(
    (nextMethod: ForgeMethod) => {
      lastSessionByMethodRef.current[activeForgeMethod] = activeForgeSessionId;
      const nextSession = lastSessionByMethodRef.current[nextMethod] ?? null;
      rememberedSurfaceRef.current = {
        view: "forge",
        method: nextMethod,
        sessionId: nextSession,
      };
      writeLastDistillSurface(rememberedSurfaceRef.current);
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.delete("view");
          next.delete("step");
          next.set("method", nextMethod);
          if (nextSession) next.set("session", nextSession);
          else next.delete("session");
          return next;
        },
        { replace: false },
      );
    },
    [activeForgeMethod, activeForgeSessionId, setSearchParams],
  );

  const handleForgeSessionChange = React.useCallback(
    (nextState: {
      sessionId: string | null;
      stepId?: string | null;
      method?: ForgeMethod;
      replace?: boolean;
    }) => {
      const targetMethod = nextState.method ?? activeForgeMethod;
      lastSessionByMethodRef.current[targetMethod] = nextState.sessionId;
      rememberedSurfaceRef.current = {
        view: "forge",
        method: targetMethod,
        sessionId: nextState.sessionId,
      };
      writeLastDistillSurface(rememberedSurfaceRef.current);
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.delete("view");
          next.set("method", targetMethod);
          if (nextState.sessionId) next.set("session", nextState.sessionId);
          else next.delete("session");
          if ("stepId" in nextState) {
            if (nextState.stepId) next.set("step", nextState.stepId);
            else next.delete("step");
          }
          if (next.toString() === prev.toString()) return prev;
          return next;
        },
        { replace: nextState.replace ?? false },
      );
    },
    [activeForgeMethod, setSearchParams],
  );

  const openFurnace = React.useCallback(
    (
      targetFurnaceId?: string,
      options?: { runId?: string | null; tab?: FurnacePanelTab | null; replace?: boolean },
    ) => {
      setTrackedJobHint(null);
      setMetaOpen(false);
      const resolvedId = targetFurnaceId || currentFurnace?.id || "new";
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.delete("method");
          next.delete("session");
          next.delete("step");
          next.delete("style");
          next.delete("draft");
          next.delete("view");
          next.delete("group");
          next.delete("round");
          next.delete("piece");
          next.delete("trialCandidate");
          next.delete("trialVersion");
          next.set("furnace", resolvedId);
          if (options?.runId) next.set("run", options.runId);
          else next.delete("run");
          if (options?.tab) next.set("tab", options.tab);
          else next.delete("tab");
          return next;
        },
        { replace: options?.replace ?? false },
      );
    },
    [currentFurnace?.id, setSearchParams],
  );

  const handleFurnaceUrlChange = React.useCallback(
    (nextState: {
      furnaceId?: string;
      runId?: string | null;
      tab?: FurnacePanelTab | null;
      trialCandidate?: string | null;
      group?: string | null;
      round?: string | null;
      piece?: string | null;
      replace?: boolean;
    }) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          if ("furnaceId" in nextState && nextState.furnaceId) {
            next.set("furnace", nextState.furnaceId);
          }
          if ("runId" in nextState) {
            if (nextState.runId) next.set("run", nextState.runId);
            else next.delete("run");
          }
          if ("tab" in nextState) {
            if (nextState.tab) next.set("tab", nextState.tab);
            else next.delete("tab");
          }
          if ("trialCandidate" in nextState) {
            if (nextState.trialCandidate) next.set("trialCandidate", nextState.trialCandidate);
            else next.delete("trialCandidate");
          }
          if ("group" in nextState) {
            if (nextState.group) next.set("group", nextState.group);
            else next.delete("group");
          }
          if ("round" in nextState) {
            if (nextState.round) next.set("round", nextState.round);
            else next.delete("round");
          }
          if ("piece" in nextState) {
            if (nextState.piece) next.set("piece", nextState.piece);
            else next.delete("piece");
          }
          if (next.toString() === prev.toString()) return prev;
          return next;
        },
        { replace: nextState.replace ?? true },
      );
    },
    [setSearchParams],
  );

  const handleOpenLoadedFurnace = React.useCallback(
    (loaded: FurnaceLoaded) => {
      setPendingLoadNotices(loaded.notices);
      queryClient.setQueryData(DISTILL_FURNACE_QUERY_KEYS.detail(loaded.furnace.id), loaded.furnace);
      queryClient.setQueryData(DISTILL_FURNACE_QUERY_KEYS.current(), { furnace: loaded.furnace });
      openFurnace(loaded.furnace.id, {
        runId: loaded.furnace.runs[0]?.runId ?? null,
        tab: "materials",
        replace: false,
      });
    },
    [openFurnace, queryClient],
  );

  const handleAddToFurnace = React.useCallback(
    async (inputs: FurnaceInput[]) => {
      if (inputs.length === 0) return;
      try {
        const added = await distillFurnaceApi.addItems({
          operationId: createDistillOperationId(),
          furnaceId: currentFurnace?.id ?? null,
          inputs,
        });
        queryClient.setQueryData(
          DISTILL_FURNACE_QUERY_KEYS.detail(added.furnace.id),
          added.furnace,
        );
        queryClient.setQueryData(DISTILL_FURNACE_QUERY_KEYS.current(), { furnace: added.furnace });
        void queryClient.invalidateQueries({ queryKey: DISTILL_FURNACE_QUERY_KEYS.list() });

        const message =
          inputs.every((i) => i.kind === "excerpt")
            ? tf("toast.addedExcerpt")
            : added.itemIds.length === 1
              ? tf("toast.addedOne", {
                  name:
                    added.furnace.recipe.items.find((it) => it.id === added.itemIds[0])?.title ||
                    tf("items.kindText"),
                })
              : tf("toast.addedMany", { count: added.itemIds.length });

        toast.success(message, {
          duration: 6000,
          cancel: {
            label: tf("toast.undo"),
            onClick: () => {
              void distillFurnaceApi
                .removeItems(added.furnace.id, added.itemIds)
                .then((after) => {
                  queryClient.setQueryData(DISTILL_FURNACE_QUERY_KEYS.detail(after.id), after);
                  queryClient.setQueryData(DISTILL_FURNACE_QUERY_KEYS.current(), {
                    furnace: after,
                  });
                  toast.success(tf("toast.undone"));
                })
                .catch((undoErr) => {
                  toast.error(formatFurnaceError(undoErr, tf, tf("toast.undoFailed")));
                });
            },
          },
          action: {
            label: tf("toast.goSee"),
            onClick: () => openFurnace(added.furnace.id),
          },
        });
      } catch (err) {
        toast.error(formatFurnaceError(err, tf, tf("toast.addFailed")));
      }
    },
    [currentFurnace?.id, openFurnace, queryClient, tf],
  );

  const openNewWorkspace = React.useCallback(
    (tab: DistillWorkspaceTab = "source") => {
      setTrackedJobHint(null);
      setMetaOpen(false);
      const nextDraftId = createId();
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.delete("method");
          next.delete("session");
          next.delete("step");
          next.delete("furnace");
          next.delete("run");
          next.delete("style");
          next.delete("group");
          next.delete("round");
          next.delete("piece");
          next.delete("trialCandidate");
          next.delete("trialVersion");
          next.set("view", "new");
          next.set("draft", nextDraftId);
          next.set("tab", tab);
          return next;
        },
        { replace: false },
      );
    },
    [setSearchParams],
  );

  const openStyleWorkspace = React.useCallback(
    (styleId: string, tab: DistillWorkspaceTab = "style") => {
      setTrackedJobHint(null);
      setMetaOpen(false);
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.delete("method");
          next.delete("session");
          next.delete("step");
          next.delete("furnace");
          next.delete("run");
          next.delete("view");
          next.delete("draft");
          next.delete("group");
          next.delete("round");
          next.delete("piece");
          next.delete("trialCandidate");
          next.delete("trialVersion");
          next.set("style", styleId);
          next.set("tab", tab);
          return next;
        },
        { replace: false },
      );
    },
    [setSearchParams],
  );

  const switchTab = React.useCallback(
    (tab: DistillWorkspaceTab) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.set("tab", tab);
          return next;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );

  const openTrialTab = React.useCallback(
    (options?: { candidateId?: string | null; versionId?: string | null }) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.set("tab", "trial");
          next.delete("group");
          next.delete("round");
          next.delete("piece");
          if (options?.candidateId) next.set("trialCandidate", options.candidateId);
          else next.delete("trialCandidate");
          if (options?.versionId) next.set("trialVersion", options.versionId);
          else next.delete("trialVersion");
          return next;
        },
        { replace: false },
      );
    },
    [setSearchParams],
  );

  const handleTrialUrlStateChange = React.useCallback(
    (nextState: {
      group?: string | null;
      round?: string | null;
      piece?: string | null;
      clearInitialSource?: boolean;
    }) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          if ("group" in nextState) {
            if (nextState.group) next.set("group", nextState.group);
            else next.delete("group");
          }
          if ("round" in nextState) {
            if (nextState.round) next.set("round", nextState.round);
            else next.delete("round");
          }
          if ("piece" in nextState) {
            if (nextState.piece) next.set("piece", nextState.piece);
            else next.delete("piece");
          }
          if (nextState.clearInitialSource) {
            next.delete("trialCandidate");
            next.delete("trialVersion");
          }
          if (next.toString() === prev.toString()) return prev;
          return next;
        },
        { replace: true },
      );
    },
    [setSearchParams],
  );

  const handleStyleCreated = React.useCallback(
    (created: DistillStyleDetail) => {
      const capturedSession = workspaceSessionKey;
      const capturedDraftId = !activeStyleId ? activeDraftId : null;
      if (capturedDraftId) {
        rememberCreatedStyleForDraft(capturedDraftId, created.id);
      }
      queryClient.setQueryData<DistillStyleDetail | undefined>(
        DISTILL_QUERY_KEYS.style(created.id),
        (prev) => acceptMonotonicStyleDetail(prev, created),
      );
      void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.styles() });

      // Only promote the URL if still mounted in the same draft session; never hijack after leave.
      if (mountedRef.current && workspaceSessionRef.current === capturedSession) {
        setSearchParams(
          (prev) => {
            const next = new URLSearchParams(prev);
            next.delete("view");
            next.delete("draft");
            next.set("style", created.id);
            return next;
          },
          { replace: true },
        );
      }
    },
    [activeDraftId, activeStyleId, queryClient, setSearchParams, workspaceSessionKey],
  );

  const handleStyleUpdated = React.useCallback(
    (updated: DistillStyleDetail) => {
      queryClient.setQueryData<DistillStyleDetail | undefined>(
        DISTILL_QUERY_KEYS.style(updated.id),
        (prev) => acceptMonotonicStyleDetail(prev, updated),
      );
      void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.styles() });
    },
    [queryClient],
  );

  const handleJobUpdated = React.useCallback(
    (job: DistillJob) => {
      syncJobIntoCache(job);
      polling.applyJobSnapshot(job);
    },
    [polling, syncJobIntoCache],
  );

  const handleOpenMerge = React.useCallback(
    (sources: DistillMergeSourceSpec[]) => {
      setMergeRequest({ sources, target: mergeTarget });
    },
    [mergeTarget],
  );

  const handleForgeReturnBack = React.useCallback((): boolean => {
    const point = consumeForgeReturnPoint();
    setHasReturnPoint(false);
    if (!point) return false;
    if (point.route === "workspace" && point.draftId) {
      if (styles.some((s) => s.id === point.draftId)) {
        const targetTab: DistillWorkspaceTab =
          point.tab === "source" || point.tab === "trial" ? point.tab : "style";
        openStyleWorkspace(point.draftId, targetTab);
        return true;
      }
      openLibrary();
      return true;
    }
    if (point.route === "library") {
      openLibrary();
      return true;
    }
    return false;
  }, [openLibrary, openStyleWorkspace, styles]);

  const handleExtractStyleCreated = React.useCallback(
    (created: DistillStyleDetail) => {
      rememberCreatedStyleForDraft(extractDraftId, created.id);
      setExtractStyleIdOverride(created.id);
      writeForgeExtractRecovery({
        styleId: created.id,
        draftId: null,
        jobId: created.activeJob?.jobId ?? null,
        segment: "source",
        updatedAt: Date.now(),
      });
      queryClient.setQueryData<DistillStyleDetail | undefined>(
        DISTILL_QUERY_KEYS.style(created.id),
        (prev) => acceptMonotonicStyleDetail(prev, created),
      );
      void queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.styles() });
    },
    [extractDraftId, queryClient],
  );

  const handleExtractJobUpdated = React.useCallback(
    (job: DistillJob) => {
      setExtractStyleIdOverride(job.styleId);
      writeForgeExtractRecovery({
        styleId: job.styleId,
        draftId: null,
        jobId: job.id,
        segment: "source",
        updatedAt: Date.now(),
      });
      handleJobUpdated(job);
    },
    [handleJobUpdated],
  );

  const handleResetExtractToNewDraft = React.useCallback(() => {
    const freshId = createId();
    setExtractStyleIdOverride(null);
    setExtractDraftId(freshId);
    writeForgeExtractRecovery({
      styleId: null,
      draftId: freshId,
      jobId: null,
      segment: "source",
      updatedAt: Date.now(),
    });
  }, []);

  const refreshExtractStyle = React.useCallback(async () => {
    await queryClient.invalidateQueries({ queryKey: DISTILL_QUERY_KEYS.styles() });
    if (resolvedExtractStyleId) {
      await queryClient.invalidateQueries({
        queryKey: DISTILL_QUERY_KEYS.style(resolvedExtractStyleId),
      });
      await queryClient.invalidateQueries({
        queryKey: DISTILL_QUERY_KEYS.materials(resolvedExtractStyleId),
      });
    }
  }, [queryClient, resolvedExtractStyleId]);

  const renderEmbeddedExtractSource = React.useCallback(() => {
    const extractBrief =
      extractStyleDetail?.activeJob ??
      listActiveJobs.find((j) => j.styleId === resolvedExtractStyleId) ??
      null;
    const extractJob =
      polling.job && resolvedExtractStyleId && polling.job.styleId === resolvedExtractStyleId
        ? polling.job
        : null;
    return (
      <div className="space-y-3">
        {extractStyleDetail && (
          <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border/60 pb-2 text-xs">
            <span className="truncate text-muted-foreground">
              {t("library.untitled") && extractStyleDetail.name.trim()
                ? extractStyleDetail.name.trim()
                : t("library.newDistill")}
            </span>
            <div className="flex items-center gap-2">
              <Button
                type="button"
                variant="ghost"
                size="xs"
                onClick={() => openStyleWorkspace(extractStyleDetail.id, "style")}
              >
                {t("tabs.style")}
              </Button>
              <Button
                type="button"
                variant="ghost"
                size="xs"
                onClick={handleResetExtractToNewDraft}
              >
                {t("library.newDistill")}
              </Button>
            </div>
          </div>
        )}
        <LazyBoundary fallback={<LazyLoadingFallback />}>
          <DistillSourcePanel
            style={extractStyleDetail}
            draftId={resolvedExtractStyleId ?? extractDraftId}
            templates={templates}
            config={config}
            activeJob={extractJob}
            activeJobBrief={extractJob ? jobToBrief(extractJob) : extractBrief}
            isPolling={polling.isPolling}
            reconnecting={polling.reconnecting}
            onStyleCreated={handleExtractStyleCreated}
            onStyleUpdated={handleStyleUpdated}
            onJobStarted={handleExtractJobUpdated}
            onJobChanged={handleExtractJobUpdated}
            onOpenStyleTab={() => {
              if (resolvedExtractStyleId) {
                openStyleWorkspace(resolvedExtractStyleId, "style");
              }
            }}
            onOpenSettings={() => {
              void navigate("/settings/distill");
            }}
            onOpenStyle={openStyleWorkspace}
            onRefreshStyle={refreshExtractStyle}
          />
        </LazyBoundary>
      </div>
    );
  }, [
    config,
    extractDraftId,
    extractStyleDetail,
    handleExtractJobUpdated,
    handleExtractStyleCreated,
    handleResetExtractToNewDraft,
    handleStyleUpdated,
    listActiveJobs,
    navigate,
    openStyleWorkspace,
    polling.isPolling,
    polling.job,
    polling.reconnecting,
    refreshExtractStyle,
    resolvedExtractStyleId,
    t,
    templates,
  ]);

  const renderEmbeddedBlendRatio = React.useCallback(
    () => (
      <LazyBoundary fallback={<LazyLoadingFallback />}>
        <FurnacePanel
          furnaceId={activeEmbeddedFurnaceId}
          runId={embeddedFurnaceRunId}
          tab={embeddedFurnaceTab}
          styles={styles}
          templates={templates}
          config={config}
          initialNotices={pendingLoadNotices}
          onConsumeInitialNotices={() => setPendingLoadNotices([])}
          onUrlChange={(next) => {
            if ("furnaceId" in next && next.furnaceId) setEmbeddedFurnaceId(next.furnaceId);
            if ("runId" in next) setEmbeddedFurnaceRunId(next.runId ?? null);
            if ("tab" in next) setEmbeddedFurnaceTab(next.tab ?? null);
          }}
          onBackToLibrary={openLibrary}
          onOpenStyle={openStyleWorkspace}
          onOpenMerge={handleOpenMerge}
          onStyleUpdated={handleStyleUpdated}
          onRefreshLibrary={refreshLibrary}
        />
      </LazyBoundary>
    ),
    [
      activeEmbeddedFurnaceId,
      config,
      embeddedFurnaceRunId,
      embeddedFurnaceTab,
      handleOpenMerge,
      handleStyleUpdated,
      openLibrary,
      openStyleWorkspace,
      pendingLoadNotices,
      refreshLibrary,
      styles,
      templates,
    ],
  );

  // Strict capability guard: never issue /api/distill/* requests on legacy Android or Linux desktop hosts.
  if (!settings && settingsStatus !== "ready") {
    return (
      <div className="rk-management flex min-h-svh flex-col">
        <header className="rk-tool-bar border-b">
          <div className="mx-auto flex min-h-12 w-full max-w-[1160px] items-center gap-3 px-4">
            <Button variant="ghost" size="sm" asChild>
              <Link to={chatPath}>
                <ArrowLeft className="size-4" />
                <span>{t("nav.backToChat")}</span>
              </Link>
            </Button>
            <h1 className="text-sm font-semibold">{t("nav.title")}</h1>
          </div>
        </header>
        <main className="mx-auto flex w-full max-w-[1160px] flex-1 flex-col gap-3 px-4 py-8">
          <p role="status" className="flex items-center gap-2 text-sm text-muted-foreground">
            <Loader2 className="size-4 motion-safe:animate-spin" />
            <span>{t("nav.loading")}</span>
          </p>
          <SettingsSyncNotice />
        </main>
      </div>
    );
  }

  if (!canDistill) {
    return (
      <div className="rk-management flex min-h-svh flex-col">
        <header className="rk-tool-bar border-b">
          <div className="mx-auto flex min-h-12 w-full max-w-[1160px] items-center gap-3 px-4">
            <Button variant="ghost" size="sm" asChild>
              <Link to={chatPath}>
                <ArrowLeft className="size-4" />
                <span>{t("nav.backToChat")}</span>
              </Link>
            </Button>
            <h1 className="text-sm font-semibold">{t("nav.title")}</h1>
          </div>
        </header>
        <main className="mx-auto flex w-full max-w-md flex-1 flex-col items-center justify-center gap-3 px-4 py-16 text-center">
          <h2 className="text-base font-semibold">{t("nav.unavailableTitle")}</h2>
          <p className="text-sm text-muted-foreground">{t("nav.unavailableDesc")}</p>
          <Button asChild size="sm">
            <Link to={chatPath}>{t("nav.backToChat")}</Link>
          </Button>
        </main>
      </div>
    );
  }

  const activeStyleSummary: DistillStyleSummary | null = styleDetail
    ? {
        id: styleDetail.id,
        revision: styleDetail.revision,
        name: styleDetail.name,
        summary: styleDetail.summary,
        effectiveSummary: styleDetail.effectiveSummary,
        sourceMeta: styleDetail.sourceMeta,
        tags: styleDetail.tags,
        favorite: styleDetail.favorite,
        manualOrder: styleDetail.manualOrder,
        coverId: styleDetail.coverId,
        blocks: styleDetail.blocks.map((block) => ({
          id: block.id,
          key: block.key,
          title: block.title,
          enabled: block.enabled,
          orderIndex: block.orderIndex,
          hasContent: block.content.trim().length > 0,
          contentLength: block.content.length,
          preview: block.content.slice(0, 240),
          origin: block.origin,
          revision: block.revision,
        })),
        finalizedVersionId: styleDetail.finalizedVersionId,
        finalizedBlockVersions: styleDetail.finalizedBlockVersions,
        hasUnfinalizedChanges: styleDetail.hasUnfinalizedChanges,
        activeJob: styleDetail.activeJob,
        createdAt: styleDetail.createdAt,
        updatedAt: styleDetail.updatedAt,
      }
    : null;

  return (
    <>
      {inFurnace && furnaceParam ? (
        <LazyBoundary
          resetKey={`furnace:${furnaceParam}`}
          fallback={<LazyLoadingFallback className="flex min-h-[50svh] items-center justify-center p-6 text-muted-foreground" />}
        >
          <FurnacePanel
            furnaceId={furnaceParam}
            runId={runParam}
            tab={furnaceTabParam}
            trialGroupId={groupParam}
            trialRoundId={roundParam}
            trialPieceId={pieceParam}
            trialCandidateId={trialCandidateParam}
            styles={styles}
            templates={templates}
            config={config}
            initialNotices={pendingLoadNotices}
            onConsumeInitialNotices={() => setPendingLoadNotices([])}
            onUrlChange={handleFurnaceUrlChange}
            onBackToLibrary={openLibrary}
            onOpenStyle={openStyleWorkspace}
            onOpenMerge={handleOpenMerge}
            onStyleUpdated={handleStyleUpdated}
            onRefreshLibrary={refreshLibrary}
          />
        </LazyBoundary>
      ) : inForge ? (
        <LazyBoundary
          resetKey={`forge:${forgeLoginEpoch}`}
          fallback={<LazyLoadingFallback className="flex min-h-[50svh] items-center justify-center p-6 text-muted-foreground" />}
        >
          <ForgeShell
            key={forgeLoginEpoch}
            method={activeForgeMethod}
            sessionId={activeForgeSessionId}
            stepId={stepParam}
            styles={styles}
            config={config}
            chatPath={chatPath}
            furnaceItemCount={furnaceItemCount}
            mergeTarget={mergeTarget}
            onClearMergeTarget={() => {
              setMergeTarget(null);
              setSearchParams(
                (prev) => {
                  const next = new URLSearchParams(prev);
                  next.delete("assistantId");
                  next.delete("entryId");
                  next.delete("returnTo");
                  return next;
                },
                { replace: true },
              );
            }}
            onSelectMethod={handleSelectForgeMethod}
            onSessionChange={handleForgeSessionChange}
            onOpenLibrary={openLibrary}
            onOpenExtract={() => openNewWorkspace("source")}
            onOpenFreeBlend={() => openFurnace()}
            onOpenStyle={(id, tab) => openStyleWorkspace(id, tab ?? "style")}
            onOpenMerge={handleOpenMerge}
            onRefreshStyles={refreshLibrary}
            onUnsupported={() => setForgeUnsupported(true)}
            extractActiveJobs={listActiveJobs}
            renderExtractSource={renderEmbeddedExtractSource}
            renderBlendRatio={renderEmbeddedBlendRatio}
            initialSegment={segmentParam}
            onReturnBack={handleForgeReturnBack}
            hasReturnPoint={hasReturnPoint}
          />
        </LazyBoundary>
      ) : !inWorkspace ? (
        <LazyBoundary
          resetKey="library"
          fallback={<LazyLoadingFallback className="flex min-h-[50svh] items-center justify-center p-6 text-muted-foreground" />}
        >
          <LibraryView
            chatPath={chatPath}
            styles={styles}
            activeJobs={listActiveJobs}
            loading={stylesQuery.isLoading}
            error={stylesQuery.error}
            furnaceItemCount={furnaceItemCount}
            mergeTarget={mergeTarget}
            onClearMergeTarget={() => {
              setMergeTarget(null);
              setSearchParams(
                (prev) => {
                  const next = new URLSearchParams(prev);
                  next.delete("assistantId");
                  next.delete("entryId");
                  next.delete("returnTo");
                  return next;
                },
                { replace: true },
              );
            }}
            onRefresh={refreshLibrary}
            onCreateNew={(tab) => openNewWorkspace(tab ?? "source")}
            onOpenStyle={(id, tab) => openStyleWorkspace(id, tab ?? "style")}
            onOpenMerge={handleOpenMerge}
            onOpenForge={forgeUnsupported ? undefined : () => openForge()}
            onOpenFurnace={() => openFurnace()}
            onOpenLoadedFurnace={handleOpenLoadedFurnace}
            onAddToFurnace={handleAddToFurnace}
            onStyleUpdated={handleStyleUpdated}
          />
        </LazyBoundary>
      ) : (
        <DistillWorkspaceShell
          styleId={activeStyleId}
          draftId={activeDraftId}
          style={styleDetail}
          loading={Boolean(activeStyleId) && styleDetailQuery.isLoading}
          error={activeStyleId ? styleDetailQuery.error : null}
          tab={activeTab}
          templates={templates}
          config={config}
          activeJob={polling.job}
          activeJobBrief={
            polling.job ? jobToBrief(polling.job) : (activeBriefHint ?? styleDetail?.activeJob ?? null)
          }
          isPolling={polling.isPolling}
          reconnecting={polling.reconnecting}
          mergeTarget={mergeTarget}
          trialGroupId={groupParam}
          trialRoundId={roundParam}
          trialPieceId={pieceParam}
          trialCandidateId={trialCandidateParam}
          trialVersionId={trialVersionParam}
          onBack={openLibrary}
          onTabChange={switchTab}
          onOpenTrialTab={openTrialTab}
          onTrialUrlStateChange={handleTrialUrlStateChange}
          onOpenMeta={() => setMetaOpen(true)}
          onOpenStyle={openStyleWorkspace}
          onStyleCreated={handleStyleCreated}
          onStyleUpdated={handleStyleUpdated}
          onJobStarted={handleJobUpdated}
          onJobChanged={handleJobUpdated}
          onOpenMerge={handleOpenMerge}
          onAddToFurnace={handleAddToFurnace}
          onRefreshStyle={refreshActiveStyle}
        />
      )}

      {activeStyleSummary && metaOpen && (
        <LazyBoundary>
          <LibraryMetaDialog
            style={activeStyleSummary}
            open={metaOpen}
            onOpenChange={setMetaOpen}
            onUpdated={handleStyleUpdated}
          />
        </LazyBoundary>
      )}

      {mergeRequest !== null && (
        <LazyBoundary>
          <DistillMergeDialog
            open={mergeRequest !== null}
            request={mergeRequest}
            onOpenChange={(open) => {
              if (!open) setMergeRequest(null);
            }}
            onMerged={() => {
              void refreshActiveStyle();
            }}
          />
        </LazyBoundary>
      )}
    </>
  );
}

interface DistillWorkspaceShellProps {
  styleId: string | null;
  draftId: string | null;
  style: DistillStyleDetail | null;
  loading: boolean;
  error: unknown;
  tab: DistillWorkspaceTab;
  templates: DistillTemplate[];
  config: DistillConfig | null;
  activeJob: DistillJob | null;
  activeJobBrief: DistillJobBrief | null;
  isPolling: boolean;
  reconnecting: boolean;
  mergeTarget: DistillMergeTargetContext | null;
  trialGroupId: string | null;
  trialRoundId: string | null;
  trialPieceId: string | null;
  trialCandidateId: string | null;
  trialVersionId: string | null;
  onBack: () => void;
  onTabChange: (tab: DistillWorkspaceTab) => void;
  onOpenTrialTab: (options?: { candidateId?: string | null; versionId?: string | null }) => void;
  onTrialUrlStateChange: (next: {
    group?: string | null;
    round?: string | null;
    piece?: string | null;
    clearInitialSource?: boolean;
  }) => void;
  onOpenMeta: () => void;
  onOpenStyle: (styleId: string, tab?: DistillWorkspaceTab) => void;
  onStyleCreated: (style: DistillStyleDetail) => void;
  onStyleUpdated: (style: DistillStyleDetail) => void;
  onJobStarted: (job: DistillJob) => void;
  onJobChanged: (job: DistillJob) => void;
  onOpenMerge: (sources: DistillMergeSourceSpec[]) => void;
  onAddToFurnace?: (inputs: FurnaceInput[]) => Promise<void> | void;
  onRefreshStyle: () => Promise<void>;
}

function DistillWorkspaceShell({
  styleId,
  draftId,
  style,
  loading,
  error,
  tab,
  templates,
  config,
  activeJob,
  activeJobBrief,
  isPolling,
  reconnecting,
  mergeTarget,
  trialGroupId,
  trialRoundId,
  trialPieceId,
  trialCandidateId,
  trialVersionId,
  onBack,
  onTabChange,
  onOpenTrialTab,
  onTrialUrlStateChange,
  onOpenMeta,
  onOpenStyle,
  onStyleCreated,
  onStyleUpdated,
  onJobStarted,
  onJobChanged,
  onOpenMerge,
  onAddToFurnace,
  onRefreshStyle,
}: DistillWorkspaceShellProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");
  const navigate = useNavigate();
  const retryingRef = React.useRef(false);

  const title = style?.name.trim() || (styleId ? t("library.untitled") : t("library.newDistill"));
  const showJobBanner = tab === "style" && Boolean(activeJob || activeJobBrief);

  const materialsQuery = useQuery({
    queryKey: DISTILL_QUERY_KEYS.materials(style?.id ?? ""),
    queryFn: ({ signal }) => distillApi.listMaterials(style!.id, { signal }),
    enabled: Boolean(style?.id) && showJobBanner,
    retry: false,
  });
  const styleMaterials = materialsQuery.data ?? NO_MATERIALS;
  const activeStyleMaterials = React.useMemo(
    () => styleMaterials.filter((item) => item.active),
    [styleMaterials],
  );
  const activeStyleMaterial = activeStyleMaterials[0] ?? null;
  const styleSourceChanged = Boolean(
    activeJob &&
      ((activeStyleMaterial &&
        (activeStyleMaterial.id !== activeJob.sourceId ||
          activeStyleMaterial.revision !== activeJob.sourceVersion)) ||
        (!activeStyleMaterial &&
          activeJob.sourceId &&
          styleMaterials.some((item) => item.id === activeJob.sourceId))),
  );
  const styleBookChaptersChanged = Boolean(
    activeJob &&
      activeStyleMaterials.length === 1 &&
      activeStyleMaterial &&
      activeStyleMaterial.id === activeJob.sourceId &&
      activeStyleMaterial.revision !== activeJob.sourceVersion,
  );

  const runOriginalSnapshotRetry = React.useCallback(
    async (
      forceNonStream: boolean,
      options?: DistillJobRetryActionOptions,
    ): Promise<DistillJobRetryOutcome> => {
      const targetJobId = activeJob?.id ?? activeJobBrief?.jobId ?? null;
      if (!targetJobId || retryingRef.current) return "skipped";
      retryingRef.current = true;
      try {
        // Retry ALWAYS runs on the prior job's frozen snapshot; never read live books or switch to startJob.
        const retried = await distillApi.retryJob({
          operationId: createDistillOperationId(),
          jobId: targetJobId,
          ...(forceNonStream ? { streamOverride: false } : {}),
          ...(options?.resendUnconfirmed ? { resendUnconfirmed: true } : {}),
          ...(options?.useFinishedBatches ? { useFinishedBatches: true } : {}),
        });
        onJobStarted(retried);
        return "started";
      } catch (err) {
        const info = extractDistillErrorInfo(err);
        if (info.errorCode === "batch_unconfirmed") {
          const latest = await distillApi.getJob(targetJobId).catch(() => null);
          if (latest) onJobChanged(latest);
          return "batch_unconfirmed";
        }
        toast.error(formatDistillApiError(t, err, "job.errorGeneric", isZh));
        if (
          info.activeJob ||
          info.currentStyleRevision != null ||
          info.currentSourceVersion != null ||
          info.errorCode === "source_unavailable"
        ) {
          void onRefreshStyle();
        }
        return "failed";
      } finally {
        retryingRef.current = false;
      }
    },
    [activeJob?.id, activeJobBrief?.jobId, isZh, onJobChanged, onJobStarted, onRefreshStyle, t],
  );

  return (
    <div className="rk-management flex h-dvh flex-col overflow-hidden">
      <header className="rk-tool-bar shrink-0 border-b">
        <div className="mx-auto flex min-h-12 w-full max-w-[1160px] flex-wrap items-center gap-1.5 px-2.5 py-1 sm:gap-2 sm:px-4">
          <Button type="button" variant="ghost" size="sm" className="min-h-10 sm:min-h-8" onClick={onBack}>
            <ArrowLeft className="size-4" />
            <span className="hidden sm:inline">{t("nav.backToLibrary")}</span>
          </Button>

          {style ? (
            <button
              type="button"
              onClick={onOpenMeta}
              className="mr-auto flex min-h-10 min-w-0 items-center gap-1.5 rounded-md px-1.5 py-1 text-left text-sm font-semibold hover:bg-accent sm:min-h-8"
            >
              <span className="truncate">{title}</span>
              <Pencil className="size-3.5 shrink-0 text-muted-foreground" />
            </button>
          ) : (
            <h1 className="mr-auto truncate text-sm font-semibold">{title}</h1>
          )}

          <SettingsSegmented
            value={style?.unfiled && tab === "source" ? "style" : tab}
            onChange={onTabChange}
            options={
              style?.unfiled
                ? [
                    { value: "style", label: t("tabs.style") },
                    { value: "trial", label: t("tabs.trial") },
                  ]
                : [
                    { value: "source", label: t("tabs.source") },
                    { value: "style", label: t("tabs.style") },
                    { value: "trial", label: t("tabs.trial") },
                  ]
            }
          />

          {style && (
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="hidden sm:inline-flex"
              onClick={() => onOpenMerge([{ styleId: style.id, versionMode: "current", blockIds: null }])}
            >
              <GitMerge className="size-4" />
              <span>{t("tabs.merge")}</span>
            </Button>
          )}

          <Button
            variant="ghost"
            size="icon-sm"
            asChild
            className="min-h-10 min-w-10 sm:min-h-8 sm:min-w-8"
            title={t("nav.settings")}
          >
            <Link to="/settings/distill" aria-label={t("nav.settings")}>
              <Settings className="size-4" />
            </Link>
          </Button>
        </div>
      </header>

      {mergeTarget?.assistantId && (
        <div className="shrink-0 border-b bg-primary/10 px-3 py-1.5 text-xs text-primary sm:px-4">
          <div className="mx-auto max-w-[1160px] truncate font-medium">
            {t("merge.forAssistantBanner", {
              name: mergeTarget.assistantName || mergeTarget.assistantId,
            })}
          </div>
        </div>
      )}

      {showJobBanner && (
        <div className="max-h-[35dvh] shrink-0 overflow-y-auto border-b bg-muted/40 px-3 py-2 sm:px-4">
          <div className="mx-auto max-w-[1160px]">
            <DistillJobBanner
              job={activeJob}
              jobBrief={activeJobBrief}
              isPolling={isPolling}
              reconnecting={reconnecting}
              bookChaptersChanged={styleBookChaptersChanged}
              sourceChanged={styleSourceChanged}
              styleBlocks={style?.blocks ?? null}
              onJobChanged={onJobChanged}
              onRetryNonStream={(options) => runOriginalSnapshotRetry(true, options)}
              onRetryManual={(options) => runOriginalSnapshotRetry(false, options)}
              onUseFinishedBatches={() =>
                runOriginalSnapshotRetry(false, { useFinishedBatches: true })
              }
              onRefreshStyle={onRefreshStyle}
            />
          </div>
        </div>
      )}

      <main className="min-h-0 flex-1 overflow-y-auto px-3 py-4 sm:px-4">
        <div className="mx-auto max-w-[1160px]">
          <SettingsSyncNotice />
          {Boolean(error) && (
            <div
              role="alert"
              className="mb-3 flex flex-wrap items-center gap-2 rounded-lg border border-destructive/40 bg-destructive/5 px-3 py-2 text-sm text-destructive"
            >
              <span>{extractErrorMessage(error, t("common.loadFailed"))}</span>
              <Button type="button" variant="outline" size="xs" onClick={() => void onRefreshStyle()}>
                <RefreshCw className="size-3.5" />
                <span>{t("common.retry")}</span>
              </Button>
            </div>
          )}

          {loading ? (
            <p className="flex items-center gap-2 py-12 text-sm text-muted-foreground" role="status">
              <Loader2 className="size-4 motion-safe:animate-spin" />
              <span>{t("common.loading")}</span>
            </p>
          ) : tab === "source" && !style?.unfiled ? (
            <LazyBoundary resetKey={`source:${styleId ?? draftId}`} fallback={<LazyLoadingFallback />}>
              <DistillSourcePanel
                style={style}
                draftId={draftId}
                templates={templates}
                config={config}
                activeJob={activeJob}
                activeJobBrief={activeJobBrief}
                isPolling={isPolling}
                reconnecting={reconnecting}
                onStyleCreated={onStyleCreated}
                onStyleUpdated={onStyleUpdated}
                onJobStarted={onJobStarted}
                onJobChanged={onJobChanged}
                onOpenStyleTab={() => onTabChange("style")}
                onOpenSettings={() => {
                  void navigate("/settings/distill");
                }}
                onOpenStyle={onOpenStyle}
                onRefreshStyle={onRefreshStyle}
              />
            </LazyBoundary>
          ) : tab === "trial" ? (
            <LazyBoundary resetKey={`trial:${styleId ?? draftId}`} fallback={<LazyLoadingFallback />}>
              <DistillTrialPanel
                style={style}
                config={config}
                initialGroupId={trialGroupId}
                initialRoundId={trialRoundId}
                initialPieceId={trialPieceId}
                initialCandidateId={trialCandidateId}
                initialVersionId={trialVersionId}
                onUrlStateChange={onTrialUrlStateChange}
                onOpenStyleTab={() => onTabChange("style")}
                onStyleUpdated={onStyleUpdated}
                onStyleCreated={onStyleCreated}
                onRefreshStyle={onRefreshStyle}
              />
            </LazyBoundary>
          ) : (
            <LazyBoundary resetKey={`editor:${styleId ?? draftId}`} fallback={<LazyLoadingFallback />}>
              <DistillEditorPanel
                style={style}
                draftId={draftId}
                activeJob={activeJob}
                templates={templates}
                onStyleCreated={onStyleCreated}
                onStyleUpdated={onStyleUpdated}
                onOpenSourceTab={() => onTabChange("source")}
                onOpenTrialTab={onOpenTrialTab}
                onOpenMerge={onOpenMerge}
                onAddToFurnace={onAddToFurnace}
                onRefreshStyle={onRefreshStyle}
              />
            </LazyBoundary>
          )}
        </div>
      </main>
    </div>
  );
}
