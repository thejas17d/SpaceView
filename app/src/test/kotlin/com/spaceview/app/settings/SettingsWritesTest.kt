package com.spaceview.app.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** RC2 shell audit item 6: a full disk never crashes Settings or traps the user in onboarding. */
class SettingsWritesTest {
    @Test
    fun `a write that works`() = runTest {
        var wrote = false
        assertTrue(SettingsWrites.succeeded { wrote = true })
        assertTrue(wrote)
    }

    @Test
    fun `a full disk is a plain failure, not a crash`() = runTest {
        assertFalse(SettingsWrites.succeeded { throw IOException("ENOSPC (No space left on device)") })
        assertFalse(SettingsWrites.succeeded { throw IllegalStateException("corrupt file") })
    }

    @Test
    fun `leaving the screen is rethrown, not reported as a failure`() = runTest {
        val rethrown = try {
            SettingsWrites.succeeded { throw CancellationException("screen left") }
            false
        } catch (e: CancellationException) {
            true
        }
        assertTrue(rethrown)
    }
}
