package io.github.erenche.syncclipboard.app.activity

import android.content.Context
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.viewmodel.MainViewModel
import io.github.erenche.syncclipboard.common.model.SyncOverview
import io.github.erenche.syncclipboard.common.model.SyncPhase
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.common.model.ServerType
import io.github.erenche.syncclipboard.common.model.activeServer
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun SyncPhase.label() = when (this) {
    SyncPhase.STOPPED -> R.string.sync_status_stopped
    SyncPhase.DISABLED -> R.string.diag_disabled
    SyncPhase.UNCONFIGURED -> R.string.diag_unconfigured
    SyncPhase.OFFLINE -> R.string.diag_offline
    SyncPhase.MOBILE -> R.string.diag_mobile
    SyncPhase.SCREEN -> R.string.diag_screen
    SyncPhase.BATTERY -> R.string.diag_battery
    SyncPhase.ROOT_MISSING -> R.string.diag_root_missing
    SyncPhase.AUTH -> R.string.diag_auth
    SyncPhase.FAILED -> R.string.diag_failed
    SyncPhase.RETRYING -> R.string.diag_retrying
    SyncPhase.CONNECTING -> R.string.diag_connecting
    SyncPhase.POLLING -> R.string.diag_polling
    SyncPhase.PUSH -> R.string.diag_push
}

private fun Context.failure(code: String) = when (code) {
    "DNS" -> getString(R.string.diag_dns)
    "TLS" -> getString(R.string.diag_tls)
    "NETWORK" -> getString(R.string.diag_network)
    "TIMEOUT" -> getString(R.string.diag_timeout)
    "PARTIAL" -> getString(R.string.diag_partial)
    else -> if (code.matches(Regex("HTTP [1-5][0-9]{2}"))) code else getString(R.string.diag_request)
}

internal fun SyncOverview.details(context: Context): List<Pair<String, String>> = with(context) {
    val time = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    fun stamp(ms: Long) = if (ms > 0) time.format(Instant.ofEpochMilli(ms)) else "—"
    val paused = phase in setOf(SyncPhase.MOBILE, SyncPhase.SCREEN, SyncPhase.BATTERY, SyncPhase.DISABLED)
    fun connection(active: Boolean) = getString(when {
        paused -> R.string.diag_server_idle
        active && online -> R.string.diag_ok
        else -> R.string.diag_disconnected
    })
    buildList {
        if (root) add(getString(R.string.diag_root) to when (rootReady) {
            null -> "—"
            false -> getString(R.string.diag_disconnected)
            true -> listOfNotNull(getString(R.string.diag_ok), rootVersion).joinToString(" · ")
        })
        add(getString(R.string.diag_server) to (error?.takeUnless { paused }?.let { failure(it) } ?: connection(connected)))
        add("SignalR" to if (pushEnabled) connection(pushConnected) else getString(R.string.diag_off))
        add(getString(R.string.diag_history) to when {
            !historyEnabled -> getString(R.string.diag_off)
            historyBusy -> getString(R.string.diag_busy)
            historyError != null -> failure(checkNotNull(historyError))
            historyAt > 0 -> getString(R.string.diag_completed)
            else -> getString(R.string.diag_pending)
        })
        uploadError?.let { add(getString(R.string.diag_upload_error) to failure(it)) }
        add(getString(R.string.diag_uploads) to (pendingUploads?.toString() ?: "—"))
        add(getString(R.string.diag_deletes) to (pendingDeletes?.toString() ?: "—"))
        add(getString(R.string.diag_uploaded) to stamp(uploadedAt))
        add(getString(R.string.diag_received) to stamp(receivedAt))
        add(getString(R.string.diag_synced) to stamp(historyAt))
    }
}

@Composable
internal fun StatusCard(viewModel: MainViewModel, config: AppConfig, showCover: Boolean) {
    val active by viewModel.isModuleActive
    val status by viewModel.overview
    val context = LocalContext.current
    val data = status
    val phase = data?.phase
    var expanded by rememberSaveable { mutableStateOf(false) }
    val colors = MiuixTheme.colorScheme
    val title = when {
        phase != null -> phase.label()
        !viewModel.statusChecked.value -> R.string.sync_status_checking
        viewModel.legacyEngine.value -> R.string.diag_reload
        else -> R.string.sync_status_unavailable
    }
    val accent = when (phase) {
        SyncPhase.POLLING, SyncPhase.PUSH -> Color(0xFF249B70)
        SyncPhase.FAILED, SyncPhase.AUTH, SyncPhase.ROOT_MISSING -> colors.error
        SyncPhase.STOPPED, SyncPhase.DISABLED, SyncPhase.UNCONFIGURED, null -> colors.onSurface.copy(alpha = .5f)
        SyncPhase.SCREEN, SyncPhase.BATTERY, SyncPhase.MOBILE -> Color(0xFFED8734)
        else -> Color(0xFFE6B035)
    }
    Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth()
        .clickable(enabled = data != null) { expanded = !expanded }.animateContentSize()) {
        if (showCover) Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp))) {
            CoverArt(Modifier.fillMaxWidth().height(162.dp).measureCover())
            ServerBadge(config, Modifier.align(Alignment.BottomStart))
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(30.dp).background(accent.copy(alpha = .15f), CircleShape), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(12.dp).background(accent, CircleShape))
                }
                Spacer(Modifier.width(10.dp))
                Text(stringResource(title), modifier = Modifier.weight(1f), fontSize = 24.sp, lineHeight = 29.sp,
                    fontWeight = FontWeight.Bold, color = colors.onSurface)
                if (data != null) Text(stringResource(if (expanded) R.string.diag_collapse else R.string.diag_details),
                    color = colors.primary, fontSize = 14.sp)
            }
            Spacer(Modifier.height(7.dp))
            val module = stringResource(if (active) R.string.diag_active else R.string.diag_inactive)
            val mode = when {
                data == null -> ""
                !data.root -> stringResource(R.string.diag_direct)
                else -> listOfNotNull("Root", data.rootVersion).joinToString(" ")
            }
            Text(listOf("LSPosed $module", mode).filter { it.isNotEmpty() }.joinToString("   ·   "),
                color = colors.onSurface.copy(alpha = .7f), fontSize = 13.sp)
            if (data != null) {
                val issues = listOfNotNull(
                    data.error?.takeIf { phase == SyncPhase.RETRYING || phase == SyncPhase.FAILED }?.let { context.failure(it) },
                    data.uploadError?.let { stringResource(R.string.diag_upload_error) + " · " + context.failure(it) },
                    data.historyError?.takeIf { data.historyEnabled && !data.historyBusy }?.let {
                        stringResource(R.string.diag_history) + " · " + context.failure(it)
                    }
                )
                if (!expanded && issues.isNotEmpty()) Text(issues.joinToString("  /  "), color = colors.error, fontSize = 13.sp)
                if (expanded) data.details(context).forEach { (key, value) ->
                    Row(Modifier.fillMaxWidth().padding(top = 9.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(key, fontSize = 14.sp, color = colors.onSurface.copy(alpha = .7f))
                        Text(value, fontSize = 14.sp, color = colors.onSurface)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ServerBadge(config: AppConfig, modifier: Modifier) {
    val colors = MiuixTheme.colorScheme
    val type = config.activeServer()?.type ?: return
    val protocol = when (type) {
        ServerType.syncclipboard -> R.string.server_type_syncclipboard
        ServerType.webdav -> R.string.server_type_webdav
        ServerType.s3 -> R.string.server_type_s3
    }
    Text(stringResource(protocol), fontSize = 12.sp, color = colors.onSurface,
        modifier = modifier.padding(10.dp).background(colors.surface.copy(alpha = .88f), CircleShape)
            .padding(horizontal = 12.dp, vertical = 5.dp))
}
