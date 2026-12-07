"""Phase 3: one-sentence tool errors and results that built-in tools produce in English.

Each key is matched by `PromptTexts.translate` against the code-produced message (the original-en text is the pattern).
Entries that are only a fragment of a longer tool output cannot be matched as a whole message and are listed in NOT_LIVE.
"""
import re

RANGES = (
    [("E", n) for n in range(1, 85)]
    + [("L", n) for n in range(19, 42)]
    + [("M", n) for n in [3, 10, 11, 12, 13, 15, 16, 17, 18, 22, 23] + list(range(26, 33)) + list(range(36, 46))]
    + [("S", n) for n in [1, 2, 3, 4, 5, 6, 7, 9, 10]]
    + [("F", n) for n in [6, 7, 26]]
)
# Entries made of several one-line messages joined with " / " in the checklist.
SPLIT = {"E-02", "E-30", "E-53", "L-31", "M-37", "S-06", "S-09", "S-10"}
# Not a whole message: a header, footer or note inside a longer output, or fixed words substituted into another message.
# Data from the tool call itself (its arguments) that a translation may use although the English message does not carry it.
AMBIENT = {"E-07": ["path"]}
# L-13..L-18 (pseudo read/write replies) are written when the request is assembled, not by a tool execution;
# E-08 sits in a `description` field next to file data. Neither reaches the translator.
NOT_LIVE = {"E-08", "E-27", "E-34", "E-43", "E-56", "E-83", "E-62", "E-63", "M-14"}

IDENT = re.compile(r"\{([A-Za-z_][A-Za-z0-9_]*)\}")


def to_double(text):
    """`{name}` (the checklist's notation for runtime data) becomes `{{name}}`; `{{name}}` stays."""
    return IDENT.sub(lambda m: "{{" + m.group(1) + "}}", re.sub(r"\{\{([A-Za-z_][A-Za-z0-9_]*)\}\}", r"{\1}", text))


def build(catalog, checklist, report):
    from build_templates import KeyDef, PLACEHOLDER
    out = []
    shapes, duplicates = {}, []
    entries = checklist["entries"]
    for prefix, n in RANGES:
        eid = f"{prefix}-{n:02d}"
        e = entries.get(eid)
        if e is None or eid in NOT_LIVE:
            continue
        group = e["file"].removesuffix(".md")
        for si, slot in enumerate(e["slots"]):
            variants = {t: slot[t] for t in ("orig_zh", "role_zh", "orig_en", "role_en")}
            parts = {t: [x.strip() for x in v.split(" / ")] if eid in SPLIT else [v] for t, v in variants.items()}
            counts = {len(p) for p in parts.values()}
            if len(counts) != 1:
                report.add(eid, f"alternatives differ across variants: { {t: len(p) for t, p in parts.items()} }")
                continue
            for pi in range(counts.pop()):
                suffix = ""
                if len(e["slots"]) > 1:
                    suffix += f".{si + 1}"
                if eid in SPLIT:
                    suffix += f".{pi + 1}"
                texts = {tid: to_double(parts[src][pi]) for tid, src in
                         (("original-zh", "orig_zh"), ("roleplay-zh", "role_zh"), ("original-en", "orig_en"), ("roleplay-en", "role_en"))}
                names = []
                for t in texts.values():
                    for name in PLACEHOLDER.findall(t):
                        if name != "user" and not name.startswith("tool:") and name not in names:
                            names.append(name)
                kd = KeyDef(f"result.{eid.lower().replace('-', '')}{suffix}", group, e["title"], texts, vars=names, match=True)
                kd.ambient = AMBIENT.get(eid, [])
                # Two messages with the same wording (up to the placeholder names) cannot be told apart: keep the first.
                shape = PLACEHOLDER.sub("{}", texts["original-en"])
                if shape in shapes:
                    duplicates.append(f"{kd.key} = {shapes[shape]}")
                    continue
                shapes[shape] = kd.key
                out.append(kd)
    if duplicates:
        print("duplicate message patterns skipped:", ", ".join(duplicates))
    return out
