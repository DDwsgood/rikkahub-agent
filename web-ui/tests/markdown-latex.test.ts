import test from "node:test";
import assert from "node:assert/strict";
import * as React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { Streamdown } from "streamdown";
import remarkGfm from "remark-gfm";
import remarkMath from "remark-math";

import { getSafeMarkdownRehypePlugins } from "../app/components/markdown/markdown-security";

function renderWithLatexPreference(content: string, enableLatexRendering: boolean): string {
  return renderToStaticMarkup(
    React.createElement(Streamdown, {
      remarkPlugins: [remarkGfm, remarkMath],
      rehypePlugins: getSafeMarkdownRehypePlugins(enableLatexRendering),
      children: content,
    }),
  );
}

test("enabled LaTeX renders formulas with KaTeX", () => {
  const html = renderWithLatexPreference("$E=mc^2$", true);
  assert.match(html, /class="katex"/);
  assert.match(html, /<math\b/);
});

test("disabled LaTeX leaves math unrendered without KaTeX", () => {
  const inline = renderWithLatexPreference("$E=mc^2$", false);
  const block = renderWithLatexPreference("$$\\frac{a}{b}$$", false);
  assert.doesNotMatch(inline, /class="katex"/);
  assert.doesNotMatch(block, /class="katex"/);
  assert.match(inline, /E=mc\^2/);
  assert.match(block, /\\frac\{a\}\{b\}/);
});

test("disabled LaTeX keeps raw HTML inert", () => {
  const html = renderWithLatexPreference("<script>alert(1)</script><img src=x onerror=alert(1)>", false);
  assert.doesNotMatch(html, /<script\b/i);
  assert.doesNotMatch(html, /<img\b/i);
  assert.doesNotMatch(html, /\sonerror\s*=/i);
});
