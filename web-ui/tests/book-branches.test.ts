import assert from "node:assert/strict";
import { test } from "node:test";

import api, { ApiError } from "../app/services/api";
import {
  applyLinkedBranchChoice,
  bookApi,
  bookBranchesQueryKey,
  branchApiErrorKey,
  branchBlockChoice,
  branchDisplayName,
  branchRemovesLockedPassage,
  canSubmitBranchMerge,
  isBranchPath,
  unresolvedBranchConflicts,
  type BranchMerge,
  type BranchMergeBlock,
} from "../app/overlay/lib/book";

const path = ".book/branches/0123456789abcdef0123456789abcdef/另一稿.v2.MD";

function block(index: number, extra: Partial<BranchMergeBlock> = {}): BranchMergeBlock {
  return {
    index,
    kind: "conflict",
    base: ["旧文"],
    ours: ["正文"],
    theirs: ["平行稿"],
    locked: false,
    nearOursEdit: false,
    sameTextLink: false,
    allowNeither: true,
    allowMoveMerged: false,
    defaultChoice: null,
    ...extra,
  };
}

test("branch paths use the reserved prefix and display a filename without its final extension", () => {
  assert.equal(isBranchPath(path), true);
  assert.equal(isBranchPath(".book/branches-other/change.md"), false);
  assert.equal(isBranchPath(".book/branches"), false);
  assert.equal(isBranchPath("notes/.book/branches/change.md"), false);
  assert.equal(isBranchPath("章一.md"), false);
  assert.equal(branchDisplayName(path), "另一稿.v2");
  assert.equal(branchDisplayName(".book/branches/key/新结尾.markdown"), "新结尾");
  assert.equal(branchDisplayName(".book/branches/key/草稿.txt"), "草稿");
  assert.deepEqual(bookBranchesQueryKey("w"), ["workspaces", "w", "book", "branches"]);
});

test("unlocked and locked independent changes use their server defaults and conflicts require a choice", () => {
  const open = block(0, { kind: "only_theirs", defaultChoice: "theirs", allowNeither: false });
  const locked = block(1, { kind: "only_theirs", locked: true, defaultChoice: "ours", allowNeither: false });
  const conflict = block(2);
  const anotherConflict = block(3);
  assert.equal(branchBlockChoice(open, {}), "theirs");
  assert.equal(branchBlockChoice(locked, {}), "ours");
  assert.equal(branchBlockChoice(locked, { 1: "theirs" }), "theirs");
  assert.equal(branchBlockChoice(conflict, {}), null);
  assert.deepEqual(unresolvedBranchConflicts([open, locked, conflict, anotherConflict], { 3: "both_theirs_first" }), [conflict]);
});

test("linked moves and same-text groups synchronize the whole group without touching other picks", () => {
  const a = block(0, { moveGroupId: 0, allowNeither: false, allowMoveMerged: true });
  const b = block(1, { moveGroupId: 0, allowNeither: false, allowMoveMerged: true });
  const c = block(2, { moveGroupId: 2, sameTextLink: true, allowNeither: false });
  const d = block(3, { moveGroupId: 2, sameTextLink: true, allowNeither: false });
  const independent = block(4);
  const blocks = [a, b, c, d, independent];
  const previous = { 4: "neither" } as const;
  const moved = applyLinkedBranchChoice(blocks, previous, b, "move_merged");
  assert.deepEqual(moved, { 0: "move_merged", 1: "move_merged", 4: "neither" });
  const linked = applyLinkedBranchChoice(blocks, moved, c, "theirs");
  assert.deepEqual(linked, { ...moved, 2: "theirs", 3: "theirs" });
  assert.deepEqual(applyLinkedBranchChoice(blocks, linked, independent, "ours"), { ...linked, 4: "ours" });
  assert.deepEqual(previous, { 4: "neither" });
  assert.deepEqual(unresolvedBranchConflicts(blocks, linked), []);
});

test("the lock deletion warning applies only to a locked block selected as neither", () => {
  const blocks = [block(0, { locked: true }), block(1)];
  assert.equal(branchRemovesLockedPassage(blocks, {}), false);
  assert.equal(branchRemovesLockedPassage(blocks, { 0: "ours", 1: "neither" }), false);
  assert.equal(branchRemovesLockedPassage(blocks, { 0: "theirs" }), false);
  assert.equal(branchRemovesLockedPassage(blocks, { 0: "neither" }), true);
});

test("merge submission requires blocks, a usable base, an unlocked chapter and every conflict resolved", () => {
  const merge: BranchMerge = {
    branchId: "b",
    branchName: "另一稿",
    branchPath: path,
    chapterPath: "章一.md",
    chapterTitle: "章一",
    chapterRevision: "main",
    branchRevision: "draft",
    baseSha: "base",
    chapterLocked: false,
    baseMissing: false,
    noChange: false,
    alreadySame: false,
    layoutOnly: false,
    layoutDiff: false,
    wholeOnly: false,
    blocks: [block(0), block(1, { locked: true })],
    pendingReplaces: [],
    canApplyAllReplaces: false,
    replaceHistoryTruncated: false,
  };
  const choices = { 0: "theirs", 1: "neither" } as const;
  assert.equal(canSubmitBranchMerge(merge, { 0: "theirs" }), false);
  assert.equal(canSubmitBranchMerge(merge, choices), true);
  assert.equal(canSubmitBranchMerge({ ...merge, blocks: [] }, choices), false);
  for (const flag of ["chapterLocked", "baseMissing", "noChange", "alreadySame", "layoutOnly", "wholeOnly"] as const) {
    assert.equal(canSubmitBranchMerge({ ...merge, [flag]: true }, choices), false, flag);
  }
});

test("coded branch errors distinguish duplicate names from revision conflicts", () => {
  assert.equal(branchApiErrorKey(new ApiError("conflict", 409, "BRANCH_DUPLICATE_NAME")), "book.branch.duplicate_name");
  assert.equal(branchApiErrorKey(new ApiError("conflict", 409, "FILE_REVISION_CONFLICT")), "book.branch.conflict");
  assert.equal(branchApiErrorKey(new ApiError("failed", 503, "BRANCH_TABLE_BROKEN")), "book.branch.broken");
  assert.equal(branchApiErrorKey(new Error("conflict")), "book.branch.failed");
});

test("branch API uses the route methods, encoded identifiers and exact request bodies", async (context) => {
  const calls: unknown[][] = [];
  context.mock.method(api, "get", async (url: string) => { calls.push(["GET", url]); });
  context.mock.method(api, "post", async (url: string, body: unknown, options: unknown) => {
    calls.push(["POST", url, body, options]);
  });
  const root = "workspaces/w/book/branches";
  const branchId = "id/1";
  const branch = `${root}/id%2F1`;
  const chapter = { path: "卷一/章一.md", name: "另一稿" };
  const revisions = { chapterRevision: "rev-main", branchRevision: "rev-branch" };
  const merge = { ...revisions, baseSha: "base", choices: { 0: "theirs", 2: "move_merged" } } as const;
  const selected = { replaceId: "r1", starts: [0, 14], branchRevision: "rev-branch" };
  const all = { all: true, branchRevision: "rev-branch" } as const;
  const post = (url: string, body: unknown) => ["POST", url, body, { retry: 0 }];

  await bookApi.branches("w");
  await bookApi.branches("w", "key/?");
  await bookApi.reloadBranches("w");
  await bookApi.createBranch("w", chapter);
  await bookApi.createBranch("w", { ...chapter, versionSha: "v1" });
  await bookApi.renameBranch("w", branchId, "新稿");
  await bookApi.deleteBranch("w", branchId);
  await bookApi.promoteBranch("w", branchId);
  await bookApi.promoteBranch("w", branchId, "另存");
  await bookApi.branchReplacePreview("w", branchId);
  await bookApi.replaceMainWithBranch("w", branchId, revisions);
  await bookApi.branchMerge("w", branchId);
  await bookApi.applyBranchReplace("w", branchId, selected);
  await bookApi.applyBranchReplace("w", branchId, { ...selected, starts: [] });
  await bookApi.applyBranchReplace("w", branchId, all);
  await bookApi.dismissBranchReplaces("w", branchId, ["r1", "r2"]);
  await bookApi.mergeBranch("w", branchId, merge);
  await bookApi.undoBranchWrite("w", branchId, "before", "written");

  assert.deepEqual(calls, [
    ["GET", root],
    ["GET", `${root}?chapterKey=key%2F%3F`],
    post(`${root}/reload`, {}),
    post(root, chapter),
    post(root, { ...chapter, versionSha: "v1" }),
    post(`${branch}/rename`, { name: "新稿" }),
    post(`${branch}/delete`, {}),
    post(`${branch}/promote`, {}),
    post(`${branch}/promote`, { name: "另存" }),
    ["GET", `${branch}/replace-preview`],
    post(`${branch}/replace-main`, revisions),
    ["GET", `${branch}/merge`],
    post(`${branch}/apply-replace`, selected),
    post(`${branch}/apply-replace`, { ...selected, starts: [] }),
    post(`${branch}/apply-replace`, all),
    post(`${branch}/dismiss-replace`, { replaceIds: ["r1", "r2"] }),
    post(`${branch}/merge`, merge),
    post(`${branch}/undo`, { beforeSha: "before", writtenRevision: "written" }),
  ]);
});
