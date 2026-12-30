import * as React from "react";
import { useMutation } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link } from "react-router";
import { toast } from "sonner";
import { SettingsPageHeader } from "./settings-ui";
import { AIAvatarEditor } from "./ai-avatar-editor";
import { CliCatalog } from "~/components/input/cli-catalog";
import { Switch } from "~/components/ui/switch";
import { cliIssue } from "~/lib/cli-models";
import { getAssistantDisplayName, getModelDisplayName } from "~/lib/display";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { CliProvider } from "@overlay/types/settings";

export function CliProviderPage({ provider }: { provider: CliProvider }) {
  const { t } = useTranslation("cli");
  const s = useSettingsStore(state => state.settings);
  const change = useMutation({
    mutationFn: (enabled: boolean) => api.put(`providers/${provider.id}/enabled`, { enabled }),
    onError: error => toast.error(error.message),
  });
  const ids = new Set(provider.models.map(m => m.id));
  const uses: (readonly [string, string, string | null | undefined])[] = !s ? [] : [
    ["models", t("chat"), s.chatModelId], ["models", t("fast"), s.fastModelId],
    ["models", t("title"), s.titleModelId], ["models", t("translate"), s.translateModeId],
    ["models", t("vision"), s.translateVisionModelId ?? s.translateModeId], ["models", t("ocr"), s.ocrModelId],
    ["global-memory", t("memory"), s.memoryDream?.modelId], ["tuiqiao", t("tuiqiao"), s.tuiqiao?.defaultModelId],
    ["zaizao", t("settings:nav.zaizao"), s.zaizao?.modelId],
    ["compression", t("settings:nav.compression"), s.compression?.modelId],
    ["qubagu", t("settings:nav.qubagu"), s.qubagu?.refineModelId],
    ["prompt-polish", t("settings:nav.prompt_polish"), s.promptPolish?.modelId],
    ...s.assistants.map(a => ["assistants/" + a.id, getAssistantDisplayName(a), a.chatModelId] as const),
    ...(s.tuiqiao?.roles ?? []).map(r => ["tuiqiao", t("tuiqiaoRole"), r.modelId] as const),
  ];
  const active = uses.filter(([, , id]) => id && ids.has(id));
  return <div className="max-w-2xl space-y-3">
    <SettingsPageHeader title={provider.name} description={t("local")} />
    <AIAvatarEditor
      name={provider.name}
      mode="provider"
      avatar={provider.avatar}
      providerId={provider.id}
    />
    <label className="flex items-center justify-between gap-2 text-sm">{t("show")}
      <Switch checked={provider.enabled} disabled={change.isPending} onCheckedChange={value => change.mutate(value)} />
    </label>
    {!provider.enabled && active.length > 0 && <details className="text-xs text-muted-foreground">
      <summary className="cursor-pointer">{t("references", { count: active.length })}</summary>
      <div className="flex flex-wrap gap-2 py-2">{active.map(([url, name], i) =>
        <Link key={i} className="text-primary" to={"/settings/" + url}>{name}</Link>)}</div>
      <p>{t("screen")}</p>
    </details>}
    <CliCatalog provider={provider} detail />
    <div className="divide-y border-t">
      {provider.models.map(model => {
        const info = provider.catalog[model.modelId];
        const issue = cliIssue(provider, model);
        return <div className="flex flex-wrap items-center justify-between gap-2 py-2 text-sm" key={model.id}>
          <div className="flex min-w-0 items-center gap-2">
            <AIAvatarEditor
              name={model.modelId}
              mode="model"
              avatar={model.avatar}
              providerAvatar={provider.avatar}
              providerId={provider.id}
              modelId={model.id}
              compact
            />
            <span className="truncate">{getModelDisplayName(model.displayName, model.modelId)}</span>
          </div>
          <span className="text-xs text-muted-foreground">{issue ? t(issue, { defaultValue: issue }) :
            [t("default"), ...info.efforts.map(e => e.label)].join(" · ")}</span>
        </div>;
      })}
    </div>
    <p id="cli-settings" className="text-xs text-muted-foreground">{t("envPath")}</p>
  </div>;
}
