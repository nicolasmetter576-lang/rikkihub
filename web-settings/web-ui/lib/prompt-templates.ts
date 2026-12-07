/**
 * 提示词模板：API helper 与纯函数。纯函数零外部依赖，node:test 可单测。
 * @see web-settings/src/main/java/me/rerere/rikkihub/web/routes/PromptTemplateRoutes.kt
 */

import api from "~/services/api";
import type {
  PromptTemplateImportMode,
  PromptTemplateImportResult,
  PromptTemplatesState,
  PromptTemplateSummary,
} from "@overlay/types/settings";

export function fetchPromptTemplates(): Promise<PromptTemplatesState> {
  return api.get<PromptTemplatesState>("prompt-templates");
}

export function selectPromptTemplate(id: string): Promise<PromptTemplatesState> {
  return api.put<PromptTemplatesState>("prompt-templates/selected", { id });
}

export function importPromptTemplate(
  text: string,
  options: { dryRun: boolean; mode: PromptTemplateImportMode; state?: string | null },
): Promise<PromptTemplateImportResult> {
  return api.post<PromptTemplateImportResult>("prompt-templates/import", { text, ...options });
}

export function deletePromptTemplate(id: string): Promise<PromptTemplatesState> {
  return api.delete<PromptTemplatesState>(`prompt-templates/${encodeURIComponent(id)}`);
}

/** 导出的 JSON 文本；内置模板只有完整参考。 */
export async function fetchPromptTemplateExport(id: string, full: boolean): Promise<string> {
  const exported = await api.get<unknown>(`prompt-templates/${encodeURIComponent(id)}/export${full ? "?mode=full" : ""}`);
  return JSON.stringify(exported, null, 2);
}

export function setAssistantPromptTemplate(assistantId: string, templateId: string | null): Promise<unknown> {
  return api.put<unknown>(`assistants/${encodeURIComponent(assistantId)}/prompt-template`, { promptTemplateId: templateId });
}

export function promptTemplateFileName(id: string, full: boolean): string {
  return `prompt-template-${id}${full ? "-full" : ""}.json`;
}

/** 导入预览能不能直接提交：解析通过，并且没有 id 冲突（有冲突得选覆盖或另存）。 */
export function importMode(result: PromptTemplateImportResult): PromptTemplateImportMode | null {
  if (!result.ok) return null;
  return result.exists ? null : "add";
}

/** 预览里最多列几条提醒，其余折叠成“还有 N 条”。 */
export function summarizeIssues<T>(issues: T[], limit = 6): { shown: T[]; more: number } {
  return { shown: issues.slice(0, limit), more: Math.max(0, issues.length - limit) };
}

export function isCustom(template: PromptTemplateSummary): boolean {
  return !template.builtin;
}
