import * as React from "react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { collectRenewableLeaseRefs } from "@overlay/lib/storage-utils";
import { createId } from "@overlay/lib/id";
import { storageApi } from "@overlay/lib/storage";

// Renew every active draft before releasing the previous owners, including when a
// selection spans multiple batches. An older update cannot undo a newer renewal.
export function useAttachmentDraftLeases(urls: readonly string[]): void {
  const { t } = useTranslation("storage");
  const urlsKey = urls.join("\0");
  const owners = React.useRef<string[]>([]);
  const pending = React.useRef(Promise.resolve());

  React.useEffect(() => {
    const targets = collectRenewableLeaseRefs(urlsKey.split("\0"), urlsKey.length);
    const current = Array.from({ length: Math.ceil(targets.length / 200) }, () => createId());
    let disposed = false;
    let failed = false;
    const renew = () => {
      pending.current = pending.current.then(async () => {
        if (disposed) return;
        const previous = owners.current;
        owners.current = [...new Set([...previous, ...current])];
        for (const [index, owner] of current.entries()) {
          const result = await storageApi.renewLeases({ owner, urls: targets.slice(index * 200, (index + 1) * 200) });
          if (result.rejected.length) console.debug("[draft-leases] rejected", result.rejected.length);
        }
        for (const owner of previous) {
          if (!current.includes(owner)) await storageApi.renewLeases({ owner, urls: [] });
        }
        owners.current = current;
        failed = false;
      }).catch(() => {
        if (!disposed && !failed) toast.warning(t("draft.lease_failed"));
        failed = true;
      });
    };
    renew();
    const timer = current.length ? window.setInterval(renew, 3 * 60 * 1000) : undefined;
    const onVisibility = () => {
      if (document.visibilityState === "visible") renew();
    };
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      disposed = true;
      window.clearInterval(timer);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [urlsKey, t]);

  React.useEffect(() => {
    const release = () => {
      const previous = owners.current;
      owners.current = [];
      for (const owner of previous) {
        void storageApi.renewLeases({ owner, urls: [] }, { keepalive: true }).catch(() => undefined);
      }
    };
    const onPageHide = (event: PageTransitionEvent) => {
      if (!event.persisted) release();
    };
    window.addEventListener("pagehide", onPageHide);
    return () => {
      window.removeEventListener("pagehide", onPageHide);
      pending.current = pending.current.then(release);
    };
  }, []);
}
