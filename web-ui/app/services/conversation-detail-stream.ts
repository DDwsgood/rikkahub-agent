export interface SnapshotRequestToken {
  requestId: number;
  streamRevision: number;
}

export interface SnapshotRequestTracker {
  beginRequest(): SnapshotRequestToken;
  markStreamUpdate(): void;
  shouldApply(token: SnapshotRequestToken): boolean;
  invalidate(): void;
}

/**
 * Guards the conversation detail GET snapshot against races with the live SSE stream:
 * a GET response is applied only if it is still the latest request and no stream update
 * (snapshot/node_update) has been applied since the request started.
 */
export function createSnapshotRequestTracker(): SnapshotRequestTracker {
  let requestId = 0;
  let streamRevision = 0;
  let invalidated = false;

  return {
    beginRequest() {
      requestId += 1;
      return { requestId, streamRevision };
    },
    markStreamUpdate() {
      streamRevision += 1;
    },
    shouldApply(token) {
      return (
        !invalidated && token.requestId === requestId && token.streamRevision === streamRevision
      );
    },
    invalidate() {
      invalidated = true;
      requestId += 1;
    },
  };
}
