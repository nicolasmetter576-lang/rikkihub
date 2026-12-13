"""Phase 2: model-facing text of every BuiltinToolSpec (descriptions and system prompts)."""
import re

# spec id -> checklist entry for the description / system prompt (the standard, non-variant specs).
# Anything not listed explicitly is found by the entry title `<tool id> · 说明` / `· 系统提示`.
DESCRIPTION_OVERRIDES = {"book_contents": "B-01", "book_read": "B-02", "book_search": "B-03", "book_update": "B-04"}
SYSTEM_PROMPT_ENTRIES = {
    "workspace_reminder": "W-11",
    "harness_minimal_reminder": "W-12",
}
# book variants: base tool id -> checklist entry of the description (slot 0: 原版/扮演 × 中/英)
BOOK_DESCRIPTION_ENTRIES = {
    "book_contents": "B-01", "book_read": "B-02", "book_search": "B-03", "book_update": "B-04",
    "workspace_read_file": "B-05", "workspace_write_file": "B-06", "workspace_edit_file": "B-07",
    "workspace_shell": "B-08", "subagent": "B-09",
}
BOOK_SYSTEM_PROMPT_ENTRIES = {"workspace_reminder": "B-16"}
BOOK_BASE_TOOLS = {"book_contents", "book_read", "book_search", "book_update"}
# These specs are not tools: their description is help text in settings, never sent to the model.
UI_ONLY_DESCRIPTION = {
    "workspace_reminder", "harness_minimal_reminder", "board_steward_system", "board_worker_system",
    "fusion_assistant_system", "trine_steward_system",
}

TITLE = re.compile(r"^([a-z_]+)(?:（[^）]*）)?\s*·\s*(说明|系统提示)(?:（[^）]*）)?$")


def group_of(entry):
    return entry["file"].removesuffix(".md")


def build(catalog, checklist, report):
    from build_templates import KeyDef, squash, PLACEHOLDER, tool_refs
    entries = checklist["entries"]
    tool_ids = {s["id"] for s in catalog.values() if s["isTool"] and not s["variantOf"]}
    by_title = {}
    for eid, e in entries.items():
        m = TITLE.match(e["title"])
        if m and eid[0] in "WLMCK":
            by_title[(m.group(1), m.group(2))] = eid

    out = []

    def declared(spec, *texts):
        names = list(spec["placeholders"])
        for t in texts:
            for n in PLACEHOLDER.findall(t or ""):
                if n not in names and n != "user" and not n.startswith("tool:"):
                    names.append(n)
        return names

    def slot_of(eid, what):
        e = entries[eid]
        if len(e["slots"]) != 1:
            report.add(eid, f"{what}: expected 1 slot, found {len(e['slots'])}")
        return e["slots"][0]

    def add(spec, kind, eid, orig_en_text, variant_language=None, key_id=None):
        """kind: description | system_prompt. Variant specs use the checklist slot of the matching language."""
        slot = slot_of(eid, f"{spec['id']}.{kind}")
        e = entries[eid]
        key = f"tool.{key_id or spec['id']}.{kind}"
        if variant_language == "zh":
            texts = {"original-zh": orig_en_text, "original-en": orig_en_text, "roleplay-zh": tool_refs(slot["role_zh"], tool_ids), "roleplay-en": tool_refs(slot["role_zh"], tool_ids)}
            doc_orig = slot["orig_zh"]
        elif variant_language == "en":
            texts = {"original-zh": orig_en_text, "original-en": orig_en_text, "roleplay-zh": tool_refs(slot["role_en"], tool_ids), "roleplay-en": tool_refs(slot["role_en"], tool_ids)}
            doc_orig = slot["orig_en"]
        else:
            texts = {"original-zh": tool_refs(slot["orig_zh"], tool_ids), "roleplay-zh": tool_refs(slot["role_zh"], tool_ids),
                     "original-en": orig_en_text, "roleplay-en": tool_refs(slot["role_en"], tool_ids)}
            doc_orig = slot["orig_en"]
        if squash(doc_orig) != squash(orig_en_text):
            report.add(key, f"checklist {eid} 原版 differs from source (checklist: {squash(doc_orig)[:60]!r} / source: {squash(orig_en_text)[:60]!r})")
        out.append(KeyDef(key, group_of(e), e["title"], texts, vars=declared(spec, *texts.values())))

    for spec in catalog.values():
        sid, base = spec["id"], spec["variantOf"]
        if base is None:
            if sid not in UI_ONLY_DESCRIPTION:
                eid = DESCRIPTION_OVERRIDES.get(sid) or by_title.get((sid, "说明"))
                if eid is None:
                    report.add(sid, "no checklist entry for the description")
                elif sid in BOOK_BASE_TOOLS:
                    # The English book tools are the base specs; the workspace language picks `book_en.*`, whatever the template language.
                    add(spec, "description", eid, spec["description"], variant_language="en", key_id=f"book_en.{sid}")
                else:
                    add(spec, "description", eid, spec["description"])
            if spec["systemPrompt"]:
                eid = SYSTEM_PROMPT_ENTRIES.get(sid) or by_title.get((sid, "系统提示"))
                if eid is None:
                    report.add(sid, "no checklist entry for the system prompt")
                else:
                    add(spec, "system_prompt", eid, spec["systemPrompt"])
        else:
            language = "zh" if sid.startswith("book_zh.") else "en"
            if base not in UI_ONLY_DESCRIPTION:
                eid = BOOK_DESCRIPTION_ENTRIES.get(base)
                if eid is None:
                    report.add(sid, "no checklist entry for the book description")
                else:
                    add(spec, "description", eid, spec["description"], variant_language=language)
            if spec["systemPrompt"]:
                eid = BOOK_SYSTEM_PROMPT_ENTRIES.get(base)
                if eid is None:
                    report.add(sid, "no checklist entry for the book system prompt")
                else:
                    add(spec, "system_prompt", eid, spec["systemPrompt"], variant_language=language)
    return out
