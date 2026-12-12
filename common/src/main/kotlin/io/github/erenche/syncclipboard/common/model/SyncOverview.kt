package io.github.erenche.syncclipboard.common.model

import kotlinx.serialization.Serializable

enum class SyncPhase {
    STOPPED, DISABLED, UNCONFIGURED, OFFLINE, MOBILE, SCREEN, BATTERY, ROOT_MISSING,
    AUTH, FAILED, RETRYING, CONNECTING, POLLING, PUSH
}

/** Public diagnostics only. No server configuration, clipboard identifiers or file paths. */
@Serializable
data class SyncOverview(
    val running: Boolean, val enabled: Boolean, val configured: Boolean, val online: Boolean,
    val mobilePaused: Boolean, val screenPaused: Boolean, val batteryPaused: Boolean,
    val root: Boolean, val rootReady: Boolean?, val rootVersion: String?,
    val connected: Boolean, val pushEnabled: Boolean, val pushConnected: Boolean,
    val error: String?, val uploadError: String?, val exhausted: Boolean,
    val historyEnabled: Boolean, val historyBusy: Boolean, val historyError: String?,
    val pendingUploads: Int?, val pendingDeletes: Int?,
    val uploadedAt: Long, val receivedAt: Long, val historyAt: Long
) {
    val phase: SyncPhase get() = when {
        !running -> SyncPhase.STOPPED
        !enabled -> SyncPhase.DISABLED
        !configured -> SyncPhase.UNCONFIGURED
        !online -> SyncPhase.OFFLINE
        mobilePaused -> SyncPhase.MOBILE
        batteryPaused -> SyncPhase.BATTERY
        screenPaused -> SyncPhase.SCREEN
        root && rootReady == false -> SyncPhase.ROOT_MISSING
        error in listOf("HTTP 401", "HTTP 403") -> SyncPhase.AUTH
        exhausted -> SyncPhase.FAILED
        error != null || uploadError != null -> SyncPhase.RETRYING
        pushEnabled && pushConnected -> SyncPhase.PUSH
        connected -> SyncPhase.POLLING
        else -> SyncPhase.CONNECTING
    }
}
