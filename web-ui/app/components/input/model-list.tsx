import { AppearanceIcon } from "~/components/appearance-icon";
import * as React from "react";
import { AccountPicker } from "./codex-controls";

import { Check, ChevronDown, Heart, LoaderCircle, Search } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Link } from "react-router";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { getAssistantDisplayName, getModelDisplayName } from "~/lib/display";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import type { ProviderModel } from "~/types";
import type { ModelChoice } from "@overlay/types/settings";
import { chatChoice, cliProvider, choiceDetails, cliIssue, isCliModel, modelSections, type Capability } from "~/lib/cli-models";
import { CliCatalog, Efforts, saveModelSlot } from "./cli-catalog";
import { toast } from "sonner";
import { AIIcon } from "~/components/ui/ai-icon";
import { Button } from "~/components/ui/button";
import {
  Popover,
  PopoverContent,
  PopoverTitle,
  PopoverTrigger,
} from "~/components/ui/popover";
import { Input } from "~/components/ui/input";
import { ScrollArea } from "~/components/ui/scroll-area";

export interface ModelListProps {
  codex?: import("./codex-controls").CodexControls | null;
  disabled?: boolean;
  className?: string;
  onChanged?: (model: ProviderModel) => void;
  /** Popover alignment against the trigger; "start" when the trigger sits at the row's left. */
  popoverAlign?: "start" | "end";
}

export interface ModelPickerProps extends ModelListProps {
  choice: ModelChoice;
  onChange: (choice: ModelChoice) => void | Promise<unknown>;
  follow?: string;
  inherited?: ModelChoice;
  need?: Capability;
  allow?: (model: ProviderModel) => boolean;
  label?: string;
  trigger?: string;
  modelOnly?: boolean;
  testId?: string;
}

const FAVORITE_SECTION_ID = "__favorites__";

/**
 * 按空格拆成多个关键词，忽略大小写；每个关键词都要命中显示名或模型 ID，不要求顺序（与 App 的 filterByKeywords 一致）。
 */
export function modelMatchesKeywords(model: Pick<ProviderModel, "displayName" | "modelId">, query: string) {
  const keywords = query.toLowerCase().split(" ").filter((keyword) => keyword.trim().length > 0);
  if (keywords.length === 0) {
    return true;
  }
  const displayName = getModelDisplayName(model.displayName, model.modelId).toLowerCase();
  const modelId = model.modelId.toLowerCase();
  return keywords.every((keyword) => displayName.includes(keyword) || modelId.includes(keyword));
}

export function ModelList(props: ModelListProps) {
  const { t } = useTranslation("input");
  const { settings, currentAssistant } = useCurrentAssistant();
  const choice = chatChoice(settings, currentAssistant ?? undefined);
  return <ModelPicker {...props} choice={choice} disabled={props.disabled || !currentAssistant}
    label={t("model_list.assistant", { name: getAssistantDisplayName(currentAssistant) })}
    onChange={async next => {
      if (!currentAssistant || (choice.modelId === next.modelId && (choice.cliEffort ?? null) === next.cliEffort)) return;
      const model = settings?.providers.flatMap(p => p.models).find(m => m.id === next.modelId);
      if (!model) return;
      if (isCliModel(settings, model.id) || isCliModel(settings, choice.modelId)) {
        await saveModelSlot("assistant", next, currentAssistant.id);
      } else {
        await api.post("settings/assistant/model", { assistantId: currentAssistant.id, modelId: model.id });
      }
      props.onChanged?.(model);
    }} />;
}

export function ModelPicker({
  codex, disabled = false, className, popoverAlign = "end", choice, onChange, follow, inherited, need, allow,
  label, trigger, modelOnly, testId,
}: ModelPickerProps) {
  const { t } = useTranslation("input");
  const { settings } = useCurrentAssistant();
  const tr = (key: string) => t("cli:" + key, { defaultValue: key });
  const cli = cliProvider(settings);
  const effective = choice.modelId ? choice : inherited ?? choice;
  const selected = choiceDetails(settings, effective, tr, need);
  const currentModel = selected.model;
  const currentModelId = effective.modelId;
  const providerAvatarByModelId = React.useMemo(() => {
    const map = new Map<string, import("@overlay/types/settings").AIAvatar | null>();
    for (const provider of settings?.providers ?? []) {
      for (const m of provider.models) {
        map.set(m.id, provider.avatar ?? null);
      }
    }
    return map;
  }, [settings?.providers]);
  const currentProviderAvatar = currentModel ? providerAvatarByModelId.get(currentModel.id) ?? null : null;
  const currentModelLabel = trigger || ((!choice.modelId && follow ? [follow, selected.label].filter(Boolean).join(" · ") :
    selected.label) || t("model_list.select_model"));
  const suffix = !trigger && selected.suffix ? " · " + selected.suffix : "";
  const [open, setOpen] = React.useState(false);
  const [searchKeywords, setSearchKeywords] = React.useState("");
  const [selectedProviderId, setSelectedProviderId] = React.useState<string | null>(null);
  const [updatingModelId, setUpdatingModelId] = React.useState<string | null>(null);
  const [error, setError] = React.useState<string | null>(null);

  const favoriteModelIds = settings?.favoriteModels ?? [];
  const favoriteModelIdSet = new Set(favoriteModelIds);
  const sections = React.useMemo(() => !open ? [] : modelSections((settings?.providers ?? [])
    .filter(p => (p.enabled || p.type === "antigravity_cli") && (p.type !== "siwc" || settings?.canUseSiwc))
    .sort((a, b) => Number(b.enabled) - Number(a.enabled)),
    (model, provider) => modelMatchesKeywords(model, searchKeywords) && (
      !allow || provider.type === "antigravity_cli" || allow(model) ||
      (need === "tools" && !model.abilities?.includes("TOOL")) ||
      (need === "vision" && !model.inputModalities?.includes("IMAGE"))
    ), searchKeywords), [open, settings, allow, need, searchKeywords]);
  const selectedSection = sections.find(section => section.provider.id === selectedProviderId) ??
    sections.find(section => section.provider.id === selected.provider?.id) ?? sections[0];
  const favoriteModels = React.useMemo(() => {
    const filtered = sections.filter(s => s.provider.enabled).flatMap(s => s.models);
    return favoriteModelIds.map(id => filtered.find(model => model.id === id))
      .filter((model): model is ProviderModel => !!model);
  }, [favoriteModelIds, sections]);
  const favoriteSources = React.useMemo(() => {
    const names = new Map<string, number>();
    for (const model of favoriteModels) {
      const name = getModelDisplayName(model.displayName, model.modelId);
      names.set(name, (names.get(name) ?? 0) + 1);
    }
    const sources = new Map<string, string>();
    for (const { provider, models } of sections) {
      for (const model of models) {
        if ((names.get(getModelDisplayName(model.displayName, model.modelId)) ?? 0) > 1) {
          sources.set(model.id, provider.name);
        }
      }
    }
    return sources;
  }, [favoriteModels, sections]);
  const isFavoriteSectionSelected = selectedProviderId === FAVORITE_SECTION_ID;
  const displayedModels = isFavoriteSectionSelected ? favoriteModels : (selectedSection?.models ?? []);

  const showCli = !!cli && !isFavoriteSectionSelected && selectedSection?.provider.id === cli.id;
  const [checking, setChecking] = React.useState(false);
  const [catalogVersion, setCatalogVersion] = React.useState(0);

  React.useEffect(() => {
    if (!open) {
      setSearchKeywords("");
      setError(null);
    }
  }, [open]);

  React.useEffect(() => {
    if (!open) {
      return;
    }

    if (sections.length === 0 && favoriteModels.length === 0) {
      setSelectedProviderId(null);
      return;
    }

    if (selectedProviderId === FAVORITE_SECTION_ID && favoriteModels.length > 0) {
      return;
    }

    if (selectedProviderId && sections.some((section) => section.provider.id === selectedProviderId)) {
      return;
    }

    const currentModelSection =
      currentModelId == null ? null : sections.find((section) => section.models.some((model) => model.id === currentModelId));
    setSelectedProviderId(currentModelSection?.provider.id ?? (favoriteModels.length > 0 ? FAVORITE_SECTION_ID : sections[0]?.provider.id ?? null));
  }, [currentModelId, favoriteModels.length, open, sections, selectedProviderId]);

  React.useEffect(() => {
    if (!disabled) {
      return;
    }

    setOpen(false);
  }, [disabled]);

  const select = async (modelId: string | null, cliEffort: string | null = null) => {
    if (disabled || updatingModelId !== null) return;
    setUpdatingModelId(modelId ?? "");
    setError(null);
    try {
      const saved = await onChange({ modelId, cliEffort });
      if (saved !== false) setOpen(false);
    } catch (e) {
      setError(e instanceof Error ? e.message : t("model_list.switch_model_failed"));
    } finally {
      setUpdatingModelId(null);
    }
  };

  const handleToggleFavorite = React.useCallback(
    async (model: ProviderModel) => {
      if (disabled || !settings) {
        return;
      }

      const isFavorite = favoriteModelIds.includes(model.id);
      const newFavoriteModels = isFavorite
        ? favoriteModelIds.filter((id) => id !== model.id)
        : [...favoriteModelIds, model.id];

      setUpdatingModelId(model.id);
      setError(null);

      try {
        await api.post<{ status: string }>("settings/favorite-models", {
          modelIds: newFavoriteModels,
        });
      } catch (changeError) {
        const message =
          changeError instanceof Error
            ? changeError.message
            : t("model_list.update_favorites_failed");
        setError(message);
      } finally {
        setUpdatingModelId(null);
      }
    },
    [disabled, favoriteModelIds, settings, t],
  );

  return (
    <Popover
      open={open}
      onOpenChange={(nextOpen) => {
        if (disabled) {
          setOpen(false);
          return;
        }

        setOpen(nextOpen);
      }}
    >
      <PopoverTrigger asChild>
        <Button
          type="button"
          variant="ghost"
          size="sm"
          className={cn(
            "h-8 min-w-0 justify-start gap-1.5 rounded-md px-2 font-medium text-foreground",
            className,
          )}
          disabled={disabled} data-testid={testId} title={currentModelLabel} aria-label={label ? label + " · " + currentModelLabel : undefined}
        >
          <AIIcon
            name={currentModel?.modelId}
            avatar={currentModel?.avatar}
            providerAvatar={currentProviderAvatar}
            size={18}
            className="rk-model-avatar rk-model-indicator bg-transparent"
            imageClassName="size-full"
          />
          <span className="min-w-0 flex-1 truncate text-left">
            {codex?.fast ? "Fast · " : null}{suffix ? currentModelLabel.slice(0, -suffix.length) : currentModelLabel}
          </span>
          {suffix && <span className="max-w-[50%] truncate">{suffix}</span>}
          <AppearanceIcon slot="action/chevron_down" fallback={ChevronDown} className="size-3.5 shrink-0" />
        </Button>
      </PopoverTrigger>

      <PopoverContent side="top" align={popoverAlign} sideOffset={8} className="w-[min(92vw,20rem)] max-h-[var(--radix-popover-content-available-height)] overflow-y-auto space-y-3 p-4">
        <PopoverTitle className="break-words text-sm">{trigger || label || t("model_list.title")}</PopoverTitle>
        {selected.issue && <div className="space-y-1 text-xs">
          <p className="text-destructive">{selected.label}</p>
          {selected.issue === "effortMissing" && currentModel ?
            <button type="button" className="text-primary" onClick={() => void select(currentModel.id)}>{tr("reset")}</button>
            : <button type="button" className="text-primary" onClick={() => {
              setSelectedProviderId(cli!.id);
              setSearchKeywords("");
              setChecking(true);
              void api.post("providers/antigravity-cli/refresh", undefined, { timeout: 90_000 })
                .then(() => setCatalogVersion(version => version + 1))
                .catch((e: Error) => setError(e.message)).finally(() => setChecking(false));
            }} disabled={checking}>{tr(checking ? "waking" : "recheck")}</button>}
        </div>}
        {follow && <button type="button" onClick={() => void select(null)} className="text-left text-sm text-primary">
          {!choice.modelId && "✓ "}{follow}
        </button>}
        {codex && <AccountPicker controls={codex} />}

        <div className="space-y-3">
          <div className="relative">
            <Search className="text-muted-foreground pointer-events-none absolute top-1/2 left-2 size-3.5 -translate-y-1/2" />
            <Input
              value={searchKeywords}
              onChange={(event) => {
                setSearchKeywords(event.target.value);
              }}
              placeholder={t("model_list.search_placeholder")}
              className="h-8 pl-7 text-xs"
            />
          </div>

          {error ? (
            <div className="rounded-md border border-destructive/30 bg-destructive/10 px-2.5 py-1.5 text-[11px] text-destructive">
              {error}
            </div>
          ) : null}

          <div>
            {sections.length === 0 && favoriteModels.length === 0 ? (
              <div className="space-y-2 px-2 py-4 text-center text-sm text-muted-foreground">
                <p>{t("model_list.empty")}</p>
                {searchKeywords.trim().length === 0 && (
                  <Button
                    asChild
                    size="sm"
                    variant="outline"
                    data-testid="model-list-configure-providers"
                    onClick={() => setOpen(false)}
                  >
                    <Link to="/settings/providers">{t("model_list.configure_providers")}</Link>
                  </Button>
                )}
              </div>
            ) : (
              <div className="flex min-h-0 flex-col gap-2">
                <ScrollArea className="max-h-20 w-full **:data-[slot=scroll-area-viewport]:max-h-20">
                  <div className="flex flex-wrap items-center gap-1.5 pb-1">
                    {favoriteModels.length > 0 && (
                      <button
                        type="button"
                        className={cn(
                          "bg-muted/60 hover:bg-muted inline-flex items-center gap-1 rounded-full border px-2.5 py-1 text-xs transition",
                          isFavoriteSectionSelected && "border-primary bg-primary/10 text-primary",
                        )}
                        onClick={() => {
                          setSelectedProviderId(FAVORITE_SECTION_ID);
                        }}
                      >
                        <Heart className={cn("size-3", isFavoriteSectionSelected && "fill-current")} />
                        <span>{t("model_list.favorites")}</span>
                      </button>
                    )}

                    {sections.map((section) => {
                      const selected = section.provider.id === selectedProviderId;
                      return (
                        <button
                          key={section.provider.id}
                          type="button"
                          className={cn(
                            "bg-muted/60 hover:bg-muted inline-flex items-center gap-1 rounded-full border px-2.5 py-1 text-xs transition",
                            selected && "border-primary bg-primary/10 text-primary",
                          )}
                          onClick={() => {
                            setSelectedProviderId(section.provider.id);
                          }}
                        >
                          <AIIcon
                            name={section.provider.name}
                            avatar={section.provider.avatar}
                            mode="provider"
                            size={12}
                            className="bg-transparent"
                            imageClassName="h-full w-full"
                          />
                          <span className="truncate">{section.provider.name}
                            {!section.provider.enabled ? " · " + tr("disabled") : section.provider.type === "antigravity" && cli?.enabled ? " · " + tr("cloud") : ""}
                          </span>
                        </button>
                      );
                    })}
                  </div>
                </ScrollArea>

                {showCli && <><p className="text-xs text-muted-foreground">{tr("local")}</p>
                  <CliCatalog key={catalogVersion} provider={cli} />
                </>}
                <ScrollArea className="h-auto max-h-64 **:data-[slot=scroll-area-viewport]:max-h-64">
                  <div className="space-y-0.5">
                    {displayedModels.map(model => {
                      const source = isFavoriteSectionSelected ? favoriteSources.get(model.id) : undefined;
                      const local = (showCli || (isFavoriteSectionSelected && cli?.models.some(m => m.id === model.id))) ? cli : undefined;
                      const info = local?.catalog[model.modelId];
                      const problem = local ? !local.enabled ? "disabledHint" : cliIssue(local, model, null, need)
                        : need === "vision" && !model.inputModalities?.includes("IMAGE") ? "textOnly"
                        : need === "tools" && !model.abilities?.includes("TOOL") ? "noTools" : null;
                      const reason = problem || (allow && !allow(model) ? "restricted" : null);
                      const active = model.id === currentModelId;
                      const busy = disabled || updatingModelId !== null;
                      return <div key={model.id} className={cn("rounded-lg px-2 py-1.5 hover:bg-muted", active && "bg-primary/5")}>
                        <div className="flex items-center gap-2">
                          <button type="button" disabled={busy} aria-disabled={!!reason} className={cn("flex min-w-0 flex-1 items-center gap-2 text-left", reason && "opacity-60")}
                            onClick={() => reason ? toast.message(tr(reason)) : void select(model.id, active ? effective.cliEffort ?? null : null)}>
                            <AIIcon
                              name={model.modelId}
                              avatar={model.avatar}
                              providerAvatar={providerAvatarByModelId.get(model.id) ?? null}
                              size={20}
                            />
                            <span className="min-w-0 flex-1 text-sm">
                              <span className="block truncate font-medium">{getModelDisplayName(model.displayName, model.modelId)}
                                {isFavoriteSectionSelected && local && <small className="ml-1 text-muted-foreground">{tr("tag")}</small>}
                              </span>
                              <span className="block text-[11px] leading-tight text-muted-foreground wrap-anywhere">
                                {source && <strong className="font-medium text-foreground">{source} · </strong>}
                                {reason ? tr(reason) : info?.vision === "UNKNOWN" && need === "vision" ? tr("visionUnknown") : model.modelId}
                              </span>
                            </span>
                          </button>
                          {updatingModelId === model.id ? <LoaderCircle className="size-4 animate-spin" /> : <>
                            {active && <Check className="size-4 text-primary" />}
                            <button type="button" aria-label={[t("model_list.favorites"), source, getModelDisplayName(model.displayName, model.modelId)].filter(Boolean).join(" · ")} disabled={busy} aria-pressed={favoriteModelIdSet.has(model.id)}
                              className="p-1 text-muted-foreground hover:text-primary" onClick={() => void handleToggleFavorite(model)}>
                              <Heart className={cn("size-3.5", favoriteModelIdSet.has(model.id) && "fill-current text-primary")} />
                            </button>
                          </>}
                        </div>
                        {local && !modelOnly && !reason && <div className="mt-1 pl-7">
                          <Efforts provider={local} nativeId={model.modelId} value={active ? effective.cliEffort ?? null : undefined}
                            disabled={busy} onChange={effort => void select(model.id, effort)} />
                        </div>}
                      </div>;
                    })}
                  </div>
                </ScrollArea>
              </div>
            )}
          </div>
        </div>
      </PopoverContent>
    </Popover>
  );
}
