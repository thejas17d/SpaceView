package com.spaceview.app.ads

import android.app.Activity
import com.spaceview.app.pro.Entitlement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RC2 shell audit MAJOR 2: an interstitial comes only from the scan's non-AR Saved screen, on Done (or Back), and
 * **before** the navigation it precedes. It can never pop up after the next screen is visible, and Measure (no
 * Saved / Done step) never shows one. The caps themselves are AdPolicyTest's job and are unchanged.
 */
class AdSlotOrderingTest {
    private val activity = Activity()

    /** Everything that happens, in order: ad events from the fake SDK and the test's own "navigate" marks. */
    private val events = mutableListOf<String>()
    private var closeAd: (() -> Unit)? = null
    private var throwOnShow = false

    private val sdk = object : AdsSdk {
        override fun canRequestAds(): Boolean = true

        override fun privacyOptionsRequired(): Boolean = false

        override fun requestConsent(activity: Activity, canShowForm: () -> Boolean, onResult: (ConsentResult) -> Unit) =
            onResult(ConsentResult.UPDATED)

        override fun showPrivacyOptions(activity: Activity, onDone: () -> Unit) = onDone()

        override fun initialize(onReady: () -> Unit) = onReady()

        override fun loadInterstitial(unitId: String, onLoaded: (AdsInterstitial?) -> Unit) {
            events += "load"
            onLoaded(
                object : AdsInterstitial {
                    override fun show(activity: Activity, onShown: () -> Unit, onClosed: () -> Unit) {
                        if (throwOnShow) throw IllegalStateException("SDK failure")
                        events += "ad-shown"
                        onShown()
                        // Stays on screen until the test closes it.
                        closeAd = {
                            events += "ad-closed"
                            onClosed()
                        }
                    }
                },
            )
        }
    }

    /** Counters that make an interstitial due (past the grace period, enough scans, none shown yet). */
    private fun TestScope.manager(counters: AdCounters = AdCounters(completedScans = 10, scansSinceInterstitial = 5)): AdsManager {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return AdsManager(
            policy = AdPolicy(InMemoryAdCounterStore(counters), FakeClock()),
            sdk = sdk,
            entitlement = MutableStateFlow<Entitlement>(Entitlement.Free),
            settled = MutableStateFlow(true),
            interstitialUnitId = "i",
            bannerUnitId = "b",
            clock = { testScheduler.currentTime },
            main = dispatcher,
            background = dispatcher,
            activityState = object : AdsManager.ActivityState {
                override fun isAlive(activity: Activity) = true

                override fun isResumed(activity: Activity) = true
            },
            log = {},
        )
    }

    private fun TestScope.readyManager(counters: AdCounters = AdCounters(completedScans = 10, scansSinceInterstitial = 5)): AdsManager =
        manager(counters).also {
            it.start(activity)
            advanceUntilIdle()
            assertEquals("preloaded", listOf("load"), events)
            events.clear()
        }

    @Test
    fun `Done after a save - the ad shows on the Saved screen, then the navigation runs`() = runTest {
        val ads = readyManager()
        ads.onMeasureEntered("scan")
        ads.recordCompletedScan()
        ads.leaveVisitAtAdSlot(activity, "scan", NextAction.DONE) { events += "navigate" }
        advanceUntilIdle()
        assertEquals("still on the Saved screen while the ad is open", listOf("ad-shown"), events)
        closeAd!!.invoke()
        assertEquals(listOf("ad-shown", "ad-closed", "navigate"), events)
    }

    @Test
    fun `system Back on Saved is the same ad slot, still before the navigation`() = runTest {
        val ads = readyManager()
        ads.onMeasureEntered("scan")
        ads.recordCompletedScan()
        ads.leaveVisitAtAdSlot(activity, "scan", NextAction.BACK) { events += "navigate" }
        advanceUntilIdle()
        closeAd!!.invoke()
        assertEquals(listOf("ad-shown", "ad-closed", "navigate"), events)
    }

    @Test
    fun `a double tap on Done navigates once and shows at most one ad`() = runTest {
        val ads = readyManager()
        ads.onMeasureEntered("scan")
        ads.recordCompletedScan()
        ads.leaveVisitAtAdSlot(activity, "scan", NextAction.DONE) { events += "navigate" }
        assertTrue(ads.isLeavingVisit("scan"))
        ads.leaveVisitAtAdSlot(activity, "scan", NextAction.DONE) { events += "navigate" }
        advanceUntilIdle()
        closeAd!!.invoke()
        advanceUntilIdle()
        assertEquals(listOf("ad-shown", "ad-closed", "navigate"), events)
        assertFalse(ads.isLeavingVisit("scan"))
    }

    @Test
    fun `leaving without a save navigates at once and never shows an ad`() = runTest {
        val ads = readyManager()
        ads.onMeasureEntered("scan")
        ads.leaveVisitAtAdSlot(activity, "scan", NextAction.BACK) { events += "navigate" }
        assertEquals("synchronous, nothing to decide", listOf("navigate"), events)
        advanceUntilIdle()
        ads.onNonArScreenResumed(activity)
        advanceUntilIdle()
        assertFalse(events.contains("ad-shown"))
    }

    @Test
    fun `Measure saved then left - the next screen never shows an ad`() = runTest {
        val ads = readyManager()
        ads.onMeasureEntered("measure")
        ads.onArScreenEntered()
        ads.recordCompletedScan()
        ads.onVisitLeftWithoutAd("measure") // Measure's close
        ads.onArScreenLeft()
        ads.onNonArScreenResumed(activity) // Home resumes after the transition
        advanceUntilIdle()
        assertFalse(events.contains("ad-shown"))
        assertFalse(ads.interstitialBusy)
    }

    @Test
    fun `scan saved then Place in my room - no ad, now or on the next screens`() = runTest {
        val ads = readyManager()
        ads.onMeasureEntered("scan")
        ads.recordCompletedScan()
        ads.onVisitLeftWithoutAd("scan")
        ads.onNonArScreenResumed(activity) // the gallery item screen under Place
        advanceUntilIdle()
        // A late Done for the closed visit (e.g. a stale tap) finds no save either.
        ads.leaveVisitAtAdSlot(activity, "scan", NextAction.DONE) { events += "navigate" }
        advanceUntilIdle()
        assertEquals(listOf("navigate"), events)
    }

    @Test
    fun `an AR screen opened while the ad is decided - no ad, the navigation still runs`() = runTest {
        val ads = readyManager()
        ads.onMeasureEntered("scan")
        ads.recordCompletedScan()
        ads.leaveVisitAtAdSlot(activity, "scan", NextAction.DONE) { events += "navigate" }
        ads.onArScreenEntered()
        advanceUntilIdle()
        assertEquals(listOf("navigate"), events)
    }

    @Test
    fun `a minute after the last ad the caps say no - the navigation runs without an ad`() = runTest {
        // A loaded ad (the next save may show, time rules aside), but the 3-minute gap is not over: TOO_SOON.
        val ads = readyManager(
            AdCounters(completedScans = 10, scansSinceInterstitial = 5, lastInterstitialAtMillis = FakeClock.START - 60_000L),
        )
        ads.onMeasureEntered("scan")
        ads.recordCompletedScan()
        ads.leaveVisitAtAdSlot(activity, "scan", NextAction.DONE) { events += "navigate" }
        advanceUntilIdle()
        assertEquals(listOf("navigate"), events)
    }

    @Test
    fun `a throwing ad SDK never leaves the user stuck on Saved`() = runTest {
        val ads = readyManager()
        throwOnShow = true
        ads.onMeasureEntered("scan")
        ads.recordCompletedScan()
        ads.leaveVisitAtAdSlot(activity, "scan", NextAction.DONE) { events += "navigate" }
        advanceUntilIdle()
        assertEquals(listOf("navigate"), events)
        assertFalse(ads.interstitialBusy)
        assertFalse(ads.isLeavingVisit("scan"))
    }
}
