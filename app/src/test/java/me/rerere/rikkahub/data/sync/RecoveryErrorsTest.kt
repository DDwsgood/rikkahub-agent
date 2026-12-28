package me.rerere.rikkahub.data.sync

import kotlinx.serialization.SerializationException
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

class RecoveryErrorsTest {
    @Test
    fun `malformed settings JSON with synthetic secret yields safe code and messages`() {
        val secret = "SYNTHETIC_SECRET_9f8e7d6c5b4a"
        val malformed = """{"init":false,"providers":"$secret","assistants":[]}"""
        val error = runCatching {
            SettingsStore.parseValidatedRestoreSettings(JsonInstant, malformed)
        }.exceptionOrNull()

        assertTrue("expected IllegalArgumentException, got $error", error is IllegalArgumentException)
        assertFalse(
            "validation error message must not contain backup secret",
            error?.message.orEmpty().contains(secret),
        )
        assertFalse(
            "validation error cause must not contain backup secret",
            error?.cause?.message.orEmpty().contains(secret),
        )
        assertEquals("invalid_settings_json", RecoveryErrors.codeOf(error!!))
        assertEquals("invalid_settings_json", RecoveryErrors.publicReason(error))
        val summary = RecoveryErrors.logSummary("import_backup", error)
        assertEquals(
            "stage=import_backup code=invalid_settings_json type=IllegalArgumentException " +
                "causes=RecoveryCodeException",
            summary,
        )
        assertFalse(summary.contains(secret))
    }

    @Test
    fun `uninitialized settings rejection remains safe and keeps explicit message`() {
        val error = runCatching {
            SettingsStore.parseValidatedRestoreSettings(JsonInstant, "{}")
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(error?.message.orEmpty().contains("uninitialized settings"))
        assertEquals("invalid_settings_json", RecoveryErrors.codeOf(error!!))
    }

    @Test
    fun `error codes cover copy failures codes serialization and nested causes`() {
        assertEquals(
            "import_file_too_large",
            RecoveryErrors.codeOf(SafeModeCopyException(SafeModeCopyFailure.TOO_LARGE)),
        )
        assertEquals(
            "import_insufficient_space",
            RecoveryErrors.codeOf(SafeModeCopyException(SafeModeCopyFailure.INSUFFICIENT_SPACE)),
        )
        assertEquals(
            "import_open_failed",
            RecoveryErrors.codeOf(RecoveryCodeException("import_open_failed")),
        )
        assertEquals(
            "invalid_backup_data",
            RecoveryErrors.codeOf(SerializationException("JSON input: secret")),
        )
        assertEquals(
            "invalid_settings_json",
            RecoveryErrors.codeOf(IOException("outer", RecoveryCodeException("invalid_settings_json"))),
        )
        assertEquals("unexpected_error", RecoveryErrors.codeOf(RuntimeException("boom")))
        assertEquals(
            "stage=import_backup code=import_file_too_large type=SafeModeCopyException",
            RecoveryErrors.logSummary(
                "import_backup",
                SafeModeCopyException(SafeModeCopyFailure.TOO_LARGE),
            ),
        )
        assertEquals(
            "stage=restore code=io_error type=IOException causes=FileNotFoundException",
            RecoveryErrors.logSummary(
                "restore",
                IOException("outer secret", FileNotFoundException("missing secret-file-name-123")),
            ),
        )
    }

    @Test
    fun `logFailure only emits sanitized string summary without throwable or secret`() {
        val secret = "SYNTHETIC_LOG_SECRET_a1b2c3d4"
        val captured = mutableListOf<Triple<String, String, String>>()
        RecoveryErrors.logSink = object : RecoveryErrors.LogSink {
            override fun error(tag: String, message: String) {
                captured += Triple("error", tag, message)
            }

            override fun warn(tag: String, message: String) {
                captured += Triple("warn", tag, message)
            }
        }
        try {
            val failures = listOf(
                BackupDatabaseUnavailableException(
                    IOException("sqlite: $secret", IllegalStateException("inner $secret")),
                ),
                SecurityException("denied $secret"),
                IOException("disk $secret"),
                IllegalArgumentException("bad $secret"),
                RecoveryCodeException("import_open_failed", "open $secret"),
                RuntimeException("boom $secret"),
            )
            val expectedCodes = listOf(
                "database_unavailable",
                "permission_denied",
                "io_error",
                "invalid_input",
                "import_open_failed",
                "unexpected_error",
            )
            failures.forEachIndexed { index, failure ->
                RecoveryErrors.logFailure("Tag", "stage_$index", failure)
                val (level, tag, message) = captured.last()
                assertEquals("error", level)
                assertEquals("Tag", tag)
                assertEquals(RecoveryErrors.logSummary("stage_$index", failure), message)
                assertEquals(expectedCodes[index], RecoveryErrors.codeOf(failure))
                assertFalse("log leaked secret: $message", message.contains(secret))
                assertFalse("log leaked raw secret text", message.contains("sqlite:"))
                assertFalse("log line must not render exception message", message.contains("denied $secret"))
                assertTrue(message.startsWith("stage=stage_$index code="))
            }
            RecoveryErrors.logWarning("TagW", "warn_stage", IOException("secret $secret"))
            val (warnLevel, warnTag, warnMessage) = captured.last()
            assertEquals("warn", warnLevel)
            assertEquals("TagW", warnTag)
            assertEquals("stage=warn_stage code=io_error type=IOException", warnMessage)
            assertFalse(warnMessage.contains(secret))
        } finally {
            RecoveryErrors.resetLogSinkForTest()
        }
    }
}
