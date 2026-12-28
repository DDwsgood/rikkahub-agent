import type * as React from "react";
import { defaultRehypePlugins, type Streamdown } from "streamdown";
import rehypeKatex from "rehype-katex";

type StreamdownRehypePlugins = NonNullable<
  React.ComponentProps<typeof Streamdown>["rehypePlugins"]
>;

/**
 * Safe rehype pipeline for model/user Markdown:
 * - Reuse Streamdown's built-in sanitize + harden plugins instead of replacing them.
 * - Do NOT include `rehypeRaw`: raw HTML stays inert text (Streamdown converts raw nodes
 *   to text when no rehype-raw plugin is present), then sanitize/harden provide defense in
 *   depth for generated nodes and URLs.
 * - KaTeX runs after sanitization with `trust: false` so `\href`/`\url`/`\includegraphics`
 *   cannot emit arbitrary protocols or markup; normal math still renders.
 */
export const SAFE_MARKDOWN_REHYPE_PLUGINS: StreamdownRehypePlugins = [
  defaultRehypePlugins.sanitize,
  defaultRehypePlugins.harden,
  [rehypeKatex, { trust: false, strict: "ignore" }],
];

/**
 * Returns the same sanitize + harden pipeline with KaTeX conditionally included. When the user
 * disables LaTeX rendering, math nodes are still parsed by remark-math and rendered as source
 * text/code by the Markdown component; sanitize/harden always stay in the pipeline.
 */
export function withoutKatexRehypePlugin(plugins: StreamdownRehypePlugins): StreamdownRehypePlugins {
  return plugins.filter(
    (plugin) => plugin !== rehypeKatex && !(Array.isArray(plugin) && plugin[0] === rehypeKatex),
  );
}

export function getSafeMarkdownRehypePlugins(enableLatexRendering: boolean): StreamdownRehypePlugins {
  if (enableLatexRendering) return SAFE_MARKDOWN_REHYPE_PLUGINS;
  return withoutKatexRehypePlugin(SAFE_MARKDOWN_REHYPE_PLUGINS);
}
