package com.ismartcoding.plain.services.screenmirror

import android.content.Context
import android.provider.Settings

/**
 * Android's three animation speeds (Developer options). Every animation is video to capture, encode, send and
 * draw again on the other phone, so Ultra Saver switches them off for as long as the screen is shared.
 */
internal object AnimationScales {
    private const val KEPT = "animation_scales"
    val NAMES = listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")

    /**
     * Switches them off, or back to what they were. An app may read but not change them, so [put] does that
     * in Shizuku's service; it returns false if it could not. What they were is on disk before anything
     * changes: if this app is killed while sharing, the next share puts them back.
     */
    fun apply(context: Context, off: Boolean, put: (List<String>) -> Boolean) {
        val prefs = context.getSharedPreferences("screen_mirror", Context.MODE_PRIVATE)
        val kept = prefs.getString(KEPT, null)
        if (off) {
            if (kept == null) {
                val now = NAMES.map { Settings.Global.getFloat(context.contentResolver, it, 1f).toString() }
                prefs.edit().putString(KEPT, now.joinToString(",")).commit()
            }
            if (!put(NAMES.map { "0" }) && kept == null) prefs.edit().remove(KEPT).apply()
        } else if (kept != null && put(kept.split(","))) {
            prefs.edit().remove(KEPT).apply()
        }
    }
}
