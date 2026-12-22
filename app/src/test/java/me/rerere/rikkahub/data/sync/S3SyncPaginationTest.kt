package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.sync.s3.S3ListResult
import me.rerere.rikkahub.data.sync.s3.S3Object
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class S3SyncPaginationTest {

    private fun result(
        keys: List<String>,
        isTruncated: Boolean,
        nextContinuationToken: String?,
    ) = S3ListResult(
        objects = keys.map { key ->
            S3Object(
                key = key,
                size = 1L,
                etag = null,
                lastModified = Instant.EPOCH,
                storageClass = null,
            )
        },
        commonPrefixes = emptyList(),
        isTruncated = isTruncated,
        nextContinuationToken = nextContinuationToken,
        keyCount = keys.size,
    )

    @Test
    fun `collects all pages until not truncated`() = runBlocking {
        val tokens = mutableListOf<String?>()
        val objects = collectS3BackupObjects(maxKeys = 2) { token, maxKeys ->
            tokens += token
            assertEquals(2, maxKeys)
            when (token) {
                null -> result(listOf("a"), isTruncated = true, nextContinuationToken = "t1")
                "t1" -> result(listOf("b", "c"), isTruncated = true, nextContinuationToken = "t2")
                "t2" -> result(listOf("d"), isTruncated = false, nextContinuationToken = null)
                else -> error("unexpected token $token")
            }
        }
        assertEquals(listOf("a", "b", "c", "d"), objects.map { it.key })
        assertEquals(listOf<String?>(null, "t1", "t2"), tokens)
    }

    @Test
    fun `fails explicitly when page limit is exceeded`() {
        var calls = 0
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                collectS3BackupObjects(maxPages = 2) { _, _ ->
                    calls++
                    result(emptyList(), isTruncated = true, nextContinuationToken = "t$calls")
                }
            }
        }
        assertEquals(2, calls)
        assertTrue(error.message.orEmpty().contains("page limit"))
    }

    @Test
    fun `repeated continuation token is rejected before looping forever`() {
        var calls = 0
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                collectS3BackupObjects(maxPages = 10) { token, _ ->
                    calls++
                    when (token) {
                        null -> result(emptyList(), isTruncated = true, nextContinuationToken = "same")
                        else -> result(emptyList(), isTruncated = true, nextContinuationToken = "same")
                    }
                }
            }
        }
        assertEquals(2, calls)
        assertTrue(error.message.orEmpty().contains("repeated continuation token"))
    }

    @Test
    fun `truncated page without continuation token fails instead of dropping history`() {
        var calls = 0
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                collectS3BackupObjects { _, _ ->
                    calls++
                    result(emptyList(), isTruncated = true, nextContinuationToken = "  ")
                }
            }
        }
        assertEquals(1, calls)
        assertTrue(error.message.orEmpty().contains("without a continuation token"))
    }
}
