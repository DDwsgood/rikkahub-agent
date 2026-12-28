import test from "node:test";
import assert from "node:assert/strict";

import {
  applyFavoriteModelIds,
  normalizeFavoriteModelIds,
  toggleFavoriteModelId,
} from "../app/lib/favorites";

test("favorite ids are normalized as an ordered unique set", () => {
  assert.deepEqual(normalizeFavoriteModelIds(["a", "b", "a", "c"]), ["a", "b", "c"]);
  assert.deepEqual(normalizeFavoriteModelIds(undefined), []);
});

test("toggling a favorite uses the latest list and never duplicates", () => {
  assert.deepEqual(toggleFavoriteModelId(["a", "a"], "b"), ["a", "b"]);
  assert.deepEqual(toggleFavoriteModelId(["a", "b"], "a"), ["b"]);
  assert.deepEqual(toggleFavoriteModelId(["a", "b"], "c"), ["a", "b", "c"]);
});

test("applying server acknowledged favorites updates store without clobbering other settings", () => {
  const initial = {
    favoriteModels: ["a"],
    displaySetting: { fontSizeRatio: 1 },
    chatModelId: "model-1",
  };
  const afterFirst = applyFavoriteModelIds(initial, toggleFavoriteModelId(initial.favoriteModels, "b"));
  const afterSecond = applyFavoriteModelIds(
    afterFirst,
    toggleFavoriteModelId(afterFirst.favoriteModels, "c"),
  );
  assert.deepEqual(afterSecond.favoriteModels, ["a", "b", "c"]);
  assert.equal(afterSecond.chatModelId, "model-1");
  assert.equal(afterSecond.displaySetting.fontSizeRatio, 1);
  assert.deepEqual(
    applyFavoriteModelIds(afterSecond, ["c", "c", "a"]).favoriteModels,
    ["c", "a"],
  );
});
