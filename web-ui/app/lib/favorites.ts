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
