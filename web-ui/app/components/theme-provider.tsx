import { createContext, useCallback, useContext, useEffect, useMemo, useState } from "react";

export type ThemeMode = "dark" | "light" | "system";
export type Theme = ThemeMode;
export type ColorTheme = "default" | "claude" | "t3-chat" | "mono" | "bubblegum" | "custom";

export const COLOR_THEMES: ColorTheme[] = [
  "default",
  "claude",
  "t3-chat",
  "mono",
  "bubblegum",
  "custom",
];

const COLOR_THEME_STORAGE_SUFFIX = "-color";
const CUSTOM_THEME_LIGHT_STORAGE_SUFFIX = "-custom-light";
const CUSTOM_THEME_DARK_STORAGE_SUFFIX = "-custom-dark";
const CUSTOM_THEME_SOURCE_STORAGE_SUFFIX = "-custom-source";
const CUSTOM_THEME_STYLE_ID = "rikkihub-custom-theme";

type ThemeProviderProps = {
  children: React.ReactNode;
  defaultTheme?: ThemeMode;
  defaultColorTheme?: ColorTheme;
  storageKey?: string;
};

export type CustomThemeCss = {
  light: string;
  dark: string;
  source?: string;
};

export const iconPacks = ["line", "physical"] as const;
type IconPack = typeof iconPacks[number];

export const designIcons = {
  square: "line",
  classic: "physical",
} satisfies Record<string, IconPack>;

export type Appearance = {
  design: keyof typeof designIcons;
  icons: "auto" | IconPack;
  amoled: boolean;
  replacements: Record<string, string>;
};

const plain: Appearance = { design: "square", icons: "auto", amoled: false, replacements: {} };

function readThemeValue(key: string) {
  try {
    return localStorage.getItem(key);
  } catch {
    return null;
  }
}

function readAppearance(key: string): Appearance {
  try {
    const value = JSON.parse(localStorage.getItem(key) ?? "{}");
    const replacements = Object.fromEntries(
      Object.entries(value.replacements ?? {}).filter((pair): pair is [string, string] =>
        typeof pair[1] === "string" && pair[1].length < 100000 && /^data:image\/png;base64,[A-Za-z0-9+/]+=*$/.test(pair[1]),
      ),
    );
    return {
      design: Object.hasOwn(designIcons, value.design) ? value.design : plain.design,
      icons: iconPacks.includes(value.icons) ? value.icons : "auto",
      amoled: value.amoled === true,
      replacements,
    };
  } catch {
    return plain;
  }
}

type ThemeProviderState = {
  appearance: Appearance;
  iconPack: IconPack;
  setAppearance: (value: Appearance) => void;
  theme: ThemeMode;
  setTheme: (theme: ThemeMode) => void;
  colorTheme: ColorTheme;
  setColorTheme: (theme: ColorTheme) => void;
  customThemeCss: CustomThemeCss;
  setCustomThemeCss: (theme: CustomThemeCss) => void;
};

const initialState: ThemeProviderState = {
  appearance: plain,
  iconPack: designIcons[plain.design],
  setAppearance: () => {},
  theme: "system",
  colorTheme: "default",
  customThemeCss: {
    light: "",
    dark: "",
  },
  setTheme: () => null,
  setColorTheme: () => null,
  setCustomThemeCss: () => null,
};

const ThemeProviderContext = createContext<ThemeProviderState>(initialState);

function isThemeMode(value: string | null): value is ThemeMode {
  return value === "light" || value === "dark" || value === "system";
}

function isColorTheme(value: string | null): value is ColorTheme {
  return !!value && COLOR_THEMES.includes(value as ColorTheme);
}

function removeBlacklistedCss(value: string): string {
  return value
    .replace(/@theme\s+inline\s*\{[\s\S]*?\}/g, "")
    .replace(/(^|\n)\s*body\s*\{[\s\S]*?\}/g, "")
    .trim();
}

function scopeCustomThemeCss(value: string, mode: "light" | "dark"): string {
  const trimmed = value.trim();
  if (!trimmed) {
    return "";
  }

  const filtered = removeBlacklistedCss(trimmed);
  if (!filtered) {
    return "";
  }

  if (mode === "light") {
    const scoped = filtered.replace(
      /(^|\n)\s*:root(?!\.dark)(?!\[data-theme="custom"\])\s*\{/g,
      '$1:root[data-theme="custom"] {',
    );

    if (/:root\[data-theme="custom"\]\s*\{/.test(scoped)) {
      return scoped;
    }

    return `:root[data-theme="custom"] {\n${filtered}\n}`;
  }

  const scopedDarkRoot = filtered.replace(
    /(^|\n)\s*:root\.dark(?!\[data-theme="custom"\])\s*\{/g,
    '$1:root.dark[data-theme="custom"] {',
  );
  const scoped = scopedDarkRoot.replace(
    /(^|\n)\s*\.dark(?![a-zA-Z0-9_-])\s*\{/g,
    '$1:root.dark[data-theme="custom"] {',
  );

  if (/:root\.dark\[data-theme="custom"\]\s*\{/.test(scoped)) {
    return scoped;
  }

  return `:root.dark[data-theme="custom"] {\n${filtered}\n}`;
}

export function ThemeProvider({
  children,
  defaultTheme = "system",
  defaultColorTheme = "default",
  storageKey = "vite-ui-theme",
  ...props
}: ThemeProviderProps) {
  const colorThemeStorageKey = `${storageKey}${COLOR_THEME_STORAGE_SUFFIX}`;
  const customThemeLightStorageKey = `${storageKey}${CUSTOM_THEME_LIGHT_STORAGE_SUFFIX}`;
  const customThemeDarkStorageKey = `${storageKey}${CUSTOM_THEME_DARK_STORAGE_SUFFIX}`;
  const customThemeSourceStorageKey = `${storageKey}${CUSTOM_THEME_SOURCE_STORAGE_SUFFIX}`;

  const appearanceKey = storageKey + "-appearance";
  const [appearance, updateAppearance] = useState(() => readAppearance(appearanceKey));
  const iconPack = appearance.icons === "auto" ? designIcons[appearance.design] : appearance.icons;
  const setAppearance = useCallback((value: Appearance) => {
    localStorage.setItem(appearanceKey, JSON.stringify(value));
    updateAppearance(value);
  }, [appearanceKey]);

  useEffect(() => {
    const root = document.documentElement;
    root.dataset.design = appearance.design;
    root.dataset.icons = iconPack;
    root.toggleAttribute("data-amoled", appearance.amoled);
  }, [appearance, iconPack]);

  const [theme, setTheme] = useState<ThemeMode>(() => {
    const stored = readThemeValue(storageKey);
    return isThemeMode(stored) ? stored : defaultTheme;
  });

  const [colorTheme, setColorTheme] = useState<ColorTheme>(() => {
    const stored = readThemeValue(colorThemeStorageKey);
    return isColorTheme(stored) ? stored : defaultColorTheme;
  });

  const [customThemeCss, setCustomThemeCss] = useState<CustomThemeCss>(() => ({
    light: readThemeValue(customThemeLightStorageKey) ?? "",
    dark: readThemeValue(customThemeDarkStorageKey) ?? "",
    source: readThemeValue(customThemeSourceStorageKey) ?? undefined,
  }));

  useEffect(() => {
    const root = window.document.documentElement;
    const mediaQuery = window.matchMedia("(prefers-color-scheme: dark)");

    const applyMode = (mode: ThemeMode) => {
      root.classList.remove("light", "dark");

      if (mode === "system") {
        root.classList.add(mediaQuery.matches ? "dark" : "light");
        return;
      }

      root.classList.add(mode);
    };

    applyMode(theme);

    if (theme !== "system") {
      return;
    }

    const onSystemThemeChange = () => {
      applyMode("system");
    };

    mediaQuery.addEventListener("change", onSystemThemeChange);

    return () => {
      mediaQuery.removeEventListener("change", onSystemThemeChange);
    };
  }, [theme]);

  useEffect(() => {
    const root = window.document.documentElement;
    root.dataset.theme = colorTheme;
  }, [colorTheme]);

  useEffect(() => {
    const lightCss = scopeCustomThemeCss(customThemeCss.light, "light");
    const darkCss = scopeCustomThemeCss(customThemeCss.dark, "dark");
    const cssBlocks = [lightCss, darkCss].filter(Boolean).join("\n\n");

    const existingStyle = document.getElementById(CUSTOM_THEME_STYLE_ID);

    if (!cssBlocks) {
      existingStyle?.remove();
      return;
    }

    const styleElement = existingStyle ?? document.createElement("style");
    styleElement.id = CUSTOM_THEME_STYLE_ID;
    styleElement.textContent = cssBlocks;

    if (!existingStyle) {
      document.head.appendChild(styleElement);
    }
  }, [customThemeCss.dark, customThemeCss.light]);

  const setThemeValue = useCallback(
    (theme: ThemeMode) => {
      localStorage.setItem(storageKey, theme);
      setTheme(theme);
    },
    [storageKey],
  );

  const setColorThemeValue = useCallback(
    (theme: ColorTheme) => {
      localStorage.setItem(colorThemeStorageKey, theme);
      setColorTheme(theme);
    },
    [colorThemeStorageKey],
  );

  const setCustomThemeCssValue = useCallback(
    (themeCss: CustomThemeCss) => {
      const changes = [
        [customThemeLightStorageKey, themeCss.light],
        [customThemeDarkStorageKey, themeCss.dark],
        [customThemeSourceStorageKey, themeCss.source],
      ] as const;
      const previous = changes.map(([key]) => localStorage.getItem(key));
      let written = 0;
      try {
        for (const [key, value] of changes) {
          if (value === undefined) localStorage.removeItem(key);
          else localStorage.setItem(key, value);
          written++;
        }
      } catch (error) {
        for (let i = written - 1; i >= 0; i--) {
          const [key] = changes[i];
          const value = previous[i];
          if (value === null) localStorage.removeItem(key);
          else localStorage.setItem(key, value);
        }
        throw error;
      }
      setCustomThemeCss(themeCss);
    },
    [customThemeDarkStorageKey, customThemeLightStorageKey, customThemeSourceStorageKey],
  );

  const value = useMemo<ThemeProviderState>(
    () => ({
      appearance,
      iconPack,
      setAppearance,
      theme,
      colorTheme,
      customThemeCss,
      setTheme: setThemeValue,
      setColorTheme: setColorThemeValue,
      setCustomThemeCss: setCustomThemeCssValue,
    }),
    [appearance, iconPack, setAppearance, colorTheme, customThemeCss, setColorThemeValue, setCustomThemeCssValue, setThemeValue, theme],
  );

  return (
    <ThemeProviderContext.Provider {...props} value={value}>
      {iconPack === "physical" && (
        <svg className="pointer-events-none absolute size-0" aria-hidden>
          <defs>
            {[
              ["rk-metal-day", "#89979d", "#4e6068", "#364348"],
              ["rk-metal-night", "#c3cece", "#a7b5b9", "#8e9c9d"],
              ["rk-metal-cap", "#f5f8f9", "#d8e1e4", "#a8b4b9"],
            ].map(([id, glint, face, shade]) => (
              <linearGradient key={id} id={id} gradientUnits="userSpaceOnUse" x1="0" y1="1" x2="0" y2="23">
                <stop stopColor={glint} />
                <stop offset="44%" stopColor={face} />
                <stop offset="54%" stopColor={shade} />
                <stop offset="94%" stopColor={face} />
              </linearGradient>
            ))}
          </defs>
        </svg>
      )}
      {children}
    </ThemeProviderContext.Provider>
  );
}

export const useTheme = () => {
  const context = useContext(ThemeProviderContext);

  if (context === undefined) throw new Error("useTheme must be used within a ThemeProvider");

  return context;
};
