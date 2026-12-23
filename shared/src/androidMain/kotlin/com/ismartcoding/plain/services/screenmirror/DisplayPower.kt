package com.ismartcoding.plain.services.screenmirror

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder

/**
 * Powers the physical panel off while the system stays awake, so the screen can still be captured.
 * Only works in a shell process (the Shizuku user service). Same hidden calls as scrcpy.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
internal object DisplayPower {
    private const val OFF = 0
    private const val NORMAL = 2

    fun set(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 35) {
            val command = arrayOf("cmd", "display", if (on) "power-on" else "power-off", "0")
            check(Runtime.getRuntime().exec(command).waitFor() == 0) { "cmd display failed" }
            return
        }
        val surfaceControl = Class.forName("android.view.SurfaceControl")
        val setPowerMode = surfaceControl.getMethod("setDisplayPowerMode", IBinder::class.java, Int::class.javaPrimitiveType)
        val mode = if (on) NORMAL else OFF
        for (token in displayTokens(surfaceControl)) setPowerMode.invoke(null, token, mode)
    }

    private fun displayTokens(surfaceControl: Class<*>): List<IBinder> = when {
        Build.VERSION.SDK_INT >= 34 -> {
            val control = displayControl()
            val ids = control.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
            val token = control.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
            ids.map { token.invoke(null, it) as IBinder }
        }
        Build.VERSION.SDK_INT >= 29 -> listOf(surfaceControl.getMethod("getInternalDisplayToken").invoke(null) as IBinder)
        else -> listOf(surfaceControl.getMethod("getBuiltInDisplay", Int::class.javaPrimitiveType).invoke(null, 0) as IBinder)
    }

    /** Android 14 moved the display tokens into services.jar. */
    private fun displayControl(): Class<*> {
        val factory = Class.forName("com.android.internal.os.ClassLoaderFactory")
        val create = factory.getDeclaredMethod(
            "createClassLoader", String::class.java, String::class.java, String::class.java,
            ClassLoader::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java,
        )
        val loader = create.invoke(
            null, System.getenv("SYSTEMSERVERCLASSPATH"), null, null,
            ClassLoader.getSystemClassLoader(), 0, true, null,
        ) as ClassLoader
        val control = loader.loadClass("com.android.server.display.DisplayControl")
        val loadLibrary = Runtime::class.java.getDeclaredMethod("loadLibrary0", Class::class.java, String::class.java)
        loadLibrary.isAccessible = true
        loadLibrary.invoke(Runtime.getRuntime(), control, "android_servers")
        return control
    }
}
