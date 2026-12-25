package com.ismartcoding.plain.tests

import com.ismartcoding.plain.lib.screenmirror.ScreenMirrorProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenMirrorProfileTest {

    @Test
    fun `automatic profiles`() {
        assertEquals(ScreenMirrorProfile(1080, 60, 8_000_000, false), ScreenMirrorProfile.of(false, 0))
        assertEquals(ScreenMirrorProfile(540, 30, 2_000_000, true), ScreenMirrorProfile.of(true, 0))
    }

    @Test
    fun `manual frame rate is clamped`() {
        assertEquals(0, ScreenMirrorProfile.normalizeFps(-3))
        assertEquals(5, ScreenMirrorProfile.normalizeFps(1))
        assertEquals(24, ScreenMirrorProfile.normalizeFps(24))
        assertEquals(60, ScreenMirrorProfile.normalizeFps(500))
    }

    @Test
    fun `bitrate follows a low frame rate`() {
        assertEquals(1_000_000, ScreenMirrorProfile.of(true, 15).bitrate)
        assertEquals(800_000, ScreenMirrorProfile.of(true, 5).bitrate)
        assertEquals(2_000_000, ScreenMirrorProfile.of(true, 60).bitrate)
        assertEquals(4_000_000, ScreenMirrorProfile.of(false, 15).bitrate)
    }

    @Test
    fun `ultra saver has few frames whatever else is chosen`() {
        assertEquals(ScreenMirrorProfile(540, 15, 500_000, true), ScreenMirrorProfile.of(false, 0, ultra = true))
        assertEquals(15, ScreenMirrorProfile.of(false, 60, ultra = true).frameRate)
        assertEquals(10, ScreenMirrorProfile.of(true, 10, superSaver = true, ultra = true).frameRate)
    }
}
