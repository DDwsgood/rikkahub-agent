package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchToolsBudgetTest {
    @Test
    fun `batch search caps huge per-item texts while preserving citation metadata`() {
        val hugeText = "x".repeat(120_000)
        val batch = (1..4).map { qIdx ->
            buildJsonObject {
                put("query", "query $qIdx")
                put("answer", "a".repeat(10_000))
                put("items", buildJsonArray {
                    repeat(10) { idx ->
                        add(buildJsonObject {
                            put("id", "id${qIdx}_${idx}")
                            put("index", idx + 1)
                            put("title", "Title $qIdx-$idx")
                            put("url", "https://example.com/$qIdx/$idx")
                            put("text", hugeText)
                        })
                    }
                })
            }
        }

        val capped = capBatchSearchResultsJson(batch)
        val totalTextChars = capped.sumOf { q ->
            q["items"]!!.jsonArray.sumOf { it.jsonObject["text"]!!.jsonPrimitive.content.length }
        }
        // 40 items * 600 chars (+1 ellipsis) = ~24,040 chars instead of 4.8M chars
        assertTrue("Expected total batch text <= 26000, got $totalTextChars", totalTextChars <= 26_000)

        val firstItem = capped[0]["items"]!!.jsonArray[0].jsonObject
        assertEquals("id1_0", firstItem["id"]!!.jsonPrimitive.content)
        assertEquals("Title 1-0", firstItem["title"]!!.jsonPrimitive.content)
        assertEquals("https://example.com/1/0", firstItem["url"]!!.jsonPrimitive.content)
    }
}
