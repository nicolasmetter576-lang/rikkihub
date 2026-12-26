import * as React from "react";
import { AlertTriangle, Check, Copy, CopyPlus, Loader2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { copyTextToClipboard } from "~/lib/clipboard";
import {
  SettingsDialogContent,
  SettingsSegmented,
} from "@overlay/components/settings/settings-ui";
import type { DistillBlock } from "@overlay/lib/distill-types";
import type {
  DistillEditorConflictItem,
  DistillEditorConflictState,
} from "./editor-buffer";

export type ConflictResolutionChoice = "mine" | "latest";

export interface DistillConflictDialogProps {
  open: boolean;
  conflict: DistillEditorConflictState | null;
  busy: boolean;
  onOpenChange: (open: boolean) => void;
  onResolve: (
    resolvedBlocks: DistillBlock[],
    forceOverwriteBlockIds: string[],
    forceOverwriteFields: string[],
  ) => Promise<void>;
  onSaveCopy: () => Promise<void>;
}

function resolveBlocksFromChoices(
  conflict: DistillEditorConflictState,
  choices: ReadonlyMap<string, ConflictResolutionChoice>,
): {
  resolvedBlocks: DistillBlock[];
  forceOverwriteBlockIds: string[];
  forceOverwriteFields: string[];
} {
  const blockMap = new Map<string, DistillBlock>(
    conflict.mergedBlocks.map((block) => [block.id, { ...block }]),
  );
  const localById = new Map<string, DistillBlock>(
    conflict.localDraftBlocks.map((block) => [block.id, block]),
  );
  const forceBlockIds = new Set<string>();
  const forceFields = new Set<string>();

  for (const item of conflict.conflicts) {
    const choice = choices.get(item.key) ?? "mine";
    if (choice === "mine") {
      if (item.blockId) {
        forceBlockIds.add(item.blockId);
      } else {
        forceFields.add(item.field);
      }
    }

    if (!item.blockId) continue;
    const existing = blockMap.get(item.blockId);
    const localBlock = item.incomingBlock ?? localById.get(item.blockId) ?? null;
    const serverBlock = item.currentBlock ?? null;

    if (item.field === "block.title" || item.field === "title") {
      if (existing) {
        existing.title = choice === "mine" ? item.incomingValue : item.currentValue;
      }
      continue;
    }

    if (item.field === "block.enabled" || item.field === "enabled") {
      if (existing) {
        existing.enabled =
          (choice === "mine" ? item.incomingValue : item.currentValue) === "true";
      }
      continue;
    }

    if (item.field === "block.content" || item.field === "content") {
      if (existing) {
        existing.content = choice === "mine" ? item.incomingValue : item.currentValue;
      } else if (choice === "mine" && localBlock) {
        blockMap.set(item.blockId, { ...localBlock, content: item.incomingValue });
      } else if (choice === "latest" && serverBlock) {
        blockMap.set(item.blockId, { ...serverBlock, content: item.currentValue });
      }
      continue;
    }

    if (item.field === "block.formatOverride" || item.field === "formatOverride") {
      if (existing) {
        existing.formatOverride =
          choice === "mine"
            ? (localBlock?.formatOverride ?? existing.formatOverride ?? null)
            : (serverBlock?.formatOverride ?? existing.formatOverride ?? null);
      }
      continue;
    }

    if (choice === "mine") {
      if (localBlock) {
        blockMap.set(item.blockId, {
          ...(existing ?? localBlock),
          content: item.incomingValue,
          title: existing?.title ?? localBlock.title,
          enabled: existing?.enabled ?? localBlock.enabled,
        });
      } else {
        blockMap.delete(item.blockId);
      }
    } else if (serverBlock) {
      blockMap.set(item.blockId, {
        ...(existing ?? serverBlock),
        content: item.currentValue,
        title: existing?.title ?? serverBlock.title,
        enabled: existing?.enabled ?? serverBlock.enabled,
      });
    } else if (existing) {
      blockMap.delete(item.blockId);
    }
  }

  const ordered: DistillBlock[] = [];
  const seen = new Set<string>();
  for (const block of conflict.mergedBlocks) {
    const live = blockMap.get(block.id);
    if (live && !seen.has(live.id)) {
      seen.add(live.id);
      ordered.push({ ...live, orderIndex: ordered.length });
    }
  }
  for (const block of conflict.localDraftBlocks) {
    const live = blockMap.get(block.id);
    if (live && !seen.has(live.id)) {
      seen.add(live.id);
      ordered.push({ ...live, orderIndex: ordered.length });
    }
  }

  return {
    resolvedBlocks: ordered,
    forceOverwriteBlockIds: Array.from(forceBlockIds),
    forceOverwriteFields: Array.from(forceFields),
  };
}

function ConflictSideBox({
  label,
  text,
  tone,
}: {
  label: string;
  text: string;
  tone: "base" | "current" | "incoming";
}) {
  const { t } = useTranslation("distill");

  const handleCopy = async () => {
    if (!text) return;
    try {
      await copyTextToClipboard(text);
      toast.success(t("common.copied"));
    } catch {
      toast.error(t("library.copyFailed"));
    }
  };

  return (
    <div
      className={
        tone === "current"
          ? "flex min-w-0 flex-col rounded-md border border-amber-500/40 bg-amber-500/5 p-2"
          : tone === "incoming"
            ? "flex min-w-0 flex-col rounded-md border border-primary/40 bg-primary/5 p-2"
            : "flex min-w-0 flex-col rounded-md border bg-muted/40 p-2"
      }
    >
      <div className="mb-1 flex items-center justify-between gap-1">
        <span className="text-[11px] font-medium text-muted-foreground">{label}</span>
        {text.length > 0 && (
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            className="size-6"
            onClick={() => void handleCopy()}
            aria-label={`${t("common.copy")} ${label}`}
            title={t("common.copy")}
          >
            <Copy className="size-3" />
          </Button>
        )}
      </div>
      <pre className="max-h-40 overflow-auto whitespace-pre-wrap break-words font-sans text-xs leading-relaxed text-foreground">
        {text || "—"}
      </pre>
    </div>
  );
}

export function DistillConflictDialog({
  open,
  conflict,
  busy,
  onOpenChange,
  onResolve,
  onSaveCopy,
}: DistillConflictDialogProps) {
  const { t } = useTranslation("distill");
  const [choices, setChoices] = React.useState<Map<string, ConflictResolutionChoice>>(
    () => new Map(),
  );

  React.useEffect(() => {
    if (!conflict) return;
    const initial = new Map<string, ConflictResolutionChoice>();
    for (const item of conflict.conflicts) {
      initial.set(item.key, "mine");
    }
    setChoices(initial);
  }, [conflict]);

  const setItemChoice = (item: DistillEditorConflictItem, choice: ConflictResolutionChoice) => {
    setChoices((prev) => {
      const next = new Map(prev);
      next.set(item.key, choice);
      return next;
    });
  };

  const handleConfirm = async () => {
    if (!conflict || busy) return;
    const { resolvedBlocks, forceOverwriteBlockIds, forceOverwriteFields } =
      resolveBlocksFromChoices(conflict, choices);
    await onResolve(resolvedBlocks, forceOverwriteBlockIds, forceOverwriteFields);
  };

  return (
    <Dialog open={open && conflict !== null} onOpenChange={onOpenChange}>
      <SettingsDialogContent className="sm:max-w-4xl">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <AlertTriangle className="size-4 text-amber-500" />
            <span>{t("editor.conflictTitle")}</span>
          </DialogTitle>
          <DialogDescription>{t("editor.conflictDesc")}</DialogDescription>
        </DialogHeader>

        {conflict && (
          <div className="space-y-3">
            {conflict.conflicts.map((item) => {
              const selected = choices.get(item.key) ?? "mine";
              return (
                <section
                  key={item.key}
                  data-distill-conflict-item={item.key}
                  className="space-y-2 rounded-lg border p-3"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex min-w-0 items-center gap-2">
                      <span className="truncate text-sm font-semibold">
                        {item.blockTitle || item.field}
                      </span>
                      <Badge variant="outline" className="text-[11px]">
                        {item.field}
                      </Badge>
                    </div>

                    <SettingsSegmented
                      value={selected}
                      onChange={(val) => setItemChoice(item, val)}
                      options={[
                        { value: "mine", label: t("editor.conflictKeepMine") },
                        { value: "latest", label: t("editor.conflictKeepLatest") },
                      ]}
                    />
                  </div>

                  <div className="grid gap-2 md:grid-cols-3">
                    <ConflictSideBox
                      label={t("editor.conflictBase")}
                      text={item.baseValue}
                      tone="base"
                    />
                    <ConflictSideBox
                      label={t("editor.conflictCurrent")}
                      text={item.currentValue}
                      tone="current"
                    />
                    <ConflictSideBox
                      label={t("editor.conflictIncoming")}
                      text={item.incomingValue}
                      tone="incoming"
                    />
                  </div>
                </section>
              );
            })}
          </div>
        )}

        <DialogFooter className="flex-wrap gap-2">
          <Button
            type="button"
            variant="outline"
            disabled={busy}
            className="mr-auto"
            onClick={() => void onSaveCopy()}
          >
            <CopyPlus className="size-4" />
            <span>{t("editor.conflictSaveCopy")}</span>
          </Button>

          <Button
            type="button"
            variant="outline"
            disabled={busy}
            onClick={() => onOpenChange(false)}
          >
            {t("common.cancel")}
          </Button>
          <Button type="button" disabled={busy || !conflict} onClick={() => void handleConfirm()}>
            {busy ? (
              <Loader2 className="size-4 motion-safe:animate-spin" />
            ) : (
              <Check className="size-4" />
            )}
            <span>{t("common.confirm")}</span>
          </Button>
        </DialogFooter>
      </SettingsDialogContent>
    </Dialog>
  );
}
