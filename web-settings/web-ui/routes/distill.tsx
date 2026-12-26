import * as React from "react";
import { Link, useNavigate, useSearchParams } from "react-router";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowLeft, GitMerge, Loader2, Pencil, RefreshCw, Settings } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { SettingsSyncNotice } from "~/components/settings-pending";
import { Button } from "~/components/ui/button";
import { extractErrorMessage } from "~/lib/error";
import { isDistillAvailable } from "~/lib/runtime-capabilities";
import { useChatInputStore, useSettingsStore } from "~/stores";
import { SettingsSegmented } from "@overlay/components/settings/settings-ui";
import { DistillEditorPanel } from "@overlay/components/distill/editor-panel";
import { DistillJobBanner, formatDistillApiError } from "@overlay/components/distill/job-banner";
import { LibraryMetaDialog } from "@overlay/components/distill/library-meta-dialog";
import { LibraryView } from "@overlay/components/distill/library-view";
import { DistillMergeDialog } from "@overlay/components/distill/merge-dialog";
import { DistillSourcePanel } from "@overlay/components/distill/source-panel";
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
  const { t } = useTranslation("distill");
  const chatPath = useChatInputStore((state) => state.chatPath);
  const settings = useSettingsStore((state) => state.settings);
  const settingsStatus = useSettingsStore((state) => state.settingsStatus);
  const assistants = useSettingsStore((state) => state.settings?.assistants) ?? NO_ASSISTANTS;

  const canDistill = isDistillAvailable(settings);
  const queryClient = useQueryClient();
  const [searchParams, setSearchParams] = useSearchParams();

  const styleParam = searchParams.get("style");
  const draftParam = searchParams.get("draft");
  const viewParam = searchParams.get("view");
  const tabParam: DistillWorkspaceTab = searchParams.get("tab") === "style" ? "style" : "source";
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

  const styles = stylesQuery.data?.styles ?? NO_STYLES;
  const listActiveJobs = stylesQuery.data?.activeJobs ?? NO_JOBS;
  const templates = templatesQuery.data ?? NO_TEMPLATES;
  const config = configQuery.data ?? null;

  // Empty library opens straight to Source on initial entry; non-empty opens Library.
  const autoOpenedEmptyRef = React.useRef(false);
  const [explicitLibrary, setExplicitLibrary] = React.useState(false);

  React.useEffect(() => {
    if (!canDistill || !stylesQuery.isSuccess) return;
    if (styles.length > 0) {
      autoOpenedEmptyRef.current = true;
      return;
    }
    if (
      !autoOpenedEmptyRef.current &&
      !styleParam &&
      !draftParam &&
      !viewParam &&
      !explicitLibrary
    ) {
      autoOpenedEmptyRef.current = true;
      const initialDraftId = createId();
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.set("view", "new");
          next.set("draft", initialDraftId);
          next.set("tab", "source");
          return next;
        },
        { replace: true },
      );
    }
  }, [
    canDistill,
    draftParam,
    explicitLibrary,
    setSearchParams,
    styleParam,
    styles.length,
    stylesQuery.isSuccess,
    viewParam,
  ]);

  const activeStyleId = styleParam || mappedStyleFromDraft || null;
  const inWorkspace = Boolean(activeStyleId) || viewParam === "new" || Boolean(draftParam);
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
    setExplicitLibrary(true);
    setTrackedJobHint(null);
    setMetaOpen(false);
    setSearchParams(
      (prev) => {
        const next = new URLSearchParams(prev);
        next.delete("style");
        next.delete("draft");
        next.delete("tab");
        next.set("view", "library");
        return next;
      },
      { replace: false },
    );
  }, [setSearchParams]);

  const openNewWorkspace = React.useCallback(
    (tab: DistillWorkspaceTab = "source") => {
      setTrackedJobHint(null);
      setMetaOpen(false);
      const nextDraftId = createId();
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev);
          next.delete("style");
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
          next.delete("view");
          next.delete("draft");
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
      {!inWorkspace ? (
        <LibraryView
          chatPath={chatPath}
          styles={styles}
          activeJobs={listActiveJobs}
          loading={stylesQuery.isLoading}
          error={stylesQuery.error}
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
          onStyleUpdated={handleStyleUpdated}
        />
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
          onBack={openLibrary}
          onTabChange={switchTab}
          onOpenMeta={() => setMetaOpen(true)}
          onStyleCreated={handleStyleCreated}
          onStyleUpdated={handleStyleUpdated}
          onJobStarted={handleJobUpdated}
          onJobChanged={handleJobUpdated}
          onOpenMerge={handleOpenMerge}
          onRefreshStyle={refreshActiveStyle}
        />
      )}

      {activeStyleSummary && (
        <LibraryMetaDialog
          style={activeStyleSummary}
          open={metaOpen}
          onOpenChange={setMetaOpen}
          onUpdated={handleStyleUpdated}
        />
      )}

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
  onBack: () => void;
  onTabChange: (tab: DistillWorkspaceTab) => void;
  onOpenMeta: () => void;
  onStyleCreated: (style: DistillStyleDetail) => void;
  onStyleUpdated: (style: DistillStyleDetail) => void;
  onJobStarted: (job: DistillJob) => void;
  onJobChanged: (job: DistillJob) => void;
  onOpenMerge: (sources: DistillMergeSourceSpec[]) => void;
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
  onBack,
  onTabChange,
  onOpenMeta,
  onStyleCreated,
  onStyleUpdated,
  onJobStarted,
  onJobChanged,
  onOpenMerge,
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
  const activeStyleMaterial = React.useMemo(
    () => styleMaterials.find((item) => item.active) ?? null,
    [styleMaterials],
  );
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
        if (style && !options?.useFinishedBatches) {
          const jobForCheck =
            activeJob ?? (await distillApi.getJob(targetJobId).catch(() => null));
          const list = await distillApi.listMaterials(style.id).catch(() => null);
          const currentMaterial = list?.find((item) => item.active) ?? null;
          if (
            jobForCheck &&
            currentMaterial &&
            (currentMaterial.id !== jobForCheck.sourceId ||
              currentMaterial.revision !== jobForCheck.sourceVersion)
          ) {
            if (!currentMaterial.textAvailable) {
              toast.error(t("book.textUnavailable"));
              return "failed";
            }
            if (
              jobForCheck.batches &&
              jobForCheck.batches.length > 0 &&
              currentMaterial.id === jobForCheck.sourceId
            ) {
              toast.info(t("job.batchChaptersChangedHint"));
            }
            const started = await distillApi.startJob({
              operationId: createDistillOperationId(),
              styleId: style.id,
              baseRevision: style.revision,
              sourceId: currentMaterial.id,
              sourceVersion: currentMaterial.revision,
              extractScopeMode: "full",
              extractTargetMode: style.extractTargetMode,
              selectedBlockIds:
                style.extractTargetMode === "partial" ? (style.selectedBlockIds ?? null) : null,
              templateId: style.templateId,
              templateSnapshot: style.templateSnapshot ?? null,
              outputFormatOverride: style.outputFormat ?? null,
              supplementText: style.supplementText,
              modelConfig: forceNonStream
                ? { ...(style.modelConfig ?? jobForCheck.modelConfig), streamOverride: false }
                : (style.modelConfig ?? jobForCheck.modelConfig),
              retryOfJobId: null,
              batchOptions: { mode: "auto" },
            });
            onJobStarted(started);
            return "started";
          }
          if (
            jobForCheck &&
            !currentMaterial &&
            jobForCheck.sourceId &&
            list?.some((item) => item.id === jobForCheck.sourceId)
          ) {
            if (!style.source || !style.source.content.trim()) {
              toast.error(t("source.emptyInputHint"));
              return "failed";
            }
            const started = await distillApi.startJob({
              operationId: createDistillOperationId(),
              styleId: style.id,
              baseRevision: style.revision,
              sourceId: style.source.id,
              sourceVersion: style.source.version,
              sourceText: style.source.content,
              selection: style.extractScopeMode === "selection" ? (style.selection ?? null) : null,
              extractScopeMode: style.extractScopeMode,
              extractTargetMode: style.extractTargetMode,
              selectedBlockIds:
                style.extractTargetMode === "partial" ? (style.selectedBlockIds ?? null) : null,
              templateId: style.templateId,
              templateSnapshot: style.templateSnapshot ?? null,
              outputFormatOverride: style.outputFormat ?? null,
              supplementText: style.supplementText,
              modelConfig: forceNonStream
                ? { ...(style.modelConfig ?? jobForCheck.modelConfig), streamOverride: false }
                : (style.modelConfig ?? jobForCheck.modelConfig),
              retryOfJobId: null,
            });
            onJobStarted(started);
            return "started";
          }
        }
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
    [activeJob, activeJobBrief?.jobId, isZh, onJobChanged, onJobStarted, onRefreshStyle, style, t],
  );

  return (
    <div className="rk-management flex h-dvh flex-col overflow-hidden">
      <header className="rk-tool-bar shrink-0 border-b">
        <div className="mx-auto flex min-h-12 w-full max-w-[1160px] flex-wrap items-center gap-2 px-3 py-1 sm:px-4">
          <Button type="button" variant="ghost" size="sm" onClick={onBack}>
            <ArrowLeft className="size-4" />
            <span>{t("nav.backToLibrary")}</span>
          </Button>

          {style ? (
            <button
              type="button"
              onClick={onOpenMeta}
              className="mr-auto flex min-w-0 items-center gap-1.5 rounded-md px-1.5 py-1 text-left text-sm font-semibold hover:bg-accent"
            >
              <span className="truncate">{title}</span>
              <Pencil className="size-3.5 shrink-0 text-muted-foreground" />
            </button>
          ) : (
            <h1 className="mr-auto truncate text-sm font-semibold">{title}</h1>
          )}

          <SettingsSegmented
            value={tab}
            onChange={onTabChange}
            options={[
              { value: "source", label: t("tabs.source") },
              { value: "style", label: t("tabs.style") },
            ]}
          />

          {style && (
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => onOpenMerge([{ styleId: style.id, versionMode: "current", blockIds: null }])}
            >
              <GitMerge className="size-4" />
              <span>{t("tabs.merge")}</span>
            </Button>
          )}

          <Button variant="ghost" size="icon-sm" asChild title={t("nav.settings")}>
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
          ) : tab === "source" ? (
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
              onRefreshStyle={onRefreshStyle}
            />
          ) : (
            <DistillEditorPanel
              style={style}
              draftId={draftId}
              activeJob={activeJob}
              templates={templates}
              onStyleCreated={onStyleCreated}
              onStyleUpdated={onStyleUpdated}
              onOpenSourceTab={() => onTabChange("source")}
              onOpenMerge={onOpenMerge}
              onRefreshStyle={onRefreshStyle}
            />
          )}
        </div>
      </main>
    </div>
  );
}
