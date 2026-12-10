package com.spaceview.app.ads

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import com.spaceview.app.appContainer
import com.spaceview.app.review.ReviewPrompter
import androidx.lifecycle.compose.LifecycleResumeEffect

/**
 * Marks an AR/camera destination for as long as it is composed (including its exit transition).
 * While any is composed, interstitials are neither preloaded nor shown.
 */
@Composable
fun ArScreenAdGuard(adsManager: AdsManager = AdsManager.get(LocalContext.current)) {
    DisposableEffect(adsManager) {
        adsManager.onArScreenEntered()
        onDispose { adsManager.onArScreenLeft() }
    }
}

/**
 * For non-AR destinations (Home, History, Settings, the scan's Saved screen). Inside a navigation destination the
 * lifecycle owner is the back-stack entry, which only reaches RESUMED after its enter transition has finished.
 * It retries consent and preloads; it never shows an interstitial (that only happens on the Saved screen, before
 * its Done / Back navigation: [AdsManager.leaveVisitAtAdSlot]).
 *
 * The in-app review prompt ([ReviewPrompter]) asks only here; it waits while an interstitial is being decided or
 * shown ([AdsManager.interstitialBusy]), so the two never collide.
 */
@Composable
fun NonArScreenAdEffect(
    adsManager: AdsManager = AdsManager.get(LocalContext.current),
    reviews: ReviewPrompter? = LocalContext.current.appContainer.reviewPrompter,
) {
    val activity = LocalActivity.current
    LifecycleResumeEffect(adsManager, reviews, activity) {
        if (activity != null) {
            adsManager.onNonArScreenResumed(activity)
            reviews?.maybeAsk(activity)
        }
        onPauseOrDispose { }
    }
}
