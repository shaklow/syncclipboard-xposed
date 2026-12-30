package io.github.erenche.syncclipboard.app.tile

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.activity.QuickClipboardSheetActivity
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.model.ClipboardContentType
import io.github.erenche.syncclipboard.common.model.ProfileDto
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.common.util.SafeDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * 快捷设置磁贴 — 拉起半屏浮窗 [QuickClipboardSheetActivity]，快速查看/分享/复制/保存远端剪贴板内容。
 *
 * - 下拉控制中心时，在副标题展示当前远端最新内容的摘要（如「图片 · xxx.png」）。
 * - 点击磁贴：收起通知栏并拉起半屏浮窗（Android 14+ 使用 PendingIntent 版本，锁屏时先请求解锁）。
 */
class QuickClipboardTileService : TileService() {

    companion object {
        private const val TAG = "QuickClipboardTile"
        private const val REQUEST_CODE_OPEN_SHEET = 1002
        private val json = Json { ignoreUnknownKeys = true }
    }

    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        updateTileDisplay(subtitle = getString(R.string.tile_quick_clipboard_subtitle_default))
        refreshJob?.cancel()
        refreshJob = tileScope.launch {
            val subtitle = fetchCachedSubtitle()
            updateTileDisplay(subtitle = subtitle)
        }
    }

    override fun onStopListening() {
        refreshJob?.cancel()
        refreshJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        tileScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { launchQuickSheet() }
        } else {
            launchQuickSheet()
        }
    }

    private fun launchQuickSheet() {
        val intent = Intent(this, QuickClipboardSheetActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        try {
            val wrapper = PendingIntentActivityWrapper(
                this,
                REQUEST_CODE_OPEN_SHEET,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT,
                false,
            )
            TileServiceCompat.startActivityAndCollapse(this, wrapper)
        } catch (e: Exception) {
            Logger.warn(TAG, "Failed to launch quick clipboard sheet: ${SafeDiagnostics.failure(e)}")
        }
    }

    private suspend fun fetchCachedSubtitle(): String {
        val fallback = getString(R.string.tile_quick_clipboard_subtitle_default)
        return try {
            val bundle = SyncClipboardBridge.with(this)
                .to(PackageNames.SYSTEM_UI)
                .key(BridgeKeys.GET_CURRENT_CLIPBOARD)
                .payload(Bundle().apply { putBoolean("forceFetch", false) })
                .await(timeout = 1500)
            val profileJson = bundle.getString("profile") ?: return fallback
            val profile = json.decodeFromString(ProfileDto.serializer(), profileJson)
            formatSubtitle(profile)
        } catch (_: Exception) {
            fallback
        }
    }

    private fun formatSubtitle(profile: ProfileDto): String {
        val typeLabel = when (profile.type) {
            ClipboardContentType.Image -> getString(R.string.type_image)
            ClipboardContentType.File -> getString(R.string.type_file)
            ClipboardContentType.Group -> getString(R.string.type_group)
            ClipboardContentType.Text -> getString(R.string.type_text)
        }
        val detail = when (profile.type) {
            ClipboardContentType.Image,
            ClipboardContentType.File -> profile.dataName?.takeIf { it.isNotBlank() }
            ClipboardContentType.Group -> {
                val count = profile.text.lineSequence().count { it.isNotBlank() }
                if (count > 0) getString(R.string.quick_sheet_group_count, count) else profile.dataName
            }
            ClipboardContentType.Text -> profile.text.replace('\n', ' ').trim().takeIf { it.isNotEmpty() }
        }
        return if (detail.isNullOrBlank()) {
            typeLabel
        } else {
            val clipped = if (detail.length > 16) detail.take(15) + "…" else detail
            "$typeLabel · $clipped"
        }
    }

    private fun updateTileDisplay(subtitle: String) {
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_quick_clipboard)
        tile.subtitle = subtitle
        tile.updateTile()
    }
}
