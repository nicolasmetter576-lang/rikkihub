import i18n from "i18next";
import { initReactI18next } from "react-i18next";

import enUSCli from "./locales/en-US/cli.json";
import zhCNCli from "./locales/zh-CN/cli.json";
import enUSBoard from "./locales/en-US/board.json";
import enUSBoardManagement from "./locales/en-US/board-management.json";
import enUSCommon from "./locales/en-US/common.json";
import enUSInput from "./locales/en-US/input.json";
import enUSMarkdown from "./locales/en-US/markdown.json";
import enUSMessage from "./locales/en-US/message.json";
import enUSPage from "./locales/en-US/page.json";
import enUSReading from "./locales/en-US/reading.json";
import enUSBookBranches from "./locales/en-US/workspace-book-branches.json";
import enUSFileManager from "./overlay/locales/en-US/fileManager.json";
import enUSSettings from "./overlay/locales/en-US/settings.json";
import enUSStorage from "./overlay/locales/en-US/storage.json";
import enUSTavern from "./overlay/locales/en-US/tavern.json";
import enUSTranslator from "./overlay/locales/en-US/translator.json";
import enUSWorkspace from "./overlay/locales/en-US/workspace.json";
import zhCNBoard from "./locales/zh-CN/board.json";
import zhCNBoardManagement from "./locales/zh-CN/board-management.json";
import zhCNCommon from "./locales/zh-CN/common.json";
import zhCNInput from "./locales/zh-CN/input.json";
import zhCNMarkdown from "./locales/zh-CN/markdown.json";
import zhCNMessage from "./locales/zh-CN/message.json";
import zhCNPage from "./locales/zh-CN/page.json";
import zhCNReading from "./locales/zh-CN/reading.json";
import zhCNBookBranches from "./locales/zh-CN/workspace-book-branches.json";
import zhCNFileManager from "./overlay/locales/zh-CN/fileManager.json";
import zhCNSettings from "./overlay/locales/zh-CN/settings.json";
import zhCNStorage from "./overlay/locales/zh-CN/storage.json";
import zhCNTavern from "./overlay/locales/zh-CN/tavern.json";
import zhCNTranslator from "./overlay/locales/zh-CN/translator.json";
import zhCNWorkspace from "./overlay/locales/zh-CN/workspace.json";

const SUPPORTED_LANGUAGES = ["zh-CN", "en-US"] as const;

function getInitialLanguage(): (typeof SUPPORTED_LANGUAGES)[number] {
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

void i18n.use(initReactI18next).init({
  resources: {
    "zh-CN": {
      cli: zhCNCli,
      board: zhCNBoard,
      boardManagement: zhCNBoardManagement,
      common: zhCNCommon,
      input: zhCNInput,
      markdown: zhCNMarkdown,
      message: zhCNMessage,
      page: zhCNPage,
      reading: zhCNReading,
      fileManager: zhCNFileManager,
      settings: zhCNSettings,
      storage: zhCNStorage,
      tavern: zhCNTavern,
      translator: zhCNTranslator,
      workspace: { ...zhCNWorkspace, book: { ...zhCNWorkspace.book, branch: zhCNBookBranches } },
    },
    "en-US": {
      cli: enUSCli,
      board: enUSBoard,
      boardManagement: enUSBoardManagement,
      common: enUSCommon,
      input: enUSInput,
      markdown: enUSMarkdown,
      message: enUSMessage,
      page: enUSPage,
      reading: enUSReading,
      fileManager: enUSFileManager,
      settings: enUSSettings,
      storage: enUSStorage,
      tavern: enUSTavern,
      translator: enUSTranslator,
      workspace: { ...enUSWorkspace, book: { ...enUSWorkspace.book, branch: enUSBookBranches } },
    },
  },
  lng: getInitialLanguage(),
  fallbackLng: "zh-CN",
  supportedLngs: [...SUPPORTED_LANGUAGES],
  defaultNS: "common",
  ns: ["cli", "board", "boardManagement", "common", "fileManager", "input", "markdown", "message", "page", "reading", "settings", "storage", "tavern", "translator", "workspace"],
  interpolation: {
    escapeValue: false,
  },
});

void i18n.on("languageChanged", (language) => {
  if (typeof window !== "undefined") {
    try {
      window.localStorage.setItem("lang", language);
    } catch {
      // The selected language still applies to this page.
    }
  }
});

export default i18n;
