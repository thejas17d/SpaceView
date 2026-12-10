package com.spaceview.app.nav

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.spaceview.app.ads.AdsManager
import com.spaceview.app.ads.ArScreenAdGuard
import com.spaceview.app.ads.NextAction
import com.spaceview.app.ads.NonArScreenAdEffect
import com.spaceview.app.appContainer
import com.spaceview.app.gallery.GalleryItemScreen
import com.spaceview.app.gallery.GalleryItemViewModel
import com.spaceview.app.gallery.GalleryScreen
import com.spaceview.app.gallery.GalleryViewModel
import com.spaceview.app.help.helpAndAboutDestinations
import com.spaceview.app.help.openAbout
import com.spaceview.app.help.openHelp
import com.spaceview.app.history.HistoryScreen
import com.spaceview.app.history.HistoryViewModel
import com.spaceview.app.measure.MeasureRoute
import com.spaceview.app.measure.MeasureViewModel
import com.spaceview.app.onboarding.OnboardingScreen
import com.spaceview.app.place.PlaceDestination
import com.spaceview.app.place.openPlace
import com.spaceview.app.place.placeDestination
import com.spaceview.app.pro.PaywallDestination
import com.spaceview.app.pro.openPaywall
import com.spaceview.app.pro.paywallDestination
import com.spaceview.app.scan.GalleryScanStore
import com.spaceview.app.scan.ScanRoute
import com.spaceview.app.scan.ScanViewModel
import com.spaceview.app.range.RangefinderRoute
import com.spaceview.app.range.RangefinderViewModel
import com.spaceview.app.scan.imaging.mlKitSubjectSegmenter
import com.spaceview.app.settings.SettingsRoute
import com.spaceview.app.smart.mlKitObjectNamer
import com.spaceview.app.ui.home.HomeScreen
import com.spaceview.ar.MeasureMode
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.spaceview.app.pro.ProFeature
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Navigation routes. */
object Routes {
    const val HOME = "home"
    const val ONBOARDING = "onboarding"
    const val HISTORY = "history"
    const val SETTINGS = "settings"
    const val CALIBRATE = "calibrate"
    const val GALLERY = "gallery"
    const val SCAN = "scan"
    /** PLAN v3 W4: Distance (rangefinder) mode. An AR screen (ArScreenAdGuard); saves nothing, so no visit tracker. */
    const val DISTANCE = "distance"
    private const val GALLERY_ITEM = "gallery_item"
    const val ARG_ID = "id"
    const val GALLERY_ITEM_PATTERN = "$GALLERY_ITEM/{$ARG_ID}"

    fun galleryItem(id: Long) = "$GALLERY_ITEM/$id"
    private const val MEASURE = "measure"
    const val MEASURE_PATTERN = "$MEASURE/{mode}"
    const val ARG_MODE = "mode"

    fun measure(mode: MeasureMode) = "$MEASURE/${mode.name}"

    /** Parses the mode argument; unknown values fall back to distance. */
    fun parseMode(arg: String?): MeasureMode = MeasureMode.entries.firstOrNull { it.name == arg } ?: MeasureMode.DISTANCE
}

/**
 * The app's navigation host. Onboarding runs once (state from the settings DataStore); AR screens
 * are full-bleed destinations whose ARCore session lives exactly as long as the destination.
 */
@Composable
fun AppNavHost(navController: NavHostController = rememberNavController()) {
    val context = LocalContext.current
    val container = context.appContainer
    val ads = AdsManager.get(context)
    val scope = rememberCoroutineScope()
    // Free gallery cap (Builder B, P1 review MAJOR 3): checked before the scan's AR session starts, so the
    // paywall never opens over the camera. Save checks again (ScanViewModel) and keeps the draft.
    var scanCheck by remember { mutableStateOf<Job?>(null) }
    // N2: the check may wait up to ~6 s at cold start (entitlement settle); Home shows "Checking…" meanwhile.
    var scanChecking by remember { mutableStateOf(false) }
    val startScan: (NavBackStackEntry) -> Unit = { origin ->
        // RC2 MAJOR 3: only from a RESUMED Home / Gallery (a tap during a transition is dropped).
        if (scanCheck?.isActive != true && NavGuard.mayNavigate(origin.lifecycle.currentState)) {
            // M4-P1 gate N4: the check suspends (up to ~1 s), so the user may leave Home / Gallery meanwhile (e.g.
            // tap Settings). Navigate only if the screen that asked is still on top.
            scanChecking = true
            scanCheck = scope.launch {
                try {
                    val gate = container.gallerySaveGate.checkItem()
                    if (navController.currentBackStackEntry !== origin) return@launch
                    if (gate.allowed) navController.navigate(Routes.SCAN) else navController.openPaywall(ProFeature.GALLERY_UNLIMITED)
                } finally {
                    scanChecking = false
                }
            }
        }
    }
    // Wait for the first DataStore answer so we never flash the wrong start screen.
    val onboardingDone by produceState<Boolean?>(initialValue = null) {
        value = container.appSettings.onboardingCompleted.first()
    }
    val done = onboardingDone
    if (done == null) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
        return
    }

    NavHost(navController = navController, startDestination = if (done) Routes.HOME else Routes.ONBOARDING) {
        // RC2 MAJOR 3: every user-triggered navigation from a list screen goes through entry.ifResumed (forward) or
        // navController.popFrom(entry) (Back), so a double tap cannot open two screens or pop two (NavGuard).
        composable(Routes.ONBOARDING) { entry ->
            // OnboardingScreen already ignores a second tap (its `finishing` flag) and calls back after a suspending
            // write, possibly while the app is in the background. So no RESUMED check here (it could strand the user
            // on a dead onboarding); only "still on top", which also covers a stale callback.
            val stillOnTop = { navController.currentBackStackEntry?.id == entry.id }
            OnboardingScreen(
                onDone = { if (stillOnTop()) navController.navigate(Routes.HOME) { popUpTo(Routes.ONBOARDING) { inclusive = true } } },
                onCalibrateNow = {
                    if (stillOnTop()) {
                        navController.navigate(Routes.HOME) { popUpTo(Routes.ONBOARDING) { inclusive = true } }
                        navController.navigate(Routes.CALIBRATE)
                    }
                },
            )
        }
        composable(Routes.HOME) { entry ->
            NonArScreenAdEffect(ads)
            HomeScreen(
                onMeasure = { mode -> entry.ifResumed { navController.navigate(Routes.measure(mode)) } },
                onCalibrate = { entry.ifResumed { navController.navigate(Routes.CALIBRATE) } },
                onHistory = { entry.ifResumed { navController.navigate(Routes.HISTORY) } },
                onSettings = { entry.ifResumed { navController.navigate(Routes.SETTINGS) } },
                onScan = { startScan(entry) },
                scanChecking = scanChecking,
                onGallery = { entry.ifResumed { navController.navigate(Routes.GALLERY) } },
                onDistance = { entry.ifResumed { navController.navigate(Routes.DISTANCE) } },
            )
        }
        composable(Routes.DISTANCE) { entry ->
            // An AR screen: no ad or consent form may open over it (PLAN v3 review MAJOR 1). It saves nothing, so no
            // visit tracker.
            ArScreenAdGuard(ads)
            val vm = viewModel { RangefinderViewModel(container.measureSettings, container.appSettings) }
            RangefinderRoute(onBack = { navController.popFrom(entry) }, viewModel = vm)
        }
        composable(Routes.SCAN) { entry ->
            val vm = viewModel {
                ScanViewModel(
                    savedState = createSavedStateHandle(),
                    settingsFlow = ScanViewModel.settingsFlow(container.measureSettings, container.appSettings),
                    store = GalleryScanStore(container.galleryRepository),
                    arcoreVersion = container.arcoreVersion,
                    // Exactly once per stored scan, from the save itself (never lost to a missed event).
                    onScanSaved = { ads.recordCompletedScan() },
                    // Save backstop for the Free gallery cap (keeps the draft when full).
                    canSave = { container.gallerySaveGate.checkItem().allowed },
                    // SM1b (Builder A): a name chip at Review from on-device ML Kit labelling (K6).
                    namer = mlKitObjectNamer(context),
                    // PLAN v3 W2 (Builder B): on-device background removal for Box / Other (ML Kit, Play services).
                    segmenter = mlKitSubjectSegmenter(context),
                    // PLAN v3.1 W8 (Builder B): the Review's camera photo survives process death (cache, not Room).
                    photoStore = com.spaceview.app.scan.FileReviewPhotoStore(java.io.File(context.cacheDir, com.spaceview.data.gallery.GalleryRepository.SCAN_REVIEW_DIR)),
                )
            }
            // A scan visit: an interstitial is only possible after a save, and only on the non-AR Saved screen, shown
            // **before** Done / Back navigates (RC2 MAJOR 2), so it never opens over the camera or after the next
            // screen is visible. The AR steps inside the route mark themselves with ArScreenAdGuard.
            LaunchedEffect(entry.id) { ads.onMeasureEntered(entry.id) }
            val activity = LocalActivity.current
            // While Done / Back is deciding or showing the ad, every other exit from this screen is ignored, so an ad
            // can't follow the user onto Place or a second navigation (one tap, one exit).
            val isCurrent = { navController.currentBackStackEntry?.id == entry.id && !ads.isLeavingVisit(entry.id) }
            // ScanRoute calls onClose from the type picker and Review (nothing saved yet: no ad, immediate) and for
            // system Back on Saved (an ad slot, ui-ux §5.2), and onDone only from Saved.
            val leaveThroughAdSlot: (NextAction, () -> Unit) -> Unit = { action, navigate ->
                if (isCurrent()) {
                    if (activity == null) {
                        ads.onVisitLeftWithoutAd(entry.id)
                        navigate()
                    } else {
                        // The continuation re-checks the entry only (the leaving flag is cleared just before it runs).
                        ads.leaveVisitAtAdSlot(activity, entry.id, action) {
                            if (navController.currentBackStackEntry?.id == entry.id) navigate()
                        }
                    }
                }
            }
            ScanRoute(
                viewModel = vm,
                onClose = { leaveThroughAdSlot(NextAction.BACK) { navController.popBackStack() } },
                // Done on Saved: the end of a content segment, the ad slot (ui-ux §5.2).
                onDone = { leaveThroughAdSlot(NextAction.DONE) { navController.navigate(Routes.GALLERY) { popUpTo(Routes.HOME) } } },
                // Place: never an ad (M3 gallery review MAJOR 3). The visit closes without one.
                onPlace = { id ->
                    if (isCurrent()) {
                        ads.onVisitLeftWithoutAd(entry.id)
                        // Item screen underneath, so Back from Place returns to the saved item (M4).
                        navController.navigate(Routes.galleryItem(id)) { popUpTo(Routes.HOME) }
                        navController.openPlace(id)
                    }
                },
                // Gallery full at Save (Review is a non-AR step): the scan's draft stays in its view model.
                onOpenPaywall = { if (isCurrent()) navController.openPaywall(it) },
            )
        }
        composable(
            Routes.MEASURE_PATTERN,
            arguments = listOf(navArgument(Routes.ARG_MODE) { type = NavType.StringType }),
        ) { entry ->
            val vm = viewModel { MeasureViewModel(container.measureSettings, container.appSettings, container.history, container.clock, container.arcoreVersion) }
            ArScreenAdGuard(ads)
            // One Measure visit per back-stack entry (the id survives activity recreation). Saves count toward the
            // ad caps, but Measure has no Saved / Done step, so leaving it never shows an interstitial, now or on the
            // next screen (RC2 MAJOR 2: a delayed ad would pop up after Home is already visible).
            LaunchedEffect(entry.id) { ads.onMeasureEntered(entry.id) }
            val close: () -> Unit = {
                // Ignore a second tap while the exit transition runs (it would pop Home too).
                if (navController.currentBackStackEntry?.id == entry.id) {
                    ads.onVisitLeftWithoutAd(entry.id)
                    navController.popBackStack()
                }
            }
            BackHandler(onBack = close)
            MeasureRoute(
                initialMode = Routes.parseMode(entry.arguments?.getString(Routes.ARG_MODE)),
                startWithCalibration = false,
                viewModel = vm,
                onClose = close,
            )
        }
        composable(Routes.CALIBRATE) { entry ->
            val vm = viewModel { MeasureViewModel(container.measureSettings, container.appSettings, container.history, container.clock, container.arcoreVersion) }
            ArScreenAdGuard(ads)
            MeasureRoute(
                initialMode = MeasureMode.DISTANCE,
                startWithCalibration = true,
                viewModel = vm,
                onClose = { navController.popFrom(entry) },
            )
        }
        composable(Routes.HISTORY) { entry ->
            NonArScreenAdEffect(ads)
            val vm = viewModel { HistoryViewModel(container.history, container.appSettings) }
            HistoryScreen(viewModel = vm, onBack = { navController.popFrom(entry) })
        }
        composable(Routes.GALLERY) { entry ->
            NonArScreenAdEffect(ads)
            val vm = viewModel { GalleryViewModel(container.galleryRepository, container.appSettings) }
            GalleryScreen(
                viewModel = vm,
                onOpen = { id -> entry.ifResumed { navController.navigate(Routes.galleryItem(id)) } },
                onBack = { navController.popFrom(entry) },
                onScan = { startScan(entry) },
            )
        }
        composable(
            Routes.GALLERY_ITEM_PATTERN,
            arguments = listOf(navArgument(Routes.ARG_ID) { type = NavType.LongType }),
        ) { entry ->
            NonArScreenAdEffect(ads)
            val id = entry.arguments?.getLong(Routes.ARG_ID) ?: -1L
            val vm = viewModel { GalleryItemViewModel(id, container.galleryRepository, container.appSettings) }
            GalleryItemScreen(
                viewModel = vm,
                onPlace = { entry.ifResumed { navController.openPlace(id) } },
                onBack = { navController.popFrom(entry) },
            )
        }
        composable(Routes.SETTINGS) { entry ->
            NonArScreenAdEffect(ads)
            SettingsRoute(
                onRecalibrate = { entry.ifResumed { navController.navigate(Routes.CALIBRATE) } },
                onBack = { navController.popFrom(entry) },
                onOpenPaywall = { feature -> entry.ifResumed { navController.openPaywall(feature) } },
                onOpenHelp = { entry.ifResumed { navController.openHelp() } },
                onOpenAbout = { entry.ifResumed { navController.openAbout() } },
            )
        }
        // M5 remainder (Builder B): Help / FAQ and About, from Settings.
        helpAndAboutDestinations(navController)
        // M4 Place in room (Builder A): AR screen with its own ArScreenAdGuard; Free (K2/K5/D7).
        placeDestination(
            onBack = { navController.popIfOn(PlaceDestination.ROUTE_PATTERN) },
            onOpenPaywall = { navController.openPaywall(it) },
        )
        // Pro paywall (Builder B): no ad effect on this screen.
        paywallDestination(onClose = { navController.popIfOn(PaywallDestination.ROUTE_PATTERN) })
    }
}
