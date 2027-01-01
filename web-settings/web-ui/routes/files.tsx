import * as React from "react";

import { ArrowLeft } from "lucide-react";
import { Link } from "react-router";
import { useTranslation } from "react-i18next";

import { I18nRouteGate } from "~/components/lazy-boundary";
import { Button } from "~/components/ui/button";
import { useChatInputStore } from "~/stores";
import { FileManagerPanes } from "@overlay/components/file-manager/file-manager-panes";

const FILE_MANAGER_I18N_NAMESPACES = ["fileManager", "workspace", "settings"] as const;

export default function FileManagerPage() {
  return (
    <I18nRouteGate namespaces={FILE_MANAGER_I18N_NAMESPACES}>
      <FileManagerPageContent />
    </I18nRouteGate>
  );
}

function FileManagerPageContent() {
  const chatPath = useChatInputStore(state => state.chatPath);
  const { t } = useTranslation("fileManager");
  return (
    <div className="rk-management flex h-dvh flex-col">
      <header className="rk-tool-bar sticky top-0 z-20">
        <div className="flex w-full items-center gap-3 px-4 py-2">
          <Button variant="ghost" size="sm" asChild>
            <Link to={chatPath}>
              <ArrowLeft className="size-4" />
              {t("back_to_chat")}
            </Link>
          </Button>
          <h1 className="text-sm font-semibold">{t("title")}</h1>
        </div>
      </header>
      <FileManagerPanes className="flex-1" />
    </div>
  );
}
