package me.rerere.rikkahub.ui.components.rikkaui

import java.util.IdentityHashMap

/**
 * Total ordering shared by RikkaUI tables and expression sorting.
 *
 * Values are partitioned by a fixed type rank:
 *
 *     null < Boolean < Number < String < List < Map < other
 *
 * so two values of different types never switch between numeric and lexical
 * comparison depending on the pair being compared. Within a rank:
 * - Booleans order `false < true`.
 * - Numbers compare as [Double]; `-0.0 == 0.0`, infinities order naturally,
 *   and `NaN` sorts after every other number while comparing equal to itself.
 * - Strings use [String.compareTo] and are never parsed as numbers.
 * - Lists compare lexicographically; maps compare deterministically by
 *   canonical key then value. Collections are bounded by depth and item count
 *   and detect cycles, so comparison is always finite and side-effect free.
 * - Other values compare by stable type name; equal keys preserve input order.
 *
 * [compare] is deterministic, transitive, anti-symmetric, normalizes results
 * to `-1/0/1`, and does not throw for values produced by the RikkaUI data
 * bridge, state, or expression evaluator. Sort helpers catch runtime failures
 * from selectors/comparators and fall back to the original order so neither
 * Compose composition nor expression evaluation can crash.
 */
internal object RikkaUiOrdering {
    private const val RANK_NULL = 0
    private const val RANK_BOOLEAN = 1
    private const val RANK_NUMBER = 2
    private const val RANK_STRING = 3
    private const val RANK_LIST = 4
    private const val RANK_MAP = 5
    private const val RANK_OTHER = 6

    private const val MAX_CANONICAL_DEPTH = 24
    private const val MAX_CANONICAL_ITEMS = 256

    private data class SortKey(
        val rank: Int,
        val boolean: Boolean = false,
        val number: Double = 0.0,
        val nan: Boolean = false,
        val text: String = "",
    )

    private data class IndexedKey<T>(
        val key: SortKey,
        val index: Int,
        val item: T,
    )

    fun compare(a: Any?, b: Any?): Int = compareKeys(keyOf(a), keyOf(b))

    /**
     * Stable sort by [selector]. Equal keys keep their original order for both
     * ascending and descending sorts; descending reverses only the primary key
     * comparison, never the stability tie-breaker. Returns a copy of [items] if
     * the selector or sorting fails.
     */
    fun <T> sortedByKey(
        items: List<T>,
        descending: Boolean = false,
        selector: (T) -> Any?,
    ): List<T> {
        if (items.size < 2) return items.toList()
        return try {
            items.mapIndexed { index, item -> IndexedKey(keyOf(selector(item)), index, item) }
                .sortedWith { a, b ->
                    val primary = compareKeys(a.key, b.key)
                    val ordered = if (descending) -primary else primary
                    if (ordered != 0) ordered else a.index.compareTo(b.index)
                }
                .map { it.item }
        } catch (_: RuntimeException) {
            items.toList()
        }
    }

    /**
     * Sorts with an arbitrary [comparator], normalizes its results to `-1/0/1`,
     * and validates local monotonicity and anti-symmetry. If the comparator
     * throws or breaks the ordering contract, returns a copy of [items] in its
     * original order instead of letting TimSort fail.
     */
    fun <T> sortedWithSafely(
        items: List<T>,
        comparator: (T, T) -> Int,
    ): List<T> {
        if (items.size < 2) return items.toList()
        return try {
            val sorted = items.sortedWith { a, b -> normalize(comparator(a, b)) }
            var valid = true
            for (i in sorted.indices) {
                if (normalize(comparator(sorted[i], sorted[i])) != 0) {
                    valid = false
                    break
                }
                if (i + 1 < sorted.size) {
                    val forward = normalize(comparator(sorted[i], sorted[i + 1]))
                    val backward = normalize(comparator(sorted[i + 1], sorted[i]))
                    if (forward > 0 || backward < 0) {
                        valid = false
                        break
                    }
                }
            }
            if (valid) sorted else items.toList()
        } catch (_: RuntimeException) {
            items.toList()
        }
    }

    private fun keyOf(value: Any?): SortKey = when (value) {
        null -> SortKey(RANK_NULL)
        is Boolean -> SortKey(RANK_BOOLEAN, boolean = value)
        is Number -> {
            val d = safeDouble(value)
            if (d.isNaN()) SortKey(RANK_NUMBER, nan = true)
            else SortKey(RANK_NUMBER, number = if (d == 0.0) 0.0 else d)
        }
        is String -> SortKey(RANK_STRING, text = value)
        is List<*> -> SortKey(RANK_LIST, text = canonical(value))
        is Map<*, *> -> SortKey(RANK_MAP, text = canonical(value))
        else -> SortKey(RANK_OTHER, text = otherTypeName(value))
    }

    private fun compareKeys(a: SortKey, b: SortKey): Int {
        if (a.rank != b.rank) return normalize(a.rank - b.rank)
        return when (a.rank) {
            RANK_BOOLEAN -> normalize(a.boolean.compareTo(b.boolean))
            RANK_NUMBER -> when {
                a.nan && b.nan -> 0
                a.nan -> 1
                b.nan -> -1
                else -> normalize(a.number.compareTo(b.number))
            }
            RANK_STRING, RANK_LIST, RANK_MAP, RANK_OTHER -> normalize(a.text.compareTo(b.text))
            else -> 0
        }
    }

    private fun normalize(raw: Int): Int = when {
        raw < 0 -> -1
        raw > 0 -> 1
        else -> 0
    }

    private fun safeDouble(value: Number): Double = try {
        value.toDouble()
    } catch (_: RuntimeException) {
        Double.NaN
    }

    private fun otherTypeName(value: Any): String =
        value::class.qualifiedName ?: value::class.simpleName ?: "object"

    private fun canonical(value: Any?): String {
        val sb = StringBuilder()
        appendCanonical(sb, value, depth = 0, active = IdentityHashMap())
        return sb.toString()
    }

    private fun token(value: Any?, depth: Int, active: IdentityHashMap<Any, Boolean>): String {
        val sb = StringBuilder()
        appendCanonical(sb, value, depth, active)
        return sb.toString()
    }

    private fun appendCanonical(
        sb: StringBuilder,
        value: Any?,
        depth: Int,
        active: IdentityHashMap<Any, Boolean>,
    ) {
        when (value) {
            null -> sb.append('z')
            is Boolean -> sb.append(if (value) "b1" else "b0")
            is Number -> appendNumberToken(sb, value)
            is String -> appendStringToken(sb, value)
            is List<*> -> appendListToken(sb, value, depth, active)
            is Map<*, *> -> appendMapToken(sb, value, depth, active)
            else -> appendStringToken(sb, otherTypeName(value))
        }
    }

    private fun appendNumberToken(sb: StringBuilder, value: Number) {
        val d = safeDouble(value)
        when {
            d.isNaN() -> sb.append("nNaN")
            d == 0.0 -> sb.append("n0")
            d == Double.POSITIVE_INFINITY -> sb.append("nInf")
            d == Double.NEGATIVE_INFINITY -> sb.append("n-Inf")
            else -> sb.append('n').append(d.toString())
        }
    }

    private fun appendStringToken(sb: StringBuilder, value: String) {
        sb.append('s').append(value.length).append(':').append(value)
    }

    private fun appendListToken(
        sb: StringBuilder,
        list: List<*>,
        depth: Int,
        active: IdentityHashMap<Any, Boolean>,
    ) {
        if (depth >= MAX_CANONICAL_DEPTH) {
            sb.append("l...")
            return
        }
        if (active.containsKey(list)) {
            sb.append("l<cycle>")
            return
        }
        active[list] = true
        try {
            val limit = minOf(list.size, MAX_CANONICAL_ITEMS)
            sb.append('l').append(list.size).append('[')
            var index = 0
            val iterator = list.iterator()
            while (index < limit && iterator.hasNext()) {
                if (index > 0) sb.append(',')
                appendCanonical(sb, iterator.next(), depth + 1, active)
                index++
            }
            if (list.size > limit) sb.append(",….${list.size - limit}")
            sb.append(']')
        } finally {
            active.remove(list)
        }
    }

    private fun appendMapToken(
        sb: StringBuilder,
        map: Map<*, *>,
        depth: Int,
        active: IdentityHashMap<Any, Boolean>,
    ) {
        if (depth >= MAX_CANONICAL_DEPTH) {
            sb.append("m...")
            return
        }
        if (active.containsKey(map)) {
            sb.append("m<cycle>")
            return
        }
        active[map] = true
        try {
            val limit = minOf(map.size, MAX_CANONICAL_ITEMS)
            val entries = ArrayList<Pair<String, String>>(limit)
            val iterator = map.entries.iterator()
            while (entries.size < limit && iterator.hasNext()) {
                val entry = iterator.next()
                val keyToken = token(entry.key, depth + 1, active)
                val valueToken = token(entry.value, depth + 1, active)
                entries.add(keyToken to valueToken)
            }
            entries.sortWith { a, b ->
                val byKey = a.first.compareTo(b.first)
                if (byKey != 0) byKey else a.second.compareTo(b.second)
            }
            sb.append('m').append(map.size).append('{')
            entries.forEachIndexed { index, (keyToken, valueToken) ->
                if (index > 0) sb.append(',')
                sb.append(keyToken).append('=').append(valueToken)
            }
            if (map.size > limit) sb.append(",….${map.size - limit}")
            sb.append('}')
        } finally {
            active.remove(map)
        }
    }
}
