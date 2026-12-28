/** Favorite model IDs are an ordered unique set shared with the mobile app. */
export function normalizeFavoriteModelIds(
  ids: readonly string[] | null | undefined,
): string[] {
  return Array.from(new Set(ids ?? []));
}

export function toggleFavoriteModelId(
  ids: readonly string[] | null | undefined,
  modelId: string,
): string[] {
  const current = normalizeFavoriteModelIds(ids);
  return current.includes(modelId)
    ? current.filter((id) => id !== modelId)
    : [...current, modelId];
}

export function applyFavoriteModelIds<T extends { favoriteModels: string[] }>(
  settings: T,
  ids: readonly string[] | null | undefined,
): T {
  return { ...settings, favoriteModels: normalizeFavoriteModelIds(ids) } as T;
}

/**
 * Sequence guard for favorite toggle requests. Only the response of the most recently started
 * request may update the settings store, so an out-of-order older response cannot overwrite a
 * newer toggle result.
 */
export class FavoriteRequestGuard {
  private latestRequestId = 0;

  begin(): number {
    this.latestRequestId += 1;
    return this.latestRequestId;
  }

  isLatest(requestId: number): boolean {
    return requestId === this.latestRequestId;
  }
}

/** Merge a server-acknowledged list (or optimistic fallback) while preserving other settings. */
export function mergeFavoriteResponse<T extends { favoriteModels: string[] }>(
  settings: T,
  responseFavoriteModels: readonly string[] | null | undefined,
  fallbackFavoriteModels: readonly string[] | null | undefined,
): T {
  return applyFavoriteModelIds(settings, responseFavoriteModels ?? fallbackFavoriteModels);
}
