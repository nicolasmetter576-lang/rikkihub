import { useChatInputStore } from "~/stores";
import { Link, Outlet, useLocation } from "react-router";
import { ArrowLeft } from "lucide-react";
import { useTranslation } from "react-i18next";

import { I18nRouteGate } from "~/components/lazy-boundary";
import { Button } from "~/components/ui/button";
import { useWorkspaceUpdates } from "@overlay/hooks/use-workspace-updates";

const WORKSPACE_I18N_NAMESPACES = ["workspace", "settings", "translator"] as const;

export default function WorkspacesLayout() {
  return (
    <I18nRouteGate namespaces={WORKSPACE_I18N_NAMESPACES}>
      <WorkspacesLayoutContent />
    </I18nRouteGate>
  );
}

function WorkspacesLayoutContent() {
  const { pathname } = useLocation();
  const chatPath = useChatInputStore(state => state.chatPath);
  const { t } = useTranslation("workspace");
  // 订阅 workspace_update：App/Web 任一侧修改后失效 detail/list 缓存
  useWorkspaceUpdates();

  const isDetail = pathname.replace(/\/$/, "") !== "/workspaces";

  return (
    <div className={isDetail ? "rk-management flex h-svh flex-col overflow-hidden" : "rk-management flex min-h-svh flex-col"}>
      <header className="rk-tool-bar sticky top-0 z-20 shrink-0">
        <div className="mx-auto flex w-full max-w-[1440px] items-center gap-3 px-4 py-2">
          <Button variant="ghost" size="sm" asChild>
            <Link to={chatPath}>
              <ArrowLeft className="size-4" />
              {t("nav.back_to_chat")}
            </Link>
          </Button>
          {isDetail &&
            <Link to="/workspaces" className="text-sm font-semibold hover:underline">{t("nav.title")}</Link>}
        </div>
      </header>
      <main
        className={
          isDetail
            ? "mx-auto flex min-h-0 w-full max-w-[1440px] flex-1 flex-col overflow-hidden px-4 py-4"
            : "mx-auto w-full max-w-[1440px] flex-1 px-4 py-4"
        }
      >
        <Outlet />
      </main>
    </div>
  );
}
