import * as React from "react";

import { Link, useNavigate } from "react-router";
import { Plus, Search, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Switch } from "~/components/ui/switch";
import { AIIcon } from "~/components/ui/ai-icon";
import { Input } from "~/components/ui/input";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import { SettingsPending } from "~/components/settings-pending";
import {
  CreateNameDialog,
  SettingsList,
  SettingsListCard,
  SettingsPageHeader,
  SettingsSelectField,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import { getDisplayName } from "~/lib/display";
import { supportedProviderTypes } from "~/lib/runtime-capabilities";
import { isBuiltInProvider, type ProviderType } from "@overlay/lib/settings";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { ProviderProfile } from "@overlay/types/settings";

export default function SettingsProvidersPage() {
  const { t } = useTranslation("settings");
  const navigate = useNavigate();
  const settings = useSettingsStore((state) => state.settings);
  const providers = settings?.providers;
  const availableTypes = React.useMemo(() => supportedProviderTypes(settings), [settings]);
  const [filter, setFilter] = useSettingsDraft<string | null>("providers-filter", null);
  const [selection, setSelection] = useSettingsDraft<string | null>("providers-selection", null);
  const search = React.useRef<HTMLButtonElement>(null);
  const searchInput = React.useRef<HTMLInputElement>(null);
  const [pending, setPending] = React.useState<ReadonlySet<string>>(new Set());
  const [createOpen, setCreateOpen] = React.useState(false);
  const [creating, setCreating] = React.useState(false);
  const [createType, setCreateType] = React.useState<ProviderType>("openai");
  if (!providers) return <SettingsPending />;

  const keyword = filter?.trim().toLocaleLowerCase();
  const visible = !keyword ? providers : providers.filter(provider =>
    [provider.name, provider.type, t(`provider_types.${provider.type}`),
      ...provider.models.flatMap(model => [model.displayName, model.modelId])]
      .some(text => text?.toLocaleLowerCase().includes(keyword))
  );

  const changeEnabled = async (provider: ProviderProfile, enabled: boolean) => {
    if (pending.has(provider.id)) return;
    setPending(current => new Set(current).add(provider.id));
    try {
      const saved = await api.put<{ enabled: boolean }>(`providers/${provider.id}/enabled`, { enabled });
      useSettingsStore.setState(({ settings }) => {
        if (!settings) return {};
        return { settings: { ...settings, providers: settings.providers.map(current =>
          current === provider ? { ...current, enabled: saved.enabled } : current
        ) } };
      });
    } catch (error) {
      reportSettingsError(error, t("common.save_failed"));
    } finally {
      setPending(current => {
        const next = new Set(current);
        next.delete(provider.id);
        return next;
      });
    }
  };
  const closeSearch = () => {
    setFilter(null);
    setSelection(null);
    search.current?.focus();
  };

  return (
    <div className="space-y-3">
      <SettingsPageHeader
        title={t("providers.title")}
        description={t("providers.description")}
        actions={
          <>
            <Button ref={search} type="button" variant="ghost" size="icon-sm" aria-expanded={filter !== null}
              aria-label={filter === null ? t("providers.search") : t("providers.close_search")}
              onClick={() => {
                if (filter !== null) return closeSearch();
                setFilter("");
                requestAnimationFrame(() => searchInput.current?.focus());
              }}>
              {filter === null ? <Search /> : <X />}
            </Button>
            <Button type="button" size="sm" onClick={() => setCreateOpen(true)}>
              <Plus />{t("providers.new")}
            </Button>
          </>
        }
      />
      {filter !== null && (
        <Input ref={searchInput} type="search" value={filter} placeholder={t("providers.search")}
          aria-label={t("providers.search")} onChange={event => {
            setSelection(null);
            setFilter(event.target.value);
          }}
          onKeyDown={event => { if (event.key === "Escape") closeSearch(); }} />
      )}

      {visible.length === 0 ? (
        <p className="py-10 text-center text-sm text-muted-foreground">
          {t(providers.length ? "providers.no_matches" : "providers.empty")}
        </p>
      ) : (
        <SettingsList>
          {visible.map(provider => {
            const name = getDisplayName(provider.name, t("common.unnamed"));
            return (
              <div key={provider.id} className="flex items-center gap-2 pr-3 data-[disabled=true]:bg-muted/40 data-[disabled=true]:text-muted-foreground" data-disabled={!provider.enabled}>
                <Link to={`/settings/providers/${provider.id}`} className="flex min-w-0 flex-1 items-center gap-2.5 pl-3 hover:bg-accent/40 aria-[current=true]:bg-accent/60"
                  aria-current={selection === provider.id || undefined}
                  onClick={() => setSelection(provider.id)}>
                  <AIIcon name={provider.name} avatar={provider.avatar} mode="provider" size={28} />
                  <SettingsListCard
                    title={name}
                    description={provider.type === "antigravity_cli" ? t("cli:local") :
                      provider.type === "antigravity" && providers.some(p => p.type === "antigravity_cli" && p.enabled) ? t("cli:cloud") : `${t(`provider_types.${provider.type ?? "openai"}`)} · ${provider.models.length}`}
                    badges={isBuiltInProvider(provider.id) ? <Badge variant="secondary">{t("providers.builtin_badge")}</Badge> : null}
                  />
                </Link>
                <Switch checked={provider.enabled} disabled={pending.has(provider.id)}
                  aria-label={name + " · " + t(provider.type === "antigravity_cli" ? "cli:show" : "providers.fields.enabled")}
                  onCheckedChange={checked => void changeEnabled(provider, checked)} />
              </div>
            );
          })}
        </SettingsList>
      )}

      <CreateNameDialog
        open={createOpen}
        onOpenChange={setCreateOpen}
        title={t("providers.new")}
        placeholder={t("providers.create_name_placeholder")}
        loading={creating}
        extra={
          <SettingsSelectField
            label={t("providers.create_type")}
            value={createType}
            onValueChange={(value) => setCreateType(value as ProviderType)}
            options={availableTypes.map((type) => ({
              value: type,
              label: t(`provider_types.${type}`),
            }))}
          />
        }
        onSubmit={async (name) => {
          setCreating(true);
          try {
            const provider = await api.post<ProviderProfile>("providers", {
              type: createType,
              name: name.trim() || undefined,
            });
            toast.success(t("common.created"));
            setCreateOpen(false);
            void navigate(`/settings/providers/${provider.id}`, { state: { provider } });
          } catch (error) {
            reportSettingsError(error, t("common.create_failed"));
          } finally {
            setCreating(false);
          }
        }}
      />
    </div>
  );
}
