import { useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import * as React from "react";

import dayjs from "dayjs";
import { ArrowLeft, ChevronDown, ChevronLeft, ChevronRight, ChevronUp, GripVertical, Plus, SlidersHorizontal, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Sheet, SheetContent, SheetTitle } from "~/components/ui/sheet";
import { Switch } from "~/components/ui/switch";
import { useIsMobile } from "~/hooks/use-mobile";
import { cn } from "~/lib/utils";
import { ConfirmDeleteDialog } from "../settings/settings-ui";
import { CommitInput, CommitInt } from "../settings/commit-fields";
import { createLongPress } from "../../lib/long-press";
import {
  contextUnlimited,
  entryDepth,
  entryOrder,
  entryPlacement,
  isPlainPromptEntry,
  mergedSheetEntries,
  needsPromptPreview,
  newPromptTextEntry,
  optionsOf,
  PROMPT_ROLES,
  type EntryPlacement,
  type LayoutEntry,
  visibleLayoutEntries,
  UNLIMITED_CONTEXT,
  withContextSize,
  withEntryAdded,
  withEntryEnabled,
  withEntryMovedTo,
  withEntryRemoved,
  withEntryUpdated,
  withNewChatPrompt,
  withPlacement,
  withResponseTokens,
  withSquashSystemMessages,
  withWiFormat,
  MARKER_JAILBREAK,
  MARKER_MAIN,
  MARKER_RIKKIHUB_CONTEXT,
} from "../../lib/tavern";
import type { PromptEntry, PromptPreset, PromptRole } from "../../types/tavern";
import { PromptEntryFields, type EntryChange } from "./prompt-entry-fields";
import { FieldLabel, Hint, NumberField, SwitchField } from "./tavern-ui";

/** Display name: built-in entries get a translated name, the rest their own name (or identifier). */
export function useEntryTitle() {
  const { t } = useTranslation("tavern");
  return React.useCallback(
    (entry: PromptEntry): string => {
      if (entry.marker === true) {
        const key: Record<string, string> = {
          worldInfoBefore: "layout.markerWorldInfoBefore",
          worldInfoAfter: "layout.markerWorldInfoAfter",
          dialogueExamples: "layout.markerDialogueExamples",
          chatHistory: "layout.markerChatHistory",
          [MARKER_RIKKIHUB_CONTEXT]: "layout.markerContext",
          personaDescription: "layout.markerPersona",
          charDescription: "layout.markerCharDescription",
          charPersonality: "layout.markerCharPersonality",
          scenario: "layout.markerScenario",
        };
        if (key[entry.identifier]) return t(key[entry.identifier]);
      }
      if (entry.identifier === MARKER_MAIN && entry.name === "Main Prompt") return t("layout.entryMain");
      if (entry.identifier === MARKER_JAILBREAK && entry.name === "Post-History Instructions") return t("layout.entryPostHistory");
      return entry.name?.trim() ? entry.name : entry.identifier;
    },
    [t],
  );
}

type EditorView = "entries" | "merged" | "preview" | "single";

const ROLE_KEYS = {
  system: "layout.roleSystem",
  user: "layout.roleUser",
  assistant: "layout.roleAssistant",
} as const;

export function PromptLayoutEditor({
  assistantId,
  preset,
  onChange,
  modelContextLength,
  messageTemplate,
  hasPresetMessages,
  tavernMode = true,
  distillLiterals,
  onDistillLiteralChange,
  distillLiteralConflicts,
  onDeleteEntry,
}: {
  assistantId?: string;
  preset: PromptPreset;
  onChange: (preset: PromptPreset) => void;
  modelContextLength?: number | null;
  messageTemplate?: string | null;
  hasPresetMessages?: boolean;
  tavernMode?: boolean;
  /** Projected literal flags keyed by visible distill entry identifier (`false` still marks a distill entry). */
  distillLiterals?: Record<string, boolean>;
  onDistillLiteralChange?: (entryId: string, literal: boolean) => void;
  distillLiteralConflicts?: ReadonlySet<string>;
  /** Explicit deletion hook so the caller can record deleted entry IDs alongside the preset change. */
  onDeleteEntry?: (entryId: string) => void;
}) {
  const { t } = useTranslation("tavern");
  const entryTitle = useEntryTitle();
  const mobile = useIsMobile();
  const layout = visibleLayoutEntries(preset, tavernMode);
  const merged = mergedSheetEntries(preset, tavernMode);
  const showPreview = needsPromptPreview({ preset, tavernMode, messageTemplate, hasPresetMessages });
  const total = layout.reduce((count, { entry, enabled }) =>
    count + (enabled && !entry.marker ? (entry.content ?? "").length : 0), 0);
  const [lastView, setView] = useSettingsDraft<EditorView>(`prompt-view:${assistantId}`, mobile && !merged.length ? "entries" : "merged");
  const [selectedId, setSelectedId] = useSettingsDraft<string | undefined>(`prompt-entry:${assistantId}`, merged[0]?.entry.identifier);
  const [advancedId, setAdvancedId] = React.useState<string | null>(null);
  const [deleting, setDeleting] = React.useState<PromptEntry | null>(null);
  const [dragging, setDragging] = React.useState<string | null>(null);
  const [over, setOver] = React.useState<string | null>(null);
  const sheet = React.useRef<HTMLDivElement>(null);
  const selected = layout.find(({ entry }) => entry.identifier === selectedId)?.entry;
  const view = (lastView === "preview" && !showPreview) || (lastView === "entries" && !mobile) ? "merged"
    : lastView === "single" && !selected ? (mobile ? "entries" : "merged") : lastView;
  const single = view === "single" ? selected : undefined;
  const advancedIndex = layout.findIndex(({ entry }) => entry.identifier === advancedId);
  const advanced = layout[advancedIndex]?.entry;
  const showList = mobile && (view === "entries" || view === "single");
  const distillLiteralOf = (identifier: string): boolean | undefined =>
    distillLiterals && Object.prototype.hasOwnProperty.call(distillLiterals, identifier)
      ? distillLiterals[identifier]
      : undefined;


  function selectEntry(identifier: string, entries: LayoutEntry[]) {
    setSelectedId(identifier);
    const index = entries.findIndex(({ entry }) => entry.identifier === identifier);
    if (mobile || index < 0) {
      setView("single");
      return;
    }
    setView("merged");
    // The sheet may first need to mount when leaving preview or a single entry.
    requestAnimationFrame(() => {
      const field = sheet.current?.querySelectorAll("textarea")[index];
      field?.focus({ preventScroll: true });
      field?.scrollIntoView({ block: "nearest" });
    });
  }

  function endDrag() {
    setDragging(null);
    setOver(null);
  }

  const tabs = (
    <div className="flex flex-1 rounded-md bg-muted p-0.5 md:flex-none">
      {(["entries", "merged", "preview"] as const).map((tab) => {
        if ((tab === "entries" && !mobile) || (tab === "preview" && !showPreview)) return null;
        return (
          <button
            key={tab}
            type="button"
            aria-pressed={tab === "entries" ? showList : view === tab}
            className="h-7 flex-1 rounded px-2 text-xs font-medium whitespace-nowrap text-muted-foreground hover:text-foreground aria-pressed:bg-background aria-pressed:text-foreground aria-pressed:shadow-sm"
            onClick={() => setView(tab)}
          >
            {t({ entries: "layout.tabEntries", merged: "layout.tabMerged", preview: "layout.tabPreview" }[tab])}
          </button>
        );
      })}
    </div>
  );

  return (
    <div className="flex h-[min(74dvh,48rem)] min-h-80 flex-col overflow-hidden rounded-lg border bg-card md:grid md:min-h-[30rem] md:grid-cols-[15rem_minmax(0,1fr)] md:grid-rows-[minmax(0,1fr)] lg:grid-cols-[17rem_minmax(0,1fr)]">
      {mobile ? <div className="flex shrink-0 border-b px-2 py-1.5">{tabs}</div> : null}
      {!mobile || showList ? (
        <aside className="flex min-h-0 min-w-0 flex-1 flex-col bg-muted/30 md:border-r">
          <div className="flex h-10 shrink-0 items-center justify-between border-b px-3 text-sm font-medium">
            {mobile ? <span className="text-xs text-muted-foreground">{t("layout.charCount", { p1: total })}</span> : t("layout.tabEntries")}
            <Button
              type="button"
              size="xs"
              variant="outline"
              aria-label={t("layout.add")}
              onClick={() => {
                const entry = newPromptTextEntry(t("layout.newEntry"));
                const next = withEntryAdded(preset, entry);
                onChange(next);
                selectEntry(entry.identifier, mergedSheetEntries(next, tavernMode));
              }}
            >
              <Plus />
              {t("layout.addShort")}
            </Button>
          </div>
          <ul className="flex min-h-0 flex-1 flex-col gap-1 overflow-y-auto p-1.5">
            {layout.map(({ entry, enabled }) => (
              <li
                key={entry.identifier}
                data-layout-entry={entry.identifier}
                className={cn(
                  "flex shrink-0 items-center gap-1 rounded-md border border-transparent pr-1.5 hover:bg-accent/60",
                  entry.marker && "border-dashed border-border bg-muted/60",
                  selectedId === entry.identifier && "border-primary/30 bg-primary/10",
                  over === entry.identifier && dragging !== entry.identifier && "border-primary",
                )}
                onDragOver={(event) => {
                  if (dragging === null) return;
                  event.preventDefault();
                  setOver(entry.identifier);
                }}
                onDrop={(event) => {
                  event.preventDefault();
                  if (dragging !== null) onChange(withEntryMovedTo(preset, dragging, entry.identifier));
                  endDrag();
                }}
              >
                <button
                  type="button"
                  draggable
                  aria-label={`${t("layout.drag")} ${entryTitle(entry)}`}
                  onClick={() => setAdvancedId(entry.identifier)}
                  className="flex w-6 shrink-0 cursor-grab items-center justify-center self-stretch text-muted-foreground"
                  onDragStart={(event) => {
                    event.dataTransfer.effectAllowed = "move";
                    event.dataTransfer.setData("application/x-rikkihub-prompt-entry", entry.identifier);
                    event.dataTransfer.setDragImage(event.currentTarget.closest("li")!, 16, 16);
                    setDragging(entry.identifier);
                  }}
                  onDragEnd={endDrag}
                >
                  <GripVertical className="size-4" />
                </button>
                <EntryTitleButton
                  entry={entry}
                  title={entryTitle(entry)}
                  enabled={enabled}
                  distillLiteral={distillLiteralOf(entry.identifier)}
                  onClick={() => entry.marker ? setAdvancedId(entry.identifier) : selectEntry(entry.identifier, merged)}
                  onLongPress={() => setAdvancedId(entry.identifier)}
                />
                <Button
                  type="button"
                  size="icon-sm"
                  variant="ghost"
                  aria-label={t("layout.advanced")}
                  aria-description={entryTitle(entry)}
                  title={t("layout.advanced")}
                  onClick={() => setAdvancedId(entry.identifier)}
                >
                  <SlidersHorizontal className="size-3.5" />
                </Button>
                <Switch
                  checked={enabled}
                  onCheckedChange={(on) => onChange(withEntryEnabled(preset, entry.identifier, on))}
                  aria-label={entryTitle(entry)}
                />
              </li>
            ))}
          </ul>
          {tavernMode ? <AssemblyOptionsCard preset={preset} onChange={onChange} modelContextLength={modelContextLength} /> : null}
        </aside>
      ) : null}
      {!showList ? (
        <section className="flex min-h-0 min-w-0 flex-1 flex-col">
          {!mobile ? (
            <div className="flex h-10 shrink-0 items-center justify-between gap-2 border-b px-3 text-sm font-medium">
              {single ? (
                <div className="flex min-w-0 items-center gap-2">
                  <Button type="button" size="xs" variant="outline" onClick={() => setView("merged")}>
                    <ArrowLeft />
                    {t("layout.backToMerged")}
                  </Button>
                  <span className="truncate">{entryTitle(single)}</span>
                </div>
              ) : showPreview ? tabs : <span>{t("layout.tabMerged")}</span>}
              <span className="shrink-0 text-xs font-normal text-muted-foreground tabular-nums">
                {t("layout.charCount", { p1: total })}
              </span>
            </div>
          ) : null}
          {single ? (
            <SingleEntryEditor
              key={single.identifier}
              entry={single}
              onChange={(transform) => onChange(withEntryUpdated(preset, single.identifier, transform))}
            />
          ) : view === "preview" ? (
            <PromptPreview
              layout={layout}
              squash={!tavernMode || optionsOf(preset).squashSystemMessages}
              messageTemplate={messageTemplate}
              distillLiterals={distillLiterals}
            />
          ) : (
            <SeamlessMergedEditor
              ref={sheet}
              entries={merged}
              preset={preset}
              onChange={onChange}
              onFocus={setSelectedId}
            />
          )}
        </section>
      ) : null}
      {mobile && single ? (
        <MobileEntrySheet
          entry={single}
          entries={layout.filter(({ entry }) => !entry.marker)}
          onChange={(transform) => onChange(withEntryUpdated(preset, single.identifier, transform))}
          onSelect={setSelectedId}
          onAdvanced={() => setAdvancedId(single.identifier)}
          onClose={() => setView("entries")}
        />
      ) : null}
      {advanced ? (
        <EntrySettings
          entry={advanced}
          tavernMode={tavernMode}
          isFirst={advancedIndex === 0}
          isLast={advancedIndex === layout.length - 1}
          distillLiteral={distillLiteralOf(advanced.identifier)}
          onDistillLiteralChange={
            onDistillLiteralChange
              ? (literal) => onDistillLiteralChange(advanced.identifier, literal)
              : undefined
          }
          distillLiteralConflict={distillLiteralConflicts?.has(advanced.identifier) === true}
          onMove={(delta) => {
            const target = layout[advancedIndex + delta].entry;
            onChange(withEntryMovedTo(preset, advanced.identifier, target.identifier));
          }}
          onChange={(transform) => onChange(withEntryUpdated(preset, advanced.identifier, transform))}
          onClose={() => setAdvancedId(null)}
          onDelete={() => {
            setAdvancedId(null);
            setDeleting(advanced);
          }}
        />
      ) : null}
      <ConfirmDeleteDialog
        open={deleting !== null}
        onOpenChange={(open) => {
          if (!open) setDeleting(null);
        }}
        title={t("layout.deleteTitle")}
        description={
          deleting
            ? distillLiteralOf(deleting.identifier) !== undefined
              ? `${t("layout.deleteMessage", { p1: entryTitle(deleting) })} ${t("layout.distillDeletedHint")}`
              : t("layout.deleteMessage", { p1: entryTitle(deleting) })
            : ""
        }
        loading={false}
        onConfirm={() => {
          if (deleting) {
            if (onDeleteEntry) onDeleteEntry(deleting.identifier);
            else onChange(withEntryRemoved(preset, deleting.identifier));
          }
          setDeleting(null);
        }}
      />
    </div>
  );
}

function EntryTitleButton({
  entry,
  title,
  enabled,
  distillLiteral,
  onClick,
  onLongPress,
}: {
  entry: PromptEntry;
  title: string;
  enabled: boolean;
  distillLiteral?: boolean;
  onClick: () => void;
  onLongPress: () => void;
}) {
  const { t } = useTranslation("tavern");
  const [pressing, setPressing] = React.useState(false);
  const latest = React.useRef({ onClick, onLongPress, onPressingChange: setPressing });
  latest.current = { onClick, onLongPress, onPressingChange: setPressing };
  const press = React.useMemo(() => createLongPress(() => latest.current), []);
  React.useEffect(() => press.cancel, [press]);
  const content = entry.content ?? "";
  const summary = [
    t(ROLE_KEYS[entry.role ?? "system"]),
    entryPlacement(entry) === "in_chat" && t("layout.depthSummary", { p1: entryDepth(entry) }),
    content.trim().replace(/\s+/g, " ").slice(0, 30),
  ].filter(Boolean).join(" · ");

  return (
    <button
      type="button"
      data-entry-title={entry.identifier}
      className={cn(
        "min-w-0 flex-1 rounded-md py-1.5 text-left select-none [-webkit-touch-callout:none]",
        pressing && "bg-primary/5 duration-500",
        !enabled && "opacity-50",
      )}
      onPointerDown={(event) => press.down(event)}
      onPointerMove={(event) => press.move(event)}
      onPointerUp={() => press.up()}
      onPointerCancel={press.cancel}
      onPointerLeave={press.cancel}
      onContextMenu={(event) => event.preventDefault()}
      onClick={(event) => {
        if (event.detail === 0) onClick();
      }}
      onKeyDown={(event) => {
        if (event.key === "Enter" && event.shiftKey) {
          event.preventDefault();
          onLongPress();
        }
      }}
    >
      <span className="flex items-center gap-1">
        <span className={cn("flex-1 truncate text-[13px] font-medium", entry.marker && "text-xs text-muted-foreground")}>{title}</span>
        {distillLiteral !== undefined ? (
          <span className="shrink-0 rounded bg-muted px-1 py-0.5 text-[10px] font-normal text-muted-foreground">
            {distillLiteral ? t("layout.distillBadge") : t("layout.distillLiteralMacroEnabled")}
          </span>
        ) : null}
        {entry.marker ? <span className="sr-only">{t("layout.marker")}</span> : (
          <span className="shrink-0 text-[11px] text-muted-foreground tabular-nums">{content.length}</span>
        )}
      </span>
      {!entry.marker ? <span className="block truncate text-[11px] text-muted-foreground">{summary}</span> : null}
    </button>
  );
}

// Firefox versions without field-sizing need to measure wrapped lines again when the column changes width.
function fitField(field: HTMLTextAreaElement) {
  const sheet = field.parentElement!;
  const top = sheet.scrollTop;
  field.style.height = "auto";
  field.style.height = `${field.scrollHeight}px`;
  sheet.scrollTop = top;
}

function watchFieldWidth(field: HTMLTextAreaElement | null) {
  if (!field || CSS.supports("field-sizing", "content")) return;
  let width = field.clientWidth;
  let frame = 0;
  fitField(field);
  const observer = new ResizeObserver(() => {
    if (field.clientWidth === width) return;
    width = field.clientWidth;
    // Changing the observed height during delivery can trigger a ResizeObserver loop.
    cancelAnimationFrame(frame);
    frame = requestAnimationFrame(() => fitField(field));
  });
  observer.observe(field);
  return () => {
    observer.disconnect();
    cancelAnimationFrame(frame);
  };
}

export function SeamlessMergedEditor({
  ref,
  entries,
  preset,
  onChange,
  onFocus,
}: {
  ref?: React.Ref<HTMLDivElement>;
  entries: LayoutEntry[];
  preset: PromptPreset;
  onChange: (preset: PromptPreset) => void;
  onFocus?: (identifier: string) => void;
}) {
  const { t } = useTranslation("tavern");
  const entryTitle = useEntryTitle();
  const hostRef = React.useRef<HTMLDivElement | null>(null);
  React.useEffect(() => {
    if (typeof CSS !== "undefined" && CSS.supports("field-sizing", "content")) return;
    hostRef.current?.querySelectorAll("textarea").forEach((el) => fitField(el));
  }, [entries]);
  if (!entries.length) return <p className="p-3 text-sm text-muted-foreground">{t("layout.mergedEmpty")}</p>;

  return (
    <div
      ref={(node) => {
        hostRef.current = node;
        if (typeof ref === "function") ref(node);
        else if (ref) (ref as React.MutableRefObject<HTMLDivElement | null>).current = node;
      }}
      data-settings-scroll=""
      className="min-h-0 flex-1 overflow-y-auto bg-muted/20 px-3 py-2"
    >
      {entries.map(({ entry }, index) => {
        const title = entryTitle(entry);
        const role = entry.role ?? "system";
        return (
          <React.Fragment key={entry.identifier}>
            {index > 0 ? (
              <div aria-hidden="true" className="pointer-events-none my-1 flex items-center gap-2 text-[11px] text-muted-foreground select-none">
                <span className="min-w-6 flex-1 border-t border-dashed" />
                <span className="truncate">{role === "system" ? title : `${title} · ${t(ROLE_KEYS[role])}`}</span>
              </div>
            ) : null}
            <textarea
              ref={watchFieldWidth}
              data-prompt-segment={entry.identifier}
              aria-label={title}
              placeholder={title}
              rows={1}
              spellCheck={false}
              className={cn(
                "block min-h-7 w-full resize-none field-sizing-content overflow-hidden bg-transparent py-0.5 font-mono text-sm leading-6 outline-none",
                entries.length > 1 && "border-l-2 border-transparent pl-1.5 focus:border-primary",
              )}
              value={entry.content ?? ""}
              onFocus={() => onFocus?.(entry.identifier)}
              onInput={(event) => {
                if (event.currentTarget.style.height) fitField(event.currentTarget);
              }}
              onChange={(event) => {
                const content = event.currentTarget.value;
                onChange(withEntryUpdated(preset, entry.identifier, (current) => ({ ...current, content })));
              }}
              onKeyDown={(event) => {
                const field = event.currentTarget;
                if (event.nativeEvent.isComposing || field.selectionStart !== field.selectionEnd) return;
                const up = event.key === "ArrowUp" && field.selectionStart === 0;
                const down = event.key === "ArrowDown" && field.selectionEnd === field.value.length;
                if (!up && !down) return;
                const target = field.parentElement!.querySelectorAll("textarea")[index + (up ? -1 : 1)];
                if (!target) return;
                event.preventDefault();
                const caret = up ? target.value.length : 0;
                target.focus({ preventScroll: true });
                target.setSelectionRange(caret, caret);
                target.scrollIntoView({ block: "nearest" });
              }}
            />
          </React.Fragment>
        );
      })}
    </div>
  );
}

function SingleEntryEditor({ entry, onChange, onClose }: {
  entry: PromptEntry;
  onChange: EntryChange;
  onClose?: () => void;
}) {
  const { t } = useTranslation("tavern");
  const entryTitle = useEntryTitle();
  return (
    <>
      <div className="flex shrink-0 flex-wrap items-center gap-1.5 border-b bg-muted/30 px-3 py-2 text-xs">
        <CommitInput
          live
          className="h-8 min-w-24 flex-1 px-2 text-sm"
          aria-label={t("layout.entryName")}
          value={entry.name ?? ""}
          onCommit={(name) => onChange((current) => ({ ...current, name }))}
        />
        <select
          aria-label={t("layout.role")}
          className="h-8 rounded-md border bg-card px-1.5"
          value={entry.role ?? "system"}
          onChange={(event) => {
            const role = event.currentTarget.value as PromptRole;
            onChange((current) => ({ ...current, role }));
          }}
        >
          {PROMPT_ROLES.map((role) => <option key={role} value={role}>{t(ROLE_KEYS[role])}</option>)}
        </select>
        {onClose ? (
          <Button type="button" size="sm" onClick={onClose}>{t("layout.done")}</Button>
        ) : (
          <select
            aria-label={t("layout.position")}
            className="h-8 rounded-md border bg-card px-1.5"
            value={entryPlacement(entry)}
            onChange={(event) => {
              const placement = event.currentTarget.value as EntryPlacement;
              onChange((current) => withPlacement(current, placement));
            }}
          >
            <option value="relative">{t("layout.positionRelative")}</option>
            <option value="in_chat">{t("layout.positionInChat")}</option>
          </select>
        )}
      </div>
      <textarea
        className="min-h-0 w-full flex-1 resize-none bg-muted/20 p-3 font-mono text-sm leading-6 outline-none"
        aria-label={t("layout.entryContent")}
        placeholder={entryTitle(entry)}
        spellCheck={false}
        value={entry.content ?? ""}
        onChange={(event) => {
          const content = event.currentTarget.value;
          onChange((current) => ({ ...current, content }));
        }}
      />
    </>
  );
}

function MobileEntrySheet({ entry, entries, onChange, onSelect, onAdvanced, onClose }: {
  entry: PromptEntry;
  entries: LayoutEntry[];
  onChange: EntryChange;
  onSelect: (identifier: string) => void;
  onAdvanced: () => void;
  onClose: () => void;
}) {
  const { t } = useTranslation("tavern");
  const entryTitle = useEntryTitle();
  const index = entries.findIndex((item) => item.entry.identifier === entry.identifier);
  return (
    <Sheet open onOpenChange={(open) => { if (!open) onClose(); }}>
      <SheetContent
        side="bottom"
        showCloseButton={false}
        className="h-[84dvh] gap-0 overflow-hidden rounded-t-xl"
        aria-describedby={undefined}
        onOpenAutoFocus={(event) => event.preventDefault()}
      >
        <SheetTitle className="sr-only">{entryTitle(entry)}</SheetTitle>
        <SingleEntryEditor key={entry.identifier} entry={entry} onChange={onChange} onClose={onClose} />
        <div className="flex shrink-0 items-center justify-between gap-1 border-t bg-muted/30 px-2 pt-1.5 pb-[max(0.375rem,env(safe-area-inset-bottom))]">
          <Button
            type="button" size="sm" variant="ghost" className="px-1.5 text-xs"
            disabled={index === 0} onClick={() => onSelect(entries[index - 1].entry.identifier)}
          >
            <ChevronLeft />{t("layout.prevEntry")}
          </Button>
          <span className="text-xs text-muted-foreground tabular-nums">{index + 1} / {entries.length}</span>
          <Button
            type="button" size="sm" variant="ghost" className="px-1.5 text-xs"
            disabled={index === entries.length - 1} onClick={() => onSelect(entries[index + 1].entry.identifier)}
          >
            {t("layout.nextEntry")}<ChevronRight />
          </Button>
          <Button type="button" variant="ghost" size="icon-sm" aria-label={`${t("layout.advanced")} ${entryTitle(entry)}`} onClick={onAdvanced}>
            <SlidersHorizontal />
          </Button>
        </div>
      </SheetContent>
    </Sheet>
  );
}

export function PromptPreview({
  layout,
  squash,
  messageTemplate,
  distillLiterals,
}: {
  layout: LayoutEntry[];
  squash: boolean;
  messageTemplate?: string | null;
  distillLiterals?: Record<string, boolean>;
}) {
  const { t } = useTranslation("tavern");
  const entryTitle = useEntryTitle();
  const now = dayjs();
  const examples: Record<string, string> = {
    date: now.format("YYYY-MM-DD"),
    time: now.format("HH:mm"),
    user: t("layout.roleUser"),
    char: t("layout.roleAssistant"),
  };
  const active = layout.filter(({ enabled }) => enabled).map(({ entry }) => entry);
  const inChat = active
    .filter((entry) => !entry.marker && entryPlacement(entry) === "in_chat")
    .sort((a, b) => entryDepth(b) - entryDepth(a) || entryOrder(a) - entryOrder(b));
  const relative = active.filter((entry) => entry.marker === true || entryPlacement(entry) !== "in_chat");
  const historyIndex = relative.findIndex((entry) => entry.identifier === "chatHistory");
  const ordered: PromptEntry[] = [];
  relative.forEach((entry, idx) => {
    if (idx === historyIndex) ordered.push(...inChat.filter((item) => entryDepth(item) > 0));
    ordered.push(entry);
    if (idx === historyIndex) ordered.push(...inChat.filter((item) => entryDepth(item) === 0));
  });
  if (historyIndex < 0) ordered.push(...inChat);

  const blocks: { entry: PromptEntry; content: string }[] = [];
  let previousSystem = false;
  let hasLiteralEntry = false;
  for (const entry of ordered) {
    const system = !entry.marker && isPlainPromptEntry(entry) &&
      (entry.role ?? "system") === "system" && entryPlacement(entry) === "relative";
    if (!entry.marker && (entry.role ?? "system") === "system" && !entry.content) continue;
    // Evaluate macros per entry before squashing adjacent SYSTEM entries so literal distill text stays verbatim.
    const isLiteral = !entry.marker && distillLiterals?.[entry.identifier] === true;
    if (isLiteral) hasLiteralEntry = true;
    const content = isLiteral
      ? (entry.content ?? "")
      : (entry.content ?? "").replace(/\{\{\s*(date|time|user|char)\s*\}\}/gi,
          (_, name: string) => examples[name.toLowerCase()]);
    if (squash && system && previousSystem) {
      blocks[blocks.length - 1].content += "\n" + content;
    } else {
      blocks.push({ entry, content });
    }
    previousSystem = system;
  }
  const customTemplate = (messageTemplate ?? "{{ message }}").trim() !== "{{ message }}"
    ? (messageTemplate ?? "")
    : null;

  return (
    <div className="min-h-0 flex-1 space-y-2 overflow-y-auto p-3">
      {hasLiteralEntry ? (
        <p className="text-xs text-muted-foreground">{t("layout.distillPreviewLiteralNote")}</p>
      ) : null}
      {blocks.map(({ entry, content }) => {
        if (entry.marker) {
          return (
            <div key={entry.identifier} className="flex items-center justify-between gap-2 rounded-md border border-dashed px-3 py-1.5 text-xs text-muted-foreground">
              <span className="truncate">{entryTitle(entry)}</span>
              <span className="shrink-0">{t("layout.marker")}</span>
            </div>
          );
        }
        const role = entry.role ?? "system";
        const label = entryPlacement(entry) === "in_chat"
          ? t("layout.summaryInChat", { p1: t(ROLE_KEYS[role]), p2: entryDepth(entry), p3: entryOrder(entry) })
          : role === "system" && isPlainPromptEntry(entry) ? t(ROLE_KEYS[role]) : `${t(ROLE_KEYS[role])} · ${entryTitle(entry)}`;
        return (
          <div key={entry.identifier} className="rounded-md border bg-muted/40 px-3 py-2">
            <div className="mb-1 flex items-center justify-between gap-2 text-xs font-medium text-primary">
              <span className="truncate">{label}</span>
              <span className="shrink-0 tabular-nums">{t("layout.charCount", { p1: content.length })}</span>
            </div>
            <div className="font-mono text-sm leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]">{content}</div>
          </div>
        );
      })}
      {customTemplate !== null ? (
        <div className="rounded-md border bg-muted/40 px-3 py-2">
          <div className="mb-1 flex items-center justify-between gap-2 text-xs font-medium text-primary">
            <span className="truncate">{"{{ message }}"}</span>
            <span className="shrink-0 tabular-nums">{t("layout.charCount", { p1: customTemplate.length })}</span>
          </div>
          <div className="font-mono text-sm leading-relaxed whitespace-pre-wrap [overflow-wrap:anywhere]">{customTemplate}</div>
        </div>
      ) : null}
    </div>
  );
}

function EntrySettings({
  entry,
  tavernMode,
  isFirst,
  isLast,
  distillLiteral,
  onDistillLiteralChange,
  distillLiteralConflict,
  onMove,
  onChange,
  onDelete,
  onClose,
}: {
  entry: PromptEntry;
  tavernMode: boolean;
  isFirst: boolean;
  isLast: boolean;
  distillLiteral?: boolean;
  onDistillLiteralChange?: (literal: boolean) => void;
  distillLiteralConflict?: boolean;
  onMove: (delta: number) => void;
  onChange: EntryChange;
  onDelete: () => void;
  onClose: () => void;
}) {
  const { t } = useTranslation("tavern");
  const entryTitle = useEntryTitle();
  return (
    <Dialog open onOpenChange={(open) => { if (!open) onClose(); }}>
      <DialogContent className="max-h-[85dvh] overflow-y-auto">
        <DialogHeader className="min-w-0 pr-5">
          <DialogTitle className="truncate">{entryTitle(entry)}</DialogTitle>
          <DialogDescription>{entry.marker ? t("layout.markerDesc") : t("layout.advanced")}</DialogDescription>
        </DialogHeader>
        {!entry.marker ? (
          <PromptEntryFields
            entry={entry}
            scope="layout"
            onChange={onChange}
            live
            showContent={false}
            showForbidOverrides={tavernMode}
            distillLiteral={distillLiteral}
            onDistillLiteralChange={onDistillLiteralChange}
            distillLiteralConflict={distillLiteralConflict}
          />
        ) : null}
        <div className="flex flex-wrap items-center gap-1">
          <Button type="button" size="sm" variant="ghost" disabled={isFirst} onClick={() => onMove(-1)}>
            <ChevronUp />{t("layout.moveUp")}
          </Button>
          <Button type="button" size="sm" variant="ghost" disabled={isLast} onClick={() => onMove(1)}>
            <ChevronDown />{t("layout.moveDown")}
          </Button>
          {!entry.marker ? (
            <Button type="button" size="sm" variant="ghost" className="ml-auto text-destructive" onClick={onDelete}>
              <Trash2 />{t("layout.delete")}
            </Button>
          ) : null}
        </div>
      </DialogContent>
    </Dialog>
  );
}

const DEFAULT_LIMITED_CONTEXT = 32_000;

/** Where "no limit" starts when switched off: the model's own context length, or a common value. */
function limitedStart(modelContextLength: number | null | undefined): number {
  return modelContextLength !== null && modelContextLength !== undefined && modelContextLength >= 1 && modelContextLength < UNLIMITED_CONTEXT
    ? modelContextLength
    : DEFAULT_LIMITED_CONTEXT;
}

/** The assembly options that matter in rikkihub; the rest stay in the preset untouched. */
function AssemblyOptionsCard({
  preset,
  onChange,
  modelContextLength,
}: {
  preset: PromptPreset;
  onChange: (preset: PromptPreset) => void;
  modelContextLength?: number | null;
}) {
  const { t } = useTranslation("tavern");
  const [expanded, setExpanded] = React.useState(false);
  const options = optionsOf(preset);
  const unlimited = contextUnlimited(preset);
  return (
    <div className="max-h-[75%] shrink-0 overflow-y-auto border-t">
      <button
        type="button"
        className="sticky top-0 flex h-10 w-full items-center justify-between bg-card px-3 text-left text-xs font-medium"
        aria-expanded={expanded}
        onClick={() => setExpanded((value) => !value)}
      >
        {t("layout.optionsTitle")}
        {expanded ? <ChevronUp className="size-4" /> : <ChevronDown className="size-4" />}
      </button>
      {expanded ? (
        <div className="flex flex-col gap-3 px-3 pb-3">
          <SwitchField
            title={t("layout.contextUnlimited")}
            description={t("layout.contextUnlimitedDesc")}
            checked={unlimited}
            onCheckedChange={(on) => onChange(withContextSize(preset, on ? null : limitedStart(modelContextLength)))}
          />
          {!unlimited ? (
            <>
              <div className="flex flex-col gap-1.5">
                <NumberField label={t("layout.contextSize")}>
                  <CommitInt value={options.contextSize} min={1} onCommit={(value) => onChange(withContextSize(preset, value))} />
                </NumberField>
                {modelContextLength ? (
                  <Hint>{t("layout.contextModel", { p1: modelContextLength.toLocaleString() })}</Hint>
                ) : null}
              </div>
              <div className="flex flex-col gap-1.5">
                <NumberField label={t("layout.responseTokens")}>
                  <CommitInt value={options.responseTokens} min={0} onCommit={(value) => onChange(withResponseTokens(preset, value))} />
                </NumberField>
                <Hint>{t("layout.responseTokensDesc")}</Hint>
              </div>
            </>
          ) : null}
          <SwitchField
            title={t("layout.squash")}
            description={t("layout.squashDesc")}
            checked={options.squashSystemMessages}
            onCheckedChange={(on) => onChange(withSquashSystemMessages(preset, on))}
          />
          <div className="flex flex-col gap-1.5">
            <label className="flex flex-col gap-1.5">
              <FieldLabel>{t("layout.newChatPrompt")}</FieldLabel>
              <CommitInput live value={options.newChatPrompt} onCommit={(text) => onChange(withNewChatPrompt(preset, text))} />
            </label>
            <Hint>{t("layout.newChatPromptDesc")}</Hint>
          </div>
          <div className="flex flex-col gap-1.5">
            <label className="flex flex-col gap-1.5">
              <FieldLabel>{t("layout.wiFormat")}</FieldLabel>
              <CommitInput live value={options.wiFormat} onCommit={(text) => onChange(withWiFormat(preset, text))} />
            </label>
            <Hint>{t("layout.wiFormatDesc")}</Hint>
          </div>
        </div>
      ) : null}
    </div>
  );
}
