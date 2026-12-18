package io.github.erenche.syncclipboard.app.util

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.erenche.syncclipboard.common.extensions.defaultSharedPreferences
import io.github.erenche.syncclipboard.common.extensions.editCommit

/**
 * 界面可观察状态单例（模糊 / 悬浮底栏 / 液态玻璃）。
 *
 * 模式与 [ThemeState] 一致：Compose state 驱动实时 recomposition，
 * 变更同时写入 SharedPreferences 持久化。
 */
object UiState {
    private const val KEY_BLUR = "ui_blur"
    private const val KEY_FLOATING_BOTTOM_BAR = "ui_floating_bottom_bar"
    private const val KEY_BOTTOM_BAR_BLUR = "ui_bottom_bar_blur"

    var asterBack by mutableStateOf(false)
        private set

    fun updateAsterBack(context: Context, enabled: Boolean) {
        context.defaultSharedPreferences.editCommit { putBoolean("aster_back_style", enabled) }
        asterBack = enabled
    }

    var panorama by mutableStateOf(true)
        private set
    var sceneRail by mutableStateOf(true)
        private set

    fun setPanoramaMode(context: Context, enabled: Boolean) {
        context.defaultSharedPreferences.editCommit { putBoolean("home_panorama", enabled) }
        panorama = enabled
    }

    fun toggleSceneRail(context: Context) {
        sceneRail = !sceneRail
        context.defaultSharedPreferences.editCommit { putBoolean("home_rail", sceneRail) }
    }

    var navigation by mutableStateOf(0)
        private set

    fun updateNavigation(context: Context, mode: Int) {
        navigation = mode.coerceIn(0, 2)
        context.defaultSharedPreferences.editCommit { putInt("navigation_mode", navigation) }
    }

    /** 常规底栏的模糊背景（设备不支持时自动降级为纯色） */
    var blur by mutableStateOf(true)
        private set

    /** 悬浮胶囊式底栏（关闭则使用常规 NavigationBar） */
    var floatingBottomBar by mutableStateOf(true)
        private set

    /** 悬浮底栏液态玻璃效果（设备不支持时自动降级为纯色） */
    var bottomBarBlur by mutableStateOf(true)
        private set

    /** 从 SharedPreferences 同步最新值。 */
    fun sync(context: Context) {
        asterBack = context.defaultSharedPreferences.getBoolean("aster_back_style", false)
        panorama = context.defaultSharedPreferences.getBoolean("home_panorama", true)
        sceneRail = context.defaultSharedPreferences.getBoolean("home_rail", true)
        navigation = context.defaultSharedPreferences.getInt("navigation_mode", 0).coerceIn(0, 2)
        blur = context.defaultSharedPreferences.getBoolean(KEY_BLUR, true)
        floatingBottomBar = context.defaultSharedPreferences.getBoolean(KEY_FLOATING_BOTTOM_BAR, true)
        bottomBarBlur = context.defaultSharedPreferences.getBoolean(KEY_BOTTOM_BAR_BLUR, true)
    }

    fun updateBlur(context: Context, enable: Boolean) {
        context.defaultSharedPreferences.editCommit { putBoolean(KEY_BLUR, enable) }
        blur = enable
    }

    fun updateFloatingBottomBar(context: Context, enable: Boolean) {
        context.defaultSharedPreferences.editCommit { putBoolean(KEY_FLOATING_BOTTOM_BAR, enable) }
        floatingBottomBar = enable
    }

    fun updateBottomBarBlur(context: Context, enable: Boolean) {
        context.defaultSharedPreferences.editCommit { putBoolean(KEY_BOTTOM_BAR_BLUR, enable) }
        bottomBarBlur = enable
    }
}
