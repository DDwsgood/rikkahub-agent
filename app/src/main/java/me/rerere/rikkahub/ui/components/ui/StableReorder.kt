package me.rerere.rikkahub.ui.components.ui

/**
 * Moves the item identified by [movedId] to [toIndex] in [list].
 *
 * Callers must pass the latest settings snapshot from inside a transform so concurrent
 * additions/deletions are preserved instead of being overwritten by a stale list. Missing ids
 * and no-op moves return the original list instance; out-of-range indices clamp safely.
 */
fun <T, K> moveItemById(
    list: List<T>,
    movedId: K,
    toIndex: Int,
    key: (T) -> K,
): List<T> {
    if (list.isEmpty()) return list
    val from = list.indexOfFirst { key(it) == movedId }
    if (from < 0) return list
    val target = toIndex.coerceIn(0, list.lastIndex)
    if (target == from) return list
    val mutable = list.toMutableList()
    val item = mutable.removeAt(from)
    mutable.add(target.coerceIn(0, mutable.size), item)
    return mutable
}
