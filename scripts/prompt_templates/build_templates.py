#!/usr/bin/env python3
"""Generate common/src/main/resources/prompt/{registry,original-zh,roleplay-zh,original-en,roleplay-en}.json.

Inputs (all produced from the frozen baseline source):
  - catalog.json   : `PromptCatalogDumpTest` output (exact default text of every BuiltinToolSpec)
  - checklist.json : extract_checklist.py output (the user-approved four-way copy)
Usage: build_templates.py --catalog catalog.json --checklist checklist.json [--check]
Each phase module in phases/ contributes KeyDefs; the output is regenerated from scratch and written in registry order.
"""
import argparse
import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT = ROOT / "common" / "src" / "main" / "resources" / "prompt"
TEMPLATES = {
    "original-zh": ("原版·中", "zh-CN"),
    "roleplay-zh": ("扮演·中", "zh-CN"),
    "original-en": ("原版·英", None),
    "roleplay-en": ("扮演·英", "en"),
}
PLACEHOLDER = re.compile(r"(?<!\\)\{\{([^{}]+?)\}\}")


def tool_refs(text, tool_ids):
    """A tool named in single backticks follows the tool's final name (`{{tool:id}}`), so a renamed tool stays correct.
    Only used for texts that are not byte-identical to the shipped default."""
    return re.sub(r"(?<!`)`([a-z_]+)`(?!`)", lambda m: f"`{{{{tool:{m.group(1)}}}}}`" if m.group(1) in tool_ids else m.group(0), text)


class KeyDef:
    def __init__(self, key, group, title, texts, vars=(), required_vars=(), format=None, render="shell", legacy=(), match=False):
        self.key, self.group, self.title = key, group, title
        self.texts = texts  # template id -> text
        self.vars, self.required_vars, self.format, self.render, self.legacy = list(vars), list(required_vars), format, render, list(legacy)
        self.match = match
        self.ambient = []  # data a translation may use that the English message does not carry (the call's own arguments)


def squash(text):
    return re.sub(r"\s+", " ", text).strip()


def data_placeholders(text):
    return {n for n in PLACEHOLDER.findall(text) if n != "user" and not n.startswith("tool:")}


class Report:
    def __init__(self):
        self.problems = []

    def add(self, where, msg):
        self.problems.append(f"{where}: {msg}")


def finish(keydefs, report):
    seen = set()
    for kd in keydefs:
        if kd.key in seen:
            report.add(kd.key, "duplicate key")
        seen.add(kd.key)
        for tid in TEMPLATES:
            if tid not in kd.texts:
                report.add(kd.key, f"missing text for {tid}")
                continue
            used = data_placeholders(kd.texts[tid])
            extra = used - set(kd.vars)
            if extra:
                report.add(kd.key, f"{tid} uses undeclared placeholders {sorted(extra)}")
            lack = set(kd.required_vars) - used
            if lack:
                report.add(kd.key, f"{tid} lacks required {sorted(lack)}")
            if kd.match and tid != "original-en" and "original-en" in kd.texts:
                # a translated message can only use data that the English message carries
                beyond = used - data_placeholders(kd.texts["original-en"]) - set(kd.ambient)
                if beyond:
                    report.add(kd.key, f"{tid} uses data the English message does not carry: {sorted(beyond)}")


def write(keydefs):
    OUT.mkdir(parents=True, exist_ok=True)
    registry = []
    for kd in keydefs:
        item = {"key": kd.key, "group": kd.group, "title": kd.title}
        if kd.vars: item["vars"] = kd.vars
        if kd.required_vars: item["required_vars"] = kd.required_vars
        if kd.format: item["format"] = kd.format
        if kd.render != "shell": item["render"] = kd.render
        if kd.match: item["match"] = True
        if kd.legacy: item["legacy"] = kd.legacy
        registry.append(item)
    (OUT / "registry.json").write_text(json.dumps(registry, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    for tid, (name, locale) in TEMPLATES.items():
        doc = {"id": tid, "name": name}
        if locale: doc["locale"] = locale
        doc["entries"] = {kd.key: kd.texts[tid] for kd in keydefs}
        (OUT / f"{tid}.json").write_text(json.dumps(doc, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--catalog", required=True)
    ap.add_argument("--checklist", required=True)
    ap.add_argument("--check", action="store_true", help="only report problems, do not write")
    args = ap.parse_args()
    sys.path.insert(0, str(pathlib.Path(__file__).parent))
    catalog = {s["id"]: s for s in json.load(open(args.catalog))}
    checklist = json.load(open(args.checklist))
    report = Report()
    keydefs = []
    from phases import phase2_tools
    keydefs += phase2_tools.build(catalog, checklist, report)
    from phases import phase3_messages
    keydefs += phase3_messages.build(catalog, checklist, report)
    from phases import phase3_generic
    keydefs += phase3_generic.build(catalog, checklist, report)
    finish(keydefs, report)
    for p in report.problems:
        print("PROBLEM", p)
    print(f"{len(keydefs)} keys, {len(report.problems)} problems")
    if not args.check and not report.problems:
        write(keydefs)
    return 1 if report.problems else 0


if __name__ == "__main__":
    sys.exit(main())
