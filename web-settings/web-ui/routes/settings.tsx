import { useSettingsDraft } from "@overlay/hooks/use-settings-draft";
import * as React from "react";
import { NavLink, Outlet, Link, useLocation } from "react-router";
import { ArrowLeft, Menu } from "lucide-react";
import { AppearanceIcon, settingIcons } from "~/components/appearance-icon";
import { I18nRouteGate, LazyBoundary } from "~/components/lazy-boundary";
import { Sheet, SheetContent, SheetTitle } from "~/components/ui/sheet";
import { useTranslation } from "react-i18next";

const ScriptManager = React.lazy(() =>
  import("@overlay/components/tavern/tavern-scripts").then((m) => ({ default: m.ScriptManager })),
);

const SETTINGS_I18N_NAMESPACES = ["settings", "tavern", "workspace"] as const;

import { hasCapability, isDistillAvailable } from "~/lib/runtime-capabilities";
import { useChatInputStore, useSettingsStore } from "~/stores";
import { Button } from "~/components/ui/button";
import { cn } from "~/lib/utils";
import type { Settings } from "~/types";

const NAV_GROUPS = [
  {
    title: "nav.conversation",
    items: [
      { to: "/settings/assistants", slot: "setting_page_assistant", capability: "assistants" },
      { to: "/settings/subagent-presets", slot: "subagent_library_page_title", capability: "subagentPresets" },
      { to: "/settings/extensions", slot: "web_extensions", capability: "extensions" },
      { to: "/settings/global-memory", slot: "global_memory_title", capability: "memory" },
      { to: "/settings/compression", slot: "setting_compression_title", capability: "compression" },
    ],
  },
  {
    title: "nav.services",
    items: [
      { to: "/settings/models", slot: "setting_page_models", capability: "models" },
      { to: "/settings/providers", slot: "setting_page_providers", capability: "providers" },
      { to: "/settings/cache-keep-alive", slot: "setting_page_cache_keep_alive", capability: "cacheKeepAlive" },
      { to: "/settings/skills", slot: "extensions_page_agent_skills", capability: "skills" },
      { to: "/settings/tool-execution", slot: "setting_page_tools", capability: "toolExecution" },
      { to: "/settings/prompt-templates", slot: "prompt_tpl_title", capability: "promptTemplates" },
      { to: "/settings/stats", slot: "web_stats", capability: "stats" },
      { to: "/settings/lan-sync", slot: "lan_sync_title", capability: "lanSync" },
    ],
  },
  {
    title: "nav.tavern",
    items: [
      { to: "/settings/characters", slot: "character_page_title", capability: "tavern" },
      { to: "/settings/persona", slot: "persona_page_title", capability: "tavern" },
    ],
  },
  {
    title: "nav.writing",
    items: [
      { to: "/settings/prompt-polish", slot: "prompt_polish_title", capability: "promptPolish" },
      { to: "/settings/tuiqiao", slot: "tuiqiao_title", capability: "tuiqiao" },
      { to: "/settings/zaizao", slot: "zaizao_title", capability: "zaizao" },
      { to: "/settings/qubagu", slot: "qubagu_title", capability: "qubagu" },
      { to: "/settings/distill", slot: "distill_title", capability: "distill" },
    ],
  },
] as const;

export function getVisibleSettingsNavGroups(
  settings: Pick<Settings, "runtime" | "distillAvailable"> | null | undefined,
) {
  return NAV_GROUPS.map((group) => ({
    title: group.title,
    items: group.items.filter((item) =>
      item.capability === "distill"
        ? isDistillAvailable(settings)
        : hasCapability(settings, item.capability),
    ),
    showGlobalScripts: group.title === "nav.tavern" && hasCapability(settings, "tavern"),
  })).filter((group) => group.items.length > 0 || group.showGlobalScripts);
}

export type DrawerCloseReason = "dismiss" | "navigate" | "scripts";

export function findDrawerFocusTarget(container: ParentNode | null): HTMLElement | null {
  if (!container) return null;
  const nav =
    typeof Element !== "undefined" && container instanceof Element && container.matches(".rk-settings-nav")
      ? container
      : container.querySelector(".rk-settings-nav") ?? container;
  return (
    nav.querySelector<HTMLElement>('[aria-current="page"], [data-active="true"]') ??
    nav.querySelector<HTMLElement>("a[href], button")
  );
}

export function focusSettingsMain(content: HTMLElement | null): HTMLElement | null {
  if (!content) return null;
  const heading = content.querySelector<HTMLElement>("h1");
  if (heading) {
    heading.tabIndex = -1;
    heading.focus({ preventScroll: true });
    return heading;
  }
  const control = content.querySelector<HTMLElement>(
    'a[href], button:not(:disabled), input:not(:disabled), select:not(:disabled), textarea:not(:disabled), [tabindex]:not([tabindex="-1"])',
  );
  if (control) {
    control.focus({ preventScroll: true });
    return control;
  }
  content.focus({ preventScroll: true });
  return content;
}

export function handleDrawerOpenAutoFocus(event: Event): HTMLElement | null {
  const target = findDrawerFocusTarget((event.currentTarget ?? event.target) as ParentNode | null);
  if (!target) return null;
  event.preventDefault();
  target.focus();
  return target;
}

export function handleDrawerCloseAutoFocus(
  event: Event,
  reason: DrawerCloseReason,
  trigger: HTMLElement | null,
  main: HTMLElement | null,
): HTMLElement | null {
  event.preventDefault();
  if (reason === "dismiss") {
    trigger?.focus({ preventScroll: true });
    return trigger;
  }
  if (reason === "navigate") {
    const active = typeof document !== "undefined" ? document.activeElement : null;
    const body = typeof document !== "undefined" ? document.body : null;
    if (!active || active === body) {
      return focusSettingsMain(main);
    }
  }
  return null;
}

export default function SettingsLayout() {
  return (
    <I18nRouteGate namespaces={SETTINGS_I18N_NAMESPACES}>
      <SettingsLayoutContent />
    </I18nRouteGate>
  );
}

function SettingsLayoutContent() {
  const chatPath = useChatInputStore(state => state.chatPath);
  const settings = useSettingsStore(state => state.settings);
  const visibleGroups = React.useMemo(() => getVisibleSettingsNavGroups(settings), [settings]);
  const { t } = useTranslation("settings");

  const [open, setOpen] = React.useState(false);
  const [scripts, setScripts] = React.useState(false);
  const { t: tavern } = useTranslation("tavern");
  const { pathname, key, search } = useLocation();
  const extensionChild = pathname === "/settings/world-info" || pathname.startsWith("/settings/lorebooks/");
  const section = extensionChild ? "/settings/extensions" : pathname;
  const main = React.useRef<HTMLElement>(null);
  const menu = React.useRef<HTMLButtonElement>(null);
  const destination = React.useRef<string | null>(null);
  const drawerClose = React.useRef<DrawerCloseReason>("dismiss");
  const returnFocus = React.useRef(new Map<string, HTMLElement>());

  function rememberNavigation(event: React.MouseEvent<HTMLElement>) {
    if (event.button !== 0 || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
    const link = (event.target as Element).closest<HTMLAnchorElement>("a[href]");
    if (!link) return;
    if (open) drawerClose.current = "navigate";
    destination.current = link.pathname;
    returnFocus.current.set(key, open ? menu.current! : link);
  }

  React.useEffect(() => {
    const target = destination.current;
    destination.current = null;
    if (target !== pathname) {
      returnFocus.current.get(key)?.focus({ preventScroll: true });
      returnFocus.current.delete(key);
      return;
    }

    const content = main.current!;
    const focusTitle = () => {
      const heading = content.querySelector("h1");
      if (!heading) return false;
      heading.tabIndex = -1;
      heading.focus({ preventScroll: true });
      return true;
    };
    if (focusTitle()) return;

    // A slow first snapshot can delay the heading. Stop following it once the user moves on.
    content.focus({ preventScroll: true });
    const observer = new MutationObserver(() => {
      if (document.activeElement !== content || focusTitle()) observer.disconnect();
    });
    observer.observe(content, { childList: true, subtree: true });
    return () => observer.disconnect();
  }, [key, pathname]);

  useSettingsPosition(main, pathname + search);

  const current = visibleGroups.map(group => group.items).flat()
    .find(item => section === item.to || section.startsWith(item.to + "/"));

  const navigation = (
    <nav className="rk-settings-nav" aria-label={t("nav.title")} onClickCapture={rememberNavigation}>
      {visibleGroups.map(group => (
        <section key={group.title}>
          <h2 className="mb-1 px-2 text-xs font-medium text-muted-foreground">{t(group.title)}</h2>
          {group.items.map(item => (
            <NavLink
              key={item.to}
              to={extensionChild && item.to === section ? "/settings/extensions?tab=lorebook" : item.to}
              data-active={item.to === current?.to ? "true" : undefined}
              onClick={() => setOpen(false)}
              className={({ isActive }) => cn(
                "flex items-center gap-2 rounded-md px-2 text-sm transition-colors",
                isActive || item.to === section ? "bg-accent font-semibold text-accent-foreground" : "hover:bg-accent/60",
              )}
            >
              <AppearanceIcon slot={`settings/${item.slot}`} className="size-5 shrink-0" />
              {t(`nav.${settingIcons[item.slot][0]}`)}
            </NavLink>
          ))}
          {group.showGlobalScripts && (
            <button
              className="flex w-full items-center gap-2 rounded-md px-2 py-2 text-sm hover:bg-accent/60"
              type="button"
              onClick={() => {
                if (open) drawerClose.current = "scripts";
                setOpen(false);
                setScripts(true);
              }}
            >
              <AppearanceIcon slot="settings/tavern_global_scripts" className="size-5 shrink-0" />
              {tavern("scripts.globalTitle")}
            </button>
          )}
        </section>
      ))}
    </nav>
  );
  return (
    <div className="rk-management min-h-svh">
      <a
        href="#settings-content"
        className="sr-only focus:not-sr-only focus:fixed focus:top-1 focus:left-2 focus:z-30 focus:rounded-md focus:bg-background focus:px-3 focus:py-2 focus:ring-2 focus:ring-ring"
      >
        {t("common:web_navigation.skip_to_content")}
      </a>
      <header className="rk-tool-bar sticky top-0 z-20">
        <div className="flex h-12 w-full items-center gap-3 px-4">
          <Button variant="ghost" size="sm" asChild>
            <Link to={chatPath}><ArrowLeft className="size-4" />{t("nav.back_to_chat")}</Link>
          </Button>
          <h1 className="hidden text-sm font-semibold md:block">{t("nav.title")}</h1>
          <Button
            ref={menu}
            variant="ghost"
            size="sm"
            className="ml-auto md:hidden"
            onClick={() => {
              drawerClose.current = "dismiss";
              setOpen(true);
            }}
          >
            <Menu /> {t(current ? `nav.${settingIcons[current.slot][0]}` : "nav.title")}
          </Button>
        </div>
      </header>
      <div className="grid w-full md:grid-cols-[12.5rem_minmax(0,1fr)]">
        <aside className="sticky top-12 hidden h-[calc(100svh-3rem)] overflow-y-auto px-3 py-3 md:block">
          {navigation}
        </aside>
        <main
          ref={main}
          id="settings-content"
          tabIndex={-1}
          aria-label={t(current ? `nav.${settingIcons[current.slot][0]}` : "nav.title")}
          className="min-w-0 scroll-mt-12 px-4 py-4 lg:px-6 [&_h1:focus-visible]:outline-2 [&_h1:focus-visible]:outline-offset-2 [&_h1:focus-visible]:outline-ring"
        >
          <Outlet />
        </main>
      </div>
      {scripts && (
        <LazyBoundary>
          <ScriptManager onClose={() => setScripts(false)} />
        </LazyBoundary>
      )}
      <Sheet open={open} onOpenChange={setOpen}>
        <SheetContent
          side="left"
          className="w-64 overflow-y-auto px-4 py-5"
          onOpenAutoFocus={(event) => {
            drawerClose.current = "dismiss";
            handleDrawerOpenAutoFocus(event);
          }}
          onCloseAutoFocus={(event) => {
            const reason = drawerClose.current;
            drawerClose.current = "dismiss";
            if (reason === "navigate") {
              const active = typeof document !== "undefined" ? document.activeElement : null;
              if (!active || active === document.body) destination.current = null;
            }
            handleDrawerCloseAutoFocus(event, reason, menu.current, main.current);
          }}
        >
          <SheetTitle>{t("nav.title")}</SheetTitle>
          {navigation}
        </SheetContent>
      </Sheet>
    </div>
  );
}

export type SettingsPosition = {
  top: number;
  link?: string;
  field?: { name: string; start: number; end: number; top: number; container?: number };
};

const SETTINGS_PENDING_SELECTOR = '[data-settings-pending], [data-settings-read-status="loading"]';

function fieldName(element: Element) {
  return element.getAttribute("data-prompt-segment") || element.getAttribute("data-testid") || element.getAttribute("aria-label")
    || element.id || element.closest("label")?.querySelector("span")?.textContent;
}

export function isSettingsContentPending(root: ParentNode): boolean {
  return root.querySelector(SETTINGS_PENDING_SELECTOR) !== null;
}

export function restoreSettingsPosition(
  root: ParentNode,
  saved: SettingsPosition,
  scroll: { scrollY: () => number; scrollTo: (options: ScrollToOptions) => void } = {
    scrollY: () => window.scrollY,
    scrollTo: (options) => window.scrollTo(options),
  },
): boolean {
  if (isSettingsContentPending(root)) return false;
  const selected = saved.field;
  if (selected) {
    const fields = root.querySelectorAll<HTMLInputElement | HTMLTextAreaElement>("input, textarea");
    const field = Array.from(fields).find(element => fieldName(element) === selected.name);
    if (field && field.selectionStart !== null) {
      field.setSelectionRange(selected.start, selected.end);
      field.scrollTop = selected.top;
      const container = field.closest("[data-settings-scroll]");
      if (container && selected.container !== undefined) container.scrollTop = selected.container;
    }
  }
  if (saved.link) {
    const link = Array.from(root.querySelectorAll("a")).find(item => item.href === saved.link);
    if (link) link.focus({ preventScroll: true });
  }
  scroll.scrollTo({ top: saved.top, behavior: "instant" });
  return scroll.scrollY() >= saved.top - 1;
}

function useSettingsPosition(main: React.RefObject<HTMLElement | null>, page: string) {
  const [saved, remember] = useSettingsDraft<SettingsPosition | undefined>("position:" + page, undefined);
  React.useLayoutEffect(() => {
    const root = main.current!;
    const position: SettingsPosition = { top: window.scrollY };
    function capture(event: Event) {
      const field = event.target;
      if (!(field instanceof HTMLTextAreaElement || field instanceof HTMLInputElement)) return;
      const name = fieldName(field);
      if (name && field.selectionStart !== null) {
        position.field = {
          name, start: field.selectionStart, end: field.selectionEnd!, top: field.scrollTop,
          container: field.closest("[data-settings-scroll]")?.scrollTop,
        };
      }
    }
    function visit(event: MouseEvent) {
      const link = (event.target as Element).closest<HTMLAnchorElement>("a[href]");
      if (link) position.link = link.href;
    }
    function scroll() { position.top = window.scrollY; }
    root.addEventListener("click", visit, true);
    root.addEventListener("select", capture, true);
    root.addEventListener("input", capture, true);
    root.addEventListener("focusout", capture, true);
    window.addEventListener("scroll", scroll);
    return () => {
      root.removeEventListener("click", visit, true);
      root.removeEventListener("select", capture, true);
      root.removeEventListener("input", capture, true);
      root.removeEventListener("focusout", capture, true);
      window.removeEventListener("scroll", scroll);
      remember(position);
    };
  }, [main, page, remember]);

  React.useEffect(() => {
    if (!saved) return;
    const root = main.current!;
    const resizeObserver = new ResizeObserver(restore);
    const mutationObserver = new MutationObserver(restore);
    function stop() {
      resizeObserver.disconnect();
      mutationObserver.disconnect();
      window.removeEventListener("pointerdown", stop);
      window.removeEventListener("wheel", stop);
      window.removeEventListener("keydown", stop);
    }
    function restore() {
      if (restoreSettingsPosition(root, saved!)) stop();
    }
    resizeObserver.observe(root);
    mutationObserver.observe(root, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ["data-settings-pending", "data-settings-read-status"],
    });
    window.addEventListener("pointerdown", stop);
    window.addEventListener("wheel", stop);
    window.addEventListener("keydown", stop);
    return stop;
  }, [main, saved]);
}
