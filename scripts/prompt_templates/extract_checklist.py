#!/usr/bin/env python3
"""Parse docs/archive/v2.71-提示词模板/工具提示词替换清单-2026-12-03/*.md into structured data.

Usage: extract_checklist.py [checklist_dir] > checklist.json

Output: {"entries": {ID: {"file", "title", "refs": [...], "slots": [{"label", "orig_zh", "role_zh", "orig_en", "role_en"}],
                          "params": [...]}}}
A heading entry (`### X-01　title`) yields one slot per run of the four variants; bullet-style entries label each slot with
the bullet text before it. Parameter entries (`**W-P01** `path`（file:line）` + `- 中：` / `- 英：`) yield a `param` record.
"""
import json
import pathlib
import re
import sys

DEFAULT_DIR = pathlib.Path(__file__).resolve().parents[3].parent / "docs" / "archive" / "v2.71-提示词模板" / "工具提示词替换清单-2026-12-03"
FILES = ["01", "02", "03", "04", "05", "07", "08", "09", "10", "11", "13"]
MARK = re.compile(r"\*\*(原版|扮演)·(中|英)\*\*")
HEAD = re.compile(r"^### ([A-Z]+-\d+)　(.*)$")
PARAM = re.compile(r"^\*\*([A-Z]+-P\d+)\*\*\s+`([^`]+)`(?:（([^）]*)）)?\s*$")
SAME = re.compile(r"^（同(原版|扮演)·(中|英)）$")
NAMES = {("原版", "中"): "orig_zh", ("扮演", "中"): "role_zh", ("原版", "英"): "orig_en", ("扮演", "英"): "role_en"}


def clean_inline(text):
    return text.strip().strip("　").strip()


def parse_file(path):
    lines = path.read_text(encoding="utf-8").split("\n")
    entries = {}
    params = {}
    cur = None
    i = 0
    label = None
    while i < len(lines):
        line = lines[i]
        m = HEAD.match(line)
        if m:
            cur = {"file": path.name, "title": m.group(2).strip(), "refs": [], "slots": [], "notes": []}
            entries[m.group(1)] = cur
            label = None
            i += 1
            continue
        pm = PARAM.match(line)
        if pm:
            rec = {"file": path.name, "target": pm.group(2), "ref": pm.group(3) or "", "zh": None, "en": None}
            j = i + 1
            while j < len(lines) and lines[j].startswith("- "):
                body = lines[j][2:]
                if body.startswith("中："):
                    rec["zh"] = body[2:].strip()
                elif body.startswith("英："):
                    rec["en"] = body[2:].strip()
                j += 1
            params[pm.group(1)] = rec
            cur = None
            i = j
            continue
        if line.startswith("## "):
            cur = None
            i += 1
            continue
        if cur is None:
            i += 1
            continue
        if line.startswith("`") and not cur["slots"] and not cur["refs"]:
            cur["refs"] = re.findall(r"`([^`]+)`", line)
            i += 1
            continue
        if line.startswith(">"):
            cur["notes"].append(line.lstrip("> ").strip())
            i += 1
            continue
        # bullet label (`- **label**（refs）：`) with no variant marker on it
        lm = re.match(r"^\s*- \*\*([^*]+)\*\*(.*)$", line)
        if lm and not MARK.search(line[: lm.end(1) + 2]) and lm.group(1) not in ("原版·中", "扮演·中", "原版·英", "扮演·英"):
            label = lm.group(1)
            rest = lm.group(2)
            if not MARK.search(rest):
                i += 1
                continue
        # variant markers on this line
        marks = list(MARK.finditer(line))
        if marks:
            for k, mk in enumerate(marks):
                end = marks[k + 1].start() if k + 1 < len(marks) else len(line)
                text = clean_inline(line[mk.end():end])
                name = NAMES[(mk.group(1), mk.group(2))]
                if text == "" and k + 1 == len(marks):
                    # content is a fenced block on the following lines
                    j = i + 1
                    if j < len(lines) and lines[j].startswith("```"):
                        j += 1
                        buf = []
                        while j < len(lines) and not lines[j].startswith("```"):
                            buf.append(lines[j])
                            j += 1
                        text = "\n".join(buf)
                        i = j  # closing fence
                add_variant(cur, name, text, label)
            i += 1
            continue
        i += 1
    return entries, params


def add_variant(entry, name, text, label):
    slots = entry["slots"]
    if name == "orig_zh" or not slots or name in slots[-1]:
        slots.append({"label": label})
    slots[-1][name] = text


def resolve_same(entry):
    for slot in entry["slots"]:
        for name in list(NAMES.values()):
            text = slot.get(name)
            m = SAME.match(text) if isinstance(text, str) else None
            if m:
                slot[name] = slot[NAMES[(m.group(1), m.group(2))]]


def main():
    base = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_DIR
    all_entries, all_params = {}, {}
    for prefix in FILES:
        path = next(base.glob(f"{prefix}-*.md"))
        entries, params = parse_file(path)
        for entry in entries.values():
            resolve_same(entry)
        all_entries.update(entries)
        all_params.update(params)
    json.dump({"entries": all_entries, "params": all_params}, sys.stdout, ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
