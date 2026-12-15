import { useChatInputStore } from "~/stores";
import { Link, Outlet } from "react-router";
import { ArrowLeft } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { useWorkspaceUpdates } from "@overlay/hooks/use-workspace-updates";

export default function WorkspacesLayout() {
  const chatPath = useChatInputStore(state => state.chatPath);
  const { t } = useTranslation("workspace");
  // 订阅 workspace_update：App/Web 任一侧修改后失效 detail/list 缓存
  useWorkspaceUpdates();

  return (
    <div className="rk-management flex min-h-svh flex-col">
      <header className="rk-tool-bar sticky top-0 z-20">
        <div className="mx-auto flex w-full max-w-[1440px] items-center gap-3 px-4 py-2">
          <Button variant="ghost" size="sm" asChild>
            <Link to={chatPath}>
              <ArrowLeft className="size-4" />
              {t("nav.back_to_chat")}
            </Link>
          </Button>
          <h1 className="text-sm font-semibold">{t("nav.title")}</h1>
        </div>
      </header>
      <main className="mx-auto w-full max-w-[1440px] flex-1 px-4 py-4">
        <Outlet />
      </main>
    </div>
  );
}
