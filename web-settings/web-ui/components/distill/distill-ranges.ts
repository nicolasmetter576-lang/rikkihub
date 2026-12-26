import { DEFAULT_DISTILL_SAMPLING } from "@overlay/lib/distill";
import type {
  DistillMaterial,
  DistillMaterialSection,
  DistillSampling,
  DistillTextRange,
} from "@overlay/lib/distill-types";

/** Sort, drop empty ranges, and merge overlapping or adjacent half-open UTF-16 ranges. */
export function normalizeRanges(ranges: readonly DistillTextRange[]): DistillTextRange[] {
  const valid = ranges
    .filter((r) => Number.isFinite(r.start) && Number.isFinite(r.end) && r.end > r.start)
    .map((r) => ({ start: Math.max(0, Math.trunc(r.start)), end: Math.max(0, Math.trunc(r.end)) }))
    .filter((r) => r.end > r.start)
    .sort((a, b) => (a.start !== b.start ? a.start - b.start : a.end - b.end));

  const merged: DistillTextRange[] = [];
  for (const range of valid) {
    const last = merged[merged.length - 1];
    if (last && range.start <= last.end) {
      if (range.end > last.end) {
        last.end = range.end;
      }
    } else {
      merged.push({ start: range.start, end: range.end });
    }
  }
  return merged;
}

/** Ordered, non-overlapping, non-empty intersection of two range lists. */
export function intersectRanges(
  left: readonly DistillTextRange[],
  right: readonly DistillTextRange[],
): DistillTextRange[] {
  const a = normalizeRanges(left);
  const b = normalizeRanges(right);
  const out: DistillTextRange[] = [];
  let i = 0;
  let j = 0;
  while (i < a.length && j < b.length) {
    const start = Math.max(a[i].start, b[j].start);
    const end = Math.min(a[i].end, b[j].end);
    if (end > start) {
      out.push({ start, end });
    }
    if (a[i].end < b[j].end) {
      i += 1;
    } else {
      j += 1;
    }
  }
  return out;
}

/** Ordered, non-overlapping difference `source \ excluded`; never bridges exclusion gaps. */
export function subtractRanges(
  source: readonly DistillTextRange[],
  excluded: readonly DistillTextRange[],
): DistillTextRange[] {
  const a = normalizeRanges(source);
  const b = normalizeRanges(excluded);
  if (a.length === 0 || b.length === 0) return a;

  const out: DistillTextRange[] = [];
  let j = 0;
  for (const seg of a) {
    let cursor = seg.start;
    while (j < b.length && b[j].end <= seg.start) {
      j += 1;
    }
    let k = j;
    while (k < b.length && b[k].start < seg.end) {
      if (b[k].start > cursor) {
        out.push({ start: cursor, end: Math.min(seg.end, b[k].start) });
      }
      cursor = Math.max(cursor, b[k].end);
      if (cursor >= seg.end) break;
      k += 1;
    }
    if (cursor < seg.end) {
      out.push({ start: cursor, end: seg.end });
    }
  }
  return out;
}

/** Deduplicated UTF-16 character length covered by a range list. */
export function sumRangeChars(ranges: readonly DistillTextRange[]): number {
  const norm = normalizeRanges(ranges);
  let total = 0;
  for (const r of norm) {
    total += r.end - r.start;
  }
  return total;
}

/** Selected chapter ranges before subtracting user exclusions. */
export function computeSelectedSectionRanges(
  sections: readonly DistillMaterialSection[],
): DistillTextRange[] {
  const ranges: DistillTextRange[] = [];
  for (const section of sections) {
    if (!section.selected || section.end <= section.start) continue;
    const last = ranges[ranges.length - 1];
    if (last && last.end === section.start) {
      last.end = section.end;
    } else {
      ranges.push({ start: section.start, end: section.end });
    }
  }
  return ranges;
}

/** Allowed ranges for a material: selected chapters minus user-excluded intervals. */
export function computeAllowedRanges(material: DistillMaterial): DistillTextRange[] {
  const selected = computeSelectedSectionRanges(material.sections);
  const excluded = material.excluded ?? [];
  return subtractRanges(selected, excluded);
}

export function getMaterialSampling(material: DistillMaterial): DistillSampling {
  const raw = material.sampling;
  if (!raw) return { ...DEFAULT_DISTILL_SAMPLING, ranges: [] };
  const mode =
    raw.mode === "uniform" || raw.mode === "random" || raw.mode === "manual" ? raw.mode : "full";
  return {
    mode,
    count:
      typeof raw.count === "number" && Number.isFinite(raw.count) && raw.count > 0
        ? Math.trunc(raw.count)
        : DEFAULT_DISTILL_SAMPLING.count,
    length:
      typeof raw.length === "number" && Number.isFinite(raw.length) && raw.length > 0
        ? Math.trunc(raw.length)
        : DEFAULT_DISTILL_SAMPLING.length,
    seed: typeof raw.seed === "number" && Number.isFinite(raw.seed) ? Math.trunc(raw.seed) : 0,
    ranges: Array.isArray(raw.ranges) ? normalizeRanges(raw.ranges) : [],
  };
}

/**
 * True when any active material is in a non-full sampling mode.
 * Ordinary sampling is a task-level reading scope: while active, sibling `full` books
 * (including newly added or re-enabled books) contribute zero segments until sampled or switched to full.
 */
export function isTaskSamplingActive(activeMaterials: readonly DistillMaterial[]): boolean {
  return activeMaterials.some((material) => getMaterialSampling(material).mode !== "full");
}

/**
 * Effective UTF-16 ranges that will actually be read/sent for one material in isolation.
 * Never falls back to full text when a sampling mode has zero remaining ranges.
 */
export function computeEffectiveMaterialRanges(material: DistillMaterial): DistillTextRange[] {
  const allowed = computeAllowedRanges(material);
  const sampling = getMaterialSampling(material);
  if (sampling.mode === "full") return allowed;
  if (sampling.ranges.length === 0) return [];
  return intersectRanges(sampling.ranges, allowed);
}

/**
 * Task-level effective UTF-16 ranges for a material inside an active multi-material run.
 * Whenever any active book is in sampling mode, `full` books contribute zero ranges (`[]`).
 */
export function computeEffectiveMaterialRangesForRun(
  material: DistillMaterial,
  taskSamplingActive: boolean,
): DistillTextRange[] {
  const sampling = getMaterialSampling(material);
  if (taskSamplingActive && sampling.mode === "full") return [];
  return computeEffectiveMaterialRanges(material);
}

/**
 * In `assigned` mode, empty `blockIds` means unassigned (excluded from the run).
 * A material participates only when at least one of its assigned block IDs is a current target block.
 */
export function doesMaterialParticipateInAssignedMode(
  material: DistillMaterial,
  targetBlockIds: readonly string[],
): boolean {
  const assigned = material.blockIds ?? [];
  if (assigned.length === 0 || targetBlockIds.length === 0) return false;
  const targetSet = new Set(targetBlockIds);
  return assigned.some((id) => targetSet.has(id));
}

/** Filter active materials to those that actually contribute input under the chosen multi-material mode. */
export function computeParticipatingMaterialsForRun(
  activeMaterials: readonly DistillMaterial[],
  materialMode: "combined" | "separate" | "assigned",
  targetBlockIds?: readonly string[] | null,
): DistillMaterial[] {
  if (activeMaterials.length < 2 || materialMode !== "assigned") {
    return [...activeMaterials];
  }
  const targets = targetBlockIds ?? [];
  return activeMaterials.filter((material) =>
    doesMaterialParticipateInAssignedMode(material, targets),
  );
}

/**
 * Project virtual windows in `[0, totalAllowed)` back onto discontinuous `allowed` ranges.
 * Never bridges gaps between unselected chapters or excluded intervals.
 */
function projectVirtualWindowsToAllowed(
  virtualWindows: readonly DistillTextRange[],
  allowed: readonly DistillTextRange[],
): DistillTextRange[] {
  const normWindows = normalizeRanges(virtualWindows);
  if (normWindows.length === 0 || allowed.length === 0) return [];

  const result: DistillTextRange[] = [];
  let acc = 0;
  let wIdx = 0;

  for (const seg of allowed) {
    const segLen = seg.end - seg.start;
    if (segLen <= 0) continue;
    const segVStart = acc;
    const segVEnd = acc + segLen;

    while (wIdx < normWindows.length && normWindows[wIdx].end <= segVStart) {
      wIdx += 1;
    }

    let k = wIdx;
    while (k < normWindows.length && normWindows[k].start < segVEnd) {
      const overlapStart = Math.max(segVStart, normWindows[k].start);
      const overlapEnd = Math.min(segVEnd, normWindows[k].end);
      if (overlapEnd > overlapStart) {
        result.push({
          start: seg.start + (overlapStart - segVStart),
          end: seg.start + (overlapEnd - segVStart),
        });
      }
      k += 1;
    }

    acc = segVEnd;
  }

  return normalizeRanges(result);
}

/** Normalize any numeric seed into a non-zero positive 31-bit integer (`1..0x7fffffff`). */
export function normalizeSamplingSeed(seed: number): number {
  if (!Number.isFinite(seed)) return 1;
  const masked = (Math.trunc(seed) & 0x7fffffff) >>> 0;
  return masked === 0 ? 1 : masked;
}

/** Standard 32-bit Mulberry32 PRNG seeded with a non-zero positive 31-bit integer. */
export function createMulberry32(seed: number): () => number {
  let state = normalizeSamplingSeed(seed);
  return () => {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = Math.imul(state ^ (state >>> 15), 1 | state);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/**
 * Compute N centered windows in virtual coordinate space `[0, total)`.
 * Center = `floor(total * ((i + 0.5) / count))` (uniform) or `floor(total * rng())` (random),
 * start = clamp(`center - floor(length / 2)`, `0..max(0, total - length)`), end = `min(total, start + length)`.
 */
function computeVirtualSampleWindows(
  total: number,
  mode: "uniform" | "random",
  count: number,
  length: number,
  seed: number,
): DistillTextRange[] {
  const safeTotal = Math.max(0, Math.trunc(total));
  const safeCount = Math.max(0, Math.trunc(count));
  const safeLength = Math.max(0, Math.trunc(length));
  if (safeTotal <= 0 || safeCount <= 0 || safeLength <= 0) return [];
  if (safeTotal <= safeLength) {
    return [{ start: 0, end: safeTotal }];
  }

  const maxStart = Math.max(0, safeTotal - safeLength);
  const halfLength = Math.floor(safeLength / 2);
  const rng = mode === "random" ? createMulberry32(seed) : null;
  const windows: DistillTextRange[] = [];

  for (let i = 0; i < safeCount; i += 1) {
    const ratio = rng ? rng() : (i + 0.5) / safeCount;
    const center = Math.floor(safeTotal * ratio);
    const start = Math.max(0, Math.min(maxStart, center - halfLength));
    const end = Math.min(safeTotal, start + safeLength);
    if (end > start) {
      windows.push({ start, end });
    }
  }

  return normalizeRanges(windows);
}

/** Evenly spaced centered sample windows across the continuous allowed length of one material. */
export function computeUniformSampleRanges(
  allowed: readonly DistillTextRange[],
  count: number,
  length: number,
): DistillTextRange[] {
  const normAllowed = normalizeRanges(allowed);
  const total = sumRangeChars(normAllowed);
  const windows = computeVirtualSampleWindows(total, "uniform", count, length, 1);
  return projectVirtualWindowsToAllowed(windows, normAllowed);
}

/** Deterministic random sample windows driven by a non-zero positive 31-bit Mulberry32 seed. */
export function computeRandomSampleRanges(
  allowed: readonly DistillTextRange[],
  count: number,
  length: number,
  seed: number,
): DistillTextRange[] {
  const normAllowed = normalizeRanges(allowed);
  const total = sumRangeChars(normAllowed);
  const windows = computeVirtualSampleWindows(total, "random", count, length, seed);
  return projectVirtualWindowsToAllowed(windows, normAllowed);
}

/**
 * Draw `count` total segments across all active materials concatenated in display order.
 * Every active material receives its explicit normalized range list (possibly `[]`).
 */
export function computeMultiMaterialSampleRanges(
  activeMaterials: readonly DistillMaterial[],
  mode: "uniform" | "random",
  count: number,
  length: number,
  seed: number,
): Record<string, DistillTextRange[]> {
  const result: Record<string, DistillTextRange[]> = {};
  const pieces: Array<{
    materialId: string;
    vStart: number;
    vEnd: number;
    realStart: number;
  }> = [];

  let total = 0;
  for (const material of activeMaterials) {
    result[material.id] = [];
    const allowed = computeAllowedRanges(material);
    for (const seg of allowed) {
      const len = seg.end - seg.start;
      if (len <= 0) continue;
      pieces.push({
        materialId: material.id,
        vStart: total,
        vEnd: total + len,
        realStart: seg.start,
      });
      total += len;
    }
  }

  if (total <= 0) return result;

  const mergedVirtual = computeVirtualSampleWindows(total, mode, count, length, seed);
  if (mergedVirtual.length === 0) return result;

  let wIdx = 0;
  for (const piece of pieces) {
    while (wIdx < mergedVirtual.length && mergedVirtual[wIdx].end <= piece.vStart) {
      wIdx += 1;
    }
    let k = wIdx;
    while (k < mergedVirtual.length && mergedVirtual[k].start < piece.vEnd) {
      const overlapStart = Math.max(piece.vStart, mergedVirtual[k].start);
      const overlapEnd = Math.min(piece.vEnd, mergedVirtual[k].end);
      if (overlapEnd > overlapStart) {
        result[piece.materialId].push({
          start: piece.realStart + (overlapStart - piece.vStart),
          end: piece.realStart + (overlapEnd - piece.vStart),
        });
      }
      k += 1;
    }
  }

  for (const material of activeMaterials) {
    result[material.id] = normalizeRanges(result[material.id]);
  }
  return result;
}

export function createRandomSamplingSeed(previousSeed?: number): number {
  let next = Math.floor(Math.random() * 0x7fffffff) + 1;
  if (!Number.isFinite(next) || next <= 0 || next > 0x7fffffff) {
    next = 1;
  }
  if (previousSeed != null && next === normalizeSamplingSeed(previousSeed)) {
    next = next >= 0x7fffffff ? 1 : next + 1;
  }
  return next;
}

/** Estimate tokens covered by `ranges` by pro-rating each section's server token estimate. */
export function estimateTokensForRanges(
  sections: readonly DistillMaterialSection[],
  ranges: readonly DistillTextRange[],
): number {
  const norm = normalizeRanges(ranges);
  if (norm.length === 0 || sections.length === 0) return 0;

  let totalTokens = 0;
  let rIdx = 0;
  for (const section of sections) {
    const secLen = section.end - section.start;
    if (secLen <= 0 || section.tokens <= 0) continue;
    while (rIdx < norm.length && norm[rIdx].end <= section.start) {
      rIdx += 1;
    }
    let covered = 0;
    let k = rIdx;
    while (k < norm.length && norm[k].start < section.end) {
      const lo = Math.max(section.start, norm[k].start);
      const hi = Math.min(section.end, norm[k].end);
      if (hi > lo) covered += hi - lo;
      k += 1;
    }
    if (covered > 0) {
      totalTokens += Math.round((section.tokens * covered) / secLen);
    }
  }
  return totalTokens;
}

/** Estimate manual batch count across one or more materials using their task-effective ranges. */
export function estimateMultiMaterialManualBatchCount(
  materials: readonly DistillMaterial[],
  maxTokens: number | null | undefined,
  maxChapters: number | null | undefined,
  taskSamplingActive = isTaskSamplingActive(materials),
): number | null {
  const tokenLimit = typeof maxTokens === "number" && maxTokens > 0 ? maxTokens : null;
  const chapterLimit = typeof maxChapters === "number" && maxChapters > 0 ? maxChapters : null;
  if (tokenLimit === null && chapterLimit === null) return null;

  let totalBatches = 0;
  for (const material of materials) {
    const effective = computeEffectiveMaterialRangesForRun(material, taskSamplingActive);
    if (effective.length === 0) continue;

    let openTokens = 0;
    let openChapters = 0;
    const close = () => {
      if (openChapters === 0) return;
      totalBatches += 1;
      openTokens = 0;
      openChapters = 0;
    };

    for (const section of material.sections) {
      if (!section.selected || section.end <= section.start) continue;
      const secEffective = intersectRanges([{ start: section.start, end: section.end }], effective);
      const coveredChars = sumRangeChars(secEffective);
      if (coveredChars === 0) continue;
      const secTokens = Math.max(
        1,
        Math.round((section.tokens * coveredChars) / (section.end - section.start)),
      );
      const tooManyTokens =
        tokenLimit !== null && openChapters > 0 && openTokens + secTokens > tokenLimit;
      const tooManyChapters = chapterLimit !== null && openChapters >= chapterLimit;
      if (tooManyTokens || tooManyChapters) close();
      if (tokenLimit !== null && secTokens > tokenLimit) {
        totalBatches += Math.ceil(secTokens / tokenLimit);
      } else {
        openTokens += secTokens;
        openChapters += 1;
      }
    }
    close();
  }
  return totalBatches;
}

/** Snap a UTF-16 offset so it never splits a surrogate pair (e.g. emoji). */
export function snapSurrogateOffset(text: string, offset: number, biasForward: boolean): number {
  const clamped = Math.max(0, Math.min(text.length, offset));
  if (clamped > 0 && clamped < text.length) {
    const prev = text.charCodeAt(clamped - 1);
    const curr = text.charCodeAt(clamped);
    if (prev >= 0xd800 && prev <= 0xdbff && curr >= 0xdc00 && curr <= 0xdfff) {
      return biasForward ? clamped + 1 : clamped - 1;
    }
  }
  return clamped;
}

/** True when a material's effective ranges omit any non-supplement body text. */
export function isMaterialEffectivelyExcerpt(
  material: DistillMaterial,
  taskSamplingActive = false,
): boolean {
  if (taskSamplingActive) return true;
  if (material.sections.some((s) => !s.selected && !s.supplement && s.end > s.start)) {
    return true;
  }
  if ((material.excluded?.length ?? 0) > 0) return true;
  return getMaterialSampling(material).mode !== "full";
}

/** Sort materials stably by `orderIndex` (falling back to original index). */
export function sortMaterialsByOrder(materials: readonly DistillMaterial[]): DistillMaterial[] {
  return materials
    .map((item, idx) => ({ item, idx }))
    .sort((a, b) => {
      const orderA = typeof a.item.orderIndex === "number" ? a.item.orderIndex : a.idx;
      const orderB = typeof b.item.orderIndex === "number" ? b.item.orderIndex : b.idx;
      if (orderA !== orderB) return orderA - orderB;
      return a.idx - b.idx;
    })
    .map((entry) => entry.item);
}
