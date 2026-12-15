package io.github.erenche.syncclipboard.app.activity

import io.github.erenche.syncclipboard.common.model.AppConfig
import org.junit.Assert.*
import org.junit.Test

class HomeControlsTest {
    @Test fun accentIsAlwaysOpaqueAndRequiresSixHexDigits() {
        assertEquals(0xFF12ABEF.toInt(), parseAccent("#12abEF"))
        assertEquals(0xFF000000.toInt(), parseAccent("000000"))
        assertNull(parseAccent("#fff"))
        assertNull(parseAccent("FF112233"))
        assertNull(parseAccent("ffg012"))
    }

    @Test fun autoLayoutFollowsWindow() {
        assertFalse(useSideTabs(0, 599f))
        assertTrue(useSideTabs(0, 600f))
        assertFalse(useSideTabs(1, 840f))
        assertTrue(useSideTabs(2, 360f))
    }

    @Test fun switchingOffAlsoStopsBothDirections() {
        val config = AppConfig(enableAutoSync = true, enableBackgroundUpload = true, enableBackgroundDownload = true)
        assertEquals(config.copy(enableAutoSync = false, enableBackgroundUpload = false, enableBackgroundDownload = false),
            config.withAutoSync(false))
        assertEquals(config, config.withAutoSync(false).withAutoSync(true))
    }

    @Test fun enablingKeepsAnExistingOneWayConfiguration() {
        val config = AppConfig(enableAutoSync = false, enableBackgroundUpload = false,
            enableBackgroundDownload = true, useRootNetworkModule = true)
        assertEquals(config.copy(enableAutoSync = true), config.withAutoSync(true))
    }
}
