package me.rerere.rikkahub.web.routes

import me.rerere.rikkahub.web.BadRequestException
import org.junit.Assert.assertThrows
import org.junit.Test

class UploadPathTest {
    @Test fun `only a single file in upload may be served`() {
        requireUploadPath("upload/abc-123")
        for (path in listOf("datastore/settings.preferences_pb", "upload2/photo", "upload/../key",
            "upload/", "upload/..", "upload/link/file", "upload/abc\\file", "upload/a\u0000b")) {
            assertThrows(BadRequestException::class.java) { requireUploadPath(path) }
        }
    }
}
