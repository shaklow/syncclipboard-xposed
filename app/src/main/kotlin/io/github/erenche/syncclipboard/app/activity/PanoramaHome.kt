package io.github.erenche.syncclipboard.app.activity

import android.content.Intent
import android.graphics.Bitmap
import android.os.BatteryManager
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.util.UiState
import io.github.erenche.syncclipboard.common.model.AppConfig
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.time.LocalTime
import java.time.format.DateTimeFormatter

@Composable
internal fun PanoramaHome(
    config: AppConfig,
    visibility: State<Float>,
    select: (Int) -> Unit,
    tools: @Composable () -> Unit,
    refreshing: Boolean,
    refresh: () -> Unit,
    content: LazyListScope.() -> Unit
) {
    val photo = rememberCover()
    val colors = MiuixTheme.colorScheme
    val list = rememberLazyListState()
    val railWidth by animateDpAsState(if (UiState.sceneRail) 62.dp else 0.dp, label = "rail")
    Box(Modifier.fillMaxSize()) {
        CoverArt(Modifier.matchParentSize().then(if (UiState.blur) Modifier.blur(28.dp) else Modifier), photo)
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
            listOf(Color.Black.copy(alpha = .54f), Color.Black.copy(alpha = .18f))
        )))
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            val wide = maxWidth >= 660.dp && maxWidth > maxHeight
            val height = (maxHeight * .53f).coerceIn(190.dp, 510.dp)
            if (railWidth > 0.dp) SceneRail(visibility, select, maxHeight.value >= 450f)
            Row(Modifier.fillMaxSize().padding(start = railWidth, top = 6.dp, bottom = 6.dp)
                .clip(RoundedCornerShape(topStart = 26.dp, bottomStart = 26.dp))
                .background(colors.surface)) {
                if (wide) {
                    SceneCover(config, photo, tools, Modifier.weight(.44f).fillMaxHeight().padding(12.dp))
                }
                PullToRefresh(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    isRefreshing = refreshing,
                    onRefresh = refresh,
                    pullToRefreshState = rememberPullToRefreshState()
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(), state = list,
                        contentPadding = PaddingValues(top = 10.dp, bottom = 8.dp),
                        overscrollEffect = null
                    ) {
                        if (!wide) item("panorama") {
                            SceneCover(config, photo, tools,
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(height))
                        }
                        content()
                    }
                }
            }
        }
    }
}

@Composable
private fun SceneCover(config: AppConfig, photo: Bitmap?, tools: @Composable () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    Box(modifier.clip(RoundedCornerShape(22.dp))) {
        CoverArt(Modifier.matchParentSize().measureCover(), photo)
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, top = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { UiState.toggleSceneRail(context) },
                modifier = Modifier.background(colors.surface.copy(alpha = .76f), CircleShape)) {
                Icon(imageVector = if (UiState.sceneRail) Icons.Rounded.ChevronLeft else Icons.Rounded.Menu,
                    contentDescription = stringResource(R.string.toggle_rail), tint = colors.onSurface)
            }
            Box(Modifier.padding(end = 8.dp).background(colors.surface.copy(alpha = .76f), CircleShape)) {
                tools()
            }
        }
        ServerBadge(config, Modifier.align(Alignment.BottomStart))
    }
}

@Composable
private fun SceneRail(visibility: State<Float>, select: (Int) -> Unit, tall: Boolean) {
    val openPage = pageLauncher()
    val context = LocalContext.current
    Column(
        Modifier.width(62.dp).fillMaxHeight().graphicsLayer {
            alpha = visibility.value
            translationX = -size.width * (1f - visibility.value)
        }.verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (tall) {
            val clock by produceState(initialValue = LocalTime.now()) {
                while (true) {
                    value = LocalTime.now()
                    delay(60_000L - System.currentTimeMillis() % 60_000L)
                }
            }
            val pattern = if (android.text.format.DateFormat.is24HourFormat(context)) "HH" else "hh"
            Text(clock.format(DateTimeFormatter.ofPattern(pattern)), fontSize = 29.sp, lineHeight = 31.sp,
                fontWeight = FontWeight.Light, color = Color.White)
            Text(clock.format(DateTimeFormatter.ofPattern("mm")), fontSize = 29.sp, lineHeight = 31.sp,
                fontWeight = FontWeight.Medium, color = Color.White)
            val battery = remember(clock.minute) {
                context.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            }
            if (battery != null && battery in 0..100) {
                Spacer(Modifier.height(12.dp))
                Icon(imageVector = Icons.Rounded.BatteryStd, contentDescription = null, tint = Color.White,
                    modifier = Modifier.size(18.dp))
                Text("$battery%", color = Color.White, fontSize = 11.sp)
            }
        }
        Spacer(Modifier.weight(1f))
        bottomTabs.forEachIndexed { index, tab ->
            if (index != 0) RailAction(tab) { select(index) }
        }
        RailAction(BottomTab(R.string.setting_theme_settings, Icons.Rounded.Palette)) {
            openPage(Intent(context, ThemeSettingsActivity::class.java))
        }
    }
}

@Composable
private fun RailAction(tab: BottomTab, action: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = action).padding(vertical = 13.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(imageVector = tab.icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(23.dp))
        Spacer(Modifier.height(5.dp))
        Text(stringResource(if (tab.labelRes == R.string.setting_theme_settings) R.string.setting_theme else tab.labelRes),
            fontSize = 11.sp, color = Color.White, maxLines = 1)
    }
}
