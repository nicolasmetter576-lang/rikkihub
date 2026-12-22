import type { StateCreator } from "zustand";

import type { AppStoreState, SettingsSlice } from "~/stores/slices/types";

export const createSettingsSlice: StateCreator<AppStoreState, [], [], SettingsSlice> = (set) => ({
  settings: null,
  settingsStatus: "loading",
  setSettings: (settings) => set({ settings }),
  setSettingsStatus: (status) => set((state) => ({
    settingsStatus: status === "loading" && (state.settingsStatus === "interrupted" || state.settingsStatus === "retrying")
      ? "retrying"
      : status,
  })),
});
