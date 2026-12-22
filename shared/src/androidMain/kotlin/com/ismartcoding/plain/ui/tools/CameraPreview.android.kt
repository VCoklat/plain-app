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

private const val DECODE_WAIT_US = 20_000L

internal actual fun openVideoPipe(): VideoPipe = object : VideoPipe {
    private val sockets = ParcelFileDescriptor.createSocketPair()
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

@Composable
internal actual fun VideoSurface(width: Dp, height: Dp, turns: Int, direct: Boolean, onSize: (Int, Int) -> Unit, play: suspend (VideoDecoder) -> Unit) {
    val content: AndroidExternalSurfaceScope.() -> Unit = {
        onSurface { surface, _, _ ->
            var owned: MediaCodec? = null
            try {
                val info = MediaCodec.BufferInfo()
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
                    val index = codec.dequeueInputBuffer(500_000)
                    check(index >= 0)
                    checkNotNull(codec.getInputBuffer(index)).put(bytes, 0, size)
                    codec.queueInputBuffer(index, 0, size, pts, 0)
                    pts += 33_333
                    // Wait a moment for this frame, so it does not sit in the decoder until the next
                    // one arrives, and show only the newest picture when several are ready.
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
                    if (latest >= 0) codec.releaseOutputBuffer(latest, true)
                    latest >= 0
                })
            } finally {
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
