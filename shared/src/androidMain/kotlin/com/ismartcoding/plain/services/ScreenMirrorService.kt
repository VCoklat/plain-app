package com.ismartcoding.plain.services

import com.ismartcoding.plain.features.screenmirror.ScreenMirrorMode
import com.ismartcoding.plain.platform.media.ScreenMirrorSettings
import com.ismartcoding.plain.rust.native.RustHostReports
import com.ismartcoding.plain.lib.JsonHelper
import com.ismartcoding.plain.models.ScreenMirrorState
import com.ismartcoding.plain.lib.coIO
import com.ismartcoding.plain.ui.i18n.LocaleHelper
import com.ismartcoding.plain.i18n.*
import android.annotation.SuppressLint
import android.content.res.Configuration
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import android.media.projection.MediaProjection
import com.ismartcoding.plain.lib.extensions.parcelable
import com.ismartcoding.plain.lib.logcat.LogCat
import com.ismartcoding.plain.app.AppIntents
import com.ismartcoding.plain.ui.platform.notifications.NotificationHelper
import com.ismartcoding.plain.mediaProjectionManager
import com.ismartcoding.plain.services.screenmirror.AnimationScales
import com.ismartcoding.plain.services.screenmirror.ScreenMirrorOrientationState
import com.ismartcoding.plain.services.screenmirror.ShizukuMirrorConnection
import com.ismartcoding.plain.services.screenmirror.ScreenMirrorPipeline
import com.ismartcoding.plain.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun reportMirrorRunning(running: Boolean) {
    coIO { RustHostReports.screenMirrorState(JsonHelper.jsonEncode(ScreenMirrorState(running))) }
}

class ScreenMirrorService : LifecycleService() {

    private lateinit var orientationState: ScreenMirrorOrientationState
    private var notificationId: Int = 0

    internal val shizukuInput = ShizukuMirrorConnection()
    @Volatile internal var useAccessibility = false

    private var pipeline: ScreenMirrorPipeline? = null

    /** Held while the panel is off: a sleeping phone would stop the capture. */
    private var screenOffLock: PowerManager.WakeLock? = null

    @Volatile
    private var running = false

    @SuppressLint("InlinedApi")
    override fun onCreate() {
        super.onCreate()
        instance = this
        NotificationHelper.ensureDefaultChannel()
        orientationState =
            ScreenMirrorOrientationState(currentConfigurationIsPortrait()) { isPortrait ->
                LogCat.d("screen mirror: configuration changed (portrait=$isPortrait)")
                PlainAccessibilityService.invalidateScreenSizeCache()
                pipeline?.onOrientationChanged()
            }
        lifecycleScope.launch { ScreenMirrorSettings.fps.collect { pipeline?.setFps(it) } }
        lifecycleScope.launch { ScreenMirrorSettings.superSaver.collect { pipeline?.setSuperSaver(it) } }
        lifecycleScope.launch { ScreenMirrorSettings.followMotion.collect { pipeline?.setFollowMotion(it) } }
        lifecycleScope.launch {
            ScreenMirrorSettings.ultra.collect {
                pipeline?.setUltra(it)
                if (shizukuInput.connected) applyAnimations(off = calm)
            }
        }
        shizukuInput.onConnected = {
            applyScreenOff(ScreenMirrorSettings.screenOff.value)
            applyAnimations(off = calm)
        }
        lifecycleScope.launch { ScreenMirrorSettings.screenOff.collect { applyScreenOff(it) } }
        lifecycleScope.launch {
            try {
                Prefs.screenMirrorQuality.collect {
                    pipeline?.setQuality(it)
                    if (shizukuInput.connected) applyAnimations(off = calm)
                }
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (error: Exception) {
                LogCat.e("screen mirror: pipeline quality change failed: ${error.message}", error)
                stop()
            }
        }
    }

    /** Ultra Saver, by this phone's own choice or the viewer's. */
    private val calm: Boolean
        get() = ScreenMirrorSettings.ultra.value || Prefs.screenMirrorQuality.value.mode == ScreenMirrorMode.ULTRA

    private fun applyScreenOff(off: Boolean) {
        val applied = shizukuInput.setScreenOff(off)
        if (off && applied) keepAwake() else releaseAwake()
    }

    private fun applyAnimations(off: Boolean) = AnimationScales.apply(this, off, shizukuInput::setAnimationScales)

    @Suppress("DEPRECATION")
    private fun keepAwake() {
        if (screenOffLock != null) return
        screenOffLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "plain:mirror_screen_off")
            .apply { acquire() }
    }

    private fun releaseAwake() {
        screenOffLock?.let { if (it.isHeld) it.release() }
        screenOffLock = null
    }

    private fun currentConfigurationIsPortrait(): Boolean {
        return when (resources.configuration.orientation) {
            Configuration.ORIENTATION_PORTRAIT -> true
            Configuration.ORIENTATION_LANDSCAPE -> false
            else -> resources.displayMetrics.widthPixels <= resources.displayMetrics.heightPixels
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        orientationState.onConfigurationChanged(newConfig.orientation)
    }

    @SuppressLint("WrongConstant")
    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        super.onStartCommand(intent, flags, startId)

        val resultCode = intent?.getIntExtra("code", -1) ?: -1
        val resultData: Intent? = intent?.parcelable("data")

        if (notificationId == 0) {
            notificationId = NotificationHelper.generateId()
        }
        val notification =
            NotificationHelper.createServiceNotification(
                this,
                title = LocaleHelper.getString(Res.string.screen_mirror_service_is_running),
                stopAction = AppIntents.ACTION_STOP_SCREEN_MIRROR,
            )

        // On AOSP/Pixel: the consent dialog already sets the project_media AppOp, so
        // startForeground succeeds immediately and we call getMediaProjection() after.
        // On Android 16 OEM devices (Honor/Oppo/Samsung/Xiaomi): the consent dialog does NOT set
        // the AppOp, so startForeground throws SecurityException. We recover by calling
        // getMediaProjection() first (which sets the AppOp) and then retrying startForeground.
        var mMediaProjection: MediaProjection? = null
        try {
            ServiceCompat.startForeground(this, notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (se: SecurityException) {
            LogCat.e("screen mirror: startForeground failed (OEM AppOp fix): ${se.message}")
            if (resultCode == -1 && resultData != null) {
                mMediaProjection = runCatching { mediaProjectionManager.getMediaProjection(resultCode, resultData) }.getOrNull()
            }
            if (mMediaProjection == null) { stop(); return START_NOT_STICKY }
            try {
                ServiceCompat.startForeground(this, notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } catch (se2: SecurityException) {
                LogCat.e("screen mirror: startForeground still failed after AppOp fix: ${se2.message}")
                stop()
                return START_NOT_STICKY
            }
        }

        // AOSP/Pixel path: getMediaProjection must be called AFTER startForeground so the system
        // can bind it to the running FGS (making it the "current" projection for createVirtualDisplay).
        if (mMediaProjection == null && resultCode == -1 && resultData != null) {
            mMediaProjection = runCatching { mediaProjectionManager.getMediaProjection(resultCode, resultData) }.getOrElse {
                LogCat.e("screen mirror: getMediaProjection failed: ${it.message}")
                null
            }
        }

        if (mMediaProjection == null) {
            LogCat.e("MediaProjection is null — permission was denied or revoked by OS")
            stop()
            return START_NOT_STICKY
        }

        running = true

        val p = ScreenMirrorPipeline(
            context = this,
            projection = mMediaProjection,
            quality = Prefs.screenMirrorQuality.value,
            getIsPortrait = { orientationState.isPortrait },
            manualFps = ScreenMirrorSettings.fps.value,
            superSaver = ScreenMirrorSettings.superSaver.value,
            followMotion = ScreenMirrorSettings.followMotion.value,
            ultra = ScreenMirrorSettings.ultra.value,
        )
        pipeline = p
        try {
            p.start()
        } catch (e: Exception) {
            LogCat.e("screen mirror: pipeline start failed: ${e.message}", e)
            stop()
            return START_NOT_STICKY
        }
        reportMirrorRunning(true)
        if (com.ismartcoding.plain.platform.system.ShizukuHelper.isGranted()) {
            shizukuInput.connect()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        shizukuInput.setScreenOff(false)
        releaseAwake()
        applyAnimations(off = false)
        try {
            shizukuInput.close()
        } catch (error: RuntimeException) {
            LogCat.e("Could not detach the Shizuku input service", error)
        }
        pipeline?.stop()
        pipeline = null
        instance = null
    }

    fun isRunning(): Boolean = running

    fun getPipeline(): ScreenMirrorPipeline? = pipeline

    fun stop() {
        if (!running) return
        running = false
        reportMirrorRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        @Volatile
        var instance: ScreenMirrorService? = null
    }
}
