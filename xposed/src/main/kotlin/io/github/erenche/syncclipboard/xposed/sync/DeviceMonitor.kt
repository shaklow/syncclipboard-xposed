package io.github.erenche.syncclipboard.xposed.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.common.model.ServerType
import io.github.erenche.syncclipboard.common.model.activeServer
import io.github.erenche.syncclipboard.common.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Reports Android device conditions. It never starts a client or performs server I/O. */
internal class DeviceMonitor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settings: () -> AppConfig,
    private val changed: (resumed: Boolean, reconnected: Boolean) -> Unit
) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val network = context.getSystemService(android.net.ConnectivityManager::class.java)
    @Volatile var online = true
        private set
    @Volatile var mobilePaused = false
        private set
    @Volatile var batteryPaused = false
        private set
    @Volatile var screenPaused = false
        private set
    val paused get() = mobilePaused || batteryPaused || screenPaused
    private var timer: Job? = null
    private var screenOffAt: Long? = null
    private var closed = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }
    private val callback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) = refresh()
        override fun onLost(network: android.net.Network) = refresh()
        override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) = refresh()
    }

    fun start() {
        runCatching {
            context.registerReceiver(receiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            })
        }.onFailure { Logger.warn("DeviceMonitor", "Power receiver unavailable") }
        runCatching { network?.registerDefaultNetworkCallback(callback) }
            .onFailure { Logger.warn("DeviceMonitor", "Network callback unavailable") }
        refresh()
    }

    @Synchronized
    fun refresh() {
        if (closed) return
        val wasPaused = paused
        val wasOnline = online
        val cfg = settings()
        val active = runCatching { network?.activeNetwork }.getOrNull()
        val wifi = active != null && runCatching {
            network?.getNetworkCapabilities(active)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        }.getOrNull() == true
        online = active != null
        val now = android.os.SystemClock.elapsedRealtime()
        if (power?.isInteractive == false) {
            if (screenOffAt == null) screenOffAt = now
        } else screenOffAt = null
        val condition = DevicePolicy.evaluate(cfg, wifi, power?.isPowerSaveMode == true, screenOffAt?.let { now - it })
        mobilePaused = condition.mobile
        batteryPaused = condition.battery
        screenPaused = condition.screen
        timer?.cancel()
        timer = condition.delayMs?.let { remaining -> scope.launch { delay(remaining); refresh() } }
        if (wasPaused != paused || wasOnline != online) changed(wasPaused && !paused, !wasOnline && online)
    }

    @Synchronized
    fun close() {
        closed = true
        timer?.cancel()
        runCatching { context.unregisterReceiver(receiver) }
        runCatching { network?.unregisterNetworkCallback(callback) }
    }
}

internal data class DevicePolicy(val mobile: Boolean, val battery: Boolean, val screen: Boolean, val delayMs: Long?) {
    companion object {
        fun evaluate(config: AppConfig, wifi: Boolean, saving: Boolean, screenOffMs: Long?): DevicePolicy {
            if (!config.enableAutoSync) return DevicePolicy(false, false, false, null)
            val delay = config.screenOffDisconnectDelaySec.takeIf {
                it > 0 && config.enableSignalRPush && config.activeServer()?.type == ServerType.syncclipboard
            }?.let { it * 1000L }
            val remaining = if (screenOffMs != null && delay != null) delay - screenOffMs else null
            val screen = screenOffMs != null && (config.stopPollingOnScreenOff || (remaining != null && remaining <= 0))
            return DevicePolicy(config.disconnectOnMobileData && !wifi, config.stopPollingOnBatterySaver && saving,
                screen, remaining?.takeIf { it > 0 && !screen })
        }
    }
}
