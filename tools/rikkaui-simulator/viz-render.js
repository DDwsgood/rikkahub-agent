/* RikkaUI viz renderer: draws the pure layouts from viz-*.js as SVG in real pixels. */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const Viz = NS.Viz;
  const Expr = NS.Expr;
  const SVG = 'http://www.w3.org/2000/svg';
  let kit = null;
  let uid = 0;

  // ===================== SVG helpers =====================

  function el(tag, attrs, parent) {
    const node = document.createElementNS(SVG, tag);
    for (const k in attrs) if (attrs[k] != null) node.setAttribute(k, typeof attrs[k] === 'number' ? String(Math.round(attrs[k] * 100) / 100) : attrs[k]);
    if (parent) parent.appendChild(node);
    return node;
  }
  function textBlock(parent, block, cx, cy, fill, anchor) {
    const step = block.size * 1.32;
    const y0 = cy - (block.lines.length * step) / 2 + step * 0.5 + block.size * 0.35;
    const t = el('text', { x: cx, y: y0, 'text-anchor': anchor || 'middle', 'font-size': block.size, 'font-weight': block.weight, fill }, parent);
    block.lines.forEach((line, i) => {
      const s = el('tspan', { x: cx, y: y0 + i * step }, t);
      s.textContent = line;
    });
    return t;
  }

  const GREEK = {
    alpha: 'α', beta: 'β', gamma: 'γ', delta: 'δ', epsilon: 'ε', varepsilon: 'ε', zeta: 'ζ', eta: 'η', theta: 'θ',
    iota: 'ι', kappa: 'κ', lambda: 'λ', mu: 'μ', nu: 'ν', xi: 'ξ', pi: 'π', rho: 'ρ', sigma: 'σ', tau: 'τ',
    phi: 'φ', varphi: 'φ', chi: 'χ', psi: 'ψ', omega: 'ω',
    Gamma: 'Γ', Delta: 'Δ', Theta: 'Θ', Lambda: 'Λ', Pi: 'Π', Sigma: 'Σ', Phi: 'Φ', Psi: 'Ψ', Omega: 'Ω',
    infty: '∞', cdot: '·', times: '×', div: '÷', le: '≤', leq: '≤', ge: '≥', geq: '≥', ne: '≠', neq: '≠',
    approx: '≈', equiv: '≡', sim: '∼', propto: '∝', pm: '±', mp: '∓', int: '∫', sum: '∑', prod: '∏', partial: '∂',
    nabla: '∇', forall: '∀', exists: '∃', to: '→', rightarrow: '→', leftarrow: '←', degree: '°', prime: '′',
    sin: 'sin', cos: 'cos', tan: 'tan', ln: 'ln', log: 'log', exp: 'exp', lim: 'lim', left: '', right: '',
  };
  const SUP_UNI = { '0': '⁰', '1': '¹', '2': '²', '3': '³', '4': '⁴', '5': '⁵', '6': '⁶', '7': '⁷', '8': '⁸', '9': '⁹', '-': '⁻', '−': '⁻', '+': '⁺', n: 'ⁿ' };
  function readBalanced(s, pos) {
    if (s[pos] !== '{') return null;
    let d = 0;
    for (let i = pos; i < s.length; i++) {
      if (s[i] === '\\') { i++; continue; }
      if (s[i] === '{') d++;
      else if (s[i] === '}' && --d === 0) return { content: s.slice(pos + 1, i), end: i + 1 };
    }
    return null;
  }
  function expandTex(src) {
    let out = '';
    for (let i = 0; i < src.length;) {
      if (src[i] === '\\') {
        let j = i + 1;
        while (j < src.length && /[A-Za-z]/.test(src[j])) j++;
        const cmd = src.slice(i + 1, j);
        if (cmd === 'frac') {
          const a = readBalanced(src, j);
          const b = a ? readBalanced(src, a.end) : null;
          if (a && b) {
            const na = expandTex(a.content);
            const nb = expandTex(b.content);
            out += (na.length > 1 && /[+\-−]/.test(na) ? '(' + na + ')' : na) + '/' + (nb.length > 1 && /[+\-−*/√]/.test(nb) ? '(' + nb + ')' : nb);
            i = b.end;
            continue;
          }
        } else if (cmd === 'sqrt') {
          const a = readBalanced(src, j);
          if (a) {
            const na = expandTex(a.content);
            out += '√' + (na.length > 1 ? '(' + na + ')' : na);
            i = a.end;
            continue;
          }
        } else if (cmd && Object.prototype.hasOwnProperty.call(GREEK, cmd)) {
          const gap = src[j] === ' ' && /^(sin|cos|tan|ln|log|exp|lim)$/.test(cmd) ? ' ' : '';
          out += GREEK[cmd] + gap;
          i = j + (src[j] === ' ' ? 1 : 0);
          continue;
        }
      }
      out += src[i++];
    }
    return out;
  }
  function flattenInnerSup(s) {
    return s.replace(/\^([0-9n+\-−])/g, (_, c) => SUP_UNI[c] || '^' + c).replace(/\{([^{}]*)\}/g, '$1');
  }
  /** Splits "x^2", "e^{-x^2/2}", "x_{10}" and nested $LaTeX$ into baseline / superscript / subscript runs. */
  function mathRuns(raw) {
    const dollar = /\$/.test(raw);
    const s = expandTex(String(raw).replace(/\$/g, ''));
    const runs = [];
    let last = 0;
    for (let i = 0; i < s.length; i++) {
      const ch = s[i];
      const isScript = ch === '^' || (ch === '_' && (dollar || (i > 0 && /[A-Za-zα-ωΑ-Ω)]/.test(s[i - 1]))));
      if (!isScript || i + 1 >= s.length) continue;
      let content = null;
      let end = i + 1;
      if (s[i + 1] === '{') {
        const g = readBalanced(s, i + 1);
        if (g) { content = flattenInnerSup(g.content); end = g.end; }
      } else if (dollar) {
        content = s[i + 1];
        end = i + 2;
      } else {
        const m = s.slice(i + 1).match(ch === '^' ? /^[-−]?[\w.]+/ : /^\w/);
        if (m) { content = m[0]; end = i + 1 + m[0].length; }
      }
      if (content != null) {
        if (i > last) runs.push({ t: s.slice(last, i), k: 0 });
        runs.push({ t: content, k: ch === '^' ? 1 : -1 });
        last = end;
        i = end - 1;
      }
    }
    if (last < s.length) runs.push({ t: s.slice(last), k: 0 });
    return runs;
  }
  const plainMath = (raw) => mathRuns(raw).map((r) => r.t).join('');
  function mathWidth(raw, size, weight) {
    return mathRuns(raw).reduce((w, r) => w + Viz.measureWidth(r.t, r.k ? size * 0.74 : size, weight), 0);
  }
  function mathText(parent, raw, attrs) {
    const size = attrs['font-size'];
    const t = el('text', attrs, parent);
    let shift = 0;
    for (const r of mathRuns(raw)) {
      const want = r.k === 1 ? -size * 0.36 : r.k === -1 ? size * 0.2 : 0;
      const s = el('tspan', { dy: want - shift || null, 'font-size': r.k ? size * 0.74 : null }, t);
      s.textContent = r.t;
      shift = want;
    }
    return t;
  }

  function mix(base, over, a) {
    const p = kit.parseCssColor(base);
    const q = kit.parseCssColor(over);
    if (!p || !q) return over;
    const m = (x, y) => Math.round(x * (1 - a) + y * a);
    return 'rgb(' + m(p.r, q.r) + ',' + m(p.g, q.g) + ',' + m(p.b, q.b) + ')';
  }
  function tint(tone, palette, fallback) {
    const raw = Viz.word(tone);
    if (raw === '' || raw === 'neutral' || raw === 'default' || raw === 'muted') return fallback;
    return kit.toneColor(tone, palette, fallback);
  }
  function dash(line) {
    return line === 'dashed' ? '6 4' : line === 'dotted' ? '1.5 4' : null;
  }

  function stateOf(ctx, key, init) {
    const k = ctx.path + ':' + key;
    if (!ctx.localState.has(k)) ctx.localState.set(k, init());
    return ctx.localState.get(k);
  }
  /** Layout is a pure function of its key, so selection and probe changes never repeat it. */
  function cached(st, key, build) {
    if (st.layoutKey !== key) {
      st.layoutKey = key;
      st.layout = build();
    }
    return st.layout;
  }
  function keyOf(props, names) {
    return JSON.stringify(names.map((n) => Expr.plotKeyValue(props[n] === undefined ? null : props[n])));
  }
  const reduceMotion = () => typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches;

  /** Fits by scaling down to the legibility floor; beyond that keeps a readable scale and scrolls with edge fade hints. */
  function frame(cls, w, h, ctx, st, label) {
    const box = kit.h('div', 'rk-viz ' + cls);
    const avail = ctx.width;
    const fit = Math.min(1, avail / w);
    const overflow = fit < Viz.MIN_SCALE;
    const scale = overflow && !st.fitAll ? Math.max(fit, 0.92) : fit;
    const svg = el('svg', { viewBox: '0 0 ' + Math.ceil(w) + ' ' + Math.ceil(h), width: Math.round(w * scale), height: Math.round(h * scale), role: 'group', 'aria-label': label || null, class: 'rk-viz-svg' });
    if (overflow) {
      const bar = kit.h('div', 'rk-viz-bar');
      const hint = kit.h('span', 'rk-viz-hint', null, st.fitAll ? '已缩至全图' : '左右滑动查看全图');
      const btn = kit.h('button', 'rk-viz-fit', null, st.fitAll ? '放大查看' : '缩放至全图');
      btn.type = 'button';
      btn.setAttribute('data-rk-focus', ctx.path + ':fit');
      btn.addEventListener('click', () => {
        st.fitAll = !st.fitAll;
        ctx.requestRender();
      });
      bar.append(hint, btn);
      box.appendChild(bar);
      const wrap = kit.h('div', 'rk-viz-scroll-wrap' + (!st.fitAll ? ' can-right' : ''));
      const scroll = kit.h('div', 'rk-viz-scroll');
      scroll.setAttribute('data-scroll-x', '1');
      scroll.appendChild(svg);
      wrap.appendChild(scroll);
      box.appendChild(wrap);
      const syncFade = () => {
        const left = scroll.scrollLeft > 4;
        const right = scroll.scrollWidth - scroll.clientWidth - scroll.scrollLeft > 4;
        wrap.classList.toggle('can-left', left);
        wrap.classList.toggle('can-right', right);
      };
      scroll.addEventListener('scroll', () => { st.scrollX = scroll.scrollLeft; syncFade(); }, { passive: true });
      requestAnimationFrame(() => { if (st.scrollX) scroll.scrollLeft = st.scrollX; syncFade(); });
    } else box.appendChild(svg);
    return { box, svg };
  }

  function pressable(node, ctx, key, label, onPress) {
    node.setAttribute('role', 'button');
    node.setAttribute('tabindex', '0');
    node.setAttribute('aria-label', label);
    node.setAttribute('data-rk-focus', ctx.path + ':' + key);
    node.style.cursor = 'pointer';
    node.addEventListener('click', onPress);
    node.addEventListener('keydown', (ev) => {
      if (ev.key !== 'Enter' && ev.key !== ' ') return;
      ev.preventDefault();
      onPress(ev);
    });
  }

  // ===================== Node and edge drawing =====================

  function nodeColors(n, palette) {
    const color = tint(n.tone, palette, null);
    const surface = palette.surface;
    if (!color) {
      const base = palette.dark ? '#94a3b8' : '#64748b';
      if (n.variant === 'solid') return { fill: mix(surface, base, 0.85), stroke: mix(surface, base, 0.85), text: palette.surface, sub: palette.surface };
      return { fill: n.variant === 'outline' ? surface : mix(surface, base, palette.dark ? 0.16 : 0.09), stroke: mix(surface, base, 0.62), text: palette.foreground, sub: palette.mutedForeground };
    }
    if (n.variant === 'solid') {
      const text = kit.bestTextOn(color, palette);
      return { fill: color, stroke: color, text, sub: text };
    }
    return { fill: n.variant === 'outline' ? surface : mix(surface, color, palette.dark ? 0.2 : 0.11), stroke: mix(surface, color, 0.8), text: palette.foreground, sub: palette.mutedForeground };
  }

  function drawNode(parent, n, palette, state) {
    const c = nodeColors(n, palette);
    const g = el('g', { transform: 'translate(' + (n.x - n.w / 2) + ',' + (n.y - n.h / 2) + ')', class: 'rk-viz-node' + (state.dim ? ' dim' : '') }, parent);
    const stroke = state.on ? palette.accent : c.stroke;
    let cy = n.h / 2;
    if (n.shape === 'actor') {
      const x = n.w / 2;
      el('rect', { x: 0, y: 0, width: n.w, height: n.h, fill: 'transparent' }, g);
      el('path', { d: 'M' + (x - 6) + ',9a6,6 0 1 0 12,0a6,6 0 1 0 -12,0M' + x + ',15V26M' + (x - 9) + ',19H' + (x + 9) + 'M' + (x - 8) + ',35L' + x + ',26L' + (x + 8) + ',35', fill: 'none', stroke, 'stroke-width': 1.7, 'stroke-linecap': 'round', 'stroke-linejoin': 'round' }, g);
      cy = n.h - n.textH / 2 - 1;
    } else {
      const p = Viz.shapePaths(n.shape, n.w, n.h);
      if (state.selected) el('path', { d: p.d, fill: 'none', stroke: kit.withAlpha(palette.accent, 0.24), 'stroke-width': 7, 'stroke-linejoin': 'round' }, g);
      el('path', { d: p.d, fill: state.selected && n.variant !== 'solid' ? mix(palette.surface, palette.accent, palette.dark ? 0.26 : 0.14) : c.fill, stroke, 'stroke-width': state.on ? 1.8 : 1.3, 'stroke-linejoin': 'round' }, g);
      if (p.extra) el('path', { d: p.extra, fill: 'none', stroke, 'stroke-width': 1.2 }, g);
      if (n.shape === 'cylinder') cy += 4;
      else if (n.shape === 'document') cy -= 4;
    }
    const top = cy - n.textH / 2;
    const titleX = n.w / 2 + n.iconW / 2;
    textBlock(g, n.title, titleX, top + n.title.h / 2, c.text);
    if (n.iconW) {
      const holder = el('g', { transform: 'translate(' + (titleX - n.title.w / 2 - n.iconW) + ',' + (top + n.title.h / 2 - (n.iconW - 6) / 2) + ')' }, g);
      const icon = kit.iconElement(n.icon, n.iconW - 6, tint(n.tone, palette, palette.mutedForeground), 'line').querySelector('svg');
      if (icon) {
        if (n.variant === 'solid') icon.style.color = c.text;
        icon.setAttribute('aria-hidden', 'true');
        holder.appendChild(icon);
        if (n.variant === 'solid') icon.querySelectorAll('[stroke]').forEach((q) => { if (q.getAttribute('stroke') !== 'none') q.setAttribute('stroke', c.text); });
      }
    }
    if (n.subText) textBlock(g, n.subText, n.w / 2, top + n.title.h + 2 + n.subText.h / 2, c.sub);
    return g;
  }

  /** Arrowheads are drawn as paths, not markers, so they keep the edge colour when exported. */
  function arrowHead(parent, tip, from, color, kind) {
    const a = Math.atan2(tip.y - from.y, tip.x - from.x);
    const len = kind === 'cross' ? 5 : 8.5;
    const half = kind === 'cross' ? 5 : 4;
    const at = (u, v) => (tip.x + Math.cos(a) * u - Math.sin(a) * v).toFixed(1) + ',' + (tip.y + Math.sin(a) * u + Math.cos(a) * v).toFixed(1);
    if (kind === 'cross') el('path', { d: 'M' + at(-len - 5, -half) + 'L' + at(-1, half) + 'M' + at(-len - 5, half) + 'L' + at(-1, -half), stroke: color, 'stroke-width': 1.8, 'stroke-linecap': 'round' }, parent);
    else if (kind === 'open') el('path', { d: 'M' + at(-len, -half - 0.5) + 'L' + at(0, 0) + 'L' + at(-len, half + 0.5), fill: 'none', stroke: color, 'stroke-width': 1.6, 'stroke-linecap': 'round', 'stroke-linejoin': 'round' }, parent);
    else el('path', { d: 'M' + at(-len, -half) + 'L' + at(0, 0) + 'L' + at(-len, half) + 'Z', fill: color, stroke: color, 'stroke-width': 0.8, 'stroke-linejoin': 'round' }, parent);
  }
  /** Shortens the line end under a filled head so the stroke does not poke through the tip. */
  function trimEnd(points, by) {
    const p = points.map((q) => ({ x: q.x, y: q.y }));
    const a = p[p.length - 2];
    const b = p[p.length - 1];
    const l = Math.hypot(b.x - a.x, b.y - a.y) || 1;
    const k = Math.min(by, l * 0.6) / l;
    p[p.length - 1] = { x: b.x - (b.x - a.x) * k, y: b.y - (b.y - a.y) * k };
    return p;
  }

  function drawEdge(parent, e, geo, palette, opt) {
    const color = opt.on ? palette.accent : tint(e.tone, palette, palette.dark ? '#8b98ad' : '#76839a');
    const g = el('g', { class: 'rk-viz-edge' + (opt.dim ? ' dim' : '') }, parent);
    let pts = geo.points;
    if (pts.length < 2) return g;
    const tip = pts[pts.length - 1];
    const before = pts[pts.length - 2];
    const tail = pts[0];
    const after = pts[1];
    const end = e.arrow === 'forward' || e.arrow === 'both';
    const start = e.arrow === 'back' || e.arrow === 'both';
    if (end) pts = trimEnd(pts, 6);
    if (start) pts = trimEnd(pts.slice().reverse(), 6).reverse();
    const width = (e.line === 'thick' ? 2.8 : 1.5) + (opt.on ? 0.5 : 0);
    el('path', {
      d: opt.curved ? Viz.curvedPath(pts, Boolean(geo.label)) : Viz.roundedPath(pts, 8), fill: 'none', stroke: color, 'stroke-width': width,
      'stroke-dasharray': dash(e.line), 'stroke-linecap': e.line === 'dotted' ? 'round' : 'butt', 'stroke-linejoin': 'round',
    }, g);
    if (end) arrowHead(g, tip, before, color);
    if (start) arrowHead(g, tail, after, color);
    return g;
  }
  function drawEdgeLabel(parent, e, geo, palette, opt) {
    if (!geo.label) return;
    const b = geo.label.text;
    const g = el('g', { class: 'rk-viz-edge-label' + (opt.dim ? ' dim' : '') }, parent);
    el('rect', { x: geo.label.x - b.w / 2 - 3, y: geo.label.y - b.h / 2 - 1, width: b.w + 6, height: b.h + 2, rx: 4, fill: palette.surface }, g);
    const toned = tint(e.tone, palette, null);
    textBlock(g, b, geo.label.x, geo.label.y, opt.on ? palette.accent : toned || palette.mutedForeground);
  }

  function glide(st, id, element, x, y) {
    if (!st.pos) return;
    const old = st.pos.get(id);
    if (typeof element.animate !== 'function' || reduceMotion()) return;
    const base = 'translate(' + x + 'px,' + y + 'px)';
    if (!old) element.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 180, easing: 'ease-out' });
    else if (Math.abs(old.x - x) + Math.abs(old.y - y) > 1) {
      element.animate([{ transform: 'translate(' + old.x + 'px,' + old.y + 'px)' }, { transform: base }], { duration: 240, easing: 'cubic-bezier(.2,.8,.2,1)' });
    }
  }

  // ===================== Flow / Tree =====================

  function renderFlow(node, props, ctx) {
    const isTree = node.name === 'Tree' || Viz.word(props.layout) === 'tree';
    const st = stateOf(ctx, 'viz-graph', () => ({ selection: '', folded: null, pos: null }));
    const model = Viz.normalizeGraph(props, isTree);
    if (!model.nodes.length) return kit.diagramFallback(props, ctx);
    if (!st.folded) st.folded = new Set(model.nodes.filter((n) => n.collapsed).map((n) => n.id));
    const scale = Math.max(0.8, Math.min(1.8, ctx.fontScale || 1));
    const mode = Viz.pick(props.layout, ['auto', 'tidy', 'outline'], { tree: 'auto', flow: 'auto' }, 'auto');
    const key = keyOf(props, ['nodes', 'edges', 'groups', 'direction', 'layout']) + '|' + ctx.width + '|' + scale + '|' + Array.from(st.folded).sort().join('\u0000');
    const geo = cached(st, key, () => (isTree ? Viz.layoutTree(model, st.folded, mode, ctx.width, scale) : Viz.layoutFlow(model, ctx.width, scale)));

    const selected = Object.prototype.hasOwnProperty.call(props, 'selected') ? Viz.text(props.selected) : st.selection;
    const forest = geo.forest || (st.forest && st.forestKey === key ? st.forest : Viz.buildForest(model));
    st.forest = forest;
    st.forestKey = key;
    const trail = new Set();
    const trailEdges = new Set();
    for (let cur = selected, k = 0; forest.byId.has(cur) && !trail.has(cur) && k < 80; k++) {
      trail.add(cur);
      const e = forest.parentEdge.get(cur);
      if (!e) break;
      trailEdges.add(e.i);
      cur = e.from;
    }
    // `highlight` lists the ids of an active path; everything else recedes.
    const lit = Array.isArray(props.highlight) ? new Set(props.highlight.map((v) => Viz.text(v)).filter((v) => forest.byId.has(v))) : null;
    const litOrder = lit ? Array.from(props.highlight, (v) => Viz.text(v)) : [];
    const steps = new Set();
    for (let i = 1; i < litOrder.length; i++) steps.add(litOrder[i - 1] + '\u0000' + litOrder[i]);
    const focus = lit && lit.size > 0;

    const alt = props.alt != null ? String(props.alt) : model.nodes.map((n) => n.label).join('、');
    const { box, svg } = frame(isTree ? 'rk-viz-tree' : 'rk-viz-flow', geo.w, geo.h, ctx, st, alt);
    box.dataset.layout = isTree ? (geo.mode || 'graph') + ':' + geo.direction : geo.direction;
    for (const g of geo.groups) {
      const meta = model.groups.find((q) => q.id === g.id);
      const color = tint(meta.tone, ctx.palette, ctx.palette.dark ? '#8b98ad' : '#64748b');
      el('rect', { x: g.x, y: g.y, width: g.w, height: g.h, rx: 12, fill: kit.withAlpha(color, ctx.palette.dark ? 0.1 : 0.06), stroke: kit.withAlpha(color, 0.5), 'stroke-width': 1, 'stroke-dasharray': '5 4' }, svg);
    }
    const curved = model.routing === 'curved' || (model.routing === 'auto' && isTree && geo.mode === 'tidy' && (geo.direction === 'right' || geo.direction === 'left'));
    const byIndex = new Map(model.edges.map((e) => [e.i, e]));
    const edgeState = (e) => {
      if (focus) {
        const on = steps.has(e.from + '\u0000' + e.to) || (e.arrow !== 'forward' && steps.has(e.to + '\u0000' + e.from));
        return { on, dim: !on, curved };
      }
      return { on: trailEdges.has(e.i), dim: false, curved };
    };
    const edgeLayer = el('g', {}, svg);
    const ordered = geo.edges.slice().sort((a, b) => Number(edgeState(byIndex.get(a.i)).on) - Number(edgeState(byIndex.get(b.i)).on));
    for (const g of ordered) drawEdge(edgeLayer, byIndex.get(g.i), g, ctx.palette, edgeState(byIndex.get(g.i)));
    for (const g of ordered) drawEdgeLabel(edgeLayer, byIndex.get(g.i), g, ctx.palette, edgeState(byIndex.get(g.i)));
    for (const g of geo.groups) {
      const meta = model.groups.find((q) => q.id === g.id);
      const color = tint(meta.tone, ctx.palette, ctx.palette.dark ? '#8b98ad' : '#64748b');
      const tw = Viz.measureWidth(meta.label, 11 * scale, 600);
      const hits = (x) => geo.edges.reduce((c, e) => c + e.points.slice(1).filter((q, i) => {
        const r = e.points[i];
        return Math.max(q.x, r.x) > x - 4 && Math.min(q.x, r.x) < x + tw + 4 && Math.max(q.y, r.y) > g.y && Math.min(q.y, r.y) < g.y + 22 * scale;
      }).length, 0);
      const spots = [g.x + 11, g.x + g.w - tw - 11, g.x + (g.w - tw) / 2];
      const x = spots.reduce((best, v) => (hits(v) < hits(best) ? v : best));
      el('rect', { x: x - 3, y: g.y + 5, width: tw + 6, height: 14 * scale, rx: 4, fill: mix(ctx.palette.surface, color, ctx.palette.dark ? 0.1 : 0.06) }, edgeLayer);
      const t = el('text', { x, y: g.y + 11 * scale + 5, 'font-size': 11 * scale, 'font-weight': 600, fill: mix(ctx.palette.foreground, color, 0.6) }, edgeLayer);
      t.textContent = meta.label;
    }
    if (st.pos && st.lastKey !== key && typeof edgeLayer.animate === 'function' && !reduceMotion()) edgeLayer.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 260, easing: 'ease-in' });

    const pos = new Map();
    for (const n of geo.nodes) {
      const on = focus ? lit.has(n.id) : trail.has(n.id);
      const g = drawNode(svg, n, ctx.palette, { on, selected: n.id === selected, dim: focus && !on });
      const into = (model.ins.get(n.id) || []).map((e) => forest.byId.get(e.from).label + (e.label ? ' · ' + e.label : ''));
      pressable(g, ctx, 'n:' + n.id, (into.length ? into.join(' / ') + ' → ' : '') + n.label, () => {
        st.selection = n.id;
        kit.emit(node, ctx, 'selected', n.id);
      });
      g.setAttribute('aria-pressed', n.id === selected ? 'true' : 'false');
      pos.set(n.id, { x: n.x - n.w / 2, y: n.y - n.h / 2 });
      if (st.lastKey !== key) glide(st, n.id, g, n.x - n.w / 2, n.y - n.h / 2);
    }
    if (isTree && forest.isForest) for (const n of geo.nodes) {
      const kids = forest.kids.get(n.id);
      if (!kids.length) continue;
      const closed = st.folded.has(n.id);
      const at = geo.mode === 'outline' ? { x: n.x + n.w / 2 + 15, y: n.y }
        : geo.direction === 'right' ? { x: n.x + n.w / 2, y: n.y } : geo.direction === 'left' ? { x: n.x - n.w / 2, y: n.y }
          : geo.mode === 'stacked' && !closed && kids.every((k) => !forest.kids.get(k).length || st.folded.has(k)) && kids.length > 1 ? { x: n.x - n.w / 2 + 9, y: n.y + n.h / 2 }
            : { x: n.x, y: n.y + (geo.direction === 'up' ? -n.h / 2 : n.h / 2) };
      const g = el('g', { class: 'rk-viz-fold' }, svg);
      el('circle', { cx: at.x, cy: at.y, r: 15, fill: 'transparent' }, g);
      el('circle', { cx: at.x, cy: at.y, r: closed ? 8.5 : 6.5, fill: closed ? ctx.palette.accent : ctx.palette.surface, stroke: closed ? ctx.palette.accent : mix(ctx.palette.surface, ctx.palette.mutedForeground, 0.7), 'stroke-width': 1.2 }, g);
      if (closed) {
        const t = el('text', { x: at.x, y: at.y + 3.3, 'text-anchor': 'middle', 'font-size': 9.5, 'font-weight': 700, fill: kit.bestTextOn(ctx.palette.accent, ctx.palette) }, g);
        const count = (id) => forest.kids.get(id).reduce((s, k) => s + 1 + count(k), 0);
        t.textContent = String(count(n.id));
      } else el('path', { d: 'M' + (at.x - 3) + ',' + at.y + 'h6', stroke: ctx.palette.mutedForeground, 'stroke-width': 1.5, 'stroke-linecap': 'round' }, g);
      pressable(g, ctx, 'f:' + n.id, n.label + (closed ? ' 展开' : ' 折叠'), (ev) => {
        ev.stopPropagation();
        if (closed) st.folded.delete(n.id);
        else st.folded.add(n.id);
        ctx.requestRender();
      });
      g.setAttribute('aria-expanded', closed ? 'false' : 'true');
    }
    st.pos = pos;
    st.lastKey = key;
    return box;
  }

  // ===================== Sequence =====================

  function renderSequence(node, props, ctx) {
    const st = stateOf(ctx, 'viz-seq', () => ({ index: -1 }));
    const scale = Math.max(0.8, Math.min(1.8, ctx.fontScale || 1));
    const key = keyOf(props, ['participants', 'messages', 'activations']) + '|' + ctx.width + '|' + scale;
    const geo = cached(st, key, () => {
      const model = Viz.normalizeSequence(props);
      return model.messages.length ? Viz.layoutSequence(model, ctx.width, scale) : null;
    });
    if (!geo) return kit.diagramFallback(props, ctx);
    const current = typeof props.step === 'number' && Number.isFinite(props.step) ? Math.trunc(props.step) : st.index;
    const reveal = props.reveal === true;
    const p = ctx.palette;
    const alt = props.alt != null ? String(props.alt) : geo.actors.map((a) => a.label).join('、');
    const { box, svg } = frame('rk-viz-seq', geo.w, geo.h, ctx, st, alt);
    box.dataset.layout = 'seq:' + geo.actors.length;
    const line = p.dark ? '#5d6a80' : '#a9b4c4';
    const isFuture = (stepIdx) => reveal && current >= 0 && stepIdx > current;

    for (const b of geo.blocks) {
      const color = tint(b.tone, p, p.dark ? '#8b98ad' : '#64748b');
      el('rect', { x: b.x, y: b.y, width: b.w, height: b.h, rx: 6, fill: kit.withAlpha(color, p.dark ? 0.09 : 0.05), stroke: kit.withAlpha(color, 0.65), 'stroke-width': 1, class: isFuture(b.firstStep) ? 'dim' : null }, svg);
    }
    geo.actors.forEach((a, i) => {
      el('line', { x1: geo.xs[i], y1: geo.headH, x2: geo.xs[i], y2: geo.bodyEnd, stroke: line, 'stroke-width': 1.1, 'stroke-dasharray': '5 4' }, svg);
    });
    const active = geo.messages[current];
    for (const b of geo.bars) {
      const on = active && active.y >= b.y - 1 && active.y <= b.y + b.h + 1 && (active.a === b.lane || active.b === b.lane);
      const fill = on ? mix(p.surface, p.accent, 0.35) : mix(p.surface, p.dark ? '#94a3b8' : '#64748b', 0.24);
      const stroke = on ? p.accent : mix(p.surface, p.dark ? '#94a3b8' : '#64748b', 0.75);
      if (reveal && current >= 0 && active && b.startIndex <= current && b.endIndex > current && active.y >= b.y - 1 && active.y < b.y + b.h - 4) {
        const splitY = Math.min(b.y + b.h - 2, Math.max(b.y + 6, active.y + 4));
        el('rect', { x: b.x, y: b.y, width: b.w, height: splitY - b.y, rx: 2, fill, stroke, 'stroke-width': 1 }, svg);
        el('rect', { x: b.x, y: splitY, width: b.w, height: b.y + b.h - splitY, rx: 2, fill: mix(p.surface, p.dark ? '#94a3b8' : '#64748b', 0.24), stroke: mix(p.surface, p.dark ? '#94a3b8' : '#64748b', 0.75), 'stroke-width': 1, class: 'dim' }, svg);
      } else {
        el('rect', { x: b.x, y: b.y, width: b.w, height: b.h, rx: 2, fill, stroke, 'stroke-width': 1, class: isFuture(b.startIndex) ? 'dim' : null }, svg);
      }
    }
    for (const b of geo.blocks) {
      const color = tint(b.tone, p, p.dark ? '#8b98ad' : '#64748b');
      const bg = el('g', { class: isFuture(b.firstStep) ? 'dim' : null }, svg);
      b.parts.forEach((part, i) => {
        const pg = el('g', { class: !isFuture(b.firstStep) && isFuture(part.firstStep) ? 'dim' : null }, bg);
        if (i > 0) el('line', { x1: b.x, y1: part.y - 4, x2: b.x + b.w, y2: part.y - 4, stroke: kit.withAlpha(color, 0.65), 'stroke-dasharray': '6 4' }, pg);
        else {
          const hgt = 16 * scale;
          el('path', { d: 'M' + b.x + ',' + (b.y + 6) + 'q0,-6 6,-6h' + (b.tagW - 6) + 'v' + (hgt - 5) + 'l-5,5h' + (5 - b.tagW) + 'z', fill: mix(p.surface, color, 0.22), stroke: kit.withAlpha(color, 0.65) }, pg);
          const t = el('text', { x: b.x + 7, y: b.y + hgt * 0.5 + 4 * scale, 'font-size': 11 * scale, 'font-weight': 700, fill: mix(p.foreground, color, 0.4) }, pg);
          t.textContent = b.kind;
        }
        if (part.box.w) {
          el('rect', { x: part.x - 3, y: part.y, width: part.box.w + 6, height: part.box.h + 2, rx: 4, fill: p.surface, opacity: 0.96 }, pg);
          textBlock(pg, part.box, part.x, part.y + 1 + part.box.h / 2, mix(p.foreground, color, 0.4), 'start');
        }
      });
    }
    for (const d of geo.dividers) {
      const dg = el('g', { class: isFuture(d.firstStep) ? 'dim' : null }, svg);
      el('line', { x1: 2, y1: d.y, x2: geo.w - 2, y2: d.y, stroke: line, 'stroke-width': 1.2 }, dg);
      el('rect', { x: geo.w / 2 - d.box.w / 2 - 10, y: d.y - d.box.h / 2 - 2, width: d.box.w + 20, height: d.box.h + 4, rx: 9, fill: mix(p.surface, p.mutedForeground, 0.14), stroke: line }, dg);
      textBlock(dg, d.box, geo.w / 2, d.y, p.foreground);
    }
    for (const q of geo.notes) {
      const ng = el('g', { class: isFuture(q.afterStep) ? 'dim' : null }, svg);
      const color = tint(q.tone, p, p.warning);
      el('path', { d: Viz.shapePaths('note', q.w, q.h).d, transform: 'translate(' + q.x + ',' + q.y + ')', fill: mix(p.surface, color, p.dark ? 0.2 : 0.12), stroke: mix(p.surface, color, 0.6) }, ng);
      el('path', { d: Viz.shapePaths('note', q.w, q.h).extra, transform: 'translate(' + q.x + ',' + q.y + ')', fill: 'none', stroke: mix(p.surface, color, 0.6) }, ng);
      textBlock(ng, q.box, q.x + q.w / 2, q.y + q.h / 2, p.foreground);
    }
    geo.messages.forEach((m, i) => {
      const on = i === current;
      const color = on ? p.accent : tint(m.tone, p, p.dark ? '#a9b5c8' : '#4b586c');
      const g = el('g', { class: 'rk-viz-msg' + (reveal && current >= 0 && i > current ? ' dim' : '') }, svg);
      const lo = Math.min(m.x0, m.x1, m.labelX - m.box.w / 2, m.a === m.b && m.loopSign < 0 ? geo.xs[m.a] - 30 : Infinity) - 6;
      const hi = Math.max(m.x0, m.x1, m.labelX + m.box.w / 2, m.a === m.b && m.loopSign > 0 ? geo.xs[m.a] + 30 : 0) + 6;
      el('rect', { x: Math.max(0, lo), y: m.top, width: Math.min(geo.w, hi) - Math.max(0, lo), height: m.bottom - m.top, rx: 6, fill: on ? kit.withAlpha(p.accent, 0.1) : 'transparent', class: 'rk-viz-hit' }, g);
      const width = m.line === 'thick' ? 2.6 : 1.5;
      let tip;
      let from;
      let tail;
      if (m.a === m.b) {
        const out = geo.xs[m.a] + m.loopSign * 26;
        tip = { x: m.x1, y: m.y };
        from = { x: out, y: m.y };
        tail = { x: m.x0, y: m.y0 };
        el('path', { d: Viz.roundedPath([tail, { x: out, y: m.y0 }, from, { x: m.x1 + m.loopSign * 5, y: m.y }], 5), fill: 'none', stroke: color, 'stroke-width': width, 'stroke-dasharray': dash(m.line) }, g);
      } else {
        const dir = Math.sign(m.x1 - m.x0);
        tip = { x: m.x1, y: m.y };
        tail = from = { x: m.x0, y: m.y };
        const end = m.arrow === 'forward' || m.arrow === 'both';
        const start = m.arrow === 'back' || m.arrow === 'both';
        el('line', { x1: m.x0 + (start ? dir * 6 : 0), y1: m.y, x2: m.x1 - (end && m.head !== 'open' ? dir * 6 : 0), y2: m.y, stroke: color, 'stroke-width': width, 'stroke-dasharray': dash(m.line), 'stroke-linecap': m.line === 'dotted' ? 'round' : null }, g);
      }
      const head = m.head || (m.isReturn ? 'open' : 'filled');
      if (m.arrow === 'forward' || m.arrow === 'both') arrowHead(g, tip, from, color, head);
      if (m.arrow === 'back' || m.arrow === 'both') arrowHead(g, tail, m.a === m.b ? { x: tail.x + m.loopSign * 9, y: tail.y } : tip, color, head);
      if (m.box.w) {
        el('rect', { x: m.labelX - m.box.w / 2 - 3, y: m.labelY - m.box.h / 2, width: m.box.w + 6, height: m.box.h, rx: 3, fill: on ? mix(p.surface, p.accent, 0.1) : p.surface, opacity: on ? 1 : 0.9 }, g);
        textBlock(g, Object.assign({}, m.box, { weight: on ? 700 : 500 }), m.labelX, m.labelY, on ? p.accent : m.tone ? color : p.foreground);
      }
      pressable(g, ctx, 'm:' + i, (i + 1) + '. ' + geo.actors[m.a].label + ' → ' + geo.actors[m.b].label + ': ' + m.label, () => {
        st.index = i;
        kit.emit(node, ctx, 'step', i);
      });
      g.setAttribute('aria-pressed', on ? 'true' : 'false');
    });
    geo.actors.forEach((a, i) => {
      const on = active && (active.a === i || active.b === i);
      drawNode(svg, a, p, { on });
      if (geo.footer) drawNode(svg, Object.assign({}, a, { y: geo.bodyEnd + a.h / 2 + 1 }), p, { on });
    });
    return box;
  }

  // ===================== Plot =====================

  const PLOT_KEYS = ['data', 'fn', 'functions', 'series', 'label', 'color', 'tone', 'mode', 'fit', 'domain', 'range', 'xAxis', 'yAxis', 'xLabel', 'xUnit', 'yLabel', 'yUnit',
    'xScale', 'yScale', 'xTicks', 'yTicks', 'xFormat', 'yFormat', 'grid', 'axes', 'legend', 'points', 'features', 'asymptotes', 'lines', 'areas', 'bands', 'aspect', 'height', 'title'];

  function plotLayout(props, ctx, scale) {
    const fs = 11 * scale;
    const W = ctx.width;
    const H = Math.max(120, Math.min(420, typeof props.height === 'number' && Number.isFinite(props.height) ? props.height : 240));
    const draft = Viz.plotModel(props, W - 56, H - 48);
    if (!draft) return null;
    const { x, y } = draft;
    const axisTitle = (a) => (a.label && a.unit ? a.label + ' (' + a.unit + ')' : a.label || (a.unit ? '(' + a.unit + ')' : ''));
    const xTitle = axisTitle(x);
    const yTitle = axisTitle(y);
    const zeroIn = (s) => !s.log && s.lo < 0 && s.hi > 0;
    const zeroInterior = (s) => zeroIn(s) && s.frac(0) > 0.1 && s.frac(0) < 0.9;
    const style = Viz.pick(props.axes, ['auto', 'box', 'cross', 'none'], null, 'auto');
    const cross = style === 'cross' ? zeroIn(draft.sx) && zeroIn(draft.sy)
      : style === 'auto' && !draft.series.length && !x.unit && !y.unit && zeroInterior(draft.sx) && zeroInterior(draft.sy);
    const yCount = Math.max(3, Math.min(7, Math.round((H - 40) / 40)));
    const yTicks = Viz.plotTicks(draft.sy, y, yCount);
    const tickW = Math.max(0, ...yTicks.major.map((t) => mathWidth(t.label, fs, 400)));
    const bare = style === 'none';
    const m = cross || bare ? { l: 10, r: 14, t: 16, b: 12 }
      : { l: Math.ceil(tickW) + 9 + (yTitle ? fs * 1.5 : 2), r: 12, t: 10, b: Math.ceil(fs * 1.5) + 5 + (xTitle ? fs * 1.45 : 0) };
    const w = W - m.l - m.r;
    const h = H - m.t - m.b;
    // The equal-aspect and refinement passes need the final plot box.
    const model = Viz.plotModel(props, w, h);
    const longest = Math.max(20, ...Viz.plotTicks(model.sx, x, 6).major.map((t) => mathWidth(t.label, fs, 400)));
    const xTicks = Viz.plotTicks(model.sx, x, Math.max(2, Math.min(9, Math.floor(w / (longest + 20)))));
    return { model, W, H, m, w, h, cross, bare, xTicks, yTicks: Viz.plotTicks(model.sy, y, yCount), xTitle, yTitle, fs };
  }

  function hexTone(palette, tone, i) {
    return tint(tone, palette, palette.chartColors[i % palette.chartColors.length]);
  }

  function renderPlot(node, props, ctx) {
    const st = stateOf(ctx, 'viz-plot', () => ({ probe: null, id: 'rkv' + ++uid }));
    const scale = Math.max(0.8, Math.min(1.8, ctx.fontScale || 1));
    const key = keyOf(props, PLOT_KEYS) + '|' + ctx.width + '|' + scale;
    const L = cached(st, key, () => plotLayout(props, ctx, scale));
    if (!L) return kit.diagramFallback(props, ctx);
    const { model, W, H, m, w, h, cross, bare, fs } = L;
    const p = ctx.palette;
    const X = (v) => m.l + model.sx.frac(v) * w;
    const Y = (v) => m.t + (1 - model.sy.frac(v)) * h;
    const curveColor = new Map();
    let slot = 0;
    for (const s of model.series) s.paint = hexTone(p, s.tone, slot++);
    for (const c of model.allCurves) curveColor.set(c.index, hexTone(p, c.tone, slot++));
    const guideColor = (g) => tint(g.tone, p, g.kind === 'asymptote' ? p.danger : p.mutedForeground);

    const box = kit.h('div', 'rk-viz rk-viz-plot');
    box.dataset.layout = cross ? 'cross' : bare ? 'bare' : 'box';
    if (props.title != null) box.appendChild(kit.h('div', 'rk-viz-title', null, String(props.title)));
    const svg = el('svg', { viewBox: '0 0 ' + W + ' ' + H, width: W, height: H, class: 'rk-viz-svg', role: 'img', 'aria-label': props.alt != null ? String(props.alt) : model.curves.map((c) => plainMath(c.label)).concat(model.series.map((s) => s.label)).filter(Boolean).join('、') || 'plot' });
    box.appendChild(svg);
    const defs = el('defs', {}, svg);
    const clip = el('clipPath', { id: st.id + 'c' }, defs);
    el('rect', { x: m.l, y: m.t, width: w, height: h }, clip);

    // --- grid
    const grid = props.grid === false ? 'none' : Viz.pick(props.grid, ['none', 'x', 'y', 'both', 'minor'], { off: 'none', false: 'none', true: 'both', major: 'both' }, 'both');
    const gridG = el('g', { class: 'rk-viz-grid' }, svg);
    const gl = (x1, y1, x2, y2, minor) => el('line', { x1, y1, x2, y2, stroke: p.mutedForeground, 'stroke-opacity': minor ? 0.09 : 0.2, 'stroke-width': 1 }, gridG);
    if (grid !== 'none') {
      const minorX = grid === 'minor' || (model.sx.log && grid !== 'y');
      const minorY = grid === 'minor' || (model.sy.log && grid !== 'x');
      if (minorX) for (const t of L.xTicks.minor) gl(X(t.v), m.t, X(t.v), m.t + h, true);
      if (minorY) for (const t of L.yTicks.minor) gl(m.l, Y(t.v), m.l + w, Y(t.v), true);
      if (grid !== 'y') for (const t of L.xTicks.major) gl(X(t.v), m.t, X(t.v), m.t + h);
      if (grid !== 'x') for (const t of L.yTicks.major) gl(m.l, Y(t.v), m.l + w, Y(t.v));
    }

    const plotG = el('g', { 'clip-path': 'url(#' + st.id + 'c)' }, svg);
    // Boxes that floating labels must avoid, and points sampled along drawn lines.
    const busy = [];
    const ink = [];
    const labelJobs = [];

    for (const b of model.bands) {
      const color = tint(b.tone, p, p.info);
      const r = b.axis === 'x' ? { x: X(b.lo), y: m.t, w: X(b.hi) - X(b.lo), h } : { x: m.l, y: Y(b.hi), w, h: Y(b.lo) - Y(b.hi) };
      el('rect', { x: r.x, y: r.y, width: r.w, height: r.h, fill: kit.withAlpha(color, p.dark ? 0.16 : 0.1) }, plotG);
      if (b.label) labelJobs.push({ text: b.label, color, at: b.axis === 'x' ? [[r.x + r.w / 2, r.y + fs * 0.9, 'middle'], [r.x + r.w / 2, r.y + r.h - fs, 'middle']] : [[r.x + r.w - 6, r.y + fs * 0.9, 'end'], [r.x + 6, r.y + fs * 0.9, 'start']], rank: 3 });
    }
    model.areas.forEach((a, i) => {
      const color = a.tone != null ? tint(a.tone, p, p.accent) : curveColor.get(a.curve) || p.accent;
      let fill = kit.withAlpha(color, p.dark ? 0.3 : 0.2);
      if (a.pattern === 'hatch') {
        const pat = el('pattern', { id: st.id + 'h' + i, width: 7, height: 7, patternUnits: 'userSpaceOnUse', patternTransform: 'rotate(45)' }, defs);
        el('line', { x1: 0, y1: 0, x2: 0, y2: 7, stroke: color, 'stroke-width': 1.6, 'stroke-opacity': 0.55 }, pat);
        fill = 'url(#' + st.id + 'h' + i + ')';
      }
      let cx = 0;
      let cy = 0;
      let mass = 0;
      for (const s of a.strips) {
        const d = s.map((q, k) => (k ? 'L' : 'M') + X(q.x).toFixed(1) + ',' + Y(q.a).toFixed(1)).join('') + s.slice().reverse().map((q) => 'L' + X(q.x).toFixed(1) + ',' + Y(q.b).toFixed(1)).join('') + 'Z';
        el('path', { d, fill, stroke: 'none' }, plotG);
        if (a.edges) for (const q of [s[0], s[s.length - 1]]) el('line', { x1: X(q.x), y1: Y(q.a), x2: X(q.x), y2: Y(q.b), stroke: color, 'stroke-width': 1.2, 'stroke-dasharray': '4 3' }, plotG);
        for (const q of s) {
          const ya = Math.max(m.t, Math.min(m.t + h, Y(q.a)));
          const yb = Math.max(m.t, Math.min(m.t + h, Y(q.b)));
          const k = Math.abs(ya - yb);
          cx += X(q.x) * k;
          cy += ((ya + yb) / 2) * k;
          mass += k;
        }
      }
      const value = a.divergent ? '积分发散' : a.value != null ? '∫ = ' + Viz.plotFormat(a.value, 'auto') : '';
      const text = [a.label, value].filter(Boolean).join(a.label && value ? '  ' : '');
      if (text && mass > 0) {
        const [gx, gy] = [cx / mass, cy / mass];
        labelJobs.push({ text, color, at: [[gx, gy, 'middle'], [gx, gy - fs * 1.6, 'middle'], [gx, gy + fs * 1.6, 'middle'], [gx, m.t + fs, 'middle']], rank: 1, inside: true });
      }
    });

    // --- axes
    const axisColor = mix(p.surface, p.foreground, 0.72);
    const axisG = el('g', {}, svg);
    const tickText = (text, tx, ty, anchor) => mathText(axisG, text, { x: tx, y: ty, 'text-anchor': anchor, 'font-size': fs, fill: p.mutedForeground, class: 'rk-viz-tick', stroke: cross ? p.surface : null, 'stroke-width': cross ? 3 : null, 'stroke-linejoin': 'round', 'paint-order': 'stroke' });
    if (cross) {
      const ox = X(0);
      const oy = Y(0);
      el('path', { d: 'M' + (m.l - 4) + ',' + oy + 'H' + (m.l + w + 6) + 'M' + ox + ',' + (m.t + h + 4) + 'V' + (m.t - 6), stroke: axisColor, 'stroke-width': 1.3 }, axisG);
      arrowHead(axisG, { x: m.l + w + 11, y: oy }, { x: 0, y: oy }, axisColor);
      arrowHead(axisG, { x: ox, y: m.t - 11 }, { x: ox, y: H }, axisColor);
      for (let k = 0; k <= w; k += 7) ink.push([m.l + k, oy]);
      for (let k = 0; k <= h; k += 7) ink.push([ox, m.t + k]);
      const below = oy + fs * 1.25 < H - 1;
      const leftSide = ox > 26 * scale;
      for (const t of L.xTicks.major) {
        if (Math.abs(X(t.v) - ox) < 2) continue;
        el('line', { x1: X(t.v), y1: oy - 3, x2: X(t.v), y2: oy + 3, stroke: axisColor }, axisG);
        const half = mathWidth(t.label, fs, 400) / 2;
        const tx = Math.max(half + 1, Math.min(W - half - 1, X(t.v)));
        tickText(t.label, tx, below ? oy + fs * 1.2 : oy - 6, 'middle');
        busy.push({ x: tx - half, y: oy + 2, w: half * 2, h: fs * 1.2 });
      }
      for (const t of L.yTicks.major) {
        if (Math.abs(Y(t.v) - oy) < 2) continue;
        el('line', { x1: ox - 3, y1: Y(t.v), x2: ox + 3, y2: Y(t.v), stroke: axisColor }, axisG);
        tickText(t.label, leftSide ? ox - 6 : ox + 6, Y(t.v) + fs * 0.35, leftSide ? 'end' : 'start');
        const tw = mathWidth(t.label, fs, 400);
        busy.push({ x: leftSide ? ox - 6 - tw : ox + 6, y: Y(t.v) - fs * 0.6, w: tw, h: fs * 1.2 });
      }
      tickText('0', leftSide ? ox - 5 : ox + 5, below ? oy + fs * 1.2 : oy - 5, leftSide ? 'end' : 'start');
      const xt = L.xTitle || 'x';
      const yt = L.yTitle || 'y';
      const xw = mathWidth(xt, fs + 1, 600);
      const xy = oy - 8 > fs ? oy - 8 : oy + fs * 2.4;
      mathText(axisG, xt, { x: W - 2, y: xy, 'text-anchor': 'end', 'font-size': fs + 1, 'font-weight': 600, 'font-style': L.xTitle ? null : 'italic', fill: p.foreground });
      busy.push({ x: W - 2 - xw, y: xy - fs, w: xw, h: fs * 1.3 });
      const yw = mathWidth(yt, fs + 1, 600);
      const yRight = ox + 9 + yw < W;
      mathText(axisG, yt, { x: yRight ? ox + 9 : ox - 9, y: fs, 'text-anchor': yRight ? 'start' : 'end', 'font-size': fs + 1, 'font-weight': 600, 'font-style': L.yTitle ? null : 'italic', fill: p.foreground });
      busy.push({ x: yRight ? ox + 5 : ox - 13 - yw, y: 0, w: yw + 8, h: fs * 1.4 });
    } else if (!bare) {
      el('path', { d: 'M' + m.l + ',' + m.t + 'V' + (m.t + h) + 'H' + (m.l + w), fill: 'none', stroke: axisColor, 'stroke-width': 1.3 }, axisG);
      if (!model.sx.log && model.sx.lo < 0 && model.sx.hi > 0) el('line', { x1: X(0), y1: m.t, x2: X(0), y2: m.t + h, stroke: axisColor, 'stroke-opacity': 0.5 }, axisG);
      if (!model.sy.log && model.sy.lo < 0 && model.sy.hi > 0) el('line', { x1: m.l, y1: Y(0), x2: m.l + w, y2: Y(0), stroke: axisColor, 'stroke-opacity': 0.5 }, axisG);
      let prev = -Infinity;
      for (const t of L.xTicks.major) {
        const half = mathWidth(t.label, fs, 400) / 2;
        const tx = Math.max(half + 1, Math.min(W - half - 1, X(t.v)));
        el('line', { x1: X(t.v), y1: m.t + h, x2: X(t.v), y2: m.t + h + 4, stroke: axisColor }, axisG);
        if (tx - half < prev + 4) continue;
        prev = tx + half;
        tickText(t.label, tx, m.t + h + 5 + fs, 'middle');
      }
      for (const t of L.yTicks.major) {
        el('line', { x1: m.l - 4, y1: Y(t.v), x2: m.l, y2: Y(t.v), stroke: axisColor }, axisG);
        tickText(t.label, m.l - 6, Y(t.v) + fs * 0.35, 'end');
      }
      if (L.xTitle) mathText(axisG, L.xTitle, { x: m.l + w / 2, y: H - 3, 'text-anchor': 'middle', 'font-size': fs + 0.5, 'font-weight': 600, fill: p.foreground });
      if (L.yTitle) mathText(axisG, L.yTitle, { x: 0, y: 0, transform: 'translate(' + (fs + 0.5) + ',' + (m.t + h / 2) + ') rotate(-90)', 'text-anchor': 'middle', 'font-size': fs + 0.5, 'font-weight': 600, fill: p.foreground });
    }

    // --- asymptotes and reference lines
    for (const g of model.guides) {
      const color = guideColor(g);
      const attrs = { stroke: color, 'stroke-width': g.kind === 'asymptote' ? 1.3 : 1.4, 'stroke-dasharray': dash(g.line), 'stroke-opacity': 0.9, fill: 'none' };
      if (g.x != null) {
        el('line', Object.assign({ x1: X(g.x), y1: m.t, x2: X(g.x), y2: m.t + h }, attrs), plotG);
        for (let k = 0; k <= 20; k++) ink.push([X(g.x), m.t + (h * k) / 20]);
        if (g.label) labelJobs.push({ text: g.label, color, at: [[X(g.x) + 5, m.t + fs * 0.8, 'start'], [X(g.x) - 5, m.t + fs * 0.8, 'end'], [X(g.x) + 5, m.t + h - fs * 0.8, 'start'], [X(g.x) - 5, m.t + h - fs * 0.8, 'end']], rank: 2 });
      } else {
        const f = g.call ? null : (v) => g.slope * v + g.b;
        const pts = g.pts || Array.from({ length: 41 }, (_, k) => { const v = model.sx.value(k / 40); return { x: v, y: f(v) }; });
        let d = '';
        let pen = false;
        for (const q of pts) {
          if (q.y == null) { pen = false; continue; }
          d += (pen ? 'L' : 'M') + X(q.x).toFixed(1) + ',' + Y(q.y).toFixed(1);
          pen = true;
          ink.push([X(q.x), Y(q.y)]);
        }
        el('path', Object.assign({ d }, attrs), plotG);
        if (g.label) {
          const at = [];
          for (const k of [0.97, 0.03, 0.84, 0.16, 0.7, 0.3]) {
            const v = model.sx.value(k);
            const q = pts.reduce((best, r) => (r.y != null && (!best || Math.abs(r.x - v) < Math.abs(best.x - v)) ? r : best), null);
            if (!q || Y(q.y) < m.t || Y(q.y) > m.t + h) continue;
            const anchor = k > 0.8 ? 'end' : k < 0.2 ? 'start' : 'middle';
            at.push([X(q.x), Y(q.y) - fs * 0.8, anchor], [X(q.x), Y(q.y) + fs * 0.9, anchor]);
          }
          labelJobs.push({ text: g.label, color, at, rank: 2 });
        }
      }
    }

    // --- curves and series
    const strokeRun = (pts, color, opt) => {
      let d = '';
      let pen = false;
      for (const q of pts) {
        if (q.y == null) { pen = false; continue; }
        d += (pen ? 'L' : 'M') + X(q.x).toFixed(1) + ',' + Y(q.y).toFixed(1);
        pen = true;
      }
      if (d) el('path', { d, fill: 'none', stroke: color, 'stroke-width': opt.width || 2.1, 'stroke-dasharray': dash(opt.line), 'stroke-linejoin': 'round', 'stroke-linecap': 'round' }, plotG);
    };
    const inBox = (px, py, pad) => px >= m.l - pad && px <= m.l + w + pad && py >= m.t - pad && py <= m.t + h + pad;
    const addInk = (pts) => {
      let last = null;
      for (const q of pts) {
        if (q.y == null) { last = null; continue; }
        const c = [X(q.x), Y(q.y)];
        if (last) {
          const n = Math.min(12, Math.floor(Math.hypot(c[0] - last[0], c[1] - last[1]) / 6));
          for (let k = 1; k < n; k++) ink.push([last[0] + ((c[0] - last[0]) * k) / n, last[1] + ((c[1] - last[1]) * k) / n]);
        }
        ink.push(c);
        last = c;
      }
    };
    const barSets = model.series.filter((s) => s.mode === 'bars');
    model.series.forEach((s) => {
      if (s.fitted) {
        const lo = Math.min(...s.pts.map((q) => q.x));
        const hi = Math.max(...s.pts.map((q) => q.x));
        const pts = Array.from({ length: 81 }, (_, k) => { const v = lo + ((hi - lo) * k) / 80; return { x: v, y: s.fitted.fn(v) }; });
        strokeRun(pts, s.paint, { width: 1.8, line: 'dashed' });
        addInk(pts);
      }
      if (s.mode === 'bars') {
        const xs = s.pts.map((q) => X(q.x)).sort((a, b) => a - b);
        let gap = xs.length > 1 ? Infinity : w * 0.3;
        for (let k = 1; k < xs.length; k++) if (xs[k] > xs[k - 1]) gap = Math.min(gap, xs[k] - xs[k - 1]);
        const bw = Math.max(2, (gap * 0.76) / barSets.length);
        const off = (barSets.indexOf(s) - (barSets.length - 1) / 2) * bw;
        const base = Y(model.sy.log ? model.sy.lo : 0);
        for (const q of s.pts) if (q.y != null) el('rect', { x: X(q.x) + off - bw / 2 + 0.5, y: Math.min(base, Y(q.y)), width: bw - 1, height: Math.abs(base - Y(q.y)), rx: 1.5, fill: kit.withAlpha(s.paint, 0.72) }, plotG);
      } else {
        const sorted = s.pts.slice().sort((a, b) => a.x - b.x);
        if (s.mode === 'step') {
          const st2 = [];
          sorted.forEach((q, k) => {
            if (k && q.y != null && sorted[k - 1].y != null) st2.push({ x: q.x, y: sorted[k - 1].y });
            st2.push(q);
          });
          strokeRun(st2, s.paint, { line: s.line });
          addInk(st2);
        } else if (s.mode !== 'points') {
          strokeRun(sorted, s.paint, { line: s.line });
          addInk(sorted);
        }
        for (const q of s.pts) if (q.y != null) {
          if (q.err) {
            const [cx, y0, y1] = [X(q.x), Y(q.y - q.err[0]), Y(q.y + q.err[1])];
            el('path', { d: 'M' + cx + ',' + y0 + 'V' + y1 + 'M' + (cx - 4) + ',' + y0 + 'h8M' + (cx - 4) + ',' + y1 + 'h8', stroke: s.paint, 'stroke-width': 1.3, fill: 'none' }, plotG);
            busy.push({ x: cx - 4, y: y1, w: 8, h: y0 - y1 });
          }
          if (s.mode !== 'line' && s.mode !== 'step') marker(plotG, s.marker, X(q.x), Y(q.y), s.paint, 3.2, p);
          if (q.label) labelJobs.push({ text: q.label, color: s.paint, at: around(X(q.x), Y(q.y), fs), rank: 1 });
        }
      }
    });
    for (const c of model.curves) {
      strokeRun(c.pts, curveColor.get(c.index), { line: c.line, width: c.line === 'thick' ? 3.2 : 2.1 });
      addInk(c.pts);
      for (const j of c.jumps || []) {
        const k = c.pts.findIndex((q) => q.y == null && q.x === j);
        const value = Expr.withFreshStepBudget(() => c.call(Math.round(j * 1e6) / 1e6));
        for (const q of [c.pts[k - 1], c.pts[k + 1]]) if (q && q.y != null && inBox(X(q.x), Y(q.y), 0)) marker(plotG, value != null && Math.abs(q.y - value) < 1e-6 * (1 + Math.abs(value)) ? 'solid' : 'open', X(q.x), Y(q.y), curveColor.get(c.index), 3.4, p);
      }
    }

    // --- key points
    const pointG = el('g', {}, svg);
    for (const q of model.points) {
      const px = X(q.x);
      const py = Y(q.y);
      if (!inBox(px, py, 1)) continue;
      const color = q.tone != null ? tint(q.tone, p, p.foreground) : q.curve != null ? curveColor.get(q.curve) || p.foreground : p.foreground;
      if (q.guides) {
        const ax = cross ? X(0) : m.l;
        const ay = cross ? Y(0) : m.t + h;
        el('path', { d: 'M' + ax + ',' + py + 'H' + px + 'V' + ay, fill: 'none', stroke: color, 'stroke-width': 1, 'stroke-dasharray': '3 3', 'stroke-opacity': 0.8 }, pointG);
      }
      if (q.marker !== 'none') marker(pointG, q.marker, px, py, color, 4, p);
      busy.push({ x: px - 5, y: py - 5, w: 10, h: 10 });
      const value = '(' + Viz.plotFormat(q.x, model.x.format) + ', ' + Viz.plotFormat(q.y, model.y.format) + ')';
      const tagMap = { max: '极大', min: '极小', root: '零', inflection: '拐', intersection: '交', intercept: '截' };
      const autoTag = q.auto ? [q.auto].concat(q.autoExtra || []).map((k) => tagMap[k]).filter(Boolean).join('/') : '';
      const text = [q.label || autoTag, q.showValue ? value : ''].filter(Boolean).join(' ');
      if (text) labelJobs.push({ text, color, at: around(px, py, fs), rank: q.auto ? 4 : 0, optional: Boolean(q.auto) });
    }

    // --- names on the curves
    const legendMode = Viz.pick(props.legend, ['auto', 'inline', 'below', 'none'], { false: 'none', bottom: 'below', true: 'auto' }, 'auto');
    const named = model.curves.filter((c) => c.label);
    const inline = legendMode === 'inline' || (legendMode === 'auto' && named.length <= 4);
    if (inline) for (const c of named) {
      const at = [];
      const vis = c.pts.filter((q) => q.y != null && inBox(X(q.x), Y(q.y), -fs));
      for (let k = 0; k < vis.length; k += Math.max(1, Math.floor(vis.length / 36))) {
        const q = vis[vis.length - 1 - k];
        for (const dy of [-fs * 1.15, fs * 1.2]) at.push([X(q.x), Y(q.y) + dy, 'middle'], [X(q.x) + 8, Y(q.y) + dy * 0.65, 'start'], [X(q.x) - 8, Y(q.y) + dy * 0.65, 'end']);
      }
      labelJobs.push({ text: c.label, color: curveColor.get(c.index), at, rank: 1.5, size: fs + 1.5, weight: 600, curve: c });
    }

    // Greedy placement: the first candidate with the least overlap wins; automatic labels drop cleanly rather than colliding.
    const labelG = el('g', { class: 'rk-viz-labels' }, svg);
    labelJobs.sort((a, b) => a.rank - b.rank);
    const dropped = [];
    for (const job of labelJobs) {
      const size = job.size || fs;
      const tw = mathWidth(job.text, size, job.weight || 600);
      let best = null;
      job.at.forEach(([ax, ay, anchor], k) => {
        let x0 = anchor === 'middle' ? ax - tw / 2 : anchor === 'end' ? ax - tw : ax;
        x0 = Math.max(1, Math.min(W - tw - 1, x0));
        const y0 = Math.max(0, Math.min(H - size * 1.3, ay - size * 0.65));
        const r = { x: x0 - 2, y: y0 - 1, w: tw + 4, h: size * 1.3 + 2 };
        let cost = k * 0.05;
        let hitLabel = false;
        for (const o of busy) {
          const ox = Math.min(r.x + r.w, o.x + o.w) - Math.max(r.x, o.x);
          const oy = Math.min(r.y + r.h, o.y + o.h) - Math.max(r.y, o.y);
          if (ox > 0 && oy > 0) {
            cost += (o.isLabel ? 36 : 8) + (ox * oy) / 14;
            if (o.isLabel) hitLabel = true;
          }
        }
        const inkW = job.inside ? 0.6 : job.curve ? 2.4 : 1.5;
        for (const [ix, iy] of ink) if (ix > r.x - 1 && ix < r.x + r.w + 1 && iy > r.y && iy < r.y + r.h) cost += inkW;
        if (r.y < m.t - 12 || r.y + r.h > m.t + h + 4) cost += 6;
        if (!best || cost < best.cost) best = { cost, r, size, hitLabel };
      });
      if (!best || (job.optional && (best.hitLabel || best.cost > 14))) {
        if (job.curve) dropped.push(job.curve);
        continue;
      }
      busy.push(Object.assign({ isLabel: true }, best.r));
      mathText(labelG, job.text, {
        x: best.r.x + 2, y: best.r.y + 1 + size * 0.98, 'font-size': size, 'font-weight': job.weight || 600, fill: mix(job.color, p.foreground, 0.12),
        stroke: p.surface, 'stroke-width': 3.6, 'stroke-linejoin': 'round', 'paint-order': 'stroke',
      });
    }

    // --- probe
    const interactive = props.interactive !== false && (model.curves.some((c) => c.kind === 'fn') || model.series.length > 0);
    const probeG = el('g', { class: 'rk-viz-probe', 'pointer-events': 'none' }, svg);
    const readout = kit.h('div', 'rk-viz-readout');
    const legendItems = legendMode === 'none' ? [] : model.series.filter((s) => s.label || s.fitted).map((s) => ({ s, color: s.paint, name: s.label, extra: s.fitted ? s.fitted.eq + '，R² = ' + s.fitted.r2.toFixed(4).replace(/^1\.0000$/, '1') : '' }))
      .concat(inline ? dropped.map((c) => ({ c, color: curveColor.get(c.index), name: c.label })) : named.map((c) => ({ c, color: curveColor.get(c.index), name: c.label })));
    if (legendItems.length) {
      const legend = kit.h('div', 'rk-viz-legend');
      for (const it of legendItems) {
        const chip = kit.h('span', 'rk-viz-chip');
        const swatch = el('svg', { width: 16, height: 10, viewBox: '0 0 16 10', 'aria-hidden': 'true' });
        if (it.s && (it.s.mode === 'points' || it.s.mode === 'bars')) marker(swatch, it.s.mode === 'bars' ? 'square' : it.s.marker, 8, 5, it.color, 3.4, p);
        else el('line', { x1: 0, y1: 5, x2: 16, y2: 5, stroke: it.color, 'stroke-width': 2.4, 'stroke-dasharray': dash((it.c || it.s).line) }, swatch);
        chip.appendChild(swatch);
        chip.appendChild(mathHtml([it.name, it.extra].filter(Boolean).join('：')));
        legend.appendChild(chip);
      }
      box.appendChild(legend);
    }
    if (interactive) box.appendChild(readout);

    const drawProbe = (value) => {
      probeG.replaceChildren();
      readout.replaceChildren();
      if (value == null) {
        readout.textContent = '在图上点按或拖动可读数';
        readout.classList.add('idle');
        return;
      }
      readout.classList.remove('idle');
      const v = Math.max(model.sx.lo, Math.min(model.sx.hi, value));
      el('line', { x1: X(v), y1: m.t, x2: X(v), y2: m.t + h, stroke: p.foreground, 'stroke-opacity': 0.45, 'stroke-dasharray': '3 3' }, probeG);
      const head = kit.h('span', 'rk-viz-read');
      const xName = model.x.label && model.x.label.length <= 8 ? model.x.label : 'x';
      const unit = (a) => (a.unit ? ' ' + a.unit : '');
      head.appendChild(mathHtml(xName + ' = ' + Viz.plotFormat(v, model.x.format) + unit(model.x)));
      readout.appendChild(head);
      for (const r of Viz.plotProbe(model, v)) {
        const color = r.curve ? curveColor.get(r.curve.index) : r.series.paint;
        if (r.y != null && inBox(X(r.x), Y(r.y), 1)) marker(probeG, 'open', X(r.x), Y(r.y), color, 4.4, p);
        const item = kit.h('span', 'rk-viz-read');
        item.style.color = color;
        const name = (r.curve ? r.curve.label : r.series.label) || 'y';
        let text = name + (r.series ? '：' : ' = ') + (r.series && r.x !== v ? '(' + Viz.plotFormat(r.x, model.x.format) + ', ' + Viz.plotFormat(r.y, model.y.format) + ')' : r.y == null ? '无定义' : Viz.plotFormat(r.y, model.y.format)) + unit(model.y);
        if (props.tangent === true && r.curve && r.y != null && !model.sx.log && !model.sy.log) {
          const k = Viz.plotSlope(r.curve, model, v);
          if (k != null) {
            const f = (q) => r.y + k * (q - v);
            const [a, b] = [model.sx.lo, model.sx.hi];
            const line = el('line', { x1: X(a), y1: m.t + (1 - (f(a) - model.sy.lo) / (model.sy.hi - model.sy.lo)) * h, x2: X(b), y2: m.t + (1 - (f(b) - model.sy.lo) / (model.sy.hi - model.sy.lo)) * h, stroke: color, 'stroke-width': 1.4, 'stroke-dasharray': '7 4' });
            const holder = el('g', { 'clip-path': 'url(#' + st.id + 'c)' }, probeG);
            holder.appendChild(line);
            text += '，切线斜率 ' + Viz.plotFormat(k, 'auto');
          }
        }
        item.appendChild(mathHtml(text));
        readout.appendChild(item);
      }
    };
    const bound = typeof props.x === 'number' && Number.isFinite(props.x) ? props.x : null;
    const fitFn = Expr.isPureArrow(props.fit) ? props.fit : null;
    const fitProbeX = (rawX) => {
      const clamped = Math.max(model.sx.lo, Math.min(model.sx.hi, rawX));
      if (!fitFn || !NS.NumberRange || !NS.NumberRange.evalNumericFit) return clamped;
      const onWarn = (msg) => { if (ctx.surface && ctx.surface.warnRuntime) ctx.surface.warnRuntime(msg); };
      const r0 = NS.NumberRange.evalNumericFit(fitFn, clamped, onWarn);
      if (r0.errored) return clamped;
      if (r0.ok) return Math.max(model.sx.lo, Math.min(model.sx.hi, r0.value));
      const f0 = model.sx.frac(clamped);
      for (let k = 1; k <= 64; k++) {
        for (const dir of [-1, 1]) {
          const fk = Math.max(0, Math.min(1, f0 + dir * k / 128));
          const vk = model.sx.value(fk);
          const rk = NS.NumberRange.evalNumericFit(fitFn, vk, onWarn);
          if (rk.errored) return clamped;
          if (rk.ok) return Math.max(model.sx.lo, Math.min(model.sx.hi, rk.value));
        }
      }
      return st.probe != null ? st.probe : clamped;
    };
    if (interactive) {
      drawProbe(bound != null ? bound : st.probe);
      const hit = el('rect', { x: m.l, y: m.t, width: w, height: h, fill: 'transparent', style: 'cursor:crosshair;touch-action:pan-y' }, svg);
      const start = bound != null ? bound : st.probe != null ? st.probe : model.sx.value(0.5);
      hit.setAttribute('role', 'slider');
      hit.setAttribute('tabindex', '0');
      hit.setAttribute('aria-label', '读数位置');
      hit.setAttribute('aria-valuemin', String(model.sx.lo));
      hit.setAttribute('aria-valuemax', String(model.sx.hi));
      hit.setAttribute('aria-valuenow', String(start));
      hit.setAttribute('data-rk-focus', ctx.path + ':probe');
      const commit = (value) => {
        const next = fitProbeX(value);
        st.probe = next;
        kit.emit(node, ctx, 'x', next);
      };
      // Listeners live on window because a bound probe re-renders and replaces this SVG mid-drag.
      hit.addEventListener('pointerdown', (ev) => {
        const rect = svg.getBoundingClientRect();
        const k = rect.width / W;
        const value = (e) => fitProbeX(model.sx.value(Math.max(0, Math.min(1, ((e.clientX - rect.left) / k - m.l) / w))));
        const live = (e) => {
          st.probe = value(e);
          if (bound != null) commit(st.probe);
          else drawProbe(st.probe);
        };
        const stop = () => {
          root.removeEventListener('pointermove', live);
          root.removeEventListener('pointerup', stop);
          root.removeEventListener('pointercancel', stop);
          commit(st.probe);
        };
        live(ev);
        root.addEventListener('pointermove', live);
        root.addEventListener('pointerup', stop);
        root.addEventListener('pointercancel', stop);
      });
      hit.addEventListener('keydown', (ev) => {
        const step = ev.key === 'ArrowRight' || ev.key === 'ArrowUp' ? 1 : ev.key === 'ArrowLeft' || ev.key === 'ArrowDown' ? -1 : 0;
        if (!step) return;
        ev.preventDefault();
        commit(model.sx.value(Math.max(0, Math.min(1, model.sx.frac(start) + step * (ev.shiftKey ? 0.1 : 0.01)))));
      });
    }
    return box;
  }

  function around(x, y, fs) {
    const d = fs * 1.15;
    return [[x, y - d, 'middle'], [x + 8, y - d * 0.7, 'start'], [x - 8, y - d * 0.7, 'end'], [x, y + d * 1.05, 'middle'], [x + 8, y + d * 0.75, 'start'], [x - 8, y + d * 0.75, 'end'],
      [x + 10, y, 'start'], [x - 10, y, 'end'], [x, y - d * 2, 'middle'], [x, y + d * 2.1, 'middle']];
  }
  function marker(parent, kind, x, y, color, r, palette) {
    const hollow = kind === 'open';
    if (kind === 'cross') el('path', { d: 'M' + (x - r) + ',' + (y - r) + 'l' + 2 * r + ',' + 2 * r + 'm0,' + -2 * r + 'l' + -2 * r + ',' + 2 * r, stroke: color, 'stroke-width': 2, 'stroke-linecap': 'round' }, parent);
    else if (kind === 'diamond') el('path', { d: 'M' + x + ',' + (y - r - 1) + 'L' + (x + r + 1) + ',' + y + 'L' + x + ',' + (y + r + 1) + 'L' + (x - r - 1) + ',' + y + 'Z', fill: color, stroke: palette.surface, 'stroke-width': 1.2 }, parent);
    else if (kind === 'square') el('rect', { x: x - r, y: y - r, width: 2 * r, height: 2 * r, rx: 1, fill: color, stroke: palette.surface, 'stroke-width': 1 }, parent);
    else el('circle', { cx: x, cy: y, r, fill: hollow ? palette.surface : color, stroke: hollow ? color : palette.surface, 'stroke-width': hollow ? 1.9 : 1.2 }, parent);
  }
  function mathHtml(raw) {
    const span = kit.h('span');
    for (const r of mathRuns(raw)) {
      const part = document.createElement(r.k === 1 ? 'sup' : r.k === -1 ? 'sub' : 'span');
      part.textContent = r.t;
      span.appendChild(part);
    }
    return span;
  }

  Viz.install = (shared) => { kit = shared; };
  Object.assign(Viz, { renderFlow, renderSequence, renderPlot, mathRuns });
})(typeof globalThis !== 'undefined' ? globalThis : this);
