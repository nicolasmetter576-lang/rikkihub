import {
  isRouteErrorResponse,
  Links,
  Meta,
  Outlet,
  Scripts,
  ScrollRestoration,
  useMatch,
  useMatches,
} from "react-router";

import { useEffect, useState } from "react";
import { toast } from "sonner";
import { connectDraftStorage, type AppStoreState, type Draft } from "~/stores/app-store";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { Route } from "./+types/root";
import { collectLocalAttachmentUrls } from "@overlay/lib/draft-attachments";
import { useAttachmentDraftLeases } from "@overlay/hooks/use-attachment-draft-leases";
import { connectDesktopDraftStorage } from "~/lib/desktop-draft-sync";
import { isDesktopHost, usesServerDraftStorage } from "~/lib/runtime-capabilities";
import { useChatInputStore, useSettingsStore, useSettingsSubscription } from "~/stores";
import "./app.css";
import "./navigation.css";
import "./i18n";
import { useI18nCoreReady } from "./i18n";
import { useTranslation } from "react-i18next";
import { Button } from "./components/ui/button";
import { Toaster } from "./components/ui/sonner";
import { ReadingProvider } from "./components/reading-controller";
import { SettingsSyncNotice } from "./components/settings-pending";
import { ThemeProvider } from "./components/theme-provider";
import { WebAuthGate } from "./components/web-auth-gate";

const queryClient = new QueryClient();

export const links: Route.LinksFunction = () => [
  { rel: "icon", href: "/favicon.ico", type: "image/x-icon", sizes: "any" },
];

export function Layout({ children }: { children: React.ReactNode }) {
  const { i18n } = useTranslation();
  useEffect(() => {
    document.documentElement.lang = i18n.resolvedLanguage ?? i18n.language;
  }, [i18n.resolvedLanguage, i18n.language]);

  return (
    <html lang="zh-CN">
      <head>
        <meta charSet="utf-8" />
        <meta name="viewport" content="width=device-width, initial-scale=1" />
        <Meta />
        <Links />
      </head>
      <body>
        {children}
        <ScrollRestoration />
        <Scripts />
      </body>
    </html>
  );
}

export const pageTitles: Record<string, string> = {
  "routes/settings.index": "page_titles.settings",
  "routes/settings.assistants.$id": "web_navigation.assistant_details",
  "routes/settings.providers.$id": "web_navigation.provider_details",
  "routes/settings.characters.$id": "web_navigation.character_details",
  "routes/settings.skills.$name": "web_navigation.skill_details",
  "routes/settings.lorebooks.$id": "page_titles.lorebooks",
  "routes/settings.world-info": "page_titles.world_info",
  "routes/workspaces.index": "page_titles.workspaces",
  "routes/workspaces.$id": "web_navigation.workspace_details",
  "routes/translator": "page_titles.translator",
  "routes/distill": "page_titles.distill",
  "routes/storage": "page_titles.storage",
  "routes/files": "page_titles.files",
};

export function resolvePageTitleKey(route: string): string | null {
  return (
    pageTitles[route] ??
    (route.startsWith("routes/settings.")
      ? `page_titles.settings_nav.${route.slice("routes/settings.".length).replaceAll("-", "_")}`
      : null)
  );
}

function PageTitle({ error }: { error?: string }) {
  const { t } = useTranslation();
  const isDesktop = useSettingsStore((state) => isDesktopHost(state.settings));
  const route = useMatches().at(-1)?.id ?? "";
  const key = resolvePageTitleKey(route);
  const name = error ?? (key && t(key));
  const brand = t(isDesktop ? "page:conversations.meta.desktop_title" : "page:conversations.meta.title");
  const title = name && `${name} · ${brand}`;

  // The conversation effect resets the title during unmount, after the new head is rendered.
  useEffect(() => {
    if (title && document.title !== title) document.title = title;
  }, [title]);
  return title ? <title>{title}</title> : null;
}

function draftHasParts(draft: Draft | undefined): boolean {
  if (!draft) return false;
  return draft.parts.length > 0 || (draft.webAttempt?.parts.length ?? 0) > 0;
}

export function haveDraftAttachmentPartsChanged(
  prevDrafts: Record<string, Draft>,
  nextDrafts: Record<string, Draft>,
  prevFirstSends: AppStoreState["firstSends"],
  nextFirstSends: AppStoreState["firstSends"],
): boolean {
  if (prevDrafts !== nextDrafts) {
    for (const key in nextDrafts) {
      const next = nextDrafts[key];
      const prev = prevDrafts[key];
      if (prev === next) continue;
      if (!prev) {
        if (draftHasParts(next)) return true;
        continue;
      }
      if (prev.parts !== next.parts || prev.webAttempt?.parts !== next.webAttempt?.parts) {
        return true;
      }
    }
    for (const key in prevDrafts) {
      if (!(key in nextDrafts) && draftHasParts(prevDrafts[key])) {
        return true;
      }
    }
  }
  if (prevFirstSends !== nextFirstSends) {
    for (const key in nextFirstSends) {
      const next = nextFirstSends[key];
      const prev = prevFirstSends[key];
      if (prev === next) continue;
      if (!prev) {
        if (next.draft.parts.length > 0) return true;
        continue;
      }
      if (prev.draft.parts !== next.draft.parts) return true;
    }
    for (const key in prevFirstSends) {
      if (!(key in nextFirstSends) && prevFirstSends[key].draft.parts.length > 0) {
        return true;
      }
    }
  }
  return false;
}

export function collectDraftLocalAttachmentUrls(
  drafts: Record<string, Draft>,
  firstSends: AppStoreState["firstSends"],
): string[] {
  return collectLocalAttachmentUrls([
    ...Object.values(drafts).flatMap((draft) =>
      draft.webAttempt ? draft.parts.concat(draft.webAttempt.parts) : draft.parts,
    ),
    ...Object.values(firstSends).flatMap((send) => send.draft.parts),
  ]);
}

function sameStringList(a: readonly string[], b: readonly string[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

function DraftLeases() {
  const [urls, setUrls] = useState<readonly string[]>(() => {
    const state = useChatInputStore.getState();
    return collectDraftLocalAttachmentUrls(state.drafts, state.firstSends);
  });

  useEffect(() => {
    const sync = (drafts: Record<string, Draft>, firstSends: AppStoreState["firstSends"]) => {
      const next = collectDraftLocalAttachmentUrls(drafts, firstSends);
      setUrls((prev) => (sameStringList(prev, next) ? prev : next));
    };
    const current = useChatInputStore.getState();
    sync(current.drafts, current.firstSends);
    return useChatInputStore.subscribe((state, previous) => {
      if (
        !haveDraftAttachmentPartsChanged(
          previous.drafts,
          state.drafts,
          previous.firstSends,
          state.firstSends,
        )
      ) {
        return;
      }
      sync(state.drafts, state.firstSends);
    });
  }, []);

  useAttachmentDraftLeases(urls);
  return null;
}

function AppContent() {
  const { i18n } = useTranslation();
  const coreI18nReady = useI18nCoreReady();
  const settingsPage = useMatch("/settings/*");
  const draftMode = useSettingsStore((state) =>
    state.settings === null ? "pending" : usesServerDraftStorage(state.settings) ? "server" : "indexeddb",
  );
  useSettingsSubscription();
  useEffect(() => {
    if (draftMode === "pending") return;
    const onError = () => toast.error(i18n.t("page:companion.storageFailed"));
    return draftMode === "server"
      ? connectDesktopDraftStorage(onError)
      : connectDraftStorage(onError);
  }, [draftMode, i18n]);
  if (!coreI18nReady) {
    return <HydrateFallback />;
  }
  return (
    <ThemeProvider defaultTheme="system">
      <PageTitle />
      <DraftLeases />
      {settingsPage && (
        <div className="bg-muted px-4 py-1 empty:hidden [body:has([data-settings-pending])_&]:hidden">
          <SettingsSyncNotice />
        </div>
      )}
      <ReadingProvider><Outlet /></ReadingProvider>
      <WebAuthGate />
      <Toaster position="top-center"/>
    </ThemeProvider>
  );
}

export default function App() {
  return (
    <QueryClientProvider client={queryClient}>
      <AppContent />
    </QueryClientProvider>
  );
}

export function HydrateFallback() {
  return (
    <div className="flex items-center justify-center h-screen w-screen bg-background">
      <div className="flex items-center gap-1.5">
        {[0, 1, 2].map((i) => (
          <div
            key={i}
            className="h-2.5 w-2.5 rounded-full bg-primary motion-safe:animate-bounce"
            style={{ animationDelay: `${i * 0.15}s` }}
          />
        ))}
      </div>
    </div>
  );
}

export function ErrorBoundary({ error }: Route.ErrorBoundaryProps) {
  const { t } = useTranslation();
  const settingsPage = useMatch("/settings/*");
  const notFound = isRouteErrorResponse(error) && error.status === 404;
  const message = notFound ? "404" : t("web_navigation.unexpected_error");
  let details = notFound
    ? t(settingsPage ? "web_navigation.settings_not_found" : "web_navigation.page_not_found")
    : t("web_navigation.try_again");
  let stack: string | undefined;

  if (isRouteErrorResponse(error) && !notFound && error.statusText) {
    details = error.statusText;
  } else if (import.meta.env.DEV && error instanceof Error) {
    details = error.message;
    stack = error.stack;
  }

  return (
    <ThemeProvider defaultTheme="system">
      <PageTitle error={notFound ? details : message} />
      <main className="flex items-center justify-center min-h-svh bg-background text-foreground p-4">
        <div className="max-w-md w-full space-y-6 text-center">
          <div className="space-y-3">
            <h1 className={notFound ? "text-6xl font-bold text-primary" : "text-xl font-semibold"}>{message}</h1>
            <p className="text-lg text-muted-foreground">{details}</p>
          </div>
          {stack && (
            <pre className="text-left text-xs bg-muted p-4 rounded-lg overflow-x-auto max-h-[400px] overflow-y-auto">
              <code className="text-muted-foreground">{stack}</code>
            </pre>
          )}
          <div className="flex flex-wrap justify-center gap-2">
            {settingsPage && (
              <Button asChild><a href="/settings">{t("conversation_sidebar.open_settings")}</a></Button>
            )}
            <Button asChild variant={settingsPage ? "outline" : "default"}>
              <a href="/">{t("web_navigation.back_home")}</a>
            </Button>
          </div>
        </div>
      </main>
    </ThemeProvider>
  );
}
