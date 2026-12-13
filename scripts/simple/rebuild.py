#!/usr/bin/env python3
"""Rebuild the bundled SQLite extension from verified, local upstream archives."""

import argparse
from array import array
from collections import Counter
import hashlib
import json
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import zlib

HERE = Path(__file__).resolve().parent
DICTIONARY = HERE.parents[1] / "app/src/main/assets/simple_dict/jieba.dict.utf8"
ARCHIVES = {
    "simple": ("simple-0.6.1", "9c6069f5e154c843d591c73bb03a07694f40c0a3dc8bfe2ccc5607ae778c415d"),
    "cppjieba": ("cppjieba-194c144d8b5ed1baf3190d07c5226e804454ab47",
                 "95e19dccad97c8607461452fab539d125a1354707f84f3179818aff34c26c800"),
}


def unpack(archives, work):
    for name, (directory, digest) in ARCHIVES.items():
        path = archives / f"{name}.tar.gz"
        if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise ValueError(f"Unexpected SHA-256 for {path}")
        with tarfile.open(path) as archive:
            archive.extractall(path=work, filter="data")
        (work / directory).rename(work / name)


def pack_pinyin(work, exporter):
    source = work / "simple"
    lines = (source / "contrib/pinyin.txt").read_text(encoding="utf-8").splitlines()
    codes = [int(line[2:line.index(":")], 16) for line in lines if line.startswith("U+")]
    # Capture upstream's exact token bytes, including its handling of combining marks.
    data = "".join(chr(cp) + "\n" for cp in codes).encode("utf-8")
    readings = subprocess.run([exporter], input=data, stdout=subprocess.PIPE, check=True).stdout.splitlines()
    # Page and group zero cover missing codepoints. Each sequence ends with an empty token.
    page_ids = [0] * ((max(codes) >> 8) + 1)
    pages = [[0] * 256]
    offsets = [0]
    tokens = bytearray(b"\0")
    groups = {}
    for cp, group in zip(codes, readings, strict=True):
        page = cp >> 8
        if not page_ids[page]:
            page_ids[page] = len(pages)
            pages.append([0] * 256)
        if group not in groups:
            groups[group] = len(offsets)
            offsets.append(len(tokens))
            tokens.extend(group + b"\0")
        pages[page_ids[page]][cp & 255] = groups[group]

    with (source / "src/PinyinIndex.hpp").open("w", encoding="ascii") as out:
        for ctype, name, values in [
            ("uint16_t", "PINYIN_PAGES", page_ids),
            ("uint16_t", "PINYIN_GROUPS", [i for page in pages for i in page]),
            ("uint32_t", "PINYIN_OFFSETS", offsets),
            ("unsigned char", "PINYIN_TOKENS", tokens),
        ]:
            print(f"static constexpr {ctype} {name}[] = {{", file=out)
            for i in range(0, len(values), 64):
                print(",".join(map(str, values[i:i + 64])) + ",", file=out)
            print("};", file=out)
    print(f"{len(codes)} codepoints, {len(pages)} pages, {len(groups)} reading groups, "
          f"{len(tokens)} token bytes", flush=True)


def pack_jieba(work):
    jieba = work / "cppjieba"
    source = DICTIONARY.read_bytes()
    if hashlib.sha256(source).digest() != hashlib.sha256((jieba / "dict/jieba.dict.utf8").read_bytes()).digest():
        raise ValueError(f"{DICTIONARY} does not match the pinned cppjieba dictionary")
    entries = {}
    frequencies = []
    for line in source.decode("utf-8").splitlines():
        word, frequency, tag = line.split()
        frequencies.append(int(frequency))
        entries[word] = (int(frequency), len(word), tag)

    # Equal frequencies, lengths and tags share one terminal. Keep integer
    # frequencies so the target's libm computes the original double weights.
    terms = sorted(set(entries.values()), key=lambda term: (term[2], term[1], term[0]))
    term_ids = {term: i for i, term in enumerate(terms, 1)}
    tags = sorted({tag for _, _, tag in terms})
    prefixes = sorted({word[:i] for word in entries for i in range(len(word) + 1)},
                      key=lambda word: (len(word), word))
    children = Counter(word[:-1] for word in prefixes if word)
    data = array("H", (ord(word[-1]) if word else 0 for word in prefixes))
    data.extend(children[word] for word in prefixes)
    data.extend(term_ids.get(entries.get(word), 0) for word in prefixes)
    if sys.byteorder != "little":
        data.byteswap()
    packed = b"".join(struct.pack("<IHH", freq, length, tags.index(tag)) for freq, length, tag in terms)
    packed += data.tobytes()
    packed += bytes(-len(packed) % 4)
    compressed = zlib.compress(packed, level=9)
    (work / "simple/contrib/jieba.z").write_bytes(compressed)
    frequencies.sort()
    include = jieba / "include/cppjieba"
    (include / "PackedIndex.hpp").write_text(f"""#pragma once
namespace cppjieba {{
struct PackedIndex {{
  static constexpr size_t nodes = {len(prefixes)}, terms = {len(terms)};
  static constexpr double total = {sum(frequencies)}, minimum = {frequencies[0]}, median = {frequencies[len(frequencies) // 2]};
  struct Entry {{ uint32_t frequency; uint16_t length, tag; }};
  Entry entries[terms];
  uint16_t labels[nodes], children[nodes], values[nodes];
}};
static constexpr const char* TAGS[] = {{{", ".join(map(json.dumps, tags))}}};
}}
""", encoding="ascii")
    shutil.copyfile(HERE / "DictTrie.hpp", include / "DictTrie.hpp")
    subprocess.run(["patch", "-p1", "--batch", "--forward", "--fuzz=0", "-i", HERE / "compact.patch"],
                   cwd=work, check=True)
    print(f"{len(entries)} words, {len(prefixes)} nodes, {len(terms)} distinct entries, "
          f"{len(packed)} bytes, {len(compressed)} compressed", flush=True)


def build(work, output, target, ndk=None):
    directory = work / target
    options = ["-DCMAKE_BUILD_TYPE=Release", f"-DUPSTREAM={work}"]
    if ndk:
        options += [f"-DCMAKE_TOOLCHAIN_FILE={ndk}/build/cmake/android.toolchain.cmake",
                    f"-DANDROID_ABI={target}", "-DANDROID_PLATFORM=android-26"]
    subprocess.run(["cmake", "-S", HERE, "-B", directory, *options], check=True)
    if target == "readings":
        subprocess.run(["cmake", "--build", directory, "--target", "readings", "--parallel", "2"], check=True)
        return
    subprocess.run(["cmake", "--build", directory, "--parallel", "2"], check=True)
    library = directory / "libsimple.so"
    result = output / target / library.name
    result.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(library, result)
    print(hashlib.sha256(result.read_bytes()).hexdigest(), result, flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archives", type=Path, help="directory with simple.tar.gz and cppjieba.tar.gz")
    parser.add_argument("output", type=Path)
    parser.add_argument("--ndk", type=Path, help="Android NDK root. Omit to build the two Linux comparison libraries")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        unpack(args.archives, work)
        host = "readings" if args.ndk else "reference"
        build(work, args.output, host)
        pack_pinyin(work, work / host / "readings")
        pack_jieba(work)
        if args.ndk:
            for abi in ("arm64-v8a", "x86_64"):
                build(work, args.output, abi, args.ndk.resolve())
        else:
            build(work, args.output, "compact")


if __name__ == "__main__":
    main()
