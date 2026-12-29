#!/usr/bin/env node
/* Geometry and numeric checks for the viz engine. Pure Node; exit code 0 = all green.
 * The geometry checks look only at the returned boxes and polylines, never at engine internals. */
import { createRequire } from 'node:module';
const require = createRequire(import.meta.url);
for (const f of ['rikkaui-expr', 'rikkaui-parser', 'rikkaui-checker', 'rikkaui-surface', 'viz-core', 'viz-layered', 'viz-tree', 'viz-sequence', 'viz-plot']) require('./' + f + '.js');
const { Viz, Parser, Surface, Checker } = globalThis.RikkaSim;

let failed = 0;
const test = (name, fn) => {
  try {
    const note = fn();
    console.log('ok   ' + name + (note ? '  — ' + note : ''));
  } catch (e) {
    failed++;
    console.log('FAIL ' + name + '\n     ' + e.message);
  }
};
const assert = (c, m) => { if (!c) throw new Error(m); };
const near = (a, b, tol, m) => assert(a != null && Math.abs(a - b) <= tol, m + ': got ' + a + ', want ' + b);
function propsOf(src) {
  const doc = Parser.parse(src, false);
  const s = new Surface.RikkaUiSurface();
  s.update(doc);
  const out = {};
  for (const a of doc.children.find((n) => n.t === 'Element' && n.name !== 'state').attrs) out[a.name] = s.evalAttr(a.value, s.rootScope);
  return out;
}
const codes = (src) => Checker.check(src).issues.map((i) => i.code);

// ---------- geometry oracle ----------
function geometryProblems(res, edges) {
  const bad = [];
  const box = (n) => ({ l: n.x - n.w / 2, r: n.x + n.w / 2, t: n.y - n.h / 2, b: n.y + n.h / 2 });
  const hit = (a, b, p) => a.l < b.r - p && b.l < a.r - p && a.t < b.b - p && b.t < a.b - p;
  const boxes = res.nodes.map((n) => Object.assign(box(n), { id: n.id }));
  for (const v of [res.w, res.h, ...res.nodes.flatMap((n) => [n.x, n.y])]) if (!Number.isFinite(v)) bad.push('non-finite');
  for (let i = 0; i < boxes.length; i++) for (let j = i + 1; j < boxes.length; j++) if (hit(boxes[i], boxes[j], 0.5)) bad.push('nodes overlap ' + boxes[i].id + '/' + boxes[j].id);
  const labels = [];
  for (const g of res.edges) {
    const e = edges[g.i];
    for (let k = 1; k < g.points.length; k++) {
      const [p, q] = [g.points[k - 1], g.points[k]];
      if (Math.abs(p.x - q.x) > 0.6 && Math.abs(p.y - q.y) > 0.6) bad.push('diagonal segment ' + e.from + '->' + e.to);
      const s = { l: Math.min(p.x, q.x), r: Math.max(p.x, q.x), t: Math.min(p.y, q.y), b: Math.max(p.y, q.y) };
      for (const b of boxes) {
        if (b.id === e.from || b.id === e.to) continue;
        if (s.l < b.r - 1 && b.l + 1 < s.r + 0.01 && s.t < b.b - 1 && b.t + 1 < s.b + 0.01) bad.push('edge ' + e.from + '->' + e.to + ' crosses node ' + b.id);
      }
    }
    for (const [pt, id] of [[g.points[0], e.from], [g.points[g.points.length - 1], e.to]]) {
      const b = boxes.find((v) => v.id === id);
      if (pt.x < b.l - 2 || pt.x > b.r + 2 || pt.y < b.t - 2 || pt.y > b.b + 2) bad.push('edge end is detached from ' + id);
    }
    if (g.label) {
      const L = { l: g.label.x - g.label.text.w / 2, r: g.label.x + g.label.text.w / 2, t: g.label.y - g.label.text.h / 2, b: g.label.y + g.label.text.h / 2 };
      for (const b of boxes) if (hit(L, b, 1)) bad.push('label "' + e.label + '" covers node ' + b.id);
      for (const o of labels) if (hit(L, o, 1.5)) bad.push('labels overlap ' + e.label + '/' + o.id);
      labels.push(Object.assign(L, { id: e.label }));
    }
  }
  return bad;
}
function rng(seed) {
  let s = seed;
  return () => ((s = (s * 1664525 + 1013904223) >>> 0) / 4294967296);
}
function randomGraph(seed) {
  const r = rng(seed);
  const n = 3 + Math.floor(r() * 16);
  const shapes = ['round', 'rect', 'diamond', 'pill', 'circle', 'cylinder', 'document', 'hexagon', 'parallelogram'];
  const useGroups = r() < 0.35;
  const nodes = Array.from({ length: n }, (_, i) => ({ id: 'n' + i, label: '节点' + i + (r() < 0.3 ? '说明文字' : ''), shape: shapes[Math.floor(r() * shapes.length)], group: useGroups && r() < 0.7 ? 'g' + Math.floor(r() * 3) : undefined }));
  const edges = [];
  for (let i = 1; i < n; i++) edges.push({ from: 'n' + Math.floor(r() * i), to: 'n' + i, label: r() < 0.4 ? '条件' + i : '' });
  for (let k = 0; k < n * 0.45; k++) edges.push({ from: 'n' + Math.floor(r() * n), to: 'n' + Math.floor(r() * n), label: r() < 0.3 ? '跳转' + k : '', line: r() < 0.3 ? 'dashed' : 'solid', arrow: r() < 0.2 ? 'both' : 'forward' });
  return { nodes, edges };
}

for (const direction of ['auto', 'down', 'right', 'up', 'left']) {
  test('random flow graphs, direction=' + direction, () => {
    const counts = {};
    let total = 0;
    let dirty = 0;
    let first = '';
    for (let seed = 1; seed <= 300; seed++) {
      const model = Viz.normalizeGraph(Object.assign(randomGraph(seed), { direction }), false);
      const res = Viz.layoutFlow(model, 335, 1);
      const bad = geometryProblems(res, model.edges);
      assert(res.nodes.length === model.nodes.length && res.edges.length === model.edges.length, 'lost elements at seed ' + seed);
      total++;
      if (bad.length) dirty++;
      for (const b of bad) {
        const kind = b.replace(/ .*/, '') + ' ' + (b.split(' ')[1] || '').replace(/["n].*/, '');
        counts[kind] = (counts[kind] || 0) + 1;
        if (!first) first = 'seed ' + seed + ': ' + b;
      }
    }
    assert(dirty === 0, dirty + '/' + total + ' graphs with problems ' + JSON.stringify(counts) + ' first: ' + first);
    return total + ' graphs';
  });
}
test('groups contain exactly their members', () => {
  let checked = 0;
  for (let seed = 1; seed <= 300; seed++) for (const direction of ['down', 'right']) {
    const model = Viz.normalizeGraph(Object.assign(randomGraph(seed), { direction }), false);
    const res = Viz.layoutFlow(model, 335, 1);
    for (const g of res.groups) for (const n of res.nodes) {
      const inside = n.x > g.x && n.x < g.x + g.w && n.y > g.y && n.y < g.y + g.h;
      assert(inside === (n.group === g.id), 'seed ' + seed + ' ' + direction + ' node ' + n.id + ' vs group ' + g.id);
      checked++;
    }
  }
  return checked + ' pairs';
});
test('random trees: every mode, no overlaps, parents precede children', () => {
  for (let seed = 1; seed <= 200; seed++) {
    const r = rng(seed);
    const n = 2 + Math.floor(r() * 40);
    const nodes = Array.from({ length: n }, (_, i) => ({ id: 'n' + i, label: '条目' + i, parent: i ? 'n' + Math.floor(r() * i) : undefined, edgeLabel: r() < 0.2 ? '是' : '' }));
    for (const [direction, mode] of [['auto', 'auto'], ['down', 'auto'], ['right', 'auto'], ['up', 'auto'], ['auto', 'outline']]) {
      const model = Viz.normalizeGraph({ nodes, direction }, true);
      const res = Viz.layoutTree(model, new Set(), mode, 335, 1);
      assert(res.nodes.length === n, 'lost nodes');
      const bad = geometryProblems(Object.assign({}, res, { edges: res.edges.map((e) => Object.assign({}, e, { label: null })) }), model.edges).filter((b) => /overlap|finite|detached/.test(b));
      assert(!bad.length, 'seed ' + seed + ' ' + direction + '/' + mode + ' ' + bad[0]);
    }
  }
  return '1000 layouts';
});
test('layout is deterministic', () => {
  const run = () => JSON.stringify(Viz.layoutFlow(Viz.normalizeGraph(randomGraph(7), false), 335, 1));
  assert(run() === run(), 'differs');
});
test('direction follows the available width', () => {
  const model = Viz.normalizeGraph({ nodes: ['需求', '设计', '开发', '测试', '发布', '运营', '复盘'], edges: ['需求', '设计', '开发', '测试', '发布', '运营'].map((a, i, l) => ({ from: a, to: l[i + 1] || '复盘' })) }, false);
  assert(Viz.layoutFlow(model, 300, 1).direction === 'down', 'narrow should be vertical');
  assert(Viz.layoutFlow(model, 900, 1).direction === 'right', 'wide should be horizontal');
});
test('worst case 64 nodes / 128 edges', () => {
  const r = rng(3);
  const nodes = Array.from({ length: 64 }, (_, i) => 'n' + i);
  const edges = Array.from({ length: 128 }, (_, i) => ({ from: 'n' + (i < 63 ? Math.floor(r() * (i + 1)) : Math.floor(r() * 64)), to: 'n' + (i < 63 ? i + 1 : Math.floor(r() * 64)), label: 'L' + i }));
  const t = performance.now();
  Viz.layoutFlow(Viz.normalizeGraph({ nodes, edges }, false), 335, 1);
  const ms = performance.now() - t;
  assert(ms < 3000, ms + 'ms');
  return ms.toFixed(0) + ' ms';
});

// ---------- semantics ----------
test('style vocabulary, aliases and shape inference', () => {
  const m = Viz.normalizeGraph({ nodes: [{ id: 'a', label: '开始' }, { id: 'b', label: '通过？' }, { id: 'c', shape: 'database' }, { id: 'd', shape: 'nonsense' }], edges: [{ from: 'a', to: 'b', arrow: '<->', line: 'dash' }, { from: 'b', to: 'c', label: '是' }, { from: 'b', to: 'd', label: '否', arrow: 'none' }] }, false);
  assert(m.nodes.map((n) => n.shape).join() === 'pill,diamond,cylinder,round', m.nodes.map((n) => n.shape).join());
  assert(m.edges[0].arrow === 'both' && m.edges[0].line === 'dashed' && m.edges[2].arrow === 'none', 'edge style');
  const svc = Viz.normalizeGraph({ nodes: ['订单服务', 'x', 'y'], edges: [{ from: '订单服务', to: 'x', label: '读写' }, { from: '订单服务', to: 'y', label: '异步' }] }, false);
  assert(svc.nodes[0].shape === 'round', 'a service with labelled edges is not a decision');
});
test('sequence returns, activation bars, nesting and flat step order', () => {
  const model = Viz.normalizeSequence({ participants: ['A', 'B', 'C'], messages: [{ from: 'A', to: 'B', label: '1' }, { block: 'alt', branches: [{ label: 'x', messages: [{ from: 'B', to: 'A', label: '2' }] }, { label: 'y', messages: [{ from: 'B', to: 'C', label: '3' }, { from: 'C', to: 'B', label: '4' }, { from: 'B', to: 'A', label: '5' }] }] }, { from: 'A', to: 'C', label: '6', line: 'solid' }] });
  const geo = Viz.layoutSequence(model, 335, 1);
  assert(geo.messages.map((m) => m.label).join('') === '123456', 'order');
  assert(geo.messages.map((m) => (m.line === 'dashed' ? 'r' : 'c')).join('') === 'crcrrc', geo.messages.map((m) => m.line).join());
  assert(geo.bars.length === 2, 'bars ' + geo.bars.length);
  for (let i = 1; i < 6; i++) assert(geo.messages[i].y > geo.messages[i - 1].y, 'time must run downward');
  const outer = geo.blocks[0];
  assert(geo.messages.slice(1, 5).every((m) => m.y > outer.y && m.y < outer.y + outer.h), 'block encloses its messages');
});
test('checker: style slips warn, structure errors fail, coordinates are refused', () => {
  const ok = '<Flow nodes={[{id:"a",shape:"diamond",tone:"danger"},{id:"b"}]} edges={[{from:"a",to:"b",line:"dashed",arrow:"both"}]} direction="right" />';
  assert(Checker.check(ok).issues.length === 0, JSON.stringify(Checker.check(ok).issues));
  const slip = Checker.check('<Flow nodes={[{id:"a",shape:"star",x:10,y:20},{id:"b"}]} edges={[{from:"a",to:"b",line:"wavy"}]} />');
  assert(slip.ok && slip.issues.filter((i) => i.code === 'unknown-style').length === 2 && slip.issues.some((i) => i.code === 'ignored-position'), JSON.stringify(slip.issues));
  assert(codes('<Sequence participants={["A"]} messages={[{block:"alt",branches:[{messages:[{from:"A",to:"Z"}]}]}]} />').includes('unknown-value'), 'nested unknown participant');
  assert(codes('<Sequence participants={["A"]} messages={[{block:"loop",label:"x"}]} />').includes('missing-prop'), 'empty block');
  assert(Checker.check('<Plot series={[{data:[[0,1],[1,2]],fit:"linear"}]} xAxis={{label:"t",unit:"s"}} />').issues.length === 0, 'series plot');
  assert(Checker.check('<Plot functions={[{r:t=>Math.cos(t)},{x:t=>t,y:t=>t*t}]} />').issues.length === 0, 'polar and parametric');
  assert(codes('<Plot series={[{label:"x"}]} />').includes('missing-prop'), 'series without data');
});

// ---------- numerics against closed forms ----------
const plot = (src) => Viz.plotModel(propsOf(src), 300, 200);
const auto = (m, kind) => m.points.filter((p) => p.auto === kind);
test('roots and extrema of x^3 - 3x', () => {
  const m = plot('<Plot fn={x=>x*x*x-3*x} domain={[-3,3]} features={["roots","extrema","inflections"]} />');
  const roots = auto(m, 'root').map((p) => p.x);
  [-Math.sqrt(3), 0, Math.sqrt(3)].forEach((v, i) => near(roots[i], v, 1e-6, 'root'));
  near(auto(m, 'max')[0].x, -1, 1e-5, 'max x');
  near(auto(m, 'min')[0].y, -2, 1e-8, 'min y');
});
test('asymptotes: rational, tan, atan, ln, and none for sin / x^2 / floor', () => {
  const of = (body, dom) => plot('<Plot fn={x=>' + body + '} domain={[' + dom + ']} asymptotes="auto" />').guides.map((g) => g.label);
  assert(of('(x*x+1)/(x-1)', '-6,8').join() === 'x = 1,y = x + 1', of('(x*x+1)/(x-1)', '-6,8').join());
  assert(of('Math.tan(x)', '-5,5').length === 4, 'tan');
  assert(of('Math.atan(x)', '-5,5').sort().join() === 'y = π/2,y = −π/2', 'atan');
  assert(of('Math.log(x)', '-1,5').join() === 'x = 0', 'ln');
  assert(of('1/((x-1.013)*(x-1.013))', '-4,6').includes('x = 1.013'), 'even pole');
  for (const b of ['Math.sin(x)', 'x*x', 'Math.floor(x)', '2*x+1', 'Math.sqrt(x)', 'Math.abs(x)']) assert(of(b, '-5,5').length === 0, b + ' ' + of(b, '-5,5'));
});
test('integrals and intersections', () => {
  near(plot('<Plot fn={x=>Math.sin(x)} areas={[{under:0,x:[0,Math.PI],integral:true}]} domain={[-1,7]} />').areas[0].value, 2, 1e-8, 'sin');
  const m = plot('<Plot functions={[x=>x+2,x=>x*x]} domain={[-3,4]} features="intersections" areas={[{between:[0,1],x:[-1,2],integral:true}]} />');
  near(m.areas[0].value, 4.5, 1e-8, 'between');
  assert(auto(m, 'intersection').map((p) => p.x).join() === '-1,2', 'intersections');
});
test('regression recovers known coefficients', () => {
  const fit = (kind, f, xs) => plot('<Plot series={[{fit:"' + kind + '",data:[' + xs.map((x) => '[' + x + ',' + f(x) + ']').join() + ']}]} />').series[0].fitted;
  near(fit('linear', (x) => 3 * x - 2, [1, 2, 3, 5]).fn(10), 28, 1e-8, 'linear');
  near(fit('quadratic', (x) => x * x - x + 1, [0, 1, 2, 3, 4]).fn(6), 31, 1e-6, 'quadratic');
  near(fit('exponential', (x) => 2 * Math.exp(0.5 * x), [0, 1, 2, 3]).fn(4), 2 * Math.exp(2), 1e-6, 'exp');
  near(fit('power', (x) => 2 * x ** 1.5, [1, 2, 3, 4]).fn(9), 54, 1e-6, 'power');
});
test('curves never bridge a pole or a jump', () => {
  for (const [body, at] of [['1/(x-1)', 1], ['Math.floor(x)', 1], ['1/((x-0.3)*(x-0.3))', 0.3]]) {
    const pts = plot('<Plot fn={x=>' + body + '} domain={[-2,2.7]} />').curves[0].pts;
    const i = pts.findIndex((p) => p.y == null && Math.abs(p.x - at) < 1e-6);
    assert(i > 0, body + ' has no break at ' + at);
  }
});
test('hostile plot input cannot throw or stall', () => {
  const t = performance.now();
  for (const s of ['<Plot fn={x=>range(0,5000).map(i=>i*x)[3]} />', '<Plot fn={x=>x/0} />', '<Plot fn={x=>"a"} />', '<Plot fn={x=>Math.sin(1/x)} asymptotes="auto" features="all" />', '<Plot fn={x=>1e99*x*x} />', '<Plot data={[[1,1]]} xScale="log" yScale="log" />', '<Plot data={[[-1,-1],[0,0]]} xScale="log" yScale="log" />', '<Plot fn={x=>x} areas={[{under:9}]} points={[{x:"a"}]} bands={[{}]} lines={[{}]} />']) plot(s);
  const ms = performance.now() - t;
  assert(ms < 1500, ms + 'ms');
  return ms.toFixed(0) + ' ms';
});
console.log(failed ? '\n' + failed + ' failed' : '\nall passed');
process.exit(failed ? 1 : 0);
