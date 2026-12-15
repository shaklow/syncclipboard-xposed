package io.github.erenche.syncclipboard.xposed.sync

import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.common.model.ServerConfig
import io.github.erenche.syncclipboard.common.model.ServerType
import org.junit.Assert.assertEquals
import org.junit.Test

class DevicePolicyTest {
    private val server = ServerConfig(type = ServerType.syncclipboard, url = "https://example.test")
    private val config = AppConfig(
        servers = listOf(server), activeServerIndex = 0, enableAutoSync = true,
        enableSignalRPush = true, disconnectOnMobileData = true, stopPollingOnBatterySaver = true,
        screenOffDisconnectDelaySec = 10
    )
    private val clear = DevicePolicy(false, false, false, null)

    @Test fun disabledSyncClearsPausesAndTimer() {
        val disabled = config.copy(enableAutoSync = false, stopPollingOnScreenOff = true)
        assertEquals(clear, DevicePolicy.evaluate(disabled, false, true, 500L))
    }

    @Test fun pausesAreIndependentInBothModes() {
        for (root in listOf(true, false)) {
            val settings = config.copy(useRootNetworkModule = root)
            assertEquals(clear.copy(mobile = true, battery = true), DevicePolicy.evaluate(settings, false, true, null))
            assertEquals(clear.copy(battery = true), DevicePolicy.evaluate(settings, true, true, null))
            assertEquals(clear, DevicePolicy.evaluate(settings, true, false, null))
        }
    }

    @Test fun screenDelayUsesElapsedTimeAndClearsOnWake() {
        assertEquals(clear.copy(delayMs = 1L), DevicePolicy.evaluate(config, true, false, 9999L))
        assertEquals(clear.copy(screen = true), DevicePolicy.evaluate(config, true, false, 10000L))
        assertEquals(clear, DevicePolicy.evaluate(config, true, false, null))
    }

    @Test fun delayOnlyAppliesToOfficialPush() {
        val webdav = config.copy(servers = listOf(server.copy(type = ServerType.webdav)))
        for (settings in listOf(webdav, config.copy(enableSignalRPush = false), config.copy(screenOffDisconnectDelaySec = 0))) {
            assertEquals(clear, DevicePolicy.evaluate(settings, true, false, 15000L))
            assertEquals(clear.copy(screen = true), DevicePolicy.evaluate(
                settings.copy(stopPollingOnScreenOff = true), true, false, 0L
            ))
        }
    }
}
