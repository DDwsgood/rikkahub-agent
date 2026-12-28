export type KpiItem = { label: string; value: string; sub: string };
export type GalleryPhoto = { src: string; caption: string; source: string };

export type RichBlock =
  | { type: "markdown"; text: string }
  | { type: "widget"; html: string; complete: boolean }
  | { type: "kpi-grid"; items: KpiItem[] }
  | {
      type: "media-card";
      img: string;
      ratio: string;
      title: string;
      subtitle: string;
      href: string;
      source: string;
      body: string;
    }
  | { type: "gallery"; photos: GalleryPhoto[] }
  | { type: "link-card"; url: string; title: string; desc: string; img: string }
  | { type: "video-card"; url: string; title: string; source: string; thumb: string };

const QUICK_MARKER_RE = /```rikka-ui|<kpi-grid\b|<media-card\b|<gallery\b|<link-card\b|<video-card\b|<citation\b/i;
const CITATION_WRAPPER_RE = /<citation>\s*\(?(\[citation,[^\]]+\]\([^)]+\))\)?\s*<\/citation>/gi;
const FENCE_START_RE = /^(`{3,}|~{3,})([^\n]*)$/;
// Web legacy parser intentionally supports these five browser-visible rich blocks.
// Android-only task `<artifact id="..." />` tags stay in Markdown (including any same-line suffix)
// because web-ui has no task-artifact repository/viewer; do not drop their text or tags.
const BLOCK_OPEN_RE = /^<(kpi-grid|media-card|gallery|link-card|video-card)\b([^>]*?)(\/?)>(.*)$/i;
const YT_ID_RE = /(?:youtu\.be\/|[?&]v=|\/embed\/|\/shorts\/)([\w-]{11})/;

function normalizeUrl(raw?: string): string {
  const s = (raw || "").trim();
  if (!/^https?:\/\//i.test(s)) return "";
  if (/hdslb\.com/i.test(s)) {
    return s.replace(/@\d+w_\d+h(?:_1c)?\.[a-z]+$/i, "@672w_378h_1c.webp");
  }
  return s;
}

export function extractDomain(url: string): string {
  try {
    return new URL(url).hostname.replace(/^www\./, "");
  } catch {
    return "";
  }
}

function resolveVideoThumb(url: string, thumb?: string): string {
  const explicit = normalizeUrl(thumb);
  if (explicit) return explicit;
  const m = YT_ID_RE.exec(url);
  if (m) return `https://i.ytimg.com/vi/${m[1]}/hqdefault.jpg`;
  return "";
}

function decodeEntities(s: string): string {
  return s
    .replaceAll("&quot;", '"')
    .replaceAll("&#39;", "'")
    .replaceAll("&amp;", "&")
    .replaceAll("&lt;", "<")
    .replaceAll("&gt;", ">");
}

function parseAttrs(raw: string): Record<string, string> {
  const out: Record<string, string> = {};
  const s = raw.trim();
  let i = 0;
  const n = s.length;
  while (i < n) {
    while (i < n && /\s/.test(s[i])) i++;
    if (i >= n) break;
    const start = i;
    while (i < n && /[\w-]/.test(s[i])) i++;
    if (i === start) {
      i++;
      continue;
    }
    const key = s.slice(start, i).toLowerCase();
    while (i < n && /\s/.test(s[i])) i++;
    if (i >= n || s[i] !== "=") {
      out[key] = "true";
      continue;
    }
    i++;
    while (i < n && /\s/.test(s[i])) i++;
    if (i >= n) break;
    const q = s[i];
    if (q === '"' || q === "'") {
      i++;
      const valStart = i;
      let endIdx = -1;
      for (let scan = i; scan < n; scan++) {
        if (s[scan] === q) {
          const rest = s.slice(scan + 1).trimStart();
          if (!rest || rest.startsWith("/") || rest.startsWith(">") || /^[a-zA-Z_][\w-]*\s*=/.test(rest)) {
            endIdx = scan;
            break;
          }
        }
      }
      if (endIdx < 0) {
        const nextQ = s.indexOf(q, valStart);
        endIdx = nextQ >= 0 ? nextQ : n;
      }
      out[key] = decodeEntities(s.slice(valStart, endIdx).trim());
      i = Math.min(endIdx + 1, n);
    } else {
      const valStart = i;
      while (i < n && !/\s|>/.test(s[i])) i++;
      out[key] = decodeEntities(s.slice(valStart, i).trim());
    }
  }
  return out;
}

export function parseRichBlocks(rawInput: string, streaming: boolean): RichBlock[] {
  const cleaned = rawInput.replace(CITATION_WRAPPER_RE, "$1");
  if (!QUICK_MARKER_RE.test(cleaned)) {
    return cleaned ? [{ type: "markdown", text: cleaned }] : [];
  }

  const lines = cleaned.split("\n");
  const blocks: RichBlock[] = [];
  const mdLines: string[] = [];

  const flushMd = () => {
    const joined = mdLines.join("\n").replace(/^\n+|\n+$/g, "");
    if (joined.trim()) blocks.push({ type: "markdown", text: joined });
    mdLines.length = 0;
  };

  let idx = 0;
  const insertRemaining = (remaining: string) => {
    if (!remaining || !remaining.trim()) return;
    // Preserve suffix whitespace for Markdown (indented code/lists and two-space hard breaks).
    const text = remaining.replace(/\r$/, "");
    if (text.trim()) lines.splice(idx, 0, text);
  };

  while (idx < lines.length) {
    const line = lines[idx];
    const trimmed = line.trim();
    const blockLine = line.trimStart().replace(/\r$/, "");

    const fenceMatch = FENCE_START_RE.exec(trimmed);
    if (fenceMatch) {
      const fenceChars = fenceMatch[1];
      const fenceChar = fenceChars[0];
      const fenceLen = fenceChars.length;
      const info = fenceMatch[2].trim().toLowerCase();

      if (info === "rikka-ui" || info.startsWith("rikka-ui ")) {
        flushMd();
        const widgetLines: string[] = [];
        let closed = false;
        idx++;
        while (idx < lines.length) {
          const cur = lines[idx];
          const curTrim = cur.trim();
          if (curTrim.length >= fenceLen && [...curTrim].every((c) => c === fenceChar)) {
            closed = true;
            idx++;
            break;
          }
          widgetLines.push(cur);
          idx++;
        }
        blocks.push({ type: "widget", html: widgetLines.join("\n"), complete: closed || !streaming });
        continue;
      }

      mdLines.push(line);
      idx++;
      while (idx < lines.length) {
        const cur = lines[idx];
        mdLines.push(cur);
        const curTrim = cur.trim();
        idx++;
        if (curTrim.length >= fenceLen && [...curTrim].every((c) => c === fenceChar)) break;
      }
      continue;
    }

    const openMatch = BLOCK_OPEN_RE.exec(blockLine);
    if (openMatch) {
      const tag = openMatch[1].toLowerCase();
      const attrs = parseAttrs(openMatch[2]);
      const selfClosing = openMatch[3] === "/";
      const tail = openMatch[4];

      if (selfClosing || tag === "link-card" || tag === "video-card") {
        const closingTag = `</${tag}>`;
        const lowerTail = tail.toLowerCase();
        const closePos = lowerTail.indexOf(closingTag);
        const hasInlineClose = closePos >= 0;
        let remaining = "";
        if (selfClosing) {
          remaining = tail;
        } else if (hasInlineClose) {
          remaining = tail.slice(closePos + closingTag.length);
        }
        let nextIdx = idx + 1;
        if (!selfClosing && !hasInlineClose && (tag === "link-card" || tag === "video-card")) {
          if (nextIdx < lines.length) {
            const nextTrimmed = lines[nextIdx].trimStart();
            const nextLower = nextTrimmed.toLowerCase();
            if (nextLower.startsWith(closingTag)) {
              remaining = nextTrimmed.slice(closingTag.length);
              nextIdx++;
            }
          }
        }
        if (tag === "link-card") {
          const url = normalizeUrl(attrs.url || attrs.href);
          if (url) {
            flushMd();
            blocks.push({
              type: "link-card",
              url,
              title: attrs.title || extractDomain(url),
              desc: attrs.desc || attrs.description || "",
              img: normalizeUrl(attrs.img || attrs.thumb),
            });
            idx = nextIdx;
            insertRemaining(remaining);
            continue;
          }
        } else if (tag === "video-card") {
          const url = normalizeUrl(attrs.url || attrs.href);
          if (url) {
            flushMd();
            blocks.push({
              type: "video-card",
              url,
              title: attrs.title || extractDomain(url),
              source: attrs.source || extractDomain(url),
              thumb: resolveVideoThumb(url, attrs.thumb || attrs.img),
            });
            idx = nextIdx;
            insertRemaining(remaining);
            continue;
          }
        }
      } else {
        const closeToken = `</${tag}>`;
        const inlineClose = tail.toLowerCase().indexOf(closeToken);
        const innerParts: string[] = [];
        let remaining = "";
        let closed = false;
        let nextIdx = idx + 1;

        if (inlineClose >= 0) {
          innerParts.push(tail.slice(0, inlineClose));
          remaining = tail.slice(inlineClose + closeToken.length);
          closed = true;
        } else {
          if (tail) innerParts.push(tail);
          while (nextIdx < lines.length) {
            const cur = lines[nextIdx];
            const pos = cur.toLowerCase().indexOf(closeToken);
            if (pos >= 0) {
              innerParts.push(cur.slice(0, pos));
              remaining = cur.slice(pos + closeToken.length);
              closed = true;
              nextIdx++;
              break;
            }
            innerParts.push(cur);
            nextIdx++;
          }
        }

        if (!closed && streaming) {
          idx = nextIdx;
          continue;
        }

        const inner = innerParts.join("\n").trim();
        if (tag === "kpi-grid") {
          const items: KpiItem[] = [];
          for (const m of inner.matchAll(/<kpi\b([^>]*?)\/?>/gi)) {
            const a = parseAttrs(m[1]);
            if (a.label || a.value) {
              items.push({ label: a.label || "", value: a.value || "", sub: a.sub || "" });
            }
          }
          if (items.length) {
            flushMd();
            blocks.push({ type: "kpi-grid", items });
            idx = nextIdx;
            insertRemaining(remaining);
            continue;
          }
        } else if (tag === "gallery") {
          const photos: GalleryPhoto[] = [];
          for (const m of inner.matchAll(/<photo\b([^>]*?)\/?>/gi)) {
            const a = parseAttrs(m[1]);
            const src = normalizeUrl(a.src || a.img);
            if (src) {
              photos.push({
                src,
                caption: a.caption || a.title || "",
                source: a.source || extractDomain(src),
              });
            }
          }
          if (photos.length) {
            flushMd();
            blocks.push({ type: "gallery", photos });
            idx = nextIdx;
            insertRemaining(remaining);
            continue;
          }
        } else if (tag === "media-card") {
          const href = normalizeUrl(attrs.href || attrs.url);
          const img = normalizeUrl(attrs.img || attrs.src);
          if (attrs.title || inner || img) {
            flushMd();
            blocks.push({
              type: "media-card",
              img,
              ratio: attrs.ratio || "4:3",
              title: attrs.title || "",
              subtitle: attrs.subtitle || "",
              href,
              source: attrs.source || extractDomain(href),
              body: inner,
            });
            idx = nextIdx;
            insertRemaining(remaining);
            continue;
          }
        }
      }
    }

    mdLines.push(line);
    idx++;
  }

  flushMd();
  return blocks;
}
