/* RikkaUI offline simulator — harness UI, catalog, diagnostics, stability, batch acceptance. */
(function () {
  'use strict';
  const NS = window.RikkaSim;
  if (!NS) {
    document.body.textContent = 'RikkaSim 核心脚本加载失败';
    return;
  }
  const Samples = NS.Samples;
  const Render = NS.Render;
  const SurfaceMod = NS.Surface;
  const Parser = NS.Parser;
  const Checker = NS.Checker;
  const FormatDetector = NS.FormatDetector;
  const Expr = NS.Expr;

  const SAMPLES = Samples.samples;
  const MOCK_ARTIFACTS = Samples.mockArtifacts;
  const MOCK_MEDIA_REFS = Samples.mockMediaRefs;
  const FIXED_DATE = Samples.defaultFixedDate;
  const VIEWPORTS = {
    '393x852': { w: 393, h: 852, label: '393×852（iPhone 14 Pro）' },
    '360x800': { w: 360, h: 800, label: '360×800（Android 小屏）' },
    '412x915': { w: 412, h: 915, label: '412×915（Pixel 7）' },
    '430x932': { w: 430, h: 932, label: '430×932（iPhone 15 Pro Max）' },
    '360x640': { w: 360, h: 640, label: '360×640（超小屏）' },
    custom: { w: 393, h: 852, label: '自定义视口' },
  };

  const state = {
    selectedId: null,
    sample: null,
    instance: null,
    dark: false,
    fontScale: 1,
    rtl: false,
    streaming: false,
    viewportKey: '393x852',
    viewport: { w: 393, h: 852 },
    events: [],
    lastCheck: null,
    lastLayout: null,
    lastConsistency: null,
    lastRepair: '',
    batchReport: null,
    editTimer: null,
    applyTimer: null,
    ready: false,
    screenshotMode: false,
  };

  const $ = (id) => document.getElementById(id);
  const els = {
    sidebar: $('sidebar'),
    search: $('catalog-search'),
    category: $('category-filter'),
    count: $('catalog-count'),
    list: $('sample-list'),
    topbarSub: $('topbar-sub'),
    viewportSelect: $('viewport-select'),
    customWidth: $('custom-width'),
    fontScaleSelect: $('font-scale'),
    darkToggle: $('dark-toggle'),
    rtlToggle: $('rtl-toggle'),
    streamingToggle: $('streaming-toggle'),
    runAllBtn: $('run-all-btn'),
    editor: $('source-editor'),
    sourceMeta: $('source-meta'),
    applySource: $('apply-source'),
    resetSource: $('reset-source'),
    copySource: $('copy-source'),
    editStatus: $('edit-status'),
    metaGrid: $('meta-grid'),
    sampleIntent: $('sample-intent'),
    tagList: $('tag-list'),
    diagSummary: $('diag-summary'),
    parseKv: $('parse-kv'),
    issueList: $('issue-list'),
    repairOutput: $('repair-output'),
    copyRepair: $('copy-repair'),
    stageMetaText: $('stage-meta-text'),
    stageSizeLabel: $('stage-size-label'),
    phoneFrame: $('phone-frame'),
    phoneContent: $('phone-content'),
    scrollHint: $('phone-scroll-hint'),
    stateJson: $('state-json'),
    runtimeJson: $('runtime-json'),
    eventList: $('event-list'),
    warningsJson: $('warnings-json'),
    refreshState: $('refresh-state'),
    stabilityGrid: $('stability-grid'),
    layoutDetails: $('layout-details'),
    consistencyDetail: $('consistency-detail'),
    perfJson: $('perf-json'),
    checkStability: $('check-stability'),
    currentTags: $('current-tags'),
    batchOverlay: $('batch-overlay'),
    batchSub: $('batch-sub'),
    batchBody: $('batch-body'),
    batchRun: $('batch-run'),
    batchCopy: $('batch-copy'),
    batchClose: $('batch-close'),
  };

  function safeValue(value, depth = 0, seen = null) {
    if (seen == null) seen = new WeakSet();
    if (value == null || typeof value === 'boolean' || typeof value === 'string') return value;
    if (typeof value === 'number') return Number.isFinite(value) ? value : String(value);
    if (typeof value === 'function') return '[function]';
    if (depth > 8) return '[max-depth]';
    if (typeof value === 'object') {
      if (Expr.isCallable(value) || Expr.isPureArrow(value)) return '[function]';
      if (value instanceof Date) return value.toISOString();
      if (seen.has(value)) return '[circular]';
      seen.add(value);
      try {
        if (Array.isArray(value)) return value.map((v) => safeValue(v, depth + 1, seen));
        if (value instanceof Map) {
          const out = {};
          for (const [k, v] of value) out[String(k)] = safeValue(v, depth + 1, seen);
          return out;
        }
        const out = {};
        for (const k of Object.keys(value)) {
          const v = value[k];
          if (typeof v === 'function') continue;
          out[k] = safeValue(v, depth + 1, seen);
        }
        return out;
      } finally {
        seen.delete(value);
      }
    }
    return String(value);
  }
  function pretty(value) {
    try {
      return JSON.stringify(safeValue(value), null, 2);
    } catch (_) {
      return String(value);
    }
  }

  function copyText(text, label) {
    const done = () => {
      els.editStatus.textContent = label || '已复制';
      els.editStatus.className = 'pill pill-ok';
      setTimeout(() => {
        if (els.editStatus) els.editStatus.className = 'pill';
      }, 1600);
    };
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(done).catch(() => fallbackCopy(text, done));
    } else {
      fallbackCopy(text, done);
    }
  }
  function fallbackCopy(text, done) {
    try {
      const ta = document.createElement('textarea');
      ta.value = text;
      ta.style.position = 'fixed';
      ta.style.left = '-9999px';
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      document.body.removeChild(ta);
      done();
    } catch (_) {
      els.editStatus.textContent = '复制失败，请手动选择';
      els.editStatus.className = 'pill pill-bad';
    }
  }

  // ===================== URL params & screenshot mode =====================

  function parseUrlConfig() {
    const params = new URLSearchParams(location.search);
    const hash = decodeURIComponent(location.hash.replace(/^#/, ''));
    let sampleId = params.get('sample') || params.get('id') || hash;
    if (sampleId && !SAMPLES.some((s) => s.id === sampleId)) {
      const upper = sampleId.toUpperCase();
      if (SAMPLES.some((s) => s.id === upper)) sampleId = upper;
    }
    if (params.get('theme') === 'dark' || params.get('dark') === '1') state.dark = true;
    if (params.get('rtl') === '1' || params.get('rtl') === 'true') state.rtl = true;
    if (params.get('streaming') === '1') state.streaming = true;
    const fs = parseFloat(params.get('fontScale') || params.get('font') || '');
    if (Number.isFinite(fs)) state.fontScale = Math.max(0.8, Math.min(1.8, fs));
    const width = parseFloat(params.get('width') || '');
    const height = parseFloat(params.get('height') || '');
    if (Number.isFinite(width) && width >= 260 && width <= 800) {
      state.viewport.w = Math.round(width);
      state.viewport.h = Number.isFinite(height) && height >= 400 && height <= 1200 ? Math.round(height) : 852;
      state.viewportKey = 'custom';
    } else {
      const vpKey = params.get('viewport');
      if (vpKey && VIEWPORTS[vpKey]) {
        state.viewportKey = vpKey;
        state.viewport = { w: VIEWPORTS[vpKey].w, h: VIEWPORTS[vpKey].h };
      }
    }
    state.screenshotMode = params.get('screenshot') === '1' || params.get('plain') === '1' || params.get('embed') === '1';
    if (state.screenshotMode) document.body.classList.add('screenshot-mode');
    state.initialSampleId = sampleId || null;
    state.autoBatch = params.get('batch') === '1' || params.get('batch') === 'true';
  }

  // ===================== Catalog =====================

  function populateFilters() {
    const categories = Array.from(new Set(SAMPLES.map((s) => s.category)));
    els.category.innerHTML = '';
    const all = document.createElement('option');
    all.value = '';
    all.textContent = '全部分类（' + SAMPLES.length + '）';
    els.category.appendChild(all);
    for (const c of categories) {
      const opt = document.createElement('option');
      opt.value = c;
      opt.textContent = c + '（' + SAMPLES.filter((s) => s.category === c).length + '）';
      els.category.appendChild(opt);
    }
  }

  function filteredSamples() {
    const cat = els.category.value;
    const q = els.search.value.trim().toLowerCase();
    return SAMPLES.filter((s) => {
      if (cat && s.category !== cat) return false;
      if (q === '') return true;
      const hay = [s.id, s.name, s.category, s.description, s.expected, (s.tags || []).join(' ')].join(' ').toLowerCase();
      return hay.includes(q);
    });
  }

  function renderCatalog() {
    const list = filteredSamples();
    els.list.innerHTML = '';
    els.count.textContent = '显示 ' + list.length + ' / ' + SAMPLES.length + ' 个样例';
    for (const s of list) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'sample-item' + (s.id === state.selectedId ? ' selected' : '');
      btn.id = 'sample-' + s.id;
      btn.dataset.sampleId = s.id;
      const top = document.createElement('div');
      top.className = 'sample-item-top';
      const idEl = document.createElement('span');
      idEl.className = 'sample-id';
      idEl.textContent = s.id;
      const nameEl = document.createElement('span');
      nameEl.className = 'sample-name';
      nameEl.textContent = s.name;
      top.appendChild(idEl);
      top.appendChild(nameEl);
      if (s.intentionalError) {
        const pill = document.createElement('span');
        pill.className = 'pill pill-error-sample';
        pill.textContent = s.expected && s.expected.startsWith('通过') ? '告警' : '错误';
        top.appendChild(pill);
      }
      const desc = document.createElement('div');
      desc.className = 'sample-desc';
      desc.textContent = s.category + ' · ' + s.description;
      btn.appendChild(top);
      btn.appendChild(desc);
      btn.addEventListener('click', () => selectSample(s.id));
      els.list.appendChild(btn);
    }
  }

  // ===================== Selection & instance lifecycle =====================

  function currentOptions(extra = {}) {
    return Object.assign({
      streaming: state.streaming,
      dark: state.dark,
      fontScale: state.fontScale,
      rtl: state.rtl,
      width: state.viewport.w - 32,
      interactive: !state.screenshotMode,
      fixedDate: FIXED_DATE,
      mockArtifacts: MOCK_ARTIFACTS,
      mediaRefs: MOCK_MEDIA_REFS,
      persisted: {},
    }, extra);
  }

  function applyViewportToDom() {
    els.phoneFrame.style.width = state.viewport.w + 'px';
    els.phoneFrame.style.height = state.viewport.h + 'px';
    els.phoneFrame.dataset.theme = state.dark ? 'dark' : 'light';
    els.phoneFrame.style.background = state.dark ? '#020617' : '#0f172a';
    els.stageSizeLabel.textContent = state.viewport.w + '×' + state.viewport.h + ' · 内容 ' + (state.viewport.w - 32) + 'px';
    els.stageMetaText.textContent = '手机端离线模拟 · 固定 mock 时钟 2026-12-28 07:03 · ' +
      (state.dark ? '深色' : '浅色') + ' · 字体 ' + state.fontScale + '×' + (state.rtl ? ' · RTL' : '');
    els.viewportSelect.value = VIEWPORTS[state.viewportKey] ? state.viewportKey : 'custom';
  }

  function updateScrollHint() {
    const hint = els.scrollHint;
    const el = els.phoneContent;
    if (!hint || !el) return;
    const canScroll = el.scrollHeight > el.clientHeight + 8;
    const atBottom = el.scrollTop + el.clientHeight >= el.scrollHeight - 16;
    hint.classList.toggle('show', !state.screenshotMode && canScroll && !atBottom);
  }

  function selectSample(id) {
    const sample = SAMPLES.find((s) => s.id === id) || SAMPLES[0];
    if (!sample) return;
    state.selectedId = sample.id;
    state.sample = sample;
    state.events = [];
    state.lastRepair = '';
    state.lastConsistency = null;
    state.lastLayout = null;
    state.streaming = !!sample.streaming;
    if (els.streamingToggle) els.streamingToggle.checked = state.streaming;
    els.editor.value = sample.source;
    els.sourceMeta.textContent = sample.id + ' · ' + sample.source.length + ' chars';
    els.editStatus.textContent = '已加载样例';
    els.editStatus.className = 'pill';
    renderCatalog();
    updateSampleMeta(sample);
    applyViewportToDom();
    if (state.instance) {
      state.instance.destroy();
      state.instance = null;
    }
    els.phoneContent.innerHTML = '';
    state.instance = Render.mount(els.phoneContent, currentOptions({
      onParse: handleParseResult,
      onStateChange: () => updateStatePanel(),
      onEvent: logEvent,
      onRepair: (prompt) => {
        state.lastRepair = prompt;
        els.repairOutput.textContent = prompt;
      },
    }));
    state.instance.setSource(sample.source, { streaming: state.streaming });
    updateUrlSample(sample.id);
    document.title = 'RikkaUI 模拟器 · ' + sample.id + ' ' + sample.name;
    try {
      runLayoutPanel();
      runConsistencyPanel();
    } catch (_) { /* ignore */ }
    updateScrollHint();
  }

  function updateUrlSample(id) {
    if (state.screenshotMode) return;
    try {
      const params = new URLSearchParams(location.search);
      params.set('sample', id);
      params.delete('id');
      const next = location.pathname + '?' + params.toString() + '#' + id;
      history.replaceState(null, '', next);
    } catch (_) { /* ignore */ }
  }

  function updateSampleMeta(sample) {
    els.metaGrid.innerHTML = '';
    const rows = [
      ['编号', sample.id],
      ['名称', sample.name],
      ['分类', sample.category],
      ['说明', sample.description],
      ['预期结果', sample.expected],
      ['故意错误', sample.intentionalError ? '是（验证 Checker 诊断/降级/修复提示）' : '否'],
      ['覆盖标签', (sample.tags || []).length + ' 个'],
      ['源码长度', sample.source.length + ' 字符'],
    ];
    for (const [k, v] of rows) {
      const dt = document.createElement('dt');
      dt.textContent = k;
      const dd = document.createElement('dd');
      dd.textContent = v;
      els.metaGrid.appendChild(dt);
      els.metaGrid.appendChild(dd);
    }
    els.sampleIntent.className = 'pill ' + (sample.intentionalError ? 'pill-error-sample' : 'pill-ok');
    els.sampleIntent.textContent = sample.intentionalError ? '故意错误 / 告警样例' : '正常样例';
    els.tagList.innerHTML = '';
    for (const tag of sample.tags || []) {
      const span = document.createElement('span');
      span.className = 'pill';
      span.textContent = tag;
      els.tagList.appendChild(span);
    }
    els.topbarSub.textContent = sample.id + ' · ' + sample.name + ' · ' + sample.category;
    els.phoneContent.scrollTop = 0;
  }

  // ===================== Diagnostics & state panels =====================

  function handleParseResult(res) {
    state.lastCheck = res.issues;
    updateDiagnosticsPanel(res);
    updateStatePanel();
    updateCoverageForCurrent(res);
    // Layout analysis is synchronous after draw; consistency is checked separately / on apply.
    runLayoutPanel();
    updatePerfPanel(res.metrics);
    updateScrollHint();
    if (state.lastConsistency != null) {
      els.consistencyDetail.textContent = '源码已变化，请点击“重新检查”运行重复渲染一致性检查。';
      els.consistencyDetail.className = 'empty-note';
      state.lastConsistency = null;
    }
  }

  function updateDiagnosticsPanel(res) {
    const issues = res.issues;
    const doc = res.doc;
    const metrics = res.metrics || {};
    els.parseKv.innerHTML = '';
    const kvRows = [
      ['解析完整', doc.complete ? 'true' : 'false（流式/截断）'],
      ['流式模式', doc.streaming ? 'true' : 'false'],
      ['节点数', String(doc.children.length)],
      ['展开节点', String(state.instance && state.instance.expanded ? state.instance.expanded.length : '—')],
      ['Checker', issues.ok ? '通过（0 errors）' : '失败（' + issues.errors + ' errors）'],
      ['警告数', String(issues.warnings)],
      ['格式检测', 'declarative=' + FormatDetector.isDeclarativeRikkaUi(state.instance ? state.instance.source : '') + ' / legacyHtml=' + FormatDetector.isLegacyHtmlWidget(state.instance ? state.instance.source : '')],
      ['耗时 ms', 'parse ' + (metrics.parseMs != null ? metrics.parseMs.toFixed(2) : '—') +
        ' · check ' + (metrics.checkMs != null ? metrics.checkMs.toFixed(2) : '—') +
        ' · update ' + (metrics.updateMs != null ? metrics.updateMs.toFixed(2) : '—') +
        ' · draw ' + (metrics.renderMs != null ? metrics.renderMs.toFixed(2) : '—')],
    ];
    for (const [k, v] of kvRows) {
      const dt = document.createElement('dt');
      dt.textContent = k;
      const dd = document.createElement('dd');
      dd.textContent = v;
      els.parseKv.appendChild(dt);
      els.parseKv.appendChild(dd);
    }
    els.diagSummary.className = 'pill ' + (issues.ok ? 'pill-ok' : 'pill-bad');
    els.diagSummary.textContent = issues.ok ? ('通过 · ' + issues.warnings + ' 警告') : (issues.errors + ' 错误 · ' + issues.warnings + ' 警告');
    els.issueList.innerHTML = '';
    if (issues.issues.length === 0) {
      const empty = document.createElement('div');
      empty.className = 'empty-note';
      empty.textContent = '无 Parser / Checker 诊断问题。';
      els.issueList.appendChild(empty);
    } else {
      for (const it of issues.issues) {
        const item = document.createElement('div');
        item.className = 'issue-item severity-' + it.severity;
        const head = document.createElement('div');
        head.className = 'issue-head';
        const sev = document.createElement('span');
        sev.className = it.severity === 'error' ? 'sev-error' : 'sev-warning';
        sev.textContent = it.severity === 'error' ? 'ERROR' : 'WARN';
        const code = document.createElement('span');
        code.className = 'issue-code';
        code.textContent = it.code;
        const loc = document.createElement('span');
        loc.className = 'issue-loc';
        loc.textContent = it.line + ':' + it.column;
        head.appendChild(sev);
        head.appendChild(code);
        head.appendChild(loc);
        item.appendChild(head);
        const msg = document.createElement('div');
        msg.className = 'issue-msg';
        msg.textContent = it.message;
        item.appendChild(msg);
        if (it.hint) {
          const hint = document.createElement('div');
          hint.className = 'issue-hint';
          hint.textContent = '提示：' + it.hint;
          item.appendChild(hint);
        }
        els.issueList.appendChild(item);
      }
    }
    const repair = state.lastRepair || Checker.repairMessage(issues);
    els.repairOutput.textContent = repair || '无致命错误，无需修复提示。';
  }

  function updateStatePanel() {
    const instance = state.instance;
    if (!instance || !instance.surface) return;
    const surface = instance.surface;
    els.stateJson.textContent = pretty(surface.snapshot());
    const derived = {};
    for (const name of surface.derived.keys()) derived[name] = surface.get(name);
    const clocks = {};
    for (const [k, v] of surface.clockValues) clocks[k] = v;
    const runtime = {
      derived,
      clocks,
      queries: surface.queries.map((q) => ({ artifactId: q.artifactId, format: q.format, into: q.into, defaultValue: q.defaultValue })),
      timers: surface.timers.map((t) => ({ id: t.id })),
      templates: Array.from(surface.templates.keys()),
      persistKeys: surface.persistKeys,
      primaryPersistKey: surface.primaryPersistKey,
      version: surface.version,
      evalErrorCount: surface.evalErrorCount,
    };
    els.runtimeJson.textContent = pretty(runtime);
    els.warningsJson.textContent = surface.warnings.length ? pretty(surface.warnings) : '[]';
    renderEvents();
  }

  function logEvent(ev) {
    const detail = safeValue(ev.detail);
    state.events.unshift({ t: new Date().toISOString().slice(11, 19), type: ev.type, detail });
    if (state.events.length > 80) state.events.length = 80;
    renderEvents();
  }
  function renderEvents() {
    if (!els.eventList) return;
    els.eventList.innerHTML = '';
    if (state.events.length === 0) {
      const empty = document.createElement('div');
      empty.className = 'empty-note';
      empty.textContent = '暂无事件。与控件交互（Slider/Toggle/Button/SVG/Plot 等）会在此记录离线模拟事件。';
      els.eventList.appendChild(empty);
      return;
    }
    for (const ev of state.events) {
      const item = document.createElement('div');
      item.className = 'event-item';
      let d = '';
      try {
        d = typeof ev.detail === 'string' ? ev.detail : JSON.stringify(ev.detail);
      } catch (_) {
        d = String(ev.detail);
      }
      if (d.length > 160) d = d.slice(0, 157) + '…';
      item.textContent = ev.t + ' · ' + ev.type + (d && d !== '{}' ? ' · ' + d : '');
      els.eventList.appendChild(item);
    }
  }

  function updateCoverageForCurrent(res) {
    els.currentTags.innerHTML = '';
    const actual = res.doc ? Array.from(SurfaceMod.collectComponentTags(res.doc.children)) : [];
    const tags = Array.from(new Set([...(state.sample ? state.sample.tags : []), ...actual]));
    for (const t of tags) {
      const span = document.createElement('span');
      span.className = 'pill';
      span.textContent = t;
      els.currentTags.appendChild(span);
    }
  }

  function updatePerfPanel(metrics) {
    if (!metrics) return;
    els.perfJson.textContent = pretty(metrics);
  }

  // ===================== Stability / layout / consistency =====================

  function runLayoutPanel() {
    const instance = state.instance;
    if (!instance || !instance.root) return;
    const width = state.viewport.w - 32;
    const layout = Render.analyzeLayout(instance.root, width);
    state.lastLayout = layout;
    renderStabilityPanel(layout);
  }

  function renderStabilityPanel(layout) {
    els.stabilityGrid.innerHTML = '';
    const boxes = [
      { lbl: '水平溢出元素', num: layout ? layout.overflow.count : '—', bad: layout && layout.overflow.count > 0 },
      { lbl: 'NaN / Infinity / undefined 属性', num: layout ? layout.nan.count : '—', bad: layout && layout.nan.count > 0 },
      { lbl: '竖向挤压文本', num: layout ? layout.crush.count : '—', bad: layout && layout.crush.count > 0 },
      { lbl: '非法/零宽约束', num: layout ? layout.invalidConstraints.count : '—', bad: layout && layout.invalidConstraints.count > 0 },
      { lbl: 'DOM 节点数', num: layout ? layout.domNodes : '—', bad: false },
    ];
    for (const b of boxes) {
      const box = document.createElement('div');
      box.className = 'stat-box';
      const num = document.createElement('div');
      num.className = 'num';
      num.textContent = String(b.num);
      if (b.bad) num.style.color = '#b91c1c';
      const lbl = document.createElement('div');
      lbl.className = 'lbl';
      lbl.textContent = b.lbl;
      box.appendChild(num);
      box.appendChild(lbl);
      els.stabilityGrid.appendChild(box);
    }
    els.layoutDetails.innerHTML = '';
    if (!layout) {
      els.layoutDetails.textContent = '尚未分析。';
      return;
    }
    const sections = [
      ['溢出', layout.overflow.details],
      ['NaN 属性', layout.nan.details],
      ['竖向挤压', layout.crush.details],
      ['非法约束', layout.invalidConstraints.details],
    ];
    let hasAny = false;
    for (const [title, details] of sections) {
      if (!details.length) continue;
      hasAny = true;
      const div = document.createElement('div');
      div.style.marginBottom = '6px';
      const strong = document.createElement('strong');
      strong.textContent = title + '（' + details.length + '）';
      div.appendChild(strong);
      const ul = document.createElement('ul');
      ul.className = 'detail-list';
      for (const d of details) {
        const li = document.createElement('li');
        li.textContent = typeof d === 'object' ? JSON.stringify(d) : String(d);
        ul.appendChild(li);
      }
      div.appendChild(ul);
      els.layoutDetails.appendChild(div);
    }
    if (!hasAny) {
      const note = document.createElement('div');
      note.className = 'empty-note';
      note.textContent = '未发现水平溢出、NaN/非法属性、竖向挤压或非法约束。';
      els.layoutDetails.appendChild(note);
    }
  }

  function runConsistencyPanel() {
    const source = state.instance ? state.instance.source : els.editor.value;
    const result = Render.checkConsistency(source, currentOptions({ interactive: false }));
    state.lastConsistency = result;
    els.consistencyDetail.innerHTML = '';
    const span = document.createElement('span');
    span.className = 'pill ' + (result.consistent ? 'pill-ok' : 'pill-bad');
    span.textContent = result.consistent ? '一致 ✓ 重复渲染 DOM 结构完全一致' : ('不一致 ✗ ' + (result.error || 'DOM 签名不同'));
    els.consistencyDetail.className = '';
    els.consistencyDetail.appendChild(span);
    if (result.consistent) {
      const meta = document.createElement('span');
      meta.className = 'pill';
      meta.style.marginLeft = '6px';
      meta.textContent = 'signature ' + result.lengthA + ' chars';
      els.consistencyDetail.appendChild(meta);
    }
    runLayoutPanel();
  }

  // ===================== Editor & controls =====================

  function applySource(runConsistency) {
    if (!state.instance) return;
    state.lastRepair = '';
    const src = els.editor.value;
    els.sourceMeta.textContent = (state.sample ? state.sample.id : 'custom') + ' · ' + src.length + ' chars';
    state.instance.setSource(src, { streaming: els.streamingToggle.checked });
    state.streaming = els.streamingToggle.checked;
    els.editStatus.textContent = '已应用源码';
    els.editStatus.className = 'pill pill-ok';
    if (runConsistency) runConsistencyPanel();
  }

  function scheduleEdit() {
    els.editStatus.textContent = '编辑中…';
    els.editStatus.className = 'pill pill-warn';
    if (state.editTimer) clearTimeout(state.editTimer);
    state.editTimer = setTimeout(() => {
      applySource(false);
    }, 280);
  }

  function bindControls() {
    function afterOptionChange() {
      if (!state.instance) return;
      try {
        runLayoutPanel();
        runConsistencyPanel();
      } catch (_) { /* ignore */ }
      updateScrollHint();
    }
    els.phoneContent.addEventListener('scroll', updateScrollHint, { passive: true });
    if (typeof ResizeObserver !== 'undefined') {
      const scrollHintObserver = new ResizeObserver(() => updateScrollHint());
      scrollHintObserver.observe(els.phoneContent);
      scrollHintObserver.observe(els.phoneFrame);
    }
    function applyCustomWidth() {
      const w = Math.max(260, Math.min(800, Math.round(parseFloat(els.customWidth.value) || 393)));
      state.viewportKey = 'custom';
      state.viewport = { w, h: 852 };
      els.viewportSelect.value = 'custom';
      els.customWidth.value = String(w);
      applyViewportToDom();
      if (state.instance) {
        state.instance.updateOptions({ width: state.viewport.w - 32, dark: state.dark, fontScale: state.fontScale, rtl: state.rtl, streaming: state.streaming });
        afterOptionChange();
      }
    }
    els.viewportSelect.addEventListener('change', () => {
      const key = els.viewportSelect.value;
      state.viewportKey = key;
      if (key === 'custom') {
        applyCustomWidth();
        return;
      }
      if (VIEWPORTS[key]) {
        state.viewport = { w: VIEWPORTS[key].w, h: VIEWPORTS[key].h };
        els.customWidth.value = String(state.viewport.w);
      }
      applyViewportToDom();
      if (state.instance) {
        state.instance.updateOptions({ width: state.viewport.w - 32, dark: state.dark, fontScale: state.fontScale, rtl: state.rtl, streaming: state.streaming });
        afterOptionChange();
      }
    });
    els.customWidth.addEventListener('change', applyCustomWidth);
    els.fontScaleSelect.addEventListener('change', () => {
      state.fontScale = parseFloat(els.fontScaleSelect.value) || 1;
      applyViewportToDom();
      if (state.instance) {
        state.instance.updateOptions({ fontScale: state.fontScale });
        afterOptionChange();
      }
    });
    els.darkToggle.addEventListener('change', () => {
      state.dark = els.darkToggle.checked;
      applyViewportToDom();
      if (state.instance) {
        state.instance.updateOptions({ dark: state.dark });
        afterOptionChange();
      }
    });
    els.rtlToggle.addEventListener('change', () => {
      state.rtl = els.rtlToggle.checked;
      applyViewportToDom();
      if (state.instance) {
        state.instance.updateOptions({ rtl: state.rtl });
        afterOptionChange();
      }
    });
    els.streamingToggle.addEventListener('change', () => {
      state.streaming = els.streamingToggle.checked;
      if (state.instance) {
        state.instance.updateOptions({ streaming: state.streaming });
        afterOptionChange();
      }
    });
    els.search.addEventListener('input', renderCatalog);
    els.category.addEventListener('change', renderCatalog);
    els.editor.addEventListener('input', scheduleEdit);
    els.applySource.addEventListener('click', () => applySource(true));
    els.resetSource.addEventListener('click', () => {
      if (state.sample) {
        els.editor.value = state.sample.source;
        state.streaming = !!state.sample.streaming;
        els.streamingToggle.checked = state.streaming;
        applySource(true);
        try { runConsistencyPanel(); } catch (_) { /* ignore */ }
      }
    });
    els.copySource.addEventListener('click', () => copyText(els.editor.value, '已复制源码'));
    els.copyRepair.addEventListener('click', () => copyText(els.repairOutput.textContent || '', '已复制修复提示'));
    els.refreshState.addEventListener('click', () => updateStatePanel());
    els.checkStability.addEventListener('click', () => {
      runLayoutPanel();
      runConsistencyPanel();
      updateStatePanel();
    });
    els.runAllBtn.addEventListener('click', () => {
      openBatch();
      setTimeout(() => runAllSamples(), 20);
    });
    els.batchRun.addEventListener('click', () => runAllSamples());
    els.batchClose.addEventListener('click', () => els.batchOverlay.classList.remove('open'));
    els.batchOverlay.addEventListener('click', (ev) => {
      if (ev.target === els.batchOverlay) els.batchOverlay.classList.remove('open');
    });
    els.batchCopy.addEventListener('click', () => {
      if (state.batchReport) copyText(JSON.stringify(state.batchReport, null, 2), '已复制验收 JSON');
    });
  }

  function openBatch() {
    els.batchOverlay.classList.add('open');
  }

  // ===================== Batch acceptance =====================

  function summarizeIssueCodes(issues) {
    const map = {};
    for (const i of issues.issues || []) {
      const key = i.severity + ':' + i.code;
      map[key] = (map[key] || 0) + 1;
    }
    return Object.keys(map).sort().map((k) => k + '×' + map[k]).join(', ');
  }

  function runAllSamples() {
    const tStart = performance.now();
    const fixedOpts = {
      dark: state.dark,
      fontScale: state.fontScale,
      rtl: state.rtl,
      streaming: false,
      interactive: false,
      width: state.viewport.w - 32,
      fixedDate: FIXED_DATE,
      mockArtifacts: MOCK_ARTIFACTS,
      mediaRefs: MOCK_MEDIA_REFS,
    };
    const results = [];
    for (const sample of SAMPLES) {
      const engine = SurfaceMod.runSampleEngine(sample, {
        streaming: !!sample.streaming,
        fixedDate: FIXED_DATE,
        mockArtifacts: MOCK_ARTIFACTS,
      });
      const renderOpts = Object.assign({}, fixedOpts, { streaming: !!sample.streaming });
      let r1 = null;
      let r2 = null;
      let layout = null;
      let sig1 = '';
      let sig2 = '';
      let metrics = {};
      let renderError = null;
      let domIssue = null;
      try {
        r1 = Render.renderOffscreen(sample.source, renderOpts);
        layout = r1.layout;
        sig1 = r1.consistencySignature;
        metrics = Object.assign({}, r1.metrics);
        domIssue = r1.issues;
      } catch (e) {
        renderError = e && e.message ? e.message : String(e);
      }
      try {
        r2 = Render.renderOffscreen(sample.source, renderOpts);
        sig2 = r2.consistencySignature;
      } catch (e) {
        renderError = renderError || (e && e.message ? e.message : String(e));
      }
      const consistent = !renderError && sig1 === sig2;
      if (r1) r1.destroy();
      if (r2) r2.destroy();
      const layoutOk = !!layout && layout.ok;
      const expectationPass = !!engine.pass;
      const pass = expectationPass && consistent && layoutOk && !renderError;
      const item = {
        id: sample.id,
        name: sample.name,
        category: sample.category,
        intentionalError: !!sample.intentionalError,
        expected: sample.expected,
        tags: sample.tags,
        checkOk: !!engine.ok,
        errors: engine.errors != null ? engine.errors : null,
        warnings: engine.warnings != null ? engine.warnings : null,
        issueCodes: engine.issues ? summarizeIssueCodes(engine.issues) : '',
        expectationPass,
        expectationFailures: engine.expectationFailures || [],
        engineDeterministic: engine.deterministic,
        expansionOk: engine.expanded != null,
        expansionExpectedOk: engine.expect ? engine.expect.expandOk !== false : true,
        pass,
        consistent,
        renderError,
        layoutOk,
        layout: layout ? {
          ok: layout.ok,
          overflow: layout.overflow.count,
          nan: layout.nan.count,
          crush: layout.crush.count,
          invalidConstraints: layout.invalidConstraints.count,
          domNodes: layout.domNodes,
          details: {
            overflow: layout.overflow.details.slice(0, 3),
            nan: layout.nan.details.slice(0, 3),
            crush: layout.crush.details.slice(0, 3),
            invalidConstraints: layout.invalidConstraints.details.slice(0, 3),
          },
        } : null,
        parseMs: engine.parseMs || 0,
        checkMs: engine.checkMs || 0,
        expandMs: engine.expandMs || 0,
        renderMs: metrics.renderMs || 0,
        domNodes: metrics.domNodes || (layout ? layout.domNodes : 0),
        components: engine.components || [],
      };
      results.push({ sample, item, engine });
    }
    const totalMs = performance.now() - tStart;
    const passed = results.filter((r) => r.item.pass).length;
    const failed = results.length - passed;
    const expectedErrorSamples = results.filter((r) => r.sample.intentionalError && !r.engine.ok);
    const expectedErrorPassed = expectedErrorSamples.filter((r) => r.item.pass).length;
    const normalSamples = results.filter((r) => !r.sample.intentionalError);
    const normalPassed = normalSamples.filter((r) => r.item.pass).length;
    const layoutIssueSamples = results.filter((r) => !r.item.layoutOk).length;
    const consistencyFailed = results.filter((r) => !r.item.consistent).length;

    // Coverage matrix from manifest tags + actual components.
    function computeCoverage(names, includeActual) {
      return names.map((name) => {
        let total = 0;
        let pass = 0;
        let samplesHit = [];
        for (const r of results) {
          const tagged = (r.sample.tags || []).includes(name);
          const actual = includeActual && r.item.components.includes(name);
          if (tagged || actual) {
            total++;
            if (r.item.pass) pass++;
            if (samplesHit.length < 6) samplesHit.push(r.sample.id);
          }
        }
        return { name, total, pass, covered: total > 0, samples: samplesHit };
      });
    }
    const coverageComponents = computeCoverage(Samples.COVERAGE_COMPONENTS, true);
    const coverageSyntax = computeCoverage(Samples.COVERAGE_SYNTAX, false);
    const maxRender = results.reduce((m, r) => Math.max(m, r.item.renderMs), 0);
    const maxParse = results.reduce((m, r) => Math.max(m, r.item.parseMs), 0);
    const slowest = results.slice().sort((a, b) => (b.item.parseMs + b.item.renderMs + b.item.checkMs) - (a.item.parseMs + a.item.renderMs + a.item.checkMs))[0];
    const report = {
      simulator: 'rikkaui-simulator-offline',
      version: 1,
      generatedAt: new Date().toISOString(),
      mode: 'browser-dom-offline',
      options: {
        viewport: { width: state.viewport.w, height: state.viewport.h, contentWidth: fixedOpts.width },
        dark: fixedOpts.dark, fontScale: fixedOpts.fontScale, rtl: fixedOpts.rtl,
        fixedDate: FIXED_DATE.toISOString(),
      },
      summary: {
        total: results.length,
        passed,
        failed,
        normalTotal: normalSamples.length,
        normalPassed,
        intentionalErrorTotal: expectedErrorSamples.length,
        intentionalErrorPassed: expectedErrorPassed,
        intentionalWarningOnly: results.filter((r) => r.sample.intentionalError && r.engine.ok).length,
        layoutIssueSamples,
        consistencyFailed,
        expansionFailures: results.filter((r) => !r.item.expansionOk).length,
        totalMs: Math.round(totalMs * 100) / 100,
        maxRenderMs: Math.round(maxRender * 100) / 100,
        maxParseMs: Math.round(maxParse * 100) / 100,
        slowest: slowest ? { id: slowest.sample.id, totalMs: Math.round((slowest.item.parseMs + slowest.item.checkMs + slowest.item.expandMs + slowest.item.renderMs) * 100) / 100 } : null,
        coverageComponents: coverageComponents.filter((c) => c.covered).length + '/' + coverageComponents.length,
        coverageSyntax: coverageSyntax.filter((c) => c.covered).length + '/' + coverageSyntax.length,
      },
      items: results.map((r) => r.item),
      coverage: { components: coverageComponents, syntax: coverageSyntax },
    };
    state.batchReport = report;
    renderBatchReport(report);
    return report;
  }

  function renderBatchReport(report) {
    const s = report.summary;
    els.batchSub.textContent = '视口 ' + report.options.viewport.width + '×' + report.options.viewport.height +
      ' · 深色=' + report.options.dark + ' · 字体=' + report.options.fontScale + '× · RTL=' + report.options.rtl +
      ' · 生成于 ' + report.generatedAt;
    els.batchBody.innerHTML = '';
    const cards = document.createElement('div');
    cards.className = 'summary-cards';
    const cardDefs = [
      ['样例总数', s.total, ''],
      ['通过', s.passed, s.failed === 0 ? 'ok' : (s.passed > 0 ? 'ok' : 'bad')],
      ['失败', s.failed, s.failed > 0 ? 'bad' : 'ok'],
      ['预期错误样例通过', s.intentionalErrorPassed + '/' + s.intentionalErrorTotal, 'ok'],
      ['正常样例通过', s.normalPassed + '/' + s.normalTotal, s.normalPassed === s.normalTotal ? 'ok' : 'bad'],
      ['布局问题样例', s.layoutIssueSamples, s.layoutIssueSamples > 0 ? 'warn' : 'ok'],
    ];
    for (const [lbl, num, cls] of cardDefs) {
      const c = document.createElement('div');
      c.className = 'summary-card ' + cls;
      const n = document.createElement('div');
      n.className = 'num';
      n.textContent = String(num);
      const l = document.createElement('div');
      l.className = 'lbl';
      l.textContent = lbl;
      c.appendChild(n);
      c.appendChild(l);
      cards.appendChild(c);
    }
    els.batchBody.appendChild(cards);

    const meta = document.createElement('div');
    meta.className = 'chips';
    meta.style.marginBottom = '10px';
    const metaItems = [
      '总耗时 ' + s.totalMs + ' ms',
      '最慢渲染 ' + s.maxRenderMs + ' ms',
      '最慢解析 ' + s.maxParseMs + ' ms',
      '慢样例 ' + (s.slowest ? s.slowest.id + ' (' + s.slowest.totalMs + ' ms)' : '—'),
      '一致性失败 ' + s.consistencyFailed,
      '展开保护触发 ' + s.expansionFailures,
      '组件覆盖 ' + s.coverageComponents,
      '语法覆盖 ' + s.coverageSyntax,
    ];
    for (const text of metaItems) {
      const p = document.createElement('span');
      p.className = 'pill';
      p.textContent = text;
      meta.appendChild(p);
    }
    els.batchBody.appendChild(meta);

    const tableWrap = document.createElement('div');
    tableWrap.className = 'batch-table-wrap';
    const table = document.createElement('table');
    table.className = 'batch-table';
    const thead = document.createElement('thead');
    const trh = document.createElement('tr');
    for (const h of ['编号', '名称', '分类', '预期', 'Checker', '展开', '布局', '一致性', '耗时 ms', '结果', '问题/失败原因']) {
      const th = document.createElement('th');
      th.textContent = h;
      trh.appendChild(th);
    }
    thead.appendChild(trh);
    table.appendChild(thead);
    const tbody = document.createElement('tbody');
    for (const item of report.items) {
      const tr = document.createElement('tr');
      if (!item.pass) tr.className = 'row-fail';
      const layoutText = item.layout ? ('ov ' + item.layout.overflow + ' / nan ' + item.layout.nan + ' / crush ' + item.layout.crush + ' / inv ' + item.layout.invalidConstraints) : '—';
      const failure = [];
      if (item.expectationFailures && item.expectationFailures.length) failure.push(item.expectationFailures.join('; '));
      if (item.renderError) failure.push('render: ' + item.renderError);
      if (!item.consistent) failure.push('DOM 不一致');
      if (!item.layoutOk) failure.push('布局问题: ' + layoutText);
      if (item.issueCodes) failure.push('[' + item.issueCodes + ']');
      const cells = [
        item.id,
        item.name + (item.intentionalError ? ' · 故意错误' : ''),
        item.category,
        item.intentionalError ? '预期错误/告警' : '正常渲染',
        item.checkOk ? 'ok' : ('errors ' + item.errors),
        item.expansionOk ? 'ok' : '预算保护',
        item.layoutOk ? 'ok' : layoutText,
        item.consistent ? '一致' : '不一致',
        String(Math.round((item.parseMs + item.checkMs + item.expandMs + item.renderMs) * 100) / 100),
        item.pass ? 'PASS' : 'FAIL',
        failure.join(' | '),
      ];
      for (const c of cells) {
        const td = document.createElement('td');
        td.textContent = c;
        tr.appendChild(td);
      }
      tbody.appendChild(tr);
    }
    table.appendChild(tbody);
    tableWrap.appendChild(table);
    els.batchBody.appendChild(tableWrap);

    function renderCoverage(title, items) {
      const h = document.createElement('div');
      h.className = 'cov-col-title';
      h.textContent = title + '（' + items.filter((i) => i.covered).length + '/' + items.length + ' 覆盖）';
      els.batchBody.appendChild(h);
      const grid = document.createElement('div');
      grid.className = 'coverage-grid';
      for (const it of items) {
        const cell = document.createElement('div');
        cell.className = 'coverage-cell ' + (it.covered ? 'covered' : 'missing');
        const name = document.createElement('span');
        name.className = 'coverage-name';
        name.textContent = it.name;
        name.title = it.samples && it.samples.length ? '样例：' + it.samples.join(', ') : '未覆盖';
        const count = document.createElement('span');
        count.className = 'coverage-count';
        count.textContent = it.covered ? (it.pass + '/' + it.total) : '0';
        cell.appendChild(name);
        cell.appendChild(count);
        grid.appendChild(cell);
      }
      els.batchBody.appendChild(grid);
    }
    renderCoverage('组件覆盖矩阵（覆盖数/样例数，pass/total）', report.coverage.components);
    renderCoverage('语法定语覆盖矩阵', report.coverage.syntax);
  }

  // ===================== Init =====================

  function init() {
    parseUrlConfig();
    populateFilters();
    els.darkToggle.checked = state.dark;
    els.rtlToggle.checked = state.rtl;
    els.streamingToggle.checked = state.streaming;
    els.fontScaleSelect.value = String(state.fontScale);
    els.customWidth.value = String(state.viewport.w);
    if (state.viewportKey !== 'custom') els.viewportSelect.value = state.viewportKey;
    else els.viewportSelect.value = 'custom';
    bindControls();
    const initial = state.initialSampleId && SAMPLES.find((s) => s.id === state.initialSampleId) ? state.initialSampleId : SAMPLES[0].id;
    selectSample(initial);
    // Initial layout + consistency check (sync).
    try {
      runLayoutPanel();
      runConsistencyPanel();
    } catch (_) { /* ignore */ }
    state.ready = true;
    window.__rikkaSim = {
      ready: true,
      samples: SAMPLES,
      selectSample(id) { selectSample(id); return state.selectedId; },
      setSource(src, opts = {}) {
        els.editor.value = String(src);
        if (opts.streaming != null) {
          state.streaming = !!opts.streaming;
          els.streamingToggle.checked = state.streaming;
        }
        applySource(true);
        return this.getSnapshot();
      },
      getSnapshot() {
        return {
          sampleId: state.selectedId,
          source: state.instance ? state.instance.source : els.editor.value,
          check: state.lastCheck,
          layout: state.lastLayout,
          consistency: state.lastConsistency,
          metrics: state.instance ? state.instance.metrics : null,
          state: state.instance && state.instance.surface ? safeValue(state.instance.surface.snapshot()) : null,
          issues: state.lastCheck ? state.lastCheck.issues : [],
        };
      },
      runAll() { return runAllSamples(); },
      getReport() { return state.batchReport; },
      openBatch,
      render: Render,
      core: NS,
    };
    document.dispatchEvent(new CustomEvent('rikkasim-ready'));
    if (state.autoBatch && !state.screenshotMode) {
      setTimeout(() => {
        openBatch();
        runAllSamples();
      }, 50);
    }
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
})();
