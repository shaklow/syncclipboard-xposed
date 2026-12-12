package io.github.erenche.syncclipboard.common.util

import io.github.erenche.syncclipboard.common.model.*
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncOverviewTest {
    private val active = SyncOverview(
        running = true, enabled = true, configured = true, online = true,
        mobilePaused = false, screenPaused = false, batteryPaused = false,
        root = true, rootReady = true, rootVersion = null,
        connected = true, pushEnabled = true, pushConnected = true,
        error = null, uploadError = null, exhausted = false, historyEnabled = true,
        historyBusy = false, historyError = null, pendingUploads = null, pendingDeletes = null,
        uploadedAt = 0, receivedAt = 0, historyAt = 0
    )
    @Test fun availabilityOverridesPreviousConnection() {
        assertEquals(SyncPhase.DISABLED, active.copy(enabled = false, online = false).phase)
        assertEquals(SyncPhase.OFFLINE, active.copy(online = false, error = "DNS").phase)
        assertEquals(SyncPhase.MOBILE, active.copy(mobilePaused = true, rootReady = false).phase)
        assertEquals(SyncPhase.ROOT_MISSING, active.copy(rootReady = false).phase)
        assertEquals(SyncPhase.AUTH, active.copy(error = "HTTP 401").phase)
        assertEquals(SyncPhase.RETRYING, active.copy(error = "DNS").phase)
        assertEquals(SyncPhase.POLLING, active.copy(pushConnected = false).phase)
        assertEquals(SyncPhase.PUSH, active.phase)
    }
}
