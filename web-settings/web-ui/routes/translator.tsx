import * as React from "react";
import { Link } from "react-router";
import { useInfiniteQuery, useQueryClient, type InfiniteData, type UseInfiniteQueryResult } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import {
  ArrowLeft, Check, Copy, Eraser, History, Languages, Loader2, RefreshCw, Square, Trash2, Undo2,
} from "lucide-react";
import { Streamdown, defaultUrlTransform, type StreamdownProps } from "streamdown";
import remarkGfm from "remark-gfm";

import { ModelPicker } from "~/components/input/model-list";
import { I18nRouteGate } from "~/components/lazy-boundary";
import { SettingsSyncNotice } from "~/components/settings-pending";
import { Alert, AlertDescription, AlertTitle } from "~/components/ui/alert";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "~/components/ui/select";
import { Textarea } from "~/components/ui/textarea";
import { panelSession, usePanelDraft } from "~/hooks/use-panel-draft";
import { isCliModel } from "~/lib/cli-models";
import { copyTextToClipboard } from "~/lib/clipboard";
import { extractErrorMessage } from "~/lib/error";
import api, { ApiError } from "~/services/api";
import { useChatInputStore, useSettingsStore } from "~/stores";
import { SettingsSegmented } from "@overlay/components/settings/settings-ui";
import { Checkpoints, InputDeliveryNotice, LongProgressView } from "@overlay/components/workspace/long-progress";
import { formatEpochMillis } from "@overlay/lib/storage-utils";
import {
  readTranslatorDraft, saveTranslatorDraft, useTranslatorLogin, type TranslationDraft, type TranslationResult,
} from "@overlay/lib/translator-draft";
import {
  COMMON_LANGUAGE_TAGS,
  TRANSLATOR_MAX_TEXT_BYTES,
  buildTranslatorRequest,
  classifyTranslatorError,
  clearTranslatorHistory,
  deleteTranslatorHistoryItem,
  discardTask,
  fetchTranslatorHistory,
  isValidBcp47Tag,
  listTranslatorChatModels,
  mergeTranslatorHistory,
  newTask,
  readTranslateModeId,
  streamTranslate,
  translatorTextByteLength,
  type TranslatorErrorInput,
  type TranslatorHistoryItem,
  type TranslatorHistoryPage,
} from "@overlay/lib/translator";

export function resolveTranslatorPageError(
  error: TranslatorErrorInput,
  t: (key: string) => string,
): { message: string; model?: boolean } {
  const classified = classifyTranslatorError(error);
  switch (classified.code) {
    case "incomplete_stream":
      return { message: t("error.interrupted") };
    case "unreadable_stream":
      return { message: t("error.failed") };
    case "model_unavailable":
      return { message: t("model.unavailable"), model: true };
    case "unknown":
      return { message: classified.message || t("error.failed") };
  }
}

const CUSTOM_LANGUAGE_VALUE = "__custom__";

const REMARK_PLUGINS: StreamdownProps["remarkPlugins"] = [remarkGfm];
// 安全渲染：不挂 rehype-raw —— 模型输出的原始 HTML 节点会被丢弃不执行；
// urlTransform 走默认协议白名单（javascript: 等会被剥掉）。
const SAFE_URL_TRANSFORM = defaultUrlTransform;
const SAFE_COMPONENTS: StreamdownProps["components"] = {
  a: ({ href, children }) => (
    <a href={href} target="_blank" rel="noopener noreferrer">
      {children}
    </a>
  ),
};

const UNDO_DELETE_MS = 7000;

let historySyncSeq = 0;

export type HistoryQueryPage = TranslatorHistoryPage & { syncSeq: number };

export type HistoryRemoval =
  | { state: "waiting"; timer: number }
  | { state: "deleting" }
  | { state: "error"; message: string; after: number };

export function pruneConfirmedHistoryRemovals(
  current: Map<string, HistoryRemoval> | undefined,
  pages: readonly HistoryQueryPage[] | undefined,
  hasNextPage: boolean,
): Map<string, HistoryRemoval> | undefined {
  if (!current?.size || !pages?.length) return current;
  const presentSeq = new Map<string, number>();
  let fullSnapshotSeq = Infinity;
  for (const page of pages) {
    if (page.syncSeq < fullSnapshotSeq) fullSnapshotSeq = page.syncSeq;
    for (const item of page.items) {
      const prev = presentSeq.get(item.id) ?? -1;
      if (page.syncSeq > prev) presentSeq.set(item.id, page.syncSeq);
    }
  }
  let changed = false;
  const next = new Map(current);
  for (const [id, removal] of current) {
    if (removal.state !== "error") continue;
    const confirmedAt = presentSeq.get(id);
    const confirmedPresent = confirmedAt !== undefined && confirmedAt > removal.after;
    const confirmedDeleted = confirmedAt === undefined && !hasNextPage && fullSnapshotSeq > removal.after;
    if (confirmedPresent || confirmedDeleted) {
      next.delete(id);
      changed = true;
    }
  }
  if (!changed) return current;
  return next.size ? next : undefined;
}

export function cancelPendingHistoryRemovals(
  current: Map<string, HistoryRemoval> | undefined,
  clearTimer: (timer: number) => void = id => window.clearTimeout(id),
): Map<string, HistoryRemoval> | undefined {
  if (!current?.size) return current;
  let changed = false;
  const next = new Map(current);
  for (const [id, removal] of current) {
    if (removal.state !== "waiting") continue;
    clearTimer(removal.timer);
    next.delete(id);
    changed = true;
  }
  if (!changed) return current;
  return next.size ? next : undefined;
}

const EMPTY_DRAFT: TranslationDraft = {
  sourceText: "", languageChoice: "en", customLanguage: "", modelChoice: {},
};

const TRANSLATOR_I18N_NAMESPACES = ["translator", "settings"] as const;

export default function TranslatorPage() {
  const login = useTranslatorLogin();
  if (login === null) return null;
  return (
    <I18nRouteGate namespaces={TRANSLATOR_I18N_NAMESPACES}>
      <TranslatorSession key={login} login={login} />
    </I18nRouteGate>
  );
}

function TranslatorSession({ login }: { login: string }) {
  const chatPath = useChatInputStore(state => state.chatPath);
  const { t, i18n } = useTranslation("translator");
  const client = useQueryClient();
  const settings = useSettingsStore(state => state.settings);
  const settingsStatus = useSettingsStore(state => state.settingsStatus);
  const defaultModelId = readTranslateModeId(settings);
  const modelOptions = React.useMemo(() => listTranslatorChatModels(settings,
    provider => provider.type !== "siwc" || !!settings?.canUseSiwc), [settings]);
  const [draft = EMPTY_DRAFT, setDraft] = usePanelDraft<TranslationDraft>(`translator:draft:${login}`);
  const { sourceText, languageChoice, customLanguage, modelChoice, result, progress, undo } = draft;
  const [streaming, setStreaming] = React.useState(false);
  const [connecting, setConnecting] = React.useState(false);
  const [error, setError] = React.useState<{ message: string; model?: boolean }>();
  const [renderMarkdown, setRenderMarkdown] = React.useState(false);
  const [copied, setCopied] = React.useState<TranslationResult>();
  const active = React.useRef<{ controller: AbortController; taskId?: string } | null>(null);
  const input = React.useRef<HTMLTextAreaElement>(null);
  const latest = React.useRef(draft);
  const restorePending = React.useRef(draft === EMPTY_DRAFT);
  const historyKey = ["translator", "history", login] as const;
  const history = useInfiniteQuery({
    queryKey: historyKey,
    initialPageParam: 0,
    queryFn: async ({ pageParam, signal }): Promise<HistoryQueryPage> => {
      const syncSeq = ++historySyncSeq;
      const page = await fetchTranslatorHistory(pageParam, undefined, signal);
      return { ...page, syncSeq };
    },
    getNextPageParam: (last, _pages, offset) => {
      const next = offset + last.items.length;
      return last.items.length && next < last.total ? next : undefined;
    },
    retry: false,
    gcTime: 0,
  });

  const targetLanguage = languageChoice === CUSTOM_LANGUAGE_VALUE ? customLanguage.trim() : languageChoice;
  const languageValid = isValidBcp47Tag(targetLanguage);
  const textBytes = React.useMemo(() => translatorTextByteLength(sourceText), [sourceText]);
  const selectedModelId = modelChoice.modelId ?? defaultModelId;
  const cli = isCliModel(settings, selectedModelId);
  const cliEffort = cli ? (modelChoice.modelId ? modelChoice.cliEffort : settings?.translateCliEffort) ?? null : undefined;
  const tooLong = !cli && textBytes > TRANSLATOR_MAX_TEXT_BYTES;
  const canSubmit = !streaming && sourceText.trim().length > 0 && !tooLong && languageValid;
  const available = (!modelChoice.modelId && cli) || modelOptions.some(model => model.id === selectedModelId);
  const modelNotice = !settings || available ? undefined
    : !modelOptions.length ? "error.no_models"
    : selectedModelId ? "model.unavailable" : "model.no_default";
  const previous = result && (result.previous || result.sourceText !== sourceText ||
    result.targetLanguage.toLowerCase() !== targetLanguage.toLowerCase() ||
    result.modelId !== selectedModelId ||
    (result.cliEffort !== undefined && result.cliEffort !== cliEffort));

  const displayNames = React.useMemo(() => new Intl.DisplayNames(i18n.language, { type: "language" }), [i18n.language]);
  function languageName(tag: string) {
    const common = COMMON_LANGUAGE_TAGS.find(value => value.toLowerCase() === tag.toLowerCase());
    if (common) return t(`language.tags.${common.replaceAll("-", "_")}`);
    try {
      return displayNames.of(tag) ?? tag;
    } catch {
      return tag;
    }
  }

  function modelName(id?: string) {
    if (!id) return t("model.default_option");
    const provider = settings?.providers.find(provider => provider.models.some(model => model.id === id));
    const model = provider?.models.find(model => model.id === id);
    return model ? `${provider?.name} / ${model.displayName || model.modelId || id}` : t("model.original_unknown");
  }

  function update(fields: Partial<TranslationDraft>) {
    setDraft((current = EMPTY_DRAFT) => ({ ...current, ...fields }));
  }

  React.useLayoutEffect(() => { latest.current = draft; }, [draft]);
  // Keep both drafts if editing starts before the first protected response, even
  // if the user leaves again. Only reveal the stored text after that response.
  const canRestore = !!settings || history.isSuccess;
  const hasDraft = draft !== EMPTY_DRAFT;
  React.useLayoutEffect(() => {
    if (!restorePending.current || (!canRestore && !hasDraft)) return;
    restorePending.current = false;
    const saved = readTranslatorDraft(login);
    if (!saved) return;
    setDraft(current => current
      ? { ...current, undo: current.undo ?? { action: "recover", draft: saved } }
      : saved);
  }, [canRestore, hasDraft, login, setDraft]);

  React.useLayoutEffect(() => {
    const session = panelSession();
    // Save on departure, not on every keystroke or streaming update.
    function leave() {
      if (active.current) {
        active.current.controller.abort();
        active.current = null;
        setStreaming(false);
        setConnecting(false);
        latest.current = { ...latest.current, interrupted: "left" };
        setDraft(latest.current);
      }
      if (session === panelSession() && latest.current !== EMPTY_DRAFT) saveTranslatorDraft(login, latest.current);
    }
    window.addEventListener("pagehide", leave);
    return () => {
      window.removeEventListener("pagehide", leave);
      leave();
    };
  }, [login, setDraft]);

  React.useEffect(() => {
    if (!copied) return;
    const timer = window.setTimeout(() => setCopied(undefined), 2000);
    return () => window.clearTimeout(timer);
  }, [copied]);

  function runTranslation(resume?: string) {
    if (!canSubmit || active.current) return;
    const controller = new AbortController();
    const submitted = { sourceText, targetLanguage, modelId: selectedModelId, cliEffort };
    const request = {
      ...buildTranslatorRequest(sourceText, targetLanguage, selectedModelId, defaultModelId,
        cli && modelChoice.modelId ? cliEffort : undefined),
      ...(cli && newTask("translate", resume)),
    };
    const run = { controller, taskId: request.taskId };
    active.current = run;
    setStreaming(true);
    setConnecting(false);
    setError(undefined);
    setCopied(undefined);
    update({
      result: result && { ...result, previous: true },
      taskId: request.taskId,
      progress: resume ? progress : undefined,
      interrupted: undefined,
    });

    function fail(err: TranslatorErrorInput) {
      setError(resolveTranslatorPageError(err, t));
    }

    let lastDelivery = resume ? progress?.inputDelivery ?? null : null;

    // The result is always the last visible snapshot. Only a done event makes it complete.
    void streamTranslate(request, {
      onEvent: event => {
        if (active.current !== run) return;
        if (event.type === "text") {
          if (event.text) update({ result: { ...submitted, text: event.text, partial: true, inputDelivery: lastDelivery } });
        } else if (event.type === "done") {
          const inputDelivery = event.inputDelivery ?? lastDelivery;
          update({
            result: { ...submitted, text: event.text, partial: false, inputDelivery },
            progress: undefined,
            taskId: undefined,
          });
          discardTask(request.taskId);
          discardTask(resume);
          void client.invalidateQueries({ queryKey: historyKey });
        } else {
          fail(event);
        }
      },
      onError: err => {
        if (active.current === run) fail(err);
      },
      onClose: () => {
        if (active.current !== run) return;
        active.current = null;
        setStreaming(false);
        setConnecting(false);
      },
    }, {
      signal: controller.signal,
      onProgress: next => {
        if (active.current === run) {
          if (next.inputDelivery) lastDelivery = next.inputDelivery;
          update({ progress: next });
        }
      },
      onConnecting: retrying => {
        if (active.current === run) setConnecting(retrying);
      },
    });
  }

  function stopTranslation() {
    const run = active.current;
    active.current = null;
    run?.controller.abort();
    if (run?.taskId) {
      void api.delete(`translator/translate/${encodeURIComponent(run.taskId)}`, { keepalive: true })
        .catch(() => {
          if (active.current || latest.current.taskId !== run.taskId || latest.current.interrupted !== "cancelled") return;
          update({ interrupted: undefined });
          setError({ message: t("error.interrupted") });
        });
    }
    setStreaming(false);
    setConnecting(false);
  }

  function replaceDraft(item?: TranslatorHistoryItem) {
    stopTranslation();
    setError(undefined);
    setCopied(undefined);
    const next: TranslationDraft = {
      ...draft,
      sourceText: item?.sourceText ?? "",
      result: item && {
        sourceText: item.sourceText, targetLanguage: item.targetLanguage,
        modelId: item.modelId, text: item.translatedText, partial: false,
      },
      progress: undefined,
      taskId: undefined,
      interrupted: undefined,
      undo: { action: item ? "restore" : "clear", draft: streaming ? { ...draft, interrupted: "cancelled" } : draft },
    };
    if (item) {
      const common = COMMON_LANGUAGE_TAGS.includes(item.targetLanguage);
      next.languageChoice = common ? item.targetLanguage : CUSTOM_LANGUAGE_VALUE;
      if (!common) next.customLanguage = item.targetLanguage;
    }
    setDraft(next);
    input.current?.focus({ preventScroll: true });
    input.current?.scrollIntoView({ block: "start" });
  }

  async function copyResult() {
    if (!result?.text) return;
    try {
      await copyTextToClipboard(result.text);
      setCopied(result);
    } catch (err) {
      toast.error(extractErrorMessage(err, t("error.copy_failed")));
    }
  }

  return (
    <div className="rk-management flex min-h-svh flex-col">
      <header className="rk-tool-bar">
        <div className="mx-auto flex min-h-12 w-full max-w-[1440px] flex-wrap items-center gap-x-3 px-3 py-1 sm:px-4">
          <Button variant="ghost" size="sm" asChild>
            <Link to={chatPath}>
              <ArrowLeft className="size-4" />
              {t("nav.back_to_chat")}
            </Link>
          </Button>
          <h1 className="mr-auto text-sm font-semibold">{t("nav.title")}</h1>
          <Button variant="ghost" size="sm" onClick={() => replaceDraft()}>
            <Eraser />{t("action.clear")}
          </Button>
        </div>
      </header>

      <main className="mx-auto w-full max-w-[1440px] flex-1 px-3 pb-4 sm:px-4">
        <div className="sticky top-0 z-20 flex items-center gap-2 bg-background py-2">
          <Select value={languageChoice} onValueChange={value => update({ languageChoice: value })}>
            <SelectTrigger size="sm" className="min-w-0 max-w-[38%] shrink-0 px-2" aria-label={t("language.label")}>
              <SelectValue />
            </SelectTrigger>
            <SelectContent>
              {COMMON_LANGUAGE_TAGS.map(tag => (
                <SelectItem key={tag} value={tag}>{languageName(tag)}</SelectItem>
              ))}
              <SelectItem value={CUSTOM_LANGUAGE_VALUE}>{t("language.custom")}</SelectItem>
            </SelectContent>
          </Select>
          <ModelPicker choice={modelChoice} onChange={next => update({ modelChoice: next })}
            label={t("model.label")} className="min-w-0 flex-1 border"
            follow={t("model.default_option")} inherited={{ modelId: defaultModelId, cliEffort: settings?.translateCliEffort }}
            allow={model => modelOptions.some(option => option.id === model.id)} />
          <span className="hidden text-xs text-muted-foreground lg:inline">{t("model.hint")}</span>
          {streaming ? (
            <Button size="sm" variant="destructive" onClick={() => {
              stopTranslation();
              update({ interrupted: "cancelled" });
            }}>
              <Square />{t("action.cancel")}
            </Button>
          ) : (
            <Button size="sm" onClick={() => runTranslation()} disabled={!canSubmit}>
              <Languages />{t(result?.partial && !previous ? "action.retry" : "action.translate")}
            </Button>
          )}
        </div>
        <p className="pb-1 text-xs text-muted-foreground lg:hidden">{t("model.hint")}</p>
        {languageChoice === CUSTOM_LANGUAGE_VALUE && (
          <div className="mb-1 flex flex-wrap items-center gap-2">
            <Input className="w-full sm:w-64" value={customLanguage}
              onChange={event => update({ customLanguage: event.target.value })}
              placeholder={t("language.custom_placeholder")}
              aria-label={t("language.custom")} aria-invalid={!languageValid} />
            {!languageValid && <span className="text-xs text-destructive" role="status">{t("language.invalid")}</span>}
          </div>
        )}
        {!settings && settingsStatus === "loading" && (
          <p className="text-sm text-muted-foreground" role="status">{t("model.loading")}</p>
        )}
        <SettingsSyncNotice />
        {modelNotice && (
          <div className="flex flex-wrap items-center gap-x-2 text-sm" role="status">
            <span>{t(modelNotice)}</span>
            <Link className="py-1 text-primary underline" to="/settings/providers">{t("model.providers")}</Link>
          </div>
        )}
        {cli && canSubmit && !progress && <Checkpoints kind="translate" onResume={id => runTranslation(id)} />}

        <div className="grid grid-cols-1 items-start gap-x-4 gap-y-1.5 md:grid-cols-2">
          <div className="flex min-h-9 flex-wrap items-center justify-between gap-2 md:col-start-1 md:row-start-1 md:self-end">
            <label className="text-sm font-medium" htmlFor="translator-source">{t("input.label")}</label>
            {undo && (undo.action !== "recover" || canRestore) && (
              <Button variant="ghost" size="sm" className="mr-auto text-primary" onClick={() => {
                stopTranslation();
                setDraft(undo.action === "recover"
                  ? { ...undo.draft, undo: { action: "restore", draft: { ...draft, undo: undefined } } }
                  : undo.draft);
                setError(undefined);
                setCopied(undefined);
                input.current?.focus();
              }}>
                <Undo2 />
                {t(undo.action === "recover" ? "action.recover" : undo.action === "clear" ? "action.undo_clear" : "action.undo_restore")}
              </Button>
            )}
            <span className={`text-xs tabular-nums ${tooLong ? "text-destructive" : "text-muted-foreground"}`}>
              {cli ? t("cli:bytes", { count: textBytes }) : t("input.bytes", { count: textBytes, max: TRANSLATOR_MAX_TEXT_BYTES })}
            </span>
          </div>
          <Textarea ref={input} id="translator-source" value={sourceText}
            onChange={event => update({ sourceText: event.target.value })}
            placeholder={t("input.placeholder")}
            className="field-sizing-fixed h-[30dvh] max-h-[65dvh] min-h-24 scroll-mt-32 resize-y overflow-y-auto px-3 py-2 font-normal leading-6 md:col-start-1 md:row-start-2 md:h-[46dvh] md:min-h-48"
            aria-label={t("input.label")} />

          <header className="sticky top-12 z-10 flex min-h-9 flex-wrap items-center justify-between gap-1 bg-background md:col-start-2 md:row-start-1 md:self-end">
            <div id="translation-status" className="flex flex-wrap items-center gap-1.5 text-sm font-medium" role="status">
              <span>{t(previous ? "result.previous" : result?.partial ? "result.partial" : "result.label")}</span>
              {previous && result?.partial && <span className="text-xs text-muted-foreground">{t("result.partial")}</span>}
              {streaming && (
                <span className="inline-flex items-center gap-1 text-xs text-muted-foreground">
                  <Loader2 className="size-3.5 motion-safe:animate-spin" />
                  {t("action.translating")}
                </span>
              )}
            </div>
            <div className="flex max-w-full flex-wrap items-center gap-1">
              <SettingsSegmented
                value={renderMarkdown ? "markdown" : "plain"}
                onChange={value => setRenderMarkdown(value === "markdown")}
                options={[
                  { value: "plain", label: t("result.render_plain") },
                  { value: "markdown", label: t("result.render_markdown") },
                ]}
              />
              <Button variant="outline" size="sm" onClick={() => void copyResult()}
                aria-describedby="translation-status" disabled={!result?.text}>
                {copied && copied === result ? <Check /> : <Copy />}
                {t(copied && copied === result ? "result.copied" : "action.copy")}
              </Button>
            </div>
          </header>
          <div className="min-w-0 space-y-2 md:col-start-2 md:row-start-2">
            <div
              className="max-h-[65dvh] min-h-24 overflow-auto rounded-md border bg-card px-3 py-2 leading-6 md:min-h-48"
              aria-live="polite"
              aria-busy={streaming}
            >
              {result?.text ? (
                renderMarkdown ? (
                  <Streamdown className="markdown" remarkPlugins={REMARK_PLUGINS} urlTransform={SAFE_URL_TRANSFORM}
                    components={SAFE_COMPONENTS} isAnimating={streaming && !result.previous}>
                    {result.text}
                  </Streamdown>
                ) : (
                  <pre className="font-sans text-base leading-6 whitespace-pre-wrap wrap-anywhere md:text-sm">{result.text}</pre>
                )
              ) : (
                <p className="text-sm text-muted-foreground">{t("result.empty")}</p>
              )}
            </div>
            {result && (
              <details className="text-xs text-muted-foreground wrap-anywhere">
                <summary className="cursor-pointer py-1">
                  {languageName(result.targetLanguage)} · {modelName(result.modelId)}
                </summary>
                <p>{t("language.label")} · {result.targetLanguage}</p>
                {result.modelId && <p>{t("model.label")} · {result.modelId} {result.cliEffort}</p>}
                <p className="mt-1">{t("result.submitted_source")}</p>
                <p className="max-h-48 overflow-y-auto text-sm whitespace-pre-wrap">{result.sourceText}</p>
              </details>
            )}
            {connecting && <p role="status" className="text-xs text-muted-foreground">{t("cli:reconnecting")}</p>}
            <LongProgressView progress={progress} inline={!!result?.partial && !result.previous} active={streaming}
              retry={cli && canSubmit && draft.taskId ? () => runTranslation(draft.taskId) : undefined} />
            {!progress && result?.inputDelivery && <InputDeliveryNotice delivery={result.inputDelivery} />}
            {draft.interrupted && (
              <p role="status" className="text-sm text-muted-foreground">
                {t(draft.interrupted === "left" ? "result.left" : "result.cancelled")}
              </p>
            )}
            {error && (
              <Alert variant="destructive">
                <AlertTitle>{t("error.title")}</AlertTitle>
                <AlertDescription className="wrap-anywhere">
                  {error.message}
                  {error.model && !modelNotice && (
                    <Link className="py-1 underline" to="/settings/providers">{t("model.providers")}</Link>
                  )}
                </AlertDescription>
              </Alert>
            )}
          </div>
        </div>

        <TranslationHistory history={history} historyKey={historyKey}
          onRestore={replaceDraft} languageName={languageName} modelName={modelName} />
      </main>
    </div>
  );
}

function TranslationHistory({ history, historyKey, onRestore, languageName, modelName }: {
  history: UseInfiniteQueryResult<InfiniteData<HistoryQueryPage>>;
  historyKey: readonly ["translator", "history", string];
  onRestore: (item: TranslatorHistoryItem) => void;
  languageName: (tag: string) => string;
  modelName: (id: string) => string;
}) {
  const { t, i18n } = useTranslation("translator");
  const client = useQueryClient();
  const [clearing, setClearing] = React.useState(false);
  const login = historyKey[2];
  const [removals, setRemovals] = usePanelDraft<Map<string, HistoryRemoval>>(`translator:removals:${login}`);
  const removalsRef = React.useRef(removals);
  removalsRef.current = removals;
  const items = React.useMemo(() => history.data?.pages.reduce<TranslatorHistoryItem[]>(
    (current, page) => mergeTranslatorHistory(current, page.items), [],
  ) ?? [], [history.data]);
  const total = history.data?.pages.at(-1)?.total ?? 0;

  React.useEffect(() => {
    const pages = history.data?.pages;
    if (!removals?.size || !pages?.length) return;
    const hasNextPage = Boolean(history.hasNextPage);
    if (pruneConfirmedHistoryRemovals(removals, pages, hasNextPage) === removals) return;
    setRemovals(current => {
      const next = pruneConfirmedHistoryRemovals(current, pages, hasNextPage);
      removalsRef.current = next;
      return next;
    });
  }, [history.data, history.hasNextPage, removals, setRemovals]);

  React.useEffect(() => {
    function cancelWaiting() {
      const current = removalsRef.current;
      if (!current?.size) return;
      let hasWaiting = false;
      for (const removal of current.values()) {
        if (removal.state === "waiting") {
          hasWaiting = true;
          break;
        }
      }
      if (!hasWaiting) return;
      setRemovals(latest => {
        const next = cancelPendingHistoryRemovals(latest);
        removalsRef.current = next;
        return next;
      });
    }
    window.addEventListener("pagehide", cancelWaiting);
    return () => {
      window.removeEventListener("pagehide", cancelWaiting);
      cancelWaiting();
    };
  }, [setRemovals]);

  function mark(id: string, removal?: HistoryRemoval) {
    const snapshot = new Map(removalsRef.current);
    if (removal) snapshot.set(id, removal);
    else snapshot.delete(id);
    removalsRef.current = snapshot.size ? snapshot : undefined;
    setRemovals(current => {
      const next = new Map(current);
      if (removal) next.set(id, removal);
      else next.delete(id);
      return next.size ? next : undefined;
    });
  }

  async function reconcile(id?: string) {
    await client.cancelQueries({ queryKey: historyKey });
    client.setQueryData<InfiniteData<HistoryQueryPage, number>>(historyKey, current => {
      if (!current) return current;
      if (!id) return { pages: [{ items: [], total: 0, syncSeq: 0 }], pageParams: [0] };
      if (!current.pages.some(page => page.items.some(item => item.id === id))) return current;
      return {
        ...current,
        pages: current.pages.map(page => ({
          ...page,
          items: page.items.filter(item => item.id !== id),
          total: Math.max(0, page.total - 1),
        })),
      };
    });
    await client.invalidateQueries({ queryKey: historyKey });
  }

  function scheduleDelete(id: string) {
    const existing = removalsRef.current?.get(id);
    if (existing?.state === "waiting" || existing?.state === "deleting") return;
    const session = panelSession();
    const timer = window.setTimeout(async () => {
      if (session !== panelSession() || login !== useTranslatorLogin.getState()) return;
      mark(id, { state: "deleting" });
      try {
        await deleteTranslatorHistoryItem(id);
      } catch (err) {
        if (!(err instanceof ApiError && err.code === 404)) {
          const message = extractErrorMessage(err, t("history.delete_failed"));
          mark(id, { state: "error", message, after: ++historySyncSeq });
          return;
        }
      }
      if (session !== panelSession() || login !== useTranslatorLogin.getState()) return;
      await reconcile(id);
      mark(id);
    }, UNDO_DELETE_MS);
    mark(id, { state: "waiting", timer });
  }

  async function clearHistory() {
    if (!window.confirm(t("history.clear_confirm"))) return;
    setClearing(true);
    removalsRef.current?.forEach(removal => {
      if (removal.state === "waiting") window.clearTimeout(removal.timer);
    });
    removalsRef.current = undefined;
    setRemovals(undefined);
    try {
      await clearTranslatorHistory();
      await reconcile();
    } catch (err) {
      toast.error(extractErrorMessage(err, t("history.delete_failed")));
      void client.invalidateQueries({ queryKey: historyKey });
    } finally {
      setClearing(false);
    }
  }

  return (
    <section className="mt-4 min-w-0 space-y-2" aria-label={t("history.title")}>
      <div className="flex flex-wrap items-center gap-2">
        <details className="mr-auto min-w-0 flex-1">
          <summary className="cursor-pointer text-sm font-medium">
            <History className="mr-1 inline size-4 text-muted-foreground" />
            {t("history.title")}
            {total > 0 && <span className="ml-2 text-xs font-normal text-muted-foreground">{total}</span>}
          </summary>
          <p className="mt-1 text-xs text-muted-foreground">{t("history.hint")}</p>
        </details>
        <Button variant="ghost" size="icon-sm" onClick={() => void history.refetch()}
          aria-label={t("history.refresh")} title={t("history.refresh")}>
          <RefreshCw className={history.isFetching ? "motion-safe:animate-spin" : ""} />
        </Button>
        {items.length > 0 && (
          <Button variant="ghost" size="sm" disabled={clearing} onClick={() => void clearHistory()}>
            {clearing && <Loader2 className="motion-safe:animate-spin" />}{t("history.clear")}
          </Button>
        )}
      </div>
      {!items.length && history.isSuccess && <p className="text-sm text-muted-foreground">{t("history.empty")}</p>}
      <ul className="rk-group">
        {items.map(item => {
          const removal = removals?.get(item.id);
          return (
            <li key={item.id} className="flex min-w-0 items-start gap-1 py-1">
              <div className="min-w-0 flex-1">
                <button type="button" className="flex w-full flex-col gap-1 rounded-md p-2 text-left wrap-anywhere hover:bg-accent/50"
                  onClick={() => onRestore(item)} title={t("history.restore")}>
                  <span className="line-clamp-2 text-sm text-muted-foreground">{item.sourceText}</span>
                  <span className="line-clamp-3 text-sm">{item.translatedText}</span>
                  <span className="text-xs text-muted-foreground" title={`${item.targetLanguage} · ${item.modelId}`}>
                    {languageName(item.targetLanguage)} · {formatEpochMillis(item.createAt, i18n.language)} · {modelName(item.modelId)}
                  </span>
                </button>
                {removal?.state === "waiting" && (
                  <p role="status" className="px-2 text-xs text-muted-foreground">{t("history.scheduled", { seconds: UNDO_DELETE_MS / 1000 })}</p>
                )}
                {removal?.state === "error" && (
                  <p role="alert" className="px-2 text-sm text-destructive wrap-anywhere">
                    {t("history.delete_failed")} · {removal.message}
                  </p>
                )}
              </div>
              {removal?.state === "waiting" ? (
                <Button variant="outline" size="sm" onClick={() => {
                  window.clearTimeout(removal.timer);
                  mark(item.id);
                  void history.refetch();
                }}><Undo2 />{t("history.undo")}</Button>
              ) : removal?.state === "deleting" ? (
                <span className="p-2" role="status">
                  <Loader2 className="size-4 motion-safe:animate-spin" />
                  <span className="sr-only">{t("history.deleting")}</span>
                </span>
              ) : (
                <Button variant="ghost" size="icon" aria-label={t("history.delete")} title={t("history.delete")}
                  onClick={() => scheduleDelete(item.id)}>
                  <Trash2 className="size-4" />
                </Button>
              )}
            </li>
          );
        })}
      </ul>
      {history.error && (
        <div className="flex flex-wrap items-center gap-2 text-sm" role="alert">
          <span className="text-destructive wrap-anywhere">{extractErrorMessage(history.error, t("history.load_failed"))}</span>
          <Button size="sm" variant="outline" onClick={() =>
            history.isFetchNextPageError ? void history.fetchNextPage() : void history.refetch()}>
            {t("action.retry")}
          </Button>
        </div>
      )}
      {history.hasNextPage && !history.isFetchNextPageError && (
        <div className="flex justify-center">
          <Button variant="outline" size="sm" disabled={history.isFetching}
            onClick={() => void history.fetchNextPage()}>
            {history.isFetching && <Loader2 className="motion-safe:animate-spin" />}
            {t("history.load_more")}
          </Button>
        </div>
      )}
    </section>
  );
}
