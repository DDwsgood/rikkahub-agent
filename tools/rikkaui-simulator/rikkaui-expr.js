/* RikkaUI offline simulator — expression engine, ordering, numeric range, data bridge.
 * Pure JS, no DOM / no external dependencies. Mirrors RikkaUiExpr.kt, RikkaUiOrdering.kt,
 * RikkaUiNumberRange.kt and RikkaUiDataBridge.kt (current repository implementation).
 */
(function (root) {
  'use strict';
  const NS = (root.RikkaSim = root.RikkaSim || {});

  class ExprSyntaxError extends Error {
    constructor(message, pos, incomplete = false) {
      super(message);
      this.name = 'ExprSyntaxError';
      this.pos = pos || 0;
      this.incomplete = incomplete;
    }
  }
  class ExprRuntimeError extends Error {
    constructor(message) {
      super(message);
      this.name = 'ExprRuntimeError';
    }
  }

  const MAX_STEPS = 100000;
  const MAX_DEPTH = 64;
  const MAX_STRING = 100000;
  const MAX_ARRAY = 10000;
  const FORBIDDEN_KEYS = new Set(['__proto__', 'constructor', 'prototype']);
  const MUTATORS = new Set(['push', 'pop', 'shift', 'unshift', 'splice']);

  function isLetterChar(ch) {
    return /[\p{L}]/u.test(ch);
  }
  function isDigitChar(ch) {
    return ch >= '0' && ch <= '9';
  }
  function isLetterOrDigitChar(ch) {
    return isLetterChar(ch) || isDigitChar(ch);
  }

  function makeCallable(fn, kind = 'safe') {
    return {
      __rikkaCallable: true,
      kind,
      call(args) {
        return fn(args || []);
      },
    };
  }
  function isCallable(v) {
    return !!v && typeof v === 'object' && v.__rikkaCallable === true;
  }
  function isPureArrow(v) {
    return v instanceof PureArrow;
  }

  function mapGet(obj, key) {
    if (obj == null) return null;
    if (Object.prototype.hasOwnProperty.call(obj, key)) {
      const v = obj[key];
      return v === undefined ? null : v;
    }
    return null;
  }
  function mapHas(obj, key) {
    return obj != null && Object.prototype.hasOwnProperty.call(obj, key);
  }
  function isPlainMap(v) {
    return v !== null && typeof v === 'object' && !Array.isArray(v) && !isCallable(v) && !(v instanceof PureArrow);
  }
  function mapKeys(obj) {
    return obj == null ? [] : Object.keys(obj);
  }

  function kotlinToInt(d) {
    if (typeof d !== 'number' || Number.isNaN(d)) return 0;
    if (d >= 2147483647) return 2147483647;
    if (d <= -2147483648) return -2147483648;
    return Math.trunc(d);
  }
  function roundToInt(d) {
    if (typeof d !== 'number' || !Number.isFinite(d)) return 0;
    return Math.floor(d + 0.5);
  }
  function kotlinRound(d) {
    if (!Number.isFinite(d)) return d;
    return Math.floor(d + 0.5);
  }

  function parseKotlinDouble(raw) {
    const s = String(raw).trim();
    if (s === '') return null;
    if (/^[+-]?NaN$/i.test(s)) return NaN;
    if (/^[+-]?Infinity$/i.test(s)) return s.startsWith('-') ? -Infinity : Infinity;
    if (!/^[+-]?(?:(?:\d+\.?\d*)|(?:\.\d+))(?:[eE][+-]?\d+)?$/.test(s)) return null;
    const v = Number(s);
    return Number.isNaN(v) ? null : v;
  }

  function jsToString(v) {
    if (v === null || v === undefined) return '';
    if (typeof v === 'string') return v;
    if (typeof v === 'boolean') return v ? 'true' : 'false';
    if (typeof v === 'number') {
      if (Number.isNaN(v)) return 'NaN';
      if (!Number.isFinite(v)) return v > 0 ? 'Infinity' : '-Infinity';
      return formatNum(v);
    }
    if (Array.isArray(v)) return v.map((x) => jsToString(x)).join(',');
    if (isCallable(v) || isPureArrow(v)) return '[function]';
    if (isPlainMap(v)) return '[object Object]';
    return String(v);
  }

  function formatNum(d) {
    if (typeof d !== 'number' || !Number.isFinite(d)) return '';
    const asLong = Math.trunc(d);
    if (d === asLong && Math.abs(d) < 1e15) return String(asLong);
    let s = String(d);
    if (/e/i.test(s)) {
      const parts = s.toLowerCase().split('e');
      let mant = parts[0];
      if (!mant.includes('.')) mant += '.0';
      s = mant + 'E' + String(parseInt(parts[1], 10));
    }
    return s;
  }

  function toDouble(v) {
    if (typeof v === 'number') return v;
    if (typeof v === 'boolean') return v ? 1 : 0;
    if (typeof v === 'string') {
      const t = v.trim();
      if (t === '') return 0;
      const parsed = parseKotlinDouble(t);
      return parsed === null ? NaN : parsed;
    }
    if (v == null) return 0;
    return NaN;
  }

  function isTruthy(v) {
    if (v == null) return false;
    if (typeof v === 'boolean') return v;
    if (typeof v === 'number') return v !== 0 && !Number.isNaN(v);
    if (typeof v === 'string') return v.length > 0;
    return true;
  }

  function displayValue(v) {
    if (v == null || typeof v === 'boolean') return null;
    if (isCallable(v) || isPureArrow(v)) return null;
    if (typeof v === 'string') return v;
    if (typeof v === 'number') return Number.isFinite(v) ? formatNum(v) : null;
    if (Array.isArray(v)) {
      const parts = [];
      for (const item of v) {
        const d = displayValue(item);
        if (d != null) parts.push(d);
      }
      return parts.join(', ');
    }
    if (isPlainMap(v)) return '[object Object]';
    return String(v);
  }

  // ===================== Brace Scanner =====================

  function skipQuoted(src, start, quote) {
    let i = start + 1;
    const n = src.length;
    while (i < n) {
      const c = src[i];
      if (c === '\\') {
        i += 2;
        continue;
      }
      if (c === quote) return i + 1;
      if (c === '\n') return -1;
      i++;
    }
    return -1;
  }

  function skipTemplate(src, start) {
    let i = start + 1;
    const n = src.length;
    while (i < n) {
      const c = src[i];
      if (c === '\\') {
        i += 2;
        continue;
      }
      if (c === '`') return i + 1;
      if (c === '$' && i + 1 < n && src[i + 1] === '{') {
        const close = findClosingBrace(src, i + 1);
        if (close < 0) return -1;
        i = close + 1;
        continue;
      }
      i++;
    }
    return -1;
  }

  function findClosingBrace(src, openPos) {
    if (openPos >= src.length || src[openPos] !== '{') return -1;
    let depth = 0;
    let i = openPos;
    const n = src.length;
    while (i < n) {
      const ch = src[i];
      if (ch === '\'' || ch === '"') {
        i = skipQuoted(src, i, ch);
        if (i < 0) return -1;
      } else if (ch === '`') {
        i = skipTemplate(src, i);
        if (i < 0) return -1;
      } else if (ch === '/') {
        if (i + 1 < n && src[i + 1] === '/') {
          const nl = src.indexOf('\n', i + 2);
          i = nl < 0 ? n : nl + 1;
        } else if (i + 1 < n && src[i + 1] === '*') {
          const end = src.indexOf('*/', i + 2);
          if (end < 0) return -1;
          i = end + 2;
        } else {
          i++;
        }
      } else if (ch === '{') {
        depth++;
        i++;
      } else if (ch === '}') {
        depth--;
        if (depth === 0) return i;
        i++;
      } else {
        i++;
      }
    }
    return -1;
  }

  // ===================== Tokenizer =====================

  const MULTI_PUNCT = [
    '===', '!==', '...', '**=', '&&=', '||=', '??=',
    '==', '!=', '<=', '>=', '&&', '||', '??', '=>',
    '?.', '**', '++', '--', '+=', '-=', '*=', '/=', '%=',
  ];

  function unescapeChar(c) {
    switch (c) {
      case 'n': return '\n';
      case 'r': return '\r';
      case 't': return '\t';
      case '\\': return '\\';
      case '\'': return '\'';
      case '"': return '"';
      case '`': return '`';
      default: return c;
    }
  }

  function tokenize(src) {
    const out = [];
    let i = 0;
    const n = src.length;
    while (i < n) {
      const ch = src[i];
      if (/\s/.test(ch)) {
        i++;
        continue;
      }
      if (ch === '/' && i + 1 < n && src[i + 1] === '/') {
        const nl = src.indexOf('\n', i + 2);
        i = nl < 0 ? n : nl + 1;
        continue;
      }
      if (ch === '/' && i + 1 < n && src[i + 1] === '*') {
        const end = src.indexOf('*/', i + 2);
        if (end < 0) throw new ExprSyntaxError('Unclosed comment', i, true);
        i = end + 2;
        continue;
      }
      if (isDigitChar(ch) || (ch === '.' && i + 1 < n && isDigitChar(src[i + 1]))) {
        const start = i;
        if (ch === '0' && i + 1 < n && (src[i + 1] === 'x' || src[i + 1] === 'X')) {
          i += 2;
          while (i < n && (/[0-9a-fA-F]/.test(src[i]))) i++;
          const raw = src.substring(start, i);
          const hex = raw.substring(2);
          if (hex === '' || !/^[0-9a-fA-F]+$/.test(hex)) throw new ExprSyntaxError('Bad hex number ' + raw, start);
          let v;
          try {
            v = parseInt(hex, 16);
          } catch (_) {
            v = NaN;
          }
          if (!Number.isFinite(v)) throw new ExprSyntaxError('Bad hex number ' + raw, start);
          out.push({ kind: 'NUM', text: raw, pos: start, num: v });
        } else {
          while (i < n && (isDigitChar(src[i]) || src[i] === '_')) i++;
          if (i < n && src[i] === '.' && (i + 1 >= n || src[i + 1] !== '.')) {
            i++;
            while (i < n && (isDigitChar(src[i]) || src[i] === '_')) i++;
          }
          if (i < n && (src[i] === 'e' || src[i] === 'E')) {
            i++;
            if (i < n && (src[i] === '+' || src[i] === '-')) i++;
            while (i < n && isDigitChar(src[i])) i++;
          }
          const raw = src.substring(start, i).replace(/_/g, '');
          const v = parseKotlinDouble(raw);
          if (v === null) throw new ExprSyntaxError('Bad number ' + raw, start);
          out.push({ kind: 'NUM', text: raw, pos: start, num: v });
        }
        continue;
      }
      if (ch === '\'' || ch === '"') {
        const start = i;
        let sb = '';
        i++;
        let closed = false;
        while (i < n) {
          const c = src[i];
          if (c === '\\' && i + 1 < n) {
            sb += unescapeChar(src[i + 1]);
            i += 2;
            continue;
          }
          if (c === ch) {
            closed = true;
            i++;
            break;
          }
          sb += c;
          i++;
        }
        if (!closed) throw new ExprSyntaxError('Unclosed string', start, true);
        out.push({ kind: 'STR', text: sb, pos: start });
        continue;
      }
      if (ch === '`') {
        const start = i;
        i++;
        const quasis = [];
        const exprs = [];
        let sb = '';
        let closed = false;
        while (i < n) {
          const c = src[i];
          if (c === '\\' && i + 1 < n) {
            sb += unescapeChar(src[i + 1]);
            i += 2;
            continue;
          }
          if (c === '`') {
            quasis.push(sb);
            closed = true;
            i++;
            break;
          }
          if (c === '$' && i + 1 < n && src[i + 1] === '{') {
            const close = findClosingBrace(src, i + 1);
            if (close < 0) throw new ExprSyntaxError('Unclosed template expression', i, true);
            quasis.push(sb);
            sb = '';
            exprs.push(src.substring(i + 2, close));
            i = close + 1;
            continue;
          }
          sb += c;
          i++;
        }
        if (!closed) throw new ExprSyntaxError('Unclosed template string', start, true);
        out.push({ kind: 'TPL', text: '', pos: start, tplQuasis: quasis, tplExprs: exprs });
        continue;
      }
      if (isLetterChar(ch) || ch === '_' || ch === '$') {
        const start = i;
        i++;
        while (i < n && (isLetterOrDigitChar(src[i]) || src[i] === '_' || src[i] === '$')) i++;
        out.push({ kind: 'IDENT', text: src.substring(start, i), pos: start });
        continue;
      }
      let mp = null;
      for (const p of MULTI_PUNCT) {
        if (src.startsWith(p, i)) {
          mp = p;
          break;
        }
      }
      if (mp != null) {
        out.push({ kind: 'PUNCT', text: mp, pos: i });
        i += mp.length;
        continue;
      }
      out.push({ kind: 'PUNCT', text: ch, pos: i });
      i++;
    }
    out.push({ kind: 'EOF', text: '', pos: n });
    return out;
  }

  // ===================== AST Helpers =====================

  const E = {
    literal: (value) => ({ t: 'Literal', value }),
    ident: (name) => ({ t: 'Ident', name }),
    member: (obj, propName, propExpr, computed, optional) => ({ t: 'Member', obj, propName, propExpr, computed, optional }),
    call: (callee, args, optional = false) => ({ t: 'Call', callee, args, optional }),
    unary: (op, arg) => ({ t: 'Unary', op, arg }),
    binary: (op, left, right) => ({ t: 'Binary', op, left, right }),
    logical: (op, left, right) => ({ t: 'Logical', op, left, right }),
    cond: (test, thenBranch, elseBranch) => ({ t: 'Cond', test, thenBranch, elseBranch }),
    array: (items) => ({ t: 'ArrayLit', items }),
    object: (props) => ({ t: 'ObjectLit', props }),
    templateStr: (quasis, exprs) => ({ t: 'TemplateStr', quasis, exprs }),
    arrow: (params, body) => ({ t: 'Arrow', params, body }),
    assign: (op, target, value) => ({ t: 'Assign', op, target, value }),
    update: (op, target, prefix) => ({ t: 'Update', op, target, prefix }),
    block: (body) => ({ t: 'Block', body }),
    ifStmt: (test, thenBranch, elseBranch) => ({ t: 'IfStmt', test, thenBranch, elseBranch }),
    returnStmt: (arg) => ({ t: 'ReturnStmt', arg }),
    letStmt: (pattern, init) => ({ t: 'LetStmt', pattern, init }),
  };

  // ===================== Parser =====================

  class Parser {
    constructor(tokens) {
      this.tokens = tokens;
      this.pos = 0;
    }
    cur() {
      return this.tokens[Math.min(this.pos, this.tokens.length - 1)];
    }
    peek(offset = 1) {
      return this.tokens[Math.min(this.pos + offset, this.tokens.length - 1)];
    }
    next() {
      const t = this.cur();
      if (this.pos < this.tokens.length - 1) this.pos++;
      return t;
    }
    isPunct(s) {
      return this.cur().kind === 'PUNCT' && this.cur().text === s;
    }
    isIdent(s) {
      return this.cur().kind === 'IDENT' && this.cur().text === s;
    }
    matchPunct(s) {
      if (!this.isPunct(s)) return false;
      this.next();
      return true;
    }
    matchIdent(s) {
      if (!this.isIdent(s)) return false;
      this.next();
      return true;
    }
    expectPunct(s) {
      if (!this.matchPunct(s)) {
        throw new ExprSyntaxError('Expected "' + s + '"', this.cur().pos, this.cur().kind === 'EOF');
      }
    }
    expectIdent(label) {
      const t = this.cur();
      if (t.kind !== 'IDENT') {
        throw new ExprSyntaxError('Expected ' + label, t.pos, t.kind === 'EOF');
      }
      this.next();
      return t.text;
    }
    parseProgram() {
      const stmts = [];
      while (this.cur().kind !== 'EOF') {
        while (this.matchPunct(';')) { /* skip */ }
        if (this.cur().kind === 'EOF') break;
        stmts.push(this.parseStmt());
        this.matchPunct(';');
      }
      if (stmts.length === 0) return E.literal(null);
      if (stmts.length === 1) return stmts[0];
      return E.block(stmts);
    }
    parseStmt() {
      if (this.isIdent('const') || this.isIdent('let') || this.isIdent('var')) {
        this.next();
        const pat = this.parsePattern();
        const init = this.matchPunct('=') ? this.parseExpr() : null;
        return E.letStmt(pat, init);
      }
      if (this.isIdent('return')) {
        this.next();
        const arg = (this.cur().kind === 'EOF' || this.isPunct(';') || this.isPunct('}')) ? null : this.parseExpr();
        return E.returnStmt(arg);
      }
      if (this.isIdent('if')) {
        this.next();
        this.expectPunct('(');
        const test = this.parseExpr();
        this.expectPunct(')');
        const thenB = this.parseBlockOrStmt();
        const elseB = this.matchIdent('else') ? this.parseBlockOrStmt() : null;
        return E.ifStmt(test, thenB, elseB);
      }
      if (this.isPunct('{')) {
        if (this.looksLikeObjectLiteral()) return this.parseExpr();
        return this.parseBlock();
      }
      return this.parseExpr();
    }
    parseBlockOrStmt() {
      return (this.isPunct('{') && !this.looksLikeObjectLiteral()) ? this.parseBlock() : this.parseStmt();
    }
    parseBlock() {
      this.expectPunct('{');
      const body = [];
      while (this.cur().kind !== 'EOF' && !this.isPunct('}')) {
        while (this.matchPunct(';')) { /* skip */ }
        if (this.isPunct('}')) break;
        body.push(this.parseStmt());
        this.matchPunct(';');
      }
      this.expectPunct('}');
      return E.block(body);
    }
    looksLikeObjectLiteral() {
      if (!this.isPunct('{')) return false;
      const p1 = this.peek(1);
      const p2 = this.peek(2);
      if (p1.kind === 'PUNCT' && p1.text === '}') return true;
      if (p1.kind === 'PUNCT' && p1.text === '...') return true;
      if ((p1.kind === 'IDENT' || p1.kind === 'STR' || p1.kind === 'NUM') &&
        p2.kind === 'PUNCT' && p2.text === ':') return true;
      return false;
    }
    parsePattern() {
      if (this.matchPunct('{')) {
        const names = [];
        while (!this.isPunct('}') && this.cur().kind !== 'EOF') {
          names.push(this.expectIdent('property name'));
          if (!this.matchPunct(',')) break;
        }
        this.expectPunct('}');
        return { k: 'object', names };
      }
      if (this.matchPunct('[')) {
        const names = [];
        while (!this.isPunct(']') && this.cur().kind !== 'EOF') {
          names.push(this.expectIdent('element name'));
          if (!this.matchPunct(',')) break;
        }
        this.expectPunct(']');
        return { k: 'array', names };
      }
      return { k: 'ident', name: this.expectIdent('identifier') };
    }
    parseExpr() {
      return this.parseAssign();
    }
    parseAssign() {
      const arrow = this.tryParseArrow();
      if (arrow != null) return arrow;
      const left = this.parseCond();
      const t = this.cur();
      if (t.kind === 'PUNCT' && ['=', '+=', '-=', '*=', '/=', '%=', '**=', '&&=', '||=', '??='].includes(t.text)) {
        this.next();
        const right = this.parseAssign();
        return E.assign(t.text, left, right);
      }
      return left;
    }
    tryParseArrow() {
      const saved = this.pos;
      if (this.cur().kind === 'IDENT' && this.peek(1).kind === 'PUNCT' && this.peek(1).text === '=>') {
        const id = this.next().text;
        this.next();
        const body = (this.isPunct('{') && !this.looksLikeObjectLiteral()) ? this.parseBlock() : this.parseAssign();
        return E.arrow([{ k: 'ident', name: id }], body);
      }
      if (this.isPunct('(')) {
        try {
          this.next();
          const params = [];
          if (!this.isPunct(')')) {
            while (true) {
              params.push(this.parsePattern());
              if (!this.matchPunct(',')) break;
            }
          }
          if (this.matchPunct(')') && this.matchPunct('=>')) {
            const body = (this.isPunct('{') && !this.looksLikeObjectLiteral()) ? this.parseBlock() : this.parseAssign();
            return E.arrow(params, body);
          }
        } catch (_) {
          // backtrack
        }
        this.pos = saved;
      }
      return null;
    }
    parseCond() {
      const test = this.parseNullish();
      if (this.matchPunct('?')) {
        const thenB = this.parseAssign();
        this.expectPunct(':');
        const elseB = this.parseAssign();
        return E.cond(test, thenB, elseB);
      }
      return test;
    }
    parseNullish() {
      let left = this.parseOr();
      while (this.matchPunct('??')) left = E.logical('??', left, this.parseOr());
      return left;
    }
    parseOr() {
      let left = this.parseAnd();
      while (this.matchPunct('||')) left = E.logical('||', left, this.parseAnd());
      return left;
    }
    parseAnd() {
      let left = this.parseEq();
      while (this.matchPunct('&&')) left = E.logical('&&', left, this.parseEq());
      return left;
    }
    parseEq() {
      let left = this.parseRel();
      while (this.cur().kind === 'PUNCT' && ['==', '===', '!=', '!=='].includes(this.cur().text)) {
        const op = this.next().text;
        left = E.binary(op, left, this.parseRel());
      }
      return left;
    }
    parseRel() {
      let left = this.parseAdd();
      while ((this.cur().kind === 'PUNCT' && ['<', '<=', '>', '>='].includes(this.cur().text)) || this.isIdent('in')) {
        const op = this.next().text;
        left = E.binary(op, left, this.parseAdd());
      }
      return left;
    }
    parseAdd() {
      let left = this.parseMul();
      while (this.cur().kind === 'PUNCT' && (this.cur().text === '+' || this.cur().text === '-')) {
        const op = this.next().text;
        left = E.binary(op, left, this.parseMul());
      }
      return left;
    }
    parseMul() {
      let left = this.parsePow();
      while (this.cur().kind === 'PUNCT' && ['*', '/', '%'].includes(this.cur().text)) {
        const op = this.next().text;
        left = E.binary(op, left, this.parsePow());
      }
      return left;
    }
    parsePow() {
      const left = this.parseUnary();
      if (this.matchPunct('**')) return E.binary('**', left, this.parsePow());
      return left;
    }
    parseUnary() {
      const t = this.cur();
      if (t.kind === 'PUNCT' && ['!', '-', '+'].includes(t.text)) {
        this.next();
        return E.unary(t.text, this.parseUnary());
      }
      if (t.kind === 'PUNCT' && (t.text === '++' || t.text === '--')) {
        this.next();
        return E.update(t.text, this.parsePostfix(), true);
      }
      if (this.isIdent('typeof') || this.isIdent('await')) {
        const op = this.next().text;
        return E.unary(op, this.parseUnary());
      }
      return this.parsePostfix();
    }
    parsePostfix() {
      let expr = this.parsePrimary();
      while (true) {
        if (this.matchPunct('.')) {
          const t = this.cur();
          if (t.kind !== 'IDENT') {
            throw new ExprSyntaxError('Expected property name after "."', t.pos, t.kind === 'EOF');
          }
          this.next();
          expr = E.member(expr, t.text, null, false, false);
        } else if (this.matchPunct('?.')) {
          if (this.matchPunct('[')) {
            const prop = this.parseExpr();
            this.expectPunct(']');
            expr = E.member(expr, null, prop, true, true);
          } else if (this.matchPunct('(')) {
            const args = this.parseArgList();
            expr = E.call(expr, args, true);
          } else {
            const name = this.expectIdent('property name');
            expr = E.member(expr, name, null, false, true);
          }
        } else if (this.matchPunct('[')) {
          const prop = this.parseExpr();
          this.expectPunct(']');
          expr = E.member(expr, null, prop, true, false);
        } else if (this.matchPunct('(')) {
          const args = this.parseArgList();
          expr = E.call(expr, args, false);
        } else if (this.cur().kind === 'PUNCT' && (this.cur().text === '++' || this.cur().text === '--')) {
          const op = this.next().text;
          expr = E.update(op, expr, false);
        } else {
          return expr;
        }
      }
    }
    parseArgList() {
      const args = [];
      if (!this.isPunct(')')) {
        while (true) {
          if (this.matchPunct('...')) {
            args.push({ k: 'spread', arg: this.parseExpr() });
          } else {
            args.push({ k: 'value', expr: this.parseExpr() });
          }
          if (!this.matchPunct(',')) break;
          if (this.isPunct(')')) break;
        }
      }
      this.expectPunct(')');
      return args;
    }
    parsePrimary() {
      const t = this.cur();
      if (t.kind === 'NUM') {
        this.next();
        return E.literal(t.num);
      }
      if (t.kind === 'STR') {
        this.next();
        return E.literal(t.text);
      }
      if (t.kind === 'TPL') {
        this.next();
        const parsedExprs = t.tplExprs.map((src) => parseExpression(src));
        return E.templateStr(t.tplQuasis, parsedExprs);
      }
      if (t.kind === 'IDENT') {
        this.next();
        switch (t.text) {
          case 'true': return E.literal(true);
          case 'false': return E.literal(false);
          case 'null':
          case 'undefined': return E.literal(null);
          default: return E.ident(t.text);
        }
      }
      if (t.kind === 'PUNCT') {
        if (t.text === '(') {
          this.next();
          const inner = this.parseExpr();
          this.expectPunct(')');
          return inner;
        }
        if (t.text === '[') {
          this.next();
          const items = [];
          while (!this.isPunct(']') && this.cur().kind !== 'EOF') {
            if (this.matchPunct('...')) items.push({ k: 'spread', arg: this.parseExpr() });
            else items.push({ k: 'value', expr: this.parseExpr() });
            if (!this.matchPunct(',')) break;
            if (this.isPunct(']')) break;
          }
          this.expectPunct(']');
          return E.array(items);
        }
        if (t.text === '{') {
          this.next();
          const props = [];
          while (!this.isPunct('}') && this.cur().kind !== 'EOF') {
            if (this.matchPunct('...')) {
              props.push({ k: 'spread', arg: this.parseExpr() });
            } else if (this.matchPunct('[')) {
              const keyE = this.parseExpr();
              this.expectPunct(']');
              this.expectPunct(':');
              const valE = this.parseExpr();
              props.push({ k: 'prop', key: null, keyExpr: keyE, computed: true, value: valE });
            } else {
              const kTok = this.cur();
              let keyStr;
              if (kTok.kind === 'IDENT' || kTok.kind === 'STR' || kTok.kind === 'NUM') {
                this.next();
                keyStr = kTok.text;
              } else {
                throw new ExprSyntaxError('Expected object key', kTok.pos);
              }
              if (this.matchPunct(':')) {
                props.push({ k: 'prop', key: keyStr, keyExpr: null, computed: false, value: this.parseExpr() });
              } else if (kTok.kind === 'IDENT') {
                props.push({ k: 'prop', key: keyStr, keyExpr: null, computed: false, value: E.ident(keyStr) });
              } else {
                throw new ExprSyntaxError('Expected ":" after key', this.cur().pos);
              }
            }
            if (!this.matchPunct(',')) break;
            if (this.isPunct('}')) break;
          }
          this.expectPunct('}');
          return E.object(props);
        }
        throw new ExprSyntaxError('Unexpected token "' + t.text + '"', t.pos);
      }
      throw new ExprSyntaxError('Unexpected end of expression', t.pos, true);
    }
  }

  function parseExpression(src) {
    const trimmed = String(src == null ? '' : src).trim();
    if (trimmed === '') throw new ExprSyntaxError('Empty expression', 0, true);
    const parser = new Parser(tokenize(trimmed));
    const expr = parser.parseExpr();
    if (parser.cur().kind !== 'EOF') {
      throw new ExprSyntaxError('Unexpected token "' + parser.cur().text + '"', parser.cur().pos);
    }
    return expr;
  }

  function parseProgram(src) {
    const trimmed = String(src == null ? '' : src).trim();
    if (trimmed === '') throw new ExprSyntaxError('Empty program', 0, true);
    const parser = new Parser(tokenize(trimmed));
    return parser.parseProgram();
  }

  function parseEachHeader(header) {
    const tokens = tokenize(String(header == null ? '' : header).trim());
    const parser = new Parser(tokens);
    const list = parser.parseExpr();
    if (!parser.matchIdent('as')) {
      throw new ExprSyntaxError('Expected "as" in {#each}', parser.cur().pos);
    }
    const pattern = parser.parsePattern();
    let index = null;
    if (parser.matchPunct(',')) {
      index = parser.expectIdent('loop index');
    }
    let key = null;
    if (parser.matchPunct('(')) {
      key = parser.parseExpr();
      parser.expectPunct(')');
    }
    if (parser.cur().kind !== 'EOF') {
      throw new ExprSyntaxError('Unexpected token "' + parser.cur().text + '" in {#each}', parser.cur().pos);
    }
    return { list, pattern, index, key };
  }

  // ===================== Scopes =====================

  class RikkaScope {
    constructor(parent = null, localFields = parent ? parent.localFields : null) {
      this.parent = parent;
      this.localFields = localFields;
      this.vars = new Map();
      this.aliases = null;
    }
    declare(name, value, alias = null) {
      this.vars.set(name, value);
      if (alias != null) {
        if (this.aliases == null) this.aliases = new Map();
        this.aliases.set(name, alias);
      }
      return this;
    }
    owner(name) {
      let cur = this;
      while (cur != null) {
        if (cur.vars.has(name)) return cur;
        cur = cur.parent;
      }
      return null;
    }
    read(name) {
      return this.vars.has(name) ? this.vars.get(name) : null;
    }
    write(name, value) {
      this.vars.set(name, value);
    }
    aliasOf(name) {
      return this.aliases ? (this.aliases.get(name) || null) : null;
    }
    child() {
      return new RikkaScope(this);
    }
  }

  // ===================== Step Budget =====================

  class StepBudget {
    constructor() {
      this.steps = 0;
    }
    tick() {
      this.steps++;
      if (this.steps > MAX_STEPS) throw new ExprRuntimeError('Expression step limit exceeded');
    }
  }

  let activeBudget = null;
  let arrowDepth = 0;

  function withActiveBudget(budget, block) {
    const previous = activeBudget;
    activeBudget = budget;
    try {
      return block();
    } finally {
      activeBudget = previous;
    }
  }
  function withFreshStepBudget(block) {
    return withActiveBudget(new StepBudget(), block);
  }
  function withSharedOrFreshBudget(block) {
    const existing = activeBudget;
    if (existing != null) return block(existing);
    const budget = new StepBudget();
    return withActiveBudget(budget, () => block(budget));
  }

  // ===================== Pure arrow snapshot =====================

  function stableExprKey(expr) {
    if (expr == null) return 'null';
    if (Array.isArray(expr)) return '[' + expr.map(stableExprKey).join(',') + ']';
    if (typeof expr === 'object') {
      const keys = Object.keys(expr).sort();
      return '{' + keys.map((k) => k + ':' + stableExprKey(expr[k])).join(',') + '}';
    }
    if (typeof expr === 'number') {
      if (Number.isNaN(expr)) return 'NaN';
      if (!Number.isFinite(expr)) return expr > 0 ? 'Inf' : '-Inf';
      return String(expr);
    }
    return JSON.stringify(expr);
  }

  class SnapshotContext {
    constructor() {
      this.visitingArrows = new Set();
      this.visitingContainers = new Set();
      this.depth = 0;
    }
    snapshotRoot(arrow) {
      if (this.visitingArrows.has(arrow)) return { node: stableExprKey(arrow.node), deps: [] };
      this.visitingArrows.add(arrow);
      this.depth++;
      try {
        return this.snapshotArrow(arrow);
      } finally {
        this.depth--;
        this.visitingArrows.delete(arrow);
      }
    }
    snapshotArrow(arrow) {
      const deps = [];
      if (arrow.freeNames.size > 0) {
        for (const name of Array.from(arrow.freeNames).sort()) {
          const owner = arrow.captured.owner(name);
          let raw;
          if (owner != null) {
            raw = owner.read(name);
          } else {
            const [found, value] = arrow.host.lookup(name);
            if (found) raw = value;
            else if (arrow.host.functions && mapHas(arrow.host.functions, name)) raw = { __hostFn: name };
            else raw = { __undef: true };
          }
          deps.push([name, this.normalize(raw)]);
        }
      }
      return { node: stableExprKey(arrow.node), deps };
    }
    normalize(value) {
      if (this.depth >= 24) return stableValue(value);
      if (value instanceof PureArrow) {
        if (this.visitingArrows.has(value)) return { __cyclicArrow: stableExprKey(value.node) };
        this.visitingArrows.add(value);
        this.depth++;
        try {
          return this.snapshotArrow(value);
        } finally {
          this.depth--;
          this.visitingArrows.delete(value);
        }
      }
      if (Array.isArray(value)) {
        if (this.visitingContainers.has(value)) return '__cyclic__';
        this.visitingContainers.add(value);
        this.depth++;
        try {
          return value.map((v) => this.normalize(v));
        } finally {
          this.depth--;
          this.visitingContainers.delete(value);
        }
      }
      if (isPlainMap(value)) {
        if (isCallable(value)) return stableExprKey(value);
        if (this.visitingContainers.has(value)) return '__cyclic__';
        this.visitingContainers.add(value);
        this.depth++;
        try {
          const out = {};
          for (const k of Object.keys(value).sort()) out[k] = this.normalize(value[k]);
          return out;
        } finally {
          this.depth--;
          this.visitingContainers.delete(value);
        }
      }
      return stableValue(value);
    }
  }

  function stableValue(v) {
    if (v == null) return null;
    if (typeof v === 'number') {
      if (Number.isNaN(v)) return { __num: 'NaN' };
      if (v === 0) return 0;
      if (!Number.isFinite(v)) return { __num: v > 0 ? 'Inf' : '-Inf' };
      return v;
    }
    if (typeof v === 'string' || typeof v === 'boolean') return v;
    if (isCallable(v)) return { __fn: v.kind || 'safe' };
    if (isPlainMap(v)) {
      const out = {};
      for (const k of Object.keys(v).sort()) out[k] = stableValue(v[k]);
      return out;
    }
    if (Array.isArray(v)) return v.map(stableValue);
    return String(v);
  }

  class PureArrow {
    constructor(node, captured, host, freeNames) {
      this.node = node;
      this.captured = captured;
      this.host = host;
      this.freeNames = freeNames;
      this.ownBudget = new StepBudget();
      this.__rikkaPureArrow = true;
      this._nodeKey = stableExprKey(node);
    }
    call(args) {
      const active = activeBudget;
      if (active != null) {
        const env = new EvalEnv(this.host, false, active);
        return invokeArrow(this.node, this.captured, args || [], env);
      }
      const env = new EvalEnv(this.host, false, this.ownBudget);
      return withActiveBudget(this.ownBudget, () => invokeArrow(this.node, this.captured, args || [], env));
    }
    liveSnapshot() {
      return new SnapshotContext().snapshotRoot(this);
    }
    snapshotKey() {
      return JSON.stringify(this.liveSnapshot());
    }
  }

  function plotKeyValue(value) {
    return new SnapshotContext().normalize(value);
  }

  // ===================== Evaluator =====================

  class EvalEnv {
    constructor(host, actionMode, budget) {
      this.host = host;
      this.actionMode = actionMode;
      this.budget = budget;
      this.actionActive = actionMode;
    }
    tick() {
      this.budget.tick();
    }
    warn(message) {
      if (this.host && typeof this.host.warn === 'function') this.host.warn(message);
    }
  }

  function unwrapReturn(v) {
    return v instanceof ReturnBox ? v.value : v;
  }
  class ReturnBox {
    constructor(value) {
      this.value = value;
    }
  }

  function checkSize(v) {
    if (typeof v === 'string' && v.length > MAX_STRING) throw new ExprRuntimeError('Text is too long');
    if (Array.isArray(v) && v.length > MAX_ARRAY) throw new ExprRuntimeError('List is too long');
    return v;
  }

  function evaluate(expr, scope, host) {
    return withSharedOrFreshBudget((budget) => {
      const env = new EvalEnv(host, false, budget);
      return unwrapReturn(evalNode(expr, scope, env));
    });
  }

  function runAction(expr, scope, host, eventValue = null) {
    return withSharedOrFreshBudget((budget) => {
      const env = new EvalEnv(host, true, budget);
      try {
        const res = expr && expr.t === 'Block'
          ? evalBlock(expr.body, scope, env)
          : evalNode(expr, scope, env);
        if (expr && expr.t === 'Arrow' && isCallable(res)) {
          return res.call([eventValue]);
        }
        return unwrapReturn(res);
      } finally {
        env.actionActive = false;
      }
    });
  }

  function evalBlock(body, scope, env) {
    let last = null;
    for (const stmt of body) {
      last = evalNode(stmt, scope, env);
      if (last instanceof ReturnBox) return last;
    }
    return last;
  }

  function patternNames(pattern) {
    if (pattern.k === 'ident') return [pattern.name];
    return pattern.names || [];
  }

  function bindPattern(pattern, value, scope, alias = null) {
    if (pattern.k === 'ident') {
      scope.declare(pattern.name, value, alias);
    } else if (pattern.k === 'object') {
      for (const key of pattern.names) {
        const propAlias = alias ? {
          scope: alias.scope,
          expr: E.member(alias.expr, key, null, false, false),
        } : null;
        scope.declare(key, getMember(value, key), propAlias);
      }
    } else if (pattern.k === 'array') {
      pattern.names.forEach((name, idx) => {
        const elemAlias = alias ? {
          scope: alias.scope,
          expr: E.member(alias.expr, null, E.literal(idx), true, false),
        } : null;
        scope.declare(name, getMember(value, idx), elemAlias);
      });
    }
  }

  function declarePattern(scope, pattern, value, alias = null) {
    bindPattern(pattern, value, scope, alias);
  }

  function getMember(target, key) {
    if (target == null || key == null) return null;
    const name = jsToString(key);
    if (FORBIDDEN_KEYS.has(name)) return null;
    if (Array.isArray(target)) {
      if (name === 'length') return target.length;
      const idx = toDouble(key);
      if (Number.isFinite(idx) && idx === Math.floor(idx)) {
        const i = kotlinToInt(idx);
        return i >= 0 && i < target.length ? (target[i] === undefined ? null : target[i]) : null;
      }
      return null;
    }
    if (typeof target === 'string') {
      if (name === 'length') return target.length;
      const idx = toDouble(key);
      if (Number.isFinite(idx) && idx === Math.floor(idx)) {
        const i = kotlinToInt(idx);
        return i >= 0 && i < target.length ? target[i] : null;
      }
      return null;
    }
    if (isPlainMap(target)) {
      return mapGet(target, name);
    }
    return null;
  }

  function assignTo(target, value, scope, env) {
    if (!env.actionMode) throw new ExprRuntimeError('State can only change from an event handler');
    if (target.t === 'Ident') {
      const local = scope.owner(target.name);
      if (local != null) {
        const alias = local.aliasOf(target.name);
        local.write(target.name, value);
        if (alias != null) assignTo(alias.expr, value, alias.scope, env);
        return;
      }
      if (env.host.isComputed(target.name)) {
        env.warn('"' + target.name + '" is computed and can\'t be assigned');
        return;
      }
      env.host.assign(target.name, value);
      return;
    }
    if (target.t === 'Member') {
      const container = evalNode(target.obj, scope, env);
      const key = (target.computed && target.propExpr != null)
        ? evalNode(target.propExpr, scope, env)
        : target.propName;
      const keyStr = jsToString(key);
      if (FORBIDDEN_KEYS.has(keyStr)) return;
      if (Array.isArray(container)) {
        const idx = kotlinToInt(toDouble(key));
        if (idx >= 0 && idx < container.length) {
          const copy = container.slice();
          copy[idx] = value;
          assignTo(target.obj, copy, scope, env);
        }
      } else if (isPlainMap(container)) {
        const copy = {};
        for (const k of Object.keys(container)) copy[k] = container[k];
        copy[keyStr] = value;
        assignTo(target.obj, copy, scope, env);
      }
      return;
    }
    throw new ExprRuntimeError('Invalid assignment target');
  }

  function evalArgs(args, scope, env) {
    const out = [];
    for (const a of args) {
      if (a.k === 'value') out.push(evalNode(a.expr, scope, env));
      else {
        const v = evalNode(a.arg, scope, env);
        if (Array.isArray(v)) out.push(...v);
      }
    }
    return out;
  }

  function evalNode(node, scope, env) {
    env.tick();
    switch (node.t) {
      case 'Literal':
        return node.value;
      case 'Ident': {
        const owner = scope.owner(node.name);
        if (owner != null) return owner.read(node.name);
        const [found, value] = env.host.lookup(node.name);
        if (found) return value;
        if (env.host.functions && mapHas(env.host.functions, node.name)) return env.host.functions[node.name];
        if (env.actionMode && env.host.actions && mapHas(env.host.actions, node.name)) {
          const action = env.host.actions[node.name];
          return makeCallable((args) => (env.actionActive ? action.call(args) : null), 'action');
        }
        env.warn('"' + node.name + '" is not defined');
        return null;
      }
      case 'Member': {
        const obj = evalNode(node.obj, scope, env);
        if (obj == null) return null;
        const key = (node.computed && node.propExpr != null)
          ? evalNode(node.propExpr, scope, env)
          : node.propName;
        return getMember(obj, key);
      }
      case 'ArrayLit': {
        const out = [];
        for (const item of node.items) {
          if (item.k === 'value') out.push(evalNode(item.expr, scope, env));
          else {
            const v = evalNode(item.arg, scope, env);
            if (Array.isArray(v)) out.push(...v);
          }
        }
        return checkSize(out);
      }
      case 'ObjectLit': {
        const map = {};
        for (const prop of node.props) {
          if (prop.k === 'spread') {
            const v = evalNode(prop.arg, scope, env);
            if (isPlainMap(v)) {
              for (const k of Object.keys(v)) {
                if (!FORBIDDEN_KEYS.has(k)) map[k] = v[k];
              }
            }
          } else {
            const key = prop.computed && prop.keyExpr != null
              ? jsToString(evalNode(prop.keyExpr, scope, env))
              : (prop.key || '');
            if (!FORBIDDEN_KEYS.has(key)) map[key] = evalNode(prop.value, scope, env);
          }
        }
        return map;
      }
      case 'TemplateStr': {
        let sb = '';
        for (let i = 0; i < node.quasis.length; i++) {
          sb += node.quasis[i];
          if (i < node.exprs.length) {
            const v = evalNode(node.exprs[i], scope, env);
            const d = displayValue(v);
            if (d != null) sb += d;
            else if (typeof v === 'boolean') sb += v ? 'true' : 'false';
          }
        }
        return checkSize(sb);
      }
      case 'Call':
        return evalCall(node, scope, env);
      case 'Unary': {
        const v = evalNode(node.arg, scope, env);
        switch (node.op) {
          case '!': return !isTruthy(v);
          case '-': return -toDouble(v);
          case '+': return toDouble(v);
          case 'typeof':
            if (v == null) return 'undefined';
            if (typeof v === 'boolean') return 'boolean';
            if (typeof v === 'number') return 'number';
            if (typeof v === 'string') return 'string';
            if (isCallable(v) || isPureArrow(v)) return 'function';
            return 'object';
          case 'await': return v;
          default: return null;
        }
      }
      case 'Binary':
        return evalBinary(node.op, evalNode(node.left, scope, env), evalNode(node.right, scope, env));
      case 'Logical': {
        const left = evalNode(node.left, scope, env);
        if (node.op === '&&') return isTruthy(left) ? evalNode(node.right, scope, env) : left;
        if (node.op === '||') return isTruthy(left) ? left : evalNode(node.right, scope, env);
        if (node.op === '??') return left != null ? left : evalNode(node.right, scope, env);
        return null;
      }
      case 'Cond':
        return isTruthy(evalNode(node.test, scope, env))
          ? evalNode(node.thenBranch, scope, env)
          : evalNode(node.elseBranch, scope, env);
      case 'Arrow': {
        const captured = scope;
        if (env.actionMode) {
          return makeCallable((args) => (env.actionActive ? invokeArrow(node, captured, args, env) : null), 'actionClosure');
        }
        return new PureArrow(node, captured, env.host, freeIdentifiers(node));
      }
      case 'Assign': {
        if (node.op === '&&=') {
          const current = evalNode(node.target, scope, env);
          if (!isTruthy(current)) return current;
          const nextVal = evalNode(node.value, scope, env);
          assignTo(node.target, nextVal, scope, env);
          return nextVal;
        }
        if (node.op === '||=') {
          const current = evalNode(node.target, scope, env);
          if (isTruthy(current)) return current;
          const nextVal = evalNode(node.value, scope, env);
          assignTo(node.target, nextVal, scope, env);
          return nextVal;
        }
        if (node.op === '??=') {
          const current = evalNode(node.target, scope, env);
          if (current != null) return current;
          const nextVal = evalNode(node.value, scope, env);
          assignTo(node.target, nextVal, scope, env);
          return nextVal;
        }
        if (node.op === '=') {
          const nextVal = evalNode(node.value, scope, env);
          assignTo(node.target, nextVal, scope, env);
          return nextVal;
        }
        const current = evalNode(node.target, scope, env);
        const rhs = evalNode(node.value, scope, env);
        const nextVal = evalBinary(node.op.slice(0, -1), current, rhs);
        assignTo(node.target, nextVal, scope, env);
        return nextVal;
      }
      case 'Update': {
        const cur = toDouble(evalNode(node.target, scope, env));
        const next = node.op === '++' ? cur + 1 : cur - 1;
        assignTo(node.target, next, scope, env);
        return node.prefix ? next : cur;
      }
      case 'Block':
        return evalBlock(node.body, scope.child(), env);
      case 'IfStmt':
        if (isTruthy(evalNode(node.test, scope, env))) return evalNode(node.thenBranch, scope, env);
        return node.elseBranch != null ? evalNode(node.elseBranch, scope, env) : null;
      case 'ReturnStmt':
        return new ReturnBox(node.arg != null ? evalNode(node.arg, scope, env) : null);
      case 'LetStmt':
        bindPattern(node.pattern, node.init != null ? evalNode(node.init, scope, env) : null, scope);
        return null;
      default:
        return null;
    }
  }

  function invokeArrow(node, captured, args, env) {
    if (env.actionMode && !env.actionActive) return null;
    if (arrowDepth >= MAX_DEPTH) throw new ExprRuntimeError('Too much recursion');
    arrowDepth++;
    try {
      const inner = captured.child();
      node.params.forEach((pat, idx) => bindPattern(pat, args[idx] != null ? args[idx] : null, inner));
      const res = node.body.t === 'Block'
        ? evalBlock(node.body.body, inner, env)
        : evalNode(node.body, inner, env);
      return unwrapReturn(res);
    } finally {
      arrowDepth--;
    }
  }

  function freeIdentifiers(expr) {
    const out = new Set();
    function walk(e, shadowed) {
      if (e == null) return;
      switch (e.t) {
        case 'Literal': break;
        case 'Ident':
          if (!shadowed.has(e.name)) out.add(e.name);
          break;
        case 'Member':
          walk(e.obj, shadowed);
          if (e.computed && e.propExpr != null) walk(e.propExpr, shadowed);
          break;
        case 'Call':
          walk(e.callee, shadowed);
          e.args.forEach((arg) => walk(arg.k === 'spread' ? arg.arg : arg.expr, shadowed));
          break;
        case 'Unary': walk(e.arg, shadowed); break;
        case 'Binary': walk(e.left, shadowed); walk(e.right, shadowed); break;
        case 'Logical': walk(e.left, shadowed); walk(e.right, shadowed); break;
        case 'Cond':
          walk(e.test, shadowed); walk(e.thenBranch, shadowed); walk(e.elseBranch, shadowed);
          break;
        case 'ArrayLit':
          e.items.forEach((arg) => walk(arg.k === 'spread' ? arg.arg : arg.expr, shadowed));
          break;
        case 'ObjectLit':
          e.props.forEach((prop) => {
            if (prop.k === 'spread') walk(prop.arg, shadowed);
            else {
              if (prop.computed && prop.keyExpr != null) walk(prop.keyExpr, shadowed);
              walk(prop.value, shadowed);
            }
          });
          break;
        case 'TemplateStr':
          e.exprs.forEach((x) => walk(x, shadowed));
          break;
        case 'Arrow': {
          const next = new Set(shadowed);
          e.params.forEach((p) => patternNames(p).forEach((n) => next.add(n)));
          walk(e.body, next);
          break;
        }
        case 'Block': {
          const next = new Set(shadowed);
          e.body.forEach((stmt) => {
            if (stmt.t === 'LetStmt') {
              if (stmt.init != null) walk(stmt.init, next);
              patternNames(stmt.pattern).forEach((n) => next.add(n));
            } else {
              walk(stmt, next);
            }
          });
          break;
        }
        case 'IfStmt':
          walk(e.test, shadowed); walk(e.thenBranch, shadowed);
          if (e.elseBranch != null) walk(e.elseBranch, shadowed);
          break;
        case 'ReturnStmt':
          if (e.arg != null) walk(e.arg, shadowed);
          break;
        case 'Assign':
          walk(e.target, shadowed); walk(e.value, shadowed);
          break;
        case 'Update':
          walk(e.target, shadowed);
          break;
        case 'LetStmt':
          if (e.init != null) walk(e.init, shadowed);
          break;
        default: break;
      }
    }
    walk(expr, new Set());
    return out;
  }

  function evalCall(node, scope, env) {
    const callee = node.callee;
    if (callee.t === 'Member') {
      const target = evalNode(callee.obj, scope, env);
      if (target == null) return null;
      const key = (callee.computed && callee.propExpr != null)
        ? jsToString(evalNode(callee.propExpr, scope, env))
        : (callee.propName || '');
      if (FORBIDDEN_KEYS.has(key)) throw new ExprRuntimeError('"' + key + '" is not allowed');
      const args = evalArgs(node.args, scope, env);
      if (Array.isArray(target) && MUTATORS.has(key)) {
        if (!env.actionMode) throw new ExprRuntimeError(key + '() can only run from an event handler');
        const copy = target.slice();
        let result = null;
        if (key === 'push') {
          copy.push(...args);
          result = copy.length;
        } else if (key === 'pop') {
          result = copy.length > 0 ? copy.pop() : null;
        } else if (key === 'shift') {
          result = copy.length > 0 ? copy.shift() : null;
        } else if (key === 'unshift') {
          copy.unshift(...args);
          result = copy.length;
        } else if (key === 'splice') {
          const startRaw = kotlinToInt(toDouble(args[0]));
          const start = startRaw < 0 ? Math.max(0, copy.length + startRaw) : Math.min(copy.length, startRaw);
          let deleteCount;
          if (args.length >= 2) {
            deleteCount = Math.max(0, Math.min(copy.length - start, kotlinToInt(toDouble(args[1]))));
          } else {
            deleteCount = copy.length - start;
          }
          const removed = copy.splice(start, deleteCount, ...args.slice(2));
          result = removed;
        }
        checkSize(copy);
        assignTo(callee.obj, copy, scope, env);
        return result;
      }
      const method = invokeMethod(target, key, args);
      if (method !== undefined) return checkSize(method.value);
      const member = getMember(target, key);
      if (member == null && (node.optional || callee.optional)) return null;
      if (isCallable(member) || isPureArrow(member)) return member.call(args);
      throw new ExprRuntimeError(key + ' is not a function');
    }
    const fn = evalNode(callee, scope, env);
    if (fn == null && node.optional) return null;
    const args = evalArgs(node.args, scope, env);
    if (isCallable(fn) || isPureArrow(fn)) return fn.call(args);
    const label = callee.t === 'Ident' ? callee.name : 'value';
    throw new ExprRuntimeError(label + ' is not a function');
  }

  function requireFn(v, method) {
    if (isCallable(v) || isPureArrow(v)) return v;
    throw new ExprRuntimeError(method + ' needs a function');
  }

  function strictEqual(a, b) {
    if (a === b) return true;
    if (a == null || b == null) return false;
    if (typeof a === 'number' && typeof b === 'number') return a === b;
    if (typeof a !== 'object' && typeof b !== 'object') return a === b;
    return deepEqual(a, b);
  }

  function looseEqual(a, b) {
    if (strictEqual(a, b)) return true;
    if (a == null && b == null) return true;
    if (a == null || b == null) return false;
    if ((typeof a === 'number' && typeof b === 'string') || (typeof a === 'string' && typeof b === 'number')) {
      const da = toDouble(a);
      const db = toDouble(b);
      return !Number.isNaN(da) && !Number.isNaN(db) && da === db;
    }
    return false;
  }

  function deepEqual(a, b) {
    if (a === b) return true;
    if (a == null || b == null) return false;
    if (Array.isArray(a) || Array.isArray(b)) {
      if (!Array.isArray(a) || !Array.isArray(b) || a.length !== b.length) return false;
      for (let i = 0; i < a.length; i++) if (!deepEqual(a[i], b[i])) return false;
      return true;
    }
    if (isPlainMap(a) && isPlainMap(b)) {
      const ka = Object.keys(a);
      const kb = Object.keys(b);
      if (ka.length !== kb.length) return false;
      for (const k of ka) {
        if (!Object.prototype.hasOwnProperty.call(b, k)) return false;
        if (!deepEqual(a[k], b[k])) return false;
      }
      return true;
    }
    return false;
  }

  function evalBinary(op, left, right) {
    switch (op) {
      case '+':
        if (typeof left === 'string' || typeof right === 'string') {
          return checkSize(jsToString(left) + jsToString(right));
        }
        return toDouble(left) + toDouble(right);
      case '-': return toDouble(left) - toDouble(right);
      case '*': return toDouble(left) * toDouble(right);
      case '/': return toDouble(left) / toDouble(right);
      case '%': return toDouble(left) % toDouble(right);
      case '**': return Math.pow(toDouble(left), toDouble(right));
      case '===': return strictEqual(left, right);
      case '!==': return !strictEqual(left, right);
      case '==': return looseEqual(left, right);
      case '!=': return !looseEqual(left, right);
      case '<':
        if (typeof left === 'string' && typeof right === 'string') return left < right;
        return toDouble(left) < toDouble(right);
      case '<=':
        if (typeof left === 'string' && typeof right === 'string') return left <= right;
        return toDouble(left) <= toDouble(right);
      case '>':
        if (typeof left === 'string' && typeof right === 'string') return left > right;
        return toDouble(left) > toDouble(right);
      case '>=':
        if (typeof left === 'string' && typeof right === 'string') return left >= right;
        return toDouble(left) >= toDouble(right);
      case 'in':
        if (isPlainMap(right)) return mapHas(right, jsToString(left));
        if (Array.isArray(right)) {
          const idx = kotlinToInt(toDouble(left));
          return idx >= 0 && idx < right.length;
        }
        return false;
      default:
        return null;
    }
  }

  function flattenList(list, depth) {
    if (depth <= 0) return list.slice();
    const out = [];
    for (const item of list) {
      if (Array.isArray(item)) out.push(...flattenList(item, depth - 1));
      else out.push(item);
    }
    return out;
  }

  function invokeMethod(target, key, args) {
    if (Array.isArray(target)) {
      let res;
      switch (key) {
        case 'map': {
          const fn = requireFn(args[0], 'map');
          res = target.map((it, i) => fn.call([it, i, target]));
          break;
        }
        case 'filter': {
          const fn = requireFn(args[0], 'filter');
          res = target.filter((it, i) => isTruthy(fn.call([it, i, target])));
          break;
        }
        case 'find': {
          const fn = requireFn(args[0], 'find');
          res = null;
          for (let i = 0; i < target.length; i++) {
            if (isTruthy(fn.call([target[i], i, target]))) {
              res = target[i];
              break;
            }
          }
          break;
        }
        case 'findIndex': {
          const fn = requireFn(args[0], 'findIndex');
          let idx = -1;
          for (let i = 0; i < target.length; i++) {
            if (isTruthy(fn.call([target[i], i, target]))) {
              idx = i;
              break;
            }
          }
          res = idx;
          break;
        }
        case 'some': {
          const fn = requireFn(args[0], 'some');
          res = false;
          for (let i = 0; i < target.length; i++) {
            if (isTruthy(fn.call([target[i], i, target]))) {
              res = true;
              break;
            }
          }
          break;
        }
        case 'every': {
          const fn = requireFn(args[0], 'every');
          res = true;
          for (let i = 0; i < target.length; i++) {
            if (!isTruthy(fn.call([target[i], i, target]))) {
              res = false;
              break;
            }
          }
          break;
        }
        case 'forEach': {
          const fn = requireFn(args[0], 'forEach');
          target.forEach((it, i) => fn.call([it, i, target]));
          res = null;
          break;
        }
        case 'flatMap': {
          const fn = requireFn(args[0], 'flatMap');
          res = [];
          target.forEach((it, i) => {
            const r = fn.call([it, i, target]);
            if (Array.isArray(r)) res.push(...r);
            else res.push(r);
          });
          break;
        }
        case 'reduce': {
          const fn = requireFn(args[0], 'reduce');
          if (args.length >= 2) {
            let acc = args[1];
            target.forEach((it, i) => {
              acc = fn.call([acc, it, i]);
            });
            res = acc;
          } else if (target.length === 0) {
            res = null;
          } else {
            let acc = target[0];
            for (let i = 1; i < target.length; i++) acc = fn.call([acc, target[i], i]);
            res = acc;
          }
          break;
        }
        case 'includes':
          res = target.some((it) => looseEqual(it, args[0]) || strictEqual(it, args[0]));
          break;
        case 'indexOf': {
          let idx = -1;
          for (let i = 0; i < target.length; i++) {
            if (strictEqual(target[i], args[0])) {
              idx = i;
              break;
            }
          }
          res = idx;
          break;
        }
        case 'slice': {
          const len = target.length;
          const sRaw = (args.length > 0 && args[0] != null) ? kotlinToInt(toDouble(args[0])) : 0;
          const eRaw = (args.length >= 2 && args[1] != null) ? kotlinToInt(toDouble(args[1])) : len;
          const s = Math.max(0, Math.min(len, sRaw < 0 ? len + sRaw : sRaw));
          const e = Math.max(s, Math.min(len, eRaw < 0 ? len + eRaw : eRaw));
          res = target.slice(s, e);
          break;
        }
        case 'concat': {
          res = target.slice();
          for (const a of args) {
            if (Array.isArray(a)) res.push(...a);
            else res.push(a);
          }
          break;
        }
        case 'join': {
          const sep = (args.length === 0 || args[0] == null) ? ',' : jsToString(args[0]);
          res = target.map((it) => (it == null ? '' : jsToString(it))).join(sep);
          break;
        }
        case 'flat': {
          const depth = args.length === 0 ? 1 : Math.max(0, Math.min(8, kotlinToInt(toDouble(args[0]))));
          res = flattenList(target, depth);
          break;
        }
        case 'at': {
          const i = kotlinToInt(toDouble(args[0]));
          const idx = i < 0 ? target.length + i : i;
          res = idx >= 0 && idx < target.length ? target[idx] : null;
          break;
        }
        case 'with': {
          const i = kotlinToInt(toDouble(args[0]));
          const idx = i < 0 ? target.length + i : i;
          const copy = target.slice();
          if (idx >= 0 && idx < copy.length) copy[idx] = args[1] != null ? args[1] : null;
          res = copy;
          break;
        }
        case 'sort':
        case 'toSorted': {
          const cmp = isCallable(args[0]) || isPureArrow(args[0]) ? args[0] : null;
          if (cmp != null) {
            res = NS.Ordering.sortedWithSafely(target, (a, b) => {
              const result = toDouble(cmp.call([a, b]));
              if (Number.isNaN(result) || result === 0) return 0;
              return result > 0 ? 1 : -1;
            });
          } else {
            res = NS.Ordering.sortedByKey(target, false, (it) => it);
          }
          break;
        }
        case 'reverse':
        case 'toReversed':
          res = target.slice().reverse();
          break;
        default:
          return undefined;
      }
      return { value: res };
    }
    if (typeof target === 'string') {
      let res;
      switch (key) {
        case 'toUpperCase': res = target.toUpperCase(); break;
        case 'toLowerCase': res = target.toLowerCase(); break;
        case 'trim': res = target.trim(); break;
        case 'trimStart': res = target.trimStart(); break;
        case 'trimEnd': res = target.trimEnd(); break;
        case 'split': {
          const sep = args[0] != null ? jsToString(args[0]) : null;
          let parts;
          if (sep === null) parts = [target];
          else if (sep === '') parts = Array.from(target);
          else parts = target.split(sep);
          if (args[1] != null) {
            const lim = Math.max(0, kotlinToInt(toDouble(args[1])));
            parts = parts.slice(0, lim);
          }
          res = parts;
          break;
        }
        case 'includes': res = target.includes(jsToString(args[0])); break;
        case 'startsWith': res = target.startsWith(jsToString(args[0])); break;
        case 'endsWith': res = target.endsWith(jsToString(args[0])); break;
        case 'indexOf': res = target.indexOf(jsToString(args[0])); break;
        case 'lastIndexOf': res = target.lastIndexOf(jsToString(args[0])); break;
        case 'slice': {
          const len = target.length;
          const sRaw = (args.length > 0 && args[0] != null) ? kotlinToInt(toDouble(args[0])) : 0;
          const eRaw = (args.length >= 2 && args[1] != null) ? kotlinToInt(toDouble(args[1])) : len;
          const s = Math.max(0, Math.min(len, sRaw < 0 ? len + sRaw : sRaw));
          const e = Math.max(s, Math.min(len, eRaw < 0 ? len + eRaw : eRaw));
          res = target.substring(s, e);
          break;
        }
        case 'substring': {
          const len = target.length;
          const a = Math.max(0, Math.min(len, kotlinToInt(toDouble(args[0]))));
          const b = (args.length >= 2 && args[1] != null)
            ? Math.max(0, Math.min(len, kotlinToInt(toDouble(args[1]))))
            : len;
          res = target.substring(Math.min(a, b), Math.max(a, b));
          break;
        }
        case 'replace': {
          const search = jsToString(args[0]);
          const rep = jsToString(args[1]);
          const idx = target.indexOf(search);
          res = idx < 0 ? target : target.slice(0, idx) + rep + target.slice(idx + search.length);
          break;
        }
        case 'replaceAll': {
          const search = jsToString(args[0]);
          const rep = jsToString(args[1]);
          res = search === '' ? target.split('').join(rep) : target.split(search).join(rep);
          break;
        }
        case 'padStart': {
          const len = Math.max(0, Math.min(1000, kotlinToInt(toDouble(args[0]))));
          const fill = args[1] != null ? (jsToString(args[1])[0] || ' ') : ' ';
          res = target.padStart(len, fill);
          break;
        }
        case 'padEnd': {
          const len = Math.max(0, Math.min(1000, kotlinToInt(toDouble(args[0]))));
          const fill = args[1] != null ? (jsToString(args[1])[0] || ' ') : ' ';
          res = target.padEnd(len, fill);
          break;
        }
        case 'repeat': {
          const times = Math.max(0, Math.trunc(toDouble(args[0])));
          if (!Number.isFinite(times)) throw new ExprRuntimeError('Text is too long');
          if (times * target.length > MAX_STRING) throw new ExprRuntimeError('Text is too long');
          res = target.repeat(times);
          break;
        }
        case 'charAt': {
          const idx = kotlinToInt(toDouble(args[0]));
          res = idx >= 0 && idx < target.length ? target[idx] : '';
          break;
        }
        case 'at': {
          const i = kotlinToInt(toDouble(args[0]));
          const idx = i < 0 ? target.length + i : i;
          res = idx >= 0 && idx < target.length ? target[idx] : null;
          break;
        }
        case 'concat':
          res = target + args.map((a) => jsToString(a)).join('');
          break;
        default:
          return undefined;
      }
      return { value: res };
    }
    if (typeof target === 'number') {
      let res;
      switch (key) {
        case 'toFixed': {
          const digits = Math.max(0, Math.min(20, kotlinToInt(toDouble(args.length ? args[0] : 0))));
          res = !Number.isFinite(target) ? jsToString(target) : target.toFixed(digits);
          break;
        }
        case 'toPrecision': {
          if (args.length === 0) res = formatNum(target);
          else {
            const sig = Math.max(1, Math.min(21, kotlinToInt(toDouble(args[0]))));
            res = !Number.isFinite(target) ? jsToString(target) : target.toPrecision(sig);
          }
          break;
        }
        case 'toString':
          res = formatNum(target);
          break;
        case 'toLocaleString':
          res = !Number.isFinite(target) ? '' : decimalFormat(target, '#,##0.##');
          break;
        default:
          return undefined;
      }
      return { value: res };
    }
    return undefined;
  }

  // ===================== Formatting helpers =====================

  function decimalFormat(v, pattern) {
    if (!Number.isFinite(v)) return '';
    if (pattern === '#,##0.##') {
      const rounded = Math.round((v + Number.EPSILON) * 100) / 100;
      const neg = rounded < 0;
      const abs = Math.abs(rounded);
      let s = abs.toFixed(2);
      s = s.replace(/\.?0+$/, '');
      const parts = s.split('.');
      parts[0] = parts[0].replace(/\B(?=(\d{3})+(?!\d))/g, ',');
      return (neg ? '-' : '') + parts.join('.');
    }
    return formatNum(v);
  }

  function formatFixedGrouped(v, digits) {
    if (!Number.isFinite(v)) return '';
    const neg = v < 0;
    let s = Math.abs(v).toFixed(digits);
    const parts = s.split('.');
    parts[0] = parts[0].replace(/\B(?=(\d{3})+(?!\d))/g, ',');
    return (neg ? '-' : '') + parts.join('.');
  }

  // ===================== Builtins =====================

  function createBuiltins() {
    const mathNs = {
      PI: Math.PI,
      E: Math.E,
      abs: makeCallable((a) => Math.abs(toDouble(a[0]))),
      round: makeCallable((a) => kotlinRound(toDouble(a[0]))),
      floor: makeCallable((a) => Math.floor(toDouble(a[0]))),
      ceil: makeCallable((a) => Math.ceil(toDouble(a[0]))),
      trunc: makeCallable((a) => Math.trunc(toDouble(a[0]))),
      sign: makeCallable((a) => {
        const d = toDouble(a[0]);
        return Number.isNaN(d) ? NaN : Math.sign(d);
      }),
      sqrt: makeCallable((a) => Math.sqrt(toDouble(a[0]))),
      pow: makeCallable((a) => Math.pow(toDouble(a[0]), toDouble(a[1]))),
      sin: makeCallable((a) => Math.sin(toDouble(a[0]))),
      cos: makeCallable((a) => Math.cos(toDouble(a[0]))),
      tan: makeCallable((a) => Math.tan(toDouble(a[0]))),
      asin: makeCallable((a) => Math.asin(toDouble(a[0]))),
      acos: makeCallable((a) => Math.acos(toDouble(a[0]))),
      atan: makeCallable((a) => Math.atan(toDouble(a[0]))),
      atan2: makeCallable((a) => Math.atan2(toDouble(a[0]), toDouble(a[1]))),
      log: makeCallable((a) => Math.log(toDouble(a[0]))),
      log10: makeCallable((a) => Math.log10(toDouble(a[0]))),
      exp: makeCallable((a) => Math.exp(toDouble(a[0]))),
      min: makeCallable((a) => {
        if (a.length === 0) return Infinity;
        let m = toDouble(a[0]);
        for (let i = 1; i < a.length; i++) {
          const v = toDouble(a[i]);
          if (Number.isNaN(v) || Number.isNaN(m)) m = NaN;
          else if (v < m) m = v;
        }
        return m;
      }),
      max: makeCallable((a) => {
        if (a.length === 0) return -Infinity;
        let m = toDouble(a[0]);
        for (let i = 1; i < a.length; i++) {
          const v = toDouble(a[i]);
          if (Number.isNaN(v) || Number.isNaN(m)) m = NaN;
          else if (v > m) m = v;
        }
        return m;
      }),
    };

    const objectNs = {
      keys: makeCallable((a) => (isPlainMap(a[0]) ? Object.keys(a[0]) : [])),
      values: makeCallable((a) => (isPlainMap(a[0]) ? Object.keys(a[0]).map((k) => a[0][k]) : [])),
      entries: makeCallable((a) => (isPlainMap(a[0]) ? Object.keys(a[0]).map((k) => [k, a[0][k]]) : [])),
    };
    const arrayNs = {
      isArray: makeCallable((a) => Array.isArray(a[0])),
    };

    function numbersFrom(args) {
      const flat = (args.length === 1 && Array.isArray(args[0])) ? args[0] : args;
      return flat.map(toDouble).filter((x) => Number.isFinite(x));
    }
    function pickBy(item, selector) {
      if (isCallable(selector) || isPureArrow(selector)) return selector.call([item]);
      if (typeof selector === 'string') return getMember(item, selector);
      return item;
    }

    return {
      Math: mathNs,
      Object: objectNs,
      Array: arrayNs,
      Number: makeCallable((a) => toDouble(a[0])),
      String: makeCallable((a) => jsToString(a[0])),
      Boolean: makeCallable((a) => isTruthy(a[0])),
      parseInt: makeCallable((args) => {
        const raw = jsToString(args[0]).trimStart();
        if (raw === '') return NaN;
        let idx = 0;
        let sign = 1;
        if (raw[0] === '-') { idx++; sign = -1; }
        else if (raw[0] === '+') { idx++; sign = 1; }
        const rawRadix = args[1] != null ? kotlinToInt(toDouble(args[1])) : 0;
        let radix = rawRadix;
        if (radix === 0) {
          if (idx + 1 < raw.length && raw[idx] === '0' && (raw[idx + 1] === 'x' || raw[idx + 1] === 'X')) {
            radix = 16;
            idx += 2;
          } else {
            radix = 10;
          }
        } else {
          if (radix < 2 || radix > 36) return NaN;
          if (radix === 16 && idx + 1 < raw.length && raw[idx] === '0' && (raw[idx + 1] === 'x' || raw[idx + 1] === 'X')) {
            idx += 2;
          }
        }
        let acc = 0;
        let digits = 0;
        while (idx < raw.length) {
          const c = raw[idx];
          let d;
          if (c >= '0' && c <= '9') d = c.charCodeAt(0) - 48;
          else if (c >= 'a' && c <= 'z') d = 10 + c.charCodeAt(0) - 97;
          else if (c >= 'A' && c <= 'Z') d = 10 + c.charCodeAt(0) - 65;
          else d = -1;
          if (d < 0 || d >= radix) break;
          acc = acc * radix + d;
          digits++;
          idx++;
        }
        return digits === 0 ? NaN : sign * acc;
      }),
      parseFloat: makeCallable((args) => {
        const parsed = parseKotlinDouble(jsToString(args[0]));
        return parsed === null ? NaN : parsed;
      }),
      isNaN: makeCallable((args) => Number.isNaN(toDouble(args[0]))),
      isFinite: makeCallable((args) => Number.isFinite(toDouble(args[0]))),
      min: makeCallable((args) => {
        const nums = numbersFrom(args);
        return nums.length === 0 ? 0 : Math.min(...nums);
      }),
      max: makeCallable((args) => {
        const nums = numbersFrom(args);
        return nums.length === 0 ? 0 : Math.max(...nums);
      }),
      sum: makeCallable((args) => numbersFrom(args).reduce((a, b) => a + b, 0)),
      avg: makeCallable((args) => {
        const nums = numbersFrom(args);
        return nums.length === 0 ? 0 : nums.reduce((a, b) => a + b, 0) / nums.length;
      }),
      round: makeCallable((args) => {
        const v = toDouble(args[0]);
        const d = args[1] != null ? Math.max(0, Math.min(10, kotlinToInt(toDouble(args[1])))) : 0;
        if (!Number.isFinite(v)) return NaN;
        if (d === 0) return kotlinRound(v);
        const f = Math.pow(10, d);
        return kotlinRound(v * f) / f;
      }),
      floor: makeCallable((a) => Math.floor(toDouble(a[0]))),
      ceil: makeCallable((a) => Math.ceil(toDouble(a[0]))),
      abs: makeCallable((a) => Math.abs(toDouble(a[0]))),
      clamp: makeCallable((args) => {
        const v = toDouble(args[0]);
        const lo = toDouble(args[1]);
        const hi = toDouble(args[2]);
        const min = lo <= hi ? lo : hi;
        const max = lo <= hi ? hi : lo;
        if (v < min) return min;
        if (v > max) return max;
        return v;
      }),
      lerp: makeCallable((args) => {
        const a = toDouble(args[0]);
        const b = toDouble(args[1]);
        const t = toDouble(args[2]);
        return a + (b - a) * t;
      }),
      range: makeCallable((args) => {
        let start, end, step;
        if (args.length === 1) {
          start = 0;
          end = kotlinToInt(toDouble(args[0]));
          step = 1;
        } else {
          start = kotlinToInt(toDouble(args[0]));
          end = kotlinToInt(toDouble(args[1]));
          let rawStep;
          if (args.length >= 3) rawStep = kotlinToInt(toDouble(args[2]));
          else rawStep = start <= end ? 1 : -1;
          step = rawStep === 0 ? 1 : rawStep;
        }
        const out = [];
        let cur = start;
        while ((step > 0 && cur < end) || (step < 0 && cur > end)) {
          out.push(cur);
          if (out.length >= MAX_ARRAY) break;
          cur += step;
        }
        return out;
      }),
      num: makeCallable((args) => {
        const v = toDouble(args[0]);
        if (!Number.isFinite(v)) return '';
        if (args[1] != null) {
          const d = Math.max(0, Math.min(6, kotlinToInt(toDouble(args[1]))));
          return formatFixedGrouped(v, d);
        }
        return decimalFormat(v, '#,##0.##');
      }),
      currency: makeCallable((args) => {
        const v = toDouble(args[0]);
        const sym = args[1] != null ? jsToString(args[1]) : '$';
        if (!Number.isFinite(v)) return '';
        return sym + decimalFormat(v, '#,##0.##');
      }),
      percent: makeCallable((args) => {
        const ratio = toDouble(args[0]);
        const d = args[1] != null ? Math.max(0, Math.min(4, kotlinToInt(toDouble(args[1])))) : 0;
        if (!Number.isFinite(ratio)) return '';
        return (ratio * 100).toFixed(d) + '%';
      }),
      compact: makeCallable((args) => {
        const v = toDouble(args[0]);
        if (!Number.isFinite(v)) return '';
        const a = Math.abs(v);
        if (a >= 1e9) return (v / 1e9).toFixed(1) + 'B';
        if (a >= 1e6) return (v / 1e6).toFixed(1) + 'M';
        if (a >= 1e3) return (v / 1e3).toFixed(1) + 'K';
        return formatNum(v);
      }),
      signed: makeCallable((args) => {
        const v = toDouble(args[0]);
        if (!Number.isFinite(v)) return '';
        return v > 0 ? '+' + formatNum(v) : formatNum(v);
      }),
      plural: makeCallable((args) => {
        const n = toDouble(args[0]);
        const one = jsToString(args[1]);
        const many = jsToString(args[2]);
        return n === 1 ? one : many;
      }),
      sortBy: makeCallable((args) => {
        const list = Array.isArray(args[0]) ? args[0] : [];
        const sel = args[1];
        const desc = args[2] != null && jsToString(args[2]).toLowerCase() === 'desc';
        return NS.Ordering.sortedByKey(list, desc, (it) => pickBy(it, sel));
      }),
      sumBy: makeCallable((args) => {
        const list = Array.isArray(args[0]) ? args[0] : [];
        const sel = args[1];
        return list.reduce((acc, it) => {
          const d = toDouble(pickBy(it, sel));
          return acc + (Number.isFinite(d) ? d : 0);
        }, 0);
      }),
      unique: makeCallable((args) => {
        const list = Array.isArray(args[0]) ? args[0] : [];
        const out = [];
        for (const it of list) {
          if (!out.some((x) => deepEqual(x, it))) out.push(it);
        }
        return out;
      }),
      without: makeCallable((args) => {
        const list = Array.isArray(args[0]) ? args[0] : [];
        const target = args[1] != null ? args[1] : null;
        return list.filter((it) => !strictEqual(it, target));
      }),
      toggle: makeCallable((args) => {
        const list = Array.isArray(args[0]) ? args[0] : [];
        const item = args[1] != null ? args[1] : null;
        return list.some((it) => strictEqual(it, item))
          ? list.filter((it) => !strictEqual(it, item))
          : list.concat([item]);
      }),
      chunk: makeCallable((args) => {
        const list = Array.isArray(args[0]) ? args[0] : [];
        const size = Math.max(1, roundToInt(toDouble(args[1])));
        const out = [];
        for (let i = 0; i < list.length; i += size) out.push(list.slice(i, i + size));
        return out;
      }),
      keys: makeCallable((args) => (isPlainMap(args[0]) ? Object.keys(args[0]) : [])),
      values: makeCallable((args) => (isPlainMap(args[0]) ? Object.keys(args[0]).map((k) => args[0][k]) : [])),
      entries: makeCallable((args) => (isPlainMap(args[0]) ? Object.keys(args[0]).map((k) => [k, args[0][k]]) : [])),
    };
  }

  const builtins = createBuiltins();
  const BUILTIN_NAMES = new Set(Object.keys(builtins));

  NS.Expr = {
    ExprSyntaxError,
    ExprRuntimeError,
    RikkaScope,
    PureArrow,
    makeCallable,
    isCallable,
    isPureArrow,
    literal: E.literal,
    ident: E.ident,
    member: E.member,
    call: E.call,
    unary: E.unary,
    binary: E.binary,
    logical: E.logical,
    cond: E.cond,
    array: E.array,
    object: E.object,
    templateStr: E.templateStr,
    arrow: E.arrow,
    assign: E.assign,
    update: E.update,
    block: E.block,
    ifStmt: E.ifStmt,
    returnStmt: E.returnStmt,
    letStmt: E.letStmt,
    parseExpression,
    parseProgram,
    parseEachHeader,
    evaluate,
    runAction,
    createBuiltins,
    BUILTIN_NAMES,
    findClosingBrace,
    declarePattern,
    toDouble,
    isTruthy,
    formatNum,
    displayValue,
    jsToString,
    checkSize,
    getMember,
    strictEqual,
    looseEqual,
    deepEqual,
    evalBinary,
    plotKeyValue,
    withFreshStepBudget,
    withSharedOrFreshBudget,
    kotlinToInt,
    roundToInt,
    kotlinRound,
    parseKotlinDouble,
    MAX_STEPS,
    MAX_STRING,
    MAX_ARRAY,
    helpers: {
      isPlainMap,
      mapGet,
      mapHas,
      mapKeys,
      isCallable,
    },
    builtins,
  };

  // ===================== Ordering =====================

  const RANK_NULL = 0;
  const RANK_BOOLEAN = 1;
  const RANK_NUMBER = 2;
  const RANK_STRING = 3;
  const RANK_LIST = 4;
  const RANK_MAP = 5;
  const RANK_OTHER = 6;

  function normalizeCmp(raw) {
    return raw < 0 ? -1 : raw > 0 ? 1 : 0;
  }
  function otherTypeName(v) {
    return 'object';
  }
  function appendCanonical(sb, value, depth, active) {
    if (value == null) { sb.push('z'); return; }
    if (typeof value === 'boolean') { sb.push(value ? 'b1' : 'b0'); return; }
    if (typeof value === 'number') {
      if (Number.isNaN(value)) sb.push('nNaN');
      else if (value === 0) sb.push('n0');
      else if (value === Infinity) sb.push('nInf');
      else if (value === -Infinity) sb.push('n-Inf');
      else sb.push('n' + formatNum(value));
      return;
    }
    if (typeof value === 'string') {
      sb.push('s' + value.length + ':' + value);
      return;
    }
    if (Array.isArray(value)) {
      if (depth >= 24) { sb.push('l...'); return; }
      if (active.has(value)) { sb.push('l<cycle>'); return; }
      active.add(value);
      try {
        const limit = Math.min(value.length, 256);
        sb.push('l' + value.length + '[');
        for (let i = 0; i < limit; i++) {
          if (i > 0) sb.push(',');
          appendCanonical(sb, value[i], depth + 1, active);
        }
        if (value.length > limit) sb.push(',\u2026.' + (value.length - limit));
        sb.push(']');
      } finally {
        active.delete(value);
      }
      return;
    }
    if (isPlainMap(value)) {
      if (depth >= 24) { sb.push('m...'); return; }
      if (active.has(value)) { sb.push('m<cycle>'); return; }
      active.add(value);
      try {
        const keys = Object.keys(value);
        const limit = Math.min(keys.length, 256);
        const entries = [];
        for (let i = 0; i < limit; i++) {
          const k = keys[i];
          const keyToken = canonicalToken(k, depth + 1, active);
          const valToken = canonicalToken(value[k], depth + 1, active);
          entries.push([keyToken, valToken]);
        }
        entries.sort((a, b) => {
          const c = a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0;
          if (c !== 0) return c;
          return a[1] < b[1] ? -1 : a[1] > b[1] ? 1 : 0;
        });
        sb.push('m' + keys.length + '{');
        entries.forEach(([k, v], i) => {
          if (i > 0) sb.push(',');
          sb.push(k + '=' + v);
        });
        if (keys.length > limit) sb.push(',\u2026.' + (keys.length - limit));
        sb.push('}');
      } finally {
        active.delete(value);
      }
      return;
    }
    sb.push('s' + otherTypeName(value).length + ':' + otherTypeName(value));
  }
  function canonicalToken(value, depth, active) {
    const sb = [];
    appendCanonical(sb, value, depth, active);
    return sb.join('');
  }
  function sortKeyOf(value) {
    if (value == null) return { rank: RANK_NULL, b: false, num: 0, nan: false, text: '' };
    if (typeof value === 'boolean') return { rank: RANK_BOOLEAN, b: value, num: 0, nan: false, text: '' };
    if (typeof value === 'number') {
      if (Number.isNaN(value)) return { rank: RANK_NUMBER, b: false, num: 0, nan: true, text: '' };
      return { rank: RANK_NUMBER, b: false, num: value === 0 ? 0 : value, nan: false, text: '' };
    }
    if (typeof value === 'string') return { rank: RANK_STRING, b: false, num: 0, nan: false, text: value };
    if (Array.isArray(value)) return { rank: RANK_LIST, b: false, num: 0, nan: false, text: canonicalToken(value, 0, new Set()) };
    if (isPlainMap(value)) return { rank: RANK_MAP, b: false, num: 0, nan: false, text: canonicalToken(value, 0, new Set()) };
    return { rank: RANK_OTHER, b: false, num: 0, nan: false, text: otherTypeName(value) };
  }
  function compareKeys(a, b) {
    if (a.rank !== b.rank) return normalizeCmp(a.rank - b.rank);
    if (a.rank === RANK_BOOLEAN) return normalizeCmp((a.b ? 1 : 0) - (b.b ? 1 : 0));
    if (a.rank === RANK_NUMBER) {
      if (a.nan && b.nan) return 0;
      if (a.nan) return 1;
      if (b.nan) return -1;
      return normalizeCmp(a.num - b.num);
    }
    if (a.rank === RANK_STRING || a.rank === RANK_LIST || a.rank === RANK_MAP || a.rank === RANK_OTHER) {
      if (a.text < b.text) return -1;
      if (a.text > b.text) return 1;
      return 0;
    }
    return 0;
  }
  function compare(a, b) {
    return compareKeys(sortKeyOf(a), sortKeyOf(b));
  }
  function sortedByKey(items, descending, selector) {
    if (!Array.isArray(items) || items.length < 2) return Array.isArray(items) ? items.slice() : [];
    try {
      const keyed = items.map((item, index) => {
        const key = typeof selector === 'function' ? selector(item) : (selector && typeof selector === 'object' && typeof selector.select === 'function' ? selector.select(item) : item);
        return { key: sortKeyOf(key), index, item };
      });
      keyed.sort((a, b) => {
        const primary = compareKeys(a.key, b.key);
        const ordered = descending ? -primary : primary;
        if (ordered !== 0) return ordered;
        return a.index - b.index;
      });
      return keyed.map((k) => k.item);
    } catch (_) {
      return items.slice();
    }
  }
  function sortedWithSafely(items, comparator) {
    if (!Array.isArray(items) || items.length < 2) return Array.isArray(items) ? items.slice() : [];
    try {
      const sorted = items.slice().sort((a, b) => normalizeCmp(comparator(a, b)));
      let valid = true;
      for (let i = 0; i < sorted.length; i++) {
        if (normalizeCmp(comparator(sorted[i], sorted[i])) !== 0) {
          valid = false;
          break;
        }
        if (i + 1 < sorted.length) {
          const forward = normalizeCmp(comparator(sorted[i], sorted[i + 1]));
          const backward = normalizeCmp(comparator(sorted[i + 1], sorted[i]));
          if (forward > 0 || backward < 0) {
            valid = false;
            break;
          }
        }
      }
      return valid ? sorted : items.slice();
    } catch (_) {
      return items.slice();
    }
  }

  NS.Ordering = { compare, sortedByKey, sortedWithSafely };

  // ===================== Number Range =====================

  function nextUp(x) {
    if (Number.isNaN(x)) return NaN;
    if (x === Infinity) return Infinity;
    if (x === 0) return Number.MIN_VALUE;
    const buf = new ArrayBuffer(8);
    const dv = new DataView(buf);
    dv.setFloat64(0, x, false);
    let bits = dv.getBigUint64(0, false);
    if (x > 0) bits = bits + 1n;
    else bits = bits - 1n;
    if (bits > 0xffffffffffffffffn) return Infinity;
    dv.setBigUint64(0, bits, false);
    return dv.getFloat64(0, false);
  }

  class RikkaNumberRange {
    constructor(min, max) {
      this.min = min;
      this.max = max;
    }
    get isPoint() {
      return this.max <= this.min;
    }
    clamp(value) {
      if (Number.isNaN(value)) return this.min;
      if (value < this.min) return this.min;
      if (value > this.max) return this.max;
      return value;
    }
    fraction(value) {
      if (this.max <= this.min) return 0;
      const v = this.clamp(value);
      if (v <= this.min) return 0;
      if (v >= this.max) return 1;
      const span = this.max - this.min;
      let ratio;
      if (Number.isFinite(span)) {
        ratio = (v - this.min) / span;
      } else {
        const halfSpan = this.max * 0.5 - this.min * 0.5;
        ratio = (Number.isFinite(halfSpan) && halfSpan > 0) ? (v * 0.5 - this.min * 0.5) / halfSpan : NaN;
      }
      return Number.isFinite(ratio) ? Math.max(0, Math.min(1, ratio)) : 0;
    }
    valueAt(fraction) {
      if (this.max <= this.min) return this.min;
      let f = Number.isNaN(fraction) ? 0 : Math.max(0, Math.min(1, fraction));
      if (f <= 0) return this.min;
      if (f >= 1) return this.max;
      const t = f;
      const candidate = this.min * (1 - t) + this.max * t;
      return Number.isFinite(candidate) ? this.clamp(candidate) : this.min;
    }
    static extendUpperSafely(lo, span) {
      const candidate = lo + span;
      if (Number.isFinite(candidate) && candidate > lo) return candidate;
      const next = nextUp(lo);
      return Number.isFinite(next) && next > lo ? next : lo;
    }
    static of(rawMin, rawMax, fallbackSpan) {
      const lo = Number.isFinite(rawMin) ? rawMin : 0;
      const span = (Number.isFinite(fallbackSpan) && fallbackSpan > 0) ? fallbackSpan : 1;
      let hi;
      if (!Number.isFinite(rawMax)) hi = RikkaNumberRange.extendUpperSafely(lo, span);
      else if (rawMax < lo) hi = RikkaNumberRange.extendUpperSafely(lo, span);
      else hi = rawMax;
      return new RikkaNumberRange(lo, Number.isFinite(hi) && hi >= lo ? hi : lo);
    }
  }

  function sanitizeRikkaStep(raw) {
    return Number.isFinite(raw) && raw > 0 ? raw : 1;
  }
  function roundHalfUp(value) {
    return Number.isFinite(value) ? Math.floor(value + 0.5) : value;
  }
  function roundRikkaStepperWrite(value, range, step) {
    const clamped = range.clamp(value);
    let rounded;
    if (step >= 1 && range.min === roundHalfUp(range.min)) rounded = roundHalfUp(clamped);
    else {
      const scaled = clamped * 1000;
      rounded = Number.isFinite(scaled) ? roundHalfUp(scaled) / 1000 : clamped;
    }
    return range.clamp(Number.isFinite(rounded) ? rounded : clamped);
  }
  function resolveRikkaStepperModel(props) {
    const rawCur = toDouble(props.value);
    const fallbackMin = (Number.isFinite(rawCur) && rawCur < 1) ? Math.min(0, rawCur) : 0;
    const minVal = props.min != null ? (() => {
      const d = toDouble(props.min);
      return Number.isFinite(d) ? d : fallbackMin;
    })() : fallbackMin;
    const maxVal = props.max != null ? (() => {
      const d = toDouble(props.max);
      return Number.isFinite(d) ? d : 99;
    })() : 99;
    const step = sanitizeRikkaStep(toDouble(props.step));
    const range = RikkaNumberRange.of(minVal, maxVal, Math.max(step, 1));
    const rawValue = Number.isFinite(rawCur) ? rawCur : range.min;
    const current = range.clamp(rawValue);
    function resolveWrite(next) {
      if (Number.isNaN(next)) return null;
      const written = roundRikkaStepperWrite(next, range, step);
      return Number.isFinite(written) ? range.clamp(written) : null;
    }
    return {
      range,
      step,
      current,
      get canDecrease() {
        const w = resolveWrite(current - step);
        return w != null && w < current;
      },
      get canIncrease() {
        const w = resolveWrite(current + step);
        return w != null && w > current;
      },
      resolveWrite,
    };
  }
  function resolveRikkaSliderModel(props) {
    const minVal = (() => {
      const d = toDouble(props.min);
      return Number.isFinite(d) ? d : 0;
    })();
    const rawMax = props.max != null ? (() => {
      const d = toDouble(props.max);
      return Number.isFinite(d) ? d : 100;
    })() : 100;
    const step = sanitizeRikkaStep(toDouble(props.step));
    const range = RikkaNumberRange.of(minVal, rawMax, 1);
    const rawVal = (() => {
      const d = toDouble(props.value);
      return Number.isFinite(d) ? d : range.min;
    })();
    const current = range.clamp(rawVal);
    const span = range.max - range.min;
    let steps = 0;
    if (Number.isFinite(span) && span > 0) {
      const intervals = span / step;
      if (Number.isFinite(intervals) && intervals >= 2 && intervals <= 1001 && Math.abs(intervals - Math.round(intervals)) < 1e-6) {
        steps = Math.round(intervals) - 1;
      }
    }
    function resolveWrite(next) {
      if (!Number.isFinite(next)) return null;
      const target = range.clamp(next);
      const offset = (target - range.min) / step;
      let snapped;
      if (Number.isFinite(offset)) {
        const candidate = range.min + Math.round(offset) * step;
        snapped = Number.isFinite(candidate) ? range.clamp(candidate) : target;
      } else {
        snapped = target;
      }
      const scaled = snapped * 1e9;
      const rounded = Number.isFinite(scaled) ? Math.round(scaled) / 1e9 : snapped;
      const bounded = Number.isFinite(rounded) ? range.clamp(rounded) : snapped;
      return Number.isFinite(bounded) ? bounded : null;
    }
    return {
      range,
      step,
      current,
      get fraction() {
        return range.fraction(current);
      },
      steps,
      resolveWrite,
    };
  }
  function resolveRikkaGaugeModel(props) {
    const minVal = (() => {
      const d = toDouble(props.min);
      return Number.isFinite(d) ? d : 0;
    })();
    const rawMax = props.max != null ? (() => {
      const d = toDouble(props.max);
      return Number.isFinite(d) ? d : 100;
    })() : 100;
    const range = RikkaNumberRange.of(minVal, rawMax, 100);
    const rawVal = (() => {
      const d = toDouble(props.value);
      return Number.isFinite(d) ? d : range.min;
    })();
    return { range, current: range.clamp(rawVal), get fraction() { return range.fraction(range.clamp(rawVal)); } };
  }

  NS.NumberRange = {
    RikkaNumberRange,
    sanitizeRikkaStep,
    roundRikkaStepperWrite,
    resolveRikkaStepperModel,
    resolveRikkaSliderModel,
    resolveRikkaGaugeModel,
  };

  // ===================== Data Bridge =====================

  const MAX_PERSIST_BYTES = 64 * 1024;
  const MAX_QUERY_BYTES = 512 * 1024;
  const MAX_QUERY_ROWS = 2000;
  const NUMERIC_CELL_REGEX = /^-?(?:0|[1-9]\d*)(?:\.\d+)?$/;

  function utf8ByteLength(s) {
    if (typeof TextEncoder !== 'undefined') return new TextEncoder().encode(s).length;
    if (typeof Buffer !== 'undefined') return Buffer.byteLength(s, 'utf8');
    let bytes = 0;
    for (let i = 0; i < s.length; i++) {
      const c = s.charCodeAt(i);
      if (c < 0x80) bytes += 1;
      else if (c < 0x800) bytes += 2;
      else if (c >= 0xd800 && c <= 0xdbff) { bytes += 4; i++; }
      else bytes += 3;
    }
    return bytes;
  }

  function sanitizePersistKey(raw) {
    const trimmed = raw == null ? '' : String(raw).trim();
    if (trimmed === '') return null;
    for (let i = 0; i < trimmed.length; i++) {
      const c = trimmed.charCodeAt(i);
      if (c < 0x20 || c === 0x7f) return null;
    }
    return trimmed.length <= 256 ? trimmed : null;
  }

  function resolveFormat(content, explicit, hint) {
    const exp = explicit == null ? '' : String(explicit).trim().toLowerCase();
    if (['json', 'csv', 'tsv', 'text'].includes(exp)) return exp;
    const h = hint == null ? '' : String(hint).trim().toLowerCase();
    if (h.includes('json') || h.endsWith('.json')) return 'json';
    if (h.includes('tsv') || h.endsWith('.tsv')) return 'tsv';
    if (h.includes('csv') || h.endsWith('.csv')) return 'csv';
    const first = content[0];
    if (first === '{' || first === '[') return 'json';
    const firstLine = content.split('\n')[0];
    if (firstLine.includes('\t')) return 'tsv';
    if (firstLine.includes(',')) return 'csv';
    return 'text';
  }

  function fromJsonValue(el, depth) {
    if (depth > 16) return null;
    if (el === null || el === undefined) return null;
    if (typeof el === 'string' || typeof el === 'boolean') return el;
    if (typeof el === 'number') return Number.isFinite(el) ? el : null;
    if (Array.isArray(el)) return el.slice(0, MAX_QUERY_ROWS).map((x) => fromJsonValue(x, depth + 1));
    if (typeof el === 'object') {
      const out = {};
      const keys = Object.keys(el).slice(0, 500);
      for (const k of keys) out[k] = fromJsonValue(el[k], depth + 1);
      return out;
    }
    return null;
  }

  function coerceDelimitedCell(raw) {
    if (raw.toLowerCase() === 'true') return true;
    if (raw.toLowerCase() === 'false') return false;
    if (NUMERIC_CELL_REGEX.test(raw)) {
      const d = Number(raw);
      if (Number.isFinite(d)) return d;
    }
    return raw;
  }

  function parseDelimited(content, delimiter) {
    const rows = [];
    let currentRow = [];
    let cell = '';
    let inQuotes = false;
    let i = 0;
    const clean = content.startsWith('\uFEFF') ? content.slice(1) : content;
    const n = clean.length;
    while (i < n) {
      const ch = clean[i];
      if (inQuotes) {
        if (ch === '"') {
          if (i + 1 < n && clean[i + 1] === '"') {
            cell += '"';
            i += 2;
            continue;
          } else {
            inQuotes = false;
          }
        } else {
          cell += ch;
        }
      } else {
        if (ch === '"') {
          if (cell === '') inQuotes = true;
          else cell += ch;
        } else if (ch === delimiter) {
          currentRow.push(cell);
          cell = '';
        } else if (ch === '\r') {
          if (i + 1 < n && clean[i + 1] === '\n') i++;
          currentRow.push(cell);
          cell = '';
          if (currentRow.some((x) => x.trim() !== '')) rows.push(currentRow.slice());
          currentRow = [];
          if (rows.length >= MAX_QUERY_ROWS + 1) break;
        } else if (ch === '\n') {
          currentRow.push(cell);
          cell = '';
          if (currentRow.some((x) => x.trim() !== '')) rows.push(currentRow.slice());
          currentRow = [];
          if (rows.length >= MAX_QUERY_ROWS + 1) break;
        } else {
          cell += ch;
        }
      }
      i++;
    }
    if (cell !== '' || currentRow.length > 0) {
      currentRow.push(cell);
      if (currentRow.some((x) => x.trim() !== '')) rows.push(currentRow.slice());
    }
    if (rows.length < 2) return [];
    const headers = rows[0].map((h, idx) => {
      const t = h.trim();
      return t === '' ? 'col_' + (idx + 1) : t;
    });
    return rows.slice(1, MAX_QUERY_ROWS + 1).map((values) => {
      const map = {};
      headers.forEach((h, idx) => {
        const rawVal = (values[idx] || '').trim();
        map[h] = coerceDelimitedCell(rawVal);
      });
      return map;
    });
  }

  function parseArtifactPayload(raw, format, hint) {
    const text = raw == null ? '' : String(raw).trim();
    if (text === '') return [];
    const bounded = text.length > MAX_QUERY_BYTES ? text.slice(0, MAX_QUERY_BYTES) : text;
    const fmt = resolveFormat(bounded, format, hint);
    if (fmt === 'json') {
      try {
        return fromJsonValue(JSON.parse(bounded), 0);
      } catch (_) {
        return [];
      }
    }
    if (fmt === 'csv') return parseDelimited(bounded, ',');
    if (fmt === 'tsv') return parseDelimited(bounded, '\t');
    return bounded;
  }

  function toCsv(rows, columns) {
    const list = Array.isArray(rows) ? rows : [];
    let cols = Array.isArray(columns) && columns.length ? columns : null;
    if (!cols) {
      const first = list.find((r) => isPlainMap(r));
      if (first) cols = Object.keys(first).map((k) => [k, k]);
    }
    if (!cols || !cols.length) return '';
    function escapeCsv(raw) {
      const s = String(raw == null ? '' : raw);
      const needs = /[,"\n\r]/.test(s);
      return needs ? '"' + s.replace(/"/g, '""') + '"' : s;
    }
    let out = '\uFEFF';
    out += cols.map(([, label]) => escapeCsv(label)).join(',') + '\n';
    for (const row of list) {
      out += cols.map(([key]) => {
        const v = row && typeof row === 'object' ? row[key] : null;
        const cell = displayValue(v) != null ? displayValue(v) : (v == null ? '' : String(v));
        return escapeCsv(cell);
      }).join(',') + '\n';
    }
    return out;
  }

  function toJsonValue(value, depth) {
    if (depth > 16 || value == null) return null;
    if (typeof value === 'boolean') return value;
    if (typeof value === 'number') return Number.isFinite(value) ? value : null;
    if (typeof value === 'string') return value;
    if (Array.isArray(value)) return value.slice(0, MAX_QUERY_ROWS).map((v) => toJsonValue(v, depth + 1));
    if (isPlainMap(value)) {
      const out = {};
      Object.keys(value).slice(0, 500).forEach((k) => { out[k] = toJsonValue(value[k], depth + 1); });
      return out;
    }
    if (isCallable(value) || isPureArrow(value)) return null;
    return String(value);
  }

  function encodeStateMap(values) {
    if (!isPlainMap(values)) return null;
    const encoded = JSON.stringify(toJsonValue(values, 0));
    if (utf8ByteLength(encoded) > MAX_PERSIST_BYTES) return null;
    return encoded;
  }

  function encodeReplyData(data) {
    if (!isPlainMap(data)) return null;
    let budget = MAX_PERSIST_BYTES;
    function valid(value, depth) {
      if (depth > 16 || --budget < 0) return false;
      if (value == null || typeof value === 'boolean') return true;
      if (typeof value === 'number') return Number.isFinite(value);
      if (typeof value === 'string') {
        budget -= value.length;
        return budget >= 0;
      }
      if (Array.isArray(value)) {
        return value.length <= MAX_QUERY_ROWS && value.every((item) => valid(item, depth + 1));
      }
      if (isPlainMap(value)) {
        const keys = Object.keys(value);
        return keys.length <= 500 && keys.every((key) => valid(key, depth) && valid(value[key], depth + 1));
      }
      return false;
    }
    if (!valid(data, 0)) return null;
    return encodeStateMap(data);
  }

  function decodeStateMap(raw) {
    if (raw == null || String(raw).trim() === '') return null;
    const s = String(raw);
    if (utf8ByteLength(s) > MAX_PERSIST_BYTES * 2) return null;
    try {
      const parsed = JSON.parse(s);
      if (!isPlainMap(parsed)) return null;
      return fromJsonValue(parsed, 0);
    } catch (_) {
      return null;
    }
  }

  class IntentSpec {
    constructor(kind, fields) {
      this.kind = kind;
      Object.assign(this, fields);
    }
  }
  function parseIntent(kindRaw, payload) {
    const kind = kindRaw == null ? '' : String(kindRaw).trim().toLowerCase();
    const map = isPlainMap(payload) ? payload : {};
    function str(v) {
      if (v == null) return null;
      const s = String(v).trim();
      return s;
    }
    if (kind === 'timer' || kind === 'countdown') {
      const sec = toDouble(map.seconds != null ? map.seconds : (map.duration != null ? map.duration : map.sec));
      if (!Number.isFinite(sec) || sec <= 0) return null;
      const clamped = Math.max(1, Math.min(86400, kotlinToInt(sec)));
      const titleRaw = map.title != null ? map.title : map.label;
      let title = titleRaw != null ? String(titleRaw).trim().slice(0, 120) : '';
      return new IntentSpec('timer', { seconds: clamped, title });
    }
    if (kind === 'calendar' || kind === 'event') {
      const title = map.title != null ? String(map.title).trim().slice(0, 160) : '';
      if (title === '') return null;
      function ms(v) {
        if (v == null) return null;
        const d = toDouble(v);
        return Number.isFinite(d) && d > 0 ? Math.trunc(d) : null;
      }
      const startMs = ms(map.startMs != null ? map.startMs : (map.beginMs != null ? map.beginMs : map.start));
      const endMs = ms(map.endMs != null ? map.endMs : map.end);
      const locRaw = str(map.location);
      const descRaw = str(map.description);
      return new IntentSpec('calendar', {
        title,
        startMs,
        endMs,
        location: locRaw ? locRaw.slice(0, 200) : null,
        description: descRaw ? descRaw.slice(0, 1000) : null,
        allDay: isTruthy(map.allDay),
      });
    }
    if (kind === 'map' || kind === 'maps' || kind === 'location') {
      const qRaw = map.query != null ? map.query : (map.address != null ? map.address : (map.q != null ? map.q : map.name));
      const query = qRaw != null ? String(qRaw).trim().slice(0, 240) : '';
      const latRaw = map.lat != null ? toDouble(map.lat) : NaN;
      const lat = Number.isFinite(latRaw) && latRaw >= -90 && latRaw <= 90 ? latRaw : null;
      const lngRaw = map.lng != null ? toDouble(map.lng) : (map.lon != null ? toDouble(map.lon) : NaN);
      const lng = Number.isFinite(lngRaw) && lngRaw >= -180 && lngRaw <= 180 ? lngRaw : null;
      const labelRaw = str(map.label);
      const label = labelRaw ? labelRaw.slice(0, 120) : null;
      if (query === '' && (lat === null || lng === null)) return null;
      return new IntentSpec('map', { query, lat, lng, label });
    }
    if (kind === 'share') {
      const raw = map.text != null ? map.text : (map.content != null ? map.content : map.body);
      const text = raw != null ? String(raw).trim() : '';
      if (text === '') return null;
      const titleRaw = str(map.title);
      const title = titleRaw ? titleRaw.slice(0, 120) : null;
      return new IntentSpec('share', { text, title });
    }
    return null;
  }

  function normalizeExternalUrl(raw) {
    const trimmed = raw == null ? '' : String(raw).trim();
    if (trimmed === '') return '';
    const lower = trimmed.toLowerCase();
    if (!lower.startsWith('https://') && !lower.startsWith('http://')) return '';
    return trimmed;
  }
  function extractDomain(url) {
    try {
      const u = new URL(url);
      return (u.hostname || '').toLowerCase().replace(/^www\./, '');
    } catch (_) {
      return '';
    }
  }
  function mediaRatio(value) {
    switch (value) {
      case '16:9': return 16 / 9;
      case '4:3': return 4 / 3;
      case '3:2': return 1.5;
      case '1:1': return 1;
      case '2:3': return 2 / 3;
      default: return null;
    }
  }
  function mediaSideBySide(widthDp, fontScale, aspect, layout) {
    const available = widthDp / Math.max(1, fontScale);
    if (!Number.isFinite(available) || available <= 0) return false;
    const safeAspect = (aspect != null && Number.isFinite(aspect) && aspect > 0) ? aspect : null;
    if (layout === 'stack' || available < 300) return false;
    if (layout === 'side') return true;
    if (safeAspect == null) return false;
    if (safeAspect < 0.95) return true;
    if (safeAspect <= 1.2) return available >= 400;
    return available >= 600;
  }

  NS.DataBridge = {
    MAX_PERSIST_BYTES,
    MAX_QUERY_BYTES,
    MAX_QUERY_ROWS,
    sanitizePersistKey,
    parseArtifactPayload,
    parseDelimited,
    coerceDelimitedCell,
    toCsv,
    encodeStateMap,
    encodeReplyData,
    decodeStateMap,
    parseIntent,
    normalizeExternalUrl,
    extractDomain,
    mediaRatio,
    mediaSideBySide,
    mediaKinds: ['auto', 'landmark', 'plant', 'person', 'animal', 'photo', 'product', 'book', 'poster', 'film', 'scene'],
  };

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = NS;
  }
})(typeof globalThis !== 'undefined' ? globalThis : this);
