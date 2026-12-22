import * as React from "react";

import { FitAddon } from "@xterm/addon-fit";
import { Terminal } from "@xterm/xterm";
import "@xterm/xterm/css/xterm.css";
import { useTranslation } from "react-i18next";

import { toast } from "sonner";
import { copyTextToClipboard } from "~/lib/clipboard";
import { Button } from "~/components/ui/button";
import { reportSettingsError } from "@overlay/components/settings/settings-ui";
import {
  openSharedRuntimeTerminalSocket,
  openWorkspaceTerminalSocket,
  workspaceApi,
} from "@overlay/lib/workspace";

const encoder = new TextEncoder();

export function WorkspaceTerminal({
  workspaceId = "",
  mode = "workspace",
  ready,
  notReadyAction,
}: {
  workspaceId?: string;
  mode?: "workspace" | "shared";
  ready: boolean;
  /** Shown under the "no rootfs yet" notice (the Web install button). */
  notReadyAction?: React.ReactNode;
}) {
  const { t } = useTranslation("workspace");
  const hostRef = React.useRef<HTMLDivElement>(null);
  const tRef = React.useRef(t);
  const terminalRef = React.useRef<Terminal | null>(null);
  const [previous, setPrevious] = React.useState<string[]>([]);
  const [status, setStatus] = React.useState<"idle" | "connecting" | "open" | "closed" | "failed" | "exited">("idle");
  const [nonce, setNonce] = React.useState(0);

  React.useLayoutEffect(() => {
    tRef.current = t;
  }, [t]);

  React.useLayoutEffect(() => {
    if (!ready) return;
    const host = hostRef.current;
    if (!host) return;

    const terminal = new Terminal({
      cursorBlink: true,
      convertEol: true,
      fontFamily: "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace",
      fontSize: 13,
      theme: {
        background: "#09090b",
        foreground: "#fafafa",
      },
    });
    const fit = new FitAddon();
    terminalRef.current = terminal;
    terminal.loadAddon(fit);
    terminal.open(host);
    fit.fit();

    let cancelled = false;
    let socket: WebSocket | null = null;

    const connect = async () => {
      setStatus("connecting");
      try {
        const dims = fit.proposeDimensions() ?? { cols: 80, rows: 24 };
        const cols = Math.max(dims.cols, 40);
        const rows = Math.max(dims.rows, 12);
        const session =
          mode === "shared"
            ? await workspaceApi.createSharedTerminal(cols, rows)
            : await workspaceApi.createTerminal(workspaceId, cols, rows);
        if (cancelled) return;
        // Single-use ?ticket= minted just-in-time — the only URL credential left.
        const opened =
          mode === "shared"
            ? await openSharedRuntimeTerminalSocket(session.id)
            : await openWorkspaceTerminalSocket(workspaceId, session.id);
        if (cancelled) {
          opened.close();
          return;
        }
        socket = opened;
        socket.binaryType = "arraybuffer";
        let connected = false;
        socket.onopen = () => {
          if (cancelled) return;
          connected = true;
          setStatus("open");
          socket?.send(JSON.stringify({ type: "resize", cols: terminal.cols, rows: terminal.rows }));
        };
        socket.onmessage = (event) => {
          if (cancelled) return;
          if (typeof event.data === "string") {
            terminal.write(event.data);
            return;
          }
          if (event.data instanceof ArrayBuffer) {
            terminal.write(new Uint8Array(event.data));
          }
        };
        socket.onclose = (event) => {
          if (cancelled) return;
          setStatus(!connected ? "failed" : event.code === 1000 && event.reason === "Shell exited" ? "exited" : "closed");
        };
        socket.onerror = () => { if (!cancelled) setStatus(connected ? "closed" : "failed"); };
        terminal.onData((data) => {
          if (socket?.readyState === WebSocket.OPEN) {
            socket.send(encoder.encode(data));
          }
        });
        terminal.onResize(({ cols, rows }) => {
          if (socket?.readyState === WebSocket.OPEN) {
            socket.send(JSON.stringify({ type: "resize", cols, rows }));
          }
        });
      } catch (error) {
        if (!cancelled) {
          setStatus("failed");
          reportSettingsError(error, tRef.current("terminal.connect_failed"));
        }
      }
    };

    void connect();
    const onResize = () => { if (host.clientWidth > 0 && host.clientHeight > 0) fit.fit(); };
    window.addEventListener("resize", onResize);
    const observer = new ResizeObserver(onResize);
    observer.observe(host);

    return () => {
      cancelled = true;
      window.removeEventListener("resize", onResize);
      observer.disconnect();
      socket?.close();
      terminalRef.current = null;
      terminal.dispose();
    };
  }, [mode, nonce, ready, workspaceId]);

  const startNew = () => {
    const buffer = terminalRef.current?.buffer.active;
    if (buffer) {
      const lines: string[] = [];
      for (let i = 0; i < buffer.length; i++) {
        const row = buffer.getLine(i)!;
        if (i && !row.isWrapped) lines.push("\n");
        lines.push(row.translateToString(!buffer.getLine(i + 1)?.isWrapped));
      }
      const output = lines.join("").trimEnd();
      if (output) setPrevious((items) => [...items, output]);
    }
    setNonce((value) => value + 1);
  };

  if (!ready) {
    return (
      <div className="space-y-3 rounded-xl border border-dashed px-4 py-16 text-center text-sm text-muted-foreground">
        <p>{t("terminal.not_ready")}</p>
        {notReadyAction ? <div className="flex justify-center">{notReadyAction}</div> : null}
      </div>
    );
  }

  return (
    <div className="space-y-3">
      <div className="flex items-center justify-between gap-3">
        <p role="status" className="text-sm text-muted-foreground">
          {status === "failed" ? t("terminal.connect_failed")
            : status === "exited" ? t("terminal.exited")
            : status === "connecting"
            ? t("terminal.connecting")
            : status === "closed"
              ? t("terminal.disconnected")
              : t("terminal.title")}
        </p>
        {status === "closed" || status === "failed" || status === "exited" ? (
          <Button type="button" size="sm" variant="outline" onClick={startNew}>
            {t("terminal.reconnect")}
          </Button>
        ) : null}
      </div>
      {previous.map((output, index) => (
        <details key={index} className="text-xs">
          <summary className="cursor-pointer">{t("terminal.output", { index: index + 1 })}</summary>
          <Button size="sm" variant="ghost" onClick={async () => {
            try {
              await copyTextToClipboard(output);
              toast.success(t("lansync.copied"));
            } catch { toast.error(t("files.copy_failed")); }
          }}>{t("lansync.copy")}</Button>
          <pre className="max-h-48 overflow-auto whitespace-pre-wrap break-all">{output}</pre>
        </details>
      ))}
      <div
        ref={hostRef}
        className="h-[min(70svh,640px)] overflow-hidden rounded-xl bg-zinc-950 p-2"
      />
    </div>
  );
}
