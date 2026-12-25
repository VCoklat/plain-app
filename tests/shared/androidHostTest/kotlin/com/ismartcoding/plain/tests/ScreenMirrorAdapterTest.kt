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

    /** A second in which the encoder made what it was asked for. */
    private fun ScreenMirrorAdapter.busy(nowMs: Long, full: Int): Boolean {
        val bitrate = (bitrateScale * full).toInt()
        repeat(30) { onFrame(bitrate / 8 / 30, false) }
        return tick(nowMs, bitrate, 60, false, 1080)
    }

    @Test
    fun `the encoder follows the line at once and comes back slowly`() {
        val adapter = ScreenMirrorAdapter()
        val full = 8_000_000
        assertTrue(adapter.onLine(20_000, 1_000_000, full, 1080))
        assertEquals(500_000f, adapter.bitrateScale * full, 1f)
        assertTrue(adapter.small)
        // the viewer's own requests lower nothing on top of that
        adapter.onKeyFrameRequest(20_100)
        assertFalse(adapter.onKeyFrameRequest(20_200))
        // about the same as before
        assertFalse(adapter.onLine(20_400, 1_000_000, full, 1080))
        assertFalse(adapter.busy(21_300, full))
        // what waited got through
        assertTrue(adapter.busy(21_400, full))
        assertEquals(700_000f, adapter.bitrateScale * full, 1f)
        assertFalse(adapter.busy(36_000, full))
        assertTrue(adapter.busy(36_400, full))
        assertEquals(875_000f, adapter.bitrateScale * full, 1f)
        assertTrue(adapter.small)
        // a still screen proves nothing
        assertFalse(adapter.tick(60_000, 875_000, 60, false, 1080))
        // carried, and more than the line did before: it is a better one, and all comes back soon
        assertTrue(adapter.busy(61_000, full))
        assertTrue(adapter.busy(76_000, full))
        assertTrue(adapter.busy(91_000, full))
        var now = 91_000L
        while (adapter.bitrateScale < 1f) {
            now += ScreenMirrorAdapter.PROBE_MS
            assertTrue(adapter.busy(now, full))
        }
        assertTrue("$now", now <= 91_000 + 4 * ScreenMirrorAdapter.PROBE_MS)
        adapter.busy(now + 1_000, full)
        assertFalse(adapter.small)
    }

    @Test
    fun `a longer way changes nothing`() {
        val adapter = ScreenMirrorAdapter()
        val full = 8_000_000
        // nothing to take back
        assertFalse(adapter.onLine(5_000, 0, full, 1080))
        assertTrue(adapter.onLine(20_000, 1_500_000, full, 1080))
        assertTrue(adapter.onLine(20_400, 1_000_000, full, 1080))
        assertTrue(adapter.small)
        assertTrue(adapter.onLine(21_600, 0, full, 1080))
        assertEquals(1f, adapter.bitrateScale, 0f)
        adapter.tick(23_000, full, 60, false, 1080)
        assertFalse(adapter.small)
        // only the last time is taken back
        adapter.onLine(40_000, 4_000_000, full, 1080)
        adapter.busy(41_000, full)
        adapter.onLine(43_000, 2_800_000, full, 1080)
        assertTrue(adapter.onLine(44_500, 0, full, 1080))
        assertEquals(2_800_000f, adapter.bitrateScale * full, 1f)
    }

    @Test
    fun `what the line carries stays with another quality`() {
        val adapter = ScreenMirrorAdapter()
        adapter.onLine(0, 1_000_000, 8_000_000, 1080)
        adapter.onProfile(0, 8_000_000, 500_000, 540)
        assertEquals(1f, adapter.bitrateScale, 0f)
        assertFalse(adapter.small)
        adapter.onLine(0, 300_000, 500_000, 540)
        adapter.tick(1_000, 150_000, 30, false, 540)
        adapter.onProfile(0, 500_000, 8_000_000, 1080)
        assertEquals(210_000f, adapter.bitrateScale * 8_000_000, 1f)
        assertTrue(adapter.small)
    }

    @Test
    fun `a line that carries next to nothing still gets pictures`() {
        val adapter = ScreenMirrorAdapter()
        adapter.onLine(0, 20_000, 2_000_000, 540)
        assertEquals(ScreenMirrorAdapter.LOWEST_BITRATE.toFloat(), adapter.bitrateScale * 2_000_000, 1f)
        // no smaller than what Data Saver sends anyway
        assertFalse(adapter.small)
    }

    @Test
    fun `the first picture is modest and the rest is not`() {
        val adapter = ScreenMirrorAdapter()
        val full = 8_000_000
        assertTrue(adapter.onViewerJoined(1_000, full))
        assertEquals(1_500_000f, adapter.bitrateScale * full, 1f)
        assertFalse(adapter.tick(2_000, 1_500_000, 60, false, 1080))
        assertTrue(adapter.tick(3_000, 1_500_000, 60, false, 1080))
        assertEquals(1f, adapter.bitrateScale, 0f)
        assertFalse(adapter.small)
        // Super Saver is modest already
        assertFalse(adapter.onViewerJoined(4_000, 1_000_000))
    }

    @Test
    fun `a connection that has just begun says little about the line`() {
        val adapter = ScreenMirrorAdapter()
        val full = 8_000_000
        adapter.onViewerJoined(1_000, full)
        assertTrue(adapter.onLine(1_400, 600_000, full, 1080))
        // no other size yet, and more as soon as it is said
        assertFalse(adapter.small)
        assertTrue(adapter.onLine(1_800, 900_000, full, 1080))
        assertEquals(450_000f, adapter.bitrateScale * full, 1f)
        assertTrue(adapter.busy(3_000, full))
        assertEquals(630_000f, adapter.bitrateScale * full, 1f)
        assertTrue(adapter.small)
        assertFalse(adapter.busy(4_000, full))
        assertTrue(adapter.busy(5_000, full))
        assertEquals(945_000f, adapter.bitrateScale * full, 1f)
        // that was too much
        assertTrue(adapter.onLine(6_000, 950_000, full, 1080))
        assertTrue(adapter.busy(7_000, full))
        assertEquals(665_000f, adapter.bitrateScale * full, 1f)
        assertFalse(adapter.busy(21_000, full))
        // the next viewer gets what the line carries from the first picture
        assertFalse(adapter.onViewerJoined(60_000, full))
        assertTrue(adapter.small)
        // and one much later may be on another line
        assertTrue(adapter.onViewerJoined(400_000, full))
        assertEquals(1_500_000f, adapter.bitrateScale * full, 1f)
        assertFalse(adapter.small)
    }

    @Test
    fun `super saver halves the data saver bitrate`() {
        assertEquals(ScreenMirrorProfile(540, 30, 1_000_000, true), ScreenMirrorProfile.of(false, 0, superSaver = true))
        assertEquals(500_000, ScreenMirrorProfile.of(true, 5, superSaver = true).bitrate)
    }
}
