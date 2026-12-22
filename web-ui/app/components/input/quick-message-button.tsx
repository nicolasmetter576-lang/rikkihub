import * as React from "react";
import { Pencil, Plus, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { usePanelDraft } from "~/hooks/use-panel-draft";
import { createLongPress } from "@overlay/lib/long-press";
import { newQuickMessage } from "@overlay/lib/settings";
import { reportSettingsError, SettingsField } from "@overlay/components/settings/settings-ui";
import { AppearanceIcon } from "~/components/appearance-icon";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import {
  DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuLabel, DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Input } from "~/components/ui/input";
import { Sheet, SheetContent, SheetDescription, SheetHeader, SheetTitle } from "~/components/ui/sheet";
import { Switch } from "~/components/ui/switch";
import { Textarea } from "~/components/ui/textarea";
import { getAssistantDisplayName } from "~/lib/display";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { AssistantProfile, QuickMessage, Settings } from "~/types";

type Props = {
  assistantId?: string;
  disabled?: boolean;
  inputRef: React.RefObject<HTMLTextAreaElement | null>;
  value: string;
  onChange: (value: string) => void;
};

export function QuickMessageButton({ assistantId, disabled, inputRef, value, onChange }: Props) {
  const { t } = useTranslation("input");
  const settings = useSettingsStore(state => state.settings);
  const assistant = settings?.assistants.find(item => item.id === assistantId);
  const unavailable = disabled || !assistant;
  const [pressing, setPressing] = React.useState(false);
  const [menu, setMenu] = React.useState(false);
  const [drawer, setDrawer] = React.useState<"list" | "new" | null>(null);
  const trigger = React.useRef<HTMLButtonElement>(null);
  const inserted = React.useRef(false);
  const active = React.useMemo(() => {
    const ids = new Set(assistant?.quickMessageIds);
    return settings?.quickMessages?.filter(item => ids.has(item.id) && item.content?.trim()) ?? [];
  }, [assistant?.quickMessageIds, settings?.quickMessages]);

  function showDrawer(start: "list" | "new") {
    setMenu(false);
    setDrawer(start);
  }
  const press = React.useMemo(() => createLongPress(() => ({
    onPressingChange: setPressing,
    onClick: () => setMenu(open => !open),
    onLongPress: () => showDrawer("list"),
  })), []);
  React.useEffect(() => {
    window.addEventListener("blur", press.cancel);
    return () => {
      press.cancel();
      window.removeEventListener("blur", press.cancel);
    };
  }, [press]);
  React.useLayoutEffect(() => {
    if (unavailable) {
      press.cancel();
      setMenu(false);
    }
  }, [unavailable, press]);

  return <>
    <DropdownMenu open={menu && !unavailable && !drawer} onOpenChange={setMenu}>
      <DropdownMenuTrigger asChild
        onPointerDown={event => {
          // Radix normally opens on pointer down. Wait for a release or the long-press timer.
          event.preventDefault();
          if (!event.isPrimary || event.button !== 0 || unavailable) return;
          event.currentTarget.setPointerCapture(event.pointerId);
          press.down(event);
        }}
        onKeyDown={event => {
          if (event.key === "ContextMenu" || (event.shiftKey && ["Enter", "F10"].includes(event.key))) {
            event.preventDefault();
            showDrawer("list");
          }
        }}>
        <Button ref={trigger} type="button" variant="ghost" size="icon-sm" disabled={unavailable}
          className={cn("shrink-0 select-none text-muted-foreground hover:text-foreground [-webkit-touch-callout:none] motion-reduce:transition-none",
            (menu || drawer) && "bg-primary/10 text-primary")}
          data-testid="quick-message-button" aria-label={t("quick.title")} aria-description={t("quick.shortcuts")}
          aria-keyshortcuts="Shift+Enter Shift+F10" title={t("quick.title")}
          onPointerMove={event => { if (event.isPrimary) press.move(event); }}
          onPointerUp={event => { if (event.isPrimary && event.button === 0) press.up(); }}
          onPointerCancel={press.cancel} onLostPointerCapture={press.cancel}
          onClick={event => { if (event.detail === 0 && !drawer) setMenu(true); }}
          onContextMenu={event => {
            event.preventDefault();
            if (event.button === 2 && !unavailable) {
              press.cancel();
              showDrawer("list");
            }
          }}>
          <AppearanceIcon slot="action/zap" className={cn(
            "size-4 motion-safe:transition-transform motion-safe:duration-180 motion-safe:ease-out",
            pressing && "motion-safe:scale-85 motion-safe:-rotate-6 motion-safe:duration-90",
          )} />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent side="top" align="start" className={cn(
        "max-h-72 w-[min(92vw,20rem)] overflow-y-auto data-[state=open]:duration-170 data-[state=closed]:duration-110 ease-out",
        "motion-safe:[&_[role=menuitem]]:transition-colors motion-reduce:animate-none!",
      )}
        onCloseAutoFocus={event => {
          if (drawer || inserted.current) event.preventDefault();
          if (inserted.current) {
            inserted.current = false;
            inputRef.current?.focus();
          }
        }}>
        {active.length ? active.map(item =>
          <DropdownMenuItem key={item.id} className="items-start" onSelect={() => {
            const separator = value && !value.endsWith("\n") ? "\n" : "";
            inserted.current = true;
            onChange(value + separator + item.content.trim());
          }}>
            <div className="min-w-0">
              <div className="truncate text-sm font-medium">{item.title?.trim() || t("chat.quick_message_default_title")}</div>
              <div className="mt-0.5 line-clamp-2 break-words text-xs text-muted-foreground">{item.content.trim()}</div>
            </div>
          </DropdownMenuItem>) : <>
          <DropdownMenuLabel className="text-xs font-normal text-muted-foreground">
            {t(settings?.quickMessages?.length ? "quick.noneEnabled" : "settings:extensions.empty_quick")}
          </DropdownMenuLabel>
          {!!settings?.quickMessages?.length && <DropdownMenuItem onSelect={() => showDrawer("list")}>
            {t("quick.enableExisting")}
          </DropdownMenuItem>}
          <DropdownMenuItem onSelect={() => showDrawer("new")}><Plus />{t("settings:extensions.new_quick")}</DropdownMenuItem>
        </>}
      </DropdownMenuContent>
    </DropdownMenu>
    {drawer && assistant && settings && <QuickMessageDrawer key={assistant.id} assistant={assistant} settings={settings}
      create={drawer === "new"} close={() => { setDrawer(null); trigger.current?.focus({ preventScroll: true }); }} />}
  </>;
}

type Draft = { value: QuickMessage; original?: QuickMessage };
type Confirmation = { kind: "edit" | "delete"; item: QuickMessage };

const dialogMotion = cn(
  "motion-safe:[&_button:not([role]):enabled:active]:scale-95",
  "motion-reduce:animate-none! motion-reduce:transition-none! motion-reduce:**:transition-none!",
  "motion-reduce:[[data-slot$=-overlay]:has(+_&)]:animate-none!",
);

function QuickMessageDrawer({ assistant, settings, create, close }: {
  assistant: AssistantProfile;
  settings: Settings;
  create: boolean;
  close: () => void;
}) {
  const { t } = useTranslation("input");
  const { t: label } = useTranslation("settings");
  const [target, setTarget] = usePanelDraft<string>(`quick-edit/${assistant.id}`);
  const [stored, remember, isCurrent] = usePanelDraft<Draft>(`quick/${assistant.id}/${target}`);
  const [fresh, setFresh] = React.useState<Draft>(() => ({ value: newQuickMessage() }));
  const item = settings.quickMessages?.find(entry => entry.id === target);
  const draft = stored ?? (target === "new" ? fresh : item && { value: item, original: item });
  const [saving, setSaving, isCurrentSave] = usePanelDraft<boolean>(
    `quick-save/${assistant.id}/${draft?.value.id}`,
  );
  React.useLayoutEffect(() => {
    if (create) setTarget("new");
  }, [create, setTarget]);
  function setDraft(value: Draft | null) {
    if (value) remember(value);
    else {
      remember(undefined);
      setTarget(current => current === target ? undefined : current);
    }
  }
  function edit(id: string) {
    if (id === "new") setFresh({ value: newQuickMessage() });
    setTarget(id);
  }
  const [confirm, setConfirm] = React.useState<Confirmation | null>(null);
  const [updating, setUpdating] = React.useState(false);
  const busy = updating || saving;
  const items = settings.quickMessages ?? [];
  const enabled = new Set(assistant.quickMessageIds);
  const name = (item: QuickMessage) => item.title?.trim() || t("chat.quick_message_default_title");
  const owners = confirm && settings.assistants.filter(owner => owner.quickMessageIds?.includes(confirm.item.id));
  const original = confirm && items.find(item => item.id === confirm.item.id);
  const changed = confirm && (!original || original.title !== confirm.item.title || original.content !== confirm.item.content);

  async function update(action: () => Promise<unknown>, fallback: string, success?: string) {
    if (busy || (draft && (!isCurrent() || !isCurrentSave()))) return;
    if (draft) setSaving(true);
    else setUpdating(true);
    try {
      await action();
      if (success) {
        toast.success(success);
        if (draft && isCurrent()) setDraft(null);
        setConfirm(null);
      }
    } catch (error) {
      reportSettingsError(error, fallback);
    } finally {
      if (draft) setSaving(undefined);
      else setUpdating(false);
    }
  }

  return (
    <Sheet defaultOpen>
      <SheetContent side="right" className={cn(
        "w-[min(96vw,28rem)] gap-0 sm:max-w-md data-[state=open]:duration-240 data-[state=closed]:duration-160",
        "data-[state=open]:ease-[cubic-bezier(.2,.8,.2,1)] data-[state=closed]:ease-in", dialogMotion,
      )} data-testid="quick-message-drawer" onCloseAutoFocus={event => {
        event.preventDefault();
        close();
      }}>
        <SheetHeader className="gap-1 border-b px-3 py-3 pr-12">
          <div className="flex items-center justify-between gap-2">
            <SheetTitle className="text-base">{t("quick.title")}</SheetTitle>
            {!draft && <Button type="button" size="sm" variant="outline" disabled={busy}
              onClick={() => edit("new")}>
              <Plus />{label("common.create")}
            </Button>}
          </div>
          <SheetDescription className="break-words text-xs">
            {t("quick.scope", { name: getAssistantDisplayName(assistant) })}
          </SheetDescription>
        </SheetHeader>
        <div className="min-h-0 flex-1 overflow-y-auto overscroll-contain px-3 pb-3">
          {draft && <div className={cn("space-y-2 border-b py-3",
            !create && "motion-safe:animate-in motion-safe:fade-in-40 motion-safe:duration-160 motion-safe:ease-out")}>
            <SettingsField label={label("extensions.fields.title")}>
              <Input autoFocus disabled={busy} value={draft.value.title ?? ""}
                onChange={e => setDraft({ ...draft, value: { ...draft.value, title: e.target.value } })} />
            </SettingsField>
            <SettingsField label={label("extensions.fields.content")}>
              <Textarea rows={4} className="max-h-[35dvh] min-h-24" disabled={busy} value={draft.value.content ?? ""}
                onChange={e => setDraft({ ...draft, value: { ...draft.value, content: e.target.value } })} />
            </SettingsField>
            <div className="flex justify-end gap-2">
              <Button type="button" variant="ghost" size="sm" disabled={busy}
                onClick={() => setDraft(null)}>{label("common.cancel")}</Button>
              <Button type="button" size="sm" disabled={busy || !draft.value.content?.trim()} onClick={() => {
                if (draft.original) setConfirm({ kind: "edit", item: draft.original });
                else void update(
                  () => api.post("quick-messages?assistantId=" + encodeURIComponent(assistant.id), draft.value, { retry: 0 }),
                  label("common.create_failed"), t("quick.created"),
                );
              }}>{label(busy ? "common.saving" : "common.save")}</Button>
            </div>
          </div>}
          {!items.length && !draft && <p className="py-5 text-center text-sm text-muted-foreground">{label("extensions.empty_quick")}</p>}
          <ul className="divide-y">
            {items.map(item => <li key={item.id} className={cn(
              "flex min-w-0 items-center gap-1 py-2 motion-safe:transition-colors",
              draft?.original?.id === item.id && "bg-primary/5",
            )}>
              <div className="mr-1 min-w-0 flex-1">
                <div className="truncate text-sm font-medium">{name(item)}</div>
                <p className="line-clamp-2 text-xs break-words text-muted-foreground">
                  {item.content?.trim() || t("quick.emptyText")}
                </p>
              </div>
              <Switch checked={enabled.has(item.id)} disabled={busy || !!draft}
                aria-label={t("quick.enabled", { name: name(item) })}
                onCheckedChange={enabled => void update(
                  () => api.put(`assistants/${assistant.id}/quick-messages/${item.id}`, { enabled }, { retry: 0 }),
                  label("common.save_failed"),
                )} />
              <Button type="button" variant="ghost" size="icon-sm" disabled={busy || !!draft}
                aria-label={t("quick.edit", { name: name(item) })}
                onClick={() => edit(item.id)}><Pencil /></Button>
              <Button type="button" variant="ghost" size="icon-sm" disabled={busy || !!draft}
                aria-label={t("quick.delete", { name: name(item) })}
                onClick={() => setConfirm({ kind: "delete", item })}><Trash2 /></Button>
            </li>)}
          </ul>
        </div>
        {confirm && <Dialog open onOpenChange={open => { if (!open) setConfirm(null); }}>
          <DialogContent className={cn("max-h-[85dvh] overflow-y-auto duration-160 ease-out", dialogMotion)}>
            <DialogHeader>
              <DialogTitle className="break-words">
                {t(confirm.kind === "edit" ? "quick.saveTitle" : "quick.deleteTitle", { name: name(confirm.item) })}
              </DialogTitle>
              <DialogDescription className="break-words">
                {changed ? t("quick.changed") : owners?.length ?
                  t(confirm.kind === "edit" ? "quick.editShared" : "quick.deleteShared", {
                    names: owners.map(getAssistantDisplayName).join(" · "),
                  }) : t("quick.unused")}
              </DialogDescription>
            </DialogHeader>
            <DialogFooter>
              <Button type="button" variant="outline" disabled={busy}
                onClick={() => setConfirm(null)}>{label("common.cancel")}</Button>
              <Button type="button" variant={confirm.kind === "delete" ? "destructive" : "default"}
                disabled={busy || !!changed} onClick={() => {
                  const path = `quick-messages/${confirm.item.id}`;
                  const remove = confirm.kind === "delete";
                  const change = {
                    original: confirm.item,
                    owners: owners?.map(owner => owner.id) ?? [],
                    replacement: remove ? null : draft!.value,
                  };
                  void update(() => api.patch(path, change, { retry: 0 }),
                    label(remove ? "common.delete_failed" : "common.save_failed"),
                    label(remove ? "common.deleted" : "common.saved"));
                }}>{label(confirm.kind === "delete" ? "common.delete" : "common.save")}</Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>}
      </SheetContent>
    </Sheet>
  );
}
