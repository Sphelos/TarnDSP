package me.timschneeberger.rootlessjamesdsp.activity

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.SharedPreferences
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.getSystemService
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.delegates.ThemingDelegate
import me.timschneeberger.rootlessjamesdsp.delegates.ThemingDelegateImpl
import me.timschneeberger.rootlessjamesdsp.utils.SurfaceTextureEngine
import me.timschneeberger.rootlessjamesdsp.utils.UiLabBridge
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import org.koin.core.component.KoinComponent

abstract class BaseActivity :
    AppCompatActivity(),
    SharedPreferences.OnSharedPreferenceChangeListener,
    KoinComponent,
    ThemingDelegate by ThemingDelegateImpl() {

    /* Preferences */
    protected val prefsApp: Preferences.App by inject()
    protected val prefsVar: Preferences.Var by inject()

    protected open val disableAppTheme = false
    protected open val applyDeadSpaceTexture = true
    protected open val edgeToEdgeTopBar = false

    protected val app
        get() = application as MainApplication

    private var uiLabReceiver: BroadcastReceiver? = null
    private var backdropJob: Job? = null
    private var lastExcludeFromRecents: Boolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        if (!disableAppTheme) {
            applyAppTheme(this)
        }
        prefsApp.registerOnSharedPreferenceChangeListener(this)
        super.onCreate(savedInstanceState)
        if (!disableAppTheme && applyDeadSpaceTexture) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            applyWindowBackdrop(invalidateDecor = false)
        }
    }

    private fun applyWindowBackdrop(invalidateDecor: Boolean) {
        backdropJob?.cancel()
        backdropJob = null

        val spec = SurfaceTextureEngine.resolveBackgroundSpec(this, prefsApp)
        val cached = SurfaceTextureEngine.getCachedDrawable(spec)
        if (cached != null) {
            window.setBackgroundDrawable(cached)
            if (invalidateDecor) {
                window.decorView.invalidate()
                onWindowBackdropReady()
            } else {
                window.decorView.post {
                    if (!isFinishing && !isDestroyed) {
                        onWindowBackdropReady()
                    }
                }
            }
            return
        }

        // Paint solid theme background immediately on frame 1 (zero jank), then swap in tile
        window.setBackgroundDrawable(ColorDrawable(spec.bgColor))
        if (invalidateDecor) {
            window.decorView.invalidate()
        }
        backdropJob = lifecycleScope.launch {
            val drawable = SurfaceTextureEngine.generateDrawableAsync(spec)
            if (!isFinishing && !isDestroyed) {
                window.setBackgroundDrawable(drawable)
                if (invalidateDecor) {
                    window.decorView.invalidate()
                }
                onWindowBackdropReady()
            }
        }
    }

    protected open fun onWindowBackdropReady() {}

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        if (!disableAppTheme && applyDeadSpaceTexture) {
            val content = findViewById<View>(android.R.id.content)
            if (content != null) {
                ViewCompat.setOnApplyWindowInsetsListener(content) { v, windowInsets ->
                    val bars = windowInsets.getInsets(
                        WindowInsetsCompat.Type.systemBars() or
                            WindowInsetsCompat.Type.displayCutout() or
                            WindowInsetsCompat.Type.ime()
                    )
                    v.setPadding(
                        bars.left,
                        if (edgeToEdgeTopBar) 0 else bars.top,
                        bars.right,
                        bars.bottom,
                    )
                    if (edgeToEdgeTopBar) {
                        onTopInsetChanged(bars.top)
                    }
                    WindowInsetsCompat.CONSUMED
                }
                ViewCompat.requestApplyInsets(content)
            }
        }
    }

    protected open fun onTopInsetChanged(topInsetPx: Int) {}

    override fun onStart() {
        super.onStart()
        uiLabReceiver = UiLabBridge.register(this, prefsApp)
    }

    override fun onStop() {
        uiLabReceiver?.let { UiLabBridge.unregister(this, it) }
        uiLabReceiver = null
        super.onStop()
    }

    override fun onDestroy() {
        backdropJob?.cancel()
        backdropJob = null
        prefsApp.unregisterOnSharedPreferenceChangeListener(this)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()

        // Exclude from recents if enabled (only invoke IPC when value changed or unapplied)
        val excludeFromRecents = prefsApp.get<Boolean>(R.string.key_exclude_app_from_recents)
        if (excludeFromRecents != lastExcludeFromRecents) {
            val tasks = getSystemService<ActivityManager>()?.appTasks
            if (!tasks.isNullOrEmpty()) {
                tasks.forEach { it.setExcludeFromRecents(excludeFromRecents) }
                lastExcludeFromRecents = excludeFromRecents
            }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key == getString(R.string.key_appearance_pure_black) ||
            key == getString(R.string.key_appearance_app_theme) ||
            key == getString(R.string.key_appearance_mono_font) ||
            key == getString(R.string.key_appearance_high_clarity) ||
            key == getString(R.string.key_custom_theme_accent) ||
            key == getString(R.string.key_custom_theme_secondary) ||
            key == getString(R.string.key_custom_theme_canvas)
        ) {
            if (!disableAppTheme) {
                ActivityCompat.recreate(this)
            }
        } else if (key == getString(R.string.key_appearance_bg_texture) ||
            key == getString(R.string.key_appearance_bg_texture_intensity) ||
            key == getString(R.string.key_appearance_bg_texture_seed)
        ) {
            if (!disableAppTheme && applyDeadSpaceTexture) {
                applyWindowBackdrop(invalidateDecor = true)
            }
        }
    }
}
