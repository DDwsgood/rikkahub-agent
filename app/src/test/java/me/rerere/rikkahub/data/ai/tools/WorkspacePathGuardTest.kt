package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspacePathGuardTest {

    @Test
    fun `protects both Bot packages without blocking their workspaces`() {
        for (root in listOf("/data/data/excp.rikkahub.bot", "/data/user/0/excp.rikkahub.bot.debug")) {
            assertNotNull(WorkspacePathGuard.checkPath("$root/files/datastore/settings.preferences_pb"))
            assertNull(WorkspacePathGuard.checkPath("$root/files/workspaces/ws1/notes.md"))
        }
    }

    @Test
    fun `blocks direct access to app private secret stores`() {
        assertNotNull(WorkspacePathGuard.checkShellCommand("cat /data/data/excp.rikkahub/files/datastore/settings.preferences_pb"))
        assertNotNull(WorkspacePathGuard.checkShellCommand("sqlite3 /data/user/0/excp.rikkahub.debug/databases/rikkahub.db .tables"))
        assertNotNull(WorkspacePathGuard.checkShellCommand("ls /data/data/excp.rikkahub/shared_prefs/"))
        assertNotNull(WorkspacePathGuard.checkShellCommand("rm -rf /data/data/excp.rikkahub/no_backup"))
        assertNotNull(WorkspacePathGuard.checkShellCommand("cat /data/data/excp.rikkahub/files/browser-profile/Cookies"))
        assertNotNull(WorkspacePathGuard.checkShellCommand("cat /data/data/excp.rikkahub/files/chat_drafts/draft.json"))
    }

    @Test
    fun `blocks dot-dot traversal into app private secret stores`() {
        assertNotNull(
            WorkspacePathGuard.checkShellCommand(
                "cat /data/data/excp.rikkahub/files/workspaces/ws1/../../../databases/rikkahub.db"
            )
        )
    }

    @Test
    fun `blocks bare package root, shell quoting, backslash escape, env assignment, and glob bypasses`() {
        assertNotNull(WorkspacePathGuard.checkShellCommand("tar czf /tmp/x.tgz /data/data/excp.rikkahub"))
        assertNotNull(WorkspacePathGuard.checkShellCommand("cd /data/data/excp.rikkahub && cat databases/rikkahub.db"))
        assertNotNull(WorkspacePathGuard.checkShellCommand("P=/data/data/excp.rikkahub; cat \$P/databases/rikkahub.db"))
        assertNotNull(WorkspacePathGuard.checkShellCommand("""cat "/data/data/excp.rikkahub/""databases/rikkahub.db""""))
        assertNotNull(WorkspacePathGuard.checkShellCommand("""cat /data/data/excp.rikkahub/data\bases/rikkahub.db"""))
        assertNotNull(WorkspacePathGuard.checkShellCommand("cat /data/data/excp.rikkahub/databas*/rikkahub.db"))
        assertNotNull(WorkspacePathGuard.checkShellCommand("ls /data/data/excp.rikkahub/files/*"))
    }

    @Test
    fun `permits legitimate workspace, sdcard, tmp, and termux commands`() {
        assertNull(WorkspacePathGuard.checkShellCommand("ls -la /workspace && git status"))
        assertNull(WorkspacePathGuard.checkShellCommand("rm -rf /workspace/build /tmp/test-cache"))
        assertNull(WorkspacePathGuard.checkShellCommand("cp /workspace/out.pdf /sdcard/Download/out.pdf"))
        assertNull(WorkspacePathGuard.checkShellCommand("rm /sdcard/Download/temp.txt"))
        assertNull(WorkspacePathGuard.checkShellCommand("cat /data/data/excp.rikkahub/files/workspaces/ws1/notes.md"))
        assertNull(WorkspacePathGuard.checkShellCommand("ls /data/data/excp.rikkahub/files/workspaces/ws1/*.txt"))
        assertNull(WorkspacePathGuard.checkShellCommand("ls /data/data/excp.rikkahub/files/skills/my-skill"))
        assertNull(WorkspacePathGuard.checkShellCommand("ls /data/data/excp.rikkahub/cache/tmp"))
        assertNull(WorkspacePathGuard.checkShellCommand("cat /data/data/com.termux/files/home/.bashrc"))
        assertNull(WorkspacePathGuard.checkShellCommand("python3 -c 'print(1+1)'"))
    }

    @Test
    fun `restricted shell guard blocks explicit and relative proc dev magic link paths`() {
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/self/root/data/data/excp.rikkahub/shared_prefs/a.xml"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cd /proc/self/root && cat etc/hosts"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("ls /proc/self/cwd/../../files"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/123/root/data/x"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/thread-self/root/x"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /dev/fd/3"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /dev/stdin"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat proc/self/root/x"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat dev/fd/1"))
        // Still delegates app-private store protection and permits normal scratch commands.
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("sqlite3 /data/data/excp.rikkahub/databases/rikkahub.db .tables"))
        assertNull(WorkspacePathGuard.checkRestrictedShellCommand("python3 -c 'print(1+1)' && cat /tmp/out.txt"))
        assertNull(WorkspacePathGuard.checkRestrictedShellCommand("echo /dev/null"))
    }

    @Test
    fun `restricted shell guard normalizes repeated slashes and dot segments before matching`() {
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc//self/root/x"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/./self/root/x"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat //proc//./self//cwd/x"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/./self/fd/3"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /dev//fd/3"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /dev/./stdin"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat proc/./self/root/x"))
        assertNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/uptime"))
        assertNull(WorkspacePathGuard.checkRestrictedShellCommand("curl -s https://example.test/v1/health"))
    }

    @Test
    fun `restricted shell guard normalizes dot-dot segments with a POSIX stack before matching`() {
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/self/../self/root/x"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/self/fd/../fd/3"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/thread-self/../root"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc//thread-self//../root"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /dev/fd/../fd/1"))
        assertNotNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/self/./../self/root/x"))
        assertNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /proc/uptime"))
        assertNull(WorkspacePathGuard.checkRestrictedShellCommand("cat /dev/null"))
    }
}
