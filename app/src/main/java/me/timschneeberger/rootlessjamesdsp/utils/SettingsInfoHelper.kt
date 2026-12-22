package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.preference.Preference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.dpToPx
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.resolveColorAttribute

/**
 * Plain-English explanations shown when tapping the subtle info (i) button
 * next to DSP modules and settings. Shared across both Settings and DSP cards.
 */
object SettingsInfoHelper {
    private const val TAG_INFO_BUTTON = "tarndsp_pref_info_btn"

    data class InfoEntry(
        @StringRes val titleRes: Int,
        @StringRes val bodyRes: Int,
    )

    @Volatile
    private var cachedLocaleTag: String? = null
    @Volatile
    private var cachedInfoMap: Map<String, InfoEntry>? = null

    private fun getInfoMap(context: Context): Map<String, InfoEntry> {
        val appCtx = context.applicationContext ?: context
        val localeTag = appCtx.resources.configuration.locales.toLanguageTags()
        val existing = cachedInfoMap
        if (existing != null && cachedLocaleTag == localeTag) {
            return existing
        }
        return synchronized(this) {
            val recheck = cachedInfoMap
            if (recheck != null && cachedLocaleTag == localeTag) {
                recheck
            } else {
                buildInfoMap(appCtx).also {
                    cachedLocaleTag = localeTag
                    cachedInfoMap = it
                }
            }
        }
    }

    private fun buildInfoMap(context: Context): Map<String, InfoEntry> = HashMap<String, InfoEntry>(48).apply {
        fun add(@StringRes keyRes: Int, @StringRes titleRes: Int, @StringRes bodyRes: Int) {
            put(context.getString(keyRes), InfoEntry(titleRes, bodyRes))
        }

        // DSP Modules (Main screen)
        add(R.string.key_output_control_header, R.string.info_dsp_output_title, R.string.info_dsp_output_body)
        add(R.string.key_limiter_true_peak, R.string.info_dsp_true_peak_title, R.string.info_dsp_true_peak_body)
        add(R.string.key_loudness_enable, R.string.info_dsp_loudness_title, R.string.info_dsp_loudness_body)
        add(R.string.key_earsafety_enable, R.string.info_dsp_earsafety_title, R.string.info_dsp_earsafety_body)
        add(R.string.key_earsafety_mode, R.string.info_dsp_earsafety_mode_title, R.string.info_dsp_earsafety_mode_body)
        add(R.string.key_earsafety_spike_guard, R.string.info_dsp_earsafety_spike_title, R.string.info_dsp_earsafety_spike_body)
        add(R.string.key_earsafety_max_spl, R.string.info_dsp_earsafety_spl_title, R.string.info_dsp_earsafety_spl_body)
        add(R.string.key_peq_enable, R.string.info_dsp_peq_title, R.string.info_dsp_peq_body)
        add(R.string.key_tube_enable, R.string.info_dsp_tube_title, R.string.info_dsp_tube_body)
        add(R.string.key_bass_enable, R.string.info_dsp_bass_title, R.string.info_dsp_bass_body)
        add(R.string.key_convolver_enable, R.string.info_dsp_convolver_title, R.string.info_dsp_convolver_body)
        add(R.string.key_stereowide_enable, R.string.info_dsp_stereowide_title, R.string.info_dsp_stereowide_body)
        add(R.string.key_crossfeed_enable, R.string.info_dsp_crossfeed_title, R.string.info_dsp_crossfeed_body)
        add(R.string.key_compander_enable, R.string.info_dsp_compander_title, R.string.info_dsp_compander_body)
        add(R.string.key_reverb_enable, R.string.info_dsp_reverb_title, R.string.info_dsp_reverb_body)
        add(R.string.key_eq_enable, R.string.info_dsp_eq_title, R.string.info_dsp_eq_body)
        add(R.string.key_geq_enable, R.string.info_dsp_geq_title, R.string.info_dsp_geq_body)
        add(R.string.key_ddc_enable, R.string.info_dsp_ddc_title, R.string.info_dsp_ddc_body)
        add(R.string.key_liveprog_enable, R.string.info_dsp_liveprog_title, R.string.info_dsp_liveprog_body)

        // Audio & Live Monitor
        add(R.string.key_audioformat_buffersize, R.string.info_buffer_title, R.string.info_buffer_body)
        add(R.string.key_audioformat_encoding, R.string.info_encoding_title, R.string.info_encoding_body)
        add(R.string.key_audioformat_bypass_games, R.string.info_bypass_games_title, R.string.info_bypass_games_body)
        add(R.string.key_audioformat_bypass_speaker, R.string.info_bypass_speaker_title, R.string.info_bypass_speaker_body)
        add(R.string.key_powersave_suspend, R.string.info_suspend_title, R.string.info_suspend_body)
        add(R.string.key_audioformat_optimization_benchmark, R.string.info_benchmark_title, R.string.info_benchmark_body)

        // Monitor & Notifications
        add(R.string.key_hud_enable, R.string.info_hud_enable_title, R.string.info_hud_enable_body)
        add(R.string.key_hud_show_preset_strip, R.string.info_hud_presets_title, R.string.info_hud_presets_body)
        add(R.string.key_notif_live_monitor, R.string.info_notif_live_title, R.string.info_notif_live_body)
        add(R.string.key_notif_show_meters, R.string.info_notif_meters_title, R.string.info_notif_meters_body)
        add(R.string.key_notif_show_format, R.string.info_notif_format_title, R.string.info_notif_format_body)
        add(R.string.key_notif_show_active_app, R.string.info_notif_app_title, R.string.info_notif_app_body)
        add(R.string.key_notif_show_bypass_action, R.string.info_notif_bypass_title, R.string.info_notif_bypass_body)
        add(R.string.key_notif_keep_pinned, R.string.info_notif_pinned_title, R.string.info_notif_pinned_body)

        // Look & Feel
        add(R.string.key_appearance_bg_texture, R.string.info_bg_texture_title, R.string.info_bg_texture_body)
        add(R.string.key_appearance_bg_texture_seed_action, R.string.info_bg_texture_seed_title, R.string.info_bg_texture_seed_body)
        add(R.string.key_appearance_advanced_mode, R.string.info_advanced_mode_title, R.string.info_advanced_mode_body)
        add(R.string.key_appearance_custom_edit, R.string.info_custom_theme_title, R.string.info_custom_theme_body)

        // App & Diagnostics
        add(R.string.key_session_detection_method, R.string.info_session_method_title, R.string.info_session_method_body)
        add(R.string.key_session_continuous_polling, R.string.info_polling_title, R.string.info_polling_body)
        add(R.string.key_session_exclude_restricted, R.string.info_exclude_restricted_title, R.string.info_exclude_restricted_body)
        add(R.string.key_session_loss_ignore, R.string.info_session_loss_title, R.string.info_session_loss_body)
        add(R.string.key_session_app_problem_ignore, R.string.info_app_problem_title, R.string.info_app_problem_body)
        add(R.string.key_autostart_prompt_at_boot, R.string.info_autostart_title, R.string.info_autostart_body)
        add(R.string.key_device_profiles_enable, R.string.info_device_profiles_title, R.string.info_device_profiles_body)
    }

    fun getInfoForKey(context: Context, key: String?): InfoEntry? {
        if (key.isNullOrBlank()) return null
        return getInfoMap(context)[key]
    }

    fun showDialog(context: Context, entry: InfoEntry) {
        MaterialAlertDialogBuilder(context)
            .setTitle(entry.titleRes)
            .setMessage(entry.bodyRes)
            .setPositiveButton(R.string.info_got_it, null)
            .show()
    }

    /** Attaches or updates the subtle (i) explainer button on any Preference row. */
    fun bindInfoButton(itemView: View, pref: Preference) {
        val root = itemView as? ViewGroup ?: return
        (root.findViewById<View>(android.R.id.title) as? TextView)?.let { tv ->
            tv.isSingleLine = false
            tv.maxLines = 2
        }
        val infoEntry = getInfoForKey(root.context, pref.key)
        val existing = root.findViewWithTag<ImageButton>(TAG_INFO_BUTTON)
        if (infoEntry == null) {
            existing?.visibility = View.GONE
            return
        }
        val btn = existing ?: createInfoButton(root).also { created ->
            attachInfoButton(root, created)
        }
        btn.visibility = View.VISIBLE
        btn.isEnabled = true
        btn.contentDescription = root.context.getString(R.string.info_button_cd, pref.title ?: "")
        btn.setOnClickListener {
            showDialog(root.context, infoEntry)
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
        val titleView = root.findViewById<View>(android.R.id.title)
        val titleParent = titleView?.parent as? ViewGroup
        if (titleParent is LinearLayout && titleParent.orientation == LinearLayout.HORIZONTAL) {
            titleParent.addView(button)
            return
        }
        (widgetFrame as? ViewGroup)?.let { wf ->
            wf.visibility = View.VISIBLE
            wf.addView(button, 0)
            return
        }
        root.addView(button)
    }
}
