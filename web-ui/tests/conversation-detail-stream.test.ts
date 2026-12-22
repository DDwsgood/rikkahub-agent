import test from "node:test";
import assert from "node:assert/strict";

import { createSnapshotRequestTracker } from "../app/services/conversation-detail-stream";

test("late GET responses are discarded after a newer SSE snapshot/update", () => {
  const tracker = createSnapshotRequestTracker();
  const initialGet = tracker.beginRequest();
  assert.equal(tracker.shouldApply(initialGet), true);

  // SSE snapshot arrives while the initial GET is still in flight.
  tracker.markStreamUpdate();
  assert.equal(tracker.shouldApply(initialGet), false);

  // A GET issued after the stream update is fresh again.
  const reconnectGet = tracker.beginRequest();
  assert.equal(tracker.shouldApply(reconnectGet), true);
  tracker.markStreamUpdate();
  assert.equal(tracker.shouldApply(reconnectGet), false);
});

test("newer snapshot requests supersede older ones", () => {
  const tracker = createSnapshotRequestTracker();
  const first = tracker.beginRequest();
  const second = tracker.beginRequest();
  assert.equal(tracker.shouldApply(first), false);
  assert.equal(tracker.shouldApply(second), true);
});

test("invalidation rejects every outstanding response on cleanup", () => {
  const tracker = createSnapshotRequestTracker();
  const pending = tracker.beginRequest();
  tracker.invalidate();
  assert.equal(tracker.shouldApply(pending), false);
});
