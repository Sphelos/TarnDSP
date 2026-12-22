package me.timschneeberger.rootlessjamesdsp.adapter

import android.annotation.SuppressLint
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceViewHolder
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.SettingsInfoHelper
import java.util.WeakHashMap

@SuppressLint("RestrictedApi")
class RoundedRipplePreferenceGroupAdapter(preferenceGroup: PreferenceGroup) : PreferenceGroupAdapter(preferenceGroup) {
    private val rippleViews = WeakHashMap<View, Drawable>()

    override fun onBindViewHolder(
        holder: PreferenceViewHolder,
        position: Int
    ) {
        super.onBindViewHolder(holder, position)
        val preference = getItem(position) ?: return

        if (preference !is PreferenceGroup) {
            val applied = rippleViews[holder.itemView]
            if (applied == null || holder.itemView.background !== applied) {
                val drawable = ContextCompat.getDrawable(
                    preference.context,
                    R.drawable.ripple_rounded
                )
                holder.itemView.background = drawable
                if (drawable != null) {
                    rippleViews[holder.itemView] = drawable
                }
            }
        }
        SettingsInfoHelper.bindInfoButton(holder.itemView, preference)
    }
}
