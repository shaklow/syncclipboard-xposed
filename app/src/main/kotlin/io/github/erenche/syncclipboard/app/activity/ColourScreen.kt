package io.github.erenche.syncclipboard.app.activity

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.erenche.syncclipboard.app.R
import io.github.erenche.syncclipboard.app.compose.AppToolBarListContainer
import io.github.erenche.syncclipboard.app.util.ThemeColor
import io.github.erenche.syncclipboard.app.util.ThemeState
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle

@Composable
internal fun ColourScreen(back: () -> Unit) {
    val context = LocalContext.current
    val monet = ThemeState.monetEnabled
    val custom = monet && !ThemeState.fromCover && ThemeState.keyColor != 0
    val card = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
    AppToolBarListContainer(title = stringResource(R.string.palette_screen), canBack = true, onBack = back) {
        item("preview") {
            SmallTitle(text = stringResource(R.string.preview_colors))
            Card(modifier = card) { ColourPreview() }
        }
        item("sources") {
            SmallTitle(text = stringResource(R.string.source_title))
            Card(modifier = card) {
                SourceRow(Icons.Rounded.AutoAwesome, R.string.source_original, null, !monet) {
                    ThemeState.updateMonet(context, false)
                }
                SourceRow(Icons.Rounded.Wallpaper, R.string.source_system, R.string.source_system_desc,
                    monet && ThemeState.keyColor == 0, Build.VERSION.SDK_INT >= 31) {
                    ThemeState.chooseSource(context, 0)
                }
                val available = ThemeState.coverSeed != 0
                SourceRow(Icons.Rounded.Landscape, R.string.source_home,
                    if (available) R.string.source_home_desc else R.string.source_missing,
                    monet && ThemeState.fromCover, available) {
                    ThemeState.chooseSource(context, ThemeState.coverSeed, cover = true)
                }
                SourceRow(Icons.Rounded.Palette, R.string.source_custom, R.string.source_custom_desc, custom) {
                    ThemeState.chooseSource(context, ThemeState.customSeed)
                }
                if (custom) ColourPicker()
            }
        }
        if (monet) item("options") {
            SmallTitle(text = stringResource(R.string.color_options))
            Card(modifier = card) {
                val styles = ThemePaletteStyle.entries
                OverlayDropdownPreference(
                    title = stringResource(R.string.settings_color_style),
                    items = styles.map { it.name },
                    selectedIndex = styles.indexOfFirst { it.name == ThemeState.paletteStyle }.coerceAtLeast(0),
                    onSelectedIndexChange = { ThemeState.updatePaletteStyle(context, styles[it].name) }
                )
                val specs = ThemeColorSpec.entries
                OverlayDropdownPreference(
                    title = stringResource(R.string.settings_color_spec),
                    items = specs.map { it.name.removePrefix("Spec") },
                    selectedIndex = specs.indexOfFirst { it.name == ThemeState.colorSpec }.coerceAtLeast(0),
                    onSelectedIndexChange = { ThemeState.updateColorSpec(context, specs[it].name) }
                )
            }
        }
        item { Spacer(Modifier.height(32.dp)) }
    }
}

@Composable
private fun ColourPreview() {
    val scheme = MiuixTheme.colorScheme
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(themeSummary(context), color = scheme.onSurface, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(scheme.primary, scheme.secondaryContainer, scheme.tertiaryContainer,
                scheme.errorContainer, scheme.surfaceContainerHigh).forEach {
                Box(Modifier.weight(1f).height(30.dp).background(it, RoundedCornerShape(9.dp)))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.weight(1f).height(40.dp).background(scheme.primary, CircleShape), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.color_primary), color = scheme.onPrimary, fontSize = 14.sp)
            }
            Box(Modifier.weight(1f).height(40.dp).background(scheme.secondaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.color_secondary), color = scheme.onSecondaryContainer, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun SourceRow(
    icon: ImageVector, title: Int, summary: Int?, selected: Boolean, enabled: Boolean = true, select: () -> Unit
) {
    val scheme = MiuixTheme.colorScheme
    val tint = if (selected) scheme.primary else scheme.onSurface.copy(alpha = if (enabled) 1f else .45f)
    Row(Modifier.fillMaxWidth().selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = select).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(imageVector = icon, contentDescription = null, tint = tint)
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), color = tint, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            if (summary != null) Text(stringResource(summary), fontSize = 13.sp, color = scheme.onSurfaceVariantSummary)
        }
        if (selected) Icon(imageVector = Icons.Rounded.Check, contentDescription = null, tint = tint)
    }
}

@Composable
private fun ColourPicker() {
    val context = LocalContext.current
    Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
        ThemeColor.entries.drop(1).chunked(5).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                row.forEach { seed ->
                    val selected = ThemeState.keyColor == seed.argb
                    Box(Modifier.size(48.dp).semantics { contentDescription = seed.id }
                        .selectable(selected, role = Role.RadioButton, onClick = { ThemeState.chooseSource(context, seed.argb) })
                        .padding(6.dp).background(seed.color, CircleShape), contentAlignment = Alignment.Center) {
                        if (selected) Icon(imageVector = Icons.Rounded.Check, contentDescription = null,
                            tint = if (seed.color.luminance() > .45f) Color.Black else Color.White)
                    }
                }
            }
        }
        var hex by rememberSaveable(ThemeState.keyColor) {
            mutableStateOf("#%06X".format(ThemeState.keyColor and 0xFFFFFF))
        }
        val seed = parseAccent(hex)
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextField(value = hex, onValueChange = { hex = it.take(8) },
                label = stringResource(R.string.hex_colour), singleLine = true, modifier = Modifier.weight(1f))
            TextButton(text = stringResource(R.string.action_confirm), enabled = seed != null, onClick = {
                if (seed != null) ThemeState.chooseSource(context, seed)
            })
        }
    }
}

internal fun parseAccent(input: String): Int? {
    val digits = input.trim().removePrefix("#")
    if (digits.length != 6 || digits.any { it.digitToIntOrNull(16) == null }) return null
    return digits.toInt(16) or 0xFF000000.toInt()
}
