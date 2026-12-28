import test from "node:test";
import assert from "node:assert/strict";

import { parseRichBlocks } from "../app/components/message/parts/rich-content-parser";

test("preserves trailing text after self-closing cards and same-line container close", () => {
  const input = [
    "前文",
    '<link-card url="https://example.com/a" title="A" />后文一',
    '<video-card url="https://www.youtube.com/watch?v=dQw4w9WgXcQ" title="V" />后文二',
    '<kpi-grid><kpi label="指标" value="1" /></kpi-grid>后文三',
    '<media-card title="M">正文</media-card>后文四',
    '<gallery><photo src="https://example.com/p.jpg" caption="p" /></gallery>后文五',
  ].join("\n");

  const blocks = parseRichBlocks(input, false);
  assert.equal(blocks.length, 11);
  assert.deepEqual(blocks[0], { type: "markdown", text: "前文" });
  assert.equal(blocks[1].type, "link-card");
  assert.deepEqual(blocks[2], { type: "markdown", text: "后文一" });
  assert.equal(blocks[3].type, "video-card");
  assert.deepEqual(blocks[4], { type: "markdown", text: "后文二" });
  assert.equal(blocks[5].type, "kpi-grid");
  assert.deepEqual(blocks[6], { type: "markdown", text: "后文三" });
  assert.equal(blocks[7].type, "media-card");
  if (blocks[7].type === "media-card") {
    assert.equal(blocks[7].body, "正文");
  }
  assert.deepEqual(blocks[8], { type: "markdown", text: "后文四" });
  assert.equal(blocks[9].type, "gallery");
  assert.deepEqual(blocks[10], { type: "markdown", text: "后文五" });
});

test("preserves suffix after closing tag on the following line", () => {
  const input = [
    '<link-card url="https://example.com/a" title="A">',
    "</link-card>卡片后",
    '<video-card url="https://www.youtube.com/watch?v=dQw4w9WgXcQ" title="V">',
    "</video-card>视频后",
    "<kpi-grid>",
    '<kpi label="g" value="2" />',
    "</kpi-grid>表格后",
  ].join("\n");

  const blocks = parseRichBlocks(input, false);
  assert.equal(blocks.length, 6);
  assert.equal(blocks[0].type, "link-card");
  assert.deepEqual(blocks[1], { type: "markdown", text: "卡片后" });
  assert.equal(blocks[2].type, "video-card");
  assert.deepEqual(blocks[3], { type: "markdown", text: "视频后" });
  assert.equal(blocks[4].type, "kpi-grid");
  assert.deepEqual(blocks[5], { type: "markdown", text: "表格后" });
});

test("parses adjacent block tags on the same line after close", () => {
  const input =
    '<kpi-grid><kpi label="a" value="1" /></kpi-grid><link-card url="https://example.com" title="E" />尾';

  const blocks = parseRichBlocks(input, false);
  assert.equal(blocks.length, 3);
  assert.equal(blocks[0].type, "kpi-grid");
  assert.equal(blocks[1].type, "link-card");
  assert.deepEqual(blocks[2], { type: "markdown", text: "尾" });
});

test("streaming keeps suffix after closed block and hides incomplete container", () => {
  const closed = parseRichBlocks('<kpi-grid><kpi label="a" value="1"/></kpi-grid>后文', true);
  assert.equal(closed.length, 2);
  assert.equal(closed[0].type, "kpi-grid");
  assert.deepEqual(closed[1], { type: "markdown", text: "后文" });

  const open = parseRichBlocks('<media-card title="M">未闭合正文', true);
  assert.deepEqual(open, []);
});
