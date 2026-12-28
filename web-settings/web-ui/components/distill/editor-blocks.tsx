import * as React from "react";
import {
  ArrowDown,
  ArrowUp,
  CheckCircle2,
  Flame,
  Plus,
  Sparkles,
  Trash2,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import "@overlay/lib/distill-furnace";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { cn } from "~/lib/utils";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import type { DistillBlock } from "@overlay/lib/distill-types";
import {
  snapSurrogateOffset,
  type DistillBlockSelection,
} from "./editor-buffer";
import {
  BlockedActionButton,
  FurnaceGlyph,
  TOUCH_BTN_CLASS,
  TOUCH_ICON_CLASS,
} from "./library-surface";

export interface DistillBlocksEditorProps {
  blocks: readonly DistillBlock[];
  selection: DistillBlockSelection | null;
  selectionSyncVersion: number;
  canFinalizeBlock: boolean;
  readOnly?: boolean;
  onBlockContentChange: (
    blockId: string,
    nextContent: string,
    selectionBefore: DistillBlockSelection | null,
    selectionAfter: DistillBlockSelection | null,
    groupKey: string | null,
  ) => void;
  onBlockTitleChange: (blockId: string, nextTitle: string) => void;
  onBlockToggleEnabled: (blockId: string, enabled: boolean) => void;
  onBlockMove: (blockId: string, direction: "up" | "down") => void;
  onBlockAdd: () => void;
  onBlockDelete: (blockId: string) => void;
  onAdjustBlock?: (blockId: string) => void;
  onAddBlockToFurnace?: (blockId: string) => void;
  onSendBlockToForge?: (blockId: string) => void;
  onReExtractBlock: (blockId: string) => void;
  onFinalizeBlock: (blockId: string) => void;
  onSelectionChange: (selection: DistillBlockSelection | null) => void;
  onComposingChange: (composing: boolean) => void;
  onUndo: () => void;
  onRedo: () => void;
}

function readTextareaSelection(
  blockId: string,
  el: HTMLTextAreaElement,
): DistillBlockSelection {
  const start = snapSurrogateOffset(el.value, el.selectionStart ?? 0, false);
  const end = snapSurrogateOffset(el.value, el.selectionEnd ?? start, true);
  const backward = el.selectionDirection === "backward";
  return {
    anchor: { blockId, offset: backward ? end : start },
    focus: { blockId, offset: backward ? start : end },
  };
}

export function DistillBlocksEditor({
  blocks,
  selection,
  selectionSyncVersion,
  canFinalizeBlock,
  readOnly = false,
  onBlockContentChange,
  onBlockTitleChange,
  onBlockToggleEnabled,
  onBlockMove,
  onBlockAdd,
  onBlockDelete,
  onAdjustBlock,
  onAddBlockToFurnace,
  onSendBlockToForge,
  onReExtractBlock,
  onFinalizeBlock,
  onSelectionChange,
  onComposingChange,
  onUndo,
  onRedo,
}: DistillBlocksEditorProps) {
  const { t, i18n } = useTranslation("distill");
  const { t: tf } = useTranslation("distillFurnace");
  const isZh = i18n.language.toLowerCase().startsWith("zh");
  const textareaRefs = React.useRef<Map<string, HTMLTextAreaElement>>(new Map());
  const cardRefs = React.useRef<Map<string, HTMLElement>>(new Map());
  const lastSelByBlockRef = React.useRef<Map<string, DistillBlockSelection>>(new Map());
  const composingRef = React.useRef(false);

  // Determine which block(s) are covered by a preserved cross-block selection from Whole View.
  const crossBlockRange = React.useMemo(() => {
    if (!selection || selection.anchor.blockId === selection.focus.blockId) return null;
    const anchorIdx = blocks.findIndex((b) => b.id === selection.anchor.blockId);
    const focusIdx = blocks.findIndex((b) => b.id === selection.focus.blockId);
    if (anchorIdx < 0 || focusIdx < 0) return null;
    return {
      minIdx: Math.min(anchorIdx, focusIdx),
      maxIdx: Math.max(anchorIdx, focusIdx),
      focusBlockId: selection.focus.blockId,
    };
  }, [blocks, selection]);

  // Restore single-block selection (with direction) on view switch or undo/redo, without clobbering
  // a cross-block selection carried over from Whole View.
  const restoreSelection = React.useCallback(
    (sel: DistillBlockSelection | null) => {
      if (!sel || composingRef.current) return;
      if (sel.anchor.blockId !== sel.focus.blockId) {
        const card = cardRefs.current.get(sel.focus.blockId);
        card?.scrollIntoView({ block: "nearest" });
        return;
      }
      const textarea = textareaRefs.current.get(sel.focus.blockId);
      if (!textarea) return;
      const anchor = snapSurrogateOffset(textarea.value, sel.anchor.offset, false);
      const focus = snapSurrogateOffset(textarea.value, sel.focus.offset, false);
      const min = Math.min(anchor, focus);
      const max = Math.max(anchor, focus);
      const dir = anchor > focus ? "backward" : "forward";
      textarea.focus({ preventScroll: true });
      try {
        textarea.setSelectionRange(min, max, dir);
      } catch {
        textarea.setSelectionRange(min, max);
      }
      textarea.scrollIntoView({ block: "nearest" });
    },
    [],
  );

  // Restore once on mount (switching from Whole View -> Block View) and whenever undo/redo bumps version.
  const latestSelection = React.useRef(selection);
  latestSelection.current = selection;
  React.useEffect(() => {
    restoreSelection(latestSelection.current);
  }, [restoreSelection, selectionSyncVersion]);

  const handleTextareaKeyDown = (event: React.KeyboardEvent<HTMLTextAreaElement>) => {
    if (event.nativeEvent.isComposing || composingRef.current) return;
    const mod = event.metaKey || event.ctrlKey;
    if (!mod || event.altKey) return;
    const key = event.key.toLowerCase();
    if (key === "z" && !event.shiftKey) {
      event.preventDefault();
      onUndo();
    } else if ((key === "z" && event.shiftKey) || key === "y") {
      event.preventDefault();
      onRedo();
    }
  };

  return (
    <div data-testid="distill-blocks-editor" className="space-y-3">
      {blocks.map((block, index) => {
        const displayTitle = resolveBlockDisplayTitle(block, t);
        const inCrossSelection =
          crossBlockRange !== null &&
          index >= crossBlockRange.minIdx &&
          index <= crossBlockRange.maxIdx;
        const isFirst = index === 0;
        const isLast = index === blocks.length - 1;

        return (
          <section
            key={block.id}
            ref={(el) => {
              if (el) cardRefs.current.set(block.id, el);
              else cardRefs.current.delete(block.id);
            }}
            data-distill-block-card={block.id}
            className={cn(
              "space-y-2 rounded-lg border bg-card/60 p-3 transition-colors",
              !block.enabled && "border-dashed bg-muted/35 opacity-75",
              inCrossSelection && "ring-2 ring-primary/40",
            )}
          >
            <div className="flex flex-wrap items-center gap-2">
              <Input
                value={block.title}
                disabled={readOnly}
                aria-label={t("editor.renameBlock")}
                placeholder={displayTitle}
                onChange={(event) => onBlockTitleChange(block.id, event.target.value)}
                className="h-8 min-w-[140px] flex-1 text-sm font-semibold"
              />

              {!block.enabled && (
                <Badge variant="outline" className="shrink-0 text-[11px]">
                  {t("blocks.disabledBadge")}
                </Badge>
              )}

              <div className="flex shrink-0 flex-wrap items-center gap-1">
                <label className="flex items-center gap-1.5 rounded-md px-1.5 py-1 text-xs text-muted-foreground">
                  <Switch
                    checked={block.enabled}
                    disabled={readOnly}
                    aria-label={
                      block.enabled
                        ? `${t("editor.disableBlock")} ${displayTitle}`
                        : `${t("editor.enableBlock")} ${displayTitle}`
                    }
                    onCheckedChange={(checked) => onBlockToggleEnabled(block.id, checked)}
                  />
                  <span className="hidden sm:inline">
                    {block.enabled ? t("blocks.enabled") : t("blocks.disabled")}
                  </span>
                </label>

                <Button
                  type="button"
                  variant="ghost"
                  size="icon-sm"
                  className={TOUCH_ICON_CLASS}
                  disabled={readOnly || isFirst}
                  onClick={() => onBlockMove(block.id, "up")}
                  aria-label={`${t("editor.moveUp")} ${displayTitle}`}
                  title={t("editor.moveUp")}
                >
                  <ArrowUp className="size-3.5" />
                </Button>
                <Button
                  type="button"
                  variant="ghost"
                  size="icon-sm"
                  className={TOUCH_ICON_CLASS}
                  disabled={readOnly || isLast}
                  onClick={() => onBlockMove(block.id, "down")}
                  aria-label={`${t("editor.moveDown")} ${displayTitle}`}
                  title={t("editor.moveDown")}
                >
                  <ArrowDown className="size-3.5" />
                </Button>

                {onAdjustBlock && (
                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    disabled={readOnly}
                    onClick={() => onAdjustBlock(block.id)}
                    title={isZh ? "AI 调整此块" : "AI adjust block"}
                  >
                    <Sparkles className="size-3.5 text-primary" />
                    <span className="hidden sm:inline">{isZh ? "AI 调整" : "AI Adjust"}</span>
                  </Button>
                )}

                {onAddBlockToFurnace && (
                  <BlockedActionButton
                    type="button"
                    variant="ghost"
                    size="xs"
                    busy={readOnly}
                    blockedReason={
                      block.content.trim().length === 0
                        ? isZh
                          ? "这一块还是空的，先写点内容再加入自由融合"
                          : "This block is empty. Add content before adding to Free Blend."
                        : null
                    }
                    onClick={() => onAddBlockToFurnace(block.id)}
                    title={tf("entry.addToFurnace")}
                  >
                    <Flame className="size-3.5" />
                    <span className="hidden sm:inline">{tf("entry.addToFurnace")}</span>
                  </BlockedActionButton>
                )}

                {onSendBlockToForge && (
                  <BlockedActionButton
                    type="button"
                    variant="ghost"
                    size="xs"
                    busy={readOnly}
                    blockedReason={
                      !block.enabled
                        ? isZh
                          ? "请先启用此块后再送去炼"
                          : "Enable this block before sending to Forge"
                        : block.content.trim().length === 0
                          ? isZh
                            ? "这一块还是空的，先写点内容再送去炼"
                            : "This block is empty. Add content before sending to Forge."
                          : null
                    }
                    onClick={() => onSendBlockToForge(block.id)}
                    title={
                      !block.enabled
                        ? isZh
                          ? "请先启用此块后再送去炼"
                          : "Enable this block before sending to Forge"
                        : isZh
                          ? "送去炼"
                          : "Send to Forge"
                    }
                  >
                    <FurnaceGlyph className="size-3.5" />
                    <span className="hidden sm:inline">
                      {t("library.sendToForge", {
                        defaultValue: isZh ? "送去炼" : "Send to Forge",
                      })}
                    </span>
                  </BlockedActionButton>
                )}

                <Button
                  type="button"
                  variant="ghost"
                  size="xs"
                  className={TOUCH_BTN_CLASS}
                  disabled={readOnly}
                  onClick={() => onReExtractBlock(block.id)}
                  title={t("editor.reExtractBlock")}
                >
                  <Sparkles className="size-3.5" />
                  <span className="hidden sm:inline">{t("editor.reExtractBlock")}</span>
                </Button>

                {canFinalizeBlock && (
                  <Button
                    type="button"
                    variant="ghost"
                    size="xs"
                    className={TOUCH_BTN_CLASS}
                    disabled={readOnly}
                    onClick={() => onFinalizeBlock(block.id)}
                    title={t("editor.finalizeBlock", {
                      defaultValue: isZh ? "仅定稿此块" : "Finalize block",
                    })}
                  >
                    <CheckCircle2 className="size-3.5" />
                    <span className="hidden md:inline">
                      {t("editor.finalizeBlock", {
                        defaultValue: isZh ? "定稿此块" : "Finalize",
                      })}
                    </span>
                  </Button>
                )}

                <Button
                  type="button"
                  variant="ghost"
                  size="icon-sm"
                  className={cn(TOUCH_ICON_CLASS, "text-muted-foreground hover:text-destructive")}
                  disabled={readOnly || blocks.length <= 1}
                  onClick={() => onBlockDelete(block.id)}
                  aria-label={`${t("editor.deleteBlock")} ${displayTitle}`}
                  title={t("editor.deleteBlock")}
                >
                  <Trash2 className="size-3.5" />
                </Button>
              </div>
            </div>

            <Textarea
              ref={(el) => {
                if (el) textareaRefs.current.set(block.id, el);
                else textareaRefs.current.delete(block.id);
              }}
              rows={Math.min(14, Math.max(3, block.content.split("\n").length + 1))}
              value={block.content}
              disabled={readOnly}
              placeholder={t("editor.emptyBlockPlaceholder", { title: displayTitle })}
              className="leading-relaxed"
              onCompositionStart={() => {
                composingRef.current = true;
                onComposingChange(true);
              }}
              onCompositionEnd={() => {
                composingRef.current = false;
                onComposingChange(false);
              }}
              onKeyDown={handleTextareaKeyDown}
              onFocus={(event) => {
                const nextSel = readTextareaSelection(block.id, event.currentTarget);
                lastSelByBlockRef.current.set(block.id, nextSel);
                onSelectionChange(nextSel);
              }}
              onSelect={(event) => {
                const nextSel = readTextareaSelection(block.id, event.currentTarget);
                lastSelByBlockRef.current.set(block.id, nextSel);
                onSelectionChange(nextSel);
              }}
              onChange={(event) => {
                const el = event.currentTarget;
                const selBefore = lastSelByBlockRef.current.get(block.id) ?? selection;
                const selAfter = readTextareaSelection(block.id, el);
                lastSelByBlockRef.current.set(block.id, selAfter);
                const inputType = (event.nativeEvent as InputEvent | undefined)?.inputType ?? "";
                const groupKey =
                  inputType === "insertText" || inputType === "insertCompositionText"
                    ? `type:${block.id}`
                    : inputType === "deleteContentBackward"
                      ? `del-b:${block.id}`
                      : inputType === "deleteContentForward"
                        ? `del-f:${block.id}`
                        : null;
                onBlockContentChange(block.id, el.value, selBefore, selAfter, groupKey);
              }}
            />

            <div className="flex items-center justify-between text-[11px] text-muted-foreground">
              <span>{t("common.chars", { count: block.content.length })}</span>
              {!block.enabled && <span>{t("editor.disabledInWholeNote")}</span>}
            </div>
          </section>
        );
      })}

      {!readOnly && (
        <Button
          type="button"
          variant="outline"
          size="sm"
          className={TOUCH_BTN_CLASS}
          onClick={onBlockAdd}
        >
          <Plus className="size-4" />
          <span>{t("editor.addBlock")}</span>
        </Button>
      )}
    </div>
  );
}
