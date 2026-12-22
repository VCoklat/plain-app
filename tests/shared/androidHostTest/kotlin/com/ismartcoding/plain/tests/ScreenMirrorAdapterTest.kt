package com.ismartcoding.plain.tests

import com.ismartcoding.plain.lib.screenmirror.ScreenMirrorAdapter
import com.ismartcoding.plain.lib.screenmirror.ScreenMirrorProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenMirrorAdapterTest {

    private fun ScreenMirrorAdapter.second(nowMs: Long, frames: Int, size: Int, follow: Boolean = true): Boolean {
        repeat(frames) { onFrame(size, false) }
        return tick(nowMs, 2_000_000, 30, follow)
    }

    @Test
    fun `one lost frame changes nothing`() {
        val adapter = ScreenMirrorAdapter()
        adapter.onEncoderStarted(0)
        assertFalse(adapter.onKeyFrameRequest(20_000))
        assertEquals(1f, adapter.bitrateScale, 0f)
    }

    @Test
    fun `requests right after a new encoder are ignored`() {
        val adapter = ScreenMirrorAdapter()
        adapter.onEncoderStarted(10_000)
        assertFalse(adapter.onKeyFrameRequest(10_100))
        assertFalse(adapter.onKeyFrameRequest(10_200))
    }

    @Test
    fun `repeated requests lower the bitrate and quiet restores it`() {
        val adapter = ScreenMirrorAdapter()
        adapter.onEncoderStarted(0)
        adapter.onKeyFrameRequest(20_000)
        assertTrue(adapter.onKeyFrameRequest(22_000))
        assertEquals(0.6f, adapter.bitrateScale, 0.001f)
        repeat(10) { adapter.onKeyFrameRequest(23_000L + it) }
        assertEquals(ScreenMirrorAdapter.MIN_SCALE, adapter.bitrateScale, 0f)
        var now = 23_100L
        repeat(20) {
            now += ScreenMirrorAdapter.RECOVERY_MS
            adapter.tick(now, 2_000_000, 30, false)
        }
        assertEquals(1f, adapter.bitrateScale, 0f)
    }

    @Test
    fun `lasting motion is noticed and stillness ends it`() {
        val adapter = ScreenMirrorAdapter()
        assertFalse(adapter.second(1_000, 30, 8_000))
        assertTrue(adapter.second(2_000, 30, 8_000))
        assertTrue(adapter.moving)
        // Idle repeats are tiny.
        assertFalse(adapter.second(3_000, 10, 200))
        assertFalse(adapter.second(4_000, 10, 200))
        assertFalse(adapter.second(5_000, 10, 200))
        assertTrue(adapter.second(7_000, 10, 200))
        assertFalse(adapter.moving)
    }

    @Test
    fun `motion is not followed unless asked`() {
        val adapter = ScreenMirrorAdapter()
        repeat(5) { adapter.second(1_000L * it, 30, 8_000, follow = false) }
        assertFalse(adapter.moving)
    }

    @Test
    fun `super saver halves the data saver bitrate`() {
        assertEquals(ScreenMirrorProfile(540, 30, 1_000_000, true), ScreenMirrorProfile.of(false, 0, superSaver = true))
        assertEquals(500_000, ScreenMirrorProfile.of(true, 5, superSaver = true).bitrate)
    }
}
