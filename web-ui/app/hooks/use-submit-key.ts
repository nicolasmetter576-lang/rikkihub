import * as React from "react";
import type { Settings } from "~/types";

// A pending snapshot has no shortcut yet. Older web settings omit the flag and use Enter.
export function sendOnEnterSetting(settings: Settings | null) {
  return settings == null ? null : (settings.displaySetting?.sendOnEnter ?? true);
}

// Some IMEs commit before Enter's keydown or dispatch the final input after compositionend.
export function useSubmitKey(onSubmit: () => void, sendOnEnter: boolean | null = true) {
  const composition = React.useRef<object | null>(null);
  return {
    onCompositionStart: () => { composition.current = {}; },
    onCompositionEnd: () => {
      const current = composition.current;
      setTimeout(() => { if (composition.current === current) composition.current = null; }, 0);
    },
    onKeyDown: (event: React.KeyboardEvent) => {
      if (event.key !== "Enter" || sendOnEnter == null || event.shiftKey === sendOnEnter || composition.current ||
        event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
      event.preventDefault();
      if (!event.repeat) onSubmit();
    },
  };
}
