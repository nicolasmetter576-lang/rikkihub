import * as React from "react";
import { NavLink, Outlet, Link, useLocation } from "react-router";
import { ScriptManager } from "@overlay/components/tavern/tavern-scripts";
import { ArrowLeft, CodeXml, Menu } from "lucide-react";
import { AppearanceIcon, settingIcons } from "~/components/appearance-icon";
import { Sheet, SheetContent, SheetTitle } from "~/components/ui/sheet";
import { useTranslation } from "react-i18next";

import { useChatInputStore } from "~/stores";
import { Button } from "~/components/ui/button";
import { cn } from "~/lib/utils";

const NAV_GROUPS = [
  {
    title: "nav.conversation",
    items: [
      { to: "/settings/assistants", slot: "setting_page_assistant" },
      { to: "/settings/subagent-presets", slot: "subagent_library_page_title" },
      { to: "/settings/extensions", slot: "web_extensions" },
      { to: "/settings/global-memory", slot: "global_memory_title" },
      { to: "/settings/compression", slot: "setting_compression_title" },
    ],
  },
  {
    title: "nav.services",
    items: [
      { to: "/settings/models", slot: "setting_page_models" },
      { to: "/settings/providers", slot: "setting_page_providers" },
      { to: "/settings/cache-keep-alive", slot: "setting_page_cache_keep_alive" },
      { to: "/settings/skills", slot: "extensions_page_agent_skills" },
      { to: "/settings/tool-execution", slot: "setting_page_tools" },
      { to: "/settings/prompt-templates", slot: "prompt_tpl_title" },
      { to: "/settings/stats", slot: "web_stats" },
      { to: "/settings/lan-sync", slot: "lan_sync_title" },
    ],
  },
  {
    title: "nav.tavern",
    items: [
      { to: "/settings/characters", slot: "character_page_title" },
      { to: "/settings/persona", slot: "persona_page_title" },
    ],
  },
  {
    title: "nav.writing",
    items: [
      { to: "/settings/prompt-polish", slot: "prompt_polish_title" },
      { to: "/settings/tuiqiao", slot: "tuiqiao_title" },
      { to: "/settings/zaizao", slot: "zaizao_title" },
      { to: "/settings/qubagu", slot: "qubagu_title" },
    ],
  },
] as const;

export default function SettingsLayout() {
  const chatPath = useChatInputStore(state => state.chatPath);
  const { t } = useTranslation("settings");

  const [open, setOpen] = React.useState(false);
  const [scripts, setScripts] = React.useState(false);
  const { t: tavern } = useTranslation("tavern");
  const { pathname } = useLocation();
  const navigation = (
    <nav className="rk-settings-nav" aria-label={t("nav.title")}>
      {NAV_GROUPS.map(group => (
        <section key={group.title}>
          <h2 className="mb-1 px-2 text-xs font-medium text-muted-foreground">{t(group.title)}</h2>
          {group.items.map(item => (
            <NavLink
              key={item.to}
              to={item.to}
              onClick={() => setOpen(false)}
              className={({ isActive }) => cn(
                "flex items-center gap-2 rounded-md px-2 text-sm transition-colors",
                isActive ? "bg-accent font-semibold text-accent-foreground" : "hover:bg-accent/60",
              )}
            >
              <AppearanceIcon slot={`settings/${item.slot}`} className="size-5 shrink-0" />
              {t(`nav.${settingIcons[item.slot][0]}`)}
            </NavLink>
          ))}
          {group.title === "nav.tavern" && (
            <button
              className="flex w-full items-center gap-2 rounded-md px-2 py-2 text-sm hover:bg-accent/60"
              type="button"
              onClick={() => { setOpen(false); setScripts(true); }}
            >
              <CodeXml className="size-5 shrink-0" />
              {tavern("scripts.globalTitle")}
            </button>
          )}
        </section>
      ))}
    </nav>
  );
  const current = NAV_GROUPS.map(group => group.items).flat()
    .find(item => pathname === item.to || pathname.startsWith(item.to + "/"));
  return (
    <div className="rk-management min-h-svh">
      <header className="rk-tool-bar sticky top-0 z-20">
        <div className="flex h-12 w-full items-center gap-3 px-4">
          <Button variant="ghost" size="sm" asChild>
            <Link to={chatPath}><ArrowLeft className="size-4" />{t("nav.back_to_chat")}</Link>
          </Button>
          <h1 className="hidden text-sm font-semibold md:block">{t("nav.title")}</h1>
          <Button variant="ghost" size="sm" className="ml-auto md:hidden" onClick={() => setOpen(true)}>
            <Menu /> {t(current ? `nav.${settingIcons[current.slot][0]}` : "nav.title")}
          </Button>
        </div>
      </header>
      <div className="grid w-full md:grid-cols-[12.5rem_minmax(0,1fr)]">
        <aside className="sticky top-12 hidden h-[calc(100svh-3rem)] overflow-y-auto px-3 py-3 md:block">
          {navigation}
        </aside>
        <main className="min-w-0 px-4 py-4 lg:px-6"><Outlet /></main>
      </div>
      {scripts && <ScriptManager onClose={() => setScripts(false)} />}
      <Sheet open={open} onOpenChange={setOpen}>
        <SheetContent side="left" className="w-64 overflow-y-auto px-4 py-5">
          <SheetTitle>{t("nav.title")}</SheetTitle>
          {navigation}
        </SheetContent>
      </Sheet>
    </div>
  );
}
