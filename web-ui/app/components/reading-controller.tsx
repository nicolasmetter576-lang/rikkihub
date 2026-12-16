import * as React from "react";
import { hex } from "~/lib/reading-paper";
import { useSettingsStore } from "~/stores/settings";
import { onWebAuthRequired, WEB_LOGOUT_EVENT } from "~/services/api";
import {
  channelName, emptyLibrary, LibraryConflict, plainStyle, readLibrary, saveLibrary,
  type ReadingLibrary, type ReadingScene, type ReadingStyle, type Tone,
} from "~/lib/reading-style";

const ReadingPanel = React.lazy(() => import("./reading-panel"));

export type ReadingTarget = { scene: ReadingScene; source?: HTMLElement };
export type FullPage = { source: HTMLElement; style?: ReadingStyle; picture?: Blob };
type ReadingState = {
  library: ReadingLibrary | null;
  tone: Tone;
  pureBlack: boolean;
  blackTheme?: ReadingStyle;
  full: FullPage | null;
  open: (target: ReadingTarget) => void;
};

const Context = React.createContext<ReadingState>({
  library: null, tone: "light", pureBlack: false, full: null, open: () => {},
});

export function useReading() {
  return React.useContext(Context);
}

function watchMode(update: () => void) {
  const observer = new MutationObserver(update);
  observer.observe(document.documentElement, { attributes: true, attributeFilter: ["class", "data-amoled"] });
  return () => observer.disconnect();
}

function currentMode() {
  const root = document.documentElement;
  return root.matches(".dark[data-amoled]") ? "black" : root.classList.contains("dark") ? "dark" : "light";
}

export function originalStyle(name: string) {
  const canvas = document.createElement("canvas");
  canvas.width = canvas.height = 1;
  const c = canvas.getContext("2d")!;
  const css = getComputedStyle(document.documentElement);
  const read = (key: string) => {
    c.fillStyle = css.getPropertyValue(key);
    c.fillRect(0, 0, 1, 1);
    return hex(Array.from(c.getImageData(0, 0, 1, 1).data.slice(0, 3)));
  };
  return { ...plainStyle(name, read("--rk-paper"), read("--foreground")), guard: false };
}

export function ReadingProvider({ children }: { children: React.ReactNode }) {
  const mode = React.useSyncExternalStore(watchMode, currentMode, () => "light");
  const settingsReceived = useSettingsStore(state => state.settings !== null);
  const [locked, setLocked] = React.useState(false);
  const [library, setLibrary] = React.useState<ReadingLibrary | null>(null);
  const [storageError, setStorageError] = React.useState(false);
  const [target, setTarget] = React.useState<ReadingTarget | null>(null);
  const [full, setFull] = React.useState<FullPage | null>(null);
  const channel = React.useRef<BroadcastChannel | null>(null);
  const generation = React.useRef(0);
  const allowed = settingsReceived && !locked;

  const close = React.useCallback(() => {
    setTarget(null);
    setFull(null);
  }, []);
  const open = React.useCallback((next: ReadingTarget) => {
    if (full) setFull(null);
    else setTarget(next);
  }, [full]);

  const refresh = React.useCallback(async () => {
    const id = ++generation.current;
    try {
      const next = await readLibrary();
      if (generation.current !== id) return;
      setLibrary(old => old?.revision === next.revision ? old : next);
      setStorageError(false);
    } catch {
      if (generation.current !== id) return;
      setLibrary(old => old ?? emptyLibrary);
      setStorageError(true);
    }
  }, []);

  React.useLayoutEffect(() => {
    const lock = () => {
      // The login gate is translucent. Hide pictures synchronously, before React commits the gate.
      document.documentElement.dataset.readingLocked = "";
      generation.current++;
      setLocked(true);
      setLibrary(null);
      close();
    };
    const logout = () => {
      channel.current?.postMessage("logout");
      lock();
    };
    const remove = onWebAuthRequired(lock);
    window.addEventListener(WEB_LOGOUT_EVENT, logout);
    return () => {
      remove();
      window.removeEventListener(WEB_LOGOUT_EVENT, logout);
    };
  }, [close]);

  React.useEffect(() => {
    if (!allowed) return;
    void refresh();
    window.addEventListener("focus", refresh);
    if (typeof BroadcastChannel !== "undefined") {
      let updates: BroadcastChannel;
      try {
        updates = new BroadcastChannel(channelName);
      } catch {
        // Focus refresh and transactional revision checks still work without cross-tab notifications.
        return () => {
          generation.current++;
          window.removeEventListener("focus", refresh);
        };
      }
      channel.current = updates;
      updates.onmessage = ({ data }) => {
        if (data === "logout") {
          document.documentElement.dataset.readingLocked = "";
          setLocked(true);
          setLibrary(null);
          close();
        } else void refresh();
      };
    }
    return () => {
      generation.current++;
      window.removeEventListener("focus", refresh);
      channel.current?.close();
      channel.current = null;
    };
  }, [allowed, close, refresh]);

  React.useEffect(() => {
    if (!full) return;
    const keydown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        event.preventDefault();
        event.stopPropagation();
        setFull(null);
      }
    };
    const observer = new ResizeObserver(() => {
      if (!full.source.isConnected || !full.source.clientWidth) close();
    });
    observer.observe(full.source);
    window.addEventListener("keydown", keydown, true);
    return () => {
      observer.disconnect();
      window.removeEventListener("keydown", keydown, true);
    };
  }, [full, close]);

  const commit = React.useCallback(async (next: ReadingLibrary, pictures: Map<string, Blob>) => {
    try {
      const saved = await saveLibrary(next, pictures);
      if (!document.documentElement.hasAttribute("data-reading-locked")) {
        generation.current++;
        setLibrary(saved);
        setStorageError(false);
        channel.current?.postMessage("changed");
      }
      return saved;
    } catch (error) {
      if (error instanceof LibraryConflict) await refresh();
      throw error;
    }
  }, [refresh]);

  const state = React.useMemo<ReadingState>(() => ({
    library: allowed ? library : null,
    tone: mode === "light" ? "light" : "dark",
    pureBlack: mode === "black", blackTheme: mode === "black" ? originalStyle("") : undefined, full, open,
  }), [allowed, library, mode, full, open]);

  return (
    <Context.Provider value={state}>
      {children}
      {state.library && target && (
        <React.Suspense>
          <ReadingPanel target={target} library={state.library} storageError={storageError}
            commit={commit} close={close} onFull={setFull} />
        </React.Suspense>
      )}
    </Context.Provider>
  );
}
