import * as React from "react";

import Logo from "~/components/logo";
import { cn } from "~/lib/utils";

export interface AIIconProps {
  name: string | undefined;
  size?: number;
  loading?: boolean;
  className?: string;
  imageClassName?: string;
}

export function AIIcon({
  name,
  size = 24,
  loading = false,
  className,
  imageClassName,
}: AIIconProps) {
  const normalizedName = name?.trim() || undefined;
  const src = normalizedName
    ? `/api/ai-icon?name=${encodeURIComponent(normalizedName)}&fallback=none`
    : undefined;
  const [loadFailed, setLoadFailed] = React.useState(false);

  React.useEffect(() => {
    setLoadFailed(false);
  }, [src]);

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
      {!src || loadFailed ? (
        <Logo className="size-[78%]" stroke="currentColor" strokeWidth="18" strokeLinejoin="round" aria-hidden />
      ) : (
        <img
          src={src}
          alt={normalizedName}
          className={cn("h-[72%] w-[72%] object-contain", imageClassName)}
          loading="lazy"
          decoding="async"
          onError={() => {
            setLoadFailed(true);
          }}
        />
      )}
    </span>
  );
}
