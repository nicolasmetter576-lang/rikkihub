import * as React from "react";
import i18n, { type i18n as I18nInstance } from "i18next";
import { initReactI18next } from "react-i18next";

import zhCNCli from "./locales/zh-CN/cli.json";
import zhCNCommon from "./locales/zh-CN/common.json";
import zhCNInput from "./locales/zh-CN/input.json";
import zhCNMarkdown from "./locales/zh-CN/markdown.json";
import zhCNMessage from "./locales/zh-CN/message.json";
import zhCNPage from "./locales/zh-CN/page.json";
import zhCNReading from "./locales/zh-CN/reading.json";

export const SUPPORTED_LANGUAGES = ["zh-CN", "en-US"] as const;
export type SupportedLanguage = (typeof SUPPORTED_LANGUAGES)[number];

export const CORE_I18N_NAMESPACES = [
  "common",
  "page",
  "input",
  "message",
  "markdown",
  "cli",
  "reading",
] as const;
export type CoreI18nNamespace = (typeof CORE_I18N_NAMESPACES)[number];

export const HEAVY_I18N_NAMESPACES = [
  "board",
  "boardManagement",
  "distill",
  "fileManager",
  "settings",
  "storage",
  "tavern",
  "translator",
  "workspace",
] as const;
export type HeavyI18nNamespace = (typeof HEAVY_I18N_NAMESPACES)[number];

const HEAVY_NAMESPACE_SET: ReadonlySet<string> = new Set(HEAVY_I18N_NAMESPACES);
const CORE_NAMESPACE_SET: ReadonlySet<string> = new Set(CORE_I18N_NAMESPACES);

type ResourceBundle = Record<string, unknown>;
type CoreBundleMap = Record<CoreI18nNamespace, ResourceBundle>;
type NamespaceLoader = () => Promise<ResourceBundle>;

export interface I18nLoaderTable {
  loadEnUsCore: () => Promise<CoreBundleMap>;
  heavy: Record<SupportedLanguage, Record<HeavyI18nNamespace, NamespaceLoader>>;
}

function unwrapJsonModule(mod: { default?: ResourceBundle } | ResourceBundle): ResourceBundle {
  if (mod && typeof mod === "object" && "default" in mod && mod.default && typeof mod.default === "object") {
    return mod.default as ResourceBundle;
  }
  return mod as ResourceBundle;
}

const DEFAULT_LOADERS: I18nLoaderTable = {
  loadEnUsCore: () => import("./locales/en-US/core").then((m) => m.EN_US_CORE_BUNDLES),
  heavy: {
    "zh-CN": {
      board: () => import("./locales/zh-CN/board.json").then(unwrapJsonModule),
      boardManagement: () => import("./locales/zh-CN/board-management.json").then(unwrapJsonModule),
      distill: () => import("./overlay/locales/zh-CN/distill.json").then(unwrapJsonModule),
      fileManager: () => import("./overlay/locales/zh-CN/fileManager.json").then(unwrapJsonModule),
      settings: () => import("./overlay/locales/zh-CN/settings.json").then(unwrapJsonModule),
      storage: () => import("./overlay/locales/zh-CN/storage.json").then(unwrapJsonModule),
      tavern: () => import("./overlay/locales/zh-CN/tavern.json").then(unwrapJsonModule),
      translator: () => import("./overlay/locales/zh-CN/translator.json").then(unwrapJsonModule),
      workspace: () => import("./overlay/locales/zh-CN/workspace.json").then(unwrapJsonModule),
    },
    "en-US": {
      board: () => import("./locales/en-US/board.json").then(unwrapJsonModule),
      boardManagement: () => import("./locales/en-US/board-management.json").then(unwrapJsonModule),
      distill: () => import("./overlay/locales/en-US/distill.json").then(unwrapJsonModule),
      fileManager: () => import("./overlay/locales/en-US/fileManager.json").then(unwrapJsonModule),
      settings: () => import("./overlay/locales/en-US/settings.json").then(unwrapJsonModule),
      storage: () => import("./overlay/locales/en-US/storage.json").then(unwrapJsonModule),
      tavern: () => import("./overlay/locales/en-US/tavern.json").then(unwrapJsonModule),
      translator: () => import("./overlay/locales/en-US/translator.json").then(unwrapJsonModule),
      workspace: () => import("./overlay/locales/en-US/workspace.json").then(unwrapJsonModule),
    },
  },
};

export function normalizeSupportedLanguage(language: string | null | undefined): SupportedLanguage {
  if (!language) return "zh-CN";
  if (language === "en-US" || language.toLowerCase().startsWith("en")) {
    return "en-US";
  }
  return "zh-CN";
}

function getInitialLanguage(): SupportedLanguage {
  if (typeof window === "undefined") {
    return "zh-CN";
  }

  try {
    const fromStorage = window.localStorage.getItem("lang");
    if (fromStorage === "zh-CN" || fromStorage === "en-US") {
      return fromStorage;
    }
  } catch {
    // A site that cannot use storage can still preview and export a local reading style.
  }

  const browserLanguage = window.navigator.language;
  return browserLanguage.startsWith("zh") ? "zh-CN" : "en-US";
}

export interface I18nLoaderController {
  isCoreLoaded(language: SupportedLanguage): boolean;
  areNamespacesLoaded(namespaces: readonly string[], language?: string): boolean;
  hasFallbackLoaded(namespaces: readonly string[], language?: string): boolean;
  ensureCoreLanguage(language?: string): Promise<void>;
  ensureNamespaces(namespaces: readonly string[], language?: string): Promise<void>;
  switchLanguage(language: string): Promise<boolean>;
  getRequestedHeavyNamespaces(): ReadonlySet<HeavyI18nNamespace>;
}

export function createI18nLoaderController(
  instance: I18nInstance,
  loaders: I18nLoaderTable,
  rawChangeLanguage: I18nInstance["changeLanguage"],
): I18nLoaderController {
  const inFlight = new Map<string, Promise<void>>();
  const requestedHeavy = new Set<HeavyI18nNamespace>();
  let switchGeneration = 0;

  function isCoreLoaded(language: SupportedLanguage): boolean {
    return CORE_I18N_NAMESPACES.every((ns) => instance.hasResourceBundle(language, ns));
  }

  function loadCore(language: SupportedLanguage): Promise<void> {
    if (language === "zh-CN" || isCoreLoaded(language)) {
      return Promise.resolve();
    }
    const key = `${language}:__core__`;
    const existing = inFlight.get(key);
    if (existing) return existing;

    const promise = loaders
      .loadEnUsCore()
      .then((bundles) => {
        for (const ns of CORE_I18N_NAMESPACES) {
          instance.addResourceBundle(language, ns, bundles[ns], true, true);
        }
        inFlight.delete(key);
      })
      .catch((error) => {
        inFlight.delete(key);
        throw error;
      });
    inFlight.set(key, promise);
    return promise;
  }

  function loadHeavySingle(language: SupportedLanguage, ns: HeavyI18nNamespace): Promise<void> {
    if (instance.hasResourceBundle(language, ns)) {
      return Promise.resolve();
    }
    const key = `${language}:${ns}`;
    const existing = inFlight.get(key);
    if (existing) return existing;

    const loader = loaders.heavy[language][ns];
    const promise = loader()
      .then((bundle) => {
        instance.addResourceBundle(language, ns, bundle, true, true);
        inFlight.delete(key);
      })
      .catch((error) => {
        inFlight.delete(key);
        throw error;
      });
    inFlight.set(key, promise);
    return promise;
  }

  function areNamespacesLoaded(namespaces: readonly string[], language?: string): boolean {
    const target = normalizeSupportedLanguage(language ?? instance.resolvedLanguage ?? instance.language);
    for (const ns of namespaces) {
      if (CORE_NAMESPACE_SET.has(ns) || HEAVY_NAMESPACE_SET.has(ns)) {
        if (!instance.hasResourceBundle(target, ns)) return false;
      }
    }
    return true;
  }

  function hasFallbackLoaded(namespaces: readonly string[], language?: string): boolean {
    const target = normalizeSupportedLanguage(language ?? instance.resolvedLanguage ?? instance.language);
    if (target === "zh-CN") return true;
    for (const ns of namespaces) {
      if (HEAVY_NAMESPACE_SET.has(ns) && !instance.hasResourceBundle("zh-CN", ns)) {
        return false;
      }
    }
    return true;
  }

  function ensureCoreLanguage(language?: string): Promise<void> {
    const target = normalizeSupportedLanguage(language ?? instance.resolvedLanguage ?? instance.language);
    return loadCore(target);
  }

  function ensureNamespaces(namespaces: readonly string[], language?: string): Promise<void> {
    const target = normalizeSupportedLanguage(language ?? instance.resolvedLanguage ?? instance.language);
    const tasks: Promise<void>[] = [];
    let needCore = false;

    for (const ns of namespaces) {
      if (CORE_NAMESPACE_SET.has(ns)) {
        if (target !== "zh-CN") needCore = true;
        continue;
      }
      if (!HEAVY_NAMESPACE_SET.has(ns)) {
        continue;
      }
      const heavyNs = ns as HeavyI18nNamespace;
      requestedHeavy.add(heavyNs);
      tasks.push(loadHeavySingle(target, heavyNs));
      // Keep Chinese fallback populated whenever English uses a lazy namespace.
      if (target !== "zh-CN") {
        tasks.push(loadHeavySingle("zh-CN", heavyNs));
      }
    }

    if (needCore) {
      tasks.push(loadCore(target));
    }

    if (tasks.length === 0) {
      return Promise.resolve();
    }
    return Promise.all(tasks).then(() => undefined);
  }

  async function switchLanguage(language: string): Promise<boolean> {
    const target = normalizeSupportedLanguage(language);
    const generation = ++switchGeneration;

    // Collect all heavy namespaces already requested or present in the store so
    // switching language updates every active surface atomically without raw keys.
    const heavyToLoad = new Set<HeavyI18nNamespace>(requestedHeavy);
    for (const ns of HEAVY_I18N_NAMESPACES) {
      if (instance.hasResourceBundle("zh-CN", ns) || instance.hasResourceBundle("en-US", ns)) {
        heavyToLoad.add(ns);
        requestedHeavy.add(ns);
      }
    }

    const tasks: Promise<void>[] = [loadCore(target)];
    for (const ns of heavyToLoad) {
      tasks.push(loadHeavySingle(target, ns));
      if (target !== "zh-CN") {
        tasks.push(loadHeavySingle("zh-CN", ns));
      }
    }

    await Promise.all(tasks);
    if (generation !== switchGeneration) {
      return false;
    }
    await rawChangeLanguage.call(instance, target);
    return true;
  }

  return {
    isCoreLoaded,
    areNamespacesLoaded,
    hasFallbackLoaded,
    ensureCoreLanguage,
    ensureNamespaces,
    switchLanguage,
    getRequestedHeavyNamespaces: () => requestedHeavy,
  };
}

const initialLanguage = getInitialLanguage();

// Synchronous initialization with zh-CN core resources guarantees:
// 1. i18n.isInitialized === true immediately after module evaluation (zero FOUC)
// 2. All 11 overlay Distill modules can synchronously call i18n.addResourceBundle(...)
// 3. Node tests (e.g. cli-provider.test.ts) can synchronously read core keys
void i18n.use(initReactI18next).init({
  initImmediate: false,
  resources: {
    "zh-CN": {
      cli: zhCNCli,
      common: zhCNCommon,
      input: zhCNInput,
      markdown: zhCNMarkdown,
      message: zhCNMessage,
      page: zhCNPage,
      reading: zhCNReading,
    },
  },
  lng: initialLanguage,
  fallbackLng: "zh-CN",
  supportedLngs: [...SUPPORTED_LANGUAGES],
  load: "currentOnly",
  defaultNS: "common",
  ns: [...CORE_I18N_NAMESPACES],
  interpolation: {
    escapeValue: false,
  },
  react: {
    useSuspense: false,
    bindI18n: "languageChanged loaded",
    bindI18nStore: "added",
  },
});

const rawChangeLanguage = i18n.changeLanguage.bind(i18n);
const rawLoadNamespaces = i18n.loadNamespaces.bind(i18n);

const defaultController = createI18nLoaderController(i18n, DEFAULT_LOADERS, rawChangeLanguage);

// Wrap changeLanguage and loadNamespaces so legacy callers and react-i18next's
// automatic namespace hook seamlessly use deduplicated lazy loading & generation commit.
i18n.changeLanguage = ((lng?: string, callback?: Parameters<I18nInstance["changeLanguage"]>[1]) => {
  if (!lng) {
    return rawChangeLanguage(lng, callback);
  }
  const promise = defaultController
    .switchLanguage(lng)
    .then(() => i18n.getFixedT(i18n.language));
  if (callback) {
    promise.then(
      (t) => callback(null, t),
      (err) => callback(err, i18n.t),
    );
  }
  return promise;
}) as I18nInstance["changeLanguage"];

i18n.loadNamespaces = ((ns: string | readonly string[], callback?: (err?: unknown) => void) => {
  const list = Array.isArray(ns) ? ns : [ns];
  const hasManaged = list.some((item) => HEAVY_NAMESPACE_SET.has(item) || CORE_NAMESPACE_SET.has(item));
  if (!hasManaged) {
    return rawLoadNamespaces(ns, callback);
  }
  const promise = defaultController.ensureNamespaces(list).then(() => rawLoadNamespaces(ns));
  if (callback) {
    promise.then(
      () => callback(),
      (err) => callback(err),
    );
  }
  return promise;
}) as I18nInstance["loadNamespaces"];

void i18n.on("languageChanged", (language) => {
  if (typeof window !== "undefined") {
    try {
      window.localStorage.setItem("lang", language);
    } catch {
      // The selected language still applies to this page.
    }
  }
});

// Start fetching the single en-US core chunk immediately in parallel if the browser/storage
// requested English on boot. zh-CN is already synchronously bundled (0 RTT).
if (typeof window !== "undefined" && initialLanguage === "en-US") {
  void defaultController.ensureCoreLanguage("en-US").catch(() => {
    // Fallback remains zh-CN until retried.
  });
}

export function ensureI18nCoreReady(language?: string): Promise<void> {
  return defaultController.ensureCoreLanguage(language);
}

export function ensureI18nNamespaces(
  namespaces: readonly string[],
  language?: string,
): Promise<void> {
  return defaultController.ensureNamespaces(namespaces, language);
}

export function switchI18nLanguage(language: string): Promise<boolean> {
  return defaultController.switchLanguage(language);
}

export function areI18nNamespacesLoaded(namespaces: readonly string[], language?: string): boolean {
  return defaultController.areNamespacesLoaded(namespaces, language);
}

export function useI18nCoreReady(): boolean {
  const currentLang = normalizeSupportedLanguage(i18n.resolvedLanguage ?? i18n.language);
  const [ready, setReady] = React.useState<boolean>(() => defaultController.isCoreLoaded(currentLang));

  React.useEffect(() => {
    if (defaultController.isCoreLoaded(currentLang)) {
      setReady(true);
      return;
    }
    let cancelled = false;
    defaultController
      .ensureCoreLanguage(currentLang)
      .then(() => {
        if (!cancelled) setReady(true);
      })
      .catch(() => {
        // Never block the app indefinitely on a transient core chunk failure; zh-CN fallback is loaded.
        if (!cancelled) setReady(true);
      });
    return () => {
      cancelled = true;
    };
  }, [currentLang]);

  return ready;
}

export interface UseI18nNamespacesResult {
  ready: boolean;
  error: unknown;
  retry: () => void;
}

export function useI18nNamespaces(namespaces: readonly string[]): UseI18nNamespacesResult {
  const nsKey = namespaces.join(",");
  const stableNamespaces = React.useMemo(() => (nsKey ? nsKey.split(",") : []), [nsKey]);
  const [lang, setLang] = React.useState<SupportedLanguage>(() =>
    normalizeSupportedLanguage(i18n.resolvedLanguage ?? i18n.language),
  );
  const [attempt, setAttempt] = React.useState(0);
  const [error, setError] = React.useState<unknown>(null);
  const [tick, setTick] = React.useState(0);

  React.useEffect(() => {
    const onLanguageChanged = (nextLng: string) => {
      setLang(normalizeSupportedLanguage(nextLng));
    };
    const onStoreAdded = () => {
      setTick((value) => value + 1);
    };
    i18n.on("languageChanged", onLanguageChanged);
    i18n.store?.on("added", onStoreAdded);
    return () => {
      i18n.off("languageChanged", onLanguageChanged);
      i18n.store?.off("added", onStoreAdded);
    };
  }, []);

  const ready = React.useMemo(() => {
    void tick;
    return defaultController.areNamespacesLoaded(stableNamespaces, lang);
  }, [lang, stableNamespaces, tick]);

  const fallbackReady = React.useMemo(() => {
    void tick;
    return defaultController.hasFallbackLoaded(stableNamespaces, lang);
  }, [lang, stableNamespaces, tick]);

  React.useEffect(() => {
    if ((ready && fallbackReady) || stableNamespaces.length === 0) {
      setError(null);
      return;
    }
    let cancelled = false;
    setError(null);
    defaultController
      .ensureNamespaces(stableNamespaces, lang)
      .then(() => {
        if (!cancelled) {
          setError(null);
          setTick((value) => value + 1);
        }
      })
      .catch((caught) => {
        if (!cancelled) {
          setError(caught);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [attempt, fallbackReady, lang, ready, stableNamespaces]);

  const retry = React.useCallback(() => {
    setAttempt((value) => value + 1);
  }, []);

  return { ready, error, retry };
}

export default i18n;
