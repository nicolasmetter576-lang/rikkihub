import {
  ArrowDown, ArrowUp, BarChart3, Bot, Brain, ChartNoAxesColumn, ChevronDown, ChevronLeft, ChevronRight,
  CodeXml, Copy, Earth, Ellipsis, Eraser, Feather, File, Flame, Folder, FolderOpen, Highlighter, Image, Languages, Layers, MessageSquareText, Network,
  NotebookPen, NotebookText, Package, PenLine, Pencil, Plug, Plus, Puzzle, RefreshCw, RotateCcw, Server,
  Shrink, Smartphone, SquareTerminal, Tags, UserRound, UsersRound, WandSparkles, Wrench, Zap, createLucideIcon, type LucideIcon,
} from "lucide-react";
import { useTheme } from "~/components/theme-provider";
import { cn } from "~/lib/utils";

const pictures: Record<string, string> = import.meta.env ? import.meta.glob<string>(
  "../../../app/src/main/res/drawable-nodpi/rk_{object,tool,metal,silver}_*.png",
  { eager: true, import: "default", query: "?url" },
) : {};
const resources = Object.fromEntries(
  Object.entries(pictures).map(([path, url]) => [path.split("/rk_").pop()!.slice(0, -4), url]),
);

const Furnace = createLucideIcon("Furnace", [["path", { d: "M9 9.75c-.5-.6-.75-1.35-.75-2.15 0-1.7 1.2-2.35 1.65-3.6.7.45 1.1 1 1.25 1.75.6-1.1.75-2.35.35-3.75 2.3 1 4.25 3.1 4.25 5.6 0 .8-.25 1.55-.75 2.15M4 9.75h16M5.6 9.75C4.1 14.8 6.2 18.25 12 18.25s7.9-3.45 6.4-8.5M5 14.25C3.2 14.25 2 13.3 2 12c0-1.1.75-1.85 1.95-2M19 14.25c1.8 0 3-.95 3-2.25 0-1.1-.75-1.85-1.95-2M7.5 17.25 6.5 21.75M16.5 17.25l1 4.5M12 18.25v3.5", key: "furnace" }]]);

// No shrink bitmap in the pack. Emboss the same arrows on the physical key.
const compressionIcon = [null, Shrink] as const;

// The slot identifies an action. Several actions can use the same illustration.
export const settingIcons = {
  setting_page_assistant: ["assistants", "object_bot", Bot],
  subagent_library_page_title: ["subagent_presets", "object_users_round", UsersRound],
  web_extensions: ["extensions", "tool_box", Package],
  global_memory_title: ["global_memory", "object_brain", Brain],
  setting_compression_title: ["compression", ...compressionIcon],
  setting_page_models: ["models", "object_layers", Layers],
  setting_page_providers: ["providers", "object_server", Server],
  setting_page_cache_keep_alive: ["cache_keep_alive", "object_zap", Zap],
  extensions_page_agent_skills: ["skills", "object_puzzle", Puzzle],
  setting_page_tools: ["tool_execution", "object_wrench", Wrench],
  prompt_tpl_title: ["prompt_templates", "object_notebook_text", NotebookText],
  web_stats: ["stats", "object_layout_dashboard", ChartNoAxesColumn],
  lan_sync_title: ["lan_sync", "object_network", Network],
  character_page_title: ["characters", "object_user_round", UserRound],
  persona_page_title: ["persona", "object_tags", Tags],
  tavern_global_scripts: ["tavern:scripts.globalTitle", "object_code_xml", CodeXml],
  prompt_polish_title: ["prompt_polish", "object_feather", Feather],
  tuiqiao_title: ["tuiqiao", "object_pen_line", PenLine],
  zaizao_title: ["zaizao", "object_rotate_ccw", RotateCcw],
  qubagu_title: ["qubagu", "object_highlighter", Highlighter],
  distill_title: ["distill", "object_furnace", Furnace],
} as const;

export const actionIcons = {
  "tool/image": ["object_image", Image],
  "tool/file_text": ["object_file_text", File],
  "tool/globe": ["tool_globe", Earth],
  "tool/box": ["tool_box", Package],
  "tool/square_terminal": ["object_square_terminal", SquareTerminal],
  "tool/mcp": ["object_plug", Plug],
  "tool/workspace": ["object_folder", Folder],
  "tool/author_note": ["object_notebook_text", NotebookPen],
  "tool/file_manager": ["object_folder", FolderOpen],
  "tool/cache": ["object_zap", Flame],
  "tool/qubagu": ["object_highlighter", Eraser],
  "tool/prompt": ["object_message_circle_more", MessageSquareText],
  "tool/compress": compressionIcon,
  "tool/draft_to_phone": [null, Smartphone],
  "tool/usage": ["object_layout_dashboard", BarChart3],
  "tool/plus": ["object_plus", Plus],
  "tool/wand_sparkles": ["object_wand_sparkles", WandSparkles],
  "action/arrow_up": ["metal_arrow_up", ArrowUp],
  "action/chevron_down": ["metal_chevron_down", ChevronDown],
  "action/send_options": ["metal_chevron_down", ChevronDown],
  "action/copy": ["metal_copy", Copy],
  "action/edit": ["metal_pen_line", Pencil],
  "action/translate": ["metal_languages", Languages],
  "action/rotate_cw": ["metal_rotate_cw", RefreshCw],
  "action/chevron_left": ["metal_chevron_left", ChevronLeft],
  "action/chevron_right": ["metal_chevron_right", ChevronRight],
  "action/ellipsis": ["metal_ellipsis", Ellipsis],
  "action/layers": ["metal_layers", Layers],
  "action/output": ["metal_output", ArrowDown],
  "action/zap": ["metal_zap", Zap],
} as const;

export type IconSlot = keyof typeof actionIcons | `settings/${keyof typeof settingIcons}`;

export function AppearanceIcon({
  slot,
  fallback,
  className,
}: {
  slot: IconSlot;
  fallback?: LucideIcon;
  className?: string;
}) {
  const { appearance, iconPack } = useTheme();
  const [area, key] = slot.split("/");
  const entry = area === "settings" ? settingIcons[key as keyof typeof settingIcons] : undefined;
  const [resource, line] = entry ? [entry[1], entry[2]] : actionIcons[slot as keyof typeof actionIcons];
  const custom = appearance.replacements[slot];
  const src = custom ?? (iconPack === "physical" && resource ? resources[resource] : undefined);
  if (!src) {
    // Keep the terminal window distinct from the unframed CLI prompt.
    const Fallback = slot === "tool/square_terminal" ? line : fallback ?? line;
    if (iconPack === "physical" && !resource) {
      return (
        <span className={cn("rk-model-avatar", className)} aria-hidden data-rk-art={area}>
          <Fallback className="size-3/4" />
        </span>
      );
    }
    return <Fallback className={className} aria-hidden />;
  }
  // The square send key may be light in dark mode. Use its own foreground for the embossed arrow.
  if (!custom && slot === "action/arrow_up" && appearance.design === "square") {
    return (
      <span className={className} aria-hidden data-rk-art={area}>
        <span className="rk-ink-arrow" style={{ maskImage: `url("${src}")` }} />
      </span>
    );
  }
  const silver = !custom && area === "action" && resource && resources[
    resource === "metal_output" ? "silver_arrow_up" : resource.replace("metal_", "silver_")
  ];
  return (
    <span className={className} aria-hidden data-rk-art={area} data-custom={custom ? "" : undefined}>
      <img src={src} alt="" className={silver ? "dark:hidden" : undefined} />
      {silver && <img src={silver} alt="" className="hidden dark:block" />}
    </span>
  );
}
