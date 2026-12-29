#!/usr/bin/env node
/* RikkaUI offline simulator — headless verification (pure Node, no external dependencies).
 *
 * Usage:
 *   node tools/rikkaui-simulator/verify.mjs [--out report.json]
 *
 * Runs core parity self-tests + all manifest samples through the same parser / checker /
 * expression engine / surface / expansion code used by the browser simulator, validates
 * manifest expectations, determinism and coverage, and prints a machine-readable JSON report.
 * Exit code 0 = all green; 1 = failures.
 */
import { createRequire } from 'node:module';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const __dirname = path.dirname(fileURLToPath(import.meta.url));

require('./rikkaui-expr.js');
require('./rikkaui-parser.js');
require('./rikkaui-checker.js');
require('./rikkaui-surface.js');
for (const part of ['core', 'layered', 'tree', 'sequence', 'plot']) require('./viz-' + part + '.js');
require('./samples.js');

const NS = globalThis.RikkaSim;
const Expr = NS.Expr;
const Parser = NS.Parser;
const FormatDetector = NS.FormatDetector;
const Checker = NS.Checker;
const SurfaceMod = NS.Surface;
const DataBridge = NS.DataBridge;
const NumberRange = NS.NumberRange;
const Ordering = NS.Ordering;
const Diagrams = NS.Diagrams;
const Plot = NS.Plot;
const LayoutPlanner = NS.LayoutPlanner;
const Samples = NS.Samples;
const samples = Samples.samples;
const mockArtifacts = Samples.mockArtifacts;
const FIXED_DATE = new Date(2026, 11, 28, 7, 3, 0);

function assert(cond, message) {
  if (!cond) throw new Error(message || 'assertion failed');
}
function assertEq(a, b, message) {
  const sa = JSON.stringify(a);
  const sb = JSON.stringify(b);
  if (sa !== sb) throw new Error((message || 'assertEq') + ': expected ' + sb + ' got ' + sa);
}
function evalExpr(src, surface) {
  const s = surface || new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
  return s.evalExpr(Expr.parseExpression(src));
}

function runSelfTests() {
  const tests = [];
  function test(name, fn) {
    try {
      fn();
      tests.push({ name, pass: true });
    } catch (e) {
      tests.push({ name, pass: false, error: e && e.message ? e.message : String(e) });
    }
  }

  test('format detector separates declarative / legacy HTML / plain markdown', () => {
    assert(FormatDetector.isDeclarativeRikkaUi('<stepper value={1}/>'), 'stepper should be declarative');
    assert(FormatDetector.isDeclarativeRikkaUi('<button on:click={n++}>+</button>'), 'button handler declarative');
    assert(FormatDetector.isDeclarativeRikkaUi('结论：<badge>推荐</badge>'), 'badge marker');
    assert(FormatDetector.isDeclarativeRikkaUi('<title>月度汇总</title>'), 'title marker');
    assert(!FormatDetector.isDeclarativeRikkaUi('`<Card/>`'), 'inline code ignored');
    assert(!FormatDetector.isDeclarativeRikkaUi('In HTML, use <title> inside <head> and <link rel="stylesheet"> for CSS, or <svg> elements.'), 'plain technical text');
    assert(FormatDetector.isLegacyHtmlWidget('<div><button onclick="play()">Play</button><progress value="5"></progress></div>'), 'legacy html');
    assert(FormatDetector.isLegacyHtmlWidget('<figure>Old widget</figure>'), 'legacy figure');
    assert(!FormatDetector.isLegacyHtmlWidget('<Button>Click</Button>'), 'native Button not legacy');
    const legacyFence = '```rikka-ui\n<div class="w-card">Legacy</div>\n```';
    assert(!FormatDetector.isDeclarativeRikkaUi(legacyFence), 'legacy fence not declarative');
    const html = '<details><summary>Summary</summary><p>Data</p></details>';
    const mixed = Parser.parse('```rikka-ui\n<card>New</card>\n```\nExplanation\n```rikka-ui\n' + html + '\n```', false);
    assertEq(mixed.children.filter((x) => x.t === 'LegacyHtmlWidget').map((x) => x.html), [html], 'legacy fence embedded');
    assert(mixed.children.some((x) => x.t === 'Markdown' && x.text.includes('Explanation')), 'markdown preserved');
  });

  test('parser case tolerance, templates disambiguation, svg raw names, fenced unwrap', () => {
    const source = '<State n={1}/><Card><stepper bind:value={n}/><button on:click={n++}>+</BUTTON><progress value={n}/><Badge>ok</badge><metricrow label="n" value={n}/></card>';
    assert(Checker.check(source).ok, 'case tolerance should check ok: ' + JSON.stringify(Checker.check(source).issues));
    const nodes = Parser.parse(source, false).children.filter((x) => x.t === 'Element');
    assertEq(nodes.map((n) => n.name), ['state', 'card'], 'canonical root names');
    assertEq(nodes[1].children.filter((x) => x.t === 'Element').map((n) => n.name), ['Stepper', 'Button', 'Progress', 'badge', 'MetricRow'], 'canonical child names');
    const custom = Parser.parse('<Card/><define name="Card"><text>template</text></define><card/>', false);
    assertEq(custom.children.map((n) => n.name), ['Card', 'define', 'card'], 'template disambiguation after forward define');
    const svg = Parser.parse('<svg viewBox="0 0 10 10"><linearGradient id="g"/><Text/></svg>', false);
    const svgEl = svg.children.find((n) => n.t === 'Element');
    assertEq(svgEl.children.map((n) => n.name), ['linearGradient', 'Text'], 'svg preserves raw inner names');
    const wrapped = Parser.parse('```rikka-ui\n<card><title>OK</title></card>\n```', false);
    assertEq(wrapped.children.map((n) => n.name), ['card'], 'fence unwrap');
    const nullDoc = Parser.parse(null, false);
    assertEq(nullDoc.children.length, 0, 'null source');
  });

  test('parser latex spans, currency prefixes and partial streaming', () => {
    const formulas = ['$$\\frac{a}{b} = \\sqrt{x}$$', '$x^{n}$', '\\(\\sqrt{x}\\)', '\\[\\frac{1}{2}\\]'];
    for (const f of formulas) {
      const doc = Parser.parse('<card>' + f + ' {total}</card>', false);
      const children = doc.children[0].children;
      assertEq(children[0].t === 'Markdown' ? children[0].text.trim() : null, f, 'formula preserved: ' + f);
      assert(children.some((c) => c.t === 'ExprNode' && c.src === 'total'), 'expr after formula');
    }
    for (const streaming of [false, true]) {
      const nodes = Parser.parse('<text>${price}</text><text>${total}</text>', streaming).children;
      assertEq(nodes.map((n) => n.children.filter((c) => c.t === 'ExprNode').map((c) => c.src)), [['price'], ['total']], 'currency not swallowed streaming=' + streaming);
      const currency = Parser.parse('<state tax={2} /><text>Price is $19 and {tax} USD</text>', streaming);
      const textEl = currency.children.filter((n) => n.t === 'Element').find((n) => n.name === 'text');
      assert(textEl.children.some((c) => c.t === 'ExprNode'), 'streaming currency keeps trailing expr');
    }
    const partial = Parser.parse('$$\\frac{x}{', true);
    assertEq(partial.children[0].text, '$$\\frac{x}{', 'partial math preserved in streaming');
    const doc = Parser.parse('<MetricRow label="$\\frac{a}{b}$" value="$x^{10}$" sub="set $\\{1, 2, 3\\}$" />', false);
    const el = doc.children.find((n) => n.t === 'Element');
    const attrs = Object.fromEntries(el.attrs.map((a) => [a.name, a.value.k === 'static' ? a.value.value : null]));
    assertEq(attrs.label, '$\\frac{a}{b}$', 'latex attr label');
    assertEq(attrs.value, '$x^{10}$', 'latex attr value');
    assertEq(attrs.sub, 'set $\\{1, 2, 3\\}$', 'latex attr sub');
    const surface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
    const doc2 = Parser.parse('<state result={42} name="Widget" /><MetricRow label="$\\frac{a}{b}$ = {result}" value="Cost: $50 for {name}" />', false);
    surface.update(doc2);
    const mr = doc2.children.find((n) => n.t === 'Element' && n.name === 'MetricRow');
    const props2 = Object.fromEntries(mr.attrs.map((a) => [a.name, surface.evalAttr(a.value)]));
    assertEq(props2.label, '$\\frac{a}{b}$ = 42', 'mixed formula interpolation');
    assertEq(props2.value, 'Cost: $50 for Widget', 'currency + interpolation');
  });

  test('parser never throws on truncations, malformed nesting, blocked tags, artifact preservation', () => {
    const streamingPartial = '<state x={10} />\n<card><text>Value: {x * 2</text><MetricRow label="Unfini';
    const sDoc = Parser.parse(streamingPartial, true);
    assert(!sDoc.complete, 'streaming partial incomplete');
    const mixed = '<card><title>新卡片</title></card>\n<artifact id="art_42" />\n```rikka-ui\n<div class="w-card">Legacy</div>\n```';
    const mDoc = Parser.parse(mixed, false);
    assert(mDoc.children.some((n) => n.t === 'ArtifactRef' && n.id === 'art_42'), 'artifact ref');
    assert(mDoc.children.some((n) => n.t === 'LegacyHtmlWidget'), 'legacy widget preserved');
    const artDoc = Parser.parse('<artifact id="a">Important prose in between<artifact id="b" /></artifact>', false);
    assert(artDoc.children.some((n) => n.t === 'Markdown' && n.text.includes('Important prose')), 'unclosed artifact keeps prose');
    const blocked = Parser.parse('<card><script>alert(1)</script><text>ok</text></card>', false);
    assert(blocked.diagnostics.some((d) => d.code === 'blocked-tag'), 'blocked-tag diagnostic');
    assert(blocked.children[0].children.every((n) => n.name !== 'script'), 'script removed');
  });

  test('checker valid/invalid semantics (html/style/cycle/segmented/diagram/plot/media)', () => {
    const valid = '<state unit="C" /><derive t={unit === "C" ? 20 : 68} /><card padding={3}><Segmented options={[{ value: "C", label: "°C" }, { value: "F", label: "°F" }]} bind:value={unit} block /><MetricRow label="温度" value="{t}°" icon="thermometer" /></card>';
    assert(Checker.check(valid).ok, 'valid base check: ' + JSON.stringify(Checker.check(valid).issues));
    assert(Checker.check('<div class="box"><span>raw</span></div>').issues.some((i) => i.code === 'blocked-html'), 'blocked-html');
    assert(Checker.check('<svg viewBox="0 0 100 100"><style>rect{fill:red}</style><rect width="10" height="10" /></svg>').issues.some((i) => i.code === 'blocked-style'), 'svg blocked-style');
    assert(Checker.check('<derive a={b + 1} b={a + 1} /><text>{a}</text>').issues.some((i) => i.message.includes('circular dependency')), 'cycle');
    assert(Checker.check('<state unit="K" /><Segmented options={[{ value: "C", label: "°C" }, { value: "F", label: "°F" }]} bind:value={unit} />').issues.some((i) => i.code === 'unknown-value'), 'segmented mismatch');
    const badUrl = Checker.check('<state x="alert(1)" /><card><link href="javascript:{x}">Bad</link><link xlink:href="data:text/html,<script>1</script>">Bad2</link></card>');
    assertEq(badUrl.issues.filter((i) => i.code === 'blocked-url').length, 2, 'dynamic template & static URL blocked');
    const invalidList = [
      '<Flow nodes={[]}/>', '<Flow nodes="x"/>', '<Flow nodes={[{label:"no-id"}]}/>',
      '<Flow nodes={["a"]} edges={[{from:"a",to:"b"}]}/>', '<Tree nodes={[{id:"a",parent:"missing"}]}/>',
      '<Sequence participants={["A"]} messages={[]}/>', '<Sequence participants={["A"]} messages={[{from:"A",to:"B"}]}/>',
      '<Plot fn={42}/>', '<Plot fn={x => x++}/>', '<Plot functions={[x => n++, x => x * 2]}/>',
      '<Plot functions={[x => { n = 1; return x }]}/>', '<Plot functions={[x => [1, 2].push(x)]}/>',
      '<Plot functions={[]}/>', '<Plot functions={[{label:"x"}]}/>', '<Plot functions={[1,2,3,4,5]}/>',
      '<Plot data={[]}/>', '<Plot data={[["x", 1]]} fn={x => x}/>', '<Plot domain="[-1,1]" fn={x => x}/>',
      '<Plot fn={x => x}>caption</Plot>', '<SearchImage query="   "/>', '<Media src=""/>', '<Media ref=""/>', '<image src=""/>',
    ];
    for (const source of invalidList) {
      const res = Checker.check(source);
      assert(!res.ok, 'expected checker failure: ' + source + ' -> ' + JSON.stringify(res.issues));
    }
    const validList = [
      '<Flow nodes={["a","b"]} edges={[{from:"a",to:"b"}]}/>',
      '<Tree nodes={[{id:"a"},{id:"b",parent:"a"}]}/>',
      '<Sequence participants={["A","B"]} messages={[{from:"A",to:"B",label:"req"}]}/>',
      '<Plot fn={x => Math.sin(x)} domain={[-6,6]}/>', '<Plot functions={[x => x]}/>',
      '<Plot functions={[x => { let y = x * 2; return y + 1 }]}/>', '<Plot fn={x => ({push: v => v}).push(x)}/>',
      '<Plot functions={[{label:"Square",fn:x=>x*x},{label:"Line",fn:x=>x}]} data={[[0,0],[1,1]]}/>',
      '<Plot data={[{x:0,y:0},{x:1,y:1}]} range={[-1,2]}/>', '<plot domain={[-1,1]} fn={x => x}/>',
      '<Media ref="img_abc" layout="auto"/>', '<SearchImage query="Eiffel Tower" kind="landmark"/>',
    ];
    for (const source of validList) {
      const res = Checker.check(source);
      assert(res.ok, 'expected valid markup: ' + source + ' -> ' + JSON.stringify(res.issues));
    }
    const eachEmpty = Checker.check('<Flow nodes={["a"]}>{#each items as item}{:else}<text>empty</text>{/each}</Flow>');
    assert(eachEmpty.issues.some((i) => i.code === 'unexpected-children'), 'each empty meaningful children');
    const collision = Checker.check('<query source="clock" into="now"/><query artifact="art_1" into="now"/><text>{now.time}</text>');
    assert(collision.ok && collision.issues.some((i) => i.code === 'duplicate-name' && i.severity === 'warning'), 'clock collision warning only');
    const tooManyClocks = Array.from({ length: 9 }, (_, i) => '<query source="clock" into="c' + (i + 1) + '"/>').join('') + '<text>{c1.time}</text>';
    assert(!Checker.check(tooManyClocks).ok, 'at most 8 clocks');
    assert(!Checker.check('<query source="clock" into="bad name"/><text>x</text>').ok, 'bad clock identifier');
    assert(!Checker.check('<query source="clock" into="now" refresh="frame"/><text>{now.time}</text>').ok, 'bad clock refresh');
  });

  test('expression engine arithmetic, methods, builtins, sandbox, limits', () => {
    const surface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
    const doc = Parser.parse('<state servings={4} items={[1,2,3]} a={null} b={0} c={3} p={2} pairs={[[10,20]]} />', false);
    surface.update(doc);
    assertEq(evalExpr('round(servings * 75)', surface), 300, 'round derive');
    assertEq(evalExpr('sum(items.map((x) => x * 10))', surface), 60, 'map sum');
    assertEq(evalExpr('percent(0.65)', surface), '65%', 'percent default');
    assertEq(evalExpr('percent(0.654, 1)', surface), '65.4%', 'percent 1 digit');
    assertEq(evalExpr('percent(1.25)', surface), '125%', 'percent > 1');
    assertEq(evalExpr('parseInt("3.5")', surface), 3, 'parseInt 3.5');
    assertEq(evalExpr('parseInt("42px")', surface), 42, 'parseInt 42px');
    assertEq(evalExpr('parseInt("-0x10")', surface), -16, 'parseInt hex');
    assert(Number.isNaN(evalExpr('parseInt("abc")', surface)), 'parseInt NaN');
    surface.runHandler(Expr.parseProgram('a ??= 7; b ||= 9; c &&= 5; p **= 3'), surface.rootScope);
    assertEq(surface.get('a'), 7, '??=');
    assertEq(surface.get('b'), 9, '||=');
    assertEq(surface.get('c'), 5, '&&=');
    assertEq(surface.get('p'), 8, '**=');
    surface.runHandler(Expr.parseProgram('a ??= 99'), surface.rootScope);
    assertEq(surface.get('a'), 7, '??= short circuit');
    assertEq(evalExpr('({}).constructor', surface), null, 'forbidden key');
    assertEq(evalExpr('displayCheck', surface) ?? null, null, 'undefined identifier null');
    assertEq(Expr.displayValue(NaN), null, 'NaN hidden');
    assertEq(Expr.displayValue(Infinity), null, 'Infinity hidden');
    assertEq(Expr.displayValue(42), '42', 'display 42');
    assertEq(evalExpr('clamp(150, 0, 100)', surface), 100, 'clamp');
    assertEq(evalExpr('lerp(0, 100, 0.25)', surface), 25, 'lerp');
    assertEq(evalExpr('range(1, 5)', surface), [1, 2, 3, 4], 'range');
    assertEq(evalExpr('sortBy([3,1,"2",10,null,false,true,2])', surface), [null, false, true, 1, 2, 3, 10, '2'], 'sortBy total order');
    assertEq(evalExpr('[3,1,2].sort((a,b) => a-b)', surface), [1, 2, 3], 'sort comparator');
    assertEq(evalExpr('unique([1,2,2,3])', surface), [1, 2, 3], 'unique');
    assertEq(evalExpr('toggle([1,2], 3)', surface), [1, 2, 3], 'toggle add');
    assertEq(evalExpr('without([1,2,3], 2)', surface), [1, 3], 'without');
    assertEq(evalExpr('`Hi ${1 + 1}`', surface), 'Hi 2', 'template string');
    assertEq(evalExpr('"a".replace("a", "b")', surface), 'b', 'string replace');
    // Recursion protection
    const recSurface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
    recSurface.update(Parser.parse('<derive f={(n) => f(n + 1)} />', false));
    assertEq(recSurface.evalExpr(Expr.parseExpression('f(1)'), recSurface.rootScope), null, 'recursion returns null');
    // Destructured each alias two-way bind
    const aliasSurface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
    const aliasDoc = Parser.parse('<state items={[{ title: "T1", done: false }]} pairs={[[10,20]]} />{#each items as { title, done }}<Toggle label={title} bind:checked={done} />{/each}{#each pairs as [x, y]}<Stepper label="X" bind:value={x} />{/each}', false);
    aliasSurface.update(aliasDoc);
    const expanded = new NS.Surface.RikkaUiExpansion(aliasSurface).expand(aliasDoc.children);
    const toggles = [];
    const steppers = [];
    (function collect(nodes, scope) {
      for (const n of nodes) {
        if (n.t === 'Scoped') collect(n.children, n.scope);
        else if (n.t === 'Element') {
          if (n.name === 'Toggle') toggles.push([n, scope]);
          if (n.name === 'Stepper') steppers.push([n, scope]);
          collect(n.children, scope);
        }
      }
    })(expanded, aliasSurface.rootScope);
    assertEq(toggles.length, 1, 'one toggle');
    aliasSurface.writeBinding(toggles[0][0].attrs.find((a) => a.name === 'bind:checked').value.expr, true, toggles[0][1]);
    assertEq(aliasSurface.get('items')[0].done, true, 'object destructure alias bind');
    aliasSurface.writeBinding(steppers[0][0].attrs.find((a) => a.name === 'bind:value').value.expr, 99, steppers[0][1]);
    assertEq(aliasSurface.get('pairs')[0][0], 99, 'array destructure alias bind');
  });

  test('ordering total preorder, stable sorts, fallback safety', () => {
    const pool = [null, false, true, -Infinity, -1e308, -1.5, -Number.MIN_VALUE, -0, 0, Number.MIN_VALUE, 1, 2, 10, 1e21, Infinity, NaN, '', '0', '2', '10', '2.5', '1,000', '中文', [], [1], ['1'], {}, { a: 1 }, { a: '1' }];
    for (const a of pool) assertEq(Ordering.compare(a, a), 0, 'reflexive');
    for (const a of pool) for (const b of pool) {
      const ab = Ordering.compare(a, b);
      const ba = Ordering.compare(b, a);
      assert(ab >= -1 && ab <= 1, 'normalized');
      assertEq(Math.sign(ab), -Math.sign(ba), 'antisymmetric');
    }
    assertEq(Ordering.compare(null, false), -1, 'rank null<bool');
    assertEq(Ordering.compare(true, 0), -1, 'rank bool<number');
    assertEq(Ordering.compare(10, '0'), -1, 'rank number<string');
    assert(Ordering.compare('10', '2') < 0, 'string lexical');
    assertEq(Ordering.compare(-0, 0), 0, '-0==0');
    assertEq(Ordering.compare(NaN, NaN), 0, 'NaN equal NaN');
    assert(Ordering.compare(Infinity, NaN) < 0, 'Infinity<NaN');
    const values = [3, 1, 2, 2];
    assertEq(Ordering.sortedByKey(values, false, () => { throw new Error('selector'); }), values, 'selector failure fallback');
    assertEq(Ordering.sortedWithSafely(values, () => { throw new Error('cmp'); }), values, 'comparator failure fallback');
    assertEq(Ordering.sortedWithSafely(values, () => 1), values, 'non-monotonic comparator fallback');
    assertEq(Ordering.sortedWithSafely(values, (a, b) => a - b), [1, 2, 2, 3], 'comparator sort');
    const rows = [{ v: 2, id: 0 }, { id: 1 }, { v: null, id: 2 }, { v: '2', id: 3 }, { id: 4 }];
    assertEq(Ordering.sortedByKey(rows, false, (r) => r.v).map((r) => r.id), [1, 2, 4, 0, 3], 'table stable asc');
    assertEq(Ordering.sortedByKey(rows, true, (r) => r.v).map((r) => r.id), [3, 0, 1, 2, 4], 'table stable desc');
  });

  test('numeric range / stepper / slider / gauge edge invariants', () => {
    const normal = NumberRange.RikkaNumberRange.of(0, 100, 1);
    assertEq(normal.fraction(50), 0.5, 'fraction 0.5');
    assertEq(normal.valueAt(0.25), 25, 'valueAt');
    const reversed = NumberRange.RikkaNumberRange.of(10, 5, 1);
    assertEq([reversed.min, reversed.max], [10, 11], 'reversed extend');
    const point = NumberRange.RikkaNumberRange.of(5, 5, 1);
    assertEq(point.fraction(5), 0, 'point fraction finite');
    assertEq(point.valueAt(0.5), 5, 'point valueAt');
    const nonFinite = NumberRange.RikkaNumberRange.of(NaN, NaN, 1);
    assert(Number.isFinite(nonFinite.min) && Number.isFinite(nonFinite.max) && nonFinite.min <= nonFinite.max, 'nonfinite finite bounds');
    const huge = NumberRange.RikkaNumberRange.of(-1e308, 1e308, 1);
    assertEq(huge.fraction(0), 0.5, 'huge span midpoint');
    assert(Number.isFinite(huge.valueAt(0.5)), 'huge valueAt finite');
    const extreme = NumberRange.resolveRikkaSliderModel({ value: 0, min: -1e308, max: 1e308, step: 1 });
    assertEq(extreme.fraction, 0.5, 'extreme slider fraction');
    assertEq(extreme.steps, 0, 'extreme slider steps');
    const revStepper = NumberRange.resolveRikkaStepperModel({ value: 1, min: 10, max: 5 });
    assertEq([revStepper.range.min, revStepper.range.max, revStepper.current], [10, 11, 10], 'reversed stepper');
    assert(revStepper.canIncrease && !revStepper.canDecrease, 'stepper direction');
    const defaultMax = NumberRange.resolveRikkaStepperModel({ value: 150, min: 100 });
    assertEq([defaultMax.range.min, defaultMax.range.max, defaultMax.current], [100, 101, 101], 'default max conflict');
    const invalidSteps = [0, -1, NaN, Infinity, -Infinity, 'abc'];
    for (const rawStep of invalidSteps) {
      const m = NumberRange.resolveRikkaStepperModel({ value: 1, min: 0, max: 10, step: rawStep });
      assertEq(m.step, 1, 'invalid step -> 1');
    }
    const decimalMax = NumberRange.resolveRikkaStepperModel({ value: 10, min: 0, max: 10.5, step: 1 });
    assertEq(decimalMax.resolveWrite(11), 10.5, 'rounded write clamp');
    const tiny = NumberRange.resolveRikkaStepperModel({ value: 1e12, min: 0, max: 2e12, step: 0.000001 });
    assert(!tiny.canIncrease && !tiny.canDecrease, 'tiny step stable');
    const gauge = NumberRange.resolveRikkaGaugeModel({ value: 50, min: 10, max: 5 });
    assertEq([gauge.range.min, gauge.range.max, gauge.fraction], [10, 110, 0.4], 'gauge reversed');
    const gaugePoint = NumberRange.resolveRikkaGaugeModel({ value: 10, min: 10, max: 10 });
    assertEq(gaugePoint.fraction, 0, 'gauge point finite');
    const nanSlider = NumberRange.resolveRikkaSliderModel({ value: NaN, min: 0, max: 100, step: -1 });
    assertEq([nanSlider.current, nanSlider.step, nanSlider.steps], [0, 1, 99], 'nan slider fallback');
  });

  test('checker numeric diagnostics, duplicate attrs last-write-wins', () => {
    const reversedStepper = Checker.check('<Stepper value={1} min={10} max={5} />');
    assert(!reversedStepper.ok && reversedStepper.issues.some((i) => i.code === 'invalid-range' && i.severity === 'error'), 'reversed stepper error');
    assert(Checker.REPAIR_FATAL_CODES.has('invalid-range'), 'repair fatal invalid-range');
    const defaultMax = Checker.check('<Stepper value={150} min={100} />');
    assert(!defaultMax.ok && defaultMax.issues.some((i) => i.code === 'invalid-range'), 'default max conflict');
    assert(Checker.check('<Stepper value={1} min={0} max={10} />').ok, 'valid stepper');
    const dynamic = Checker.check('<state lo={10} hi={5} v={1}/><Stepper value={v} min={lo} max={hi} />');
    assert(dynamic.ok && !dynamic.issues.some((i) => i.code === 'invalid-range'), 'dynamic bounds skip');
    assert(Checker.check('<Stepper value={-5} min="-10" max="-5" />').ok, 'quoted negative bounds');
    assert(Checker.check('<Stepper value={-5} />').ok, 'negative inherit min');
    for (const src of ['<Stepper value={1} min={0} max={10} step={0} />', '<Slider value={5} min={0} max={10} step={-1} />', '<Stepper value={1} min={0} max={10} step="NaN" />']) {
      const r = Checker.check(src);
      assert(r.ok && r.issues.some((i) => i.code === 'invalid-step' && i.severity === 'warning'), 'step warning: ' + src);
    }
    const outOfRange = Checker.check('<Stepper value={150} min={0} max={100} />');
    assert(outOfRange.ok && outOfRange.issues.some((i) => i.code === 'value-out-of-range' && i.severity === 'warning'), 'out of range warning');
    assert(Checker.check('<state v={-10}/><Stepper bind:value={v} max={-5} />').ok, 'bound negative inherit');
    assert(Checker.check('<state v={-10}/><Stepper bind:value={v} min={10} max={5} />').issues.some((i) => i.code === 'invalid-range'), 'bound reversed');
    assert(Checker.check('<Stepper value={1} min={10} min={0} max={5} />').ok, 'duplicate min last wins');
    assert(!Checker.check('<Stepper value={1} min={0} min={10} max={5} />').ok, 'duplicate min invalid last');
    assert(Checker.check('<Stepper value={150} value={1} min={0} max={10} />').ok, 'duplicate value last valid');
    assert(Checker.check('<Stepper value={1} min={0} max={10} step={0} step={1} />').ok, 'duplicate step last valid');
    assert(Checker.check('<state v={-10}/><Stepper bind:value={v} value={-10} max={-5} />').ok, 'later static value overrides bind');
    assert(Checker.check('<state v={-10}/><Stepper value={-10} bind:value={v} max={-5} />').ok, 'later bind makes value dynamic');
  });

  test('data bridge CSV/TSV/JSON parsing, CSV export BOM, persist quota, intents', () => {
    const csv = 'region,month,rev,note\nAPAC,2026-01,120.5,"Growth, strong"\nEMEA,2026-01,95,"Steady ""Q1"""';
    const rows = DataBridge.parseArtifactPayload(csv, 'csv');
    assertEq(rows.length, 2, 'csv rows');
    assertEq(rows[0], { region: 'APAC', month: '2026-01', rev: 120.5, note: 'Growth, strong' }, 'csv row0');
    assertEq(rows[1].note, 'Steady "Q1"', 'csv escaped quotes');
    const json = DataBridge.parseArtifactPayload('[{"k":"a","v":42,"ok":true}]', 'auto');
    assertEq(json, [{ k: 'a', v: 42, ok: true }], 'json parse');
    const exported = DataBridge.toCsv(rows, [['region', '地区'], ['note', '备注']]);
    assert(exported.startsWith('\uFEFF'), 'csv BOM');
    assert(exported.includes('"Growth, strong"') && exported.includes('"Steady ""Q1"""'), 'csv escaping');
    const small = { count: 5, entries: [{ mood: 'happy' }] };
    const encoded = DataBridge.encodeStateMap(small);
    assert(encoded != null, 'encode small');
    assertEq(DataBridge.decodeStateMap(encoded), small, 'roundtrip state');
    assertEq(DataBridge.encodeStateMap({ blob: 'x'.repeat(DataBridge.MAX_PERSIST_BYTES + 1024) }), null, '64KB quota');
    assertEq(DataBridge.encodeReplyData({ a: '字'.repeat(25000) }), null, 'reply data quota');
    assertEq(DataBridge.encodeReplyData({ count: 3, options: ['a', true] }), '{"count":3,"options":["a",true]}', 'reply data encode');
    assertEq(DataBridge.sanitizePersistKey('日记'), '日记', 'unicode persist key');
    assertEq(DataBridge.sanitizePersistKey('a\u0000b'), null, 'control char persist key');
    assertEq(DataBridge.parseIntent('timer', { seconds: 2700, title: '醒发' }).seconds, 2700, 'intent timer');
    assertEq(DataBridge.parseIntent('timer', { seconds: 0 }), null, 'intent timer invalid');
    assertEq(DataBridge.parseIntent('map', { lat: 91, lng: 0, query: '' }), null, 'intent map bounds');
    assertEq(DataBridge.parseIntent('share', { text: ' hi ' }).text, 'hi', 'intent share');
    assertEq(DataBridge.parseIntent('calendar', { title: '' }), null, 'intent calendar title');
  });

  test('media layout guards', () => {
    assert(DataBridge.mediaSideBySide(320, 1, 0.65, 'auto'), 'side by aspect');
    assert(!DataBridge.mediaSideBySide(320, 1.5, 0.65, 'auto'), 'font scale stacks');
    assert(!DataBridge.mediaSideBySide(400, 1, 1.7, 'auto'), 'wide aspect needs 600');
    assert(DataBridge.mediaSideBySide(640, 1, 1.7, 'auto'), '640 wide side');
    assert(!DataBridge.mediaSideBySide(640, 1, 0.6, 'stack'), 'stack override');
    assert(!DataBridge.mediaSideBySide(NaN, 1, 1, 'side'), 'NaN width');
    assert(!DataBridge.mediaSideBySide(320, 1, NaN, 'auto'), 'NaN aspect');
    assert(Checker.isBlockedUrl('javascript:alert(1)'), 'blocked javascript');
    assert(Checker.isBlockedUrl('Data:text/html;base64,xx'), 'blocked data html');
    assert(Checker.isBlockedUrl('data:image/svg+xml,<svg/>'), 'blocked svg data');
    assert(!Checker.isBlockedUrl('https://example.com'), 'https allowed');
    assertEq(DataBridge.normalizeExternalUrl('ftp://example.com'), '', 'only http/https');
  });

  test('diagram / sequence / plot models', () => {
    const edge = (a, b) => ({ from: a, to: b });
    const edges = [edge('a', 'b'), edge('a', 'c'), edge('b', 'd'), edge('c', 'd')];
    const graph = new Diagrams.FlowDiagram(['a', 'b', 'c', 'd', 'd'], edges.concat([edge('a', 'missing')]));
    assertEq(graph.layers(2), [['a'], ['b', 'c'], ['d']], 'layers retain joins');
    assertEq(graph.layers(1), null, 'layers max columns fails');
    assertEq(graph.incoming.get('d').length, 2, 'incoming join');
    const cycle = new Diagrams.FlowDiagram(Array.from(graph.nodes.keys()), edges.concat([edge('d', 'a')]));
    assertEq(cycle.layers(4), null, 'cycle fails layers');
    assertEq(new Set(cycle.order).size, 4, 'outline terminates cycle');
    assertEq(Array.from(cycle.ancestors('d')).sort(), ['a', 'b'], 'ancestors cycle');
    const tree = new Diagrams.FlowDiagram([{ id: 'leaf', parent: 'root' }, 'root'], null);
    assertEq(tree.order, ['root', 'leaf'], 'parent-derived edges');
    assertEq(Diagrams.diagramNodes(Array.from({ length: 501 }, (_, i) => i)).length, 64, 'nodes cap 64');
    assertEq(Diagrams.diagramEdges(Array.from({ length: 200 }, () => edge('x', 'x')), new Set(['x'])).length, 128, 'edges cap 128');
    const actors = Array.from({ length: 201 }, (_, i) => 'a' + i);
    const messages = Array.from({ length: 301 }, (_, i) => ({ from: 'a' + (i % 64), to: 'a' + ((i + 1) % 64), label: 'm' + i }));
    const seq = Diagrams.buildSequence(actors, messages);
    assertEq(seq.actors.length, 64, 'sequence actor cap');
    assertEq(seq.messages.length, 128, 'sequence message cap');
    assertEq(seq.laneIndices.get('a0'), 0, 'lane index');
    assertEq(Diagrams.buildSequence(['A'], [{ from: 'A', to: 'B' }, { from: 'A', to: 'A' }]).messages.length, 1, 'dangling message filtered');
    assertEq(Plot.buildPlot({}) ? true : false, false, 'empty plot null');
    assertEq(Plot.buildPlot({ data: [[NaN, 1], [1, Infinity]] }), null, 'nonfinite plot null');
    const capped = Plot.buildPlot({ data: Array.from({ length: 1201 }, (_, i) => [i, i]) });
    assertEq(capped.lines[0].points.length, 1024, 'plot data cap 1024');
    const range = new Plot.PlotRange(0, 0);
    assert(Number.isFinite(range.fraction(NaN)) && Number.isFinite(range.value(NaN)), 'zero range finite');
    const hugeRange = new Plot.PlotRange(-1e100, 1e100);
    assert(Number.isFinite(hugeRange.fraction(1e100)) && Number.isFinite(hugeRange.value(1)), 'huge range finite');
    const surface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
    surface.update(Parser.parse('<state n={2} />', false));
    const nodeOf = (src) => Parser.parse(src, false).children.find((n) => n.t === 'Element');
    const propsOf = (src) => {
      const node = nodeOf(src);
      return Object.fromEntries(node.attrs.map((a) => [a.name, surface.evalAttr(a.value)]));
    };
    const plotPoints = Plot.buildPlot(propsOf('<Plot data={[[10,3],[0,0],[1,null]]} />'));
    assert(Math.abs(plotPoints.x.fraction(1) - 0.1) < 1e-4, 'plot numeric x spacing');
    assertEq(plotPoints.lines[0].points[1].y, null, 'null y break');
    const fnPlot = Plot.buildPlot(propsOf('<Plot functions={[{fn:x=>1/x},{fn:x=>1/(x-.01)},{fn:x=>n*x}]} domain={[-1,1]} />'));
    assertEq(fnPlot.lines.length, 3, 'three function lines');
    assert(fnPlot.lines[0].points.some((p) => p.x === 0 && p.y === null), 'pole at zero breaks');
    assert(fnPlot.lines[1].points.some((p) => p.y === null), 'pole near zero breaks');
    assertEq(fnPlot.lines[2].points[fnPlot.lines[2].points.length - 1].y, 2, 'closure state');
    assertEq(Plot.buildPlot(propsOf('<Plot fn={x => n++} />')), null, 'impure plot fn rejected');
    assertEq(surface.get('n'), 2, 'impure plot did not mutate');
    assertEq(Plot.buildPlot({ fn: Expr.makeCallable(() => { throw new Error('unsafe'); }) }), null, 'safe callable rejected');
    const plotArrow = surface.evalExpr(Expr.parseExpression('x => n * x'));
    const firstKey = JSON.stringify(Expr.plotKeyValue(plotArrow));
    surface.set('tick', 1);
    const afterUnrelated = surface.evalExpr(Expr.parseExpression('x => n * x'));
    assertEq(JSON.stringify(Expr.plotKeyValue(afterUnrelated)), firstKey, 'unrelated state does not change arrow key');
    surface.set('n', 3);
    assert(JSON.stringify(Expr.plotKeyValue(surface.evalExpr(Expr.parseExpression('x => n * x')))) !== firstKey, 'dependency changes arrow key');
  });

  test('surface state, streaming preservation, persistence, actions security, timers/queries/clocks', () => {
    const surface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
    const localDoc = Parser.parse('Intro\n<state n={99}/>\n<define name="Counter"><state scope="local" n={2}/><Stepper bind:value={n}/></define>\n<card><state scope="local" n={1}/><Stepper bind:value={n}/></card>\n<card><state scope="local" n={3}/><Stepper bind:value={n}/></card>\n<Counter/><Counter/>', false);
    surface.update(localDoc);
    function scopes() {
      return new NS.Surface.RikkaUiExpansion(surface).expand(localDoc.children)
        .filter((n) => n.t === 'Scoped').map((n) => n.scope);
    }
    const ident = Expr.parseExpression('n');
    const values = () => scopes().map((sc) => surface.evalExpr(ident, sc));
    assertEq(values(), [1, 3, 2, 2], 'local scopes independent');
    surface.writeBinding(ident, 7, scopes()[0]);
    surface.runHandler(Expr.parseProgram('n++'), scopes()[3]);
    assertEq(values(), [7, 3, 2, 3], 'local writes');
    surface.runHandler(Expr.parseProgram('reset()'), scopes()[0]);
    assertEq(values(), [1, 3, 2, 3], 'local reset');
    assertEq(surface.get('n'), 99, 'global state isolated');

    const writes = {};
    const persistSurface = new NS.Surface.RikkaUiSurface({
      fixedDate: FIXED_DATE,
      onSavePersisted: (k, v) => { writes[k.name] = v; },
    });
    persistSurface.update(Parser.parse('<state scope="segment" persist="study" own={1}/><state scope="conversation" persist="study" score={0} unit="C"/>', false));
    const keys = persistSurface.persistKeys;
    assertEq(keys.length, 2, 'two persist scopes');
    const own = keys.find((k) => !k.shared);
    const shared = keys.find((k) => k.shared);
    persistSurface.restorePersisted(shared, { score: 5, own: 9 });
    assertEq(persistSurface.get('own'), 1, 'shared restore ignores unowned field');
    assertEq(persistSurface.get('score'), 5, 'shared restore score');
    persistSurface.set('score', 6);
    assertEq(writes.study, { score: 6 }, 'persist writes changed fields only');

    const replySurface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
    replySurface.update(Parser.parse('<state n={3} secret="private"/>', false));
    const action = Expr.parseProgram('reply("Review", {data: {count: n, options: ["a", true]}, immediate: true})');
    replySurface.runHandler(action, replySurface.rootScope, null, 'TIMER_SYSTEM');
    assertEq(replySurface.events.filter((e) => e.type === 'reply' || e.type === 'replyData').length, 0, 'timer cannot reply');
    replySurface.runHandler(action, replySurface.rootScope, null, 'USER_BUTTON');
    const dataDraft = replySurface.events.find((e) => e.type === 'replyData');
    assert(dataDraft && dataDraft.detail.data === '{"count":3,"options":["a",true]}', 'reply data draft');
    replySurface.runHandler(Expr.parseProgram('reply("bad", {data: 1, immediate: true})'), replySurface.rootScope, null, 'USER_BUTTON');
    assert(replySurface.events.some((e) => e.type === 'invalidData'), 'invalid reply data flagged');
    replySurface.runHandler(Expr.parseProgram('intent("timer", {seconds: 2700, title: "醒发"})'), replySurface.rootScope, null, 'USER_BUTTON');
    assert(replySurface.events.some((e) => e.type === 'intent'), 'intent action recorded');
    replySurface.runHandler(Expr.parseProgram('copy("text"); toast("notice"); exportCard("png"); n += 1'), replySurface.rootScope, null, 'TIMER_SYSTEM');
    assertEq(replySurface.events.filter((e) => ['copy', 'toast', 'exportCard'].includes(e.type)).length, 0, 'timer blocks copy/toast/export');
    assertEq(replySurface.get('n'), 4, 'timer can mutate state');

    const streamSurface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
    const chunk1 = '<state speed={120} /><derive doubled={speed * 2} /><card><text>Speed: {speed}</text>';
    streamSurface.update(Parser.parse(chunk1, true));
    assertEq(streamSurface.get('doubled'), 240, 'stream derive');
    streamSurface.writeBinding(Expr.parseExpression('speed'), 300);
    assertEq(streamSurface.get('doubled'), 600, 'stream write');
    streamSurface.update(Parser.parse('<state speed={120} /><derive doubled={speed * 2} /><card><text>Speed: {speed}</text><MetricRow label="Doubled" value="{doubled}" /></card>', false));
    assertEq(streamSurface.get('speed'), 300, 'streaming does not reset user state');
    assertEq(streamSurface.get('doubled'), 600, 'stream derive preserved');

    const timerSurface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
    const timerDoc = Parser.parse('<state stamp={null}/><query source="clock" into="now" refresh="second"/><query source="clock" into="minute"/><timer interval={250} running={true} maxTicks={100} on:tick={stamp = tool("get_time_info")} /><text>{now.time} {minute.time}</text>', false);
    timerSurface.update(timerDoc);
    timerSurface.refreshClocks(FIXED_DATE);
    assertEq(timerSurface.get('now').time, '07:03:00', 'clock seconds');
    assertEq(timerSurface.get('minute').time, '07:03', 'clock minute');
    timerSurface.runHandler(Expr.parseProgram('now.time = "bad"'), timerSurface.rootScope, null, 'USER_BUTTON');
    assertEq(timerSurface.get('now').time, '07:03:00', 'clock read-only');
    assertEq(timerSurface.timers.length, 1, 'timer collected');
    timerSurface.runHandler(timerSurface.timers[0].onTickExpr, timerSurface.rootScope, null, 'TIMER_SYSTEM');
    assertEq(timerSurface.get('stamp'), null, 'timer tool blocked');
    timerSurface.runHandler(Expr.parseProgram('stamp = tool("get_time_info")'), timerSurface.rootScope, null, 'USER_GESTURE');
    assertEq(timerSurface.get('stamp'), null, 'gesture tool blocked');
    timerSurface.update(Parser.parse('<state stamp={null}/><query source="clock" into="now" refresh="second"/><query source="clock" into="minute"/><timer interval={250} running={true} maxTicks={100} on:tick={stamp = tool("get_time_info")} /><text>{now.time} {minute.time}</text>', true));
    timerSurface.runHandler(Expr.parseProgram('stamp = tool("get_time_info")'), timerSurface.rootScope, null, 'USER_BUTTON');
    assertEq(timerSurface.get('stamp'), null, 'streaming blocks tool');
    timerSurface.update(timerDoc);
    timerSurface.runHandler(Expr.parseProgram('stamp = tool("get_time_info")'), timerSurface.rootScope, null, 'USER_BUTTON');
    assert(timerSurface.get('stamp') && typeof timerSurface.get('stamp').timestamp_ms === 'number', 'completed button tool');
  });

  test('expansion budget, depth, template slot scopes', () => {
    function expand(text) {
      const doc = Parser.parse(text, false);
      const surface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
      surface.update(doc);
      return new NS.Surface.RikkaUiExpansion(surface).expand(doc.children);
    }
    const many = '{#each 500 as i}{#each 500 as j}<text>{j}</text>{/each}{/each}';
    assertEq(expand(many), null, 'budget nested each');
    assertEq(expand('<grid>' + many + '</grid>'), null, 'budget grid');
    assertEq(expand('<svg viewBox="0 0 20 20">' + many + '</svg>'), null, 'budget svg');
    assertEq(expand('<define name="Tree"><Tree/><Tree/></define><Tree/>'), null, 'budget recursion');
    assertEq(expand('{#each 500 as i}<divider/>{/each}'.repeat(3)), null, 'budget repeated');
    assert(expand('{#if false}' + many + '{:else}<card>ok</card>{/if}') != null, 'inactive branch not expanded');
    assert(expand('{#each 5 as i}{#each 3 as j}<text>{j}</text>{/each}{/each}') != null, 'small loops expand');
    const doc = Parser.parse('<state count={2}/><define name="Panel"><grid><slot /></grid></define>{#each count as i}<Panel><text>{i}</text></Panel>{/each}', false);
    const surface = new NS.Surface.RikkaUiSurface({ fixedDate: FIXED_DATE });
    surface.update(doc);
    const values = new NS.Surface.RikkaUiExpansion(surface).expand(doc.children).map((top) => {
      const template = top.children[0];
      const grid = template.children[0];
      const slot = grid.children[0];
      const text = slot.children[0];
      return surface.evalExpr(text.children[0].expr, slot.scope);
    });
    assertEq(values, [0, 1], 'template slot caller scope');
    surface.set('count', 1);
    const values2 = new NS.Surface.RikkaUiExpansion(surface).expand(doc.children).map((top) => {
      const text = top.children[0].children[0].children[0].children[0];
      return surface.evalExpr(text.children[0].expr, top.children[0].children[0].children[0].scope);
    });
    assertEq(values2, [0], 'template slot updates on state change');
  });

  test('layout planner parity vectors', () => {
    const plan = LayoutPlanner.computeAdaptiveRowPlan([
      { index: 0, kind: 'FLEX_FLOW', naturalWidthPx: 300 },
      { index: 1, kind: 'COMPACT_ATOM', naturalWidthPx: 68 },
    ], 300, 8, false, 84, 124, 68);
    assertEq(plan.lines.length, 1, 'one line');
    assertEq(plan.lines[0].map((c) => c.allocatedWidthPx), [224, 68], 'badge keeps natural width');
    assertEq(plan.lines[0][1].needsRemeasure, false, 'badge no remeasure');
    const boxAndText = LayoutPlanner.computeAdaptiveRowPlan([
      { index: 0, kind: 'CONTAINER_BLOCK', naturalWidthPx: 260 },
      { index: 1, kind: 'FLEX_FLOW', naturalWidthPx: 290 },
    ], 300, 8, false, 84, 124, 68);
    assertEq(boxAndText.lines.length, 1, 'box+text one line');
    assert(boxAndText.lines[0][0].allocatedWidthPx >= 124 && boxAndText.lines[0][1].allocatedWidthPx >= 84, 'readable floors');
    assertEq(boxAndText.lines[0][0].allocatedWidthPx + boxAndText.lines[0][1].allocatedWidthPx, 292, 'width sum');
    const threeBoxes = LayoutPlanner.computeAdaptiveRowPlan([
      { index: 0, kind: 'CONTAINER_BLOCK', naturalWidthPx: 220 },
      { index: 1, kind: 'CONTAINER_BLOCK', naturalWidthPx: 220 },
      { index: 2, kind: 'CONTAINER_BLOCK', naturalWidthPx: 220 },
    ], 296, 8, false, 84, 124, 68);
    assertEq(threeBoxes.lines.length, 2, 'three boxes wrap');
    assertEq(threeBoxes.lines[0].map((c) => c.allocatedWidthPx), [144, 144], 'first row equal');
    assertEq(threeBoxes.lines[1].map((c) => c.allocatedWidthPx), [296], 'last full width');
    const narrowMetric = LayoutPlanner.computeKeyValueRowPlan(144, 10, 132, 98, 102, 64);
    assert(narrowMetric.stacked && narrowMetric.leadWidthPx === 144, 'narrow metric stacks');
    const shortValue = LayoutPlanner.computeKeyValueRowPlan(144, 10, 132, 32, 102, 64);
    assert(!shortValue.stacked && shortValue.leadWidthPx === 102 && shortValue.trailWidthPx === 32, 'short value side by side');
    const narrowStepper = LayoutPlanner.computeKeyValueRowPlan(144, 8, 110, 114, 78, 108, 0.48, false);
    assert(narrowStepper.stacked && narrowStepper.leadWidthPx === 144 && narrowStepper.trailWidthPx === 114, 'narrow stepper stacks');
  });

  test('plain text projection & repair message', () => {
    const ui = '<state temp={22} /><card><title>杭州天气</title><MetricRow label="温度" value="22°C" /><Callout title="建议">适合出行</Callout></card>';
    const projected = Checker.projectToPlainText(ui);
    assert(projected.includes('杭州天气') && projected.includes('温度: 22°C') && projected.includes('适合出行') && !projected.includes('<card>'), 'plain text projection');
    const result = Checker.check('<card><div>bad</div></card>');
    const msg = Checker.repairMessage(result);
    assert(msg.includes('could not be rendered') && msg.includes('Line '), 'repair message');
    const eachEmpty = Checker.check('<Flow nodes={["a"]}>{#each items as item}{:else}<text>empty</text>{/each}</Flow>');
    assert(!eachEmpty.ok && eachEmpty.issues.some((i) => i.code === 'unexpected-children'), 'empty each branch unexpected children');
  });

  test('legacy rich block parser preserves suffix whitespace and artifact tails', () => {
    const Rich = NS.RichContent;
    assert(Rich && typeof Rich.parse === 'function', 'legacy RichContent parser loaded');
    const blocks = Rich.parse(
      '<link-card url="https://example.com/a" title="A" />    缩进代码\n' +
      '<kpi-grid><kpi label="a" value="1" /></kpi-grid>第一行  \n' +
      '第二行\n' +
      '<artifact id="art_1" />说明 <artifact id="art_2" /> 结束',
      false
    );
    assertEq(
      blocks.map((b) => b.t),
      ['LinkCard', 'Markdown', 'KpiGrid', 'Markdown', 'ArtifactRef', 'Markdown', 'ArtifactRef', 'Markdown'],
      'legacy block sequence'
    );
    assertEq(blocks[1].text, '    缩进代码', 'legacy suffix indent preserved');
    assertEq(blocks[3].text, '第一行  \n第二行', 'legacy hard-break trailing spaces preserved');
    assertEq(blocks[4].id, 'art_1', 'legacy first artifact');
    assertEq(blocks[5].text, '说明', 'legacy artifact middle text');
    assertEq(blocks[6].id, 'art_2', 'legacy second artifact');
    assertEq(blocks[7].text, '结束', 'legacy artifact tail text');
  });

  test('bounded programmability: unified Slider fit/scale/snaps, pole safety, step budget, template bind/on, checker whitelist', () => {
    // 1. Fresh step budget per top-level PureArrow call (no cumulative exhaustion across 25,000 calls)
    const fnArrow = evalExpr('x => x + 1');
    let lastOut = 0;
    for (let i = 0; i < 25000; i++) lastOut = fnArrow.call([i]);
    assertEq(lastOut, 25000, 'PureArrow survives 25k repeated calls without step budget exhaustion');

    // 2. inRange builtin with all interval bounds
    assertEq(evalExpr('inRange(20, [20, 80], "[)")'), true, 'inRange left closed');
    assertEq(evalExpr('inRange(80, [20, 80], "[)")'), false, 'inRange right open');
    assertEq(evalExpr('inRange(80, [20, 80], "(]")'), true, 'inRange right closed');
    assertEq(evalExpr('inRange(20, [20, 80], "()")'), false, 'inRange open');

    // 3. Unified Slider step="any" on 0..1
    const cont01 = NumberRange.resolveRikkaSliderModel({ min: 0, max: 1, step: 'any', value: 0.425 });
    assert(cont01.isContinuous, 'step="any" enables continuous mode');
    assertEq(cont01.resolveWrite(0.425), 0.425, '0..1 continuous write keeps precision');

    // 4. fit: open endpoints, single forbidden point, forbidden interval, and error tolerance
    const openEnd = NumberRange.resolveRikkaSliderModel({ min: 0, max: 1, step: 'any', value: 0.5, fit: evalExpr('v => v > 0 && v < 1 ? v : null') });
    const nearZero = openEnd.resolveWrite(0);
    assert(nearZero != null && nearZero > 0 && nearZero < 0.05, 'open-endpoint fit keeps value inside (0,1)');
    assert(openEnd.forbiddenPoints.length >= 2, 'open endpoints marked as forbidden points');

    const skipBand = NumberRange.resolveRikkaSliderModel({ min: 0, max: 100, step: 'any', value: 20, fit: evalExpr('v => v > 40 && v < 60 ? null : v') });
    assertEq(skipBand.resolveWrite(48), 40, 'forbidden interval snaps 48 to nearest legal edge 40');
    assertEq(skipBand.resolveWrite(52), 60, 'forbidden interval snaps 52 to nearest legal edge 60');
    assert(skipBand.forbiddenRanges.length === 1 && skipBand.forbiddenRanges[0][0] <= 0.41 && skipBand.forbiddenRanges[0][1] >= 0.59, 'forbidden range sampled accurately');

    const skipThree = NumberRange.resolveRikkaSliderModel({ min: 0, max: 10, step: 1, value: 2, fit: evalExpr('v => v == 3 ? null : v') });
    assert(skipThree.resolveWrite(3) === 2 || skipThree.resolveWrite(3) === 4, 'discrete fit skips forbidden point 3');
    assert(skipThree.forbiddenPoints.some((p) => p.value === 3), 'discrete forbidden point recorded');

    const warnings = [];
    const brokenFit = NumberRange.resolveRikkaSliderModel({ min: 0, max: 10, step: 'any', value: 5, fit: evalExpr('v => "oops"') }, null, (w) => warnings.push(w));
    assert(brokenFit.fitBroken && warnings.length > 0, 'broken fit reports warning');
    assertEq(brokenFit.resolveWrite(3.5), 3.5, 'broken fit is ignored, not treated as forbidden');

    // 5. Pole never snaps + strict filter-before-snap order
    const poleSlider = NumberRange.resolveRikkaSliderModel({
      min: -2, max: 4, step: 'any', value: 0,
      snaps: evalExpr('x => (x * x + 1) / (x - 1)'),
      fit: evalExpr('v => Math.abs(v - 1) < 1e-4 ? null : v'),
    });
    const poleSnap = poleSlider.snaps.find((s) => Math.abs(s.value - 1) < 0.01);
    assert(poleSnap && poleSnap.kind === 'pole' && poleSnap.snap === false, 'rational pole marked non-snappable');
    assertEq(poleSlider.resolveWrite(0.95, { snapRadiusFrac: 0.025 }), 0.95, '0.95 does not snap to forbidden pole x=1');
    assertEq(poleSlider.resolveWrite(1.02, { snapRadiusFrac: 0.025 }), 1.02, '1.02 does not snap to forbidden pole x=1');
    assertEq(poleSlider.resolveWrite(1.1, { snapRadiusFrac: 0.025 }), 1.1, '1.1 does not snap to forbidden pole x=1');

    // 6. Custom monotonic scale bisection accuracy (< 1e-12) + non-monotonic warning fallback
    const cubic = NumberRange.resolveRikkaSliderModel({ min: 0, max: 1000, scale: evalExpr('t => 1000 * t * t * t'), value: 125 });
    assertEq(cubic.scaleMode, 'custom', 'monotonic scale accepted');
    for (const t of [0.1, 0.25, 0.5, 0.73, 0.95]) {
      const v = cubic.valAt(t);
      const tBack = cubic.fracOf(v);
      assert(Math.abs(tBack - t) < 1e-11, 'custom scale bisection inverse accurate at t=' + t);
    }
    const scaleWarns = [];
    const badScale = NumberRange.resolveRikkaSliderModel({ min: -1, max: 1, scale: evalExpr('t => Math.sin(t * 6)'), value: 0 }, null, (w) => scaleWarns.push(w));
    assertEq(badScale.scaleMode, 'linear', 'non-monotonic scale falls back to linear');
    assert(scaleWarns.length > 0, 'non-monotonic scale warns');

    // 7. Stepper fit skips forbidden value in step direction
    const stp = NumberRange.resolveRikkaStepperModel({ min: 1, max: 10, step: 1, value: 2, fit: evalExpr('v => v == 3 ? null : v') });
    assertEq(stp.resolveWrite(3, 1), 4, 'Stepper fit skips forbidden 3 upward to 4');
    const stpDown = NumberRange.resolveRikkaStepperModel({ min: 1, max: 10, step: 1, value: 4, fit: evalExpr('v => v == 3 ? null : v') });
    assertEq(stpDown.resolveWrite(3, -1), 2, 'Stepper fit skips forbidden 3 downward to 2');

    // 8. <define> template bind: and on: forwarding
    const tplSrc = '<state x={5} hits={0} last={0} />' +
      '<define name="Dial" props="value, onChange"><Slider min={0} max={10} step={1} bind:value={value} on:change={onChange} /></define>' +
      '<card><Dial bind:value={x} on:change={v => { hits = hits + 1; last = v }} /></card>';
    const tplDoc = Parser.parse(tplSrc, false);
    const tplSurf = new SurfaceMod.RikkaUiSurface();
    tplSurf.update(tplDoc);
    const expanded = new SurfaceMod.RikkaUiExpansion(tplSurf).expand(tplDoc.children);
    let sliderNode = null;
    let sliderScope = null;
    (function findSlider(nodes, sc) {
      for (const n of nodes || []) {
        if (n.t === 'Scoped') findSlider(n.children, n.scope);
        else if (n.t === 'Element') {
          if (n.name === 'Slider') { sliderNode = n; sliderScope = sc; }
          else findSlider(n.children, sc);
        }
      }
    })(expanded, tplSurf.rootScope);
    assert(sliderNode != null && sliderScope != null, 'template expanded inner Slider');
    const bindAttr = sliderNode.attrs.find((a) => a.name === 'bind:value');
    const onAttr = sliderNode.attrs.find((a) => a.name === 'on:change');
    tplSurf.writeBinding(bindAttr.value.expr, 8, sliderScope);
    tplSurf.runHandler(onAttr.value.expr, sliderScope, 8);
    assertEq(tplSurf.get('x'), 8, '<define> bind:value writes back to caller state');
    assertEq(tplSurf.get('hits'), 1, '<define> on:change invokes caller handler');
    assertEq(tplSurf.get('last'), 8, '<define> on:change forwards event value');

    // 9. Checker whitelist, step="any", impure function checks, and SVG on:drag
    const badAttrs = Checker.check('<state x={5} /><card on:drag={x = 1}><Slider min={0} max={10} snapp={3} forbid={1} bind:value={x} /></card>');
    assert(badAttrs.ok, 'unknown-prop is warning only, does not block rendering');
    assert(badAttrs.issues.filter((i) => i.code === 'unknown-prop').length >= 3, 'checker warns on snapp, forbid, and card on:drag');
    const goodNew = Checker.check(
      '<state x={0.5} r={[20,80]} b="[)" px={50} py={50} />' +
      '<card>' +
      '<Slider min={0} max={1} step="any" fit={v => v > 0 && v < 1 ? v : null} bind:value={x} />' +
      '<Slider min={0} max={100} scale={t => 100 * t * t} bounds={b} bind:value={r} bind:bounds={b} />' +
      '<DataTable data={[{n:"A",v:10}]} columns={[{key:"n",label:"名"},{key:"v",label:"额",format:v => currency(v,"¥"),color:v => v > 0 ? "success" : "danger"}]} />' +
      '<Chart type="bar" data={[{k:"A",v:10}]} x="k" y="v" format={v => v + "元"} color={v => v > 5 ? "success" : "danger"} />' +
      '<svg viewBox="0 0 100 100" on:drag={p => { px = p.x; py = p.y }}><circle cx={px} cy={py} r="6" fill="accent" /></svg>' +
      '</card>'
    );
    assertEq(goodNew.issues, [], 'all new bounded-programmability syntax passes checker cleanly with 0 warnings');
    const impureFit = Checker.check('<state x={5} /><card><Slider min={0} max={10} fit={v => x = v} bind:value={x} /></card>');
    assert(!impureFit.ok && impureFit.issues.some((i) => i.code === 'bad-expression'), 'impure fit rejected by checker');
    const unitRangeWarn = Checker.check('<state x={0.5} /><card><Slider min={0} max={1} bind:value={x} /></card>');
    assert(unitRangeWarn.issues.some((i) => i.code === 'invalid-step' && i.severity === 'warning'), '0..1 slider without step warns');
  });

  return tests;
}

function validateManifest() {
  const errors = [];
  if (!Array.isArray(samples)) return ['samples is not an array'];
  if (samples.length < 50 || samples.length > 100) errors.push('sample count ' + samples.length + ' outside 50..100');
  const ids = new Set();
  for (const sample of samples) {
    for (const field of ['id', 'name', 'category', 'description', 'expected', 'source']) {
      if (typeof sample[field] !== 'string' || sample[field].trim() === '') {
        errors.push((sample.id || '<no-id>') + ' missing field ' + field);
      }
    }
    if (ids.has(sample.id)) errors.push('duplicate sample id ' + sample.id);
    ids.add(sample.id);
    if (typeof sample.intentionalError !== 'boolean') errors.push(sample.id + ' intentionalError must be boolean');
    if (!Array.isArray(sample.tags) || sample.tags.length === 0) errors.push(sample.id + ' missing tags');
    if (!sample.expect || typeof sample.expect !== 'object') errors.push(sample.id + ' missing expect');
  }
  return errors;
}

function runSamples() {
  const items = [];
  const tAll0 = SurfaceMod.nowMs();
  const fixedDate = FIXED_DATE;
  for (const sample of samples) {
    const engine = SurfaceMod.runSampleEngine(sample, {
      streaming: !!sample.streaming,
      fixedDate,
      mockArtifacts,
    });
    const item = {
      id: sample.id,
      name: sample.name,
      category: sample.category,
      intentionalError: !!sample.intentionalError,
      tags: sample.tags,
      expected: sample.expected,
      sourceLength: sample.source.length,
      checkOk: !!engine.ok,
      errors: engine.errors != null ? engine.errors : null,
      warnings: engine.warnings != null ? engine.warnings : null,
      issueCodes: engine.issues ? engine.issues.map((i) => i.severity + ':' + i.code).filter((v, i, a) => a.indexOf(v) === i) : [],
      expectationPass: (engine.expectationFailures || []).length === 0,
      expectationFailures: engine.expectationFailures || [],
      expansionOk: engine.expanded != null,
      expansionExpectedOk: engine.expect ? engine.expect.expandOk !== false : true,
      engineDeterministic: !!engine.deterministic,
      parseMs: Math.round((engine.parseMs || 0) * 1000) / 1000,
      checkMs: Math.round((engine.checkMs || 0) * 1000) / 1000,
      updateMs: Math.round((engine.updateMs || 0) * 1000) / 1000,
      expandMs: Math.round((engine.expandMs || 0) * 1000) / 1000,
      components: engine.components || [],
      expandedComponents: engine.expandedComponents || [],
      failures: engine.failures || [],
      pass: !!engine.pass,
    };
    items.push(item);
  }
  const totalMs = SurfaceMod.nowMs() - tAll0;
  function coverage(names, includeActual) {
    return names.map((name) => {
      let total = 0;
      let pass = 0;
      const hit = [];
      for (let i = 0; i < items.length; i++) {
        const item = items[i];
        const tagged = (item.tags || []).includes(name);
        const actual = includeActual && (item.components || []).includes(name);
        if (tagged || actual) {
          total++;
          if (item.pass) pass++;
          if (hit.length < 8) hit.push(item.id);
        }
      }
      return { name, total, pass, covered: total > 0, samples: hit };
    });
  }
  const coverageComponents = coverage(Samples.COVERAGE_COMPONENTS, true);
  const coverageSyntax = coverage(Samples.COVERAGE_SYNTAX, false);
  const passed = items.filter((i) => i.pass).length;
  const failed = items.length - passed;
  const intentional = items.filter((i) => i.intentionalError);
  const normal = items.filter((i) => !i.intentionalError);
  const summary = {
    total: items.length,
    passed,
    failed,
    normalTotal: normal.length,
    normalPassed: normal.filter((i) => i.pass).length,
    intentionalErrorTotal: intentional.length,
    intentionalErrorPassed: intentional.filter((i) => i.pass).length,
    intentionalWarningOnly: intentional.filter((i) => i.checkOk).length,
    deterministicFailures: items.filter((i) => !i.engineDeterministic).length,
    expectationFailures: items.filter((i) => !i.expectationPass).length,
    expansionFailures: items.filter((i) => !i.expansionOk).length,
    expansionBudgetProtected: items.filter((i) => !i.expansionOk && !i.expansionExpectedOk).length,
    totalMs: Math.round(totalMs * 100) / 100,
    maxParseMs: Math.round(Math.max(0, ...items.map((i) => i.parseMs)) * 100) / 100,
    maxCheckMs: Math.round(Math.max(0, ...items.map((i) => i.checkMs)) * 100) / 100,
    maxExpandMs: Math.round(Math.max(0, ...items.map((i) => i.expandMs)) * 100) / 100,
    coverageComponents: coverageComponents.filter((c) => c.covered).length + '/' + coverageComponents.length,
    coverageSyntax: coverageSyntax.filter((c) => c.covered).length + '/' + coverageSyntax.length,
    missingComponents: coverageComponents.filter((c) => !c.covered).map((c) => c.name),
    missingSyntax: coverageSyntax.filter((c) => !c.covered).map((c) => c.name),
  };
  return {
    summary,
    items,
    coverage: {
      components: coverageComponents,
      syntax: coverageSyntax,
    },
  };
}

function main() {
  const args = process.argv.slice(2);
  let outPath = null;
  for (let i = 0; i < args.length; i++) {
    if (args[i] === '--out' && i + 1 < args.length) {
      outPath = args[i + 1];
      i++;
    }
  }
  const manifestErrors = validateManifest();
  const sanity = runSelfTests();
  const sampleRun = runSamples();
  const sanityFailed = sanity.filter((t) => !t.pass);
  const allGreen = manifestErrors.length === 0 &&
    sanityFailed.length === 0 &&
    sampleRun.summary.failed === 0 &&
    sampleRun.summary.deterministicFailures === 0 &&
    sampleRun.summary.missingComponents.length === 0 &&
    sampleRun.summary.missingSyntax.length === 0;
  const report = {
    tool: 'rikkaui-simulator/verify.mjs',
    version: '1.0.0',
    mode: 'node-core-parity-offline',
    generatedAt: new Date().toISOString(),
    ok: allGreen,
    manifest: { errors: manifestErrors },
    sanity: {
      total: sanity.length,
      passed: sanity.filter((t) => t.pass).length,
      failed: sanityFailed.length,
      tests: sanity,
    },
    samples: sampleRun,
  };
  const json = JSON.stringify(report, null, 2);
  if (outPath) {
    fs.writeFileSync(path.resolve(process.cwd(), outPath), json + '\n', 'utf8');
  }
  process.stdout.write(json + '\n');
  process.exitCode = allGreen ? 0 : 1;
}

main();
