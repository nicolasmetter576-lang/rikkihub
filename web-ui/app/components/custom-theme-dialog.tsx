import * as React from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Textarea } from "~/components/ui/textarea";
import { useTheme, type ColorTheme, type CustomThemeCss } from "~/components/theme-provider";
import { usePanelDraft } from "~/hooks/use-panel-draft";

// CSSOM drops unrecognized input. Keep the original statements for the preview, including
// values with quoted semicolons, escaped braces and data URLs.
function cssStatements(css: string) {
  const parts: string[] = [];
  let depth = 0;
  let start = 0;
  let part = "";
  const tokens = /\/\*[\s\S]*?(?:\*\/|$)|"(?:\\[\s\S]|[^"\\])*"?|'(?:\\[\s\S]|[^'\\])*'?|\\[\s\S]|[{}()[\];]/g;
  for (const match of css.matchAll(tokens)) {
    const token = match[0];
    part += css.slice(start, match.index);
    start = match.index + token.length;
    if (token.startsWith("/*")) {
      part += " ";
      continue;
    }
    part += token;
    if ("([{".includes(token)) depth++;
    if (")]}".includes(token)) depth = Math.max(0, depth - 1);
    if (!depth && (token === ";" || token === "}")) {
      if (part.trim() !== ";") parts.push(part.trim());
      part = "";
    }
  }
  part += css.slice(start);
  if (part.trim()) parts.push(part.trim());
  return parts;
}

function previewTheme(css: string) {
  type Variable = { declaration: string; important: boolean };
  const light = new Map<string, Variable>();
  const dark = new Map<string, Variable>();
  const unused: string[] = [];
  const style = document.createElement("div").style;
  function add(variables: Map<string, Variable>, declaration: string) {
    style.cssText = declaration;
    const name = style.item(0);
    if (style.length !== 1 || !name.startsWith("--")) {
      unused.push(declaration);
      return;
    }
    const important = style.getPropertyPriority(name) === "important";
    const old = variables.get(name);
    if (old?.important && !important) {
      unused.push(declaration);
      return;
    }
    if (old) unused.push(old.declaration);
    variables.set(name, { declaration: style.cssText, important });
  }
  for (const part of cssStatements(css)) {
    const rule = /^(:root(?:\.dark)?|\.dark)(?:\[data-theme=["']?custom["']?\])?\s*\{([\s\S]*)\}$/.exec(part);
    if (!rule) {
      if (part.startsWith("--")) add(light, part);
      else unused.push(part);
      continue;
    }
    const variables = rule[1] === ":root" ? light : dark;
    for (const statement of cssStatements(rule[2])) add(variables, statement);
  }
  return {
    light: Array.from(light.values(), (item) => item.declaration),
    dark: Array.from(dark.values(), (item) => item.declaration),
    unused,
  };
}

type CustomThemeDialogProps = {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  initialCss: CustomThemeCss;
  onSave: (css: CustomThemeCss) => void;
};

export function CustomThemeDialog({
  open,
  onOpenChange,
  initialCss,
  onSave,
}: CustomThemeDialogProps) {
  const { t } = useTranslation();
  const { colorTheme, setColorTheme, setCustomThemeCss } = useTheme();
  const [draft, setDraft] = usePanelDraft<string>("custom-theme/draft");
  const [previous, setPrevious] = usePanelDraft<{
    css: CustomThemeCss;
    color: ColorTheme;
  }>("custom-theme/previous");
  const fieldId = React.useId();
  const saved = initialCss.source ?? [initialCss.light, initialCss.dark].filter(Boolean).join("\n\n");
  const cssDraft = draft ?? saved;
  const preview = React.useMemo(() => open ? previewTheme(cssDraft) : null, [open, cssDraft]);
  const sourceOnly = preview && !preview.light.length && !preview.dark.length && !!cssDraft.trim();

  function save() {
    if (!preview) return;
    try {
      if (sourceOnly) {
        setCustomThemeCss({ ...initialCss, source: cssDraft });
        toast.success(t("custom_theme_dialog.source_saved"));
      } else {
        onSave({
          source: cssDraft,
          light: preview.light.length ? `:root {\n${preview.light.join("\n")}\n}` : "",
          dark: preview.dark.length ? `:root.dark {\n${preview.dark.join("\n")}\n}` : "",
        });
      }
      if (draft !== undefined || (!sourceOnly && colorTheme !== "custom")) {
        setPrevious({ css: initialCss, color: colorTheme });
      }
      setDraft(undefined);
      onOpenChange(false);
    } catch {
      toast.error(t("appearance.storage_error"));
    }
  }

  function undo() {
    if (!previous) return;
    try {
      setCustomThemeCss(previous.css);
      if (colorTheme === "custom") setColorTheme(previous.color);
      setPrevious(undefined);
      toast.success(t("custom_theme_dialog.undone"));
    } catch {
      toast.error(t("appearance.storage_error"));
    }
  }

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="max-h-[90svh] gap-3 overflow-y-auto sm:max-w-3xl">
        <DialogHeader>
          <DialogTitle>{t("custom_theme_dialog.title")}</DialogTitle>
          <DialogDescription>{t("custom_theme_dialog.description")}</DialogDescription>
        </DialogHeader>

        <div className="min-w-0 space-y-3">
          <div className="space-y-2">
            <div className="flex flex-wrap items-center justify-between gap-1">
              <label htmlFor={fieldId} className="text-sm font-medium">
                {t("custom_theme_dialog.theme_variables")}
              </label>
              {draft !== undefined && (
                <Button size="xs" variant="ghost" onClick={() => setDraft(undefined)}>
                  {t("custom_theme_dialog.reset")}
                </Button>
              )}
            </div>
            <Textarea
              id={fieldId}
              autoFocus
              spellCheck={false}
              value={cssDraft}
              onChange={(event) => setDraft(event.target.value === saved ? undefined : event.target.value)}
              placeholder={t("custom_theme_dialog.theme_placeholder")}
              className="field-sizing-fixed h-[clamp(8rem,28svh,16rem)] overflow-y-auto font-mono text-xs"
            />
          </div>

          {preview && (
            <div className="grid min-w-0 gap-2 text-sm sm:grid-cols-2">
              {(["light", "dark", "unused"] as const).map((mode) => {
                const items = preview[mode];
                if (mode === "unused" && !items.length) return null;
                const label = t(`custom_theme_dialog.${mode}`, { count: items.length });
                if (!items.length) return <span key={mode} className="text-muted-foreground">{label}</span>;
                return (
                  <details key={mode} open className={mode === "unused" ? "min-w-0 sm:col-span-2" : "min-w-0"}>
                    <summary className="cursor-pointer font-medium">{label}</summary>
                    <pre className="mt-1 max-h-32 overflow-auto rounded-md bg-muted p-2 text-xs break-words whitespace-pre-wrap select-text">
                      {items.join("\n")}
                    </pre>
                  </details>
                );
              })}
              {sourceOnly && <p className="sm:col-span-2">{t("custom_theme_dialog.no_variables")}</p>}
            </div>
          )}

          <div className="text-sm text-muted-foreground">
            {t("custom_theme_dialog.tip")}{" "}
            <a
              href="https://tweakcn.com/"
              target="_blank"
              rel="noopener noreferrer"
              className="text-primary hover:underline"
            >
              https://tweakcn.com/
            </a>
          </div>
        </div>

        <DialogFooter className="flex-row flex-wrap justify-end">
          {previous && (
            <Button type="button" className="mr-auto" variant="ghost" onClick={undo}>
              {t("custom_theme_dialog.undo")}
            </Button>
          )}
          <Button type="button" variant="outline" onClick={() => onOpenChange(false)}>
            {t("custom_theme_dialog.cancel")}
          </Button>
          <Button type="button" onClick={save}>
            {t(sourceOnly ? "custom_theme_dialog.save_source" : "custom_theme_dialog.save_and_apply")}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
