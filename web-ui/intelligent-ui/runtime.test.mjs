import test from "node:test";
import assert from "node:assert/strict";
import { runInNewContext } from "node:vm";
import { buildWidgetDocument, stripPendingTags, unwrapDocument, WIDGET_JS } from "./runtime.mjs";

test("WIDGET_JS parses cleanly as valid JavaScript", () => {
  assert.doesNotThrow(() => new Function(WIDGET_JS));
});

function startRuntime() {
  const queue = [];
  const window = { requestAnimationFrame: (cb) => queue.push(cb), addEventListener() {} };
  const document = { getElementById: () => window, addEventListener() {} };
  class Observer { observe() {} }
  class Context {
    get font() { return this.value ?? "10px sans-serif"; }
    set font(value) { this.value = value; }
    measureText() { return this.font; }
  }
  const script = buildWidgetDocument().match(/<script>([\s\S]+)<\/script>/)[1];
  runInNewContext(script, {
    window, document, CanvasRenderingContext2D: Context, ResizeObserver: Observer, MutationObserver: Observer,
  });
  return { window, ctx: new Context(), tick: () => queue.splice(0).forEach((cb) => cb(42)) };
}

test("packed canvas runtime guards default and fractional fonts without shrinking larger labels", () => {
  const { ctx } = startRuntime();
  assert.equal(ctx.measureText(), "12px sans-serif");
  ctx.font = "bold 8.5px serif";
  assert.equal(ctx.font, "bold 12px serif");
  ctx.font = "18px serif";
  assert.equal(ctx.font, "18px serif");
});

test("paused frames stay cancellable and resume exactly once", () => {
  const { window, tick } = startRuntime();
  const calls = [];
  window.requestAnimationFrame(() => calls.push("before"));
  window.rikkaSetActive(false);
  const id = window.requestAnimationFrame(() => calls.push("cancelled"));
  window.requestAnimationFrame(() => calls.push("during"));
  tick();
  assert.deepEqual(calls, []);
  window.rikkaSetActive(true);
  window.cancelAnimationFrame(id);
  window.rikkaSetActive(false);
  window.rikkaSetActive(true);
  tick();
  assert.deepEqual(calls, ["before", "during"]);
});

test("buildWidgetDocument produces compact offline-strict HTML shell", () => {
  const html = buildWidgetDocument();
  assert.ok(Buffer.byteLength(html, "utf8") < 16384, "runtime should stay under 16 KB");
  assert.match(html, /default-src 'none'/);
  assert.match(html, /connect-src 'none'/);
  assert.match(html, /roundRect/);
  assert.match(html, /capture-touch/);
  assert.match(html, /rikkaSetActive/);
  assert.match(html, /reportTouchZones/);
  assert.match(html, /enforceMinFontSize/);
  assert.doesNotMatch(html, /https?:\/\//);
});

test("unwrapDocument extracts head styles and body from full HTML pages", () => {
  const res = unwrapDocument(
    "<!DOCTYPE html><html><head><style>.a{color:red}</style></head><body><div class='a'>hi</div></body></html>",
  );
  assert.equal(res.styles.length, 1);
  assert.match(res.styles[0], /color:red/);
  assert.equal(res.html.trim(), "<div class='a'>hi</div>");
});

test("stripPendingTags removes complete and incomplete scripts and trailing broken tags", () => {
  const streamed = `<div class="w-card">OK</div><script>const x = 1;`;
  assert.equal(stripPendingTags(streamed), `<div class="w-card">OK</div>`);
  assert.equal(stripPendingTags(`<div>Hello</di`), `<div>Hello`);
});
