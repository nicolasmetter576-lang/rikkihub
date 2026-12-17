import type { WebBoardSnapshotDto } from "./board-bridge";

export interface BoardStamp {
  boardId: string | null;
  revisionId: string | null;
  pathFingerprint: string;
  revealHidden: boolean;
}

export function boardStamp(board: WebBoardSnapshotDto): BoardStamp {
  return {
    boardId: board.id,
    revisionId: board.revisionId,
    pathFingerprint: board.pathFingerprint,
    revealHidden: board.settings.revealHidden,
  };
}

export function boardUrl(conversationId: string) {
  return `conversations/${encodeURIComponent(conversationId)}/board`;
}
