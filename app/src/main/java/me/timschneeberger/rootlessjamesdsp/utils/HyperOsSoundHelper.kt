package me.timschneeberger.rootlessjamesdsp.utils

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import timber.log.Timber

/**
 * Detects Xiaomi HyperOS / MIUI MiSound (`com.miui.misound/.HeadsetSettingsActivity`)
 * and opens it safely in one tap so listeners can disable Dolby Atmos / MiSound effects
 * that may fight TarnDSP.
 */
object HyperOsSoundHelper {
    const val MISOUND_PACKAGE = "com.miui.misound"
    const val MISOUND_ACTIVITY = "com.miui.misound.HeadsetSettingsActivity"

    fun createMiSoundIntent(): Intent = Intent().apply {
        component = ComponentName(MISOUND_PACKAGE, MISOUND_ACTIVITY)
    }

    fun isMiSoundAvailable(context: Context): Boolean {
        return try {
            val pm = context.packageManager
            val intent = createMiSoundIntent()
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, 0)
            }
            resolved != null
        } catch (ex: Throwable) {
            Timber.d(ex, "HyperOsSoundHelper: MiSound check failed")
            false
        }
    }

    fun openMiSoundSettings(context: Context) {
        val miSoundIntent = createMiSoundIntent().apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(miSoundIntent)
            return
        } catch (ex: ActivityNotFoundException) {
            Timber.w(ex, "HyperOsSoundHelper: MiSound activity not found, falling back to Sound settings")
        } catch (ex: SecurityException) {
            Timber.w(ex, "HyperOsSoundHelper: MiSound launch blocked, falling back to Sound settings")
        }

        val fallback = Intent(Settings.ACTION_SOUND_SETTINGS).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(fallback)
        } catch (ex: Throwable) {
            Timber.w(ex, "HyperOsSoundHelper: Sound settings fallback failed")
            context.toast(R.string.no_activity_found)
        }
    }
}
