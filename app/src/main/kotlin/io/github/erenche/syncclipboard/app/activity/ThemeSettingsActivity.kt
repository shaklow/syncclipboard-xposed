package io.github.erenche.syncclipboard.app.activity

import android.app.Activity
import android.content.Context
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.compose.AppToolBarListContainer
import io.github.erenche.syncclipboard.app.util.AppThemeUtils
import io.github.erenche.syncclipboard.app.util.ThemeColor
import io.github.erenche.syncclipboard.app.util.ThemeState
import io.github.erenche.syncclipboard.app.util.UiState
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

class ThemeSettingsActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            if (intent.getBooleanExtra("colours", false)) ColourScreen { finish() }
            else PageHost { ThemeSettingsScreen() }
        }
    }
}

@Composable
fun ThemeSettingsScreen(
    bottomPadding: Dp = 0.dp,
    canBack: Boolean = true,
) {
    val context = LocalContext.current
    val openPage = pageLauncher()

    val modeItems = listOf(
        stringResource(R.string.option_theme_system),
        stringResource(R.string.option_theme_light),
        stringResource(R.string.option_theme_dark),
    )
    val currentMode = ThemeState.mode


    AppToolBarListContainer(
        title = stringResource(R.string.setting_theme_settings),
        canBack = canBack,
        onBack = pageBack(),
        bottomPadding = bottomPadding,
    ) {
        item("cover") { CoverPreferences() }
        // ── 主题模式（沿用原设置页的下拉样式）──────────────────
        item("mode") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .fillMaxWidth()
            ) {
                OverlayDropdownPreference(
                    title = stringResource(R.string.setting_theme_mode),
                    items = modeItems,
                    selectedIndex = currentMode.coerceIn(0, 2),
                    onSelectedIndexChange = { index ->
                        ThemeState.updateMode(context, index)
                    },
                )
            }
        }

        item("palette") {
            Card(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth()) {
                top.yukonga.miuix.kmp.preference.ArrowPreference(
                    title = stringResource(R.string.palette_screen), summary = themeSummary(context),
                    onClick = {
                        openPage(android.content.Intent(context, ThemeSettingsActivity::class.java)
                            .putExtra("colours", true))
                    }
                )
            }
        }

        // ── 底栏样式（与主题同属外观设置）────────────────────
        item("bottom_bar") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .fillMaxWidth()
            ) {
                SwitchPreference(
                    title = stringResource(R.string.panorama),
                    summary = stringResource(R.string.panorama_hint),
                    checked = UiState.panorama,
                    onCheckedChange = { UiState.setPanoramaMode(context, it) }
                )
                if (android.os.Build.VERSION.SDK_INT >= 34) OverlayDropdownPreference(
                    title = stringResource(R.string.predict_back),
                    items = listOf(stringResource(R.string.back_system), stringResource(R.string.back_continuity)),
                    selectedIndex = if (UiState.asterBack) 1 else 0,
                    onSelectedIndexChange = { UiState.updateAsterBack(context, it == 1) }
                )
                if (!UiState.panorama) OverlayDropdownPreference(
                    title = stringResource(R.string.nav_placement),
                    items = listOf(stringResource(R.string.nav_auto), stringResource(R.string.nav_bottom), stringResource(R.string.nav_side)),
                    selectedIndex = UiState.navigation,
                    onSelectedIndexChange = { UiState.updateNavigation(context, it) }
                )
                SwitchPreference(
                    title = stringResource(R.string.setting_blur),
                    summary = stringResource(R.string.setting_blur_summary),
                    checked = UiState.blur,
                    onCheckedChange = { UiState.updateBlur(context, it) }
                )
                if (!UiState.panorama) SwitchPreference(
                    title = stringResource(R.string.setting_floating_bottom_bar),
                    summary = stringResource(R.string.setting_floating_bottom_bar_summary),
                    checked = UiState.floatingBottomBar,
                    onCheckedChange = { UiState.updateFloatingBottomBar(context, it) }
                )
                // 液态玻璃仅在悬浮底栏开启时可用
                AnimatedVisibility(visible = UiState.panorama || UiState.floatingBottomBar) {
                    SwitchPreference(
                        title = stringResource(R.string.setting_bottom_bar_blur),
                        summary = stringResource(R.string.setting_bottom_bar_blur_summary),
                        checked = UiState.bottomBarBlur,
                        onCheckedChange = { UiState.updateBottomBarBlur(context, it) }
                    )
                }
            }
        }
    }
}

/** 当前主题摘要（设置页入口 summary 用） */
fun themeSummary(context: Context): String {
    val mode = when (ThemeState.mode) {
        AppThemeUtils.MODE_LIGHT -> context.getString(R.string.option_theme_light)
        AppThemeUtils.MODE_DARK -> context.getString(R.string.option_theme_dark)
        else -> context.getString(R.string.option_theme_system)
    }
    val colorPart = if (ThemeState.monetEnabled) {
        val name = if (ThemeState.fromCover) {
            context.getString(R.string.source_home)
        } else if (ThemeState.keyColor == 0) {
            context.getString(R.string.source_system)
        } else {
            val color = ThemeColor.entries.firstOrNull { it.argb == ThemeState.keyColor }
            if (color != null) {
                when (color) {
                    ThemeColor.RED -> context.getString(R.string.color_red)
                    ThemeColor.PINK -> context.getString(R.string.color_pink)
                    ThemeColor.PURPLE -> context.getString(R.string.color_purple)
                    ThemeColor.DEEP_PURPLE -> context.getString(R.string.color_deep_purple)
                    ThemeColor.INDIGO -> context.getString(R.string.color_indigo)
                    ThemeColor.BLUE -> context.getString(R.string.color_blue)
                    ThemeColor.CYAN -> context.getString(R.string.color_cyan)
                    ThemeColor.TEAL -> context.getString(R.string.color_teal)
                    ThemeColor.GREEN -> context.getString(R.string.color_green)
                    ThemeColor.YELLOW -> context.getString(R.string.color_yellow)
                    ThemeColor.AMBER -> context.getString(R.string.color_amber)
                    ThemeColor.ORANGE -> context.getString(R.string.color_orange)
                    ThemeColor.BROWN -> context.getString(R.string.color_brown)
                    ThemeColor.BLUE_GREY -> context.getString(R.string.color_blue_grey)
                    ThemeColor.SAKURA -> context.getString(R.string.color_sakura)
                    ThemeColor.DEFAULT -> context.getString(R.string.color_default)
                }
            } else {
                context.getString(R.string.cover_custom)
            }
        }
        "${context.getString(R.string.settings_monet)} · $name"
    } else {
        context.getString(R.string.color_default)
    }
    return "$mode · $colorPart"
}
