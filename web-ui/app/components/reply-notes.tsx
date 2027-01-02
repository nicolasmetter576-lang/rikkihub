import * as React from "react";
import { ArrowDown, ArrowUp, Check, Copy, MessageSquareQuote, Pencil, Plus, SlidersHorizontal, Trash2, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { createId } from "@overlay/lib/id";
import { newQuickMessage } from "@overlay/lib/settings";
import { reportSettingsError, SettingsField } from "@overlay/components/settings/settings-ui";
import {
  buildTranslatorRequest, classifyTranslatorError, COMMON_LANGUAGE_TAGS, discardTask, newTask, readTranslateModeId, streamTranslate,
} from "@overlay/lib/translator";
import { getConversationMessageAnchorId, scrollToConversationMessage } from "~/components/conversation-quick-jump";
import { nonBodyContent, readBodyText } from "~/components/message/chat-message";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";
import { Popover, PopoverContent, PopoverTrigger } from "~/components/ui/popover";
import { Textarea } from "~/components/ui/textarea";
import { isCliModel } from "~/lib/cli-models";
import { copyTextToClipboard } from "~/lib/clipboard";
import { inReadingOrder, sentenceAround, translationTarget, type ReplyNote } from "~/lib/reply-notes";
import { hasCapability } from "~/lib/runtime-capabilities";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import { useChatInputStore, useSettingsStore } from "~/stores";
import type { MessageDto, QuickMessage } from "~/types";

type Messages = readonly { message: MessageDto }[];
type Place = Pick<ReplyNote, "message" | "part" | "start" | "text">;
type Target = Place & { row: number; quote: string; sentence?: string; context?: string; annotatable: boolean };
type Card = { kind: "note"; id: string; original?: ReplyNote; target: Place } | { kind: "translate"; target: Target };

const NO_NOTES: ReplyNote[] = [];
const BODY = '[data-message-bubble] > [data-part="text"]';
const PRESET_KEYS = ["ok", "no", "more", "plain"] as const;

const elementOf = (node: Node) => node instanceof Element ? node : node.parentElement;

function textNodes(part: Element): Text[] {
  const walker = document.createTreeWalker(part, NodeFilter.SHOW_TEXT, node => {
    const skipped = node.parentElement?.closest(nonBodyContent);
    return skipped && part.contains(skipped) ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT;
  });
  const nodes: Text[] = [];
  while (walker.nextNode()) nodes.push(walker.currentNode as Text);
  return nodes;
}

function offsetsOf(root: Element, range: Range) {
  let length = 0, start = -1, end = -1;
  const nodes = textNodes(root);
  for (const node of nodes) {
    if (range.intersectsNode(node)) {
      const from = node === range.startContainer ? range.startOffset : 0;
      const to = node === range.endContainer ? range.endOffset : node.length;
      if (to > from) {
        if (start < 0) start = length + from;
        end = length + to;
      }
    }
    length += node.length;
  }
  return { text: nodes.map(node => node.data).join(""), start, end };
}

function partOf(content: Element, place: Pick<Place, "message" | "part">): Element | undefined {
  const row = document.getElementById(getConversationMessageAnchorId(place.message));
  return row && content.contains(row) ? row.querySelectorAll(BODY)[place.part] : undefined;
}

/** 位置对不上时按原话重新找，仍找不到或不止一处就不标，免得标错。 */
function rangeOf(content: Element, place: Place): Range | undefined {
  const part = partOf(content, place);
  if (!part || part.getAttribute?.("data-context-shortened") === "true") return undefined;
  const nodes = textNodes(part);
  const text = nodes.map(node => node.data).join("");
  let start = place.start;
  if (!text.startsWith(place.text, start)) {
    start = text.indexOf(place.text);
    if (start < 0 || text.indexOf(place.text, start + 1) >= 0) return undefined;
  }
  const range = new Range();
  let at = 0;
  for (const node of nodes) {
    if (start >= at && start < at + node.length) range.setStart(node, start - at);
    if (start + place.text.length <= at + node.length) {
      range.setEnd(node, start + place.text.length - at);
      return range;
    }
    at += node.length;
  }
  return undefined;
}

function captureSelection(content: Element, messages: Messages): Target | undefined {
  const selection = window.getSelection();
  if (!selection || selection.isCollapsed || !selection.rangeCount) return undefined;
  const range = selection.getRangeAt(0).cloneRange();
  const part = elementOf(range.startContainer)?.closest(BODY);
  if (!part || !content.contains(part) || part.querySelector("iframe") || part.getAttribute?.("data-context-shortened") === "true") return undefined;
  const ending = elementOf(range.endContainer)?.closest(BODY);
  if (ending !== part) {
    // 三击选段落时，浏览器会把终点放到下一块的开头
    if (ending && range.endOffset > 0) return undefined;
    range.setEnd(part, part.childNodes.length);
  }
  const row = part.closest("[data-chat-node]");
  const index = messages.findIndex(({ message }) => getConversationMessageAnchorId(message.id) === row?.id);
  if (index < 0) return undefined;
  const { text: whole, start: from, end: to } = offsetsOf(part, range);
  const raw = whole.slice(from, to);
  const text = raw.trim();
  if (!text) return undefined;
  const start = from + raw.indexOf(text);
  const block = elementOf(range.startContainer)!.closest("p, li, td, th, h1, h2, h3, h4, h5, h6, pre, blockquote, dd, dt") ?? part;
  const local = part.contains(block) ? offsetsOf(block, range) : undefined;
  const at = local ? local.text.indexOf(text, Math.max(0, local.start)) : -1;
  const around = local && at >= 0 ? sentenceAround(local.text, at, at + text.length) : undefined;
  const repeated = whole.indexOf(text) !== whole.lastIndexOf(text);
  const cell = block instanceof HTMLTableCellElement && local?.text.trim() === text ? block : undefined;
  const cells = cell && [...cell.closest("tr")!.cells].map(item => item === cell ? `**${text}**` : item.textContent.trim()).filter(Boolean);
  const { message } = messages[index];
  const role = part.closest("[data-message-role]");
  return {
    message: message.id, row: index, part: [...row!.querySelectorAll(BODY)].indexOf(part), start, text,
    quote: readBodyText([part as HTMLElement], range).trim() || text,
    sentence: around && local!.text.slice(...around),
    context: !repeated ? undefined
      : around ? `${local!.text.slice(around[0], at)}**${text}**${local!.text.slice(at + text.length, around[1])}`
        : cells && cells.length > 1 ? cells.join(" | ") : undefined,
    annotatable: message.role === "ASSISTANT" && !role?.hasAttribute("data-message-loading"),
  };
}

function useNotePresets(): QuickMessage[] {
  const { t } = useTranslation("message");
  const saved = useSettingsStore(state => state.settings?.notePresets);
  return React.useMemo(() => saved ?? PRESET_KEYS.map((key, index) => ({
    id: `6e6f7465-0000-4000-8000-00000000000${index + 1}`,
    title: t(`notes.preset.${key}`),
    content: t(`notes.preset.${key}_content`),
  })), [saved, t]);
}

const presetLabel = (preset: QuickMessage) => preset.title?.trim() || preset.content?.trim() || "";

/** 对话正文上的选字菜单、批注和就地翻译。放在正文容器里，跟着正文一起滚动。 */
export function ReplyNotesLayer({ draftKey, canAnnotate, messages, onQuote }: {
  draftKey: string;
  canAnnotate: boolean;
  messages: Messages;
  onQuote: (text: string) => void;
}) {
  const { t } = useTranslation("message");
  const root = React.useRef<HTMLDivElement>(null);
  const notes = useChatInputStore(state => state.drafts[draftKey]?.notes) ?? NO_NOTES;
  const setNotes = useChatInputStore(state => state.setNotes);
  const canTranslate = useSettingsStore(state => hasCapability(state.settings, "translator"));
  const [pick, setPick] = React.useState<Target>();
  const [card, setCard] = React.useState<Card>();
  const [hovered, setHovered] = React.useState<string>();
  // 正文重排、换字体或改变宽度后，位置要重新量
  const [layout, relayout] = React.useReducer((count: number) => count + 1, 0);
  const latest = React.useRef({ messages, notes, card });
  latest.current = { messages, notes, card };
  const [margin, setMargin] = React.useState(0);

  React.useEffect(() => {
    const content = root.current!.parentElement!;
    let frame = 0;
    const schedule = () => {
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(() => {
        const host = content.parentElement!.getBoundingClientRect();
        // 正文右边先留给消息跳转条，旁注排在它外面
        const room = host.right - content.getBoundingClientRect().right - 44;
        setMargin(room >= 170 ? Math.min(room, 240) : 0);
        relayout();
      });
    };
    const resize = new ResizeObserver(schedule);
    resize.observe(content);
    resize.observe(content.parentElement!);
    const mutation = new MutationObserver(changes => {
      if (changes.some(change => !root.current?.contains(change.target))) schedule();
    });
    mutation.observe(content, { childList: true, subtree: true, characterData: true });
    schedule();
    return () => {
      cancelAnimationFrame(frame);
      resize.disconnect();
      mutation.disconnect();
    };
  }, []);

  React.useEffect(() => {
    let timer = 0, pressed = false;
    const read = (delay: number) => {
      window.clearTimeout(timer);
      timer = window.setTimeout(() => {
        if (!pressed) setPick(root.current ? captureSelection(root.current.parentElement!, latest.current.messages) : undefined);
      }, delay);
    };
    const down = (event: PointerEvent) => { pressed = event.pointerType === "mouse"; };
    const up = () => { pressed = false; read(0); };
    const change = () => {
      if (window.getSelection()?.isCollapsed) setPick(undefined);
      else read(200);
    };
    document.addEventListener("pointerdown", down);
    document.addEventListener("pointerup", up);
    document.addEventListener("selectionchange", change);
    return () => {
      window.clearTimeout(timer);
      document.removeEventListener("pointerdown", down);
      document.removeEventListener("pointerup", up);
      document.removeEventListener("selectionchange", change);
    };
  }, []);

  React.useEffect(() => {
    if (typeof Highlight === "undefined" || !CSS.highlights) return;
    const content = root.current!.parentElement!;
    const marks = new Highlight(), active = new Highlight();
    for (const note of notes) {
      const range = rangeOf(content, note);
      if (range) (note.id === hovered || (card?.kind === "note" && note.id === card.id) ? active : marks).add(range);
    }
    if (card && !(card.kind === "note" && notes.some(note => note.id === card.id))) {
      const range = rangeOf(content, card.target);
      if (range) active.add(range);
    }
    CSS.highlights.set("reply-notes", marks);
    CSS.highlights.set("reply-note-active", active);
    return () => {
      CSS.highlights.delete("reply-notes");
      CSS.highlights.delete("reply-note-active");
    };
  }, [notes, card, hovered, layout, messages]);

  const noteAt = React.useCallback((x: number, y: number) => {
    const content = root.current?.parentElement;
    if (!content) return undefined;
    return latest.current.notes.find(note => Array.from(rangeOf(content, note)?.getClientRects() ?? [])
      .some(rect => x >= rect.left && x <= rect.right && y >= rect.top && y <= rect.bottom));
  }, []);

  const edit = React.useCallback((note: ReplyNote) => {
    setPick(undefined);
    setCard({ kind: "note", id: note.id, original: note, target: note });
  }, []);

  React.useEffect(() => {
    const content = root.current!.parentElement!;
    const click = (event: MouseEvent) => {
      const target = event.target as Element;
      if (root.current?.contains(target)) return;
      if (window.getSelection()?.isCollapsed === false) return;
      const note = target.closest("a, button") ? undefined : noteAt(event.clientX, event.clientY);
      if (note) edit(note);
      else setCard(undefined);
    };
    const move = (event: PointerEvent) => {
      if (event.pointerType === "mouse" && latest.current.notes.length && !root.current?.contains(event.target as Element)) {
        setHovered(noteAt(event.clientX, event.clientY)?.id);
      }
    };
    const key = (event: KeyboardEvent) => {
      if (event.key === "Escape" && latest.current.card?.kind === "translate") setCard(undefined);
    };
    content.addEventListener("click", click);
    content.addEventListener("pointermove", move);
    document.addEventListener("keydown", key);
    return () => {
      content.removeEventListener("click", click);
      content.removeEventListener("pointermove", move);
      document.removeEventListener("keydown", key);
    };
  }, [edit, noteAt]);

  const clear = () => {
    window.getSelection()?.removeAllRanges();
    setPick(undefined);
  };
  const annotate = (target: Target) => {
    clear();
    setCard({ kind: "note", id: createId(), target });
  };
  // 边写边存，切走或刷新时不会丢。一个字没写就当没有这条。
  const write = (id: string, target: Place, original: ReplyNote | undefined, text: string) => setNotes(draftKey, current => {
    const others = current.filter(note => note.id !== id);
    if (!text.trim()) return original ? [...others, original] : others;
    if (original) return [...others, { ...original, note: text.trim() }];
    const { message, row, part, start, text: selected, quote, context } = target as Target;
    return [...others, { id, message, row, part, start, text: selected, quote, ...(context && { context }), note: text.trim() }];
  });

  return (
    <div ref={root} data-testid="reply-notes-layer" className="contents text-sm">
      {pick && !card && (
        <Anchored place={pick} layout={layout} above={44} below={6} className="z-20 flex overflow-hidden rounded-lg border bg-popover text-popover-foreground shadow-md">
          <div role="toolbar" className="flex divide-x" onPointerDown={event => event.preventDefault()} onMouseDown={event => event.preventDefault()}>
            {canAnnotate && pick.annotatable && <MenuButton primary onClick={() => annotate(pick)}>{t("notes.annotate")}</MenuButton>}
            {canTranslate && <MenuButton onClick={() => { clear(); setCard({ kind: "translate", target: pick }); }}>{t("notes.translate")}</MenuButton>}
            <MenuButton onClick={() => { onQuote(pick.quote); clear(); }}>{t("notes.quote")}</MenuButton>
            <MenuButton onClick={() => void copyTextToClipboard(pick.quote).then(
              () => { toast.success(t("notes.copied")); clear(); },
              () => toast.error(t("chat_message.copy_failed")),
            )}>{t("notes.copy")}</MenuButton>
          </div>
        </Anchored>
      )}
      {card?.kind === "translate" && (
        <Anchored key={`${card.target.message}/${card.target.start}`} place={card.target} layout={layout} above={8} below={8}
          className="z-20 w-[min(24rem,calc(100%-2rem))] rounded-xl border bg-popover p-2 text-popover-foreground shadow-lg">
          <Translation target={card.target} onClose={() => setCard(undefined)}
            onAnnotate={canAnnotate && card.target.annotatable ? () => annotate(card.target) : undefined} />
        </Anchored>
      )}
      {!margin && card?.kind === "note" && (
        <Anchored key={card.id} place={card.target} layout={layout} above={8} below={8}
          className="z-20 w-[min(22rem,calc(100%-2rem))] rounded-xl border bg-popover p-2 text-popover-foreground shadow-lg">
          <NoteEditor initial={card.original?.note ?? ""} onChange={text => write(card.id, card.target, card.original, text)}
            onCancel={() => { write(card.id, card.target, card.original, card.original?.note ?? ""); setCard(undefined); }}
            onDone={() => setCard(undefined)} onRemove={card.original && (() => { removeNotes(draftKey, [card.id], t); setCard(undefined); })} />
        </Anchored>
      )}
      {margin > 0 && (notes.length > 0 || card?.kind === "note") && (
        <MarginNotes width={margin} layout={layout} notes={notes} card={card?.kind === "note" ? card : undefined} hovered={hovered}
          onHover={setHovered} onEdit={edit} onRemove={id => removeNotes(draftKey, [id], t)}
          editor={card?.kind === "note" && (
            <NoteEditor key={card.id} initial={card.original?.note ?? ""} onChange={text => write(card.id, card.target, card.original, text)}
              onCancel={() => { write(card.id, card.target, card.original, card.original?.note ?? ""); setCard(undefined); }}
              onDone={() => setCard(undefined)} />
          )} />
      )}
    </div>
  );
}

function removeNotes(draftKey: string, ids: string[], t: (key: string, options?: Record<string, unknown>) => string) {
  const store = useChatInputStore.getState();
  const removed = store.drafts[draftKey]?.notes?.filter(note => ids.includes(note.id)) ?? [];
  if (!removed.length) return;
  store.setNotes(draftKey, notes => notes.filter(note => !ids.includes(note.id)));
  toast.info(t("notes.removed", { count: removed.length }), {
    action: {
      label: t("notes.undo"),
      onClick: () => useChatInputStore.getState().setNotes(draftKey, notes =>
        [...notes, ...removed.filter(note => !notes.some(item => item.id === note.id))]),
    },
  });
}

function MenuButton({ primary, onClick, children }: { primary?: boolean; onClick: () => void; children: React.ReactNode }) {
  return <button type="button" className={cn("px-3 py-2 hover:bg-muted", primary && "font-semibold text-primary")} onClick={onClick}>{children}</button>;
}

/** 贴着选中的文字放，上面放不下就放下面。 */
function Anchored({ place, layout, above, below, className, children }: {
  place: Place; layout: number; above: number; below: number; className?: string; children: React.ReactNode;
}) {
  const ref = React.useRef<HTMLDivElement>(null);
  React.useLayoutEffect(() => {
    const element = ref.current!, content = element.closest<HTMLElement>('[data-testid="reply-notes-layer"]')!.parentElement!;
    const put = () => {
      const range = rangeOf(content, place);
      if (!range) return;
      const rects = range.getClientRects(), first = rects[0], last = rects[rects.length - 1];
      if (!first) return;
      const host = content.getBoundingClientRect(), view = content.parentElement!.getBoundingClientRect();
      const height = element.offsetHeight;
      const under = view.bottom - last.bottom > height + below + 12 || first.top - view.top < height + 12;
      const toolbar = above > below;
      const top = toolbar ? (first.top - view.top > above + 8 ? first.top - height - 8 : last.bottom + below)
        : under ? last.bottom + below : first.top - height - above;
      element.style.top = top - host.top + "px";
      element.style.left = Math.min(Math.max(16, first.left - host.left - 8), Math.max(16, host.width - element.offsetWidth - 16)) + "px";
      element.style.visibility = "visible";
    };
    put();
    const observer = new ResizeObserver(put);
    observer.observe(element);
    return () => observer.disconnect();
  }, [place, layout, above, below]);
  return <div ref={ref} className={cn("absolute", className)} style={{ visibility: "hidden" }}>{children}</div>;
}

/** 旁注和原句对齐，挤在一起时依次往下让。 */
function MarginNotes({ width, layout, notes, card, hovered, editor, onHover, onEdit, onRemove }: {
  width: number; layout: number; notes: ReplyNote[]; card?: Extract<Card, { kind: "note" }>; hovered?: string; editor: React.ReactNode;
  onHover: (id?: string) => void; onEdit: (note: ReplyNote) => void; onRemove: (id: string) => void;
}) {
  const { t } = useTranslation("message");
  const ref = React.useRef<HTMLDivElement>(null);
  const items: { id: string; place: Place; note?: ReplyNote }[] = inReadingOrder(notes).filter(note => note.id !== card?.id)
    .map(note => ({ id: note.id, place: note, note }));
  if (card) items.push({ id: card.id, place: card.target });
  React.useLayoutEffect(() => {
    const element = ref.current!, content = element.closest<HTMLElement>('[data-testid="reply-notes-layer"]')!.parentElement!;
    const put = () => {
      const host = content.getBoundingClientRect().top;
      const placed = [...element.children].flatMap(child => {
        const item = items.find(entry => entry.id === (child as HTMLElement).dataset.note);
        const rect = item && rangeOf(content, item.place)?.getClientRects()[0];
        (child as HTMLElement).hidden = !rect;
        return rect ? [{ child: child as HTMLElement, top: rect.top - host }] : [];
      }).sort((a, b) => a.top - b.top);
      let bottom = 0;
      for (const { child, top } of placed) {
        const at = Math.max(bottom, top - 2);
        child.style.top = at + "px";
        bottom = at + child.offsetHeight + 8;
      }
    };
    put();
    const observer = new ResizeObserver(put);
    for (const child of element.children) observer.observe(child);
    return () => observer.disconnect();
  });
  return (
    <div ref={ref} data-layout={layout} className="absolute top-0 left-full ml-9" style={{ width }} data-testid="reply-notes-margin">
      {items.map(({ id, note }) => note ? (
        <div key={id} data-note={id} onPointerEnter={() => onHover(id)} onPointerLeave={() => onHover(undefined)}
          className={cn("group absolute inset-x-0 rounded-r-lg border-l-2 border-primary py-0.5 pr-7 pl-2.5 text-[13px] leading-relaxed transition-colors",
            hovered === id && "bg-primary/10")}>
          <button type="button" className="line-clamp-4 w-full text-left wrap-anywhere whitespace-pre-wrap" onClick={() => onEdit(note)}>{note.note}</button>
          <Button type="button" variant="ghost" size="icon-xs" aria-label={t("notes.remove")} onClick={() => onRemove(id)}
            className="absolute top-0 right-0.5 text-muted-foreground opacity-0 group-hover:opacity-100 focus-visible:opacity-100"><X /></Button>
        </div>
      ) : (
        <div key={id} data-note={id} className="absolute inset-x-0 z-10 rounded-lg border bg-popover p-2 text-popover-foreground shadow-lg">{editor}</div>
      ))}
    </div>
  );
}

function NoteEditor({ initial, onChange, onCancel, onDone, onRemove }: {
  initial: string; onChange: (text: string) => void; onCancel: () => void; onDone: () => void; onRemove?: () => void;
}) {
  const { t } = useTranslation("message");
  const presets = useNotePresets();
  const [text, setText] = React.useState(initial);
  const [managing, setManaging] = React.useState(false);
  const input = React.useRef<HTMLTextAreaElement>(null);
  React.useEffect(() => {
    const element = input.current!;
    element.focus({ preventScroll: true });
    element.setSelectionRange(element.value.length, element.value.length);
    element.closest("[class~=absolute]")?.scrollIntoView({ block: "nearest", behavior: "smooth" });
  }, []);
  const change = (value: string) => {
    setText(value);
    onChange(value);
  };
  // 上次点的选项直接换掉，自己写的字留着，选项内容接在后面
  const pickPreset = (content: string) => {
    const typed = text.trim();
    change(!typed || presets.some(preset => preset.content?.trim() === typed) ? content : typed + "\n" + content);
    onDone();
  };
  return (
    <div className="space-y-1.5" onKeyDown={event => {
      if (event.nativeEvent.isComposing || managing) return;
      if (event.key === "Escape") {
        event.stopPropagation();
        onCancel();
      } else if (event.key === "Enter" && !event.shiftKey && event.target === input.current) {
        event.preventDefault();
        onDone();
      }
    }}>
      <Textarea ref={input} rows={2} value={text} placeholder={t("notes.placeholder")} data-testid="reply-note-input"
        className="max-h-40 min-h-11 resize-none px-2 py-1.5 text-sm" onChange={event => change(event.target.value)} />
      <div className="flex max-h-24 flex-wrap items-center gap-1 overflow-y-auto">
        {presets.map(preset => (
          <button key={preset.id} type="button" title={preset.content} onClick={() => pickPreset(preset.content?.trim() ?? "")}
            className="max-w-36 truncate rounded-md border bg-background px-2 py-0.5 text-xs hover:bg-muted">{presetLabel(preset)}</button>
        ))}
        {presets.length ? (
          <Button type="button" variant="ghost" size="icon-xs" aria-label={t("notes.manage")} title={t("notes.manage")} onClick={() => setManaging(true)}><SlidersHorizontal /></Button>
        ) : <Button type="button" variant="ghost" size="xs" onClick={() => setManaging(true)}><Plus />{t("notes.add_preset")}</Button>}
      </div>
      <div className="flex items-center justify-between text-xs text-muted-foreground">
        <span>{t("notes.keys")}</span>
        <span className="flex items-center">
          {onRemove && <Button type="button" variant="ghost" size="icon-xs" aria-label={t("notes.remove")} onClick={onRemove}><Trash2 /></Button>}
          <Button type="button" variant="ghost" size="xs" className="text-primary" disabled={!text.trim()} onClick={onDone}>{t("notes.save")}</Button>
        </span>
      </div>
      {managing && <NotePresets presets={presets} close={() => { setManaging(false); input.current?.focus({ preventScroll: true }); }} />}
    </div>
  );
}

function Translation({ target, onClose, onAnnotate }: { target: Target; onClose: () => void; onAnnotate?: () => void }) {
  const { t, i18n } = useTranslation("message");
  const settings = useSettingsStore(state => state.settings);
  const model = readTranslateModeId(settings);
  const cli = isCliModel(settings, model);
  const [language, setLanguage] = React.useState(() => translationTarget(target.text, settings?.translateTargetLanguage as string ?? "zh-CN"));
  const [attempt, retry] = React.useReducer((count: number) => count + 1, 0);
  const [text, setText] = React.useState("");
  const [running, setRunning] = React.useState(true);
  const [error, setError] = React.useState<string>();
  const [copied, setCopied] = React.useState(false);
  const copyTimer = React.useRef(0);
  React.useEffect(() => () => window.clearTimeout(copyTimer.current), []);
  const names = React.useMemo(() => new Intl.DisplayNames(i18n.language, { type: "language" }), [i18n.language]);
  React.useEffect(() => {
    const controller = new AbortController();
    const task = cli ? newTask("selection") : undefined;
    let done = false;
    setText("");
    setError(undefined);
    setRunning(true);
    void streamTranslate({ ...buildTranslatorRequest(target.quote, language, model, model), sentence: target.sentence, ...task }, {
      onEvent: event => {
        if (controller.signal.aborted) return;
        if (event.type === "error") {
          const problem = classifyTranslatorError(event);
          setError(t(problem.code === "model_unavailable" ? "notes.no_model" : "notes.translate_failed"));
        } else {
          setText(event.text);
          done ||= event.type === "done";
        }
      },
      onError: failure => setError(t(classifyTranslatorError(failure).code === "model_unavailable" ? "notes.no_model" : "notes.translate_failed")),
      onClose: () => { if (!controller.signal.aborted) setRunning(false); },
    }, { signal: controller.signal });
    return () => {
      controller.abort();
      if (task && !done) void api.delete(`translator/translate/${encodeURIComponent(task.taskId)}`, { keepalive: true }).catch(() => undefined);
      if (task && done) void discardTask(task.taskId);
    };
  }, [target, language, attempt, model, cli, t]);
  return (
    <div className="space-y-1" data-testid="reply-translation">
      <div className="flex items-center gap-0.5">
        <select aria-label={t("notes.language")} value={language} onChange={event => setLanguage(event.target.value)}
          className="mr-auto max-w-40 rounded-md bg-transparent px-1 py-1 text-sm font-medium hover:bg-muted">
          {[...new Set([language, ...COMMON_LANGUAGE_TAGS])].map(tag => <option key={tag} value={tag} className="bg-popover">{names.of(tag)}</option>)}
        </select>
        <Button type="button" variant="ghost" size="icon-sm" aria-label={t("notes.copy_translation")} title={t("notes.copy_translation")} disabled={running || !text}
          onClick={() => void copyTextToClipboard(text).then(
            () => {
              window.clearTimeout(copyTimer.current);
              setCopied(true);
              copyTimer.current = window.setTimeout(() => setCopied(false), 1500);
            },
            () => {
              window.clearTimeout(copyTimer.current);
              setCopied(false);
              toast.error(t("chat_message.copy_failed"));
            },
          )}>
          {copied ? <Check /> : <Copy />}
        </Button>
        {onAnnotate && <Button type="button" variant="ghost" size="icon-sm" aria-label={t("notes.annotate")} title={t("notes.annotate")} onClick={onAnnotate}><MessageSquareQuote /></Button>}
        <Button type="button" variant="ghost" size="icon-sm" aria-label={t("notes.close")} onClick={onClose}><X /></Button>
      </div>
      <div className="max-h-60 overflow-y-auto px-1.5 pb-1 leading-relaxed whitespace-pre-wrap wrap-anywhere" aria-live="polite">
        {text || (running ? <span className="animate-pulse text-muted-foreground">{t("notes.translating")}</span> : null)}
        {error && <p className="flex items-center justify-between gap-2 text-destructive">{error}
          <Button type="button" variant="outline" size="xs" onClick={retry}>{t("notes.retry")}</Button></p>}
      </div>
    </div>
  );
}

/** 批注选项的新建、修改、排序和删除。手机和网页共用同一份。 */
function NotePresets({ presets, close }: { presets: QuickMessage[]; close: () => void }) {
  const { t } = useTranslation("message");
  const { t: label } = useTranslation("settings");
  const [editing, setEditing] = React.useState<QuickMessage>();
  const [busy, setBusy] = React.useState(false);
  const save = async (next: QuickMessage[]) => {
    setBusy(true);
    try {
      const saved = await api.put<QuickMessage[]>("note-presets", next, { retry: 0 });
      const store = useSettingsStore.getState();
      if (store.settings) store.setSettings({ ...store.settings, notePresets: saved });
      setEditing(undefined);
    } catch (error) {
      reportSettingsError(error, label("common.save_failed"));
    } finally {
      setBusy(false);
    }
  };
  const move = (index: number, by: number) => {
    const next = [...presets];
    next.splice(index + by, 0, ...next.splice(index, 1));
    void save(next);
  };
  return (
    <Dialog open onOpenChange={open => { if (!open && !busy) close(); }}>
      <DialogContent className="max-h-[85dvh] gap-2 overflow-y-auto sm:max-w-md" data-testid="note-presets" onKeyDown={event => event.stopPropagation()}>
        <DialogHeader className="flex-row items-center justify-between pr-8">
          <DialogTitle>{t(editing ? "notes.edit_preset" : "notes.presets")}</DialogTitle>
          {!editing && <Button type="button" size="sm" variant="outline" disabled={busy} onClick={() => setEditing(newQuickMessage())}><Plus />{label("common.create")}</Button>}
        </DialogHeader>
        <DialogDescription className="sr-only">{t("notes.presets_empty")}</DialogDescription>
        {editing ? (
          <div className="space-y-2">
            <SettingsField label={label("extensions.fields.title")}>
              <Input autoFocus disabled={busy} value={editing.title ?? ""} placeholder={t("notes.title_hint")} onChange={event => setEditing({ ...editing, title: event.target.value })} />
            </SettingsField>
            <SettingsField label={t("notes.preset_content")}>
              <Textarea rows={4} disabled={busy} value={editing.content ?? ""} onChange={event => setEditing({ ...editing, content: event.target.value })} />
            </SettingsField>
            <div className="flex justify-end gap-2">
              <Button type="button" variant="ghost" size="sm" disabled={busy} onClick={() => setEditing(undefined)}>{label("common.cancel")}</Button>
              <Button type="button" size="sm" disabled={busy || !editing.content?.trim()} onClick={() => {
                const next = { ...editing, title: editing.title?.trim() ?? "", content: editing.content!.trim() };
                void save(presets.some(item => item.id === next.id) ? presets.map(item => item.id === next.id ? next : item) : [...presets, next]);
              }}>{label(busy ? "common.saving" : "common.save")}</Button>
            </div>
          </div>
        ) : presets.length ? (
          <ul className="divide-y">
            {presets.map((preset, index) => (
              <li key={preset.id} className="flex items-center gap-0.5 py-1.5">
                <button type="button" className="min-w-0 flex-1 rounded-md px-1 py-0.5 text-left hover:bg-muted" onClick={() => setEditing(preset)}>
                  <span className="block truncate text-sm font-medium">{presetLabel(preset)}</span>
                  <span className="block truncate text-xs text-muted-foreground">{preset.content}</span>
                </button>
                <Button type="button" variant="ghost" size="icon-sm" disabled={busy || index === 0} aria-label={t("notes.move_up", { name: presetLabel(preset) })} onClick={() => move(index, -1)}><ArrowUp /></Button>
                <Button type="button" variant="ghost" size="icon-sm" disabled={busy || index === presets.length - 1} aria-label={t("notes.move_down", { name: presetLabel(preset) })} onClick={() => move(index, 1)}><ArrowDown /></Button>
                <Button type="button" variant="ghost" size="icon-sm" disabled={busy} aria-label={t("notes.delete_preset", { name: presetLabel(preset) })}
                  onClick={() => void save(presets.filter(item => item.id !== preset.id))}><Trash2 /></Button>
              </li>
            ))}
          </ul>
        ) : <p className="py-4 text-sm text-muted-foreground">{t("notes.presets_empty")}</p>}
      </DialogContent>
    </Dialog>
  );
}

/** 输入栏里的「N 条批注」，点开逐条查看。没有批注时不占位置。 */
export function ReplyNotesChip({ draftKey, messages, onRevealMessage }: {
  draftKey: string;
  messages: Messages;
  onRevealMessage?: (messageId: string) => boolean;
}) {
  const { t } = useTranslation("message");
  const notes = useChatInputStore(state => state.drafts[draftKey]?.notes) ?? NO_NOTES;
  const [open, setOpen] = React.useState(false);
  if (!notes.length) return null;
  const locate = (note: ReplyNote) => {
    setOpen(false);
    if (!messages.some(({ message }) => message.id === note.message)) {
      toast.info(t("notes.source_gone"));
      return;
    }
    const revealed = onRevealMessage?.(note.message) ?? false;
    const scrollNow = () => {
      const content = document.querySelector('[data-testid="reply-notes-layer"]')?.parentElement;
      const range = content && rangeOf(content, note);
      if (range) elementOf(range.startContainer)?.scrollIntoView({ block: "center", behavior: "smooth" });
      else scrollToConversationMessage(note.message);
    };
    if (revealed && typeof window !== "undefined") {
      window.requestAnimationFrame(() => window.requestAnimationFrame(scrollNow));
    } else {
      scrollNow();
    }
  };
  return (
    <div className="flex px-2 pt-1">
      <div className="flex items-center rounded-lg border bg-background text-xs" data-testid="reply-notes-chip">
        <Popover open={open} onOpenChange={setOpen}>
          <PopoverTrigger asChild>
            <button type="button" className="flex items-center gap-1.5 rounded-l-lg py-1.5 pr-1.5 pl-2.5 hover:bg-muted">
              <Pencil className="size-3.5" />{t("notes.count", { count: notes.length })}
            </button>
          </PopoverTrigger>
          <PopoverContent align="start" side="top" className="max-h-80 w-80 max-w-[94vw] overflow-y-auto p-1.5">
            <ul className="divide-y">
              {inReadingOrder(notes).map(note => (
                <li key={note.id} className="flex items-start gap-1 py-1">
                  <button type="button" className="min-w-0 flex-1 rounded-md px-1.5 py-1 text-left hover:bg-muted" onClick={() => locate(note)}>
                    <span className="line-clamp-2 border-l-2 border-primary pl-2 text-xs text-muted-foreground">{note.quote}</span>
                    <span className="mt-1 line-clamp-3 text-sm whitespace-pre-wrap">{note.note}</span>
                  </button>
                  <Button type="button" variant="ghost" size="icon-xs" aria-label={t("notes.remove")} onClick={() => removeNotes(draftKey, [note.id], t)}><Trash2 /></Button>
                </li>
              ))}
            </ul>
          </PopoverContent>
        </Popover>
        <button type="button" aria-label={t("notes.remove_all")} className="rounded-r-lg p-2 text-muted-foreground hover:bg-muted"
          onClick={() => removeNotes(draftKey, notes.map(note => note.id), t)}><X className="size-3" /></button>
      </div>
    </div>
  );
}
