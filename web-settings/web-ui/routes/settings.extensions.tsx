import { SettingsPending } from "~/components/settings-pending";
import * as React from "react";

import { Plus, Trash2 } from "lucide-react";
import { useTranslation } from "react-i18next";
import { useLocation, useSearchParams } from "react-router";
import { createId } from "@overlay/lib/id";
import { useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Textarea } from "~/components/ui/textarea";
import {
  ConfirmDeleteDialog,
  SettingsField,
  SettingsPageHeader,
  SettingsSegmented,
  SettingsSelectField,
  SettingsSwitchRow,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { extractErrorMessage } from "~/lib/error";
import { getDisplayName } from "~/lib/display";
import { newMcpServer, newQuickMessage, parseMcpHeaders, serializeMcpHeaders } from "@overlay/lib/settings";
import { GlobalRegexPanel } from "@overlay/components/tavern/global-regex-panel";
import { DicePanel } from "@overlay/components/tavern/dice-panel";
import { LorebooksPanel } from "@overlay/components/tavern/lorebooks-panel";
import { PromptLibraryPanel } from "@overlay/components/tavern/prompt-library-panel";
import api, { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { McpHeaderPair, McpServerConfig, QuickMessage } from "@overlay/types/settings";

type ExtensionTab = "quick" | "library" | "lorebook" | "dice" | "regex" | "mcp";
const EXTENSION_TABS: ReadonlyArray<ExtensionTab> = ["quick", "library", "lorebook", "dice", "regex", "mcp"];

/** `?tab=` from the chat-bar extension picker's "go manage" links (`mode` is the old name of `library`). */
export function extensionTabFromSearch(search: string): ExtensionTab {
  const tab = new URLSearchParams(search).get("tab");
  if (tab === "mode") return "library";
  return EXTENSION_TABS.find((item) => item === tab) ?? "quick";
}

export default function SettingsExtensionsPage() {
  const { t } = useTranslation("settings");
  const { t: tt } = useTranslation("tavern");
  const settings = useSettingsStore((state) => state.settings);
  const location = useLocation();
  const tab = extensionTabFromSearch(location.search);
  const [, setParams] = useSearchParams();
  const [deleteTarget, setDeleteTarget] = React.useState<{ kind: ExtensionTab; id: string; name: string } | null>(
    null,
  );
  const [deleting, setDeleting] = React.useState(false);

  if (!settings) return <SettingsPending />;
  const quickMessages = settings?.quickMessages ?? [];
  const promptLibrary = settings?.promptLibrary ?? [];
  const lorebooks = settings?.lorebooks ?? [];
  const dice = settings?.dice ?? [];
  const globalRegexScripts = settings?.tavern?.regexScripts ?? [];
  const mcpServers = settings?.mcpServers ?? [];

  return (
    <div className="space-y-6">
      <SettingsPageHeader title={t("extensions.title")} description={t("extensions.description")} />
      <SettingsSegmented
        value={tab}
        onChange={next => setParams(current => {
          current.set("tab", next);
          return current;
        })}
        options={[
          { value: "quick", label: t("extensions.tab_quick") },
          { value: "library", label: tt("library.tab") },
          { value: "lorebook", label: tt("worldinfo.tab") },
          { value: "dice", label: tt("dice.tab") },
          { value: "regex", label: tt("regex.tab") },
          { value: "mcp", label: t("extensions.tab_mcp") },
        ]}
      />

      {tab === "quick" ? (
        <ExtensionList kind="quick"
          items={quickMessages}
          onDelete={(item) =>
            setDeleteTarget({ kind: "quick", id: item.id, name: item.title?.trim() || t("input:chat.quick_message_default_title") })
          }
        />
      ) : null}
      {tab === "library" ? <PromptLibraryPanel entries={promptLibrary} /> : null}
      {tab === "lorebook" ? <LorebooksPanel books={lorebooks} /> : null}
      {tab === "dice" ? <DicePanel dice={dice} /> : null}
      {tab === "regex" ? <GlobalRegexPanel scripts={globalRegexScripts} /> : null}
      {tab === "mcp" ? (
        <ExtensionList kind="mcp"
          items={mcpServers}
          onDelete={(item) =>
            setDeleteTarget({
              kind: "mcp",
              id: item.id,
              name: item.commonOptions.name || t("common.unnamed"),
            })
          }
        />
      ) : null}

      <ConfirmDeleteDialog
        open={deleteTarget !== null}
        onOpenChange={(open) => {
          if (!open) setDeleteTarget(null);
        }}
        title={t("common.delete")}
        description={t("extensions.delete_confirm", { name: deleteTarget?.name ?? "" })}
        loading={deleting}
        onConfirm={async () => {
          if (!deleteTarget) return;
          setDeleting(true);
          try {
            const path =
              deleteTarget.kind === "quick" ? `quick-messages/${deleteTarget.id}` : `mcp-servers/${deleteTarget.id}`;
            await api.delete(path);
            toast.success(t("common.deleted"));
            setDeleteTarget(null);
          } catch (error) {
            reportSettingsError(error, t("common.delete_failed"));
          } finally {
            setDeleting(false);
          }
        }}
      />
    </div>
  );
}

type Extension = QuickMessage | McpServerConfig;
type Header = McpHeaderPair & { rowId: string | number; originalIndex?: number; originalName?: string };
type Fields = {
  title: string;
  content: string;
  name: string;
  enable: boolean;
  url: string;
  type: string;
  headers: Header[];
};
type Field = keyof Fields;
type Edit = { base: Partial<Fields>; changes: Partial<Fields> };

function fields(item: Extension): Fields {
  const mcp = "commonOptions" in item ? item : null;
  return {
    title: "title" in item ? item.title ?? "" : "",
    content: "content" in item ? item.content ?? "" : "",
    name: mcp?.commonOptions.name ?? "",
    enable: mcp?.commonOptions.enable ?? false,
    url: mcp?.url ?? "",
    type: mcp?.type ?? "streamable_http",
    headers: parseMcpHeaders(mcp?.commonOptions.headers).map((row, originalIndex) => ({
      ...row, rowId: originalIndex, originalIndex, originalName: row.first,
    })),
  };
}

function ExtensionList<T extends Extension>({ kind, items, onDelete }: {
  kind: "quick" | "mcp";
  items: T[];
  onDelete: (item: T) => void;
}) {
  const { t } = useTranslation("settings");
  const [created, setCreated] = useSettingsDraft<Extension | null>(`new-${kind}`, null);
  const [open, setOpen] = useSettingsDraft<string | null>(`open-${kind}`, null);
  return (
    <div className="space-y-3">
      <Button onClick={() => {
        const draft = created ?? (kind === "quick" ? newQuickMessage() : newMcpServer("streamable_http"));
        setCreated(draft);
        setOpen(draft.id);
        requestAnimationFrame(() => document.getElementById(`extension-${draft.id}`)?.focus());
      }}>
        <Plus className="size-4" />{t(kind === "quick" ? "extensions.new_quick" : "extensions.new_mcp")}
      </Button>
      {!created && items.length === 0 && (
        <p className="text-sm text-muted-foreground">{t(kind === "quick" ? "extensions.empty_quick" : "extensions.empty_mcp")}</p>
      )}
      <div className="rk-group divide-y">
        {created && (
          <ExtensionEditor key={created.id} item={created} open={open === created.id}
            toggle={() => setOpen(open === created.id ? null : created.id)}
            onCreate={id => {
              setCreated(null);
              setOpen(current => current === created.id ? id : current);
            }} />
        )}
        {items.map(item => (
          <ExtensionEditor key={item.id} item={item} open={open === item.id}
            toggle={() => setOpen(open === item.id ? null : item.id)}
            onDelete={() => onDelete(item)} />
        ))}
      </div>
    </div>
  );
}

function ExtensionEditor({ item, open, toggle, onDelete, onCreate }: {
  item: Extension;
  open: boolean;
  toggle: () => void;
  onDelete?: () => void;
  onCreate?: (id: string | null) => void;
}) {
  const { t } = useTranslation("settings");
  const mcp = "commonOptions" in item;
  const group = mcp ? "mcpServers" : "quickMessages";
  const key = `${group}/${item.id}`;
  const [edit, setEdit] = useSettingsDraft<Edit | undefined>(key, undefined);
  const [saving, setSaving] = useSettingsDraft(`saving-${key}`, false);
  const [error, setError] = useSettingsDraft<string | null>(`error-${key}`, null);
  const remote = fields(item);
  const draft = { ...remote, ...edit?.changes };
  const name = getDisplayName(mcp ? draft.name : draft.title, t("common.unnamed"));
  const labels: Record<Field, string> = {
    title: t("extensions.fields.title"), content: t("extensions.fields.content"),
    name: t("common.name"), enable: t("common.enabled"), type: t("extensions.fields.transport"),
    url: t("extensions.fields.url"), headers: t("extensions.fields.headers"),
  };
  const touched = Object.keys(edit?.changes ?? {}) as Field[];
  const conflicts = touched.filter(field => {
    const saved = JSON.stringify(remote[field]);
    return saved !== JSON.stringify(edit!.base[field]) && saved !== JSON.stringify(draft[field]);
  });
  if (edit?.changes.headers && edit.base.url !== remote.url && !conflicts.includes("url")) conflicts.push("url");
  const change = <K extends Field>(field: K, value: Fields[K], keep = false) => {
    setError(null);
    setEdit(current => {
      const changes = { ...current?.changes };
      const base = { ...current?.base };
      if (!saving && JSON.stringify(value) === JSON.stringify(remote[field])) {
        delete changes[field];
        if (field === "url" && changes.headers) base.url = remote.url;
        else delete base[field];
      } else {
        if (field === "headers" && !("url" in base)) base.url = remote.url;
        if (keep || !(field in base)) base[field] = remote[field];
        changes[field] = value;
      }
      return Object.keys(changes).length ? { changes, base } : undefined;
    });
  };
  const headers = draft.headers;
  const sendingHeaders = onCreate || edit?.changes.headers;
  const sentHeaders = sendingHeaders ? serializeMcpHeaders(headers) : headers;
  const replacingUrl = draft.url !== remote.url && sentHeaders.some(row => row.second === null && row.valueConfigured);
  const unresolved = sentHeaders.some(row => row.second === null && !row.valueConfigured);
  const save = async () => {
    setSaving(true);
    setError(null);
    try {
      let saved: Extension;
      if ("commonOptions" in item) {
        const original = {
          id: item.id, type: remote.type, url: remote.url,
          commonOptions: {
            name: remote.name, enable: remote.enable,
            headers: remote.headers.map(row => ({ first: row.first, second: "" })),
          },
        };
        const payload = {
          id: item.id, url: draft.url, type: draft.type,
          commonOptions: {
            enable: draft.enable, name: draft.name,
            headers: sendingHeaders
              ? sentHeaders.map(({ rowId: _, ...value }) => value)
              : undefined,
          },
        };
        saved = onCreate
          ? await api.post<McpServerConfig>("mcp-servers", payload)
          : await api.put<McpServerConfig>(`mcp-servers/${item.id}`, { ...payload, webMcpEditBase: original });
      } else {
        const replacement = { ...item, title: draft.title, content: draft.content };
        if (onCreate) saved = await api.post<QuickMessage>("quick-messages", replacement);
        else {
          const owners = useSettingsStore.getState().settings!.assistants
            .filter(owner => owner.quickMessageIds?.includes(item.id)).map(owner => owner.id);
          await api.patch(`quick-messages/${item.id}`, { original: item, owners, replacement }, { retry: 0 });
          saved = replacement;
        }
      }
      const latest = fields(saved);
      const remaining = (current: Edit | undefined) => {
        if (!current || current === edit) return undefined;
        const changes = { ...current.changes };
        for (const field of Object.keys(changes) as Field[]) {
          if (changes[field] === edit?.changes[field]) delete changes[field];
        }
        if (changes.headers) {
          changes.headers = changes.headers.map(row => {
            // The server projects only submitted rows. Filtered names have no value to inherit.
            const index = sentHeaders.findIndex(sent => sent.rowId === row.rowId);
            const sent = sentHeaders[index];
            const returned = latest.headers[index];
            if (!sent || !returned || sent.first !== returned.first) {
              return { rowId: row.rowId, first: row.first, second: row.second };
            }
            if (row.second === sent.second) return { ...returned, rowId: row.rowId, first: row.first };
            return { ...row, originalIndex: index, originalName: returned.first };
          });
        }
        return Object.keys(changes).length ? { base: latest, changes } : undefined;
      };
      useSettingsStore.setState(state => {
        if (!state.settings) return state;
        const list = state.settings[group] ?? [];
        const current = list.find(entry => entry.id === saved.id);
        if (onCreate ? !!current : current !== item) return state;
        const updated = onCreate ? [...list, saved] : list.map(entry => entry.id === saved.id ? saved : entry);
        return { settings: { ...state.settings, [group]: updated } };
      });
      if (onCreate) {
        setEdit(remaining, `${group}/${saved.id}`);
        onCreate(saved.id);
      } else setEdit(remaining);
      toast.success(t(onCreate ? "common.created" : "common.saved"));
    } catch (reason) {
      setError(reason instanceof ApiError && reason.code === 409 ? t("extensions.changed") :
        extractErrorMessage(reason, t("common.save_failed")));
    } finally {
      setSaving(false);
    }
  };

  return (
    <div className="px-2 py-1">
      <button className="flex min-h-10 w-full items-center gap-2 text-left text-sm" aria-expanded={open} onClick={toggle}>
        <span className="min-w-0 flex-1 truncate font-medium">{name}</span>
        {!mcp && <span className="min-w-0 flex-1 truncate text-xs text-muted-foreground">{draft.content}</span>}
        {mcp && !draft.enable && <span className="text-xs text-muted-foreground">{t("common.disabled")}</span>}
        {(edit || onCreate) && <span className="text-xs text-primary">{t("common.unsaved")}</span>}
        {open ? "−" : "+"}
      </button>
      {open && (
        <div className="space-y-3 pb-2">
          <SettingsField label={mcp ? labels.name : labels.title}>
            <Input id={`extension-${item.id}`} value={mcp ? draft.name : draft.title}
              onChange={event => change(mcp ? "name" : "title", event.target.value)} />
          </SettingsField>
          {!mcp ? (
            <SettingsField label={labels.content}>
              <Textarea rows={4} value={draft.content} onChange={event => change("content", event.target.value)} />
            </SettingsField>
          ) : (
            <>
              <div className="grid gap-3 md:grid-cols-[minmax(10rem,1fr)_2fr]">
                <SettingsSelectField label={labels.type} value={draft.type} onValueChange={value => change("type", value)}
                  options={[
                    { value: "sse", label: t("extensions.transports.sse") },
                    { value: "streamable_http", label: t("extensions.transports.streamable_http") },
                    ...(!["sse", "streamable_http"].includes(draft.type) ? [{ value: draft.type, label: draft.type }] : []),
                  ]} />
                <SettingsField label={labels.url}>
                  <Input value={draft.url} onChange={event => change("url", event.target.value)} />
                </SettingsField>
              </div>
              <SettingsSwitchRow label={labels.enable} checked={draft.enable} onCheckedChange={value => change("enable", value)} />
              <div className="flex items-center justify-between">
                <p className="text-sm font-medium">{labels.headers}</p>
                <Button variant="outline" size="sm" onClick={() => change("headers", [...headers, { rowId: createId(), first: "", second: "" }])}>
                  {t("extensions.fields.add_header")}
                </Button>
              </div>
              {headers.map((header, index) => {
                const update = (next: Header) => change("headers", headers.map((row, i) => i === index ? next : row));
                const original = header.originalIndex === undefined ? undefined : remote.headers[header.originalIndex];
                const masked = header.second === null && header.valueConfigured;
                const renamed = header.originalName !== undefined && header.originalName !== header.first;
                const subject = `${header.first || labels.headers} · ${index + 1}`;
                return (
                  <div key={header.rowId} className="grid gap-1">
                    <div className="grid gap-2 sm:grid-cols-[1fr_1fr_auto]">
                      <Input aria-label={`${t("extensions.fields.header_name")} ${index + 1}`}
                        placeholder={t("extensions.fields.header_name")} value={header.first}
                        onChange={event => update({ ...header, first: event.target.value })} />
                      <Input aria-label={`${t("extensions.fields.header_value")} ${subject}`}
                        placeholder={masked ? t("extensions.preserve") : t("extensions.fields.header_value")}
                        value={header.second ?? ""} onChange={event => update({ ...header, second: event.target.value, valueConfigured: false })} />
                      <Button size="icon-sm" variant="ghost" aria-label={`${t("common.delete")} ${subject}`}
                        onClick={() => change("headers", headers.filter((_, i) => i !== index))}>
                        <Trash2 className="size-4 text-destructive" />
                      </Button>
                    </div>
                    <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                      {header.second === null && (!masked || original?.first !== header.originalName) && <span role="alert" className="text-destructive">{t("extensions.header_changed")}</span>}
                      {masked && renamed && <span>{t("extensions.renamed", { name: header.originalName })}</span>}
                      {header.second === "" && <span>{t(original?.second === null ? "extensions.cleared" : "extensions.no_value")}</span>}
                      {header.second === null && <button type="button" className="text-destructive" onClick={() => update({ ...header, second: "", valueConfigured: false })}>{t("extensions.clear")}</button>}
                      {original && (renamed || header.second !== original.second) && <button type="button" className="underline" onClick={() => update({ ...original, rowId: header.rowId })}>{t("common.undo")}</button>}
                    </div>
                  </div>
                );
              })}
              <p className="text-xs text-muted-foreground">{t("extensions.fields.tools_readonly")}</p>
            </>
          )}
          {conflicts.map(field => (
            <div role="alert" key={field} className="flex flex-wrap items-center gap-2 text-sm">
              <span>{t("extensions.conflict", { field: labels[field] })}</span>
              <span className="break-all">{field === "headers" ? remote.headers.map(row => row.first).join(" · ") : String(remote[field])}</span>
              <Button size="sm" variant="outline" onClick={() => change(field, remote[field])}>{t("extensions.remote")}</Button>
              <Button size="sm" variant="outline" onClick={() => {
                if (field === "headers") {
                  change("headers", headers.map(row => {
                    if (row.originalIndex === undefined || remote.headers[row.originalIndex]?.first === row.originalName) return row;
                    const matches = remote.headers.filter(item => item.first === row.originalName);
                    if (matches.length !== 1) return row;
                    return { ...row, originalIndex: matches[0].originalIndex };
                  }), true);
                } else if (field === "url" && !edit?.changes.url) change("url", edit!.base.url!, true);
                else change(field, draft[field], true);
              }}>{t("extensions.local")}</Button>
            </div>
          ))}
          {error && <p role="alert" className="text-sm text-destructive">{error}</p>}
          {replacingUrl && <p role="status" className="text-sm">{t("extensions.new_url", { url: draft.url })}</p>}
          <div className="flex flex-wrap items-center gap-2">
            <Button size="sm" disabled={saving || conflicts.length > 0 || unresolved} onClick={save}>
              {t(saving ? "common.saving" : replacingUrl ? "extensions.keep_headers" : onCreate ? "common.create" : "common.save")}
            </Button>
            {(onCreate || edit) && <Button size="sm" variant="ghost" disabled={saving}
              onClick={() => { setEdit(undefined); setError(null); onCreate?.(null); }}>{t("common.cancel")}</Button>}
            {onDelete && <Button size="sm" variant="ghost" aria-label={`${t("common.delete")} ${name}`} onClick={onDelete}>
              <Trash2 className="size-4 text-destructive" />
            </Button>}
          </div>
        </div>
      )}
    </div>
  );
}
