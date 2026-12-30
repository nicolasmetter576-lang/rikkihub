import * as React from "react";
import { useQueryClient } from "@tanstack/react-query";

import {
  EVENT_SETTINGS_STATUS,
  EVENT_SHARED_RUNTIME_UPDATE,
  EVENT_WORKSPACE_UPDATE,
  subscribeToEvent,
} from "~/services/events";
import {
  invalidateSharedRuntimeQueriesEvent,
  invalidateWorkspaceDetail,
  invalidateWorkspaceQueriesEvent,
  workspaceQueryKeys,
} from "@overlay/lib/workspace";
import type { WorkspaceUpdateEvent } from "@overlay/types/workspace";

/**
 * 订阅 `/api/events` 的 `workspace_update` 和 `shared_runtime_update`：工作区或共享运行环境
 * 在 App/Web 任一侧变化时 invalidate React Query 的缓存，跨端修改自动可见。
 * 挂在 workspaces layout 上，整个 /workspaces* 路由树共享一次订阅。
 */
export function useWorkspaceUpdates(): void {
  const queryClient = useQueryClient();

  React.useEffect(() => {
    let wasInterrupted = false;
    const unsubWorkspace = subscribeToEvent<WorkspaceUpdateEvent>(EVENT_WORKSPACE_UPDATE, (data) => {
      invalidateWorkspaceQueriesEvent(queryClient, data);
    });
    const unsubShared = subscribeToEvent(EVENT_SHARED_RUNTIME_UPDATE, () => {
      invalidateSharedRuntimeQueriesEvent(queryClient);
    });
    // 复用既有 SSE 连接恢复信号：仅在断连恢复后失效当前活跃的工作区详情查询，不新增定时轮询。
    const unsubStatus = subscribeToEvent<unknown>(EVENT_SETTINGS_STATUS, (status) => {
      if (status === "interrupted") {
        wasInterrupted = true;
      } else if (status === "ready" && wasInterrupted) {
        wasInterrupted = false;
        const activeQueries = queryClient.getQueryCache().findAll({
          queryKey: workspaceQueryKeys.all,
          type: "active",
        });
        for (const query of activeQueries) {
          const key = query.queryKey;
          if (key.length === 2 && typeof key[1] === "string" && key[1] !== "list") {
            void invalidateWorkspaceDetail(queryClient, key[1]);
          }
        }
      }
    });
    return () => {
      unsubWorkspace();
      unsubShared();
      unsubStatus();
    };
  }, [queryClient]);
}
