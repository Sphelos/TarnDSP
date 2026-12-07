package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceScreen
import androidx.preference.PreferenceViewHolder
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.transition.MaterialSharedAxis
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.SettingsInfoHelper
import me.timschneeberger.rootlessjamesdsp.utils.SurfaceTextureEngine
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject

abstract class SettingsBaseFragment : PreferenceFragmentCompat() {
    protected val app
        get() = activity?.application as? MainApplication?

    protected val prefsApp: Preferences.App by inject()

    private val texturePrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == getString(R.string.key_appearance_bg_texture) ||
            key == getString(R.string.key_appearance_bg_texture_intensity)
        ) {
            view?.let { SurfaceTextureEngine.applyToView(it, prefsApp) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        exitTransition = MaterialSharedAxis(MaterialSharedAxis.X, true)
        reenterTransition = MaterialSharedAxis(MaterialSharedAxis.X, false)
        enterTransition = MaterialSharedAxis(MaterialSharedAxis.X, true)
        returnTransition = MaterialSharedAxis(MaterialSharedAxis.X, false)
        prefsApp.registerOnSharedPreferenceChangeListener(texturePrefListener)
        super.onCreate(savedInstanceState)
    }

    override fun onDestroy() {
        prefsApp.unregisterOnSharedPreferenceChangeListener(texturePrefListener)
        super.onDestroy()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return super.onCreateView(inflater, container, savedInstanceState).apply {
            SurfaceTextureEngine.applyToView(this, prefsApp)
        }
    }

    override fun onCreateRecyclerView(
        inflater: LayoutInflater,
        parent: ViewGroup,
        savedInstanceState: Bundle?
    ): RecyclerView {
        return super.onCreateRecyclerView(inflater, parent, savedInstanceState).apply {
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
            val pref = getItem(position) ?: return
            val root = holder.itemView as? ViewGroup ?: return
            // Prevent long titles from clipping with "..." in wide monospace typography
            (root.findViewById<View>(android.R.id.title) as? android.widget.TextView)?.let { tv ->
                tv.isSingleLine = false
                tv.maxLines = 2
            }
            val infoEntry = SettingsInfoHelper.getInfoForKey(root.context, pref.key)

            val existing = root.findViewWithTag<ImageButton>(TAG_INFO_BUTTON)
            if (infoEntry == null) {
                existing?.visibility = View.GONE
                return
            }

            val btn = existing ?: createInfoButton(root).also { created ->
                attachInfoButton(root, created)
            }
            btn.visibility = View.VISIBLE
            btn.contentDescription = root.context.getString(R.string.info_button_cd, pref.title ?: "")
            btn.setOnClickListener {
                SettingsInfoHelper.showDialog(root.context, infoEntry)
            }
        }

        private fun createInfoButton(parent: ViewGroup): ImageButton {
            val ctx = parent.context
            val rippleRes = TypedValue().also {
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, it, true)
            }.resourceId
            val tintColor = ctx.resolveColorAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant)
            return ImageButton(ctx).apply {
                tag = TAG_INFO_BUTTON
                setImageResource(R.drawable.ic_info_outline_18dp)
                imageTintList = ColorStateList.valueOf(tintColor)
                alpha = 0.72f
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setBackgroundResource(rippleRes)
                isFocusable = false
                isClickable = true
                setPadding(6.dpToPx, 6.dpToPx, 6.dpToPx, 6.dpToPx)
                layoutParams = LinearLayout.LayoutParams(34.dpToPx, 34.dpToPx).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    marginEnd = 4.dpToPx
                }
            }
        }

        private fun attachInfoButton(root: ViewGroup, button: ImageButton) {
            val widgetFrame = root.findViewById<View>(android.R.id.widget_frame)
            if (root is LinearLayout && root.orientation == LinearLayout.HORIZONTAL && widgetFrame != null) {
                val idx = root.indexOfChild(widgetFrame)
                if (idx >= 0) {
                    root.addView(button, idx)
                    return
                }
            }
            // Fallback for vertical layouts like MaterialSeekbarPreference: place next to title row if possible
            val titleView = root.findViewById<View>(android.R.id.title)
            val titleParent = titleView?.parent as? ViewGroup
            if (titleParent is LinearLayout && titleParent.orientation == LinearLayout.HORIZONTAL) {
                titleParent.addView(button)
                return
            }
            // Otherwise append to widget_frame or root
            (widgetFrame as? ViewGroup)?.let { wf ->
                wf.visibility = View.VISIBLE
                wf.addView(button, 0)
                return
            }
            root.addView(button)
        }

        companion object {
            private const val TAG_INFO_BUTTON = "turbo_pref_info_btn"
        }
    }
}
