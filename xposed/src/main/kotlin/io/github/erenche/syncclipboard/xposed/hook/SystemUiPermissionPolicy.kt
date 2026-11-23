package io.github.erenche.syncclipboard.xposed.hook

/**
 * INTERNET 补权的纯逻辑：netd uid 权限表与进程补充组。
 *
 * netd AIDL 的 [TRAFFIC_PERMISSION_INTERNET] 自 Android 9 冻结为 4；
 * `PermissionMonitor` 用同一个值判断 appId 是否允许创建 INET socket。
 *
 * Android 17 的 uid-chunk 表使用另一套位定义（见 `UidPermissionChunk`）：
 * - 旧版本：`NO_INTERNET` 位存在时表示禁止，清掉该位才允许联网；
 * - 部分版本：存在正向 `INTERNET` 位，置位才允许联网。
 * 因此 [adjustChunk] 同时兼容两种模型，并保留原值的其他权限位。
 */
internal object SystemUiPermissionPolicy {
    const val TRAFFIC_PERMISSION_INTERNET = 4
    const val PER_USER_RANGE = 100_000

    /** `UidPermissionChunk` 中与 SystemUI 相关的位；0 表示该 ROM 上不存在该位。 */
    data class ChunkBits(
        val localNetwork: Int,
        val internet: Int = 0,
        val noInternet: Int = 0,
    )

    /** 兼容 appId（338）与完整 uid（10338）两种键，负值（已卸载）不算目标。 */
    fun isTargetUid(key: Int, appId: Int): Boolean =
        key >= 0 && appId >= 0 && key % PER_USER_RANGE == appId

    /** 只对非负掩码追加 INTERNET 位；`PERMISSION_UNINSTALLED(-1)` 保持原样。 */
    fun supplementMask(original: Int, enabled: Boolean): Int =
        if (enabled && original >= 0) original or TRAFFIC_PERMISSION_INTERNET else original

    /**
     * 合并 uid-chunk 权限位。
     * - `internet` 存在时置位（正向模型）；
     * - `noInternet` 存在时清位（NO_INTERNET 模型）；
     * - `localNetwork` 按局域网开关置位；
     * - 其余位（UPDATE_DEVICE_STATS / LOOPBACK / INTERACT_ACROSS_USERS）原样保留。
     */
    fun adjustChunk(
        original: Int,
        bits: ChunkBits,
        lanEnabled: Boolean,
        internetEnabled: Boolean,
    ): Int {
        if (original < 0) return original
        var value = original
        if (internetEnabled) {
            if (bits.internet != 0) value = value or bits.internet
            if (bits.noInternet != 0) value = value and bits.noInternet.inv()
        }
        if (lanEnabled && bits.localNetwork != 0) value = value or bits.localNetwork
        return value
    }

    /** 旧 appId 流量表：按开关补 INTERNET / 局域网位，保留其他位。 */
    fun adjustTraffic(
        original: Int,
        internetBit: Int,
        localNetworkBit: Int,
        lanEnabled: Boolean,
        internetEnabled: Boolean,
    ): Int {
        var value = original
        if (value < 0) return value
        if (internetEnabled && internetBit != 0) value = value or internetBit
        if (lanEnabled && localNetworkBit != 0) value = value or localNetworkBit
        return value
    }
}
