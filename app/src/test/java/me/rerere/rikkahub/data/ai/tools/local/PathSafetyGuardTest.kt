package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import me.rerere.rikkahub.BuildConfig

class PathSafetyGuardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---- valid paths ----

    @Test fun `sdcard download path is allowed`() {
        assertNull(PathSafetyGuard.check("/sdcard/Download/song.mp3"))
    }

    @Test fun `storage emulated path is allowed`() {
        assertNull(PathSafetyGuard.check("/storage/emulated/0/Download"))
    }

    @Test fun `own app user files are allowed`() {
        assertNull(PathSafetyGuard.check("/data/data/${BuildConfig.APPLICATION_ID}/files/workspace/prefs.json"))
        assertNull(PathSafetyGuard.check("/data/data/${BuildConfig.APPLICATION_ID}/files/upload/doc.pdf"))
        assertNull(PathSafetyGuard.check("/data/data/${BuildConfig.APPLICATION_ID}/files/skills/my-skill/SKILL.md"))
        assertNull(PathSafetyGuard.check("/data/data/${BuildConfig.APPLICATION_ID}/files/workspaces/ws1/files/a.txt"))
        assertNull(PathSafetyGuard.check("/data/data/${BuildConfig.APPLICATION_ID}/files/termux/home/note.txt"))
        assertNull(PathSafetyGuard.check("/data/data/${BuildConfig.APPLICATION_ID}/cache/tmp.bin"))
    }

    @Test fun `external files dir is allowed`() {
        assertNull(PathSafetyGuard.check("/storage/emulated/0/Android/data/${BuildConfig.APPLICATION_ID}/files"))
    }

    @Test fun `own app sensitive private storage is blocked`() {
        val appRoot = "/data/data/${BuildConfig.APPLICATION_ID}"
        val userRoot = "/data/user/0/${BuildConfig.APPLICATION_ID}"
        for (root in listOf(appRoot, userRoot)) {
            for (path in listOf(
                "$root/databases/rikka_hub.db",
                "$root/shared_prefs/settings.xml",
                "$root/no_backup/gemini_credentials.json",
                "$root/files/datastore/settings.preferences_pb",
                "$root/files/datastore/core_memory.preferences_pb",
                "$root/files/browser-profile/Cookies",
                "$root/files/chat_drafts/draft.json",
                "$root/files/prefs.json",
                "$root",
                "$root/files",
            )) {
                val v = PathSafetyGuard.check(path)
                assertNotNull("expected block for $path", v)
                assertEquals("path_blocked", v!!.code)
            }
        }
    }

    @Test fun `final symlink is rejected by default`() {
        val target = tmp.newFile("target.txt").apply { writeText("secret") }
        val link = File(tmp.root, "link.txt")
        Files.createSymbolicLink(link.toPath(), target.toPath())

        val v = PathSafetyGuard.check(link.absolutePath)
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)

        // Callers that delete the link itself without following it may opt in.
        assertNull(PathSafetyGuard.check(link.absolutePath, allowFinalSymlink = true))
    }

    @Test fun `symlink to app sensitive storage is rejected`() {
        val target = "/data/data/${BuildConfig.APPLICATION_ID}/files/datastore/settings.preferences_pb"
        val link = File(tmp.root, "secret-link")
        Files.createSymbolicLink(link.toPath(), File(target).toPath())

        val v = PathSafetyGuard.check(link.absolutePath)
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    // ---- system path blocks ----

    @Test fun `system root is blocked`() {
        val v = PathSafetyGuard.check("/system")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `system child is blocked`() {
        val v = PathSafetyGuard.check("/system/lib/libc.so")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `system_ext is blocked`() {
        assertNotNull(PathSafetyGuard.check("/system_ext/priv-app"))
    }

    @Test fun `vendor is blocked`() {
        assertNotNull(PathSafetyGuard.check("/vendor/etc/permissions"))
    }

    @Test fun `proc is blocked`() {
        assertNotNull(PathSafetyGuard.check("/proc/1/status"))
    }

    @Test fun `dev is blocked`() {
        assertNotNull(PathSafetyGuard.check("/dev/null"))
    }

    @Test fun `sys is blocked`() {
        assertNotNull(PathSafetyGuard.check("/sys/class/power_supply"))
    }

    @Test fun `apex is blocked`() {
        assertNotNull(PathSafetyGuard.check("/apex/com.android.runtime"))
    }

    // ---- other-app sandbox block ----

    @Test fun `other app sandbox is blocked`() {
        val v = PathSafetyGuard.check("/data/data/com.other.app/databases/secret.db")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `data data root itself is blocked`() {
        // P0 hardening now treats the bare /data/data root as an other-app sandbox path.
        val v = PathSafetyGuard.check("/data/data")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `other user profile paths are blocked`() {
        assertNotNull(PathSafetyGuard.check("/data/user/0/com.other.app/files"))
        assertNotNull(PathSafetyGuard.check("/data/user/10/com.other.app/files"))
        assertNotNull(PathSafetyGuard.check("/data/user_de/0/com.other.app/files"))
    }

    @Test fun `own app path under user zero is allowed`() {
        assertNull(PathSafetyGuard.check("/data/user/0/${BuildConfig.APPLICATION_ID}/files/workspace"))
    }

    @Test fun `own app paths under secondary users and device encrypted storage are allowed`() {
        val pkg = BuildConfig.APPLICATION_ID
        assertNull(PathSafetyGuard.check("/data/user/10/$pkg/files/workspace/report.md"))
        assertNull(PathSafetyGuard.check("/data/user/10/$pkg/files/upload/doc.pdf"))
        assertNull(PathSafetyGuard.check("/data/user_de/10/$pkg/files/skills/my-skill/SKILL.md"))
        assertNull(PathSafetyGuard.check("/data/user_de/10/$pkg/cache/tmp.bin"))
        assertNull(PathSafetyGuard.check("/data/user/999/$pkg/files/images/a.png"))
    }

    @Test fun `secondary user other packages and sensitive own storage remain blocked`() {
        val pkg = BuildConfig.APPLICATION_ID
        val blocked = listOf(
            "/data/user/10/com.other.app/files/workspace",
            "/data/user_de/10/com.other.app/files/upload",
            "/data/user/10/${pkg}evil/files/workspace",
            "/data/user_de/10/${pkg}evil/files/workspace",
            "/data/user/10/$pkg/databases/rikka_hub.db",
            "/data/user_de/10/$pkg/files/datastore/settings.preferences_pb",
            "/data/user/10/$pkg",
            "/data/user/10/$pkg/files",
            "/data/user_de/10/$pkg",
            "/data/user/abc/$pkg/files/workspace",
            "/data/user/10/$pkg/files/workspace/../datastore/settings.preferences_pb",
        )
        for (path in blocked) {
            val v = PathSafetyGuard.check(path)
            assertNotNull("expected block for $path", v)
            assertEquals("path_blocked", v!!.code)
        }
    }

    // ---- empty / null ----

    @Test fun `empty path is blocked`() {
        val v = PathSafetyGuard.check("")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `null path is blocked`() {
        val v = PathSafetyGuard.check(null)
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    // ---- traversal ----

    @Test fun `dotdot prefix is blocked`() {
        val v = PathSafetyGuard.check("../etc/passwd")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `dotdot in middle is blocked`() {
        val v = PathSafetyGuard.check("/sdcard/Download/../../../system/lib")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `dotdot suffix is blocked`() {
        val v = PathSafetyGuard.check("/sdcard/Download/..")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `just dotdot is blocked`() {
        val v = PathSafetyGuard.check("..")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }
}
