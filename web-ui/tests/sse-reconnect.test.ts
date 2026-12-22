import test from "node:test";
import assert from "node:assert/strict";

import {
  computeSseReconnectDelay,
  isAuthFailureError,
  ReconnectingSse,
  type ConnectSse,
  type ReconnectTimerHandle,
} from "../app/services/sse-reconnect";
import type { SSEEvent } from "../app/services/api";

type FakeTimer = {
  id: number;
  delayMs: number;
  callback: () => void;
  cleared: boolean;
  fired: boolean;
};

function createHarness<T>() {
  const calls: Array<{
    url: string;
    callbacks: Parameters<ConnectSse<T>>[1];
    signal: AbortSignal;
  }> = [];
  const timers: FakeTimer[] = [];
  const states: string[] = [];
  const errors: Error[] = [];
  const authFailures: Error[] = [];
  const messages: SSEEvent<T>[] = [];
  const openEvents: Array<{ reconnected: boolean }> = [];
  let timerId = 1;

  const client = new ReconnectingSse<T>({
    url: "test-stream",
    connect: (url, callbacks, options) => {
      calls.push({ url, callbacks, signal: options.signal });
      return new Promise<void>(() => {});
    },
    setTimeoutFn: (callback, delayMs) => {
      const timer: FakeTimer = { id: timerId++, delayMs, callback, cleared: false, fired: false };
      timers.push(timer);
      return timer as ReconnectTimerHandle;
    },
    clearTimeoutFn: (handle) => {
      (handle as FakeTimer).cleared = true;
    },
    onStateChange: (state) => states.push(state),
    onError: (error) => errors.push(error),
    onAuthFailure: (error) => authFailures.push(error),
    onMessage: (event) => messages.push(event),
    onOpen: (info) => openEvents.push(info),
  });

  function latestCall() {
    const call = calls.at(-1);
    assert.ok(call, "expected at least one connection attempt");
    return call;
  }

  function nextTimer() {
    const timer = timers.find((item) => !item.cleared && !item.fired);
    assert.ok(timer, "expected a pending reconnect timer");
    timer.fired = true;
    timer.callback();
    return timer;
  }

  function pendingTimers() {
    return timers.filter((item) => !item.cleared && !item.fired);
  }

  return {
    client,
    calls,
    timers,
    states,
    errors,
    authFailures,
    messages,
    openEvents,
    latestCall,
    nextTimer,
    pendingTimers,
  };
}

test("computeSseReconnectDelay backs off exponentially and caps at the maximum", () => {
  assert.deepEqual(
    [0, 1, 2, 3, 4, 5, 6, 99].map((attempt) => computeSseReconnectDelay(attempt)),
    [1000, 2000, 4000, 8000, 16000, 30000, 30000, 30000],
  );
  assert.equal(computeSseReconnectDelay(-1), 1000);
  assert.equal(Number.isNaN(computeSseReconnectDelay(Number.NaN)), false);
  assert.equal(computeSseReconnectDelay(3, { baseDelayMs: 500, maxDelayMs: 2000 }), 2000);
});

test("isAuthFailureError only treats 401/403 as auth failures", () => {
  assert.equal(isAuthFailureError(Object.assign(new Error("unauthorized"), { code: 401 })), true);
  assert.equal(isAuthFailureError(Object.assign(new Error("forbidden"), { code: 403 })), true);
  assert.equal(isAuthFailureError(Object.assign(new Error("server"), { code: 500 })), false);
  assert.equal(isAuthFailureError(new Error("network")), false);
  assert.equal(isAuthFailureError({ code: "401" }), false);
  assert.equal(isAuthFailureError(null), false);
});

test("connection reconnects after unexpected close with backoff and resets after open", () => {
  const harness = createHarness<{ value: number }>();
  harness.client.start();
  assert.equal(harness.calls.length, 1);
  assert.equal(harness.client.getState(), "connecting");

  harness.latestCall().callbacks.onOpen?.();
  assert.equal(harness.client.getState(), "open");
  assert.deepEqual(harness.openEvents, [{ reconnected: false }]);

  // Unexpected close -> first retry after 1000ms.
  harness.latestCall().callbacks.onClose?.();
  assert.equal(harness.client.getState(), "reconnecting");
  assert.equal(harness.pendingTimers().length, 1);
  assert.equal(harness.pendingTimers()[0].delayMs, 1000);
  harness.nextTimer();
  assert.equal(harness.calls.length, 2);

  // Close before open -> next delay doubles.
  harness.latestCall().callbacks.onClose?.();
  assert.equal(harness.pendingTimers()[0].delayMs, 2000);
  harness.nextTimer();
  assert.equal(harness.calls.length, 3);
  harness.latestCall().callbacks.onClose?.();
  assert.equal(harness.pendingTimers()[0].delayMs, 4000);
  harness.nextTimer();
  assert.equal(harness.calls.length, 4);

  // A successful open resets the backoff attempt counter.
  harness.latestCall().callbacks.onOpen?.();
  assert.deepEqual(harness.openEvents.at(-1), { reconnected: true });
  harness.latestCall().callbacks.onClose?.();
  assert.equal(harness.pendingTimers()[0].delayMs, 1000);
});

test("auth failures pause reconnection until an explicit auth change resumes", () => {
  for (const code of [401, 403]) {
    const harness = createHarness<unknown>();
    harness.client.start();
    const first = harness.latestCall();
    const error = Object.assign(new Error("unauthorized"), { code });
    first.callbacks.onError?.(error);
    first.callbacks.onClose?.();

    assert.equal(harness.client.getState(), "paused");
    assert.equal(harness.pendingTimers().length, 0);
    assert.equal(harness.calls.length, 1);
    assert.deepEqual(harness.authFailures, [error]);

    // retryNow must not reconnect while paused.
    harness.client.retryNow();
    assert.equal(harness.calls.length, 1);

    harness.client.resume();
    assert.equal(harness.calls.length, 2);
    assert.equal(harness.client.getState(), "connecting");
  }
});

test("pause aborts the active connection and ignores stale callbacks", () => {
  const harness = createHarness<unknown>();
  harness.client.start();
  const first = harness.latestCall();
  harness.client.pause();
  assert.equal(first.signal.aborted, true);
  assert.equal(harness.client.getState(), "paused");
  first.callbacks.onMessage?.({ event: "settings", data: { stale: true } });
  first.callbacks.onClose?.();
  assert.equal(harness.messages.length, 0);
  assert.equal(harness.pendingTimers().length, 0);

  harness.client.resume();
  assert.equal(harness.calls.length, 2);
  harness.latestCall().callbacks.onMessage?.({ event: "settings", data: { fresh: true } });
  assert.equal(harness.messages.length, 1);
});

test("stale callbacks from a replaced connection cannot trigger reconnects or messages", () => {
  const harness = createHarness<{ value: string }>();
  harness.client.start();
  const first = harness.latestCall();

  harness.client.retryNow();
  assert.equal(harness.calls.length, 2);
  assert.equal(first.signal.aborted, true);
  const second = harness.latestCall();

  // Old connection closing/erroring/messaging after replacement must be ignored.
  first.callbacks.onClose?.();
  first.callbacks.onError?.(Object.assign(new Error("old 401"), { code: 401 }));
  first.callbacks.onMessage?.({ event: "settings", data: { value: "stale" } });
  assert.equal(harness.pendingTimers().length, 0);
  assert.equal(harness.messages.length, 0);
  assert.equal(harness.client.getState(), "connecting");

  second.callbacks.onMessage?.({ event: "settings", data: { value: "fresh" } });
  assert.equal(harness.messages.length, 1);
  assert.equal(harness.messages[0].data.value, "fresh");
});

test("stop cancels pending reconnect timers and aborts the active stream", () => {
  const harness = createHarness<unknown>();
  harness.client.start();
  const first = harness.latestCall();
  harness.client.stop();
  assert.equal(first.signal.aborted, true);
  assert.equal(harness.client.getState(), "idle");
  first.callbacks.onClose?.();
  assert.equal(harness.pendingTimers().length, 0);

  harness.client.start();
  harness.latestCall().callbacks.onClose?.();
  assert.equal(harness.pendingTimers().length, 1);
  harness.client.stop();
  assert.equal(harness.pendingTimers().length, 0);
  assert.equal(harness.calls.length, 2);
});
