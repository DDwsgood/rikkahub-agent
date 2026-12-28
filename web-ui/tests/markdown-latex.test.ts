import test from "node:test";
import assert from "node:assert/strict";
import * as React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { Streamdown } from "streamdown";
import remarkGfm from "remark-gfm";
import remarkMath from "remark-math";

import { getSafeMarkdownRehypePlugins } from "../app/components/markdown/markdown-security";
import { describeMarkdownCode } from "../app/components/markdown/markdown-code";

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

function assertNoActiveHtml(html: string) {
  const tags = html.match(/<[^>]*>/g) ?? [];
  for (const tag of tags) {
    assert.doesNotMatch(
      tag,
      /^<\s*(?:script|iframe|object|embed|svg|img|style|link|meta|form|base|video|audio|source)\b/i,
      `unexpected raw HTML tag: ${tag}`,
    );
    assert.doesNotMatch(tag, /\son[a-z]+\s*=/i, `unexpected event handler attribute: ${tag}`);
    assert.doesNotMatch(
      tag,
      /\s(?:href|src|action|formaction|xlink:href)\s*=\s*["']?\s*(?:javascript|data|vbscript|file):/i,
      `unexpected dangerous URL attribute: ${tag}`,
    );
  }
}

test("disabled LaTeX keeps raw HTML inert", () => {
  const html = renderWithLatexPreference(
    "<script>alert(1)</script><img src=x onerror=alert(1)>",
    false,
  );
  // Raw HTML stays escaped text instead of becoming real elements/attributes.
  assert.match(html, /&lt;script&gt;alert\(1\)&lt;\/script&gt;/);
  assert.match(html, /&lt;img src=x onerror=alert\(1\)&gt;/);
  assert.doesNotMatch(html, /<\s*\/?\s*(?:script|img)\b/i);
  assertNoActiveHtml(html);
});


test("math code descriptors route inline math to inline code and display math to latex", () => {
  assert.deepEqual(describeMarkdownCode("language-math math-inline", "E=mc^2"), {
    kind: "math-inline",
    language: "",
    code: "E=mc^2",
  });
  assert.deepEqual(describeMarkdownCode("language-math math-display", "\\frac{a}{b}\n"), {
    kind: "code",
    language: "latex",
    code: "\\frac{a}{b}",
  });
  assert.deepEqual(describeMarkdownCode("language-js", "const x = 1;"), {
    kind: "code",
    language: "js",
    code: "const x = 1;",
  });
  assert.deepEqual(describeMarkdownCode(undefined, "plain"), {
    kind: "code",
    language: "",
    code: "plain",
  });
});
