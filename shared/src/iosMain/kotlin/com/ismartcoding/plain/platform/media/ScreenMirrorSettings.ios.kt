package com.ismartcoding.plain.platform.media

import platform.Foundation.NSUserDefaults

internal actual fun readScreenMirrorFps(): Int = NSUserDefaults.standardUserDefaults.integerForKey("screen_mirror_fps").toInt()

internal actual fun writeScreenMirrorFps(fps: Int) {
    NSUserDefaults.standardUserDefaults.setInteger(fps.toLong(), "screen_mirror_fps")
}
