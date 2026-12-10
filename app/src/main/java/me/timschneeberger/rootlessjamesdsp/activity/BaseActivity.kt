package me.timschneeberger.rootlessjamesdsp.activity

import android.app.ActivityManager
import android.content.SharedPreferences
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
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.delegates.ThemingDelegate
import me.timschneeberger.rootlessjamesdsp.delegates.ThemingDelegateImpl
import me.timschneeberger.rootlessjamesdsp.utils.SurfaceTextureEngine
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

    protected val app
        get() = application as MainApplication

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
            window.setBackgroundDrawable(SurfaceTextureEngine.createBackgroundDrawable(this, prefsApp))
        }
    }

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
                    v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                    WindowInsetsCompat.CONSUMED
                }
                ViewCompat.requestApplyInsets(content)
            }
        }
    }

    override fun onDestroy() {
        prefsApp.unregisterOnSharedPreferenceChangeListener(this)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()

        // Exclude from recents if enabled
        getSystemService<ActivityManager>()?.appTasks?.takeIf { it.isNotEmpty() }?.forEach {
            it.setExcludeFromRecents(prefsApp.get<Boolean>(R.string.key_exclude_app_from_recents))
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key == getString(R.string.key_appearance_pure_black) ||
            key == getString(R.string.key_appearance_app_theme) ||
            key == getString(R.string.key_appearance_mono_font) ||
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
                window.setBackgroundDrawable(SurfaceTextureEngine.createBackgroundDrawable(this, prefsApp))
                window.decorView.invalidate()
            }
        }
    }
}
