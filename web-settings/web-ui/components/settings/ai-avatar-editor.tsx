import * as React from "react";

import { ImagePlus, RotateCcw, Smile } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { AIIcon, BUILTIN_AI_ICON_KEYS } from "~/components/ui/ai-icon";
import { Button } from "~/components/ui/button";
import { Input } from "~/components/ui/input";
import { Popover, PopoverContent, PopoverTrigger } from "~/components/ui/popover";
import { reportSettingsError } from "@overlay/components/settings/settings-ui";
import { hasCapability } from "~/lib/runtime-capabilities";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { AIAvatar, ProviderModel, ProviderProfile } from "@overlay/types/settings";

const QUICK_EMOJIS = ["🤖", "✨", "🧠", "⚡", "🔥", "🌟", "🎯", "🛠️", "📚", "🎨", "🧪", "🚀"];
const MAX_AVATAR_EDGE = 512;
const CROP_VIEWPORT = 160;

export type PendingAvatarSelection =
  | { kind: "image"; blob: Blob; previewUrl: string }
  | { kind: "emoji"; value: string }
  | { kind: "icon"; value: string };

interface CropSession {
  file: File;
  objectUrl: string;
  naturalWidth: number;
  naturalHeight: number;
  zoom: number;
  offsetX: number;
  offsetY: number;
}

function clampCropOffset(
  naturalWidth: number,
  naturalHeight: number,
  zoom: number,
  offsetX: number,
  offsetY: number,
) {
  const baseScale = CROP_VIEWPORT / Math.min(naturalWidth, naturalHeight);
  const scaledW = naturalWidth * baseScale * zoom;
  const scaledH = naturalHeight * baseScale * zoom;
  const maxX = Math.max(0, (scaledW - CROP_VIEWPORT) / 2);
  const maxY = Math.max(0, (scaledH - CROP_VIEWPORT) / 2);
  return {
    offsetX: Math.min(maxX, Math.max(-maxX, offsetX)),
    offsetY: Math.min(maxY, Math.max(-maxY, offsetY)),
  };
}

async function renderCroppedPng(crop: CropSession): Promise<Blob> {
  const bitmap = await createImageBitmap(crop.file);
  try {
    const baseScale = CROP_VIEWPORT / Math.min(bitmap.width, bitmap.height);
    const totalScale = baseScale * crop.zoom;
    const srcSide = CROP_VIEWPORT / totalScale;
    const centerX = bitmap.width / 2 - crop.offsetX / totalScale;
    const centerY = bitmap.height / 2 - crop.offsetY / totalScale;
    const sx = Math.max(0, Math.min(bitmap.width - srcSide, centerX - srcSide / 2));
    const sy = Math.max(0, Math.min(bitmap.height - srcSide, centerY - srcSide / 2));
    const target = Math.max(1, Math.min(Math.round(srcSide), MAX_AVATAR_EDGE));

    const canvas = document.createElement("canvas");
    canvas.width = target;
    canvas.height = target;
    const ctx = canvas.getContext("2d");
    if (!ctx) throw new Error("Canvas unavailable");
    ctx.drawImage(bitmap, sx, sy, srcSide, srcSide, 0, 0, target, target);
    const blob = await new Promise<Blob | null>((resolve) =>
      canvas.toBlob((out) => resolve(out), "image/png"),
    );
    if (!blob) throw new Error("Failed to encode PNG");
    return blob;
  } finally {
    bitmap.close();
  }
}

export async function submitPendingModelAvatar(
  providerId: string,
  modelId: string,
  pending: PendingAvatarSelection,
): Promise<ProviderModel> {
  const url = `providers/${providerId}/models/${modelId}/avatar`;
  if (pending.kind === "image") {
    const form = new FormData();
    form.append("file", pending.blob, "ai-avatar.png");
    return api.putMultipart<ProviderModel>(url, form);
  }
  return api.put<ProviderModel>(url, { kind: pending.kind, value: pending.value });
}

export interface AIAvatarEditorProps {
  name: string;
  mode: "provider" | "model";
  avatar?: AIAvatar | null;
  providerAvatar?: AIAvatar | null;
  /** Committed server target. Omit for unsaved new model draft mode. */
  providerId: string;
  modelId?: string;
  /** Draft mode for unsaved new models. */
  pending?: PendingAvatarSelection | null;
  onPendingChange?: (next: PendingAvatarSelection | null) => void;
  onUpdated?: (updated: ProviderProfile | ProviderModel) => void;
  compact?: boolean;
}

export function AIAvatarEditor({
  name,
  mode,
  avatar,
  providerAvatar,
  providerId,
  modelId,
  pending,
  onPendingChange,
  onUpdated,
  compact = false,
}: AIAvatarEditorProps) {
  const { t } = useTranslation("settings");
  const settings = useSettingsStore((state) => state.settings);
  const canEdit = hasCapability(settings, "providerAvatars");
  const isDraftMode = mode === "model" && !modelId;

  const [open, setOpen] = React.useState(false);
  const [busy, setBusy] = React.useState(false);
  const [emojiInput, setEmojiInput] = React.useState("");
  const [iconQuery, setIconQuery] = React.useState("");
  const [imageMissing, setImageMissing] = React.useState(false);
  const [crop, setCrop] = React.useState<CropSession | null>(null);
  const dragOriginRef = React.useRef<{ x: number; y: number; offsetX: number; offsetY: number } | null>(null);
  const fileInputRef = React.useRef<HTMLInputElement>(null);

  const clearCrop = React.useCallback(() => {
    setCrop((prev) => {
      if (prev) URL.revokeObjectURL(prev.objectUrl);
      return null;
    });
  }, []);

  React.useEffect(() => clearCrop, [clearCrop]);

  const effectiveAvatar: AIAvatar | null | undefined = isDraftMode && pending
    ? pending.kind === "image"
      ? null
      : { kind: pending.kind, value: pending.value }
    : avatar;

  React.useEffect(() => {
    if (open) {
      setEmojiInput(effectiveAvatar?.kind === "emoji" ? effectiveAvatar.value : "");
      setIconQuery("");
    } else {
      clearCrop();
    }
  }, [open, effectiveAvatar?.kind, effectiveAvatar?.value, clearCrop]);

  const filteredIcons = React.useMemo(() => {
    const needle = iconQuery.trim().toLowerCase();
    if (!needle) return BUILTIN_AI_ICON_KEYS;
    return BUILTIN_AI_ICON_KEYS.filter((key) => key.toLowerCase().includes(needle));
  }, [iconQuery]);

  const endpoint = mode === "provider"
    ? `providers/${providerId}/avatar`
    : `providers/${providerId}/models/${modelId}/avatar`;

  const applyServerResult = React.useCallback(
    (saved: ProviderProfile | ProviderModel) => {
      useSettingsStore.setState((state) => {
        if (!state.settings) return {};
        return {
          settings: {
            ...state.settings,
            providers: state.settings.providers.map((item) => {
              if (item.id !== providerId) return item;
              if (mode === "provider") return saved as ProviderProfile;
              return {
                ...item,
                models: item.models.map((m) => (m.id === modelId ? (saved as ProviderModel) : m)),
              };
            }),
          },
        };
      });
      onUpdated?.(saved);
    },
    [mode, modelId, onUpdated, providerId],
  );

  const commitJson = async (kind: "emoji" | "icon", value: string) => {
    const trimmed = value.trim();
    if (!trimmed || busy) return;
    if (isDraftMode) {
      if (pending?.kind === "image") URL.revokeObjectURL(pending.previewUrl);
      onPendingChange?.({ kind, value: trimmed });
      setOpen(false);
      return;
    }
    setBusy(true);
    try {
      const saved = await api.put<ProviderProfile | ProviderModel>(endpoint, { kind, value: trimmed });
      applyServerResult(saved);
      toast.success(t("common.saved"));
      setOpen(false);
    } catch (error) {
      reportSettingsError(error, t("providers.avatar.save_failed"));
    } finally {
      setBusy(false);
    }
  };

  const commitReset = async () => {
    if (busy) return;
    if (isDraftMode) {
      if (pending?.kind === "image") URL.revokeObjectURL(pending.previewUrl);
      onPendingChange?.(null);
      setOpen(false);
      return;
    }
    setBusy(true);
    try {
      const saved = await api.delete<ProviderProfile | ProviderModel>(endpoint);
      applyServerResult(saved);
      toast.success(t("common.saved"));
      setOpen(false);
    } catch (error) {
      reportSettingsError(error, t("providers.avatar.save_failed"));
    } finally {
      setBusy(false);
    }
  };

  const handleFileChange = async (event: React.ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0];
    event.target.value = "";
    if (!file || busy) return;
    try {
      const bitmap = await createImageBitmap(file);
      const naturalWidth = bitmap.width;
      const naturalHeight = bitmap.height;
      bitmap.close();
      if (naturalWidth <= 0 || naturalHeight <= 0) {
        throw new Error("Invalid image dimensions");
      }
      const objectUrl = URL.createObjectURL(file);
      setCrop((prev) => {
        if (prev) URL.revokeObjectURL(prev.objectUrl);
        return {
          file,
          objectUrl,
          naturalWidth,
          naturalHeight,
          zoom: 1,
          offsetX: 0,
          offsetY: 0,
        };
      });
    } catch (error) {
      reportSettingsError(error, t("providers.avatar.save_failed"));
    }
  };

  const confirmCrop = async () => {
    if (!crop || busy) return;
    setBusy(true);
    try {
      const pngBlob = await renderCroppedPng(crop);
      if (isDraftMode) {
        if (pending?.kind === "image") URL.revokeObjectURL(pending.previewUrl);
        onPendingChange?.({ kind: "image", blob: pngBlob, previewUrl: URL.createObjectURL(pngBlob) });
        clearCrop();
        setOpen(false);
        return;
      }
      const form = new FormData();
      form.append("file", pngBlob, "ai-avatar.png");
      const saved = await api.putMultipart<ProviderProfile | ProviderModel>(endpoint, form);
      applyServerResult(saved);
      toast.success(t("common.saved"));
      clearCrop();
      setOpen(false);
    } catch (error) {
      reportSettingsError(error, t("providers.avatar.save_failed"));
    } finally {
      setBusy(false);
    }
  };

  const hasCustom = isDraftMode ? pending != null : avatar != null;

  const previewNode = isDraftMode && pending?.kind === "image" ? (
    <span
      className="inline-flex shrink-0 items-center justify-center overflow-hidden rounded-full bg-secondary"
      style={{ width: compact ? 28 : 36, height: compact ? 28 : 36 }}
    >
      <img src={pending.previewUrl} alt={name} className="h-full w-full object-cover" />
    </span>
  ) : (
    <AIIcon
      name={name}
      avatar={effectiveAvatar}
      providerAvatar={mode === "model" ? providerAvatar : undefined}
      mode={mode}
      size={compact ? 28 : 36}
      onPrimaryImageStatus={setImageMissing}
    />
  );

  if (!canEdit) {
    return (
      <div className="inline-flex items-center gap-2">
        {previewNode}
        {imageMissing ? (
          <span className="text-xs text-destructive">{t("providers.avatar.missing_image")}</span>
        ) : null}
      </div>
    );
  }

  return (
    <Popover open={open} onOpenChange={setOpen}>
      <PopoverTrigger asChild>
        {compact ? (
          <button
            type="button"
            className="inline-flex items-center gap-1.5 rounded-full p-0.5 transition hover:ring-2 hover:ring-primary/40"
            title={t("providers.avatar.title")}
            aria-label={t("providers.avatar.title")}
          >
            {previewNode}
          </button>
        ) : (
          <button
            type="button"
            className="flex w-full items-center gap-3 rounded-lg border bg-muted/20 px-3 py-2 text-left transition hover:bg-muted/40"
          >
            {previewNode}
            <div className="min-w-0 flex-1">
              <div className="truncate text-sm font-medium">{t("providers.avatar.title")}</div>
              <div className={cn("truncate text-xs", imageMissing ? "text-destructive" : "text-muted-foreground")}>
                {imageMissing
                  ? t("providers.avatar.missing_image")
                  : hasCustom
                    ? t("providers.avatar.customized")
                    : t("providers.avatar.default_auto")}
              </div>
            </div>
            <span className="text-xs text-primary">{t("providers.avatar.change")}</span>
          </button>
        )}
      </PopoverTrigger>
      <PopoverContent align="start" className="w-[min(92vw,21rem)] space-y-3 p-3">
        {crop ? (
          <div className="space-y-3">
            <div className="text-sm font-medium">{t("providers.avatar.crop_hint")}</div>
            <div className="flex justify-center">
              <div
                className="relative cursor-grab overflow-hidden rounded-full border-2 border-primary/50 bg-muted select-none active:cursor-grabbing touch-none"
                style={{ width: CROP_VIEWPORT, height: CROP_VIEWPORT }}
                onPointerDown={(event) => {
                  event.currentTarget.setPointerCapture(event.pointerId);
                  dragOriginRef.current = {
                    x: event.clientX,
                    y: event.clientY,
                    offsetX: crop.offsetX,
                    offsetY: crop.offsetY,
                  };
                }}
                onPointerMove={(event) => {
                  const origin = dragOriginRef.current;
                  if (!origin) return;
                  const clamped = clampCropOffset(
                    crop.naturalWidth,
                    crop.naturalHeight,
                    crop.zoom,
                    origin.offsetX + (event.clientX - origin.x),
                    origin.offsetY + (event.clientY - origin.y),
                  );
                  setCrop((prev) => (prev ? { ...prev, ...clamped } : null));
                }}
                onPointerUp={() => {
                  dragOriginRef.current = null;
                }}
                onPointerCancel={() => {
                  dragOriginRef.current = null;
                }}
              >
                {(() => {
                  const baseScale = CROP_VIEWPORT / Math.min(crop.naturalWidth, crop.naturalHeight);
                  const w = crop.naturalWidth * baseScale * crop.zoom;
                  const h = crop.naturalHeight * baseScale * crop.zoom;
                  return (
                    <img
                      src={crop.objectUrl}
                      alt={name}
                      draggable={false}
                      className="pointer-events-none max-w-none"
                      style={{
                        position: "absolute",
                        left: "50%",
                        top: "50%",
                        width: w,
                        height: h,
                        transform: `translate(calc(-50% + ${crop.offsetX}px), calc(-50% + ${crop.offsetY}px))`,
                      }}
                    />
                  );
                })()}
              </div>
            </div>
            <label className="flex items-center gap-2 text-xs text-muted-foreground">
              <span>{t("providers.avatar.zoom")}</span>
              <input
                type="range"
                min={1}
                max={3}
                step={0.05}
                value={crop.zoom}
                disabled={busy}
                className="flex-1 accent-primary"
                onChange={(event) => {
                  const nextZoom = Number(event.target.value);
                  setCrop((prev) => {
                    if (!prev) return null;
                    const clamped = clampCropOffset(
                      prev.naturalWidth,
                      prev.naturalHeight,
                      nextZoom,
                      prev.offsetX,
                      prev.offsetY,
                    );
                    return { ...prev, zoom: nextZoom, ...clamped };
                  });
                }}
              />
            </label>
            <div className="flex justify-end gap-2">
              <Button type="button" size="sm" variant="ghost" disabled={busy} onClick={clearCrop}>
                {t("providers.avatar.cancel_crop")}
              </Button>
              <Button type="button" size="sm" disabled={busy} onClick={() => void confirmCrop()}>
                {t("providers.avatar.confirm_crop")}
              </Button>
            </div>
          </div>
        ) : (
          <>
            <div className="flex items-center justify-between gap-2">
              <div className="flex min-w-0 items-center gap-2">
                {previewNode}
                <div className="min-w-0">
                  <div className="truncate text-sm font-medium">{t("providers.avatar.title")}</div>
                  {imageMissing ? (
                    <div className="truncate text-xs text-destructive">{t("providers.avatar.missing_image")}</div>
                  ) : null}
                </div>
              </div>
              {hasCustom ? (
                <Button type="button" size="sm" variant="ghost" disabled={busy} onClick={() => void commitReset()}>
                  <RotateCcw className="size-3.5" />
                  {t("providers.avatar.reset")}
                </Button>
              ) : null}
            </div>

            <input
              ref={fileInputRef}
              type="file"
              accept="image/png,image/jpeg,image/webp,image/heic,image/heif,image/avif"
              className="hidden"
              onChange={(event) => void handleFileChange(event)}
            />

            <div className="flex items-center gap-2">
              <Button
                type="button"
                size="sm"
                variant="secondary"
                disabled={busy}
                onClick={() => fileInputRef.current?.click()}
              >
                <ImagePlus className="size-3.5" />
                {t("providers.avatar.choose_image")}
              </Button>
              <div className="flex min-w-0 flex-1 items-center gap-1">
                <Input
                  value={emojiInput}
                  onChange={(event) => setEmojiInput(event.target.value.slice(0, 32))}
                  placeholder={t("providers.avatar.emoji_placeholder")}
                  className="h-8 text-xs"
                  disabled={busy}
                />
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={busy || !emojiInput.trim()}
                  onClick={() => void commitJson("emoji", emojiInput)}
                >
                  <Smile className="size-3.5" />
                </Button>
              </div>
            </div>

            <div className="flex flex-wrap gap-1.5">
              {QUICK_EMOJIS.map((emoji) => (
                <button
                  key={emoji}
                  type="button"
                  disabled={busy}
                  className={cn(
                    "inline-flex size-7 items-center justify-center rounded-full border text-sm transition hover:bg-accent",
                    effectiveAvatar?.kind === "emoji" && effectiveAvatar.value === emoji && "border-primary bg-primary/10",
                  )}
                  onClick={() => void commitJson("emoji", emoji)}
                >
                  {emoji}
                </button>
              ))}
            </div>

            <div className="space-y-2">
              <Input
                value={iconQuery}
                onChange={(event) => setIconQuery(event.target.value)}
                placeholder={t("providers.avatar.search_icons")}
                className="h-8 text-xs"
                disabled={busy}
              />
              <div className="grid max-h-40 grid-cols-7 gap-1.5 overflow-y-auto pr-1">
                {filteredIcons.map((iconKey) => {
                  const selected = effectiveAvatar?.kind === "icon" && effectiveAvatar.value === iconKey;
                  return (
                    <button
                      key={iconKey}
                      type="button"
                      disabled={busy}
                      title={iconKey.replace(/\.(svg|png)$/, "")}
                      className={cn(
                        "inline-flex size-9 items-center justify-center rounded-md border bg-muted/30 transition hover:bg-accent",
                        selected && "border-primary bg-primary/15",
                      )}
                      onClick={() => void commitJson("icon", iconKey)}
                    >
                      <img
                        src={`/api/ai-icon?key=${encodeURIComponent(iconKey)}&fallback=none`}
                        alt={iconKey}
                        className="size-5 object-contain"
                        loading="lazy"
                      />
                    </button>
                  );
                })}
              </div>
            </div>
          </>
        )}
      </PopoverContent>
    </Popover>
  );
}
