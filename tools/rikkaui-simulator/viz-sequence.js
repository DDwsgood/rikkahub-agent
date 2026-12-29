/* RikkaUI sequence diagram: model normalisation, return/activation inference and layout. */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const Viz = NS.Viz;

  const BLOCKS = ['alt', 'opt', 'loop', 'par', 'critical', 'break', 'group'];
  const HEADS = ['filled', 'open', 'cross'];

  /**
   * messages entries, in order:
   *   {from,to,label,line,arrow,tone,kind}            message (kind: call | return | async | lost)
   *   {note:'text', over:'A' | ['A','B'], tone}       note
   *   {divider:'text'}                                phase separator
   *   {block:'loop', label, messages:[...]}           fragment
   *   {block:'alt', branches:[{label,messages}]}      fragment with alternatives
   */
  function normalizeSequence(props) {
    const actors = Viz.normalizeNodes(props.participants).slice(0, 12);
    const lane = new Map(actors.map((a, i) => [a.id, i]));
    const messages = [];
    let budget = Viz.MAX_EDGES;
    const read = (list, depth) => {
      const out = [];
      for (const row of Array.isArray(list) ? list : []) {
        if (!Viz.isMap(row) || budget <= 0) continue;
        if (row.note != null) {
          const over = (Array.isArray(row.over) ? row.over : [row.over]).map((v) => lane.get(Viz.text(v))).filter((v) => v != null);
          budget--;
          if (!over.length) over.push(0, actors.length - 1);
          out.push({ t: 'note', text: Viz.text(row.note), a: Math.min(...over), b: Math.max(...over), tone: row.tone });
        } else if (row.divider != null) {
          budget--;
          out.push({ t: 'divider', text: Viz.text(row.divider, 80) });
        } else if (row.block != null) {
          if (depth >= 4) continue;
          const branches = (Array.isArray(row.branches) ? row.branches.slice(0, 6) : [row]).filter(Viz.isMap);
          const kind = Viz.pick(row.block, BLOCKS, { else: 'alt', if: 'alt', parallel: 'par', optional: 'opt' }, 'group');
          const parts = branches.map((b) => ({ label: Viz.text(b.label, 80), items: read(b.messages, depth + 1) })).filter((b) => b.items.length);
          if (parts.length) out.push({ t: 'block', kind, title: row.branches ? Viz.text(row.label, 80) : '', parts, tone: row.tone });
        } else {
          const a = lane.get(Viz.text(row.from));
          const b = lane.get(Viz.text(row.to));
          if (a == null || b == null) continue;
          budget--;
          const m = Object.assign({
            t: 'msg', a, b, index: messages.length, label: Viz.text(row.label != null ? row.label : row.text, 160),
            kind: Viz.word(row.kind), head: Viz.pick(row.head, HEADS, null, ''), lineGiven: row.line != null || row.style != null,
          }, Viz.edgeStyle(row, 'forward'));
          messages.push(m);
          out.push(m);
        }
      }
      return out;
    };
    return { actors, items: read(props.messages, 0), messages, activations: props.activations !== false };
  }

  /** Marks returns (dashed unless the author chose a line) and opens/closes activation bars. */
  function inferActivations(model) {
    const bars = [];
    const close = (stack, i, m) => {
      const act = stack.splice(i, 1)[0];
      act.end = m;
    };
    const run = (items, stack) => {
      for (const it of items) {
        if (it.t === 'block') {
          const before = stack.slice();
          const ends = it.parts.map((p) => {
            const local = before.slice();
            run(p.items, local);
            return local;
          });
          const kept = it.kind === 'opt' || it.kind === 'break' || it.kind === 'loop' ? before : ends[0].filter((a) => ends.every((e) => e.includes(a)));
          stack.splice(0, stack.length, ...kept);
          continue;
        }
        if (it.t !== 'msg') continue;
        if (it.a === it.b) {
          for (const act of stack) if (act.lane === it.a) act.touch = it;
          continue;
        }
        for (const act of stack) if (act.lane === it.a || act.lane === it.b) act.touch = it;
        const canReturn = it.kind === 'return' || (it.kind === '' && it.arrow === 'forward' && (!it.lineGiven || it.line === 'dashed'));
        let open = -1;
        if (canReturn) for (let i = stack.length - 1; i >= 0; i--) if (stack[i].lane === it.a && stack[i].caller === it.b) { open = i; break; }
        if (open >= 0 || it.kind === 'return') {
          if (!it.lineGiven) it.line = 'dashed';
          it.isReturn = true;
          if (open >= 0) close(stack, open, it);
        } else if (it.kind === 'async' || it.kind === 'lost') {
          it.head = it.head || (it.kind === 'lost' ? 'cross' : 'open');
        } else if (it.arrow === 'forward' && it.line !== 'dashed') {
          const act = { lane: it.b, caller: it.a, start: it, end: null, touch: it, level: stack.filter((s) => s.lane === it.b).length };
          bars.push(act);
          stack.push(act);
        }
      }
    };
    run(model.items, []);
    return bars.filter((b) => (b.end || b.touch) !== b.start).map((b) => ({ lane: b.lane, start: b.start, end: b.end || b.touch, level: b.level }));
  }

  function layoutSequence(model, availW, fontScale) {
    const s = fontScale;
    const n = model.actors.length;
    const bars = model.activations ? inferActivations(model) : (inferActivations(model), []);
    const fs = 12 * s;
    const lastLane = n - 1;
    const loopLeft = (m) => m.a === m.b && m.a === lastLane && n > 1;
    let maxDepth = 0;
    const depthOf = (items, d) => {
      maxDepth = Math.max(maxDepth, d);
      for (const it of items) if (it.t === 'block') for (const p of it.parts) depthOf(p.items, d + 1);
    };
    depthOf(model.items, 0);
    const side = maxDepth * 7 + 4;

    let plan = null;
    for (const cap of [170, 130, 104, 84, 68, 54]) {
      const actors = model.actors.map((a) => {
        const sized = Viz.sizeNode(Object.assign({}, a, { shape: a.shape === 'auto' ? 'round' : a.shape }), Math.min(cap, 110) * s, s);
        return sized;
      });
      const gaps = [];
      for (let i = 0; i + 1 < n; i++) gaps[i] = Math.max(56, (actors[i].w + actors[i + 1].w) / 2 + 10);
      const wide = [];
      for (const m of model.messages) {
        m.box = m.label ? Viz.wrapText(m.label, cap * s, fs, 500, 5) : { lines: [], w: 0, h: 0, size: fs };
        const need = m.box.w + 18;
        if (m.a === m.b) {
          const g = loopLeft(m) ? m.a - 1 : m.a;
          if (g >= 0 && g < gaps.length) gaps[g] = Math.max(gaps[g], need + 24);
        } else if (Math.abs(m.a - m.b) === 1) gaps[Math.min(m.a, m.b)] = Math.max(gaps[Math.min(m.a, m.b)], need);
        else wide.push(m);
      }
      for (const m of wide) {
        const lo = Math.min(m.a, m.b);
        const hi = Math.max(m.a, m.b);
        const have = gaps.slice(lo, hi).reduce((x, y) => x + y, 0);
        const miss = m.box.w + 18 - have;
        if (miss > 0) for (let i = lo; i < hi; i++) gaps[i] += miss / (hi - lo);
      }
      const left = actors[0].w / 2 + side;
      const soloLoop = n === 1 ? Math.max(0, ...model.messages.map((m) => m.box.w + 40)) : 0;
      const right = Math.max(actors[lastLane].w / 2, soloLoop, 12) + side;
      const w = left + right + gaps.reduce((x, y) => x + y, 0);
      plan = { actors, gaps, left, right, w, cap };
      if (w <= availW) break;
    }
    // Spread spare width over the lanes, but keep a two-lane diagram from becoming a wide void.
    const spare = Math.min(Math.max(0, availW - plan.w), Math.max(0, (n - 1) * 60));
    const xs = [plan.left];
    plan.gaps.forEach((g, i) => { xs.push(xs[i] + g + spare / Math.max(1, n - 1)); });
    const width = plan.w + (n > 1 ? spare : 0);
    const headH = Math.max(...plan.actors.map((a) => a.h));
    const actors = plan.actors.map((a, i) => Object.assign(a, { x: xs[i], y: headH - a.h / 2 + 2 }));

    let y = headH + 14;
    const blocks = [];
    const notes = [];
    const dividers = [];
    const spanOf = (items) => {
      let lo = n;
      let hi = -1;
      const grow = (l, h) => {
        lo = Math.min(lo, l);
        hi = Math.max(hi, h);
      };
      for (const it of items) {
        if (it.t === 'msg') grow(Math.min(it.a, it.b), Math.max(it.a, it.b));
        else if (it.t === 'note') grow(it.a, it.b);
        else if (it.t === 'block') for (const p of it.parts) { const r = spanOf(p.items); if (r[0] <= r[1]) grow(r[0], r[1]); }
      }
      return lo <= hi ? [lo, hi] : [0, Math.max(0, n - 1)];
    };
    const firstMsgOf = (items, fallback) => {
      for (const it of items) {
        if (it.t === 'msg') return it.index;
        if (it.t === 'block') for (const p of it.parts) {
          const found = firstMsgOf(p.items, -1);
          if (found >= 0) return found;
        }
      }
      return fallback;
    };
    let seenMsg = -1;
    const flow = (items, depth, bounds) => {
      for (let idx = 0; idx < items.length; idx++) {
        const it = items[idx];
        if (it.t === 'msg') {
          seenMsg = Math.max(seenMsg, it.index);
          if (it.a === it.b) {
            const h = Math.max(it.box.h, 18);
            it.y0 = y + h / 2 - 8;
            it.y = it.y0 + 16;
            it.labelY = y + h / 2;
            it.loopSign = loopLeft(it) ? -1 : 1;
            it.labelX = xs[it.a] + it.loopSign * (30 + it.box.w / 2);
            it.top = y - 4;
            y += h + 14;
          } else {
            it.top = y - 4;
            it.labelY = y + it.box.h / 2;
            it.y = it.y0 = y + it.box.h + 5;
            it.labelX = (xs[it.a] + xs[it.b]) / 2;
            y = it.y + 14;
          }
          it.bottom = y - 5;
        } else if (it.t === 'note') {
          const loX = bounds ? bounds.x0 + 6 : 2;
          const hiX = bounds ? bounds.x1 - 6 : width - 2;
          const avail = Math.max(64, hiX - loX);
          const span = it.b > it.a ? Math.min(avail, xs[it.b] - xs[it.a] + 44) : 0;
          const cx = (xs[it.a] + xs[it.b]) / 2;
          const maxW = Math.max(48, Math.min(avail - 26, Math.max(span - 24, Math.min(width - 32, 150 * s))));
          const box = Viz.wrapText(it.text, maxW, 11.5 * s, 400, 6);
          const w = Math.min(avail, Math.max(span, box.w + 26));
          const h = box.h + 12;
          const x = Math.min(Math.max(loX, cx - w / 2), hiX - w);
          notes.push({ x, y, w, h, box, tone: it.tone, afterStep: seenMsg });
          y += h + 12;
        } else if (it.t === 'divider') {
          const box = Viz.wrapText(it.text, width - 60, 11.5 * s, 600, 2);
          const nextStep = firstMsgOf(items.slice(idx + 1), seenMsg + 1);
          dividers.push({ y: y + box.h / 2 + 2, box, firstStep: nextStep });
          y += box.h + 16;
        } else {
          const [lo, hi] = spanOf([it]);
          const inset = depth * 7;
          const x0 = Math.max(bounds ? bounds.x0 + 5 : 1 + inset, xs[lo] - plan.actors[lo].w / 2 - (maxDepth - depth) * 7);
          const x1 = Math.min(bounds ? bounds.x1 - 5 : width - 1 - inset, xs[hi] + Math.max(plan.actors[hi].w / 2, hi === lo ? 40 : 0) + (maxDepth - depth) * 7);
          const firstStep = firstMsgOf([it], seenMsg + 1);
          const b = { kind: it.kind, tone: it.tone, x: x0, y, w: Math.max(40, x1 - x0), parts: [], firstStep };
          blocks.push(b);
          const tagW = Viz.measureWidth(it.kind, 11 * s, 700) + 18;
          it.parts.forEach((p, i) => {
            if (i > 0) y += 4;
            const top = y;
            const text = i === 0 && it.title ? it.title + (p.label ? ' · ' + p.label : '') : p.label;
            const box = text ? Viz.wrapText('[' + text + ']', Math.max(60, b.w - (i === 0 ? tagW : 0) - 18), 11 * s, 500, 3) : { lines: [], w: 0, h: 0, size: 11 * s };
            b.parts.push({ y: top, box, x: x0 + (i === 0 ? tagW + 6 : 8), firstStep: firstMsgOf(p.items, firstStep) });
            y += Math.max(box.h, i === 0 ? 16 * s : 0) + 12;
            flow(p.items, depth + 1, { x0: b.x, x1: b.x + b.w });
          });
          b.tagW = tagW;
          b.h = y - b.y;
          y += 12;
        }
      }
    };
    flow(model.items, 0, null);
    const bodyEnd = y;
    const footer = bodyEnd - headH > 420;
    const placedBars = bars.map((b) => ({ x: xs[b.lane] - 4 + b.level * 4, y: b.start.y, w: 8, h: Math.max(12, b.end.y0 - b.start.y), lane: b.lane, level: b.level, startIndex: b.start.index, endIndex: b.end.index }));
    // Arrow ends stop at the edge of whatever bar is active on that lane.
    const edgeAt = (lane, py, sign) => {
      let off = 0;
      for (const b of placedBars) if (b.lane === lane && py >= b.y - 0.5 && py <= b.y + b.h + 0.5) off = Math.max(off, sign > 0 ? b.x + b.w - xs[lane] : xs[lane] - b.x);
      return xs[lane] + sign * off;
    };
    for (const m of model.messages) {
      if (m.a === m.b) {
        m.x0 = edgeAt(m.a, m.y0, m.loopSign);
        m.x1 = edgeAt(m.a, m.y, m.loopSign);
      } else {
        const dir = Math.sign(m.b - m.a);
        m.x0 = edgeAt(m.a, m.y, dir);
        m.x1 = edgeAt(m.b, m.y, -dir);
      }
    }
    return {
      actors, xs, messages: model.messages, bars: placedBars, blocks, notes, dividers,
      headH: headH + 2, bodyEnd, footer, w: width, h: bodyEnd + (footer ? headH + 4 : 4),
      scale: Math.min(1, availW / width),
    };
  }

  Object.assign(Viz, { normalizeSequence, layoutSequence, SEQUENCE_BLOCKS: BLOCKS, SEQUENCE_HEADS: HEADS });
})(typeof globalThis !== 'undefined' ? globalThis : this);
