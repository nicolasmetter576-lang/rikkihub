/**
 * LAN sync (Syncthing BEP) API + pure helpers. Pure functions have no dependencies so node:test can cover them.
 * @see web-settings/src/main/java/me/rerere/rikkihub/web/routes/LanSyncRoutes.kt
 */

import api, { sse } from "~/services/api";

export type LanSyncSettings = {
  enabled: boolean;
  keepAlive: boolean;
  deviceName: string;
  deviceId: string | null;
  running: boolean;
  onLocalNetwork: boolean;
  missingPermission: boolean;
  listenError: string | null;
};

export type LanSyncDevice = { id: string; name: string; addresses: string[]; paused: boolean; online: boolean };
export type LanSyncPendingDevice = { id: string; name: string };
export type LanSyncPendingFolder = { deviceId: string; deviceName: string; folderId: string; label: string };

export type LanSyncState = {
  settings: LanSyncSettings;
  devices: LanSyncDevice[];
  pendingDevices: LanSyncPendingDevice[];
  pendingFolders: LanSyncPendingFolder[];
  sharedWorkspaceIds: string[];
};

export type LanSyncFolderType = "send_receive" | "send_only" | "receive_only";
export type LanSyncMode = "auto" | "scheduled" | "manual";

export type LanSyncFolder = {
  folderId: string;
  label: string;
  type: LanSyncFolderType;
  devices: string[];
  paused: boolean;
  syncMode: LanSyncMode;
  syncIntervalMinutes: number;
  lastSyncedAt: number | null;
};

export type LanSyncFolderStatus = {
  state: "idle" | "scanning" | "syncing" | "paused" | "error" | "not_running";
  needFiles: number;
  needBytes: number;
  failed: Record<string, string>;
  deferred: number;
  error: string | null;
  syncing: boolean;
  watchLimited: boolean;
};

export type LanSyncWorkspace = {
  remote: boolean;
  folder: LanSyncFolder | null;
  status: LanSyncFolderStatus | null;
  conflicts: number;
  supportsResolve?: boolean;
};

export type LanSyncFolderPatch = Partial<Pick<LanSyncFolder, "type" | "devices" | "paused" | "syncMode" | "syncIntervalMinutes">>;

export type LanSyncSyncNowResult = "complete" | "scanned" | "no_peer" | "timeout" | "disabled" | "busy";

export type LanSyncVersion = { path: string; savedAt: number; size: number; name: string };

/** Same choices as the App (LanSyncManager.INTERVALS). */
export const LAN_SYNC_INTERVALS = [15, 30, 60, 180, 720, 1440] as const;

const CONFLICT_SUFFIX = /\.sync-conflict-\d{8}-\d{6}-[A-Z2-7]{7}/;

/** `notes/a.sync-conflict-20261208-120803-MFRGGZD.txt` → `notes/a.txt`; null when it isn't a conflict copy. */
export function conflictOriginal(path: string): string | null {
  const start = path.lastIndexOf("/") + 1;
  const leaf = path.slice(start);
  return CONFLICT_SUFFIX.test(leaf) ? path.slice(0, start) + leaf.replace(CONFLICT_SUFFIX, "") : null;
}

/** `{ value, unit }` for an interval in minutes: under an hour in minutes, otherwise whole hours. */
export function intervalParts(minutes: number): { value: number; unit: "minutes" | "hours" } {
  return minutes < 60 ? { value: minutes, unit: "minutes" } : { value: Math.round(minutes / 60), unit: "hours" };
}

/**
 * Loose shape check before asking the server: 52 base32 characters plus 4 check characters, dashes and spaces
 * optional, any case (the server does the real Luhn check).
 */
export function looksLikeDeviceId(text: string): boolean {
  const compact = text.replace(/[-\s]/g, "").toUpperCase();
  return /^[A-Z2-7]{56}$/.test(compact);
}

/** One address per line; blank lines dropped, `dynamic` when nothing is left. */
export function parseAddresses(text: string): string[] {
  const lines = text.split("\n").map((line) => line.trim()).filter(Boolean);
  return lines.length > 0 ? lines : ["dynamic"];
}

export const lanSyncApi = {
  getState() {
    return api.get<LanSyncState>("lansync/settings");
  },
  updateSettings(patch: Partial<Pick<LanSyncSettings, "enabled" | "keepAlive" | "deviceName">>) {
    return api.put<LanSyncState>("lansync/settings", patch);
  },
  saveDevice(id: string, body: { name: string; addresses?: string[]; paused?: boolean }) {
    return api.post<void>(`lansync/devices/${encodeURIComponent(id)}`, body, { retry: 0 });
  },
  removeDevice(id: string) {
    return api.delete<void>(`lansync/devices/${encodeURIComponent(id)}`);
  },
  acceptDevice(id: string) {
    return api.post<void>(`lansync/pending/devices/${encodeURIComponent(id)}/accept`, undefined, { retry: 0 });
  },
  ignoreDevice(id: string) {
    return api.post<void>(`lansync/pending/devices/${encodeURIComponent(id)}/ignore`, undefined, { retry: 0 });
  },
  acceptFolder(folder: LanSyncPendingFolder, workspaceId: string) {
    return api.post<void>(
      `lansync/pending/folders/${encodeURIComponent(folder.folderId)}/accept`,
      { deviceId: folder.deviceId, workspaceId, label: folder.label },
      { retry: 0 },
    );
  },
  ignoreFolder(folder: LanSyncPendingFolder) {
    return api.post<void>(`lansync/pending/folders/${encodeURIComponent(folder.folderId)}/ignore`, { deviceId: folder.deviceId }, { retry: 0 });
  },
  events(onState: (state: LanSyncState) => void, signal: AbortSignal) {
    return sse<LanSyncState>("lansync/events", { onMessage: (event) => onState(event.data) }, { signal });
  },
  getWorkspace(id: string) {
    return api.get<LanSyncWorkspace>(`workspaces/${id}/lansync`);
  },
  share(id: string) {
    return api.post<LanSyncWorkspace>(`workspaces/${id}/lansync`, undefined, { retry: 0 });
  },
  updateFolder(id: string, patch: LanSyncFolderPatch) {
    return api.put<LanSyncWorkspace>(`workspaces/${id}/lansync`, patch, { retry: 0 });
  },
  unshare(id: string) {
    return api.delete<void>(`workspaces/${id}/lansync`);
  },
  syncNow(id: string) {
    return api.post<{ result: LanSyncSyncNowResult }>(`workspaces/${id}/lansync/sync-now`, undefined, { retry: 0, timeout: false });
  },
  conflicts(id: string) {
    return api.get<string[]>(`workspaces/${id}/lansync/conflicts`);
  },
  versions(id: string) {
    return api.get<LanSyncVersion[]>(`workspaces/${id}/lansync/versions`);
  },
  versionUrl(id: string, name: string) {
    return '/api/workspaces/' + id + '/lansync/versions/content?' + new URLSearchParams({ name });
  },
  resolve(id: string, body: {
    action: "keep" | "replace" | "restore";
    name: string;
    expectedRevision?: string;
    sourceRevision?: string;
  }) {
    return api.post<{ backupName: string | null; revision: string }>(
      'workspaces/' + id + '/lansync/resolve', body, { retry: 0, timeout: false },
    );
  },
  restoreVersion(id: string, name: string) {
    return api.post<void>(`workspaces/${id}/lansync/versions/restore`, { name }, { retry: 0 });
  },
};
