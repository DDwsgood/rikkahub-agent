import test from "node:test";
import assert from "node:assert/strict";

import {
  ApiError,
  executeLogoutRequest,
  logoutWebSession,
  notifyWebAuthChanged,
  onWebAuthChanged,
  setWebAuthToken,
  shouldInvalidateStoredTokenForAuthFailure,
} from "../app/services/api";

const WEB_AUTH_STORAGE_KEY = "rikkahub:web-auth";

function installFakeBrowser() {
  const storage = new Map<string, string>();
  const target = new EventTarget();
  const fakeWindow = {
    localStorage: {
      getItem: (key: string) => storage.get(key) ?? null,
      setItem: (key: string, value: string) => storage.set(key, value),
      removeItem: (key: string) => storage.delete(key),
    },
    addEventListener: target.addEventListener.bind(target),
    removeEventListener: target.removeEventListener.bind(target),
    dispatchEvent: target.dispatchEvent.bind(target),
  };
  const originalWindow = (globalThis as { window?: unknown }).window;
  (globalThis as { window?: unknown }).window = fakeWindow;
  return {
    storage,
    restore: () => {
      if (originalWindow === undefined) {
        delete (globalThis as { window?: unknown }).window;
      } else {
        (globalThis as { window?: unknown }).window = originalWindow;
      }
    },
  };
}

test("executeLogoutRequest always invokes the server logout call and reports errors", async () => {
  let calls = 0;
  const ok = await executeLogoutRequest(async () => {
    calls += 1;
  });
  assert.equal(ok, true);
  assert.equal(calls, 1);

  const unauthorized = await executeLogoutRequest(async () => {
    calls += 1;
    throw new ApiError("Unauthorized", 401);
  });
  assert.equal(unauthorized, true);
  assert.equal(calls, 2);

  const serverError = await executeLogoutRequest(async () => {
    calls += 1;
    throw new ApiError("Server error", 500);
  });
  assert.equal(serverError, false);
  assert.equal(calls, 3);
});

test("logoutWebSession calls the server even when no or expired local token exists", async () => {
  const browser = installFakeBrowser();
  try {
    const changes: boolean[] = [];
    const unsubscribe = onWebAuthChanged((authenticated) => changes.push(authenticated));
    try {
      // No local token (cookie-only session): must still POST logout and clear state.
      let calls = 0;
      const cleared = await logoutWebSession(async () => {
        calls += 1;
      });
      assert.equal(cleared, true);
      assert.equal(calls, 1);
      assert.equal(browser.storage.has(WEB_AUTH_STORAGE_KEY), false);
      assert.deepEqual(changes, [false]);

      // Expired local token is present before logout: server logout still attempted, token cleared.
      browser.storage.set(
        WEB_AUTH_STORAGE_KEY,
        JSON.stringify({ token: "expired", expiresAt: Date.now() - 10_000 }),
      );
      calls = 0;
      const result = await logoutWebSession(async () => {
        calls += 1;
      });
      assert.equal(result, true);
      assert.equal(calls, 1);
      assert.equal(browser.storage.has(WEB_AUTH_STORAGE_KEY), false);
      assert.deepEqual(changes, [false, false]);

      // Unreachable/failing server still clears local state and notifies SSE pause.
      browser.storage.set(
        WEB_AUTH_STORAGE_KEY,
        JSON.stringify({ token: "valid", expiresAt: Date.now() + 60_000 }),
      );
      const failed = await logoutWebSession(async () => {
        throw new ApiError("Server error", 500);
      });
      assert.equal(failed, false);
      assert.equal(browser.storage.has(WEB_AUTH_STORAGE_KEY), false);
      assert.deepEqual(changes, [false, false, false]);
    } finally {
      unsubscribe();
    }
  } finally {
    browser.restore();
  }
});

test("stale 401 responses cannot clear a newer token stored after login", () => {
  assert.equal(shouldInvalidateStoredTokenForAuthFailure(null, null), true);
  assert.equal(shouldInvalidateStoredTokenForAuthFailure(null, "old-token"), true);
  assert.equal(shouldInvalidateStoredTokenForAuthFailure("current", "current"), true);
  assert.equal(shouldInvalidateStoredTokenForAuthFailure("current", "old-token"), false);
  assert.equal(shouldInvalidateStoredTokenForAuthFailure("current", null), false);
});

test("auth token changes emit auth-change events for SSE reconnection", () => {
  const browser = installFakeBrowser();
  try {
    const changes: boolean[] = [];
    const unsubscribe = onWebAuthChanged((authenticated) => changes.push(authenticated));
    try {
      setWebAuthToken("token-123", Date.now() + 60_000);
      assert.equal(browser.storage.has(WEB_AUTH_STORAGE_KEY), true);
      notifyWebAuthChanged(false);
      unsubscribe();
      notifyWebAuthChanged(true);
      assert.deepEqual(changes, [true, false]);
    } finally {
      unsubscribe();
    }
  } finally {
    browser.restore();
  }
});
