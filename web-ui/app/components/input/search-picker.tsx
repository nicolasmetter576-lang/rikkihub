import { AppearanceIcon } from "~/components/appearance-icon";
import * as React from "react";

import { useMutation } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { Check, Earth, LoaderCircle, Search } from "lucide-react";
import { useTranslation } from "react-i18next";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { useCurrentModel } from "~/hooks/use-current-model";
import { usePickerPopover } from "~/hooks/use-picker-popover";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import type { BuiltInTool, ProviderModel, ProviderProfile, SearchServiceOption } from "~/types";
import { AIIcon } from "~/components/ui/ai-icon";
import { Button } from "~/components/ui/button";
import {
  Popover,
  PopoverContent,
  PopoverTitle,
  PopoverTrigger,
} from "~/components/ui/popover";
import { Switch } from "~/components/ui/switch";

import { PickerErrorAlert } from "./picker-error-alert";

const SEARCH_TOOL_NAME = "search";

const SEARCH_SERVICE_LABELS: Record<string, string> = {
  duckduckgo: "DuckDuckGo",
  bing_local: "Bing",
  zhipu: "智谱",
  doubao: "豆包",
  tavily: "Tavily",
  exa: "Exa",
  searxng: "SearXNG",
  linkup: "LinkUp",
  brave: "Brave",
  metaso: "秘塔",
  ollama: "Ollama",
  perplexity: "Perplexity",
  firecrawl: "Firecrawl",
  jina: "Jina",
  bocha: "博查",
  grok: "Grok",
  tinyfish: "Tinyfish",
  serper: "Serper",
  deepseek: "DeepSeek",
  kimi: "Kimi",
  anysearch: "AnySearch",
  custom_js: "Custom JS",
};

export interface SearchPickerButtonProps {
  codex?: import("./codex-controls").CodexControls | null;
  disabled?: boolean;
  className?: string;
}

function getToolType(tool: BuiltInTool | string | null | undefined): string | null {
  if (!tool) {
    return null;
  }

  if (typeof tool === "string") {
    return tool.trim().toLowerCase();
  }

  const value = tool.type;
  if (typeof value === "string") {
    return value.trim().toLowerCase();
  }

  return null;
}

export function hasBuiltInSearch(tools: ProviderModel["tools"] | undefined): boolean {
  if (!tools || tools.length === 0) {
    return false;
  }

  return tools.some((tool) => getToolType(tool) === SEARCH_TOOL_NAME);
}

export function supportsBuiltInSearch(
  provider: (Pick<ProviderProfile, "type"> & { useResponseApi?: boolean }) | null | undefined,
): boolean {
  if (!provider) {
    return false;
  }

  switch (provider.type) {
    case "siwc":
    case "codex":
    case "google":
    case "claude":
    case "antigravity":
      return true;
    case "openai":
      return provider.useResponseApi === true;
    default:
      return false;
  }
}

export function shouldShowBuiltInSearch(
  codex: unknown,
  currentModel: ProviderModel | null | undefined,
  effectiveProvider: (Pick<ProviderProfile, "type"> & { useResponseApi?: boolean }) | null | undefined,
): boolean {
  if (codex) {
    return true;
  }
  if (!currentModel) {
    return false;
  }
  return supportsBuiltInSearch(effectiveProvider) || hasBuiltInSearch(currentModel.tools);
}

function getServiceType(service: SearchServiceOption): string | null {
  if (typeof service.type !== "string") {
    return null;
  }

  const value = service.type.trim().toLowerCase();
  return value.length > 0 ? value : null;
}

function getServiceLabel(service: SearchServiceOption, t: TFunction): string {
  const type = getServiceType(service);
  if (type === "custom_js" && typeof service.name === "string" && service.name.trim()) return service.name;
  if (!type) {
    return t("search.default_service_label");
  }

  return SEARCH_SERVICE_LABELS[type] ?? type;
}

export function SearchPickerButton({ codex, disabled = false, className }: SearchPickerButtonProps) {
  const { t } = useTranslation("input");
  const { settings, currentAssistant } = useCurrentAssistant();
  const { currentModel, effectiveProvider } = useCurrentModel();

  const canUse = Boolean(settings && currentAssistant && !disabled);
  const { error, setError, popoverProps } = usePickerPopover(canUse);

  const override = codex?.dialog.search;
  const modelHasBuiltInSearch = hasBuiltInSearch(currentModel?.tools);
  const providerSupportsBuiltInSearch = supportsBuiltInSearch(effectiveProvider);
  const showBuiltInSearch = shouldShowBuiltInSearch(codex, currentModel, effectiveProvider);
  const builtInSearchEnabled = override ? override === "native" : modelHasBuiltInSearch;
  const searchEnabled = override ? override === "local" : currentAssistant?.enableWebSearch ?? false;
  const currentService = settings?.searchServices?.[settings.searchServiceSelected] ?? null;
  const checked = searchEnabled || builtInSearchEnabled;
  const scope = codex?.enabled ? t(override ? "search.chat_scope" : "search.chat_follow") : null;
  const builtinName = [t("search.builtin_title"), scope ?? t("search.model_scope")].join(" · ");
  const webName = [t("search.web_title"), scope ?? t("search.assistant_scope")].join(" · ");

  React.useEffect(() => {
    if (!canUse) {
      popoverProps.onOpenChange(false);
    }
  }, [canUse]);

  const toggleSearchEnabledMutation = useMutation({
    mutationFn: ({ enabled }: { enabled: boolean }) =>
      api.post<{ status: string }>("settings/search/enabled", {
        assistantId: currentAssistant?.id,
        enabled,
      }),
    onError: (toggleError) => {
      setError(extractErrorMessage(toggleError, t("search.update_search_failed")));
    },
    onSuccess: () => setError(null),
  });

  const selectServiceMutation = useMutation({
    mutationFn: ({ index }: { index: number }) =>
      api.post<{ status: string }>("settings/search/service", { index }),
    onError: (serviceError) => {
      setError(extractErrorMessage(serviceError, t("search.switch_service_failed")));
    },
    onSuccess: () => setError(null),
  });

  const toggleBuiltInSearchMutation = useMutation({
    mutationFn: ({ modelId, enabled }: { modelId: string; enabled: boolean }) =>
      api.post<{ status: string }>("settings/model/built-in-tool", {
        modelId,
        tool: SEARCH_TOOL_NAME,
        enabled,
      }),
    onError: (toolError) => {
      setError(extractErrorMessage(toolError, t("search.update_builtin_failed")));
    },
    onSuccess: () => setError(null),
  });

  const loading =
    toggleSearchEnabledMutation.isPending ||
    toggleBuiltInSearchMutation.isPending ||
    selectServiceMutation.isPending;

  return (
    <Popover {...popoverProps}>
      <PopoverTrigger asChild>
        <Button
          type="button"
          aria-label={t("search.title")}
          title={searchEnabled && currentService ? getServiceLabel(currentService, t) : t("search.title")}
          aria-pressed={checked}
          variant="ghost"
          size="sm"
          disabled={!canUse || loading}
          className={cn(
            "h-8 rounded-full px-2 text-muted-foreground hover:text-foreground",
            checked && "text-primary bg-primary/10 ring-1 ring-primary/60",
            className,
          )}
        >
          {toggleSearchEnabledMutation.isPending || toggleBuiltInSearchMutation.isPending ? (
            <LoaderCircle className="size-4 animate-spin" />
          ) : (
            <AppearanceIcon slot="tool/globe" fallback={builtInSearchEnabled ? Search : Earth} className="size-4" />
          )}
        </Button>
      </PopoverTrigger>

      <PopoverContent side="top" align="end" sideOffset={8} className="w-[min(92vw,20rem)] max-h-[var(--radix-popover-content-available-height)] overflow-y-auto space-y-3 p-4">
        <PopoverTitle className="text-sm">{t("search.title")}</PopoverTitle>

        <div className="space-y-3">
          <PickerErrorAlert error={error} />

          {codex && override && <Button variant="ghost" size="sm"
            onClick={() => codex.change({action: "default"})}>{codex.t("codex.reset")}</Button>}
          {showBuiltInSearch ? (
            <label className="flex cursor-pointer items-center gap-3 py-1">
              <div className="flex size-8 shrink-0 items-center justify-center rounded-full bg-muted">
                <Search className="size-4" />
              </div>
              <div className="min-w-0 flex-1">
                <div className="text-sm font-medium">{builtinName}</div>
                <div className="text-muted-foreground text-xs">
                  {codex
                    ? "Codex"
                    : !providerSupportsBuiltInSearch && modelHasBuiltInSearch
                      ? t("search.builtin_unsupported_hint")
                      : t("search.builtin_desc")}
                </div>
              </div>
              <Switch
                aria-label={builtinName}
                checked={builtInSearchEnabled}
                disabled={disabled || loading}
                onCheckedChange={(nextChecked) => {
                  if (!canUse || !currentModel) return;
                  if (codex?.enabled) codex.change({ action: nextChecked ? "native" : "off" });
                  else toggleBuiltInSearchMutation.mutate({ modelId: currentModel.id, enabled: nextChecked });
                }}
              />
            </label>
          ) : null}

          {!builtInSearchEnabled ? (
            <>
              <label className="flex cursor-pointer items-center gap-3 py-1">
                <div className="flex size-8 shrink-0 items-center justify-center rounded-full bg-muted">
                  <AppearanceIcon slot="tool/globe" fallback={Earth} className="size-4" />
                </div>
                <div className="min-w-0 flex-1">
                  <div className="text-sm font-medium">{webName}</div>
                  <div className="text-muted-foreground text-xs">
                    {searchEnabled ? t("search.status_enabled") : t("search.status_disabled")}
                  </div>
                </div>
                <Switch
                  aria-label={webName}
                  checked={searchEnabled}
                  disabled={disabled || loading}
                  onCheckedChange={(nextChecked) => {
                    if (!canUse) return;
                    if (codex?.enabled) codex.change({ action: nextChecked ? "local" : "off" });
                    else toggleSearchEnabledMutation.mutate({ enabled: nextChecked });
                  }}
                />
              </label>

              <div className="max-h-64 overflow-y-auto">
                <p className="mb-1 text-xs text-muted-foreground">{t("search.service_scope")}</p>
                {settings?.searchServices?.length ? (
                  <div className="space-y-1">
                    {settings.searchServices.map((service, index) => {
                      const selected = index === settings.searchServiceSelected;
                      const switching =
                        selectServiceMutation.isPending &&
                        selectServiceMutation.variables?.index === index;

                      return (
                        <button
                          key={service.id}
                          type="button"
                          aria-pressed={selected}
                          aria-label={t("search.service_scope") + " · " + getServiceLabel(service, t)}
                          className={cn(
                            "hover:bg-muted flex w-full items-center gap-2 rounded-lg px-2 py-2 text-left transition",
                            selected && "bg-primary/5",
                          )}
                          disabled={disabled || loading}
                          onClick={() => {
                            if (!canUse || !settings || index === settings.searchServiceSelected)
                              return;
                            selectServiceMutation.mutate({ index });
                          }}
                        >
                          <AIIcon
                            name={getServiceLabel(service, t)}
                            size={20}
                            className="bg-transparent"
                            imageClassName="h-full w-full"
                          />
                          <div className="min-w-0 flex-1">
                            <div className="truncate text-sm font-medium">
                              {getServiceLabel(service, t)}
                            </div>
                            <div className="text-muted-foreground truncate text-xs">
                              {getServiceType(service) ?? t("search.unknown")}
                            </div>
                          </div>
                          {switching ? <LoaderCircle className="size-3.5 animate-spin" /> : selected ? <Check className="size-3.5 text-primary" /> : null}
                        </button>
                      );
                    })}
                  </div>
                ) : (
                  <div className="px-2 py-4 text-center text-sm text-muted-foreground">
                    {t("search.empty")}
                  </div>
                )}
              </div>
            </>
          ) : (
            <div className="rounded-md border border-primary/20 bg-primary/5 px-3 py-2 text-xs text-primary">
              {t("search.builtin_notice")}
            </div>
          )}
        </div>
      </PopoverContent>
    </Popover>
  );
}
