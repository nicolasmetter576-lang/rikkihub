import type { Options } from "ky";
import i18n from "~/i18n";
import api from "~/services/api";
import type {
  DistillBlockFormatOverride,
  DistillOutputFormat,
  DistillTemplate,
  DistillTier,
} from "@overlay/lib/distill-types";
import zhCN from "@overlay/locales/zh-CN/distill-exchange.json";
import enUS from "@overlay/locales/en-US/distill-exchange.json";

if (!i18n.hasResourceBundle("zh-CN", "distillExchange")) {
  i18n.addResourceBundle("zh-CN", "distillExchange", zhCN, true, true);
}
if (!i18n.hasResourceBundle("en-US", "distillExchange")) {
  i18n.addResourceBundle("en-US", "distillExchange", enUS, true, true);
}

export const MAX_EXCHANGE_FILE_BYTES = 20 * 1024 * 1024;

export interface StyleFileSample {
  title: string;
  text: string;
  isDefault: boolean;
}

export interface DistillTemplateFileBlock {
  title: string;
  key?: string | null;
  mappedKey?: string | null;
  prompt: string;
  enabled: boolean;
  tierOverride?: DistillTier | null;
  tierPrompts?: Partial<Record<DistillTier, string>>;
  formatOverride?: DistillBlockFormatOverride | null;
}

export interface DistillTemplateFile {
  format: string;
  version: number;
  name: string;
  tier: DistillTier;
  generalPrompt: string;
  blocks: DistillTemplateFileBlock[];
  outputFormat: DistillOutputFormat;
}

export interface DistillTemplateFilePreview {
  document: DistillTemplateFile;
}

export interface DistillTemplateExport {
  fileName: string;
  document: DistillTemplateFile;
}

export interface DistillTemplateImport {
  operationId: string;
  document: DistillTemplateFile;
}

export interface DistillTemplateImportResponse {
  template: DistillTemplate;
}

export class ExchangeFileInvalidError extends Error {
  constructor(message = "Invalid exchange file") {
    super(message);
    this.name = "ExchangeFileInvalidError";
  }
}

export async function readUtf8ExchangeFile(file: File): Promise<string> {
  if (file.size > MAX_EXCHANGE_FILE_BYTES) {
    throw new ExchangeFileInvalidError("File exceeds size limit");
  }
  const bytes = await file.arrayBuffer();
  try {
    return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  } catch {
    throw new ExchangeFileInvalidError("File is not valid UTF-8");
  }
}

const FILE_OPTIONS: Options = { retry: 0, timeout: false };

export const distillExchangeApi = {
  exportTemplate(templateId: string, options?: Options): Promise<DistillTemplateExport> {
    return api.get<DistillTemplateExport>(
      `distill/templates/${encodeURIComponent(templateId)}/file`,
      { ...FILE_OPTIONS, cache: "no-store", ...options },
    );
  },

  previewTemplateFile(
    fileName: string,
    text: string,
    options?: Options,
  ): Promise<DistillTemplateFilePreview> {
    return api.post<DistillTemplateFilePreview>(
      "distill/templates/file/preview",
      { fileName, text },
      { ...FILE_OPTIONS, ...options },
    );
  },

  importTemplateFile(
    request: DistillTemplateImport,
    options?: Options,
  ): Promise<DistillTemplateImportResponse> {
    return api.post<DistillTemplateImportResponse>(
      "distill/templates/file/import",
      request,
      { ...FILE_OPTIONS, ...options },
    );
  },
};
