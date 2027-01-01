import * as React from "react";
import { Loader2, RefreshCw } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { useI18nNamespaces } from "~/i18n";

interface LazyErrorBoundaryProps {
  children: React.ReactNode;
  resetKey?: string | number;
  onRetry?: () => void;
}

interface LazyErrorBoundaryState {
  error: Error | null;
  retryCount: number;
}

class LazyErrorBoundary extends React.Component<
  LazyErrorBoundaryProps,
  LazyErrorBoundaryState
> {
  state: LazyErrorBoundaryState = { error: null, retryCount: 0 };

  static getDerivedStateFromError(error: Error): Partial<LazyErrorBoundaryState> {
    return { error };
  }

  componentDidUpdate(prevProps: LazyErrorBoundaryProps) {
    if (this.state.error && prevProps.resetKey !== this.props.resetKey) {
      this.setState({ error: null });
    }
  }

  private handleRetry = () => {
    this.setState((prev) => ({ error: null, retryCount: prev.retryCount + 1 }));
    this.props.onRetry?.();
  };

  render() {
    if (this.state.error) {
      return <LazyLoadErrorFallback onRetry={this.handleRetry} />;
    }
    return <React.Fragment key={this.state.retryCount}>{this.props.children}</React.Fragment>;
  }
}

function LazyLoadErrorFallback({ onRetry }: { onRetry: () => void }) {
  const { t } = useTranslation();
  return (
    <div
      role="alert"
      className="flex min-h-24 flex-col items-center justify-center gap-2 p-4 text-center text-sm text-muted-foreground"
    >
      <p>{t("web_navigation.unexpected_error")}</p>
      <Button type="button" variant="outline" size="sm" onClick={onRetry}>
        <RefreshCw className="size-3.5" />
        <span>{t("web_navigation.retry")}</span>
      </Button>
    </div>
  );
}

export function LazyLoadingFallback({
  className = "flex min-h-24 items-center justify-center p-4 text-muted-foreground",
}: {
  className?: string;
}) {
  return (
    <div role="status" className={className}>
      <Loader2 className="size-4 motion-safe:animate-spin" />
    </div>
  );
}

/**
 * Local Suspense + error-retry boundary for lazily mounted panels, tabs, and dialogs.
 * Optional `namespaces` preloads required i18n bundles in parallel with the lazy JS chunk.
 */
export function LazyBoundary({
  children,
  fallback = null,
  namespaces,
  resetKey,
}: {
  children: React.ReactNode;
  fallback?: React.ReactNode;
  namespaces?: readonly string[];
  resetKey?: string | number;
}) {
  const nsState = useI18nNamespaces(namespaces ?? EMPTY_NAMESPACES);
  const ready = !namespaces?.length || nsState.ready;

  if (!ready) {
    if (nsState.error) {
      return <LazyLoadErrorFallback onRetry={nsState.retry} />;
    }
    return <>{fallback}</>;
  }

  return (
    <LazyErrorBoundary resetKey={resetKey} onRetry={namespaces?.length ? nsState.retry : undefined}>
      <React.Suspense fallback={fallback}>{children}</React.Suspense>
    </LazyErrorBoundary>
  );
}

const EMPTY_NAMESPACES: readonly string[] = [];

/**
 * Route-level i18n gate: loads heavy route dictionaries before rendering children
 * so entering /settings, /workspaces, /distill, /translator, /storage, or /files
 * never flashes raw translation keys.
 */
export function I18nRouteGate({
  namespaces,
  children,
  fallback,
}: {
  namespaces: readonly string[];
  children: React.ReactNode;
  fallback?: React.ReactNode;
}) {
  const { ready, error, retry } = useI18nNamespaces(namespaces);
  if (!ready) {
    if (error) {
      return (
        <div className="flex min-h-[40svh] items-center justify-center p-6">
          <LazyLoadErrorFallback onRetry={retry} />
        </div>
      );
    }
    return <>{fallback ?? <LazyLoadingFallback className="flex min-h-[40svh] items-center justify-center p-6 text-muted-foreground" />}</>;
  }
  return <>{children}</>;
}
