"""Phase 2: model-facing text of every BuiltinToolSpec (descriptions and system prompts)."""
import re

SYSTEM_PROMPT_ENTRIES = {"workspace_reminder": "W-11"}
# These specs are not tools: their description is help text in settings, never sent to the model.
UI_ONLY_DESCRIPTION = {
    "workspace_reminder", "board_steward_system", "board_worker_system",
    "fusion_assistant_system", "trine_steward_system",
}

TITLE = re.compile(r"^([a-z_]+)(?:（[^）]*）)?\s*·\s*(说明|系统提示)(?:（[^）]*）)?$")


def group_of(entry):
    return entry["file"].removesuffix(".md")


def build(catalog, checklist, report):
    from build_templates import KeyDef, squash, PLACEHOLDER, tool_refs
    entries = checklist["entries"]
    tool_ids = {s["id"] for s in catalog.values() if s["isTool"]}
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

    def add(spec, kind, eid, orig_en_text):
        slot = slot_of(eid, f"{spec['id']}.{kind}")
        e = entries[eid]
        key = f"tool.{spec['id']}.{kind}"
        texts = {"original-zh": tool_refs(slot["orig_zh"], tool_ids), "roleplay-zh": tool_refs(slot["role_zh"], tool_ids),
                 "original-en": orig_en_text, "roleplay-en": tool_refs(slot["role_en"], tool_ids)}
        if squash(slot["orig_en"]) != squash(orig_en_text):
            report.add(key, f"checklist {eid} 原版 differs from source (checklist: {squash(slot['orig_en'])[:60]!r} / source: {squash(orig_en_text)[:60]!r})")
        out.append(KeyDef(key, group_of(e), e["title"], texts, vars=declared(spec, *texts.values())))

    for spec in catalog.values():
        sid = spec["id"]
        if sid not in UI_ONLY_DESCRIPTION:
            eid = by_title.get((sid, "说明"))
            if eid is None:
                report.add(sid, "no checklist entry for the description")
            else:
                add(spec, "description", eid, spec["description"])
        if spec["systemPrompt"]:
            eid = SYSTEM_PROMPT_ENTRIES.get(sid) or by_title.get((sid, "系统提示"))
            if eid is None:
                report.add(sid, "no checklist entry for the system prompt")
            else:
                add(spec, "system_prompt", eid, spec["systemPrompt"])
    return out
