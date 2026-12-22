package com.ismartcoding.plain.platform.media

import com.ismartcoding.plain.lib.screenmirror.ScreenMirrorProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal expect fun readScreenMirrorFps(): Int

internal expect fun writeScreenMirrorFps(fps: Int)

/** This phone's own limit for screen sharing. 0 means automatic. */
object ScreenMirrorSettings {
    private val state by lazy { MutableStateFlow(ScreenMirrorProfile.normalizeFps(readScreenMirrorFps())) }

    val fps: StateFlow<Int> get() = state

    fun setFps(value: Int) {
        val next = ScreenMirrorProfile.normalizeFps(value)
        writeScreenMirrorFps(next)
        state.value = next
    }
}
