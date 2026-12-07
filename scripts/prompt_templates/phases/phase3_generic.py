"""Phase 3: generic tool result texts that the generation loop writes itself (denied, not found, unavailable, cancelled, ...)."""
from .phase3_messages import to_double

GENERIC = {
    "F-01": ("result.f01", ["reason"]),
    "F-02": ("result.f02", ["toolName"]),
    "F-03": ("result.f03", ["toolName", "detail"]),
    "F-04": ("result.f04", ["toolName", "reason"]),
    "F-05": ("result.f05", ["toolName", "simpleName", "message"]),
    "F-09": ("result.f09", []),
    "F-10": ("prompt.f10", []),
    "F-27": ("prompt.f27", []),
}
# F-28: fixed words that fill other messages' placeholders, in the checklist's order.
F28_USED = {"no_reason"}
F28_NAMES = ["no_reason", "write_file", "bash_tool", "file_read_tool", "outputs_dir_unavailable",
             "storage_full", "storage_read_only", "permission_denied", "storage_io_error"]


def build(catalog, checklist, report):
    from build_templates import KeyDef
    entries = checklist["entries"]
    out = []
    ids = {"original-zh": "orig_zh", "roleplay-zh": "role_zh", "original-en": "orig_en", "roleplay-en": "role_en"}
    for eid, (key, names) in GENERIC.items():
        e = entries[eid]
        slot = e["slots"][0]
        texts = {tid: to_double(slot[src]) for tid, src in ids.items()}
        out.append(KeyDef(key, e["file"].removesuffix(".md"), e["title"], texts, vars=names))

    # F-11: the shell around an unexpected exception. The shipped default keeps the exception class and the stack.
    e = entries["F-11"]
    slot = e["slots"][0]
    texts = {
        "original-en": "[{{exceptionClass}}] {{message}}\n{{stack}}",
        "original-zh": slot["orig_zh"].replace("{消息}", "{{messageOrClass}}"),
        "roleplay-zh": slot["role_zh"].replace("{消息}", "{{messageOrClass}}"),
        "roleplay-en": to_double(slot["role_en"]).replace("{{message}}", "{{messageOrClass}}"),
    }
    out.append(KeyDef("result.f11", e["file"].removesuffix(".md"), e["title"], texts,
                      vars=["exceptionClass", "message", "stack", "messageOrClass"]))

    e = entries["F-28"]
    slot = e["slots"][0]
    parts = {tid: [x.strip() for x in slot[src].split(" / ")] for tid, src in ids.items()}
    if {len(p) for p in parts.values()} != {len(F28_NAMES)}:
        report.add("F-28", f"expected {len(F28_NAMES)} words per variant, got { {t: len(p) for t, p in parts.items()} }")
        return out
    # Only the words the code actually fills in from the template get keys; the rest belong to texts not migrated yet.
    for i, name in enumerate(F28_NAMES):
        if name in F28_USED:
            out.append(KeyDef(f"fragment.f28.{name}", e["file"].removesuffix(".md"), e["title"], {tid: parts[tid][i] for tid in ids}))
    return out
