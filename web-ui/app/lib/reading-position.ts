export interface ReadingAnchor {
  anchorId: string;
  nodeId?: string;
  offset: number;
  /** Pin-message turn user nodeId whose min-height padding must be restored before scrolling. */
  pinPad?: string;
  /** Selected user messageId owning pinPad, preventing cross-version pad reuse. */
  pinPadMessageId?: string;
}

export interface ReadingPositionElement {
  id: string;
  getAttribute(name: string): string | null;
  getBoundingClientRect(): { top: number; bottom: number };
}

export interface ReadingPositionViewport {
  scrollTop: number;
  readonly scrollHeight: number;
  readonly clientHeight: number;
  contains(node: unknown): boolean;
  getBoundingClientRect(): { top: number; bottom: number };
  querySelector(selector: string): ReadingPositionElement | null;
  querySelectorAll(selector: string): Iterable<ReadingPositionElement>;
  addEventListener(
    type: string,
    listener: EventListener,
    options?: boolean | AddEventListenerOptions,
  ): void;
  removeEventListener(
    type: string,
    listener: EventListener,
    options?: boolean | EventListenerOptions,
  ): void;
}

export interface ReadingPositionStickState {
  isAtBottom: boolean;
  scrollTop: number;
  calculatedTargetScrollTop: number;
  ignoreScrollToTop?: number;
}

export interface ReadingPositionStore {
  getState(): {
    draftsReady: boolean;
    jump: { id: string } | null;
    readingPositions: Record<string, ReadingAnchor>;
  };
  setState(
    updater: (state: {
      readingPositions: Record<string, ReadingAnchor>;
    }) => { readingPositions: Record<string, ReadingAnchor> },
  ): void;
}

export interface ReadingPositionController {
  capture(): void;
  onDraftsReady(): void;
  cancelRestore(): void;
  destroy(): void;
}

export interface AttachReadingPositionOptions {
  id: string;
  branch: string;
  legacy?: string;
  viewport: ReadingPositionViewport;
  stickState: ReadingPositionStickState;
  stopScroll: () => void;
  canFollow: () => boolean;
  isPinOrPaddingActive?: () => boolean;
  getPinPadNodeId?: () => string | undefined;
  getPinPadMessageId?: () => string | undefined;
  onRestorePinPad?: (nodeId: string | undefined, messageId?: string) => void;
  onRestorePinPadSettled?: () => void;
  isManualMode?: () => boolean;
  resolveCollapsedAnchor?: (saved: ReadingAnchor) => ReadingPositionElement | null;
  store: ReadingPositionStore;
  previous: { current: { id: string; branch?: string; anchor: ReadingAnchor } | null };
  readPanelDraft?: (key: string) => ReadingAnchor | undefined;
  writePanelDraft?: (key: string, value: ReadingAnchor) => void;
  debounceMs?: number;
  windowTarget?: Pick<EventTarget, "addEventListener" | "removeEventListener"> | null;
  documentTarget?:
    | (Pick<EventTarget, "addEventListener" | "removeEventListener"> & {
        readonly visibilityState?: DocumentVisibilityState;
        readonly activeElement?: Element | null;
        getElementById?: (id: string) => ReadingPositionElement | null;
      })
    | null;
  getSelection?: () => Selection | null;
  observeResize?: (viewport: ReadingPositionViewport, onResize: () => void) => () => void;
  scheduleFrame?: (callback: () => void) => number;
  cancelFrame?: (id: number) => void;
  setTimer?: (callback: () => void, ms: number) => ReturnType<typeof setTimeout>;
  clearTimer?: (id: ReturnType<typeof setTimeout>) => void;
}

export const READING_SCROLL_CAPTURE_DEBOUNCE_MS = 300;
/** Aligned with use-stick-to-bottom STICK_TO_BOTTOM_OFFSET_PX (70px). */
export const READING_BOTTOM_THRESHOLD_PX = 70;

const READING_SCROLL_KEYS = new Set([
  "PageUp",
  "PageDown",
  "ArrowUp",
  "ArrowDown",
  "Home",
  "End",
]);

const NON_SCROLL_KEY_CONTAINER_SELECTOR =
  '[contenteditable="true"], [contenteditable=""], .cm-editor, [role="textbox"], [role="searchbox"], [role="combobox"], [role="dialog"]:not([data-state="closed"]), [role="alertdialog"]:not([data-state="closed"]), [role="menu"]:not([data-state="closed"]), [role="listbox"]:not([data-state="closed"])';

function isEditableOrPopupTarget(target: EventTarget | null | undefined, isSpace: boolean): boolean {
  if (!target || typeof target !== "object") return false;
  const el = target as Partial<Element>;
  if (typeof el.tagName !== "string") return false;
  const tag = el.tagName.toUpperCase();
  if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") return true;
  if (isSpace && tag === "BUTTON") return true;
  const editable = typeof el.getAttribute === "function" ? el.getAttribute("contenteditable") : null;
  if (editable !== null && editable.toLowerCase() !== "false") return true;
  if (typeof el.closest === "function" && el.closest(NON_SCROLL_KEY_CONTAINER_SELECTOR)) {
    return true;
  }
  return false;
}

export function isReadingScrollKeyIntent(
  event: Pick<
    KeyboardEvent,
    "key" | "code" | "altKey" | "ctrlKey" | "metaKey" | "defaultPrevented" | "isComposing" | "target"
  >,
  activeElement?: EventTarget | null,
): boolean {
  if (event.defaultPrevented || event.isComposing || event.altKey) return false;
  const isSpace = event.key === " " || event.key === "Spacebar" || event.code === "Space";
  if (isSpace) {
    if (event.ctrlKey || event.metaKey) return false;
  } else if (!READING_SCROLL_KEYS.has(event.key)) {
    return false;
  }
  const target =
    event.target && typeof (event.target as Partial<Element>).tagName === "string"
      ? event.target
      : (activeElement ?? null);
  return !isEditableOrPopupTarget(target, isSpace);
}

function escapeSelectorValue(value: string): string {
  return typeof CSS !== "undefined" && typeof CSS.escape === "function"
    ? CSS.escape(value)
    : value.replace(/["\\]/g, "\\$&");
}

function defaultObserveResize(
  viewport: ReadingPositionViewport,
  onResize: () => void,
): () => void {
  if (typeof ResizeObserver === "undefined") return () => {};
  const observer = new ResizeObserver(onResize);
  observer.observe(viewport as unknown as Element);
  return () => observer.disconnect();
}

export function attachReadingPosition(
  options: AttachReadingPositionOptions,
): ReadingPositionController {
  const {
    id,
    branch,
    legacy,
    viewport,
    stickState,
    stopScroll,
    canFollow,
    isPinOrPaddingActive,
    getPinPadNodeId,
    getPinPadMessageId,
    onRestorePinPad,
    onRestorePinPadSettled,
    isManualMode,
    resolveCollapsedAnchor,
    store,
    previous,
    readPanelDraft,
    writePanelDraft,
    debounceMs = READING_SCROLL_CAPTURE_DEBOUNCE_MS,
  } = options;
  const win =
    options.windowTarget !== undefined
      ? options.windowTarget
      : typeof window !== "undefined"
        ? window
        : null;
  const doc =
    options.documentTarget !== undefined
      ? options.documentTarget
      : typeof document !== "undefined"
        ? document
        : null;
  const getSelection =
    options.getSelection ??
    (() => (typeof window !== "undefined" ? window.getSelection() : null));
  const observeResize = options.observeResize ?? defaultObserveResize;
  const scheduleFrame =
    options.scheduleFrame ??
    ((callback: () => void) => requestAnimationFrame(callback));
  const cancelFrame =
    options.cancelFrame ??
    ((frameId: number) => cancelAnimationFrame(frameId));
  const setTimer = options.setTimer ?? ((callback: () => void, ms: number) => setTimeout(callback, ms));
  const clearTimer = options.clearTimer ?? ((timerId: ReturnType<typeof setTimeout>) => clearTimeout(timerId));

  const key = "chat-reading/" + branch;
  let destroyed = false;
  let rendered = false;
  let hydrated = store.getState().draftsReady;
  let userScrolled = false;
  let restored = false;
  let restorePending = false;
  let restoringPinPad = false;
  let programmaticScroll = false;
  let programmaticToken = 0;
  let resizeGuard = false;
  let resizeToken = 0;
  let scrollCaptureTimer: ReturnType<typeof setTimeout> | null = null;
  const pendingFrames = new Set<number>();

  const requestFrame = (callback: () => void) => {
    const frameId = scheduleFrame(() => {
      pendingFrames.delete(frameId);
      if (!destroyed) callback();
    });
    pendingFrames.add(frameId);
    return frameId;
  };

  const cancelAllFrames = () => {
    for (const frameId of pendingFrames) cancelFrame(frameId);
    pendingFrames.clear();
  };

  const clearScrollCaptureTimer = () => {
    if (scrollCaptureTimer !== null) {
      clearTimer(scrollCaptureTimer);
      scrollCaptureTimer = null;
    }
  };

  const beginProgrammaticScroll = () => {
    programmaticToken += 1;
    programmaticScroll = true;
    return programmaticToken;
  };

  const settleProgrammaticScroll = (token: number) => {
    // Wait two frames so the browser's async scroll event for this programmatic
    // scrollTop adjustment is always observed while programmaticScroll is true.
    requestFrame(() => {
      if (programmaticToken !== token) return;
      requestFrame(() => {
        if (programmaticToken === token) {
          programmaticScroll = false;
        }
      });
    });
  };

  const suppressNonUserResizeCapture = () => {
    resizeToken += 1;
    const token = resizeToken;
    resizeGuard = true;
    requestFrame(() => {
      if (resizeToken !== token) return;
      requestFrame(() => {
        if (resizeToken === token) {
          resizeGuard = false;
        }
      });
    });
  };

  const findAnchor = (saved: ReadingAnchor): ReadingPositionElement | null => {
    const byId = doc?.getElementById?.(saved.anchorId) ?? null;
    const anchor =
      byId ??
      (saved.nodeId
        ? viewport.querySelector(`[data-chat-node="${escapeSelectorValue(saved.nodeId)}"]`)
        : null);
    return anchor && viewport.contains(anchor) ? anchor : null;
  };

  const readStoreSaved = (): ReadingAnchor | undefined => {
    const positions = store.getState().readingPositions;
    return positions[branch] ?? (legacy ? positions[legacy] : undefined);
  };

  // The stick library observes message content. The composer changes only the viewport.
  const atBottom = () =>
    Math.max(0, viewport.scrollHeight - 1 - viewport.clientHeight) - viewport.scrollTop <=
    READING_BOTTOM_THRESHOLD_PX;
  let height = viewport.clientHeight;

  const initialPositions = store.getState().readingPositions;
  const previousAnchor =
    previous.current?.id === id && (!previous.current.branch || previous.current.branch === branch)
      ? previous.current.anchor
      : null;
  const initialSaved =
    initialPositions[branch] ??
    readPanelDraft?.(key) ??
    (legacy
      ? (initialPositions[legacy] ?? readPanelDraft?.("chat-reading/" + legacy))
      : undefined) ??
    previousAnchor;
  const jumping = store.getState().jump?.id === id;
  let bottom: number | null =
    initialSaved?.anchorId || jumping ? null : atBottom() ? viewport.scrollTop : null;
  if (initialSaved?.anchorId || jumping) stopScroll();
  if (initialSaved?.anchorId && !jumping) {
    restorePending = true;
  }

  const commitSavedAnchor = (saved: ReadingAnchor): boolean => {
    if (!saved.anchorId || store.getState().jump?.id === id || userScrolled) return false;
    const direct = findAnchor(saved);
    const collapsedFallback = direct ? null : resolveCollapsedAnchor?.(saved) ?? null;
    const anchor =
      direct ?? (collapsedFallback && viewport.contains(collapsedFallback) ? collapsedFallback : null);
    if (!anchor) return false;
    const targetOffset = direct ? saved.offset : 0;
    clearScrollCaptureTimer();
    bottom = null;
    const token = beginProgrammaticScroll();
    stopScroll();
    viewport.scrollTop +=
      anchor.getBoundingClientRect().top - viewport.getBoundingClientRect().top - targetOffset;
    stickState.ignoreScrollToTop = viewport.scrollTop;
    height = viewport.clientHeight;
    restored = true;
    restorePending = false;
    settleProgrammaticScroll(token);
    return true;
  };

  const settleRestorePinPad = () => {
    if (!restoringPinPad) return;
    restoringPinPad = false;
    onRestorePinPadSettled?.();
  };

  const applySavedAnchor = (saved: ReadingAnchor | null | undefined): boolean => {
    if (!saved?.anchorId || store.getState().jump?.id === id) return false;
    if (saved.pinPad && onRestorePinPad) {
      // Mount turn min-height padding before adjusting scrollTop so short turns are not clamped to 0.
      clearScrollCaptureTimer();
      bottom = null;
      stopScroll();
      restorePending = true;
      restoringPinPad = true;
      onRestorePinPad(saved.pinPad, saved.pinPadMessageId);
      const token = beginProgrammaticScroll();
      requestFrame(() => {
        if (destroyed || userScrolled || restored || store.getState().jump?.id === id) {
          restorePending = false;
          if (programmaticToken === token) programmaticScroll = false;
          settleRestorePinPad();
          return;
        }
        if (!commitSavedAnchor(saved)) {
          restorePending = false;
          if (programmaticToken === token) programmaticScroll = false;
        }
        settleRestorePinPad();
      });
      return true;
    }
    return commitSavedAnchor(saved);
  };

  requestFrame(() => {
    rendered = true;
    if (jumping || userScrolled || restored) {
      restorePending = false;
      return;
    }
    const target = initialSaved?.anchorId ? initialSaved : hydrated ? readStoreSaved() : null;
    if (!target?.anchorId) {
      restorePending = false;
      return;
    }
    if (!applySavedAnchor(target)) {
      restorePending = false;
    }
  });

  const keepBottom = () => {
    if (bottom === null || !rendered || !stickState.isAtBottom || !canFollow()) return false;
    if (isManualMode?.() || isPinOrPaddingActive?.()) return false;
    const selection = getSelection();
    if (selection && !selection.isCollapsed && selection.containsNode(viewport as unknown as Node, true)) {
      return false;
    }
    return viewport.scrollTop === bottom || (viewport.clientHeight > height && atBottom());
  };

  const measure = (): boolean => {
    const next = viewport.clientHeight;
    if (next === height) return false;
    if (keepBottom()) {
      stickState.scrollTop = stickState.calculatedTargetScrollTop;
      bottom = viewport.scrollTop;
    } else {
      bottom = null;
    }
    height = next;
    suppressNonUserResizeCapture();
    return true;
  };

  const capture = () => {
    clearScrollCaptureTimer();
    if (!rendered) return;
    if ((!hydrated || !store.getState().draftsReady || restorePending) && !userScrolled) return;
    const top = viewport.getBoundingClientRect().top;
    const pinLocked = restoringPinPad || isPinOrPaddingActive?.() === true;
    const pinPad = pinLocked ? getPinPadNodeId?.() : undefined;
    const pinPadMessageId = pinPad ? getPinPadMessageId?.() : undefined;
    // Crossing the mobile breakpoint can unmount the old pane before its resize callback.
    const atEnd = !pinLocked && (atBottom() || (viewport.clientHeight !== height && keepBottom()));
    const anchor = !atEnd
      ? Array.from(viewport.querySelectorAll('[id^="message-anchor-"]')).find(
          (element) => element.getBoundingClientRect().bottom > top,
        )
      : undefined;
    const nextAnchor: ReadingAnchor | undefined = anchor
      ? {
          anchorId: anchor.id,
          nodeId: anchor.getAttribute("data-chat-node") ?? undefined,
          offset: anchor.getBoundingClientRect().top - top,
          ...(pinPad ? { pinPad } : {}),
          ...(pinPadMessageId ? { pinPadMessageId } : {}),
        }
      : undefined;
    const currentPositions = store.getState().readingPositions;
    const existing = currentPositions[branch];
    const unchanged = nextAnchor
      ? Boolean(
          existing &&
            existing.anchorId === nextAnchor.anchorId &&
            existing.nodeId === nextAnchor.nodeId &&
            existing.offset === nextAnchor.offset &&
            existing.pinPad === nextAnchor.pinPad &&
            existing.pinPadMessageId === nextAnchor.pinPadMessageId,
        )
      : !(branch in currentPositions);
    if (!unchanged) {
      store.setState((current) => {
        const readingPositions = { ...current.readingPositions };
        if (nextAnchor) readingPositions[branch] = nextAnchor;
        else delete readingPositions[branch];
        return { readingPositions };
      });
    }
    const position = store.getState().readingPositions[branch];
    previous.current = position ? { id, branch, anchor: position } : null;
    writePanelDraft?.(key, position ?? { anchorId: "", offset: 0 });
  };

  const markUserScrollIntent = () => {
    userScrolled = true;
    restorePending = false;
    programmaticToken += 1;
    programmaticScroll = false;
    resizeToken += 1;
    resizeGuard = false;
    settleRestorePinPad();
  };

  const onPointerDown: EventListener = (event) => {
    if (event.target === (viewport as unknown as EventTarget)) {
      markUserScrollIntent();
    }
  };

  const cancelRestore = () => {
    restorePending = false;
    restored = true;
    programmaticToken += 1;
    programmaticScroll = false;
    settleRestorePinPad();
  };

  const onKeyDown: EventListener = (event) => {
    if (isReadingScrollKeyIntent(event as KeyboardEvent, doc?.activeElement ?? null)) {
      markUserScrollIntent();
    }
  };

  // A growing viewport can clamp scrollTop before ResizeObserver runs. Let the
  // library recognize that adjustment before it handles the scroll as a user escape.
  const onScroll: EventListener = (event) => {
    if (event.target !== (viewport as unknown as EventTarget)) return;
    if (programmaticScroll || restorePending) {
      height = viewport.clientHeight;
      bottom = null;
      return;
    }
    const resized = measure();
    const nowAtBottom = atBottom();
    if (!userScrolled && (resized || resizeGuard)) {
      if (restored) bottom = null;
      return;
    }
    bottom = nowAtBottom ? viewport.scrollTop : null;
    if (!rendered) return;
    if ((!hydrated || !store.getState().draftsReady) && !userScrolled) return;
    clearScrollCaptureTimer();
    scrollCaptureTimer = setTimer(capture, debounceMs);
  };

  const onVisibilityChange: EventListener = () => {
    if (doc?.visibilityState === "hidden") capture();
  };

  const onDraftsReady = () => {
    if (destroyed) return;
    const wasHydrated = hydrated;
    hydrated = true;
    if (wasHydrated || userScrolled || restored) return;
    if (store.getState().jump?.id === id) return;
    const saved = readStoreSaved();
    if (!saved?.anchorId) return;

    clearScrollCaptureTimer();
    bottom = null;
    stopScroll();

    if (rendered && applySavedAnchor(saved)) {
      return;
    }

    restorePending = true;
    const token = beginProgrammaticScroll();
    requestFrame(() => {
      if (userScrolled || restored) {
        restorePending = false;
        if (programmaticToken === token) programmaticScroll = false;
        return;
      }
      if (!applySavedAnchor(saved)) {
        restorePending = false;
        if (programmaticToken === token) programmaticScroll = false;
      }
    });
  };

  const stopObservingResize = observeResize(viewport, () => {
    measure();
  });
  viewport.addEventListener("wheel", markUserScrollIntent, { passive: true });
  viewport.addEventListener("touchmove", markUserScrollIntent, { passive: true });
  viewport.addEventListener("pointerdown", onPointerDown, { passive: true });
  viewport.addEventListener("scroll", onScroll, true);
  win?.addEventListener("keydown", onKeyDown, { passive: true });
  win?.addEventListener("pagehide", capture, true);
  doc?.addEventListener("visibilitychange", onVisibilityChange);

  const destroy = () => {
    if (destroyed) return;
    destroyed = true;
    clearScrollCaptureTimer();
    win?.removeEventListener("keydown", onKeyDown);
    win?.removeEventListener("pagehide", capture, true);
    doc?.removeEventListener("visibilitychange", onVisibilityChange);
    viewport.removeEventListener("wheel", markUserScrollIntent);
    viewport.removeEventListener("touchmove", markUserScrollIntent);
    viewport.removeEventListener("pointerdown", onPointerDown);
    viewport.removeEventListener("scroll", onScroll, true);
    stopObservingResize();
    cancelAllFrames();
    capture();
  };

  return {
    capture,
    onDraftsReady,
    cancelRestore,
    destroy,
  };
}
