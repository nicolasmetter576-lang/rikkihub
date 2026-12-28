import * as React from "react";
import { ChevronDown, ChevronUp, Flame, FolderPlus, GitMerge, X } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { cn } from "~/lib/utils";
import type { DistillSelectionItem } from "@overlay/lib/distill-types";
import "@overlay/lib/distill-furnace";
import { BlockedActionButton, TOUCH_BTN_CLASS } from "./library-surface";

export interface LibrarySelectionBarProps {
  selected: readonly DistillSelectionItem[];
  collapsed: boolean;
  onToggleCollapsed: () => void;
  onRemoveItem: (key: string) => void;
  onClear: () => void;
  onExit: () => void;
  onSaveCombo: () => void;
  onMerge: () => void;
  onAddToFurnace?: () => void;
}

/**
 * Persistent cross-filter selection tray:
 * lists every selected style/block directly above the action buttons, independent of active
 * filters, and auto-collapses the chip list when scrolling while preserving count + actions.
 */
export function LibrarySelectionBar({
  selected,
  collapsed,
  onToggleCollapsed,
  onRemoveItem,
  onClear,
  onExit,
  onSaveCombo,
  onMerge,
  onAddToFurnace,
}: LibrarySelectionBarProps) {
  const { t } = useTranslation("distill");
  const { t: tf } = useTranslation("distillFurnace");

  return (
    <section
      data-testid="distill-selection-bar"
      aria-label={t("multiselect.selectedListLabel")}
      className="sticky bottom-0 z-20 shrink-0 border-t bg-background/95 px-3 py-2 shadow-sm backdrop-blur supports-[backdrop-filter]:bg-background/85 sm:px-4"
    >
      <div className="mx-auto max-w-[1440px] space-y-2">
        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={onToggleCollapsed}
            aria-expanded={!collapsed}
            aria-label={
              collapsed ? t("multiselect.expandSelected") : t("multiselect.collapseSelected")
            }
            className="inline-flex min-h-10 items-center gap-1 text-sm font-medium text-foreground hover:text-primary sm:min-h-8"
          >
            <span>{t("multiselect.count", { count: selected.length })}</span>
            {selected.length > 0 &&
              (collapsed ? (
                <ChevronUp className="size-4 text-muted-foreground" />
              ) : (
                <ChevronDown className="size-4 text-muted-foreground" />
              ))}
          </button>

          {selected.length > 0 && (
            <Button
              type="button"
              variant="ghost"
              size="xs"
              className={TOUCH_BTN_CLASS}
              onClick={onClear}
            >
              {t("multiselect.clear")}
            </Button>
          )}

          <Button
            type="button"
            variant="ghost"
            size="xs"
            className={cn(TOUCH_BTN_CLASS, "ml-auto")}
            onClick={onExit}
          >
            {t("multiselect.exit")}
          </Button>
        </div>

        {!collapsed && selected.length > 0 && (
          <ul
            data-testid="distill-selection-list"
            className="flex max-h-28 flex-wrap gap-1.5 overflow-y-auto py-0.5"
          >
            {selected.map((item) => {
              const label =
                item.scope === "block" && item.blockTitle
                  ? t("multiselect.itemLabel", { style: item.styleName, block: item.blockTitle })
                  : `${item.styleName} · ${t("multiselect.wholeStyleTag")}`;
              return (
                <li
                  key={item.key}
                  className="inline-flex max-w-full items-center gap-1 rounded-md border bg-secondary/70 pl-2 pr-1 py-0.5 text-xs text-secondary-foreground"
                >
                  <span className="max-w-52 truncate" title={label}>
                    {label}
                  </span>
                  <button
                    type="button"
                    onClick={() => onRemoveItem(item.key)}
                    aria-label={t("multiselect.removeItem", { label })}
                    className="inline-flex size-6 shrink-0 items-center justify-center rounded-sm text-muted-foreground hover:bg-background hover:text-foreground sm:size-5"
                  >
                    <X className="size-3" />
                  </button>
                </li>
              );
            })}
          </ul>
        )}

        <div className="flex flex-wrap items-center gap-2">
          <BlockedActionButton
            type="button"
            variant="outline"
            size="sm"
            className="flex-1 sm:flex-none"
            blockedReason={selected.length === 0 ? t("multiselect.emptySelection") : null}
            onClick={onSaveCombo}
          >
            <FolderPlus className="size-4" />
            <span>{t("multiselect.saveCombo")}</span>
          </BlockedActionButton>
          <BlockedActionButton
            type="button"
            variant="outline"
            size="sm"
            className="flex-1 sm:flex-none"
            blockedReason={selected.length === 0 ? t("multiselect.emptySelection") : null}
            onClick={onMerge}
          >
            <GitMerge className="size-4" />
            <span>{t("multiselect.merge")}</span>
          </BlockedActionButton>
          {onAddToFurnace && (
            <BlockedActionButton
              type="button"
              variant="secondary"
              size="sm"
              className="flex-1 sm:flex-none"
              blockedReason={selected.length === 0 ? t("multiselect.emptySelection") : null}
              onClick={onAddToFurnace}
            >
              <Flame className="size-4 text-primary" />
              <span>{tf("entry.addToFurnace")}</span>
            </BlockedActionButton>
          )}
        </div>
      </div>
    </section>
  );
}
