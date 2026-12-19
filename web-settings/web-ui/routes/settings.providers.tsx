import * as React from "react";

import { Link, useNavigate } from "react-router";
import { Plus, Search, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Switch } from "~/components/ui/switch";
import { Input } from "~/components/ui/input";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  CreateNameDialog,
  SettingsList,
  SettingsListCard,
  SettingsPageHeader,
  SettingsSelectField,
  reportSettingsError,
} from "@overlay/components/settings/settings-ui";
import { getDisplayName } from "~/lib/display";
import { isBuiltInProvider, PROVIDER_TYPES, type ProviderType } from "@overlay/lib/settings";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { ProviderProfile } from "@overlay/types/settings";

/** A fixed fallback: a fresh `[]` in the selector makes the store hook re-render forever while settings are still loading. */
const NO_PROVIDERS: never[] = [];

export default function SettingsProvidersPage() {
  const { t } = useTranslation("settings");
  const navigate = useNavigate();
  const providers = useSettingsStore((state) => state.settings?.providers) ?? NO_PROVIDERS;
  const [filter, setFilter] = React.useState<string | null>(null);
  const [pending, setPending] = React.useState<ReadonlySet<string>>(new Set());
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
  const [createOpen, setCreateOpen] = React.useState(false);
  const [creating, setCreating] = React.useState(false);
  const [createType, setCreateType] = React.useState<ProviderType>("openai");

  return (
    <div className="space-y-3">
      <SettingsPageHeader
        title={t("providers.title")}
        description={t("providers.description")}
        actions={
          <>
            {filter !== null && (
              <Input autoFocus className="w-52" value={filter} placeholder={t("providers.search")}
                aria-label={t("providers.search")} onChange={event => setFilter(event.target.value)}
                onKeyDown={event => { if (event.key === "Escape") setFilter(null); }} />
            )}
            <Button type="button" variant="ghost" size="icon-sm" aria-label={filter === null ? t("providers.search") : t("common.cancel")}
              onClick={() => setFilter(filter === null ? "" : null)}>
              {filter === null ? <Search /> : <X />}
            </Button>
            <Button type="button" size="sm" onClick={() => setCreateOpen(true)}>
              <Plus />{t("providers.new")}
            </Button>
          </>
        }
      />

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
                <Link to={`/settings/providers/${provider.id}`} className="min-w-0 flex-1 hover:bg-accent/40 aria-disabled:pointer-events-none"
                  aria-disabled={pending.has(provider.id)} onClick={event => { if (pending.has(provider.id)) event.preventDefault(); }}>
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
            options={PROVIDER_TYPES.map((type) => ({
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
