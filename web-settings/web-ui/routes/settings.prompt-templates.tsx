import { useSettingsRead } from "@overlay/hooks/use-settings-read";
import { useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import { SettingsReadStatus } from "@overlay/components/settings/settings-ui";
import * as React from "react";

import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { Textarea } from "~/components/ui/textarea";
import { copyTextToClipboard } from "~/lib/clipboard";
import { getAssistantDisplayName } from "~/lib/display";
import { extractErrorMessage } from "~/lib/error";
import { SettingsPageHeader } from "@overlay/components/settings/settings-ui";
import {
  deletePromptTemplate,
  fetchPromptTemplateExport,
  fetchPromptTemplates,
  importMode,
  importPromptTemplate,
  isCustom,
  promptTemplateFileName,
  selectPromptTemplate,
  setAssistantPromptTemplate,
} from "@overlay/lib/prompt-templates";
import type {
  PromptTemplateImportMode,
  PromptTemplateImportResult,
  PromptTemplateSummary,
} from "@overlay/types/settings";

const REJECTION_KEYS: Record<string, string> = {
  NOT_JSON: "prompt_templates.error_not_template",
  WRONG_FORMAT: "prompt_templates.error_not_template",
  NEWER_VERSION: "prompt_templates.error_newer",
  TOO_LARGE: "prompt_templates.error_too_large",
};

function download(name: string, text: string) {
  const url = URL.createObjectURL(new Blob([text], { type: "application/json" }));
  const link = document.createElement("a");
  link.href = url;
  link.download = name;
  link.click();
  URL.revokeObjectURL(url);
}

export default function SettingsPromptTemplatesPage() {
  const { t } = useTranslation("settings");
  const { config: state, setConfig: setState, error, retry } = useSettingsRead("prompt-templates", fetchPromptTemplates);
  const [text, setText] = useSettingsDraft("template-import", "");
  const inputVersion = React.useRef(0);
  const previewRequestId = React.useRef(0);
  const previewingInput = React.useRef<number | null>(null);
  const committingRef = React.useRef(false);
  React.useLayoutEffect(() => () => {
    inputVersion.current++;
    previewRequestId.current++;
    previewingInput.current = null;
  }, []);
  const [preview, setPreview] = React.useState<(PromptTemplateImportResult & { text: string }) | null>(null);
  const [previewing, setPreviewing] = React.useState(false);
  const [committing, setCommitting] = React.useState(false);
  const fileInput = React.useRef<HTMLInputElement>(null);

  const reload = () => void retry();

  const fail = React.useCallback(
    (error: unknown) => toast.error(extractErrorMessage(error, t("common.save_failed"))),
    [t],
  );

  const displayName = (template: PromptTemplateSummary) => template.name;

  const choose = (id: string) => {
    void selectPromptTemplate(id).then(setState).catch(fail);
  };

  const exportTemplate = (template: PromptTemplateSummary, full: boolean) => {
    void fetchPromptTemplateExport(template.id, full)
      .then((json) => download(promptTemplateFileName(template.id, full), json))
      .catch(fail);
  };

  const remove = (template: PromptTemplateSummary) => {
    if (!window.confirm(t("prompt_templates.delete_confirm", { name: template.name }))) return;
    void deletePromptTemplate(template.id).then(setState).catch(fail);
  };

  const runPreview = () => {
    if (committingRef.current || text.trim() === "") return;
    const version = inputVersion.current;
    if (previewingInput.current === version) return;
    const requestId = ++previewRequestId.current;
    previewingInput.current = version;
    setPreviewing(true);
    const previewed = text;
    importPromptTemplate(previewed, { dryRun: true, mode: "add" })
      .then((result) => {
        if (requestId !== previewRequestId.current || version !== inputVersion.current) return;
        if (result.ok) {
          setPreview({ ...result, text: previewed });
        } else {
          setPreview(null);
          toast.error(t(REJECTION_KEYS[result.rejection ?? ""] ?? "prompt_templates.error_invalid"));
        }
      })
      .catch((reason) => {
        if (requestId !== previewRequestId.current || version !== inputVersion.current) return;
        fail(reason);
      })
      .finally(() => {
        if (requestId === previewRequestId.current) {
          previewingInput.current = null;
          setPreviewing(false);
        }
      });
  };

  const commit = (mode: PromptTemplateImportMode) => {
    if (committingRef.current || !preview || preview.text !== text) return;
    committingRef.current = true;
    previewRequestId.current++;
    previewingInput.current = null;
    setPreviewing(false);
    setCommitting(true);
    const submitted = preview;
    // 提交的是预览过的那份文本和当时看到的状态，期间改过输入框或别处改过设置都不会被悄悄带进去
    importPromptTemplate(submitted.text, { dryRun: false, mode, state: submitted.state })
      .then(() => {
        toast.success(t("prompt_templates.import_done"));
        setPreview(null);
        setText(current => current === submitted.text ? "" : current);
        reload();
      })
      .catch((error) => {
        // 预览之后状态变了（别处导入过同 id 的模板，或被覆盖的已经删除）：让用户重新预览
        toast.error(extractErrorMessage(error, t("prompt_templates.import_conflict")));
        setPreview(null);
        reload();
      })
      .finally(() => {
        committingRef.current = false;
        setCommitting(false);
      });
  };

  const pickFile = async (file: File | undefined) => {
    if (!file) return;
    const version = ++inputVersion.current;
    previewRequestId.current++;
    previewingInput.current = null;
    setPreviewing(false);
    setPreview(null);
    try {
      const contents = await file.text();
      if (version === inputVersion.current) setText(contents);
    } catch (reason) {
      if (version === inputVersion.current) toast.error(extractErrorMessage(reason, t("common.load_failed")));
    }
  };

  if (!state) {
    return (
      <div className="space-y-6">
        <SettingsPageHeader title={t("prompt_templates.title")} />
        <SettingsReadStatus error={error} retry={retry} />
      </div>
    );
  }

  const mode = preview ? importMode(preview) : null;
  const groups = preview ? [
    { title: "prompt_templates.import_warnings", lines: preview.warnings.map(issue => `${issue.key} · ${issue.kind.toLowerCase()} ${issue.detail}`.trim()) },
    { title: "prompt_templates.import_dropped", lines: preview.dropped.map(issue => `${issue.key} · ${issue.kind.toLowerCase()} ${issue.detail}`.trim()) },
    { title: "prompt_templates.import_suspicious", lines: preview.suspicious ?? [] },
    { title: "prompt_templates.import_affects", lines: preview.affectedAssistants?.map(name => name.trim() || t("common:unnamed_assistant")) ?? [] },
  ].filter(group => group.lines.length) : [];

  return (
    <div className="space-y-6">
      <SettingsPageHeader title={t("prompt_templates.title")} description={t("prompt_templates.description")} />
      <SettingsReadStatus error={error} retry={retry} stale />

      <div className="space-y-2">
        <h3 className="text-sm font-medium">{t("prompt_templates.global")}</h3>
        <div className="divide-y rounded-xl border">
          {state.templates.map((template) => (
            <div key={template.id} className="flex flex-wrap items-center gap-3 p-3">
              <label className="flex min-w-0 flex-1 cursor-pointer items-center gap-3">
                <input
                  type="radio"
                  name="prompt-template"
                  checked={state.selected === template.id}
                  onChange={() => choose(template.id)}
                />
                <span className="min-w-0">
                  <span className="block truncate text-sm">{displayName(template)}</span>
                  <span className="block text-xs text-muted-foreground">
                    {template.builtin
                      ? t("prompt_templates.builtin")
                      : `${t("prompt_templates.custom")} · ${t("prompt_templates.based_on", { base: template.base ?? "" })} · ${t("prompt_templates.edited", { count: template.entries })}`}
                  </span>
                </span>
              </label>
              {template.usedBy > 0 && <Badge variant="secondary">{t("prompt_templates.used_by", { count: template.usedBy })}</Badge>}
              <div className="flex gap-2">
                {isCustom(template) && (
                  <Button size="sm" variant="outline" onClick={() => exportTemplate(template, false)}>
                    {t("prompt_templates.export_diff")}
                  </Button>
                )}
                <Button size="sm" variant="outline" onClick={() => exportTemplate(template, true)}>
                  {t("prompt_templates.export_full")}
                </Button>
                {isCustom(template) && (
                  <Button size="sm" variant="outline" onClick={() => remove(template)}>
                    {t("prompt_templates.delete")}
                  </Button>
                )}
              </div>
            </div>
          ))}
        </div>
      </div>

      <div className="space-y-2">
        <h3 className="text-sm font-medium">{t("prompt_templates.import_title")}</h3>
        <p className="text-xs text-muted-foreground">{t("prompt_templates.import_hint")}</p>
        <Textarea
          aria-label={t("prompt_templates.import_title")}
          value={text}
          onChange={(event) => {
            inputVersion.current++;
            previewRequestId.current++;
            previewingInput.current = null;
            setPreviewing(false);
            setText(event.target.value);
            setPreview(null);
          }}
          rows={8}
          className="font-mono text-xs"
        />
        <div className="flex gap-2">
          <input
            ref={fileInput}
            type="file"
            accept="application/json,.json,text/plain"
            className="hidden"
            onChange={(event) => void pickFile(event.target.files?.[0])}
          />
          <Button variant="outline" size="sm" onClick={() => fileInput.current?.click()}>
            {t("prompt_templates.import_file")}
          </Button>
          <Button size="sm" disabled={committing || previewing || text.trim() === ""} onClick={runPreview}>
            {t("prompt_templates.import_preview")}
          </Button>
        </div>

        {preview && (
          <div className="space-y-2 rounded-xl border p-3 text-sm">
            <p>{t("prompt_templates.import_summary", { name: preview.name ?? "", count: preview.entries, base: preview.base ?? "" })}</p>
            <p className="text-xs">{t("prompt_templates.import_changed_entries", { count: preview.changed ?? 0 })}</p>
            {groups.map(({ title, lines }) => (
              <div key={title} className={title === "prompt_templates.import_suspicious" ? "text-xs text-destructive" : "text-xs"}>
                <p>{t(title, { count: lines.length })}</p>
                <ul className="list-disc pl-5 [overflow-wrap:anywhere]">
                  {lines.slice(0, 6).map((line, index) => <li key={index}>{line}</li>)}
                </ul>
                {lines.length > 6 && (
                  <details>
                    <summary className="cursor-pointer font-medium">{t("prompt_templates.import_more", { count: lines.length - 6 })}</summary>
                    <ul className="list-disc pl-5 [overflow-wrap:anywhere]">
                      {lines.slice(6).map((line, index) => <li key={index}>{line}</li>)}
                    </ul>
                  </details>
                )}
              </div>
            ))}
            {groups.length > 0 && (
              <Button size="sm" variant="outline" onClick={() => void copyTextToClipboard(
                groups.map(({ title, lines }) => [t(title, { count: lines.length }), ...lines].join("\n")).join("\n\n"),
              ).then(() => toast.success(t("common.copied"))).catch(fail)}>{t("prompt_templates.copy_all")}</Button>
            )}
            {preview.exists && <p className="text-xs">{t("prompt_templates.import_exists")}</p>}
            {preview.affected > 0 && !preview.affectedAssistants?.length && <p className="text-xs">{t("prompt_templates.import_affects", { count: preview.affected })}</p>}
            <div className="flex gap-2">
              {mode === "add" && (
                <Button size="sm" disabled={committing} onClick={() => commit("add")}>
                  {t("prompt_templates.import_add")}
                </Button>
              )}
              {preview.exists && (
                <>
                  <Button size="sm" disabled={committing} onClick={() => commit("overwrite")}>
                    {t("prompt_templates.import_overwrite")}
                  </Button>
                  <Button size="sm" variant="outline" disabled={committing} onClick={() => commit("save_new")}>
                    {t("prompt_templates.import_save_new")}
                  </Button>
                </>
              )}
            </div>
          </div>
        )}
      </div>

      <div className="space-y-2">
        <h3 className="text-sm font-medium">{t("prompt_templates.assistants")}</h3>
        <div className="divide-y rounded-xl border">
          {state.assistants.map((assistant) => (
            <div key={assistant.id} className="flex items-center justify-between gap-3 p-3">
              <span className="min-w-0 truncate text-sm">{getAssistantDisplayName(assistant)}</span>
              <select
                className="rounded-md border bg-background px-2 py-1 text-sm"
                aria-label={getAssistantDisplayName(assistant)}
                value={assistant.promptTemplateId ?? ""}
                onChange={(event) => {
                  void setAssistantPromptTemplate(assistant.id, event.target.value === "" ? null : event.target.value)
                    .then(reload)
                    .catch(fail);
                }}
              >
                <option value="">{t("prompt_templates.follow_global")}</option>
                {state.templates.map((template) => (
                  <option key={template.id} value={template.id}>
                    {displayName(template)}
                  </option>
                ))}
              </select>
            </div>
          ))}
        </div>
      </div>
    </div>
  );
}
