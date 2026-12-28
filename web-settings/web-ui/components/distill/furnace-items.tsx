import * as React from "react";
import {
  AlertTriangle,
  ChevronDown,
  ChevronUp,
  ExternalLink,
  Info,
  Lock,
  LockOpen,
  Plus,
  Scissors,
  Search,
  Sparkles,
  Trash2,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Slider } from "~/components/ui/slider";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { cn } from "~/lib/utils";
import { SettingsField } from "@overlay/components/settings/settings-ui";
import { createId } from "@overlay/lib/id";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import {
  clearDistillLocalDraft,
  readDistillLocalDraft,
  useBeforeUnloadGuard,
  writeDistillLocalDraft,
} from "@overlay/lib/distill-state";
import type { DistillStyleSummary } from "@overlay/lib/distill-types";
import {
  BlockedActionButton,
  DistillSegmented,
  DistillSideSheet,
  TOUCH_BTN_CLASS,
} from "./library-surface";
import {
  buildFurnaceInputsFromSelection,
  clampFurnaceWeight,
  normalizePartLocks,
  snapUtf16Boundary,
  type DistillFurnaceInputPart,
  type FurnaceAction,
  type FurnaceInput,
  type FurnaceItem,
  type FurnaceItemKind,
  type FurnaceLock,
  type FurnaceNotice,
  type FurnaceOutputLock,
  type FurnacePart,
  type FurnacePreview,
  type FurnaceRecipe,
  type FurnaceShare,
  type FurnaceTarget,
  type FurnaceTargetPreview,
  type LocalPreviewComputation,
  type RecipeTransform,
} from "@overlay/lib/distill-furnace";
import { TextSplitDialog } from "./text-split-dialog";

// ---- Private compact weight control (slider + numeric input 1-100 + percent) ----

function WeightControl({
  label,
  weight,
  percent,
  role,
  disabled,
  onChange,
}: {
  label: string;
  weight: number;
  percent: number | null;
  role: FurnaceShare["role"];
  disabled?: boolean;
  onChange: (next: number) => void;
}) {
  const { t } = useTranslation("distillFurnace");
  const [draft, setDraft] = React.useState<string | null>(null);

  React.useEffect(() => {
    setDraft(null);
  }, [weight]);

  const commitDraft = () => {
    if (draft === null) return;
    const parsed = Number.parseInt(draft.trim(), 10);
    setDraft(null);
    if (Number.isFinite(parsed)) {
      const clamped = clampFurnaceWeight(parsed);
      if (clamped !== weight) onChange(clamped);
    }
  };

  return (
    <div className="flex items-center gap-2 pt-1">
      <Slider
        min={1}
        max={100}
        step={1}
        value={[clampFurnaceWeight(weight)]}
        disabled={disabled}
        aria-label={t("items.weightInputLabel", { name: label })}
        onValueChange={(values) => {
          const next = values[0];
          if (typeof next === "number") onChange(clampFurnaceWeight(next));
        }}
        className="min-w-0 flex-1"
      />
      <Input
        type="number"
        min={1}
        max={100}
        inputMode="numeric"
        disabled={disabled}
        aria-label={t("items.weightInputLabel", { name: label })}
        value={draft ?? String(weight)}
        onChange={(event) => {
          const raw = event.target.value;
          setDraft(raw);
          const parsed = Number.parseInt(raw.trim(), 10);
          if (Number.isFinite(parsed) && parsed >= 1 && parsed <= 100) {
            onChange(parsed);
          }
        }}
        onBlur={commitDraft}
        onKeyDown={(event) => {
          if (event.key === "Enter" && !event.nativeEvent.isComposing) {
            commitDraft();
            event.currentTarget.blur();
          }
        }}
        className="h-7 w-14 shrink-0 px-1.5 text-right text-xs tabular-nums"
      />
      {role === "reference" ? (
        <Badge variant="outline" className="shrink-0 text-[10px] font-normal">
          {t("items.roleReference")}
        </Badge>
      ) : role === "unused" ? (
        <Badge variant="outline" className="shrink-0 text-[10px] font-normal text-muted-foreground">
          {t("items.roleUnused")}
        </Badge>
      ) : (
        <span className="w-10 shrink-0 text-right text-xs font-semibold tabular-nums text-foreground">
          {percent !== null ? t("items.percentValue", { percent }) : "—"}
        </span>
      )}
    </div>
  );
}

// ---- Highlighted preview of locked UTF-16 ranges ----

function LockedTextHighlights({
  text,
  locks,
}: {
  text: string;
  locks: readonly FurnaceLock[];
}) {
  const segments = React.useMemo(() => {
    if (locks.length === 0) return null;
    const sorted = normalizePartLocks(text, locks);
    const out: Array<{ key: string; text: string; locked: boolean }> = [];
    let cursor = 0;
    for (const lock of sorted) {
      if (lock.start > cursor) {
        out.push({ key: `p-${cursor}`, text: text.slice(cursor, lock.start), locked: false });
      }
      out.push({ key: `l-${lock.id}`, text: text.slice(lock.start, lock.end), locked: true });
      cursor = lock.end;
    }
    if (cursor < text.length) {
      out.push({ key: `p-${cursor}`, text: text.slice(cursor), locked: false });
    }
    return out;
  }, [locks, text]);

  if (!segments) return null;

  return (
    <div className="max-h-36 overflow-y-auto rounded-md border bg-muted/30 px-2.5 py-2 text-xs leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]">
      {segments.map((seg) =>
        seg.locked ? (
          <mark
            key={seg.key}
            className="rounded-xs bg-amber-300/60 px-0.5 text-foreground dark:bg-amber-500/35"
          >
            {seg.text}
          </mark>
        ) : (
          <React.Fragment key={seg.key}>{seg.text}</React.Fragment>
        ),
      )}
    </div>
  );
}

// ---- Single expanded part editor (UTF-16 selection lock, whole lock, target, split) ----

function FurnacePartDetail({
  item,
  part,
  targets,
  notices,
  disabled,
  onUpdatePart,
  onSplitPartManually,
  onSplitPartWithAi,
}: {
  item: FurnaceItem;
  part: FurnacePart;
  targets: readonly FurnaceTarget[];
  notices: readonly FurnaceNotice[];
  disabled?: boolean;
  onUpdatePart: (updater: (current: FurnacePart) => FurnacePart) => void;
  onSplitPartManually?: (item: FurnaceItem, part: FurnacePart) => void;
  onSplitPartWithAi?: (item: FurnaceItem, part: FurnacePart) => void;
}) {
  const { t } = useTranslation("distillFurnace");
  const [selectionRange, setSelectionRange] = React.useState<{ start: number; end: number } | null>(
    null,
  );
  const isExcerptOrUnassigned = item.kind === "excerpt" || part.targetId === null;
  const isAllExcerptLocked =
    isExcerptOrUnassigned &&
    part.text.length > 0 &&
    part.locks.length === 1 &&
    part.locks[0].start === 0 &&
    part.locks[0].end === part.text.length;

  const selectedPreview = React.useMemo(() => {
    if (!selectionRange || selectionRange.end <= selectionRange.start) return "";
    const slice = part.text.slice(selectionRange.start, selectionRange.end).replace(/\s+/g, " ");
    return slice.length > 18 ? `${slice.slice(0, 18)}…` : slice;
  }, [part.text, selectionRange]);

  const handleLockSelection = () => {
    if (!selectionRange || selectionRange.end <= selectionRange.start) return;
    const start = snapUtf16Boundary(part.text, selectionRange.start, false);
    const end = snapUtf16Boundary(part.text, selectionRange.end, true);
    if (end <= start) return;
    const nextLock: FurnaceLock = {
      id: createId(),
      start,
      end,
      text: part.text.slice(start, end),
    };
    onUpdatePart((current) => ({
      ...current,
      locks: normalizePartLocks(current.text, [...current.locks, nextLock]),
    }));
    setSelectionRange(null);
  };

  const handleRemoveLock = (lockId: string) => {
    onUpdatePart((current) => ({
      ...current,
      locks: current.locks.filter((l) => l.id !== lockId),
    }));
  };

  const handleToggleWholeOrAll = (checked: boolean) => {
    if (isExcerptOrUnassigned) {
      onUpdatePart((current) => ({
        ...current,
        lockWhole: false,
        locks:
          checked && current.text.length > 0
            ? [{ id: createId(), start: 0, end: current.text.length, text: current.text }]
            : [],
      }));
    } else {
      onUpdatePart((current) => ({ ...current, lockWhole: checked }));
    }
  };

  const handleChangeTarget = (nextTargetId: string | null) => {
    onUpdatePart((current) => {
      // Unassigned parts cannot use lockWhole; convert to full-range lock when moved to unassigned.
      if (nextTargetId === null && current.lockWhole) {
        return {
          ...current,
          targetId: null,
          lockWhole: false,
          locks:
            current.text.length > 0
              ? [{ id: createId(), start: 0, end: current.text.length, text: current.text }]
              : current.locks,
        };
      }
      return { ...current, targetId: nextTargetId };
    });
  };

  const lockInactiveNotice = notices.some((n) => n.kind === "locks_inactive");
  const lostLockIds = new Set(
    notices.filter((n) => n.kind === "lock_lost" && n.lockId).map((n) => n.lockId!),
  );

  return (
    <div className="space-y-2 rounded-md border border-border/70 bg-background/80 p-2.5">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex min-w-0 flex-wrap items-center gap-1.5">
          {part.title.trim() && (
            <span className="truncate text-xs font-semibold text-foreground">{part.title}</span>
          )}
          {part.targetId === null && (
            <Badge
              variant="outline"
              className="border-amber-500/50 text-[10px] text-amber-700 dark:text-amber-300"
            >
              {t("items.unassignedBadge")}
            </Badge>
          )}
        </div>

        <label className="flex min-w-0 items-center gap-1.5 text-xs text-muted-foreground">
          <span className="shrink-0">{t("items.targetBlockLabel")}</span>
          <select
            disabled={disabled}
            aria-label={t("items.targetBlockLabel")}
            title={
              part.targetId
                ? targets.find((tg) => tg.id === part.targetId)?.title
                : t("items.targetUnassigned")
            }
            value={part.targetId ?? ""}
            onChange={(event) => handleChangeTarget(event.target.value || null)}
            className="h-9 min-w-0 flex-1 rounded-md border bg-background px-2 text-xs text-foreground sm:h-7 sm:max-w-60"
          >
            <option value="">{t("items.targetUnassigned")}</option>
            {targets.map((target) => (
              <option key={target.id} value={target.id}>
                {target.title}
              </option>
            ))}
          </select>
        </label>
      </div>

      {/* Whole-block or entire-excerpt lock */}
      <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
        <label className="flex cursor-pointer items-center gap-2">
          <Switch
            checked={isExcerptOrUnassigned ? isAllExcerptLocked : part.lockWhole}
            disabled={disabled}
            onCheckedChange={handleToggleWholeOrAll}
            aria-label={isExcerptOrUnassigned ? t("items.lockAllExcerpt") : t("items.lockWhole")}
          />
          <span className="font-medium text-foreground">
            {isExcerptOrUnassigned ? t("items.lockAllExcerpt") : t("items.lockWhole")}
          </span>
        </label>

        {part.targetId === null && part.text.trim().length > 0 && (
          <div className="flex flex-wrap items-center gap-1.5">
            {onSplitPartManually && (
              <Button
                type="button"
                variant="outline"
                size="xs"
                disabled={disabled}
                onClick={() => onSplitPartManually(item, part)}
              >
                <Scissors className="size-3" />
                <span>{t("items.manualSplitAction")}</span>
              </Button>
            )}
            {onSplitPartWithAi && (
              <Button
                type="button"
                variant="outline"
                size="xs"
                disabled={disabled}
                onClick={() => onSplitPartWithAi(item, part)}
              >
                <Sparkles className="size-3 text-primary" />
                <span>{t("items.aiSplitAction")}</span>
              </Button>
            )}
          </div>
        )}
      </div>

      {part.lockWhole && !isExcerptOrUnassigned && (
        <p className="text-[11px] text-muted-foreground">{t("items.lockWholeHint")}</p>
      )}

      {lockInactiveNotice && part.locks.length > 0 && (
        <p className="flex items-center gap-1 text-[11px] text-amber-700 dark:text-amber-300">
          <Info className="size-3 shrink-0" />
          <span>{t("notices.locks_inactive")}</span>
        </p>
      )}

      {/* Selectable original text for UTF-16 selection locking */}
      <div className="space-y-1.5">
        <div className="flex flex-wrap items-center justify-between gap-1.5">
          <span className="text-[11px] font-medium text-muted-foreground">
            {t("items.selectionLockLabel")}
          </span>
          {selectionRange && selectionRange.end > selectionRange.start ? (
            <Button
              type="button"
              size="xs"
              disabled={disabled}
              onClick={handleLockSelection}
              className="h-6 px-2 text-[11px]"
            >
              <Lock className="size-3" />
              <span className="max-w-44 truncate">
                {t("items.lockSelectionWithPreview", { preview: selectedPreview })}
              </span>
            </Button>
          ) : (
            <span className="text-[11px] text-muted-foreground">{t("items.selectionLockHint")}</span>
          )}
        </div>

        <Textarea
          readOnly
          value={part.text}
          rows={Math.min(8, Math.max(3, part.text.split("\n").length))}
          aria-label={t("items.selectionLockLabel")}
          onSelect={(event) => {
            const el = event.currentTarget;
            const start = el.selectionStart ?? 0;
            const end = el.selectionEnd ?? 0;
            if (end > start) {
              setSelectionRange({ start, end });
            } else {
              setSelectionRange(null);
            }
          }}
          className="cursor-text bg-muted/20 text-xs leading-relaxed"
        />

        {part.locks.length > 0 && (
          <div className="space-y-1.5">
            <LockedTextHighlights text={part.text} locks={part.locks} />
            <div className="flex flex-wrap items-center gap-1.5">
              <span className="text-[11px] font-medium text-muted-foreground">
                {t("items.lockedSpans", { count: part.locks.length })}
              </span>
              {part.locks.map((lock) => {
                const snippet = (lock.text || part.text.slice(lock.start, lock.end)).replace(
                  /\s+/g,
                  " ",
                );
                const short = snippet.length > 24 ? `${snippet.slice(0, 24)}…` : snippet;
                const lost = lostLockIds.has(lock.id);
                return (
                  <span
                    key={lock.id}
                    className={cn(
                      "inline-flex max-w-full items-center gap-1 rounded-md border px-1.5 py-0.5 text-[11px]",
                      lost
                        ? "border-amber-500/60 bg-amber-500/10 text-amber-800 dark:text-amber-200"
                        : "bg-secondary/70 text-secondary-foreground",
                    )}
                  >
                    <Lock className="size-2.5 shrink-0" />
                    <span className="max-w-44 truncate" title={snippet}>
                      {short}
                    </span>
                    <button
                      type="button"
                      disabled={disabled}
                      onClick={() => handleRemoveLock(lock.id)}
                      aria-label={`${t("items.unlockSpan")} ${short}`}
                      className="inline-flex size-4 shrink-0 items-center justify-center rounded-sm text-muted-foreground hover:bg-background hover:text-foreground"
                    >
                      <X className="size-2.5" />
                    </button>
                  </span>
                );
              })}
            </div>
          </div>
        )}
      </div>
    </div>
  );
}

// ---- Inline whole-block lock conflict resolver (shown ONLY on the conflicting target group) ----

export function TargetConflictCard({
  target,
  conflictLockIds,
  items,
  outputLocks,
  disabled,
  onSelectKeepOne,
  onSelectKeepAll,
}: {
  target: FurnaceTarget;
  conflictLockIds: readonly string[];
  items: readonly FurnaceItem[];
  outputLocks: readonly FurnaceOutputLock[];
  disabled?: boolean;
  onSelectKeepOne: (lockId: string) => void;
  onSelectKeepAll: () => void;
}) {
  const { t } = useTranslation("distillFurnace");

  const candidates = React.useMemo(() => {
    const out: Array<{ id: string; label: string; preview: string }> = [];
    for (const lockId of conflictLockIds) {
      const outLock = outputLocks.find((l) => l.id === lockId);
      if (outLock) {
        out.push({
          id: outLock.id,
          label: t("items.outputLocksTitle", { count: 1 }),
          preview: outLock.text.slice(0, 90),
        });
        continue;
      }
      for (const item of items) {
        const part = item.parts.find((p) => p.id === lockId);
        if (part) {
          out.push({
            id: part.id,
            label: item.title || part.title || target.title,
            preview: part.text.slice(0, 90),
          });
          break;
        }
      }
    }
    return out;
  }, [conflictLockIds, items, outputLocks, t, target.title]);

  return (
    <div
      role="region"
      aria-label={t("items.conflictBannerTitle", {
        title: target.title,
        count: conflictLockIds.length,
      })}
      className="space-y-2 rounded-lg border border-amber-500/60 bg-amber-500/10 p-2.5 text-xs"
    >
      <div className="flex items-start gap-2">
        <AlertTriangle className="mt-0.5 size-4 shrink-0 text-amber-600 dark:text-amber-400" />
        <div className="min-w-0">
          <p className="font-semibold text-foreground">
            {t("items.conflictBannerTitle", {
              title: target.title,
              count: conflictLockIds.length,
            })}
          </p>
          <p className="text-muted-foreground">{t("items.conflictBannerDesc")}</p>
        </div>
      </div>

      <div className="space-y-1.5">
        {candidates.map((cand) => {
          const picked = !target.keepAllLocks && target.keepLockId === cand.id;
          return (
            <div
              key={cand.id}
              className="flex flex-wrap items-center justify-between gap-2 rounded-md border bg-background/90 px-2.5 py-1.5"
            >
              <div className="min-w-0 flex-1">
                <p className="truncate font-medium text-foreground">{cand.label}</p>
                <p className="line-clamp-1 text-[11px] text-muted-foreground">{cand.preview}</p>
              </div>
              <Button
                type="button"
                size="xs"
                variant={picked ? "default" : "outline"}
                disabled={disabled}
                onClick={() => onSelectKeepOne(cand.id)}
              >
                {picked ? t("items.conflictSelected") : t("items.conflictKeepOne")}
              </Button>
            </div>
          );
        })}
      </div>

      <Button
        type="button"
        size="xs"
        variant={target.keepAllLocks ? "default" : "outline"}
        disabled={disabled}
        onClick={onSelectKeepAll}
      >
        {t("items.conflictKeepAll")}
      </Button>
    </div>
  );
}

// ---- Material row card ----

function kindLabel(kind: FurnaceItemKind, t: ReturnType<typeof useTranslation<"distillFurnace">>["t"]): string {
  switch (kind) {
    case "style":
      return t("items.kindStyle");
    case "block":
      return t("items.kindBlock");
    case "excerpt":
      return t("items.kindExcerpt");
    case "text":
      return t("items.kindText");
  }
}

function FurnaceItemCard({
  item,
  visibleParts,
  targets,
  weight,
  share,
  extraPercentSummary,
  notices,
  expanded,
  disabled,
  followBusy,
  onToggleExpand,
  onWeightChange,
  onUpdateItem,
  onToggleFollow,
  onRemoveItem,
  onOpenOriginStyle,
  onSplitPartManually,
  onSplitPartWithAi,
}: {
  item: FurnaceItem;
  visibleParts: readonly FurnacePart[];
  targets: readonly FurnaceTarget[];
  weight: number;
  share: FurnaceShare | undefined;
  extraPercentSummary?: string;
  notices: readonly FurnaceNotice[];
  expanded: boolean;
  disabled?: boolean;
  followBusy?: boolean;
  onToggleExpand: () => void;
  onWeightChange: (nextWeight: number) => void;
  onUpdateItem: (updater: (current: FurnaceItem) => FurnaceItem) => void;
  onToggleFollow: (itemId: string, nextFollow: boolean) => void;
  onRemoveItem: (item: FurnaceItem) => void;
  onOpenOriginStyle?: (styleId: string) => void;
  onSplitPartManually?: (item: FurnaceItem, part: FurnacePart) => void;
  onSplitPartWithAi?: (item: FurnaceItem, part: FurnacePart) => void;
}) {
  const { t } = useTranslation("distillFurnace");
  const canFollow = item.kind === "style" || item.kind === "block";
  const hasWholeLock = visibleParts.some((p) => p.lockWhole);
  const totalLocks = visibleParts.reduce((sum, p) => sum + p.locks.length, 0);
  const firstSnippet = visibleParts[0]?.text.trim() ?? "";

  const targetTitleById = React.useMemo(() => {
    const map = new Map<string, string>();
    for (const target of targets) map.set(target.id, target.title);
    return map;
  }, [targets]);

  const targetNames = React.useMemo(() => {
    const seen = new Set<string>();
    const names: string[] = [];
    for (const part of visibleParts) {
      const label = part.targetId
        ? (targetTitleById.get(part.targetId) ?? part.title)
        : t("items.unassignedBadge");
      if (label && !seen.has(label)) {
        seen.add(label);
        names.push(label);
      }
    }
    return names;
  }, [t, targetTitleById, visibleParts]);

  const displayName = item.title.trim() || visibleParts[0]?.title.trim() || kindLabel(item.kind, t);

  return (
    <div className="rounded-lg border bg-card/70 p-2.5 transition-colors">
      <div className="flex items-start gap-2">
        <button
          type="button"
          onClick={onToggleExpand}
          aria-expanded={expanded}
          className="min-w-0 flex-1 text-left focus-visible:outline-2 focus-visible:outline-ring"
        >
          <div className="flex flex-wrap items-center gap-1.5">
            <span className="max-w-full truncate text-sm font-semibold text-foreground">
              {displayName}
            </span>
            <Badge variant="secondary" className="h-4.5 px-1.5 text-[10px] font-normal">
              {kindLabel(item.kind, t)}
            </Badge>
            {targetNames.map((name) => (
              <Badge
                key={name}
                variant="outline"
                className={cn(
                  "h-4.5 px-1.5 text-[10px] font-normal",
                  name === t("items.unassignedBadge") &&
                    "border-amber-500/60 text-amber-700 dark:text-amber-300",
                )}
              >
                {name}
              </Badge>
            ))}
            {hasWholeLock && (
              <Badge variant="default" className="h-4.5 gap-0.5 px-1.5 text-[10px] font-normal">
                <Lock className="size-2.5" />
                {t("items.actionLocked")}
              </Badge>
            )}
            {totalLocks > 0 && (
              <Badge variant="outline" className="h-4.5 gap-0.5 border-amber-500/50 px-1.5 text-[10px] font-normal text-amber-700 dark:text-amber-300">
                <Lock className="size-2.5" />
                {t("items.lockedSpans", { count: totalLocks })}
              </Badge>
            )}
            {canFollow && item.follow && (
              <Badge variant="outline" className="h-4.5 px-1.5 text-[10px] font-normal text-primary">
                {t("items.followOn")}
              </Badge>
            )}
          </div>
          {!expanded && firstSnippet && (
            <p className="mt-0.5 line-clamp-1 text-xs text-muted-foreground">{firstSnippet}</p>
          )}
          {!expanded && extraPercentSummary && (
            <p className="mt-0.5 text-[11px] text-muted-foreground">{extraPercentSummary}</p>
          )}
        </button>

        <div className="flex shrink-0 items-center gap-0.5">
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            className="size-7 text-muted-foreground"
            onClick={onToggleExpand}
            aria-label={expanded ? t("items.collapseText") : t("items.expandText")}
            title={expanded ? t("items.collapseText") : t("items.expandText")}
          >
            {expanded ? <ChevronUp className="size-4" /> : <ChevronDown className="size-4" />}
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            disabled={disabled}
            className="size-7 text-muted-foreground hover:text-destructive"
            onClick={() => onRemoveItem(item)}
            aria-label={`${t("items.removeItem")} ${displayName}`}
            title={t("items.removeItem")}
          >
            <Trash2 className="size-3.5" />
          </Button>
        </div>
      </div>

      {/* Notices on this item */}
      {notices.length > 0 && (
        <div className="mt-1.5 space-y-1">
          {notices.map((notice, idx) => (
            <p
              key={`${notice.kind}-${notice.lockId ?? idx}`}
              className={cn(
                "flex items-center gap-1 rounded px-1.5 py-0.5 text-[11px]",
                notice.kind === "updated"
                  ? "bg-primary/10 text-primary"
                  : "bg-amber-500/10 text-amber-800 dark:text-amber-200",
              )}
            >
              <AlertTriangle className="size-3 shrink-0" />
              <span>{t(`notices.${notice.kind}`)}</span>
            </p>
          ))}
        </div>
      )}

      {/* Weight slider + numeric input + percentage */}
      <WeightControl
        label={displayName}
        weight={weight}
        percent={share?.percent ?? null}
        role={share?.role ?? "active"}
        disabled={disabled}
        onChange={onWeightChange}
      />

      {/* Expanded controls */}
      {expanded && (
        <div className="mt-2.5 space-y-2.5 border-t border-border/60 pt-2.5">
          {visibleParts.map((part) => (
            <FurnacePartDetail
              key={part.id}
              item={item}
              part={part}
              targets={targets}
              notices={notices}
              disabled={disabled}
              onUpdatePart={(updater) =>
                onUpdateItem((current) => ({
                  ...current,
                  parts: current.parts.map((p) => (p.id === part.id ? updater(p) : p)),
                }))
              }
              onSplitPartManually={onSplitPartManually}
              onSplitPartWithAi={onSplitPartWithAi}
            />
          ))}

          {/* Per-item requirement */}
          <SettingsField label={t("items.itemRequirementLabel")}>
            <Textarea
              rows={2}
              disabled={disabled}
              value={item.requirement}
              placeholder={t("items.itemRequirementPlaceholder")}
              onChange={(event) => {
                const nextReq = event.target.value;
                onUpdateItem((current) => ({ ...current, requirement: nextReq }));
              }}
              className="text-xs"
            />
          </SettingsField>

          {/* Follow finalized / Fixed copy + Origin */}
          <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
            {canFollow ? (
              <label className="flex cursor-pointer items-center gap-2">
                <Switch
                  checked={item.follow}
                  disabled={disabled || followBusy}
                  onCheckedChange={(checked) => onToggleFollow(item.id, checked)}
                  aria-label={t("items.followLabel")}
                />
                <span>{t("items.followLabel")}</span>
              </label>
            ) : (
              <span className="text-muted-foreground">{t("items.fixedCopyOnly")}</span>
            )}

            {item.origin?.styleId && (
              <div className="flex items-center gap-1.5 text-muted-foreground">
                <span className="max-w-40 truncate">
                  {t("items.originLabel", { name: item.origin.styleName || item.title })}
                </span>
                {onOpenOriginStyle && (
                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    className="h-6 px-1.5 text-xs"
                    onClick={() => onOpenOriginStyle(item.origin!.styleId)}
                  >
                    <ExternalLink className="size-3" />
                    <span>{t("items.openOrigin")}</span>
                  </Button>
                )}
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  );
}

// ---- Main FurnaceItemsList ----

export interface FurnaceItemsListProps {
  recipe: FurnaceRecipe;
  preview: FurnacePreview | null;
  localPreview: LocalPreviewComputation;
  notices: readonly FurnaceNotice[];
  disabled?: boolean;
  followBusyItemId?: string | null;
  onEditRecipe: (transform: RecipeTransform, immediate?: boolean) => void;
  onToggleFollow: (itemId: string, follow: boolean) => void;
  onRemoveItem: (item: FurnaceItem) => void;
  onOpenAddDialog: (initialTab?: "library" | "paste") => void;
  onOpenOriginStyle?: (styleId: string) => void;
}

function actionBadgeLabel(
  action: FurnaceAction,
  t: ReturnType<typeof useTranslation<"distillFurnace">>["t"],
): string | null {
  switch (action) {
    case "locked":
      return t("items.actionLocked");
    case "reuse":
      return t("items.actionReuse");
    case "conflict":
      return t("items.actionConflict");
    case "empty":
      return t("items.actionEmpty");
    default:
      return null;
  }
}

export function FurnaceItemsList({
  recipe,
  preview,
  localPreview,
  notices,
  disabled = false,
  followBusyItemId = null,
  onEditRecipe,
  onToggleFollow,
  onRemoveItem,
  onOpenAddDialog,
  onOpenOriginStyle,
}: FurnaceItemsListProps) {
  const { t } = useTranslation("distillFurnace");
  const [expandedKeys, setExpandedKeys] = React.useState<Set<string>>(() => new Set());
  const [manualSplitTarget, setManualSplitTarget] = React.useState<{
    item: FurnaceItem;
    part: FurnacePart;
  } | null>(null);
  const [aiSplitTarget, setAiSplitTarget] = React.useState<{
    item: FurnaceItem;
    part: FurnacePart;
  } | null>(null);

  const effectiveTargets: readonly FurnaceTargetPreview[] =
    preview && preview.targets.length > 0 ? preview.targets : localPreview.targets;
  const effectiveUnassigned: readonly FurnaceShare[] =
    preview && preview.unassigned.length > 0 ? preview.unassigned : localPreview.unassigned;

  const targetPreviewById = React.useMemo(() => {
    const map = new Map<string, FurnaceTargetPreview>();
    for (const tp of effectiveTargets) map.set(tp.targetId, tp);
    return map;
  }, [effectiveTargets]);

  const toggleExpand = (key: string) => {
    setExpandedKeys((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const noticesForItem = React.useCallback(
    (itemId: string) => notices.filter((n) => n.itemId === itemId),
    [notices],
  );

  const applySplitToExistingPart = React.useCallback(
    (itemId: string, partId: string, splitParts: readonly DistillFurnaceInputPart[]) => {
      if (splitParts.length === 0) return;
      onEditRecipe((current) => {
        const nextTargets = current.targets.slice();
        const resolveTargetId = (p: DistillFurnaceInputPart): string | null => {
          if (p.key) {
            const byKey = nextTargets.find((tg) => tg.key === p.key);
            if (byKey) return byKey.id;
          }
          const trimmedTitle = p.title.trim();
          if (trimmedTitle) {
            const byTitle = nextTargets.find(
              (tg) => tg.title.trim().toLowerCase() === trimmedTitle.toLowerCase(),
            );
            if (byTitle) return byTitle.id;
            const created: FurnaceTarget = {
              id: createId(),
              key: p.key ?? null,
              title: trimmedTitle,
              enabled: null,
              formatOverride: null,
              keepLockId: null,
              keepAllLocks: false,
            };
            nextTargets.push(created);
            return created.id;
          }
          return null;
        };

        const replacementParts: FurnacePart[] = splitParts
          .filter((p) => p.text.trim().length > 0)
          .map((p) => ({
            id: createId(),
            sourceBlockId: null,
            key: p.key ?? null,
            title: p.title,
            text: p.text,
            targetId: resolveTargetId(p),
            lockWhole: false,
            locks: [],
          }));
        if (replacementParts.length === 0) return current;

        return {
          ...current,
          targets: nextTargets,
          items: current.items.map((it) => {
            if (it.id !== itemId) return it;
            const nextParts: FurnacePart[] = [];
            for (const p of it.parts) {
              if (p.id === partId) nextParts.push(...replacementParts);
              else nextParts.push(p);
            }
            return { ...it, parts: nextParts };
          }),
        };
      }, true);
    },
    [onEditRecipe],
  );

  const handleResolveConflictKeepOne = (targetId: string, lockId: string) => {
    onEditRecipe(
      (current) => ({
        ...current,
        targets: current.targets.map((tg) =>
          tg.id === targetId ? { ...tg, keepLockId: lockId, keepAllLocks: false } : tg,
        ),
      }),
      true,
    );
  };

  const handleResolveConflictKeepAll = (targetId: string) => {
    onEditRecipe(
      (current) => ({
        ...current,
        targets: current.targets.map((tg) =>
          tg.id === targetId ? { ...tg, keepLockId: null, keepAllLocks: true } : tg,
        ),
      }),
      true,
    );
  };

  const handleRemoveOutputLock = (lockId: string) => {
    onEditRecipe(
      (current) => ({
        ...current,
        outputLocks: current.outputLocks.filter((l) => l.id !== lockId),
      }),
      true,
    );
  };

  const targetTitleById = React.useMemo(() => {
    const map = new Map<string, string>();
    for (const target of recipe.targets) map.set(target.id, target.title);
    return map;
  }, [recipe.targets]);

  const unassignedItems = React.useMemo(
    () => recipe.items.filter((item) => item.parts.some((p) => p.targetId === null)),
    [recipe.items],
  );

  // Conflicts shown in overall mode as well (only for conflicting targets).
  const conflictTargets = React.useMemo(
    () =>
      effectiveTargets
        .filter((tp) => tp.action === "conflict" && tp.conflictLockIds.length > 1)
        .map((tp) => ({
          preview: tp,
          target: recipe.targets.find((tg) => tg.id === tp.targetId),
        }))
        .filter((entry): entry is { preview: FurnaceTargetPreview; target: FurnaceTarget } =>
          Boolean(entry.target),
        ),
    [effectiveTargets, recipe.targets],
  );

  return (
    <div className="space-y-3">
      {/* Locked run outputs strip (zero idle footprint) */}
      {recipe.outputLocks.length > 0 && (
        <section className="space-y-1.5 rounded-lg border border-primary/35 bg-primary/5 p-2.5">
          <div className="flex items-center justify-between gap-2">
            <h3 className="flex items-center gap-1.5 text-xs font-semibold text-primary">
              <Lock className="size-3.5" />
              <span>{t("items.outputLocksTitle", { count: recipe.outputLocks.length })}</span>
            </h3>
            <span className="text-[11px] text-muted-foreground">{t("items.outputLocksHint")}</span>
          </div>
          <div className="space-y-1.5">
            {recipe.outputLocks.map((lock) => (
              <div
                key={lock.id}
                className="flex items-start justify-between gap-2 rounded-md border bg-background/90 px-2.5 py-1.5 text-xs"
              >
                <div className="min-w-0 flex-1">
                  <p className="font-medium text-foreground">
                    {targetTitleById.get(lock.targetId) ?? lock.targetId}
                  </p>
                  <p className="line-clamp-2 text-[11px] text-muted-foreground">{lock.text}</p>
                </div>
                <Button
                  type="button"
                  variant="ghost"
                  size="xs"
                  disabled={disabled}
                  onClick={() => handleRemoveOutputLock(lock.id)}
                >
                  <LockOpen className="size-3" />
                  <span>{t("items.unlockOutput")}</span>
                </Button>
              </div>
            ))}
          </div>
        </section>
      )}

      {/* Header + Add button */}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-sm font-semibold text-foreground">
          {t("items.sectionTitle", { count: recipe.items.length })}
        </h2>
        <Button
          type="button"
          variant="outline"
          size="sm"
          disabled={disabled}
          onClick={() => onOpenAddDialog("library")}
        >
          <Plus className="size-4" />
          <span>{t("items.addMaterial")}</span>
        </Button>
      </div>

      {recipe.items.length === 0 && (
        <div className="rounded-lg border border-dashed bg-card/30 px-3 py-6 text-center text-xs text-muted-foreground">
          {t("errors.furnace_empty")}
        </div>
      )}

      {/* Per-block grouped view vs Overall flat view */}
      {recipe.weightMode === "per_block" ? (
        <div className="space-y-3">
          {recipe.targets.map((target) => {
            const members = recipe.items.filter((item) =>
              item.parts.some((p) => p.targetId === target.id),
            );
            const tp = targetPreviewById.get(target.id);
            const hasConflict = tp?.action === "conflict" && tp.conflictLockIds.length > 1;
            if (members.length === 0 && !hasConflict) return null;

            const badgeText = tp ? actionBadgeLabel(tp.action, t) : null;
            return (
              <section key={target.id} className="space-y-1.5">
                <div className="flex flex-wrap items-center gap-1.5 px-0.5">
                  <h3 className="text-xs font-semibold text-foreground">{target.title}</h3>
                  {badgeText && (
                    <Badge
                      variant={tp?.action === "conflict" ? "destructive" : "secondary"}
                      className="h-4.5 px-1.5 text-[10px] font-normal"
                    >
                      {badgeText}
                    </Badge>
                  )}
                </div>

                {hasConflict && tp && (
                  <TargetConflictCard
                    target={target}
                    conflictLockIds={tp.conflictLockIds}
                    items={recipe.items}
                    outputLocks={recipe.outputLocks}
                    disabled={disabled}
                    onSelectKeepOne={(lockId) => handleResolveConflictKeepOne(target.id, lockId)}
                    onSelectKeepAll={() => handleResolveConflictKeepAll(target.id)}
                  />
                )}

                <div className="space-y-2">
                  {members.map((item) => {
                    const cardKey = `${target.id}:${item.id}`;
                    const visibleParts = item.parts.filter((p) => p.targetId === target.id);
                    const weight = clampFurnaceWeight(item.blockWeights[target.id] ?? 1);
                    const share = tp?.shares.find((s) => s.itemId === item.id);
                    return (
                      <FurnaceItemCard
                        key={cardKey}
                        item={item}
                        visibleParts={visibleParts}
                        targets={recipe.targets}
                        weight={weight}
                        share={share}
                        notices={noticesForItem(item.id)}
                        expanded={expandedKeys.has(cardKey)}
                        disabled={disabled}
                        followBusy={followBusyItemId === item.id}
                        onToggleExpand={() => toggleExpand(cardKey)}
                        onWeightChange={(nextWeight) =>
                          onEditRecipe((current) => ({
                            ...current,
                            items: current.items.map((it) =>
                              it.id === item.id
                                ? {
                                    ...it,
                                    blockWeights: { ...it.blockWeights, [target.id]: nextWeight },
                                  }
                                : it,
                            ),
                          }))
                        }
                        onUpdateItem={(updater) =>
                          onEditRecipe((current) => ({
                            ...current,
                            items: current.items.map((it) => (it.id === item.id ? updater(it) : it)),
                          }))
                        }
                        onToggleFollow={onToggleFollow}
                        onRemoveItem={onRemoveItem}
                        onOpenOriginStyle={onOpenOriginStyle}
                        onSplitPartManually={(it, part) => setManualSplitTarget({ item: it, part })}
                        onSplitPartWithAi={(it, part) => setAiSplitTarget({ item: it, part })}
                      />
                    );
                  })}
                </div>
              </section>
            );
          })}

          {/* Unassigned materials section */}
          {unassignedItems.length > 0 && (
            <section className="space-y-1.5 rounded-lg border border-amber-500/45 bg-amber-500/[0.04] p-2.5">
              <div className="space-y-0.5">
                <div className="flex items-center gap-1.5">
                  <AlertTriangle className="size-3.5 text-amber-600 dark:text-amber-400" />
                  <h3 className="text-xs font-semibold text-amber-800 dark:text-amber-200">
                    {t("items.unassignedTitle")}
                  </h3>
                </div>
                <p className="text-[11px] text-muted-foreground">{t("items.unassignedHint")}</p>
              </div>
              <div className="space-y-2">
                {unassignedItems.map((item) => {
                  const cardKey = `unassigned:${item.id}`;
                  const visibleParts = item.parts.filter((p) => p.targetId === null);
                  const weight = clampFurnaceWeight(item.blockWeights[""] ?? 1);
                  const share = effectiveUnassigned.find((s) => s.itemId === item.id);
                  return (
                    <FurnaceItemCard
                      key={cardKey}
                      item={item}
                      visibleParts={visibleParts}
                      targets={recipe.targets}
                      weight={weight}
                      share={share}
                      notices={noticesForItem(item.id)}
                      expanded={expandedKeys.has(cardKey)}
                      disabled={disabled}
                      followBusy={followBusyItemId === item.id}
                      onToggleExpand={() => toggleExpand(cardKey)}
                      onWeightChange={(nextWeight) =>
                        onEditRecipe((current) => ({
                          ...current,
                          items: current.items.map((it) =>
                            it.id === item.id
                              ? { ...it, blockWeights: { ...it.blockWeights, "": nextWeight } }
                              : it,
                          ),
                        }))
                      }
                      onUpdateItem={(updater) =>
                        onEditRecipe((current) => ({
                          ...current,
                          items: current.items.map((it) => (it.id === item.id ? updater(it) : it)),
                        }))
                      }
                      onToggleFollow={onToggleFollow}
                      onRemoveItem={onRemoveItem}
                      onOpenOriginStyle={onOpenOriginStyle}
                      onSplitPartManually={(it, part) => setManualSplitTarget({ item: it, part })}
                      onSplitPartWithAi={(it, part) => setAiSplitTarget({ item: it, part })}
                    />
                  );
                })}
              </div>
            </section>
          )}
        </div>
      ) : (
        /* Overall weight mode */
        <div className="space-y-2">
          {conflictTargets.map(({ target, preview: tp }) => (
            <TargetConflictCard
              key={target.id}
              target={target}
              conflictLockIds={tp.conflictLockIds}
              items={recipe.items}
              outputLocks={recipe.outputLocks}
              disabled={disabled}
              onSelectKeepOne={(lockId) => handleResolveConflictKeepOne(target.id, lockId)}
              onSelectKeepAll={() => handleResolveConflictKeepAll(target.id)}
            />
          ))}

          {unassignedItems.length > 0 && recipe.method === "separate" && (
            <div className="flex items-start gap-2 rounded-lg border border-amber-500/45 bg-amber-500/10 px-2.5 py-2 text-xs text-amber-800 dark:text-amber-200">
              <AlertTriangle className="mt-0.5 size-3.5 shrink-0" />
              <span>{t("items.unassignedHint")}</span>
            </div>
          )}

          {recipe.items.map((item) => {
            const cardKey = `overall:${item.id}`;
            // Find share across targets or unassigned
            const matchingShares = effectiveTargets
              .map((tp) => ({
                title: tp.title,
                share: tp.shares.find((s) => s.itemId === item.id),
              }))
              .filter(
                (entry): entry is { title: string; share: FurnaceShare } =>
                  Boolean(entry.share),
              );
            const unassignedShare = effectiveUnassigned.find((s) => s.itemId === item.id);
            const primaryShare = matchingShares[0]?.share ?? unassignedShare;
            const extraPercentSummary =
              recipe.method === "separate" && matchingShares.length > 1
                ? matchingShares
                    .map((entry) =>
                      entry.share.percent !== null
                        ? `${entry.title} ${entry.share.percent}%`
                        : entry.title,
                    )
                    .join(" · ")
                : undefined;

            return (
              <FurnaceItemCard
                key={cardKey}
                item={item}
                visibleParts={item.parts}
                targets={recipe.targets}
                weight={clampFurnaceWeight(item.overallWeight)}
                share={primaryShare}
                extraPercentSummary={extraPercentSummary}
                notices={noticesForItem(item.id)}
                expanded={expandedKeys.has(cardKey)}
                disabled={disabled}
                followBusy={followBusyItemId === item.id}
                onToggleExpand={() => toggleExpand(cardKey)}
                onWeightChange={(nextWeight) =>
                  onEditRecipe((current) => ({
                    ...current,
                    items: current.items.map((it) =>
                      it.id === item.id ? { ...it, overallWeight: nextWeight } : it,
                    ),
                  }))
                }
                onUpdateItem={(updater) =>
                  onEditRecipe((current) => ({
                    ...current,
                    items: current.items.map((it) => (it.id === item.id ? updater(it) : it)),
                  }))
                }
                onToggleFollow={onToggleFollow}
                onRemoveItem={onRemoveItem}
                onOpenOriginStyle={onOpenOriginStyle}
                onSplitPartManually={(it, part) => setManualSplitTarget({ item: it, part })}
                onSplitPartWithAi={(it, part) => setAiSplitTarget({ item: it, part })}
              />
            );
          })}
        </div>
      )}

      {/* Manual splitter dialog for an existing unassigned part */}
      {manualSplitTarget && (
        <ManualSplitDialog
          open
          initialText={manualSplitTarget.part.text}
          targets={recipe.targets}
          onClose={() => setManualSplitTarget(null)}
          onApply={(parts) => {
            applySplitToExistingPart(manualSplitTarget.item.id, manualSplitTarget.part.id, parts);
            setManualSplitTarget(null);
          }}
        />
      )}

      {/* D's AI Split dialog for an existing unassigned part */}
      {aiSplitTarget && (
        <TextSplitDialog
          text={aiSplitTarget.part.text}
          targets={
            recipe.targets.length > 0
              ? recipe.targets.map((tg) => ({ key: tg.key, title: tg.title }))
              : undefined
          }
          onDone={(parts) => {
            applySplitToExistingPart(aiSplitTarget.item.id, aiSplitTarget.part.id, parts);
            setAiSplitTarget(null);
          }}
          onDismiss={() => setAiSplitTarget(null)}
        />
      )}
    </div>
  );
}

// ---- Manual text split editor (shared by AddMaterialDialog and existing unassigned part split) ----

interface ManualPartDraft {
  id: string;
  targetId: string;
  title: string;
  text: string;
}

function splitTextByHeadings(text: string): Array<{ title: string; text: string }> {
  const lines = text.split("\n");
  const sections: Array<{ title: string; lines: string[] }> = [];
  let current: { title: string; lines: string[] } = { title: "", lines: [] };
  for (const line of lines) {
    const headingMatch = line.match(/^#{1,3}\s+(?:\d+[.、]\s*)?(.+?)\s*$/);
    if (headingMatch) {
      if (current.title || current.lines.join("\n").trim()) {
        sections.push(current);
      }
      current = { title: headingMatch[1].trim(), lines: [] };
    } else {
      current.lines.push(line);
    }
  }
  if (current.title || current.lines.join("\n").trim()) {
    sections.push(current);
  }
  return sections
    .map((s) => ({ title: s.title, text: s.lines.join("\n").trim() }))
    .filter((s) => s.text.length > 0);
}

function splitTextByBlankLines(text: string): Array<{ title: string; text: string }> {
  return text
    .split(/\n{2,}/)
    .map((chunk) => chunk.trim())
    .filter((chunk) => chunk.length > 0)
    .map((chunk) => ({ title: "", text: chunk }));
}

function ManualSplitEditor({
  parts,
  targets,
  onChange,
}: {
  parts: readonly ManualPartDraft[];
  targets: readonly FurnaceTarget[];
  onChange: (next: ManualPartDraft[]) => void;
}) {
  const { t } = useTranslation("distillFurnace");
  const textareaRefs = React.useRef<Map<string, HTMLTextAreaElement>>(new Map());

  const splitAtCursor = (partId: string) => {
    const idx = parts.findIndex((p) => p.id === partId);
    if (idx < 0) return;
    const part = parts[idx];
    const el = textareaRefs.current.get(partId);
    const pos = el?.selectionStart ?? Math.floor(part.text.length / 2);
    const snapped = snapUtf16Boundary(part.text, pos, false);
    if (snapped <= 0 || snapped >= part.text.length) return;
    const first = part.text.slice(0, snapped).trimEnd();
    const second = part.text.slice(snapped).trimStart();
    if (!first || !second) return;
    const next = parts.slice();
    next.splice(
      idx,
      1,
      { ...part, text: first },
      { id: createId(), targetId: "", title: "", text: second },
    );
    onChange(next);
  };

  const applyAutoSplit = (mode: "headings" | "blank") => {
    const combined = parts.map((p) => p.text).join("\n\n").trim();
    if (!combined) return;
    const chunks =
      mode === "headings" ? splitTextByHeadings(combined) : splitTextByBlankLines(combined);
    if (chunks.length === 0) return;
    onChange(
      chunks.map((c) => {
        const matchedTarget = c.title
          ? targets.find(
              (tg) => tg.title.trim().toLowerCase() === c.title.trim().toLowerCase(),
            )
          : undefined;
        return {
          id: createId(),
          targetId: matchedTarget?.id ?? "",
          title: matchedTarget?.title ?? c.title,
          text: c.text,
        };
      }),
    );
  };

  return (
    <div className="space-y-2">
      <p className="text-xs text-muted-foreground">{t("addDialog.manualSplitHint")}</p>
      <div className="flex flex-wrap items-center gap-1.5">
        <Button type="button" variant="outline" size="xs" onClick={() => applyAutoSplit("headings")}>
          {t("addDialog.splitByHeading")}
        </Button>
        <Button type="button" variant="outline" size="xs" onClick={() => applyAutoSplit("blank")}>
          {t("addDialog.splitByBlankLine")}
        </Button>
        <Button
          type="button"
          variant="outline"
          size="xs"
          onClick={() =>
            onChange([...parts, { id: createId(), targetId: "", title: "", text: "" }])
          }
        >
          <Plus className="size-3" />
          <span>{t("addDialog.addPart")}</span>
        </Button>
      </div>

      <div className="max-h-[42dvh] space-y-2 overflow-y-auto pr-0.5">
        {parts.map((part, index) => (
          <div key={part.id} className="space-y-1.5 rounded-md border bg-card/50 p-2">
            <div className="flex flex-wrap items-center gap-1.5">
              <select
                aria-label={t("items.targetBlockLabel")}
                value={part.targetId}
                onChange={(event) => {
                  const nextId = event.target.value;
                  const matched = targets.find((tg) => tg.id === nextId);
                  onChange(
                    parts.map((p) =>
                      p.id === part.id
                        ? { ...p, targetId: nextId, title: matched?.title ?? p.title }
                        : p,
                    ),
                  );
                }}
                className="h-7 rounded-md border bg-background px-1.5 text-xs"
              >
                <option value="">{t("items.targetUnassigned")}</option>
                {targets.map((tg) => (
                  <option key={tg.id} value={tg.id}>
                    {tg.title}
                  </option>
                ))}
              </select>

              <Input
                value={part.title}
                onChange={(event) =>
                  onChange(
                    parts.map((p) => (p.id === part.id ? { ...p, title: event.target.value } : p)),
                  )
                }
                placeholder={t("addDialog.partTitlePlaceholder")}
                className="h-7 min-w-28 flex-1 text-xs"
              />

              <Button
                type="button"
                variant="ghost"
                size="xs"
                onClick={() => splitAtCursor(part.id)}
                title={t("addDialog.splitAtCursor")}
              >
                <Scissors className="size-3" />
                <span>{t("addDialog.splitAtCursor")}</span>
              </Button>

              {index > 0 && (
                <Button
                  type="button"
                  variant="ghost"
                  size="xs"
                  onClick={() => {
                    const prev = parts[index - 1];
                    const mergedText = [prev.text, part.text].filter(Boolean).join("\n\n");
                    const next = parts.slice();
                    next[index - 1] = { ...prev, text: mergedText };
                    next.splice(index, 1);
                    onChange(next);
                  }}
                >
                  {t("addDialog.mergeWithPrev")}
                </Button>
              )}

              {parts.length > 1 && (
                <Button
                  type="button"
                  variant="ghost"
                  size="icon-sm"
                  className="size-7 text-muted-foreground hover:text-destructive"
                  aria-label={t("addDialog.removePart")}
                  onClick={() => onChange(parts.filter((p) => p.id !== part.id))}
                >
                  <Trash2 className="size-3.5" />
                </Button>
              )}
            </div>

            <Textarea
              ref={(el) => {
                if (el) textareaRefs.current.set(part.id, el);
                else textareaRefs.current.delete(part.id);
              }}
              rows={Math.min(7, Math.max(2, part.text.split("\n").length))}
              value={part.text}
              onChange={(event) =>
                onChange(
                  parts.map((p) => (p.id === part.id ? { ...p, text: event.target.value } : p)),
                )
              }
              className="text-xs leading-relaxed"
            />
          </div>
        ))}
      </div>
    </div>
  );
}

function toInputParts(
  drafts: readonly ManualPartDraft[],
  targets: readonly FurnaceTarget[],
): DistillFurnaceInputPart[] {
  return drafts
    .filter((d) => d.text.trim().length > 0)
    .map((d) => {
      const matched = d.targetId ? targets.find((tg) => tg.id === d.targetId) : undefined;
      return {
        title: matched?.title ?? d.title.trim(),
        key: matched?.key ?? null,
        text: d.text,
      };
    });
}

function ManualSplitDialog({
  open,
  initialText,
  targets,
  onClose,
  onApply,
}: {
  open: boolean;
  initialText: string;
  targets: readonly FurnaceTarget[];
  onClose: () => void;
  onApply: (parts: DistillFurnaceInputPart[]) => void;
}) {
  const { t } = useTranslation("distillFurnace");
  const { t: td } = useTranslation("distill");
  const [drafts, setDrafts] = React.useState<ManualPartDraft[]>(() => [
    { id: createId(), targetId: "", title: "", text: initialText },
  ]);

  const validParts = React.useMemo(() => toInputParts(drafts, targets), [drafts, targets]);

  return (
    <DistillSideSheet
      open={open}
      onOpenChange={(next) => {
        if (!next) onClose();
      }}
      size="lg"
      title={t("addDialog.manualSplitTitle")}
      footer={
        <>
          <Button type="button" variant="outline" className={TOUCH_BTN_CLASS} onClick={onClose}>
            {td("common.cancel")}
          </Button>
          <BlockedActionButton
            type="button"
            blockedReason={validParts.length === 0 ? t("addDialog.textRequired") : null}
            onClick={() => onApply(validParts)}
          >
            {t("addDialog.manualSplitSubmit")}
          </BlockedActionButton>
        </>
      }
    >
      <ManualSplitEditor parts={drafts} targets={targets} onChange={setDrafts} />
    </DistillSideSheet>
  );
}

// ---- Add Material Dialog (Library picker + Direct/Paste with As-is / Manual / AI Split) ----

export interface FurnaceAddMaterialDialogProps {
  open: boolean;
  initialTab?: "library" | "paste";
  styles: readonly DistillStyleSummary[];
  targets: readonly FurnaceTarget[];
  busy?: boolean;
  onOpenChange: (open: boolean) => void;
  onAddInputs: (inputs: FurnaceInput[]) => Promise<void> | void;
}

export function FurnaceAddMaterialDialog({
  open,
  initialTab = "library",
  styles,
  targets,
  busy = false,
  onOpenChange,
  onAddInputs,
}: FurnaceAddMaterialDialogProps) {
  const { t } = useTranslation("distillFurnace");
  const { t: td } = useTranslation("distill");

  const [tab, setTab] = React.useState<"library" | "paste">(initialTab);
  const [search, setSearch] = React.useState("");
  const [pickedBlocks, setPickedBlocks] = React.useState<
    Array<{ styleId: string; styleName: string; blockId: string; blockKey: string | null; blockTitle: string }>
  >([]);

  const [pasteName, setPasteName] = React.useState("");
  const [pasteText, setPasteText] = React.useState("");
  const [splitMode, setSplitMode] = React.useState<"as_is" | "manual" | "ai">("as_is");
  const [asIsTargetId, setAsIsTargetId] = React.useState("");
  const [manualParts, setManualParts] = React.useState<ManualPartDraft[]>([]);
  const [aiSplitOpen, setAiSplitOpen] = React.useState(false);

  const pasteDraftKey = "furnace:add-paste";
  const hasPasteDraft =
    pasteName.trim().length > 0 ||
    pasteText.trim().length > 0 ||
    manualParts.some((p) => p.text.trim().length > 0);

  React.useEffect(() => {
    if (!open) return;
    setTab(initialTab);
    setSearch("");
    setPickedBlocks([]);
    const saved = readDistillLocalDraft<{
      pasteName: string;
      pasteText: string;
      splitMode: "as_is" | "manual" | "ai";
      asIsTargetId: string;
      manualParts: ManualPartDraft[];
    }>(pasteDraftKey);
    if (saved) {
      setPasteName(saved.pasteName ?? "");
      setPasteText(saved.pasteText ?? "");
      setSplitMode(saved.splitMode ?? "as_is");
      setAsIsTargetId(saved.asIsTargetId ?? "");
      setManualParts(Array.isArray(saved.manualParts) ? saved.manualParts : []);
    } else {
      setPasteName("");
      setPasteText("");
      setSplitMode("as_is");
      setAsIsTargetId("");
      setManualParts([]);
    }
    setAiSplitOpen(false);
  }, [initialTab, open]);

  React.useEffect(() => {
    if (!open) return;
    if (!hasPasteDraft) {
      clearDistillLocalDraft(pasteDraftKey);
      return;
    }
    writeDistillLocalDraft(pasteDraftKey, {
      pasteName,
      pasteText,
      splitMode,
      asIsTargetId,
      manualParts,
    });
  }, [asIsTargetId, hasPasteDraft, manualParts, open, pasteName, pasteText, splitMode]);

  useBeforeUnloadGuard(open && hasPasteDraft);

  const filteredStyles = React.useMemo(() => {
    const q = search.trim().toLocaleLowerCase();
    if (!q) return styles;
    return styles.filter(
      (s) =>
        s.name.toLocaleLowerCase().includes(q) ||
        s.summary.toLocaleLowerCase().includes(q) ||
        s.effectiveSummary.toLocaleLowerCase().includes(q) ||
        s.blocks.some((b) => b.title.toLocaleLowerCase().includes(q)),
    );
  }, [search, styles]);

  const stylesById = React.useMemo(
    () => new Map(styles.map((s) => [s.id, s])),
    [styles],
  );

  const togglePickedBlock = (style: DistillStyleSummary, blockId: string, blockKey: string | null, blockTitle: string) => {
    setPickedBlocks((prev) => {
      const exists = prev.some((p) => p.styleId === style.id && p.blockId === blockId);
      if (exists) return prev.filter((p) => !(p.styleId === style.id && p.blockId === blockId));
      return [
        ...prev,
        {
          styleId: style.id,
          styleName: style.name.trim() || td("library.untitled"),
          blockId,
          blockKey,
          blockTitle,
        },
      ];
    });
  };

  const handleSubmitPickedBlocks = async () => {
    if (pickedBlocks.length === 0) return;
    const selectionItems = pickedBlocks.map((p) => ({
      key: `block:${p.styleId}:${p.blockId}`,
      styleId: p.styleId,
      styleName: p.styleName,
      scope: "block" as const,
      blockId: p.blockId,
      blockKey: p.blockKey,
      blockTitle: p.blockTitle,
    }));
    const inputs = buildFurnaceInputsFromSelection(selectionItems, stylesById);
    if (inputs.length === 0) return;
    await onAddInputs(inputs);
    onOpenChange(false);
  };

  const handleAddWholeStyle = async (styleId: string) => {
    await onAddInputs([{ kind: "style", styleId }]);
    onOpenChange(false);
  };

  const handleSwitchSplitMode = (nextMode: "as_is" | "manual" | "ai") => {
    if (nextMode === "manual" && manualParts.length === 0) {
      setManualParts([{ id: createId(), targetId: asIsTargetId, title: "", text: pasteText }]);
    }
    setSplitMode(nextMode);
  };

  const handleSubmitPaste = async () => {
    if (splitMode === "manual") {
      const parts = toInputParts(manualParts, targets);
      if (parts.length === 0) {
        toast.info(t("addDialog.textRequired"));
        return;
      }
      await onAddInputs([{ kind: "text", title: pasteName.trim(), parts }]);
      clearDistillLocalDraft(pasteDraftKey);
      onOpenChange(false);
      return;
    }

    if (!pasteText.trim()) {
      toast.info(t("addDialog.textRequired"));
      return;
    }

    if (splitMode === "ai") {
      setAiSplitOpen(true);
      return;
    }

    const matchedTarget = asIsTargetId ? targets.find((tg) => tg.id === asIsTargetId) : undefined;
    await onAddInputs([
      {
        kind: "text",
        title: pasteName.trim(),
        parts: [
          {
            title: matchedTarget?.title ?? "",
            key: matchedTarget?.key ?? null,
            text: pasteText,
          },
        ],
      },
    ]);
    clearDistillLocalDraft(pasteDraftKey);
    onOpenChange(false);
  };

  const pasteBlockedReason =
    splitMode === "manual"
      ? toInputParts(manualParts, targets).length === 0
        ? t("addDialog.textRequired")
        : null
      : !pasteText.trim()
        ? t("addDialog.textRequired")
        : null;

  return (
    <>
      <DistillSideSheet
        open={open && !aiSplitOpen}
        onOpenChange={(next) => {
          if (!next && !aiSplitOpen && !busy) onOpenChange(false);
        }}
        size="lg"
        dismissDisabled={busy}
        title={t("addDialog.title")}
        footer={
          tab === "library" ? (
            <>
              <Button
                type="button"
                variant="outline"
                disabled={busy}
                className={TOUCH_BTN_CLASS}
                onClick={() => onOpenChange(false)}
              >
                {td("common.cancel")}
              </Button>
              <BlockedActionButton
                type="button"
                busy={busy}
                blockedReason={
                  pickedBlocks.length === 0 ? td("multiselect.emptySelection") : null
                }
                onClick={() => void handleSubmitPickedBlocks()}
              >
                {t("addDialog.selectedBlocksCount", { count: pickedBlocks.length })}
              </BlockedActionButton>
            </>
          ) : (
            <>
              <Button
                type="button"
                variant="outline"
                disabled={busy}
                className={TOUCH_BTN_CLASS}
                onClick={() => onOpenChange(false)}
              >
                {td("common.cancel")}
              </Button>
              <BlockedActionButton
                type="button"
                busy={busy}
                blockedReason={pasteBlockedReason}
                onClick={() => void handleSubmitPaste()}
              >
                {splitMode === "ai" ? t("addDialog.startAiSplit") : t("addDialog.submitPaste")}
              </BlockedActionButton>
            </>
          )
        }
      >
        <div className="space-y-3">
          <DistillSegmented
            value={tab}
            onChange={setTab}
            options={[
              { value: "library", label: t("addDialog.tabLibrary") },
              { value: "paste", label: t("addDialog.tabPaste") },
            ]}
          />

          {tab === "library" ? (
            <div className="space-y-2.5">
              <div className="relative">
                <Search className="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground" />
                <Input
                  type="search"
                  value={search}
                  onChange={(event) => setSearch(event.target.value)}
                  placeholder={t("addDialog.searchPlaceholder")}
                  aria-label={t("addDialog.searchPlaceholder")}
                  className="h-9 pl-8 text-sm sm:h-8"
                />
              </div>

              {styles.length === 0 ? (
                <p className="py-6 text-center text-sm text-muted-foreground">
                  {t("addDialog.emptyLibrary")}
                </p>
              ) : filteredStyles.length === 0 ? (
                <p className="py-6 text-center text-sm text-muted-foreground">
                  {t("addDialog.noSearchMatch")}
                </p>
              ) : (
                <div className="space-y-2">
                  {filteredStyles.map((style) => {
                    const name = style.name.trim() || td("library.untitled");
                    const contentBlocks = style.blocks.filter(
                      (b) => b.enabled && (b.hasContent || b.preview.trim().length > 0),
                    );
                    return (
                      <div key={style.id} className="space-y-1.5 rounded-lg border bg-card/60 p-2.5">
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <span className="min-w-0 flex-1 truncate text-sm font-semibold">
                            {name}
                          </span>
                          <Button
                            type="button"
                            variant="outline"
                            size="xs"
                            className={TOUCH_BTN_CLASS}
                            disabled={busy || contentBlocks.length === 0}
                            onClick={() => void handleAddWholeStyle(style.id)}
                          >
                            {t("addDialog.addWholeStyle")}
                          </Button>
                        </div>
                        {contentBlocks.length > 0 ? (
                          <div className="flex flex-wrap gap-1.5">
                            {contentBlocks.map((block) => {
                              const picked = pickedBlocks.some(
                                (p) => p.styleId === style.id && p.blockId === block.id,
                              );
                              const label = resolveBlockDisplayTitle(block, td);
                              return (
                                <button
                                  key={block.id}
                                  type="button"
                                  aria-pressed={picked}
                                  onClick={() =>
                                    togglePickedBlock(style, block.id, block.key ?? null, label)
                                  }
                                  className={cn(
                                    "min-h-9 rounded-md border px-2.5 py-1 text-xs transition-colors sm:min-h-7",
                                    picked
                                      ? "border-primary bg-primary/15 font-medium text-primary"
                                      : "bg-background text-muted-foreground hover:bg-accent hover:text-foreground",
                                  )}
                                >
                                  {label}
                                </button>
                              );
                            })}
                          </div>
                        ) : (
                          <p className="text-xs text-muted-foreground">
                            {t("entry.noContentBlocks")}
                          </p>
                        )}
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          ) : (
            <div className="space-y-3">
              <SettingsField label={t("addDialog.nameLabel")}>
                <Input
                  value={pasteName}
                  onChange={(event) => setPasteName(event.target.value)}
                  placeholder={t("addDialog.namePlaceholder")}
                  disabled={busy}
                />
              </SettingsField>

              <div className="space-y-1.5">
                <span className="text-sm font-medium">{t("addDialog.splitModeLabel")}</span>
                <DistillSegmented
                  value={splitMode}
                  onChange={handleSwitchSplitMode}
                  options={[
                    { value: "as_is", label: t("addDialog.splitModeAsIs") },
                    { value: "manual", label: t("addDialog.splitModeManual") },
                    { value: "ai", label: t("addDialog.splitModeAi") },
                  ]}
                />
              </div>

              {splitMode === "manual" ? (
                <ManualSplitEditor
                  parts={manualParts}
                  targets={targets}
                  onChange={setManualParts}
                />
              ) : (
                <>
                  {splitMode === "as_is" && (
                    <SettingsField label={t("addDialog.asIsTargetLabel")}>
                      <select
                        aria-label={t("addDialog.asIsTargetLabel")}
                        value={asIsTargetId}
                        disabled={busy}
                        onChange={(event) => setAsIsTargetId(event.target.value)}
                        className="h-10 w-full rounded-md border bg-background px-2 text-sm sm:h-9"
                      >
                        <option value="">{t("items.targetUnassigned")}</option>
                        {targets.map((tg) => (
                          <option key={tg.id} value={tg.id}>
                            {tg.title}
                          </option>
                        ))}
                      </select>
                    </SettingsField>
                  )}

                  {splitMode === "ai" && (
                    <p className="text-xs text-muted-foreground">{t("addDialog.aiSplitDesc")}</p>
                  )}

                  <SettingsField label={t("addDialog.textLabel")}>
                    <Textarea
                      rows={6}
                      disabled={busy}
                      value={pasteText}
                      onChange={(event) => setPasteText(event.target.value)}
                      placeholder={t("addDialog.textPlaceholder")}
                      className="text-sm leading-relaxed"
                    />
                  </SettingsField>
                </>
              )}
            </div>
          )}
        </div>
      </DistillSideSheet>

      {aiSplitOpen && (
        <TextSplitDialog
          text={pasteText}
          targets={
            targets.length > 0
              ? targets.map((tg) => ({ key: tg.key, title: tg.title }))
              : undefined
          }
          onDone={(parts) => {
            setAiSplitOpen(false);
            if (parts.length > 0) {
              void Promise.resolve(
                onAddInputs([{ kind: "text", title: pasteName.trim(), parts }]),
              ).then(() => {
                clearDistillLocalDraft(pasteDraftKey);
                onOpenChange(false);
              });
            }
          }}
          onDismiss={() => setAiSplitOpen(false)}
        />
      )}
    </>
  );
}
