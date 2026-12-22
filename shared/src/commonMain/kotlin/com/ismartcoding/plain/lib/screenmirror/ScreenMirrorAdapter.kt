package com.ismartcoding.plain.lib.screenmirror

/**
 * Adjusts a running session to the network and to what the screen is doing. Not thread safe: the
 * caller guards it.
 *
 * - A viewer that cannot keep up loses frames and asks for a key frame. Repeated requests lower
 *   the bitrate; a quiet spell raises it again.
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
    }

    var bitrateScale = 1f
        private set
    var moving = false
        private set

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
        if (!repeated || bitrateScale <= MIN_SCALE) return false
        bitrateScale = (bitrateScale * DOWN).coerceAtLeast(MIN_SCALE)
        lastChangeAt = nowMs
        return true
    }

    /**
     * Called once a second with the encoder's current targets. Returns true when [bitrateScale] or
     * [moving] changed.
     */
    fun tick(nowMs: Long, bitrate: Int, frameRate: Int, followMotion: Boolean): Boolean {
        var changed = false
        if (bitrateScale < 1f && nowMs - maxOf(lastRequestAt, lastChangeAt) >= RECOVERY_MS) {
            bitrateScale = (bitrateScale * UP).coerceAtMost(1f)
            lastChangeAt = nowMs
            changed = true
        }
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
