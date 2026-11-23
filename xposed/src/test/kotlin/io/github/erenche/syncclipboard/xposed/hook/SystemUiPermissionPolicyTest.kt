package io.github.erenche.syncclipboard.xposed.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemUiPermissionPolicyTest {
    @Test fun appendsTheInternetBitOnlyWhenEnabled() {
        assertEquals(4, SystemUiPermissionPolicy.supplementMask(0, true))
        assertEquals(12, SystemUiPermissionPolicy.supplementMask(8, true))
        assertEquals(4, SystemUiPermissionPolicy.supplementMask(4, true))
        assertEquals(0, SystemUiPermissionPolicy.supplementMask(0, false))
        assertEquals(8, SystemUiPermissionPolicy.supplementMask(8, false))
    }

    @Test fun keepsUninstalledMasks() {
        assertEquals(-1, SystemUiPermissionPolicy.supplementMask(-1, true))
    }

    @Test fun matchesBothAppIdAndFullUidKeys() {
        assertTrue(SystemUiPermissionPolicy.isTargetUid(338, 338))
        // user 1 的完整 uid 形式
        assertTrue(SystemUiPermissionPolicy.isTargetUid(100338, 338))
        // 10338 是另一个 appId（SystemUI 自己），不能匹配 appId 338
        assertFalse(SystemUiPermissionPolicy.isTargetUid(10338, 338))
        assertFalse(SystemUiPermissionPolicy.isTargetUid(339, 338))
        assertFalse(SystemUiPermissionPolicy.isTargetUid(-1, 338))
        assertFalse(SystemUiPermissionPolicy.isTargetUid(338, -1))
    }

    // Android 17 / android17-release: PERMISSION_BIT_NO_INTERNET 表示禁止。
    private val noInternetModel = SystemUiPermissionPolicy.ChunkBits(localNetwork = 1, noInternet = 4)
    // 部分 17.x 模块使用正向 INTERNET 位。
    private val positiveInternetModel = SystemUiPermissionPolicy.ChunkBits(localNetwork = 1, internet = 4)

    @Test fun keepsOtherChunkBitsWhenClearingNoInternet() {
        // 96 = INTERACT_ACROSS_USERS_FULL | INTERACT_ACROSS_USERS_OR_PROFILES
        assertEquals(97, SystemUiPermissionPolicy.adjustChunk(
            96, noInternetModel, lanEnabled = true, internetEnabled = true))
        assertEquals(96, SystemUiPermissionPolicy.adjustChunk(
            96, noInternetModel, lanEnabled = false, internetEnabled = true))
        // 100 = 96 + NO_INTERNET -> 清掉 4，保留 96
        assertEquals(96, SystemUiPermissionPolicy.adjustChunk(
            100, noInternetModel, lanEnabled = false, internetEnabled = true))
        // 关闭兼容时不改动原值
        assertEquals(100, SystemUiPermissionPolicy.adjustChunk(
            100, noInternetModel, lanEnabled = false, internetEnabled = false))
        // 已卸载/无效值保持原样
        assertEquals(-1, SystemUiPermissionPolicy.adjustChunk(
            -1, noInternetModel, lanEnabled = true, internetEnabled = true))
    }

    @Test fun setsPositiveInternetBitAndPreservesOtherBits() {
        assertEquals(101, SystemUiPermissionPolicy.adjustChunk(
            96, positiveInternetModel, lanEnabled = true, internetEnabled = true))
        assertEquals(5, SystemUiPermissionPolicy.adjustChunk(
            0, positiveInternetModel, lanEnabled = true, internetEnabled = true))
        assertEquals(1, SystemUiPermissionPolicy.adjustChunk(
            0, positiveInternetModel, lanEnabled = true, internetEnabled = false))
        assertEquals(0, SystemUiPermissionPolicy.adjustChunk(
            0, positiveInternetModel, lanEnabled = false, internetEnabled = false))
    }

    @Test fun trafficMaskSupplementKeepsUpdateStats() {
        // 旧 appId 表: INTERNET = 4, ACCESS_LOCAL_NETWORK = 8 为例
        assertEquals(12, SystemUiPermissionPolicy.adjustTraffic(
            8, internetBit = 4, localNetworkBit = 0, lanEnabled = false, internetEnabled = true))
        assertEquals(13, SystemUiPermissionPolicy.adjustTraffic(
            8, internetBit = 4, localNetworkBit = 1, lanEnabled = true, internetEnabled = true))
        assertEquals(-1, SystemUiPermissionPolicy.adjustTraffic(
            -1, internetBit = 4, localNetworkBit = 1, lanEnabled = true, internetEnabled = true))
        assertEquals(0, SystemUiPermissionPolicy.adjustTraffic(
            0, internetBit = 4, localNetworkBit = 1, lanEnabled = false, internetEnabled = false))
    }
}
