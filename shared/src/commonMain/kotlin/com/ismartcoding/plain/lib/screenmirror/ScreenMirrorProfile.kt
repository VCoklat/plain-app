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
        private const val ULTRA_FPS = 15
        private const val MIN_BITRATE = 800_000
        private const val SUPER_SAVER_MIN_BITRATE = 500_000

        /** 0 means automatic; anything else is kept between [MIN_FPS] and [MAX_FPS]. */
        fun normalizeFps(fps: Int): Int = if (fps <= 0) 0 else fps.coerceIn(MIN_FPS, MAX_FPS)

        /**
         * [superSaver] is this phone's own choice to share with as little data as possible. [ultra] goes
         * further: few frames as well, for reading and tapping rather than for video.
         */
        fun of(saver: Boolean, manualFps: Int, superSaver: Boolean = false, ultra: Boolean = false): ScreenMirrorProfile {
            @Suppress("NAME_SHADOWING")
            val superSaver = superSaver || ultra
            @Suppress("NAME_SHADOWING")
            val saver = saver || superSaver
            val manual = normalizeFps(manualFps)
            val chosen = if (manual != 0) manual else if (saver) SAVER_FPS else MAX_FPS
            val frameRate = if (ultra) chosen.coerceAtMost(ULTRA_FPS) else chosen
            val full = if (superSaver) 1_000_000 else if (saver) 2_000_000 else 8_000_000
            // Below 30 fps there are fewer pictures to describe, so fewer bits are needed.
            val bitrate = (full.toLong() * frameRate.coerceAtMost(30) / 30).toInt().coerceAtLeast(if (superSaver) SUPER_SAVER_MIN_BITRATE else MIN_BITRATE)
            return ScreenMirrorProfile(if (saver) 540 else 1080, frameRate, bitrate, saver)
        }
    }
}
