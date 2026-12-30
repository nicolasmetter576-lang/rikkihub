import * as React from "react";

const DOM_DELTA_LINE = 1;
const DOM_DELTA_PAGE = 2;
const LINE_HEIGHT_PX = 16;

export interface HorizontalWheelScrollTarget {
  scrollLeft: number;
  readonly scrollWidth: number;
  readonly clientWidth: number;
}

export interface HorizontalWheelEventLike {
  readonly deltaX: number;
  readonly deltaY: number;
  readonly deltaMode: number;
  readonly ctrlKey: boolean;
  readonly shiftKey: boolean;
  preventDefault(): void;
}

/**
 * 将纵向滚轮事件转换为横向 scrollLeft 滚动；若不需要拦截（触控板横滑、已滚到尽头、带修饰键或无溢出）则返回 false。
 */
export function handleHorizontalWheelScroll(
  element: HorizontalWheelScrollTarget,
  event: HorizontalWheelEventLike,
): boolean {
  if (event.ctrlKey || event.shiftKey) return false;
  if (Math.abs(event.deltaY) <= Math.abs(event.deltaX)) return false;
  if (element.scrollWidth <= element.clientWidth) return false;

  const delta =
    event.deltaMode === DOM_DELTA_LINE
      ? event.deltaY * LINE_HEIGHT_PX
      : event.deltaMode === DOM_DELTA_PAGE
        ? event.deltaY * element.clientWidth
        : event.deltaY;
  if (delta === 0) return false;

  const maxScrollLeft = element.scrollWidth - element.clientWidth;
  const canScroll = delta < 0 ? element.scrollLeft > 1 : element.scrollLeft < maxScrollLeft - 1;
  if (!canScroll) return false;

  event.preventDefault();
  element.scrollLeft = Math.max(0, Math.min(maxScrollLeft, element.scrollLeft + delta));
  return true;
}

/**
 * 让横向滚动的容器响应竖向滚轮：鼠标悬停时滚轮上下滚动变成左右滚动。
 * 触控板的横向手势照常处理；滚到头时不拦截，让外层继续竖向滚动。
 */
export function useHorizontalWheelScroll<T extends HTMLElement>() {
  const ref = React.useRef<T>(null);

  React.useEffect(() => {
    const element = ref.current;
    if (!element) return;

    const onWheel = (event: WheelEvent) => {
      handleHorizontalWheelScroll(element, event);
    };

    // React 的 onWheel 是 passive 的，没法 preventDefault
    element.addEventListener("wheel", onWheel, { passive: false });
    return () => element.removeEventListener("wheel", onWheel);
  }, []);

  return ref;
}
