package me.rerere.rikkahub.service

import me.rerere.rikkahub.web.WebServerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebServerEnabledPersistencePolicyTest {

    @Test
    fun `successful bind persists enabled once and repeated running emissions do not rewrite`() {
        val running = WebServerState(isRunning = true, startId = 2)
        assertEquals(
            WebServerEnabledPersistenceAction.PersistEnabled,
            WebServerService.enabledPersistenceAction(
                state = running,
                baselineStartId = 1,
                wasRunning = false,
                stopRequested = false,
            ),
        )
        assertEquals(
            WebServerEnabledPersistenceAction.None,
            WebServerService.enabledPersistenceAction(
                state = running.copy(address = "192.168.1.2"),
                baselineStartId = 1,
                wasRunning = true,
                stopRequested = false,
            ),
        )
    }

    @Test
    fun `terminal bind failure clears enabled flag so health worker stops retrying`() {
        val failed = WebServerState(
            isRunning = false,
            isLoading = false,
            error = "Port 8080 is already in use",
            startId = 2,
        )
        assertEquals(
            WebServerEnabledPersistenceAction.PersistDisabled,
            WebServerService.enabledPersistenceAction(
                state = failed,
                baselineStartId = 1,
                wasRunning = false,
                stopRequested = false,
            ),
        )
        assertEquals(
            "stale error replay must not clear a fresh attempt's flag",
            WebServerEnabledPersistenceAction.None,
            WebServerService.enabledPersistenceAction(
                state = failed.copy(startId = 1),
                baselineStartId = 1,
                wasRunning = false,
                stopRequested = false,
            ),
        )

        assertTrue(
            shouldRestartWebServer(
                enabled = true,
                notificationPermissionGranted = true,
                serviceRunning = false,
            )
        )
        assertFalse(
            "after failure rolled enabled back to false the health worker must no-op",
            shouldRestartWebServer(
                enabled = false,
                notificationPermissionGranted = true,
                serviceRunning = false,
            )
        )
        assertFalse(
            shouldRestartWebServer(
                enabled = true,
                notificationPermissionGranted = false,
                serviceRunning = false,
            )
        )
        assertFalse(
            shouldRestartWebServer(
                enabled = true,
                notificationPermissionGranted = true,
                serviceRunning = true,
            )
        )
    }

    @Test
    fun `user stop clears enabled once settled and racing running emission cannot re-enable`() {
        assertEquals(
            WebServerEnabledPersistenceAction.None,
            WebServerService.enabledPersistenceAction(
                state = WebServerState(isRunning = true, startId = 2),
                baselineStartId = 1,
                wasRunning = false,
                stopRequested = true,
            ),
        )
        assertEquals(
            WebServerEnabledPersistenceAction.None,
            WebServerService.enabledPersistenceAction(
                state = WebServerState(isRunning = false, isLoading = true, startId = 2),
                baselineStartId = 1,
                wasRunning = true,
                stopRequested = true,
            ),
        )
        assertEquals(
            WebServerEnabledPersistenceAction.PersistDisabled,
            WebServerService.enabledPersistenceAction(
                state = WebServerState(isRunning = false, isLoading = false, startId = 2),
                baselineStartId = 1,
                wasRunning = true,
                stopRequested = true,
            ),
        )
        assertEquals(
            "a plain stop without explicit user request is not treated as disabling settings",
            WebServerEnabledPersistenceAction.None,
            WebServerService.enabledPersistenceAction(
                state = WebServerState(isRunning = false, isLoading = false, startId = 2),
                baselineStartId = 1,
                wasRunning = true,
                stopRequested = false,
            ),
        )
    }
}
