package com.spaceview.app.nav

import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController

/**
 * Double-tap guards for user-triggered navigation (RC2 shell audit MAJOR 3). Navigation is synchronous but the
 * screen stays on display during the transition, so a second tap on a Home row used to push a second AR screen
 * (two ARCore sessions fighting over the camera).
 *
 * - Forward navigation runs only while the screen that asks is **RESUMED**. A destination leaves RESUMED the
 *   moment it navigates (and only reaches it again once a transition back to it has finished), so a second tap
 *   during the transition is dropped.
 * - Back pops only while the screen that asks is still the top entry, so a double tap on Back cannot also pop the
 *   screen underneath.
 */
internal object NavGuard {
    /** A screen whose back-stack entry is in [state] may start a navigation. */
    fun mayNavigate(state: Lifecycle.State): Boolean = state == Lifecycle.State.RESUMED

    /** A Back from the screen [entryId] may pop only while it is the top entry [currentId]. */
    fun mayPop(entryId: String, currentId: String?): Boolean = entryId == currentId
}

/** Runs [navigate] only while this back-stack entry is RESUMED (see [NavGuard]). */
internal inline fun NavBackStackEntry.ifResumed(navigate: () -> Unit) {
    if (NavGuard.mayNavigate(lifecycle.currentState)) navigate()
}

/** Pops the back stack only if [entry] is still the top entry (see [NavGuard]). */
internal fun NavController.popFrom(entry: NavBackStackEntry) {
    if (NavGuard.mayPop(entry.id, currentBackStackEntry?.id)) popBackStack()
}

/**
 * For destinations whose close callback has no back-stack entry (the paywall, Place): pops only while the top entry
 * is a [routePattern] destination (e.g. `paywall/{feature}`), so a double tap on Close cannot pop the screen beneath.
 */
internal fun NavController.popIfOn(routePattern: String) {
    if (currentBackStackEntry?.destination?.route == routePattern) popBackStack()
}
