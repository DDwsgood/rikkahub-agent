/* RikkaUI scientific plot: sampling, numeric analysis and pixel layout. No DOM access. */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const Viz = NS.Viz;
  const Expr = NS.Expr;

  const MAX_CURVES = 6;
  const MAX_SERIES = 6;
  const MAX_POINTS = 1024;
  const FEATURES = ['roots', 'extrema', 'inflections', 'intersections', 'intercepts'];
  const SERIES_MODES = ['auto', 'line', 'points', 'both', 'step', 'bars'];
  const MARKERS = ['solid', 'open', 'cross', 'diamond', 'square', 'none'];
  const FITS = ['none', 'linear', 'quadratic', 'exponential', 'power'];
  const FORMATS = ['auto', 'pi', 'percent', 'sci'];

  const num = (v) => (typeof v === 'number' && Number.isFinite(v) && Math.abs(v) <= 1e100 ? v : null);
  const list = (v) => (Array.isArray(v) ? v : v == null ? [] : [v]);
  const str = (v) => (v == null || typeof v === 'object' || typeof v === 'function' ? '' : String(v).trim().slice(0, 120));
  function pair(v) {
    if (!Array.isArray(v)) return null;
    const a = num(v[0]);
    const b = num(v[1]);
    return a != null && b != null && b > a ? [a, b] : null;
  }

  // ===================== Number formatting =====================

  const SUP = { 0: '⁰', 1: '¹', 2: '²', 3: '³', 4: '⁴', 5: '⁵', 6: '⁶', 7: '⁷', 8: '⁸', 9: '⁹', '-': '⁻' };
  const sup = (v) => String(v).split('').map((c) => SUP[c] || c).join('');
  function trimNum(v, digits) {
    const s = v.toFixed(digits);
    const t = s.includes('.') ? s.replace(/0+$/, '').replace(/\.$/, '') : s;
    return (t === '-0' ? '0' : t).replace('-', '−');
  }
  function sci(v, digits) {
    if (v === 0) return '0';
    let e = Math.floor(Math.log10(Math.abs(v)) + 1e-12);
    let m = v / 10 ** e;
    if (Math.abs(m) >= 9.9995) {
      m /= 10;
      e++;
    }
    const ms = trimNum(m, digits);
    return (ms === '1' ? '' : ms === '−1' ? '−' : ms + '×') + '10' + sup(e);
  }
  function piText(v) {
    if (v === 0) return '0';
    const q = v / Math.PI;
    for (const d of [1, 2, 3, 4, 6, 8, 12]) {
      const n = Math.round(q * d);
      if (n !== 0 && Math.abs(n) <= 48 && Math.abs(q * d - n) < 1e-6 * d) {
        return (n < 0 ? '−' : '') + (Math.abs(n) === 1 ? '' : Math.abs(n)) + 'π' + (d === 1 ? '' : '/' + d);
      }
    }
    return null;
  }
  function fmt(v, format) {
    if (v == null || !Number.isFinite(v)) return '—';
    if (format === 'pi') {
      const p = piText(v);
      if (p) return p;
    }
    if (format === 'percent') return trimNum(v * 100, 1) + '%';
    if (Math.abs(v) < 1e-9) return '0';
    if (format === 'sci' || Math.abs(v) >= 1e5 || Math.abs(v) < 1e-3) return sci(v, 2);
    const a = Math.abs(v);
    return trimNum(v, a >= 1000 ? 0 : a >= 100 ? 1 : a >= 10 ? 2 : 3);
  }

  // ===================== Axes =====================

  function readAxis(props, name, rangeProp) {
    const raw = Viz.isMap(props[name + 'Axis']) ? props[name + 'Axis'] : {};
    const get = (k) => (raw[k] != null ? raw[k] : props[name + k[0].toUpperCase() + k.slice(1)]);
    const fixed = pair(props[rangeProp]) || pair([raw.min, raw.max]) || pair(raw.range);
    const ticks = get('ticks');
    return {
      label: str(get('label')),
      unit: str(get('unit')),
      log: Viz.word(get('scale')) === 'log',
      format: Viz.pick(get('format'), FORMATS, null, 'auto'),
      count: num(ticks) != null ? Math.max(2, Math.min(12, Math.round(ticks))) : null,
      custom: Array.isArray(ticks) ? ticks.slice(0, 24).map((t) => (Viz.isMap(t) ? { v: num(t.value), label: str(t.label) } : { v: num(t), label: '' })).filter((t) => t.v != null) : null,
      fixed,
      min: num(raw.min),
      max: num(raw.max),
    };
  }

  function makeScale(lo, hi, log) {
    const t = log ? Math.log10 : (v) => v;
    const a = t(lo);
    const b = t(hi);
    return {
      lo, hi, log,
      frac: (v) => (log && v <= 0 ? -10 : Math.max(-10, Math.min(11, (t(v) - a) / (b - a)))),
      value: (f) => (log ? 10 ** (a + f * (b - a)) : a + f * (b - a)),
    };
  }

  function ticksFor(scale, axis, count) {
    const { lo, hi } = scale;
    const inside = (v) => v >= lo - (hi - lo) * 1e-9 && v <= hi + (hi - lo) * 1e-9;
    if (axis.custom) return { major: axis.custom.filter((t) => inside(t.v)).map((t) => ({ v: t.v, label: t.label || fmt(t.v, axis.format) })), minor: [] };
    if (scale.log) {
      const major = [];
      const minor = [];
      const e0 = Math.floor(Math.log10(lo) + 1e-9);
      const e1 = Math.ceil(Math.log10(hi) - 1e-9);
      const skip = Math.max(1, Math.ceil((e1 - e0) / Math.max(3, count)));
      for (let e = e0; e <= e1; e++) {
        const v = 10 ** e;
        if (inside(v)) (((e - e0) % skip === 0) ? major : minor).push({ v, label: (e - e0) % skip === 0 ? (e >= 0 && e <= 3 ? String(v) : '10' + sup(e)) : '' });
        if (e1 - e0 <= 6) for (let k = 2; k < 10; k++) if (inside(v * k)) minor.push({ v: v * k });
      }
      return { major, minor };
    }
    const target = axis.count || count;
    let step;
    let parts = 5;
    if (axis.format === 'pi') {
      const options = [1 / 12, 1 / 6, 1 / 4, 1 / 2, 1, 2, 4, 5, 10, 20, 50].map((k) => k * Math.PI);
      step = options.find((o) => (hi - lo) / o <= target + 0.5) || options[options.length - 1];
      parts = 2;
    } else {
      const raw = (hi - lo) / target;
      const mag = 10 ** Math.floor(Math.log10(raw));
      const m = [1, 2, 2.5, 5, 10].find((k) => raw / mag <= k * 1.0001) || 10;
      step = m * mag;
      parts = m === 2 ? 4 : 5;
    }
    const major = [];
    const minor = [];
    const digits = Math.min(12, Math.max(0, -Math.floor(Math.log10(step) + 1e-9) + (/^2\.5/.test(String(step / 10 ** Math.floor(Math.log10(step)))) ? 1 : 0)));
    const from = Math.ceil(lo / step - 1e-9);
    for (let i = from; i * step <= hi + step * 1e-9 && major.length < 40; i++) {
      const v = Math.abs(i * step) < step * 1e-9 ? 0 : i * step;
      let label;
      if (axis.format === 'pi') label = piText(v) || fmt(v);
      else if (axis.format === 'percent') label = trimNum(v * 100, Math.max(0, digits - 2)) + '%';
      else if (axis.format === 'sci' || Math.max(Math.abs(lo), Math.abs(hi)) >= 1e5 || step < 1e-3) label = v === 0 ? '0' : sci(v, 2);
      else label = trimNum(v, digits);
      major.push({ v, label });
    }
    for (let i = Math.ceil((lo * parts) / step - 1e-9); (i * step) / parts <= hi + 1e-12 * Math.abs(hi) && minor.length < 200; i++) {
      if (i % parts !== 0) minor.push({ v: (i * step) / parts });
    }
    return { major, minor };
  }

  // ===================== Sampling =====================

  const median = (a) => (a.length ? a.slice().sort((x, y) => x - y)[Math.floor(a.length / 2)] : 0);

  /** Base grid plus bisection at jumps, poles and domain edges. Breaks are stored as y = null. */
  function sampleFunction(call, lo, hi, log) {
    const N = 160;
    const s = makeScale(lo, hi, log);
    const base = [];
    for (let i = 0; i <= N; i++) {
      const x = i === 0 ? lo : i === N ? hi : s.value(i / N);
      base.push({ x, y: call(x) });
    }
    const poles = [];
    const jumps = [];
    const ys = base.filter((p) => p.y != null).map((p) => Math.abs(p.y));
    const deltas = [];
    for (let i = 1; i <= N; i++) if (base[i].y != null && base[i - 1].y != null) deltas.push(Math.abs(base[i].y - base[i - 1].y));
    const typical = Math.max(median(deltas), 1e-12);
    const size = Math.max(median(ys), 1e-9);
    const out = [];
    const extra = [];
    let budget = 900;
    const probe = (x) => {
      budget--;
      return call(x);
    };
    const addPole = (x) => {
      const near = Math.round(x * 1e6) / 1e6;
      const v = Math.abs(near - x) < (hi - lo) * 1e-7 ? near : x;
      if (!poles.some((p) => Math.abs(p - v) < (hi - lo) * 1e-5)) poles.push(v);
      return v;
    };
    for (let i = 0; i <= N; i++) {
      const p = base[i];
      const q = base[i - 1];
      if (q && budget > 60) {
        if (q.y != null && p.y != null && Math.abs(p.y - q.y) > typical * 6) {
          let a = q;
          let b = p;
          for (let k = 0; k < 34 && a.y != null && b.y != null; k++) {
            const mx = (a.x + b.x) / 2;
            const m = { x: mx, y: probe(mx) };
            if (m.y == null) {
              a = Object.assign({}, a, { hit: mx });
              break;
            }
            if (Math.abs(m.y - a.y) > Math.abs(b.y - m.y)) b = m;
            else a = m;
            // Continuous but steep: the step keeps shrinking, so stop before it drains the budget.
            if (Math.abs(b.y - a.y) < Math.abs(p.y - q.y) * 0.3) break;
          }
          const gap = Math.abs(b.y - a.y);
          if (a.hit != null || gap > Math.abs(p.y - q.y) * 0.5) {
            const grew = Math.max(Math.abs(a.y), Math.abs(b.y)) > 40 * Math.max(Math.abs(p.y), Math.abs(q.y), size);
            const at = a.hit != null ? a.hit : (a.x + b.x) / 2;
            if (grew || a.hit != null) {
              const v = addPole(at);
              approach(q, v, out, probe);
              out.push({ x: v, y: null });
              const right = [];
              approach(p, v, right, probe);
              out.push(...right.reverse());
            } else {
              jumps.push(at);
              out.push(a, { x: at, y: null }, b);
            }
          }
        } else if ((q.y == null) !== (p.y == null)) {
          // Domain edge or a pole that sits exactly on the grid.
          let good = q.y == null ? p : q;
          let bad = q.y == null ? q.x : p.x;
          const start = good;
          for (let k = 0; k < 40; k++) {
            const mx = (good.x + bad) / 2;
            const y = probe(mx);
            if (y == null) bad = mx;
            else good = { x: mx, y };
          }
          // A slow divergence such as ln(x) never gets large, but its increments do not shrink either.
          const at = (k) => probe(bad + (start.x - bad) / 2 ** k);
          const [y1, y2, y3] = [at(8), at(16), at(24)];
          const slow = y1 != null && y2 != null && y3 != null && Math.abs(y3 - y2) > 0.8 * Math.abs(y2 - y1) && Math.abs(y3 - y2) > typical;
          const pole = slow || Math.abs(good.y) > 60 * Math.max(Math.abs(start.y), size);
          const edge = [];
          if (pole) {
            const v = addPole(bad);
            approach(start, v, edge, probe);
          } else edge.push(good);
          if (q.y == null) out.push({ x: bad, y: null }, ...edge.reverse());
          else out.push(...edge, { x: bad, y: null });
        }
      }
      out.push(p);
      // Even-order poles between grid points show up as an isolated peak of |y|.
      const n = base[i + 1];
      if (q && n && p.y != null && q.y != null && n.y != null && budget > 120 && Math.abs(p.y) > size * 5 &&
        Math.abs(p.y) >= Math.abs(q.y) && Math.abs(p.y) >= Math.abs(n.y) && p.y * q.y > 0 && p.y * n.y > 0) {
        let a = q.x;
        let b = n.x;
        for (let k = 0; k < 40; k++) {
          const m1 = a + (b - a) / 3;
          const m2 = b - (b - a) / 3;
          const y1 = probe(m1);
          const y2 = probe(m2);
          if (y1 == null || y2 == null) { a = b = y1 == null ? m1 : m2; break; }
          if (Math.abs(y1) > Math.abs(y2)) b = m2;
          else a = m1;
        }
        const c = (a + b) / 2;
        const y = probe(c);
        if (y == null || Math.abs(y) > 500 * Math.abs(p.y)) extra.push({ x: addPole(c), y: null });
      }
    }
    const pts = out.concat(extra).sort((a, b) => a.x - b.x);
    return { pts, poles: poles.sort((a, b) => a - b), jumps, grid: base };
  }
  function approach(from, pole, out, probe) {
    for (let k = 1; k <= 7; k++) {
      const x = pole + (from.x - pole) / 3 ** k;
      const y = probe(x);
      if (y != null) out.push({ x, y });
    }
  }

  /** Adds samples where the drawn polyline would visibly bend. */
  function refine(curve, call, sx, sy, w, h) {
    let budget = 420;
    const at = (p) => ({ x: sx.frac(p.x) * w, y: sy.frac(p.y) * h });
    let pts = curve.pts;
    for (let pass = 0; pass < 4 && budget > 0; pass++) {
      const next = [];
      let added = 0;
      for (let i = 0; i < pts.length; i++) {
        next.push(pts[i]);
        const a = pts[i - 1];
        const b = pts[i];
        const c = pts[i + 1];
        const d = pts[i + 2];
        if (!c || b.y == null || c.y == null || budget <= 0) continue;
        const fb = sy.frac(b.y);
        const fc = sy.frac(c.y);
        if (Math.max(fb, fc) < -0.2 || Math.min(fb, fc) > 1.2) continue;
        const turn = (p, q, r) => {
          if (!p || !r || p.y == null || r.y == null) return 0;
          const [P, Q, R] = [at(p), at(q), at(r)];
          const t = Math.abs(Math.atan2(R.y - Q.y, R.x - Q.x) - Math.atan2(Q.y - P.y, Q.x - P.x));
          return Math.min(t, 2 * Math.PI - t);
        };
        const B = at(b);
        const C = at(c);
        if (Math.hypot(C.x - B.x, C.y - B.y) > 1.5 && Math.max(turn(a, b, c), turn(b, c, d)) > 0.12) {
          const x = (b.x + c.x) / 2;
          budget--;
          const y = call(x);
          if (y != null) {
            next.push({ x, y });
            added++;
          }
        }
      }
      pts = next;
      if (!added) break;
    }
    curve.pts = pts;
  }

  // ===================== Numeric analysis =====================

  function bisect(g, a, b) {
    let ga = g(a);
    if (ga === 0) return a;
    for (let k = 0; k < 60; k++) {
      const m = (a + b) / 2;
      const gm = g(m);
      if (gm == null) return null;
      if (gm === 0) return m;
      if (ga * gm < 0) b = m;
      else {
        a = m;
        ga = gm;
      }
    }
    return (a + b) / 2;
  }
  const tidy = (v, span) => {
    const r = Math.round(v * 1e6) / 1e6;
    return Math.abs(r - v) < Math.max(1e-7, span * 1e-7) ? r : v;
  };
  function eachRun(pts, visit) {
    let run = [];
    for (const p of pts.concat({ y: null })) {
      if (p.y == null) {
        if (run.length > 2) visit(run);
        run = [];
      } else run.push(p);
    }
  }
  function findRoots(pts, call, span, ySpan) {
    const out = [];
    const push = (x) => { if (x != null && !out.some((o) => Math.abs(o - x) < span * 1e-4)) out.push(tidy(x, span)); };
    eachRun(pts, (run) => {
      for (let i = 0; i < run.length; i++) {
        if (run[i].y === 0 && (i === 0 || i === run.length - 1 || run[i - 1].y !== 0 || run[i + 1].y !== 0)) push(run[i].x);
        else if (i && run[i - 1].y * run[i].y < 0) push(bisect(call, run[i - 1].x, run[i].x));
      }
    });
    for (const e of findExtrema(pts, call, span)) if (Math.abs(e.y) < ySpan * 1e-6) push(e.x);
    return out.slice(0, 24);
  }
  function findExtrema(pts, call, span) {
    const out = [];
    eachRun(pts, (run) => {
      for (let i = 1; i + 1 < run.length; i++) {
        const [p, q, r] = [run[i - 1], run[i], run[i + 1]];
        const up = q.y > p.y && q.y >= r.y;
        const down = q.y < p.y && q.y <= r.y;
        if (!up && !down) continue;
        let a = p.x;
        let b = r.x;
        for (let k = 0; k < 60; k++) {
          const m1 = a + (b - a) * 0.382;
          const m2 = a + (b - a) * 0.618;
          const y1 = call(m1);
          const y2 = call(m2);
          if (y1 == null || y2 == null) return;
          if ((up && y1 > y2) || (down && y1 < y2)) b = m2;
          else a = m1;
        }
        let x = (a + b) / 2;
        const near = Math.round(x * 1e4) / 1e4;
        const yn = call(near);
        const y = call(x);
        // Golden section is only accurate to sqrt(eps); accept the round value when it is as good.
        if (yn != null && Math.abs(near - x) < span * 1e-5 && (up ? yn >= y - 1e-12 : yn <= y + 1e-12)) x = near;
        const flat = Math.abs(p.y - q.y) + Math.abs(r.y - q.y);
        if (flat > 1e-12 && !out.some((o) => Math.abs(o.x - x) < span * 1e-3)) out.push({ x, y: call(x), max: up });
      }
    });
    return out.slice(0, 24);
  }
  function findInflections(pts, call, span) {
    const h = span / 600;
    const second = (x) => {
      const [a, b, c] = [call(x - h), call(x), call(x + h)];
      return a == null || b == null || c == null ? null : (a - 2 * b + c) / (h * h);
    };
    const out = [];
    eachRun(pts, (run) => {
      const step = Math.max(1, Math.floor(run.length / 90));
      const g = [];
      for (let i = step; i < run.length - step; i += step) g.push({ x: run[i].x, y: second(run[i].x) });
      const scale = Math.max(...g.map((p) => Math.abs(p.y || 0)), 0) * 1e-4;
      let prev = null;
      for (const p of g) {
        if (p.y == null || Math.abs(p.y) < scale) continue;
        if (prev && prev.y * p.y < 0) {
          const x = bisect(second, prev.x, p.x);
          if (x != null) out.push(tidy(Math.abs(Math.round(x * 1e3) / 1e3 - x) < span * 2e-5 ? Math.round(x * 1e3) / 1e3 : x, span));
        }
        prev = p;
      }
    });
    return out.slice(0, 16);
  }
  /** Horizontal and slant asymptotes from far-field samples; periodic and growing functions fail the test. */
  function farAsymptotes(call) {
    const out = [];
    for (const sign of [1, -1]) {
      const xs = [10000.37, 37000.71, 100000.13, 310000.59].map((v) => v * sign);
      const ys = xs.map(call);
      if (ys.some((y) => y == null)) continue;
      const m = (ys[3] - ys[1]) / (xs[3] - xs[1]);
      const m2 = (ys[2] - ys[0]) / (xs[2] - xs[0]);
      if (Math.abs(m - m2) > 1e-6 * (1 + Math.abs(m))) continue;
      const slope = Math.abs(m) < 1e-6 ? 0 : Math.round(m * 1e5) / 1e5;
      const rest = xs.map((x, i) => ys[i] - slope * x);
      if (Math.abs(rest[3] - rest[1]) > 2e-3 * (1 + Math.abs(rest[3])) || Math.abs(rest[2] - rest[0]) > 2e-3 * (1 + Math.abs(rest[2]))) continue;
      const pi = rest[3] / Math.PI;
      const snapPi = Math.round(pi * 12) / 12;
      const b = Math.abs(rest[3] - Math.round(rest[3] * 1e3) / 1e3) < 2e-4 ? Math.round(rest[3] * 1e3) / 1e3
        : Math.abs(pi - snapPi) < 1e-4 ? snapPi * Math.PI : rest[3];
      // A straight branch such as |x| already is its own line; repeating it adds nothing.
      if (slope !== 0 && xs.every((x, i) => Math.abs(ys[i] - slope * x - b) < 1e-7)) continue;
      const same = [-3.3, -1.7, 0.7, 1.9, 4.1].every((x) => {
        const y = call(x);
        return y == null || Math.abs(y - slope * x - b) < 1e-9;
      });
      if (!same && !out.some((o) => o.slope === slope && Math.abs(o.b - b) < 1e-3)) out.push({ slope, b });
    }
    return out;
  }
  function lineText(slope, b) {
    const c = piText(b) || fmt(b);
    if (slope === 0) return 'y = ' + c;
    const k = slope === 1 ? 'x' : slope === -1 ? '−x' : fmt(slope) + 'x';
    return 'y = ' + k + (Math.abs(b) < 1e-9 ? '' : b > 0 ? ' + ' + c : ' − ' + c.replace('−', ''));
  }

  function polyfit(xs, ys, deg) {
    const n = deg + 1;
    const A = Array.from({ length: n }, (_, i) => Array.from({ length: n + 1 }, (__, j) => (j < n
      ? xs.reduce((s, x) => s + x ** (i + j), 0) : xs.reduce((s, x, k) => s + ys[k] * x ** i, 0))));
    for (let c = 0; c < n; c++) {
      let p = c;
      for (let r = c + 1; r < n; r++) if (Math.abs(A[r][c]) > Math.abs(A[p][c])) p = r;
      if (Math.abs(A[p][c]) < 1e-14) return null;
      [A[c], A[p]] = [A[p], A[c]];
      for (let r = 0; r < n; r++) if (r !== c) {
        const m = A[r][c] / A[c][c];
        for (let k = c; k <= n; k++) A[r][k] -= m * A[c][k];
      }
    }
    return A.map((row, i) => row[n] / row[i]);
  }
  function fitSeries(pts, kind) {
    let use = pts.filter((p) => p.y != null);
    const lx = kind === 'power';
    const ly = kind === 'power' || kind === 'exponential';
    use = use.filter((p) => (!lx || p.x > 0) && (!ly || p.y > 0));
    const deg = kind === 'quadratic' ? 2 : 1;
    if (use.length <= deg) return null;
    // Centre x so the normal equations stay well conditioned for data such as years.
    const mx = lx ? 0 : use.reduce((s, p) => s + p.x, 0) / use.length;
    const c = polyfit(use.map((p) => (lx ? Math.log(p.x) : p.x - mx)), use.map((p) => (ly ? Math.log(p.y) : p.y)), deg);
    if (!c) return null;
    const fn = kind === 'power' ? (x) => (x > 0 ? Math.exp(c[0]) * x ** c[1] : null)
      : kind === 'exponential' ? (x) => Math.exp(c[0] + c[1] * (x - mx))
        : (x) => c.reduce((s, k, i) => s + k * (x - mx) ** i, 0);
    const mean = use.reduce((s, p) => s + p.y, 0) / use.length;
    const tot = use.reduce((s, p) => s + (p.y - mean) ** 2, 0);
    const res = use.reduce((s, p) => s + (p.y - fn(p.x)) ** 2, 0);
    let eq;
    const term = (v, tail) => (v < 0 ? ' − ' : ' + ') + fmt(Math.abs(v)) + tail;
    const lead = (v) => (fmt(v) === '1' ? '' : fmt(v) + '·');
    if (kind === 'power') eq = 'y = ' + lead(Math.exp(c[0])) + 'x^{' + fmt(c[1]) + '}';
    else if (kind === 'exponential' && Math.abs(c[1] * mx) > 12) eq = 'y = ' + lead(Math.exp(c[0] + c[1] * (use[0].x - mx))) + 'e^{' + fmt(c[1]) + '(x−' + fmt(use[0].x) + ')}';
    else if (kind === 'exponential') eq = 'y = ' + lead(Math.exp(c[0] - c[1] * mx)) + 'e^{' + fmt(c[1]) + 'x}';
    else if (deg === 1) eq = 'y = ' + fmt(c[1]) + 'x' + term(c[0] - c[1] * mx, '');
    else eq = 'y = ' + fmt(c[2]) + 'x²' + term(c[1] - 2 * c[2] * mx, 'x') + term(c[0] - c[1] * mx + c[2] * mx * mx, '');
    return { fn, eq, r2: tot > 0 ? 1 - res / tot : 1 };
  }

  // ===================== Model =====================

  function guarded(fn) {
    return (x) => {
      try {
        return num(fn.call([x]));
      } catch (e) {
        if (/step limit/i.test(String(e && e.message))) throw e;
        return null;
      }
    };
  }
  /** Each curve gets a fresh evaluation budget, so one expensive function cannot starve the others. */
  function withBudget(block, fallback) {
    try {
      return Expr.withFreshStepBudget(block);
    } catch (_) {
      return fallback;
    }
  }

  function readPoints(raw) {
    const out = [];
    for (const row of (Array.isArray(raw) ? raw : []).slice(0, MAX_POINTS)) {
      const m = Viz.isMap(row);
      if (!m && !Array.isArray(row)) continue;
      const x = num(m ? row.x : row[0]);
      if (x == null) continue;
      const err = m ? (row.err != null ? row.err : row.yerr) : row[2];
      const range = Array.isArray(err) ? [num(err[0]), num(err[1])] : [num(err), num(err)];
      out.push({ x, y: num(m ? row.y : row[1]), err: range[0] != null && range[1] != null ? range.map(Math.abs) : null, label: m ? str(row.label) : '' });
    }
    return out;
  }

  function buildModel(props, w, h) {
    const x = readAxis(props, 'x', 'domain');
    const y = readAxis(props, 'y', 'range');
    const series = [];
    const legacy = readPoints(props.data).sort((a, b) => a.x - b.x);
    if (legacy.length) series.push({ label: str(props.label), tone: props.color != null ? props.color : props.tone, mode: Viz.pick(props.mode, SERIES_MODES, null, 'auto'), pts: legacy, fit: Viz.pick(props.fit, FITS, null, 'none'), marker: 'solid' });
    for (const raw of list(props.series).slice(0, MAX_SERIES)) {
      if (!Viz.isMap(raw)) continue;
      const pts = readPoints(raw.data);
      if (!pts.length) continue;
      series.push({
        label: str(raw.label), tone: raw.tone != null ? raw.tone : raw.color, mode: Viz.pick(raw.mode, SERIES_MODES, null, 'auto'),
        pts, fit: Viz.pick(raw.fit, FITS, { exp: 'exponential', poly2: 'quadratic' }, 'none'),
        marker: Viz.pick(raw.marker, MARKERS, null, 'solid'), line: Viz.pick(raw.line, Viz.LINES, Viz.LINE_ALIAS, 'solid'),
      });
    }
    for (const s of series) if (s.mode === 'auto') s.mode = s.fit !== 'none' ? 'points' : s.pts.length <= 40 ? 'both' : 'line';

    const curves = [];
    const raws = Array.isArray(props.functions) ? props.functions : props.fn != null ? [props.fn] : [];
    raws.slice(0, MAX_CURVES).forEach((raw, index) => {
      const o = Viz.isMap(raw) && !Expr.isPureArrow(raw) ? raw : {};
      const fn = Expr.isPureArrow(raw) ? raw : o.fn;
      const meta = {
        index, label: str(o.label), tone: o.tone != null ? o.tone : o.color, line: Viz.pick(o.line, Viz.LINES, Viz.LINE_ALIAS, 'solid'),
        own: pair(o.domain),
      };
      if (Expr.isPureArrow(fn)) curves.push(Object.assign(meta, { kind: 'fn', call: guarded(fn) }));
      else if (Expr.isPureArrow(o.r)) {
        const r = guarded(o.r);
        const at = (k) => (t) => {
          const v = r(t);
          return v == null ? null : v * k(t);
        };
        curves.push(Object.assign(meta, { kind: 'param', cx: at(Math.cos), cy: at(Math.sin), t: pair(o.t) || [0, 2 * Math.PI] }));
      } else if (Expr.isPureArrow(o.x) && Expr.isPureArrow(o.y)) {
        curves.push(Object.assign(meta, { kind: 'param', cx: guarded(o.x), cy: guarded(o.y), t: pair(o.t) || [0, 2 * Math.PI] }));
      }
    });
    if (props.label != null && curves.length === 1 && !curves[0].label && !legacy.length) curves[0].label = str(props.label);
    curves.forEach((c, i) => {
      if (!c.label) c.label = curves.length > 1 ? 'f' + '₁₂₃₄₅₆'[i] + '(x)' : '';
    });

    for (const c of curves) if (c.kind === 'param') {
      c.pts = withBudget(() => {
        const pts = [];
        for (let i = 0; i <= 480; i++) {
          const t = c.t[0] + ((c.t[1] - c.t[0]) * i) / 480;
          const px = c.cx(t);
          const py = c.cy(t);
          pts.push(px == null || py == null ? { x: 0, y: null } : { x: px, y: py });
        }
        return pts;
      }, []);
    }
    // --- x range
    const given = [];
    for (const s of series) for (const p of s.pts) given.push(p.x);
    for (const c of curves) if (c.kind === 'param') for (const p of c.pts) if (p.y != null) given.push(p.x);
    let xr = x.fixed;
    if (!xr) {
      if (given.length) {
        let lo = Math.min(...given);
        let hi = Math.max(...given);
        const bars = series.some((s) => s.mode === 'bars');
        const pad = lo === hi ? Math.max(1, Math.abs(lo) * 0.05) : (hi - lo) * (bars ? 0.5 / Math.max(1, given.length - 1) + 0.03 : curves.some((c) => c.kind === 'fn') && !series.length ? 0.06 : 0.04);
        if (x.log) {
          lo = Math.max(lo, 1e-300) / 1.15;
          hi *= 1.15;
        } else {
          lo -= pad;
          hi += pad;
        }
        xr = [x.min != null ? x.min : lo, x.max != null ? x.max : hi];
      } else xr = x.log ? [0.1, 1000] : [-5, 5];
    }
    if (x.log && xr[0] <= 0) xr = [xr[1] > 0 ? xr[1] / 1000 : 0.1, xr[1] > 0 ? xr[1] : 1000];

    for (const s of series) if (s.fit !== 'none') {
      s.fitted = fitSeries(s.pts, s.fit);
    }
    for (const c of curves) if (c.kind === 'fn') {
      const lo = c.own ? Math.max(xr[0], c.own[0]) : xr[0];
      const hi = c.own ? Math.min(xr[1], c.own[1]) : xr[1];
      const got = hi > lo ? withBudget(() => sampleFunction(c.call, lo, hi, x.log), null) : null;
      Object.assign(c, got || { pts: [], poles: [], jumps: [] });
    }
    const alive = curves.filter((c) => c.pts.some((p) => p.y != null));
    if (!alive.length && !series.some((s) => s.pts.some((p) => p.y != null))) return null;

    // --- y range: drop the tails of curves with poles so the interesting part keeps its scale
    let yr = y.fixed;
    const refs = list(props.lines).filter(Viz.isMap);
    if (!yr) {
      const vals = [];
      for (const c of alive) {
        const v = (c.grid || c.pts).filter((p) => p.y != null).map((p) => p.y).sort((a, b) => a - b);
        if (c.poles && c.poles.length) {
          const q = (f) => v[Math.min(v.length - 1, Math.floor(f * v.length))];
          const lo = q(0.14);
          const hi = q(0.86);
          vals.push(Math.max(v[0], lo - (hi - lo) * 0.45), Math.min(v[v.length - 1], hi + (hi - lo) * 0.45));
        } else if (v.length) vals.push(v[0], v[v.length - 1]);
      }
      for (const s of series) for (const p of s.pts) if (p.y != null) {
        vals.push(p.y - (p.err ? p.err[0] : 0), p.y + (p.err ? p.err[1] : 0));
        if (s.mode === 'bars') vals.push(0);
      }
      for (const r of refs) if (num(r.y) != null) vals.push(r.y);
      for (const p of list(props.points)) if (Viz.isMap(p) && num(p.y) != null) vals.push(p.y);
      const pos = y.log ? vals.filter((v) => v > 0) : vals;
      let lo = Math.min(...pos);
      let hi = Math.max(...pos);
      if (!pos.length) [lo, hi] = [0.1, 10];
      if (y.log) {
        lo /= 1.3;
        hi *= 1.3;
      } else {
        const pad = lo === hi ? Math.max(1, Math.abs(lo) * 0.1) : (hi - lo) * 0.09;
        const barFloor = series.some((s) => s.mode === 'bars') && lo === 0;
        lo -= barFloor ? 0 : pad;
        hi += pad;
      }
      yr = [y.min != null ? y.min : lo, y.max != null ? y.max : hi];
      if (yr[1] <= yr[0]) yr = [lo, hi];
    }
    if (y.log && yr[0] <= 0) yr = [yr[1] > 0 ? yr[1] / 1000 : 0.1, yr[1] > 0 ? yr[1] : 10];
    if (Viz.word(props.aspect) === 'equal' && !x.log && !y.log) {
      const kx = (xr[1] - xr[0]) / w;
      const ky = (yr[1] - yr[0]) / h;
      const grow = (r, f) => {
        const m = (r[0] + r[1]) / 2;
        const d = ((r[1] - r[0]) / 2) * f;
        return [m - d, m + d];
      };
      if (kx < ky) {
        xr = grow(xr, ky / kx);
        for (const c of alive) if (c.kind === 'fn' && !c.own) {
          const got = withBudget(() => sampleFunction(c.call, xr[0], xr[1], false), null);
          if (got) Object.assign(c, got);
        }
      } else yr = grow(yr, kx / ky);
    }
    const sx = makeScale(xr[0], xr[1], x.log);
    const sy = makeScale(yr[0], yr[1], y.log);
    for (const c of alive) if (c.kind === 'fn') withBudget(() => refine(c, c.call, sx, sy, w, h), null);

    // --- references by index or label
    const curveOf = (ref) => {
      if (typeof ref === 'number') return curves[ref] || null;
      const s = str(ref);
      return s ? curves.find((c) => c.label === s) || null : null;
    };
    const span = xr[1] - xr[0];
    const ySpan = yr[1] - yr[0];
    const inX = (v) => v >= xr[0] - span * 1e-9 && v <= xr[1] + span * 1e-9;
    const inY = (v) => v >= yr[0] - ySpan * 1e-9 && v <= yr[1] + ySpan * 1e-9;

    const points = [];
    for (const raw of list(props.points).slice(0, 32)) {
      if (!Viz.isMap(raw)) continue;
      const px = num(raw.x);
      const c = raw.on != null ? curveOf(raw.on) : curves.find((q) => q.kind === 'fn');
      const py = num(raw.y) != null ? num(raw.y) : px != null && c && c.kind === 'fn' ? withBudget(() => c.call(px), null) : null;
      if (px == null || py == null) continue;
      points.push({
        x: px, y: py, label: str(raw.label), tone: raw.tone, marker: Viz.pick(raw.marker != null ? raw.marker : raw.style, MARKERS, { hollow: 'open', filled: 'solid', text: 'none' }, 'solid'),
        guides: raw.guides === true, showValue: raw.showValue === true, curve: num(raw.y) == null && c ? c.index : null,
      });
    }
    const wanted = new Set(list(props.features).map(Viz.word));
    if (wanted.has('all')) FEATURES.forEach((f) => wanted.add(f));
    const addFeature = (kind, px, py, c) => {
      if (py == null || !inX(px) || !inY(py)) return;
      const same = points.find((p) => Math.abs(p.x - px) < span * 2e-3 && Math.abs(p.y - py) < ySpan * 2e-3);
      if (same) {
        if (same.auto && same.auto !== kind) {
          same.autoExtra = same.autoExtra || [];
          if (!same.autoExtra.includes(kind)) same.autoExtra.push(kind);
          if (kind === 'inflection') same.marker = 'diamond';
        }
        return;
      }
      points.push({ x: px, y: py, label: '', tone: undefined, marker: kind === 'inflection' ? 'diamond' : kind === 'intercept' ? 'square' : (kind === 'intersection' || kind === 'root') ? 'open' : 'solid', guides: false, showValue: true, auto: kind, curve: c.index });
    };
    for (const c of alive) if (c.kind === 'fn') {
      if (wanted.has('roots') || wanted.has('intercepts')) for (const r of withBudget(() => findRoots(c.pts, c.call, span, ySpan), [])) addFeature('root', r, 0, c);
      if (wanted.has('intercepts') && inX(0)) addFeature('intercept', 0, withBudget(() => c.call(0), null), c);
      if (wanted.has('extrema')) for (const e of withBudget(() => findExtrema(c.pts, c.call, span), [])) addFeature(e.max ? 'max' : 'min', e.x, e.y, c);
      if (wanted.has('inflections')) for (const i of withBudget(() => findInflections(c.pts, c.call, span), [])) addFeature('inflection', i, withBudget(() => c.call(i), null), c);
    }
    if (wanted.has('intersections')) {
      const fns = alive.filter((c) => c.kind === 'fn');
      for (let i = 0; i < fns.length; i++) for (let j = i + 1; j < fns.length; j++) {
        const diff = (v) => {
          const a = fns[i].call(v);
          const b = fns[j].call(v);
          return a == null || b == null ? null : a - b;
        };
        const roots = withBudget(() => findRoots(sampleFunction(diff, xr[0], xr[1], x.log).pts, diff, span, ySpan), []);
        for (const r of roots) addFeature('intersection', r, withBudget(() => fns[i].call(r), null), fns[i]);
      }
    }

    // --- asymptotes and reference lines
    const guides = [];
    const addGuide = (g) => {
      const dup = guides.find((o) => o.x != null && g.x != null ? Math.abs(o.x - g.x) < span * 1e-4 : o.x == null && g.x == null && !o.call && !g.call && o.slope === g.slope && Math.abs(o.b - g.b) < ySpan * 1e-4);
      if (!dup) guides.push(g);
    };
    const readGuide = (raw, kind) => {
      const base = { kind, label: str(raw.label), tone: raw.tone, line: Viz.pick(raw.line, Viz.LINES, Viz.LINE_ALIAS, 'dashed') };
      if (num(raw.x) != null) addGuide(Object.assign(base, { x: raw.x, label: base.label || (kind === 'asymptote' ? 'x = ' + (piText(raw.x) || fmt(raw.x)) : '') }));
      else if (Expr.isPureArrow(raw.fn)) {
        const call = guarded(raw.fn);
        const pts = withBudget(() => sampleFunction(call, xr[0], xr[1], x.log).pts, []);
        addGuide(Object.assign(base, { call, pts }));
      } else {
        const slope = num(raw.slope) || 0;
        const b = num(raw.y) != null ? raw.y : num(raw.intercept) || 0;
        if (num(raw.y) != null || num(raw.slope) != null) addGuide(Object.assign(base, { slope, b, label: base.label || (kind === 'asymptote' ? lineText(slope, b) : '') }));
      }
    };
    for (const raw of list(props.asymptotes)) if (Viz.isMap(raw)) readGuide(raw, 'asymptote');
    if (list(props.asymptotes).some((v) => v === true || Viz.word(v) === 'auto')) {
      for (const c of alive) if (c.kind === 'fn') {
        for (const p of c.poles) addGuide({ kind: 'asymptote', x: p, label: 'x = ' + (piText(p) || fmt(p)), line: 'dashed' });
        if (c.own || x.log || y.log) continue;
        for (const a of withBudget(() => farAsymptotes(c.call), [])) addGuide({ kind: 'asymptote', slope: a.slope, b: a.b, label: lineText(a.slope, a.b), line: 'dashed' });
      }
    }
    for (const raw of refs) readGuide(raw, 'ref');

    // --- areas
    const areas = [];
    for (const raw of list(props.areas).slice(0, 8)) {
      if (!Viz.isMap(raw)) continue;
      const side = (ref) => {
        if (Viz.isMap(ref) && num(ref.y) != null) return { call: () => ref.y, constant: true };
        if (ref === 'axis' || ref == null) return { call: () => (y.log ? yr[0] : 0), constant: true };
        const c = curveOf(ref);
        return c && c.kind === 'fn' ? c : null;
      };
      const pairRef = Array.isArray(raw.between) ? raw.between : [raw.under != null ? raw.under : 0, 'axis'];
      const top = side(pairRef[0]);
      const bottom = side(pairRef[1]);
      const ax = Array.isArray(raw.x) ? [num(raw.x[0]) == null ? xr[0] : raw.x[0], num(raw.x[1]) == null ? xr[1] : raw.x[1]] : xr;
      if (!top || !bottom || ax[1] <= ax[0]) continue;
      const lo = Math.max(ax[0], xr[0]);
      const hi = Math.min(ax[1], xr[1]);
      if (hi <= lo) continue;
      const got = withBudget(() => {
        const strips = [[]];
        for (let i = 0; i <= 200; i++) {
          const xv = lo + ((hi - lo) * i) / 200;
          const a = top.call(xv);
          const b = bottom.call(xv);
          if (a == null || b == null) {
            if (strips[strips.length - 1].length) strips.push([]);
          } else strips[strips.length - 1].push({ x: xv, a, b });
        }
        let sum = null;
        let divergent = false;
        if (raw.integral === true) {
          const allPoles = (top.poles || []).concat(bottom.poles || []);
          const tol = (ax[1] - ax[0]) * 1e-6;
          if (allPoles.some((p) => p >= ax[0] - tol && p <= ax[1] + tol)) {
            divergent = true;
          } else {
            const cuts = [ax[0]];
            for (const j of (top.jumps || []).concat(bottom.jumps || []).sort((p, q) => p - q)) {
              if (j > ax[0] + tol && j < ax[1] - tol && j - cuts[cuts.length - 1] > tol) cuts.push(j);
            }
            cuts.push(ax[1]);
            const simpson = (l, r, n, nudgeL, nudgeR) => {
              const k = (r - l) / n;
              const eps = Math.min(k * 1e-5, 1e-9 * Math.max(1, r - l));
              let acc = 0;
              for (let i = 0; i <= n; i++) {
                const xv = i === 0 ? (nudgeL ? l + eps : l) : i === n ? (nudgeR ? r - eps : r) : l + k * i;
                const a = top.call(xv);
                const b = bottom.call(xv);
                if (a == null || b == null || Math.abs(a - b) > 1e12) return null;
                acc += (a - b) * (i === 0 || i === n ? 1 : i % 2 ? 4 : 2);
              }
              return (acc * k) / 3;
            };
            let total = 0;
            let ok = true;
            for (let seg = 0; seg + 1 < cuts.length; seg++) {
              const [sl, sr] = [cuts[seg], cuts[seg + 1]];
              const nFine = Math.max(40, Math.round((400 * (sr - sl)) / (ax[1] - ax[0]) / 2) * 2);
              const nL = seg > 0;
              const nR = seg + 1 < cuts.length - 1;
              const sCoarse = simpson(sl, sr, Math.max(20, nFine / 2), nL, nR);
              const sFine = simpson(sl, sr, nFine, nL, nR);
              if (sCoarse == null || sFine == null || (Math.abs(sFine) > 1e4 && Math.abs(sFine - sCoarse) > 0.1 * (1 + Math.abs(sFine)))) {
                divergent = true;
                ok = false;
                break;
              }
              total += sFine;
            }
            if (ok) sum = total;
          }
        }
        return { strips: strips.filter((s) => s.length > 1), sum, divergent };
      }, null);
      if (got) areas.push({
        strips: got.strips, value: got.sum, divergent: got.divergent, label: str(raw.label), tone: raw.tone, pattern: Viz.pick(raw.pattern, ['solid', 'hatch'], null, 'solid'),
        curve: top.index != null ? top.index : bottom.index, edges: Array.isArray(raw.x), x: [lo, hi],
      });
    }
    const bands = [];
    for (const raw of list(props.bands).slice(0, 8)) {
      if (!Viz.isMap(raw)) continue;
      const axis = Array.isArray(raw.x) ? 'x' : Array.isArray(raw.y) ? 'y' : null;
      if (!axis) continue;
      const r = axis === 'x' ? xr : yr;
      const lo = Math.max(r[0], num(raw[axis][0]) == null ? r[0] : raw[axis][0]);
      const hi = Math.min(r[1], num(raw[axis][1]) == null ? r[1] : raw[axis][1]);
      if (hi > lo) bands.push({ axis, lo, hi, label: str(raw.label), tone: raw.tone });
    }
    return { x, y, sx, sy, curves: alive, allCurves: curves, series, points, guides, areas, bands };
  }

  function probeAt(model, value) {
    const rows = [];
    for (const c of model.curves) if (c.kind === 'fn') {
      const inside = !c.own || (value >= c.own[0] && value <= c.own[1]);
      rows.push({ curve: c, x: value, y: inside ? withBudget(() => c.call(value), null) : null });
    }
    for (const s of model.series) {
      let best = null;
      for (const p of s.pts) if (p.y != null && (!best || Math.abs(p.x - value) < Math.abs(best.x - value))) best = p;
      if (best) rows.push({ series: s, x: best.x, y: best.y });
    }
    return rows;
  }
  function slopeAt(curve, model, value) {
    const h = (model.sx.hi - model.sx.lo) * 1e-5;
    return withBudget(() => {
      const a = curve.call(value - h);
      const b = curve.call(value + h);
      return a == null || b == null ? null : (b - a) / (2 * h);
    }, null);
  }

  Object.assign(Viz, {
    plotModel: buildModel, plotTicks: ticksFor, plotFormat: fmt, plotProbe: probeAt, plotSlope: slopeAt, plotLineText: lineText,
    PLOT: { FEATURES, SERIES_MODES, MARKERS, FITS, FORMATS, MAX_CURVES, MAX_SERIES, MAX_POINTS },
  });
})(typeof globalThis !== 'undefined' ? globalThis : this);
