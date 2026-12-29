/* RikkaUI tree layout: tidy (down/up/right/left), tidy with stacked leaves, and an indented outline.
 * Pure geometry; the best candidate for the available width is chosen by the shared score.
 */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const Viz = NS.Viz;

  /** Spanning forest in input order. `isForest` is false when some node has two parents or a cycle exists. */
  function buildForest(model) {
    const byId = new Map(model.nodes.map((n) => [n.id, n]));
    const parentEdge = new Map();
    const kids = new Map(model.nodes.map((n) => [n.id, []]));
    let isForest = true;
    const rootOf = (id) => {
      let cur = id;
      for (let i = 0; i < 80 && parentEdge.has(cur); i++) cur = parentEdge.get(cur).from;
      return cur;
    };
    for (const e of model.edges) {
      if (parentEdge.has(e.to) || rootOf(e.from) === e.to) {
        isForest = false;
        continue;
      }
      parentEdge.set(e.to, e);
      kids.get(e.from).push(e.to);
    }
    return { byId, parentEdge, kids, isForest, roots: model.nodes.filter((n) => !parentEdge.has(n.id)).map((n) => n.id) };
  }

  function layoutTidy(model, forest, folded, opt) {
    const { direction, stacked, wrap, fontScale: s, compact } = opt;
    const horizontal = direction === 'right' || direction === 'left';
    const reversed = direction === 'up' || direction === 'left';
    const size = new Map(model.nodes.map((n) => [n.id, Viz.sizeNode(n, wrap, s)]));
    const cs = (id) => (horizontal ? size.get(id).h : size.get(id).w);
    const ms = (id) => (horizontal ? size.get(id).w : size.get(id).h);
    const labels = new Map();
    for (const [id, e] of forest.parentEdge) {
      if (e.label) labels.set(id, Viz.wrapText(e.label, (horizontal ? 88 : Math.min(84, wrap)) * s, Viz.FONT_EDGE * s, 500, 2));
    }
    const kidsOf = (id) => (folded.has(id) ? [] : forest.kids.get(id));
    const levelMs = [];
    const levelLabel = [];
    const walk = (id, d) => {
      levelMs[d] = Math.max(levelMs[d] || 0, ms(id));
      const lab = labels.get(id);
      if (lab) levelLabel[d] = Math.max(levelLabel[d] || 0, (horizontal ? lab.w + 14 : lab.h + 6));
      for (const k of kidsOf(id)) walk(k, d + 1);
    };
    for (const r of forest.roots) walk(r, 0);
    const levelY = [];
    levelMs.forEach((v, d) => {
      const gap = (compact ? 26 : 34) + (levelLabel[d] || 0);
      levelY[d] = d === 0 ? 0 : levelY[d - 1] + levelMs[d - 1] + gap;
    });
    const gapSib = horizontal ? (compact ? 7 : 10) : (compact ? 9 : 14);
    const pos = new Map();
    const stackedKids = new Set();

    // Each subtree is a list of boxes relative to its root's cross centre.
    const place = (id, d) => {
      const own = Math.max(cs(id), labels.has(id) && !horizontal ? labels.get(id).w + 6 : 0);
      const boxes = [{ id, c: 0, half: own / 2, y0: levelY[d], y1: levelY[d] + ms(id) }];
      const kids = kidsOf(id);
      if (!kids.length) return boxes;
      if (stacked && !horizontal && kids.length >= 2 && kids.every((k) => !kidsOf(k).length)) {
        let y = levelY[d] + ms(id) + 12;
        for (const k of kids) {
          stackedKids.add(k);
          const lab = labels.get(k);
          if (lab) y += lab.h + 4;
          boxes.push({ id: k, c: -cs(id) / 2 + 20 + cs(k) / 2, half: Math.max(cs(k) / 2, 0), y0: y, y1: y + ms(k) });
          y += ms(k) + 8;
        }
        return boxes;
      }
      const subs = kids.map((k) => place(k, d + 1));
      const at = [0];
      for (let i = 1; i < subs.length; i++) {
        let need = -Infinity;
        for (let j = 0; j < i; j++) for (const a of subs[j]) for (const b of subs[i]) {
          if (a.y0 < b.y1 + 6 && b.y0 < a.y1 + 6) {
            need = Math.max(need, at[j] + a.c + a.half + gapSib - (b.c - b.half));
          }
        }
        at[i] = need;
      }
      const mid = (at[0] + at[at.length - 1]) / 2;
      subs.forEach((sub, i) => { for (const b of sub) boxes.push(Object.assign(b, { c: b.c + at[i] - mid })); });
      return boxes;
    };
    const placed = [];
    let cursor = [];
    const groupPad = model.groups.length ? (horizontal ? Math.ceil(22 * s + 28) : 28) : 0;
    for (const r of forest.roots) {
      const boxes = place(r, 0);
      let shift = 0;
      const rg = forest.byId.get(r).group;
      for (const a of cursor) {
        const ag = forest.byId.get(a.id).group;
        const extra = ag !== rg ? groupPad : 0;
        for (const b of boxes) if (a.y0 < b.y1 + 6 && b.y0 < a.y1 + 6) shift = Math.max(shift, a.c + a.half + gapSib * 2 + extra - (b.c - b.half));
      }
      for (const b of boxes) b.c += shift;
      cursor = cursor.concat(boxes);
      placed.push(...boxes);
    }
    const total = Math.max(...placed.map((b) => b.y1));
    const map = (c, m) => (horizontal ? { x: reversed ? total - m : m, y: c } : { x: c, y: reversed ? total - m : m });
    for (const b of placed) pos.set(b.id, { c: b.c, m0: b.y0, m1: b.y1 });
    const nodes = placed.map((b) => Object.assign({}, size.get(b.id), map(b.c, (b.y0 + b.y1) / 2)));
    const edges = [];
    const sideStart = horizontal ? (reversed ? 'right' : 'left') : (reversed ? 'bottom' : 'top');
    const sideEnd = horizontal ? (reversed ? 'left' : 'right') : (reversed ? 'top' : 'bottom');
    for (const b of placed) {
      const e = forest.parentEdge.get(b.id);
      if (!e) continue;
      const p = pos.get(e.from);
      const pn = size.get(e.from);
      const cn = size.get(b.id);
      const lab = labels.get(b.id);
      let pts;
      let label = null;
      if (stackedKids.has(b.id)) {
        const rail = p.c - cs(e.from) / 2 + 9;
        const my = (b.y0 + b.y1) / 2;
        const start = (p.m0 + p.m1) / 2 + Viz.outline(pn, sideEnd, rail - p.c);
        pts = [[rail, start], [rail, my], [b.c - cs(b.id) / 2, my]];
        if (lab) label = Object.assign(map(rail + 12 + lab.w / 2, b.y0 - lab.h / 2 - 3), { text: lab });
      } else {
        const m0 = (p.m0 + p.m1) / 2 + Viz.outline(pn, sideEnd, 0);
        const m1 = (b.y0 + b.y1) / 2 - Viz.outline(cn, sideStart, 0);
        const d = levelY.findIndex((v) => Math.abs(v - b.y0) < 0.5);
        const bend = levelY[d] - (levelLabel[d] || 0) - (compact ? 13 : 17);
        pts = [[p.c, m0], [p.c, bend], [b.c, bend], [b.c, m1]];
        if (lab) label = Object.assign(map(b.c, (bend + b.y0) / 2), { text: lab });
      }
      edges.push({ i: e.i, points: Viz.dedupe(pts.map((q) => map(q[0], q[1]))), label });
    }
    const groups = buildTreeGroups(model, nodes, edges, s);
    const out = Viz.normalizeOrigin({ nodes, edges, groups, crossings: 0, direction, mode: stacked ? 'stacked' : 'tidy' });
    // Keep room for fold badges drawn on node rims.
    for (const n of out.nodes) {
      if (!forest.kids.get(n.id).length) continue;
      if (direction === 'right') out.w = Math.max(out.w, n.x + n.w / 2 + 12);
      else if (direction === 'down') out.h = Math.max(out.h, n.y + n.h / 2 + 12);
    }
    return out;
  }

  function buildTreeGroups(model, nodes, edges, s) {
    if (!model.groups || !model.groups.length) return [];
    const out = [];
    const header = 22 * s;
    for (const g of model.groups) {
      const mem = nodes.filter((n) => n.group === g.id);
      if (!mem.length) continue;
      let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity;
      for (const n of mem) {
        x0 = Math.min(x0, n.x - n.w / 2);
        y0 = Math.min(y0, n.y - n.h / 2);
        x1 = Math.max(x1, n.x + n.w / 2);
        y1 = Math.max(y1, n.y + n.h / 2);
      }
      const tw = Viz.measureWidth(g.label, 11 * s, 600) + 22;
      let gx0 = x0 - 10;
      let gy0 = y0 - header - 4;
      let gx1 = Math.max(x1 + 10, gx0 + tw);
      let gy1 = y1 + 10;
      // Only emit the group box when no non-member node falls inside it.
      const clean = nodes.every((n) => n.group === g.id || n.x + n.w / 2 <= gx0 + 2 || n.x - n.w / 2 >= gx1 - 2 || n.y + n.h / 2 <= gy0 + 2 || n.y - n.h / 2 >= gy1 - 2);
      if (clean) out.push({ id: g.id, x: gx0, y: gy0, w: gx1 - gx0, h: gy1 - gy0 });
    }
    return out;
  }

  function layoutOutline(model, forest, folded, opt) {
    const s = opt.fontScale;
    const nodes = [];
    const edges = [];
    const at = new Map();
    let y = 0;
    const walk = (id, d) => {
      const indent = Math.min(d, 8) * 20;
      const hasKids = forest.kids.get(id).length > 0;
      const foldPad = hasKids ? 28 : 0;
      const n = Viz.sizeNode(Object.assign({}, forest.byId.get(id), { shape: 'round' }), Math.max(80, opt.availW - indent - 42 - foldPad), s);
      n.h = Math.max(32, n.h - 4);
      const e = forest.parentEdge.get(id);
      const lab = e && e.label ? Viz.wrapText(e.label, 160 * s, Viz.FONT_EDGE * s, 500, 1) : null;
      if (lab) y += lab.h + 3;
      n.x = indent + n.w / 2;
      n.y = y + n.h / 2;
      y += n.h + 7;
      at.set(id, n);
      nodes.push(n);
      if (e) {
        const p = at.get(e.from);
        const rail = p.x - p.w / 2 + 10;
        edges.push({
          i: e.i,
          points: [{ x: rail, y: p.y + p.h / 2 }, { x: rail, y: n.y }, { x: n.x - n.w / 2, y: n.y }],
          label: lab ? { x: rail + 10 + lab.w / 2, y: n.y - n.h / 2 - lab.h / 2 - 2, text: lab } : null,
        });
      }
      if (!folded.has(id)) for (const k of forest.kids.get(id)) walk(k, d + 1);
    };
    for (const r of forest.roots) walk(r, 0);
    const groups = buildTreeGroups(model, nodes, edges, s);
    const out = Viz.normalizeOrigin({ nodes, edges, groups, crossings: 0, direction: 'right', mode: 'outline' });
    for (const n of out.nodes) {
      if (forest.kids.get(n.id).length) out.w = Math.max(out.w, n.x + n.w / 2 + 28);
    }
    return out;
  }

  function layoutTree(model, folded, mode, availW, fontScale) {
    const forest = buildForest(model);
    if (!forest.isForest) return Object.assign(Viz.layoutFlow(model, availW, fontScale), { mode: 'graph', forest });
    let best = null;
    const tried = [];
    const consider = (res, extra, name) => {
      const { cost, scale } = Viz.scoreLayout(res, availW, extra);
      tried.push({ mode: name, cost: Math.round(cost), scale: Math.round(scale * 100) / 100 });
      if (!best || cost < best.cost - 0.01) best = { res, cost, scale };
      return scale;
    };
    const wraps = [[130, false, 0], [96, false, 4], [80, true, 12], [58, true, 30]];
    if (mode !== 'outline') {
      const dirs = model.direction === 'auto' ? ['down', 'right'] : [model.direction];
      for (const direction of dirs) for (const stacked of direction === 'down' ? [false, true] : [false]) {
        for (const [wrap, compact, extra] of wraps) {
          const res = layoutTidy(model, forest, folded, { direction, stacked, wrap: wrap * fontScale, fontScale, compact });
          const bias = stacked ? 12 : direction === 'right' ? 10 : 0;
          if (consider(res, extra + bias, direction + (stacked ? '+stack' : '')) >= 1 && !compact) break;
        }
      }
    }
    if (mode === 'outline' || (mode === 'auto' && model.direction === 'auto')) {
      consider(layoutOutline(model, forest, folded, { availW, fontScale }), 130, 'outline');
    }
    return Object.assign(best.res, { scale: best.scale, forest, tried });
  }

  Object.assign(Viz, { layoutTree, buildForest });
})(typeof globalThis !== 'undefined' ? globalThis : this);
