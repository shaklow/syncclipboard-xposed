package io.github.erenche.syncclipboard.app.activity

import androidx.activity.compose.LocalActivity
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import io.github.erenche.syncclipboard.app.compose.theme.AppTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import io.github.erenche.syncclipboard.app.util.UiState

internal val LocalPages = staticCompositionLocalOf<NavHostController?> { null }

/** Native mode keeps real activities. Aster pages share a NavHost so the gesture seeks both layers. */
@Composable
internal fun pageLauncher(): (Intent) -> Unit {
    val context = LocalContext.current
    val pages = LocalPages.current
    return { intent ->
        if (pages == null || !UiState.asterBack || !pages.openPage(intent)) context.startActivity(intent)
    }
}

internal fun NavHostController.openPage(intent: Intent): Boolean {
    val route = when (intent.component?.className) {
        ThemeSettingsActivity::class.java.name -> if (intent.getBooleanExtra("colours", false)) "palette" else "theme"
        SettingsActivity::class.java.name -> "preferences/" + (intent.getStringExtra("section") ?: return false)
        LogActivity::class.java.name -> "logs"
        TransferActivity::class.java.name -> "transfer"
        AboutActivity::class.java.name -> "about"
        OpenSourceLicensesActivity::class.java.name -> "licenses"
        CoverEditorActivity::class.java.name -> "crop?uri=" + Uri.encode(intent.dataString.orEmpty())
        ServerConfigActivity::class.java.name -> "server/" + intent.getIntExtra(ServerConfigActivity.EXTRA_SERVER_INDEX, -1)
        else -> return false
    }
    if (currentBackStackEntry?.lifecycle?.currentState == Lifecycle.State.RESUMED) {
        navigate(route) { launchSingleTop = true }
    }
    return true
}

@Composable
internal fun pageBack(): () -> Unit {
    val pages = LocalPages.current
    val activity = LocalActivity.current
    // Capture this entry. A second click during exit must never pop the next page.
    val entry = androidx.lifecycle.compose.LocalLifecycleOwner.current
    return {
        if (entry.lifecycle.currentState == Lifecycle.State.RESUMED) {
            if (pages == null || pages.currentDestination?.route == "root") activity?.finish()
            else if (pages.currentBackStackEntry === entry) pages.popBackStack()
        }
    }
}

@Composable
internal fun PageHost(pages: NavHostController = rememberNavController(), root: @Composable () -> Unit) {
    AppTheme {
        val cover = loadCoverState()
        CompositionLocalProvider(LocalPages provides pages, LocalCover provides cover) {
            PageTransitions(pages, root)
        }
    }
}

@Composable
private fun PageTransitions(pages: NavHostController, root: @Composable () -> Unit) {
    val slide = tween<androidx.compose.ui.unit.IntOffset>(400, easing = FastOutSlowInEasing)
    val fade = tween<Float>(300, easing = FastOutSlowInEasing)
    val scale = tween<Float>(500, easing = FastOutSlowInEasing)
    NavHost(
        modifier = Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surface).clipToBounds(),
        contentAlignment = Alignment.TopCenter,
        navController = pages, startDestination = "root",
        enterTransition = {
            slideInHorizontally(slide) { it } + fadeIn(fade) + scaleIn(scale, initialScale = 1.15f)
        },
        exitTransition = {
            slideOutHorizontally(slide) { -it } + fadeOut(fade) + scaleOut(scale, targetScale = .95f)
        },
        popEnterTransition = {
            slideInHorizontally(slide) { -it } + fadeIn(fade) + scaleIn(scale, initialScale = .95f)
        },
        popExitTransition = {
            slideOutHorizontally(slide) { it } + fadeOut(fade) + scaleOut(scale, targetScale = 1.15f)
        }
    ) {
        composable("root") { root() }
        composable("theme") { ThemeSettingsScreen() }
        composable("palette") { ColourScreen(pageBack()) }
        composable("about") { AboutScreen() }
        composable("licenses") { OpenSourceLicensesScreen() }
        composable("logs") { LogScreen() }
        composable("transfer") { TransferScreen() }
        composable("preferences/{section}") { entry ->
            SettingsDetail(SettingsPage.valueOf(requireNotNull(entry.arguments?.getString("section"))), pageBack())
        }
        composable("server/{index}") { entry ->
            val close = pageBack()
            ServerEditHost(requireNotNull(entry.arguments?.getString("index")).toInt()) { close() }
        }
        composable("crop?uri={uri}", arguments = listOf(androidx.navigation.navArgument("uri") {
            type = androidx.navigation.NavType.StringType
            defaultValue = ""
        })) { entry ->
            val uri = entry.arguments?.getString("uri")?.takeIf { it.isNotEmpty() }?.let(Uri::parse)
            CoverEditor(uri, pageBack())
        }
    }
}
