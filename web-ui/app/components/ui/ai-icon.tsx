import * as React from "react";

import Logo from "~/components/logo";
import { cn } from "~/lib/utils";
import type { AIAvatar } from "@overlay/types/settings";

export const DEDICATED_AVATAR_PATH_REGEX =
  /^upload\/ai-avatar-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.png$/;

export const BUILTIN_AI_ICON_KEYS: readonly string[] = [
  "openai.svg",
  "claude-color.svg",
  "anthropic.svg",
  "gemini-color.svg",
  "google-color.svg",
  "gemma-color.svg",
  "deepseek-color.svg",
  "qwen-color.svg",
  "alibabacloud-color.svg",
  "doubao-color.svg",
  "bytedance-color.svg",
  "zhipu-color.svg",
  "kimi-color.svg",
  "moonshot.svg",
  "xai.svg",
  "grok.svg",
  "meta-color.svg",
  "mistral-color.svg",
  "hunyuan-color.svg",
  "minimax-color.svg",
  "stepfun-color.svg",
  "internlm-color.svg",
  "cohere-color.svg",
  "perplexity-color.svg",
  "nvidia-color.svg",
  "sensenova-color.svg",
  "thinkingmachines.svg",
  "ling.png",
  "xiaomimimo.svg",
  "longcat-color.svg",
  "openrouter.svg",
  "siliconflow.svg",
  "ollama.svg",
  "github.svg",
  "cloudflare-color.svg",
  "cerebras-color.svg",
  "groq.svg",
  "vercel.svg",
  "ppio-color.svg",
  "302ai.svg",
  "tokenpony.svg",
  "juhenext.png",
  "codex.svg",
  "devin.svg",
  "rikkihub.svg",
  "tavern.png",
  "elevenlabs.svg",
  "fish-audio.svg",
  "anysearch-color.svg",
  "bing.png",
  "brave.svg",
  "exa.png",
  "firecrawl.svg",
  "jina.svg",
  "linkup.png",
  "metaso.svg",
  "searxng.svg",
  "tavily.png",
] as const;

const BUILTIN_AI_ICON_SET = new Set<string>(BUILTIN_AI_ICON_KEYS);

/**
 * 严格校验专用头像相对路径并拼接站内受保护路径，绝不经由允许外链/data URL 的 resolveFileUrl。
 */
export function dedicatedAvatarImageUrl(avatar?: AIAvatar | null): string | null {
  if (!avatar || avatar.kind !== "image") return null;
  if (!DEDICATED_AVATAR_PATH_REGEX.test(avatar.value)) return null;
  return `/api/files/path/${avatar.value}`;
}

export function validAvatarEmoji(avatar?: AIAvatar | null): string | null {
  if (!avatar || avatar.kind !== "emoji") return null;
  const trimmed = avatar.value.trim();
  if (!trimmed || trimmed.length > 32) return null;
  return trimmed;
}

export function validBuiltinIconKey(avatar?: AIAvatar | null): string | null {
  if (!avatar || avatar.kind !== "icon") return null;
  const trimmed = avatar.value.trim();
  return BUILTIN_AI_ICON_SET.has(trimmed) ? trimmed : null;
}

type AvatarStep =
  | { type: "image"; src: string; isCustomImage: boolean }
  | { type: "emoji"; emoji: string }
  | { type: "icon"; src: string };

function avatarToStep(avatar?: AIAvatar | null): AvatarStep | null {
  const imgUrl = dedicatedAvatarImageUrl(avatar);
  if (imgUrl) return { type: "image", src: imgUrl, isCustomImage: true };
  const emoji = validAvatarEmoji(avatar);
  if (emoji) return { type: "emoji", emoji };
  const iconKey = validBuiltinIconKey(avatar);
  if (iconKey) {
    return {
      type: "icon",
      src: `/api/ai-icon?key=${encodeURIComponent(iconKey)}&fallback=none`,
    };
  }
  return null;
}

export interface AIIconProps {
  name: string | undefined;
  avatar?: AIAvatar | null;
  providerAvatar?: AIAvatar | null;
  mode?: "model" | "provider";
  size?: number;
  loading?: boolean;
  className?: string;
  imageClassName?: string;
  onPrimaryImageStatus?: (missing: boolean) => void;
}

export function AIIcon({
  name,
  avatar,
  providerAvatar,
  mode = "model",
  size = 24,
  loading = false,
  className,
  imageClassName,
  onPrimaryImageStatus,
}: AIIconProps) {
  const normalizedName = name?.trim() || undefined;
  const steps = React.useMemo<AvatarStep[]>(() => {
    const chain: AvatarStep[] = [];
    const primary = avatarToStep(avatar);
    if (primary) chain.push(primary);
    if (normalizedName) {
      chain.push({
        type: "icon",
        src: `/api/ai-icon?name=${encodeURIComponent(normalizedName)}&fallback=none`,
      });
    }
    if (mode === "model") {
      const fallbackProvider = avatarToStep(providerAvatar);
      if (fallbackProvider) chain.push(fallbackProvider);
    }
    return chain;
  }, [avatar?.kind, avatar?.value, mode, normalizedName, providerAvatar?.kind, providerAvatar?.value]);

  const chainKey = React.useMemo(
    () => steps.map((step) => (step.type === "emoji" ? `e:${step.emoji}` : `${step.type}:${step.src}`)).join("|"),
    [steps],
  );

  const [stepIndex, setStepIndex] = React.useState(0);

  React.useEffect(() => {
    setStepIndex(0);
    if (avatar?.kind !== "image") {
      onPrimaryImageStatus?.(false);
    }
  }, [chainKey, avatar?.kind, onPrimaryImageStatus]);

  const current = steps[stepIndex];

  return (
    <span
      className={cn(
        "inline-flex shrink-0 items-center justify-center overflow-hidden rounded-full bg-secondary",
        loading && "animate-pulse",
        className,
      )}
      style={{ width: size, height: size }}
      aria-label={normalizedName}
      aria-hidden={!normalizedName || undefined}
      title={normalizedName}
    >
      {!current ? (
        <Logo className="size-[78%]" stroke="currentColor" strokeWidth="18" strokeLinejoin="round" aria-hidden />
      ) : current.type === "emoji" ? (
        <span
          className="leading-none select-none"
          style={{ fontSize: Math.max(10, Math.round(size * 0.62)) }}
          aria-hidden
        >
          {current.emoji}
        </span>
      ) : (
        <img
          key={current.src}
          src={current.src}
          alt={normalizedName ?? ""}
          className={cn(
            current.type === "image"
              ? "h-full w-full object-cover"
              : cn("h-[72%] w-[72%] object-contain", imageClassName),
          )}
          loading="lazy"
          decoding="async"
          onLoad={() => {
            if (stepIndex === 0 && current.type === "image" && current.isCustomImage) {
              onPrimaryImageStatus?.(false);
            }
          }}
          onError={() => {
            if (stepIndex === 0 && current.type === "image" && current.isCustomImage) {
              onPrimaryImageStatus?.(true);
            }
            setStepIndex((idx) => (idx === stepIndex ? idx + 1 : idx));
          }}
        />
      )}
    </span>
  );
}
