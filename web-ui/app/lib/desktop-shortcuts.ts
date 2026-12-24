import * as React from "react";

export type DesktopShortcutAction = "search" | "new-conversation";

export interface ShortcutKeyEventLike {
  key: string;
  ctrlKey: boolean;
  metaKey: boolean;
  altKey: boolean;
  shiftKey: boolean;
  repeat?: boolean;
  defaultPrevented?: boolean;
  isComposing?: boolean;
  keyCode?: number;
  target?: EventTarget | null;
}

const OPEN_MODAL_SELECTOR =
  '[role="dialog"]:not([data-state="closed"]), [role="alertdialog"]:not([data-state="closed"]), [data-state="open"][data-slot="dialog-content"], [data-state="open"][data-slot="sheet-content"], [data-state="open"][data-slot="drawer-content"]';

const FOCUS_CONFLICT_MODAL_SELECTOR =
  '[role="dialog"], [role="alertdialog"], [data-slot="dialog-content"], [data-slot="sheet-content"], [data-slot="drawer-content"]';

const FOCUS_CONFLICT_OVERLAY_SELECTOR =
  '[role="menu"]:not([data-state="closed"]), [role="listbox"]:not([data-state="closed"]), .cm-editor';

export function hasOpenModal(doc: Pick<Document, "querySelector"> | null | undefined): boolean {
  if (!doc) return false;
  return doc.querySelector(OPEN_MODAL_SELECTOR) !== null;
}

export function hasShortcutFocusConflict(target: EventTarget | null | undefined): boolean {
  if (!target || typeof Element === "undefined" || !(target instanceof Element)) return false;
  const modal = target.closest(FOCUS_CONFLICT_MODAL_SELECTOR);
  if (modal) {
    return modal.getAttribute("data-state") !== "closed";
  }
  if (target.closest(FOCUS_CONFLICT_OVERLAY_SELECTOR)) {
    return true;
  }
  const tag = target.tagName.toUpperCase();
  if (tag === "INPUT" || tag === "SELECT") return true;
  if (tag === "TEXTAREA") {
    return target.getAttribute("data-desktop-composer") !== "true";
  }
  const editable = target.getAttribute("contenteditable");
  if (editable !== null && editable.toLowerCase() !== "false") return true;
  if (target.closest('[contenteditable="true"], [contenteditable=""]')) return true;
  return false;
}

export function isImeComposingEnter(event: {
  key: string;
  isComposing?: boolean;
  keyCode?: number;
}): boolean {
  return event.key === "Enter" && (event.isComposing === true || event.keyCode === 229);
}

export function resolveDesktopShortcut(
  event: ShortcutKeyEventLike,
  options: { modalOpen?: boolean; focusConflict?: boolean } = {},
): DesktopShortcutAction | null {
  if (event.defaultPrevented || event.repeat) return null;
  if (event.isComposing || event.keyCode === 229) return null;
  if (!(event.ctrlKey || event.metaKey) || event.altKey || event.shiftKey) return null;
  if (options.modalOpen || options.focusConflict) return null;

  const key = event.key.toLowerCase();
  if (key === "k") return "search";
  if (key === "n") return "new-conversation";
  return null;
}

export interface UseDesktopShortcutsOptions {
  enabled?: boolean;
  onSearch: () => void;
  onNewConversation: () => void;
}

export function useDesktopShortcuts({
  enabled = true,
  onSearch,
  onNewConversation,
}: UseDesktopShortcutsOptions): void {
  const callbacks = React.useRef({ onSearch, onNewConversation });
  callbacks.current = { onSearch, onNewConversation };

  React.useEffect(() => {
    if (!enabled || typeof window === "undefined") return;

    const handleKeyDown = (event: KeyboardEvent) => {
      const action = resolveDesktopShortcut(event, {
        modalOpen: hasOpenModal(document),
        focusConflict: hasShortcutFocusConflict(event.target ?? document.activeElement),
      });
      if (!action) return;

      event.preventDefault();
      if (action === "search") {
        callbacks.current.onSearch();
      } else {
        callbacks.current.onNewConversation();
      }
    };

    window.addEventListener("keydown", handleKeyDown);
    return () => window.removeEventListener("keydown", handleKeyDown);
  }, [enabled]);
}
