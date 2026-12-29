/* RikkaUI offline simulator — declarative parser, format detector, and legacy rich block parser.
 * Mirrors RikkaUiParser.kt / RikkaUiFormatDetector.kt / RichContentParser.kt.
 */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const Expr = NS.Expr;
  const ExprSyntaxError = Expr.ExprSyntaxError;

  function stickyRegex(source, flags) {
    const f = flags.includes('y') ? flags : flags + 'y';
    return new RegExp(source, f);
  }
  function matchAt(re, src, pos) {
    re.lastIndex = pos;
    const m = re.exec(src);
    if (m && m.index === pos) return m;
    return null;
  }
  function indexOfIgnoreCase(haystack, needle, from) {
    const lower = haystack.toLowerCase();
    const lowerNeedle = needle.toLowerCase();
    return lower.indexOf(lowerNeedle, from);
  }
  function escapeRegex(s) {
    return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  }
  function isWhitespace(ch) {
    return ch != null && /\s/.test(ch);
  }
  function isDigit(ch) {
    return ch != null && ch >= '0' && ch <= '9';
  }

  // ===================== Tags / Schema =====================

  const PRIMITIVE_TAGS = new Set([
    'box', 'row', 'grid', 'grid-item', 'card',
    'text', 'title', 'badge', 'icon', 'divider', 'spacer',
    'image', 'link', 'list', 'list-item',
  ]);
  const DECLARATION_TAGS = new Set(['state', 'derive', 'define', 'style', 'query', 'timer']);
  const CATALOG_COMPONENTS = new Set([
    'Slider', 'DiscreteSlider', 'ContinuousSlider', 'Segmented', 'Button', 'Stepper', 'Toggle',
    'MetricRow', 'Callout', 'Progress', 'SearchImage', 'SourceList',
    'Collapsible', 'Tabs', 'Tab', 'TextInput', 'Steps', 'Step', 'Flashcard', 'Quiz',
  ]);
  const PRESET_COMPONENTS = new Set([
    'Chart', 'Stat', 'Number', 'Skeleton', 'CodeBlock', 'DataTable',
    'QRCode', 'Gauge', 'Flow', 'Tree', 'Sequence', 'Plot', 'Media',
  ]);
  const ALL_COMPONENTS = new Set([...CATALOG_COMPONENTS, ...PRESET_COMPONENTS]);
  const canonicalNames = new Map();
  for (const n of [...PRIMITIVE_TAGS, ...DECLARATION_TAGS, ...ALL_COMPONENTS, 'slot', 'svg']) {
    canonicalNames.set(n.toLowerCase(), n);
  }
  const SVG_TAGS = new Set([
    'svg', 'g', 'path', 'circle', 'ellipse', 'rect', 'line', 'polyline', 'polygon',
    'tspan', 'textPath', 'defs', 'linearGradient', 'radialGradient', 'stop',
    'clipPath', 'mask', 'pattern', 'marker', 'symbol', 'use', 'desc',
    'filter', 'feGaussianBlur', 'feDropShadow', 'feOffset', 'feBlend',
    'feColorMatrix', 'feComposite', 'feFlood', 'feMerge', 'feMergeNode',
  ]);
  const SVG_ONLY_NAMES = new Set(['text', 'title', 'image', 'a', 'style', 'switch']);
  const BLOCKED_TAGS = new Set([
    'script', 'iframe', 'object', 'embed', 'meta', 'base', 'frame', 'frameset',
    'applet', 'noscript', 'template', 'animate', 'animateTransform', 'animateMotion',
    'set', 'foreignObject',
  ]);
  const HTML_TAGS = new Set([
    'a', 'abbr', 'article', 'aside', 'b', 'blockquote', 'br', 'button', 'caption',
    'cite', 'code', 'col', 'colgroup', 'dd', 'del', 'details', 'div', 'dl', 'dt',
    'em', 'figcaption', 'figure', 'footer', 'form', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6',
    'header', 'hr', 'i', 'img', 'input', 'ins', 'kbd', 'label', 'li', 'main', 'mark',
    'meter', 'nav', 'ol', 'option', 'output', 'p', 'pre', 'progress', 'q', 's',
    'section', 'select', 'small', 'span', 'strong', 'sub', 'summary', 'sup',
    'table', 'tbody', 'td', 'textarea', 'tfoot', 'th', 'thead', 'time', 'tr', 'u', 'ul', 'wbr',
    'canvas',
  ]);
  const VOID_TAGS = new Set([
    'br', 'hr', 'img', 'input', 'col', 'wbr',
    'divider', 'spacer', 'icon', 'image', 'slot', 'state', 'derive', 'query', 'timer',
  ]);
  const INLINE_TAGS = new Set(['badge', 'icon', 'link', 'text', 'Number']);
  const LEGACY_LAYER1_TAGS = new Set(['kpi-grid', 'media-card', 'gallery', 'link-card', 'video-card']);

  function isComponentName(name) {
    return typeof name === 'string' && name.length > 0 && name[0] >= 'A' && name[0] <= 'Z';
  }
  function canonicalName(name) {
    return canonicalNames.get(name.toLowerCase()) || name;
  }
  function isKnownTag(name) {
    return isComponentName(name) || PRIMITIVE_TAGS.has(name) || DECLARATION_TAGS.has(name) ||
      HTML_TAGS.has(name) || SVG_TAGS.has(name) || BLOCKED_TAGS.has(name) ||
      name === 'artifact' || name === 'slot';
  }

  NS.Tags = {
    PRIMITIVE_TAGS,
    DECLARATION_TAGS,
    CATALOG_COMPONENTS,
    PRESET_COMPONENTS,
    ALL_COMPONENTS,
    SVG_TAGS,
    SVG_ONLY_NAMES,
    BLOCKED_TAGS,
    HTML_TAGS,
    VOID_TAGS,
    INLINE_TAGS,
    LEGACY_LAYER1_TAGS,
    canonicalName,
    isComponentName,
    isKnownTag,
    allTagNames() {
      return [
        ...PRIMITIVE_TAGS, ...DECLARATION_TAGS, ...ALL_COMPONENTS,
        'slot', 'svg', 'artifact',
        ...Array.from(SVG_TAGS).filter((n) => n !== 'svg'),
        ...Array.from(LEGACY_LAYER1_TAGS),
      ];
    },
  };

  // ===================== Format Detector =====================

  function ciWord(name) {
    let out = '';
    for (const ch of name) {
      if (/[a-z]/i.test(ch)) out += '[' + ch.toLowerCase() + ch.toUpperCase() + ']';
      else out += escapeRegex(ch);
    }
    return out;
  }
  function ciAlternation(names) {
    return names.map(ciWord).join('|');
  }

  const HTML_NAMES = ['html', 'body', 'head', 'style', 'script', 'figure', 'figcaption', 'main', ...HTML_TAGS];
  const LEGACY_HTML_SOURCE = '<!doctype\\b|<(?:' + HTML_NAMES.map(escapeRegex).join('|') +
    ')(?=[\\s/>])|class\\s*=\\s*["\']w-|document\\.getElementById|querySelector\\s*\\(';
  const LEGACY_HTML_REGEX = new RegExp(LEGACY_HTML_SOURCE, 'i');

  const UNAMBIGUOUS_COMPONENTS = Array.from(ALL_COMPONENTS).filter((n) => n !== 'Button' && n !== 'Progress');
  const STRONG_FIRST = ['state', 'derive', 'define', 'query', 'timer', 'card', 'grid', 'grid-item', 'row', 'box', ...UNAMBIGUOUS_COMPONENTS];
  const STRONG_MARKER_SOURCE =
    '<(?:' + ciAlternation(STRONG_FIRST) + ')(?=[\\s/>])' +
    '|<(?:Button|Progress)(?=[\\s/>])' +
    '|<(?:' + ciWord('button') + '|' + ciWord('progress') + ')\\s[^<>]*?(?:on:click|onClick|(?:bind:)?value)\\s*=\\s*\\{' +
    '|\\{#(?:if|each)\\b';
  const STRONG_MARKER_REGEX = new RegExp(STRONG_MARKER_SOURCE);

  const OTHER_MARKER_SOURCE = [
    '<(?:divider|spacer|list-item)\\b',
    '\\{@const\\b',
    '<badge(?:\\s[^>]*)?>[\\s\\S]*?</badge>',
    '<badge\\b[^>]*\\b(?:icon|color|variant|tone)\\s*=',
    '<list(?:\\s[^>]*)?>[\\s\\S]*?</list>',
    '<list\\b[^>]*\\bmarker\\s*=',
    '<title(?:\\s[^>]*)?>[^<\\n]{1,120}</title>',
    '<icon\\b[^>]*\\bname\\s*=',
    '<svg\\b[^>]*\\bviewBox\\s*=',
    '<text(?:\\s[^>]*)?>[^<]+</text>',
    '<image\\b[^>]*\\b(?:src|ref)\\s*=',
  ].join('|');
  const OTHER_MARKER_REGEX = new RegExp(OTHER_MARKER_SOURCE, 'i');

  const HTML_DOCUMENT_GUARD_REGEX = /<!doctype\b|<(?:html|head|body)(?=[\s/>])/i;
  const RIKKA_FENCE_REGEX = /^[ \t]*(`{3,}|~{3,})(rikka-ui|rikka-iui|iui)[ \t]*\n([\s\S]*?)(?:\n[ \t]*\1[ \t]*(?=\n|$)|$)/gmi;

  function isLegacyHtmlWidget(body) {
    const trimmed = body == null ? '' : String(body).trim();
    if (trimmed === '') return false;
    const hasHtml = LEGACY_HTML_REGEX.test(trimmed);
    if (!hasHtml) return false;
    return HTML_DOCUMENT_GUARD_REGEX.test(trimmed) || !STRONG_MARKER_REGEX.test(trimmed);
  }

  function atLineStart(src, pos) {
    let i = pos - 1;
    while (i >= 0) {
      const c = src[i];
      if (c === '\n') return true;
      if (c !== ' ' && c !== '\t') return false;
      i--;
    }
    return true;
  }

  function stripCodeRegions(src) {
    let sb = '';
    let i = 0;
    const n = src.length;
    while (i < n) {
      const ch = src[i];
      if ((ch === '`' || ch === '~') && atLineStart(src, i)) {
        let run = i;
        while (run < n && src[run] === ch) run++;
        const len = run - i;
        if (len >= 3) {
          const closeRe = new RegExp('\\n[ \\t]*' + escapeRegex(ch) + '{' + len + ',}[ \\t]*(?=\\n|$)', 'g');
          closeRe.lastIndex = run;
          const m = closeRe.exec(src);
          i = m ? m.index + m[0].length : n;
          sb += '\n';
          continue;
        }
      }
      if (ch === '`') {
        let run = i;
        while (run < n && src[run] === '`') run++;
        const len = run - i;
        let j = run;
        let closed = -1;
        while (j < n) {
          const next = src.indexOf('`', j);
          if (next < 0) break;
          let c = next;
          while (c < n && src[c] === '`') c++;
          if (src.substring(run, next).includes('\n\n')) break;
          if (c - next === len) {
            closed = c;
            break;
          }
          j = c;
        }
        if (closed >= 0) {
          i = closed;
          sb += ' ';
          continue;
        }
      }
      sb += ch;
      i++;
    }
    return sb;
  }

  function isDeclarativeRikkaUi(source) {
    const text = source == null ? '' : String(source);
    if (text === '') return false;
    RIKKA_FENCE_REGEX.lastIndex = 0;
    let fm;
    while ((fm = RIKKA_FENCE_REGEX.exec(text)) != null) {
      const body = fm[3];
      if (!isLegacyHtmlWidget(body) && body.trim() !== '') return true;
      if (fm.index === RIKKA_FENCE_REGEX.lastIndex) RIKKA_FENCE_REGEX.lastIndex++;
    }
    const stripped = stripCodeRegions(text);
    if (!STRONG_MARKER_REGEX.test(stripped) && !OTHER_MARKER_REGEX.test(stripped)) return false;
    if (HTML_DOCUMENT_GUARD_REGEX.test(stripped) && isLegacyHtmlWidget(stripped)) return false;
    return true;
  }

  // ===================== Parser =====================

  const WRAPPING_FENCE = /^\s*```([a-z0-9_-]*)[ \t]*\n/i;
  const DIRECT_UNWRAP_LANGS = new Set(['iui', 'rikka-iui', 'rikka-ui']);
  const WRAPPER_LANGS = new Set(['mdx', 'markdown', 'md']);
  const TAG_NAME_RE = stickyRegex('[A-Za-z][A-Za-z0-9-]*', '');
  const CLOSE_TAG_RE = stickyRegex('</([A-Za-z][A-Za-z0-9-]*)\\s*>', '');
  const PARTIAL_CLOSE_RE = stickyRegex('</[A-Za-z0-9-]*\\s*$', '');
  const ATTR_NAME_RE = stickyRegex('[^\\s=/>{}"\'<]+', '');
  const UNQUOTED_VAL_RE = stickyRegex('[^\\s>"\'{}=]+', '');
  const JSX_COMMENT_RE = stickyRegex('\\{\\s*/\\*[\\s\\S]*?\\*/\\s*\\}', '');
  const TAG_IN_EXPR_RE = /<[A-Za-z][\w-]*[\s/>]/;
  const CODE_IN_BRACES_RE = /=>|&&|\|\||\?\?|\bnew\s+[A-Z]|[A-Za-z_$][\w$]*\s*\(|[A-Za-z_$][\w$]*\.[A-Za-z_$]/;
  const MAX_HELD_EXPR = 1200;

  function unwrapOuterFence(src) {
    const m = WRAPPING_FENCE.exec(src);
    if (!m) return src;
    const lang = (m[1] || '').toLowerCase();
    const body = src.substring(m[0].length);
    if (DIRECT_UNWRAP_LANGS.has(lang)) {
      const close = /^[ \t]*`{3,}[ \t]*$/m.exec(body);
      if (close && body.substring(close.index + close[0].length).trim() !== '') return src;
      const candidate = body.replace(/\n```\s*$/, '\n');
      if (!isLegacyHtmlWidget(candidate)) return candidate;
      return src;
    }
    if (!WRAPPER_LANGS.has(lang)) return src;
    const fences = (body.match(/^[ \t]*```/gm) || []).length;
    if (fences === 1 && /\n```\s*$/.test(body)) {
      return body.replace(/\n```\s*$/, '\n');
    }
    return src;
  }

  function prepare(source) {
    const safe = source == null ? '' : String(source);
    const clean = safe.replace(/\r\n/g, '\n').replace(/\r/g, '\n').replace(/\uE000/g, '').replace(/\uE001/g, '');
    const unwrapped = unwrapOuterFence(clean);
    let opening = '';
    if (unwrapped !== clean) {
      const m = WRAPPING_FENCE.exec(clean);
      opening = m ? m[0] : '';
    }
    const lineOffset = (opening.match(/\n/g) || []).length;
    return { text: unwrapped, lineOffset };
  }

  function locate(source, pos) {
    let line = 1;
    let col = 1;
    const end = Math.max(0, Math.min(pos, source.length));
    for (let i = 0; i < end; i++) {
      if (source[i] === '\n') {
        line++;
        col = 1;
      } else {
        col++;
      }
    }
    return [line, col];
  }

  const END_EOF = { kind: 'eof' };
  const END_CLOSE = { kind: 'close' };
  const END_OUTER = { kind: 'outer' };

  function makeMarkdown(text, pos) { return { t: 'Markdown', text, pos }; }
  function makeText(value) { return { t: 'Text', value }; }
  function makeElement(name, attrs, children, origin, svg, pos, closed, endExclusive) {
    return {
      t: 'Element',
      name,
      attrs,
      children,
      origin: origin || 'TAG',
      svg: !!svg,
      pos: pos || 0,
      closed: closed !== false,
      endExclusive: endExclusive == null ? -1 : endExclusive,
    };
  }

  class Scanner {
    constructor(src, streaming, sourceOffset = 0, templates = new Set()) {
      this.src = src;
      this.streaming = streaming;
      this.sourceOffset = sourceOffset;
      this.templates = templates;
      this.pos = 0;
      this.end = src.length;
      this.complete = true;
      this.svgDepth = 0;
      this.frames = [];
      this.normalizedComponents = new Set();
      this.diagnostics = [];
    }

    parse() {
      const root = { kind: 'ROOT', name: '#root', inSvg: false };
      this.frames.push(root);
      const parsed = this.parseContent(root);
      this.frames.pop();
      let needsRetry = false;
      for (const c of this.normalizedComponents) {
        if (this.templates.has(c)) {
          needsRetry = true;
          break;
        }
      }
      if (needsRetry) {
        return new Scanner(this.src, this.streaming, this.sourceOffset, this.templates).parse();
      }
      return {
        children: this.coalesceNodes(parsed.items, true),
        diagnostics: this.diagnostics.slice(),
        complete: this.complete,
        streaming: this.streaming,
      };
    }

    report(severity, code, message, at) {
      this.diagnostics.push({ severity, code, message, pos: at });
    }

    hold(at) {
      this.end = at;
      this.pos = at;
      this.complete = false;
    }

    hasOuter(kind, name = null) {
      for (let i = this.frames.length - 2; i >= 0; i--) {
        const f = this.frames[i];
        if (f.kind === kind && (name == null || f.name === name)) return true;
      }
      return false;
    }

    tagName(raw) {
      if (this.svgDepth > 0) {
        return raw.toLowerCase() === 'svg' ? 'svg' : raw;
      }
      if (this.templates.has(raw)) return raw;
      const name = canonicalName(raw);
      if (name !== raw && isComponentName(raw)) this.normalizedComponents.add(raw);
      return name;
    }

    isTagName(name) {
      if (this.svgDepth > 0) {
        return SVG_TAGS.has(name) || SVG_ONLY_NAMES.has(name) || isComponentName(name) || BLOCKED_TAGS.has(name);
      }
      return isKnownTag(name);
    }

    looksLikeTag(name, after) {
      if (!/^[a-z][a-z0-9-]*$/.test(name)) return false;
      const rest = this.src.substring(after, Math.min(this.end, after + 400));
      if (/^\s*\/?>|^\s+[A-Za-z_:][\w:.-]*=[^<\n]*>/.test(rest)) return true;
      return /^(?:\s+[A-Za-z_:][\w:.-]*)+\s*>/.test(rest) &&
        this.src.indexOf('</' + name + '>', after) >= 0;
    }

    atLineStart(at) {
      return atLineStart(this.src, at);
    }

    parseContent(frame) {
      const items = [];
      if (this.frames.length > 80) {
        this.report('error', 'nesting-limit', 'Too many nested elements', this.pos);
        this.hold(this.pos);
        return { items, end: END_EOF };
      }
      let textBuf = '';
      let textStart = this.pos;
      const self = this;

      function flushText() {
        if (textBuf !== '') {
          if (frame.inSvg) items.push(makeText(self.decodeEntities(textBuf)));
          else items.push(makeMarkdown(textBuf, textStart));
          textBuf = '';
        }
        textStart = self.pos;
      }

      while (this.pos < this.end) {
        const ch = this.src[this.pos];
        if (!frame.inSvg && (ch === '$' || ch === '\\')) {
          const mathEnd = this.mathEndAt(this.pos);
          if (mathEnd != null) {
            if (textBuf === '') textStart = this.pos;
            textBuf += this.src.substring(this.pos, mathEnd);
            this.pos = mathEnd;
            continue;
          }
        }
        if (ch === '\\') {
          const next = this.pos + 1 < this.end ? this.src[this.pos + 1] : '\u0000';
          if (next === '{' || next === '}' || next === '<') {
            if (textBuf === '') textStart = this.pos;
            textBuf += next;
            this.pos += 2;
          } else {
            if (textBuf === '') textStart = this.pos;
            textBuf += ch;
            this.pos++;
          }
          continue;
        }
        if ((ch === '`' || ch === '~') && !frame.inSvg) {
          if (this.readCodeOrEmbeddedRikkaFence(ch, flushText, items, {
            appendText: (s) => { if (textBuf === '') textStart = this.pos; textBuf += s; },
            markStart: () => { if (textBuf === '') textStart = this.pos; },
            setPos: (p) => { this.pos = p; },
          })) continue;
        }
        if (ch === '<') {
          if (this.src.startsWith('<!--', this.pos)) {
            const close = this.src.indexOf('-->', this.pos + 4);
            if (close < 0 || close >= this.end) {
              if (this.streaming) this.hold(this.pos);
              else this.pos = this.end;
            } else {
              this.pos = close + 3;
            }
            continue;
          }
          if (this.pos + 1 < this.end && this.src[this.pos + 1] === '/') {
            const closing = matchAt(CLOSE_TAG_RE, this.src, this.pos);
            if (closing && this.pos + closing[0].length <= this.end) {
              const name = this.tagName(closing[1]);
              if (!this.isTagName(name) && !isKnownTag(name)) {
                if (textBuf === '') textStart = this.pos;
                textBuf += '<';
                this.pos++;
                continue;
              }
              if (frame.kind === 'ELEMENT' && frame.name === name) {
                this.pos += closing[0].length;
                flushText();
                return { items, end: END_CLOSE };
              }
              if (this.hasOuter('ELEMENT', name)) {
                flushText();
                return { items, end: END_OUTER };
              }
              if (!VOID_TAGS.has(name)) {
                this.report('warning', 'stray-close', '</' + name + '> has no matching opening tag', this.pos);
              }
              this.pos += closing[0].length;
              continue;
            }
            if (this.streaming && matchAt(PARTIAL_CLOSE_RE, this.src, this.pos)) {
              this.hold(this.pos);
              continue;
            }
            if (textBuf === '') textStart = this.pos;
            textBuf += '<';
            this.pos++;
            continue;
          }
          const named = matchAt(TAG_NAME_RE, this.src, this.pos + 1);
          if (!named) {
            if (this.streaming && this.pos === this.end - 1) this.hold(this.pos);
            else {
              if (textBuf === '') textStart = this.pos;
              textBuf += '<';
              this.pos++;
            }
            continue;
          }
          const rawName = named[0];
          const name = this.tagName(rawName);
          const after = this.pos + 1 + rawName.length;
          if (after >= this.end) {
            if (this.streaming) this.hold(this.pos);
            else {
              if (textBuf === '') textStart = this.pos;
              textBuf += '<';
              this.pos++;
            }
            continue;
          }
          const next = this.src[after];
          if (!frame.inSvg && LEGACY_LAYER1_TAGS.has(name.toLowerCase()) &&
            (isWhitespace(next) || next === '/' || next === '>')) {
            const blockEnd = this.legacyBlockEnd(name, after);
            if (blockEnd != null) {
              flushText();
              items.push({ t: 'LegacyBlock', source: this.src.substring(this.pos, blockEnd) });
              this.pos = blockEnd;
              continue;
            }
            if (this.streaming) {
              this.hold(this.pos);
              continue;
            }
          }
          if (!this.isTagName(name) || !(isWhitespace(next) || next === '/' || next === '>')) {
            if ((isWhitespace(next) || next === '/' || next === '>') && this.looksLikeTag(name, after)) {
              this.report('warning', 'unknown-tag', '<' + name + '> is not a tag the language has, so it is shown as text', this.pos);
            }
            if (textBuf === '') textStart = this.pos;
            textBuf += '<';
            this.pos++;
            continue;
          }
          const tagStart = this.pos;
          this.pos = after;
          const node = this.parseElement(name, tagStart);
          if (node != null) {
            flushText();
            items.push(node);
          }
          continue;
        }
        if (ch === '{') {
          const jsxComment = matchAt(JSX_COMMENT_RE, this.src, this.pos);
          if (jsxComment && this.pos + jsxComment[0].length <= this.end) {
            this.pos += jsxComment[0].length;
            continue;
          }
          const close = Expr.findClosingBrace(this.src, this.pos);
          if (close < 0 || close >= this.end) {
            const rest = this.src.substring(this.pos, this.end);
            if (this.streaming && rest.length < MAX_HELD_EXPR && !rest.includes('\n\n')) {
              this.hold(this.pos);
            } else {
              if (textBuf === '') textStart = this.pos;
              textBuf += '{';
              this.pos++;
            }
            continue;
          }
          const inner = this.src.substring(this.pos + 1, close).trim();
          const headMatch = /^[#:/@][a-z]*/.exec(inner);
          const head = headMatch ? headMatch[0] : null;
          if (head === '#if' || head === '#each') {
            const at = this.pos;
            this.pos = close + 1;
            const node = head === '#if'
              ? this.parseIf(inner.substring(3), at)
              : this.parseEach(inner.substring(5), at);
            if (node != null) {
              flushText();
              items.push(node);
            }
            continue;
          }
          if (head === ':else') {
            if (frame.kind === 'IF' || frame.kind === 'EACH') {
              const at = this.pos;
              this.pos = close + 1;
              flushText();
              return { items, end: { kind: 'else', header: inner.substring(5).trim(), pos: at } };
            }
            if (this.hasOuter('IF') || this.hasOuter('EACH')) {
              flushText();
              return { items, end: END_OUTER };
            }
            this.report('warning', 'stray-close', '{:else} outside of {#if} or {#each}', this.pos);
            this.pos = close + 1;
            continue;
          }
          if (head === '/if' || head === '/each') {
            const targetKind = head === '/if' ? 'IF' : 'EACH';
            if (frame.kind === targetKind) {
              this.pos = close + 1;
              flushText();
              return { items, end: END_CLOSE };
            }
            if (this.hasOuter(targetKind)) {
              flushText();
              return { items, end: END_OUTER };
            }
            this.report('warning', 'stray-close', '{' + head + '} has no matching {#' + head.slice(1) + '}', this.pos);
            this.pos = close + 1;
            continue;
          }
          if (head === '@const') {
            const at = this.pos;
            this.pos = close + 1;
            const node = this.parseConst(inner.substring(6), at);
            if (node != null) {
              flushText();
              items.push(node);
            }
            continue;
          }
          if (head != null && (head.startsWith('@') || head.startsWith('#'))) {
            this.report('error', 'unknown-block', '{' + head + '} is not supported', this.pos);
            this.pos = close + 1;
            continue;
          }
          try {
            const expr = Expr.parseExpression(inner);
            flushText();
            items.push({ t: 'ExprNode', expr, src: inner, pos: this.pos });
            this.pos = close + 1;
          } catch (e) {
            if (e instanceof ExprSyntaxError) {
              if (TAG_IN_EXPR_RE.test(inner)) {
                this.report('error', 'tags-in-expression', "Tags can't be written inside {\u2026}: use {#if}\u2026{/if} or {#each}\u2026{/each}", this.pos);
              } else if (CODE_IN_BRACES_RE.test(inner)) {
                this.report('error', 'bad-expression', e.message + ' in {' + this.clip(inner) + '}', this.pos);
              }
            }
            if (textBuf === '') textStart = this.pos;
            textBuf += '{';
            this.pos++;
          }
          continue;
        }
        if (textBuf === '') textStart = this.pos;
        textBuf += ch;
        this.pos++;
      }
      flushText();
      return { items, end: END_EOF };
    }

    mathEndAt(start) {
      let close;
      if (this.src.startsWith('\\(', start)) close = '\\)';
      else if (this.src.startsWith('\\[', start)) close = '\\]';
      else {
        if (this.src[start] !== '$' || (start > 0 && this.src[start - 1] === '\\')) return null;
        if (this.src.startsWith('$$', start)) close = '$$';
        else if (start + 1 >= this.end || isWhitespace(this.src[start + 1])) return null;
        else close = '$';
      }
      let i = start + close.length;
      let hasBackslash = false;
      while (i < this.end) {
        if (this.src.startsWith('</', i)) return null;
        if (this.src.startsWith(close, i) && i + close.length <= this.end) {
          if (close === '$' && (isWhitespace(this.src[i - 1]) || isDigit(this.src[i + 1]))) return null;
          return i + close.length;
        }
        if (close === '$' && this.src[i] === '\n') break;
        if (this.src[i] === '\\') {
          hasBackslash = true;
          i++;
        }
        i++;
      }
      if (this.streaming && i >= this.end) {
        if (close === '$' && isDigit(this.src[start + 1]) && !hasBackslash) return null;
        return this.end;
      }
      return null;
    }

    legacyBlockEnd(name, after) {
      const openEnd = this.src.indexOf('>', after);
      if (openEnd < after || openEnd >= this.end) return null;
      if (this.src[openEnd - 1] === '/') return openEnd + 1;
      const close = '</' + name + '>';
      const closeAt = indexOfIgnoreCase(this.src, close, openEnd + 1);
      if (name.toLowerCase() === 'link-card' || name.toLowerCase() === 'video-card') {
        if (closeAt < 0 || this.src.substring(openEnd + 1, closeAt).trim() !== '') return openEnd + 1;
      }
      const endPos = closeAt >= 0 ? closeAt + close.length : -1;
      return (closeAt >= 0 && endPos <= this.end) ? endPos : null;
    }

    readCodeOrEmbeddedRikkaFence(ch, flushText, items, textOps) {
      const start = this.pos;
      let run = start;
      while (run < this.end && this.src[run] === ch) run++;
      const len = run - start;
      if (len >= 3 && this.atLineStart(start)) {
        const nl = this.src.indexOf('\n', run);
        const info = (nl >= run && nl < this.end) ? this.src.substring(run, nl).trim().toLowerCase() : '';
        const closeRe = new RegExp('\\n[ \\t]*' + escapeRegex(ch) + '{' + len + ',}[ \\t]*(?=\\n|$)', 'g');
        closeRe.lastIndex = run;
        const closeMatch = closeRe.exec(this.src);
        let validClose = closeMatch && closeMatch.index + closeMatch[0].length <= this.end ? closeMatch : null;
        const fenceClosed = validClose != null;
        let bodyStart;
        if (nl >= run && nl < this.end) {
          // A fenced code block must have a newline terminating the info string; if none, body is empty.
          bodyStart = nl + 1;
        } else {
          bodyStart = this.end;
        }
        const bodyEnd = validClose ? validClose.index : this.end;
        const body = bodyEnd > bodyStart ? this.src.substring(bodyStart, bodyEnd) : '';
        this.pos = validClose ? validClose.index + validClose[0].length : this.end;
        const langWord = info.split(' ')[0];
        if (langWord === 'rikka-ui' || langWord === 'rikka-iui' || langWord === 'iui') {
          flushText();
          if (isLegacyHtmlWidget(body)) {
            items.push({ t: 'LegacyHtmlWidget', html: body, complete: fenceClosed || !this.streaming });
          } else if (body.trim() !== '') {
            const sub = new Scanner(body, this.streaming && !fenceClosed, this.sourceOffset + bodyStart, this.templates).parse();
            for (const c of sub.children) items.push(c);
            for (const d of sub.diagnostics) this.diagnostics.push(d);
          }
          return true;
        }
        textOps.appendText(this.src.substring(start, this.pos));
        return true;
      }
      if (ch === '`') {
        let i = run;
        while (i < this.end) {
          const next = this.src.indexOf('`', i);
          if (next < 0 || next >= this.end) break;
          let close = next;
          while (close < this.end && this.src[close] === '`') close++;
          if (this.src.substring(run, next).includes('\n\n')) break;
          if (close - next === len) {
            textOps.markStart();
            textOps.appendText(this.src.substring(start, close));
            this.pos = close;
            return true;
          }
          i = close;
        }
      }
      textOps.appendText(this.src.substring(start, run));
      this.pos = run;
      return true;
    }

    parseElement(name, start) {
      const parsed = this.parseAttrs(start);
      if (parsed == null) {
        if (this.streaming) this.hold(start);
        else {
          this.report('error', 'unclosed-tag', '<' + name + '> is never closed with ">"', start);
          this.pos = this.end;
        }
        return null;
      }
      const attrs = parsed.attrs;
      const selfClosing = parsed.selfClosing;
      if (name === 'define' && this.svgDepth === 0) {
        const nameAttr = attrs.find((a) => a.name === 'name');
        const template = (nameAttr && nameAttr.value.k === 'static') ? nameAttr.value.value : null;
        if (typeof template === 'string' && isComponentName(template)) this.templates.add(template);
      }
      if (BLOCKED_TAGS.has(name)) {
        this.report('warning', 'blocked-tag', '<' + name + '> is not allowed and was removed', start);
        if (!selfClosing) {
          const close = indexOfIgnoreCase(this.src, '</' + name, this.pos);
          const finish = close < 0 ? -1 : this.src.indexOf('>', close);
          if (finish < 0 || finish >= this.end) {
            if (this.streaming) this.complete = false;
            this.pos = this.end;
          } else {
            this.pos = finish + 1;
          }
        }
        return null;
      }
      if (name === 'artifact' && this.svgDepth === 0) {
        const idAttr = attrs.find((a) => a.name.toLowerCase() === 'id');
        const id = (idAttr && idAttr.value.k === 'static') ? String(idAttr.value.value == null ? '' : idAttr.value.value).trim() : '';
        if (!selfClosing) {
          let p = this.pos;
          while (p < this.end && isWhitespace(this.src[p])) p++;
          if (this.src.substring(p, p + 11).toLowerCase() === '</artifact>') {
            this.pos = p + 11;
          }
        }
        if (id !== '') return { t: 'ArtifactRef', id };
        return null;
      }
      const inSvg = name === 'svg' || this.svgDepth > 0;
      if (selfClosing || (VOID_TAGS.has(name) && !inSvg)) {
        return makeElement(name, attrs, [], 'TAG', inSvg, this.sourceOffset + start, true, this.sourceOffset + this.pos);
      }
      if (name === 'style' || (name === 'pre' && !inSvg)) {
        const close = indexOfIgnoreCase(this.src, '</' + name, this.pos);
        const finish = close < 0 ? -1 : this.src.indexOf('>', close);
        let closed;
        let rawBody;
        if (finish < 0 || finish >= this.end) {
          rawBody = this.src.substring(this.pos, this.end);
          closed = false;
          this.pos = this.end;
          if (!this.streaming) this.report('warning', 'unclosed-element', '<' + name + '> is never closed', start);
        } else {
          rawBody = this.src.substring(this.pos, close);
          closed = true;
          this.pos = finish + 1;
        }
        return makeElement(name, attrs, [makeText(rawBody)], 'TAG', inSvg, this.sourceOffset + start, closed, this.sourceOffset + this.pos);
      }
      if (name === 'svg') this.svgDepth++;
      const frame = { kind: 'ELEMENT', name, inSvg: this.svgDepth > 0 };
      this.frames.push(frame);
      const parsedContent = this.parseContent(frame);
      this.frames.pop();
      if (name === 'svg') this.svgDepth--;
      const closed = parsedContent.end.kind === 'close';
      if (!closed && !this.streaming) {
        this.report('warning', 'unclosed-element', '<' + name + '> is never closed', start);
      }
      return makeElement(
        name,
        attrs,
        this.coalesceNodes(parsedContent.items, false),
        'TAG',
        inSvg,
        this.sourceOffset + start,
        closed,
        this.sourceOffset + this.pos,
      );
    }

    parseAttrs(tagStart) {
      const attrs = [];
      while (true) {
        while (this.pos < this.end && isWhitespace(this.src[this.pos])) this.pos++;
        if (this.pos >= this.end) return null;
        const ch = this.src[this.pos];
        if (ch === '>') {
          this.pos++;
          return { attrs, selfClosing: false };
        }
        if (ch === '/') {
          if (this.pos + 1 < this.end && this.src[this.pos + 1] === '>') {
            this.pos += 2;
            return { attrs, selfClosing: true };
          }
          if (this.pos + 1 >= this.end) return null;
          this.pos++;
          continue;
        }
        if (ch === '{') {
          const close = Expr.findClosingBrace(this.src, this.pos);
          if (close < 0 || close >= this.end) return null;
          const inner = this.src.substring(this.pos + 1, close).trim();
          const at = this.pos;
          this.pos = close + 1;
          const isSpread = inner.startsWith('...');
          const expr = this.parseAttrExpr(isSpread ? inner.substring(3) : inner, at);
          if (expr == null) continue;
          if (isSpread) {
            attrs.push({ name: '...', value: { k: 'expr', expr, src: inner } });
          } else if (expr.t === 'Ident') {
            attrs.push({ name: expr.name, value: { k: 'expr', expr, src: inner } });
          } else {
            this.report('error', 'bad-expression', '{' + inner + '} needs an attribute name', at);
          }
          continue;
        }
        const named = matchAt(ATTR_NAME_RE, this.src, this.pos);
        if (!named || this.pos + named[0].length > this.end) {
          if (ch === '<') {
            this.report('error', 'unclosed-tag', 'Tag is missing its closing ">"', tagStart);
            return { attrs, selfClosing: false };
          }
          this.pos++;
          continue;
        }
        const attrName = named[0];
        this.pos += attrName.length;
        if (this.pos >= this.end) return null;
        if (this.src[this.pos] !== '=') {
          attrs.push({ name: attrName, value: { k: 'static', value: true } });
          continue;
        }
        this.pos++;
        if (this.pos >= this.end) return null;
        const first = this.src[this.pos];
        if (first === '"' || first === '\'') {
          const v = this.parseQuoted(first);
          if (v == null) return null;
          attrs.push({ name: attrName, value: v });
        } else if (first === '{') {
          const close = Expr.findClosingBrace(this.src, this.pos);
          if (close < 0 || close >= this.end) return null;
          const inner = this.src.substring(this.pos + 1, close);
          const at = this.pos;
          this.pos = close + 1;
          const expr = this.parseAttrExpr(inner, at);
          if (expr != null) attrs.push({ name: attrName, value: { k: 'expr', expr, src: inner.trim() } });
        } else {
          const bare = matchAt(UNQUOTED_VAL_RE, this.src, this.pos);
          if (!bare) continue;
          if (this.pos + bare[0].length >= this.end) return null;
          let value = bare[0];
          this.pos += value.length;
          if (value.endsWith('/') && this.pos < this.end && this.src[this.pos] === '>') {
            value = value.slice(0, -1);
            this.pos--;
          }
          attrs.push({ name: attrName, value: { k: 'static', value: this.decodeEntities(value) } });
        }
      }
    }

    parseAttrExpr(inner, at) {
      try {
        return Expr.parseProgram(inner);
      } catch (e) {
        if (e instanceof ExprSyntaxError) {
          this.report('error', 'bad-expression', e.message + ' in {' + inner.trim() + '}', at);
          return null;
        }
        throw e;
      }
    }

    quotedMathEndAt(start, quote) {
      let close;
      if (this.src.startsWith('\\(', start)) close = '\\)';
      else if (this.src.startsWith('\\[', start)) close = '\\]';
      else {
        if (this.src[start] !== '$' || (start > 0 && this.src[start - 1] === '\\')) return null;
        if (this.src.startsWith('$$', start)) close = '$$';
        else if (start + 1 >= this.end || isWhitespace(this.src[start + 1]) || this.src[start + 1] === quote) return null;
        else close = '$';
      }
      let i = start + close.length;
      while (i < this.end) {
        const ch = this.src[i];
        if (ch === quote) return null;
        if (ch === '\\') {
          if ((close === '\\)' || close === '\\]') && this.src.startsWith(close, i) && i + close.length <= this.end) {
            return this.src.substring(start + close.length, i).trim() !== '' ? i + close.length : null;
          }
          i += 2;
          continue;
        }
        if (this.src.startsWith(close, i) && i + close.length <= this.end) {
          if (close === '$') {
            const next = i + 1 < this.end ? this.src[i + 1] : null;
            if (isWhitespace(this.src[i - 1]) || (next != null && isDigit(next)) || next === '{') return null;
          }
          return this.src.substring(start + close.length, i).trim() !== '' ? i + close.length : null;
        }
        if (close === '$' && ch === '\n') return null;
        i++;
      }
      return null;
    }

    parseQuoted(quote) {
      const parts = [];
      let sb = '';
      let i = this.pos + 1;
      while (i < this.end) {
        const ch = this.src[i];
        if (ch === quote) {
          this.pos = i + 1;
          if (parts.length === 0) return { k: 'static', value: this.decodeEntities(sb) };
          if (sb !== '') parts.push({ k: 'lit', text: this.decodeEntities(sb) });
          return { k: 'template', parts };
        }
        if (ch === '$' || (ch === '\\' && i + 1 < this.end && (this.src[i + 1] === '(' || this.src[i + 1] === '['))) {
          const mathEnd = this.quotedMathEndAt(i, quote);
          if (mathEnd != null) {
            let k = i;
            while (k < mathEnd) {
              if (this.src[k] === '\\' && k + 1 < mathEnd && this.src[k + 1] === quote) {
                sb += quote;
                k += 2;
              } else {
                sb += this.src[k];
                k++;
              }
            }
            i = mathEnd;
            continue;
          }
        }
        if (ch === '\\' && i + 1 < this.end && (this.src[i + 1] === '{' || this.src[i + 1] === quote)) {
          sb += this.src[i + 1];
          i += 2;
          continue;
        }
        if (ch === '{') {
          const close = Expr.findClosingBrace(this.src, i);
          if (close > i && close < this.end) {
            try {
              const expr = Expr.parseExpression(this.src.substring(i + 1, close));
              if (sb !== '') {
                parts.push({ k: 'lit', text: this.decodeEntities(sb) });
                sb = '';
              }
              parts.push({ k: 'dyn', expr });
              i = close + 1;
              continue;
            } catch (_) {
              // keep literal brace
            }
          }
        }
        sb += ch;
        i++;
      }
      return null;
    }

    parseIf(header, start) {
      const branches = [];
      let test = this.parseCondExpr(header, start);
      let valid = test != null;
      while (true) {
        const frame = { kind: 'IF', name: '#if', inSvg: this.svgDepth > 0 };
        this.frames.push(frame);
        const parsed = this.parseContent(frame);
        this.frames.pop();
        if (valid) branches.push({ test, children: this.coalesceNodes(parsed.items, false) });
        if (parsed.end.kind !== 'else') {
          if (parsed.end.kind !== 'close' && !this.streaming) {
            this.report('warning', 'unclosed-element', '{#if} is never closed with {/if}', start);
          }
          break;
        }
        if (parsed.end.header === '') {
          test = null;
          valid = true;
        } else if (parsed.end.header.startsWith('if')) {
          test = this.parseCondExpr(parsed.end.header.substring(2), parsed.end.pos);
          valid = test != null;
        } else {
          this.report('error', 'unknown-block', 'Unknown block {:else ' + parsed.end.header + '}', parsed.end.pos);
          valid = false;
        }
      }
      return branches.length > 0 ? { t: 'IfNode', branches, pos: start } : null;
    }

    parseCondExpr(raw, at) {
      try {
        return Expr.parseExpression(raw);
      } catch (e) {
        if (e instanceof ExprSyntaxError) {
          this.report('error', 'bad-expression', e.message + ' in {#if ' + raw.trim() + '}', at);
          return null;
        }
        throw e;
      }
    }

    parseEach(header, start) {
      let parsed = null;
      try {
        parsed = Expr.parseEachHeader(header);
      } catch (e) {
        if (e instanceof ExprSyntaxError) {
          this.report('error', 'bad-expression', e.message + ' in {#each ' + header.trim() + '}', start);
        } else {
          throw e;
        }
      }
      let bodyChildren = [];
      let emptyChildren = null;
      let first = true;
      while (true) {
        const frame = { kind: 'EACH', name: '#each', inSvg: this.svgDepth > 0 };
        this.frames.push(frame);
        const parsedContent = this.parseContent(frame);
        this.frames.pop();
        const coalesced = this.coalesceNodes(parsedContent.items, false);
        if (first) bodyChildren = coalesced;
        else emptyChildren = coalesced;
        if (parsedContent.end.kind !== 'else') {
          if (parsedContent.end.kind !== 'close' && !this.streaming) {
            this.report('warning', 'unclosed-element', '{#each} is never closed with {/each}', start);
          }
          break;
        }
        first = false;
      }
      if (parsed == null) return null;
      return {
        t: 'EachNode',
        list: parsed.list,
        pattern: parsed.pattern,
        index: parsed.index,
        key: parsed.key,
        children: bodyChildren,
        empty: emptyChildren,
        pos: start,
      };
    }

    parseConst(body, start) {
      try {
        const parsed = Expr.parseProgram('const ' + body);
        if (parsed.t === 'LetStmt' && parsed.init != null) {
          return { t: 'ConstNode', pattern: parsed.pattern, expr: parsed.init, pos: start };
        }
        this.report('error', 'bad-expression', '{@const} needs a name and a value', start);
        return null;
      } catch (e) {
        if (e instanceof ExprSyntaxError) {
          this.report('error', 'bad-expression', e.message + ' in {@const ' + body.trim() + '}', start);
          return null;
        }
        throw e;
      }
    }

    coalesceNodes(items, isRoot) {
      const out = [];
      for (const item of items) {
        if (item.t === 'Markdown') {
          if (item.text.trim() === '') {
            if (!isRoot && !item.text.includes('\n') && out.length > 0) {
              out.push(makeText(' '));
            }
            continue;
          }
          out.push(item);
        } else {
          out.push(item);
        }
      }
      return out;
    }

    clip(s) {
      const flat = s.replace(/\s+/g, ' ').trim();
      return flat.length > 80 ? flat.slice(0, 77) + '\u2026' : flat;
    }

    decodeEntities(s) {
      if (!s.includes('&')) return s;
      return s
        .replace(/&amp;/g, '&')
        .replace(/&lt;/g, '<')
        .replace(/&gt;/g, '>')
        .replace(/&quot;/g, '"')
        .replace(/&#39;/g, '\'')
        .replace(/&apos;/g, '\'')
        .replace(/&nbsp;/g, ' ');
    }
  }

  function parse(source, streaming = false) {
    const prepared = prepare(source);
    return new Scanner(prepared.text, streaming).parse();
  }

  NS.Parser = { prepare, parse, locate };
  NS.FormatDetector = { isLegacyHtmlWidget, isDeclarativeRikkaUi };

  // ===================== Legacy RichContentParser =====================

  const QUICK_MARKER_REGEX = /```rikka-ui|<kpi-grid\b|<media-card\b|<gallery\b|<link-card\b|<video-card\b|<artifact\b|<citation\b/i;
  const CITATION_WRAPPER_REGEX = /<citation>\s*\(?(\[citation,[^\]]+]\([^)]+\))\)?\s*<\/citation>/gi;
  const FENCE_START_REGEX = /^(`{3,}|~{3,})([^\n]*)$/;
  const BLOCK_OPEN_REGEX = /^<(kpi-grid|media-card|gallery|link-card|video-card|artifact)\b([^>]*?)(\/?)>(.*)$/i;
  const INLINE_ARTIFACT_REGEX = /<artifact\b([^>]*?)(?:\/>|>\s*<\/artifact>)/gi;
  const KPI_ITEM_REGEX = /<kpi\b([^>]*?)\/?>/gi;
  const PHOTO_ITEM_REGEX = /<photo\b([^>]*?)\/?>/gi;
  const YT_ID_REGEX = /(?:youtu\.be\/|[?&]v=|\/embed\/|\/shorts\/)([\w-]{11})/;

  function hasRichBlocks(text) {
    return QUICK_MARKER_REGEX.test(text == null ? '' : String(text));
  }
  function decodeHtmlEntities(input) {
    return input.replace(/&quot;/g, '"').replace(/&#39;/g, '\'').replace(/&amp;/g, '&').replace(/&lt;/g, '<').replace(/&gt;/g, '>');
  }
  function parseAttrs(raw) {
    const result = {};
    const s = String(raw == null ? '' : raw).trim();
    let i = 0;
    const n = s.length;
    while (i < n) {
      while (i < n && /\s/.test(s[i])) i++;
      if (i >= n) break;
      const nameStart = i;
      while (i < n && /[A-Za-z0-9_-]/.test(s[i])) i++;
      if (i === nameStart) {
        i++;
        continue;
      }
      const key = s.substring(nameStart, i).toLowerCase();
      while (i < n && /\s/.test(s[i])) i++;
      if (i >= n || s[i] !== '=') {
        result[key] = 'true';
        continue;
      }
      i++;
      while (i < n && /\s/.test(s[i])) i++;
      if (i >= n) break;
      const quote = s[i];
      if (quote === '"' || quote === '\'') {
        i++;
        const valStart = i;
        let endIdx = -1;
        let scan = i;
        while (scan < n) {
          if (s[scan] === quote) {
            const after = scan + 1;
            if (after >= n || /\s/.test(s[after]) || s[after] === '/' || s[after] === '>') {
              const rest = s.substring(after).trimStart();
              if (rest === '' || rest.startsWith('/') || rest.startsWith('>') ||
                /^[a-zA-Z_][\w-]*\s*=/.test(rest)) {
                endIdx = scan;
                break;
              }
            }
          }
          scan++;
        }
        if (endIdx < 0) {
          const q = s.indexOf(quote, valStart);
          endIdx = q >= 0 ? q : n;
        }
        result[key] = decodeHtmlEntities(s.substring(valStart, endIdx).trim());
        i = Math.min(n, endIdx + 1);
      } else {
        const valStart = i;
        while (i < n && !/\s/.test(s[i]) && s[i] !== '>') i++;
        result[key] = decodeHtmlEntities(s.substring(valStart, i).trim());
      }
    }
    return result;
  }
  function normalizeExternalUrl(raw) {
    const trimmed = raw == null ? '' : String(raw).trim();
    if (trimmed === '') return '';
    const lower = trimmed.toLowerCase();
    if (!lower.startsWith('https://') && !lower.startsWith('http://')) return '';
    if (lower.includes('hdslb.com')) {
      return trimmed.replace(/@\d+w_\d+h(?:_1c)?\.[a-z]+$/i, '@672w_378h_1c.webp');
    }
    return trimmed;
  }
  function extractDomain(url) {
    return NS.DataBridge.extractDomain(url);
  }
  function resolveVideoThumb(url, thumb) {
    const explicit = normalizeExternalUrl(thumb);
    if (explicit !== '') return explicit;
    const m = YT_ID_REGEX.exec(url || '');
    if (m) return 'https://i.ytimg.com/vi/' + m[1] + '/hqdefault.jpg';
    return '';
  }
  function parseKpiGrid(inner) {
    const items = [];
    let m;
    KPI_ITEM_REGEX.lastIndex = 0;
    while ((m = KPI_ITEM_REGEX.exec(inner)) != null) {
      const a = parseAttrs(m[1]);
      const label = a.label || '';
      const value = a.value || '';
      if (label === '' && value === '') continue;
      items.push({ label, value, sub: a.sub || '' });
    }
    return items.length ? { t: 'KpiGrid', items } : null;
  }
  function parseGallery(inner) {
    const photos = [];
    let m;
    PHOTO_ITEM_REGEX.lastIndex = 0;
    while ((m = PHOTO_ITEM_REGEX.exec(inner)) != null) {
      const a = parseAttrs(m[1]);
      const src = normalizeExternalUrl(a.src != null ? a.src : a.img);
      const query = a.query || '';
      if (src === '' && query === '') continue;
      photos.push({
        src,
        query,
        caption: a.caption != null ? a.caption : (a.title || ''),
        source: a.source || extractDomain(src),
      });
    }
    return photos.length ? { t: 'Gallery', photos } : null;
  }
  function buildMediaCard(attrs, body) {
    const title = attrs.title || '';
    const subtitle = attrs.subtitle || '';
    const img = normalizeExternalUrl(attrs.img != null ? attrs.img : attrs.src);
    const query = attrs.query || '';
    const href = normalizeExternalUrl(attrs.href != null ? attrs.href : attrs.url);
    const source = attrs.source || extractDomain(href);
    const ratio = attrs.ratio || '4:3';
    if (title === '' && body.trim() === '' && img === '') return null;
    return { t: 'MediaCard', img, query, ratio, title, subtitle, href, source, body };
  }
  function buildLinkCard(attrs) {
    const url = normalizeExternalUrl(attrs.url != null ? attrs.url : attrs.href);
    if (url === '') return null;
    return {
      t: 'LinkCard',
      url,
      title: attrs.title || extractDomain(url),
      desc: attrs.desc != null ? attrs.desc : (attrs.description || ''),
      img: normalizeExternalUrl(attrs.img != null ? attrs.img : attrs.thumb),
    };
  }
  function buildVideoCard(attrs) {
    const url = normalizeExternalUrl(attrs.url != null ? attrs.url : attrs.href);
    if (url === '') return null;
    return {
      t: 'VideoCard',
      url,
      title: attrs.title || extractDomain(url),
      source: attrs.source || extractDomain(url),
      thumb: resolveVideoThumb(url, attrs.thumb != null ? attrs.thumb : attrs.img),
    };
  }
  function buildArtifactRef(attrs) {
    const id = (attrs.id || '').trim();
    return id === '' ? null : { t: 'ArtifactRef', id };
  }

  function parseRich(rawInput, streaming = false) {
    let cleaned = rawInput == null ? '' : String(rawInput);
    if (/<citation/i.test(cleaned)) cleaned = cleaned.replace(CITATION_WRAPPER_REGEX, '$1');
    if (!hasRichBlocks(cleaned)) {
      return cleaned === '' ? [] : [{ t: 'Markdown', text: cleaned }];
    }
    const lines = cleaned.split('\n');
    const blocks = [];
    let mdBuf = '';
    function flushMarkdown() {
      if (mdBuf.trim() !== '') blocks.push({ t: 'Markdown', text: mdBuf.replace(/^\n+|\n+$/g, '') });
      mdBuf = '';
    }
    function findInlineCodeSpans(line) {
      const spans = [];
      let i = 0;
      const n = line.length;
      while (i < n) {
        if (line[i] !== '`') {
          i++;
          continue;
        }
        const openStart = i;
        while (i < n && line[i] === '`') i++;
        const tickCount = i - openStart;
        let j = i;
        let foundClose = -1;
        while (j < n) {
          if (line[j] === '`') {
            const runStart = j;
            while (j < n && line[j] === '`') j++;
            if (j - runStart === tickCount) {
              foundClose = j - 1;
              break;
            }
          } else {
            j++;
          }
        }
        if (foundClose >= 0) {
          spans.push([openStart, foundClose]);
          i = foundClose + 1;
        }
      }
      return spans;
    }
    function appendLineWithInlineArtifacts(rawLine) {
      if (!/artifact/i.test(rawLine)) {
        mdBuf += rawLine + '\n';
        return;
      }
      const codeSpans = findInlineCodeSpans(rawLine);
      const matches = [];
      INLINE_ARTIFACT_REGEX.lastIndex = 0;
      let m;
      while ((m = INLINE_ARTIFACT_REGEX.exec(rawLine)) != null) {
        const start = m.index;
        if (codeSpans.some(([a, b]) => start >= a && start <= b)) continue;
        matches.push(m);
      }
      if (matches.length === 0) {
        mdBuf += rawLine + '\n';
        return;
      }
      let cursor = 0;
      let emitted = false;
      for (const match of matches) {
        const artifact = buildArtifactRef(parseAttrs(match[1]));
        if (!artifact) continue;
        const before = rawLine.substring(cursor, match.index);
        if (before.trim() !== '') mdBuf += before.replace(/\s+$/, '') + '\n';
        flushMarkdown();
        blocks.push(artifact);
        emitted = true;
        cursor = match.index + match[0].length;
      }
      if (!emitted) {
        mdBuf += rawLine + '\n';
        return;
      }
      const after = rawLine.substring(cursor);
      if (after.trim() !== '') mdBuf += after.replace(/^\s+/, '') + '\n';
    }

    let idx = 0;
    function insertRemaining(remaining) {
      const text = (remaining == null ? '' : String(remaining)).replace(/\r$/, '');
      if (text.trim() === '') return;
      // Preserve suffix whitespace for Markdown (indented code/lists and two-space hard breaks).
      lines.splice(idx, 0, text);
    }
    while (idx < lines.length) {
      const line = lines[idx];
      const trimmed = line.trim();
      const blockLine = line.trimStart().replace(/\r$/, '');
      const fenceMatch = FENCE_START_REGEX.exec(trimmed);
      if (fenceMatch) {
        const fenceChars = fenceMatch[1];
        const fenceChar = fenceChars[0];
        const fenceLen = fenceChars.length;
        const info = (fenceMatch[2] || '').trim().toLowerCase();
        if (info === 'rikka-ui' || info.startsWith('rikka-ui ')) {
          flushMarkdown();
          let widgetBuf = '';
          let closed = false;
          idx++;
          while (idx < lines.length) {
            const cur = lines[idx];
            const curTrim = cur.trim();
            if (curTrim.length >= fenceLen && Array.from(curTrim).every((c) => c === fenceChar)) {
              closed = true;
              idx++;
              break;
            }
            if (widgetBuf !== '') widgetBuf += '\n';
            widgetBuf += cur;
            idx++;
          }
          blocks.push({ t: 'Widget', html: widgetBuf, complete: closed || !streaming });
          continue;
        } else {
          mdBuf += line + '\n';
          idx++;
          while (idx < lines.length) {
            const cur = lines[idx];
            mdBuf += cur + '\n';
            const curTrim = cur.trim();
            idx++;
            if (curTrim.length >= fenceLen && Array.from(curTrim).every((c) => c === fenceChar)) break;
          }
          continue;
        }
      }
      const openMatch = BLOCK_OPEN_REGEX.exec(blockLine);
      if (openMatch) {
        const tag = openMatch[1].toLowerCase();
        const rawAttrs = openMatch[2] || '';
        const selfClosing = openMatch[3] === '/';
        const tail = openMatch[4] || '';
        const attrs = parseAttrs(rawAttrs);
        if (selfClosing || tag === 'link-card' || tag === 'video-card' || tag === 'artifact') {
          const closingTag = '</' + tag + '>';
          const closePos = tail.toLowerCase().indexOf(closingTag);
          const hasInlineClose = closePos >= 0;
          let extraIdx = idx + 1;
          let remaining = selfClosing ? tail : (hasInlineClose ? tail.substring(closePos + closingTag.length) : '');
          if (!selfClosing && !hasInlineClose && (tag === 'link-card' || tag === 'video-card' || tag === 'artifact')) {
            let probeIdx = extraIdx;
            if (tag === 'artifact') {
              while (probeIdx < lines.length && lines[probeIdx].trim() === '') probeIdx++;
            }
            if (probeIdx < lines.length) {
              const probeTrimmed = lines[probeIdx].trimStart();
              if (probeTrimmed.toLowerCase().startsWith(closingTag)) {
                remaining = probeTrimmed.substring(closingTag.length);
                extraIdx = probeIdx + 1;
              }
            }
          }
          let block = null;
          if (tag === 'link-card') block = buildLinkCard(attrs);
          else if (tag === 'video-card') block = buildVideoCard(attrs);
          else if (tag === 'artifact') block = buildArtifactRef(attrs);
          if (block != null) {
            flushMarkdown();
            blocks.push(block);
            idx = extraIdx;
            insertRemaining(remaining);
            continue;
          }
        } else {
          const closeToken = '</' + tag + '>';
          const closePosInline = tail.toLowerCase().indexOf(closeToken);
          let innerBuf = '';
          let remaining = '';
          let closed = false;
          let nextIdx = idx + 1;
          if (closePosInline >= 0) {
            innerBuf += tail.substring(0, closePosInline);
            remaining = tail.substring(closePosInline + closeToken.length);
            closed = true;
          } else {
            if (tail !== '') innerBuf += tail + '\n';
            while (nextIdx < lines.length) {
              const cur = lines[nextIdx];
              const pos = cur.toLowerCase().indexOf(closeToken);
              if (pos >= 0) {
                innerBuf += cur.substring(0, pos);
                remaining = cur.substring(pos + closeToken.length);
                closed = true;
                nextIdx++;
                break;
              }
              innerBuf += cur + '\n';
              nextIdx++;
            }
          }
          if (!closed && streaming) {
            idx = nextIdx;
            continue;
          }
          const inner = innerBuf.trim();
          let parsedBlock = null;
          if (tag === 'kpi-grid') parsedBlock = parseKpiGrid(inner);
          else if (tag === 'gallery') parsedBlock = parseGallery(inner);
          else if (tag === 'media-card') parsedBlock = buildMediaCard(attrs, inner);
          if (parsedBlock != null) {
            flushMarkdown();
            blocks.push(parsedBlock);
            idx = nextIdx;
            insertRemaining(remaining);
            continue;
          }
        }
      }
      appendLineWithInlineArtifacts(line);
      idx++;
    }
    flushMarkdown();
    return blocks;
  }

  NS.RichContent = {
    hasRichBlocks,
    parse: parseRich,
    parseAttrs,
    normalizeExternalUrl,
    extractDomain,
    resolveVideoThumb,
  };

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = NS;
  }
})(typeof globalThis !== 'undefined' ? globalThis : this);
