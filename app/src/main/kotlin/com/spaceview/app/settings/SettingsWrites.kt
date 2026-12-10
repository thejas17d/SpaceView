package com.spaceview.app.settings

import kotlinx.coroutines.CancellationException

/**
 * Settings and onboarding writes from the UI (RC2 shell audit item 6). A DataStore edit throws on a full disk or an
 * I/O error; that must never crash a screen or trap the user (onboarding), so the caller gets a plain answer.
 */
internal object SettingsWrites {
    /** Runs [write]; false when it threw. Cancellation (the screen went away) is rethrown, never called a failure. */
    suspend fun succeeded(write: suspend () -> Unit): Boolean = try {
        write()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }
}
