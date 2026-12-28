import * as React from "react";
import {
  AlertTriangle,
  BookOpen,
  ChevronDown,
  ChevronUp,
  Eye,
  Loader2,
  RefreshCw,
  Shuffle,
  Sparkles,
  Trash2,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import { cn } from "~/lib/utils";
import { DEFAULT_DISTILL_SAMPLING, distillApi } from "@overlay/lib/distill";
import { createId } from "@overlay/lib/id";
import { useBeforeUnloadGuard } from "@overlay/lib/distill-state";
import type {
  DistillMaterial,
  DistillSamplingMode,
  DistillTextRange,
} from "@overlay/lib/distill-types";
import {
  BlockedActionButton,
  DistillSegmented,
  DistillSideSheet,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import {
  findSectionIndexForOffset,
  formatCharCount,
  sectionDisplayTitle,
} from "./book-contents-dialog";
import {
  computeAllowedRanges,
  computeEffectiveMaterialRangesForRun,
  createRandomSamplingSeed,
  getMaterialSampling,
  isTaskSamplingActive,
  normalizeRanges,
  normalizeSamplingSeed,
  sumRangeChars,
} from "./distill-ranges";
import { formatDistillApiError } from "./job-banner";

export interface PasteMaterialDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  busy?: boolean;
  initialTitle?: string;
  initialText?: string;
  onSubmit: (title: string, text: string, materialId: string) => Promise<boolean>;
}

export function PasteMaterialDialog({
  open,
  onOpenChange,
  busy = false,
  initialTitle = "",
  initialText = "",
  onSubmit,
}: PasteMaterialDialogProps) {
  const { t } = useTranslation("distill");
  const [title, setTitle] = React.useState(initialTitle);
  const [text, setText] = React.useState(initialText);
  const [submitting, setSubmitting] = React.useState(false);
  const materialIdRef = React.useRef<string>(createId());

  React.useEffect(() => {
    if (open) {
      setTitle(initialTitle);
      setText(initialText);
      materialIdRef.current = createId();
    }
  }, [initialText, initialTitle, open]);

  const isEmpty = text.trim().length === 0;
  const disabled = busy || submitting || isEmpty;

  const handleConfirm = async (event: React.FormEvent) => {
    event.preventDefault();
    if (disabled) return;
    setSubmitting(true);
    try {
      // Preserve verbatim text (never trim source content).
      const ok = await onSubmit(title.trim(), text, materialIdRef.current);
      if (ok) {
        onOpenChange(false);
      }
    } finally {
      setSubmitting(false);
    }
  };

  const formId = React.useId();
  useBeforeUnloadGuard(open && !isEmpty);

  return (
    <DistillSideSheet
      open={open}
      onOpenChange={(next) => !submitting && onOpenChange(next)}
      size="md"
      dismissDisabled={submitting}
      title={t("book.pasteMaterialTitle")}
      description={t("book.pasteMaterialDesc")}
      footer={
        <>
          <Button
            type="button"
            variant="outline"
            disabled={submitting}
            className={TOUCH_BTN_CLASS}
            onClick={() => onOpenChange(false)}
          >
            {t("common.cancel")}
          </Button>
          <BlockedActionButton
            type="submit"
            form={formId}
            busy={busy || submitting}
            blockedReason={isEmpty ? t("book.pasteMaterialTextPlaceholder") : null}
          >
            {submitting && <Loader2 className="size-4 motion-safe:animate-spin" />}
            <span>{t("book.pasteMaterialConfirm")}</span>
          </BlockedActionButton>
        </>
      }
    >
      <form id={formId} onSubmit={(e) => void handleConfirm(e)} className="space-y-3">
        <div className="space-y-2">
          <label className="block space-y-1 text-xs">
            <span className="font-medium text-foreground">{t("book.pasteMaterialNameLabel")}</span>
            <Input
              value={title}
              onChange={(e) => setTitle(e.target.value)}
              placeholder={t("book.pasteMaterialNamePlaceholder")}
              disabled={submitting}
            />
          </label>

          <label className="block space-y-1 text-xs">
            <div className="flex items-center justify-between gap-2">
              <span className="font-medium text-foreground">{t("book.pasteMaterialTextLabel")}</span>
              <span className="tabular-nums text-muted-foreground">
                {t("common.chars", { count: text.length })}
              </span>
            </div>
            <Textarea
              rows={10}
              value={text}
              onChange={(e) => setText(e.target.value)}
              placeholder={t("book.pasteMaterialTextPlaceholder")}
              disabled={submitting}
              className="font-normal leading-relaxed"
            />
          </label>
        </div>
      </form>
    </DistillSideSheet>
  );
}

interface SampleSegmentItem {
  key: string;
  material: DistillMaterial;
  range: DistillTextRange;
  sectionIndex: number;
  sectionTitle: string;
}

export interface MaterialSamplingPanelProps {
  activeMaterials: DistillMaterial[];
  busyEdit: boolean;
  onApplySampling: (next: {
    mode: DistillSamplingMode;
    count: number;
    length: number;
    seed?: number;
  }) => Promise<void>;
  onRemoveSampleRange: (materialId: string, range: DistillTextRange) => Promise<void>;
  onOpenMaterialReader: (materialId: string, range?: DistillTextRange | null) => void;
  onConfirmRangesReviewed: (materialId: string) => Promise<void>;
  onOpenAiSelection: () => void;
}

export function MaterialSamplingPanel({
  activeMaterials,
  busyEdit,
  onApplySampling,
  onRemoveSampleRange,
  onOpenMaterialReader,
  onConfirmRangesReviewed,
  onOpenAiSelection,
}: MaterialSamplingPanelProps) {
  const { t, i18n } = useTranslation("distill");
  const isZh = i18n.language.startsWith("zh");

  const taskSamplingActive = React.useMemo(
    () => isTaskSamplingActive(activeMaterials),
    [activeMaterials],
  );

  // Derive representative sampling settings from active materials without re-sampling on mount.
  const representativeSampling = React.useMemo(() => {
    const sampled = activeMaterials
      .map((m) => getMaterialSampling(m))
      .find((s) => s.mode !== "full");
    if (sampled) return sampled;
    return activeMaterials.length > 0
      ? getMaterialSampling(activeMaterials[0])
      : DEFAULT_DISTILL_SAMPLING;
  }, [activeMaterials]);

  const isSamplingMode = taskSamplingActive;
  const [pendingSampleOpen, setPendingSampleOpen] = React.useState(false);
  const [pendingSubMode, setPendingSubMode] = React.useState<"uniform" | "random" | "manual">(
    "uniform",
  );
  const samplingSubMode: "uniform" | "random" | "manual" = isSamplingMode
    ? representativeSampling.mode === "random"
      ? "random"
      : representativeSampling.mode === "manual"
        ? "manual"
        : "uniform"
    : pendingSubMode;

  React.useEffect(() => {
    if (isSamplingMode) setPendingSampleOpen(false);
  }, [isSamplingMode]);

  const [countInput, setCountInput] = React.useState(String(representativeSampling.count));
  const [lengthInput, setLengthInput] = React.useState(String(representativeSampling.length));
  const [samplesExpanded, setSamplesExpanded] = React.useState(false);
  const [loadedSnippets, setLoadedSnippets] = React.useState<Record<string, string>>({});
  const [loadingSnippets, setLoadingSnippets] = React.useState<Record<string, boolean>>({});

  React.useEffect(() => {
    setCountInput(String(representativeSampling.count));
    setLengthInput(String(representativeSampling.length));
  }, [representativeSampling.count, representativeSampling.length]);

  const {
    totalAllowedChars,
    totalEffectiveChars,
    sampleItems,
    sampleCountByMaterialId,
    unsampledFullMaterials,
    reviewMaterials,
  } = React.useMemo(() => {
    let allowedTotal = 0;
    let effectiveTotal = 0;
    const items: SampleSegmentItem[] = [];
    const countByMat: Record<string, number> = {};
    const unsampledFull: DistillMaterial[] = [];
    const needReview: Array<{
      material: DistillMaterial;
      sampleCount: number;
      sampleChars: number;
      excludedCount: number;
      excludedChars: number;
    }> = [];

    for (const material of activeMaterials) {
      const sampling = getMaterialSampling(material);
      const allowed = computeAllowedRanges(material);
      const effective = computeEffectiveMaterialRangesForRun(material, taskSamplingActive);
      const effectiveChars = sumRangeChars(effective);
      const excludedNorm = normalizeRanges(material.excluded ?? []);

      if (material.rangesNeedReview) {
        const reviewedSamples = sampling.mode === "full" ? [] : effective;
        needReview.push({
          material,
          sampleCount: reviewedSamples.length,
          sampleChars: sumRangeChars(reviewedSamples),
          excludedCount: excludedNorm.length,
          excludedChars: sumRangeChars(excludedNorm),
        });
      }

      if (taskSamplingActive && sampling.mode === "full") {
        unsampledFull.push(material);
      }

      allowedTotal += sumRangeChars(allowed);
      effectiveTotal += effectiveChars;
      countByMat[material.id] = taskSamplingActive ? effective.length : 0;

      if (taskSamplingActive && effective.length > 0) {
        for (const range of effective) {
          const sectionIndex = findSectionIndexForOffset(material.sections, range.start);
          const sec = material.sections[sectionIndex];
          const sectionTitle = sec
            ? sectionDisplayTitle(sec, sectionIndex, t)
            : t("book.untitledPart", { index: sectionIndex + 1 });
          items.push({
            key: `${material.id}:${material.revision}:${range.start}:${range.end}`,
            material,
            range,
            sectionIndex,
            sectionTitle,
          });
        }
      }
    }

    return {
      totalAllowedChars: allowedTotal,
      totalEffectiveChars: effectiveTotal,
      sampleItems: items,
      sampleCountByMaterialId: countByMat,
      unsampledFullMaterials: unsampledFull,
      reviewMaterials: needReview,
    };
  }, [activeMaterials, t, taskSamplingActive]);

  if (activeMaterials.length === 0) return null;

  const ratioPercent =
    totalAllowedChars > 0
      ? Math.min(100, Math.round((totalEffectiveChars / totalAllowedChars) * 1000) / 10)
      : 0;

  const parseCount = (): number => {
    const parsed = Number.parseInt(countInput.replace(/\D/g, ""), 10);
    if (!Number.isFinite(parsed) || parsed <= 0) return DEFAULT_DISTILL_SAMPLING.count;
    return Math.min(200, Math.max(1, parsed));
  };

  const parseLength = (): number => {
    const parsed = Number.parseInt(lengthInput.replace(/\D/g, ""), 10);
    if (!Number.isFinite(parsed) || parsed <= 0) return DEFAULT_DISTILL_SAMPLING.length;
    return Math.min(50_000, Math.max(100, parsed));
  };

  // Flat 3-way scope (全文 / 抽几段 / 让 AI 挑).
  // Clicking「抽几段」while in full mode opens sampling params locally WITHOUT mutating range
  // until the user explicitly confirms; cancelling restores「全文」with zero side effects.
  const handleScopeToggle = (next: "full" | "sampled" | "ai") => {
    if (next === "ai") {
      setPendingSampleOpen(false);
      onOpenAiSelection();
      return;
    }
    if (next === "full") {
      setPendingSampleOpen(false);
      if (!isSamplingMode) return;
      void onApplySampling({
        mode: "full",
        count: parseCount(),
        length: parseLength(),
        seed: representativeSampling.seed,
      });
      return;
    }
    if (!isSamplingMode) {
      setPendingSubMode("uniform");
      setPendingSampleOpen(true);
    }
  };

  const handleConfirmPendingSampling = () => {
    const mode = pendingSubMode;
    const seed =
      mode === "random"
        ? normalizeSamplingSeed(representativeSampling.seed || createRandomSamplingSeed())
        : representativeSampling.seed;
    setPendingSampleOpen(false);
    void onApplySampling({
      mode,
      count: parseCount(),
      length: parseLength(),
      seed,
    });
  };

  const handleSubModeChange = (next: "uniform" | "random" | "manual") => {
    if (!isSamplingMode) {
      setPendingSubMode(next);
      return;
    }
    const seed =
      next === "random"
        ? normalizeSamplingSeed(representativeSampling.seed || createRandomSamplingSeed())
        : representativeSampling.seed;
    void onApplySampling({
      mode: next,
      count: parseCount(),
      length: parseLength(),
      seed,
    });
  };

  const applyAutoSamplingNow = (forceApply: boolean) => {
    if (samplingSubMode !== "uniform" && samplingSubMode !== "random") return;
    const nextCount = parseCount();
    const nextLength = parseLength();
    setCountInput(String(nextCount));
    setLengthInput(String(nextLength));
    if (
      !forceApply &&
      nextCount === representativeSampling.count &&
      nextLength === representativeSampling.length
    ) {
      return;
    }
    void onApplySampling({
      mode: samplingSubMode,
      count: nextCount,
      length: nextLength,
      seed:
        samplingSubMode === "random"
          ? normalizeSamplingSeed(representativeSampling.seed || createRandomSamplingSeed())
          : representativeSampling.seed,
    });
  };

  const handleRerollRandom = () => {
    const nextCount = parseCount();
    const nextLength = parseLength();
    setCountInput(String(nextCount));
    setLengthInput(String(nextLength));
    const nextSeed = createRandomSamplingSeed(representativeSampling.seed);
    void onApplySampling({
      mode: "random",
      count: nextCount,
      length: nextLength,
      seed: nextSeed,
    });
  };

  const handleResampleAllActive = () => {
    const nextCount = parseCount();
    const nextLength = parseLength();
    setCountInput(String(nextCount));
    setLengthInput(String(nextLength));
    if (samplingSubMode === "random") {
      const nextSeed = createRandomSamplingSeed(representativeSampling.seed);
      void onApplySampling({
        mode: "random",
        count: nextCount,
        length: nextLength,
        seed: nextSeed,
      });
      return;
    }
    void onApplySampling({
      mode: "uniform",
      count: nextCount,
      length: nextLength,
      seed: representativeSampling.seed,
    });
  };

  const handleToggleSnippet = async (item: SampleSegmentItem) => {
    if (item.key in loadedSnippets) {
      setLoadedSnippets((prev) => {
        const next = { ...prev };
        delete next[item.key];
        return next;
      });
      return;
    }
    if (!item.material.textAvailable) {
      toast.error(t("book.textUnavailable"));
      return;
    }
    setLoadingSnippets((prev) => ({ ...prev, [item.key]: true }));
    try {
      const text = await distillApi.readMaterialText(
        item.material.id,
        item.range.start,
        item.range.end,
      );
      setLoadedSnippets((prev) => ({ ...prev, [item.key]: text }));
    } catch (err) {
      toast.error(formatDistillApiError(t, err, "book.loadTextFailed", isZh));
    } finally {
      setLoadingSnippets((prev) => {
        const next = { ...prev };
        delete next[item.key];
        return next;
      });
    }
  };

  const renderManualPickButton = (label: string) => {
    if (activeMaterials.length === 1) {
      return (
        <Button
          type="button"
          variant="outline"
          size="xs"
          onClick={() => onOpenMaterialReader(activeMaterials[0].id, null)}
        >
          <BookOpen className="size-3" />
          <span>{label}</span>
        </Button>
      );
    }
    return (
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button type="button" variant="outline" size="xs">
            <BookOpen className="size-3" />
            <span>{label}</span>
            <ChevronDown className="size-3" />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end" className="w-64">
          {activeMaterials.map((mat) => {
            const title = mat.title || mat.fileName;
            const segCount = sampleCountByMaterialId[mat.id] ?? 0;
            const isFullUnsampled = taskSamplingActive && getMaterialSampling(mat).mode === "full";
            return (
              <DropdownMenuItem
                key={mat.id}
                onSelect={() => onOpenMaterialReader(mat.id, null)}
                className="flex items-center justify-between gap-2"
              >
                <span className="min-w-0 flex-1 truncate">{title}</span>
                <span className="shrink-0 text-[11px] text-muted-foreground tabular-nums">
                  {isFullUnsampled
                    ? t("sampling.unsampledBadge")
                    : t("sampling.segmentCountShort", { count: segCount })}
                </span>
              </DropdownMenuItem>
            );
          })}
        </DropdownMenuContent>
      </DropdownMenu>
    );
  };

  return (
    <div className="space-y-2.5 rounded-lg border bg-muted/20 px-3 py-2.5">
      {/* Top row: flat 3-way scope (全文 / 抽几段 / 让 AI 挑) */}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="text-xs font-medium text-muted-foreground">
          {t("sampling.scopeLabel")}
        </span>
        <DistillSegmented<"full" | "sampled" | "ai">
          value={isSamplingMode || pendingSampleOpen ? "sampled" : "full"}
          onChange={handleScopeToggle}
          disabled={busyEdit}
          options={[
            { value: "full", label: t("sampling.modeFull") },
            { value: "sampled", label: t("sampling.modeSampled") },
            { value: "ai", label: t("sampling.modeAi") },
          ]}
        />
      </div>

      {/* Deferred sampling setup before committing (cancel restores 全文 without mutating range) */}
      {!isSamplingMode && pendingSampleOpen && (
        <div className="space-y-2.5 border-t border-border/60 pt-2">
          <DistillSegmented<"uniform" | "random" | "manual">
            value={pendingSubMode}
            onChange={handleSubModeChange}
            options={[
              { value: "uniform", label: t("sampling.modeUniform") },
              { value: "random", label: t("sampling.modeRandom") },
              { value: "manual", label: t("sampling.modeManual") },
            ]}
          />

          {(pendingSubMode === "uniform" || pendingSubMode === "random") && (
            <div className="flex flex-wrap items-end gap-2">
              <label className="space-y-1 text-xs text-muted-foreground">
                <span>{t("sampling.countLabel")}</span>
                <Input
                  type="text"
                  inputMode="numeric"
                  value={countInput}
                  disabled={busyEdit}
                  onChange={(e) => setCountInput(e.target.value)}
                  className="h-9 w-24 text-xs text-foreground sm:h-8"
                />
              </label>

              <label className="space-y-1 text-xs text-muted-foreground">
                <span>{t("sampling.lengthLabel")}</span>
                <Input
                  type="text"
                  inputMode="numeric"
                  value={lengthInput}
                  disabled={busyEdit}
                  onChange={(e) => setLengthInput(e.target.value)}
                  className="h-9 w-28 text-xs text-foreground sm:h-8"
                />
              </label>
            </div>
          )}

          {pendingSubMode === "manual" && (
            <p className="text-xs text-muted-foreground">{t("sampling.manualHint")}</p>
          )}

          <div className="flex flex-wrap items-center justify-end gap-2">
            <Button
              type="button"
              variant="outline"
              size="xs"
              className={TOUCH_BTN_CLASS}
              disabled={busyEdit}
              onClick={() => setPendingSampleOpen(false)}
            >
              {t("sampling.cancelSample")}
            </Button>
            <Button
              type="button"
              variant="secondary"
              size="xs"
              className={cn(TOUCH_BTN_CLASS, "border-primary/40 bg-primary/15 text-primary")}
              disabled={busyEdit}
              onClick={handleConfirmPendingSampling}
            >
              {t("sampling.confirmSample")}
            </Button>
          </div>
        </div>
      )}

      {/* Warning when prior manual ranges/exclusions need explicit user review after a rewrite */}
      {reviewMaterials.length > 0 && (
        <div
          role="alert"
          className="space-y-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-2.5 py-2 text-xs text-amber-800 dark:text-amber-200"
        >
          <div className="flex items-start gap-1.5">
            <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
            <p className="min-w-0 flex-1">
              {t("sampling.rangesNeedReviewNotice", {
                titles: reviewMaterials
                  .map((item) => item.material.title || item.material.fileName)
                  .join("、"),
              })}
            </p>
          </div>
          <div className="space-y-1.5">
            {reviewMaterials.map((item) => {
              const title = item.material.title || item.material.fileName;
              return (
                <div
                  key={item.material.id}
                  className="flex flex-wrap items-center justify-between gap-2 rounded border border-amber-500/30 bg-background/60 px-2 py-1.5 text-foreground"
                >
                  <div className="min-w-0 flex-1 space-y-0.5">
                    <div className="truncate font-medium">{title}</div>
                    <div className="text-[11px] text-muted-foreground tabular-nums">
                      {t("sampling.reviewMaterialSummary", {
                        samples: item.sampleCount,
                        sampleChars: formatCharCount(item.sampleChars, isZh),
                        excluded: item.excludedCount,
                        excludedChars: formatCharCount(item.excludedChars, isZh),
                      })}
                    </div>
                  </div>
                  <div className="flex shrink-0 flex-wrap items-center gap-1.5">
                    <Button
                      type="button"
                      variant="outline"
                      size="xs"
                      onClick={() => onOpenMaterialReader(item.material.id, null)}
                    >
                      <BookOpen className="size-3" />
                      <span>{t("sampling.reviewMaterialText", { title })}</span>
                    </Button>
                    <Button
                      type="button"
                      variant="secondary"
                      size="xs"
                      disabled={busyEdit}
                      onClick={() => void onConfirmRangesReviewed(item.material.id)}
                    >
                      <span>{t("sampling.confirmRangesReviewed")}</span>
                    </Button>
                  </div>
                </div>
              );
            })}
          </div>
        </div>
      )}

      {/* Sampling controls (only shown when Sample is active) */}
      {isSamplingMode && (
        <div className="space-y-2.5 border-t border-border/60 pt-2">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <DistillSegmented<"uniform" | "random" | "manual">
              value={samplingSubMode}
              onChange={handleSubModeChange}
              options={[
                { value: "uniform", label: t("sampling.modeUniform") },
                { value: "random", label: t("sampling.modeRandom") },
                { value: "manual", label: t("sampling.modeManual") },
              ]}
            />

            <Button
              type="button"
              variant="outline"
              size="xs"
              className={TOUCH_BTN_CLASS}
              disabled={busyEdit}
              onClick={onOpenAiSelection}
            >
              <Sparkles className="size-3.5" />
              <span>{t("sampling.aiSelectionAction")}</span>
            </Button>
          </div>

          {/* Unsampled active `full` books (e.g. newly imported or re-enabled while sampling is active) */}
          {unsampledFullMaterials.length > 0 && (
            <div
              role="status"
              className="space-y-1.5 rounded-md border border-amber-500/40 bg-amber-500/10 px-2.5 py-2 text-xs text-amber-800 dark:text-amber-200"
            >
              <div className="flex items-start gap-1.5">
                <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
                <p className="min-w-0 flex-1">
                  {t("sampling.unsampledBooksNotice", {
                    titles: unsampledFullMaterials
                      .map((m) => m.title || m.fileName)
                      .join("、"),
                  })}
                </p>
              </div>
              <div className="flex flex-wrap items-center gap-1.5">
                {unsampledFullMaterials.map((mat) => (
                  <Button
                    key={mat.id}
                    type="button"
                    variant="outline"
                    size="xs"
                    onClick={() => onOpenMaterialReader(mat.id, null)}
                  >
                    <BookOpen className="size-3" />
                    <span>
                      {t("sampling.pickFromSpecificBook", {
                        title: mat.title || mat.fileName,
                      })}
                    </span>
                  </Button>
                ))}
                <Button
                  type="button"
                  variant="secondary"
                  size="xs"
                  disabled={busyEdit}
                  onClick={handleResampleAllActive}
                >
                  <RefreshCw className="size-3" />
                  <span>{t("sampling.resampleAllBooks")}</span>
                </Button>
                <Button
                  type="button"
                  variant="ghost"
                  size="xs"
                  disabled={busyEdit}
                  onClick={() => handleScopeToggle("full")}
                >
                  <span>{t("sampling.switchBackToFull")}</span>
                </Button>
              </div>
            </div>
          )}

          {(samplingSubMode === "uniform" || samplingSubMode === "random") && (
            <div className="flex flex-wrap items-end gap-2">
              <label className="space-y-1 text-xs text-muted-foreground">
                <span>{t("sampling.countLabel")}</span>
                <Input
                  type="text"
                  inputMode="numeric"
                  value={countInput}
                  disabled={busyEdit}
                  onChange={(e) => setCountInput(e.target.value)}
                  onBlur={() => applyAutoSamplingNow(false)}
                  onKeyDown={(e) => {
                    if (e.key === "Enter") applyAutoSamplingNow(true);
                  }}
                  className="h-8 w-24 text-xs text-foreground"
                />
              </label>

              <label className="space-y-1 text-xs text-muted-foreground">
                <span>{t("sampling.lengthLabel")}</span>
                <Input
                  type="text"
                  inputMode="numeric"
                  value={lengthInput}
                  disabled={busyEdit}
                  onChange={(e) => setLengthInput(e.target.value)}
                  onBlur={() => applyAutoSamplingNow(false)}
                  onKeyDown={(e) => {
                    if (e.key === "Enter") applyAutoSamplingNow(true);
                  }}
                  className="h-8 w-28 text-xs text-foreground"
                />
              </label>

              <Button
                type="button"
                variant="outline"
                size="xs"
                disabled={busyEdit}
                onClick={() => applyAutoSamplingNow(true)}
              >
                <RefreshCw className="size-3" />
                <span>
                  {samplingSubMode === "uniform"
                    ? t("sampling.resampleUniform")
                    : t("sampling.applyParams")}
                </span>
              </Button>

              {samplingSubMode === "random" && (
                <Button
                  type="button"
                  variant="secondary"
                  size="xs"
                  disabled={busyEdit}
                  onClick={handleRerollRandom}
                >
                  <Shuffle className="size-3" />
                  <span>{t("sampling.rerollRandom")}</span>
                </Button>
              )}
            </div>
          )}

          {samplingSubMode === "manual" && (
            <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-muted-foreground">
              <span>{t("sampling.manualHint")}</span>
              {activeMaterials.length > 0 && renderManualPickButton(t("sampling.pickFromText"))}
            </div>
          )}

          {/* Deduplicated stats & sample list toggle */}
          <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
            <span
              className={cn(
                "tabular-nums",
                totalEffectiveChars === 0
                  ? "font-medium text-amber-700 dark:text-amber-300"
                  : "text-muted-foreground",
              )}
            >
              {totalEffectiveChars > 0
                ? t("sampling.statsSummary", {
                    segments: sampleItems.length,
                    chars: formatCharCount(totalEffectiveChars, isZh),
                    percent: ratioPercent,
                  })
                : t("sampling.emptySamplesWarning")}
            </span>

            {sampleItems.length > 0 ? (
              <Button
                type="button"
                variant="ghost"
                size="xs"
                aria-expanded={samplesExpanded}
                onClick={() => setSamplesExpanded((prev) => !prev)}
              >
                <Eye className="size-3" />
                <span>
                  {samplesExpanded
                    ? t("sampling.hideSampleList")
                    : t("sampling.viewSampleList", { count: sampleItems.length })}
                </span>
                {samplesExpanded ? (
                  <ChevronUp className="size-3" />
                ) : (
                  <ChevronDown className="size-3" />
                )}
              </Button>
            ) : (
              <div className="flex flex-wrap items-center gap-1.5">
                {samplingSubMode !== "manual" && (
                  <Button
                    type="button"
                    variant="outline"
                    size="xs"
                    disabled={busyEdit}
                    onClick={handleResampleAllActive}
                  >
                    <RefreshCw className="size-3" />
                    <span>{t("sampling.resampleAllBooks")}</span>
                  </Button>
                )}
                <Button
                  type="button"
                  variant="ghost"
                  size="xs"
                  disabled={busyEdit}
                  onClick={() => handleScopeToggle("full")}
                >
                  <span>{t("sampling.switchBackToFull")}</span>
                </Button>
              </div>
            )}
          </div>

          {/* Sample list: preview text on demand, jump to reader, or remove */}
          {samplesExpanded && sampleItems.length > 0 && (
            <div className="max-h-72 space-y-1.5 overflow-y-auto rounded-md border bg-background/70 p-2 text-xs">
              {sampleItems.map((item, idx) => {
                const snippet = loadedSnippets[item.key];
                const isSnippetLoading = Boolean(loadingSnippets[item.key]);
                const bookTitle = item.material.title || item.material.fileName;

                return (
                  <div
                    key={item.key}
                    className="space-y-1.5 rounded-md border border-border/60 bg-card/50 p-2"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-1.5">
                      <div className="flex min-w-0 flex-1 flex-wrap items-center gap-1.5">
                        <Badge variant="outline" className="shrink-0 px-1.5 py-0 text-[10px]">
                          #{idx + 1}
                        </Badge>
                        {activeMaterials.length > 1 && (
                          <span className="max-w-36 truncate font-medium text-foreground">
                            {bookTitle}
                          </span>
                        )}
                        <span className="truncate text-muted-foreground">{item.sectionTitle}</span>
                        <span className="shrink-0 tabular-nums text-muted-foreground">
                          · {formatCharCount(item.range.end - item.range.start, isZh)}
                        </span>
                      </div>

                      <div className="flex shrink-0 items-center gap-1">
                        <Button
                          type="button"
                          variant="ghost"
                          size="xs"
                          disabled={isSnippetLoading}
                          onClick={() => void handleToggleSnippet(item)}
                        >
                          {isSnippetLoading ? (
                            <Loader2 className="size-3 motion-safe:animate-spin" />
                          ) : (
                            <Eye className="size-3" />
                          )}
                          <span>
                            {snippet !== undefined
                              ? t("library.collapseCard")
                              : t("sampling.previewSampleText")}
                          </span>
                        </Button>
                        <Button
                          type="button"
                          variant="ghost"
                          size="xs"
                          onClick={() => onOpenMaterialReader(item.material.id, item.range)}
                        >
                          <BookOpen className="size-3" />
                          <span>{t("sampling.jumpToReader")}</span>
                        </Button>
                        <Button
                          type="button"
                          variant="ghost"
                          size="xs"
                          disabled={busyEdit}
                          aria-label={t("sampling.removeSampleAria", { index: idx + 1 })}
                          onClick={() =>
                            void onRemoveSampleRange(item.material.id, item.range)
                          }
                        >
                          <Trash2 className="size-3 text-destructive" />
                        </Button>
                      </div>
                    </div>

                    {snippet !== undefined && (
                      <pre className="max-h-40 overflow-auto whitespace-pre-wrap break-words rounded border bg-background p-2 font-sans text-xs leading-relaxed text-foreground">
                        {snippet}
                      </pre>
                    )}
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}
    </div>
  );
}
