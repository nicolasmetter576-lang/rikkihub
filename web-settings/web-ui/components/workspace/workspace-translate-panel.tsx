import type { ModelChoice } from "@overlay/types/settings";
import { isCliModel } from "~/lib/cli-models";
import { ModelPicker } from "~/components/input/model-list";
import { Checkpoints, InputDeliveryNotice, LongProgressView, ProgressLabel } from "@overlay/components/workspace/long-progress";
import { discardTask, newTask, type LongInputDelivery, type LongProgress } from "@overlay/lib/translator";
import * as React from "react";

import { Check, Copy, Languages, Loader2, RotateCw, Square } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { ReadingSurface } from "~/components/reading-surface";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from "~/components/ui/select";
import { Sheet, SheetContent, SheetDescription, SheetHeader, SheetTitle } from "~/components/ui/sheet";
import { copyTextToClipboard } from "~/lib/clipboard";
import { useSettingsStore } from "~/stores/settings";
import { SettingsSegmented } from "@overlay/components/settings/settings-ui";
import {
  COMMON_LANGUAGE_TAGS, TRANSLATOR_MAX_TEXT_BYTES, TranslatorStreamError, translatorTextByteLength,
  buildTranslatorRequest,
  classifyTranslatorError,
  isValidBcp47Tag,
  listTranslatorChatModels,
  readTranslateModeId,
  streamTranslate,
  type TranslatorErrorInput,
} from "@overlay/lib/translator";

export function resolveWorkspaceTranslateError(
  error: TranslatorErrorInput,
  t: (key: string) => string,
): string {
  const classified = classifyTranslatorError(error);
  switch (classified.code) {
    case "incomplete_stream":
      return t("translate.interrupted");
    case "unreadable_stream":
      return t("translator:error.failed");
    case "model_unavailable":
      return t("translator:model.unavailable");
    case "unknown":
      return classified.message || t("translator:error.failed");
  }
}

type Translation =
  | { state: "idle" }
  | { state: "cancelled"; text: string }
  | { state: "streaming"; text: string }
  | { state: "failed"; message: string; text: string }
  | { state: "done"; text: string; keepsMarkup: boolean; inputDelivery?: LongInputDelivery | null };

const enter = "motion-safe:animate-in motion-safe:fade-in motion-safe:slide-in-from-bottom-1 motion-safe:duration-200";

export function WorkspaceTranslatePanel({ original, markdown, blocked, onApply, onClose, sourceVersion }: {
  sourceVersion?: string;
  original: string;
  markdown: boolean;
  blocked?: string;
  onApply: (text: string, signal: AbortSignal) => Promise<string | undefined>;
  onClose: () => void;
}) {
  const { t } = useTranslation("workspace");
  const settings = useSettingsStore(s => s.settings);
  const models = React.useMemo(() => listTranslatorChatModels(settings, provider => provider.type !== "siwc"), [settings]);
  const defaultModel = readTranslateModeId(settings);
  const [choice, setChoice] = React.useState<ModelChoice>({});
  const model = choice.modelId ?? defaultModel;
  const cli = isCliModel(settings, model);
  const [progress, setProgress] = React.useState<LongProgress>();
  const [minimized, setMinimized] = React.useState(false);
  const [connecting, setConnecting] = React.useState(false);
  const task = React.useRef<string | undefined>(undefined);
  const size = React.useMemo(() => translatorTextByteLength(original), [original]);
  const tooLong = !cli && size > TRANSLATOR_MAX_TEXT_BYTES;
  const target = settings?.translateTargetLanguage || "zh-CN";
  const [language, setLanguage] = React.useState(COMMON_LANGUAGE_TAGS.includes(target) ? target : "custom");
  const [custom, setCustom] = React.useState(language === "custom" ? target : "");
  const [mode, setMode] = React.useState<"bilingual" | "only">("bilingual");
  const [open, setOpen] = React.useState(true);
  const [result, setResult] = React.useState<Translation>({ state: "idle" });
  const [applying, setApplying] = React.useState(false);
  const [applyError, setApplyError] = React.useState<string>();
  const active = React.useRef<AbortController | null>(null);
  const partialText = React.useRef("");
  const pending = result.state === "streaming";
  const ready = result.state === "done";
  const validModel = (!choice.modelId && cli) || models.some(option => option.id === model);
  const tag = language === "custom" ? custom.trim() : language;
  const validLanguage = isValidBcp47Tag(tag);

  React.useLayoutEffect(() => () => active.current?.abort(), []);
  React.useEffect(() => {
    if (blocked && pending && !task.current) {
      active.current?.abort();
      active.current = null;
      setResult({ state: "cancelled", text: partialText.current });
    }
  }, [blocked, pending]);

  function close(discard = false) {
    if (!discard && task.current && !applying) {
      setMinimized(true);
      return;
    }
    discardTask(task.current);
    active.current?.abort();
    setOpen(false);
  }

  function translate(resume?: string) {
    const fields = cli ? newTask("selection", resume, sourceVersion) : undefined;
    task.current = fields?.taskId;
    if (!resume) setProgress(undefined);
    setConnecting(false);
    const controller = new AbortController();
    active.current?.abort();
    active.current = controller;
    setApplyError(undefined);
    partialText.current = "";
    setResult({ state: "streaming", text: "" });
    const finish = (next: Translation) => {
      if (controller.signal.aborted || active.current !== controller) return;
      active.current = null;
      setResult(next);
    };
    const fail = (error: TranslatorErrorInput) => finish({
      state: "failed",
      text: partialText.current,
      message: resolveWorkspaceTranslateError(error, t),
    });
    let lastDelivery: LongInputDelivery | null = resume ? progress?.inputDelivery ?? null : null;
    void streamTranslate({
      ...buildTranslatorRequest(original, tag, model, defaultModel, cli && choice.modelId ? choice.cliEffort ?? null : undefined),
      ...fields,
      editorFormat: markdown ? "MARKDOWN" : "PLAIN",
    }, {
      onEvent: event => {
        if (controller.signal.aborted || active.current !== controller) return;
        if (event.type === "text") {
          partialText.current = event.text;
          setResult({ state: "streaming", text: event.text });
        }
        else if (event.type === "error") fail(event);
        else if (!event.text.trim()) finish({ state: "failed", text: partialText.current, message: t("translate.empty") });
        else finish({
          state: "done",
          text: event.text,
          keepsMarkup: !markdown || event.keepsMarkup === true,
          inputDelivery: event.inputDelivery ?? lastDelivery,
        });
      },
      onError: error => fail(error),
      // A dropped stream may contain partial text. Only a done event can enable Apply.
      onClose: () => fail(new TranslatorStreamError("incomplete_stream")),
    }, { signal: controller.signal,
      onConnecting: value => { if (active.current === controller) setConnecting(value); },
      onProgress: value => {
        if (active.current === controller) {
          if (value.inputDelivery) lastDelivery = value.inputDelivery;
          setProgress(value);
        }
      },
    });
  }

  const text = result.state !== "idle" ? result.text.trim().replace(/\r\n?/g, "\n") : "";
  const leading = original.slice(0, original.length - original.trimStart().length);
  const trailing = original.slice(original.trimEnd().length);
  const indent = leading.slice(leading.lastIndexOf("\n") + 1);
  const before = mode === "bilingual"
    ? original.trimEnd() + trailing.split("\n", 1)[0] + "\n\n" + indent
    : leading;
  const preview = before + text + trailing;
  const scroll = React.useRef<HTMLDivElement>(null);
  const translated = React.useRef<HTMLSpanElement>(null);
  const hasText = Boolean(text);
  React.useLayoutEffect(() => {
    if (scroll.current) scroll.current.scrollTop = (translated.current?.offsetTop ?? 0) - 36;
  }, [hasText, mode]);

  const copy = async () => {
    try {
      await copyTextToClipboard(preview);
      toast.success(t("translator:result.copied"));
    } catch {
      toast.error(t("files.copy_failed"));
    }
  };

  const apply = async () => {
    if (active.current) return;
    const controller = new AbortController();
    active.current = controller;
    setApplyError(undefined);
    setApplying(true);
    try {
      const error = await onApply(preview, controller.signal);
      if (controller.signal.aborted) return;
      if (error) setApplyError(error);
      else close(true);
    } catch {
      if (!controller.signal.aborted) setApplyError(t("translate.check_lock"));
    } finally {
      if (active.current === controller) {
        active.current = null;
        setApplying(false);
      }
    }
  };

  const canRun = !blocked && validModel && validLanguage && !tooLong;
  if (minimized) return <button type="button" className="w-full border-t py-2 text-sm text-primary" onClick={() => setMinimized(false)}>
    {progress ? <ProgressLabel progress={progress} /> : t("translator:action.translate")} · {t("cli:expand")}
  </button>;
  return (
    <Sheet open={open} onOpenChange={next => { if (!next) close(); }}>
      <SheetContent side="bottom" data-testid="translate-panel"
        className="max-h-[88dvh] gap-0 rounded-t-xl data-[state=open]:duration-200 data-[state=closed]:duration-150 motion-reduce:animate-none! motion-reduce:[&_*]:transition-none!"
        onCloseAutoFocus={event => { event.preventDefault(); if (!open) onClose(); }}>
        <div className="mx-auto flex min-h-0 w-full max-w-2xl flex-col gap-2.5 overflow-y-auto px-4 pb-3">
          <SheetHeader className="flex-row items-center gap-2 px-0 pt-3 pr-10 pb-0">
            <SheetTitle>{t("translator:action.translate")}</SheetTitle>
            <SheetDescription className="sr-only">{t("translate.hint")}</SheetDescription>
            <div className="flex min-w-0 flex-1 justify-end" aria-live="polite">
              <span key={result.state} className={`flex items-center gap-1 text-xs text-muted-foreground ${enter}`}>
                {pending ? <><Loader2 className="size-3.5 motion-safe:animate-spin" />{t("translator:action.translating")}</>
                  : ready ? t("translate.preview") : hasText ? t("translate.partial") : result.state === "cancelled" ? t("translate.cancelled") : t("translator:input.label")}
              </span>
            </div>
          </SheetHeader>
          <div className="flex flex-wrap gap-2">
            <Select disabled={pending || applying} value={language} onValueChange={next => {
              setLanguage(next);
              setResult({ state: "idle" });
            }}>
              <SelectTrigger size="sm" data-testid="translate-language" aria-label={t("translator:language.label")}>
                <SelectValue />
              </SelectTrigger>
              <SelectContent className="motion-reduce:animate-none!">
                {COMMON_LANGUAGE_TAGS.map(item => (
                  <SelectItem key={item} value={item}>{t(`translator:language.tags.${item.replaceAll("-", "_")}`)}</SelectItem>
                ))}
                <SelectItem value="custom">{t("translator:language.custom")}</SelectItem>
              </SelectContent>
            </Select>
            <ModelPicker testId="translate-model" label={t("translator:model.label")} choice={choice} disabled={pending || applying}
              inherited={{ modelId: defaultModel, cliEffort: settings?.translateCliEffort }}
              follow={t("translator:model.default_option")} className="min-w-28 flex-1 border"
              allow={m => models.some(o => o.id === m.id)}
              onChange={next => { setChoice(next); setResult({ state: "idle" }); }} />
          </div>
          {!models.length && !validModel && <p role="status" className="text-xs text-muted-foreground">
            {settings ? t("translator:error.no_models") : t("translator:model.loading")}
          </p>}
          {language === "custom" && (
            <div className={enter}>
              <Input disabled={pending || applying} value={custom} aria-invalid={!validLanguage} aria-label={t("translator:language.custom")}
                placeholder={t("translator:language.custom_placeholder")} onChange={event => {
                  setCustom(event.target.value);
                  setResult({ state: "idle" });
                }} />
              {!validLanguage && <p className="mt-1 text-xs text-destructive" role="status">{t("translator:language.invalid")}</p>}
            </div>
          )}
          <fieldset disabled={applying} className="self-start motion-safe:[&_button]:transition-colors">
            <SettingsSegmented value={mode} onChange={setMode} options={[
              { value: "bilingual", label: t("translate.bilingual") },
              { value: "only", label: t("translate.only") },
            ]} />
          </fieldset>
          <ReadingSurface scene="edit" className="rw-writing flex min-h-16 flex-col rounded-md bg-muted/50">
            <div ref={scroll} className="relative max-h-[46dvh] min-h-0 overflow-y-auto overscroll-contain p-3">
              <div key={hasText ? mode : "original"} className={`rw-body whitespace-pre-wrap text-sm wrap-anywhere ${enter}`}
                data-testid="translate-preview" aria-busy={pending}>
                {hasText ? <>{before}<span ref={translated}>{text}</span>{trailing}</> : original}
              </div>
            </div>
          </ReadingSurface>
          {tooLong && <p className="text-xs text-muted-foreground">{t("cli:changeCli")}</p>}
          {connecting && pending && <p role="status" className="text-xs">{t("cli:reconnecting")}</p>}
          {!ready && <LongProgressView progress={progress} inline={pending && hasText}
            retry={cli && !pending && canRun ? () => translate(task.current) : undefined} />}
          {ready && <InputDeliveryNotice delivery={result.inputDelivery ?? progress?.inputDelivery} />}
          {cli && !pending && !progress && canRun && <Checkpoints kind="selection" onResume={translate} />}
          {open && blocked && <p role="alert" className={`text-sm text-destructive ${enter}`}>{blocked}</p>}
          {ready && applyError && !blocked && <p role="alert" className={`text-sm text-destructive ${enter}`}>{applyError}</p>}
          {result.state === "failed" && <p role="alert" className={`text-sm wrap-anywhere text-destructive ${enter}`}>{result.message}</p>}
          {ready && !result.keepsMarkup && <p role="alert" className={`text-sm text-destructive ${enter}`}>{t("translate.markup_changed")}</p>}
          <div className="flex flex-wrap items-center justify-end gap-2">
            {task.current && !applying && <Button size="sm" variant="ghost" onClick={() => close(true)}>{t("cli:discard")}</Button>}
            {pending || applying ? (
              <Button size="sm" variant="outline" data-testid="translate-cancel" onClick={() => {
                active.current?.abort();
                active.current = null;
                if (pending) setResult({ state: "cancelled", text: partialText.current });
                setApplying(false);
              }}><Square />{t("translator:action.cancel")}</Button>
            ) : (
              <Button size="sm" variant={ready ? "ghost" : "default"} disabled={!canRun}
                data-testid="translate-run" onClick={() => translate()}>
                {result.state === "idle" ? <><Languages />{t("translator:action.translate")}</> : <><RotateCw />{t("tuiqiao.retry")}</>}
              </Button>
            )}
            {hasText && !ready && (
              <Button size="sm" variant="outline" data-testid="translate-copy" onClick={copy}><Copy />{t("translator:action.copy")}</Button>
            )}
            {ready && (
              <div className={`flex gap-2 ${enter}`}>
                <Button size="sm" variant="outline" data-testid="translate-copy" onClick={copy}><Copy />{t("translator:action.copy")}</Button>
                <Button size="sm" disabled={applying || !!blocked || preview === original} data-testid="translate-apply"
                  onClick={apply}>
                  {applying ? <><Loader2 className="motion-safe:animate-spin" />{t("translate.checking")}</> : <><Check />{t("translate.apply")}</>}
                </Button>
              </div>
            )}
          </div>
        </div>
      </SheetContent>
    </Sheet>
  );
}
