package me.rerere.rikkahub.data.telegram

import java.security.MessageDigest

/** Maximum number of recent update_id values retained for replay deduplication. */
internal const val TELEGRAM_RECENT_UPDATE_LIMIT = 128

/**
 * Stable, non-reversible token fingerprint used to bind the persisted poll offset (and the
 * recent update_id dedup ring) to a specific bot token. Never store the plaintext token in
 * this field: the DataStore already has a token key, and a hash is enough to detect changes.
 */
internal fun telegramTokenFingerprint(token: String): String? {
    if (token.isBlank()) return null
    val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
    val hex = CharArray(digest.size * 2)
    val digits = "0123456789abcdef"
    digest.forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xff
        hex[index * 2] = digits[value ushr 4]
        hex[index * 2 + 1] = digits[value and 0x0f]
    }
    return String(hex)
}

/**
 * Pure offset-resume decision. Three cases:
 *  - no current token -> 0 (nothing is usable)
 *  - stored fingerprint missing/blank -> legacy pre-fingerprint data: keep the stored offset
 *    and let the caller bind the current token's fingerprint (upgrade does not lose progress)
 *  - stored fingerprint differs from current token -> 0 (Telegram update_id space is per-bot;
 *    carrying bot A's offset into bot B would make bot B appear dead)
 *  - matching fingerprint -> stored offset (clamped at 0)
 */
internal fun resolveResumedOffset(
    storedOffset: Long,
    storedFingerprint: String?,
    currentToken: String,
): Long {
    val currentFingerprint = telegramTokenFingerprint(currentToken) ?: return 0L
    if (storedFingerprint.isNullOrBlank()) return storedOffset.coerceAtLeast(0L)
    if (storedFingerprint != currentFingerprint) return 0L
    return storedOffset.coerceAtLeast(0L)
}

/** Serialize recent update IDs oldest -> newest, de-duplicated and capped at [limit]. */
internal fun serializeRecentUpdateIds(
    ids: Collection<Long>,
    limit: Int = TELEGRAM_RECENT_UPDATE_LIMIT,
): String {
    if (ids.isEmpty() || limit <= 0) return ""
    val ordered = LinkedHashSet<Long>()
    for (id in ids) {
        ordered.remove(id)
        ordered.add(id)
    }
    return ordered.toList().takeLast(limit).joinToString(",")
}

/** Parse a persisted recent-update-ID ring; malformed fragments are ignored. */
internal fun parseRecentUpdateIds(
    raw: String?,
    limit: Int = TELEGRAM_RECENT_UPDATE_LIMIT,
): List<Long> {
    if (raw.isNullOrBlank() || limit <= 0) return emptyList()
    val ordered = LinkedHashSet<Long>()
    for (part in raw.split(',')) {
        val id = part.trim().toLongOrNull() ?: continue
        ordered.remove(id)
        ordered.add(id)
    }
    return ordered.toList().takeLast(limit)
}

/**
 * Bounded LRU-style ring of recently processed update_id values. `markSeen` returns true only
 * for a new id; a duplicate returns false so the poll loop can skip re-dispatching it.
 */
internal class TelegramUpdateIdDeduper(
    initial: Collection<Long> = emptyList(),
    private val capacity: Int = TELEGRAM_RECENT_UPDATE_LIMIT,
) {
    private val effectiveCapacity = capacity.coerceAtLeast(1)
    private val ids = LinkedHashSet<Long>()

    init {
        for (id in initial) {
            ids.remove(id)
            ids.add(id)
            while (ids.size > effectiveCapacity) ids.remove(ids.first())
        }
    }

    val size: Int get() = ids.size

    fun isSeen(updateId: Long): Boolean = updateId in ids

    /** Returns true iff [updateId] was not present before this call. */
    fun markSeen(updateId: Long): Boolean {
        if (updateId in ids) return false
        ids.add(updateId)
        while (ids.size > effectiveCapacity) ids.remove(ids.first())
        return true
    }

    fun snapshot(): List<Long> = ids.toList()

    fun clear() = ids.clear()
}

/** Pure offset advance for one received update: Telegram update_id is monotonic per bot. */
internal fun advanceTelegramOffset(currentOffset: Long, updateId: Long?): Long {
    if (updateId == null) return currentOffset
    return if (updateId >= currentOffset) updateId + 1 else currentOffset
}
