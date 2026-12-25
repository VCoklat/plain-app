package com.ismartcoding.plain.platform.media

import platform.Foundation.NSUserDefaults

internal actual fun readScreenMirrorFps(): Int = NSUserDefaults.standardUserDefaults.integerForKey("screen_mirror_fps").toInt()

internal actual fun writeScreenMirrorFps(fps: Int) {
    NSUserDefaults.standardUserDefaults.setInteger(fps.toLong(), "screen_mirror_fps")
}

internal actual fun readScreenMirrorFlag(key: String): Boolean = NSUserDefaults.standardUserDefaults.boolForKey("screen_mirror_$key")

internal actual fun writeScreenMirrorFlag(key: String, value: Boolean) {
    NSUserDefaults.standardUserDefaults.setBool(value, "screen_mirror_$key")
}

internal actual fun readScreenMirrorWord(key: String): String =
    NSUserDefaults.standardUserDefaults.stringForKey("screen_mirror_$key").orEmpty()

internal actual fun writeScreenMirrorWord(key: String, value: String) {
    NSUserDefaults.standardUserDefaults.setObject(value, "screen_mirror_$key")
}
