import assert from "node:assert/strict";
import test from "node:test";

import { accumulateUsage } from "../app/lib/token-usage";

test("adds earlier requests of the same message", () => {
  assert.deepEqual(
    accumulateUsage({
      promptTokens: 150,
      completionTokens: 20,
      cachedTokens: 5,
      totalTokens: 170,
      priorPromptTokens: 100,
      priorCompletionTokens: 10,
    }),
    { promptTokens: 250, completionTokens: 30, cachedTokens: 5, totalTokens: 280 },
  );
});

test("leaves messages stored without the earlier-request fields unchanged", () => {
  const usage = { promptTokens: 3, completionTokens: 2, cachedTokens: 1, totalTokens: 5 };
  assert.deepEqual(accumulateUsage(usage), usage);
});
