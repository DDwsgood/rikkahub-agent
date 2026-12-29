/* RikkaUI offline simulator — static checker, plain-text projector, diagram/plot models, layout planner.
 * Mirrors RikkaUiChecker.kt / RikkaUiDiagrams.kt / RikkaUiPlot.kt / RikkaUiLayoutPlanner.kt.
 */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const Expr = NS.Expr;
  const Parser = NS.Parser;
  const FormatDetector = NS.FormatDetector;
  const Tags = NS.Tags;
  const DataBridge = NS.DataBridge;
  const ExprSyntaxError = Expr.ExprSyntaxError;

  const DYNAMIC_STATIC = { __dynamicStatic: true };
  const REPAIR_FATAL_CODES = new Set([
    'blocked-html', 'blocked-style', 'unclosed-element', 'unclosed-tag',
    'unknown-tag', 'unknown-component', 'bad-expression', 'invalid-range',
    'missing-prop', 'wrong-type', 'unknown-value', 'too-many', 'unexpected-children',
  ]);

  function isBlockedUrl(raw) {
    const cleaned = raw == null ? '' : Array.from(String(raw)).filter((ch) => ch.charCodeAt(0) >= 0x20).join('').trim();
    if (cleaned === '') return false;
    return /^(?:javascript|vbscript)\s*:|^data\s*:\s*(?:text\/html|image\/svg\+xml)/i.test(cleaned);
  }

  function extractLeadingUrlPrefix(attr) {
    if (attr.k === 'static') return String(attr.value);
    if (attr.k === 'template') {
      let s = '';
      for (const p of attr.parts) {
        if (p.k !== 'lit') break;
        s += p.text;
      }
      return s;
    }
    if (attr.k === 'expr') {
      const expr = attr.expr;
      if (expr.t === 'Literal') return expr.value == null ? null : String(expr.value);
      if (expr.t === 'TemplateStr') return expr.quasis.length ? expr.quasis[0] : null;
      return null;
    }
    return null;
  }

  const REQUIRED_PROPS = {
    Slider: ['value', 'min', 'max'],
    DiscreteSlider: ['value', 'min', 'max', 'step'],
    ContinuousSlider: ['value', 'min', 'max'],
    Segmented: ['value', 'options'],
    Stepper: ['value'],
    Toggle: ['checked', 'label'],
    MetricRow: ['label', 'value'],
    Progress: ['value'],
    SearchImage: ['query'],
    Flow: ['nodes'],
    Tree: ['nodes'],
    Sequence: ['participants', 'messages'],
    SourceList: ['items'],
    Collapsible: ['title'],
    QRCode: ['value'],
    Gauge: ['value'],
    Flashcard: ['front', 'back'],
    Quiz: ['question', 'options'],
  };

  const ENUM_PROPS = {
    'Button|variant': ['solid', 'outline', 'soft', 'ghost'],
    'Button|tone': ['default', 'accent', 'success', 'warning', 'danger'],
    'Button|size': ['sm', 'md'],
    'Segmented|size': ['sm', 'md'],
    'MetricRow|tone': ['default', 'accent', 'info', 'success', 'warning', 'danger', 'muted'],
    'Stat|tone': ['default', 'accent', 'info', 'success', 'warning', 'danger', 'muted'],
    'Callout|tone': ['info', 'accent', 'success', 'warning', 'danger', 'neutral'],
    'Progress|tone': ['accent', 'success', 'warning', 'danger', 'info'],
    'Flow|layout': ['flow', 'tree', 'auto'],
    'Tree|layout': ['auto', 'tidy', 'outline', 'tree'],
    'SearchImage|kind': DataBridge.mediaKinds,
    'Media|layout': ['auto', 'side', 'stack'],
    'Chart|type': ['bar', 'stacked-bar', 'line', 'area', 'donut', 'pie', 'spark', 'sparkline', 'radar'],
    'Step|status': ['done', 'active', 'pending', 'warn', 'error'],
    'TextInput|type': ['text', 'number', 'search'],
    'Slider|scale': ['linear', 'log'],
    'Slider|bounds': ['[]', '()', '(]', '[)', 'closed', 'open', 'left-open', 'right-open', 'open-closed', 'closed-open'],
    'ContinuousSlider|scale': ['linear', 'log'],
    'ContinuousSlider|bounds': ['[]', '()', '(]', '[)', 'closed', 'open', 'left-open', 'right-open', 'open-closed', 'closed-open'],
  };

  const UNIVERSAL_PROPS = new Set(['show', 'key']);
  const SLIDER_KNOWN_PROPS = new Set([
    'value', 'min', 'max', 'step', 'label', 'unit', 'valueText', 'marks', 'presets',
    'bounds', 'scale', 'snaps', 'snapTo', 'fit', 'minSpan', 'pan',
  ]);
  const KNOWN_PROPS = {
    card: new Set(['padding', 'gap', 'variant', 'radius', 'align', 'exportable', 'pinnable']),
    box: new Set(['gap', 'padding', 'background', 'radius', 'border', 'direction', 'align', 'justify', 'wrap', 'width']),
    row: new Set(['gap', 'align', 'justify', 'wrap']),
    grid: new Set(['columns', 'minColumnWidth', 'gap']),
    'grid-item': new Set(['span', 'gap']),
    title: new Set(['level', 'size', 'weight', 'color', 'tabular', 'align']),
    text: new Set(['size', 'weight', 'color', 'tabular', 'align', 'italic', 'mono', 'strike', 'truncate']),
    badge: new Set(['color', 'tone', 'variant', 'icon', 'tabular']),
    icon: new Set(['name', 'size', 'color', 'variant']),
    divider: new Set(['spacing', 'vertical']),
    spacer: new Set(['size']),
    list: new Set(['marker', 'gap']),
    'list-item': new Set(['icon']),
    link: new Set(['href']),
    image: new Set(['src', 'ref', 'alt', 'ratio', 'fit', 'caption']),
    slot: new Set([]),
    Slider: SLIDER_KNOWN_PROPS,
    DiscreteSlider: SLIDER_KNOWN_PROPS,
    ContinuousSlider: SLIDER_KNOWN_PROPS,
    Segmented: new Set(['value', 'options', 'block', 'size']),
    Button: new Set(['variant', 'tone', 'size', 'icon', 'disabled', 'block']),
    Stepper: new Set(['value', 'min', 'max', 'step', 'label', 'unit', 'fit']),
    Toggle: new Set(['checked', 'label', 'description']),
    TextInput: new Set(['value', 'label', 'type', 'prefix', 'suffix', 'placeholder', 'fit']),
    Tabs: new Set(['value']),
    Tab: new Set(['value', 'label', 'icon', 'badge']),
    Collapsible: new Set(['title', 'badge', 'icon', 'defaultOpen', 'open']),
    Steps: new Set([]),
    Step: new Set(['title', 'status', 'time', 'icon']),
    Flashcard: new Set(['front', 'back', 'hint', 'tag']),
    Quiz: new Set(['question', 'options', 'answer', 'explanation', 'value']),
    MetricRow: new Set(['label', 'value', 'sub', 'icon', 'tone']),
    Callout: new Set(['tone', 'title', 'icon']),
    Progress: new Set(['value', 'max', 'label', 'valueText', 'tone', 'animate']),
    Stat: new Set(['label', 'value', 'unit', 'delta', 'trend', 'caption', 'icon', 'tone']),
    Number: new Set(['value', 'unit', 'animate']),
    Chart: new Set(['type', 'data', 'x', 'y', 'names', 'colors', 'color', 'format', 'goal', 'goalLabel', 'animate', 'height', 'unit', 'title']),
    Gauge: new Set(['value', 'min', 'max', 'label', 'zones', 'animate', 'unit']),
    DataTable: new Set(['data', 'columns', 'sortable', 'exportable']),
    QRCode: new Set(['value', 'label', 'size']),
    CodeBlock: new Set(['code', 'lang']),
    Skeleton: new Set(['height']),
    Media: new Set(['src', 'ref', 'alt', 'layout', 'ratio', 'fit', 'caption']),
    SearchImage: new Set(['query', 'kind', 'alt', 'canonical', 'context', 'ratio', 'fit']),
    SourceList: new Set(['items']),
    Flow: new Set(['nodes', 'edges', 'groups', 'highlight', 'direction', 'routing', 'layout', 'selected', 'alt', 'title']),
    Tree: new Set(['nodes', 'edges', 'groups', 'highlight', 'direction', 'routing', 'layout', 'selected', 'alt', 'title']),
    Sequence: new Set(['participants', 'messages', 'step', 'activations', 'reveal', 'alt', 'title']),
    Plot: new Set([
      'fn', 'functions', 'data', 'series', 'domain', 'range',
      'xAxis', 'yAxis', 'xLabel', 'yLabel', 'xUnit', 'yUnit', 'xScale', 'yScale',
      'xFormat', 'yFormat', 'xTicks', 'yTicks', 'grid', 'axes', 'legend',
      'points', 'features', 'asymptotes', 'areas', 'bands', 'lines',
      'tangent', 'aspect', 'x', 'fit', 'label', 'color', 'tone', 'mode',
      'interactive', 'height', 'alt', 'title',
    ]),
  };
  const KNOWN_EVENTS = {
    card: new Set(['click']),
    box: new Set(['click']),
    row: new Set(['click']),
    Button: new Set(['click']),
    Slider: new Set(['change']),
    DiscreteSlider: new Set(['change']),
    ContinuousSlider: new Set(['change']),
    Segmented: new Set(['change']),
    Stepper: new Set(['change']),
    Toggle: new Set(['change']),
    TextInput: new Set(['change']),
    Tabs: new Set(['change']),
    Collapsible: new Set(['change']),
    Quiz: new Set(['change']),
    Flow: new Set(['change']),
    Tree: new Set(['change']),
    Sequence: new Set(['change']),
    Plot: new Set(['change']),
    svg: new Set(['click', 'drag']),
  };

  function stateScope(node) {
    const attr = node.attrs.find((a) => a.name === 'scope');
    const value = attr && attr.value.k === 'static' ? attr.value.value : null;
    if (value === 'local' || value === 'card') return 'LOCAL';
    if (value === 'conversation') return 'CONVERSATION';
    return 'SEGMENT';
  }

  function effectivePropAttr(node, prop) {
    let resolved = null;
    for (const attr of node.attrs) {
      if (attr.name === prop || attr.name === 'bind:' + prop) resolved = attr.value;
    }
    return resolved;
  }

  function staticExprValue(expr) {
    if (expr == null) return DYNAMIC_STATIC;
    if (expr.t === 'Literal') return expr.value == null ? null : expr.value;
    if (expr.t === 'TemplateStr') {
      return expr.exprs.length === 0 ? expr.quasis.join('') : DYNAMIC_STATIC;
    }
    if (expr.t === 'Unary') {
      if (expr.op === '+' || expr.op === '-') {
        const inner = staticExprValue(expr.arg);
        if (inner === DYNAMIC_STATIC) return DYNAMIC_STATIC;
        let number;
        if (inner == null) number = 0;
        else if (typeof inner === 'number') number = inner;
        else if (typeof inner === 'boolean') number = inner ? 1 : 0;
        else if (typeof inner === 'string') {
          const t = inner.trim();
          if (t === '') number = 0;
          else {
            const parsed = Expr.parseKotlinDouble(t);
            number = parsed === null ? NaN : parsed;
          }
        } else number = NaN;
        return expr.op === '-' ? -number : number;
      }
      return DYNAMIC_STATIC;
    }
    if (expr.t === 'ArrayLit') {
      const out = [];
      let dynamic = false;
      for (const item of expr.items) {
        if (item.k === 'value') out.push(staticExprValue(item.expr));
        else {
          const spread = staticExprValue(item.arg);
          if (Array.isArray(spread)) {
            for (const entry of spread) out.push(entry);
          } else {
            dynamic = true;
            break;
          }
        }
      }
      return dynamic ? DYNAMIC_STATIC : out;
    }
    if (expr.t === 'ObjectLit') {
      const map = {};
      let dynamic = false;
      for (const prop of expr.props) {
        if (prop.k === 'spread') {
          const spread = staticExprValue(prop.arg);
          if (isMap(spread)) {
            for (const k of Object.keys(spread)) map[k] = spread[k];
          } else {
            dynamic = true;
            break;
          }
        } else {
          let key;
          if (prop.computed) {
            const kv = prop.keyExpr != null ? staticExprValue(prop.keyExpr) : null;
            if (kv === DYNAMIC_STATIC || kv == null) {
              dynamic = true;
              break;
            }
            const d = Expr.displayValue(kv);
            key = d != null ? d : String(kv);
          } else {
            key = prop.key;
          }
          if (key != null) map[key] = staticExprValue(prop.value);
        }
      }
      return dynamic ? DYNAMIC_STATIC : map;
    }
    return DYNAMIC_STATIC;
  }

  function staticAttrValue(attr) {
    if (attr == null) return DYNAMIC_STATIC;
    if (attr.k === 'static') return attr.value;
    if (attr.k === 'expr') return staticExprValue(attr.expr);
    if (attr.k === 'template') {
      if (attr.parts.some((p) => p.k === 'dyn')) return DYNAMIC_STATIC;
      return attr.parts.map((p) => p.text).join('');
    }
    return DYNAMIC_STATIC;
  }

  function staticValueNumber(value) {
    if (typeof value === 'number') return value;
    if (typeof value === 'boolean') return value ? 1 : 0;
    if (typeof value === 'string') return staticStringNumber(value);
    return null;
  }
  function staticStringNumber(raw) {
    const trimmed = String(raw).trim();
    if (trimmed === '') return 0;
    const parsed = Expr.parseKotlinDouble(trimmed);
    return parsed === null ? NaN : parsed;
  }
  function staticExprNumber(expr) {
    if (expr == null) return null;
    if (expr.t === 'Literal') return staticValueNumber(expr.value);
    if (expr.t === 'Unary') {
      if (expr.op === '-') {
        const v = staticExprNumber(expr.arg);
        return v == null ? null : -v;
      }
      if (expr.op === '+') return staticExprNumber(expr.arg);
      return null;
    }
    if (expr.t === 'TemplateStr') {
      if (expr.exprs.length === 0) return staticStringNumber(expr.quasis.join(''));
      return null;
    }
    return null;
  }
  function staticNumber(attr) {
    if (attr == null) return null;
    if (attr.k === 'static') return staticValueNumber(attr.value);
    if (attr.k === 'expr') return staticExprNumber(attr.expr);
    if (attr.k === 'template') {
      if (attr.parts.some((p) => p.k === 'dyn')) return null;
      return staticStringNumber(attr.parts.map((p) => p.text).join(''));
    }
    return null;
  }

  function isMap(v) {
    return v !== null && typeof v === 'object' && !Array.isArray(v) && v !== DYNAMIC_STATIC;
  }

  function extractStaticOptionValues(arr) {
    const out = [];
    for (const item of arr.items) {
      if (item.k !== 'value') return null;
      const e = item.expr;
      if (e.t === 'Literal') {
        if (e.value == null) return null;
        out.push(e.value);
      } else if (e.t === 'ObjectLit') {
        const vp = e.props.find((p) => p.k === 'prop' && p.key === 'value');
        const lit = vp && vp.value && vp.value.t === 'Literal' ? vp.value : null;
        if (lit && lit.value != null) out.push(lit.value);
        else return null;
      } else {
        return null;
      }
    }
    return out;
  }

  function diagramScalarText(value) {
    if (typeof value === 'string') {
      const t = value.trim().slice(0, 200);
      return t !== '' ? t : null;
    }
    if (typeof value === 'number') {
      if (!Number.isFinite(value)) return null;
      const d = Expr.displayValue(value);
      if (d == null) return null;
      const t = d.trim().slice(0, 200);
      return t !== '' ? t : null;
    }
    return null;
  }

  function isPlotCoordinate(value) {
    return typeof value === 'number' && Number.isFinite(value) && Math.abs(value) <= 1e100;
  }

  function validateDiagramNodeList(tag, attrName, value, validateParent, issue) {
    if (value === DYNAMIC_STATIC) return null;
    if (!Array.isArray(value)) {
      issue('wrong-type', 'error', '<' + tag + '> ' + attrName + ' must be a list of ids or objects');
      return null;
    }
    if (value.length === 0) {
      issue('missing-prop', 'error', '<' + tag + '> ' + attrName + ' must contain at least one item');
      return new Set();
    }
    if (value.length > 64) {
      issue('too-many', 'error', '<' + tag + '> supports at most 64 ' + attrName + ' entries');
    }
    let allStatic = true;
    const ids = new Set();
    const seen = new Set();
    const parents = [];
    value.forEach((item, index) => {
      if (item === DYNAMIC_STATIC) {
        allStatic = false;
        return;
      }
      if (isMap(item)) {
        if (!Object.prototype.hasOwnProperty.call(item, 'id')) {
          issue('missing-prop', 'error', '<' + tag + '> ' + attrName + ' entry ' + (index + 1) + ' needs an id');
          return;
        }
        const idVal = item.id;
        if (idVal === DYNAMIC_STATIC) {
          allStatic = false;
          return;
        }
        const id = diagramScalarText(idVal);
        if (id == null) {
          issue('wrong-type', 'error', '<' + tag + '> ' + attrName + ' entry ' + (index + 1) + ' id must be a non-empty string or finite number');
          return;
        }
        if (!seen.has(id)) {
          seen.add(id);
          ids.add(id);
        } else {
          issue('duplicate-name', 'warning', '<' + tag + '> ' + attrName + ' declares "' + id + '" more than once');
        }
        if (validateParent && Object.prototype.hasOwnProperty.call(item, 'parent')) {
          const parentVal = item.parent;
          if (parentVal === DYNAMIC_STATIC) {
            allStatic = false;
          } else if (parentVal != null) {
            const parent = diagramScalarText(parentVal);
            if (parent == null) {
              issue('wrong-type', 'error', '<' + tag + '> ' + attrName + ' entry ' + (index + 1) + ' parent must be a non-empty string or finite number');
            } else if (id !== parent) {
              parents.push([id, parent]);
            }
          }
        }
      } else {
        const id = diagramScalarText(item);
        if (id == null) {
          issue('wrong-type', 'error', '<' + tag + '> ' + attrName + ' entry ' + (index + 1) + ' must be a non-empty string, finite number or object with id');
          return;
        }
        if (!seen.has(id)) {
          seen.add(id);
          ids.add(id);
        } else {
          issue('duplicate-name', 'warning', '<' + tag + '> ' + attrName + ' declares "' + id + '" more than once');
        }
      }
    });
    if (validateParent && allStatic) {
      for (const [child, parent] of parents) {
        if (!ids.has(parent)) {
          issue('unknown-value', 'error', '<' + tag + '> node "' + child + '" references unknown parent "' + parent + '"');
        }
      }
    }
    return allStatic ? ids : null;
  }

  function validateDiagramEdgeList(tag, attrName, value, ids, requireNonEmpty, issue) {
    if (value === DYNAMIC_STATIC) return;
    if (!Array.isArray(value)) {
      issue('wrong-type', 'error', '<' + tag + '> ' + attrName + ' must be a list of { from, to } objects');
      return;
    }
    if (value.length === 0) {
      if (requireNonEmpty) {
        issue('missing-prop', 'error', '<' + tag + '> ' + attrName + ' must contain at least one item');
      }
      return;
    }
    if (value.length > 128) {
      issue('too-many', 'error', '<' + tag + '> supports at most 128 ' + attrName + ' entries');
    }
    value.forEach((item, index) => {
      if (item === DYNAMIC_STATIC) return;
      if (!isMap(item)) {
        issue('wrong-type', 'error', '<' + tag + '> ' + attrName + ' entry ' + (index + 1) + ' must be an object with from and to');
        return;
      }
      const hasFrom = Object.prototype.hasOwnProperty.call(item, 'from');
      const hasTo = Object.prototype.hasOwnProperty.call(item, 'to');
      const fromVal = item.from;
      const toVal = item.to;
      if (!hasFrom || !hasTo || fromVal == null || toVal == null) {
        issue('missing-prop', 'error', '<' + tag + '> ' + attrName + ' entry ' + (index + 1) + ' needs from and to ids');
        return;
      }
      if (fromVal === DYNAMIC_STATIC || toVal === DYNAMIC_STATIC) return;
      const from = diagramScalarText(fromVal);
      const to = diagramScalarText(toVal);
      if (from == null || to == null) {
        issue('wrong-type', 'error', '<' + tag + '> ' + attrName + ' entry ' + (index + 1) + ' from/to must be non-empty strings or finite numbers');
        return;
      }
      if (ids != null) {
        if (!ids.has(from)) {
          issue('unknown-value', 'error', '<' + tag + '> ' + attrName + ' entry ' + (index + 1) + ' references unknown source "' + from + '"');
        }
        if (!ids.has(to)) {
          issue('unknown-value', 'error', '<' + tag + '> ' + attrName + ' entry ' + (index + 1) + ' references unknown target "' + to + '"');
        }
      }
    });
  }

  // ---- Presentation review: a bad style value only warns, because the engine falls back safely.

  function reviewWord(issue, where, value, allowed, alias) {
    if (value == null || value === DYNAMIC_STATIC || typeof value === 'object') return;
    const s = String(value).trim().toLowerCase();
    if (allowed.includes(s) || (alias && Object.prototype.hasOwnProperty.call(alias, s))) return;
    issue('unknown-style', 'warning', where + ' "' + value + '" is not supported; use ' + allowed.join(' | '));
  }
  function reviewTone(issue, where, value) {
    if (typeof value !== 'string' || value.startsWith('#')) return;
    reviewWord(issue, where, value, NS.Viz.TONES, { muted: 1, default: 1, primary: 1, ok: 1, warn: 1, err: 1, error: 1, foreground: 1, red: 1, green: 1, blue: 1, yellow: 1, gold: 1, orange: 1, amber: 1, cyan: 1, teal: 1, purple: 1, violet: 1, pink: 1, gray: 1, grey: 1 });
  }
  function reviewEdgeStyle(where, row, issue) {
    const V = NS.Viz;
    reviewWord(issue, where + ' line', row.line != null ? row.line : row.style, V.LINES, V.LINE_ALIAS);
    reviewWord(issue, where + ' arrow', row.arrow, V.ARROWS, V.ARROW_ALIAS);
    reviewTone(issue, where + ' tone', row.tone != null ? row.tone : row.color);
  }
  function reviewNodeStyle(tag, rows, issue) {
    const V = NS.Viz;
    if (!Array.isArray(rows)) return;
    let placed = false;
    for (const row of rows) {
      if (!isMap(row)) continue;
      const where = '<' + tag + '> node "' + String(row.id) + '"';
      reviewWord(issue, where + ' shape', row.shape != null ? row.shape : row.kind, V.SHAPES, V.SHAPE_ALIAS);
      reviewWord(issue, where + ' variant', row.variant, V.VARIANTS);
      reviewTone(issue, where + ' tone', row.tone != null ? row.tone : row.color);
      if (['x', 'y', 'width', 'height', 'left', 'top', 'position'].some((k) => row[k] != null)) placed = true;
    }
    if (placed) issue('ignored-position', 'warning', '<' + tag + '> computes positions and sizes itself; x / y / width / height are ignored');
  }
  function reviewGraphStyle(tag, node, nodes, edges, issue) {
    const V = NS.Viz;
    const read = (name) => {
      const attr = effectivePropAttr(node, name);
      return attr == null ? null : staticAttrValue(attr);
    };
    reviewWord(issue, '<' + tag + '> direction', read('direction'), V.DIRECTIONS, V.DIRECTION_ALIAS);
    reviewWord(issue, '<' + tag + '> routing', read('routing'), ['auto', 'orthogonal', 'curved']);
    reviewNodeStyle(tag, nodes, issue);
    if (Array.isArray(nodes)) for (const row of nodes) if (isMap(row) && row.parent != null) reviewEdgeStyle('<' + tag + '> node "' + String(row.id) + '"', { line: row.line, arrow: row.arrow }, issue);
    if (Array.isArray(edges)) edges.forEach((row, i) => { if (isMap(row)) reviewEdgeStyle('<' + tag + '> edge ' + (i + 1), row, issue); });
    const groups = read('groups');
    if (Array.isArray(groups)) for (const g of groups) if (isMap(g)) {
      reviewTone(issue, '<' + tag + '> group "' + String(g.id) + '" tone', g.tone);
      if (Array.isArray(nodes) && !nodes.some((n) => isMap(n) && (n.group === g.id || n.group === DYNAMIC_STATIC))) {
        issue('unused-group', 'warning', '<' + tag + '> group "' + String(g.id) + '" has no nodes; set group on its members');
      }
    }
  }

  /** Messages may nest: { block, label, messages } and { block:'alt', branches:[{label,messages}] }. */
  function validateSequenceMessages(value, ids, issue) {
    if (value === DYNAMIC_STATIC || !Array.isArray(value)) {
      validateDiagramEdgeList('Sequence', 'messages', value, ids, true, issue);
      return;
    }
    const V = NS.Viz;
    const flat = [];
    const walk = (rows, depth) => {
      for (const row of rows) {
        if (isMap(row) && row.block != null) {
          reviewWord(issue, '<Sequence> block', row.block, V.SEQUENCE_BLOCKS, { else: 1, if: 1, parallel: 1, optional: 1 });
          reviewTone(issue, '<Sequence> block tone', row.tone);
          if (depth >= 4) {
            issue('too-many', 'error', '<Sequence> blocks can nest at most 4 levels');
            continue;
          }
          const parts = Array.isArray(row.branches) ? row.branches : [row];
          for (const part of parts) {
            if (part === DYNAMIC_STATIC || row.branches === DYNAMIC_STATIC) continue;
            if (!isMap(part) || part.messages == null) issue('missing-prop', 'error', '<Sequence> ' + String(row.block) + ' block needs messages' + (row.branches ? ' in every branch' : ' or branches'));
            else if (Array.isArray(part.messages)) {
              const hasActive = part.messages.some((m) => m === DYNAMIC_STATIC || !isMap(m) || m.divider == null);
              if (!hasActive) issue('empty-block', 'warning', '<Sequence> ' + String(row.block) + ' block has no messages or notes');
              walk(part.messages, depth + 1);
            } else if (part.messages !== DYNAMIC_STATIC) issue('wrong-type', 'error', '<Sequence> block messages must be a list');
          }
        } else if (isMap(row) && row.note != null) {
          reviewTone(issue, '<Sequence> note tone', row.tone);
          for (const id of Array.isArray(row.over) ? row.over : row.over == null ? [] : [row.over]) {
            if (id !== DYNAMIC_STATIC && ids != null && !ids.has(diagramScalarText(id))) issue('unknown-value', 'error', '<Sequence> note references unknown participant "' + String(id) + '"');
          }
        } else if (!(isMap(row) && row.divider != null)) flat.push(row);
      }
    };
    walk(value, 0);
    validateDiagramEdgeList('Sequence', 'messages', flat, ids, true, issue);
    flat.forEach((row, i) => {
      if (!isMap(row)) return;
      reviewEdgeStyle('<Sequence> message ' + (i + 1), row, issue);
      reviewWord(issue, '<Sequence> message ' + (i + 1) + ' kind', row.kind, ['call', 'return', 'async', 'lost']);
    });
  }

  function validatePlotSeries(value, issue) {
    if (value === DYNAMIC_STATIC) return;
    if (!Array.isArray(value) || value.length === 0) {
      issue('wrong-type', 'error', 'Plot series must be a non-empty list of { data, label } objects');
      return;
    }
    if (value.length > 6) issue('too-many', 'error', 'Plot supports at most 6 series');
    value.forEach((row, i) => {
      if (row === DYNAMIC_STATIC) return;
      if (!isMap(row) || row.data == null) {
        issue('missing-prop', 'error', 'Plot series ' + (i + 1) + ' needs data');
        return;
      }
      if (row.data !== DYNAMIC_STATIC) {
        if (!Array.isArray(row.data)) issue('wrong-type', 'error', 'Plot series ' + (i + 1) + ' data must be a list of points');
        else row.data.slice(0, 1024).forEach((pt, k) => { if (pt !== DYNAMIC_STATIC) validatePlotPoint(pt, k, issue); });
      }
      reviewWord(issue, 'Plot series ' + (i + 1) + ' mode', row.mode, NS.Viz.PLOT.SERIES_MODES);
      reviewWord(issue, 'Plot series ' + (i + 1) + ' fit', row.fit, NS.Viz.PLOT.FITS, { exp: 1, poly2: 1 });
      reviewTone(issue, 'Plot series ' + (i + 1) + ' tone', row.tone);
    });
  }
  function reviewPlotStyle(node, issue) {
    const V = NS.Viz;
    const read = (name) => {
      const attr = effectivePropAttr(node, name);
      return attr == null ? null : staticAttrValue(attr);
    };
    reviewWord(issue, 'Plot grid', read('grid'), ['both', 'x', 'y', 'minor', 'none'], { true: 1, false: 1, major: 1, off: 1 });
    reviewWord(issue, 'Plot axes', read('axes'), ['auto', 'box', 'cross', 'none']);
    reviewWord(issue, 'Plot legend', read('legend'), ['auto', 'inline', 'below', 'none'], { true: 1, false: 1, bottom: 1 });
    reviewWord(issue, 'Plot aspect', read('aspect'), ['auto', 'equal']);
    const asympt = read('asymptotes');
    if (typeof asympt === 'string') reviewWord(issue, 'Plot asymptotes', asympt, ['auto', 'none']);
    for (const axis of ['xAxis', 'yAxis']) {
      const v = read(axis);
      if (v != null && v !== DYNAMIC_STATIC && !isMap(v)) issue('wrong-type', 'error', 'Plot ' + axis + ' must be an object such as { label, unit }');
      else if (isMap(v)) {
        reviewWord(issue, 'Plot ' + axis + ' scale', v.scale, ['linear', 'log']);
        reviewWord(issue, 'Plot ' + axis + ' format', v.format, V.PLOT.FORMATS);
        const lo = typeof v.min === 'number' && Number.isFinite(v.min) ? v.min : null;
        const hi = typeof v.max === 'number' && Number.isFinite(v.max) ? v.max : null;
        if (lo != null && hi != null && lo >= hi) issue('invalid-range', 'error', 'Plot ' + axis + ' min must be less than max');
        if (String(v.scale || '').trim().toLowerCase() === 'log' && ((lo != null && lo <= 0) || (hi != null && hi <= 0))) {
          issue('invalid-range', 'warning', 'Plot ' + axis + ' log scale requires positive bounds; non-positive bounds will be adjusted');
        }
      }
    }
    const features = read('features');
    for (const f of Array.isArray(features) ? features : [features]) reviewWord(issue, 'Plot feature', f, V.PLOT.FEATURES.concat('all'));
    for (const name of ['points', 'areas', 'bands', 'lines']) {
      const v = read(name);
      if (v != null && v !== DYNAMIC_STATIC && !Array.isArray(v)) issue('wrong-type', 'error', 'Plot ' + name + ' must be a list of objects');
      else if (Array.isArray(v)) {
        v.forEach((row, i) => {
          if (!isMap(row)) return;
          reviewTone(issue, 'Plot ' + name + ' ' + (i + 1) + ' tone', row.tone != null ? row.tone : row.color);
          if (name === 'points') reviewWord(issue, 'Plot point ' + (i + 1) + ' marker', row.marker != null ? row.marker : row.style, V.PLOT.MARKERS, { hollow: 1, filled: 1, text: 1 });
          if (name === 'areas') reviewWord(issue, 'Plot area ' + (i + 1) + ' pattern', row.pattern, ['solid', 'hatch']);
          if (name === 'lines') reviewWord(issue, 'Plot line ' + (i + 1) + ' line', row.line, V.LINES, V.LINE_ALIAS);
        });
      }
    }
  }

  function isDefinitelyNonList(expr) {
    if (expr == null) return false;
    switch (expr.t) {
      case 'Literal': return !Array.isArray(expr.value);
      case 'TemplateStr': return true;
      case 'ObjectLit': return true;
      case 'Arrow': return true;
      case 'Unary': return expr.op !== 'await';
      case 'Binary': return true;
      case 'Cond': return isDefinitelyNonList(expr.thenBranch) && isDefinitelyNonList(expr.elseBranch);
      default: return false;
    }
  }

  function containsImpureOperation(expr) {
    if (expr == null) return false;
    switch (expr.t) {
      case 'Assign':
      case 'Update':
        return true;
      case 'Literal':
      case 'Ident':
        return false;
      case 'Member':
        return containsImpureOperation(expr.obj) ||
          (expr.computed && expr.propExpr != null && containsImpureOperation(expr.propExpr));
      case 'Call': {
        const callee = expr.callee;
        let mutator = false;
        if (callee.t === 'Member') {
          let key = null;
          if (callee.computed) {
            const v = callee.propExpr != null ? staticExprValue(callee.propExpr) : DYNAMIC_STATIC;
            if (v !== DYNAMIC_STATIC) {
              const d = Expr.displayValue(v);
              key = d != null ? d : String(v);
            }
          } else {
            key = callee.propName != null ? callee.propName : null;
          }
          mutator = ['push', 'pop', 'shift', 'unshift', 'splice'].includes(key) && !isDefinitelyNonList(callee.obj);
        }
        return mutator || containsImpureOperation(callee) ||
          expr.args.some((arg) => containsImpureOperation(arg.k === 'spread' ? arg.arg : arg.expr));
      }
      case 'Unary':
        return containsImpureOperation(expr.arg);
      case 'Binary':
        return containsImpureOperation(expr.left) || containsImpureOperation(expr.right);
      case 'Logical':
        return containsImpureOperation(expr.left) || containsImpureOperation(expr.right);
      case 'Cond':
        return containsImpureOperation(expr.test) || containsImpureOperation(expr.thenBranch) || containsImpureOperation(expr.elseBranch);
      case 'ArrayLit':
        return expr.items.some((arg) => containsImpureOperation(arg.k === 'spread' ? arg.arg : arg.expr));
      case 'ObjectLit':
        return expr.props.some((prop) => {
          if (prop.k === 'spread') return containsImpureOperation(prop.arg);
          return (prop.computed && prop.keyExpr != null && containsImpureOperation(prop.keyExpr)) ||
            containsImpureOperation(prop.value);
        });
      case 'TemplateStr':
        return expr.exprs.some((x) => containsImpureOperation(x));
      case 'Arrow':
        return containsImpureOperation(expr.body);
      case 'Block':
        return expr.body.some((stmt) => containsImpureOperation(stmt));
      case 'IfStmt':
        return containsImpureOperation(expr.test) || containsImpureOperation(expr.thenBranch) ||
          (expr.elseBranch != null && containsImpureOperation(expr.elseBranch));
      case 'ReturnStmt':
        return expr.arg != null && containsImpureOperation(expr.arg);
      case 'LetStmt':
        return expr.init != null && containsImpureOperation(expr.init);
      default:
        return false;
    }
  }

  function validatePlotCallableExpr(expr, label, issue) {
    if (expr != null && expr.t === 'Arrow') {
      if (containsImpureOperation(expr.body)) {
        issue('bad-expression', 'error', label + ' must be pure and cannot modify state');
        return false;
      }
      return true;
    }
    const value = staticExprValue(expr);
    if (value === DYNAMIC_STATIC) return null;
    issue('wrong-type', 'error', label + ' must be a pure arrow function');
    return false;
  }

  function validatePlotFunctionExpr(expr, issue) {
    if (expr.t === 'Arrow') return validatePlotCallableExpr(expr, 'Plot functions entries', issue);
    if (expr.t === 'ObjectLit') {
      let fnExpr = null;
      let ambiguous = false;
      const curve = {};
      for (const prop of expr.props) {
        if (prop.k === 'spread') {
          ambiguous = true;
          continue;
        }
        let key;
        if (prop.computed) {
          const kv = prop.keyExpr != null ? staticExprValue(prop.keyExpr) : DYNAMIC_STATIC;
          if (kv === DYNAMIC_STATIC) {
            ambiguous = true;
            key = null;
          } else {
            const d = Expr.displayValue(kv);
            key = d != null ? d : (kv == null ? null : String(kv));
          }
        } else {
          key = prop.key;
        }
        if (key === 'fn') fnExpr = prop.value;
        else if (key === 'r' || key === 'x' || key === 'y') curve[key] = prop.value;
      }
      if (fnExpr == null && (curve.r || (curve.x && curve.y))) {
        const parts = curve.r ? [curve.r] : [curve.x, curve.y];
        const results = parts.map((part) => validatePlotCallableExpr(part, 'Plot parametric curves', issue));
        return results.includes(false) ? false : results.includes(null) ? null : true;
      }
      if (fnExpr != null) return validatePlotCallableExpr(fnExpr, 'Plot functions fn', issue);
      if (ambiguous) return null;
      issue('missing-prop', 'error', 'Plot functions entries need an fn function');
      return false;
    }
    return validatePlotCallableExpr(expr, 'Plot functions entries', issue);
  }

  function validatePlotFunctions(attr, issue) {
    const expr = attr.k === 'expr' ? attr.expr : null;
    if (expr != null && expr.t === 'ArrayLit') {
      if (expr.items.length === 0) {
        issue('missing-prop', 'error', 'Plot functions must contain at least one function');
        return 0;
      }
      if (expr.items.length > 6) {
        issue('too-many', 'error', 'Plot supports at most 6 functions');
      }
      if (expr.items.some((item) => item.k === 'spread')) return null;
      let dynamic = false;
      let valid = 0;
      for (const item of expr.items) {
        if (item.k !== 'value') continue;
        const r = validatePlotFunctionExpr(item.expr, issue);
        if (r === true) valid++;
        else if (r === null) dynamic = true;
      }
      return dynamic ? null : valid;
    }
    const staticValue = staticAttrValue(attr);
    if (staticValue === DYNAMIC_STATIC) return null;
    if (!Array.isArray(staticValue)) {
      issue('wrong-type', 'error', 'Plot functions must be a list of functions');
      return 0;
    }
    if (staticValue.length === 0) {
      issue('missing-prop', 'error', 'Plot functions must contain at least one function');
      return 0;
    }
    if (staticValue.length > 6) {
      issue('too-many', 'error', 'Plot supports at most 6 functions');
    }
    return 0;
  }

  function validatePlotPoint(value, index, issue) {
    if (isMap(value)) {
      const hasX = Object.prototype.hasOwnProperty.call(value, 'x');
      const x = value.x;
      if (!hasX || x == null) {
        issue('missing-prop', 'error', 'Plot data point ' + (index + 1) + ' needs a numeric x');
      } else if (x === DYNAMIC_STATIC) {
        // dynamic
      } else if (!isPlotCoordinate(x)) {
        issue('wrong-type', 'error', 'Plot data point ' + (index + 1) + ' x must be a finite number');
      }
      if (Object.prototype.hasOwnProperty.call(value, 'y')) {
        const y = value.y;
        if (y != null && y !== DYNAMIC_STATIC && !isPlotCoordinate(y)) {
          issue('wrong-type', 'error', 'Plot data point ' + (index + 1) + ' y must be a finite number or null');
        }
      }
    } else if (Array.isArray(value)) {
      const x = value.length > 0 ? value[0] : null;
      if (value.length === 0 || x == null) {
        issue('missing-prop', 'error', 'Plot data point ' + (index + 1) + ' needs a numeric x');
      } else if (x === DYNAMIC_STATIC) {
        // dynamic
      } else if (!isPlotCoordinate(x)) {
        issue('wrong-type', 'error', 'Plot data point ' + (index + 1) + ' x must be a finite number');
      }
      if (value.length >= 2) {
        const y = value[1];
        if (y != null && y !== DYNAMIC_STATIC && !isPlotCoordinate(y)) {
          issue('wrong-type', 'error', 'Plot data point ' + (index + 1) + ' y must be a finite number or null');
        }
      }
    } else {
      issue('wrong-type', 'error', 'Plot data point ' + (index + 1) + ' must be [x, y] or { x, y }');
    }
  }

  function validatePlotData(attr, hasFunctions, issue) {
    const expr = attr.k === 'expr' ? attr.expr : null;
    if (expr != null && expr.t === 'ArrayLit') {
      if (expr.items.some((item) => item.k === 'spread')) return;
      if (expr.items.length === 0) {
        if (!hasFunctions) issue('missing-prop', 'error', 'Plot data must contain at least one point');
        return;
      }
      if (expr.items.length > 1024) {
        issue('too-many', 'error', 'Plot supports at most 1024 data points');
      }
      expr.items.forEach((item, index) => {
        if (item.k !== 'value') return;
        const value = staticExprValue(item.expr);
        if (value !== DYNAMIC_STATIC) validatePlotPoint(value, index, issue);
      });
      return;
    }
    const staticValue = staticAttrValue(attr);
    if (staticValue === DYNAMIC_STATIC) return;
    if (!Array.isArray(staticValue)) {
      issue('wrong-type', 'error', 'Plot data must be a list of [x, y] points');
      return;
    }
    if (staticValue.length === 0) {
      if (!hasFunctions) issue('missing-prop', 'error', 'Plot data must contain at least one point');
      return;
    }
    if (staticValue.length > 1024) {
      issue('too-many', 'error', 'Plot supports at most 1024 data points');
    }
    staticValue.forEach((item, index) => {
      if (item !== DYNAMIC_STATIC) validatePlotPoint(item, index, issue);
    });
  }

  const DATATABLE_MAX_ROWS = 500;
  const DATATABLE_MAX_COLUMNS = 20;

  function probeTableList(attr, stateExprs) {
    if (attr == null) return { kind: 'dynamic' };
    let expr = null;
    if (attr.k === 'expr') {
      expr = attr.expr.t === 'Ident' ? (stateExprs.get(attr.expr.name) || attr.expr) : attr.expr;
    }
    if (expr != null && expr.t === 'ArrayLit') {
      if (!expr.items.some((item) => item.k === 'spread')) return { kind: 'ast', items: expr.items };
      const value = staticExprValue(expr);
      if (value === DYNAMIC_STATIC) return { kind: 'dynamic' };
      if (Array.isArray(value)) return { kind: 'values', values: value };
      return { kind: 'invalid' };
    }
    const value = expr != null ? staticExprValue(expr) : staticAttrValue(attr);
    if (value === DYNAMIC_STATIC) return { kind: 'dynamic' };
    if (Array.isArray(value)) return { kind: 'values', values: value };
    return { kind: 'invalid' };
  }

  function tableRowIsObject(expr) {
    if (expr == null) return null;
    if (expr.t === 'ObjectLit') return true;
    if (expr.t === 'ArrayLit' || expr.t === 'TemplateStr') return false;
    if (expr.t === 'Literal') return isMap(expr.value);
    if (expr.t === 'Ident' || expr.t === 'Call' || expr.t === 'Member') return null;
    const value = staticExprValue(expr);
    if (value === DYNAMIC_STATIC) return null;
    return isMap(value);
  }

  function tableColumnKeyText(value) {
    if (typeof value === 'string') return value;
    if (typeof value === 'number' || typeof value === 'boolean') return String(value);
    return null;
  }

  function probeTableColumnValue(value) {
    if (value === DYNAMIC_STATIC) return { kind: 'dynamic' };
    if (value == null) return { kind: 'wrong' };
    if (typeof value === 'string') {
      return value.trim() === '' ? { kind: 'wrong' } : { kind: 'key', key: value };
    }
    if (isMap(value)) {
      if (!Object.prototype.hasOwnProperty.call(value, 'key')) return { kind: 'missing' };
      const rawKey = value.key;
      if (rawKey === DYNAMIC_STATIC) return { kind: 'dynamic' };
      if (rawKey == null) return { kind: 'missing' };
      const key = tableColumnKeyText(rawKey);
      if (key == null || key.trim() === '') return { kind: 'wrong' };
      return { kind: 'key', key };
    }
    return { kind: 'wrong' };
  }

  function probeTableColumnObject(expr) {
    if (expr.props.some((prop) => prop.k === 'spread')) return { kind: 'dynamic' };
    let keyExpr = null;
    let ambiguous = false;
    for (const prop of expr.props) {
      if (prop.k !== 'prop') continue;
      let keyName;
      if (prop.computed) {
        const keyValue = prop.keyExpr != null ? staticExprValue(prop.keyExpr) : null;
        if (keyValue === DYNAMIC_STATIC) {
          ambiguous = true;
          keyName = null;
        } else {
          const display = Expr.displayValue(keyValue);
          keyName = display != null ? display : (keyValue == null ? null : String(keyValue));
        }
      } else {
        keyName = prop.key;
      }
      if (keyName === 'key') keyExpr = prop.value;
    }
    if (ambiguous) return { kind: 'dynamic' };
    if (keyExpr == null) return { kind: 'missing' };
    const value = staticExprValue(keyExpr);
    if (value === DYNAMIC_STATIC) return { kind: 'dynamic' };
    if (value == null) return { kind: 'missing' };
    const text = tableColumnKeyText(value);
    if (text == null || text.trim() === '') return { kind: 'wrong' };
    return { kind: 'key', key: text };
  }

  function probeTableColumnExpr(expr) {
    if (expr.t === 'ObjectLit') return probeTableColumnObject(expr);
    return probeTableColumnValue(staticExprValue(expr));
  }

  function validateTableColumnEntries(count, probeAt, issue) {
    const seen = new Set();
    let wrongReported = false;
    let missingReported = false;
    for (let index = 0; index < count; index++) {
      const probe = probeAt(index);
      if (probe.kind === 'key') {
        if (seen.has(probe.key)) {
          issue('duplicate-name', 'warning', '<DataTable> columns declares "' + probe.key + '" more than once');
        } else {
          seen.add(probe.key);
        }
      } else if (probe.kind === 'missing') {
        if (!missingReported) {
          issue('missing-prop', 'error', '<DataTable> column ' + (index + 1) + ' needs a key');
          missingReported = true;
        }
      } else if (probe.kind === 'wrong') {
        if (!wrongReported) {
          issue('wrong-type', 'error', '<DataTable> column ' + (index + 1) + ' must be a non-empty string or { key, label } object');
          wrongReported = true;
        }
      }
    }
  }

  function validateDataTable(node, stateExprs, issue) {
    const dataAttr = effectivePropAttr(node, 'data');
    const columnsAttr = effectivePropAttr(node, 'columns');
    const dataProbe = dataAttr != null ? probeTableList(dataAttr, stateExprs) : null;

    if (dataProbe != null) {
      if (dataProbe.kind === 'invalid') {
        issue('wrong-type', 'error', '<DataTable> data must be a list of row objects');
      } else if (dataProbe.kind === 'ast') {
        const count = dataProbe.items.length;
        if (count > DATATABLE_MAX_ROWS) {
          issue('too-many', 'error', '<DataTable> supports at most ' + DATATABLE_MAX_ROWS + ' rows (got ' + count + ')');
        } else {
          let reported = false;
          dataProbe.items.forEach((arg, index) => {
            if (arg.k !== 'value' || reported) return;
            if (tableRowIsObject(arg.expr) === false) {
              issue('wrong-type', 'error', '<DataTable> data row ' + (index + 1) + ' must be an object');
              reported = true;
            }
          });
        }
      } else if (dataProbe.kind === 'values') {
        const count = dataProbe.values.length;
        if (count > DATATABLE_MAX_ROWS) {
          issue('too-many', 'error', '<DataTable> supports at most ' + DATATABLE_MAX_ROWS + ' rows (got ' + count + ')');
        } else {
          let reported = false;
          dataProbe.values.forEach((item, index) => {
            if (item === DYNAMIC_STATIC || reported) return;
            if (!isMap(item)) {
              issue('wrong-type', 'error', '<DataTable> data row ' + (index + 1) + ' must be an object');
              reported = true;
            }
          });
        }
      }
    }

    const columnsProbe = columnsAttr != null ? probeTableList(columnsAttr, stateExprs) : null;
    if (columnsProbe != null) {
      if (columnsProbe.kind === 'invalid') {
        issue('wrong-type', 'error', '<DataTable> columns must be a list of strings or { key, label } objects');
      } else if (columnsProbe.kind === 'ast') {
        const items = columnsProbe.items;
        const count = items.length;
        if (count === 0) {
          issue('missing-prop', 'error', '<DataTable> columns must contain at least one column');
        }
        if (count > DATATABLE_MAX_COLUMNS) {
          issue('too-many', 'error', '<DataTable> supports at most ' + DATATABLE_MAX_COLUMNS + ' columns (got ' + count + ')');
        }
        const inspect = Math.min(count, DATATABLE_MAX_COLUMNS + 1);
        validateTableColumnEntries(
          inspect,
          (index) => {
            const arg = items[index];
            return arg.k === 'value' ? probeTableColumnExpr(arg.expr) : { kind: 'dynamic' };
          },
          issue,
        );
        for (let index = 0; index < inspect; index++) {
          const arg = items[index];
          if (arg.k !== 'value' || arg.expr.t !== 'ObjectLit') continue;
          for (const prop of arg.expr.props) {
            if (prop.k !== 'prop' || prop.computed) continue;
            if (prop.key === 'format') {
              validatePlotCallableExpr(prop.value, 'DataTable column format', issue);
            } else if (prop.key === 'color' && prop.value.t === 'Arrow') {
              validatePlotCallableExpr(prop.value, 'DataTable column color', issue);
            }
          }
        }
      } else if (columnsProbe.kind === 'values') {
        const values = columnsProbe.values;
        const count = values.length;
        if (count === 0) {
          issue('missing-prop', 'error', '<DataTable> columns must contain at least one column');
        }
        if (count > DATATABLE_MAX_COLUMNS) {
          issue('too-many', 'error', '<DataTable> supports at most ' + DATATABLE_MAX_COLUMNS + ' columns (got ' + count + ')');
        }
        const inspect = Math.min(count, DATATABLE_MAX_COLUMNS + 1);
        validateTableColumnEntries(inspect, (index) => probeTableColumnValue(values[index]), issue);
      }
    } else if (dataProbe != null) {
      let firstRow = null;
      if (dataProbe.kind === 'ast') {
        const first = dataProbe.items.length > 0 ? dataProbe.items[0] : null;
        if (first != null && first.k === 'value') {
          const value = staticExprValue(first.expr);
          if (value !== DYNAMIC_STATIC) firstRow = value;
        }
      } else if (dataProbe.kind === 'values' && dataProbe.values.length > 0) {
        const value = dataProbe.values[0];
        if (value !== DYNAMIC_STATIC) firstRow = value;
      }
      if (isMap(firstRow)) {
        const count = Object.keys(firstRow).length;
        if (count === 0) {
          issue('missing-prop', 'error', '<DataTable> needs at least one column');
        } else if (count > DATATABLE_MAX_COLUMNS) {
          issue('too-many', 'error', '<DataTable> supports at most ' + DATATABLE_MAX_COLUMNS + ' columns (got ' + count + ')');
        }
      }
    }
  }

  function hasMeaningfulChildren(nodes) {
    return (nodes || []).some((node) => {
      switch (node.t) {
        case 'Markdown': return node.text.trim() !== '';
        case 'Text': return node.value.trim() !== '';
        case 'ExprNode':
        case 'ArtifactRef':
        case 'LegacyBlock':
        case 'LegacyHtmlWidget':
          return true;
        case 'ConstNode':
          return false;
        case 'Scoped':
          return hasMeaningfulChildren(node.children);
        case 'IfNode':
          return node.branches.some((b) => hasMeaningfulChildren(b.children));
        case 'EachNode':
          return hasMeaningfulChildren(node.children) ||
            (node.empty != null && hasMeaningfulChildren(node.empty));
        case 'Element':
          return !Tags.DECLARATION_TAGS.has(node.name);
        default:
          return false;
      }
    });
  }

  function collectIdentRefs(expr, out, shadowed) {
    if (expr == null) return;
    switch (expr.t) {
      case 'Ident':
        if (!shadowed.has(expr.name)) out.add(expr.name);
        break;
      case 'Member':
        collectIdentRefs(expr.obj, out, shadowed);
        if (expr.computed && expr.propExpr != null) collectIdentRefs(expr.propExpr, out, shadowed);
        break;
      case 'Call':
        collectIdentRefs(expr.callee, out, shadowed);
        expr.args.forEach((a) => collectIdentRefs(a.k === 'spread' ? a.arg : a.expr, out, shadowed));
        break;
      case 'Unary':
        collectIdentRefs(expr.arg, out, shadowed);
        break;
      case 'Binary':
      case 'Logical':
        collectIdentRefs(expr.left, out, shadowed);
        collectIdentRefs(expr.right, out, shadowed);
        break;
      case 'Cond':
        collectIdentRefs(expr.test, out, shadowed);
        collectIdentRefs(expr.thenBranch, out, shadowed);
        collectIdentRefs(expr.elseBranch, out, shadowed);
        break;
      case 'ArrayLit':
        expr.items.forEach((a) => collectIdentRefs(a.k === 'spread' ? a.arg : a.expr, out, shadowed));
        break;
      case 'ObjectLit':
        expr.props.forEach((p) => {
          if (p.k === 'spread') collectIdentRefs(p.arg, out, shadowed);
          else {
            if (p.computed && p.keyExpr != null) collectIdentRefs(p.keyExpr, out, shadowed);
            collectIdentRefs(p.value, out, shadowed);
          }
        });
        break;
      case 'TemplateStr':
        expr.exprs.forEach((x) => collectIdentRefs(x, out, shadowed));
        break;
      case 'Arrow': {
        const next = new Set(shadowed);
        expr.params.forEach((p) => {
          if (p.k === 'ident') next.add(p.name);
          else p.names.forEach((n) => next.add(n));
        });
        collectIdentRefs(expr.body, out, next);
        break;
      }
      case 'Block': {
        const next = new Set(shadowed);
        expr.body.forEach((s) => {
          if (s.t === 'LetStmt') {
            if (s.init != null) collectIdentRefs(s.init, out, next);
            if (s.pattern.k === 'ident') next.add(s.pattern.name);
            else s.pattern.names.forEach((n) => next.add(n));
          } else {
            collectIdentRefs(s, out, next);
          }
        });
        break;
      }
      case 'IfStmt':
        collectIdentRefs(expr.test, out, shadowed);
        collectIdentRefs(expr.thenBranch, out, shadowed);
        if (expr.elseBranch != null) collectIdentRefs(expr.elseBranch, out, shadowed);
        break;
      case 'ReturnStmt':
        if (expr.arg != null) collectIdentRefs(expr.arg, out, shadowed);
        break;
      case 'Assign':
        collectIdentRefs(expr.value, out, shadowed);
        break;
      case 'Update':
        collectIdentRefs(expr.target, out, shadowed);
        break;
      case 'LetStmt':
        if (expr.init != null) collectIdentRefs(expr.init, out, shadowed);
        break;
      default:
        break;
    }
  }

  function check(source) {
    const prepared = Parser.prepare(source);
    const text = prepared.text;
    const doc = Parser.parse(text, false);
    const issues = [];

    function add(code, severity, msg, pos, hint = null) {
      const [l, c] = Parser.locate(text, pos);
      issues.push({
        code,
        severity,
        message: msg,
        hint: hint == null ? null : hint,
        line: l + prepared.lineOffset,
        column: c,
      });
    }

    const stateDecls = new Map();
    const stateStaticVals = new Map();
    const stateStaticExprs = new Map();
    const deriveDecls = new Map();
    const templates = new Set();
    const clockDecls = new Map();
    const queryIntoNames = new Map();

    function collectDecls(nodes) {
      for (const node of nodes) {
        if (node.t === 'IfNode') {
          node.branches.forEach((b) => collectDecls(b.children));
        } else if (node.t === 'Element') {
          if (node.origin === 'TAG' && !node.svg) {
            if (node.name === 'state') {
              node.attrs.forEach((a) => {
                if (a.name === 'persist' || a.name === 'scope' || a.name === '...') return;
                if (stateScope(node) === 'LOCAL') return;
                if (stateDecls.has(a.name)) {
                  add('duplicate-name', 'warning', '"' + a.name + '" is declared twice', node.pos);
                } else {
                  stateDecls.set(a.name, node.pos);
                  if (a.value.k === 'static') {
                    stateStaticVals.set(a.name, a.value.value);
                    stateStaticExprs.set(a.name, { t: 'Literal', value: a.value.value });
                  } else if (a.value.k === 'expr') {
                    stateStaticExprs.set(a.name, a.value.expr);
                    const sv = staticExprValue(a.value.expr);
                    if (sv !== DYNAMIC_STATIC && sv != null) {
                      stateStaticVals.set(a.name, sv);
                    }
                  }
                }
              });
            } else if (node.name === 'query') {
              if (node.attrs.some((a) => a.name === 'source')) {
                function fixed(key) {
                  const attr = effectivePropAttr(node, key);
                  return attr && attr.k === 'static' ? String(attr.value == null ? '' : attr.value).trim() : null;
                }
                const into = fixed('into');
                if (fixed('source') !== 'clock' || !into ||
                  !/^[\p{L}_$][\p{L}\p{N}_$]*$/u.test(into) ||
                  node.attrs.some((a) => a.name === 'artifact') ||
                  (node.attrs.some((a) => a.name === 'refresh') && !['minute', 'second'].includes(fixed('refresh')))) {
                  add('bad-expression', 'error', 'Use <query source="clock" into="now" refresh="minute" /> or refresh="second"', node.pos);
                } else if (clockDecls.has(into)) {
                  add('duplicate-name', 'warning', 'Clock "' + into + '" is declared twice', node.pos);
                } else if (clockDecls.size >= 8) {
                  add('bad-expression', 'error', 'At most 8 clocks are supported per rikka-ui surface', node.pos);
                } else {
                  clockDecls.set(into, node.pos);
                }
              } else if (node.attrs.some((a) => a.name === 'artifact')) {
                const artifactAttrNode = node.attrs.find((a) => a.name === 'artifact');
                const artifactAttr = artifactAttrNode ? artifactAttrNode.value : null;
                const artifactStatic = staticAttrValue(artifactAttr);
                const artifactText = artifactStatic == null ? '' : String(artifactStatic == null ? '' : artifactStatic).trim();
                const artifactUsable = artifactStatic === DYNAMIC_STATIC || artifactText !== '';
                const intoAttr = node.attrs.find((a) => a.name === 'into');
                const intoStatic = staticAttrValue(intoAttr ? intoAttr.value : null);
                if (artifactUsable && intoStatic !== DYNAMIC_STATIC && intoStatic != null) {
                  const into = String(intoStatic).trim();
                  if (into !== '') queryIntoNames.set(into, node.pos);
                }
              }
            } else if (node.name === 'derive') {
              node.attrs.forEach((a) => {
                if (a.value.k !== 'expr') {
                  add('bad-expression', 'error', '<derive> "' + a.name + '" must be an expression in braces', node.pos);
                } else {
                  if (deriveDecls.has(a.name)) {
                    add('duplicate-name', 'warning', '"' + a.name + '" is declared twice', node.pos);
                  }
                  deriveDecls.set(a.name, { expr: a.value.expr, pos: node.pos });
                }
              });
            } else if (node.name === 'define') {
              const nameAttr = node.attrs.find((a) => a.name === 'name');
              const n = nameAttr && nameAttr.value.k === 'static' ? nameAttr.value.value : null;
              if (n != null && String(n).trim() !== '' && Tags.isComponentName(String(n))) templates.add(String(n));
            } else {
              collectDecls(node.children);
            }
          }
        }
      }
    }
    collectDecls(doc.children);

    for (const [name, pos] of clockDecls) {
      if (stateDecls.has(name) || deriveDecls.has(name) || queryIntoNames.has(name)) {
        add('duplicate-name', 'warning', 'Clock "' + name + '" collides with another declaration', pos);
      }
    }
    for (const [name, pair] of deriveDecls) {
      if (stateDecls.has(name)) {
        add('duplicate-name', 'warning', 'Derived value "' + name + '" collides with a state name', pair.pos);
      }
    }

    // Circular derive dependencies
    const deriveDeps = new Map();
    for (const [name, pair] of deriveDecls) {
      const refs = new Set();
      if (pair.expr.t !== 'Arrow') collectIdentRefs(pair.expr, refs, new Set());
      deriveDeps.set(name, new Set(Array.from(refs).filter((r) => deriveDecls.has(r))));
    }
    const visiting = new Set();
    const visited = new Set();
    const cycleReported = new Set();
    function dfsDerive(name, stack) {
      if (visited.has(name)) return;
      if (visiting.has(name)) {
        const startIdx = Math.max(0, stack.indexOf(name));
        const chain = stack.slice(startIdx).concat([name]);
        for (const m of chain) {
          if (!cycleReported.has(m)) {
            cycleReported.add(m);
            const dp = deriveDecls.get(m);
            add(
              'bad-expression',
              'error',
              'Derived value "' + m + '" has a circular dependency (' + chain.join(' -> ') + ')',
              dp ? dp.pos : 0,
              'Break the cycle so each <derive> depends only on <state> or earlier <derive> values.',
            );
          }
        }
        return;
      }
      visiting.add(name);
      stack.push(name);
      for (const dep of deriveDeps.get(name) || []) dfsDerive(dep, stack);
      stack.pop();
      visiting.delete(name);
      visited.add(name);
    }
    for (const name of deriveDecls.keys()) dfsDerive(name, []);

    let drawn = false;

    function walk(nodes) {
      for (const node of nodes) {
        switch (node.t) {
          case 'Markdown':
            if (node.text.trim() !== '') drawn = true;
            break;
          case 'Text':
            if (node.value.trim() !== '') drawn = true;
            break;
          case 'ExprNode':
          case 'LegacyHtmlWidget':
          case 'LegacyBlock':
          case 'ArtifactRef':
            drawn = true;
            break;
          case 'ConstNode':
            break;
          case 'Scoped':
            walk(node.children);
            break;
          case 'IfNode':
            node.branches.forEach((b) => walk(b.children));
            break;
          case 'EachNode':
            walk(node.children);
            if (node.empty != null) walk(node.empty);
            break;
          case 'Element': {
            const tag = node.name;
            if (node.svg && tag === 'style') {
              add('blocked-style', 'error', '<style> inside <svg> is forbidden in declarative rikka-ui', node.pos);
              break;
            }
            if (!node.svg && tag === 'style') {
              add('blocked-style', 'error', '<style> raw CSS block is forbidden in declarative rikka-ui', node.pos);
              break;
            }
            if (!node.svg && Tags.DECLARATION_TAGS.has(tag)) break;
            drawn = true;

            if (!node.svg && Tags.HTML_TAGS.has(tag) && !Tags.PRIMITIVE_TAGS.has(tag)) {
              add(
                'blocked-html',
                'error',
                'Raw HTML tag <' + tag + '> is forbidden in declarative rikka-ui',
                node.pos,
                'Use semantic declarative tags (<card>, <box>, <row>, <grid>, <text>, <badge>, <Button>) instead.',
              );
              walk(node.children);
              break;
            }
            if (Tags.isComponentName(tag) && !Tags.ALL_COMPONENTS.has(tag) && !templates.has(tag)) {
              let lowerHint = null;
              if (Tags.PRIMITIVE_TAGS.has(tag.toLowerCase())) {
                lowerHint = 'Write <' + tag.toLowerCase() + '> in lowercase.';
              }
              add('unknown-component', 'error', '<' + tag + '> is not a known rikka-ui component', node.pos, lowerHint);
            }
            if (!node.svg && (tag === 'DiscreteSlider' || tag === 'ContinuousSlider')) {
              add('deprecated-component', 'warning', '<' + tag + '> is unified into <Slider>; use <Slider> with step="any" / scale / bounds / snaps / fit', node.pos);
            }

            const knownProps = !node.svg ? KNOWN_PROPS[tag] : null;
            const knownEvents = node.svg ? KNOWN_EVENTS.svg : KNOWN_EVENTS[tag];

            for (const a of node.attrs) {
              const an = a.name;
              if (an === 'class' || an === 'className' || an === 'style' ||
                an.startsWith('class:') || an.startsWith('style:')) {
                add('blocked-style', 'error', 'Raw CSS attribute "' + an + '" on <' + tag + '> is forbidden', node.pos);
                continue;
              }
              const lowerAn = an.toLowerCase();
              if (['href', 'xlink:href', 'src', 'poster'].includes(lowerAn)) {
                const candidate = extractLeadingUrlPrefix(a.value);
                if (candidate != null && isBlockedUrl(candidate)) {
                  add('blocked-url', 'error', an + ' on <' + tag + '> uses a blocked URL scheme', node.pos);
                }
              }
              const isEventAttr = an.startsWith('on:') || /^on[A-Z]/.test(an);
              if (isEventAttr && a.value.k !== 'expr') {
                add('bad-handler', 'error', 'Handler "' + an + '" on <' + tag + '> must be in braces {\u2026}', node.pos);
              }
              if (an !== '...' && !templates.has(tag)) {
                if (isEventAttr) {
                  const evName = an.startsWith('on:') ? an.slice(3).toLowerCase() : an.slice(2).toLowerCase();
                  if (knownEvents && !knownEvents.has(evName)) {
                    add('unknown-prop', 'warning', 'Event "' + an + '" is not supported on <' + tag + '>', node.pos);
                  } else if (!node.svg && knownProps && !knownEvents) {
                    add('unknown-prop', 'warning', 'Event "' + an + '" is not supported on <' + tag + '>', node.pos);
                  }
                } else if (!node.svg && knownProps) {
                  const baseProp = an.startsWith('bind:') ? an.slice(5) : an;
                  if (!UNIVERSAL_PROPS.has(baseProp) && !knownProps.has(baseProp)) {
                    add('unknown-prop', 'warning', 'Unknown attribute "' + an + '" on <' + tag + '> will be ignored', node.pos);
                  }
                }
              }
              let enumAllowed = null;
              if (['image', 'SearchImage', 'Media'].includes(tag)) {
                if (an === 'ratio') enumAllowed = ['auto', '16:9', '4:3', '3:2', '1:1', '2:3'];
                else if (an === 'fit') enumAllowed = ['contain', 'cover'];
                else enumAllowed = ENUM_PROPS[tag + '|' + an] || null;
              } else {
                enumAllowed = ENUM_PROPS[tag + '|' + an] || null;
              }
              if (enumAllowed != null && a.value.k === 'static') {
                const sv = String(a.value.value);
                if (!enumAllowed.includes(sv)) {
                  add(
                    'wrong-type',
                    'error',
                    '<' + tag + '> takes ' + enumAllowed.join(' | ') + ' for "' + an + '" (got "' + sv + '")',
                    node.pos,
                  );
                }
              }
            }

            let alternatives = [];
            if (!node.svg) {
              if (tag === 'Plot') alternatives = ['functions', 'data', 'fn', 'series'];
              else if (tag === 'Media' || tag === 'image') alternatives = ['ref', 'src'];
            }
            if (alternatives.length > 0 &&
              !node.attrs.some((a) => alternatives.includes(a.name.replace(/^bind:/, '')) || a.name === '...')) {
              add('missing-prop', 'error', '<' + tag + '> requires ' + alternatives.join(' or '), node.pos);
            }
            const required = REQUIRED_PROPS[tag];
            if (required) {
              for (const req of required) {
                const hasProp = node.attrs.some((a) => a.name === req || a.name === 'bind:' + req || a.name === '...');
                if (!hasProp) add('missing-prop', 'error', '<' + tag + '> requires "' + req + '"', node.pos);
              }
            }

            const structuralIssue = (code, severity, message) => add(code, severity, message, node.pos);
            function requireNonBlankStaticProperty(prop) {
              const attr = effectivePropAttr(node, prop);
              if (attr == null) return;
              const value = staticAttrValue(attr);
              if (value === DYNAMIC_STATIC) return;
              let text = '';
              if (typeof value === 'string') text = value.trim();
              else if (typeof value === 'number' && Number.isFinite(value)) {
                const d = Expr.displayValue(value);
                text = d == null ? '' : d.trim();
              }
              if (text === '') {
                add('missing-prop', 'error', '<' + tag + '> "' + prop + '" must not be empty', node.pos);
              }
            }

            if (!node.svg && !node.attrs.some((a) => a.name === '...')) {
              if (tag === 'Flow' || tag === 'Tree') {
                const nodesAttr = effectivePropAttr(node, 'nodes');
                if (nodesAttr != null) {
                  const ids = validateDiagramNodeList(tag, 'nodes', staticAttrValue(nodesAttr), true, structuralIssue);
                  const edgesAttr = effectivePropAttr(node, 'edges');
                  if (edgesAttr != null) {
                    validateDiagramEdgeList(tag, 'edges', staticAttrValue(edgesAttr), ids, false, structuralIssue);
                  }
                  reviewGraphStyle(tag, node, staticAttrValue(nodesAttr), edgesAttr && staticAttrValue(edgesAttr), structuralIssue);
                }
                if (hasMeaningfulChildren(node.children)) {
                  add('unexpected-children', 'error', '<' + tag + '> ignores child content; place text outside the diagram or use alt', node.pos);
                }
              } else if (tag === 'Sequence') {
                const participantsAttr = effectivePropAttr(node, 'participants');
                const pVal = participantsAttr != null ? staticAttrValue(participantsAttr) : null;
                const ids = participantsAttr != null
                  ? validateDiagramNodeList(tag, 'participants', pVal, false, structuralIssue)
                  : null;
                if (Array.isArray(pVal)) {
                  if (pVal.length > 12 && pVal.length <= 64) {
                    structuralIssue('too-many', 'error', '<Sequence> supports at most 12 participants');
                  }
                  reviewNodeStyle(tag, pVal, structuralIssue);
                }
                const messagesAttr = effectivePropAttr(node, 'messages');
                if (messagesAttr != null) {
                  validateSequenceMessages(staticAttrValue(messagesAttr), ids, structuralIssue);
                }
                if (hasMeaningfulChildren(node.children)) {
                  add('unexpected-children', 'error', '<' + tag + '> ignores child content; place text outside the diagram or use alt', node.pos);
                }
              } else if (tag === 'Plot') {
                const fnAttr = effectivePropAttr(node, 'fn');
                if (fnAttr != null) {
                  const fnExpr = fnAttr.k === 'expr' ? fnAttr.expr : null;
                  if (fnExpr != null) {
                    validatePlotCallableExpr(fnExpr, 'Plot fn', structuralIssue);
                  } else {
                    const value = staticAttrValue(fnAttr);
                    if (value !== DYNAMIC_STATIC) {
                      add('wrong-type', 'error', 'Plot fn must be a pure arrow function', node.pos);
                    }
                  }
                }
                const functionsAttr = effectivePropAttr(node, 'functions');
                const functions = functionsAttr != null ? validatePlotFunctions(functionsAttr, structuralIssue) : null;
                const seriesAttr = effectivePropAttr(node, 'series');
                if (seriesAttr != null) validatePlotSeries(staticAttrValue(seriesAttr), structuralIssue);
                reviewPlotStyle(node, structuralIssue);
                const hasFunctions = fnAttr != null || seriesAttr != null || (functionsAttr != null && (functions == null || functions > 0));
                const dataAttr = effectivePropAttr(node, 'data');
                if (dataAttr != null) validatePlotData(dataAttr, hasFunctions, structuralIssue);
                for (const axis of ['domain', 'range']) {
                  const attr = effectivePropAttr(node, axis);
                  if (attr == null) continue;
                  const value = staticAttrValue(attr);
                  if (value === DYNAMIC_STATIC) continue;
                  if (!Array.isArray(value)) {
                    add('wrong-type', 'error', 'Plot ' + axis + ' needs [minimum, maximum]', node.pos);
                    continue;
                  }
                  if (value.length !== 2) {
                    add('invalid-range', 'error', 'Plot ' + axis + ' needs [minimum, maximum] in increasing order', node.pos);
                    continue;
                  }
                  const low = value[0];
                  const high = value[1];
                  if (low !== DYNAMIC_STATIC && high !== DYNAMIC_STATIC) {
                    const lo = typeof low === 'number' ? low : NaN;
                    const hi = typeof high === 'number' ? high : NaN;
                    if (!Number.isFinite(lo) || !Number.isFinite(hi) || lo >= hi) {
                      add('invalid-range', 'error', 'Plot ' + axis + ' needs [minimum, maximum] in increasing order', node.pos);
                    }
                  }
                }
                if (hasMeaningfulChildren(node.children)) {
                  add('unexpected-children', 'error', '<Plot> ignores child content; place text outside the plot or use alt', node.pos);
                }
              } else if (tag === 'Media' || tag === 'image') {
                if (effectivePropAttr(node, 'ref') != null) requireNonBlankStaticProperty('ref');
                else requireNonBlankStaticProperty('src');
              } else if (tag === 'SearchImage') {
                requireNonBlankStaticProperty('query');
              } else if (tag === 'DataTable') {
                validateDataTable(node, stateStaticExprs, structuralIssue);
              } else if (tag === 'Chart') {
                const fmtAttr = effectivePropAttr(node, 'format');
                if (fmtAttr != null && fmtAttr.k === 'expr') validatePlotCallableExpr(fmtAttr.expr, 'Chart format', structuralIssue);
                const colAttr = effectivePropAttr(node, 'color');
                if (colAttr != null && colAttr.k === 'expr' && colAttr.expr.t === 'Arrow') {
                  validatePlotCallableExpr(colAttr.expr, 'Chart color', structuralIssue);
                }
              } else if (tag === 'TextInput') {
                const fitAttr = effectivePropAttr(node, 'fit');
                if (fitAttr != null && fitAttr.k === 'expr') validatePlotCallableExpr(fitAttr.expr, 'TextInput fit', structuralIssue);
              }
              if (tag === 'Plot') {
                const fitAttr = effectivePropAttr(node, 'fit');
                if (fitAttr != null && fitAttr.k === 'expr') validatePlotCallableExpr(fitAttr.expr, 'Plot fit', structuralIssue);
              }
            }

            if (['Stepper', 'Slider', 'DiscreteSlider', 'ContinuousSlider', 'Gauge'].includes(tag) && !node.attrs.some((a) => a.name === '...')) {
              const rawMinAttr = effectivePropAttr(node, 'min');
              const rawMaxAttr = effectivePropAttr(node, 'max');
              const rawValueAttr = effectivePropAttr(node, 'value');
              const rawStepAttr = effectivePropAttr(node, 'step');
              const scaleAttr = effectivePropAttr(node, 'scale');
              const boundsAttr = effectivePropAttr(node, 'bounds');
              const snapsAttr = effectivePropAttr(node, 'snaps');
              const snapToAttr = effectivePropAttr(node, 'snapTo');
              const fitAttr = effectivePropAttr(node, 'fit');

              const stepStaticVal = rawStepAttr != null ? staticAttrValue(rawStepAttr) : null;
              const stepIsAny = typeof stepStaticVal === 'string' && stepStaticVal.trim().toLowerCase() === 'any';
              const scaleStaticVal = scaleAttr != null ? staticAttrValue(scaleAttr) : null;
              const scaleIsFn = scaleAttr != null && scaleAttr.k === 'expr' && scaleAttr.expr.t === 'Arrow';
              const isLogScale = typeof scaleStaticVal === 'string' && scaleStaticVal.trim().toLowerCase() === 'log';
              const snapsIsFn = (snapsAttr != null && snapsAttr.k === 'expr' &&
                (snapsAttr.expr.t === 'Arrow' || (snapsAttr.expr.t === 'ArrayLit' && snapsAttr.expr.items.some((it) => it.k === 'value' && it.expr.t === 'Arrow')))) ||
                snapToAttr != null;

              const staticValueAttr = staticNumber(rawValueAttr);
              let staticValAny = rawValueAttr != null ? staticAttrValue(rawValueAttr) : null;
              if (staticValAny === DYNAMIC_STATIC && rawValueAttr && rawValueAttr.k === 'expr' && rawValueAttr.expr.t === 'Ident' && stateStaticVals.has(rawValueAttr.expr.name)) {
                staticValAny = stateStaticVals.get(rawValueAttr.expr.name);
              }
              const rawCur = rawValueAttr == null ? 0 : staticValueAttr;
              const stepperMinDefault = (rawCur != null && Number.isFinite(rawCur) && rawCur < 1) ? Math.min(0, rawCur) : 0;
              const minStatic = staticNumber(rawMinAttr);
              const maxStatic = staticNumber(rawMaxAttr);
              function fallbackMin() {
                if (tag === 'Stepper') return rawCur == null ? null : stepperMinDefault;
                return 0;
              }
              let effectiveMin;
              if (rawMinAttr == null) effectiveMin = fallbackMin();
              else if (minStatic == null) effectiveMin = null;
              else if (!Number.isFinite(minStatic)) effectiveMin = fallbackMin();
              else effectiveMin = minStatic;
              let effectiveMax;
              if (rawMaxAttr == null) effectiveMax = tag === 'Stepper' ? 99 : 100;
              else if (maxStatic == null) effectiveMax = null;
              else if (!Number.isFinite(maxStatic)) effectiveMax = tag === 'Stepper' ? 99 : 100;
              else effectiveMax = maxStatic;
              const strictRange = tag === 'ContinuousSlider' || stepIsAny || isLogScale || scaleIsFn;
              if (effectiveMin != null && effectiveMax != null && (strictRange ? effectiveMin >= effectiveMax : effectiveMin > effectiveMax)) {
                add(
                  'invalid-range',
                  'error',
                  '<' + tag + '> min (' + Expr.formatNum(effectiveMin) + ') must be ' + (strictRange ? 'less than' : 'less than or equal to') + ' max (' + Expr.formatNum(effectiveMax) + ')',
                  node.pos,
                  tag === 'Stepper'
                    ? 'Set min <= max; when min is above 99 provide an explicit max.'
                    : (strictRange ? 'Set min < max.' : 'Set min <= max.'),
                );
              } else if (effectiveMin != null && effectiveMax != null && rawValueAttr != null) {
                if (Array.isArray(staticValAny)) {
                  const a = typeof staticValAny[0] === 'number' && Number.isFinite(staticValAny[0]) ? staticValAny[0] : null;
                  const b = typeof staticValAny[1] === 'number' && Number.isFinite(staticValAny[1]) ? staticValAny[1] : null;
                  if (staticValAny.length !== 2) {
                    add('invalid-range', 'error', '<' + tag + '> interval value must be a 2-number array [start, end]', node.pos);
                  } else if (a != null && b != null) {
                    if (a > b) add('invalid-range', 'warning', '<' + tag + '> interval [' + Expr.formatNum(a) + ', ' + Expr.formatNum(b) + '] is inverted and will be sorted', node.pos);
                    if (a < effectiveMin || b > effectiveMax) {
                      add('value-out-of-range', 'warning', '<' + tag + '> interval is outside ' + Expr.formatNum(effectiveMin) + '..' + Expr.formatNum(effectiveMax), node.pos);
                    }
                  }
                } else if (staticValueAttr != null && Number.isFinite(staticValueAttr) &&
                  (staticValueAttr < effectiveMin || staticValueAttr > effectiveMax)) {
                  add(
                    'value-out-of-range',
                    'warning',
                    '<' + tag + '> value (' + Expr.formatNum(staticValueAttr) + ') is outside ' +
                      Expr.formatNum(effectiveMin) + '..' + Expr.formatNum(effectiveMax),
                    node.pos,
                    'The control clamps out-of-range values; keep value within min..max.',
                  );
                }
              }

              const isSliderTag = tag === 'Slider' || tag === 'DiscreteSlider' || tag === 'ContinuousSlider';
              if (tag === 'ContinuousSlider' && rawStepAttr != null && !stepIsAny) {
                add('ignored-prop', 'warning', '<ContinuousSlider> is continuous and does not use numeric step; use <Slider step="any"> or <Slider step={n}>', node.pos);
              } else if (tag !== 'Gauge' && rawStepAttr != null && !stepIsAny) {
                const staticStep = staticNumber(rawStepAttr);
                if (staticStep != null && (!Number.isFinite(staticStep) || staticStep <= 0)) {
                  add(
                    'invalid-step',
                    'warning',
                    '<' + tag + '> step must be a finite number greater than 0 or "any"',
                    node.pos,
                    'Invalid step values fall back to 1 at runtime.',
                  );
                } else if (isSliderTag && staticStep != null && effectiveMin != null && effectiveMax != null &&
                  effectiveMax > effectiveMin && staticStep > (effectiveMax - effectiveMin) + 1e-9) {
                  add(
                    'invalid-step',
                    'warning',
                    '<' + tag + '> step (' + Expr.formatNum(staticStep) + ') exceeds range span (' + Expr.formatNum(effectiveMax - effectiveMin) + ')',
                    node.pos,
                    'Use a smaller step or step="any" for continuous values.',
                  );
                }
              } else if (tag === 'Slider' && rawStepAttr == null && !isLogScale && !scaleIsFn && boundsAttr == null && !snapsIsFn &&
                effectiveMin != null && effectiveMax != null && effectiveMax > effectiveMin && (effectiveMax - effectiveMin) <= 1.0) {
                add(
                  'invalid-step',
                  'warning',
                  '<Slider> range span (' + Expr.formatNum(effectiveMax - effectiveMin) + ') is <= 1 with default step 1; add step="any" for continuous values or a smaller step',
                  node.pos,
                );
              }

              if (isSliderTag) {
                if (isLogScale && effectiveMin != null && effectiveMin <= 0) {
                  add('invalid-range', 'error', '<' + tag + '> scale="log" requires min > 0', node.pos);
                }
                if (scaleAttr != null && scaleAttr.k === 'expr') {
                  if (scaleAttr.expr.t === 'Arrow') {
                    validatePlotCallableExpr(scaleAttr.expr, tag + ' scale', structuralIssue);
                  }
                }
                if (snapsAttr != null && snapsAttr.k === 'expr') {
                  if (snapsAttr.expr.t === 'Arrow') validatePlotCallableExpr(snapsAttr.expr, tag + ' snaps', structuralIssue);
                  else if (snapsAttr.expr.t === 'ArrayLit') {
                    for (const it of snapsAttr.expr.items) {
                      if (it.k === 'value' && it.expr.t === 'Arrow') validatePlotCallableExpr(it.expr, tag + ' snaps entries', structuralIssue);
                    }
                  }
                }
                if (snapToAttr != null) {
                  add('deprecated-prop', 'warning', '<' + tag + '> snapTo is merged into snaps; prefer snaps={fn}', node.pos);
                  if (snapToAttr.k === 'expr') {
                    if (snapToAttr.expr.t === 'Arrow') validatePlotCallableExpr(snapToAttr.expr, tag + ' snapTo', structuralIssue);
                    else if (snapToAttr.expr.t === 'ArrayLit') {
                      for (const it of snapToAttr.expr.items) {
                        if (it.k === 'value') validatePlotCallableExpr(it.expr, tag + ' snapTo entries', structuralIssue);
                      }
                    }
                  }
                }
              }
              if ((isSliderTag || tag === 'Stepper') && fitAttr != null && fitAttr.k === 'expr') {
                validatePlotCallableExpr(fitAttr.expr, tag + ' fit', structuralIssue);
              }
              const rawMinSpanAttr = effectivePropAttr(node, 'minSpan');
              if (rawMinSpanAttr != null) {
                const ms = staticNumber(rawMinSpanAttr);
                if (ms != null && (!Number.isFinite(ms) || ms <= 0)) {
                  add('invalid-range', 'warning', '<' + tag + '> minSpan must be greater than 0', node.pos);
                }
              }
            }

            if (tag === 'Segmented') {
              const bindAttr = node.attrs.find((a) => a.name === 'bind:value');
              const optAttr = node.attrs.find((a) => a.name === 'options');
              if (bindAttr && bindAttr.value.k === 'expr' && bindAttr.value.expr.t === 'Ident' &&
                stateStaticVals.has(bindAttr.value.expr.name) &&
                optAttr && optAttr.value.k === 'expr' && optAttr.value.expr.t === 'ArrayLit') {
                const stateName = bindAttr.value.expr.name;
                const initVal = stateStaticVals.get(stateName);
                const staticOpts = extractStaticOptionValues(optAttr.value.expr);
                if (staticOpts != null && staticOpts.length > 0 &&
                  !staticOpts.some((v) => String(v) === String(initVal))) {
                  add(
                    'unknown-value',
                    'error',
                    '<Segmented> binds "' + stateName + '" whose initial <state> (' + String(initVal) +
                      ') matches none of options [' + staticOpts.join(', ') + ']',
                    node.pos,
                    'Set <state ' + stateName + '="' + String(staticOpts[0]) + '" />.',
                  );
                }
              }
            }

            walk(node.children);
            break;
          }
          default:
            break;
        }
      }
    }
    walk(doc.children);

    for (const d of doc.diagnostics) {
      const sev = ['unclosed-element', 'unclosed-tag', 'blocked-tag'].includes(d.code) ? 'error' : d.severity;
      add(d.code, sev, d.message, d.pos);
    }

    if (!drawn && !issues.some((i) => i.severity === 'error')) {
      add('empty', 'error', 'The UI draws nothing', 0);
    }

    const errCount = issues.filter((i) => i.severity === 'error').length;
    issues.sort((a, b) => (a.line - b.line) || (a.column - b.column));
    return {
      ok: errCount === 0,
      errors: errCount,
      warnings: issues.length - errCount,
      issues,
    };
  }

  function repairMessage(result, limit = 12) {
    const errors = (result.issues || []).filter((i) => i.severity === 'error');
    if (errors.length === 0) return '';
    const listed = errors.slice(0, limit);
    let out = 'The rikka-ui markup could not be rendered as written. Issues found:\n';
    for (const i of listed) {
      out += '- Line ' + i.line + ': ' + i.message + '.';
      if (i.hint != null && i.hint.trim() !== '') out += ' ' + i.hint;
      out += '\n';
    }
    out += 'Fix these issues and output clean declarative rikka-ui markup (no raw HTML/CSS/JS).';
    return out;
  }

  function projectToPlainText(source) {
    const doc = Parser.parse(source, false);
    let sb = '';
    function walk(nodes) {
      for (const n of nodes) {
        if (n.t === 'Markdown') sb += n.text.trim() + '\n';
        else if (n.t === 'Text') sb += n.value;
        else if (n.t === 'IfNode') {
          if (n.branches.length > 0) walk(n.branches[0].children);
        } else if (n.t === 'Element') {
          if (n.svg || Tags.DECLARATION_TAGS.has(n.name)) continue;
          const name = n.name;
          if (['Flow', 'Tree', 'Sequence', 'Plot', 'Media', 'SearchImage', 'image'].includes(name)) {
            let summary = null;
            for (const key of ['alt', 'title', 'caption', 'query']) {
              const attr = effectivePropAttr(n, key);
              const v = attr && attr.k === 'static' && attr.value != null ? String(attr.value) : '';
              if (v.trim() !== '') {
                summary = v;
                break;
              }
            }
            if (summary != null) sb += summary + '\n';
            walk(n.children);
          } else if (name === 'MetricRow' || name === 'Stat') {
            const la = n.attrs.find((a) => a.name === 'label');
            const va = n.attrs.find((a) => a.name === 'value');
            const l = la && la.value.k === 'static' && la.value.value != null ? String(la.value.value) : '';
            const v = va && va.value.k === 'static' && va.value.value != null ? String(va.value.value) : '';
            if (l !== '' || v !== '') sb += '- ' + l + ': ' + v + '\n';
          } else if (name === 'Callout') {
            const ta = n.attrs.find((a) => a.name === 'title');
            const t = ta && ta.value.k === 'static' && ta.value.value != null ? String(ta.value.value) : '';
            if (t !== '') sb += '**' + t + '** ';
            walk(n.children);
            sb += '\n';
          } else if (name === 'title') {
            sb += '\n**';
            walk(n.children);
            sb += '**\n';
          } else if (name === 'list-item') {
            sb += '- ';
            walk(n.children);
            sb += '\n';
          } else {
            walk(n.children);
            if (['card', 'box', 'row', 'grid'].includes(name)) sb += '\n';
          }
        }
      }
    }
    walk(doc.children);
    return sb.replace(/\n{3,}/g, '\n\n').trim();
  }

  NS.Checker = {
    REPAIR_FATAL_CODES,
    isBlockedUrl,
    check,
    repairMessage,
    projectToPlainText,
  };

  // ===================== Diagram / Sequence models =====================

  function diagramText(v) {
    if (typeof v === 'string' || typeof v === 'number') {
      const d = Expr.displayValue(v);
      return (d == null ? '' : d).trim().slice(0, 200);
    }
    return '';
  }

  function diagramNodes(input) {
    const out = [];
    (Array.isArray(input) ? input : []).slice(0, 64).forEach((it) => {
      const row = isMap(it) ? it : null;
      const idRaw = row && row.id !== undefined ? row.id : it;
      const id = diagramText(idRaw);
      if (id === '') return;
      const labelRaw = row && row.label !== undefined ? row.label : (row ? row.name : undefined);
      const label = diagramText(labelRaw);
      out.push({ id, label: label === '' ? id : label });
    });
    const seen = new Set();
    return out.filter((n) => {
      if (seen.has(n.id)) return false;
      seen.add(n.id);
      return true;
    });
  }

  function diagramEdges(input, ids) {
    const out = [];
    (Array.isArray(input) ? input : []).slice(0, 128).forEach((it) => {
      if (!isMap(it)) return;
      const from = diagramText(it.from);
      const to = diagramText(it.to);
      if (!ids.has(from) || !ids.has(to)) return;
      const labelRaw = it.label !== undefined ? it.label : it.text;
      out.push({ from, to, label: diagramText(labelRaw) });
    });
    return out;
  }

  class FlowDiagram {
    constructor(rawNodes, rawEdges) {
      const nodeList = diagramNodes(rawNodes);
      this.nodes = new Map();
      for (const n of nodeList) this.nodes.set(n.id, n);
      const direct = diagramEdges(rawEdges, new Set(this.nodes.keys()));
      const parentEdges = [];
      (Array.isArray(rawNodes) ? rawNodes : []).slice(0, 64).forEach((row) => {
        if (!isMap(row)) return;
        const parent = diagramText(row.parent);
        const id = diagramText(row.id);
        if (this.nodes.has(parent) && this.nodes.has(id)) parentEdges.push({ from: parent, to: id, label: '' });
      });
      const seenEdge = new Set();
      this.edges = direct.concat(parentEdges).filter((e) => {
        const key = e.from + '\u0000' + e.to + '\u0000' + e.label;
        if (seenEdge.has(key)) return false;
        seenEdge.add(key);
        return true;
      }).slice(0, 128);
      this.children = new Map();
      this.incoming = new Map();
      for (const e of this.edges) {
        if (!this.children.has(e.from)) this.children.set(e.from, []);
        this.children.get(e.from).push(e);
        if (!this.incoming.has(e.to)) this.incoming.set(e.to, []);
        this.incoming.get(e.to).push(e);
      }
      this.parent = new Map();
      this.order = [];
      this.depths = new Map();
      this.ancestorCache = new Map();
      this.layersCache = new Map();
      this.failedLayers = new Set();
      const visit = (id, via, depth) => {
        if (this.depths.has(id)) return;
        this.depths.set(id, depth);
        this.order.push(id);
        if (via != null) this.parent.set(id, via);
        for (const e of this.children.get(id) || []) visit(e.to, e, depth + 1);
      };
      for (const id of this.nodes.keys()) {
        if (!this.incoming.has(id)) visit(id, null, 0);
      }
      for (const id of this.nodes.keys()) visit(id, null, 0);
    }
    ancestors(id) {
      if (this.ancestorCache.has(id)) return this.ancestorCache.get(id);
      const out = new Set();
      let cur = this.parent.get(id);
      let guard = 0;
      while (cur != null && guard++ < 10000) {
        out.add(cur.from);
        cur = this.parent.get(cur.from);
      }
      this.ancestorCache.set(id, out);
      return out;
    }
    layers(maxColumns) {
      if (this.layersCache.has(maxColumns)) return this.layersCache.get(maxColumns);
      if (this.failedLayers.has(maxColumns)) return null;
      const remaining = new Set(this.nodes.keys());
      const result = [];
      while (remaining.size > 0) {
        const row = Array.from(this.nodes.keys()).filter((id) => remaining.has(id) &&
          (this.incoming.get(id) || []).every((e) => !remaining.has(e.from)));
        if (row.length === 0 || row.length > maxColumns) {
          this.failedLayers.add(maxColumns);
          return null;
        }
        if (result.length > 0) {
          const lastRow = new Set(result[result.length - 1]);
          if (row.some((id) => (this.incoming.get(id) || []).some((e) => !lastRow.has(e.from)))) {
            this.failedLayers.add(maxColumns);
            return null;
          }
        }
        result.push(row);
        for (const id of row) remaining.delete(id);
      }
      this.layersCache.set(maxColumns, result);
      return result;
    }
  }

  function buildSequence(participants, messages) {
    const actors = diagramNodes(participants);
    const ids = new Set(actors.map((a) => a.id));
    const edges = diagramEdges(messages, ids);
    const laneIndices = new Map();
    actors.forEach((a, i) => laneIndices.set(a.id, i));
    return { actors, messages: edges, laneIndices };
  }

  NS.Diagrams = { diagramText, diagramNodes, diagramEdges, FlowDiagram, buildSequence };

  // ===================== Plot model =====================

  function coordinate(v) {
    return (typeof v === 'number' && Number.isFinite(v) && Math.abs(v) <= 1e100) ? v : null;
  }
  class PlotRange {
    constructor(low, high) {
      this.low = low;
      this.high = high;
    }
    fraction(v) {
      const span = this.high - this.low;
      if (!Number.isFinite(v) || !Number.isFinite(span) || span <= 0) return 0;
      const raw = (v - this.low) / span;
      if (!Number.isFinite(raw)) return 0;
      return Math.max(-10, Math.min(11, raw));
    }
    value(fraction) {
      if (!Number.isFinite(fraction)) return this.low;
      const v = this.low + fraction * (this.high - this.low);
      return Number.isFinite(v) ? v : this.low;
    }
  }
  function plotRangeOf(v) {
    if (!Array.isArray(v)) return null;
    const low = coordinate(v[0]);
    const high = coordinate(v[1]);
    if (low == null || high == null) return null;
    return high > low ? new PlotRange(low, high) : null;
  }
  function boundsOf(values) {
    if (!values.length) return new PlotRange(-5, 5);
    let lo = values[0];
    let hi = values[0];
    for (const v of values) {
      if (v < lo) lo = v;
      if (v > hi) hi = v;
    }
    const pad = lo === hi ? Math.max(1, Math.abs(lo) * 0.05) : 0;
    return new PlotRange(lo - pad, hi + pad);
  }

  function buildPlot(props) {
    const lines = [];
    const points = [];
    const data = Array.isArray(props.data) ? props.data.slice(0, 1024) : [];
    for (const row of data) {
      let xRaw = null;
      let yRaw = null;
      if (isMap(row)) {
        xRaw = row.x;
        yRaw = row.y;
      } else if (Array.isArray(row)) {
        xRaw = row[0];
        yRaw = row[1];
      } else continue;
      const x = coordinate(xRaw);
      if (x == null) continue;
      points.push({ x, y: coordinate(yRaw) });
    }
    points.sort((a, b) => a.x - b.x);
    if (points.length > 0) {
      lines.push({
        label: props.label != null ? String(props.label) : 'y',
        color: props.color != null ? props.color : null,
        points,
      });
    }
    const domain = plotRangeOf(props.domain) || boundsOf(points.map((p) => p.x));
    const functions = Array.isArray(props.functions) ? props.functions : (props.fn != null ? [props.fn] : []);
    functions.slice(0, 4).forEach((entry, index) => {
      const options = isMap(entry) ? entry : null;
      const fn = options ? (options.fn != null ? options.fn : entry) : entry;
      if (!Expr.isPureArrow(fn)) return;
      const samples = [];
      try {
        Expr.withFreshStepBudget(() => {
          for (let i = 0; i <= 160; i++) {
            const x = domain.value(i / 160);
            const y = coordinate(fn.call([x]));
            const last = samples.length ? samples[samples.length - 1] : null;
            if (last != null && last.y != null && y != null && last.y * y < 0) {
              const mid = (x + last.x) / 2;
              const test = coordinate(fn.call([mid]));
              if (test == null || test < Math.min(y, last.y) || test > Math.max(y, last.y)) {
                samples.push({ x: mid, y: null });
              }
            }
            samples.push({ x, y });
          }
        });
      } catch (_) {
        return;
      }
      lines.push({
        label: options && options.label != null ? String(options.label) : 'f' + (index + 1) + '(x)',
        color: options && options.color != null ? options.color : null,
        points: samples,
      });
    });
    const values = [];
    for (const line of lines) for (const p of line.points) if (p.y != null) values.push(p.y);
    if (values.length === 0) return null;
    return {
      x: domain,
      y: plotRangeOf(props.range) || boundsOf(values),
      lines,
    };
  }

  function plotLabel(value) {
    if (!Number.isFinite(value)) return '\u2014';
    if (value !== 0 && (Math.abs(value) < 0.001 || Math.abs(value) >= 1e6)) {
      return Number(value).toPrecision(2).replace(/e\+?/, 'e');
    }
    return Expr.formatNum(Math.round(value * 1000) / 1000);
  }

  NS.Plot = { PlotRange, buildPlot, plotLabel };

  // ===================== Layout Planner =====================

  const UNBOUNDED_THRESHOLD = 2147483647 / 4;
  function classifyNode(node) {
    if (node.t === 'Element') {
      if (node.name === 'spacer') return 'SPACER';
      if (['icon', 'divider', 'badge', 'Number'].includes(node.name)) return 'COMPACT_ATOM';
      if (node.name === 'Button') return 'BUTTON';
      if ([
        'card', 'box', 'grid', 'grid-item',
        'Callout', 'MetricRow', 'Stat', 'Chart', 'DataTable', 'Flow', 'Tree', 'Sequence', 'Plot', 'Media',
        'Slider', 'DiscreteSlider', 'ContinuousSlider', 'Progress', 'Stepper', 'Toggle',
        'SearchImage', 'image', 'Skeleton', 'Quiz', 'Flashcard', 'TextInput', 'QRCode',
        'Gauge', 'Collapsible', 'Tabs', 'Steps', 'svg', 'row', 'Segmented',
      ].includes(node.name)) return 'CONTAINER_BLOCK';
      return 'FLEX_FLOW';
    }
    if (['LegacyBlock', 'LegacyHtmlWidget', 'ArtifactRef'].includes(node.t)) return 'CONTAINER_BLOCK';
    return 'FLEX_FLOW';
  }

  function computeAdaptiveRowPlan(items, availWidthPx, gapPx, explicitWrap, minTextColPx, minBlockColPx, minButtonColPx) {
    if (items.length === 0) return { lines: [] };
    if (availWidthPx <= 0 || availWidthPx >= UNBOUNDED_THRESHOLD) {
      return {
        lines: [items.map((it) => ({
          index: it.index,
          allocatedWidthPx: Math.max(0, it.naturalWidthPx),
          fillExactWidth: false,
          needsRemeasure: false,
        }))],
      };
    }
    const safeGap = Math.max(0, gapPx);
    const floorOf = (item) => {
      const nat = Math.max(0, Math.min(availWidthPx, item.naturalWidthPx));
      if (item.kind === 'SPACER') return 0;
      if (item.kind === 'COMPACT_ATOM') {
        const cap = Math.min(availWidthPx, Math.max(minTextColPx, Math.round(availWidthPx * 0.45)));
        return Math.min(nat, cap);
      }
      if (item.kind === 'BUTTON') {
        const cap = Math.min(availWidthPx, Math.max(minButtonColPx, Math.round(availWidthPx * 0.48)));
        return Math.min(nat, cap);
      }
      if (item.kind === 'CONTAINER_BLOCK') return Math.min(nat, Math.min(minBlockColPx, availWidthPx));
      return Math.min(nat, Math.min(minTextColPx, availWidthPx));
    };
    const allBlocks = !explicitWrap && items.length >= 2 && items.length <= 4 &&
      items.every((it) => it.kind === 'CONTAINER_BLOCK');
    if (allBlocks) {
      const totalGap = safeGap * (items.length - 1);
      const budget = Math.max(0, availWidthPx - totalGap);
      const equalW = Math.floor(budget / items.length);
      const readableFloor = Math.min(minBlockColPx, availWidthPx);
      if (equalW >= readableFloor || items.every((it) => it.naturalWidthPx <= equalW)) {
        const rem = budget - equalW * items.length;
        return {
          lines: [items.map((item, idx) => ({
            index: item.index,
            allocatedWidthPx: equalW + (idx < rem ? 1 : 0),
            fillExactWidth: true,
            needsRemeasure: true,
          }))],
        };
      }
    }
    if (!explicitWrap && !allBlocks) {
      const totalGap = safeGap * (items.length - 1);
      const floorSum = items.reduce((sum, it) => sum + floorOf(it), 0);
      if (floorSum + totalGap <= availWidthPx) {
        return { lines: [allocateLine(items, availWidthPx, safeGap, floorOf, false)] };
      }
    }
    const contentItems = items.filter((it) => it.kind !== 'SPACER');
    if (contentItems.length === 0) {
      return { lines: [allocateLine(items, availWidthPx, safeGap, floorOf, false)] };
    }
    const rawLines = [];
    let currentLine = [];
    let currentUsed = 0;
    for (const item of contentItems) {
      const basis = explicitWrap
        ? Math.max(0, Math.min(availWidthPx, item.naturalWidthPx))
        : (item.kind === 'CONTAINER_BLOCK'
          ? Math.max(floorOf(item), Math.min(item.naturalWidthPx, Math.min(minBlockColPx, availWidthPx)))
          : floorOf(item));
      const needed = currentLine.length === 0 ? basis : safeGap + basis;
      if (currentLine.length > 0 && currentUsed + needed > availWidthPx) {
        rawLines.push(currentLine);
        currentLine = [item];
        currentUsed = basis;
      } else {
        currentLine.push(item);
        currentUsed += needed;
      }
    }
    if (currentLine.length > 0) rawLines.push(currentLine);
    const multi = rawLines.length > 1;
    return {
      lines: rawLines.map((line) => allocateLine(line, availWidthPx, safeGap, floorOf, multi && !explicitWrap)),
    };
  }

  function allocateLine(lineItems, availWidthPx, gapPx, floorOf, isMultiLine) {
    if (lineItems.length === 0) return [];
    const m = lineItems.length;
    const totalGap = gapPx * (m - 1);
    const budget = Math.max(0, availWidthPx - totalGap);
    if (isMultiLine && m === 1 && lineItems[0].kind === 'CONTAINER_BLOCK') {
      return [{
        index: lineItems[0].index,
        allocatedWidthPx: availWidthPx,
        fillExactWidth: true,
        needsRemeasure: true,
      }];
    }
    if (isMultiLine && m >= 2 && lineItems.every((it) => it.kind === 'CONTAINER_BLOCK')) {
      const eq = Math.floor(budget / m);
      const rem = budget - eq * m;
      return lineItems.map((item, idx) => ({
        index: item.index,
        allocatedWidthPx: eq + (idx < rem ? 1 : 0),
        fillExactWidth: true,
        needsRemeasure: true,
      }));
    }
    const spacerCount = lineItems.filter((it) => it.kind === 'SPACER').length;
    const nonSpacerNatSum = lineItems
      .filter((it) => it.kind !== 'SPACER')
      .reduce((sum, it) => sum + Math.max(0, Math.min(availWidthPx, it.naturalWidthPx)), 0);
    if (spacerCount > 0 && nonSpacerNatSum <= budget) {
      const leftover = Math.max(0, budget - nonSpacerNatSum);
      const eachSpacer = Math.floor(leftover / spacerCount);
      const remSpacer = leftover - eachSpacer * spacerCount;
      let seenSpacer = 0;
      return lineItems.map((item) => {
        if (item.kind === 'SPACER') {
          const w = eachSpacer + (seenSpacer < remSpacer ? 1 : 0);
          seenSpacer++;
          return { index: item.index, allocatedWidthPx: w, fillExactWidth: true, needsRemeasure: true };
        }
        const nat = Math.max(0, Math.min(availWidthPx, item.naturalWidthPx));
        return { index: item.index, allocatedWidthPx: nat, fillExactWidth: false, needsRemeasure: nat !== item.naturalWidthPx };
      });
    }
    const totalNat = lineItems.reduce((sum, it) => sum + (it.kind === 'SPACER' ? 0 : Math.max(0, Math.min(availWidthPx, it.naturalWidthPx))), 0);
    if (totalNat <= budget) {
      return lineItems.map((item) => {
        const nat = item.kind === 'SPACER' ? 0 : Math.max(0, Math.min(availWidthPx, item.naturalWidthPx));
        return {
          index: item.index,
          allocatedWidthPx: nat,
          fillExactWidth: item.kind === 'SPACER',
          needsRemeasure: nat !== item.naturalWidthPx,
        };
      });
    }
    const floors = lineItems.map((it) => floorOf(it));
    const nats = lineItems.map((it, idx) => (it.kind === 'SPACER' ? 0 : Math.max(floors[idx], Math.min(availWidthPx, it.naturalWidthPx))));
    const floorSum = floors.reduce((a, b) => a + b, 0);
    const alloc = floors.slice();
    if (floorSum > budget && floorSum > 0) {
      let used = 0;
      for (let k = 0; k < m; k++) {
        const w = k === m - 1 ? Math.max(0, budget - used) : Math.max(0, Math.trunc((budget * floors[k]) / floorSum));
        alloc[k] = w;
        used += w;
      }
    } else {
      const extra = Math.max(0, budget - floorSum);
      const caps = nats.map((n, i) => Math.max(0, n - floors[i]));
      const capSum = caps.reduce((a, b) => a + b, 0);
      if (extra > 0 && capSum > 0) {
        let distributed = 0;
        for (let k = 0; k < m; k++) {
          if (caps[k] > 0) {
            const add = Math.max(0, Math.min(caps[k], Math.trunc((extra * caps[k]) / capSum)));
            alloc[k] += add;
            distributed += add;
          }
        }
        let rem = Math.max(0, extra - distributed);
        for (let k = 0; k < m && rem > 0; k++) {
          const room = Math.max(0, nats[k] - alloc[k]);
          if (room > 0) {
            const give = Math.min(rem, room);
            alloc[k] += give;
            rem -= give;
          }
        }
      }
    }
    return lineItems.map((item, k) => ({
      index: item.index,
      allocatedWidthPx: alloc[k],
      fillExactWidth: item.kind === 'CONTAINER_BLOCK' || item.kind === 'SPACER',
      needsRemeasure: alloc[k] !== item.naturalWidthPx || item.kind === 'CONTAINER_BLOCK',
    }));
  }

  function computeKeyValueRowPlan(availWidthPx, gapPx, leadNaturalPx, trailNaturalPx, minLeadReadablePx, minTrailReadablePx, maxTrailFraction = 0.48, trailCanWrap = true) {
    if (availWidthPx <= 0 || availWidthPx >= UNBOUNDED_THRESHOLD) {
      return {
        stacked: false,
        leadWidthPx: Math.max(0, leadNaturalPx),
        trailWidthPx: Math.max(0, trailNaturalPx),
        remeasureLead: false,
        remeasureTrail: false,
      };
    }
    const safeGap = Math.max(0, gapPx);
    const leadNat = Math.max(0, Math.min(availWidthPx, leadNaturalPx));
    const trailNat = Math.max(0, Math.min(availWidthPx, trailNaturalPx));
    if (leadNat === 0 || trailNat === 0 || leadNat + safeGap + trailNat <= availWidthPx) {
      return {
        stacked: false,
        leadWidthPx: leadNat,
        trailWidthPx: trailNat,
        remeasureLead: leadNat !== leadNaturalPx,
        remeasureTrail: trailNat !== trailNaturalPx,
      };
    }
    let trailSide;
    if (trailCanWrap) {
      const cap = Math.min(availWidthPx, Math.max(
        Math.round(availWidthPx * maxTrailFraction),
        Math.min(trailNat, Math.min(minTrailReadablePx, availWidthPx)),
      ));
      trailSide = Math.min(trailNat, cap);
    } else {
      trailSide = trailNat;
    }
    const remLead = availWidthPx - safeGap - trailSide;
    const neededLead = Math.min(leadNat, Math.min(minLeadReadablePx, availWidthPx));
    if (remLead >= neededLead && remLead > 0 && trailSide <= availWidthPx) {
      return {
        stacked: false,
        leadWidthPx: remLead,
        trailWidthPx: trailSide,
        remeasureLead: remLead !== leadNaturalPx,
        remeasureTrail: trailSide !== trailNaturalPx,
      };
    }
    return {
      stacked: true,
      leadWidthPx: availWidthPx,
      trailWidthPx: Math.min(trailNat, availWidthPx),
      remeasureLead: leadNaturalPx !== availWidthPx,
      remeasureTrail: trailNaturalPx > availWidthPx,
    };
  }

  NS.LayoutPlanner = {
    classifyNode,
    computeAdaptiveRowPlan,
    computeKeyValueRowPlan,
  };

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = NS;
  }
})(typeof globalThis !== 'undefined' ? globalThis : this);
