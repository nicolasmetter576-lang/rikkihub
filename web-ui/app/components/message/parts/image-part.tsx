import * as React from "react";
import { Download, ExternalLink, ImageOff, LoaderCircle } from "lucide-react";
import { useTranslation } from "react-i18next";

import { getImageStage, isEmptyImageDataUrl, resolveFileUrl } from "~/lib/files";
import { cn } from "~/lib/utils";

export interface ImagePartProps {
  url: string;
  metadata?: Record<string, unknown> | null;
}

export type ImageLoadStatus = "loading" | "loaded" | "error";

export interface ImageLoadState {
  src: string;
  status: ImageLoadStatus;
}

export function getEffectiveImageLoadStatus(
  state: ImageLoadState,
  resolvedSrc: string,
): ImageLoadStatus {
  return state.src === resolvedSrc ? state.status : "loading";
}

export function applyImageLoadEvent(
  state: ImageLoadState,
  latestSrc: string,
  targetSrc: string,
  nextStatus: "loaded" | "error",
  eventSrc?: string | null,
): ImageLoadState {
  if (latestSrc !== targetSrc) return state;
  if (eventSrc != null && eventSrc !== targetSrc) return state;
  if (state.src === targetSrc && state.status === nextStatus) return state;
  return { src: targetSrc, status: nextStatus };
}

function getDownloadFilename(resolvedSrc: string): string {
  const dataMatch = resolvedSrc.match(/^data:image\/([a-z0-9.+-]+)[;,]/i);
  if (dataMatch?.[1]) {
    const rawExt = dataMatch[1].toLowerCase().replace(/^jpeg$/, "jpg").replace(/\+.*$/, "");
    return `image.${rawExt || "png"}`;
  }
  const clean = resolvedSrc.split(/[?#]/, 1)[0] ?? "";
  const lastSegment = clean.split("/").pop()?.trim();
  if (lastSegment && /\.[a-z0-9]{1,8}$/i.test(lastSegment)) {
    return lastSegment;
  }
  return "image.png";
}

export function ImagePart({ url, metadata }: ImagePartProps) {
  const { t } = useTranslation("message");
  const stage = getImageStage(metadata);
  const emptyData = isEmptyImageDataUrl(url);
  const isPending = stage === "pending" || emptyData;
  const isPreview = !isPending && stage === "preview";
  const resolvedSrc = isPending ? "" : resolveFileUrl(url.trim());

  const [loadState, setLoadState] = React.useState<ImageLoadState>({
    src: resolvedSrc,
    status: "loading",
  });
  const latestSrcRef = React.useRef(resolvedSrc);
  latestSrcRef.current = resolvedSrc;
  const imgRef = React.useRef<HTMLImageElement | null>(null);

  const status = getEffectiveImageLoadStatus(loadState, resolvedSrc);
  const loaded = status === "loaded";
  const error = status === "error";

  React.useEffect(() => {
    const img = imgRef.current;
    if (!img || !resolvedSrc || isPending) return;
    if (img.getAttribute("src") === resolvedSrc && img.complete && img.naturalWidth > 0) {
      setLoadState((prev) => applyImageLoadEvent(prev, latestSrcRef.current, resolvedSrc, "loaded"));
    }
  }, [resolvedSrc, isPending]);

  const handleLoad = React.useCallback(
    (event?: React.SyntheticEvent<HTMLImageElement>) => {
      const eventSrc = event?.currentTarget?.getAttribute?.("src");
      setLoadState((prev) =>
        applyImageLoadEvent(prev, latestSrcRef.current, resolvedSrc, "loaded", eventSrc),
      );
    },
    [resolvedSrc],
  );

  const handleError = React.useCallback(
    (event?: React.SyntheticEvent<HTMLImageElement>) => {
      const eventSrc = event?.currentTarget?.getAttribute?.("src");
      setLoadState((prev) =>
        applyImageLoadEvent(prev, latestSrcRef.current, resolvedSrc, "error", eventSrc),
      );
    },
    [resolvedSrc],
  );

  const isFinalImage = !isPending && !isPreview && !error;
  const canOpenOriginal = isFinalImage && !resolvedSrc.startsWith("data:");

  return (
    <div className="relative my-2 w-full max-w-md min-w-0">
      {isPending ? (
        <div
          className="flex h-36 w-full items-center justify-center gap-2 rounded-md border border-muted bg-muted/30 px-3 text-sm text-muted-foreground"
          role="status"
          data-image-stage="pending"
        >
          <LoaderCircle className="size-4 shrink-0 animate-spin" />
          <span>{t("image.generating")}</span>
        </div>
      ) : error ? (
        <div
          className="flex items-center gap-2 rounded-md border border-destructive/50 bg-destructive/10 px-3 py-2 text-sm text-destructive"
          role="alert"
        >
          <ImageOff className="h-4 w-4 shrink-0" />
          <span>{t("image.failed_to_load")}</span>
        </div>
      ) : (
        <>
          <div className="relative max-w-full">
            {!loaded && (
              <div className="flex h-48 w-full items-center justify-center rounded-md border border-muted bg-muted/30 px-3">
                <div className="text-sm text-muted-foreground">{t("image.loading")}</div>
              </div>
            )}
            <img
              ref={imgRef}
              src={resolvedSrc}
              alt={t("image.attachment_alt")}
              data-image-stage={isPreview ? "preview" : "final"}
              className={cn(
                "max-w-full rounded-md border border-muted object-contain",
                loaded ? "block" : "hidden",
              )}
              onLoad={handleLoad}
              onError={handleError}
              style={{ maxHeight: "500px", width: "auto" }}
            />
            {isPreview && (
              <span
                data-image-preview-badge=""
                className="pointer-events-none absolute top-2 left-2 rounded border border-border/60 bg-background/85 px-1.5 py-0.5 text-[11px] font-medium text-foreground shadow-xs backdrop-blur-xs"
              >
                {t("image.preview")}
              </span>
            )}
          </div>
          {isFinalImage && (
            <div className="mt-1.5 flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted-foreground">
              {canOpenOriginal && (
                <a
                  href={resolvedSrc}
                  target="_blank"
                  rel="noopener noreferrer"
                  className="inline-flex items-center gap-1 hover:text-foreground hover:underline"
                >
                  <ExternalLink className="size-3.5 shrink-0" />
                  <span>{t("image.open_original")}</span>
                </a>
              )}
              <a
                href={resolvedSrc}
                download={getDownloadFilename(resolvedSrc)}
                className="inline-flex items-center gap-1 hover:text-foreground hover:underline"
              >
                <Download className="size-3.5 shrink-0" />
                <span>{t("image.download")}</span>
              </a>
            </div>
          )}
        </>
      )}
    </div>
  );
}
