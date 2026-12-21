package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceScreen
import androidx.preference.PreferenceViewHolder
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.transition.MaterialSharedAxis
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.utils.SettingsInfoHelper
import me.timschneeberger.rootlessjamesdsp.utils.UiMotion
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject

abstract class SettingsBaseFragment : PreferenceFragmentCompat() {
    protected val app
        get() = activity?.application as? MainApplication?

    protected val prefsApp: Preferences.App by inject()

    override fun onCreate(savedInstanceState: Bundle?) {
        // Prevent transparent settings lists from overlapping on top of each other during navigation
        allowEnterTransitionOverlap = false
        allowReturnTransitionOverlap = false
        exitTransition = MaterialSharedAxis(MaterialSharedAxis.X, true).apply {
            duration = 110L
            interpolator = UiMotion.EASE_OUT
        }
        reenterTransition = MaterialSharedAxis(MaterialSharedAxis.X, false).apply {
            duration = 170L
            interpolator = UiMotion.EASE_OUT
        }
        enterTransition = MaterialSharedAxis(MaterialSharedAxis.X, true).apply {
            duration = 170L
            interpolator = UiMotion.EASE_OUT
        }
        returnTransition = MaterialSharedAxis(MaterialSharedAxis.X, false).apply {
            duration = 110L
            interpolator = UiMotion.EASE_OUT
        }
        super.onCreate(savedInstanceState)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return super.onCreateView(inflater, container, savedInstanceState).apply {
            // Keep fragment transparent so the stationary full-bleed window background shines through
            background = null
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Remove thin horizontal hairline dividers so symmetrical background textures flow unbroken
        setDivider(null)
        setDividerHeight(0)
    }

    override fun onCreateRecyclerView(
        inflater: LayoutInflater,
        parent: ViewGroup,
        savedInstanceState: Bundle?
    ): RecyclerView {
        return super.onCreateRecyclerView(inflater, parent, savedInstanceState).apply {
            background = null
            clipToPadding = false
            setPadding(paddingLeft, 4.dpToPx, paddingRight, 24.dpToPx)
        }
    }

    @SuppressLint("RestrictedApi")
    override fun onCreateAdapter(preferenceScreen: PreferenceScreen): RecyclerView.Adapter<*> {
        return InfoPreferenceGroupAdapter(preferenceScreen)
    }

    @SuppressLint("RestrictedApi")
    private class InfoPreferenceGroupAdapter(
        preferenceScreen: PreferenceScreen,
    ) : PreferenceGroupAdapter(preferenceScreen) {

        override fun onBindViewHolder(holder: PreferenceViewHolder, position: Int) {
            super.onBindViewHolder(holder, position)
            holder.isDividerAllowedAbove = false
            holder.isDividerAllowedBelow = false
            val pref = getItem(position) ?: return
            SettingsInfoHelper.bindInfoButton(holder.itemView, pref)
        }
    }
}
