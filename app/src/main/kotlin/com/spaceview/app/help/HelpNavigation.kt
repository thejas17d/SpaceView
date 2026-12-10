package com.spaceview.app.help

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import com.spaceview.app.about.AboutScreen
import com.spaceview.app.ads.NonArScreenAdEffect
import com.spaceview.app.nav.ifResumed
import com.spaceview.app.nav.popFrom

/** Routes for Help and About (M5). */
object HelpRoutes {
    const val HELP = "help"
    const val ABOUT = "about"
}

/**
 * Adds Help / FAQ and About (M5). Both are non-AR, offline screens without banners; they still take part in the
 * after-save ad and review hand-off like every other non-AR screen ([NonArScreenAdEffect]).
 */
fun NavGraphBuilder.helpAndAboutDestinations(navController: NavController) {
    // Double-tap guards (RC2 shell audit MAJOR 3, see NavGuard).
    composable(HelpRoutes.HELP) { entry ->
        NonArScreenAdEffect()
        HelpScreen(onBack = { navController.popFrom(entry) })
    }
    composable(HelpRoutes.ABOUT) { entry ->
        NonArScreenAdEffect()
        AboutScreen(
            onBack = { navController.popFrom(entry) },
            onOpenPrivacySummary = { entry.ifResumed { navController.openHelp() } },
        )
    }
}

fun NavController.openHelp() = navigate(HelpRoutes.HELP) { launchSingleTop = true }

fun NavController.openAbout() = navigate(HelpRoutes.ABOUT) { launchSingleTop = true }
