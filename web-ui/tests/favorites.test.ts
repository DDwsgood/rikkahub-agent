import test from "node:test";
import assert from "node:assert/strict";

import {
  applyFavoriteModelIds,
  FavoriteRequestGuard,
  mergeFavoriteResponse,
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


test("out-of-order favorite responses only the latest request may update store", () => {
  const guard = new FavoriteRequestGuard();
  const requestA = guard.begin();
  const requestB = guard.begin();
  assert.equal(guard.isLatest(requestA), false);
  assert.equal(guard.isLatest(requestB), true);

  let settings = {
    favoriteModels: ["base"],
    displaySetting: { fontSizeRatio: 1 },
    chatModelId: "model-1",
  };

  // B's response arrives first and updates the store.
  if (guard.isLatest(requestB)) {
    settings = mergeFavoriteResponse(settings, ["base", "b"], ["base", "b"]);
  }
  assert.deepEqual(settings.favoriteModels, ["base", "b"]);

  // A's older response arrives late and must not overwrite B.
  if (guard.isLatest(requestA)) {
    settings = mergeFavoriteResponse(settings, ["a"], ["a"]);
  }
  assert.deepEqual(settings.favoriteModels, ["base", "b"]);
  assert.equal(settings.chatModelId, "model-1");
  assert.equal(settings.displaySetting.fontSizeRatio, 1);

  // A third request makes B stale as well.
  const requestC = guard.begin();
  assert.equal(guard.isLatest(requestB), false);
  assert.equal(guard.isLatest(requestC), true);
  settings = mergeFavoriteResponse(settings, ["base", "b", "c"], null);
  assert.deepEqual(settings.favoriteModels, ["base", "b", "c"]);
});
