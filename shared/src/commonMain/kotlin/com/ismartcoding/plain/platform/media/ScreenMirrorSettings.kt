package com.ismartcoding.plain.platform.media

import com.ismartcoding.plain.lib.screenmirror.ScreenMirrorProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal expect fun readScreenMirrorFps(): Int

internal expect fun writeScreenMirrorFps(fps: Int)

internal expect fun readScreenMirrorFlag(key: String): Boolean

internal expect fun writeScreenMirrorFlag(key: String, value: Boolean)

/** This phone's own limit for screen sharing. 0 means automatic. */
object ScreenMirrorSettings {
    private val state by lazy { MutableStateFlow(ScreenMirrorProfile.normalizeFps(readScreenMirrorFps())) }

    val fps: StateFlow<Int> get() = state

    fun setFps(value: Int) {
        val next = ScreenMirrorProfile.normalizeFps(value)
        writeScreenMirrorFps(next)
        state.value = next
    }

    private const val SUPER_SAVER = "super_saver"
    private const val FOLLOW_MOTION = "follow_motion"

    private const val SCREEN_OFF = "screen_off"
    private const val ULTRA = "ultra"
    private const val DIM = "dim"
    private const val DIM_CHOSEN = "dim_chosen"

    private val screenOffState by lazy { MutableStateFlow(readScreenMirrorFlag(SCREEN_OFF)) }
    private val superSaverState by lazy { MutableStateFlow(readScreenMirrorFlag(SUPER_SAVER)) }
    private val followMotionState by lazy { MutableStateFlow(readScreenMirrorFlag(FOLLOW_MOTION)) }
    private val ultraState by lazy { MutableStateFlow(readScreenMirrorFlag(ULTRA)) }
    private val dimState by lazy { MutableStateFlow(if (readScreenMirrorFlag(DIM_CHOSEN)) readScreenMirrorFlag(DIM) else null) }

    val superSaver: StateFlow<Boolean> get() = superSaverState
    val followMotion: StateFlow<Boolean> get() = followMotionState

    /** Switch the panel off while sharing (Android with Shizuku). */
    val screenOff: StateFlow<Boolean> get() = screenOffState

    /** Few frames, and no animations on this phone while sharing (those need Shizuku). */
    val ultra: StateFlow<Boolean> get() = ultraState

    /** While viewing another phone: this one's own screen dimmed. Null until chosen, then Data Saver dims it. */
    val dim: StateFlow<Boolean?> get() = dimState

    fun setUltra(value: Boolean) {
        writeScreenMirrorFlag(ULTRA, value)
        ultraState.value = value
    }

    fun setDim(value: Boolean) {
        writeScreenMirrorFlag(DIM, value)
        writeScreenMirrorFlag(DIM_CHOSEN, true)
        dimState.value = value
    }

    fun setScreenOff(value: Boolean) {
        writeScreenMirrorFlag(SCREEN_OFF, value)
        screenOffState.value = value
    }

    fun setSuperSaver(value: Boolean) {
        writeScreenMirrorFlag(SUPER_SAVER, value)
        superSaverState.value = value
    }

    fun setFollowMotion(value: Boolean) {
        writeScreenMirrorFlag(FOLLOW_MOTION, value)
        followMotionState.value = value
    }
}
