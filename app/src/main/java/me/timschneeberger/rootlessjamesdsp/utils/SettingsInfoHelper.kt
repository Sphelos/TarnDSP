package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import androidx.annotation.StringRes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.timschneeberger.rootlessjamesdsp.R

/**
 * Plain-English explanations shown when tapping the subtle info (i) button
 * next to more complex settings. Written without assuming app or audio-DSP jargon.
 */
object SettingsInfoHelper {
    data class InfoEntry(
        @StringRes val titleRes: Int,
        @StringRes val bodyRes: Int,
    )

    fun getInfoForKey(context: Context, key: String?): InfoEntry? {
        if (key.isNullOrBlank()) return null
        return when (key) {
            // Audio & Live Monitor
            context.getString(R.string.key_audioformat_buffersize) ->
                InfoEntry(R.string.info_buffer_title, R.string.info_buffer_body)
            context.getString(R.string.key_audioformat_encoding) ->
                InfoEntry(R.string.info_encoding_title, R.string.info_encoding_body)
            context.getString(R.string.key_audioformat_bypass_games) ->
                InfoEntry(R.string.info_bypass_games_title, R.string.info_bypass_games_body)
            context.getString(R.string.key_audioformat_bypass_speaker) ->
                InfoEntry(R.string.info_bypass_speaker_title, R.string.info_bypass_speaker_body)
            context.getString(R.string.key_powersave_suspend) ->
                InfoEntry(R.string.info_suspend_title, R.string.info_suspend_body)
            context.getString(R.string.key_audioformat_optimization_benchmark) ->
                InfoEntry(R.string.info_benchmark_title, R.string.info_benchmark_body)
            context.getString(R.string.key_notif_live_monitor) ->
                InfoEntry(R.string.info_notif_live_title, R.string.info_notif_live_body)
            context.getString(R.string.key_notif_show_meters) ->
                InfoEntry(R.string.info_notif_meters_title, R.string.info_notif_meters_body)
            context.getString(R.string.key_notif_keep_pinned) ->
                InfoEntry(R.string.info_notif_pinned_title, R.string.info_notif_pinned_body)
            context.getString(R.string.key_shizuku_submix_mode) ->
                InfoEntry(R.string.info_shizuku_submix_title, R.string.info_shizuku_submix_body)

            // Look & Feel
            context.getString(R.string.key_appearance_bg_texture) ->
                InfoEntry(R.string.info_bg_texture_title, R.string.info_bg_texture_body)
            context.getString(R.string.key_appearance_advanced_mode) ->
                InfoEntry(R.string.info_advanced_mode_title, R.string.info_advanced_mode_body)
            context.getString(R.string.key_appearance_custom_edit) ->
                InfoEntry(R.string.info_custom_theme_title, R.string.info_custom_theme_body)

            // App & Diagnostics
            context.getString(R.string.key_session_detection_method) ->
                InfoEntry(R.string.info_session_method_title, R.string.info_session_method_body)
            context.getString(R.string.key_session_continuous_polling) ->
                InfoEntry(R.string.info_polling_title, R.string.info_polling_body)
            context.getString(R.string.key_session_exclude_restricted) ->
                InfoEntry(R.string.info_exclude_restricted_title, R.string.info_exclude_restricted_body)
            context.getString(R.string.key_session_loss_ignore) ->
                InfoEntry(R.string.info_session_loss_title, R.string.info_session_loss_body)
            context.getString(R.string.key_session_app_problem_ignore) ->
                InfoEntry(R.string.info_app_problem_title, R.string.info_app_problem_body)
            context.getString(R.string.key_autostart_prompt_at_boot) ->
                InfoEntry(R.string.info_autostart_title, R.string.info_autostart_body)
            context.getString(R.string.key_device_profiles_enable) ->
                InfoEntry(R.string.info_device_profiles_title, R.string.info_device_profiles_body)

            else -> null
        }
    }

    fun showDialog(context: Context, entry: InfoEntry) {
        MaterialAlertDialogBuilder(context)
            .setTitle(entry.titleRes)
            .setMessage(entry.bodyRes)
            .setPositiveButton(R.string.info_got_it, null)
            .show()
    }
}
