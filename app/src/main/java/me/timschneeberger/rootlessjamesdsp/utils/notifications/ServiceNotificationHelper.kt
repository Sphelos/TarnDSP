package me.timschneeberger.rootlessjamesdsp.utils.notifications

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.core.graphics.drawable.IconCompat
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.AppCompatibilityActivity
import me.timschneeberger.rootlessjamesdsp.activity.EngineLauncherActivity
import me.timschneeberger.rootlessjamesdsp.activity.MainActivity
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.SdkCheck
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppName
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppNameFromUid
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.Locale


object ServiceNotificationHelper: KoinComponent {
    private val preferences: Preferences.App by inject()

    @Volatile
    private var lastPublishedFingerprint: String? = null

    fun resetCache() {
        lastPublishedFingerprint = null
    }

    fun pushPermissionPromptNotification(context: Context) {
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_STARTUP)
            .setContentTitle(context.getString(R.string.notification_request_permission_title))
            .setContentText(context.getString(R.string.notification_request_permission))
            .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, EngineLauncherActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_STARTUP, it)
            }
    }

    fun pushServiceNotification(context: Context, sessions: Array<IEffectSession>, force: Boolean = false) {
        val built = buildServiceNotificationParts(context, sessions)
        val fingerprint = "${built.title}|${built.message}|${built.subText}|${built.pinned}|${built.bypassed}|${built.showBypassAction}"
        if (!force && fingerprint == lastPublishedFingerprint) {
            return
        }
        lastPublishedFingerprint = fingerprint
        context.getSystemService<NotificationManager>()
            ?.notify(Notifications.ID_SERVICE_STATUS, buildNotification(context, built))
    }

    fun pushServiceNotificationLegacy(context: Context) {
        context.getSystemService<NotificationManager>()
            ?.notify(Notifications.ID_SERVICE_STATUS, createServiceNotificationLegacy(context))
    }

    fun createServiceNotificationLegacy(context: Context): Notification {
        val pinned = preferences.get<Boolean>(R.string.key_notif_keep_pinned)
        return buildNotification(
            context,
            NotificationParts(
                title = context.getString(
                    if (preferences.get<Boolean>(R.string.key_powered_on)) R.string.notification_processing_title
                    else R.string.notification_processing_disabled_title
                ),
                message = context.getString(R.string.notification_processing_legacy),
                subText = null,
                pinned = pinned,
                bypassed = false,
                showBypassAction = false,
            )
        )
    }

    fun createServiceNotification(context: Context, sessions: Array<IEffectSession>): Notification {
        val built = buildServiceNotificationParts(context, sessions)
        lastPublishedFingerprint = "${built.title}|${built.message}|${built.subText}|${built.pinned}|${built.bypassed}|${built.showBypassAction}"
        return buildNotification(context, built)
    }

    private data class NotificationParts(
        val title: String,
        val message: String,
        val subText: String?,
        val pinned: Boolean,
        val bypassed: Boolean,
        val showBypassAction: Boolean,
    )

    private fun formatMeterBar(db: Float): String {
        val segments = when {
            db >= -2f -> 5
            db >= -8f -> 4
            db >= -16f -> 3
            db >= -26f -> 2
            db >= -40f -> 1
            else -> 0
        }
        return buildString(5) {
            for (i in 0 until 5) append(if (i < segments) '\u25AE' else '\u25AF')
        }
    }

    private fun buildServiceNotificationParts(
        context: Context,
        sessions: Array<IEffectSession>,
    ): NotificationParts {
        val apps = sessions.distinct().joinToString(", ") {
            if (isRootless()) {
                context.getAppNameFromUid(it.uid) ?: it.packageName
            } else {
                context.getAppName(it.packageName)
                    ?: context.getAppNameFromUid(it.uid)
                    ?: it.packageName as CharSequence
            }
        }

        val pinned = preferences.get<Boolean>(R.string.key_notif_keep_pinned)
        val showBypassAction = preferences.get<Boolean>(R.string.key_notif_show_bypass_action)
        val showActiveApp = preferences.get<Boolean>(R.string.key_notif_show_active_app)
        val liveMonitor = isRootless() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            preferences.get<Boolean>(R.string.key_notif_live_monitor)
        val bypassed = isRootless() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            RootlessAudioProcessorService.liveBypassed

        if (liveMonitor) {
            val idle = RootlessAudioProcessorService.liveIdleGated
            val sr = RootlessAudioProcessorService.liveSampleRate
            val lat = RootlessAudioProcessorService.liveLatencyMs
            val drops = RootlessAudioProcessorService.liveUnderruns
            val showMeters = preferences.get<Boolean>(R.string.key_notif_show_meters)
            val showFormat = preferences.get<Boolean>(R.string.key_notif_show_format)

            val srStr = if (sr > 0) {
                if (sr % 1000 == 0) "${sr / 1000}k" else String.format(Locale.ENGLISH, "%.1fk", sr / 1000f)
            } else "--k"
            val latStr = if (lat > 0f) String.format(Locale.ENGLISH, "%.0fms", lat) else "--ms"

            val statusLabel = when {
                bypassed -> context.getString(R.string.hud_status_bypassed)
                idle -> context.getString(R.string.hud_status_idle)
                else -> context.getString(R.string.hud_status_active)
            }

            val submixTag = if (RootlessAudioProcessorService.liveSubmixActive) " • Submix" else ""
            val title = buildString {
                append(statusLabel)
                if (showActiveApp && apps.isNotBlank() && !idle) {
                    append(" \u2022 ")
                    append(apps)
                } else if (showFormat && !idle && sr > 0) {
                    append(" \u2022 ")
                    append(srStr)
                    append(" ")
                    append(latStr)
                    append(submixTag)
                } else if (submixTag.isNotEmpty()) {
                    append(submixTag)
                }
            }

            val message = when {
                idle -> if (showFormat) "$srStr \u2022 $latStr \u2022 0% DSP standby" else "0% DSP standby"
                showMeters -> {
                    val pL = RootlessAudioProcessorService.livePeakLeftDb
                    val pR = RootlessAudioProcessorService.livePeakRightDb
                    val clipSuffix = if (RootlessAudioProcessorService.liveClipping) " CLIP" else ""
                    val dbL = if (pL <= -90f) "--" else String.format(Locale.ENGLISH, "%+.0f", pL)
                    val dbR = if (pR <= -90f) "--" else String.format(Locale.ENGLISH, "%+.0f", pR)
                    "L ${formatMeterBar(pL)} $dbL  R ${formatMeterBar(pR)} $dbR dB$clipSuffix"
                }
                showFormat -> "$srStr \u2022 $latStr \u2022 $drops drops"
                showActiveApp && apps.isNotBlank() -> context.getString(R.string.notification_processing, apps)
                else -> context.getString(R.string.notification_processing_title)
            }

            val subText = if (!idle && showMeters && showFormat) {
                "$srStr \u2022 $latStr \u2022 $drops drops"
            } else if (!idle && !showMeters && showFormat && showActiveApp && apps.isNotBlank()) {
                "$srStr \u2022 $latStr"
            } else null

            return NotificationParts(
                title = title,
                message = message,
                subText = subText,
                pinned = pinned,
                bypassed = bypassed,
                showBypassAction = showBypassAction,
            )
        }

        val enabled = (isRootless() && !bypassed) || (!isRootless() && preferences.get<Boolean>(R.string.key_powered_on))
        val title = context.getString(
            when {
                bypassed -> R.string.notification_bypassed_title
                enabled -> R.string.notification_processing_title
                else -> R.string.notification_processing_disabled_title
            }
        )
        val message = when {
            showActiveApp && sessions.isNotEmpty() -> context.getString(R.string.notification_processing, apps)
            else -> context.getString(R.string.notification_idle)
        }
        return NotificationParts(
            title = title,
            message = message,
            subText = null,
            pinned = pinned,
            bypassed = bypassed,
            showBypassAction = showBypassAction,
        )
    }

    private fun buildNotification(
        context: Context,
        parts: NotificationParts,
    ): Notification {
        val builder = NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_STATUS)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentTitle(parts.title)
            .setContentText(parts.message)
            .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
            .setOngoing(parts.pinned)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_CLEAR_TASK
                                    or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    or Intent.FLAG_ACTIVITY_NEW_TASK
                        )
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .apply {
                if (!parts.subText.isNullOrBlank()) {
                    setSubText(parts.subText)
                }
                if (isRootless()) {
                    if (parts.showBypassAction) {
                        addAction(createBypassAction(context))
                    }
                    addAction(createStopAction(context))
                }
            }
        val notif = builder.build()
        if (parts.pinned) {
            notif.flags = notif.flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR
        }
        return notif
    }

    fun pushSessionLossNotification(context: Context, mediaProjectionStartIntent: Intent?) =
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_SESSION_LOSS)
            .setContentTitle(context.getString(R.string.session_control_loss_notification_title))
            .setContentText(context.getString(R.string.session_control_loss_notification))
            .setSmallIcon(R.drawable.ic_baseline_warning_24dp)
            .addAction(createRetryAction(context, mediaProjectionStartIntent))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK
                                or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                or Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_SESSION_LOSS, it)
            }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun pushAppIssueNotification(context: Context, projectionIntent: Intent?, appUid: Int) {
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_APP_COMPAT)
            .setContentTitle(context.getString(R.string.session_app_compat_notification_title))
            .setContentText(context.getString(R.string.session_app_compat_notification))
            .setSmallIcon(R.drawable.ic_baseline_warning_24dp)
            .addAction(createAppTroubleshootAction(context, projectionIntent, appUid))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    createAppTroubleshootIntent(context, projectionIntent, appUid, false),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_APPCOMPAT, it)
            }
    }

    private fun createAction(
        context: Context,
        @StringRes textRes: Int,
        @DrawableRes iconRes: Int,
        intent: Intent,
        requestCode: Int = 0,
        isActivity: Boolean = false
    ): NotificationCompat.Action {
        val pendingIntent = if (isActivity) {
            PendingIntent.getActivity(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        return NotificationCompat.Action(
            IconCompat.createWithResource(context, iconRes),
            context.getString(textRes),
            pendingIntent
        )
    }

    private fun createBypassAction(context: Context): NotificationCompat.Action {
        val bypassed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && RootlessAudioProcessorService.liveBypassed
        return createAction(
            context,
            if (bypassed) R.string.action_resume_dsp else R.string.action_bypass,
            R.drawable.ic_tune_vertical_variant_24dp,
            if (SdkCheck.isQ && isRootless()) {
                Intent(context, RootlessAudioProcessorService::class.java).apply {
                    action = RootlessAudioProcessorService.ACTION_TOGGLE_BYPASS
                }
            } else throw IllegalStateException(),
            requestCode = 101
        )
    }

    private fun createStopAction(context: Context) =
        createAction(
            context,
            R.string.action_stop,
            R.drawable.ic_close_24dp,
            if (SdkCheck.isQ && isRootless()) {
                with(Intent(context, RootlessAudioProcessorService::class.java)) {
                    action = RootlessAudioProcessorService.ACTION_STOP
                    this
                }
            }
            else throw IllegalStateException(),
            requestCode = 102
        )

    private fun createRetryAction(context: Context, mediaProjectionStartIntent: Intent?) =
        mediaProjectionStartIntent?.let {
            createAction(
                context,
                R.string.action_retry,
                R.drawable.ic_baseline_refresh_24dp,
                createStartIntent(context, it),
                requestCode = 103
            )
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun createAppTroubleshootAction(context: Context, projectionIntent: Intent?, uid: Int) =
        projectionIntent?.let {
            createAction(
                context,
                R.string.action_fix,
                R.drawable.ic_twotone_chevron_right_24dp,
                createAppTroubleshootIntent(context, it, uid, directLaunch = false),
                requestCode = 104,
                isActivity = true
            )
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun createAppTroubleshootIntent(
        ctx: Context,
        mediaProjectionData: Intent?,
        appUid: Int,
        directLaunch: Boolean
    ): Intent {
        return Intent(ctx, AppCompatibilityActivity::class.java).apply {
            action = RootlessAudioProcessorService.ACTION_START
            putExtra(RootlessAudioProcessorService.EXTRA_MEDIA_PROJECTION_DATA, mediaProjectionData)
            putExtra(RootlessAudioProcessorService.EXTRA_APP_UID, appUid)
            putExtra(RootlessAudioProcessorService.EXTRA_APP_COMPAT_INTERNAL_CALL, directLaunch)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK
                    or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun createStopIntent(ctx: Context) =
        if (SdkCheck.isQ && isRootless()) {
            with(Intent(ctx, RootlessAudioProcessorService::class.java)) {
                action = RootlessAudioProcessorService.ACTION_STOP
                this
            }
        }
        else throw IllegalStateException()

    fun createStartIntent(ctx: Context, mediaProjectionData: Intent? = null) =
        if (SdkCheck.isQ && isRootless()) {
            with(Intent(ctx, RootlessAudioProcessorService::class.java)) {
                action = RootlessAudioProcessorService.ACTION_START
                putExtra(RootlessAudioProcessorService.EXTRA_MEDIA_PROJECTION_DATA, mediaProjectionData)
                this
            }
        }
        else throw IllegalStateException()
}
