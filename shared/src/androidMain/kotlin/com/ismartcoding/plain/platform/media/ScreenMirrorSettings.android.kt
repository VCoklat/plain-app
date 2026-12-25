package com.ismartcoding.plain.platform.media

import android.content.Context
import com.ismartcoding.plain.appContext

private fun preferences() = appContext.getSharedPreferences("screen_mirror", Context.MODE_PRIVATE)

internal actual fun readScreenMirrorFps(): Int = preferences().getInt("fps", 0)

internal actual fun writeScreenMirrorFps(fps: Int) {
    preferences().edit().putInt("fps", fps).apply()
}

internal actual fun readScreenMirrorFlag(key: String): Boolean = preferences().getBoolean(key, false)

internal actual fun writeScreenMirrorFlag(key: String, value: Boolean) {
    preferences().edit().putBoolean(key, value).apply()
}

internal actual fun readScreenMirrorWord(key: String): String = preferences().getString(key, null).orEmpty()

internal actual fun writeScreenMirrorWord(key: String, value: String) {
    preferences().edit().putString(key, value).apply()
}
