package com.spaceview.app.ads

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M2 review M6: an interstitial is only ever considered after a visit with a save. RC2 shell audit MAJOR 2: nothing
 * is armed for a later screen any more; leaving a visit only answers "was something saved?", once.
 */
class MeasureVisitTrackerTest {
    private val tracker = MeasureVisitTracker()

    @Test
    fun `leaving without saving reports no save`() {
        tracker.enterMeasure("visit-1")
        assertFalse(tracker.leaveVisit("visit-1"))
    }

    @Test
    fun `leaving after a save reports it exactly once`() {
        tracker.enterMeasure("visit-1")
        tracker.onScanSaved()
        assertTrue(tracker.hasSavedThisVisit)
        assertTrue(tracker.leaveVisit("visit-1"))
        assertFalse("a second leave (double tap) cannot count again", tracker.leaveVisit("visit-1"))
        assertFalse(tracker.hasSavedThisVisit)
    }

    @Test
    fun `scan saved then Place in my room closes the visit, a later Done finds nothing`() {
        tracker.enterMeasure("scan-1")
        tracker.onScanSaved()
        tracker.leaveVisit("scan-1") // Place in my room: the caller ignores the answer and shows no ad
        assertFalse(tracker.hasSavedThisVisit)
        assertFalse(tracker.leaveVisit("scan-1"))
    }

    @Test
    fun `scan saved then Share then Done still reports the save`() {
        tracker.enterMeasure("scan-1")
        tracker.onScanSaved()
        // Share opens the system sheet and comes back: the visit stays open.
        assertTrue(tracker.hasSavedThisVisit)
        assertTrue(tracker.leaveVisit("scan-1"))
    }

    @Test
    fun `a save in an earlier visit does not count for the next one`() {
        tracker.enterMeasure("visit-1")
        tracker.onScanSaved()
        tracker.enterMeasure("visit-2")
        assertFalse(tracker.leaveVisit("visit-2"))
        assertFalse("the earlier visit was superseded", tracker.leaveVisit("visit-1"))
    }

    @Test
    fun `re-entering the same visit (activity recreated) keeps its saved flag`() {
        tracker.enterMeasure("visit-1")
        tracker.onScanSaved()
        tracker.enterMeasure("visit-1")
        assertTrue(tracker.leaveVisit("visit-1"))
    }

    @Test
    fun `saves outside a measure visit (calibration screen) are ignored`() {
        tracker.onScanSaved()
        tracker.enterMeasure("visit-1")
        assertFalse(tracker.leaveVisit("visit-1"))
    }

    @Test
    fun `leaving a visit that is not the current one does nothing`() {
        tracker.enterMeasure("visit-2")
        tracker.onScanSaved()
        assertFalse(tracker.leaveVisit("visit-1"))
        assertTrue(tracker.hasSavedThisVisit)
    }

    @Test
    fun `AR foreground is counted across overlapping AR screens`() {
        assertFalse(tracker.arInForeground)
        tracker.arScreenEntered()
        tracker.arScreenEntered()
        tracker.arScreenLeft()
        assertTrue(tracker.arInForeground)
        tracker.arScreenLeft()
        assertFalse(tracker.arInForeground)
        tracker.arScreenLeft()
        assertFalse("never negative", tracker.arInForeground)
        tracker.arScreenEntered()
        assertTrue(tracker.arInForeground)
    }

    // ---- Contract K2 (ARCHITECTURE-v2 §12.3): Place and the on-device 3D scan ----

    @Test
    fun `K2 Place never counts as a visit, even with a save recorded while on it`() {
        // Place is an AR destination that is not a Measure visit: a stray save there is ignored.
        tracker.arScreenEntered()
        tracker.onScanSaved()
        assertFalse(tracker.hasSavedThisVisit)
        tracker.arScreenLeft()
    }

    @Test
    fun `K2 a saved 3D scan counts like a proxy scan`() {
        tracker.enterMeasure("shape-scan-1")
        tracker.arScreenEntered()
        tracker.onScanSaved()
        assertTrue(tracker.hasSavedThisVisit)
        assertTrue(tracker.arInForeground)
        tracker.arScreenLeft()
        assertTrue(tracker.leaveVisit("shape-scan-1"))
    }

    @Test
    fun `K2 a 3D scan left without saving reports no save`() {
        tracker.enterMeasure("shape-scan-2")
        tracker.arScreenEntered()
        assertFalse(tracker.leaveVisit("shape-scan-2"))
        tracker.arScreenLeft()
    }
}
