import * as React from "react";
import { useTranslation } from "react-i18next";

import { X } from "lucide-react";

import Markdown from "~/components/markdown/markdown";
import { Button } from "~/components/ui/button";
import { cn } from "~/lib/utils";

import { getCodePreviewLanguage } from "./code-preview-language";
import {
  buildHtmlPreviewDocument,
  buildStaticSvgDocument,
  HTML_PREVIEW_SANDBOX,
  MERMAID_PREVIEW_CONFIG,
  STATIC_PREVIEW_SANDBOX,
} from "./preview-documents";
import type { WorkbenchPanel } from "./workbench-context";

interface WorkbenchHostProps {
  panel: WorkbenchPanel;
  onClose: () => void;
  className?: string;
}

interface WorkbenchPanelRenderer {
  render: (panel: WorkbenchPanel) => React.ReactNode;
}

function readStringField(payload: Record<string, unknown>, key: string): string {
  const value = payload[key];
  return typeof value === "string" ? value : "";
}

function CodePreviewPanel({ panel }: { panel: WorkbenchPanel }) {
  const { t } = useTranslation();
  const [mode, setMode] = React.useState<"preview" | "source">("preview");
  const [mermaidSvg, setMermaidSvg] = React.useState<string | null>(null);
  const [mermaidError, setMermaidError] = React.useState<string | null>(null);

  const language = readStringField(panel.payload, "language");
  const normalizedLanguage = getCodePreviewLanguage(language);
  const code = readStringField(panel.payload, "code");

  const canRenderPreview =
    normalizedLanguage === "html" ||
    normalizedLanguage === "svg" ||
    normalizedLanguage === "markdown" ||
    normalizedLanguage === "mermaid";

  React.useEffect(() => {
    setMode(canRenderPreview ? "preview" : "source");
  }, [canRenderPreview, panel.payload]);

  React.useEffect(() => {
    if (mode !== "preview" || normalizedLanguage !== "mermaid") return;
    const source = code.trim();
    if (!source) {
      setMermaidSvg(null);
      setMermaidError(null);
      return;
    }

    let cancelled = false;
    setMermaidSvg(null);
    setMermaidError(null);

    const renderDiagram = async () => {
      try {
        const { default: mermaid } = await import("mermaid");
        if (cancelled) return;
        mermaid.initialize(MERMAID_PREVIEW_CONFIG);
        const id = `workbench-mermaid-${Date.now()}-${Math.random().toString(36).slice(2)}`;
        const result = await mermaid.render(id, source);
        if (cancelled) return;
        setMermaidSvg(result.svg);
      } catch (error) {
        if (cancelled) return;
        setMermaidError(error instanceof Error ? error.message : String(error));
      }
    };

    void renderDiagram();
    return () => {
      cancelled = true;
    };
  }, [code, mode, normalizedLanguage]);

  const iframeDoc = React.useMemo(() => {
    if (normalizedLanguage === "html") {
      return buildHtmlPreviewDocument(code);
    }

    if (normalizedLanguage === "svg") {
      return buildStaticSvgDocument(code);
    }

    return "";
  }, [code, normalizedLanguage]);

  return (
    <div className="flex h-full min-h-0 flex-col">
      <div className="flex items-center gap-2 border-b px-3 py-2">
        <Button
          type="button"
          size="sm"
          variant={mode === "preview" ? "secondary" : "ghost"}
          disabled={!canRenderPreview}
          onClick={() => {
            setMode("preview");
          }}
        >
          {t("workbench.preview")}
        </Button>
        <Button
          type="button"
          size="sm"
          variant={mode === "source" ? "secondary" : "ghost"}
          onClick={() => {
            setMode("source");
          }}
        >
          {t("workbench.source_code")}
        </Button>
      </div>

      <div className="flex-1 min-h-0">
        {mode === "preview" && canRenderPreview ? (
          normalizedLanguage === "markdown" ? (
            <div className="h-full overflow-auto p-4">
              <Markdown content={code} allowCodePreview={false} />
            </div>
          ) : normalizedLanguage === "mermaid" ? (
            mermaidError ? (
              <pre className="h-full overflow-auto whitespace-pre-wrap p-4 text-xs text-destructive">
                {mermaidError}
              </pre>
            ) : mermaidSvg ? (
              <iframe
                title={panel.title}
                sandbox={STATIC_PREVIEW_SANDBOX}
                srcDoc={buildStaticSvgDocument(mermaidSvg)}
                className="h-full w-full border-0"
              />
            ) : (
              <div className="h-full overflow-auto p-4 text-xs text-muted-foreground">
                {t("workbench.rendering")}
              </div>
            )
          ) : (
            <iframe
              title={panel.title}
              sandbox={
                normalizedLanguage === "html" ? HTML_PREVIEW_SANDBOX : STATIC_PREVIEW_SANDBOX
              }
              srcDoc={iframeDoc}
              className="h-full w-full border-0"
            />
          )
        ) : (
          <pre className="h-full overflow-auto bg-muted/30 p-4 text-xs">
            {code || t("workbench.empty_content")}
          </pre>
        )}
      </div>
    </div>
  );
}

function UnknownPanel({ panel }: { panel: WorkbenchPanel }) {
  return (
    <div className="h-full overflow-auto p-4">
      <div className="rounded-lg border bg-muted/30 p-3 text-xs">
        <pre>{JSON.stringify(panel.payload, null, 2)}</pre>
      </div>
    </div>
  );
}

const PANEL_RENDERERS: Record<string, WorkbenchPanelRenderer> = {
  "code-preview": {
    render: (panel) => <CodePreviewPanel panel={panel} />,
  },
};

export function WorkbenchHost({ panel, onClose, className }: WorkbenchHostProps) {
  const { t } = useTranslation();
  const renderer = PANEL_RENDERERS[panel.type];

  return (
    <section className={cn("flex h-full min-h-0 flex-col border-l", className)}>
      <div className="flex items-center justify-between gap-2 border-b px-3 py-2">
        <div className="min-w-0">
          <div className="truncate font-medium text-sm">{panel.title}</div>
          <div className="truncate text-muted-foreground text-xs">
            {t("workbench.type_label", { type: panel.type })}
          </div>
        </div>
        <Button
          aria-label={t("workbench.close_panel")}
          type="button"
          size="icon-sm"
          variant="ghost"
          onClick={onClose}
        >
          <X className="size-4" />
        </Button>
      </div>

      <div className="flex-1 min-h-0">
        {renderer ? renderer.render(panel) : <UnknownPanel panel={panel} />}
      </div>
    </section>
  );
}
