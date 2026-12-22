package com.ismartcoding.plain.lib.screenmirror

/**
 * What the encoder aims for. [saver] is the "Data Saver" quality: small picture, few frames, and as
 * little work as possible on both phones.
 */
data class ScreenMirrorProfile(
    val shortSide: Int,
    val frameRate: Int,
    val bitrate: Int,
    val saver: Boolean,
) {
    companion object {
        const val MIN_FPS = 5
        const val MAX_FPS = 60
        private const val SAVER_FPS = 30
        private const val MIN_BITRATE = 800_000

        /** 0 means automatic; anything else is kept between [MIN_FPS] and [MAX_FPS]. */
        fun normalizeFps(fps: Int): Int = if (fps <= 0) 0 else fps.coerceIn(MIN_FPS, MAX_FPS)

        fun of(saver: Boolean, manualFps: Int): ScreenMirrorProfile {
            val manual = normalizeFps(manualFps)
            val frameRate = if (manual != 0) manual else if (saver) SAVER_FPS else MAX_FPS
            val full = if (saver) 2_000_000 else 8_000_000
            // Below 30 fps there are fewer pictures to describe, so fewer bits are needed.
            val bitrate = (full.toLong() * frameRate.coerceAtMost(30) / 30).toInt().coerceAtLeast(MIN_BITRATE)
            return ScreenMirrorProfile(if (saver) 540 else 1080, frameRate, bitrate, saver)
        }
    }
}
