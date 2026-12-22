import type { SSEEvent } from "./api";

export const SSE_RECONNECT_BASE_DELAY_MS = 1000;
export const SSE_RECONNECT_MAX_DELAY_MS = 30000;
const SSE_RECONNECT_MAX_EXPONENT = 5;

export function computeSseReconnectDelay(
  attempt: number,
  options: { baseDelayMs?: number; maxDelayMs?: number } = {},
): number {
  const base = options.baseDelayMs ?? SSE_RECONNECT_BASE_DELAY_MS;
  const max = options.maxDelayMs ?? SSE_RECONNECT_MAX_DELAY_MS;
  const safeAttempt = Number.isFinite(attempt) ? Math.max(0, Math.floor(attempt)) : 0;
  const exponent = Math.min(safeAttempt, SSE_RECONNECT_MAX_EXPONENT);
  return Math.min(max, Math.round(base * 2 ** exponent));
}

export function isAuthFailureStatus(status: unknown): boolean {
  return status === 401 || status === 403;
}

export function isAuthFailureError(error: unknown): boolean {
  if (typeof error !== "object" || error === null || !("code" in error)) return false;
  return isAuthFailureStatus((error as { code?: unknown }).code);
}

export type SseConnectionState = "idle" | "connecting" | "open" | "reconnecting" | "paused";

export interface ReconnectingSseCallbacks<T> {
  onMessage: (event: SSEEvent<T>) => void;
  onError?: (error: Error) => void;
  onOpen?: (info: { reconnected: boolean }) => void;
  onStateChange?: (state: SseConnectionState) => void;
  onAuthFailure?: (error: Error) => void;
}

export type ConnectSse<T> = (
  url: string,
  callbacks: {
    onMessage: (event: SSEEvent<T>) => void;
    onError?: (error: Error) => void;
    onOpen?: () => void;
    onClose?: () => void;
  },
  options: { signal: AbortSignal },
) => Promise<void>;

export type ReconnectTimerHandle = unknown;

export interface ReconnectingSseOptions<T> extends ReconnectingSseCallbacks<T> {
  url: string;
  connect: ConnectSse<T>;
  baseDelayMs?: number;
  maxDelayMs?: number;
  setTimeoutFn?: (callback: () => void, delayMs: number) => ReconnectTimerHandle;
  clearTimeoutFn?: (handle: ReconnectTimerHandle) => void;
}

const defaultSetTimeout = (callback: () => void, delayMs: number) => setTimeout(callback, delayMs);
const defaultClearTimeout = (handle: ReconnectTimerHandle) =>
  clearTimeout(handle as ReturnType<typeof setTimeout>);

/**
 * Reconnecting SSE connection with exponential backoff, cancellation, and connection
 * generations so callbacks from an older connection can never mutate a newer one.
 *
 * Auth failures (401/403) pause reconnection until `resume()` is called after an explicit
 * authentication state change; retrying a deterministic auth failure only causes storms.
 */
export class ReconnectingSse<T> {
  private readonly options: ReconnectingSseOptions<T>;
  private readonly setTimeoutFn: (callback: () => void, delayMs: number) => ReconnectTimerHandle;
  private readonly clearTimeoutFn: (handle: ReconnectTimerHandle) => void;

  private shouldRun = false;
  private paused = false;
  private running = false;
  private hasConnected = false;
  private attempt = 0;
  private state: SseConnectionState = "idle";
  private generation = 0;
  private controller: AbortController | null = null;
  private timer: ReconnectTimerHandle | null = null;

  constructor(options: ReconnectingSseOptions<T>) {
    this.options = options;
    this.setTimeoutFn = options.setTimeoutFn ?? defaultSetTimeout;
    this.clearTimeoutFn = options.clearTimeoutFn ?? defaultClearTimeout;
  }

  getState(): SseConnectionState {
    return this.state;
  }

  isPaused(): boolean {
    return this.paused;
  }

  start(): void {
    this.shouldRun = true;
    if (this.paused) {
      this.setState("paused");
      return;
    }
    if (this.running || this.timer !== null) return;
    this.connectNow();
  }

  stop(): void {
    this.shouldRun = false;
    this.clearTimer();
    this.abortCurrent();
    this.hasConnected = false;
    this.attempt = 0;
    this.setState("idle");
  }

  pause(): void {
    this.paused = true;
    this.clearTimer();
    this.abortCurrent();
    if (this.shouldRun) {
      this.setState("paused");
    }
  }

  resume(): void {
    this.paused = false;
    this.attempt = 0;
    this.clearTimer();
    if (!this.shouldRun) {
      if (this.state === "paused") this.setState("idle");
      return;
    }
    if (this.running) {
      this.abortCurrent();
    }
    this.connectNow();
  }

  retryNow(): void {
    if (!this.shouldRun || this.paused) return;
    this.clearTimer();
    if (this.running) {
      this.abortCurrent();
    }
    this.connectNow();
  }

  private connectNow(): void {
    if (!this.shouldRun || this.paused || this.running) return;

    this.running = true;
    const generation = ++this.generation;
    const controller = new AbortController();
    this.controller = controller;
    this.setState(this.hasConnected || this.attempt > 0 ? "reconnecting" : "connecting");

    const isCurrent = () =>
      generation === this.generation && this.controller === controller && !this.paused;

    void this.options.connect(
      this.options.url,
      {
        onOpen: () => {
          if (!isCurrent()) return;
          const reconnected = this.hasConnected;
          this.hasConnected = true;
          this.attempt = 0;
          this.setState("open");
          this.options.onOpen?.({ reconnected });
        },
        onMessage: (event) => {
          if (!isCurrent()) return;
          this.options.onMessage(event);
        },
        onError: (error) => {
          if (!isCurrent()) return;
          if (isAuthFailureError(error)) {
            this.paused = true;
            this.clearTimer();
            this.options.onAuthFailure?.(error);
            this.setState("paused");
          }
          this.options.onError?.(error);
        },
        onClose: () => {
          if (generation !== this.generation || this.controller !== controller) return;
          this.running = false;
          this.controller = null;
          if (!this.shouldRun) {
            this.setState("idle");
            return;
          }
          if (this.paused) {
            this.setState("paused");
            return;
          }
          if (controller.signal.aborted) return;
          this.scheduleRetry();
        },
      },
      { signal: controller.signal },
    );
  }

  private scheduleRetry(): void {
    if (!this.shouldRun || this.paused || this.running || this.timer !== null) return;
    const delay = computeSseReconnectDelay(this.attempt, {
      baseDelayMs: this.options.baseDelayMs,
      maxDelayMs: this.options.maxDelayMs,
    });
    this.attempt += 1;
    this.setState("reconnecting");
    this.timer = this.setTimeoutFn(() => {
      this.timer = null;
      this.connectNow();
    }, delay);
  }

  private clearTimer(): void {
    if (this.timer === null) return;
    this.clearTimeoutFn(this.timer);
    this.timer = null;
  }

  private abortCurrent(): void {
    const controller = this.controller;
    this.controller = null;
    this.generation += 1;
    this.running = false;
    controller?.abort();
  }

  private setState(next: SseConnectionState): void {
    if (this.state === next) return;
    this.state = next;
    this.options.onStateChange?.(next);
  }
}
