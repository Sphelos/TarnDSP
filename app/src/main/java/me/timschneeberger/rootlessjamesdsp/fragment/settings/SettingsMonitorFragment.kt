package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.os.Bundle
import androidx.preference.Preference
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.isRootless

class SettingsMonitorFragment : SettingsBaseFragment() {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_monitor_preferences, rootKey)

        if (!isRootless()) {
            // Root/plugin mode has no live capture HUD or live shade monitor;
            // keep only the Quick preset strip and Pinned notification toggles.
            listOf(
                R.string.key_hud_enable,
                R.string.key_hud_show_meters,
                R.string.key_hud_show_format,
                R.string.key_hud_show_drops,
                R.string.key_hud_show_bypass_btn,
                R.string.key_notif_live_monitor,
                R.string.key_notif_show_meters,
                R.string.key_notif_show_format,
                R.string.key_notif_show_active_app,
                R.string.key_notif_show_bypass_action,
            ).forEach { keyRes ->
                findPreference<Preference>(getString(keyRes))?.isVisible = false
            }
        }
    }

    companion object {
        fun newInstance(): SettingsMonitorFragment = SettingsMonitorFragment()
    }
}
