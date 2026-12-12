package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.model.*
import org.junit.Assert.*
import org.junit.Test

class BridgeConfigTest {
    private val server = ServerConfig(ServerType.s3, "private", "https://example.test",
        "username", "password", "region", "bucket", "prefix", true)
    private val config = AppConfig(servers = listOf(server.copy(url = "https://other.test"), server),
        activeServerIndex = 1, useRootNetworkModule = true)

    @Test fun onlyActiveOpaqueReferenceReachesHook() {
        val projected = config.forClipboardBridge()
        assertEquals(listOf(ServerConfig(type = server.type, url = "module://${server.storageKey()}")), projected.servers)
        assertEquals(config.serverStorageKey(), projected.bridgeKey())
        assertEquals(projected, projected.forClipboardBridge())
        assertNotEquals(projected.bridgeKey(), config.copy(activeServerIndex = 0).forClipboardBridge().bridgeKey())
    }

    @Test fun ordinaryModeRetainsItsConfiguration() {
        val ordinary = config.copy(useRootNetworkModule = false)
        assertSame(ordinary, ordinary.forClipboardBridge())
        assertEquals(ordinary.serverStorageKey(), ordinary.bridgeKey())
    }

    @Test fun unconfiguredHookHasNoServer() {
        val empty = config.copy(activeServerIndex = -1).forClipboardBridge()
        assertEquals("local", empty.bridgeKey())
        assertTrue(empty.servers.isEmpty())
    }
}
