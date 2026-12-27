package com.ismartcoding.plain.services.screenmirror

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.ismartcoding.plain.lib.screenmirror.H264AnnexB
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch

/**
 * AVC/HEVC hardware encoder wrapping MediaCodec. Produces annex-b NAL units
 * via [onEncoded] callback. Input is a Surface — caller feeds it via
 * VirtualDisplay.createVirtualDisplay(display, surface), so frames are
 * GPU-direct (no SurfaceTexture readback, no I420 conversion).
 *
 * Replaces WebRtcPeerSession / libwebrtc's encoder.
 */
class MediaCodecVideoEncoder(
    private val width: Int,
    private val height: Int,
    private val frameRate: Int = 60,
    private val bitrateBps: Int = 8_000_000,
    private val iFrameIntervalSec: Int = 10,
    private val repeatPreviousFrameAfterUs: Long = 100_000L,
    private val latency: Int? = 1,
) {
    companion object {
        private const val TAG = "MirrorCodec"
        const val MIME = "video/avc"

        // OverloadDetector thresholds — inlined constants so the detector
        // class stays a simple inner class (Kotlin prohibits companion
        // objects in inner classes).
        private const val OVERLOAD_SAMPLE_FRAMES = 120
        // Gaps this long mean the screen stood still, not that the encoder is slow.
        private const val OVERLOAD_IDLE_GAP_NS = 80_000_000L
        // Overloaded when a frame takes over 1.32 frame periods (22 ms at 60 fps).
        private const val OVERLOAD_PERIOD_BUDGET_NS = 1_320_000_000L
        // Output is returned as soon as it is ready; this only limits how often an idle loop wakes.
        private const val DEQUEUE_TIMEOUT_US = 50_000L

        fun queryEncoderCaps(): EncoderVideoCaps? {
            return try {
                val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .firstOrNull { it.isEncoder && MIME in it.supportedTypes }
                val caps = info?.getCapabilitiesForType(MIME) ?: return null
                val vc = caps.videoCapabilities ?: return null
                EncoderVideoCaps(
                    maxWidth = vc.supportedWidths.upper,
                    maxHeight = vc.supportedHeights.upper,
                    widthAlignment = vc.widthAlignment,
                    heightAlignment = vc.heightAlignment,
                )
            } catch (e: Exception) {
                Log.e(TAG, "queryEncoderCaps failed: ${e.message}")
                null
            }
        }
    }

    /**
     * Encoder overload detector. Averages the gaps between the first frames that came out while the
     * screen was moving, then reports once through [MediaCodecVideoEncoder.onOverloaded].
     */
    private inner class OverloadDetector {

        private var fired = false
        private var frames = 0
        private var totalPeriodNs = 0L

        fun recordFramePeriod(periodNs: Long) {
            if (fired || periodNs >= OVERLOAD_IDLE_GAP_NS) return
            frames++
            totalPeriodNs += periodNs
            if (frames >= OVERLOAD_SAMPLE_FRAMES) evaluate()
        }

        private fun evaluate() {
            fired = true
            val avgPeriodNs = totalPeriodNs / frames
            val overloaded = avgPeriodNs > OVERLOAD_PERIOD_BUDGET_NS / frameRate
            Log.d(TAG, "overload-check: frames=$frames avgPeriod=${avgPeriodNs / 1_000_000}ms overloaded=$overloaded")
            if (overloaded) scope.launch { onOverloaded?.invoke() }
        }
    }

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var outputThread: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val overloadDetector = OverloadDetector()

    var onEncoded: ((nalu: ByteArray, isKeyFrame: Boolean, pts: Long) -> Unit)? = null
    var onCodecConfig: ((configBytes: ByteArray) -> Unit)? = null

    /**
     * Fired once when the encoder cannot sustain real-time output for the
     * current configuration. Caller should reduce resolution / encoder
     * parameters and recreate the encoder.
     *
     * Detection is based on the first 120 frames' actual output cadence —
     * not on build version or any other static property.
     */
    var onOverloaded: (() -> Unit)? = null

    var isHevc = false
        private set

    fun start(preferHevc: Boolean = false) {
        if (preferHevc && Build.VERSION.SDK_INT >= 29) {
            try {
                val candidate = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                codec = candidate
                if (candidate.codecInfo.isHardwareAccelerated) {
                    configure(candidate, MediaFormat.MIMETYPE_VIDEO_HEVC)
                    return
                }
            } catch (error: Exception) {
                Log.w(TAG, "HEVC initialization failed, using AVC", error)
            }
            stop()
        }
        val avc = MediaCodec.createEncoderByType(MIME)
        codec = avc
        configure(avc, MIME)
    }

    fun createFormat(mime: String): MediaFormat = MediaFormat.createVideoFormat(mime, width, height).apply {
        // Zero is the default, but a B frame would make every picture wait for the next one.
        if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
        }
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
        setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
        // The same key as MediaFormat.KEY_MAX_FPS_TO_ENCODER (public since API 29), which surface
        // encoders also honour on older releases. Without it the screen's own rate is encoded.
        setFloat("max-fps-to-encoder", frameRate.toFloat())
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec)
        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, repeatPreviousFrameAfterUs)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (latency != null) {
            setInteger(MediaFormat.KEY_LATENCY, latency)
        }
    }

    private fun configure(c: MediaCodec, mime: String) {
        c.configure(createFormat(mime), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = c.createInputSurface()
        c.start()
        isHevc = mime == MediaFormat.MIMETYPE_VIDEO_HEVC
        Log.d(TAG, "started $mime ${width}x${height}@${frameRate}fps ${bitrateBps / 1_000_000}Mbps iFrame=${iFrameIntervalSec}s")
        outputThread = scope.launch { drainLoop() }
    }

    fun getInputSurface(): Surface = inputSurface
        ?: error("encoder not started")

    fun setBitrate(bps: Int) {
        val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) }
        try {
            codec?.setParameters(b)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "setBitrate failed: ${e.message}")
        }
    }

    fun requestKeyFrame() {
        val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
        codec?.setParameters(b)
    }

    suspend fun stopAndJoin() {
        outputThread?.cancelAndJoin()
        stop()
    }

    fun stop() {
        outputThread?.cancel()
        outputThread = null
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        codec?.release()
        codec = null
        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null
        Log.d(TAG, "stopped")
    }

    private suspend fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        var frameCount = 0L
        var keyFrameCount = 0L
        var lastFrameTime = System.nanoTime()
        var totalFrameSize = 0L

        while (currentCoroutineContext().isActive) {
            val c = codec ?: return
            val idx = try {
                c.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
            } catch (e: Exception) {
                Log.e(TAG, "dequeue failed: ${e.message}")
                return
            }
            try {
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        emitCodecConfig(c.outputFormat)
                    }
                    idx >= 0 -> {
                        val now = System.nanoTime()
                        val sinceLast = now - lastFrameTime
                        lastFrameTime = now
                        overloadDetector.recordFramePeriod(sinceLast)
                        processOutputBuffer(c, idx, info, sinceLast).also {
                            if (it.encoded) {
                                frameCount++
                                totalFrameSize += it.size
                                if (it.isKey) keyFrameCount++
                                if (frameCount % 60 == 0L) logPeriodicStats(frameCount, keyFrameCount, totalFrameSize, sinceLast)
                            }
                        }
                        c.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            } catch (e: IllegalStateException) {
                Log.e(TAG, "codec stopped mid-iteration: ${e.message}")
                return
            }
        }
    }

    private data class BufferResult(val encoded: Boolean, val size: Long, val isKey: Boolean)

    private fun processOutputBuffer(c: MediaCodec, idx: Int, info: MediaCodec.BufferInfo, sinceLast: Long): BufferResult {
        val buf = c.getOutputBuffer(idx) ?: return BufferResult(false, 0, false)
        if (info.size <= 0) return BufferResult(false, 0, false)
        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        val isKey = info.flags and MediaCodec.BUFFER_FLAG_SYNC_FRAME != 0
        if (!isConfig || isKey) {
            val data = ByteArray(info.size)
            buf.position(info.offset)
            buf.get(data, 0, info.size)
            onEncoded?.invoke(H264AnnexB.avccToAnnexB(data), isKey, info.presentationTimeUs)
        }
        return BufferResult(encoded = true, size = info.size.toLong(), isKey = isKey)
    }

    private fun emitCodecConfig(format: MediaFormat) {
        val rawSps = format.getByteBuffer("csd-0")
        if (isHevc) {
            // MediaCodec packs VPS, SPS and PPS together in csd-0 for HEVC.
            val sets = checkNotNull(rawSps).duplicate()
            onCodecConfig?.invoke(H264AnnexB.avccToAnnexB(ByteArray(sets.remaining()).also(sets::get)))
            return
        }
        val rawPps = format.getByteBuffer("csd-1")
        val sps: ByteArray? = rawSps?.let { ByteArray(it.remaining()).also(it::get) }
        val pps: ByteArray? = rawPps?.let { ByteArray(it.remaining()).also(it::get) }
        Log.d(TAG, "codec-spec raw: sps=${sps?.let { hex(it) }} (${sps?.size}B) pps=${pps?.let { hex(it) }} (${pps?.size}B)")
        if (sps != null && pps != null && sps.isNotEmpty() && pps.isNotEmpty()) {
            val config = H264AnnexB.joinSpsPps(sps, pps)
            onCodecConfig?.invoke(config)
            Log.d(TAG, "annex-B config: ${config.size}B = ${hex(config)}")
        } else {
            Log.d(TAG, "codec-spec unavailable (rawSps=${rawSps?.remaining()} rawPps=${rawPps?.remaining()})")
        }
    }

    private fun logPeriodicStats(frameCount: Long, keyFrameCount: Long, totalFrameSize: Long, sinceLast: Long) {
        val avgSize = totalFrameSize / frameCount
        Log.d(
            TAG,
            "drain stats: frames=${frameCount} keyFrames=${keyFrameCount} " +
                "avgSize=${avgSize}B lastGap=${sinceLast / 1_000_000}ms"
        )
    }

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
}

data class EncoderVideoCaps(
    val maxWidth: Int,
    val maxHeight: Int,
    val widthAlignment: Int,
    val heightAlignment: Int,
)
