package com.ismartcoding.plain.ui.tools

import com.ismartcoding.plain.features.screenmirror.*
import com.ismartcoding.plain.lib.JsonHelper
import com.ismartcoding.plain.platform.system.AppFeatureType
import com.ismartcoding.plain.platform.system.Capability
import com.ismartcoding.plain.platform.system.has
import com.ismartcoding.plain.rust.graphql.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ScreenMirrorSessionTest {
    private val events = Channel<GraphqlResponse>(Channel.UNLIMITED)
    private val calls = mutableListOf<String>()
    private var controlAllowed = false
    private var subscriptions = 0
    private fun sessionFor(vararg capabilities: Capability) = ScreenMirrorSession(GraphqlClient { request ->
        val field = request.query.substringAfter("{ ").takeWhile { it.isLetter() }
        calls += field
        if (field == "startScreenMirror") assertTrue("audio: ${Capability.MIRROR_AUDIO in capabilities}" in request.query)
        val value = when (field) {
            "screenMirrorQuality" -> """{"mode":"SMOOTH","resolution":720}"""
            "screenMirrorControlEnabled" -> controlAllowed.toString()
            "requestScreenMirrorAudio" -> "false"
            "updateScreenMirrorQuality" -> {
                assertEquals("HD", JsonHelper.jsonDecodeFromElement<String>(request.variables.getValue("mode")))
                "true"
            }
            "startScreenMirror", "stopScreenMirror", "requestScreenMirrorKeyFrame" -> "true"
            else -> fail(field)
        }
        JsonHelper.jsonDecode<GraphqlResponse>("""{"data":{"$field":$value}}""")
    }, capabilities.toList()) {
        subscriptions++
        assertEquals(3, it.size)
        assertTrue(it.all { op -> op.query.startsWith("subscription") })
        events.receiveAsFlow()
    }

    private val session = sessionFor(Capability.MIRROR_AUDIO)

    @Test
    fun videoOnlyDeviceNeverRequestsAudio() = runTest {
        val viewer = sessionFor(Capability.SCREEN_MIRROR)
        val watcher = launch { viewer.watch() }
        running(false)
        running(true)
        viewer.toggleSound()
        assertFalse(viewer.sound)
        assertFalse(viewer.requestingAudio)
        assertEquals(listOf("startScreenMirror", "screenMirrorQuality"), calls)
        watcher.cancelAndJoin()
    }

    private suspend fun running(value: Boolean) {
        events.send(JsonHelper.jsonDecode("""{"data":{"screenMirrorState":{"running":$value}}}"""))
        yield()
    }

    @Test
    fun requiresAdvertisedCapability() {
        assertFalse(AppFeatureType.SCREEN_MIRROR.has(listOf(Capability.HARDWARE_CAMERA)))
        assertTrue(AppFeatureType.SCREEN_MIRROR.has(listOf(Capability.SCREEN_MIRROR)))
    }

    @Test
    fun startsOnceAndReleasesOnlyOwnedProjection() = runTest {
        val watcher = launch { session.watch() }
        running(false)
        assertFalse(session.active)
        running(true)
        assertTrue(session.active)
        assertFalse(session.controlling)
        assertFalse(session.sound)
        assertEquals(ScreenMirrorMode.SMOOTH, session.mode)
        delay(60_000)
        assertEquals(listOf("startScreenMirror", "screenMirrorQuality"), calls)
        assertEquals(1, subscriptions)
        watcher.cancelAndJoin()
        assertFalse(session.active)
        running(true)
        assertEquals(listOf("startScreenMirror", "screenMirrorQuality", "stopScreenMirror"), calls)
    }

    @Test
    fun joinsExistingProjectionAndChecksPermissionBeforeControl() = runTest {
        val watcher = launch { session.watch() }
        running(true)
        assertFalse(session.toggleControl())
        controlAllowed = true
        assertTrue(session.toggleControl())
        assertFalse(session.toggleControl())
        session.setMode(ScreenMirrorMode.HD)
        assertEquals(ScreenMirrorMode.HD, session.mode)
        session.toggleSound()
        assertFalse(session.sound)
        events.send(JsonHelper.jsonDecode("""{"data":{"screenMirrorAudioGranted":true}}"""))
        yield()
        assertTrue(session.sound)
        session.toggleSound()
        assertFalse(session.sound)
        session.toggleSound()
        assertTrue(session.sound)
        watcher.cancelAndJoin()
        assertEquals(listOf("screenMirrorQuality", "screenMirrorControlEnabled", "screenMirrorControlEnabled",
            "updateScreenMirrorQuality", "requestScreenMirrorAudio"), calls)
    }

    @Test
    fun declinedProjectionDoesNotRestart() = runTest {
        val watcher = launch { assertFailsWith<IllegalStateException> { session.watch() } }
        running(false)
        running(false)
        watcher.join()
        assertEquals(listOf("startScreenMirror"), calls)
        assertFalse(session.active)
    }

    @Test
    fun touchMatchesDesktopWireFormat() {
        assertContentEquals(byteArrayOf(0x54, 1, 0, 0, 1, 7, 0, -128, -1, -1, 0, 0), touchFrame(1, 7, .5f, 1.1f))
    }

    private fun pipe(input: okio.Buffer, beforeFrame: () -> Unit = {}) = object : VideoPipe {
        override val writer = 0
        override fun readFully(bytes: ByteArray, count: Int) {
            beforeFrame()
            if (input.exhausted()) throw CancellationException()
            assertEquals(count, input.read(bytes, 0, count))
        }
        override fun write(bytes: ByteArray) = fail("View only")
        override fun shutdown() = Unit
        override fun close() = Unit
    }

    @Test
    fun unavailableAudioOutputKeepsVideoPlaying() = runTest {
        val watcher = launch { session.watch() }
        running(true)
        session.toggleSound()
        events.send(JsonHelper.jsonDecode("""{"data":{"screenMirrorAudioGranted":true}}"""))
        events.send(JsonHelper.jsonDecode("""{"data":{"screenMirrorVideoCodec":{"annexB":"AQI="}}}"""))
        yield()
        assertTrue(session.sound)
        val input = okio.Buffer().writeInt(1).writeByte(0)
            .writeInt(16).writeByte(2).writeByte(0x56).writeByte(4).writeInt(0).writeLong(0).writeByte(42)
            .writeInt(16).writeByte(1).writeByte(0x56).writeByte(1).writeInt(0).writeLong(0).writeByte(7)
        var frames = 0
        assertFailsWith<CancellationException> {
            session.receive(pipe(input) { testScheduler.runCurrent() }, VideoDecoder { _, _ -> true },
                openAudio = { error("Missing audio output") }) { frames++ }
        }
        assertFalse(session.sound)
        assertFalse(session.audioSupported)
        assertEquals(1, frames)
        watcher.cancelAndJoin()
    }

    @Test
    fun lostReferenceRequestsOneKeyFrameAndSkipsDependentPictures() = runTest {
        val watcher = launch { session.watch() }
        running(true)
        events.send(JsonHelper.jsonDecode("""{"data":{"screenMirrorVideoCodec":{"annexB":"AQI="}}}"""))
        yield()
        val input = okio.Buffer().writeInt(1).writeByte(0)
        input.writeInt(16).writeByte(2).writeByte(0x56).writeByte(4).writeInt(0).writeLong(0).writeByte(42)
        for (id in listOf(1, 2, 5, 6, 7)) {
            val flags = if (id == 1 || id == 7) 1 else 0
            input.writeInt(16).writeByte(1).writeByte(0x56).writeByte(flags).writeInt(id).writeLong(0).writeByte(id)
        }
        val frames = mutableListOf<Int>()
        assertFailsWith<CancellationException> {
            session.receive(pipe(input), VideoDecoder { bytes, size -> frames += bytes[size - 1].toInt(); true }) {}
        }
        assertFalse(session.sound)
        session.toggleSound()
        assertTrue(session.sound)
        assertFalse("requestScreenMirrorAudio" in calls)
        watcher.cancelAndJoin()
        assertEquals(listOf(1, 2, 7), frames)
        assertEquals(2, calls.count { it == "requestScreenMirrorKeyFrame" })
    }

    @Test
    fun controlQueueCoalescesBurstMovesAndBatchesTouchesPreservingOrder() {
        val queue = MirrorControlQueue(maxPending = 8)
        assertTrue(queue.offer(touchFrame(0, 3, 0.1f, 0.2f)))
        for (step in 1..200) {
            assertTrue(queue.offer(touchFrame(1, 3, step / 200f, 0.5f)))
        }
        assertTrue(queue.offer(touchFrame(2, 3, 1f, 0.5f)))
        val nav = """{"type":"screenMirrorControl","input":{"action":"BACK"}}""".encodeToByteArray()
        assertTrue(queue.offer(nav))
        assertTrue(queue.offer(touchFrame(0, 4, 0.25f, 0.75f)))

        val firstBatch = checkNotNull(queue.pollBatch())
        assertEquals(0x54, firstBatch[0].toInt())
        assertEquals(3, firstBatch[1].toInt())
        assertEquals(4 + 3 * 8, firstBatch.size)
        // Record 0: DOWN (0), Record 1: coalesced final MOVE (1, x=1.0 -> 0xFFFF), Record 2: UP (2)
        assertEquals(0, firstBatch[4].toInt())
        assertEquals(1, firstBatch[12].toInt())
        assertEquals(-1, firstBatch[14].toInt())
        assertEquals(-1, firstBatch[15].toInt())
        assertEquals(2, firstBatch[20].toInt())

        assertContentEquals(nav, checkNotNull(queue.pollBatch()))
        assertContentEquals(touchFrame(0, 4, 0.25f, 0.75f), checkNotNull(queue.pollBatch()))
        assertNull(queue.pollBatch())
    }

    @Test
    fun controlQueueKeepsOnlyTheNewestPlaceOfEachFinger() {
        val queue = MirrorControlQueue()
        for (finger in 0..1) assertTrue(queue.offer(touchFrame(0, finger, 0f, 0f)))
        for (step in 1..100) for (finger in 0..1) assertTrue(queue.offer(touchFrame(1, finger, step / 100f, finger.toFloat())))
        assertTrue(queue.offer(touchFrame(2, 0, 1f, 0f)))
        assertTrue(queue.offer(touchFrame(1, 1, .5f, 1f)))
        val batch = checkNotNull(queue.pollBatch())
        assertNull(queue.pollBatch())
        val records = batch.drop(4).chunked(8).map { it[0].toInt() to it[1].toInt() }
        // A move after a finger went up is not put before it.
        assertEquals(listOf(0 to 0, 0 to 1, 1 to 0, 1 to 1, 2 to 0, 1 to 1), records)
    }

    @Test
    fun movesArePacedButAFingerThatGoesUpIsNot() = runTest {
        val clock = testScheduler.timeSource
        val start = clock.markNow()
        val queue = MirrorControlQueue(clock = clock)
        queue.offer(touchFrame(1, 0, .1f, 0f))
        queue.nextBatch()
        assertEquals(0, start.elapsedNow().inWholeMilliseconds)
        queue.offer(touchFrame(1, 0, .2f, 0f))
        launch { delay(5); queue.offer(touchFrame(1, 0, .3f, 0f)) }
        assertContentEquals(touchFrame(1, 0, .3f, 0f), queue.nextBatch())
        assertEquals(16, start.elapsedNow().inWholeMilliseconds)
        queue.offer(touchFrame(1, 0, .4f, 0f))
        launch { delay(5); queue.offer(touchFrame(2, 0, .4f, 0f)) }
        assertEquals(2, queue.nextBatch()[1].toInt())
        assertEquals(21, start.elapsedNow().inWholeMilliseconds)
    }

    @Test
    fun inBandConfigKeyFrameDecodesImmediatelyAndHandlesResizeWithoutExtraKeyFrameRequest() = runTest {
        val watcher = launch { session.watch() }
        running(true)
        val config1 = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte())
        val config2 = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F, 0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val idr1 = byteArrayOf(0, 0, 0, 1, 0x65, 11)
        val p1 = byteArrayOf(0, 0, 0, 1, 0x41, 12)
        val idr2 = byteArrayOf(0, 0, 0, 1, 0x65, 21)
        val p2 = byteArrayOf(0, 0, 0, 1, 0x41, 22)

        fun okio.Buffer.writeVideo(flags: Int, id: Int, payload: ByteArray): okio.Buffer {
            writeInt(1 + 14 + payload.size).writeByte(1).writeByte(0x56).writeByte(flags).writeInt(id).writeLong(id * 33_000L)
            write(payload)
            return this
        }

        val input = okio.Buffer().writeInt(1).writeByte(0)
            .writeVideo(0x03, 0, config1 + idr1)
            .writeVideo(0x00, 1, p1)
            .writeVideo(0x03, 2, config2 + idr2)
            .writeVideo(0x00, 3, p2)

        val decoded = mutableListOf<Int>()
        var framesRead = 0
        val config1B64 = kotlin.io.encoding.Base64.encode(config1)
        val config2B64 = kotlin.io.encoding.Base64.encode(config2)
        assertFailsWith<CancellationException> {
            session.receive(pipe(input) {
                when (framesRead++) {
                    3 -> events.trySend(JsonHelper.jsonDecode("""{"data":{"screenMirrorVideoCodec":{"annexB":"$config1B64"}}}"""))
                    7 -> events.trySend(JsonHelper.jsonDecode("""{"data":{"screenMirrorVideoCodec":{"annexB":"$config2B64"}}}"""))
                }
                testScheduler.runCurrent()
            }, VideoDecoder { bytes, size ->
                decoded += bytes[size - 1].toInt()
                true
            }) {}
        }
        watcher.cancelAndJoin()
        assertEquals(listOf(11, 12, 21, 22), decoded)
        // Only the initial join announces the viewer once; the mid-stream resize needed zero extra keyframe round-trips.
        assertEquals(1, calls.count { it == "requestScreenMirrorKeyFrame" })
    }
}
