package com.ismartcoding.plain.services.screenmirror

import com.ismartcoding.plain.rust.native.RustHostReports
import com.ismartcoding.plain.lib.coIO
import com.ismartcoding.plain.models.ScreenMirrorQuality
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.SystemClock
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import com.ismartcoding.plain.features.screenmirror.ScreenMirrorMode
import com.ismartcoding.plain.lib.JsonHelper.jsonEncode
import com.ismartcoding.plain.platform.isUPlus
import com.ismartcoding.plain.platform.isQPlus
import com.ismartcoding.plain.platform.permissions.Permission
import com.ismartcoding.plain.platform.permissions.isGranted
import com.ismartcoding.plain.lib.logcat.LogCat
import com.ismartcoding.plain.services.ScreenMirrorService
import com.ismartcoding.plain.models.ScreenMirrorVideoCodec
import com.ismartcoding.plain.lib.screenmirror.ScreenMirrorCaptureSize
import com.ismartcoding.plain.lib.screenmirror.ScreenMirrorAdapter
import com.ismartcoding.plain.lib.screenmirror.ScreenMirrorProfile
import com.ismartcoding.plain.lib.screenmirror.VideoPacket
import com.ismartcoding.plain.platform.isRPlus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Owns MediaProjection + VirtualDisplay + the two encoders. Pushes H.264 NAL
 * units and Opus packets to all connected ws clients.
 */
class ScreenMirrorPipeline(
    private val context: Context,
    private val projection: MediaProjection,
    private var quality: ScreenMirrorQuality,
    private val getIsPortrait: () -> Boolean = { true },
    private var manualFps: Int = 0,
    private var superSaver: Boolean = false,
    private var followMotion: Boolean = false,
    private var ultra: Boolean = false,
) {
    companion object {
        private const val TAG = "MirrorPipeline"
        private const val VD_NAME = "PlainMirrorVD"
        // Picture size while the screen keeps changing, when following motion.
        private const val MOVING_SCALE_PERCENT = 75
        private const val ADAPT_PERIOD_MS = 1_000L
        private const val AUDIO_BITRATE = 64_000
        private const val SAVER_AUDIO_BITRATE = 32_000
        // Without a viewer the pipeline rests: this long after sharing starts, time to open the viewer...
        private const val FIRST_VIEWER_MS = 60_000L
        // ... and this long after the last one left. A lost connection is mostly back sooner.
        private const val NEXT_VIEWER_MS = 10_000L
    }

    /**
     * Decides whether this session should run with "low-end" encoder params
     * (reduced pixel budget, shorter I-frame intervals, etc.).
     *
     * Two-tier decision:
     *  1. **Initial guess** — [API < 30][isRPlus] → true. Prevents the first
     *     2 seconds of jank on obviously-old devices before the runtime
     *     detector has enough samples.
     *  2. **Runtime verdict** — [onEncoderOverloaded] flips [forceLowEnd] to
     *     true permanently. This catches every slow encoder regardless of
     *     API level (e.g. underpowered Android 10/11 ROMs).
     *
     * One-way latch — once low-end, never goes back. Avoids oscillation.
     */
    private inner class LowEndPolicy {
        private val initiallyLowEnd = !isRPlus()

        @Volatile private var forceLowEnd = false
        @Volatile private var didDowngrade = false

        val active: Boolean get() = forceLowEnd || initiallyLowEnd

        /** Pixel budget fed to [com.ismartcoding.plain.lib.screenmirror.ScreenMirrorCaptureSize.compute]. */
        val maxPixels: Int get() = if (active) 1_500_000 else Int.MAX_VALUE

        /** [MediaFormat.KEY_I_FRAME_INTERVAL] in seconds. */
        val iFrameIntervalSec: Int get() = if (active) 2 else 10

        /** [MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER] in µs. */
        val repeatPreviousFrameAfterUs: Long get() = if (active) 33_000L else 100_000L

        /** [MediaFormat.KEY_LATENCY] value, null = skip the key entirely. */
        val latency: Int? get() = if (active) null else 1

        /**
         * Called from the encoder overload detector. Returns `true` if this
         * is the first downgrade (caller should rebuild the encoder);
         * subsequent calls are no-ops to avoid rebuild loops.
         */
        fun onEncoderOverloaded(): Boolean {
            if (didDowngrade) return false
            didDowngrade = true
            forceLowEnd = true
            LogCat.d("$TAG: encoder overloaded — downgrading to low-end profile")
            return true
        }
    }

    private var videoEncoder: MediaCodecVideoEncoder? = null
    private var audioEncoder: MediaCodecAudioEncoder? = null
    private var audioSaver = false
    private var virtualDisplay: VirtualDisplay? = null
    private val lowEndPolicy = LowEndPolicy()

    @Volatile
    private var cachedConfig: ByteArray? = null

    @Volatile
    private var pendingConfigBroadcast: ByteArray? = null

    private val videoStream = VideoPacket.VideoStream()
    private val adapter = ScreenMirrorAdapter()
    private val adaptScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var adaptJob: Job? = null

    /** Nobody watches, so nothing is captured, encoded or sent until a viewer asks for a picture. */
    @Volatile
    private var resting = false

    /** When to rest unless a viewer asks for a picture before; null while one is watching. */
    @Volatile
    private var restAt: Long? = null

    val unwatched: Boolean get() = restAt != null

    @Volatile
    private var audioFrameId: Int = 0

    @OptIn(ExperimentalEncodingApi::class)
    fun getScreenMirrorVideoCodec(): ScreenMirrorVideoCodec? {
        val config = cachedConfig ?: return null

        // Without a picture: no viewer asks for one here, and it is hundreds of kilobytes.
        return ScreenMirrorVideoCodec(annexB = Base64.encode(config))
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun awaitVideoCodec(timeoutMs: Long = 3000): ScreenMirrorVideoCodec? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (cachedConfig == null) {
            if (System.currentTimeMillis() > deadline) {
                LogCat.w("$TAG: timed out waiting for codec config (${timeoutMs}ms)")
                return null
            }
            delay(50)
        }
        return getScreenMirrorVideoCodec()
    }

    private val profile: ScreenMirrorProfile
        get() = ScreenMirrorProfile.of(
            saver = quality.mode != ScreenMirrorMode.HD,
            manualFps = manualFps,
            superSaver = superSaver || quality.mode == ScreenMirrorMode.SUPER,
            ultra = ultra || quality.mode == ScreenMirrorMode.ULTRA,
        )

    val effectiveResolution: Int
        get() = synchronized(adapter) {
            val full = if (adapter.small) minOf(profile.shortSide, ScreenMirrorAdapter.SMALL_SIDE) else profile.shortSide
            if (adapter.moving && full > ScreenMirrorAdapter.SMALL_SIDE) full * MOVING_SCALE_PERCENT / 100 else full
        }

    private fun targetBitrate(): Int = (profile.bitrate * synchronized(adapter) { adapter.bitrateScale }).toInt()

    fun start() {
        val (w, h, dpi) = computeCaptureSize(effectiveResolution)
        startEncoders(w, h, dpi)
        restAt = SystemClock.elapsedRealtime() + FIRST_VIEWER_MS
        keepAdapting()
    }

    private fun keepAdapting() {
        adaptJob?.cancel()
        adaptJob = adaptScope.launch {
            while (isActive) {
                delay(ADAPT_PERIOD_MS)
                val due = restAt
                // A viewer has to know the codec before it asks for a picture.
                if (due != null && SystemClock.elapsedRealtime() >= due && cachedConfig != null) {
                    rest()
                    break
                }
                adapt()
            }
        }
    }

    private fun rest() {
        LogCat.d("$TAG: nobody is watching, resting")
        resting = true
        virtualDisplay?.surface = null
        try {
            videoEncoder?.stop()
        } catch (_: Exception) {
        }
        videoEncoder = null
        stopAudio()
    }

    private fun wake() {
        val display = virtualDisplay ?: return
        val (w, h, dpi) = computeCaptureSize(effectiveResolution)
        val video = createVideoEncoder(w, h)
        try {
            display.resize(w, h, dpi)
            display.surface = video.getInputSurface()
        } catch (e: Exception) {
            videoEncoder = null
            video.stop()
            throw e
        }
        resting = false
        LogCat.d("$TAG: a viewer is there, encoder at ${w}x${h}")
        if (!profile.saver) startAudio()
        keepAdapting()
    }

    /** The last viewer left. */
    fun onViewersLeft() {
        adaptScope.launch { restAt = SystemClock.elapsedRealtime() + NEXT_VIEWER_MS }
    }

    private fun adapt() {
        val target = profile
        adjust("screen or line") {
            tick(SystemClock.elapsedRealtime(), (target.bitrate * bitrateScale).toInt(), target.frameRate, followMotion, target.shortSide)
        }
    }

    /** Pictures wait for the line, which carries so much. Called by the core (scripts/hemat/line.rs). */
    fun followLine(bitsPerSecond: Long) {
        if (resting) return
        val target = profile
        adaptScope.launch {
            adjust("line of ${bitsPerSecond / 1000} kbps") {
                onLine(SystemClock.elapsedRealtime(), bitsPerSecond, target.bitrate, target.shortSide)
            }
        }
    }

    /** [change] returns true when the encoder has to follow; another size needs another encoder. */
    private fun adjust(reason: String, change: ScreenMirrorAdapter.() -> Boolean) {
        var beforeShape = 0 to false
        var afterShape = beforeShape
        var moving = false
        val changed = synchronized(adapter) {
            beforeShape = effectiveResolution to adapter.small
            adapter.change().also {
                afterShape = effectiveResolution to adapter.small
                moving = adapter.moving
            }
        }
        if (!changed) return
        if (beforeShape != afterShape) rebuildEncoderAndResize("$reason, moving=$moving small=${afterShape.second}")
        else videoEncoder?.setBitrate(targetBitrate())
    }

    fun onOrientationChanged() {
        rebuildEncoderAndResize("orientation changed (portrait=${getIsPortrait()})")
    }

    fun setQuality(quality: ScreenMirrorQuality) {
        if (this.quality == quality) return
        reshape("quality=${quality.mode}") { this.quality = quality }
        // Data Saver sends no sound until a viewer asks for it again.
        if (profile.saver) stopAudio() else if (virtualDisplay != null) startAudio()
    }

    fun setFps(fps: Int) {
        if (manualFps == fps) return
        reshape("fps=$fps") { manualFps = fps }
    }

    fun setSuperSaver(value: Boolean) {
        if (superSaver == value) return
        reshape("super saver=$value") { superSaver = value }
        if (profile.saver) stopAudio() else if (virtualDisplay != null) startAudio()
    }

    fun setUltra(value: Boolean) {
        if (ultra == value) return
        reshape("ultra saver=$value") { ultra = value }
        if (profile.saver) stopAudio() else if (virtualDisplay != null) startAudio()
    }

    fun setFollowMotion(value: Boolean) {
        followMotion = value
    }

    /** [change] is one of [profile]. */
    private inline fun reshape(reason: String, change: () -> Unit) {
        val before = profile.bitrate
        change()
        val after = profile
        synchronized(adapter) { adapter.onProfile(SystemClock.elapsedRealtime(), before, after.bitrate, after.shortSide) }
        rebuildEncoderAndResize(reason)
    }

    private fun rebuildEncoderAndResize(reason: String) {
        val (w, h, dpi) = computeCaptureSize(effectiveResolution)
        LogCat.d("$TAG: $reason, encoder at ${w}x${h}")
        if (videoEncoder == null || virtualDisplay == null) return
        val oldEncoder = videoEncoder
        val video = createVideoEncoder(w, h)
        try {
            virtualDisplay?.surface = video.getInputSurface()
        } catch (e: Exception) {
            LogCat.e("$TAG: setSurface failed: ${e.message}")
            video.stop()
            videoEncoder = oldEncoder
            return
        }
        videoEncoder = video
        try {
            oldEncoder?.stop()
        } catch (_: Exception) {
        }
        try {
            virtualDisplay?.resize(w, h, dpi)
        } catch (e: Exception) {
            LogCat.e("$TAG: resize failed: ${e.message}")
        }
    }

    private fun broadcastConfig() {
        val config = jsonEncode(getScreenMirrorVideoCodec())
        coIO { RustHostReports.screenMirrorCodec(config) }
    }

    /** Every viewer asks when it joins, so this is also how the pipeline hears that someone is watching. */
    fun requestKeyFrame() {
        val joins = restAt != null
        restAt = null
        val modest = joins && synchronized(adapter) { adapter.onViewerJoined(SystemClock.elapsedRealtime(), profile.bitrate) }
        if (!resting) {
            if (modest) videoEncoder?.setBitrate(targetBitrate())
            return askKeyFrame()
        }
        adaptScope.launch {
            while (resting && restAt == null && virtualDisplay != null) {
                try {
                    wake()
                } catch (e: Exception) {
                    LogCat.e("$TAG: could not go on: ${e.message}", e)
                    delay(ADAPT_PERIOD_MS)
                }
            }
        }
    }

    private fun askKeyFrame() {
        if (synchronized(adapter) { adapter.onKeyFrameRequest(SystemClock.elapsedRealtime()) }) {
            LogCat.d("$TAG: viewer keeps losing frames, lowering the bitrate")
            videoEncoder?.setBitrate(targetBitrate())
        }
        videoEncoder?.requestKeyFrame()
        LogCat.d("$TAG: key frame requested by client")
    }

    private fun startEncoders(w: Int, h: Int, dpi: Int) {
        val video = createVideoEncoder(w, h)
        val displaySurface = video.getInputSurface()

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                LogCat.d("$TAG: MediaProjection onStop (system revoked)")
                ScreenMirrorService.instance?.stop()
            }
        }, null)

        val vdFlags = if (isUPlus()) 0 else DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
        val vd = projection.createVirtualDisplay(VD_NAME, w, h, dpi, vdFlags, displaySurface, null, null)
        if (vd == null) {
            LogCat.e("$TAG: createVirtualDisplay returned null")
            video.stop()
            videoEncoder = null
            return
        }
        virtualDisplay = vd
        LogCat.d("$TAG: started ${w}x${h} dpi=$dpi")

        if (!profile.saver) startAudio()
    }

    private fun stopAudio() {
        try {
            audioEncoder?.stop()
        } catch (_: Exception) {
        }
        audioEncoder = null
    }

    fun startAudio() {
        if (resting || !isQPlus() || !Permission.RECORD_AUDIO.isGranted()) return
        val saver = profile.saver
        if (audioEncoder != null) {
            if (audioSaver == saver) return
            stopAudio()
        }
        audioSaver = saver
        // Stereo in both: every viewer is set up for two channels.
        val bitrate = if (saver) SAVER_AUDIO_BITRATE else AUDIO_BITRATE
        audioEncoder = MediaCodecAudioEncoder(projection, bitrateBps = bitrate).apply {
            onEncoded = { opus, pts ->
                val packet = VideoPacket.encode(audioFrameId++, pts, VideoPacket.FLAG_AUDIO, opus)
                RustHostReports.screenMirrorAudio(packet)
            }
            start()
        }
    }

    private fun createVideoEncoder(w: Int, h: Int): MediaCodecVideoEncoder {
        val target = profile
        val small = synchronized(adapter) { adapter.small }
        val video = MediaCodecVideoEncoder(
            width = w, height = h,
            frameRate = if (small) minOf(target.frameRate, ScreenMirrorAdapter.SMALL_FPS) else target.frameRate,
            bitrateBps = targetBitrate(),
            // Data Saver keeps the sparse key frames and idle repeats on every phone: both cost data.
            iFrameIntervalSec = if (target.saver) 10 else lowEndPolicy.iFrameIntervalSec,
            repeatPreviousFrameAfterUs = if (target.saver) 100_000L else lowEndPolicy.repeatPreviousFrameAfterUs,
            latency = lowEndPolicy.latency,
        ).also {
            it.onCodecConfig = { configBytes ->
                // Viewers that have the same one need no round trip: they go on with the next key frame.
                val known = configBytes.contentEquals(cachedConfig)
                cachedConfig = configBytes
                LogCat.d("$TAG: cached annex-B config ${configBytes.size}B")
                if (!known) pendingConfigBroadcast = configBytes
            }
            it.onEncoded = onEncoded@{ nalu, isKey, pts ->
                synchronized(adapter) { adapter.onFrame(nalu.size, isKey) }
                if (isKey && pendingConfigBroadcast != null) {
                    broadcastConfig()
                    pendingConfigBroadcast = null
                }
                val packet = videoStream.packet(
                    timestamp = pts,
                    key = isKey,
                    data = nalu,
                    config = if (isKey) cachedConfig else null,
                    flagConfig = isKey,
                )
                RustHostReports.screenMirrorVideo(packet)
            }
            it.onOverloaded = onOverloaded@{
                if (lowEndPolicy.onEncoderOverloaded()) {
                    adaptScope.launch { rebuildEncoderAndResize("encoder overloaded") }
                }
            }
            try {
                it.start()
            } catch (e: Exception) {
                it.stop()
                throw e
            }
        }
        synchronized(adapter) { adapter.onEncoderStarted(SystemClock.elapsedRealtime()) }
        videoEncoder = video
        return video
    }

    fun stop() {
        adaptJob?.cancel()
        adaptJob = null
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        stopAudio()
        try {
            videoEncoder?.stop()
        } catch (_: Exception) {
        }
        videoEncoder = null
        try {
            projection.stop()
        } catch (_: Exception) {
        }
        LogCat.d("$TAG: stopped")
    }

    private fun computeCaptureSize(shortTarget: Int): Triple<Int, Int, Int> {
        val realSize = getRealScreenSize(context)
        val physW = realSize.x
        val physH = realSize.y
        val caps = MediaCodecVideoEncoder.queryEncoderCaps()
        val maxW = caps?.maxWidth ?: 4096
        val maxH = caps?.maxHeight ?: 4096
        val wAlign = caps?.widthAlignment ?: 2
        val hAlign = caps?.heightAlignment ?: 2
        val (w, h) = ScreenMirrorCaptureSize.compute(
            physW, physH, shortTarget, maxW, maxH, wAlign, hAlign,
            maxPixels = lowEndPolicy.maxPixels,
        )
        LogCat.d("$TAG: captureSize phys=${physW}x${physH} target=$shortTarget lowEnd=${lowEndPolicy.active} encMax=${maxW}x${maxH} align=${wAlign}x${hAlign} → ${w}x${h}")
        return Triple(w, h, context.resources.displayMetrics.densityDpi)
    }
}
