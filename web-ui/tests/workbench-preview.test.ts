import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

import {
  buildHtmlPreviewDocument,
  buildStaticSvgDocument,
  HTML_PREVIEW_CSP,
  HTML_PREVIEW_SANDBOX,
  MERMAID_PREVIEW_CONFIG,
  STATIC_PREVIEW_CSP,
  STATIC_PREVIEW_SANDBOX,
} from "../app/components/workbench/preview-documents";

test("preview sandbox modes never combine scripts with same-origin", () => {
  assert.equal(HTML_PREVIEW_SANDBOX, "allow-scripts");
  assert.doesNotMatch(HTML_PREVIEW_SANDBOX, /allow-same-origin/);
  assert.equal(STATIC_PREVIEW_SANDBOX, "");
  assert.doesNotMatch(STATIC_PREVIEW_SANDBOX, /allow-same-origin/);
});

test("preview CSP blocks network, nesting, forms, and plugins", () => {
  for (const csp of [HTML_PREVIEW_CSP, STATIC_PREVIEW_CSP]) {
    assert.match(csp, /default-src 'none'/);
    assert.match(csp, /connect-src 'none'/);
    assert.match(csp, /form-action 'none'/);
    assert.match(csp, /base-uri 'none'/);
    assert.match(csp, /frame-src 'none'/);
    assert.match(csp, /object-src 'none'/);
    assert.match(csp, /img-src data: blob:/);
  }
  assert.match(HTML_PREVIEW_CSP, /script-src 'unsafe-inline'/);
  assert.match(STATIC_PREVIEW_CSP, /script-src 'none'/);
  assert.doesNotMatch(STATIC_PREVIEW_CSP, /script-src[^;]*unsafe-inline/);
});

test("HTML preview injects CSP meta before untrusted content and preserves doctype", () => {
  const untrusted =
    '<!doctype html><html><head><script>const marker = "<head>";</script></head><body><img src=x onerror=alert(1)></body></html>';
  const doc = buildHtmlPreviewDocument(untrusted);
  assert.ok(doc.startsWith("<!doctype html>"));
  const metaIndex = doc.indexOf("Content-Security-Policy");
  const scriptIndex = doc.indexOf("<script>");
  assert.ok(metaIndex > 0);
  assert.ok(scriptIndex > metaIndex, "CSP meta must precede untrusted scripts");
  assert.match(doc, /http-equiv="Content-Security-Policy"/);
  assert.match(doc, /default-src 'none'/);

  const noDoctype = buildHtmlPreviewDocument('<script>"<head>"</script>');
  assert.ok(noDoctype.startsWith('<meta http-equiv="Content-Security-Policy"'));
  assert.ok(noDoctype.indexOf("Content-Security-Policy") < noDoctype.indexOf("<script>"));
});

test("static SVG preview wraps content with a no-script CSP document", () => {
  const doc = buildStaticSvgDocument('<svg onload="alert(1)"><script>alert(2)</script></svg>');
  assert.match(doc, /^<!doctype html>/);
  assert.match(doc, /http-equiv="Content-Security-Policy"/);
  assert.match(doc, /script-src 'none'/);
  assert.match(doc, /default-src 'none'/);
  assert.match(doc, /connect-src 'none'/);
});

test("mermaid preview uses strict security level", () => {
  assert.deepEqual(MERMAID_PREVIEW_CONFIG, {
    startOnLoad: false,
    securityLevel: "strict",
  });
});

test("workbench host uses safe sandbox/CSP helpers and no remote script/unsafe innerHTML", () => {
  const source = readFileSync(
    new URL("../app/components/workbench/workbench-host.tsx", import.meta.url),
    "utf8",
  );
  assert.doesNotMatch(source, /allow-same-origin/);
  assert.doesNotMatch(source, /esm\.sh|https?:\/\//);
  assert.doesNotMatch(source, /innerHTML/);
  assert.doesNotMatch(source, /securityLevel\s*:\s*["']loose["']/);
  assert.match(source, /HTML_PREVIEW_SANDBOX/);
  assert.match(source, /STATIC_PREVIEW_SANDBOX/);
  assert.match(source, /MERMAID_PREVIEW_CONFIG/);
  assert.match(source, /buildHtmlPreviewDocument\(code\)/);
  assert.match(source, /buildStaticSvgDocument\(/);
  assert.match(source, /mermaid\.initialize\(MERMAID_PREVIEW_CONFIG\)/);
  assert.match(source, /mermaid\.render\(/);
  assert.match(source, /sandbox=\{\s*STATIC_PREVIEW_SANDBOX\s*\}/);
  assert.match(source, /<Markdown content=\{code\} allowCodePreview=\{false\}/);
});
