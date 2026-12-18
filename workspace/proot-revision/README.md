# Android history revision runtime

This directory contains the corresponding source for the two additional PRoot files per ABI in `workspace/src/main/jniLibs`. The launcher is a separate process. The default PRoot binaries, interactive terminals, ordinary local tools and the Antigravity executable stay unchanged. Remote workspaces reject this launch option.

## Source and licensing

| Component | Upstream archive | Files used | Terms |
|---|---|---|---|
| Termux PRoot 5.1.107.96 | [src.tgz](https://codeload.github.com/termux/proot/tar.gz/refs/tags/v5.1.107.96) | src tree and COPYING | GPL-2.0-or-later |
| talloc 2.4.2 | [talloc.tar.gz](https://www.samba.org/ftp/talloc/talloc-2.4.2.tar.gz) | talloc.c and talloc.h | LGPL-3.0-or-later |
| libandroid-shmem 0.7 | [shmem.tgz](https://codeload.github.com/termux/libandroid-shmem/tar.gz/refs/tags/v0.7) | shmem.c, shm.h and LICENSE | BSD-3-Clause |
| json-c 0.17 | [json-c.tgz](https://codeload.github.com/json-c/json-c/tar.gz/refs/tags/json-c-0.17-20230812) | library sources, headers, CMake files and notices | MIT |

The corresponding license texts are included in the app under [notices](../../app/src/main/resources/notices/). The archives in [source](source) contain the files used in this build. For an independent check, save the four upstream archives under the names shown above in a separate directory. Invoke `python3 -I prepare.py /path/to/archives /path/to/fresh-subsets` and compare the output to `source`. The program verifies the original upstream digests, excludes unrelated tests, programs and generated documentation, normalizes archive metadata and replaces the personal directory in four example comments with a neutral name. The recorded input hashes in [upstream.sha256](upstream.sha256) cover these subsets.

RikkiHub contributors modified the PRoot build and command handling on 2026-12-18 in [android.patch](android.patch) and added [agy-revision.c](agy-revision.c) under GPL-2.0-or-later. This build uses a static talloc library. The source supplied here permits rebuilding the launcher against a modified version of talloc. See also the GPL-3.0 and LGPL-3.0 sections in [terms.txt](../../app/src/main/resources/notices/terms.txt). The launcher has its own version identifier. The Android adaptation includes [replace.h](replace.h) for the selected talloc sources, the shared-memory header, system library linkage, the 64-bit loaders and 16 KiB ELF segment alignment.

## Rebuild and relink

Run in this directory on x86_64 Linux with Bash, GNU Make, CMake, GNU tar, patch, sha256sum, readelf, Python 3 and Android NDK 28.2.13676358. Set `NDK` to the NDK directory if it is outside the SDK's default location. The build targets Android API 28 and later. It needs no network, signing keys or Gradle.

```sh
bash build.sh
python3 -I verify.py ../build/proot-revision
```

An optional first argument to build.sh selects another output directory. The verifier compares all four results byte for byte with the files packaged from the matching ABI, checks ELF architecture, dependencies, interpreter and load segments. Alignment at 16384 bytes is compatible with both 4096 and 16384 byte pages. Runtime behavior on a particular page size still needs separate observation.

To relink with a modified talloc, unpack `source/talloc.tar.gz` in a new folder, edit the library files and rearchive their relative paths without an enclosing directory. In your own build copy replace that archive, update its entry in `upstream.sha256`, then run `bash build.sh` to rebuild the static library and relink both launchers. Replace the corresponding revision files under each ABI with your own outputs. The Android app must be built and signed with your own suitable key to package modified files. Original hashes are only expected for unchanged source and toolchains.

## Scope and verification

The caller creates a new app-private directory whose final component is the canonical lower-case session UUID. Its only children are empty directories named `inbox` and `notices`. All three directories require mode 0700. Keep this directory outside every guest mount and the root filesystem. Prepare the session-specific empty target directory in the revised view before the required nested bind. An existing queue must be reconciled beforehand.

Only the local revision launcher receives the trusted host setting and the required binding of that inbox to the selected session's messages directory. The launcher refuses a missing or mismatched binding. The extension checks the exact session, message ID, system sender, priority, hidden flag, fixed lifecycle text and absence of tool or step payloads. The original JSON and delivery marker for a matching reload notification are retained in the host notices directory. Other records, including task results and user-visible messages, keep their normal route.

Run `python3 -I test-notice.py` on a host with a C compiler and json-c development files, or set `JSON_C` to a local json-c installation prefix. These offline fixtures use generated IDs and local files. The additional launcher does not provide an operating-system security boundary. Host callers must still verify session ownership, workspace, permissions, step consistency, and completion of earlier work.
