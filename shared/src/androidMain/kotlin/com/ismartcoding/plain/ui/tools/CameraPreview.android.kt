package com.ismartcoding.plain.ui.tools

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaCodecInfo.CodecCapabilities
import com.ismartcoding.plain.platform.isRPlus
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.compose.foundation.AndroidEmbeddedExternalSurface
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.AndroidExternalSurfaceScope
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import java.io.DataInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val DECODE_WAIT_US = 10_000L
private const val FIRST_PICTURE_MS = 200L

/** What the fingers do waits where only the newest place counts, not in here. */
private const val CONTROL_BUFFER_BYTES = 4096

internal actual fun openVideoPipe(): VideoPipe = object : VideoPipe {
    private val sockets = ParcelFileDescriptor.createSocketPair().also {
        // This end only sends controls; the pictures come from the other one.
        Os.setsockoptInt(it[0].fileDescriptor, OsConstants.SOL_SOCKET, OsConstants.SO_SNDBUF, CONTROL_BUFFER_BYTES)
    }
    private val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(sockets[0]))
    override val writer get() = sockets[1].fd
    override fun readFully(bytes: ByteArray, count: Int) = input.readFully(bytes, 0, count)
    override fun write(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) offset += Os.write(sockets[0].fileDescriptor, bytes, offset, bytes.size - offset)
    }
    override fun shutdown() = Os.shutdown(sockets[0].fileDescriptor, OsConstants.SHUT_RDWR)
    override fun close() {
        input.close()
        sockets[1].close()
    }
}

/**
 * Shows what [codec] has decoded, on a thread of its own: whoever reads the connection does not wait for a picture,
 * and the sound that comes after it does not either.
 */
private class DecoderOutput(private val codec: MediaCodec, private val onSize: (Int, Int) -> Unit) : AutoCloseable {
    @Volatile private var closed = false
    @Volatile private var failure: Exception? = null
    @Volatile private var hasShown = false
    private val first = CountDownLatch(1)
    private val thread = thread(name = "VideoOutput") {
        try {
            while (!closed) showNewest()
        } catch (error: Exception) {
            if (!closed) failure = error
        } finally {
            first.countDown()
        }
    }

    private fun showNewest() {
        val info = MediaCodec.BufferInfo()
        var latest = -1
        var timeoutUs = DECODE_WAIT_US
        while (true) {
            val output = codec.dequeueOutputBuffer(info, timeoutUs)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = codec.outputFormat
                onSize(format.visibleDimension("left", "right", MediaFormat.KEY_WIDTH),
                    format.visibleDimension("top", "bottom", MediaFormat.KEY_HEIGHT))
                continue
            }
            if (output < 0) break
            if (latest >= 0) codec.releaseOutputBuffer(latest, false)
            latest = output
            timeoutUs = 0
        }
        if (latest < 0) return
        codec.releaseOutputBuffer(latest, true)
        hasShown = true
        first.countDown()
    }

    fun check() {
        failure?.let { throw IllegalStateException("Video decoder failed", it) }
    }

    /** Whether there is a picture. The first may be the only one for long, on a still screen: that one is waited for. */
    fun shown(): Boolean {
        val shown = first.await(FIRST_PICTURE_MS, TimeUnit.MILLISECONDS)
        check()
        return shown && hasShown
    }

    override fun close() {
        closed = true
        thread.join()
    }
}

@Composable
internal actual fun VideoSurface(width: Dp, height: Dp, turns: Int, direct: Boolean, onSize: (Int, Int) -> Unit, play: suspend (VideoDecoder) -> Unit) {
    val content: AndroidExternalSurfaceScope.() -> Unit = {
        onSurface { surface, _, _ ->
            var owned: MediaCodec? = null
            var output: DecoderOutput? = null
            try {
                var pts = 0L
                play(VideoDecoder { bytes, size ->
                    val codec = owned ?: MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                        owned = it
                        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, CAMERA_WIDTH, CAMERA_HEIGHT)
                        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MIRROR_FRAME_LIMIT)
                        val capabilities = it.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        if (isRPlus() && capabilities.isFeatureSupported(CodecCapabilities.FEATURE_LowLatency)) {
                            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        it.configure(format, surface, null, 0)
                        it.start()
                    }
                    val shows = output ?: DecoderOutput(codec, onSize).also { output = it }
                    shows.check()
                    val index = codec.dequeueInputBuffer(500_000)
                    check(index >= 0)
                    checkNotNull(codec.getInputBuffer(index)).put(bytes, 0, size)
                    codec.queueInputBuffer(index, 0, size, pts, 0)
                    pts += 33_333
                    shows.shown()
                })
            } finally {
                // The codec goes only after nobody waits for its pictures any more.
                output?.close()
                owned?.release()
            }
        }
    }
    val size = IntSize(CAMERA_WIDTH, CAMERA_HEIGHT)
    if (direct) {
        AndroidExternalSurface(modifier = Modifier.requiredSize(width, height), surfaceSize = size, onInit = content)
    } else {
        AndroidEmbeddedExternalSurface(
            modifier = Modifier.requiredSize(width, height).rotate(turns * 90f),
            surfaceSize = size,
            onInit = content,
        )
    }
}

private fun MediaFormat.visibleDimension(start: String, end: String, dimension: String): Int =
    if (containsKey("crop-$end")) getInteger("crop-$end") - getInteger("crop-$start") + 1 else getInteger(dimension)
