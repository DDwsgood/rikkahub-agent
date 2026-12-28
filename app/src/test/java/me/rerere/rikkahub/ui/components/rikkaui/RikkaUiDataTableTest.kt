package me.rerere.rikkahub.ui.components.rikkaui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RikkaUiDataTableTest {
    private fun rows(count: Int): List<Map<*, *>> =
        (0 until count).map { index ->
            mapOf<Any?, Any?>("id" to index.toDouble(), "name" to "row-$index")
        }

    private fun columns(vararg keys: String): List<RikkaUiDataTablePolicy.Column> =
        keys.map { RikkaUiDataTablePolicy.Column(it, it) }

    private fun dataTableRows(count: Int, key: String = "a"): String =
        (0 until count).joinToString(separator = ",") { "{${key}:${it + 1}}" }

    private fun dataTableColumns(count: Int): String =
        (1..count).joinToString(separator = ",", prefix = "[", postfix = "]") { "\"c$it\"" }

    @Test
    fun `parse rows filters non objects and columns prefer explicit list over first row inference`() {
        assertEquals(emptyList<Map<*, *>>(), RikkaUiDataTablePolicy.parseRows(null))
        assertEquals(emptyList<Map<*, *>>(), RikkaUiDataTablePolicy.parseRows("not-a-list"))

        val mixed = listOf<Any?>(
            mapOf("a" to 1.0, "b" to "x"),
            null,
            42,
            "text",
            mapOf("a" to 2.0, "b" to "y"),
        )
        val parsed = RikkaUiDataTablePolicy.parseRows(mixed)
        assertEquals(2, parsed.size)
        assertEquals(1.0, parsed[0]["a"] as Double, 0.0)
        assertEquals(2.0, parsed[1]["a"] as Double, 0.0)
        assertEquals("1", RikkaUiDataTablePolicy.cellText(parsed[0], "a"))
        assertEquals("x", RikkaUiDataTablePolicy.cellText(parsed[0], "b"))
        assertEquals("", RikkaUiDataTablePolicy.cellText(parsed[0], "missing"))

        val explicit = RikkaUiDataTablePolicy.parseColumns(
            parsed,
            listOf(
                "a",
                mapOf("key" to "b", "label" to "B"),
                mapOf("label" to "missing-key"),
                42,
            ),
        )
        assertEquals(
            listOf(
                RikkaUiDataTablePolicy.Column("a", "a"),
                RikkaUiDataTablePolicy.Column("b", "B"),
            ),
            explicit,
        )
        val inferred = RikkaUiDataTablePolicy.parseColumns(parsed, null)
        assertEquals(
            listOf(
                RikkaUiDataTablePolicy.Column("a", "a"),
                RikkaUiDataTablePolicy.Column("b", "b"),
            ),
            inferred,
        )
        assertEquals(
            inferred,
            RikkaUiDataTablePolicy.parseColumns(parsed, mapOf("key" to "ignored")),
        )
        assertTrue(RikkaUiDataTablePolicy.parseColumns(parsed, emptyList<Any>()).isEmpty())
        assertTrue(RikkaUiDataTablePolicy.parseColumns(emptyList(), null).isEmpty())
    }

    @Test
    fun `window paginates sorted rows and show more advances by page up to total`() {
        val cols = columns("id", "name")
        val raw = rows(250)
        val sorted = RikkaUiDataTablePolicy.sortRows(raw, "id", descending = true)
        assertEquals(250, sorted.size)
        assertEquals(249.0, sorted.first()["id"] as Double, 0.0)

        val first = RikkaUiDataTablePolicy.window(sorted, cols, RikkaUiDataTablePolicy.PAGE_SIZE)
        assertEquals(100, first.rows.size)
        assertEquals(250, first.totalRows)
        assertEquals(250, first.rowLimit)
        assertEquals(249.0, first.rows.first()["id"] as Double, 0.0)
        assertEquals(150.0, first.rows.last()["id"] as Double, 0.0)
        assertTrue(first.hasMoreRows)
        assertEquals(150, first.remainingRows)
        assertFalse(first.rowsCapped)
        assertFalse(first.columnsCapped)
        assertEquals(2, first.totalColumns)

        val next = RikkaUiDataTablePolicy.nextVisibleCount(RikkaUiDataTablePolicy.PAGE_SIZE, 250)
        assertEquals(200, next)
        val second = RikkaUiDataTablePolicy.window(sorted, cols, next)
        assertEquals(200, second.rows.size)
        assertTrue(second.hasMoreRows)
        assertEquals(50, second.remainingRows)

        val lastCount = RikkaUiDataTablePolicy.nextVisibleCount(200, 250)
        assertEquals(250, lastCount)
        val all = RikkaUiDataTablePolicy.window(sorted, cols, lastCount)
        assertEquals(250, all.rows.size)
        assertFalse(all.hasMoreRows)
        assertEquals(0, all.remainingRows)
        assertEquals(sorted, all.rows)
        assertEquals(250, sorted.size)

        val boundary = RikkaUiDataTablePolicy.window(rows(100), cols, 100)
        assertEquals(100, boundary.rows.size)
        assertFalse(boundary.hasMoreRows)
        assertEquals(0, boundary.remainingRows)

        val overByOne = RikkaUiDataTablePolicy.window(rows(101), cols, 100)
        assertTrue(overByOne.hasMoreRows)
        assertEquals(1, overByOne.remainingRows)
        assertEquals(101, RikkaUiDataTablePolicy.nextVisibleCount(100, 101))
        assertEquals(100, RikkaUiDataTablePolicy.nextVisibleCount(100, 100))
    }

    @Test
    fun `sorting runs before pagination and csv export keeps the complete sorted dataset`() {
        val cols = listOf(
            RikkaUiDataTablePolicy.Column("id", "ID"),
            RikkaUiDataTablePolicy.Column("name", "Name"),
        )
        val raw = (0 until 250).map { index ->
            mapOf<Any?, Any?>("id" to index.toDouble(), "name" to "row-$index")
        }
        val sorted = RikkaUiDataTablePolicy.sortRows(raw, "id", descending = true)
        val page = RikkaUiDataTablePolicy.window(sorted, cols, 100)
        assertEquals(100, page.rows.size)
        assertEquals(249.0, page.rows.first()["id"] as Double, 0.0)
        assertEquals(150.0, page.rows.last()["id"] as Double, 0.0)
        assertFalse(page.rows.any { it["id"] == 0.0 })

        val csv = RikkaUiDataBridge.toCsv(sorted, RikkaUiDataTablePolicy.exportColumns(cols))
        assertTrue(csv.startsWith("\uFEFF"))
        val lines = csv.removePrefix("\uFEFF").trimEnd().lines()
        assertEquals(251, lines.size)
        assertEquals("ID,Name", lines.first())
        assertEquals("249,row-249", lines[1])
        assertEquals("0,row-0", lines.last())

        assertEquals(raw, RikkaUiDataTablePolicy.sortRows(raw, null, descending = true))
    }

    @Test
    fun `runtime caps rendered rows and columns while export keeps all data`() {
        val cols = (0 until 25).map { RikkaUiDataTablePolicy.Column("c$it", "C$it") }
        val raw = (0 until 600).map { index ->
            mapOf<Any?, Any?>("c0" to index.toDouble(), "c24" to "tail-$index")
        }
        val sorted = RikkaUiDataTablePolicy.sortRows(raw, "c0", descending = false)

        val first = RikkaUiDataTablePolicy.window(sorted, cols, RikkaUiDataTablePolicy.PAGE_SIZE)
        assertEquals(100, first.rows.size)
        assertEquals(600, first.totalRows)
        assertEquals(RikkaUiDataTablePolicy.MAX_ROWS, first.rowLimit)
        assertEquals(RikkaUiDataTablePolicy.MAX_COLUMNS, first.columns.size)
        assertEquals(25, first.totalColumns)
        assertTrue(first.rowsCapped)
        assertTrue(first.columnsCapped)
        assertTrue(first.hasMoreRows)
        assertEquals(400, first.remainingRows)

        assertEquals(500, RikkaUiDataTablePolicy.nextVisibleCount(450, 600))
        assertEquals(500, RikkaUiDataTablePolicy.nextVisibleCount(500, 600))
        val capped = RikkaUiDataTablePolicy.window(sorted, cols, 9_999)
        assertEquals(RikkaUiDataTablePolicy.MAX_ROWS, capped.rows.size)
        assertEquals(RikkaUiDataTablePolicy.MAX_COLUMNS, capped.columns.size)
        assertFalse(capped.hasMoreRows)
        assertEquals(0, capped.remainingRows)

        val exportCols = RikkaUiDataTablePolicy.exportColumns(cols)
        assertEquals(25, exportCols.size)
        val csv = RikkaUiDataBridge.toCsv(sorted, exportCols)
        val lines = csv.removePrefix("\uFEFF").trimEnd().lines()
        assertEquals(601, lines.size)
        assertEquals("C0,C1,C2,C3,C4,C5,C6,C7,C8,C9,C10,C11,C12,C13,C14,C15,C16,C17,C18,C19,C20,C21,C22,C23,C24", lines.first())
        assertTrue(lines.last().contains("tail-599"))
        assertTrue(csv.contains("tail-0"))

        val exactRows = RikkaUiDataTablePolicy.window(rows(500), columns("id", "name"), 500)
        assertEquals(500, exactRows.rows.size)
        assertFalse(exactRows.rowsCapped)
        val overRows = RikkaUiDataTablePolicy.window(rows(501), columns("id", "name"), 500)
        assertEquals(500, overRows.rows.size)
        assertTrue(overRows.rowsCapped)
        assertFalse(overRows.hasMoreRows)

        val exactCols = RikkaUiDataTablePolicy.window(emptyList(), columns(*Array(20) { "c$it" }), 100)
        assertEquals(20, exactCols.columns.size)
        assertFalse(exactCols.columnsCapped)
        val overCols = RikkaUiDataTablePolicy.window(emptyList(), columns(*Array(21) { "c$it" }), 100)
        assertEquals(20, overCols.columns.size)
        assertEquals(21, overCols.totalColumns)
        assertTrue(overCols.columnsCapped)
    }

    @Test
    fun `empty table stays empty and visible count clamps safely`() {
        val cols = columns("id", "name")
        val empty = RikkaUiDataTablePolicy.window(emptyList(), cols, RikkaUiDataTablePolicy.PAGE_SIZE)
        assertEquals(0, empty.totalRows)
        assertEquals(0, empty.rowLimit)
        assertTrue(empty.rows.isEmpty())
        assertEquals(0, empty.remainingRows)
        assertFalse(empty.hasMoreRows)
        assertFalse(empty.rowsCapped)
        assertEquals(0, RikkaUiDataTablePolicy.nextVisibleCount(100, 0))
        assertEquals(0, RikkaUiDataTablePolicy.nextVisibleCount(-5, 0))
        assertEquals(100, RikkaUiDataTablePolicy.nextVisibleCount(-5, 250))

        val negative = RikkaUiDataTablePolicy.window(rows(5), cols, -10)
        assertTrue(negative.rows.isEmpty())
        assertTrue(negative.hasMoreRows)
        assertEquals(5, negative.remainingRows)
    }

    @Test
    fun `checker accepts boundary sized tables and rejects oversized static tables`() {
        val maxRowsSource =
            """<DataTable data={[${dataTableRows(RikkaUiDataTablePolicy.MAX_ROWS)}]} columns={["a"]} />"""
        assertTrue(RikkaUiChecker.check(maxRowsSource).ok)

        val overRowsSource =
            """<DataTable data={[${dataTableRows(RikkaUiDataTablePolicy.MAX_ROWS + 1)}]} columns={["a"]} />"""
        val overRowsCheck = RikkaUiChecker.check(overRowsSource)
        assertFalse(overRowsCheck.ok)
        val rowIssue = overRowsCheck.issues.first { it.code == "too-many" }
        assertEquals(DiagnosticSeverity.ERROR, rowIssue.severity)
        assertTrue(rowIssue.message.contains("500 rows"))
        assertTrue("too-many" in RikkaUiChecker.REPAIR_FATAL_CODES)

        val maxColsSource =
            """<DataTable data={[]} columns={${dataTableColumns(RikkaUiDataTablePolicy.MAX_COLUMNS)}} />"""
        assertTrue(RikkaUiChecker.check(maxColsSource).ok)

        val overColsSource =
            """<DataTable data={[]} columns={${dataTableColumns(RikkaUiDataTablePolicy.MAX_COLUMNS + 1)}} />"""
        val overColsCheck = RikkaUiChecker.check(overColsSource)
        assertFalse(overColsCheck.ok)
        val colIssue = overColsCheck.issues.first { it.code == "too-many" }
        assertEquals(DiagnosticSeverity.ERROR, colIssue.severity)
        assertTrue(colIssue.message.contains("20 columns"))
    }

    @Test
    fun `checker resolves static state rows for datatable row guard`() {
        val valid = """<state rows={[${dataTableRows(2)}]} /><DataTable data={rows} columns={["a"]} />"""
        assertTrue(RikkaUiChecker.check(valid).ok)

        val oversized =
            """<state rows={[${dataTableRows(RikkaUiDataTablePolicy.MAX_ROWS + 1)}]} /><DataTable data={rows} columns={["a"]} />"""
        val result = RikkaUiChecker.check(oversized)
        assertFalse(result.ok)
        assertTrue(
            result.issues.any {
                it.code == "too-many" &&
                    it.severity == DiagnosticSeverity.ERROR &&
                    it.message.contains("rows")
            }
        )
    }

    @Test
    fun `checker reports duplicate columns as warnings and malformed rows or columns as errors`() {
        val empty = RikkaUiChecker.check("""<DataTable data={[]} columns={["a", "b"]} />""")
        assertTrue(empty.ok)

        val duplicate = RikkaUiChecker.check(
            """<DataTable data={[{a: 1}]} columns={["a", {key: "a", label: "A2"}]} />"""
        )
        assertTrue(duplicate.ok)
        assertTrue(
            duplicate.issues.any {
                it.code == "duplicate-name" &&
                    it.severity == DiagnosticSeverity.WARNING &&
                    it.message.contains("\"a\"")
            }
        )

        val invalidCases = listOf(
            """<DataTable data={42} columns={["a"]} />""" to "wrong-type",
            """<DataTable data={[1, "x"]} columns={["a"]} />""" to "wrong-type",
            """<DataTable data={[]} columns={42} />""" to "wrong-type",
            """<DataTable data={[]} columns={[1]} />""" to "wrong-type",
            """<DataTable data={[]} columns={[{label: "missing"}]} />""" to "missing-prop",
            """<DataTable data={[]} columns={[]} />""" to "missing-prop",
        )
        invalidCases.forEach { (source, expectedCode) ->
            val check = RikkaUiChecker.check(source)
            assertFalse("Expected failure for $source", check.ok)
            assertTrue(
                "Expected $expectedCode for $source, got ${check.issues}",
                check.issues.any { it.code == expectedCode },
            )
        }
    }

    @Test
    fun `checker limits columns inferred from first row and allows dynamic query tables`() {
        fun row(keys: Int): String =
            (1..keys).joinToString(separator = ",", prefix = "{", postfix = "}") { "k$it: 1" }

        assertTrue(RikkaUiChecker.check("""<DataTable data={[${row(20)}]} />""").ok)
        val tooManyInferred = RikkaUiChecker.check("""<DataTable data={[${row(21)}]} />""")
        assertFalse(tooManyInferred.ok)
        assertTrue(
            tooManyInferred.issues.any {
                it.code == "too-many" && it.message.contains("20 columns")
            }
        )

        val dynamic = RikkaUiChecker.check(
            """<query artifact="art_sales" format="csv" into="rows" /><DataTable data={rows} columns={["a", "b"]} />"""
        )
        assertTrue(dynamic.ok)
    }
}
