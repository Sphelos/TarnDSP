package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.os.Bundle
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.Constants

class SettingsMonitorFragment : SettingsBaseFragment() {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_monitor_preferences, rootKey)
    }

    companion object {
        fun newInstance(): SettingsMonitorFragment = SettingsMonitorFragment()
    }
}
