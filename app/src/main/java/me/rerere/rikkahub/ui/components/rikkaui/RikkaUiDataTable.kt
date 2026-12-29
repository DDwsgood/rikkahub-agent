package me.rerere.rikkahub.ui.components.rikkaui

/**
 * Pure, JVM-testable data/window policy for declarative `<DataTable>`.
 *
 * The Compose `DataTable` uses a two-pass `SubcomposeLayout` for every visible row and column,
 * so rendering the whole dataset from a query (up to [RikkaUiDataBridge]'s 2,000-row query cap)
 * or a literal expression array (up to 10,000 items) would compose all rows on the chat
 * `LazyColumn`'s single item and can stall the main thread. This policy keeps the full sorted
 * dataset available for CSV export while bounding the rows/columns handed to Compose:
 * - at most [PAGE_SIZE] rows on the first frame, with cumulative "show more" pages;
 * - at most [MAX_ROWS] rendered rows and [MAX_COLUMNS] rendered columns for the entire lifetime
 *   of the table (matching the static `RikkaUiChecker` hard limits);
 * - full rows/columns remain available for export.
 *
 * Query results are still bounded by `RikkaUiDataBridge`'s `MAX_QUERY_ROWS` and expression
 * arrays by `RikkaUiExpr`'s `MAX_ARRAY`; this policy only bounds rendering/composition cost and
 * never mutates or truncates the caller's sorted data used for export.
 */
internal object RikkaUiDataTablePolicy {
    const val MAX_ROWS = 500
    const val MAX_COLUMNS = 20
    const val PAGE_SIZE = 100

    data class Column(
        val key: String,
        val label: String,
        val format: RikkaUiExpr.PureArrow? = null,
        val color: Any? = null,
    )

    data class Window(
        val rows: List<Map<*, *>>,
        val columns: List<Column>,
        val totalRows: Int,
        val rowLimit: Int,
        val totalColumns: Int,
        val hasMoreRows: Boolean,
        val remainingRows: Int,
        val rowsCapped: Boolean,
        val columnsCapped: Boolean,
    )

    fun parseRows(data: Any?): List<Map<*, *>> =
        (data as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()

    /**
     * Mirrors the original renderer behavior: an explicit list (even an empty one) wins over
     * inferring columns from the first row; non-list values fall back to the first row's keys.
     * Invalid entries are ignored rather than crashing, matching the old `mapNotNull` parsing.
     */
    fun parseColumns(rawRows: List<Map<*, *>>, columns: Any?): List<Column> {
        val explicit = (columns as? List<*>)?.mapNotNull { c ->
            when (c) {
                is String -> Column(c, c)
                is Map<*, *> -> {
                    val key = c["key"]?.toString() ?: return@mapNotNull null
                    val fmt = c["format"] as? RikkaUiExpr.PureArrow
                    val col = c["color"]?.takeIf { it is RikkaUiExpr.PureArrow || it is String }
                    Column(key, c["label"]?.toString() ?: key, format = fmt, color = col)
                }
                else -> null
            }
        }
        if (explicit != null) return explicit
        return rawRows.firstOrNull()?.keys?.map { Column(it.toString(), it.toString()) }.orEmpty()
    }

    fun sortRows(
        rows: List<Map<*, *>>,
        key: String?,
        descending: Boolean,
    ): List<Map<*, *>> {
        val sortKey = key ?: return rows
        return RikkaUiOrdering.sortedByKey(rows, descending = descending) { it[sortKey] }
    }

    fun exportColumns(columns: List<Column>): List<Pair<String, String>> =
        columns.map { it.key to it.label }

    /**
     * Auto-detects numeric columns where at least one non-null value exists and every non-null
     * value is a finite [Number], so headers and cells can be right-aligned with tabular numerals.
     */
    fun detectNumericColumns(
        rows: List<Map<*, *>>,
        columns: List<Column>,
    ): Set<String> {
        if (rows.isEmpty()) return emptySet()
        val numeric = linkedSetOf<String>()
        for (col in columns) {
            var nonNullCount = 0
            var allFiniteNumbers = true
            for (row in rows) {
                val v = row[col.key] ?: continue
                nonNullCount++
                if (v !is Number || !v.toDouble().isFinite()) {
                    allFiniteNumbers = false
                    break
                }
            }
            if (nonNullCount > 0 && allFiniteNumbers) {
                numeric.add(col.key)
            }
        }
        return numeric
    }

    fun formattedCellText(row: Map<*, *>, column: Column): String? {
        val fmt = column.format ?: return null
        return try {
            val res = RikkaUiExpr.withFreshStepBudget { fmt.call(listOf(row[column.key], row)) }
            RikkaUiExpr.displayValue(res)
        } catch (_: Throwable) {
            null
        }
    }

    fun cellText(row: Map<*, *>, key: String): String =
        RikkaUiExpr.displayValue(row[key]) ?: row[key]?.toString().orEmpty()

    fun cellText(row: Map<*, *>, column: Column): String =
        formattedCellText(row, column) ?: cellText(row, column.key)

    fun cellColorToken(row: Map<*, *>, column: Column): String? {
        val c = column.color ?: return null
        if (c is String) return c.takeIf { it.isNotBlank() }
        if (c is RikkaUiExpr.PureArrow) {
            return try {
                val res = RikkaUiExpr.withFreshStepBudget { c.call(listOf(row[column.key], row)) }
                res?.toString()?.takeIf { it.isNotBlank() }
            } catch (_: Throwable) {
                null
            }
        }
        return null
    }

    fun rowLimit(totalRows: Int): Int = totalRows.coerceIn(0, MAX_ROWS)

    fun window(
        sortedRows: List<Map<*, *>>,
        columns: List<Column>,
        visibleCount: Int,
    ): Window {
        val totalRows = sortedRows.size
        val limit = rowLimit(totalRows)
        val visible = visibleCount.coerceIn(0, limit)
        val displayColumns = columns.take(MAX_COLUMNS)
        return Window(
            rows = sortedRows.take(visible),
            columns = displayColumns,
            totalRows = totalRows,
            rowLimit = limit,
            totalColumns = columns.size,
            hasMoreRows = visible < limit,
            remainingRows = (limit - visible).coerceAtLeast(0),
            rowsCapped = totalRows > MAX_ROWS,
            columnsCapped = columns.size > MAX_COLUMNS,
        )
    }

    fun nextVisibleCount(current: Int, totalRows: Int, pageSize: Int = PAGE_SIZE): Int {
        val limit = rowLimit(totalRows)
        val step = pageSize.coerceAtLeast(1)
        val cur = current.coerceIn(0, limit)
        if (cur >= limit) return limit
        return if (cur > Int.MAX_VALUE - step) limit else minOf(limit, cur + step)
    }
}
