import { useState, useRef } from "react";
import { BookOpen, ChevronDown, ChevronRight } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";
import { AppearanceIcon, actionIcons, settingIcons, type IconSlot } from "~/components/appearance-icon";
import { designIcons, iconPacks, useTheme, type Appearance } from "~/components/theme-provider";
import { useReading } from "~/components/reading-controller";
import { Button } from "~/components/ui/button";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "~/components/ui/dialog";
import { Switch } from "~/components/ui/switch";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import { resolveChatScrollMode, type ChatScrollMode } from "~/types/settings";

const CHAT_SCROLL_MODES: readonly ChatScrollMode[] = ["FOLLOW_REPLY", "PIN_MESSAGE", "MANUAL"];

async function readIcon(file: File) {
  if (file.size > 4 * 1024 * 1024 || !["image/png", "image/jpeg", "image/webp"].includes(file.type)) {
    throw new Error("image");
  }
  const url = URL.createObjectURL(file);
  try {
    const image = new Image();
    image.src = url;
    await image.decode();
    const side = Math.max(image.naturalWidth, image.naturalHeight);
    if (!side || side > 8192) throw new Error("image");
    const scale = Math.min(1, 120 / side);
    const canvas = document.createElement("canvas");
    canvas.width = Math.max(1, Math.round(image.naturalWidth * scale));
    canvas.height = Math.max(1, Math.round(image.naturalHeight * scale));
    const context = canvas.getContext("2d")!;
    context.imageSmoothingQuality = "high";
    context.drawImage(image, 0, 0, canvas.width, canvas.height);
    return canvas.toDataURL("image/png");
  } finally {
    URL.revokeObjectURL(url);
  }
}

export function AppearanceDialog({ open, onOpenChange }: { open: boolean; onOpenChange: (value: boolean) => void }) {
  const { t } = useTranslation();
  const { t: settings } = useTranslation("settings");
  const { appearance, setAppearance } = useTheme();
  const reading = useReading();
  const hasSettings = useSettingsStore((state) => state.settings != null);
  const enableLatex = useSettingsStore((state) => state.settings?.displaySetting?.enableLatexRendering ?? true);
  const chatScrollMode = useSettingsStore((state) => resolveChatScrollMode(state.settings?.displaySetting));
  const [savingLatex, setSavingLatex] = useState(false);
  const latexRequest = useRef(0);
  const [savingScrollMode, setSavingScrollMode] = useState(false);
  const scrollModeRequest = useRef(0);
  const [slot, setSlot] = useState<IconSlot>("tool/image");
  const [preview, setPreview] = useState<string>();
  const request = useRef(0);
  const picker = useRef<HTMLInputElement>(null);
  const apply = (changes: Partial<Appearance>) => {
    try {
      setAppearance({ ...appearance, ...changes });
      setPreview(undefined);
    } catch {
      toast.error(t("appearance.storage_error"));
    }
  };
  const setIcon = (src?: string) => {
    const replacements = { ...appearance.replacements };
    if (src) replacements[slot] = src;
    else delete replacements[slot];
    apply({ replacements });
  };
  return (
    <Dialog open={open} onOpenChange={(next) => {
      request.current++;
      setPreview(undefined);
      onOpenChange(next);
    }}>
      <DialogContent className="rk-appearance max-h-[85svh] overflow-y-auto sm:max-w-md" aria-describedby={undefined}
        onOpenAutoFocus={(event) => {
          event.preventDefault();
          document.querySelector<HTMLButtonElement>(".rk-appearance [aria-pressed=true]")?.focus();
        }}>
        <DialogHeader><DialogTitle>{t("appearance.title")}</DialogTitle></DialogHeader>
        {(["design", "icons"] as const).map((key) => (
          <div key={key} className="flex flex-wrap items-center justify-between gap-2 text-sm">
            <span>{t("appearance." + key)}</span>
            <div className="rk-segments inline-flex gap-1 p-0.5" role="group" aria-label={t("appearance." + key)}>
              {(key === "design" ? Object.keys(designIcons) : ["auto", ...iconPacks]).map((id) => (
                <Button key={id} size="sm" className="px-2" variant={appearance[key] === id ? "default" : "ghost"}
                  aria-pressed={appearance[key] === id} onClick={() => apply({ [key]: id })}>
                  {t("appearance." + id)}
                </Button>
              ))}
            </div>
          </div>
        ))}
        <label className="flex items-center justify-between text-sm">
          {t("appearance.amoled")}
          <Switch checked={appearance.amoled} onCheckedChange={(amoled) => apply({ amoled })} />
        </label>
        {hasSettings && (
          <div className="flex flex-wrap items-center justify-between gap-2 text-sm">
            <span>{t("appearance.chat_scroll_mode")}</span>
            <div className="rk-segments inline-flex gap-1 p-0.5" role="group" aria-label={t("appearance.chat_scroll_mode")}>
              {CHAT_SCROLL_MODES.map((mode) => (
                <Button
                  key={mode}
                  size="sm"
                  className="px-2"
                  disabled={savingScrollMode}
                  variant={chatScrollMode === mode ? "default" : "ghost"}
                  aria-pressed={chatScrollMode === mode}
                  onClick={async () => {
                    if (chatScrollMode === mode) return;
                    const store = useSettingsStore.getState();
                    const currentSettings = store.settings;
                    if (!currentSettings) return;
                    const previousMode = currentSettings.displaySetting?.chatScrollMode;
                    const previousAutoScroll = currentSettings.displaySetting?.enableAutoScroll;
                    const token = ++scrollModeRequest.current;
                    store.setSettings({
                      ...currentSettings,
                      displaySetting: {
                        ...currentSettings.displaySetting,
                        chatScrollMode: mode,
                        enableAutoScroll: mode === "FOLLOW_REPLY",
                      },
                    });
                    setSavingScrollMode(true);
                    try {
                      await api.post("settings/display/scroll-mode", { mode });
                    } catch {
                      if (token === scrollModeRequest.current) {
                        const latest = useSettingsStore.getState();
                        if (latest.settings) {
                          latest.setSettings({
                            ...latest.settings,
                            displaySetting: {
                              ...latest.settings.displaySetting,
                              chatScrollMode: previousMode,
                              enableAutoScroll: previousAutoScroll,
                            },
                          });
                        }
                      }
                      toast.error(t("appearance.chat_scroll_mode_save_error"));
                    } finally {
                      setSavingScrollMode(false);
                    }
                  }}
                >
                  {t(`appearance.chat_scroll_mode_${mode.toLowerCase()}`)}
                </Button>
              ))}
            </div>
          </div>
        )}
        {hasSettings && (
          <label className="flex items-center justify-between text-sm">
            {t("appearance.enable_latex")}
            <Switch
              checked={enableLatex}
              disabled={savingLatex}
              onCheckedChange={async (enabled) => {
                const store = useSettingsStore.getState();
                const currentSettings = store.settings;
                if (!currentSettings) return;
                const previous = currentSettings.displaySetting?.enableLatexRendering;
                const token = ++latexRequest.current;
                store.setSettings({
                  ...currentSettings,
                  displaySetting: {
                    ...currentSettings.displaySetting,
                    enableLatexRendering: enabled,
                  },
                });
                setSavingLatex(true);
                try {
                  await api.post("settings/display/latex", { enabled });
                } catch {
                  if (token === latexRequest.current) {
                    const latest = useSettingsStore.getState();
                    if (latest.settings) {
                      latest.setSettings({
                        ...latest.settings,
                        displaySetting: {
                          ...latest.settings.displaySetting,
                          enableLatexRendering: previous,
                        },
                      });
                    }
                  }
                  toast.error(t("appearance.latex_save_error"));
                } finally {
                  setSavingLatex(false);
                }
              }}
            />
          </label>
        )}
        {reading.library && (
          <Button variant="outline" className="h-auto justify-start py-2" onClick={() => {
            request.current++;
            setPreview(undefined);
            onOpenChange(false);
            reading.open({ scene: "edit" });
          }}>
            <BookOpen />{t("reading:title")}<ChevronRight className="ml-auto" />
          </Button>
        )}
        <div className="rk-composer flex items-center gap-3 rounded-lg p-3" aria-hidden>
          <AppearanceIcon slot="tool/image" className="size-6" />
          <AppearanceIcon slot="tool/plus" className="size-6" />
          <AppearanceIcon slot="tool/wand_sparkles" className="size-6" />
          <span className="ml-auto text-sm font-medium">RikkiHub</span>
        </div>
        <div className="flex items-center gap-3">
          {preview ? <img src={preview} className="size-8 object-contain" alt="" /> :
            <AppearanceIcon slot={slot} className="size-8 shrink-0" />}
          <div className="relative min-w-0 flex-1">
            <select className="w-full appearance-none rounded-md border bg-background p-2 pr-8 text-sm forced-colors:appearance-auto"
              aria-label={t("appearance.target")} value={slot}
              onChange={(event) => { request.current++; setSlot(event.target.value as IconSlot); setPreview(undefined); }}>
              <optgroup label={t("appearance.actions")}>
                {Object.keys(actionIcons).map((id) => <option key={id} value={id}>{t("appearance." + id.split("/")[1])}</option>)}
              </optgroup>
              <optgroup label={settings("nav.title")}>
                {Object.entries(settingIcons).map(([id, [label]]) => (
                  <option key={id} value={"settings/" + id}>{label.includes(":") ? t(label) : settings("nav." + label)}</option>
                ))}
              </optgroup>
            </select>
            <ChevronDown aria-hidden className="rk-disclosure pointer-events-none absolute top-1/2 right-2 size-4 -translate-y-1/2 forced-colors:hidden" />
          </div>
        </div>
        <input hidden type="file" accept="image/png,image/jpeg,image/webp" ref={picker}
          onChange={async (event) => {
            const file = event.target.files?.[0];
            if (!file) return;
            event.target.value = "";
            const token = ++request.current;
            try {
              const value = await readIcon(file);
              if (token === request.current) setPreview(value);
            } catch {
              if (token === request.current) toast.error(t("appearance.bad_image"));
            }
          }} />
        <div className="flex flex-wrap justify-end gap-2">
          {preview ? <>
            <Button variant="ghost" onClick={() => setPreview(undefined)}>{t("appearance.cancel")}</Button>
            <Button onClick={() => setIcon(preview)}>{t("appearance.apply")}</Button>
          </> : <>
            <Button variant="ghost" disabled={!appearance.replacements[slot]} onClick={() => setIcon()}>
              {t("appearance.reset")}
            </Button>
            <Button onClick={() => picker.current?.click()}>{t("appearance.change")}</Button>
          </>}
        </div>
      </DialogContent>
    </Dialog>
  );
}
