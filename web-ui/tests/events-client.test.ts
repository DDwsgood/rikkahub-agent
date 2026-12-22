import test from "node:test";
import assert from "node:assert/strict";

import { createEventsClient } from "../app/services/events";
import type { ConnectSse, ReconnectTimerHandle } from "../app/services/sse-reconnect";

function createEventsHarness() {
  const connections: Array<{
    url: string;
    callbacks: Parameters<ConnectSse<unknown>>[1];
    signal: AbortSignal;
  }> = [];
  const timers: Array<{ delayMs: number; callback: () => void; cleared: boolean }> = [];
  const requiredListeners = new Set<() => void>();
  const changedListeners = new Set<(authenticated: boolean) => void>();
  const client = createEventsClient({
    connect: (url, callbacks, options) => {
      connections.push({ url, callbacks, signal: options.signal });
      return new Promise<void>(() => {});
    },
    onAuthRequired: (listener) => {
      requiredListeners.add(listener);
      return () => requiredListeners.delete(listener);
    },
    onAuthChanged: (listener) => {
      changedListeners.add(listener);
      return () => changedListeners.delete(listener);
    },
    setTimeoutFn: (callback, delayMs) => {
      const timer = { delayMs, callback, cleared: false };
      timers.push(timer);
      return timer as ReconnectTimerHandle;
    },
    clearTimeoutFn: (handle) => {
      (handle as { cleared: boolean }).cleared = true;
    },
  });

  function fireAuthRequired() {
    for (const listener of requiredListeners) listener();
  }
  function fireAuthChanged(authenticated: boolean) {
    for (const listener of changedListeners) listener(authenticated);
  }
  function latestConnection() {
    const connection = connections.at(-1);
    assert.ok(connection, "expected a connection attempt");
    return connection;
  }
  function pendingTimers() {
    return timers.filter((timer) => !timer.cleared);
  }
  function runNextTimer() {
    const timer = pendingTimers()[0];
    assert.ok(timer, "expected pending timer");
    timer.cleared = true;
    timer.callback();
    return timer;
  }

  return {
    client,
    connections,
    requiredListeners,
    changedListeners,
    fireAuthRequired,
    fireAuthChanged,
    latestConnection,
    pendingTimers,
    runNextTimer,
  };
}

test("shared events connection multiplexes listeners and stops when idle", () => {
  const harness = createEventsHarness();
  const settings: unknown[] = [];
  const folders: unknown[] = [];

  const offSettings = harness.client.subscribeToEvent("settings", (data) => settings.push(data));
  const offFolders = harness.client.subscribeToEvent("folders", (data) => folders.push(data));
  assert.equal(harness.connections.length, 1);
  assert.equal(harness.connections[0].url, "events");

  const { callbacks } = harness.latestConnection();
  callbacks.onOpen?.();
  callbacks.onMessage?.({ event: "settings", data: { a: 1 } });
  callbacks.onMessage?.({ event: "folders", data: [1] });
  callbacks.onMessage?.({ event: "unknown", data: {} });
  assert.deepEqual(settings, [{ a: 1 }]);
  assert.deepEqual(folders, [[1]]);

  offSettings();
  assert.equal(harness.connections[0].signal.aborted, false);
  offFolders();
  assert.equal(harness.connections[0].signal.aborted, true);
  assert.equal(harness.client.connection.getState(), "idle");
});

test("events connection stops retrying on auth failure and restarts after login event", () => {
  const harness = createEventsHarness();
  const off = harness.client.subscribeToEvent("settings", () => {});

  // Simulate the real 401 flow: auth-required event fires while sse handles the error,
  // then the client pauses and ignores the stale close callback.
  const first = harness.latestConnection();
  harness.fireAuthRequired();
  first.callbacks.onError?.(Object.assign(new Error("Unauthorized"), { code: 401 }));
  first.callbacks.onClose?.();
  assert.equal(harness.pendingTimers().length, 0);
  assert.equal(harness.connections.length, 1);
  assert.equal(harness.client.connection.getState(), "paused");

  // New subscriber while paused must not start a retry loop.
  const offSecond = harness.client.subscribeToEvent("folders", () => {});
  assert.equal(harness.connections.length, 1);

  // Login/auth state change resumes with a fresh connection.
  harness.fireAuthChanged(true);
  assert.equal(harness.connections.length, 2);
  assert.notEqual(harness.latestConnection().signal, first.signal);

  // Logout event pauses again.
  harness.fireAuthChanged(false);
  assert.equal(harness.latestConnection().signal.aborted, true);
  assert.equal(harness.client.connection.getState(), "paused");

  off();
  offSecond();
  assert.equal(harness.client.connection.getState(), "idle");
});

test("events connection retries unexpected closes with exponential backoff and ignores stale closes", () => {
  const harness = createEventsHarness();
  const off = harness.client.subscribeToEvent("settings", () => {});

  const first = harness.latestConnection();
  first.callbacks.onClose?.();
  assert.equal(harness.pendingTimers()[0].delayMs, 1000);
  harness.runNextTimer();
  assert.equal(harness.connections.length, 2);

  const second = harness.latestConnection();
  // Stale close from the replaced connection must not schedule another timer.
  first.callbacks.onClose?.();
  assert.equal(harness.pendingTimers().length, 0);

  second.callbacks.onOpen?.();
  second.callbacks.onClose?.();
  // Open reset the backoff attempt counter.
  assert.equal(harness.pendingTimers()[0].delayMs, 1000);
  harness.runNextTimer();
  const third = harness.latestConnection();
  third.callbacks.onClose?.();
  assert.equal(harness.pendingTimers()[0].delayMs, 2000);

  off();
  assert.equal(harness.pendingTimers().length, 0);
});
