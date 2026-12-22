import test from "node:test";
import assert from "node:assert/strict";

import { initialWebAuthGateState, webAuthGateReducer } from "../app/components/web-auth-gate-state";

test("first auth challenge opens the gate with a clean form", () => {
  const state = webAuthGateReducer(initialWebAuthGateState, { type: "auth_required" });
  assert.deepEqual(state, { open: true, password: "", submitting: false, error: null });
});

test("repeated auth challenges preserve typed password, error, and in-flight submission", () => {
  let state = webAuthGateReducer(initialWebAuthGateState, { type: "auth_required" });
  state = webAuthGateReducer(state, { type: "password_changed", password: "secret" });
  state = webAuthGateReducer(state, { type: "submit_failed", error: "wrong password" });

  const afterDuplicate = webAuthGateReducer(state, { type: "auth_required" });
  assert.equal(afterDuplicate, state);
  assert.equal(afterDuplicate.password, "secret");
  assert.equal(afterDuplicate.error, "wrong password");

  state = webAuthGateReducer(afterDuplicate, { type: "submit_started" });
  assert.equal(state.submitting, true);
  assert.equal(state.error, null);
  const duringSubmit = webAuthGateReducer(state, { type: "auth_required" });
  assert.equal(duringSubmit, state);
  assert.equal(duringSubmit.submitting, true);
  assert.equal(duringSubmit.password, "secret");
});

test("submit failure keeps the typed password and surfaces the error", () => {
  let state = webAuthGateReducer(initialWebAuthGateState, { type: "auth_required" });
  state = webAuthGateReducer(state, { type: "password_changed", password: "typo" });
  state = webAuthGateReducer(state, { type: "submit_started" });
  state = webAuthGateReducer(state, { type: "submit_failed", error: "Invalid password" });
  assert.equal(state.open, true);
  assert.equal(state.password, "typo");
  assert.equal(state.submitting, false);
  assert.equal(state.error, "Invalid password");
});

test("successful submit resets the gate so a later challenge starts fresh", () => {
  let state = webAuthGateReducer(initialWebAuthGateState, { type: "auth_required" });
  state = webAuthGateReducer(state, { type: "password_changed", password: "good" });
  state = webAuthGateReducer(state, { type: "submit_started" });
  state = webAuthGateReducer(state, { type: "submit_succeeded" });
  assert.deepEqual(state, { open: false, password: "", submitting: false, error: null });

  const reopened = webAuthGateReducer(state, { type: "auth_required" });
  assert.deepEqual(reopened, { open: true, password: "", submitting: false, error: null });
});
