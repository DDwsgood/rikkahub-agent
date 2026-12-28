import type * as React from "react";

export interface MarkdownCodeDescriptor {
  kind: "math-inline" | "code";
  language: string;
  code: string;
}

/**
 * Classifies a Markdown code element. remark-math keeps emitting math nodes when KaTeX is
 * disabled: inline math becomes inline code, display math becomes a latex code block.
 */
export function describeMarkdownCode(
  className: string | undefined,
  children: React.ReactNode,
): MarkdownCodeDescriptor {
  const code = String(children).replace(/\n$/, "");
  if (className?.includes("math-inline")) {
    return { kind: "math-inline", language: "", code };
  }
  if (className?.includes("math-display")) {
    return { kind: "code", language: "latex", code };
  }
  const match = /language-([A-Za-z0-9_-]+)/.exec(className || "");
  return { kind: "code", language: match?.[1] || "", code };
}
