import * as React from "react";

import { BookText, Info } from "lucide-react";
import { useTranslation } from "react-i18next";

import { presetRegexScripts, withPresetRegexScripts } from "../../lib/tavern";
import type { PromptPreset } from "../../types/tavern";
import { PromptLayoutEditor } from "./prompt-layout-editor";
import { useRegexTools } from "./regex-tools";
import { RegexScriptList } from "./regex-script-list";
import { ScriptManager } from "./tavern-scripts";
import { Button } from "~/components/ui/button";
import { Switch } from "~/components/ui/switch";
import { Hint } from "./tavern-ui";

/**
 * The prompt part of the assistant page: the SillyTavern mode switch, the layout of entries and assembly options, then
 * the assistant's own regex scripts. Layout and regex live in the assistant's preset; the page keeps the edited preset
 * and the switch in its draft until Save.
 */
export function AssistantPromptSection({
  assistantId,
  preset,
  onChange,
  modelContextLength,
  messageTemplate,
  hasPresetMessages,
  tavernMode,
  onTavernModeChange,
  canDistill = false,
  onAddFromDistill,
  distillLiterals,
  onDistillLiteralChange,
  distillLiteralConflicts,
  onDeleteEntry,
}: {
  assistantId: string;
  preset: PromptPreset;
  onChange: (preset: PromptPreset) => void;
  modelContextLength?: number | null;
  messageTemplate?: string | null;
  hasPresetMessages?: boolean;
  tavernMode: boolean;
  onTavernModeChange: (tavernMode: boolean) => void;
  canDistill?: boolean;
  onAddFromDistill?: () => void;
  distillLiterals?: Record<string, boolean>;
  onDistillLiteralChange?: (entryId: string, literal: boolean) => void;
  distillLiteralConflicts?: ReadonlySet<string>;
  onDeleteEntry?: (entryId: string) => void;
}) {
  const { t } = useTranslation("tavern");
  const tools = useRegexTools(assistantId);
  const [manage, setManage] = React.useState(false);
  const [showHelp, setShowHelp] = React.useState(false);
  return (
    <div className="flex flex-col gap-6">
      <section className="flex flex-col gap-2" data-section="prompt-layout">
        <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
          <h3 className="mr-auto text-sm font-medium">{t("layout.title")}</h3>
          {canDistill && onAddFromDistill ? (
            <Button type="button" size="sm" variant="outline" onClick={onAddFromDistill}>
              <BookText className="size-3.5" />
              {t("layout.addFromDistill")}
            </Button>
          ) : null}
          {tavernMode && (
            <Button type="button" size="sm" variant="outline" onClick={() => setManage(true)}>
              {t("scripts.title")}
            </Button>
          )}
          <div className="flex items-center" data-section="tavern-mode">
            <label className="flex min-h-8 cursor-pointer items-center gap-2 text-sm">
              {t("layout.tavernMode")}
              <Switch checked={tavernMode} onCheckedChange={onTavernModeChange} aria-label={t("layout.tavernMode")} />
            </label>
            <Button type="button" variant="ghost" size="icon-sm"
              aria-label={t("layout.tavernModeHelp")} aria-expanded={showHelp} onClick={() => setShowHelp(value => !value)}>
              <Info className="text-muted-foreground" />
            </Button>
          </div>
        </div>
        {showHelp && <Hint>{t("layout.tavernModeDesc")}</Hint>}
        {manage && <ScriptManager assistantId={assistantId} onClose={() => setManage(false)} />}
        <PromptLayoutEditor
          assistantId={assistantId}
          preset={preset}
          onChange={onChange}
          modelContextLength={modelContextLength}
          messageTemplate={messageTemplate}
          hasPresetMessages={hasPresetMessages}
          tavernMode={tavernMode}
          distillLiterals={distillLiterals}
          onDistillLiteralChange={onDistillLiteralChange}
          distillLiteralConflicts={distillLiteralConflicts}
          onDeleteEntry={onDeleteEntry}
        />
      </section>
      <section className="flex flex-col gap-3" data-section="regex-scripts">
        <div>
          <h3 className="text-sm font-medium">{t("regex.assistantTitle")}</h3>
          <Hint>{t("regex.assistantDesc")}</Hint>
        </div>
        <RegexScriptList
          live
          scripts={presetRegexScripts(preset)}
          tools={tools}
          onChange={(scripts) => onChange(withPresetRegexScripts(preset, scripts))}
        />
      </section>
    </div>
  );
}
