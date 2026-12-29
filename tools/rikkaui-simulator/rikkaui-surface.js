/* RikkaUI offline simulator — reactive surface, expansion, clocks/queries, sample engine runner.
 * Mirrors RikkaUiSurface.kt and RikkaUiExpansion.kt.
 */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});
  const Expr = NS.Expr;
  const Parser = NS.Parser;
  const Checker = NS.Checker;
  const Tags = NS.Tags;
  const DataBridge = NS.DataBridge;
  const Helpers = Expr.helpers;

  function isPlainMap(v) {
    return Helpers.isPlainMap(v);
  }
  function toPlainObject(map) {
    const out = {};
    for (const [k, v] of map) out[k] = v;
    return out;
  }
  function visibilityAttrs(node) {
    return (node.attrs || []).filter((a) => a.name === 'show' || a.name === 'bind:show' || a.name === '...');
  }
  function stableExprJson(expr) {
    if (expr == null) return 'null';
    if (Array.isArray(expr)) return '[' + expr.map(stableExprJson).join(',') + ']';
    if (typeof expr === 'object') {
      const keys = Object.keys(expr).sort();
      return '{' + keys.map((k) => JSON.stringify(k) + ':' + stableExprJson(expr[k])).join(',') + '}';
    }
    if (typeof expr === 'number') {
      if (Number.isNaN(expr)) return '"NaN"';
      if (!Number.isFinite(expr)) return expr > 0 ? '"Inf"' : '"-Inf"';
      return String(expr);
    }
    return JSON.stringify(expr);
  }

  function pad2(n) {
    return String(n).padStart(2, '0');
  }

  function localTimeString(d, includeSecondsAlways = false) {
    const hh = pad2(d.getHours());
    const mm = pad2(d.getMinutes());
    const ss = d.getSeconds();
    if (!includeSecondsAlways && ss === 0) return hh + ':' + mm;
    return hh + ':' + mm + ':' + pad2(ss);
  }
  function dateString(d) {
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());
  }
  function weekdayIndexIso(d) {
    const day = d.getDay();
    return day === 0 ? 7 : day;
  }
  function weekdayEn(d) {
    return ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'][d.getDay()];
  }
  function weekdayLocal(d) {
    try {
      return new Intl.DateTimeFormat(undefined, { weekday: 'long' }).format(d);
    } catch (_) {
      return weekdayEn(d);
    }
  }
  function timezoneId() {
    try {
      return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
    } catch (_) {
      return 'UTC';
    }
  }
  function utcOffset(d) {
    const mins = -d.getTimezoneOffset();
    const sign = mins >= 0 ? '+' : '-';
    const abs = Math.abs(mins);
    return sign + pad2(Math.floor(abs / 60)) + ':' + pad2(abs % 60);
  }
  function deviceTimeSnapshot(d) {
    const now = d instanceof Date ? d : new Date(d == null ? Date.now() : d);
    const time = localTimeString(now, false);
    const date = dateString(now);
    return {
      year: now.getFullYear(),
      month: now.getMonth() + 1,
      day: now.getDate(),
      weekday: weekdayLocal(now),
      weekday_en: weekdayEn(now),
      weekday_index: weekdayIndexIso(now),
      date,
      time,
      datetime: date + 'T' + time,
      timezone: timezoneId(),
      utc_offset: utcOffset(now),
      timestamp_ms: now.getTime(),
    };
  }

  function persistKeyId(key) {
    return (key.shared ? 'shared:' : 'own:') + key.name;
  }

  class RikkaUiSurface {
    constructor(opts = {}) {
      this.onToast = opts.onToast || (() => {});
      this.onCopy = opts.onCopy || (() => {});
      this.onOpenUrl = opts.onOpenUrl || (() => {});
      this.onReply = opts.onReply || (() => {});
      this.onDataDraft = opts.onDataDraft || ((text) => this.onReply(text, false));
      this.onInvalidData = opts.onInvalidData || (() => {});
      this.onIntent = opts.onIntent || (() => {});
      this.onExportCard = opts.onExportCard || (() => {});
      this.onLoadPersisted = opts.onLoadPersisted || (() => null);
      this.onSavePersisted = opts.onSavePersisted || (() => {});
      this.onSnapshotChanged = opts.onSnapshotChanged || (() => {});
      this.fixedDate = opts.fixedDate || null;
      this.mockArtifacts = opts.mockArtifacts || {};
      this.events = [];
      this.warnings = [];
      this.evalErrorCount = 0;

      this.state = new Map();
      this.defaults = new Map();
      this.derived = new Map();
      this.templates = new Map();
      this.computing = new Set();
      this.streaming = false;
      this.currentOrigin = 'USER_GESTURE';
      this.currentCardExport = null;
      this.persistedScopes = new Map();
      this.loadedPersistKeys = new Map();
      this.handlerScope = null;
      this.activeHandlerDepth = 0;
      const initSnap = opts.initialSnapshot || {};
      this.initialMemorySnapshot = new Map(Object.keys(initSnap).map((k) => [k, initSnap[k]]));

      this.queries = [];
      this.timers = [];
      this.clocks = new Map();
      this.clockValues = new Map();
      this.clockRevision = 0;
      this.primaryPersistKey = null;
      this.version = 0;
      this.rootScope = new Expr.RikkaScope();
      this.builtins = Expr.createBuiltins();
      this.declarationRevision = 0;
      this.derivedCache = new Map();
      this.derivedCacheKey = null;

      const self = this;
      const record = (type, detail) => {
        const ev = { type, detail, origin: self.currentOrigin, time: Date.now() };
        self.events.push(ev);
        if (self.events.length > 200) self.events.shift();
      };

      this.actionBuiltins = {
        tool: Expr.makeCallable((args) => {
          if (self.currentOrigin !== 'USER_BUTTON' || self.streaming) return null;
          if (args[0] === 'get_time_info') {
            const snap = deviceTimeSnapshot(self.fixedDate || new Date());
            record('tool', { name: 'get_time_info', value: snap });
            return snap;
          }
          return null;
        }, 'action'),
        reset: Expr.makeCallable((args) => {
          const locals = self.handlerScope ? self.handlerScope.localFields : null;
          if (args.length === 0 && locals != null) {
            self.reset(...Array.from(locals.values()));
          } else {
            const names = args.filter((x) => x != null).map((x) => String(x)).map((n) => (locals && locals.has(n) ? locals.get(n) : n));
            self.reset(...names);
          }
          record('reset', { args: args.map((x) => (x == null ? null : x)) });
          return null;
        }, 'action'),
        toast: Expr.makeCallable((args) => {
          const text = args[0] == null ? null : String(args[0]);
          if (text != null && text.trim() !== '') {
            self.onToast(text);
            record('toast', { text });
          }
          return null;
        }, 'action'),
        copy: Expr.makeCallable((args) => {
          if (self.currentOrigin === 'TIMER_SYSTEM') return null;
          if (args[0] != null) {
            const text = String(args[0]);
            self.onCopy(text);
            record('copy', { text });
          }
          return null;
        }, 'action'),
        open: Expr.makeCallable((args) => {
          if (self.currentOrigin === 'TIMER_SYSTEM') return null;
          if (args[0] != null) {
            const url = String(args[0]);
            self.onOpenUrl(url);
            record('open', { url });
          }
          return null;
        }, 'action'),
        reply: Expr.makeCallable((args) => {
          if (self.currentOrigin === 'TIMER_SYSTEM') return null;
          const text = (args[0] == null ? '' : String(args[0])).trim();
          if (text === '') return null;
          const opts = isPlainMap(args[1]) ? args[1] : null;
          if (opts && Object.prototype.hasOwnProperty.call(opts, 'data')) {
            const data = DataBridge.encodeReplyData(opts.data);
            if (data == null) {
              self.onInvalidData();
              record('invalidData', { text });
            } else {
              self.onDataDraft(text + '\n\n' + data);
              record('replyData', { text, data });
            }
            return null;
          }
          const wantsImmediate = Expr.isTruthy(opts ? opts.immediate : null);
          const allowImmediate = wantsImmediate && self.currentOrigin === 'USER_BUTTON';
          self.onReply(text, allowImmediate);
          record('reply', { text, immediate: allowImmediate, requestedImmediate: wantsImmediate });
          return null;
        }, 'action'),
        intent: Expr.makeCallable((args) => {
          if (self.currentOrigin === 'TIMER_SYSTEM') return null;
          const kind = args[0] == null ? null : String(args[0]);
          const payload = isPlainMap(args[1]) ? args[1] : null;
          const spec = DataBridge.parseIntent(kind, payload);
          if (spec == null) return null;
          self.onIntent(spec);
          record('intent', { spec });
          return null;
        }, 'action'),
        exportCard: Expr.makeCallable((args) => {
          if (self.currentOrigin === 'TIMER_SYSTEM') return null;
          let mode = args[0] == null ? '' : String(args[0]).trim().toLowerCase();
          if (mode === '') mode = 'png';
          if (mode === 'png' && self.currentCardExport != null) {
            self.currentCardExport();
            record('exportCard', { mode, scope: 'card' });
          } else {
            self.onExportCard(mode, args.length > 1 ? args[1] : null);
            record('exportCard', { mode, scope: 'document' });
          }
          return null;
        }, 'action'),
      };

      this.timerActions = {};
      for (const name of Object.keys(this.actionBuiltins)) {
        if (name === 'reset') this.timerActions[name] = this.actionBuiltins[name];
        else this.timerActions[name] = Expr.makeCallable(() => null, 'action');
      }

      const hostFunctions = this.builtins;
      this.host = {
        lookup(name) {
          if (self.clocks.has(name)) {
            const rev = self.clockRevision;
            void rev;
            return [true, self.clockValues.has(name) ? self.clockValues.get(name) : null];
          }
          if (self.state.has(name)) return [true, self.state.get(name)];
          if (self.derived.has(name)) return [true, self.computeDerived(name, self.derived.get(name))];
          return [false, null];
        },
        assign(name, value) {
          self.set(name, value);
        },
        isComputed(name) {
          return self.clocks.has(name) || self.derived.has(name);
        },
        functions: hostFunctions,
        get actions() {
          return self.currentOrigin === 'TIMER_SYSTEM' ? self.timerActions : self.actionBuiltins;
        },
        warn(message) {
          self.warnings.push(message);
          if (self.warnings.length > 100) self.warnings.shift();
        },
      };
    }

    get(name) {
      return this.host.lookup(name)[1];
    }

    set(name, value) {
      if (this.clocks.has(name) || this.derived.has(name)) return;
      if (this.state.has(name) && Expr.deepEqual(this.state.get(name), value)) return;
      this.state.set(name, value);
      this.version++;
      this.notifyStateChanged(new Set([name]));
    }

    reset(...names) {
      const targets = names.length === 0 ? Array.from(this.defaults.keys()) : names;
      const changedNames = new Set();
      for (const n of targets) {
        if (this.defaults.has(n)) {
          this.state.set(n, this.defaults.get(n));
          changedNames.add(n);
        }
      }
      if (changedNames.size > 0) {
        this.version++;
        this.notifyStateChanged(changedNames);
      }
    }

    notifyStateChanged(changedNames) {
      const snap = this.snapshot();
      this.onSnapshotChanged(snap);
      for (const [id, entry] of this.persistedScopes) {
        const pKey = entry.key;
        const varNames = entry.vars;
        let touched = false;
        for (const n of changedNames) {
          if (varNames.has(n)) {
            touched = true;
            break;
          }
        }
        if (!touched) continue;
        const subset = {};
        for (const v of varNames) {
          if ((!pKey.shared || changedNames.has(v)) && this.state.has(v)) subset[v] = this.state.get(v);
        }
        this.onSavePersisted(pKey, subset);
      }
    }

    getTemplate(name) {
      return this.templates.get(name) || null;
    }

    snapshot() {
      return toPlainObject(this.state);
    }

    get persistKeys() {
      return Array.from(this.persistedScopes.values()).map((e) => e.key);
    }

    restorePersisted(key, values) {
      const id = persistKeyId(key);
      this.loadedPersistKeys.set(id, values || {});
      const entry = this.persistedScopes.get(id);
      if (!entry) return;
      for (const name of entry.vars) {
        if (Object.prototype.hasOwnProperty.call(values || {}, name) && !Expr.deepEqual(this.state.get(name), values[name])) {
          this.state.set(name, values[name]);
          this.version++;
        }
      }
    }

    localScope(owner, parent, instance) {
      const fields = new Map();
      for (const child of owner.children || []) {
        if (child.t !== 'Element' || child.name !== 'state') continue;
        if (stateScopeOf(child) !== 'LOCAL') continue;
        for (const attr of child.attrs) {
          if (attr.name === 'scope' || attr.name === 'persist' || attr.name === '...' || fields.has(attr.name)) continue;
          const key = ':local:' + instance + ':' + attr.name;
          fields.set(attr.name, key);
          if (!this.defaults.has(key)) {
            const initial = this.evalAttr(attr.value, parent);
            this.defaults.set(key, initial);
            this.state.set(key, this.initialMemorySnapshot.has(key) ? this.initialMemorySnapshot.get(key) : initial);
          }
        }
      }
      if (fields.size === 0) return parent;
      const scope = new Expr.RikkaScope(parent, fields);
      for (const [name, key] of fields) {
        scope.declare(name, this.state.get(key), {
          scope: this.rootScope,
          expr: { t: 'Ident', name: key },
        });
      }
      return scope;
    }

    computeDerived(name, expr) {
      const key = this.version + '|' + this.clockRevision + '|' + this.declarationRevision;
      if (key !== this.derivedCacheKey) {
        this.derivedCache.clear();
        this.derivedCacheKey = key;
      }
      if (this.derivedCache.has(name)) return this.derivedCache.get(name);
      if (this.computing.has(name)) return null;
      this.computing.add(name);
      let succeeded = false;
      let result = null;
      try {
        result = Expr.evaluate(expr, this.rootScope, this.host);
        succeeded = true;
      } catch (_) {
        result = null;
      } finally {
        this.computing.delete(name);
      }
      if (succeeded) this.derivedCache.set(name, result);
      return result;
    }

    update(doc) {
      this.streaming = !!doc.streaming;
      const nextDerived = new Map();
      const nextTemplates = new Map();
      const nextQueries = [];
      const nextTimers = [];
      const nextClocks = new Map();
      let timerCounter = 0;
      let declarationsChanged = false;
      const self = this;

      function loadPersisted(key) {
        const id = persistKeyId(key);
        if (!self.loadedPersistKeys.has(id)) {
          const loaded = self.onLoadPersisted(key);
          self.loadedPersistKeys.set(id, loaded || {});
        }
        return self.loadedPersistKeys.get(id);
      }

      function visit(nodes) {
        for (const node of nodes) {
          if (node.t === 'IfNode') {
            node.branches.forEach((b) => visit(b.children));
          } else if (node.t === 'Element') {
            if (node.origin !== 'TAG' || node.svg) {
              if (!node.svg) visit(node.children);
              continue;
            }
            if (node.name === 'state') {
              const scope = stateScopeOf(node);
              if (scope === 'LOCAL') continue;
              const persistAttr = node.attrs.find((a) => a.name === 'persist');
              const rawPersist = self.evalAttr(persistAttr ? persistAttr.value : null, self.rootScope);
              const persistName = DataBridge.sanitizePersistKey(rawPersist == null ? null : String(rawPersist));
              const persistKey = persistName != null ? { name: persistName, shared: scope === 'CONVERSATION' } : null;
              if (persistKey != null && self.primaryPersistKey == null) self.primaryPersistKey = persistKey.name;
              const id = persistKey != null ? persistKeyId(persistKey) : null;
              const persistedMap = persistKey != null ? loadPersisted(persistKey) : null;
              if (persistKey != null && !self.persistedScopes.has(id)) {
                self.persistedScopes.set(id, { key: persistKey, vars: new Set() });
              }
              const scopeVars = persistKey != null ? self.persistedScopes.get(id).vars : null;
              for (const attr of node.attrs) {
                if (attr.name === 'persist' || attr.name === 'scope' || attr.name === '...') continue;
                if (!self.defaults.has(attr.name)) {
                  if (scopeVars != null) scopeVars.add(attr.name);
                  declarationsChanged = true;
                  const initVal = self.evalAttr(attr.value, self.rootScope);
                  self.defaults.set(attr.name, initVal);
                  if (!self.state.has(attr.name)) {
                    let restored;
                    if (persistedMap != null && Object.prototype.hasOwnProperty.call(persistedMap, attr.name)) restored = persistedMap[attr.name];
                    else if (self.initialMemorySnapshot.has(attr.name)) restored = self.initialMemorySnapshot.get(attr.name);
                    else restored = initVal;
                    self.state.set(attr.name, restored);
                  }
                }
              }
            } else if (node.name === 'derive') {
              for (const attr of node.attrs) {
                if (attr.value.k === 'expr') nextDerived.set(attr.name, attr.value.expr);
              }
            } else if (node.name === 'define') {
              const nameAttr = node.attrs.find((a) => a.name === 'name');
              const n = nameAttr && nameAttr.value.k === 'static' ? String(nameAttr.value.value) : null;
              if (n != null && n.trim() !== '' && node.closed) nextTemplates.set(n, node);
            } else if (node.name === 'query') {
              const artAttr = node.attrs.find((a) => a.name === 'artifact');
              const intoAttr = node.attrs.find((a) => a.name === 'into');
              const artIdRaw = self.evalAttr(artAttr ? artAttr.value : null, self.rootScope);
              const intoRaw = self.evalAttr(intoAttr ? intoAttr.value : null, self.rootScope);
              const artId = artIdRaw == null ? '' : String(artIdRaw).trim();
              const into = intoRaw == null ? '' : String(intoRaw).trim();
              if (node.attrs.some((a) => a.name === 'source')) {
                const fixed = (key) => {
                  const a = node.attrs.find((x) => x.name === key);
                  return a && a.value.k === 'static' && a.value.value != null ? String(a.value.value).trim() : null;
                };
                if (fixed('source') === 'clock' && fixed('into') === into && into !== '' &&
                  artId === '' && nextClocks.size < 8 && !nextClocks.has(into)) {
                  nextClocks.set(into, fixed('refresh') === 'second');
                }
                continue;
              }
              const formatAttr = node.attrs.find((a) => a.name === 'format');
              const formatRaw = self.evalAttr(formatAttr ? formatAttr.value : null, self.rootScope);
              const format = formatRaw == null ? null : String(formatRaw).trim();
              const defAttr = node.attrs.find((a) => a.name === 'default');
              const defVal = defAttr != null ? self.evalAttr(defAttr.value, self.rootScope) : [];
              if (artId !== '' && into !== '') {
                nextQueries.push({ artifactId: artId, format, into, defaultValue: defVal });
                if (!self.defaults.has(into)) {
                  self.defaults.set(into, defVal);
                  declarationsChanged = true;
                }
                if (!self.state.has(into)) {
                  self.state.set(into, defVal);
                  declarationsChanged = true;
                }
              }
            } else if (node.name === 'timer') {
              const tickAttr = node.attrs.find((a) => a.name === 'on:tick' || a.name === 'onTick');
              const onTick = tickAttr && tickAttr.value.k === 'expr' ? tickAttr.value.expr : null;
              if (onTick != null) {
                const idAttr = node.attrs.find((a) => a.name === 'id');
                const idRaw = self.evalAttr(idAttr ? idAttr.value : null, self.rootScope);
                const id = (idRaw != null && String(idRaw).trim() !== '') ? String(idRaw) : 'timer_' + (timerCounter++);
                const intervalAttr = node.attrs.find((a) => a.name === 'interval');
                const runningAttr = node.attrs.find((a) => a.name === 'running');
                const maxTicksAttr = node.attrs.find((a) => a.name === 'maxTicks');
                nextTimers.push({
                  id,
                  intervalAttr: intervalAttr ? intervalAttr.value : null,
                  runningAttr: runningAttr ? runningAttr.value : null,
                  maxTicksAttr: maxTicksAttr ? maxTicksAttr.value : null,
                  onTickExpr: onTick,
                });
              }
            } else {
              visit(node.children);
            }
          }
        }
      }
      visit(doc.children);
      const filteredClocks = new Map();
      for (const [k, v] of nextClocks) {
        if (!this.defaults.has(k) && !nextDerived.has(k)) filteredClocks.set(k, v);
      }
      let derivedChanged = this.derived.size !== nextDerived.size;
      if (!derivedChanged) {
        for (const [k, v] of nextDerived) {
          if (!this.derived.has(k) || stableExprJson(this.derived.get(k)) !== stableExprJson(v)) {
            derivedChanged = true;
            break;
          }
        }
      }
      let clocksChanged = this.clocks.size !== filteredClocks.size;
      if (!clocksChanged) {
        for (const [k, v] of filteredClocks) {
          if (this.clocks.get(k) !== v) {
            clocksChanged = true;
            break;
          }
        }
      }
      if (derivedChanged || declarationsChanged || clocksChanged) this.declarationRevision++;
      this.derived = nextDerived;
      this.templates = nextTemplates;
      this.queries = nextQueries;
      this.timers = nextTimers;
      this.clocks = filteredClocks;
    }

    evalExpr(expr, scope = this.rootScope) {
      try {
        return Expr.evaluate(expr, scope, this.host);
      } catch (_) {
        this.evalErrorCount++;
        return null;
      }
    }

    evalAttr(attr, scope = this.rootScope) {
      if (attr == null) return null;
      if (attr.k === 'static') return attr.value;
      if (attr.k === 'expr') return this.evalExpr(attr.expr, scope);
      if (attr.k === 'template') {
        let out = '';
        for (const part of attr.parts) {
          if (part.k === 'lit') out += part.text;
          else {
            const d = Expr.displayValue(this.evalExpr(part.expr, scope));
            out += d == null ? '' : d;
          }
        }
        return out;
      }
      return null;
    }

    warnRuntime(message) {
      if (!message) return;
      if (!this.warnings.includes(message) && this.warnings.length < 40) {
        this.warnings.push(message);
      }
    }

    makeTemplateHandler(expr, callerScope) {
      const self = this;
      const fn = Expr.makeCallable((args) => {
        if (self.activeHandlerDepth <= 0) return null;
        const ev = args && args.length > 0 ? args[0] : null;
        self.runHandler(expr, callerScope, ev, self.currentOrigin, self.currentCardExport);
        return null;
      }, 'templateHandler');
      fn.__rikkaTemplateHandler = true;
      return fn;
    }

    runHandler(expr, scope = this.rootScope, eventValue = null, origin = 'USER_GESTURE', exportPng = null) {
      const prevOrigin = this.currentOrigin;
      const previousScope = this.handlerScope;
      const previousExport = this.currentCardExport;
      this.handlerScope = scope;
      this.currentCardExport = exportPng || null;
      this.currentOrigin = origin;
      this.activeHandlerDepth++;
      try {
        if (expr.t === 'Arrow') {
          Expr.runAction(expr, scope, this.host, eventValue);
        } else {
          const local = scope.child();
          local.declare('$value', eventValue);
          local.declare('$event', { value: eventValue });
          Expr.runAction(expr, local, this.host, eventValue);
        }
      } catch (_) {
        this.evalErrorCount++;
      } finally {
        this.activeHandlerDepth--;
        this.currentOrigin = prevOrigin;
        this.handlerScope = previousScope;
        this.currentCardExport = previousExport;
      }
    }

    writeBinding(expr, value, scope = this.rootScope) {
      if (expr == null || (expr.t !== 'Ident' && expr.t !== 'Member')) return;
      try {
        const local = scope.child();
        local.declare('$next', value);
        const assign = { t: 'Assign', op: '=', target: expr, value: { t: 'Ident', name: '$next' } };
        Expr.runAction(assign, local, this.host);
      } catch (_) {
        this.evalErrorCount++;
      }
    }

    refreshClocks(nowDate) {
      const now = nowDate instanceof Date ? nowDate : new Date(nowDate == null ? (this.fixedDate || Date.now()) : nowDate);
      const snapshot = deviceTimeSnapshot(now);
      let changed = false;
      const baseTime = localTimeString(now, false);
      for (const [name, seconds] of this.clocks) {
        const formatted = seconds ? baseTime + ':' + pad2(now.getSeconds()) : baseTime;
        const next = Object.assign({}, snapshot, { time: formatted });
        const prev = this.clockValues.get(name);
        if (!Expr.deepEqual(prev, next)) {
          this.clockValues.set(name, next);
          changed = true;
        }
      }
      if (changed) this.clockRevision++;
    }

    resolveQueries() {
      for (const q of this.queries) {
        const art = this.mockArtifacts[q.artifactId];
        let raw = null;
        let hint = null;
        if (typeof art === 'string') raw = art;
        else if (art && typeof art === 'object') {
          raw = art.content != null ? art.content : (art.raw != null ? art.raw : null);
          hint = art.hint != null ? art.hint : (art.format != null ? art.format : null);
        }
        const parsed = raw != null ? DataBridge.parseArtifactPayload(raw, q.format, hint) : null;
        const val = parsed != null ? parsed : q.defaultValue;
        if (!Expr.deepEqual(this.state.get(q.into), val)) {
          this.state.set(q.into, val);
          this.version++;
        }
      }
    }
  }

  function stateScopeOf(node) {
    const attr = node.attrs.find((a) => a.name === 'scope');
    const value = attr && attr.value.k === 'static' ? attr.value.value : null;
    if (value === 'local' || value === 'card') return 'LOCAL';
    if (value === 'conversation') return 'CONVERSATION';
    return 'SEGMENT';
  }

  class TooLarge extends Error {}

  class RikkaUiExpansion {
    constructor(surface) {
      this.surface = surface;
      this.remaining = 2048;
    }
    evalEachList(value) {
      if (Array.isArray(value)) return value.slice(0, 500);
      if (typeof value === 'number') {
        const n = Math.max(0, Math.min(500, Expr.kotlinToInt(value)));
        return Array.from({ length: n }, (_, i) => i);
      }
      return [];
    }
    expand(nodes) {
      try {
        return this.visit(nodes, this.surface.rootScope, null, 0, '');
      } catch (e) {
        if (e instanceof TooLarge) return null;
        throw e;
      }
    }
    visit(nodes, parent, slot, depth, instance = '') {
      if (depth > 80) throw new TooLarge();
      const out = [];
      let scope = parent;
      for (const node of nodes) {
        this.remaining--;
        if (this.remaining < 0) throw new TooLarge();
        if (node.t === 'ConstNode') {
          if (scope === parent) scope = parent.child();
          Expr.declarePattern(scope, node.pattern, this.surface.evalExpr(node.expr, scope));
          out.push(node);
        } else if (node.t === 'IfNode') {
          let branch = null;
          for (const b of node.branches) {
            if (b.test == null || Expr.isTruthy(this.surface.evalExpr(b.test, scope))) {
              branch = b;
              break;
            }
          }
          if (branch != null) {
            out.push({
              t: 'Scoped',
              children: this.visit(branch.children, scope, slot, depth + 1, instance),
              scope,
            });
          }
        } else if (node.t === 'EachNode') {
          const items = this.evalEachList(this.surface.evalExpr(node.list, scope));
          if (items.length === 0 && node.empty != null) {
            out.push({
              t: 'Scoped',
              children: this.visit(node.empty, scope, slot, depth + 1, instance),
              scope,
            });
          }
          items.forEach((item, index) => {
            this.remaining--;
            if (this.remaining < 0) throw new TooLarge();
            const inner = scope.child();
            const member = Expr.member(node.list, null, Expr.literal(index), true, false);
            Expr.declarePattern(inner, node.pattern, item, { scope, expr: member });
            if (node.index != null) inner.declare(node.index, index);
            const path = instance + '/' + node.pos + '[' + index + ']';
            out.push({
              t: 'Scoped',
              children: this.visit(node.children, inner, slot, depth + 1, path),
              scope: inner,
            });
          });
        } else if (node.t === 'Element') {
          if (!node.svg && Tags.DECLARATION_TAGS.has(node.name)) continue;
          if (!node.svg && node.name === 'slot') {
            if (slot != null) {
              const children = this.visit(slot.nodes, slot.scope, slot.outer, depth + 1, instance + '/' + node.pos);
              out.push({
                t: 'Scoped',
                children,
                scope: slot.scope,
                showAttrs: visibilityAttrs(node),
                showScope: scope,
              });
            }
            continue;
          }
          const template = node.svg ? null : this.surface.getTemplate(node.name);
          if (template != null) {
            const inner = this.surface.rootScope.child();
            const propsAttr = template.attrs.find((a) => a.name === 'props');
            if (propsAttr && propsAttr.value.k === 'static' && propsAttr.value.value != null) {
              String(propsAttr.value.value).split(/[\s,]+/).filter((s) => s.trim() !== '').forEach((p) => {
                inner.declare(p.replace(/\?$/, ''), null);
              });
            }
            for (const attr of node.attrs) {
              if (attr.name === '...') continue;
              if (attr.name.startsWith('bind:')) {
                const propName = attr.name.slice(5);
                if (propName) {
                  const val = this.surface.evalAttr(attr.value, scope);
                  const alias = (attr.value.k === 'expr' && (attr.value.expr.t === 'Ident' || attr.value.expr.t === 'Member'))
                    ? { scope, expr: attr.value.expr }
                    : null;
                  inner.declare(propName, val, alias);
                }
              } else if (attr.name.startsWith('on:')) {
                const ev = attr.name.slice(3);
                if (ev && attr.value.k === 'expr') {
                  const camel = 'on' + ev.charAt(0).toUpperCase() + ev.slice(1);
                  inner.declare(camel, this.surface.makeTemplateHandler(attr.value.expr, scope));
                }
              } else if (/^on[A-Z]/.test(attr.name) && attr.value.k === 'expr') {
                inner.declare(attr.name, this.surface.makeTemplateHandler(attr.value.expr, scope));
              } else if (!attr.name.includes(':')) {
                inner.declare(attr.name, this.surface.evalAttr(attr.value, scope));
              }
            }
            const path = instance + '/' + node.pos;
            const local = this.surface.localScope(template, inner, path);
            const children = this.visit(template.children, local, { nodes: node.children, scope, outer: slot }, depth + 1, path);
            out.push({
              t: 'Scoped',
              children,
              scope: local,
              showAttrs: visibilityAttrs(node),
              showScope: scope,
            });
          } else if (!node.svg && node.name === 'card') {
            const local = this.surface.localScope(node, scope, instance + '/' + node.pos);
            const card = Object.assign({}, node, {
              children: this.visit(node.children, local, slot, depth + 1, instance),
            });
            out.push(local === scope ? card : { t: 'Scoped', children: [card], scope: local });
          } else {
            out.push(node.children.length === 0 ? node : Object.assign({}, node, {
              children: this.visit(node.children, scope, slot, depth + 1, instance),
            }));
          }
        } else {
          out.push(node);
        }
      }
      return out;
    }
  }

  // ===================== AST helpers / coverage =====================

  function collectComponentTags(nodes, out = new Set()) {
    for (const node of nodes || []) {
      switch (node.t) {
        case 'Element':
          out.add(node.name);
          collectComponentTags(node.children, out);
          break;
        case 'IfNode':
          node.branches.forEach((b) => collectComponentTags(b.children, out));
          break;
        case 'EachNode':
          collectComponentTags(node.children, out);
          if (node.empty) collectComponentTags(node.empty, out);
          break;
        case 'Scoped':
          collectComponentTags(node.children, out);
          break;
        default:
          break;
      }
    }
    return out;
  }

  function countNodes(nodes, counts = {}) {
    for (const node of nodes || []) {
      counts[node.t] = (counts[node.t] || 0) + 1;
      if (node.t === 'Element' || node.t === 'Scoped') countNodes(node.children, counts);
      else if (node.t === 'IfNode') node.branches.forEach((b) => countNodes(b.children, counts));
      else if (node.t === 'EachNode') {
        countNodes(node.children, counts);
        if (node.empty) countNodes(node.empty, counts);
      }
    }
    return counts;
  }

  function structureSignature(nodes) {
    function sigNode(n) {
      switch (n.t) {
        case 'Markdown': return ['MD', n.text];
        case 'Text': return ['TX', n.value];
        case 'ExprNode': return ['EX', n.src];
        case 'ConstNode': return ['CO', n.pattern, stableExprJson(n.expr)];
        case 'IfNode': return ['IF', n.branches.map((b) => [b.test ? stableExprJson(b.test) : null, b.children.map(sigNode)])];
        case 'EachNode': return ['EA', stableExprJson(n.list), n.pattern, n.index, n.key ? stableExprJson(n.key) : null, n.children.map(sigNode), n.empty ? n.empty.map(sigNode) : null];
        case 'Element': return ['EL', n.name, n.attrs.map((a) => [a.name, a.value.k === 'static' ? ['S', a.value.value] : a.value.k === 'expr' ? ['E', a.value.src] : ['T', a.value.parts.length]]), n.children.map(sigNode), !!n.svg, !!n.closed];
        case 'LegacyBlock': return ['LB', n.source];
        case 'LegacyHtmlWidget': return ['LH', n.html, !!n.complete];
        case 'ArtifactRef': return ['AR', n.id];
        case 'Scoped': return ['SC', n.children.map(sigNode)];
        default: return [n.t];
      }
    }
    return JSON.stringify(nodes.map(sigNode));
  }

  function expansionSignature(nodes) {
    function sigNode(n) {
      switch (n.t) {
        case 'Element': return ['EL', n.name, n.attrs.map((a) => [a.name, a.value.k]), n.children.map(sigNode), !!n.svg, !!n.closed];
        case 'Scoped': return ['SC', n.children.map(sigNode)];
        case 'Markdown': return ['MD', n.text];
        case 'Text': return ['TX', n.value];
        case 'ExprNode': return ['EX', n.src];
        case 'ConstNode': return ['CO', stableExprJson(n.expr)];
        case 'LegacyBlock': return ['LB', n.source];
        case 'LegacyHtmlWidget': return ['LH', n.html];
        case 'ArtifactRef': return ['AR', n.id];
        default: return [n.t];
      }
    }
    return JSON.stringify(nodes.map(sigNode));
  }

  function nowMs() {
    if (typeof performance !== 'undefined' && performance.now) return performance.now();
    return Date.now();
  }

  function defaultExpect(sample) {
    return Object.assign({
      checkOk: !sample.intentionalError,
      errorCodes: [],
      warningCodes: [],
      forbiddenCodes: [],
      expandOk: true,
    }, sample.expect || {});
  }

  function checkExpectation(checkResult, expect, expansion) {
    const failures = [];
    if (checkResult.ok !== expect.checkOk) {
      failures.push('check.ok=' + checkResult.ok + ' expected ' + expect.checkOk);
    }
    for (const code of expect.errorCodes || []) {
      if (!checkResult.issues.some((i) => i.code === code && i.severity === 'error')) {
        failures.push('missing error code ' + code);
      }
    }
    for (const code of expect.warningCodes || []) {
      if (!checkResult.issues.some((i) => i.code === code && i.severity === 'warning')) {
        failures.push('missing warning code ' + code);
      }
    }
    for (const code of expect.forbiddenCodes || []) {
      if (checkResult.issues.some((i) => i.code === code)) {
        failures.push('forbidden issue code ' + code);
      }
    }
    if (expect.expandOk === false && expansion != null) {
      failures.push('expected expansion failure (budget/depth)');
    }
    if (expect.expandOk !== false && expansion == null) {
      failures.push('unexpected expansion failure (budget/depth)');
    }
    return failures;
  }

  function runSampleEngine(sample, opts = {}) {
    const expect = defaultExpect(sample);
    const streaming = opts.streaming != null ? opts.streaming : !!sample.streaming;
    const fixedDate = opts.fixedDate || new Date(2026, 11, 28, 7, 3, 0);
    const mockArtifacts = opts.mockArtifacts || {};
    const failures = [];
    const report = { id: sample.id, name: sample.name, category: sample.category, intentionalError: !!sample.intentionalError };
    let doc = null;
    let checkResult = null;
    let expansion = null;
    try {
      let t0 = nowMs();
      doc = Parser.parse(sample.source, streaming);
      report.parseMs = nowMs() - t0;
      t0 = nowMs();
      checkResult = Checker.check(sample.source);
      report.checkMs = nowMs() - t0;
      report.ok = checkResult.ok;
      report.errors = checkResult.errors;
      report.warnings = checkResult.warnings;
      report.issues = checkResult.issues;
      report.repairMessage = Checker.repairMessage(checkResult);
      const surface = new RikkaUiSurface({
        fixedDate,
        mockArtifacts,
        onToast: () => {},
        onCopy: () => {},
        onOpenUrl: () => {},
        onReply: () => {},
        onDataDraft: () => {},
        onInvalidData: () => {},
        onIntent: () => {},
        onExportCard: () => {},
        onLoadPersisted: () => null,
        onSavePersisted: () => {},
        onSnapshotChanged: () => {},
      });
      report.surface = surface;
      t0 = nowMs();
      surface.update(doc);
      surface.resolveQueries();
      if (surface.clocks.size > 0) surface.refreshClocks(fixedDate);
      report.updateMs = nowMs() - t0;
      t0 = nowMs();
      expansion = new RikkaUiExpansion(surface).expand(doc.children);
      report.expandMs = nowMs() - t0;
      report.expanded = expansion;
      report.complete = doc.complete;
      report.parserDiagnostics = doc.diagnostics;
      report.components = Array.from(collectComponentTags(doc.children));
      report.expandedComponents = expansion ? Array.from(collectComponentTags(expansion)) : [];
      report.nodeCounts = countNodes(doc.children);
      report.expandedNodeCounts = expansion ? countNodes(expansion) : null;
      report.stateSnapshot = surface.snapshot();
      report.parsedChildren = doc.children.length;
      report.expandedChildren = expansion ? expansion.length : null;
      report.warnings = surface.warnings.slice();
      report.evalErrorCount = surface.evalErrorCount;
      report.signature = structureSignature(doc.children);
      report.expansionSignature = expansion ? expansionSignature(expansion) : null;
      const expectationFailures = checkExpectation(checkResult, expect, expansion);
      failures.push(...expectationFailures);
      report.expect = expect;
      report.expectationFailures = expectationFailures;
      report.pass = failures.length === 0;

      // Determinism: parse/check/expand twice with fresh surface; compare structure + diagnostics + state.
      const doc2 = Parser.parse(sample.source, streaming);
      const check2 = Checker.check(sample.source);
      const surface2 = new RikkaUiSurface({ fixedDate, mockArtifacts });
      surface2.update(doc2);
      surface2.resolveQueries();
      if (surface2.clocks.size > 0) surface2.refreshClocks(fixedDate);
      const expansion2 = new RikkaUiExpansion(surface2).expand(doc2.children);
      const deterministic =
        structureSignature(doc2.children) === report.signature &&
        JSON.stringify(check2.issues || []) === JSON.stringify(checkResult.issues || []) &&
        (expansion == null ? expansion2 == null : expansion2 != null && expansionSignature(expansion2) === report.expansionSignature) &&
        JSON.stringify(surface2.snapshot()) === JSON.stringify(report.stateSnapshot);
      report.deterministic = deterministic;
      if (!deterministic) {
        failures.push('non-deterministic engine output across repeated runs');
        report.pass = false;
      }
    } catch (e) {
      failures.push('runtime exception: ' + (e && e.message ? e.message : String(e)));
      report.exception = e && e.stack ? e.stack : String(e);
      report.pass = false;
    }
    report.failures = failures;
    return report;
  }

  NS.Surface = {
    RikkaUiSurface,
    RikkaUiExpansion,
    deviceTimeSnapshot,
    localTimeString,
    persistKeyId,
    stateScopeOf,
    collectComponentTags,
    countNodes,
    structureSignature,
    expansionSignature,
    defaultExpect,
    checkExpectation,
    runSampleEngine,
    nowMs,
  };

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = NS;
  }
})(typeof globalThis !== 'undefined' ? globalThis : this);
