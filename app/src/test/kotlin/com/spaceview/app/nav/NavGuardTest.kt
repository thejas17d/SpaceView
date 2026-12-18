package com.spaceview.app.nav

import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** RC2 shell audit MAJOR 3: a double tap on a Home row must not open two AR screens (or pop two screens). */
class NavGuardTest {
    @Test
    fun `only a RESUMED screen may navigate`() {
        assertTrue(NavGuard.mayNavigate(Lifecycle.State.RESUMED))
        // Right after the first navigate the screen drops to STARTED (transition) or CREATED (covered): a second
        // tap is dropped.
        for (state in Lifecycle.State.entries.filter { it != Lifecycle.State.RESUMED }) {
            assertFalse(state.name, NavGuard.mayNavigate(state))
        }
    }

    @Test
    fun `Back pops only the screen that asked, while it is on top`() {
        assertTrue(NavGuard.mayPop("entry-2", "entry-2"))
        assertFalse("the first tap already popped it", NavGuard.mayPop("entry-2", "entry-1"))
        assertFalse(NavGuard.mayPop("entry-2", null))
    }

    /** Every user-triggered navigation in AppNavHost goes through the guards; a bare navigate in a lambda is a regression. */
    @Test
    fun `AppNavHost list screens use the guards`() {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        val text = File(root, "com/spaceview/app/nav/AppNavHost.kt").readText()
        // Home: one guarded call per row (Measure, Calibrate, History, Settings, Gallery, Distance; PLAN v4 Lite: Level,
        // Photo measure, Tilt, Manual entry) plus Scan. The AR rows are also gated on AR support (arOk).
        val home = text.substringAfter("composable(Routes.HOME)").substringBefore("composable(Routes.DISTANCE)")
        assertEquals(10, Regex("""entry\.ifResumed \{ navController\.navigate""").findAll(home).count())
        assertTrue(home.contains("onScan = { if (arOk()) startScan(entry) }"))
        assertEquals(3, Regex("""if \(arOk\(\)\) entry\.ifResumed""").findAll(home).count())
        // No unguarded popBackStack() call sites remain except inside the guarded scan / measure exits.
        assertFalse("bare History back", text.contains("HistoryScreen(viewModel = vm, onBack = { navController.popBackStack() })"))
        assertTrue(text.contains("popIfOn(PaywallDestination.ROUTE_PATTERN)"))
        assertTrue(text.contains("popIfOn(PlaceDestination.ROUTE_PATTERN)"))
    }
}
