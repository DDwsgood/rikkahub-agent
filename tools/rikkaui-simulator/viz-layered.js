/* RikkaUI layered graph layout (Sugiyama style), pure geometry.
 *
 * Works in an abstract frame: "cross" runs along a layer, "main" runs from layer to layer.
 * down/up map cross->x, main->y; right/left map cross->y, main->x.
 * Pipeline: break cycles -> assign layers -> order layers -> solve cross coordinates -> route.
 */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const Viz = NS.Viz;

  // ===================== Cycles and layers =====================

  function findBackEdges(n, edges) {
    const out = Array.from({ length: n }, () => []);
    for (const e of edges) out[e.u].push(e);
    const state = new Array(n).fill(0);
    const back = new Set();
    const visit = (start) => {
      const stack = [[start, 0]];
      state[start] = 1;
      while (stack.length) {
        const top = stack[stack.length - 1];
        const e = out[top[0]][top[1]++];
        if (!e) {
          state[top[0]] = 2;
          stack.pop();
        } else if (state[e.v] === 1) back.add(e);
        else if (state[e.v] === 0) {
          state[e.v] = 1;
          stack.push([e.v, 0]);
        }
      }
    };
    // Authors list steps in reading order, so input order is the best hint for where a loop starts.
    for (let i = 0; i < n; i++) if (state[i] === 0) visit(i);
    return back;
  }

  function reachable(n, arcs) {
    const out = Array.from({ length: n }, () => []);
    for (const a of arcs) out[a.u].push(a.v);
    return Array.from({ length: n }, (_, s) => {
      const seen = new Set();
      const stack = [s];
      while (stack.length) for (const v of out[stack.pop()]) if (!seen.has(v)) {
        seen.add(v);
        stack.push(v);
      }
      return seen;
    });
  }

  function assignRanks(nodes, arcs) {
    const n = nodes.length;
    const ins = Array.from({ length: n }, () => []);
    const outs = Array.from({ length: n }, () => []);
    for (const a of arcs) {
      ins[a.v].push(a);
      outs[a.u].push(a);
    }
    const rank = new Array(n).fill(0);
    const indeg = ins.map((l) => l.length);
    const queue = [];
    for (let i = 0; i < n; i++) if (indeg[i] === 0) queue.push(i);
    for (let q = 0; q < queue.length; q++) for (const a of outs[queue[q]]) {
      rank[a.v] = Math.max(rank[a.v], rank[a.u] + 1);
      if (--indeg[a.v] === 0) queue.push(a.v);
    }
    // Slide nodes inside their slack toward the side with more edge weight.
    for (let pass = 0; pass < 40; pass++) {
      let moved = false;
      for (const v of queue) {
        const wIn = ins[v].reduce((s, a) => s + a.w, 0);
        const wOut = outs[v].reduce((s, a) => s + a.w, 0);
        const lo = ins[v].reduce((m, a) => Math.max(m, rank[a.u] + 1), 0);
        const hi = outs[v].reduce((m, a) => Math.min(m, rank[a.v] - 1), Infinity);
        const target = wIn > wOut ? lo : wIn < wOut && Number.isFinite(hi) ? hi : rank[v];
        if (target !== rank[v]) {
          rank[v] = target;
          moved = true;
        }
      }
      if (!moved) break;
    }
    const used = Array.from(new Set(rank)).sort((a, b) => a - b);
    const index = new Map(used.map((r, i) => [r, i]));
    return rank.map((r) => index.get(r));
  }

  // ===================== Ordering =====================

  function crossings(layers, segs) {
    let total = 0;
    for (const l of layers) l.forEach((it, i) => { it.pos = i; });
    for (const gap of segs) {
      for (let i = 0; i < gap.length; i++) for (let j = i + 1; j < gap.length; j++) {
        if ((gap[i].a.pos - gap[j].a.pos) * (gap[i].b.pos - gap[j].b.pos) < 0) total++;
      }
    }
    return total;
  }

  function orderLayers(layers, segs, groupCount) {
    const up = new Map();
    const down = new Map();
    for (const l of layers) for (const it of l) {
      up.set(it, []);
      down.set(it, []);
    }
    for (const gap of segs) for (const s of gap) {
      down.get(s.a).push(s.b);
      up.get(s.b).push(s.a);
    }
    const setPos = (l) => l.forEach((it, i) => { it.pos = i; });
    const groupOrder = () => {
      const sum = new Array(groupCount).fill(0);
      const cnt = new Array(groupCount).fill(0);
      for (const l of layers) for (const it of l) if (it.g >= 0) {
        sum[it.g] += (it.pos + 0.5) / l.length;
        cnt[it.g]++;
      }
      return sum.map((s, g) => (cnt[g] ? s / cnt[g] : 0));
    };
    // Members of one group stay contiguous, and groups keep the same left-to-right order in every layer.
    const arrange = (l, key, gPos) => {
      const units = [];
      const byGroup = new Map();
      for (const it of l) {
        if (it.g < 0) units.push({ items: [it], g: -1 });
        else if (byGroup.has(it.g)) byGroup.get(it.g).items.push(it);
        else {
          const u = { items: [it], g: it.g };
          byGroup.set(it.g, u);
          units.push(u);
        }
      }
      for (const u of units) {
        u.items.sort((a, b) => key(a) - key(b) || a.pos - b.pos);
        u.key = u.items.reduce((s, it) => s + key(it), 0) / u.items.length;
        u.pos = Math.min(...u.items.map((it) => it.pos));
      }
      units.sort((a, b) => a.key - b.key || a.pos - b.pos);
      const slots = units.map((u, i) => (u.g >= 0 ? i : -1)).filter((i) => i >= 0);
      const groups = slots.map((i) => units[i]).sort((a, b) => gPos[a.g] - gPos[b.g]);
      slots.forEach((slot, i) => { units[slot] = groups[i]; });
      const next = [].concat(...units.map((u) => u.items));
      l.splice(0, l.length, ...next);
      setPos(l);
    };
    layers.forEach(setPos);
    const settle = () => {
      const g = groupOrder();
      for (const l of layers) arrange(l, (it) => it.pos, g);
    };
    settle();
    let best = layers.map((l) => l.slice());
    let bestScore = crossings(layers, segs);
    const sweep = (downward) => {
      const idx = layers.map((_, i) => i);
      if (!downward) idx.reverse();
      for (const i of idx) {
        const adj = downward ? up : down;
        const g = groupOrder();
        const keys = new Map();
        for (const it of layers[i]) {
          const ns = adj.get(it).map((x) => x.pos).sort((a, b) => a - b);
          const other = downward ? layers[i - 1] : layers[i + 1];
          const scale = other ? layers[i].length / other.length : 1;
          keys.set(it, ns.length ? ((ns.reduce((s, p) => s + p, 0) / ns.length + 0.5) * scale - 0.5) : it.pos);
        }
        arrange(layers[i], (it) => keys.get(it), g);
      }
    };
    const localCross = (list, i) => {
      let c = 0;
      for (const adj of [up, down]) for (const p of adj.get(list[i])) for (const q of adj.get(list[i + 1])) c += Math.sign(p.pos - q.pos);
      return c;
    };
    const transpose = () => {
      for (let round = 0, changed = true; changed && round < 6; round++) {
        changed = false;
        for (const l of layers) for (let i = 0; i + 1 < l.length; i++) {
          if (l[i].g !== l[i + 1].g || localCross(l, i) <= 0) continue;
          [l[i], l[i + 1]] = [l[i + 1], l[i]];
          l[i].pos = i;
          l[i + 1].pos = i + 1;
          changed = true;
        }
      }
    };
    for (let it = 0; it < 16 && bestScore > 0; it++) {
      sweep(it % 2 === 0);
      transpose();
      settle();
      const score = crossings(layers, segs);
      if (score < bestScore) {
        bestScore = score;
        best = layers.map((l) => l.slice());
      }
    }
    best.forEach((l, i) => {
      layers[i].splice(0, layers[i].length, ...l);
      setPos(layers[i]);
    });
    return bestScore;
  }

  // ===================== Cross coordinates =====================

  /** min sum w(xi-xj)^2 subject to xb - xa >= gap. Dual projected Gauss-Seidel on a small dense system. */
  function solveSeparation(n, pulls, cons, init) {
    const Q = Array.from({ length: n }, () => new Float64Array(n));
    const b = new Float64Array(n);
    for (let i = 0; i < n; i++) {
      Q[i][i] += 0.02;
      b[i] += 0.02 * init[i];
    }
    for (const p of pulls) {
      if (p.a === p.b) continue;
      Q[p.a][p.a] += p.w;
      Q[p.b][p.b] += p.w;
      Q[p.a][p.b] -= p.w;
      Q[p.b][p.a] -= p.w;
    }
    const inv = Array.from({ length: n }, (_, i) => {
      const r = new Float64Array(n);
      r[i] = 1;
      return r;
    });
    for (let c = 0; c < n; c++) {
      const d = Q[c][c];
      for (let k = 0; k < n; k++) {
        Q[c][k] /= d;
        inv[c][k] /= d;
      }
      for (let r = 0; r < n; r++) {
        const m = Q[r][c];
        if (r === c || m === 0) continue;
        for (let k = 0; k < n; k++) {
          Q[r][k] -= m * Q[c][k];
          inv[r][k] -= m * inv[c][k];
        }
      }
    }
    const x = new Float64Array(n);
    for (let i = 0; i < n; i++) for (let k = 0; k < n; k++) x[i] += inv[i][k] * b[k];
    const lambda = new Float64Array(cons.length);
    const diag = cons.map((c) => inv[c.a][c.a] + inv[c.b][c.b] - 2 * inv[c.a][c.b]);
    for (let it = 0; it < 400; it++) {
      let worst = 0;
      for (let k = 0; k < cons.length; k++) {
        const c = cons[k];
        const next = Math.max(0, lambda[k] + (c.gap - (x[c.b] - x[c.a])) / diag[k]);
        const delta = next - lambda[k];
        if (delta === 0) continue;
        lambda[k] = next;
        worst = Math.max(worst, Math.abs(delta) * diag[k]);
        const ra = inv[c.a];
        const rb = inv[c.b];
        for (let i = 0; i < n; i++) x[i] += delta * (rb[i] - ra[i]);
      }
      if (worst < 0.05) break;
    }
    return x;
  }

  function assignCross(layers, items, segs, lanes, groups, meta, opt) {
    // Item-level constraint graph; group borders are shared by every layer the group spans.
    const total = items.length + groups.length * 2;
    items.forEach((it, i) => { it.k = i; });
    const L = (g) => items.length + g * 2;
    const R = (g) => L(g) + 1;
    const cons = [];
    const gapOf = (a, b) => (a.kind === 'n' && b.kind === 'n' ? opt.gapNode : opt.gapLane);
    for (const l of layers) {
      for (let i = 0; i < l.length; i++) {
        const a = l[i];
        const p = l[i - 1];
        const opens = a.g >= 0 && (!p || p.g !== a.g);
        const closes = p && p.g >= 0 && p.g !== a.g;
        if (p && !opens && !closes) cons.push({ a: p.k, b: a.k, gap: p.hi + a.lo + gapOf(p, a) });
        if (closes) cons.push({ a: p.k, b: R(p.g), gap: p.hi + opt.groupPad.crossEnd });
        const left = p ? (closes ? R(p.g) : p.k) : null;
        const leftSize = p ? (closes ? 0 : p.hi) : 0;
        if (opens) {
          if (left != null) cons.push({ a: left, b: L(a.g), gap: leftSize + 10 });
          cons.push({ a: L(a.g), b: a.k, gap: a.lo + opt.groupPad.crossStart });
        } else if (closes) cons.push({ a: left, b: a.k, gap: a.lo + 10 });
      }
      const last = l[l.length - 1];
      if (last && last.g >= 0) cons.push({ a: last.k, b: R(last.g), gap: last.hi + opt.groupPad.crossEnd });
    }
    groups.forEach((g, i) => cons.push({ a: L(i), b: R(i), gap: g.minCross }));

    // Contract aligned items into one variable whenever that keeps the constraints acyclic.
    const rep = Array.from({ length: total }, (_, i) => i);
    const find = (i) => {
      while (rep[i] !== i) i = rep[i] = rep[rep[i]];
      return i;
    };
    const next = Array.from({ length: total }, () => []);
    for (const c of cons) next[c.a].push(c.b);
    const reaches = (from, to) => {
      const seen = new Set([from]);
      const stack = [from];
      while (stack.length) for (const v of next[stack.pop()]) {
        const r = find(v);
        if (r === to) return true;
        if (!seen.has(r)) {
          seen.add(r);
          stack.push(r);
        }
      }
      return false;
    };
    const merge = (a, b) => {
      a = find(a);
      b = find(b);
      if (a === b) return true;
      if (reaches(a, b) || reaches(b, a)) return false;
      rep[b] = a;
      next[a].push(...next[b]);
      return true;
    };
    for (const lane of lanes) for (let i = 1; i < lane.items.length; i++) merge(lane.items[i - 1].k, lane.items[i].k);

    // Straighten the chain through each node: the middle child of an odd fork, the longer branch of a pair.
    const down = new Map();
    const up = new Map();
    for (const gap of segs) for (const s of gap) {
      down.set(s.a, (down.get(s.a) || []).concat(s.b));
      up.set(s.b, (up.get(s.b) || []).concat(s.a));
    }
    const through = (it) => (it.kind === 'n' ? meta.depth[it.v] + meta.height[it.v] : 0);
    const mainOf = (list) => {
      if (!list) return null;
      const near = list.filter((it) => it.kind === 'n');
      const c = (near.length ? near : list).slice().sort((a, b) => a.pos - b.pos);
      if (c.length % 2) return c[(c.length - 1) / 2];
      const scores = c.map(through);
      const top = Math.max(...scores);
      return scores.filter((s) => s === top).length === 1 ? c[scores.indexOf(top)] : null;
    };
    const wanted = [];
    for (const gap of segs) for (const s of gap) {
      if (s.a.kind === 'd' && s.b.kind === 'd') continue;
      if (mainOf(down.get(s.a)) === s.b && mainOf(up.get(s.b)) === s.a) wanted.push(s);
    }
    wanted.sort((a, b) => (through(b.a) + through(b.b)) - (through(a.a) + through(a.b)));
    for (const s of wanted) merge(s.a.k, s.b.k);

    const ids = new Map();
    for (let i = 0; i < total; i++) if (!ids.has(find(i))) ids.set(find(i), ids.size);
    const v = (i) => ids.get(find(i));
    const init = new Float64Array(ids.size);
    for (const l of layers) {
      let x = 0;
      const width = l.reduce((s, it) => s + it.lo + it.hi + opt.gapNode, 0);
      for (const it of l) {
        x += it.lo;
        init[v(it.k)] = x - width / 2;
        x += it.hi + opt.gapNode;
      }
    }
    const pulls = [];
    for (const gap of segs) for (const s of gap) {
      const both = s.a.kind === 'n' && s.b.kind === 'n';
      pulls.push({ a: v(s.a.k), b: v(s.b.k), w: both ? 1 : 0.4 });
    }
    for (const lane of lanes) if (lane.back) {
      pulls.push({ a: v(lane.items[0].k), b: v(lane.uItem.k), w: 0.15 });
      pulls.push({ a: v(lane.items[lane.items.length - 1].k), b: v(lane.vItem.k), w: 0.15 });
    }
    groups.forEach((g, i) => pulls.push({ a: v(L(i)), b: v(R(i)), w: 0.3 }));
    const merged = new Map();
    for (const c of cons) {
      const a = v(c.a);
      const b = v(c.b);
      const key = a * 4096 + b;
      if (!merged.has(key) || merged.get(key).gap < c.gap) merged.set(key, { a, b, gap: c.gap });
    }
    const list = Array.from(merged.values());
    const x = solveSeparation(ids.size, pulls, list, init);
    // Remove the residual solver error in topological order so nothing can overlap.
    const indeg = new Array(ids.size).fill(0);
    const outs = Array.from({ length: ids.size }, () => []);
    for (const c of list) {
      indeg[c.b]++;
      outs[c.a].push(c);
    }
    const queue = [];
    indeg.forEach((d, i) => { if (d === 0) queue.push(i); });
    for (let q = 0; q < queue.length; q++) for (const c of outs[queue[q]]) {
      x[c.b] = Math.max(x[c.b], x[c.a] + c.gap);
      if (--indeg[c.b] === 0) queue.push(c.b);
    }
    for (const it of items) it.x = Math.round(x[v(it.k)] * 2) / 2;
    groups.forEach((g, i) => {
      g.x0 = x[v(L(i))];
      g.x1 = x[v(R(i))];
    });
  }

  // ===================== Routing =====================

  function assignTracks(buses) {
    const cost = (a, b) => {
      let c = 0;
      for (const x of b.tops) {
        if (a.bottoms.some((y) => Math.abs(x - y) < 5)) c += 8;
        if (x > a.lo + 1 && x < a.hi - 1) c++;
      }
      for (const x of a.bottoms) if (x > b.lo + 1 && x < b.hi - 1) c++;
      return c;
    };
    const order = [];
    for (const b of buses.slice().sort((p, q) => p.lo - q.lo || p.hi - q.hi)) {
      let bestAt = order.length;
      let bestCost = Infinity;
      for (let at = order.length; at >= 0; at--) {
        let c = 0;
        order.forEach((o, i) => { c += i < at ? cost(o, b) : cost(b, o); });
        if (c < bestCost) {
          bestCost = c;
          bestAt = at;
        }
      }
      order.splice(bestAt, 0, b);
    }
    let tracks = 0;
    order.forEach((b, i) => {
      b.track = 0;
      for (let j = 0; j < i; j++) {
        const o = order[j];
        if (o.lo < b.hi + 8 && b.lo < o.hi + 8) b.track = Math.max(b.track, o.track + 1);
      }
      tracks = Math.max(tracks, b.track + 1);
    });
    return tracks;
  }

  /**
   * nodes: [{w,h,shape,g}] (g = group index or -1), edges: [{u,v,label:{w,h}|null,style}], groups: [{labelW,...}]
   * Returns positioned copies in screen coordinates: {nodes, edges:[{points,label}], groups, w, h, crossings}.
   */
  function layoutLayered(input, opt) {
    const horizontal = opt.direction === 'right' || opt.direction === 'left';
    const reversed = opt.direction === 'up' || opt.direction === 'left';
    const N = input.nodes.map((n, i) => Object.assign({}, n, {
      v: i,
      cs: horizontal ? n.h : n.w,
      ms: horizontal ? n.w : n.h,
    }));
    const crossSize = (l) => (horizontal ? l.h : l.w);
    const mainSize = (l) => (horizontal ? l.w : l.h);
    const sideOf = (which) => {
      const start = reversed ? !(which === 'start') : which === 'start';
      return horizontal ? (start ? 'left' : 'right') : (start ? 'top' : 'bottom');
    };
    // An outline is queried in screen space; `off` runs along the cross axis.
    const outlineMain = (n, which, off) => Viz.outline(n, sideOf(which), off);
    const outlineCross = (n, sign, off) => Viz.outline(n, horizontal ? (sign > 0 ? 'bottom' : 'top') : (sign > 0 ? 'right' : 'left'), reversed ? -off : off);

    const loops = input.edges.filter((e) => e.u === e.v);
    const plain = input.edges.filter((e) => e.u !== e.v);
    const back = findBackEdges(N.length, plain);
    const arcs = plain.map((e) => (back.has(e) ? { u: e.v, v: e.u, e, w: 1, back: true } : { u: e.u, v: e.v, e, w: 1, back: false }));
    const rankArcs = arcs.map((a) => ({ u: a.u, v: a.v, w: a.back ? 0.2 : 1 }));
    // Stack related groups instead of interleaving their layers.
    const groups = input.groups.map((g) => Object.assign({}, g, { minCross: horizontal ? 0 : g.labelW + 22 }));
    for (let a = 0; a < groups.length; a++) for (let b = 0; b < groups.length; b++) {
      if (a === b || !arcs.some((x) => N[x.u].g === a && N[x.v].g === b)) continue;
      const reach = reachable(N.length, rankArcs);
      const A = N.filter((n) => n.g === a);
      const B = N.filter((n) => n.g === b);
      if (B.some((q) => A.some((p) => reach[q.v].has(p.v)))) continue;
      for (const p of A) for (const q of B) rankArcs.push({ u: p.v, v: q.v, w: 0 });
    }
    const rank = assignRanks(N, rankArcs);
    const layerCount = Math.max(0, ...rank) + 1;
    const depth = new Array(N.length).fill(0);
    const height = new Array(N.length).fill(0);
    const byRank = N.map((n) => n.v).sort((a, b) => rank[a] - rank[b]);
    const forward = arcs.filter((a) => !a.back);
    for (const v of byRank) for (const a of forward) if (a.u === v) depth[a.v] = Math.max(depth[a.v], depth[v] + 1);
    for (const v of byRank.slice().reverse()) for (const a of forward) if (a.v === v) height[a.u] = Math.max(height[a.u], height[v] + 1);

    // Layer items: real nodes, one dummy per layer crossed by a long edge, and group placeholders.
    const layers = Array.from({ length: layerCount }, () => []);
    const segs = Array.from({ length: Math.max(0, layerCount - 1) }, () => []);
    const items = [];
    const nodeItem = [];
    const lanes = [];
    const add = (r, it) => {
      it.r = r;
      items.push(it);
      layers[r].push(it);
      return it;
    };
    const outArcs = Array.from({ length: N.length }, () => []);
    for (const a of forward) outArcs[a.u].push(a);
    const seen = new Array(N.length).fill(false);
    const place = (v) => {
      if (seen[v]) return;
      seen[v] = true;
      const n = N[v];
      nodeItem[v] = add(rank[v], { kind: 'n', v, g: n.g, lo: n.cs / 2, hi: n.cs / 2 });
      for (const a of outArcs[v]) {
        if (rank[a.v] - rank[v] > 1) {
          const lane = { arc: a, items: [], back: false };
          const g = n.g >= 0 && n.g === N[a.v].g ? n.g : -1;
          for (let r = rank[v] + 1; r < rank[a.v]; r++) lane.items.push(add(r, { kind: 'd', lane, g, lo: 3, hi: 3 }));
          lanes.push(lane);
          a.lane = lane;
        }
        place(a.v);
      }
    };
    for (const v of byRank) if (!forward.some((a) => a.v === v)) place(v);
    for (const v of byRank) place(v);
    for (const a of forward) {
      const chain = [nodeItem[a.u]].concat(a.lane ? a.lane.items : [], [nodeItem[a.v]]);
      a.chain = chain;
      for (let i = 1; i < chain.length; i++) segs[chain[i - 1].r].push({ a: chain[i - 1], b: chain[i], arc: a });
    }
    groups.forEach((g, gi) => {
      const ranks = N.filter((n) => n.g === gi).map((n) => rank[n.v]);
      g.r0 = Math.min(...ranks);
      g.r1 = Math.max(...ranks);
      for (let r = g.r0; r <= g.r1; r++) if (!layers[r].some((it) => it.g === gi)) add(r, { kind: 'p', g: gi, lo: 0, hi: 0 });
    });
    let crossCount = orderLayers(layers, segs, groups.length);
    if (opt.swap) {
      const l = layers[opt.swap[0]];
      const i = opt.swap[1];
      if (l[i].g === l[i + 1].g) [l[i], l[i + 1]] = [l[i + 1], l[i]];
      crossCount = crossings(layers, segs);
    }
    const layerSizes = layers.map((l) => l.length);

    // Labels claim cross space at the item they hang from.
    const widen = (it, half) => {
      it.lo = Math.max(it.lo, half);
      it.hi = Math.max(it.hi, half);
    };
    const labelled = (v) => segs[rank[v] - 1] ? segs[rank[v] - 1].filter((s) => s.b === nodeItem[v] && s.arc.chain[1] === s.b && s.arc.e.label) : [];
    for (const a of forward) {
      const lab = a.e.label;
      if (!lab) continue;
      const target = a.chain[1];
      const crowded = target.kind === 'n' && labelled(a.v).length > 1;
      a.labelAt = crowded ? (outArcs[a.u].length === 1 ? 'source' : 'own') : 'target';
      widen(a.labelAt === 'source' ? nodeItem[a.u] : target, crossSize(lab) / 2 + 3);
    }
    for (const e of loops) nodeItem[e.u].hi = Math.max(nodeItem[e.u].hi, N[e.u].cs / 2 + 20 + (e.label ? crossSize(e.label) + 4 : 0));

    // Back edges run in an outer lane beside everything they pass, on the less obstructed side.
    const backs = arcs.filter((a) => a.back).sort((a, b) => (rank[a.v] - rank[a.u]) - (rank[b.v] - rank[b.u]));
    const taken = new Map();
    for (const a of backs) {
      const gu = N[a.u].g;
      const g = gu >= 0 && gu === N[a.v].g ? gu : -1;
      const blockers = (v, sign) => {
        const it = nodeItem[v];
        return layers[it.r].filter((o) => o.kind === 'n' && (g < 0 || o.g === g) && (o.pos - it.pos) * sign > 0).length;
      };
      const right = blockers(a.u, 1) + blockers(a.v, 1);
      const left = blockers(a.u, -1) + blockers(a.v, -1);
      const sign = left < right ? -1 : 1;
      const lane = { arc: a, items: [], back: true, sign, uItem: nodeItem[a.u], vItem: nodeItem[a.v] };
      const labelRank = Math.floor((rank[a.u] + rank[a.v]) / 2);
      for (let r = rank[a.u]; r <= rank[a.v]; r++) {
        const it = { kind: 'd', lane, g, lo: 4, hi: 4, r };
        if (a.e.label && (r === labelRank || r === labelRank + 1)) widen(it, crossSize(a.e.label) / 2 + 3);
        items.push(it);
        const l = layers[r];
        const own = l.filter((o) => o.g === g);
        if (g < 0 || !own.length) l.splice(sign > 0 ? l.length : 0, 0, it);
        else l.splice(l.indexOf(sign > 0 ? own[own.length - 1] : own[0]) + (sign > 0 ? 1 : 0), 0, it);
        lane.items.push(it);
      }
      for (const l of layers) l.forEach((it, i) => { it.pos = i; });
      lane.labelRank = labelRank;
      lanes.push(lane);
      a.lane = lane;
    }
    assignCross(layers, items, segs, lanes, groups, { depth, height }, opt);

    // --- attachment decisions
    const sideUse = (v, sign, key) => {
      const k = v + ':' + sign;
      if (!taken.has(k)) taken.set(k, []);
      const l = taken.get(k);
      if (!l.includes(key)) l.push(key);
      return l;
    };
    const clearBetween = (it, x, sign) => layers[it.r].every((o) => o === it || o.kind !== 'n' ||
      (sign > 0 ? o.x < it.x || o.x - N[o.v].cs / 2 > x + 4 : o.x > it.x || o.x + N[o.v].cs / 2 < x - 4));
    for (const a of backs) {
      const x = a.lane.items[0].x;
      a.sideU = clearBetween(nodeItem[a.u], x, a.lane.sign);
      a.sideV = clearBetween(nodeItem[a.v], x, a.lane.sign);
      if (a.sideU) sideUse(a.u, a.lane.sign, 'in');
      if (a.sideV) sideUse(a.v, a.lane.sign, 'out');
      a.topX = x;
      a.bottomX = a.lane.items[a.lane.items.length - 1].x;
    }
    for (const a of forward) {
      const n = N[a.u];
      if (n.shape !== 'diamond' || outArcs[a.u].length < 2) continue;
      const x = a.chain[1].x;
      const it = nodeItem[a.u];
      const sign = Math.sign(x - it.x);
      if (Math.abs(x - it.x) < n.cs / 2 + 8 || taken.has(a.u + ':' + sign)) continue;
      const clear = layers[it.r].every((o) => o === it || (o.x - it.x) * sign < 0 ||
        (sign > 0 ? o.x - (o.kind === 'n' ? N[o.v].cs / 2 : 4) > x + 5 : o.x + (o.kind === 'n' ? N[o.v].cs / 2 : 4) < x - 5));
      if (!clear) continue;
      a.corner = sign;
      sideUse(a.u, sign, 'out');
    }

    // Ports on the main-axis sides. One style shares one port; a second style gets its own.
    const ports = new Map();
    const attach = (v, which, styleKey, otherX, straight) => {
      const k = v + which;
      if (!ports.has(k)) ports.set(k, new Map());
      const m = ports.get(k);
      if (!m.has(styleKey)) m.set(styleKey, { xs: [], straight: false, off: 0 });
      const p = m.get(styleKey);
      p.xs.push(otherX);
      p.straight = p.straight || straight;
      return p;
    };
    const pairCount = new Map();
    for (const a of forward) {
      const pk = a.u + ':' + a.v;
      pairCount.set(pk, (pairCount.get(pk) || 0) + 1);
    }
    for (const a of forward) {
      const [first, second] = a.chain;
      const last = a.chain[a.chain.length - 1];
      const prev = a.chain[a.chain.length - 2];
      const own = a.labelAt === 'own' ? '#' + a.e.i : '';
      const parallel = pairCount.get(a.u + ':' + a.v) > 1 ? '#p' + a.e.i : '';
      const s = a.e.style;
      const twoWay = s.arrow === 'both' || s.arrow === 'back';
      if (!a.corner) a.portU = attach(a.u, 'end', s.key + parallel + (twoWay ? '#' + a.e.i : ''), second.x, Math.abs(second.x - first.x) < 1 && !parallel);
      a.portV = attach(a.v, 'start', s.key + parallel + own, prev.x, Math.abs(prev.x - last.x) < 1 && !parallel);
    }
    for (const a of backs) {
      if (!a.sideU) a.portU = attach(a.u, 'end', 'back' + a.e.style.key, a.topX, false);
      if (!a.sideV) a.portV = attach(a.v, 'start', 'back' + a.e.style.key, a.bottomX, false);
    }
    for (const [k, m] of ports) {
      const n = N[parseInt(k, 10)];
      const list = Array.from(m.values()).sort((p, q) => mean(p.xs) - mean(q.xs));
      const usable = n.cs * (n.shape === 'diamond' ? 0.4 : n.shape === 'circle' || n.shape === 'pill' ? 0.5 : 0.7);
      const step = Math.min(20, usable / Math.max(1, list.length - 1));
      const pivot = list.findIndex((p) => p.straight);
      const canPivot = pivot >= 0 && Math.max(pivot, list.length - 1 - pivot) * step <= usable / 2 + 0.01;
      const center = canPivot ? pivot : (list.length - 1) / 2;
      list.forEach((p, i) => { p.off = Math.max(-usable / 2, Math.min(usable / 2, (i - center) * step)); });
    }
    // Absorb tiny jogs into the port position while keeping ports inside node rims.
    const maxPortOff = (v) => N[v].cs * (N[v].shape === 'diamond' ? 0.2 : N[v].shape === 'circle' || N[v].shape === 'pill' ? 0.25 : 0.35);
    for (const a of forward) {
      if (!a.portU || a.portU.xs.length > 1 || a.portV.xs.length > 1 || a.chain.length !== 2) continue;
      const dx = a.chain[0].x + a.portU.off - a.chain[1].x - a.portV.off;
      if (dx !== 0 && Math.abs(dx) < 7) {
        if (a.portU.straight && Math.abs(a.portV.off + dx) <= maxPortOff(a.v)) a.portV.off += dx;
        else if (Math.abs(a.portU.off - dx) <= maxPortOff(a.u)) a.portU.off -= dx;
      }
    }

    // --- horizontal runs in each gap
    const gapSegs = Array.from({ length: layerCount + 1 }, () => []);
    for (const a of forward) {
      const c = a.chain;
      a.runs = [];
      for (let i = 1; i < c.length; i++) {
        const x1 = i === 1 ? (a.corner ? c[1].x : c[0].x + a.portU.off) : c[i - 1].x;
        const x2 = i === c.length - 1 ? c[i].x + a.portV.off : c[i].x;
        const run = { x1, x2, gap: c[i - 1].r + 1, arc: a, first: i === 1, last: i === c.length - 1 };
        a.runs.push(run);
        gapSegs[run.gap].push(run);
      }
    }
    for (const a of backs) {
      a.runs = [];
      const push = (x1, x2, gap, which) => {
        const run = { x1, x2, gap, arc: a, which };
        a.runs.push(run);
        gapSegs[gap].push(run);
        return run;
      };
      if (!a.sideU) a.runU = push(nodeItem[a.u].x + a.portU.off, a.topX, rank[a.u] + 1, 'u');
      if (!a.sideV) a.runV = push(a.bottomX, nodeItem[a.v].x + a.portV.off, rank[a.v], 'v');
    }
    const layerMs = layers.map((l) => Math.max(0, ...l.map((it) => (it.kind === 'n' ? N[it.v].ms : 0))));
    if (horizontal) {
      for (const g of groups) {
        if (g.r0 === g.r1) {
          const need = g.labelW + 24 - (opt.groupPad.mainStart + opt.groupPad.mainEnd - 8);
          if (need > layerMs[g.r0]) layerMs[g.r0] = need;
        }
      }
    }
    const layerY = [];
    const gapInfo = [];
    let y = 0;
    for (let g = 0; g <= layerCount; g++) {
      const runs = gapSegs[g];
      const buses = [];
      const countBy = (key) => {
        const m = new Map();
        for (const r of runs) m.set(key(r), (m.get(key(r)) || 0) + 1);
        return m;
      };
      const srcKey = (r) => (r.first && r.arc.portU ? 's' + r.arc.u + ':' + r.arc.portU.off : 'x' + r.arc.e.i);
      const dstKey = (r) => (r.last ? 't' + r.arc.v + ':' + r.arc.portV.off : 'x' + r.arc.e.i);
      const srcCount = countBy(srcKey);
      const dstCount = countBy(dstKey);
      const byKey = new Map();
      for (const r of runs) {
        if (Math.abs(r.x1 - r.x2) < 0.5) continue;
        const key = srcCount.get(srcKey(r)) > 1 ? srcKey(r) : dstCount.get(dstKey(r)) > 1 ? dstKey(r) : 'o' + r.arc.e.i + (r.which || '');
        if (!byKey.has(key)) {
          byKey.set(key, { tops: [], bottoms: [], lo: Infinity, hi: -Infinity });
          buses.push(byKey.get(key));
        }
        const b = byKey.get(key);
        b.tops.push(r.x1);
        b.bottoms.push(r.x2);
        b.lo = Math.min(b.lo, r.x1, r.x2);
        b.hi = Math.max(b.hi, r.x1, r.x2);
        r.bus = b;
      }
      const tracks = assignTracks(buses);
      const zone = (at) => runs.reduce((m, r) => {
        const lab = r.arc.e.label;
        return !r.arc.back && r.first && lab && (r.arc.labelAt === 'source') === (at === 'source') ? Math.max(m, mainSize(lab) + 6) : m;
      }, 0);
      const zs = zone('source');
      const zt = zone('target');
      let backLabel = 0;
      for (const a of backs) if (a.e.label && a.lane.labelRank + 1 === g) backLabel = Math.max(backLabel, mainSize(a.e.label) + 8);
      const opens = groups.some((q) => q.r0 === g) ? opt.groupPad.mainStart : 0;
      const closes = groups.some((q) => q.r1 + 1 === g) ? opt.groupPad.mainEnd : 0;
      let size = 0;
      const inner = g > 0 && g < layerCount;
      if (inner || tracks) {
        size = Math.max(opt.gapMain, 9 + zs + Math.max(0, tracks - 1) * opt.track + 14 + zt, backLabel + 4) + opens + closes;
      } else size = opens + closes + (tracks ? 10 : 0);
      const slack = size - opens - closes - (9 + zs + Math.max(0, tracks - 1) * opt.track + 14 + zt);
      const t0 = y + closes + 9 + zs + Math.max(0, slack) / 2;
      gapInfo.push({ y0: y, y1: y + size, t0, zs, closes, opens });
      for (const b of buses) b.y = t0 + b.track * opt.track;
      for (const r of runs) r.trackEnd = t0 + Math.max(0, tracks - 1) * opt.track;
      y += size;
      if (g < layerCount) {
        layerY.push(y + layerMs[g] / 2);
        y += layerMs[g];
      }
    }
    for (const n of N) {
      n.c = nodeItem[n.v].x;
      n.m = layerY[rank[n.v]];
    }

    // --- polylines, first in (cross, main) space from upper to lower end
    const routed = [];
    const labelBox = (lab, c, m) => ({ lab, c, m });
    for (const a of forward) {
      const n = N[a.u];
      const t = N[a.v];
      const pts = [];
      if (a.corner) pts.push([n.c + a.corner * outlineCross(n, a.corner, 0), n.m], [a.chain[1].x, n.m]);
      else pts.push([n.c + a.portU.off, n.m + outlineMain(n, 'end', reversed && horizontal ? a.portU.off : a.portU.off)]);
      for (const r of a.runs) if (r.bus) pts.push([r.x1, r.bus.y], [r.x2, r.bus.y]);
      const lastX = a.runs[a.runs.length - 1].x2;
      pts.push([lastX, t.m - outlineMain(t, 'start', a.portV.off)]);
      let label = null;
      if (a.e.label) {
        const r = a.runs[0];
        const info = gapInfo[r.gap];
        if (a.labelAt === 'source') label = labelBox(a.e.label, r.x1, info.y0 + info.closes + 6 + mainSize(a.e.label) / 2);
        else {
          const from = r.bus || gapSegs[r.gap].some((q) => q.bus) ? r.trackEnd : info.y0 + info.closes;
          const to = info.y1 - info.opens - (r.last ? 7 : 0);
          label = labelBox(a.e.label, r.x2, (from + to) / 2);
        }
      }
      routed.push({ e: a.e, pts, label });
    }
    const sideOffset = (v, sign, key) => {
      const l = taken.get(v + ':' + sign);
      return l && l.length > 1 && N[v].shape !== 'diamond' ? (l.indexOf(key) - (l.length - 1) / 2) * 12 : 0;
    };
    for (const a of backs) {
      const n = N[a.u];
      const t = N[a.v];
      const s = a.lane.sign;
      const pts = [];
      if (a.sideU) {
        const o = sideOffset(a.u, s, 'in');
        pts.push([n.c + s * outlineCross(n, s, o), n.m + o], [a.topX, n.m + o]);
      } else pts.push([a.runU.x1, n.m + outlineMain(n, 'end', a.portU.off)], [a.runU.x1, a.runU.bus.y], [a.topX, a.runU.bus.y]);
      // A split lane jogs inside the gap between its two parts.
      const li = a.lane.items;
      for (let i = 1; i < li.length; i++) if (li[i].x !== li[i - 1].x) {
        const my = gapInfo[li[i].r].t0;
        pts.push([li[i - 1].x, my], [li[i].x, my]);
      }
      if (a.sideV) {
        const o = sideOffset(a.v, s, 'out');
        pts.push([a.bottomX, t.m + o], [t.c + s * outlineCross(t, s, o), t.m + o]);
      } else pts.push([a.bottomX, a.runV.bus.y], [a.runV.x2, a.runV.bus.y], [a.runV.x2, t.m - outlineMain(t, 'start', a.portV.off)]);
      let label = null;
      if (a.e.label) {
        const info = gapInfo[a.lane.labelRank + 1];
        label = labelBox(a.e.label, li[Math.min(li.length - 1, a.lane.labelRank - rank[a.u])].x, (info.y0 + info.y1) / 2);
      }
      routed.push({ e: a.e, pts: pts.reverse(), label });
    }
    for (const e of loops) {
      const n = N[e.u];
      const x0 = n.c + outlineCross(n, 1, -7);
      const x1 = n.c + n.cs / 2 + 16;
      routed.push({
        e,
        pts: [[x0, n.m - 7], [x1, n.m - 7], [x1, n.m + 7], [n.c + outlineCross(n, 1, 7), n.m + 7]],
        label: e.label ? labelBox(e.label, x1 + crossSize(e.label) / 2 + 5, n.m) : null,
      });
    }

    // --- map to screen and normalise the origin
    const total = y;
    const map = (c, m) => (horizontal ? { x: reversed ? total - m : m, y: c } : { x: c, y: reversed ? total - m : m });
    // Loops that could not use a node's side make the diagram harder to follow.
    const awkward = backs.reduce((c, a) => c + (a.sideU ? 0 : 1) + (a.sideV ? 0 : 1), 0) +
      forward.reduce((c, a) => c + (N[a.u].shape === 'diamond' && !a.corner && Math.abs(a.chain[1].x - a.chain[0].x) > 1 ? 1 : 0), 0);
    const outNodes = N.map((n) => Object.assign({}, input.nodes[n.v], map(n.c, n.m)));
    const outEdges = routed.map((r) => {
      const label = r.label ? Object.assign(map(r.label.c, r.label.m), { text: r.label.lab }) : null;
      return { i: r.e.i, points: Viz.dedupe(r.pts.map((p) => map(p[0], p[1]))), label };
    });
    separateLabels(outEdges, outNodes);
    const outGroups = groups.map((g) => {
      const m0 = layerY[g.r0] - layerMs[g.r0] / 2 - opt.groupPad.mainStart + 4;
      const m1 = layerY[g.r1] + layerMs[g.r1] / 2 + opt.groupPad.mainEnd - 4;
      const a = map(g.x0, m0);
      const b = map(g.x1, m1);
      return { id: g.id, x: Math.min(a.x, b.x), y: Math.min(a.y, b.y), w: Math.abs(a.x - b.x), h: Math.abs(a.y - b.y) };
    });
    return normalizeOrigin({ nodes: outNodes, edges: outEdges, groups: outGroups, crossings: crossCount, awkward, layerSizes });
  }

  /** A label that collides with an earlier one, a node, or another edge slides along its own edge to the nearest free spot. */
  function separateLabels(edges, nodes) {
    const rect = (x, y, t, pad) => ({ l: x - t.w / 2 - (pad || 1), r: x + t.w / 2 + (pad || 1), t: y - t.h / 2 - (pad ? 1 : 0), b: y + t.h / 2 + (pad ? 1 : 0) });
    const hits = (a, b) => a.l < b.r && b.l < a.r && a.t < b.b && b.t < a.b;
    const segHits = (p, q, r) => Math.min(p.x, q.x) < r.r && Math.max(p.x, q.x) > r.l && Math.min(p.y, q.y) < r.b && Math.max(p.y, q.y) > r.t;
    const solid = nodes.map((n) => ({ l: n.x - n.w / 2 - 2.5, r: n.x + n.w / 2 + 2.5, t: n.y - n.h / 2 - 2.5, b: n.y + n.h / 2 + 2.5 }));
    const placed = [];
    for (const e of edges) {
      if (!e.label) continue;
      const t = e.label.text;
      const otherSegs = [];
      for (const o of edges) {
        if (o === e) continue;
        for (let i = 1; i < o.points.length; i++) otherSegs.push([o.points[i - 1], o.points[i]]);
      }
      const conflicts = (x, y) => {
        const r = rect(x, y, t, 1.5);
        let c = placed.filter((o) => hits(r, o)).length * 3 + solid.filter((o) => hits(r, o)).length * 4;
        for (const [p, q] of otherSegs) if (segHits(p, q, r)) c += 2;
        return c;
      };
      let best = conflicts(e.label.x, e.label.y);
      if (best > 0) {
        const home = { x: e.label.x, y: e.label.y };
        const spots = [];
        for (let i = 1; i < e.points.length; i++) {
          const [a, b] = [e.points[i - 1], e.points[i]];
          const steps = Math.max(1, Math.floor(Math.hypot(b.x - a.x, b.y - a.y) / 5));
          const vertical = Math.abs(a.x - b.x) < 0.5;
          for (let k = 0; k <= steps; k++) {
            const [x, y] = [a.x + ((b.x - a.x) * k) / steps, a.y + ((b.y - a.y) * k) / steps];
            spots.push([x, y]);
            const off = vertical ? t.w / 2 + 6 : t.h / 2 + 5;
            for (const sign of [1, -1]) spots.push(vertical ? [x + sign * off, y] : [x, y + sign * off]);
          }
        }
        spots.sort((p, q) => Math.hypot(p[0] - home.x, p[1] - home.y) - Math.hypot(q[0] - home.x, q[1] - home.y));
        for (const [x, y] of spots) {
          const c = conflicts(x, y);
          if (c < best) {
            best = c;
            e.label.x = x;
            e.label.y = y;
            if (c === 0) break;
          }
        }
      }
      placed.push(rect(e.label.x, e.label.y, t, 1));
    }
  }

  function mean(a) {
    return a.reduce((s, v) => s + v, 0) / a.length;
  }

  function normalizeOrigin(res) {
    let x0 = Infinity;
    let y0 = Infinity;
    let x1 = -Infinity;
    let y1 = -Infinity;
    const box = (l, t, r, b) => {
      x0 = Math.min(x0, l);
      y0 = Math.min(y0, t);
      x1 = Math.max(x1, r);
      y1 = Math.max(y1, b);
    };
    for (const n of res.nodes) box(n.x - n.w / 2, n.y - n.h / 2, n.x + n.w / 2, n.y + n.h / 2);
    for (const g of res.groups) box(g.x, g.y, g.x + g.w, g.y + g.h);
    for (const e of res.edges) {
      for (const p of e.points) box(p.x - 2, p.y - 2, p.x + 2, p.y + 2);
      if (e.label) box(e.label.x - e.label.text.w / 2 - 3, e.label.y - e.label.text.h / 2 - 1, e.label.x + e.label.text.w / 2 + 3, e.label.y + e.label.text.h / 2 + 1);
    }
    if (!Number.isFinite(x0)) x0 = y0 = x1 = y1 = 0;
    const dx = 2 - x0;
    const dy = 2 - y0;
    for (const n of res.nodes) { n.x += dx; n.y += dy; }
    for (const g of res.groups) { g.x += dx; g.y += dy; }
    for (const e of res.edges) {
      for (const p of e.points) { p.x += dx; p.y += dy; }
      if (e.label) { e.label.x += dx; e.label.y += dy; }
    }
    res.w = x1 - x0 + 4;
    res.h = y1 - y0 + 4;
    return res;
  }

  // ===================== Components, candidates, automatic choice =====================

  function splitComponents(nodes, edges) {
    const rep = nodes.map((_, i) => i);
    const find = (i) => (rep[i] === i ? i : (rep[i] = find(rep[i])));
    for (const e of edges) rep[find(e.u)] = find(e.v);
    const firstOf = new Map();
    nodes.forEach((n, i) => {
      if (n.g < 0) return;
      if (firstOf.has(n.g)) rep[find(i)] = find(firstOf.get(n.g));
      else firstOf.set(n.g, i);
    });
    const comps = new Map();
    nodes.forEach((_, i) => comps.set(find(i), (comps.get(find(i)) || []).concat(i)));
    return Array.from(comps.values());
  }

  function layoutOnce(model, direction, density, wrap, fontScale, availW) {
    const s = fontScale;
    const horizontal = direction === 'right' || direction === 'left';
    const groupIndex = new Map(model.groups.map((g, i) => [g.id, i]));
    const nodeIndex = new Map(model.nodes.map((n, i) => [n.id, i]));
    const nodes = model.nodes.map((n) => {
      const sized = Viz.sizeNode(n, wrap, s);
      sized.g = groupIndex.has(n.group) ? groupIndex.get(n.group) : -1;
      return sized;
    });
    const labelWrap = (horizontal ? 84 : Math.min(96, wrap)) * s;
    const edges = model.edges.map((e) => ({
      i: e.i,
      u: nodeIndex.get(e.from),
      v: nodeIndex.get(e.to),
      label: e.label ? Viz.wrapText(e.label, labelWrap, Viz.FONT_EDGE * s, 500, 3) : null,
      style: { arrow: e.arrow, key: e.line + '|' + Viz.word(e.tone) + '|' + (e.arrow === 'none' ? 'n' : 'a') },
    }));
    const header = 20 * s;
    const pad = { crossStart: 10, crossEnd: 10, mainStart: 14, mainEnd: 14 };
    if (direction === 'down') pad.mainStart = header + 10;
    else if (direction === 'up') pad.mainEnd = header + 10;
    else pad.crossStart = header + 4;
    const compact = density === 'compact';
    const opt = { direction, gapNode: compact ? 12 : 20, gapLane: compact ? 9 : 12, gapMain: compact ? 26 : 34, track: compact ? 9 : 11, groupPad: pad };
    const parts = splitComponents(nodes, edges).map((idx) => {
      const local = new Map(idx.map((v, i) => [v, i]));
      const usedGroups = Array.from(new Set(idx.map((v) => nodes[v].g).filter((g) => g >= 0)));
      const part = {
        nodes: idx.map((v) => Object.assign({}, nodes[v], { g: usedGroups.indexOf(nodes[v].g) })),
        edges: edges.filter((e) => local.has(e.u)).map((e) => Object.assign({}, e, { u: local.get(e.u), v: local.get(e.v) })),
        groups: usedGroups.map((g) => ({ id: model.groups[g].id, labelW: Viz.measureWidth(model.groups[g].label, 11 * s, 600) })),
      };
      // Mirroring one neighbour pair often frees the side a loop or branch needs.
      let best = layoutLayered(part, opt);
      const rate = (r) => r.crossings * 30 + r.awkward * 14 + Math.max(0, r.w - availW) * 0.5 + r.w * 0.04 + r.h * 0.1;
      if (best.awkward > 0 && idx.length <= 40) {
        best.layerSizes.forEach((size, r) => {
          for (let i = 0; i + 1 < size; i++) {
            const alt = layoutLayered(part, Object.assign({}, opt, { swap: [r, i] }));
            if (rate(alt) < rate(best) - 1) best = alt;
          }
        });
      }
      return best;
    });
    // Pack disconnected parts into rows.
    const out = { nodes: [], edges: [], groups: [], w: 0, h: 0, crossings: 0, direction };
    let x = 0;
    let rowY = 0;
    let rowH = 0;
    for (const p of parts) {
      if (x > 0 && x + p.w > availW) {
        x = 0;
        rowY += rowH + 18;
        rowH = 0;
      }
      for (const n of p.nodes) { n.x += x; n.y += rowY; }
      for (const g of p.groups) { g.x += x; g.y += rowY; }
      for (const e of p.edges) {
        for (const q of e.points) { q.x += x; q.y += rowY; }
        if (e.label) { e.label.x += x; e.label.y += rowY; }
      }
      out.nodes.push(...p.nodes);
      out.edges.push(...p.edges);
      out.groups.push(...p.groups);
      out.crossings += p.crossings;
      out.w = Math.max(out.w, x + p.w);
      rowH = Math.max(rowH, p.h);
      out.h = Math.max(out.h, rowY + rowH);
      x += p.w + 22;
    }
    return out;
  }

  const MIN_SCALE = 0.8;
  /** Lower is better: legibility first, then height, then wrapping, crossings and a mild vertical bias. */
  function scoreLayout(res, availW, extra) {
    const scale = Math.min(1, availW / res.w);
    let cost = res.h * scale * 0.5 + (1 - scale) * 420 + extra;
    if (scale < MIN_SCALE) cost += 400 + (MIN_SCALE - scale) * 2500;
    cost += (res.crossings || 0) * 18;
    for (const n of res.nodes) cost += Math.max(0, n.title.lines.length - 2) * 14 + (n.title.lines.some((l) => l.endsWith('…')) ? 60 : 0) + (n.title.brokenWords || 0) * 26 + (n.subText ? (n.subText.brokenWords || 0) * 12 : 0);
    return { cost, scale };
  }

  function layoutFlow(model, availW, fontScale) {
    const directions = model.direction === 'auto' ? ['down', 'right'] : [model.direction];
    let best = null;
    const tried = [];
    for (const direction of directions) {
      for (const [density, wrap, extra] of [['cozy', 150, 0], ['cozy', 110, 4], ['compact', 110, 12], ['compact', 78, 26], ['compact', 58, 48]]) {
        const res = layoutOnce(model, direction, density, wrap * fontScale, fontScale, availW);
        const { cost, scale } = scoreLayout(res, availW, extra + (direction === 'right' ? 24 : 0));
        tried.push({ direction, density, wrap, cost: Math.round(cost), scale: Math.round(scale * 100) / 100 });
        if (!best || cost < best.cost - 0.01) best = { res, cost, scale };
        if (scale >= 1 && density === 'cozy') break;
      }
    }
    return Object.assign(best.res, { scale: best.scale, tried });
  }

  Object.assign(Viz, { layoutLayered, layoutFlow, scoreLayout, normalizeOrigin, MIN_SCALE });
})(typeof globalThis !== 'undefined' ? globalThis : this);
