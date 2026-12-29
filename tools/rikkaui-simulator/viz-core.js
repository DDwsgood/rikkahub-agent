/* RikkaUI viz core: text measurement, wrapping, node shapes and semantic normalisation.
 * No DOM access except an optional canvas used for measuring text, so everything here can be
 * ported to Kotlin with a TextMeasurer in place of measureWidth().
 */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const Viz = (NS.Viz = NS.Viz || {});

  const FONT = '-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Noto Sans", "Noto Sans CJK SC", "Microsoft YaHei", sans-serif';
  const MAX_NODES = 64;
  const MAX_EDGES = 128;

  // ===================== Text =====================

  let measureCtx;
  const widthCache = new Map();
  function isWide(code) {
    return code >= 0x2e80 && (code <= 0xa4cf || (code >= 0xac00 && code <= 0xd7a3) || (code >= 0xf900 && code <= 0xfaff) ||
      (code >= 0xfe30 && code <= 0xfe4f) || (code >= 0xff00 && code <= 0xff60) || code >= 0x1f300);
  }
  function measureWidth(text, size, weight) {
    if (text === '') return 0;
    const key = size + '|' + (weight || 400) + '|' + text;
    const hit = widthCache.get(key);
    if (hit !== undefined) return hit;
    if (measureCtx === undefined) {
      measureCtx = typeof document !== 'undefined' ? document.createElement('canvas').getContext('2d') : null;
    }
    let w;
    if (measureCtx) {
      measureCtx.font = (weight || 400) + ' ' + size + 'px ' + FONT;
      w = measureCtx.measureText(text).width;
    } else {
      w = 0;
      for (const ch of text) w += size * (isWide(ch.codePointAt(0)) ? 1 : /[ilj.,:;'|!()[\]\s]/.test(ch) ? 0.32 : /[mwMW@]/.test(ch) ? 0.86 : 0.56);
    }
    if (widthCache.size > 6000) widthCache.clear();
    widthCache.set(key, w);
    return w;
  }

  const NO_START = /^[，。、；：？！）】》」』”’,.;:?!)\]}%…]/;
  const NO_END = /[（【《「『“‘([{]$/;
  const NUM_UNIT = /^[万亿元度天步个次项条秒分时年月日层级组页]$/;
  function splitAsciiToken(tok) {
    if (tok.length <= 4) return [tok];
    // Split long identifiers at natural delimiters (-, _, /, ., (, :, ,) and CamelCase boundaries.
    const parts = [];
    let cur = '';
    for (let i = 0; i < tok.length; i++) {
      const ch = tok[i];
      const prev = i > 0 ? tok[i - 1] : '';
      if (cur && /[a-z0-9]/.test(prev) && /[A-Z]/.test(ch)) {
        parts.push(cur);
        cur = ch;
        continue;
      }
      cur += ch;
      if (/[-_/.(:,]/.test(ch) && i + 1 < tok.length && !/[-_/.(:,]/.test(tok[i + 1])) {
        parts.push(cur);
        cur = '';
      }
    }
    if (cur) parts.push(cur);
    return parts;
  }
  function tokenize(line) {
    const raw = line.match(/\s+|[^\s\u2e80-\ua4cf\uac00-\ud7a3\uf900-\ufaff\ufe30-\ufe4f\uff00-\uff60]+|[\s\S]/gu) || [];
    const expanded = [];
    for (const t of raw) {
      if (/^[^\s\u2e80-\ua4cf\uac00-\ud7a3\uf900-\ufaff\ufe30-\ufe4f\uff00-\uff60]+$/.test(t)) {
        for (const p of splitAsciiToken(t)) expanded.push(p);
      } else expanded.push(t);
    }
    const out = [];
    for (const t of expanded) {
      const prev = out.length ? out[out.length - 1] : null;
      const openCall = prev != null && /[A-Za-z0-9_]\($/.test(prev);
      if (prev != null && !/^\s+$/.test(prev) && !openCall && (NO_START.test(t) || NO_END.test(prev) || (/\d$/.test(prev) && NUM_UNIT.test(t)))) {
        out[out.length - 1] = prev + t;
      } else out.push(t);
    }
    return out;
  }
  function greedy(text, maxW, size, weight) {
    const lines = [];
    let brokenWords = 0;
    const flexW = Math.min(maxW + 16, maxW * 1.24);
    for (const para of String(text).split('\n')) {
      let cur = '';
      for (let tok of tokenize(para)) {
        if (measureWidth((cur + tok).trimEnd(), size, weight) <= maxW) {
          cur += tok;
          continue;
        }
        if (cur.trim() !== '') lines.push(cur.trim());
        cur = '';
        tok = tok.trimStart();
        const limit = /^[A-Za-z0-9_-]{1,14}$/.test(tok) ? flexW : maxW;
        while (measureWidth(tok, size, weight) > limit && tok.length > 1) {
          let n = tok.length - 1;
          while (n > 1 && measureWidth(tok.slice(0, n), size, weight) > maxW) n--;
          lines.push(tok.slice(0, n));
          tok = tok.slice(n);
          brokenWords++;
        }
        cur = tok;
      }
      if (cur.trim() !== '' || lines.length === 0) lines.push(cur.trim());
    }
    return { lines, brokenWords };
  }
  /** Greedy wrap, then shrink the measure so that lines are balanced and no orphan glyph remains. */
  function wrapText(text, maxW, size, weight, maxLines) {
    const cap = maxLines || 4;
    let res = greedy(text, maxW, size, weight);
    let lines = res.lines;
    let brokenWords = res.brokenWords;
    if (lines.length > cap) {
      lines = lines.slice(0, cap);
      let last = lines[cap - 1];
      while (last.length > 1 && measureWidth(last + '…', size, weight) > maxW) last = last.slice(0, -1);
      lines[cap - 1] = last + '…';
    } else if (lines.length > 1) {
      let lo = maxW / lines.length;
      let hi = maxW;
      for (let i = 0; i < 7; i++) {
        const mid = (lo + hi) / 2;
        const cand = greedy(text, mid, size, weight);
        if (cand.lines.length <= lines.length && cand.brokenWords <= brokenWords) hi = mid;
        else lo = mid;
      }
      const fin = greedy(text, hi, size, weight);
      lines = fin.lines;
      brokenWords = fin.brokenWords;
    }
    let w = 0;
    for (const l of lines) w = Math.max(w, measureWidth(l, size, weight));
    return { lines, w: Math.ceil(w), h: Math.ceil(lines.length * size * 1.32), size, weight: weight || 400, brokenWords };
  }

  // ===================== Semantic vocabulary =====================

  const TONES = ['neutral', 'accent', 'success', 'warning', 'danger', 'info', 'chart-1', 'chart-2', 'chart-3', 'chart-4', 'chart-5', 'chart-6'];
  const SHAPES = ['auto', 'rect', 'round', 'pill', 'circle', 'diamond', 'hexagon', 'parallelogram', 'cylinder', 'document', 'subroutine', 'note', 'actor'];
  const SHAPE_ALIAS = {
    rectangle: 'rect', process: 'rect', box: 'rect', rounded: 'round', stadium: 'pill', terminal: 'pill', start: 'pill', end: 'pill',
    decision: 'diamond', rhombus: 'diamond', condition: 'diamond', io: 'parallelogram', input: 'parallelogram', output: 'parallelogram',
    database: 'cylinder', db: 'cylinder', storage: 'cylinder', doc: 'document', file: 'document', prepare: 'hexagon',
    module: 'subroutine', function: 'subroutine', person: 'actor', user: 'actor', comment: 'note',
  };
  const LINES = ['solid', 'dashed', 'dotted', 'thick'];
  const LINE_ALIAS = { dash: 'dashed', dot: 'dotted', bold: 'thick' };
  const ARROWS = ['forward', 'back', 'both', 'none'];
  const ARROW_ALIAS = {
    '->': 'forward', '-->': 'forward', end: 'forward', single: 'forward', one: 'forward', to: 'forward',
    '<-': 'back', start: 'back', backward: 'back', from: 'back',
    '<->': 'both', bidirectional: 'both', double: 'both', two: 'both', '--': 'none', '-': 'none', false: 'none', true: 'forward',
  };
  const DIRECTIONS = ['auto', 'down', 'right', 'up', 'left'];
  const DIRECTION_ALIAS = { tb: 'down', td: 'down', vertical: 'down', lr: 'right', horizontal: 'right', bt: 'up', rl: 'left' };
  const VARIANTS = ['soft', 'solid', 'outline'];

  function word(v) {
    return v == null ? '' : String(v).trim().toLowerCase();
  }
  function pick(v, allowed, alias, fallback) {
    const s = word(v);
    if (allowed.includes(s)) return s;
    return alias && Object.prototype.hasOwnProperty.call(alias, s) ? alias[s] : fallback;
  }
  function text(v, cap) {
    return NS.Diagrams.diagramText(v).slice(0, cap || 200);
  }
  function isMap(v) {
    return v != null && typeof v === 'object' && !Array.isArray(v) && typeof v !== 'function';
  }

  const DECISION_TEXT = /[?？]$|^(是否|能否|有无)|(是否|吗$)/;
  const YES_NO = /^(是|否|对|错|有|无|能|不能|通过|不通过|未通过|成功|失败|满足|不满足|yes|no|y|n|true|false|ok|pass|fail)$/i;
  const TERMINAL_TEXT = /^(开始|结束|完成|起点|终点|start|end|begin|finish|done|stop)$/i;

  function normalizeNodes(input) {
    const out = [];
    const seen = new Set();
    for (const it of (Array.isArray(input) ? input : []).slice(0, MAX_NODES)) {
      const row = isMap(it) ? it : {};
      const id = text(isMap(it) ? row.id : it);
      if (id === '' || seen.has(id)) continue;
      seen.add(id);
      out.push({
        id,
        label: text(row.label != null ? row.label : row.name) || id,
        sub: text(row.sub != null ? row.sub : row.description, 120),
        shape: pick(row.shape != null ? row.shape : row.kind, SHAPES, SHAPE_ALIAS, 'auto'),
        tone: row.tone != null ? row.tone : row.color,
        variant: pick(row.variant, VARIANTS, null, 'soft'),
        icon: row.icon != null ? String(row.icon) : '',
        group: text(row.group),
        parent: text(row.parent),
        collapsed: row.collapsed === true,
        edgeLabel: text(row.edgeLabel, 80),
        edgeStyle: row,
      });
    }
    return out;
  }
  function edgeStyle(row, defaultArrow) {
    return {
      tone: row.tone != null ? row.tone : row.color,
      line: pick(row.line != null ? row.line : row.style, LINES, LINE_ALIAS, 'solid'),
      arrow: pick(row.arrow, ARROWS, ARROW_ALIAS, defaultArrow),
    };
  }
  function normalizeEdges(input, ids, defaultArrow) {
    const out = [];
    for (const row of (Array.isArray(input) ? input : []).slice(0, MAX_EDGES)) {
      if (!isMap(row)) continue;
      const from = text(row.from);
      const to = text(row.to);
      if (!ids.has(from) || !ids.has(to)) continue;
      out.push(Object.assign({ from, to, label: text(row.label != null ? row.label : row.text, 80) }, edgeStyle(row, defaultArrow)));
    }
    return out;
  }

  /** Normalises Flow / Tree props into one graph model; unknown values fall back, never throw. */
  function normalizeGraph(props, isTree) {
    const nodes = normalizeNodes(props.nodes);
    const ids = new Set(nodes.map((n) => n.id));
    const arrow = isTree ? 'none' : 'forward';
    const edges = normalizeEdges(props.edges, ids, arrow);
    const known = new Set(edges.map((e) => e.from + '\u0000' + e.to));
    for (const n of nodes) {
      if (n.parent === '' || !ids.has(n.parent) || known.has(n.parent + '\u0000' + n.id)) continue;
      edges.push(Object.assign({ from: n.parent, to: n.id, label: n.edgeLabel },
        { tone: undefined, line: pick(n.edgeStyle.line, LINES, LINE_ALIAS, 'solid'), arrow: pick(n.edgeStyle.arrow, ARROWS, ARROW_ALIAS, arrow) }));
    }
    const seen = new Set();
    const unique = edges.filter((e) => {
      const key = [e.from, e.to, e.label].join('\u0000');
      return seen.has(key) ? false : (seen.add(key), true);
    }).slice(0, MAX_EDGES).map((e, i) => Object.assign(e, { i }));
    const outs = new Map();
    const ins = new Map();
    for (const e of unique) {
      outs.set(e.from, (outs.get(e.from) || []).concat(e));
      ins.set(e.to, (ins.get(e.to) || []).concat(e));
    }
    for (const n of nodes) {
      if (n.shape !== 'auto') continue;
      const o = outs.get(n.id) || [];
      if (!isTree && o.length >= 2 && (DECISION_TEXT.test(n.label) || o.every((e) => YES_NO.test(e.label)))) n.shape = 'diamond';
      else if (!isTree && TERMINAL_TEXT.test(n.label)) n.shape = 'pill';
      else n.shape = 'round';
    }
    const groupMeta = new Map();
    for (const g of Array.isArray(props.groups) ? props.groups.slice(0, 12) : []) {
      const id = text(isMap(g) ? g.id : g);
      if (id !== '') groupMeta.set(id, { id, label: text(isMap(g) ? g.label : '') || id, tone: isMap(g) ? g.tone : undefined });
    }
    const groups = [];
    for (const n of nodes) {
      if (n.group === '' || groups.some((g) => g.id === n.group)) continue;
      groups.push(groupMeta.get(n.group) || { id: n.group, label: n.group, tone: undefined });
    }
    return {
      nodes, edges: unique, groups, outs, ins,
      direction: pick(props.direction, DIRECTIONS, DIRECTION_ALIAS, 'auto'),
      routing: pick(props.routing, ['auto', 'orthogonal', 'curved'], null, 'auto'),
    };
  }

  // ===================== Shapes =====================

  const SKEW = 11;
  const FONT_NODE = 13;
  const FONT_SUB = 11;
  const FONT_EDGE = 11;

  /** Sizes a node around its wrapped text. Returned text blocks are centred inside the shape. */
  function sizeNode(n, wrap, fontScale) {
    const s = fontScale;
    const inner = n.shape === 'diamond' ? Math.min(wrap, 100 * s) : wrap;
    const title = wrapText(n.label, inner, FONT_NODE * s, 600, 4);
    const sub = n.sub ? wrapText(n.sub, Math.max(inner, title.w), FONT_SUB * s, 400, 3) : null;
    const iconW = n.icon ? 16 * s + 6 : 0;
    const tw = Math.max(title.w + iconW, sub ? sub.w : 0);
    const th = title.h + (sub ? sub.h + 2 : 0);
    let w = tw + 24;
    let h = th + 18;
    if (n.shape === 'pill') w = tw + 34;
    else if (n.shape === 'circle') w = h = Math.max(44, Math.hypot(tw, th) + 12);
    else if (n.shape === 'diamond') {
      w = tw + th * 1.5 + 22;
      h = (th * w) / (w - tw) + 8;
    } else if (n.shape === 'hexagon') w = tw + 40;
    else if (n.shape === 'parallelogram') w = tw + 26 + SKEW * 2;
    else if (n.shape === 'cylinder') h = th + 32;
    else if (n.shape === 'document') h = th + 28;
    else if (n.shape === 'subroutine') w = tw + 38;
    else if (n.shape === 'note') w = tw + 30;
    else if (n.shape === 'actor') {
      w = Math.max(40, tw + 8);
      h = th + 40;
    }
    return Object.assign({}, n, { w: Math.round(Math.max(w, 44)), h: Math.round(Math.max(h, 36)), title, subText: sub, iconW, textH: th });
  }

  /** Distance from the centre to the outline on `side`, at `off` pixels from that side's middle. */
  function outline(n, side, off) {
    const hw = n.w / 2;
    const hh = n.h / 2;
    const vertical = side === 'top' || side === 'bottom';
    const o = Math.abs(off);
    if (n.shape === 'diamond') return vertical ? hh * Math.max(0, 1 - o / hw) : hw * Math.max(0, 1 - o / hh);
    if (n.shape === 'circle') return Math.sqrt(Math.max(0, hw * hw - o * o));
    if (n.shape === 'pill') {
      const r = hh;
      if (!vertical) return hw - r + Math.sqrt(Math.max(0, r * r - o * o));
      return o > hw - r ? Math.sqrt(Math.max(0, r * r - (o - hw + r) ** 2)) : hh;
    }
    if (n.shape === 'hexagon' && !vertical) return hw - 12 * (o / hh);
    if (n.shape === 'parallelogram' && !vertical) return hw - SKEW * (side === 'right' ? 0.5 + off / n.h : 0.5 - off / n.h);
    if (n.shape === 'cylinder' && vertical) return hh - 6 * (1 - Math.sqrt(Math.max(0, 1 - (o / hw) ** 2)));
    if (n.shape === 'document' && side === 'bottom') {
      const t = 1 - o / hw;
      return hh - 7 - Math.sign(off) * 2 * t * (1 - t) * 7;
    }
    return vertical ? hh : hw;
  }

  function shapePaths(shape, w, h) {
    const r = Math.min(10, h / 2);
    const round = (rad) => 'M' + rad + ',0H' + (w - rad) + 'Q' + w + ',0 ' + w + ',' + rad + 'V' + (h - rad) + 'Q' + w + ',' + h + ' ' + (w - rad) + ',' + h +
      'H' + rad + 'Q0,' + h + ' 0,' + (h - rad) + 'V' + rad + 'Q0,0 ' + rad + ',0Z';
    switch (shape) {
      case 'rect': return { d: round(3) };
      case 'pill': {
        const p = h / 2;
        return { d: 'M' + p + ',0H' + (w - p) + 'A' + p + ',' + p + ' 0 0 1 ' + (w - p) + ',' + h + 'H' + p + 'A' + p + ',' + p + ' 0 0 1 ' + p + ',0Z' };
      }
      case 'circle': return { d: 'M0,' + h / 2 + 'A' + w / 2 + ',' + h / 2 + ' 0 1 1 ' + w + ',' + h / 2 + 'A' + w / 2 + ',' + h / 2 + ' 0 1 1 0,' + h / 2 + 'Z' };
      case 'diamond': return { d: 'M' + w / 2 + ',0L' + w + ',' + h / 2 + 'L' + w / 2 + ',' + h + 'L0,' + h / 2 + 'Z' };
      case 'hexagon': return { d: 'M12,0H' + (w - 12) + 'L' + w + ',' + h / 2 + 'L' + (w - 12) + ',' + h + 'H12L0,' + h / 2 + 'Z' };
      case 'parallelogram': return { d: 'M' + SKEW + ',0H' + w + 'L' + (w - SKEW) + ',' + h + 'H0Z' };
      case 'cylinder': {
        const e = 'A' + w / 2 + ',6 0 0 ';
        return { d: 'M0,6' + e + '1 ' + w + ',6V' + (h - 6) + e + '1 0,' + (h - 6) + 'Z', extra: 'M0,6' + e + '0 ' + w + ',6' };
      }
      case 'document': return { d: 'M0,0H' + w + 'V' + (h - 7) + 'Q' + w * 0.75 + ',' + (h - 14) + ' ' + w / 2 + ',' + (h - 7) + 'T0,' + (h - 7) + 'Z' };
      case 'subroutine': return { d: round(3), extra: 'M7,0V' + h + 'M' + (w - 7) + ',0V' + h };
      case 'note': return { d: 'M0,0H' + (w - 10) + 'L' + w + ',10V' + h + 'H0Z', extra: 'M' + (w - 10) + ',0V10H' + w };
      default: return { d: round(r) };
    }
  }

  // ===================== Paths =====================

  function dedupe(points) {
    const out = [];
    for (const p of points) {
      const a = out[out.length - 1];
      if (a && Math.abs(a.x - p.x) < 0.01 && Math.abs(a.y - p.y) < 0.01) continue;
      const b = out[out.length - 2];
      if (a && b && ((Math.abs(a.x - b.x) < 0.01 && Math.abs(a.x - p.x) < 0.01) || (Math.abs(a.y - b.y) < 0.01 && Math.abs(a.y - p.y) < 0.01))) out.pop();
      out.push(p);
    }
    return out;
  }
  const f = (v) => Math.round(v * 10) / 10;
  function roundedPath(points, radius) {
    const p = dedupe(points);
    if (p.length < 2) return '';
    let d = 'M' + f(p[0].x) + ',' + f(p[0].y);
    for (let i = 1; i < p.length - 1; i++) {
      const a = p[i - 1];
      const b = p[i];
      const c = p[i + 1];
      const l1 = Math.hypot(b.x - a.x, b.y - a.y);
      const l2 = Math.hypot(c.x - b.x, c.y - b.y);
      const r = Math.min(radius, l1 / 2, l2 / 2);
      d += 'L' + f(b.x + ((a.x - b.x) / l1) * r) + ',' + f(b.y + ((a.y - b.y) / l1) * r) +
        'Q' + f(b.x) + ',' + f(b.y) + ' ' + f(b.x + ((c.x - b.x) / l2) * r) + ',' + f(b.y + ((c.y - b.y) / l2) * r);
    }
    const e = p[p.length - 1];
    return d + 'L' + f(e.x) + ',' + f(e.y);
  }
  /** Smooth variant of the same route: single-gap jogs become S-curves; multi-segment bypasses keep safe rounded corners so they never cut through nodes. */
  function curvedPath(points, keepLanding) {
    const p = dedupe(points);
    if (p.length <= 2) return roundedPath(p, 0);
    if (p.length === 4) {
      const [a, b, c, e] = p;
      const zigzagV = Math.abs(a.x - b.x) < 0.01 && Math.abs(c.x - e.x) < 0.01 && (b.y - a.y) * (e.y - c.y) > 0;
      const zigzagH = Math.abs(a.y - b.y) < 0.01 && Math.abs(c.y - e.y) < 0.01 && (b.x - a.x) * (e.x - c.x) > 0;
      if (zigzagV && Math.abs(e.y - a.y) <= 160) {
        if (keepLanding && Math.abs(e.y - c.y) > Math.abs(b.y - a.y) + 8) {
          const my = (a.y + c.y) / 2;
          return 'M' + f(a.x) + ',' + f(a.y) + 'C' + f(a.x) + ',' + f(my) + ' ' + f(c.x) + ',' + f(my) + ' ' + f(c.x) + ',' + f(c.y) + 'L' + f(e.x) + ',' + f(e.y);
        }
        const my = (a.y + e.y) / 2;
        return 'M' + f(a.x) + ',' + f(a.y) + 'C' + f(a.x) + ',' + f(my) + ' ' + f(e.x) + ',' + f(my) + ' ' + f(e.x) + ',' + f(e.y);
      }
      if (zigzagH && Math.abs(e.x - a.x) <= 220) {
        if (keepLanding && Math.abs(e.x - c.x) > Math.abs(b.x - a.x) + 8) {
          const mx = (a.x + c.x) / 2;
          return 'M' + f(a.x) + ',' + f(a.y) + 'C' + f(mx) + ',' + f(a.y) + ' ' + f(mx) + ',' + f(c.y) + ' ' + f(c.x) + ',' + f(c.y) + 'L' + f(e.x) + ',' + f(e.y);
        }
        const mx = (a.x + e.x) / 2;
        return 'M' + f(a.x) + ',' + f(a.y) + 'C' + f(mx) + ',' + f(a.y) + ' ' + f(mx) + ',' + f(e.y) + ' ' + f(e.x) + ',' + f(e.y);
      }
    }
    return roundedPath(p, 14);
  }

  Object.assign(Viz, {
    FONT, MAX_NODES, MAX_EDGES, FONT_NODE, FONT_SUB, FONT_EDGE,
    TONES, SHAPES, SHAPE_ALIAS, LINES, LINE_ALIAS, ARROWS, ARROW_ALIAS, DIRECTIONS, DIRECTION_ALIAS, VARIANTS,
    measureWidth, wrapText, normalizeGraph, normalizeNodes, normalizeEdges, edgeStyle, pick, word, text, isMap,
    sizeNode, outline, shapePaths, roundedPath, curvedPath, dedupe,
  });
})(typeof globalThis !== 'undefined' ? globalThis : this);
