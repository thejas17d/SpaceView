package com.spaceview.app.measure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** RC2 shell audit items 5 and 9: the camera / ARCore gate after process death and after a denied request. */
class ArGateLogicTest {
    @Test
    fun `a restored READY with the camera revoked asks again instead of composing AR`() {
        assertEquals(GateState.NEED_PERMISSION, restoredGateState(GateState.READY, hasCameraPermission = false))
        assertEquals(GateState.READY, restoredGateState(GateState.READY, hasCameraPermission = true))
    }

    @Test
    fun `other restored states are kept (the resume check takes it from there)`() {
        for (s in GateState.entries.filter { it != GateState.READY }) {
            assertEquals(s, restoredGateState(s, hasCameraPermission = false))
            assertEquals(s, restoredGateState(s, hasCameraPermission = true))
        }
    }

    @Test
    fun `a first request dismissed with Back keeps the Allow card, not Open settings`() {
        // Never denied: no rationale before or after, nothing persisted.
        assertEquals(GateState.NEED_PERMISSION, deniedGateState(rationaleBefore = false, rationaleAfter = false, deniedBefore = false))
        assertFalse(hasDeniedCameraBefore(rationaleBefore = false, rationaleAfter = false, deniedBefore = false))
    }

    @Test
    fun `a first real denial keeps the Allow card and is remembered`() {
        assertEquals(GateState.NEED_PERMISSION, deniedGateState(rationaleBefore = false, rationaleAfter = true, deniedBefore = false))
        assertTrue(hasDeniedCameraBefore(rationaleBefore = false, rationaleAfter = true, deniedBefore = false))
    }

    @Test
    fun `a second denial (or don't ask again) offers Settings`() {
        assertEquals(GateState.PERMISSION_BLOCKED, deniedGateState(rationaleBefore = true, rationaleAfter = false, deniedBefore = true))
        // Even if the persisted flag was lost, the rationale flip proves a permanent denial.
        assertEquals(GateState.PERMISSION_BLOCKED, deniedGateState(rationaleBefore = true, rationaleAfter = false, deniedBefore = false))
    }

    @Test
    fun `already blocked on a later visit - the system answers without a dialog - Settings`() {
        assertEquals(GateState.PERMISSION_BLOCKED, deniedGateState(rationaleBefore = false, rationaleAfter = false, deniedBefore = true))
    }

    @Test
    fun `a dismissal after one real denial keeps the Allow card`() {
        assertEquals(GateState.NEED_PERMISSION, deniedGateState(rationaleBefore = true, rationaleAfter = true, deniedBefore = true))
    }
}
