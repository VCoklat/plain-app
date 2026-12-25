package com.ismartcoding.plain.lib.screenmirror

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Adjusts a running session to the network and to what the screen is doing. Not thread safe: the
 * caller guards it.
 *
 * - The core tells what the line carries as soon as pictures have to wait for it ([onLine],
 *   scripts/hemat/line.rs): the encoder then makes no more than fits, and a smaller picture when that is
 *   little. Both are raised again when what is sent is carried without waiting.
 * - Without that, a viewer that cannot keep up loses frames and asks for a key frame, and repeated
 *   requests lower the bitrate.
 * - The first picture for a viewer is a modest one, so that it is there soon on any line.
 * - While the screen keeps changing (scrolling, video) [moving] is true, and the caller may send a
 *   smaller picture. Still screens and text get the full one back.
 */
class ScreenMirrorAdapter {
    companion object {
        const val SETTLE_MS = 3_000L
        const val CONGESTION_WINDOW_MS = 10_000L
        const val RECOVERY_MS = 15_000L
        const val MIN_SCALE = 0.25f
        private const val DOWN = 0.6f
        private const val UP = 1.25f
        private const val MOVING_AFTER_TICKS = 2
        private const val STILL_AFTER_TICKS = 3
        const val SWITCH_INTERVAL_MS = 5_000L

        /** Of what the line carries, what the pictures may take: the rest is for the ones larger than usual. */
        const val SHARE = 0.7f

        /** At first less, so that what waits gets through soon. */
        const val EMPTYING_SHARE = 0.5f
        const val EMPTYING_MS = 1_000L
        const val LOWEST_BITRATE = 150_000

        /** Below this scale a large picture is mostly blocks: a smaller one shows more. */
        const val SMALL_BELOW = 0.16f
        const val LARGE_FROM = 0.3f
        const val SMALL_SIDE = 540
        const val SMALL_FPS = 30

        /** The first pictures for a viewer, unless the line is known. */
        const val START_BITRATE = 1_500_000
        const val MODEST_MS = 1_500L

        /** What a connection that has just begun carries is less than what the line does. */
        const val START_MS = 2_000L

        /** As long as it is not known what the line carries: more, soon. */
        private const val PROBE = 1.5f
        const val PROBE_MS = 2_000L

        /** By then the viewer may be on another line. */
        const val FORGET_MS = 300_000L
    }

    var bitrateScale = 1f
        private set
    var moving = false
        private set

    /** The line carries too little for a large picture. */
    var small = false
        private set

    /** Bits a second that the line carried when it was full; 0 when nobody ever said. */
    private var line = 0L
    private var lineToldAt = 0L
    private var probing = false
    private var emptying = false
    private var modest = false

    /** As it was before the line was said to be full. */
    private class Before(val bitrateScale: Float, val line: Long, val probing: Boolean)

    private var before: Before? = null
    private var joinedAt = Long.MIN_VALUE / 2
    private var encoderStartedAt = 0L
    private var lastRequestAt = Long.MIN_VALUE / 2
    private var lastChangeAt = 0L
    private var lastSwitchAt = Long.MIN_VALUE / 2
    private var frames = 0
    private var bytes = 0L
    private var busyTicks = 0
    private var quietTicks = 0

    fun onEncoderStarted(nowMs: Long) {
        encoderStartedAt = nowMs
        frames = 0
        bytes = 0
    }

    fun onFrame(size: Int, isKey: Boolean) {
        if (isKey) return
        frames++
        bytes += size
    }

    /** Returns true when the bitrate has to be lowered now. */
    fun onKeyFrameRequest(nowMs: Long): Boolean {
        // A viewer also asks after joining and after every new encoder.
        if (nowMs - encoderStartedAt < SETTLE_MS) return false
        val repeated = nowMs - lastRequestAt <= CONGESTION_WINDOW_MS
        lastRequestAt = nowMs
        if (line > 0 || !repeated || bitrateScale <= MIN_SCALE) return false
        bitrateScale = (bitrateScale * DOWN).coerceAtLeast(MIN_SCALE)
        lastChangeAt = nowMs
        return true
    }

    /**
     * Pictures wait: the line carries [bitsPerSecond]. 0 takes that back: they only have a longer way now. [full] is
     * the bitrate at a scale of 1. Returns true when [bitrateScale] or [small] changed.
     */
    fun onLine(nowMs: Long, bitsPerSecond: Long, full: Int, shortSide: Int): Boolean {
        val starts = nowMs - joinedAt < START_MS
        val scale = bitrateScale
        val wasSmall = small
        if (bitsPerSecond <= 0) {
            val was = before ?: return false
            before = null
            emptying = false
            bitrateScale = was.bitrateScale
            line = was.line
            probing = was.probing
        } else {
            // What is said shortly after is about the same.
            if (before == null || nowMs - lineToldAt > PROBE_MS) before = Before(scale, line, probing)
            if (!starts) probing = false
            line = bitsPerSecond
            lineToldAt = nowMs
            emptying = true
            val fits = fits(EMPTYING_SHARE, full)
            if (abs(fits - scale) > scale * 0.05f) bitrateScale = fits
        }
        modest = false
        lastChangeAt = nowMs
        if (!starts) size(nowMs, full, shortSide)
        return bitrateScale != scale || small != wasSmall
    }

    private fun fits(share: Float, full: Int): Float = (maxOf(line * share, LOWEST_BITRATE.toFloat()) / full).coerceAtMost(1f)

    /** A viewer joined after a time without any. Returns true when [bitrateScale] changed. */
    fun onViewerJoined(nowMs: Long, full: Int): Boolean {
        joinedAt = nowMs
        lastChangeAt = nowMs
        probing = true
        before = null
        val scale = bitrateScale
        if (line > 0 && nowMs - lineToldAt >= FORGET_MS) {
            line = 0
            small = false
            bitrateScale = 1f
        }
        if (bitrateScale == 1f && full > START_BITRATE) {
            modest = true
            bitrateScale = START_BITRATE.toFloat() / full
        }
        return bitrateScale != scale
    }

    /** Another quality: a scale of 1 stood for [before] and stands for [after] now. What the line carries stays. */
    fun onProfile(nowMs: Long, before: Int, after: Int, shortSide: Int) {
        this.before = null
        if (bitrateScale < 1f) bitrateScale = (bitrateScale * before / after).coerceAtMost(1f)
        modest = modest && bitrateScale < 1f
        size(nowMs, after, shortSide)
    }

    private fun size(nowMs: Long, full: Int, shortSide: Int) {
        val scale = if (emptying) fits(SHARE, full) else bitrateScale
        val proven = scale >= LARGE_FROM && nowMs - lastChangeAt >= PROBE_MS / 2
        small = shortSide > SMALL_SIDE && (scale < SMALL_BELOW || small && !proven)
    }

    /** Nobody said of late that pictures have to wait. [bitrate] is what the encoder aims for, [used] what it made. */
    private fun raise(nowMs: Long, bitrate: Int, full: Int, used: Long): Boolean {
        if (modest) {
            if (nowMs - joinedAt < MODEST_MS) return false
            modest = false
            bitrateScale = 1f
            return true
        }
        if (emptying) {
            if (nowMs - lastChangeAt < EMPTYING_MS) return false
            emptying = false
            val scale = bitrateScale
            bitrateScale = maxOf(scale, fits(SHARE, full))
            lastChangeAt = nowMs
            return bitrateScale != scale
        }
        if (bitrateScale == 1f) return false
        // That a still screen did not have to wait says nothing about the line.
        if (line > 0 && used < bitrate / 2) return false
        val quick = line > 0 && probing
        if (nowMs - maxOf(lastRequestAt, lastChangeAt) < if (quick) PROBE_MS else RECOVERY_MS) return false
        // It carries more than when it was full: it is a better line now.
        if (bitrate > line * 1.1f) probing = true
        bitrateScale = (bitrateScale * if (quick) PROBE else UP).coerceAtMost(1f)
        lastChangeAt = nowMs
        return true
    }

    /**
     * Called once a second with the encoder's current targets. Returns true when [bitrateScale], [small] or
     * [moving] changed.
     */
    fun tick(nowMs: Long, bitrate: Int, frameRate: Int, followMotion: Boolean, shortSide: Int = 0): Boolean {
        val wasSmall = small
        val full = (bitrate / bitrateScale).roundToInt()
        var changed = raise(nowMs, bitrate, full, bytes * 8)
        if (nowMs - joinedAt >= START_MS) size(nowMs, full, shortSide)
        changed = changed || small != wasSmall
        val busy = frames >= maxOf(3, frameRate * 6 / 10) && bytes * 8 >= bitrate * 35L / 100
        frames = 0
        bytes = 0
        if (busy) {
            busyTicks++
            quietTicks = 0
        } else {
            quietTicks++
            busyTicks = 0
        }
        val next = when {
            !followMotion -> false
            busyTicks >= MOVING_AFTER_TICKS -> true
            quietTicks >= STILL_AFTER_TICKS -> false
            else -> moving
        }
        if (next != moving && (!followMotion || nowMs - lastSwitchAt >= SWITCH_INTERVAL_MS)) {
            moving = next
            lastSwitchAt = nowMs
            changed = true
        }
        return changed
    }
}
