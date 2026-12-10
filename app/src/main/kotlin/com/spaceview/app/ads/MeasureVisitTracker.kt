package com.spaceview.app.ads

/**
 * Decides **when** an interstitial may even be considered, independently of [AdPolicy]'s caps
 * (which decide **whether**). Pure Kotlin and main-thread only, so it is unit-tested on the JVM.
 *
 * Rules (docs/research/business.md §2.3, ui-ux.md §5.2, M2 review M6/minor 11, RC2 shell audit MAJOR 2):
 * - Only a visit in which at least one result was **saved** can lead to an interstitial. Leaving without saving
 *   (back from the camera-permission or ARCore gate, no tracking, nothing saved) never does.
 * - Nothing is ever "armed" for a later screen. Leaving a visit ([leaveVisit]) only answers whether something was
 *   saved; the caller (the scan's non-AR Saved screen, on Done / Back) then decides **before** it navigates, so an ad
 *   can never open after the next screen is already visible. Measure has no Saved / Done step and never shows one.
 * - While any AR screen is composed, interstitials are neither shown nor preloaded (the WebView
 *   and network work would compete with tracking).
 *
 * A visit is keyed by the navigation back-stack entry id, which survives activity recreation, so a
 * configuration change does not lose or duplicate the "saved this visit" flag.
 */
class MeasureVisitTracker {
    private var visitKey: String? = null
    private var savedThisVisit = false
    private var arScreens = 0

    /** True while at least one AR/camera screen is composed. */
    val arInForeground: Boolean get() = arScreens > 0

    /** True when a visit is open and something was saved in it. */
    val hasSavedThisVisit: Boolean get() = visitKey != null && savedThisVisit

    /** A Measure destination with this [key] is on screen. Re-entering the same key keeps its state. */
    fun enterMeasure(key: String) {
        if (key != visitKey) {
            visitKey = key
            savedThisVisit = false
        }
    }

    /** A measurement was saved. Ignored outside a Measure visit (e.g. on the calibration screen). */
    fun onScanSaved() {
        if (visitKey != null) savedThisVisit = true
    }

    /**
     * Closes visit [key] and returns true only if something was saved during it. Arms nothing: the caller shows a
     * capped interstitial right away (before navigating) or not at all. A [key] that is not the open visit (already
     * closed, or a stale screen) returns false and changes nothing, so a second leave can never count twice.
     */
    fun leaveVisit(key: String): Boolean {
        if (key != visitKey) return false
        val saved = savedThisVisit
        visitKey = null
        savedThisVisit = false
        return saved
    }

    fun arScreenEntered() {
        arScreens++
    }

    fun arScreenLeft() {
        if (arScreens > 0) arScreens--
    }
}
