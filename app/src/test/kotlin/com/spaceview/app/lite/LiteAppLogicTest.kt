package com.spaceview.app.lite

import android.media.ExifInterface
import com.spaceview.app.common.ArSupport
import com.spaceview.app.common.RawArAvailability
import com.spaceview.app.common.pollArSupport
import com.spaceview.data.gallery.DimensionSource
import com.spaceview.data.gallery.ObjectKind
import com.spaceview.data.gallery.ScanDraft
import com.spaceview.engine.lite.PhotoMeasure
import com.spaceview.engine.lite.ReferenceRect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiteAppLogicTest {
    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun reset() = Dispatchers.resetMain()

    // ---- AR Optional: availability polling ----

    private suspend fun poll(vararg answers: RawArAvailability, cached: ArSupport? = null, timeoutMs: Long = 1_000): Pair<ArSupport, Int> {
        var i = 0
        val r = pollArSupport(check = { answers[minOf(i++, answers.lastIndex)] }, cached = cached, intervalMs = 200, timeoutMs = timeoutMs, sleep = {})
        return r to i
    }

    @Test fun checkingIsPolledUntilAnAnswer() = runTest {
        assertEquals(ArSupport.SUPPORTED to 3, poll(RawArAvailability.CHECKING, RawArAvailability.CHECKING, RawArAvailability.SUPPORTED))
        assertEquals(ArSupport.UNSUPPORTED to 2, poll(RawArAvailability.CHECKING, RawArAvailability.UNSUPPORTED))
    }

    @Test fun failureOrTimeoutFallsBackToTheCachedAnswerElseUnknown() = runTest {
        assertEquals(ArSupport.UNKNOWN, poll(RawArAvailability.FAILED).first)
        assertEquals(ArSupport.UNSUPPORTED, poll(RawArAvailability.FAILED, cached = ArSupport.UNSUPPORTED).first)
        val (r, calls) = poll(RawArAvailability.CHECKING, timeoutMs = 1_000)
        assertEquals(ArSupport.UNKNOWN, r)
        assertEquals(6, calls) // 0, 200, … 1000 ms
        assertEquals(ArSupport.SUPPORTED, poll(RawArAvailability.CHECKING, cached = ArSupport.SUPPORTED, timeoutMs = 0).first)
    }

    @Test fun onlyADefiniteYesAllowsAr() {
        assertTrue(ArSupport.SUPPORTED.allowsAr)
        for (s in listOf(ArSupport.CHECKING, ArSupport.UNSUPPORTED, ArSupport.UNKNOWN)) assertFalse(s.allowsAr)
    }

    // ---- Manual entry ----

    @Test fun manualDraftIsAllTyped() {
        val d = ManualEntry.draft(ObjectKind.BOX, 0.5, 0.4, 0.3, "  Parcel ")
        for (dim in listOf(d.width, d.height, d.depth)) {
            assertEquals(DimensionSource.TYPED, dim.source)
            assertEquals(0.0, dim.bound95, 0.0)
        }
        assertEquals("Parcel", d.label)
        assertNull(ManualEntry.draft(ObjectKind.TV, 1.0, 0.6, 0.1, " ").label)
        assertNull(d.cutout)
        assertNull(d.frontJpeg)
    }

    @Test fun manualSaveRespectsTheGalleryCap() = runTest {
        var saved: ScanDraft? = null
        val full = ManualEntryViewModel(save = { saved = it; 7L }, canSave = { false })
        full.submit(ManualEntry.draft(ObjectKind.BOX, 0.5, 0.4, 0.3, null))
        assertEquals(ManualEntryViewModel.Outcome.Full, full.outcome)
        assertNull(saved)

        val ok = ManualEntryViewModel(save = { saved = it; 7L }, canSave = { true })
        ok.submit(ManualEntry.draft(ObjectKind.BOX, 0.5, 0.4, 0.3, null))
        assertEquals(ManualEntryViewModel.Outcome.Saved(7L), ok.outcome)
        assertFalse(ok.busy)

        val broken = ManualEntryViewModel(save = { error("disk") }, canSave = { true })
        broken.submit(ManualEntry.draft(ObjectKind.BOX, 0.5, 0.4, 0.3, null))
        assertEquals(ManualEntryViewModel.Outcome.Failed, broken.outcome)
    }

    // ---- Photo measure screen logic ----

    @Test fun resultsNeedTheReferenceAndAPair() {
        val corners = listOf(PhotoPoint(0f, 0f, false), PhotoPoint(856f, 0f, false), PhotoPoint(856f, 539.8f, false), PhotoPoint(0f, 539.8f, false))
        assertTrue(computeResults(corners + PhotoPoint(10f, 10f, false), ReferenceRect.CARD, 1f, 4000, 3000).isEmpty())
        val r = computeResults(corners + PhotoPoint(0f, 700f, false) + PhotoPoint(856f, 700f, false), ReferenceRect.CARD, 1f, 4000, 3000).single()
        assertEquals(0.0856, r.value!!.value, 1e-9)
        // Refining the points with the magnifier gives a smaller ±.
        val refined = computeResults(
            corners.map { PhotoPoint(it.x, it.y, true) } + PhotoPoint(0f, 700f, true) + PhotoPoint(856f, 700f, true),
            ReferenceRect.CARD, 0.3f, 4000, 3000,
        ).single()
        val coarse = computeResults(corners + PhotoPoint(0f, 700f, false) + PhotoPoint(856f, 700f, false), ReferenceRect.CARD, 0.3f, 4000, 3000).single()
        assertTrue(refined.value!!.sigma < coarse.value!!.sigma)
        assertEquals(PhotoMeasure.MAX_REL95, PhotoMeasure.MAX_REL95, 0.0)
    }

    @Test fun exifAndSampling() {
        assertEquals(90 to false, LitePhotos.exifTransform(ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(270 to true, LitePhotos.exifTransform(ExifInterface.ORIENTATION_TRANSVERSE))
        assertEquals(0 to false, LitePhotos.exifTransform(ExifInterface.ORIENTATION_NORMAL))
        assertEquals(1, LitePhotos.sampleSize(2000, 1500))
        assertEquals(2, LitePhotos.sampleSize(4000, 3000))
        assertEquals(8, LitePhotos.sampleSize(9000, 6000))
        assertEquals(4, LitePhotos.sampleSize(8000, 6000))
    }

    @Test fun aimSampleSteadiness() {
        assertFalse(AimSample(20.0, 0.1, 3).steady)
        assertTrue(AimSample(20.0, 0.1, 20).steady)
        assertFalse(AimSample(20.0, 0.5, 25).steady)
        assertEquals(20.0, AimSample(20.0, 0.1, 25).toAim().depressionDeg, 0.0)
    }
}
