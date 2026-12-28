import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import * as React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { Streamdown, defaultRehypePlugins } from "streamdown";
import remarkGfm from "remark-gfm";
import remarkMath from "remark-math";
import rehypeKatex from "rehype-katex";
import {
  getSafeMarkdownRehypePlugins,
  SAFE_MARKDOWN_REHYPE_PLUGINS,
  withoutKatexRehypePlugin,
} from "../app/components/markdown/markdown-security";

function renderMarkdown(content: string): string {
  return renderToStaticMarkup(
    React.createElement(Streamdown, {
      remarkPlugins: [remarkGfm, remarkMath],
      rehypePlugins: SAFE_MARKDOWN_REHYPE_PLUGINS,
      children: content,
    }),
  );
}

function assertNoActiveContent(html: string) {
  const tags = html.match(/<[^>]*>/g) ?? [];
  for (const tag of tags) {
    assert.doesNotMatch(
      tag,
      /^<\s*(script|iframe|object|embed|svg|img|style|link|meta|form|base|video|audio|source)\b/i,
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

test("raw HTML in markdown cannot create iframe/script/event-handler elements", () => {
  const cases = [
    "<script>alert(1)</script>",
    '<iframe srcdoc="<script>alert(1)</script>"></iframe>',
    "<img src=x onerror=alert(1)>",
    "<svg onload=alert(1)><circle></circle></svg>",
    '<a href="javascript:alert(1)">click</a>',
    '<object data="javascript:alert(1)"></object><embed src="x">',
    "<style>body{background:url(javascript:alert(1))}</style>",
  ];

  for (const input of cases) {
    const html = renderMarkdown(input);
    assertNoActiveContent(html);
    assert.doesNotMatch(html, /<(?:script|iframe|svg|img|object|embed|style)\b/i);
  }
});

test("markdown javascript/data links are neutralized", () => {
  for (const input of [
    "[x](javascript:alert(1))",
    "[x](data:text/html,<script>alert(1)</script>)",
    "[x](vbscript:msgbox(1))",
  ]) {
    const html = renderMarkdown(input);
    assertNoActiveContent(html);
    assert.doesNotMatch(html, /href\s*=\s*["'][^"']*(?:javascript|vbscript|data):/i);
    assert.doesNotMatch(html, /src\s*=\s*["'][^"']*(?:javascript|vbscript|data):/i);
    assert.doesNotMatch(html, /(?:javascript|vbscript):/i);
  }
});

test("normal markdown, code blocks, and LaTeX still render", () => {
  const heading = renderMarkdown("# Hello **bold**");
  assert.match(heading, /<h1\b/);
  assert.match(heading, /Hello/);
  assert.match(heading, /<strong\b|font-semibold/);
  assert.match(heading, /bold/);

  const code = renderMarkdown("```js\nconst x = 1;\n```");
  assert.match(code, /data-language="js"/);
  assert.match(code, /const x = 1;/);

  const inlineMath = renderMarkdown("$E=mc^2$");
  assert.match(inlineMath, /class="katex"/);
  assert.match(inlineMath, /<math\b/);

  const blockMath = renderMarkdown("$$\\frac{a}{b}$$");
  assert.match(blockMath, /class="katex"/);
  assert.match(blockMath, /<mfrac>/);

  const link = renderMarkdown("[example](https://example.com/path)");
  assert.match(link, /example/);
  assertNoActiveContent(link);
});

test("KaTeX trust is disabled so trust-requiring commands emit no dangerous links", () => {
  for (const input of [
    "$\\href{javascript:alert(1)}{x}$",
    "$\\href{https://example.com}{x}$",
    "$\\includegraphics{javascript:alert(1)}$",
  ]) {
    const html = renderMarkdown(input);
    assertNoActiveContent(html);
    assert.doesNotMatch(html, /<a\b/i);
    assert.doesNotMatch(html, /<img\b/i);
    assert.doesNotMatch(html, /href\s*=/i);
  }
});

test("markdown component wires the safe plugin chain and no raw HTML/rehypeKatex trust", () => {
  const source = readFileSync(
    new URL("../app/components/markdown/markdown.tsx", import.meta.url),
    "utf8",
  );
  const securitySource = readFileSync(
    new URL("../app/components/markdown/markdown-security.ts", import.meta.url),
    "utf8",
  );
  const codeSource = readFileSync(
    new URL("../app/components/markdown/markdown-code.ts", import.meta.url),
    "utf8",
  );
  const stripComments = (text: string) => text.replace(/\/\*[\s\S]*?\*\//g, "");
  assert.match(stripComments(source), /getSafeMarkdownRehypePlugins/);
  assert.match(stripComments(source), /describeMarkdownCode/);
  assert.match(stripComments(source), /enableLatexRendering \?\? true/);
  assert.match(stripComments(codeSource), /math-inline/);
  assert.match(stripComments(codeSource), /math-display/);
  assert.doesNotMatch(stripComments(source), /rehypeRaw|rehype-raw/);
  assert.doesNotMatch(stripComments(source), /trust\s*:\s*true/);
  assert.match(stripComments(securitySource), /defaultRehypePlugins\.sanitize/);
  assert.match(stripComments(securitySource), /defaultRehypePlugins\.harden/);
  assert.match(stripComments(securitySource), /trust\s*:\s*false/);
  assert.doesNotMatch(stripComments(securitySource), /rehypeRaw|rehype-raw/);
});

test("latex rendering toggle removes only KaTeX while keeping sanitize and harden", () => {
  const enabled = getSafeMarkdownRehypePlugins(true);
  const disabled = getSafeMarkdownRehypePlugins(false);
  const hasKatex = (plugins: readonly unknown[]) =>
    plugins.some((plugin) => Array.isArray(plugin) && plugin[0] === (rehypeKatex as unknown));
  const hasPlugin = (plugins: readonly unknown[], target: unknown) =>
    plugins.some((plugin) => plugin === target);

  assert.equal(enabled, SAFE_MARKDOWN_REHYPE_PLUGINS);
  assert.equal(hasKatex(enabled), true);
  assert.equal(hasKatex(disabled), false);
  for (const plugins of [enabled, disabled]) {
    assert.equal(hasPlugin(plugins, defaultRehypePlugins.sanitize), true);
    assert.equal(hasPlugin(plugins, defaultRehypePlugins.harden), true);
    assert.equal(hasPlugin(plugins, rehypeKatex), false);
  }

  // Both tuple and bare plugin forms are filtered defensively.
  const synthetic = [
    defaultRehypePlugins.sanitize,
    rehypeKatex,
    [rehypeKatex, { trust: false }],
    defaultRehypePlugins.harden,
  ] as unknown as typeof SAFE_MARKDOWN_REHYPE_PLUGINS;
  const filtered = withoutKatexRehypePlugin(synthetic);
  assert.equal(hasKatex(filtered), false);
  assert.equal(hasPlugin(filtered, rehypeKatex), false);
  assert.equal(hasPlugin(filtered, defaultRehypePlugins.sanitize), true);
  assert.equal(hasPlugin(filtered, defaultRehypePlugins.harden), true);
});
