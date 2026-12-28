import * as React from "react";
import { createPortal } from "react-dom";
import { Drawer as VaulDrawer } from "vaul";
import { X } from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { Button } from "~/components/ui/button";
import { cn } from "~/lib/utils";
import { useDistillMediaQuery } from "@overlay/lib/distill-state";

/**
 * Ensures solid primary buttons stay crisp `--primary-foreground` even inside `.rk-tool-bar`
 * where unlayered `color: inherit` would otherwise turn dark-green buttons into black text.
 */
export const PRIMARY_BTN_CLASS = "bg-primary text-[var(--primary-foreground)]! hover:bg-primary/90";

/** Touch-friendly targets (>= 40px on narrow/touch viewports, compact on desktop). */
export const TOUCH_BTN_CLASS = "min-h-10 sm:min-h-8";
export const TOUCH_ICON_CLASS = "min-h-10 min-w-10 sm:min-h-8 sm:min-w-8";

export function FurnaceGlyph({ className }: { className?: string }) {
  return (
    <svg
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth={1.6}
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      className={cn("size-4 shrink-0", className)}
    >
      <path d="M9 9.75c-.5-.6-.75-1.35-.75-2.15 0-1.7 1.2-2.35 1.65-3.6.7.45 1.1 1 1.25 1.75.6-1.1.75-2.35.35-3.75 2.3 1 4.25 3.1 4.25 5.6 0 .8-.25 1.55-.75 2.15M4 9.75h16M5.6 9.75C4.1 14.8 6.2 18.25 12 18.25s7.9-3.45 6.4-8.5M5 14.25C3.2 14.25 2 13.3 2 12c0-1.1.75-1.85 1.95-2M19 14.25c1.8 0 3-.95 3-2.25 0-1.1-.75-1.85-1.95-2M7.5 17.25 6.5 21.75M16.5 17.25l1 4.5M12 18.25v3.5" />
    </svg>
  );
}

/**
 * Soft-tinted segmented bar:
 * - Uses soft `primary` tint on the active option (no solid `bg-primary`, no underline)
 *   so each screen keeps at most one solid primary action button.
 * - Keeps >= 40px touch target on narrow screens.
 */
export function DistillSegmented<T extends string>({
  value,
  onChange,
  options,
  className,
  ariaLabel,
  disabled = false,
}: {
  value: T;
  onChange: (value: T) => void;
  options: readonly { value: T; label: string; disabled?: boolean }[];
  className?: string;
  ariaLabel?: string;
  disabled?: boolean;
}) {
  return (
    <div
      role="group"
      aria-label={ariaLabel}
      className={cn(
        "inline-flex max-w-full flex-wrap items-center gap-0.5 rounded-lg bg-muted p-0.5",
        className,
      )}
    >
      {options.map((option) => {
        const active = value === option.value;
        const optDisabled = disabled || option.disabled;
        return (
          <button
            key={option.value}
            type="button"
            disabled={optDisabled}
            aria-pressed={active}
            onClick={() => onChange(option.value)}
            className={cn(
              "inline-flex min-h-10 items-center justify-center rounded-md px-2.5 py-1 text-xs font-medium transition-colors sm:min-h-8 sm:px-3 sm:text-sm",
              "focus-visible:outline-2 focus-visible:outline-ring disabled:opacity-50",
              active
                ? "bg-primary/15 text-primary shadow-2xs dark:bg-primary/25 dark:text-foreground"
                : "text-muted-foreground hover:text-foreground",
            )}
          >
            {option.label}
          </button>
        );
      })}
    </div>
  );
}

/**
 * Action button that stays clickable when logically blocked:
 * - While `busy` (network in-flight), uses native `disabled` to prevent duplicate requests.
 * - While `blockedReason` is set, renders visually dimmed with `aria-disabled="true"` and
 *   surfaces `blockedReason` via toast (plus optional `onBlocked` focus/scroll handler) when clicked.
 */
export function BlockedActionButton({
  blockedReason,
  onBlocked,
  busy = false,
  onClick,
  className,
  variant = "default",
  children,
  ...rest
}: Omit<React.ComponentProps<typeof Button>, "disabled"> & {
  blockedReason?: string | null;
  onBlocked?: () => void;
  busy?: boolean;
}) {
  const isBlocked = !busy && Boolean(blockedReason);
  return (
    <Button
      {...rest}
      variant={variant}
      disabled={busy}
      aria-disabled={isBlocked || undefined}
      onClick={(event) => {
        if (busy) return;
        if (isBlocked) {
          event.preventDefault();
          if (blockedReason) toast.info(blockedReason);
          onBlocked?.();
          return;
        }
        onClick?.(event);
      }}
      className={cn(
        variant === "default" && PRIMARY_BTN_CLASS,
        TOUCH_BTN_CLASS,
        isBlocked && "opacity-50 hover:opacity-60",
        className,
      )}
    >
      {children}
    </Button>
  );
}

const DESKTOP_WIDTH_CLASS: Record<"sm" | "md" | "lg" | "xl", string> = {
  sm: "w-[min(420px,92vw)]",
  md: "w-[min(520px,92vw)]",
  lg: "w-[min(680px,94vw)]",
  xl: "w-[min(860px,95vw)]",
};

const DRAWER_SNAP_HALF = 0.58;
const DRAWER_SNAP_FULL = 0.94;
const DRAWER_SNAP_POINTS: (number | string)[] = [DRAWER_SNAP_HALF, DRAWER_SNAP_FULL];

export interface DistillSideSheetProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  title: React.ReactNode;
  description?: React.ReactNode;
  headerActions?: React.ReactNode;
  footer?: React.ReactNode;
  size?: "sm" | "md" | "lg" | "xl";
  /** Disable close while an irreversible mutation is in flight. */
  dismissDisabled?: boolean;
  /** Optional `data-testid` on the panel container. */
  testId?: string;
  className?: string;
  children: React.ReactNode;
}

/**
 * Responsive non-blocking right side panel on wide viewports (>= 768px) and
 * adjustable two-zone bottom drawer (VaulDrawer with half/full snap handle) on narrow screens.
 * - On wide screens, intentionally omits a dark blocking backdrop so the user can keep
 *   reading and scrolling the editor/library on the left while working in the right pane.
 * - Esc closes only this panel and restores focus to the trigger element.
 */
export function DistillSideSheet({
  open,
  onOpenChange,
  title,
  description,
  headerActions,
  footer,
  size = "md",
  dismissDisabled = false,
  testId,
  className,
  children,
}: DistillSideSheetProps) {
  const { t } = useTranslation("distill");
  const isDesktop = useDistillMediaQuery("(min-width: 768px)");
  const [snap, setSnap] = React.useState<number | string | null>(DRAWER_SNAP_HALF);
  const panelRef = React.useRef<HTMLDivElement>(null);
  const openerRef = React.useRef<HTMLElement | null>(null);
  const titleId = React.useId();
  const descId = React.useId();

  React.useEffect(() => {
    if (open) {
      setSnap(DRAWER_SNAP_HALF);
      if (typeof document !== "undefined" && document.activeElement instanceof HTMLElement) {
        openerRef.current = document.activeElement;
      }
    } else if (openerRef.current) {
      const target = openerRef.current;
      openerRef.current = null;
      requestAnimationFrame(() => {
        if (target.isConnected) {
          target.focus({ preventScroll: true });
        }
      });
    }
  }, [open]);

  React.useEffect(() => {
    if (!open || !isDesktop || typeof window === "undefined") return;
    // Focus the desktop side panel on open if focus isn't already inside it.
    requestAnimationFrame(() => {
      const el = panelRef.current;
      if (el && !el.contains(document.activeElement)) {
        el.focus({ preventScroll: true });
      }
    });
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== "Escape" || event.defaultPrevented || dismissDisabled) return;
      if (document.querySelector("[data-radix-popper-content-wrapper], [data-vaul-drawer][data-state=open]")) return;
      if (Array.from(document.querySelectorAll("[data-distill-inspector]")).at(-1) === panelRef.current) {
        event.preventDefault();
        event.stopPropagation();
        onOpenChange(false);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [dismissDisabled, isDesktop, onOpenChange, open]);

  React.useLayoutEffect(() => {
    if (!open || !isDesktop || !panelRef.current) return;
    const panel = panelRef.current;
    const page = document.querySelector<HTMLElement>(".rk-management");
    if (!page) return;
    const original = page.style.paddingRight;
    const reserve = () => {
      page.style.paddingRight = String(panel.offsetWidth) + "px";
    };
    reserve();
    const observer = new ResizeObserver(reserve);
    observer.observe(panel);
    return () => {
      observer.disconnect();
      page.style.paddingRight = original;
    };
  }, [isDesktop, open]);

  if (!open) return null;

  if (isDesktop && typeof document !== "undefined") {
    return createPortal(
      <aside
        ref={panelRef}
        data-distill-inspector=""
        tabIndex={-1}
        role="dialog"
        aria-modal="false"
        aria-labelledby={titleId}
        aria-describedby={description ? descId : undefined}
        data-testid={testId}
        className={cn(
          "fixed inset-y-0 right-0 z-40 flex flex-col border-l bg-background text-foreground shadow-xl outline-none",
          "animate-in slide-in-from-right duration-200",
          DESKTOP_WIDTH_CLASS[size],
          "max-w-[calc(100vw-360px)] min-w-0 overflow-x-hidden",
          className,
        )}
      >
        <div className="flex shrink-0 items-start gap-2 border-b px-4 py-3">
          <div className="min-w-0 flex-1 space-y-0.5">
            <h2 id={titleId} className="flex flex-wrap items-center gap-2 text-base font-semibold">
              {title}
            </h2>
            {description && (
              <p id={descId} className="text-xs leading-relaxed text-muted-foreground">
                {description}
              </p>
            )}
          </div>
          {headerActions && <div className="flex shrink-0 items-center gap-1">{headerActions}</div>}
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            disabled={dismissDisabled}
            onClick={() => onOpenChange(false)}
            aria-label={t("common.close")}
            title={t("common.close")}
            className="size-10 shrink-0"
          >
            <X className="size-4" />
          </Button>
        </div>

        <div className="min-h-0 flex-1 overflow-y-auto px-4 py-3">{children}</div>

        {footer && (
          <div className="flex shrink-0 flex-wrap items-center justify-end gap-2 border-t bg-background px-4 py-3">
            {footer}
          </div>
        )}
      </aside>,
      document.body,
    );
  }

  const isFull = snap === DRAWER_SNAP_FULL;
  return (
    <VaulDrawer.Root
      open={open}
      onOpenChange={(next) => {
        if (!next && !dismissDisabled) onOpenChange(false);
      }}
      handleOnly
      snapPoints={DRAWER_SNAP_POINTS}
      fadeFromIndex={1}
      activeSnapPoint={snap}
      setActiveSnapPoint={setSnap}
      modal={false}
    >
      <VaulDrawer.Portal>
        <VaulDrawer.Content
          data-testid={testId}
          aria-describedby={description ? descId : undefined}
          className={cn(
            "fixed inset-x-0 bottom-0 z-50 flex h-[100dvh] flex-col rounded-t-2xl border-t bg-background text-foreground shadow-2xl outline-none",
            className,
          )}
        >
          <div
            className="flex min-h-0 flex-col pb-[env(safe-area-inset-bottom)]"
            style={{ height: `${(isFull ? DRAWER_SNAP_FULL : DRAWER_SNAP_HALF) * 100}%` }}
          >
            <div
              className="flex shrink-0 cursor-ns-resize touch-none flex-col items-center py-2.5"
              aria-label={t("reader.dragHandle")}
            >
              <VaulDrawer.Handle className="h-1.5 w-12 rounded-full bg-muted-foreground/30" />
            </div>

            <div className="flex shrink-0 items-start gap-2 border-b px-3.5 pb-2.5">
              <div className="min-w-0 flex-1 space-y-0.5">
                <VaulDrawer.Title className="flex flex-wrap items-center gap-2 text-base font-semibold">
                  {title}
                </VaulDrawer.Title>
                {description && (
                  <VaulDrawer.Description
                    id={descId}
                    className="text-xs leading-relaxed text-muted-foreground"
                  >
                    {description}
                  </VaulDrawer.Description>
                )}
              </div>
              {headerActions && (
                <div className="flex shrink-0 items-center gap-1">{headerActions}</div>
              )}
              <Button
                type="button"
                variant="ghost"
                size="icon-sm"
                disabled={dismissDisabled}
                onClick={() => onOpenChange(false)}
                aria-label={t("common.close")}
                className="min-h-10 min-w-10 shrink-0"
              >
                <X className="size-4" />
              </Button>
            </div>

            <div
              data-vaul-no-drag=""
              className="min-h-0 flex-1 overflow-y-auto overscroll-contain px-3.5 py-3"
            >
              {children}
            </div>

            {footer && (
              <div className="flex shrink-0 flex-wrap items-center justify-end gap-2 border-t bg-background px-3.5 py-2.5">
                {footer}
              </div>
            )}
          </div>
        </VaulDrawer.Content>
      </VaulDrawer.Portal>
    </VaulDrawer.Root>
  );
}
