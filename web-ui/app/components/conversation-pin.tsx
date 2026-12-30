import * as React from "react";
import { useStickToBottomContext } from "use-stick-to-bottom";

import { getConversationMessageAnchorId } from "~/components/conversation-quick-jump";
import {
  ConversationScrollButton,
  registerConversationScrollRelease,
} from "~/components/extended/conversation";
import { isReadingScrollKeyIntent } from "~/lib/reading-position";
import { isNoticeOnly } from "~/types/helpers";
import type {
  ChatScrollMode,
  ConversationTurnResultEventDto,
  MessageDto,
  MessageNodeDto,
} from "~/types";

/** 置顶用户消息超出该高度时，将上半部分滚出视口，底部保留露出高度 */
export const PIN_PEEK_HEIGHT = 160;
/** 置顶消息距视口顶部的留隙（px） */
export const PIN_TOP_GAP = 16;
/** ConversationContent 底部内边距（py-6 = 24px），避免补白把滚动区多撑出一截 */
export const PIN_CONTENT_BOTTOM_PAD = 24;
/** 距真实底部阈值（px），与 use-stick-to-bottom / ReadingPosition 对齐 */
export const PIN_NEAR_BOTTOM_PX = 70;

export interface TimelineNodeEntry {
  node: MessageNodeDto;
  message: MessageDto;
}

export interface ConversationTurnItem<T extends TimelineNodeEntry = TimelineNodeEntry> {
  entry: T;
  index: number;
}

export interface ConversationTurn<T extends TimelineNodeEntry = TimelineNodeEntry> {
  userNodeId: string;
  userMessageId: string;
  items: ConversationTurnItem<T>[];
}

export interface GroupedConversationTimeline<T extends TimelineNodeEntry = TimelineNodeEntry> {
  leading: ConversationTurnItem<T>[];
  turns: ConversationTurn<T>[];
}

export interface PendingHomeFirstSend {
  conversationId: string;
  operationId: string;
  messageId?: string;
  queueRunId?: string;
  confirmedByHttp?: boolean;
}

// 纯内存首页首发交接，绝不进 Zustand / draftStores / desktop-draft-sync / storage
const pendingHomeFirstSends = new Map<string, PendingHomeFirstSend>();

export function rememberPendingHomeFirstSend(entry: PendingHomeFirstSend) {
  pendingHomeFirstSends.set(entry.conversationId, entry);
}

export function takePendingHomeFirstSend(conversationId: string): PendingHomeFirstSend | null {
  const entry = pendingHomeFirstSends.get(conversationId) ?? null;
  if (entry) pendingHomeFirstSends.delete(conversationId);
  return entry;
}

export function clearPendingHomeFirstSend(conversationId: string) {
  pendingHomeFirstSends.delete(conversationId);
}

export type PinScrollRequest =
  | {
      seq: number;
      visitToken?: number;
      pending?: boolean;
      type: "send";
      conversationId: string;
      operationId: string;
      branchKey?: string;
      messageId?: string;
      queueRunId?: string;
      confirmedByHttp?: boolean;
    }
  | {
      seq: number;
      visitToken?: number;
      pending?: boolean;
      type: "regenerate";
      conversationId: string;
      operationId: string;
      branchKey?: string;
      userNodeId: string;
      userMessageId: string;
      isTailTurnAtInitiation: boolean;
      allowUserReplacement?: boolean;
      expectedReplyId?: string;
    };

export interface ActivePinPadState {
  nodeId: string;
  messageId: string;
  extraHeight: number;
  followingHeightPx?: number;
  pinned: boolean;
  branchKey: string;
  restoring?: boolean;
}

export function hasDisplayableAssistantContent(message: MessageDto): boolean {
  if (message.role !== "ASSISTANT" || message.isContextCheckpoint || message.isSynthetic) {
    return false;
  }
  if (!Array.isArray(message.parts) || message.parts.length === 0) return false;
  return message.parts.some((part) => {
    if (part.type === "notice") return false;
    if (part.type === "text") return typeof part.text === "string" && part.text.length > 0;
    if (part.type === "reasoning") return typeof part.reasoning === "string" && part.reasoning.length > 0;
    return true;
  });
}

export function hasDisplayableUserContent(message: MessageDto): boolean {
  if (!Array.isArray(message.parts) || message.parts.length === 0) return false;
  return message.parts.some((part) => {
    if (part.type === "notice") return false;
    if (part.type === "text") {
      return typeof part.text === "string" && part.text.trim().length > 0;
    }
    return true;
  });
}

/** 仅真实用户消息可作为置顶锚点与轮次起点，严格排除检查点、合成消息及纯通知 */
export function isPinnableMessage(message: MessageDto): boolean {
  return (
    message.role === "USER" &&
    !message.isContextCheckpoint &&
    !message.isSynthetic &&
    !isNoticeOnly(message) &&
    hasDisplayableUserContent(message)
  );
}

/**
 * 按真实用户消息分轮：首轮之前的内容留在 leading；
 * 中途压缩插入的 isContextCheckpoint 与续篇助手消息留在原用户轮次内。
 */
export function groupConversationTurns<T extends TimelineNodeEntry>(
  entries: readonly T[],
): GroupedConversationTimeline<T> {
  const leading: ConversationTurnItem<T>[] = [];
  const turns: ConversationTurn<T>[] = [];

  for (let index = 0; index < entries.length; index++) {
    const entry = entries[index];
    if (isPinnableMessage(entry.message)) {
      turns.push({
        userNodeId: entry.node.id,
        userMessageId: entry.message.id,
        items: [{ entry, index }],
      });
    } else if (turns.length === 0) {
      leading.push({ entry, index });
    } else {
      turns[turns.length - 1].items.push({ entry, index });
    }
  }

  return { leading, turns };
}

/** 从重答点击的消息向前找所在轮次的真实用户节点 */
export function findTurnUserForRegenerate(
  entries: readonly TimelineNodeEntry[],
  clickedMessageId: string,
): {
  userNodeId: string;
  userMessageId: string;
  isTailTurnAtInitiation: boolean;
} | null {
  const clickedIndex = entries.findIndex(({ message }) => message.id === clickedMessageId);
  if (clickedIndex < 0) return null;

  let userIndex = -1;
  for (let i = clickedIndex; i >= 0; i--) {
    const msg = entries[i].message;
    if (isPinnableMessage(msg)) {
      userIndex = i;
      break;
    }
    if (
      msg.isContextCheckpoint &&
      (msg.checkpointMeta?.kind === "clear" || !msg.checkpointMeta?.inTurnContinuation)
    ) {
      return null;
    }
  }
  if (userIndex < 0) return null;

  const hasFollowingUser = entries.slice(userIndex + 1).some(({ message }) => isPinnableMessage(message));

  return {
    userNodeId: entries[userIndex].node.id,
    userMessageId: entries[userIndex].message.id,
    isTailTurnAtInitiation: !hasFollowingUser,
  };
}

export function computePinExtraHeight(elementHeight: number): number {
  return Math.max(0, elementHeight - PIN_PEEK_HEIGHT);
}

export function computePinTurnMinHeightCss(extraHeight: number, followingHeightPx = 0): string {
  const net = Math.round(extraHeight) - (PIN_TOP_GAP + PIN_CONTENT_BOTTOM_PAD) - Math.max(0, Math.round(followingHeightPx));
  if (net === 0) return "100cqh";
  return net > 0 ? `calc(100cqh + ${net}px)` : `max(0px, calc(100cqh - ${-net}px))`;
}

function measureFollowingTurnsHeight(
  turnElement: HTMLElement,
  contentElement: HTMLElement,
): number {
  const nextSibling = turnElement.nextElementSibling as HTMLElement | null;
  if (!nextSibling) return 0;
  const turnBottom = turnElement.getBoundingClientRect().bottom;
  const contentBottom = contentElement.getBoundingClientRect().bottom;
  return Math.max(0, Math.round(contentBottom - turnBottom - PIN_CONTENT_BOTTOM_PAD));
}

export function computePinTargetScrollTop(
  scrollElement: HTMLElement,
  messageElement: HTMLElement,
): number {
  const top =
    messageElement.getBoundingClientRect().top -
    scrollElement.getBoundingClientRect().top +
    scrollElement.scrollTop;
  return Math.max(0, top + computePinExtraHeight(messageElement.offsetHeight) - PIN_TOP_GAP);
}

function measureRealBottomDistance(
  scrollElement: HTMLElement,
  contentElement: HTMLElement,
  paddedTurnNodeId: string | null,
): number {
  if (!paddedTurnNodeId) {
    return scrollElement.scrollHeight - scrollElement.clientHeight - scrollElement.scrollTop;
  }
  const viewportBottom = scrollElement.getBoundingClientRect().bottom;
  const turnElement = scrollElement.querySelector<HTMLElement>(
    `[data-chat-turn="${CSS.escape(paddedTurnNodeId)}"]`,
  );
  if (!turnElement) {
    return scrollElement.scrollHeight - scrollElement.clientHeight - scrollElement.scrollTop;
  }
  // 末轮由 min-height 撑出的空白不计入真实底部距离
  const lastTurnChild = turnElement.lastElementChild as HTMLElement | null;
  const realTurnBottom = lastTurnChild
    ? lastTurnChild.getBoundingClientRect().bottom
    : turnElement.getBoundingClientRect().top;
  const nextSibling = turnElement.nextElementSibling as HTMLElement | null;
  const realBottom = nextSibling
    ? Math.max(realTurnBottom, contentElement.getBoundingClientRect().bottom)
    : realTurnBottom + PIN_CONTENT_BOTTOM_PAD;
  return realBottom - viewportBottom;
}

export function ConversationPinScroll({
  scrollMode,
  conversationId,
  branchKey,
  selectedNodeMessages,
  request,
  turnResults,
  onRequestConsumed,
  onRequestInvalidated,
  activePad,
  onActivePadChange,
  hasSavedReadingPosition,
  onCancelReadingRestore,
}: {
  scrollMode: ChatScrollMode;
  conversationId: string;
  branchKey: string;
  replyEpoch?: number;
  selectedNodeMessages: readonly TimelineNodeEntry[];
  request: PinScrollRequest | null;
  turnResults?: Record<string, ConversationTurnResultEventDto>;
  onRequestConsumed: (seq: number) => void;
  onRequestInvalidated?: (seq: number) => void;
  activePad: ActivePinPadState | null;
  onActivePadChange: React.Dispatch<React.SetStateAction<ActivePinPadState | null>>;
  hasSavedReadingPosition: boolean;
  onCancelReadingRestore: () => void;
}) {
  const context = useStickToBottomContext();
  const { scrollRef, contentRef, scrollToBottom, stopScroll } = context;

  const pinnedRef = React.useRef<ActivePinPadState | null>(null);
  const activePadRef = React.useRef<ActivePinPadState | null>(activePad);
  activePadRef.current = activePad;
  const requestRef = React.useRef<PinScrollRequest | null>(request);
  requestRef.current = request;
  const [hasMoreBelow, setHasMoreBelow] = React.useState(false);
  const scrollModeRef = React.useRef(scrollMode);
  scrollModeRef.current = scrollMode;
  const prevScrollModeRef = React.useRef(scrollMode);
  const manualStopFrameRef = React.useRef<number | null>(null);
  const pinTriggerSeqRef = React.useRef(0);
  const [pinTrigger, setPinTrigger] = React.useState<{ seq: number; pad: ActivePinPadState } | null>(null);
  const [oneShotBottomSeq, setOneShotBottomSeq] = React.useState(0);

  const invalidateRequest = React.useCallback(
    (seq: number) => {
      (onRequestInvalidated ?? onRequestConsumed)(seq);
    },
    [onRequestConsumed, onRequestInvalidated],
  );

  const clearManualStopFrame = React.useCallback(() => {
    if (manualStopFrameRef.current !== null) {
      window.cancelAnimationFrame(manualStopFrameRef.current);
      manualStopFrameRef.current = null;
    }
  }, []);

  // 布局确认后立即 stopScroll，替代固定 180ms 定时器
  const stopManualAfterLayoutConfirm = React.useCallback(() => {
    clearManualStopFrame();
    manualStopFrameRef.current = window.requestAnimationFrame(() => {
      manualStopFrameRef.current = window.requestAnimationFrame(() => {
        manualStopFrameRef.current = null;
        if (scrollModeRef.current === "MANUAL") {
          stopScroll();
        }
      });
    });
  }, [clearManualStopFrame, stopScroll]);

  const unpinAndCancelPending = React.useCallback(() => {
    clearManualStopFrame();
    pinnedRef.current = null;
    setPinTrigger(null);
    stopScroll();
    const pending = requestRef.current;
    if (pending) invalidateRequest(pending.seq);
    onActivePadChange((current) => (current?.pinned ? { ...current, pinned: false } : current));
  }, [clearManualStopFrame, invalidateRequest, onActivePadChange, stopScroll]);

  const releaseAllPinAndPad = React.useCallback(() => {
    clearManualStopFrame();
    pinnedRef.current = null;
    setPinTrigger(null);
    onActivePadChange(null);
  }, [clearManualStopFrame, onActivePadChange]);

  // 同步外部 activePad 变化到 pinnedRef（含冷恢复挂上的非置顶补白）
  React.useLayoutEffect(() => {
    pinnedRef.current = activePad?.pinned ? activePad : null;
  }, [activePad]);

  // 换档本身不滚；撤销旧档未执行请求，切离置顶模式时停止主动钉顶
  React.useEffect(() => {
    if (prevScrollModeRef.current !== scrollMode) {
      prevScrollModeRef.current = scrollMode;
      const pending = requestRef.current;
      if (pending) invalidateRequest(pending.seq);
    }
    if (scrollMode !== "PIN_MESSAGE" && pinnedRef.current) {
      pinnedRef.current = null;
      setPinTrigger(null);
      stopScroll();
      onActivePadChange((current) => (current?.pinned ? { ...current, pinned: false } : current));
    }
    if (scrollMode === "MANUAL") {
      stopScroll();
    }
  }, [invalidateRequest, onActivePadChange, scrollMode, stopScroll]);

  // MANUAL 模式初入无待恢复阅读位置时，单次到底后立刻 stopScroll，流式和 resize 不再跟随
  React.useEffect(() => {
    if (scrollMode !== "MANUAL" || hasSavedReadingPosition) return;
    let frame2: number | null = null;
    const frame1 = window.requestAnimationFrame(() => {
      frame2 = window.requestAnimationFrame(() => {
        if (scrollModeRef.current === "MANUAL") {
          stopScroll();
        }
      });
    });
    return () => {
      window.cancelAnimationFrame(frame1);
      if (frame2 !== null) window.cancelAnimationFrame(frame2);
    };
  }, [branchKey, conversationId, hasSavedReadingPosition, scrollMode, stopScroll]);

  // 覆写 use-stick-to-bottom 的 targetScrollTop，卸载时清除
  React.useLayoutEffect(() => {
    const customTargetScrollTop = (
      target: number,
      { scrollElement }: { scrollElement: HTMLElement; contentElement: HTMLElement },
    ) => {
      const pin = pinnedRef.current;
      if (!pin) return target;
      const element = document.getElementById(getConversationMessageAnchorId(pin.messageId));
      if (!element || !scrollElement.contains(element)) return target;
      return computePinTargetScrollTop(scrollElement, element);
    };
    context.targetScrollTop = customTargetScrollTop;
    return () => {
      if (context.targetScrollTop === customTargetScrollTop) {
        context.targetScrollTop = null;
      }
    };
  }, [context]);

  // 注册到统一的 stopConversationStickToBottom 通道：快捷跳转 / 搜索跳转 / RefineAnchor 一并解绑
  React.useLayoutEffect(() => {
    const scrollElement = scrollRef.current;
    if (!scrollElement) return;
    return registerConversationScrollRelease(scrollElement, () => {
      const pending = requestRef.current;
      if (pending) invalidateRequest(pending.seq);
      releaseAllPinAndPad();
      onCancelReadingRestore();
    });
  }, [invalidateRequest, onCancelReadingRestore, releaseAllPinAndPad, scrollRef]);

  // 消费本地已确证的发送 / 重答请求：按服务端 turn_result（或桌面 HTTP 确证）与选中树精确匹配
  React.useLayoutEffect(() => {
    if (!request) return;
    if (request.conversationId !== conversationId) return;

    const outcome = turnResults?.[request.operationId];
    if (outcome?.status === "ended") {
      invalidateRequest(request.seq);
      return;
    }
    if (request.pending) return;

    const activatePinForEntry = (entry: TimelineNodeEntry) => {
      const scrollElement = scrollRef.current;
      const contentElement = contentRef.current;
      const element = document.getElementById(getConversationMessageAnchorId(entry.message.id));
      const turnElement = scrollElement?.querySelector<HTMLElement>(
        `[data-chat-turn="${CSS.escape(entry.node.id)}"]`,
      );
      const followingHeightPx =
        turnElement && contentElement ? measureFollowingTurnsHeight(turnElement, contentElement) : 0;
      const pad: ActivePinPadState = {
        nodeId: entry.node.id,
        messageId: entry.message.id,
        extraHeight: computePinExtraHeight(element?.offsetHeight ?? 0),
        followingHeightPx,
        pinned: true,
        branchKey,
      };
      pinnedRef.current = pad;
      onActivePadChange(pad);
      setPinTrigger({ seq: ++pinTriggerSeqRef.current, pad });
    };

    if (request.type === "send") {
      if (request.branchKey && request.branchKey !== branchKey) {
        invalidateRequest(request.seq);
        return;
      }
      let target: TimelineNodeEntry | undefined;
      if (outcome?.status === "published" && outcome.kind === "send") {
        if (request.queueRunId && outcome.queueRunId && request.queueRunId !== outcome.queueRunId) {
          invalidateRequest(request.seq);
          return;
        }
        if (request.messageId && outcome.userMessageId && request.messageId !== outcome.userMessageId) {
          invalidateRequest(request.seq);
          return;
        }
        target = selectedNodeMessages.find(
          ({ node, message }) =>
            node.id === outcome.userNodeId && message.id === outcome.userMessageId,
        );
      } else if (request.confirmedByHttp && request.messageId) {
        target = selectedNodeMessages.find(({ message }) => message.id === request.messageId);
      }
      if (!target) return;

      onRequestConsumed(request.seq);
      onCancelReadingRestore();

      if (scrollMode === "PIN_MESSAGE" && isPinnableMessage(target.message)) {
        activatePinForEntry(target);
      } else {
        releaseAllPinAndPad();
        setOneShotBottomSeq((value) => value + 1);
      }
      return;
    }

    // type === "regenerate"：仅接受同 operationId 的 published（或桌面返回的 expectedReplyId）
    let userEntry: TimelineNodeEntry | undefined;
    if (outcome?.status === "published" && outcome.kind === "regenerate") {
      if (outcome.userNodeId !== request.userNodeId) {
        invalidateRequest(request.seq);
        return;
      }
      if (!request.allowUserReplacement && outcome.userMessageId !== request.userMessageId) {
        invalidateRequest(request.seq);
        return;
      }
      const answerId = outcome.answerMessageId;
      if (!answerId) return;
      const hasAnswer = selectedNodeMessages.some(({ message }) => message.id === answerId);
      if (!hasAnswer) return;
      userEntry = selectedNodeMessages.find(
        ({ node, message }) =>
          node.id === outcome.userNodeId &&
          message.id === outcome.userMessageId &&
          isPinnableMessage(message),
      );
    } else if (request.expectedReplyId) {
      const answerEntry = selectedNodeMessages.find(
        ({ message }) => message.id === request.expectedReplyId && hasDisplayableAssistantContent(message),
      );
      if (!answerEntry) return;
      userEntry = selectedNodeMessages.find(
        ({ node, message }) =>
          node.id === request.userNodeId &&
          message.id === request.userMessageId &&
          isPinnableMessage(message),
      );
    }
    if (!userEntry) return;

    onRequestConsumed(request.seq);
    onCancelReadingRestore();

    if (scrollMode === "PIN_MESSAGE") {
      activatePinForEntry(userEntry);
    } else if (scrollMode === "FOLLOW_REPLY" && request.isTailTurnAtInitiation) {
      releaseAllPinAndPad();
      setOneShotBottomSeq((value) => value + 1);
    }
  }, [
    branchKey,
    contentRef,
    conversationId,
    invalidateRequest,
    onActivePadChange,
    onCancelReadingRestore,
    onRequestConsumed,
    releaseAllPinAndPad,
    request,
    scrollMode,
    scrollRef,
    selectedNodeMessages,
    turnResults,
  ]);

  // 执行单次到底（FOLLOW_REPLY / MANUAL 发送后，以及点击回底按钮）
  React.useLayoutEffect(() => {
    if (oneShotBottomSeq === 0) return;
    let cancelled = false;
    const frame = window.requestAnimationFrame(() => {
      if (cancelled) return;
      void Promise.resolve(scrollToBottom()).then(() => {
        if (!cancelled && scrollModeRef.current === "MANUAL") {
          stopManualAfterLayoutConfirm();
        }
      });
    });
    return () => {
      cancelled = true;
      window.cancelAnimationFrame(frame);
    };
  }, [oneShotBottomSeq, scrollToBottom, stopManualAfterLayoutConfirm]);

  // 执行置顶滚动：等轮次 min-height 生效并实测目标元素后直接定位（去 smooth 避免刹不住）
  React.useLayoutEffect(() => {
    if (!pinTrigger) return;
    const scrollElement = scrollRef.current;
    if (!scrollElement) return;
    pinnedRef.current = pinTrigger.pad;

    let frameId: number | null = null;
    let attempts = 0;

    const executeScroll = () => {
      frameId = null;
      const currentPin = pinnedRef.current;
      if (!currentPin || currentPin.messageId !== pinTrigger.pad.messageId) return;
      const element = document.getElementById(getConversationMessageAnchorId(currentPin.messageId));
      if (!element || !scrollElement.contains(element)) {
        if (attempts++ < 4) frameId = window.requestAnimationFrame(executeScroll);
        return;
      }
      const nextExtra = computePinExtraHeight(element.offsetHeight);
      if (Math.abs(currentPin.extraHeight - nextExtra) > 1) {
        const updated = { ...currentPin, extraHeight: nextExtra };
        pinnedRef.current = updated;
        onActivePadChange((cur) => (cur?.messageId === updated.messageId ? { ...cur, extraHeight: nextExtra } : cur));
      }
      const target = computePinTargetScrollTop(scrollElement, element);
      const maxTop = Math.max(0, scrollElement.scrollHeight - scrollElement.clientHeight);
      const clamped = Math.min(target, maxTop);
      if (clamped < scrollElement.scrollTop - 1) {
        scrollElement.scrollTop = clamped;
        context.state.ignoreScrollToTop = scrollElement.scrollTop;
      } else {
        void scrollToBottom();
      }
      if (Math.abs(scrollElement.scrollTop - clamped) > 2 && attempts++ < 4) {
        frameId = window.requestAnimationFrame(executeScroll);
      }
    };

    frameId = window.requestAnimationFrame(executeScroll);
    return () => {
      if (frameId !== null) window.cancelAnimationFrame(frameId);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [pinTrigger]);

  // 观察置顶用户消息自然高度与视口变化（附件/图片晚加载、窗口缩放），并在仍持锚时纠偏
  React.useEffect(() => {
    if (!activePad) return;
    const scrollElement = scrollRef.current;
    const contentElement = contentRef.current;
    const element = document.getElementById(getConversationMessageAnchorId(activePad.messageId));
    if (!scrollElement || !element || typeof ResizeObserver === "undefined") return;

    const updateGeometry = () => {
      const nextExtra = computePinExtraHeight(element.offsetHeight);
      const turnElement = scrollElement.querySelector<HTMLElement>(
        `[data-chat-turn="${CSS.escape(activePad.nodeId)}"]`,
      );
      const nextFollowing =
        turnElement && contentElement ? measureFollowingTurnsHeight(turnElement, contentElement) : 0;
      onActivePadChange((current) => {
        if (!current || current.messageId !== activePad.messageId) return current;
        const extraSame = Math.abs(current.extraHeight - nextExtra) <= 1;
        const followingSame = Math.abs((current.followingHeightPx ?? 0) - nextFollowing) <= 1;
        if (extraSame && followingSame) return current;
        const updated = { ...current, extraHeight: nextExtra, followingHeightPx: nextFollowing };
        if (updated.pinned) pinnedRef.current = updated;
        return updated;
      });
      const currentPin = pinnedRef.current;
      if (currentPin && currentPin.messageId === activePad.messageId) {
        const target = computePinTargetScrollTop(scrollElement, element);
        const maxTop = Math.max(0, scrollElement.scrollHeight - scrollElement.clientHeight);
        const clamped = Math.min(target, maxTop);
        if (Math.abs(scrollElement.scrollTop - clamped) > 2) {
          scrollElement.scrollTop = clamped;
          context.state.ignoreScrollToTop = scrollElement.scrollTop;
        }
      }
    };

    updateGeometry();
    const observer = new ResizeObserver(updateGeometry);
    observer.observe(element);
    observer.observe(scrollElement);
    if (contentElement) observer.observe(contentElement);
    return () => observer.disconnect();
  }, [activePad?.messageId, activePad?.nodeId, contentRef, context.state, onActivePadChange, scrollRef]);

  // 全周期用户滚动/选区让权监听：挂载即生效，覆盖排队、待回执、待 rAF 与置顶全阶段
  React.useEffect(() => {
    const scrollElement = scrollRef.current;
    if (!scrollElement) return;

    let pointerDragStartScrollTop: number | null = null;
    const triggerTakeover = () => {
      if (pinnedRef.current || requestRef.current) {
        unpinAndCancelPending();
      }
    };
    const handleWheel = () => triggerTakeover();
    const handleTouchMove = () => triggerTakeover();
    const handlePointerDown = (event: PointerEvent) => {
      // 仅点击滚动条本身，或拖拽确实引起滚动位移时才解除；正文点击、复制、折叠思考不解除
      if (event.target === scrollElement) {
        pointerDragStartScrollTop = null;
        triggerTakeover();
      } else {
        pointerDragStartScrollTop = scrollElement.scrollTop;
      }
    };
    const handlePointerMove = () => {
      if (
        pointerDragStartScrollTop !== null &&
        Math.abs(scrollElement.scrollTop - pointerDragStartScrollTop) > 1
      ) {
        pointerDragStartScrollTop = null;
        triggerTakeover();
      }
    };
    const handlePointerEnd = () => {
      pointerDragStartScrollTop = null;
    };
    const handleKeyDown = (event: KeyboardEvent) => {
      if (isReadingScrollKeyIntent(event, document.activeElement)) {
        triggerTakeover();
      }
    };
    const handleSelectionChange = () => {
      const selection = window.getSelection();
      if (selection && !selection.isCollapsed && scrollElement.contains(selection.anchorNode)) {
        triggerTakeover();
      }
    };

    scrollElement.addEventListener("wheel", handleWheel, { passive: true });
    scrollElement.addEventListener("touchmove", handleTouchMove, { passive: true });
    scrollElement.addEventListener("pointerdown", handlePointerDown);
    window.addEventListener("pointermove", handlePointerMove, { passive: true });
    window.addEventListener("pointerup", handlePointerEnd, { passive: true });
    window.addEventListener("pointercancel", handlePointerEnd, { passive: true });
    window.addEventListener("keydown", handleKeyDown, { passive: true });
    document.addEventListener("selectionchange", handleSelectionChange);
    return () => {
      scrollElement.removeEventListener("wheel", handleWheel);
      scrollElement.removeEventListener("touchmove", handleTouchMove);
      scrollElement.removeEventListener("pointerdown", handlePointerDown);
      window.removeEventListener("pointermove", handlePointerMove);
      window.removeEventListener("pointerup", handlePointerEnd);
      window.removeEventListener("pointercancel", handlePointerEnd);
      window.removeEventListener("keydown", handleKeyDown);
      document.removeEventListener("selectionchange", handleSelectionChange);
    };
  }, [scrollRef, unpinAndCancelPending]);

  // 监测真实底部距离（控制回底按钮显隐）及安全释放解除置顶后的残留补白
  React.useEffect(() => {
    const scrollElement = scrollRef.current;
    const contentElement = contentRef.current;
    if (!activePad || !scrollElement || !contentElement) {
      setHasMoreBelow(false);
      return;
    }

    const update = () => {
      const currentPad = activePadRef.current;
      if (!currentPad) {
        setHasMoreBelow(false);
        return;
      }
      const turnElement = scrollElement.querySelector<HTMLElement>(
        `[data-chat-turn="${CSS.escape(currentPad.nodeId)}"]`,
      );
      if (!turnElement) {
        releaseAllPinAndPad();
        setHasMoreBelow(false);
        return;
      }
      const distance = measureRealBottomDistance(scrollElement, contentElement, currentPad.nodeId);
      setHasMoreBelow(distance > PIN_NEAR_BOTTOM_PX);

      // 恢复短轮补白定位完成前不得自动回收；已解除置顶且真实内容底端已越过视口底边才安全撤掉残留补白
      if (!currentPad.pinned && !currentPad.restoring && distance > 2) {
        onActivePadChange(null);
      }
    };

    update();
    const observer = typeof ResizeObserver !== "undefined" ? new ResizeObserver(update) : null;
    observer?.observe(contentElement);
    observer?.observe(scrollElement);
    scrollElement.addEventListener("scroll", update, { passive: true });
    return () => {
      observer?.disconnect();
      scrollElement.removeEventListener("scroll", update);
    };
  }, [activePad?.nodeId, activePad?.pinned, activePad?.restoring, contentRef, onActivePadChange, releaseAllPinAndPad, scrollRef]);

  React.useEffect(() => clearManualStopFrame, [clearManualStopFrame]);

  const handleScrollToBottom = React.useCallback(() => {
    const pending = requestRef.current;
    if (pending) invalidateRequest(pending.seq);
    const hadPad = activePadRef.current !== null;
    releaseAllPinAndPad();
    onCancelReadingRestore();
    const runScroll = () => {
      void Promise.resolve(scrollToBottom()).then(() => {
        if (scrollModeRef.current === "MANUAL") {
          stopManualAfterLayoutConfirm();
        }
      });
    };
    if (hadPad) {
      window.requestAnimationFrame(runScroll);
    } else {
      runScroll();
    }
  }, [invalidateRequest, onCancelReadingRestore, releaseAllPinAndPad, scrollToBottom, stopManualAfterLayoutConfirm]);

  return (
    <ConversationScrollButton
      visible={activePad ? hasMoreBelow : undefined}
      onClick={handleScrollToBottom}
    />
  );
}
