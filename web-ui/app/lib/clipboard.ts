function copyViaExecCommand(text: string): boolean {
  if (typeof document === "undefined" || !document.body) {
    return false;
  }

  const textarea = document.createElement("textarea");
  textarea.value = text;
  textarea.setAttribute("readonly", "");
  textarea.style.position = "fixed";
  textarea.style.top = "0";
  textarea.style.left = "0";
  textarea.style.opacity = "0";
  textarea.style.pointerEvents = "none";

  const active = document.activeElement;
  const selection = document.getSelection();
  const anchor = selection?.anchorNode;
  const focus = selection?.focusNode;
  const start = selection?.anchorOffset ?? 0;
  const end = selection?.focusOffset ?? 0;

  // A modal menu or dialog will move focus back if the copy target is outside it.
  const host = active?.closest('[role="menu"], [role="dialog"]') ?? document.body;
  host.append(textarea);
  try {
    textarea.focus({ preventScroll: true });
    textarea.select();
    textarea.setSelectionRange(0, textarea.value.length);
    return document.execCommand("copy");
  } catch {
    return false;
  } finally {
    textarea.remove();
    if (active instanceof HTMLElement) active.focus({ preventScroll: true });
    if (selection && anchor && focus) selection.setBaseAndExtent(anchor, start, focus, end);
  }
}

export async function copyTextToClipboard(text: string): Promise<void> {
  if (typeof window === "undefined") {
    throw new Error("Clipboard is not available");
  }

  let writeTextError: unknown = null;
  if (navigator?.clipboard?.writeText) {
    try {
      await navigator.clipboard.writeText(text);
      return;
    } catch (error) {
      writeTextError = error;
    }
  }

  if (copyViaExecCommand(text)) {
    return;
  }

  throw (writeTextError as Error | null) ?? new Error("Clipboard copy failed");
}
