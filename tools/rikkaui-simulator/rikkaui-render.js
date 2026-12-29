/* RikkaUI offline simulator — browser DOM renderer.
 * Simulates the Jetpack Compose renderer (RikkaUiRenderer.kt / ComponentsV2 / Charts / Diagrams /
 * Plot / Media / SvgCanvas / RichBlocks) using pure DOM + inline SVG. Zero network dependencies.
 */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const Expr = NS.Expr;
  const Parser = NS.Parser;
  const Checker = NS.Checker;
  const Tags = NS.Tags;
  const Icons = NS.Icons;
  const DataBridge = NS.DataBridge;
  const NumberRange = NS.NumberRange;
  const Ordering = NS.Ordering;
  const Diagrams = NS.Diagrams;
  const RichContent = NS.RichContent;
  const SurfaceMod = NS.Surface;
  const SVG_NS = 'http://www.w3.org/2000/svg';

  let uidCounter = 0;
  function nextUid() {
    uidCounter++;
    return 'rk' + uidCounter;
  }

  const PALETTES = {
    light: {
      background: '#f4f7fb',
      surface: '#ffffff',
      surfaceContainerHigh: '#eef2f8',
      surfaceContainerLow: '#f8fafd',
      surfaceContainerHighest: '#e6ecf5',
      onSurface: '#141923',
      onSurfaceVariant: '#5b6472',
      outlineVariant: '#cbd5e1',
      primary: '#2563eb',
      onPrimary: '#ffffff',
      tertiary: '#0ea5e9',
      secondary: '#64748b',
      foreground: '#141923',
      muted: '#eef2f7',
      mutedForeground: '#5b6472',
      border: 'rgba(100,116,139,0.34)',
      accent: '#2563eb',
      success: '#116334',
      warning: '#b45309',
      danger: '#a51d2d',
      info: '#0369a1',
      chartColors: ['#2563eb', '#0f766e', '#b45309', '#6d28d9', '#be123c', '#475569'],
      dark: false,
    },
    dark: {
      background: '#0b1020',
      surface: '#151c2c',
      surfaceContainerHigh: '#1c2437',
      surfaceContainerLow: '#12192a',
      surfaceContainerHighest: '#242e44',
      onSurface: '#e8edf7',
      onSurfaceVariant: '#9aa6bb',
      outlineVariant: '#3a465e',
      primary: '#5b9bff',
      onPrimary: '#081221',
      tertiary: '#38bdf8',
      secondary: '#94a3b8',
      foreground: '#e8edf7',
      muted: '#1b2437',
      mutedForeground: '#9aa6bb',
      border: 'rgba(226,232,240,0.20)',
      accent: '#5b9bff',
      success: '#34d399',
      warning: '#fbbf24',
      danger: '#f87171',
      info: '#38bdf8',
      chartColors: ['#60a5fa', '#34d399', '#fbbf24', '#a78bfa', '#fb7185', '#94a3b8'],
      dark: true,
    },
  };

  // ===================== Small helpers =====================

  function h(tag, cls, style, text) {
    const el = document.createElement(tag);
    if (cls) el.className = cls;
    if (style) setStyle(el, style);
    if (text != null) el.textContent = text;
    return el;
  }
  function setStyle(el, style) {
    for (const k of Object.keys(style)) {
      const v = style[k];
      if (v == null || v === '') continue;
      try {
        el.style[k] = v;
      } catch (_) {
        // ignore unsupported style
      }
    }
  }
  function svgEl(tag, attrs) {
    const el = document.createElementNS(SVG_NS, tag);
    if (attrs) {
      for (const k of Object.keys(attrs)) {
        const v = attrs[k];
        if (v == null) continue;
        if (typeof v === 'number' && !Number.isFinite(v)) continue;
        el.setAttribute(k, String(v));
      }
    }
    return el;
  }
  function svgText(x, y, text, attrs) {
    const el = svgEl('text', Object.assign({ x, y }, attrs || {}));
    el.textContent = text == null ? '' : String(text);
    return el;
  }
  function px(v) {
    return (Math.round(v * 100) / 100) + 'px';
  }
  function clamp(v, lo, hi) {
    return Math.max(lo, Math.min(hi, v));
  }
  function finiteOr(v, fallback) {
    return typeof v === 'number' && Number.isFinite(v) ? v : fallback;
  }
  function parseCssColor(raw) {
    if (raw == null) return null;
    let s = String(raw).trim().toLowerCase();
    if (s === '') return null;
    if (s === 'transparent') return { r: 0, g: 0, b: 0, a: 0 };
    if (s.startsWith('#')) {
      const hex = s.slice(1);
      if (hex.length === 3) {
        const r = parseInt(hex[0] + hex[0], 16);
        const g = parseInt(hex[1] + hex[1], 16);
        const b = parseInt(hex[2] + hex[2], 16);
        if ([r, g, b].every(Number.isFinite)) return { r, g, b, a: 1 };
      } else if (hex.length === 6) {
        const r = parseInt(hex.slice(0, 2), 16);
        const g = parseInt(hex.slice(2, 4), 16);
        const b = parseInt(hex.slice(4, 6), 16);
        if ([r, g, b].every(Number.isFinite)) return { r, g, b, a: 1 };
      } else if (hex.length === 8) {
        const r = parseInt(hex.slice(0, 2), 16);
        const g = parseInt(hex.slice(2, 4), 16);
        const b = parseInt(hex.slice(4, 6), 16);
        const a = parseInt(hex.slice(6, 8), 16) / 255;
        if ([r, g, b, a].every(Number.isFinite)) return { r, g, b, a };
      }
      return null;
    }
    const m = /^rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([0-9.]+))?\s*\)$/.exec(s);
    if (m) {
      const r = clamp(parseInt(m[1], 10), 0, 255);
      const g = clamp(parseInt(m[2], 10), 0, 255);
      const b = clamp(parseInt(m[3], 10), 0, 255);
      const a = m[4] != null ? clamp(parseFloat(m[4]), 0, 1) : 1;
      return { r, g, b, a };
    }
    return null;
  }
  function cssColor(c) {
    if (c == null) return 'transparent';
    const a = Math.round(clamp(c.a, 0, 1) * 1000) / 1000;
    return 'rgba(' + Math.round(c.r) + ',' + Math.round(c.g) + ',' + Math.round(c.b) + ',' + a + ')';
  }
  function withAlpha(raw, factor) {
    const c = parseCssColor(raw);
    if (!c) return raw;
    c.a = clamp(c.a * factor, 0, 1);
    return cssColor(c);
  }
  function resolveSvgColor(raw, palette) {
    const s = raw == null ? '' : String(raw).trim().toLowerCase();
    if (s === '' || s === 'none') return null;
    if (s === 'transparent') return 'rgba(0,0,0,0)';
    const map = {
      background: palette.background,
      surface: palette.surface,
      foreground: palette.foreground, ink: palette.foreground, currentcolor: palette.foreground,
      muted: palette.muted,
      'muted-foreground': palette.mutedForeground, subtle: palette.mutedForeground,
      border: palette.border,
      primary: palette.primary, accent: palette.accent,
      success: palette.success, ok: palette.success,
      warning: palette.warning, warn: palette.warning,
      danger: palette.danger, err: palette.danger, error: palette.danger,
      info: palette.info,
      'chart-1': palette.chartColors[0] || palette.accent,
      chart1: palette.chartColors[0] || palette.accent,
      'chart-2': palette.chartColors[1] || palette.success,
      chart2: palette.chartColors[1] || palette.success,
      'chart-3': palette.chartColors[2] || palette.warning,
      chart3: palette.chartColors[2] || palette.warning,
      'chart-4': palette.chartColors[3] || palette.info,
      chart4: palette.chartColors[3] || palette.info,
      'chart-5': palette.chartColors[4] || palette.danger,
      chart5: palette.chartColors[4] || palette.danger,
      'chart-6': palette.chartColors[5] || palette.primary,
      chart6: palette.chartColors[5] || palette.primary,
      white: '#ffffff', black: '#000000',
      red: '#ef4444', green: '#22c55e', blue: '#3b82f6', yellow: '#facc15', gold: '#facc15',
      orange: '#f97316', amber: '#f59e0b', cyan: '#06b6d4', teal: '#14b8a6',
      purple: '#8b5cf6', violet: '#8b5cf6', pink: '#ec4899', gray: '#94a3b8', grey: '#94a3b8',
    };
    if (Object.prototype.hasOwnProperty.call(map, s)) return map[s];
    const parsed = parseCssColor(s);
    if (parsed) return cssColor(parsed);
    return null;
  }
  function spacingDp(v, defaultDp) {
    const raw = v == null ? '' : String(v).trim().toLowerCase();
    if (raw === '') return defaultDp;
    if (raw === '0' || raw === 'none') return 0;
    if (raw === 'xs' || raw === '1') return 4;
    if (raw === 'sm' || raw === '2') return 8;
    if (raw === 'md' || raw === '3') return 12;
    if (raw === 'lg' || raw === '4') return 16;
    if (raw === 'xl' || raw === '5') return 20;
    if (raw === '2xl' || raw === '6') return 24;
    if (/^-?\d+(?:\.\d+)?$/.test(raw)) return clamp(parseFloat(raw) * 4, 0, 36);
    return defaultDp;
  }
  function radiusDp(v, defaultDp) {
    const raw = v == null ? '' : String(v).trim().toLowerCase();
    if (raw === '') return defaultDp;
    if (raw === 'none' || raw === '0') return 0;
    if (raw === 'sm') return 8;
    if (raw === 'md') return 12;
    if (raw === 'lg') return 16;
    if (raw === 'xl') return 20;
    if (raw === 'full') return 999;
    return defaultDp;
  }
  function toneColor(tone, palette, fallback) {
    const raw = tone == null ? '' : String(tone).trim().toLowerCase();
    if (raw === '') return fallback;
    if (raw === 'accent' || raw === 'primary') return palette.accent;
    if (raw === 'success' || raw === 'ok') return palette.success;
    if (raw === 'warning' || raw === 'warn') return palette.warning;
    if (raw === 'danger' || raw === 'err' || raw === 'error') return palette.danger;
    if (raw === 'info') return palette.info;
    if (['muted', 'muted-foreground', 'subtle', 'neutral'].includes(raw)) return palette.mutedForeground;
    if (raw === 'foreground' || raw === 'default') return palette.foreground;
    return resolveSvgColor(String(tone), palette) || fallback;
  }
  function parseFontWeight(raw, defaultWeight) {
    const v = raw == null ? '' : String(raw).trim().toLowerCase();
    if (['regular', 'normal', '400'].includes(v)) return '400';
    if (['medium', '500'].includes(v)) return '500';
    if (['semibold', '600'].includes(v)) return '600';
    if (['bold', '700'].includes(v)) return '700';
    return defaultWeight;
  }
  function luminance(hex) {
    const c = parseCssColor(hex);
    if (!c) return 0.5;
    function lin(v) {
      const s = v / 255;
      return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
    }
    return 0.2126 * lin(c.r) + 0.7152 * lin(c.g) + 0.0722 * lin(c.b);
  }
  function contrastRatio(a, b) {
    const la = luminance(a);
    const lb = luminance(b);
    const lighter = Math.max(la, lb);
    const darker = Math.min(la, lb);
    return (lighter + 0.05) / (darker + 0.05);
  }
  function bestTextOn(bg, palette) {
    const candidates = ['#ffffff', '#081221'];
    let best = candidates[0];
    let bestRatio = -1;
    for (const c of candidates) {
      const r = contrastRatio(c, bg);
      if (r > bestRatio) {
        best = c;
        bestRatio = r;
      }
    }
    return best;
  }
  function scaledFont(sp, ctx) {
    return sp * clamp(ctx && ctx.fontScale ? ctx.fontScale : 1, 0.8, 1.8);
  }
  function normalizeExternalUrl(raw) {
    return DataBridge.normalizeExternalUrl(raw);
  }

  function isTextualFlowNode(node) {
    return node.t === 'Markdown' || node.t === 'Text' || node.t === 'ExprNode';
  }
  function isInlineTagNode(node) {
    return node.t === 'Element' && !node.svg && Tags.INLINE_TAGS.has(node.name);
  }
  function isInlineCompatibleNode(node) {
    return isTextualFlowNode(node) || isInlineTagNode(node);
  }
  const BLOCK_MARKDOWN_LINE_REGEX = /^(?:\s*#{1,6}\s|\s*[-*+]\s|\s*\d+\.\s|\s*>\s|\s*```|\s*~~~|\s*\|)/;
  function hasBlockMarkdownStructure(text) {
    if (text.includes('\n\n') || text.replace(/[ \t]+$/, '').endsWith('\n') || text.replace(/^[ \t]+/, '').startsWith('\n')) return true;
    return text.split('\n').some((line) => BLOCK_MARKDOWN_LINE_REGEX.test(line));
  }

  // ===================== Markdown / Math =====================

  const TEX_SYMBOLS = {
    times: '×', cdot: '·', div: '÷', pm: '±', mp: '∓', le: '≤', leq: '≤', ge: '≥', geq: '≥',
    ne: '≠', neq: '≠', approx: '≈', equiv: '≡', lt: '<', gt: '>',
    pi: 'π', Pi: 'Π', alpha: 'α', beta: 'β', gamma: 'γ', Gamma: 'Γ', delta: 'δ', Delta: 'Δ', theta: 'θ', Theta: 'Θ',
    lambda: 'λ', Lambda: 'Λ', mu: 'μ', sigma: 'σ', Sigma: 'Σ', omega: 'ω', Omega: 'Ω', phi: 'φ', varphi: 'φ', Phi: 'Φ',
    psi: 'ψ', Psi: 'Ψ', rho: 'ρ', tau: 'τ', nu: 'ν', xi: 'ξ', zeta: 'ζ', eta: 'η', epsilon: 'ε',
    varepsilon: 'ε', iota: 'ι', kappa: 'κ', chi: 'χ',
    infty: '∞', to: '→', rightarrow: '→', leftarrow: '←', leftrightarrow: '↔',
    Rightarrow: '⇒', Leftarrow: '⇐', mapsto: '↦',
    sum: '∑', prod: '∏', int: '∫', partial: '∂', nabla: '∇',
    in: '∈', notin: '∉', subset: '⊂', subseteq: '⊆', cup: '∪', cap: '∩',
    forall: '∀', exists: '∃',
    ldots: '…', cdots: '⋯', dots: '…', degree: '°', circ: '∘', prime: '′',
    left: '', right: '', quad: ' ', qquad: '  ', space: ' ',
    sin: 'sin', cos: 'cos', tan: 'tan', log: 'log', ln: 'ln', lim: 'lim',
    max: 'max', min: 'min', exp: 'exp',
  };

  function readTexGroup(src, pos) {
    if (src[pos] !== '{') return null;
    let depth = 0;
    for (let i = pos; i < src.length; i++) {
      if (src[i] === '\\') { i++; continue; }
      if (src[i] === '{') depth++;
      else if (src[i] === '}') {
        depth--;
        if (depth === 0) return { content: src.slice(pos + 1, i), end: i + 1 };
      }
    }
    return null;
  }

  function parseTexInto(parent, src) {
    const s = src == null ? '' : String(src);
    const n = s.length;
    let i = 0;
    while (i < n) {
      const ch = s[i];
      if (ch === '\\') {
        let j = i + 1;
        if (j >= n) break;
        if (!/[a-zA-Z]/.test(s[j])) {
          const esc = s[j];
          const map = { '{': '{', '}': '}', '_': '_', '%': '%', '$': '$', '#': '#', '&': '&', '\\': ' ' };
          parent.appendChild(document.createTextNode(Object.prototype.hasOwnProperty.call(map, esc) ? map[esc] : esc));
          i = j + 1;
          continue;
        }
        while (j < n && /[a-zA-Z]/.test(s[j])) j++;
        const cmd = s.slice(i + 1, j);
        if (cmd === 'frac') {
          const g1 = readTexGroup(s, j);
          const g2 = g1 ? readTexGroup(s, g1.end) : null;
          if (g1 && g2) {
            const frac = h('span', 'rk-math-frac');
            const num = h('span', 'rk-math-num');
            parseTexInto(num, g1.content);
            const den = h('span', 'rk-math-den');
            parseTexInto(den, g2.content);
            frac.appendChild(num);
            frac.appendChild(den);
            parent.appendChild(frac);
            i = g2.end;
            continue;
          }
        } else if (cmd === 'sqrt') {
          const g = readTexGroup(s, j);
          if (g) {
            const sq = h('span', 'rk-math-sqrt');
            sq.appendChild(h('span', 'rk-math-sqrt-sign', null, '√'));
            const rad = h('span', 'rk-math-rad');
            parseTexInto(rad, g.content);
            sq.appendChild(rad);
            parent.appendChild(sq);
            i = g.end;
            continue;
          }
        } else if (cmd === 'text' || cmd === 'mathrm' || cmd === 'mathbf' || cmd === 'operatorname') {
          const g = readTexGroup(s, j);
          if (g) {
            const span = h('span', cmd === 'text' ? 'rk-math-text' : 'rk-math-roman', null, g.content);
            parent.appendChild(span);
            i = g.end;
            continue;
          }
        } else if (Object.prototype.hasOwnProperty.call(TEX_SYMBOLS, cmd)) {
          const sym = TEX_SYMBOLS[cmd];
          if (sym !== '') {
            const isOp = /^(sin|cos|tan|log|ln|lim|max|min|exp)$/.test(cmd);
            const prevCh = i > 0 ? s[i - 1] : '';
            const padL = isOp && /[a-zA-Z0-9)]/.test(prevCh) ? ' ' : '';
            parent.appendChild(document.createTextNode(padL + sym));
          }
          i = j;
          continue;
        } else {
          parent.appendChild(document.createTextNode(cmd));
          i = j;
          continue;
        }
        parent.appendChild(document.createTextNode(cmd));
        i = j;
        continue;
      }
      if (ch === '^' || ch === '_') {
        const tag = ch === '^' ? 'sup' : 'sub';
        let j = i + 1;
        let content = '';
        if (s[j] === '{') {
          const g = readTexGroup(s, j);
          if (g) { content = g.content; j = g.end; }
        } else if (j < n) {
          content = s[j];
          j++;
        }
        const el = document.createElement(tag);
        parseTexInto(el, content);
        parent.appendChild(el);
        i = j;
        continue;
      }
      if (ch === '{') {
        const g = readTexGroup(s, i);
        if (g) { parseTexInto(parent, g.content); i = g.end; continue; }
      }
      if (ch === '}') { i++; continue; }
      if (ch === '~') { parent.appendChild(document.createTextNode(' ')); i++; continue; }
      let j = i + 1;
      while (j < n && !['\\', '^', '_', '{', '}', '~'].includes(s[j])) j++;
      parent.appendChild(document.createTextNode(s.slice(i, j)));
      i = j;
    }
  }

  function createMathElement(raw, display) {
    const rawStr = raw == null ? '' : String(raw);
    let tex = rawStr;
    if (tex.startsWith('$$') && tex.endsWith('$$') && tex.length >= 4) tex = tex.slice(2, -2);
    else if (tex.startsWith('\\(') && tex.endsWith('\\)') && tex.length >= 4) tex = tex.slice(2, -2);
    else if (tex.startsWith('\\[') && tex.endsWith('\\]') && tex.length >= 4) tex = tex.slice(2, -2);
    else if (tex.startsWith('$') && tex.endsWith('$') && tex.length >= 2) tex = tex.slice(1, -1);
    const el = h('span', 'rk-math' + (display ? ' rk-math-display' : ''));
    el.title = 'TeX 公式：' + rawStr;
    el.setAttribute('aria-label', rawStr);
    el.dataset.tex = rawStr;
    parseTexInto(el, tex.trim());
    return el;
  }

  function appendMathText(parent, text, opts = {}) {
    const raw = text == null ? '' : String(text);
    if (raw === '') return parent;
    const spans = [];
    let i = 0;
    const n = raw.length;
    while (i < n) {
      if (raw.startsWith('$$', i)) {
        const end = raw.indexOf('$$', i + 2);
        if (end > i + 2) {
          spans.push({ type: 'display', text: raw.slice(i, end + 2) });
          i = end + 2;
          continue;
        }
      }
      if (raw.startsWith('\\(', i)) {
        const end = raw.indexOf('\\)', i + 2);
        if (end > i + 2) {
          spans.push({ type: 'math', text: raw.slice(i, end + 2) });
          i = end + 2;
          continue;
        }
      }
      if (raw.startsWith('\\[', i)) {
        const end = raw.indexOf('\\]', i + 2);
        if (end > i + 2) {
          spans.push({ type: 'display', text: raw.slice(i, end + 2) });
          i = end + 2;
          continue;
        }
      }
      if (raw[i] === '$') {
        const next = raw[i + 1];
        if (next != null && !/\s/.test(next) && next !== '$') {
          let j = i + 1;
          let found = -1;
          while (j < n) {
            if (raw[j] === '\n') break;
            if (raw[j] === '$' && raw[j - 1] !== '\\') {
              const prev = raw[j - 1];
              const after = raw[j + 1];
              const isDigitAfter = after != null && after >= '0' && after <= '9';
              if (!/\s/.test(prev) && !isDigitAfter) {
                found = j;
              }
              break;
            }
            j++;
          }
          if (found > i + 1) {
            spans.push({ type: 'math', text: raw.slice(i, found + 1) });
            i = found + 1;
            continue;
          }
        }
      }
      let j = i + 1;
      while (j < n) {
        if (raw.startsWith('$$', j) || raw.startsWith('\\(', j) || raw.startsWith('\\[', j)) break;
        if (raw[j] === '$' && raw[j + 1] != null && !/\s/.test(raw[j + 1]) && raw[j + 1] !== '$') break;
        j++;
      }
      spans.push({ type: 'text', text: raw.slice(i, j) });
      i = j;
    }
    for (const sp of spans) {
      if (sp.type === 'text') {
        if (opts.inline) parent.appendChild(document.createTextNode(sp.text));
        else {
          const s = h('span', 'rk-inline-text', null, sp.text);
          parent.appendChild(s);
        }
      } else {
        parent.appendChild(createMathElement(sp.text, sp.type === 'display'));
      }
    }
    return parent;
  }

  function renderInlineMarkdown(parent, text, ctx) {
    const s = text == null ? '' : String(text);
    let i = 0;
    const n = s.length;
    const stack = [parent];
    const cur = () => stack[stack.length - 1];
    while (i < n) {
      if (s[i] === '`') {
        const run = s.indexOf('`', i + 1);
        if (run > i) {
          const code = h('code', 'rk-md-code', null, s.slice(i + 1, run));
          cur().appendChild(code);
          i = run + 1;
          continue;
        }
      }
      if (s.startsWith('**', i)) {
        const close = s.indexOf('**', i + 2);
        if (close > i + 2) {
          const b = h('strong');
          cur().appendChild(b);
          renderInlineMarkdown(b, s.slice(i + 2, close), ctx);
          i = close + 2;
          continue;
        }
      }
      if ((s[i] === '*' || s[i] === '_') && s[i + 1] !== s[i] && s[i + 1] != null && !/\s/.test(s[i + 1])) {
        const ch = s[i];
        const close = s.indexOf(ch, i + 1);
        if (close > i + 1 && !/\s/.test(s[close - 1])) {
          const em = h('em');
          cur().appendChild(em);
          renderInlineMarkdown(em, s.slice(i + 1, close), ctx);
          i = close + 1;
          continue;
        }
      }
      if (s[i] === '[') {
        const m = /^\[([^\]]+)\]\(([^)]+)\)/.exec(s.slice(i));
        if (m) {
          const label = m[1];
          const target = m[2];
          if (/^citation,/i.test(label)) {
            const citeText = label.replace(/^citation,/, '');
            const chip = h('span', 'rk-citation', null, citeText);
            chip.title = '引用：' + citeText + '（来源编号 ' + target + '）';
            chip.setAttribute('aria-label', '引用 ' + citeText);
            chip.dataset.ref = target;
            cur().appendChild(chip);
          } else {
            const url = normalizeExternalUrl(target);
            const a = h('span', 'rk-md-link', null, label);
            if (url) {
              a.title = url;
              a.addEventListener('click', () => {
                if (ctx && ctx.instance) ctx.instance.noteOpen(url, 'markdown');
              });
            }
            cur().appendChild(a);
          }
          i += m[0].length;
          continue;
        }
      }
      if (s.startsWith('$$', i)) {
        const end = s.indexOf('$$', i + 2);
        if (end > i + 2) {
          cur().appendChild(createMathElement(s.slice(i, end + 2), true));
          i = end + 2;
          continue;
        }
      }
      if (s.startsWith('\\(', i) || s.startsWith('\\[', i)) {
        const isDisplay = s.startsWith('\\[', i);
        const close = isDisplay ? '\\]' : '\\)';
        const end = s.indexOf(close, i + 2);
        if (end > i + 2) {
          cur().appendChild(createMathElement(s.slice(i, end + 2), isDisplay));
          i = end + 2;
          continue;
        }
      }
      if (s[i] === '$') {
        const next = s[i + 1];
        if (next != null && !/\s/.test(next)) {
          const end = s.indexOf('$', i + 1);
          if (end > i + 1 && !/\s/.test(s[end - 1]) && s[end - 1] !== '\\') {
            const after = s[end + 1];
            const isDigitAfter = after != null && after >= '0' && after <= '9';
            if (!isDigitAfter) {
              cur().appendChild(createMathElement(s.slice(i, end + 1), false));
              i = end + 1;
              continue;
            }
          }
        }
      }
      let j = i + 1;
      while (j < n) {
        const c = s[j];
        if (c === '`' || c === '[' || c === '$' || c === '*' || c === '_' || c === '\\') break;
        j++;
      }
      cur().appendChild(document.createTextNode(s.slice(i, j)));
      i = j;
    }
  }

  function renderMarkdown(parent, text, ctx) {
    const src = text == null ? '' : String(text).replace(/\r\n/g, '\n');
    if (src.trim() === '') return;
    const container = h('div', 'rk-md');
    const lines = src.split('\n');
    let i = 0;
    while (i < lines.length) {
      const line = lines[i];
      const trimmed = line.trim();
      if (trimmed === '') {
        i++;
        continue;
      }
      if (/^```/.test(trimmed)) {
        const lang = trimmed.replace(/^```/, '').trim();
        const codeLines = [];
        i++;
        while (i < lines.length && !/^```/.test(lines[i].trim())) {
          codeLines.push(lines[i]);
          i++;
        }
        if (i < lines.length) i++;
        const pre = h('pre', 'rk-md-pre');
        pre.setAttribute('data-scroll-x', '1');
        const code = h('code', null, null, codeLines.join('\n'));
        if (lang) code.dataset.lang = lang;
        pre.appendChild(code);
        if (lang) {
          const langTag = h('span', 'rk-code-lang', null, lang);
          pre.appendChild(langTag);
        }
        container.appendChild(pre);
        continue;
      }
      if (/^\$\$/.test(trimmed)) {
        const mathLines = [line];
        i++;
        while (i < lines.length && !/\$\$\s*$/.test(lines[i])) {
          mathLines.push(lines[i]);
          i++;
        }
        if (i < lines.length) {
          mathLines.push(lines[i]);
          i++;
        }
        const rawMath = mathLines.join('\n');
        const strippedMath = rawMath.replace(/^\s*\$\$\s*/, '').replace(/\s*\$\$\s*$/, '');
        const m = h('div', 'rk-math-block');
        m.title = 'TeX 公式：' + rawMath.trim();
        m.setAttribute('aria-label', rawMath.trim());
        m.dataset.tex = rawMath.trim();
        parseTexInto(m, strippedMath.trim());
        container.appendChild(m);
        continue;
      }
      const heading = /^(#{1,6})\s+(.*)$/.exec(line);
      if (heading) {
        const level = clamp(heading[1].length, 1, 6);
        const el = h('div', 'rk-md-heading rk-md-h' + level);
        renderInlineMarkdown(el, heading[2], ctx);
        container.appendChild(el);
        i++;
        continue;
      }
      if (/^\s*([-*_])\s*\1\s*\1[\s\-*_]*$/.test(line)) {
        container.appendChild(h('hr', 'rk-md-hr'));
        i++;
        continue;
      }
      if (/^\s*>\s?/.test(line)) {
        const quoteLines = [];
        while (i < lines.length && /^\s*>\s?/.test(lines[i])) {
          quoteLines.push(lines[i].replace(/^\s*>\s?/, ''));
          i++;
        }
        const bq = h('blockquote', 'rk-md-quote');
        renderInlineMarkdown(bq, quoteLines.join('\n'), ctx);
        container.appendChild(bq);
        continue;
      }
      if (/^\s*\|.*\|\s*$/.test(line) && i + 1 < lines.length && /^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?\s*$/.test(lines[i + 1])) {
        const headerCells = line.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim());
        i += 2;
        const rows = [];
        while (i < lines.length && /^\s*\|.*\|\s*$/.test(lines[i])) {
          rows.push(lines[i].trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim()));
          i++;
        }
        const table = h('table', 'rk-md-table');
        const thead = h('thead');
        const trh = h('tr');
        headerCells.forEach((c) => {
          const th = h('th');
          renderInlineMarkdown(th, c, ctx);
          trh.appendChild(th);
        });
        thead.appendChild(trh);
        table.appendChild(thead);
        const tbody = h('tbody');
        rows.forEach((r) => {
          const tr = h('tr');
          r.forEach((c) => {
            const td = h('td');
            renderInlineMarkdown(td, c, ctx);
            tr.appendChild(td);
          });
          tbody.appendChild(tr);
        });
        table.appendChild(tbody);
        container.appendChild(table);
        continue;
      }
      if (/^\s*(?:[-*+]|\d+\.)\s+/.test(line)) {
        const ordered = /^\s*\d+\.\s+/.test(line);
        const list = h(ordered ? 'ol' : 'ul', 'rk-md-list');
        while (i < lines.length && /^\s*(?:[-*+]|\d+\.)\s+/.test(lines[i])) {
          const itemText = lines[i].replace(/^\s*(?:[-*+]|\d+\.)\s+/, '');
          const li = h('li');
          renderInlineMarkdown(li, itemText, ctx);
          list.appendChild(li);
          i++;
        }
        container.appendChild(list);
        continue;
      }
      const paraLines = [];
      while (i < lines.length) {
        const cur = lines[i];
        if (cur.trim() === '') break;
        if (paraLines.length > 0) {
          if (/^(#{1,6})\s+/.test(cur) || /^```/.test(cur.trim()) || /^\s*\$\$/.test(cur.trim()) ||
            /^\s*(?:[-*+]|\d+\.)\s+/.test(cur) || /^\s*>\s?/.test(cur) ||
            (/^\s*\|.*\|\s*$/.test(cur) && i + 1 < lines.length && /^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?\s*$/.test(lines[i + 1]))) break;
        }
        paraLines.push(cur);
        i++;
      }
      const p = h('p', 'rk-md-p');
      renderInlineMarkdown(p, paraLines.join('\n'), ctx);
      container.appendChild(p);
    }
    parent.appendChild(container);
  }

  function renderInlineMathText(parent, text, opts = {}) {
    const wrap = opts.wrap || 'span';
    const el = h(wrap, opts.cls || 'rk-inline-math-text');
    if (opts.style) setStyle(el, opts.style);
    appendMathText(el, text, {});
    if (opts.maxLines === 1) {
      el.style.whiteSpace = 'nowrap';
      el.style.overflow = 'hidden';
      el.style.textOverflow = 'ellipsis';
    }
    if (opts.title) el.title = opts.title;
    parent.appendChild(el);
    return el;
  }

  // ===================== Text / props helpers =====================

  function evalPropsMap(node, ctx) {
    const map = {};
    for (const attr of node.attrs) {
      if (attr.name === '...') {
        const sp = ctx.surface.evalAttr(attr.value, ctx.scope);
        if (sp != null && typeof sp === 'object' && !Array.isArray(sp) && !Expr.isCallable(sp)) {
          for (const k of Object.keys(sp)) map[k] = sp[k];
        }
        continue;
      }
      if (attr.name.startsWith('on:') || attr.name === 'onClick' || attr.name === 'class' ||
        attr.name === 'style' || attr.name.startsWith('class:') || attr.name.startsWith('style:') ||
        attr.name.startsWith('let:')) continue;
      if (attr.name.startsWith('bind:')) {
        map[attr.name.slice(5)] = ctx.surface.evalAttr(attr.value, ctx.scope);
        continue;
      }
      map[attr.name] = ctx.surface.evalAttr(attr.value, ctx.scope);
    }
    return map;
  }
  function findBindExpr(node, prop) {
    const attr = node.attrs.find((a) => a.name === 'bind:' + prop);
    return attr && attr.value.k === 'expr' ? attr.value.expr : null;
  }
  function findHandlerExpr(node, event) {
    const camel = 'on' + event.charAt(0).toUpperCase() + event.slice(1);
    const attr = node.attrs.find((a) => a.name === 'on:' + event || a.name === camel);
    return attr && attr.value.k === 'expr' ? attr.value.expr : null;
  }
  function resolveVisibilityProp(attrs, surface, scope, prop) {
    let present = false;
    let value = null;
    const bindName = 'bind:' + prop;
    for (const attr of attrs || []) {
      if (attr.name === prop || attr.name === bindName) {
        present = true;
        value = surface.evalAttr(attr.value, scope);
      } else if (attr.name === '...') {
        const spread = surface.evalAttr(attr.value, scope);
        if (spread != null && typeof spread === 'object' && !Array.isArray(spread) &&
            !Expr.isCallable(spread) && Object.prototype.hasOwnProperty.call(spread, prop)) {
          present = true;
          value = spread[prop];
        }
      }
    }
    return { present, value };
  }
  function isElementVisible(node, ctx, scope) {
    if (!node || node.t !== 'Element') return true;
    const resolved = resolveVisibilityProp(node.attrs, ctx.surface, scope, 'show');
    return !resolved.present || Expr.isTruthy(resolved.value);
  }
  function isScopedVisible(node, ctx) {
    if (!node || node.t !== 'Scoped') return true;
    const attrs = node.showAttrs || [];
    if (attrs.length === 0) return true;
    const scope = node.showScope || node.scope;
    const resolved = resolveVisibilityProp(attrs, ctx.surface, scope, 'show');
    return !resolved.present || Expr.isTruthy(resolved.value);
  }
  function collectPlainText(nodes, ctx) {
    let sb = '';
    for (const n of nodes || []) {
      if (n.t === 'Text') sb += n.value;
      else if (n.t === 'Markdown') sb += n.text;
      else if (n.t === 'ExprNode') {
        const d = Expr.displayValue(ctx.surface.evalExpr(n.expr, ctx.scope));
        sb += d == null ? '' : d;
      } else if (n.t === 'Scoped') sb += collectPlainText(n.children, Object.assign({}, ctx, { scope: n.scope }));
      else if (n.t === 'Element') sb += collectPlainText(n.children, ctx);
    }
    return sb.trim();
  }
  function collectSvgText(nodes, ctx, scope) {
    let sb = '';
    let curScope = scope;
    let owned = false;
    for (const n of nodes || []) {
      if (n.t === 'Text' || n.t === 'Markdown') sb += n.value != null ? n.value : n.text;
      else if (n.t === 'ExprNode') {
        const d = Expr.displayValue(ctx.surface.evalExpr(n.expr, curScope));
        sb += d == null ? '' : d;
      } else if (n.t === 'ConstNode') {
        if (!owned) { curScope = scope.child(); owned = true; }
        Expr.declarePattern(curScope, n.pattern, ctx.surface.evalExpr(n.expr, curScope));
      } else if (n.t === 'Scoped') {
        if (isScopedVisible(n, ctx)) sb += collectSvgText(n.children, ctx, n.scope);
      } else if (n.t === 'Element') {
        if (isElementVisible(n, ctx, curScope)) sb += collectSvgText(n.children, ctx, curScope);
      }
    }
    return sb;
  }
  function isStaticMediaAttr(attr) {
    if (attr.k === 'static') return true;
    if (attr.k === 'template') return !attr.parts.some((p) => p.k === 'dyn');
    if (attr.k === 'expr') {
      const e = attr.expr;
      if (e.t === 'Literal') return true;
      if (e.t === 'TemplateStr') return e.exprs.length === 0;
      if (e.t === 'Unary') return (e.op === '+' || e.op === '-') && e.arg.t === 'Literal';
      return false;
    }
    return true;
  }
  function staticMediaRequest(node) {
    return !node.attrs.some((attr) => {
      const name = attr.name.replace(/^bind:/, '');
      return name === '...' || (['src', 'query', 'kind', 'context', 'entity', 'canonical', 'language', 'ratio', 'ref'].includes(name) &&
        !isStaticMediaAttr(attr.value));
    });
  }

  // ===================== SVG helpers =====================

  function parseFloatAttr(v, def) {
    if (typeof v === 'number') return Number.isFinite(v) ? v : def;
    if (typeof v === 'string') {
      const n = parseFloat(v.trim().replace(/px$/, ''));
      return Number.isFinite(n) ? n : def;
    }
    return def;
  }
  function parsePercentOrFloatAttr(v, def) {
    if (v == null) return def;
    const s = String(v).trim();
    if (s.endsWith('%')) {
      const p = parseFloat(s.slice(0, -1));
      if (Number.isFinite(p)) return p / 100;
    }
    return parseFloatAttr(v, def);
  }
  function parsePointsAttr(raw) {
    if (raw == null || String(raw).trim() === '') return [];
    const nums = String(raw).trim().split(/[\s,]+/).map((s) => parseFloat(s)).filter((n) => Number.isFinite(n));
    const out = [];
    for (let i = 0; i + 1 < nums.length; i += 2) out.push({ x: nums[i], y: nums[i + 1] });
    return out;
  }
  function walkSvgElements(nodes, ctx, parentScope, visit) {
    let scope = parentScope;
    for (const n of nodes || []) {
      if (n.t === 'ConstNode') {
        if (scope === parentScope) scope = parentScope.child();
        Expr.declarePattern(scope, n.pattern, ctx.surface.evalExpr(n.expr, scope));
      } else if (n.t === 'Scoped') {
        if (isScopedVisible(n, ctx)) walkSvgElements(n.children, ctx, n.scope, visit);
      } else if (n.t === 'Element') {
        if (isElementVisible(n, ctx, scope)) {
          visit(n, scope);
          walkSvgElements(n.children, ctx, scope, visit);
        }
      }
    }
  }
  function collectSvgGradients(nodes, ctx, scope, palette) {
    const map = new Map();
    walkSvgElements(nodes, ctx, scope, (n, sc) => {
      if (n.name !== 'linearGradient' && n.name !== 'radialGradient') return;
      const idAttr = n.attrs.find((a) => a.name.toLowerCase() === 'id');
      const id = idAttr ? ctx.surface.evalAttr(idAttr.value, sc) : null;
      if (id == null || String(id).trim() === '') return;
      const idKey = String(id).trim();
      const x1 = parsePercentOrFloatAttr(ctx.surface.evalAttr((n.attrs.find((a) => a.name.toLowerCase() === 'x1') || {}).value, sc), 0);
      const y1 = parsePercentOrFloatAttr(ctx.surface.evalAttr((n.attrs.find((a) => a.name.toLowerCase() === 'y1') || {}).value, sc), 0);
      const x2 = parsePercentOrFloatAttr(ctx.surface.evalAttr((n.attrs.find((a) => a.name.toLowerCase() === 'x2') || {}).value, sc), 1);
      const y2 = parsePercentOrFloatAttr(ctx.surface.evalAttr((n.attrs.find((a) => a.name.toLowerCase() === 'y2') || {}).value, sc), 0);
      const stops = [];
      walkSvgElements(n.children, ctx, sc, (c, stScope) => {
        if (c.name !== 'stop') return;
        const offAttr = c.attrs.find((a) => a.name.toLowerCase() === 'offset');
        const off = clamp(parsePercentOrFloatAttr(ctx.surface.evalAttr(offAttr ? offAttr.value : null, stScope), 0), 0, 1);
        const colorAttr = c.attrs.find((a) => a.name.toLowerCase() === 'stop-color' || a.name === 'stopColor');
        const colStr = colorAttr ? ctx.surface.evalAttr(colorAttr.value, stScope) : null;
        const opAttr = c.attrs.find((a) => a.name.toLowerCase() === 'stop-opacity' || a.name === 'stopOpacity');
        const op = clamp(parseFloatAttr(ctx.surface.evalAttr(opAttr ? opAttr.value : null, stScope), 1), 0, 1);
        const color = resolveSvgColor(colStr == null ? null : String(colStr), palette) || palette.accent;
        stops.push({ off, color: withAlpha(color, op) });
      });
      // Duplicate ids resolve to the first valid definition in document order.
      if (stops.length >= 2 && !map.has(idKey)) {
        map.set(idKey, { isRadial: n.name === 'radialGradient', x1, y1, x2, y2, stops });
      }
    });
    return map;
  }
  function svgStyleState() {
    return {
      fill: 'foreground', fillExplicit: false, stroke: null, strokeWidth: 1,
      opacity: 1, fillOpacity: 1, strokeOpacity: 1, fontSize: 12,
      fontWeight: 'normal', textAnchor: 'start', linecap: 'butt', linejoin: 'miter', dashArray: null,
    };
  }
  function mergeSvgStyle(parent, attrs) {
    const hasFillAttr = Object.prototype.hasOwnProperty.call(attrs, 'fill');
    const fill = hasFillAttr ? (attrs.fill == null ? null : String(attrs.fill).trim()) : parent.fill;
    const fillExplicit = hasFillAttr || parent.fillExplicit;
    const stroke = Object.prototype.hasOwnProperty.call(attrs, 'stroke')
      ? (attrs.stroke == null ? null : String(attrs.stroke).trim())
      : parent.stroke;
    const sw = attrs['stroke-width'] != null ? attrs['stroke-width'] : attrs.strokeWidth;
    const strokeWidth = parseFloatAttr(sw, parent.strokeWidth);
    const opacity = parent.opacity * clamp(parseFloatAttr(attrs.opacity, 1), 0, 1);
    const fo = attrs['fill-opacity'] != null ? attrs['fill-opacity'] : attrs.fillOpacity;
    const fillOpacity = clamp(parseFloatAttr(fo, parent.fillOpacity), 0, 1);
    const so = attrs['stroke-opacity'] != null ? attrs['stroke-opacity'] : attrs.strokeOpacity;
    const strokeOpacity = clamp(parseFloatAttr(so, parent.strokeOpacity), 0, 1);
    const fs = attrs['font-size'] != null ? attrs['font-size'] : attrs.fontSize;
    const fontSize = parseFloatAttr(fs, parent.fontSize);
    const fw = attrs['font-weight'] != null ? attrs['font-weight'] : attrs.fontWeight;
    const fontWeight = fw != null ? String(fw) : parent.fontWeight;
    const ta = attrs['text-anchor'] != null ? attrs['text-anchor'] : attrs.textAnchor;
    const textAnchor = ta != null ? String(ta) : parent.textAnchor;
    const capRaw = (attrs['stroke-linecap'] != null ? attrs['stroke-linecap'] : attrs.strokeLinecap);
    let linecap = parent.linecap;
    if (capRaw != null) {
      const c = String(capRaw).toLowerCase();
      if (['round', 'square', 'butt'].includes(c)) linecap = c;
    }
    const joinRaw = (attrs['stroke-linejoin'] != null ? attrs['stroke-linejoin'] : attrs.strokeLinejoin);
    let linejoin = parent.linejoin;
    if (joinRaw != null) {
      const j = String(joinRaw).toLowerCase();
      if (['round', 'bevel', 'miter'].includes(j)) linejoin = j;
    }
    const dashRaw = attrs['stroke-dasharray'] != null ? attrs['stroke-dasharray'] : attrs.strokeDasharray;
    let dashArray = parent.dashArray;
    if (dashRaw != null) {
      const parts = String(dashRaw).trim().split(/[\s,]+/).map((s) => parseFloat(s)).filter((n) => Number.isFinite(n) && n > 0);
      if (parts.length === 0) dashArray = null;
      else if (parts.length === 1) dashArray = [parts[0], parts[0]];
      else dashArray = parts;
    }
    return { fill, fillExplicit, stroke, strokeWidth, opacity, fillOpacity, strokeOpacity, fontSize, fontWeight, textAnchor, linecap, linejoin, dashArray };
  }
  function resolveSvgFill(fillRaw, opacity, fillOpacity, palette, gradients, gradPrefix) {
    const raw = fillRaw == null ? '' : String(fillRaw).trim();
    if (raw === '' || raw.toLowerCase() === 'none' || raw.toLowerCase() === 'transparent') return null;
    const m = /^url\(\s*['"]?#([^)'"]+)['"]?\s*\)$/i.exec(raw);
    if (m) {
      const gid = m[1].trim();
      if (!gradients.has(gid)) return null;
      return { type: 'url', value: 'url(#' + gradPrefix + gid + ')' };
    }
    const col = resolveSvgColor(raw, palette);
    if (!col) return null;
    return { type: 'color', value: withAlpha(col, clamp(opacity * fillOpacity, 0, 1)) };
  }
  function resolveSvgStroke(style, palette, gradients, gradPrefix) {
    const raw = style.stroke == null ? '' : String(style.stroke).trim();
    if (raw === '' || raw.toLowerCase() === 'none' || raw.toLowerCase() === 'transparent') return null;
    const m = /^url\(\s*['"]?#([^)'"]+)['"]?\s*\)$/i.exec(raw);
    if (m) {
      const gid = m[1].trim();
      if (!gradients.has(gid)) return null;
      return {
        color: 'url(#' + gradPrefix + gid + ')',
        width: clamp(style.strokeWidth, 0.25, 32),
        linecap: style.linecap,
        linejoin: style.linejoin,
        dashArray: style.dashArray,
      };
    }
    const base = resolveSvgColor(raw, palette);
    if (!base) return null;
    return {
      color: withAlpha(base, clamp(style.opacity * style.strokeOpacity, 0, 1)),
      width: clamp(style.strokeWidth, 0.25, 32),
      linecap: style.linecap,
      linejoin: style.linejoin,
      dashArray: style.dashArray,
    };
  }

  // ===================== Renderer Instance =====================

  class RendererInstance {
    constructor(host, options = {}) {
      this.host = host;
      this.options = Object.assign({
        streaming: false,
        dark: false,
        fontScale: 1,
        rtl: false,
        width: 361,
        interactive: true,
        fixedDate: new Date(2026, 11, 28, 7, 3, 0),
        mockArtifacts: {},
        mediaRefs: {},
        persisted: {},
        liveClock: false,
      }, options);
      this.source = '';
      this.doc = null;
      this.issues = null;
      this.surface = null;
      this.expanded = null;
      this.localState = new Map();
      this.pinned = new Set();
      this.root = null;
      this.timers = [];
      this.clockTimer = null;
      this.toastTimer = null;
      this.metrics = {};
      this.destroyed = false;
      this.activeFocus = null;
      this.buildSurface();
      this.root = h('div', 'rk-surface');
      this.root.dataset.rkSurface = 'root';
      host.appendChild(this.root);
    }

    buildSurface() {
      const opts = this.options;
      this.surface = new NS.Surface.RikkaUiSurface({
        fixedDate: opts.fixedDate,
        mockArtifacts: opts.mockArtifacts,
        onToast: (msg) => {
          this.showToast(msg);
          if (opts.onEvent) opts.onEvent({ type: 'toast', detail: { text: msg } });
        },
        onCopy: (text) => {
          if (opts.onEvent) opts.onEvent({ type: 'copy', detail: { text } });
          this.showToast('已复制（模拟）：' + String(text).slice(0, 30));
        },
        onOpenUrl: (url) => {
          const blocked = Checker.isBlockedUrl(url);
          const safe = blocked ? '' : normalizeExternalUrl(url);
          if (opts.onEvent) opts.onEvent({ type: 'open', detail: { url, blocked, simulated: true, safe } });
          if (blocked) this.showToast('已拦截不安全的链接');
          else if (!safe) this.showToast('链接被忽略（仅允许 http/https）');
          else this.showToast('模拟打开链接：' + safe);
        },
        onReply: (text, immediate) => {
          if (opts.onEvent) opts.onEvent({ type: 'reply', detail: { text, immediate } });
          this.showToast((immediate ? '模拟立即发送：' : '模拟填入草稿：') + String(text).slice(0, 28));
        },
        onDataDraft: (text) => {
          if (opts.onEvent) opts.onEvent({ type: 'dataDraft', detail: { text } });
          this.showToast('模拟填入结构化草稿');
        },
        onInvalidData: () => {
          if (opts.onEvent) opts.onEvent({ type: 'invalidData', detail: {} });
          this.showToast('reply data 无效或超过 64 KB');
        },
        onIntent: (spec) => {
          if (opts.onEvent) opts.onEvent({ type: 'intent', detail: { spec } });
          this.showToast('模拟系统 Intent：' + spec.kind);
        },
        onExportCard: (mode, payload) => {
          if (opts.onEvent) opts.onEvent({ type: 'exportCard', detail: { mode, payload } });
          if (mode === 'csv') {
            const rows = Array.isArray(payload) ? payload : [];
            const csv = DataBridge.toCsv(rows, null);
            this.showToast(rows.length ? '模拟导出 CSV（' + rows.length + ' 行）' : '模拟导出 CSV 失败');
            if (opts.onEvent) opts.onEvent({ type: 'csv', detail: { csv } });
          } else {
            this.showToast('模拟导出 PNG');
          }
        },
        onLoadPersisted: (key) => (opts.persisted && opts.persisted[key.name]) || null,
        onSavePersisted: (key, values) => {
          if (!opts.persisted) opts.persisted = {};
          opts.persisted[key.name] = Object.assign({}, opts.persisted[key.name] || {}, values);
          if (opts.onEvent) opts.onEvent({ type: 'persist', detail: { key: key.name, values } });
        },
        onSnapshotChanged: (snap) => {
          if (opts.onStateChange) opts.onStateChange(snap);
        },
        initialSnapshot: opts.initialSnapshot || null,
      });
    }

    showToast(text) {
      if (!this.root || this.destroyed) return;
      let toast = this.root.querySelector('.rk-toast');
      if (!toast) {
        toast = h('div', 'rk-toast');
        this.root.appendChild(toast);
      }
      toast.textContent = String(text);
      toast.classList.add('show');
      if (this.toastTimer) clearTimeout(this.toastTimer);
      this.toastTimer = setTimeout(() => {
        if (toast && toast.parentNode) toast.classList.remove('show');
      }, 2400);
    }

    noteOpen(url, source) {
      if (this.options.onEvent) this.options.onEvent({ type: 'open', detail: { url, source, simulated: true } });
      this.showToast('模拟打开链接：' + url);
    }

    setSource(source, opts = {}) {
      this.source = source == null ? '' : String(source);
      if (opts.streaming != null) this.options.streaming = !!opts.streaming;
      if (opts.dark != null) this.options.dark = !!opts.dark;
      if (opts.fontScale != null) this.options.fontScale = opts.fontScale;
      if (opts.rtl != null) this.options.rtl = !!opts.rtl;
      if (opts.width != null) this.options.width = opts.width;
      if (opts.interactive != null) this.options.interactive = !!opts.interactive;
      this.fullRender();
    }

    updateOptions(opts = {}) {
      Object.assign(this.options, opts);
      if (this.source !== '' || this.doc != null) this.fullRender();
    }

    fullRender() {
      if (this.destroyed) return;
      const surface = this.surface;
      const opts = this.options;
      const streaming = !!opts.streaming;
      const tParse0 = SurfaceMod.nowMs();
      const doc = Parser.parse(this.source, streaming);
      const parseMs = SurfaceMod.nowMs() - tParse0;
      const tCheck0 = SurfaceMod.nowMs();
      const issues = Checker.check(this.source);
      const checkMs = SurfaceMod.nowMs() - tCheck0;
      const tUpdate0 = SurfaceMod.nowMs();
      surface.update(doc);
      surface.resolveQueries();
      if (surface.clocks.size > 0) surface.refreshClocks(opts.fixedDate);
      const updateMs = SurfaceMod.nowMs() - tUpdate0;
      this.doc = doc;
      this.issues = issues;
      this.metrics = { parseMs, checkMs, updateMs };
      this.draw();

      if (opts.onParse) opts.onParse({ doc, issues, surface, metrics: this.metrics, instance: this });
    }

    rerender() {
      if (this.destroyed) return;
      this.draw();
      if (this.options.onStateChange) this.options.onStateChange(this.surface.snapshot());
    }

    draw() {
      const opts = this.options;
      const surface = this.surface;
      const tExpand0 = SurfaceMod.nowMs();
      const expanded = new NS.Surface.RikkaUiExpansion(surface).expand(this.doc ? this.doc.children : []);
      const expandMs = SurfaceMod.nowMs() - tExpand0;
      this.expanded = expanded;
      this.metrics.expandMs = expandMs;

      // Capture focus to restore after full DOM redraw.
      let focusPath = null;
      if (this.root && document.activeElement && this.root.contains(document.activeElement)) {
        focusPath = document.activeElement.getAttribute('data-rk-focus');
      }

      const tRender0 = SurfaceMod.nowMs();
      const keptToast = Array.from(this.root.children).find((c) => c.classList && c.classList.contains('rk-toast')) || null;
      if (keptToast && keptToast.parentNode) keptToast.parentNode.removeChild(keptToast);
      this.root.replaceChildren();
      this.root.className = 'rk-surface' + (opts.rtl ? ' rk-rtl' : '');
      this.root.dir = opts.rtl ? 'rtl' : 'ltr';
      this.root.style.setProperty('--rk-font-scale', String(clamp(opts.fontScale || 1, 0.8, 1.8)));
      this.root.dataset.theme = opts.dark ? 'dark' : 'light';
      const palette = PALETTES[opts.dark ? 'dark' : 'light'];
      this.palette = palette;
      const ctx = {
        instance: this,
        surface,
        scope: surface.rootScope,
        palette,
        dark: !!opts.dark,
        streaming: !!opts.streaming,
        inRow: false,
        cardDepth: 0,
        width: Math.max(120, finiteOr(opts.width, 361)),
        fontScale: opts.fontScale || 1,
        interactive: !!opts.interactive,
        localState: this.localState,
        pinned: this.pinned,
        mediaRefs: opts.mediaRefs || {},
        mockArtifacts: opts.mockArtifacts || {},
        persisted: opts.persisted || {},
        onExportPng: null,
        hasExportHandler: this.source.includes('exportCard'),
        path: 'r',
        requestRender: () => this.rerender(),
        lastStable: this.lastStable || [],
      };

      if (expanded == null) {
        this.root.appendChild(h('div', 'rk-too-complex', null, 'The UI is too complex to display safely.'));
      } else {
        if ((this.doc && this.doc.children.length > 0) || !ctx.streaming) {
          this.lastStable = this.doc ? this.doc.children : [];
        }
        renderBlockSequence(this.root, expanded, ctx);
        // Repair banner
        const fatalIssues = this.issues && this.issues.issues
          ? this.issues.issues.filter((i) => i.severity === 'error' && Checker.REPAIR_FATAL_CODES.has(i.code))
          : [];
        if (!ctx.streaming && fatalIssues.length > 0) {
          const first = fatalIssues[0];
          let title = '检测到语法问题';
          let desc = '已显示可恢复内容，可尝试自动修复语法。';
          if (first.code === 'unclosed-element' || first.code === 'unclosed-tag') {
            title = '检测到未闭合标签';
            desc = '已显示可恢复内容，可自动修复标签闭合。';
          } else if (first.code === 'bad-expression') {
            title = '检测到表达式语法错误';
            desc = '已显示可恢复内容，请检查或修复表达式。';
          } else if (first.code === 'missing-prop') {
            title = '检测到缺失的必填属性';
            desc = '已显示可恢复内容，可补齐属性后重试。';
          }
          const banner = h('div', 'rk-repair-banner');
          banner.setAttribute('role', 'alert');
          banner.appendChild(iconElement('triangle-alert', 18, ctx.palette.warning, 'line'));
          const text = h('div', 'rk-repair-text');
          const t = h('div', 'rk-repair-title', null, title);
          t.style.fontSize = fontSizePx(13, ctx);
          const d = h('div', 'rk-repair-desc', null, desc);
          d.style.fontSize = fontSizePx(11.5, ctx);
          text.appendChild(t);
          text.appendChild(d);
          banner.appendChild(text);
          const action = h('button', 'rk-repair-action');
          action.type = 'button';
          action.dataset.rkAction = 'repair';
          action.setAttribute('aria-label', '修复语法（repair）');
          action.appendChild(iconElement('wrench', 14, ctx.palette.warning, 'line'));
          action.appendChild(h('span', null, null, '修复语法'));
          action.addEventListener('click', () => {
            const prompt = Checker.repairMessage(this.issues);
            if (this.options.onRepair) this.options.onRepair(prompt);
            if (this.options.onEvent) this.options.onEvent({ type: 'repair', detail: { prompt } });
            this.showToast('已生成修复提示（见诊断面板）');
          });
          banner.appendChild(action);
          this.root.appendChild(banner);
        }
      }
      if (keptToast) this.root.appendChild(keptToast);
      this.metrics.renderMs = SurfaceMod.nowMs() - tRender0;
      this.metrics.domNodes = this.root.querySelectorAll('*').length + 1;
      this.metrics.expanded = expanded == null ? null : expanded.length;
      this.metrics.tooComplex = expanded == null;

      if (focusPath) {
        const target = this.root.querySelector('[data-rk-focus="' + cssEscape(focusPath) + '"]');
        if (target && typeof target.focus === 'function') {
          try { target.focus(); } catch (_) { /* ignore */ }
        }
      }
      this.setupEffects();
    }

    setupEffects() {
      for (const t of this.timers) clearTimeout(t);
      this.timers = [];
      if (this.clockTimer) clearInterval(this.clockTimer);
      this.clockTimer = null;
      if (!this.options.interactive || this.destroyed) return;
      const surface = this.surface;
      const opts = this.options;
      if (surface.clocks.size > 0) {
        const interval = Array.from(surface.clocks.values()).some(Boolean) ? 1000 : 60000;
        this.clockTimer = setInterval(() => {
          if (this.destroyed) return;
          const beforeRev = surface.clockRevision;
          const now = opts.liveClock ? new Date() : opts.fixedDate;
          surface.refreshClocks(now);
          if (surface.clockRevision !== beforeRev) this.rerender();
        }, interval);
      }
      for (const decl of surface.timers) {
        const runningAttr = decl.runningAttr;
        const running = runningAttr == null || Expr.isTruthy(surface.evalAttr(runningAttr, surface.rootScope));
        if (!running || opts.streaming) continue;
        let intervalMs = Expr.toDouble(surface.evalAttr(decl.intervalAttr, surface.rootScope));
        if (!Number.isFinite(intervalMs) || intervalMs <= 0) intervalMs = 1000;
        intervalMs = clamp(intervalMs, 40, 60000);
        let maxTicks = Expr.toDouble(surface.evalAttr(decl.maxTicksAttr, surface.rootScope));
        if (!Number.isFinite(maxTicks) || maxTicks <= 0) maxTicks = 600;
        maxTicks = clamp(Math.trunc(maxTicks), 1, 3600);
        let ticks = 0;
        const schedule = () => {
          if (this.destroyed || ticks >= maxTicks) return;
          const id = setTimeout(() => {
            if (this.destroyed) return;
            ticks++;
            surface.runHandler(decl.onTickExpr, surface.rootScope, ticks, 'TIMER_SYSTEM');
            this.rerender();
            schedule();
          }, intervalMs);
          this.timers.push(id);
        };
        schedule();
      }
    }

    destroy() {
      this.destroyed = true;
      for (const t of this.timers) clearTimeout(t);
      this.timers = [];
      if (this.clockTimer) clearInterval(this.clockTimer);
      this.clockTimer = null;
      if (this.toastTimer) clearTimeout(this.toastTimer);
      this.toastTimer = null;
      if (this.root && this.root.parentNode) this.root.parentNode.removeChild(this.root);
      this.root = null;
    }
  }

  function cssEscape(s) {
    return String(s).replace(/["\\]/g, '\\$&');
  }

  // ===================== Block / inline flow rendering =====================

  function flattenFlowEntries(nodes, ctx, mergeContiguousText, startPath) {
    const out = [];
    let currentCtx = ctx;
    let owned = false;
    let i = 0;
    let pathIdx = 0;
    const basePath = startPath || ctx.path;
    const ensureOwn = () => {
      if (!owned) {
        currentCtx = Object.assign({}, currentCtx, { scope: ctx.scope.child() });
        owned = true;
      }
    };
    while (i < nodes.length) {
      const node = nodes[i];
      if (node.t === 'ConstNode') {
        ensureOwn();
        Expr.declarePattern(currentCtx.scope, node.pattern, currentCtx.surface.evalExpr(node.expr, currentCtx.scope));
        i++;
        continue;
      }
      if (node.t === 'Scoped') {
        const sub = flattenFlowEntries(node.children, Object.assign({}, currentCtx, { scope: node.scope }), mergeContiguousText, basePath + '/s' + i);
        for (const entry of sub) out.push(entry);
        i++;
        continue;
      }
      if (mergeContiguousText && isTextualFlowNode(node)) {
        let sb = '';
        while (i < nodes.length && isTextualFlowNode(nodes[i])) {
          const cur = nodes[i];
          if (cur.t === 'Markdown' || cur.t === 'Text') sb += cur.value != null ? cur.value : cur.text;
          else if (cur.t === 'ExprNode') {
            const d = Expr.displayValue(currentCtx.surface.evalExpr(cur.expr, currentCtx.scope));
            sb += d == null ? '' : d;
          }
          i++;
        }
        const merged = sb.trim();
        if (merged !== '') out.push({ node: { t: 'Markdown', text: merged, pos: 0 }, ctx: Object.assign({}, currentCtx, { path: basePath + '/m' + (pathIdx++) }) });
        continue;
      }
      if (node.t === 'Element' && !node.svg && Tags.DECLARATION_TAGS.has(node.name)) {
        i++;
        continue;
      }
      if (node.t === 'Markdown' && node.text.trim() === '') { i++; continue; }
      if (node.t === 'Text' && node.value.trim() === '') { i++; continue; }
      out.push({ node, ctx: Object.assign({}, currentCtx, { path: basePath + '/f' + (pathIdx++) }) });
      i++;
    }
    return out;
  }

  function renderMixedInlineRun(parent, nodes, ctx) {
    const wrap = h('div', 'rk-inline-run');
    const inlineCtx = Object.assign({}, ctx, { inRow: true });
    let i = 0;
    while (i < nodes.length) {
      if (isTextualFlowNode(nodes[i])) {
        let sb = '';
        while (i < nodes.length && isTextualFlowNode(nodes[i])) {
          const cur = nodes[i];
          if (cur.t === 'Markdown' || cur.t === 'Text') sb += cur.value != null ? cur.value : cur.text;
          else if (cur.t === 'ExprNode') {
            const d = Expr.displayValue(ctx.surface.evalExpr(cur.expr, ctx.scope));
            sb += d == null ? '' : d;
          }
          i++;
        }
        const chunk = sb.trim();
        if (chunk !== '') {
          const inline = h('span', 'rk-md-inline');
          renderInlineMarkdown(inline, chunk, inlineCtx);
          wrap.appendChild(inline);
        }
      } else {
        const el = buildSingleNode(nodes[i], Object.assign({}, inlineCtx, { path: ctx.path + '/i' + i }));
        if (el) wrap.appendChild(el);
        i++;
      }
    }
    parent.appendChild(wrap);
  }

  function renderBlockSequence(parent, nodes, ctx) {
    let currentCtx = ctx;
    let owned = false;
    const ensureOwn = () => {
      if (!owned) {
        currentCtx = Object.assign({}, currentCtx, { scope: currentCtx.scope.child() });
        owned = true;
      }
    };
    let i = 0;
    while (i < nodes.length) {
      const node = nodes[i];
      if (node.t === 'ConstNode') {
        ensureOwn();
        Expr.declarePattern(currentCtx.scope, node.pattern, currentCtx.surface.evalExpr(node.expr, currentCtx.scope));
        i++;
        continue;
      }
      if (isInlineCompatibleNode(node)) {
        let endIdx = i;
        let hasInlineTag = false;
        let hasText = false;
        while (endIdx < nodes.length && isInlineCompatibleNode(nodes[endIdx])) {
          const cur = nodes[endIdx];
          if (isInlineTagNode(cur)) hasInlineTag = true;
          if (cur.t === 'Markdown') {
            if (hasBlockMarkdownStructure(cur.text)) {
              if (endIdx === i) break;
              break;
            }
            if (cur.text.trim() !== '') hasText = true;
          } else if (cur.t === 'Text' && cur.value.trim() !== '') {
            hasText = true;
          } else if (cur.t === 'ExprNode') {
            hasText = true;
          }
          endIdx++;
        }
        if (endIdx === i && node.t === 'Markdown' && i + 1 < nodes.length && isInlineTagNode(nodes[i + 1])) {
          const sep = node.text.lastIndexOf('\n\n');
          if (sep >= 0) {
            const before = node.text.slice(0, sep).trim();
            const tail = node.text.slice(sep + 2);
            if (before !== '') renderMarkdown(parent, before, currentCtx);
            const inlineRun = [];
            if (tail.trim() !== '') inlineRun.push({ t: 'Text', value: tail });
            let j = i + 1;
            while (j < nodes.length && isInlineCompatibleNode(nodes[j])) {
              const c = nodes[j];
              if (c.t === 'Markdown' && hasBlockMarkdownStructure(c.text)) {
                const nextSep = c.text.indexOf('\n\n');
                if (nextSep > 0) {
                  const head = c.text.slice(0, nextSep);
                  if (head.trim() !== '') inlineRun.push({ t: 'Text', value: head });
                  renderMixedInlineRun(parent, inlineRun, currentCtx);
                  const rest = c.text.slice(nextSep + 2).trim();
                  if (rest !== '') renderMarkdown(parent, rest, currentCtx);
                  i = j + 1;
                  inlineRun.length = 0;
                  break;
                }
                break;
              }
              inlineRun.push(c);
              j++;
            }
            if (inlineRun.length > 0) {
              renderMixedInlineRun(parent, inlineRun, currentCtx);
              i = j;
            }
            continue;
          }
        }
        if (hasInlineTag && (hasText || endIdx - i > 1)) {
          renderMixedInlineRun(parent, nodes.slice(i, endIdx), currentCtx);
          i = endIdx;
          continue;
        }
      }
      if (isTextualFlowNode(node)) {
        let sb = '';
        while (i < nodes.length && isTextualFlowNode(nodes[i])) {
          const cur = nodes[i];
          if (cur.t === 'Markdown' || cur.t === 'Text') sb += cur.value != null ? cur.value : cur.text;
          else if (cur.t === 'ExprNode') {
            const d = Expr.displayValue(currentCtx.surface.evalExpr(cur.expr, currentCtx.scope));
            sb += d == null ? '' : d;
          }
          i++;
        }
        const merged = sb.trim();
        if (merged !== '') renderMarkdown(parent, merged, Object.assign({}, currentCtx, { path: currentCtx.path + '/t' + i }));
        continue;
      }
      const el = buildSingleNode(node, Object.assign({}, currentCtx, { path: currentCtx.path + '/' + i }));
      if (el) parent.appendChild(el);
      i++;
    }
  }

  function renderInlineFlow(parent, nodes, ctx) {
    if (nodes.every(isTextualFlowNode)) {
      let sb = '';
      for (const n of nodes) {
        if (n.t === 'Markdown' || n.t === 'Text') sb += n.value != null ? n.value : n.text;
        else if (n.t === 'ExprNode') {
          const d = Expr.displayValue(ctx.surface.evalExpr(n.expr, ctx.scope));
          sb += d == null ? '' : d;
        }
      }
      const txt = sb.trim();
      if (txt !== '') renderMarkdown(parent, txt, ctx);
      return;
    }
    if (nodes.every((n) => isInlineCompatibleNode(n) && (n.t !== 'Markdown' || !hasBlockMarkdownStructure(n.text)))) {
      renderMixedInlineRun(parent, nodes, ctx);
      return;
    }
    const col = h('div', 'rk-inline-flow');
    renderBlockSequence(col, nodes, ctx);
    parent.appendChild(col);
  }

  function buildSingleNode(node, ctx) {
    switch (node.t) {
      case 'Markdown':
        if (node.text.trim() === '') return null;
        return renderMarkdownToElement(node.text.trim(), ctx);
      case 'Text': {
        if (node.value.trim() === '') return null;
        const el = h('span', 'rk-text');
        renderInlineMathText(el, node.value, { wrap: 'span', style: { fontSize: fontSizePx(14, ctx) } });
        return el;
      }
      case 'ExprNode': {
        const s = Expr.displayValue(ctx.surface.evalExpr(node.expr, ctx.scope));
        if (s == null || s === '') return null;
        const el = h('span', 'rk-text');
        renderInlineMathText(el, s, { wrap: 'span', style: { fontSize: fontSizePx(14, ctx) } });
        return el;
      }
      case 'ConstNode':
        return null;
      case 'LegacyHtmlWidget':
        return renderLegacyHtmlWidget(node, ctx);
      case 'LegacyBlock':
        return renderLegacyBlock(node.source, ctx);
      case 'ArtifactRef':
        return renderArtifactRef(node.id, ctx);
      case 'Scoped': {
        const wrap = h('div', 'rk-scope');
        renderBlockSequence(wrap, node.children, Object.assign({}, ctx, { scope: node.scope }));
        return wrap;
      }
      case 'IfNode':
      case 'EachNode':
        return null;
      case 'Element':
        return renderElement(node, ctx);
      default:
        return null;
    }
  }

  function renderMarkdownToElement(text, ctx) {
    const wrapper = h('div', 'rk-md-wrap');
    renderMarkdown(wrapper, text, ctx);
    if (wrapper.childNodes.length === 1) {
      const only = wrapper.firstChild;
      wrapper.removeChild(only);
      return only;
    }
    return wrapper;
  }

  function fontSizePx(sp, ctx) {
    return (sp * clamp(ctx.fontScale || 1, 0.8, 1.8)) + 'px';
  }

  // ===================== Element dispatch =====================

  function renderElement(node, ctx) {
    const name = node.name;
    if (!node.svg && Tags.DECLARATION_TAGS.has(name)) return null;
    if (name === 'svg') {
      const svgProps = evalPropsMap(node, ctx);
      if (Object.prototype.hasOwnProperty.call(svgProps, 'show') && !Expr.isTruthy(svgProps.show)) return null;
      const el = renderSvg(node, ctx, svgProps);
      if (el) el.dataset.rkTag = 'svg';
      return el;
    }
    const props = evalPropsMap(node, ctx);
    if (Object.prototype.hasOwnProperty.call(props, 'show') && !Expr.isTruthy(props.show)) return null;
    let out = null;
    switch (name) {
      case 'card': out = renderCard(node, props, ctx); break;
      case 'box': out = renderBox(node, props, ctx); break;
      case 'row': out = renderRow(node, props, ctx); break;
      case 'grid': out = renderGrid(node, props, ctx); break;
      case 'grid-item': {
        out = h('div', 'rk-grid-item');
        out.style.display = 'flex';
        out.style.flexDirection = 'column';
        out.style.gap = px(spacingDp(props.gap, 8));
        renderBlockSequence(out, node.children, ctx);
        break;
      }
      case 'title': out = renderTitle(node, props, ctx); break;
      case 'text': out = renderText(node, props, ctx); break;
      case 'badge': out = renderBadge(node, props, ctx); break;
      case 'icon': out = renderIcon(props, ctx); break;
      case 'divider': out = renderDivider(props); break;
      case 'spacer': out = renderSpacer(props); break;
      case 'list': out = renderList(node, props, ctx); break;
      case 'list-item': out = renderListItem(node, props, ctx, 'bullet', 0); break;
      case 'link': out = renderLink(node, props, ctx); break;
      case 'image':
      case 'Media':
      case 'SearchImage':
        out = renderMedia(node, props, ctx);
        break;
      case 'Slider': out = renderSliderControl(node, props, ctx, null); break;
      case 'DiscreteSlider': out = renderSliderControl(node, props, ctx, 'discrete'); break;
      case 'ContinuousSlider': out = renderSliderControl(node, props, ctx, 'continuous'); break;
      case 'Segmented': out = renderSegmented(node, props, ctx); break;
      case 'Button': out = renderButton(node, props, ctx); break;
      case 'Stepper': out = renderStepper(node, props, ctx); break;
      case 'Toggle': out = renderToggle(node, props, ctx); break;
      case 'MetricRow': out = renderMetricRow(props, ctx); break;
      case 'Callout': out = renderCallout(node, props, ctx); break;
      case 'Progress': out = renderProgress(props, ctx); break;
      case 'Stat': out = renderStat(props, ctx); break;
      case 'Flow':
      case 'Tree':
        out = NS.Viz.renderFlow(node, props, ctx);
        break;
      case 'Sequence': out = NS.Viz.renderSequence(node, props, ctx); break;
      case 'Plot': out = NS.Viz.renderPlot(node, props, ctx); break;
      case 'Chart': out = renderChart(props, ctx, node); break;
      case 'DataTable': out = renderDataTable(props, ctx); break;
      case 'SourceList': out = renderSourceList(props, ctx); break;
      case 'Collapsible': out = renderCollapsible(node, props, ctx); break;
      case 'Tabs': out = renderTabs(node, props, ctx); break;
      case 'Tab': {
        out = h('div', 'rk-scope');
        renderBlockSequence(out, node.children, ctx);
        break;
      }
      case 'TextInput': out = renderTextInput(node, props, ctx); break;
      case 'Steps': out = renderSteps(node, ctx); break;
      case 'Step': out = renderStepItem(node, props, ctx, 1, true); break;
      case 'Flashcard': out = renderFlashcard(node, props, ctx); break;
      case 'Quiz': out = renderQuiz(node, props, ctx); break;
      case 'QRCode': out = renderQRCode(props, ctx); break;
      case 'Gauge': out = renderGauge(props, ctx); break;
      case 'Number': out = renderNumber(props, ctx); break;
      case 'CodeBlock': out = renderCodeBlock(node, props, ctx); break;
      case 'Skeleton': out = renderSkeleton(props); break;
      default: {
        // Blocked raw HTML / unknown component: unwrap children so content survives.
        out = h('div', 'rk-scope');
        renderBlockSequence(out, node.children, ctx);
        break;
      }
    }
    if (out) out.dataset.rkTag = name;
    return out;
  }

  // ===================== Primitives =====================

  function renderCard(node, props, ctx) {
    const variant = props.variant != null ? String(props.variant).toLowerCase() : 'default';
    const pad = spacingDp(props.padding, 14);
    const gap = spacingDp(props.gap, 10);
    const rad = radiusDp(props.radius, 16);
    const clickExpr = findHandlerExpr(node, 'click');
    const exportable = Expr.isTruthy(props.exportable);
    const pinnable = Expr.isTruthy(props.pinnable) || ctx.surface.primaryPersistKey != null;
    const topLevel = ctx.cardDepth === 0 && !ctx.streaming;
    const pinId = (topLevel && pinnable) ? ('card@' + node.pos + '@' + ctx.path) : null;
    const pinned = pinId != null && ctx.pinned.has(pinId);
    const cardBorderInset = variant === 'ghost' ? 0 : 2;
    ctx = Object.assign({}, ctx, { cardDepth: ctx.cardDepth + 1, width: Math.max(120, ctx.width - cardBorderInset - pad * 2) });

    const card = h('div', 'rk-card rk-card-' + variant);
    card.style.borderRadius = px(rad);
    const inner = h('div', 'rk-card-inner');
    inner.style.padding = px(pad);
    inner.style.gap = px(gap);
    const cardAlign = props.align != null ? String(props.align).toLowerCase() : '';
    if (cardAlign === 'center') inner.style.alignItems = 'center';
    else if (cardAlign === 'end' || cardAlign === 'right') inner.style.alignItems = 'flex-end';
    else if (cardAlign === 'start' || cardAlign === 'left') inner.style.alignItems = 'flex-start';
    if (clickExpr != null || exportable || ctx.hasExportHandler) inner.classList.add('rk-card-clickable');
    const exportPng = () => {
      if (ctx.onExportPng) ctx.onExportPng();
      else {
        ctx.surface.onExportCard('png', null);
        if (ctx.instance.options.onEvent) {
          ctx.instance.options.onEvent({ type: 'exportPng', detail: { simulated: true, path: ctx.path } });
        }
      }
    };
    if (clickExpr != null) {
      inner.addEventListener('click', (ev) => {
        if (ev.target && ev.target.closest && ev.target.closest('button,input,select,a,[data-rk-action]')) return;
        ctx.surface.runHandler(clickExpr, ctx.scope, null, 'USER_GESTURE', exportPng);
        ctx.requestRender();
      });
    }
    renderBlockSequence(inner, node.children, Object.assign({}, ctx, { onExportPng: exportPng }));
    if (ctx.streaming && !node.closed) inner.appendChild(shimmerBar());
    card.appendChild(inner);
    if (topLevel && (exportable || pinId != null)) {
      const foot = h('div', 'rk-card-footer');
      if (pinId != null) {
        const pinBtn = h('button', 'rk-text-btn', null, pinned ? '取消固定' : '固定组件');
        pinBtn.type = 'button';
        pinBtn.addEventListener('click', (ev) => {
          ev.stopPropagation();
          if (ctx.pinned.has(pinId)) ctx.pinned.delete(pinId);
          else ctx.pinned.add(pinId);
          if (ctx.instance.options.onEvent) {
            ctx.instance.options.onEvent({ type: 'pin', detail: { id: pinId, pinned: ctx.pinned.has(pinId) } });
          }
          ctx.requestRender();
        });
        foot.appendChild(pinBtn);
      }
      if (exportable) {
        const expBtn = h('button', 'rk-text-btn', null, '导出 PNG');
        expBtn.type = 'button';
        expBtn.addEventListener('click', (ev) => {
          ev.stopPropagation();
          exportPng();
        });
        foot.appendChild(expBtn);
      }
      card.appendChild(foot);
    }
    return card;
  }

  function renderBox(node, props, ctx) {
    const gap = spacingDp(props.gap, 8);
    const pad = spacingDp(props.padding, 0);
    const rad = radiusDp(props.radius, 12);
    const bg = props.background != null ? String(props.background).toLowerCase() : null;
    const hasBorder = Expr.isTruthy(props.border);
    const isRow = props.direction != null && String(props.direction).toLowerCase() === 'row';
    const wrap = Expr.isTruthy(props.wrap);
    const clickExpr = findHandlerExpr(node, 'click');
    const box = h('div', 'rk-box');
    box.style.borderRadius = px(rad);
    const palette = ctx.palette;
    if (bg === 'surface') box.classList.add('rk-box-surface');
    else if (bg === 'muted') box.style.background = withAlpha(palette.muted, ctx.dark ? 0.8 : 0.85);
    else if (bg === 'background') box.style.background = withAlpha(palette.background, 0.55);
    else if (bg != null && bg !== '') {
      const c = resolveSvgColor(bg, palette);
      if (c) box.style.background = withAlpha(c, 0.18);
    }
    if (hasBorder && bg !== 'surface') box.classList.add('rk-bordered');
    if (pad > 0) box.style.padding = px(pad);
    if (clickExpr != null) {
      box.style.cursor = 'pointer';
      box.setAttribute('role', 'button');
      box.setAttribute('tabindex', '0');
      box.addEventListener('click', (ev) => {
        if (ev.target && ev.target.closest && ev.target.closest('button,input,select,a,[data-rk-action]')) return;
        ctx.surface.runHandler(clickExpr, ctx.scope, null, 'USER_GESTURE', ctx.onExportPng);
        ctx.requestRender();
      });
    }
    const boxBorderInset = (bg === 'surface' || hasBorder) ? 2 : 0;
    const childCtx = Object.assign({}, ctx, { width: Math.max(120, ctx.width - boxBorderInset - pad * 2) });
    const boxAlign = props.align != null ? String(props.align).toLowerCase() : '';
    if (isRow) {
      box.classList.add('rk-row');
      box.style.gap = px(gap);
      box.style.flexWrap = 'wrap';
      const justify = props.justify != null ? String(props.justify).toLowerCase() : 'start';
      box.style.justifyContent = justify === 'between' || justify === 'space-between' ? 'space-between' :
        justify === 'center' ? 'center' : justify === 'end' ? 'flex-end' : 'flex-start';
      box.style.alignItems = boxAlign === 'start' || boxAlign === 'top' ? 'flex-start' :
        boxAlign === 'end' || boxAlign === 'bottom' ? 'flex-end' : 'center';
      renderRowEntries(box, node.children, childCtx, wrap);
    } else {
      box.classList.add('rk-column');
      box.style.gap = px(gap);
      if (boxAlign === 'center') box.style.alignItems = 'center';
      else if (boxAlign === 'end' || boxAlign === 'right') box.style.alignItems = 'flex-end';
      else if (boxAlign === 'start' || boxAlign === 'left') box.style.alignItems = 'flex-start';
      renderBlockSequence(box, node.children, Object.assign({}, childCtx, { inRow: false }));
    }
    return box;
  }

  function renderRowEntries(parent, children, ctx, explicitWrap) {
    const entries = flattenFlowEntries(children, ctx, true, ctx.path + '/row');
    for (const entry of entries) {
      const kind = NS.LayoutPlanner.classifyNode(entry.node);
      let flex = '1 1 84px';
      let minWidth = '0px';
      if (kind === 'SPACER') {
        flex = '1 1 0';
      } else if (kind === 'COMPACT_ATOM') {
        flex = '0 0 auto';
        minWidth = 'auto';
      } else if (kind === 'BUTTON') {
        flex = '0 0 auto';
        minWidth = 'auto';
      } else if (kind === 'CONTAINER_BLOCK') {
        flex = '1 1 ' + px(124 * clamp(ctx.fontScale, 1, 1.35));
        minWidth = px(124 * clamp(ctx.fontScale, 1, 1.35));
      } else {
        flex = '1 1 ' + px(84 * clamp(ctx.fontScale, 1, 1.35));
      }
      const itemCtx = Object.assign({}, entry.ctx, { inRow: true });
      const el = entry.node.t === 'Element' ? renderElement(entry.node, itemCtx) : buildSingleNode(entry.node, itemCtx);
      if (!el) continue;
      if (el.classList.contains('rk-md-wrap') || el.classList.contains('rk-md')) {
        el.style.flex = flex;
        el.style.minWidth = minWidth;
      } else {
        el.style.flex = flex;
        if (minWidth !== '0px' && kind === 'CONTAINER_BLOCK') el.style.minWidth = minWidth;
        if (kind === 'SPACER') {
          el.style.width = '0px';
          el.style.height = '1px';
        }
      }
      parent.appendChild(el);
    }
  }

  function renderRow(node, props, ctx) {
    const gap = spacingDp(props.gap, 8);
    const wrap = Expr.isTruthy(props.wrap);
    const justify = props.justify != null ? String(props.justify).toLowerCase() : 'start';
    const align = props.align != null ? String(props.align).toLowerCase() : 'center';
    const clickExpr = findHandlerExpr(node, 'click');
    const row = h('div', 'rk-row');
    row.style.gap = px(gap);
    row.style.flexWrap = 'wrap';
    row.style.justifyContent = justify === 'between' || justify === 'space-between' ? 'space-between' :
      justify === 'center' ? 'center' : justify === 'end' ? 'flex-end' : 'flex-start';
    row.style.alignItems = align === 'start' || align === 'top' ? 'flex-start' :
      align === 'end' || align === 'bottom' ? 'flex-end' : 'center';
    if (clickExpr != null) {
      row.style.cursor = 'pointer';
      row.setAttribute('role', 'button');
      row.setAttribute('tabindex', '0');
      row.addEventListener('click', (ev) => {
        if (ev.target && ev.target.closest && ev.target.closest('button,input,select,a,[data-rk-action]')) return;
        ctx.surface.runHandler(clickExpr, ctx.scope, null, 'USER_GESTURE', ctx.onExportPng);
        ctx.requestRender();
      });
    }
    renderRowEntries(row, node.children, ctx, wrap);
    return row;
  }

  function collectGridCells(nodes, ctx, path, out) {
    let cur = ctx;
    let owned = false;
    let idx = 0;
    const ensureOwn = () => {
      if (!owned) {
        cur = Object.assign({}, cur, { scope: ctx.scope.child() });
        owned = true;
      }
    };
    for (const n of nodes) {
      const p = path + '/' + (idx++);
      if (n.t === 'ConstNode') {
        ensureOwn();
        Expr.declarePattern(cur.scope, n.pattern, cur.surface.evalExpr(n.expr, cur.scope));
      } else if (n.t === 'Scoped') {
        collectGridCells(n.children, Object.assign({}, cur, { scope: n.scope }), p, out);
      } else if (n.t === 'LegacyBlock' || n.t === 'LegacyHtmlWidget' || n.t === 'ArtifactRef') {
        out.push({ node: n, ctx: Object.assign({}, cur, { path: p }) });
      } else if (n.t === 'Markdown') {
        if (n.text.trim() !== '') out.push({ node: n, ctx: Object.assign({}, cur, { path: p }) });
      } else if (n.t === 'Element') {
        if (!Tags.DECLARATION_TAGS.has(n.name)) out.push({ node: n, ctx: Object.assign({}, cur, { path: p }) });
      }
    }
    return out;
  }

  function renderGrid(node, props, ctx) {
    const gap = spacingDp(props.gap, 10);
    const requestedRaw = Expr.toDouble(props.columns);
    const requestedCols = Number.isFinite(requestedRaw) && requestedRaw >= 1 ? clamp(Math.round(requestedRaw), 1, 4) : 2;
    const fs = clamp(ctx.fontScale || 1, 1, 1.35);
    const safeFloorDp = 136 * fs;
    const minColRaw = Expr.toDouble(props.minColumnWidth);
    const minColW = Number.isFinite(minColRaw) && minColRaw >= 80
      ? Math.max(minColRaw, safeFloorDp)
      : Math.max(152, safeFloorDp);
    const cells = collectGridCells(node.children, ctx, ctx.path + '/grid', []);
    if (cells.length === 0) return null;
    const maxFitCols = clamp(Math.floor((ctx.width + gap) / (minColW + gap)), 1, 4);
    const cols = Math.max(1, Math.min(requestedCols, maxFitCols));
    const cellWidth = Math.max(80, (ctx.width - gap * Math.max(0, cols - 1)) / cols);
    const grid = h('div', 'rk-grid');
    grid.style.gap = px(gap);
    grid.style.gridTemplateColumns = 'repeat(' + cols + ',minmax(0,1fr))';
    for (const cell of cells) {
      let span = 1;
      if (cell.node.t === 'Element' && cell.node.name === 'grid-item') {
        const spanAttr = cell.node.attrs.find((a) => a.name === 'span');
        const sp = cell.ctx.surface.evalAttr(spanAttr ? spanAttr.value : null, cell.ctx.scope);
        const d = Expr.toDouble(sp);
        span = Number.isFinite(d) ? Math.round(d) : 1;
      }
      const effectiveSpan = Math.max(1, Math.min(span, cols));
      const spanWidth = Math.max(80, cellWidth * effectiveSpan + gap * Math.max(0, effectiveSpan - 1));
      const cellCtx = Object.assign({}, cell.ctx, { width: spanWidth });
      const el = cell.node.t === 'Element' ? renderElement(cell.node, cellCtx) : buildSingleNode(cell.node, cellCtx);
      if (!el) continue;
      if (span >= cols) el.style.gridColumn = '1 / -1';
      else if (span > 1) el.style.gridColumn = 'span ' + span;
      grid.appendChild(el);
    }
    return grid;
  }

  function renderTitle(node, props, ctx) {
    const levelRaw = Expr.toDouble(props.level);
    const level = Number.isFinite(levelRaw) && levelRaw > 0 ? clamp(Math.round(levelRaw), 1, 6) : 3;
    const sizeKey = props.size != null ? String(props.size).toLowerCase() : '';
    let fontSize;
    if (sizeKey === 'xs') fontSize = 12;
    else if (sizeKey === 'sm') fontSize = 13.5;
    else if (sizeKey === 'md') fontSize = 15.5;
    else if (sizeKey === 'lg') fontSize = 17.5;
    else if (sizeKey === 'xl') fontSize = 21;
    else if (sizeKey === '2xl') fontSize = 26;
    else if (sizeKey === '3xl') fontSize = 32;
    else fontSize = level === 1 ? 22 : level === 2 ? 18 : level === 3 ? 16 : level === 4 ? 15 : 14;
    const weight = parseFontWeight(props.weight, '600');
    const color = toneColor(props.color, ctx.palette, ctx.palette.onSurface);
    const txt = collectPlainText(node.children, ctx);
    if (txt === '') return null;
    const el = h('div', 'rk-title');
    el.style.fontSize = fontSizePx(fontSize, ctx);
    el.style.lineHeight = String(1.28);
    el.style.fontWeight = weight;
    el.style.color = color;
    if (Expr.isTruthy(props.tabular)) el.style.fontVariantNumeric = 'tabular-nums';
    renderInlineMathText(el, txt, { wrap: 'span' });
    return el;
  }

  function renderText(node, props, ctx) {
    const sizeKey = props.size != null ? String(props.size).toLowerCase() : '';
    let fontSize;
    if (sizeKey === 'xs') fontSize = 11.5;
    else if (sizeKey === 'sm') fontSize = 12.5;
    else if (sizeKey === 'md') fontSize = 14;
    else if (sizeKey === 'lg') fontSize = 16;
    else if (sizeKey === 'xl') fontSize = 20;
    else if (sizeKey === '2xl') fontSize = 25;
    else fontSize = 14;
    const weight = parseFontWeight(props.weight, '400');
    const color = toneColor(props.color, ctx.palette, ctx.palette.onSurface);
    const align = props.align != null ? String(props.align).toLowerCase() : 'left';
    const txt = collectPlainText(node.children, ctx);
    if (txt === '') return null;
    const el = h('div', 'rk-text');
    el.style.fontSize = fontSizePx(fontSize, ctx);
    el.style.lineHeight = String(1.45);
    el.style.fontWeight = weight;
    el.style.color = color;
    el.style.textAlign = align === 'center' ? 'center' : (align === 'right' || align === 'end') ? 'right' : 'left';
    if (Expr.isTruthy(props.italic)) el.style.fontStyle = 'italic';
    if (Expr.isTruthy(props.mono)) el.style.fontFamily = 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace';
    if (Expr.isTruthy(props.strike)) el.style.textDecoration = 'line-through';
    if (Expr.isTruthy(props.tabular)) el.style.fontVariantNumeric = 'tabular-nums';
    if (Expr.isTruthy(props.truncate)) {
      el.style.whiteSpace = 'nowrap';
      el.style.overflow = 'hidden';
      el.style.textOverflow = 'ellipsis';
    }
    renderInlineMathText(el, txt, { wrap: 'span' });
    return el;
  }

  function renderBadge(node, props, ctx) {
    const tone = props.color != null ? props.color : props.tone;
    const accent = toneColor(tone, ctx.palette, ctx.palette.mutedForeground);
    const variant = props.variant != null ? String(props.variant).toLowerCase() : 'soft';
    const iconName = props.icon != null ? String(props.icon) : null;
    const txt = collectPlainText(node.children, ctx);
    if (txt === '' && (iconName == null || iconName === '')) return null;
    let bg, fg, border;
    if (variant === 'solid') {
      bg = accent;
      fg = luminance(accent) > 0.55 ? '#0f172a' : '#ffffff';
      border = accent;
    } else if (variant === 'outline') {
      bg = 'transparent';
      fg = accent;
      border = withAlpha(accent, 0.55);
    } else {
      bg = withAlpha(accent, ctx.dark ? 0.20 : 0.13);
      fg = ctx.dark ? withAlpha(accent, 0.96) : accent;
      border = withAlpha(accent, ctx.dark ? 0.36 : 0.28);
    }
    const el = h('span', 'rk-badge');
    el.style.background = bg;
    el.style.color = fg;
    el.style.border = '0.85px solid ' + border;
    if (iconName) el.appendChild(iconElement(iconName, 12, fg, 'line'));
    if (txt !== '') {
      const t = h('span', 'rk-badge-text');
      t.style.fontSize = fontSizePx(12, ctx);
      appendMathText(t, txt, { inline: true });
      el.appendChild(t);
    }
    return el;
  }

  function iconElement(name, size, tint, variant) {
    const canonical = Icons.normalizeName(name);
    const box = h('span', 'rk-icon');
    box.style.width = px(size);
    box.style.height = px(size);
    if (!canonical) return box;
    const ic = Icons.resolveIcon(name);
    if (!ic) return box;
    const wantsColor = String(variant || 'auto').toLowerCase() === 'color' ||
      (String(variant || 'auto').toLowerCase() === 'auto' && size >= 20 && !tint);
    const color = wantsColor && ic.colorIcon && ic.color ? ic.color : (tint || 'currentColor');
    box.innerHTML = Icons.svgMarkup(name, { size, color, useColor: wantsColor });
    box.style.color = tint || 'currentColor';
    return box;
  }

  function renderIcon(props, ctx) {
    const iconName = props.name != null ? String(props.name) : null;
    const sz = Icons.resolveSizeDp(props.size);
    const rawColor = props.color != null ? String(props.color) : null;
    const tint = rawColor ? toneColor(rawColor, ctx.palette, ctx.palette.foreground) : null;
    const variant = props.variant != null ? String(props.variant) : 'auto';
    const box = iconElement(iconName, sz, tint, variant);
    const ic = Icons.resolveIcon(iconName);
    if (ic && ic.colorIcon && (String(variant).toLowerCase() === 'color' || (String(variant).toLowerCase() === 'auto' && sz >= 20 && !tint))) {
      box.dataset.rkColorIcon = ic.canonical;
    }
    return box;
  }

  function renderDivider(props) {
    const vertical = Expr.isTruthy(props.vertical) || String(props.orientation || '').toLowerCase() === 'vertical';
    if (vertical) {
      const el = h('span', 'rk-divider-vertical');
      el.style.height = '18px';
      return el;
    }
    const el = h('div', 'rk-divider');
    const spacing = spacingDp(props.spacing, 2);
    el.style.marginTop = px(spacing);
    el.style.marginBottom = px(spacing);
    return el;
  }

  function renderSpacer(props) {
    const size = spacingDp(props.size, 8);
    const el = h('span', 'rk-spacer');
    el.style.width = px(size);
    el.style.height = px(size);
    el.style.display = 'inline-block';
    return el;
  }

  function renderList(node, props, ctx) {
    const marker = props.marker != null ? String(props.marker).toLowerCase() : 'bullet';
    const gap = spacingDp(props.gap, 8);
    const entries = flattenFlowEntries(node.children, Object.assign({}, ctx, { inRow: false }), false, ctx.path + '/list');
    const col = h('div', 'rk-list');
    col.style.gap = px(gap);
    let itemIdx = 0;
    for (const entry of entries) {
      if (entry.node.t === 'Element' && entry.node.name === 'list-item') {
        itemIdx++;
        const childProps = evalPropsMap(entry.node, entry.ctx);
        const el = renderListItem(entry.node, childProps, entry.ctx, marker, itemIdx);
        if (el) col.appendChild(el);
      } else {
        const el = entry.node.t === 'Element' ? renderElement(entry.node, entry.ctx) : buildSingleNode(entry.node, entry.ctx);
        if (el) col.appendChild(el);
      }
    }
    return col.children.length ? col : null;
  }

  function renderListItem(node, props, ctx, marker, index) {
    const iconName = props.icon != null ? String(props.icon) : null;
    const row = h('div', 'rk-list-item');
    const bullet = h('div', 'rk-list-marker');
    if (iconName) {
      bullet.appendChild(iconElement(iconName, 15, ctx.palette.accent, 'line'));
    } else if (marker === 'number') {
      bullet.textContent = String(index);
      bullet.classList.add('rk-list-number');
    } else if (marker === 'check') {
      bullet.textContent = '✓';
      bullet.classList.add('rk-list-check');
      bullet.style.color = ctx.palette.success;
      bullet.style.background = withAlpha(ctx.palette.success, 0.18);
    } else if (marker !== 'none') {
      const dot = h('span', 'rk-list-dot');
      bullet.appendChild(dot);
    } else {
      bullet.style.display = 'none';
    }
    row.appendChild(bullet);
    const body = h('div', 'rk-list-body');
    renderInlineFlow(body, node.children, ctx);
    row.appendChild(body);
    return row;
  }

  function renderLink(node, props, ctx) {
    const rawHref = props.href != null ? props.href : (props['xlink:href'] != null ? props['xlink:href'] : null);
    const blocked = Checker.isBlockedUrl(rawHref == null ? null : String(rawHref));
    const href = blocked ? '' : normalizeExternalUrl(rawHref == null ? null : String(rawHref));
    const clickExpr = findHandlerExpr(node, 'click');
    const txt = collectPlainText(node.children, ctx);
    if (txt === '') return null;
    const el = h('span', 'rk-link rk-text');
    el.style.color = ctx.palette.accent;
    el.style.textDecoration = 'underline';
    renderInlineMathText(el, txt, { wrap: 'span', style: { fontSize: fontSizePx(14, ctx) } });
    el.addEventListener('click', () => {
      if (clickExpr != null) {
        ctx.surface.runHandler(clickExpr, ctx.scope);
        ctx.requestRender();
      } else if (href !== '') {
        ctx.instance.noteOpen(href, 'link');
      }
    });
    if (blocked) el.title = '已拦截不安全的链接';
    return el;
  }

  // ===================== Interactive components =====================

  function keyValueRow(leading, trailing, opts = {}) {
    const row = h('div', 'rk-kv-row');
    row.style.gap = px(opts.gap != null ? opts.gap : 8);
    row.style.flexWrap = 'wrap';
    row.style.alignItems = 'center';
    leading.style.flex = '1 1 ' + px(opts.minLead != null ? opts.minLead : 84);
    leading.style.minWidth = '0';
    trailing.style.flex = opts.trailCanWrap === false ? '0 0 auto' : '0 1 auto';
    trailing.style.maxWidth = opts.trailCanWrap === false ? 'none' : '62%';
    if (opts.alignStackedTrailEnd) row.classList.add('rk-kv-trail-end');
    row.appendChild(leading);
    row.appendChild(trailing);
    return row;
  }

  function renderSliderControl(node, props, ctx, forcedKind) {
    const onWarn = (msg) => { if (ctx.surface && ctx.surface.warnRuntime) ctx.surface.warnRuntime(msg); };
    const model = NumberRange.resolveRikkaSliderModel(props, forcedKind, onWarn);
    const isContinuous = model.isContinuous;
    const range = model.range;
    const isInterval = model.isInterval;
    const label = props.label != null ? String(props.label) : '';
    const unit = props.unit != null ? String(props.unit) : '';
    const fmtVal = (v) => (NS.Viz && NS.Viz.plotFormat ? NS.Viz.plotFormat(v, 'auto') : Expr.formatNum(v));
    const bounds = model.bounds || { code: '[]', leftOpen: false, rightOpen: false };
    const leftBrk = bounds.leftOpen ? '(' : '[';
    const rightBrk = bounds.rightOpen ? ')' : ']';
    const defaultText = isInterval
      ? (isContinuous || props.bounds != null
        ? leftBrk + fmtVal(model.currentRange[0]) + ', ' + fmtVal(model.currentRange[1]) + rightBrk + unit
        : fmtVal(model.currentRange[0]) + ' ~ ' + fmtVal(model.currentRange[1]) + unit)
      : Expr.formatNum(model.current) + unit;
    const valueText = props.valueText != null ? String(props.valueText) : defaultText;
    const bindExpr = findBindExpr(node, 'value');
    const bindBoundsExpr = findBindExpr(node, 'bounds');
    const onChangeExpr = findHandlerExpr(node, 'change');
    const disabled = bindExpr == null && onChangeExpr == null && bindBoundsExpr == null;
    const allowPan = props.pan !== false;

    const commitBounds = (nextLeftOpen, nextRightOpen) => {
      const code = (nextLeftOpen ? '(' : '[') + (nextRightOpen ? ')' : ']');
      if (bindBoundsExpr != null) ctx.surface.writeBinding(bindBoundsExpr, code, ctx.scope);
      ctx.requestRender();
    };

    const commitScalar = (next, snapRadiusFrac) => {
      const resolved = model.resolveWrite(next, snapRadiusFrac ? { snapRadiusFrac } : null);
      if (resolved == null) return;
      if (bindExpr != null) ctx.surface.writeBinding(bindExpr, resolved, ctx.scope);
      if (onChangeExpr != null) ctx.surface.runHandler(onChangeExpr, ctx.scope, resolved);
      ctx.requestRender();
    };
    const commitInterval = (a, b, anchor, snapRadiusFrac) => {
      const pair = model.resolveIntervalWrite(a, b, anchor, snapRadiusFrac ? { snapRadiusFrac } : null);
      if (!pair) return;
      if (bindExpr != null) ctx.surface.writeBinding(bindExpr, pair, ctx.scope);
      if (onChangeExpr != null) ctx.surface.runHandler(onChangeExpr, ctx.scope, pair);
      ctx.requestRender();
    };
    const commitExactInterval = (pair) => {
      if (!pair || pair.length !== 2) return;
      if (bindExpr != null) ctx.surface.writeBinding(bindExpr, pair, ctx.scope);
      if (onChangeExpr != null) ctx.surface.runHandler(onChangeExpr, ctx.scope, pair);
      ctx.requestRender();
    };

    const col = h('div', 'rk-control rk-slider rk-slider-' + model.mode + (isInterval ? ' rk-slider-interval' : '') + (disabled ? ' is-disabled' : ''));
    const header = h('div', 'rk-slider-header');
    const labelEl = h('div', 'rk-slider-label');
    if (label !== '') {
      renderInlineMathText(labelEl, label, { wrap: 'span', style: { fontSize: fontSizePx(12.5, ctx) } });
    }
    const pill = h('span', 'rk-value-pill' + (isInterval && bindBoundsExpr != null ? ' has-brk' : ''));
    pill.style.fontSize = fontSizePx(12, ctx);
    if (isInterval && bindBoundsExpr != null && props.valueText == null) {
      const lBtn = h('button', 'rk-sl-brk' + (bounds.leftOpen ? ' is-open' : ''), null, leftBrk);
      lBtn.type = 'button';
      lBtn.title = bounds.leftOpen ? '左开（点击切为左闭）' : '左闭（点击切为左开）';
      lBtn.addEventListener('click', (ev) => { ev.stopPropagation(); commitBounds(!bounds.leftOpen, bounds.rightOpen); });
      const mid = h('span', 'rk-sl-mid', null, fmtVal(model.currentRange[0]) + ', ' + fmtVal(model.currentRange[1]));
      const rBtn = h('button', 'rk-sl-brk' + (bounds.rightOpen ? ' is-open' : ''), null, rightBrk);
      rBtn.type = 'button';
      rBtn.title = bounds.rightOpen ? '右开（点击切为右闭）' : '右闭（点击切为右开）';
      rBtn.addEventListener('click', (ev) => { ev.stopPropagation(); commitBounds(bounds.leftOpen, !bounds.rightOpen); });
      pill.append(lBtn, mid, rBtn);
      if (unit) pill.appendChild(document.createTextNode(unit));
    } else {
      pill.textContent = valueText;
    }
    header.appendChild(labelEl);
    header.appendChild(pill);
    col.appendChild(header);

    // Compact custom slim track + 14px circular thumb(s)
    const trackWrap = h('div', 'rk-sl-wrap');
    const rail = h('div', 'rk-sl-rail');
    const fill = h('div', 'rk-sl-fill');
    const fStart = isInterval ? model.fracOf(model.currentRange[0]) : 0;
    const fEnd = isInterval ? model.fracOf(model.currentRange[1]) : model.fracOf(model.current);
    fill.style.left = (fStart * 100).toFixed(3) + '%';
    fill.style.width = Math.max(0, (fEnd - fStart) * 100).toFixed(3) + '%';
    if (isInterval && allowPan && !disabled) fill.classList.add('pannable');
    rail.appendChild(fill);

    // Forbidden intervals & isolated forbidden points (from fit={v => ...})
    if ((model.forbiddenRanges && model.forbiddenRanges.length > 0) ||
      (model.forbiddenPoints && model.forbiddenPoints.length > 0)) {
      const fLayer = h('div', 'rk-sl-forbid-layer');
      for (const [fA, fB] of model.forbiddenRanges || []) {
        const seg = h('span', 'rk-sl-forbid-range');
        seg.style.left = (fA * 100).toFixed(3) + '%';
        seg.style.width = Math.max(0.8, (fB - fA) * 100).toFixed(3) + '%';
        seg.title = '禁选区间';
        fLayer.appendChild(seg);
      }
      for (const fp of model.forbiddenPoints || []) {
        const pt = h('span', 'rk-sl-forbid-pt');
        pt.style.left = (fp.frac * 100).toFixed(3) + '%';
        pt.title = '禁选点 (' + fmtVal(fp.value) + ')';
        fLayer.appendChild(pt);
      }
      rail.appendChild(fLayer);
    }

    // Subtle micro-ticks ONLY for discrete sliders with <= 20 steps
    if (!isContinuous && model.tickCount >= 2 && model.tickCount <= 20) {
      const ticks = h('div', 'rk-sl-ticks');
      for (let i = 0; i <= model.tickCount; i++) {
        const f = i / model.tickCount;
        const dot = h('span', 'rk-sl-dot' + (f >= fStart - 1e-6 && f <= fEnd + 1e-6 ? ' on' : ''));
        dot.style.left = (f * 100).toFixed(3) + '%';
        ticks.appendChild(dot);
      }
      rail.appendChild(ticks);
    }

    // Subtle snap / pole markers (poles are displayed but do NOT snap!)
    const snaps = Array.isArray(model.snaps) ? model.snaps : [];
    const snappedA = model.snapAt ? (isInterval ? model.snapAt(model.currentRange[0]) : null) : null;
    const snappedB = model.snapAt ? (isInterval ? model.snapAt(model.currentRange[1]) : model.snapAt(model.current)) : null;
    if (snaps.length > 0) {
      const snapLayer = h('div', 'rk-sl-snaps');
      for (const sp of snaps) {
        const sf = model.fracOf(sp.value);
        const onFill = sf >= fStart - 1e-6 && sf <= fEnd + 1e-6;
        const hit = (snappedA && snappedA.value === sp.value) || (snappedB && snappedB.value === sp.value);
        const mk = h('span', 'rk-sl-snap is-' + sp.kind + (onFill ? ' on' : '') + (hit ? ' hit' : ''));
        mk.style.left = (sf * 100).toFixed(3) + '%';
        const suffix = sp.kind === 'pole' ? ' · 极点不吸附' : '';
        if (sp.label || suffix) mk.title = (sp.label || '特征点') + ' (' + fmtVal(sp.value) + ')' + suffix;
        snapLayer.appendChild(mk);
      }
      rail.appendChild(snapLayer);
    }
    trackWrap.appendChild(rail);

    const makeThumb = (which, frac, cur, ariaTitle, isOpen, snapped) => {
      const th = h('div', 'rk-sl-thumb' + (isOpen ? ' is-open' : ' is-closed') + (snapped ? ' is-snapped is-snap-' + snapped.kind : ''));
      th.style.left = (frac * 100).toFixed(3) + '%';
      th.setAttribute('role', 'slider');
      th.setAttribute('tabindex', disabled ? '-1' : '0');
      th.setAttribute('aria-label', ariaTitle + (isInterval ? (isOpen ? '（开端点，不含）' : '（闭端点，包含）') : '') + (snapped && snapped.label ? ' · 吸附 ' + snapped.label : ''));
      th.setAttribute('aria-valuemin', String(range.min));
      th.setAttribute('aria-valuemax', String(range.max));
      th.setAttribute('aria-valuenow', String(cur));
      th.setAttribute('aria-valuetext', valueText);
      th.setAttribute('data-rk-focus', ctx.path + ':sl:' + which);
      if (!disabled) {
        th.addEventListener('keydown', (ev) => {
          const dir = ev.key === 'ArrowRight' || ev.key === 'ArrowUp' ? 1 : ev.key === 'ArrowLeft' || ev.key === 'ArrowDown' ? -1 : 0;
          if (!dir && ev.key !== 'Home' && ev.key !== 'End') return;
          ev.preventDefault();
          const mult = ev.shiftKey ? 10 : 1;
          if (isInterval) {
            const [a, b] = model.currentRange;
            const deltaF = isContinuous ? dir * 0.01 * mult : 0;
            if (ev.key === 'Home') commitInterval(which === 'start' ? range.min : a, which === 'end' ? range.min : b, which);
            else if (ev.key === 'End') commitInterval(which === 'start' ? range.max : a, which === 'end' ? range.max : b, which);
            else if (isContinuous) {
              if (which === 'start') commitInterval(model.valAt(model.fracOf(a) + deltaF), b, 'start');
              else commitInterval(a, model.valAt(model.fracOf(b) + deltaF), 'end');
            } else {
              if (which === 'start') commitInterval(a + dir * model.step * mult, b, 'start');
              else commitInterval(a, b + dir * model.step * mult, 'end');
            }
          } else {
            if (ev.key === 'Home') commitScalar(range.min);
            else if (ev.key === 'End') commitScalar(range.max);
            else if (isContinuous) commitScalar(model.valAt(model.fracOf(model.current) + dir * 0.01 * mult));
            else commitScalar(model.current + dir * model.step * mult);
          }
        });
      }
      return th;
    };

    if (isInterval) {
      rail.appendChild(makeThumb('start', fStart, model.currentRange[0], (label || '区间') + ' 起点', bounds.leftOpen, snappedA));
      rail.appendChild(makeThumb('end', fEnd, model.currentRange[1], (label || '区间') + ' 终点', bounds.rightOpen, snappedB));
    } else {
      rail.appendChild(makeThumb('single', fEnd, model.current, label || 'slider', false, snappedB));
    }

    if (!disabled) {
      trackWrap.addEventListener('pointerdown', (ev) => {
        if (ev.button != null && ev.button !== 0) return;
        ev.preventDefault();
        const rect = rail.getBoundingClientRect();
        if (rect.width <= 0) return;
        const fracAt = (clientX) => Math.max(0, Math.min(1, (clientX - rect.left) / rect.width));
        const snapRad = Math.max(0.01, Math.min(0.022, 5.5 / rect.width));
        const downF = fracAt(ev.clientX);
        if (!isInterval) {
          const apply = (e) => {
            const raw = model.valAt(fracAt(e.clientX));
            commitScalar(raw, snaps.length > 0 ? snapRad : 0);
          };
          apply(ev);
          const stop = () => {
            root.removeEventListener('pointermove', apply);
            root.removeEventListener('pointerup', stop);
            root.removeEventListener('pointercancel', stop);
          };
          root.addEventListener('pointermove', apply);
          root.addEventListener('pointerup', stop);
          root.addEventListener('pointercancel', stop);
        } else {
          const initPair = model.currentRange.slice();
          const dStartPx = Math.abs((downF - fStart) * rect.width);
          const dEndPx = Math.abs((downF - fEnd) * rect.width);
          const gapPx = (fEnd - fStart) * rect.width;
          let dragMode = null;
          if (dStartPx <= 16 && dEndPx <= 16 && gapPx < 24) {
            dragMode = 'pending';
          } else if (dStartPx <= 16 && dStartPx <= dEndPx) {
            dragMode = 'start';
          } else if (dEndPx <= 16) {
            dragMode = 'end';
          } else if (allowPan && downF > fStart && downF < fEnd && gapPx >= 28) {
            dragMode = 'pan';
          } else {
            dragMode = dStartPx <= dEndPx ? 'start' : 'end';
          }
          const downX = ev.clientX;
          const move = (e) => {
            const curF = fracAt(e.clientX);
            if (dragMode === 'pending') {
              if (Math.abs(e.clientX - downX) < 3) return;
              dragMode = e.clientX < downX ? 'start' : 'end';
            }
            if (dragMode === 'pan') {
              let nextPair = model.panInterval(initPair, curF - downF);
              if (!nextPair) return;
              if (snaps.length > 0 && model.applySnap) {
                const tight = snapRad * 0.55;
                const sA = model.applySnap(nextPair[0], tight);
                const sB = model.applySnap(nextPair[1], tight);
                if (sA.snap) nextPair = model.panInterval(initPair, model.fracOf(sA.value) - model.fracOf(initPair[0])) || nextPair;
                else if (sB.snap) nextPair = model.panInterval(initPair, model.fracOf(sB.value) - model.fracOf(initPair[1])) || nextPair;
              }
              commitExactInterval(nextPair);
            } else if (dragMode === 'start') {
              const raw = model.valAt(curF);
              commitInterval(raw, initPair[1], 'start', snaps.length > 0 ? snapRad : 0);
            } else {
              const raw = model.valAt(curF);
              commitInterval(initPair[0], raw, 'end', snaps.length > 0 ? snapRad : 0);
            }
          };
          if (dragMode === 'start' || dragMode === 'end') move(ev);
          const stop = () => {
            root.removeEventListener('pointermove', move);
            root.removeEventListener('pointerup', stop);
            root.removeEventListener('pointercancel', stop);
          };
          root.addEventListener('pointermove', move);
          root.addEventListener('pointerup', stop);
          root.addEventListener('pointercancel', stop);
        }
      });
    }
    col.appendChild(trackWrap);

    const hasPresets = Array.isArray(props.presets);
    const rawMarks = hasPresets ? props.presets : Array.isArray(props.marks) ? props.marks : [];
    const safeMarks = [];
    for (const m of rawMarks) {
      if (!m || typeof m !== 'object') continue;
      if (isInterval && Array.isArray(m.value) && m.value.length === 2) {
        const a = Expr.toDouble(m.value[0]);
        const b = Expr.toDouble(m.value[1]);
        if (Number.isFinite(a) && Number.isFinite(b)) {
          safeMarks.push({ pair: [a, b], label: m.label != null ? String(m.label) : fmtVal(a) + '~' + fmtVal(b) });
        }
      } else if (!isInterval) {
        const mv = Expr.toDouble(m.value);
        if (Number.isFinite(mv)) safeMarks.push({ value: mv, frac: model.fracOf(mv), label: m.label != null ? String(m.label) : Expr.formatNum(mv) });
      }
    }
    if (safeMarks.length > 0) {
      // Single-value `marks` align to actual numeric coordinates along the track when labels fit without colliding.
      const usePositionedMarks = !hasPresets && !isInterval && safeMarks.length >= 2 && safeMarks.length <= 6 &&
        safeMarks.every((mk) => mk.label.length <= 10) && (() => {
          const sorted = safeMarks.slice().sort((a, b) => a.frac - b.frac);
          for (let i = 1; i < sorted.length; i++) {
            if (sorted[i].frac - sorted[i - 1].frac < 0.14) return false;
          }
          return true;
        })();
      if (usePositionedMarks) {
        const marksTrack = h('div', 'rk-slider-marks-positioned');
        for (const mk of safeMarks) {
          const active = Math.abs(model.current - mk.value) <= (isContinuous ? (range.max - range.min) * 0.008 : model.step / 2);
          const btn = h('button', 'rk-mark-pos' + (active ? ' active' : '') + (mk.frac <= 0.06 ? ' at-start' : mk.frac >= 0.94 ? ' at-end' : ''), null, mk.label);
          btn.type = 'button';
          btn.style.left = (mk.frac * 100).toFixed(2) + '%';
          btn.style.fontSize = fontSizePx(11, ctx);
          btn.disabled = disabled;
          btn.addEventListener('click', () => commitScalar(mk.value));
          marksTrack.appendChild(btn);
        }
        col.appendChild(marksTrack);
      } else {
        const marksRow = h('div', 'rk-slider-marks');
        for (const mk of safeMarks) {
          const active = isInterval
            ? Math.abs(model.fracOf(model.currentRange[0]) - model.fracOf(mk.pair[0])) < 0.015 &&
              Math.abs(model.fracOf(model.currentRange[1]) - model.fracOf(mk.pair[1])) < 0.015
            : Math.abs(model.current - mk.value) <= (isContinuous ? (range.max - range.min) * 0.008 : model.step / 2);
          const chip = h('button', 'rk-mark' + (active ? ' active' : ''), null, mk.label);
          chip.type = 'button';
          chip.style.fontSize = fontSizePx(11, ctx);
          chip.disabled = disabled;
          chip.addEventListener('click', () => {
            if (isInterval) commitInterval(mk.pair[0], mk.pair[1]);
            else commitScalar(mk.value);
          });
          marksRow.appendChild(chip);
        }
        col.appendChild(marksRow);
      }
    }
    return col;
  }

  function renderSegmented(node, props, ctx) {
    const rawOpts = Array.isArray(props.options) ? props.options : [];
    const items = [];
    for (const opt of rawOpts) {
      if (opt == null) continue;
      if (typeof opt === 'string') items.push({ v: opt, label: opt });
      else if (typeof opt === 'number') items.push({ v: opt, label: Expr.formatNum(opt) });
      else if (typeof opt === 'object' && !Array.isArray(opt)) {
        if (opt.value == null) continue;
        items.push({ v: opt.value, label: opt.label != null ? String(opt.label) : String(opt.value) });
      }
    }
    if (items.length === 0) return null;
    const activeVal = props.value;
    const bindExpr = findBindExpr(node, 'value');
    const changeExpr = findHandlerExpr(node, 'change');
    const small = String(props.size || '') === 'sm';
    const fillWidth = Object.prototype.hasOwnProperty.call(props, 'block') ? Expr.isTruthy(props.block) : !ctx.inRow;
    const select = (v) => {
      if (bindExpr != null) ctx.surface.writeBinding(bindExpr, v, ctx.scope);
      if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, v);
      ctx.requestRender();
    };
    const wrap = h('div', 'rk-segmented');
    const gap = 6;
    const fs = clamp(ctx.fontScale || 1, 1, 1.35);
    const minPillWidth = 76 * fs;
    const makePill = (item) => {
      const active = String(activeVal) === String(item.v) ||
        (typeof activeVal === 'number' && typeof item.v === 'number' && activeVal === item.v);
      const pill = h('button', 'rk-seg-pill' + (active ? ' active' : '') + (small ? ' sm' : ''), null, item.label);
      pill.type = 'button';
      pill.style.minHeight = '44px';
      pill.style.fontSize = fontSizePx(small ? 12 : 13, ctx);
      pill.setAttribute('role', 'tab');
      pill.setAttribute('aria-selected', active ? 'true' : 'false');
      pill.addEventListener('click', () => select(item.v));
      return pill;
    };
    if (!fillWidth) {
      wrap.classList.add('rk-seg-flow');
      wrap.style.gap = px(gap);
      items.forEach((it) => wrap.appendChild(makePill(it)));
      return wrap;
    }
    const n = items.length;
    const perItem = (ctx.width - gap * Math.max(0, n - 1)) / n;
    let cols;
    if (ctx.width < minPillWidth * 2 + gap && items.some((it) => it.label.length >= 4)) cols = 1;
    else if ((n >= 4 && items.some((it) => it.label.length >= 4)) || perItem < minPillWidth) cols = 2;
    else cols = n;
    cols = Math.max(1, cols);
    wrap.style.display = 'grid';
    wrap.style.gap = px(gap);
    wrap.style.gridTemplateColumns = 'repeat(' + cols + ',minmax(0,1fr))';
    items.forEach((it) => wrap.appendChild(makePill(it)));
    return wrap;
  }

  function renderButton(node, props, ctx) {
    const variant = props.variant != null ? String(props.variant).toLowerCase() : 'outline';
    const tone = props.tone != null ? String(props.tone).toLowerCase() : 'default';
    const small = String(props.size || '').toLowerCase() === 'sm';
    const disabled = Expr.isTruthy(props.disabled);
    const block = Expr.isTruthy(props.block);
    const iconName = props.icon != null ? String(props.icon) : null;
    const clickExpr = findHandlerExpr(node, 'click');
    const label = collectPlainText(node.children, ctx);
    const semantic = tone === 'accent' ? ctx.palette.accent : tone === 'success' ? ctx.palette.success :
      tone === 'warning' ? ctx.palette.warning : tone === 'danger' ? ctx.palette.danger :
        (ctx.dark ? '#334155' : '#1e293b');
    let bg, fg, border;
    if (disabled) {
      bg = ctx.dark ? '#222b3d' : '#e8edf4';
      fg = ctx.dark ? '#b8c4d9' : '#475569';
      border = ctx.dark ? '#465066' : '#cbd5e1';
    } else if (variant === 'solid') {
      bg = semantic;
      fg = bestTextOn(semantic, ctx.palette);
      border = 'transparent';
    } else if (variant === 'soft') {
      const tint = tone === 'default' ? ctx.palette.onSurface : semantic;
      bg = tone === 'default' ? withAlpha(ctx.palette.muted, 0.85) : withAlpha(semantic, ctx.dark ? 0.20 : 0.14);
      fg = tint;
      border = tone === 'default' ? ctx.palette.border : withAlpha(semantic, 0.28);
    } else if (variant === 'ghost') {
      bg = 'transparent';
      fg = tone === 'default' ? ctx.palette.onSurface : semantic;
      border = 'transparent';
    } else {
      bg = ctx.dark ? 'rgba(255,255,255,0.05)' : 'rgba(255,255,255,0.55)';
      fg = tone === 'default' ? ctx.palette.onSurface : semantic;
      border = tone === 'default' ? ctx.palette.border : withAlpha(semantic, 0.45);
    }
    const btn = h('button', 'rk-button rk-button-' + variant);
    btn.type = 'button';
    btn.style.minHeight = '44px';
    btn.style.background = bg;
    if (border !== 'transparent' || disabled) btn.style.border = '0.9px solid ' + border;
    btn.style.color = fg;
    btn.style.justifyContent = block ? 'center' : 'center';
    if (block) btn.style.width = '100%';
    btn.disabled = disabled || clickExpr == null;
    if (disabled) btn.setAttribute('aria-disabled', 'true');
    if (iconName) btn.appendChild(iconElement(iconName, small ? 13 : 15, fg, 'line'));
    if (label !== '') {
      const span = h('span', 'rk-button-label', null, label);
      span.style.fontSize = fontSizePx(small ? 12 : 13, ctx);
      btn.appendChild(span);
    }
    if (clickExpr != null && !disabled) {
      btn.addEventListener('click', () => {
        ctx.surface.runHandler(clickExpr, ctx.scope, null, 'USER_BUTTON', ctx.onExportPng);
        ctx.requestRender();
      });
    }
    return btn;
  }

  function renderStepper(node, props, ctx) {
    const onWarn = (msg) => { if (ctx.surface && ctx.surface.warnRuntime) ctx.surface.warnRuntime(msg); };
    const model = NumberRange.resolveRikkaStepperModel(props, onWarn);
    const step = model.step;
    const curVal = model.current;
    const label = props.label != null ? String(props.label) : '';
    const unit = props.unit != null ? String(props.unit) : '';
    const bindExpr = findBindExpr(node, 'value');
    const changeExpr = findHandlerExpr(node, 'change');
    const write = (next, dir) => {
      const rounded = model.resolveWrite(next, dir);
      if (rounded == null) return;
      if (bindExpr != null) ctx.surface.writeBinding(bindExpr, rounded, ctx.scope);
      if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, rounded);
      ctx.requestRender();
    };
    const leading = h('div', 'rk-stepper-label');
    if (label !== '') renderInlineMathText(leading, label, { wrap: 'span', style: { fontSize: fontSizePx(13.5, ctx) } });
    const trailing = h('div', 'rk-stepper-pill');
    const dec = h('button', 'rk-step-btn', null, '−');
    dec.type = 'button';
    dec.style.minHeight = '44px';
    dec.style.minWidth = '44px';
    dec.disabled = !model.canDecrease;
    dec.setAttribute('aria-label', label ? 'Decrease ' + label : 'Decrease');
    dec.addEventListener('click', () => write(curVal - step, -1));
    const valueEl = h('span', 'rk-step-value', null, Expr.formatNum(curVal) + (unit !== '' ? ' ' + unit : ''));
    valueEl.style.fontSize = fontSizePx(13.5, ctx);
    const inc = h('button', 'rk-step-btn', null, '+');
    inc.type = 'button';
    inc.style.minHeight = '44px';
    inc.style.minWidth = '44px';
    inc.disabled = !model.canIncrease;
    inc.setAttribute('aria-label', label ? 'Increase ' + label : 'Increase');
    inc.addEventListener('click', () => write(curVal + step, 1));
    trailing.appendChild(dec);
    trailing.appendChild(valueEl);
    trailing.appendChild(inc);
    const wrap = keyValueRow(leading, trailing, { gap: 8, minLead: 78, trailCanWrap: false, alignStackedTrailEnd: label !== '' });
    wrap.classList.add('rk-control', 'rk-stepper');
    return wrap;
  }

  function renderToggle(node, props, ctx) {
    const checked = Expr.isTruthy(props.checked);
    const label = props.label != null ? String(props.label) : '';
    const desc = props.description != null ? String(props.description) : '';
    const bindExpr = findBindExpr(node, 'checked');
    const changeExpr = findHandlerExpr(node, 'change');
    const flip = (next) => {
      if (bindExpr != null) ctx.surface.writeBinding(bindExpr, next, ctx.scope);
      if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, next);
      ctx.requestRender();
    };
    const leading = h('div', 'rk-toggle-label');
    if (label !== '') {
      const l = h('div', 'rk-toggle-title');
      renderInlineMathText(l, label, { wrap: 'span', style: { fontSize: fontSizePx(13.5, ctx) } });
      leading.appendChild(l);
    }
    if (desc !== '') {
      const d = h('div', 'rk-toggle-desc');
      renderInlineMathText(d, desc, { wrap: 'span', style: { fontSize: fontSizePx(12, ctx) } });
      leading.appendChild(d);
    }
    const trailing = h('span', 'rk-switch' + (checked ? ' on' : ''));
    trailing.setAttribute('role', 'switch');
    trailing.setAttribute('aria-checked', checked ? 'true' : 'false');
    trailing.appendChild(h('span', 'rk-switch-thumb'));
    const row = keyValueRow(leading, trailing, { gap: 12, minLead: 84, trailCanWrap: false, alignStackedTrailEnd: true });
    row.classList.add('rk-control', 'rk-toggle');
    row.setAttribute('role', 'switch');
    row.setAttribute('aria-checked', checked ? 'true' : 'false');
    row.addEventListener('click', () => flip(!checked));
    return row;
  }

  function renderMetricRow(props, ctx) {
    const label = props.label != null ? String(props.label) : '';
    const rawValue = props.value;
    const value = Expr.displayValue(rawValue) != null ? Expr.displayValue(rawValue) : (rawValue == null ? '' : String(rawValue));
    const sub = props.sub != null ? String(props.sub) : '';
    const iconName = props.icon != null ? String(props.icon) : null;
    const valColor = toneColor(props.tone, ctx.palette, ctx.palette.onSurface);
    const leading = h('div', 'rk-metric-lead');
    const labelRow = h('div', 'rk-metric-label-row');
    if (iconName) labelRow.appendChild(iconElement(iconName, 14, ctx.palette.onSurfaceVariant, 'line'));
    const labelEl = h('span', 'rk-metric-label');
    renderInlineMathText(labelEl, label, { wrap: 'span', style: { fontSize: fontSizePx(13, ctx), color: ctx.palette.onSurfaceVariant } });
    labelRow.appendChild(labelEl);
    leading.appendChild(labelRow);
    if (sub !== '') {
      const subEl = h('div', 'rk-metric-sub');
      renderInlineMathText(subEl, sub, { wrap: 'span', style: { fontSize: fontSizePx(11.5, ctx), color: withAlpha(ctx.palette.onSurfaceVariant, 0.8) } });
      leading.appendChild(subEl);
    }
    const trailing = h('div', 'rk-metric-value');
    renderInlineMathText(trailing, value, { wrap: 'span', style: { fontSize: fontSizePx(13.5, ctx), fontWeight: '600', color: valColor, fontVariantNumeric: 'tabular-nums' } });
    const row = keyValueRow(leading, trailing, { gap: 10, minLead: iconName ? 102 : 82, trailCanWrap: true });
    row.classList.add('rk-metric-row');
    return row;
  }

  function renderCallout(node, props, ctx) {
    const tone = props.tone != null ? String(props.tone).toLowerCase() : 'info';
    const title = props.title != null ? String(props.title) : '';
    const iconName = props.icon != null ? String(props.icon) : (
      tone === 'success' ? 'circle-check' : tone === 'warning' ? 'triangle-alert' :
        tone === 'danger' ? 'circle-x' : (tone === 'neutral' || tone === 'accent') ? 'sparkles' : 'info'
    );
    const accent = tone === 'success' ? ctx.palette.success : tone === 'warning' ? ctx.palette.warning :
      tone === 'danger' ? ctx.palette.danger : (tone === 'neutral' || tone === 'accent') ? ctx.palette.accent : ctx.palette.info;
    const box = h('div', 'rk-callout');
    box.style.background = withAlpha(accent, ctx.dark ? 0.13 : 0.08);
    box.style.borderColor = withAlpha(accent, ctx.dark ? 0.34 : 0.25);
    box.appendChild(iconElement(iconName, 18, accent, 'line'));
    const body = h('div', 'rk-callout-body');
    if (title !== '') {
      const t = h('div', 'rk-callout-title');
      renderInlineMathText(t, title, { wrap: 'span', style: { fontSize: fontSizePx(13.5, ctx), fontWeight: '600', color: ctx.palette.onSurface } });
      body.appendChild(t);
    }
    renderInlineFlow(body, node.children, Object.assign({}, ctx, { inRow: false }));
    box.appendChild(body);
    return box;
  }

  function renderProgress(props, ctx) {
    const maxRaw = Expr.toDouble(props.max);
    const maxVal = Number.isFinite(maxRaw) && maxRaw > 0 ? maxRaw : 100;
    const curRaw = Expr.toDouble(props.value);
    const curVal = Number.isFinite(curRaw) ? curRaw : 0;
    const pct = clamp(curVal / maxVal, 0, 1);
    const label = props.label != null ? String(props.label) : '';
    const valueText = props.valueText != null ? String(props.valueText) : Math.round(pct * 100) + '%';
    const tone = props.tone != null ? String(props.tone).toLowerCase() : 'accent';
    const colors = tone === 'success' ? [ctx.palette.success, withAlpha(ctx.palette.success, 0.8)] :
      tone === 'warning' ? [ctx.palette.warning, withAlpha(ctx.palette.warning, 0.8)] :
        tone === 'danger' ? [ctx.palette.danger, withAlpha(ctx.palette.danger, 0.8)] :
          tone === 'info' ? [ctx.palette.info, ctx.palette.accent] :
            [ctx.palette.accent, withAlpha(ctx.palette.accent, 0.65)];
    const col = h('div', 'rk-control rk-progress');
    if (label !== '' || valueText !== '') {
      const lead = h('div', 'rk-progress-label');
      if (label !== '') renderInlineMathText(lead, label, { wrap: 'span', style: { fontSize: fontSizePx(13, ctx), color: ctx.palette.onSurface } });
      const trail = h('div', 'rk-progress-value', null, valueText);
      trail.style.fontSize = fontSizePx(13, ctx);
      const row = keyValueRow(lead, trail, { gap: 8, minLead: 78, trailCanWrap: true });
      col.appendChild(row);
    }
    const track = h('div', 'rk-progress-track');
    const fill = h('div', 'rk-progress-fill');
    fill.style.width = (pct * 100).toFixed(2) + '%';
    fill.style.background = 'linear-gradient(90deg,' + colors[0] + ',' + colors[1] + ')';
    if (!(props.animate != null && !Expr.isTruthy(props.animate))) fill.style.transition = 'width 200ms ease';
    track.appendChild(fill);
    col.appendChild(track);
    return col;
  }

  function renderStat(props, ctx) {
    const label = props.label != null ? String(props.label) : '';
    const rawVal = props.value;
    const valueText = Expr.displayValue(rawVal) != null ? Expr.displayValue(rawVal) : (rawVal == null ? '' : String(rawVal));
    const unit = props.unit != null ? String(props.unit) : '';
    const delta = props.delta != null ? String(props.delta) : '';
    const trend = props.trend != null ? String(props.trend).toLowerCase() : '';
    const caption = props.caption != null ? String(props.caption) : '';
    const iconName = props.icon != null ? String(props.icon) : null;
    const toneStr = props.tone != null ? String(props.tone) : null;
    const valColor = toneColor(toneStr, ctx.palette, ctx.palette.onSurface);
    const iconTint = toneStr && !['default', 'muted', 'foreground'].includes(toneStr.toLowerCase()) ? valColor : ctx.palette.onSurfaceVariant;
    const col = h('div', 'rk-stat');
    if (label !== '' || iconName) {
      const lr = h('div', 'rk-stat-label-row');
      if (iconName) lr.appendChild(iconElement(iconName, 14, iconTint, 'line'));
      if (label !== '') {
        const l = h('span', 'rk-stat-label');
        renderInlineMathText(l, label, { wrap: 'span', style: { fontSize: fontSizePx(12, ctx), fontWeight: '500', color: ctx.palette.onSurfaceVariant } });
        lr.appendChild(l);
      }
      col.appendChild(lr);
    }
    const val = h('div', 'rk-stat-value');
    renderInlineMathText(val, valueText + (unit !== '' ? ' ' + unit : ''), { wrap: 'span', style: { fontSize: fontSizePx(22, ctx), fontWeight: '700', color: valColor, fontVariantNumeric: 'tabular-nums' } });
    col.appendChild(val);
    if (delta !== '' || caption !== '') {
      const foot = h('div', 'rk-stat-foot');
      if (delta !== '') {
        const color = trend === 'up' ? ctx.palette.success : trend === 'down' ? ctx.palette.danger : ctx.palette.onSurfaceVariant;
        const arrow = trend === 'up' ? '↑ ' : trend === 'down' ? '↓ ' : '';
        const d = h('span', 'rk-stat-delta');
        renderInlineMathText(d, arrow + delta, { wrap: 'span', style: { fontSize: fontSizePx(12, ctx), fontWeight: '600', color } });
        foot.appendChild(d);
      }
      if (caption !== '') {
        const c = h('span', 'rk-stat-caption');
        renderInlineMathText(c, caption, { wrap: 'span', style: { fontSize: fontSizePx(11.5, ctx), color: withAlpha(ctx.palette.onSurfaceVariant, 0.85) } });
        foot.appendChild(c);
      }
      col.appendChild(foot);
    }
    return col;
  }

  function renderNumber(props, ctx) {
    const v = Expr.toDouble(props.value);
    const unit = props.unit != null ? String(props.unit) : '';
    const txt = Number.isFinite(v) ? Expr.formatNum(v) + unit : '';
    const el = h('span', 'rk-number', null, txt);
    el.style.fontSize = fontSizePx(15, ctx);
    el.style.fontWeight = '600';
    el.style.color = ctx.palette.onSurface;
    el.style.fontVariantNumeric = 'tabular-nums';
    if (Expr.isTruthy(props.animate)) el.dataset.animate = 'true';
    return el;
  }

  function renderSkeleton(props) {
    const el = h('div', 'rk-skeleton');
    el.style.height = px(spacingDp(props.height, 24));
    return el;
  }

  function renderCodeBlock(node, props, ctx) {
    const code = props.code != null ? String(props.code) : collectPlainText(node.children, ctx);
    const lang = props.lang != null ? String(props.lang) : '';
    const wrap = h('div', 'rk-codeblock');
    const pre = h('pre', 'rk-md-pre');
    pre.setAttribute('data-scroll-x', '1');
    const codeEl = h('code', null, null, code);
    if (lang) codeEl.dataset.lang = lang;
    pre.appendChild(codeEl);
    if (lang) pre.appendChild(h('span', 'rk-code-lang', null, lang));
    wrap.appendChild(pre);
    return wrap;
  }

  // ===================== DataTable / SourceList =====================

  // Android runtime bounds Compose rows/columns (100-row pages, max 500 rows x 20 columns)
  // and keeps full sorted rows for CSV export; this simulator renders small sample datasets
  // directly in DOM and deliberately does not emulate Compose SubcomposeLayout cost.
  function renderDataTable(props, ctx) {
    const rawRows = (Array.isArray(props.data) ? props.data : []).filter((r) => r && typeof r === 'object' && !Array.isArray(r));
    let rawCols = null;
    if (Array.isArray(props.columns)) {
      rawCols = [];
      for (const c of props.columns) {
        if (typeof c === 'string') rawCols.push({ key: c, label: c, format: null, color: null });
        else if (c && typeof c === 'object' && c.key != null) {
          rawCols.push({
            key: String(c.key),
            label: c.label != null ? String(c.label) : String(c.key),
            format: Expr.isPureArrow(c.format) ? c.format : null,
            color: Expr.isPureArrow(c.color) || typeof c.color === 'string' ? c.color : null,
          });
        }
      }
    }
    if (!rawCols) {
      rawCols = rawRows.length > 0 ? Object.keys(rawRows[0]).map((k) => ({ key: k, label: k, format: null, color: null })) : [];
    }
    if (rawCols.length === 0) return null;
    const sortable = props.sortable == null || Expr.isTruthy(props.sortable);
    const stateKey = ctx.path + ':table-sort';
    let sortState = ctx.localState.get(stateKey) || { key: null, desc: false };
    const rows = sortState.key == null ? rawRows.slice() : Ordering.sortedByKey(rawRows, sortState.desc, (r) => r[sortState.key]);
    const exportable = Expr.isTruthy(props.exportable);
    const numericCols = new Set();
    for (const c of rawCols) {
      const vals = rawRows.map((r) => r[c.key]).filter((v) => v != null);
      if (vals.length > 0 && vals.every((v) => typeof v === 'number' && Number.isFinite(v))) {
        numericCols.add(c.key);
      }
    }
    const col = h('div', 'rk-datatable');
    if (rows.length === 0) {
      const empty = h('div', 'rk-table-empty');
      const iconWrap = h('div', 'rk-table-empty-icon');
      iconWrap.appendChild(iconElement('table', 22, ctx.palette.mutedForeground, 'line'));
      empty.appendChild(iconWrap);
      const emptyTitle = h('div', 'rk-table-empty-title', null, '暂无数据');
      emptyTitle.style.fontSize = fontSizePx(13.5, ctx);
      const emptyDesc = h('div', 'rk-table-empty-desc', null, '当前没有可显示的记录');
      emptyDesc.style.fontSize = fontSizePx(12, ctx);
      empty.appendChild(emptyTitle);
      empty.appendChild(emptyDesc);
      col.appendChild(empty);
      return col;
    }
    if (exportable && rows.length > 0) {
      const bar = h('div', 'rk-table-export-row');
      const btn = h('button', 'rk-pill-button', null, '导出 CSV');
      btn.type = 'button';
      btn.appendChild(iconElement('download', 12, ctx.palette.accent, 'line'));
      btn.addEventListener('click', () => {
        const csv = DataBridge.toCsv(rows, rawCols.map((c) => [c.key, c.label]));
        ctx.surface.onExportCard('csv', rows);
        if (ctx.instance.options.onEvent) ctx.instance.options.onEvent({ type: 'csv', detail: { csv, rows: rows.length } });
        ctx.instance.showToast('模拟导出 CSV（' + rows.length + ' 行）');
      });
      bar.appendChild(btn);
      col.appendChild(bar);
    }
    const scroller = h('div', 'rk-table-scroll');
    scroller.setAttribute('data-scroll-x', '1');
    const table = h('table', 'rk-data-table');
    const thead = h('thead');
    const trh = h('tr');
    for (const c of rawCols) {
      const th = h('th');
      const isNumCol = numericCols.has(c.key);
      if (isNumCol) {
        th.classList.add('rk-num');
        th.style.textAlign = 'right';
      }
      th.style.minWidth = '78px';
      th.style.maxWidth = '210px';
      const label = h('span', 'rk-th-label');
      renderInlineMathText(label, c.label, { wrap: 'span', style: { fontSize: fontSizePx(12.5, ctx), fontWeight: '600', color: ctx.palette.onSurface } });
      th.appendChild(label);
      if (sortable) {
        th.classList.add('sortable');
        if (sortState.key === c.key) th.appendChild(h('span', 'rk-sort-arrow', null, sortState.desc ? '↓' : '↑'));
        th.addEventListener('click', () => {
          if (sortState.key === c.key) {
            if (sortState.desc) sortState = { key: null, desc: false };
            else sortState = { key: c.key, desc: true };
          } else sortState = { key: c.key, desc: false };
          ctx.localState.set(stateKey, sortState);
          ctx.requestRender();
        });
      }
      trh.appendChild(th);
    }
    thead.appendChild(trh);
    table.appendChild(thead);
    const tbody = h('tbody');
    for (const row of rows) {
      const tr = h('tr');
      for (const c of rawCols) {
        const td = h('td');
        const raw = row[c.key];
        if (numericCols.has(c.key)) td.classList.add('rk-num');
        let cellTone = null;
        if (c.color != null) {
          if (Expr.isPureArrow(c.color)) {
            try {
              const cr = Expr.withFreshStepBudget(() => c.color.call([raw, row]));
              if (cr != null && String(cr).trim() !== '') cellTone = toneColor(cr, ctx.palette, null);
            } catch (_) {}
          } else {
            cellTone = toneColor(c.color, ctx.palette, null);
          }
        }
        let formatted = null;
        if (c.format != null) {
          try {
            const fr = Expr.withFreshStepBudget(() => c.format.call([raw, row]));
            const disp = Expr.displayValue(fr);
            if (disp != null) formatted = disp;
          } catch (_) {}
        }
        if (formatted != null) {
          renderInlineMathText(td, formatted, {
            wrap: 'span',
            style: {
              fontSize: fontSizePx(13, ctx),
              color: cellTone || ctx.palette.onSurface,
              fontVariantNumeric: 'tabular-nums',
              fontWeight: cellTone ? '600' : (numericCols.has(c.key) ? '500' : '400'),
            },
          });
        } else if (typeof raw === 'boolean') {
          const badge = h('span', 'rk-bool ' + (raw ? 'is-true' : 'is-false'));
          badge.style.fontSize = fontSizePx(13, ctx);
          const dot = h('span', 'rk-bool-dot');
          dot.style.background = cellTone || (raw ? ctx.palette.success : ctx.palette.mutedForeground);
          badge.appendChild(dot);
          badge.appendChild(h('span', null, null, raw ? '是' : '否'));
          td.appendChild(badge);
        } else if (raw == null) {
          const dash = h('span', 'rk-cell-empty', null, '—');
          dash.style.fontSize = fontSizePx(13, ctx);
          td.appendChild(dash);
        } else {
          const cell = Expr.displayValue(raw) != null ? Expr.displayValue(raw) : String(raw);
          renderInlineMathText(td, cell, {
            wrap: 'span',
            style: {
              fontSize: fontSizePx(13, ctx),
              color: cellTone || ctx.palette.onSurface,
              fontVariantNumeric: 'tabular-nums',
              fontWeight: cellTone ? '600' : (numericCols.has(c.key) ? '500' : '400'),
            },
          });
        }
        tr.appendChild(td);
      }
      tbody.appendChild(tr);
    }
    table.appendChild(tbody);
    scroller.appendChild(table);
    col.appendChild(scroller);
    return col;
  }

  function renderSourceList(props, ctx) {
    const items = [];
    for (const entry of Array.isArray(props.items) ? props.items : []) {
      if (!entry || typeof entry !== 'object' || Array.isArray(entry)) continue;
      const url = normalizeExternalUrl(entry.url == null ? null : String(entry.url));
      if (url === '') continue;
      const domain = entry.domain != null && String(entry.domain).trim() !== '' ? String(entry.domain) : DataBridge.extractDomain(url);
      const title = entry.title != null && String(entry.title).trim() !== '' ? String(entry.title) : domain;
      items.push({ domain, title, url });
    }
    if (items.length === 0) return null;
    const wrap = h('div', 'rk-sourcelist');
    for (const it of items) {
      const chip = h('button', 'rk-source-chip');
      chip.type = 'button';
      const d = h('span', 'rk-source-domain', null, it.domain);
      d.style.color = ctx.palette.accent;
      const t = h('span', 'rk-source-title', null, it.title);
      chip.appendChild(d);
      chip.appendChild(t);
      chip.appendChild(iconElement('external-link', 11, ctx.palette.onSurfaceVariant, 'line'));
      chip.title = it.url;
      chip.addEventListener('click', () => ctx.instance.noteOpen(it.url, 'SourceList'));
      wrap.appendChild(chip);
    }
    return wrap;
  }

  // ===================== Collapsible / Tabs / TextInput =====================

  function renderCollapsible(node, props, ctx) {
    const title = props.title != null ? String(props.title) : '';
    const badge = props.badge != null && String(props.badge).trim() !== '' ? String(props.badge) : null;
    const iconName = props.icon != null && String(props.icon).trim() !== '' ? String(props.icon) : null;
    const defaultOpen = Expr.isTruthy(props.defaultOpen);
    const bindExpr = findBindExpr(node, 'open');
    const changeExpr = findHandlerExpr(node, 'change');
    const controlled = Object.prototype.hasOwnProperty.call(props, 'open') || bindExpr != null;
    const stateKey = ctx.path + ':collapsible';
    if (!ctx.localState.has(stateKey)) ctx.localState.set(stateKey, { open: defaultOpen });
    const st = ctx.localState.get(stateKey);
    const isOpen = controlled ? Expr.isTruthy(props.open) : st.open;
    const toggle = () => {
      const next = !isOpen;
      st.open = next;
      if (bindExpr != null) ctx.surface.writeBinding(bindExpr, next, ctx.scope);
      if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, next);
      ctx.requestRender();
    };
    const box = h('div', 'rk-collapsible');
    const head = h('button', 'rk-collapsible-head');
    head.type = 'button';
    head.setAttribute('aria-expanded', isOpen ? 'true' : 'false');
    if (iconName) head.appendChild(iconElement(iconName, 16, ctx.palette.accent, 'line'));
    const titleEl = h('span', 'rk-collapsible-title');
    renderInlineMathText(titleEl, title, { wrap: 'span', style: { fontSize: fontSizePx(13.5, ctx), fontWeight: '600', color: ctx.palette.onSurface } });
    head.appendChild(titleEl);
    if (badge != null) head.appendChild(h('span', 'rk-collapsible-badge', null, badge));
    const chev = iconElement('chevron-down', 16, ctx.palette.onSurfaceVariant, 'line');
    chev.classList.add('rk-chevron' + (isOpen ? ' open' : ''));
    head.appendChild(chev);
    head.addEventListener('click', toggle);
    box.appendChild(head);
    if (isOpen) {
      const body = h('div', 'rk-collapsible-body');
      renderBlockSequence(body, node.children, Object.assign({}, ctx, { inRow: false, width: Math.max(120, ctx.width - 24) }));
      box.appendChild(body);
    }
    return box;
  }

  function renderTabs(node, props, ctx) {
    const flattened = flattenFlowEntries(node.children, ctx, false, ctx.path + '/tabs');
    let tabs = [];
    for (const entry of flattened) {
      if (entry.node.t === 'Element' && entry.node.name === 'Tab') {
        const cProps = evalPropsMap(entry.node, entry.ctx);
        const v = cProps.value != null && String(cProps.value) !== '' ? String(cProps.value) :
          (cProps.label != null && String(cProps.label) !== '' ? String(cProps.label) : null);
        if (v == null) continue;
        const lbl = cProps.label != null && String(cProps.label) !== '' ? String(cProps.label) : v;
        tabs.push({
          value: v,
          label: lbl,
          icon: cProps.icon != null && String(cProps.icon).trim() !== '' ? String(cProps.icon) : null,
          badge: cProps.badge != null && String(cProps.badge).trim() !== '' ? String(cProps.badge) : null,
          bodyNodes: entry.node.children,
          bodyCtx: Object.assign({}, entry.ctx, { inRow: false }),
        });
      }
    }
    if (tabs.length === 0 && Array.isArray(props.options)) {
      for (const item of props.options) {
        if (typeof item === 'string') tabs.push({ value: item, label: item, icon: null, badge: null, bodyNodes: [], bodyCtx: ctx });
        else if (typeof item === 'number') {
          const s = Expr.formatNum(item);
          tabs.push({ value: s, label: s, icon: null, badge: null, bodyNodes: [], bodyCtx: ctx });
        } else if (item && typeof item === 'object' && item.value != null) {
          tabs.push({
            value: String(item.value),
            label: item.label != null ? String(item.label) : String(item.value),
            icon: item.icon != null ? String(item.icon) : null,
            badge: item.badge != null ? String(item.badge) : null,
            bodyNodes: [],
            bodyCtx: ctx,
          });
        }
      }
    }
    if (tabs.length === 0) return null;
    const bindExpr = findBindExpr(node, 'value');
    const changeExpr = findHandlerExpr(node, 'change');
    const controlledVal = props.value != null ? String(props.value) : null;
    const stateKey = ctx.path + ':tabs';
    if (!ctx.localState.has(stateKey)) ctx.localState.set(stateKey, { value: controlledVal != null ? controlledVal : tabs[0].value });
    const st = ctx.localState.get(stateKey);
    const currentVal = controlledVal != null ? controlledVal : st.value;
    const activeTab = tabs.find((t) => t.value === currentVal) || tabs[0];
    const select = (v) => {
      st.value = v;
      if (bindExpr != null) ctx.surface.writeBinding(bindExpr, v, ctx.scope);
      if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, v);
      ctx.requestRender();
    };
    const col = h('div', 'rk-tabs');
    const bar = h('div', 'rk-tabs-bar');
    bar.setAttribute('data-scroll-x', '1');
    for (const tab of tabs) {
      const isSelected = tab.value === activeTab.value;
      const pill = h('button', 'rk-tab-pill' + (isSelected ? ' active' : ''));
      pill.type = 'button';
      pill.setAttribute('role', 'tab');
      pill.setAttribute('aria-selected', isSelected ? 'true' : 'false');
      if (tab.icon) pill.appendChild(iconElement(tab.icon, 14, isSelected ? ctx.palette.onPrimary : ctx.palette.onSurfaceVariant, 'line'));
      const txt = h('span', 'rk-tab-label', null, tab.label);
      txt.style.fontSize = fontSizePx(12.5, ctx);
      pill.appendChild(txt);
      if (tab.badge) pill.appendChild(h('span', 'rk-tab-badge', null, tab.badge));
      pill.addEventListener('click', () => select(tab.value));
      bar.appendChild(pill);
    }
    col.appendChild(bar);
    if (activeTab.bodyNodes.length > 0) {
      const body = h('div', 'rk-tab-body');
      renderBlockSequence(body, activeTab.bodyNodes, Object.assign({}, activeTab.bodyCtx, { width: ctx.width }));
      col.appendChild(body);
    }
    return col;
  }

  function renderTextInput(node, props, ctx) {
    const label = props.label != null ? String(props.label) : '';
    const inputType = props.type != null ? String(props.type).toLowerCase() : 'text';
    const isNumber = inputType === 'number';
    const prefix = props.prefix != null ? String(props.prefix) : '';
    const suffix = props.suffix != null ? String(props.suffix) : '';
    const placeholder = props.placeholder != null ? String(props.placeholder) : '';
    const bindExpr = findBindExpr(node, 'value');
    const changeExpr = findHandlerExpr(node, 'change');
    const rawVal = props.value;
    const externalStr = rawVal == null ? '' : (typeof rawVal === 'number' ? Expr.formatNum(rawVal) : String(rawVal));
    const fitFn = Expr.isPureArrow(props.fit) ? props.fit : null;
    const onWarn = (msg) => { if (ctx.surface && ctx.surface.warnRuntime) ctx.surface.warnRuntime(msg); };
    const stateKey = ctx.path + ':textinput';
    if (!ctx.localState.has(stateKey)) ctx.localState.set(stateKey, { text: externalStr, focused: false, invalid: false });
    const st = ctx.localState.get(stateKey);
    if (!st.focused) st.text = externalStr;
    const emitText = (next, applyFitNow) => {
      st.text = next;
      st.invalid = false;
      let emitted;
      if (isNumber) {
        const cleaned = next.trim();
        if (cleaned === '' || cleaned === '-' || cleaned === '.') {
          if (applyFitNow && fitFn) {
            st.text = externalStr;
            st.invalid = true;
            ctx.requestRender();
          }
          return;
        }
        const parsed = Number(cleaned);
        if (!Number.isFinite(parsed)) return;
        emitted = parsed;
      } else {
        emitted = next;
      }
      if (applyFitNow && fitFn) {
        const fitRes = NumberRange.evalTextFit(fitFn, emitted, isNumber, onWarn);
        if (fitRes.rejected) {
          st.text = externalStr;
          st.invalid = true;
          ctx.requestRender();
          return;
        }
        emitted = fitRes.value;
        st.text = typeof emitted === 'number' ? Expr.formatNum(emitted) : String(emitted);
      }
      if (bindExpr != null) ctx.surface.writeBinding(bindExpr, emitted, ctx.scope);
      if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, emitted);
      ctx.requestRender();
    };
    const col = h('div', 'rk-control rk-textinput');
    if (label !== '') {
      const lab = h('div', 'rk-textinput-label');
      renderInlineMathText(lab, label, { wrap: 'span', style: { fontSize: fontSizePx(12.5, ctx), fontWeight: '500', color: ctx.palette.onSurfaceVariant } });
      col.appendChild(lab);
    }
    const box = h('div', 'rk-textinput-box' + (st.focused ? ' focused' : '') + (st.invalid ? ' is-invalid' : ''));
    if (inputType === 'search') box.appendChild(iconElement('search', 15, ctx.palette.onSurfaceVariant, 'line'));
    if (prefix !== '') box.appendChild(h('span', 'rk-textinput-affix', null, prefix));
    const input = document.createElement('input');
    input.type = isNumber ? 'text' : (inputType === 'search' ? 'search' : 'text');
    input.className = 'rk-textinput';
    input.value = st.text;
    input.placeholder = placeholder;
    input.setAttribute('data-rk-focus', ctx.path);
    input.readOnly = bindExpr == null && changeExpr == null;
    if (isNumber) input.inputMode = 'decimal';
    input.addEventListener('focus', () => {
      st.focused = true;
      st.invalid = false;
      box.classList.remove('is-invalid');
    });
    input.addEventListener('blur', () => {
      if (!st.focused) return;
      st.focused = false;
      if (fitFn) {
        const cur = input.value;
        queueMicrotask(() => {
          if (!ctx.instance.destroyed) emitText(cur, true);
        });
      }
    });
    input.addEventListener('keydown', (ev) => {
      if (ev.key === 'Enter' && fitFn) {
        ev.preventDefault();
        const cur = input.value;
        st.focused = false;
        queueMicrotask(() => {
          if (!ctx.instance.destroyed) emitText(cur, true);
        });
      }
    });
    input.addEventListener('input', () => {
      const raw = input.value;
      if (isNumber) {
        if (raw === '' || /^-?\d*\.?\d*$/.test(raw)) {
          if (fitFn) { st.text = raw; st.invalid = false; }
          else emitText(raw, false);
        } else {
          input.value = st.text;
        }
      } else {
        if (fitFn) { st.text = raw; st.invalid = false; }
        else emitText(raw, false);
      }
    });
    box.appendChild(input);
    if (suffix !== '') box.appendChild(h('span', 'rk-textinput-affix', null, suffix));
    if (st.text !== '' && !isNumber) {
      const clear = h('button', 'rk-textinput-clear');
      clear.type = 'button';
      clear.setAttribute('aria-label', '清空文本');
      clear.appendChild(iconElement('x', 17, ctx.palette.onSurfaceVariant, 'line'));
      clear.addEventListener('click', () => emitText('', !!fitFn));
      box.appendChild(clear);
    }
    col.appendChild(box);
    return col;
  }

  // ===================== Steps / Flashcard / Quiz / QRCode / Gauge =====================

  function renderSteps(node, ctx) {
    const entries = flattenFlowEntries(node.children, ctx, false, ctx.path + '/steps')
      .filter((e) => e.node.t === 'Element' && e.node.name === 'Step');
    if (entries.length === 0) return null;
    const col = h('div', 'rk-steps');
    entries.forEach((entry, idx) => {
      const el = entry.node;
      const props = evalPropsMap(el, entry.ctx);
      const item = renderStepItem(el, props, itemCtx(entry.ctx), idx + 1, idx === entries.length - 1);
      col.appendChild(item);
    });
    return col;
  }
  function itemCtx(c) {
    return Object.assign({}, c, { inRow: false });
  }

  function renderStepItem(node, props, ctx, stepNumber, isLast) {
    const title = props.title != null ? String(props.title) : '';
    const status = props.status != null ? String(props.status).toLowerCase() : 'pending';
    const time = props.time != null && String(props.time).trim() !== '' ? String(props.time) : null;
    const iconName = props.icon != null && String(props.icon).trim() !== '' ? String(props.icon) : null;
    let nodeColor;
    if (status === 'done' || status === 'success') nodeColor = ctx.palette.success;
    else if (status === 'active' || status === 'running') nodeColor = ctx.palette.accent;
    else if (status === 'warn' || status === 'warning') nodeColor = ctx.palette.warning;
    else if (status === 'error' || status === 'danger') nodeColor = ctx.palette.danger;
    else nodeColor = withAlpha(ctx.palette.onSurfaceVariant, 0.55);
    const row = h('div', 'rk-step-row');
    const rail = h('div', 'rk-step-rail');
    const circle = h('div', 'rk-step-circle', null, null);
    circle.style.borderColor = nodeColor;
    if (['done', 'success', 'warn', 'warning', 'error', 'danger'].includes(status)) {
      circle.style.background = withAlpha(nodeColor, 0.18);
    } else if (['active', 'running'].includes(status)) {
      circle.style.background = withAlpha(nodeColor, 0.22);
      circle.style.borderWidth = '1.8px';
    }
    if (iconName) circle.appendChild(iconElement(iconName, 12, nodeColor, 'line'));
    else if (status === 'done' || status === 'success') circle.textContent = '✓';
    else if (status === 'warn' || status === 'warning') circle.textContent = '!';
    else if (status === 'error' || status === 'danger') circle.textContent = '×';
    else if (status === 'active' || status === 'running') circle.appendChild(h('span', 'rk-step-dot'));
    else circle.textContent = String(stepNumber);
    circle.style.color = nodeColor;
    rail.appendChild(circle);
    if (!isLast) {
      const line = h('div', 'rk-step-line');
      line.style.height = px(node.children.length > 0 ? 36 : 20);
      if (status === 'done' || status === 'success') line.style.background = withAlpha(nodeColor, 0.45);
      rail.appendChild(line);
    }
    row.appendChild(rail);
    const content = h('div', 'rk-step-content');
    const headRow = h('div', 'rk-step-head');
    if (title !== '') {
      const t = h('span', 'rk-step-title');
      renderInlineMathText(t, title, {
        wrap: 'span',
        style: {
          fontSize: fontSizePx(13.5, ctx),
          fontWeight: (status === 'active' || status === 'running') ? '700' : '600',
          color: status === 'pending' ? ctx.palette.onSurfaceVariant : ctx.palette.onSurface,
        },
      });
      headRow.appendChild(t);
    }
    if (time != null) {
      const tm = h('span', 'rk-step-time', null, time);
      tm.style.fontSize = fontSizePx(11, ctx);
      headRow.appendChild(tm);
    }
    content.appendChild(headRow);
    if (node.children.length > 0) {
      const body = h('div', 'rk-step-body');
      renderBlockSequence(body, node.children, ctx);
      content.appendChild(body);
    }
    row.appendChild(content);
    if (isLast) row.classList.add('rk-step-last');
    return row;
  }

  function renderFlashcard(node, props, ctx) {
    const front = props.front != null ? String(props.front) : '';
    const back = props.back != null ? String(props.back) : '';
    const hint = props.hint != null && String(props.hint).trim() !== '' ? String(props.hint) : null;
    const tag = props.tag != null && String(props.tag).trim() !== '' ? String(props.tag) : null;
    const bindExpr = findBindExpr(node, 'flipped');
    const flipExpr = findHandlerExpr(node, 'flip');
    const controlled = Object.prototype.hasOwnProperty.call(props, 'flipped') || bindExpr != null;
    const stateKey = ctx.path + ':flashcard';
    if (!ctx.localState.has(stateKey)) ctx.localState.set(stateKey, { flipped: false, showHint: false });
    const st = ctx.localState.get(stateKey);
    const isFlipped = controlled ? Expr.isTruthy(props.flipped) : st.flipped;
    const flip = () => {
      const next = !isFlipped;
      st.flipped = next;
      if (bindExpr != null) ctx.surface.writeBinding(bindExpr, next, ctx.scope);
      if (flipExpr != null) ctx.surface.runHandler(flipExpr, ctx.scope, next);
      ctx.requestRender();
    };
    const box = h('div', 'rk-flashcard' + (isFlipped ? ' flipped' : ''));
    box.setAttribute('role', 'button');
    const top = h('div', 'rk-flashcard-top');
    const badge = h('span', 'rk-flashcard-badge', null, isFlipped ? 'A' : (tag || 'Q'));
    badge.style.color = isFlipped ? ctx.palette.success : ctx.palette.accent;
    badge.style.background = withAlpha(isFlipped ? ctx.palette.success : ctx.palette.accent, ctx.dark ? 0.20 : 0.12);
    const hintTap = h('span', 'rk-flashcard-tap');
    hintTap.appendChild(iconElement('rotate-ccw', 12, ctx.palette.onSurfaceVariant, 'line'));
    hintTap.appendChild(h('span', null, null, '点击翻转'));
    top.appendChild(badge);
    top.appendChild(hintTap);
    box.appendChild(top);
    const text = h('div', 'rk-flashcard-text');
    renderInlineMathText(text, isFlipped ? back : front, { wrap: 'span', style: { fontSize: fontSizePx(isFlipped ? 14 : 15.5, ctx), lineHeight: '1.45', fontWeight: isFlipped ? '400' : '600', color: ctx.palette.onSurface } });
    box.appendChild(text);
    if (!isFlipped && hint != null) {
      if (st.showHint) {
        const hEl = h('div', 'rk-flashcard-hint', null, hint);
        hEl.style.color = ctx.palette.accent;
        hEl.style.background = withAlpha(ctx.palette.accent, ctx.dark ? 0.14 : 0.08);
        hEl.addEventListener('click', (ev) => ev.stopPropagation());
        box.appendChild(hEl);
      } else {
        const btn = h('button', 'rk-flashcard-hint-btn', null, '显示提示');
        btn.type = 'button';
        btn.addEventListener('click', (ev) => {
          ev.stopPropagation();
          st.showHint = true;
          ctx.requestRender();
        });
        box.appendChild(btn);
      }
    }
    box.addEventListener('click', flip);
    return box;
  }

  function renderQuiz(node, props, ctx) {
    const question = props.question != null ? String(props.question) : '';
    const explanation = props.explanation != null && String(props.explanation).trim() !== '' ? String(props.explanation) : null;
    const rawOpts = Array.isArray(props.options) ? props.options : [];
    const options = [];
    rawOpts.forEach((item, idx) => {
      if (typeof item === 'string') options.push({ v: item, label: item });
      else if (typeof item === 'number') {
        const s = Expr.formatNum(item);
        options.push({ v: s, label: s });
      } else if (item && typeof item === 'object' && !Array.isArray(item)) {
        const v = item.value != null ? String(item.value) : String(idx);
        options.push({ v, label: item.label != null ? String(item.label) : v });
      }
    });
    if (question === '' || options.length === 0) return null;
    const rawAnswer = props.answer;
    let correctIndex;
    if (typeof rawAnswer === 'number') {
      const idx = Expr.kotlinToInt(rawAnswer);
      correctIndex = idx >= 0 && idx < options.length ? idx : -1;
    } else {
      const ansStr = rawAnswer == null ? '' : String(rawAnswer).trim();
      const found = options.findIndex((o) => o.v.toLowerCase() === ansStr.toLowerCase() || o.label.toLowerCase() === ansStr.toLowerCase());
      if (found >= 0) correctIndex = found;
      else {
        const asInt = /^[+-]?\d+$/.test(ansStr) ? parseInt(ansStr, 10) : NaN;
        correctIndex = Number.isFinite(asInt) && asInt >= 0 && asInt < options.length ? asInt : -1;
      }
    }
    const stateKey = ctx.path + ':quiz';
    if (!ctx.localState.has(stateKey)) ctx.localState.set(stateKey, { selected: null });
    const st = ctx.localState.get(stateKey);
    const onAnswerExpr = findHandlerExpr(node, 'answer') || findHandlerExpr(node, 'change');
    const answered = st.selected != null;
    const isCorrect = answered && correctIndex >= 0 && st.selected === correctIndex;
    const box = h('div', 'rk-quiz');
    const q = h('div', 'rk-quiz-question');
    renderInlineMathText(q, question, { wrap: 'span', style: { fontSize: fontSizePx(14.5, ctx), fontWeight: '600', color: ctx.palette.onSurface, lineHeight: '1.45' } });
    box.appendChild(q);
    options.forEach((opt, idx) => {
      const isChosen = st.selected === idx;
      const isRightOpt = idx === correctIndex;
      const btn = h('button', 'rk-quiz-option');
      btn.type = 'button';
      btn.disabled = answered;
      btn.setAttribute('role', 'button');
      btn.setAttribute('aria-selected', isChosen ? 'true' : 'false');
      if (answered) btn.classList.add('answered');
      if (answered && correctIndex < 0 && isChosen) btn.classList.add('neutral-chosen');
      else if (answered && isRightOpt) btn.classList.add('correct');
      else if (answered && isChosen && !isRightOpt) btn.classList.add('wrong');
      if (answered && !isRightOpt && !isChosen) btn.classList.add('dimmed');
      const letter = h('span', 'rk-quiz-letter', null,
        answered && isChosen && correctIndex < 0 ? '●' :
          answered && isRightOpt ? '✓' :
            answered && isChosen && !isRightOpt ? '×' : String.fromCharCode(65 + idx));
      const lab = h('span', 'rk-quiz-option-label');
      renderInlineMathText(lab, opt.label, { wrap: 'span', style: { fontSize: fontSizePx(14, ctx) } });
      btn.appendChild(letter);
      btn.appendChild(lab);
      if (!answered) {
        btn.addEventListener('click', () => {
          st.selected = idx;
          const right = correctIndex >= 0 ? idx === correctIndex : null;
          if (onAnswerExpr != null) {
            ctx.surface.runHandler(onAnswerExpr, ctx.scope, { index: idx, value: opt.v, correct: right });
          }
          ctx.requestRender();
        });
      }
      box.appendChild(btn);
    });
    if (answered) {
      const foot = h('div', 'rk-quiz-foot');
      if (correctIndex >= 0) {
        const verdict = h('span', 'rk-quiz-verdict', null, isCorrect ? '回答正确' : '回答错误');
        verdict.style.color = isCorrect ? ctx.palette.success : ctx.palette.danger;
        foot.appendChild(verdict);
      }
      const retry = h('button', 'rk-text-btn rk-quiz-retry', null, '重试');
      retry.type = 'button';
      retry.addEventListener('click', () => {
        st.selected = null;
        ctx.requestRender();
      });
      foot.appendChild(retry);
      box.appendChild(foot);
      if (explanation != null) {
        const ex = h('div', 'rk-quiz-explanation');
        renderInlineMathText(ex, explanation, { wrap: 'span', style: { fontSize: fontSizePx(12.5, ctx), color: ctx.palette.onSurfaceVariant } });
        box.appendChild(ex);
      }
    }
    return box;
  }

  function renderQRCode(props, ctx) {
    const value = props.value != null ? String(props.value) : '';
    if (value.trim() === '') return null;
    const label = props.label != null && String(props.label).trim() !== '' ? String(props.label) : null;
    const sizeRaw = Expr.toDouble(props.size);
    const sizeDp = Number.isFinite(sizeRaw) && sizeRaw > 0 ? clamp(sizeRaw, 96, 260) : 160;
    const col = h('div', 'rk-qrcode');
    const box = h('div', 'rk-qrcode-box');
    const svg = svgEl('svg', { width: sizeDp, height: sizeDp, viewBox: '0 0 29 29', 'shape-rendering': 'crispEdges' });
    svg.appendChild(svgEl('rect', { x: 0, y: 0, width: 29, height: 29, fill: '#ffffff' }));
    let seed = 2166136261;
    for (let i = 0; i < value.length; i++) {
      seed ^= value.charCodeAt(i);
      seed = Math.imul(seed, 16777619) >>> 0;
    }
    function nextBit() {
      seed ^= seed << 13; seed >>>= 0;
      seed ^= seed >>> 17;
      seed ^= seed << 5; seed >>>= 0;
      return (seed & 1) === 1;
    }
    const grid = [];
    for (let y = 0; y < 25; y++) {
      grid.push([]);
      for (let x = 0; x < 25; x++) grid[y].push(nextBit());
    }
    function finder(x0, y0) {
      for (let y = 0; y < 7; y++) for (let x = 0; x < 7; x++) {
        const edge = x === 0 || y === 0 || x === 6 || y === 6;
        const inner = x >= 2 && x <= 4 && y >= 2 && y <= 4;
        grid[y0 + y][x0 + x] = edge || inner;
      }
    }
    finder(0, 0); finder(18, 0); finder(0, 18);
    for (let y = 0; y < 25; y++) for (let x = 0; x < 25; x++) {
      if (grid[y][x]) svg.appendChild(svgEl('rect', { x: x + 2, y: y + 2, width: 1, height: 1, fill: '#0f172a' }));
    }
    svg.setAttribute('aria-label', 'QR Code: ' + value);
    box.appendChild(svg);
    col.appendChild(box);
    if (label != null) col.appendChild(h('div', 'rk-qrcode-label', null, label));
    return col;
  }

  function renderGauge(props, ctx) {
    const model = NumberRange.resolveRikkaGaugeModel(props);
    const range = model.range;
    const clamped = model.current;
    const frac = model.fraction;
    const label = props.label != null ? String(props.label) : '';
    const unit = props.unit != null ? String(props.unit) : '';
    const rawZones = Array.isArray(props.zones) ? props.zones : [];
    const zones = [];
    for (const z of rawZones) {
      if (!z || typeof z !== 'object') continue;
      const to = Expr.toDouble(z.to != null ? z.to : z.max);
      if (!Number.isFinite(to)) continue;
      const col = toneColor(z.color != null ? z.color : z.tone, ctx.palette, ctx.palette.accent);
      zones.push({ to: range.clamp(to), color: col, label: z.label != null ? String(z.label) : null });
    }
    zones.sort((a, b) => a.to - b.to);
    let effectiveZones = zones;
    if (effectiveZones.length === 0) {
      effectiveZones = [
        { to: range.valueAt(0.5), color: ctx.palette.success, label: null },
        { to: range.valueAt(0.8), color: ctx.palette.warning, label: null },
        { to: range.max, color: ctx.palette.danger, label: null },
      ];
    }
    const activeZone = effectiveZones.find((z) => clamped <= z.to) || effectiveZones[effectiveZones.length - 1];
    const needleColor = activeZone.color;
    const col = h('div', 'rk-gauge');
    const arcBox = h('div', 'rk-gauge-arcbox');
    const svg = svgEl('svg', { viewBox: '0 0 240 132', width: '100%', height: '132', preserveAspectRatio: 'xMidYMax meet' });
    const strokeW = 14;
    const diameter = Math.max(80, Math.min(240 - strokeW * 2, (132 - strokeW) * 2));
    const radius = diameter / 2;
    const cx = 120;
    const cy = 132 - 14;
    const arcTopLeftX = cx - radius;
    const arcTopLeftY = cy - radius;
    function describeArc(startFrac, endFrac) {
      const a0 = Math.PI + startFrac * Math.PI;
      const a1 = Math.PI + endFrac * Math.PI;
      const x0 = cx + radius * Math.cos(a0);
      const y0 = cy + radius * Math.sin(a0);
      const x1 = cx + radius * Math.cos(a1);
      const y1 = cy + radius * Math.sin(a1);
      const largeArc = Math.abs(endFrac - startFrac) * 180 > 180 ? 1 : 0;
      return 'M ' + x0 + ' ' + y0 + ' A ' + radius + ' ' + radius + ' 0 ' + largeArc + ' 1 ' + x1 + ' ' + y1;
    }
    let prevFrac = 0;
    for (const z of effectiveZones) {
      const endFracRaw = range.fraction(z.to);
      const endFrac = clamp(endFracRaw, prevFrac, 1);
      const sweep = (endFrac - prevFrac) * 180;
      if (sweep > 0.5) {
        const startAngle = 180 + prevFrac * 180;
        const endAngle = startAngle + Math.max(0.5, sweep - 1.5);
        svg.appendChild(svgEl('path', {
          d: arcPath(cx, cy, radius, startAngle, endAngle),
          fill: 'none', stroke: withAlpha(z.color, 0.26), 'stroke-width': strokeW, 'stroke-linecap': 'butt',
        }));
      }
      prevFrac = endFrac;
    }
    if (frac > 0.005) {
      svg.appendChild(svgEl('path', {
        d: arcPath(cx, cy, radius, 180, 180 + frac * 180),
        fill: 'none', stroke: needleColor, 'stroke-width': strokeW, 'stroke-linecap': 'round',
      }));
    }
    const angleRad = Math.PI + frac * Math.PI;
    const tipX = cx + radius * Math.cos(angleRad);
    const tipY = cy + radius * Math.sin(angleRad);
    svg.appendChild(svgEl('circle', { cx: tipX, cy: tipY, r: 6, fill: '#ffffff' }));
    svg.appendChild(svgEl('circle', { cx: tipX, cy: tipY, r: 3.8, fill: needleColor }));
    arcBox.appendChild(svg);
    const readout = h('div', 'rk-gauge-readout');
    readout.appendChild(h('div', 'rk-gauge-value', null, Expr.formatNum(clamped) + (unit !== '' ? ' ' + unit : '')));
    const sub = activeZone.label != null && activeZone.label.trim() !== '' ? activeZone.label : label;
    if (sub !== '') {
      const subEl = h('div', 'rk-gauge-sub', null, sub);
      subEl.style.color = activeZone.label != null && activeZone.label.trim() !== '' ? needleColor : ctx.palette.onSurfaceVariant;
      readout.appendChild(subEl);
    }
    arcBox.appendChild(readout);
    col.appendChild(arcBox);
    const scale = h('div', 'rk-gauge-scale');
    scale.appendChild(h('span', null, null, Expr.formatNum(range.min)));
    if (label !== '' && activeZone.label != null && activeZone.label.trim() !== '') scale.appendChild(h('span', null, null, label));
    else scale.appendChild(h('span'));
    scale.appendChild(h('span', null, null, Expr.formatNum(range.max)));
    col.appendChild(scale);
    return col;
  }

  function arcPath(cx, cy, r, startDeg, endDeg) {
    const a0 = startDeg * Math.PI / 180;
    const a1 = endDeg * Math.PI / 180;
    const x0 = cx + r * Math.cos(a0);
    const y0 = cy + r * Math.sin(a0);
    const x1 = cx + r * Math.cos(a1);
    const y1 = cy + r * Math.sin(a1);
    const large = Math.abs(endDeg - startDeg) > 180 ? 1 : 0;
    return 'M ' + x0.toFixed(3) + ' ' + y0.toFixed(3) + ' A ' + r.toFixed(3) + ' ' + r.toFixed(3) +
      ' 0 ' + large + ' 1 ' + x1.toFixed(3) + ' ' + y1.toFixed(3);
  }

  // ===================== Charts =====================

  function formatCompactTick(v) {
    if (!Number.isFinite(v)) return '';
    const a = Math.abs(v);
    if (a >= 1000000) return (v / 1000000).toFixed(1) + 'M';
    if (a >= 1000) return (v / 1000).toFixed(1) + 'K';
    return Expr.formatNum(Math.round(v * 10) / 10);
  }

  function computeChartYRange(type, values, includeZero = null) {
    const finite = values.filter((v) => Number.isFinite(v));
    if (finite.length === 0) return [0, 1];
    const dataMin = Math.min(...finite);
    const dataMax = Math.max(...finite);
    const normType = String(type).toLowerCase();
    const forceZero = includeZero != null ? includeZero : !['line', 'spark', 'sparkline'].includes(normType);
    if (forceZero) {
      const lo = Math.min(0, dataMin);
      let hi = Math.max(0, dataMax);
      if (hi - lo <= 1e-9) hi = lo + 1;
      return [lo, hi];
    }
    const span = dataMax - dataMin;
    const pad = span > 1e-9 ? span * 0.1 : Math.max(Math.abs(dataMax) * 0.1, 1);
    return [dataMin - pad, dataMax + pad];
  }

  function parseChartData(rawData, xKeyProp, yProp, namesProp, colorsProp, palette) {
    if (!Array.isArray(rawData)) return { labels: [], series: [] };
    const rows = [];
    rawData.forEach((item, idx) => {
      if (item && typeof item === 'object' && !Array.isArray(item)) rows.push(Object.assign({}, item));
      else if (typeof item === 'number') {
        const obj = {};
        obj.label = String(idx + 1);
        obj.value = item;
        rows.push(obj);
      }
    });
    if (rows.length === 0) return { labels: [], series: [] };
    const first = rows[0];
    const keys = Object.keys(first);
    const xKey = (xKeyProp != null && String(xKeyProp).trim() !== '') ? String(xKeyProp) :
      (keys.find((k) => typeof first[k] === 'string') || keys[0] || 'label');
    let yKeys;
    if (Array.isArray(yProp)) {
      yKeys = yProp.filter((s) => s != null && String(s).trim() !== '').map((s) => String(s));
    } else if (typeof yProp === 'string') {
      yKeys = yProp.trim() !== '' ? [yProp] : [];
    } else {
      yKeys = keys.filter((k) => k !== xKey && typeof first[k] === 'number');
    }
    if (yKeys.length === 0) yKeys = keys.filter((k) => k !== xKey).slice(0, 1);
    const names = namesProp && typeof namesProp === 'object' && !Array.isArray(namesProp) ? namesProp : null;
    const customColors = Array.isArray(colorsProp) ? colorsProp : null;
    const labels = rows.map((r) => (r[xKey] == null ? '' : String(r[xKey])));
    const series = yKeys.map((key, idx) => {
      const label = names && names[key] != null ? String(names[key]) : key;
      const color = resolveSvgColor(customColors && customColors[idx] != null ? String(customColors[idx]) : null, palette) ||
        palette.chartColors[idx % palette.chartColors.length];
      const vals = rows.map((row) => {
        const d = Expr.toDouble(row[key]);
        return Number.isFinite(d) ? d : 0;
      });
      return { key, label, color, values: vals };
    });
    return { labels, series };
  }

  function renderChart(props, ctx, node) {
    const type = props.type != null ? String(props.type) : 'bar';
    const heightRaw = Expr.toDouble(props.height);
    const heightDp = Number.isFinite(heightRaw) && heightRaw > 0 ? heightRaw : 0;
    const parsed = parseChartData(props.data, props.x != null ? String(props.x) : null, props.y,
      props.names, props.colors, ctx.palette);
    const unclosedStreaming = ctx.streaming && node && !node.closed;
    const col = h('div', 'rk-chart');
    if (parsed.labels.length === 0 || parsed.series.length === 0) {
      const empty = h('div', 'rk-chart-empty', null, unclosedStreaming ? '正在生成图表…' : '暂无图表数据');
      col.appendChild(empty);
      if (unclosedStreaming) col.appendChild(shimmerBar());
      return col;
    }
    const normalizedType = type.toLowerCase().trim();
    const isSpark = normalizedType === 'spark' || normalizedType === 'sparkline';
    const isRound = normalizedType === 'donut' || normalizedType === 'pie';
    const isRadar = normalizedType === 'radar';
    const chartHeight = heightDp > 20 ? clamp(heightDp, 36, 380) : (isSpark ? 44 : (isRound || isRadar ? 216 : 196));
    const unit = props.unit != null ? String(props.unit) : '';
    const fontScale = clamp(ctx.fontScale || 1, 0.8, 1.8);
    const defaultTitles = {
      bar: '柱状图', 'stacked-bar': '堆叠柱状图', line: '折线图', area: '面积图',
      donut: '环形图', pie: '饼图', sparkline: '迷你趋势', spark: '迷你趋势', radar: '雷达图',
    };
    const chartTitle = props.title != null && String(props.title).trim() !== ''
      ? String(props.title).trim()
      : (defaultTitles[normalizedType] || '图表');
    const head = h('div', 'rk-chart-head');
    const titleEl = h('span', 'rk-chart-title', null, chartTitle);
    titleEl.style.fontSize = fontSizePx(isSpark ? 12 : 12.5, ctx);
    head.appendChild(titleEl);
    if (unit !== '') {
      const unitEl = h('span', 'rk-chart-unit', null, '单位：' + unit);
      unitEl.style.fontSize = fontSizePx(11.5, ctx);
      head.appendChild(unitEl);
    }
    col.appendChild(head);
    const formatFn = Expr.isPureArrow(props.format) ? props.format : null;
    const colorProp = Expr.isPureArrow(props.color) || typeof props.color === 'string' ? props.color : null;
    const fmtChartVal = (v, lbl, seriesKey) => {
      if (formatFn) {
        try {
          const out = Expr.withFreshStepBudget(() => formatFn.call([v, lbl, seriesKey]));
          const d = Expr.displayValue(out);
          if (d != null) return d;
        } catch (_) {}
      }
      return Expr.formatNum(v) + unit;
    };
    const pointColor = (v, lbl, seriesKey, idx, fallback) => {
      if (colorProp == null) return fallback;
      if (Expr.isPureArrow(colorProp)) {
        try {
          const out = Expr.withFreshStepBudget(() => colorProp.call([v, lbl, seriesKey, idx]));
          if (out != null && String(out).trim() !== '') return toneColor(out, ctx.palette, fallback);
        } catch (_) {}
        return fallback;
      }
      return toneColor(colorProp, ctx.palette, fallback);
    };
    const goalRaw = props.goal != null ? Expr.toDouble(props.goal) : NaN;
    const goal = Number.isFinite(goalRaw) ? goalRaw : null;
    const goalLabel = props.goalLabel != null ? String(props.goalLabel) : null;
    const stateKey = ctx.path + ':chart';
    const st = ctx.localState.get(stateKey) || { activeIndex: null };
    ctx.localState.set(stateKey, st);
    const active = st.activeIndex != null && st.activeIndex >= 0 && st.activeIndex < parsed.labels.length ? st.activeIndex : null;
    if (active != null && !isSpark) {
      const pill = h('div', 'rk-chart-readout');
      const lbl = h('span', 'rk-chart-active-label', null, parsed.labels[active]);
      pill.appendChild(lbl);
      const vals = h('span', 'rk-chart-active-vals');
      for (const s of parsed.series) {
        const v = s.values[active] != null ? s.values[active] : 0;
        const fmt = fmtChartVal(v, parsed.labels[active], s.key);
        const dotColor = pointColor(v, parsed.labels[active], s.key, active, s.color);
        const chip = h('span', 'rk-chart-val');
        const dot = h('span', 'rk-legend-dot');
        dot.style.background = dotColor;
        chip.appendChild(dot);
        chip.appendChild(h('span', null, null, parsed.series.length > 1 ? s.label + ': ' + fmt : fmt));
        vals.appendChild(chip);
      }
      pill.appendChild(vals);
      col.appendChild(pill);
    }
    if (!isSpark && !isRound && !isRadar && goal != null) {
      const goalRow = h('div', 'rk-chart-goal');
      const dash = h('span', 'rk-goal-dash');
      dash.style.background = 'repeating-linear-gradient(90deg,' + ctx.palette.warning + ' 0 6px,transparent 6px 11px)';
      goalRow.appendChild(dash);
      goalRow.appendChild(h('span', null, null, goalLabel != null && goalLabel.trim() !== '' ? goalLabel : ('目标 ' + (formatFn ? fmtChartVal(goal, '', '') : (formatCompactTick(goal) + unit)))));
      col.appendChild(goalRow);
    }
    const svg = svgEl('svg', { viewBox: '0 0 320 ' + chartHeight, width: '100%', height: '100%', preserveAspectRatio: 'none' });
    svg.setAttribute('aria-label', chartTitle + (unit !== '' ? '（单位：' + unit + '）' : ''));
    svg.style.display = 'block';
    svg.style.height = px(chartHeight);
    svg.style.width = '100%';
    const W = 320;
    const H = chartHeight;
    const selectIndex = (idx) => {
      st.activeIndex = st.activeIndex === idx ? null : idx;
      ctx.requestRender();
    };
    if (isRound) {
      drawRoundChart(svg, parsed, normalizedType === 'pie', active, ctx.palette, selectIndex, W, H, fontScale, pointColor, fmtChartVal);
    } else if (isRadar) {
      drawRadarChart(svg, parsed, active, ctx.palette, selectIndex, W, H, fontScale);
    } else {
      drawCartesianChart(svg, isSpark ? 'spark' : normalizedType, isSpark, parsed, active, ctx.palette, goal, selectIndex, W, H, fontScale, pointColor, formatFn ? fmtChartVal : null);
    }
    col.appendChild(svg);
    const showLegend = (parsed.series.length > 1 || isRound) && !isSpark;
    if (showLegend) {
      const legend = h('div', 'rk-chart-legend');
      if (isRound) {
        const s = parsed.series[0];
        parsed.labels.forEach((lbl, idx) => {
          const valNum = s.values[idx] != null ? s.values[idx] : 0;
          const c = pointColor(valNum, lbl, s.key, idx, ctx.palette.chartColors[idx % ctx.palette.chartColors.length]);
          const v = fmtChartVal(valNum, lbl, s.key);
          const item = h('span', 'rk-legend-item');
          const dot = h('span', 'rk-legend-dot');
          dot.style.background = c;
          item.appendChild(dot);
          item.appendChild(h('span', null, null, lbl + ' (' + v + ')'));
          legend.appendChild(item);
        });
      } else {
        for (const s of parsed.series) {
          const item = h('span', 'rk-legend-item');
          const dot = h('span', 'rk-legend-dot');
          dot.style.background = s.color;
          item.appendChild(dot);
          item.appendChild(h('span', null, null, s.label));
          legend.appendChild(item);
        }
      }
      col.appendChild(legend);
    }
    if (unclosedStreaming) col.appendChild(shimmerBar());
    return col;
  }

  function drawCartesianChart(svg, type, isSpark, parsed, activeIndex, palette, goal, onSelect, W, H, fontScale, pointColor, fmtTickFn) {
    const fs = clamp(fontScale || 1, 0.8, 1.8);
    const count = parsed.labels.length;
    const isStackedBar = type === 'stacked-bar';
    const rangeVals = [];
    if (isStackedBar) {
      for (let i = 0; i < count; i++) {
        let posSum = 0;
        let negSum = 0;
        for (const s of parsed.series) {
          const v = s.values[i] != null ? s.values[i] : 0;
          if (Number.isFinite(v)) {
            if (v >= 0) posSum += v;
            else negSum += v;
          }
        }
        rangeVals.push(posSum);
        if (negSum < 0) rangeVals.push(negSum);
      }
    } else {
      for (const s of parsed.series) for (const v of s.values) if (Number.isFinite(v)) rangeVals.push(v);
    }
    if (goal != null && Number.isFinite(goal)) rangeVals.push(goal);
    const yRange = computeChartYRange(type, rangeVals);
    const rawMin = yRange[0];
    const rawMax = yRange[1];
    const span = (rawMax - rawMin) > 1e-9 ? (rawMax - rawMin) : 1;
    const isBar = type === 'bar' || isStackedBar || !['line', 'area', 'spark'].includes(type);
    const tickFont = 11 * fs;
    const axisFont = 11 * fs;
    const leftPad = isSpark ? 4 : Math.max(38, Math.ceil(10 + tickFont * 2.4));
    const rightPad = isSpark ? 4 : 8;
    const topPad = isSpark ? 4 : 10;
    const bottomPad = isSpark ? 4 : Math.ceil(axisFont + 13);
    const plotW = Math.max(1, W - leftPad - rightPad);
    const plotH = Math.max(1, H - topPad - bottomPad);
    const yFor = (v) => {
      const norm = clamp((v - rawMin) / span, 0, 1);
      return topPad + plotH * (1 - norm);
    };
    if (!isSpark) {
      for (let g = 0; g <= 3; g++) {
        const frac = g / 3;
        const y = topPad + plotH * (1 - frac);
        svg.appendChild(svgEl('line', { x1: leftPad, y1: y, x2: leftPad + plotW, y2: y, stroke: withAlpha(palette.border, 0.55), 'stroke-width': 1 }));
        const tickVal = rawMin + span * frac;
        const tickTxt = fmtTickFn ? fmtTickFn(tickVal, '', '') : formatCompactTick(tickVal);
        svg.appendChild(svgText(leftPad - 6, y + tickFont * 0.34, tickTxt, {
          'text-anchor': 'end', 'font-size': tickFont, fill: palette.mutedForeground,
        }));
      }
    }
    function addHit(x, y, w, h, idx) {
      const hit = svgEl('rect', { x, y, width: Math.max(1, w), height: Math.max(1, h), fill: 'transparent', style: 'cursor:pointer' });
      hit.addEventListener('click', () => onSelect(idx));
      svg.appendChild(hit);
    }
    if (isStackedBar) {
      const groupW = plotW / count;
      const barW = Math.max(6, groupW * 0.58);
      for (let i = 0; i < count; i++) {
        const bx = leftPad + i * groupW + (groupW - barW) / 2;
        let posAcc = 0;
        let negAcc = 0;
        const dim = activeIndex != null && activeIndex !== i;
        const lastPosIdx = parsed.series.reduce((acc, s, idx) => (s.values[i] > 0 ? idx : acc), -1);
        parsed.series.forEach((s, sIdx) => {
          const v = s.values[i] != null ? s.values[i] : 0;
          if (!Number.isFinite(v) || v === 0) return;
          let segTop, segBot;
          if (v >= 0) {
            const b = posAcc;
            posAcc += v;
            segTop = yFor(posAcc);
            segBot = yFor(b);
          } else {
            const t = negAcc;
            negAcc += v;
            segTop = yFor(t);
            segBot = yFor(negAcc);
          }
          const hgt = Math.max(2, segBot - segTop);
          const baseCol = pointColor ? pointColor(v, parsed.labels[i], s.key, i, s.color) : s.color;
          const col = dim ? withAlpha(baseCol, 0.45) : baseCol;
          const r = sIdx === lastPosIdx ? 4 : 1;
          svg.appendChild(svgEl('path', {
            d: roundRectPath(bx, segTop, barW, hgt, r),
            fill: col,
          }));
        });
        addHit(leftPad + i * groupW, topPad, groupW, plotH, i);
      }
    } else if (isBar) {
      const groupW = plotW / count;
      const seriesCount = parsed.series.length;
      const barAreaW = groupW * 0.72;
      const singleBarW = Math.max(3, barAreaW / seriesCount);
      const baseY = yFor(0);
      for (let i = 0; i < count; i++) {
        const groupX = leftPad + i * groupW + (groupW - barAreaW) / 2;
        parsed.series.forEach((s, sIdx) => {
          const v = s.values[i] != null ? s.values[i] : 0;
          const topY = yFor(Math.max(0, v));
          const botY = yFor(Math.min(0, v));
          const hgt = Math.max(2, botY - topY);
          const bx = groupX + sIdx * singleBarW;
          const dim = activeIndex != null && activeIndex !== i;
          const baseCol = pointColor ? pointColor(v, parsed.labels[i], s.key, i, s.color) : s.color;
          const col = dim ? withAlpha(baseCol, 0.45) : baseCol;
          svg.appendChild(svgEl('path', {
            d: roundRectPath(bx, topY, Math.max(2, singleBarW - 2), hgt, 4),
            fill: col,
            opacity: 0.92,
          }));
        });
        addHit(leftPad + i * groupW, topPad, groupW, plotH, i);
      }
    } else {
      for (const s of parsed.series) {
        const pts = [];
        for (let i = 0; i < count; i++) {
          const x = count === 1 ? leftPad + plotW / 2 : leftPad + plotW * i / (count - 1);
          const v = s.values[i] != null ? s.values[i] : 0;
          pts.push({ x, y: yFor(v) });
        }
        if (pts.length === 0) continue;
        let d = 'M ' + pts[0].x + ' ' + pts[0].y;
        for (let i = 1; i < pts.length; i++) {
          const prev = pts[i - 1];
          const cur = pts[i];
          const midX = (prev.x + cur.x) / 2;
          d += ' C ' + midX + ' ' + prev.y + ' ' + midX + ' ' + cur.y + ' ' + cur.x + ' ' + cur.y;
        }
        if (type === 'area' || isSpark) {
          const areaD = d + ' L ' + pts[pts.length - 1].x + ' ' + (topPad + plotH) + ' L ' + pts[0].x + ' ' + (topPad + plotH) + ' Z';
          const gradId = 'rk-area-' + nextUid();
          const defs = svgEl('defs');
          const lg = svgEl('linearGradient', { id: gradId, x1: 0, y1: 0, x2: 0, y2: 1 });
          lg.appendChild(svgEl('stop', { offset: '0%', 'stop-color': withAlpha(s.color, 0.32) }));
          lg.appendChild(svgEl('stop', { offset: '100%', 'stop-color': withAlpha(s.color, 0.02) }));
          defs.appendChild(lg);
          svg.appendChild(defs);
          svg.appendChild(svgEl('path', { d: areaD, fill: 'url(#' + gradId + ')' }));
        }
        svg.appendChild(svgEl('path', { d, fill: 'none', stroke: s.color, 'stroke-width': 2.4, 'stroke-linecap': 'round', 'stroke-linejoin': 'round' }));
        if (!isSpark && count <= 24) {
          pts.forEach((pt, idx) => {
            const v = s.values[idx] != null ? s.values[idx] : 0;
            const pCol = pointColor ? pointColor(v, parsed.labels[idx], s.key, idx, s.color) : s.color;
            svg.appendChild(svgEl('circle', { cx: pt.x, cy: pt.y, r: activeIndex === idx ? 5 : 3.2, fill: pCol }));
          });
        }
      }
      if (count > 0) addHit(leftPad, topPad, plotW, plotH, Math.max(0, Math.min(count - 1, activeIndex != null ? activeIndex : 0)));
    }
    if (!isSpark && goal != null && Number.isFinite(goal)) {
      const gy = yFor(goal);
      svg.appendChild(svgEl('line', {
        x1: leftPad, y1: gy, x2: leftPad + plotW, y2: gy,
        stroke: withAlpha(palette.warning, 0.85), 'stroke-width': 1.6, 'stroke-dasharray': '6 5',
      }));
    }
    if (!isSpark && count > 0) {
      const step = Math.max(1, Math.floor((count + 4) / 5));
      const slotW = isBar ? (plotW / Math.max(1, count)) : (count > 1 ? (plotW * step) / (count - 1) : plotW);
      const maxUnits = isBar
        ? Math.max(4.5, (slotW - 4) / Math.max(8, axisFont))
        : Math.max(4.5, 8 / fs);
      const trimLabel = (text) => {
        const s = String(text == null ? '' : text);
        let units = 0;
        let out = '';
        for (const ch of s) {
          const w = ch.charCodeAt(0) > 127 ? 1.0 : 0.58;
          if (units + w > maxUnits) {
            // Trim trailing chars to leave room for ellipsis
            while (out.length > 1 && units + 0.7 > maxUnits) {
              const last = out.slice(-1);
              units -= last.charCodeAt(0) > 127 ? 1.0 : 0.58;
              out = out.slice(0, -1);
            }
            return out + '…';
          }
          out += ch;
          units += w;
        }
        return s;
      };
      for (let i = 0; i < count; i += step) {
        let x;
        if (isBar) x = leftPad + (i + 0.5) * (plotW / count);
        else if (count === 1) x = leftPad + plotW / 2;
        else x = leftPad + plotW * i / (count - 1);
        const lbl = trimLabel(parsed.labels[i]);
        svg.appendChild(svgText(x, H - 4, lbl, {
          'text-anchor': 'middle', 'font-size': axisFont, fill: palette.mutedForeground,
        }));
      }
    }
  }

  function roundRectPath(x, y, w, h, r) {
    const rad = Math.max(0, Math.min(r, w / 2, h / 2));
    if (rad <= 0) return 'M ' + x + ' ' + y + ' h ' + w + ' v ' + h + ' h ' + (-w) + ' Z';
    return 'M ' + (x + rad) + ' ' + y + ' h ' + (w - 2 * rad) +
      ' a ' + rad + ' ' + rad + ' 0 0 1 ' + rad + ' ' + rad +
      ' v ' + (h - 2 * rad) +
      ' a ' + rad + ' ' + rad + ' 0 0 1 ' + (-rad) + ' ' + rad +
      ' h ' + (-(w - 2 * rad)) +
      ' a ' + rad + ' ' + rad + ' 0 0 1 ' + (-rad) + ' ' + (-rad) +
      ' v ' + (-(h - 2 * rad)) +
      ' a ' + rad + ' ' + rad + ' 0 0 1 ' + rad + ' ' + (-rad) + ' Z';
  }

  function polar(cx, cy, r, angleDeg) {
    const a = angleDeg * Math.PI / 180;
    return [cx + r * Math.cos(a), cy + r * Math.sin(a)];
  }
  function donutArcPath(cx, cy, rOuter, rInner, startDeg, endDeg) {
    const [x0, y0] = polar(cx, cy, rOuter, startDeg);
    const [x1, y1] = polar(cx, cy, rOuter, endDeg);
    const large = Math.abs(endDeg - startDeg) > 180 ? 1 : 0;
    if (rInner <= 0) {
      return 'M ' + cx + ' ' + cy + ' L ' + x0 + ' ' + y0 + ' A ' + rOuter + ' ' + rOuter + ' 0 ' + large + ' 1 ' + x1 + ' ' + y1 + ' Z';
    }
    const [ix1, iy1] = polar(cx, cy, rInner, endDeg);
    const [ix0, iy0] = polar(cx, cy, rInner, startDeg);
    return 'M ' + x0 + ' ' + y0 + ' A ' + rOuter + ' ' + rOuter + ' 0 ' + large + ' 1 ' + x1 + ' ' + y1 +
      ' L ' + ix1 + ' ' + iy1 + ' A ' + rInner + ' ' + rInner + ' 0 ' + large + ' 0 ' + ix0 + ' ' + iy0 + ' Z';
  }

  function drawRoundChart(svg, parsed, isPie, activeIndex, palette, onSelect, W, H, fontScale, pointColor, fmtChartVal) {
    const fs = clamp(fontScale || 1, 0.8, 1.8);
    const series = parsed.series[0];
    const positiveVals = series.values.map((v) => (Number.isFinite(v) && v > 0 ? v : 0));
    const total = positiveVals.reduce((a, b) => a + b, 0);
    if (total <= 0) {
      svg.appendChild(svgText(W / 2, H / 2, '0', { 'text-anchor': 'middle', 'font-size': 13 * fs, fill: palette.mutedForeground }));
      return;
    }
    const cx = W / 2;
    const cy = H / 2;
    const diameter = Math.min(W, H) * 0.84;
    const rOuter = diameter / 2;
    const rInner = isPie ? 0 : rOuter * 0.62;
    let startAngle = -90;
    positiveVals.forEach((v, i) => {
      const sweep = v / total * 360;
      const baseC = palette.chartColors[i % palette.chartColors.length];
      const c = pointColor ? pointColor(v, parsed.labels[i], series.key, i, baseC) : baseC;
      const col = activeIndex != null && activeIndex !== i ? withAlpha(c, 0.42) : c;
      const gapDeg = isPie ? 0 : 1.5;
      const endAngle = startAngle + Math.max(0.5, sweep - gapDeg);
      const path = svgEl('path', { d: donutArcPath(cx, cy, rOuter, rInner, startAngle, endAngle), fill: col, style: 'cursor:pointer' });
      path.addEventListener('click', () => onSelect(i));
      svg.appendChild(path);
      startAngle += sweep;
    });
    if (!isPie) {
      const hasActive = activeIndex != null && activeIndex < parsed.labels.length;
      const centerText = hasActive
        ? (fmtChartVal ? fmtChartVal(positiveVals[activeIndex], parsed.labels[activeIndex], series.key) : Expr.formatNum(positiveVals[activeIndex]))
        : formatCompactTick(total);
      const centerFont = 16 * fs;
      svg.appendChild(svgText(cx, cy + centerFont * 0.35, centerText, {
        'text-anchor': 'middle', 'font-size': centerFont, 'font-weight': 700, fill: palette.foreground,
      }));
      svg.appendChild(svgText(cx, cy + centerFont * 0.35 + 15 * fs, hasActive ? parsed.labels[activeIndex] : '合计', {
        'text-anchor': 'middle', 'font-size': 10.5 * fs, fill: palette.mutedForeground,
      }));
    }
  }

  function drawRadarChart(svg, parsed, activeIndex, palette, onSelect, W, H, fontScale) {
    const fs = clamp(fontScale || 1, 0.8, 1.8);
    const axes = parsed.labels.length;
    if (axes < 3) {
      svg.appendChild(svgText(W / 2, H / 2, '雷达图至少需要 3 个维度', {
        'text-anchor': 'middle', 'font-size': 12 * fs, fill: palette.mutedForeground,
      }));
      return;
    }
    let allVals = [];
    for (const s of parsed.series) for (const v of s.values) if (Number.isFinite(v) && v >= 0) allVals.push(v);
    let maxVal = allVals.length ? Math.max(...allVals) : 100;
    if (maxVal <= 1e-6) maxVal = 100;
    const cx = W / 2;
    const cy = H / 2;
    const axisFont = 11 * fs;
    const radius = Math.max(34, Math.min(W, H) * 0.36 - (axisFont - 11) * 1.9);
    const vertex = (axis, frac) => {
      const angle = -Math.PI / 2 + 2 * Math.PI * axis / axes;
      return {
        x: cx + radius * frac * Math.cos(angle),
        y: cy + radius * frac * Math.sin(angle),
      };
    };
    const levels = 4;
    for (let lv = 1; lv <= levels; lv++) {
      const frac = lv / levels;
      const pts = [];
      for (let a = 0; a < axes; a++) pts.push(vertex(a, frac));
      const d = pts.map((p, i) => (i === 0 ? 'M ' : 'L ') + p.x + ' ' + p.y).join(' ') + ' Z';
      svg.appendChild(svgEl('path', {
        d, fill: 'none', stroke: withAlpha(palette.border, lv === levels ? 0.72 : 0.42), 'stroke-width': 1,
      }));
    }
    for (let a = 0; a < axes; a++) {
      const outer = vertex(a, 1);
      const isAct = activeIndex === a;
      svg.appendChild(svgEl('line', {
        x1: cx, y1: cy, x2: outer.x, y2: outer.y,
        stroke: isAct ? withAlpha(palette.accent, 0.75) : withAlpha(palette.border, 0.45),
        'stroke-width': isAct ? 1.6 : 1,
      }));
      const lblPos = vertex(a, 1.22);
      const dx = lblPos.x - cx;
      const lbl = parsed.labels[a].length > 8 ? parsed.labels[a].slice(0, 7) + '…' : parsed.labels[a];
      svg.appendChild(svgText(lblPos.x, lblPos.y + axisFont * 0.35, lbl, {
        'text-anchor': dx < -10 ? 'end' : dx > 10 ? 'start' : 'middle',
        'font-size': axisFont, 'font-weight': isAct ? 700 : 400,
        fill: isAct ? palette.accent : palette.mutedForeground,
      }));
      svg.appendChild(svgEl('circle', { cx: outer.x, cy: outer.y, r: 22, fill: 'transparent', style: 'cursor:pointer' }))
        .addEventListener('click', () => onSelect(a));
    }
    for (const s of parsed.series) {
      const pts = [];
      for (let a = 0; a < axes; a++) {
        const v = clamp(s.values[a] != null ? s.values[a] : 0, 0, maxVal);
        pts.push(vertex(a, v / maxVal));
      }
      const d = pts.map((p, i) => (i === 0 ? 'M ' : 'L ') + p.x + ' ' + p.y).join(' ') + ' Z';
      svg.appendChild(svgEl('path', { d, fill: withAlpha(s.color, 0.22), stroke: s.color, 'stroke-width': 2, 'stroke-linejoin': 'round' }));
      pts.forEach((p, idx) => {
        svg.appendChild(svgEl('circle', { cx: p.x, cy: p.y, r: activeIndex === idx ? 4.8 : 2.8, fill: s.color }));
      });
    }
  }

  // ===================== Flow / Tree / Sequence / Plot =====================

  function diagramFallback(props, ctx) {
    const label = props.alt != null ? Diagrams.diagramText(props.alt) : (props.title != null ? Diagrams.diagramText(props.title) : '');
    if (label === '') return null;
    return h('div', 'rk-diagram-fallback', null, label);
  }

  function emitDiagramValue(node, ctx, name, value) {
    const bindExpr = findBindExpr(node, name);
    if (bindExpr != null) ctx.surface.writeBinding(bindExpr, value, ctx.scope);
    const change = findHandlerExpr(node, 'change');
    if (change != null) ctx.surface.runHandler(change, ctx.scope, value);
    ctx.requestRender();
  }

  // Diagram and plot drawing lives in viz-render.js; it borrows these helpers from the surface renderer.
  NS.Viz.install({
    h, parseCssColor, withAlpha, toneColor, bestTextOn, iconElement, diagramFallback, emit: emitDiagramValue,
  });

  // ===================== Media / Artifact / Legacy =====================

  function renderMedia(node, props, ctx) {
    function field(key) {
      const v = props[key];
      return v == null ? '' : String(v).trim().slice(0, 160);
    }
    const ratio = field('ratio') || 'auto';
    const search = node.name === 'SearchImage' ? {
      query: field('query'),
      kind: field('kind') || 'auto',
      context: field('context'),
      ratio,
      entity: field('entity'),
      canonical: field('canonical'),
      language: field('language'),
    } : null;
    const canSearch = search != null && search.query !== '';
    const hasRef = search == null && Object.prototype.hasOwnProperty.call(props, 'ref');
    const refId = field('ref');
    const refCandidate = hasRef ? (ctx.mediaRefs[refId] || null) : null;
    const rawSrc = props.src != null ? String(props.src) : null;
    const directUrl = (search == null && !hasRef) ? (Checker.isBlockedUrl(rawSrc) ? null : normalizeExternalUrl(rawSrc)) : null;
    const direct = search != null ? null : (refCandidate ? {
      url: refCandidate.url || '', title: refCandidate.title || '', aspect: (refCandidate.width > 0 && refCandidate.height > 0) ? refCandidate.width / refCandidate.height : null,
      author: refCandidate.author, license: refCandidate.license, page: refCandidate.page,
    } : (directUrl ? { url: directUrl, title: '', aspect: null, author: '', license: '', page: '' } : null));
    const alt = field('alt') || (search ? search.query : (direct ? direct.title : ''));
    const caption = props.caption != null ? String(props.caption) : '';
    const ready = canSearch || (hasRef && refCandidate != null) || directUrl != null;
    const fixed = staticMediaRequest(node);
    const auto = !ready ? false : (search != null ? ctx.interactive && fixed : (refCandidate != null ? ctx.interactive && fixed : (directUrl != null ? fixed : false)));
    const frameRatio = DataBridge.mediaRatio(ratio) ||
      (direct && direct.aspect != null && Number.isFinite(direct.aspect) && direct.aspect > 0 ? direct.aspect : 4 / 3);
    const hasChildren = node.children.length > 0;
    const isThumb = node.name === 'image';
    const side = !isThumb && hasChildren && DataBridge.mediaSideBySide(ctx.width, ctx.fontScale, direct && direct.aspect != null ? direct.aspect : null, field('layout'));
    const thumbWidth = isThumb ? Math.min(ctx.width, 112) : null;
    const imageWidth = side ? ctx.width * 0.38 : (isThumb ? thumbWidth : ctx.width);
    const flow = h('div', 'rk-media' + (side ? ' rk-media-side' : '') + (isThumb ? ' rk-media-thumb-row' : ''));
    flow.style.flexWrap = side ? 'nowrap' : 'wrap';
    flow.style.gap = '12px 12px';
    const mediaCol = h('div', 'rk-media-col');
    if (side) {
      mediaCol.style.flex = '0 0 38%';
      mediaCol.style.width = '38%';
      mediaCol.style.maxWidth = '38%';
    } else if (isThumb) {
      mediaCol.style.flex = '0 0 auto';
      mediaCol.style.width = px(thumbWidth);
    } else {
      mediaCol.style.flex = '0 0 auto';
      mediaCol.style.width = '100%';
    }
    const frameHeight = isThumb
      ? clamp(imageWidth / frameRatio, 64, 168)
      : clamp(imageWidth / frameRatio, 64, 320);
    const box = h('div', 'rk-media-box');
    box.style.height = px(frameHeight);
    if (refCandidate || direct) {
      const placeholder = h('div', 'rk-media-placeholder');
      placeholder.appendChild(iconElement('image', isThumb ? 20 : 26, ctx.palette.mutedForeground, 'line'));
      const label = alt || (refCandidate ? refCandidate.title : DataBridge.extractDomain(directUrl || ''));
      placeholder.appendChild(h('div', 'rk-media-alt', null, label || '图片'));
      if (search) placeholder.appendChild(h('div', 'rk-media-kind', null, 'SearchImage · ' + search.kind));
      if (!isThumb && refCandidate) placeholder.appendChild(h('div', 'rk-media-kind', null, 'ref: ' + refId));
      if (!isThumb && directUrl) placeholder.appendChild(h('div', 'rk-media-kind', null, '离线占位：' + (DataBridge.extractDomain(directUrl) || directUrl)));
      box.appendChild(placeholder);
    } else if (!ready) {
      const ph = h('div', 'rk-media-placeholder');
      ph.appendChild(iconElement('image', 24, ctx.palette.mutedForeground, 'line'));
      ph.appendChild(h('div', 'rk-media-alt', null, alt || '图片不可用'));
      if (search) ph.appendChild(h('div', 'rk-media-kind', null, 'SearchImage 离线不联网 · 可点击重试'));
      box.appendChild(ph);
    } else {
      const ph = h('div', 'rk-media-placeholder');
      ph.appendChild(iconElement('image', 24, ctx.palette.mutedForeground, 'line'));
      ph.appendChild(h('div', 'rk-media-alt', null, alt || '图片不可用'));
      const action = h('button', 'rk-text-btn', null, '加载图片（模拟）');
      action.type = 'button';
      action.style.fontSize = fontSizePx(13, ctx);
      action.addEventListener('click', () => {
        if (ctx.instance.options.onEvent) ctx.instance.options.onEvent({ type: 'loadMedia', detail: { simulated: true, alt } });
        ctx.instance.showToast('离线模拟：不加载网络图片');
      });
      ph.appendChild(action);
      box.appendChild(ph);
    }
    if (ctx.streaming && ready && (search != null || refCandidate != null)) {
      box.appendChild(h('div', 'rk-media-loading', null, '加载中…'));
    }
    mediaCol.appendChild(box);
    if (caption !== '') {
      const cap = h('div', 'rk-media-caption');
      renderInlineMathText(cap, caption, { wrap: 'span', style: { fontSize: fontSizePx(12, ctx), color: ctx.palette.mutedForeground } });
      mediaCol.appendChild(cap);
    }
    if (!isThumb && refCandidate) {
      const credit = [refCandidate.author, refCandidate.license].filter(Boolean).join(' · ');
      if (credit) mediaCol.appendChild(h('div', 'rk-media-credit', null, credit));
    } else if (!isThumb && directUrl) {
      const domain = DataBridge.extractDomain(directUrl);
      if (domain) mediaCol.appendChild(h('div', 'rk-media-credit', null, domain));
    }
    flow.appendChild(mediaCol);
    if (hasChildren) {
      const contentCol = h('div', 'rk-media-content');
      if (side) {
        contentCol.style.flex = '1 1 0';
        contentCol.style.minWidth = '0';
        contentCol.style.width = 'auto';
        contentCol.style.maxWidth = 'none';
        renderBlockSequence(contentCol, node.children, Object.assign({}, ctx, { inRow: false, width: Math.max(100, ctx.width * 0.62 - 12) }));
      } else {
        contentCol.style.flex = '0 0 auto';
        contentCol.style.width = '100%';
        renderBlockSequence(contentCol, node.children, Object.assign({}, ctx, { inRow: false, width: Math.max(100, ctx.width) }));
      }
      flow.appendChild(contentCol);
    }
    const wrapper = h('div', 'rk-media-wrap' + (isThumb ? ' rk-media-wrap-thumb' : ''));
    wrapper.appendChild(flow);
    return wrapper;
  }

  function renderArtifactRef(id, ctx) {
    const art = ctx.mockArtifacts[id] || (ctx.instance.options.artifacts && ctx.instance.options.artifacts[id]) || null;
    const card = h('div', 'rk-artifact');
    if (art && typeof art === 'object') {
      const head = h('div', 'rk-artifact-head');
      head.appendChild(h('div', 'rk-artifact-title', null, art.title || id));
      head.appendChild(h('span', 'rk-artifact-badge', null, art.mimeType || art.type || 'UI'));
      card.appendChild(head);
      if (art.description) card.appendChild(h('div', 'rk-artifact-desc', null, String(art.description)));
      if (art.content) card.appendChild(h('div', 'rk-artifact-kind', null, '已加载模拟 Artifact 内容（' + String(art.content).length + ' 字符）'));
    } else {
      card.appendChild(h('div', 'rk-artifact-title', null, 'Artifact ' + id));
      card.appendChild(h('div', 'rk-artifact-desc', null, '离线模拟：未提供该 artifact 的 mock 数据'));
    }
    return card;
  }

  function renderLegacyHtmlWidget(node, ctx) {
    const card = h('div', 'rk-legacy-widget');
    const head = h('div', 'rk-legacy-head');
    head.appendChild(iconElement('code', 15, ctx.palette.warning, 'line'));
    head.appendChild(h('span', null, null, '旧版 HTML/CSS/JS Widget（离线沙箱模拟，不执行脚本）'));
    card.appendChild(head);
    const pre = h('pre', 'rk-legacy-code', null, String(node.html || '').slice(0, 1200));
    card.appendChild(pre);
    if (!node.complete) card.appendChild(shimmerBar());
    return card;
  }

  function renderLegacyBlock(source, ctx) {
    const blocks = RichContent.parse(source, ctx.streaming);
    if (blocks.length === 0) return null;
    const wrap = h('div', 'rk-legacy-blocks');
    for (const b of blocks) {
      if (b.t === 'Markdown') renderMarkdown(wrap, b.text, ctx);
      else if (b.t === 'KpiGrid') {
        const grid = h('div', 'rk-legacy-kpi-grid');
        for (const item of b.items) {
          const cell = h('div', 'rk-legacy-kpi');
          cell.appendChild(h('div', 'rk-legacy-kpi-label', null, item.label));
          cell.appendChild(h('div', 'rk-legacy-kpi-value', null, item.value));
          if (item.sub) cell.appendChild(h('div', 'rk-legacy-kpi-sub', null, item.sub));
          grid.appendChild(cell);
        }
        wrap.appendChild(grid);
      } else if (b.t === 'MediaCard') {
        const card = h('div', 'rk-legacy-media-card');
        const visual = h('div', 'rk-legacy-media-visual');
        visual.appendChild(iconElement('image', 24, ctx.palette.mutedForeground, 'line'));
        visual.appendChild(h('div', null, null, b.img ? '旧版图片卡片 · ' + DataBridge.extractDomain(b.img) : (b.query ? '图库查询：' + b.query : (b.title || '旧版媒体卡片'))));
        card.appendChild(visual);
        const body = h('div', 'rk-legacy-media-body');
        if (b.title) body.appendChild(h('div', 'rk-legacy-title', null, b.title));
        if (b.subtitle) body.appendChild(h('div', 'rk-legacy-sub', null, b.subtitle));
        if (b.source) body.appendChild(h('div', 'rk-legacy-sub', null, b.source));
        if (b.body) {
          const plain = b.body.replace(/<badge[^>]*>([\s\S]*?)<\/badge>/gi, '$1').replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ').trim();
          const bodyEl = h('div', 'rk-legacy-body');
          renderMarkdown(bodyEl, plain, ctx);
          body.appendChild(bodyEl);
        }
        card.appendChild(body);
        wrap.appendChild(card);
      } else if (b.t === 'Gallery') {
        const row = h('div', 'rk-legacy-gallery');
        row.setAttribute('data-scroll-x', '1');
        for (const p of b.photos) {
          const cell = h('div', 'rk-legacy-photo');
          const ph = h('div', 'rk-legacy-photo-img');
          ph.appendChild(iconElement('image', 18, ctx.palette.mutedForeground, 'line'));
          cell.appendChild(ph);
          if (p.caption) cell.appendChild(h('div', 'rk-legacy-photo-caption', null, p.caption));
          if (p.query || p.source) cell.appendChild(h('div', 'rk-legacy-photo-sub', null, p.query || p.source));
          row.appendChild(cell);
        }
        wrap.appendChild(row);
      } else if (b.t === 'LinkCard') {
        const card = h('button', 'rk-legacy-link-card');
        card.type = 'button';
        card.appendChild(iconElement('link', 16, ctx.palette.accent, 'line'));
        const txt = h('span', 'rk-legacy-link-text');
        txt.appendChild(h('span', 'rk-legacy-link-title', null, b.title));
        txt.appendChild(h('span', 'rk-legacy-link-desc', null, b.desc || b.url));
        card.appendChild(txt);
        card.addEventListener('click', () => ctx.instance.noteOpen(b.url, 'LegacyLinkCard'));
        wrap.appendChild(card);
      } else if (b.t === 'VideoCard') {
        const card = h('div', 'rk-legacy-video-card');
        const thumb = h('div', 'rk-legacy-video-thumb');
        thumb.appendChild(iconElement('play', 22, ctx.palette.accent, 'line'));
        thumb.appendChild(h('span', null, null, '视频 · ' + b.source));
        card.appendChild(thumb);
        card.appendChild(h('div', 'rk-legacy-title', null, b.title));
        card.appendChild(h('div', 'rk-legacy-sub', null, b.url));
        wrap.appendChild(card);
      } else if (b.t === 'ArtifactRef') {
        wrap.appendChild(renderArtifactRef(b.id, ctx));
      } else if (b.t === 'Widget') {
        wrap.appendChild(renderLegacyHtmlWidget({ html: b.html, complete: b.complete }, ctx));
      }
    }
    return wrap;
  }

  // ===================== SVG renderer =====================

  function renderSvg(node, ctx, svgProps) {
    const viewBoxAttr = node.attrs.find((a) => a.name.toLowerCase() === 'viewbox');
    const viewBoxRaw = viewBoxAttr ? ctx.surface.evalAttr(viewBoxAttr.value, ctx.scope) : null;
    const widthAttrNode = node.attrs.find((a) => a.name === 'width');
    const heightAttrNode = node.attrs.find((a) => a.name === 'height');
    const widthAttr = widthAttrNode ? ctx.surface.evalAttr(widthAttrNode.value, ctx.scope) : null;
    const heightAttr = heightAttrNode ? ctx.surface.evalAttr(heightAttrNode.value, ctx.scope) : null;
    function parseViewBox(raw, wAttr, hAttr) {
      if (raw != null && String(raw).trim() !== '') {
        const nums = String(raw).trim().split(/[\s,]+/).map((s) => parseFloat(s)).filter((n) => Number.isFinite(n));
        if (nums.length === 4 && nums[2] > 0 && nums[3] > 0) return nums;
      }
      let w = wAttr != null ? parseFloat(String(wAttr).replace(/px$/, '')) : NaN;
      let h = hAttr != null ? parseFloat(String(hAttr).replace(/px$/, '')) : NaN;
      w = Number.isFinite(w) && w > 0 ? w : 320;
      h = Number.isFinite(h) && h > 0 ? h : 180;
      return [0, 0, w, h];
    }
    const vb = parseViewBox(viewBoxRaw, widthAttr, heightAttr);
    const aspect = clamp(vb[2] / vb[3], 0.25, 6);
    const palette = ctx.palette;
    const gradients = collectSvgGradients(node.children, ctx, ctx.scope, palette);
    const gradPrefix = nextUid() + '-';
    const wrap = h('div', 'rk-svg-wrap');
    const svg = svgEl('svg', {
      viewBox: vb[0] + ' ' + vb[1] + ' ' + vb[2] + ' ' + vb[3],
      width: '100%',
      preserveAspectRatio: 'xMidYMid meet',
      class: 'rk-svg',
    });
    svg.style.display = 'block';
    svg.style.width = '100%';
    svg.style.aspectRatio = String(aspect);
    svg.style.height = 'auto';
    svg.style.overflow = 'hidden';
    if (Expr.isTruthy(svgProps.animate)) svg.dataset.animate = 'true';
    if (gradients.size > 0) {
      const defs = svgEl('defs');
      for (const [id, g] of gradients) {
        if (g.isRadial) {
          const el = svgEl('radialGradient', { id: gradPrefix + id, cx: '50%', cy: '50%', r: '65%' });
          for (const s of g.stops) {
            el.appendChild(svgEl('stop', { offset: (s.off * 100) + '%', 'stop-color': parseCssColor(s.color) ? cssColor(parseCssColor(s.color)) : s.color }));
          }
          defs.appendChild(el);
        } else {
          const el = svgEl('linearGradient', {
            id: gradPrefix + id, x1: (g.x1 * 100) + '%', y1: (g.y1 * 100) + '%',
            x2: (g.x2 * 100) + '%', y2: (g.y2 * 100) + '%',
          });
          for (const s of g.stops) {
            el.appendChild(svgEl('stop', { offset: (s.off * 100) + '%', 'stop-color': cssColor(parseCssColor(s.color) || { r: 0, g: 0, b: 0, a: 1 }) }));
          }
          defs.appendChild(el);
        }
      }
      svg.appendChild(defs);
    }
    const styleBase = svgStyleState();
    const dragCtx = { svg, vb, hasDrag: false };
    const rootDragExpr = findHandlerExpr(node, 'drag');
    const rootClickExpr = findHandlerExpr(node, 'click');
    if (rootDragExpr != null) {
      dragCtx.hasDrag = true;
      attachSvgDrag(svg, svg, vb, rootDragExpr, ctx.scope, ctx);
    } else if (rootClickExpr != null) {
      svg.style.cursor = 'pointer';
      svg.addEventListener('click', () => {
        ctx.surface.runHandler(rootClickExpr, ctx.scope);
        ctx.requestRender();
      });
    }
    drawSvgChildren(svg, node.children, ctx, ctx.scope, palette, gradients, styleBase, gradPrefix, svgProps, dragCtx);
    if (dragCtx.hasDrag) {
      svg.classList.add('rk-svg-draggable');
      svg.style.touchAction = 'none';
      svg.style.userSelect = 'none';
    }
    wrap.appendChild(svg);
    if (ctx.streaming && !node.closed) wrap.appendChild(shimmerBar());
    return wrap;
  }

  function svgPointFromClient(rect, vb, clientX, clientY) {
    const rw = Math.max(1, rect.width);
    const rh = Math.max(1, rect.height);
    const scale = Math.min(rw / vb[2], rh / vb[3]);
    const drawW = vb[2] * scale;
    const drawH = vb[3] * scale;
    const offX = (rw - drawW) * 0.5;
    const offY = (rh - drawH) * 0.5;
    const x = vb[0] + ((clientX - rect.left - offX) / Math.max(1e-6, scale));
    const y = vb[1] + ((clientY - rect.top - offY) / Math.max(1e-6, scale));
    return {
      x: Math.round(clamp(x, vb[0], vb[0] + vb[2]) * 1000) / 1000,
      y: Math.round(clamp(y, vb[1], vb[1] + vb[3]) * 1000) / 1000,
    };
  }

  function attachSvgDrag(el, svg, vb, dragExpr, scope, ctx) {
    el.style.cursor = 'grab';
    el.style.touchAction = 'none';
    el.addEventListener('pointerdown', (ev) => {
      if (ev.button != null && ev.button !== 0) return;
      ev.preventDefault();
      ev.stopPropagation();
      const rect = svg.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) return;
      const startPt = svgPointFromClient(rect, vb, ev.clientX, ev.clientY);
      let lastPt = startPt;
      const emit = (pt, phase) => {
        const payload = {
          x: pt.x,
          y: pt.y,
          dx: Math.round((pt.x - lastPt.x) * 1000) / 1000,
          dy: Math.round((pt.y - lastPt.y) * 1000) / 1000,
          startX: startPt.x,
          startY: startPt.y,
          phase,
        };
        lastPt = pt;
        ctx.surface.runHandler(dragExpr, scope, payload);
        ctx.requestRender();
      };
      emit(startPt, 'start');
      const move = (e) => emit(svgPointFromClient(rect, vb, e.clientX, e.clientY), 'move');
      const stop = (e) => {
        root.removeEventListener('pointermove', move);
        root.removeEventListener('pointerup', stop);
        root.removeEventListener('pointercancel', stop);
        emit(svgPointFromClient(rect, vb, e.clientX, e.clientY), 'end');
      };
      root.addEventListener('pointermove', move);
      root.addEventListener('pointerup', stop);
      root.addEventListener('pointercancel', stop);
    });
  }

  function drawSvgChildren(parent, nodes, ctx, scope, palette, gradients, parentStyle, gradPrefix, svgProps, dragCtx) {
    let currentScope = scope;
    let owned = false;
    let idx = 0;
    for (const n of nodes || []) {
      idx++;
      if (n.t === 'ConstNode') {
        if (!owned) { currentScope = scope.child(); owned = true; }
        Expr.declarePattern(currentScope, n.pattern, ctx.surface.evalExpr(n.expr, currentScope));
      } else if (n.t === 'Scoped') {
        if (isScopedVisible(n, ctx)) {
          drawSvgChildren(parent, n.children, ctx, n.scope, palette, gradients, parentStyle, gradPrefix, svgProps, dragCtx);
        }
      } else if (n.t === 'Element') {
        if (!isElementVisible(n, ctx, currentScope)) continue;
        if (n.name === 'defs' || n.name === 'style' || n.name === 'desc' || n.name === 'title') continue;
        const attrs = {};
        for (const a of n.attrs) {
          if (a.name.startsWith('on:') || a.name === 'onClick' || a.name === 'class' || a.name === 'style') continue;
          const val = ctx.surface.evalAttr(a.value, currentScope);
          attrs[a.name] = val;
          const lower = a.name.toLowerCase();
          if (a.name === 'fill') attrs.fill = val;
          if (a.name === 'stroke') attrs.stroke = val;
          if (a.name === 'stroke-width') attrs['stroke-width'] = val;
          if (a.name === 'strokeWidth') attrs['stroke-width'] = val;
          if (a.name === 'fill-opacity') attrs['fill-opacity'] = val;
          if (a.name === 'fillOpacity') attrs['fill-opacity'] = val;
          if (a.name === 'stroke-opacity') attrs['stroke-opacity'] = val;
          if (a.name === 'strokeOpacity') attrs['stroke-opacity'] = val;
          if (a.name === 'stroke-linecap') attrs['stroke-linecap'] = val;
          if (a.name === 'strokeLinecap') attrs['stroke-linecap'] = val;
          if (a.name === 'stroke-linejoin') attrs['stroke-linejoin'] = val;
          if (a.name === 'strokeLinejoin') attrs['stroke-linejoin'] = val;
          if (a.name === 'stroke-dasharray') attrs['stroke-dasharray'] = val;
          if (a.name === 'strokeDasharray') attrs['stroke-dasharray'] = val;
          if (a.name === 'font-size') attrs['font-size'] = val;
          if (a.name === 'fontSize') attrs['font-size'] = val;
          if (a.name === 'font-weight') attrs['font-weight'] = val;
          if (a.name === 'fontWeight') attrs['font-weight'] = val;
          if (a.name === 'text-anchor') attrs['text-anchor'] = val;
          if (a.name === 'textAnchor') attrs['text-anchor'] = val;
        }
        const style = mergeSvgStyle(parentStyle, attrs);
        const transformRaw = attrs.transform != null ? String(attrs.transform) : null;
        let el = null;
        if (n.name === 'g' || n.name === 'a') {
          el = svgEl('g');
          drawSvgChildren(el, n.children, ctx, currentScope, palette, gradients, style, gradPrefix, svgProps, dragCtx);
        } else if (n.name === 'rect') {
          const x = parseFloatAttr(attrs.x, 0);
          const y = parseFloatAttr(attrs.y, 0);
          const w = parseFloatAttr(attrs.width, 0);
          const hh = parseFloatAttr(attrs.height, 0);
          const rx = parseFloatAttr(attrs.rx, parseFloatAttr(attrs.ry, 0));
          const ry = parseFloatAttr(attrs.ry, rx);
          if (w > 0 && hh > 0) {
            el = svgEl('rect', { x, y, width: w, height: hh, rx, ry });
            applySvgShapePaint(el, style, palette, gradients, gradPrefix, true);
          }
        } else if (n.name === 'circle') {
          const cx = parseFloatAttr(attrs.cx, 0);
          const cy = parseFloatAttr(attrs.cy, 0);
          const r = parseFloatAttr(attrs.r, 0);
          if (r > 0) {
            el = svgEl('circle', { cx, cy, r });
            applySvgShapePaint(el, style, palette, gradients, gradPrefix, true);
          }
        } else if (n.name === 'ellipse') {
          const cx = parseFloatAttr(attrs.cx, 0);
          const cy = parseFloatAttr(attrs.cy, 0);
          const rx = parseFloatAttr(attrs.rx, 0);
          const ry = parseFloatAttr(attrs.ry, 0);
          if (rx > 0 && ry > 0) {
            el = svgEl('ellipse', { cx, cy, rx, ry });
            applySvgShapePaint(el, style, palette, gradients, gradPrefix, true);
          }
        } else if (n.name === 'line') {
          const x1 = parseFloatAttr(attrs.x1, 0);
          const y1 = parseFloatAttr(attrs.y1, 0);
          const x2 = parseFloatAttr(attrs.x2, 0);
          const y2 = parseFloatAttr(attrs.y2, 0);
          el = svgEl('line', { x1, y1, x2, y2 });
          const stroke = resolveSvgStroke(style, palette, gradients, gradPrefix);
          if (stroke) applySvgStroke(el, stroke);
        } else if (n.name === 'polyline' || n.name === 'polygon') {
          const pts = parsePointsAttr(attrs.points);
          if (pts.length >= 2) {
            const pointStr = pts.map((p) => p.x + ',' + p.y).join(' ');
            el = svgEl(n.name, { points: pointStr });
            const shouldFill = n.name === 'polygon' ? true :
              (Object.prototype.hasOwnProperty.call(attrs, 'fill') && style.fill != null && String(style.fill).trim() !== '' && String(style.fill).toLowerCase() !== 'none');
            applySvgShapePaint(el, style, palette, gradients, gradPrefix, shouldFill);
          }
        } else if (n.name === 'path') {
          const d = attrs.d != null ? String(attrs.d).trim() : '';
          if (d !== '') {
            el = svgEl('path', { d });
            const hasStroke = style.stroke != null && String(style.stroke).trim() !== '' && String(style.stroke).toLowerCase() !== 'none';
            const isClosed = /z/i.test(d);
            const shouldFill = style.fillExplicit || !hasStroke || isClosed;
            applySvgShapePaint(el, style, palette, gradients, gradPrefix, shouldFill);
          }
        } else if (n.name === 'text') {
          const x = parseFloatAttr(attrs.x, 0);
          const y = parseFloatAttr(attrs.y, 0);
          const content = collectSvgText(n.children, ctx, currentScope).trim();
          if (content !== '') {
            const baseColor = resolveSvgColor(style.fill || 'foreground', palette) || palette.foreground;
            const finalColor = withAlpha(baseColor, clamp(style.opacity * style.fillOpacity, 0, 1));
            const fontSize = clamp(style.fontSize, 6, 72);
            const weight = /^(bold|700|800|900|semibold|600)$/i.test(String(style.fontWeight).trim()) ? 600 : 400;
            const anchor = String(style.textAnchor).toLowerCase();
            const domAttrs = {
              x, y, fill: finalColor, 'font-size': fontSize, 'font-weight': weight,
              'text-anchor': anchor === 'middle' ? 'middle' : anchor === 'end' ? 'end' : 'start',
            };
            const db = attrs['dominant-baseline'] != null ? String(attrs['dominant-baseline']).toLowerCase() :
              (attrs.dominantBaseline != null ? String(attrs.dominantBaseline).toLowerCase() : '');
            if (db === 'middle' || db === 'central') domAttrs['dominant-baseline'] = 'middle';
            else if (db === 'hanging' || db === 'text-before-edge') domAttrs['dominant-baseline'] = 'hanging';
            el = svgText(x, y, content, domAttrs);
          }
        }
        if (el) {
          if (transformRaw != null && transformRaw.trim() !== '') {
            const ops = [];
            const re = /(translate|rotate|scale)\s*\(([^)]*)\)/g;
            let m;
            while ((m = re.exec(transformRaw)) != null) {
              const kind = m[1];
              const nums = m[2].trim().split(/[\s,]+/).map((s) => parseFloat(s)).filter((n) => Number.isFinite(n));
              if (kind === 'translate') {
                const tx = nums[0] || 0;
                const ty = nums[1] || 0;
                ops.push('translate(' + tx + ' ' + ty + ')');
              } else if (kind === 'rotate') {
                const deg = nums[0] || 0;
                const cx = nums[1] || 0;
                const cy = nums[2] || 0;
                if (nums.length >= 3) ops.push('rotate(' + deg + ' ' + cx + ' ' + cy + ')');
                else ops.push('rotate(' + deg + ')');
              } else if (kind === 'scale') {
                const sx = nums[0] != null ? nums[0] : 1;
                const sy = nums[1] != null ? nums[1] : sx;
                if (Math.abs(sx) > 1e-4 && Math.abs(sy) > 1e-4) ops.push('scale(' + sx + ' ' + sy + ')');
              }
            }
            if (ops.length > 0) el.setAttribute('transform', ops.join(' '));
          }
          const dragExpr = findHandlerExpr(n, 'drag');
          if (dragExpr != null && dragCtx) {
            dragCtx.hasDrag = true;
            attachSvgDrag(el, dragCtx.svg, dragCtx.vb, dragExpr, currentScope, ctx);
          }
          const clickExpr = findHandlerExpr(n, 'click');
          if (clickExpr != null) {
            if (!dragExpr) el.style.cursor = 'pointer';
            el.addEventListener('click', (ev) => {
              ev.stopPropagation();
              ctx.surface.runHandler(clickExpr, currentScope);
              ctx.requestRender();
            });
          }
          if (el.parentNode == null) parent.appendChild(el);
        }
      }
    }
  }

  function applySvgShapePaint(el, style, palette, gradients, gradPrefix, shouldFill) {
    if (shouldFill) {
      const fill = resolveSvgFill(style.fill, style.opacity, style.fillOpacity, palette, gradients, gradPrefix);
      if (fill) el.setAttribute('fill', fill.value);
      else el.setAttribute('fill', 'none');
    } else {
      el.setAttribute('fill', 'none');
    }
    const stroke = resolveSvgStroke(style, palette, gradients, gradPrefix);
    if (stroke) applySvgStroke(el, stroke);
  }
  function applySvgStroke(el, stroke) {
    el.setAttribute('stroke', stroke.color);
    el.setAttribute('stroke-width', stroke.width);
    if (stroke.linecap && stroke.linecap !== 'butt') el.setAttribute('stroke-linecap', stroke.linecap);
    if (stroke.linejoin && stroke.linejoin !== 'miter') el.setAttribute('stroke-linejoin', stroke.linejoin);
    if (stroke.dashArray && stroke.dashArray.length) el.setAttribute('stroke-dasharray', stroke.dashArray.join(' '));
  }

  function shimmerBar() {
    const bar = h('div', 'rk-shimmer');
    bar.appendChild(h('span', 'rk-shimmer-a'));
    bar.appendChild(h('span', 'rk-shimmer-b'));
    return bar;
  }

  // ===================== Layout / stability diagnostics =====================

  function analyzeLayout(container, viewportWidth) {
    const result = {
      overflow: { count: 0, details: [] },
      nan: { count: 0, details: [] },
      crush: { count: 0, details: [] },
      invalidConstraints: { count: 0, details: [] },
      domNodes: 0,
    };
    if (!container) return result;
    const rootEl = container.querySelector('.rk-surface') || container;
    const rect = rootEl.getBoundingClientRect();
    const width = finiteOr(viewportWidth, rect.width || 361);
    const left = rect.left;
    const right = left + width;
    const all = rootEl.querySelectorAll('*');
    result.domNodes = all.length + 1;
    function describe(el) {
      const cls = typeof el.className === 'string' ? el.className.split(/\s+/).filter(Boolean).slice(0, 2).join('.') : '';
      const tag = el.tagName.toLowerCase();
      return tag + (cls ? '.' + cls : '') + (el.dataset && el.dataset.rkTag ? '[' + el.dataset.rkTag + ']' : '');
    }
    function inExcluded(el) {
      if (el.closest('[data-scroll-x]')) return true;
      if (el.closest('pre')) return true;
      if (el.closest('svg')) return true;
      if (el.closest('.rk-toast')) return true;
      return false;
    }
    for (const el of all) {
      if (inExcluded(el)) continue;
      if (el.classList && el.classList.contains('rk-shimmer')) continue;
      const r = el.getBoundingClientRect();
      if (r.width <= 0 && r.height <= 0) continue;
      const overflowRight = r.right - right;
      const overflowLeft = left - r.left;
      if (overflowRight > 1.5 || overflowLeft > 1.5) {
        result.overflow.count++;
        if (result.overflow.details.length < 15) {
          result.overflow.details.push({
            element: describe(el),
            overflowPx: Math.round(Math.max(overflowRight, overflowLeft) * 10) / 10,
            width: Math.round(r.width * 10) / 10,
          });
        }
      }
    }
    // Attribute NaN/Infinity/undefined
    for (const el of [rootEl, ...all]) {
      if (!el.attributes) continue;
      for (const attr of el.attributes) {
        const v = attr.value;
        if (v == null) continue;
        if (/(?:NaN|Infinity|undefined)/.test(v)) {
          result.nan.count++;
          if (result.nan.details.length < 15) {
            result.nan.details.push({ element: describe(el), attr: attr.name, value: v.slice(0, 80) });
          }
        }
      }
      if (el.style && el.style.cssText && /(?:NaN|Infinity|undefined)/.test(el.style.cssText)) {
        result.nan.count++;
        if (result.nan.details.length < 15) {
          result.nan.details.push({ element: describe(el), attr: 'style', value: el.style.cssText.slice(0, 80) });
        }
      }
    }
    // Zero-width essential boxes
    const essentialSelector = '.rk-card,.rk-box,.rk-grid,.rk-row,.rk-control,.rk-chart,.rk-plot,.rk-flow,.rk-sequence,.rk-media-wrap,.rk-textinput-box,.rk-quiz,.rk-flashcard,.rk-collapsible,.rk-tabs,.rk-video';
    for (const el of rootEl.querySelectorAll(essentialSelector)) {
      if (inExcluded(el)) continue;
      const r = el.getBoundingClientRect();
      if (r.width <= 0.5) {
        result.invalidConstraints.count++;
        if (result.invalidConstraints.details.length < 15) {
          result.invalidConstraints.details.push({ element: describe(el), width: r.width, height: r.height });
        }
      }
      if (!Number.isFinite(r.width) || !Number.isFinite(r.height)) {
        result.invalidConstraints.count++;
        if (result.invalidConstraints.details.length < 15) {
          result.invalidConstraints.details.push({ element: describe(el), width: String(r.width), height: String(r.height) });
        }
      }
    }
    // Vertical crush heuristic
    const textSelector = '.rk-text,.rk-title,.rk-md-p,.rk-md-heading,.rk-metric-label,.rk-metric-value,.rk-badge-text,.rk-tab-label,.rk-list-body,.rk-step-title,.rk-button-label';
    for (const el of rootEl.querySelectorAll(textSelector)) {
      if (inExcluded(el)) continue;
      const txt = (el.textContent || '').trim();
      if (txt.length < 4) continue;
      const r = el.getBoundingClientRect();
      if (r.width > 0 && r.width < 30 && r.height > 52 && r.height > r.width * 2.1) {
        result.crush.count++;
        if (result.crush.details.length < 15) {
          result.crush.details.push({ element: describe(el), width: Math.round(r.width), height: Math.round(r.height), text: txt.slice(0, 24) });
        }
      }
    }
    result.issueCount = result.overflow.count + result.nan.count + result.crush.count + result.invalidConstraints.count;
    result.ok = result.issueCount === 0;
    return result;
  }

  function domSignature(container) {
    if (!container) return '';
    const root = container.querySelector('.rk-surface') || container;
    function walk(node) {
      if (node.nodeType === 3) return ['#text', node.nodeValue];
      if (node.nodeType !== 1) return null;
      const tag = node.tagName.toLowerCase();
      if (tag === 'script' || tag === 'style') return null;
      const cls = typeof node.className === 'string' ? node.className.split(/\s+/).filter(Boolean).sort().join('.') : '';
      const attrs = [];
      if (node.attributes) {
        for (const attr of node.attributes) {
          const name = attr.name;
          if (name === 'style' || name === 'id') continue;
          if (name === 'd' || name === 'points' || name === 'x' || name === 'y' || name === 'width' || name === 'height' ||
            name === 'viewbox' || name === 'x1' || name === 'y1' || name === 'x2' || name === 'y2' || name === 'cx' || name === 'cy' ||
            name === 'r' || name === 'fill' || name === 'stroke' || name === 'transform' || name === 'offset' || name === 'stop-color' ||
            name === 'data-rk-tag' || name === 'data-theme' || name === 'aria-selected' || name === 'aria-label' || name === 'role') {
            let v = attr.value;
            v = v.replace(/rk\d+/g, 'rk-id');
            attrs.push(name + '=' + v);
          }
        }
      }
      const children = [];
      for (const child of node.childNodes) {
        const sig = walk(child);
        if (sig != null) children.push(sig);
      }
      return [tag, cls, attrs, children];
    }
    const sig = walk(root);
    return JSON.stringify(sig);
  }

  function checkConsistency(source, options = {}) {
    const hostWidthPx = Math.max(120, finiteOr(options.width, 361));
    const hostA = h('div', 'rk-offscreen');
    const hostB = h('div', 'rk-offscreen');
    hostA.style.cssText = 'position:absolute;left:-10000px;top:0;width:' + hostWidthPx + 'px;visibility:hidden;pointer-events:none;';
    hostB.style.cssText = 'position:absolute;left:-10000px;top:0;width:' + hostWidthPx + 'px;visibility:hidden;pointer-events:none;';
    document.body.appendChild(hostA);
    document.body.appendChild(hostB);
    let a = null;
    let b = null;
    try {
      const baseOpts = Object.assign({}, options, { interactive: false, onEvent: () => {}, onStateChange: () => {} });
      a = new RendererInstance(hostA, baseOpts);
      a.setSource(source, {});
      b = new RendererInstance(hostB, baseOpts);
      b.setSource(source, {});
      const sigA = domSignature(a.root);
      const sigB = domSignature(b.root);
      return { consistent: sigA === sigB, lengthA: sigA.length, lengthB: sigB.length };
    } catch (e) {
      return { consistent: false, error: e && e.message ? e.message : String(e) };
    } finally {
      if (a) a.destroy();
      if (b) b.destroy();
      if (hostA.parentNode) hostA.parentNode.removeChild(hostA);
      if (hostB.parentNode) hostB.parentNode.removeChild(hostB);
    }
  }

  function renderOffscreen(source, options = {}) {
    const host = h('div', 'rk-offscreen');
    const hostWidthPx = Math.max(120, finiteOr(options.width, 361));
    host.style.cssText = 'position:absolute;left:-10000px;top:0;width:' + hostWidthPx + 'px;visibility:hidden;pointer-events:none;';
    document.body.appendChild(host);
    const opts = Object.assign({}, options, { interactive: false, onEvent: () => {}, onStateChange: () => {} });
    const inst = new RendererInstance(host, opts);
    inst.setSource(source, {});
    return {
      instance: inst,
      host,
      metrics: inst.metrics,
      layout: analyzeLayout(inst.root, opts.width),
      issues: inst.issues,
      doc: inst.doc,
      expanded: inst.expanded,
      consistencySignature: domSignature(inst.root),
      destroy() {
        inst.destroy();
        if (host.parentNode) host.parentNode.removeChild(host);
      },
    };
  }

  NS.Render = {
    mount(host, options) {
      return new RendererInstance(host, options);
    },
    analyzeLayout,
    domSignature,
    checkConsistency,
    renderOffscreen,
    PALETTES,
    resolveSvgColor,
    computeChartYRange,
    parseChartData,
    formatCompactTick,
    renderMarkdown,
    appendMathText,
  };
  if (typeof module !== 'undefined' && module.exports) module.exports = NS;
})(typeof globalThis !== 'undefined' ? globalThis : this);
