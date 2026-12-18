package com.spaceview.app.lite

import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.spaceview.app.AppContainer
import com.spaceview.app.ads.AdsManager
import com.spaceview.app.ads.ArScreenAdGuard
import com.spaceview.app.ads.NonArScreenAdEffect
import com.spaceview.app.pro.ProFeature

/** PLAN v4 Lite tools: none of them opens an AR session, so they work on every phone. */
object LiteRoutes {
    const val LEVEL = "lite/level"
    const val PHOTO = "lite/photo"
    const val TILT = "lite/tilt"
    const val MANUAL = "lite/manual"
}

/**
 * The Lite destinations. The photo and tilt screens are camera screens and the Level is an instrument lying on a
 * surface: like the AR screens they hold [ArScreenAdGuard] (no interstitial, consent form or review prompt over
 * them). Manual entry is a plain form with the non-AR ad effect.
 *
 * @param popFrom Back that pops only while that entry is on top (NavGuard).
 * @param onManualSaved navigate to the saved gallery item.
 */
fun NavGraphBuilder.liteDestinations(
    navController: NavHostController,
    container: AppContainer,
    ads: AdsManager,
    popFrom: (androidx.navigation.NavBackStackEntry) -> Unit,
    onManualSaved: (Long) -> Unit,
    onOpenPaywall: (ProFeature) -> Unit,
) {
    composable(LiteRoutes.LEVEL) { entry ->
        ArScreenAdGuard(ads)
        LevelScreen(onBack = { popFrom(entry) })
    }
    composable(LiteRoutes.PHOTO) { entry ->
        ArScreenAdGuard(ads)
        PhotoMeasureScreen(onBack = { popFrom(entry) })
    }
    composable(LiteRoutes.TILT) { entry ->
        ArScreenAdGuard(ads)
        TiltMeasureScreen(onBack = { popFrom(entry) })
    }
    composable(LiteRoutes.MANUAL) { entry ->
        NonArScreenAdEffect(ads)
        val vm = viewModel {
            ManualEntryViewModel(
                save = { draft -> container.galleryRepository.save(draft) },
                canSave = { container.gallerySaveGate.checkItem().allowed },
            )
        }
        ManualEntryScreen(
            viewModel = vm,
            onBack = { popFrom(entry) },
            onSaved = { id -> if (navController.currentBackStackEntry?.id == entry.id) onManualSaved(id) },
            onOpenPaywall = { f -> if (navController.currentBackStackEntry?.id == entry.id) onOpenPaywall(f) },
        )
    }
}
