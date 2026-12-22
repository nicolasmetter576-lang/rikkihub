"use client";

import type { ComponentProps } from "react";

import { Button } from "~/components/ui/button";
import { cn } from "~/lib/utils";
import { ArrowDownIcon } from "lucide-react";
import { useTranslation } from "react-i18next";
import { useCallback, useEffect, useLayoutEffect } from "react";
import { StickToBottom, useStickToBottomContext } from "use-stick-to-bottom";

const useIsomorphicLayoutEffect = typeof window !== "undefined" ? useLayoutEffect : useEffect;
const stopScrollByContainer = new WeakMap<Element, () => void>();

/**
 * Exit stick-to-bottom lock for the conversation viewport enclosing `target`,
 * so programmatic message jumps are not pulled back to the bottom.
 */
export function stopConversationStickToBottom(target: Element | null): boolean {
  let node: Element | null = target;
  while (node) {
    const stop = stopScrollByContainer.get(node);
    if (stop) {
      stop();
      return true;
    }
    node = node.parentElement;
  }
  return false;
}

export type ConversationProps = ComponentProps<typeof StickToBottom>;

export const Conversation = ({ className, ...props }: ConversationProps) => (
  <StickToBottom
    className={cn("relative flex-1 overflow-y-hidden", className)}
    initial="instant"
    resize="instant"
    role="log"
    {...props}
  />
);

export type ConversationContentProps = ComponentProps<typeof StickToBottom.Content>;

export const ConversationContent = ({ className, ...props }: ConversationContentProps) => {
  const { scrollRef, stopScroll } = useStickToBottomContext();

  useIsomorphicLayoutEffect(() => {
    const container = scrollRef.current;
    if (!container) return;
    stopScrollByContainer.set(container, stopScroll);
    return () => {
      if (stopScrollByContainer.get(container) === stopScroll) {
        stopScrollByContainer.delete(container);
      }
    };
  }, [scrollRef, stopScroll]);

  return (
    <StickToBottom.Content className={cn("flex flex-col gap-8 p-4", className)} {...props} />
  );
};

export type ConversationEmptyStateProps = ComponentProps<"div"> & {
  title?: string;
  description?: string;
  icon?: React.ReactNode;
};

export const ConversationEmptyState = ({
  className,
  title = "No messages yet",
  description = "Start a conversation to see messages here",
  icon,
  children,
  ...props
}: ConversationEmptyStateProps) => (
  <div
    className={cn(
      "flex size-full flex-col items-center justify-center gap-3 p-8 text-center",
      className,
    )}
    {...props}
  >
    {children ?? (
      <>
        {icon && <div className="text-muted-foreground">{icon}</div>}
        <div className="space-y-1">
          <h3 className="font-medium text-sm">{title}</h3>
          {description && <p className="text-muted-foreground text-sm">{description}</p>}
        </div>
      </>
    )}
  </div>
);

export type ConversationScrollButtonProps = ComponentProps<typeof Button>;

export const ConversationScrollButton = ({
  className,
  ...props
}: ConversationScrollButtonProps) => {
  const { t } = useTranslation();
  const { isAtBottom, scrollToBottom } = useStickToBottomContext();

  const handleScrollToBottom = useCallback(() => {
    scrollToBottom();
  }, [scrollToBottom]);

  return (
    !isAtBottom && (
      <Button
        className={cn(
          "absolute bottom-4 left-[50%] translate-x-[-50%] rounded-full dark:bg-background dark:hover:bg-muted",
          className,
        )}
        aria-label={t("quick_jump.bottom")}
        onClick={handleScrollToBottom}
        size="icon"
        type="button"
        variant="outline"
        {...props}
      >
        <ArrowDownIcon className="size-4" />
      </Button>
    )
  );
};
