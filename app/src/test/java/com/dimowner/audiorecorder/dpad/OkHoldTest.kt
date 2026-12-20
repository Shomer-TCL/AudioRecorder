package com.dimowner.audiorecorder.dpad

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OkHoldTest {
    @Test fun repeatsRequireTheirOwnInitialPress() {
        val hold = OkHold()
        assertFalse(hold.onDown(23, 10L, 1))
        assertFalse(hold.onUp())

        assertFalse(hold.onDown(23, 20L, 0))
        assertFalse(hold.onDown(66, 20L, 1))
        assertFalse(hold.onDown(23, 10L, 1))
        assertTrue(hold.onDown(23, 20L, 1))
        assertFalse(hold.onDown(23, 20L, 2))
        assertTrue(hold.onUp())
        assertFalse(hold.onDown(23, 20L, 3))
        assertFalse(hold.onUp())
    }
}
