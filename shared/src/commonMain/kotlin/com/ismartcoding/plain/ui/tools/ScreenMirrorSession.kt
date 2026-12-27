package com.ismartcoding.plain.ui.tools

import androidx.compose.runtime.*
import com.ismartcoding.plain.features.screenmirror.*
import com.ismartcoding.plain.lib.JsonHelper
import com.ismartcoding.plain.lib.logcat.LogCat
import com.ismartcoding.plain.lib.screenmirror.VideoPacket
import com.ismartcoding.plain.models.ScreenMirrorQuality
import com.ismartcoding.plain.models.ScreenMirrorState
import com.ismartcoding.plain.models.ScreenMirrorVideoCodec
import com.ismartcoding.plain.platform.system.Capability
import com.ismartcoding.plain.platform.system.PlatformLock
import com.ismartcoding.plain.lib.screenmirror.H264AnnexB
import kotlinx.coroutines.channels.BufferOverflow
import com.ismartcoding.plain.rust.graphql.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal const val MIRROR_FRAME_LIMIT = 4 * 1024 * 1024

@Serializable
private data class MirrorControl(val input: ScreenMirrorControlInput, val type: String = "screenMirrorControl")

internal interface MirrorAudio : AutoCloseable {
    fun play(bytes: ByteArray)
}

internal expect fun openMirrorAudio(): MirrorAudio

/**
 * What the fingers do, on its way to the other phone. Of a finger that keeps moving only the newest place counts,
 * and moves leave at most once every [MOVE_INTERVAL]; anything else leaves at once, with the moves before it.
 */
internal class MirrorControlQueue(
    private val maxPending: Int = 64,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private var lastSent: TimeMark? = null
    private val lock = PlatformLock()
    private val pending = ArrayList<ByteArray>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun offer(bytes: ByteArray): Boolean {
        val accepted = lock.withLock {
            if (isSingleTouchMove(bytes)) {
                // Fingers take turns: look back past the others' moves, but never past anything else.
                for (index in pending.indices.reversed()) {
                    val earlier = pending[index]
                    if (!isSingleTouchMove(earlier)) break
                    if (earlier[5] == bytes[5]) {
                        bytes.copyInto(earlier, 4, 4, 12)
                        return@withLock true
                    }
                }
            }
            if (pending.size >= maxPending) {
                val dropIndex = pending.indexOfFirst(::isSingleTouchMove)
                if (dropIndex < 0) return@withLock false
                pending.removeAt(dropIndex)
            }
            pending.add(if (isSingleTouch(bytes)) bytes.copyOf() else bytes)
            true
        }
        if (accepted) wake.trySend(Unit)
        return accepted
    }

    fun pollBatch(): ByteArray? = lock.withLock {
        if (pending.isEmpty()) return@withLock null
        val first = pending.removeAt(0)
        if (!isSingleTouch(first) || pending.isEmpty() || !isSingleTouch(pending[0])) return@withLock first
        var total = 1
        while (total < MAX_TOUCH_BATCH && total - 1 < pending.size && isSingleTouch(pending[total - 1])) {
            total++
        }
        val out = ByteArray(4 + total * 8)
        out[0] = TOUCH_MAGIC
        out[1] = total.toByte()
        first.copyInto(out, 4, 4, 12)
        for (i in 1 until total) {
            pending.removeAt(0).copyInto(out, 4 + i * 8, 4, 12)
        }
        out
    }

    suspend fun nextBatch(): ByteArray {
        while (true) {
            val wait = lock.withLock {
                when {
                    pending.isEmpty() -> null
                    pending.all(::isSingleTouchMove) -> lastSent?.let { MOVE_INTERVAL - it.elapsedNow() } ?: Duration.ZERO
                    else -> Duration.ZERO
                }
            }
            when {
                wait == null -> wake.receive()
                // A finger that goes down or up ends the wait.
                wait > Duration.ZERO -> withTimeoutOrNull(wait) { wake.receive() }
                else -> pollBatch()?.let {
                    lastSent = clock.markNow()
                    return it
                }
            }
        }
    }

    fun clear() = lock.withLock { pending.clear() }

    companion object {
        private const val TOUCH_MAGIC: Byte = 0x54
        private const val TOUCH_ACTION_MOVE: Byte = 1
        private const val MAX_TOUCH_BATCH = 16
        val MOVE_INTERVAL = 16.milliseconds

        private fun isSingleTouch(bytes: ByteArray): Boolean =
            bytes.size == 12 && bytes[0] == TOUCH_MAGIC && bytes[1] == 1.toByte()

        private fun isSingleTouchMove(bytes: ByteArray): Boolean =
            isSingleTouch(bytes) && bytes[4] == TOUCH_ACTION_MOVE
    }
}

internal class ScreenMirrorSession(
    private val api: GraphqlClient,
    capabilities: Collection<Capability>,
    /** The quality to begin with; null takes the other phone's. */
    private val wanted: ScreenMirrorMode? = null,
    private val subscribe: (List<GraphqlOperation>) -> Flow<GraphqlResponse>,
) {
    var audioSupported by mutableStateOf(Capability.MIRROR_AUDIO in capabilities)
        private set
    private val audioPackets = Channel<ByteArray?>(4, BufferOverflow.DROP_OLDEST)
    @kotlin.concurrent.Volatile private var audioReady = false
    var active by mutableStateOf(false)
        private set
    var controlling by mutableStateOf(false)
        private set
    var mode by mutableStateOf(ScreenMirrorMode.HD)
        private set
    var sound by mutableStateOf(false)
        private set
    var requestingAudio by mutableStateOf(false)
        private set
    private val controls = MirrorControlQueue()
    private val config = MutableStateFlow<ByteArray?>(null)

    suspend fun watch() {
        val state = GraphqlRequest<ScreenMirrorState>("subscription { screenMirrorState { running } }", field = "screenMirrorState")
        val codec = GraphqlRequest<ScreenMirrorVideoCodec?>("subscription { screenMirrorVideoCodec { annexB } }", field = "screenMirrorVideoCodec")
        val audio = GraphqlRequest<Boolean>("subscription { screenMirrorAudioGranted }", field = "screenMirrorAudioGranted")
        var owned = false
        try {
            subscribe(listOf(state.operation, codec.operation, audio.operation)).collect { response ->
                val data = checkNotNull(response.data)
                when {
                    state.field in data -> {
                        if (state.decode(data).running) {
                            mode = api.execute(GraphqlRequest<ScreenMirrorQuality>(
                                "query { screenMirrorQuality { mode resolution } }", field = "screenMirrorQuality",
                            )).mode
                            if (wanted != null && !begun) begin(wanted)
                            begun = true
                            active = true
                        } else if (active || owned) {
                            owned = false
                            error("Screen sharing stopped")
                        } else {
                            withContext(NonCancellable) {
                                owned = api.execute(GraphqlRequest("mutation { startScreenMirror(audio: $audioSupported) }", field = "startScreenMirror"))
                                check(owned)
                            }
                        }
                    }
                    codec.field in data -> config.value = codec.decode(data)?.let { Base64.decode(it.annexB) }
                    audio.field in data && requestingAudio -> {
                        audioReady = audio.decode(data)
                        sound = audioReady
                        requestingAudio = false
                    }
                }
            }
            error("Screen subscription closed")
        } finally {
            active = false
            controlling = false
            controls.clear()
            if (owned) withContext(NonCancellable) {
                check(api.execute(GraphqlRequest<Boolean>("mutation { stopScreenMirror }", field = "stopScreenMirror")))
            }
        }
    }

    private var begun = false

    /** An older PlainApp at the other end knows only the first two qualities. */
    private suspend fun begin(value: ScreenMirrorMode) {
        for (next in listOf(value, ScreenMirrorMode.SMOOTH)) {
            if (next == mode) return
            try {
                return setMode(next)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogCat.e("Screen mirror quality $next was refused", e)
            }
        }
    }

    suspend fun setMode(value: ScreenMirrorMode) {
        check(api.execute(GraphqlRequest<Boolean>(
            $$"mutation($mode: ScreenMirrorMode!) { updateScreenMirrorQuality(mode: $mode) }",
            mapOf(variable("mode", value)), field = "updateScreenMirrorQuality",
        )))
        if (value != mode && value != ScreenMirrorMode.HD) {
            sound = false
            audioReady = false
            audioPackets.trySend(null)
        }
        mode = value
    }

    suspend fun toggleSound() {
        if (!audioSupported || requestingAudio) return
        if (audioReady) {
            sound = !sound
            if (!sound) audioPackets.trySend(null)
        } else {
            requestingAudio = true
            try {
                if (api.execute(GraphqlRequest<Boolean>("mutation { requestScreenMirrorAudio }", field = "requestScreenMirrorAudio"))) {
                    audioReady = true
                    sound = true
                    requestingAudio = false
                }
            } catch (e: Exception) {
                requestingAudio = false
                throw e
            }
        }
    }

    suspend fun toggleControl(): Boolean {
        controlling = !controlling && active && api.execute(GraphqlRequest<Boolean>(
            "query { screenMirrorControlEnabled }", field = "screenMirrorControlEnabled",
        ))
        if (!controlling) controls.clear()
        return controlling
    }

    suspend fun useAccessibility() {
        check(api.execute(GraphqlRequest<Boolean>("mutation { openAccessibilitySettings }", field = "openAccessibilitySettings")))
    }

    fun navigate(action: ScreenMirrorControlAction) =
        send(JsonHelper.jsonEncode(MirrorControl(ScreenMirrorControlInput(action))).encodeToByteArray())

    fun send(bytes: ByteArray) {
        if (!active || !controlling) return
        controls.offer(bytes)
    }

    suspend fun play(peer: String, decoder: VideoDecoder, rendered: () -> Unit) = receiveVideo(peer, null) { pipe ->
        receive(pipe, decoder, rendered = rendered)
    }

    private suspend fun requestKeyFrame() {
        check(api.execute(GraphqlRequest<Boolean>("mutation { requestScreenMirrorKeyFrame }", field = "requestScreenMirrorKeyFrame")))
    }

    internal suspend fun receive(
        pipe: VideoPipe,
        decoder: VideoDecoder,
        openAudio: () -> MirrorAudio = ::openMirrorAudio,
        rendered: () -> Unit,
    ) = coroutineScope {
        val header = ByteArray(5 + VideoPacket.HEADER_SIZE)
        val packet = ByteArray(MIRROR_FRAME_LIMIT)
        pipe.readFully(header, 5)
        check(videoFrameSize(header, 1) == 1 && header[4].toInt() == 0)
        launch {
            while (isActive) {
                val bytes = controls.nextBatch()
                pipe.write(byteArrayOf((bytes.size ushr 8).toByte(), bytes.size.toByte()) + bytes)
            }
        }
        launch {
            var audio: MirrorAudio? = null
            try {
                for (sample in audioPackets) {
                    if (sample == null) {
                        audio?.close()
                        audio = null
                    } else {
                        if (audio == null) audio = openAudio()
                        audio.play(sample)
                    }
                }
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                sound = false
                audioSupported = false
                LogCat.e("Screen audio playback failed", error)
            } finally {
                audio?.close()
            }
        }
        var activeConfig: ByteArray? = null
        var pendingConfig: ByteArray? = null
        var expected: Int? = null
        var joined = false
        launch(start = CoroutineStart.UNDISPATCHED) {
            config.collect { next ->
                if (next == null) return@collect
                if (next.contentEquals(activeConfig)) {
                    pendingConfig = null
                    if (!joined) {
                        joined = true
                        requestKeyFrame()
                    }
                } else {
                    pendingConfig = next
                    expected = null
                    joined = true
                    requestKeyFrame()
                }
            }
        }
        while (isActive) {
            pipe.readFully(header, header.size)
            val length = videoFrameSize(header, packet.size) - VideoPacket.HEADER_SIZE - 1
            require(length > 0 && header[5] == VideoPacket.MAGIC)
            pipe.readFully(packet, length)
            when (header[4].toInt()) {
                2 -> {
                    audioReady = true
                    if (sound) audioPackets.trySend(packet.copyOf(length))
                }
                1 -> {
                    val flags = header[6].toInt()
                    val key = flags and VideoPacket.FLAG_KEY_FRAME.toInt() != 0
                    val hasConfig = key && (flags and VideoPacket.FLAG_CONFIG.toInt() != 0)
                    val id = H264AnnexB.readUInt32BE(header, 7)
                    if (!key) {
                        if (activeConfig == null || pendingConfig != null || expected == null) continue
                        if (id != expected) {
                            expected = null
                            launch(start = CoroutineStart.UNDISPATCHED) { requestKeyFrame() }
                            continue
                        }
                        expected = id + 1
                        if (decoder.submit(packet, length)) rendered()
                        continue
                    }
                    val embedded = if (hasConfig) H264AnnexB.extractParameterSets(packet, length) else null
                    if (embedded != null) {
                        activeConfig = embedded
                        pendingConfig = null
                        expected = id + 1
                        if (decoder.submit(packet, length)) rendered()
                        continue
                    }
                    val target = pendingConfig ?: activeConfig ?: continue
                    var size = length
                    if (pendingConfig != null || expected != id) {
                        size += target.size
                        require(size <= packet.size)
                        packet.copyInto(packet, target.size, 0, length)
                        target.copyInto(packet)
                        activeConfig = target
                        pendingConfig = null
                    }
                    expected = id + 1
                    if (decoder.submit(packet, size)) rendered()
                }
                else -> error("Unexpected screen packet")
            }
        }
    }
}

internal fun touchFrame(action: Int, pointer: Int, x: Float, y: Float): ByteArray {
    val horizontal = (x.coerceIn(0f, 1f) * 65535).roundToInt()
    val vertical = (y.coerceIn(0f, 1f) * 65535).roundToInt()
    return byteArrayOf(0x54, 1, 0, 0, action.toByte(), pointer.toByte(),
        horizontal.toByte(), (horizontal ushr 8).toByte(), vertical.toByte(), (vertical ushr 8).toByte(), 0, 0)
}
