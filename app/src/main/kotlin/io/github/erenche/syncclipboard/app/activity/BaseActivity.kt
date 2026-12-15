package io.github.erenche.syncclipboard.app.activity

import android.content.Context
import android.os.Bundle
import android.os.Build
import io.github.erenche.syncclipboard.app.R
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import io.github.erenche.syncclipboard.app.util.AppLangUtils
import io.github.erenche.syncclipboard.app.util.AppThemeUtils
import io.github.erenche.syncclipboard.app.util.ThemeState
import io.github.erenche.syncclipboard.app.util.UiState

/**
 * BaseActivity — 所有 Activity 的基类。
 *
 * 提供通用的配置，如边缘到边缘显示、语言/区域设置、主题状态同步。
 */
open class BaseActivity : ComponentActivity() {

    private val internalPage get() = this !is MainActivity && this !is ShareActivity && this !is TransferActivity

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if (internalPage && Build.VERSION.SDK_INT < 34) {
            overridePendingTransition(R.anim.page_return, R.anim.page_depart)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLangUtils.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 手动强制深色主题时，若系统仍为浅色模式，窗口默认背景是浅色，
        // 启动闪屏到 Compose 首帧之间会出现白底闪烁。这里把窗口背景同步为深色。
        // （跟随系统模式由 values-night/themes.xml 自动适配，无需运行时处理）
        if (ThemeState.mode == AppThemeUtils.MODE_DARK) {
            window.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.rgb(16, 16, 18)
                )
            )
        }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (internalPage) {
            if (Build.VERSION.SDK_INT >= 34) {
                overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.page_arrive, R.anim.page_recede)
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.page_return, R.anim.page_depart)
            } else if (savedInstanceState == null) {
                @Suppress("DEPRECATION")
                overridePendingTransition(R.anim.page_arrive, R.anim.page_recede)
            }
        }
        // 同步主题状态，确保 Activity 重建后读取最新设置
        ThemeState.sync(this)
        // 同步界面状态（悬浮底栏/液态玻璃）
        UiState.sync(this)
    }
}
