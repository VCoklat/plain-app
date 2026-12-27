package com.ismartcoding.plain.services

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.ismartcoding.plain.lib.logcat.LogCat
import com.ismartcoding.plain.platform.media.ScreenMirrorSettings
import com.ismartcoding.plain.rust.host.network.MdnsMulticastHost
import com.ismartcoding.plain.rust.native.RustNativeBindings

/**
 * Tells the core whether the app is on the screen. While it is not, paired devices are pinged every 5 minutes
 * instead of every 20 seconds, so the radio and a VPN can rest (scripts/hemat/pace.rs).
 */
object OnScreen : Application.ActivityLifecycleCallbacks {
    /** Long enough for a quick look at another app. */
    private const val LEAVE_AFTER_MS = 30_000L

    private val main = Handler(Looper.getMainLooper())
    private val leave = Runnable { tell(false) }
    private var started = 0

    /** What the core goes by until told otherwise. */
    private var told = true

    fun watch(app: Application) {
        app.registerActivityLifecycleCallbacks(this)
        // The process may have been started for a service alone, with nobody looking.
        main.postDelayed(leave, LEAVE_AFTER_MS)
    }

    private fun tell(on: Boolean) {
        if (on == told) return
        told = on
        RustNativeBindings.setOnScreen(on)
        try {
            MdnsMulticastHost.setResting(!on && ScreenMirrorSettings.restDiscovery.value)
        } catch (error: Exception) {
            LogCat.e("Multicast while off the screen", error)
        }
    }

    override fun onActivityStarted(activity: Activity) {
        started++
        main.removeCallbacks(leave)
        tell(true)
    }

    override fun onActivityStopped(activity: Activity) {
        started = (started - 1).coerceAtLeast(0)
        if (started == 0) main.postDelayed(leave, LEAVE_AFTER_MS)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
