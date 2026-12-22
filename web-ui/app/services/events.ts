import {
  onWebAuthChanged,
  onWebAuthRequired,
  sse,
  type SSEEvent,
} from "~/services/api";
import {
  ReconnectingSse,
  type ConnectSse,
  type ReconnectTimerHandle,
} from "./sse-reconnect";

/**
 * Multiplexed SSE client for `/api/events`.
 *
 * A single shared connection carries several event types (settings, conversation list
 * invalidation, ...). Consumers subscribe by event name; the connection is opened on the
 * first subscriber, reused by all, reconnected with exponential backoff on drop, paused on
 * auth failures until a new login/auth change, and closed when nobody listens.
 *
 * @see app/src/main/java/me/rerere/rikkahub/web/routes/EventsRoutes.kt
 */

export const EVENT_SETTINGS = "settings";
export const EVENT_CONVERSATION_LIST_INVALIDATE = "conversation_list_invalidate";
export const EVENT_FOLDERS = "folders";

type EventListener = (data: unknown) => void;

export interface EventsClientDeps {
  connect: ConnectSse<unknown>;
  onAuthRequired?: (listener: () => void) => () => void;
  onAuthChanged?: (listener: (authenticated: boolean) => void) => () => void;
  setTimeoutFn?: (callback: () => void, delayMs: number) => ReconnectTimerHandle;
  clearTimeoutFn?: (handle: ReconnectTimerHandle) => void;
}

export function createEventsClient(deps: EventsClientDeps) {
  const listeners = new Map<string, Set<EventListener>>();

  const connection = new ReconnectingSse<unknown>({
    url: "events",
    connect: deps.connect,
    onMessage: ({ event, data }: SSEEvent<unknown>) => dispatch(event, data),
    onError: (error) => {
      console.error("Events SSE error:", error);
    },
    setTimeoutFn: deps.setTimeoutFn,
    clearTimeoutFn: deps.clearTimeoutFn,
  });

  function hasListeners(): boolean {
    for (const set of listeners.values()) {
      if (set.size > 0) return true;
    }
    return false;
  }

  function dispatch(event: string, data: unknown) {
    const set = listeners.get(event);
    if (!set) return;
    for (const listener of set) {
      try {
        listener(data);
      } catch (error) {
        console.error(`Events listener for "${event}" failed:`, error);
      }
    }
  }

  function stopIfIdle() {
    if (hasListeners()) return;
    connection.stop();
  }

  const disposeAuthRequired = deps.onAuthRequired?.(() => {
    connection.pause();
  });
  const disposeAuthChanged = deps.onAuthChanged?.((authenticated) => {
    if (authenticated) {
      connection.resume();
    } else {
      connection.pause();
    }
  });

  /**
   * Subscribe to a single event type on the shared `/api/events` connection.
   * Returns an unsubscribe function.
   */
  function subscribeToEvent<T>(eventType: string, listener: (data: T) => void): () => void {
    let set = listeners.get(eventType);
    if (!set) {
      set = new Set();
      listeners.set(eventType, set);
    }
    const wrapped = listener as EventListener;
    set.add(wrapped);
    connection.start();

    return () => {
      set.delete(wrapped);
      stopIfIdle();
    };
  }

  function dispose() {
    disposeAuthRequired?.();
    disposeAuthChanged?.();
    connection.stop();
    listeners.clear();
  }

  return { subscribeToEvent, dispose, connection };
}

const defaultEventsClient = createEventsClient({
  connect: (url, callbacks, options) => sse<unknown>(url, callbacks, options),
  onAuthRequired: onWebAuthRequired,
  onAuthChanged: onWebAuthChanged,
});

/**
 * Subscribe to a single event type on the shared `/api/events` connection.
 * Returns an unsubscribe function.
 */
export const subscribeToEvent = defaultEventsClient.subscribeToEvent;
