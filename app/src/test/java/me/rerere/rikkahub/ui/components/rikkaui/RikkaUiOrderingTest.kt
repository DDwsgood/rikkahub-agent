package me.rerere.rikkahub.ui.components.rikkaui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RikkaUiOrderingTest {
    private fun sign(value: Int): Int = when {
        value < 0 -> -1
        value > 0 -> 1
        else -> 0
    }

    private fun totalOrderPool(): List<Any?> {
        val cyclicList = mutableListOf<Any?>()
        cyclicList.add(cyclicList)
        val cyclicMap = mutableMapOf<String, Any?>()
        cyclicMap["self"] = cyclicMap
        return listOf(
            null, false, true,
            Double.NEGATIVE_INFINITY, -1e308, -1.5, -Double.MIN_VALUE, -0.0, 0.0, Double.MIN_VALUE,
            1.0, 2.0, 10.0, 1e21, Double.POSITIVE_INFINITY, Double.NaN,
            "", "0", "2", "10", "2.5", "1,000", "中文", "😀",
            emptyList<Any?>(), listOf(1.0), listOf("1"), listOf(1.0, "2"),
            emptyMap<Any?, Any?>(), mapOf("a" to 1.0), mapOf("a" to "1"),
            mapOf("b" to 2.0, "a" to 1.0),
            Any(), object {},
            cyclicList, cyclicMap,
        )
    }

    private fun <T> assertMonotonic(
        values: List<T>,
        descending: Boolean = false,
        selector: (T) -> Any?,
    ) {
        for (i in 0 until values.size - 1) {
            val cmp = RikkaUiOrdering.compare(selector(values[i]), selector(values[i + 1]))
            val ordered = if (descending) -cmp else cmp
            assertTrue("not monotonic at $i: $cmp", ordered <= 0)
        }
    }

    @Test
    fun `ordering is a deterministic total preorder for every value kind`() {
        val pool = totalOrderPool()
        pool.forEachIndexed { index, a ->
            assertEquals("reflexive $index", 0, RikkaUiOrdering.compare(a, a))
        }
        for (i in pool.indices) {
            for (j in pool.indices) {
                val a = pool[i]
                val b = pool[j]
                val ab = RikkaUiOrdering.compare(a, b)
                val ba = RikkaUiOrdering.compare(b, a)
                assertTrue("normalized $i,$j -> $ab", ab in -1..1)
                assertEquals("antisymmetric $i,$j", sign(ab), -sign(ba))
                assertEquals("deterministic $i,$j", ab, RikkaUiOrdering.compare(a, b))
                for (k in pool.indices) {
                    val c = pool[k]
                    val bc = RikkaUiOrdering.compare(b, c)
                    val ac = RikkaUiOrdering.compare(a, c)
                    if (ab <= 0 && bc <= 0) {
                        assertTrue("transitive $i,$j,$k", ac <= 0)
                    }
                    if (ab == 0) {
                        assertEquals("equal keys $i,$j,$k", ac, bc)
                    }
                }
            }
        }
    }

    @Test
    fun `ordering keeps documented type ranks and special number rules`() {
        assertEquals(-1, RikkaUiOrdering.compare(null, false))
        assertEquals(-1, RikkaUiOrdering.compare(true, 0.0))
        assertEquals(-1, RikkaUiOrdering.compare(10.0, "0"))
        assertTrue(RikkaUiOrdering.compare("2", 2.0) > 0)
        assertEquals(0, RikkaUiOrdering.compare(-0.0, 0.0))
        assertEquals(0, RikkaUiOrdering.compare(Double.NaN, Double.NaN))
        assertTrue(RikkaUiOrdering.compare(Double.NEGATIVE_INFINITY, -1e308) < 0)
        assertTrue(RikkaUiOrdering.compare(1e308, Double.POSITIVE_INFINITY) < 0)
        assertTrue(RikkaUiOrdering.compare(Double.POSITIVE_INFINITY, Double.NaN) < 0)
        assertTrue(RikkaUiOrdering.compare("10", "2") < 0)
        assertTrue(RikkaUiOrdering.compare(listOf(1.0), mapOf("a" to 1.0)) < 0)
        assertEquals(
            0,
            RikkaUiOrdering.compare(
                mapOf("a" to 1.0, "b" to 2.0),
                mapOf("b" to 2.0, "a" to 1.0),
            ),
        )
    }

    @Test
    fun `documented type ranks are verified against independent literal ordering`() {
        val orderedTypes = listOf<Any?>(
            null,
            false,
            0.0,
            "",
            emptyList<Any?>(),
            emptyMap<String, Any?>(),
            Any(),
        )
        for (i in orderedTypes.indices) {
            for (j in i + 1 until orderedTypes.size) {
                val forward = RikkaUiOrdering.compare(orderedTypes[i], orderedTypes[j])
                val backward = RikkaUiOrdering.compare(orderedTypes[j], orderedTypes[i])
                assertEquals("rank $i must sort before rank $j", -1, forward)
                assertEquals("rank $j must sort after rank $i", 1, backward)
            }
        }
        assertTrue("number ranks before string", RikkaUiOrdering.compare(10.0, "10") < 0)
        assertTrue("string comparison stays lexical", RikkaUiOrdering.compare("10", "2") < 0)
        assertTrue("NaN sorts after positive infinity", RikkaUiOrdering.compare(Double.POSITIVE_INFINITY, Double.NaN) < 0)
    }

    private val candidateVector: List<Any?> = listOf(
        3.0, 1.0, 2.0, "2", 20.0, "2", 20.0, 1.0,
        "1", 3.0, "2", 20.0, "10", "2", 20.0, 1.0,
        10.0, 1.0, "2", "2", 10.0, "10", 2.0, "1",
        1.0, 3.0, "10", 10.0, 20.0, "2", "2", "3",
    )

    @Test
    fun `mixed regression vectors sort without violating TimSort contract in both directions`() {
        assertEquals(32, candidateVector.size)
        val descendingTrigger = listOf<Any?>(
            20.0, "2", 10.0, "2", "3", 2.0, 2.0, 10.0, "2", "10", 2.0, 1.0,
            "1", "2", 3.0, "3", "10", "3", 20.0, "3", "3", 20.0, "3", "3",
            "1", "2", 10.0, "1", "1", "10", 10.0, "3",
        )
        val cycle32 = List(32) { i -> listOf<Any?>("2", 2.0, 10.0)[i % 3] }
        val cycle33 = List(33) { i -> listOf<Any?>("2", 2.0, 10.0)[i % 3] }
        val weird32 = List(4) {
            listOf<Any?>(2.0, 10.0, "2", null, true, false, Double.NaN, Double.POSITIVE_INFINITY)
        }.flatten()
        listOf(candidateVector, descendingTrigger, cycle32.take(31), cycle32, cycle33, weird32).forEach { values ->
            listOf(false, true).forEach { descending ->
                val sorted = RikkaUiOrdering.sortedByKey(values, descending = descending) { it }
                assertEquals(values.size, sorted.size)
                assertEquals(values.groupingBy { it }.eachCount(), sorted.groupingBy { it }.eachCount())
                assertMonotonic(sorted, descending) { it }
            }
        }

        val asc = RikkaUiOrdering.sortedByKey(candidateVector) { it }
        val firstStringIndex = asc.indexOfFirst { it is String }
        val lastNumberIndex = asc.indexOfLast { it is Number }
        assertTrue(lastNumberIndex in 0 until firstStringIndex)
    }

    private data class Row(val key: Any?, val id: Int)

    @Test
    fun `stable sorting keeps original order for equal keys in both directions and missing columns`() {
        val rows = listOf(
            Row(2.0, 0), Row("2", 1), Row(2.0, 2), Row(null, 3), Row(2.0, 4),
            Row("2", 5), Row(null, 6), Row(false, 7), Row(false, 8),
        )
        listOf(false, true).forEach { descending ->
            val sorted = RikkaUiOrdering.sortedByKey(rows, descending) { it.key }
            assertMonotonic(sorted, descending) { it.key }
            sorted.groupBy { it.key }.values.forEach { group ->
                assertEquals(group.map { it.id }.sorted(), group.map { it.id })
            }
        }
        val tableRows = listOf<Map<*, *>>(
            mapOf("v" to 2.0, "id" to 0),
            mapOf("id" to 1),
            mapOf("v" to null, "id" to 2),
            mapOf("v" to "2", "id" to 3),
            mapOf("id" to 4),
        )
        val asc = RikkaUiOrdering.sortedByKey(tableRows) { it["v"] }
        assertEquals(listOf(1, 2, 4, 0, 3), asc.map { it["id"] })
        val desc = RikkaUiOrdering.sortedByKey(tableRows, descending = true) { it["v"] }
        assertEquals(listOf(3, 0, 1, 2, 4), desc.map { it["id"] })
    }

    @Test
    fun `sorting falls back to original order when selector or custom comparator fails`() {
        val values = listOf(3, 1, 2, 2)
        assertEquals(values, RikkaUiOrdering.sortedByKey(values) { error("selector failed") })
        assertEquals(values, RikkaUiOrdering.sortedWithSafely(values) { _, _ -> error("comparator failed") })
        assertEquals(values, RikkaUiOrdering.sortedWithSafely(values) { _, _ -> 1 })
        assertEquals(values, RikkaUiOrdering.sortedWithSafely(values) { _, _ -> -1 })
        assertEquals(values, RikkaUiOrdering.sortedWithSafely(values) { _, _ -> Int.MIN_VALUE })
        assertEquals(listOf(1, 2, 2, 3), RikkaUiOrdering.sortedWithSafely(values) { a, b -> a - b })
        assertEquals(listOf(3, 2, 2, 1), RikkaUiOrdering.sortedWithSafely(values) { a, b -> b - a })
    }

    private fun evalExpression(src: String): Any? {
        val surface = RikkaUiSurface()
        return surface.evalExpr(RikkaUiExpr.parseExpression(src))
    }

    private fun mixedRowsLiteral(count: Int = 32): String =
        (0 until count).joinToString(prefix = "[", postfix = "]") { i ->
            val value = when (i % 4) {
                0 -> "${i + 1}"
                1 -> "\"${i + 1}\""
                2 -> "null"
                else -> if (i % 8 == 3) "true" else "false"
            }
            "{v:$value,id:$i}"
        }

    @Test
    fun `expression sort sortBy and toSorted use shared total order without silent failure`() {
        val rowsExpr = mixedRowsLiteral(32)
        val originalRows = (evalExpression(rowsExpr) as List<*>).map { it as Map<*, *> }
        assertEquals(32, originalRows.size)

        val asc = evalExpression("sortBy($rowsExpr, \"v\")")
        assertNotNull(asc)
        val ascRows = (asc as List<*>).map { it as Map<*, *> }
        assertEquals(32, ascRows.size)
        assertEquals((0 until 32).toList(), ascRows.map { (it["id"] as Double).toInt() }.sorted())
        assertMonotonic(ascRows, descending = false) { it["v"] }

        val desc = evalExpression("sortBy($rowsExpr, \"v\", \"desc\")") as List<*>
        val descRows = desc.map { it as Map<*, *> }
        assertEquals(32, descRows.size)
        assertEquals((0 until 32).toList(), descRows.map { (it["id"] as Double).toInt() }.sorted())
        assertMonotonic(descRows, descending = true) { it["v"] }

        val valuesExpr = "[3, 1, \"2\", 10, null, false, true, 2]"
        val original = evalExpression(valuesExpr) as List<*>
        val sorted = evalExpression("$valuesExpr.sort()") as List<*>
        assertEquals(original.size, sorted.size)
        assertMonotonic(sorted, descending = false) { it }
        assertEquals(listOf(null, false, true, 1.0, 2.0, 3.0, 10.0, "2"), sorted)
        assertEquals(sorted, evalExpression("$valuesExpr.toSorted()"))

        assertEquals(original, evalExpression("$valuesExpr.sort((a, b) => 0 / 0)"))
        assertEquals(original, evalExpression("$valuesExpr.sort((a, b) => 1)"))
        assertEquals(original, evalExpression("$valuesExpr.sort((a, b) => missingFn(a))"))
        assertEquals(listOf(1.0, 2.0, 3.0), evalExpression("[3, 1, 2].sort((a, b) => a - b)"))
    }

    @Test
    fun `data bridge mixed json csv and large tables sort deterministically through shared ordering`() {
        val json = (0 until 32).joinToString(",", "[", "]") { i ->
            when (i % 3) {
                0 -> "{\"v\":${i + 1}}"
                1 -> "{\"v\":\"${i + 1}\"}"
                else -> "{\"v\":null}"
            }
        }
        @Suppress("UNCHECKED_CAST")
        val jsonRows = RikkaUiDataBridge.parseArtifactPayload(json, format = "auto") as List<Map<String, Any?>>
        assertEquals(32, jsonRows.size)
        assertTrue(jsonRows.any { it["v"] is Double })
        assertTrue(jsonRows.any { it["v"] is String })
        assertTrue(jsonRows.any { it["v"] == null })
        listOf(false, true).forEach { descending ->
            val sorted = RikkaUiOrdering.sortedByKey(jsonRows, descending) { it["v"] }
            assertEquals(32, sorted.size)
            assertMonotonic(sorted, descending) { it["v"] }
        }

        val csv = buildString {
            appendLine("v")
            repeat(32) { i ->
                when (i % 4) {
                    0 -> appendLine(i + 1)
                    1 -> appendLine("N/A")
                    2 -> appendLine("true")
                    else -> appendLine("row-${i % 5}")
                }
            }
        }
        @Suppress("UNCHECKED_CAST")
        val csvRows = RikkaUiDataBridge.parseArtifactPayload(csv, format = "csv") as List<Map<String, Any?>>
        assertEquals(32, csvRows.size)
        assertTrue(csvRows.any { it["v"] is Double })
        assertTrue(csvRows.any { it["v"] is Boolean })
        assertTrue(csvRows.any { it["v"] is String })
        listOf(false, true).forEach { descending ->
            val sorted = RikkaUiOrdering.sortedByKey(csvRows, descending) { it["v"] }
            assertEquals(32, sorted.size)
            assertMonotonic(sorted, descending) { it["v"] }
        }

        val large = List(2000) { i ->
            when (i % 5) {
                0 -> (i % 97).toDouble()
                1 -> "v${i % 31}"
                2 -> null
                3 -> i % 13 == 0
                else -> (i % 7).toDouble()
            }
        }
        listOf(false, true).forEach { descending ->
            val sorted = RikkaUiOrdering.sortedByKey(large, descending) { it }
            assertEquals(2000, sorted.size)
            assertMonotonic(sorted, descending) { it }
        }
    }
}
