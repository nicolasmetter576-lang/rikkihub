import { useTranslation } from "react-i18next";

import { Input } from "~/components/ui/input";
import { parseOptionalNumber } from "../../lib/settings";
import type { AssistantProfile } from "../../types/settings";
import { SettingsField } from "./settings-ui";

type SamplingKey = "topK" | "frequencyPenalty" | "presencePenalty" | "repetitionPenalty" | "minP" | "topA" | "seed";

interface SamplingField {
  key: SamplingKey;
  locale: string;
  min: number;
  max?: number;
  step: number;
  integer?: boolean;
}

/** The extra sampling parameters SillyTavern presets bring; empty means "not sent". Ranges match the app and the server. */
export const SAMPLING_FIELDS: readonly SamplingField[] = [
  { key: "topK", locale: "top_k", min: 1, max: 100000, step: 1, integer: true },
  { key: "frequencyPenalty", locale: "frequency_penalty", min: -2, max: 2, step: 0.1 },
  { key: "presencePenalty", locale: "presence_penalty", min: -2, max: 2, step: 0.1 },
  { key: "repetitionPenalty", locale: "repetition_penalty", min: 0.01, max: 3, step: 0.05 },
  { key: "minP", locale: "min_p", min: 0, max: 1, step: 0.01 },
  { key: "topA", locale: "top_a", min: 0, max: 1, step: 0.01 },
  { key: "seed", locale: "seed", min: 0, step: 1, integer: true },
];

/** What an input's text means for a field: empty or not a number is "not sent", whole-number fields drop the fraction. */
export function parseSamplingValue(field: SamplingField, text: string): number | null {
  const parsed = parseOptionalNumber(text);
  if (parsed === null) return null;
  return field.integer ? Math.trunc(parsed) : parsed;
}

export function SamplingFields({
  draft,
  onChange,
}: {
  draft: AssistantProfile;
  onChange: (patch: Partial<AssistantProfile>) => void;
}) {
  const { t } = useTranslation("settings");
  const summary = SAMPLING_FIELDS.filter(({ key }) => draft[key] != null)
    .map(({ key, locale }) => `${t(`assistants.fields.${locale}`)} ${draft[key]}`);
  return (
    <details className="col-span-full space-y-3">
      <summary className="cursor-pointer text-sm font-semibold">
        {t("assistants.fields.sampling_title")}
        {summary.length > 0 && <span className="ml-2 text-xs font-normal text-muted-foreground">{summary.join(" · ")}</span>}
      </summary>
      <p className="text-xs text-muted-foreground">{t("assistants.hints.sampling_desc")}</p>
      <div className="grid gap-x-5 gap-y-3 lg:grid-cols-2">
        {SAMPLING_FIELDS.map((field) => (
          <SettingsField
            key={field.key}
            label={`${t(`assistants.fields.${field.locale}`)} (${t(`assistants.hints.${field.locale}`)})`}
            className="flex-row items-center justify-between"
          >
            <Input
              className="h-8 w-24 shrink-0 text-right"
              type="number"
              step={field.step}
              min={field.min}
              max={field.max}
              value={draft[field.key] ?? ""}
              onChange={(event) => onChange({ [field.key]: parseSamplingValue(field, event.target.value) })}
            />
          </SettingsField>
        ))}
      </div>
    </details>
  );
}
