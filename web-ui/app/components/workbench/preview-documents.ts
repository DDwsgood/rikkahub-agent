/**
 * Workbench code preview documents are untrusted model/user content.
 *
 * Security invariants:
 * - Never combine `allow-scripts` with `allow-same-origin`; HTML previews run in an opaque
 *   origin (no parent DOM / localStorage / cookie access), static previews disable scripts.
 * - Every preview document carries a restrictive CSP meta tag blocking network access,
 *   form submission, nested frames, objects, and plugins.
 * - Mermaid renders with strict security level (DOMPurify-sanitized SVG) in an external
 *   sandboxed document instead of writing unsanitized SVG into the parent DOM.
 */
export const HTML_PREVIEW_SANDBOX = "allow-scripts";
export const STATIC_PREVIEW_SANDBOX = "";

export const PREVIEW_CSP_BASE = [
  "default-src 'none'",
  "connect-src 'none'",
  "form-action 'none'",
  "base-uri 'none'",
  "frame-src 'none'",
  "object-src 'none'",
  "style-src 'unsafe-inline'",
  "img-src data: blob:",
  "font-src data:",
  "media-src data: blob:",
].join("; ");

export const HTML_PREVIEW_CSP = `${PREVIEW_CSP_BASE}; script-src 'unsafe-inline'`;
export const STATIC_PREVIEW_CSP = `${PREVIEW_CSP_BASE}; script-src 'none'`;

export const MERMAID_PREVIEW_CONFIG = {
  startOnLoad: false,
  securityLevel: "strict",
} as const;

function escapeHtmlAttribute(value: string): string {
  return value
    .replace(/&/g, "&amp;")
    .replace(/"/g, "&quot;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
}

export function buildCspMetaTag(csp: string): string {
  return `<meta http-equiv="Content-Security-Policy" content="${escapeHtmlAttribute(csp)}">`;
}

/**
 * Insert CSP meta as early as possible without scanning for `<head>` (which could be
 * spoofed inside a script string in the untrusted document). The HTML parser moves the
 * leading meta into an implicit head before processing any user content; if a doctype is
 * present it stays first so standards mode is preserved.
 */
export function injectCspMeta(html: string, csp: string): string {
  const meta = buildCspMetaTag(csp);
  const doctypeMatch = /^\s*<!doctype[^>]*>/i.exec(html);
  if (doctypeMatch) {
    const insertAt = doctypeMatch[0].length;
    return `${html.slice(0, insertAt)}\n${meta}${html.slice(insertAt)}`;
  }
  return `${meta}${html}`;
}

export function buildHtmlPreviewDocument(html: string): string {
  return injectCspMeta(html, HTML_PREVIEW_CSP);
}

export function buildStaticSvgDocument(svgMarkup: string): string {
  return `<!doctype html><html><head><meta charset="utf-8">${buildCspMetaTag(STATIC_PREVIEW_CSP)}<style>html,body{margin:0;min-height:100%;background:#fff;}body{display:flex;align-items:center;justify-content:center;padding:16px;box-sizing:border-box;}svg{max-width:100%;height:auto;}</style></head><body>${svgMarkup}</body></html>`;
}
