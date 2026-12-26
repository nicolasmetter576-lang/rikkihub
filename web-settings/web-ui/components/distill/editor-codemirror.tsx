import * as React from "react";
import { defaultKeymap } from "@codemirror/commands";
import {
  Annotation,
  EditorSelection,
  EditorState,
  Prec,
  StateEffect,
  StateField,
  Transaction,
  type Extension,
  type Range,
  type TransactionSpec,
} from "@codemirror/state";
import {
  Decoration,
  EditorView,
  WidgetType,
  keymap,
  type DecorationSet,
  type ViewUpdate,
} from "@codemirror/view";
import { useTranslation } from "react-i18next";

import { ReadingSurface } from "~/components/reading-surface";
import { cn } from "~/lib/utils";
import { useSettingsStore } from "~/stores";
import { resolveBlockDisplayTitle } from "@overlay/lib/distill-library";
import type { DistillBlock } from "@overlay/lib/distill-types";
import {
  editorTypographyStyle,
  normalizeEditorTypography,
  type EditorTypography,
} from "@overlay/lib/editor-typography";
import {
  applyIntraBlockChangeSet,
  applyWholeDocumentChange,
  buildWholeDocument,
  findSpanForOffset,
  rangeTouchesStructuralBoundary,
  toBlockSelection,
  toBufferSelection,
  type DistillBlockSelection,
  type DistillDeleteDirection,
  type DistillWholeDocument,
} from "./editor-buffer";

interface BlockDecorationLabels {
  disabledBadge: string;
  getTitle: (block: DistillBlock) => string;
  getEmptyPlaceholder: (title: string) => string;
}

interface WholeDocFieldState {
  doc: DistillWholeDocument;
  decorations: DecorationSet;
  labels: BlockDecorationLabels;
}

const externalSyncAnnotation = Annotation.define<DistillWholeDocument>();
const rewrittenDocAnnotation = Annotation.define<DistillWholeDocument>();
const structuralBlockedAnnotation = Annotation.define<boolean>();
const updateLabelsEffect = StateEffect.define<BlockDecorationLabels>();

function useDocumentDark(): boolean {
  const [dark, setDark] = React.useState(() =>
    typeof document === "undefined"
      ? false
      : document.documentElement.classList.contains("dark"),
  );

  React.useEffect(() => {
    if (typeof document === "undefined") return;
    const root = document.documentElement;
    const sync = () => setDark(root.classList.contains("dark"));
    sync();
    const observer = new MutationObserver(sync);
    observer.observe(root, { attributes: true, attributeFilter: ["class"] });
    return () => observer.disconnect();
  }, []);

  return dark;
}

class BlockHeaderWidget extends WidgetType {
  constructor(
    readonly blockId: string,
    readonly title: string,
    readonly enabled: boolean,
    readonly disabledBadge: string,
    readonly isFirst: boolean,
    readonly startOffset: number,
  ) {
    super();
  }

  override eq(other: BlockHeaderWidget): boolean {
    return (
      this.blockId === other.blockId &&
      this.title === other.title &&
      this.enabled === other.enabled &&
      this.disabledBadge === other.disabledBadge &&
      this.isFirst === other.isFirst &&
      this.startOffset === other.startOffset
    );
  }

  override toDOM(view: EditorView): HTMLElement {
    const wrapper = document.createElement("div");
    wrapper.className = this.isFirst
      ? "cm-distill-block-header cm-distill-block-header-first"
      : "cm-distill-block-header";
    wrapper.dataset.distillBlockHeader = this.blockId;
    if (!this.enabled) {
      wrapper.dataset.distillBlockDisabled = "true";
    }
    wrapper.setAttribute("role", "heading");
    wrapper.setAttribute("aria-level", "3");

    const titleEl = document.createElement("span");
    titleEl.className = "cm-distill-block-title";
    titleEl.textContent = this.title;
    wrapper.appendChild(titleEl);

    if (!this.enabled) {
      const badgeEl = document.createElement("span");
      badgeEl.className = "cm-distill-block-disabled-badge";
      badgeEl.textContent = this.disabledBadge;
      wrapper.appendChild(badgeEl);
    }

    // Clicking or tapping a block header (including any empty block) places the cursor right in that block.
    const focusBlockStart = () => {
      const targetPos = Math.max(0, Math.min(this.startOffset, view.state.doc.length));
      view.focus();
      view.dispatch({
        selection: EditorSelection.cursor(targetPos),
        scrollIntoView: true,
      });
    };
    wrapper.addEventListener("mousedown", (event) => {
      if (event.button !== 0) return;
      event.preventDefault();
      focusBlockStart();
    });
    wrapper.addEventListener("click", () => {
      if (!view.hasFocus || view.state.selection.main.head !== this.startOffset) {
        focusBlockStart();
      }
    });

    return wrapper;
  }

  override ignoreEvent(): boolean {
    return true;
  }
}

function buildDecorations(
  cmDoc: EditorState["doc"],
  wholeDoc: DistillWholeDocument,
  labels: BlockDecorationLabels,
): DecorationSet {
  const ranges: Array<Range<Decoration>> = [];

  for (let i = 0; i < wholeDoc.spans.length; i += 1) {
    const span = wholeDoc.spans[i];
    const block = wholeDoc.blocks[i];
    const title = labels.getTitle(block);
    const clampedStart = Math.max(0, Math.min(span.startOffset, cmDoc.length));
    const clampedEnd = Math.max(clampedStart, Math.min(span.endOffset, cmDoc.length));

    ranges.push(
      Decoration.widget({
        widget: new BlockHeaderWidget(
          block.id,
          title,
          block.enabled,
          labels.disabledBadge,
          i === 0,
          clampedStart,
        ),
        block: true,
        side: -1,
      }).range(clampedStart),
    );

    if (clampedStart === clampedEnd) {
      ranges.push(
        Decoration.line({
          attributes: {
            "data-distill-empty": block.id,
            "data-placeholder": labels.getEmptyPlaceholder(title),
          },
        }).range(clampedStart),
      );
    }

    if (!block.enabled) {
      const startLine = cmDoc.lineAt(clampedStart).number;
      const endLine = cmDoc.lineAt(clampedEnd).number;
      for (let lineNo = startLine; lineNo <= endLine; lineNo += 1) {
        const line = cmDoc.line(lineNo);
        ranges.push(
          Decoration.line({
            attributes: { class: "cm-distill-disabled-line" },
          }).range(line.from),
        );
      }
    }
  }

  return Decoration.set(ranges, true);
}

function createWholeDocField(
  initialDoc: DistillWholeDocument,
  initialLabels: BlockDecorationLabels,
): StateField<WholeDocFieldState> {
  return StateField.define<WholeDocFieldState>({
    create(state) {
      return {
        doc: initialDoc,
        labels: initialLabels,
        decorations: buildDecorations(state.doc, initialDoc, initialLabels),
      };
    },
    update(value, tr) {
      let nextLabels = value.labels;
      let labelsChanged = false;
      for (const effect of tr.effects) {
        if (effect.is(updateLabelsEffect)) {
          nextLabels = effect.value;
          labelsChanged = true;
        }
      }

      const externalDoc = tr.annotation(externalSyncAnnotation);
      if (externalDoc) {
        return {
          doc: externalDoc,
          labels: nextLabels,
          decorations: buildDecorations(tr.newDoc, externalDoc, nextLabels),
        };
      }

      const rewrittenDoc = tr.annotation(rewrittenDocAnnotation);
      if (rewrittenDoc) {
        return {
          doc: rewrittenDoc,
          labels: nextLabels,
          decorations: buildDecorations(tr.newDoc, rewrittenDoc, nextLabels),
        };
      }

      if (tr.docChanged) {
        const { document: nextDoc } = applyIntraBlockChangeSet(value.doc, tr.changes);
        return {
          doc: nextDoc,
          labels: nextLabels,
          decorations: buildDecorations(tr.newDoc, nextDoc, nextLabels),
        };
      }

      if (labelsChanged) {
        return {
          doc: value.doc,
          labels: nextLabels,
          decorations: buildDecorations(tr.newDoc, value.doc, nextLabels),
        };
      }

      return value;
    },
    provide: (field) => EditorView.decorations.from(field, (value) => value.decorations),
  });
}

function createDistillEditorTheme(dark: boolean, typography: EditorTypography): Extension {
  const style = editorTypographyStyle(typography);
  return EditorView.theme(
    {
      "&": {
        backgroundColor: "transparent",
        color: "var(--foreground)",
        fontSize: style.fontSize,
        minHeight: "320px",
      },
      ".cm-scroller": {
        fontFamily: style.fontFamily,
        lineHeight: style.lineHeight,
        overflow: "auto",
      },
      ".cm-content": {
        fontFamily: style.fontFamily,
        letterSpacing: style.letterSpacing,
        color: "var(--foreground)",
        padding: "8px 0 28px 0",
        caretColor: "var(--foreground)",
      },
      ".cm-line": {
        padding: "0 14px",
        minHeight: "1.7em",
      },
      "&.cm-focused": {
        outline: "none",
      },
      ".cm-cursor, .cm-dropCursor": {
        borderLeftColor: "var(--foreground)",
      },
      ".cm-selectionBackground, &.cm-focused .cm-selectionBackground": {
        backgroundColor: "color-mix(in oklab, var(--primary) 26%, transparent)",
      },
      ".cm-distill-block-header": {
        display: "flex",
        alignItems: "center",
        gap: "8px",
        // CodeMirror measures each block widget without its margins for pointer hit testing.
        padding: "20px 14px 3px 14px",
        borderTop: "1px solid color-mix(in oklab, var(--border) 75%, transparent)",
        userSelect: "none",
        cursor: "text",
      },
      ".cm-distill-block-header-first": {
        paddingTop: "4px",
        borderTop: "none",
      },
      ".cm-distill-block-title": {
        fontSize: "12px",
        fontWeight: "600",
        letterSpacing: "0.02em",
        color: "var(--primary)",
      },
      ".cm-distill-block-header[data-distill-block-disabled='true'] .cm-distill-block-title": {
        color: "var(--muted-foreground)",
        textDecoration: "line-through",
      },
      ".cm-distill-block-disabled-badge": {
        fontSize: "11px",
        lineHeight: "1.2",
        padding: "1px 6px",
        borderRadius: "4px",
        border: "1px solid var(--border)",
        color: "var(--muted-foreground)",
        backgroundColor: "color-mix(in oklab, var(--muted) 75%, transparent)",
      },
      ".cm-distill-disabled-line": {
        opacity: "0.58",
        borderLeft: "2px solid color-mix(in oklab, var(--muted-foreground) 40%, transparent)",
      },
      ".cm-line[data-distill-empty]::before": {
        content: "attr(data-placeholder)",
        color: "var(--muted-foreground)",
        opacity: "0.62",
        pointerEvents: "none",
        userSelect: "none",
      },
    },
    { dark },
  );
}

export interface DistillWholeEditorProps {
  blocks: readonly DistillBlock[];
  selection: DistillBlockSelection | null;
  selectionSyncVersion: number;
  readOnly?: boolean;
  className?: string;
  onDocEdit: (
    nextBlocks: DistillBlock[],
    selectionBefore: DistillBlockSelection | null,
    selectionAfter: DistillBlockSelection | null,
    groupKey: string | null,
  ) => void;
  onSelectionChange: (selection: DistillBlockSelection | null) => void;
  onComposingChange: (composing: boolean) => void;
  onUndo: () => void;
  onRedo: () => void;
}

export function DistillWholeEditor({
  blocks,
  selection,
  selectionSyncVersion,
  readOnly = false,
  className,
  onDocEdit,
  onSelectionChange,
  onComposingChange,
  onUndo,
  onRedo,
}: DistillWholeEditorProps) {
  const { t } = useTranslation("distill");
  const dark = useDocumentDark();
  const rawTypography = useSettingsStore(
    (state) => state.settings?.displaySetting?.workspaceEditorTypography,
  );
  const typography = React.useMemo(
    () => normalizeEditorTypography(rawTypography),
    [rawTypography],
  );

  const hostRef = React.useRef<HTMLDivElement>(null);
  const viewRef = React.useRef<EditorView | null>(null);
  const fieldRef = React.useRef<StateField<WholeDocFieldState> | null>(null);
  const lastEmittedBlocksRef = React.useRef<readonly DistillBlock[] | null>(null);
  const pendingExternalBlocksRef = React.useRef<readonly DistillBlock[] | null>(null);
  const latestSelectionRef = React.useRef<DistillBlockSelection | null>(selection);
  latestSelectionRef.current = selection;

  const callbacksRef = React.useRef({
    onDocEdit,
    onSelectionChange,
    onComposingChange,
    onUndo,
    onRedo,
  });
  callbacksRef.current = {
    onDocEdit,
    onSelectionChange,
    onComposingChange,
    onUndo,
    onRedo,
  };

  const labels = React.useMemo<BlockDecorationLabels>(
    () => ({
      disabledBadge: t("blocks.disabledBadge"),
      getTitle: (block) => resolveBlockDisplayTitle(block, t),
      getEmptyPlaceholder: (title) => t("editor.emptyBlockPlaceholder", { title }),
    }),
    [t],
  );
  const labelsRef = React.useRef(labels);
  labelsRef.current = labels;

  const syncExternalBlocks = React.useCallback(
    (view: EditorView, nextBlocks: readonly DistillBlock[], restoreSel: DistillBlockSelection | null) => {
      const nextDoc = buildWholeDocument(nextBlocks);
      const currentText = view.state.doc.toString();
      const targetSel = toBufferSelection(nextDoc, restoreSel);
      const fallbackPos = Math.min(view.state.selection.main.head, nextDoc.text.length);
      const cmSelection = targetSel
        ? EditorSelection.single(targetSel.anchor, targetSel.focus)
        : EditorSelection.cursor(fallbackPos);

      view.dispatch({
        changes:
          currentText !== nextDoc.text
            ? { from: 0, to: currentText.length, insert: nextDoc.text }
            : undefined,
        selection: cmSelection,
        annotations: externalSyncAnnotation.of(nextDoc),
      });
    },
    [],
  );

  // Mount CodeMirror once per visual theme / readOnly change, preserving live selection & content.
  React.useEffect(() => {
    const host = hostRef.current;
    if (!host) return;

    const initialDoc = buildWholeDocument(blocks);
    const wholeDocField = createWholeDocField(initialDoc, labelsRef.current);
    fieldRef.current = wholeDocField;

    const initialSel = toBufferSelection(initialDoc, latestSelectionRef.current);

    const boundaryTransactionFilter = EditorState.transactionFilter.of((tr) => {
      if (!tr.docChanged || tr.annotation(externalSyncAnnotation)) {
        return tr;
      }

      const prevDoc = tr.startState.field(wholeDocField).doc;
      const atomicChanges: Array<{ fromA: number; toA: number; insert: string }> = [];
      let touchesBoundary = false;

      tr.changes.iterChanges((fromA, toA, _fromB, _toB, inserted) => {
        const insertStr = inserted.toString();
        atomicChanges.push({ fromA, toA, insert: insertStr });
        if (rangeTouchesStructuralBoundary(prevDoc, fromA, toA)) {
          touchesBoundary = true;
        }
      });

      // Strictly intra-block edits (including IME composition, Enter, multi-line paste) pass natively.
      if (!touchesBoundary) {
        return tr;
      }

      const userEvent = tr.annotation(Transaction.userEvent);

      if (atomicChanges.length === 1) {
        const edit = atomicChanges[0];
        let deleteDirection: DistillDeleteDirection = "replace";
        if (
          edit.insert.length === 0 &&
          edit.toA === edit.fromA + 1 &&
          prevDoc.boundaryByOffset.has(edit.fromA)
        ) {
          const prevSel = tr.startState.selection.main;
          if (
            tr.isUserEvent("delete.backward") ||
            (prevSel.empty && prevSel.head === edit.toA)
          ) {
            deleteDirection = "backward";
          } else if (
            tr.isUserEvent("delete.forward") ||
            (prevSel.empty && prevSel.head === edit.fromA)
          ) {
            deleteDirection = "forward";
          } else {
            deleteDirection = "backward";
          }
        }

        const result = applyWholeDocumentChange(
          prevDoc,
          edit.fromA,
          edit.toA,
          edit.insert,
          deleteDirection,
        );

        if (result.structuralBoundaryBlocked) {
          const spec: TransactionSpec = {
            selection: EditorSelection.cursor(result.selection.focus),
            scrollIntoView: true,
            annotations: structuralBlockedAnnotation.of(true),
          };
          return spec;
        }

        const startSpan = findSpanForOffset(prevDoc, edit.fromA);
        const endSpan = findSpanForOffset(prevDoc, edit.toA);
        if (startSpan && endSpan) {
          const prevFrom = startSpan.startOffset;
          const prevTo = endSpan.endOffset;
          const nextStartSpan = result.document.spans[startSpan.blockIndex];
          const nextEndSpan = result.document.spans[endSpan.blockIndex];
          const nextSlice = result.document.text.slice(
            nextStartSpan.startOffset,
            nextEndSpan.endOffset,
          );
          const annotations: Annotation<unknown>[] = [
            rewrittenDocAnnotation.of(result.document),
          ];
          if (userEvent) {
            annotations.push(Transaction.userEvent.of(userEvent));
          }
          const spec: TransactionSpec = {
            changes: { from: prevFrom, to: prevTo, insert: nextSlice },
            selection: EditorSelection.cursor(result.selection.focus),
            scrollIntoView: true,
            annotations,
          };
          return spec;
        }
      }

      // Multiple atomic edits where >= 1 crosses a structural boundary: apply right-to-left.
      let workingDoc = prevDoc;
      let lastCursor = 0;
      for (let i = atomicChanges.length - 1; i >= 0; i -= 1) {
        const edit = atomicChanges[i];
        const res = applyWholeDocumentChange(
          workingDoc,
          edit.fromA,
          edit.toA,
          edit.insert,
          "replace",
        );
        workingDoc = res.document;
        lastCursor = res.selection.focus;
      }

      const annotations: Annotation<unknown>[] = [rewrittenDocAnnotation.of(workingDoc)];
      if (userEvent) {
        annotations.push(Transaction.userEvent.of(userEvent));
      }
      const spec: TransactionSpec = {
        changes: { from: 0, to: tr.startState.doc.length, insert: workingDoc.text },
        selection: EditorSelection.cursor(
          Math.max(0, Math.min(lastCursor, workingDoc.text.length)),
        ),
        scrollIntoView: true,
        annotations,
      };
      return spec;
    });

    const distillKeymap = Prec.highest(
      keymap.of([
        {
          key: "Mod-z",
          run: () => {
            callbacksRef.current.onUndo();
            return true;
          },
        },
        {
          key: "Mod-Shift-z",
          run: () => {
            callbacksRef.current.onRedo();
            return true;
          },
        },
        {
          key: "Mod-y",
          run: () => {
            callbacksRef.current.onRedo();
            return true;
          },
        },
        {
          key: "Backspace",
          run: (view) => {
            const sel = view.state.selection.main;
            if (!sel.empty || sel.head === 0) return false;
            const doc = view.state.field(wholeDocField).doc;
            const boundary = doc.boundaryByOffset.get(sel.head - 1);
            if (!boundary) return false;
            view.dispatch({
              selection: EditorSelection.cursor(boundary.offset),
              scrollIntoView: true,
              annotations: structuralBlockedAnnotation.of(true),
            });
            return true;
          },
        },
        {
          key: "Delete",
          run: (view) => {
            const sel = view.state.selection.main;
            if (!sel.empty) return false;
            const doc = view.state.field(wholeDocField).doc;
            const boundary = doc.boundaryByOffset.get(sel.head);
            if (!boundary) return false;
            view.dispatch({
              selection: EditorSelection.cursor(boundary.offset + 1),
              scrollIntoView: true,
              annotations: structuralBlockedAnnotation.of(true),
            });
            return true;
          },
        },
      ]),
    );

    const updateListener = EditorView.updateListener.of((update: ViewUpdate) => {
      const isExternal = update.transactions.some((tr) =>
        Boolean(tr.annotation(externalSyncAnnotation)),
      );
      if (isExternal) return;

      const curDoc = update.state.field(wholeDocField).doc;
      const curMain = update.state.selection.main;
      const curBlockSel = toBlockSelection(curDoc, {
        anchor: curMain.anchor,
        focus: curMain.head,
      });

      if (update.docChanged) {
        const prevDoc = update.startState.field(wholeDocField).doc;
        const prevMain = update.startState.selection.main;
        const prevBlockSel = toBlockSelection(prevDoc, {
          anchor: prevMain.anchor,
          focus: prevMain.head,
        });

        let changedBlockId: string | null = null;
        let changedCount = 0;
        if (prevDoc.blocks.length === curDoc.blocks.length) {
          for (let i = 0; i < curDoc.blocks.length; i += 1) {
            if (curDoc.blocks[i].content !== prevDoc.blocks[i].content) {
              changedBlockId = curDoc.blocks[i].id;
              changedCount += 1;
            }
          }
        } else {
          changedCount = 2;
        }

        let groupKey: string | null = null;
        if (changedCount === 1 && changedBlockId) {
          const isTyping = update.transactions.every((tr) => tr.isUserEvent("input.type"));
          const isBackDel = update.transactions.every((tr) => tr.isUserEvent("delete.backward"));
          const isFwdDel = update.transactions.every((tr) => tr.isUserEvent("delete.forward"));
          if (isTyping) groupKey = `type:${changedBlockId}`;
          else if (isBackDel) groupKey = `del-b:${changedBlockId}`;
          else if (isFwdDel) groupKey = `del-f:${changedBlockId}`;
        }

        const nextBlocks = curDoc.blocks.slice();
        lastEmittedBlocksRef.current = nextBlocks;
        callbacksRef.current.onDocEdit(nextBlocks, prevBlockSel, curBlockSel, groupKey);
      } else if (update.selectionSet) {
        callbacksRef.current.onSelectionChange(curBlockSel);
      }
    });

    // A zero-length line next to a block widget can resolve to the following line by coordinates.
    const focusEmptyBlock = (event: MouseEvent, view: EditorView) => {
      if (event.button !== 0 || event.shiftKey || view.composing) return false;
      const line = event.target instanceof Element ? event.target.closest("[data-distill-empty]") : null;
      const id = line?.getAttribute("data-distill-empty");
      if (!id) return false;
      const span = view.state.field(wholeDocField).doc.spanByBlockId.get(id);
      if (!span || span.startOffset !== span.endOffset) return false;
      view.focus();
      view.dispatch({ selection: EditorSelection.cursor(span.startOffset) });
      return true;
    };
    const emptyLineHandlers = EditorView.domEventHandlers({
      mousedown: focusEmptyBlock,
      click: focusEmptyBlock,
    });

    const compositionHandlers = EditorView.domEventHandlers({
      compositionstart: () => {
        callbacksRef.current.onComposingChange(true);
        return false;
      },
      compositionend: (_event, view) => {
        callbacksRef.current.onComposingChange(false);
        const queued = pendingExternalBlocksRef.current;
        if (queued) {
          pendingExternalBlocksRef.current = null;
          queueMicrotask(() => {
            if (viewRef.current === view && !view.composing) {
              syncExternalBlocks(view, queued, latestSelectionRef.current);
            }
          });
        }
        return false;
      },
    });

    const state = EditorState.create({
      doc: initialDoc.text,
      selection: initialSel
        ? EditorSelection.single(initialSel.anchor, initialSel.focus)
        : EditorSelection.cursor(0),
      extensions: [
        wholeDocField,
        boundaryTransactionFilter,
        distillKeymap,
        keymap.of(defaultKeymap),
        EditorView.lineWrapping,
        EditorState.readOnly.of(readOnly),
        EditorView.editable.of(!readOnly),
        EditorView.contentAttributes.of({
          "aria-label": t("editor.title"),
          spellcheck: "false",
        }),
        createDistillEditorTheme(dark, typography),
        updateListener,
        emptyLineHandlers,
        compositionHandlers,
      ],
    });

    const view = new EditorView({ state, parent: host });
    viewRef.current = view;

    // Re-measure on font load, orientation change, and mobile virtual keyboard viewport changes.
    const handleViewportAdjust = () => {
      if (viewRef.current !== view) return;
      view.requestMeasure();
      if (view.hasFocus) {
        view.dispatch({
          effects: EditorView.scrollIntoView(view.state.selection.main.head, {
            y: "nearest",
          }),
        });
      }
    };

    const visualViewport = typeof window !== "undefined" ? window.visualViewport : null;
    visualViewport?.addEventListener("resize", handleViewportAdjust);
    if (typeof window !== "undefined") {
      window.addEventListener("orientationchange", handleViewportAdjust);
    }
    const fonts = typeof document !== "undefined" ? document.fonts : undefined;
    fonts?.addEventListener?.("loadingdone", handleViewportAdjust);

    return () => {
      visualViewport?.removeEventListener("resize", handleViewportAdjust);
      if (typeof window !== "undefined") {
        window.removeEventListener("orientationchange", handleViewportAdjust);
      }
      fonts?.removeEventListener?.("loadingdone", handleViewportAdjust);
      view.destroy();
      if (viewRef.current === view) {
        viewRef.current = null;
      }
    };
    // Mount only when visual theme / typography / readOnly changes; content sync runs in the effect below.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [dark, readOnly, typography]);

  // Keep decoration labels synchronized when locale changes.
  React.useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    view.dispatch({ effects: updateLabelsEffect.of(labels) });
  }, [labels]);

  // Synchronize external block updates (undo/redo, block-view edits, server refresh) without clobbering IME.
  React.useEffect(() => {
    const view = viewRef.current;
    const field = fieldRef.current;
    if (!view || !field) return;
    if (blocks === lastEmittedBlocksRef.current) return;
    if (view.composing) {
      pendingExternalBlocksRef.current = blocks;
      return;
    }
    pendingExternalBlocksRef.current = null;
    syncExternalBlocks(view, blocks, latestSelectionRef.current);
  }, [blocks, syncExternalBlocks]);

  // Explicitly restore directed selection when switching back from Block View or after Undo/Redo.
  React.useEffect(() => {
    if (selectionSyncVersion === 0) return;
    const view = viewRef.current;
    const field = fieldRef.current;
    if (!view || !field || view.composing) return;
    const doc = view.state.field(field).doc;
    const bufSel = toBufferSelection(doc, latestSelectionRef.current);
    if (!bufSel) return;
    const cur = view.state.selection.main;
    if (cur.anchor === bufSel.anchor && cur.head === bufSel.focus) return;
    view.dispatch({
      selection: EditorSelection.single(bufSel.anchor, bufSel.focus),
      scrollIntoView: true,
    });
  }, [selectionSyncVersion]);

  return (
    <ReadingSurface
      scene="edit"
      className={cn(
        "overflow-hidden rounded-lg border bg-background/95 shadow-xs",
        className,
      )}
    >
      <div
        ref={hostRef}
        data-testid="distill-whole-editor"
        className="min-h-[320px] w-full"
      />
    </ReadingSurface>
  );
}
